package com.caststream.tv

import android.content.SharedPreferences
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Standalone native API engine for Android TV / Mobile APK.
 * Enables Movies (HDHub4u, BollyStream, VegaMovies, Classics), Search, Mirror Switching,
 * Live TV (IPTV-org), and Web Stream Extraction directly on-device without needing a PC server.
 */
class NativeApiEngine(
    private val prefs: SharedPreferences,
    private val localOrigin: String,
    private val isSafePublicUrl: (String) -> Boolean
) {
    companion object {
        private const val KEY_ACTIVE_HDHUB_MIRROR = "native_active_hdhub_mirror"
        private const val DEFAULT_HDHUB_MIRROR = "https://new17.hdhub4u.cl"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val MAX_BODY_BYTES = 3 * 1024 * 1024
        private const val IPTV_CACHE_TTL_MS = 15L * 60L * 1000L

        private val KNOWN_HDHUB_MIRRORS = listOf(
            "https://new17.hdhub4u.cl",
            "https://hdhub4u.hot",
            "https://hdhub4u.deal",
            "https://hdhub4u.tv",
            "https://hdhub4u.ms",
            "https://hdhub4u.mov",
            "https://hdhub4u.fans",
            "https://hdhub4u.rehab"
        )

        private val KNOWN_VEGA_MIRRORS = listOf(
            "https://vegamovies.lease",
            "https://1vegamovies.tw",
            "https://1vegamovies.pics",
            "https://vegamovies.yt"
        )

        private val HDHUB_HOST_REGEX = Regex("^(?:[a-z0-9-]+\\.)*hdhub4u\\.[a-z]{2,10}$", RegexOption.IGNORE_CASE)
    }

    @Volatile
    private var activeHDHubMirror: String =
        prefs.getString(KEY_ACTIVE_HDHUB_MIRROR, DEFAULT_HDHUB_MIRROR)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_HDHUB_MIRROR

    @Volatile
    private var cachedIptvChannels: List<JSONObject> = emptyList()

    @Volatile
    private var cachedIptvAtMs: Long = 0L

    private val iptvCacheLock = Any()

    fun handleRequest(request: WebResourceRequest): WebResourceResponse {
        val uri = request.url
        val path = uri.path ?: ""

        return try {
            when {
                path == "/api/hdhub/catalog" -> handleHDHubCatalog(uri)
                path == "/api/hdhub/search" -> handleHDHubSearch(uri)
                path == "/api/hdhub/movie" -> handleHDHubMovie(uri)
                path == "/api/hdhub/mirrors" -> handleHDHubMirrors()
                path == "/api/hdhub/auto-detect" -> handleHDHubAutoDetect()
                path == "/api/hdhub/set-domain" -> handleHDHubSetDomain(uri)
                path == "/api/bollystream/catalog" -> handleBollyStreamCatalog()
                path == "/api/bollystream/movie" -> handleBollyStreamMovie(uri)
                path == "/api/bollystream/search" -> handleBollyStreamSearch(uri)
                path == "/api/archive/catalog" -> handleArchiveCatalog()
                path == "/api/vegamovies/catalog" -> handleVegaCatalog(uri)
                path == "/api/vegamovies/search" -> handleVegaSearch(uri)
                path == "/api/vegamovies/movie" -> handleHDHubMovie(uri)
                path == "/api/iptv/channels" -> handleIptvChannels(uri)
                path == "/api/extract" -> handleWebExtract(uri)
                path.startsWith("/api/remote/") -> jsonResponse(
                    503,
                    JSONObject().apply {
                        put("success", false)
                        put("error", "Phone Remote pairing requires a LAN or cloud SnapTV server URL in Settings.")
                    }
                )
                else -> jsonResponse(
                    404,
                    JSONObject().apply {
                        put("success", false)
                        put("error", "Unknown API route: $path")
                    }
                )
            }
        } catch (e: Exception) {
            jsonResponse(
                500,
                JSONObject().apply {
                    put("success", false)
                    put("error", e.message ?: "Native API request failed")
                }
            )
        }
    }

    private fun jsonResponse(statusCode: Int, payload: JSONObject): WebResourceResponse {
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = mapOf(
            "Access-Control-Allow-Origin" to localOrigin,
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
            "Access-Control-Allow-Headers" to "Content-Type",
            "Cache-Control" to "no-store"
        )
        return WebResourceResponse(
            "application/json",
            "UTF-8",
            statusCode,
            reason,
            headers,
            ByteArrayInputStream(bytes)
        )
    }

    private fun fetchText(
        urlStr: String,
        timeoutMs: Int = 7500,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, String>? {
        var currentUrl = urlStr
        for (hop in 0..4) {
            if (!isSafePublicUrl(currentUrl)) return null
            val urlObj = URL(currentUrl)
            val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json, text/html, */*")
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
            }
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return null
                    currentUrl = URL(urlObj, loc).toString()
                    continue
                }
                val stream = if (code < 400) conn.inputStream else (conn.errorStream ?: return Pair(code, ""))
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                stream.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_BODY_BYTES) break
                        out.write(buf, 0, read)
                    }
                }
                return Pair(code, String(out.toByteArray(), Charsets.UTF_8))
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun updateActiveMirror(domain: String) {
        val clean = domain.trim().removeSuffix("/")
        activeHDHubMirror = clean
        prefs.edit().putString(KEY_ACTIVE_HDHUB_MIRROR, clean).apply()
    }

    private fun isValidHDHubDomain(domain: String): Boolean {
        return try {
            val uri = Uri.parse(domain)
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "https") return false
            val host = uri.host?.lowercase() ?: return false
            HDHUB_HOST_REGEX.matches(host)
        } catch (_: Exception) {
            false
        }
    }

    private data class TitleMeta(
        val cleanTitle: String,
        val year: String?,
        val languages: List<String>,
        val qualities: List<String>,
        val isSeries: Boolean
    )

    private fun parseTitleMetadata(rawTitle: String): TitleMeta {
        val stripped = rawTitle.replace(Regex("<[^>]+>"), "")
            .replace("&#8211;", "-")
            .replace("&#038;", "&")
            .replace("&amp;", "&")
            .replace("&#8217;", "'")
            .trim()

        val yearMatch = Regex("\\((19\\d{2}|20\\d{2})\\)|\\b(202[0-9]|201[5-9])\\b").find(stripped)
        val year = yearMatch?.groupValues?.firstOrNull { it.length == 4 && it.all { c -> c.isDigit() } }

        val langs = mutableListOf<String>()
        if (Regex("\\bHindi\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("Hindi")
        if (Regex("\\bDual\\s*Audio\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("Dual Audio")
        if (Regex("\\bEnglish\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("English")
        if (Regex("\\bTamil\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("Tamil")
        if (Regex("\\bTelugu\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("Telugu")
        if (Regex("\\bPunjabi\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) langs.add("Punjabi")
        if (langs.isEmpty()) langs.add("Hindi")

        val quals = mutableListOf<String>()
        if (Regex("\\b2160p|4K\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) quals.add("4K UHD")
        if (Regex("\\b1080p\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) quals.add("1080p FHD")
        if (Regex("\\b720p\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) quals.add("720p HD")
        if (Regex("\\b480p\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)) quals.add("480p")
        if (quals.isEmpty()) quals.add("1080p FHD")

        val isSeries = Regex("Season|Series|Episode|EP-?\\d+|S0?\\d+", RegexOption.IGNORE_CASE).containsMatchIn(stripped)

        var clean = stripped
            .replace(Regex("\\((19\\d{2}|20\\d{2})\\).*$"), "")
            .replace(Regex("\\[.*?\\]"), "")
            .replace(Regex("\\b(WEB-DL|BluRay|HDRip|HDTC|PreDVD|480p|720p|1080p|2160p|4K|ESub|Dual Audio|Hindi|English|Full Movie|Download).*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('-', '|', ':', '(')
            .trim()

        if (clean.isBlank()) clean = stripped.take(60)
        return TitleMeta(clean, year, langs, quals, isSeries)
    }

    private fun generateMovieId(url: String, index: Int): String {
        val slug = url.trimEnd('/').substringAfterLast('/')
            .replace(Regex("[^a-zA-Z0-9-]"), "")
            .take(40)
        return if (slug.isNotBlank()) slug else "hdhub-$index"
    }

    private fun pingoraHitsToMovies(
        hits: JSONArray,
        categoryLabel: String,
        discoverMirror: Boolean
    ): JSONArray {
        val movies = JSONArray()
        val seenUrls = HashSet<String>()

        for (i in 0 until hits.length()) {
            val hit = hits.optJSONObject(i) ?: continue
            val doc = hit.optJSONObject("document") ?: continue
            val rawTitle = doc.optString("post_title", "")
            val permalink = doc.optString("permalink", "")
            if (rawTitle.isBlank() || permalink.isBlank()) continue

            var fullUrl = permalink
            try {
                val parsed = URL(permalink)
                val host = parsed.host.lowercase()
                if (HDHUB_HOST_REGEX.matches(host)) {
                    val origin = "${parsed.protocol}://${parsed.host}"
                    if (
                        discoverMirror &&
                        i == 0 &&
                        origin != activeHDHubMirror &&
                        !host.endsWith(".deal") &&
                        !host.endsWith(".hot")
                    ) {
                        updateActiveMirror(origin)
                    }
                    val queryPart = if (!parsed.query.isNullOrBlank()) "?${parsed.query}" else ""
                    fullUrl = "${activeHDHubMirror.removeSuffix("/")}${parsed.path}$queryPart"
                }
            } catch (_: Exception) {
                if (!fullUrl.startsWith("http")) {
                    fullUrl = "${activeHDHubMirror.removeSuffix("/")}/${fullUrl.trimStart('/')}"
                }
            }

            if (!seenUrls.add(fullUrl)) continue

            val meta = parseTitleMetadata(rawTitle)
            val catArray = doc.optJSONArray("category")
            val categories = mutableListOf<String>()
            if (catArray != null) {
                for (c in 0 until catArray.length()) {
                    val v = catArray.optString(c, "")
                    if (v.isNotBlank()) categories.add(v)
                }
            }
            val isSer = meta.isSeries ||
                doc.optString("post_type", "").equals("series", ignoreCase = true) ||
                categories.any { it.contains("series", ignoreCase = true) || it.contains("season", ignoreCase = true) }

            val poster = doc.optString("post_thumbnail", "").takeIf { it.startsWith("http") }
                ?: "https://images.unsplash.com/photo-1536440136628-849c177e76a1?auto=format&fit=crop&w=400&q=80"

            val obj = JSONObject().apply {
                put("id", generateMovieId(fullUrl, i))
                put("title", rawTitle.replace(Regex("<[^>]+>"), "").trim())
                put("cleanTitle", meta.cleanTitle)
                if (meta.year != null) put("year", meta.year)
                put("poster", poster)
                put("url", fullUrl)
                put("category", categoryLabel.ifBlank { categories.firstOrNull() ?: "Latest Releases" })
                put("languages", JSONArray(meta.languages))
                put("qualities", JSONArray(meta.qualities))
                put("isSeries", isSer)
            }
            movies.put(obj)
        }
        return movies
    }

    private fun handleHDHubCatalog(uri: Uri): WebResourceResponse {
        val category = uri.getQueryParameter("category")?.lowercase()?.trim() ?: "latest"
        val page = uri.getQueryParameter("page")?.toIntOrNull()?.coerceIn(1, 20) ?: 1
        val filterBy = when (category) {
            "bollywood" -> "category:BollyWood"
            "hollywood" -> "category:HollyWood"
            "webseries" -> "category:Web-Series"
            "south" -> "category:South"
            "hindidubbed" -> "category:Dual Audio"
            "action" -> "category:Action"
            "animated" -> "category:Animation"
            else -> null
        }
        val limit = if (category == "webseries") 30 else 24

        val sb = StringBuilder("https://search.pingora.fyi/collections/post/documents/search")
        sb.append("?q=*&sort_by=sort_by_date:desc&limit=").append(limit)
        sb.append("&page=").append(page)
        sb.append("&highlight_fields=none&use_cache=true")
        if (filterBy != null) {
            sb.append("&filter_by=").append(URLEncoder.encode(filterBy, "UTF-8"))
        }

        val resp = fetchText(
            sb.toString(),
            timeoutMs = 7500,
            extraHeaders = mapOf(
                "Referer" to "https://hdhub4u.hot/",
                "Origin" to "https://hdhub4u.hot"
            )
        )
        if (resp != null && resp.first in 200..299 && resp.second.isNotBlank()) {
            val json = JSONObject(resp.second)
            val hits = json.optJSONArray("hits")
            if (hits != null && hits.length() > 0) {
                val movies = pingoraHitsToMovies(
                    hits,
                    category,
                    discoverMirror = (page == 1 && (category == "latest" || category.isBlank()))
                )
                return jsonResponse(
                    200,
                    JSONObject().apply {
                        put("success", true)
                        put("category", category)
                        put("domain", activeHDHubMirror)
                        put("movies", movies)
                    }
                )
            }
        }

        return jsonResponse(
            502,
            JSONObject().apply {
                put("success", false)
                put("error", "HDHub4u index temporarily unreachable")
                put("movies", JSONArray())
            }
        )
    }

    private fun handleHDHubSearch(uri: Uri): WebResourceResponse {
        val q = uri.getQueryParameter("q")?.trim() ?: ""
        if (q.isBlank()) {
            return jsonResponse(200, JSONObject().apply {
                put("success", true)
                put("movies", JSONArray())
            })
        }

        val encodedQ = URLEncoder.encode(q, "UTF-8")
        val apiUrl = "https://search.pingora.fyi/collections/post/documents/search" +
            "?q=$encodedQ&query_by=post_title,category,stars,director,imdb_id" +
            "&query_by_weights=4,2,2,2,4&sort_by=sort_by_date:desc&limit=24" +
            "&highlight_fields=none&use_cache=true&page=1"

        val resp = fetchText(
            apiUrl,
            timeoutMs = 7000,
            extraHeaders = mapOf(
                "Referer" to "$activeHDHubMirror/search.html?q=$encodedQ",
                "Origin" to activeHDHubMirror
            )
        )
        if (resp != null && resp.first in 200..299 && resp.second.isNotBlank()) {
            val json = JSONObject(resp.second)
            val hits = json.optJSONArray("hits")
            val movies = if (hits != null) pingoraHitsToMovies(hits, "Search Result", false) else JSONArray()
            return jsonResponse(200, JSONObject().apply {
                put("success", true)
                put("query", q)
                put("movies", movies)
            })
        }

        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("query", q)
            put("movies", JSONArray())
        })
    }

    private fun lookupImdbFromPingora(postUrl: String): Triple<String?, String?, String?> {
        return try {
            val slug = postUrl.trimEnd('/').substringAfterLast('/')
                .replace(Regex("-\\d{4}.*$"), "")
                .replace("-", " ")
                .trim()
            if (slug.length < 3) return Triple(null, null, null)

            val encoded = URLEncoder.encode(slug, "UTF-8")
            val url = "https://search.pingora.fyi/collections/post/documents/search" +
                "?q=$encoded&query_by=post_title,imdb_id&limit=3&highlight_fields=none"
            val resp = fetchText(
                url,
                timeoutMs = 5000,
                extraHeaders = mapOf("Referer" to "https://hdhub4u.hot/", "Origin" to "https://hdhub4u.hot")
            ) ?: return Triple(null, null, null)

            if (resp.first !in 200..299) return Triple(null, null, null)
            val hits = JSONObject(resp.second).optJSONArray("hits") ?: return Triple(null, null, null)
            if (hits.length() == 0) return Triple(null, null, null)
            val doc = hits.optJSONObject(0)?.optJSONObject("document") ?: return Triple(null, null, null)
            val imdb = doc.optString("imdb_id", "").takeIf { it.startsWith("tt") }
            val title = doc.optString("post_title", "").takeIf { it.isNotBlank() }
            val poster = doc.optString("post_thumbnail", "").takeIf { it.startsWith("http") }
            Triple(imdb, title, poster)
        } catch (_: Exception) {
            Triple(null, null, null)
        }
    }

    private fun handleHDHubMovie(uri: Uri): WebResourceResponse {
        val postUrl = uri.getQueryParameter("url")?.trim() ?: ""
        if (postUrl.isBlank()) {
            return jsonResponse(400, JSONObject().apply {
                put("success", false)
                put("error", "Missing movie URL")
            })
        }

        var html = ""
        val candidateUrls = mutableListOf<String>()
        candidateUrls.add(postUrl)
        try {
            val parsed = URL(postUrl)
            val pathWithQuery = parsed.path + (if (!parsed.query.isNullOrBlank()) "?${parsed.query}" else "")
            for (mirror in listOf(activeHDHubMirror) + KNOWN_HDHUB_MIRRORS) {
                val alt = "${mirror.removeSuffix("/")}$pathWithQuery"
                if (alt !in candidateUrls) candidateUrls.add(alt)
            }
        } catch (_: Exception) {}

        for (candidate in candidateUrls.take(4)) {
            val res = fetchText(candidate, timeoutMs = 5500)
            if (res != null && res.first in 200..299 && res.second.length > 500) {
                val body = res.second
                if (body.contains("playdrive.vip", true) ||
                    body.contains("entry-content", true) ||
                    body.contains("kno-rdesc", true) ||
                    body.contains("imdb.com/title/tt", true)
                ) {
                    html = body
                    break
                }
            }
        }

        var title = Regex("""<meta\s+property=["']og:title["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: ""

        var poster = Regex("""<meta\s+property=["']og:image["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""src=["'](https://image\.tmdb\.org/t/p/[^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
            ?: ""

        val storyline = Regex("""<div[^>]*kno-rdesc[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim()
            ?: Regex("""<meta\s+property=["']og:description["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim()
            ?: "Full cinematic stream ready for Android TV playback."

        var trailerUrl = Regex("""src=["'](https://www\.youtube\.com/embed/[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)

        var imdbId = Regex("""imdb\.com/title/(tt\d+)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)

        val playDriveEmbedUrl = Regex("""href=["'](https://playdrive\.vip/e/[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)

        var directHlsUrl: String? = null
        if (!playDriveEmbedUrl.isNullOrBlank()) {
            try {
                val pdRes = fetchText(playDriveEmbedUrl, timeoutMs = 5500)
                if (pdRes != null && pdRes.first in 200..299) {
                    val pdHtml = pdRes.second
                    val marker = "window.__PA_PLAY__ = "
                    val sIdx = pdHtml.indexOf(marker)
                    if (sIdx != -1) {
                        val sub = pdHtml.substring(sIdx + marker.length)
                        val eIdx = sub.indexOf("};")
                        if (eIdx != -1) {
                            val pdJson = JSONObject(sub.substring(0, eIdx + 1))
                            val streams = pdJson.optJSONArray("streams")
                            if (streams != null && streams.length() > 0) {
                                val m3u8 = streams.optJSONObject(0)?.optString("m3u8_url", "")
                                if (!m3u8.isNullOrBlank()) directHlsUrl = m3u8
                            }
                            val movieObj = pdJson.optJSONObject("movie")
                            val pdImdb = movieObj?.optString("imdb_id", "")
                            if (!pdImdb.isNullOrBlank() && pdImdb.startsWith("tt")) imdbId = pdImdb
                            val tKey = pdJson.optJSONObject("item")?.optString("trailer_key", "")
                            if (!tKey.isNullOrBlank() && trailerUrl.isNullOrBlank()) {
                                trailerUrl = "https://www.youtube.com/embed/$tKey"
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // If HTML mirror was ISP-blocked or lacked IMDb ID, recover IMDb ID from Pingora JSON index
        if (imdbId.isNullOrBlank()) {
            val (pImdb, pTitle, pPoster) = lookupImdbFromPingora(postUrl)
            if (!pImdb.isNullOrBlank()) imdbId = pImdb
            if (title.isBlank() && !pTitle.isNullOrBlank()) title = pTitle
            if (poster.isBlank() && !pPoster.isNullOrBlank()) poster = pPoster
        }

        val effectiveTitle = title.ifBlank { postUrl.trimEnd('/').substringAfterLast('/').replace('-', ' ') }
        val isSeries = Regex("Season|Series|Episode|EP-?\\d+|S0?\\d+", RegexOption.IGNORE_CASE)
            .containsMatchIn("$effectiveTitle $postUrl")
        val seasonMatch = Regex("Season\\s*(\\d+)", RegexOption.IGNORE_CASE).find(effectiveTitle)
            ?: Regex("season-(\\d+)", RegexOption.IGNORE_CASE).find(postUrl)
        val seasonNum = seasonMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1

        val streamOptions = JSONArray()
        if (!directHlsUrl.isNullOrBlank()) {
            streamOptions.put(JSONObject().apply {
                put("label", "⚡ Server 1: Direct 1080p Stream (HLS Multi-Audio)")
                put("url", "/api/proxy/hls?url=${URLEncoder.encode(directHlsUrl, "UTF-8")}")
                put("streamType", "hls")
                put("serverType", "watchonline")
            })
        }
        if (!playDriveEmbedUrl.isNullOrBlank()) {
            streamOptions.put(JSONObject().apply {
                put("label", "🌐 Server ${streamOptions.length() + 1}: PlayDrive TV Web Player (Full HD)")
                put("url", playDriveEmbedUrl)
                put("streamType", "embed")
                put("serverType", "watchonline")
            })
        }

        val episodes = JSONArray()
        if (!imdbId.isNullOrBlank()) {
            if (isSeries) {
                streamOptions.put(JSONObject().apply {
                    put("label", "🎬 Server ${streamOptions.length() + 1}: VidSrc 1080p TV Stream (Season $seasonNum)")
                    put("url", "https://vidsrc.to/embed/tv/$imdbId/$seasonNum/1")
                    put("streamType", "embed")
                    put("serverType", "vidsrc")
                })
                streamOptions.put(JSONObject().apply {
                    put("label", "🚀 Server ${streamOptions.length() + 1}: 2Embed TV Cloud Server")
                    put("url", "https://www.2embed.cc/embedtv/$imdbId&s=$seasonNum&e=1")
                    put("streamType", "embed")
                    put("serverType", "embed")
                })
                streamOptions.put(JSONObject().apply {
                    put("label", "🍿 Server ${streamOptions.length() + 1}: MultiEmbed Fast Server")
                    put("url", "https://multiembed.mov/?video_id=$imdbId&s=$seasonNum&e=1")
                    put("streamType", "embed")
                    put("serverType", "embed")
                })

                val epCountMatch = Regex("EP?\\s*0?1\\s*(?:to|-)\\s*0?(\\d+)", RegexOption.IGNORE_CASE).find(effectiveTitle)
                val epCount = (epCountMatch?.groupValues?.get(1)?.toIntOrNull() ?: 8).coerceIn(1, 24)
                for (ep in 1..epCount) {
                    val altServers = JSONArray().apply {
                        put(JSONObject().apply {
                            put("label", "⚡ VidSrc HD Server")
                            put("url", "https://vidsrc.to/embed/tv/$imdbId/$seasonNum/$ep")
                            put("streamType", "embed")
                        })
                        put(JSONObject().apply {
                            put("label", "🌐 2Embed Cloud Server")
                            put("url", "https://www.2embed.cc/embedtv/$imdbId&s=$seasonNum&e=$ep")
                            put("streamType", "embed")
                        })
                        put(JSONObject().apply {
                            put("label", "🍿 MultiEmbed Mirror")
                            put("url", "https://multiembed.mov/?video_id=$imdbId&s=$seasonNum&e=$ep")
                            put("streamType", "embed")
                        })
                    }
                    episodes.put(JSONObject().apply {
                        put("episodeNumber", ep)
                        put("seasonNumber", seasonNum)
                        put("title", "Episode $ep")
                        put("url", "https://vidsrc.to/embed/tv/$imdbId/$seasonNum/$ep")
                        put("streamType", "embed")
                        put("alternativeServers", altServers)
                    })
                }
            } else {
                streamOptions.put(JSONObject().apply {
                    put("label", "🎬 Server ${streamOptions.length() + 1}: VidSrc 1080p Cinema Server")
                    put("url", "https://vidsrc.to/embed/movie/$imdbId")
                    put("streamType", "embed")
                    put("serverType", "vidsrc")
                })
                streamOptions.put(JSONObject().apply {
                    put("label", "🚀 Server ${streamOptions.length() + 1}: 2Embed Cloud Server")
                    put("url", "https://www.2embed.cc/embed/$imdbId")
                    put("streamType", "embed")
                    put("serverType", "embed")
                })
                streamOptions.put(JSONObject().apply {
                    put("label", "🍿 Server ${streamOptions.length() + 1}: MultiEmbed Fast Server")
                    put("url", "https://multiembed.mov/?video_id=$imdbId")
                    put("streamType", "embed")
                    put("serverType", "embed")
                })
            }
        }

        val dataObj = JSONObject().apply {
            put("title", effectiveTitle)
            put("poster", poster)
            put("storyline", storyline)
            if (!trailerUrl.isNullOrBlank()) put("trailerUrl", trailerUrl)
            if (!imdbId.isNullOrBlank()) put("imdbId", imdbId)
            put("streamOptions", streamOptions)
            if (episodes.length() > 0) put("episodes", episodes)
        }

        return jsonResponse(
            200,
            JSONObject().apply {
                put("success", true)
                put("data", dataObj)
            }
        )
    }

    private fun pingMirror(domain: String): JSONObject {
        val t0 = System.currentTimeMillis()
        var isOnline = false
        var finalUrl = domain
        try {
            if (isSafePublicUrl(domain)) {
                val conn = (URL(domain).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 3500
                    readTimeout = 3500
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                try {
                    val code = conn.responseCode
                    isOnline = code in 200..399
                    finalUrl = conn.url?.toString() ?: domain
                } finally {
                    conn.disconnect()
                }
            }
        } catch (_: Exception) {}

        val latency = (System.currentTimeMillis() - t0).toInt()
        return JSONObject().apply {
            put("domain", domain)
            put("isOnline", isOnline)
            put("latencyMs", latency)
            put("finalUrl", finalUrl)
        }
    }

    private fun handleHDHubMirrors(): WebResourceResponse {
        val pool = Executors.newFixedThreadPool(4)
        val mirrors = JSONArray()
        try {
            val allDomains = (listOf(activeHDHubMirror) + KNOWN_HDHUB_MIRRORS).distinct()
            val futures = allDomains.map { d -> pool.submit(Callable { pingMirror(d) }) }
            for (f in futures) {
                try {
                    mirrors.put(f.get(5, TimeUnit.SECONDS))
                } catch (_: Exception) {}
            }
        } finally {
            pool.shutdownNow()
        }

        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("activeMirror", activeHDHubMirror)
            put("mirrors", mirrors)
        })
    }

    private fun handleHDHubAutoDetect(): WebResourceResponse {
        val pool = Executors.newFixedThreadPool(4)
        val results = mutableListOf<JSONObject>()
        try {
            val futures = KNOWN_HDHUB_MIRRORS.map { d -> pool.submit(Callable { pingMirror(d) }) }
            for (f in futures) {
                try {
                    results.add(f.get(5, TimeUnit.SECONDS))
                } catch (_: Exception) {}
            }
        } finally {
            pool.shutdownNow()
        }

        val fastest = results
            .filter { it.optBoolean("isOnline", false) }
            .minByOrNull { it.optInt("latencyMs", 99999) }

        if (fastest != null) {
            val domain = fastest.optString("domain", activeHDHubMirror)
            updateActiveMirror(domain)
            return jsonResponse(200, JSONObject().apply {
                put("success", true)
                put("activeMirror", domain)
                put("latencyMs", fastest.optInt("latencyMs", 0))
            })
        }

        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("activeMirror", activeHDHubMirror)
            put("latencyMs", 0)
        })
    }

    private fun handleHDHubSetDomain(uri: Uri): WebResourceResponse {
        val rawDomain = uri.getQueryParameter("domain")?.trim() ?: ""
        if (!isValidHDHubDomain(rawDomain)) {
            return jsonResponse(400, JSONObject().apply {
                put("success", false)
                put("error", "Mirror domain rejected. Use an official https:// HDHub4u mirror (e.g. https://new17.hdhub4u.cl).")
            })
        }
        val clean = rawDomain.removeSuffix("/")
        updateActiveMirror(clean)
        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("domain", clean)
        })
    }

    private fun buildCuratedBollyStreamVault(): List<JSONObject> {
        fun makeMovie(
            id: String,
            title: String,
            cleanTitle: String,
            year: String,
            poster: String,
            url: String,
            category: String,
            imdbId: String,
            isSeries: Boolean,
            storyline: String,
            season: Int = 1,
            epTitles: List<String> = emptyList()
        ): JSONObject {
            val streamOpts = JSONArray().apply {
                if (isSeries) {
                    put(JSONObject().apply {
                        put("label", "⚡ Server 1: VidSrc 1080p OTT Server")
                        put("url", "https://vidsrc.to/embed/tv/$imdbId/$season/1")
                        put("streamType", "embed")
                        put("serverType", "vidsrc")
                    })
                    put(JSONObject().apply {
                        put("label", "🌐 Server 2: 2Embed Cloud Stream")
                        put("url", "https://www.2embed.cc/embedtv/$imdbId&s=$season&e=1")
                        put("streamType", "embed")
                        put("serverType", "embed")
                    })
                } else {
                    put(JSONObject().apply {
                        put("label", "🌐 Server 1: VidSrc Cinema Server (Full HD)")
                        put("url", "https://vidsrc.to/embed/movie/$imdbId")
                        put("streamType", "embed")
                        put("serverType", "vidsrc")
                    })
                    put(JSONObject().apply {
                        put("label", "🚀 Server 2: 2Embed Cloud CDN")
                        put("url", "https://www.2embed.cc/embed/$imdbId")
                        put("streamType", "embed")
                        put("serverType", "embed")
                    })
                    put(JSONObject().apply {
                        put("label", "🍿 Server 3: MultiEmbed Fast Server")
                        put("url", "https://multiembed.mov/?video_id=$imdbId")
                        put("streamType", "embed")
                        put("serverType", "embed")
                    })
                }
            }

            val episodes = JSONArray()
            epTitles.forEachIndexed { idx, epTitle ->
                val epNum = idx + 1
                episodes.put(JSONObject().apply {
                    put("episodeNumber", epNum)
                    put("seasonNumber", season)
                    put("title", epTitle)
                    put("url", "https://vidsrc.to/embed/tv/$imdbId/$season/$epNum")
                    put("streamType", "embed")
                })
            }

            return JSONObject().apply {
                put("id", id)
                put("title", title)
                put("cleanTitle", cleanTitle)
                put("year", year)
                put("poster", poster)
                put("url", url)
                put("category", category)
                put("languages", JSONArray(listOf("Hindi", "Dual Audio")))
                put("qualities", JSONArray(listOf("1080p FHD", "4K UHD")))
                put("isSeries", isSeries)
                put("storyline", storyline)
                put("imdbId", imdbId)
                put("streamOptions", streamOpts)
                if (episodes.length() > 0) put("episodes", episodes)
            }
        }

        return listOf(
            makeMovie(
                "bolly-stree-2", "Stree 2: Sarkate Ka Aatank (2024) [Hindi 1080p FHD]", "Stree 2: Sarkate Ka Aatank",
                "2024", "https://images.unsplash.com/photo-1518709268805-4e9042af9f23?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/movie/stree-2-2024", "Bollywood Cinema", "tt28389658", false,
                "The town of Chanderi faces a terrifying new headless monster named Sarkata, forcing the gang to unite with Stree once again."
            ),
            makeMovie(
                "bolly-panchayat-s3", "Panchayat Season 3 (2024) [Hindi 1080p FHD Web Series]", "Panchayat (Season 3)",
                "2024", "https://images.unsplash.com/photo-1594909122845-11baa439b7bf?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/series/panchayat-s3", "Web Series", "tt12004706", true,
                "Abhishek Tripathi returns to Phulera amidst tense political showdowns, rural rivalries, and heartfelt village drama.",
                3, listOf("Episode 1: Rangbaazi", "Episode 2: Gaddha", "Episode 3: Ghar Ka Bhedi", "Episode 4: Aatma Samarpan", "Episode 5: Shanti Samjhauta", "Episode 6: Chunaav Ki Tayyari", "Episode 7: Dola Dola", "Episode 8: Hamla")
            ),
            makeMovie(
                "bolly-mirzapur-s3", "Mirzapur Season 3 (2024) [Hindi 1080p FHD Prime]", "Mirzapur (Season 3)",
                "2024", "https://images.unsplash.com/photo-1509198397868-475647b2a1e5?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/series/mirzapur-s3", "Web Series", "tt6473300", true,
                "With Kaleen Bhaiya in hiding and Guddu Pandit claiming Purvanchal, ruthless betrayals plunge Mirzapur into chaos.",
                3, listOf("Episode 1: Tetua", "Episode 2: Man Bhabhuka", "Episode 3: Pratishodh", "Episode 4: Kanoon Ka Haath", "Episode 5: Baaghi", "Episode 6: Bhasmasur", "Episode 7: Jung", "Episode 8: Taandav")
            ),
            makeMovie(
                "bolly-pushpa-2", "Pushpa 2: The Rule (2024) [Hindi Dubbed 1080p FHD]", "Pushpa 2: The Rule",
                "2024", "https://images.unsplash.com/photo-1533488765986-dfa2a9939acd?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/movie/pushpa-2-2024", "South Hindi Dubbed", "tt16539454", false,
                "Pushpa Raj rules the red sandalwood empire with an iron fist in a legendary clash with SP Bhanwar Singh Shekhawat."
            ),
            makeMovie(
                "bolly-kalki-2898", "Kalki 2898 AD (2024) [Hindi Dual Audio 1080p FHD]", "Kalki 2898 AD",
                "2024", "https://images.unsplash.com/photo-1578328819058-b69f3a3b0f6b?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/movie/kalki-2898-ad", "South Hindi Dubbed", "tt12735488", false,
                "In a dystopian future, immortal Ashwatthama awaits the arrival of Kalki while bounty hunter Bhairava fights for survival."
            ),
            makeMovie(
                "bolly-12th-fail", "12th Fail (2023) [Hindi 1080p FHD Full Movie]", "12th Fail",
                "2023", "https://images.unsplash.com/photo-1485846234645-a62644f84728?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/movie/12th-fail-2023", "Bollywood Cinema", "tt23849204", false,
                "Based on the true story of IPS officer Manoj Kumar Sharma rising from extreme poverty to achieve his dream."
            ),
            makeMovie(
                "bolly-jawan", "Jawan (2023) [Hindi 1080p FHD Extended Cut]", "Jawan",
                "2023", "https://images.unsplash.com/photo-1536440136628-849c177e76a1?auto=format&fit=crop&w=800&q=80",
                "https://bollystream.internal/movie/jawan-2023", "Bollywood Cinema", "tt15354916", false,
                "A prison warden recruits inmates to execute high-profile heists addressing corruption and injustice."
            )
        )
    }

    private fun buildArchiveVault(): List<JSONObject> {
        fun classic(id: String, title: String, clean: String, year: String, poster: String, imdb: String, story: String): JSONObject {
            return JSONObject().apply {
                put("id", id)
                put("title", title)
                put("cleanTitle", clean)
                put("year", year)
                put("poster", poster)
                put("url", "https://bollystream.internal/archive/$id")
                put("category", "Golden Classics")
                put("languages", JSONArray(listOf("Hindi")))
                put("qualities", JSONArray(listOf("1080p HD Remaster")))
                put("isSeries", false)
                put("storyline", story)
                put("imdbId", imdb)
                put("streamOptions", JSONArray().apply {
                    put(JSONObject().apply {
                        put("label", "🌐 Server 1: VidSrc Classic Mirror")
                        put("url", "https://vidsrc.to/embed/movie/$imdb")
                        put("streamType", "embed")
                        put("serverType", "vidsrc")
                    })
                    put(JSONObject().apply {
                        put("label", "🚀 Server 2: 2Embed Classic Mirror")
                        put("url", "https://www.2embed.cc/embed/$imdb")
                        put("streamType", "embed")
                        put("serverType", "embed")
                    })
                })
            }
        }

        return listOf(
            classic("archive-sholay-1975", "Sholay (1975) [Hindi Remastered 1080p HD]", "Sholay", "1975",
                "https://images.unsplash.com/photo-1489599849927-2ee91cede3ba?auto=format&fit=crop&w=800&q=80",
                "tt0073707", "Former police officer Thakur enlists two ex-convicts, Veeru and Jai, to capture the ruthless dacoit Gabbar Singh."),
            classic("archive-deewaar-1975", "Deewaar (1975) [Hindi 1080p Classic Remaster]", "Deewaar", "1975",
                "https://images.unsplash.com/photo-1518709268805-4e9042af9f23?auto=format&fit=crop&w=800&q=80",
                "tt0072860", "Two brothers growing up in Mumbai find themselves on opposite sides of the law."),
            classic("archive-anand-1971", "Anand (1971) [Hindi 1080p Master]", "Anand", "1971",
                "https://images.unsplash.com/photo-1478760329108-5c3ed9d495a0?auto=format&fit=crop&w=800&q=80",
                "tt0066763", "A terminally ill man chooses to live life to the fullest and spread joy to everyone around him.")
        )
    }

    private fun handleBollyStreamCatalog(): WebResourceResponse {
        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("movies", JSONArray(buildCuratedBollyStreamVault()))
        })
    }

    private fun handleBollyStreamMovie(uri: Uri): WebResourceResponse {
        val id = uri.getQueryParameter("id")?.trim() ?: ""
        val all = buildCuratedBollyStreamVault() + buildArchiveVault()
        val found = all.firstOrNull { it.optString("id") == id }
        return if (found != null) {
            jsonResponse(200, JSONObject().apply {
                put("success", true)
                put("data", found)
            })
        } else {
            jsonResponse(404, JSONObject().apply {
                put("success", false)
                put("error", "Title not found")
            })
        }
    }

    private fun handleBollyStreamSearch(uri: Uri): WebResourceResponse {
        val q = uri.getQueryParameter("q")?.trim()?.lowercase() ?: ""
        val matches = (buildCuratedBollyStreamVault() + buildArchiveVault()).filter {
            q.isBlank() ||
                it.optString("cleanTitle").lowercase().contains(q) ||
                it.optString("title").lowercase().contains(q)
        }
        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("movies", JSONArray(matches))
        })
    }

    private fun handleArchiveCatalog(): WebResourceResponse {
        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("movies", JSONArray(buildArchiveVault()))
        })
    }

    private fun handleVegaCatalog(uri: Uri): WebResourceResponse {
        // Attempt live VegaMovies mirror first, fall back to Pingora dual-audio catalog if ISP-blocked
        val category = uri.getQueryParameter("category")?.lowercase()?.trim() ?: "latest"
        val page = uri.getQueryParameter("page")?.toIntOrNull()?.coerceIn(1, 10) ?: 1
        val path = when (category) {
            "webseries" -> if (page == 1) "/category/web-series/" else "/category/web-series/page/$page/"
            "action" -> if (page == 1) "/category/movies-by-genres/action/" else "/category/movies-by-genres/action/page/$page/"
            "south" -> if (page == 1) "/category/dual-audio-movies/" else "/category/dual-audio-movies/page/$page/"
            else -> if (page == 1) "/" else "/page/$page/"
        }

        for (mirror in KNOWN_VEGA_MIRRORS) {
            val res = fetchText("${mirror.removeSuffix("/")}$path", timeoutMs = 4500)
            if (res != null && res.first in 200..299 && res.second.length > 1000) {
                val movies = parseWordPressArticles(res.second, mirror, category)
                if (movies.length() > 0) {
                    return jsonResponse(200, JSONObject().apply {
                        put("success", true)
                        put("category", category)
                        put("movies", movies)
                    })
                }
            }
        }

        // Seamless fallback to Pingora structured index so VegaMovies never shows blank on ISP-blocked networks
        return handleHDHubCatalog(uri)
    }

    private fun handleVegaSearch(uri: Uri): WebResourceResponse {
        return handleHDHubSearch(uri)
    }

    private fun parseWordPressArticles(html: String, baseDomain: String, category: String): JSONArray {
        val movies = JSONArray()
        val seen = HashSet<String>()
        val articleRegex = Regex("""<article[^>]*>([\s\S]*?)</article>""", RegexOption.IGNORE_CASE)
        val linkRegex = Regex("""href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
        val titleRegex = Regex("""(?:title=["']([^"']+)["']|<h[23][^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>)""", RegexOption.IGNORE_CASE)
        val imgRegex = Regex("""(?:data-src|src)=["'](https?://[^"']+\.(?:jpg|jpeg|png|webp)[^"']*)["']""", RegexOption.IGNORE_CASE)

        for (match in articleRegex.findAll(html)) {
            if (movies.length() >= 24) break
            val block = match.groupValues[1]
            val href = linkRegex.find(block)?.groupValues?.get(1) ?: continue
            if (!seen.add(href)) continue
            val tMatch = titleRegex.find(block)
            val rawTitle = (tMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                ?: tMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() }) ?: continue
            val img = imgRegex.find(block)?.groupValues?.get(1)
                ?: "https://images.unsplash.com/photo-1536440136628-849c177e76a1?auto=format&fit=crop&w=400&q=80"

            val meta = parseTitleMetadata(rawTitle)
            movies.put(JSONObject().apply {
                put("id", "vega-${generateMovieId(href, movies.length())}")
                put("title", rawTitle.replace(Regex("<[^>]+>"), "").trim())
                put("cleanTitle", meta.cleanTitle)
                if (meta.year != null) put("year", meta.year)
                put("poster", img)
                put("url", href)
                put("category", category)
                put("languages", JSONArray(meta.languages))
                put("qualities", JSONArray(meta.qualities))
                put("isSeries", meta.isSeries)
            })
        }
        return movies
    }

    private fun parseM3uPlaylist(m3uText: String, defaultRegion: String, defaultLang: String): List<JSONObject> {
        val list = mutableListOf<JSONObject>()
        val lines = m3uText.lines()
        var currentMeta: String? = null
        val logoRegex = Regex("""tvg-logo="([^"]*)"""")
        val groupRegex = Regex("""group-title="([^"]*)"""")
        val idRegex = Regex("""tvg-id="([^"]*)"""")

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                currentMeta = line
            } else if (!line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://"))) {
                val meta = currentMeta
                currentMeta = null
                if (meta == null) continue

                val commaIdx = meta.lastIndexOf(',')
                val name = if (commaIdx != -1) meta.substring(commaIdx + 1).trim() else "Live Channel"
                if (name.isBlank()) continue

                val logo = logoRegex.find(meta)?.groupValues?.get(1) ?: ""
                val group = groupRegex.find(meta)?.groupValues?.get(1)?.split(";")?.firstOrNull()?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "General"
                val tvgId = idRegex.find(meta)?.groupValues?.get(1) ?: ""

                val lowerName = name.lowercase()
                val region = when {
                    lowerName.contains("haryana") || lowerName.contains("haryanvi") || lowerName.contains("kabaddi") -> "haryanvi"
                    lowerName.contains("punjab") || lowerName.contains("gurbani") || lowerName.contains("chardikla") -> "punjabi"
                    defaultRegion != "global" -> defaultRegion
                    else -> "english"
                }

                val resLabel = when {
                    lowerName.contains("1080") || lowerName.contains(" hd") -> "1080P"
                    lowerName.contains("720") -> "720P"
                    else -> "HD"
                }

                list.add(JSONObject().apply {
                    put("id", "iptv-live-${Math.abs(line.hashCode())}")
                    put("name", name)
                    put("tvgId", tvgId)
                    put("logo", logo)
                    put("group", group)
                    put("resolution", resLabel)
                    put("language", defaultLang)
                    put("country", if (region == "english") "INTL" else "IN")
                    put("region", region)
                    put("streamUrl", line)
                    put("isWorking", true)
                })
            }
        }
        return list
    }

    private fun getLiveIptvChannels(): List<JSONObject> {
        val now = System.currentTimeMillis()
        if (cachedIptvChannels.isNotEmpty() && (now - cachedIptvAtMs) < IPTV_CACHE_TTL_MS) {
            return cachedIptvChannels
        }

        synchronized(iptvCacheLock) {
            val nowLocked = System.currentTimeMillis()
            if (cachedIptvChannels.isNotEmpty() && (nowLocked - cachedIptvAtMs) < IPTV_CACHE_TTL_MS) {
                return cachedIptvChannels
            }

            val sources = listOf(
                Triple("https://iptv-org.github.io/iptv/languages/hin.m3u", "hindi", "Hindi"),
                Triple("https://iptv-org.github.io/iptv/languages/pan.m3u", "punjabi", "Punjabi"),
                Triple("https://iptv-org.github.io/iptv/countries/in.m3u", "hindi", "Hindi"),
                Triple("https://iptv-org.github.io/iptv/languages/eng.m3u", "english", "English")
            )

            val seenUrls = HashSet<String>()
            val merged = mutableListOf<JSONObject>()

            // Add curated verified channels first so instant-play Indian & regional channels appear on top
            for (ch in buildVerifiedIptvChannels()) {
                val u = ch.optString("streamUrl", "")
                if (u.isNotBlank() && seenUrls.add(u)) {
                    merged.add(ch)
                }
            }

            val pool = Executors.newFixedThreadPool(4)
            try {
                val tasks = sources.map { (srcUrl, region, lang) ->
                    pool.submit(Callable {
                        val resp = fetchText(srcUrl, timeoutMs = 6000)
                        if (resp != null && resp.first in 200..299 && resp.second.contains("#EXTINF")) {
                            parseM3uPlaylist(resp.second, region, lang).take(80)
                        } else {
                            emptyList()
                        }
                    })
                }
                for (task in tasks) {
                    try {
                        val parsed = task.get(7, TimeUnit.SECONDS)
                        for (ch in parsed) {
                            val u = ch.optString("streamUrl", "")
                            if (u.isNotBlank() && seenUrls.add(u)) {
                                merged.add(ch)
                            }
                        }
                    } catch (_: Exception) {}
                }
            } finally {
                pool.shutdownNow()
            }

            cachedIptvChannels = merged
            cachedIptvAtMs = System.currentTimeMillis()
            return merged
        }
    }

    private fun buildVerifiedIptvChannels(): List<JSONObject> {
        fun ch(id: String, name: String, logo: String, group: String, res: String, lang: String, region: String, url: String) =
            JSONObject().apply {
                put("id", id)
                put("name", name)
                put("tvgId", id)
                put("logo", logo)
                put("group", group)
                put("resolution", res)
                put("language", lang)
                put("country", if (region == "english") "INTL" else "IN")
                put("region", region)
                put("streamUrl", url)
                put("isWorking", true)
            }

        return listOf(
            ch("iptv-aajtak-hd", "Aaj Tak HD", "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_AAJ_TAK/images/LOGO_HD/image.png", "News", "1080P", "Hindi", "hindi", "https://feeds.intoday.in/aajtak/api/aajtakhd/master.m3u8"),
            ch("iptv-abpnews-hd", "ABP News HD", "https://dtil.tmsimg.com/assets/s158138_ld_h15_aa.png?lock=720x540", "News", "1080P", "Hindi", "hindi", "https://d1rc86nwwc9fag.cloudfront.net/vglive-sk-472500/abpnews/master.m3u8"),
            ch("iptv-9xjalwa-hd", "9X Jalwa HD", "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_9X_JALWA/images/LOGO_HD/image.png", "Music", "1080P", "Hindi", "hindi", "https://wiselp.wiseplayout.com/9X_Jalwa/master.m3u8"),
            ch("iptv-dd-sports", "DD Sports HD (Cricket & Indian Games)", "https://dtil.tmsimg.com/assets/s158255_ld_h15_aa.png?lock=720x540", "Sports", "1080P", "Hindi", "hindi", "https://d3qs3d2rkhfqrt.cloudfront.net/out/v1/b17adfe543354fdd8d189b110617cddd/index.m3u8"),
            ch("iptv-zee-delhi-ncr-haryana", "Zee Delhi NCR Haryana", "https://dtil.tmsimg.com/assets/GNLZZGG0023166M.png?lock=720x540", "News", "720P", "Haryanvi", "haryanvi", "https://vg-zeefta.akamaized.net/ptnr-yupptv/title-zeedelhincr/v1/master/611d79b11b77e2f571934fd80ca1413453772ac7/cc483a15-1b39-4642-872d-5d08d362ed01/main.m3u8"),
            ch("iptv-zee-punjab-haryana-hp", "Zee Punjab Haryana Himachal", "https://dtil.tmsimg.com/assets/GNLZZGG0022KHKS.png?lock=720x540", "News", "720P", "Haryanvi", "haryanvi", "https://vg-zeefta.akamaized.net/ptnr-yupptv/title-zeepunjabharyanahima/v1/master/611d79b11b77e2f571934fd80ca1413453772ac7/65eed269-2f3a-4dd0-ac89-d18959af28e3/main.m3u8"),
            ch("iptv-total-tv-haryana", "Total TV Haryana", "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_TOTAL_TV/images/LOGO_HD/image.png", "News", "576P", "Haryanvi", "haryanvi", "https://mumt04.tangotv.in/m18aqlK4TOTALTV/index.m3u8"),
            ch("iptv-andy-haryana", "Andy Haryana (Music & Ragni)", "https://i.imgur.com/rmCBD3e.png", "Culture", "576P", "Haryanvi", "haryanvi", "https://mumt03.tangotv.in/Dsly5z3HANDYHARYANA/index.m3u8"),
            ch("iptv-kabaddi-24x7", "Kabaddi 24x7 Live (Pro League)", "https://papaji.freetvindia.com/media/kabaddi_24x7.png", "Sports", "720P", "Haryanvi", "haryanvi", "https://samitaorigin.tangotv.in/KABADDI24X7/SAMITAORIGIN/index.m3u8"),
            ch("iptv-chardikla-timetv", "Chardikla Time TV", "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_CHARDIKLA_TIME_TV/images/LOGO_HD/image.png", "News", "1080P", "Punjabi", "punjabi", "https://chardikalagurbanitv.gigabitcdn.net/in-chardikala/chardikala-timetv/playlist.m3u8"),
            ch("iptv-chardikla-gurbani", "Chardikla Gurbani TV", "https://i.imgur.com/NXD8CPq.png", "Religious", "1080P", "Punjabi", "punjabi", "https://chardikalatimestv.gigabitcdn.net/in-chardikala/chardikala-gurbani-tv/playlist.m3u8"),
            ch("iptv-living-india-news", "Living India News Punjabi", "https://papaji.freetvindia.com/media/Living_India_News.png", "News", "1080P", "Punjabi", "punjabi", "https://livingindiaottlive.akamaized.net/livingindia/index.m3u8"),
            ch("iptv-eurosport-hd", "Eurosport HD (Tennis & Racing)", "https://dtil.tmsimg.com/assets/GNLZZGG002E9LQS.png?lock=720x540", "Sports", "720P", "English", "english", "https://drk6xq0vhn.gpcdn.net/live/euro_sports_hd_abr/index.m3u8"),
            ch("iptv-nasa-tv", "NASA TV Live (ISS Space Feed)", "https://images.unsplash.com/photo-1451187580459-43490279c0fa?auto=format&fit=crop&w=200&q=80", "Science", "1080P", "English", "english", "https://ntv1.akamaized.net/hls/live/2014075/NASA-NTV1-HLS/master.m3u8"),
            ch("iptv-dd-india", "DD India International HD", "https://dtil.tmsimg.com/assets/s158140_ld_h15_aa.png?lock=720x540", "News", "1080P", "English", "english", "https://d2lk5u59tns74c.cloudfront.net/out/v1/500a6b45f5ae41dda445d912b59eaa09/index.m3u8"),
            ch("iptv-cna-news", "CNA 24/7 International News", "https://i.imgur.com/YjF459T.png", "News", "1080P", "English", "english", "https://d2e1asnsl7br7b.cloudfront.net/7782e205e72f43aeb4a48ec97f66e384/index.m3u8")
        )
    }

    private fun handleIptvChannels(uri: Uri): WebResourceResponse {
        val region = uri.getQueryParameter("region")?.lowercase()?.trim() ?: "all-selected"
        val genre = uri.getQueryParameter("genre")?.lowercase()?.trim() ?: "all"
        val all = getLiveIptvChannels()

        var filtered = all
        if (region != "all-selected" && region != "all-global" && region != "all") {
            filtered = filtered.filter { it.optString("region", "").equals(region, ignoreCase = true) }
        }
        if (genre != "all") {
            filtered = filtered.filter {
                val g = it.optString("group", "").lowercase()
                val n = it.optString("name", "").lowercase()
                g.contains(genre) || (genre == "entertainment" && (g.contains("movie") || g.contains("cinema") || g.contains("general"))) ||
                    (genre == "sports" && (g.contains("sport") || n.contains("sport") || n.contains("cricket") || n.contains("kabaddi")))
            }
        }

        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("region", region)
            put("genre", genre)
            put("total", filtered.size)
            put("channels", JSONArray(filtered))
        })
    }

    private fun handleWebExtract(uri: Uri): WebResourceResponse {
        val targetUrl = uri.getQueryParameter("url")?.trim() ?: ""
        if (targetUrl.isBlank() || !isSafePublicUrl(targetUrl)) {
            return jsonResponse(400, JSONObject().apply {
                put("success", false)
                put("error", "Please enter a valid public http(s) video or webpage URL.")
            })
        }

        if (Regex("\\.(mp4|m3u8|webm|ogg|mov)(\\?.*)?$", RegexOption.IGNORE_CASE).containsMatchIn(targetUrl)) {
            val isHls = Regex("\\.m3u8(\\?.*)?$", RegexOption.IGNORE_CASE).containsMatchIn(targetUrl)
            val fileName = targetUrl.substringBefore('?').substringAfterLast('/').ifBlank { "Web Video Stream" }
            return jsonResponse(200, JSONObject().apply {
                put("success", true)
                put("data", JSONObject().apply {
                    put("title", fileName.replace('-', ' ').replace('_', ' '))
                    put("description", "Direct media stream ready for Android TV playback")
                    put("sourceUrl", targetUrl)
                    put("streamUrl", targetUrl)
                    put("format", if (isHls) "HLS / m3u8" else "Direct MP4/WebM")
                    put("resolution", if (isHls) "Adaptive HLS" else "Direct Stream")
                    put("thumbnail", "")
                })
            })
        }

        val resp = fetchText(targetUrl, timeoutMs = 7000)
        if (resp == null || resp.first !in 200..299) {
            return jsonResponse(502, JSONObject().apply {
                put("success", false)
                put("error", "Unable to reach the requested webpage.")
            })
        }

        val html = resp.second
        val title = Regex("""<meta\s+property=["']og:title["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.trim()
            ?: "Extracted Web Video"
        val thumb = Regex("""<meta\s+property=["']og:image["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1) ?: ""

        val hlsUrl = Regex("""https?://[^\s"'\\]+\.m3u8[^\s"'\\]*""", RegexOption.IGNORE_CASE).find(html)?.value
        val mp4Url = Regex("""https?://[^\s"'\\]+\.mp4[^\s"'\\]*""", RegexOption.IGNORE_CASE).find(html)?.value
        val foundStream = hlsUrl ?: mp4Url ?: ""

        if (foundStream.isBlank()) {
            return jsonResponse(422, JSONObject().apply {
                put("success", false)
                put("error", "No direct playable video stream (.m3u8 or .mp4) found on that page.")
            })
        }

        return jsonResponse(200, JSONObject().apply {
            put("success", true)
            put("data", JSONObject().apply {
                put("title", title)
                put("description", "Extracted stream from $targetUrl")
                put("sourceUrl", targetUrl)
                put("streamUrl", foundStream)
                put("format", if (hlsUrl != null) "HLS / m3u8" else "MP4 Stream")
                put("resolution", "HD Stream")
                put("thumbnail", thumb)
            })
        })
    }
}

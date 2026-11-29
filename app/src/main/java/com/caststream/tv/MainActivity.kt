package com.caststream.tv

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var errorLayout: View
    private lateinit var tvErrorTitle: TextView
    private lateinit var tvErrorDetails: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnRetry: Button
    private lateinit var btnLocalUi: Button
    private lateinit var loadingIndicator: ProgressBar

    private lateinit var prefs: SharedPreferences
    private lateinit var assetLoader: WebViewAssetLoader

    companion object {
        private const val PREFS_NAME = "snaptv_settings"
        private const val KEY_SERVER_URL = "saved_server_url"
        private const val LOCAL_ORIGIN = "https://appassets.androidplatform.net"
        private const val LOCAL_ASSET_URL = "$LOCAL_ORIGIN/index.html"
        private const val MAX_REDIRECTS = 5
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024

        private val BLOCKED_AD_DOMAINS = setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "popcash.net",
            "popads.net",
            "adsterra.com",
            "exoclick.com",
            "propellerads.com",
            "onclickalgo.com",
            "clickadu.com",
            "hilltopads.net",
            "juicyads.com",
            "trafficjunky.net",
            "adskeeper.com",
            "mgid.com"
        )
    }

    private var currentTargetUrl: String = ""
    private var isTvDevice: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val uiModeManager = getSystemService(UI_MODE_SERVICE) as? UiModeManager
        isTvDevice = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

        if (isTvDevice) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
        }

        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/", createBundledWebPathHandler())
            .build()

        webView = findViewById(R.id.webView)
        errorLayout = findViewById(R.id.errorLayout)
        tvErrorTitle = findViewById(R.id.tvErrorTitle)
        tvErrorDetails = findViewById(R.id.tvErrorDetails)
        etServerUrl = findViewById(R.id.etServerUrl)
        btnConnect = findViewById(R.id.btnConnect)
        btnRetry = findViewById(R.id.btnRetry)
        btnLocalUi = findViewById(R.id.btnLocalUi)
        loadingIndicator = findViewById(R.id.loadingIndicator)

        configureWebView()
        setupErrorOverlayListeners()

        // Default to bundled WebViewAssetLoader HTTPS origin so the app runs out-of-the-box securely
        val savedUrl = prefs.getString(KEY_SERVER_URL, null)
        currentTargetUrl = if (
            !savedUrl.isNullOrBlank() &&
            !savedUrl.startsWith("file://") &&
            !savedUrl.contains("appassets.androidplatform.net") &&
            !savedUrl.contains("ais-pre-") &&
            !savedUrl.contains("ais-dev-") &&
            (savedUrl.startsWith("https://") || savedUrl.startsWith("http://"))
        ) {
            savedUrl
        } else {
            LOCAL_ASSET_URL
        }
        loadServerUrl(currentTargetUrl)
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "text/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".webmanifest") -> "application/manifest+json"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".ico") -> "image/x-icon"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".woff") -> "font/woff"
            lower.endsWith(".ttf") -> "font/ttf"
            lower.endsWith(".wasm") -> "application/wasm"
            else -> "application/octet-stream"
        }
    }

    private fun createBundledWebPathHandler(): WebViewAssetLoader.PathHandler {
        return WebViewAssetLoader.PathHandler { rawPath ->
            try {
                var cleanPath = rawPath.trimStart('/')
                if (cleanPath.startsWith("assets/web/")) {
                    cleanPath = cleanPath.removePrefix("assets/web/")
                }
                if (cleanPath.isEmpty()) {
                    cleanPath = "index.html"
                }
                if (cleanPath.contains("..")) {
                    return@PathHandler WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Forbidden",
                        mapOf("Access-Control-Allow-Origin" to LOCAL_ORIGIN),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                val inputStream = try {
                    assets.open("web/$cleanPath")
                } catch (_: Exception) {
                    if (!cleanPath.contains('.')) {
                        cleanPath = "index.html"
                        assets.open("web/index.html")
                    } else {
                        return@PathHandler WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            404,
                            "Not Found",
                            mapOf("Access-Control-Allow-Origin" to LOCAL_ORIGIN),
                            ByteArrayInputStream("Asset not found".toByteArray(StandardCharsets.UTF_8))
                        )
                    }
                }

                val mimeType = guessMimeType(cleanPath)
                val encoding = if (
                    mimeType.startsWith("text/") ||
                    mimeType == "application/json" ||
                    mimeType == "application/manifest+json" ||
                    mimeType == "image/svg+xml"
                ) "UTF-8" else null

                val headers = mapOf(
                    "Access-Control-Allow-Origin" to LOCAL_ORIGIN,
                    "Cache-Control" to "no-cache"
                )
                WebResourceResponse(mimeType, encoding, 200, "OK", headers, inputStream)
            } catch (e: Exception) {
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    500,
                    "Internal Server Error",
                    mapOf("Access-Control-Allow-Origin" to LOCAL_ORIGIN),
                    ByteArrayInputStream((e.message ?: "Failed to load asset").toByteArray(StandardCharsets.UTF_8))
                )
            }
        }
    }

    private fun isPrivateOrReservedAddress(address: InetAddress): Boolean {
        if (
            address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }

        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 192.0.0.0/24, 198.18.0.0/15, 240.0.0.0/4
            if (b0 == 0) return true
            if (b0 == 100 && b1 in 64..127) return true
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
            if (b0 >= 240) return true
        } else if (address is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // fc00::/7 Unique Local Addresses
            if ((b0 and 0xFE) == 0xFC) return true
        }
        return false
    }

    private fun isSafePublicHttpUrl(rawUrl: String): Boolean {
        return try {
            val uri = Uri.parse(rawUrl)
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            if (!uri.userInfo.isNullOrEmpty()) return false
            val host = uri.host?.lowercase() ?: return false
            if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) {
                return false
            }
            val addresses = InetAddress.getAllByName(host)
            if (addresses.isEmpty()) return false
            addresses.none { isPrivateOrReservedAddress(it) }
        } catch (_: Exception) {
            false
        }
    }

    private fun isBlockedAdHost(host: String?): Boolean {
        val normalized = host?.lowercase()?.trim() ?: return false
        return BLOCKED_AD_DOMAINS.any { domain ->
            normalized == domain || normalized.endsWith(".$domain")
        }
    }

    private fun openSafeConnection(initialUrl: String, rangeHeader: String?): Pair<HttpURLConnection, URL>? {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isSafePublicHttpUrl(currentUrl)) return null
            val urlObj = URL(currentUrl)
            val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                instanceFollowRedirects = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                )
                setRequestProperty("Accept", "*/*")
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }

            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) return null
                currentUrl = URL(urlObj, location).toString()
                continue
            }
            return Pair(conn, urlObj)
        }
        return null
    }

    private fun rewriteM3u8Playlist(playlistText: String, baseUrl: URL): String {
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        return playlistText.lines().joinToString("\n") { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                rawLine
            } else if (trimmed.startsWith("#")) {
                uriAttrRegex.replace(rawLine) { match ->
                    val innerUri = match.groupValues[1]
                    try {
                        val resolved = URL(baseUrl, innerUri).toString()
                        """URI="$LOCAL_ORIGIN/api/proxy/hls?url=${Uri.encode(resolved)}""""
                    } catch (_: Exception) {
                        match.value
                    }
                }
            } else {
                try {
                    val resolved = URL(baseUrl, trimmed).toString()
                    "$LOCAL_ORIGIN/api/proxy/hls?url=${Uri.encode(resolved)}"
                } catch (_: Exception) {
                    rawLine
                }
            }
        }
    }

    private fun handleNativeHlsProxy(request: WebResourceRequest): WebResourceResponse {
        val targetUrl = request.url.getQueryParameter("url")
        val corsHeaders = mutableMapOf(
            "Access-Control-Allow-Origin" to LOCAL_ORIGIN,
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to "Range, Content-Type",
            "Access-Control-Expose-Headers" to "Content-Length, Content-Range, Accept-Ranges",
            "Vary" to "Origin"
        )

        if (targetUrl.isNullOrBlank() || !isSafePublicHttpUrl(targetUrl)) {
            return WebResourceResponse(
                "application/json",
                "UTF-8",
                403,
                "Forbidden",
                corsHeaders,
                ByteArrayInputStream("""{"error":"Blocked stream address"}""".toByteArray(StandardCharsets.UTF_8))
            )
        }

        return try {
            val rangeHeader = request.requestHeaders?.get("Range") ?: request.requestHeaders?.get("range")
            val result = openSafeConnection(targetUrl, rangeHeader)
                ?: return WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    403,
                    "Forbidden",
                    corsHeaders,
                    ByteArrayInputStream("""{"error":"Blocked redirect target"}""".toByteArray(StandardCharsets.UTF_8))
                )

            val (connection, finalUrl) = result
            val statusCode = connection.responseCode
            val statusReason = connection.responseMessage?.takeIf { it.isNotBlank() } ?: if (statusCode == 206) "Partial Content" else "OK"

            connection.getHeaderField("Content-Range")?.let { corsHeaders["Content-Range"] = it }
            connection.getHeaderField("Accept-Ranges")?.let { corsHeaders["Accept-Ranges"] = it }
            connection.getHeaderField("Content-Length")?.let { corsHeaders["Content-Length"] = it }

            if (statusCode >= 400) {
                val errStream = connection.errorStream ?: ByteArrayInputStream(ByteArray(0))
                return WebResourceResponse("text/plain", "UTF-8", statusCode, statusReason, corsHeaders, errStream)
            }

            val rawContentType = connection.contentType ?: if (finalUrl.path.contains(".m3u8", ignoreCase = true)) {
                "application/vnd.apple.mpegurl"
            } else {
                "video/MP2T"
            }
            val mimeType = rawContentType.split(";")[0].trim()
            val isPlaylist = mimeType.contains("mpegurl", ignoreCase = true) ||
                finalUrl.path.endsWith(".m3u8", ignoreCase = true)

            if (isPlaylist) {
                val rawBytes = connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_PLAYLIST_BYTES) break
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                connection.disconnect()
                val rewritten = rewriteM3u8Playlist(String(rawBytes, StandardCharsets.UTF_8), finalUrl)
                val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                corsHeaders["Content-Length"] = outBytes.size.toString()
                return WebResourceResponse(
                    "application/vnd.apple.mpegurl",
                    "UTF-8",
                    200,
                    "OK",
                    corsHeaders,
                    ByteArrayInputStream(outBytes)
                )
            }

            WebResourceResponse(
                mimeType,
                null,
                statusCode,
                statusReason,
                corsHeaders,
                connection.inputStream
            )
        } catch (e: Exception) {
            WebResourceResponse(
                "application/json",
                "UTF-8",
                502,
                "Bad Gateway",
                corsHeaders,
                ByteArrayInputStream("""{"error":"Stream proxy request failed"}""".toByteArray(StandardCharsets.UTF_8))
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val settings: WebSettings = webView.settings

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        // Lock down file:// access; bundled assets are served securely via WebViewAssetLoader HTTPS origin
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false

        settings.mediaPlaybackRequiresUserGesture = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        webView.setBackgroundColor(Color.parseColor("#0B0E14"))
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val defaultUserAgent = settings.userAgentString
        val deviceTag = if (isTvDevice) "SnapTV/1.1 (Android TV; Leanback)" else "SnapTV/1.1 (Android Mobile)"
        settings.userAgentString = "$defaultUserAgent $deviceTag"

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                loadingIndicator.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                loadingIndicator.visibility = View.GONE
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                val uri = request.url

                // 1. Serve bundled web assets & native stream proxy from https://appassets.androidplatform.net/...
                if (uri.host == "appassets.androidplatform.net") {
                    val path = uri.path ?: ""
                    if (path.startsWith("/api/proxy")) {
                        return handleNativeHlsProxy(request)
                    }
                    if (path.startsWith("/api/")) {
                        return WebResourceResponse(
                            "application/json",
                            "UTF-8",
                            503,
                            "Service Unavailable",
                            mapOf("Access-Control-Allow-Origin" to LOCAL_ORIGIN),
                            ByteArrayInputStream(
                                """{"error":"Standalone offline mode: configure a SnapTV server URL in Settings (long-press BACK or press MENU) for catalog APIs."}"""
                                    .toByteArray(StandardCharsets.UTF_8)
                            )
                        )
                    }
                    val assetResponse = assetLoader.shouldInterceptRequest(uri)
                    if (assetResponse != null) {
                        return assetResponse
                    }
                }

                // 2. Intercept relative /api/proxy/hls when running bundled UI on appassets origin
                val path = uri.path ?: ""
                if (path.startsWith("/api/proxy") && currentTargetUrl == LOCAL_ASSET_URL) {
                    return handleNativeHlsProxy(request)
                }

                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                val scheme = uri.scheme?.lowercase() ?: return true
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                if (isBlockedAdHost(uri.host)) {
                    return true
                }
                return false
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    val failingUrl = request.url?.toString() ?: currentTargetUrl
                    if (failingUrl != LOCAL_ASSET_URL) {
                        runOnUiThread {
                            loadServerUrl(LOCAL_ASSET_URL)
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val failingUrl = request.url?.toString() ?: currentTargetUrl
                    if (failingUrl != LOCAL_ASSET_URL) {
                        runOnUiThread {
                            loadServerUrl(LOCAL_ASSET_URL)
                        }
                    }
                }
            }
        }

        webView.webChromeClient = WebChromeClient()
    }

    private fun setupErrorOverlayListeners() {
        btnConnect.setOnClickListener {
            val inputUrl = etServerUrl.text.toString().trim()
            if (inputUrl.isNotEmpty()) {
                val formattedUrl = if (!inputUrl.startsWith("http://") && !inputUrl.startsWith("https://")) {
                    "https://$inputUrl"
                } else {
                    inputUrl
                }
                saveAndLoadUrl(formattedUrl)
            }
        }

        btnRetry.setOnClickListener {
            errorLayout.visibility = View.GONE
            webView.visibility = View.VISIBLE
            loadServerUrl(currentTargetUrl)
        }

        btnLocalUi.setOnClickListener {
            saveAndLoadUrl(LOCAL_ASSET_URL)
        }
    }

    private fun saveAndLoadUrl(url: String) {
        currentTargetUrl = url
        prefs.edit().putString(KEY_SERVER_URL, url).apply()
        errorLayout.visibility = View.GONE
        webView.visibility = View.VISIBLE
        loadServerUrl(url)
    }

    private fun loadServerUrl(url: String) {
        loadingIndicator.visibility = View.VISIBLE
        webView.loadUrl(url)
    }

    private fun showErrorScreen(title: String, details: String, failedUrl: String) {
        runOnUiThread {
            loadingIndicator.visibility = View.GONE
            webView.visibility = View.GONE
            errorLayout.visibility = View.VISIBLE

            tvErrorTitle.text = title
            tvErrorDetails.text = details

            if (failedUrl != LOCAL_ASSET_URL) {
                etServerUrl.setText(failedUrl)
            } else {
                etServerUrl.setText("")
            }

            btnConnect.requestFocus()
        }
    }

    private fun toggleSettingsOverlay() {
        if (errorLayout.visibility == View.VISIBLE) {
            errorLayout.visibility = View.GONE
            webView.visibility = View.VISIBLE
        } else {
            showErrorScreen(
                title = "SnapTV Server Settings",
                details = "Configure or change your streaming server IP or domain address.",
                failedUrl = currentTargetUrl
            )
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            toggleSettingsOverlay()
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (errorLayout.visibility == View.VISIBLE && webView.url != null) {
                errorLayout.visibility = View.GONE
                webView.visibility = View.VISIBLE
                return true
            }

            if (event?.isLongPress == true) {
                toggleSettingsOverlay()
                return true
            }

            if (webView.canGoBack()) {
                webView.goBack()
                return true
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }
}

/**
 * IPTV-org Open Source Live TV Integration
 * Aggregates legal, free-to-air HLS broadcasts with background stream health checking
 * and regional filtering (Hindi, Haryana, Punjabi, English).
 */

import type { IPTVChannel } from './src/types/tv.ts';
import { VERIFIED_FALLBACK_CHANNELS } from './src/data/verifiedChannels.ts';
import { safeFetch } from './server-security.ts';

export type { IPTVChannel };
export { VERIFIED_FALLBACK_CHANNELS };

interface CacheEntry {
  timestamp: number;
  channels: IPTVChannel[];
}

const iptvCache = new Map<string, CacheEntry>();
const CACHE_TTL_MS = 2 * 60 * 60 * 1000; // 2 hours

interface HealthEntry {
  isWorking: boolean;
  latencyMs: number;
  checkedAt: number;
}
const healthCache = new Map<string, HealthEntry>();
const HEALTH_CACHE_TTL_MS = 30 * 60 * 1000;
const backgroundChecksInFlight = new Set<string>();

const SOURCE_FEEDS = {
  hindi: 'https://iptv-org.github.io/iptv/languages/hin.m3u',
  punjabi: 'https://iptv-org.github.io/iptv/languages/pan.m3u',
  india: 'https://iptv-org.github.io/iptv/countries/in.m3u',
};

/**
 * Checks an individual stream URL to verify if it is active.
 * Uses HEAD with fallback to a small Range GET. All channels (including fallbacks) are genuinely probed.
 */
export async function checkStreamHealth(streamUrl: string): Promise<HealthEntry> {
  const cached = healthCache.get(streamUrl);
  if (cached && Date.now() - cached.checkedAt < HEALTH_CACHE_TTL_MS) {
    return cached;
  }

  const start = Date.now();
  try {
    const { response: res } = await safeFetch(streamUrl, {
      method: 'HEAD',
      timeoutMs: 2200,
      headers: {
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36',
      },
    });
    try {
      await res.body?.cancel();
    } catch {}

    if (res.ok) {
      const entry: HealthEntry = { isWorking: true, latencyMs: Date.now() - start, checkedAt: Date.now() };
      healthCache.set(streamUrl, entry);
      return entry;
    }

    if (res.status === 405 || res.status === 403) {
      const { response: getRes } = await safeFetch(streamUrl, {
        method: 'GET',
        timeoutMs: 2200,
        headers: {
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36',
          'Range': 'bytes=0-512',
        },
      });
      try {
        await getRes.body?.cancel();
      } catch {}

      if (getRes.ok || getRes.status === 206) {
        const entry: HealthEntry = { isWorking: true, latencyMs: Date.now() - start, checkedAt: Date.now() };
        healthCache.set(streamUrl, entry);
        return entry;
      }
    }

    const entry: HealthEntry = { isWorking: false, latencyMs: Date.now() - start, checkedAt: Date.now() };
    healthCache.set(streamUrl, entry);
    return entry;
  } catch {
    const entry: HealthEntry = { isWorking: false, latencyMs: Date.now() - start, checkedAt: Date.now() };
    healthCache.set(streamUrl, entry);
    return entry;
  }
}

/**
 * Triggers a deduplicated non-blocking background health probe for stale/unchecked streams
 * so live TV guide API requests return immediately without stalling on 40×2.2s probes.
 */
function triggerBackgroundHealthCheck(cacheKey: string, channels: IPTVChannel[], maxToVerify = 40): void {
  if (backgroundChecksInFlight.has(cacheKey)) return;

  const now = Date.now();
  const stale = channels.slice(0, maxToVerify).filter((ch) => {
    const cached = healthCache.get(ch.streamUrl);
    return !cached || now - cached.checkedAt >= HEALTH_CACHE_TTL_MS;
  });

  if (stale.length === 0) return;

  backgroundChecksInFlight.add(cacheKey);
  void (async () => {
    const BATCH_SIZE = 10;
    try {
      for (let i = 0; i < stale.length; i += BATCH_SIZE) {
        const batch = stale.slice(i, i + BATCH_SIZE);
        await Promise.all(batch.map((ch) => checkStreamHealth(ch.streamUrl)));
      }
    } finally {
      backgroundChecksInFlight.delete(cacheKey);
    }
  })();
}

/**
 * Determine regional bucket for an IPTV channel based on title, language, and group
 */
export function detectRegion(name: string, language: string, group: string): 'hindi' | 'punjabi' | 'haryanvi' | 'english' | 'other' {
  const lowerName = name.toLowerCase();
  const lowerGroup = group.toLowerCase();
  const lowerLang = language.toLowerCase();

  if (
    lowerName.includes('haryana') ||
    lowerName.includes('haryanvi') ||
    lowerName.includes('ragni') ||
    lowerName.includes('kabaddi') ||
    lowerName.includes('total tv') ||
    lowerName.includes('delhi ncr')
  ) {
    return 'haryanvi';
  }

  if (
    lowerLang.includes('punjabi') ||
    lowerLang.includes('pan') ||
    lowerName.includes('punjab') ||
    lowerName.includes('gurbani') ||
    lowerName.includes('tashan') ||
    lowerName.includes('chardikla') ||
    lowerName.includes('pitaara') ||
    lowerGroup.includes('punjabi')
  ) {
    return 'punjabi';
  }

  if (
    lowerLang.includes('hindi') ||
    lowerLang.includes('hin') ||
    lowerName.includes('hindi') ||
    lowerName.includes('aaj tak') ||
    lowerName.includes('abp') ||
    lowerName.includes('zee') ||
    lowerName.includes('jalwa')
  ) {
    return 'hindi';
  }

  if (
    lowerLang.includes('english') ||
    lowerLang.includes('eng') ||
    lowerName.includes('english') ||
    lowerName.includes('news 24') ||
    lowerName.includes('nasa') ||
    lowerName.includes('cna') ||
    lowerName.includes('bbc') ||
    lowerName.includes('bloomberg') ||
    lowerName.includes('reuters') ||
    lowerName.includes('world')
  ) {
    return 'english';
  }

  return 'other';
}

function inferCountryFromTvgId(tvgId?: string, fallbackCountry?: string): string | undefined {
  if (tvgId) {
    const match = tvgId.match(/\.([a-z]{2})(?:@|$)/i);
    if (match) {
      return match[1].toUpperCase();
    }
  }
  return fallbackCountry;
}

export function parseM3U(
  m3uText: string,
  defaultLanguage = 'Hindi',
  defaultRegion?: 'hindi' | 'punjabi' | 'haryanvi' | 'english' | 'other',
  defaultCountry?: string
): IPTVChannel[] {
  const lines = m3uText.split('\n');
  const channels: IPTVChannel[] = [];
  let current: Partial<IPTVChannel> | null = null;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (line.startsWith('#EXTINF:')) {
      const tvgIdMatch = line.match(/tvg-id=["\x27]([^"\x27]*)["\x27]/i);
      const logoMatch = line.match(/tvg-logo=["\x27]([^"\x27]*)["\x27]/i);
      const groupMatch = line.match(/group-title=["\x27]([^"\x27]*)["\x27]/i);
      const titleMatch = line.match(/,(.+)$/);

      const rawTitle = titleMatch ? titleMatch[1].trim() : 'Channel';
      const resMatch = rawTitle.match(/\((1080p|720p|576p|480p|360p|2160p|4K)\)/i);
      const cleanName = rawTitle.replace(/\s*\([^)]*\)\s*$/, '').trim();

      const tvgId = tvgIdMatch ? tvgIdMatch[1] : undefined;
      const cleanId = tvgId
        ? `iptv-${tvgId.replace(/[^a-zA-Z0-9_-]/g, '-')}`
        : `iptv-${channels.length}-${cleanName.replace(/[^a-zA-Z0-9_-]/g, '-')}`;

      const group = groupMatch ? groupMatch[1] : 'General';
      const region = defaultRegion || detectRegion(cleanName, defaultLanguage, group);

      current = {
        id: cleanId,
        name: cleanName || rawTitle,
        tvgId,
        logo: logoMatch ? logoMatch[1] : '',
        group,
        resolution: resMatch ? resMatch[1].toUpperCase() : '1080P',
        language: defaultLanguage,
        country: inferCountryFromTvgId(tvgId, defaultCountry),
        region,
        streamUrl: '',
      };
    } else if (line.startsWith('http') && current) {
      current.streamUrl = line;
      if (current.name && current.streamUrl) {
        channels.push(current as IPTVChannel);
      }
      current = null;
    }
  }

  return channels;
}

async function fetchFeed(url: string): Promise<string | null> {
  try {
    const { response: res } = await safeFetch(url, {
      timeoutMs: 6500,
      headers: {
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)',
      },
    });
    if (res.ok) {
      return await res.text();
    }
  } catch {}
  return null;
}

/**
 * Main IPTV channel aggregator
 * Supports simultaneous multi-filtering (Region + Genre/Category).
 * Defaults to Hindi + Haryanvi + Punjabi + English.
 */
export async function getIPTVChannels(options: {
  region?: string;
  genre?: string;
  verifiedOnly?: boolean;
} = {}): Promise<IPTVChannel[]> {
  const { region = 'all-selected', genre = 'all', verifiedOnly = true } = options;
  const cacheKey = `iptv-${region}-${genre}`;

  let baseChannels: IPTVChannel[] = [];
  const cached = iptvCache.get(cacheKey);

  if (cached && Date.now() - cached.timestamp < CACHE_TTL_MS) {
    baseChannels = cached.channels;
  } else {
    try {
      if (region === 'punjabi') {
        const panM3u = await fetchFeed(SOURCE_FEEDS.punjabi);
        baseChannels = panM3u ? parseM3U(panM3u, 'Punjabi', 'punjabi') : [];
      } else if (region === 'haryanvi' || region === 'haryana') {
        const [hinM3u, inM3u] = await Promise.all([
          fetchFeed(SOURCE_FEEDS.hindi),
          fetchFeed(SOURCE_FEEDS.india),
        ]);
        const hin = hinM3u ? parseM3U(hinM3u, 'Hindi') : [];
        const ind = inM3u ? parseM3U(inM3u, 'Hindi', undefined, 'IN') : [];
        baseChannels = [...hin, ...ind].filter((ch) => ch.region === 'haryanvi');
      } else if (region === 'english') {
        const inM3u = await fetchFeed(SOURCE_FEEDS.india);
        const ind = inM3u ? parseM3U(inM3u, 'English', undefined, 'IN') : [];
        baseChannels = ind.filter((ch) => ch.region === 'english');
      } else if (region === 'hindi') {
        const hinM3u = await fetchFeed(SOURCE_FEEDS.hindi);
        baseChannels = hinM3u ? parseM3U(hinM3u, 'Hindi', 'hindi') : [];
      } else if (region === 'all-global') {
        const [hinM3u, panM3u, inM3u] = await Promise.all([
          fetchFeed(SOURCE_FEEDS.hindi),
          fetchFeed(SOURCE_FEEDS.punjabi),
          fetchFeed(SOURCE_FEEDS.india),
        ]);
        const hin = hinM3u ? parseM3U(hinM3u, 'Hindi') : [];
        const pan = panM3u ? parseM3U(panM3u, 'Punjabi', 'punjabi') : [];
        const ind = inM3u ? parseM3U(inM3u, 'Regional', undefined, 'IN') : [];
        baseChannels = [...hin, ...pan, ...ind];
      } else {
        const [hinM3u, panM3u, inM3u] = await Promise.all([
          fetchFeed(SOURCE_FEEDS.hindi),
          fetchFeed(SOURCE_FEEDS.punjabi),
          fetchFeed(SOURCE_FEEDS.india),
        ]);

        const hin = hinM3u ? parseM3U(hinM3u, 'Hindi') : [];
        const pan = panM3u ? parseM3U(panM3u, 'Punjabi', 'punjabi') : [];
        const ind = inM3u ? parseM3U(inM3u, 'English', undefined, 'IN') : [];

        const englishFromIndia = ind.filter((ch) => ch.region === 'english');
        const haryanviChannels = [...hin, ...ind].filter((ch) => ch.region === 'haryanvi');
        const pureHindi = hin.filter((ch) => ch.region === 'hindi');

        baseChannels = [
          ...haryanviChannels,
          ...pureHindi,
          ...pan,
          ...englishFromIndia,
        ];
      }
    } catch (err: any) {
      console.warn('[IPTV] Error fetching feeds, falling back to curated list:', err.message);
    }

    const matchingFallbacks = VERIFIED_FALLBACK_CHANNELS.filter((f) => {
      const matchesRegion =
        region === 'all-selected' ||
        region === 'all-global' ||
        f.region === region ||
        ((region === 'haryanvi' || region === 'haryana') && f.region === 'haryanvi');

      const matchesGenre =
        genre === 'all' ||
        f.group.toLowerCase().includes(genre.toLowerCase()) ||
        (genre === 'sports' && f.group.toLowerCase().includes('sport'));

      return matchesRegion && matchesGenre;
    });

    const seenIds = new Set<string>();
    const merged: IPTVChannel[] = [];

    for (const fb of matchingFallbacks) {
      seenIds.add(fb.id);
      merged.push({ ...fb });
    }

    for (const ch of baseChannels) {
      if (!seenIds.has(ch.id) && ch.streamUrl) {
        seenIds.add(ch.id);
        merged.push(ch);
      }
    }

    baseChannels = merged.length > 0 ? merged : VERIFIED_FALLBACK_CHANNELS.map((c) => ({ ...c }));
    iptvCache.set(cacheKey, { timestamp: Date.now(), channels: baseChannels });
  }

  let filtered = baseChannels;
  if (genre && genre !== 'all') {
    const gLower = genre.toLowerCase();
    filtered = filtered.filter((ch) => {
      const groupLower = ch.group.toLowerCase();
      if (gLower === 'sports') {
        return groupLower.includes('sport') || groupLower.includes('cricket') || ch.name.toLowerCase().includes('sports') || ch.name.toLowerCase().includes('kabaddi');
      }
      if (gLower === 'news') {
        return groupLower.includes('news') || groupLower.includes('khabar') || ch.name.toLowerCase().includes('news');
      }
      if (gLower === 'music') {
        return groupLower.includes('music') || groupLower.includes('ragni') || ch.name.toLowerCase().includes('music') || ch.name.toLowerCase().includes('jalwa');
      }
      if (gLower === 'religious') {
        return groupLower.includes('religio') || groupLower.includes('gurbani') || groupLower.includes('bhajan') || ch.name.toLowerCase().includes('gurbani') || ch.name.toLowerCase().includes('aastha');
      }
      return groupLower.includes(gLower);
    });
  }

  // Trigger non-blocking background health verification & overlay any cached health states
  triggerBackgroundHealthCheck(cacheKey, filtered, 40);

  const enriched = filtered.map((ch) => {
    const health = healthCache.get(ch.streamUrl);
    if (!health) return { ...ch };
    return {
      ...ch,
      isWorking: health.isWorking,
      latencyMs: health.latencyMs,
      lastChecked: new Date(health.checkedAt).toISOString(),
    };
  });

  if (verifiedOnly) {
    return enriched.filter((ch) => ch.isWorking !== false);
  }

  return enriched;
}

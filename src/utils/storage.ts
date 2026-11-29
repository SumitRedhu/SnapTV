/**
 * Unified SnapTV localStorage wrapper with automatic one-time migration
 * from legacy `caststream_*` keys so existing users keep their watchlist,
 * favorites, mirror preference, and watch history.
 */

export const STORAGE_KEYS = {
  WATCHLIST: 'snaptv_tv_watchlist',
  HDHUB_DOMAIN: 'snaptv_hdhub_domain',
  RECENT_WATCHED: 'snaptv_recent_watched',
  IPTV_FAVORITES: 'snaptv_iptv_favorites',
} as const;

const LEGACY_KEY_MAP: Record<string, string> = {
  [STORAGE_KEYS.WATCHLIST]: 'caststream_tv_watchlist',
  [STORAGE_KEYS.HDHUB_DOMAIN]: 'caststream_hdhub_domain',
  [STORAGE_KEYS.RECENT_WATCHED]: 'caststream_recent_watched',
  [STORAGE_KEYS.IPTV_FAVORITES]: 'caststream_iptv_favorites',
};

export function readStorage(key: string): string | null {
  try {
    const current = localStorage.getItem(key);
    if (current !== null) return current;

    const legacyKey = LEGACY_KEY_MAP[key];
    if (legacyKey) {
      const legacyVal = localStorage.getItem(legacyKey);
      if (legacyVal !== null) {
        localStorage.setItem(key, legacyVal);
        return legacyVal;
      }
    }
    return null;
  } catch {
    return null;
  }
}

export function writeStorage(key: string, value: string): void {
  try {
    localStorage.setItem(key, value);
  } catch {
    // Storage quota exceeded or restricted WebView context
  }
}

export function readStorageJSON<T>(key: string, fallback: T): T {
  const raw = readStorage(key);
  if (!raw) return fallback;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

export function writeStorageJSON(key: string, value: unknown): void {
  try {
    writeStorage(key, JSON.stringify(value));
  } catch {
    // Ignore serialization errors
  }
}

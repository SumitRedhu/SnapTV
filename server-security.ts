import crypto from 'crypto';
import dns from 'dns/promises';
import net from 'net';
import type { NextFunction, Request, Response } from 'express';

export class UnsafeUrlError extends Error {
  statusCode = 403;
  constructor(message: string) {
    super(message);
    this.name = 'UnsafeUrlError';
  }
}

export class PayloadTooLargeError extends Error {
  statusCode = 413;
  constructor(message: string) {
    super(message);
    this.name = 'PayloadTooLargeError';
  }
}

const DNS_CACHE_TTL_MS = 60_000;
const safeHostCache = new Map<string, { safe: boolean; expiresAt: number }>();

function isPrivateOrReservedIPv4(ip: string): boolean {
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) {
    return true;
  }
  const [a, b] = parts;
  if (a === 0) return true; // 0.0.0.0/8
  if (a === 10) return true; // 10.0.0.0/8 private
  if (a === 100 && b >= 64 && b <= 127) return true; // 100.64.0.0/10 CGNAT
  if (a === 127) return true; // 127.0.0.0/8 loopback
  if (a === 169 && b === 254) return true; // 169.254.0.0/16 link-local & cloud metadata
  if (a === 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12 private
  if (a === 192 && b === 0 && parts[2] === 0) return true; // 192.0.0.0/24 IETF protocol
  if (a === 192 && b === 168) return true; // 192.168.0.0/16 private
  if (a === 198 && (b === 18 || b === 19)) return true; // 198.18.0.0/15 benchmark
  if (a >= 224) return true; // multicast & reserved
  return false;
}

function isPrivateOrReservedIPv6(ip: string): boolean {
  const normalized = ip.toLowerCase().split('%')[0];
  if (normalized === '::' || normalized === '::1') return true;

  // IPv4-mapped IPv6 e.g. ::ffff:127.0.0.1 or ::ffff:7f00:1
  if (normalized.startsWith('::ffff:')) {
    const tail = normalized.slice(7);
    if (net.isIPv4(tail)) {
      return isPrivateOrReservedIPv4(tail);
    }
    const hexParts = tail.split(':');
    if (hexParts.length === 2) {
      const hi = parseInt(hexParts[0], 16);
      const lo = parseInt(hexParts[1], 16);
      if (!Number.isNaN(hi) && !Number.isNaN(lo)) {
        const ipv4 = `${(hi >> 8) & 255}.${hi & 255}.${(lo >> 8) & 255}.${lo & 255}`;
        return isPrivateOrReservedIPv4(ipv4);
      }
    }
    return true;
  }

  // Unique local addresses (fc00::/7), link-local (fe80::/10), multicast (ff00::/8)
  const firstSegment = normalized.split(':')[0] || '';
  if (firstSegment.length > 0) {
    const firstWord = parseInt(firstSegment, 16);
    if (!Number.isNaN(firstWord)) {
      if ((firstWord & 0xfe00) === 0xfc00) return true; // fc00::/7
      if ((firstWord & 0xffc0) === 0xfe80) return true; // fe80::/10
      if ((firstWord & 0xff00) === 0xff00) return true; // ff00::/8
    }
  }

  return false;
}

export function isPrivateOrReservedIp(ip: string): boolean {
  const version = net.isIP(ip);
  if (version === 4) return isPrivateOrReservedIPv4(ip);
  if (version === 6) return isPrivateOrReservedIPv6(ip);
  return true;
}

/**
 * Validates that a user-supplied URL points strictly to a public HTTP/HTTPS host
 * and does not resolve to loopback, private networks, or cloud metadata endpoints.
 */
export async function assertSafePublicUrl(rawUrl: string): Promise<URL> {
  if (!rawUrl || typeof rawUrl !== 'string' || rawUrl.length > 4096) {
    throw new UnsafeUrlError('Invalid URL');
  }

  let parsed: URL;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new UnsafeUrlError('Malformed URL');
  }

  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new UnsafeUrlError('Only http and https URLs are allowed');
  }

  if (parsed.username || parsed.password) {
    throw new UnsafeUrlError('Credentials in URL are not allowed');
  }

  const rawHost = parsed.hostname.toLowerCase();
  const hostname = rawHost.startsWith('[') && rawHost.endsWith(']') ? rawHost.slice(1, -1) : rawHost;

  if (
    !hostname ||
    hostname === 'localhost' ||
    hostname.endsWith('.localhost') ||
    hostname.endsWith('.local') ||
    hostname.endsWith('.internal') ||
    hostname === 'metadata.google.internal'
  ) {
    throw new UnsafeUrlError('Local or internal addresses are blocked');
  }

  if (net.isIP(hostname) !== 0) {
    if (isPrivateOrReservedIp(hostname)) {
      throw new UnsafeUrlError('Private or reserved IP addresses are blocked');
    }
    return parsed;
  }

  const cached = safeHostCache.get(hostname);
  if (cached && cached.expiresAt > Date.now()) {
    if (!cached.safe) {
      throw new UnsafeUrlError('Host resolves to a blocked network address');
    }
    return parsed;
  }

  let records: Array<{ address: string; family: number }>;
  try {
    records = await dns.lookup(hostname, { all: true, verbatim: true });
  } catch {
    throw new UnsafeUrlError('Unable to resolve target host');
  }

  if (!records.length || records.some((r) => isPrivateOrReservedIp(r.address))) {
    safeHostCache.set(hostname, { safe: false, expiresAt: Date.now() + DNS_CACHE_TTL_MS });
    throw new UnsafeUrlError('Host resolves to a blocked network address');
  }

  if (safeHostCache.size > 1000) {
    safeHostCache.clear();
  }
  safeHostCache.set(hostname, { safe: true, expiresAt: Date.now() + DNS_CACHE_TTL_MS });
  return parsed;
}

/**
 * Fetches an external URL while validating the initial target and every redirect hop
 * against private/internal address rules.
 */
export async function safeFetch(
  rawUrl: string,
  options: RequestInit & { timeoutMs?: number; maxRedirects?: number } = {}
): Promise<{ response: globalThis.Response; finalUrl: URL }> {
  const { timeoutMs = 8000, maxRedirects = 5, ...fetchInit } = options;
  let currentUrl = rawUrl;

  for (let hop = 0; hop <= maxRedirects; hop++) {
    const validatedUrl = await assertSafePublicUrl(currentUrl);
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);

    try {
      const response = await fetch(validatedUrl.toString(), {
        ...fetchInit,
        redirect: 'manual',
        signal: controller.signal,
      });

      if (response.status >= 300 && response.status < 400) {
        const location = response.headers.get('location');
        if (!location) {
          return { response, finalUrl: validatedUrl };
        }
        // Drain body so sockets are released cleanly
        try {
          await response.body?.cancel();
        } catch {}
        currentUrl = new URL(location, validatedUrl).toString();
        continue;
      }

      return { response, finalUrl: validatedUrl };
    } finally {
      clearTimeout(timer);
    }
  }

  throw new UnsafeUrlError('Too many redirects');
}

/**
 * Streams a fetch response body into a Buffer while enforcing a strict maximum size ceiling.
 */
export async function readResponseWithCap(res: globalThis.Response, maxBytes: number): Promise<Buffer> {
  const contentLengthHeader = res.headers.get('content-length');
  if (contentLengthHeader) {
    const declared = Number(contentLengthHeader);
    if (Number.isFinite(declared) && declared > maxBytes) {
      try {
        await res.body?.cancel();
      } catch {}
      throw new PayloadTooLargeError(`Response exceeds maximum allowed size (${maxBytes} bytes)`);
    }
  }

  if (!res.body) {
    return Buffer.alloc(0);
  }

  const reader = res.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value) {
        total += value.byteLength;
        if (total > maxBytes) {
          await reader.cancel();
          throw new PayloadTooLargeError(`Response exceeds maximum allowed size (${maxBytes} bytes)`);
        }
        chunks.push(value);
      }
    }
  } finally {
    reader.releaseLock();
  }

  return Buffer.concat(chunks, total);
}

/**
 * Validates that a mirror domain belongs to the expected provider family and is a safe public HTTPS origin.
 */
export async function validateAllowedMirrorDomain(
  rawDomain: string,
  kind: 'hdhub' | 'vega',
  options: { requireDns?: boolean } = {}
): Promise<string> {
  const { requireDns = true } = options;

  if (!rawDomain || typeof rawDomain !== 'string') {
    throw new UnsafeUrlError('Domain string is required');
  }

  const normalized = rawDomain.trim().replace(/\/+$/, '');
  let parsed: URL;
  try {
    parsed = new URL(normalized);
  } catch {
    throw new UnsafeUrlError('Malformed mirror domain URL');
  }

  if (parsed.protocol !== 'https:') {
    throw new UnsafeUrlError('Mirror domains must use HTTPS');
  }

  if (parsed.username || parsed.password) {
    throw new UnsafeUrlError('Credentials in URL are not allowed');
  }

  const host = parsed.hostname.toLowerCase();
  const isValidFamily =
    kind === 'hdhub'
      ? /(^|\.)hdhub4u\.[a-z]{2,10}$/i.test(host)
      : /(^|\.)1?vegamovies\.[a-z]{2,10}$/i.test(host);

  if (!isValidFamily) {
    throw new UnsafeUrlError(`Domain is not an approved ${kind === 'hdhub' ? 'HDHub4u' : 'VegaMovies'} mirror host`);
  }

  if (requireDns) {
    await assertSafePublicUrl(parsed.origin);
  }

  return parsed.origin;
}

/**
 * Resolves the permitted CORS origin for stream proxy requests (never wildcard '*').
 */
export function getScopedCorsOrigin(req: Request): string | null {
  const origin = req.headers.origin;
  if (!origin) return null;

  if (origin === 'https://appassets.androidplatform.net') {
    return origin;
  }

  const envOrigins = (process.env.ALLOWED_ORIGIN || '')
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  if (envOrigins.includes(origin)) {
    return origin;
  }

  const hostHeader = (req.headers['x-forwarded-host'] as string) || req.headers.host;
  if (hostHeader) {
    try {
      const parsedOrigin = new URL(origin);
      const primaryHost = hostHeader.split(',')[0].trim();
      if (parsedOrigin.host === primaryHost) {
        return origin;
      }
    } catch {}
  }

  return null;
}

export function getClientIp(req: Request): string {
  const forwarded = req.headers['x-forwarded-for'];
  if (typeof forwarded === 'string' && forwarded.trim()) {
    return forwarded.split(',')[0].trim();
  }
  return req.ip || req.socket.remoteAddress || 'unknown';
}

/**
 * Lightweight per-IP sliding-window rate limiter middleware.
 */
export function createRateLimiter(options: { windowMs: number; max: number; keyPrefix: string }) {
  const { windowMs, max, keyPrefix } = options;
  const buckets = new Map<string, { count: number; resetAt: number }>();

  const pruneTimer = setInterval(() => {
    const now = Date.now();
    for (const [k, entry] of buckets.entries()) {
      if (entry.resetAt <= now) {
        buckets.delete(k);
      }
    }
  }, Math.max(windowMs, 60_000));
  pruneTimer.unref?.();

  return (req: Request, res: Response, next: NextFunction) => {
    const now = Date.now();
    const key = `${keyPrefix}:${getClientIp(req)}`;
    const existing = buckets.get(key);

    if (!existing || existing.resetAt <= now) {
      if (buckets.size > 5000) {
        buckets.clear();
      }
      buckets.set(key, { count: 1, resetAt: now + windowMs });
      next();
      return;
    }

    existing.count += 1;
    if (existing.count > max) {
      const retryAfterSec = Math.max(1, Math.ceil((existing.resetAt - now) / 1000));
      res.setHeader('Retry-After', String(retryAfterSec));
      res.status(429).json({
        success: false,
        error: 'Too many requests. Please slow down and try again shortly.',
      });
      return;
    }

    next();
  };
}

const PAIRING_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

export function generatePairingCode(length = 6): string {
  const bytes = crypto.randomBytes(length);
  let out = '';
  for (let i = 0; i < length; i++) {
    out += PAIRING_ALPHABET[bytes[i] % PAIRING_ALPHABET.length];
  }
  return out;
}

export function generateSecureToken(numBytes = 24): string {
  return crypto.randomBytes(numBytes).toString('hex');
}

export function safeEqual(a: string, b: string): boolean {
  if (!a || !b) return false;
  const bufA = Buffer.from(a);
  const bufB = Buffer.from(b);
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

export function extractBearerToken(req: Request): string {
  const authHeader = req.headers.authorization;
  if (typeof authHeader === 'string' && authHeader.startsWith('Bearer ')) {
    return authHeader.slice(7).trim();
  }
  return '';
}

// ============================================================================
// Cloudflare Edge + Isolate Memory Cache Helper for Student-Safe Catalog GETs
// Strictly isolated from Admin/private payloads and purged on Admin/MCP writes.
// ============================================================================

import { Context } from "hono";
import { Env } from "../types";

export const STUDENT_EDGE_CACHE_CONTROL = "public, max-age=30, stale-while-revalidate=60";
export const MEMORY_CACHE_TTL_MS = 45_000;
export const MAX_MEMORY_CACHE_ENTRIES = 100;
export const MAX_TRACKED_CACHE_KEYS = 500;

export interface EdgeCacheOptions {
  allowPublicAdminRead?: boolean;
  cacheKeyUrl?: string;
  cacheControl?: string;
  memoryTtlMs?: number;
}

interface MemoryCacheEntry {
  body: Uint8Array;
  status: number;
  headers: Array<[string, string]>;
  expiresAt: number;
}

const DEFAULT_MEMORY_BUCKET = {};
const memoryCacheBuckets = new WeakMap<object, Map<string, MemoryCacheEntry>>();

const trackedCacheKeys = new Set<string>([
  "https://eve-edge-cache.internal/api/exams",
  "https://eve-edge-cache.internal/api/banners",
  "https://eve-edge-cache.internal/api/app-config",
  "https://eve-edge-cache.internal/api/generated-tests",
  "https://eve-edge-cache.internal/api/leaderboard?examId=overall&limit=50",
]);

function trackCacheKey(keyUrl: string): void {
  if (trackedCacheKeys.has(keyUrl)) {
    trackedCacheKeys.delete(keyUrl);
  } else if (trackedCacheKeys.size >= MAX_TRACKED_CACHE_KEYS) {
    const oldest = trackedCacheKeys.values().next().value;
    if (oldest) trackedCacheKeys.delete(oldest);
  }
  trackedCacheKeys.add(keyUrl);
}

function resolveMemoryBucket(
  c?: Context<{ Bindings: Env; Variables: any }, any, any> | null
): Map<string, MemoryCacheEntry> {
  const scopeObj: object =
    c && c.env && typeof c.env.DB === "object" && c.env.DB !== null
      ? (c.env.DB as unknown as object)
      : DEFAULT_MEMORY_BUCKET;
  let bucket = memoryCacheBuckets.get(scopeObj);
  if (!bucket) {
    bucket = new Map<string, MemoryCacheEntry>();
    memoryCacheBuckets.set(scopeObj, bucket);
  }
  return bucket;
}

function resolveDefaultCache(): Cache | null {
  try {
    const globalCaches = (globalThis as any).caches;
    if (globalCaches && globalCaches.default && typeof globalCaches.default.match === "function") {
      return globalCaches.default as Cache;
    }
  } catch {}
  return null;
}

export function buildStudentEdgeCacheUrl(reqUrl: string): string {
  const parsed = new URL(reqUrl, "https://eve-edge-cache.internal");
  const target = new URL(`https://eve-edge-cache.internal${parsed.pathname}`);
  const params = Array.from(parsed.searchParams.entries()).sort(([ka, va], [kb, vb]) =>
    ka === kb ? va.localeCompare(vb) : ka.localeCompare(kb)
  );
  for (const [k, v] of params) {
    target.searchParams.append(k, v);
  }
  return target.toString();
}

function isEligibleStudentGet(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  options?: EdgeCacheOptions
): boolean {
  if (c.req.method !== "GET") {
    return false;
  }
  if (!options?.allowPublicAdminRead) {
    try {
      const user = c.get("user");
      if (user?.isAdmin) {
        return false;
      }
    } catch {}
  }
  return true;
}

function runDeferred(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  promise: Promise<unknown>
): Promise<unknown> | void {
  const safe = promise.catch(() => {});
  if (c) {
    try {
      const ctx = c.executionCtx;
      if (ctx && typeof ctx.waitUntil === "function") {
        ctx.waitUntil(safe);
        return;
      }
    } catch {}
  }
  return safe;
}

function getFromMemoryCache(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  keyUrl: string
): MemoryCacheEntry | null {
  const bucket = resolveMemoryBucket(c);
  const entry = bucket.get(keyUrl);
  if (!entry) {
    return null;
  }
  if (entry.expiresAt <= Date.now()) {
    bucket.delete(keyUrl);
    return null;
  }
  // Refresh insertion order for bounded LRU eviction.
  bucket.delete(keyUrl);
  bucket.set(keyUrl, entry);
  return entry;
}

function setInMemoryCache(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  keyUrl: string,
  entry: MemoryCacheEntry
): void {
  const bucket = resolveMemoryBucket(c);
  const now = Date.now();
  if (bucket.has(keyUrl)) {
    bucket.delete(keyUrl);
  } else if (bucket.size >= MAX_MEMORY_CACHE_ENTRIES) {
    for (const [k, v] of bucket) {
      if (v.expiresAt <= now) {
        bucket.delete(k);
      }
    }
    while (bucket.size >= MAX_MEMORY_CACHE_ENTRIES) {
      const oldestKey = bucket.keys().next().value;
      if (!oldestKey) break;
      bucket.delete(oldestKey);
    }
  }
  trackCacheKey(keyUrl);
  bucket.set(keyUrl, entry);
}

export function clearInMemoryEdgeCache(
  c?: Context<{ Bindings: Env; Variables: any }, any, any> | null
): void {
  resolveMemoryBucket(c).clear();
}

export function getInMemoryEdgeCacheSize(
  c?: Context<{ Bindings: Env; Variables: any }, any, any> | null
): number {
  return resolveMemoryBucket(c).size;
}

export async function matchStudentEdgeCache(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  cacheOverride?: Cache | null,
  options?: EdgeCacheOptions
): Promise<Response | null> {
  if (!isEligibleStudentGet(c, options)) {
    return null;
  }
  const keyUrl = buildStudentEdgeCacheUrl(options?.cacheKeyUrl || c.req.url);
  const memHit = getFromMemoryCache(c, keyUrl);
  if (memHit) {
    const headers = new Headers(memHit.headers);
    headers.set("X-Eve-Edge-Cache", "HIT");
    return new Response(memHit.body, {
      status: memHit.status,
      headers,
    });
  }

  const cache = cacheOverride !== undefined ? cacheOverride : resolveDefaultCache();
  if (!cache) {
    return null;
  }
  try {
    const req = new Request(keyUrl, { method: "GET" });
    const cached = await cache.match(req);
    if (!cached) {
      return null;
    }
    const bodyBytes = new Uint8Array(await cached.arrayBuffer());
    const headerEntries = Array.from(cached.headers.entries());
    const memTtl = typeof options?.memoryTtlMs === "number" && options.memoryTtlMs > 0
      ? options.memoryTtlMs
      : MEMORY_CACHE_TTL_MS;
    setInMemoryCache(c, keyUrl, {
      body: bodyBytes,
      status: cached.status,
      headers: headerEntries,
      expiresAt: Date.now() + memTtl,
    });
    const headers = new Headers(headerEntries);
    headers.set("X-Eve-Edge-Cache", "HIT");
    return new Response(bodyBytes, {
      status: cached.status,
      headers,
    });
  } catch {
    return null;
  }
}

export async function storeStudentEdgeCache(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  response: Response,
  cacheOverride?: Cache | null,
  options?: EdgeCacheOptions
): Promise<Response> {
  if (!isEligibleStudentGet(c, options) || response.status !== 200) {
    const headers = new Headers(response.headers);
    if (!headers.has("Cache-Control")) {
      headers.set("Cache-Control", "no-store");
    }
    return new Response(response.body, { status: response.status, headers });
  }

  const headers = new Headers(response.headers);
  headers.set("Cache-Control", options?.cacheControl || STUDENT_EDGE_CACHE_CONTROL);
  headers.set("X-Eve-Edge-Cache", "MISS");
  const bodyBytes = new Uint8Array(await response.arrayBuffer());
  const headerEntries = Array.from(headers.entries());
  const keyUrl = buildStudentEdgeCacheUrl(options?.cacheKeyUrl || c.req.url);
  const memTtl = typeof options?.memoryTtlMs === "number" && options.memoryTtlMs > 0
    ? options.memoryTtlMs
    : MEMORY_CACHE_TTL_MS;

  setInMemoryCache(c, keyUrl, {
    body: bodyBytes,
    status: response.status,
    headers: headerEntries,
    expiresAt: Date.now() + memTtl,
  });

  const cache = cacheOverride !== undefined ? cacheOverride : resolveDefaultCache();
  if (cache && typeof cache.put === "function") {
    try {
      const req = new Request(keyUrl, { method: "GET" });
      const cacheCopy = new Response(bodyBytes, {
        status: response.status,
        headers: new Headers(headerEntries),
      });
      await runDeferred(c, cache.put(req, cacheCopy));
    } catch {}
  }

  return new Response(bodyBytes, {
    status: response.status,
    headers,
  });
}

/**
 * Reads a public non-PII JSON payload from isolate memory or caches.default
 * using a canonical internal URL so personalized endpoints can reuse cached catalog
 * data and still merge user-specific fields (e.g., myRank) safely per request.
 */
export async function matchPublicJsonCache<T>(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  rawUrl: string,
  cacheOverride?: Cache | null
): Promise<T | null> {
  const keyUrl = buildStudentEdgeCacheUrl(rawUrl);
  const memHit = getFromMemoryCache(c, keyUrl);
  if (memHit) {
    try {
      return JSON.parse(new TextDecoder().decode(memHit.body)) as T;
    } catch {
      resolveMemoryBucket(c).delete(keyUrl);
    }
  }
  const cache = cacheOverride !== undefined ? cacheOverride : resolveDefaultCache();
  if (!cache || typeof cache.match !== "function") {
    return null;
  }
  try {
    const cached = await cache.match(new Request(keyUrl, { method: "GET" }));
    if (!cached) {
      return null;
    }
    const bodyBytes = new Uint8Array(await cached.arrayBuffer());
    const parsed = JSON.parse(new TextDecoder().decode(bodyBytes)) as T;
    setInMemoryCache(c, keyUrl, {
      body: bodyBytes,
      status: 200,
      headers: [["Content-Type", "application/json; charset=UTF-8"]],
      expiresAt: Date.now() + MEMORY_CACHE_TTL_MS,
    });
    return parsed;
  } catch {
    return null;
  }
}

export async function storePublicJsonCache<T>(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  rawUrl: string,
  payload: T,
  cacheOverride?: Cache | null,
  memoryTtlMs: number = MEMORY_CACHE_TTL_MS
): Promise<void> {
  const keyUrl = buildStudentEdgeCacheUrl(rawUrl);
  const bodyBytes = new TextEncoder().encode(JSON.stringify(payload));
  const safeTtl = typeof memoryTtlMs === "number" && memoryTtlMs > 0 ? memoryTtlMs : MEMORY_CACHE_TTL_MS;
  const maxAgeSec = Math.max(1, Math.floor(safeTtl / 1000));
  const headers: Array<[string, string]> = [
    ["Content-Type", "application/json; charset=UTF-8"],
    ["Cache-Control", `public, max-age=${maxAgeSec}, stale-while-revalidate=${maxAgeSec * 2}`],
  ];
  setInMemoryCache(c, keyUrl, {
    body: bodyBytes,
    status: 200,
    headers,
    expiresAt: Date.now() + safeTtl,
  });
  const cache = cacheOverride !== undefined ? cacheOverride : resolveDefaultCache();
  if (cache && typeof cache.put === "function") {
    try {
      const req = new Request(keyUrl, { method: "GET" });
      const resp = new Response(bodyBytes, { status: 200, headers: new Headers(headers) });
      await runDeferred(c, cache.put(req, resp));
    } catch {}
  }
}

export async function purgeEdgeCache(
  c: Context<{ Bindings: Env; Variables: any }, any, any> | null | undefined,
  prefixes: string[],
  cacheOverride?: Cache | null
): Promise<void> {
  const normalizedPrefixes = prefixes
    .map((p) => String(p || "").trim())
    .filter(Boolean)
    .map((p) => (p.startsWith("/") ? p : `/api/${p}`));

  if (!normalizedPrefixes.length) {
    return;
  }

  const urlsToDelete = new Set<string>();
  const pathMatchers: Array<{ pathname: string; queryParams: Array<[string, string]> }> = [];
  for (const p of normalizedPrefixes) {
    urlsToDelete.add(buildStudentEdgeCacheUrl(p));
    try {
      const parsed = new URL(p, "https://eve-edge-cache.internal");
      pathMatchers.push({
        pathname: parsed.pathname,
        queryParams: Array.from(parsed.searchParams.entries()),
      });
    } catch {
      pathMatchers.push({ pathname: p, queryParams: [] });
    }
  }
  const matchesPrefix = (urlStr: string): boolean => {
    try {
      const parsed = new URL(urlStr);
      return pathMatchers.some((matcher) => {
        if (parsed.pathname !== matcher.pathname && !parsed.pathname.startsWith(matcher.pathname)) {
          return false;
        }
        if (matcher.queryParams.length === 0) {
          return true;
        }
        return matcher.queryParams.every(([k, v]) => parsed.searchParams.get(k) === v);
      });
    } catch {
      return false;
    }
  };

  for (const existing of trackedCacheKeys) {
    if (matchesPrefix(existing)) {
      urlsToDelete.add(existing);
    }
  }
  const bucket = resolveMemoryBucket(c);
  for (const memKey of Array.from(bucket.keys())) {
    if (matchesPrefix(memKey)) {
      bucket.delete(memKey);
      urlsToDelete.add(memKey);
    }
  }

  for (const url of urlsToDelete) {
    trackedCacheKeys.delete(url);
  }

  const cache = cacheOverride !== undefined ? cacheOverride : resolveDefaultCache();
  if (!cache || typeof cache.delete !== "function") {
    return;
  }

  const deletes = Array.from(urlsToDelete).map((url) =>
    cache.delete(new Request(url, { method: "GET" })).catch(() => false)
  );

  await runDeferred(c, Promise.all(deletes));
}

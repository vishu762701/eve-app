// ============================================================================
// Lightweight Zero-PII Performance Telemetry & Single-Flight Coalescing
// Bounded memory only; never stores JWTs, answers, proofs, or personal data.
// ============================================================================

const MAX_INFLIGHT_KEYS = 200;
const inflightMap = new Map<string, Promise<unknown>>();
let nextScopeId = 1;
const scopeIdMap = new WeakMap<object, number>();

export function getScopeId(scopeObj: unknown): number {
  if (typeof scopeObj !== 'object' || scopeObj === null) return 0;
  let id = scopeIdMap.get(scopeObj as object);
  if (!id) {
    id = nextScopeId++;
    scopeIdMap.set(scopeObj as object, id);
  }
  return id;
}

/**
 * Coalesces concurrent identical read-only promises within the same isolate
 * to prevent cache stampedes after expiry/invalidation.
 * Bounded to MAX_INFLIGHT_KEYS so hostile keys cannot grow memory unboundedly.
 */
export function runSingleFlight<T>(key: string, fn: () => Promise<T>, scopeObj?: unknown): Promise<T> {
  const fullKey = scopeObj !== undefined ? `${getScopeId(scopeObj)}:${key}` : key;
  const existing = inflightMap.get(fullKey);
  if (existing) {
    return existing as Promise<T>;
  }
  if (inflightMap.size >= MAX_INFLIGHT_KEYS) {
    return fn();
  }
  const promise = fn().finally(() => {
    if (inflightMap.get(fullKey) === promise) {
      inflightMap.delete(fullKey);
    }
  });
  inflightMap.set(fullKey, promise);
  return promise;
}

export function getSingleFlightSize(): number {
  return inflightMap.size;
}

// Per-DB throttled event deduplication so widespread outages do not flood operation_events.
const MAX_THROTTLE_ENTRIES = 256;
const eventThrottleBuckets = new WeakMap<object, Map<string, number>>();
const DEFAULT_THROTTLE_SCOPE = {};

/**
 * Returns true if the given telemetry key may emit a write now, suppressing
 * duplicate writes inside `windowMs` within the same DB scope.
 * Never use for mandatory security audit records — only noisy high-volume telemetry.
 */
export function shouldEmitThrottledEvent(
  scopeObj: unknown,
  eventKey: string,
  windowMs: number,
  nowMs: number = Date.now()
): boolean {
  const bucketKey = typeof scopeObj === 'object' && scopeObj !== null ? (scopeObj as object) : DEFAULT_THROTTLE_SCOPE;
  let map = eventThrottleBuckets.get(bucketKey);
  if (!map) {
    map = new Map<string, number>();
    eventThrottleBuckets.set(bucketKey, map);
  }
  const prev = map.get(eventKey);
  if (prev !== undefined && nowMs - prev < windowMs) {
    return false;
  }
  if (map.size >= MAX_THROTTLE_ENTRIES) {
    for (const [k, ts] of map) {
      if (nowMs - ts >= windowMs) {
        map.delete(k);
      }
    }
    if (map.size >= MAX_THROTTLE_ENTRIES) {
      const oldest = map.keys().next().value;
      if (oldest !== undefined) map.delete(oldest);
    }
  }
  map.set(eventKey, nowMs);
  return true;
}

/**
 * Formats a Server-Timing header entry with safe sanitized metric names.
 */
export function formatServerTiming(metrics: Record<string, number>): string {
  const parts: string[] = [];
  for (const [rawKey, value] of Object.entries(metrics)) {
    const key = rawKey.replace(/[^a-zA-Z0-9_-]/g, '');
    if (!key || !Number.isFinite(value) || value < 0) continue;
    parts.push(`${key};dur=${Math.round(value * 10) / 10}`);
  }
  return parts.join(', ');
}

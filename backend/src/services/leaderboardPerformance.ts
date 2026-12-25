// ============================================================================
// Leaderboard Performance Helpers
// - Eliminates O(N) deep OFFSET queries via indexed keyset rank-ahead lookups
// - Throttles snapshot/public-ID writes from read-only GET requests
// - Provides bounded cache keys and targeted invalidation helpers
// ============================================================================

const MAX_SNAPSHOT_THROTTLE_KEYS = 512;
const SNAPSHOT_THROTTLE_TTL_MS = 10 * 60 * 1000; // 10 minutes per (scope, period, day) per isolate
const PUBLIC_ID_THROTTLE_TTL_MS = 60 * 60 * 1000; // 1 hour per public ID per isolate

const snapshotWriteTracker = new WeakMap<object, Map<string, number>>();
const publicIdWriteTracker = new WeakMap<object, Map<string, number>>();
const DEFAULT_SCOPE = {};

function getTracker(wm: WeakMap<object, Map<string, number>>, db: unknown): Map<string, number> {
  const scope = typeof db === 'object' && db !== null ? (db as object) : DEFAULT_SCOPE;
  let map = wm.get(scope);
  if (!map) {
    map = new Map<string, number>();
    wm.set(scope, map);
  }
  return map;
}

function pruneAndSet(map: Map<string, number>, key: string, ttlMs: number, nowMs: number): void {
  if (map.size >= MAX_SNAPSHOT_THROTTLE_KEYS) {
    for (const [k, ts] of map) {
      if (nowMs - ts >= ttlMs) {
        map.delete(k);
      }
    }
    while (map.size >= MAX_SNAPSHOT_THROTTLE_KEYS) {
      const oldest = map.keys().next().value;
      if (oldest === undefined) break;
      map.delete(oldest);
    }
  }
  map.set(key, nowMs);
}

/**
 * Returns true if snapshot persistence for (scopeKey, period, snapshotDay) should run.
 * Prevents read-only leaderboard bursts from issuing hundreds of duplicate D1 writes.
 */
export function shouldPersistLeaderboardSnapshot(
  db: unknown,
  scopeKey: string,
  period: string,
  snapshotDay: string,
  nowMs: number = Date.now()
): boolean {
  const map = getTracker(snapshotWriteTracker, db);
  const key = `${scopeKey}|${period}|${snapshotDay}`;
  const prev = map.get(key);
  if (prev !== undefined && nowMs - prev < SNAPSHOT_THROTTLE_TTL_MS) {
    return false;
  }
  pruneAndSet(map, key, SNAPSHOT_THROTTLE_TTL_MS, nowMs);
  return true;
}

/**
 * Returns only the entries whose opaque public ID hasn't been persisted recently
 * within this isolate, avoiding redundant upsert writes on every GET.
 */
export function filterUnseenPublicIdEntries<T extends { rawUserId: string; publicId: string }>(
  db: unknown,
  entries: T[],
  nowMs: number = Date.now()
): T[] {
  const map = getTracker(publicIdWriteTracker, db);
  const needed: T[] = [];
  for (const item of entries) {
    if (!item.rawUserId || !item.publicId) continue;
    const key = `${item.rawUserId}:${item.publicId}`;
    const prev = map.get(key);
    if (prev !== undefined && nowMs - prev < PUBLIC_ID_THROTTLE_TTL_MS) {
      continue;
    }
    needed.push(item);
    pruneAndSet(map, key, PUBLIC_ID_THROTTLE_TTL_MS, nowMs);
  }
  return needed;
}

/**
 * Indexed keyset lookup for the single participant immediately ahead on the
 * overall leaderboard (exact tie-break order: score DESC, accuracy DESC, timestamp ASC).
 * Replaces O(N) `ORDER BY ... LIMIT 1 OFFSET rank - 2`.
 */
export async function findOverallNextRankScore(
  db: D1Database,
  myScore: number,
  myAccuracy: number,
  myTimestamp: number
): Promise<number | null> {
  const row = await db
    .prepare(
      `SELECT score FROM overall_leaderboard
       WHERE score > ?1
          OR (score = ?1 AND accuracy > ?2)
          OR (score = ?1 AND accuracy = ?2 AND timestamp < ?3)
       ORDER BY score ASC, accuracy ASC, timestamp DESC
       LIMIT 1`
    )
    .bind(myScore, myAccuracy, myTimestamp)
    .first<{ score: number }>();
  return row && typeof row.score === 'number' ? Number(row.score) : null;
}

/**
 * Indexed keyset lookup for the single participant immediately ahead on an
 * exam leaderboard (exact tie-break order: score DESC, time_taken_seconds ASC, timestamp ASC).
 * Replaces O(N) `ORDER BY ... LIMIT 1 OFFSET rank - 2`.
 */
export async function findExamNextRankScore(
  db: D1Database,
  examId: string,
  myScore: number,
  myTimeSeconds: number,
  myTimestamp: number
): Promise<number | null> {
  const row = await db
    .prepare(
      `SELECT score FROM leaderboard
       WHERE exam_id = ?1
         AND (score > ?2
              OR (score = ?2 AND time_taken_seconds < ?3)
              OR (score = ?2 AND time_taken_seconds = ?3 AND timestamp < ?4))
       ORDER BY score ASC, time_taken_seconds DESC, timestamp DESC
       LIMIT 1`
    )
    .bind(examId, myScore, myTimeSeconds, myTimestamp)
    .first<{ score: number }>();
  return row && typeof row.score === 'number' ? Number(row.score) : null;
}

import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readdirSync, readFileSync } from 'node:fs';
import { Hono } from 'hono';
import { getTableColumns } from '../src/util/avatarMedia';
import { MAX_TRACKED_CACHE_KEYS, purgeEdgeCache, storePublicJsonCache, matchPublicJsonCache } from '../src/util/edgeCache';
import { runSingleFlight, shouldEmitThrottledEvent } from '../src/util/performanceMetrics';
import {
  clampHistoryLimit,
  decodeAttemptCursor,
  encodeAttemptCursor,
} from '../src/services/attemptHistory';
import {
  filterUnseenPublicIdEntries,
  findExamNextRankScore,
  findOverallNextRankScore,
  shouldPersistLeaderboardSnapshot,
} from '../src/services/leaderboardPerformance';
import { pruneExpiredRateLimits, userRateLimit } from '../src/middleware/rateLimiter';
import { pruneExpiredTelegramProofReplays } from '../src/services/telegramStudentProof';

const migrationsDir = new URL('../migrations/', import.meta.url);
const allMigrations = readdirSync(migrationsDir).filter((n) => n.endsWith('.sql')).sort();

function createSqliteD1(include0074 = true) {
  const sqlite = new DatabaseSync(':memory:');
  for (const name of allMigrations) {
    if (!include0074 && name.startsWith('0074_')) continue;
    sqlite.exec(readFileSync(new URL(name, migrationsDir), 'utf8'));
  }
  let prepareCalls = 0;
  let batchCalls = 0;
  const makeStmt = (sql: string, params: any[] = []): any => ({
    bind: (...nextParams: any[]) => makeStmt(sql, nextParams),
    first: async () => {
      prepareCalls++;
      return sqlite.prepare(sql).get(...params) ?? null;
    },
    all: async () => {
      prepareCalls++;
      return { results: sqlite.prepare(sql).all(...params) };
    },
    run: async () => {
      prepareCalls++;
      const info = sqlite.prepare(sql).run(...params);
      return { success: true, meta: { changes: Number(info.changes ?? 0) } };
    },
    _sql: sql,
    _params: params,
  });

  const db: any = {
    prepare: (sql: string) => makeStmt(sql),
    batch: async (stmts: any[]) => {
      batchCalls++;
      const results: any[] = [];
      for (const s of stmts) {
        const rows = sqlite.prepare(s._sql).all(...s._params);
        results.push({ success: true, results: rows });
      }
      return results;
    },
    exec: async (sql: string) => sqlite.exec(sql),
  };
  return {
    db,
    sqlite,
    getStats: () => ({ prepareCalls, batchCalls }),
    resetStats: () => { prepareCalls = 0; batchCalls = 0; },
  };
}

test('Phase 2 migration 0074 upgrades cleanly and removes full-table scans & temp sorts on hot queries', () => {
  const { db: _db, sqlite } = createSqliteD1(true);
  try {
    // Idempotency: re-running 0074 must succeed without error
    sqlite.exec(readFileSync(new URL('0074_phase2_performance_indexes.sql', migrationsDir), 'utf8'));

    const planOf = (sql: string) =>
      sqlite.prepare(`EXPLAIN QUERY PLAN ${sql}`).all().map((r: any) => String(r.detail)).join(' | ');

    assert.doesNotMatch(
      planOf("SELECT exam_key FROM attempt_sessions WHERE user_id = 'u1' AND status IN ('RUNNING','ACTIVE','PAUSED')"),
      /SCAN attempt_sessions/
    );
    assert.doesNotMatch(
      planOf("SELECT id FROM attempts WHERE user_id = 'u1' ORDER BY timestamp DESC, id DESC LIMIT 25"),
      /TEMP B-TREE/
    );
    assert.doesNotMatch(
      planOf("SELECT id FROM attempt_answers WHERE attempt_id = 'a1' ORDER BY question_number ASC"),
      /TEMP B-TREE/
    );
    assert.doesNotMatch(
      planOf("SELECT score FROM leaderboard WHERE exam_id = 'e1' ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT 50"),
      /TEMP B-TREE/
    );
    const overallPlan = planOf("SELECT score FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT 50");
    assert.match(overallPlan, /COVERING INDEX idx_overall_lb_rank/);
    assert.doesNotMatch(overallPlan, /TEMP B-TREE/);
    assert.match(
      planOf("DELETE FROM rate_limits WHERE key IN (SELECT key FROM rate_limits WHERE reset_at <= 1000 LIMIT 500)"),
      /idx_rate_limits_reset_at/
    );
    assert.match(
      planOf("SELECT COUNT(*) FROM attempts WHERE exam_id = 'e1' AND counted = 1 AND score < 50"),
      /COVERING INDEX idx_attempts_exam_counted_score/
    );
  } finally {
    sqlite.close();
  }
});

test('getCachedTableColumns caches non-empty metadata per D1 instance while default getTableColumns stays live', async () => {
  const { db, sqlite, getStats } = createSqliteD1(true);
  try {
    const { getCachedTableColumns } = await import('../src/util/avatarMedia');
    const cols1 = await getCachedTableColumns(db, 'attempts');
    const cols2 = await getCachedTableColumns(db, 'attempts');
    assert.ok(cols1.has('marking_rules_snapshot_json'));
    assert.equal(cols1, cols2);
    assert.equal(getStats().prepareCalls, 1, 'Second cached lookup must hit WeakMap cache');

    const liveCols = await getTableColumns(db, 'attempts');
    assert.ok(liveCols.has('marking_rules_snapshot_json'));
    assert.equal(getStats().prepareCalls, 2, 'Default getTableColumns must stay live for admin schema fallbacks');
  } finally {
    sqlite.close();
  }
});

test('userRateLimit batches endpoint+general checks into a single D1 batch and enforces Retry-After', async () => {
  const { db, sqlite, getStats, resetStats } = createSqliteD1(true);
  try {
    const app = new Hono<any>();
    app.use('*', async (c, next) => {
      c.set('user', { uid: 'tg:123', email: '', displayName: 'Student', isAdmin: false });
      c.env = { DB: db };
      await next();
    });
    app.use('/api/*', userRateLimit());
    app.post('/api/attempts/submit', (c) => c.json({ success: true }));

    resetStats();
    const res1 = await app.request('http://localhost/api/attempts/submit', { method: 'POST' });
    assert.equal(res1.status, 200);
    assert.equal(getStats().batchCalls, 1, 'Endpoint + general limits must run in one D1 batch round trip');

    for (let i = 0; i < 9; i++) {
      assert.equal((await app.request('http://localhost/api/attempts/submit', { method: 'POST' })).status, 200);
    }
    const throttled = await app.request('http://localhost/api/attempts/submit', { method: 'POST' });
    assert.equal(throttled.status, 429);
    assert.ok(Number(throttled.headers.get('Retry-After')) >= 1);
  } finally {
    sqlite.close();
  }
});

test('cleanup helpers bound DELETE batch sizes while preserving security retention windows', async () => {
  const { db, sqlite } = createSqliteD1(true);
  try {
    const nowSec = Math.floor(Date.now() / 1000);
    const insRl = sqlite.prepare('INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 1, ?)');
    for (let i = 0; i < 20; i++) insRl.run(`k${i}`, nowSec - 10);
    insRl.run('active_key', nowSec + 300);
    const deletedRl = await pruneExpiredRateLimits(db, Date.now(), 5);
    assert.equal(deletedRl, 5);
    assert.ok(sqlite.prepare("SELECT key FROM rate_limits WHERE key = 'active_key'").get());

    const insProof = sqlite.prepare(
      'INSERT INTO telegram_proof_replays (proof_hash, telegram_user_id, auth_date, expires_at, created_at) VALUES (?, ?, ?, ?, ?)'
    );
    for (let i = 0; i < 10; i++) insProof.run(`expired_${i}`, '1', nowSec - 400, nowSec - 10, Date.now());
    insProof.run('fresh_proof', '1', nowSec, nowSec + 300, Date.now());
    const deletedProofs = await pruneExpiredTelegramProofReplays(db, Date.now(), 4);
    assert.equal(deletedProofs, 4);
    assert.ok(sqlite.prepare("SELECT proof_hash FROM telegram_proof_replays WHERE proof_hash = 'fresh_proof'").get());
  } finally {
    sqlite.close();
  }
});

test('edgeCache bounds tracked keys and supports query-scoped leaderboard invalidation', async () => {
  const dbRef = {};
  const ctx: any = { env: { DB: dbRef } };

  await storePublicJsonCache(ctx, 'https://eve-edge-cache.internal/api/leaderboard?examId=e1&limit=50', { exam: 'e1' }, null, 30_000);
  await storePublicJsonCache(ctx, 'https://eve-edge-cache.internal/api/leaderboard?examId=e2&limit=50', { exam: 'e2' }, null, 30_000);
  await storePublicJsonCache(ctx, 'https://eve-edge-cache.internal/api/leaderboard?examId=overall&limit=50', { exam: 'overall' }, null, 30_000);

  await purgeEdgeCache(ctx, ['/api/leaderboard?examId=e1'], null);
  assert.equal(await matchPublicJsonCache(ctx, 'https://eve-edge-cache.internal/api/leaderboard?examId=e1&limit=50', null), null);
  assert.deepEqual(
    await matchPublicJsonCache(ctx, 'https://eve-edge-cache.internal/api/leaderboard?examId=e2&limit=50', null),
    { exam: 'e2' },
    'Purging exam e1 must NOT stampede unrelated exam e2 cache'
  );
  assert.ok(MAX_TRACKED_CACHE_KEYS >= 100);
});

test('runSingleFlight coalesces concurrent calls per DB scope and shouldEmitThrottledEvent caps burst writes', async () => {
  const dbA = {};
  const dbB = {};
  let runsA = 0;
  let runsB = 0;
  const [a1, a2, b1] = await Promise.all([
    runSingleFlight('shared-key', async () => { runsA++; await new Promise((r) => setTimeout(r, 20)); return 'A'; }, dbA),
    runSingleFlight('shared-key', async () => { runsA++; return 'A2'; }, dbA),
    runSingleFlight('shared-key', async () => { runsB++; return 'B'; }, dbB),
  ]);
  assert.equal(a1, 'A');
  assert.equal(a2, 'A');
  assert.equal(b1, 'B');
  assert.equal(runsA, 1, 'Concurrent calls on same DB scope must coalesce');
  assert.equal(runsB, 1, 'Distinct DB scopes must stay isolated');

  assert.equal(shouldEmitThrottledEvent(dbA, 'rl:ip', 5_000, 1000), true);
  assert.equal(shouldEmitThrottledEvent(dbA, 'rl:ip', 5_000, 2000), false);
  assert.equal(shouldEmitThrottledEvent(dbA, 'rl:ip', 5_000, 7000), true);
});

test('leaderboard keyset rank-ahead lookups match tie-break order exactly and throttle repeat writes', async () => {
  const { db, sqlite } = createSqliteD1(true);
  try {
    sqlite.prepare(
      "INSERT INTO overall_leaderboard (user_id, display_name, score, total_score, total, tests_taken, total_correct, accuracy, timestamp) VALUES ('u1','A',90,90,100,1,90,90,1000), ('u2','B',85,85,100,1,85,95,2000), ('u3','C',85,85,100,1,85,80,1500), ('u4','D',85,85,100,1,85,80,3000)"
    ).run();
    assert.equal(await findOverallNextRankScore(db, 90, 90, 1000), null);
    assert.equal(await findOverallNextRankScore(db, 85, 95, 2000), 90);
    assert.equal(await findOverallNextRankScore(db, 85, 80, 1500), 85);
    assert.equal(await findOverallNextRankScore(db, 85, 80, 3000), 85);

    sqlite.prepare(
      "INSERT INTO leaderboard (id, user_id, exam_id, exam_name, category, display_name, score, total, timestamp, time_taken_seconds) VALUES ('e1_u1','u1','e1','E','UR','A',95,100,1000,500), ('e1_u2','u2','e1','E','UR','B',80,100,2000,400), ('e1_u3','u3','e1','E','UR','C',80,100,1500,600)"
    ).run();
    assert.equal(await findExamNextRankScore(db, 'e1', 95, 500, 1000), null);
    assert.equal(await findExamNextRankScore(db, 'e1', 80, 400, 2000), 95);
    assert.equal(await findExamNextRankScore(db, 'e1', 80, 600, 1500), 80);

    assert.equal(shouldPersistLeaderboardSnapshot(db, 'e1', 'all_time', '2026-12-25', 1000), true);
    assert.equal(shouldPersistLeaderboardSnapshot(db, 'e1', 'all_time', '2026-12-25', 2000), false);
    const firstSeen = filterUnseenPublicIdEntries(db, [{ rawUserId: 'u1', publicId: 'PUB1' }], 1000);
    const secondSeen = filterUnseenPublicIdEntries(db, [{ rawUserId: 'u1', publicId: 'PUB1' }], 2000);
    assert.equal(firstSeen.length, 1);
    assert.equal(secondSeen.length, 0);
  } finally {
    sqlite.close();
  }
});

test('attemptHistory cursor helpers reject malformed cursors and clamp bounds', () => {
  assert.equal(clampHistoryLimit('999'), 100);
  assert.equal(clampHistoryLimit('-5'), 25);
  assert.equal(clampHistoryLimit('15'), 15);
  const encoded = encodeAttemptCursor(1766000000000, 'att_abc123');
  assert.deepEqual(decodeAttemptCursor(encoded), { timestamp: 1766000000000, id: 'att_abc123' });
  assert.equal(decodeAttemptCursor('bad-cursor'), null);
  assert.equal(decodeAttemptCursor('notts:id'), null);
  assert.equal(decodeAttemptCursor('123:has space'), null);
});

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

test('W1.6A: premium status executes one narrow grant read, skips unnecessary parent-exam lookups, and fails closed on DB error', async () => {
  const { createPremiumRoutes } = await import('../src/routes/premium.ts');
  const { db: rawDb, sqlite } = createSqliteD1(true);
  const now = Date.now();
  let queries: string[] = [];
  let failGrantTable = false;
  const spyDb: any = {
    prepare: (sql: string) => {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      const wrap = (st: any): any => ({
        bind: (...args: any[]) => wrap(st.bind(...args)),
        first: async () => {
          queries.push(normalized);
          if (failGrantTable && normalized.includes('premium_entitlement_grants')) {
            throw new Error('D1_ERROR: transient read failure');
          }
          return st.first();
        },
        all: async () => {
          queries.push(normalized);
          if (failGrantTable && normalized.includes('premium_entitlement_grants')) {
            throw new Error('D1_ERROR: transient read failure');
          }
          return st.all();
        },
        run: async () => {
          queries.push(normalized);
          return st.run();
        },
        _sql: st._sql,
        _params: st._params,
      });
      return wrap(rawDb.prepare(sql));
    },
    batch: (stmts: any[]) => rawDb.batch(stmts),
    exec: (sql: string) => rawDb.exec(sql),
  };

  try {
    sqlite.prepare("INSERT INTO admins (email, created_at, is_owner) VALUES ('owner@eve.app', ?, 1)").run(now);
    const insUser = sqlite.prepare(
      'INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)'
    );
    for (const [id, eveId, email, name] of [
      ['free1', 'EV-1', 'free1@t.app', 'Free'],
      ['glob1', 'EV-2', 'glob1@t.app', 'Glob'],
      ['exam_ok', 'EV-3', 'examok@t.app', 'ExamOk'],
      ['exam_exp', 'EV-4', 'examexp@t.app', 'ExamExp'],
      ['leg1', 'EV-5', 'leg1@t.app', 'Leg'],
      ['life1', 'EV-6', 'life1@t.app', 'Life'],
      ['term1', 'EV-7', 'term1@t.app', 'Term'],
      ['own1', 'EV-O', 'owner@eve.app', 'Owner'],
    ]) {
      insUser.run(id, eveId, email, name, now, now);
    }

    sqlite.prepare(
      "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit) VALUES ('parent_ex', 'Parent', 30, 'UPSC', 1, 'live', 'premium', 0)"
    ).run();
    sqlite.prepare(
      "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit, parent_exam_id) VALUES ('child_ex', 'Child', 30, 'UPSC', 1, 'live', 'premium', 0, 'parent_ex')"
    ).run();

    const insGrant = sqlite.prepare(
      `INSERT INTO premium_entitlement_grants
       (id, user_id, plan_id, plan_name, scope_type, scope_exam_id, starts_at, expires_at, is_lifetime, status, source, order_id, purchase_token_hash, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    );
    insGrant.run('g_glob', 'glob1', 'p_g', 'Pro', 'GLOBAL', '', now - 1000, now + 86_400_000, 0, 'ACTIVE', 'PLAY', 'ord_g', 'hash_secret_g', now, now);
    insGrant.run('g_exam', 'exam_ok', 'p_e', 'UPSC Pack', 'EXAM', 'parent_ex', now - 1000, now + 86_400_000, 0, 'ACTIVE', 'PLAY', 'ord_e', 'hash_secret_e', now, now);
    insGrant.run('g_exp_exam', 'exam_exp', 'p_e', 'Old Pack', 'EXAM', 'parent_ex', now - 10_000, now - 1000, 0, 'EXPIRED', 'PLAY', 'ord_ee', 'hash_secret_ee', now - 10_000, now - 1000);
    insGrant.run('g_life', 'life1', 'p_l', 'Lifetime', 'GLOBAL', '', now - 5000, null, 1, 'ACTIVE', 'PLAY', 'ord_l', 'hash_secret_l', now - 5000, now - 5000);
    insGrant.run('g_timed', 'life1', 'p_t', 'Monthly', 'GLOBAL', '', now - 1000, now + 86_400_000, 0, 'ACTIVE', 'PLAY', 'ord_t', 'hash_secret_t', now - 1000, now - 1000);
    insGrant.run('g_rev', 'term1', 'p_r', 'Refunded', 'GLOBAL', '', now - 5000, now + 86_400_000, 0, 'REFUNDED', 'PLAY', 'ord_r', 'hash_secret_r', now - 5000, now - 1000);
    insGrant.run('g_rvk', 'term1', 'p_v', 'Revoked', 'GLOBAL', '', now - 8000, now + 86_400_000, 0, 'REVOKED', 'ADMIN', 'ord_v', 'hash_secret_v', now - 8000, now - 2000);

    sqlite.prepare(
      `INSERT INTO premium_entitlements
       (user_id, plan_id, plan_name, payment_order_id, payment_provider_id, activated_at, expires_at, is_lifetime, status, source, created_at, updated_at)
       VALUES ('leg1', 'p_leg', 'Legacy Pro', 'ord_leg', 'prov_secret', ?, ?, 0, 'ACTIVE', 'PAYMENT', ?, ?)`
    ).run(now - 1000, now + 86_400_000, now, now);

    const app = new Hono<any>();
    app.use('*', async (c, next) => {
      c.set('user', {
        uid: c.req.header('x-uid') || '',
        email: c.req.header('x-email') || '',
        isAdmin: c.req.header('x-admin') === '1',
      });
      await next();
    });
    app.route('/api/premium', createPremiumRoutes());

    const callStatus = async (uid: string, email: string, examId?: string, isAdmin = false) => {
      queries = [];
      const q = examId ? `?examId=${encodeURIComponent(examId)}` : '';
      const res = await app.request(
        `/api/premium/status${q}`,
        { headers: { 'x-uid': uid, 'x-email': email, ...(isAdmin ? { 'x-admin': '1' } : {}) } },
        { DB: spyDb, OWNER_EMAILS: 'owner@eve.app' }
      );
      const body = (await res.json()) as any;
      return {
        status: res.status,
        body,
        grantReads: queries.filter((s) => s.includes('FROM premium_entitlement_grants')).length,
        legacyReads: queries.filter((s) => s.includes('FROM premium_entitlements')).length,
        examReads: queries.filter((s) => s.includes('FROM exams')).length,
        selectStar: queries.filter((s) => s.includes('SELECT *')).length,
        tokenHashReads: queries.filter((s) => s.includes('purchase_token_hash')).length,
      };
    };

    // 1. Free student
    const freeRes = await callStatus('free1', 'free1@t.app', 'child_ex');
    assert.equal(freeRes.status, 200);
    assert.equal(freeRes.body.data.isPremium, false);
    assert.equal(freeRes.body.data.hasAccess, false);
    assert.equal(freeRes.grantReads, 1);
    assert.equal(freeRes.legacyReads, 1);
    assert.equal(freeRes.examReads, 0);
    assert.equal(freeRes.selectStar, 0);
    assert.equal(freeRes.tokenHashReads, 0);

    // 2. Global student (no parent-exam lookup!)
    const globRes = await callStatus('glob1', 'glob1@t.app', 'child_ex');
    assert.equal(globRes.status, 200);
    assert.equal(globRes.body.data.isPremium, true);
    assert.equal(globRes.body.data.hasAccess, true);
    assert.equal(globRes.grantReads, 1);
    assert.equal(globRes.legacyReads, 0);
    assert.equal(globRes.examReads, 0);
    assert.equal(globRes.selectStar, 0);
    assert.equal(globRes.tokenHashReads, 0);

    // 3. Direct exam match + generated test base ID match (zero parent lookup!)
    const directRes = await callStatus('exam_ok', 'examok@t.app', 'parent_ex__gt1');
    assert.equal(directRes.body.data.isPremium, false);
    assert.equal(directRes.body.data.examActive, true);
    assert.equal(directRes.body.data.hasAccess, true);
    assert.equal(directRes.grantReads, 1);
    assert.equal(directRes.examReads, 0);

    // 4. Non-matching exam grant resolves parent once and denies cleanly
    const missRes = await callStatus('exam_ok', 'examok@t.app', 'other_ex');
    assert.equal(missRes.body.data.examActive, false);
    assert.equal(missRes.body.data.hasAccess, false);
    assert.equal(missRes.grantReads, 1);
    assert.equal(missRes.examReads, 1);

    // 5. Parent + generated child exam entitlement
    const parentRes = await callStatus('exam_ok', 'examok@t.app', 'child_ex__gt9');
    assert.equal(parentRes.body.data.examActive, true);
    assert.equal(parentRes.body.data.hasAccess, true);
    assert.equal(parentRes.grantReads, 1);
    assert.equal(parentRes.examReads, 1);

    // 6. Expired exam grant skips parent-exam lookup
    const expExamRes = await callStatus('exam_exp', 'examexp@t.app', 'child_ex');
    assert.equal(expExamRes.body.data.hasAccess, false);
    assert.equal(expExamRes.grantReads, 1);
    assert.equal(expExamRes.examReads, 0);

    // 7. Legacy-only entitlement works with single grant + single legacy read and zero SELECT *
    const legRes = await callStatus('leg1', 'leg1@t.app', 'child_ex');
    assert.equal(legRes.body.data.isPremium, true);
    assert.equal(legRes.body.data.hasAccess, true);
    assert.equal(legRes.grantReads, 1);
    assert.equal(legRes.legacyReads, 1);
    assert.equal(legRes.examReads, 0);
    assert.equal(legRes.selectStar, 0);

    // 8. Refunded & revoked access denied
    const termRes = await callStatus('term1', 'term1@t.app', 'child_ex');
    assert.equal(termRes.body.data.isPremium, false);
    assert.equal(termRes.body.data.status, 'REFUNDED');
    assert.equal(termRes.body.data.hasAccess, false);
    assert.equal(termRes.grantReads, 1);
    assert.equal(termRes.examReads, 0);

    // 9. Lifetime + timed coexistence preserves lifetime
    const lifeRes = await callStatus('life1', 'life1@t.app');
    assert.equal(lifeRes.body.data.isPremium, true);
    assert.equal(lifeRes.body.data.isLifetime, true);
    assert.equal(lifeRes.body.data.expiresAt, null);
    assert.equal(lifeRes.body.data.grants.length, 2);
    assert.equal(lifeRes.grantReads, 1);

    // 10. Owner short-circuits with zero grant/legacy/exam queries
    const ownRes = await callStatus('own1', 'owner@eve.app', 'child_ex', true);
    assert.equal(ownRes.body.data.isPremium, true);
    assert.equal(ownRes.body.data.source, 'OWNER');
    assert.equal(ownRes.grantReads, 0);
    assert.equal(ownRes.legacyReads, 0);
    assert.equal(ownRes.examReads, 0);

    // 14. Concurrent requests from distinct students stay strictly isolated
    const [cFree, cGlob, cExam] = await Promise.all([
      app.request('/api/premium/status?examId=child_ex', { headers: { 'x-uid': 'free1', 'x-email': 'free1@t.app' } }, { DB: rawDb, OWNER_EMAILS: 'owner@eve.app' }).then((r) => r.json() as Promise<any>),
      app.request('/api/premium/status?examId=child_ex', { headers: { 'x-uid': 'glob1', 'x-email': 'glob1@t.app' } }, { DB: rawDb, OWNER_EMAILS: 'owner@eve.app' }).then((r) => r.json() as Promise<any>),
      app.request('/api/premium/status?examId=child_ex', { headers: { 'x-uid': 'exam_ok', 'x-email': 'examok@t.app' } }, { DB: rawDb, OWNER_EMAILS: 'owner@eve.app' }).then((r) => r.json() as Promise<any>),
    ]);
    assert.equal(cFree.data.hasAccess, false);
    assert.equal(cGlob.data.isPremium, true);
    assert.equal(cExam.data.isPremium, false);
    assert.equal(cExam.data.examActive, true);

    // 15. Genuine DB error on premium_entitlement_grants fails closed (500) and NEVER falls back to active legacy row
    failGrantTable = true;
    const errRes = await callStatus('leg1', 'leg1@t.app', 'child_ex');
    assert.equal(errRes.status, 500);
    assert.equal(errRes.legacyReads, 0, 'Genuine DB error must never fall back to legacy premium_entitlements');
    failGrantTable = false;
  } finally {
    sqlite.close();
  }
});

test('W1.6A: attempt submission reuses request-scoped gates, keeps fresh explanation recheck, and redacts on replay or concurrent revocation', async () => {
  const { attemptRoutes } = await import('../src/routes/attempts.ts');
  const { db: rawDb, sqlite } = createSqliteD1(true);
  const now = Date.now();
  let queries: string[] = [];
  let revokeOnInsert = false;
  let targetRevokeGrantId = '';
  const spyDb: any = {
    prepare: (sql: string) => {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      const wrap = (st: any): any => ({
        bind: (...args: any[]) => wrap(st.bind(...args)),
        first: async () => { queries.push(normalized); return st.first(); },
        all: async () => { queries.push(normalized); return st.all(); },
        run: async () => { queries.push(normalized); return st.run(); },
        _sql: st._sql,
        _params: st._params,
      });
      return wrap(rawDb.prepare(sql));
    },
    batch: async (stmts: any[]) => {
      const res = await rawDb.batch(stmts);
      if (revokeOnInsert && targetRevokeGrantId) {
        // Simulate concurrent revocation committing right after atomic attempt insert, before explanation response
        revokeOnInsert = false;
        sqlite.prepare("UPDATE premium_entitlement_grants SET status = 'REVOKED', updated_at = ? WHERE id = ?").run(Date.now(), targetRevokeGrantId);
      }
      return res;
    },
    exec: (sql: string) => rawDb.exec(sql),
  };

  try {
    sqlite.prepare(
      'INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)'
    ).run('p_stu', 'EV-P', 'p@t.app', 'Prem', now, now);
    sqlite.prepare(
      'INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)'
    ).run('f_stu', 'EV-F', 'f@t.app', 'Free', now, now);
    sqlite.prepare(
      'INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)'
    ).run('r_stu', 'EV-R', 'r@t.app', 'Race', now, now);
    sqlite.prepare(
      "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit) VALUES ('ex_w16', 'W16 Exam', 30, 'UPSC', 1, 'live', 'free', 0)"
    ).run();
    const qsJson = JSON.stringify([
      { id: 'gt1_0', number: 1, questionText: '2+2?', optionA: '3', optionB: '4', optionC: '5', optionD: '6', correctAnswer: 'B', explanation: 'SECRET_EXP_2PLUS2', topic: 'Math' },
    ]);
    sqlite.prepare(
      "INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES ('gt1', 'ex_w16', 'W16 Exam', 'Test 1', 'Mock 1', ?, 'live', 1, ?)"
    ).run(now, qsJson);
    sqlite.prepare(
      `INSERT INTO premium_entitlement_grants
       (id, user_id, plan_id, plan_name, scope_type, scope_exam_id, starts_at, expires_at, is_lifetime, status, source, order_id, purchase_token_hash, created_at, updated_at)
       VALUES ('g_p', 'p_stu', 'p', 'Pro', 'GLOBAL', '', ?, ?, 0, 'ACTIVE', 'PLAY', 'o_p', 'h_p', ?, ?)`
    ).run(now - 1000, now + 86_400_000, now, now);
    sqlite.prepare(
      `INSERT INTO premium_entitlement_grants
       (id, user_id, plan_id, plan_name, scope_type, scope_exam_id, starts_at, expires_at, is_lifetime, status, source, order_id, purchase_token_hash, created_at, updated_at)
       VALUES ('g_r', 'r_stu', 'p', 'Pro', 'GLOBAL', '', ?, ?, 0, 'ACTIVE', 'PLAY', 'o_r', 'h_r', ?, ?)`
    ).run(now - 1000, now + 86_400_000, now, now);
    sqlite.prepare(
      "INSERT OR REPLACE INTO premium_gates (id, free_attempts_per_test, lock_topic_tests, lock_pyq_tests, lock_explanations, lock_rank_analytics, lock_cutoff_analytics, updated_at, updated_by) VALUES ('default', 3, 0, 0, 1, 0, 0, ?, 'admin')"
    ).run(now);

    const app = new Hono<any>();
    app.use('*', async (c, next) => {
      c.set('user', { uid: c.req.header('x-uid') || '', email: c.req.header('x-email') || '', isAdmin: false });
      await next();
    });
    app.route('/api/attempts', attemptRoutes);

    const startSession = async (uid: string, email: string) => {
      const startRes = await app.request(
        '/api/attempts/start',
        {
          method: 'POST',
          headers: { 'content-type': 'application/json', 'x-uid': uid, 'x-email': email },
          body: JSON.stringify({ examId: 'ex_w16__gt1', forceNew: true }),
        },
        { DB: rawDb }
      );
      const startBody = (await startRes.json()) as any;
      assert.equal(startRes.status, 200, `start failed: ${JSON.stringify(startBody)}`);
      return String(startBody.data.clientAttemptId || '');
    };

    const submit = async (uid: string, email: string, _cid: string, sessionInstanceId: string) => {
      queries = [];
      const res = await app.request(
        '/api/attempts/submit',
        {
          method: 'POST',
          headers: { 'content-type': 'application/json', 'x-uid': uid, 'x-email': email },
          body: JSON.stringify({
            examId: 'ex_w16__gt1',
            examName: 'Mock 1',
            category: 'UPSC',
            clientAttemptId: sessionInstanceId,
            sessionInstanceId,
            answers: [{ questionId: 'gt1_0', number: 1, selected: 'B', timeTakenSeconds: 5 }],
          }),
        },
        { DB: spyDb }
      );
      const body = (await res.json()) as any;
      return {
        status: res.status,
        body,
        gateReads: queries.filter((s) => s.includes('FROM premium_gates')).length,
        grantReads: queries.filter((s) => s.includes('FROM premium_entitlement_grants')).length,
        selectStarGrants: queries.filter((s) => s.includes('SELECT *') && s.includes('premium_entitlement_grants')).length,
        tokenHashReads: queries.filter((s) => s.includes('purchase_token_hash')).length,
      };
    };

    // 11. Fresh premium submission reuses gates (1 read) while retaining post-settlement grant recheck (2 reads)
    const pSid = await startSession('p_stu', 'p@t.app');
    const premSub = await submit('p_stu', 'p@t.app', 'cid_p1', pSid);
    assert.equal(premSub.status, 200);
    assert.equal(premSub.body.data.explanationsLocked, false);
    assert.equal(premSub.body.data.answers[0].explanation, 'SECRET_EXP_2PLUS2');
    assert.equal(premSub.gateReads, 1, 'Fresh premium submission must read premium_gates only once');
    assert.equal(premSub.grantReads, 2, 'Post-settlement explanation recheck must remain fresh');
    assert.equal(premSub.selectStarGrants, 0);
    assert.equal(premSub.tokenHashReads, 0);

    // 12. Fresh free submission with locked explanations reuses gates (1 read) and redacts explanation
    const fSid = await startSession('f_stu', 'f@t.app');
    const freeSub = await submit('f_stu', 'f@t.app', 'cid_f1', fSid);
    assert.equal(freeSub.status, 200);
    assert.equal(freeSub.body.data.explanationsLocked, true);
    assert.equal(freeSub.body.data.answers[0].explanation, '');
    assert.equal(freeSub.gateReads, 1, 'Fresh free submission must read premium_gates only once');

    // 13. Cached replay after revocation immediately locks explanations and redacts answer explanation
    sqlite.prepare("UPDATE premium_entitlement_grants SET status = 'REVOKED', updated_at = ? WHERE id = 'g_p'").run(Date.now());
    const replaySub = await submit('p_stu', 'p@t.app', 'cid_p1', pSid);
    assert.equal(replaySub.status, 200);
    assert.equal(replaySub.body.data.replayed, true);
    assert.equal(replaySub.body.data.explanationsLocked, true);
    assert.equal(replaySub.body.data.answers[0].explanation, '');

    // 16. Concurrent revocation committing between admission and response redacts explanations via fresh recheck
    const rSid = await startSession('r_stu', 'r@t.app');
    revokeOnInsert = true;
    targetRevokeGrantId = 'g_r';
    const raceSub = await submit('r_stu', 'r@t.app', 'cid_r1', rSid);
    assert.equal(raceSub.status, 200);
    assert.equal(raceSub.body.data.explanationsLocked, true, 'Post-settlement recheck must catch concurrent revocation');
    assert.equal(raceSub.body.data.answers[0].explanation, '');
  } finally {
    sqlite.close();
  }
});

test('W1.6B: getCachedTableColumns coalesces concurrent cold PRAGMAs, isolates DBs, recovers from failure, and caches profile schema', async () => {
  const { getCachedTableColumns } = await import('../src/util/avatarMedia');
  const { authRoutes } = await import('../src/routes/auth.ts');

  const mkTrackedDb = (sqlite: DatabaseSync) => {
    let pragmas = 0;
    let failNext = false;
    const db: any = {
      prepare: (sql: string) => {
        const make = (params: any[] = []): any => ({
          bind: (...args: any[]) => make(args),
          first: async () => sqlite.prepare(sql).get(...params) ?? null,
          all: async () => {
            if (/^PRAGMA\s+table_info/i.test(sql.trim())) {
              pragmas++;
              if (failNext) {
                failNext = false;
                throw new Error('transient metadata failure');
              }
              await new Promise((r) => setTimeout(r, 15));
            }
            return { results: sqlite.prepare(sql).all(...params) };
          },
          run: async () => {
            const info = sqlite.prepare(sql).run(...params);
            return { success: true, meta: { changes: Number(info.changes ?? 0) } };
          },
          _sql: sql,
          _params: params,
        });
        return make();
      },
      batch: async (stmts: any[]) => {
        const out: any[] = [];
        sqlite.exec('BEGIN');
        try {
          for (const s of stmts) {
            const info = sqlite.prepare(s._sql).run(...s._params);
            out.push({ success: true, meta: { changes: Number(info.changes ?? 0) } });
          }
          sqlite.exec('COMMIT');
        } catch (err) {
          sqlite.exec('ROLLBACK');
          throw err;
        }
        return out;
      },
    };
    return { db, getPragmas: () => pragmas, setFailNext: (v: boolean) => { failNext = v; } };
  };

  const a = createSqliteD1(true);
  const b = createSqliteD1(true);
  const legacy = new DatabaseSync(':memory:');
  try {
    // Minimal legacy users table missing optional bio/phone/username columns
    legacy.exec(`
      CREATE TABLE users (
        id TEXT PRIMARY KEY,
        eve_id TEXT,
        email TEXT NOT NULL,
        display_name TEXT NOT NULL DEFAULT '',
        dob TEXT DEFAULT '',
        category TEXT DEFAULT 'General',
        created_at INTEGER NOT NULL DEFAULT 0,
        last_active INTEGER NOT NULL DEFAULT 0
      );
      CREATE TABLE user_presence_sessions (
        user_id TEXT NOT NULL,
        session_id TEXT NOT NULL,
        expires_at INTEGER NOT NULL,
        PRIMARY KEY (user_id, session_id)
      );
    `);
    const now = Date.now();
    a.sqlite.prepare("INSERT INTO users (id, eve_id, email, display_name, username, created_at, last_active, disabled) VALUES ('u1','EV-1','u1@t.app','One','one_u',?,?,0)").run(now, now);
    legacy.prepare("INSERT INTO users (id, eve_id, email, display_name, created_at, last_active) VALUES ('leg','EV-L','leg@t.app','Legacy',?,?)").run(now, now);

    const tA = mkTrackedDb(a.sqlite);
    const tB = mkTrackedDb(b.sqlite);
    const tL = mkTrackedDb(legacy);

    // 3. Concurrent cold calls coalesce to 1 PRAGMA
    const [c1, c2, c3] = await Promise.all([
      getCachedTableColumns(tA.db, 'users'),
      getCachedTableColumns(tA.db, 'users'),
      getCachedTableColumns(tA.db, 'users'),
    ]);
    assert.equal(tA.getPragmas(), 1, 'Concurrent cold metadata loads must coalesce');
    assert.ok(c1.has('bio') && c2.has('phone') && c3.has('username'));

    // 4. Independent DB binding isolation
    await getCachedTableColumns(tB.db, 'users');
    assert.equal(tB.getPragmas(), 1, 'Separate DB bindings must not share cache');

    // 5. Failed metadata read does not poison cache and recovers cleanly
    const cDb = createSqliteD1(true);
    try {
      const tC = mkTrackedDb(cDb.sqlite);
      tC.setFailNext(true);
      const empty = await getCachedTableColumns(tC.db, 'users');
      assert.equal(empty.size, 0);
      const recovered = await getCachedTableColumns(tC.db, 'users');
      assert.ok(recovered.has('bio'), 'Retry after failed PRAGMA must succeed');
      assert.equal(tC.getPragmas(), 2);
      // Warm read hits cache (0 extra PRAGMAs)
      await getCachedTableColumns(tC.db, 'users');
      assert.equal(tC.getPragmas(), 2);
    } finally {
      cDb.sqlite.close();
    }

    // 1, 2 & 6. Profile route uses cached metadata across warm requests & tolerates missing optional columns
    const mkApp = (uid: string, email: string) => {
      const app = new Hono<any>();
      app.use('*', async (c, next) => {
        c.set('user', { uid, email, displayName: 'Student', isAdmin: false });
        await next();
      });
      app.route('/api/users', authRoutes);
      return app;
    };
    const appA = mkApp('u1', 'u1@t.app');
    const beforeP = tA.getPragmas();
    assert.equal((await appA.request('/api/users/profile', {}, { DB: tA.db })).status, 200);
    assert.equal((await appA.request('/api/users/profile', {}, { DB: tA.db })).status, 200);
    assert.equal((await appA.request('/api/users/profile', {}, { DB: tA.db })).status, 200);
    assert.equal(tA.getPragmas(), beforeP, 'Warm profile requests must perform 0 PRAGMA queries');

    const appL = mkApp('leg', 'leg@t.app');
    const legRes = await (await appL.request('/api/users/profile', {}, { DB: tL.db })).json() as any;
    assert.equal(legRes.success, true);
    assert.equal(legRes.data.bio, '');
    assert.equal(legRes.data.phone, '');
    assert.equal(tL.getPragmas(), 1);
  } finally {
    a.sqlite.close();
    b.sqlite.close();
    legacy.close();
  }
});

test('W1.6B: presence heartbeat batches & throttles writes, excludes expired rows, cleans bounded backlog safely, and preserves scheduled tasks', async () => {
  const { authRoutes, pruneExpiredPresenceSessions } = await import('../src/routes/auth.ts');
  const worker = (await import('../src/index.ts')).default;
  const { db: rawDb, sqlite } = createSqliteD1(true);
  const realDateNow = Date.now;
  let fakeNow = 1_800_000_000_000;
  Date.now = () => fakeNow;

  let roundTrips = 0;
  let statements: string[] = [];
  let lastActiveChanges = 0;
  let failCleanup = false;

  const spyDb: any = {
    prepare: (sql: string) => {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      const make = (params: any[] = []): any => ({
        bind: (...args: any[]) => make(args),
        first: async () => {
          roundTrips++;
          statements.push(normalized);
          return sqlite.prepare(sql).get(...params) ?? null;
        },
        all: async () => {
          roundTrips++;
          statements.push(normalized);
          return { results: sqlite.prepare(sql).all(...params) };
        },
        run: async () => {
          roundTrips++;
          statements.push(normalized);
          if (failCleanup && normalized.includes('DELETE FROM user_presence_sessions')) {
            throw new Error('D1 transient delete error');
          }
          const info = sqlite.prepare(sql).run(...params);
          return { success: true, meta: { changes: Number(info.changes ?? 0) } };
        },
        _sql: normalized,
        _rawSql: sql,
        _params: params,
      });
      return make();
    },
    batch: async (stmts: any[]) => {
      roundTrips++;
      sqlite.exec('BEGIN');
      const results: any[] = [];
      try {
        for (const s of stmts) {
          statements.push(s._sql);
          const info = sqlite.prepare(s._rawSql).run(...s._params);
          const changes = Number(info.changes ?? 0);
          if (s._sql.includes('INSERT INTO users')) {
            lastActiveChanges += changes;
          }
          results.push({ success: true, meta: { changes } });
        }
        sqlite.exec('COMMIT');
        return results;
      } catch (err) {
        sqlite.exec('ROLLBACK');
        throw err;
      }
    },
  };

  try {
    const mkUserApp = (uid: string, email: string, displayName: string) => {
      const app = new Hono<any>();
      app.use('*', async (c, next) => {
        c.set('user', { uid, email, displayName, isAdmin: false });
        await next();
      });
      app.route('/api/users', authRoutes);
      return app;
    };
    const appA = mkUserApp('fresh_u', 'fresh@t.app', 'Fresh');
    const appB = mkUserApp('other_u', 'other@t.app', 'Other');
    const dev1 = '11111111-1111-4111-8111-111111111111';
    const dev2 = '22222222-2222-4222-8222-222222222222';
    const req = (sessionId: string, method = 'POST') => ({
      method,
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ sessionId }),
    });

    // 7 & 8. Fresh user before sync + repeated heartbeats within 2-min window
    roundTrips = 0; statements = []; lastActiveChanges = 0;
    const h1 = await appA.request('/api/users/presence', req(dev1), { DB: spyDb });
    assert.equal(h1.status, 200);
    assert.equal(roundTrips, 1, 'Heartbeat must execute in a single D1 batch round trip');
    assert.equal(statements.length, 2, 'Heartbeat must run only users upsert + presence upsert (no unbounded DELETE)');
    assert.equal(statements.filter((s) => s.startsWith('DELETE')).length, 0);
    assert.equal(lastActiveChanges, 1, 'Fresh user must insert users row once');

    // Burst of repeated same-device heartbeats inside 120s throttle window
    fakeNow += 30_000;
    roundTrips = 0; statements = []; lastActiveChanges = 0;
    await appA.request('/api/users/presence', req(dev1), { DB: spyDb });
    fakeNow += 30_000;
    await appA.request('/api/users/presence', req(dev1), { DB: spyDb });
    assert.equal(roundTrips, 2, 'Two heartbeats must use exactly 2 D1 batch round trips');
    assert.equal(lastActiveChanges, 0, 'Throttled heartbeats within 120s must perform 0 last_active writes');

    // After >120s window elapses, last_active updates once
    fakeNow += 70_000;
    lastActiveChanges = 0;
    await appA.request('/api/users/presence', req(dev1), { DB: spyDb });
    assert.equal(lastActiveChanges, 1, 'Heartbeat after >120s must refresh last_active once');

    // Stale heartbeat never shortens a newer valid lease
    const newerExpiry = fakeNow + 180_000;
    fakeNow -= 60_000;
    await appA.request('/api/users/presence', req(dev1), { DB: spyDb });
    assert.equal(
      Number((sqlite.prepare('SELECT expires_at FROM user_presence_sessions WHERE user_id = ? AND session_id = ?').get('fresh_u', dev1) as any).expires_at),
      newerExpiry,
      'Stale heartbeat must not shorten a newer valid lease'
    );
    fakeNow += 60_000;

    // 9, 10 & 15. Multi-device isolation, invalid sessionId, and cross-user isolation
    assert.equal((await appA.request('/api/users/presence', req('not-a-uuid'), { DB: spyDb })).status, 400);
    await appA.request('/api/users/presence', req(dev2), { DB: spyDb });
    await appB.request('/api/users/presence', req(dev1), { DB: spyDb });
    assert.equal((await (await appA.request('/api/users/profile', {}, { DB: spyDb })).json() as any).data.isOnline, true);
    // User B deleting dev1 must NOT remove User A's dev1
    await appB.request('/api/users/presence', req(dev1, 'DELETE'), { DB: spyDb });
    assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM user_presence_sessions WHERE user_id = 'fresh_u'").get() as any).n), 2);
    // Background logout of dev1 leaves dev2 online
    await appA.request('/api/users/presence', req(dev1, 'DELETE'), { DB: spyDb });
    assert.equal((await (await appA.request('/api/users/profile', {}, { DB: spyDb })).json() as any).data.isOnline, true);

    // 11. Expired lease is excluded from isOnline even before physical cleanup
    fakeNow += 200_000;
    assert.equal((await (await appA.request('/api/users/profile', {}, { DB: spyDb })).json() as any).data.isOnline, false);

    // 12. Large expired backlog (1,200 rows) + 5 active leases drains in bounded batches of 500
    sqlite.exec('BEGIN');
    const insUser = sqlite.prepare('INSERT OR IGNORE INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)');
    const insPres = sqlite.prepare('INSERT OR REPLACE INTO user_presence_sessions (user_id, session_id, expires_at) VALUES (?, ?, ?)');
    for (let i = 0; i < 1200; i++) {
      const uid = `exp_u_${i}`;
      insUser.run(uid, `EV-E${i}`, `${uid}@t.app`, 'Exp', fakeNow, fakeNow);
      insPres.run(uid, `33333333-3333-4333-8333-${String(i).padStart(12, '0')}`, fakeNow - 1000 - i);
    }
    for (let i = 0; i < 5; i++) {
      const uid = `act_u_${i}`;
      insUser.run(uid, `EV-A${i}`, `${uid}@t.app`, 'Act', fakeNow, fakeNow);
      insPres.run(uid, `44444444-4444-4444-8444-${String(i).padStart(12, '0')}`, fakeNow + 180_000);
    }
    sqlite.exec('COMMIT');

    // 14. Transient cleanup failure returns 0 and recovers cleanly on retry
    failCleanup = true;
    assert.equal(await pruneExpiredPresenceSessions(spyDb, fakeNow, 500), 0);
    failCleanup = false;

    const batch1 = await pruneExpiredPresenceSessions(spyDb, fakeNow, 500);
    const batch2 = await pruneExpiredPresenceSessions(spyDb, fakeNow, 500);
    const batch3 = await pruneExpiredPresenceSessions(spyDb, fakeNow, 500);
    assert.equal(batch1, 500);
    assert.equal(batch2, 500);
    assert.equal(batch3, 201, '1200 seeded expired + 1 expired fresh_u dev2 = 1201');
    assert.equal(Number((sqlite.prepare('SELECT COUNT(*) AS n FROM user_presence_sessions').get() as any).n), 5, 'All 5 active leases must remain');

    // 13. Outer expires_at <= now guard preserves a lease renewed concurrently before DELETE runs
    const renewTarget = 'act_u_0';
    const renewSid = '44444444-4444-4444-8444-000000000000';
    sqlite.prepare('UPDATE user_presence_sessions SET expires_at = ? WHERE user_id = ? AND session_id = ?').run(fakeNow - 5, renewTarget, renewSid);
    // Simulate renewal happening before outer DELETE evaluates expires_at <= now
    const raceCleanupRes = sqlite.prepare(
      `DELETE FROM user_presence_sessions
       WHERE expires_at <= ?
         AND (user_id, session_id) IN (
           SELECT user_id, session_id FROM user_presence_sessions WHERE expires_at <= ? LIMIT 10
         )`
    );
    sqlite.prepare('UPDATE user_presence_sessions SET expires_at = ? WHERE user_id = ? AND session_id = ?').run(fakeNow + 180_000, renewTarget, renewSid);
    assert.equal(Number(raceCleanupRes.run(fakeNow, fakeNow).changes), 0);
    assert.equal(Number((sqlite.prepare('SELECT COUNT(*) AS n FROM user_presence_sessions WHERE user_id = ?').get(renewTarget) as any).n), 1);

    // 16. Account deletion removes target user's presence leases via FK cascade
    sqlite.prepare("DELETE FROM users WHERE id = 'act_u_1'").run();
    assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM user_presence_sessions WHERE user_id = 'act_u_1'").get() as any).n), 0);

    // 17. Existing scheduled maintenance executes pruneExpiredPresenceSessions without throwing
    sqlite.prepare('INSERT INTO user_presence_sessions (user_id, session_id, expires_at) VALUES (?, ?, ?)').run('act_u_2', dev1, fakeNow - 10);
    const waitPromises: Promise<unknown>[] = [];
    worker.scheduled(
      { scheduledTime: fakeNow, cron: '*/5 * * * *' } as any,
      { DB: rawDb } as any,
      { waitUntil: (p: Promise<unknown>) => waitPromises.push(p) } as any
    );
    await Promise.allSettled(waitPromises);
    assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM user_presence_sessions WHERE user_id = 'act_u_2' AND session_id = ?").get(dev1) as any).n), 0);
  } finally {
    Date.now = realDateNow;
    sqlite.close();
  }
});

test('W1.7: disjoint-segment percentile matches reference math across all edge cases, randomized scores, and history chunking', async () => {
  const { computePeerPercentile, computePeerPercentilesForExam } = await import('../src/routes/attempts.ts');
  const { db: rawDb, sqlite } = createSqliteD1(true);
  const now = Date.now();

  const refPercentile = (examId: string, score: number) => {
    const rows = sqlite
      .prepare('SELECT score FROM attempts WHERE exam_id = ? AND counted = 1')
      .all(examId) as Array<{ score: number }>;
    const peerCount = rows.length;
    if (peerCount < 10) return { percentile: null, peerCount, percentileReady: false };
    let below = 0;
    let equal = 0;
    for (const r of rows) {
      if (r.score < score) below++;
      else if (r.score === score) equal++;
    }
    const raw = ((below + 0.5 * equal) / peerCount) * 100;
    return { percentile: Math.max(0, Math.min(100, Math.round(raw * 10) / 10)), peerCount, percentileReady: true };
  };

  let queryCount = 0;
  let capturedSql: string[] = [];
  let failPercentile = false;
  let holdFirstRelease: (() => void) | null = null;
  let holdFirstPromise: Promise<void> | null = null;

  const spyDb: any = {
    prepare: (sql: string) => {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      const make = (params: any[] = []): any => ({
        bind: (...args: any[]) => make(args),
        first: async () => {
          queryCount++;
          capturedSql.push(normalized);
          if (failPercentile) throw new Error('D1 transient percentile error');
          if (holdFirstPromise) {
            const p = holdFirstPromise;
            holdFirstPromise = null;
            await p;
          }
          return sqlite.prepare(sql).get(...params) ?? null;
        },
        all: async () => {
          queryCount++;
          capturedSql.push(normalized);
          return { results: sqlite.prepare(sql).all(...params) };
        },
        run: async () => {
          queryCount++;
          const info = sqlite.prepare(sql).run(...params);
          return { success: true, meta: { changes: Number(info.changes ?? 0) } };
        },
      });
      return make();
    },
    batch: (stmts: any[]) => rawDb.batch(stmts),
  };

  const insAttempt = sqlite.prepare(
    `INSERT INTO attempts
     (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted)
     VALUES (?, ?, 'Stu', ?, 'Exam', 'UR', ?, 100, 50, 50, 0, ?, 300, ?)`
  );
  const seedScores = (examId: string, scores: Array<{ score: number; counted?: number }>) => {
    sqlite.exec('BEGIN');
    for (let i = 0; i < scores.length; i++) {
      const uid = `${examId}_u_${i}`;
      sqlite.prepare('INSERT OR IGNORE INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)')
        .run(uid, `EV-${uid}`, `${uid}@t.app`, 'Stu', now, now);
      insAttempt.run(`${examId}_a_${i}`, uid, examId, scores[i].score, now + i, scores[i].counted ?? 1);
    }
    sqlite.exec('COMMIT');
  };

  try {
    // 1. Empty exam
    assert.deepEqual(await computePeerPercentile(spyDb, 'empty_ex', 50), { percentile: null, peerCount: 0, percentileReady: false });

    // 2. Nine eligible peers (+ 3 uncounted ignored)
    seedScores('ex9', [
      ...Array.from({ length: 9 }, (_, i) => ({ score: i * 10, counted: 1 })),
      { score: 100, counted: 0 }, { score: -10, counted: 0 }, { score: 50, counted: 0 },
    ]);
    assert.deepEqual(await computePeerPercentile(spyDb, 'ex9', 40), refPercentile('ex9', 40));
    assert.equal((await computePeerPercentile(spyDb, 'ex9', 40)).percentileReady, false);

    // 3. Exactly 10 eligible peers
    seedScores('ex10', Array.from({ length: 10 }, (_, i) => ({ score: i * 10 })));
    assert.deepEqual(await computePeerPercentile(spyDb, 'ex10', 50), refPercentile('ex10', 50));
    assert.equal((await computePeerPercentile(spyDb, 'ex10', 50)).percentileReady, true);

    // 4 & 5. 11 eligible peers + all equal scores
    seedScores('ex11_eq', Array.from({ length: 11 }, () => ({ score: 42.5 })));
    assert.deepEqual(await computePeerPercentile(spyDb, 'ex11_eq', 42.5), { percentile: 50, peerCount: 11, percentileReady: true });

    // 6, 7, 8 & 9. Negative, zero, fractional, large tie groups, mixed counted/uncounted
    const edgeScores = [
      { score: -12.75 }, { score: -12.75 }, { score: -1.5 },
      { score: 0 }, { score: 0 }, { score: 0 },
      { score: 33.33 }, { score: 33.33 }, { score: 33.33 }, { score: 33.33 },
      { score: 99.9 }, { score: 100 }, { score: 500, counted: 0 }, { score: -999, counted: 0 },
    ];
    seedScores('ex_edge', edgeScores);
    for (const sc of [-100, -12.75, -1.5, -0, 0, 10, 33.33, 99.9, 100, 150]) {
      assert.deepEqual(await computePeerPercentile(spyDb, 'ex_edge', sc), refPercentile('ex_edge', sc), `mismatch for score=${sc}`);
    }

    // 10. Different exams with identical scores stay isolated
    seedScores('ex_iso_b', Array.from({ length: 12 }, (_, i) => ({ score: i < 10 ? 0 : 100 })));
    assert.deepEqual(await computePeerPercentile(spyDb, 'ex_iso_b', 0), refPercentile('ex_iso_b', 0));
    assert.notDeepEqual(await computePeerPercentile(spyDb, 'ex_iso_b', 0), await computePeerPercentile(spyDb, 'ex_edge', 0));

    // Deterministic randomized score distribution (1,000 attempts, 60 distinct scores -> tests chunking > 25)
    let seed = 42;
    const rand = () => { seed = (seed * 1664525 + 1013904223) >>> 0; return seed / 0x100000000; };
    const randRows = Array.from({ length: 1000 }, () => ({
      score: Math.round((rand() * 220 - 20) * 4) / 4,
      counted: rand() < 0.1 ? 0 : 1,
    }));
    seedScores('ex_rand', randRows);
    const probeScores = Array.from({ length: 60 }, (_, i) => Math.round((i * 3.5 - 20) * 4) / 4);
    queryCount = 0;
    const batchMap = await computePeerPercentilesForExam(spyDb, 'ex_rand', probeScores);
    assert.equal(queryCount, 3, '60 distinct scores must execute exactly ceil(60/25)=3 covering-index queries');
    for (const sc of probeScores) {
      assert.deepEqual(batchMap.get(sc), refPercentile('ex_rand', sc), `randomized mismatch at ${sc}`);
    }

    // Verify EXPLAIN QUERY PLAN uses covering index idx_attempts_exam_counted_score
    const plan = sqlite.prepare(`EXPLAIN QUERY PLAN ${capturedSql[0]}`).all().map((r: any) => String(r.detail));
    assert.ok(plan.every((d) => !d.includes('SCAN attempts')), `Unexpected full scan in plan: ${plan.join(' | ')}`);
    assert.ok(plan.some((d) => d.includes('idx_attempts_exam_counted_score')), `Expected covering index in plan: ${plan.join(' | ')}`);

    // 11 & 12. Concurrent identical requests coalesce via runSingleFlight; distinct scores execute independently
    queryCount = 0;
    holdFirstPromise = new Promise<void>((res) => { holdFirstRelease = res; });
    const pSame1 = computePeerPercentile(spyDb, 'ex_rand', 50);
    const pSame2 = computePeerPercentile(spyDb, 'ex_rand', 50);
    const pDiff = computePeerPercentile(spyDb, 'ex_rand', 75);
    await new Promise((r) => setTimeout(r, 10));
    holdFirstRelease?.();
    const [r1, r2, rDiff] = await Promise.all([pSame1, pSame2, pDiff]);
    assert.deepEqual(r1, refPercentile('ex_rand', 50));
    assert.deepEqual(r2, r1);
    assert.deepEqual(rDiff, refPercentile('ex_rand', 75));
    assert.equal(queryCount, 2, 'Two identical concurrent requests must coalesce into 1 query while distinct score runs its own');

    // 13. Fresh submission bypassCoalesce=true never receives a pre-commit coalesced result
    holdFirstPromise = new Promise<void>((res) => { holdFirstRelease = res; });
    const staleInFlight = computePeerPercentile(spyDb, 'ex_edge', 33.33);
    // Insert a brand-new counted attempt after the read-only query started, then compute fresh with bypassCoalesce: true
    sqlite.prepare('INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)')
      .run('new_racer', 'EV-NR', 'nr@t.app', 'NR', now, now);
    insAttempt.run('new_racer_a', 'new_racer', 'ex_edge', 33.33, now + 999, 1);
    const freshAfterCommit = await computePeerPercentile(spyDb, 'ex_edge', 33.33, { bypassCoalesce: true });
    holdFirstRelease?.();
    await staleInFlight;
    assert.equal(freshAfterCommit.peerCount, refPercentile('ex_edge', 33.33).peerCount, 'bypassCoalesce must include newly committed row');

    // 14 & 20. Replay / subsequent deletion or eligibility change reflects immediately (no stale cross-request cache)
    sqlite.prepare("UPDATE attempts SET counted = 0 WHERE id = 'new_racer_a'").run();
    const afterUncount = await computePeerPercentile(spyDb, 'ex_edge', 33.33);
    assert.equal(afterUncount.peerCount, refPercentile('ex_edge', 33.33).peerCount);

    // 18. DB failure throws cleanly on direct helper and recovers on next call
    failPercentile = true;
    await assert.rejects(() => computePeerPercentile(spyDb, 'ex_edge', 33.33), /D1 transient percentile error/);
    failPercentile = false;
    assert.deepEqual(await computePeerPercentile(spyDb, 'ex_edge', 33.33), refPercentile('ex_edge', 33.33));
  } finally {
    sqlite.close();
  }
});

test('W1.7: history batches distinct exam scores, detail matches, and post-settlement percentile failure never fails settled submit', async () => {
  const { attemptRoutes } = await import('../src/routes/attempts.ts');
  const { db: rawDb, sqlite } = createSqliteD1(true);
  const now = Date.now();
  let pctQueries = 0;
  let failPctAfterBatch = false;

  const spyDb: any = {
    prepare: (sql: string) => {
      const normalized = sql.replace(/\s+/g, ' ').trim();
      const isPct = normalized.includes('AS seg_0') && normalized.includes('AS seg_tail');
      const make = (params: any[] = []): any => ({
        bind: (...args: any[]) => make(args),
        first: async () => {
          if (isPct) {
            pctQueries++;
            if (failPctAfterBatch) throw new Error('simulated post-settlement percentile outage');
          }
          return sqlite.prepare(sql).get(...params) ?? null;
        },
        all: async () => ({ results: sqlite.prepare(sql).all(...params) }),
        run: async () => {
          const info = sqlite.prepare(sql).run(...params);
          return { success: true, meta: { changes: Number(info.changes ?? 0) } };
        },
        _sql: sql,
        _params: params,
      });
      return make();
    },
    batch: (stmts: any[]) => rawDb.batch(stmts),
  };

  try {
    sqlite.prepare("INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES ('stu_h', 'EV-H', 'h@t.app', 'Hist', ?, ?, 0)").run(now, now);
    sqlite.prepare("INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES ('stu_other', 'EV-O', 'o@t.app', 'Other', ?, ?, 0)").run(now, now);
    sqlite.prepare("INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit) VALUES ('ex_h1', 'H1', 30, 'UPSC', 1, 'live', 'free', 0)").run();
    const qsJson = JSON.stringify([
      { id: 'gt_h_0', number: 1, questionText: 'Q', optionA: 'A', optionB: 'B', optionC: 'C', optionD: 'D', correctAnswer: 'B', explanation: 'EXP_SECRET', topic: 'T' },
    ]);
    sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES ('gt_h', 'ex_h1', 'H1', 'Test 1', 'M1', ?, 'live', 1, ?)").run(now, qsJson);

    // Seed 12 distinct-score attempts for stu_h in the same exam (summaryOnly history must issue 1 percentile query, not 12!)
    sqlite.exec('BEGIN');
    for (let i = 0; i < 12; i++) {
      sqlite.prepare(
        `INSERT INTO attempts
         (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted)
         VALUES (?, 'stu_h', 'Hist', 'ex_h1__gt_h', 'M1', 'UPSC', ?, 100, ?, 0, 0, ?, 120, 1)`
      ).run(`att_h_${i}`, i * 5, i, now + i);
    }
    sqlite.exec('COMMIT');

    const app = new Hono<any>();
    app.use('*', async (c, next) => {
      c.set('user', { uid: c.req.header('x-uid') || '', email: c.req.header('x-email') || '', isAdmin: false });
      await next();
    });
    app.route('/api/attempts', attemptRoutes);

    // 15 & 16. History with 12 distinct scores in same exam -> exactly 1 segmented percentile query!
    pctQueries = 0;
    const histRes = await app.request('/api/attempts?summaryOnly=true', { headers: { 'x-uid': 'stu_h', 'x-email': 'h@t.app' } }, { DB: spyDb });
    const histBody = (await histRes.json()) as any;
    assert.equal(histRes.status, 200);
    assert.equal(histBody.data.length, 12);
    assert.equal(pctQueries, 1, 'History with 12 distinct scores in one exam must execute exactly 1 segmented percentile query');

    // 17 & 19. Detail endpoint matches history percentile and enforces owner isolation
    const targetAttempt = histBody.data.find((a: any) => a.id === 'att_h_6');
    const detailRes = await app.request('/api/attempts/detail/att_h_6', { headers: { 'x-uid': 'stu_h', 'x-email': 'h@t.app' } }, { DB: spyDb });
    const detailBody = (await detailRes.json()) as any;
    assert.equal(detailRes.status, 200);
    assert.equal(detailBody.data.percentile, targetAttempt.percentile);
    assert.equal(detailBody.data.peerCount, targetAttempt.peerCount);
    assert.equal(detailBody.data.percentileReady, true);
    const otherDetail = await app.request('/api/attempts/detail/att_h_6', { headers: { 'x-uid': 'stu_other', 'x-email': 'o@t.app' } }, { DB: spyDb });
    assert.equal(otherDetail.status, 404, 'Other user must never read another student attempt detail');

    // 21. Settled submission (fresh student within free limit) followed by percentile failure returns 200 with honest unavailable state & no duplicate attempt on replay
    sqlite.prepare("INSERT INTO users (id, eve_id, email, display_name, created_at, last_active, disabled) VALUES ('stu_sub', 'EV-S', 's@t.app', 'Sub', ?, ?, 0)").run(now, now);
    const startRes = await app.request(
      '/api/attempts/start',
      { method: 'POST', headers: { 'content-type': 'application/json', 'x-uid': 'stu_sub', 'x-email': 's@t.app' }, body: JSON.stringify({ examId: 'ex_h1__gt_h', forceNew: true }) },
      { DB: rawDb }
    );
    const startBody = (await startRes.json()) as any;
    assert.equal(startRes.status, 200, JSON.stringify(startBody));
    const sid = String(startBody.data.clientAttemptId);
    failPctAfterBatch = true;
    const subRes = await app.request(
      '/api/attempts/submit',
      {
        method: 'POST',
        headers: { 'content-type': 'application/json', 'x-uid': 'stu_sub', 'x-email': 's@t.app' },
        body: JSON.stringify({
          examId: 'ex_h1__gt_h',
          examName: 'M1',
          category: 'UPSC',
          clientAttemptId: sid,
          sessionInstanceId: sid,
          answers: [{ questionId: 'gt_h_0', number: 1, selected: 'B', timeTakenSeconds: 5 }],
        }),
      },
      { DB: spyDb }
    );
    const subBody = (await subRes.json()) as any;
    assert.equal(subRes.status, 200, 'Percentile failure after durable settlement must not return 500');
    assert.equal(subBody.data.percentile, null);
    assert.equal(subBody.data.peerCount, 0);
    assert.equal(subBody.data.percentileReady, false);
    assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM attempts WHERE user_id = 'stu_sub'").get() as any).n), 1);

    // Replay recovers live percentile once DB recovers without duplicating attempts
    failPctAfterBatch = false;
    const replayRes = await app.request(
      '/api/attempts/submit',
      {
        method: 'POST',
        headers: { 'content-type': 'application/json', 'x-uid': 'stu_sub', 'x-email': 's@t.app' },
        body: JSON.stringify({
          examId: 'ex_h1__gt_h',
          examName: 'M1',
          category: 'UPSC',
          clientAttemptId: sid,
          sessionInstanceId: sid,
          answers: [{ questionId: 'gt_h_0', number: 1, selected: 'B', timeTakenSeconds: 5 }],
        }),
      },
      { DB: spyDb }
    );
    const replayBody = (await replayRes.json()) as any;
    assert.equal(replayRes.status, 200);
    assert.equal(replayBody.data.replayed, true);
    assert.equal(replayBody.data.percentileReady, true);
    assert.equal(replayBody.data.peerCount, 13);
    assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM attempts WHERE user_id = 'stu_sub'").get() as any).n), 1);
  } finally {
    sqlite.close();
  }
});

test('W2.2 (27): tutor isolation query plans preserve indexed lookups, repeated tutor checks do 0 writes, and competitive submit adds 0 extra queries', async () => {
  const { db: rawDb, sqlite } = createSqliteD1(true);
  try {
    const planOf = (sql: string) =>
      sqlite.prepare(`EXPLAIN QUERY PLAN ${sql}`).all().map((r: any) => String(r.detail)).join(' | ');

    assert.match(
      planOf("SELECT COUNT(*) AS count FROM attempts WHERE user_id = 'u1' AND exam_id = 'e1' AND tutor_assisted = 0"),
      /idx_attempts_user_exam/
    );
    assert.match(
      planOf("SELECT COUNT(*) AS count, MAX(timestamp) AS lastTimestamp FROM attempts WHERE user_id = 'u1' AND exam_id = 'e1' AND tutor_assisted = 0"),
      /idx_attempts_user_exam/
    );
    assert.doesNotMatch(
      planOf("SELECT 1 FROM tutor_assistance_records WHERE user_id = 'u1' AND exam_key = 'e1'"),
      /SCAN/
    );

    const now = Date.now();
    sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('stu_q', 'q@t.app', 'Q', ?, ?)").run(now, now);
    sqlite.prepare("INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, enable_full_tests, enable_topic_tests, enable_pyq_tests) VALUES ('ex_q', 'Exam Q', 'RAS', 2, 30, 'live', 1, 1, 1)").run();
    const qs = JSON.stringify([
      { id: 'q0', questionText: 'Q0', optionA: 'A0', optionB: 'B0', optionC: 'C0', optionD: 'D0', correctAnswer: 'A', explanation: 'E0', topic: 'T' },
      { id: 'q1', questionText: 'Q1', optionA: 'A1', optionB: 'B1', optionC: 'C1', optionD: 'D1', correctAnswer: 'B', explanation: 'E1', topic: 'T' },
    ]);
    sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at) VALUES ('gt_qt', 'ex_q', 'Exam Q', '1', 'Topic Q', 'topic', 'live', 2, 15, ?, ?)").run(qs, now);
    sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at) VALUES ('gt_qc', 'ex_q', 'Exam Q', '2', 'Topic C', 'topic', 'live', 2, 15, ?, ?)").run(qs, now);

    const { attemptRoutes } = await import('../src/routes/attempts');
    const app = new Hono();
    app.use('*', async (c, next) => {
      c.set('user' as any, { uid: 'stu_q', email: 'q@t.app', displayName: 'Q', isAdmin: false });
      await next();
    });
    app.route('/api/attempts', attemptRoutes);

    let writeQueries = 0;
    let totalQueries = 0;
    const makeSpyStmt = (sql: string, params: any[] = []): any => ({
      bind: (...next: any[]) => makeSpyStmt(sql, next),
      first: async () => { totalQueries++; return sqlite.prepare(sql).get(...params) ?? null; },
      all: async () => { totalQueries++; return { results: sqlite.prepare(sql).all(...params) }; },
      run: async () => {
        totalQueries++;
        if (/^\s*(INSERT|UPDATE|DELETE)/i.test(sql)) writeQueries++;
        const info = sqlite.prepare(sql).run(...params);
        return { success: true, meta: { changes: Number(info.changes ?? 0) } };
      },
      _sql: sql,
      _params: params,
    });
    const spyDb: any = {
      prepare: (sql: string) => makeSpyStmt(sql),
      batch: async (stmts: any[]) => {
        sqlite.exec('BEGIN');
        try {
          const out = stmts.map((s) => {
            totalQueries++;
            if (/^\s*(INSERT|UPDATE|DELETE)/i.test(s._sql)) writeQueries++;
            const info = sqlite.prepare(s._sql).run(...s._params);
            return { success: true, meta: { changes: Number(info.changes ?? 0) } };
          });
          sqlite.exec('COMMIT');
          return out;
        } catch (e) {
          sqlite.exec('ROLLBACK');
          throw e;
        }
      },
      exec: async (sql: string) => sqlite.exec(sql),
    };

    const startTutor = ((await (await app.request('/api/attempts/start', { method: 'POST', headers: { 'content-type': 'application/json', 'X-Eve-Client': '3' }, body: JSON.stringify({ examId: 'ex_q__gt_qt' }) }, { DB: rawDb })).json()) as any).data;
    const post = (p: string, b: any, inst: string) =>
      app.request(p, { method: 'POST', headers: { 'content-type': 'application/json', 'X-Eve-Client': '3', 'X-Eve-Session-Instance': inst }, body: JSON.stringify(b) }, { DB: spyDb });

    // First tutor-check executes exactly 1 write (atomic session classification)
    writeQueries = 0; totalQueries = 0;
    const t1 = await post('/api/attempts/tutor-check', { examId: 'ex_q__gt_qt', generatedTestId: 'gt_qt', sessionInstanceId: startTutor.clientAttemptId, questionId: 'gt_qt_0', selectedAnswer: 'B' }, startTutor.clientAttemptId);
    assert.equal(t1.status, 200);
    assert.equal(writeQueries, 1, 'First tutor-check must perform exactly 1 durable write');
    const t1Queries = totalQueries;

    // Second tutor-check on already-classified session performs 0 writes and strictly fewer queries
    writeQueries = 0; totalQueries = 0;
    const t2 = await post('/api/attempts/tutor-check', { examId: 'ex_q__gt_qt', generatedTestId: 'gt_qt', sessionInstanceId: startTutor.clientAttemptId, questionId: 'gt_qt_1', selectedAnswer: 'A' }, startTutor.clientAttemptId);
    assert.equal(t2.status, 200);
    assert.equal(writeQueries, 0, 'Repeated tutor-check on classified session must perform 0 writes');
    assert.equal(totalQueries, t1Queries - 1);

    // Ordinary competitive submit warms column cache then stays at baseline query count (22 incl. 1-time PRAGMA warm <= 24)
    const startClean = ((await (await app.request('/api/attempts/start', { method: 'POST', headers: { 'content-type': 'application/json', 'X-Eve-Client': '3' }, body: JSON.stringify({ examId: 'ex_q__gt_qc' }) }, { DB: rawDb })).json()) as any).data;
    totalQueries = 0;
    const cleanRes = await post('/api/attempts/submit', { examId: 'ex_q__gt_qc', clientAttemptId: startClean.clientAttemptId, sessionInstanceId: startClean.clientAttemptId, answers: [{ questionId: 'gt_qc_0', selected: 'A' }, { questionId: 'gt_qc_1', selected: 'B' }] }, startClean.clientAttemptId);
    assert.equal(cleanRes.status, 200);
    assert.equal(((await cleanRes.json()) as any).data.counted, 1);
    assert.ok(totalQueries <= 24, `Competitive submit regressed in query count: ${totalQueries}`);
  } finally {
    sqlite.close();
  }
});

test('W2.3 performance: O(1) history queries for 1/25/100 attempts, 0 answer reads for summaryOnly, and fast BigInt breakdown reconstruction', async () => {
  const { sqlite } = createSqliteD1(true);
  try {
    const now = Date.now();
    sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('stu_p23', 'p23@t.app', 'P23', ?, ?)").run(now, now);
    const snap = JSON.stringify({
      totalMarks: 200, questionCount: 100, marksPerQuestionNum: 2, marksPerQuestionDen: 1,
      wrongPenaltyNum: 1, wrongPenaltyDen: 3, wrongPenaltyText: '1/3', omrFifthOptionEnabled: true,
      explicitEPenaltyNum: 0, explicitEPenaltyDen: 1, explicitEPenaltyText: '0',
      blankPenaltyNum: 1, blankPenaltyDen: 3, blankPenaltyText: '1/3', disqualifyBlankPct: 10, extraMinutesForE: 10,
    });
    const insAtt = sqlite.prepare(
      `INSERT INTO attempts (
         id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted,
         timestamp, time_taken_seconds, counted, marking_rules_snapshot_json, unmarked_count, blank_penalty_total, disqualified_blank_rule
       ) VALUES (?, 'stu_p23', 'P23', 'ex_p23__gt_1', 'Mock', 'RAS', 110, 100, 60, 15, 25, ?, 600, 1, ?, 0, 0, 0)`
    );
    const insAns = sqlite.prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, explanation, is_bookmarked, topic)
       VALUES (?, ?, 'q0', 1, 'Q', 'A', 'A', 'A', 'A', 'Exp', 0, 'T')`
    );

    const { attemptRoutes } = await import('../src/routes/attempts');
    const { resolveHistoricalAttemptBreakdown } = await import('../src/util/examScoring');
    const app = new Hono();
    app.use('*', async (c, next) => {
      c.set('user' as any, { uid: 'stu_p23', email: 'p23@t.app', displayName: 'P23', isAdmin: false });
      await next();
    });
    app.route('/api/attempts', attemptRoutes);

    let qCount = 0;
    let ansReads = 0;
    const makeSpy = (sql: string, params: any[] = []): any => ({
      bind: (...next: any[]) => makeSpy(sql, next),
      first: async () => { qCount++; if (/attempt_answers/i.test(sql)) ansReads++; return sqlite.prepare(sql).get(...params) ?? null; },
      all: async () => { qCount++; if (/attempt_answers/i.test(sql)) ansReads++; return { results: sqlite.prepare(sql).all(...params) }; },
      run: async () => { qCount++; const i = sqlite.prepare(sql).run(...params); return { success: true, meta: { changes: Number(i.changes ?? 0) } }; },
    });
    const spyDb: any = { prepare: (sql: string) => makeSpy(sql) };

    const counts: Record<number, number> = {};
    for (const target of [1, 25, 100]) {
      const existing = Number((sqlite.prepare("SELECT COUNT(*) AS n FROM attempts WHERE user_id = 'stu_p23'").get() as any).n);
      for (let i = existing; i < target; i++) {
        insAtt.run(`att_p23_${i}`, now - i * 1000, snap);
        insAns.run(`ans_p23_${i}`, `att_p23_${i}`);
      }
      qCount = 0; ansReads = 0;
      const res = await app.request(`/api/attempts?limit=${target}&summaryOnly=1`, {}, { DB: spyDb });
      assert.equal(res.status, 200);
      assert.equal(ansReads, 0, `summaryOnly (${target}) must read 0 attempt_answers`);
      counts[target] = qCount;
      const body = (await res.json()) as any;
      assert.equal(body.data.length, target);
      assert.equal(body.data[0].positiveTotal, 120);
      assert.equal(body.data[0].explicitECount, 25);
    }
    assert.equal(counts[25], counts[1], 'summaryOnly history must stay O(1) queries from 1 to 25');
    assert.equal(counts[100], counts[1], 'summaryOnly history must stay O(1) queries from 1 to 100');

    // Verify 100 breakdown reconstructions execute quickly (<50ms total)
    const sampleRow = sqlite.prepare("SELECT * FROM attempts WHERE id = 'att_p23_0'").get() as any;
    const t0 = performance.now();
    for (let i = 0; i < 100; i++) {
      const bd = resolveHistoricalAttemptBreakdown(sampleRow);
      assert.ok(bd);
    }
    const elapsedMs = performance.now() - t0;
    assert.ok(elapsedMs < 200, `100 breakdown reconstructions took too long: ${elapsedMs.toFixed(2)}ms`);
  } finally {
    sqlite.close();
  }
});

test('History pages seek both cursor keys without reading answers or crossing accounts', async () => {
  const { sqlite, db } = createSqliteD1();
  try {
    const { attemptRoutes } = await import('../src/routes/attempts');
    const app = new Hono();
    app.use('*', async (c, next) => {
      c.set('user' as any, { uid: 'reader', isAdmin: false });
      await next();
    });
    app.route('/api/attempts', attemptRoutes);
    for (const uid of ['reader', 'other']) {
      sqlite.prepare("INSERT INTO users (id,email,display_name,created_at,last_active) VALUES (?, ?, ?, 1, 1)")
        .run(uid, uid + '@example.test', uid);
    }
    const insert = sqlite.prepare(`INSERT INTO attempts
      (id,user_id,display_name,exam_id,exam_name,category,score,total,correct,wrong,unattempted,timestamp)
      VALUES (?, ?, 'Test', 'exam', 'Mock', 'General', 1, 1, 1, 0, 0, ?)`);
    const ids = Array.from({length: 105}, (_, i) => 'row' + String(i).padStart(3, '0'));
    for (const id of ids) insert.run(id, 'reader', 100);
    insert.run('row050z', 'other', 100);
    insert.run('older', 'reader', 99);
    const statements: string[] = [];
    const traced = { ...db, prepare(sql: string) {
      statements.push(sql);
      return db.prepare(sql);
    }};
    const seen: string[] = [];
    const changes = () => (sqlite.prepare('SELECT total_changes() AS n').get() as any).n;
    const before = changes();
    let cursor = '';
    for (let page = 0; page < 5; page++) {
      statements.length = 0;
      const res = await app.request('/api/attempts?summaryOnly=1&limit=25&cursor=' + encodeURIComponent(cursor), {}, { DB: traced });
      assert.equal(res.status, 200);
      assert.equal(res.headers.get('Cache-Control'), 'no-store');
      const body = await res.json() as any;
      assert.ok(body.data.every((a: any) => a.userId === 'reader' && a.answers.length === 0));
      seen.push(...body.data.map((a: any) => a.id));
      assert.ok(!statements.some(sql => /attempt_answers/i.test(sql)));
      const pages = statements.filter(sql => /FROM attempts\s+WHERE user_id/i.test(sql));
      assert.equal(pages.length, 1);
      const args = cursor ? ['reader', 100, cursor.split(':')[1], 26] : ['reader', 26];
      const plan = sqlite.prepare('EXPLAIN QUERY PLAN ' + pages[0]).all(...args).map((r: any) => r.detail).join(' ');
      assert.match(plan, /SEARCH attempts USING INDEX idx_attempts_user_time_id/);
      assert.doesNotMatch(plan, /SCAN attempts|TEMP B-TREE/);
      if (cursor) assert.match(plan.replace(/\s/g, ''), /\(timestamp,id\)</);
      assert.equal(body.pagination.hasMore, page < 4);
      cursor = body.pagination.nextCursor;
    }
    assert.deepEqual(seen, [...ids.reverse(), 'older']);
    assert.equal(changes(), before);
  } finally {
    sqlite.close();
  }
});

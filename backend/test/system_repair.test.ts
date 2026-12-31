import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from 'node:test';
import assert from 'node:assert/strict';
import { maybeHandleGeminiGateFetch } from './support/recordedDocGate.mjs';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync, readdirSync } from 'node:fs';
import { Hono } from 'hono';
import { parseAndValidateQuestions } from '../src/util/questionValidation';
import { generatedTestRoutes } from '../src/routes/generatedTests';
import { bannerRoutes } from '../src/routes/banners';
import { examRoutes, validSyllabusPdf, safeSyllabusFilename } from '../src/routes/exams';
import { attemptRoutes } from '../src/routes/attempts';
import { adminRoutes } from '../src/routes/admin';
import { questionRoutes } from '../src/routes/questions';
import { monitoringRoutes } from '../src/routes/monitoring';
import { authRoutes } from '../src/routes/auth';
import { operationMonitor } from '../src/middleware/operationMonitor';
import worker from '../src/index';

const TEST_OWNER_EMAIL = 'owner@eve.test';

// Execute production route SQL on SQLite, including D1's transactional batch semantics.
class LocalD1 {
  sqlite = new DatabaseSync(':memory:');
  failPattern = '';
  queries = 0;
  batchTail: Promise<void> = Promise.resolve();
  beforeRun: ((sql: string) => void) | null = null;
  beforeBatch: (() => void) | null = null;
  constructor() {
    this.sqlite.exec('PRAGMA foreign_keys = ON');
    for (const name of readdirSync(new URL('../migrations/', import.meta.url)).filter((x) => x.endsWith('.sql')).sort()) this.sqlite.exec(readFileSync(new URL(`../migrations/${name}`, import.meta.url), 'utf8'));
    this.sqlite.exec("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('u', 'student@example.com', 'Student', 1, 1)");
    this.sqlite.exec("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('exam', 'Exam', 'General', 10, 3)");
  }
  prepare(sql: string) {
    this.queries++;
    const db = this;
    return { params: [] as any[], bind(...args: any[]) { this.params = args; return this; },
      async first() { await db.batchTail; return db.sqlite.prepare(sql).get(...this.params) ?? null; },
      async all() { await db.batchTail; return { results: db.sqlite.prepare(sql).all(...this.params), success: true }; },
      async run() { await db.batchTail; db.beforeRun?.(sql); return this.execute(); },
      execute() { if (db.failPattern && sql.includes(db.failPattern)) throw new Error('Injected database failure'); const result = db.sqlite.prepare(sql).run(...this.params); return { success: true, meta: { changes: Number(result.changes) } }; },
    };
  }
  async batch(statements: any[]) {
    const previous = this.batchTail; let unlock!: () => void;
    this.batchTail = new Promise<void>((resolve) => { unlock = resolve; });
    await previous;
    this.beforeBatch?.();
    this.sqlite.exec('BEGIN');
    try { const result = []; for (const statement of statements) result.push(statement.execute()); this.sqlite.exec('COMMIT'); return result; }
    catch (e) { this.sqlite.exec('ROLLBACK'); throw e; }
    finally { unlock(); }
  }
  count(table: string) { return Number(this.sqlite.prepare(`SELECT COUNT(*) AS n FROM ${table}`).get()!.n); }
}
const q = (i = 0) => ({ questionText: `Question ${i}`, optionA: 'one', optionB: 'two', optionC: 'three', optionD: 'four', correctAnswer: 'B', explanation: 'Two is correct.' });
const envFor = (DB: LocalD1) => ({ DB, FIREBASE_PROJECT_ID: 'test-project', OWNER_EMAILS: TEST_OWNER_EMAIL }) as any;
function harness(db: LocalD1, admin = false, overrides: Record<string, unknown> = {}) {
  const app = new Hono();
  app.use('*', operationMonitor);
  app.use('*', async (c, next) => {
    if (admin) {
      db.sqlite.prepare('INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)').run(TEST_OWNER_EMAIL, 1000);
    }
    c.set('user', { uid: 'u', email: admin ? TEST_OWNER_EMAIL : 'student@example.com', displayName: 'Student', isAdmin: admin });
    await next();
  });
  app.route('/api/banners', bannerRoutes as any); app.route('/api/exams', examRoutes as any); app.route('/api/questions', questionRoutes as any); app.route('/api/attempts', attemptRoutes as any); app.route('/api/generated-tests', generatedTestRoutes as any); app.route('/api/admin/system', monitoringRoutes as any); app.route('/api/admin', adminRoutes as any);
  app.onError((_e, c) => c.json({ success: false, error: 'Database operation failed' }, 500));
  return (path: string, body?: any, method?: string) => app.request(path, { method: method || (body ? 'POST' : 'GET'), headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2' }, body: body ? JSON.stringify(body) : undefined }, { ...envFor(db), ...overrides });
}
function seed(db: LocalD1, n = 3, status = 'published') {
  db.sqlite.prepare('INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)').run('test', 'exam', 'Exam', 'Test 1', 'Exam Test 1', Date.now(), status, n, JSON.stringify(Array.from({ length: n }, (_, i) => q(i))));
}
const picks = (n = 3) => ({ examId: 'exam__test', clientAttemptId: 'attempt-one', answers: Array.from({ length: n }, (_, i) => ({ questionId: `test_${i}`, selected: i === 0 ? 'B' : i === 1 ? 'A' : '', number: i + 1, timeTakenSeconds: 1 })) });
for (const [label, value] of [['malformed', 'broken'], ['empty', '[]'], ['invalid answer', JSON.stringify([{ ...q(), correctAnswer: '9' }])], ['duplicates', JSON.stringify([q(), q()])], ['missing fields', '[{"questionText":"Missing"}]'], ['duplicate options', JSON.stringify([{ ...q(), optionB: 'one' }])]]) test(`real parser rejects ${label}`, () => assert.throws(() => parseAndValidateQuestions(value)));
test('real parser accepts fences and recognized answer aliases', () => assert.equal(parseAndValidateQuestions('```json\n' + JSON.stringify([{ ...q(), correctAnswer: '2' }]) + '\n```')[0].correctAnswer, 'B'));
test('removed generate-now and job retry routes return 404 while read operations enforce RBAC', async () => {
  const db = new LocalD1();
  const adminReq = harness(db, true);
  assert.equal((await adminReq('/api/generated-tests/generate-now', { examId: 'exam', questionCount: 1 })).status, 404);
  assert.equal((await adminReq('/api/generated-tests/generate', { examId: 'exam', questionCount: 1 })).status, 404);

  const email = 'readonly-monitor@example.test';
  db.sqlite.prepare('INSERT INTO admins (email, created_at) VALUES (?, ?)').run(email, 1);
  db.sqlite.prepare('INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)')
    .run(email, JSON.stringify(['view_analytics_logs']), 1);
  const app = new Hono();
  app.use('*', async (c, next) => {
    c.set('user', { uid: 'viewer', email, isAdmin: true });
    await next();
  });
  app.route('/api/admin/system', monitoringRoutes as any);
  const env = envFor(db);
  assert.equal((await app.request('/api/admin/system/operations', {}, env)).status, 200);
  assert.equal((await app.request('/api/admin/system/jobs/missing/retry', { method: 'POST' }, env)).status, 404);
});

test('students cannot use admin monitors; unauthenticated submit rejected', async () => {
  const db = new LocalD1(); const request = harness(db);
  for (const name of ['overview', 'health', 'operations']) assert.equal((await request(`/api/admin/system/${name}`)).status, 403);
  assert.equal((await worker.fetch(new Request('https://example.test/api/attempts/submit', { method: 'POST' }), envFor(db), {} as any)).status, 401);
});
test('manual and timer expiry use server scores that match history', async () => {
  for (const expired of [false, true]) {
    const db = new LocalD1(); seed(db); db.sqlite.exec("UPDATE exams SET negative_marking_value = 0.25 WHERE id = 'exam'"); const request = harness(db);
    const startRes = await request('/api/attempts/start', { examId: 'exam__test' }); assert.equal(startRes.status, 200);
    const sessId = (await startRes.json()).data.clientAttemptId;
    if (expired) db.sqlite.exec('UPDATE attempt_sessions SET last_resumed_at = last_resumed_at - 601000');
    const response = await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId, score: 99999 }); assert.equal(response.status, 200);
    const result = (await response.json()).data;
    assert.equal(result.score, 0.75); assert.equal(result.correct, 1); assert.equal(result.wrong, 1); assert.equal(result.unattempted, 1); assert.equal(result.counted, 1);
    const history = (await (await request('/api/attempts')).json()).data;
    assert.equal(history[0].id, result.attemptId); assert.equal(history[0].score, result.score); assert.equal(history[0].answers.length, result.total);
  }
});
test('racing retries and lost responses award exactly one result', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  const payload = { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId };
  const results = await Promise.all([request('/api/attempts/submit', payload), request('/api/attempts/submit', payload)]); const data = await Promise.all(results.map((r) => r.json()));
  assert.ok(data.every((r) => r.success)); assert.equal(data[0].data.attemptId, data[1].data.attemptId);
  assert.equal((await request('/api/attempts/submit', payload)).status, 200);
  assert.equal(db.count('attempts'), 1); assert.equal(db.count('attempt_answers'), 3); assert.equal(db.sqlite.prepare('SELECT tests_taken FROM overall_leaderboard').get()!.tests_taken, 1);
});
test('database failure on a 60-question test rolls back all results and permits retry', async () => {
  const db = new LocalD1(); seed(db, 60); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  db.failPattern = 'INSERT INTO overall_leaderboard';
  assert.equal((await request('/api/attempts/submit', { ...picks(60), clientAttemptId: sessId, sessionInstanceId: sessId })).status, 500);
  for (const table of ['attempts', 'attempt_answers', 'leaderboard']) assert.equal(db.count(table), 0);
  assert.equal(db.count('attempt_sessions'), 1); db.failPattern = '';
  assert.equal((await request('/api/attempts/submit', { ...picks(60), clientAttemptId: sessId, sessionInstanceId: sessId })).status, 200); assert.equal(db.count('attempt_answers'), 60);
});
test('invalid/duplicate/foreign answers and attempt IDs from another exam rejected', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  for (const answers of [[{ questionId: 'other', selected: 'A' }], [{ questionId: 'test_0', selected: 'X' }], [{ questionId: 'test_0', selected: 'A' }, { questionId: 'test_0', selected: 'B' }]]) assert.equal((await request('/api/attempts/submit', { ...picks(), answers })).status, 400);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId }); assert.equal((await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, examId: 'exam' })).status, 409);
});
test('student details hide answer keys; invalid stored questions cannot publish', async () => {
  const db = new LocalD1(); seed(db); const student = harness(db); const admin = harness(db, true);
  const data = (await (await student('/api/generated-tests/test')).json()).data; assert.equal(data.questions[0].correctAnswer, ''); assert.equal(data.questions[0].explanation, '');
  db.sqlite.prepare("UPDATE generated_tests SET questions_json = ?, status = 'paused' WHERE id = 'test'").run(JSON.stringify([{ ...q(), correctAnswer: '9' }]));
  assert.equal((await admin('/api/generated-tests/test/status', { status: 'published' }, 'PUT')).status, 400);
  assert.equal((await student('/api/attempts/start', { examId: 'test' })).status, 403);
});
test('dashboard returns real aggregates, submission activity, safe failures and bounded pages', async () => {
  const db = new LocalD1(); seed(db); const student = harness(db); const admin = harness(db, true);
  const sessId = (await (await student('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  await student('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId }); await student('/api/attempts/submit', { ...picks(), clientAttemptId: 'bad', answers: [{ questionId: 'wrong', selected: 'A', token: 'private-token' }] });
  const overview = (await (await admin('/api/admin/system/overview')).json()).data;
  assert.equal(overview.totals.attempts, 1); assert.equal(overview.totals.questions, 3); assert.equal(overview.activity.length, 1);
  const result = await (await admin('/api/admin/system/operations')).json(); assert.equal(result.data.submissions.length, 1); assert.equal(result.data.failures[0].category, 'VALIDATION');
  assert.ok(!JSON.stringify(result).includes('private-token')); assert.ok(!JSON.stringify(result).includes('selected'));
  assert.equal((await admin('/api/admin/system/operations?offset=-1')).status, 400);
});
test('health distinguishes schema failure, unavailable Firebase and unconfigured MCP', async () => {
  const db = new LocalD1(); const admin = harness(db, true); db.sqlite.exec('DROP TABLE generation_jobs'); const original = globalThis.fetch; globalThis.fetch = async () => { throw new Error('offline'); };
  try { const data = (await (await admin('/api/admin/system/health?refresh=1')).json()).data; assert.equal(data.database.status, 'degraded'); assert.equal(data.firebase_auth.status, 'unavailable'); assert.equal(data.mcp.status, 'unconfigured'); assert.equal(data.r2, undefined); assert.equal(data.ai, undefined); } finally { globalThis.fetch = original; }
});

test('queued submission cannot be reassigned by an account switch', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  assert.equal((await request('/api/attempts/submit', { ...picks(), expectedUid: 'other-student' })).status, 403);
  assert.equal(db.count('attempts'), 0);
});

test('real Firebase signature verification rejects expired/forged JWTs and unverified admin email', async () => {
  const { verifyFirebaseIdToken } = await import('../src/auth');
  const pair = await crypto.subtle.generateKey({ name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' }, true, ['sign', 'verify']);
  const jwk = { ...await crypto.subtle.exportKey('jwk', pair.publicKey), kid: 'test-key', alg: 'RS256', use: 'sig' };
  const original = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ keys: [jwk] }), { headers: { 'Cache-Control': 'max-age=300' } });
  const token = async (changes: object = {}) => {
    const now = Math.floor(Date.now() / 1000);
    const header = Buffer.from(JSON.stringify({ alg: 'RS256', kid: 'test-key' })).toString('base64url');
    const payload = Buffer.from(JSON.stringify({ iss: 'https://securetoken.google.com/test-project', aud: 'test-project', sub: 'u', iat: now, auth_time: now, exp: now + 3600, email: 'anyqueairdrop@gmail.com', email_verified: true, ...changes })).toString('base64url');
    const signature = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', pair.privateKey, new TextEncoder().encode(`${header}.${payload}`));
    return `${header}.${payload}.${Buffer.from(signature).toString('base64url')}`;
  };
  try {
    assert.equal((await verifyFirebaseIdToken(await token(), 'test-project')).isAdmin, false);
    assert.equal((await verifyFirebaseIdToken(await token({ email_verified: false }), 'test-project')).isAdmin, false);
    await assert.rejects(verifyFirebaseIdToken(await token({ exp: 1 }), 'test-project'), /expired/i);
    await assert.rejects(verifyFirebaseIdToken(await token({ exp: 'not-a-time' }), 'test-project'), /expired/i);
    await assert.rejects(verifyFirebaseIdToken(await token({ aud: 'another-project' }), 'test-project'), /audience/i);
    await assert.rejects(verifyFirebaseIdToken((await token()).slice(0, -10) + 'tampered', 'test-project'), /signature/i);
    const db = new LocalD1(); try { db.sqlite.exec('ALTER TABLE users ADD COLUMN disabled INTEGER DEFAULT 0'); } catch {} db.sqlite.exec("UPDATE users SET disabled = 1 WHERE id = 'u'");
    const response = await worker.fetch(new Request('https://example.test/api/auth/me', { headers: { Authorization: `Bearer ${await token()}` } }), envFor(db), {} as any);
    assert.equal(response.status, 403);
    db.sqlite.exec("UPDATE users SET disabled = 0 WHERE id = 'u'");
    const me = () => worker.fetch(new Request('https://example.test/api/auth/me', { headers: { Authorization: `Bearer ${savedToken}` } }), envFor(db), {} as any);
    const savedToken = await token();
    assert.equal((await (await me()).json() as any).data.isAdmin, true);
    db.sqlite.prepare('DELETE FROM admins WHERE email = ?').run('anyqueairdrop@gmail.com');
    assert.equal((await (await me()).json() as any).data.isAdmin, false);
    db.sqlite.exec('DROP TABLE admins');
    assert.equal((await me()).status, 503);
  } finally { globalThis.fetch = original; }
});

test('200-question submission stays below free-tier D1 query limit and updates analytics', async () => {
  const db = new LocalD1(); seed(db, 200); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId; db.queries = 0;
  assert.equal((await request('/api/attempts/submit', { ...picks(200), clientAttemptId: sessId, sessionInstanceId: sessId })).status, 200);
  assert.ok(db.queries < 30, `Submission issued ${db.queries} prepared queries`);
  assert.equal(db.count('attempt_answers'), 200); assert.equal(db.count('admin_analytics_questions'), 200);
  const analytics = (await (await harness(db, true)('/api/admin/analytics/exams')).json()).data;
  assert.equal(analytics[0].attemptCount, 1); assert.equal(analytics[0].uniqueUsers, 1);
});
test('history remains readable past 100 attempts without exceeding D1 bind limits', async () => {
  const db = new LocalD1();
  const insert = db.sqlite.prepare('INSERT INTO attempts (id, user_id, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, client_attempt_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)');
  for (let i = 0; i < 110; i++) insert.run(`a${i}`, 'u', 'exam', 'Exam', 'General', 0, 0, 0, 0, 0, i, `client${i}`);
  const response = await harness(db)('/api/attempts');
  assert.equal(response.status, 200); assert.equal((await response.json()).data.length, 110);
});

test('server session snapshot preserves grading and total through question edits and unpublishing', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  db.sqlite.prepare("UPDATE generated_tests SET questions_json = ?, question_count = 1, status = 'paused' WHERE id = 'test'").run(JSON.stringify([{ ...q(), correctAnswer: 'A' }]));
  const response = await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId });
  assert.equal(response.status, 200); const data = (await response.json()).data;
  assert.equal(data.total, 3); assert.equal(data.correct, 1); assert.equal(data.answers[0].correct, 'B');
});

test('negative marking remains the policy from the start of the attempt', async () => {
  const db = new LocalD1(); seed(db); db.sqlite.exec("UPDATE exams SET negative_marking_value = 0.25 WHERE id = 'exam'"); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  db.sqlite.exec("UPDATE exams SET negative_marking_value = 1 WHERE id = 'exam'");
  const result = (await (await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId })).json()).data;
  assert.equal(result.score, 0.75);
});

test('two devices reuse the server session identity and cannot award two attempts', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const first = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  const resumed = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  assert.ok(first.clientAttemptId); assert.equal(first.clientAttemptId, resumed.clientAttemptId);
  // Omitting sessionInstanceId with a mismatched clientAttemptId must fail closed.
  const omitted = await request('/api/attempts/submit', { ...picks(), clientAttemptId: 'device-unscoped' });
  assert.equal(omitted.status, 409);
  assert.equal((await omitted.json()).code, 'SESSION_INSTANCE_REQUIRED');
  // Both devices presenting the authoritative sessionInstanceId converge on the single attempt.
  const responses = await Promise.all(['device-one', 'device-two'].map((clientAttemptId) =>
    request('/api/attempts/submit', { ...picks(), clientAttemptId, sessionInstanceId: first.clientAttemptId })
  ));
  const results = await Promise.all(responses.map((r) => r.json()));
  assert.ok(results.every((r) => r.success)); assert.equal(results[0].data.attemptId, results[1].data.attemptId);
  assert.equal(db.count('attempts'), 1); assert.equal(db.sqlite.prepare('SELECT tests_taken FROM overall_leaderboard').get()!.tests_taken, 1);
  assert.equal((await request('/api/attempts/submit', { ...picks(), clientAttemptId: first.clientAttemptId, sessionInstanceId: first.clientAttemptId })).status, 200);
});

test('standard submission needs a started session while bookmark practice requires prior authorized revision', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  assert.equal((await request('/api/attempts/submit', picks())).status, 409);
  // Un-authorized practice flag on a full mock must NOT disclose answers or score.
  const denied = await request('/api/attempts/submit', { ...picks(), practice: true });
  assert.equal(denied.status, 403);
  assert.equal((await denied.json()).code, 'PRACTICE_UNAUTHORIZED');
  assert.equal(db.count('attempts'), 0);

  // Seed legitimate prior submission + student bookmark for the exact question IDs.
  const started = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  const submitted = await request('/api/attempts/submit', { ...picks(), clientAttemptId: started.clientAttemptId, sessionInstanceId: started.clientAttemptId });
  assert.equal(submitted.status, 200);
  const now = Date.now();
  db.sqlite.prepare(
    `INSERT OR IGNORE INTO users (id, email, display_name, created_at, last_active) VALUES ('u', 'student@example.com', 'Student', ?, ?)`
  ).run(now, now);
  picks().answers.forEach((ans, idx) => {
    db.sqlite.prepare(
      `INSERT OR REPLACE INTO bookmarks (id, user_id, question_id, exam_id, exam_name, question_number, question_text, option_a, option_b, option_c, option_d, correct_answer, bookmarked_at)
       VALUES (?, ?, ?, ?, 'Exam', ?, 'Q', 'A', 'B', 'C', 'D', 'B', ?)`
    ).run(`bm_${ans.questionId}`, 'u', ans.questionId, 'exam__test', idx + 1, now);
  });
  const response = await request('/api/attempts/submit', { ...picks(), practice: true });
  assert.equal(response.status, 200);
  assert.equal((await response.json()).data.counted, 0);
});

test('active snapshot resumes even when current test JSON is malformed', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const sessId = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data.clientAttemptId;
  db.sqlite.exec("UPDATE generated_tests SET questions_json = 'broken', status = 'unpublished'");
  const response = await request('/api/attempts/start', { examId: 'exam__test' });
  assert.equal(response.status, 200); const data = (await response.json()).data;
  assert.equal(data.questions.length, 3); assert.equal(data.questions[0].questionText, 'Question 0'); assert.equal(data.questions[0].correctAnswer, '');
  assert.equal((await request('/api/attempts/submit', { ...picks(), clientAttemptId: sessId, sessionInstanceId: sessId })).status, 200);
});
test('parser rejects structured objects used as question text', () => assert.throws(() => parseAndValidateQuestions(JSON.stringify([{ ...q(), questionText: { invalid: true } }]))));


test('live test cascade deletion cleans up active student sessions and media while raw answer aliases stay private', async () => {
  const original = globalThis.fetch;
  const deletedMessages: string[] = [];
  globalThis.fetch = async (_input, init) => {
    if (init?.body) deletedMessages.push(String(init.body));
    return Response.json({ ok: true, result: true });
  };
  try {
    const db = new LocalD1(); seed(db, 3, 'live');
    db.sqlite.prepare("UPDATE generated_tests SET avatar_url = '/api/generated-tests/test/avatar?k=tg%3A555%3ABQAC_t' WHERE id = 'test'").run();
    const student = harness(db);
    const admin = harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890' });
    db.sqlite.prepare('UPDATE generated_tests SET questions_json = ?').run(JSON.stringify(Array.from({ length: 3 }, (_, i) => ({ ...q(i), answer: 'B' }))));
    const detail = (await (await student('/api/generated-tests/test')).json()).data;
    assert.equal(detail.questions[0].answer, '');
    await student('/api/attempts/start', { examId: 'exam__test' });
    assert.equal((await student('/api/generated-tests/test', undefined, 'DELETE')).status, 403);
    assert.equal((await admin('/api/generated-tests/test', undefined, 'DELETE')).status, 200);
    assert.equal(db.count('generated_tests'), 0);
    assert.equal(db.count('attempt_sessions'), 0);
    assert.ok(deletedMessages.some((b) => b.includes('555')));
  } finally {
    globalThis.fetch = original;
  }
});
test('question management persists validated canonical answer aliases and rejects invalid payloads', async () => {
  const db = new LocalD1(); const admin = harness(db, true);
  assert.equal((await admin('/api/questions', { ...q(), examId: 'exam', correctAnswer: '2' })).status, 201);
  assert.equal(db.sqlite.prepare('SELECT correct_answer FROM questions').get()!.correct_answer, 'B');
  assert.equal((await admin('/api/questions/batch', { questions: [{ ...q(1), examId: 'exam', correctAnswer: 'invalid' }] })).status, 400);
  assert.equal((await harness(db)('/api/questions', { ...q(), examId: 'exam' })).status, 403);
});


test('practice flag cannot expose a draft or future generated test answer key', async () => {
  const db = new LocalD1(); seed(db, 3, 'draft'); const request = harness(db);
  assert.equal((await request('/api/attempts/submit', { ...picks(), practice: true })).status, 403);
  db.sqlite.exec("UPDATE generated_tests SET status = 'published', available_from = 9999999999999");
  assert.equal((await request('/api/attempts/submit', { ...picks(), practice: true })).status, 403);
  assert.equal(db.count('attempts'), 0);
});


test('large question import is atomic and uses a bounded D1 query count', async () => {
  const db = new LocalD1(); const admin = harness(db, true);
  const questions = Array.from({ length: 200 }, (_, i) => ({ ...q(i), examId: 'exam', id: `import-${i}` }));
  assert.equal((await admin('/api/questions/batch', { questions })).status, 201);
  assert.equal(db.count('questions'), 200); assert.ok(db.queries < 5);
  // An existing primary key in the last row must roll back all new rows.
  const broken = questions.map((q, i) => ({ ...q, id: i === 199 ? 'import-199' : `new-${i}` }));
  assert.equal((await admin('/api/questions/batch', { questions: broken })).status, 500);
  assert.equal(db.count('questions'), 200);
});


test('reopening a saved session after a lost successful response does not start another attempt', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const started = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  const submitted = (await (await request('/api/attempts/submit', { ...picks(), clientAttemptId: started.clientAttemptId })).json()).data;
  const restored = (await (await request('/api/attempts/start', { examId: 'exam__test', resumeAttemptId: started.clientAttemptId })).json()).data;
  assert.equal(restored.alreadySubmitted, true); assert.equal(restored.completedAttemptId, submitted.attemptId);
  assert.equal(db.count('attempt_sessions'), 0); assert.equal(db.count('attempts'), 1);
  const next = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  assert.notEqual(next.clientAttemptId, started.clientAttemptId);
});


test('racing submissions cannot observe uncommitted success when the database fails', async () => {
  const db = new LocalD1(); seed(db); const request = harness(db);
  const started = (await (await request('/api/attempts/start', { examId: 'exam__test' })).json()).data;
  db.failPattern = 'INSERT INTO overall_leaderboard';
  const failed = await Promise.all(['one', 'two'].map((clientAttemptId) =>
    request('/api/attempts/submit', { ...picks(), clientAttemptId, sessionInstanceId: started.clientAttemptId })
  ));
  assert.ok(failed.every((response) => response.status === 500));
  assert.equal(db.count('attempts'), 0); assert.equal(db.count('attempt_answers'), 0); assert.equal(db.count('attempt_sessions'), 1);
  db.failPattern = '';
  assert.equal((await request('/api/attempts/submit', { ...picks(), clientAttemptId: 'one', sessionInstanceId: started.clientAttemptId })).status, 200);
  assert.equal(db.count('attempts'), 1);
});

test('live mock test deletion cascade-removes sessions, attempts, and analytics atomically', async () => {
 const db = new LocalD1(); seed(db, 3, 'live'); const admin = harness(db, true);
 await harness(db)('/api/attempts/start', { examId: 'exam__test' });
 const preview = await admin('/api/generated-tests/test/deletion-info');
 assert.equal(preview.status, 200); const info = (await preview.json() as any).data;
 assert.equal(info.canDelete, true); assert.equal(info.sessions, 1); assert.equal(info.isLive, true);
 const deleted = await admin('/api/generated-tests/test', undefined, 'DELETE');
 assert.equal(deleted.status, 200);
 assert.equal(db.count('generated_tests'), 0);
 assert.equal(db.count('attempt_sessions'), 0);
});
test('eligible exam deletion is atomic on database failure', async () => {
 const db = new LocalD1(); seed(db); const admin = harness(db, true);
 db.failPattern = 'DELETE FROM exams';
 assert.equal((await admin('/api/exams/exam', undefined, 'DELETE')).status, 500);
 assert.equal(db.count('exams'), 1); assert.equal(db.count('generated_tests'), 1);
 db.failPattern = '';
 assert.equal((await admin('/api/exams/exam', undefined, 'DELETE')).status, 200);
 assert.equal(db.count('exams'), 0); assert.equal(db.count('generated_tests'), 0);
});
test('reattempt preserves history and statistics with a fresh session identity', async () => {
 const db = new LocalD1(); seed(db); const student = harness(db);
 const first = (await (await student('/api/attempts/start', { examId: 'exam__test' })).json() as any).data.clientAttemptId;
 await student('/api/attempts/submit', { ...picks(), clientAttemptId: first });
 db.sqlite.exec("INSERT OR IGNORE INTO attempt_locks (id, user_id, exam_id, timestamp, source) SELECT 'u_exam__test', 'u', 'exam__test', timestamp, 'mock' FROM attempts LIMIT 1");
 const answers = db.count('attempt_answers'); const stats = db.sqlite.prepare('SELECT * FROM overall_leaderboard').all();
 assert.equal((await student('/api/attempts/reset', { examId: 'exam__test' })).status, 200);
 assert.equal(db.count('attempts'), 1); assert.equal(db.count('attempt_answers'), answers);
 assert.deepEqual(db.sqlite.prepare('SELECT * FROM overall_leaderboard').all(), stats);
 const next = (await (await student('/api/attempts/start', { examId: 'exam__test' })).json() as any).data;
 assert.notEqual(next.clientAttemptId, first); assert.equal(db.count('attempts'), 1);
});

test('deletion preview, unpublishing, and deletes strictly reject student access with 403', async () => {
 const db = new LocalD1(); seed(db, 3, 'live'); const student = harness(db);
 for (const path of ['/api/exams/exam/deletion-info', '/api/generated-tests/test/deletion-info']) assert.equal((await student(path)).status, 403);
 assert.equal((await student('/api/exams/exam/unpublish-tests', {})).status, 403);
 assert.equal((await student('/api/exams/exam', undefined, 'DELETE')).status, 403);
 assert.equal((await student('/api/generated-tests/test', undefined, 'DELETE')).status, 403);
});
test('attempted exam tree hard-blocks permanent deletion while unpublish, soft-delete, and restore preserve student history', async () => {
 const db = new LocalD1(); seed(db, 3, 'live'); const admin = harness(db, true);
 db.sqlite.exec("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, parent_exam_id, publish_mode) VALUES ('child','Child','General',10,3,'exam','live')");
 db.sqlite.exec("INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer) VALUES ('q_child','child','Child Q','A','B','C','D','A')");
 const student = harness(db);
 const started = (await (await student('/api/attempts/start', { examId: 'exam__test' })).json() as any).data;
 assert.equal((await student('/api/attempts/submit', { ...picks(), clientAttemptId: started.clientAttemptId })).status, 200);
 const preview = await admin('/api/exams/exam/deletion-info');
 assert.equal(preview.status, 200); const previewData = (await preview.json() as any).data;
 assert.equal(previewData.canDelete, false); assert.equal(previewData.canPermanentDelete, false); assert.equal(previewData.canSoftDelete, true);
 assert.equal(previewData.code, 'EXAM_HAS_ATTEMPTS'); assert.ok(previewData.attempts > 0); assert.equal(previewData.subExams, 1);

 // Unpublishing still preserves history
 assert.equal((await admin('/api/exams/exam/unpublish-tests', {})).status, 200);
 assert.equal(db.count('attempts'), 1); assert.equal(db.count('attempt_answers'), 3);
 assert.equal(db.sqlite.prepare("SELECT status FROM generated_tests").get()!.status, 'paused');

 // Permanent DELETE is hard-blocked with 409 because student attempts exist
 const blockedDel = await admin('/api/exams/exam', undefined, 'DELETE');
 assert.equal(blockedDel.status, 409);
 assert.equal((await blockedDel.json() as any).code, 'EXAM_HAS_ATTEMPTS');
 assert.equal(db.count('exams'), 2);
 assert.equal(db.count('attempts'), 1);
 assert.equal(db.count('attempt_answers'), 3);

 // Soft-delete hides tree from catalog while preserving attempts, and restore brings parent + child back
 const softRes = await admin('/api/exams/exam/soft-delete', {});
 assert.equal(softRes.status, 200);
 const listedAfterSoft = (await (await admin('/api/exams')).json() as any).data;
 assert.equal(listedAfterSoft.length, 0);
 assert.equal(db.count('attempts'), 1);
 assert.equal(db.count('attempt_answers'), 3);

 const restoreRes = await admin('/api/exams/exam/restore', {});
 assert.equal(restoreRes.status, 200);
 const listedAfterRestore = (await (await admin('/api/exams')).json() as any).data;
 assert.equal(listedAfterRestore.length, 2);
});
test('legacy reattempt endpoint protects ongoing work, other users and the three-attempt limit', async () => {
 const db = new LocalD1(); seed(db); const student = harness(db);
 await student('/api/attempts/start', { examId: 'exam__test' });
 assert.equal((await student('/api/attempts/reset', { examId: 'exam__test' })).status, 409);
 assert.equal(db.count('attempt_sessions'), 1);
 for (let i = 0; i < 3; i++) {
  const start = (await (await student('/api/attempts/start', { examId: 'exam__test' })).json() as any).data;
  assert.equal((await student('/api/attempts/submit', { ...picks(), clientAttemptId: start.clientAttemptId })).status, 200);
  assert.equal((await student('/api/attempts/exam/exam__test', undefined, 'DELETE')).status, 200);
 }
 assert.equal(db.count('attempts'), 3);
 assert.equal((await student('/api/attempts/start', { examId: 'exam__test' })).status, 409);
});

test('cascade deletion removes concurrent ongoing session atomically with exam', async () => {
 const db = new LocalD1(); seed(db);
 db.beforeBatch = () => {
  db.beforeBatch = null;
  db.sqlite.exec("INSERT INTO attempt_sessions (id,user_id,exam_key,started_at,time_limit_seconds) VALUES ('concurrent','u','exam__test',1,600)");
 };
 const response = await harness(db, true)('/api/exams/exam', undefined, 'DELETE');
 assert.equal(response.status, 200);
 assert.equal(db.count('exams'), 0); assert.equal(db.count('generated_tests'), 0); assert.equal(db.count('attempt_sessions'), 0);
});
test('a concurrently removed test cannot create an orphan or report a successful start', async () => {
 const db = new LocalD1(); seed(db);
 db.beforeRun = (sql) => {
  if (sql.includes('INSERT OR IGNORE INTO attempt_sessions')) {
   db.beforeRun = null; db.sqlite.exec("DELETE FROM generated_tests WHERE id = 'test'");
  }
 };
 const response = await harness(db)('/api/attempts/start', { examId: 'exam__test' });
 assert.equal(response.status, 404); assert.equal((await response.json() as any).code, 'TEST_REMOVED');
 assert.equal(db.count('attempt_sessions'), 0);
});

test('media deletion never removes storage before a failed database write', async () => {
 const original = globalThis.fetch;
 try {
  for (const kind of ['syllabus','banner']) {
   const db = new LocalD1(); let storageDeletes = 0;
   globalThis.fetch = async () => { storageDeletes++; return Response.json({ ok: true, result: true }); };
   const admin = harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890' });
   db.sqlite.exec("UPDATE exams SET syllabus_url = '/api/exams/exam/syllabus?k=tg%3A101%3ABQAC_syl' WHERE id = 'exam'");
   db.sqlite.exec("INSERT INTO home_banners (id,image_url,storage_path,uploaded_at) VALUES ('banner','/api/banners/banner/media','tg:102:BQAC_ban',1)");
   db.failPattern = kind === 'syllabus' ? 'UPDATE exams' : 'DELETE FROM home_banners';
   const path = kind === 'syllabus' ? '/api/exams/exam/syllabus' : '/api/banners/banner?permanent=1';
   assert.equal((await admin(path, undefined, 'DELETE')).status, 500);
   assert.equal(storageDeletes, 0, kind + ' storage was deleted before D1 confirmation');
   assert.equal(db.count('exams'), 1); assert.equal(db.count('home_banners'), 1);
  }
 } finally { globalThis.fetch = original; }
});

test('incomplete media cleanup is reported and recorded without sensitive paths', async () => {
 const db = new LocalD1();
 db.sqlite.exec("INSERT INTO home_banners (id,image_url,storage_path,uploaded_at) VALUES ('banner','/api/banners/banner/media','tg:102:BQAC_ban',1)");
 const original = globalThis.fetch; globalThis.fetch = async () => new Response('{}', { status: 503 });
 try {
  const response = await harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890' })('/api/banners/banner?permanent=1', undefined, 'DELETE');
  assert.equal(response.status, 200); const result = await response.json() as any;
  assert.equal(result.success, true); assert.match(result.message, /cleanup was not completed/);
  assert.equal(db.count('home_banners'), 0);
  const event = db.sqlite.prepare('SELECT * FROM operation_events').get()!;
  assert.equal(event.category, 'MEDIA_CLEANUP_INCOMPLETE'); assert.equal(event.retryable, 0);
  assert.ok(!JSON.stringify(event).includes('BQAC_ban')); assert.ok(!JSON.stringify(event).includes('test-bot-token'));
 } finally { globalThis.fetch = original; }
});

test('generated-test deletion rolls back when Recent Actions schema is missing', async () => {
  const db = new LocalD1(); seed(db); const admin = harness(db, true);
  db.sqlite.exec('DROP TABLE admin_audit_log');
  assert.equal((await admin('/api/generated-tests/test', undefined, 'DELETE')).status, 500);
  assert.equal(db.count('generated_tests'), 1);
});
test('exam deletion rolls back all child data when Recent Actions schema is missing', async () => {
  const db = new LocalD1(); seed(db); const admin = harness(db, true);
  db.sqlite.exec('DROP TABLE admin_audit_log');
  assert.equal((await admin('/api/exams/exam', undefined, 'DELETE')).status, 500);
  assert.equal(db.count('exams'), 1); assert.equal(db.count('generated_tests'), 1);
});
test('generated-test deletion writes one atomic server action log', async () => {
  const db = new LocalD1(); seed(db); const admin = harness(db, true);
  assert.equal((await admin('/api/generated-tests/test', undefined, 'DELETE')).status, 200);
  assert.equal(db.count('generated_tests'), 0);
  const log = db.sqlite.prepare("SELECT action_type, target_id FROM admin_audit_log WHERE action_type = 'GENERATED_TEST_DELETED'").all();
  assert.equal(log.length, 1); assert.equal(log[0].target_id, 'test');
});

test('syllabus PDF validator rejects arbitrary bytes and enforces bounded real header/trailer', () => {
  const good = Buffer.from('%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n%%EOF');
  assert.equal(validSyllabusPdf(good), true);
  assert.equal(validSyllabusPdf(Buffer.from('not a PDF\n%%EOF')), false);
  assert.equal(validSyllabusPdf(Buffer.from('%PDF-1.7\nmissing footer')), false);
  assert.equal(validSyllabusPdf(new Uint8Array(20 * 1024 * 1024 + 1)), false);
  assert.equal(safeSyllabusFilename('../folder\\name\n.pdf'), '.._folder_name_.pdf');
});

test('syllabus upload route rejects invalid target and content before writing to storage', async () => {
  const db = new LocalD1(); const original = globalThis.fetch;
  let storageRequests = 0;
  globalThis.fetch = async () => { storageRequests++; return Response.json({ ok: true, result: { message_id: 201, document: { file_id: 'BQAC_pdf' } } }); };
  const request = harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890' });
  try {
    const fakePdf = Buffer.from('plain text not a PDF\n%%EOF').toString('base64');
    assert.equal((await request('/api/exams/no-such-exam/syllabus', { base64: fakePdf })).status, 404);
    assert.equal((await request('/api/exams/exam/syllabus', { base64: fakePdf })).status, 400);
    assert.equal((await request('/api/exams/exam/syllabus', { base64: '!!!invalid' })).status, 400);
    assert.equal(storageRequests, 0);
    const row = db.sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'exam'").get() as any;
    assert.equal(row.syllabus_url || '', '');
  } finally { globalThis.fetch = original; }
});

test('confirmed syllabus upload stores sanitized label and creates one audit action', async () => {
  const db = new LocalD1(); const original = globalThis.fetch;
  const urls: string[] = [];
  globalThis.fetch = async (input, init) => {
    const gateResp = maybeHandleGeminiGateFetch(input, init);
    if (gateResp) return gateResp;
    urls.push(String(input));
    return Response.json({ ok: true, result: { message_id: 201, document: { file_id: 'BQAC_pdf' } } });
  };
  const request = harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890', GEMINI_API_KEY_1: 'test-gate-key' });
  db.sqlite.exec("UPDATE exams SET exam_name = 'Alpha Exam' WHERE id = 'exam'");
  const encoded = Buffer.from(readableFixturePdf('Alpha Exam',2026)).toString('base64');
  try {
    const response = await request('/api/exams/exam/syllabus', { base64: encoded, fileName: '../folder\\notes\n.pdf' });
    assert.equal(response.status, 200);
    const json = await response.json() as any;
    assert.equal(json.success, true);
    assert.equal(json.data.syllabusFileName, '.._folder_notes_.pdf');
    assert.match(json.data.syllabusUrl, /^\/api\/exams\/exam\/syllabus\?k=tg%3A201%3ABQAC_pdf/);
    assert.equal(urls.length, 1);
    assert.match(urls[0], /\/sendDocument$/);
    const stored = db.sqlite.prepare("SELECT syllabus_url, syllabus_file_name FROM exams WHERE id = 'exam'").get() as any;
    assert.equal(stored.syllabus_url, json.data.syllabusUrl);
    assert.equal(stored.syllabus_file_name, json.data.syllabusFileName);
    assert.equal((db.sqlite.prepare("SELECT COUNT(*) as n FROM admin_audit_log WHERE action_type = 'SYLLABUS_UPDATED'").get() as any).n, 1);
  } finally { globalThis.fetch = original; }
});

test('database failure after storage upload does not acknowledge a syllabus, retains vault bytes, and records receipt', async () => {
  const db = new LocalD1(); const original = globalThis.fetch;
  const endpoints: string[] = []; db.failPattern = 'UPDATE exams SET syllabus_url';
  globalThis.fetch = async (input, init) => {
    const gateResp = maybeHandleGeminiGateFetch(input, init);
    if (gateResp) return gateResp;
    const url = String(input);
    endpoints.push(url.slice(url.lastIndexOf('/')));
    return Response.json({ ok: true, result: { message_id: 201, document: { file_id: 'BQAC_pdf' } } });
  };
  const request = harness(db, true, { TELEGRAM_BOT_TOKEN: 'test-bot-token', TELEGRAM_MEDIA_CHANNEL_ID: '-1001234567890', GEMINI_API_KEY_1: 'test-gate-key' });
  db.sqlite.exec("UPDATE exams SET exam_name = 'Alpha Exam' WHERE id = 'exam'");
  const encoded = Buffer.from(readableFixturePdf('Alpha Exam',2026)).toString('base64');
  try {
    const response = await request('/api/exams/exam/syllabus', { base64: encoded });
    assert.equal(response.status, 409);
    assert.equal((await response.json() as any).success, false);
    assert.deepEqual(endpoints, ['/sendDocument']);
    assert.equal((db.sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'exam'").get() as any).syllabus_url || '', '');
    assert.equal((db.sqlite.prepare("SELECT COUNT(*) as n FROM admin_audit_log WHERE action_type = 'SYLLABUS_UPDATED'").get() as any).n, 0);
    const receipts = db.sqlite.prepare("SELECT operation, status, exam_id, error_code, previous_ref_hash, result_ref_hash FROM vault_operation_receipts ORDER BY created_at ASC").all() as any[];
    assert.ok(receipts.length >= 1, 'Expected durable vault recovery receipt');
    assert.ok(receipts.every((r) => !JSON.stringify(r).includes('BQAC_pdf') && !JSON.stringify(r).includes('tg:201')));
    assert.ok(receipts.some((r) => r.operation === 'UPLOAD' && (r.status === 'SKIPPED_SHARED' || r.status === 'RETAINED')));
  } finally { globalThis.fetch = original; }
});


test('syllabus reassign is atomic, confirms two rows, and records one audit', async () => {
  const db = new LocalD1(); const admin = harness(db, true);
  db.sqlite.exec("INSERT INTO exams (id, exam_name) VALUES ('dest', 'Destination')");
  const ref = 'syllabi/approved_a.pdf';
  const url = `/api/exams/exam/syllabus?k=${encodeURIComponent(ref)}&v=1000`;
  db.sqlite.prepare("UPDATE exams SET syllabus_url=?, syllabus_file_name='a.pdf' WHERE id='exam'").run(url);
  const args = { targetExamId: 'dest', expectedSyllabusUrl: url,
    expectedSyllabusFileName: 'a.pdf' };
  const blocked = await admin('/api/exams/exam/syllabus/reassign', args);
  assert.equal(blocked.status, 400);
  assert.equal(((await blocked.json()) as any).code, 'DOC_GATE_REQUIRED');

  const proof=await currentFixtureProof(readableFixturePdf("Exam Curriculum",2026,ref),{heading:"Exam Curriculum",sourceUrl:"",manual:true});
  db.sqlite.prepare(
      "INSERT INTO official_documents (id, sha256, storage_ref, file_name, capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at,verify_json,verifier_version) VALUES (?, ?, ?, ?, 'admin_upload', 'admin_uploaded', 'syllabus', 1000, NULL, 1000, 1000,?,?)"
  ).run('od_reassign_1', proof.sha256, ref, 'a.pdf',proof.verifyJson,proof.verifierVersion);

  const res = await admin('/api/exams/exam/syllabus/reassign', args);
  assert.equal(res.status, 200);
  const data = (await res.json() as any).data;
  assert.equal(data.sourceExamId, 'exam'); assert.equal(data.targetExamId, 'dest');
  const src = db.sqlite.prepare("SELECT syllabus_url, syllabus_file_name FROM exams WHERE id='exam'").get() as any;
  const dst = db.sqlite.prepare("SELECT syllabus_url, syllabus_file_name, exam_name FROM exams WHERE id='dest'").get() as any;
  assert.equal(src.syllabus_url || '', ''); assert.equal(src.syllabus_file_name || '', '');
  assert.equal(dst.syllabus_url, data.syllabusUrl);
  assert.equal(dst.syllabus_file_name, 'a.pdf');
  assert.equal(dst.exam_name, 'Destination');
  assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM admin_audit_log WHERE action_type='SYLLABUS_REASSIGNED'").get()!.n, 1);
  db.sqlite.close();
});

test('syllabus reassign denies unauthorized, stale and occupied target writes', async () => {
  const db = new LocalD1(); const admin = harness(db, true); const student = harness(db, false);
  db.sqlite.exec("INSERT INTO exams (id, exam_name) VALUES ('dest', 'Destination')");
  const ref = 'syllabi/approved_a.pdf';
  const url = `/api/exams/exam/syllabus?k=${encodeURIComponent(ref)}&v=1000`;
  db.sqlite.prepare("UPDATE exams SET syllabus_url=?, syllabus_file_name='a.pdf' WHERE id='exam'").run(url);
  const proof=await currentFixtureProof(readableFixturePdf("Exam Curriculum",2026,ref),{heading:"Exam Curriculum",sourceUrl:"",manual:true});
  db.sqlite.prepare(
      "INSERT INTO official_documents (id, sha256, storage_ref, file_name, capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at,verify_json,verifier_version) VALUES (?, ?, ?, ?, 'admin_upload', 'admin_uploaded', 'syllabus', 1000, NULL, 1000, 1000,?,?)"
  ).run('od_reassign_2', proof.sha256, ref, 'a.pdf',proof.verifyJson,proof.verifierVersion);
  const args = { targetExamId: 'dest', expectedSyllabusUrl: url,
    expectedSyllabusFileName: 'a.pdf' };
  assert.equal((await student('/api/exams/exam/syllabus/reassign', args)).status, 403);
  assert.equal((await admin('/api/exams/exam/syllabus/reassign', { ...args, targetExamId: 'exam' })).status, 400);
  assert.equal((await admin('/api/exams/exam/syllabus/reassign', { ...args, expectedSyllabusUrl: 'stale' })).status, 409);
  assert.equal((await admin('/api/exams/exam/syllabus/reassign', { ...args, targetExamId: 'missing' })).status, 409);
  db.sqlite.exec("UPDATE exams SET syllabus_url='https://example.test/b.pdf' WHERE id='dest'");
  assert.equal((await admin('/api/exams/exam/syllabus/reassign', args)).status, 409);
  assert.equal(db.sqlite.prepare("SELECT syllabus_url FROM exams WHERE id='exam'").get()!.syllabus_url, args.expectedSyllabusUrl);
  assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM admin_audit_log WHERE action_type='SYLLABUS_REASSIGNED'").get()!.n, 0);
  db.sqlite.close();
});

test('syllabus reassign rejects a racing destination and rolls back audit failures', async () => {
  for (const scenario of ['race', 'audit']) {
    const db = new LocalD1(); const admin = harness(db, true);
    db.sqlite.exec("INSERT INTO exams (id, exam_name) VALUES ('dest', 'Destination')");
    const ref = 'syllabi/approved_a.pdf';
    const url = `/api/exams/exam/syllabus?k=${encodeURIComponent(ref)}&v=1000`;
    db.sqlite.prepare("UPDATE exams SET syllabus_url=?, syllabus_file_name='a.pdf' WHERE id='exam'").run(url);
    const proof=await currentFixtureProof(readableFixturePdf("Exam Curriculum",2026,ref),{heading:"Exam Curriculum",sourceUrl:"",manual:true});
    db.sqlite.prepare(
        "INSERT INTO official_documents (id, sha256, storage_ref, file_name, capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at,verify_json,verifier_version) VALUES (?, ?, ?, ?, 'admin_upload', 'admin_uploaded', 'syllabus', 1000, NULL, 1000, 1000,?,?)"
    ).run(`od_reassign_${scenario}`, proof.sha256, ref, 'a.pdf',proof.verifyJson,proof.verifierVersion);
    if (scenario === 'race') {
      db.beforeBatch = () => {
        db.beforeBatch = null;
        db.sqlite.exec("UPDATE exams SET syllabus_url='https://example.test/b.pdf' WHERE id='dest'");
      };
    } else db.failPattern = 'INSERT INTO admin_audit_log';
    const res = await admin('/api/exams/exam/syllabus/reassign',
      { targetExamId: 'dest', expectedSyllabusUrl: url,
        expectedSyllabusFileName: 'a.pdf' });
    assert.equal(res.status, scenario === 'race' ? 409 : 500);
    assert.equal(db.sqlite.prepare("SELECT syllabus_url FROM exams WHERE id='exam'").get()!.syllabus_url, url);
    assert.equal(db.sqlite.prepare("SELECT syllabus_url FROM exams WHERE id='dest'").get()!.syllabus_url || '',
      scenario === 'race' ? 'https://example.test/b.pdf' : '');
    assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM admin_audit_log WHERE action_type='SYLLABUS_REASSIGNED'").get()!.n, 0);
    db.sqlite.close();
  }
});

test('GET /api/admin/dashboard aggregates metrics in one request with RBAC enforcement', async () => {
  const db = new LocalD1();
  const now = Date.now();
  db.sqlite.exec(`INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('u2', 's2@example.com', 'Active Student', ${now}, ${now})`);
  db.sqlite.exec("INSERT INTO exams (id, exam_name, category, publish_mode) VALUES ('exam2', 'Paused Exam', 'SSC', 'paused')");
  seed(db, 3, 'published');
  db.sqlite.prepare('INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)').run('draft1', 'exam', 'Exam', 'Test 2', 'Draft Test', now, 'draft', 3, JSON.stringify([q(0), q(1), q(2)]));
  db.sqlite.prepare('INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)').run('paused1', 'exam', 'Exam', 'Test 3', 'Paused Test', now, 'paused', 3, JSON.stringify([q(0), q(1), q(2)]));
  db.sqlite.prepare('INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)').run('rejected1', 'exam', 'Exam', 'Test 4', 'Rejected Test', now, 'rejected', 3, JSON.stringify([q(0), q(1), q(2)]));
  db.sqlite.exec(`INSERT INTO app_content (id, title, body, updated_at) VALUES ('app_config', 'App Config', '${JSON.stringify({ maintenance_mode: true, maintenance_end_at: now + 60000, minimum_supported_version_code: 42 })}', ${now})`);
  db.sqlite.exec(`INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp, counted) VALUES ('att1', 'u2', 'exam__test', 'Exam', 80.0, 100, 80, 20, 0, ${now}, 1)`);
  db.sqlite.exec(`INSERT INTO premium_orders (id, user_id, user_email, plan_name, amount, payment_method, status, created_at, expires_at, paid_at) VALUES ('ord1', 'u2', 's2@example.com', 'EVE Pro', 199, 'UPI', 'PAID', ${now}, ${now + 86400000}, ${now}), ('ord2', 'u', 'student@example.com', 'EVE Pro', 199, 'QR', 'PENDING', ${now}, ${now + 86400000}, 0)`);
  db.sqlite.exec(`INSERT INTO premium_entitlements (user_id, plan_name, activated_at, expires_at, is_lifetime, status, created_at, updated_at) VALUES ('u2', 'EVE Pro', ${now}, ${now + 86400000}, 0, 'ACTIVE', ${now}, ${now})`);
  db.sqlite.exec(`INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type) VALUES ('rep1', 'q1', 'exam', 'Exam', 'Q1', 'typo', 'u', 'student@example.com', ${now}, 'pending', 'error')`);
  db.sqlite.exec(`INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp) VALUES ('aud1', 'EXAM_CREATED', 'Created Exam', 'owner@example.com', ${now})`);

  const studentReq = harness(db, false);
  const studentRes = await studentReq('/api/admin/dashboard');
  assert.equal(studentRes.status, 403);

  const ownerReq = harness(db, true);
  const res = await ownerReq('/api/admin/dashboard');
  assert.equal(res.status, 200);
  const payload = await res.json();
  assert.equal(payload.success, true);
  assert.equal(payload.data.metrics.totalStudents, 2);
  assert.equal(payload.data.metrics.activeStudents, 1);
  assert.equal(payload.data.metrics.totalExams, 2);
  assert.equal(payload.data.metrics.publishedExams, 0);
  assert.equal(payload.data.metrics.draftExams, 1);
  assert.equal(payload.data.metrics.pausedExams, 1);
  assert.equal(payload.data.metrics.archivedExams, 0);
  assert.equal(payload.data.metrics.totalTests, 4);
  assert.equal(payload.data.metrics.liveTests, 1);
  assert.equal(payload.data.metrics.pendingReviewTests, 1);
  assert.equal(payload.data.metrics.draftTests, 1);
  assert.equal(payload.data.metrics.pausedTests, 1);
  assert.equal(payload.data.metrics.rejectedTests, 1);
  assert.equal(payload.data.metrics.openReportsCount, 1);
  assert.deepEqual(payload.data.appStatus, {
    maintenanceMode: true,
    maintenanceStartedAt: 0,
    maintenanceEndAt: now + 60000,
    minSupportedVersionCode: 42,
  });
  assert.equal(payload.data.metrics.completedAttempts, 1);
  assert.equal(payload.data.metrics.averageScorePct, 80);
  assert.equal(payload.data.metrics.totalRevenueInr, 199);
  assert.equal(payload.data.metrics.paidTransactions, 1);
  assert.equal(payload.data.metrics.pendingTransactions, 1);
  assert.equal(payload.data.metrics.activePremiumUsers, 1);
  assert.equal(payload.data.metrics.pendingReports, 1);
  assert.equal(payload.data.recentActions.length, 1);
  assert.ok(!JSON.stringify(payload).includes('questions_json'));

  // Restricted sub-admin without manage_premium / manage_users only sees permitted summaries
  db.sqlite.exec(`INSERT INTO admins (email, created_at) VALUES ('mod@example.com', ${now})`);
  db.sqlite.exec(`INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES ('mod@example.com', '["manage_exams"]', 'Exam Mod', ${now})`);
  const modApp = new Hono();
  modApp.use('*', async (c, next) => { c.set('user', { uid: 'mod', email: 'mod@example.com', displayName: 'Mod', isAdmin: true }); await next(); });
  modApp.route('/api/admin', adminRoutes as any);
  const modRes = await modApp.request('/api/admin/dashboard', { method: 'GET', headers: { 'X-Eve-Client': '2' } }, envFor(db));
  assert.equal(modRes.status, 200);
  const modPayload = await modRes.json();
  assert.equal(modPayload.data.metrics.totalExams, 2);
  assert.equal(modPayload.data.metrics.totalStudents, 0);
  assert.equal(modPayload.data.metrics.totalRevenueInr, 0);
  assert.equal(modPayload.data.metrics.activePremiumUsers, 0);
  assert.equal(modPayload.data.recentActions.length, 0);
  db.sqlite.close();
});

test('GET /api/attempts/sessions returns authenticated user active/paused sessions without questions_json and clears on submit', async () => {
  const db = new LocalD1();
  seed(db, 3, 'published');
  assert.equal((await worker.fetch(new Request('https://example.test/api/attempts/sessions'), envFor(db), {} as any)).status, 401);

  const request = harness(db);
  const emptyRes = await request('/api/attempts/sessions');
  assert.equal(emptyRes.status, 200);
  assert.deepEqual((await emptyRes.json()).data, []);

  // Seed another user's session to verify strict per-user isolation
  db.sqlite.exec("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('other', 'other@example.com', 'Other', 1, 1)");
  db.sqlite.exec("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, status, last_resumed_at) VALUES ('other_exam__test', 'other', 'exam__test', 1000, 600, 'PAUSED', 0)");

  const startRes = await request('/api/attempts/start', { examId: 'exam__test' });
  assert.equal(startRes.status, 200);
  const startData = (await startRes.json()).data;

  const runningRes = await request('/api/attempts/sessions');
  assert.equal(runningRes.status, 200);
  const runningSessions = (await runningRes.json()).data;
  assert.equal(runningSessions.length, 1);
  assert.equal(runningSessions[0].examId, 'exam__test');
  assert.equal(runningSessions[0].status, 'RUNNING');
  assert.equal(runningSessions[0].timeLimitSeconds, 600);
  assert.equal(runningSessions[0].clientAttemptId, startData.clientAttemptId);
  assert.ok(!('questionsJson' in runningSessions[0]) && !('questions_json' in runningSessions[0]) && !('questions' in runningSessions[0]));

  const pauseRes = await request('/api/attempts/pause', { examId: 'exam__test' });
  assert.equal(pauseRes.status, 200);

  const pausedRes = await request('/api/attempts/sessions');
  assert.equal(pausedRes.status, 200);
  const pausedSessions = (await pausedRes.json()).data;
  assert.equal(pausedSessions.length, 1);
  assert.equal(pausedSessions[0].examId, 'exam__test');
  assert.equal(pausedSessions[0].status, 'PAUSED');
  assert.equal(typeof pausedSessions[0].accumulatedActiveSeconds, 'number');
  assert.ok(pausedSessions[0].updatedAt > 0);

  const submitRes = await request('/api/attempts/submit', { ...picks(), clientAttemptId: startData.clientAttemptId });
  assert.equal(submitRes.status, 200);

  const afterSubmitRes = await request('/api/attempts/sessions');
  assert.equal(afterSubmitRes.status, 200);
  assert.deepEqual((await afterSubmitRes.json()).data, []);
  db.sqlite.close();
});

test('GET /student-auth serves safe public Telegram Mini App landing page without leaking secrets or affecting admin Mini App', async () => {
  const db = new LocalD1();
  const fakeEnv = {
    DB: db,
    STUDENT_JWT_SECRET: 's'.repeat(48) + '_unique_student_key_value',
    TELEGRAM_BOT_TOKEN: '123456:TEST_BOT_TOKEN_MUST_NEVER_LEAK',
    TELEGRAM_AUTH_BOT_USERNAME: 'eve_media_vault_bot',
    TELEGRAM_AUTH_WEBAPP_URL: 'https://eve-backend.anyqueairdrop.workers.dev/student-auth',
    TELEGRAM_WEBHOOK_SECRET: 'webhook_secret_must_never_leak_999',
  } as any;

  const pageRes = await worker.fetch(new Request('https://eve-backend.anyqueairdrop.workers.dev/student-auth'), fakeEnv, { waitUntil() {} } as any);
  assert.equal(pageRes.status, 200);
  assert.match(pageRes.headers.get('Content-Type') || '', /text\/html/i);
  assert.match(pageRes.headers.get('Cache-Control') || '', /no-store/i);
  assert.equal(pageRes.headers.get('X-Content-Type-Options'), 'nosniff');
  assert.equal(pageRes.headers.get('Referrer-Policy'), 'no-referrer');
  const csp = pageRes.headers.get('Content-Security-Policy') || '';
  assert.match(csp, /connect-src 'none'/);
  assert.match(csp, /frame-ancestors https:\/\/web\.telegram\.org https:\/\/\*\.telegram\.org/);

  const html = await pageRes.text();
  assert.match(html, /https:\/\/telegram\.org\/js\/telegram-web-app\.js/);
  assert.match(html, /tg\.ready\(\)/);
  assert.match(html, /Open this page from the EVE app inside Telegram/);
  assert.doesNotMatch(html, /TEST_BOT_TOKEN_MUST_NEVER_LEAK|unique_student_key_value|webhook_secret_must_never_leak/);
  assert.doesNotMatch(html, /localStorage|sessionStorage|document\.cookie|console\.log|fetch\(|XMLHttpRequest|admin-miniapp/i);
  assert.doesNotMatch(html, /login successful|successfully signed in|you are authenticated/i);

  // Trailing slash resolves cleanly
  const slashRes = await worker.fetch(new Request('https://eve-backend.anyqueairdrop.workers.dev/student-auth/'), fakeEnv, { waitUntil() {} } as any);
  assert.equal(slashRes.status, 200);

  // Existing /admin-miniapp page stays distinct and /api/telegram/miniapp/* stays fail-closed
  const adminPageRes = await worker.fetch(new Request('https://eve-backend.anyqueairdrop.workers.dev/admin-miniapp'), fakeEnv, { waitUntil() {} } as any);
  assert.equal(adminPageRes.status, 200);
  const adminHtml = await adminPageRes.text();
  assert.match(adminHtml, /EVE Admin Control Center/);

  const adminApiRes = await worker.fetch(new Request('https://eve-backend.anyqueairdrop.workers.dev/api/telegram/miniapp/overview'), fakeEnv, { waitUntil() {} } as any);
  assert.equal(adminApiRes.status, 401);

  // Public /api/app-config exposes bot username and HTTPS WebApp URL without secrets
  const cfgRes = await worker.fetch(new Request('https://eve-backend.anyqueairdrop.workers.dev/api/app-config'), fakeEnv, { waitUntil() {} } as any);
  assert.equal(cfgRes.status, 200);
  const cfgJson = await cfgRes.json() as any;
  assert.equal(cfgJson.data.telegramAuthBotUsername, 'eve_media_vault_bot');
  assert.equal(cfgJson.data.telegramAuthWebAppUrl, 'https://eve-backend.anyqueairdrop.workers.dev/student-auth');
  assert.ok(!('STUDENT_JWT_SECRET' in cfgJson.data) && !('TELEGRAM_BOT_TOKEN' in cfgJson.data));
  db.sqlite.close();
});

test('W1.5: account deletion removes exact UID rate-limit buckets without prefix collisions or losing financial records', async () => {
  const db = new LocalD1();
  const targetUid = 'tg_100';
  const prefixUid = 'tg_1001';
  const otherUid = 'tg_200';

  for (const uid of [targetUid, prefixUid, otherUid]) {
    db.sqlite.prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, 1, 1)')
      .run(uid, `${uid}@eve.test`, uid);
    db.sqlite.prepare("INSERT INTO premium_orders (id, user_id, plan_name, amount, payment_method, created_at, expires_at) VALUES (?, ?, 'Pro', 99, 'play_billing', 1, 2)")
      .run(`ord_${uid}`, uid);
    for (const suffix of ['', ':general', ':submit', ':start']) {
      db.sqlite.prepare('INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 3, 999999)')
        .run(`uid:${uid}${suffix}`);
    }
  }
  db.sqlite.prepare('INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 5, 999999)')
    .run('ip:203.0.113.10:general');
  db.sqlite.prepare('INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp) VALUES (?, ?, ?, ?, ?)')
    .run('aud_w15', 'MANUAL_CHECK', 'check', 'owner@eve.test', 1);

  const app = new Hono();
  app.use('*', async (c, next) => {
    c.set('user', { uid: targetUid, email: `${targetUid}@eve.test`, displayName: targetUid, isAdmin: false });
    await next();
  });
  app.route('/api/users', authRoutes as any);

  const delRes = await app.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  assert.equal(delRes.status, 200);
  assert.equal((await delRes.json() as any).success, true);

  for (const suffix of ['', ':general', ':submit', ':start']) {
    assert.equal(
      db.sqlite.prepare('SELECT COUNT(*) AS n FROM rate_limits WHERE key = ?').get(`uid:${targetUid}${suffix}`)!.n,
      0,
      `Deleted user bucket uid:${targetUid}${suffix} must be removed`
    );
    assert.equal(
      db.sqlite.prepare('SELECT COUNT(*) AS n FROM rate_limits WHERE key = ?').get(`uid:${prefixUid}${suffix}`)!.n,
      1,
      `Similar prefix bucket uid:${prefixUid}${suffix} must be preserved`
    );
    assert.equal(
      db.sqlite.prepare('SELECT COUNT(*) AS n FROM rate_limits WHERE key = ?').get(`uid:${otherUid}${suffix}`)!.n,
      1,
      `Unrelated user bucket uid:${otherUid}${suffix} must be preserved`
    );
  }
  assert.equal(
    db.sqlite.prepare('SELECT COUNT(*) AS n FROM rate_limits WHERE key = ?').get('ip:203.0.113.10:general')!.n,
    1,
    'IP-level rate-limit bucket must be preserved'
  );
  assert.equal(
    db.sqlite.prepare('SELECT COUNT(*) AS n FROM premium_orders WHERE user_id = ?').get(targetUid)!.n,
    1,
    'Financial order history must be retained'
  );
  assert.equal(
    db.sqlite.prepare('SELECT COUNT(*) AS n FROM admin_audit_log WHERE id = ?').get('aud_w15')!.n,
    1,
    'Immutable audit record must be preserved'
  );
  db.sqlite.close();
});

test('W2.2 privacy closure: exact owner deletion, isolation, rollback, idempotency, concurrent tutor race & recreated-account cleanliness', async () => {
  const db = new LocalD1();
  const now = Date.now();
  const targetUid = 'stu_del_1';
  const prefixUid = 'stu_del_10';
  const otherUid = 'stu_other_2';
  const zeroUid = 'stu_zero_3';

  for (const uid of [targetUid, prefixUid, otherUid, zeroUid]) {
    db.sqlite
      .prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)')
      .run(uid, `${uid}@eve.test`, uid, now - 10000, now - 10000);
    db.sqlite
      .prepare("INSERT INTO premium_orders (id, user_id, plan_name, amount, payment_method, created_at, expires_at) VALUES (?, ?, 'Pro', 99, 'play_billing', 1, 2)")
      .run(`ord_${uid}`, uid);
  }
  db.sqlite
    .prepare('INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp) VALUES (?, ?, ?, ?, ?)')
    .run('aud_w22p', 'MANUAL_CHECK', 'check', 'owner@eve.test', 1);

  db.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, enable_full_tests, enable_topic_tests, enable_pyq_tests)
       VALUES ('ex_priv', 'Privacy Exam', 'RAS', 1, 15, 'live', 1, 1, 1)`
    )
    .run();
  const qs = JSON.stringify([
    { id: 'pq0', questionText: 'PQ0', optionA: 'A', optionB: 'B', optionC: 'C', optionD: 'D', correctAnswer: 'A', explanation: 'Exp', topic: 'T' },
  ]);
  const insTest = db.sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at)
     VALUES (?, 'ex_priv', 'Privacy Exam', ?, ?, 'topic', 'live', 1, 15, ?, ?)`
  );
  insTest.run('gt_priv_1', '1', 'Topic P1', qs, now);
  insTest.run('gt_priv_2', '2', 'Topic P2', qs, now);

  // 1, 2, 3. Multiple tutor_assistance_records for deleted owner + identical exam_key for other & prefix-similar users
  const insTutor = db.sqlite.prepare(
    'INSERT INTO tutor_assistance_records (user_id, exam_key, first_assisted_at) VALUES (?, ?, ?)'
  );
  insTutor.run(targetUid, 'ex_priv__gt_priv_1', now - 5000);
  insTutor.run(targetUid, 'ex_priv__gt_priv_2', now - 4000);
  insTutor.run(prefixUid, 'ex_priv__gt_priv_1', now - 3000);
  insTutor.run(otherUid, 'ex_priv__gt_priv_1', now - 2000);

  const makeUserApp = (uidRef: { uid: string }, failThrow = false) => {
    const app = new Hono();
    app.use('*', async (c, next) => {
      c.set('user', { uid: uidRef.uid, email: `${uidRef.uid}@eve.test`, displayName: uidRef.uid, isAdmin: false });
      await next();
    });
    app.route('/api/users', authRoutes as any);
    app.route('/api/attempts', attemptRoutes as any);
    if (failThrow) {
      app.onError((_e, c) => c.json({ success: false, error: 'Database operation failed' }, 500));
    }
    return app;
  };

  // 6. Injected DB failure inside account-deletion batch rolls back ALL changes (no partial cleanup)
  const targetActor = { uid: targetUid };
  const failApp = makeUserApp(targetActor, true);
  db.failPattern = 'DELETE FROM users WHERE id = ?';
  const failDelRes = await failApp.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  db.failPattern = '';
  assert.equal(failDelRes.status, 500);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM users WHERE id = ?').get(targetUid)!.n, 1);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(targetUid)!.n, 2);

  // 1, 2, 3, 10. Successful deletion removes all targetUid tutor records, preserves prefixUid/otherUid, retains financial & audit rows
  const delRes = await failApp.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  assert.equal(delRes.status, 200);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM users WHERE id = ?').get(targetUid)!.n, 0);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(targetUid)!.n, 0);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(prefixUid)!.n, 1);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(otherUid)!.n, 1);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM premium_orders WHERE user_id = ?').get(targetUid)!.n, 1);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM admin_audit_log WHERE id = ?').get('aud_w22p')!.n, 1);

  // 5. Repeated deletion remains idempotent & leaves other users untouched
  const repeatDelRes = await failApp.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  assert.equal(repeatDelRes.status, 200);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(prefixUid)!.n, 1);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(otherUid)!.n, 1);

  // 4. Deletion with zero tutor records succeeds cleanly
  const zeroApp = makeUserApp({ uid: zeroUid });
  const zeroDelRes = await zeroApp.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  assert.equal(zeroDelRes.status, 200);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM users WHERE id = ?').get(zeroUid)!.n, 0);

  // 8 & 9. Recreated account does NOT inherit deleted records; fresh clean attempt is competitive (counted=1),
  //        while W2.2 competitive isolation still marks a new sessionless tutor-check as non-ranked (counted=0)
  db.sqlite
    .prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)')
    .run(targetUid, `${targetUid}@eve.test`, 'Recreated', now, now);
  const recStart = ((await (await failApp.request('/api/attempts/start', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '3' },
    body: JSON.stringify({ examId: 'ex_priv__gt_priv_1' }),
  }, envFor(db))).json()) as any).data;
  const recSub = ((await (await failApp.request('/api/attempts/submit', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '3', 'X-Eve-Session-Instance': recStart.clientAttemptId },
    body: JSON.stringify({
      examId: 'ex_priv__gt_priv_1',
      clientAttemptId: recStart.clientAttemptId,
      sessionInstanceId: recStart.clientAttemptId,
      answers: [{ questionId: recStart.questions[0].id, selected: 'A' }],
    }),
  }, envFor(db))).json()) as any).data;
  assert.equal(recSub.counted, 1, 'Recreated account must not inherit deleted tutor assistance taint');
  assert.equal(recSub.tutorAssisted, false);

  // W2.2 isolation still holds for the recreated account on gt_priv_2
  const slessRes = await failApp.request('/api/attempts/tutor-check', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2' },
    body: JSON.stringify({ examId: 'ex_priv__gt_priv_2', generatedTestId: 'gt_priv_2', questionId: 'pq0', selectedAnswer: 'B' }),
  }, envFor(db));
  assert.equal(slessRes.status, 200);
  const t2Start = ((await (await failApp.request('/api/attempts/start', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '3' },
    body: JSON.stringify({ examId: 'ex_priv__gt_priv_2' }),
  }, envFor(db))).json()) as any).data;
  const t2Sub = ((await (await failApp.request('/api/attempts/submit', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '3', 'X-Eve-Session-Instance': t2Start.clientAttemptId },
    body: JSON.stringify({
      examId: 'ex_priv__gt_priv_2',
      clientAttemptId: t2Start.clientAttemptId,
      sessionInstanceId: t2Start.clientAttemptId,
      answers: [{ questionId: t2Start.questions[0].id, selected: 'A' }],
    }),
  }, envFor(db))).json()) as any).data;
  assert.equal(t2Sub.counted, 0);
  assert.equal(t2Sub.tutorAssisted, true);

  // 7. Concurrent in-flight sessionless tutor-check vs DELETE /api/users/account (deterministic promise barrier, no sleeps)
  const raceUid = 'stu_race_7';
  db.sqlite
    .prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)')
    .run(raceUid, `${raceUid}@eve.test`, 'Race', now - 5000, now - 5000);
  const raceApp = makeUserApp({ uid: raceUid });
  let tutorBatchEntered!: () => void;
  const tutorBatchReady = new Promise<void>((r) => { tutorBatchEntered = r; });
  let releaseTutorBatch!: () => void;
  const tutorBatchGate = new Promise<void>((r) => { releaseTutorBatch = r; });
  let gatedOnce = false;
  const raceDb: any = {
    prepare: (sql: string) => db.prepare(sql),
    async batch(stmts: any[]) {
      if (!gatedOnce) {
        gatedOnce = true;
        tutorBatchEntered();
        await tutorBatchGate;
      }
      return db.batch(stmts);
    },
  };

  const inFlightTutor = raceApp.request('/api/attempts/tutor-check', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2' },
    body: JSON.stringify({ examId: 'ex_priv__gt_priv_1', generatedTestId: 'gt_priv_1', questionId: 'pq0', selectedAnswer: 'B' }),
  }, { ...envFor(db), DB: raceDb });
  await tutorBatchReady;

  const raceDel = await raceApp.request('/api/users/account', { method: 'DELETE' }, envFor(db));
  assert.equal(raceDel.status, 200);
  releaseTutorBatch();

  const raceTutorRes = await inFlightTutor;
  assert.equal(raceTutorRes.status, 409);
  const raceTutorBody = (await raceTutorRes.json()) as any;
  assert.equal(raceTutorBody.code, 'ACCOUNT_DELETED');
  assert.equal(raceTutorBody.data, undefined);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM users WHERE id = ?').get(raceUid)!.n, 0);
  assert.equal(
    db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(raceUid)!.n,
    0,
    'In-flight tutor-check must never recreate tutor_assistance_records after account deletion'
  );

  // R0: Post-deletion stale request with missing users row (worker_student or Firebase) MUST fail closed
  const postDelTutorRes = await raceApp.request('/api/attempts/tutor-check', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2' },
    body: JSON.stringify({ examId: 'ex_priv__gt_priv_1', generatedTestId: 'gt_priv_1', questionId: 'pq0', selectedAnswer: 'B' }),
  }, envFor(db));
  assert.equal(postDelTutorRes.status, 409);
  const postDelTutorBody = (await postDelTutorRes.json()) as any;
  assert.equal(postDelTutorBody.code, 'ACCOUNT_DELETED');
  assert.equal(postDelTutorBody.data, undefined);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(raceUid)!.n, 0);

  // Reverse interleaving: in-flight tutor-check commits FIRST, DELETE follows -> zero rows remain
  const race2Uid = 'stu_race_8';
  db.sqlite
    .prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)')
    .run(race2Uid, `${race2Uid}@eve.test`, 'Race2', now - 5000, now - 5000);
  const race2App = makeUserApp({ uid: race2Uid });
  assert.equal(
    (await race2App.request('/api/attempts/tutor-check', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2' },
      body: JSON.stringify({ examId: 'ex_priv__gt_priv_1', generatedTestId: 'gt_priv_1', questionId: 'pq0', selectedAnswer: 'B' }),
    }, envFor(db))).status,
    200
  );
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(race2Uid)!.n, 1);
  assert.equal((await race2App.request('/api/users/account', { method: 'DELETE' }, envFor(db))).status, 200);
  assert.equal(db.sqlite.prepare('SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = ?').get(race2Uid)!.n, 0);

  db.sqlite.close();
});

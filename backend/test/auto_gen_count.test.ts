import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync, readdirSync } from 'node:fs';
import { Hono } from 'hono';
import { examRoutes } from '../src/routes/exams';
import { handleScheduledTestGeneration } from '../src/cron/scheduledTestGeneration';

class LocalD1 {
  sqlite = new DatabaseSync(':memory:');
  constructor() {
    this.sqlite.exec('PRAGMA foreign_keys = ON');
    for (const name of readdirSync(new URL('../migrations/', import.meta.url)).filter((x) => x.endsWith('.sql')).sort()) {
      this.sqlite.exec(readFileSync(new URL(`../migrations/${name}`, import.meta.url), 'utf8'));
    }
    this.sqlite.exec("INSERT INTO admins (email, created_at) VALUES ('owner@eve.test', 1000)");
  }
  prepare(sql: string) {
    const db = this;
    return {
      params: [] as any[],
      bind(...args: any[]) {
        this.params = args;
        return this;
      },
      async first() {
        return db.sqlite.prepare(sql).get(...this.params) ?? null;
      },
      async all() {
        return { results: db.sqlite.prepare(sql).all(...this.params), success: true };
      },
      async run() {
        return this.execute();
      },
      execute() {
        const result = db.sqlite.prepare(sql).run(...this.params);
        return { success: true, meta: { changes: Number(result.changes) } };
      },
    };
  }
  async batch(statements: any[]) {
    this.sqlite.exec('BEGIN');
    try {
      const out = [];
      for (const s of statements) out.push(s.execute());
      this.sqlite.exec('COMMIT');
      return out;
    } catch (e) {
      this.sqlite.exec('ROLLBACK');
      throw e;
    }
  }
}

function buildApp(db: LocalD1, isAdmin = true) {
  const app = new Hono();
  app.use('*', async (c, next) => {
    c.env = { DB: db, OWNER_EMAILS: 'owner@eve.test' } as any;
    c.set('user', { uid: 'u1', email: isAdmin ? 'owner@eve.test' : 'stu@eve.test', displayName: 'User', isAdmin });
    await next();
  });
  app.route('/api/exams', examRoutes as any);
  return app;
}

const makeQuestions = (prefix: string) => [
  { questionText: `${prefix} Q1`, optionA: 'A', optionB: 'B', optionC: 'C', optionD: 'D', correctAnswer: 'A', explanation: 'Exp 1' },
  { questionText: `${prefix} Q2`, optionA: 'A', optionB: 'B', optionC: 'C', optionD: 'D', correctAnswer: 'B', explanation: 'Exp 2' },
];

test('POST/PUT/GET /api/exams validate, persist, and return autoGenCount (1..10)', async () => {
  const db = new LocalD1();
  const app = buildApp(db, true);

  const badCreate = await app.request('http://localhost/api/exams', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ examName: 'Bad Exam', autoGenCount: 11 }),
  });
  assert.equal(badCreate.status, 400);

  const createRes = await app.request('http://localhost/api/exams', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ examName: 'UPSC GS', questionCount: 2, testNumber: 'Test 5', autoGenCount: 3 }),
  });
  assert.equal(createRes.status, 201);
  const created = await createRes.json();
  assert.equal(created.data.autoGenCount, 3);
  const examId = created.data.id;

  const badUpdate = await app.request(`http://localhost/api/exams/${examId}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ autoGenCount: 0 }),
  });
  assert.equal(badUpdate.status, 400);

  const okUpdate = await app.request(`http://localhost/api/exams/${examId}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ autoGenCount: 4 }),
  });
  assert.equal(okUpdate.status, 200);

  const listJson = await (await app.request('http://localhost/api/exams')).json();
  assert.equal(listJson.data[0].autoGenCount, 4);
  db.sqlite.close();
});

test('handleScheduledTestGeneration generates auto_gen_count sequential tests and isolates per-test failure', async () => {
  const db = new LocalD1();
  db.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, auto_generation_enabled, auto_gen_time, auto_gen_count)
       VALUES ('ex-seq', 'SSC CGL', 'SSC', 30, 2, 'Test 5', 1, '00:00', 3)`
    )
    .run();

  let callIdx = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    callIdx++;
    return new Response(
      JSON.stringify({
        candidates: [{ content: { parts: [{ text: JSON.stringify(makeQuestions(`Run${callIdx}`)) }] } }],
      }),
      { status: 200 }
    );
  };

  try {
    await handleScheduledTestGeneration(
      {} as any,
      {
        DB: db as any,
        GEMINI_API_KEY: 'test-key',
        GEMINI_MODEL: 'test-model',
        GEMINI_FALLBACK_MODELS: 'test-model',
        FIREBASE_PROJECT_ID: 'test-proj',
      } as any,
      {} as any
    );
  } finally {
    globalThis.fetch = originalFetch;
  }

  const rows = db.sqlite
    .prepare("SELECT test_number, title FROM generated_tests WHERE exam_id = 'ex-seq' ORDER BY generated_at ASC")
    .all() as Array<{ test_number: string; title: string }>;
  assert.equal(rows.length, 3);
  assert.deepEqual(rows.map((r) => r.test_number), ['Test 5', 'Test 6', 'Test 7']);

  const jobs = db.sqlite
    .prepare("SELECT request_key, status FROM generation_jobs WHERE exam_id = 'ex-seq' ORDER BY request_key ASC")
    .all() as Array<{ request_key: string; status: string }>;
  assert.equal(jobs.length, 3);
  assert.ok(jobs[0].request_key.endsWith(':1'));
  assert.ok(jobs[1].request_key.endsWith(':2'));
  assert.ok(jobs[2].request_key.endsWith(':3'));

  // Failure on test #3 leaves tests #1 and #2 safely persisted
  const db2 = new LocalD1();
  db2.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, auto_generation_enabled, auto_gen_time, auto_gen_count)
       VALUES ('ex-partial', 'CDS', 'Defence', 30, 2, 'Test 1', 1, '00:00', 3)`
    )
    .run();

  let partialIdx = 0;
  globalThis.fetch = async () => {
    partialIdx++;
    if (partialIdx >= 3) {
      return new Response('Provider error', { status: 500 });
    }
    return new Response(
      JSON.stringify({
        candidates: [{ content: { parts: [{ text: JSON.stringify(makeQuestions(`Partial${partialIdx}`)) }] } }],
      }),
      { status: 200 }
    );
  };

  try {
    await handleScheduledTestGeneration(
      {} as any,
      {
        DB: db2 as any,
        GEMINI_API_KEY: 'test-key',
        GEMINI_MODEL: 'test-model',
        GEMINI_FALLBACK_MODELS: 'test-model',
        FIREBASE_PROJECT_ID: 'test-proj',
      } as any,
      {} as any
    );
  } finally {
    globalThis.fetch = originalFetch;
  }

  const partialRows = db2.sqlite
    .prepare("SELECT test_number FROM generated_tests WHERE exam_id = 'ex-partial' ORDER BY generated_at ASC")
    .all() as Array<{ test_number: string }>;
  assert.equal(partialRows.length, 2);
  assert.deepEqual(partialRows.map((r) => r.test_number), ['Test 1', 'Test 2']);

  const examRow = db2.sqlite.prepare("SELECT generating_lock_until FROM exams WHERE id = 'ex-partial'").get() as { generating_lock_until: number };
  assert.equal(examRow.generating_lock_until, 0);

  db.sqlite.close();
  db2.sqlite.close();
});

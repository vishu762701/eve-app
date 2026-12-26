import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync, readdirSync } from 'node:fs';
import { Hono } from 'hono';
import {
  EXAM_MIN_QUESTIONS,
  EXAM_MAX_QUESTIONS,
  normalizeExamBlueprint,
  parseExplicitQuestionCount,
} from '../src/util/questionValidation';
import {
  attemptRoutes,
  buildChunkedJsonPayloads,
  MAX_D1_BOUND_UTF8_BYTES,
  measureWorstCaseSubmitBoundBytes,
  utf8ByteLength,
} from '../src/routes/attempts';
import { examRoutes } from '../src/routes/exams';
import { generatedTestRoutes } from '../src/routes/generatedTests';
import { syncRoutes } from '../src/routes/sync';
import {
  resolveEffectiveMarkingRulesWithStatus,
  resolveEffectiveTestDuration,
  resolveHistoricalAttemptBreakdown,
} from '../src/util/examScoring';
import { operationMonitor } from '../src/middleware/operationMonitor';

class LocalD1 {
  sqlite = new DatabaseSync(':memory:');
  failPattern = '';
  queryCount = 0;
  batchTail: Promise<void> = Promise.resolve();

  constructor() {
    this.sqlite.exec('PRAGMA foreign_keys = ON');
    for (const name of readdirSync(new URL('../migrations/', import.meta.url))
      .filter((x) => x.endsWith('.sql'))
      .sort()) {
      this.sqlite.exec(readFileSync(new URL(`../migrations/${name}`, import.meta.url), 'utf8'));
    }
    this.sqlite.exec(
      "INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('uid_a', 'a@eve.test', 'Alice', 1, 1)"
    );
    this.sqlite.exec(
      "INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('uid_b', 'b@eve.test', 'Bob', 1, 1)"
    );
    this.sqlite.exec(
      "INSERT INTO admins (email, created_at) VALUES ('admin@eve.test', 1)"
    );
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
        await db.batchTail;
        db.queryCount++;
        return db.sqlite.prepare(sql).get(...this.params) ?? null;
      },
      async all() {
        await db.batchTail;
        db.queryCount++;
        return { results: db.sqlite.prepare(sql).all(...this.params), success: true };
      },
      async run() {
        await db.batchTail;
        return this.execute();
      },
      execute() {
        db.queryCount++;
        if (db.failPattern && sql.includes(db.failPattern)) {
          throw new Error('Injected D1 failure');
        }
        const res = db.sqlite.prepare(sql).run(...this.params);
        return { success: true, meta: { changes: Number(res.changes) } };
      },
    };
  }

  async batch(statements: any[]) {
    const prev = this.batchTail;
    let unlock!: () => void;
    this.batchTail = new Promise<void>((r) => {
      unlock = r;
    });
    await prev;
    this.sqlite.exec('BEGIN');
    try {
      const out = [];
      for (const s of statements) out.push(s.execute());
      this.sqlite.exec('COMMIT');
      return out;
    } catch (e) {
      this.sqlite.exec('ROLLBACK');
      throw e;
    } finally {
      unlock();
    }
  }

  count(table: string): number {
    return Number((this.sqlite.prepare(`SELECT COUNT(*) AS n FROM ${table}`).get() as any).n);
  }
}

function makeHarness(db: LocalD1) {
  const app = new Hono();
  app.use('*', operationMonitor);
  app.use('*', async (c, next) => {
    const uid = c.req.header('X-Test-Uid') || 'uid_a';
    const isAdmin = c.req.header('X-Test-Admin') === '1';
    c.set('user' as any, {
      uid,
      email: isAdmin ? 'admin@eve.test' : uid === 'uid_b' ? 'b@eve.test' : 'a@eve.test',
      displayName: uid === 'uid_b' ? 'Bob' : 'Alice',
      isAdmin,
      role: isAdmin ? 'owner' : 'student',
      permissions: isAdmin ? ['manage_exams', 'manage_generated_tests'] : [],
    });
    await next();
  });
  app.route('/api/attempts', attemptRoutes as any);
  app.route('/api/exams', examRoutes as any);
  app.route('/api/generated-tests', generatedTestRoutes as any);
  app.onError((_e, c) => c.json({ success: false, error: 'Database operation failed' }, 500));

  return async (
    path: string,
    body?: any,
    opts?: { uid?: string; admin?: boolean; clientVersion?: string; method?: string }
  ) => {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      'X-Test-Uid': opts?.uid || 'uid_a',
    };
    if (opts?.admin) headers['X-Test-Admin'] = '1';
    if (opts?.clientVersion !== '') headers['X-Eve-Client'] = opts?.clientVersion || '2';
    return app.request(
      path,
      { method: opts?.method || (body !== undefined ? 'POST' : 'GET'), headers, body: body !== undefined ? JSON.stringify(body) : undefined },
      { DB: db, FIREBASE_PROJECT_ID: 'test-project', OWNER_EMAILS: 'admin@eve.test' } as any
    );
  };
}

function makeBilingualQuestion(i: number) {
  return {
    questionText: `English question number ${i}: What is the capital value for item ${i}?`,
    questionTextHi: `हिंदी प्रश्न संख्या ${i}: मद ${i} के लिए सही उत्तर क्या है?`,
    optionA: `Alpha ${i}`,
    optionB: `Beta ${i}`,
    optionC: `Gamma ${i}`,
    optionD: `Delta ${i}`,
    optionAHi: `अल्फा ${i}`,
    optionBHi: `बीटा ${i}`,
    optionCHi: `गामा ${i}`,
    optionDHi: `डेल्टा ${i}`,
    correctAnswer: 'B',
    explanation: `Because Beta ${i} is the verified answer.`,
    explanationHi: `क्योंकि बीटा ${i} सही उत्तर है।`,
    topic: `Topic ${i % 5}`,
  };
}

function seedGeneratedExam(
  db: LocalD1,
  examId: string,
  testId: string,
  count: number,
  options?: { timeLimitMinutes?: number; negText?: string; negVal?: number; markingRules?: any }
) {
  const markingJson = options?.markingRules ? JSON.stringify(options.markingRules) : '{}';
  db.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, negative_marking_text, negative_marking_value, marking_rules_json)
       VALUES (?, ?, 'General', ?, ?, ?, ?, ?)`
    )
    .run(
      examId,
      `Exam ${examId}`,
      options?.timeLimitMinutes ?? 120,
      count,
      options?.negText ?? '0',
      options?.negVal ?? 0,
      markingJson
    );
  const questions = Array.from({ length: count }, (_, i) => makeBilingualQuestion(i));
  const qJson = JSON.stringify(questions);
  db.sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, marking_rules_json)
       VALUES (?, ?, ?, 'Test 1', 'Mock Test', ?, 'published', ?, ?, ?)`
    )
    .run(testId, examId, `Exam ${examId}`, Date.now(), count, qJson, markingJson);
  return { attemptKey: `${examId}__${testId}`, payloadBytes: Buffer.byteLength(qJson, 'utf8') };
}

test('R1a: central 1..500 bounds and strict blueprint validation reject invalid explicit counts', () => {
  assert.equal(EXAM_MIN_QUESTIONS, 1);
  assert.equal(EXAM_MAX_QUESTIONS, 500);

  // Absent defaults use fallback
  assert.equal(parseExplicitQuestionCount(undefined, 100), 100);
  assert.equal(parseExplicitQuestionCount(null, 100), 100);
  assert.equal(parseExplicitQuestionCount('', 100), 100);

  // Valid boundary values (including 199/200/201, 249/250/251, 299/300/301, 499/500)
  for (const n of [1, 199, 200, 201, 249, 250, 251, 299, 300, 301, 499, 500]) {
    assert.equal(parseExplicitQuestionCount(n, 100), n);
    const bp = normalizeExamBlueprint({ examName: `Exam ${n}`, questionCount: n });
    assert.ok(bp, `blueprint must accept ${n}`);
    assert.equal(bp.questionCount, n);
  }

  // Invalid explicit values must NEVER silently fall back to 100
  for (const bad of [0, -1, 1.5, '100.5', '50abc', 501, 1000, Number.NaN, Number.POSITIVE_INFINITY, true, {}, []]) {
    assert.equal(parseExplicitQuestionCount(bad, 100), null, `must reject ${String(bad)}`);
    assert.equal(
      normalizeExamBlueprint({ examName: 'Bad Exam', questionCount: bad }),
      null,
      `blueprint must reject explicit invalid ${String(bad)}`
    );
  }

  // Invalid sub-exam explicit count rejects whole blueprint
  assert.equal(
    normalizeExamBlueprint({
      examName: 'Parent',
      questionCount: 100,
      subExams: [{ examName: 'Sub Too Large', questionCount: 501 }],
    }),
    null
  );
  assert.ok(
    normalizeExamBlueprint({
      examName: 'Parent',
      questionCount: 250,
      subExams: [{ examName: 'Sub Inherit' }],
    })?.subExams[0].questionCount === 250
  );
});

test('R1a: eligible 1, 299, 300, 301, 499, 500 bilingual papers start and submit cleanly within D1 limits', async () => {
  for (const count of [1, 299, 300, 301, 499, 500]) {
    const db = new LocalD1();
    const req = makeHarness(db);
    const { attemptKey, payloadBytes } = seedGeneratedExam(db, `ex_${count}`, `gt_${count}`, count);
    // D1 official row/string max is 2,000,000 bytes (https://developers.cloudflare.com/d1/platform/limits/)
    assert.ok(payloadBytes < 2_000_000, `bilingual ${count}q payload (${payloadBytes}B) must stay below D1 2MB limit`);

    const startRes = await req('/api/attempts/start', { examId: attemptKey });
    assert.equal(startRes.status, 200);
    const startJson = (await startRes.json()) as any;
    assert.equal(startJson.data.questions.length, count);
    assert.equal(startJson.data.questions[0].correctAnswer, '');

    const answers = startJson.data.questions.map((q: any, idx: number) => ({
      questionId: q.id,
      number: idx + 1,
      selected: idx % 2 === 0 ? 'B' : '',
      timeTakenSeconds: 1,
    }));
    const submitBodyBytes = Buffer.byteLength(JSON.stringify(answers), 'utf8');
    assert.ok(submitBodyBytes < 2_000_000, `submit payload for ${count}q must stay below D1 2MB limit`);

    const submitRes = await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: startJson.data.clientAttemptId,
      expectedUid: 'uid_a',
      answers,
    });
    assert.equal(submitRes.status, 200, `submit must succeed for ${count}q`);
    const submitJson = (await submitRes.json()) as any;
    assert.equal(submitJson.data.total, count);
    const expectedCorrect = Math.ceil(count / 2);
    assert.equal(submitJson.data.correct, expectedCorrect);
    assert.equal(submitJson.data.wrong, 0);
    assert.equal(submitJson.data.unattempted, count - expectedCorrect);
    assert.equal(submitJson.data.score, expectedCorrect);
  }
});

test('R1a: 501 answers rejected; 500 loaded with 200 answered scores against 500; invalid/duplicate/foreign/option rejected', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_500', 'gt_500', 500);
  const start = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
  assert.equal(start.questions.length, 500);

  // 501 answers -> 400
  const tooMany = Array.from({ length: 501 }, (_, i) => ({ questionId: `gt_500_${i}`, selected: 'B' }));
  assert.equal(
    (await req('/api/attempts/submit', { examId: attemptKey, clientAttemptId: start.clientAttemptId, answers: tooMany })).status,
    400
  );

  // Duplicate ID -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [
        { questionId: 'gt_500_0', selected: 'B' },
        { questionId: 'gt_500_0', selected: 'A' },
      ],
    })).status,
    400
  );

  // Foreign ID -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [{ questionId: 'foreign_999', selected: 'B' }],
    })).status,
    400
  );

  // Malformed entry & non-string option -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [null],
    })).status,
    400
  );
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [{ questionId: 'gt_500_0', selected: ['B'] }],
    })).status,
    400
  );

  // Option E when OMR disabled -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [{ questionId: 'gt_500_0', selected: 'E' }],
    })).status,
    400
  );

  // 500 loaded, 200 answered -> total MUST be 500 (NOT 200)
  const partial200 = start.questions.slice(0, 200).map((q: any) => ({ questionId: q.id, selected: 'B' }));
  const res200 = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    answers: partial200,
  });
  assert.equal(res200.status, 200);
  const d200 = ((await res200.json()) as any).data;
  assert.equal(d200.total, 500);
  assert.equal(d200.correct, 200);
  assert.equal(d200.unattempted, 300);
  assert.equal(d200.score, 200);
});

test('R1a: ordinary bank enforces configured question_count limit and rejects undersized banks without mutating active snapshots', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  // Oversized bank: 250 questions in bank, configured 100
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_bank', 'Bank Exam', 'General', 60, 100)")
    .run();
  const insQ = db.sqlite.prepare(
    `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic, is_pyq)
     VALUES (?, ?, ?, 'a', 'b', 'c', 'd', 'B', 'exp', 'topic', 0)`
  );
  for (let i = 0; i < 250; i++) {
    insQ.run(`bq_${i}`, 'ex_bank', `Bank Q ${i}`);
  }
  const s1 = ((await (await req('/api/attempts/start', { examId: 'ex_bank' })).json()) as any).data;
  assert.equal(s1.questions.length, 100);

  // Delete all bank questions AFTER start -> frozen snapshot MUST remain intact!
  db.sqlite.prepare("DELETE FROM questions WHERE exam_id = 'ex_bank'").run();
  const resumed = ((await (await req('/api/attempts/start', { examId: 'ex_bank' })).json()) as any).data;
  assert.equal(resumed.questions.length, 100);
  const submitRes = await req('/api/attempts/submit', {
    examId: 'ex_bank',
    clientAttemptId: s1.clientAttemptId,
    answers: [{ questionId: s1.questions[0].id, selected: 'B' }],
  });
  assert.equal(submitRes.status, 200);
  assert.equal(((await submitRes.json()) as any).data.total, 100);

  // Undersized bank: 5 questions in bank, configured 20 -> explicit 409
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_small', 'Small Bank', 'General', 30, 20)")
    .run();
  for (let i = 0; i < 5; i++) {
    insQ.run(`sq_${i}`, 'ex_small', `Small Q ${i}`);
  }
  const smallRes = await req('/api/attempts/start', { examId: 'ex_small' });
  assert.equal(smallRes.status, 409);
  assert.equal(((await smallRes.json()) as any).code, 'INSUFFICIENT_BANK_QUESTIONS');
});

test('R1a: OMR option E, negative marking, zero score, and atomic rollback on D1 failure', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_omr', 'gt_omr', 4, {
    negText: '1/4',
    negVal: 0.25,
    markingRules: {
      totalMarks: 4,
      questionCount: 4,
      marksPerQuestionNum: 1,
      marksPerQuestionDen: 1,
      wrongPenaltyNum: 1,
      wrongPenaltyDen: 4,
      wrongPenaltyText: '1/4',
      omrFifthOptionEnabled: true,
      explicitEPenaltyNum: 0,
      explicitEPenaltyDen: 1,
      explicitEPenaltyText: '0',
      blankPenaltyNum: 0,
      blankPenaltyDen: 1,
      blankPenaltyText: '0',
      disqualifyBlankPct: 100,
      extraMinutesForE: 10,
    },
  });
  const s = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
  assert.equal(s.omrFifthOptionEnabled, true);

  // Inject mid-batch failure -> zero partial write
  db.failPattern = 'INSERT INTO overall_leaderboard';
  const failRes = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: s.clientAttemptId,
    answers: [{ questionId: 'gt_omr_0', selected: 'E' }],
  });
  assert.equal(failRes.status, 500);
  assert.equal(db.count('attempts'), 0);
  assert.equal(db.count('attempt_answers'), 0);
  assert.equal(db.count('leaderboard'), 0);
  db.failPattern = '';

  // Clear failure: submit all E (score === 0, valid!)
  const okRes = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: s.clientAttemptId,
    answers: [
      { questionId: 'gt_omr_0', selected: 'E' },
      { questionId: 'gt_omr_1', selected: 'E' },
      { questionId: 'gt_omr_2', selected: 'E' },
      { questionId: 'gt_omr_3', selected: 'E' },
    ],
  });
  assert.equal(okRes.status, 200);
  const okData = ((await okRes.json()) as any).data;
  assert.equal(okData.score, 0);
  assert.equal(okData.explicitECount, 4);
  assert.equal(okData.wrong, 0);
  assert.equal(okData.unattempted, 4);
});

test('R1b/R1c: expectedUid check, idempotent replay returns authoritative result, reused ID conflict returns 409', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_idem', 'gt_idem', 3);
  const s = ((await (await req('/api/attempts/start', { examId: attemptKey }, { uid: 'uid_a' })).json()) as any).data;

  // Non-string expectedUid -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: s.clientAttemptId,
      expectedUid: 123,
      answers: [{ questionId: 'gt_idem_0', selected: 'B' }],
    }, { uid: 'uid_a' })).status,
    400
  );

  // Wrong expectedUid -> 403
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: s.clientAttemptId,
      expectedUid: 'uid_a',
      answers: [{ questionId: 'gt_idem_0', selected: 'B' }],
    }, { uid: 'uid_b' })).status,
    403
  );

  // Missing clientAttemptId with X-Eve-Client: 2 -> 400
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: attemptKey,
      answers: [{ questionId: 'gt_idem_0', selected: 'B' }],
    }, { uid: 'uid_a' })).status,
    400
  );

  // First valid submit by A
  const payload = {
    examId: attemptKey,
    clientAttemptId: s.clientAttemptId,
    expectedUid: 'uid_a',
    answers: [
      { questionId: 'gt_idem_0', selected: 'B' },
      { questionId: 'gt_idem_1', selected: 'A' },
      { questionId: 'gt_idem_2', selected: '' },
    ],
  };
  const first = ((await (await req('/api/attempts/submit', payload, { uid: 'uid_a' })).json()) as any).data;
  assert.equal(first.score, 1);

  // User B replaying A's clientAttemptId WITHOUT expectedUid -> 409 (no cross-account leak!)
  const bReplay = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: s.clientAttemptId,
    answers: [{ questionId: 'gt_idem_0', selected: 'B' }],
  }, { uid: 'uid_b' });
  assert.equal(bReplay.status, 409);

  // Exact replay by A (lost response recovery) -> 200 with full authoritative breakdown, still 1 attempt!
  const replayRes = await req('/api/attempts/submit', payload, { uid: 'uid_a' });
  assert.equal(replayRes.status, 200);
  const replay = ((await replayRes.json()) as any).data;
  assert.equal(replay.attemptId, first.attemptId);
  assert.equal(replay.replayed, true);
  assert.equal(replay.score, 1);
  assert.equal(replay.maxScore, 3);
  assert.equal(replay.positiveTotal, 1);
  assert.equal(db.count('attempts'), 1);
  assert.equal((db.sqlite.prepare('SELECT tests_taken FROM overall_leaderboard WHERE user_id = ?').get('uid_a') as any).tests_taken, 1);

  // Conflicting payload under reused clientAttemptId -> 409, original authoritative result preserved!
  const conflictRes = await req('/api/attempts/submit', {
    ...payload,
    answers: [
      { questionId: 'gt_idem_0', selected: 'B' },
      { questionId: 'gt_idem_1', selected: 'B' },
      { questionId: 'gt_idem_2', selected: 'B' },
    ],
  }, { uid: 'uid_a' });
  assert.equal(conflictRes.status, 409);
  assert.equal(((await conflictRes.json()) as any).code, 'ATTEMPT_PAYLOAD_CONFLICT');
  assert.equal((db.sqlite.prepare('SELECT score FROM attempts WHERE id = ?').get(first.attemptId) as any).score, 1);
});

test('R2: server enforces explicit zero remaining and +59/+60/+61s grace boundaries', async () => {
  for (const [overSec, expectedCounted] of [
    [59, 1],
    [60, 1],
    [61, 0],
  ] as const) {
    const db = new LocalD1();
    const req = makeHarness(db);
    const { attemptKey } = seedGeneratedExam(db, `ex_t_${overSec}`, `gt_t_${overSec}`, 2, { timeLimitMinutes: 1 });
    const start = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;

    // Move session start back to limit + overSec seconds ago
    const expiredAnchor = Date.now() - (60 + overSec) * 1000;
    db.sqlite
      .prepare('UPDATE attempt_sessions SET started_at = ?, last_resumed_at = ?, accumulated_active_seconds = 0 WHERE user_id = ? AND exam_key = ?')
      .run(expiredAnchor, expiredAnchor, 'uid_a', attemptKey);

    // /start must report explicit remainingSeconds === 0
    const checkStart = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
    assert.equal(checkStart.remainingSeconds, 0);

    const sub = ((await (await req('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      answers: [{ questionId: `gt_t_${overSec}_0`, selected: 'B' }],
    })).json()) as any).data;
    assert.equal(sub.correct, 1);
    assert.equal(sub.counted, expectedCounted, `elapsed limit+${overSec}s must have counted=${expectedCounted}`);
    assert.equal(db.count('leaderboard'), expectedCounted);
  }
});

test('Dot D: exams.ts create, sub-exam, and update reject invalid explicit questionCount and preserve absent defaults', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  // Invalid explicit counts must return 400 (never silently coerced to 20 or 1!)
  for (const bad of [0, -5, 1.5, 501, true, false, [10], '50abc']) {
    const res = await req('/api/exams', {
      examName: 'Bad Create Exam',
      timeLimitMinutes: 30,
      questionCount: bad,
    }, { admin: true });
    assert.equal(res.status, 400, `POST /api/exams must reject questionCount=${JSON.stringify(bad)}`);
  }

  // Absent questionCount (and empty string) defaults cleanly to 20
  const createdRes = await req('/api/exams', {
    examName: 'Default Count Exam',
    timeLimitMinutes: 30,
  }, { admin: true });
  assert.equal(createdRes.status, 201);
  const created = ((await createdRes.json()) as any).data;
  assert.equal(created.questionCount, 20);

  // Sub-exam invalid explicit count rejected
  const badSubRes = await req('/api/exams', {
    examName: 'Bundle Parent',
    timeLimitMinutes: 60,
    questionCount: 50,
    subExams: [{ examName: 'Sub Bad', questionCount: true }],
  }, { admin: true });
  assert.equal(badSubRes.status, 400);

  // Update rejects invalid explicit questionCount
  for (const bad of [0, -1, 2.5, 501, true, [25]]) {
    const updRes = await req(`/api/exams/${created.id}`, {
      questionCount: bad,
    }, { admin: true, method: 'PUT' });
    assert.equal(updRes.status, 400, `PUT /api/exams/:id must reject questionCount=${JSON.stringify(bad)}`);
  }

  // Valid update to 500 succeeds
  const okUpd = await req(`/api/exams/${created.id}`, { questionCount: 500 }, { admin: true, method: 'PUT' });
  assert.equal(okUpd.status, 200);
  const row = db.sqlite.prepare('SELECT question_count FROM exams WHERE id = ?').get(created.id) as any;
  assert.equal(row.question_count, 500);
});

test('Dot D: /start rejects generated 501 and invalid exam question_count instead of falling back to 500', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  // Generated test with 501 questions -> 409
  const { attemptKey } = seedGeneratedExam(db, 'ex_gen501', 'gt_gen501', 501);
  const res501 = await req('/api/attempts/start', { examId: attemptKey });
  assert.equal(res501.status, 409);

  // Ordinary exam with corrupted question_count=0 -> 409 INVALID_EXAM_QUESTION_COUNT (NOT silent LIMIT 500)
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_badcnt', 'Bad Count', 'General', 30, 0)")
    .run();
  db.sqlite
    .prepare("INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, is_pyq) VALUES ('q_bc_0', 'ex_badcnt', 'Q', 'A', 'B', 'C', 'D', 'B', 0)")
    .run();
  const badCfgRes = await req('/api/attempts/start', { examId: 'ex_badcnt' });
  assert.equal(badCfgRes.status, 409);
  assert.equal(((await badCfgRes.json()) as any).code, 'INVALID_EXAM_QUESTION_COUNT');
});

test('Dot D: snapshot-less legacy session with ambiguous oversized bank fails explicitly with 409 SESSION_SNAPSHOT_MISSING', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_legacy_snap', 'Legacy Bank', 'General', 30, 2)")
    .run();
  const insQ = db.sqlite.prepare(
    "INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, is_pyq) VALUES (?, 'ex_legacy_snap', ?, 'A', 'B', 'C', 'D', 'B', 0)"
  );
  for (let i = 0; i < 5; i++) insQ.run(`lq_${i}`, `Legacy Q ${i}`);

  const now = Date.now();
  db.sqlite
    .prepare(
      "INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at, questions_json, negative_marking_value, session_instance_id) VALUES ('uid_a_ex_legacy_snap', 'uid_a', 'ex_legacy_snap', ?, 1800, 0, 'RUNNING', ?, '[]', 0, 'inst_legacy')"
    )
    .run(now, now);

  const res = await req('/api/attempts/submit', {
    examId: 'ex_legacy_snap',
    clientAttemptId: 'inst_legacy',
    sessionInstanceId: 'inst_legacy',
    answers: [{ questionId: 'lq_0', selected: 'B' }],
  });
  assert.equal(res.status, 409);
  assert.equal(((await res.json()) as any).code, 'SESSION_SNAPSHOT_MISSING');
  assert.equal(db.count('attempts'), 0);
});

test('Dot D: empty replay after non-blank stored answers returns 409; omitted blank matches; stale session instance rejected', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_strict_idem', 'gt_strict_idem', 2);
  const start = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;

  // Submit Q0='B', Q1='' (blank)
  const firstRes = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: start.clientAttemptId,
    answers: [
      { questionId: 'gt_strict_idem_0', selected: 'B' },
      { questionId: 'gt_strict_idem_1', selected: '' },
    ],
  });
  assert.equal(firstRes.status, 200);
  const first = ((await firstRes.json()) as any).data;

  // Empty answers replay after non-blank stored answers -> 409 ATTEMPT_PAYLOAD_CONFLICT
  const emptyConflict = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    answers: [],
  });
  assert.equal(emptyConflict.status, 409);
  assert.equal(((await emptyConflict.json()) as any).code, 'ATTEMPT_PAYLOAD_CONFLICT');

  // Omitting blank Q1 while keeping non-blank Q0='B' -> 200 idempotent replay
  const omittedBlankOk = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    answers: [{ questionId: 'gt_strict_idem_0', selected: 'B' }],
  });
  assert.equal(omittedBlankOk.status, 200);
  assert.equal(((await omittedBlankOk.json()) as any).data.attemptId, first.attemptId);

  // Delayed old submission arriving when a NEWER session_instance_id is active -> 409 SESSION_INSTANCE_MISMATCH
  const { attemptKey: key2 } = seedGeneratedExam(db, 'ex_inst_guard', 'gt_inst_guard', 2);
  const sNew = ((await (await req('/api/attempts/start', { examId: key2 })).json()) as any).data;
  const staleRes = await req('/api/attempts/submit', {
    examId: key2,
    clientAttemptId: 'old_cid_never_saved',
    sessionInstanceId: 'old_superseded_instance',
    answers: [{ questionId: 'gt_inst_guard_0', selected: 'B' }],
  });
  assert.equal(staleRes.status, 409);
  assert.equal(((await staleRes.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  const activeAfter = db.sqlite
    .prepare('SELECT session_instance_id FROM attempt_sessions WHERE user_id = ? AND exam_key = ?')
    .get('uid_a', key2) as any;
  assert.equal(activeAfter.session_instance_id, sNew.clientAttemptId, 'newer session MUST remain untouched');
});

test('Dot D: true simultaneous duplicate submits yield exactly 1 attempt, 1 leaderboard, and 1 analytics increment', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_race', 'gt_race', 3);
  const start = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
  const payload = {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: start.clientAttemptId,
    answers: [
      { questionId: 'gt_race_0', selected: 'B' },
      { questionId: 'gt_race_1', selected: 'B' },
      { questionId: 'gt_race_2', selected: 'B' },
    ],
  };

  const [r1, r2, r3] = await Promise.all([
    req('/api/attempts/submit', payload),
    req('/api/attempts/submit', payload),
    req('/api/attempts/submit', payload),
  ]);
  assert.equal(r1.status, 200);
  assert.equal(r2.status, 200);
  assert.equal(r3.status, 200);
  const [j1, j2, j3] = (await Promise.all([r1.json(), r2.json(), r3.json()])) as any[];
  assert.equal(j1.data.attemptId, j2.data.attemptId);
  assert.equal(j2.data.attemptId, j3.data.attemptId);
  assert.equal(db.count('attempts'), 1);
  assert.equal(db.count('leaderboard'), 1);
  const overall = db.sqlite.prepare('SELECT tests_taken FROM overall_leaderboard WHERE user_id = ?').get('uid_a') as any;
  assert.equal(overall.tests_taken, 1);
  const examStats = db.sqlite.prepare('SELECT attempt_count FROM admin_analytics_exams WHERE exam_id = ?').get(attemptKey) as any;
  assert.equal(examStats.attempt_count, 1);
});

test('Dot E: realistic maximal bilingual 500-question expanded D1 bound values stay under official 2MB ceiling and oversized paper rejected cleanly', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  // Measure realistic heavy bilingual 500-Q paper (Devanagari UTF-8 is 3 bytes/char!)
  const heavyQuestions = Array.from({ length: 500 }, (_, i) => ({
    questionText: `English Q${i}: Evaluate the constitutional, historical, and economic implications of policy ${i} across federal states with quantitative comparisons.`,
    questionTextHi: `हिंदी प्रश्न ${i}: नीति ${i} के संवैधानिक, ऐतिहासिक और आर्थिक प्रभावों का विश्लेषण कीजिए।`,
    optionA: `Option Alpha detailed text ${i}`,
    optionB: `Option Beta detailed text ${i}`,
    optionC: `Option Gamma detailed text ${i}`,
    optionD: `Option Delta detailed text ${i}`,
    optionAHi: `विकल्प अल्फा विस्तृत उत्तर ${i}`,
    optionBHi: `विकल्प बीटा विस्तृत उत्तर ${i}`,
    optionCHi: `विकल्प गामा विस्तृत उत्तर ${i}`,
    optionDHi: `विकल्प डेल्टा विस्तृत उत्तर ${i}`,
    correctAnswer: 'B',
    explanation: `Detailed authoritative explanation for question ${i} covering reasoning and key references.`,
    explanationHi: `प्रश्न ${i} के लिए विस्तृत हिंदी व्याख्या और महत्वपूर्ण संदर्भ।`,
    topic: `Topic ${i % 10}`,
  }));
  const heavyQJson = JSON.stringify(heavyQuestions);
  const qBytes = utf8ByteLength(heavyQJson);

  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_heavy500', 'Heavy Bilingual 500', 'General', 180, 500)")
    .run();
  db.sqlite
    .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, marking_rules_json) VALUES ('gt_heavy500', 'ex_heavy500', 'Heavy Bilingual 500', 'Test 1', 'Heavy 500', ?, 'published', 500, ?, '{}')")
    .run(Date.now(), heavyQJson);

  const startRes = await req('/api/attempts/start', { examId: 'ex_heavy500__gt_heavy500' });
  assert.equal(startRes.status, 200);
  const startRaw = await startRes.text();
  const startJson = JSON.parse(startRaw) as any;

  const answers = startJson.data.questions.map((q: any, idx: number) => ({
    questionId: q.id,
    number: idx + 1,
    selected: 'B',
    timeTakenSeconds: 3,
  }));
  const submitRes = await req('/api/attempts/submit', {
    examId: 'ex_heavy500__gt_heavy500',
    clientAttemptId: startJson.data.clientAttemptId,
    answers,
  });
  assert.equal(submitRes.status, 200);
  const submitRaw = await submitRes.text();
  const submitBytes = utf8ByteLength(submitRaw);

  const sessionRow = db.sqlite
    .prepare('SELECT 1 FROM attempt_sessions WHERE user_id = ?')
    .get('uid_a');
  assert.equal(sessionRow, undefined);

  // Measure actual trimmed analytics questionStats JSON byte count for comparison
  const trimmedStats = JSON.stringify(
    answers.map((a: any, i: number) => ({
      key: `ex_heavy500__gt_heavy500_${a.questionId}`,
      questionId: a.questionId,
      number: a.number,
      questionText: heavyQuestions[i].questionText,
      topic: heavyQuestions[i].topic,
      isCorrect: 1,
      isWrong: 0,
      isUnattempted: 0,
      timeTakenSeconds: 3,
    }))
  );
  const statsBytes = utf8ByteLength(trimmedStats);
  assert.ok(qBytes < MAX_D1_BOUND_UTF8_BYTES, `heavy 500q JSON (${qBytes}B) under D1 safety cap`);
  assert.ok(statsBytes < MAX_D1_BOUND_UTF8_BYTES, `trimmed questionStats (${statsBytes}B) under D1 safety cap`);
  assert.ok(submitBytes < 2_000_000, `submit HTTP response (${submitBytes}B) under 2MB`);
  console.log(
    `[D1-MEASURE] heavy500: questions_json=${qBytes}B, start_resp=${utf8ByteLength(startRaw)}B, submit_resp=${submitBytes}B, trimmed_questionStats=${statsBytes}B (limit=${MAX_D1_BOUND_UTF8_BYTES}B, cf_max=2000000B)`
  );

  // Oversized paper (> 1.8MB UTF-8) fails cleanly with 409 PAPER_TOO_LARGE before session insert!
  const hugePadding = 'क'.repeat(1300); // 3,900 UTF-8 bytes per question -> ~1.95MB+ for 500 Qs
  const hugeQuestions = heavyQuestions.map((q) => ({ ...q, explanationHi: hugePadding }));
  const hugeJson = JSON.stringify(hugeQuestions);
  assert.ok(utf8ByteLength(hugeJson) > MAX_D1_BOUND_UTF8_BYTES);
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_oversize', 'Oversize', 'General', 180, 500)")
    .run();
  db.sqlite
    .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, marking_rules_json) VALUES ('gt_oversize', 'ex_oversize', 'Oversize', 'Test 1', 'Oversize', ?, 'published', 500, ?, '{}')")
    .run(Date.now(), hugeJson);
  const oversizeRes = await req('/api/attempts/start', { examId: 'ex_oversize__gt_oversize' });
  assert.equal(oversizeRes.status, 409);
  assert.equal(((await oversizeRes.json()) as any).code, 'PAPER_TOO_LARGE');
  assert.equal(db.count('attempt_sessions'), 0);
});

test('R1 final gate: fresh and replayed /submit responses share complete contract including examId, counts, Option E, zero/negative score', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_r1_contract', 'gt_r1_contract', 4);
  db.sqlite
    .prepare("UPDATE exams SET negative_marking_value = 0.5, marking_rules_json = ? WHERE id = 'ex_r1_contract'")
    .run(JSON.stringify({ omrFifthOptionEnabled: true, negativeMarkingText: '1/2' }));
  const start = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
  assert.ok(start.clientAttemptId);

  const payload = {
    examId: attemptKey,
    examName: 'R1 Contract Exam',
    category: 'General',
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: start.clientAttemptId,
    answers: [
      { questionId: 'gt_r1_contract_0', number: 1, selected: 'A', timeTakenSeconds: 2 }, // wrong (-0.5)
      { questionId: 'gt_r1_contract_1', number: 2, selected: 'A', timeTakenSeconds: 2 }, // wrong (-0.5)
      { questionId: 'gt_r1_contract_2', number: 3, selected: 'E', timeTakenSeconds: 1 }, // explicit E
      { questionId: 'gt_r1_contract_3', number: 4, selected: '', timeTakenSeconds: 0 },  // blank
    ],
  };
  const freshRes = await req('/api/attempts/submit', payload);
  assert.equal(freshRes.status, 200);
  const fresh = ((await freshRes.json()) as any).data;

  const replayRes = await req('/api/attempts/submit', payload);
  assert.equal(replayRes.status, 200);
  const replay = ((await replayRes.json()) as any).data;

  // Verify required contract keys exist on BOTH fresh and replay (matches Android validateAuthoritativeSubmitData)
  for (const [label, body] of [['fresh', fresh], ['replay', replay]] as const) {
    assert.equal(body.examId, attemptKey, `${label} must include matching examId`);
    assert.ok(typeof body.attemptId === 'string' && body.attemptId.length > 0, `${label} attemptId`);
    assert.ok(typeof body.score === 'number' && Number.isFinite(body.score), `${label} finite score`);
    assert.equal(Number.isInteger(body.total) && body.total, 4, `${label} integer total`);
    assert.equal(Number.isInteger(body.correct) && body.correct, 0, `${label} integer correct`);
    assert.equal(Number.isInteger(body.wrong) && body.wrong, 2, `${label} integer wrong`);
    assert.equal(Number.isInteger(body.unattempted) && body.unattempted, 2, `${label} integer unattempted`);
    assert.equal(body.correct + body.wrong + body.unattempted, body.total, `${label} breakdown sum`);
    assert.equal(body.explicitECount, 1, `${label} explicitECount`);
    assert.ok(Array.isArray(body.answers) && body.answers.length === body.total, `${label} answers length`);
    assert.ok(typeof body.timestamp === 'number' && body.timestamp > 0, `${label} timestamp`);
    assert.equal(body.clientAttemptId, start.clientAttemptId, `${label} clientAttemptId`);
    assert.equal(body.serverSessionId, start.clientAttemptId, `${label} serverSessionId`);
  }
  assert.equal(fresh.replayed, false);
  assert.equal(replay.replayed, true);
  assert.equal(fresh.attemptId, replay.attemptId);
  assert.ok(fresh.score < 0, 'negative score must be preserved');
  assert.equal(fresh.score, replay.score);
  assert.equal(fresh.examName, replay.examName);
});

test('R5 final gate: read->reset/new session->batch barrier prevents scoring against or deleting newer session', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  const { attemptKey } = seedGeneratedExam(db, 'ex_r5_barrier', 'gt_r5_barrier', 3);
  const s1 = ((await (await req('/api/attempts/start', { examId: attemptKey })).json()) as any).data;

  // Deterministic barrier: replace attempt_sessions row with a brand-new session_instance_id right before db.batch executes.
  const origBatch = db.batch.bind(db);
  let replacedOnce = false;
  db.batch = async (stmts: any[]) => {
    if (!replacedOnce) {
      replacedOnce = true;
      db.sqlite
        .prepare("UPDATE attempt_sessions SET session_instance_id = 'sess_new_after_reset' WHERE user_id = ? AND exam_key = ?")
        .run('uid_a', attemptKey);
    }
    return origBatch(stmts);
  };

  const staleSubmit = await req('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: s1.clientAttemptId,
    sessionInstanceId: s1.clientAttemptId,
    answers: [
      { questionId: 'gt_r5_barrier_0', selected: 'B' },
      { questionId: 'gt_r5_barrier_1', selected: 'B' },
      { questionId: 'gt_r5_barrier_2', selected: 'B' },
    ],
  });
  assert.equal(staleSubmit.status, 409);
  assert.equal(((await staleSubmit.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  assert.equal(db.count('attempts'), 0, 'stale batch must insert 0 attempts');
  assert.equal(db.count('attempt_answers'), 0, 'stale batch must insert 0 answers');
  assert.equal(db.count('leaderboard'), 0, 'stale batch must insert 0 leaderboard rows');
  assert.equal(db.count('admin_analytics_exams'), 0, 'stale batch must not increment exam analytics');
  assert.equal(db.count('admin_analytics_questions'), 0, 'stale batch must not increment question analytics');
  const surviving = db.sqlite
    .prepare('SELECT session_instance_id FROM attempt_sessions WHERE user_id = ? AND exam_key = ?')
    .get('uid_a', attemptKey) as any;
  assert.equal(surviving.session_instance_id, 'sess_new_after_reset', 'newer session MUST survive untouched');
});

test('R5 final gate: snapshot-less plain exam rejects same-count bank and caller-supplied generated ID fallback', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);
  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_r5_snap', 'R5 Legacy', 'General', 30, 2)")
    .run();
  for (let i = 0; i < 2; i++) {
    db.sqlite
      .prepare("INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer) VALUES (?, 'ex_r5_snap', ?, 'A', 'B', 'C', 'D', 'B')")
      .run(`q_r5_${i}`, `Q ${i}`);
  }
  db.sqlite
    .prepare("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, questions_json, session_instance_id) VALUES ('uid_a_ex_r5_snap', 'uid_a', 'ex_r5_snap', ?, 1800, '[]', 'legacy_inst_1')")
    .run(Date.now());

  // Same cardinality (2 == 2) MUST NOT be trusted as proof of membership identity.
  const sameCountRes = await req('/api/attempts/submit', {
    examId: 'ex_r5_snap',
    clientAttemptId: 'legacy_inst_1',
    sessionInstanceId: 'legacy_inst_1',
    answers: [{ questionId: 'q_r5_0', selected: 'B' }],
  });
  assert.equal(sameCountRes.status, 409);
  assert.equal(((await sameCountRes.json()) as any).code, 'SESSION_SNAPSHOT_MISSING');

  // Caller-supplied generated question ID (e.g. gt_other_0) MUST NOT select a generated test either.
  const twoValidQs = [0, 1].map((i) => ({
    questionText: `Gen Q${i}`,
    optionA: 'Opt A',
    optionB: 'Opt B',
    optionC: 'Opt C',
    optionD: 'Opt D',
    correctAnswer: 'B',
  }));
  db.sqlite
    .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES ('gt_other', 'ex_r5_snap', 'R5 Legacy', 'Test 1', 'Other', ?, 'published', 2, ?)")
    .run(Date.now(), JSON.stringify(twoValidQs));
  const callerIdRes = await req('/api/attempts/submit', {
    examId: 'ex_r5_snap',
    clientAttemptId: 'legacy_inst_1',
    sessionInstanceId: 'legacy_inst_1',
    answers: [{ questionId: 'gt_other_0', selected: 'B' }],
  });
  assert.equal(callerIdRes.status, 409);
  assert.equal(((await callerIdRes.json()) as any).code, 'SESSION_SNAPSHOT_MISSING');
  assert.equal(db.count('attempts'), 0);
});

test('R6 final gate: /start rejects paper whose expanded worst-case storedAnswers cross 1.8MB; chunked active recovery stays atomic', async () => {
  // Chunk helper unit assertions
  const singleHuge = [{ text: 'x'.repeat(MAX_D1_BOUND_UTF8_BYTES + 10) }];
  assert.equal(buildChunkedJsonPayloads(singleHuge, MAX_D1_BOUND_UTF8_BYTES), null);
  const multiItems = Array.from({ length: 10 }, (_, i) => ({ id: i, text: 'a'.repeat(300_000) }));
  const chunks = buildChunkedJsonPayloads(multiItems, MAX_D1_BOUND_UTF8_BYTES);
  assert.ok(chunks && chunks.length >= 2);
  for (const ch of chunks!) {
    assert.ok(utf8ByteLength(ch) <= MAX_D1_BOUND_UTF8_BYTES);
  }
  assert.equal(chunks!.flatMap((c) => JSON.parse(c)).length, 10);

  // Expanded worst-case check: questions_json < 1.8MB, but duplicating longest Hindi option into selectedTextHi + correctTextHi > 1.8MB!
  const db = new LocalD1();
  const req = makeHarness(db);
  const longOptHi = 'क'.repeat(700); // 2,100 UTF-8 bytes -> source < 1.8MB, duplicated selected+correct > 2.2MB!
  const expandedQuestions = Array.from({ length: 500 }, (_, i) => ({
    questionText: `Q${i}`,
    questionTextHi: `प्र${i}`,
    optionA: `A${i}`,
    optionB: `B${i}`,
    optionC: `C${i}`,
    optionD: `D${i}`,
    optionAHi: 'अ',
    optionBHi: longOptHi,
    optionCHi: 'स',
    optionDHi: 'द',
    correctAnswer: 'B',
    explanation: `E${i}`,
    explanationHi: `व${i}`,
    topic: `T${i % 5}`,
  }));
  const rawQJson = JSON.stringify(expandedQuestions);
  const rawBytes = utf8ByteLength(rawQJson);
  const worst = measureWorstCaseSubmitBoundBytes(expandedQuestions, { omrFifthOptionEnabled: false }, 'ex_r6__gt_r6', 'gt_r6');
  assert.ok(rawBytes < MAX_D1_BOUND_UTF8_BYTES, `source JSON ${rawBytes}B must be < 1.8MB`);
  assert.ok(worst.worstAnswersBytes > MAX_D1_BOUND_UTF8_BYTES, `worst-case expanded answers ${worst.worstAnswersBytes}B must cross 1.8MB`);

  db.sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('ex_r6', 'R6 Expanded', 'General', 180, 500)")
    .run();
  db.sqlite
    .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, marking_rules_json) VALUES ('gt_r6', 'ex_r6', 'R6 Expanded', 'Test 1', 'R6', ?, 'published', 500, ?, '{}')")
    .run(Date.now(), rawQJson);

  // New admission MUST be rejected at /start before session creation
  const startRes = await req('/api/attempts/start', { examId: 'ex_r6__gt_r6' });
  assert.equal(startRes.status, 409);
  assert.equal(((await startRes.json()) as any).code, 'PAPER_TOO_LARGE');
  assert.equal(db.count('attempt_sessions'), 0);

  // Recoverable historical active session already in D1 submits atomically via chunked json_each inside same batch!
  const snapshotWithIds = expandedQuestions.map((qq, idx) => ({ ...qq, id: `gt_r6_${idx}` }));
  db.sqlite
    .prepare("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, status, last_resumed_at, questions_json, session_instance_id) VALUES ('uid_a_ex_r6__gt_r6', 'uid_a', 'ex_r6__gt_r6', ?, 10800, 'RUNNING', ?, ?, 'hist_sess_r6')")
    .run(Date.now(), Date.now(), JSON.stringify(snapshotWithIds));
  const submitRes = await req('/api/attempts/submit', {
    examId: 'ex_r6__gt_r6',
    clientAttemptId: 'hist_sess_r6',
    sessionInstanceId: 'hist_sess_r6',
    answers: snapshotWithIds.map((qq, idx) => ({ questionId: qq.id, number: idx + 1, selected: 'B', timeTakenSeconds: 1 })),
  });
  assert.equal(submitRes.status, 200);
  const subJson = ((await submitRes.json()) as any).data;
  assert.equal(subJson.total, 500);
  assert.equal(subJson.correct, 500);
  assert.equal(db.count('attempt_answers'), 500, 'all 500 expanded answers must be stored atomically');
  assert.equal(db.count('attempt_sessions'), 0);
});

test('R4 closure: strict session identity, conflicting body/header, legacy echo, replay integrity, zero mutations on reject', async () => {
  const db = new LocalD1();
  const app = new Hono();
  app.use('*', operationMonitor);
  app.use('*', async (c, next) => {
    c.set('user' as any, {
      uid: 'uid_a',
      email: 'a@eve.test',
      displayName: 'Alice',
      isAdmin: false,
      role: 'student',
      permissions: [],
    });
    await next();
  });
  app.route('/api/attempts', attemptRoutes as any);
  const rawReq = (path: string, body: any, extraHeaders?: Record<string, string>) =>
    app.request(
      path,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Eve-Client': '2', ...(extraHeaders || {}) },
        body: JSON.stringify(body),
      },
      { DB: db, FIREBASE_PROJECT_ID: 'test-project', OWNER_EMAILS: 'admin@eve.test' } as any
    );

  const { attemptKey } = seedGeneratedExam(db, 'ex_r4_strict', 'gt_r4_strict', 3);
  const start = ((await (await rawReq('/api/attempts/start', { examId: attemptKey })).json()) as any).data;
  const ans = [
    { questionId: 'gt_r4_strict_0', selected: 'B' },
    { questionId: 'gt_r4_strict_1', selected: 'B' },
    { questionId: 'gt_r4_strict_2', selected: 'B' },
  ];

  // 1. Conflicting body.sessionInstanceId and X-Eve-Session-Instance header -> 409, zero mutations
  const conflictHdrRes = await rawReq(
    '/api/attempts/submit',
    {
      examId: attemptKey,
      clientAttemptId: start.clientAttemptId,
      sessionInstanceId: start.clientAttemptId,
      answers: ans,
    },
    { 'X-Eve-Session-Instance': 'different_header_session' }
  );
  assert.equal(conflictHdrRes.status, 409);
  assert.equal(((await conflictHdrRes.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  assert.equal(db.count('attempts'), 0);

  // 2. Same clientAttemptId with WRONG sessionInstanceId -> 409, zero mutations
  const wrongSessRes = await rawReq('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: 'wrong_session_id',
    answers: ans,
  });
  assert.equal(wrongSessRes.status, 409);
  assert.equal(((await wrongSessRes.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  assert.equal(db.count('attempts'), 0);

  // 3. Competing submissions for one session: wrong sessionInstanceId rejected, valid echo succeeds!
  const [compWrongSession, compLegacyEcho] = await Promise.all([
    rawReq('/api/attempts/submit', {
      examId: attemptKey,
      clientAttemptId: 'competing_wrong',
      sessionInstanceId: 'competing_wrong_instance',
      answers: ans,
    }),
    rawReq('/api/attempts/submit', { examId: attemptKey, clientAttemptId: start.clientAttemptId, answers: ans }),
  ]);
  assert.equal(compWrongSession.status, 409);
  assert.equal(((await compWrongSession.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  assert.equal(compLegacyEcho.status, 200);
  const firstData = ((await compLegacyEcho.json()) as any).data;
  assert.equal(firstData.clientAttemptId, start.clientAttemptId);
  assert.equal(firstData.serverSessionId, start.clientAttemptId);
  assert.equal(db.count('attempts'), 1);
  assert.equal(db.count('leaderboard'), 1);

  // 4. Replay with wrong sessionInstanceId MUST be rejected (cannot return unrelated attempt!)
  const badReplay = await rawReq('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: 'other_session_instance',
    answers: ans,
  });
  assert.equal(badReplay.status, 409);
  assert.equal(((await badReplay.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');

  // 5. Exact replay after success returns authoritative result with replayed: true
  const okReplay = await rawReq('/api/attempts/submit', {
    examId: attemptKey,
    clientAttemptId: start.clientAttemptId,
    sessionInstanceId: start.clientAttemptId,
    answers: ans,
  });
  assert.equal(okReplay.status, 200);
  const replayData = ((await okReplay.json()) as any).data;
  assert.equal(replayData.replayed, true);
  assert.equal(replayData.attemptId, firstData.attemptId);
  assert.equal(replayData.clientAttemptId, start.clientAttemptId);
  assert.equal(replayData.serverSessionId, start.clientAttemptId);
  assert.equal(db.count('attempts'), 1);
  assert.equal(db.count('leaderboard'), 1);
});

test('W2.1A: canonical rule resolution covers explicit false/zero, overrides, partial merges, legacy, conflicts & malformed inputs', () => {
  // 1. Exam OMR true -> test explicitly false (and extraMinutesForE zeroed)
  const r1 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: true, extraMinutesForE: 10, blankPenaltyNum: 1, blankPenaltyDen: 3, blankPenaltyText: '1/3' }) },
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: false }) },
    10
  );
  assert.equal(r1.ok, true);
  if (r1.ok) {
    assert.equal(r1.rules.omrFifthOptionEnabled, false);
    assert.equal(r1.rules.extraMinutesForE, 0);
  }

  // 2. Exam OMR false -> test explicitly true + extra minutes
  const r2 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: false, extraMinutesForE: 10 }) },
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: true }) },
    10
  );
  assert.equal(r2.ok, true);
  if (r2.ok) {
    assert.equal(r2.rules.omrFifthOptionEnabled, true);
    assert.equal(r2.rules.extraMinutesForE, 10);
  }

  // 3. Inherited wrong penalty 1/3 with Num/Den -> test explicitly sets wrongPenalty: "0"
  const r3 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, marking_rules_json: JSON.stringify({ wrongPenaltyNum: 1, wrongPenaltyDen: 3, wrongPenaltyText: '1/3' }) },
    { question_count: 10, marking_rules_json: JSON.stringify({ wrongPenalty: '0' }) },
    10
  );
  assert.equal(r3.ok, true);
  if (r3.ok) {
    assert.equal(r3.rules.wrongPenaltyNum, 0);
    assert.equal(r3.rules.wrongPenaltyDen, 1);
    assert.equal(r3.rules.wrongPenaltyText, '0');
  }

  // 4. Inherited blank penalty 1/3 -> test explicitly sets blankPenalty: 0 (numeric zero)
  const r4 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: true, blankPenaltyNum: 1, blankPenaltyDen: 3, blankPenaltyText: '1/3' }) },
    { question_count: 10, marking_rules_json: JSON.stringify({ blankPenalty: 0 }) },
    10
  );
  assert.equal(r4.ok, true);
  if (r4.ok) {
    assert.equal(r4.rules.blankPenaltyNum, 0);
    assert.equal(r4.rules.blankPenaltyDen, 1);
    assert.equal(r4.rules.blankPenaltyText, '0');
  }

  // 5. Explicit non-zero Option E penalty
  const r5 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, marking_rules_json: JSON.stringify({ omrFifthOptionEnabled: true }) },
    { question_count: 10, marking_rules_json: JSON.stringify({ explicitEPenalty: '1/8' }) },
    10
  );
  assert.equal(r5.ok, true);
  if (r5.ok) {
    assert.equal(r5.rules.explicitEPenaltyNum, 1);
    assert.equal(r5.rules.explicitEPenaltyDen, 8);
    assert.equal(r5.rules.explicitEPenaltyText, '1/8');
  }

  // 6. Rational marks override & total consistency (never inherits stale exam totalMarks)
  const r6 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 100, marking_rules_json: JSON.stringify({ totalMarks: 200, marksPerQuestionNum: 2, marksPerQuestionDen: 1 }) },
    { question_count: 15, marking_rules_json: JSON.stringify({ marksPerQuestionNum: 4, marksPerQuestionDen: 3 }) },
    15
  );
  assert.equal(r6.ok, true);
  if (r6.ok) {
    assert.equal(r6.rules.marksPerQuestionNum, 4);
    assert.equal(r6.rules.marksPerQuestionDen, 3);
    assert.equal(r6.rules.questionCount, 15);
    assert.equal(r6.rules.totalMarks, 20);
  }

  // 7. Partial override preserves unrelated exam rules & scales totalMarks to test questionCount
  const r7 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 100, marking_rules_json: JSON.stringify({ totalMarks: 200, marksPerQuestionNum: 2, marksPerQuestionDen: 1, wrongPenaltyNum: 1, wrongPenaltyDen: 4, wrongPenaltyText: '1/4', omrFifthOptionEnabled: true, extraMinutesForE: 10, disqualifyBlankPct: 15 }) },
    { question_count: 20, marking_rules_json: JSON.stringify({ wrongPenalty: '0' }) },
    20
  );
  assert.equal(r7.ok, true);
  if (r7.ok) {
    assert.equal(r7.rules.wrongPenaltyNum, 0);
    assert.equal(r7.rules.wrongPenaltyText, '0');
    assert.equal(r7.rules.marksPerQuestionNum, 2);
    assert.equal(r7.rules.totalMarks, 40);
    assert.equal(r7.rules.omrFifthOptionEnabled, true);
    assert.equal(r7.rules.extraMinutesForE, 10);
    assert.equal(r7.rules.disqualifyBlankPct, 15);
  }

  // 8. Conflicting, incomplete (no cross-layer Num/Den mix), and malformed test rules rejected
  const badCases = [
    '{not-json',
    '[]',
    JSON.stringify({ wrongPenaltyNum: 1 }), // incomplete pair (must NOT inherit exam Den!)
    JSON.stringify({ wrongPenaltyDen: 3 }), // incomplete pair (must NOT inherit exam Num!)
    JSON.stringify({ wrongPenaltyNum: 1, wrongPenaltyDen: 3, wrongPenalty: '0' }), // conflict
    JSON.stringify({ marksPerQuestionNum: 2, marksPerQuestionDen: 1, totalMarks: 10 }), // conflict with Q=10
    JSON.stringify({ omrFifthOptionEnabled: 'yes' }), // malformed boolean
    JSON.stringify({ disqualifyBlankPct: 0 }), // out of 1..100
    JSON.stringify({ extraMinutesForE: 90 }), // out of 0..60
    JSON.stringify({ blankPenalty: -1 }), // negative penalty
    JSON.stringify({ wrongPenalty: 'abc' }), // malformed string
  ];
  for (const rawBad of badCases) {
    const res = resolveEffectiveMarkingRulesWithStatus(
      { question_count: 10, marking_rules_json: JSON.stringify({ wrongPenaltyNum: 1, wrongPenaltyDen: 3 }) },
      { question_count: 10, marking_rules_json: rawBad },
      10
    );
    assert.equal(res.ok, false, `must reject invalid/conflicting test rule: ${rawBad}`);
  }

  // 9. Missing generated marking configuration inherits exam rules cleanly
  const r9 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, negative_marking_text: '1/4', negative_marking_value: 0.25, marking_rules_json: '{}' },
    { question_count: 10, marking_rules_json: '' },
    10
  );
  assert.equal(r9.ok, true);
  if (r9.ok) {
    assert.equal(r9.rules.wrongPenaltyNum, 1);
    assert.equal(r9.rules.wrongPenaltyDen, 4);
    assert.equal(r9.rules.wrongPenaltyText, '1/4');
  }

  // 10. Legacy numeric negative marking compatibility (when text empty or disagrees)
  const r10 = resolveEffectiveMarkingRulesWithStatus(
    { question_count: 10, negative_marking_text: '', negative_marking_value: 0.5, marking_rules_json: '{}' },
    null,
    10
  );
  assert.equal(r10.ok, true);
  if (r10.ok) {
    assert.equal(r10.rules.wrongPenaltyNum, 1);
    assert.equal(r10.rules.wrongPenaltyDen, 2);
  }

  // 11-13. Test-specific base duration, extra OMR minutes added exactly once, untimed paper behavior
  const dInherited = resolveEffectiveTestDuration(60, 0, { omrFifthOptionEnabled: true, extraMinutesForE: 10 });
  assert.deepEqual(dInherited, { baseTimeLimitMinutes: 60, extraMinutesForE: 10, effectiveTimeLimitMinutes: 70, effectiveTimeLimitSeconds: 4200 });

  const dOverride = resolveEffectiveTestDuration(60, 45, { omrFifthOptionEnabled: true, extraMinutesForE: 10 });
  assert.deepEqual(dOverride, { baseTimeLimitMinutes: 45, extraMinutesForE: 10, effectiveTimeLimitMinutes: 55, effectiveTimeLimitSeconds: 3300 });

  const dOmrOff = resolveEffectiveTestDuration(60, 45, { omrFifthOptionEnabled: false, extraMinutesForE: 10 });
  assert.deepEqual(dOmrOff, { baseTimeLimitMinutes: 45, extraMinutesForE: 0, effectiveTimeLimitMinutes: 45, effectiveTimeLimitSeconds: 2700 });

  const dUntimed = resolveEffectiveTestDuration(0, 0, { omrFifthOptionEnabled: true, extraMinutesForE: 10 });
  assert.deepEqual(dUntimed, { baseTimeLimitMinutes: 0, extraMinutesForE: 10, effectiveTimeLimitMinutes: 0, effectiveTimeLimitSeconds: 0 });
});

test('W2.1A: discovery, download & start parity, wrapped question IDs, snapshot immutability, replay, scoring & answer redaction', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  // Parent exam: +2/Q, wrong 1/3 (with Num/Den), OMR true, explicit E 0, blank 1/3, extra 10m, base 60m
  const examRules = {
    totalMarks: 20,
    questionCount: 10,
    marksPerQuestionNum: 2,
    marksPerQuestionDen: 1,
    wrongPenaltyNum: 1,
    wrongPenaltyDen: 3,
    wrongPenaltyText: '1/3',
    omrFifthOptionEnabled: true,
    explicitEPenaltyNum: 0,
    explicitEPenaltyDen: 1,
    explicitEPenaltyText: '0',
    blankPenaltyNum: 1,
    blankPenaltyDen: 3,
    blankPenaltyText: '1/3',
    disqualifyBlankPct: 10,
    extraMinutesForE: 10,
  };
  db.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, negative_marking_text, negative_marking_value, marking_rules_json, publish_mode)
       VALUES ('ex_w21a', 'W2.1A Exam', 'General', 60, 10, '1/3', 0.3333, ?, 'live')`
    )
    .run(JSON.stringify(examRules));

  // Test 1: overrides wrongPenalty:"0", omrFifthOptionEnabled:false, timeLimitMinutes:30, wrapped { data: [...] } with stray raw IDs
  const rawQuestions = Array.from({ length: 4 }, (_, i) => ({ ...makeBilingualQuestion(i), id: `stale_raw_${i}` }));
  const wrappedDataJson = JSON.stringify({ data: rawQuestions });
  db.sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, time_limit_minutes, marking_rules_json)
       VALUES ('gt_off', 'ex_w21a', 'W2.1A Exam', 'Test 1', 'No OMR Override', 1000, 'live', 4, ?, 30, ?)`
    )
    .run(wrappedDataJson, JSON.stringify({ omrFifthOptionEnabled: false, wrongPenalty: '0' }));

  // Test 2: inherits OMR true, sets non-zero explicitEPenalty:"1/4", blankPenalty:"0", timeLimitMinutes:0 (inherits 60m + 10m = 70m)
  const wrappedQsJson = JSON.stringify({ questions: rawQuestions });
  db.sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, time_limit_minutes, marking_rules_json)
       VALUES ('gt_e_pen', 'ex_w21a', 'W2.1A Exam', 'Test 2', 'Explicit E Penalty', 2000, 'published', 4, ?, 0, ?)`
    )
    .run(wrappedQsJson, JSON.stringify({ explicitEPenalty: '1/4', blankPenalty: '0' }));

  // Unpublished draft test (must stay denied to students)
  db.sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, time_limit_minutes, marking_rules_json)
       VALUES ('gt_draft', 'ex_w21a', 'W2.1A Exam', 'Test 3', 'Hidden Draft', 3000, 'draft', 4, ?, 30, '{}')`
    )
    .run(JSON.stringify(rawQuestions));

  // 14. Discovery (GET /api/exams/:id/tests), Download (GET /api/generated-tests/:id), Start (POST /api/attempts/start) parity
  const listRes = await req('/api/exams/ex_w21a/tests');
  assert.equal(listRes.status, 200);
  const listJson = (await listRes.json()) as any;
  assert.equal(listJson.data.length, 2, 'draft test must stay hidden from students');
  const listOff = listJson.data.find((t: any) => t.id === 'gt_off');
  const listEPen = listJson.data.find((t: any) => t.id === 'gt_e_pen');

  const dlOffRes = await req('/api/generated-tests/gt_off');
  assert.equal(dlOffRes.status, 200);
  const dlOff = ((await dlOffRes.json()) as any).data;

  const dlEPenRes = await req('/api/generated-tests/gt_e_pen');
  assert.equal(dlEPenRes.status, 200);
  const dlEPen = ((await dlEPenRes.json()) as any).data;

  // 21. Unpublished test denied for students
  assert.equal((await req('/api/generated-tests/gt_draft')).status, 403);

  // 20. Zero answer leakage in discovery & download responses (stripPreSubmitQuestionAnswers blanks keys to "")
  for (const q of [...dlOff.questions, ...dlEPen.questions]) {
    assert.equal(q.correctAnswer, '');
    assert.equal(q.correct_answer, '');
    assert.equal(q.explanation, '');
    assert.equal(q.explanationHi, '');
    assert.equal(q.explanation_hi, '');
  }
  for (const mr of [listOff.markingRules, listEPen.markingRules, dlOff.markingRules, dlEPen.markingRules]) {
    const keys = Object.keys(mr || {});
    assert.equal(keys.some((k) => /answer|explanation|correct/i.test(k)), false);
  }
  assert.equal(listOff.questions.length, 0);

  // Start both tests online and confirm 3-way parity
  const startOff = ((await (await req('/api/attempts/start', { examId: 'ex_w21a__gt_off' })).json()) as any).data;
  const startEPen = ((await (await req('/api/attempts/start', { examId: 'ex_w21a__gt_e_pen' })).json()) as any).data;

  // gt_off parity checks
  assert.deepEqual(listOff.markingRules, dlOff.markingRules);
  assert.deepEqual(dlOff.markingRules, startOff.markingRules);
  assert.equal(startOff.omrFifthOptionEnabled, false);
  assert.equal(startOff.markingRules.wrongPenaltyNum, 0);
  assert.equal(startOff.markingRules.wrongPenaltyText, '0');
  assert.equal(startOff.markingRules.totalMarks, 8); // 4 Q * 2 marks
  assert.equal(listOff.timeLimitMinutes, 30);
  assert.equal(dlOff.timeLimitMinutes, 30);
  assert.equal(startOff.baseTimeLimitMinutes, 30);
  assert.equal(startOff.extraMinutesForE, 0);
  assert.equal(startOff.effectiveTimeLimitMinutes, 30);
  assert.equal(startOff.timeLimitSeconds, 1800);

  // gt_e_pen parity checks (extraMinutesForE added exactly once: 60 + 10 = 70m = 4200s)
  assert.deepEqual(listEPen.markingRules, dlEPen.markingRules);
  assert.deepEqual(dlEPen.markingRules, startEPen.markingRules);
  assert.equal(startEPen.omrFifthOptionEnabled, true);
  assert.equal(startEPen.markingRules.explicitEPenaltyNum, 1);
  assert.equal(startEPen.markingRules.explicitEPenaltyDen, 4);
  assert.equal(startEPen.markingRules.explicitEPenaltyText, '1/4');
  assert.equal(startEPen.markingRules.blankPenaltyNum, 0);
  assert.equal(startEPen.markingRules.blankPenaltyText, '0');
  assert.equal(listEPen.timeLimitMinutes, 0, 'legacy timeLimitMinutes semantics preserved');
  assert.equal(listEPen.baseTimeLimitMinutes, 60);
  assert.equal(listEPen.effectiveTimeLimitMinutes, 70);
  assert.equal(dlEPen.effectiveTimeLimitSeconds, 4200);
  assert.equal(startEPen.timeLimitSeconds, 4200);

  // 15. Downloaded question IDs match online start IDs canonically ({testId}_{index})
  assert.deepEqual(
    dlOff.questions.map((q: any) => q.id),
    startOff.questions.map((q: any) => q.id)
  );
  assert.deepEqual(
    dlEPen.questions.map((q: any) => q.id),
    startEPen.questions.map((q: any) => q.id)
  );
  assert.equal(dlOff.questions[0].id, 'gt_off_0');

  // 16-17. Admin mutates exam & test AFTER start (even corrupts test JSON) -> resume preserves original frozen snapshot & duration!
  db.sqlite
    .prepare("UPDATE exams SET time_limit_minutes = 15, marking_rules_json = ? WHERE id = 'ex_w21a'")
    .run(JSON.stringify({ omrFifthOptionEnabled: true, wrongPenalty: '1', marksPerQuestion: '1' }));
  db.sqlite
    .prepare("UPDATE generated_tests SET time_limit_minutes = 10, marking_rules_json = '{corrupt' WHERE id = 'gt_off'")
    .run();
  db.sqlite
    .prepare("UPDATE generated_tests SET time_limit_minutes = 10, marking_rules_json = ? WHERE id = 'gt_e_pen'")
    .run(JSON.stringify({ omrFifthOptionEnabled: false, explicitEPenalty: '0' }));

  const resumeOff = ((await (await req('/api/attempts/start', { examId: 'ex_w21a__gt_off' })).json()) as any).data;
  assert.equal(resumeOff.omrFifthOptionEnabled, false);
  assert.equal(resumeOff.timeLimitSeconds, 1800);
  assert.equal(resumeOff.baseTimeLimitMinutes, 30);
  assert.equal(resumeOff.markingRules.wrongPenaltyNum, 0);

  const resumeEPen = ((await (await req('/api/attempts/start', { examId: 'ex_w21a__gt_e_pen' })).json()) as any).data;
  assert.equal(resumeEPen.omrFifthOptionEnabled, true);
  assert.equal(resumeEPen.timeLimitSeconds, 4200);
  assert.equal(resumeEPen.extraMinutesForE, 10);
  assert.equal(resumeEPen.markingRules.explicitEPenaltyText, '1/4');

  // Verify persisted session snapshots
  const snapOff = JSON.parse(
    (db.sqlite.prepare("SELECT marking_rules_snapshot_json FROM attempt_sessions WHERE user_id='uid_a' AND exam_key='ex_w21a__gt_off'").get() as any).marking_rules_snapshot_json
  );
  assert.equal(snapOff.omrFifthOptionEnabled, false);
  assert.equal(snapOff.wrongPenaltyNum, 0);

  // Reject Option E on gt_off (omrFifthOptionEnabled: false)
  assert.equal(
    (await req('/api/attempts/submit', {
      examId: 'ex_w21a__gt_off',
      clientAttemptId: startOff.clientAttemptId,
      answers: [{ questionId: 'gt_off_0', selected: 'E' }],
    })).status,
    400
  );

  // Score gt_off: 1 correct (+2), 1 wrong (0 penalty!), 2 blank (0) => score === 2
  const offSubmitPayload = {
    examId: 'ex_w21a__gt_off',
    clientAttemptId: startOff.clientAttemptId,
    answers: [
      { questionId: 'gt_off_0', selected: 'B' },
      { questionId: 'gt_off_1', selected: 'A' },
      { questionId: 'gt_off_2', selected: '' },
      { questionId: 'gt_off_3', selected: '' },
    ],
  };
  const offSub = ((await (await req('/api/attempts/submit', offSubmitPayload)).json()) as any).data;
  assert.equal(offSub.score, 2);
  assert.equal(offSub.maxScore, 8);
  assert.equal(offSub.wrongPenaltyTotal, 0);
  assert.equal(offSub.disqualifiedBlankRule, false);

  // 19. Exact replay after config change preserves authoritative result & snapshot
  const offReplay = ((await (await req('/api/attempts/submit', offSubmitPayload)).json()) as any).data;
  assert.equal(offReplay.replayed, true);
  assert.equal(offReplay.score, 2);
  assert.equal(offReplay.markingRulesSnapshot.wrongPenaltyNum, 0);

  // Score gt_e_pen: 0 correct, 1 wrong (-2 * 1/3 = -2/3), 2 explicit E (-2 * 1/4 * 2 = -1), 1 blank (0, 25% > 10% disq!) => -5/3 = -1.67
  const ePenSub = ((await (await req('/api/attempts/submit', {
    examId: 'ex_w21a__gt_e_pen',
    clientAttemptId: startEPen.clientAttemptId,
    answers: [
      { questionId: 'gt_e_pen_0', selected: 'A' }, // wrong: -2/3
      { questionId: 'gt_e_pen_1', selected: 'E' }, // E: -0.5
      { questionId: 'gt_e_pen_2', selected: 'E' }, // E: -0.5
      { questionId: 'gt_e_pen_3', selected: '' },  // blank: 0, disq (1/4 = 25% > 10%)
    ],
  })).json()) as any).data;
  assert.equal(ePenSub.score, -1.67);
  assert.equal(ePenSub.wrongPenaltyTotal, 0.67);
  assert.equal(ePenSub.explicitEPenaltyTotal, 1);
  assert.equal(ePenSub.blankPenaltyTotal, 0);
  assert.equal(ePenSub.explicitECount, 2);
  assert.equal(ePenSub.unmarkedCount, 1);
  assert.equal(ePenSub.disqualifiedBlankRule, true);
});

test('W2.1A: eligible sessionless generated submission applies test rules & large list avoids N+1 DB queries', async () => {
  const db = new LocalD1();
  const req = makeHarness(db);

  db.sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, negative_marking_text, negative_marking_value, marking_rules_json, publish_mode)
       VALUES ('ex_w21a_n1', 'Scale Exam', 'General', 60, 4, '1/2', 0.5, ?, 'live')`
    )
    .run(JSON.stringify({ totalMarks: 8, questionCount: 4, marksPerQuestionNum: 2, marksPerQuestionDen: 1, wrongPenaltyNum: 1, wrongPenaltyDen: 2, wrongPenaltyText: '1/2', omrFifthOptionEnabled: true, extraMinutesForE: 10 }));

  const qs = Array.from({ length: 4 }, (_, i) => makeBilingualQuestion(i));
  const ins = db.sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, time_limit_minutes, marking_rules_json)
     VALUES (?, 'ex_w21a_n1', 'Scale Exam', ?, ?, ?, 'live', 4, ?, ?, ?)`
  );
  // Seed 2 tests first and measure query count
  ins.run('gt_n1_0', 'Test 1', 'T1', 1000, JSON.stringify(qs), 0, JSON.stringify({ wrongPenalty: '0', omrFifthOptionEnabled: false }));
  ins.run('gt_n1_1', 'Test 2', 'T2', 2000, JSON.stringify(qs), 45, '{}');

  db.queryCount = 0;
  const res2 = await req('/api/exams/ex_w21a_n1/tests');
  assert.equal(res2.status, 200);
  const queriesFor2 = db.queryCount;

  // Seed 28 more tests (30 total) and confirm constant query count (no per-test N+1)
  for (let i = 2; i < 30; i++) {
    ins.run(`gt_n1_${i}`, `Test ${i + 1}`, `T${i + 1}`, 3000 + i, JSON.stringify(qs), 0, '{}');
  }
  db.queryCount = 0;
  const res30 = await req('/api/exams/ex_w21a_n1/tests');
  assert.equal(res30.status, 200);
  const body30 = (await res30.json()) as any;
  assert.equal(body30.data.length, 30);
  assert.equal(db.queryCount, queriesFor2, 'GET /api/exams/:id/tests must stay O(1) DB queries regardless of test count');

  // 18. Eligible sessionless generated submission (admin/practice) honors test-level override (wrongPenalty: "0", omr: false)
  const adminSub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w21a_n1__gt_n1_0',
      clientAttemptId: 'sess_less_admin_1',
      answers: [
        { questionId: 'gt_n1_0_0', selected: 'B' }, // +2
        { questionId: 'gt_n1_0_1', selected: 'A' }, // wrong, 0 penalty from test override (NOT exam 1/2!)
      ],
    },
    { admin: true }
  )).json()) as any).data;
  assert.equal(adminSub.score, 2);
  assert.equal(adminSub.wrongPenaltyTotal, 0);
  assert.equal(adminSub.markingRulesSnapshot.wrongPenaltyNum, 0);
  assert.equal(adminSub.markingRulesSnapshot.omrFifthOptionEnabled, false);

  // Legacy session without marking_rules_snapshot_json preserves historical negative_marking_value (0.25) AND keeps test OMR
  const now = Date.now();
  db.sqlite
    .prepare(
      `INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at, questions_json, negative_marking_value, session_instance_id, marking_rules_snapshot_json)
       VALUES ('uid_a_ex_w21a_n1__gt_n1_1', 'uid_a', 'ex_w21a_n1__gt_n1_1', ?, 3300, 0, 'RUNNING', ?, ?, 0.25, 'legacy_inst_w21a', '')`
    )
    .run(now, now, JSON.stringify(qs.map((q, idx) => ({ ...q, id: `gt_n1_1_${idx}` }))));
  const legacySub = ((await (await req('/api/attempts/submit', {
    examId: 'ex_w21a_n1__gt_n1_1',
    clientAttemptId: 'legacy_inst_w21a',
    sessionInstanceId: 'legacy_inst_w21a',
    answers: [
      { questionId: 'gt_n1_1_0', selected: 'B' }, // +2
      { questionId: 'gt_n1_1_1', selected: 'A' }, // wrong: -2 * 0.25 = -0.5 (preserved historical 0.25!)
      { questionId: 'gt_n1_1_2', selected: 'E' }, // explicit E allowed because test inherits exam OMR=true
      { questionId: 'gt_n1_1_3', selected: '' },
    ],
  })).json()) as any).data;
  assert.equal(legacySub.score, 1.5);
  assert.equal(legacySub.wrongPenaltyTotal, 0.5);
  assert.equal(legacySub.explicitECount, 1);
  assert.equal(legacySub.markingRulesSnapshot.omrFifthOptionEnabled, true);
});

// ============================================================================
// W2.2 — Server-Authoritative Tutor Mode Competitive Isolation Regressions
// ============================================================================

function seedW22Fixtures(sqlite: DatabaseSync) {
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO exams (
         id, exam_name, category, question_count, time_limit_minutes, publish_mode,
         enable_full_tests, enable_topic_tests, enable_pyq_tests, access_rule, free_mock_limit,
         negative_marking_value, marking_rules_json
       ) VALUES (?, ?, ?, ?, ?, 'live', 1, 1, 1, ?, ?, ?, ?)`
    )
    .run(
      'ex_w22',
      'RAS Pre W22',
      'RAS',
      4,
      30,
      'free',
      0,
      0.5,
      JSON.stringify({
        marksPerQuestionNum: 2,
        marksPerQuestionDen: 1,
        wrongPenaltyNum: 1,
        wrongPenaltyDen: 3,
        omrFifthOptionEnabled: true,
        explicitEPenaltyNum: 0,
        explicitEPenaltyDen: 1,
        blankPenaltyNum: 1,
        blankPenaltyDen: 3,
        disqualifyBlankPct: 100,
        extraMinutesForE: 5,
      })
    );

  // Build a 4-question paper where B, C, A, D are correct answers.
  const qs = JSON.stringify([
    { id: 'raw_0', questionText: 'W22 Q0', optionA: 'A0', optionB: 'B0', optionC: 'C0', optionD: 'D0', correctAnswer: 'B', explanation: 'Exp 0', explanationHi: 'व्याख्या 0', explanationImageUrl: 'https://img.eve.test/e0.png', topic: 'Polity' },
    { id: 'raw_1', questionText: 'W22 Q1', optionA: 'A1', optionB: 'B1', optionC: 'C1', optionD: 'D1', correctAnswer: 'C', explanation: 'Exp 1', explanationHi: 'व्याख्या 1', topic: 'History' },
    { id: 'raw_2', questionText: 'W22 Q2', optionA: 'A2', optionB: 'B2', optionC: 'C2', optionD: 'D2', correctAnswer: 'A', explanation: 'Exp 2', explanationHi: 'व्याख्या 2', topic: 'Geography' },
    { id: 'raw_3', questionText: 'W22 Q3', optionA: 'A3', optionB: 'B3', optionC: 'C3', optionD: 'D3', correctAnswer: 'D', explanation: 'Exp 3', explanationHi: 'व्याख्या 3', topic: 'Economy' },
  ]);

  const insTest = sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at)
     VALUES (?, 'ex_w22', 'RAS Pre W22', ?, ?, ?, 'live', 4, 20, ?, ?)`
  );
  insTest.run('gt_w22_topic', '1', 'Polity Topic W22', 'topic', qs, now);
  insTest.run('gt_w22_pyq', '2', 'PYQ 2024 W22', 'pyq', qs, now);
  insTest.run('gt_w22_full', '3', 'Full Mock W22', 'full', qs, now);
  insTest.run('gt_w22_topic_2', '4', 'History Topic W22', 'topic', qs, now);

  sqlite
    .prepare(
      `INSERT INTO premium_gates (id, free_attempts_per_test, lock_explanations, lock_topic_tests, lock_pyq_tests, updated_at)
       VALUES ('default', 1, 0, 0, 0, ?)
       ON CONFLICT(id) DO UPDATE SET free_attempts_per_test = 1, lock_explanations = 0, lock_topic_tests = 0, lock_pyq_tests = 0`
    )
    .run(now);
}

test('W2.2 (01–17, 23–25): Topic/PYQ tutor isolation, full-paper scoring, history, leaderboard/percentile isolation, allowance/bonus/lock preservation, replay, pause/resume & non-tutor counted=0', async () => {
  const db = new LocalD1();
  seedW22Fixtures(db.sqlite);
  const req = makeHarness(db);

  // Seed 10 competitive peers on Topic test so percentile is ready when counted=1 peers >= 10
  const seedNow = Date.now();
  const insPeer = db.sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted)
     VALUES (?, ?, 'Peer', 'ex_w22__gt_w22_topic', 'Polity Topic W22', 'RAS', ?, 4, 2, 0, 2, ?, 60, 1)`
  );
  for (let i = 0; i < 10; i++) {
    const pUid = `peer_w22_${i}`;
    db.sqlite.prepare(`INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, 'Peer', 1, 1)`).run(pUid, `${pUid}@eve.test`);
    insPeer.run(`peer_att_${i}`, pUid, i * 0.5, seedNow - 10000 + i);
  }

  // 04. Full mock tutor request remains forbidden & leaves eligibility unchanged
  const fullStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_full' }, { clientVersion: '3' })).json()) as any).data;
  const fullTutorRes = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_full', generatedTestId: 'gt_w22_full', sessionInstanceId: fullStart.clientAttemptId, questionId: fullStart.questions[0].id, selectedAnswer: 'A' },
    { clientVersion: '3' }
  );
  assert.equal(fullTutorRes.status, 403);
  assert.equal(((await fullTutorRes.json()) as any).code, 'TUTOR_MODE_FORBIDDEN');
  assert.equal(
    Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_full'").get() as any).tutor_assisted),
    0
  );

  // 03. Competitive attempt WITHOUT tutor assistance remains counted=1 with leaderboard + percentile
  const fullSubRes = await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_full',
      clientAttemptId: fullStart.clientAttemptId,
      sessionInstanceId: fullStart.clientAttemptId,
      answers: [
        { questionId: fullStart.questions[0].id, selected: 'B' },
        { questionId: fullStart.questions[1].id, selected: 'C' },
        { questionId: fullStart.questions[2].id, selected: 'E' },
        { questionId: fullStart.questions[3].id, selected: 'E' },
      ],
    },
    { clientVersion: '3' }
  );
  assert.equal(fullSubRes.status, 200);
  const fullSub = ((await fullSubRes.json()) as any).data;
  assert.equal(fullSub.counted, 1);
  assert.equal(fullSub.tutorAssisted, false);
  assert.equal(fullSub.score, 4);
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM leaderboard WHERE exam_id = 'ex_w22__gt_w22_full' AND user_id = 'uid_a'").get() as any).n), 1);

  // 01 & 23. Topic-Wise: rejected tutor check (bad option / unknown question) leaves session unassisted
  const topicStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { clientVersion: '3' })).json()) as any).data;
  const badOptTutor = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId, questionId: topicStart.questions[0].id, selectedAnswer: 'E' },
    { clientVersion: '3' }
  );
  assert.equal(badOptTutor.status, 400);
  const badQTutor = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId, questionId: 'nonexistent_q', selectedAnswer: 'A' },
    { clientVersion: '3' }
  );
  assert.equal(badQTutor.status, 404);
  assert.equal(
    Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted),
    0
  );

  // 01, 07, 16. Valid Topic-Wise tutor check persists tutor_assisted=1, repeated call is idempotent, pause/resume preserves it
  const tutor1Res = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId, questionId: topicStart.questions[0].id, selectedAnswer: 'A' },
    { clientVersion: '3' }
  );
  assert.equal(tutor1Res.status, 200);
  const tutor1 = ((await tutor1Res.json()) as any).data;
  assert.equal(tutor1.correctAnswer, 'B');
  assert.equal(tutor1.tutorAssisted, true);
  const firstAssistedAt = Number((db.sqlite.prepare("SELECT tutor_assisted_at FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted_at);
  assert.ok(firstAssistedAt > 0);

  // Repeated tutor check writes nothing (tutor_assisted_at unchanged and 0 write statements; baseline reads = 9)
  const qBeforeRepeat = db.queryCount;
  const tutorRepeatRes = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId, questionId: topicStart.questions[0].id, selectedAnswer: 'B' },
    { clientVersion: '3' }
  );
  assert.equal(tutorRepeatRes.status, 200);
  assert.equal(
    Number((db.sqlite.prepare("SELECT tutor_assisted_at FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted_at),
    firstAssistedAt
  );
  assert.ok(db.queryCount - qBeforeRepeat <= 9, `Expected repeated tutor check to skip write, queries=${db.queryCount - qBeforeRepeat}`);

  // Pause + Resume preserves tutor_assisted=1
  assert.equal((await req('/api/attempts/pause', { examId: 'ex_w22__gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId }, { clientVersion: '3' })).status, 200);
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 1);
  assert.equal((await req('/api/attempts/resume', { examId: 'ex_w22__gt_w22_topic', sessionInstanceId: topicStart.clientAttemptId }, { clientVersion: '3' })).status, 200);
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 1);

  // 08–14. Submit ONLY 2 answers (omit Q2, Q3) -> MUST score FULL 4-question paper with frozen negative/blank/Option-E rules!
  // Q0: 'B' (+2), Q1: 'A' (wrong, -2/3), Q2: omitted blank (-2/3), Q3: 'E' (0) => net = +2 - 4/3 = 2/3 = 0.67
  const overallBefore = db.sqlite.prepare("SELECT score, tests_taken FROM overall_leaderboard WHERE user_id = 'uid_a'").get() as any;
  const lbTopicBefore = Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM leaderboard WHERE exam_id = 'ex_w22__gt_w22_topic'").get() as any).n);
  const analyticsBefore = Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM admin_analytics_exams WHERE exam_id = 'ex_w22__gt_w22_topic'").get() as any).n);

  const assistedSubRes = await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic',
      clientAttemptId: topicStart.clientAttemptId,
      sessionInstanceId: topicStart.clientAttemptId,
      answers: [
        { questionId: topicStart.questions[0].id, selected: 'B' },
        { questionId: topicStart.questions[1].id, selected: 'A' },
        { questionId: topicStart.questions[3].id, selected: 'E' },
      ],
    },
    { clientVersion: '3' }
  );
  assert.equal(assistedSubRes.status, 200);
  const assistedSub = ((await assistedSubRes.json()) as any).data;
  assert.equal(assistedSub.counted, 0);
  assert.equal(assistedSub.tutorAssisted, true);
  assert.equal(assistedSub.total, 4, 'Assisted submission must evaluate full paper, not practice subset');
  assert.equal(assistedSub.correct, 1);
  assert.equal(assistedSub.wrong, 1);
  assert.equal(assistedSub.unattempted, 2);
  assert.equal(assistedSub.explicitECount, 1);
  assert.equal(assistedSub.unmarkedCount, 1);
  assert.equal(assistedSub.score, 0.67);
  assert.equal(assistedSub.percentile, null, 'Assisted attempt must not report misleading competitive percentile');
  assert.equal(assistedSub.peerCount, 0);
  assert.equal(assistedSub.percentileReady, false);

  // Zero leaderboard / overall / analytics mutation
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM leaderboard WHERE exam_id = 'ex_w22__gt_w22_topic'").get() as any).n), lbTopicBefore);
  const overallAfter = db.sqlite.prepare("SELECT score, tests_taken FROM overall_leaderboard WHERE user_id = 'uid_a'").get() as any;
  assert.deepEqual(overallAfter, overallBefore);
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM admin_analytics_exams WHERE exam_id = 'ex_w22__gt_w22_topic'").get() as any).n), analyticsBefore);

  // 11. Peer percentile for competitive peers is completely unaffected by assisted attempt
  const peerDetail = ((await (await req('/api/attempts/detail/peer_att_5', undefined, { uid: 'peer_w22_5' })).json()) as any).data;
  assert.equal(peerDetail.peerCount, 10, 'Assisted attempt must not join percentile peer population');

  // 09, 17. Personal history, detail, and duplicate submit replay stay consistent
  const hist = ((await (await req('/api/attempts?limit=10')).json()) as any).data;
  const histRow = hist.find((a: any) => a.id === assistedSub.attemptId);
  assert.ok(histRow, 'Assisted attempt must appear in personal history');
  assert.equal(histRow.counted, 0);
  assert.equal(histRow.tutorAssisted, true);
  assert.equal(histRow.percentile, null);
  assert.equal(histRow.percentileReady, false);

  const detailRow = ((await (await req(`/api/attempts/detail/${assistedSub.attemptId}`)).json()) as any).data;
  assert.equal(detailRow.counted, 0);
  assert.equal(detailRow.tutorAssisted, true);
  assert.equal(detailRow.percentile, null);

  const replaySub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic',
      clientAttemptId: topicStart.clientAttemptId,
      sessionInstanceId: topicStart.clientAttemptId,
      answers: [
        { questionId: topicStart.questions[0].id, selected: 'B' },
        { questionId: topicStart.questions[1].id, selected: 'A' },
        { questionId: topicStart.questions[3].id, selected: 'E' },
      ],
    },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(replaySub.replayed, true);
  assert.equal(replaySub.attemptId, assistedSub.attemptId);
  assert.equal(replaySub.counted, 0);
  assert.equal(replaySub.tutorAssisted, true);
  assert.equal(replaySub.percentile, null);

  // 12, 14, 15. Free competitive allowance unchanged & NO lock created or refreshed
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM attempt_locks WHERE user_id = 'uid_a' AND exam_id = 'ex_w22__gt_w22_topic'").get() as any).n), 0);
  const lockCheck = ((await (await req('/api/attempts/locks/ex_w22__gt_w22_topic')).json()) as any).data;
  assert.equal(lockCheck.hasLock, false);
  assert.equal(lockCheck.timestamp, null);
  const allLocks = ((await (await req('/api/attempts/locks')).json()) as any).data;
  assert.ok(!allLocks.includes('ex_w22__gt_w22_topic'));

  // Student can still start & submit a legitimate clean competitive attempt on the same topic test!
  const cleanStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { clientVersion: '3' })).json()) as any).data;
  assert.ok(cleanStart.clientAttemptId && cleanStart.clientAttemptId !== topicStart.clientAttemptId);
  const cleanSub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic',
      clientAttemptId: cleanStart.clientAttemptId,
      sessionInstanceId: cleanStart.clientAttemptId,
      answers: [
        { questionId: cleanStart.questions[0].id, selected: 'B' },
        { questionId: cleanStart.questions[1].id, selected: 'C' },
        { questionId: cleanStart.questions[2].id, selected: 'A' },
        { questionId: cleanStart.questions[3].id, selected: 'D' },
      ],
    },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(cleanSub.counted, 1);
  assert.equal(cleanSub.tutorAssisted, false);
  assert.equal(cleanSub.score, 8);
  assert.equal(cleanSub.peerCount, 11);
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM attempt_locks WHERE user_id = 'uid_a' AND exam_id = 'ex_w22__gt_w22_topic'").get() as any).n), 1);
  const lockedNow = ((await (await req('/api/attempts/locks/ex_w22__gt_w22_topic')).json()) as any).data;
  assert.equal(lockedNow.hasLock, true);

  // 13. Bonus attempt NOT consumed by assisted submission
  db.sqlite
    .prepare(
      `INSERT INTO user_bonus_attempts (id, user_id, exam_id, delta, consumed_count, reason, created_by, created_at)
       VALUES ('bon_w22', 'uid_a', 'ex_w22__gt_w22_topic', 1, 0, 'support', 'admin', ?)`
    )
    .run(Date.now());
  const bonusStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { clientVersion: '3' })).json()) as any).data;
  assert.equal(
    (await req('/api/attempts/tutor-check', { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bonusStart.clientAttemptId, questionId: bonusStart.questions[0].id, selectedAnswer: 'A' }, { clientVersion: '3' })).status,
    200
  );
  const bonusAssistedSub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic',
      clientAttemptId: bonusStart.clientAttemptId,
      sessionInstanceId: bonusStart.clientAttemptId,
      answers: [{ questionId: bonusStart.questions[0].id, selected: 'B' }],
    },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(bonusAssistedSub.counted, 0);
  assert.equal(bonusAssistedSub.tutorAssisted, true);
  assert.equal(Number((db.sqlite.prepare("SELECT consumed_count FROM user_bonus_attempts WHERE id = 'bon_w22'").get() as any).consumed_count), 0);

  // 02, 05, 06. PYQ tutor check with explanation lock STILL classifies assistance & protects premium-only content
  db.sqlite.prepare("UPDATE premium_gates SET lock_explanations = 1, lock_pyq_tests = 0 WHERE id = 'default'").run();
  const pyqStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_pyq' }, { clientVersion: '3' })).json()) as any).data;
  const pyqTutor = ((await (await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_pyq', generatedTestId: 'gt_w22_pyq', sessionInstanceId: pyqStart.clientAttemptId, questionId: pyqStart.questions[0].id, selectedAnswer: 'A' },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(pyqTutor.correctAnswer, 'B');
  assert.equal(pyqTutor.explanationsLocked, true);
  assert.equal(pyqTutor.explanation, '');
  assert.equal(pyqTutor.explanationHi, '');
  assert.equal(pyqTutor.explanationImageUrl, '');
  assert.equal(pyqTutor.tutorAssisted, true);
  const pyqSub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_pyq',
      clientAttemptId: pyqStart.clientAttemptId,
      sessionInstanceId: pyqStart.clientAttemptId,
      answers: [{ questionId: pyqStart.questions[0].id, selected: 'B' }],
    },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(pyqSub.counted, 0);
  assert.equal(pyqSub.tutorAssisted, true);
  assert.equal(pyqSub.explanationsLocked, true);
  assert.equal(pyqSub.answers[0].explanation, '');

  // Lock PYQ tests completely -> free user gets 403 PREMIUM_REQUIRED
  db.sqlite.prepare("UPDATE premium_gates SET lock_pyq_tests = 1 WHERE id = 'default'").run();
  const lockedPyqRes = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_pyq', generatedTestId: 'gt_w22_pyq', questionId: 'gt_w22_pyq_0', selectedAnswer: 'A' },
    { clientVersion: '3' }
  );
  assert.equal(lockedPyqRes.status, 403);
  assert.equal(((await lockedPyqRes.json()) as any).code, 'PREMIUM_REQUIRED');

  // 24. Existing non-tutor counted=0 (late submission: 20m + 5m extraMinutesForE = 1500s; +61s grace = 1561s) semantics remain intact
  db.sqlite.prepare("UPDATE premium_gates SET lock_explanations = 0, lock_pyq_tests = 0 WHERE id = 'default'").run();
  const lateStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic_2' }, { clientVersion: '3' })).json()) as any).data;
  db.sqlite
    .prepare("UPDATE attempt_sessions SET accumulated_active_seconds = 1561, last_resumed_at = 0 WHERE id = 'uid_a_ex_w22__gt_w22_topic_2'")
    .run();
  const lateSub = ((await (await req(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic_2',
      clientAttemptId: lateStart.clientAttemptId,
      sessionInstanceId: lateStart.clientAttemptId,
      answers: [{ questionId: lateStart.questions[0].id, selected: 'B' }],
    },
    { clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(lateSub.counted, 0);
  assert.equal(lateSub.tutorAssisted, false);
  assert.equal(((await (await req('/api/attempts/locks/ex_w22__gt_w22_topic_2')).json()) as any).data.hasLock, true);

  // 25. Legacy X-Eve-Client: 2 client without sessionInstanceId still works cleanly on active session
  const legacyStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { uid: 'uid_b', clientVersion: '2' })).json()) as any).data;
  const legacyTutor = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', questionId: legacyStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_b', clientVersion: '2' }
  );
  assert.equal(legacyTutor.status, 200);
  const legacySub = ((await (await req(
    '/api/attempts/submit',
    { examId: 'ex_w22__gt_w22_topic', clientAttemptId: legacyStart.clientAttemptId, answers: [{ questionId: legacyStart.questions[0].id, selected: 'B' }] },
    { uid: 'uid_b', clientVersion: '2' }
  )).json()) as any).data;
  assert.equal(legacySub.counted, 0);
  assert.equal(legacySub.tutorAssisted, true);
});

test('W2.2 (18–22): Deterministic concurrency barriers, stale session, cross-account isolation & fail-closed DB failure', async () => {
  const db = new LocalD1();
  seedW22Fixtures(db.sqlite);
  const req = makeHarness(db);

  // 21. Cross-account isolation: Bob's tutor check cannot affect Alice's session
  const aliceStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { uid: 'uid_a', clientVersion: '3' })).json()) as any).data;
  const bobStart = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { uid: 'uid_b', clientVersion: '3' })).json()) as any).data;
  const bobCrossTutor = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: aliceStart.clientAttemptId, questionId: aliceStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_b', clientVersion: '3' }
  );
  assert.equal(bobCrossTutor.status, 409);
  assert.equal(((await bobCrossTutor.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_a_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 0);

  // 22. Failed durable classification returns 500 and NEVER discloses correctAnswer
  db.failPattern = 'SET tutor_assisted = 1';
  const failTutor = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bobStart.clientAttemptId, questionId: bobStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_b', clientVersion: '3' }
  );
  db.failPattern = '';
  assert.equal(failTutor.status, 500);
  const failBody = (await failTutor.json()) as any;
  assert.equal(failBody.code, 'TUTOR_CLASSIFICATION_FAILED');
  assert.equal(failBody.data, undefined);
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_b_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 0);

  // 19. Concurrent duplicate tutor calls on same session: both succeed cleanly with 0 duplicate contamination
  const [dup1, dup2] = await Promise.all([
    req('/api/attempts/tutor-check', { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bobStart.clientAttemptId, questionId: bobStart.questions[0].id, selectedAnswer: 'A' }, { uid: 'uid_b', clientVersion: '3' }),
    req('/api/attempts/tutor-check', { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bobStart.clientAttemptId, questionId: bobStart.questions[1].id, selectedAnswer: 'B' }, { uid: 'uid_b', clientVersion: '3' }),
  ]);
  assert.equal(dup1.status, 200);
  assert.equal(dup2.status, 200);
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_b_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 1);

  // 20. Stale session instance after submit/replacement is rejected with 409 and cannot contaminate replacement session
  const bobSub1 = ((await (await req(
    '/api/attempts/submit',
    { examId: 'ex_w22__gt_w22_topic', clientAttemptId: bobStart.clientAttemptId, sessionInstanceId: bobStart.clientAttemptId, answers: [{ questionId: bobStart.questions[0].id, selected: 'B' }] },
    { uid: 'uid_b', clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(bobSub1.counted, 0);
  assert.equal(bobSub1.tutorAssisted, true);

  // Stale request against completed session (no active session now)
  const staleNoSess = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bobStart.clientAttemptId, questionId: bobStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_b', clientVersion: '3' }
  );
  assert.equal(staleNoSess.status, 409);
  assert.equal(((await staleNoSess.json()) as any).code, 'SESSION_INSTANCE_MISMATCH');

  // Stale request against replacement session
  const bobStart2 = ((await (await req('/api/attempts/start', { examId: 'ex_w22__gt_w22_topic' }, { uid: 'uid_b', clientVersion: '3' })).json()) as any).data;
  const staleReplace = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: bobStart.clientAttemptId, questionId: bobStart2.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_b', clientVersion: '3' }
  );
  assert.equal(staleReplace.status, 409);
  assert.equal(Number((db.sqlite.prepare("SELECT tutor_assisted FROM attempt_sessions WHERE id = 'uid_b_ex_w22__gt_w22_topic'").get() as any).tutor_assisted), 0);

  // 18. Deterministic concurrency barrier: submit reads tutor_assisted=0, tutor-check commits tutor_assisted=1 BEFORE submit batch runs.
  // Submit MUST auto-re-evaluate as assisted (counted=0, tutorAssisted=true, 0 leaderboard rows)!
  let submitBatchEntered!: () => void;
  const submitBatchReady = new Promise<void>((r) => { submitBatchEntered = r; });
  let releaseSubmitBatch!: () => void;
  const submitBatchGate = new Promise<void>((r) => { releaseSubmitBatch = r; });
  let gatedOnce = false;
  const barrierDb: any = {
    prepare: (sql: string) => db.prepare(sql),
    async batch(stmts: any[]) {
      if (!gatedOnce) {
        gatedOnce = true;
        submitBatchEntered();
        await submitBatchGate;
      }
      return db.batch(stmts);
    },
  };
  const barrierReq = makeHarness(barrierDb);

  const raceSubmitPromise = barrierReq(
    '/api/attempts/submit',
    {
      examId: 'ex_w22__gt_w22_topic',
      clientAttemptId: aliceStart.clientAttemptId,
      sessionInstanceId: aliceStart.clientAttemptId,
      answers: [
        { questionId: aliceStart.questions[0].id, selected: 'B' },
        { questionId: aliceStart.questions[1].id, selected: 'C' },
      ],
    },
    { uid: 'uid_a', clientVersion: '3' }
  );
  await submitBatchReady;
  const raceTutorRes = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: aliceStart.clientAttemptId, questionId: aliceStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_a', clientVersion: '3' }
  );
  assert.equal(raceTutorRes.status, 200);
  releaseSubmitBatch();
  const raceSubRes = await raceSubmitPromise;
  assert.equal(raceSubRes.status, 200);
  const raceSub = ((await raceSubRes.json()) as any).data;
  assert.equal(raceSub.counted, 0, 'Racing submit after tutor commit MUST NOT receive competitive credit');
  assert.equal(raceSub.tutorAssisted, true);
  assert.equal(raceSub.percentile, null);
  assert.equal(Number((db.sqlite.prepare("SELECT COUNT(*) AS n FROM leaderboard WHERE exam_id = 'ex_w22__gt_w22_topic' AND user_id = 'uid_a'").get() as any).n), 0);

  // Reverse race: submit commits FIRST, late tutor-check sees deleted session -> 409 SESSION_INVALID, no answer disclosed!
  const lateTutorRes = await req(
    '/api/attempts/tutor-check',
    { examId: 'ex_w22__gt_w22_topic', generatedTestId: 'gt_w22_topic', sessionInstanceId: aliceStart.clientAttemptId, questionId: aliceStart.questions[0].id, selectedAnswer: 'A' },
    { uid: 'uid_a', clientVersion: '3' }
  );
  assert.equal(lateTutorRes.status, 409);
  assert.equal(((await lateTutorRes.json()) as any).data, undefined);
});

test('W2.2 (26 & 28): Pre-0075 historical attempts upgrade cleanly & sessionless tutor taints subsequent /start (plus first_n_free paywall preserved)', async () => {
  // 26. Build pre-0075 schema strictly through migration 0074 so future append-only migrations (>= 0075) never leak into this fixture.
  const sqlite = new DatabaseSync(':memory:');
  sqlite.exec('PRAGMA foreign_keys = ON');
  const migDir = new URL('../migrations/', import.meta.url);
  const isBefore0075 = (name: string) => {
    const m = /^(\d+)_/.exec(name);
    return name.endsWith('.sql') && m !== null && Number(m[1]) < 75;
  };
  const pre0075Files = readdirSync(migDir).filter(isBefore0075).sort();
  assert.ok(pre0075Files.includes('0001_initial_schema.sql'));
  assert.ok(pre0075Files.includes('0074_phase2_performance_indexes.sql'));
  assert.equal(isBefore0075('0075_tutor_attempt_isolation.sql'), false);
  assert.equal(isBefore0075('0076_future_migration.sql'), false);
  for (const name of pre0075Files) {
    sqlite.exec(readFileSync(new URL(name, migDir), 'utf8'));
  }
  assert.equal(
    sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'tutor_assistance_records'").get(),
    undefined,
    'Pre-0075 schema must not contain tutor_assistance_records'
  );
  assert.equal(
    sqlite.prepare('PRAGMA table_info(attempts)').all().some((c: any) => c.name === 'tutor_assisted'),
    false,
    'Pre-0075 schema must not contain attempts.tutor_assisted'
  );
  const now = Date.now();
  sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('uid_hist', 'h@eve.test', 'Hist', ?, ?)").run(now, now);
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, access_rule, free_mock_limit, enable_full_tests, enable_topic_tests, enable_pyq_tests) VALUES ('ex_hist', 'Hist Exam', 'RAS', 1, 15, 'live', 'first_n_free', 1, 1, 1, 1)").run();
  const qs = JSON.stringify([{ id: 'hq0', questionText: 'HQ0', optionA: 'A', optionB: 'B', optionC: 'C', optionD: 'D', correctAnswer: 'A', explanation: 'Exp', topic: 'T' }]);
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at) VALUES ('gt_h1', 'ex_hist', 'Hist Exam', '1', 'Topic H1', 'topic', 'live', 1, 15, ?, ?)").run(qs, now);
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at) VALUES ('gt_h2', 'ex_hist', 'Hist Exam', '2', 'Topic H2', 'topic', 'live', 1, 15, ?, ?)").run(qs, now);
  sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted)
     VALUES ('hist_att_1', 'uid_hist', 'Hist', 'ex_hist__gt_h1', 'Topic H1', 'RAS', 1, 1, 1, 0, 0, ?, 30, 'hist_c1', 1)`
  ).run(now - 5000);
  sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted)
     VALUES ('hist_att_0', 'uid_hist', 'Hist', 'ex_hist__gt_h1', 'Topic H1', 'RAS', 0, 1, 0, 0, 1, ?, 30, 'hist_c0', 0)`
  ).run(now - 4000);

  // Apply 0075 migration
  sqlite.exec(readFileSync(new URL('0075_tutor_attempt_isolation.sql', migDir), 'utf8'));
  assert.equal(Number((sqlite.prepare("SELECT tutor_assisted FROM attempts WHERE id = 'hist_att_1'").get() as any).tutor_assisted), 0);
  assert.equal(Number((sqlite.prepare("SELECT tutor_assisted FROM attempts WHERE id = 'hist_att_0'").get() as any).tutor_assisted), 0);

  const histDb: any = {
    prepare: (sql: string) => ({
      params: [] as any[],
      bind(...args: any[]) { this.params = args; return this; },
      async first() { return sqlite.prepare(sql).get(...this.params) ?? null; },
      async all() { return { results: sqlite.prepare(sql).all(...this.params), success: true }; },
      async run() { const r = sqlite.prepare(sql).run(...this.params); return { success: true, meta: { changes: Number(r.changes) } }; },
      execute() { const r = sqlite.prepare(sql).run(...this.params); return { success: true, meta: { changes: Number(r.changes) } }; },
    }),
    async batch(stmts: any[]) {
      sqlite.exec('BEGIN');
      try { const out = stmts.map((s) => s.execute()); sqlite.exec('COMMIT'); return out; }
      catch (e) { sqlite.exec('ROLLBACK'); throw e; }
    },
  };
  const histReq = makeHarness(histDb);

  const d1 = ((await (await histReq('/api/attempts/detail/hist_att_1', undefined, { uid: 'uid_hist' })).json()) as any).data;
  assert.equal(d1.counted, 1);
  assert.equal(d1.tutorAssisted, false);
  const d0 = ((await (await histReq('/api/attempts/detail/hist_att_0', undefined, { uid: 'uid_hist' })).json()) as any).data;
  assert.equal(d0.counted, 0);
  assert.equal(d0.tutorAssisted, false);

  // 28. Sessionless tutor-check succeeds (legacy compatibility), records durable taint, and subsequent /start inherits tutor_assisted=1!
  sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('uid_sless', 'sl@eve.test', 'SL', ?, ?)").run(now, now);
  const slessTutor = await histReq(
    '/api/attempts/tutor-check',
    { examId: 'ex_hist__gt_h1', generatedTestId: 'gt_h1', questionId: 'hq0', selectedAnswer: 'B' },
    { uid: 'uid_sless', clientVersion: '2' }
  );
  assert.equal(slessTutor.status, 200);
  assert.equal(((await slessTutor.json()) as any).data.correctAnswer, 'A');
  assert.equal(Number((sqlite.prepare("SELECT COUNT(*) AS n FROM tutor_assistance_records WHERE user_id = 'uid_sless' AND exam_key = 'ex_hist__gt_h1'").get() as any).n), 1);

  const slessStart = ((await (await histReq('/api/attempts/start', { examId: 'ex_hist__gt_h1' }, { uid: 'uid_sless', clientVersion: '3' })).json()) as any).data;
  const slessSub = ((await (await histReq(
    '/api/attempts/submit',
    { examId: 'ex_hist__gt_h1', clientAttemptId: slessStart.clientAttemptId, sessionInstanceId: slessStart.clientAttemptId, answers: [{ questionId: slessStart.questions[0].id, selected: 'A' }] },
    { uid: 'uid_sless', clientVersion: '3' }
  )).json()) as any).data;
  assert.equal(slessSub.counted, 0, 'Sessionless tutor disclosure followed by /start MUST NOT grant competitive credit');
  assert.equal(slessSub.tutorAssisted, true);
  assert.equal(slessSub.percentile, null);

  // first_n_free paywall MUST NOT be bypassed by tutor-assisted attempt on gt_h1
  const blockedSecond = await histReq('/api/attempts/start', { examId: 'ex_hist__gt_h2' }, { uid: 'uid_sless', clientVersion: '3' });
  assert.equal(blockedSecond.status, 403);
  assert.equal(((await blockedSecond.json()) as any).code, 'PREMIUM_REQUIRED');

  sqlite.close();
});

// ============================================================================
// W2.3 — Authoritative Historical Result Breakdown & Sync Parity (01–30)
// ============================================================================

test('W2.3 (01–13): resolveHistoricalAttemptBreakdown matches exact BigInt scoring across all OMR, zero, negative, fractional, threshold & rounding cases', () => {
  const baseRules = (overrides: Record<string, unknown> = {}) => ({
    totalMarks: 0,
    questionCount: 10,
    marksPerQuestionNum: 2,
    marksPerQuestionDen: 1,
    wrongPenaltyNum: 1,
    wrongPenaltyDen: 3,
    wrongPenaltyText: '1/3',
    omrFifthOptionEnabled: true,
    explicitEPenaltyNum: 0,
    explicitEPenaltyDen: 1,
    explicitEPenaltyText: '0',
    blankPenaltyNum: 1,
    blankPenaltyDen: 3,
    blankPenaltyText: '1/3',
    disqualifyBlankPct: 10,
    extraMinutesForE: 5,
    ...overrides,
  });

  // 01. All-correct with non-unit marks (2 marks/Q, 5 Qs -> 10)
  const r01 = resolveHistoricalAttemptBreakdown({
    score: 10, total: 5, correct: 5, wrong: 0, unattempted: 0, unmarked_count: 0,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({ questionCount: 5, totalMarks: 10 })),
  });
  assert.ok(r01);
  assert.equal(r01.maxScore, 10);
  assert.equal(r01.positiveTotal, 10);
  assert.equal(r01.wrongPenaltyTotal, 0);
  assert.equal(r01.explicitECount, 0);
  assert.equal(r01.explicitEPenaltyTotal, 0);
  assert.equal(r01.blankPenaltyTotal, 0);
  assert.equal(r01.disqualifiedBlankRule, false);

  // 02. All-wrong negative score (4 Qs, 2 marks/Q, 1/4 penalty -> -2)
  const r02 = resolveHistoricalAttemptBreakdown({
    score: -2, total: 4, correct: 0, wrong: 4, unattempted: 0, unmarked_count: 0,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({ questionCount: 4, totalMarks: 8, wrongPenaltyNum: 1, wrongPenaltyDen: 4, wrongPenaltyText: '1/4' })),
  });
  assert.ok(r02);
  assert.equal(r02.positiveTotal, 0);
  assert.equal(r02.wrongPenaltyTotal, 2);

  // 03. Genuine zero score (1 correct +2, 4 wrong -0.5 each -> 0)
  const r03 = resolveHistoricalAttemptBreakdown({
    score: 0, total: 5, correct: 1, wrong: 4, unattempted: 0, unmarked_count: 0,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({ questionCount: 5, totalMarks: 10, wrongPenaltyNum: 1, wrongPenaltyDen: 4 })),
  });
  assert.ok(r03);
  assert.equal(r03.positiveTotal, 2);
  assert.equal(r03.wrongPenaltyTotal, 2);

  // 04 & 13. Exact 1/3 wrong + 1/4 Option E + 1/3 blank (independent rounding 2-0.67-0.5-0.67=0.16 vs final rational 1/6=0.17!)
  const r13 = resolveHistoricalAttemptBreakdown({
    score: 0.17, total: 4, correct: 1, wrong: 1, unattempted: 2, unmarked_count: 1,
    blank_penalty_total: 0.67, disqualified_blank_rule: 1,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 4, totalMarks: 8, explicitEPenaltyNum: 1, explicitEPenaltyDen: 4, explicitEPenaltyText: '1/4',
    })),
  });
  assert.ok(r13);
  assert.equal(r13.maxScore, 8);
  assert.equal(r13.positiveTotal, 2);
  assert.equal(r13.wrongPenaltyTotal, 0.67);
  assert.equal(r13.explicitECount, 1);
  assert.equal(r13.explicitEPenaltyTotal, 0.5);
  assert.equal(r13.unmarkedCount, 1);
  assert.equal(r13.blankPenaltyTotal, 0.67);
  assert.equal(r13.disqualifiedBlankRule, true);

  // 05 & 07. Explicit zero wrong penalty and zero Option E penalty
  const r05 = resolveHistoricalAttemptBreakdown({
    score: 4, total: 4, correct: 2, wrong: 1, unattempted: 1, unmarked_count: 0,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 4, totalMarks: 8, wrongPenaltyNum: 0, wrongPenaltyDen: 1, explicitEPenaltyNum: 0, explicitEPenaltyDen: 1,
    })),
  });
  assert.ok(r05);
  assert.equal(r05.wrongPenaltyTotal, 0);
  assert.equal(r05.explicitECount, 1);
  assert.equal(r05.explicitEPenaltyTotal, 0);

  // 06 & 08. Non-zero Option E penalty + mixed correct/wrong/E/blank
  const r06 = resolveHistoricalAttemptBreakdown({
    score: 0.83, total: 6, correct: 2, wrong: 1, unattempted: 3, unmarked_count: 1,
    blank_penalty_total: 0.67, disqualified_blank_rule: 1,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 6, totalMarks: 12, explicitEPenaltyNum: 1, explicitEPenaltyDen: 2, explicitEPenaltyText: '1/2',
    })),
  });
  // +4 - 2/3 - 2*1 - 2/3 = 4 - 7/3 = 5/3 = 1.67? Wait: 2E * 2 * 1/2 = 2 -> +4 - 0.6667 - 2 - 0.6667 = 0.67!
  // Verify mismatch guard rejects wrong stored score (0.83) and accepts exact (0.67)
  assert.equal(r06, null, 'Mismatched stored score must reject reconstruction instead of fabricating totals');
  const r06Ok = resolveHistoricalAttemptBreakdown({
    score: 0.67, total: 6, correct: 2, wrong: 1, unattempted: 3, unmarked_count: 1,
    blank_penalty_total: 0.67, disqualified_blank_rule: 1,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 6, totalMarks: 12, explicitEPenaltyNum: 1, explicitEPenaltyDen: 2, explicitEPenaltyText: '1/2',
    })),
  });
  assert.ok(r06Ok);
  assert.equal(r06Ok.explicitECount, 2);
  assert.equal(r06Ok.explicitEPenaltyTotal, 2);

  // 09. Blank disqualification EXACTLY at threshold (1/10 = 10% -> false, strict >)
  const r09 = resolveHistoricalAttemptBreakdown({
    score: 17.33, total: 10, correct: 9, wrong: 0, unattempted: 1, unmarked_count: 1,
    blank_penalty_total: 0.67, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({ questionCount: 10, totalMarks: 20, disqualifyBlankPct: 10 })),
  });
  assert.ok(r09);
  assert.equal(r09.disqualifiedBlankRule, false);

  // 10. Blank disqualification STRICTLY above threshold (2/10 = 20% > 10% -> true)
  const r10 = resolveHistoricalAttemptBreakdown({
    score: 14.67, total: 10, correct: 8, wrong: 0, unattempted: 2, unmarked_count: 2,
    blank_penalty_total: 1.33, disqualified_blank_rule: 1,
    marking_rules_snapshot_json: JSON.stringify(baseRules({ questionCount: 10, totalMarks: 20, disqualifyBlankPct: 10 })),
  });
  assert.ok(r10);
  assert.equal(r10.disqualifiedBlankRule, true);

  // 11. OMR disabled (unmarked does not incur blank penalty or disqualification; explicitECount must be 0)
  const r11 = resolveHistoricalAttemptBreakdown({
    score: 5.5, total: 5, correct: 3, wrong: 1, unattempted: 1, unmarked_count: 1,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 5, totalMarks: 10, wrongPenaltyNum: 1, wrongPenaltyDen: 4, omrFifthOptionEnabled: false,
    })),
  });
  assert.ok(r11);
  assert.equal(r11.explicitECount, 0);
  assert.equal(r11.blankPenaltyTotal, 0);
  assert.equal(r11.disqualifiedBlankRule, false);

  // 12. Fractional marks per question (5/4 = 1.25 marks/Q, 1/3 wrong -> +2.5 - 5/12 = 25/12 = 2.08)
  const r12 = resolveHistoricalAttemptBreakdown({
    score: 2.08, total: 4, correct: 2, wrong: 1, unattempted: 1, unmarked_count: 1,
    blank_penalty_total: 0, disqualified_blank_rule: 0,
    marking_rules_snapshot_json: JSON.stringify(baseRules({
      questionCount: 4, totalMarks: 5, marksPerQuestionNum: 5, marksPerQuestionDen: 4, omrFifthOptionEnabled: false,
    })),
  });
  assert.ok(r12);
  assert.equal(r12.maxScore, 5);
  assert.equal(r12.positiveTotal, 2.5);
  assert.equal(r12.wrongPenaltyTotal, 0.42);
});

test('W2.3 (14–30): Full cross-surface parity (fresh, replay, history, summaryOnly, detail, sync), immutability after edits/deletion, legacy/corrupt honesty, Tutor/late isolation, redaction, cross-owner & 500-Q', async () => {
  const db = new LocalD1();
  const now = Date.now();

  db.sqlite.prepare(
    `INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, enable_full_tests, enable_topic_tests, enable_pyq_tests, marking_rules_json)
     VALUES ('ex_w23', 'W23 Exam', 'RAS', 4, 20, 'live', 1, 1, 1, ?)`
  ).run(JSON.stringify({
    marksPerQuestionNum: 2, marksPerQuestionDen: 1, wrongPenaltyNum: 1, wrongPenaltyDen: 3,
    omrFifthOptionEnabled: true, explicitEPenaltyNum: 1, explicitEPenaltyDen: 4,
    blankPenaltyNum: 1, blankPenaltyDen: 3, disqualifyBlankPct: 10, extraMinutesForE: 5,
  }));
  const qs = JSON.stringify([
    { id: 'q0', questionText: 'Q0', optionA: 'A0', optionB: 'B0', optionC: 'C0', optionD: 'D0', correctAnswer: 'A', explanation: 'SecretExp0', explanationHi: 'गोपनीय 0', explanationImageUrl: 'https://img.eve.test/s0.png', topic: 'T' },
    { id: 'q1', questionText: 'Q1', optionA: 'A1', optionB: 'B1', optionC: 'C1', optionD: 'D1', correctAnswer: 'B', explanation: 'SecretExp1', topic: 'T' },
    { id: 'q2', questionText: 'Q2', optionA: 'A2', optionB: 'B2', optionC: 'C2', optionD: 'D2', correctAnswer: 'C', explanation: 'SecretExp2', topic: 'T' },
    { id: 'q3', questionText: 'Q3', optionA: 'A3', optionB: 'B3', optionC: 'C3', optionD: 'D3', correctAnswer: 'D', explanation: 'SecretExp3', topic: 'T' },
  ]);
  const insTest = db.sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at)
     VALUES (?, 'ex_w23', 'W23 Exam', ?, ?, ?, 'live', 4, 20, ?, ?)`
  );
  insTest.run('gt_w23_comp', '1', 'Competitive W23', 'full', qs, now);
  insTest.run('gt_w23_tutor', '2', 'Tutor W23', 'topic', qs, now);
  insTest.run('gt_w23_late', '3', 'Late W23', 'topic', qs, now);

  // Seed 10 competitive peers for competitive percentile check (20)
  const insPeer = db.sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted)
     VALUES (?, ?, 'Peer', 'ex_w23__gt_w23_comp', 'Competitive W23', 'RAS', ?, 4, 1, 0, 3, ?, 60, 1)`
  );
  for (let i = 0; i < 10; i++) {
    const pUid = `w23_peer_${i}`;
    db.sqlite.prepare('INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, 1, 1)').run(pUid, `${pUid}@eve.test`, 'Peer');
    insPeer.run(`w23_pa_${i}`, pUid, i * 0.5, now - 50000 + i);
  }

  // Combined harness mounting attempts + sync
  const app = new Hono();
  app.use('*', async (c, next) => {
    const uid = c.req.header('X-Test-Uid') || 'uid_a';
    c.set('user' as any, { uid, email: `${uid}@eve.test`, displayName: uid, isAdmin: false });
    await next();
  });
  app.route('/api/attempts', attemptRoutes as any);
  app.route('/api/sync', syncRoutes as any);
  const env = { DB: db, FIREBASE_PROJECT_ID: 'test' } as any;
  const call = (p: string, b?: any, uid = 'uid_a', inst?: string) =>
    app.request(p, {
      method: b ? 'POST' : 'GET',
      headers: { 'Content-Type': 'application/json', 'X-Test-Uid': uid, 'X-Eve-Client': '3', ...(inst ? { 'X-Eve-Session-Instance': inst } : {}) },
      body: b ? JSON.stringify(b) : undefined,
    }, env);

  // 18. Competitive attempt (mixed A, A-wrong, E, omitted -> score 0.17)
  const compStart = ((await (await call('/api/attempts/start', { examId: 'ex_w23__gt_w23_comp' })).json()) as any).data;
  const compAns = [
    { questionId: compStart.questions[0].id, selected: 'A' },
    { questionId: compStart.questions[1].id, selected: 'A' },
    { questionId: compStart.questions[2].id, selected: 'E' },
  ];
  const fresh = ((await (await call('/api/attempts/submit', { examId: 'ex_w23__gt_w23_comp', clientAttemptId: compStart.clientAttemptId, sessionInstanceId: compStart.clientAttemptId, answers: compAns }, 'uid_a', compStart.clientAttemptId)).json()) as any).data;

  // 18 (Tutor Mode assisted attempt)
  const tutStart = ((await (await call('/api/attempts/start', { examId: 'ex_w23__gt_w23_tutor' })).json()) as any).data;
  assert.equal((await call('/api/attempts/tutor-check', { examId: 'ex_w23__gt_w23_tutor', generatedTestId: 'gt_w23_tutor', sessionInstanceId: tutStart.clientAttemptId, questionId: tutStart.questions[0].id, selectedAnswer: 'B' }, 'uid_a', tutStart.clientAttemptId)).status, 200);
  const tutFresh = ((await (await call('/api/attempts/submit', { examId: 'ex_w23__gt_w23_tutor', clientAttemptId: tutStart.clientAttemptId, sessionInstanceId: tutStart.clientAttemptId, answers: [{ questionId: tutStart.questions[0].id, selected: 'A' }] }, 'uid_a', tutStart.clientAttemptId)).json()) as any).data;

  // 19. Ordinary non-tutor counted=0 (late submission)
  const lateStart = ((await (await call('/api/attempts/start', { examId: 'ex_w23__gt_w23_late' })).json()) as any).data;
  db.sqlite.prepare("UPDATE attempt_sessions SET accumulated_active_seconds = 1600, last_resumed_at = 0 WHERE id = 'uid_a_ex_w23__gt_w23_late'").run();
  const lateFresh = ((await (await call('/api/attempts/submit', { examId: 'ex_w23__gt_w23_late', clientAttemptId: lateStart.clientAttemptId, sessionInstanceId: lateStart.clientAttemptId, answers: [{ questionId: lateStart.questions[0].id, selected: 'A' }] }, 'uid_a', lateStart.clientAttemptId)).json()) as any).data;

  // 14 & 15. Edit exam marking rules AND delete original generated_test & exam after submission!
  db.sqlite.prepare("UPDATE exams SET marking_rules_json = ? WHERE id = 'ex_w23'").run(JSON.stringify({
    marksPerQuestionNum: 9, marksPerQuestionDen: 1, wrongPenaltyNum: 2, wrongPenaltyDen: 1, omrFifthOptionEnabled: false,
  }));
  db.sqlite.prepare("DELETE FROM generated_tests WHERE id = 'gt_w23_comp'").run();
  db.sqlite.prepare("DELETE FROM exams WHERE id = 'ex_w23'").run();

  // 16, 17, 29, 30. Insert legacy (no snapshot), corrupt JSON, and impossible-count historical attempts alongside valid attempts
  db.sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted, marking_rules_snapshot_json, unmarked_count, blank_penalty_total, disqualified_blank_rule)
     VALUES ('legacy_no_snap', 'uid_a', 'Alice', 'old_ex__old_t', 'Old Mock', 'SSC', 7.5, 10, 8, 2, 0, ?, 120, 1, '', 0, 0, 0)`
  ).run(now - 9000);
  db.sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted, marking_rules_snapshot_json, unmarked_count, blank_penalty_total, disqualified_blank_rule)
     VALUES ('corrupt_snap', 'uid_a', 'Alice', 'old_ex__old_c', 'Corrupt Mock', 'SSC', 3, 4, 3, 1, 0, ?, 60, 1, '{not-valid-json', 0, 0, 0)`
  ).run(now - 8000);
  db.sqlite.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted, marking_rules_snapshot_json, unmarked_count, blank_penalty_total, disqualified_blank_rule)
     VALUES ('bad_counts', 'uid_a', 'Alice', 'old_ex__old_b', 'Bad Counts', 'SSC', 2, 4, 3, 3, 0, ?, 60, 1, ?, 0, 0, 0)`
  ).run(now - 7000, JSON.stringify({ marksPerQuestionNum: 1, marksPerQuestionDen: 1, wrongPenaltyNum: 0, wrongPenaltyDen: 1, omrFifthOptionEnabled: false }));

  // 21 & 22. Enable explanation lock AFTER submission -> marks stay intact, explanations redacted across replay/history/detail/sync!
  db.sqlite.prepare("INSERT OR REPLACE INTO premium_gates (id, lock_explanations, updated_at) VALUES ('default', 1, ?)").run(now);

  // 24. Replay returns exact original immutable breakdown with fresh explanation redaction
  const replay = ((await (await call('/api/attempts/submit', { examId: 'ex_w23__gt_w23_comp', clientAttemptId: compStart.clientAttemptId, sessionInstanceId: compStart.clientAttemptId, answers: compAns }, 'uid_a', compStart.clientAttemptId)).json()) as any).data;

  // 25. Cursor-paginated history + 26. summaryOnly with ZERO attempt_answers reads
  const histFull = ((await (await call('/api/attempts?limit=10')).json()) as any);
  assert.equal(histFull.data.length, 6);
  const qBeforeSum = db.queryCount;
  const sumRes = ((await (await call('/api/attempts?limit=2&summaryOnly=1')).json()) as any);
  assert.equal(sumRes.data.length, 2);
  assert.equal(sumRes.pagination.hasMore, true);
  assert.ok(sumRes.pagination.nextCursor);
  assert.equal(sumRes.data[0].answers.length, 0);
  // Spy summaryOnly explicitly for attempt_answers reads
  let sawAnswersRead = false;
  const spyDb: any = {
    prepare: (sql: string) => {
      if (/attempt_answers/i.test(sql)) sawAnswersRead = true;
      return db.prepare(sql);
    },
    batch: (s: any[]) => db.batch(s),
  };
  const sumSpyRes = await app.request('/api/attempts?limit=25&summaryOnly=1', { headers: { 'X-Test-Uid': 'uid_a' } }, { DB: spyDb, FIREBASE_PROJECT_ID: 'test' } as any);
  assert.equal(sumSpyRes.status, 200);
  assert.equal(sawAnswersRead, false, 'summaryOnly must perform ZERO attempt_answers reads');
  assert.ok(db.queryCount > qBeforeSum);

  // Detail & Sync
  const detail = ((await (await call(`/api/attempts/detail/${fresh.attemptId}`)).json()) as any).data;
  const sync1 = ((await (await call('/api/sync')).json()) as any);
  assert.ok(sync1.version.startsWith('v2:'));
  const syncUnchanged = ((await (await call(`/api/sync?sinceVersion=${encodeURIComponent(sync1.version)}`)).json()) as any);
  assert.equal(syncUnchanged.unchanged, true);

  // 23. Cross-owner detail isolation
  const crossDetail = await call(`/api/attempts/detail/${fresh.attemptId}`, undefined, 'uid_b');
  assert.equal(crossDetail.status, 404);

  // Compare ALL authoritative fields across all 6 surfaces
  const contractFields = (o: any) => ({
    score: o.score, maxScore: o.maxScore, total: o.total, correct: o.correct, wrong: o.wrong,
    unattempted: o.unattempted, positiveTotal: o.positiveTotal, wrongPenaltyTotal: o.wrongPenaltyTotal,
    explicitECount: o.explicitECount, explicitEPenaltyTotal: o.explicitEPenaltyTotal,
    unmarkedCount: o.unmarkedCount, blankPenaltyTotal: o.blankPenaltyTotal,
    disqualifiedBlankRule: o.disqualifiedBlankRule, counted: o.counted, tutorAssisted: o.tutorAssisted,
  });
  const histComp = histFull.data.find((a: any) => a.id === fresh.attemptId);
  const sumComp = ((await sumSpyRes.json()) as any).data.find((a: any) => a.id === fresh.attemptId);
  const syncComp = sync1.attempts.find((a: any) => a.id === fresh.attemptId);
  const expectedComp = {
    score: 0.17, maxScore: 8, total: 4, correct: 1, wrong: 1, unattempted: 2,
    positiveTotal: 2, wrongPenaltyTotal: 0.67, explicitECount: 1, explicitEPenaltyTotal: 0.5,
    unmarkedCount: 1, blankPenaltyTotal: 0.67, disqualifiedBlankRule: true, counted: 1, tutorAssisted: false,
  };
  for (const [label, obj] of [['fresh', fresh], ['replay', replay], ['history', histComp], ['summaryOnly', sumComp], ['detail', detail], ['sync', syncComp]] as const) {
    assert.deepEqual(contractFields(obj), expectedComp, `${label} must match canonical W2.3 breakdown`);
  }

  // 20, 21, 22. Competitive percentile preserved + explanations redacted
  assert.equal(fresh.peerCount, 11);
  assert.equal(detail.peerCount, 11);
  assert.equal(replay.explanationsLocked, true);
  assert.equal(replay.answers[0].explanation, '');
  assert.equal(detail.explanationsLocked, true);
  assert.equal(detail.answers[0].explanation, '');
  assert.equal(detail.answers[0].explanationHi, '');
  assert.equal(syncComp.explanationsLocked, true);
  assert.equal(syncComp.answers[0].explanation, '');

  // 18 & 19. Tutor vs ordinary late counted=0 parity across history, detail & sync
  const histTut = histFull.data.find((a: any) => a.id === tutFresh.attemptId);
  const syncTut = sync1.attempts.find((a: any) => a.id === tutFresh.attemptId);
  assert.equal(histTut.tutorAssisted, true);
  assert.equal(histTut.counted, 0);
  assert.equal(histTut.percentile, null);
  assert.equal(syncTut.tutorAssisted, true);
  assert.equal(syncTut.counted, 0);
  const histLate = histFull.data.find((a: any) => a.id === lateFresh.attemptId);
  const syncLate = sync1.attempts.find((a: any) => a.id === lateFresh.attemptId);
  assert.equal(histLate.tutorAssisted, false);
  assert.equal(histLate.counted, 0);
  assert.equal(syncLate.tutorAssisted, false);
  assert.equal(syncLate.counted, 0);

  // 16, 17, 29, 30. Legacy/corrupt/impossible rows preserve score & identity, NEVER fabricate unavailable fields!
  for (const badId of ['legacy_no_snap', 'corrupt_snap', 'bad_counts']) {
    const row = histFull.data.find((a: any) => a.id === badId);
    assert.ok(row, `${badId} must remain readable without breaking history`);
    for (const k of ['maxScore', 'positiveTotal', 'wrongPenaltyTotal', 'explicitECount', 'explicitEPenaltyTotal', 'unmarkedCount', 'blankPenaltyTotal', 'disqualifiedBlankRule', 'markingRulesSnapshot']) {
      assert.equal(k in row, false, `${badId} must NOT fabricate ${k}`);
    }
  }
  assert.equal(histFull.data.find((a: any) => a.id === 'legacy_no_snap').score, 7.5);
  assert.equal(histFull.data.find((a: any) => a.id === 'corrupt_snap').score, 3);
  assert.equal(histFull.data.find((a: any) => a.id === 'bad_counts').score, 2);

  // 28. 500-question bilingual attempt breakdown parity across fresh, summaryOnly & detail
  const qs500 = Array.from({ length: 500 }, (_, i) => makeBilingualQuestion(i));
  db.sqlite.prepare(
    `INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, enable_full_tests, marking_rules_json)
     VALUES ('ex_500_w23', 'Big500', 'RAS', 500, 180, 'live', 1, ?)`
  ).run(JSON.stringify({ marksPerQuestionNum: 2, marksPerQuestionDen: 1, wrongPenaltyNum: 1, wrongPenaltyDen: 3, omrFifthOptionEnabled: true, explicitEPenaltyNum: 0, explicitEPenaltyDen: 1, blankPenaltyNum: 1, blankPenaltyDen: 3, disqualifyBlankPct: 10, extraMinutesForE: 10 }));
  db.sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at)
     VALUES ('gt_500_w23', 'ex_500_w23', 'Big500', '1', 'Big 500', 'full', 'live', 500, 180, ?, ?)`
  ).run(JSON.stringify(qs500), now);
  const st500 = ((await (await call('/api/attempts/start', { examId: 'ex_500_w23__gt_500_w23' })).json()) as any).data;
  const ans500 = st500.questions.slice(0, 400).map((q: any, i: number) => ({
    questionId: q.id,
    selected: i < 200 ? 'B' : i < 300 ? 'A' : 'E',
  }));
  const f500 = ((await (await call('/api/attempts/submit', { examId: 'ex_500_w23__gt_500_w23', clientAttemptId: st500.clientAttemptId, sessionInstanceId: st500.clientAttemptId, answers: ans500 }, 'uid_a', st500.clientAttemptId)).json()) as any).data;
  const s500 = ((await (await call('/api/attempts?limit=1&summaryOnly=1')).json()) as any).data[0];
  const d500 = ((await (await call(`/api/attempts/detail/${f500.attemptId}`)).json()) as any).data;
  assert.deepEqual(contractFields(s500), contractFields(f500));
  assert.deepEqual(contractFields(d500), contractFields(f500));
  assert.equal(f500.total, 500);
  assert.equal(f500.explicitECount, 100);
  assert.equal(f500.unmarkedCount, 100);
});

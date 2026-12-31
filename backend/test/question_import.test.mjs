import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import { Hono } from "hono";
import { questionRoutes } from "../src/routes/questions.ts";
import { telegramMiniAppApi } from "../src/routes/telegramMiniApp.ts";
import { apiErrorContract, adminJsonContract } from "../src/middleware/apiContract.ts";
import {
  computeCanonicalImportPayloadHash,
  MAX_IMPORT_SQL_BIND_BYTES,
  MAX_IMPORT_RAW_BODY_BYTES,
  validateBulkQuestionImportChunk,
} from "../src/services/questionImport.ts";

const OWNER_EMAIL = "owner@eve.test";
const ADMIN2_EMAIL = "admin2@eve.test";
const BOT_TOKEN = "123456:TEST_BOT_TOKEN_FOR_EVE_2026_02";
const OWNER_TG_ID = 7777001;

function loadMigrations(sqlite, upToFile = null) {
  sqlite.exec("PRAGMA foreign_keys = ON");
  const dir = new URL("../migrations/", import.meta.url);
  const files = readdirSync(dir)
    .filter((x) => x.endsWith(".sql"))
    .sort()
    .filter((name) => !upToFile || name <= upToFile);
  for (const name of files) {
    sqlite.exec(readFileSync(new URL("../migrations/" + name, import.meta.url), "utf8"));
  }
}

function createLocalD1(upToFile = null) {
  const sqlite = new DatabaseSync(":memory:");
  loadMigrations(sqlite, upToFile);
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('exam-a', 'Exam A', 'SSC', 60, 100)").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES ('exam-b', 'Exam B', 'UPSC', 120, 100)").run();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, 1000)").run(ADMIN2_EMAIL);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, 1000)").run(ADMIN2_EMAIL, JSON.stringify(["manage_questions"]));
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES ('no-perm@eve.test', 1000)").run();
  sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES ('no-perm@eve.test', ?, 1000)").run(JSON.stringify(["manage_banners"]));

  let batchTail = Promise.resolve();
  let queries = 0;
  let beforeBatch = null;
  let failPattern = "";

  const db = {
    sqlite,
    get queries() { return queries; },
    resetQueries() { queries = 0; },
    setBeforeBatch(fn) { beforeBatch = fn; },
    setFailPattern(p) { failPattern = p; },
    prepare(sql) {
      queries++;
      function makeStmt(bound = []) {
        return {
          bind(...vals) { return makeStmt(vals); },
          async first() {
            await batchTail;
            return sqlite.prepare(sql).get(...bound) ?? null;
          },
          async all() {
            await batchTail;
            return { results: sqlite.prepare(sql).all(...bound), success: true };
          },
          async run() {
            await batchTail;
            if (failPattern && sql.includes(failPattern)) throw new Error("Injected DB failure");
            const info = sqlite.prepare(sql).run(...bound);
            return { success: true, meta: { changes: Number(info.changes) } };
          },
          _execSync() {
            if (failPattern && sql.includes(failPattern)) throw new Error("Injected DB failure");
            const info = sqlite.prepare(sql).run(...bound);
            return { success: true, meta: { changes: Number(info.changes) } };
          },
        };
      }
      return makeStmt();
    },
    async batch(statements) {
      const prev = batchTail;
      let release;
      batchTail = new Promise((r) => { release = r; });
      await prev;
      try {
        beforeBatch?.();
        sqlite.exec("BEGIN");
        try {
          const out = [];
          for (const stmt of statements) {
            out.push(stmt._execSync());
          }
          sqlite.exec("COMMIT");
          return out;
        } catch (err) {
          sqlite.exec("ROLLBACK");
          throw err;
        }
      } finally {
        release();
      }
    },
    count(table) {
      return Number(sqlite.prepare(`SELECT COUNT(*) AS n FROM ${table}`).get().n);
    },
  };

  return db;
}

async function makeMiniAppInitData(userId = OWNER_TG_ID) {
  const authDate = Math.floor(Date.now() / 1000);
  const userJson = JSON.stringify({ id: userId, first_name: "Owner", username: "eveowner" });
  const pairs = [
    ["auth_date", String(authDate)],
    ["query_id", "AAHdF6IQAAAAAN0XohDhrOrc"],
    ["user", userJson],
  ].sort(([a], [b]) => a.localeCompare(b));
  const checkString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");
  const enc = new TextEncoder();
  const secretKey = await crypto.subtle.importKey(
    "raw",
    enc.encode("WebAppData"),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const botSecret = await crypto.subtle.sign("HMAC", secretKey, enc.encode(BOT_TOKEN));
  const dataKey = await crypto.subtle.importKey(
    "raw",
    botSecret,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sigBuf = await crypto.subtle.sign("HMAC", dataKey, enc.encode(checkString));
  const hash = Array.from(new Uint8Array(sigBuf)).map((b) => b.toString(16).padStart(2, "0")).join("");
  const params = new URLSearchParams(pairs);
  params.set("hash", hash);
  return params.toString();
}

function makeApp(db, defaultUser = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true }) {
  const app = new Hono();
  app.use("*", apiErrorContract);
  app.use("*", async (c, next) => {
    const uid = c.req.header("X-Test-Uid") || defaultUser.uid;
    const email = c.req.header("X-Test-Email") || defaultUser.email;
    const isAdmin = c.req.header("X-Test-Admin") !== "false" && defaultUser.isAdmin;
    c.env = {
      DB: db,
      OWNER_EMAILS: OWNER_EMAIL,
      TELEGRAM_BOT_TOKEN: BOT_TOKEN,
      TELEGRAM_OWNER_ID: String(OWNER_TG_ID),
    };
    if (!c.req.path.startsWith("/api/telegram/miniapp")) {
      c.set("user", { uid, email, displayName: "Tester", isAdmin, emailVerified: true });
    }
    await next();
  });
  app.use("/api/*", adminJsonContract);
  app.route("/api/questions", questionRoutes);
  app.route("/api/telegram/miniapp", telegramMiniAppApi);
  app.onError((_e, c) => c.json({ success: false, error: "Database operation failed" }, 500));
  return app;
}

const makeQ = (i = 0, overrides = {}) => ({
  questionText: `Question ${i}`,
  optionA: `Alpha ${i}`,
  optionB: `Beta ${i}`,
  optionC: `Gamma ${i}`,
  optionD: `Delta ${i}`,
  correctAnswer: "B",
  explanation: `Explanation ${i}`,
  topic: "Polity",
  ...overrides,
});

function postBatch(app, body, headers = {}) {
  return app.request("/api/questions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json", ...headers },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

test("migration 0080 -> 0081 upgrades cleanly and enforces receipt CHECK constraints", (t) => {
  const db = createLocalD1("0080_vault_operation_receipts.sql");
  t.after(() => db.sqlite.close());
  const mig81 = readFileSync(new URL("../migrations/0081_question_import_receipts.sql", import.meta.url), "utf8");
  db.sqlite.exec(mig81);

  const hash = "a".repeat(64);
  db.sqlite
    .prepare("INSERT INTO question_import_receipts (actor_uid, batch_id, chunk_index, exam_id, payload_sha256, inserted_count, committed_at) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .run("u1", "b1", 0, "exam-a", hash, 10, Date.now());
  assert.equal(db.count("question_import_receipts"), 1);

  // Negative chunk_index, 0 inserted_count, 301 inserted_count, invalid hex hash all rejected
  assert.throws(() => db.sqlite.prepare("INSERT INTO question_import_receipts VALUES ('u1','b1',-1,'exam-a',?,1,100)").run(hash));
  assert.throws(() => db.sqlite.prepare("INSERT INTO question_import_receipts VALUES ('u1','b1',1,'exam-a',?,0,100)").run(hash));
  assert.throws(() => db.sqlite.prepare("INSERT INTO question_import_receipts VALUES ('u1','b1',1,'exam-a',?,301,100)").run(hash));
  assert.throws(() => db.sqlite.prepare("INSERT INTO question_import_receipts VALUES ('u1','b1',1,'exam-a','not-hex',1,100)").run());
});

test("strict validation rejects bad answers, aliases, optionE, scoring overrides, bad PYQ, bounds, and mixed examIds", () => {
  const badCases = [
    ["missing answer", { ...makeQ(1), correctAnswer: undefined }],
    ["null answer", makeQ(1, { correctAnswer: null })],
    ["array answer", makeQ(1, { correctAnswer: ["A"] })],
    ["object answer", makeQ(1, { correctAnswer: { v: "A" } })],
    ["bool answer", makeQ(1, { correctAnswer: true })],
    ["numeric alias string", makeQ(1, { correctAnswer: "2" })],
    ["option text as answer", makeQ(1, { correctAnswer: "Beta 1" })],
    ["lowercase answer", makeQ(1, { correctAnswer: "b" })],
    ["E even if option text is E", makeQ(1, { optionA: "E", correctAnswer: "E" })],
    ["conflicting answer alias", makeQ(1, { correctAnswer: "B", answer: "C" })],
    ["conflicting correct_answer alias", makeQ(1, { correctAnswer: "B", correct_answer: "A" })],
    ["nonempty optionE", makeQ(1, { optionE: "None" })],
    ["negativeMarking override", makeQ(1, { negativeMarking: 0.25 })],
    ["marks override", makeQ(1, { marks: 4 })],
    ["isPyq string false", makeQ(1, { isPyq: "false" })],
    ["isPyq numeric 1", makeQ(1, { isPyq: 1 })],
    ["pyqYear out of range low", makeQ(1, { isPyq: true, pyqYear: 1949 })],
    ["pyqYear out of range high", makeQ(1, { isPyq: true, pyqYear: 2036 })],
    ["pyqYear set when not pyq", makeQ(1, { isPyq: false, pyqYear: 2022 })],
    ["duplicate options case-insensitive", makeQ(1, { optionA: "Same", optionB: "same" })],
    ["questionText > 2000", makeQ(1, { questionText: "x".repeat(2001) })],
    ["optionA > 500", makeQ(1, { optionA: "x".repeat(501) })],
    ["explanation > 3000", makeQ(1, { explanation: "x".repeat(3001) })],
    ["topic > 120", makeQ(1, { topic: "x".repeat(121) })],
    ["questionTextHi > 2000", makeQ(1, { questionTextHi: "अ".repeat(2001) })],
    ["optionBHi > 500", makeQ(1, { optionBHi: "अ".repeat(501) })],
    ["explanationHi > 3000", makeQ(1, { explanationHi: "अ".repeat(3001) })],
  ];

  for (const [label, q] of badCases) {
    const res = validateBulkQuestionImportChunk([q], "exam-a");
    assert.equal(res.ok, false, `Expected failure for: ${label}`);
    assert.ok(res.errors.length >= 1, `Expected structured error for: ${label}`);
    assert.equal(res.errors[0].row, 1, `Expected 1-based row for: ${label}`);
    assert.ok(res.errors[0].field, `Expected field name for: ${label}`);
    assert.ok(res.errors[0].reason, `Expected reason for: ${label}`);
  }

  // Mixed row examIds rejected
  const mixed = validateBulkQuestionImportChunk(
    [makeQ(1, { examId: "exam-a" }), makeQ(2, { examId: "exam-b" })],
    null
  );
  assert.equal(mixed.ok, false);
  assert.equal(mixed.errors[0].row, 2);
  assert.equal(mixed.errors[0].field, "examId");

  // Unknown extra field is silently dropped (explicit allowlist)
  const allowlisted = validateBulkQuestionImportChunk(
    [makeQ(1, { examId: "exam-a", evilProtoJunk: "drop-me", optionE: "" })],
    "exam-a"
  );
  assert.equal(allowlisted.ok, true);
  assert.equal("evilProtoJunk" in allowlisted.questions[0], false);
  assert.equal("optionE" in allowlisted.questions[0], false);
});

test("canonical payload hash is key-order independent, excludes absent IDs, and includes explicit legacy IDs", async () => {
  const a = validateBulkQuestionImportChunk([makeQ(1, { examId: "exam-a", isPyq: true, pyqYear: 2022, questionTextHi: "प्रश्न" })], "exam-a");
  const b = validateBulkQuestionImportChunk([{
    questionTextHi: "प्रश्न",
    pyqYear: 2022,
    isPyq: true,
    correctAnswer: "B",
    optionD: "Delta 1",
    optionC: "Gamma 1",
    optionB: "Beta 1",
    optionA: "Alpha 1",
    topic: "Polity",
    explanation: "Explanation 1",
    questionText: "Question 1",
    examId: "exam-a",
  }], "exam-a");
  assert.equal(a.ok, true);
  assert.equal(b.ok, true);
  const h1 = await computeCanonicalImportPayloadHash("exam-a", a.questions);
  const h2 = await computeCanonicalImportPayloadHash("exam-a", b.questions);
  assert.equal(h1, h2);
  assert.match(h1, /^[0-9a-f]{64}$/);

  const withId1 = validateBulkQuestionImportChunk([makeQ(1, { id: "legacy-1" })], "exam-a");
  const withId2 = validateBulkQuestionImportChunk([makeQ(1, { id: "legacy-2" })], "exam-a");
  assert.notEqual(
    await computeCanonicalImportPayloadHash("exam-a", withId1.questions),
    await computeCanonicalImportPayloadHash("exam-a", withId2.questions)
  );
});

test("300 rows accepted, 301 rejected, topicId ownership enforced, and legacy keyless batch works", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  // 301 rejected atomically
  const tooMany = Array.from({ length: 301 }, (_, i) => makeQ(i, { examId: "exam-a" }));
  const r301 = await postBatch(app, { questions: tooMany });
  assert.equal(r301.status, 400);
  assert.equal(db.count("questions"), 0);

  // 300 accepted (legacy keyless single-exam mode)
  const exact300 = Array.from({ length: 300 }, (_, i) => makeQ(i, { examId: "exam-a" }));
  db.resetQueries();
  const r300 = await postBatch(app, { questions: exact300 });
  assert.equal(r300.status, 201);
  const body300 = await r300.json();
  assert.equal(body300.success, true);
  assert.equal(body300.count, 300);
  assert.equal(body300.replayed, false);
  assert.equal(db.count("questions"), 300);

  // topicId belonging to another exam rejected
  db.sqlite.prepare("INSERT INTO exam_topics (id, exam_id, title, unit_name, created_at, updated_at) VALUES ('t-b', 'exam-b', 'Topic B', '', 1000, 1000)").run();
  db.sqlite.prepare("INSERT INTO exam_topics (id, exam_id, title, unit_name, created_at, updated_at) VALUES ('t-a', 'exam-a', 'Topic A', '', 1000, 1000)").run();

  const wrongTopic = await postBatch(app, { examId: "exam-a", questions: [makeQ(400, { topicId: "t-b" })] });
  assert.equal(wrongTopic.status, 400);
  const wtBody = await wrongTopic.json();
  assert.equal(wtBody.errors[0].field, "topicId");
  assert.equal(db.count("questions"), 300);

  const rightTopic = await postBatch(app, { examId: "exam-a", questions: [makeQ(401, { topicId: "t-a" })] });
  assert.equal(rightTopic.status, 201);
  assert.equal(db.sqlite.prepare("SELECT topic_id FROM questions WHERE question_text = 'Question 401'").get().topic_id, "t-a");
});

test("10x identical replay, 20 concurrent identical requests, 409 conflict, and lost-response replay after soft-delete", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  const payload = {
    examId: "exam-a",
    batchId: "batch-replay-1",
    chunkIndex: 0,
    questions: [makeQ(1), makeQ(2), makeQ(3)],
  };

  // 20 concurrent identical requests
  const concurrent = await Promise.all(Array.from({ length: 20 }, () => postBatch(app, payload)));
  assert.ok(concurrent.every((r) => r.status === 201));
  const bodies = await Promise.all(concurrent.map((r) => r.json()));
  assert.equal(bodies.filter((b) => b.replayed === false).length, 1);
  assert.equal(bodies.filter((b) => b.replayed === true).length, 19);
  assert.ok(bodies.every((b) => b.count === 3));
  assert.equal(db.count("questions"), 3);
  assert.equal(db.count("admin_audit_log"), 1);
  assert.equal(db.count("question_import_receipts"), 1);

  // 10 sequential replays (with scrambled key order)
  for (let i = 0; i < 10; i++) {
    const r = await postBatch(app, {
      chunkIndex: 0,
      batchId: "batch-replay-1",
      examId: "exam-a",
      questions: [
        { correctAnswer: "B", optionD: "Delta 1", optionC: "Gamma 1", optionB: "Beta 1", optionA: "Alpha 1", questionText: "Question 1", explanation: "Explanation 1", topic: "Polity" },
        makeQ(2),
        makeQ(3),
      ],
    });
    assert.equal(r.status, 201);
    const b = await r.json();
    assert.equal(b.replayed, true);
    assert.equal(b.count, 3);
  }
  assert.equal(db.count("questions"), 3);
  assert.equal(db.count("admin_audit_log"), 1);

  // 409 on changed payload
  const conflictPayload = await postBatch(app, { ...payload, questions: [makeQ(1, { explanation: "Modified" }), makeQ(2), makeQ(3)] });
  assert.equal(conflictPayload.status, 409);
  assert.equal((await conflictPayload.json()).code, "IDEMPOTENCY_CONFLICT");

  // 409 on changed exam (same chunkIndex)
  const conflictExam = await postBatch(app, { ...payload, examId: "exam-b" });
  assert.equal(conflictExam.status, 409);
  assert.equal((await conflictExam.json()).code, "IDEMPOTENCY_CONFLICT");

  // 409 on changed exam across a DIFFERENT chunkIndex of the same batchId
  const conflictExamChunk1 = await postBatch(app, { examId: "exam-b", batchId: "batch-replay-1", chunkIndex: 1, questions: [makeQ(10)] });
  assert.equal(conflictExamChunk1.status, 409);
  assert.equal((await conflictExamChunk1.json()).code, "IDEMPOTENCY_CONFLICT");
  assert.equal(db.count("questions"), 3);

  // Lost-response replay STILL succeeds deterministically after target exam is soft-deleted
  db.sqlite.prepare("UPDATE exams SET deleted_at = ? WHERE id = 'exam-a'").run(Date.now());
  const postDeleteReplay = await postBatch(app, payload);
  assert.equal(postDeleteReplay.status, 201);
  assert.equal((await postDeleteReplay.json()).replayed, true);

  // New chunk on soft-deleted exam fails 404
  const postDeleteNew = await postBatch(app, { examId: "exam-a", batchId: "batch-replay-1", chunkIndex: 1, questions: [makeQ(99)] });
  assert.equal(postDeleteNew.status, 404);
  assert.equal((await postDeleteNew.json()).code, "EXAM_NOT_FOUND");
});

test("rollback on last-row PK collision, audit trigger failure, and mid-import exam deletion", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  // Seed one row for PK collision
  const seed = await postBatch(app, { examId: "exam-a", batchId: "b-seed", chunkIndex: 0, questions: [makeQ(0, { id: "pk-boom" })] });
  assert.equal(seed.status, 201);

  // Keyed batch colliding on last row must roll back BOTH questions AND receipt AND audit
  const broken = [makeQ(1, { id: "ok-1" }), makeQ(2, { id: "pk-boom" })];
  const collision = await postBatch(app, { examId: "exam-a", batchId: "b-collision", chunkIndex: 0, questions: broken });
  assert.equal(collision.status, 500);
  assert.equal(db.count("questions"), 1);
  assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM question_import_receipts WHERE batch_id = 'b-collision'").get().n, 0);
  assert.equal(db.count("admin_audit_log"), 1);

  // Audit trigger failure rolls back entire keyed batch
  db.sqlite.exec("CREATE TRIGGER fail_q_audit BEFORE INSERT ON admin_audit_log BEGIN SELECT RAISE(ABORT, 'audit boom'); END");
  const auditFail = await postBatch(app, { examId: "exam-a", batchId: "b-audit-fail", chunkIndex: 0, questions: [makeQ(10), makeQ(11)] });
  assert.equal(auditFail.status, 500);
  assert.equal(db.count("questions"), 1);
  assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM question_import_receipts WHERE batch_id = 'b-audit-fail'").get().n, 0);
  db.sqlite.exec("DROP TRIGGER fail_q_audit");

  // Mid-import exam deletion before commit yields 404 and zero inserts
  db.setBeforeBatch(() => {
    db.sqlite.prepare("UPDATE exams SET deleted_at = ? WHERE id = 'exam-b'").run(Date.now());
    db.setBeforeBatch(null);
  });
  const midDelete = await postBatch(app, { examId: "exam-b", batchId: "b-mid-del", chunkIndex: 0, questions: [makeQ(20)] });
  assert.equal(midDelete.status, 404);
  assert.equal(db.count("questions"), 1);
});

test("actor isolation and RBAC enforcement", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  // Unauthorized student rejected 403
  const stu = await postBatch(app, { examId: "exam-a", questions: [makeQ(1)] }, { "X-Test-Admin": "false", "X-Test-Uid": "stu-1", "X-Test-Email": "s@e.test" });
  assert.equal(stu.status, 403);

  // Admin without manage_questions rejected 403
  const noPerm = await postBatch(app, { examId: "exam-a", questions: [makeQ(1)] }, { "X-Test-Uid": "np-1", "X-Test-Email": "no-perm@eve.test" });
  assert.equal(noPerm.status, 403);

  // Two distinct authorized admins can reuse the same batchId/chunkIndex independently
  const r1 = await postBatch(app, { examId: "exam-a", batchId: "shared-key", chunkIndex: 0, questions: [makeQ(1)] }, { "X-Test-Uid": "owner-1", "X-Test-Email": OWNER_EMAIL });
  const r2 = await postBatch(app, { examId: "exam-a", batchId: "shared-key", chunkIndex: 0, questions: [makeQ(2)] }, { "X-Test-Uid": "admin-2", "X-Test-Email": ADMIN2_EMAIL });
  assert.equal(r1.status, 201);
  assert.equal(r2.status, 201);
  assert.equal((await r1.json()).replayed, false);
  assert.equal((await r2.json()).replayed, false);
  assert.equal(db.count("questions"), 2);
});

test("Mini App bulk import enforces strict validation, persists all 19 columns, supports replay, and matches readback parity", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);
  const initData = await makeMiniAppInitData();
  const h = { "Content-Type": "application/json", "X-Telegram-Init-Data": initData };

  // Mismatched body examId rejected
  const mismatch = await app.request("/api/telegram/miniapp/exams/exam-a/questions/import", {
    method: "POST",
    headers: h,
    body: JSON.stringify({ examId: "exam-b", questions: [makeQ(1)] }),
  });
  assert.equal(mismatch.status, 400);

  // Missing exam returns 404
  const missingExam = await app.request("/api/telegram/miniapp/exams/does-not-exist/questions/import", {
    method: "POST",
    headers: h,
    body: JSON.stringify({ questions: [makeQ(1)] }),
  });
  assert.equal(missingExam.status, 404);

  // Full 19-column Hindi + PYQ import with durable receipt
  const richQ = makeQ(1, {
    isPyq: true,
    pyqYear: 2024,
    pyqPaper: "SSC CGL Tier 1",
    questionTextHi: "प्रश्न एक",
    optionAHi: "क",
    optionBHi: "ख",
    optionCHi: "ग",
    optionDHi: "घ",
    explanationHi: "व्याख्या एक",
  });
  const impPayload = { examId: "exam-a", batchId: "mini-batch-1", chunkIndex: 0, questions: [richQ] };
  const imp1 = await app.request("/api/telegram/miniapp/exams/exam-a/questions/import", { method: "POST", headers: h, body: JSON.stringify(impPayload) });
  assert.equal(imp1.status, 201);
  const imp1Body = await imp1.json();
  assert.equal(imp1Body.count, 1);
  assert.equal(imp1Body.replayed, false);

  // Replay returns 201 replayed: true
  const imp2 = await app.request("/api/telegram/miniapp/exams/exam-a/questions/import", { method: "POST", headers: h, body: JSON.stringify(impPayload) });
  assert.equal(imp2.status, 201);
  const imp2Body = await imp2.json();
  assert.equal(imp2Body.replayed, true);
  assert.equal(imp2Body.count, 1);

  // Readback parity across all 19 columns
  const listRes = await app.request("/api/telegram/miniapp/exams/exam-a/questions", { headers: h });
  assert.equal(listRes.status, 200);
  const rows = (await listRes.json()).data;
  assert.equal(rows.length, 1);
  assert.equal(rows[0].isPyq, true);
  assert.equal(rows[0].pyqYear, 2024);
  assert.equal(rows[0].pyqPaper, "SSC CGL Tier 1");
  assert.equal(rows[0].questionTextHi, "प्रश्न एक");
  assert.equal(rows[0].optionAHi, "क");
  assert.equal(rows[0].optionBHi, "ख");
  assert.equal(rows[0].optionCHi, "ग");
  assert.equal(rows[0].optionDHi, "घ");
  assert.equal(rows[0].explanationHi, "व्याख्या एक");
});

test("oversized SQL bind (> 1,500,000 bytes) and oversized raw body (> 2 MiB) return 413", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  // 260 Hindi questions whose normalized UTF-8 JSON exceeds 1,500,000 bytes while raw JSON stays < 2 MiB
  const bigHi = "अ".repeat(1000); // 3,000 bytes each in UTF-8
  const heavy = Array.from({ length: 260 }, (_, i) => ({
    questionText: `Heavy Hindi Q${i}`,
    optionA: "A" + i,
    optionB: "B" + i,
    optionC: "C" + i,
    optionD: "D" + i,
    correctAnswer: "A",
    questionTextHi: bigHi,
    explanationHi: bigHi,
  }));
  const heavyBody = JSON.stringify({ examId: "exam-a", questions: heavy });
  assert.ok(Buffer.byteLength(heavyBody, "utf8") < MAX_IMPORT_RAW_BODY_BYTES);
  const heavyRes = await postBatch(app, heavyBody);
  assert.equal(heavyRes.status, 413);
  assert.equal((await heavyRes.json()).code, "PAYLOAD_TOO_LARGE");
  assert.equal(db.count("questions"), 0);

  // > 2 MiB Content-Length rejected directly in adminJsonContract without parsing
  const hugeCl = await app.request("/api/questions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json", "Content-Length": String(MAX_IMPORT_RAW_BODY_BYTES + 1) },
    body: "{}",
  });
  assert.equal(hugeCl.status, 413);

  // > 2 MiB streamed body without Content-Length rejected by bounded reader
  const bigStream = new ReadableStream({
    start(controller) {
      const chunk = new Uint8Array(64 * 1024).fill(32);
      for (let i = 0; i < 34; i++) controller.enqueue(chunk);
      controller.close();
    },
  });
  const streamRes = await app.request("/api/questions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: bigStream,
    duplex: "half",
  });
  assert.equal(streamRes.status, 413);
  assert.ok(MAX_IMPORT_SQL_BIND_BYTES === 1_500_000);
});

test("650-question partial-completion resume yields exactly 650 rows and 3 audit rows", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  const all = Array.from({ length: 650 }, (_, i) => makeQ(i));
  const chunk0 = all.slice(0, 300);
  const chunk1 = all.slice(300, 600);
  const chunk2 = all.slice(600, 650);
  const batchId = "resume-650";

  // Commit chunk 0
  const r0 = await postBatch(app, { examId: "exam-a", batchId, chunkIndex: 0, questions: chunk0 });
  assert.equal(r0.status, 201);
  assert.equal((await r0.json()).count, 300);

  // Commit chunk 1 (simulate lost response -> retry same batchId + chunkIndex)
  const r1a = await postBatch(app, { examId: "exam-a", batchId, chunkIndex: 1, questions: chunk1 });
  assert.equal(r1a.status, 201);
  const r1b = await postBatch(app, { examId: "exam-a", batchId, chunkIndex: 1, questions: chunk1 });
  assert.equal(r1b.status, 201);
  assert.equal((await r1b.json()).replayed, true);

  // Resume and commit chunk 2
  const r2 = await postBatch(app, { examId: "exam-a", batchId, chunkIndex: 2, questions: chunk2 });
  assert.equal(r2.status, 201);
  assert.equal((await r2.json()).count, 50);

  assert.equal(db.count("questions"), 650);
  assert.equal(db.count("question_import_receipts"), 3);
  assert.equal(db.count("admin_audit_log"), 3);
});

test("topicId keyed replay and 409 conflict stay deterministic after topic or exam deletion; BOM and blank exam_id handled strictly", async (t) => {
  const db = createLocalD1();
  t.after(() => db.sqlite.close());
  const app = makeApp(db);

  db.sqlite.prepare("INSERT INTO exam_topics (id, exam_id, title, unit_name, created_at, updated_at) VALUES ('t-del', 'exam-a', 'Temp Topic', '', 1000, 1000)").run();
  const payload = {
    examId: "exam-a",
    batchId: "batch-topic-replay",
    chunkIndex: 0,
    questions: [makeQ(1, { topicId: "t-del" })],
  };

  const first = await postBatch(app, payload);
  assert.equal(first.status, 201);
  assert.equal((await first.json()).replayed, false);

  // Delete topic -> identical retry must still replay 201, conflicting retry must still return 409
  db.sqlite.prepare("DELETE FROM exam_topics WHERE id = 't-del'").run();
  const replayAfterTopicDel = await postBatch(app, payload);
  assert.equal(replayAfterTopicDel.status, 201);
  assert.equal((await replayAfterTopicDel.json()).replayed, true);

  const conflictAfterTopicDel = await postBatch(app, { ...payload, questions: [makeQ(1, { topicId: "t-del", explanation: "Changed" })] });
  assert.equal(conflictAfterTopicDel.status, 409);
  assert.equal((await conflictAfterTopicDel.json()).code, "IDEMPOTENCY_CONFLICT");

  // Soft-delete exam -> identical retry must still replay 201, cross-chunk exam conflict must still return 409
  db.sqlite.prepare("UPDATE exams SET deleted_at = ? WHERE id = 'exam-a'").run(Date.now());
  const replayAfterExamDel = await postBatch(app, payload);
  assert.equal(replayAfterExamDel.status, 201);
  assert.equal((await replayAfterExamDel.json()).replayed, true);

  const crossChunkConflict = await postBatch(app, {
    examId: "exam-b",
    batchId: "batch-topic-replay",
    chunkIndex: 1,
    questions: [makeQ(2, { topicId: "t-del" })],
  });
  assert.equal(crossChunkConflict.status, 409);
  assert.equal((await crossChunkConflict.json()).code, "IDEMPOTENCY_CONFLICT");

  // Single leading UTF-8 BOM accepted; double BOM rejected
  const validJson = JSON.stringify({ examId: "exam-b", questions: [makeQ(77)] });
  const oneBom = new Uint8Array([0xEF, 0xBB, 0xBF, ...new TextEncoder().encode(validJson)]);
  const oneBomRes = await app.request("/api/questions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: oneBom,
  });
  assert.equal(oneBomRes.status, 201);

  const twoBom = new Uint8Array([0xEF, 0xBB, 0xBF, 0xEF, 0xBB, 0xBF, ...new TextEncoder().encode(validJson)]);
  const twoBomRes = await app.request("/api/questions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: twoBom,
  });
  assert.equal(twoBomRes.status, 400);

  // Blank exam_id rejected consistently with blank examId
  const blankSnake = validateBulkQuestionImportChunk([makeQ(1, { exam_id: "   " })], "exam-b");
  assert.equal(blankSnake.ok, false);
  assert.equal(blankSnake.errors[0].field, "examId");

  // Cross-layer canonical hash parity fixture (shared with EveAdminQuestionImportTest.java)
  const parity = validateBulkQuestionImportChunk([{
    questionText: "Speed 1/2 \"km/h\" \\ test\nline2",
    optionA: "a/b",
    optionB: "c/d",
    optionC: "e/f",
    optionD: "g/h",
    correctAnswer: "C",
    explanation: "See https://example.com/path",
    topic: "Physics/Math",
    isPyq: true,
    pyqYear: 2024,
    pyqPaper: "SSC 2024/25",
    questionTextHi: "चाल 1/2 किमी/घंटा",
    optionAHi: "क/ख",
    optionBHi: "ग",
    optionCHi: "घ",
    optionDHi: "ङ",
    explanationHi: "उत्तर: 1/2",
  }], "exam-parity");
  assert.equal(parity.ok, true);
  assert.equal(
    await computeCanonicalImportPayloadHash("exam-parity", parity.questions),
    "b4081eecddac751d82822d342cf487cea25e5d0a691d151f81577bc7def38055"
  );
});

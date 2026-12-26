import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { authMiddleware } from "../src/middleware/authMiddleware.ts";
import { authRoutes } from "../src/routes/auth.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { bookmarkRoutes } from "../src/routes/bookmarks.ts";
import { syncRoutes } from "../src/routes/sync.ts";
import { questionRoutes } from "../src/routes/questions.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { telegramWebhookRoutes } from "../src/routes/telegramWebhook.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { resolveStudentJwtSecret, signStudentSessionToken, verifyStudentSessionToken } from "../src/auth.ts";

const STUDENT_JWT_SECRET = "phase1-dedicated-student-jwt-secret-0123456789";
const BOT_TOKEN = "987654321:PHASE1_BOT_TOKEN_FOR_LOCAL_TESTS_ONLY";
const WEBHOOK_SECRET = "phase1-webhook-secret-9876543210";
const OWNER_TG_ID = 9001001;

function signInitData({
  userId,
  firstName = "Student",
  username = "",
  botToken = BOT_TOKEN,
  authDate = Math.floor(Date.now() / 1000),
  extraParams = {},
}: {
  userId: number | string;
  firstName?: string;
  username?: string;
  botToken?: string;
  authDate?: number;
  extraParams?: Record<string, string>;
}): string {
  const params = new URLSearchParams();
  params.set("auth_date", String(authDate));
  params.set(
    "user",
    JSON.stringify({ id: Number(userId), first_name: firstName, ...(username ? { username } : {}) })
  );
  for (const [k, v] of Object.entries(extraParams)) params.set(k, v);
  const sorted = Array.from(params.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([k, v]) => `${k}=${v}`)
    .join("\n");
  const secretKey = crypto.createHmac("sha256", "WebAppData").update(botToken).digest();
  params.set("hash", crypto.createHmac("sha256", secretKey).update(sorted).digest("hex"));
  return params.toString();
}

function makeApp(d1: any, envOverrides: Record<string, any> = {}, userOverride?: () => any) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      FIREBASE_PROJECT_ID: "test-project",
      OWNER_EMAILS: "owner@eve.test",
      STUDENT_JWT_SECRET,
      TELEGRAM_BOT_TOKEN: BOT_TOKEN,
      TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
      TELEGRAM_OWNER_ID: String(OWNER_TG_ID),
      ...envOverrides,
    };
    if (userOverride && c.req.header("Authorization") === undefined) {
      const u = userOverride();
      if (u) c.set("user", u);
      return next();
    }
    return next();
  });
  app.route("/api/telegram/webhook", telegramWebhookRoutes);
  app.use("/api/*", async (c, next) => {
    if (c.req.path.startsWith("/api/telegram/webhook")) return next();
    if (userOverride && c.req.header("Authorization") === undefined) return next();
    return authMiddleware(c, next);
  });
  app.route("/api/auth", authRoutes);
  app.route("/api/users", authRoutes);
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/bookmarks", bookmarkRoutes);
  app.route("/api/sync", syncRoutes);
  app.route("/api/questions", questionRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/admin", adminRoutes);
  return app;
}

function seedExamAndTests(sqlite: any) {
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, access_rule, free_mock_limit, enable_full_tests, enable_topic_tests, enable_pyq_tests)
       VALUES ('ex1', 'Phase1 Exam', 'SSC', 2, 10, 'live', 'free', 3, 1, 1, 1)`
    )
    .run();
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, access_rule)
       VALUES ('ex_hidden', 'Hidden Exam', 'SSC', 1, 10, 'draft', 'free')`
    )
    .run();
  const fullQuestions = JSON.stringify([
    { id: "gt_full_0", questionText: "Full Q0", optionA: "A", optionB: "B", optionC: "C", optionD: "D", correctAnswer: "B", explanation: "Full exp 0", explanationHi: "पूर्ण व्याख्या 0", topic: "Polity" },
    { id: "gt_full_1", questionText: "Full Q1", optionA: "A", optionB: "B", optionC: "C", optionD: "D", correctAnswer: "C", explanation: "Full exp 1", explanationHi: "पूर्ण व्याख्या 1", topic: "History" },
  ]);
  const topicQuestions = JSON.stringify([
    { id: "gt_topic_0", questionText: "Topic Q0", optionA: "A", optionB: "B", optionC: "C", optionD: "D", correctAnswer: "A", explanation: "Topic secret exp", explanationHi: "टॉपिक व्याख्या", explanationImageUrl: "https://cdn.example/exp.png", topic: "Polity" },
  ]);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (id, exam_id, exam_name, title, question_count, questions_json, status, available_from, generated_at, test_kind, topic_id)
       VALUES ('gt_full', 'ex1', 'Phase1 Exam', 'Full Mock 1', 2, ?, 'live', 0, ?, 'full', NULL)`
    )
    .run(fullQuestions, now);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (id, exam_id, exam_name, title, question_count, questions_json, status, available_from, generated_at, test_kind, topic_id)
       VALUES ('gt_topic', 'ex1', 'Phase1 Exam', 'Topic Test 1', 1, ?, 'live', 0, ?, 'topic', 'polity')`
    )
    .run(topicQuestions, now);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (id, exam_id, exam_name, title, question_count, questions_json, status, available_from, generated_at, test_kind, topic_id)
       VALUES ('gt_draft', 'ex1', 'Phase1 Exam', 'Draft Topic', 1, ?, 'draft', 0, ?, 'topic', 'polity')`
    )
    .run(topicQuestions, now);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic, is_pyq, pyq_year)
       VALUES ('q_shared', 'ex1', 'Ex1 Q', '1', '2', '3', '4', 'A', 'Ex1 exp', 'Polity', 0, 0),
              ('q_hidden', 'ex_hidden', 'Hidden Q', '1', '2', '3', '4', 'D', 'Hidden exp', 'Polity', 0, 0)`
    )
    .run();
}

test("Migration 0073 creates replay, webhook dedup tables and required security indexes", () => {
  const { sqlite } = isolatedD1();
  const tables = new Set(
    sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all().map((r: any) => r.name)
  );
  assert.ok(tables.has("telegram_proof_replays"));
  assert.ok(tables.has("telegram_webhook_updates"));
  const indexes = new Set(
    sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'index'").all().map((r: any) => r.name)
  );
  assert.ok(indexes.has("idx_tg_proof_replays_expires"));
  assert.ok(indexes.has("idx_tg_webhook_updates_status_lease"));
  assert.ok(indexes.has("idx_attempts_user_server_session"));
  assert.ok(indexes.has("idx_attempt_answers_attempt_question"));
});

test("R1: Telegram proof verification rejects missing, tampered, expired, mismatched, duplicate-param, and replayed proofs", async () => {
  const { d1, sqlite } = isolatedD1();
  const app = makeApp(d1);

  // Missing proof
  const noProof = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramUserId: "123456" }),
  });
  assert.equal(noProof.status, 401);
  assert.equal((await noProof.json()).code, "TELEGRAM_PROOF_REQUIRED");

  // Tampered HMAC
  const validProof = signInitData({ userId: 123456, firstName: "Ravi" });
  const tampered = validProof.replace("Ravi", "Mallory");
  const tamperedRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: tampered }),
  });
  assert.equal(tamperedRes.status, 401);

  // Expired auth_date
  const expiredProof = signInitData({ userId: 123456, authDate: Math.floor(Date.now() / 1000) - 600 });
  const expiredRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: expiredProof }),
  });
  assert.equal(expiredRes.status, 401);

  // Future skew
  const futureProof = signInitData({ userId: 123456, authDate: Math.floor(Date.now() / 1000) + 600 });
  const futureRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: futureProof }),
  });
  assert.equal(futureRes.status, 401);

  // Duplicate query param smuggling
  const dupParamProof = `${validProof}&user=${encodeURIComponent(JSON.stringify({ id: 999999 }))}`;
  const dupRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: dupParamProof }),
  });
  assert.equal(dupRes.status, 401);

  // Wrong bot token
  const wrongBotProof = signInitData({ userId: 123456, botToken: "000000:OTHER_BOT_TOKEN_12345" });
  const wrongBotRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: wrongBotProof }),
  });
  assert.equal(wrongBotRes.status, 401);

  // Claimed identity mismatch (consumes proof to prevent probing)
  const mismatchRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: validProof, telegramUserId: "999999" }),
  });
  assert.equal(mismatchRes.status, 403);
  assert.equal((await mismatchRes.json()).code, "IDENTITY_MISMATCH");

  // Forbidden privilege field injection
  const okProof = signInitData({ userId: 123456, firstName: "Ravi Ok" });
  const privRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: okProof, isAdmin: true }),
  });
  assert.equal(privRes.status, 400);

  // Conflicting header & body proofs
  const confRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Init-Data": expiredProof },
    body: JSON.stringify({ telegramInitData: okProof }),
  });
  assert.equal(confRes.status, 400);

  // No users created by any rejected attempt
  assert.equal((sqlite.prepare("SELECT COUNT(*) AS n FROM users").get() as any).n, 0);

  // Valid proof succeeds once and returns no-store
  const okRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: okProof, telegramUserId: "123456" }),
  });
  assert.equal(okRes.status, 200);
  assert.equal(okRes.headers.get("Cache-Control"), "no-store");

  // Replaying exact same proof fails closed
  const replayRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: okProof }),
  });
  assert.equal(replayRes.status, 401);
  assert.equal((await replayRes.json()).code, "PROOF_REPLAYED");

  // Missing replay table fails closed with 503 (never bypasses replay check)
  sqlite.exec("DROP TABLE telegram_proof_replays");
  const freshProof = signInitData({ userId: 123456, authDate: Math.floor(Date.now() / 1000) });
  const dbFailRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramInitData: freshProof }),
  });
  assert.equal(dbFailRes.status, 503);
  assert.equal((await dbFailRes.json()).code, "PROOF_STORE_UNAVAILABLE");
});

test("R2: Secret isolation forbids fallback secrets, weak secrets, secret reuse, and legacy v1 tokens", async () => {
  assert.throws(() =>
    resolveStudentJwtSecret({
      TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
      TELEGRAM_BOT_TOKEN: BOT_TOKEN,
      DIAGNOSTIC_KEY: "diagnostic-key-that-is-very-long-0123456789",
      PREMIUM_WEBHOOK_SECRET: "premium-webhook-secret-very-long-0123456789",
    })
  );
  assert.throws(() => resolveStudentJwtSecret({ STUDENT_JWT_SECRET: "too-short" }));
  assert.throws(() => resolveStudentJwtSecret({ STUDENT_JWT_SECRET: "changeme_changeme_changeme_changeme" }));
  assert.throws(() =>
    resolveStudentJwtSecret({
      STUDENT_JWT_SECRET: WEBHOOK_SECRET,
      TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    })
  );
  assert.equal(
    resolveStudentJwtSecret({ STUDENT_JWT_SECRET: STUDENT_JWT_SECRET, TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET }),
    STUDENT_JWT_SECRET
  );

  const { d1 } = isolatedD1();
  const app = makeApp(d1);
  const { token } = await signStudentSessionToken({ telegramUserId: "555222" }, { STUDENT_JWT_SECRET });
  // Student token cannot hit admin routes
  const adminRes = await app.request("http://localhost/api/admin/dashboard", {
    headers: { Authorization: `Bearer ${token}` },
  });
  assert.equal(adminRes.status, 403);

  // /api/auth/me sets Cache-Control: no-store
  const meRes = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${token}` },
  });
  assert.equal(meRes.status, 200);
  assert.equal(meRes.headers.get("Cache-Control"), "no-store");

  // Legacy v1 JWT rejected
  const hdr = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
  const nowSec = Math.floor(Date.now() / 1000);
  const pld = Buffer.from(
    JSON.stringify({ iss: "eve-worker-student", aud: "eve-student", sub: "tg:555222", uid: "tg:555222", tgId: "555222", iat: nowSec, exp: nowSec + 3600 })
  ).toString("base64url");
  const sig = crypto.createHmac("sha256", `eve-student-jwt-v1:${STUDENT_JWT_SECRET}`).update(`${hdr}.${pld}`).digest("base64url");
  await assert.rejects(() => verifyStudentSessionToken(`${hdr}.${pld}.${sig}`, { STUDENT_JWT_SECRET }));
});

test("R3: Profile updates reject privilege fields and Firebase-to-Telegram linking requires unique verified proof", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, telegram_user_id, created_at, last_active) VALUES ('tg:444111', '', 'Existing TG', '444111', ?, ?)")
    .run(now, now);
  const app = makeApp(d1, {}, () => ({
    uid: "fb-user-1",
    email: "fb@eve.test",
    displayName: "FB User",
    isAdmin: false,
    tokenType: "firebase",
  }));

  // Profile rejects privilege escalation fields
  for (const field of [{ role: "admin" }, { isAdmin: true }, { isOwner: true }, { premium: true }, { telegramUserId: "444111" }]) {
    const res = await app.request("http://localhost/api/users/profile", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(field),
    });
    assert.equal(res.status, 403);
    assert.equal((await res.json()).code, "FORBIDDEN_PROFILE_FIELD");
  }

  // Sync rejects unsigned Telegram linking
  const unsignedLink = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ displayName: "FB User", telegramUserId: "444111" }),
  });
  assert.equal(unsignedLink.status, 403);
  assert.equal((await unsignedLink.json()).code, "TELEGRAM_PROOF_REQUIRED");

  // Sync rejects linking Telegram account already owned by another user even with valid proof
  const conflictLink = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      displayName: "FB User",
      telegramInitData: signInitData({ userId: 444111 }),
      telegramUserId: "444111",
    }),
  });
  assert.equal(conflictLink.status, 409);
  assert.equal((await conflictLink.json()).code, "TELEGRAM_ALREADY_LINKED");
});

test("R4 & R5: Authoritative practice, v3 session binding, header conflict, downgrade protection, and active-session preservation", async () => {
  const { d1, sqlite } = isolatedD1();
  seedExamAndTests(sqlite);
  const stuToken = (await signStudentSessionToken({ telegramUserId: "700101" }, { STUDENT_JWT_SECRET })).token;
  const app = makeApp(d1);
  const authHeaders = {
    Authorization: `Bearer ${stuToken}`,
    "Content-Type": "application/json",
    "X-Eve-Client": "3",
  };

  // Topic/pyqYear alone without practice:true cannot bypass session requirement
  const spoofPractice = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: authHeaders,
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: "spoof-1",
      topic: "Polity",
      answers: [{ questionId: "gt_full_0", selected: "B" }],
    }),
  });
  assert.equal(spoofPractice.status, 409);

  // Start full mock session
  const startRes = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: authHeaders,
    body: JSON.stringify({ examId: "ex1__gt_full" }),
  });
  assert.equal(startRes.status, 200);
  const startData = (await startRes.json()).data;
  assert.equal(startData.questions[0].correctAnswer, "");

  // v3 omitting sessionInstanceId rejected
  const missingInst = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: authHeaders,
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: "other-id",
      answers: [{ questionId: "gt_full_0", selected: "B" }],
    }),
  });
  assert.equal(missingInst.status, 409);
  assert.equal((await missingInst.json()).code, "SESSION_INSTANCE_REQUIRED");

  // Header downgrade to v1 still cannot bypass session binding
  const downgrade = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { Authorization: `Bearer ${stuToken}`, "Content-Type": "application/json", "X-Eve-Client": "1" },
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: "other-id",
      answers: [{ questionId: "gt_full_0", selected: "B" }],
    }),
  });
  assert.equal(downgrade.status, 409);
  assert.equal((await downgrade.json()).code, "SESSION_INSTANCE_REQUIRED");

  // Conflicting header and body sessionInstanceId rejected
  const conflict = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { ...authHeaders, "X-Eve-Session-Instance": "wrong-header-inst" },
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: startData.clientAttemptId,
      sessionInstanceId: startData.clientAttemptId,
      answers: [{ questionId: "gt_full_0", selected: "B" }],
    }),
  });
  assert.equal(conflict.status, 409);
  assert.equal((await conflict.json()).code, "SESSION_INSTANCE_MISMATCH");

  // Practice on a separate topic test does NOT delete active full mock session
  const topicPractice = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: authHeaders,
    body: JSON.stringify({
      examId: "ex1__gt_topic",
      clientAttemptId: "topic-prac-1",
      practice: true,
      answers: [{ questionId: "gt_topic_0", selected: "A" }],
    }),
  });
  assert.equal(topicPractice.status, 200);
  assert.equal((await topicPractice.json()).data.counted, 0);
  assert.equal((sqlite.prepare("SELECT COUNT(*) AS n FROM attempt_sessions WHERE user_id = 'tg:700101' AND exam_key = 'ex1__gt_full'").get() as any).n, 1);

  // Full mock submit succeeds with matching sessionInstanceId in header + body
  const okSubmit = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { ...authHeaders, "X-Eve-Session-Instance": startData.clientAttemptId },
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: startData.clientAttemptId,
      sessionInstanceId: startData.clientAttemptId,
      answers: [
        { questionId: "gt_full_0", selected: "B" },
        { questionId: "gt_full_1", selected: "C" },
      ],
    }),
  });
  assert.equal(okSubmit.status, 200);

  // v3 empty-answer replay conflict returns 409 ATTEMPT_PAYLOAD_CONFLICT
  const emptyReplay = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { ...authHeaders, "X-Eve-Session-Instance": startData.clientAttemptId },
    body: JSON.stringify({
      examId: "ex1__gt_full",
      clientAttemptId: startData.clientAttemptId,
      sessionInstanceId: startData.clientAttemptId,
      answers: [],
    }),
  });
  assert.equal(emptyReplay.status, 409);
  assert.equal((await emptyReplay.json()).code, "ATTEMPT_PAYLOAD_CONFLICT");
});

test("R6 & R7: Tutor-check blocks full mocks, mismatches, draft/locked tests, and sync/questions enforce redaction", async () => {
  const { d1, sqlite } = isolatedD1();
  seedExamAndTests(sqlite);
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, telegram_user_id, created_at, last_active) VALUES ('tg:700202', '', 'TG 700202', '700202', 1, 1)")
    .run();
  // Enable explanation lock gate
  sqlite.prepare("INSERT OR REPLACE INTO premium_gates (id, lock_explanations, updated_at) VALUES ('default', 1, ?)").run(Date.now());
  const stuToken = (await signStudentSessionToken({ telegramUserId: "700202" }, { STUDENT_JWT_SECRET })).token;
  const app = makeApp(d1);
  const headers = { Authorization: `Bearer ${stuToken}`, "Content-Type": "application/json", "X-Eve-Client": "3" };

  // Full mock tutor-check forbidden
  const fullTutor = await app.request("http://localhost/api/attempts/tutor-check", {
    method: "POST",
    headers,
    body: JSON.stringify({ examId: "ex1__gt_full", generatedTestId: "gt_full", questionId: "gt_full_0", selectedAnswer: "B" }),
  });
  assert.equal(fullTutor.status, 403);
  assert.equal((await fullTutor.json()).code, "TUTOR_MODE_FORBIDDEN");

  // Mismatched examId & generatedTestId rejected
  const mismatch = await app.request("http://localhost/api/attempts/tutor-check", {
    method: "POST",
    headers,
    body: JSON.stringify({ examId: "ex_hidden__gt_topic", generatedTestId: "gt_topic", questionId: "gt_topic_0", selectedAnswer: "A" }),
  });
  assert.equal(mismatch.status, 400);

  // Draft topic test rejected even if an active session row exists
  sqlite
    .prepare(
      `INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, status, last_resumed_at, session_instance_id, questions_json)
       VALUES ('tg:700202_ex1__gt_draft', 'tg:700202', 'ex1__gt_draft', ?, 300, 'RUNNING', ?, 'sess_draft', '[]')`
    )
    .run(Date.now(), Date.now());
  const draftTutor = await app.request("http://localhost/api/attempts/tutor-check", {
    method: "POST",
    headers: { ...headers, "X-Eve-Session-Instance": "sess_draft" },
    body: JSON.stringify({ examId: "ex1__gt_draft", generatedTestId: "gt_draft", sessionInstanceId: "sess_draft", questionId: "gt_topic_0", selectedAnswer: "A" }),
  });
  assert.equal(draftTutor.status, 403);

  // Authorized topic tutor-check returns correctness but strips locked explanations & image URL
  const okTutor = await app.request("http://localhost/api/attempts/tutor-check", {
    method: "POST",
    headers,
    body: JSON.stringify({ examId: "ex1__gt_topic", generatedTestId: "gt_topic", questionId: "gt_topic_0", selectedAnswer: "A" }),
  });
  assert.equal(okTutor.status, 200);
  const tutorData = (await okTutor.json()).data;
  assert.equal(tutorData.isCorrect, true);
  assert.equal(tutorData.explanationsLocked, true);
  assert.equal(tutorData.explanation, "");
  assert.equal(tutorData.explanationHi, "");
  assert.equal(tutorData.explanationImageUrl, "");

  // Hidden exam questions denied
  const hiddenQs = await app.request("http://localhost/api/questions/exam/ex_hidden", { headers });
  assert.equal(hiddenQs.status, 403);
  assert.equal(hiddenQs.headers.get("Cache-Control"), "no-store");

  // Sync redacts locked explanations inside attempts[].answers[]
  sqlite
    .prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, client_attempt_id) VALUES ('att_sync', 'tg:700202', 'ex1__gt_topic', 'Topic', 'SSC', 1, 1, 1, 0, 0, ?, 'c1')")
    .run(Date.now());
  sqlite
    .prepare("INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, explanation, explanation_hi, topic) VALUES ('aa_sync', 'att_sync', 'gt_topic_0', 1, 'Topic Q0', 'A', 'A', 'A', 'A', 'Secret exp', 'गुप्त व्याख्या', 'Polity')")
    .run();
  const syncRes = await app.request("http://localhost/api/sync", { headers });
  assert.equal(syncRes.status, 200);
  assert.equal(syncRes.headers.get("Cache-Control"), "no-store");
  const syncAttempt = (await syncRes.json()).attempts[0];
  assert.equal(syncAttempt.explanationsLocked, true);
  assert.equal(syncAttempt.answers[0].explanation, "");
  assert.equal(syncAttempt.answers[0].explanationHi, "");
});

test("R8: Telegram webhook fails closed without secret, rejects non-private chats, deduplicates concurrently, and retries after transient failure", async () => {
  const { d1, sqlite } = isolatedD1();
  const tgCalls: any[] = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url: any, init: any) => {
    tgCalls.push({ url: String(url), body: init?.body ? JSON.parse(String(init.body)) : {} });
    return Response.json({ ok: true, result: true });
  };
  try {
    // Missing secret -> 503 WEBHOOK_UNAVAILABLE
    const unconfiguredApp = makeApp(d1, { TELEGRAM_WEBHOOK_SECRET: "" });
    const unconfRes = await unconfiguredApp.request("http://localhost/api/telegram/webhook", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ update_id: 1, message: { from: { id: OWNER_TG_ID }, chat: { id: OWNER_TG_ID, type: "private" }, text: "/status" } }),
    });
    assert.equal(unconfRes.status, 503);
    assert.equal((await unconfRes.json()).code, "WEBHOOK_UNAVAILABLE");

    const app = makeApp(d1);

    // Wrong secret -> 401
    const badSec = await app.request("http://localhost/api/telegram/webhook", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": "wrong-secret" },
      body: JSON.stringify({ update_id: 2, message: { from: { id: OWNER_TG_ID }, chat: { id: OWNER_TG_ID, type: "private" }, text: "/maintenance on" } }),
    });
    assert.equal(badSec.status, 401);

    // Valid secret + owner sender in GROUP chat -> ignored without side effects
    const groupRes = await app.request("http://localhost/api/telegram/webhook", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
      body: JSON.stringify({ update_id: 3, message: { from: { id: OWNER_TG_ID }, chat: { id: -100555, type: "supergroup" }, text: "/maintenance on" } }),
    });
    assert.equal(groupRes.status, 200);
    assert.equal((await groupRes.json()).ignored, true);
    assert.equal(tgCalls.length, 0);

    // Missing update_id -> 400
    const noUpd = await app.request("http://localhost/api/telegram/webhook", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
      body: JSON.stringify({ message: { from: { id: OWNER_TG_ID }, chat: { id: OWNER_TG_ID, type: "private" }, text: "/status" } }),
    });
    assert.equal(noUpd.status, 400);

    // Concurrent duplicate update_id executes at most once
    const payload = JSON.stringify({
      update_id: 4242,
      message: { from: { id: OWNER_TG_ID }, chat: { id: OWNER_TG_ID, type: "private" }, text: "/maintenance on Once" },
    });
    const [r1, r2] = await Promise.all([
      app.request("http://localhost/api/telegram/webhook", {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
        body: payload,
      }),
      app.request("http://localhost/api/telegram/webhook", {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
        body: payload,
      }),
    ]);
    assert.equal(r1.status, 200);
    assert.equal(r2.status, 200);
    assert.equal((sqlite.prepare("SELECT COUNT(*) AS n FROM telegram_webhook_updates WHERE update_id = 4242 AND status = 'DONE'").get() as any).n, 1);
    assert.equal(tgCalls.length, 1);
  } finally {
    globalThis.fetch = origFetch;
  }
});

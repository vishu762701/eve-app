import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { reportRoutes, adminReportRoutes, studentNotificationRoutes } from "../src/routes/reports.ts";
import { drainNotificationOutbox, buildReportResolutionMessage } from "../src/services/reportNotifications.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function buildApp(db, userRef, extraEnv = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: db, OWNER_EMAILS: OWNER_EMAIL, ...extraEnv };
    c.set("user", userRef.current);
    await next();
  });
  app.route("/api/reports", reportRoutes);
  app.route("/api/admin/reports", adminReportRoutes);
  app.route("/api/student/notifications", studentNotificationRoutes);
  return app;
}

function seedUser(sqlite, id, token = "") {
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT OR IGNORE INTO users (id, email, display_name, fcm_token, fcm_token_invalid, created_at, last_active)
       VALUES (?, ?, ?, ?, 0, ?, ?)`
    )
    .run(id, `${id}@eve.test`, id, token, now, now);
}

test("Pack 7B: Partial unique index, issue-cycle grouping, Reopened cycle & canonical fixed/dismissed", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const now = Date.now();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO exams (id, exam_name, category) VALUES ('ex_1', 'RAS Prelims', 'RPSC')").run();
  sqlite.prepare(
    `INSERT INTO questions (id, exam_id, topic, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation)
     VALUES ('q_cyc', 'ex_1', 'Math', '2+2=?', '3', '4', '5', '6', 'A', 'Old')`
  ).run();
  seedUser(sqlite, "stu_1");
  seedUser(sqlite, "stu_2");
  seedUser(sqlite, "stu_3");

  const userRef = { current: { uid: "stu_1", email: "stu_1@eve.test", isAdmin: false } };
  const app = buildApp(d1, userRef);

  // Student 1 submits content report -> cycle 1
  const r1 = await app.request("http://localhost/api/reports", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionId: "q_cyc", examId: "ex_1", examName: "RAS Prelims", questionText: "2+2=?", reason: "Wrong Question" }),
  });
  assert.equal(r1.status, 201);
  const r1j = await r1.json();
  assert.equal(r1j.data.reportCycleId, 1);

  // Duplicate pending by same student (different reason!) -> idempotent dedupe via partial unique index
  const r1Dup = await app.request("http://localhost/api/reports", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionId: "q_cyc", examId: "ex_1", examName: "RAS Prelims", questionText: "2+2=?", reason: "Formatting Issues" }),
  });
  assert.equal(r1Dup.status, 200);
  assert.equal((await r1Dup.json()).data.deduplicated, true);

  // Direct duplicate INSERT violates partial unique index
  assert.throws(() =>
    sqlite.prepare(
      `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type)
       VALUES ('dup_direct', 'q_cyc', 'ex_1', 'RAS', '2+2=?', 'Other', 'stu_1', 's1@eve.test', ?, 'pending', 'content')`
    ).run(now)
  );

  // Student 2 submits content report (joins cycle 1) + Student 3 submits technical report (separate group!)
  userRef.current = { uid: "stu_2", email: "stu_2@eve.test", isAdmin: false };
  const r2 = await app.request("http://localhost/api/reports", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionId: "q_cyc", examId: "ex_1", examName: "RAS Prelims", questionText: "2+2=?", reason: "No Solution" }),
  });
  assert.equal((await r2.json()).data.reportCycleId, 1);

  userRef.current = { uid: "stu_3", email: "stu_3@eve.test", isAdmin: false };
  const r3 = await app.request("http://localhost/api/reports", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionId: "q_cyc", examId: "ex_1", examName: "RAS Prelims", questionText: "2+2=?", reason: "Formatting Issues" }),
  });
  assert.equal(r3.status, 201);

  // Admin grouped list returns 2 separate groups (content cycle 1 with 2 reporters, technical cycle 1 with 1 reporter)
  userRef.current = { uid: "owner_1", email: OWNER_EMAIL, isAdmin: true };
  const grpRes = await app.request("http://localhost/api/admin/reports?status=pending");
  const grpJson = await grpRes.json();
  assert.equal(grpJson.data.length, 2);
  assert.equal(grpJson.data[0].reportType, "content");
  assert.equal(grpJson.data[0].distinctReporters, 2);
  assert.equal(grpJson.data[0].totalReports, 2);
  assert.equal(grpJson.data[0].isReopened, false);
  assert.equal(grpJson.data[1].reportType, "technical");
  assert.equal(grpJson.data[1].distinctReporters, 1);

  // Fix content cycle 1 -> marks ONLY content cycle 1 as 'fixed'; technical stays 'pending'
  const fixRes = await app.request(`http://localhost/api/admin/reports/${r1j.data.id}/fix-question`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      questionText: "2+2=?",
      optionA: "3", optionB: "4", optionC: "5", optionD: "6",
      correctAnswer: "B", explanation: "2+2 equals 4.",
    }),
  });
  assert.equal(fixRes.status, 200);
  const fixJson = await fixRes.json();
  assert.equal(fixJson.data.status, "fixed");
  assert.equal(fixJson.data.resolvedReportsCount, 2);

  // Technical report is untouched
  const stillPending = await (await app.request("http://localhost/api/admin/reports?status=pending")).json();
  assert.equal(stillPending.data.length, 1);
  assert.equal(stillPending.data[0].reportType, "technical");

  // Legacy 'resolved' row also appears under status=fixed
  sqlite.prepare(
    `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type, report_cycle_id, resolved_at)
     VALUES ('legacy_res', 'q_old', 'ex_1', 'RAS', 'Old?', 'Other', 'stu_1', 's1@eve.test', ?, 'resolved', 'content', 1, ?)`
  ).run(now - 5000, now - 1000);
  const fixedList = await (await app.request("http://localhost/api/admin/reports?status=fixed")).json();
  assert.equal(fixedList.data.length, 2);

  // Reopened cycle: Student 1 reports content on q_cyc again -> cycle 2 (isReopened = true)
  userRef.current = { uid: "stu_1", email: "stu_1@eve.test", isAdmin: false };
  const reopened = await app.request("http://localhost/api/reports", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionId: "q_cyc", examId: "ex_1", examName: "RAS Prelims", questionText: "2+2=?", reason: "Wrong Translation" }),
  });
  const reopenedJson = await reopened.json();
  assert.equal(reopenedJson.data.reportCycleId, 2);
  assert.equal(reopenedJson.data.isReopened, true);

  // Student inbox has unread 'fixed' notification mentioning exam name
  const inboxRes = await app.request("http://localhost/api/student/notifications");
  const inboxJson = await inboxRes.json();
  assert.equal(inboxJson.unreadCount, 1);
  assert.ok(inboxJson.data[0].body.includes("RAS Prelims"));

  // Mark single notification read
  const readRes = await app.request("http://localhost/api/student/notifications/read", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ id: inboxJson.data[0].id }),
  });
  assert.equal((await readRes.json()).unreadCount, 0);
});

test("Pack 7B: 3 structured dismiss reasons required with tailored messages", () => {
  const m1 = buildReportResolutionMessage({ outcome: "dismissed", examName: "SSC CGL", dismissReason: "verified_correct" });
  const m2 = buildReportResolutionMessage({ outcome: "dismissed", examName: "SSC CGL", dismissReason: "already_fixed" });
  const m3 = buildReportResolutionMessage({ outcome: "dismissed", examName: "SSC CGL", dismissReason: "unclear_report" });
  assert.notEqual(m1.title, m2.title);
  assert.notEqual(m2.title, m3.title);
  assert.match(m1.body, /verified/i);
  assert.match(m2.body, /already fixed/i);
  assert.match(m3.body, /more detail/i);
});

test("Pack 7B: 65-reporter outbox drains max 40 per run, retries transient errors, and conditionally clears UNREGISTERED tokens", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const now = Date.now();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);

  const insertRep = sqlite.prepare(
    `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type, report_cycle_id)
     VALUES (?, 'q_burst', 'ex_b', 'Patwar Exam', 'Burst Q?', 'Wrong Question', ?, ?, ?, 'pending', 'content', 1)`
  );
  for (let i = 1; i <= 65; i++) {
    const uid = `burst_u_${i}`;
    seedUser(sqlite, uid, `tok_${i}`);
    insertRep.run(`rep_b_${i}`, uid, `${uid}@eve.test`, now + i);
  }

  // Generate fake RS256 service account key for local OAuth stub
  const kp = await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );
  const pkcs8 = new Uint8Array(await crypto.subtle.exportKey("pkcs8", kp.privateKey));
  const pem = `-----BEGIN PRIVATE KEY-----\n${Buffer.from(pkcs8).toString("base64")}\n-----END PRIVATE KEY-----`;
  const fakeSa = JSON.stringify({
    project_id: "eve-test-proj",
    client_email: "fcm@eve-test-proj.iam.gserviceaccount.com",
    private_key: pem,
  });

  // Dismiss group atomically -> creates 65 inbox + 65 outbox rows
  const userRef = { current: { uid: "owner_1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(d1, userRef, { FCM_SERVICE_ACCOUNT_JSON: "" });

  // Missing dismissReason -> 400
  const bad = await app.request("http://localhost/api/admin/reports/rep_b_1/dismiss", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({}),
  });
  assert.equal(bad.status, 400);

  const dis = await app.request("http://localhost/api/admin/reports/rep_b_1/dismiss", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ dismissReason: "unclear_report" }),
  });
  assert.equal(dis.status, 200);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM student_notifications").get().c, 65);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM notification_push_outbox").get().c, 65);

  // Reset outbox rows back to pending (since empty FCM skipped them) to test bounded 40-recipient drain
  sqlite.prepare("UPDATE notification_push_outbox SET status = 'pending', next_retry_at = ?, attempts = 0").run(now);
  // Simulate user 2 rotated token right before UNREGISTERED came back -> must NOT erase new token
  const fakeFetch = async (url, init) => {
    if (String(url).includes("oauth2.googleapis.com")) {
      return new Response(JSON.stringify({ access_token: "tok_oauth", expires_in: 3600 }), { status: 200 });
    }
    const body = JSON.parse(init.body);
    const tkn = body.message.token;
    if (tkn === "tok_1") {
      return new Response(JSON.stringify({ error: { details: [{ errorCode: "UNREGISTERED" }], message: "NotRegistered" } }), { status: 404 });
    }
    if (tkn === "tok_2") {
      sqlite.prepare("UPDATE users SET fcm_token = 'tok_2_FRESH' WHERE id = 'burst_u_2'").run();
      return new Response(JSON.stringify({ error: { details: [{ errorCode: "UNREGISTERED" }], message: "NotRegistered" } }), { status: 404 });
    }
    if (tkn === "tok_3") {
      return new Response("server busy", { status: 503 });
    }
    return new Response(JSON.stringify({ name: "ok" }), { status: 200 });
  };

  const env = { DB: d1, FCM_SERVICE_ACCOUNT_JSON: fakeSa };
  const drain1 = await drainNotificationOutbox(env, { now, maxRecipients: 40, concurrency: 5, fetchImpl: fakeFetch });
  assert.equal(drain1.claimed, 40);
  assert.equal(drain1.sent, 37);
  assert.equal(drain1.retried, 1);
  assert.equal(drain1.deadLettered, 2);
  assert.equal(drain1.tokensCleared, 1);

  // tok_1 cleared, tok_2_FRESH preserved!
  assert.equal(sqlite.prepare("SELECT fcm_token, fcm_token_invalid FROM users WHERE id = 'burst_u_1'").get().fcm_token, "");
  assert.equal(sqlite.prepare("SELECT fcm_token, fcm_token_invalid FROM users WHERE id = 'burst_u_1'").get().fcm_token_invalid, 1);
  assert.equal(sqlite.prepare("SELECT fcm_token FROM users WHERE id = 'burst_u_2'").get().fcm_token, "tok_2_FRESH");

  // Second drain picks up remaining 25 due rows (tok_3 is backed off in the future)
  const drain2 = await drainNotificationOutbox(env, { now: now + 1000, maxRecipients: 40, concurrency: 5, fetchImpl: fakeFetch });
  assert.equal(drain2.claimed, 25);
  assert.equal(drain2.sent, 25);
});

import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import { Hono } from "hono";
import workerModule from "../src/index.ts";
import {
  enforceStudentMaintenanceMode,
  getStudentMaintenanceRoutePolicy,
} from "../src/middleware/authMiddleware.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { premiumRoutes } from "../src/routes/premium.ts";
import { MINIAPP_SCRIPT } from "../src/miniapp/script.ts";

const worker = workerModule.default || workerModule;

function isolatedD1() {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec("PRAGMA foreign_keys = ON");
  const migrationsDir = new URL("../migrations/", import.meta.url);
  const files = readdirSync(migrationsDir).filter((x) => x.endsWith(".sql")).sort();
  for (const name of files) {
    sqlite.exec(readFileSync(new URL("../migrations/" + name, import.meta.url), "utf8"));
  }
  return {
    sqlite,
    d1: {
      prepare(query) {
        function makeStmt(boundValues = []) {
          return {
            bind(...values) {
              return makeStmt(values);
            },
            async run() {
              const info = sqlite.prepare(query).run(...boundValues);
              return { meta: { changes: info.changes } };
            },
            async first() {
              return sqlite.prepare(query).get(...boundValues) || null;
            },
            async all() {
              return { results: sqlite.prepare(query).all(...boundValues) };
            },
          };
        }
        return makeStmt();
      },
      async batch(statements) {
        sqlite.exec("BEGIN");
        try {
          const results = [];
          for (const statement of statements) {
            results.push(await statement.run());
          }
          sqlite.exec("COMMIT");
          return results;
        } catch (err) {
          sqlite.exec("ROLLBACK");
          throw err;
        }
      },
    },
  };
}

function seedOwnerAndStudent(sqlite) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, 1000)").run("owner@eve.test");
  sqlite.prepare("INSERT OR IGNORE INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, 1000, 1000)").run("stu-1", "stu1@test.com", "Student One");
  sqlite.prepare("INSERT OR IGNORE INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, 1000, 1000)").run("stu-2", "stu2@test.com", "Student Two");
}

function makeStudentApp(d1, userRef, extraEnv = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      FIREBASE_PROJECT_ID: "test-project",
      OWNER_EMAILS: "owner@eve.test",
      ...extraEnv,
    };
    const u = userRef.current;
    c.set("user", u);
    const blocked = await enforceStudentMaintenanceMode(c, u, c.req.path);
    if (blocked) return blocked;
    return next();
  });
  app.route("/api/admin", adminRoutes);
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/premium", premiumRoutes);
  app.get("/api/rooms", (c) => c.json({ success: true, data: [] }));
  app.get("/api/broadcasts", (c) => c.json({ success: true, data: [] }));
  app.get("/api/bookmarks", (c) => c.json({ success: true, data: [] }));
  app.post("/api/reports", (c) => c.json({ success: true }));
  app.post("/api/feedback/messages", (c) => c.json({ success: true }));
  app.get("/api/pins", (c) => c.json({ success: true, data: [] }));
  app.get("/api/questions/stats", (c) => c.json({ success: true, data: {} }));
  app.get("/api/sync", (c) => c.json({ success: true, data: {} }));
  app.get("/api/auth/me", (c) => c.json({ success: true, data: { uid: c.get("user").uid } }));
  return app;
}

test("Route allowlist policy classifies ALLOW, BLOCK, and ACTIVE_ATTEMPT_ONLY accurately", () => {
  // Explicitly ALLOW
  assert.equal(getStudentMaintenanceRoutePolicy("/api/auth/me", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/auth/telegram-student-session", "POST"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/app-config", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/sync", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/health", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/health/d1", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/legal/privacy", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/admin/dashboard", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/mcp", "POST"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/premium/webhook", "POST"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/premium/status", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/premium/orders/ORD_123/status", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/maintenance/avatar", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/exams/ex1/avatar", "GET"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/banners/b1/media", "GET"), "ALLOW");

  // ACTIVE_ATTEMPT_ONLY
  assert.equal(getStudentMaintenanceRoutePolicy("/api/attempts/start", "POST"), "ACTIVE_ATTEMPT_ONLY");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/attempts/pause", "POST"), "ACTIVE_ATTEMPT_ONLY");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/attempts/resume", "POST"), "ACTIVE_ATTEMPT_ONLY");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/attempts/submit", "POST"), "ACTIVE_ATTEMPT_ONLY");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/attempts/sessions", "GET"), "ACTIVE_ATTEMPT_ONLY");

  // Default BLOCK during Full-App maintenance
  for (const path of [
    "/api/rooms",
    "/api/broadcasts",
    "/api/bookmarks",
    "/api/premium/plan",
    "/api/premium/orders/create",
    "/api/reports",
    "/api/feedback/messages",
    "/api/pins",
    "/api/questions/stats",
    "/api/exams",
    "/api/generated-tests",
    "/api/leaderboard",
    "/api/polls",
    "/api/attempts",
    "/api/attempts/locks",
    "/api/users/sync",
  ]) {
    assert.equal(getStudentMaintenanceRoutePolicy(path, "GET"), "BLOCK", `Expected BLOCK for ${path}`);
  }
});

test("Active in-flight attempt continues (pause/resume/submit) while new attempt starts & student routes block with strict 503 contract", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwnerAndStudent(sqlite);

  sqlite.prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, publish_mode) VALUES ('ex-1', 'SSC CGL', 'SSC', 30, 1, 'live')").run();
  const qJson = JSON.stringify([
    { id: "q1", questionText: "2+2?", optionA: "3", optionB: "4", optionC: "5", optionD: "6", correctAnswer: "B", explanation: "4", topic: "Math" },
  ]);
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES ('gt-1', 'ex-1', 'SSC CGL', 'Test 1', 'Mock 1', 1000, 'live', 1, ?)").run(qJson);

  const userRef = { current: { uid: "stu-1", email: "stu1@test.com", displayName: "Student One", isAdmin: false } };
  const app = makeStudentApp(d1, userRef);

  // 1. stu-1 starts an attempt BEFORE maintenance turns ON
  const startRes = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1__gt-1" }),
  });
  assert.equal(startRes.status, 200);
  const startBody = await startRes.json();
  const clientAttemptId = startBody.data.clientAttemptId;
  assert.ok(clientAttemptId);

  // 2. Owner enables Full-App maintenance with future endAt
  const futureEndAt = Date.now() + 600_000;
  userRef.current = { uid: "own-1", email: "owner@eve.test", displayName: "Owner", isAdmin: true };
  const putRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      maintenance_mode: true,
      maintenance_message: "Upgrading D1 cluster",
      maintenance_end_at: futureEndAt,
      maintenance_eta: "10 mins",
      maintenance_timer_style: "soft_pill",
    }),
  });
  assert.equal(putRes.status, 200);
  const putData = (await putRes.json()).data;
  assert.ok(typeof putData.maintenance_started_at === "number" && putData.maintenance_started_at > 0);

  // 3. stu-2 (NO active attempt) is blocked on starting a new attempt and all protected student routes with strict 503 contract
  userRef.current = { uid: "stu-2", email: "stu2@test.com", displayName: "Student Two", isAdmin: false };
  const blockedStart = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1__gt-1" }),
  });
  assert.equal(blockedStart.status, 503);
  assert.equal(blockedStart.headers.get("Cache-Control"), "no-store");
  const retryAfter = Number(blockedStart.headers.get("Retry-After"));
  assert.ok(Number.isInteger(retryAfter) && retryAfter > 0 && retryAfter <= 600);
  const blockedJson = await blockedStart.json();
  assert.equal(blockedJson.success, false);
  assert.equal(blockedJson.code, "MAINTENANCE_ACTIVE");
  assert.equal(blockedJson.maintenanceMessage, "Upgrading D1 cluster");
  assert.equal(blockedJson.endAt, futureEndAt);
  assert.ok(typeof blockedJson.serverNow === "number" && blockedJson.serverNow > 0);
  assert.equal(blockedJson.maintenanceTimerStyle, "soft_pill");

  for (const blockedPath of ["/api/rooms", "/api/broadcasts", "/api/bookmarks", "/api/pins", "/api/questions/stats", "/api/attempts/sessions"]) {
    const res = await app.request(`http://localhost${blockedPath}`);
    assert.equal(res.status, 503, `Expected 503 for ${blockedPath}`);
    assert.equal((await res.json()).code, "MAINTENANCE_ACTIVE");
  }

  // Allowed endpoints still work for stu-2 during maintenance
  assert.equal((await app.request("http://localhost/api/sync")).status, 200);
  assert.equal((await app.request("http://localhost/api/auth/me")).status, 200);
  assert.equal((await app.request("http://localhost/api/premium/status")).status, 200);

  // 4. stu-1 (WITH existing IN_PROGRESS attempt) CANNOT start a different test, CAN pause/resume/submit their active test
  userRef.current = { uid: "stu-1", email: "stu1@test.com", displayName: "Student One", isAdmin: false };
  const blockedOtherStart = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-other" }),
  });
  assert.equal(blockedOtherStart.status, 503);

  const pauseRes = await app.request("http://localhost/api/attempts/pause", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1__gt-1" }),
  });
  assert.equal(pauseRes.status, 200);

  const resumeRes = await app.request("http://localhost/api/attempts/resume", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1__gt-1" }),
  });
  assert.equal(resumeRes.status, 200);

  const submitRes = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "ex-1__gt-1",
      examName: "SSC CGL",
      clientAttemptId,
      answers: [{ questionId: "gt-1_0", selected: "B" }],
    }),
  });
  assert.equal(submitRes.status, 200);
  assert.equal((await submitRes.json()).success, true);

  // Idempotent retry of the same submit stays allowed even after attempt_sessions row is deleted
  const retrySubmitRes = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "ex-1__gt-1",
      examName: "SSC CGL",
      clientAttemptId,
      answers: [{ questionId: "gt-1_0", selected: "B" }],
    }),
  });
  assert.equal(retrySubmitRes.status, 200);

  // 5. After active test is submitted, stu-1 cannot start a fresh attempt while maintenance is active
  const postSubmitNewStart = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1__gt-1" }),
  });
  assert.equal(postSubmitNewStart.status, 503);
});

test("Payment webhook, order status verification, and entitlement status succeed during Full-App maintenance", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwnerAndStudent(sqlite);

  const secret = "super_strong_test_webhook_secret_32_chars_min";
  sqlite.prepare("INSERT INTO app_content (id, title, body, updated_at) VALUES ('app_config', 'Config', ?, 1000)").run(
    JSON.stringify({ maintenance_mode: true, maintenance_message: "Maintenance", maintenance_end_at: 0 })
  );
  sqlite.prepare(
    `INSERT INTO premium_orders (id, user_id, user_email, plan_id, plan_name, amount, currency, duration_days, is_lifetime, payment_method, provider_order_id, status, created_at, expires_at, paid_at, metadata_json)
     VALUES ('ORD_MAINT_1', 'stu-1', 'stu1@test.com', 'default', 'Pro', 99, 'INR', 30, 0, 'upi', 'ORD_MAINT_1', 'CREATED', 1000, ?, 0, '{}')`
  ).run(Date.now() + 600_000);

  const userRef = { current: { uid: "stu-1", email: "stu1@test.com", displayName: "Student One", isAdmin: false } };
  const app = makeStudentApp(d1, userRef, { PREMIUM_WEBHOOK_SECRET: secret });

  // New order creation is blocked during maintenance
  const createRes = await app.request("http://localhost/api/premium/orders/create", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ paymentMethod: "upi" }),
  });
  assert.equal(createRes.status, 503);
  assert.equal(createRes.headers.get("Retry-After"), null); // No Retry-After when endAt == 0

  // Existing payment webhook settles & activates entitlement
  const payload = JSON.stringify({
    orderId: "ORD_MAINT_1",
    providerPaymentId: "PAY_MAINT_1",
    status: "SUCCESS",
    amount: 99,
    currency: "INR",
  });
  const sig = crypto.createHmac("sha256", secret).update(payload).digest("hex");
  const whRes = await app.request("http://localhost/api/premium/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Signature": sig },
    body: payload,
  });
  assert.equal(whRes.status, 200);
  assert.equal((await whRes.json()).data.entitlementActivated, true);

  // Order verification & entitlement status stay allowed
  const orderStatusRes = await app.request("http://localhost/api/premium/orders/ORD_MAINT_1/status");
  assert.equal(orderStatusRes.status, 200);
  assert.equal((await orderStatusRes.json()).data.status, "SUCCESS");

  const entRes = await app.request("http://localhost/api/premium/status");
  assert.equal(entRes.status, 200);
  assert.equal((await entRes.json()).data.isPremium, true);
});

test("GET /api/app-config bypasses edge/memory cache completely and D1 errors never emit MAINTENANCE_ACTIVE", async () => {
  let configRow = { maintenance_mode: false, maintenance_message: "Online" };
  const mockDb = {
    prepare: () => ({
      first: async () => ({ body: JSON.stringify(configRow), updated_at: 1000, updated_by: "owner@eve.test" }),
    }),
  };

  // 1. Read OFF -> Cache-Control: no-store
  const res1 = await worker.fetch(new Request("https://example.test/api/app-config"), { DB: mockDb }, {});
  assert.equal(res1.status, 200);
  assert.equal(res1.headers.get("Cache-Control"), "no-store");
  assert.equal((await res1.json()).data.maintenanceMode, false);

  // 2. Toggle ON in DB directly without purgeEdgeCache -> immediate propagation (no stale cache)
  configRow = { maintenance_mode: true, maintenance_message: "Emergency Maint", maintenance_started_at: 123456 };
  const res2 = await worker.fetch(new Request("https://example.test/api/app-config"), { DB: mockDb }, {});
  assert.equal(res2.status, 200);
  assert.equal(res2.headers.get("Cache-Control"), "no-store");
  const json2 = await res2.json();
  assert.equal(json2.data.maintenanceMode, true);
  assert.equal(json2.data.maintenanceStartedAt, 123456);

  // 3. D1 failure in middleware never emits MAINTENANCE_ACTIVE
  const brokenDb = { prepare() { throw new Error("D1 down"); } };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: brokenDb };
    const blocked = await enforceStudentMaintenanceMode(c, { uid: "s1", email: "", displayName: "S", isAdmin: false }, "/api/exams");
    if (blocked) return blocked;
    return next();
  });
  app.get("/api/exams", (c) => c.json({ success: true }));
  const res3 = await app.request("http://localhost/api/exams");
  assert.equal(res3.status, 200);
});

test("GET /api/admin/dashboard returns separate test counts, openReportsCount, and appStatus.maintenanceStartedAt", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwnerAndStudent(sqlite);

  sqlite.prepare("INSERT INTO exams (id, exam_name, category, publish_mode) VALUES ('ex-1', 'Exam 1', 'SSC', 'live')").run();
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, review_status, question_count, questions_json) VALUES ('t-live', 'ex-1', 'Exam 1', 'T1', 'Live', 1, 'live', 'approved', 0, '[]')").run();
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, review_status, question_count, questions_json) VALUES ('t-draft', 'ex-1', 'Exam 1', 'T2', 'Draft', 2, 'draft', 'pending', 0, '[]')").run();
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, review_status, question_count, questions_json) VALUES ('t-paused', 'ex-1', 'Exam 1', 'T3', 'Paused', 3, 'paused', 'approved', 0, '[]')").run();
  sqlite.prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, review_status, question_count, questions_json) VALUES ('t-rej', 'ex-1', 'Exam 1', 'T4', 'Rejected', 4, 'rejected', 'rejected', 0, '[]')").run();
  sqlite.prepare("INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type) VALUES ('r1', 'q1', 'ex-1', 'Exam 1', 'Q1', 'typo', 'stu-1', 'stu1@test.com', 1000, 'pending', 'error')").run();
  sqlite.prepare("INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type) VALUES ('r2', 'q2', 'ex-1', 'Exam 1', 'Q2', 'old', 'stu-1', 'stu1@test.com', 1000, 'resolved', 'error')").run();
  sqlite.prepare("INSERT INTO app_content (id, title, body, updated_at) VALUES ('app_config', 'Config', ?, 1000)").run(
    JSON.stringify({ maintenance_mode: true, maintenance_started_at: 987654321, maintenance_end_at: 1999999999999, minimum_supported_version_code: 42 })
  );

  const userRef = { current: { uid: "own-1", email: "owner@eve.test", displayName: "Owner", isAdmin: true } };
  const app = makeStudentApp(d1, userRef);
  const res = await app.request("http://localhost/api/admin/dashboard");
  assert.equal(res.status, 200);
  const data = (await res.json()).data;

  assert.equal(data.appStatus.maintenanceMode, true);
  assert.equal(data.appStatus.maintenanceStartedAt, 987654321);
  assert.equal(data.appStatus.maintenanceEndAt, 1999999999999);
  assert.equal(data.appStatus.minSupportedVersionCode, 42);

  assert.equal(data.metrics.totalTests, 4);
  assert.equal(data.metrics.liveTests, 1);
  assert.equal(data.metrics.draftTests, 1);
  assert.equal(data.metrics.pausedTests, 1);
  assert.equal(data.metrics.rejectedTests, 1);
  assert.equal(data.metrics.pendingReviewTests, 1);
  assert.equal(data.metrics.openReportsCount, 1);
  assert.equal(data.metrics.pendingReports, 1);
});

test("Mini App Announcements tab uses Announcements labels and preserves external channel under Config", () => {
  assert.ok(MINIAPP_SCRIPT.includes("'Announcements (' + broadcasts.length + ')'"));
  assert.ok(MINIAPP_SCRIPT.includes("Send Announcement Now"));
  assert.ok(MINIAPP_SCRIPT.includes("toast('Announcement sent!')"));
  assert.ok(!MINIAPP_SCRIPT.includes("chTgUser"));
  assert.ok(!MINIAPP_SCRIPT.includes("Broadcast History"));
  assert.ok(MINIAPP_SCRIPT.includes("id=\"cfgTgCh\""));
  assert.ok(MINIAPP_SCRIPT.includes("Official Telegram Channel (@username)"));
});

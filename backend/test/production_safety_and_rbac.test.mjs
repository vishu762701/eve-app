import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { adminRoutes } from "../src/routes/admin.ts";
import { monitoringRoutes } from "../src/routes/monitoring.ts";
import { adminAuditLogRoutes } from "../src/routes/reports.ts";
import { premiumRoutes } from "../src/routes/premium.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { broadcastRoutes } from "../src/routes/broadcasts.ts";
import { pollRoutes } from "../src/routes/polls.ts";
import { telegramMiniAppApi } from "../src/routes/telegramMiniApp.ts";

const OWNER_EMAIL = "owner@eve.test";
const WEBHOOK_SECRET = "test-only-webhook-signing-secret-32-chars";

function seedAdminWithRights(sqlite, email, rights, customTitle = "Admin") {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run(email, 1000);
  if (rights !== null) {
    sqlite
      .prepare(
        "INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)"
      )
      .run(email, JSON.stringify(rights), customTitle, 1000);
  }
  return { uid: `uid_${email}`, email, displayName: customTitle, isAdmin: true, emailVerified: true };
}

function buildApp(d1, activeUserRef, extraEnv = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      OWNER_EMAILS: OWNER_EMAIL,
      FIREBASE_PROJECT_ID: "test-project",
      PREMIUM_WEBHOOK_SECRET: WEBHOOK_SECRET,
      ...extraEnv,
    };
    c.set("user", activeUserRef.current);
    await next();
  });
  app.route("/api/admin/system", monitoringRoutes);
  app.route("/api/admin/audit-log", adminAuditLogRoutes);
  app.route("/api/admin", adminRoutes);
  app.route("/api/premium", premiumRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/broadcasts", broadcastRoutes);
  app.route("/api/polls", pollRoutes);
  app.route("/api/telegram/miniapp", telegramMiniAppApi);
  return app;
}

function signWebhook(bodyText) {
  return crypto.createHmac("sha256", WEBHOOK_SECRET).update(bodyText).digest("hex");
}

test("Clear Test Orders deletes ONLY sandbox/test orders, preserves real customer orders, and supports dryRun=true", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef);

  const now = Date.now();
  const insertOrder = sqlite.prepare(
    `INSERT INTO premium_orders (
       id, user_id, user_email, plan_name, amount, currency, duration_days, is_lifetime,
       payment_method, provider_order_id, provider_payment_id, status, created_at, expires_at, paid_at
     ) VALUES (?, ?, ?, 'Eve Premium', 99, 'INR', 30, 0, ?, ?, ?, ?, ?, ?, ?)`
  );

  // Real customer UPI/QR orders across all non-sandbox statuses -> MUST NEVER BE DELETED
  insertOrder.run("ORD_REAL_CREATED", "u1", "u1@eve.app", "upi", "ORD_REAL_CREATED", "", "CREATED", now, now + 600000, 0);
  insertOrder.run("ORD_REAL_PENDING", "u2", "u2@eve.app", "qr", "ORD_REAL_PENDING", "", "PENDING", now, now + 600000, 0);
  insertOrder.run("ORD_REAL_EXPIRED", "u3", "u3@eve.app", "upi", "ORD_REAL_EXPIRED", "", "EXPIRED", now - 900000, now - 300000, 0);
  insertOrder.run("ORD_REAL_FAILED", "u4", "u4@eve.app", "qr", "ORD_REAL_FAILED", "PAY_FAIL_1", "FAILED", now - 500000, now - 100000, 0);
  insertOrder.run("ORD_REAL_SUCCESS", "u5", "u5@eve.app", "upi", "ORD_REAL_SUCCESS", "PAY_OK_1", "SUCCESS", now - 500000, now, now - 400000);
  // Real order whose id starts with TESTER_ (not TEST_!) must also be preserved
  insertOrder.run("TESTER_REAL_1", "u6", "u6@eve.app", "upi", "ORD_TESTER", "", "PENDING", now, now + 600000, 0);

  // Sandbox/test orders across each matching rule -> SHOULD BE DELETED
  insertOrder.run("ORD_SBX_METHOD", "adm", "adm@eve.app", "sandbox", "ORD_SBX", "", "CREATED", now, now + 600000, 0);
  insertOrder.run("SANDBOX_001", "adm", "adm@eve.app", "upi", "", "", "SUCCESS", now, now + 600000, now);
  insertOrder.run("test_002", "adm", "adm@eve.app", "qr", "", "", "FAILED", now, now + 600000, 0);
  insertOrder.run("ORD_PROV_ORD", "adm", "adm@eve.app", "upi", "sandbox_order_9", "", "PENDING", now, now + 600000, 0);
  insertOrder.run("ORD_PROV_PAY", "adm", "adm@eve.app", "upi", "ORD_9", "SANDBOX_PAY_9", "SUCCESS", now, now + 600000, now);

  // 1. dryRun=true via query param returns exact count without deleting or auditing
  const dryQueryRes = await app.request("http://localhost/api/admin/premium/orders/clear-test?dryRun=true", {
    method: "POST",
  });
  assert.equal(dryQueryRes.status, 200);
  const dryQueryJson = await dryQueryRes.json();
  assert.equal(dryQueryJson.success, true);
  assert.equal(dryQueryJson.data.dryRun, true);
  assert.equal(dryQueryJson.data.wouldDeleteCount, 5);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders").get().c, 11);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log").get().c, 0);

  // 2. dryRun=true via JSON body also previews without deleting
  const dryBodyRes = await app.request("http://localhost/api/admin/premium/orders/clear-test", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ dryRun: true }),
  });
  assert.equal(dryBodyRes.status, 200);
  assert.equal((await dryBodyRes.json()).data.wouldDeleteCount, 5);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders").get().c, 11);

  // 3. Real clear removes ONLY the 5 sandbox/test orders and leaves all 6 real customer orders intact
  const clearRes = await app.request("http://localhost/api/admin/premium/orders/clear-test", {
    method: "POST",
  });
  assert.equal(clearRes.status, 200);
  const clearJson = await clearRes.json();
  assert.equal(clearJson.data.deletedCount, 5);

  const remaining = sqlite.prepare("SELECT id FROM premium_orders ORDER BY id ASC").all().map((r) => r.id);
  assert.deepEqual(remaining, [
    "ORD_REAL_CREATED",
    "ORD_REAL_EXPIRED",
    "ORD_REAL_FAILED",
    "ORD_REAL_PENDING",
    "ORD_REAL_SUCCESS",
    "TESTER_REAL_1",
  ]);
  assert.equal(
    sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'PREMIUM_TEST_ORDERS_CLEARED'").get().c,
    1
  );
});

test("GET /api/admin/premium/transactions clamps limit (1..200) and returns full reconciliation summary", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef);

  const now = Date.now();
  const insertOrder = sqlite.prepare(
    `INSERT INTO premium_orders (
       id, user_id, user_email, plan_name, amount, currency, duration_days, is_lifetime,
       payment_method, status, created_at, expires_at, paid_at
     ) VALUES (?, 'u1', 'u1@eve.app', 'Eve Premium', 99, 'INR', 30, 0, 'upi', ?, ?, ?, ?)`
  );

  // 105 PAID orders + 1 active pending + 2 stale pending + 1 failed + 1 expired + 1 refunded = 111 total
  for (let i = 0; i < 105; i++) {
    insertOrder.run(`ORD_PAID_${i}`, "SUCCESS", now - i * 10, now + 600000, now - i * 10);
  }
  insertOrder.run("ORD_PEND_ACTIVE", "CREATED", now, now + 600000, 0);
  insertOrder.run("ORD_PEND_STALE_1", "CREATED", now - 900000, now - 100000, 0);
  insertOrder.run("ORD_PEND_STALE_2", "PENDING", now - 800000, now - 50000, 0);
  insertOrder.run("ORD_FAIL_1", "FAILED", now - 50000, now - 1000, 0);
  insertOrder.run("ORD_EXP_1", "EXPIRED", now - 50000, now - 1000, 0);
  insertOrder.run("ORD_REF_1", "REFUNDED", now - 50000, now - 1000, now - 40000);

  // Negative, zero, NaN, float -> clamped to default 100 (never unlimited!)
  for (const badLimit of ["-1", "-999", "0", "abc", "12.5"]) {
    const res = await app.request(`http://localhost/api/admin/premium/transactions?limit=${badLimit}`);
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.data.length, 100, `Expected default 100 rows for limit=${badLimit}`);
  }

  // > 200 -> clamped to max 200 (all 111 fit inside 200)
  const bigRes = await app.request("http://localhost/api/admin/premium/transactions?limit=999");
  assert.equal(bigRes.status, 200);
  const bigJson = await bigRes.json();
  assert.equal(bigJson.data.length, 111);

  // Valid small limit + status filter still returns full-table reconciliation counts
  const filteredRes = await app.request("http://localhost/api/admin/premium/transactions?limit=2&status=FAILED");
  assert.equal(filteredRes.status, 200);
  const filteredJson = await filteredRes.json();
  assert.equal(filteredJson.data.length, 1);
  assert.equal(filteredJson.data[0].orderId, "ORD_FAIL_1");
  assert.deepEqual(filteredJson.reconciliation, {
    paid: 105,
    pending: 1,
    stalePending: 2,
    failed: 1,
    expired: 1,
    refunded: 1,
  });
});

test("Concurrent duplicate webhook deliveries activate/extend Premium strictly ONCE and reject cross-order duplicate providerPaymentId", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const student = { uid: "stu_race", email: "race@eve.app", displayName: "Race Student", isAdmin: false };
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, 1000, 1000)")
    .run(student.uid, student.email, student.displayName);

  const now = Date.now();
  const baseExpiry = now + 10 * 86400000;
  // Student already has an active 10-day entitlement; buying 30 days should yield +30 days ONCE (baseExpiry + 30d), NOT +60 days.
  sqlite
    .prepare(
      `INSERT INTO premium_entitlements (
         user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
         activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
       ) VALUES (?, 'default', 'Premium Pro', 'ORD_OLD', 'PAY_OLD', ?, ?, 0, 'ACTIVE', 'PAYMENT', ?, ?)`
    )
    .run(student.uid, now - 86400000, baseExpiry, now - 86400000, now - 86400000);

  sqlite
    .prepare(
      `INSERT INTO premium_orders (
         id, user_id, user_email, plan_id, plan_name, amount, currency, duration_days, is_lifetime,
         payment_method, provider_order_id, status, created_at, expires_at, paid_at
       ) VALUES ('ORD_RACE_1', ?, ?, 'default', 'Premium Pro', 99, 'INR', 30, 0, 'upi', 'ORD_RACE_1', 'CREATED', ?, ?, 0)`
    )
    .run(student.uid, student.email, now, now + 600000);

  sqlite
    .prepare(
      `INSERT INTO premium_orders (
         id, user_id, user_email, plan_id, plan_name, amount, currency, duration_days, is_lifetime,
         payment_method, provider_order_id, status, created_at, expires_at, paid_at
       ) VALUES ('ORD_OTHER_2', ?, ?, 'default', 'Premium Pro', 99, 'INR', 30, 0, 'upi', 'ORD_OTHER_2', 'CREATED', ?, ?, 0)`
    )
    .run(student.uid, student.email, now, now + 600000);

  const activeUserRef = { current: student };
  const app = buildApp(d1, activeUserRef);

  const payload1 = JSON.stringify({
    orderId: "ORD_RACE_1",
    providerPaymentId: "PAY_SHARED_123",
    status: "SUCCESS",
    amount: 99,
    currency: "INR",
  });
  const sig1 = signWebhook(payload1);
  const fire1 = () =>
    app.request("http://localhost/api/premium/webhook", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Eve-Signature": sig1 },
      body: payload1,
    });

  // Concurrent delivery!
  const [r1, r2] = await Promise.all([fire1(), fire1()]);
  assert.equal(r1.status, 200);
  assert.equal(r2.status, 200);
  const [j1, j2] = await Promise.all([r1.json(), r2.json()]);

  const activatedCount = [j1, j2].filter((j) => j.data?.entitlementActivated === true).length;
  assert.equal(activatedCount, 1, "Only one concurrent webhook delivery may claim activation");

  const ent = sqlite.prepare("SELECT * FROM premium_entitlements WHERE user_id = ?").get(student.uid);
  assert.equal(ent.expires_at, baseExpiry + 30 * 86400000, "Entitlement must be extended by 30 days ONCE, not 60");
  assert.equal(ent.payment_order_id, "ORD_RACE_1");

  // Cross-order replay of same providerPaymentId must be rejected with 409
  const payloadDup = JSON.stringify({
    orderId: "ORD_OTHER_2",
    providerPaymentId: "PAY_SHARED_123",
    status: "SUCCESS",
    amount: 99,
    currency: "INR",
  });
  const dupRes = await app.request("http://localhost/api/premium/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Signature": signWebhook(payloadDup) },
    body: payloadDup,
  });
  assert.equal(dupRes.status, 409);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'ORD_OTHER_2'").get().status, "CREATED");

  // Late FAILED callback after SUCCESS must NOT overwrite SUCCESS
  const payloadLateFail = JSON.stringify({
    orderId: "ORD_RACE_1",
    status: "FAILED",
  });
  const failRes = await app.request("http://localhost/api/premium/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Signature": signWebhook(payloadLateFail) },
    body: payloadLateFail,
  });
  assert.equal(failRes.status, 200);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'ORD_RACE_1'").get().status, "SUCCESS");

  // Refunded order must NOT re-activate on late SUCCESS delivery
  const payloadRefund = JSON.stringify({ orderId: "ORD_RACE_1", status: "REFUNDED" });
  const refRes = await app.request("http://localhost/api/premium/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Signature": signWebhook(payloadRefund) },
    body: payloadRefund,
  });
  assert.equal(refRes.status, 200);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlements WHERE user_id = ?").get(student.uid).status, "REVOKED");

  const lateSuccessAfterRefund = await fire1();
  assert.equal(lateSuccessAfterRefund.status, 200);
  assert.equal((await lateSuccessAfterRefund.json()).data?.entitlementActivated, false);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'ORD_RACE_1'").get().status, "REFUNDED");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlements WHERE user_id = ?").get(student.uid).status, "REVOKED");
});

test("Audit log clear enforces olderThanDays retention, preserves AUDIT_LOG_CLEARED sentinels, and records atomic accountability", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef);

  const now = Date.now();
  const insertLog = sqlite.prepare(
    `INSERT INTO admin_audit_log (id, action_type, description, admin_email, actor_uid, timestamp, source)
     VALUES (?, ?, ?, ?, ?, ?, 'server')`
  );
  insertLog.run("old_1", "EXAM_CREATED", "Old exam", OWNER_EMAIL, owner.uid, now - 45 * 86400000);
  insertLog.run("recent_1", "CONFIG_UPDATED", "Recent config", OWNER_EMAIL, owner.uid, now - 2 * 86400000);
  insertLog.run("sentinel_0", "AUDIT_LOG_CLEARED", "Prior sentinel", OWNER_EMAIL, owner.uid, now - 60 * 86400000);

  // Invalid olderThanDays=0 rejected
  const badDays = await app.request("http://localhost/api/admin/audit-log?olderThanDays=0", { method: "DELETE" });
  assert.equal(badDays.status, 400);

  // Trying to delete AUDIT_LOG_CLEARED explicitly via types is rejected
  const badTypes = await app.request("http://localhost/api/admin/audit-log?types=AUDIT_LOG_CLEARED", {
    method: "DELETE",
  });
  assert.equal(badTypes.status, 400);

  // Prune olderThanDays=30 -> deletes old_1, preserves recent_1 AND sentinel_0, records new AUDIT_LOG_CLEARED
  const pruneRes = await app.request("http://localhost/api/admin/audit-log?olderThanDays=30&reason=routine_prune", {
    method: "DELETE",
  });
  assert.equal(pruneRes.status, 200);
  const pruneJson = await pruneRes.json();
  assert.equal(pruneJson.deletedCount, 1);
  assert.equal(pruneJson.data.sentinelActionType, "AUDIT_LOG_CLEARED");

  const afterPruneIds = sqlite.prepare("SELECT id FROM admin_audit_log").all().map((r) => r.id);
  assert.ok(!afterPruneIds.includes("old_1"));
  assert.ok(afterPruneIds.includes("recent_1"));
  assert.ok(afterPruneIds.includes("sentinel_0"));
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'AUDIT_LOG_CLEARED'").get().c, 2);

  // Clear all (including category=system) still preserves sentinels and records another sentinel
  const sysRes = await app.request("http://localhost/api/admin/audit-log?category=system", { method: "DELETE" });
  assert.equal(sysRes.status, 200);
  assert.equal((await sysRes.json()).deletedCount, 1); // deleted recent_1 only
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type != 'AUDIT_LOG_CLEARED'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'AUDIT_LOG_CLEARED'").get().c, 3);

  const latestSentinel = sqlite
    .prepare("SELECT * FROM admin_audit_log WHERE action_type = 'AUDIT_LOG_CLEARED' ORDER BY timestamp DESC LIMIT 1")
    .get();
  assert.equal(latestSentinel.admin_email, OWNER_EMAIL);
  assert.equal(latestSentinel.actor_uid, owner.uid);
  assert.equal(JSON.parse(latestSentinel.metadata).deletedCount, 1);
});

test("Dashboard computes accurate full-catalog exam status counts and gates exam catalog/metrics behind canViewExamCatalog", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const syllabusAdmin = seedAdminWithRights(sqlite, "syllabus@eve.app", ["manage_syllabus"], "Syllabus Lead");
  const premiumAdmin = seedAdminWithRights(sqlite, "premium@eve.app", ["manage_premium"], "Billing Admin");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef);

  const insertExam = sqlite.prepare(
    "INSERT INTO exams (id, exam_name, category, publish_mode) VALUES (?, ?, 'SSC', ?)"
  );
  insertExam.run("ex_live_1", "Live Exam 1", "live");
  insertExam.run("ex_live_2", "Live Exam 2", "live");
  insertExam.run("ex_draft_1", "Draft Exam 1", "draft");
  insertExam.run("ex_paused_1", "Paused Exam 1", "paused");
  insertExam.run("ex_archived_1", "Archived Exam 1", "archived");
  insertExam.run("ex_inherit_1", "Inherit Exam 1", "inherit");

  sqlite
    .prepare(
      "INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES ('gt1', 'ex_live_1', 'Live Exam 1', 'Test 1', 'Mock 1', 1000, 'live', 0, '[]')"
    )
    .run();

  // 1. Default app_config has default_publish_mode = 'draft' -> ex_inherit_1 counts as draft
  let res = await app.request("http://localhost/api/admin/dashboard");
  assert.equal(res.status, 200);
  let metrics = (await res.json()).data.metrics;
  assert.equal(metrics.totalExams, 6);
  assert.equal(metrics.publishedExams, 2);
  assert.equal(metrics.draftExams, 2);
  assert.equal(metrics.pausedExams, 1);
  assert.equal(metrics.archivedExams, 1);
  assert.equal(metrics.totalTests, 1);

  // 2. When global default_publish_mode = 'live', ex_inherit_1 counts as published
  sqlite
    .prepare("INSERT OR REPLACE INTO app_content (id, title, body, updated_at) VALUES ('app_config', 'App Config', ?, 1000)")
    .run(JSON.stringify({ default_publish_mode: "live" }));
  res = await app.request("http://localhost/api/admin/dashboard");
  metrics = (await res.json()).data.metrics;
  assert.equal(metrics.totalExams, 6);
  assert.equal(metrics.publishedExams, 3);
  assert.equal(metrics.draftExams, 1);
  assert.equal(metrics.pausedExams, 1);
  assert.equal(metrics.archivedExams, 1);

  // 3. Syllabus-only admin sees full exam catalog and exam search results
  activeUserRef.current = syllabusAdmin;
  const sylDash = await (await app.request("http://localhost/api/admin/dashboard")).json();
  assert.equal(sylDash.data.exams.length, 6);
  assert.equal(sylDash.data.metrics.totalExams, 6);
  assert.equal(sylDash.data.metrics.publishedExams, 3);

  const sylSearch = await (await app.request("http://localhost/api/admin/search?q=Live")).json();
  assert.equal(sylSearch.data.exams.length, 2);

  // 4. Premium-only admin WITHOUT exam permissions receives zeroed exam/test metrics and empty exams array
  activeUserRef.current = premiumAdmin;
  const premDash = await (await app.request("http://localhost/api/admin/dashboard")).json();
  assert.equal(premDash.data.exams.length, 0);
  assert.equal(premDash.data.metrics.totalExams, 0);
  assert.equal(premDash.data.metrics.publishedExams, 0);
  assert.equal(premDash.data.metrics.draftExams, 0);
  assert.equal(premDash.data.metrics.pausedExams, 0);
  assert.equal(premDash.data.metrics.archivedExams, 0);
  assert.equal(premDash.data.metrics.totalTests, 0);
  assert.equal(premDash.data.metrics.liveTests, 0);
  assert.equal(premDash.data.metrics.pendingReviewTests, 0);
  assert.equal(premDash.data.metrics.draftTests, 0);

  const premSearch = await (await app.request("http://localhost/api/admin/search?q=Live")).json();
  assert.equal(premSearch.data.exams.length, 0);
});

test("Multi-role RBAC matrix enforces exact granular permissions across all aligned endpoints", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, publish_mode) VALUES ('ex_rbac', 'RBAC Exam', 'SSC', 'live')")
    .run();

  const roles = {
    owner: seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner"),
    analytics: seedAdminWithRights(sqlite, "analytics@eve.app", ["view_analytics_logs"], "Analytics"),
    exams: seedAdminWithRights(sqlite, "exams@eve.app", ["manage_exams"], "Exams"),
    syllabus: seedAdminWithRights(sqlite, "syllabus@eve.app", ["manage_syllabus"], "Syllabus"),
    genTests: seedAdminWithRights(sqlite, "gentests@eve.app", ["manage_generated_tests"], "GenTests"),
    questions: seedAdminWithRights(sqlite, "questions@eve.app", ["manage_questions"], "Questions"),
    premium: seedAdminWithRights(sqlite, "premium@eve.app", ["manage_premium"], "Premium"),
    config: seedAdminWithRights(sqlite, "config@eve.app", ["manage_config_maintenance"], "Config"),
    moderator: seedAdminWithRights(sqlite, "mod@eve.app", ["moderate_feedback"], "Moderator"),
    broadcaster: seedAdminWithRights(sqlite, "bcast@eve.app", ["send_broadcasts"], "Broadcaster"),
  };

  const activeUserRef = { current: roles.owner };
  const app = buildApp(d1, activeUserRef);

  const checkRole = async (roleKey, method, path, body, expectedAllowed) => {
    activeUserRef.current = roles[roleKey];
    const res = await app.request(`http://localhost${path}`, {
      method,
      headers: body ? { "Content-Type": "application/json" } : undefined,
      body: body ? JSON.stringify(body) : undefined,
    });
    if (expectedAllowed) {
      assert.notEqual(res.status, 403, `Expected ${roleKey} to be ALLOWED on ${method} ${path}, got 403`);
      assert.notEqual(res.status, 401, `Expected ${roleKey} to be ALLOWED on ${method} ${path}, got 401`);
    } else {
      assert.equal(res.status, 403, `Expected ${roleKey} to be DENIED (403) on ${method} ${path}, got ${res.status}`);
    }
  };

  // 1. POST /api/admin/ai-health -> manage_config_maintenance | view_analytics_logs | manage_questions
  for (const r of ["owner", "config", "analytics", "questions"]) {
    await checkRole(r, "POST", "/api/admin/ai-health", { provider: "invalid_test" }, true); // reaches 400 validation
  }
  for (const r of ["exams", "syllabus", "genTests", "premium", "moderator", "broadcaster"]) {
    await checkRole(r, "POST", "/api/admin/ai-health", { provider: "invalid_test" }, false);
  }

  // 2. GET /api/admin/exams/:id/topics -> manage_exams | manage_syllabus | manage_generated_tests | manage_questions
  for (const r of ["owner", "exams", "syllabus", "genTests", "questions"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/topics", null, true);
  }
  for (const r of ["analytics", "premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/topics", null, false);
  }

  // 3. POST /api/admin/exams/:id/syllabus/ingest -> manage_exams | manage_syllabus
  for (const r of ["owner", "exams", "syllabus"]) {
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/syllabus/ingest", {}, true);
  }
  for (const r of ["analytics", "genTests", "questions", "premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/syllabus/ingest", {}, false);
  }

  // 4. GET /api/admin/exams/:id/health -> manage_exams | manage_syllabus | manage_generated_tests | manage_questions | view_analytics_logs
  for (const r of ["owner", "exams", "syllabus", "genTests", "questions", "analytics"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/health", null, true);
  }
  for (const r of ["premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/health", null, false);
  }

  // 5. Freshness endpoints -> manage_exams | manage_questions
  for (const r of ["owner", "exams", "questions"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/freshness", null, true);
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/freshness/scan", {}, true);
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/freshness/resolve", {}, true); // reaches 400 validation
  }
  for (const r of ["syllabus", "genTests", "analytics", "premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "GET", "/api/admin/exams/ex_rbac/freshness", null, false);
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/freshness/scan", {}, false);
    await checkRole(r, "POST", "/api/admin/exams/ex_rbac/freshness/resolve", {}, false);
  }

  // 6. Generation jobs read vs retry -> read: manage_generated_tests | view_analytics_logs | manage_exams; retry: manage_generated_tests ONLY
  for (const r of ["owner", "genTests", "analytics", "exams"]) {
    await checkRole(r, "GET", "/api/admin/system/operations", null, true);
    await checkRole(r, "GET", "/api/generated-tests/failures", null, true);
  }
  for (const r of ["syllabus", "questions", "premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "GET", "/api/admin/system/operations", null, false);
    await checkRole(r, "GET", "/api/generated-tests/failures", null, false);
  }
  for (const r of ["owner", "genTests"]) {
    await checkRole(r, "POST", "/api/admin/system/jobs/nonexistent/retry", {}, true); // reaches 404 job lookup
  }
  for (const r of ["analytics", "exams", "syllabus", "questions", "premium", "config", "moderator", "broadcaster"]) {
    await checkRole(r, "POST", "/api/admin/system/jobs/nonexistent/retry", {}, false);
  }

  // 7. Audit/Config history read -> view_analytics_logs | manage_config_maintenance
  for (const r of ["owner", "analytics", "config"]) {
    await checkRole(r, "GET", "/api/admin/audit-log", null, true);
    await checkRole(r, "GET", "/api/admin/audit-log/types", null, true);
  }
  for (const r of ["exams", "syllabus", "genTests", "questions", "premium", "moderator", "broadcaster"]) {
    await checkRole(r, "GET", "/api/admin/audit-log", null, false);
    await checkRole(r, "GET", "/api/admin/audit-log/types", null, false);
  }

  // 8. Broadcasts (send_broadcasts) vs Quizzes/Polls (moderate_feedback)
  await checkRole("broadcaster", "POST", "/api/broadcasts", { title: "Hi", message: "Msg" }, true);
  await checkRole("moderator", "POST", "/api/broadcasts", { title: "Hi", message: "Msg" }, false);
  await checkRole("moderator", "POST", "/api/polls", { question: "Q?", options: ["A", "B"] }, true);
  await checkRole("broadcaster", "POST", "/api/polls", { question: "Q?", options: ["A", "B"] }, false);
});

test("Telegram Mini App DELETE /audit-log preserves AUDIT_LOG_CLEARED sentinels and concurrent sandbox simulation activates once", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const botToken = "123456:TEST_BOT_TOKEN_SECRET";
  const tgOwnerId = 999888777;
  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef, {
    TELEGRAM_BOT_TOKEN: botToken,
    TELEGRAM_OWNER_ID: String(tgOwnerId),
    PREMIUM_SANDBOX_ENABLED: "true",
  });

  // Sign Telegram WebApp initData
  const authDate = Math.floor(Date.now() / 1000);
  const userJson = JSON.stringify({ id: tgOwnerId, username: "eveowner", first_name: "Eve" });
  const pairs = [
    ["auth_date", String(authDate)],
    ["user", userJson],
  ].sort((a, b) => a[0].localeCompare(b[0]));
  const dataCheckString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");
  const secretKey = crypto.createHmac("sha256", "WebAppData").update(botToken).digest();
  const hash = crypto.createHmac("sha256", secretKey).update(dataCheckString).digest("hex");
  const initData = new URLSearchParams([...pairs, ["hash", hash]]).toString();

  sqlite
    .prepare("INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp) VALUES (?, ?, ?, ?, ?)")
    .run("mini_1", "EXAM_CREATED", "Mini exam", OWNER_EMAIL, Date.now());
  sqlite
    .prepare("INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp) VALUES (?, ?, ?, ?, ?)")
    .run("mini_sent", "AUDIT_LOG_CLEARED", "Keep me", OWNER_EMAIL, Date.now() - 1000);

  const miniDelRes = await app.request("http://localhost/api/telegram/miniapp/audit-log?category=all", {
    method: "DELETE",
    headers: { "X-Telegram-Init-Data": initData },
  });
  assert.equal(miniDelRes.status, 200);
  assert.equal((await miniDelRes.json()).deletedCount, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'AUDIT_LOG_CLEARED'").get().c, 2);

  // Concurrent simulate-sandbox-payment activates entitlement strictly once
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO premium_orders (
         id, user_id, user_email, plan_id, plan_name, amount, currency, duration_days, is_lifetime,
         payment_method, status, created_at, expires_at, paid_at
       ) VALUES ('SANDBOX_CONC_1', ?, ?, 'default', 'Eve Premium', 99, 'INR', 30, 0, 'sandbox', 'CREATED', ?, ?, 0)`
    )
    .run(owner.uid, owner.email, now, now + 600000);

  const fireSandbox = () =>
    app.request("http://localhost/api/premium/orders/SANDBOX_CONC_1/simulate-sandbox-payment", {
      method: "POST",
    });
  const [s1, s2] = await Promise.all([fireSandbox(), fireSandbox()]);
  assert.equal(s1.status, 200);
  assert.equal(s2.status, 200);
  const [sj1, sj2] = await Promise.all([s1.json(), s2.json()]);
  const activated = [sj1, sj2].filter((j) => Boolean(j.data?.entitlement)).length;
  assert.equal(activated, 1);
});

test("System health includes deployment metadata and timeline merges crashes, generation failures, and admin actions", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const owner = seedAdminWithRights(sqlite, OWNER_EMAIL, [], "Owner");
  const syllabusAdmin = seedAdminWithRights(sqlite, "syl@eve.test", ["manage_syllabus"], "Syllabus");
  const activeUserRef = { current: owner };
  const app = buildApp(d1, activeUserRef, {
    CF_VERSION_METADATA: { id: "v-2026-12-14" },
  });

  // Create synthetic d1_migrations table + app_content config override
  sqlite.exec(
    `CREATE TABLE IF NOT EXISTS d1_migrations (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, applied_at TEXT);`
  );
  sqlite.prepare("INSERT INTO d1_migrations (name, applied_at) VALUES (?, ?)").run("0024_sample_first.sql", "2026-12-01");
  sqlite.prepare("INSERT INTO d1_migrations (name, applied_at) VALUES (?, ?)").run("0025_audit_trail.sql", "2026-12-14");
  sqlite
    .prepare("INSERT OR REPLACE INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?)")
    .run(JSON.stringify({ ai_model: "gemini-3.8-flash", ai_thinking_level: "medium" }), Date.now(), OWNER_EMAIL);

  const healthRes = await app.request("http://localhost/api/admin/system/health");
  assert.equal(healthRes.status, 200);
  const healthJson = await healthRes.json();
  assert.equal(healthJson.success, true);
  assert.equal(healthJson.data.backend.status, "verified");
  assert.equal(healthJson.data.deployment, undefined);
  assert.equal(healthJson.deployment.workerVersion, "v-2026-12-14");
  assert.equal(healthJson.deployment.latestMigration, "0025_audit_trail.sql");
  assert.equal(healthJson.deployment.appliedMigrationsCount, 2);
  assert.equal(healthJson.deployment.activeAiModel, "gemini-3.8-flash");
  assert.equal(healthJson.deployment.activeAiThinkingLevel, "medium");
  assert.ok(healthJson.deployment.checkedAt > 0);

  // Also works when d1_migrations is absent
  sqlite.exec("DROP TABLE d1_migrations");
  const noMigHealth = await app.request("http://localhost/api/admin/system/health");
  assert.equal(noMigHealth.status, 200);
  const noMigJson = await noMigHealth.json();
  assert.equal(noMigJson.deployment.latestMigration, null);
  assert.equal(noMigJson.deployment.appliedMigrationsCount, 0);

  // Seed crash, failed generation job, and admin audit action
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO crash_signatures (signature, exception_class, top_frame, sanitized_message, first_seen, last_seen, occurrence_count, status)
       VALUES ('sig-1', 'java.lang.IllegalStateException', 'EveAdminStudentDetailFragment.onError(EveAdminStudentDetailFragment.java:920)', 'Fragment not attached', ?, ?, 3, 'open')`
    )
    .run(now - 5000, now - 2000);
  sqlite
    .prepare(
      `INSERT INTO crash_incidents (id, signature, app_version_name, app_version_code, android_sdk, device_model, sanitized_frames_json, timestamp)
       VALUES ('inc-1', 'sig-1', '13.2.2', 73040, 35, 'Pixel 8', '[]', ?)`
    )
    .run(now - 1000);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, last_generation_error) VALUES ('ex-t1', 'UPSC Prelims', 'UPSC', 120, 100, 'Provider timeout')")
    .run();
  sqlite
    .prepare(
      `INSERT INTO generation_jobs (id, exam_id, exam_name, source, requested_count, status, started_at, completed_at, error_category, retryable)
       VALUES ('job-fail-1', 'ex-t1', 'UPSC Prelims', 'manual', 50, 'failed', ?, ?, 'TIMEOUT', 1)`
    )
    .run(now - 4000, now - 500);
  sqlite
    .prepare("INSERT INTO admin_audit_log (id, action_type, description, admin_email, target_id, timestamp) VALUES ('aud-t1', 'CONFIG_UPDATED', 'Updated AI model', ?, 'app_config', ?)")
    .run(OWNER_EMAIL, now - 100);

  // Permission enforcement: syllabus-only lacks view_analytics_logs -> 403
  activeUserRef.current = syllabusAdmin;
  assert.equal((await app.request("http://localhost/api/admin/system/timeline")).status, 403);

  activeUserRef.current = owner;
  const tlRes = await app.request("http://localhost/api/admin/system/timeline?limit=999&category=all");
  assert.equal(tlRes.status, 200);
  const tlJson = await tlRes.json();
  assert.equal(tlJson.meta.limit, 50);
  assert.equal(tlJson.data.length, 3);
  assert.deepEqual(
    tlJson.data.map((e) => e.category),
    ["admin_action", "generation_failure", "crash"]
  );
  assert.ok(tlJson.data[1].subtitle.includes("TIMEOUT"));

  const crashOnlyRes = await app.request("http://localhost/api/admin/system/timeline?limit=0&category=crash");
  assert.equal(crashOnlyRes.status, 200);
  const crashOnlyJson = await crashOnlyRes.json();
  assert.equal(crashOnlyJson.meta.limit, 25);
  assert.equal(crashOnlyJson.data.length, 1);
  assert.equal(crashOnlyJson.data[0].category, "crash");
});

test("Mini App overview uses effective publish status and manage_syllabus allows topic write routes", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const syllabusAdmin = seedAdminWithRights(sqlite, "syllabus@eve.test", ["manage_syllabus"], "Syllabus");
  const premiumOnly = seedAdminWithRights(sqlite, "prem@eve.test", ["manage_premium"], "Billing");
  const activeUserRef = { current: syllabusAdmin };

  const botToken = "123456:ABC-TEST-BOT-TOKEN";
  const tgOwnerId = 99887766;
  const app = buildApp(d1, activeUserRef, {
    TELEGRAM_BOT_TOKEN: botToken,
    TELEGRAM_OWNER_ID: String(tgOwnerId),
  });

  // Insert live, paused, draft, archived, and inherit exams
  const insertExam = sqlite.prepare(
    "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, publish_mode) VALUES (?, ?, 'SSC', 60, 100, ?)"
  );
  insertExam.run("ex-live", "Live Exam", "live");
  insertExam.run("ex-paused", "Paused Exam", "paused");
  insertExam.run("ex-draft", "Draft Exam", "draft");
  insertExam.run("ex-arch", "Archived Exam", "archived");
  insertExam.run("ex-inh", "Inherit Exam", "inherit");

  const authDate = Math.floor(Date.now() / 1000);
  const userJson = JSON.stringify({ id: tgOwnerId, username: "eveowner", first_name: "Eve" });
  const pairs = [
    ["auth_date", String(authDate)],
    ["user", userJson],
  ].sort((a, b) => a[0].localeCompare(b[0]));
  const dataCheckString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");
  const secretKey = crypto.createHmac("sha256", "WebAppData").update(botToken).digest();
  const hash = crypto.createHmac("sha256", secretKey).update(dataCheckString).digest("hex");
  const initData = new URLSearchParams([...pairs, ["hash", hash]]).toString();

  // Default config defaultPublishMode = 'draft' -> only ex-live counts (not draft/paused/archived/inherit)
  const ov1 = await app.request("http://localhost/api/telegram/miniapp/overview", {
    headers: { "X-Telegram-Init-Data": initData },
  });
  assert.equal(ov1.status, 200);
  const ov1Json = await ov1.json();
  assert.equal(ov1Json.data.kpis.totalExams, 5);
  assert.equal(ov1Json.data.kpis.liveExamsCount, 1);

  // Switch defaultPublishMode = 'live' -> ex-live + ex-inh = 2
  sqlite
    .prepare("INSERT OR REPLACE INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?)")
    .run(JSON.stringify({ default_publish_mode: "live" }), Date.now(), OWNER_EMAIL);
  const ov2 = await app.request("http://localhost/api/telegram/miniapp/overview", {
    headers: { "X-Telegram-Init-Data": initData },
  });
  assert.equal(ov2.status, 200);
  assert.equal((await ov2.json()).data.kpis.liveExamsCount, 2);

  // manage_syllabus can POST, PUT, reorder, and DELETE exam topics; manage_premium gets 403
  activeUserRef.current = premiumOnly;
  const deniedTopicRes = await app.request("http://localhost/api/admin/exams/ex-live/topics", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title: "Polity" }),
  });
  assert.equal(deniedTopicRes.status, 403);

  activeUserRef.current = syllabusAdmin;
  const createTopicRes = await app.request("http://localhost/api/admin/exams/ex-live/topics", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title: "Constitutional Law", unitName: "Unit 1", syllabusWeight: 20 }),
  });
  assert.equal(createTopicRes.status, 201);
  const topicId = (await createTopicRes.json()).data.id;

  const updateTopicRes = await app.request(`http://localhost/api/admin/exams/ex-live/topics/${topicId}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title: "Indian Polity", syllabusWeight: 25 }),
  });
  assert.equal(updateTopicRes.status, 200);

  const reorderRes = await app.request("http://localhost/api/admin/exams/ex-live/topics/reorder", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ orderedIds: [topicId] }),
  });
  assert.equal(reorderRes.status, 200);

  const deleteTopicRes = await app.request(`http://localhost/api/admin/exams/ex-live/topics/${topicId}`, {
    method: "DELETE",
  });
  assert.equal(deleteTopicRes.status, 200);
});

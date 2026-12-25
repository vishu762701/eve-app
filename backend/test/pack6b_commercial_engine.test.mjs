import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { createPremiumRoutes } from "../src/routes/premium.ts";
import { reserveCouponAtomically, releaseCouponReservation } from "../src/services/premiumCoupons.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.app";
const MANAGER_EMAIL = "manager@eve.app";
const PLAY_PACKAGE = "com.eve.app";
const WEBHOOK_SECRET = "pack6b-webhook-secret-must-be-at-least-32-chars-long";

async function hmacSha256Hex(secret, bodyText) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(bodyText));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function buildApp(d1, userRef, deps) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    const u = typeof userRef === "function" ? userRef(c) : userRef;
    if (u) c.set("user", u);
    await next();
  });
  app.route("/api/admin", adminRoutes);
  app.route("/api/premium", createPremiumRoutes(deps));
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/leaderboard", leaderboardRoutes);
  return app;
}

function seedFixtures(sqlite) {
  const now = Date.now();
  sqlite
    .prepare("INSERT OR REPLACE INTO admins (email, created_at, is_owner) VALUES (?, ?, 1)")
    .run(OWNER_EMAIL, now);
  sqlite
    .prepare("INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(OWNER_EMAIL, JSON.stringify(["manage_premium", "manage_exams", "manage_generated_tests"]), "Owner", now);

  sqlite
    .prepare("INSERT OR REPLACE INTO admins (email, created_at, is_owner) VALUES (?, ?, 0)")
    .run(MANAGER_EMAIL, now);
  sqlite
    .prepare("INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(MANAGER_EMAIL, JSON.stringify(["manage_premium"]), "Billing Manager", now);

  const users = [
    ["stu-1", "EV-600001", "stu1@eve.app", "Ravi Kumar", "ravi_raj", "+919876543210", "919876543210", "https://cdn.eve.app/ravi.png"],
    ["stu-2", "EV-600002", "stu2@eve.app", "Priya Verma", "priya_ras", "+919811122233", "919811122233", ""],
    ["stu-3", "EV-600003", "stu3@eve.app", "Karan Singh", "karan_ssc", "+919900011122", "919900011122", ""],
  ];
  for (const [id, eveId, email, name, username, phone, phoneDigits, photo] of users) {
    sqlite
      .prepare(
        `INSERT OR REPLACE INTO users (
           id, eve_id, email, display_name, username, phone, phone_digits, photo_url, created_at, last_active, disabled
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)`
      )
      .run(id, eveId, email, name, username, phone, phoneDigits, photo, now, now);
  }
  sqlite
    .prepare("INSERT OR REPLACE INTO leaderboard_public_ids (user_id, public_id, created_at) VALUES (?, ?, ?)")
    .run("stu-1", "pub_ravi_6b", now);

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit,
         enable_full_tests, enable_topic_tests, enable_pyq_tests, enable_leaderboard, cutoffs_json, cutoff_mode
       ) VALUES (?, ?, 30, 'RAS', 1, 'live', 'free', 0, 1, 1, 1, 1, ?, 'manual')`
    )
    .run("exam_ras", "RPSC RAS", JSON.stringify({ general: 75, obc: 70 }));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit,
         enable_full_tests, enable_topic_tests, enable_pyq_tests, enable_leaderboard
       ) VALUES (?, ?, 30, 'RAS', 1, 'live', 'premium', 0, 1, 1, 1, 1)`
    )
    .run("exam_ras_paid", "RAS Mains Paid");

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit,
         enable_full_tests, enable_topic_tests, enable_pyq_tests, enable_leaderboard
       ) VALUES (?, ?, 30, 'RAS', 1, 'live', 'first_n_free', 1, 1, 1, 1, 1)`
    )
    .run("exam_first1", "First 1 Free Exam");

  const makeQ = (id, text) =>
    JSON.stringify([
      {
        id,
        questionText: text,
        optionA: "Jaipur",
        optionB: "Jodhpur",
        optionC: "Udaipur",
        optionD: "Kota",
        correctAnswer: "A",
        explanation: "Jaipur is the capital of Rajasthan.",
        explanationHi: "जयपुर राजस्थान की राजधानी है।",
        topic: "Geography",
      },
    ]);

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'RPSC RAS', '1', 'RAS Full Mock 1', ?, 'live', 1, ?, 'full')`
    )
    .run("gt_full_1", "exam_ras", now, makeQ("q_f1", "Capital of Rajasthan?"));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'RPSC RAS', '2', 'RAS Topic Test 1', ?, 'live', 1, ?, 'topic')`
    )
    .run("gt_topic_1", "exam_ras", now + 1, makeQ("q_t1", "Pink City?"));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'RPSC RAS', '3', 'RAS PYQ 2024', ?, 'live', 1, ?, 'pyq')`
    )
    .run("gt_pyq_1", "exam_ras", now + 2, makeQ("q_p1", "PYQ Capital?"));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'RAS Mains Paid', '1', 'Paid Mock 1', ?, 'live', 1, ?, 'full')`
    )
    .run("gt_paid_1", "exam_ras_paid", now + 3, makeQ("q_paid", "Paid Q?"));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'First 1 Free Exam', '1', 'Free Mock 1', ?, 'live', 1, ?, 'full')`
    )
    .run("gt_fnf_1", "exam_first1", now + 4, makeQ("q_fnf1", "FNF 1?"));

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO generated_tests (
         id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind
       ) VALUES (?, ?, 'First 1 Free Exam', '2', 'Free Mock 2', ?, 'live', 1, ?, 'full')`
    )
    .run("gt_fnf_2", "exam_first1", now + 5, makeQ("q_fnf2", "FNF 2?"));
}

function makeFakePlayProvider(overrides = {}) {
  return {
    isConfigured: () => true,
    verifyPurchase: async () => ({
      valid: true,
      purchaseState: "PURCHASED",
      acknowledgementState: "ACKNOWLEDGED",
      orderId: "GPA.6B-TEST-1",
      obfuscatedExternalAccountId: "stu-1",
      isTestPurchase: false,
      ...overrides,
    }),
    acknowledgePurchase: async () => ({ acknowledged: true }),
  };
}

test("Pack 6B (a): Multi-tier plans CRUD, reorder, archive, Play SKU mapping & PLAN_INACTIVE rejection", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedFixtures(sqlite);

  let currentUser = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    PREMIUM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    PREMIUM_CHECKOUT_MODE: "legacy_upi",
    GOOGLE_PLAY_PACKAGE_NAME: PLAY_PACKAGE,
  };
  const app = buildApp(d1, () => currentUser, { playProvider: makeFakePlayProvider() });

  // Validation: compareAtPricePaise <= pricePaise rejected
  const badRes = await app.request(
    "/api/admin/premium/plans",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        slug: "bad-plan",
        name: "Bad Plan",
        pricePaise: 29900,
        compareAtPricePaise: 19900,
        durationDays: 30,
      }),
    },
    env
  );
  assert.equal(badRes.status, 400);

  // Create EXAM plan with Play SKU
  const createExamPlan = await app.request(
    "/api/admin/premium/plans",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        id: "plan_ras_pass",
        slug: "ras-pass",
        name: "RAS Exam Pass",
        pricePaise: 19900,
        compareAtPricePaise: 39900,
        durationDays: 90,
        scopeType: "EXAM",
        scopeExamId: "exam_ras",
        googlePlayProductId: "eve_ras_90d",
        googlePlayBasePlanId: "base-90d",
        badgeText: "Best Value",
        benefits: ["All RAS tests", "Detailed explanations"],
        sortOrder: 1,
      }),
    },
    env
  );
  assert.equal(createExamPlan.status, 201);
  const examPlanJson = await createExamPlan.json();
  assert.equal(examPlanJson.data.priceInr, 199);
  assert.equal(examPlanJson.data.discountPct, 50);
  assert.equal(examPlanJson.data.googlePlayProductId, "eve_ras_90d");

  // Duplicate slug rejected
  const dupRes = await app.request(
    "/api/admin/premium/plans",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ slug: "ras-pass", name: "Dup", pricePaise: 9900, durationDays: 30 }),
    },
    env
  );
  assert.equal(dupRes.status, 409);

  // Reorder plans
  const reorderRes = await app.request(
    "/api/admin/premium/plans/reorder",
    {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ planIds: ["plan_ras_pass", "default"] }),
    },
    env
  );
  assert.equal(reorderRes.status, 200);

  // Public GET /api/premium/plan returns legacy fields + active plans[] + gates
  const pubPlan = await (await app.request("/api/premium/plan", {}, env)).json();
  assert.equal(pubPlan.success, true);
  assert.equal(pubPlan.data.plans[0].id, "plan_ras_pass");
  assert.equal(pubPlan.data.plans[0].discountPct, 50);
  assert.equal(pubPlan.data.gates.freeAttemptsPerTest, 3);
  assert.equal(typeof pubPlan.data.planName, "string");

  // Archive plan -> hidden from public catalog & active admin list, visible with includeArchived=1
  const archRes = await app.request("/api/admin/premium/plans/plan_ras_pass/archive", { method: "POST" }, env);
  assert.equal(archRes.status, 200);
  assert.equal((await archRes.json()).data.isArchived, true);

  const pubAfter = await (await app.request("/api/premium/plan", {}, env)).json();
  assert.ok(!pubAfter.data.plans.some((p) => p.id === "plan_ras_pass"));

  const adminWithArchived = await (
    await app.request("/api/admin/premium/plans?includeArchived=1", {}, env)
  ).json();
  assert.ok(adminWithArchived.data.some((p) => p.id === "plan_ras_pass" && p.isArchived === true));

  // Checkout, coupon validate, and Play verify reject archived/inactive plan with 400 PLAN_INACTIVE
  currentUser = { uid: "stu-1", email: "stu1@eve.app", isAdmin: false };
  const orderRes = await app.request(
    "/api/premium/orders/create",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ planId: "plan_ras_pass", paymentMethod: "upi" }),
    },
    env
  );
  assert.equal(orderRes.status, 400);
  assert.equal((await orderRes.json()).code, "PLAN_INACTIVE");

  const playRes = await app.request(
    "/api/premium/play/verify",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        productId: "eve_ras_90d",
        purchaseToken: "tok_inactive_1",
        planId: "plan_ras_pass",
      }),
    },
    env
  );
  assert.equal(playRes.status, 400);
  assert.equal((await playRes.json()).code, "PLAN_INACTIVE");
});

test("Pack 6B (b): Coupon validation, rate limit (15/10m), atomic concurrency cap & batch settlement", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedFixtures(sqlite);

  let currentUser = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    PREMIUM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    PREMIUM_CHECKOUT_MODE: "legacy_upi",
  };
  const app = buildApp(d1, () => currentUser);

  // Create active plan ₹500
  await app.request(
    "/api/admin/premium/plans",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        id: "plan_pro_500",
        slug: "pro-500",
        name: "Pro 500",
        pricePaise: 50000,
        durationDays: 30,
        scopeType: "GLOBAL",
      }),
    },
    env
  );

  // Create coupon: 20% off, cap ₹80 (8000 paise), maxUses=2, perUserLimit=1
  const cpnRes = await app.request(
    "/api/admin/premium/coupons",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        code: "save20",
        description: "Launch 20% discount",
        discountType: "PERCENT",
        discountValue: 20,
        maxDiscountPaise: 8000,
        minOrderPaise: 10000,
        planIds: ["plan_pro_500"],
        maxUses: 2,
        perUserLimit: 1,
      }),
    },
    env
  );
  assert.equal(cpnRes.status, 201);
  assert.equal((await cpnRes.json()).data.code, "SAVE20");

  // Student 1 validates coupon -> capped at 8000 paise (final 42000)
  currentUser = { uid: "stu-1", email: "stu1@eve.app", isAdmin: false };
  const valRes = await app.request(
    "/api/premium/coupons/validate",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ couponCode: "save20", planId: "plan_pro_500" }),
    },
    env
  );
  assert.equal(valRes.status, 200);
  const valJson = await valRes.json();
  assert.equal(valJson.data.valid, true);
  assert.equal(valJson.data.discountPaise, 8000);
  assert.equal(valJson.data.finalAmountPaise, 42000);
  assert.equal(valJson.data.originalAmountPaise, 50000);

  // Atomic cap enforcement: 3 users race for maxUses=2 -> strictly 2 reserve!
  const now = Date.now();
  const [r1, r2, r3] = await Promise.all([
    reserveCouponAtomically(d1, { couponCode: "SAVE20", userId: "stu-1", orderId: "ORD_C1", planId: "plan_pro_500", originalAmountPaise: 50000, expiresAt: now + 600_000, now }),
    reserveCouponAtomically(d1, { couponCode: "SAVE20", userId: "stu-2", orderId: "ORD_C2", planId: "plan_pro_500", originalAmountPaise: 50000, expiresAt: now + 600_000, now }),
    reserveCouponAtomically(d1, { couponCode: "SAVE20", userId: "stu-3", orderId: "ORD_C3", planId: "plan_pro_500", originalAmountPaise: 50000, expiresAt: now + 600_000, now }),
  ]);
  assert.equal([r1, r2, r3].filter((r) => r.reserved).length, 2);

  // Release stu-2 reservation -> slot frees up for stu-3!
  const relOk = await releaseCouponReservation(d1, "ORD_C2", "RELEASED", now);
  assert.equal(relOk, true);

  // Per-user limit still blocks stu-1 from taking a second slot
  const stu1Again = await reserveCouponAtomically(d1, {
    couponCode: "SAVE20",
    userId: "stu-1",
    orderId: "ORD_C1_DUP",
    planId: "plan_pro_500",
    originalAmountPaise: 50000,
    expiresAt: now + 600_000,
    now,
  });
  assert.equal(stu1Again.reserved, false);
  assert.equal(stu1Again.code, "COUPON_USER_LIMIT_REACHED");

  // stu-3 creates order with SAVE20 and settles via legacy webhook -> RESERVED -> REDEEMED & used_count = 1
  currentUser = { uid: "stu-3", email: "stu3@eve.app", isAdmin: false };
  const createOrd = await app.request(
    "/api/premium/orders/create",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ planId: "plan_pro_500", paymentMethod: "upi", couponCode: "SAVE20" }),
    },
    env
  );
  assert.equal(createOrd.status, 200);
  const ordData = (await createOrd.json()).data;
  assert.equal(ordData.discountPaise, 8000);
  assert.equal(ordData.amountPaise, 42000);

  const whPayload = JSON.stringify({
    orderId: ordData.orderId,
    providerPaymentId: "PAY_COUPON_1",
    status: "SUCCESS",
    amount: ordData.amount,
    currency: "INR",
  });
  const sig = await hmacSha256Hex(WEBHOOK_SECRET, whPayload);
  const whRes = await app.request(
    "/api/premium/webhook",
    {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Eve-Signature": sig },
      body: whPayload,
    },
    env
  );
  assert.equal(whRes.status, 200);

  const redRow = sqlite.prepare("SELECT status FROM premium_coupon_redemptions WHERE order_id = ?").get(ordData.orderId);
  assert.equal(redRow.status, "REDEEMED");
  const cpnAfter = sqlite.prepare("SELECT used_count FROM premium_coupons WHERE code = 'SAVE20'").get();
  assert.equal(cpnAfter.used_count, 1);

  // Rate limiting on /coupons/validate: stu-2 gets 429 on 16th check in 10 minutes
  currentUser = { uid: "stu-2", email: "stu2@eve.app", isAdmin: false };
  let lastStatus = 200;
  for (let i = 0; i < 16; i++) {
    const r = await app.request(
      "/api/premium/coupons/validate",
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ couponCode: "NOPE123", planId: "plan_pro_500" }),
      },
      env
    );
    lastStatus = r.status;
  }
  assert.equal(lastStatus, 429);
});

test("Pack 6B (c): Gate precedence, mid-attempt non-interruption, paywall suggestedPlanIds & cache isolation", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedFixtures(sqlite);

  let currentUser = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };
  const app = buildApp(d1, () => currentUser);

  // Create EXAM plan for exam_ras and GLOBAL plan (order should list exam_ras plan FIRST in suggestedPlanIds!)
  await app.request(
    "/api/admin/premium/plans",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        id: "plan_exam_ras",
        slug: "exam-ras-pass",
        name: "RAS Special",
        pricePaise: 14900,
        durationDays: 60,
        scopeType: "EXAM",
        scopeExamId: "exam_ras",
        sortOrder: 5,
      }),
    },
    env
  );

  // Enable topic, pyq, explanations, rank, and cutoff gates, freeAttemptsPerTest=2
  const gatesRes = await app.request(
    "/api/admin/premium/gates",
    {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        freeAttemptsPerTest: 2,
        lockTopicTests: true,
        lockPyqTests: true,
        lockExplanations: true,
        lockRankAnalytics: true,
        lockCutoffAnalytics: true,
      }),
    },
    env
  );
  assert.equal(gatesRes.status, 200);
  assert.equal((await gatesRes.json()).data.lockTopicTests, true);

  // Grant stu-1 an EXAM grant for exam_ras only
  await app.request(
    "/api/admin/premium/users/grant",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        phone: "9876543210",
        planId: "plan_exam_ras",
        reason: "RAS Scholarship",
      }),
    },
    env
  );

  // Edge cache isolation on GET /api/generated-tests:
  // First stu-1 (has exam_ras grant) -> gt_topic_1 unlocked, gt_paid_1 locked
  currentUser = { uid: "stu-1", email: "stu1@eve.app", isAdmin: false };
  const list1 = await (await app.request("/api/generated-tests", {}, env)).json();
  const byId1 = Object.fromEntries(list1.data.map((x) => [x.id, x]));
  assert.equal(byId1.gt_topic_1.isLockedByPremium, false);
  assert.equal(byId1.gt_paid_1.isLockedByPremium, true);

  // Next stu-2 (no grant) hitting warm public JSON cache -> gt_topic_1 MUST be locked!
  currentUser = { uid: "stu-2", email: "stu2@eve.app", isAdmin: false };
  const list2 = await (await app.request("/api/generated-tests", {}, env)).json();
  const byId2 = Object.fromEntries(list2.data.map((x) => [x.id, x]));
  assert.equal(byId2.gt_full_1.isLockedByPremium, false);
  assert.equal(byId2.gt_topic_1.isLockedByPremium, true);
  assert.equal(byId2.gt_pyq_1.isLockedByPremium, true);
  assert.equal(byId2.gt_paid_1.isLockedByPremium, true);

  // Starting topic test as stu-2 returns 403 PREMIUM_REQUIRED with suggestedPlanIds [EXAM first, GLOBAL next]
  const topicStart = await app.request(
    "/api/attempts/start",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: "exam_ras__gt_topic_1" }),
    },
    env
  );
  assert.equal(topicStart.status, 403);
  const topicJson = await topicStart.json();
  assert.equal(topicJson.code, "PREMIUM_REQUIRED");
  assert.equal(topicJson.feature, "topic_tests");
  assert.equal(topicJson.examId, "exam_ras");
  assert.deepEqual(topicJson.suggestedPlanIds.slice(0, 2), ["plan_exam_ras", "default"]);

  // Active session non-interruption: seed an in-progress attempt_session for stu-2 on gt_topic_1 -> allowed to resume AND submit!
  sqlite
    .prepare(
      `INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, status, last_resumed_at, session_instance_id)
       VALUES (?, 'stu-2', 'exam_ras__gt_topic_1', ?, 1800, 'RUNNING', ?, 'sess_mid_attempt')`
    )
    .run("stu-2_exam_ras__gt_topic_1", Date.now() - 10_000, Date.now());

  const submitMid = await app.request(
    "/api/attempts/submit",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId: "exam_ras__gt_topic_1",
        examName: "RPSC RAS",
        clientAttemptId: "client_mid_1",
        sessionInstanceId: "sess_mid_attempt",
        answers: [{ questionId: "gt_topic_1_0", selected: "A", timeTakenSeconds: 5 }],
      }),
    },
    env
  );
  assert.equal(submitMid.status, 200);
  const midData = (await submitMid.json()).data;
  // Explanations locked in outbound response for non-entitled stu-2
  assert.equal(midData.explanationsLocked, true);
  assert.equal(midData.answers[0].explanation, "");
  assert.equal(midData.paywall.code, "PREMIUM_REQUIRED");
  // Underlying DB row STILL preserves explanation for future unlock
  const dbExp = sqlite.prepare("SELECT explanation FROM attempt_answers LIMIT 1").get();
  assert.equal(dbExp.explanation, "Jaipur is the capital of Rajasthan.");

  // Leaderboard rank hard gate returns 403 PREMIUM_REQUIRED for stu-2, succeeds for stu-1 (exam_ras grant)
  const rankStu2 = await app.request("/api/leaderboard/rank?examId=exam_ras__gt_topic_1", {}, env);
  assert.equal(rankStu2.status, 403);
  assert.equal((await rankStu2.json()).feature, "rank_analytics");

  const statsStu2 = await (await app.request("/api/leaderboard/stats?examId=exam_ras__gt_topic_1", {}, env)).json();
  assert.equal(statsStu2.data.rankAnalyticsLocked, true);
  assert.equal(statsStu2.data.cutoffAnalyticsLocked, true);
  assert.equal(statsStu2.data.myRank, null);
  assert.deepEqual(statsStu2.data.cutoffs, {});

  currentUser = { uid: "stu-1", email: "stu1@eve.app", isAdmin: false };
  const statsStu1 = await (await app.request("/api/leaderboard/stats?examId=exam_ras__gt_topic_1", {}, env)).json();
  assert.equal(statsStu1.data.rankAnalyticsLocked, false);
  assert.equal(statsStu1.data.cutoffAnalyticsLocked, false);
});

test("Pack 6B (d) & (e): IST 14-day summary, phone/EV-ID/username grant, pagination, refund & Owner-only VPA", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedFixtures(sqlite);

  let currentUser = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };
  const app = buildApp(d1, () => currentUser);

  // Seed paid orders strictly around IST midnight boundary (UTC 19:00 = IST next day 00:30!)
  const now = Date.now();
  const istOffsetMs = 19_800_000;
  const todayIstStartUtc = Math.floor((now + istOffsetMs) / 86_400_000) * 86_400_000 - istOffsetMs;
  const justAfterIstMidnight = todayIstStartUtc + 30 * 60_000; // 00:30 IST today (19:00 UTC yesterday!)
  const justBeforeIstMidnight = todayIstStartUtc - 30 * 60_000; // 23:30 IST yesterday
  const todayKey = new Date(justAfterIstMidnight + istOffsetMs).toISOString().slice(0, 10);
  const yesterdayKey = new Date(justBeforeIstMidnight + istOffsetMs).toISOString().slice(0, 10);

  const insertOrd = sqlite.prepare(
    `INSERT INTO premium_orders (
       id, user_id, user_email, plan_id, plan_name, amount, currency,
       duration_days, is_lifetime, payment_method, provider_order_id, provider_payment_id,
       status, created_at, expires_at, paid_at, amount_paise, original_amount_paise, discount_paise, coupon_code, is_test
     ) VALUES (?, ?, ?, 'default', 'Premium Pro', ?, 'INR', 30, 0, 'play_billing', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
  );
  insertOrd.run("ORD_TODAY_IST", "stu-1", "stu1@eve.app", 199, "ORD_TODAY_IST", "PAY_1", "SUCCESS", justAfterIstMidnight, justAfterIstMidnight + 60000, justAfterIstMidnight, 19900, 24900, 5000, "FEST50", 0);
  insertOrd.run("ORD_YEST_IST", "stu-2", "stu2@eve.app", 99, "ORD_YEST_IST", "PAY_2", "SUCCESS", justBeforeIstMidnight, justBeforeIstMidnight + 60000, justBeforeIstMidnight, 9900, 9900, 0, "", 0);
  insertOrd.run("ORD_TEST_EXCL", "stu-3", "stu3@eve.app", 999, "ORD_TEST_EXCL", "PAY_T", "SUCCESS", justAfterIstMidnight, justAfterIstMidnight + 60000, justAfterIstMidnight, 99900, 99900, 0, "", 1);
  insertOrd.run("ORD_REFUNDED", "stu-3", "stu3@eve.app", 149, "ORD_REFUNDED", "PAY_R", "REFUNDED", justAfterIstMidnight, justAfterIstMidnight + 60000, justAfterIstMidnight, 14900, 14900, 0, "", 0);

  // Grant via EV-ID, phone, and @username
  const g1 = await app.request(
    "/api/admin/premium/users/grant",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ identifier: "EV-600001", durationDays: 30, reason: "EV grant" }) },
    env
  );
  assert.equal(g1.status, 200);
  const g2 = await app.request(
    "/api/admin/premium/users/grant",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ identifier: "@priya_ras", durationDays: 5, reason: "Username grant" }) },
    env
  );
  assert.equal(g2.status, 200);
  const g3 = await app.request(
    "/api/admin/premium/users/grant",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ identifier: "pub_ravi_6b", durationDays: 10, reason: "Public ID grant" }) },
    env
  );
  assert.equal(g3.status, 200);

  // Summary verifies IST day bucketing & test-order exclusion
  const sumRes = await (await app.request("/api/admin/premium/summary", {}, env)).json();
  assert.equal(sumRes.success, true);
  assert.equal(sumRes.data.timezone, "Asia/Kolkata");
  assert.equal(sumRes.data.paidOrders, 2);
  assert.equal(sumRes.data.refundedOrders, 1);
  assert.equal(sumRes.data.grossCollectionsPaise, 19900 + 9900 + 14900);
  assert.equal(sumRes.data.discountTotalPaise, 5000);
  assert.equal(sumRes.data.refundTotalPaise, 14900);
  assert.equal(sumRes.data.netCollectionsPaise, 19900 + 9900);
  assert.equal(sumRes.data.daily14dBreakdown.length, 14);
  const todayBucket = sumRes.data.daily14dBreakdown.find((d) => d.date === todayKey);
  const yestBucket = sumRes.data.daily14dBreakdown.find((d) => d.date === yesterdayKey);
  assert.equal(todayBucket.revenuePaise, 19900);
  assert.equal(yestBucket.revenuePaise, 9900);

  // Cursor-paginated subscribers with maskedPhone & search
  const page1 = await (await app.request("/api/admin/premium/users?limit=1&sort=NAME", {}, env)).json();
  assert.equal(page1.data.length, 1);
  assert.equal(page1.hasMore, true);
  assert.ok(page1.nextCursor);
  assert.ok(page1.data[0].maskedPhone.includes("•"));

  const page2 = await (
    await app.request(`/api/admin/premium/users?limit=1&sort=NAME&cursor=${encodeURIComponent(page1.nextCursor)}`, {}, env)
  ).json();
  assert.equal(page2.data.length, 1);
  assert.notEqual(page2.data[0].userId, page1.data[0].userId);

  // Transactions filter by couponCode + pagination
  const txRes = await (await app.request("/api/admin/premium/transactions?couponCode=FEST50", {}, env)).json();
  assert.equal(txRes.data.length, 1);
  assert.equal(txRes.data[0].orderId, "ORD_TODAY_IST");
  assert.equal(txRes.data[0].discountPaise, 5000);
  assert.ok(txRes.data[0].maskedPhone.includes("•"));

  // Order events timeline & admin refund (requires non-empty reason)
  const g1OrderId = (await g1.json()).data.orderId;
  const evRes = await (await app.request(`/api/admin/premium/orders/${g1OrderId}/events`, {}, env)).json();
  assert.equal(evRes.success, true);
  assert.ok(evRes.data.events.length >= 1);
  assert.ok(evRes.data.grant);

  const badRefund = await app.request(
    `/api/admin/premium/orders/${g1OrderId}/refund`,
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ reason: "  " }) },
    env
  );
  assert.equal(badRefund.status, 400);

  const okRefund = await app.request(
    `/api/admin/premium/orders/${g1OrderId}/refund`,
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ reason: "Customer requested" }) },
    env
  );
  assert.equal(okRefund.status, 200);
  assert.equal((await okRefund.json()).data.status, "REFUNDED");

  // Owner-only merchantVpa guard in PUT /api/admin/premium/config
  const cfgPayload = {
    isEnabled: true,
    planName: "Eve Premium",
    priceInr: 199,
    currency: "INR",
    durationDays: 30,
    isLifetime: false,
    description: "Unlimited mock tests",
    benefits: ["All tests"],
    qrEnabled: true,
    upiEnabled: true,
    sessionExpiryMinutes: 10,
    merchantVpa: "newowner@ybl",
    merchantName: "Eve Mock Test",
  };

  currentUser = { uid: "mgr-uid", email: MANAGER_EMAIL, isAdmin: true };
  const mgrChange = await app.request(
    "/api/admin/premium/config",
    { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(cfgPayload) },
    env
  );
  assert.equal(mgrChange.status, 403);
  assert.equal((await mgrChange.json()).code, "OWNER_REQUIRED");

  currentUser = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const ownerChange = await app.request(
    "/api/admin/premium/config",
    { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(cfgPayload) },
    env
  );
  assert.equal(ownerChange.status, 200);
  const vpaAudit = sqlite
    .prepare("SELECT metadata FROM admin_audit_log WHERE action_type = 'PREMIUM_CONFIG_UPDATED' ORDER BY timestamp DESC LIMIT 1")
    .get();
  const auditMeta = JSON.parse(vpaAudit.metadata);
  assert.equal(auditMeta.previousVpa, "evemocktest@upi");
  assert.equal(auditMeta.newVpa, "newowner@ybl");
});

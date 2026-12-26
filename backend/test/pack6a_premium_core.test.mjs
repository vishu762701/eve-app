import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { createPremiumRoutes } from "../src/routes/premium.ts";
import { getStudentMaintenanceRoutePolicy } from "../src/middleware/authMiddleware.ts";
import { getPremiumAccess, isUserPremium } from "../src/services/premiumAccess.ts";
import { settlePremiumOrder, revokeOrderGrant } from "../src/services/premiumSettlement.ts";
import {
  GooglePlayBillingProvider,
  resetPlayBillingTokenCacheForTests,
  sha256Hex,
} from "../src/services/playBillingProvider.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.app";
const PLAY_PACKAGE = "com.eve.app";
const RTDN_TOKEN = "rtdn-shared-secret-token-pack6a-12345";

async function generateTestServiceAccountJson() {
  const keyPair = await crypto.subtle.generateKey(
    {
      name: "RSASSA-PKCS1-v1_5",
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: "SHA-256",
    },
    true,
    ["sign", "verify"]
  );
  const pkcs8 = await crypto.subtle.exportKey("pkcs8", keyPair.privateKey);
  const b64 = Buffer.from(pkcs8).toString("base64");
  const lines = b64.match(/.{1,64}/g)?.join("\n") || b64;
  const pem = `-----BEGIN PRIVATE KEY-----\n${lines}\n-----END PRIVATE KEY-----`;
  return JSON.stringify({
    client_email: "eve-play@eve-mock-test.iam.gserviceaccount.com",
    private_key: pem,
  });
}

function seedCoreFixtures(sqlite) {
  const now = Date.now();
  sqlite
    .prepare("INSERT OR REPLACE INTO admins (email, created_at, is_owner) VALUES (?, ?, 1)")
    .run(OWNER_EMAIL, now);
  sqlite
    .prepare("INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(OWNER_EMAIL, JSON.stringify(["manage_premium", "manage_exams"]), "Owner", now);

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO users (
         id, eve_id, email, display_name, username, phone, phone_digits, photo_url, created_at, last_active, disabled
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)`
    )
    .run(
      "stu-1",
      "EV-100001",
      "stu1@eve.app",
      "Aarav Sharma",
      "aarav_upsc",
      "+919876543210",
      "919876543210",
      "https://cdn.eve.app/aarav.png",
      now,
      now
    );

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO users (
         id, eve_id, email, display_name, username, phone, phone_digits, photo_url, created_at, last_active, disabled
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)`
    )
    .run(
      "stu-2",
      "EV-100002",
      "stu2@eve.app",
      "Meera Nair",
      "meera_ssc",
      "",
      "",
      "",
      now,
      now
    );

  sqlite
    .prepare("INSERT OR REPLACE INTO leaderboard_public_ids (user_id, public_id, created_at) VALUES (?, ?, ?)")
    .run("stu-1", "pub_aarav_1", now);

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit
       ) VALUES (?, ?, 30, 'UPSC', 1, 'live', 'premium', 0)`
    )
    .run("exam_upsc", "UPSC CSE");

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit, parent_exam_id
       ) VALUES (?, ?, 30, 'UPSC', 1, 'live', 'premium', 0, ?)`
    )
    .run("exam_upsc_prelims", "UPSC Prelims", "exam_upsc");

  sqlite
    .prepare(
      `INSERT OR REPLACE INTO exams (
         id, exam_name, time_limit_minutes, category, question_count, publish_mode, access_rule, free_mock_limit
       ) VALUES (?, ?, 30, 'SSC', 1, 'live', 'premium', 0)`
    )
    .run("exam_ssc", "SSC CGL");

  const qJson = JSON.stringify([
    {
      id: "q1",
      questionText: "Capital of Rajasthan?",
      optionA: "Jodhpur",
      optionB: "Jaipur",
      optionC: "Udaipur",
      optionD: "Kota",
      correctAnswer: "B",
      explanation: "Jaipur",
      topic: "Geography",
    },
  ]);

  for (const [tid, eid, ename] of [
    ["gt_upsc", "exam_upsc", "UPSC CSE"],
    ["gt_upsc_sub", "exam_upsc_prelims", "UPSC Prelims"],
    ["gt_ssc", "exam_ssc", "SSC CGL"],
  ]) {
    sqlite
      .prepare(
        `INSERT OR REPLACE INTO generated_tests (
           id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json
         ) VALUES (?, ?, ?, 'Test 1', 'Mock 1', ?, 'live', 1, ?)`
      )
      .run(tid, eid, ename, now, qJson);
  }

  // Seed multi-plan catalog for Play Billing tests
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO premium_plans (
         id, slug, name, description, price_paise, price_inr, currency, duration_days, is_lifetime,
         scope_type, scope_exam_id, google_play_product_id, google_play_base_plan_id,
         benefits_json, sort_order, is_active, is_archived, created_at, updated_at
       ) VALUES
       ('plan_global_30', 'global-30d', 'Global Monthly', 'All exams', 9900, 99, 'INR', 30, 0, 'GLOBAL', '', 'eve_global_monthly', 'monthly-base', '["All exams"]', 1, 1, 0, ?, ?),
       ('plan_upsc_30', 'upsc-30d', 'UPSC Pass', 'UPSC access', 4900, 49, 'INR', 30, 0, 'EXAM', 'exam_upsc', 'eve_exam_upsc_30d', '', '["UPSC tests"]', 2, 1, 0, ?, ?),
       ('plan_ssc_30', 'ssc-30d', 'SSC Pass', 'SSC access', 4900, 49, 'INR', 30, 0, 'EXAM', 'exam_ssc', 'eve_exam_ssc_30d', '', '["SSC tests"]', 3, 1, 0, ?, ?)`
    )
    .run(now, now, now, now, now, now);
}

function makeApp(d1, userRef, envOverrides = {}, premiumDeps = undefined) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (userRef.current) {
      c.set("user", { ...userRef.current });
    }
    await next();
  });
  app.route("/api/premium", createPremiumRoutes(premiumDeps));
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/admin", adminRoutes);
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    GOOGLE_PLAY_PACKAGE_NAME: PLAY_PACKAGE,
    GOOGLE_PLAY_RTDN_TOKEN: RTDN_TOKEN,
    ...envOverrides,
  };
  return (path, init = {}) => app.request(`https://example.test${path}`, init, env);
}

test("Pack 6A migrations 0060/0061 backfill default plan and legacy entitlements idempotently", (t) => {
  const { sqlite } = isolatedD1();
  t.after(() => sqlite.close());

  const defaultPlan = sqlite.prepare("SELECT * FROM premium_plans WHERE id = 'default'").get();
  assert.ok(defaultPlan);
  assert.equal(defaultPlan.slug, "default");
  assert.equal(defaultPlan.scope_type, "GLOBAL");
  assert.equal(defaultPlan.price_paise, 9900);

  const tables = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type = 'table'")
    .all()
    .map((r) => r.name);
  for (const name of [
    "premium_plans",
    "premium_entitlement_grants",
    "premium_settlements",
    "premium_payment_events",
    "premium_config",
    "premium_entitlements",
  ]) {
    assert.ok(tables.includes(name), `Expected table ${name}`);
  }
});

test("Multi-grant coexistence (GLOBAL + multiple EXAM) and scope-aware queuing", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  const s1 = await settlePremiumOrder(d1, {
    orderId: "ORD_G1",
    userId: "stu-1",
    planId: "plan_global_30",
    planName: "Global Monthly",
    scopeType: "GLOBAL",
    durationDays: 30,
    isLifetime: false,
    amount: 99,
    amountPaise: 9900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.G1",
    purchaseTokenHash: await sha256Hex("tok-g1"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  assert.equal(s1.settled, true);

  // Second GLOBAL grant queues cleanly after first GLOBAL expiry
  const s2 = await settlePremiumOrder(d1, {
    orderId: "ORD_G2",
    userId: "stu-1",
    planId: "plan_global_30",
    planName: "Global Monthly",
    scopeType: "GLOBAL",
    durationDays: 30,
    isLifetime: false,
    amount: 99,
    amountPaise: 9900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.G2",
    purchaseTokenHash: await sha256Hex("tok-g2"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  assert.equal(s2.settled, true);
  assert.equal(s2.grant.startsAt, now + 30 * 86_400_000);
  assert.equal(s2.grant.expiresAt, now + 60 * 86_400_000);
  assert.equal(s2.grant.effectiveStatus, "QUEUED");

  // Two independent EXAM grants start immediately at `now`
  const s3 = await settlePremiumOrder(d1, {
    orderId: "ORD_E1",
    userId: "stu-1",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.E1",
    purchaseTokenHash: await sha256Hex("tok-e1"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  const s4 = await settlePremiumOrder(d1, {
    orderId: "ORD_E2",
    userId: "stu-1",
    planId: "plan_ssc_30",
    planName: "SSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_ssc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.E2",
    purchaseTokenHash: await sha256Hex("tok-e2"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  assert.equal(s3.grant.startsAt, now);
  assert.equal(s4.grant.startsAt, now);

  const req = makeApp(d1, { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } });
  const statusRes = await req("/api/premium/status");
  assert.equal(statusRes.status, 200);
  const statusJson = await statusRes.json();
  assert.equal(statusJson.data.isPremium, true);
  assert.equal(statusJson.data.expiresAt, now + 60 * 86_400_000);
  assert.equal(statusJson.data.grants.length, 4);
});

test("Exam-only grant returns isPremium=false globally while unlocking target exam, sub-exam, and unlimited attempts", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  await settlePremiumOrder(d1, {
    orderId: "ORD_UPSC_ONLY",
    userId: "stu-2",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.UPSC.ONLY",
    purchaseTokenHash: await sha256Hex("tok-upsc-only"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });

  // Global checks MUST remain false
  assert.equal(await isUserPremium(d1, "stu-2"), false);
  const emojiAccess = await getPremiumAccess(d1, "stu-2", "exam_upsc", "emoji", { now });
  assert.equal(emojiAccess.hasAccess, false);
  assert.equal(emojiAccess.globalActive, false);

  // Derived legacy cache must NOT have an active global row
  const legacyRow = sqlite.prepare("SELECT * FROM premium_entitlements WHERE user_id = 'stu-2'").get();
  assert.equal(legacyRow, undefined);

  // Target exam + sub-exam checks succeed; unrelated exam fails
  const upscAccess = await getPremiumAccess(d1, "stu-2", "exam_upsc", "attempt", { now });
  assert.equal(upscAccess.hasAccess, true);
  assert.equal(upscAccess.scope, "EXAM");

  const subAccess = await getPremiumAccess(d1, "stu-2", "exam_upsc_prelims", "attempt", { now });
  assert.equal(subAccess.hasAccess, true);
  assert.equal(subAccess.scope, "EXAM");

  const sscAccess = await getPremiumAccess(d1, "stu-2", "exam_ssc", "attempt", { now });
  assert.equal(sscAccess.hasAccess, false);

  const req = makeApp(d1, { current: { uid: "stu-2", email: "stu2@eve.app", displayName: "Meera", isAdmin: false } });
  const statusGlobal = await (await req("/api/premium/status")).json();
  assert.equal(statusGlobal.data.isPremium, false);
  assert.equal(statusGlobal.data.status, "NONE");
  assert.equal(statusGlobal.data.globalActive, false);
  assert.equal(statusGlobal.data.grants.length, 1);

  const statusExam = await (await req("/api/premium/status?examId=exam_upsc")).json();
  assert.equal(statusExam.data.isPremium, false);
  assert.equal(statusExam.data.examActive, true);
  assert.equal(statusExam.data.hasAccess, true);

  // Seed 3 prior attempts on UPSC to confirm exam pass bypasses both premium gate & 3-attempt cap
  for (let i = 1; i <= 3; i++) {
    sqlite
      .prepare(
        `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp)
         VALUES (?, 'stu-2', 'Meera', 'exam_upsc__gt_upsc', 'UPSC CSE', 'UPSC', 1, 1, 1, 0, 0, ?)`
      )
      .run(`att-${i}`, now - i * 1000);
  }

  const startUpsc = await req("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "exam_upsc__gt_upsc" }),
  });
  assert.equal(startUpsc.status, 200);

  const startSub = await req("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "exam_upsc_prelims__gt_upsc_sub" }),
  });
  assert.equal(startSub.status, 200);

  const startSsc = await req("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "exam_ssc__gt_ssc" }),
  });
  assert.equal(startSsc.status, 403);
  assert.equal((await startSsc.json()).code, "PREMIUM_REQUIRED");
});

test("Atomic settlement deduplicates concurrent order/token races and rolls back on failure", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  const tokenHash = await sha256Hex("concurrent-token-1");

  const [r1, r2] = await Promise.all([
    settlePremiumOrder(d1, {
      orderId: "ORD_CONC_1",
      userId: "stu-1",
      planId: "plan_global_30",
      planName: "Global Monthly",
      scopeType: "GLOBAL",
      durationDays: 30,
      isLifetime: false,
      amount: 99,
      amountPaise: 9900,
      paymentMethod: "play_billing",
      provider: "PLAY_BILLING",
      providerPaymentId: "GPA.CONC.1",
      purchaseTokenHash: tokenHash,
      grantSource: "PLAY_BILLING",
      settledBy: "test",
      createOrderIfMissing: true,
      now,
    }),
    settlePremiumOrder(d1, {
      orderId: "ORD_CONC_1",
      userId: "stu-1",
      planId: "plan_global_30",
      planName: "Global Monthly",
      scopeType: "GLOBAL",
      durationDays: 30,
      isLifetime: false,
      amount: 99,
      amountPaise: 9900,
      paymentMethod: "play_billing",
      provider: "PLAY_BILLING",
      providerPaymentId: "GPA.CONC.1",
      purchaseTokenHash: tokenHash,
      grantSource: "PLAY_BILLING",
      settledBy: "test",
      createOrderIfMissing: true,
      now,
    }),
  ]);

  const settledCount = [r1, r2].filter((r) => r.settled).length;
  const dedupCount = [r1, r2].filter((r) => r.deduplicated).length;
  assert.equal(settledCount, 1);
  assert.equal(dedupCount, 1);
  assert.equal(
    sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE user_id = 'stu-1'").get().c,
    1
  );

  // Trigger failure on grant insert must roll back Statement #1 (premium_settlements) + order update
  sqlite.exec(
    "CREATE TRIGGER fail_grant_insert BEFORE INSERT ON premium_entitlement_grants BEGIN SELECT RAISE(ABORT, 'grant failure'); END"
  );
  const rbTokenHash = await sha256Hex("tok-rb-1");
  await assert.rejects(() =>
    settlePremiumOrder(d1, {
      orderId: "ORD_ROLLBACK_1",
      userId: "stu-2",
      planId: "plan_global_30",
      planName: "Global Monthly",
      scopeType: "GLOBAL",
      durationDays: 30,
      isLifetime: false,
      amount: 99,
      amountPaise: 9900,
      paymentMethod: "play_billing",
      provider: "PLAY_BILLING",
      providerPaymentId: "GPA.RB.1",
      purchaseTokenHash: rbTokenHash,
      grantSource: "PLAY_BILLING",
      settledBy: "test",
      createOrderIfMissing: true,
      now,
    })
  );
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_settlements WHERE order_id = 'ORD_ROLLBACK_1'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders WHERE id = 'ORD_ROLLBACK_1'").get().c, 0);
});

test("Isolated refund revokes only the target order grant and preserves unrelated Global/Exam/Admin grants", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  // 1. Admin GLOBAL grant
  await settlePremiumOrder(d1, {
    orderId: "ADMIN_G1",
    userId: "stu-1",
    planId: "admin_grant",
    planName: "Admin Global",
    scopeType: "GLOBAL",
    durationDays: 60,
    isLifetime: false,
    amount: 0,
    amountPaise: 0,
    paymentMethod: "admin_grant",
    provider: "ADMIN_GRANT",
    settlementPaymentId: "",
    grantSource: "ADMIN_GRANTED",
    settledBy: OWNER_EMAIL,
    createOrderIfMissing: true,
    now,
  });
  // 2. Play EXAM grant (exam_upsc)
  await settlePremiumOrder(d1, {
    orderId: "ORD_REFUND_UPSC",
    userId: "stu-1",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.REF.UPSC",
    purchaseTokenHash: await sha256Hex("tok-ref-upsc"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  // 3. Play EXAM grant (exam_ssc)
  await settlePremiumOrder(d1, {
    orderId: "ORD_KEEP_SSC",
    userId: "stu-1",
    planId: "plan_ssc_30",
    planName: "SSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_ssc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.KEEP.SSC",
    purchaseTokenHash: await sha256Hex("tok-keep-ssc"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });

  // Refund ONLY exam_upsc order
  const rev = await revokeOrderGrant(d1, { orderId: "ORD_REFUND_UPSC" }, "Customer refund", "play_rtdn", { now });
  assert.equal(rev.revoked, true);

  const grants = sqlite.prepare("SELECT order_id, status FROM premium_entitlement_grants WHERE user_id = 'stu-1'").all();
  const byOrder = Object.fromEntries(grants.map((g) => [g.order_id, g.status]));
  assert.equal(byOrder.ADMIN_G1, "ACTIVE");
  assert.equal(byOrder.ORD_REFUND_UPSC, "REFUNDED");
  assert.equal(byOrder.ORD_KEEP_SSC, "ACTIVE");
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // Now refund the Admin GLOBAL grant; derived cache becomes REVOKED, while SSC Exam grant stays ACTIVE
  await revokeOrderGrant(d1, { orderId: "ADMIN_G1" }, "Admin reversal", OWNER_EMAIL, { now });
  assert.equal(await isUserPremium(d1, "stu-1"), false);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlements WHERE user_id = 'stu-1'").get().status, "REVOKED");
  const sscAccess = await getPremiumAccess(d1, "stu-1", "exam_ssc", "attempt", { now });
  assert.equal(sscAccess.hasAccess, true);
  assert.equal(sscAccess.scope, "EXAM");
});

test("Google Play Billing verify, account binding, cross-user replay protection, checkoutMode, and RTDN lifecycle", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => {
    resetPlayBillingTokenCacheForTests();
    sqlite.close();
  });
  seedCoreFixtures(sqlite);

  const saJson = await generateTestServiceAccountJson();
  resetPlayBillingTokenCacheForTests();

  const ackCalls = [];
  let subExpiry = Date.now() + 30 * 86_400_000;
  let subOrderId = "GPA.SUB.1000";
  let mockProductAccount = "stu-1";

  const mockFetch = async (url, init = {}) => {
    const urlStr = String(url);
    if (urlStr === "https://oauth2.googleapis.com/token") {
      assert.equal(init.method, "POST");
      assert.ok(String(init.body).includes("assertion="));
      return new Response(JSON.stringify({ access_token: "ya29.mock-play-token", expires_in: 3600 }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }
    if (urlStr.includes("/purchases/products/eve_exam_upsc_30d/tokens/") && urlStr.endsWith(":acknowledge")) {
      ackCalls.push(urlStr);
      return new Response("{}", { status: 200 });
    }
    if (urlStr.includes("/purchases/products/eve_exam_upsc_30d/tokens/")) {
      return new Response(
        JSON.stringify({
          purchaseState: 0,
          acknowledgementState: 0,
          orderId: "GPA.PROD.2001",
          productId: "eve_exam_upsc_30d",
          obfuscatedExternalAccountId: mockProductAccount,
          purchaseType: 0, // test purchase -> marks is_test = 1
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (urlStr.includes("/purchases/subscriptionsv2/tokens/")) {
      return new Response(
        JSON.stringify({
          subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
          acknowledgementState: "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
          latestOrderId: subOrderId,
          externalAccountIdentifiers: { obfuscatedExternalAccountId: "stu-1" },
          lineItems: [
            {
              productId: "eve_global_monthly",
              latestSuccessfulOrderId: subOrderId,
              expiryTime: new Date(subExpiry).toISOString(),
              offerDetails: { basePlanId: "monthly-base" },
              autoRenewingPlan: { autoRenewEnabled: true },
            },
          ],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return new Response("Not Found", { status: 404 });
  };

  const userRef = { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } };
  const provider = new GooglePlayBillingProvider();

  // 1. Missing Play config returns 503 gracefully on /play/verify
  const unconfiguredReq = makeApp(d1, userRef, {}, { playProvider: provider, fetchImpl: mockFetch });
  const res503 = await unconfiguredReq("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-raw-secret-1" }),
  });
  assert.equal(res503.status, 503);

  // 2. Configured Play Billing mode exposes checkoutMode='play_billing', blocks legacy UPI order creation
  const req = makeApp(
    d1,
    userRef,
    {
      GOOGLE_PLAY_SERVICE_ACCOUNT_JSON: saJson,
      PREMIUM_WEBHOOK_SECRET: "strong-webhook-secret-32-chars-minimum",
    },
    { playProvider: provider, fetchImpl: mockFetch }
  );

  const planRes = await (await req("/api/premium/plan")).json();
  assert.equal(planRes.data.checkoutMode, "play_billing");
  assert.equal(planRes.data.isEnabled, true);
  assert.deepEqual(planRes.data.paymentMethods, ["play_billing"]);
  assert.equal(planRes.data.qrEnabled, false);
  assert.equal(planRes.data.upiEnabled, false);
  assert.ok(planRes.data.plans.length >= 3);

  const blockedUpiOrder = await req("/api/premium/orders/create", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ paymentMethod: "upi" }),
  });
  assert.equal(blockedUpiOrder.status, 403);
  assert.equal((await blockedUpiOrder.json()).code, "PLAY_BILLING_REQUIRED");

  // 3. Account binding mismatch rejected with 403
  mockProductAccount = "other-student-uid";
  const mismatchRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-raw-secret-1" }),
  });
  assert.equal(mismatchRes.status, 403);
  assert.equal((await mismatchRes.json()).code, "ACCOUNT_BINDING_MISMATCH");

  // 4. Valid Play product purchase verifies, acknowledges, and settles atomically (no raw token stored)
  mockProductAccount = "stu-1";
  const verifyOk = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      productId: "eve_exam_upsc_30d",
      purchaseToken: "tok-raw-secret-1",
      packageName: PLAY_PACKAGE,
    }),
  });
  assert.equal(verifyOk.status, 200);
  const verifyJson = await verifyOk.json();
  assert.equal(verifyJson.data.entitlementActivated, true);
  assert.equal(verifyJson.data.orderId, "GPA.PROD.2001");
  assert.equal(ackCalls.length, 1);

  // Raw purchaseToken must never appear in persisted tables
  const rawOrderDump = JSON.stringify(sqlite.prepare("SELECT * FROM premium_orders WHERE id = 'GPA.PROD.2001'").get());
  assert.ok(!rawOrderDump.includes("tok-raw-secret-1"));
  assert.equal(sqlite.prepare("SELECT is_test FROM premium_orders WHERE id = 'GPA.PROD.2001'").get().is_test, 1);

  // 5. Cross-user token replay rejected with 409 DUPLICATE_PROVIDER_PAYMENT
  userRef.current = { uid: "stu-2", email: "stu2@eve.app", displayName: "Meera", isAdmin: false };
  const replayRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-raw-secret-1" }),
  });
  assert.equal(replayRes.status, 409);
  assert.equal((await replayRes.json()).code, "DUPLICATE_PROVIDER_PAYMENT");

  // 6. Verify subscription purchase then test RTDN renewal + deduplication + revocation
  userRef.current = { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false };
  const subVerify = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      productId: "eve_global_monthly",
      purchaseToken: "sub-tok-secret-99",
      kind: "subscription",
    }),
  });
  assert.equal(subVerify.status, 200);
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // RTDN rejects invalid token (401)
  const badRtdn = await req("/api/premium/play/rtdn?token=wrong", { method: "POST", body: "{}" });
  assert.equal(badRtdn.status, 401);

  // RTDN SUBSCRIPTION_RENEWED (notificationType = 2) extends expiry
  subExpiry = Date.now() + 60 * 86_400_000;
  subOrderId = "GPA.SUB.1000..0";
  const renewData = Buffer.from(
    JSON.stringify({
      version: "1.0",
      packageName: PLAY_PACKAGE,
      eventTimeMillis: String(Date.now()),
      subscriptionNotification: {
        version: "1.0",
        notificationType: 2,
        purchaseToken: "sub-tok-secret-99",
        subscriptionId: "eve_global_monthly",
      },
    })
  ).toString("base64");

  const rtdnBody = JSON.stringify({ message: { data: renewData, messageId: "msg-renew-1" } });
  const rtdnRenew = await req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: rtdnBody,
  });
  assert.equal(rtdnRenew.status, 200);
  const rtdnJson = await rtdnRenew.json();
  assert.equal(rtdnJson.data.settled, true);
  assert.equal(rtdnJson.data.orderId, "GPA.SUB.1000..0");

  // Duplicate Pub/Sub messageId is deduplicated
  const rtdnDup = await req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: rtdnBody,
  });
  assert.equal(rtdnDup.status, 200);
  assert.equal((await rtdnDup.json()).deduplicated, true);

  // Maintenance policy allows RTDN and Play verify
  assert.equal(getStudentMaintenanceRoutePolicy("/api/premium/play/rtdn", "POST"), "ALLOW");
  assert.equal(getStudentMaintenanceRoutePolicy("/api/premium/play/verify", "POST"), "ALLOW");

  // RTDN voidedPurchaseNotification refunds the target order cleanly
  const voidData = Buffer.from(
    JSON.stringify({
      version: "1.0",
      packageName: PLAY_PACKAGE,
      voidedPurchaseNotification: {
        purchaseToken: "tok-raw-secret-1",
        orderId: "GPA.PROD.2001",
        productType: 2,
        refundType: 1,
      },
    })
  ).toString("base64");
  const rtdnVoid = await req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ message: { data: voidData, messageId: "msg-void-1" } }),
  });
  assert.equal(rtdnVoid.status, 200);
  assert.equal((await rtdnVoid.json()).data.revoked, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.PROD.2001'").get().status, "REFUNDED");
  assert.equal(await isUserPremium(d1, "stu-1"), true); // Global subscription unaffected!
});

test("Admin premium users enrichment, multi-identifier exam grant, and hardened clear-test", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const adminRef = { current: { uid: "adm-1", email: OWNER_EMAIL, displayName: "Owner", isAdmin: true } };
  const req = makeApp(d1, adminRef);

  // Grant EXAM pass using @username identifier
  const grantRes = await req("/api/admin/premium/users/grant", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      userIdOrEmail: "@aarav_upsc",
      planName: "UPSC Admin Pass",
      durationDays: 15,
      scopeType: "EXAM",
      scopeExamId: "exam_upsc",
    }),
  });
  assert.equal(grantRes.status, 200);
  const grantData = (await grantRes.json()).data;
  assert.equal(grantData.scopeType, "EXAM");
  assert.equal(grantData.scopeExamId, "exam_upsc");

  // GET /api/admin/premium/users returns maskedPhone, eveId, publicId, username, photoUrl, and grants[]
  const usersRes = await req("/api/admin/premium/users");
  assert.equal(usersRes.status, 200);
  const usersJson = await usersRes.json();
  assert.equal(usersJson.data.length, 1);
  const stuRow = usersJson.data[0];
  assert.equal(stuRow.userId, "stu-1");
  assert.equal(stuRow.phone, undefined);
  assert.equal(stuRow.maskedPhone, "+91 ••••••3210");
  assert.equal(stuRow.hasPhone, true);
  assert.equal(stuRow.eveId, "EV-100001");
  assert.equal(stuRow.publicId, "pub_aarav_1");
  assert.equal(stuRow.username, "aarav_upsc");
  assert.equal(stuRow.photoUrl, "https://cdn.eve.app/aarav.png");
  assert.equal(stuRow.grants.length, 1);
  assert.equal(stuRow.grants[0].scopeType, "EXAM");

  // Clear-test deletes is_test = 1 orders and preserves real Play orders; rejects unconfirmed JSON body
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO premium_orders (id, user_id, plan_name, amount, payment_method, status, created_at, expires_at, is_test)
       VALUES ('ORD_PLAY_REAL', 'stu-1', 'Global', 99, 'play_billing', 'SUCCESS', ?, ?, 0),
              ('ORD_PLAY_TEST', 'stu-1', 'Global', 99, 'play_billing', 'SUCCESS', ?, ?, 1)`
    )
    .run(now, now + 1000, now, now + 1000);

  const unconfirmed = await req("/api/admin/premium/orders/clear-test", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ confirm: false }),
  });
  assert.equal(unconfirmed.status, 400);

  const confirmed = await req("/api/admin/premium/orders/clear-test", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ confirm: true }),
  });
  assert.equal(confirmed.status, 200);
  assert.equal((await confirmed.json()).data.deletedCount, 1);
  const remainingIds = sqlite.prepare("SELECT id FROM premium_orders ORDER BY id").all().map((r) => r.id);
  assert.ok(remainingIds.includes("ORD_PLAY_REAL"));
  assert.ok(remainingIds.includes(grantData.orderId));
  assert.ok(!remainingIds.includes("ORD_PLAY_TEST"));
});

test("W1.2: settle-before-ack ordering, failure recovery, replay reconciliation, concurrency, and fail-closed guards", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => {
    resetPlayBillingTokenCacheForTests();
    sqlite.close();
  });
  seedCoreFixtures(sqlite);

  const callOrder = [];
  let ackCount = 0;
  let verifyState = "PURCHASED";
  let ackState = "UNACKNOWLEDGED";
  let shouldFailAck = false;
  let boundUid = "stu-1";
  let orderId = "GPA.W12.1";
  let providerValid = true;
  let providerHttpStatus = undefined;
  let providerError = undefined;

  const fakeProvider = {
    name: "PLAY_BILLING",
    isConfigured: () => true,
    async verifyPurchase(_env, params) {
      callOrder.push(`verify:${params.productId}`);
      if (!providerValid) {
        return {
          valid: false,
          kind: params.kind || "product",
          packageName: PLAY_PACKAGE,
          productId: params.productId,
          orderId: "",
          purchaseState: verifyState,
          acknowledgementState: ackState,
          httpStatus: providerHttpStatus,
          error: providerError || "provider failed",
        };
      }
      return {
        valid: verifyState === "PURCHASED",
        kind: params.kind || "product",
        packageName: PLAY_PACKAGE,
        productId: params.productId,
        orderId,
        purchaseState: verifyState,
        acknowledgementState: ackState,
        obfuscatedExternalAccountId: boundUid,
        expiryTimeMillis: null,
        isTestPurchase: false,
      };
    },
    async acknowledgePurchase(_env, params) {
      ackCount++;
      const grantsNow = sqlite
        .prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = ?")
        .get(orderId).c;
      callOrder.push(`ack:grants=${grantsNow}:${params.productId}`);
      if (shouldFailAck) {
        return { acknowledged: false, error: "Temporary Google Play ack outage" };
      }
      ackState = "ACKNOWLEDGED";
      return { acknowledged: true };
    },
  };

  const userRef = { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } };
  const req = makeApp(d1, userRef, {}, { playProvider: fakeProvider });

  // 9. PENDING purchase receives zero grant and zero acknowledgement
  verifyState = "PENDING";
  const pendingRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-pending" }),
  });
  assert.equal(pendingRes.status, 400);
  assert.equal(ackCount, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants").get().c, 0);

  // 12. Provider 5xx failure does not settle or acknowledge
  verifyState = "UNKNOWN";
  providerValid = false;
  providerHttpStatus = 502;
  providerError = "Upstream Play API unavailable";
  const provFailRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-fail" }),
  });
  assert.equal(provFailRes.status, 502);
  assert.equal(ackCount, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants").get().c, 0);
  providerValid = true;
  providerHttpStatus = undefined;
  providerError = undefined;
  verifyState = "PURCHASED";

  // 2. Injected D1 settlement failure produces ZERO acknowledgement and zero partial rows
  sqlite.exec(
    "CREATE TRIGGER w12_fail_grant BEFORE INSERT ON premium_entitlement_grants BEGIN SELECT RAISE(ABORT, 'injected grant error'); END"
  );
  orderId = "GPA.W12.DBFAIL";
  const dbFailRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-dbfail" }),
  });
  assert.equal(dbFailRes.status, 500);
  assert.equal(ackCount, 0, "Ack must never fire when D1 settlement fails");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_settlements WHERE order_id = 'GPA.W12.DBFAIL'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders WHERE id = 'GPA.W12.DBFAIL'").get().c, 0);
  sqlite.exec("DROP TRIGGER w12_fail_grant");

  // 1 & 3. Ack failure AFTER durable settlement preserves exactly 1 entitlement and returns 502 PLAY_ACKNOWLEDGE_PENDING
  orderId = "GPA.W12.ACKRETRY";
  ackState = "UNACKNOWLEDGED";
  shouldFailAck = true;
  callOrder.length = 0;
  const ackFailRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-ackretry" }),
  });
  assert.equal(ackFailRes.status, 502);
  const ackFailJson = await ackFailRes.json();
  assert.equal(ackFailJson.code, "PLAY_ACKNOWLEDGE_PENDING");
  assert.equal(ackFailJson.data.settlementPersisted, true);
  assert.equal(ackFailJson.data.acknowledged, false);
  // Prove settlement persisted BEFORE ack was called (grants=1 observed inside acknowledgePurchase)
  assert.deepEqual(callOrder, ["verify:eve_exam_upsc_30d", "ack:grants=1:eve_exam_upsc_30d"]);
  const originalGrant = sqlite
    .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.ACKRETRY'")
    .get();
  assert.ok(originalGrant);
  assert.equal(originalGrant.scope_type, "EXAM");
  assert.equal(originalGrant.scope_exam_id, "exam_upsc");

  // 4 & 11. Retry completes acknowledgement WITHOUT creating a second grant or extending expiry
  shouldFailAck = false;
  const retryOkRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-ackretry" }),
  });
  assert.equal(retryOkRes.status, 200);
  const retryOkJson = await retryOkRes.json();
  assert.equal(retryOkJson.data.deduplicated, true);
  assert.equal(retryOkJson.data.acknowledged, true);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.ACKRETRY'").get().c, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_settlements WHERE order_id = 'GPA.W12.ACKRETRY'").get().c, 1);
  const afterRetryGrant = sqlite
    .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.ACKRETRY'")
    .get();
  assert.equal(afterRetryGrant.expires_at, originalGrant.expires_at);
  assert.equal(afterRetryGrant.scope_type, originalGrant.scope_type);
  assert.equal(afterRetryGrant.scope_exam_id, originalGrant.scope_exam_id);

  // 5. Lost acknowledgement response: provider now reports ACKNOWLEDGED -> skips redundant ack call
  const ackCountBeforeLost = ackCount;
  ackState = "ACKNOWLEDGED";
  const lostAckRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-ackretry" }),
  });
  assert.equal(lostAckRes.status, 200);
  assert.equal((await lostAckRes.json()).data.acknowledged, true);
  assert.equal(ackCount, ackCountBeforeLost, "Already acknowledged purchase must not call acknowledgePurchase again");

  // 8. Cross-user token reuse remains rejected with 409 and zero ack
  userRef.current = { uid: "stu-2", email: "stu2@eve.app", displayName: "Meera", isAdmin: false };
  const crossUserRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: "tok-w12-ackretry" }),
  });
  assert.equal(crossUserRes.status, 409);
  assert.equal((await crossUserRes.json()).code, "DUPLICATE_PROVIDER_PAYMENT");
  assert.equal(ackCount, ackCountBeforeLost);

  // 6. Previously acknowledged valid purchase with missing settlement recovers cleanly without re-ack
  userRef.current = { uid: "stu-2", email: "stu2@eve.app", displayName: "Meera", isAdmin: false };
  boundUid = "stu-2";
  orderId = "GPA.W12.MISSING_SETTLE";
  ackState = "ACKNOWLEDGED";
  const recoverAckedRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_ssc_30d", purchaseToken: "tok-w12-missing-settle" }),
  });
  assert.equal(recoverAckedRes.status, 200);
  const recoverAckedJson = await recoverAckedRes.json();
  assert.equal(recoverAckedJson.data.entitlementActivated, true);
  assert.equal(recoverAckedJson.data.acknowledged, true);
  assert.equal(ackCount, ackCountBeforeLost);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.MISSING_SETTLE'").get().c, 1);

  // 7. Concurrent identical verification requests yield exactly 1 settlement and 1 grant
  orderId = "GPA.W12.CONC";
  ackState = "UNACKNOWLEDGED";
  const [c1, c2] = await Promise.all([
    req("/api/premium/play/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ productId: "eve_exam_ssc_30d", purchaseToken: "tok-w12-conc" }),
    }),
    req("/api/premium/play/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ productId: "eve_exam_ssc_30d", purchaseToken: "tok-w12-conc" }),
    }),
  ]);
  assert.equal(c1.status, 200);
  assert.equal(c2.status, 200);
  const j1 = await c1.json();
  const j2 = await c2.json();
  assert.equal([j1.data.entitlementActivated, j2.data.entitlementActivated].filter(Boolean).length, 1);
  assert.equal([j1.data.deduplicated, j2.data.deduplicated].filter(Boolean).length, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_settlements WHERE order_id = 'GPA.W12.CONC'").get().c, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.CONC'").get().c, 1);

  // 10. Refunded order cannot reactivate or acknowledge via replay
  await revokeOrderGrant(d1, { orderId: "GPA.W12.CONC" }, "Test refund", "play_rtdn", { now: Date.now() });
  const ackBeforeRefundReplay = ackCount;
  ackState = "UNACKNOWLEDGED";
  const refundReplayRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_ssc_30d", purchaseToken: "tok-w12-conc" }),
  });
  assert.equal(refundReplayRes.status, 409);
  assert.equal((await refundReplayRes.json()).code, "ORDER_REFUNDED");
  assert.equal(ackCount, ackBeforeRefundReplay);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W12.CONC'").get().status, "REFUNDED");

  // Ambiguous duplicate active plans for the same productId fail closed with 409 PLAN_AMBIGUOUS
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO premium_plans (
         id, slug, name, description, price_paise, price_inr, currency, duration_days, is_lifetime,
         scope_type, scope_exam_id, google_play_product_id, google_play_base_plan_id,
         benefits_json, sort_order, is_active, is_archived, created_at, updated_at
       ) VALUES ('plan_dup_1', 'dup-1', 'Dup 1', '', 4900, 49, 'INR', 30, 0, 'GLOBAL', '', 'eve_ambig_prod', '', '[]', 10, 1, 0, ?, ?),
                ('plan_dup_2', 'dup-2', 'Dup 2', '', 9900, 99, 'INR', 90, 0, 'GLOBAL', '', 'eve_ambig_prod', '', '[]', 11, 1, 0, ?, ?)`
    )
    .run(now, now, now, now);
  const ambigRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_ambig_prod", purchaseToken: "tok-w12-ambig" }),
  });
  assert.equal(ambigRes.status, 409);
  assert.equal((await ambigRes.json()).code, "PLAN_AMBIGUOUS");
});

test("W1.2: settlePremiumOrder rejects cross-user order_id pre-check and race conflicts", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  const s1 = await settlePremiumOrder(d1, {
    orderId: "ORD_W12_OWNER_A",
    userId: "stu-1",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.W12.OWN.A",
    purchaseTokenHash: await sha256Hex("tok-w12-own-a"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  assert.equal(s1.settled, true);

  // Student 2 attempting to settle Student 1's orderId MUST conflict (never deduplicated:true)
  const cross = await settlePremiumOrder(d1, {
    orderId: "ORD_W12_OWNER_A",
    userId: "stu-2",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 30,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.W12.OWN.B",
    purchaseTokenHash: await sha256Hex("tok-w12-own-b"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });
  assert.equal(cross.conflict, true);
  assert.equal(cross.deduplicated, false);
  assert.equal(cross.code, "DUPLICATE_PROVIDER_PAYMENT");
});

function buildRtdnRequestBody(messageId, subscriptionNotification, packageName = PLAY_PACKAGE) {
  const data = Buffer.from(
    JSON.stringify({
      version: "1.0",
      packageName,
      eventTimeMillis: String(Date.now()),
      subscriptionNotification: {
        version: "1.0",
        ...subscriptionNotification,
      },
    })
  ).toString("base64");
  return JSON.stringify({ message: { data, messageId } });
}

test("W1.3: Google Play provider selects matching line item, validates basePlanId, prefers latestSuccessfulOrderId", async () => {
  resetPlayBillingTokenCacheForTests();
  const saJson = await generateTestServiceAccountJson();
  const env = { GOOGLE_PLAY_SERVICE_ACCOUNT_JSON: saJson, GOOGLE_PLAY_PACKAGE_NAME: PLAY_PACKAGE };
  const provider = new GooglePlayBillingProvider();
  const futureIso = new Date(Date.now() + 30 * 86_400_000).toISOString();

  let subResponseBody = {};
  const mockFetch = async (url) => {
    if (String(url) === "https://oauth2.googleapis.com/token") {
      return new Response(JSON.stringify({ access_token: "ya29.w13-prov", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify(subResponseBody), { status: 200 });
  };

  // Scenario 16a: Multiple line items — must NOT pick lineItems[0] blindly and must use latestSuccessfulOrderId over declined top-level latestOrderId
  subResponseBody = {
    subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
    acknowledgementState: "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
    latestOrderId: "GPA.DECLINED.TOP",
    lineItems: [
      {
        productId: "unrelated_addon",
        latestSuccessfulOrderId: "GPA.ADDON.999",
        expiryTime: new Date(Date.now() + 5 * 86_400_000).toISOString(),
        offerDetails: { basePlanId: "addon-base" },
      },
      {
        productId: "eve_global_monthly",
        latestSuccessfulOrderId: "GPA.MATCHED.200",
        expiryTime: futureIso,
        offerDetails: { basePlanId: "monthly-base" },
        autoRenewingPlan: { autoRenewEnabled: true },
      },
    ],
  };
  const multiRes = await provider.verifyPurchase(
    env,
    { productId: "eve_global_monthly", basePlanId: "monthly-base", purchaseToken: "tok-multi", kind: "subscription" },
    mockFetch
  );
  assert.equal(multiRes.valid, true);
  assert.equal(multiRes.productId, "eve_global_monthly");
  assert.equal(multiRes.basePlanId, "monthly-base");
  assert.equal(multiRes.orderId, "GPA.MATCHED.200");
  assert.equal(multiRes.orderIdSource, "line_item");

  // Scenario 15: Product mismatch & base plan mismatch fail closed
  const prodMismatch = await provider.verifyPurchase(
    env,
    { productId: "eve_wrong_product", basePlanId: "monthly-base", purchaseToken: "tok-multi", kind: "subscription" },
    mockFetch
  );
  assert.equal(prodMismatch.valid, false);
  assert.equal(prodMismatch.error, "Subscription product mismatch");

  const baseMismatch = await provider.verifyPurchase(
    env,
    { productId: "eve_global_monthly", basePlanId: "yearly-base", purchaseToken: "tok-multi", kind: "subscription" },
    mockFetch
  );
  assert.equal(baseMismatch.valid, false);
  assert.equal(baseMismatch.error, "Subscription base plan mismatch");

  // Scenario 16b: Legacy single-item response without latestSuccessfulOrderId explicitly falls back to top-level latestOrderId
  subResponseBody = {
    subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
    acknowledgementState: "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
    latestOrderId: "GPA.LEGACY.SINGLE",
    lineItems: [
      {
        productId: "eve_global_monthly",
        expiryTime: futureIso,
        offerDetails: { basePlanId: "monthly-base" },
      },
    ],
  };
  const legacyRes = await provider.verifyPurchase(
    env,
    { productId: "eve_global_monthly", basePlanId: "monthly-base", purchaseToken: "tok-leg", kind: "subscription" },
    mockFetch
  );
  assert.equal(legacyRes.valid, true);
  assert.equal(legacyRes.orderId, "GPA.LEGACY.SINGLE");
  assert.equal(legacyRes.orderIdSource, "legacy_top_level");

  // Scenario 16c: Multi-item response missing latestSuccessfulOrderId refuses to guess commercial identity
  subResponseBody = {
    subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
    latestOrderId: "GPA.AMBIGUOUS",
    lineItems: [
      { productId: "other_item", expiryTime: futureIso, offerDetails: { basePlanId: "other" } },
      { productId: "eve_global_monthly", expiryTime: futureIso, offerDetails: { basePlanId: "monthly-base" } },
    ],
  };
  const noGuess = await provider.verifyPurchase(
    env,
    { productId: "eve_global_monthly", basePlanId: "monthly-base", purchaseToken: "tok-amb", kind: "subscription" },
    mockFetch
  );
  assert.equal(noGuess.orderId, "");
  assert.equal(noGuess.orderIdSource, "missing");

  // Distinct state mapping
  for (const [raw, expected] of [
    ["SUBSCRIPTION_STATE_ON_HOLD", "ON_HOLD"],
    ["SUBSCRIPTION_STATE_PAUSED", "PAUSED"],
    ["SUBSCRIPTION_STATE_CANCELED", "CANCELLED"],
    ["SUBSCRIPTION_STATE_IN_GRACE_PERIOD", "PURCHASED"],
    ["SUBSCRIPTION_STATE_EXPIRED", "EXPIRED"],
  ]) {
    subResponseBody = {
      subscriptionState: raw,
      lineItems: [{ productId: "eve_global_monthly", latestSuccessfulOrderId: "GPA.ST", expiryTime: futureIso, offerDetails: { basePlanId: "monthly-base" } }],
    };
    const st = await provider.verifyPurchase(env, { productId: "eve_global_monthly", basePlanId: "monthly-base", purchaseToken: "t", kind: "subscription" }, mockFetch);
    assert.equal(st.purchaseState, expected, `Expected ${raw} -> ${expected}`);
    assert.equal(st.rawState, raw);
  }
});

test("W1.3: RTDN verification fail-closed, exactly-once renewal, concurrency, lifecycle recovery & grant preservation", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  const token = "sub-tok-w13-main";
  const tokenHash = await sha256Hex(token);

  // Seed independent EXAM grant for stu-1 (must survive all subscription transitions!)
  await settlePremiumOrder(d1, {
    orderId: "ORD_W13_EXAM_IND",
    userId: "stu-1",
    planId: "plan_upsc_30",
    planName: "UPSC Pass",
    scopeType: "EXAM",
    scopeExamId: "exam_upsc",
    durationDays: 90,
    isLifetime: false,
    amount: 49,
    amountPaise: 4900,
    paymentMethod: "play_billing",
    provider: "PLAY_BILLING",
    providerPaymentId: "GPA.W13.EXAM",
    purchaseTokenHash: await sha256Hex("tok-w13-exam-ind"),
    grantSource: "PLAY_BILLING",
    settledBy: "test",
    createOrderIfMissing: true,
    now,
  });

  // Independent lifetime grant for stu-2 (tested separately for lifetime preservation)
  await settlePremiumOrder(d1, {
    orderId: "ORD_W13_LIFE_STU2",
    userId: "stu-2",
    planId: "admin_grant",
    planName: "Lifetime Pro",
    scopeType: "GLOBAL",
    durationDays: 0,
    isLifetime: true,
    amount: 0,
    amountPaise: 0,
    paymentMethod: "admin_grant",
    provider: "ADMIN_GRANT",
    settlementPaymentId: "",
    grantSource: "ADMIN_GRANTED",
    settledBy: OWNER_EMAIL,
    createOrderIfMissing: true,
    now,
  });

  let providerConfigured = true;
  let verifyImpl = async () => ({
    valid: true,
    kind: "subscription",
    packageName: PLAY_PACKAGE,
    productId: "eve_global_monthly",
    basePlanId: "monthly-base",
    orderId: "GPA.W13.0",
    orderIdSource: "line_item",
    purchaseState: "PURCHASED",
    acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1",
    expiryTimeMillis: now + 30 * 86_400_000,
    rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });

  const fakeProvider = {
    name: "PLAY_BILLING",
    isConfigured: () => providerConfigured,
    verifyPurchase: (env, params, f) => verifyImpl(env, params, f),
    acknowledgePurchase: async () => ({ acknowledged: true }),
  };

  const userRef = { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } };
  const req = makeApp(d1, userRef, {}, { playProvider: fakeProvider });
  const sendRtdn = (msgId, notificationType, subscriptionId = "eve_global_monthly", tok = token) =>
    req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: buildRtdnRequestBody(msgId, { notificationType, purchaseToken: tok, subscriptionId }),
    });

  // Initial subscription verify -> GPA.W13.0 (expires Day 30)
  const exp30 = now + 30 * 86_400_000;
  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.0", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp30, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  const initRes = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_global_monthly", purchaseToken: token, kind: "subscription" }),
  });
  assert.equal(initRes.status, 200);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE purchase_token_hash = ?").get(tokenHash).c, 1);

  // 1. Provider unavailable during renewal -> 503, zero mutation, event NOT consumed
  providerConfigured = false;
  const unavailRes = await sendRtdn("msg-unavail-1", 2);
  assert.equal(unavailRes.status, 503);
  assert.equal((await unavailRes.json()).code, "PLAY_PROVIDER_UNAVAILABLE");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-unavail-1'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE purchase_token_hash = ?").get(tokenHash).c, 1);
  providerConfigured = true;

  // 2. Invalid provider response -> 502, event NOT consumed
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    orderId: "", purchaseState: "UNKNOWN", acknowledgementState: "UNACKNOWLEDGED", httpStatus: 502, error: "Invalid JSON",
  });
  const invalidProvRes = await sendRtdn("msg-invalid-1", 2);
  assert.equal(invalidProvRes.status, 502);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-invalid-1'").get().c, 0);

  // 3. Missing authoritative expiry -> 502 PLAY_VERIFICATION_INCOMPLETE, no invented local expiry, event NOT consumed
  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.NOEXP", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: null, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  const noExpRes = await sendRtdn("msg-noexp-1", 2);
  assert.equal(noExpRes.status, 502);
  assert.equal((await noExpRes.json()).code, "PLAY_VERIFICATION_INCOMPLETE");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.NOEXP'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-noexp-1'").get().c, 0);

  // 4 & 5. Same messageId AND different messageIds for the same commercial order -> ZERO fabricated RTDN_* order IDs, still 1 grant
  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.0", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp30, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  const sameOrderDiffMsg1 = await sendRtdn("msg-dup-diff-a", 2);
  assert.equal(sameOrderDiffMsg1.status, 200);
  assert.equal((await sameOrderDiffMsg1.json()).deduplicated, true);
  const sameOrderSameMsg = await sendRtdn("msg-dup-diff-a", 2);
  assert.equal(sameOrderSameMsg.status, 200);
  assert.equal((await sameOrderSameMsg.json()).deduplicated, true);
  const sameOrderDiffMsg2 = await sendRtdn("msg-dup-diff-b", 2);
  assert.equal(sameOrderDiffMsg2.status, 200);
  assert.equal((await sameOrderDiffMsg2.json()).deduplicated, true);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE purchase_token_hash = ?").get(tokenHash).c, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders WHERE id LIKE 'RTDN_%'").get().c, 0);

  // 17. D1 settlement failure followed by successful retry on exact same messageId
  const exp60 = now + 60 * 86_400_000;
  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.1", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp60, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  sqlite.exec("CREATE TRIGGER w13_fail_renew BEFORE INSERT ON premium_entitlement_grants BEGIN SELECT RAISE(ABORT, 'temp d1 outage'); END");
  const d1FailRes = await sendRtdn("msg-renew-d1retry", 2);
  assert.equal(d1FailRes.status, 500);
  assert.equal((await d1FailRes.json()).code, "SETTLEMENT_FAILED");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-renew-d1retry'").get().c, 0);
  sqlite.exec("DROP TRIGGER w13_fail_renew");

  // 6. Retry exact same messageId succeeds -> genuine new renewal GPA.W13.1 on same token
  const renewOkRes = await sendRtdn("msg-renew-d1retry", 2);
  assert.equal(renewOkRes.status, 200);
  const renewOkJson = await renewOkRes.json();
  assert.equal(renewOkJson.data.settled, true);
  assert.equal(renewOkJson.data.orderId, "GPA.W13.1");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE purchase_token_hash = ?").get(tokenHash).c, 2);
  assert.equal(sqlite.prepare("SELECT expires_at FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.1'").get().expires_at, exp60);

  // 7. Concurrent duplicate renewal deliveries (different messageIds) behind barrier -> strictly 1 grant settled
  const exp90 = now + 90 * 86_400_000;
  let barrierCount = 0;
  let releaseBarrier;
  const barrier = new Promise((r) => { releaseBarrier = r; });
  verifyImpl = async () => {
    barrierCount++;
    if (barrierCount >= 2) releaseBarrier();
    await barrier;
    return {
      valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
      basePlanId: "monthly-base", orderId: "GPA.W13.2", orderIdSource: "line_item",
      purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
      obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp90, rawState: "SUBSCRIPTION_STATE_ACTIVE",
    };
  };
  const [concA, concB] = await Promise.all([sendRtdn("msg-conc-r2-a", 2), sendRtdn("msg-conc-r2-b", 2)]);
  assert.equal(concA.status, 200);
  assert.equal(concB.status, 200);
  const [jA, jB] = await Promise.all([concA.json(), concB.json()]);
  assert.equal([jA.data.settled, jB.data.settled].filter(Boolean).length, 1);
  assert.equal([jA.data.deduplicated, jB.data.deduplicated].filter(Boolean).length, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.2'").get().c, 1);

  // 8. Initial /play/verify racing with RTDN for the same new order -> strictly 1 fulfillment
  const exp120 = now + 120 * 86_400_000;
  let raceCount = 0;
  let releaseRace;
  const raceBarrier = new Promise((r) => { releaseRace = r; });
  verifyImpl = async () => {
    raceCount++;
    if (raceCount >= 2) releaseRace();
    await raceBarrier;
    return {
      valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
      basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
      purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
      obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120, rawState: "SUBSCRIPTION_STATE_ACTIVE",
    };
  };
  const [raceVerify, raceRtdn] = await Promise.all([
    req("/api/premium/play/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ productId: "eve_global_monthly", purchaseToken: token, kind: "subscription" }),
    }),
    sendRtdn("msg-race-verify-rtdn", 2),
  ]);
  assert.equal(raceVerify.status, 200);
  assert.equal(raceRtdn.status, 200);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.RACE'").get().c, 1);

  // 9. Out-of-order cancellation/expiry for older order GPA.W13.0 must NOT shorten or revoke GPA.W13.RACE
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.0", orderIdSource: "line_item",
    purchaseState: "EXPIRED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp30, rawState: "SUBSCRIPTION_STATE_EXPIRED",
  });
  const oooRes = await sendRtdn("msg-ooo-exp", 13);
  assert.equal(oooRes.status, 200);
  assert.equal((await oooRes.json()).data.ignoredOutOfOrder, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.RACE'").get().status, "ACTIVE");
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // 15b. Base-plan/product mismatch even on a non-purchased rawState must fail closed without mutation or event consumption
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    orderId: "", purchaseState: "UNKNOWN", acknowledgementState: "UNACKNOWLEDGED",
    rawState: "SUBSCRIPTION_STATE_EXPIRED", error: "Subscription base plan mismatch",
  });
  const mismatchNonPurchased = await sendRtdn("msg-mismatch-expired", 13);
  assert.equal(mismatchNonPurchased.status, 409);
  assert.equal((await mismatchNonPurchased.json()).code, "PLAY_VERIFICATION_MISMATCH");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.RACE'").get().status, "ACTIVE");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-mismatch-expired'").get().c, 0);

  // 10. Grace period preserves access
  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120, rawState: "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
  });
  const graceRes = await sendRtdn("msg-grace-1", 6);
  assert.equal(graceRes.status, 200);
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // 11 & 18. Account hold suspends access (order stays SUCCESS, NOT REFUNDED), preserves independent exam grant, then recovers
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "ON_HOLD", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120, rawState: "SUBSCRIPTION_STATE_ON_HOLD",
  });
  const holdRes = await sendRtdn("msg-hold-1", 5);
  assert.equal(holdRes.status, 200);
  assert.equal((await holdRes.json()).data.state, "ON_HOLD");
  assert.equal(await isUserPremium(d1, "stu-1"), false);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.W13.RACE'").get().status, "SUCCESS");
  assert.equal((await getPremiumAccess(d1, "stu-1", "exam_upsc", "attempt", { now })).hasAccess, true); // Independent exam pass preserved!

  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120 + 86_400_000, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  const recRes = await sendRtdn("msg-recover-1", 1);
  assert.equal(recRes.status, 200);
  assert.equal((await recRes.json()).data.state, "RECOVERED");
  assert.equal(await isUserPremium(d1, "stu-1"), true);
  assert.equal(sqlite.prepare("SELECT expires_at FROM premium_entitlement_grants WHERE order_id = 'GPA.W13.RACE'").get().expires_at, exp120 + 86_400_000);

  // 12. Paused subscription suspends access cleanly, then resumes
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "PAUSED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120 + 86_400_000, rawState: "SUBSCRIPTION_STATE_PAUSED",
  });
  const pauseRes = await sendRtdn("msg-pause-1", 10);
  assert.equal(pauseRes.status, 200);
  assert.equal((await pauseRes.json()).data.state, "PAUSED");
  assert.equal(await isUserPremium(d1, "stu-1"), false);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.W13.RACE'").get().status, "SUCCESS");

  verifyImpl = async () => ({
    valid: true, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "PURCHASED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120 + 2 * 86_400_000, rawState: "SUBSCRIPTION_STATE_ACTIVE",
  });
  const resumeRes = await sendRtdn("msg-resume-1", 7);
  assert.equal(resumeRes.status, 200);
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // 13. Cancellation with remaining paid access preserves access until expiry
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "CANCELLED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: exp120 + 2 * 86_400_000, rawState: "SUBSCRIPTION_STATE_CANCELED",
  });
  const cancelRes = await sendRtdn("msg-cancel-paid-1", 3);
  assert.equal(cancelRes.status, 200);
  assert.equal(await isUserPremium(d1, "stu-1"), true);
  assert.equal(sqlite.prepare("SELECT status_to FROM premium_payment_events WHERE provider_event_id = 'msg-cancel-paid-1'").get().status_to, "CANCELED_AUTO_RENEW");

  // 14 & 18. Expired subscription loses access immediately, cannot invent access, independent exam grant stays active
  const pastExp = now - 1000;
  verifyImpl = async () => ({
    valid: false, kind: "subscription", packageName: PLAY_PACKAGE, productId: "eve_global_monthly",
    basePlanId: "monthly-base", orderId: "GPA.W13.RACE", orderIdSource: "line_item",
    purchaseState: "EXPIRED", acknowledgementState: "ACKNOWLEDGED",
    obfuscatedExternalAccountId: "stu-1", expiryTimeMillis: pastExp, rawState: "SUBSCRIPTION_STATE_EXPIRED",
  });
  const expRes = await sendRtdn("msg-exp-final", 13);
  assert.equal(expRes.status, 200);
  assert.equal((await expRes.json()).data.state, "EXPIRED");
  assert.equal(await isUserPremium(d1, "stu-1"), false);
  assert.equal((await getPremiumAccess(d1, "stu-1", "exam_upsc", "attempt", { now })).hasAccess, true);

  // Confirm stu-2 lifetime grant stays intact independently
  assert.equal(await isUserPremium(d1, "stu-2"), true);
  assert.equal(sqlite.prepare("SELECT is_lifetime, status FROM premium_entitlement_grants WHERE order_id = 'ORD_W13_LIFE_STU2'").get().is_lifetime, 1);

  // Confirm zero raw purchase tokens ever stored in orders/grants/events
  const eventsDump = JSON.stringify(sqlite.prepare("SELECT * FROM premium_payment_events").all());
  assert.ok(!eventsDump.includes(token));
});

function buildVoidedRtdnBody(messageId, voidedPurchaseNotification, packageName = PLAY_PACKAGE) {
  const data = Buffer.from(
    JSON.stringify({
      version: "1.0",
      packageName,
      eventTimeMillis: String(Date.now()),
      voidedPurchaseNotification,
    })
  ).toString("base64");
  return JSON.stringify({ message: { data, messageId } });
}

test("W1.4 Package B: refund-before-settlement, exact transaction revocation, concurrency barriers, partial refund & independent lifetime/timed grants", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  let ackCount = 0;
  let mockOrderId = "GPA.W14.EARLY";
  let mockExpiry = now + 30 * 86_400_000;
  let mockKind = "product";
  let mockSubState = "SUBSCRIPTION_STATE_ACTIVE";
  let mockUid = "stu-1";

  const fakeProvider = {
    name: "PLAY_BILLING",
    isConfigured: () => true,
    async verifyPurchase(_env, params) {
      return {
        valid: true,
        kind: params.kind || mockKind,
        packageName: PLAY_PACKAGE,
        productId: params.productId,
        basePlanId: params.kind === "subscription" ? "monthly-base" : undefined,
        orderId: mockOrderId,
        orderIdSource: "line_item",
        purchaseState: "PURCHASED",
        acknowledgementState: "UNACKNOWLEDGED",
        obfuscatedExternalAccountId: mockUid,
        expiryTimeMillis: params.kind === "subscription" ? mockExpiry : null,
        rawState: params.kind === "subscription" ? mockSubState : "0",
      };
    },
    async acknowledgePurchase() {
      ackCount++;
      return { acknowledged: true };
    },
  };

  const userRef = { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } };
  const req = makeApp(d1, userRef, {}, { playProvider: fakeProvider });
  const sendVoid = (msgId, payload) =>
    req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: buildVoidedRtdnBody(msgId, payload),
    });

  const earlyTok = "tok-w14-early-raw-secret";
  const earlyTokHash = await sha256Hex(earlyTok);

  // 10 & 11. D1 failure during refund-before-settlement returns 500 without consuming event; retry succeeds
  sqlite.exec("CREATE TRIGGER w14_fail_pev BEFORE INSERT ON premium_payment_events BEGIN SELECT RAISE(ABORT, 'temp pev write failure'); END");
  const failVoidRes = await sendVoid("msg-w14-early-1", {
    purchaseToken: earlyTok, orderId: "GPA.W14.EARLY", productType: 2, refundType: 1,
  });
  assert.equal(failVoidRes.status, 500);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_payment_events WHERE provider_event_id = 'msg-w14-early-1'").get().c, 0);
  sqlite.exec("DROP TRIGGER w14_fail_pev");

  // 1. Refund before initial settlement persists durable tombstone (zero order/grant/student/raw token)
  const earlyVoidRes = await sendVoid("msg-w14-early-1", {
    purchaseToken: earlyTok, orderId: "GPA.W14.EARLY", productType: 2, refundType: 1,
  });
  assert.equal(earlyVoidRes.status, 200);
  assert.equal((await earlyVoidRes.json()).data.pendingSettlementRecorded, true);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders WHERE id = 'GPA.W14.EARLY'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.EARLY'").get().c, 0);
  const tomb = sqlite.prepare("SELECT status_to, payload_json FROM premium_payment_events WHERE provider_event_id = 'msg-w14-early-1'").get();
  assert.equal(tomb.status_to, "REFUND_PENDING_SETTLEMENT");
  assert.ok(!tomb.payload_json.includes(earlyTok));
  assert.equal(JSON.parse(tomb.payload_json).purchaseTokenHash, earlyTokHash);

  // 3 & 4. Duplicate same messageId and different messageId for same refund are harmless & idempotent
  const dupSame = await sendVoid("msg-w14-early-1", {
    purchaseToken: earlyTok, orderId: "GPA.W14.EARLY", productType: 2, refundType: 1,
  });
  assert.equal(dupSame.status, 200);
  assert.equal((await dupSame.json()).deduplicated, true);
  const dupDiff = await sendVoid("msg-w14-early-2", {
    purchaseToken: earlyTok, orderId: "GPA.W14.EARLY", productType: 2, refundType: 1,
  });
  assert.equal(dupDiff.status, 200);
  assert.equal((await dupDiff.json()).deduplicated, true);

  // 2. Delayed verification after refund-before-settlement returns 409 ORDER_REFUNDED with zero grant & zero ack
  mockOrderId = "GPA.W14.EARLY";
  const delayedVerify = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_exam_upsc_30d", purchaseToken: earlyTok }),
  });
  assert.equal(delayedVerify.status, 409);
  assert.equal((await delayedVerify.json()).code, "ORDER_REFUNDED");
  assert.equal(ackCount, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.EARLY'").get().c, 0);

  // 5 & 6. Historical renewal refund preserves later renewal AND allows new renewal; unknown explicit order does NOT hit active renewal
  const subTok = "tok-w14-sub-hist";
  const subTokHash = await sha256Hex(subTok);
  await settlePremiumOrder(d1, {
    orderId: "GPA.W14.S0", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.S0",
    purchaseTokenHash: subTokHash, googlePlayProductId: "eve_global_monthly",
    grantSource: "PLAY_BILLING", settledBy: "test", createOrderIfMissing: true,
    overrideExpiresAt: now + 30 * 86_400_000, now: now - 100,
  });
  await settlePremiumOrder(d1, {
    orderId: "GPA.W14.S1", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.S1",
    purchaseTokenHash: subTokHash, settlementPurchaseTokenHash: "", isSubscriptionRenewal: true,
    googlePlayProductId: "eve_global_monthly", grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, overrideExpiresAt: now + 60 * 86_400_000, now: now - 50,
  });

  // Refund ONLY historical S0 -> S1 stays ACTIVE
  const histRefund = await sendVoid("msg-w14-hist-s0", {
    purchaseToken: subTok, orderId: "GPA.W14.S0", productType: 1, refundType: 1,
  });
  assert.equal(histRefund.status, 200);
  assert.equal((await histRefund.json()).data.revoked, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S0'").get().status, "REFUNDED");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S1'").get().status, "ACTIVE");
  assert.equal(await isUserPremium(d1, "stu-1"), true);

  // Explicit unknown order sharing S1's token must NOT revoke S1
  const unknownOrderRefund = await sendVoid("msg-w14-unknown-ord", {
    purchaseToken: subTok, orderId: "GPA.W14.UNKNOWN", productType: 1, refundType: 1,
  });
  assert.equal(unknownOrderRefund.status, 200);
  assert.equal((await unknownOrderRefund.json()).data.pendingSettlementRecorded, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S1'").get().status, "ACTIVE");

  // Legitimate separate renewal S2 on the same token succeeds even though S0 was refunded!
  mockOrderId = "GPA.W14.S2";
  mockExpiry = now + 90 * 86_400_000;
  mockKind = "subscription";
  mockSubState = "SUBSCRIPTION_STATE_ACTIVE";
  const s2Verify = await req("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_global_monthly", purchaseToken: subTok, kind: "subscription" }),
  });
  assert.equal(s2Verify.status, 200);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S2'").get().status, "ACTIVE");

  // 7. Inconsistent order ID and purchase token fails closed with 409 REFUND_IDENTITY_MISMATCH
  const mismatchRefund = await sendVoid("msg-w14-mismatch", {
    purchaseToken: "completely-different-token", orderId: "GPA.W14.S1", productType: 1, refundType: 1,
  });
  assert.equal(mismatchRefund.status, 409);
  assert.equal((await mismatchRefund.json()).code, "REFUND_IDENTITY_MISMATCH");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S1'").get().status, "ACTIVE");

  // 17. Partial refund (refundType = 2) records evidence without revoking full access or storing raw token
  const partialRes = await sendVoid("msg-w14-partial", {
    purchaseToken: subTok, orderId: "GPA.W14.S2", productType: 2, refundType: 2,
  });
  assert.equal(partialRes.status, 200);
  const partialJson = await partialRes.json();
  assert.equal(partialJson.data.partialRefund, true);
  assert.equal(partialJson.data.revoked, false);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.S2'").get().status, "ACTIVE");
  const partialEvent = sqlite.prepare("SELECT status_to, payload_json FROM premium_payment_events WHERE provider_event_id = 'msg-w14-partial'").get();
  assert.equal(partialEvent.status_to, "PARTIAL_REFUND_RECORDED");
  assert.ok(!partialEvent.payload_json.includes(subTok));

  // 8. Refund racing between pre-check read and settlement db.batch -> mutation-boundary guard writes ZERO rows
  let injectedRefund = false;
  const racingD1 = {
    ...d1,
    async batch(statements) {
      if (!injectedRefund) {
        injectedRefund = true;
        await revokeOrderGrant(
          d1,
          { orderId: "GPA.W14.RACE_SETTLE", purchaseTokenHash: await sha256Hex("tok-w14-race-settle") },
          "Concurrent refund before batch",
          "play_rtdn",
          { persistIfMissing: true, provider: "PLAY_BILLING", providerEventId: "msg-w14-race-settle", now }
        );
      }
      return d1.batch(statements);
    },
  };
  const raceSettleRes = await settlePremiumOrder(racingD1, {
    orderId: "GPA.W14.RACE_SETTLE", userId: "stu-2", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.RACE_SETTLE",
    purchaseTokenHash: await sha256Hex("tok-w14-race-settle"), grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, now,
  });
  assert.equal(raceSettleRes.settled, false);
  assert.equal(raceSettleRes.code, "ORDER_REFUNDED");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_settlements WHERE order_id = 'GPA.W14.RACE_SETTLE'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_orders WHERE id = 'GPA.W14.RACE_SETTLE'").get().c, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.RACE_SETTLE'").get().c, 0);

  // 9. Refund racing between read and recovery reconciliation -> terminal REFUNDED never overwritten
  const recTokHash = await sha256Hex("tok-w14-race-rec");
  await settlePremiumOrder(d1, {
    orderId: "GPA.W14.RACE_REC", userId: "stu-2", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.RACE_REC",
    purchaseTokenHash: recTokHash, grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, overrideExpiresAt: now + 30 * 86_400_000, now,
  });
  await d1.prepare("UPDATE premium_entitlement_grants SET status = 'REVOKED' WHERE order_id = 'GPA.W14.RACE_REC'").run();
  let injectedRecRefund = false;
  const { reconcileSubscriptionGrantsByToken } = await import("../src/services/premiumSettlement.ts");
  const racingRecD1 = {
    ...d1,
    async batch(statements) {
      if (!injectedRecRefund) {
        injectedRecRefund = true;
        await revokeOrderGrant(d1, { orderId: "GPA.W14.RACE_REC", purchaseTokenHash: recTokHash }, "Refund wins race", "play_rtdn", {
          provider: "PLAY_BILLING", providerEventId: "msg-w14-rec-refund", now: now + 5,
        });
      }
      return d1.batch(statements);
    },
  };
  const recRaceRes = await reconcileSubscriptionGrantsByToken(racingRecD1, {
    userId: "stu-2", purchaseTokenHash: recTokHash, orderId: "GPA.W14.RACE_REC",
    targetStatus: "ACTIVE", eventStatusTo: "RECOVERED", eventType: "RTDN_SUB_1",
    providerEventId: "msg-w14-rec-win", reason: "Recovery attempt", actor: "play_rtdn",
    expiryTimeMillis: now + 60 * 86_400_000, now: now + 6,
  });
  assert.equal(recRaceRes.skippedDueToRefund, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.W14.RACE_REC'").get().status, "REFUNDED");

  // 12, 13, 14 & 15. Independent lifetime + timed + exam grants preserve own duration & lifetime flag
  const lifeSettle = await settlePremiumOrder(d1, {
    orderId: "ORD_W14_LIFE", userId: "stu-2", planId: "admin_grant", planName: "Lifetime Global",
    scopeType: "GLOBAL", durationDays: 0, isLifetime: true, amount: 0, amountPaise: 0,
    paymentMethod: "admin_grant", provider: "ADMIN_GRANT", settlementPaymentId: "",
    grantSource: "ADMIN_GRANTED", settledBy: OWNER_EMAIL, createOrderIfMissing: true, now,
  });
  assert.equal(lifeSettle.settled, true);
  const timedSettle = await settlePremiumOrder(d1, {
    orderId: "ORD_W14_TIMED", userId: "stu-2", planId: "plan_global_30", planName: "Global 30d",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.TIMED",
    purchaseTokenHash: await sha256Hex("tok-w14-timed"), grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, now,
  });
  assert.equal(timedSettle.grant.isLifetime, false, "Timed purchase must NEVER inherit lifetime flag");
  assert.equal(timedSettle.grant.expiresAt, now + 30 * 86_400_000);
  await settlePremiumOrder(d1, {
    orderId: "ORD_W14_EXAM", userId: "stu-2", planId: "plan_ssc_30", planName: "SSC Pass",
    scopeType: "EXAM", scopeExamId: "exam_ssc", durationDays: 30, isLifetime: false, amount: 49, amountPaise: 4900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.W14.EXAM",
    purchaseTokenHash: await sha256Hex("tok-w14-exam"), grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, now,
  });

  // Refund lifetime -> timed global grant and exam grant remain ACTIVE with real expiry
  await revokeOrderGrant(d1, { orderId: "ORD_W14_LIFE" }, "Refund lifetime", OWNER_EMAIL, { now });
  assert.equal(await isUserPremium(d1, "stu-2"), true);
  const derivedAfterLifeRefund = sqlite.prepare("SELECT is_lifetime, expires_at, status FROM premium_entitlements WHERE user_id = 'stu-2'").get();
  assert.equal(derivedAfterLifeRefund.status, "ACTIVE");
  assert.equal(derivedAfterLifeRefund.is_lifetime, 0);
  assert.equal(derivedAfterLifeRefund.expires_at, now + 30 * 86_400_000);
  assert.equal((await getPremiumAccess(d1, "stu-2", "exam_ssc", "attempt", { now })).hasAccess, true);

  // Restore fresh lifetime on stu-2, refund timed -> lifetime stays ACTIVE
  await settlePremiumOrder(d1, {
    orderId: "ORD_W14_LIFE2", userId: "stu-2", planId: "admin_grant", planName: "Lifetime Global 2",
    scopeType: "GLOBAL", durationDays: 0, isLifetime: true, amount: 0, amountPaise: 0,
    paymentMethod: "admin_grant", provider: "ADMIN_GRANT", settlementPaymentId: "",
    grantSource: "ADMIN_GRANTED", settledBy: OWNER_EMAIL, createOrderIfMissing: true, now,
  });
  await revokeOrderGrant(d1, { orderId: "ORD_W14_TIMED" }, "Refund timed", "play_rtdn", { now });
  assert.equal(await isUserPremium(d1, "stu-2"), true);
  assert.equal(sqlite.prepare("SELECT is_lifetime, status FROM premium_entitlements WHERE user_id = 'stu-2'").get().is_lifetime, 1);

  // Refund exam -> global lifetime stays ACTIVE
  await revokeOrderGrant(d1, { orderId: "ORD_W14_EXAM" }, "Refund exam", "play_rtdn", { now: now + 30 });
  assert.equal((await getPremiumAccess(d1, "stu-2", "exam_ssc", "attempt", { now })).hasAccess, true); // Covered by global lifetime
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'ORD_W14_EXAM'").get().status, "REFUNDED");

  // 16. Legacy order replaced before mutation -> exact payment_order_id guard preserves replacement
  sqlite.prepare("DELETE FROM premium_entitlement_grants WHERE user_id = 'stu-2'").run();
  sqlite.prepare(
    `INSERT INTO premium_orders (id, user_id, plan_name, amount, payment_method, status, created_at, expires_at)
     VALUES ('ORD_LEG_OLD', 'stu-2', 'Legacy Old', 99, 'upi', 'SUCCESS', ?, ?)`
  ).run(now, now + 86_400_000);
  sqlite.prepare(
    `INSERT OR REPLACE INTO premium_entitlements (
       user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
       activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
     ) VALUES ('stu-2', 'default', 'Legacy Old', 'ORD_LEG_OLD', 'PAY_OLD', ?, ?, 0, 'ACTIVE', 'PAYMENT', ?, ?)`
  ).run(now, now + 86_400_000, now, now);

  let swappedLegacy = false;
  const racingLegacyD1 = {
    ...d1,
    async batch(statements) {
      if (!swappedLegacy) {
        swappedLegacy = true;
        sqlite.prepare("UPDATE premium_entitlements SET payment_order_id = 'ORD_LEG_NEW', plan_name = 'Replacement' WHERE user_id = 'stu-2'").run();
      }
      return d1.batch(statements);
    },
  };
  await revokeOrderGrant(racingLegacyD1, { orderId: "ORD_LEG_OLD" }, "Late refund of old legacy order", "legacy_webhook", { now: now + 50 });
  const legAfter = sqlite.prepare("SELECT payment_order_id, status FROM premium_entitlements WHERE user_id = 'stu-2'").get();
  assert.equal(legAfter.payment_order_id, "ORD_LEG_NEW");
  assert.equal(legAfter.status, "ACTIVE", "Replacement legacy order must NOT be revoked");
});

test("W1.4 closure: inverse refund-vs-settlement race, read skew, terminal RTDN_SUB_12 boundary guards, ambiguous token-only refund & exact-order ack verification", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  seedCoreFixtures(sqlite);

  const now = Date.now();
  let ackCount = 0;
  let mockOrderId = "GPA.CL.ACK1";
  let mockSubExpiry = now + 30 * 86_400_000;
  const fakeProvider = {
    name: "PLAY_BILLING",
    isConfigured: () => true,
    async verifyPurchase(_env, params) {
      return {
        valid: true,
        kind: params.kind || "product",
        packageName: PLAY_PACKAGE,
        productId: params.productId,
        basePlanId: params.kind === "subscription" ? "monthly-base" : undefined,
        orderId: mockOrderId,
        orderIdSource: "line_item",
        purchaseState: "PURCHASED",
        acknowledgementState: "UNACKNOWLEDGED",
        obfuscatedExternalAccountId: "stu-1",
        expiryTimeMillis: params.kind === "subscription" ? mockSubExpiry : null,
        rawState: params.kind === "subscription" ? "SUBSCRIPTION_STATE_ACTIVE" : "0",
      };
    },
    async acknowledgePurchase() {
      ackCount++;
      return { acknowledged: true };
    },
  };

  const userRef = { current: { uid: "stu-1", email: "stu1@eve.app", displayName: "Aarav", isAdmin: false } };
  const req = makeApp(d1, userRef, {}, { playProvider: fakeProvider });
  const sendVoid = (msgId, payload) =>
    req(`/api/premium/play/rtdn?token=${RTDN_TOKEN}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: buildVoidedRtdnBody(msgId, payload),
    });

  // R1a: Inverse race — refund reads missing order/grant, concurrent settlement commits, refund writes tombstone
  const invTok = "tok-cl-inverse-1";
  const invTokHash = await sha256Hex(invTok);
  let invInjected = false;
  const invD1 = {
    ...d1,
    prepare(sql) {
      const stmt = d1.prepare(sql);
      const wrap = (bound) => ({
        bind(...args) { return wrap(bound.bind(...args)); },
        execute() { return bound.execute(); },
        async first() { return bound.first(); },
        async all() { return bound.all(); },
        async run() {
          if (!invInjected && sql.includes("REFUND_PENDING_SETTLEMENT")) {
            invInjected = true;
            await settlePremiumOrder(d1, {
              orderId: "GPA.CL.INV1", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
              scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
              paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.INV1",
              purchaseTokenHash: invTokHash, googlePlayProductId: "eve_global_monthly",
              grantSource: "PLAY_BILLING", settledBy: "play_verify", createOrderIfMissing: true,
              overrideExpiresAt: now + 30 * 86_400_000, now: now - 10,
            });
          }
          return bound.run();
        },
      });
      return wrap(stmt);
    },
    async batch(stmts) { return d1.batch(stmts); },
  };
  const invRes = await revokeOrderGrant(
    invD1,
    { orderId: "GPA.CL.INV1", purchaseTokenHash: invTokHash },
    "Inverse race full refund",
    "play_rtdn",
    { persistIfMissing: true, provider: "PLAY_BILLING", providerEventId: "msg-cl-inv1", now }
  );
  assert.equal(invInjected, true);
  assert.equal(invRes.revoked, true, "Inverse-race full refund must revoke the newly settled order/grant");
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.CL.INV1'").get().status, "REFUNDED");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.INV1'").get().status, "REFUNDED");
  assert.equal(await isUserPremium(d1, "stu-1"), false);

  // R1b: Settlement occurs strictly between grantRow read and orderRow read
  const skewTok = "tok-cl-skew-1";
  const skewTokHash = await sha256Hex(skewTok);
  let skewInjected = false;
  const skewD1 = {
    ...d1,
    prepare(sql) {
      const stmt = d1.prepare(sql);
      const wrap = (bound) => ({
        bind(...args) { return wrap(bound.bind(...args)); },
        execute() { return bound.execute(); },
        async run() { return bound.run(); },
        async all() { return bound.all(); },
        async first() {
          if (!skewInjected && sql.includes("FROM premium_orders WHERE id = ?")) {
            skewInjected = true;
            await settlePremiumOrder(d1, {
              orderId: "GPA.CL.SKEW1", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
              scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
              paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.SKEW1",
              purchaseTokenHash: skewTokHash, googlePlayProductId: "eve_global_monthly",
              grantSource: "PLAY_BILLING", settledBy: "play_verify", createOrderIfMissing: true,
              overrideExpiresAt: now + 30 * 86_400_000, now: now - 10,
            });
          }
          return bound.first();
        },
      });
      return wrap(stmt);
    },
    async batch(stmts) { return d1.batch(stmts); },
  };
  const skewRes = await revokeOrderGrant(
    skewD1,
    { orderId: "GPA.CL.SKEW1", purchaseTokenHash: skewTokHash },
    "Read skew refund",
    "play_rtdn",
    { persistIfMissing: true, provider: "PLAY_BILLING", providerEventId: "msg-cl-skew1", now }
  );
  assert.equal(skewInjected, true);
  assert.equal(skewRes.revoked, true);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.CL.SKEW1'").get().status, "REFUNDED");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.SKEW1'").get().status, "REFUNDED");
  assert.equal(await isUserPremium(d1, "stu-1"), false);

  // R1c: Duplicate replay of an inconsistent existing pending refund tombstone reconciles stranded active order
  const healTok = "tok-cl-heal-1";
  const healTokHash = await sha256Hex(healTok);
  sqlite.prepare(
    `INSERT INTO premium_payment_events (id, order_id, provider, provider_event_id, event_type, status_from, status_to, payload_json, created_at)
     VALUES ('PEV_HEAL_1', 'GPA.CL.HEAL1', 'PLAY_BILLING', 'msg-cl-heal-dup', 'RTDN_VOIDED_PURCHASE', 'MISSING', 'REFUND_PENDING_SETTLEMENT', ?, ?)`
  ).run(JSON.stringify({ orderId: "GPA.CL.HEAL1", purchaseTokenHash: healTokHash, refundType: 1 }), now);
  sqlite.prepare(
    `INSERT INTO premium_orders (id, user_id, plan_id, plan_name, amount, currency, duration_days, is_lifetime, payment_method, status, created_at, expires_at, purchase_token_hash)
     VALUES ('GPA.CL.HEAL1', 'stu-1', 'plan_global_30', 'Global Monthly', 99, 'INR', 30, 0, 'play_billing', 'SUCCESS', ?, ?, ?)`
  ).run(now - 10, now + 30 * 86_400_000, healTokHash);
  sqlite.prepare(
    `INSERT INTO premium_entitlement_grants (id, user_id, plan_id, plan_name, scope_type, scope_exam_id, starts_at, expires_at, is_lifetime, status, source, order_id, purchase_token_hash, created_at, updated_at)
     VALUES ('GR_HEAL_1', 'stu-1', 'plan_global_30', 'Global Monthly', 'GLOBAL', '', ?, ?, 0, 'ACTIVE', 'PLAY_BILLING', 'GPA.CL.HEAL1', ?, ?, ?)`
  ).run(now - 10, now + 30 * 86_400_000, healTokHash, now - 10, now - 10);

  const healRes = await sendVoid("msg-cl-heal-dup", {
    purchaseToken: healTok, orderId: "GPA.CL.HEAL1", productType: 1, refundType: 1,
  });
  assert.equal(healRes.status, 200);
  assert.equal(sqlite.prepare("SELECT status FROM premium_orders WHERE id = 'GPA.CL.HEAL1'").get().status, "REFUNDED");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.HEAL1'").get().status, "REFUNDED");
  assert.equal(await isUserPremium(d1, "stu-1"), false);

  // R2a: Terminal RTDN_SUB_12 committed between pre-check and renewal settlement batch -> ZERO rows written
  const sub12Tok = "tok-cl-sub12";
  const sub12TokHash = await sha256Hex(sub12Tok);
  await settlePremiumOrder(d1, {
    orderId: "GPA.CL.SUB12.0", userId: "stu-2", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.SUB12.0",
    purchaseTokenHash: sub12TokHash, googlePlayProductId: "eve_global_monthly",
    grantSource: "PLAY_BILLING", settledBy: "test", createOrderIfMissing: true,
    overrideExpiresAt: now + 30 * 86_400_000, now: now - 20,
  });
  let sub12Injected = false;
  const sub12RaceD1 = {
    ...d1,
    async batch(statements) {
      if (!sub12Injected) {
        sub12Injected = true;
        sqlite.prepare(
          `INSERT INTO premium_payment_events (id, order_id, provider, provider_event_id, event_type, status_from, status_to, payload_json, created_at)
           VALUES ('PEV_SUB12_RACE', 'GPA.CL.SUB12.0', 'PLAY_BILLING', 'msg-cl-sub12-term', 'RTDN_SUB_12', 'ACTIVE', 'REFUNDED', ?, ?)`
        ).run(JSON.stringify({ orderId: "GPA.CL.SUB12.0", purchaseTokenHash: sub12TokHash }), now);
      }
      return d1.batch(statements);
    },
  };
  const sub12Renewal = await settlePremiumOrder(sub12RaceD1, {
    orderId: "GPA.CL.SUB12.1", userId: "stu-2", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.SUB12.1",
    purchaseTokenHash: sub12TokHash, settlementPurchaseTokenHash: "", isSubscriptionRenewal: true,
    googlePlayProductId: "eve_global_monthly", grantSource: "PLAY_BILLING", settledBy: "play_rtdn",
    createOrderIfMissing: true, overrideExpiresAt: now + 60 * 86_400_000, now,
  });
  assert.equal(sub12Renewal.settled, false);
  assert.equal(sub12Renewal.code, "ORDER_REFUNDED");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.SUB12.1'").get().c, 0);

  // R2b: Terminal RTDN_SUB_12 committed before recovery reconciliation mutation -> skipped, stays REVOKED/REFUNDED, derived cache stays non-ACTIVE
  await d1.prepare("UPDATE premium_entitlement_grants SET status = 'REVOKED' WHERE order_id = 'GPA.CL.SUB12.0'").run();
  await d1.prepare("UPDATE premium_entitlements SET status = 'REVOKED' WHERE user_id = 'stu-2'").run();
  const { reconcileSubscriptionGrantsByToken } = await import("../src/services/premiumSettlement.ts");
  const sub12Rec = await reconcileSubscriptionGrantsByToken(d1, {
    userId: "stu-2", purchaseTokenHash: sub12TokHash, orderId: "GPA.CL.SUB12.0",
    targetStatus: "ACTIVE", eventStatusTo: "RECOVERED", eventType: "RTDN_SUB_1",
    providerEventId: "msg-cl-sub12-rec-blocked", reason: "Recovery after sub12", actor: "play_rtdn",
    expiryTimeMillis: now + 60 * 86_400_000, now,
  });
  assert.equal(sub12Rec.skippedDueToRefund, true);
  assert.notEqual(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.SUB12.0'").get().status, "ACTIVE");
  assert.notEqual(sqlite.prepare("SELECT status FROM premium_entitlements WHERE user_id = 'stu-2'").get().status, "ACTIVE");
  assert.equal(await isUserPremium(d1, "stu-2"), false);

  // R3b: Ambiguous token-only refund across multiple renewal orders fails closed (409 REFUND_AMBIGUOUS)
  const multiTok = "tok-cl-multi";
  const multiTokHash = await sha256Hex(multiTok);
  await settlePremiumOrder(d1, {
    orderId: "GPA.CL.M0", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.M0",
    purchaseTokenHash: multiTokHash, googlePlayProductId: "eve_global_monthly",
    grantSource: "PLAY_BILLING", settledBy: "test", createOrderIfMissing: true,
    overrideExpiresAt: now + 30 * 86_400_000, now: now - 30,
  });
  await settlePremiumOrder(d1, {
    orderId: "GPA.CL.M1", userId: "stu-1", planId: "plan_global_30", planName: "Global Monthly",
    scopeType: "GLOBAL", durationDays: 30, isLifetime: false, amount: 99, amountPaise: 9900,
    paymentMethod: "play_billing", provider: "PLAY_BILLING", providerPaymentId: "GPA.CL.M1",
    purchaseTokenHash: multiTokHash, settlementPurchaseTokenHash: "", isSubscriptionRenewal: true,
    googlePlayProductId: "eve_global_monthly", grantSource: "PLAY_BILLING", settledBy: "test",
    createOrderIfMissing: true, overrideExpiresAt: now + 60 * 86_400_000, now: now - 20,
  });
  const ambigRes = await sendVoid("msg-cl-ambig-tok", { purchaseToken: multiTok, productType: 1, refundType: 1 });
  assert.equal(ambigRes.status, 409);
  assert.equal((await ambigRes.json()).code, "REFUND_AMBIGUOUS");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.M0'").get().status, "ACTIVE");
  assert.equal(sqlite.prepare("SELECT status FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.M1'").get().status, "ACTIVE");

  // R3a: Exact-order verification before acknowledgement refuses to substitute another order sharing the token
  mockOrderId = "GPA.CL.M_ACK_MISSING";
  mockSubExpiry = now + 90 * 86_400_000;
  ackCount = 0;
  const ackApp = makeApp(
    {
      ...d1,
      async batch(stmts) {
        const res = await d1.batch(stmts);
        // Simulate missing target order grant row immediately before ack verification while M1 shares the token
        sqlite.prepare("DELETE FROM premium_entitlement_grants WHERE order_id = 'GPA.CL.M_ACK_MISSING'").run();
        return res;
      },
    },
    userRef,
    {},
    { playProvider: fakeProvider }
  );
  const ackGuardRes = await ackApp("/api/premium/play/verify", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "eve_global_monthly", purchaseToken: multiTok, kind: "subscription" }),
  });
  assert.equal(ackGuardRes.status, 500);
  assert.equal((await ackGuardRes.json()).code, "SETTLEMENT_VERIFICATION_FAILED");
  assert.equal(ackCount, 0, "Must never acknowledge using a different order sharing the purchase token");
});

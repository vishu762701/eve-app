import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { appContentRoutes, renderLegalHtmlResponse } from "../src/routes/appContent.ts";
import { enforceStudentMaintenanceMode, isStudentMaintenanceGuardedPath } from "../src/middleware/authMiddleware.ts";
import { readAppConfig, toPublicAppConfig } from "../src/util/appConfig.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function makeAuthedAdminApp(d1, sqlite, email = "pronlike9@gmail.com", isAdmin = true) {
  if (isAdmin) {
    sqlite.prepare("INSERT OR IGNORE INTO admins(email, created_at) VALUES (?, 1)").run(email);
  }
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      OWNER_EMAILS: "pronlike9@gmail.com",
      FIREBASE_PROJECT_ID: "test-project",
    };
    c.set("user", { uid: "u-actor", email, isAdmin, emailVerified: true });
    await next();
  });
  app.route("/api/admin", adminRoutes);
  app.route("/api/app-content", appContentRoutes);
  return app;
}

test("Batch 1: Config defaults to Draft, separates public vs admin config, and validates updates/AI/Telegram", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const initial = await readAppConfig(d1);
  assert.equal(initial.defaultPublishMode, "draft");
  const publicInitial = toPublicAppConfig(initial);
  assert.equal("aiProvider" in publicInitial, false);
  assert.equal("aiThinkingLevel" in publicInitial, false);
  assert.equal("aiTimeoutMs" in publicInitial, false);
  assert.equal("updatedBy" in publicInitial, false);

  const ownerApp = makeAuthedAdminApp(d1, sqlite, "pronlike9@gmail.com", true);

  // Reject global 'paused'
  let res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ defaultPublishMode: "paused" }),
  });
  assert.equal(res.status, 400);

  // Reject > 200 char maintenance message
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenanceMessage: "a".repeat(201) }),
  });
  assert.equal(res.status, 400);

  // Reject minSupportedVersionCode > latestVersionCode
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ minimum_supported_version_code: 20, latest_version_code: 15 }),
  });
  assert.equal(res.status, 400);

  // Reject non-HTTPS updateUrl
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ updateUrl: "http://example.com/apk" }),
  });
  assert.equal(res.status, 400);

  // Reject invalid Telegram username (too short or starts with digit)
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ officialTelegramChannelUsername: "1baduser" }),
  });
  assert.equal(res.status, 400);

  // Reject non-Gemini AI provider and non-gemini-* model override
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ aiProvider: "groq" }),
  });
  assert.equal(res.status, 400);

  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ aiModel: "gpt-4o-mini" }),
  });
  assert.equal(res.status, 400);
  const badModelJson = await res.json();
  assert.equal(badModelJson.error, "Gemini model IDs must start with 'gemini-'.");

  // Valid update with @-prefixed Telegram username, ETA, bannerType, version codes, Gemini AI config
  res = await ownerApp.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      maintenanceMode: true,
      maintenanceMessage: "Upgrading mock engine",
      maintenanceEta: "Back by 9:00 PM IST",
      maintenanceBannerType: "warning",
      maintenanceAdminBypass: true,
      minimum_supported_version_code: 10,
      latest_version_code: 14,
      updateUrl: "https://eve.example.com/update",
      updateMessage: "Bug fixes and faster tests",
      defaultPublishMode: "live",
      officialTelegramChannelUsername: "@eve_announcements",
      officialTelegramSupportUsername: "@eve_support_desk",
      aiProvider: "gemini",
      aiModel: "gemini-3.8-flash",
      aiThinkingLevel: "high",
      aiTimeoutMs: 20000,
    }),
  });
  assert.equal(res.status, 200);

  // GET /api/admin/app-config exposes full config + secrets booleans + audit metadata
  const adminCfgRes = await ownerApp.request("http://localhost/api/admin/app-config");
  assert.equal(adminCfgRes.status, 200);
  const adminCfg = (await adminCfgRes.json()).data;
  assert.equal(adminCfg.officialTelegramChannelUsername, "@eve_announcements");
  assert.equal(adminCfg.officialTelegramSupportUsername, "@eve_support_desk");
  assert.equal(adminCfg.latestVersionCode, 14);
  assert.equal(adminCfg.minSupportedVersionCode, 10);
  assert.equal(adminCfg.maintenanceEta, "Back by 9:00 PM IST");
  assert.equal(adminCfg.maintenanceBannerType, "warning");
  assert.equal(adminCfg.aiProvider, "gemini");
  assert.equal(adminCfg.aiModel, "gemini-3.8-flash");
  assert.equal(adminCfg.aiThinkingLevel, "high");
  assert.equal(adminCfg.aiTimeoutMs, 20000);
  assert.equal(typeof adminCfg.configuredSecrets.gemini, "boolean");

  // Public projection strips AI & audit fields
  const fresh = await readAppConfig(d1);
  const pub = toPublicAppConfig(fresh);
  assert.equal(pub.maintenanceMode, true);
  assert.equal(pub.maintenanceEta, "Back by 9:00 PM IST");
  assert.equal("aiProvider" in pub, false);
  assert.equal("aiThinkingLevel" in pub, false);
  assert.equal("configuredSecrets" in pub, false);

  // Maintenance middleware blocks student sync & attempts with MAINTENANCE_ACTIVE, allows admin bypass
  assert.equal(isStudentMaintenanceGuardedPath("/api/users/sync"), true);
  const blockApp = new Hono();
  blockApp.use("*", async (c, next) => {
    c.env = { DB: d1 };
    const u = { uid: "stu-1", email: "stu@test.com", displayName: "Stu", isAdmin: false };
    const blocked = await enforceStudentMaintenanceMode(c, u, "/api/users/sync");
    if (blocked) return blocked;
    return c.json({ success: true });
  });
  const blockedRes = await blockApp.request("http://localhost/api/users/sync", { method: "POST" });
  assert.equal(blockedRes.status, 503);
  const blockedBody = await blockedRes.json();
  assert.equal(blockedBody.code, "MAINTENANCE_ACTIVE");
  assert.equal(blockedBody.eta, "Back by 9:00 PM IST");
  assert.equal(blockedBody.bannerType, "warning");
});

test("Batch 1: Public legal HTML endpoints escape HTML and serve about, privacy, and terms", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const ownerApp = makeAuthedAdminApp(d1, sqlite, "pronlike9@gmail.com", true);

  const putRes = await ownerApp.request("http://localhost/api/app-content/privacy", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      title: "EVE Privacy Policy",
      body: "We respect <script>alert(1)</script> privacy.",
    }),
  });
  assert.equal(putRes.status, 200);

  const res = await renderLegalHtmlResponse(d1, "privacy");
  assert.equal(res.status, 200);
  const html = res.html;
  assert.match(html, /EVE Privacy Policy/);
  assert.equal(html.includes("<script>alert(1)</script>"), false);
  assert.match(html, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/);

  const aboutRes = await renderLegalHtmlResponse(d1, "about");
  assert.equal(aboutRes.status, 200);
  const notFoundRes = await renderLegalHtmlResponse(d1, "unknown_page");
  assert.equal(notFoundRes.status, 404);
});

test("Batch 1: Premium validation, Reset Demo Plan, Clear Test Orders, and Idempotent Extend", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  sqlite.exec("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('stu-1', 'stu@eve.app', 'Riya', 1000, 2000)");
  const ownerApp = makeAuthedAdminApp(d1, sqlite, "pronlike9@gmail.com", true);

  // Reject bad UPI VPA and placeholder text
  let res = await ownerApp.request("http://localhost/api/admin/premium/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      isEnabled: true,
      planName: "Eve Premium",
      priceInr: 199,
      currency: "INR",
      durationDays: 30,
      isLifetime: false,
      description: "Valid description",
      benefits: [],
      qrEnabled: true,
      upiEnabled: true,
      sessionExpiryMinutes: 10,
      merchantVpa: "not-a-valid-vpa",
      merchantName: "Eve",
    }),
  });
  assert.equal(res.status, 400);
  assert.equal((await res.json()).code, "INVALID_UPI_VPA");

  res = await ownerApp.request("http://localhost/api/admin/premium/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      isEnabled: true,
      planName: "Lorem ipsum plan",
      priceInr: 199,
      currency: "INR",
      durationDays: 30,
      isLifetime: false,
      description: "Valid description",
      benefits: [],
      qrEnabled: true,
      upiEnabled: true,
      sessionExpiryMinutes: 10,
      merchantVpa: "eve@upi",
      merchantName: "Eve",
    }),
  });
  assert.equal(res.status, 400);
  assert.equal((await res.json()).code, "BLOCKED_PLACEHOLDER_TEXT");

  // Reset Demo Plan resets to neutral Eve Premium with empty benefits + audit log
  const resetRes = await ownerApp.request("http://localhost/api/admin/premium/demo/reset", { method: "POST" });
  assert.equal(resetRes.status, 200);
  const resetData = (await resetRes.json()).data;
  assert.equal(resetData.planName, "Eve Premium");
  assert.deepEqual(resetData.benefits, []);

  // Seed paid + sandbox orders; clear-test removes only sandbox/incomplete
  sqlite.exec(`
    INSERT INTO premium_orders (id, user_id, user_email, plan_name, amount, payment_method, status, created_at, expires_at, paid_at)
    VALUES ('ORD_PAID', 'stu-1', 'stu@eve.app', 'Eve Premium', 199, 'upi', 'SUCCESS', 1000, 2000, 1500),
           ('SANDBOX_1', 'stu-1', 'stu@eve.app', 'Eve Premium', 199, 'sandbox', 'PENDING', 1000, 2000, 0)
  `);
  const clearRes = await ownerApp.request("http://localhost/api/admin/premium/orders/clear-test", { method: "POST" });
  assert.equal(clearRes.status, 200);
  assert.equal((await clearRes.json()).data.deletedCount, 1);
  const remainingOrders = sqlite.prepare("SELECT id FROM premium_orders").all();
  assert.equal(remainingOrders.length, 1);
  assert.equal(remainingOrders[0].id, "ORD_PAID");

  // Grant + Idempotent Extend with requestId deduplication
  const grantRes = await ownerApp.request("http://localhost/api/admin/premium/users/grant", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ userId: "stu-1", planName: "Eve Premium", durationDays: 30, isLifetime: false }),
  });
  assert.equal(grantRes.status, 200);
  const reqId = "req-extend-123";
  const ext1 = await ownerApp.request("http://localhost/api/admin/premium/users/extend", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ userId: "stu-1", additionalDays: 15, requestId: reqId, reason: "Support extension" }),
  });
  assert.equal(ext1.status, 200);
  const body1 = await ext1.json();
  assert.equal(body1.data.deduplicated, false);

  const ext2 = await ownerApp.request("http://localhost/api/admin/premium/users/extend", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ userId: "stu-1", additionalDays: 15, requestId: reqId, reason: "Support extension" }),
  });
  assert.equal(ext2.status, 200);
  const body2 = await ext2.json();
  assert.equal(body2.data.deduplicated, true);
  assert.equal(body2.data.expiresAt, body1.data.expiresAt);
});

test("Batch 1: Students filter/sort/audit-actions and Admin directory enrichment work", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  sqlite.exec(`
    INSERT INTO users (id, email, display_name, category, created_at, last_active, disabled)
    VALUES ('u1', 'zara@eve.app', 'Zara', 'SSC', 3000, 1000, 0),
           ('u2', 'amit@eve.app', 'Amit', 'UPSC', 1000, 5000, 0),
           ('owner-u', 'pronlike9@gmail.com', 'Owner Chief', 'General', 500, 9000, 0);
  `);
  const ownerApp = makeAuthedAdminApp(d1, sqlite, "pronlike9@gmail.com", true);

  const sortName = await (await ownerApp.request("http://localhost/api/admin/users?sort=name")).json();
  assert.equal(sortName.data[0].displayName, "Amit");

  const filterCat = await (await ownerApp.request("http://localhost/api/admin/users?category=SSC")).json();
  assert.equal(filterCat.data.length, 1);
  assert.equal(filterCat.data[0].id, "u1");

  const suspendRes = await ownerApp.request("http://localhost/api/admin/users/u1/status", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ disabled: true, reason: "Multiple rule violations" }),
  });
  assert.equal(suspendRes.status, 200);

  const actionsRes = await (await ownerApp.request("http://localhost/api/admin/users/u1/audit-actions")).json();
  assert.equal(actionsRes.data.length, 1);
  assert.match(actionsRes.data[0].description, /Multiple rule violations/);

  const adminsRes = await (await ownerApp.request("http://localhost/api/admin/admins")).json();
  const ownerRow = adminsRes.data.find((a) => a.email.toLowerCase() === "pronlike9@gmail.com");
  assert.ok(ownerRow);
  assert.equal(ownerRow.name, "Owner Chief");
  assert.equal(ownerRow.addedBy, "Built-in owner");
});

import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { authRoutes } from "../src/routes/auth.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { appContentRoutes } from "../src/routes/appContent.ts";
import { premiumRoutes } from "../src/routes/premium.ts";
import { isMaintenanceWindowActive, readAppConfig, toPublicAppConfig } from "../src/util/appConfig.ts";

const TEST_BOT_TOKEN = "123456789:DUAL_SESSION_TEST_BOT_TOKEN_ONLY";

function buildSignedInitData(userId, firstName = "Aarav", username = "aarav_test") {
  const params = new URLSearchParams();
  params.set("auth_date", String(Math.floor(Date.now() / 1000)));
  params.set("user", JSON.stringify({ id: Number(userId), first_name: firstName, ...(username ? { username } : {}) }));
  const sorted = Array.from(params.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([k, v]) => `${k}=${v}`)
    .join("\n");
  const key = crypto.createHmac("sha256", "WebAppData").update(TEST_BOT_TOKEN).digest();
  params.set("hash", crypto.createHmac("sha256", key).update(sorted).digest("hex"));
  return params.toString();
}

function buildApp(d1, user) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      FIREBASE_PROJECT_ID: "test-project",
      OWNER_EMAILS: "pronlike9@gmail.com",
      TELEGRAM_BOT_TOKEN: TEST_BOT_TOKEN,
    };
    if (user) c.set("user", user);
    await next();
  });
  app.get("/api/app-config", async (c) => {
    const config = await readAppConfig(c.env.DB);
    return c.json({ success: true, data: config });
  });
  app.route("/api/users", authRoutes);
  app.route("/api/admin", adminRoutes);
  app.route("/api/app-content", appContentRoutes);
  app.route("/api/premium", premiumRoutes);
  return app;
}

test("POST /api/users/sync persists and returns unified Telegram identity (telegramUserId, phone, username, displayName, bio) when migration is applied", async () => {
  const { d1, sqlite } = isolatedD1();
  const app = buildApp(d1, {
    uid: "stu-tg-1",
    email: "student.tg@example.com",
    displayName: "Aarav",
    isAdmin: false,
    emailVerified: true,
    tokenType: "firebase",
  });

  // Unsigned Firebase-to-Telegram link must be rejected fail-closed.
  const unsignedRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      displayName: "Aarav Sharma",
      telegramUserId: "9996628429",
    }),
  });
  assert.equal(unsignedRes.status, 403);
  assert.equal((await unsignedRes.json()).code, "TELEGRAM_PROOF_REQUIRED");

  const syncRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      displayName: "Aarav Sharma",
      telegramInitData: buildSignedInitData(9996628429, "Aarav Sharma", "aarav_test"),
      telegramUserId: "9996628429",
      username: "@aarav_test",
      phone: "917627018989",
      bio: "UPSC CSE 2027 aspirant",
    }),
  });
  assert.equal(syncRes.status, 200);
  const syncJson = await syncRes.json();
  assert.equal(syncJson.success, true);
  assert.ok(syncJson.data.eveId.startsWith("EV-"));
  assert.equal(syncJson.data.displayName, "Aarav Sharma");
  assert.equal(syncJson.data.telegramUserId, "9996628429");
  assert.equal(syncJson.data.telegramUsername, "aarav_test");
  assert.equal(syncJson.data.username, "aarav_test");
  assert.equal(syncJson.data.phone, "+917627018989");
  assert.equal(syncJson.data.bio, "UPSC CSE 2027 aspirant");

  // Verify lookup indexes created by migration 0038 exist
  const indexRows = sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'users'").all();
  const indexNames = new Set(indexRows.map((r) => r.name));
  assert.equal(indexNames.has("idx_users_phone"), true);
  assert.equal(indexNames.has("idx_users_telegram_user_id"), true);

  // Subsequent sync without telegram fields preserves linked Telegram identity
  const secondRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ displayName: "Aarav Kumar" }),
  });
  assert.equal(secondRes.status, 200);
  const secondJson = await secondRes.json();
  assert.equal(secondJson.data.telegramUserId, "9996628429");
  assert.equal(secondJson.data.telegramUsername, "aarav_test");
  assert.equal(secondJson.data.phone, "+917627018989");
  assert.equal(secondJson.data.bio, "UPSC CSE 2027 aspirant");

  // Invalid telegramUserId or phone is rejected with 400
  const badRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ displayName: "Aarav", telegramUserId: "bad id with spaces!" }),
  });
  assert.equal(badRes.status, 400);

  const badPhoneRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ displayName: "Aarav", phone: "123" }),
  });
  assert.equal(badPhoneRes.status, 400);
});

test("POST /api/users/sync succeeds defensively on legacy users table before migration 0036", async () => {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec(`CREATE TABLE users (
    id TEXT PRIMARY KEY,
    eve_id TEXT,
    email TEXT,
    display_name TEXT,
    created_at INTEGER,
    last_active INTEGER
  )`);
  const d1 = {
    prepare(sql) {
      const make = (values = []) => ({
        bind(...args) { return make(args); },
        async run() {
          const r = sqlite.prepare(sql).run(...values);
          return { meta: { changes: Number(r.changes) } };
        },
        async first() { return sqlite.prepare(sql).get(...values) || null; },
        async all() { return { results: sqlite.prepare(sql).all(...values) }; },
      });
      return make();
    },
  };
  const app = buildApp(d1, {
    uid: "legacy-u1",
    email: "legacy@example.com",
    displayName: "Legacy Student",
    isAdmin: false,
  });
  const res = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      displayName: "Legacy Student",
      telegramUserId: "12345678",
      telegramUsername: "@legacy_tg",
    }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.ok(json.data.eveId.startsWith("EV-"));
  assert.equal(json.data.telegramUserId, undefined);
  sqlite.close();
});

test("PUT /api/admin/config and GET /api/app-config store and sanitize official Telegram usernames (while /api/app-content/app_config stays isolated)", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  const app = buildApp(d1, {
    uid: "owner-1",
    email: "pronlike9@gmail.com",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  const putRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      officialTelegramChannelUsername: "https://t.me/eve_official_updates",
      officialTelegramSupportUsername: "eve_support_desk",
    }),
  });
  assert.equal(putRes.status, 200);
  const putJson = await putRes.json();
  assert.equal(putJson.data.official_telegram_channel_username, "@eve_official_updates");
  assert.equal(putJson.data.official_telegram_support_username, "@eve_support_desk");

  const appContentRes = await app.request("http://localhost/api/app-content/app_config");
  assert.equal(appContentRes.status, 404);

  const appConfigRes = await app.request("http://localhost/api/app-config");
  assert.equal(appConfigRes.status, 200);
  const appConfigJson = await appConfigRes.json();
  assert.equal(appConfigJson.data.officialTelegramChannelUsername, "@eve_official_updates");
  assert.equal(appConfigJson.data.officialTelegramSupportUsername, "@eve_support_desk");

  // Blank clears it cleanly
  const clearRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      officialTelegramChannelUsername: "",
      officialTelegramSupportUsername: "",
    }),
  });
  assert.equal(clearRes.status, 200);
  const clearedCfg = await (await app.request("http://localhost/api/app-config")).json();
  assert.equal(clearedCfg.data.officialTelegramChannelUsername, "");
  assert.equal(clearedCfg.data.officialTelegramSupportUsername, "");

  // Invalid username returns 400
  const invalidRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ officialTelegramChannelUsername: "bad username!" }),
  });
  assert.equal(invalidRes.status, 400);

  // Stale camelCase officialTelegramSupportUsername in D1 must be overwritten cleanly in both cases + response
  sqlite.prepare(
    "INSERT OR REPLACE INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?)"
  ).run(
    JSON.stringify({
      minimum_supported_version_code: 1,
      maintenance_mode: false,
      officialTelegramSupportUsername: "@legacy_support",
      official_telegram_support_username: "@legacy_support",
    }),
    2000,
    "legacy@eve.app"
  );
  const patchSupportRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ officialTelegramSupportUsername: "@Any9ue" }),
  });
  assert.equal(patchSupportRes.status, 200);
  const patchSupportJson = await patchSupportRes.json();
  assert.equal(patchSupportJson.data.officialTelegramSupportUsername, "@Any9ue");
  assert.equal(patchSupportJson.data.official_telegram_support_username, "@Any9ue");
});

test("Maintenance window auto-expires at Date.now() >= maintenanceEndAt and exposes serverTime in public config", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  const app = buildApp(d1, {
    uid: "owner-maint-1",
    email: "pronlike9@gmail.com",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  const endFuture = Date.now() + 120_000;
  const activeCfg = { maintenanceMode: true, maintenanceStartAt: 0, maintenanceEndAt: endFuture };
  assert.equal(isMaintenanceWindowActive(activeCfg, endFuture - 1), true);
  assert.equal(isMaintenanceWindowActive(activeCfg, endFuture), false);
  assert.equal(isMaintenanceWindowActive(activeCfg, endFuture + 1000), false);

  const putActive = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      maintenance_mode: true,
      maintenance_message: "Upgrading D1 shards",
      maintenance_end_at: endFuture,
    }),
  });
  assert.equal(putActive.status, 200);
  const publicActive = toPublicAppConfig(await readAppConfig(d1));
  assert.equal(publicActive.maintenanceMode, true);
  assert.equal(publicActive.maintenanceEndAt, endFuture);
  assert.ok(typeof publicActive.serverTime === "number" && publicActive.serverTime > 0);

  // Backdate maintenanceEndAt to past/now -> public config automatically treats maintenance as ended
  const pastEnd = Date.now() - 1000;
  await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenance_end_at: pastEnd }),
  });
  const publicExpired = toPublicAppConfig(await readAppConfig(d1));
  assert.equal(publicExpired.maintenanceMode, false);
});

test("GET /api/premium/status auto-unlocks EVE Premium for Owner and D1 Admins without fake payment orders", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("subadmin@eve.app", 1000);

  const ownerApp = buildApp(d1, {
    uid: "owner-uid-1",
    email: "pronlike9@gmail.com",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });
  const ownerRes = await ownerApp.request("http://localhost/api/premium/status");
  assert.equal(ownerRes.status, 200);
  const ownerJson = await ownerRes.json();
  assert.equal(ownerJson.data.isPremium, true);
  assert.equal(ownerJson.data.isLifetime, true);
  assert.equal(ownerJson.data.status, "ACTIVE");
  assert.equal(ownerJson.data.planName, "EVE Owner Access");
  assert.equal(ownerJson.data.source, "OWNER");

  const adminApp = buildApp(d1, {
    uid: "admin-uid-2",
    email: "subadmin@eve.app",
    displayName: "Sub Admin",
    isAdmin: true,
    emailVerified: true,
  });
  const adminRes = await adminApp.request("http://localhost/api/premium/status");
  assert.equal(adminRes.status, 200);
  const adminJson = await adminRes.json();
  assert.equal(adminJson.data.isPremium, true);
  assert.equal(adminJson.data.isLifetime, true);
  assert.equal(adminJson.data.planName, "EVE Admin Access");

  const studentApp = buildApp(d1, {
    uid: "student-uid-3",
    email: "student@example.com",
    displayName: "Student",
    isAdmin: false,
    emailVerified: true,
  });
  const studentRes = await studentApp.request("http://localhost/api/premium/status");
  assert.equal(studentRes.status, 200);
  const studentJson = await studentRes.json();
  assert.equal(studentJson.data.isPremium, false);
  assert.equal(studentJson.data.status, "NONE");

  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM premium_orders").get().n, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM premium_entitlements").get().n, 0);
});

test("maintenanceTimerStyle defaults to minimal_bold, validates all 5 curated styles, and round-trips through public /api/app-config", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  const app = buildApp(d1, {
    uid: "owner-timer-1",
    email: "pronlike9@gmail.com",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  const initialPublic = toPublicAppConfig(await readAppConfig(d1));
  assert.equal(initialPublic.maintenanceTimerStyle, "minimal_bold");
  assert.equal(initialPublic.maintenance_timer_style, "minimal_bold");

  for (const style of ["minimal_bold", "digital_units", "split_columns", "compact_inline", "soft_pill"]) {
    const res = await app.request("http://localhost/api/admin/config", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ maintenance_timer_style: style }),
    });
    assert.equal(res.status, 200);
    const putJson = await res.json();
    assert.equal(putJson.data.maintenanceTimerStyle, style);
    assert.equal(putJson.data.maintenance_timer_style, style);

    const pubRes = await app.request("http://localhost/api/app-config");
    assert.equal(pubRes.status, 200);
    const pubJson = await pubRes.json();
    assert.equal(pubJson.data.maintenanceTimerStyle, style);
    assert.equal(pubJson.data.maintenance_timer_style, style);
  }

  const badRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenanceTimerStyle: "rainbow_neon" }),
  });
  assert.equal(badRes.status, 400);
  const badJson = await badRes.json();
  assert.equal(badJson.code, "INVALID_MAINTENANCE_TIMER_STYLE");
});

test("maintenanceAvatarPool validates, deduplicates, stays backward-compatible with legacy single emoji, and round-trips through /api/app-config", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  const app = buildApp(d1, {
    uid: "owner-pool-1",
    email: "pronlike9@gmail.com",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  // Legacy single maintenance_avatar_emoji row with no pool array should expose [emoji] as backward-compatible pool
  const legacySave = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenance_avatar_emoji: "tg_anim:111:ff112233" }),
  });
  assert.equal(legacySave.status, 200);
  const legacyPub = await (await app.request("http://localhost/api/app-config")).json();
  assert.equal(legacyPub.data.maintenanceAvatarEmoji, "tg_anim:111:ff112233");
  assert.deepEqual(legacyPub.data.maintenanceAvatarPool, ["tg_anim:111:ff112233"]);

  // Curated multi-visual pool saves, deduplicates, and syncs maintenanceAvatarEmoji to pool[0]
  const poolInput = [
    "  tg_anim_st:10:20:30:ff112233@pack1  ",
    "tg_anim:555:ff00ff00",
    "tg_anim_st:10:20:30:ff112233@pack1",
    "",
    "🔧",
  ];
  const poolRes = await app.request("http://localhost/api/admin/app-config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenance_avatar_pool: poolInput }),
  });
  assert.equal(poolRes.status, 200);
  const poolJson = await poolRes.json();
  assert.deepEqual(poolJson.data.maintenanceAvatarPool, [
    "tg_anim_st:10:20:30:ff112233@pack1",
    "tg_anim:555:ff00ff00",
    "🔧",
  ]);
  assert.deepEqual(poolJson.data.maintenance_avatar_pool, poolJson.data.maintenanceAvatarPool);
  assert.equal(poolJson.data.maintenanceAvatarEmoji, "tg_anim_st:10:20:30:ff112233@pack1");

  const pubRes = await app.request("http://localhost/api/app-config");
  assert.equal(pubRes.status, 200);
  const pubJson = await pubRes.json();
  assert.deepEqual(pubJson.data.maintenanceAvatarPool, [
    "tg_anim_st:10:20:30:ff112233@pack1",
    "tg_anim:555:ff00ff00",
    "🔧",
  ]);

  // Reject non-array or oversized (>20) pool
  const nonArrRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenanceAvatarPool: "not-an-array" }),
  });
  assert.equal(nonArrRes.status, 400);
  assert.equal((await nonArrRes.json()).code, "INVALID_MAINTENANCE_AVATAR_POOL");

  const tooMany = Array.from({ length: 21 }, (_, i) => `emoji_${i}`);
  const tooManyRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenanceAvatarPool: tooMany }),
  });
  assert.equal(tooManyRes.status, 400);
  assert.equal((await tooManyRes.json()).code, "INVALID_MAINTENANCE_AVATAR_POOL");
});

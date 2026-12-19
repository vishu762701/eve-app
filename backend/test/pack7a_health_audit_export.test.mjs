import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { monitoringRoutes, resetHealthCacheForTests } from "../src/routes/monitoring.ts";
import { adminAuditLogRoutes } from "../src/routes/reports.ts";
import { adminDashboardRoutes } from "../src/routes/admin/adminDashboard.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const SUB_ADMIN_EMAIL = "subadmin@eve.test";

function createApp(db, activeUserRef, extraEnv = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: db,
      OWNER_EMAILS: OWNER_EMAIL,
      TELEGRAM_BOT_TOKEN: "bot:token",
      TELEGRAM_MEDIA_CHANNEL_ID: "-1001234567890",
      EVE_MCP_SECRET: "mcp_secret_val",
      ...extraEnv,
    };
    c.set("user", activeUserRef.current);
    await next();
  });
  app.route("/api/admin/monitoring", monitoringRoutes);
  app.route("/api/admin/audit-log", adminAuditLogRoutes);
  app.route("/api/admin", adminDashboardRoutes);
  return app;
}

test("Pack 7A: Honest 7-check health endpoint returns exact 7 checks, latency, caching, and no retired fields", async (t) => {
  resetHealthCacheForTests();
  const { sqlite, d1 } = isolatedD1();
  t.after(() => {
    resetHealthCacheForTests();
    sqlite.close();
  });

  const owner = { uid: "u_owner", email: OWNER_EMAIL, isAdmin: true };
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  const app = createApp(d1, { current: owner }, { GOOGLE_PLAY_SERVICE_ACCOUNT_JSON: "" });

  const res1 = await app.request("http://localhost/api/admin/monitoring/health");
  assert.equal(res1.status, 200);
  const j1 = await res1.json();
  assert.equal(j1.success, true);
  assert.deepEqual(
    Object.keys(j1.data).sort(),
    ["billing_cron", "database", "fcm", "firebase_auth", "mcp", "media_vault", "worker"]
  );
  assert.equal(j1.data.firestore, undefined);
  assert.equal(j1.data.messaging, undefined);
  assert.equal(j1.data.r2, undefined);
  assert.equal(j1.data.ai, undefined);
  assert.equal(j1.deployment.activeAiModel, undefined);
  assert.equal(j1.deployment.activeAiThinkingLevel, undefined);

  for (const key of Object.keys(j1.data)) {
    const check = j1.data[key];
    assert.equal(typeof check.status, "string");
    assert.equal(typeof check.latencyMs, "number");
    assert.ok(check.latencyMs >= 0);
    assert.ok(check.checkedAt > 0);
    assert.equal(typeof check.detail, "string");
  }
  assert.equal(j1.deployment.cached, false);
  assert.equal(j1.data.worker.status, "verified");
  assert.equal(j1.data.database.status, "verified");
  assert.equal(j1.data.media_vault.status, "configured");
  assert.equal(j1.data.mcp.status, "configured");
  assert.equal(j1.data.fcm.status, "unconfigured");
  assert.equal(j1.data.billing_cron.status, "unconfigured");

  // Second request within TTL is served from cache
  const res2 = await app.request("http://localhost/api/admin/monitoring/health");
  const j2 = await res2.json();
  assert.equal(j2.deployment.cached, true);

  // Explicit refresh bypasses cache
  const res3 = await app.request("http://localhost/api/admin/monitoring/health?refresh=1");
  const j3 = await res3.json();
  assert.equal(j3.deployment.cached, false);
});

test("Pack 7A: Composite (timestamp, id) cursor pagination never skips identical-timestamp rows and masks phones", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const owner = { uid: "u_owner", email: OWNER_EMAIL, isAdmin: true };
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  const app = createApp(d1, { current: owner });

  const sameTs = 1766100000000;
  const insert = sqlite.prepare(
    `INSERT INTO admin_audit_log (id, action_type, description, admin_email, actor_uid, target_type, target_id, metadata, timestamp, source)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'server')`
  );
  for (const id of ["evt_a", "evt_b", "evt_c", "evt_d", "evt_e"]) {
    insert.run(
      id,
      id === "evt_c" ? "CONFIG_UPDATED" : "USER_STATUS_TOGGLED",
      `Updated student +91 9876543210 (${id})`,
      OWNER_EMAIL,
      owner.uid,
      "user",
      `stu_${id}`,
      JSON.stringify({ note: "Call 9876543210", secretToken: "MUST_DROP", phone: "9876543210" }),
      sameTs
    );
  }

  const seenIds = [];
  let cursor = null;
  for (let page = 0; page < 5; page++) {
    const url = cursor
      ? `http://localhost/api/admin/audit-log?limit=2&cursor=${encodeURIComponent(cursor)}`
      : "http://localhost/api/admin/audit-log?limit=2";
    const res = await app.request(url);
    assert.equal(res.status, 200);
    const json = await res.json();
    for (const row of json.data) {
      seenIds.push(row.id);
      assert.ok(!row.description.includes("9876543210"), "raw phone leaked in description");
      assert.ok(row.description.includes("987****210"), "masked phone missing in description");
      assert.equal(row.metadata.secretToken, undefined);
      assert.equal(row.metadata.phone, undefined);
      assert.ok(!String(row.metadata.note || "").includes("9876543210"));
    }
    if (!json.hasMore) break;
    cursor = json.nextCursor;
  }

  assert.deepEqual(seenIds, ["evt_e", "evt_d", "evt_c", "evt_b", "evt_a"]);

  // Category filter works server-side
  const cfgRes = await app.request("http://localhost/api/admin/audit-log?category=config");
  const cfgJson = await cfgRes.json();
  assert.deepEqual(cfgJson.data.map((r) => r.id), ["evt_c"]);

  // Server-side filtered CSV export returns matching rows, masks phones, neutralizes formulas, and records AUDIT_LOG_EXPORTED
  const expRes = await app.request("http://localhost/api/admin/audit-log/export?category=config");
  assert.equal(expRes.status, 200);
  const expJson = await expRes.json();
  assert.equal(expJson.data.rowCount, 1);
  assert.ok(!expJson.data.csv.includes("9876543210"));
  assert.ok(expJson.data.csv.includes("987****210"));
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'AUDIT_LOG_EXPORTED'").get().c, 1);

  // Append-only triggers block direct UPDATE and DELETE
  assert.throws(() => sqlite.prepare("DELETE FROM admin_audit_log WHERE id = 'evt_a'").run(), /append-only/i);
  assert.throws(() => sqlite.prepare("UPDATE admin_audit_log SET description = 'x' WHERE id = 'evt_a'").run(), /append-only/i);
});

test("Pack 7A: GET /api/admin/export/csv restricts type=students to Owner, masks phone, and neutralizes formulas", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const now = Date.now();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(SUB_ADMIN_EMAIL, now);
  sqlite.prepare("INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, 'Exporter', ?)").run(SUB_ADMIN_EMAIL, JSON.stringify(["export_data"]), now);
  sqlite.prepare(
    `INSERT INTO users (id, display_name, email, username, phone, category, disabled, last_active, created_at)
     VALUES ('stu_1', '=cmd|\"/c calc\"!A0', 'stu1@eve.test', '@stu1', '9876543210', 'SSC', 0, ?, ?)`
  ).run(now, now);

  const userRef = { current: { uid: "u_sub", email: SUB_ADMIN_EMAIL, isAdmin: true } };
  const app = createApp(d1, userRef);

  // Non-owner admin with export_data cannot export students PII
  const denied = await app.request("http://localhost/api/admin/export/csv?type=students");
  assert.equal(denied.status, 403);
  const deniedJson = await denied.json();
  assert.equal(deniedJson.code, "OWNER_ONLY");

  // Owner can export students with masked phone and neutralized formula
  userRef.current = { uid: "u_owner", email: OWNER_EMAIL, isAdmin: true };
  const okRes = await app.request("http://localhost/api/admin/export/csv?type=students");
  assert.equal(okRes.status, 200);
  const okJson = await okRes.json();
  const csv = okJson.data.csv;
  assert.ok(csv.includes("Masked Phone"));
  assert.ok(csv.includes("•") && csv.includes("3210"));
  assert.ok(!csv.includes("9876543210"));
  assert.ok(csv.includes("'=cmd|"));
  assert.ok(!csv.toLowerCase().includes("fcm_token"));
});

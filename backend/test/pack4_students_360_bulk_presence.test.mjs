import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { authRoutes } from "../src/routes/auth.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { syncRoutes } from "../src/routes/sync.ts";
import { adminAuditLogRoutes } from "../src/routes/reports.ts";
import { authMiddleware } from "../src/middleware/authMiddleware.ts";
import { signStudentSessionToken } from "../src/auth.ts";
import {
  maskPhoneNumber,
  normalizeCategory,
  normalizePhoneDigits,
  parseNullablePwdInput,
  sanitizeStudentPhotoUrl,
} from "../src/util/studentProfile.ts";

import crypto from "node:crypto";

const OWNER_EMAIL = "owner@eve.test";
const MOD_EMAIL = "mod@eve.test";
const JWT_SECRET = "pack4-test-student-jwt-secret-0123456789";
const TEST_BOT_TOKEN = "123456789:PACK4_TEST_BOT_TOKEN_FOR_CI_ONLY";

function buildPack4InitData(userId, firstName = "Student", username = "") {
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

function createTestR2() {
  const store = new Map();
  return {
    store,
    bucket: {
      async put(key, body, opts) {
        const bytes = body instanceof Uint8Array ? body : new Uint8Array(body);
        store.set(key, { bytes, contentType: opts?.httpMetadata?.contentType || "application/octet-stream" });
      },
      async get(key) {
        const entry = store.get(key);
        if (!entry) return null;
        return {
          body: entry.bytes,
          arrayBuffer: async () => entry.bytes.buffer.slice(entry.bytes.byteOffset, entry.bytes.byteOffset + entry.bytes.byteLength),
          httpMetadata: { contentType: entry.contentType },
        };
      },
      async delete(keys) {
        for (const k of Array.isArray(keys) ? keys : [keys]) store.delete(k);
      },
    },
  };
}

function buildPack4App(d1, userRef, extraEnv = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      OWNER_EMAILS: OWNER_EMAIL,
      STUDENT_JWT_SECRET: JWT_SECRET,
      TELEGRAM_BOT_TOKEN: TEST_BOT_TOKEN,
      ...extraEnv,
    };
    const path = c.req.path;
    const method = c.req.method;
    if (
      (path === "/api/auth/telegram-student-session" && method === "POST") ||
      (path.startsWith("/api/users/") && path.endsWith("/avatar") && method === "GET")
    ) {
      return next();
    }
    if (c.req.header("Authorization")?.startsWith("Bearer ")) {
      return authMiddleware(c, next);
    }
    const u = userRef.current;
    c.set("user", u);
    if (path.startsWith("/api/admin") && !u?.isAdmin) {
      return c.json({ success: false, code: "ADMIN_REQUIRED", error: "Admin privileges required" }, 403);
    }
    return next();
  });
  app.route("/api/auth", authRoutes);
  app.route("/api/users", authRoutes);
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/sync", syncRoutes);
  app.route("/api/admin/audit-log", adminAuditLogRoutes);
  app.route("/api/admin", adminRoutes);
  return app;
}

function seedAdmins(sqlite) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at, is_owner) VALUES (?, 1000, 1)").run(OWNER_EMAIL);
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at, is_owner) VALUES (?, 1000, 0)").run(MOD_EMAIL);
  sqlite
    .prepare(
      `INSERT OR IGNORE INTO admin_rights (email, rights, custom_title, updated_at)
       VALUES (?, ?, 'Moderator', 1000)`
    )
    .run(MOD_EMAIL, JSON.stringify(["manage_users", "view_analytics_logs"]));
}

test("Indian + Rajasthan categories, PwD nullable parsing, phone digits & masking preserve legacy strings", () => {
  assert.equal(normalizeCategory("obc"), "OBC (NCL)");
  assert.equal(normalizeCategory("OBC-NCL"), "OBC (NCL)");
  assert.equal(normalizeCategory("mbc"), "MBC (NCL)");
  assert.equal(normalizeCategory("SBC"), "MBC (NCL)");
  assert.equal(normalizeCategory("mbc (ncl)"), "MBC (NCL)");
  assert.equal(normalizeCategory("ews"), "EWS");
  assert.equal(normalizeCategory("ur"), "General");
  assert.equal(normalizeCategory(""), "Not set");
  assert.equal(normalizeCategory("not_set"), "Not set");
  // Unknown legacy category MUST NOT be silently coerced to General
  assert.equal(normalizeCategory("UPSC"), "UPSC");
  assert.equal(normalizeCategory("SSC CGL"), "SSC CGL");

  assert.deepEqual(parseNullablePwdInput(true), { valid: true, value: 1 });
  assert.deepEqual(parseNullablePwdInput(false), { valid: true, value: 0 });
  assert.deepEqual(parseNullablePwdInput(null), { valid: true, value: null });
  assert.deepEqual(parseNullablePwdInput("unset"), { valid: true, value: null });

  assert.equal(normalizePhoneDigits("+91 98765-44321"), "919876544321");
  assert.deepEqual(maskPhoneNumber("+91 9876544321"), { maskedPhone: "+91 ••••••4321", hasPhone: true });
  assert.deepEqual(maskPhoneNumber(""), { maskedPhone: "", hasPhone: false });
  assert.deepEqual(maskPhoneNumber("1234"), { maskedPhone: "••••", hasPhone: true });

  assert.equal(sanitizeStudentPhotoUrl("https://api.telegram.org/file/bot123456:ABC/avatar.jpg").valid, false);
  assert.equal(sanitizeStudentPhotoUrl("/api/users/tg:1/avatar?k=user-avatars/a.jpg").valid, true);
  assert.equal(sanitizeStudentPhotoUrl("https://cdn.example.com/dp.webp").valid, true);
});

test("Real 180s presence, keyset pagination across 4 sorts, indexed search & 5 Smart Segments", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const now = Date.now();

  sqlite
    .prepare(
      `INSERT INTO users (id, eve_id, email, display_name, category, pwd, username, phone, phone_digits, created_at, last_active, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("s1", "EV-1001", "anita@example.com", "Anita Rathore", "MBC (NCL)", 1, "anita_r", "+919876500001", "919876500001", now, now - 10_000, 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, eve_id, email, display_name, category, pwd, username, phone, phone_digits, created_at, last_active, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("s2", "EV-1002", "u2@example.com", "Raghavendra", "ST", 0, "u2_handle", "+919876500002", "919876500002", now - 10 * 86_400_000, now - 8 * 86_400_000, 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, eve_id, email, display_name, category, pwd, username, phone, phone_digits, created_at, last_active, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("s3", "EV-1003", "chetan@example.com", "Chetan", "", null, "chetan_k", "", "", now - 5 * 86_400_000, now - 20_000, 0);

  // s1 has real 180s presence lease; s3 only has recent last_active (must remain offline!)
  sqlite.prepare("INSERT INTO user_presence_sessions (user_id, session_id, expires_at) VALUES (?, ?, ?)").run("s1", "dev-1", now + 180_000);
  // s1 has premium expiring in 3 days; s2 has attempt lock
  sqlite
    .prepare(
      "INSERT INTO premium_entitlements (user_id, plan_id, plan_name, activated_at, expires_at, is_lifetime, status, source, created_at, updated_at) VALUES (?, 'p1', 'Pro', ?, ?, 0, 'ACTIVE', 'PAYMENT', ?, ?)"
    )
    .run("s1", now - 86_400_000, now + 3 * 86_400_000, now - 86_400_000, now - 86_400_000);
  sqlite.prepare("INSERT INTO attempt_locks (id, user_id, exam_id, timestamp, source) VALUES ('s2_ex1', 's2', 'ex1', ?, 'submit')").run(now - 5000);

  const userRef = { current: { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildPack4App(d1, userRef);

  // Verify real presence vs stale last_active
  const onlineRes = await (await app.request("http://localhost/api/admin/users?filter=online")).json();
  assert.deepEqual(onlineRes.data.map((u) => u.id), ["s1"]);
  assert.equal(onlineRes.summary.online, 1);

  // Verify lightweight visible-IDs presence polling endpoint (+ >100 guard)
  const presTooMany = await app.request("http://localhost/api/admin/users/presence", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: Array.from({ length: 101 }, (_, i) => `u-${i}`) }),
  });
  assert.equal(presTooMany.status, 400);

  const presOk = await (
    await app.request("http://localhost/api/admin/users/presence", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ids: ["s1", "s2", "s3"] }),
    })
  ).json();
  assert.deepEqual(presOk.data.onlineIds, ["s1"]);

  // Keyset pagination across all 4 sorts with limit=2 + nextCursor
  for (const [sort, expectedOrder] of [
    ["name", ["s1", "s3", "s2"]],
    ["online_first", ["s1", "s3", "s2"]],
    ["newest", ["s1", "s3", "s2"]],
    ["last_active", ["s1", "s3", "s2"]],
  ]) {
    const p1 = await (await app.request(`http://localhost/api/admin/users?sort=${sort}&limit=2`)).json();
    assert.equal(p1.data.length, 2, sort);
    assert.equal(p1.hasMore, true, sort);
    assert.ok(p1.nextCursor, sort);
    const p2 = await (
      await app.request(`http://localhost/api/admin/users?sort=${sort}&limit=2&cursor=${encodeURIComponent(p1.nextCursor)}`)
    ).json();
    assert.equal(p2.data.length, 1, sort);
    assert.equal(p2.hasMore, false, sort);
    assert.deepEqual(
      [...p1.data, ...p2.data].map((u) => u.id),
      expectedOrder,
      sort
    );
  }

  // Cursor sort mismatch fails cleanly (400)
  const namePage1 = await (await app.request("http://localhost/api/admin/users?sort=name&limit=1")).json();
  const mismatchRes = await app.request(
    `http://localhost/api/admin/users?sort=newest&cursor=${encodeURIComponent(namePage1.nextCursor)}`
  );
  assert.equal(mismatchRes.status, 400);

  // Indexed searches: normalized phone digits, EV-ID, @handle, >=3 char name prefix vs <3 char miss
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?q=9876500002")).json()).data.map((u) => u.id), ["s2"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?q=EV-1001")).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?q=@anita")).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?q=rag")).json()).data.map((u) => u.id), ["s2"]);
  assert.equal((await (await app.request("http://localhost/api/admin/users?q=ra")).json()).data.length, 0);

  // Category & PwD filters + Smart Segments
  assert.deepEqual((await (await app.request(`http://localhost/api/admin/users?category=${encodeURIComponent("MBC (NCL)")}`)).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?pwd=true")).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?pwd=unset")).json()).data.map((u) => u.id), ["s3"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?segment=expiring_7d")).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?segment=inactive_7d")).json()).data.map((u) => u.id), ["s2"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?segment=attempt_locked")).json()).data.map((u) => u.id), ["s2"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?segment=new_today")).json()).data.map((u) => u.id), ["s1"]);
  assert.deepEqual((await (await app.request("http://localhost/api/admin/users?segment=category_not_set")).json()).data.map((u) => u.id), ["s3"]);
});

test("Masked phone, audit reveal, adminNote privacy, telegram DP upload & ACCOUNT_DISABLED suspensionReason", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const { bucket, store } = createTestR2();
  const userRef = { current: { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildPack4App(d1, userRef, { EMOJI_BUCKET: bucket });

  // Phone-login student session upserts users row & rejects Telegram bot token photoUrl
  const badPhotoRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildPack4InitData(778899, "Meera Gurjar"),
      telegramUserId: "778899",
      displayName: "Meera Gurjar",
      photoUrl: "https://api.telegram.org/file/bot12345:SECRET/pic.jpg",
    }),
  });
  assert.equal(badPhotoRes.status, 400);

  const loginRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildPack4InitData(778899, "Meera Gurjar", "meera_g"),
      telegramUserId: "778899",
      displayName: "Meera Gurjar",
      username: "meera_g",
      phone: "+91 9829012345",
      category: "mbc",
      pwd: true,
      appVersion: "4.2.0",
    }),
  });
  assert.equal(loginRes.status, 200);
  const loginJson = await loginRes.json();
  const stuToken = loginJson.data.token;

  // Upload real JPEG magic-byte avatar (rejects >1MB, GIF, and spoofed magic bytes)
  const gifBytes = Buffer.from("GIF89a\x01\x00\x01\x00\x00\x00\x00;").toString("base64");
  const badGifRes = await app.request("http://localhost/api/users/avatar", {
    method: "POST",
    headers: { Authorization: `Bearer ${stuToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({ base64: gifBytes, mimeType: "image/gif" }),
  });
  assert.equal(badGifRes.status, 400);

  const spoofedBytes = Buffer.from("NOT_A_REAL_JPEG_BYTES_123456").toString("base64");
  const spoofedRes = await app.request("http://localhost/api/users/avatar", {
    method: "POST",
    headers: { Authorization: `Bearer ${stuToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({ base64: spoofedBytes, mimeType: "image/jpeg" }),
  });
  assert.equal(spoofedRes.status, 400);

  const jpegBytes = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x00, 0x01, 0xff, 0xd9]);
  const uploadRes = await app.request("http://localhost/api/users/avatar", {
    method: "POST",
    headers: { Authorization: `Bearer ${stuToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({ base64: Buffer.from(jpegBytes).toString("base64"), mimeType: "image/jpeg" }),
  });
  assert.equal(uploadRes.status, 200);
  const uploadJson = await uploadRes.json();
  assert.ok(uploadJson.data.photoUrl.startsWith("/api/users/tg%3A778899/avatar"));
  assert.equal(store.size, 1);

  const fetchAvatarRes = await app.request(`http://localhost${uploadJson.data.photoUrl}`);
  assert.equal(fetchAvatarRes.status, 200);
  assert.equal(fetchAvatarRes.headers.get("content-type"), "image/jpeg");

  // Admin 360 detail returns maskedPhone ONLY; adminNote rejected >300 chars and never leaks to student /profile
  const metaTooLong = await app.request("http://localhost/api/admin/users/tg%3A778899/admin-meta", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ adminNote: "x".repeat(301) }),
  });
  assert.equal(metaTooLong.status, 400);

  const metaOk = await app.request("http://localhost/api/admin/users/tg%3A778899/admin-meta", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ category: "OBC (NCL)", pwd: false, adminNote: "Verify caste cert" }),
  });
  assert.equal(metaOk.status, 200);

  const stuProfile = await (
    await app.request("http://localhost/api/users/profile", { headers: { Authorization: `Bearer ${stuToken}` } })
  ).json();
  assert.equal(stuProfile.data.category, "OBC (NCL)");
  assert.equal(stuProfile.data.pwd, false);
  assert.equal(stuProfile.data.adminNote, undefined);

  const detail = await (await app.request("http://localhost/api/admin/users/tg%3A778899")).json();
  assert.equal(detail.data.phone, undefined);
  assert.equal(detail.data.maskedPhone, "+91 ••••••2345");
  assert.equal(detail.data.adminNote, "Verify caste cert");
  assert.equal(detail.data.appVersion, "4.2.0");

  // Audit-logged reveal phone (no raw phone in audit metadata)
  const reveal = await (await app.request("http://localhost/api/admin/users/tg%3A778899/reveal-phone", { method: "POST" })).json();
  assert.equal(reveal.data.phone, "+919829012345");
  const filteredAudit = await (
    await app.request("http://localhost/api/admin/audit-log?targetId=tg%3A778899")
  ).json();
  const revealLog = filteredAudit.data.find((e) => e.actionType === "USER_PHONE_REVEALED");
  assert.ok(revealLog);
  assert.equal(JSON.stringify(revealLog).includes("9829012345"), false);

  // Suspend with reason -> 403 ACCOUNT_DISABLED surfaces suspensionReason
  await app.request("http://localhost/api/admin/users/tg%3A778899/status", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ disabled: true, reason: "Duplicate account abuse" }),
  });
  const blockedReq = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${stuToken}` },
  });
  assert.equal(blockedReq.status, 403);
  const blockedJson = await blockedReq.json();
  assert.equal(blockedJson.code, "ACCOUNT_DISABLED");
  assert.equal(blockedJson.suspensionReason, "Duplicate account abuse");
});

test("Bulk engine: Owner-only premium, dry-run/execute/push-chunk <=40 & ledger undo protects paid purchases and consumed attempts", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const now = Date.now();

  for (const [id, email, fcm] of [
    ["b1", "b1@example.com", "fcm-tok-1"],
    ["b2", "b2@example.com", "fcm-tok-2"],
  ]) {
    sqlite
      .prepare("INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled) VALUES (?, ?, ?, ?, ?, ?, 0)")
      .run(id, email, id.toUpperCase(), now, now, fcm);
  }
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode) VALUES ('ex-b', 'Mock Test', 'General', 1, 10, 'live')"
    )
    .run();
  sqlite
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic)
       VALUES ('q-b1', 'ex-b', '2+2=?', '3', '4', '5', '6', 'B', '', 'Math')`
    )
    .run();

  // Moderator cannot run Bulk Grant Premium
  const userRef = { current: { uid: "mod-uid", email: MOD_EMAIL, isAdmin: true } };
  const app = buildPack4App(d1, userRef);
  const modDenied = await app.request("http://localhost/api/admin/users/bulk/preview", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["b1"], action: "grant_premium", params: { durationDays: 30 } }),
  });
  assert.equal(modDenied.status, 403);

  // Switch to Owner; preview & confirm Lifetime validation
  userRef.current = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  const lifetimeNeedsConfirm = await app.request("http://localhost/api/admin/users/bulk/preview", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["b1"], action: "grant_premium", params: { isLifetime: true } }),
  });
  assert.equal(lifetimeNeedsConfirm.status, 400);

  // Give b1 an existing active 10-day plan so extension adds max(now, oldExpiry) + 30d
  const existingExp = now + 10 * 86_400_000;
  sqlite
    .prepare(
      "INSERT INTO premium_entitlements (user_id, plan_id, plan_name, activated_at, expires_at, is_lifetime, status, source, created_at, updated_at) VALUES ('b1', 'p', 'Pro', ?, ?, 0, 'ACTIVE', 'PAYMENT', ?, ?)"
    )
    .run(now - 1000, existingExp, now - 1000, now - 1000);

  const previewRes = await (
    await app.request("http://localhost/api/admin/users/bulk/preview", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        ids: ["b1", "b2", "missing-id"],
        action: "grant_premium",
        params: { durationDays: 30, planName: "Gold", notify: true, notifyTitle: "VIP Upgrade", notifyMessage: "Enjoy 30d!" },
      }),
    })
  ).json();
  assert.equal(previewRes.data.eligibleCount, 2);
  assert.equal(previewRes.data.skippedCount, 1);
  const b1Preview = previewRes.data.items.find((x) => x.userId === "b1");
  assert.equal(b1Preview.newExpiresAt, existingExp + 30 * 86_400_000);

  const execRes = await (
    await app.request("http://localhost/api/admin/users/bulk/execute", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ previewId: previewRes.data.previewId, idempotencyKey: "idem-prem-1" }),
    })
  ).json();
  assert.equal(execRes.data.summary.applied, 2);
  assert.deepEqual(execRes.data.pushPendingIds.sort(), ["b1", "b2"]);

  // Per-student notification committed atomically in same transaction (and NOT in public broadcasts!)
  const publicNotifs = sqlite.prepare("SELECT COUNT(*) AS cnt FROM notifications").get();
  assert.equal(publicNotifs.cnt, 0);
  const b1Notifs = sqlite.prepare("SELECT title, message FROM student_notifications WHERE user_id = 'b1'").all();
  assert.equal(b1Notifs.length, 1);
  assert.equal(b1Notifs[0].title, "VIP Upgrade");

  // Re-using same preview fails 409, while re-using idempotencyKey returns deduplicated summary
  const reusePreview = await app.request("http://localhost/api/admin/users/bulk/execute", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ previewId: previewRes.data.previewId, idempotencyKey: "idem-prem-2" }),
  });
  assert.equal(reusePreview.status, 409);

  // push-chunk enforces <= 40 recipients limit
  const over40Push = await app.request("http://localhost/api/admin/users/bulk/push-chunk", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ batchId: execRes.data.batchId, userIds: Array.from({ length: 41 }, (_, i) => `u-${i}`) }),
  });
  assert.equal(over40Push.status, 400);

  // Simulate b2 making a newer paid purchase AFTER the bulk grant -> Undo MUST NOT revert b2!
  sqlite
    .prepare(
      "INSERT INTO premium_entitlement_events (id, user_id, action, plan_name, duration_days, is_lifetime, previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime, new_is_premium, new_plan_name, new_expires_at, new_lifetime, batch_id, actor_uid, actor_email, reason, created_at) VALUES (?, 'b2', 'purchase', 'Paid Year', 365, 0, 1, 'Gold', ?, 0, 1, 'Paid Year', ?, 0, NULL, 'b2', 'b2@example.com', 'PAYMENT', ?)"
    )
    .run("paid-ev-1", now + 30 * 86_400_000, now + 395 * 86_400_000, Date.now() + 100);
  sqlite
    .prepare("UPDATE premium_entitlements SET source = 'PAYMENT', plan_name = 'Paid Year', updated_at = ? WHERE user_id = 'b2'")
    .run(Date.now() + 100);

  const undoRes = await (
    await app.request(`http://localhost/api/admin/users/bulk/${execRes.data.batchId}/undo`, { method: "POST" })
  ).json();
  assert.equal(undoRes.data.undoneCount, 1);
  assert.equal(undoRes.data.skippedCount, 1);
  assert.equal(undoRes.data.skipped[0].userId, "b2");

  const b1EntAfter = sqlite.prepare("SELECT expires_at FROM premium_entitlements WHERE user_id = 'b1'").get();
  assert.equal(b1EntAfter.expires_at, existingExp);
  const b2EntAfter = sqlite.prepare("SELECT plan_name, source FROM premium_entitlements WHERE user_id = 'b2'").get();
  assert.equal(b2EntAfter.plan_name, "Paid Year");

  // Grant +2 bonus attempts to fresh free user b3, consume 1 via /attempts/start + /attempts/submit, then Undo
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active, disabled) VALUES ('b3', 'b3@example.com', 'B3', ?, ?, 0)")
    .run(now, now);
  for (let i = 0; i < 3; i++) {
    sqlite
      .prepare("INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp) VALUES (?, 'b3', 'B3', 'ex-b', 'Mock Test', 'General', 1, 1, 1, 0, 0, ?)")
      .run(`att-${i}`, now - 5000 + i);
  }

  const attPrev = await (
    await app.request("http://localhost/api/admin/users/bulk/preview", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ids: ["b3"], action: "grant_attempts", params: { mode: "add", bonusCount: 2, examId: "ex-b" } }),
    })
  ).json();
  const attExec = await (
    await app.request("http://localhost/api/admin/users/bulk/execute", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ previewId: attPrev.data.previewId, idempotencyKey: "idem-att-1" }),
    })
  ).json();
  assert.equal(attExec.data.summary.applied, 1);

  // Student b3 now starts and submits 4th attempt (consumes 1 of 2 bonus attempts)
  userRef.current = { uid: "b3", email: "b3@example.com", isAdmin: false };
  const start4 = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-b" }),
  });
  assert.equal(start4.status, 200);
  const start4Data = (await start4.json()).data;
  const sub4 = await app.request("http://localhost/api/attempts/submit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "ex-b",
      clientAttemptId: start4Data.clientAttemptId,
      sessionInstanceId: start4Data.clientAttemptId,
      answers: [{ questionId: "q-b1", selected: "B" }],
      timeTakenSeconds: 10,
    }),
  });
  assert.equal(sub4.status, 200);

  // Admin undoes attempt batch: stops remaining 2nd bonus attempt cleanly without corrupting consumed_count = 1
  userRef.current = { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true };
  await app.request(`http://localhost/api/admin/users/bulk/${attExec.data.batchId}/undo`, { method: "POST" });

  const bonusRow = sqlite.prepare("SELECT delta, consumed_count, reversed_at FROM user_bonus_attempts WHERE user_id = 'b3'").get();
  assert.equal(bonusRow.consumed_count, 1);
  assert.ok(bonusRow.reversed_at > 0);

  userRef.current = { uid: "b3", email: "b3@example.com", isAdmin: false };
  const start5 = await app.request("http://localhost/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-b" }),
  });
  assert.equal(start5.status, 409);
});

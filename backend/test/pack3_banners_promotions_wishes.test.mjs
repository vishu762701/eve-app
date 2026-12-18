import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { bannerRoutes } from "../src/routes/banners.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { signStudentSessionToken } from "../src/auth.ts";
import workerModule from "../src/index.ts";
const worker = workerModule.default || workerModule;

function createMockR2Bucket() {
  const objects = new Map();
  return {
    objects,
    async put(key, body, opts = {}) {
      const buf = body instanceof ArrayBuffer ? new Uint8Array(body) : new Uint8Array(body);
      objects.set(key, { bytes: buf, httpMetadata: opts.httpMetadata || {} });
    },
    async get(key) {
      const entry = objects.get(key);
      if (!entry) return null;
      return {
        httpMetadata: entry.httpMetadata,
        async arrayBuffer() {
          return entry.bytes.buffer.slice(entry.bytes.byteOffset, entry.bytes.byteOffset + entry.bytes.byteLength);
        },
      };
    },
    async delete(keys) {
      const list = Array.isArray(keys) ? keys : [keys];
      for (const k of list) objects.delete(k);
    },
  };
}

function buildApp(d1, user, r2Bucket = null) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      STUDENT_JWT_SECRET: "pack3-test-secret-0123456789abcdef",
      ...(r2Bucket ? { EMOJI_BUCKET: r2Bucket } : {}),
    };
    if (user) {
      c.set("user", user);
    }
    await next();
  });
  app.route("/api/banners", bannerRoutes);
  app.route("/api/admin", adminRoutes);
  return app;
}

const PNG_BYTES = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4]);
const GIF_BYTES = new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0x80, 0, 0]);
const MP4_BYTES = new Uint8Array([0, 0, 0, 20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d, 0, 0, 2, 0]);

test("Pack 3: Full lifecycle — placements, GIF/Wish/Countdown, validation, compat, cap reset, soft-delete/restore, shared R2 safety, no-store kill switches, analytics idempotency & audit logs", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  sqlite.prepare("INSERT OR IGNORE INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)")
    .run("tg:99001", "free@student.test", "Free Student", 1000, 1000);
  sqlite.prepare("INSERT OR IGNORE INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)")
    .run("tg:99002", "pro@student.test", "Pro Student", 1000, 1000);
  sqlite.prepare("INSERT INTO premium_entitlements (user_id, plan_id, plan_name, payment_order_id, payment_provider_id, activated_at, expires_at, is_lifetime, status, source, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
    .run("tg:99002", "pro", "Pro", "ord-1", "pay-1", 1000, Date.now() + 86400_000, 0, "ACTIVE", "PAYMENT", 1000, 1000);

  const r2 = createMockR2Bucket();
  const adminApp = buildApp(d1, { uid: "admin-1", email: "pronlike9@gmail.com", isAdmin: true }, r2);
  const publicApp = buildApp(d1, null, r2);
  const freeApp = buildApp(d1, { uid: "tg:99001", email: "free@student.test", isAdmin: false }, r2);
  const testEnv = { STUDENT_JWT_SECRET: "pack3-test-secret-0123456789abcdef" };
  const freeTok = (await signStudentSessionToken({ telegramUserId: "99001", displayName: "Free" }, testEnv)).token;
  const proTok = (await signStudentSessionToken({ telegramUserId: "99002", displayName: "Pro" }, testEnv)).token;

  // 1. Magic-byte mismatch rejected
  const badMagicRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(PNG_BYTES).toString("base64"),
      mimeType: "image/gif",
    }),
  });
  assert.equal(badMagicRes.status, 400);

  // 2. Reject invalid URI schemes in actionTarget
  const badActionRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      contentKind: "countdown",
      wishTitle: "Bad",
      targetAt: Date.now() + 3600_000,
      actionType: "url",
      actionTarget: "javascript:alert(1)",
    }),
  });
  assert.equal(badActionRes.status, 400);

  // 3. Create Home GIF banner
  const gifRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(GIF_BYTES).toString("base64"),
      mimeType: "image/gif",
      placement: "home",
      contentKind: "media",
      sizePreset: "custom",
      customHeightDp: 148,
      linkDisplayMode: "custom_name",
      linkLabel: "Join Now",
      actionType: "premium",
      maxImpressionsPerDevice: 2,
      frequencyWindow: "lifetime",
    }),
  });
  assert.equal(gifRes.status, 201);
  const gifBanner = (await gifRes.json()).data;
  assert.equal(gifBanner.mediaType, "gif");
  assert.equal(gifBanner.contentKind, "media");
  assert.equal(gifBanner.customHeightDp, 148);
  assert.equal(gifBanner.linkDisplayMode, "custom_name");
  assert.equal(gifBanner.capVersion, 1);

  // 4. Create Popup Sticker Wish with hideCloseButton + valid autoDismissSeconds (clamped/validated 2-10s)
  const badWishDismiss = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      placement: "popup",
      contentKind: "sticker_wish",
      stickerDescriptor: "tg_anim:999:#1E3A8A,#2563EB",
      wishTitle: "Happy Holi",
      hideCloseButton: true,
      autoDismissSeconds: 1,
    }),
  });
  assert.equal(badWishDismiss.status, 400);

  const wishRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      placement: "popup",
      contentKind: "sticker_wish",
      stickerDescriptor: "tg_anim:999:#1E3A8A,#2563EB",
      wishTitle: "Happy Holi!",
      wishSubtitle: "Wishing you top ranks",
      sizePreset: "custom",
      customHeightDp: 150,
      hideCloseButton: true,
      autoDismissSeconds: 6,
    }),
  });
  assert.equal(wishRes.status, 201);
  const wishBanner = (await wishRes.json()).data;
  assert.equal(wishBanner.mediaType, null);
  assert.equal(wishBanner.contentKind, "sticker_wish");
  assert.equal(wishBanner.hideCloseButton, true);
  assert.equal(wishBanner.autoDismissSeconds, 6);

  // 5. Create Inside-Exams Draft banner (excluded from student responses)
  const draftExamRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(MP4_BYTES).toString("base64"),
      mimeType: "video/mp4",
      posterBase64: Buffer.from(PNG_BYTES).toString("base64"),
      posterMimeType: "image/png",
      placement: "exam",
      targetExamId: "ssc-cgl",
      contentKind: "media",
      sizePreset: "medium_16_9",
      status: "draft",
      actionType: "exam",
      actionTarget: "ssc-cgl",
    }),
  });
  assert.equal(draftExamRes.status, 201);
  const draftExam = (await draftExamRes.json()).data;
  assert.equal(draftExam.status, "draft");
  assert.equal(draftExam.active, false);

  // 6. Legacy compatibility: GET /api/banners WITHOUT placement returns ONLY active Home media banners
  const legacyRes = await publicApp.request("http://localhost/api/banners");
  assert.equal(legacyRes.status, 200);
  const ccHeader = legacyRes.headers.get("Cache-Control") || "";
  const ageMatch = ccHeader.match(/max-age=(\d+)/);
  assert.ok(ageMatch && Number(ageMatch[1]) > 0 && Number(ageMatch[1]) <= 60, `Expected max-age <= 60, got ${ccHeader}`);
  const legacyData = (await legacyRes.json()).data;
  assert.equal(legacyData.length, 1);
  assert.equal(legacyData[0].id, gifBanner.id);

  // Draft appears ONLY in admin preview (?preview=1) with Cache-Control: no-store
  const stuExamRes = await publicApp.request("http://localhost/api/banners?placement=exam&examId=ssc-cgl");
  assert.equal((await stuExamRes.json()).data.length, 0);

  const previewRes = await adminApp.request("http://localhost/api/banners?placement=exam&examId=ssc-cgl&preview=1");
  assert.equal(previewRes.headers.get("Cache-Control"), "no-store");
  const previewData = (await previewRes.json()).data;
  assert.equal(previewData.length, 1);
  assert.equal(previewData[0].id, draftExam.id);

  // 7. Full PUT edit updates metadata WITHOUT forcing re-upload and WITHOUT incrementing cap_version
  const editRes = await adminApp.request(`http://localhost/api/banners/${gifBanner.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      linkLabel: "Updated CTA",
      customHeightDp: 164,
    }),
  });
  assert.equal(editRes.status, 200);
  const edited = (await editRes.json()).data;
  assert.equal(edited.linkLabel, "Updated CTA");
  assert.equal(edited.customHeightDp, 164);
  assert.equal(edited.capVersion, 1);

  // Explicit cap reset increments cap_version cleanly
  const resetCapRes = await adminApp.request(`http://localhost/api/banners/${gifBanner.id}/reset-cap`, {
    method: "POST",
  });
  assert.equal(resetCapRes.status, 200);
  assert.equal((await resetCapRes.json()).data.capVersion, 2);

  // 8. Scoped atomic reorder rejects cross-placement mix
  const badReorder = await adminApp.request("http://localhost/api/banners/reorder", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ orderedIds: [gifBanner.id, wishBanner.id], placement: "home" }),
  });
  assert.equal(badReorder.status, 400);

  // 9. Duplicate via sourceBannerId shares R2 storage; deleting clone MUST NOT delete R2 object!
  const cloneRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      sourceBannerId: gifBanner.id,
      placement: "home",
      contentKind: "media",
      sizePreset: "custom",
      customHeightDp: 164,
      status: "active",
    }),
  });
  assert.equal(cloneRes.status, 201);
  const cloneBanner = (await cloneRes.json()).data;
  assert.equal(cloneBanner.storagePath, gifBanner.storagePath);

  // Reorder Home banners cleanly
  const goodReorder = await adminApp.request("http://localhost/api/banners/reorder", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ orderedIds: [cloneBanner.id, gifBanner.id], placement: "home" }),
  });
  assert.equal(goodReorder.status, 200);

  // Permanent delete of clone leaves shared R2 object intact because gifBanner still references it!
  const delClone = await adminApp.request(`http://localhost/api/banners/${cloneBanner.id}?permanent=1`, {
    method: "DELETE",
  });
  assert.equal(delClone.status, 200);
  assert.ok(r2.objects.has(gifBanner.storagePath));

  // Soft delete & restore on wishBanner
  const softDel = await adminApp.request(`http://localhost/api/banners/${wishBanner.id}`, { method: "DELETE" });
  assert.equal(softDel.status, 200);
  const afterDelAll = await publicApp.request("http://localhost/api/banners?placement=popup");
  assert.equal((await afterDelAll.json()).data.length, 0);

  const restoreRes = await adminApp.request(`http://localhost/api/banners/${wishBanner.id}/restore`, { method: "POST" });
  assert.equal(restoreRes.status, 200);
  const afterRestore = await publicApp.request("http://localhost/api/banners?placement=popup");
  assert.equal((await afterRestore.json()).data.length, 1);

  // 10. Kill switches served with Cache-Control: no-store
  const killRes = await adminApp.request("http://localhost/api/banners/kill-switches", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ bannersDisabled: true, popupsDisabled: false }),
  });
  assert.equal(killRes.status, 200);

  const cfgRes = await worker.fetch(new Request("https://example.test/api/app-config"), { DB: d1 }, {});
  assert.equal(cfgRes.headers.get("Cache-Control"), "no-store");
  const cfgBody = await cfgRes.json();
  assert.equal(cfgBody.data.bannersDisabled, true);
  assert.equal(cfgBody.data.popupsDisabled, false);

  // When bannersDisabled=true & popupsDisabled=false, Home banners return empty while Popups remain
  assert.equal((await (await publicApp.request("http://localhost/api/banners?placement=home")).json()).data.length, 0);
  assert.equal((await (await publicApp.request("http://localhost/api/banners?placement=popup")).json()).data.length, 1);

  // Turn popupsDisabled=true, bannersDisabled=false
  await adminApp.request("http://localhost/api/banners/kill-switches", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ bannersDisabled: false, popupsDisabled: true }),
  });
  assert.equal((await (await publicApp.request("http://localhost/api/banners?placement=popup")).json()).data.length, 0);
  assert.equal((await (await publicApp.request("http://localhost/api/banners?placement=home")).json()).data.length, 1);

  // Server-derived tier filtering: create a premium-only countdown; free user spoofing ?tier=premium gets blocked!
  const proCountdownRes = await adminApp.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      placement: "home",
      contentKind: "countdown",
      wishTitle: "VIP Exam Ends In",
      targetAt: Date.now() + 3600_000,
      targetTier: "premium",
    }),
  });
  assert.equal(proCountdownRes.status, 201);
  const proCountdownId = (await proCountdownRes.json()).data.id;
  const spoofRes = await publicApp.request("http://localhost/api/banners?placement=home&tier=premium", {
    headers: { Authorization: `Bearer ${freeTok}` },
  });
  const spoofIds = (await spoofRes.json()).data.map((b) => b.id);
  assert.ok(!spoofIds.includes(proCountdownId), "Free user must NOT bypass tier check via ?tier=premium");
  const proRes = await publicApp.request("http://localhost/api/banners?placement=home", {
    headers: { Authorization: `Bearer ${proTok}` },
  });
  const proIds = (await proRes.json()).data.map((b) => b.id);
  assert.ok(proIds.includes(proCountdownId), "Server-verified premium user receives premium countdown");

  // 11. D1-safe session-batched analytics: unauthenticated blocked, admin ignored, duplicate batch_id idempotent!
  const unauthTrack = await publicApp.request("http://localhost/api/banners/track", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ batchId: "b1", events: [{ bannerId: gifBanner.id, impressions: 1, clicks: 1 }] }),
  });
  assert.equal(unauthTrack.status, 401);

  const adminTrack = await adminApp.request("http://localhost/api/banners/track", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ batchId: "adm-b1", events: [{ bannerId: gifBanner.id, impressions: 5, clicks: 2 }] }),
  });
  assert.equal(adminTrack.status, 200);
  assert.equal((await adminTrack.json()).ignored, true);

  const trackPayload = {
    batchId: "sess-batch-uuid-1",
    installationId: "install-uuid-1",
    events: [{ bannerId: gifBanner.id, impressions: 1, clicks: 1 }],
  };
  const stuTrack1 = await freeApp.request("http://localhost/api/banners/track", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(trackPayload),
  });
  assert.equal(stuTrack1.status, 200);
  assert.equal((await stuTrack1.json()).recorded, 1);

  // Retried same batch_id MUST NOT double count!
  const stuTrackRetry = await freeApp.request("http://localhost/api/banners/track", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(trackPayload),
  });
  assert.equal(stuTrackRetry.status, 200);
  assert.equal((await stuTrackRetry.json()).deduplicated, true);

  const manageRes = await adminApp.request("http://localhost/api/banners/manage");
  assert.equal(manageRes.status, 200);
  const manageBody = await manageRes.json();
  const managedGif = manageBody.data.find((b) => b.id === gifBanner.id);
  assert.equal(managedGif.stats.todayViews, 1);
  assert.equal(managedGif.stats.todayClicks, 1);
  assert.equal(managedGif.stats.totalViews, 1);
  assert.equal(managedGif.stats.ctrPercent, 100);

  // 12. Verify Recent Actions audit logs recorded mutations
  const logs = sqlite.prepare("SELECT action_type FROM admin_audit_log ORDER BY timestamp ASC").all().map((r) => r.action_type);
  for (const expectedAction of [
    "BANNER_ADDED",
    "BANNER_UPDATED",
    "BANNER_CAP_RESET",
    "BANNERS_REORDERED",
    "BANNER_DELETED",
    "BANNER_SOFT_DELETED",
    "BANNER_RESTORED",
    "BANNER_KILL_SWITCH_UPDATED",
  ]) {
    assert.ok(logs.includes(expectedAction), `Missing audit log action: ${expectedAction}`);
  }
});

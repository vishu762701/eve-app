import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { readdirSync, readFileSync } from "node:fs";
import { Hono } from "hono";
import { bannerRoutes } from "../src/routes/banners.ts";
import { pollRoutes } from "../src/routes/polls.ts";
import { broadcastRoutes } from "../src/routes/broadcasts.ts";
import { adminConfigRoutes } from "../src/routes/admin/adminConfig.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function wrapSqliteAsD1(sqlite) {
  return {
    prepare(sql) {
      const make = (values = []) => ({
        bind(...args) { return make(args); },
        execute() { const r = sqlite.prepare(sql).run(...values); return { meta: { changes: r.changes } }; },
        async run() { return this.execute(); },
        async first() { return sqlite.prepare(sql).get(...values) || null; },
        async all() { return { results: sqlite.prepare(sql).all(...values) }; },
      });
      return make();
    },
    async batch(statements) {
      sqlite.exec("BEGIN");
      try {
        const result = statements.map((s) => s.execute());
        sqlite.exec("COMMIT");
        return result;
      } catch (e) {
        sqlite.exec("ROLLBACK");
        throw e;
      }
    },
  };
}

test("GET /api/banners/:id/media supports Accept-Ranges, HTTP 206 Partial Content, and 416", async () => {
  const { sqlite, d1 } = isolatedD1();
  const originalFetch = globalThis.fetch;
  const videoBytes = new Uint8Array(64);
  for (let i = 0; i < videoBytes.length; i++) videoBytes[i] = i;

  try {
    sqlite.prepare(
      "INSERT INTO home_banners (id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active, media_type) VALUES (?,?,?,?,?,?,?,?)"
    ).run("vid-1", "/api/banners/vid-1/media", "banners/vid-1.mp4", 0, 1000, "admin@test", 1, "video");

    const r2Bucket = {
      async get(key) {
        if (key !== "banners/vid-1.mp4") return null;
        return {
          httpMetadata: { contentType: "video/mp4" },
          async arrayBuffer() { return videoBytes.buffer.slice(0); },
        };
      },
    };

    const app = new Hono();
    app.use("*", async (c, next) => {
      c.env = { DB: d1, EMOJI_BUCKET: r2Bucket };
      c.set("user", { uid: "student-1", email: "student@test", isAdmin: false });
      await next();
    });
    app.route("/api/banners", bannerRoutes);

    const fullRes = await app.request("/api/banners/vid-1/media");
    assert.equal(fullRes.status, 200);
    assert.equal(fullRes.headers.get("accept-ranges"), "bytes");
    assert.equal(fullRes.headers.get("content-length"), "64");

    const partRes = await app.request("/api/banners/vid-1/media", {
      headers: { Range: "bytes=10-19" },
    });
    assert.equal(partRes.status, 206);
    assert.equal(partRes.headers.get("accept-ranges"), "bytes");
    assert.equal(partRes.headers.get("content-range"), "bytes 10-19/64");
    assert.equal(partRes.headers.get("content-length"), "10");
    assert.deepEqual(Array.from(new Uint8Array(await partRes.arrayBuffer())), [10, 11, 12, 13, 14, 15, 16, 17, 18, 19]);

    const openEndRes = await app.request("/api/banners/vid-1/media", {
      headers: { Range: "bytes=60-" },
    });
    assert.equal(openEndRes.status, 206);
    assert.equal(openEndRes.headers.get("content-range"), "bytes 60-63/64");
    assert.deepEqual(Array.from(new Uint8Array(await openEndRes.arrayBuffer())), [60, 61, 62, 63]);

    const badRes = await app.request("/api/banners/vid-1/media", {
      headers: { Range: "bytes=100-120" },
    });
    assert.equal(badRes.status, 416);
    assert.equal(badRes.headers.get("content-range"), "bytes */64");
  } finally {
    globalThis.fetch = originalFetch;
    sqlite.close();
  }
});

test("Quiz creation, secrecy before vote, reveal on vote, and pre-migration PRAGMA fallback", async () => {
  const { sqlite, d1 } = isolatedD1();
  const adminEmail = "quiz-admin@example.test";
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(adminEmail, 1);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)")
    .run(adminEmail, JSON.stringify(["moderate_feedback"]), 1);

  const makeApp = (user) => {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.env = { DB: d1 };
      c.set("user", user);
      await next();
    });
    app.route("/api/polls", pollRoutes);
    return app;
  };

  try {
    const adminApp = makeApp({ uid: "admin-1", email: adminEmail, isAdmin: true });
    const studentApp = makeApp({ uid: "student-1", email: "s1@test", isAdmin: false });

    const createRes = await adminApp.request("/api/polls", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        question: "Article 21 relates to?",
        options: ["Equality", "Right to Life", "Property"],
        correctOptionIndex: 1,
        explanation: "Article 21 guarantees protection of life and personal liberty.",
      }),
    });
    assert.equal(createRes.status, 201);

    // Before voting: student sees quiz but NOT correctOptionIndex or explanation
    const beforeStudent = await (await studentApp.request("/api/polls/active")).json();
    assert.equal(beforeStudent.data.isQuiz, true);
    assert.equal(beforeStudent.data.correctOptionIndex, null);
    assert.equal(beforeStudent.data.isCorrect, null);
    assert.equal(beforeStudent.data.explanation, "");
    assert.equal(beforeStudent.data.userVote, null);

    // Admin sees answer & explanation immediately
    const beforeAdmin = await (await adminApp.request("/api/polls/active")).json();
    assert.equal(beforeAdmin.data.correctOptionIndex, 1);
    assert.match(beforeAdmin.data.explanation, /Article 21/);

    // Student votes option 1 (correct) -> revealed immediately
    const voteRes = await studentApp.request(`/api/polls/${beforeStudent.data.id}/vote`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ optionIndex: 1 }),
    });
    assert.equal(voteRes.status, 200);
    const voteBody = await voteRes.json();
    assert.equal(voteBody.data.isQuiz, true);
    assert.equal(voteBody.data.correctOptionIndex, 1);
    assert.equal(voteBody.data.isCorrect, true);
    assert.match(voteBody.data.explanation, /Article 21/);

    // Active endpoint now shows student's vote, isCorrect, correctOptionIndex & explanation
    const afterStudent = await (await studentApp.request("/api/polls/active")).json();
    assert.equal(afterStudent.data.userVote, 1);
    assert.equal(afterStudent.data.isCorrect, true);
    assert.equal(afterStudent.data.correctOptionIndex, 1);
    assert.match(afterStudent.data.explanation, /Article 21/);
  } finally {
    sqlite.close();
  }

  // Legacy pre-0037 schema without 0037 columns still succeeds via PRAGMA fallback
  const legacyDb = new DatabaseSync(":memory:");
  legacyDb.exec("PRAGMA foreign_keys=ON");
  const migrationsDir = new URL("../migrations/", import.meta.url);
  for (const file of readdirSync(migrationsDir).filter((f) => f.endsWith(".sql") && f < "0037").sort()) {
    legacyDb.exec(readFileSync(new URL(file, migrationsDir), "utf8"));
  }
  legacyDb.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(adminEmail, 1);
  legacyDb.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(adminEmail, JSON.stringify(["moderate_feedback"]), "", 1);
  const legacyApp = new Hono();
  legacyApp.use("*", async (c, next) => {
    c.env = { DB: wrapSqliteAsD1(legacyDb) };
    c.set("user", { uid: "admin-1", email: adminEmail, isAdmin: true });
    await next();
  });
  legacyApp.route("/api/polls", pollRoutes);
  const legacyRes = await legacyApp.request("/api/polls", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ question: "Legacy Q?", options: ["One", "Two"], correctOptionIndex: 0 }),
  });
  assert.equal(legacyRes.status, 201);
  legacyDb.close();
});

test("Broadcast animated sticker fields persist, validate, and serialize cleanly", async () => {
  const { sqlite, d1 } = isolatedD1();
  const adminEmail = "bcast-admin@example.test";
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(adminEmail, 1);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)")
    .run(adminEmail, JSON.stringify(["send_broadcasts"]), 1);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: d1 };
    c.set("user", { uid: "admin-1", email: adminEmail, isAdmin: true });
    await next();
  });
  app.route("/api/broadcasts", broadcastRoutes);

  try {
    const badRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "Notice",
        message: "Body",
        stickerDocId: "not-a-number",
      }),
    });
    assert.equal(badRes.status, 400);

    const okRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "Results Out",
        message: "Check your ranks [tg_emoji:5368324170671202286:🔥]",
        stickerDocId: "5368324170671202286",
        stickerAccessHash: "9876543210",
        stickerDcId: 2,
        stickerEmoji: "🎉",
        stickerSetId: "123456789",
        stickerSetAccessHash: "555666777",
        stickerMimeType: "application/x-tgsticker",
      }),
    });
    assert.equal(okRes.status, 201);

    const listRes = await app.request("/api/broadcasts");
    assert.equal(listRes.status, 200);
    const listBody = await listRes.json();
    assert.equal(listBody.data.length, 1);
    assert.equal(listBody.data[0].stickerDocId, "5368324170671202286");
    assert.equal(listBody.data[0].stickerAccessHash, "9876543210");
    assert.equal(listBody.data[0].stickerDcId, 2);
    assert.equal(listBody.data[0].stickerEmoji, "🎉");
    assert.equal(listBody.data[0].stickerSetId, "123456789");
    assert.equal(listBody.data[0].stickerSetAccessHash, "555666777");
    assert.equal(listBody.data[0].stickerMimeType, "application/x-tgsticker");

    // Empty-title emoji-only broadcast
    const emojiOnlyRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "",
        message: "[tg_emoji:5368324170671202286:🔥]",
      }),
    });
    assert.equal(emojiOnlyRes.status, 201);

    // Explicit general/All Users animated emoji-only payload (Phase 3 regression)
    const skullEmojiRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "",
        message: "[tg_emoji:5368324170671202286:💀]",
        type: "general",
        targetCategory: "All Users",
      }),
    });
    assert.equal(skullEmojiRes.status, 201);
    const skullEmojiBody = await skullEmojiRes.json();
    assert.equal(skullEmojiBody.data.title, "");
    assert.equal(skullEmojiBody.data.message, "[tg_emoji:5368324170671202286:💀]");

    // Empty-title sticker-only broadcast
    const stickerOnlyRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "",
        message: "",
        stickerDocId: "5368324170671202286",
        stickerAccessHash: "9876543210",
        stickerDcId: 2,
        stickerEmoji: "🚀",
      }),
    });
    assert.equal(stickerOnlyRes.status, 201);

    const listAfterRes = await app.request("/api/broadcasts");
    assert.equal(listAfterRes.status, 200);
    const listAfterBody = await listAfterRes.json();
    assert.equal(listAfterBody.data.length, 4);
    const emptyTitleRows = listAfterBody.data.filter(r => r.title === "");
    assert.equal(emptyTitleRows.length, 3);

    const auditRows = sqlite.prepare("SELECT description FROM admin_audit_log").all();
    const descriptions = auditRows.map(r => r.description);
    assert.ok(descriptions.some(d => d.includes("Announcement")), "expected Announcement audit fallback");
    assert.ok(descriptions.some(d => d.includes("Animated Sticker")), "expected Animated Sticker audit fallback");
    assert.ok(!descriptions.some(d => d.includes("''")), "must never log empty broadcast ''");
  } finally {
    sqlite.close();
  }
});

test("POST /api/broadcasts dispatches directly to linked Telegram channel via Bot API unless dispatchedToTelegram=true, and never bridges to virtual rooms", async () => {
  const { sqlite, d1 } = isolatedD1();
  const originalFetch = globalThis.fetch;
  const botCalls = [];
  globalThis.fetch = async (url, init) => {
    botCalls.push({ url: String(url), body: init?.body });
    return new Response(JSON.stringify({ ok: true, result: { message_id: 99 } }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };
  try {
    sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@test", 1);
    sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)")
      .run("owner@test", JSON.stringify(["send_broadcasts", "manage_exams", "manage_generated_tests", "manage_config_maintenance"]), 1);
    sqlite.prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?)"
    ).run(
      JSON.stringify({
        announcementChannelName: "EVE Official",
        officialTelegramChannelUsername: "@eve_official_chan",
      }),
      1000,
      "owner@test"
    );

    const app = new Hono();
    app.use("*", async (c, next) => {
      c.env = {
        DB: d1,
        OWNER_EMAILS: "owner@test",
        TELEGRAM_BOT_TOKEN: "123456:TEST_BOT_TOKEN",
      };
      c.set("user", { uid: "owner-1", email: "owner@test", isAdmin: true });
      await next();
    });
    app.route("/api/broadcasts", broadcastRoutes);

    // 1. Server fallback dispatches via Telegram Bot API sendMessage when dispatchedToTelegram is false/omitted
    const res = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "Alert <1>",
        message: "Live now [tg_emoji:5368324170671202286:🔥]",
      }),
    });
    assert.equal(res.status, 201);
    const body = await res.json();
    assert.equal(body.data.dispatchedToTelegram, true);
    assert.equal(botCalls.length, 1);
    assert.ok(botCalls[0].url.endsWith("/bot123456:TEST_BOT_TOKEN/sendMessage"));
    const sentPayload = JSON.parse(String(botCalls[0].body));
    assert.equal(sentPayload.chat_id, "@eve_official_chan");
    assert.ok(sentPayload.text.includes("Alert <1>"));
    assert.ok(sentPayload.text.includes("Live now 🔥"));

    // 2. When client already sent via Admin MTProto (dispatchedToTelegram=true), Bot API is NOT duplicated
    const dupRes = await app.request("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: "MTProto Sent",
        message: "Already delivered directly",
        dispatchedToTelegram: true,
      }),
    });
    assert.equal(dupRes.status, 201);
    const dupBody = await dupRes.json();
    assert.equal(dupBody.data.dispatchedToTelegram, true);
    assert.equal(botCalls.length, 1);

    // 3. Never bridge into virtual eve_room_messages
    const bridged = sqlite.prepare("SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = 'announcements'").get();
    assert.equal(Number(bridged.cnt || 0), 0);
  } finally {
    globalThis.fetch = originalFetch;
    sqlite.close();
  }
});

test("Avatar endpoints preserve fallback avatarUrl when preserveAvatarUrl=true updates playback mode", async () => {
  const { sqlite, d1 } = isolatedD1();
  const deletedKeys = [];
  const fakeBucket = {
    async delete(keys) {
      if (Array.isArray(keys)) deletedKeys.push(...keys);
      else deletedKeys.push(keys);
    },
  };
  try {
    sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@test", 1);
    sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)")
      .run("owner@test", JSON.stringify(["send_broadcasts", "manage_exams", "manage_generated_tests", "manage_config"]), 1);
    sqlite.prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?)"
    ).run(
      JSON.stringify({
        announcementChannelName: "Announcements",
        announcementChannelAvatarUrl: "/api/announcement-channel/avatar?key=channel-avatars%2Fchan.png",
        announcementChannelAvatarEmoji: "tg_anim:5368324170671202286:FF5A8FBB,FF3E709C",
      }),
      1000,
      "owner@test"
    );
    sqlite.prepare(
      "INSERT INTO exams (id, exam_name, time_limit_minutes, category, syllabus, question_count, negative_marking_text, negative_marking_value, avatar_url, avatar_emoji, avatar_color) VALUES (?,?,?,?,?,?,?,?,?,?,?)"
    ).run(
      "exam-1",
      "UPSC Prelims",
      60,
      "Civil",
      "",
      100,
      "-1/3",
      0.33,
      "/api/exams/exam-1/avatar?key=exam-avatars%2Fex.png",
      "tg_anim:5368324170671202286:FF5A8FBB",
      3
    );
    sqlite.prepare(
      "INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, avatar_url, avatar_emoji, avatar_color) VALUES (?,?,?,?,?,?,?,?,?,?,?)"
    ).run(
      "test-1",
      "exam-1",
      "UPSC Prelims",
      "Test 1",
      "Mock Test 1",
      1000,
      "live",
      25,
      "/api/generated-tests/test-1/avatar?key=test-avatars%2Ft1.png",
      "tg_anim:5368324170671202286:FF5A8FBB",
      2
    );

    const app = new Hono();
    app.use("*", async (c, next) => {
      c.env = { DB: d1, EMOJI_BUCKET: fakeBucket, OWNER_EMAILS: "owner@test" };
      c.set("user", { uid: "owner-1", email: "owner@test", isAdmin: true });
      await next();
    });
    app.route("/api/admin", adminConfigRoutes);
    app.route("/api/exams", examRoutes);
    app.route("/api/generated-tests", generatedTestRoutes);

    const chanRes = await app.request("/api/admin/announcement-channel/avatar", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        avatarEmoji: "tg_anim:5368324170671202286:FF5A8FBB,FF3E709C|2x",
        preserveAvatarUrl: true,
      }),
    });
    assert.equal(chanRes.status, 200);
    const chanBody = await chanRes.json();
    assert.equal(chanBody.data.announcementChannelAvatarUrl, "/api/announcement-channel/avatar?key=channel-avatars%2Fchan.png");
    assert.equal(chanBody.data.announcementChannelAvatarEmoji, "tg_anim:5368324170671202286:FF5A8FBB,FF3E709C|2x");

    const examRes = await app.request("/api/exams/exam-1/avatar", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        avatarEmoji: "tg_anim:5368324170671202286:FF5A8FBB|1x",
        preserveAvatarUrl: true,
      }),
    });
    assert.equal(examRes.status, 200);
    const examBody = await examRes.json();
    assert.equal(examBody.data.avatarUrl, "/api/exams/exam-1/avatar?key=exam-avatars%2Fex.png");
    assert.equal(examBody.data.avatarEmoji, "tg_anim:5368324170671202286:FF5A8FBB|1x");
    assert.equal(examBody.data.avatarColor, 3);

    const testRes = await app.request("/api/generated-tests/test-1/avatar", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        avatarEmoji: "tg_anim:5368324170671202286:FF5A8FBB|off",
        preserveAvatarUrl: true,
      }),
    });
    assert.equal(testRes.status, 200);
    const testBody = await testRes.json();
    assert.equal(testBody.data.avatarUrl, "/api/generated-tests/test-1/avatar?key=test-avatars%2Ft1.png");
    assert.equal(testBody.data.avatarEmoji, "tg_anim:5368324170671202286:FF5A8FBB|off");
    assert.equal(testBody.data.avatarColor, 2);
    assert.equal(deletedKeys.length, 0);
  } finally {
    sqlite.close();
  }
});

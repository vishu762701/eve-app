import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import { Hono } from "hono";
import { authMiddleware } from "../src/middleware/authMiddleware.ts";
import { roomRoutes } from "../src/routes/rooms.ts";
import { promoteDueScheduledRoomMessages } from "../src/services/roomScheduler.ts";
import {
  dispatchRoomMessagePush,
  dispatchUserNotificationPush,
  resetFcmAccessTokenCacheForTests,
} from "../src/util/fcmPush.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function createRoomsTestApp(d1, envOverrides = {}) {
  const activeUser = {
    uid: "owner-1",
    email: OWNER_EMAIL,
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUser);
    await next();
  });
  app.route("/api/rooms", roomRoutes);

  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, ...envOverrides };
  const req = (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, env, activeUser, req };
}

test("EVE Rooms Phase A: seeded announcements room syncs app_config branding and tracks unread/pin/lastMessage", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();

  await d1
    .prepare(
      `INSERT INTO app_content (id, title, body, updated_at, updated_by)
       VALUES ('app_config', 'App Configuration', ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET body = excluded.body, updated_at = excluded.updated_at`
    )
    .bind(
      JSON.stringify({
        announcement_channel_name: "EVE Official Channel",
        announcement_channel_avatar_url: "/api/announcement-channel/avatar?k=channel-avatars/logo.png",
        announcement_channel_avatar_emoji: "[tg_emoji:123:🔥]",
      }),
      now,
      OWNER_EMAIL
    )
    .run();

  const { activeUser, req } = createRoomsTestApp(d1);

  const listInitial = await req("/api/rooms");
  assert.equal(listInitial.status, 200);
  const initialBody = await listInitial.json();
  assert.equal(initialBody.success, true);
  assert.equal(initialBody.data.length, 1);
  assert.equal(initialBody.data[0].id, "announcements");
  assert.equal(initialBody.data[0].title, "EVE Official Channel");
  assert.equal(initialBody.data[0].avatarUrl, "/api/announcement-channel/avatar?k=channel-avatars/logo.png");
  assert.equal(initialBody.data[0].avatarEmoji, "[tg_emoji:123:🔥]");
  assert.equal(initialBody.data[0].unreadCount, 0);

  // Admin posts 2 messages and pins the first
  const post1 = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Welcome to EVE!" }),
  });
  assert.equal(post1.status, 201);
  const msg1 = (await post1.json()).data;

  const post2 = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "SSC Mock Test live now", isSilent: true, replyToMsgId: msg1.id }),
  });
  assert.equal(post2.status, 201);
  const msg2 = (await post2.json()).data;
  assert.equal(msg2.isSilent, true);
  assert.equal(msg2.replyPreview.id, msg1.id);

  const pinRes = await req(`/api/rooms/announcements/messages/${msg1.id}/pin`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ pinned: true }),
  });
  assert.equal(pinRes.status, 200);

  // Switch to student: sees 2 unread, pinnedMsgId = msg1.id, lastMessage = msg2
  activeUser.uid = "student-1";
  activeUser.email = "student1@eve.test";
  activeUser.isAdmin = false;

  const studentRooms = await (await req("/api/rooms")).json();
  assert.equal(studentRooms.data[0].unreadCount, 2);
  assert.equal(studentRooms.data[0].pinnedMsgId, msg1.id);
  assert.equal(studentRooms.data[0].lastMessage.id, msg2.id);

  // Student marks msg1 read and views both -> unread becomes 1, views increment
  const readRes = await req("/api/rooms/announcements/read", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ lastReadMsgId: msg1.id, viewedMsgIds: [msg1.id, msg2.id] }),
  });
  assert.equal(readRes.status, 200);
  const readJson = await readRes.json();
  assert.equal(readJson.data.lastReadMsgId, msg1.id);
  assert.equal(readJson.data.unreadCount, 1);
  assert.equal(readJson.data.viewsCounts[String(msg1.id)], 1);
  assert.equal(readJson.data.viewsCounts[String(msg2.id)], 1);
});

test("EVE Rooms Phase A: RBAC gates channel writes to send_broadcasts and supports edit, soft-delete, search & pagination", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind("mod@eve.test", now)
    .run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, 'Mod', ?)")
    .bind("mod@eve.test", JSON.stringify(["view_analytics_logs"]), now)
    .run();

  const { activeUser, req } = createRoomsTestApp(d1);

  // Owner creates 3 messages (one scheduled in future)
  const m1 = (await (await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Alpha notice" }),
  })).json()).data;

  const m2 = (await (await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Beta exam schedule" }),
  })).json()).data;

  const sched = (await (await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Future secret post", scheduledAt: now + 3600_000 }),
  })).json()).data;
  assert.equal(sched.status, "scheduled");

  // Admin without send_broadcasts is rejected
  activeUser.uid = "mod-1";
  activeUser.email = "mod@eve.test";
  activeUser.isAdmin = true;
  assert.equal((await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Unauthorized" }),
  })).status, 403);

  // Student is rejected on write/edit/delete/pin and cannot see scheduled posts even with includeScheduled=1
  activeUser.uid = "student-1";
  activeUser.email = "student@eve.test";
  activeUser.isAdmin = false;
  assert.equal((await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Student post" }),
  })).status, 403);
  assert.equal((await req(`/api/rooms/announcements/messages/${m1.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Tampered" }),
  })).status, 403);
  assert.equal((await req(`/api/rooms/announcements/messages/${m1.id}`, { method: "DELETE" })).status, 403);
  assert.equal((await req(`/api/rooms/announcements/messages/${m1.id}/pin`, { method: "POST" })).status, 403);

  const studentHist = await (await req("/api/rooms/announcements/messages?includeScheduled=1&limit=1")).json();
  assert.equal(studentHist.data.messages.length, 1);
  assert.equal(studentHist.data.messages[0].id, m2.id);
  assert.equal(studentHist.data.hasMore, true);
  assert.equal(studentHist.data.nextBeforeId, m2.id);

  const page2 = await (await req(`/api/rooms/announcements/messages?beforeId=${studentHist.data.nextBeforeId}&limit=10`)).json();
  assert.equal(page2.data.messages.length, 1);
  assert.equal(page2.data.messages[0].id, m1.id);
  assert.equal(page2.data.hasMore, false);

  const searchRes = await (await req("/api/rooms/announcements/messages?q=Beta")).json();
  assert.equal(searchRes.data.messages.length, 1);
  assert.equal(searchRes.data.messages[0].id, m2.id);

  // Owner edits & soft-deletes m1 (when pinned, pin clears)
  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;

  await req(`/api/rooms/announcements/messages/${m1.id}/pin`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ pinned: true }),
  });

  const editRes = await req(`/api/rooms/announcements/messages/${m1.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Alpha notice (updated)" }),
  });
  assert.equal(editRes.status, 200);
  const edited = (await editRes.json()).data;
  assert.equal(edited.text, "Alpha notice (updated)");
  assert.ok(edited.editedAt > 0);

  const delRes = await req(`/api/rooms/announcements/messages/${m1.id}`, { method: "DELETE" });
  assert.equal(delRes.status, 200);

  const afterDel = await (await req("/api/rooms/announcements/messages?includeScheduled=1")).json();
  assert.equal(afterDel.data.pinnedMsgId, 0);
  assert.deepEqual(
    afterDel.data.messages.map((m) => m.id),
    [sched.id, m2.id]
  );

  // Verify audit log entries were persisted
  const auditCount = await d1.prepare("SELECT COUNT(*) as cnt FROM admin_audit_log").first();
  assert.ok(Number(auditCount.cnt) >= 5);
});

test("EVE Rooms Phase A: reactions, quiz answer hiding/reveal, non-quiz poll revote, and delta /events sync", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();

  const { activeUser, req } = createRoomsTestApp(d1);

  const quizRes = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      text: "Daily Polity Quiz",
      mediaType: "poll",
      poll: {
        question: "Which Article guarantees Right to Equality?",
        options: ["Article 14", "Article 19", "Article 21"],
        isQuiz: true,
        correctOptionIndex: 0,
        explanation: "Article 14 guarantees equality before the law.",
      },
    }),
  });
  assert.equal(quizRes.status, 201);
  const quizMsg = (await quizRes.json()).data;

  const pollRes = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      mediaType: "poll",
      poll: {
        question: "Preferred live revision slot?",
        options: ["Morning", "Evening"],
        isQuiz: false,
      },
    }),
  });
  assert.equal(pollRes.status, 201);
  const pollMsg = (await pollRes.json()).data;

  // Baseline event seq before student interactions
  const baselineEvents = await (await req("/api/rooms/announcements/events?after=0")).json();
  const cursorSeq = baselineEvents.data.latestSeq;
  assert.ok(cursorSeq >= 2);

  // Switch to student: quiz answer and explanation MUST be hidden before voting
  activeUser.uid = "student-1";
  activeUser.email = "student1@eve.test";
  activeUser.isAdmin = false;

  const beforeVoteHist = await (await req("/api/rooms/announcements/messages")).json();
  const hiddenQuiz = beforeVoteHist.data.messages.find((m) => m.id === quizMsg.id);
  assert.equal(hiddenQuiz.poll.correctOptionIndex, null);
  assert.equal(hiddenQuiz.poll.explanation, "");
  assert.equal(hiddenQuiz.poll.myVote, null);

  // Student votes on quiz -> reveals answer & explanation; second vote on quiz returns 409
  const voteQuiz = await req(`/api/rooms/announcements/messages/${quizMsg.id}/vote`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ optionIndex: 0 }),
  });
  assert.equal(voteQuiz.status, 200);
  const voteQuizJson = await voteQuiz.json();
  assert.equal(voteQuizJson.data.poll.myVote, 0);
  assert.equal(voteQuizJson.data.poll.correctOptionIndex, 0);
  assert.equal(voteQuizJson.data.poll.isCorrect, true);
  assert.equal(voteQuizJson.data.poll.explanation, "Article 14 guarantees equality before the law.");

  const dupQuizVote = await req(`/api/rooms/announcements/messages/${quizMsg.id}/vote`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ optionIndex: 1 }),
  });
  assert.equal(dupQuizVote.status, 409);

  // Non-quiz poll supports revote and retract
  const votePoll1 = await (await req(`/api/rooms/announcements/messages/${pollMsg.id}/vote`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ optionIndex: 0 }),
  })).json();
  assert.deepEqual(votePoll1.data.poll.optionCounts, [1, 0]);

  const votePoll2 = await (await req(`/api/rooms/announcements/messages/${pollMsg.id}/vote`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ optionIndex: 1 }),
  })).json();
  assert.deepEqual(votePoll2.data.poll.optionCounts, [0, 1]);

  // Multi-emoji reactions toggle
  const r1 = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "👍" }),
  })).json();
  const r2 = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "🔥" }),
  })).json();
  assert.deepEqual(r1.data.reactions.myReactions, ["👍"]);
  assert.deepEqual(r2.data.reactions.myReactions, ["👍", "🔥"]);
  assert.deepEqual(r2.data.reactions.counts, { "👍": 1, "🔥": 1 });

  const rToggleOff = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "👍" }),
  })).json();
  assert.deepEqual(rToggleOff.data.reactions.myReactions, ["🔥"]);
  assert.deepEqual(rToggleOff.data.reactions.counts, { "🔥": 1 });

  // Delta sync from cursorSeq returns only the new events + hydrated messages
  const deltaRes = await req(`/api/rooms/announcements/events?after=${cursorSeq}`);
  assert.equal(deltaRes.status, 200);
  const delta = (await deltaRes.json()).data;
  assert.ok(delta.events.length >= 6);
  assert.ok(delta.events.every((e) => e.seq > cursorSeq));
  assert.ok(delta.messagesById[String(quizMsg.id)].reactions.counts["🔥"] === 1);
  assert.ok(delta.nextAfterSeq > cursorSeq);

  // Multi-user reactions: Student A reacts ❤️, Student B sees ❤️ 1 (myReactions=[]),
  // Student B adds ❤️ -> ❤️ 2 (myReactions=["❤️"]), Student B removes ❤️ -> ❤️ 1 leaving Student A intact.
  const prevUser = { ...activeUser };
  activeUser.uid = "student-a";
  activeUser.email = "studenta@eve.test";
  activeUser.isAdmin = false;

  const reactUserA = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "❤️", action: "add" }),
  })).json();
  assert.equal(reactUserA.data.reactions.counts["❤️"], 1);
  assert.deepEqual(reactUserA.data.reactions.myReactions, ["❤️"]);

  activeUser.uid = "student-b";
  activeUser.email = "studentb@eve.test";
  activeUser.isAdmin = false;

  const listAsB = await (await req("/api/rooms/announcements/messages?limit=10")).json();
  const msgAsB = listAsB.data.messages.find((m) => m.id === quizMsg.id);
  assert.equal(msgAsB.reactions.counts["❤️"], 1);
  assert.deepEqual(msgAsB.reactions.myReactions, []);

  const reactUserB = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "❤️", action: "add" }),
  })).json();
  assert.equal(reactUserB.data.reactions.counts["❤️"], 2);
  assert.deepEqual(reactUserB.data.reactions.myReactions, ["❤️"]);

  activeUser.uid = "student-a";
  activeUser.email = "studenta@eve.test";
  const deltaAsA = await (await req(`/api/rooms/announcements/events?after=${delta.nextAfterSeq}`)).json();
  assert.equal(deltaAsA.data.messagesById[String(quizMsg.id)].reactions.counts["❤️"], 2);
  assert.deepEqual(deltaAsA.data.messagesById[String(quizMsg.id)].reactions.myReactions, ["❤️"]);

  activeUser.uid = "student-b";
  activeUser.email = "studentb@eve.test";
  const removeUserB = await (await req(`/api/rooms/announcements/messages/${quizMsg.id}/react`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ emoji: "❤️", action: "remove" }),
  })).json();
  assert.equal(removeUserB.data.reactions.counts["❤️"], 1);
  assert.deepEqual(removeUserB.data.reactions.myReactions, []);

  activeUser.uid = "student-a";
  activeUser.email = "studenta@eve.test";
  const deltaAsAAfter = await (await req(`/api/rooms/announcements/events?after=${deltaAsA.data.nextAfterSeq}`)).json();
  assert.equal(deltaAsAAfter.data.messagesById[String(quizMsg.id)].reactions.counts["❤️"], 1);
  assert.deepEqual(deltaAsAAfter.data.messagesById[String(quizMsg.id)].reactions.myReactions, ["❤️"]);

  Object.assign(activeUser, prevUser);
});

test("EVE Rooms Phase A: media upload via AssetStorage, cron promotion, and FCM push hook", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token) VALUES (?, ?, ?, ?, ?, ?)")
    .bind("u-fcm-1", "s1@eve.test", "Student One", now, now, "fcm-token-abc")
    .run();

  const storedObjects = new Map();
  const mockBucket = {
    async put(key, data, opts) {
      storedObjects.set(key, { bytes: new Uint8Array(data), contentType: opts?.httpMetadata?.contentType });
    },
    async get(key) {
      const item = storedObjects.get(key);
      if (!item) return null;
      return {
        arrayBuffer: async () => item.bytes.buffer.slice(item.bytes.byteOffset, item.bytes.byteOffset + item.bytes.byteLength),
        httpMetadata: { contentType: item.contentType },
      };
    },
    async delete(keys) {
      for (const k of keys) storedObjects.delete(k);
    },
  };

  const { req } = createRoomsTestApp(d1, { EMOJI_BUCKET: mockBucket });

  // Valid PNG header bytes
  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52]);
  const pngB64 = Buffer.from(pngBytes).toString("base64");

  const mediaPost = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      text: "Exam Timetable",
      mediaType: "photo",
      base64: pngB64,
      mimeType: "image/png",
      fileName: "timetable.png",
    }),
  });
  assert.equal(mediaPost.status, 201);
  const mediaMsg = (await mediaPost.json()).data;
  assert.ok(mediaMsg.mediaUrl.startsWith(`/api/rooms/announcements/messages/${mediaMsg.id}/media`));

  const streamRes = await req(mediaMsg.mediaUrl);
  assert.equal(streamRes.status, 200);
  assert.equal(streamRes.headers.get("content-type"), "image/png");
  const streamedBytes = new Uint8Array(await streamRes.arrayBuffer());
  assert.deepEqual(streamedBytes, pngBytes);

  // Schedule a message and simulate due promotion in cron
  const schedRes = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      text: "Scheduled Result Alert",
      scheduledAt: now + 60_000,
    }),
  });
  assert.equal(schedRes.status, 201);
  const schedMsg = (await schedRes.json()).data;
  assert.equal(schedMsg.status, "scheduled");

  const promotedCount = await promoteDueScheduledRoomMessages({ DB: d1 }, now + 120_000);
  assert.equal(promotedCount, 1);

  const promotedRow = await d1.prepare("SELECT status FROM eve_room_messages WHERE id = ?").bind(schedMsg.id).first();
  assert.equal(promotedRow.status, "sent");

  // FCM push hook: skips silent, sends non-silent via HTTP v1 when service account configured
  const silentResult = await dispatchRoomMessagePush(
    { DB: d1, FCM_SERVICE_ACCOUNT_JSON: "" },
    { roomId: "announcements", roomTitle: "Announcements", msgId: mediaMsg.id, previewText: "Hi", isSilent: true }
  );
  assert.equal(silentResult.skippedReason, "silent_message");

  const unconfiguredResult = await dispatchRoomMessagePush(
    { DB: d1, FCM_SERVICE_ACCOUNT_JSON: "" },
    { roomId: "announcements", roomTitle: "Announcements", msgId: mediaMsg.id, previewText: "Hi", isSilent: false }
  );
  assert.equal(unconfiguredResult.skippedReason, "fcm_not_configured");

  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const pem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const saJson = JSON.stringify({
    project_id: "eve-mock-test",
    client_email: "fcm@eve-mock-test.iam.gserviceaccount.com",
    private_key: pem,
  });

  resetFcmAccessTokenCacheForTests();
  const fetchCalls = [];
  const mockFetch = async (url, init) => {
    fetchCalls.push({ url: String(url), body: init?.body ? String(init.body) : "" });
    if (String(url).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "mock-oauth-token", expires_in: 3600 }), { status: 200 });
    }
    return new Response(JSON.stringify({ name: "projects/eve-mock-test/messages/1" }), { status: 200 });
  };

  const fcmRes = await dispatchRoomMessagePush(
    { DB: d1, FCM_SERVICE_ACCOUNT_JSON: saJson },
    { roomId: "announcements", roomTitle: "EVE Announcements", msgId: mediaMsg.id, previewText: "Exam Timetable", mediaType: "photo", isSilent: false },
    mockFetch
  );
  assert.equal(fcmRes.attempted, 1);
  assert.equal(fcmRes.sent, 1);
  assert.equal(fcmRes.failed, 0);
  assert.equal(fetchCalls.length, 2);
  assert.ok(fetchCalls[1].url.includes("fcm.googleapis.com/v1/projects/eve-mock-test/messages:send"));
  assert.ok(fetchCalls[1].body.includes("fcm-token-abc"));
});

test("EVE Rooms Phase A: POST /media & public GET /media support HTTP Range 206 and RBAC/key guards", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();

  const storedObjects = new Map();
  const mockBucket = {
    async put(key, data, opts) {
      storedObjects.set(key, { bytes: new Uint8Array(data), contentType: opts?.httpMetadata?.contentType });
    },
    async get(key) {
      const item = storedObjects.get(key);
      if (!item) return null;
      return {
        arrayBuffer: async () => item.bytes.buffer.slice(item.bytes.byteOffset, item.bytes.byteOffset + item.bytes.byteLength),
        httpMetadata: { contentType: item.contentType },
      };
    },
    async delete(keys) {
      for (const k of keys) storedObjects.delete(k);
    },
  };

  const { activeUser, req } = createRoomsTestApp(d1, { EMOJI_BUCKET: mockBucket });

  // Student cannot upload to /media
  activeUser.uid = "student-1";
  activeUser.email = "s@eve.test";
  activeUser.isAdmin = false;
  const studentUpload = await req("/api/rooms/announcements/media", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      mediaType: "voice",
      base64: Buffer.from(new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8])).toString("base64"),
      mimeType: "audio/ogg",
    }),
  });
  assert.equal(studentUpload.status, 403);

  // Owner uploads voice clip
  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;
  const voiceBytes = new Uint8Array([10, 20, 30, 40, 50, 60, 70, 80, 90, 100]);
  const uploadRes = await req("/api/rooms/announcements/media", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      mediaType: "voice",
      base64: Buffer.from(voiceBytes).toString("base64"),
      mimeType: "audio/ogg",
      fileName: "note.ogg",
    }),
  });
  assert.equal(uploadRes.status, 201);
  const uploadJson = (await uploadRes.json()).data;
  assert.ok(uploadJson.url.startsWith("/api/rooms/announcements/media?k="));
  assert.equal(uploadJson.mimeType, "audio/ogg");

  // Public unauthenticated request through authMiddleware succeeds for GET /api/rooms/:roomId/media with HTTP 206 Range
  const publicApp = new Hono();
  publicApp.use("/api/*", authMiddleware);
  publicApp.route("/api/rooms", roomRoutes);
  const publicEnv = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, EMOJI_BUCKET: mockBucket, FIREBASE_PROJECT_ID: "eve-mock-test" };

  const rangeRes = await publicApp.fetch(
    new Request(`https://example.test${uploadJson.url}`, {
      headers: { Range: "bytes=2-5" },
    }),
    publicEnv,
    {}
  );
  assert.equal(rangeRes.status, 206);
  assert.equal(rangeRes.headers.get("content-range"), "bytes 2-5/10");
  assert.deepEqual(new Uint8Array(await rangeRes.arrayBuffer()), new Uint8Array([30, 40, 50, 60]));

  const outOfRangeRes = await publicApp.fetch(
    new Request(`https://example.test${uploadJson.url}`, {
      headers: { Range: "bytes=99-120" },
    }),
    publicEnv,
    {}
  );
  assert.equal(outOfRangeRes.status, 416);

  // Cross-room / traversal key rejected
  const badKeyRes = await publicApp.fetch(
    new Request("https://example.test/api/rooms/announcements/media?k=room-media/other/file.ogg"),
    publicEnv,
    {}
  );
  assert.equal(badKeyRes.status, 400);
});

test("EVE Rooms: per-student /api/rooms/announcements/mute isolates notifications and GET messages orders descending by (createdAt, id)", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, fcm_token, created_at, last_active) VALUES (?, ?, ?, ?, ?, ?)")
    .bind("student-1", "s1@eve.test", "Student 1", "fcm_tok_1", now, now)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, fcm_token, created_at, last_active) VALUES (?, ?, ?, ?, ?, ?)")
    .bind("student-2", "s2@eve.test", "Student 2", "fcm_tok_2", now, now)
    .run();

  const { activeUser, req } = createRoomsTestApp(d1);

  // Student-1 mutes announcements notifications -> only student-1 is muted
  activeUser.uid = "student-1";
  activeUser.email = "s1@eve.test";
  activeUser.isAdmin = false;
  const muteRes = await req("/api/rooms/announcements/mute", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ muted: true }),
  });
  assert.equal(muteRes.status, 200);
  const muteJson = (await muteRes.json()).data;
  assert.equal(muteJson.roomId, "announcements");
  assert.equal(muteJson.userId, "student-1");
  assert.equal(muteJson.muted, true);

  // Verify FCM dispatch sends ONLY to student-2
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const pkPem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const saJson = JSON.stringify({
    project_id: "eve-test-proj",
    client_email: "fcm@eve-test.iam.gserviceaccount.com",
    private_key: pkPem,
  });
  const sentTokens = [];
  resetFcmAccessTokenCacheForTests();
  const pushResult = await dispatchRoomMessagePush(
    { DB: d1, FCM_SERVICE_ACCOUNT_JSON: saJson },
    { roomId: "announcements", roomTitle: "Announcements", msgId: 1, previewText: "Exam alert" },
    async (url, init) => {
      if (String(url).includes("oauth2.googleapis.com")) {
        return new Response(JSON.stringify({ access_token: "ya29.test", expires_in: 3600 }), { status: 200 });
      }
      const parsed = JSON.parse(String(init?.body || "{}"));
      sentTokens.push(parsed.message?.token);
      return new Response(JSON.stringify({ name: "projects/eve-test-proj/messages/1" }), { status: 200 });
    }
  );
  assert.equal(pushResult.sent, 1);
  assert.deepEqual(sentTokens, ["fcm_tok_2"]);

  // Verify older-id / newer-createdAt ordering & monotonic max_ts floor on POST
  await d1
    .prepare(
      `INSERT INTO eve_room_messages (room_id, sender_uid, sender_name, text, status, created_at)
       VALUES ('announcements', 'owner-1', 'Owner', 'Dec 6 notice', 'sent', ?)`
    )
    .bind(now + 100_000)
    .run();
  await d1
    .prepare(
      `INSERT INTO eve_room_messages (room_id, sender_uid, sender_name, text, status, created_at)
       VALUES ('announcements', 'owner-1', 'Owner', 'Dec 3 notice', 'sent', ?)`
    )
    .bind(now - 200_000)
    .run();

  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;
  const newPost = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Latest notice" }),
  });
  assert.equal(newPost.status, 201);
  const newMsg = (await newPost.json()).data;
  assert.ok(newMsg.createdAt >= now + 100_000);

  const hist = await (await req("/api/rooms/announcements/messages?limit=10")).json();
  assert.deepEqual(
    hist.data.messages.map((m) => m.text),
    ["Latest notice", "Dec 6 notice", "Dec 3 notice"]
  );
});

test("EVE Rooms: PUT settings (hideDateHeaders, chatTheme, wallpaperUrl) and DELETE clear chat work with RBAC", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();

  const { activeUser, req } = createRoomsTestApp(d1);

  // Admin updates settings (hideDateHeaders, chatTheme, wallpaperUrl)
  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;

  const badWp = await req("/api/rooms/announcements", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ settings: { wallpaperUrl: "javascript:alert(1)" } }),
  });
  assert.equal(badWp.status, 400);

  const setThemeRes = await req("/api/rooms/announcements", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      settings: {
        hideDateHeaders: true,
        chatTheme: "🦄",
        wallpaperUrl: "/api/rooms/announcements/media?key=room-media%2Fannouncements%2Fwp.jpg",
      },
    }),
  });
  assert.equal(setThemeRes.status, 200);
  const setThemeBody = await setThemeRes.json();
  assert.equal(setThemeBody.data.settings.hideDateHeaders, true);
  assert.equal(setThemeBody.data.settings.chatTheme, "🦄");
  assert.match(setThemeBody.data.settings.wallpaperUrl, /^\/api\/rooms\/announcements\/media/);

  // Partial update preserves existing settings keys
  const clearWpRes = await req("/api/rooms/announcements", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ settings: { wallpaperUrl: "" } }),
  });
  assert.equal(clearWpRes.status, 200);
  const clearWpBody = await clearWpRes.json();
  assert.equal(clearWpBody.data.settings.hideDateHeaders, true);
  assert.equal(clearWpBody.data.settings.chatTheme, "🦄");
  assert.equal(clearWpBody.data.settings.wallpaperUrl, "");

  // Post a message & pin it before testing Clear Chat
  const postRes = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: "Notice to clear" }),
  });
  assert.equal(postRes.status, 201);
  const msgId = (await postRes.json()).data.id;

  const pinRes = await req(`/api/rooms/announcements/messages/${msgId}/pin`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ pinned: true }),
  });
  assert.equal(pinRes.status, 200);

  // Student cannot Clear Chat (403) or mutate room settings (403)
  activeUser.uid = "student-1";
  activeUser.email = "student@eve.test";
  activeUser.isAdmin = false;
  const studentClear = await req("/api/rooms/announcements/messages", { method: "DELETE" });
  assert.equal(studentClear.status, 403);
  const studentSettings = await req("/api/rooms/announcements", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ settings: { hideDateHeaders: false, chatTheme: "💎" } }),
  });
  assert.equal(studentSettings.status, 403);

  // Events endpoint reflects saved settings
  const evBefore = await (await req("/api/rooms/announcements/events?after=0")).json();
  assert.equal(evBefore.data.settings.hideDateHeaders, true);
  assert.equal(evBefore.data.settings.chatTheme, "🦄");

  // Admin clears all chat history -> soft-deletes messages, clears pin, emits clear_history event
  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;
  const adminClear = await req("/api/rooms/announcements/messages", { method: "DELETE" });
  assert.equal(adminClear.status, 200);
  const adminClearBody = await adminClear.json();
  assert.ok(adminClearBody.data.deletedCount >= 1);

  const histAfter = await (await req("/api/rooms/announcements/messages?limit=10")).json();
  assert.equal(histAfter.data.messages.length, 0);
  assert.equal(histAfter.data.room.pinnedMsgId, 0);
  assert.equal(histAfter.data.room.settings.hideDateHeaders, true);

  const evAfter = await (await req("/api/rooms/announcements/events?after=0")).json();
  assert.ok(evAfter.data.events.some((e) => e.eventType === "clear_history"));
});

test("EVE Rooms: mute and unmute work against migrated schema with zero runtime DDL", async () => {
  const { sqlite, d1 } = isolatedD1();
  const now = Date.now();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, fcm_token, created_at, last_active) VALUES (?, ?, ?, ?, ?, ?)")
    .bind("student-1", "s1@eve.test", "Student 1", "fcm_tok_1", now, now)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, fcm_token, created_at, last_active) VALUES (?, ?, ?, ?, ?, ?)")
    .bind("student-2", "s2@eve.test", "Student 2", "fcm_tok_2", now, now)
    .run();

  // Confirm migration 0050 already created eve_room_notification_mutes before any request
  const tableExists = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'eve_room_notification_mutes'")
    .get();
  assert.equal(tableExists?.name, "eve_room_notification_mutes");

  // Reject any runtime DDL during mute/unmute
  const ddlStatements = [];
  const wrappedDb = {
    prepare(sql) {
      if (/\b(CREATE|ALTER|DROP)\b/i.test(sql)) {
        ddlStatements.push(sql);
      }
      return d1.prepare(sql);
    },
    batch(statements) {
      return d1.batch(statements);
    },
  };

  const { activeUser, req } = createRoomsTestApp(wrappedDb);
  activeUser.uid = "student-1";
  activeUser.email = "s1@eve.test";
  activeUser.isAdmin = false;

  const muteRes = await req("/api/rooms/announcements/mute", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ muted: true, durationSeconds: 3600 }),
  });
  assert.equal(muteRes.status, 200);
  const muteData = (await muteRes.json()).data;
  assert.equal(muteData.muted, true);
  assert.ok(muteData.mutedUntil > now);

  const mutedRow = await d1
    .prepare("SELECT muted, muted_until FROM eve_room_notification_mutes WHERE room_id = ? AND user_id = ?")
    .bind("announcements", "student-1")
    .first();
  assert.equal(mutedRow?.muted, 1);
  assert.equal(mutedRow?.muted_until, muteData.mutedUntil);

  const unmuteRes = await req("/api/rooms/announcements/mute", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ muted: false }),
  });
  assert.equal(unmuteRes.status, 200);
  const unmuteData = (await unmuteRes.json()).data;
  assert.equal(unmuteData.muted, false);
  assert.equal(unmuteData.mutedUntil, 0);

  const unmutedRow = await d1
    .prepare("SELECT muted, muted_until FROM eve_room_notification_mutes WHERE room_id = ? AND user_id = ?")
    .bind("announcements", "student-1")
    .first();
  assert.equal(unmutedRow?.muted, 0);
  assert.equal(unmutedRow?.muted_until, 0);
  assert.deepEqual(ddlStatements, []);
});

test("EVE Rooms: Announcements strictly rejects non-admin students for stickers, GIFs, media, polls, and disabled comments", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();
  await d1.prepare(
    `INSERT OR IGNORE INTO eve_rooms (
       id, slug, room_type, title, description, comments_enabled, created_at, updated_at
     ) VALUES ('announcements', 'announcements', 'channel', 'Announcements', 'Official updates', 0, ?, ?)
     ON CONFLICT(id) DO UPDATE SET comments_enabled = 0, updated_at = excluded.updated_at`
  ).bind(now, now).run();

  // Even if a non-admin student has an elevated row in eve_room_members, announcements stays admin-only.
  await d1.prepare(
    `INSERT INTO eve_room_members (room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at)
     VALUES ('announcements', 'student-tamper', 'Tamper Student', 'admin', '{}', 0, 0, ?)`
  ).bind(now).run();

  const { activeUser, req } = createRoomsTestApp(d1);

  // 1. Owner posts a seed announcement + sticker successfully
  activeUser.uid = "owner-1";
  activeUser.email = OWNER_EMAIL;
  activeUser.isAdmin = true;

  const ownerPostRes = await req("/api/rooms/announcements/messages", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      mediaType: "sticker",
      mediaMeta: { stickerDocId: "99887766", stickerEmoji: "🔥" },
    }),
  });
  assert.equal(ownerPostRes.status, 201);
  const ownerMsg = (await ownerPostRes.json()).data;

  // 2. Non-admin student (including tampered eve_room_members role) is rejected 403 across all send/media endpoints
  activeUser.uid = "student-tamper";
  activeUser.email = "tamper@eve.test";
  activeUser.isAdmin = false;

  const studentRoomRes = await req("/api/rooms/announcements");
  assert.equal(studentRoomRes.status, 200);
  const studentRoom = (await studentRoomRes.json()).data;
  assert.equal(studentRoom.canSend, false);
  assert.equal(studentRoom.myRole, "member");
  assert.equal(studentRoom.myPermissions.canSendMessages, false);
  assert.equal(studentRoom.myPermissions.canSendMedia, false);
  assert.equal(studentRoom.myPermissions.canSendPolls, false);

  const attempts = [
    ["/api/rooms/announcements/messages", { text: "Student text" }],
    ["/api/rooms/announcements/messages", { mediaType: "sticker", mediaMeta: { stickerDocId: "12345", stickerEmoji: "😀" } }],
    ["/api/rooms/announcements/messages", { mediaType: "gif", base64: "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", mimeType: "image/gif" }],
    ["/api/rooms/announcements/messages", { mediaType: "poll", poll: { question: "Q?", options: ["A", "B"] } }],
    [`/api/rooms/announcements/messages/${ownerMsg.id}/comments`, { text: "Disabled comment" }],
    ["/api/rooms/announcements/media", { mediaType: "sticker", mimeType: "application/x-tgsticker", base64: "H4sIAAAAAAAAAwMAAAAAAAAAAAA=" }],
    ["/api/rooms/announcements/media", { mediaType: "photo", mimeType: "image/png", base64: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=" }],
  ];

  for (const [path, payload] of attempts) {
    const res = await req(path, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    assert.equal(res.status, 403, `Expected 403 for student POST ${path} (${JSON.stringify(payload)})`);
  }

  // Multipart media upload to /api/rooms/announcements/media is also 403 for students
  const form = new FormData();
  form.set("mediaType", "sticker");
  form.set("file", new Blob([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], { type: "application/x-tgsticker" }), "sticker.tgs");
  const mpRes = await req("/api/rooms/announcements/media", { method: "POST", body: form });
  assert.equal(mpRes.status, 403);
});

test("FCM dispatchUserNotificationPush targets deduplicated active student tokens and gracefully skips when unconfigured", async () => {
  const { sqlite, d1 } = isolatedD1();
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("u1", "StudentOne@eve.app", "Student 1", now, now, "tok-user-1", 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("u2", "studenttwo@eve.app", "Student 2", now, now, "tok-user-2", 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("u3", "disabled@eve.app", "Disabled", now, now, "tok-disabled", 1);
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("u4", "notoken@eve.app", "No Token", now, now, "", 0);

  // Graceful no-op when FCM_SERVICE_ACCOUNT_JSON is absent
  const unconfigured = await dispatchUserNotificationPush(
    { FCM_SERVICE_ACCOUNT_JSON: "" },
    d1,
    { userEmails: ["studentone@eve.app"], title: "Question Fixed", body: "Updated!" }
  );
  assert.equal(unconfigured.sent, 0);
  assert.equal(unconfigured.skipped, true);

  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const pem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const saJson = JSON.stringify({
    project_id: "eve-mock-test",
    client_email: "fcm@eve-mock-test.iam.gserviceaccount.com",
    private_key: pem,
  });

  // Graceful no-op when targeted users have no active tokens
  const noTokens = await dispatchUserNotificationPush(
    { FCM_SERVICE_ACCOUNT_JSON: saJson },
    d1,
    { userEmails: ["disabled@eve.app", "notoken@eve.app"], title: "Test", body: "Body" }
  );
  assert.equal(noTokens.sent, 0);
  assert.equal(noTokens.skipped, true);

  resetFcmAccessTokenCacheForTests();
  const fcmBodies = [];
  const mockFetch = async (url, init) => {
    if (String(url).includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "mock-oauth-user", expires_in: 3600 }), { status: 200 });
    }
    fcmBodies.push(JSON.parse(String(init?.body || "{}")));
    return new Response(JSON.stringify({ name: "projects/eve-mock-test/messages/1" }), { status: 200 });
  };

  const sentRes = await dispatchUserNotificationPush(
    { FCM_SERVICE_ACCOUNT_JSON: saJson },
    d1,
    {
      userEmails: ["studentone@eve.app", "STUDENTONE@eve.app", "studenttwo@eve.app", "disabled@eve.app"],
      title: "Question Fixed • SSC CGL",
      body: "Answer key corrected.",
      data: { type: "eve_report_resolution", reportId: "rep-1" },
    },
    mockFetch
  );
  assert.equal(sentRes.skipped, false);
  assert.equal(sentRes.attempted, 2);
  assert.equal(sentRes.sent, 2);
  assert.equal(sentRes.failed, 0);
  assert.deepEqual(sentRes.notifiedEmails.sort(), ["studentone@eve.app", "studenttwo@eve.app"]);
  assert.equal(fcmBodies.length, 2);
  assert.deepEqual(fcmBodies.map((b) => b.message.token).sort(), ["tok-user-1", "tok-user-2"]);
  assert.equal(fcmBodies[0].message.notification.title, "Question Fixed • SSC CGL");
  assert.equal(fcmBodies[0].message.data.reportId, "rep-1");
});

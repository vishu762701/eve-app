import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { roomRoutes } from "../src/routes/rooms.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function createTestHarness() {
  const { d1 } = isolatedD1();
  const activeUser = {
    uid: "owner-1",
    email: OWNER_EMAIL,
    displayName: "EVE Admin",
    isAdmin: true,
    emailVerified: true,
  };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUser);
    await next();
  });
  app.route("/api/rooms", roomRoutes);

  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };
  const req = (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {});
  const jsonReq = (path, method, body) =>
    req(path, {
      method,
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
  const setUser = (uid, email, displayName, isAdmin) => {
    activeUser.uid = uid;
    activeUser.email = email;
    activeUser.displayName = displayName;
    activeUser.isAdmin = isAdmin;
  };
  return { d1, env, activeUser, req, jsonReq, setUser };
}

test("EVE Rooms Phase B & C: Room CRUD, protected announcements, direct visibility", async () => {
  const { d1, jsonReq, req, setUser } = createTestHarness();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, Date.now()).run();

  // Default announcements cannot be deleted
  const delDefault = await req("/api/rooms/announcements", { method: "DELETE" });
  assert.equal(delDefault.status, 403);

  // Student cannot create rooms
  setUser("stu-1", "stu1@eve.test", "Student One", false);
  const stuCreate = await jsonReq("/api/rooms", "POST", { roomType: "group", title: "Unauthorized Group" });
  assert.equal(stuCreate.status, 403);

  // Admin creates a study group and a direct room
  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  const grpRes = await jsonReq("/api/rooms", "POST", {
    roomType: "group",
    title: "SSC CGL Doubt Group",
    description: "Discuss Maths & Reasoning",
    slowModeSeconds: 30,
    commentsEnabled: true,
  });
  assert.equal(grpRes.status, 201);
  const grp = (await grpRes.json()).data;
  assert.equal(grp.roomType, "group");
  assert.equal(grp.slowModeSeconds, 30);
  assert.equal(grp.commentsEnabled, true);

  const dmRes = await jsonReq("/api/rooms", "POST", {
    roomType: "direct",
    title: "Mentor DM",
    memberUserIds: ["stu-1"],
  });
  assert.equal(dmRes.status, 201);
  const dm = (await dmRes.json()).data;

  // stu-1 sees announcements, group, and DM; stu-2 cannot see or read Mentor DM
  setUser("stu-1", "stu1@eve.test", "Student One", false);
  const list1 = await (await req("/api/rooms")).json();
  assert.equal(list1.data.length, 3);

  setUser("stu-2", "stu2@eve.test", "Student Two", false);
  const list2 = await (await req("/api/rooms")).json();
  assert.equal(list2.data.length, 2);
  const dmMsgsBlocked = await req(`/api/rooms/${dm.id}/messages`);
  assert.equal(dmMsgsBlocked.status, 403);

  // Update and delete custom group
  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  const updRes = await jsonReq(`/api/rooms/${grp.id}`, "PUT", { title: "SSC CGL Quant Hub", slowModeSeconds: 10 });
  assert.equal(updRes.status, 200);
  assert.equal((await updRes.json()).data.title, "SSC CGL Quant Hub");

  const delRes = await req(`/api/rooms/${dm.id}`, { method: "DELETE" });
  assert.equal(delRes.status, 200);
});

test("EVE Rooms Phase B & C: Granular permissions, albums, gif, slow mode 429, mute & ban", async () => {
  const { d1, jsonReq, req, setUser } = createTestHarness();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, Date.now()).run();

  const grpRes = await jsonReq("/api/rooms", "POST", {
    roomType: "group",
    title: "Mains Prep Group",
    slowModeSeconds: 60,
    defaultPermissions: {
      canSendMessages: true,
      canSendMedia: false,
      canSendPolls: false,
      canPinMessages: false,
      canInviteUsers: true,
    },
  });
  const grp = (await grpRes.json()).data;

  // Admin sends album (groupedId) + GIF (admins bypass slow mode & default restrictions)
  const a1 = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", {
    text: "Diagram 1",
    mediaType: "photo",
    mediaUrl: "https://example.test/1.jpg",
    groupedId: 9001,
  });
  assert.equal(a1.status, 201);
  assert.equal((await a1.json()).data.groupedId, 9001);

  const a2 = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", {
    text: "Solution GIF",
    mediaType: "gif",
    mediaUrl: "https://example.test/anim.mp4",
    groupedId: 9001,
  });
  assert.equal(a2.status, 201);

  // Student tries media / poll when restricted -> 403; text works once then 429 SLOW_MODE_ACTIVE
  setUser("stu-1", "stu1@eve.test", "Aarav", false);
  const mediaBlocked = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", {
    mediaType: "gif",
    mediaUrl: "https://example.test/x.gif",
  });
  assert.equal(mediaBlocked.status, 403);

  const pollBlocked = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", {
    poll: { question: "Q?", options: ["A", "B"] },
  });
  assert.equal(pollBlocked.status, 403);

  const firstText = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", { text: "First doubt!" });
  assert.equal(firstText.status, 201);
  const firstMsg = (await firstText.json()).data;
  assert.equal(firstMsg.senderName, "Aarav");
  assert.equal(firstMsg.senderUid, "stu-1");

  const rapidSecond = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", { text: "Second fast!" });
  assert.equal(rapidSecond.status, 429);
  const rapidBody = await rapidSecond.json();
  assert.equal(rapidBody.code, "SLOW_MODE_ACTIVE");
  assert.ok(rapidBody.retryAfterSeconds > 0 && rapidBody.retryAfterSeconds <= 60);

  // Mute stu-1 -> even single post blocked; unmute + relax slow mode -> works; ban -> read & write 403
  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  await jsonReq(`/api/rooms/${grp.id}`, "PUT", { slowModeSeconds: 0 });
  const muteRes = await jsonReq(`/api/rooms/${grp.id}/members/stu-1/mute`, "POST", { durationSeconds: 3600 });
  assert.equal(muteRes.status, 200);

  setUser("stu-1", "stu1@eve.test", "Aarav", false);
  const mutedPost = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", { text: "Should fail muted" });
  assert.equal(mutedPost.status, 403);

  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  await jsonReq(`/api/rooms/${grp.id}/members/stu-1/mute`, "POST", { durationSeconds: 0 });

  setUser("stu-1", "stu1@eve.test", "Aarav", false);
  const unmutedPost = await jsonReq(`/api/rooms/${grp.id}/messages`, "POST", { text: "Unmuted now!" });
  assert.equal(unmutedPost.status, 201);

  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  const banRes = await jsonReq(`/api/rooms/${grp.id}/members/stu-1`, "PUT", { role: "banned" });
  assert.equal(banRes.status, 200);

  setUser("stu-1", "stu1@eve.test", "Aarav", false);
  assert.equal((await req(`/api/rooms/${grp.id}/messages`)).status, 403);
  const listBanned = await (await req("/api/rooms")).json();
  assert.equal(listBanned.data.some((r) => r.id === grp.id), false);
});

test("EVE Rooms Phase B & C: Invites join flow, comments thread on announcements, and admin log", async () => {
  const { d1, jsonReq, req, setUser } = createTestHarness();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, Date.now()).run();

  // Enable comments on announcements and create a post
  await jsonReq("/api/rooms/announcements", "PUT", { commentsEnabled: true });
  const postRes = await jsonReq("/api/rooms/announcements/messages", "POST", { text: "Exam dates released!" });
  assert.equal(postRes.status, 201);
  const postMsg = (await postRes.json()).data;

  // Student cannot post top-level in announcements (403) BUT CAN post a comment!
  setUser("stu-1", "stu1@eve.test", "Priya", false);
  const topBlocked = await jsonReq("/api/rooms/announcements/messages", "POST", { text: "Top spam" });
  assert.equal(topBlocked.status, 403);

  const commentRes = await jsonReq(`/api/rooms/announcements/messages/${postMsg.id}/comments`, "POST", {
    text: "Thanks for the update!",
  });
  assert.equal(commentRes.status, 201);
  const commentBody = await commentRes.json();
  assert.equal(commentBody.commentsCount, 1);
  assert.equal(commentBody.data.threadTopMsgId, postMsg.id);

  // Main feed only contains postMsg (with commentsCount = 1), not the comment as a top-level item
  const feedRes = await (await req("/api/rooms/announcements/messages")).json();
  assert.equal(feedRes.data.messages.length, 1);
  assert.equal(feedRes.data.messages[0].commentsCount, 1);

  const threadRes = await (await req(`/api/rooms/announcements/messages/${postMsg.id}/comments`)).json();
  assert.equal(threadRes.data.commentsCount, 1);
  assert.equal(threadRes.data.comments.length, 1);
  assert.equal(threadRes.data.comments[0].text, "Thanks for the update!");

  // Invite lifecycle on a private DM/group + revoke + usage limit
  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  const grpRes = await jsonReq("/api/rooms", "POST", { roomType: "group", title: "Invite Only Batch" });
  const grp = (await grpRes.json()).data;

  const invRes = await jsonReq(`/api/rooms/${grp.id}/invites`, "POST", { title: "Batch 1", usageLimit: 1 });
  assert.equal(invRes.status, 201);
  const invite = (await invRes.json()).data;

  setUser("stu-1", "stu1@eve.test", "Priya", false);
  const joinOk = await req(`/api/rooms/join/${invite.code}`, { method: "POST" });
  assert.equal(joinOk.status, 200);
  assert.equal((await joinOk.json()).data.member.role, "member");

  setUser("stu-2", "stu2@eve.test", "Rohan", false);
  const joinLimit = await req(`/api/rooms/join/${invite.code}`, { method: "POST" });
  assert.equal(joinLimit.status, 409);

  // Admin log visible to admin only (student 403)
  const stuLog = await req(`/api/rooms/${grp.id}/admin-log`);
  assert.equal(stuLog.status, 403);

  setUser("owner-1", OWNER_EMAIL, "EVE Admin", true);
  const revokeRes = await req(`/api/rooms/${grp.id}/invites/${invite.code}`, { method: "DELETE" });
  assert.equal(revokeRes.status, 200);

  const logRes = await (await req(`/api/rooms/${grp.id}/admin-log`)).json();
  assert.equal(logRes.success, true);
  const actions = logRes.data.map((e) => e.action);
  assert.ok(actions.includes("ROOM_CREATED"));
  assert.ok(actions.includes("INVITE_CREATED"));
  assert.ok(actions.includes("INVITE_REVOKED"));
});

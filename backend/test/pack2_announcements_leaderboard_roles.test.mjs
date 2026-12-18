import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import { Hono } from "hono";
import { broadcastRoutes } from "../src/routes/broadcasts";
import { pollRoutes } from "../src/routes/polls";
import { roomRoutes } from "../src/routes/rooms";
import { syncRoutes } from "../src/routes/sync";
import { leaderboardRoutes } from "../src/routes/leaderboard";
import { adminRoutes } from "../src/routes/admin.ts";
import { isUserAdmin, getAdminPermissions } from "../src/auth";
import { queryTargetedRoomPushTokens } from "../src/util/audience";

const OWNER_EMAIL = "owner@eve.test";
const MIGRATIONS_DIR = new URL("../migrations/", import.meta.url);

class Pack2LocalD1 {
  sqlite = new DatabaseSync(":memory:");
  batchTail = Promise.resolve();
  failBatchSqlMatch = "";

  constructor(apply0055 = true) {
    this.sqlite.exec("PRAGMA foreign_keys = OFF");
    const files = readdirSync(MIGRATIONS_DIR)
      .filter((x) => x.endsWith(".sql"))
      .sort()
      .filter((x) => apply0055 || !x.startsWith("0055_"));
    for (const file of files) {
      this.sqlite.exec(readFileSync(new URL(file, MIGRATIONS_DIR), "utf8"));
    }
    if (apply0055) {
      this.sqlite.exec(
        `INSERT INTO admins (email, created_at, is_owner, is_suspended, expires_at)
         VALUES ('${OWNER_EMAIL}', 1000, 1, 0, 0)
         ON CONFLICT(email) DO UPDATE SET is_owner = 1, is_suspended = 0, expires_at = 0`
      );
    } else {
      this.sqlite.exec(
        `INSERT OR IGNORE INTO admins (email, created_at) VALUES ('${OWNER_EMAIL}', 1000)`
      );
    }
    this.sqlite.exec(
      `INSERT OR IGNORE INTO eve_rooms (id, slug, room_type, title, description, created_at, updated_at)
       VALUES ('announcements', 'announcements', 'channel', 'EVE Announcements', 'Official Updates', 1000, 1000)`
    );
  }

  prepare(sql) {
    const db = this;
    return {
      params: [],
      bind(...args) {
        this.params = args;
        return this;
      },
      async first() {
        await db.batchTail;
        return db.sqlite.prepare(sql).get(...this.params) ?? null;
      },
      async all() {
        await db.batchTail;
        return { results: db.sqlite.prepare(sql).all(...this.params), success: true };
      },
      async run() {
        await db.batchTail;
        return this.execute();
      },
      execute() {
        if (db.failBatchSqlMatch && sql.includes(db.failBatchSqlMatch)) {
          throw new Error("Injected batch failure");
        }
        const info = db.sqlite.prepare(sql).run(...this.params);
        return {
          success: true,
          meta: {
            changes: Number(info.changes),
            last_row_id: info.lastInsertRowid !== undefined ? Number(info.lastInsertRowid) : 0,
          },
        };
      },
    };
  }

  async batch(stmts) {
    const prev = this.batchTail;
    let release;
    this.batchTail = new Promise((r) => {
      release = r;
    });
    await prev;
    this.sqlite.exec("BEGIN");
    try {
      const out = [];
      for (const s of stmts) {
        out.push(s.execute());
      }
      this.sqlite.exec("COMMIT");
      return out;
    } catch (err) {
      this.sqlite.exec("ROLLBACK");
      throw err;
    } finally {
      release();
    }
  }
}

function makeApp(d1, userProvider, envExtras = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    const u = typeof userProvider === "function" ? userProvider() : userProvider;
    c.set("user", u);
    await next();
  });
  app.route("/api/broadcasts", broadcastRoutes);
  app.route("/api/polls", pollRoutes);
  app.route("/api/rooms", roomRoutes);
  app.route("/api/sync", syncRoutes);
  app.route("/api/leaderboard", leaderboardRoutes);
  app.route("/api/admin", adminRoutes);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, ...envExtras };
  return (path, method = "GET", body) =>
    app.fetch(
      new Request(`https://example.test${path}`, {
        method,
        headers: { "Content-Type": "application/json", "X-Eve-Client": "2" },
        body: body !== undefined ? JSON.stringify(body) : undefined,
      }),
      env,
      {}
    );
}

test("0055 migration idempotently backfills legacy polls, poll_votes, and notifications into announcements room", () => {
  const db = new Pack2LocalD1(false);
  try {
    db.sqlite.exec(
      `INSERT INTO polls (id, question, options_json, active, created_at, ends_at, created_by, is_quiz, correct_option_index, explanation)
       VALUES ('legacy-poll-1', 'Capital of India?', '["Delhi","Mumbai"]', 1, 5000, 0, '${OWNER_EMAIL}', 1, 0, 'New Delhi is the capital.')`
    );
    db.sqlite.exec(
      `INSERT INTO poll_votes (poll_id, user_id, option_index, voted_at)
       VALUES ('legacy-poll-1', 'stu-1', 0, 5100)`
    );
    db.sqlite.exec(
      `INSERT INTO notifications (id, title, message, sent_at, sent_by, type, target_category, is_pinned, status)
       VALUES ('legacy-notif-1', 'Notice', 'Read carefully', 6000, '${OWNER_EMAIL}', 'general', 'All Users', 1, 'sent')`
    );

    const migration0055 = readFileSync(new URL("0055_pack2_announcements_leaderboard_roles.sql", MIGRATIONS_DIR), "utf8");
    db.sqlite.exec(migration0055);
    // Verify DML backfill block is idempotent when re-executed
    const dmlStart = migration0055.indexOf("INSERT INTO eve_room_messages");
    const dmlEnd = migration0055.indexOf("-- 2.");
    if (dmlStart >= 0 && dmlEnd > dmlStart) {
      db.sqlite.exec(migration0055.slice(dmlStart, dmlEnd));
    }

    const roomPolls = db.sqlite.prepare("SELECT * FROM eve_room_messages WHERE legacy_poll_id = 'legacy-poll-1'").all();
    assert.equal(roomPolls.length, 1);
    assert.equal(roomPolls[0].media_type, "poll");
    assert.equal(roomPolls[0].room_id, "announcements");

    const roomVotes = db.sqlite.prepare("SELECT * FROM eve_room_poll_votes WHERE msg_id = ?").all(roomPolls[0].id);
    assert.equal(roomVotes.length, 1);
    assert.equal(roomVotes[0].user_id, "stu-1");
    assert.equal(roomVotes[0].option_index, 0);

    const roomNotifs = db.sqlite.prepare("SELECT * FROM eve_room_messages WHERE legacy_broadcast_id = 'legacy-notif-1'").all();
    assert.equal(roomNotifs.length, 1);
    assert.equal(roomNotifs[0].text.includes("Read carefully"), true);

    const ownerRow = db.sqlite.prepare("SELECT is_owner, is_suspended FROM admins WHERE email = 'pronlike9@gmail.com'").get();
    assert.equal(Number(ownerRow.is_owner), 1);
    assert.equal(Number(ownerRow.is_suspended), 0);
  } finally {
    db.sqlite.close();
  }
});

test("canonical room poll engine: atomic batch on create & vote, pre-vote secrecy, 500-char explanation, admin accuracyPercent", async () => {
  const db = new Pack2LocalD1(true);
  try {
    const adminReq = makeApp(db, { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true });
    const studentReq = makeApp(db, { uid: "stu-1", email: "s1@test.com", isAdmin: false });
    const student2Req = makeApp(db, { uid: "stu-2", email: "s2@test.com", isAdmin: false });
    const longExplanation = "A".repeat(480);

    // Rollback check if announcements mirror insert fails
    db.failBatchSqlMatch = "INSERT INTO eve_room_messages";
    const failRes = await adminReq("/api/polls", "POST", {
      question: "Should rollback?",
      options: ["Yes", "No"],
      isQuiz: true,
      correctOptionIndex: 0,
    });
    assert.equal(failRes.status >= 500, true);
    assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM polls").get().n, 0);
    db.failBatchSqlMatch = "";

    // Valid quiz creation bridges atomically into eve_room_messages
    const createRes = await adminReq("/api/polls", "POST", {
      question: "Largest ocean?",
      options: ["Pacific", "Atlantic", "Indian"],
      isQuiz: true,
      correctOptionIndex: 0,
      explanation: longExplanation,
      isSilent: true,
    });
    assert.equal(createRes.status, 201);
    const created = (await createRes.json()).data;
    assert.ok(created.roomMsgId > 0);
    assert.equal(created.explanation.length, 480);

    // Student reads before voting: answer key and explanation MUST stay secret!
    const preRoomRes = await studentReq("/api/rooms/announcements/messages?tab=quizzes");
    assert.equal(preRoomRes.status, 200);
    const preRoomMsgs = (await preRoomRes.json()).data.messages;
    assert.equal(preRoomMsgs.length, 1);
    assert.equal(preRoomMsgs[0].mediaType, "poll");
    assert.equal(preRoomMsgs[0].poll.correctOptionIndex, null);
    assert.equal(preRoomMsgs[0].poll.explanation, "");
    assert.equal(preRoomMsgs[0].poll.myVote, null);

    const prePollsRes = await studentReq("/api/polls");
    const prePolls = (await prePollsRes.json()).data;
    assert.equal(prePolls[0].correctOptionIndex ?? null, null);
    assert.equal(prePolls[0].explanation, "");

    // Student 1 votes correctly via canonical room vote endpoint
    const vote1Res = await studentReq(`/api/rooms/announcements/messages/${created.roomMsgId}/vote`, "POST", {
      optionIndex: 0,
    });
    assert.equal(vote1Res.status, 200);
    const vote1Body = await vote1Res.json();
    assert.equal(vote1Body.data.poll.myVote, 0);
    assert.equal(vote1Body.data.poll.correctOptionIndex, 0);
    assert.equal(vote1Body.data.poll.explanation, longExplanation);

    // Duplicate vote by Student 1 is rejected
    const dupRes = await studentReq(`/api/rooms/announcements/messages/${created.roomMsgId}/vote`, "POST", {
      optionIndex: 1,
    });
    assert.equal(dupRes.status, 409);

    // Atomicity: one poll_voted event committed for stu-1 vote
    const evs = db.sqlite.prepare("SELECT * FROM eve_room_events WHERE room_id = 'announcements' AND event_type = 'poll_voted'").all();
    assert.equal(evs.length, 1);

    // Student 2 votes wrongly via /api/polls/:id/vote
    const vote2Res = await student2Req(`/api/polls/${created.id}/vote`, "POST", { optionIndex: 1 });
    assert.equal(vote2Res.status, 200);

    // Admin sees aggregated live totalVotes=2 & accuracyPercent=50 (1 of 2 correct)
    const adminPolls = (await (await adminReq("/api/polls")).json()).data;
    assert.equal(adminPolls[0].totalVotes, 2);
    assert.equal(adminPolls[0].accuracyPercent, 50);

    // Student 2 deleting quiz forbidden (403); admin deleting removes from both polls & eve_room_messages atomically
    assert.equal((await studentReq(`/api/polls/${created.id}`, "DELETE")).status, 403);
    assert.equal((await adminReq(`/api/polls/${created.id}`, "DELETE")).status, 200);
    assert.equal(db.sqlite.prepare("SELECT COUNT(*) AS n FROM polls").get().n, 0);
    assert.equal(db.sqlite.prepare("SELECT status FROM eve_room_messages WHERE id = ?").get(created.roomMsgId).status, "deleted");
  } finally {
    db.sqlite.close();
  }
});

test("server-enforced audience targeting, pin expiry, sync filtering, and FCM token targeting", async () => {
  const db = new Pack2LocalD1(true);
  try {
    const now = Date.now();
    db.sqlite.exec(
      `INSERT INTO users (id, email, display_name, fcm_token, created_at, last_active) VALUES
        ('free-user', 'free@test.com', 'Free User', 'tok-free', 1, ${now}),
        ('prem-user', 'prem@test.com', 'Prem User', 'tok-prem', 1, ${now}),
        ('exam-user', 'exam@test.com', 'Exam User', 'tok-exam', 1, ${now})`
    );
    db.sqlite.exec(
      `INSERT INTO premium_entitlements (user_id, plan_id, status, is_lifetime, activated_at, created_at, updated_at)
       VALUES ('prem-user', 'pro', 'ACTIVE', 1, ${now}, ${now}, ${now})`
    );
    db.sqlite.exec(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count)
       VALUES ('upsc-1', 'UPSC Prelim', 'Civil', 60, 100)`
    );
    db.sqlite.exec(
      `INSERT INTO attempts (id, user_id, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds)
       VALUES ('att-seed', 'exam-user', 'upsc-1', 'UPSC Prelim', 'Civil', 50, 100, 50, 20, 30, ${now}, 120)`
    );

    const adminReq = makeApp(db, { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true });
    const freeReq = makeApp(db, { uid: "free-user", email: "free@test.com", isAdmin: false });
    const premReq = makeApp(db, { uid: "prem-user", email: "prem@test.com", isAdmin: false });
    const examReq = makeApp(db, { uid: "exam-user", email: "exam@test.com", isAdmin: false });

    // Create 4 broadcasts covering All, Free Only, Premium Only, Specific Exam
    assert.equal((await adminReq("/api/broadcasts", "POST", { title: "B-All", message: "All msg", targetCategory: "All Users" })).status, 201);
    assert.equal((await adminReq("/api/broadcasts", "POST", { title: "B-Free", message: "Free msg", targetCategory: "Free Only" })).status, 201);
    const premPostRes = await adminReq("/api/broadcasts", "POST", {
      title: "B-Prem",
      message: "Prem msg",
      targetCategory: "Premium Only",
      pinned: true,
      pinnedUntil: now + 600_000,
    });
    assert.equal(premPostRes.status, 201);
    const premPost = (await premPostRes.json()).data;

    assert.equal(
      (
        await adminReq("/api/broadcasts", "POST", {
          title: "B-Exam",
          message: "UPSC only",
          targetCategory: "Specific Exam",
          targetExamId: "upsc-1",
          isSilent: true,
        })
      ).status,
      201
    );

    const premRoomBody = (await (await premReq("/api/rooms/announcements/messages")).json()).data;
    const premMsgs = premRoomBody.messages.map((m) => m.text);
    assert.equal(premMsgs.some((t) => t.includes("B-Prem")), true);
    assert.equal(premMsgs.some((t) => t.includes("B-Free")), false);
    // Active future pin is returned cleanly before expiry
    assert.equal(Boolean(premRoomBody.pinnedMessage), true);
    assert.equal(premRoomBody.pinnedMessage.text.includes("B-Prem"), true);

    // Simulate pin TTL expiry elapsing (read-time expiry without cron)
    db.sqlite.prepare("UPDATE eve_rooms SET pinned_until = ? WHERE id = 'announcements'").run(now - 1000);
    db.sqlite.prepare("UPDATE notifications SET pinned_until = ? WHERE id = ?").run(now - 1000, premPost.id);
    const afterExpBody = (await (await premReq("/api/rooms/announcements/messages")).json()).data;
    assert.equal(afterExpBody.pinnedMessage, null);
    const premBroadcastsAfterExp = (await (await premReq("/api/broadcasts")).json()).data;
    const premBcastRow = premBroadcastsAfterExp.find((b) => b.id === premPost.id);
    assert.equal(premBcastRow.isPinned, false);

    const freeMsgs = (await (await freeReq("/api/rooms/announcements/messages")).json()).data.messages.map((m) => m.text);
    assert.equal(freeMsgs.some((t) => t.includes("B-All")), true);
    assert.equal(freeMsgs.some((t) => t.includes("B-Free")), true);
    assert.equal(freeMsgs.some((t) => t.includes("B-Prem")), false);
    assert.equal(freeMsgs.some((t) => t.includes("B-Exam")), false);

    const examMsgs = (await (await examReq("/api/rooms/announcements/messages")).json()).data.messages.map((m) => m.text);
    assert.equal(examMsgs.some((t) => t.includes("B-Exam")), true);

    // Media & event access deny non-eligible students (403)
    const premRow = db.sqlite.prepare("SELECT id, room_msg_id FROM notifications WHERE title = 'B-Prem'").get();
    db.sqlite.prepare("UPDATE notifications SET media_key = 'broadcast-media/secret.jpg' WHERE id = ?").run(premRow.id);
    assert.equal((await freeReq(`/api/broadcasts/${premRow.id}/media`)).status, 403);
    assert.equal((await freeReq(`/api/rooms/announcements/messages/${premRow.room_msg_id}/media`)).status, 403);

    // Targeted events should only leak eligible room messages
    const freeEvents = (await (await freeReq("/api/rooms/announcements/events?since=0")).json()).data.events;
    assert.equal(freeEvents.some((e) => Number(e.msgId) === Number(premRow.room_msg_id)), false);

    // Sync endpoint does not crash and exposes announcements count filtered
    assert.equal((await freeReq("/api/sync")).status, 200);

    // FCM push query targets strictly eligible devices
    const premTokens = await queryTargetedRoomPushTokens(db, "announcements", "Premium Only", "");
    assert.deepEqual(premTokens, ["tok-prem"]);
    const examTokens = await queryTargetedRoomPushTokens(db, "announcements", "Specific Exam", "upsc-1");
    assert.deepEqual(examTokens, ["tok-exam"]);
    const allTokens = await queryTargetedRoomPushTokens(db, "announcements", "All Users", "");
    assert.equal(allTokens.length, 3);
  } finally {
    db.sqlite.close();
  }
});

test("leaderboard periods (all_time/weekly/monthly), quiz isolation, rankDelta, showRankDelta gate, and opaque publicId", async () => {
  const db = new Pack2LocalD1(true);
  try {
    const now = Date.now();
    const day = 86400_000;
    db.sqlite.exec(
      `INSERT INTO users (id, email, display_name, created_at, last_active) VALUES
        ('uid-alpha-secret', 'a@test.com', 'Aarav', 1, ${now}),
        ('uid-beta-secret', 'b@test.com', 'Diya', 1, ${now})`
    );
    db.sqlite.exec(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count)
       VALUES ('ex1', 'Mock Exam 1', 'SSC', 60, 100)`
    );
    // All-time + Monthly + Weekly mock attempts:
    // Both have attempts in current 7d window (Aarav 70, Diya 90)
    // Plus an older weekly attempt 10 days ago where Aarav had 95 (above Diya)
    db.sqlite.exec(
      `INSERT INTO attempts (id, user_id, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds) VALUES
        ('att1', 'uid-alpha-secret', 'ex1', 'Mock Exam 1', 'SSC', 70, 100, 70, 10, 20, ${now - day}, 300),
        ('att2', 'uid-beta-secret', 'ex1', 'Mock Exam 1', 'SSC', 90, 100, 90, 5, 5, ${now - 2 * day}, 280),
        ('att3', 'uid-alpha-secret', 'ex1', 'Mock Exam 1', 'SSC', 95, 100, 95, 2, 3, ${now - 10 * day}, 290)`
    );
    db.sqlite.exec(
      `INSERT INTO leaderboard (id, exam_id, exam_name, user_id, display_name, score, total, time_taken_seconds, timestamp) VALUES
        ('lb1', 'ex1', 'Mock Exam 1', 'uid-alpha-secret', 'Aarav', 95, 100, 290, ${now - 10 * day}),
        ('lb2', 'ex1', 'Mock Exam 1', 'uid-beta-secret', 'Diya', 90, 100, 280, ${now - 2 * day})`
    );
    // Quiz poll votes must NEVER affect leaderboard mock-test scores/ranks!
    db.sqlite.exec(
      `INSERT INTO polls (id, question, options_json, active, created_at, is_quiz, correct_option_index)
       VALUES ('q1', 'Test Q', '["A","B"]', 1, ${now}, 1, 0)`
    );
    db.sqlite.exec(
      `INSERT INTO poll_votes (poll_id, user_id, option_index, voted_at)
       VALUES ('q1', 'uid-alpha-secret', 0, ${now})`
    );

    const stuReq = makeApp(db, { uid: "uid-alpha-secret", email: "a@test.com", isAdmin: false });
    const adminReq = makeApp(db, { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true });

    // Weekly period: Aarav=70 (rank 2), Diya=90 (rank 1); previous week Aarav=95 vs Diya=none -> delta computed, nextRankScoreGap=20
    const weeklyRes = await stuReq("/api/leaderboard?examId=ex1&period=weekly&includeStats=1");
    assert.equal(weeklyRes.status, 200);
    const weekly = await weeklyRes.json();
    assert.equal(weekly.period, "weekly");
    assert.equal(weekly.showRankDelta, true);
    assert.equal(weekly.data.length, 2);
    assert.equal(weekly.data[0].displayName, "Diya");
    assert.equal(weekly.data[0].rank, 1);
    assert.equal(weekly.data[0].score, 90);
    // Privacy: raw Firebase UIDs MUST NEVER appear in public leaderboard JSON!
    const rawJson = JSON.stringify(weekly);
    assert.equal(rawJson.includes("uid-alpha-secret"), false);
    assert.equal(rawJson.includes("uid-beta-secret"), false);
    assert.ok(weekly.data[0].publicId.startsWith("pub_"));
    assert.equal(weekly.data[0].userId, weekly.data[0].publicId);
    assert.ok(weekly.stats.selfPublicId.startsWith("pub_"));
    assert.equal(weekly.stats.myRank, 2);
    assert.equal(weekly.stats.myScore, 70);
    assert.equal(weekly.stats.nextRankScoreGap, 20);
    assert.equal(weekly.stats.nextRankTargetRank, 1);

    // All-time period: Aarav highest is 95 (rank 1), unaffected by quiz votes!
    const allTime = await (await stuReq("/api/leaderboard?examId=ex1&period=all_time")).json();
    assert.equal(allTime.data[0].displayName, "Aarav");
    assert.equal(allTime.data[0].score, 95);

    // Admin disables Show Rank Delta via /api/admin/leaderboard-theme
    const themeToggleRes = await adminReq("/api/admin/leaderboard-theme", "POST", {
      scope: "global",
      showLeaderboardRankDelta: false,
      theme: {},
    });
    assert.equal(themeToggleRes.status, 200);
    const weeklyHiddenDelta = await (await stuReq("/api/leaderboard?examId=ex1&period=weekly&includeStats=1")).json();
    assert.equal(weeklyHiddenDelta.showRankDelta, false);
    assert.equal(weeklyHiddenDelta.data[0].rankDelta, null);
    assert.equal(weeklyHiddenDelta.stats.myRankDelta, null);

    // Admin inspection resolves opaque pub_... ID cleanly
    const targetPublicId = weekly.data[1].publicId;
    const userInspectRes = await adminReq(`/api/admin/users/${targetPublicId}`);
    assert.equal(userInspectRes.status, 200);
    const inspected = (await userInspectRes.json()).data;
    assert.equal(inspected.id, "uid-alpha-secret");
  } finally {
    db.sqlite.close();
  }
});

test("DB-backed Owner, last-owner protection, emergency OWNER_EMAILS recovery, expires_at & is_suspended enforcement", async () => {
  const db = new Pack2LocalD1(true);
  const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
  try {
    const adminReq = makeApp(db, { uid: "owner-uid", email: OWNER_EMAIL, isAdmin: true }, { OWNER_EMAILS: OWNER_EMAIL });

    // Delegate Admin: presets available on /admins list, owner assigns expiry + suspend
    const addRes = await adminReq("/api/admin/admins", "POST", {
      email: "mod@test.com",
      rights: ["moderate_feedback"],
      customTitle: "Moderator",
      expiresAt: Date.now() + 86400_000,
    });
    assert.equal(addRes.status, 201);
    assert.equal(await isUserAdmin(db, "mod@test.com", env), true);
    assert.ok(await getAdminPermissions(db, "mod@test.com", env));

    // Suspend mod@test.com -> BOTH isUserAdmin() and getAdminPermissions() return inactive immediately!
    const suspRes = await adminReq("/api/admin/admins/mod%40test.com/suspend", "PUT", {
      suspended: true,
      reason: "On leave",
    });
    assert.equal(suspRes.status, 200);
    assert.equal(await isUserAdmin(db, "mod@test.com", env), false);
    assert.equal(await getAdminPermissions(db, "mod@test.com", env), null);

    // Resume mod@test.com -> active again
    assert.equal((await adminReq("/api/admin/admins/mod%40test.com/suspend", "PUT", { suspended: false })).status, 200);
    assert.equal(await isUserAdmin(db, "mod@test.com", env), true);

    // Expired access -> blocked in BOTH isUserAdmin() and getAdminPermissions()
    db.sqlite.prepare("UPDATE admins SET expires_at = ? WHERE email = 'mod@test.com'").run(Date.now() - 5000);
    assert.equal(await isUserAdmin(db, "mod@test.com", env), false);
    assert.equal(await getAdminPermissions(db, "mod@test.com", env), null);

    // Non-owner cannot assign isOwner or full_admin preset (privilege escalation block)
    db.sqlite.exec(
      `INSERT INTO admins (email, created_at, is_owner) VALUES ('helper@test.com', 1000, 0);
       INSERT INTO admin_rights (email, rights, updated_at) VALUES ('helper@test.com', '["manage_admins_rights","manage_exams"]', 1000);`
    );
    const helperReq = makeApp(db, { uid: "helper-uid", email: "helper@test.com", isAdmin: true });
    assert.equal(
      (
        await helperReq("/api/admin/admins", "POST", {
          email: "junior@test.com",
          rights: ["manage_exams"],
          isOwner: true,
        })
      ).status,
      403
    );
    assert.equal(
      (
        await helperReq("/api/admin/admins", "POST", {
          email: "junior@test.com",
          presetId: "full_admin",
          rights: ["manage_exams"],
        })
      ).status,
      403
    );

    // Promote second DB owner, remove all other owners so second-owner is the sole active DB owner
    db.sqlite.exec("DELETE FROM admins WHERE is_owner = 1");
    db.sqlite.exec(
      `INSERT OR IGNORE INTO admins (email, created_at, is_owner, is_suspended, expires_at)
       VALUES ('second-owner@test.com', 1000, 1, 0, 0)`
    );
    // Primary OWNER_EMAILS email removed while second-owner is active -> primary rejected unless zero DB owners exist
    assert.equal(await isUserAdmin(db, OWNER_EMAIL, env), false);
    assert.equal(await isUserAdmin(db, "second-owner@test.com", env), true);

    // Last active owner cannot be demoted, suspended, expired, or deleted!
    const secReq = makeApp(db, { uid: "sec-uid", email: "second-owner@test.com", isAdmin: true }, { OWNER_EMAILS: OWNER_EMAIL });
    assert.equal(
      (
        await secReq("/api/admin/admins/second-owner%40test.com/rights", "PUT", {
          rights: ["manage_exams"],
          isOwner: false,
        })
      ).status,
      409
    );
    assert.equal(
      (await secReq("/api/admin/admins/second-owner%40test.com/suspend", "PUT", { suspended: true })).status,
      409
    );
    assert.equal((await secReq("/api/admin/admins/second-owner%40test.com", "DELETE")).status, 409);

    // Emergency OWNER_EMAILS bootstrap recovery: when ZERO active DB owners remain, OWNER_EMAILS recovers access!
    db.sqlite.exec("DELETE FROM admins WHERE is_owner = 1");
    assert.equal(await isUserAdmin(db, OWNER_EMAIL, env), true);
    assert.equal((await getAdminPermissions(db, OWNER_EMAIL, env))?.isOwner, true);
  } finally {
    db.sqlite.close();
  }
});

import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { questionRoutes } from "../src/routes/questions.ts";
import { broadcastRoutes } from "../src/routes/broadcasts.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { adminModerationRoutes, adminReportRoutes } from "../src/routes/reports.ts";
import { monitoringRoutes } from "../src/routes/monitoring.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { handleScheduledTestGeneration } from "../src/cron/scheduledTestGeneration.ts";

function setupDb() {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec("PRAGMA foreign_keys = ON");
  const migrationsDir = new URL("../migrations/", import.meta.url);
  const files = readdirSync(migrationsDir).filter((x) => x.endsWith(".sql")).sort();
  for (const name of files) {
    sqlite.exec(readFileSync(new URL("../migrations/" + name, import.meta.url), "utf8"));
  }
  const db = {
    prepare(query) {
      return {
        bind(...values) {
          return {
            async run() {
              const info = sqlite.prepare(query).run(...values);
              return { meta: { changes: info.changes } };
            },
            async first() {
              return sqlite.prepare(query).get(...values) || null;
            },
            async all() {
              return { results: sqlite.prepare(query).all(...values) };
            },
          };
        },
      };
    },
    async batch(statements) {
      sqlite.exec("BEGIN");
      try {
        const results = [];
        for (const stmt of statements) {
          results.push(await stmt.run());
        }
        sqlite.exec("COMMIT");
        return results;
      } catch (err) {
        sqlite.exec("ROLLBACK");
        throw err;
      }
    },
  };
  return { sqlite, db };
}

function buildTestApp(db, activeUserRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: db, OWNER_EMAILS: "owner@eve.app" };
    c.set("user", activeUserRef.current);
    await next();
  });
  app.route("/api/admin/system", monitoringRoutes);
  app.route("/api/admin/reports", adminReportRoutes);
  app.route("/api/admin/moderation", adminModerationRoutes);
  app.route("/api/admin", adminRoutes);
  app.route("/api/questions", questionRoutes);
  app.route("/api/broadcasts", broadcastRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/attempts", attemptRoutes);
  return app;
}

function seedFixtures(sqlite) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", 1000);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("mod@eve.app", 1000);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)").run(
    "mod@eve.app",
    JSON.stringify(["manage_users", "manage_questions", "moderate_feedback", "send_broadcasts"]),
    1000
  );

  sqlite
    .prepare(
      "INSERT INTO users (id, eve_id, email, display_name, category, last_active, created_at, disabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run("stu-1", "EVE001", "student1@eve.app", "Aarav Sharma", "SSC", 5000, 1000, 0);
  sqlite
    .prepare(
      "INSERT INTO users (id, eve_id, email, display_name, category, last_active, created_at, disabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run("stu-2", "EVE002", "student2@eve.app", "Priya Verma", "UPSC", 6000, 1000, 0);
  sqlite
    .prepare(
      "INSERT INTO users (id, eve_id, email, display_name, category, last_active, created_at, disabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run("adm-row", "EVE999", "owner@eve.app", "Owner", "General", 6000, 1000, 0);

  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, auto_generation_enabled, last_generation_status, last_generation_error, last_generation_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run("ex-1", "SSC CGL Tier 1", "SSC", 60, 2, 0, "failed", "RATE_LIMIT", 9000);

  for (const qid of ["q-1", "q-2"]) {
    sqlite
      .prepare(
        "INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
      )
      .run(qid, "ex-1", `=SUM(1,2) Question ${qid}`, "A", "B", "C", "D", "A", "Exp", "Polity");
  }

  sqlite
    .prepare(
      "INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run(
      "gt-1",
      "ex-1",
      "SSC CGL Tier 1",
      "Mock 1",
      "Tier 1 Full Mock",
      8000,
      "draft",
      1,
      JSON.stringify([
        {
          questionText: "Capital of India?",
          optionA: "Delhi",
          optionB: "Mumbai",
          optionC: "Kolkata",
          optionD: "Chennai",
          correctAnswer: "A",
        },
      ])
    );

  for (let i = 1; i <= 3; i++) {
    sqlite
      .prepare(
        "INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
      )
      .run(`att-${i}`, "stu-1", "Aarav", "ex-1", "SSC CGL Tier 1", "SSC", 10, 10, 10, 0, 0, 2000 + i);
  }
  sqlite
    .prepare("INSERT INTO attempt_locks (id, user_id, exam_id, timestamp, source) VALUES (?, ?, ?, ?, ?)")
    .run("stu-1_ex-1", "stu-1", "ex-1", 2003, "submit");

  sqlite
    .prepare(
      "INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, comment, student_id, student_email, timestamp, status, report_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run(
      "rep-1",
      "q-1",
      "ex-1",
      "SSC CGL Tier 1",
      "Capital?",
      "Wrong Question",
      "Option B missing",
      "stu-1",
      "student1@eve.app",
      7000,
      "pending",
      "content"
    );

  sqlite
    .prepare(
      "INSERT INTO feedback_messages (id, message, user_id, user_name, user_email, timestamp, read) VALUES (?, ?, ?, ?, ?, ?, ?)"
    )
    .run("fb-1", "Timer flickers in dark mode", "stu-1", "Aarav", "student1@eve.app", 7500, 0);

  sqlite
    .prepare(
      "INSERT INTO crash_signatures (signature, exception_class, top_frame, sanitized_message, first_seen, last_seen, occurrence_count, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run(
      "sig-1",
      "java.lang.NullPointerException",
      "EveTestPlayerFragment.onCreateView(EveTestPlayerFragment.java:42)",
      "null ref",
      5000,
      9500,
      4,
      "open"
    );
}

test("T6 routes: global search, CSV export permission + escaping, attempt lock reset, moderation inbox, scheduled broadcasts & incidents board", async () => {
  const { sqlite, db } = setupDb();
  seedFixtures(sqlite);

  const ownerUser = { uid: "adm-row", email: "owner@eve.app", displayName: "Owner", isAdmin: true };
  const modUser = { uid: "mod-1", email: "mod@eve.app", displayName: "Mod", isAdmin: true };
  const studentUser = { uid: "stu-1", email: "student1@eve.app", displayName: "Aarav", isAdmin: false };
  const activeUserRef = { current: ownerUser };
  const app = buildTestApp(db, activeUserRef);

  // 1. Global search
  const searchRes = await app.request("/api/admin/search?q=SSC");
  assert.equal(searchRes.status, 200);
  const searchJson = await searchRes.json();
  assert.equal(searchJson.data.students.length, 1);
  assert.equal(searchJson.data.exams.length, 1);
  assert.equal(searchJson.data.generatedTests.length, 1);

  // 2. CSV Export (export_data required + formula injection escaping)
  activeUserRef.current = modUser;
  const deniedCsv = await app.request("/api/admin/export/csv?type=questions");
  assert.equal(deniedCsv.status, 403);

  activeUserRef.current = ownerUser;
  const qCsv = await app.request("/api/admin/export/csv?type=questions");
  assert.equal(qCsv.status, 200);
  const qCsvJson = await qCsv.json();
  assert.equal(qCsvJson.data.rowCount, 2);
  assert.ok(qCsvJson.data.csv.includes("'=SUM(1,2) Question q-1"));

  // 3. Attempt lock reset (blocked before reset, allowed after reset + audit log)
  activeUserRef.current = studentUser;
  const blockedStart = await app.request("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1" }),
  });
  assert.equal(blockedStart.status, 409);

  activeUserRef.current = ownerUser;
  const resetRes = await app.request("/api/admin/users/stu-1/reset-attempt-lock", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1" }),
  });
  assert.equal(resetRes.status, 200);

  activeUserRef.current = studentUser;
  const unlockedStart = await app.request("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-1" }),
  });
  assert.equal(unlockedStart.status, 200);

  // 4. Bulk student status (protects owner account from bulk suspend)
  activeUserRef.current = ownerUser;
  const ownerProtect = await app.request("/api/admin/users/bulk-status", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["stu-1", "adm-row"], disabled: true }),
  });
  assert.equal(ownerProtect.status, 409);

  const bulkSuspend = await app.request("/api/admin/users/bulk-status", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["stu-1", "stu-2"], disabled: true }),
  });
  assert.equal(bulkSuspend.status, 200);
  assert.equal((await bulkSuspend.json()).data.updatedCount, 2);

  // 5. Generated test review approve/reject
  const rejectRes = await app.request("/api/generated-tests/gt-1/status", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ status: "rejected" }),
  });
  assert.equal(rejectRes.status, 200);
  const approveRes = await app.request("/api/generated-tests/gt-1/status", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ status: "approved" }),
  });
  assert.equal(approveRes.status, 200);
  const gtRow = sqlite.prepare("SELECT status FROM generated_tests WHERE id = 'gt-1'").get();
  assert.equal(gtRow.status, "live");

  // 6. Scheduled broadcast create, student invisibility, edit, cancel & cron promotion
  const futureSched = Date.now() + 120_000;
  const schedCreate = await app.request("/api/broadcasts", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title: "Future Note", message: "Soon", scheduledAt: futureSched }),
  });
  assert.equal(schedCreate.status, 201);
  const schedJson = await schedCreate.json();
  assert.equal(schedJson.data.status, "scheduled");

  activeUserRef.current = studentUser;
  const studentList = await app.request("/api/broadcasts");
  assert.equal((await studentList.json()).data.length, 0);

  activeUserRef.current = ownerUser;
  const schedEdit = await app.request(`/api/broadcasts/${schedJson.data.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title: "Edited Note", message: "Updated", scheduledAt: futureSched + 60_000 }),
  });
  assert.equal(schedEdit.status, 200);
  assert.equal((await schedEdit.json()).data.title, "Edited Note");

  // Due broadcast gets promoted by cron
  const dueSchedId = "sched-due-1";
  sqlite
    .prepare(
      "INSERT INTO notifications (id, title, message, sent_at, sent_by, type, target_category, scheduled_at, status, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .run(dueSchedId, "Due Now", "Hello", Date.now() - 5000, "owner@eve.app", "general", "All Users", Date.now() - 5000, "scheduled", 1000);
  await handleScheduledTestGeneration({}, { DB: db, OWNER_EMAILS: "owner@eve.app" }, { waitUntil() {} });
  const promoted = sqlite.prepare("SELECT status FROM notifications WHERE id = ?").get(dueSchedId);
  assert.equal(promoted.status, "sent");

  // Cancel remaining future broadcast
  const cancelRes = await app.request(`/api/broadcasts/${schedJson.data.id}/cancel`, { method: "POST" });
  assert.equal(cancelRes.status, 200);
  assert.equal((await cancelRes.json()).data.status, "cancelled");

  // 7. Unified Moderation Inbox & Incidents Board
  const inboxRes = await app.request("/api/admin/moderation/inbox?status=new");
  assert.equal(inboxRes.status, 200);
  const inboxJson = await inboxRes.json();
  assert.equal(inboxJson.data.length, 2);

  const modUpdate = await app.request("/api/admin/moderation/feedback/fb-1", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ status: "resolved", reply: "Fixed in next build." }),
  });
  assert.equal(modUpdate.status, 200);

  const boardRes = await app.request("/api/admin/system/incidents-board");
  assert.equal(boardRes.status, 200);
  const boardJson = await boardRes.json();
  assert.equal(boardJson.data.openCrashesCount, 1);
  assert.equal(boardJson.data.generationErrors.length, 1);
  assert.equal(boardJson.data.generationErrors[0].error, "RATE_LIMIT");

  // 8. Bulk delete reports & questions
  const repBulkDel = await app.request("/api/admin/reports/bulk-delete", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["rep-1"] }),
  });
  assert.equal(repBulkDel.status, 200);

  const qBulkDel = await app.request("/api/questions/bulk-delete", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["q-1", "q-2"] }),
  });
  assert.equal(qBulkDel.status, 200);
  assert.equal((await qBulkDel.json()).count, 2);
});

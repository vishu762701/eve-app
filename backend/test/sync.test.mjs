import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { syncRoutes } from "../src/routes/sync.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function createAuthenticatedSyncApp(d1, user) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", user);
    await next();
  });
  app.route("/api/sync", syncRoutes);
  return {
    req(path) {
      return app.fetch(
        new Request(`http://localhost${path}`),
        {
          DB: d1,
          FIREBASE_PROJECT_ID: "eve-test-project",
        }
      );
    },
  };
}

test("GET /api/sync rejects unauthenticated callers via authMiddleware", async () => {
  const { d1 } = isolatedD1();
  const res = await worker.fetch(
    new Request("http://localhost/api/sync"),
    {
      DB: d1,
      FIREBASE_PROJECT_ID: "eve-test-project",
    }
  );
  assert.equal(res.status, 401);
});

test("GET /api/sync returns unified payload, preserves answer secrecy, supports sinceVersion fast-path, and bumps version on mutations", async () => {
  const { sqlite, d1 } = isolatedD1();
  const now = Date.now();
  const student = {
    uid: "stu-sync-1",
    email: "student.sync@eve.app",
    displayName: "Sync Student",
    isAdmin: false,
    emailVerified: true,
  };

  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active)
       VALUES (?, ?, ?, ?, ?)`
    )
    .run(student.uid, student.email, student.displayName, now, now);

  sqlite
    .prepare(
      `INSERT INTO exams (
        id, exam_name, time_limit_minutes, category, syllabus, question_count,
        test_number, publish_mode, ai_language, display_order
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("ex-sync-1", "SSC CGL", 60, "SSC", "Polity", 100, "Test 1", "live", "bilingual", 1);

  const secretQuestions = JSON.stringify([
    {
      questionText: "SECRET_UNSUBMITTED_QUESTION_TEXT",
      optionA: "A",
      optionB: "B",
      optionC: "C",
      optionD: "D",
      correctAnswer: "C",
      explanation: "SECRET_ANSWER_EXPLANATION_KEY",
    },
  ]);

  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, generated_at, status,
        question_count, syllabus_used, prompt_used, questions_json, test_kind, review_status
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "gt-live-1",
      "ex-sync-1",
      "SSC CGL",
      "Test 1",
      "SSC CGL - Test 1",
      now,
      "live",
      1,
      "Polity",
      "SECRET_PROMPT_TEXT",
      secretQuestions,
      "full",
      "approved"
    );

  // Draft test must not appear for students
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, generated_at, status,
        question_count, syllabus_used, prompt_used, questions_json, test_kind, review_status
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "gt-draft-1",
      "ex-sync-1",
      "SSC CGL",
      "Test 2",
      "Draft Test",
      now + 1,
      "draft",
      1,
      "Polity",
      "Prompt",
      secretQuestions,
      "full",
      "pending"
    );

  sqlite
    .prepare("INSERT INTO pinned_exams (user_id, exam_id, pinned_at) VALUES (?, ?, ?)")
    .run(student.uid, "ex-sync-1", now);

  sqlite
    .prepare(
      `INSERT INTO attempts (
        id, user_id, display_name, exam_id, exam_name, category,
        score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("att-sync-1", student.uid, "Sync Student", "ex-sync-1__gt-old", "SSC CGL", "SSC", 18, 20, 18, 2, 0, now - 5000, 320, 1);

  sqlite
    .prepare(
      `INSERT INTO attempt_sessions (
        id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds,
        status, last_resumed_at, questions_json, session_instance_id
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "sess-sync-1",
      student.uid,
      "ex-sync-1__gt-live-1",
      now - 2000,
      3600,
      45,
      "PAUSED",
      now - 1000,
      secretQuestions,
      "cid-sync-1"
    );

  const { req } = createAuthenticatedSyncApp(d1, student);

  // 1. Initial full sync
  const res1 = await req("/api/sync");
  assert.equal(res1.status, 200);
  const raw1 = await res1.text();
  assert.doesNotMatch(raw1, /SECRET_UNSUBMITTED_QUESTION_TEXT/);
  assert.doesNotMatch(raw1, /SECRET_ANSWER_EXPLANATION_KEY/);
  assert.doesNotMatch(raw1, /SECRET_PROMPT_TEXT/);
  assert.doesNotMatch(raw1, /questions_json/);

  const body1 = JSON.parse(raw1);
  assert.equal(body1.success, true);
  assert.equal(body1.unchanged, false);
  assert.ok(typeof body1.version === "string" && body1.version.startsWith("v1:"));
  assert.equal(body1.exams.length, 1);
  assert.equal(body1.exams[0].id, "ex-sync-1");
  assert.equal(body1.tests.length, 1);
  assert.equal(body1.tests[0].id, "gt-live-1");
  assert.deepEqual(body1.tests[0].questions, []);
  assert.deepEqual(body1.pinnedExamIds, ["ex-sync-1"]);
  assert.equal(body1.attempts.length, 1);
  assert.equal(body1.attempts[0].id, "att-sync-1");
  assert.equal(body1.sessions.length, 1);
  assert.equal(body1.sessions[0].examId, "ex-sync-1__gt-live-1");
  assert.equal(body1.sessions[0].status, "PAUSED");

  // 2. sinceVersion fast-path returns unchanged: true
  const resUnchanged = await req(`/api/sync?sinceVersion=${encodeURIComponent(body1.version)}`);
  assert.equal(resUnchanged.status, 200);
  const unchangedBody = await resUnchanged.json();
  assert.equal(unchangedBody.success, true);
  assert.equal(unchangedBody.unchanged, true);
  assert.equal(unchangedBody.version, body1.version);
  assert.equal(unchangedBody.exams, undefined);
  assert.equal(unchangedBody.tests, undefined);

  // 3. Exam mutation bumps version
  sqlite.prepare("UPDATE exams SET exam_name = ? WHERE id = ?").run("SSC CGL Tier 1", "ex-sync-1");
  const resExamMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(body1.version)}`);
  const bodyExamMut = await resExamMut.json();
  assert.equal(bodyExamMut.unchanged, false);
  assert.notEqual(bodyExamMut.version, body1.version);
  assert.equal(bodyExamMut.exams[0].examName, "SSC CGL Tier 1");

  // 4. Test publish bumps version
  sqlite.prepare("UPDATE generated_tests SET status = 'live' WHERE id = 'gt-draft-1'").run();
  const resTestMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodyExamMut.version)}`);
  const bodyTestMut = await resTestMut.json();
  assert.equal(bodyTestMut.unchanged, false);
  assert.notEqual(bodyTestMut.version, bodyExamMut.version);
  assert.equal(bodyTestMut.tests.length, 2);

  // 5. Pin change bumps version
  sqlite.prepare("DELETE FROM pinned_exams WHERE user_id = ?").run(student.uid);
  const resPinMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodyTestMut.version)}`);
  const bodyPinMut = await resPinMut.json();
  assert.equal(bodyPinMut.unchanged, false);
  assert.deepEqual(bodyPinMut.pinnedExamIds, []);

  // 6. Attempt insert bumps version
  sqlite
    .prepare(
      `INSERT INTO attempts (
        id, user_id, display_name, exam_id, exam_name, category,
        score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("att-sync-2", student.uid, "Sync Student", "ex-sync-1__gt-live-1", "SSC CGL Tier 1", "SSC", 20, 20, 20, 0, 0, now, 250, 1);
  const resAttemptMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodyPinMut.version)}`);
  const bodyAttemptMut = await resAttemptMut.json();
  assert.equal(bodyAttemptMut.unchanged, false);
  assert.equal(bodyAttemptMut.attempts.length, 2);

  // 7. Session state change bumps version
  sqlite
    .prepare("UPDATE attempt_sessions SET status = 'SUBMITTED' WHERE id = 'sess-sync-1'")
    .run();
  const resSessMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodyAttemptMut.version)}`);
  const bodySessMut = await resSessMut.json();
  assert.equal(bodySessMut.unchanged, false);
  assert.equal(bodySessMut.sessions.length, 0);
});

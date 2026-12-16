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

  // Step 2 tables: broadcasts, polls, banners, bookmarks, public appConfig
  sqlite
    .prepare(
      `INSERT INTO notifications (
        id, title, message, sent_at, sent_by, type, target_category, status, is_pinned
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("bc-public-1", "Exam Update", "Admit cards out", now, "admin@eve.app", "announcement", "All Users", "sent", 1);

  sqlite
    .prepare(
      `INSERT INTO notifications (
        id, title, message, sent_at, sent_by, type, target_category, status, is_pinned
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("bc-hidden-1", "Scheduled Notice", "Hidden", now + 10, "admin@eve.app", "announcement", "All Users", "scheduled", 0);

  sqlite
    .prepare(
      `INSERT INTO polls (
        id, question, options_json, created_at, ends_at, active, created_by,
        is_quiz, correct_option_index, explanation
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "poll-quiz-1",
      "Capital of India?",
      JSON.stringify(["Mumbai", "Kolkata", "New Delhi", "Chennai"]),
      now,
      0,
      1,
      "admin@eve.app",
      1,
      2,
      "SECRET_POLL_EXPLANATION"
    );

  sqlite
    .prepare(
      `INSERT INTO home_banners (
        id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active, link_url, link_label, media_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("bn-1", "https://eve.app/banner1.png", "banners/bn-1.png", 1, now, "admin@eve.app", 1, "https://eve.app/go", "Open", "image");

  sqlite
    .prepare(
      `INSERT INTO home_banners (
        id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active
      ) VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("bn-hidden", "https://eve.app/hidden.png", "banners/hidden.png", 2, now, "admin@eve.app", 0);

  sqlite
    .prepare(
      `INSERT INTO bookmarks (
        id, user_id, question_id, exam_id, exam_name, question_number,
        question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic, bookmarked_at, personal_note, note_updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      `${student.uid}_q-bm-1`,
      student.uid,
      "q-bm-1",
      "ex-sync-1",
      "SSC CGL",
      3,
      "Bookmarked Question 1",
      "A",
      "B",
      "C",
      "D",
      "SECRET_BOOKMARK_KEY",
      "SECRET_BOOKMARK_EXPLANATION",
      "Polity",
      now,
      "Revise Article 32",
      now
    );

  sqlite
    .prepare(
      `INSERT INTO app_content (id, title, body, updated_at, updated_by)
       VALUES (?, ?, ?, ?, ?)`
    )
    .run(
      "app_config",
      "App Config",
      JSON.stringify({
        announcement_channel_name: "EVE Official Notices",
        ai_provider: "gemini",
        ai_model: "gemini-3.8-flash",
        ai_thinking_level: "high",
        ai_timeout_ms: 60000,
      }),
      now,
      "admin@eve.app"
    );

  const { req } = createAuthenticatedSyncApp(d1, student);

  // 1. Initial full sync (zero secrets leaked)
  const res1 = await req("/api/sync");
  assert.equal(res1.status, 200);
  const raw1 = await res1.text();
  assert.doesNotMatch(raw1, /SECRET_UNSUBMITTED_QUESTION_TEXT/);
  assert.doesNotMatch(raw1, /SECRET_ANSWER_EXPLANATION_KEY/);
  assert.doesNotMatch(raw1, /SECRET_PROMPT_TEXT/);
  assert.doesNotMatch(raw1, /questions_json/);
  assert.doesNotMatch(raw1, /SECRET_POLL_EXPLANATION/);
  assert.doesNotMatch(raw1, /SECRET_BOOKMARK_KEY/);
  assert.doesNotMatch(raw1, /SECRET_BOOKMARK_EXPLANATION/);
  assert.doesNotMatch(raw1, /gemini-3\.8-flash/);
  assert.doesNotMatch(raw1, /aiModel/);
  assert.doesNotMatch(raw1, /aiProvider/);

  const body1 = JSON.parse(raw1);
  assert.equal(body1.success, true);
  assert.equal(body1.unchanged, false);
  assert.ok(typeof body1.version === "string" && body1.version.startsWith("v2:"));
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
  assert.equal(body1.broadcasts.length, 1);
  assert.equal(body1.broadcasts[0].id, "bc-public-1");
  assert.equal(body1.broadcasts[0].isPinned, true);
  assert.equal(body1.polls.length, 1);
  assert.equal(body1.polls[0].id, "poll-quiz-1");
  assert.equal(body1.polls[0].correctOptionIndex, null);
  assert.equal(body1.polls[0].explanation, "");
  assert.equal(body1.banners.length, 1);
  assert.equal(body1.banners[0].id, "bn-1");
  assert.equal(body1.bookmarks.length, 1);
  assert.equal(body1.bookmarks[0].questionId, "q-bm-1");
  assert.equal(body1.bookmarks[0].correctAnswer, "");
  assert.equal(body1.bookmarks[0].personalNote, "Revise Article 32");
  assert.equal(body1.appConfig.announcementChannelName, "EVE Official Notices");
  assert.equal(body1.appConfig.aiModel, undefined);

  // 2. sinceVersion fast-path returns unchanged: true
  const resUnchanged = await req(`/api/sync?sinceVersion=${encodeURIComponent(body1.version)}`);
  assert.equal(resUnchanged.status, 200);
  const unchangedBody = await resUnchanged.json();
  assert.equal(unchangedBody.success, true);
  assert.equal(unchangedBody.unchanged, true);
  assert.equal(unchangedBody.version, body1.version);
  assert.equal(unchangedBody.exams, undefined);
  assert.equal(unchangedBody.broadcasts, undefined);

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

  // 8. Poll vote bumps version and unlocks quiz answer/explanation for the voter only
  sqlite
    .prepare("INSERT INTO poll_votes (poll_id, user_id, option_index, voted_at) VALUES (?, ?, ?, ?)")
    .run("poll-quiz-1", student.uid, 2, now + 50);
  const resPollVoteMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodySessMut.version)}`);
  const bodyPollVoteMut = await resPollVoteMut.json();
  assert.equal(bodyPollVoteMut.unchanged, false);
  assert.equal(bodyPollVoteMut.polls[0].userVote, 2);
  assert.equal(bodyPollVoteMut.polls[0].correctOptionIndex, 2);
  assert.equal(bodyPollVoteMut.polls[0].explanation, "SECRET_POLL_EXPLANATION");

  // 9. Public appConfig change bumps version without leaking private AI settings
  sqlite
    .prepare("UPDATE app_content SET body = ?, updated_at = ? WHERE id = 'app_config'")
    .run(JSON.stringify({ announcement_channel_name: "EVE Breaking Notices", ai_model: "gemini-3.8-flash" }), now + 100);
  const resCfgMut = await req(`/api/sync?sinceVersion=${encodeURIComponent(bodyPollVoteMut.version)}`);
  const bodyCfgMut = await resCfgMut.json();
  assert.equal(bodyCfgMut.unchanged, false);
  assert.equal(bodyCfgMut.appConfig.announcementChannelName, "EVE Breaking Notices");
  assert.equal(bodyCfgMut.appConfig.aiModel, undefined);
});

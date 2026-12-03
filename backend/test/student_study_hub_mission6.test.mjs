import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { bookmarkRoutes } from "../src/routes/bookmarks.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function createHarness() {
  const { d1 } = isolatedD1();
  const activeUser = {
    uid: "stu-1",
    email: "student1@eve.test",
    displayName: "Student One",
    isAdmin: false,
    emailVerified: true,
  };

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUser);
    await next();
  });
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/bookmarks", bookmarkRoutes);

  const env = { DB: d1, OWNER_EMAILS: "owner@eve.test" };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  const setUser = (uid, email) => {
    activeUser.uid = uid;
    activeUser.email = email;
  };

  return { d1, req, setUser };
}

test("Mission 6 Study Hub: Empty DB study-summary defaults cleanly and study-goal validates bounds", async () => {
  const { d1, req } = createHarness();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO users (id, email, created_at, last_active) VALUES (?, ?, ?, ?)")
    .bind("stu-1", "student1@eve.test", now, now)
    .run();

  const emptyRes = await req("/api/attempts/study-summary");
  assert.equal(emptyRes.status, 200);
  const emptyJson = await emptyRes.json();
  assert.equal(emptyJson.success, true);
  assert.equal(emptyJson.data.dailyStreak, 0);
  assert.equal(emptyJson.data.todayQuestionsAnswered, 0);
  assert.equal(emptyJson.data.dailyQuestionGoal, 20);
  assert.equal(emptyJson.data.bookmarksCount, 0);
  assert.deepEqual(emptyJson.data.weakTopics, []);
  assert.deepEqual(emptyJson.data.wrongRevisionQueue, []);

  // Reject out-of-bounds daily goal values
  for (const invalid of [4, 201, 12.5, "abc"]) {
    const badRes = await req("/api/attempts/study-goal", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ dailyQuestionGoal: invalid }),
    });
    assert.equal(badRes.status, 400);
  }

  // Persist valid daily goal
  const okRes = await req("/api/attempts/study-goal", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ dailyQuestionGoal: 45 }),
  });
  assert.equal(okRes.status, 200);
  const okJson = await okRes.json();
  assert.equal(okJson.data.dailyQuestionGoal, 45);

  const afterRes = await req("/api/attempts/study-summary");
  const afterJson = await afterRes.json();
  assert.equal(afterJson.data.dailyQuestionGoal, 45);
});

test("Mission 6 Study Hub: Computes consecutive IST streak, weak topics, and strict own wrong-answer revision queue", async () => {
  const { d1, req } = createHarness();
  const now = Date.now();
  const oneDayMs = 86400000;

  await d1
    .prepare("INSERT INTO users (id, email, created_at, last_active) VALUES (?, ?, ?, ?), (?, ?, ?, ?)")
    .bind("stu-1", "student1@eve.test", now, now, "stu-2", "student2@eve.test", now, now)
    .run();

  await d1
    .prepare("INSERT INTO exams (id, exam_name, category) VALUES (?, ?, ?)")
    .bind("ssc-cgl", "SSC CGL Mock", "SSC")
    .run();

  await d1
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, question_text_hi, option_a, option_b, option_c, option_d,
        correct_answer, explanation, explanation_hi, topic, is_pyq, pyq_year, pyq_paper
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
               (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
               (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "q-polity-1", "ssc-cgl", "Which Article guarantees equality?", "कौन सा अनुच्छेद समानता की गारंटी देता है?",
      "Article 14", "Article 19", "Article 21", "Article 32",
      "A", "Article 14 guarantees equality before law.", "अनुच्छेद 14 विधि के समक्ष समानता की गारंटी देता है।",
      "Polity", 1, 2022, "SSC CGL Tier-1",
      "q-hist-1", "ssc-cgl", "Who founded Maurya Empire?", "",
      "Ashoka", "Chandragupta Maurya", "Bindusara", "Bimbisara",
      "B", "Chandragupta Maurya founded it in 322 BCE.", "",
      "History", 0, 0, "",
      "q-unsubmitted", "ssc-cgl", "Secret unattempted question", "",
      "OptA", "OptB", "OptC", "OptD",
      "C", "Secret explanation", "",
      "Geography", 0, 0, ""
    )
    .run();

  // Attempts on today, yesterday, and 2 days ago (IST consecutive 3-day streak)
  await d1
    .prepare(
      `INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
              (?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
              (?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
              (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "att-2d", "stu-1", "ssc-cgl", "SSC CGL Mock", 1, 1, 1, 0, 0, now - 2 * oneDayMs,
      "att-1d", "stu-1", "ssc-cgl", "SSC CGL Mock", 0, 1, 0, 1, 0, now - 1 * oneDayMs,
      "att-today", "stu-1", "ssc-cgl", "SSC CGL Mock", 1, 2, 1, 1, 0, now,
      "att-other-user", "stu-2", "ssc-cgl", "SSC CGL Mock", 0, 1, 0, 1, 0, now
    )
    .run();

  // stu-1 answered q-polity-1 wrong on att-today, q-hist-1 right on att-today; stu-2 answered q-unsubmitted wrong
  await d1
    .prepare(
      `INSERT INTO attempt_answers (
        id, attempt_id, question_id, question_number, question_text, question_text_hi,
        selected, selected_text, correct, correct_text, explanation, explanation_hi, topic
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
               (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?),
               (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "aa-1", "att-today", "q-polity-1", 1, "Which Article guarantees equality?", "कौन सा अनुच्छेद समानता की गारंटी देता है?",
      "B", "Article 19", "A", "Article 14", "Article 14 guarantees equality before law.", "अनुच्छेद 14 विधि के समक्ष समानता की गारंटी देता है।", "Polity",
      "aa-2", "att-today", "q-hist-1", 2, "Who founded Maurya Empire?", "",
      "B", "Chandragupta Maurya", "B", "Chandragupta Maurya", "Chandragupta Maurya founded it in 322 BCE.", "", "History",
      "aa-other", "att-other-user", "q-unsubmitted", 1, "Secret unattempted question", "",
      "A", "OptA", "C", "OptC", "Secret explanation", "", "Geography"
    )
    .run();

  const res = await req("/api/attempts/study-summary?tzOffsetMinutes=330");
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.success, true);

  assert.equal(body.data.dailyStreak, 3);
  assert.equal(body.data.todayQuestionsAnswered, 2);

  // Weak topics should put Polity (0%) before History (100%) and never include stu-2's Geography
  assert.equal(body.data.weakTopics.length, 2);
  assert.equal(body.data.weakTopics[0].topic, "Polity");
  assert.equal(body.data.weakTopics[0].accuracyPercent, 0);
  assert.equal(body.data.weakTopics[1].topic, "History");
  assert.equal(body.data.weakTopics[1].accuracyPercent, 100);

  // Wrong revision queue must contain ONLY q-polity-1 (never stu-2's q-unsubmitted or correct q-hist-1)
  assert.equal(body.data.wrongRevisionQueue.length, 1);
  const rev = body.data.wrongRevisionQueue[0];
  assert.equal(rev.questionId, "q-polity-1");
  assert.equal(rev.questionTextHi, "कौन सा अनुच्छेद समानता की गारंटी देता है?");
  assert.equal(rev.correct, "A");
  assert.equal(rev.isPyq, true);
  assert.equal(rev.pyqYear, 2022);
});

test("Mission 6 Study Hub: Bookmarks personal notes CRUD, validation, ownership & upsert preservation", async () => {
  const { d1, req, setUser } = createHarness();
  const now = Date.now();
  await d1
    .prepare("INSERT INTO users (id, email, created_at, last_active) VALUES (?, ?, ?, ?), (?, ?, ?, ?)")
    .bind("stu-1", "student1@eve.test", now, now, "stu-2", "student2@eve.test", now, now)
    .run();

  const addRes = await req("/api/bookmarks", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      questionId: "q-b1",
      examId: "ssc-cgl",
      examName: "SSC CGL",
      questionNumber: 1,
      questionText: "Sample bookmark question",
      topic: "Science",
    }),
  });
  assert.equal(addRes.status, 201);

  // Reject > 500 chars
  const tooLong = await req("/api/bookmarks/q-b1/note", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ personalNote: "x".repeat(501) }),
  });
  assert.equal(tooLong.status, 400);

  // Save valid note
  const saveRes = await req("/api/bookmarks/q-b1/note", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ personalNote: "Revise formulas before Tier 2!" }),
  });
  assert.equal(saveRes.status, 200);
  const saveJson = await saveRes.json();
  assert.equal(saveJson.data.personalNote, "Revise formulas before Tier 2!");

  // Other user cannot edit stu-1's bookmark note
  setUser("stu-2", "student2@eve.test");
  const hijackRes = await req("/api/bookmarks/q-b1/note", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ personalNote: "Hijack attempt" }),
  });
  assert.equal(hijackRes.status, 404);

  // Re-bookmarking by stu-1 preserves personal_note
  setUser("stu-1", "student1@eve.test");
  await req("/api/bookmarks", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      questionId: "q-b1",
      examId: "ssc-cgl",
      examName: "SSC CGL",
      questionNumber: 1,
      questionText: "Sample bookmark question",
      topic: "Science",
    }),
  });

  const listRes = await req("/api/bookmarks");
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.equal(listJson.data.length, 1);
  assert.equal(listJson.data[0].personalNote, "Revise formulas before Tier 2!");
  assert.ok(listJson.data[0].noteUpdatedAt > 0);
});

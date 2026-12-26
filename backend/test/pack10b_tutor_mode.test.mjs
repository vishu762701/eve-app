import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function createApp(db, actorRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorRef.user) {
      c.set("user", { ...actorRef.user });
    }
    await next();
  });
  app.route("/api/attempts", attemptRoutes);
  const env = { DB: db };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function seedTutorFixtures(sqlite) {
  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode, enable_full_tests, enable_topic_tests, enable_pyq_tests)
       VALUES ('exam-10b', 'RAS Pre 2026', 'RAS', 1, 60, 'live', 1, 1, 1)`
    )
    .run();

  const qs = JSON.stringify([
    {
      id: "q-10b-1",
      questionText: "Capital of Rajasthan?",
      optionA: "Jaipur",
      optionB: "Jodhpur",
      optionC: "Udaipur",
      optionD: "Kota",
      correctAnswer: "A",
      explanation: "Jaipur is the capital of Rajasthan.",
      explanationHi: "जयपुर राजस्थान की राजधानी है।",
      topic: "Geography",
    },
  ]);

  const insertTest = sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, test_kind, status, question_count, time_limit_minutes, questions_json, generated_at)
     VALUES (?, 'exam-10b', 'RAS Pre 2026', ?, ?, ?, 'live', 1, 15, ?, ?)`
  );
  insertTest.run("gt-full-10b", "1", "Full Mock 1", "full", qs, Date.now());
  insertTest.run("gt-topic-10b", "2", "Geography Topic Test", "topic", qs, Date.now());
  insertTest.run("gt-pyq-10b", "3", "RAS PYQ 2024", "pyq", qs, Date.now());
}

test("Pack 10B: tutor-check strictly blocks Full Mocks with 403 TUTOR_MODE_FORBIDDEN", async () => {
  const { d1, sqlite } = isolatedD1();
  seedTutorFixtures(sqlite);
  const actor = { user: { uid: "stu-10b", email: "stu@eve.test", displayName: "Dev", isAdmin: false } };
  const { req } = createApp(d1, actor);

  const res = await req("/api/attempts/tutor-check", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Client": "2" },
    body: JSON.stringify({
      examId: "exam-10b__gt-full-10b",
      generatedTestId: "gt-full-10b",
      questionId: "q-10b-1",
      selectedAnswer: "A",
    }),
  });
  assert.equal(res.status, 403);
  const json = await res.json();
  assert.equal(json.code, "TUTOR_MODE_FORBIDDEN");
});

test("Pack 10B: tutor-check reveals correctness and explanation on Topic-Wise test", async () => {
  const { d1, sqlite } = isolatedD1();
  seedTutorFixtures(sqlite);
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('stu-10b-2', 'stu2@eve.test', 'Meera', 1, 1)")
    .run();
  const actor = { user: { uid: "stu-10b-2", email: "stu2@eve.test", displayName: "Meera", isAdmin: false } };
  const { req } = createApp(d1, actor);

  const res = await req("/api/attempts/tutor-check", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Client": "2" },
    body: JSON.stringify({
      examId: "exam-10b__gt-topic-10b",
      generatedTestId: "gt-topic-10b",
      questionId: "q-10b-1",
      selectedAnswer: "B",
    }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.success, true);
  assert.equal(json.data.isCorrect, false);
  assert.equal(json.data.correctAnswer, "A");
  assert.equal(json.data.explanationsLocked, false);
  assert.equal(json.data.explanation, "Jaipur is the capital of Rajasthan.");
  assert.equal(json.data.explanationHi, "जयपुर राजस्थान की राजधानी है।");
});

test("Pack 10B: tutor-check honors Pack 6B explanation gate on PYQ test", async () => {
  const { d1, sqlite } = isolatedD1();
  seedTutorFixtures(sqlite);
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES ('stu-10b-3', 'stu3@eve.test', 'Riya', 1, 1)")
    .run();
  sqlite
    .prepare(
      `INSERT INTO premium_gates (id, lock_explanations, lock_topic_tests, lock_pyq_tests, updated_at, updated_by)
       VALUES ('default', 1, 0, 0, ?, 'test')
       ON CONFLICT(id) DO UPDATE SET lock_explanations = 1, lock_topic_tests = 0, lock_pyq_tests = 0`
    )
    .run(Date.now());

  const actor = { user: { uid: "stu-10b-3", email: "stu3@eve.test", displayName: "Riya", isAdmin: false } };
  const { req } = createApp(d1, actor);

  const res = await req("/api/attempts/tutor-check", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Eve-Client": "2" },
    body: JSON.stringify({
      examId: "exam-10b__gt-pyq-10b",
      generatedTestId: "gt-pyq-10b",
      questionId: "q-10b-1",
      selectedAnswer: "A",
    }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.isCorrect, true);
  assert.equal(json.data.correctAnswer, "A");
  assert.equal(json.data.explanationsLocked, true);
  assert.equal(json.data.explanation, "");
  assert.equal(json.data.explanationHi, "");
});

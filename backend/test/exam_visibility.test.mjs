import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { syncRoutes } from "../src/routes/sync.ts";
import { clearInMemoryEdgeCache } from "../src/util/edgeCache.ts";
import { resolvePublishStatus } from "../src/util/publishMode.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const QUESTIONS = JSON.stringify([
  {
    questionText: "What is 2 + 2?",
    optionA: "3",
    optionB: "4",
    optionC: "5",
    optionD: "6",
    correctAnswer: "B",
    explanation: "2 + 2 = 4",
    topic: "Arithmetic",
  },
]);

function setupVisibilityFixture() {
  const { sqlite, d1 } = isolatedD1();
  const now = Date.now();
  const ownerEmail = "owner@eve.test";

  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)")
    .run("stu-1", "stu@eve.test", "Student One", now, now);
  sqlite
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)")
    .run("staff-1", ownerEmail, "Staff Owner", now, now);
  sqlite
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .run(ownerEmail, now);

  const insertExam = sqlite.prepare(
    `INSERT INTO exams (
      id, exam_name, time_limit_minutes, category, syllabus, question_count,
      test_number, publish_mode, parent_exam_id, display_order
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
  );
  insertExam.run("ex-live", "Live Exam", 30, "SSC", "Math", 1, "Test 1", "live", "", 1);
  insertExam.run("ex-inherit", "Inherit Exam", 30, "SSC", "Math", 1, "Test 1", "inherit", "", 2);
  insertExam.run("ex-draft", "Draft Exam", 30, "SSC", "Math", 1, "Test 1", "draft", "", 3);
  insertExam.run("ex-paused", "Paused Exam", 30, "SSC", "Math", 1, "Test 1", "paused", "", 4);
  insertExam.run("ex-archived", "Archived Exam", 30, "SSC", "Math", 1, "Test 1", "archived", "", 5);

  insertExam.run("sub-of-live", "Sub Live", 30, "SSC", "Math", 1, "Test 1", "live", "ex-live", 6);
  insertExam.run("sub-draft-of-live", "Sub Draft Under Live", 30, "SSC", "Math", 1, "Test 1", "draft", "ex-live", 7);
  insertExam.run("sub-of-draft", "Sub Under Draft Parent", 30, "SSC", "Math", 1, "Test 1", "live", "ex-draft", 8);
  insertExam.run("sub-of-paused", "Sub Under Paused Parent", 30, "SSC", "Math", 1, "Test 1", "inherit", "ex-paused", 9);
  insertExam.run("sub-of-archived", "Sub Under Archived Parent", 30, "SSC", "Math", 1, "Test 1", "live", "ex-archived", 10);

  const insertTest = sqlite.prepare(
    `INSERT INTO generated_tests (
      id, exam_id, exam_name, test_number, title, generated_at, status,
      question_count, questions_json, test_kind, review_status
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
  );
  for (const examId of [
    "ex-live",
    "ex-inherit",
    "ex-draft",
    "ex-paused",
    "ex-archived",
    "sub-of-live",
    "sub-draft-of-live",
    "sub-of-draft",
    "sub-of-paused",
    "sub-of-archived",
  ]) {
    insertTest.run(`gt-${examId}`, examId, examId, "Test 1", `Test ${examId}`, now, "live", 1, QUESTIONS, "full", "approved");
  }

  // Bank question on archived exam for practice-mode rejection check
  sqlite
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic, is_pyq
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("q-arch-1", "ex-archived", "Archived Q", "A", "B", "C", "D", "B", "Exp", "Arithmetic", 0);

  // Historical attempt & answer on archived exam (must stay readable!)
  sqlite
    .prepare(
      `INSERT INTO attempts (
        id, user_id, display_name, exam_id, exam_name, category,
        score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "att-old-arch",
      "stu-1",
      "Student One",
      "ex-archived__gt-ex-archived",
      "Archived Exam",
      "SSC",
      1,
      1,
      1,
      0,
      0,
      now - 10_000,
      45,
      "cid-old-arch",
      1
    );
  sqlite
    .prepare(
      `INSERT INTO attempt_answers (
        id, attempt_id, question_id, question_number, question_text, selected, selected_text,
        correct, correct_text, explanation, is_bookmarked, topic, time_taken_seconds
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "ans-old-arch",
      "att-old-arch",
      "gt-ex-archived_0",
      1,
      "What is 2 + 2?",
      "B",
      "4",
      "B",
      "4",
      "2 + 2 = 4",
      0,
      "Arithmetic",
      12
    );

  const makeClient = (user) => {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", user);
      await next();
    });
    app.route("/api/exams", examRoutes);
    app.route("/api/generated-tests", generatedTestRoutes);
    app.route("/api/attempts", attemptRoutes);
    app.route("/api/sync", syncRoutes);
    const env = { DB: d1, OWNER_EMAILS: ownerEmail, FIREBASE_PROJECT_ID: "eve-test" };
    return (path, init = {}) => app.fetch(new Request(`http://localhost${path}`, init), env, {});
  };

  return {
    sqlite,
    d1,
    studentReq: makeClient({ uid: "stu-1", email: "stu@eve.test", displayName: "Student One", isAdmin: false, emailVerified: true }),
    staffReq: makeClient({ uid: "staff-1", email: ownerEmail, displayName: "Staff Owner", isAdmin: true, emailVerified: true }),
  };
}

test("resolvePublishStatus never resolves archived to live while preserving inherit behavior", async () => {
  const { sqlite, d1 } = isolatedD1();
  try {
    sqlite
      .prepare("INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'cfg', ?, ?, 'owner')")
      .run(JSON.stringify({ default_publish_mode: "live" }), Date.now());

    assert.notEqual(await resolvePublishStatus(d1, { publish_mode: "archived" }), "live");
    assert.equal(await resolvePublishStatus(d1, { publish_mode: "inherit" }), "live");
    assert.equal(await resolvePublishStatus(d1, { publish_mode: "live" }), "live");
    assert.equal(await resolvePublishStatus(d1, { publish_mode: "paused" }), "paused");
    assert.equal(await resolvePublishStatus(d1, { publish_mode: "draft" }), "draft");
  } finally {
    sqlite.close();
  }
});

test("non-staff cannot see draft, paused, archived exams or sub-exams of hidden parents across list, detail, tests, and sync", async () => {
  clearInMemoryEdgeCache();
  const { sqlite, studentReq, staffReq } = setupVisibilityFixture();
  try {
    // 1. Exam list (GET /api/exams)
    const stuListRes = await studentReq("/api/exams");
    assert.equal(stuListRes.status, 200);
    const stuExamIds = new Set((await stuListRes.json()).data.map((e) => e.id));
    assert.deepEqual([...stuExamIds].sort(), ["ex-inherit", "ex-live", "sub-of-live"]);

    // Staff receives all exams including draft/paused/archived and hidden sub-exams
    const staffListRes = await staffReq("/api/exams");
    assert.equal(staffListRes.status, 200);
    const staffExamIds = new Set((await staffListRes.json()).data.map((e) => e.id));
    assert.equal(staffExamIds.size, 10);
    assert.ok(staffExamIds.has("ex-draft"));
    assert.ok(staffExamIds.has("ex-paused"));
    assert.ok(staffExamIds.has("ex-archived"));
    assert.ok(staffExamIds.has("sub-of-draft"));

    // 2. Exam detail & exam test list (GET /api/exams/:id, GET /api/exams/:id/tests)
    for (const visibleId of ["ex-live", "ex-inherit", "sub-of-live"]) {
      assert.equal((await studentReq(`/api/exams/${visibleId}`)).status, 200);
      const testsRes = await studentReq(`/api/exams/${visibleId}/tests`);
      assert.equal(testsRes.status, 200);
      assert.equal((await testsRes.json()).data.length, 1);
    }
    for (const hiddenId of [
      "ex-draft",
      "ex-paused",
      "ex-archived",
      "sub-draft-of-live",
      "sub-of-draft",
      "sub-of-paused",
      "sub-of-archived",
    ]) {
      assert.equal((await studentReq(`/api/exams/${hiddenId}`)).status, 403, `detail must hide ${hiddenId}`);
      assert.equal((await studentReq(`/api/exams/${hiddenId}/tests`)).status, 403, `tests must hide ${hiddenId}`);
      assert.equal((await staffReq(`/api/exams/${hiddenId}`)).status, 200, `staff detail allows ${hiddenId}`);
      assert.equal((await staffReq(`/api/exams/${hiddenId}/tests`)).status, 200, `staff tests allows ${hiddenId}`);
    }

    // 3. Generated tests list & detail (GET /api/generated-tests, GET /api/generated-tests/:id)
    const genListRes = await studentReq("/api/generated-tests");
    assert.equal(genListRes.status, 200);
    const genExamIds = new Set((await genListRes.json()).data.map((t) => t.examId));
    assert.deepEqual([...genExamIds].sort(), ["ex-inherit", "ex-live", "sub-of-live"]);

    for (const hiddenId of ["ex-draft", "ex-paused", "ex-archived", "sub-of-draft", "sub-of-paused", "sub-of-archived"]) {
      const filteredRes = await studentReq(`/api/generated-tests?examId=${hiddenId}`);
      assert.equal(filteredRes.status, 200);
      assert.equal((await filteredRes.json()).data.length, 0, `generated-tests?examId=${hiddenId} must be empty`);
      assert.equal((await studentReq(`/api/generated-tests/gt-${hiddenId}`)).status, 403);
    }
    assert.equal((await studentReq("/api/generated-tests/gt-ex-live")).status, 200);
    assert.equal((await studentReq("/api/generated-tests/gt-ex-inherit")).status, 200);

    // 4. Unified sync (GET /api/sync) hides hidden exams & their tests, but preserves past attempts
    const syncRes = await studentReq("/api/sync");
    assert.equal(syncRes.status, 200);
    const syncBody = await syncRes.json();
    assert.deepEqual(syncBody.exams.map((e) => e.id).sort(), ["ex-inherit", "ex-live", "sub-of-live"]);
    assert.deepEqual(syncBody.tests.map((t) => t.examId).sort(), ["ex-inherit", "ex-live", "sub-of-live"]);
    assert.equal(syncBody.attempts.length, 1);
    assert.equal(syncBody.attempts[0].id, "att-old-arch");
  } finally {
    clearInMemoryEdgeCache();
    sqlite.close();
  }
});

test("non-staff cannot start or submit new attempts on hidden exams or sub-exams of hidden parents, while live/inherit work and old results still load", async () => {
  clearInMemoryEdgeCache();
  const { sqlite, studentReq, staffReq } = setupVisibilityFixture();
  try {
    // Hidden exams & sub-exams of hidden parents reject new start and new practice submit
    for (const hiddenId of [
      "ex-draft",
      "ex-paused",
      "ex-archived",
      "sub-draft-of-live",
      "sub-of-draft",
      "sub-of-paused",
      "sub-of-archived",
    ]) {
      const startRes = await studentReq("/api/attempts/start", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId: `${hiddenId}__gt-${hiddenId}` }),
      });
      assert.equal(startRes.status, 403, `start must reject ${hiddenId}`);

      const practiceSubmitRes = await studentReq("/api/attempts/submit", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          examId: hiddenId,
          examName: hiddenId,
          practice: true,
          clientAttemptId: `prac-${hiddenId}`,
          answers: [],
        }),
      });
      assert.equal(practiceSubmitRes.status, 403, `submit must reject ${hiddenId}`);
    }

    // Live and inherit exams allow start & submit
    for (const visibleId of ["ex-live", "ex-inherit", "sub-of-live"]) {
      const startRes = await studentReq("/api/attempts/start", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId: `${visibleId}__gt-${visibleId}` }),
      });
      assert.equal(startRes.status, 200, `start must succeed for ${visibleId}`);
      const startJson = await startRes.json();
      assert.ok(startJson.data.clientAttemptId);

      const submitRes = await studentReq("/api/attempts/submit", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          examId: `${visibleId}__gt-${visibleId}`,
          examName: visibleId,
          clientAttemptId: startJson.data.clientAttemptId,
          answers: [{ questionId: `gt-${visibleId}_0`, selected: "B", timeTakenSeconds: 5 }],
        }),
      });
      assert.equal(submitRes.status, 200, `submit must succeed for ${visibleId}`);
      assert.equal((await submitRes.json()).data.score, 1);
    }

    // Old attempt history, study summary, and idempotent result lookup still work for archived exam
    const historyRes = await studentReq("/api/attempts");
    assert.equal(historyRes.status, 200);
    const history = (await historyRes.json()).data;
    assert.ok(history.some((a) => a.id === "att-old-arch" && a.answers.length === 1));

    const studyRes = await studentReq("/api/attempts/study-summary");
    assert.equal(studyRes.status, 200);

    const oldResumeRes = await studentReq("/api/attempts/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: "ex-archived__gt-ex-archived", resumeAttemptId: "cid-old-arch" }),
    });
    assert.equal(oldResumeRes.status, 200);
    assert.equal((await oldResumeRes.json()).data.alreadySubmitted, true);

    const idempotentSubmitRes = await studentReq("/api/attempts/submit", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId: "ex-archived__gt-ex-archived",
        examName: "Archived Exam",
        clientAttemptId: "cid-old-arch",
        answers: [],
      }),
    });
    assert.equal(idempotentSubmitRes.status, 200);
    assert.equal((await idempotentSubmitRes.json()).data.attemptId, "att-old-arch");

    // Staff can still preview/start archived exam
    const staffStartRes = await staffReq("/api/attempts/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: "ex-archived__gt-ex-archived" }),
    });
    assert.equal(staffStartRes.status, 200);
  } finally {
    clearInMemoryEdgeCache();
    sqlite.close();
  }
});

test("edge cache isolates staff from student exam cache and purges exam + per-exam test caches on status change", async () => {
  clearInMemoryEdgeCache();
  const { sqlite, studentReq, staffReq } = setupVisibilityFixture();
  try {
    // Populate student edge cache for /api/exams and /api/generated-tests?examId=ex-live
    const stuExams1 = await studentReq("/api/exams");
    assert.equal(stuExams1.headers.get("X-Eve-Edge-Cache"), "MISS");
    const stuExams2 = await studentReq("/api/exams");
    assert.equal(stuExams2.headers.get("X-Eve-Edge-Cache"), "HIT");

    const stuTests1 = await studentReq("/api/generated-tests?examId=ex-live");
    assert.equal(stuTests1.headers.get("X-Eve-Edge-Cache"), "MISS");
    assert.equal((await stuTests1.json()).data.length, 1);

    // Staff request never reads student cache and sees hidden exams too
    const staffExams = await staffReq("/api/exams");
    assert.equal(staffExams.headers.get("X-Eve-Edge-Cache"), null);
    assert.equal((await staffExams.json()).data.length, 10);

    // Archive ex-live via PUT /api/exams/ex-live -> must purge /api/exams and /api/generated-tests?examId=ex-live
    const putRes = await staffReq("/api/exams/ex-live", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ publishMode: "archived" }),
    });
    assert.equal(putRes.status, 200);

    const stuExamsAfter = await studentReq("/api/exams");
    assert.equal(stuExamsAfter.headers.get("X-Eve-Edge-Cache"), "MISS");
    const idsAfter = (await stuExamsAfter.json()).data.map((e) => e.id);
    assert.deepEqual(idsAfter, ["ex-inherit"]);

    const stuTestsAfter = await studentReq("/api/generated-tests?examId=ex-live");
    assert.equal(stuTestsAfter.headers.get("X-Eve-Edge-Cache"), "MISS");
    assert.equal((await stuTestsAfter.json()).data.length, 0);
  } finally {
    clearInMemoryEdgeCache();
    sqlite.close();
  }
});

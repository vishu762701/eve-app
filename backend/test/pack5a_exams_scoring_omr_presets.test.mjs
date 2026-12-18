import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { examRoutes } from "../src/routes/exams.ts";
import { adminExamPresetsRoutes } from "../src/routes/admin/adminExamPresets.ts";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { evaluateAttemptRational, normalizeFlexibleCutoffs, resolveCanonicalMarkingRules } from "../src/util/examScoring.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function createTestHarness(db, actorState) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { ...actorState.user });
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/admin", adminExamPresetsRoutes);
  app.route("/api/attempts", attemptRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/leaderboard", leaderboardRoutes);

  const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function makeQuestions(count, correctAnswer = "A") {
  return Array.from({ length: count }, (_, idx) => ({
    questionText: `Question #${idx + 1}`,
    optionA: "Option A",
    optionB: "Option B",
    optionC: "Option C",
    optionD: "Option D",
    correctAnswer,
    explanation: `Explanation ${idx + 1}`,
    topic: idx % 2 === 0 ? "History" : "Polity",
  }));
}

test("exact rational scoring handles RAS Pre (200/150 + 1/3) and REET OMR 5th-option (wrong=0, blank=1/3, >10% disqualification)", () => {
  // 1. RAS Pre exact rational: 150 Qs, 200 total marks (+4/3 per Q), wrong = 1/3 (-4/9), OMR blank = 1/3 (-4/9)
  const rasRules = resolveCanonicalMarkingRules(
    {
      totalMarks: 200,
      wrongPenalty: "1/3",
      omrFifthOptionEnabled: true,
      explicitEPenalty: "0",
      blankPenalty: "1/3",
      disqualifyBlankPct: 10,
    },
    { questionCount: 150 }
  );
  assert.equal(rasRules.marksPerQuestionNum, 4);
  assert.equal(rasRules.marksPerQuestionDen, 3);

  // 100 correct (+400/3), 27 wrong (-12), 18 Option E (0 penalty), 5 completely blank (-20/9)
  // Net = 400/3 - 12 - 20/9 = (1200 - 108 - 20) / 9 = 1072 / 9 = 119.1111... -> 119.11
  const rasItems = [
    ...Array.from({ length: 100 }, () => ({ correctAnswer: "A", selected: "A" })),
    ...Array.from({ length: 27 }, () => ({ correctAnswer: "A", selected: "B" })),
    ...Array.from({ length: 18 }, () => ({ correctAnswer: "A", selected: "E" })),
    ...Array.from({ length: 5 }, () => ({ correctAnswer: "A", selected: "" })),
  ];
  const rasEval = evaluateAttemptRational(rasItems, rasRules);
  assert.equal(rasEval.correct, 100);
  assert.equal(rasEval.wrong, 27);
  assert.equal(rasEval.explicitECount, 18);
  assert.equal(rasEval.unmarkedCount, 5);
  assert.equal(rasEval.unattempted, 23);
  assert.equal(rasEval.blankPenaltyTotal, 2.22);
  assert.equal(rasEval.disqualifiedBlankRule, false);
  assert.equal(rasEval.score, 119.11);

  // 2. REET OMR rule: wrong = 0, blank = 1/3, explicit E = 0, >10% unmarked disqualifies
  const reetRules = resolveCanonicalMarkingRules(
    {
      totalMarks: 150,
      wrongPenalty: "0",
      omrFifthOptionEnabled: true,
      explicitEPenalty: "0",
      blankPenalty: "1/3",
      disqualifyBlankPct: 10,
    },
    { questionCount: 150 }
  );
  // 16 unmarked out of 150 (10.67% > 10%) -> disqualifiedBlankRule = true, blankPenaltyTotal = 5.33
  const reetItems = [
    ...Array.from({ length: 100 }, () => ({ correctAnswer: "A", selected: "A" })),
    ...Array.from({ length: 20 }, () => ({ correctAnswer: "A", selected: "B" })),
    ...Array.from({ length: 14 }, () => ({ correctAnswer: "A", selected: "E" })),
    ...Array.from({ length: 16 }, () => ({ correctAnswer: "A", selected: "" })),
  ];
  const reetEval = evaluateAttemptRational(reetItems, reetRules);
  assert.equal(reetEval.wrongPenaltyTotal, 0);
  assert.equal(reetEval.blankPenaltyTotal, 5.33);
  assert.equal(reetEval.score, 94.67);
  assert.equal(reetEval.disqualifiedBlankRule, true);
});

test("POST/PUT /api/admin/exam-presets serves and updates Rajasthan + All-India presets & bundles", async () => {
  await isolatedD1(async ({ d1, sqlite }) => {
    const now = Date.now();
    sqlite.prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)").run(OWNER_EMAIL, OWNER_EMAIL, now);
    const actor = { user: { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true } };
    const { req } = createTestHarness(d1, actor);

    const listRes = await req("/api/admin/exam-presets");
    assert.equal(listRes.status, 200);
    assert.equal(listRes.headers.get("Cache-Control"), "no-store");
    const listJson = await listRes.json();
    assert.ok(listJson.data.length >= 25);
    assert.ok(listJson.data.some((p) => p.slug === "rpsc-ras-pre" && p.markingRules.omrFifthOptionEnabled === true));
    assert.ok(listJson.data.some((p) => p.slug === "reet-bundle" && p.isBundle === true && p.bundleSubExams.length === 2));

    const ras = listJson.data.find((p) => p.slug === "rpsc-ras-pre");
    const updateRes = await req(`/api/admin/exam-presets/${ras.id}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ verifiedOn: "2020-01-15", officialSourceUrl: "https://rpsc.rajasthan.gov.in/" }),
    });
    assert.equal(updateRes.status, 200);
    const updatedJson = await updateRes.json();
    assert.equal(updatedJson.data.isStale, true);
    assert.equal(updatedJson.data.verifiedOn, "2020-01-15");
  });
});

test("SQL counts eliminate 0-tests flash, subExams[] > 10 fails atomically, and admin gets no-store header", async () => {
  await isolatedD1(async ({ d1, sqlite }) => {
    const now = Date.now();
    sqlite.prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)").run(OWNER_EMAIL, OWNER_EMAIL, now);
    const actor = { user: { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true } };
    const { req } = createTestHarness(d1, actor);

    // Reject > 10 atomic subExams
    const tooManyRes = await req("/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Too Many Subs",
        category: "SSC",
        questionCount: 100,
        timeLimitMinutes: 60,
        subExams: Array.from({ length: 11 }, (_, i) => ({ examName: `Sub ${i + 1}`, questionCount: 50, timeLimitMinutes: 30 })),
      }),
    });
    assert.equal(tooManyRes.status, 400);
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM exams").get().cnt, 0);

    // Atomic bundle create (parent + 2 sub-exams with sections)
    const bundleRes = await req("/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "REET Pack Bundle",
        category: "Teaching",
        questionCount: 10,
        timeLimitMinutes: 30,
        publishMode: "live",
        avatarEmoji: "📦",
        avatarColor: 3,
        subExams: [
          { examName: "Level 1", questionCount: 10, timeLimitMinutes: 30, sections: [{ name: "Part A", questionCount: 5 }, { name: "Part B", questionCount: 5 }] },
          { examName: "Level 2", questionCount: 10, timeLimitMinutes: 30 },
        ],
      }),
    });
    assert.equal(bundleRes.status, 201);
    const bundleJson = await bundleRes.json();
    assert.equal(bundleJson.data.subExams.length, 2);
    const parentId = bundleJson.data.id;
    const sub1Id = bundleJson.data.subExams[0].id;

    // Section sum mismatch is hard-rejected
    const badSecRes = await req(`/api/exams/${parentId}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ sections: [{ name: "Only 4", questionCount: 4 }] }),
    });
    assert.equal(badSecRes.status, 400);

    // Insert 1 live test + 1 draft test directly on sub1Id and check parent SQL grouped rollup counts
    sqlite
      .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .run("gt-1", sub1Id, "Level 1", "Test 1", "L1 Mock 1", now, "live", 10, JSON.stringify(makeQuestions(10)), "full");
    sqlite
      .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .run("gt-2", sub1Id, "Level 1", "Test 2", "L1 Mock 2", now, "draft", 10, JSON.stringify(makeQuestions(10)), "full");

    const examsRes = await req("/api/exams");
    assert.equal(examsRes.status, 200);
    assert.equal(examsRes.headers.get("Cache-Control"), "no-store");
    const examsJson = await examsRes.json();
    const parentRow = examsJson.data.find((e) => e.id === parentId);
    const subRow = examsJson.data.find((e) => e.id === sub1Id);
    assert.equal(parentRow.subExamCount, 2);
    assert.equal(parentRow.liveTestCount, 1);
    assert.equal(parentRow.totalTestCount, 2);
    assert.equal(subRow.liveTestCount, 1);
    assert.equal(subRow.totalTestCount, 2);
  });
});

test("immutable attempt snapshot, extraMinutesForE, access_rule, and module toggles are server-enforced", async () => {
  await isolatedD1(async ({ d1, sqlite }) => {
    const now = Date.now();
    sqlite.prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)").run(OWNER_EMAIL, OWNER_EMAIL, now);
    sqlite.prepare("INSERT INTO users (id, uid, email, display_name, category, is_premium, created_at, last_active) VALUES (?, ?, ?, ?, ?, 0, ?, ?)").run("stu-1", "stu-1", "s1@eve.test", "Student 1", "MBC (NCL)", now, now);

    const actor = { user: { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true } };
    const { req } = createTestHarness(d1, actor);

    const createRes = await req("/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RAS Pre Live",
        category: "RAS",
        timeLimitMinutes: 30,
        questionCount: 10,
        publishMode: "live",
        accessRule: "first_n_free",
        freeMockLimit: 1,
        enableTopicTests: false,
        enableLeaderboard: false,
        cutoffs: { General: 12, "OBC (NCL)": 11, "MBC (NCL)": 10.5, PwD: 8 },
        officialCutoffYear: 2024,
        officialCutoffs: { General: 10.5, "MBC (NCL)": 9.5 },
        markingRules: {
          totalMarks: 20,
          wrongPenalty: "1/3",
          omrFifthOptionEnabled: true,
          explicitEPenalty: "0",
          blankPenalty: "1/3",
          disqualifyBlankPct: 10,
          extraMinutesForE: 10,
        },
      }),
    });
    assert.equal(createRes.status, 201);
    const examId = (await createRes.json()).data.id;

    sqlite
      .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .run("t1", examId, "RAS Pre Live", "Test 1", "Full 1", now, "live", 10, JSON.stringify(makeQuestions(10)), "full");
    sqlite
      .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .run("t2", examId, "RAS Pre Live", "Test 2", "Full 2", now, "live", 10, JSON.stringify(makeQuestions(10)), "full");
    sqlite
      .prepare("INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .run("top1", examId, "RAS Pre Live", "Part 1", "Topic 1", now, "live", 10, JSON.stringify(makeQuestions(10)), "topic");

    // Switch actor to student
    actor.user = { uid: "stu-1", email: "s1@eve.test", isAdmin: false };

    // Disabled module (topic tests) must reject on student GET /api/exams/:id/tests and /start
    const stuTests = await (await req(`/api/exams/${examId}/tests`)).json();
    assert.equal(stuTests.data.length, 2);
    const topicStart = await req("/api/attempts/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: `${examId}__top1` }),
    });
    assert.equal(topicStart.status, 403);
    assert.equal((await topicStart.json()).code, "MODULE_DISABLED");

    // Disabled leaderboard must reject on GET /api/leaderboard
    const lbRes = await req(`/api/leaderboard?examId=${examId}__t1`);
    assert.equal(lbRes.status, 403);
    assert.equal((await lbRes.json()).code, "LEADERBOARD_DISABLED");

    // Start mock 1: honors extraMinutesForE (30 + 10 = 40 min = 2400s) and freezes snapshot
    const start1 = await req("/api/attempts/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: `${examId}__t1` }),
    });
    assert.equal(start1.status, 200);
    const s1Data = (await start1.json()).data;
    assert.equal(s1Data.timeLimitSeconds, 2400);
    assert.equal(s1Data.omrFifthOptionEnabled, true);
    assert.equal(s1Data.extraMinutesForE, 10);

    // Admin mutates marking rules mid-test to 1 mark/Q, wrong 0, no OMR
    actor.user = { uid: "admin-1", email: OWNER_EMAIL, isAdmin: true };
    const mutRes = await req(`/api/exams/${examId}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        markingRules: { totalMarks: 10, wrongPenalty: "0", omrFifthOptionEnabled: false, blankPenalty: "0" },
      }),
    });
    assert.equal(mutRes.status, 200);

    // Student submits mock 1: MUST grade using original frozen snapshot (+2/Q, wrong 1/3, blank 1/3, Option E active!)
    actor.user = { uid: "stu-1", email: "s1@eve.test", isAdmin: false };
    const answers = s1Data.questions.map((q, idx) => ({
      questionId: q.id,
      selected: idx < 5 ? "A" : idx < 7 ? "E" : "", // 5 correct (+10), 2 Option E (0), 3 unmarked (-2 -> 3/10 = 30% > 10% disqualified!)
      timeTakenSeconds: 10,
    }));
    const sub1 = await req("/api/attempts/submit", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId: `${examId}__t1`,
        clientAttemptId: s1Data.clientAttemptId,
        answers,
        totalTimeTakenSeconds: 120,
      }),
    });
    assert.equal(sub1.status, 200);
    const subData = (await sub1.json()).data;
    assert.equal(subData.correct, 5);
    assert.equal(subData.explicitECount, 2);
    assert.equal(subData.unmarkedCount, 3);
    assert.equal(subData.blankPenaltyTotal, 2);
    assert.equal(subData.disqualifiedBlankRule, true);
    assert.equal(subData.score, 8);
    assert.equal(subData.maxScore, 20);

    // Second distinct mock test must be blocked by first_n_free (freeMockLimit = 1)
    const start2 = await req("/api/attempts/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: `${examId}__t2` }),
    });
    assert.equal(start2.status, 403);
    assert.equal((await start2.json()).code, "FREE_MOCK_LIMIT_REACHED");
  });
});

test("flexible cutoff normalization accepts MBC (NCL), PwD, custom keys while rejecting invalid entries", () => {
  const valid = normalizeFlexibleCutoffs({
    General: 120.5,
    "MBC (NCL)": 108,
    PwD: 85,
    "TSP / Non-TSP": 92.25,
  });
  assert.deepEqual(valid, {
    General: 120.5,
    "MBC (NCL)": 108,
    PwD: 85,
    "TSP / Non-TSP": 92.25,
  });
  assert.equal(normalizeFlexibleCutoffs({ General: -5 }), null);
});

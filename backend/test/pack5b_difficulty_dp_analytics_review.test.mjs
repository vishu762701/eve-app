import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { syncRoutes } from "../src/routes/sync.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import {
  formatDifficultyLabel,
  pickDeterministicRandomDifficulty,
  resolvePerformanceGuidedDifficulty,
  validateSectionDistribution,
} from "../src/util/difficultyEngine.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.app";
const STUDENT_EMAIL = "student@eve.app";
const MCP_SECRET = "eve-pack5b-mcp-secret-1234567890abcdef";

function makeEnv(d1, overrides = {}) {
  return {
    DB: d1,
    FIREBASE_PROJECT_ID: "eve-pack5b-test",
    EVE_MCP_SECRET: MCP_SECRET,
    OWNER_EMAILS: OWNER_EMAIL,
    ...overrides,
  };
}

function buildApp(d1, actorState) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = makeEnv(d1);
    c.set("user", { ...actorState.user });
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/sync", syncRoutes);
  app.route("/api/admin", adminRoutes);
  return (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), makeEnv(d1), {});
}

async function callMcpTool(env, name, args = {}) {
  const req = new Request("https://eve-backend.test/mcp", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      Authorization: `Bearer ${MCP_SECRET}`,
    },
    body: JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method: "tools/call",
      params: { name, arguments: args },
    }),
  });
  const res = await worker.fetch(req, env, {});
  assert.equal(res.status, 200);
  const rpcBody = await res.json();
  const result = rpcBody.result;
  assert.ok(result && Array.isArray(result.content));
  const rawText = String(result.content[0].text || "");
  let data;
  try {
    data = JSON.parse(rawText);
  } catch {
    data = { rawText };
  }
  return { isError: Boolean(result.isError), data };
}

function seedAdmins(sqlite) {
  const now = Date.now();
  sqlite
    .prepare(
      "INSERT OR REPLACE INTO admins (email, created_at, is_owner) VALUES (?, ?, 1)"
    )
    .run(OWNER_EMAIL, now);
  sqlite
    .prepare(
      "INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)"
    )
    .run(
      OWNER_EMAIL,
      JSON.stringify(["manage_exams", "manage_generated_tests", "view_analytics_logs", "manage_admins"]),
      "Owner",
      now
    );
}

function makeRichQuestion(idx, topic, section = {}) {
  const words = [
    "Constitution", "Parliament", "Judiciary", "Monetary", "Biosphere",
    "Harappan", "Thermodynamics", "Federalism", "Optics", "Ecosystem",
  ];
  const kw = words[idx % words.length];
  return {
    questionText: `Pack5B Q${idx + 1}: Analyze ${kw} principle #${idx + 101} in ${topic} with primary context?`,
    optionA: `Statement ${idx + 1}A on ${kw}`,
    optionB: `Statement ${idx + 1}B on ${topic}`,
    optionC: `Statement ${idx + 1}C alternative`,
    optionD: `Statement ${idx + 1}D neither`,
    correctAnswer: idx % 2 === 0 ? "A" : "B",
    explanation: `Detailed analytical explanation for Q${idx + 1} covering ${topic} and ${kw}.`,
    topic,
    questionTextHi: `प्रश्न ${idx + 1}: ${topic} के अंतर्गत ${kw} सिद्धांत का विश्लेषण करें?`,
    optionAHi: `विकल्प ${idx + 1}A`,
    optionBHi: `विकल्प ${idx + 1}B`,
    optionCHi: `विकल्प ${idx + 1}C`,
    optionDHi: `विकल्प ${idx + 1}D`,
    explanationHi: `प्रश्न ${idx + 1} की विस्तृत व्याख्या (${topic})।`,
    ...(section.sectionId ? { sectionId: section.sectionId } : {}),
    ...(section.sectionName ? { sectionName: section.sectionName } : {}),
  };
}

test("Pack 5B difficulty helpers: canonical labels, deterministic random run ID, adaptive min-sample guard & section validation", () => {
  assert.equal(formatDifficultyLabel("extra_hard"), "Extreme");
  assert.equal(formatDifficultyLabel("random"), "Random");
  assert.equal(formatDifficultyLabel("adaptive"), "Performance-Guided");
  assert.equal(formatDifficultyLabel(""), "");

  const picked1 = pickDeterministicRandomDifficulty("run_fixed_abc");
  const picked2 = pickDeterministicRandomDifficulty("run_fixed_abc");
  assert.equal(picked1, picked2);
  assert.ok(["easy", "medium", "hard", "extra_hard", "mixed"].includes(picked1));

  // Minimum sample guard (< 5 attempts -> safe "medium" fallback)
  const lowSample = resolvePerformanceGuidedDifficulty({ sampleCount: 3, avgNormalizedPct: 18 });
  assert.equal(lowSample.resolvedDifficulty, "medium");
  assert.match(lowSample.rationale, /3\/5 minimum/);

  // >= 5 attempts with low avg -> easy; high avg -> hard / extra_hard
  assert.equal(
    resolvePerformanceGuidedDifficulty({ sampleCount: 5, avgNormalizedPct: 31 }).resolvedDifficulty,
    "easy"
  );
  assert.equal(
    resolvePerformanceGuidedDifficulty({ sampleCount: 6, avgNormalizedPct: 81 }).resolvedDifficulty,
    "hard"
  );
  assert.equal(
    resolvePerformanceGuidedDifficulty({ sampleCount: 8, avgNormalizedPct: 91 }).resolvedDifficulty,
    "extra_hard"
  );

  const secCheck = validateSectionDistribution(
    [makeRichQuestion(0, "Polity", { sectionId: "sec-a", sectionName: "Part A" })],
    [
      { id: "sec-a", name: "Part A", questionCount: 2, positiveMarks: 2, negativeMarks: 0.5 },
      { id: "sec-b", name: "Part B", questionCount: 1, positiveMarks: 2, negativeMarks: 0.5 },
    ]
  );
  assert.equal(secCheck.valid, false);
  assert.match(secCheck.error, /section/i);
});

test("Pack 5B MCP context & upload: random run locking, adaptive evidence, sections, and customPromptNotes", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const actorState = { user: { email: OWNER_EMAIL, uid: "owner-1", name: "Owner", isAdmin: true } };
  const req = buildApp(d1, actorState);
  const env = makeEnv(d1);

  const sections = [
    { id: "sec-pol", name: "Polity", questionCount: 2, positiveMarks: 2, negativeMarks: 0.5 },
    { id: "sec-hist", name: "History", questionCount: 2, positiveMarks: 2, negativeMarks: 0.5 },
  ];
  const createRes = await req("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      id: "exam-pack5b-rnd",
      examName: "RAS Prelims Random",
      timeLimitMinutes: 60,
      category: "State PSC",
      syllabus: "Polity, History, Geography",
      questionCount: 4,
      aiDifficulty: "random",
      aiLanguage: "bilingual",
      aiPrompt: "Generate authentic RAS Prelims MCQs.",
      customPromptNotes: "Prefer 2024 pattern assertion-reason statements.",
      sections,
    }),
  });
  assert.equal(createRes.status, 201);
  const createdJson = await createRes.json();
  const createdExam = createdJson.data || createdJson;
  const createdExamId = createdExam.id;
  assert.ok(createdExamId);

  const fetchedJson = await (await req(`/api/exams/${createdExamId}`)).json();
  const fetchedExam = fetchedJson.data || fetchedJson;
  assert.equal(fetchedExam.aiDifficulty, "random");
  assert.equal(fetchedExam.difficultyMode, "random");
  assert.equal(
    fetchedExam.customPromptNotes,
    "Prefer 2024 pattern assertion-reason statements."
  );

  // First MCP context call issues generationRunId + locked resolvedDifficulty (not "random")
  const ctx1 = await callMcpTool(env, "eve_get_exam_generation_context", { examId: createdExamId });
  assert.equal(ctx1.isError, false);
  assert.ok(ctx1.data.generationRunId);
  assert.equal(ctx1.data.difficultyMode, "random");
  assert.ok(["easy", "medium", "hard", "extra_hard", "mixed"].includes(ctx1.data.resolvedDifficulty));
  assert.equal(ctx1.data.customPromptNotes, "Prefer 2024 pattern assertion-reason statements.");
  assert.equal(ctx1.data.sections.length, 2);
  assert.ok(Array.isArray(ctx1.data.uncoveredTopics));
  assert.ok(Array.isArray(ctx1.data.difficultyPerformance?.difficultyBreakdown));

  // Refetching with same generationRunId preserves exact resolvedDifficulty
  const ctxRefetch = await callMcpTool(env, "eve_get_exam_generation_context", {
    examId: createdExamId,
    generationRunId: ctx1.data.generationRunId,
  });
  assert.equal(ctxRefetch.isError, false);
  assert.equal(ctxRefetch.data.generationRunId, ctx1.data.generationRunId);
  assert.equal(ctxRefetch.data.resolvedDifficulty, ctx1.data.resolvedDifficulty);

  // Switch exam to adaptive (Performance-Guided), seed 5 low-scoring attempts -> resolves "easy"
  const putRes = await req(`/api/exams/${createdExamId}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ difficultyMode: "adaptive" }),
  });
  assert.equal(putRes.status, 200);

  const now = Date.now();
  for (let i = 0; i < 5; i++) {
    sqlite
      .prepare(
        `INSERT INTO attempts (
          id, user_id, display_name, exam_id, exam_name, category, score, total, correct,
          wrong, unattempted, timestamp, time_taken_seconds, counted
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)`
      )
      .run(
        `att-adap-${i}`,
        `user${i}`,
        `User ${i}`,
        createdExamId,
        "RAS Prelims Random",
        "State PSC",
        3,
        10,
        3,
        4,
        3,
        now - i * 3600 * 1000,
        120
      );
  }
  const adapCtx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: createdExamId });
  assert.equal(adapCtx.isError, false);
  assert.equal(adapCtx.data.difficultyMode, "adaptive");
  assert.equal(adapCtx.data.resolvedDifficulty, "easy");
  assert.ok(adapCtx.data.difficultyEvidence.sampleCount >= 5);

  // Upload rejecting "random" / "adaptive" as resolved difficulty
  const badDiffUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: createdExamId,
    title: "Should Reject Meta Difficulty",
    difficulty: "random",
    generationRunId: adapCtx.data.generationRunId,
    promptFingerprint: adapCtx.data.promptFingerprint,
    questions: [
      makeRichQuestion(0, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(1, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(2, "History", { sectionId: "sec-hist", sectionName: "History" }),
      makeRichQuestion(3, "History", { sectionId: "sec-hist", sectionName: "History" }),
    ],
  });
  assert.equal(badDiffUpload.isError, true);

  // Upload rejecting mismatched section distribution (3 Polity + 1 History instead of 2 + 2)
  const badSecUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: createdExamId,
    requestId: "req-pack5b-bad-sec-1",
    title: "Should Reject Section Mismatch",
    difficulty: adapCtx.data.resolvedDifficulty,
    generationRunId: adapCtx.data.generationRunId,
    promptFingerprint: adapCtx.data.promptFingerprint,
    questions: [
      makeRichQuestion(0, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(1, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(2, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(3, "History", { sectionId: "sec-hist", sectionName: "History" }),
    ],
  });
  assert.equal(badSecUpload.isError, true);
  assert.match(JSON.stringify(badSecUpload.data), /section/i);

  // Valid upload with matching section distribution & locked resolved difficulty
  const goodUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: createdExamId,
    requestId: "req-pack5b-good-sec-1",
    title: "Mock Test Valid Sectioned",
    difficulty: adapCtx.data.resolvedDifficulty,
    generationRunId: adapCtx.data.generationRunId,
    promptFingerprint: adapCtx.data.promptFingerprint,
    questions: [
      makeRichQuestion(0, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(1, "Polity", { sectionId: "sec-pol", sectionName: "Polity" }),
      makeRichQuestion(2, "History", { sectionId: "sec-hist", sectionName: "History" }),
      makeRichQuestion(3, "History", { sectionId: "sec-hist", sectionName: "History" }),
    ],
  });
  assert.equal(goodUpload.isError, false, JSON.stringify(goodUpload.data));
  assert.equal(goodUpload.data.difficulty, "easy");
  assert.equal(goodUpload.data.difficultyMode, "adaptive");
  assert.equal(goodUpload.data.validationStatus, "clean");
});

test("Pack 5B DP inheritance (Test -> Leaf -> Parent -> Default) across admin, student, sync & reset", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const actorState = { user: { email: OWNER_EMAIL, uid: "owner-1", name: "Owner", isAdmin: true } };
  const req = buildApp(d1, actorState);
  const now = Date.now();

  // Parent exam with avatar + Child exam with NO avatar -> child test inherits parent DP
  sqlite
    .prepare(
      `INSERT INTO exams (
        id, exam_name, time_limit_minutes, category, syllabus, question_count,
        avatar_url, avatar_emoji, avatar_color
      ) VALUES (?, ?, 60, 'PSC', 'Polity', 2, ?, ?, ?)`
    )
    .run("parent-ras", "RAS", "https://cdn.test/parent.png", "tg_anim:111:ff112233", "#112233");

  sqlite
    .prepare(
      `INSERT INTO exams (
        id, exam_name, parent_exam_id, time_limit_minutes, category, syllabus, question_count
      ) VALUES (?, ?, ?, 60, 'PSC', 'Polity', 2)`
    )
    .run("leaf-ras-p1", "Paper 1", "parent-ras");

  const validJson = JSON.stringify([makeRichQuestion(0, "Polity"), makeRichQuestion(1, "History")]);
  // Test A has no custom DP (inherits parent), Test B has own custom DP
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, test_kind, topic_id, question_count, questions_json,
        status, review_status, difficulty, difficulty_mode, validation_status, validation_report_json,
        avatar_url, avatar_emoji, avatar_color, generated_at
      ) VALUES (?, ?, 'Paper 1', '1', ?, 'full', '', 2, ?, 'live', 'approved', 'hard', 'hard', 'clean', '{}', ?, ?, ?, ?)`
    )
    .run("test-inherit-parent", "leaf-ras-p1", "Paper 1 Test 1", validJson, "", "", "", now);
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, test_kind, topic_id, question_count, questions_json,
        status, review_status, difficulty, difficulty_mode, validation_status, validation_report_json,
        avatar_url, avatar_emoji, avatar_color, generated_at
      ) VALUES (?, ?, 'Paper 1', '2', ?, 'full', '', 2, ?, 'live', 'approved', 'mixed', 'mixed', 'clean', '{}', ?, ?, ?, ?)`
    )
    .run(
      "test-custom-dp",
      "leaf-ras-p1",
      "Paper 1 Test 2",
      validJson,
      "https://cdn.test/custom.png",
      "tg_anim:999:ff445566",
      "#445566",
      now - 1000
    );

  // Admin list resolves Parent DP on test-inherit-parent and Test DP on test-custom-dp
  const adminList = await (await req("/api/generated-tests")).json();
  const tParent = (adminList.data || []).find((t) => t.id === "test-inherit-parent");
  const tCustom = (adminList.data || []).find((t) => t.id === "test-custom-dp");
  assert.equal(tParent.avatarSource, "parent");
  assert.equal(tParent.hasCustomAvatar, false);
  assert.equal(tParent.avatarUrl, "https://cdn.test/parent.png");
  assert.equal(tParent.difficulty, "hard");

  assert.equal(tCustom.avatarSource, "test");
  assert.equal(tCustom.hasCustomAvatar, true);
  assert.equal(tCustom.avatarUrl, "https://cdn.test/custom.png");

  // Give leaf exam its own DP -> test-inherit-parent now resolves from "exam" (leaf)
  sqlite
    .prepare("UPDATE exams SET avatar_url = ?, avatar_emoji = ?, avatar_color = ? WHERE id = ?")
    .run("https://cdn.test/leaf.png", "", "#223344", "leaf-ras-p1");

  // Student endpoint & GET /:id & /api/exams/:id/tests & /api/sync see identical inheritance
  actorState.user = { email: STUDENT_EMAIL, uid: "stu-1", name: "Student", isAdmin: false };
  const stuTests = await (await req("/api/exams/leaf-ras-p1/tests")).json();
  const stuTParent = (stuTests.data || stuTests.tests || []).find((t) => t.id === "test-inherit-parent");
  assert.equal(stuTParent.avatarSource, "exam");
  assert.equal(stuTParent.avatarUrl, "https://cdn.test/leaf.png");

  const stuSingleWrap = await (await req("/api/generated-tests/test-inherit-parent")).json();
  const stuSingle = stuSingleWrap.data || stuSingleWrap;
  assert.equal(stuSingle.avatarSource, "exam");
  assert.equal(stuSingle.avatarUrl, "https://cdn.test/leaf.png");
  assert.equal(stuSingle.hasCustomAvatar, false);

  const syncRes = await (await req("/api/sync")).json();
  const syncList = syncRes.tests || syncRes.data?.tests || [];
  const syncT = syncList.find((t) => t.id === "test-inherit-parent");
  assert.equal(syncT.avatarSource, "exam");
  assert.equal(syncT.avatarUrl, "https://cdn.test/leaf.png");
  assert.equal(syncT.hasCustomAvatar, false);

  // Admin resets test-custom-dp avatar -> reverts cleanly to leaf exam DP (does not copy into row)
  actorState.user = { email: OWNER_EMAIL, uid: "owner-1", name: "Owner", isAdmin: true };
  const resetRes = await req("/api/generated-tests/test-custom-dp/avatar", { method: "DELETE" });
  assert.equal(resetRes.status, 200);
  const resetWrap = await resetRes.json();
  const resetJson = resetWrap.data || resetWrap;
  assert.equal(resetJson.hasCustomAvatar, false);
  assert.equal(resetJson.avatarSource, "exam");
  assert.equal(resetJson.avatarUrl, "https://cdn.test/leaf.png");
});

test("Pack 5B Review Queue approve-all-clean re-verifies on server and skips dirty/warnings/tampered rows", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const actorState = { user: { email: OWNER_EMAIL, uid: "owner-1", name: "Owner", isAdmin: true } };
  const req = buildApp(d1, actorState);
  const now = Date.now();

  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, time_limit_minutes, category, syllabus, question_count)
       VALUES ('ex-rev', 'SI Paper', 60, 'Police', 'Polity', 2)`
    )
    .run();

  const cleanJson = JSON.stringify([makeRichQuestion(0, "Polity"), makeRichQuestion(1, "History")]);
  // 1. Genuine clean pending test
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, test_kind, question_count, questions_json,
        status, review_status, difficulty, validation_status, validation_report_json, generated_at
      ) VALUES ('t-clean', 'ex-rev', 'SI Paper', '1', 'Clean Test', 'full', 2, ?, 'draft', 'pending', 'medium', 'clean', '{}', ?)`
    )
    .run(cleanJson, now);
  // 2. Pending test with warnings
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, test_kind, question_count, questions_json,
        status, review_status, difficulty, validation_status, validation_report_json, generated_at
      ) VALUES ('t-warn', 'ex-rev', 'SI Paper', '2', 'Warning Test', 'full', 2, ?, 'draft', 'pending', 'medium', 'warnings', '{"nearDuplicates":1}', ?)`
    )
    .run(cleanJson, now - 100);
  // 3. Tampered row marked 'clean' in column but broken JSON -> server re-verification must reject/downgrade
  sqlite
    .prepare(
      `INSERT INTO generated_tests (
        id, exam_id, exam_name, test_number, title, test_kind, question_count, questions_json,
        status, review_status, difficulty, validation_status, validation_report_json, generated_at
      ) VALUES ('t-badjson', 'ex-rev', 'SI Paper', '3', 'Tampered Clean', 'full', 2, '[{"questionText":"Broken"}]', 'draft', 'pending', 'medium', 'clean', '{}', ?)`
    )
    .run(now - 200);

  const approveRes = await req("/api/generated-tests/approve-all-clean", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex-rev" }),
  });
  assert.equal(approveRes.status, 200);
  const approveBody = await approveRes.json();
  assert.equal(approveBody.count, 1);
  assert.deepEqual(approveBody.data.approvedIds, ["t-clean"]);
  assert.equal(approveBody.data.skippedCount, 1);

  const cleanRow = sqlite.prepare("SELECT status, review_status FROM generated_tests WHERE id = 't-clean'").get();
  const warnRow = sqlite.prepare("SELECT status, review_status FROM generated_tests WHERE id = 't-warn'").get();
  const badRow = sqlite.prepare("SELECT status, review_status, validation_status FROM generated_tests WHERE id = 't-badjson'").get();
  assert.equal(cleanRow.status, "live");
  assert.equal(cleanRow.review_status, "approved");
  assert.equal(warnRow.status, "draft");
  assert.equal(warnRow.review_status, "pending");
  assert.equal(badRow.status, "draft");
  assert.equal(badRow.review_status, "pending");
});

test("Pack 5B Scoped Exam Insights: raw parent aggregation via parent_exam_id, no prefix leakage, and days filter", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdmins(sqlite);
  const actorState = { user: { email: OWNER_EMAIL, uid: "owner-1", name: "Owner", isAdmin: true } };
  const req = buildApp(d1, actorState);
  const now = Date.now();
  const oldTs = now - 40 * 24 * 60 * 60 * 1000;

  // Parent 'ras', children 'ras-p1' & 'ras-p2', plus unrelated sibling sharing ID prefix 'ras_unrelated'
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, ai_difficulty) VALUES ('ras', 'RAS', 'PSC', 'adaptive')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, parent_exam_id, category, ai_difficulty) VALUES ('ras-p1', 'Paper 1', 'ras', 'PSC', 'hard')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, parent_exam_id, category, ai_difficulty) VALUES ('ras-p2', 'Paper 2', 'ras', 'PSC', 'medium')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, ai_difficulty) VALUES ('ras_unrelated', 'RAS Unrelated', 'PSC', 'easy')").run();

  const insertAttempt = sqlite.prepare(
    `INSERT INTO attempts (
      id, user_id, display_name, exam_id, exam_name, category, score, total, correct,
      wrong, unattempted, timestamp, time_taken_seconds, counted
    ) VALUES (?, ?, ?, ?, ?, 'PSC', ?, 10, ?, 0, 0, ?, 100, 1)`
  );
  const insertAns = sqlite.prepare(
    `INSERT INTO attempt_answers (
      id, attempt_id, question_id, question_number, question_text, selected, selected_text,
      correct, correct_text, explanation, is_bookmarked, topic, time_taken_seconds
    ) VALUES (?, ?, ?, 1, ?, 'A', 'Opt A', ?, 'Opt', 'Exp', 0, ?, 10)`
  );

  // Paper 1: 1 recent attempt at 100% (10/10)
  insertAttempt.run("a-p1-1", "s1", "S1", "ras-p1", "Paper 1", 10, 10, now - 1000);
  insertAns.run("ans-p1-1", "a-p1-1", "q1", "P1 Hard Q", "A", "Polity");

  // Paper 2: 9 recent attempts at 20% (2/10 each) -> raw combined parent avg = (1*100 + 9*20)/10 = 28%, NOT (100+20)/2 = 60%
  for (let i = 0; i < 9; i++) {
    const aid = `a-p2-${i}`;
    insertAttempt.run(aid, `s${i + 2}`, `S${i + 2}`, "ras-p2", "Paper 2", 2, 2, now - (i + 2) * 1000);
    insertAns.run(`ans-p2-${i}`, aid, `qp2-${i}`, "P2 Weak Q", "B", "History");
  }
  // Old 40-day-old attempt in Paper 1 (excluded when days=30, included when days=0)
  insertAttempt.run("a-p1-old", "sold", "SOld", "ras-p1", "Paper 1", 0, 0, oldTs);
  insertAns.run("ans-p1-old", "a-p1-old", "qold", "Old P1 Q", "B", "OldTopic");

  // Unrelated exam sharing ID prefix 'ras_unrelated' (must NEVER leak into parent 'ras' analytics)
  insertAttempt.run("a-unrel", "sx", "SX", "ras_unrelated", "RAS Unrelated", 10, 10, now - 500);
  insertAns.run("ans-unrel", "a-unrel", "qx", "Leak Q", "A", "LeakTopic");

  // 1. Scoped parent 30d: 10 attempts, raw avg = 28%, children only Paper 1 & Paper 2 (not ras_unrelated)
  const parent30Res = await (
    await req("/api/admin/analytics/exams?examId=ras&includeChildren=1&days=30")
  ).json();
  assert.equal(parent30Res.scopeSummary.attemptCount, 10);
  assert.equal(parent30Res.scopeSummary.avgNormalizedPct, 28);
  assert.equal(parent30Res.scopeSummary.declaredDifficultyLabel, "Performance-Guided");
  assert.equal(parent30Res.data.length, 2);
  assert.ok(parent30Res.data.every((e) => e.parentExamName === "RAS"));
  assert.ok(!parent30Res.data.some((e) => e.examId === "ras_unrelated"));

  // 2. Scoped leaf 'ras-p1' with days=0 includes old attempt -> 2 attempts (100% + 0% = 50%)
  const leafAllRes = await (
    await req("/api/admin/analytics/exams?examId=ras-p1&includeChildren=0&days=0")
  ).json();
  assert.equal(leafAllRes.scopeSummary.attemptCount, 2);
  assert.equal(leafAllRes.scopeSummary.avgNormalizedPct, 50);
  assert.equal(leafAllRes.data.length, 1);
  assert.equal(leafAllRes.data[0].parentExamName, "RAS");

  // 3. Scoped weak-topics & question-analytics exclude LeakTopic and respect days=30
  const weakRes = await (
    await req("/api/admin/analytics/weak-topics?examId=ras&includeChildren=1&days=30")
  ).json();
  assert.ok(!weakRes.data.topics.some((t) => t.topic === "LeakTopic" || t.topic === "OldTopic"));
  assert.ok(weakRes.data.topics.some((t) => t.topic === "History"));

  const qRes = await (
    await req("/api/admin/analytics/questions?examId=ras&includeChildren=1&days=30")
  ).json();
  assert.ok(!qRes.data.some((q) => q.topic === "LeakTopic" || q.topic === "OldTopic"));
  assert.equal(qRes.sampleCount, 10);
});

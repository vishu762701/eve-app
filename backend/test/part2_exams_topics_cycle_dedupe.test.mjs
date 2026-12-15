import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { resolveEffectiveDifficulty } from "../src/util/questionValidation.ts";
import {
  classifyQuestionMatch,
  computeQuestionFingerprint,
  computeStemSimilarity,
  computeTokenShingles,
  extractConceptKey,
  findNearDuplicatePairs,
  jaccardSimilarity,
  normalizeForDedupe,
} from "../src/ai/dedupe.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function makeSampleQuestion(stem, topic = "Polity", suffix = "") {
  return {
    questionText: stem,
    optionA: `Option A ${suffix}`,
    optionB: `Option B ${suffix}`,
    optionC: `Option C ${suffix}`,
    optionD: `Option D ${suffix}`,
    correctAnswer: "A",
    explanation: "Detailed explanation.",
    topic,
    questionTextHi: `${stem} (HI)`,
    optionAHi: `विकल्प A ${suffix}`,
    optionBHi: `विकल्प B ${suffix}`,
    optionCHi: `विकल्प C ${suffix}`,
    optionDHi: `विकल्प D ${suffix}`,
    explanationHi: "विस्तृत व्याख्या।",
  };
}

function buildTestApp(activeUserRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUserRef.current);
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/admin", adminRoutes);
  return app;
}

async function seedOwner(d1) {
  const origBatch = d1.batch.bind(d1);
  d1.batch = async (stmts) => (await origBatch(stmts)).map((r) => ({ success: true, ...r }));
  const now = Date.now();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, now)
    .run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, 'Owner', ?)")
    .bind(OWNER_EMAIL, JSON.stringify(["manage_exams", "manage_questions", "manage_generated_tests", "manage_syllabus"]), now)
    .run();
}

test("resolveEffectiveDifficulty rotates Easy Booster every N tests and handles off/invalid cadences", () => {
  assert.deepEqual(resolveEffectiveDifficulty("hard", 0, "Test 4"), { difficulty: "hard", cycleTag: "base" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 1, "Test 4"), { difficulty: "hard", cycleTag: "base" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 3, 1), { difficulty: "hard", cycleTag: "base" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 3, 2), { difficulty: "hard", cycleTag: "base" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 3, 3), { difficulty: "easy", cycleTag: "easy_booster" });
  assert.deepEqual(resolveEffectiveDifficulty("medium", 4, "Test 8"), { difficulty: "easy", cycleTag: "easy_booster" });
  assert.deepEqual(resolveEffectiveDifficulty("mixed", 5, "Mock 10"), { difficulty: "easy", cycleTag: "easy_booster" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 10, "Test 19"), { difficulty: "hard", cycleTag: "base" });
  assert.deepEqual(resolveEffectiveDifficulty("hard", 10, "Test 20"), { difficulty: "easy", cycleTag: "easy_booster" });
});

test("dedupe.ts normalizes, fingerprints, computes Jaccard similarity, and classifies duplicates vs twisted/deep", () => {
  const stem1 = "Q1. Which Article of the Indian Constitution deals with the powers and duties of the Election Commission of India?";
  const stemExact = "12) Which article of the Indian Constitution deals with the powers and duties of the Election Commission of India";
  const stemNear = "Which Article of the Indian Constitution deals with the powers and duties of the Election Commission in India?";
  const stemTwisted = "Consider the following statements regarding the Election Commission of India under Article 324: Assertion and Reason.";
  const stemUnrelated = "Calculate the compound interest on Rs. 10,000 at 10% per annum for 2 years.";

  assert.equal(normalizeForDedupe(stem1), normalizeForDedupe(stemExact));
  assert.equal(computeQuestionFingerprint(stem1), computeQuestionFingerprint(stemExact));
  assert.equal(computeQuestionFingerprint(stem1).length, 16);
  assert.equal(computeStemSimilarity(stem1, stemExact), 1);

  const nearScore = computeStemSimilarity(stem1, stemNear);
  assert.ok(nearScore >= 0.72, `Expected near duplicate >= 0.72, got ${nearScore}`);
  const unrelatedScore = jaccardSimilarity(computeTokenShingles(stem1), computeTokenShingles(stemUnrelated));
  assert.equal(unrelatedScore, 0);

  const existing = [{ id: "q1", questionText: stem1, topic: "Polity" }];
  const nearMatch = classifyQuestionMatch(stemNear, "Polity", existing, 0.72);
  assert.equal(nearMatch.isDuplicate, true);
  assert.equal(nearMatch.bestMatchId, "q1");

  const twistedMatch = classifyQuestionMatch(
    "Which Article of the Indian Constitution establishes the Election Commission and guarantees its independence from executive control?",
    "Polity",
    existing,
    0.72
  );
  assert.equal(twistedMatch.isDuplicate, false);
  assert.ok(extractConceptKey(stem1, "Polity").includes("polity:"));

  const { pairs, classifications } = findNearDuplicatePairs([
    { id: "q1", sourceType: "bank", questionText: stem1, topic: "Polity" },
    { id: "q2", sourceType: "bank", questionText: stemNear, topic: "Polity" },
    { id: "q3", sourceType: "bank", questionText: stemTwisted, topic: "Polity" },
  ]);
  assert.equal(pairs.length, 1);
  assert.equal(pairs[0].questionId, "q2");
  assert.equal(pairs[0].duplicateOfId, "q1");
  assert.equal(classifications.get("q3")?.depthLevel, "deep");
});

test("POST /api/exams handles easyEveryNTests and supplied topics without scheduling server-side AI topic generation", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);

  const waitUntilPromises = [];
  const fakeCtx = { waitUntil: (p) => waitUntilPromises.push(p) };
  const resNoTopics = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Patwari Mock",
        category: "RSSB",
        timeLimitMinutes: 180,
        questionCount: 150,
        easyEveryNTests: 3,
        syllabusOutline: "Unit 1: Rajasthan GK",
      }),
    }),
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL },
    fakeCtx
  );
  assert.equal(resNoTopics.status, 201);
  const noTopicsJson = await resNoTopics.json();
  assert.equal(noTopicsJson.data.easyEveryNTests, 3);
  assert.equal(noTopicsJson.data.topicAutoGenScheduled, false);
  assert.equal(waitUntilPromises.length, 0);

  const resSupplied = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "LDC Grade II",
        category: "RSSB",
        timeLimitMinutes: 120,
        questionCount: 100,
        topics: [{ title: "Hindi Grammar", unitName: "Language", weight: 30 }],
      }),
    }),
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL },
    fakeCtx
  );
  assert.equal(resSupplied.status, 201);
  const suppliedJson = await resSupplied.json();
  assert.equal(suppliedJson.data.topicAutoGenScheduled, false);
  const suppliedTopics = await d1.prepare("SELECT * FROM exam_topics WHERE exam_id = ?").bind(suppliedJson.data.id).all();
  assert.equal(suppliedTopics.results.length, 1);
});

test("ai-discover returns 410 Gone while ai-import creates exam, sub-exams, bilingual default, cutoffs, topics, and empty customPrompt", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };

  const discoverRes = await app.fetch(
    new Request("https://example.test/api/admin/exams/ai-discover", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "RAS", category: "RPSC", count: 3 }),
    }),
    env,
    {}
  );
  assert.equal(discoverRes.status, 410);
  const discoverJson = await discoverRes.json();
  assert.equal(discoverJson.success, false);
  assert.equal(discoverJson.code, "AI_GENERATION_RETIRED");

  const bp = {
    examName: "RAS Combined Competitive Exam",
    category: "RPSC",
    timeLimitMinutes: 180,
    questionCount: 150,
    negativeMarkingText: "1/3",
    aiLanguage: "english",
    customPrompt: "SHOULD BE STRIPPED",
    cutoffs: { General: 68, OBC: 64, SC: 55, ST: 52, EWS: 63 },
    syllabusOutline: "Rajasthan History, Polity, Economy, Geography",
    subExams: [
      {
        examName: "RAS Prelims",
        timeLimitMinutes: 180,
        questionCount: 150,
        negativeMarkingText: "1/3",
        syllabusOutline: "Prelims GS",
        topics: [{ title: "Rajasthan Polity", unitName: "Polity", weight: 25 }],
      },
    ],
    topics: [{ title: "General Studies", unitName: "GS", weight: 50 }],
  };

  const importRes = await app.fetch(
    new Request("https://example.test/api/admin/exams/ai-import", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ blueprints: [bp] }),
    }),
    env,
    {}
  );
  assert.equal(importRes.status, 201);
  const importJson = await importRes.json();
  assert.equal(importJson.data.customPrompt, "");
  assert.equal(importJson.data.aiLanguage, "bilingual");
  assert.equal(importJson.data.importedExamIds.length, 1);
  assert.equal(importJson.data.importedSubExamIds.length, 1);
  assert.equal(importJson.data.importedTopicsCount, 1);

  const parentRow = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(importJson.data.importedExamIds[0]).first();
  assert.equal(parentRow.ai_prompt, "");
  assert.equal(parentRow.generation_prompt, "");
  assert.equal(parentRow.custom_prompt_notes, "");
  assert.equal(parentRow.ai_language, "bilingual");
  assert.ok(parentRow.syllabus_outline.includes("Rajasthan History"));

  const subRow = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(importJson.data.importedSubExamIds[0]).first();
  assert.equal(subRow.ai_prompt, "");
  assert.equal(subRow.ai_language, "bilingual");
});

test("exam_topics CRUD, retired generate 410 contract, student tests list, and freshness scan/resolve", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };

  const createRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "SSC CGL Tier 1",
        category: "SSC",
        timeLimitMinutes: 60,
        questionCount: 2,
        aiDifficulty: "hard",
        easyEveryNTests: 2,
        autoGenTime: "00:00",
        publishMode: "live",
        topics: [{ title: "Trigonometry", unitName: "Quant", weight: 20 }],
      }),
    }),
    env,
    {}
  );
  assert.equal(createRes.status, 201);
  const examId = (await createRes.json()).data.id;

  const addTopicRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/topics`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ title: "Polity", unitName: "GA", weight: 15 }),
    }),
    env,
    {}
  );
  assert.equal(addTopicRes.status, 201);
  const polityId = (await addTopicRes.json()).data.id;

  const listTopicsRes = await app.fetch(new Request(`https://example.test/api/admin/exams/${examId}/topics`), env, {});
  const listTopicsJson = await listTopicsRes.json();
  assert.equal(listTopicsJson.data.topics.length, 2);
  const trigId = listTopicsJson.data.topics[0].id;

  const reorderRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/topics/reorder`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ orderedIds: [polityId, trigId] }),
    }),
    env,
    {}
  );
  assert.equal(reorderRes.status, 200);

  const genTopicRes = await app.fetch(
    new Request("https://example.test/api/generated-tests/generate", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId,
        topicId: trigId,
        testKind: "topic",
        testNumber: "Test 2",
        questionCount: 2,
      }),
    }),
    env,
    {}
  );
  assert.equal(genTopicRes.status, 410);

  // Seed a topic-wise generated test (e.g. uploaded via EVE Remote MCP) and verify student endpoint
  await d1
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind, topic_id)
       VALUES (?, ?, ?, ?, ?, ?, 'live', 2, ?, 'topic', ?)`
    )
    .bind(
      "gt-topic-1",
      examId,
      "SSC CGL Tier 1",
      "Part 1",
      "Trigonometry",
      Date.now(),
      JSON.stringify([
        makeSampleQuestion("Find sin(30) + cos(60).", "Trigonometry", "1"),
        makeSampleQuestion("Evaluate tan(45).", "Trigonometry", "2"),
      ]),
      trigId
    )
    .run();

  activeUser.current = { uid: "student-1", email: "student@eve.test", isAdmin: false };
  const studentTestsRes = await app.fetch(new Request(`https://example.test/api/exams/${examId}/tests`), env, {});
  assert.equal(studentTestsRes.status, 200);
  const studentTestsJson = await studentTestsRes.json();
  assert.equal(studentTestsJson.data.length, 1);
  assert.equal(studentTestsJson.data[0].testKind, "topic");
  assert.equal(studentTestsJson.data[0].topicId, trigId);
  assert.equal(studentTestsJson.data[0].topicTitle, "Trigonometry");

  activeUser.current = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };

  // Freshness scan + resolve on near-duplicate question bank entries
  await d1
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
       VALUES (?, ?, ?, 'A', 'B', 'C', 'D', 'A', 'Polity'), (?, ?, ?, 'A', 'B', 'C', 'D', 'A', 'Polity')`
    )
    .bind(
      "bank-q1",
      examId,
      "Which Article of the Indian Constitution deals with the powers and duties of the Election Commission of India?",
      "bank-q2",
      examId,
      "Which Article of the Indian Constitution deals with the powers and duties of the Election Commission in India?"
    )
    .run();

  const scanRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/freshness/scan`, { method: "POST" }),
    env,
    {}
  );
  assert.equal(scanRes.status, 200);
  const scanJson = await scanRes.json();
  assert.equal(scanJson.data.duplicateCount, 1);
  assert.equal(scanJson.data.duplicatePairs[0].questionId, "bank-q2");

  const keepRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/freshness/resolve`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ questionId: "bank-q2", action: "keep_twisted" }),
    }),
    env,
    {}
  );
  assert.equal(keepRes.status, 200);
  const keepJson = await keepRes.json();
  assert.equal(keepJson.data.duplicateCount, 0);
  assert.ok(keepJson.data.twistedCount >= 1);

  const delRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/freshness/resolve`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ questionId: "bank-q1", action: "delete_duplicate" }),
    }),
    env,
    {}
  );
  assert.equal(delRes.status, 200);
  const remainingBank = await d1.prepare("SELECT id FROM questions WHERE id = 'bank-q1'").first();
  assert.equal(remainingBank, null);
});

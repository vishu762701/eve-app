import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { buildPrompt, resolveEffectiveDifficulty } from "../src/ai/generator.ts";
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
import { handleScheduledTestGeneration } from "../src/cron/scheduledTestGeneration.ts";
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

test("buildPrompt injects topic scope and anti-repetition directives when provided", () => {
  const prompt = buildPrompt("RAS Prelims", "Rajasthan Polity", 10, "", {
    language: "bilingual",
    difficulty: "hard",
    topicFocus: { title: "Panchayati Raj", unitName: "Polity" },
    existingStems: ["When was Panchayati Raj inaugurated in Nagaur?"],
    existingConcepts: ["polity:nagaur_panchayati_raj"],
  });
  assert.ok(prompt.includes('Topic Scope (STRICT): Focus 100% of questions tightly on the syllabus topic "Panchayati Raj"'));
  assert.ok(prompt.includes("Anti-Repetition & Deep Thinking Directive (Mandatory):"));
  assert.ok(prompt.includes("When was Panchayati Raj inaugurated in Nagaur?"));
  assert.ok(prompt.includes("polity:nagaur_panchayati_raj"));
});

test("POST /api/exams handles easyEveryNTests, supplied topics, waitUntil auto-gen, and graceful no-op without AI secrets", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);

  // 1. Without AI secrets -> exam creation succeeds gracefully and skips waitUntil
  const waitUntilPromises = [];
  const fakeCtx = { waitUntil: (p) => waitUntilPromises.push(p) };
  const resNoSecret = await app.fetch(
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
  assert.equal(resNoSecret.status, 201);
  const noSecretJson = await resNoSecret.json();
  assert.equal(noSecretJson.data.easyEveryNTests, 3);
  assert.equal(noSecretJson.data.topicAutoGenScheduled, false);
  assert.equal(waitUntilPromises.length, 0);

  // 2. With supplied topics -> inserts directly and does not call AI waitUntil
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
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" },
    fakeCtx
  );
  assert.equal(resSupplied.status, 201);
  const suppliedJson = await resSupplied.json();
  assert.equal(suppliedJson.data.topicAutoGenScheduled, false);
  const suppliedTopics = await d1.prepare("SELECT * FROM exam_topics WHERE exam_id = ?").bind(suppliedJson.data.id).all();
  assert.equal(suppliedTopics.results.length, 1);

  // 3. With AI secrets and no supplied topics -> triggers waitUntil non-blocking topic generation
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    topics: [
                      { title: "Indian Constitution", unitName: "Polity", weight: 25 },
                      { title: "Rajasthan History", unitName: "GK", weight: 35 },
                    ],
                  }),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  try {
    const resAuto = await app.fetch(
      new Request("https://example.test/api/exams", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          examName: "CET Graduate",
          category: "RSSB",
          timeLimitMinutes: 180,
          questionCount: 150,
        }),
      }),
      { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" },
      fakeCtx
    );
    assert.equal(resAuto.status, 201);
    const autoJson = await resAuto.json();
    assert.equal(autoJson.data.topicAutoGenScheduled, true);
    assert.equal(waitUntilPromises.length, 1);
    await Promise.all(waitUntilPromises);

    const savedTopics = await d1.prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY sort_order ASC").bind(autoJson.data.id).all();
    assert.equal(savedTopics.results.length, 2);
    assert.equal(savedTopics.results[0].title, "Indian Constitution");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("ai-discover & ai-import create exam, sub-exams, bilingual default, cutoffs, topics, and strictly empty customPrompt", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" };

  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    exams: [
                      {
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
                      },
                    ],
                  }),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );

  try {
    const discoverRes = await app.fetch(
      new Request("https://example.test/api/admin/exams/ai-discover", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ query: "RAS", category: "RPSC", count: 3 }),
      }),
      env,
      {}
    );
    assert.equal(discoverRes.status, 200);
    const discoverJson = await discoverRes.json();
    assert.equal(discoverJson.data.blueprints.length, 1);
    const bp = discoverJson.data.blueprints[0];
    assert.equal(bp.aiLanguage, "bilingual");
    assert.equal(bp.customPrompt, "");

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
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("exam_topics CRUD, topic-wise test generation, difficulty rotation in manual & cron, and freshness scan/resolve", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildTestApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" };

  // Create exam with hard base difficulty and Easy Booster every 2nd test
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

  // Topics CRUD + auto-generate + reorder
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

  // Generate Topic-Wise test on Test 2 (Easy Booster!)
  const seenPrompts = [];
  const originalFetch = globalThis.fetch;
  let callCounter = 0;
  globalThis.fetch = async (_url, init) => {
    const parsedBody = JSON.parse(init.body);
    seenPrompts.push(parsedBody.contents[0].parts[0].text);
    callCounter++;
    const items =
      callCounter === 1
        ? [
            makeSampleQuestion("Find the value of sin(30) + cos(60) in a right triangle.", "Trigonometry", "1"),
            makeSampleQuestion("If tan(theta) = 3/4, evaluate sin(theta) * cos(theta).", "Trigonometry", "2"),
          ]
        : [
            makeSampleQuestion("Who administers the oath of office to the President of India?", "Polity", "3"),
            makeSampleQuestion("Which Schedule of the Constitution allocates seats in Rajya Sabha?", "Polity", "4"),
          ];
    return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(items) }] } }] }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };

  try {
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
    assert.equal(genTopicRes.status, 200);
    const genTopicJson = await genTopicRes.json();
    assert.equal(genTopicJson.data.testKind, "topic");
    assert.equal(genTopicJson.data.topicId, trigId);
    assert.equal(genTopicJson.data.cycleTag, "easy_booster");
    assert.equal(genTopicJson.data.effectiveDifficulty, "easy");
    assert.ok(seenPrompts[0].includes("Target Difficulty: EASY"));
    assert.ok(seenPrompts[0].includes('syllabus topic "Trigonometry"'));

    // Student tests endpoint exposes testKind & topicTitle
    activeUser.current = { uid: "student-1", email: "student@eve.test", isAdmin: false };
    const studentTestsRes = await app.fetch(new Request(`https://example.test/api/exams/${examId}/tests`), env, {});
    assert.equal(studentTestsRes.status, 200);
    const studentTestsJson = await studentTestsRes.json();
    assert.equal(studentTestsJson.data.length, 1);
    assert.equal(studentTestsJson.data[0].testKind, "topic");
    assert.equal(studentTestsJson.data[0].topicId, trigId);
    assert.equal(studentTestsJson.data[0].topicTitle, "Trigonometry");

    // Scheduled cron runs Test 3 (Base HARD) — topic generation never consumed full-mock test_number
    activeUser.current = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };
    await d1
      .prepare("UPDATE exams SET last_generated_date = '', last_full_generated_date = '', test_number = 'Test 3' WHERE id = ?")
      .bind(examId)
      .run();
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    assert.ok(seenPrompts[1].includes("Target Difficulty: HARD"));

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

    // Keep as twisted variant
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

    // Delete duplicate on bank-q1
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
  } finally {
    globalThis.fetch = originalFetch;
  }
});

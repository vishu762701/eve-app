import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";
import { Hono } from "hono";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { adminExamsOverhaulRoutes } from "../src/routes/admin/adminExamsOverhaul.ts";
import { syncOfficialSyllabusForMcp } from "../src/mcp/eveMcpService.ts";
import { resetFcmAccessTokenCacheForTests } from "../src/util/fcmPush.ts";
import {
  computeStoredSyllabusHash,
  validateOfficialSyllabusUrl,
} from "../src/util/syllabusSync.ts";
import {
  resolveEffectiveDifficulty,
  resolveTopicProgressiveDifficulty,
} from "../src/util/questionValidation.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const MCP_SECRET = "eve-mcp-test-secret-9f8e7d6c5b4a3210";
const DIAG_SECRET = "eve-diag-test-secret-0123456789abcdef";

function seedExamAndAdmins(sqlite, overrides = {}) {
  const now = Date.now();
  sqlite
    .prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)")
    .run("owner@eve.app", now);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at)
       VALUES (?, ?, ?, ?)`
    )
    .run(
      "owner@eve.app",
      JSON.stringify(["manage_exams", "manage_generated_tests", "view_analytics_logs"]),
      "Owner",
      now
    );

  sqlite
    .prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)")
    .run("limited@eve.app", now);
  sqlite
    .prepare(
      `INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at)
       VALUES (?, ?, ?, ?)`
    )
    .run("limited@eve.app", JSON.stringify(["moderate_feedback"]), "Moderator", now);

  const exam = {
    id: overrides.id ?? "exam-polity-1",
    exam_name: overrides.exam_name ?? "SSC CGL Tier 1",
    time_limit_minutes: overrides.time_limit_minutes ?? 60,
    category: overrides.category ?? "SSC",
    syllabus: overrides.syllabus ?? "Indian Polity, History, General Science",
    syllabus_outline: overrides.syllabus_outline ?? "Unit 1: Constitution\nUnit 2: Parliament",
    question_count: overrides.question_count ?? 2,
    custom_prompt_notes: overrides.custom_prompt_notes ?? "Focus on recent PYQ patterns.",
    generation_prompt: overrides.generation_prompt ?? "Generate authentic SSC CGL Tier 1 MCQs.",
    ai_prompt: overrides.ai_prompt ?? "Generate authentic SSC CGL Tier 1 MCQs with clear explanations.",
    ai_language: overrides.ai_language ?? "bilingual",
    ai_difficulty: overrides.ai_difficulty ?? "medium",
    test_number: overrides.test_number ?? "Test 4",
    negative_marking_text: overrides.negative_marking_text ?? "0.5",
    negative_marking_value: overrides.negative_marking_value ?? 0.5,
  };

  sqlite
    .prepare(
      `INSERT INTO exams (
        id, exam_name, time_limit_minutes, category, syllabus, syllabus_outline,
        question_count, custom_prompt_notes, generation_prompt, ai_prompt,
        ai_language, ai_difficulty, test_number, negative_marking_text, negative_marking_value
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      exam.id,
      exam.exam_name,
      exam.time_limit_minutes,
      exam.category,
      exam.syllabus,
      exam.syllabus_outline,
      exam.question_count,
      exam.custom_prompt_notes,
      exam.generation_prompt,
      exam.ai_prompt,
      exam.ai_language,
      exam.ai_difficulty,
      exam.test_number,
      exam.negative_marking_text,
      exam.negative_marking_value
    );

  return exam;
}

function makeEnv(d1, overrides = {}) {
  return {
    DB: d1,
    FIREBASE_PROJECT_ID: "eve-test-project",
    DIAGNOSTIC_KEY: DIAG_SECRET,
    EVE_MCP_SECRET: MCP_SECRET,
    OWNER_EMAILS: "owner@eve.app",
    ...overrides,
  };
}

const QUESTION_TEMPLATES = [
  {
    questionText: "Which constitutional amendment lowered the voting age in India from 21 to 18 years?",
    optionA: "42nd Amendment Act",
    optionB: "61st Amendment Act",
    optionC: "73rd Amendment Act",
    optionD: "86th Amendment Act",
    correctAnswer: "B",
    explanation: "The 61st Constitutional Amendment Act of 1988 amended Article 326 to reduce voting age to 18.",
    topic: "Indian Polity",
    questionTextHi: "किस संवैधानिक संशोधन ने भारत में मतदान की आयु 21 से घटाकर 18 वर्ष कर दी?",
    optionAHi: "42वां संशोधन अधिनियम",
    optionBHi: "61वां संशोधन अधिनियम",
    optionCHi: "73वां संशोधन अधिनियम",
    optionDHi: "86वां संशोधन अधिनियम",
    explanationHi: "1988 के 61वें संवैधानिक संशोधन अधिनियम ने अनुच्छेद 326 में संशोधन किया।",
  },
  {
    questionText: "Who presided over the historic Lahore Session of the Indian National Congress in 1929?",
    optionA: "Mahatma Gandhi",
    optionB: "Subhas Chandra Bose",
    optionC: "Jawaharlal Nehru",
    optionD: "Sardar Vallabhbhai Patel",
    correctAnswer: "C",
    explanation: "Jawaharlal Nehru presided over the 1929 Lahore Session where Purna Swaraj was declared.",
    topic: "Modern History",
    questionTextHi: "1929 के भारतीय राष्ट्रीय कांग्रेस के ऐतिहासिक लाहौर अधिवेशन की अध्यक्षता किसने की थी?",
    optionAHi: "महात्मा गांधी",
    optionBHi: "सुभाष चंद्र बोस",
    optionCHi: "जवाहरलाल नेहरू",
    optionDHi: "सरदार वल्लभभाई पटेल",
    explanationHi: "जवाहरलाल नेहरू ने 1929 के लाहौर अधिवेशन की अध्यक्षता की जहां पूर्ण स्वराज घोषित हुआ।",
  },
  {
    questionText: "What is the SI unit of electrical capacitance used in circuit physics?",
    optionA: "Henry",
    optionB: "Farad",
    optionC: "Tesla",
    optionD: "Weber",
    correctAnswer: "B",
    explanation: "Farad is the SI unit of electrical capacitance, defined as one coulomb per volt.",
    topic: "General Science",
    questionTextHi: "परिपथ भौतिकी में विद्युत धारिता की एसआई इकाई क्या है?",
    optionAHi: "हेनरी",
    optionBHi: "फैराड",
    optionCHi: "टेस्ला",
    optionDHi: "वेबर",
    explanationHi: "फैराड विद्युत धारिता की एसआई इकाई है।",
  },
  {
    questionText: "Which river originates near Amarkantak Plateau and flows westward into the Arabian Sea?",
    optionA: "Godavari",
    optionB: "Krishna",
    optionC: "Narmada",
    optionD: "Mahanadi",
    correctAnswer: "C",
    explanation: "The Narmada rises at Amarkantak in Madhya Pradesh and drains westward into the Arabian Sea.",
    topic: "Indian Geography",
    questionTextHi: "कौन सी नदी अमरकंटक पठार के पास से निकलती है और पश्चिम की ओर अरब सागर में गिरती है?",
    optionAHi: "गोदावरी",
    optionBHi: "कृष्णा",
    optionCHi: "नर्मदा",
    optionDHi: "महानदी",
    explanationHi: "नर्मदा नदी मध्य प्रदेश के अमरकंटक से निकलकर अरब सागर में गिरती है।",
  },
  {
    questionText: "Under which schedule of the Indian Constitution are the provisions relating to anti-defection placed?",
    optionA: "Eighth Schedule",
    optionB: "Ninth Schedule",
    optionC: "Tenth Schedule",
    optionD: "Eleventh Schedule",
    correctAnswer: "C",
    explanation: "The Tenth Schedule was inserted by the 52nd Amendment Act of 1985 for anti-defection rules.",
    topic: "Indian Polity",
    questionTextHi: "भारतीय संविधान की किस अनुसूची में दल-बदल विरोधी प्रावधान रखे गए हैं?",
    optionAHi: "आठवीं अनुसूची",
    optionBHi: "नौवीं अनुसूची",
    optionCHi: "दसवीं अनुसूची",
    optionDHi: "ग्यारहवीं अनुसूची",
    explanationHi: "1985 के 52वें संशोधन अधिनियम द्वारा दसवीं अनुसूची जोड़ी गई।",
  },
  {
    questionText: "Which organelle inside eukaryotic cells is responsible for synthesizing ATP through oxidative phosphorylation?",
    optionA: "Golgi apparatus",
    optionB: "Mitochondria",
    optionC: "Lysosome",
    optionD: "Peroxisome",
    correctAnswer: "B",
    explanation: "Mitochondria generate most of the cell's supply of ATP via oxidative phosphorylation.",
    topic: "Biology",
    questionTextHi: "यूकैरियोटिक कोशिकाओं में कौन सा कोशिकांग ऑक्सीडेटिव फॉस्फोराइलेशन द्वारा एटीपी संश्लेषित करता है?",
    optionAHi: "गॉल्जीकाय",
    optionBHi: "माइटोकॉन्ड्रिया",
    optionCHi: "लाइसोसोम",
    optionDHi: "पेरॉक्सीसोम",
    explanationHi: "माइटोकॉन्ड्रिया ऑक्सीडेटिव फॉस्फोराइलेशन द्वारा एटीपी उत्पन्न करता है।",
  },
  {
    questionText: "In macroeconomics, which monetary policy instrument directly sets the interest rate at which RBI lends overnight to commercial banks?",
    optionA: "Cash Reserve Ratio",
    optionB: "Repo Rate",
    optionC: "Statutory Liquidity Ratio",
    optionD: "Fiscal Deficit",
    correctAnswer: "B",
    explanation: "Repo Rate is the rate at which the Reserve Bank of India lends short-term funds to commercial banks.",
    topic: "Indian Economy",
    questionTextHi: "समष्टि अर्थशास्त्र में कौन सा मौद्रिक नीति उपकरण उस ब्याज दर को निर्धारित करता है जिस पर आरबीआई बैंकों को ऋण देता है?",
    optionAHi: "नकद आरक्षित अनुपात",
    optionBHi: "रेपो दर",
    optionCHi: "वैधानिक तरलता अनुपात",
    optionDHi: "राजकोषीय घाटा",
    explanationHi: "रेपो दर वह दर है जिस पर भारतीय रिज़र्व बैंक वाणिज्यिक बैंकों को अल्पकालिक ऋण देता है।",
  },
  {
    questionText: "Which medieval ruler established the market control policy known as Diwan-i-Riyasat in the Delhi Sultanate?",
    optionA: "Iltutmish",
    optionB: "Alauddin Khalji",
    optionC: "Muhammad bin Tughlaq",
    optionD: "Firoz Shah Tughlaq",
    correctAnswer: "B",
    explanation: "Alauddin Khalji introduced strict price and market controls supervised by Diwan-i-Riyasat.",
    topic: "Medieval History",
    questionTextHi: "दिल्ली सल्तनत में दीवान-ए-रियासत के नाम से प्रसिद्ध बाजार नियंत्रण नीति किस मध्यकालीन शासक ने लागू की थी?",
    optionAHi: "इल्तुतमिश",
    optionBHi: "अलाउद्दीन खिलजी",
    optionCHi: "मुहम्मद बिन तुगलक",
    optionDHi: "फिरोज शाह तुगलक",
    explanationHi: "अलाउद्दीन खिलजी ने दीवान-ए-रियासत के तहत सख्त बाजार नियंत्रण नीति लागू की।",
  },
];

function makeBilingualQuestions(count = 2, offset = 0) {
  return Array.from({ length: count }, (_, idx) => {
    const template = QUESTION_TEMPLATES[(offset + idx) % QUESTION_TEMPLATES.length];
    return { ...template };
  });
}

async function mcpRpc(env, method, params = {}, headers = {}) {
  const req = new Request("https://eve-backend.test/mcp", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      Authorization: `Bearer ${MCP_SECRET}`,
      ...headers,
    },
    body: JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method,
      params,
    }),
  });
  return worker.fetch(req, env, {});
}

async function callMcpTool(env, name, args = {}, headers = {}) {
  const res = await mcpRpc(env, "tools/call", { name, arguments: args }, headers);
  const body = await res.json();
  assert.equal(res.status, 200);
  const result = body.result;
  assert.ok(result && Array.isArray(result.content), "Expected MCP CallToolResult content");
  const parsed = JSON.parse(result.content[0].text);
  return { res, rpcBody: body, isError: Boolean(result.isError), data: parsed };
}

function buildAuthenticatedRouteApp(d1, user, envOverrides = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = makeEnv(d1, envOverrides);
    c.set("user", user);
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/admin", adminExamsOverhaulRoutes);
  return app;
}

test("MCP auth: fails closed when unconfigured, rejects missing/wrong secret and DIAGNOSTIC_KEY, never leaks secret", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedExamAndAdmins(sqlite);

  // 1a. Missing both DB and EVE_MCP_SECRET -> 503
  const unconfiguredEnv = makeEnv(undefined, { EVE_MCP_SECRET: "" });
  const res503 = await mcpRpc(unconfiguredEnv, "tools/list");
  assert.equal(res503.status, 503);

  // 1b. Missing EVE_MCP_SECRET with DB present -> 401 with OAuth resource_metadata
  const oauthOnlyEnv = makeEnv(d1, { EVE_MCP_SECRET: "" });
  const res401Oauth = await mcpRpc(oauthOnlyEnv, "tools/list");
  assert.equal(res401Oauth.status, 401);
  assert.ok(res401Oauth.headers.get("WWW-Authenticate")?.includes("resource_metadata="));

  const env = makeEnv(d1);

  // 2. Missing Authorization header -> 401
  const resMissing = await worker.fetch(
    new Request("https://eve-backend.test/mcp", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(resMissing.status, 401);
  assert.ok(resMissing.headers.get("WWW-Authenticate")?.includes("Bearer"));

  // 3. Wrong secret -> 401
  const resWrong = await mcpRpc(env, "tools/list", {}, { Authorization: "Bearer wrong-secret" });
  assert.equal(resWrong.status, 401);
  const wrongText = await resWrong.text();
  assert.ok(!wrongText.includes(MCP_SECRET));

  // 4. DIAGNOSTIC_KEY must NEVER be accepted on /mcp
  const resDiag = await mcpRpc(env, "tools/list", {}, { Authorization: `Bearer ${DIAG_SECRET}` });
  assert.equal(resDiag.status, 401);

  // 5. Valid Bearer secret works via official MCP SDK Streamable HTTP
  const resInit = await mcpRpc(env, "initialize", {
    protocolVersion: "2025-03-26",
    capabilities: {},
    clientInfo: { name: "gemini-chat-test", version: "1.0.0" },
  });
  assert.equal(resInit.status, 200);
  const initJson = await resInit.json();
  assert.equal(initJson.result.serverInfo.name, "eve-remote-mcp");

  // 6. Valid X-Eve-Mcp-Secret header also works
  const resHeader = await mcpRpc(
    env,
    "tools/list",
    {},
    { Authorization: "", "X-Eve-Mcp-Secret": MCP_SECRET }
  );
  assert.equal(resHeader.status, 200);
  const toolsJson = await resHeader.json();
  const toolNames = toolsJson.result.tools.map((t) => t.name).sort();
  assert.deepEqual(toolNames, [
    "eve_create_exam",
    "eve_delete_test",
    "eve_exam_stats",
    "eve_get_exam_generation_context",
    "eve_get_test",
    "eve_list_exams",
    "eve_list_reports",
    "eve_list_tests",
    "eve_manage_topics",
    "eve_publish_test",
    "eve_resolve_report",
    "eve_sync_official_syllabus",
    "eve_unpublish_test",
    "eve_update_exam_prompt",
    "eve_update_exam_syllabus",
    "eve_update_question",
    "eve_upload_generated_test",
  ]);
  assert.ok(!JSON.stringify(toolsJson).includes(MCP_SECRET));
});

test("MCP context retrieval: eve_list_exams and eve_get_exam_generation_context read live D1 data and expose hasSavedPrompt", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  const env = makeEnv(d1);

  const listRes = await callMcpTool(env, "eve_list_exams", {});
  assert.equal(listRes.isError, false);
  assert.equal(listRes.data.total, 1);
  assert.equal(listRes.data.exams[0].id, exam.id);
  assert.equal(listRes.data.exams[0].examName, exam.exam_name);
  assert.equal(listRes.data.exams[0].hasSavedPrompt, true);
  assert.equal("generationPrompt" in listRes.data.exams[0], false);

  const ctxRes = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctxRes.isError, false);
  assert.equal(ctxRes.data.examId, exam.id);
  assert.equal(ctxRes.data.examName, exam.exam_name);
  assert.equal(ctxRes.data.hasSavedPrompt, true);
  assert.equal(ctxRes.data.generationPrompt, exam.ai_prompt);
  assert.equal(ctxRes.data.syllabus, exam.syllabus);
  assert.equal(ctxRes.data.syllabusOutline, exam.syllabus_outline);
  assert.equal(ctxRes.data.questionCount, 2);
  assert.equal(ctxRes.data.timeLimitMinutes, 60);
  assert.equal(ctxRes.data.negativeMarkingText, "0.5");
  assert.equal(ctxRes.data.negativeMarkingValue, 0.5);
  assert.equal(ctxRes.data.language, "bilingual");
  assert.equal(ctxRes.data.difficulty, "medium");
  assert.equal(ctxRes.data.testNumber, "Test 4");
  assert.match(ctxRes.data.promptFingerprint, /^[a-f0-9]{64}$/);

  const missingRes = await callMcpTool(env, "eve_get_exam_generation_context", {
    examId: "non-existent-exam",
  });
  assert.equal(missingRes.isError, true);
  assert.equal(missingRes.data.code, "EXAM_NOT_FOUND");
});

test("MCP saved prompt requirement: exposes hasSavedPrompt=false and rejects uploads when saved prompt is blank", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, {
    id: "exam-no-prompt",
    test_number: "Test 1",
    ai_prompt: "   ",
    generation_prompt: "",
    custom_prompt_notes: "Stray notes must not substitute for a saved prompt",
  });
  const env = makeEnv(d1);

  const listRes = await callMcpTool(env, "eve_list_exams", {});
  assert.equal(listRes.isError, false);
  assert.equal(listRes.data.exams[0].hasSavedPrompt, false);

  const ctxRes = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctxRes.isError, false);
  assert.equal(ctxRes.data.hasSavedPrompt, false);
  assert.equal(ctxRes.data.generationPrompt, "");
  assert.match(ctxRes.data.workflowNotice, /hasSavedPrompt=false/i);

  const uploadRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctxRes.data.promptFingerprint,
    requestId: "req-missing-prompt-1",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(uploadRes.isError, true);
  assert.equal(uploadRes.data.code, "MISSING_SAVED_PROMPT");
  assert.equal(uploadRes.data.details.hasSavedPrompt, false);

  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 1");
});

test("MCP upload: prompt fingerprint changes reject stale uploads without writing to D1", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  const env = makeEnv(d1);

  const ctxBefore = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  const staleFingerprint = ctxBefore.data.promptFingerprint;

  // Admin updates saved prompt in D1
  sqlite
    .prepare("UPDATE exams SET ai_prompt = ?, generation_prompt = ? WHERE id = ?")
    .run("Updated 2026 prompt with harder polity questions", "Updated 2026 prompt with harder polity questions", exam.id);

  const ctxAfter = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.notEqual(ctxAfter.data.promptFingerprint, staleFingerprint);

  const uploadRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: staleFingerprint,
    requestId: "req-stale-1",
    title: "Stale Prompt Test",
    model: "gemini-2.5-pro",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(uploadRes.isError, true);
  assert.equal(uploadRes.data.code, "PROMPT_FINGERPRINT_MISMATCH");

  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 4");
});

test("MCP upload: rejects count mismatch, duplicate options, invalid answers, missing explanations, in-test duplicates, and missing bilingual fields", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  const env = makeEnv(d1);

  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // 1. Question count mismatch
  const mismatch = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-mismatch-1",
    questions: makeBilingualQuestions(1, 0),
  });
  assert.equal(mismatch.isError, true);
  assert.equal(mismatch.data.code, "QUESTION_COUNT_MISMATCH");

  // 2. Duplicate options
  const dupOpts = makeBilingualQuestions(2, 0);
  dupOpts[0].optionB = dupOpts[0].optionA;
  const dupOptRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-dupopts-1",
    questions: dupOpts,
  });
  assert.equal(dupOptRes.isError, true);
  assert.equal(dupOptRes.data.code, "INVALID_QUESTIONS");

  // 3. Invalid correct answer
  const badAns = makeBilingualQuestions(2, 0);
  badAns[1].correctAnswer = "E";
  const badAnsRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-badans-1",
    questions: badAns,
  });
  assert.equal(badAnsRes.isError, true);
  assert.equal(badAnsRes.data.code, "INVALID_QUESTIONS");

  // 4. Missing/blank explanation
  const blankExp = makeBilingualQuestions(2, 0);
  blankExp[0].explanation = "   ";
  const blankExpRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-blankexp-1",
    questions: blankExp,
  });
  assert.equal(blankExpRes.isError, true);
  assert.equal(blankExpRes.data.code, "INVALID_QUESTIONS");

  // 5. Duplicate question within test
  const dupQ = makeBilingualQuestions(2, 0);
  dupQ[1].questionText = dupQ[0].questionText;
  const dupQRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-dupq-1",
    questions: dupQ,
  });
  assert.equal(dupQRes.isError, true);
  assert.equal(dupQRes.data.code, "INVALID_QUESTIONS");
  assert.match(dupQRes.data.error, /Question #2/);
  assert.equal(dupQRes.data.details.questionNumber, 2);
  assert.equal(dupQRes.data.details.duplicateSource, "incoming_test");

  // 6. Missing bilingual Hindi fields when exam is bilingual
  const missingHi = makeBilingualQuestions(2, 0);
  delete missingHi[1].explanationHi;
  const missingHiRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-missinghi-1",
    questions: missingHi,
  });
  assert.equal(missingHiRes.isError, true);
  assert.equal(missingHiRes.data.code, "INVALID_QUESTIONS");

  // Confirm zero rows written across all failed attempts and exam test_number unchanged
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 4");
});

test("MCP test number sequence: progresses Test 1 -> Test 2 -> Test 3 across repeated uploads, ignores stale client testNumber, updates exam metadata", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-seq-1", test_number: "Test 1" });
  const env = makeEnv(d1);

  const { data: ctx1 } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctx1.testNumber, "Test 1");

  // Upload 1: pass a stale/wrong client testNumber ("Test 99") — server MUST use canonical D1 "Test 1"
  const up1 = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx1.promptFingerprint,
    requestId: "req-seq-1",
    testNumber: "Test 99",
    provider: "gemini-chat",
    model: "gemini-2.5-pro",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(up1.isError, false);
  assert.equal(up1.data.testNumber, "Test 1");
  assert.equal(up1.data.nextTestNumber, "Test 2");
  assert.equal(up1.data.title, `${exam.exam_name} - Test 1`);

  const examAfter1 = sqlite.prepare("SELECT * FROM exams WHERE id = ?").get(exam.id);
  assert.equal(examAfter1.test_number, "Test 2");
  assert.equal(examAfter1.last_generation_status, "success");
  assert.equal(examAfter1.last_generation_error, "");
  assert.ok(examAfter1.last_generation_time > 0);
  assert.ok(examAfter1.last_manual_generated_at > 0);
  assert.equal(examAfter1.generating_lock_until, 0);

  // Upload 2: context now reads Test 2, upload advances to Test 3
  const { data: ctx2 } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctx2.testNumber, "Test 2");

  const up2 = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx2.promptFingerprint,
    requestId: "req-seq-2",
    testNumber: "Test 1", // stale again
    questions: makeBilingualQuestions(2, 2),
  });
  assert.equal(up2.isError, false);
  assert.equal(up2.data.testNumber, "Test 2");
  assert.equal(up2.data.nextTestNumber, "Test 3");
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 3");

  // Upload 3: Test 3 -> Test 4
  const up3 = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx2.promptFingerprint,
    requestId: "req-seq-3",
    questions: makeBilingualQuestions(2, 4),
  });
  assert.equal(up3.isError, false);
  assert.equal(up3.data.testNumber, "Test 3");
  assert.equal(up3.data.nextTestNumber, "Test 4");
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 4");

  const storedNumbers = sqlite
    .prepare("SELECT test_number FROM generated_tests WHERE exam_id = ? ORDER BY generated_at ASC, rowid ASC")
    .all(exam.id)
    .map((r) => r.test_number);
  assert.deepEqual(storedNumbers, ["Test 1", "Test 2", "Test 3"]);
});

test("MCP concurrency: concurrent same-exam uploads produce distinct sequential test numbers with zero duplicates or partial rows, and active locks reject cleanly", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-conc-1", test_number: "Test 1" });
  const env = makeEnv(d1);

  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // Fire two concurrent uploads for the same exam with disjoint question sets
  const [resA, resB] = await Promise.all([
    callMcpTool(env, "eve_upload_generated_test", {
      examId: exam.id,
      promptFingerprint: ctx.promptFingerprint,
      requestId: "req-conc-A",
      questions: makeBilingualQuestions(2, 0),
    }),
    callMcpTool(env, "eve_upload_generated_test", {
      examId: exam.id,
      promptFingerprint: ctx.promptFingerprint,
      requestId: "req-conc-B",
      questions: makeBilingualQuestions(2, 2),
    }),
  ]);

  assert.equal(resA.isError, false);
  assert.equal(resB.isError, false);

  const assignedNumbers = [resA.data.testNumber, resB.data.testNumber].sort();
  assert.deepEqual(assignedNumbers, ["Test 1", "Test 2"]);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 3");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests WHERE exam_id = ?").get(exam.id).cnt, 2);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs WHERE exam_id = ?").get(exam.id).cnt, 2);

  // Now simulate an active external generation lease (e.g. runGeneration in flight)
  const activeLockUntil = Date.now() + 120_000;
  sqlite
    .prepare("UPDATE exams SET generating_lock_until = ? WHERE id = ?")
    .run(activeLockUntil, exam.id);

  const blockedRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-conc-blocked",
    questions: makeBilingualQuestions(2, 4),
  });
  assert.equal(blockedRes.isError, true);
  assert.equal(blockedRes.data.code, "CONCURRENT_UPLOAD_CONFLICT");

  // Confirm zero partial rows written and active lock + test_number untouched
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests WHERE exam_id = ?").get(exam.id).cnt, 2);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs WHERE exam_id = ?").get(exam.id).cnt, 2);
  const examLocked = sqlite.prepare("SELECT test_number, generating_lock_until FROM exams WHERE id = ?").get(exam.id);
  assert.equal(examLocked.test_number, "Test 3");
  assert.equal(examLocked.generating_lock_until, activeLockUntil);
});

test("MCP historical deduplication: rejects exact and near-duplicate questions against recent generated tests", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-hist-1", test_number: "Test 1" });
  const env = makeEnv(d1);

  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // Upload Test 1 successfully
  const firstUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-hist-1",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(firstUpload.isError, false);
  assert.equal(firstUpload.data.testNumber, "Test 1");

  // Attempt Test 2 with an EXACT duplicate of Test 1's Q1 placed at Question #2
  const exactDupPayload = makeBilingualQuestions(2, 2);
  exactDupPayload[1].questionText = QUESTION_TEMPLATES[0].questionText;
  const exactRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-hist-exact-dup",
    questions: exactDupPayload,
  });
  assert.equal(exactRes.isError, true);
  assert.equal(exactRes.data.code, "INVALID_QUESTIONS");
  assert.match(exactRes.data.error, /Question #2/);
  assert.match(exactRes.data.error, /recent generated tests/i);
  assert.equal(exactRes.data.details.questionNumber, 2);
  assert.equal(exactRes.data.details.duplicateSource, "recent_generated_test");

  // Attempt Test 2 with a NEAR-duplicate (>= 72% Jaccard similarity) of Test 1's Q2 placed at Question #1
  const nearDupPayload = makeBilingualQuestions(2, 4);
  nearDupPayload[0].questionText =
    "Who presided over the historic Lahore Session of the Indian National Congress held in 1929?";
  const nearRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-hist-near-dup",
    questions: nearDupPayload,
  });
  assert.equal(nearRes.isError, true);
  assert.equal(nearRes.data.code, "INVALID_QUESTIONS");
  assert.match(nearRes.data.error, /Question #1/);
  assert.match(nearRes.data.error, /near-duplicate/i);
  assert.equal(nearRes.data.details.questionNumber, 1);
  assert.equal(nearRes.data.details.duplicateSource, "recent_generated_test");
  assert.ok(nearRes.data.details.similarityScore >= 0.72);

  // Confirm still only 1 generated test and test_number stayed at Test 2
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests WHERE exam_id = ?").get(exam.id).cnt, 1);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 2");
});

test("MCP historical deduplication: rejects exact and near-duplicate questions against existing Question Bank without modifying Question Bank", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-bank-dedupe", test_number: "Test 1" });

  sqlite
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic)
       VALUES ('q-bank-existing-1', ?, ?, 'A1', 'B1', 'C1', 'D1', 'B', 'Bank exp', 'Indian Polity')`
    )
    .run(exam.id, QUESTION_TEMPLATES[0].questionText);

  const env = makeEnv(d1);
  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // 1. Exact duplicate of Question Bank row at Question #1
  const exactBankPayload = makeBilingualQuestions(2, 0);
  const exactRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-bank-exact",
    questions: exactBankPayload,
  });
  assert.equal(exactRes.isError, true);
  assert.equal(exactRes.data.code, "INVALID_QUESTIONS");
  assert.match(exactRes.data.error, /Question #1/);
  assert.match(exactRes.data.error, /Question Bank/i);
  assert.equal(exactRes.data.details.questionNumber, 1);
  assert.equal(exactRes.data.details.duplicateSource, "question_bank");

  // 2. Near-duplicate of Question Bank row at Question #2
  const nearBankPayload = makeBilingualQuestions(2, 2);
  nearBankPayload[1].questionText =
    "Which constitutional amendment lowered the voting age in India from 21 down to 18 years?";
  const nearRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-bank-near",
    questions: nearBankPayload,
  });
  assert.equal(nearRes.isError, true);
  assert.equal(nearRes.data.code, "INVALID_QUESTIONS");
  assert.match(nearRes.data.error, /Question #2/);
  assert.match(nearRes.data.error, /Question Bank/i);
  assert.equal(nearRes.data.details.questionNumber, 2);
  assert.equal(nearRes.data.details.duplicateSource, "question_bank");

  // Confirm zero generated tests created, test_number unchanged, and Question Bank untouched
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM questions").get().cnt, 1);
  assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = ?").get(exam.id).test_number, "Test 1");
});

test("MCP upload: creates draft test atomically, never calls external AI, preserves Question Bank, supports idempotency without double-incrementing test_number", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  // Seed one unrelated Question Bank row to prove Question Bank is untouched
  sqlite
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic)
       VALUES ('q-bank-1', ?, 'Which Himalayan pass connects Leh with Nubra Valley in Ladakh?', 'Khardung La', 'Zoji La', 'Rohtang Pass', 'Nathu La', 'A', 'Khardung La connects Leh to Nubra Valley.', 'Geography')`
    )
    .run(exam.id);

  const env = makeEnv(d1);
  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // Guard globalThis.fetch so any accidental Gemini API / outbound HTTP call fails immediately
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    throw new Error("Unexpected outbound fetch during MCP upload!");
  };

  let uploadRes;
  let replayRes;
  try {
    uploadRes = await callMcpTool(env, "eve_upload_generated_test", {
      examId: exam.id,
      promptFingerprint: ctx.promptFingerprint,
      requestId: "req-success-001",
      title: "SSC CGL Tier 1 — Draft Mock 4",
      provider: "gemini-chat",
      model: "gemini-2.5-pro",
      questions: makeBilingualQuestions(2, 0),
    });

    // Retry with identical requestId must return same testId without creating duplicate or double-incrementing test_number
    replayRes = await callMcpTool(env, "eve_upload_generated_test", {
      examId: exam.id,
      promptFingerprint: ctx.promptFingerprint,
      requestId: "req-success-001",
      title: "SSC CGL Tier 1 — Draft Mock 4",
      provider: "gemini-chat",
      model: "gemini-2.5-pro",
      questions: makeBilingualQuestions(2, 0),
    });
  } finally {
    globalThis.fetch = originalFetch;
  }

  assert.equal(uploadRes.isError, false);
  assert.equal(uploadRes.data.status, "draft");
  assert.equal(uploadRes.data.reviewStatus, "pending");
  assert.equal(uploadRes.data.testNumber, "Test 4");
  assert.equal(uploadRes.data.nextTestNumber, "Test 5");
  assert.equal(uploadRes.data.questionCount, 2);
  assert.equal(uploadRes.data.timeLimitMinutes, 60);
  assert.equal(uploadRes.data.provider, "gemini-chat");
  assert.equal(uploadRes.data.model, "gemini-2.5-pro");
  assert.equal(uploadRes.data.idempotentReplay, false);
  assert.ok(uploadRes.data.testId);

  assert.equal(replayRes.isError, false);
  assert.equal(replayRes.data.testId, uploadRes.data.testId);
  assert.equal(replayRes.data.testNumber, "Test 4");
  assert.equal(replayRes.data.nextTestNumber, "Test 5");
  assert.equal(replayRes.data.idempotentReplay, true);

  // Verify exactly 1 row in generated_tests, generation_jobs, generation_logs, admin_audit_log
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_logs").get().cnt, 1);
  assert.equal(
    sqlite
      .prepare("SELECT COUNT(*) AS cnt FROM admin_audit_log WHERE action_type = 'GENERATED_TEST_MCP_UPLOADED'")
      .get().cnt,
    1
  );

  // Verify stored metadata & prompt/syllabus snapshot
  const saved = sqlite.prepare("SELECT * FROM generated_tests WHERE id = ?").get(uploadRes.data.testId);
  assert.equal(saved.status, "draft");
  assert.equal(saved.review_status, "pending");
  assert.equal(saved.test_number, "Test 4");
  assert.equal(saved.time_limit_minutes, 60);
  assert.equal(saved.ai_provider, "gemini-chat");
  assert.equal(saved.ai_model, "gemini-2.5-pro");
  assert.equal(saved.prompt_used, exam.ai_prompt);
  assert.ok(saved.syllabus_used.includes(exam.syllabus));
  const savedQuestions = JSON.parse(saved.questions_json);
  assert.equal(savedQuestions.length, 2);
  assert.ok(savedQuestions[0].questionFingerprint);
  assert.ok(savedQuestions[0].conceptKey);

  // Verify Question Bank untouched, Exam settings preserved, and test_number incremented once (Test 4 -> Test 5)
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM questions").get().cnt, 1);
  const examAfter = sqlite.prepare("SELECT * FROM exams WHERE id = ?").get(exam.id);
  assert.equal(examAfter.time_limit_minutes, 60);
  assert.equal(examAfter.question_count, 2);
  assert.equal(examAfter.ai_prompt, exam.ai_prompt);
  assert.equal(examAfter.test_number, "Test 5");
  assert.equal(examAfter.last_generation_status, "success");
  assert.equal(examAfter.last_generation_error, "");
  assert.ok(examAfter.last_generation_time > 0);
  assert.ok(examAfter.last_manual_generated_at > 0);

  // Reusing the same requestId for a different exam must conflict
  const exam2 = seedExamAndAdmins(sqlite, { id: "exam-other-2", exam_name: "RRB NTPC" });
  const ctx2 = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam2.id });
  const conflictRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam2.id,
    promptFingerprint: ctx2.data.promptFingerprint,
    requestId: "req-success-001",
    questions: makeBilingualQuestions(2, 2),
  });
  assert.equal(conflictRes.isError, true);
  assert.equal(conflictRes.data.code, "IDEMPOTENCY_CONFLICT");

  // Confirm uploaded test appears as Draft in EVE Admin Generated Tests and is hidden from students
  const adminApp = buildAuthenticatedRouteApp(d1, {
    uid: "own-1",
    email: "owner@eve.app",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });
  const adminList = await (await adminApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(adminList.data.length, 1);
  assert.equal(adminList.data[0].id, uploadRes.data.testId);
  assert.equal(adminList.data[0].status, "draft");
  assert.equal(adminList.data[0].reviewStatus, "pending");

  const studentApp = buildAuthenticatedRouteApp(d1, {
    uid: "stu-1",
    email: "student@eve.app",
    displayName: "Student",
    isAdmin: false,
    emailVerified: true,
  });
  const studentList = await (await studentApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(studentList.data.length, 0);
});

test("MCP upload: database failure rolls back atomically with zero orphan rows and releases lease", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  const env = makeEnv(d1);

  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // Simulate DB failure inside the atomic batch by dropping admin_audit_log
  sqlite.exec("DROP TABLE admin_audit_log");

  const failRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-dbfail-1",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(failRes.isError, true);
  assert.equal(failRes.data.code, "DATABASE_ERROR");

  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_logs").get().cnt, 0);
  const examAfterFail = sqlite.prepare("SELECT test_number, generating_lock_until FROM exams WHERE id = ?").get(exam.id);
  assert.equal(examAfterFail.test_number, "Test 4");
  assert.equal(examAfterFail.generating_lock_until, 0);
});

test("Security: GET /api/exams and GET /api/exams/:id hide saved prompts from students and non-exam admins, preserve for exam admins", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);

  const studentApp = buildAuthenticatedRouteApp(d1, {
    uid: "stu-1",
    email: "student@eve.app",
    displayName: "Student",
    isAdmin: false,
    emailVerified: true,
  });

  const limitedAdminApp = buildAuthenticatedRouteApp(d1, {
    uid: "mod-1",
    email: "limited@eve.app",
    displayName: "Moderator",
    isAdmin: true,
    emailVerified: true,
  });

  const examAdminApp = buildAuthenticatedRouteApp(d1, {
    uid: "own-1",
    email: "owner@eve.app",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  // Student GET /api/exams and GET /api/exams/:id must NOT expose prompts
  const stuListJson = await (await studentApp.request("http://localhost/api/exams")).json();
  assert.equal(stuListJson.success, true);
  assert.equal(stuListJson.data.length, 1);
  assert.equal("generationPrompt" in stuListJson.data[0], false);
  assert.equal("aiPrompt" in stuListJson.data[0], false);
  assert.equal("customPromptNotes" in stuListJson.data[0], false);

  const stuDetailJson = await (await studentApp.request(`http://localhost/api/exams/${exam.id}`)).json();
  assert.equal(stuDetailJson.success, true);
  assert.equal("generationPrompt" in stuDetailJson.data, false);
  assert.equal("aiPrompt" in stuDetailJson.data, false);
  assert.equal("customPromptNotes" in stuDetailJson.data, false);

  // Limited admin without manage_exams / manage_generated_tests must NOT see prompts
  const modListJson = await (await limitedAdminApp.request("http://localhost/api/exams")).json();
  assert.equal("generationPrompt" in modListJson.data[0], false);
  assert.equal("aiPrompt" in modListJson.data[0], false);
  assert.equal("customPromptNotes" in modListJson.data[0], false);

  // Authorized exam admin MUST continue to receive saved prompts
  const adminListJson = await (await examAdminApp.request("http://localhost/api/exams")).json();
  assert.equal(adminListJson.data[0].generationPrompt, exam.generation_prompt);
  assert.equal(adminListJson.data[0].aiPrompt, exam.ai_prompt);
  assert.equal(adminListJson.data[0].customPromptNotes, exam.custom_prompt_notes);

  const adminDetailJson = await (await examAdminApp.request(`http://localhost/api/exams/${exam.id}`)).json();
  assert.equal(adminDetailJson.data.generationPrompt, exam.generation_prompt);
  assert.equal(adminDetailJson.data.aiPrompt, exam.ai_prompt);
  assert.equal(adminDetailJson.data.customPromptNotes, exam.custom_prompt_notes);
});

test("MCP publish_mode awareness: honors exam publish_mode, app_config inherit, publishModeOverride, and purges student edge cache", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  const liveExam = seedExamAndAdmins(sqlite, {
    id: "exam-live-mode",
    exam_name: "UPSC Prelims GS",
    test_number: "Test 1",
  });
  sqlite.prepare("UPDATE exams SET publish_mode = 'live' WHERE id = ?").run(liveExam.id);

  const inheritExam = seedExamAndAdmins(sqlite, {
    id: "exam-inherit-mode",
    exam_name: "BPSC Prelims",
    test_number: "Test 1",
  });
  sqlite.prepare("UPDATE exams SET publish_mode = 'inherit' WHERE id = ?").run(inheritExam.id);
  sqlite
    .prepare("INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'Config', ?, ?, 'owner@eve.app')")
    .run(JSON.stringify({ default_publish_mode: "live" }), Date.now());

  const pausedExam = seedExamAndAdmins(sqlite, {
    id: "exam-paused-mode",
    exam_name: "UPPSC Mains",
    test_number: "Test 1",
  });
  sqlite.prepare("UPDATE exams SET publish_mode = 'paused' WHERE id = ?").run(pausedExam.id);

  // Mock Cloudflare edge cache to verify cache purge calls
  const cacheStore = new Map();
  const deletedUrls = [];
  const origCaches = globalThis.caches;
  globalThis.caches = {
    default: {
      async match(req) {
        return cacheStore.get(req.url) || undefined;
      },
      async put(req, res) {
        cacheStore.set(req.url, res);
      },
      async delete(req) {
        deletedUrls.push(req.url);
        return cacheStore.delete(req.url);
      },
    },
  };
  t.after(() => {
    globalThis.caches = origCaches;
  });

  const env = makeEnv(d1);

  // Warm student edge cache before upload
  const studentApp = buildAuthenticatedRouteApp(d1, {
    uid: "stu-1",
    email: "student@eve.app",
    displayName: "Student",
    isAdmin: false,
    emailVerified: true,
  });
  const warmTests = await (await studentApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(warmTests.data.length, 0);
  assert.ok(cacheStore.has("https://eve-edge-cache.internal/api/generated-tests"));

  // 1. Live exam context exposes publishMode='live' & effectivePublishStatus='live'
  const liveCtx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: liveExam.id });
  assert.equal(liveCtx.isError, false);
  assert.equal(liveCtx.data.publishMode, "live");
  assert.equal(liveCtx.data.effectivePublishStatus, "live");

  const liveUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: liveExam.id,
    promptFingerprint: liveCtx.data.promptFingerprint,
    requestId: "req-pub-live-1",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(liveUpload.isError, false);
  assert.equal(liveUpload.data.status, "live");
  assert.equal(liveUpload.data.reviewStatus, "approved");
  assert.equal(liveUpload.data.effectivePublishStatus, "live");
  assert.ok(deletedUrls.some((u) => u.includes("/api/generated-tests")));

  // Student immediately sees the live test (cache was purged!)
  const afterLiveStudent = await (await studentApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(afterLiveStudent.data.length, 1);
  assert.equal(afterLiveStudent.data[0].id, liveUpload.data.testId);

  // 2. Inherit exam with global default_publish_mode='live' also auto-publishes
  const inheritCtx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: inheritExam.id });
  assert.equal(inheritCtx.data.publishMode, "inherit");
  assert.equal(inheritCtx.data.effectivePublishStatus, "live");

  const inheritUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: inheritExam.id,
    promptFingerprint: inheritCtx.data.promptFingerprint,
    requestId: "req-pub-inherit-1",
    questions: makeBilingualQuestions(2, 2),
  });
  assert.equal(inheritUpload.isError, false);
  assert.equal(inheritUpload.data.status, "live");
  assert.equal(inheritUpload.data.reviewStatus, "approved");

  // 3. Explicit publishModeOverride='draft' holds a live exam's upload as draft/pending
  const overrideDraft = await callMcpTool(env, "eve_upload_generated_test", {
    examId: liveExam.id,
    promptFingerprint: liveCtx.data.promptFingerprint,
    requestId: "req-pub-override-draft",
    publishModeOverride: "draft",
    questions: makeBilingualQuestions(2, 4),
  });
  assert.equal(overrideDraft.isError, false);
  assert.equal(overrideDraft.data.status, "draft");
  assert.equal(overrideDraft.data.reviewStatus, "pending");

  // 4. Paused exam defaults to draft/pending, but publishModeOverride='live' publishes it live
  const pausedCtx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: pausedExam.id });
  assert.equal(pausedCtx.data.publishMode, "paused");
  assert.equal(pausedCtx.data.effectivePublishStatus, "paused");

  const pausedDefaultUpload = await callMcpTool(env, "eve_upload_generated_test", {
    examId: pausedExam.id,
    promptFingerprint: pausedCtx.data.promptFingerprint,
    requestId: "req-pub-paused-default",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(pausedDefaultUpload.isError, false);
  assert.equal(pausedDefaultUpload.data.status, "draft");
  assert.equal(pausedDefaultUpload.data.reviewStatus, "pending");

  const pausedOverrideLive = await callMcpTool(env, "eve_upload_generated_test", {
    examId: pausedExam.id,
    promptFingerprint: pausedCtx.data.promptFingerprint,
    requestId: "req-pub-paused-live",
    publishModeOverride: "live",
    questions: makeBilingualQuestions(2, 2),
  });
  assert.equal(pausedOverrideLive.isError, false);
  assert.equal(pausedOverrideLive.data.status, "live");
  assert.equal(pausedOverrideLive.data.reviewStatus, "approved");
});

test("Difficulty scale: supports extra_hard across MCP, exams HTTP routes, topic overrides, and questionValidation helpers", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-extra-hard" });
  const env = makeEnv(d1);

  assert.deepEqual(resolveEffectiveDifficulty("extra_hard", 0, "Test 1"), {
    difficulty: "extra_hard",
    cycleTag: "base",
  });
  assert.equal(resolveTopicProgressiveDifficulty(1, "extra_hard"), "extra_hard");

  // Update via MCP to extra_hard
  const updRes = await callMcpTool(env, "eve_update_exam_prompt", {
    examId: exam.id,
    aiDifficulty: "extra_hard",
  });
  assert.equal(updRes.isError, false);
  assert.equal(updRes.data.difficulty, "extra_hard");

  const ctxRes = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctxRes.data.difficulty, "extra_hard");

  // Topic override via MCP accepts extra_hard
  const topicRes = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "add",
    title: "Constitutional Benchmarks",
    difficultyOverride: "extra_hard",
  });
  assert.equal(topicRes.isError, false);
  assert.equal(topicRes.data.difficultyOverride, "extra_hard");

  // HTTP routes in exams.ts and adminExamsOverhaul.ts accept extra_hard
  const adminApp = buildAuthenticatedRouteApp(d1, {
    uid: "own-1",
    email: "owner@eve.app",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  const createHttpRes = await adminApp.request("http://localhost/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "GATE CS Extra Hard",
      timeLimitMinutes: 180,
      questionCount: 65,
      aiDifficulty: "extra_hard",
    }),
  });
  assert.equal(createHttpRes.status, 201);
  const createHttpJson = await createHttpRes.json();
  const newExamId = createHttpJson.data.id;

  const getNewExam = await (await adminApp.request(`http://localhost/api/exams/${newExamId}`)).json();
  assert.equal(getNewExam.data.aiDifficulty, "extra_hard");

  const putTopicHttp = await adminApp.request(
    `http://localhost/api/admin/exams/${exam.id}/topics/${topicRes.data.id}`,
    {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ difficultyOverride: "extra_hard" }),
    }
  );
  assert.equal(putTopicHttp.status, 200);
  const putTopicJson = await putTopicHttp.json();
  assert.equal(putTopicJson.data.difficultyOverride, "extra_hard");
});

test("MCP test lifecycle & exam management: list/get/publish/unpublish/delete tests, stats, prompt, syllabus, and topics", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-ctrl-1", test_number: "Test 1" });
  const env = makeEnv(d1);

  const ctx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  const uploadRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-lifecycle-1",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(uploadRes.isError, false);
  const testId = uploadRes.data.testId;

  // List & Get test
  const listTests = await callMcpTool(env, "eve_list_tests", {
    examId: exam.id,
    status: "draft",
    reviewStatus: "pending",
  });
  assert.equal(listTests.isError, false);
  assert.equal(listTests.data.total, 1);
  assert.equal(listTests.data.tests[0].id, testId);

  const getTest = await callMcpTool(env, "eve_get_test", { testId });
  assert.equal(getTest.isError, false);
  assert.equal(getTest.data.questions.length, 2);
  assert.equal(getTest.data.questions[0].questionId, `${testId}_0`);

  // Publish -> Unpublish (paused -> draft)
  const pubRes = await callMcpTool(env, "eve_publish_test", {
    testId,
    reviewNote: "Verified all answers",
  });
  assert.equal(pubRes.isError, false);
  assert.equal(pubRes.data.status, "live");
  assert.equal(pubRes.data.reviewStatus, "approved");

  const unpubPaused = await callMcpTool(env, "eve_unpublish_test", {
    testId,
    targetStatus: "paused",
  });
  assert.equal(unpubPaused.isError, false);
  assert.equal(unpubPaused.data.status, "paused");

  const unpubDraft = await callMcpTool(env, "eve_unpublish_test", { testId });
  assert.equal(unpubDraft.isError, false);
  assert.equal(unpubDraft.data.status, "draft");
  assert.equal(unpubDraft.data.reviewStatus, "pending");

  // Update exam prompt, settings & syllabus
  const promptUpd = await callMcpTool(env, "eve_update_exam_prompt", {
    examId: exam.id,
    aiPrompt: "Updated 2026 Tier 1 prompt",
    customPromptNotes: "Include assertion-reason items",
    aiLanguage: "english",
    aiDifficulty: "hard",
    questionCount: 5,
    timeLimitMinutes: 45,
    negativeMarkingText: "1/3",
    publishMode: "live",
  });
  assert.equal(promptUpd.isError, false);
  assert.equal(promptUpd.data.aiPrompt, "Updated 2026 Tier 1 prompt");
  assert.equal(promptUpd.data.language, "english");
  assert.equal(promptUpd.data.difficulty, "hard");
  assert.equal(promptUpd.data.questionCount, 5);
  assert.equal(promptUpd.data.timeLimitMinutes, 45);
  assert.equal(promptUpd.data.publishMode, "live");
  assert.equal(promptUpd.data.effectivePublishStatus, "live");
  assert.notEqual(promptUpd.data.promptFingerprint, ctx.data.promptFingerprint);

  const sylUpd = await callMcpTool(env, "eve_update_exam_syllabus", {
    examId: exam.id,
    syllabus: "Polity, Economy, Science",
    syllabusOutline: "Unit 1: Preamble\nUnit 2: Parliament",
  });
  assert.equal(sylUpd.isError, false);
  assert.equal(sylUpd.data.syllabus, "Polity, Economy, Science");

  // Create parent exam & sub-exam via eve_create_exam
  const createdParent = await callMcpTool(env, "eve_create_exam", {
    examName: "UPSC CSE Mains",
    category: "UPSC",
    questionCount: 20,
    timeLimitMinutes: 120,
    negativeMarkingText: "1/3",
    publishMode: "live",
    aiLanguage: "english",
    aiDifficulty: "extra_hard",
    aiPrompt: "Generate analytical UPSC GS questions.",
    syllabus: "Ethics, Governance, Economy",
  });
  assert.equal(createdParent.isError, false);
  assert.equal(createdParent.data.examName, "UPSC CSE Mains");
  assert.equal(createdParent.data.difficulty, "extra_hard");
  assert.equal(createdParent.data.publishMode, "live");
  assert.equal(createdParent.data.effectivePublishStatus, "live");

  const createdSub = await callMcpTool(env, "eve_create_exam", {
    examName: "GS Paper IV",
    category: "UPSC",
    parentExamId: createdParent.data.id,
    questionCount: 10,
    timeLimitMinutes: 60,
    publishMode: "draft",
  });
  assert.equal(createdSub.isError, false);
  assert.equal(createdSub.data.parentExamId, createdParent.data.id);

  const dupParent = await callMcpTool(env, "eve_create_exam", {
    examName: "UPSC CSE Mains",
    category: "UPSC",
  });
  assert.equal(dupParent.isError, true);
  assert.equal(dupParent.data.code, "INVALID_INPUT");

  // Topic CRUD via eve_manage_topics
  const createTopic = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "add",
    title: "Fundamental Rights",
    unitName: "Polity",
    syllabusWeight: 20,
    difficultyOverride: "hard",
  });
  assert.equal(createTopic.isError, false);
  assert.equal(createTopic.data.created, true);
  const topicId = createTopic.data.id;

  const listTopics = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "list",
  });
  assert.equal(listTopics.isError, false);
  assert.equal(listTopics.data.total, 1);
  assert.equal(listTopics.data.topics[0].title, "Fundamental Rights");

  const updateTopic = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "update",
    topicId,
    syllabusWeight: 35,
    difficultyOverride: "extra_hard",
  });
  assert.equal(updateTopic.isError, false);
  assert.equal(updateTopic.data.created, false);
  assert.equal(updateTopic.data.syllabusWeight, 35);
  assert.equal(updateTopic.data.difficultyOverride, "extra_hard");

  // Exam stats
  const statsRes = await callMcpTool(env, "eve_exam_stats", { examId: exam.id });
  assert.equal(statsRes.isError, false);
  assert.equal(statsRes.data.pendingDraftCount, 1);
  assert.equal(statsRes.data.totalTestCount, 1);
  assert.equal(statsRes.data.totalTopics, 1);
  assert.equal(statsRes.data.activeTopics, 1);

  // Delete topic & delete test
  const delTopic = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "delete",
    topicId,
  });
  assert.equal(delTopic.isError, false);
  assert.equal(delTopic.data.deleted, true);

  const delTest = await callMcpTool(env, "eve_delete_test", { testId });
  assert.equal(delTest.isError, false);
  assert.equal(delTest.data.deleted, true);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests WHERE id = ?").get(testId).cnt, 0);
});

test("MCP single-question edit & student report triage/auto-fix across Question Bank and Generated Tests", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, { id: "exam-rep-1" });
  const now = Date.now();

  // Seed 1 bank question and 1 generated test with 2 questions
  sqlite
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic)
       VALUES ('q-bank-fix', ?, 'What is 7 + 8?', '12', '14', '15', '16', 'A', 'Old wrong key', 'Arithmetic')`
    )
    .run(exam.id);

  const testId = "gt-report-test-1";
  sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, syllabus_used, prompt_used, questions_json, review_status)
       VALUES (?, ?, ?, 'Test 1', 'SSC Mock 1', ?, 'live', 2, 'Polity', 'Prompt', ?, 'approved')`
    )
    .run(testId, exam.id, exam.exam_name, now, JSON.stringify(makeBilingualQuestions(2, 0)));

  // Seed reports: 1 content report on bank question, 1 content report on generated test question, 1 technical report
  sqlite
    .prepare(
      `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, comment, student_id, student_email, timestamp, status, report_type)
       VALUES
       ('rep-bank-1', 'q-bank-fix', ?, ?, 'What is 7 + 8?', 'Wrong Question', 'Answer should be C (15)', 's1', 's1@test.com', 1000, 'pending', 'content'),
       ('rep-gen-1', ?, ?, ?, 'Which constitutional amendment...', 'Wrong Translation', 'Check Hindi explanation', 's2', 's2@test.com', 2000, 'pending', 'content'),
       ('rep-tech-1', ?, ?, ?, 'Who presided...', 'Formatting Issues', 'Looks fine now', 's3', 's3@test.com', 3000, 'pending', 'technical')`
    )
    .run(
      exam.id,
      exam.exam_name,
      `${testId}_0`,
      `${exam.id}__${testId}`,
      exam.exam_name,
      `${testId}_1`,
      `${exam.id}__${testId}`,
      exam.exam_name
    );

  const env = makeEnv(d1);

  // Check exam stats report counts
  const stats = await callMcpTool(env, "eve_exam_stats", { examId: exam.id });
  assert.equal(stats.data.openContentReports, 2);
  assert.equal(stats.data.openTechnicalReports, 1);
  assert.equal(stats.data.totalOpenReports, 3);

  // List content reports and verify hydrated question payloads
  const contentReports = await callMcpTool(env, "eve_list_reports", {
    examId: exam.id,
    category: "content",
    status: "pending",
  });
  assert.equal(contentReports.isError, false);
  assert.equal(contentReports.data.total, 2);

  const genRep = contentReports.data.reports.find((r) => r.id === "rep-gen-1");
  assert.equal(genRep.sourceType, "generated_test");
  assert.equal(genRep.questionFound, true);
  assert.equal(genRep.sourceTest.testId, testId);
  assert.equal(genRep.question.correctAnswer, "B");

  const bankRep = contentReports.data.reports.find((r) => r.id === "rep-bank-1");
  assert.equal(bankRep.sourceType, "bank");
  assert.equal(bankRep.question.correctAnswer, "A");

  // Fix bank question via eve_resolve_report
  const fixBank = await callMcpTool(env, "eve_resolve_report", {
    reportId: "rep-bank-1",
    action: "fix_and_resolve",
    correctAnswer: "C",
    explanation: "7 + 8 = 15, which is option C.",
    resolutionNote: "Fixed answer key to C.",
  });
  assert.equal(fixBank.isError, false);
  assert.equal(fixBank.data.status, "fixed");
  assert.equal(fixBank.data.sourceType, "bank");
  assert.equal(fixBank.data.resolvedReportsCount, 1);
  assert.equal(sqlite.prepare("SELECT correct_answer FROM questions WHERE id = 'q-bank-fix'").get().correct_answer, "C");
  assert.equal(sqlite.prepare("SELECT status, admin_reply FROM question_reports WHERE id = 'rep-bank-1'").get().status, "fixed");
  assert.equal(sqlite.prepare("SELECT status, admin_reply FROM question_reports WHERE id = 'rep-bank-1'").get().admin_reply, "Fixed answer key to C.");

  // Fix generated test question via eve_resolve_report
  const fixGen = await callMcpTool(env, "eve_resolve_report", {
    reportId: "rep-gen-1",
    action: "fix_and_resolve",
    explanationHi: "1988 के 61वें संविधान संशोधन ने मतदान की आयु 21 से घटाकर 18 वर्ष की।",
    resolutionNote: "Updated Hindi explanation.",
  });
  assert.equal(fixGen.isError, false);
  assert.equal(fixGen.data.status, "fixed");
  assert.equal(fixGen.data.sourceType, "generated_test");
  const updatedGenQ = JSON.parse(sqlite.prepare("SELECT questions_json FROM generated_tests WHERE id = ?").get(testId).questions_json);
  assert.match(updatedGenQ[0].explanationHi, /61वें/);
  assert.equal(sqlite.prepare("SELECT status FROM question_reports WHERE id = 'rep-gen-1'").get().status, "fixed");

  // Dismiss technical report
  const dismissTech = await callMcpTool(env, "eve_resolve_report", {
    reportId: "rep-tech-1",
    action: "dismiss",
    reason: "Verified formatting is intact.",
  });
  assert.equal(dismissTech.isError, false);
  assert.equal(dismissTech.data.status, "dismissed");
  assert.equal(sqlite.prepare("SELECT status, admin_reply FROM question_reports WHERE id = 'rep-tech-1'").get().status, "dismissed");
  assert.equal(sqlite.prepare("SELECT status, admin_reply FROM question_reports WHERE id = 'rep-tech-1'").get().admin_reply, "Verified formatting is intact.");

  // Direct single-question edit via eve_update_question (both generated_test and bank)
  const editGen = await callMcpTool(env, "eve_update_question", {
    testId,
    questionIndex: 1,
    explanation: "Jawaharlal Nehru presided over the 1929 Lahore INC session.",
  });
  assert.equal(editGen.isError, false);
  assert.equal(editGen.data.sourceType, "generated_test");

  const editBank = await callMcpTool(env, "eve_update_question", {
    questionId: "q-bank-fix",
    questionText: "Calculate the exact sum: 7 + 8 = ?",
  });
  assert.equal(editBank.isError, false);
  assert.equal(sqlite.prepare("SELECT question_text FROM questions WHERE id = 'q-bank-fix'").get().question_text, "Calculate the exact sum: 7 + 8 = ?");
});

test("MCP + Admin HTTP testKind parity ('full' | 'topic' | 'pyq'): upload, list filtering, and kind updates", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, {
    id: "exam-pyq-1",
    test_number: "Test 1",
    publish_mode: "live",
  });
  const env = makeEnv(d1);

  // Add a topic first so we can upload a topic-wise test with topicId too.
  const topicRes = await callMcpTool(env, "eve_manage_topics", {
    examId: exam.id,
    action: "add",
    title: "Modern History PYQ Theme",
  });
  assert.equal(topicRes.isError, false);
  const topicId = topicRes.data.id;

  const ctx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctx.isError, false);

  // 1. Reject topicId when testKind is 'pyq'
  const badMix = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-pyq-bad-mix",
    testKind: "pyq",
    topicId,
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(badMix.isError, true);
  assert.equal(badMix.data.code, "INVALID_INPUT");

  // 2. Upload Full Mock, Topic-Wise, and PYQ via MCP
  const upFull = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-kind-full",
    title: "SSC CGL Tier 1 - Full Mock 1",
    testKind: "full",
    publishModeOverride: "live",
    questions: makeBilingualQuestions(2, 0),
  });
  assert.equal(upFull.isError, false);
  assert.equal(upFull.data.testKind, "full");

  const upTopic = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-kind-topic",
    title: "Modern History - Topic Test",
    testKind: "topic",
    topicId,
    publishModeOverride: "live",
    questions: makeBilingualQuestions(2, 2),
  });
  assert.equal(upTopic.isError, false);
  assert.equal(upTopic.data.testKind, "topic");
  assert.equal(upTopic.data.topicId, topicId);

  const upPyq = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-kind-pyq",
    title: "SSC CGL 2024 Tier 1 Shift 1 PYQ",
    testKind: "pyq",
    publishModeOverride: "live",
    questions: makeBilingualQuestions(2, 4),
  });
  assert.equal(upPyq.isError, false);
  assert.equal(upPyq.data.testKind, "pyq");
  assert.equal(upPyq.data.topicId, "");

  // 3. eve_list_tests filters cleanly by testKind
  const allList = await callMcpTool(env, "eve_list_tests", { examId: exam.id, testKind: "all" });
  assert.equal(allList.isError, false);
  assert.equal(allList.data.total, 3);

  const pyqList = await callMcpTool(env, "eve_list_tests", { examId: exam.id, testKind: "pyq" });
  assert.equal(pyqList.isError, false);
  assert.equal(pyqList.data.total, 1);
  assert.equal(pyqList.data.tests[0].id, upPyq.data.testId);
  assert.equal(pyqList.data.tests[0].testKind, "pyq");

  const topicList = await callMcpTool(env, "eve_list_tests", { examId: exam.id, testKind: "topic" });
  assert.equal(topicList.isError, false);
  assert.equal(topicList.data.total, 1);
  assert.equal(topicList.data.tests[0].id, upTopic.data.testId);
  assert.equal(topicList.data.tests[0].testKind, "topic");

  const fullList = await callMcpTool(env, "eve_list_tests", { examId: exam.id, testKind: "full" });
  assert.equal(fullList.isError, false);
  assert.equal(fullList.data.total, 1);
  assert.equal(fullList.data.tests[0].id, upFull.data.testId);
  assert.equal(fullList.data.tests[0].testKind, "full");

  // 4. Student & Admin HTTP endpoints return testKind='pyq', and Admin PUT /:id/kind updates it cleanly
  const studentApp = buildAuthenticatedRouteApp(d1, {
    uid: "stu-1",
    email: "student@eve.app",
    displayName: "Student",
    isAdmin: false,
    emailVerified: true,
  });
  const adminApp = buildAuthenticatedRouteApp(d1, {
    uid: "own-1",
    email: "owner@eve.app",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });

  const examTestsRes = await studentApp.request(`http://localhost/api/exams/${exam.id}/tests`);
  assert.equal(examTestsRes.status, 200);
  const examTestsJson = await examTestsRes.json();
  assert.equal(examTestsJson.data.find((t) => t.id === upPyq.data.testId).testKind, "pyq");

  // Reclassify full mock -> pyq via Admin API
  const badKindRes = await adminApp.request(`http://localhost/api/generated-tests/${upFull.data.testId}/kind`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ testKind: "invalid_kind" }),
  });
  assert.equal(badKindRes.status, 400);

  const updKindRes = await adminApp.request(`http://localhost/api/generated-tests/${upFull.data.testId}/kind`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ testKind: "pyq" }),
  });
  assert.equal(updKindRes.status, 200);
  const updKindJson = await updKindRes.json();
  assert.equal(updKindJson.data.testKind, "pyq");

  const studentTestsRes = await studentApp.request(`http://localhost/api/generated-tests?examId=${exam.id}`);
  assert.equal(studentTestsRes.status, 200);
  const studentTestsJson = await studentTestsRes.json();
  const changed = studentTestsJson.data.find((t) => t.id === upFull.data.testId);
  assert.equal(changed.testKind, "pyq");
  assert.equal(changed.topicId, "");
});

test("Official syllabus URL tracking, SHA-256 hash updates, and eve_sync_official_syllabus change detection", async () => {
  assert.equal(validateOfficialSyllabusUrl("").valid, true);
  assert.equal(validateOfficialSyllabusUrl("https://ssc.gov.in/syllabus.pdf").valid, true);
  assert.equal(validateOfficialSyllabusUrl("http://localhost:8787/syl").valid, false);
  assert.equal(validateOfficialSyllabusUrl("http://127.0.0.1/syl").valid, false);
  assert.equal(validateOfficialSyllabusUrl("ftp://example.com/syl.pdf").valid, false);
  assert.equal(validateOfficialSyllabusUrl("https://user:pass@example.com/syl.pdf").valid, false);

  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, {
    id: "exam-syl-sync",
    exam_name: "SSC MTS Official",
    syllabus: "",
    syllabus_outline: "",
  });
  const env = makeEnv(d1);

  // eve_sync_official_syllabus is advertised in MCP tools/list
  const listReq = new Request("https://eve.example.com/mcp", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${MCP_SECRET}`,
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
    },
    body: JSON.stringify({ jsonrpc: "2.0", id: 91, method: "tools/list", params: {} }),
  });
  const listRes = await worker.fetch(listReq, env);
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.ok(listJson.result.tools.some((t) => t.name === "eve_sync_official_syllabus"));

  // Update via eve_update_exam_syllabus stores officialSyllabusUrl + syllabusHash + syllabusCheckedAt
  const updSyl = await callMcpTool(env, "eve_update_exam_syllabus", {
    examId: exam.id,
    syllabus: "Reasoning, Numerical Ability, General Awareness",
    officialSyllabusUrl: "https://ssc.gov.in/mts-syllabus.html",
  });
  assert.equal(updSyl.isError, false);
  assert.equal(updSyl.data.officialSyllabusUrl, "https://ssc.gov.in/mts-syllabus.html");
  assert.equal(updSyl.data.syllabusHash.length, 64);
  assert.ok(updSyl.data.syllabusCheckedAt > 0);
  const expectedSeedHash = await computeStoredSyllabusHash("Reasoning, Numerical Ability, General Awareness", "");
  assert.equal(updSyl.data.syllabusHash, expectedSeedHash);

  // Generation context + list expose officialSyllabusUrl, syllabusHash, syllabusCheckedAt
  const ctx = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });
  assert.equal(ctx.isError, false);
  assert.equal(ctx.data.officialSyllabusUrl, "https://ssc.gov.in/mts-syllabus.html");
  assert.equal(ctx.data.syllabusHash, expectedSeedHash);
  assert.match(ctx.data.workflowNotice, /eve_sync_official_syllabus/);

  const examListMcp = await callMcpTool(env, "eve_list_exams", {});
  const listed = examListMcp.data.exams.find((e) => e.id === exam.id);
  assert.equal(listed.officialSyllabusUrl, "https://ssc.gov.in/mts-syllabus.html");
  assert.equal(listed.syllabusHash, expectedSeedHash);

  // Mocked HTML sync detects change -> applies -> second sync reports changed=false
  const htmlV1 = `<!doctype html><html><head><title>Syllabus</title><style>body{color:red}</style></head>
    <body><h1>Official SSC MTS Syllabus</h1><script>alert(1)</script>
    <p>Part I: Numerical Ability and Mathematical Ability.</p>
    <p>Part II: General Awareness and English Language.</p></body></html>`;
  const mockFetchV1 = async () =>
    new Response(htmlV1, { status: 200, headers: { "Content-Type": "text/html; charset=utf-8" } });

  const sync1 = await syncOfficialSyllabusForMcp(d1, { examId: exam.id }, undefined, mockFetchV1);
  assert.equal(sync1.changed, true);
  assert.equal(sync1.applied, false);
  assert.equal(sync1.requiresAdminReview, true);
  assert.equal(sync1.syncStatus, "review_required");
  assert.equal(sync1.contentKind, "html");
  assert.equal(sync1.previousHash, expectedSeedHash);
  assert.equal(sync1.newHash.length, 64);
  assert.doesNotMatch(sync1.preview, /alert\(1\)/);
  assert.match(sync1.preview, /Official SSC MTS Syllabus/);
  // Manual syllabus text was NOT overwritten silently
  assert.equal(sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = ?").get(exam.id).syllabus_hash, expectedSeedHash);

  // Unlinked exam with no manual syllabus applies cleanly, and second sync reports changed=false
  sqlite.prepare("UPDATE exams SET syllabus = '', syllabus_outline = '', syllabus_hash = '' WHERE id = ?").run(exam.id);
  const syncApply = await syncOfficialSyllabusForMcp(d1, { examId: exam.id }, undefined, mockFetchV1);
  assert.equal(syncApply.changed, true);
  assert.equal(syncApply.applied, true);
  assert.equal(syncApply.syncStatus, "applied_unlinked");
  assert.doesNotMatch(syncApply.syllabus, /alert\(1\)/);
  assert.match(syncApply.syllabus, /Official SSC MTS Syllabus/);

  const sync2 = await syncOfficialSyllabusForMcp(d1, { examId: exam.id }, undefined, mockFetchV1);
  assert.equal(sync2.changed, false);
  assert.equal(sync2.previousHash, syncApply.newHash);
  assert.equal(sync2.newHash, syncApply.newHash);

  // Changed page with applyUpdate=false leaves D1 syllabusHash unchanged
  const htmlV2 = `<html><body><h1>Official SSC MTS Syllabus 2026</h1>
    <p>Added Section: Data Interpretation & Coding-Decoding fundamentals.</p></body></html>`;
  const mockFetchV2 = async () =>
    new Response(htmlV2, { status: 200, headers: { "Content-Type": "text/html" } });

  const drySync = await syncOfficialSyllabusForMcp(
    d1,
    { examId: exam.id, applyUpdate: false },
    undefined,
    mockFetchV2
  );
  assert.equal(drySync.changed, true);
  assert.equal(drySync.applied, false);
  assert.notEqual(drySync.newHash, syncApply.newHash);
  assert.equal(sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = ?").get(exam.id).syllabus_hash, syncApply.newHash);

  // Withdrawn official source (404/410) reports honest status and preserves active syllabus
  const mockNotFound = async () => new Response("Not Found", { status: 404 });
  const withdrawnSync = await syncOfficialSyllabusForMcp(d1, { examId: exam.id }, undefined, mockNotFound);
  assert.equal(withdrawnSync.changed, false);
  assert.equal(withdrawnSync.applied, false);
  assert.equal(withdrawnSync.requiresAdminReview, true);
  assert.equal(withdrawnSync.syncStatus, "source_withdrawn");
  assert.equal(withdrawnSync.httpStatus, 404);

  // Transient server HTTP error rejects cleanly
  const mockFail = async () => new Response("Server Error", { status: 500 });
  await assert.rejects(
    () => syncOfficialSyllabusForMcp(d1, { examId: exam.id }, undefined, mockFail),
    (err) => err?.code === "SYLLABUS_FETCH_FAILED"
  );

  // HTTP PUT /api/exams/:id updates & validates officialSyllabusUrl cleanly
  const adminApp = buildAuthenticatedRouteApp(d1, {
    uid: "own-1",
    email: "owner@eve.app",
    displayName: "Owner",
    isAdmin: true,
    emailVerified: true,
  });
  const badHttpUrlRes = await adminApp.request(`http://localhost/api/exams/${exam.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ officialSyllabusUrl: "http://127.0.0.1/secret" }),
  });
  assert.equal(badHttpUrlRes.status, 400);

  const okHttpUrlRes = await adminApp.request(`http://localhost/api/exams/${exam.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ officialSyllabusUrl: "https://ssc.gov.in/revised-2026.pdf" }),
  });
  assert.equal(okHttpUrlRes.status, 200);
  const okJson = await okHttpUrlRes.json();
  assert.equal(okJson.data.officialSyllabusUrl, "https://ssc.gov.in/revised-2026.pdf");

  const getExamRes = await adminApp.request(`http://localhost/api/exams/${exam.id}`);
  assert.equal(getExamRes.status, 200);
  const getExamJson = await getExamRes.json();
  assert.equal(getExamJson.data.officialSyllabusUrl, "https://ssc.gov.in/revised-2026.pdf");
});

test("eve_resolve_report dispatches deduplicated individual FCM pushes and stays non-fatal when FCM fails or is unconfigured", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite, {
    id: "exam-notify-1",
    exam_name: "SSC CGL Tier 1",
  });
  const now = Date.now();

  sqlite
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("q-notify-1", exam.id, "2 + 2 = ?", "3", "4", "5", "6", "A", "Wrong key initially.", "Maths");
  sqlite
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("q-notify-2", exam.id, "Capital of France?", "Paris", "Lyon", "Nice", "Lille", "A", "Paris.", "GK");

  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("stu-1", "s1@eve.app", "Student 1", now, now, "fcm-tok-s1", 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("stu-2", "s2@eve.app", "Student 2", now, now, "fcm-tok-s2", 0);
  sqlite
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, disabled)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .run("stu-3", "s3@eve.app", "Student 3", now, now, "fcm-tok-s3", 0);

  // Two reports from s1@eve.app and one from s2@eve.app on the same question
  sqlite
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'content')`
    )
    .run("rep-n-1", "q-notify-1", exam.id, exam.exam_name, "2 + 2 = ?", "Wrong Answer", "Should be B", "stu-1", "s1@eve.app", now);
  sqlite
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'dismissed', 'content')`
    )
    .run("rep-n-1b", "q-notify-1", exam.id, exam.exam_name, "2 + 2 = ?", "Wrong Answer", "Historical dismissed report", "stu-1", "s1@eve.app", now - 10);
  sqlite
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'content')`
    )
    .run("rep-n-1c", "q-notify-1", exam.id, exam.exam_name, "2 + 2 = ?", "Wrong Answer", "Option B is 4", "stu-2", "s2@eve.app", now + 2);

  sqlite
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'technical')`
    )
    .run("rep-n-2", "q-notify-2", exam.id, exam.exam_name, "Capital of France?", "Display glitch", "Font looked small", "stu-3", "s3@eve.app", now + 3);
  sqlite
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'technical')`
    )
    .run("rep-n-3", "q-notify-3", exam.id, exam.exam_name, "Capital of Italy?", "Other", "Opt-out test", "stu-4", "s4@eve.app", now + 4);

  // 1. Without FCM_SERVICE_ACCOUNT_JSON: dismiss still succeeds cleanly with 0 notifications
  const unconfiguredEnv = makeEnv(d1, { FCM_SERVICE_ACCOUNT_JSON: "" });
  const dismissUnconf = await callMcpTool(unconfiguredEnv, "eve_resolve_report", {
    reportId: "rep-n-3",
    action: "dismiss",
    reason: "Verified on device.",
  });
  assert.equal(dismissUnconf.isError, false);
  assert.equal(dismissUnconf.data.status, "dismissed");
  assert.equal(dismissUnconf.data.notificationsSent, 0);
  assert.equal(dismissUnconf.data.notifiedCount, 0);

  // 2. With FCM configured: fix_and_resolve notifies s1 & s2 once each (deduplicated!)
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const pem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const saJson = JSON.stringify({
    project_id: "eve-mcp-fcm",
    client_email: "fcm@eve-mcp-fcm.iam.gserviceaccount.com",
    private_key: pem,
  });
  const fcmEnv = makeEnv(d1, { FCM_SERVICE_ACCOUNT_JSON: saJson });

  const originalFetch = globalThis.fetch;
  const sentPayloads = [];
  let failFcm = false;
  resetFcmAccessTokenCacheForTests();
  globalThis.fetch = async (url, init) => {
    const u = String(url);
    if (u.includes("oauth2.googleapis.com/token")) {
      return new Response(JSON.stringify({ access_token: "mock-mcp-fcm-token", expires_in: 3600 }), { status: 200 });
    }
    if (u.includes("fcm.googleapis.com/v1/")) {
      if (failFcm) {
        return new Response("FCM down", { status: 500 });
      }
      sentPayloads.push(JSON.parse(String(init?.body || "{}")));
      return new Response(JSON.stringify({ name: "projects/eve-mcp-fcm/messages/99" }), { status: 200 });
    }
    return originalFetch(url, init);
  };

  try {
    const fixRes = await callMcpTool(fcmEnv, "eve_resolve_report", {
      reportId: "rep-n-1",
      action: "fix_and_resolve",
      correctAnswer: "B",
      explanation: "2 + 2 = 4 (Option B).",
      resolutionNote: "Answer key corrected to B.",
    });
    assert.equal(fixRes.isError, false);
    assert.equal(fixRes.data.resolvedReportsCount, 2);
    assert.equal(fixRes.data.notificationsSent, 2);
    assert.equal(fixRes.data.notifiedCount, 2);
    assert.deepEqual(sentPayloads.map((p) => p.message.token).sort(), ["fcm-tok-s1", "fcm-tok-s2"]);
    assert.equal(sentPayloads[0].message.notification.title, "Question Fixed • SSC CGL Tier 1");
    assert.match(sentPayloads[0].message.notification.body, /Answer key corrected to B/);

    // 3. notifyStudent: false skips push even when FCM is configured
    const beforeCount = sentPayloads.length;
    const dismissOptOut = await callMcpTool(fcmEnv, "eve_resolve_report", {
      reportId: "rep-n-2",
      action: "dismiss",
      reason: "Display verified.",
      notifyStudent: false,
    });
    assert.equal(dismissOptOut.isError, false);
    assert.equal(dismissOptOut.data.notificationsSent, 0);
    assert.equal(dismissOptOut.data.notifiedCount, 0);
    assert.equal(sentPayloads.length, beforeCount);

    // 4. Non-fatal when FCM HTTP fails on delete_question
    sqlite
      .prepare(
        `INSERT INTO question_reports (
          id, question_id, exam_id, exam_name, question_text, reason, comment,
          student_id, student_email, timestamp, status, report_type
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'content')`
      )
      .run("rep-n-del", "q-notify-2", exam.id, exam.exam_name, "Capital of France?", "Broken", "Delete", "stu-3", "s3@eve.app", now + 5);
    failFcm = true;
    const delRes = await callMcpTool(fcmEnv, "eve_resolve_report", {
      reportId: "rep-n-del",
      action: "delete_question",
      resolutionNote: "Removed outdated question.",
    });
    assert.equal(delRes.isError, false);
    assert.equal(delRes.data.status, "fixed");
    assert.equal(delRes.data.notificationsSent, 0);
    assert.equal(delRes.data.notifiedCount, 0);
  } finally {
    globalThis.fetch = originalFetch;
    resetFcmAccessTokenCacheForTests();
  }
});

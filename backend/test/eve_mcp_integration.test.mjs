import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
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

function makeBilingualQuestions(count = 2) {
  return Array.from({ length: count }, (_, idx) => {
    const n = idx + 1;
    return {
      questionText: `Which constitutional article covers topic ${n}?`,
      optionA: `Article ${10 + n}`,
      optionB: `Article ${20 + n}`,
      optionC: `Article ${30 + n}`,
      optionD: `Article ${40 + n}`,
      correctAnswer: "B",
      explanation: `Article ${20 + n} directly governs topic ${n} in the Indian Constitution.`,
      topic: "Indian Polity",
      questionTextHi: `कौन सा संवैधानिक अनुच्छेद विषय ${n} से संबंधित है?`,
      optionAHi: `अनुच्छेद ${10 + n}`,
      optionBHi: `अनुच्छेद ${20 + n}`,
      optionCHi: `अनुच्छेद ${30 + n}`,
      optionDHi: `अनुच्छेद ${40 + n}`,
      explanationHi: `अनुच्छेद ${20 + n} भारतीय संविधान में विषय ${n} से सीधे संबंधित है।`,
    };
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
  return app;
}

test("MCP auth: fails closed when unconfigured, rejects missing/wrong secret and DIAGNOSTIC_KEY, never leaks secret", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedExamAndAdmins(sqlite);

  // 1. Missing EVE_MCP_SECRET -> 503
  const unconfiguredEnv = makeEnv(d1, { EVE_MCP_SECRET: "" });
  const res503 = await mcpRpc(unconfiguredEnv, "tools/list");
  assert.equal(res503.status, 503);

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
    "eve_get_exam_generation_context",
    "eve_list_exams",
    "eve_upload_generated_test",
  ]);
  assert.ok(!JSON.stringify(toolsJson).includes(MCP_SECRET));
});

test("MCP context retrieval: eve_list_exams and eve_get_exam_generation_context read live D1 data", async () => {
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
    questions: makeBilingualQuestions(2),
  });
  assert.equal(uploadRes.isError, true);
  assert.equal(uploadRes.data.code, "PROMPT_FINGERPRINT_MISMATCH");

  const countRow = sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get();
  assert.equal(countRow.cnt, 0);
});

test("MCP upload: rejects count mismatch, duplicate options, invalid answers, missing explanations, duplicates, and missing bilingual fields", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  const env = makeEnv(d1);

  const { data: ctx } = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam.id });

  // 1. Question count mismatch
  const mismatch = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-mismatch-1",
    questions: makeBilingualQuestions(1),
  });
  assert.equal(mismatch.isError, true);
  assert.equal(mismatch.data.code, "QUESTION_COUNT_MISMATCH");

  // 2. Duplicate options
  const dupOpts = makeBilingualQuestions(2);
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
  const badAns = makeBilingualQuestions(2);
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
  const blankExp = makeBilingualQuestions(2);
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
  const dupQ = makeBilingualQuestions(2);
  dupQ[1].questionText = dupQ[0].questionText;
  const dupQRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-dupq-1",
    questions: dupQ,
  });
  assert.equal(dupQRes.isError, true);
  assert.equal(dupQRes.data.code, "INVALID_QUESTIONS");

  // 6. Missing bilingual Hindi fields when exam is bilingual
  const missingHi = makeBilingualQuestions(2);
  delete missingHi[1].explanationHi;
  const missingHiRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam.id,
    promptFingerprint: ctx.promptFingerprint,
    requestId: "req-missinghi-1",
    questions: missingHi,
  });
  assert.equal(missingHiRes.isError, true);
  assert.equal(missingHiRes.data.code, "INVALID_QUESTIONS");

  // Confirm zero rows written across all failed attempts
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 0);
});

test("MCP upload: creates draft test atomically, never calls external AI, preserves exam & question bank, supports idempotency", async () => {
  const { sqlite, d1 } = isolatedD1();
  const exam = seedExamAndAdmins(sqlite);
  // Seed one Question Bank row to prove Question Bank is untouched
  sqlite
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, explanation, topic)
       VALUES ('q-bank-1', ?, 'Existing bank Q', 'A1', 'B1', 'C1', 'D1', 'A', 'Exp', 'Polity')`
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
      questions: makeBilingualQuestions(2),
    });

    // Retry with identical requestId must return same testId without creating duplicate
    replayRes = await callMcpTool(env, "eve_upload_generated_test", {
      examId: exam.id,
      promptFingerprint: ctx.promptFingerprint,
      requestId: "req-success-001",
      title: "SSC CGL Tier 1 — Draft Mock 4",
      provider: "gemini-chat",
      model: "gemini-2.5-pro",
      questions: makeBilingualQuestions(2),
    });
  } finally {
    globalThis.fetch = originalFetch;
  }

  assert.equal(uploadRes.isError, false);
  assert.equal(uploadRes.data.status, "draft");
  assert.equal(uploadRes.data.reviewStatus, "pending");
  assert.equal(uploadRes.data.questionCount, 2);
  assert.equal(uploadRes.data.timeLimitMinutes, 60);
  assert.equal(uploadRes.data.provider, "gemini-chat");
  assert.equal(uploadRes.data.model, "gemini-2.5-pro");
  assert.equal(uploadRes.data.idempotentReplay, false);
  assert.ok(uploadRes.data.testId);

  assert.equal(replayRes.isError, false);
  assert.equal(replayRes.data.testId, uploadRes.data.testId);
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
  assert.equal(saved.time_limit_minutes, 60);
  assert.equal(saved.ai_provider, "gemini-chat");
  assert.equal(saved.ai_model, "gemini-2.5-pro");
  assert.equal(saved.prompt_used, exam.ai_prompt);
  assert.ok(saved.syllabus_used.includes(exam.syllabus));
  assert.equal(JSON.parse(saved.questions_json).length, 2);

  // Verify Question Bank untouched and Exam settings preserved
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM questions").get().cnt, 1);
  const examAfter = sqlite.prepare("SELECT * FROM exams WHERE id = ?").get(exam.id);
  assert.equal(examAfter.time_limit_minutes, 60);
  assert.equal(examAfter.question_count, 2);
  assert.equal(examAfter.ai_prompt, exam.ai_prompt);
  assert.equal(examAfter.test_number, "Test 4");

  // Reusing the same requestId for a different exam must conflict
  const exam2 = seedExamAndAdmins(sqlite, { id: "exam-other-2", exam_name: "RRB NTPC" });
  const ctx2 = await callMcpTool(env, "eve_get_exam_generation_context", { examId: exam2.id });
  const conflictRes = await callMcpTool(env, "eve_upload_generated_test", {
    examId: exam2.id,
    promptFingerprint: ctx2.data.promptFingerprint,
    requestId: "req-success-001",
    questions: makeBilingualQuestions(2),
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

test("MCP upload: database failure rolls back atomically with zero orphan rows", async () => {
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
    questions: makeBilingualQuestions(2),
  });
  assert.equal(failRes.isError, true);
  assert.equal(failRes.data.code, "DATABASE_ERROR");

  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generated_tests").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_jobs").get().cnt, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS cnt FROM generation_logs").get().cnt, 0);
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

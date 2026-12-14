// ============================================================================
// EVE Remote MCP Domain Service (Direct D1 Read & Draft Test Upload)
// ============================================================================

import {
  GeneratedQuestionItem,
  normalizeQuestionText,
  parseAndValidateQuestions,
} from "../ai/generator";
import { AuthUser, ExamRow, GeneratedTestRow } from "../types";
import { prepareAdminAuditLog, runBatch } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";

const VALID_AI_LANGUAGES = new Set(["english", "hindi", "bilingual"]);
const VALID_AI_DIFFICULTIES = new Set(["easy", "medium", "hard", "mixed", "adaptive"]);

const MCP_AUDIT_ACTOR: AuthUser = {
  uid: "mcp:gemini-chat",
  email: "mcp-system@eve.app",
  displayName: "EVE Remote MCP",
  isAdmin: true,
  emailVerified: true,
};

export type McpErrorCode =
  | "INVALID_INPUT"
  | "EXAM_NOT_FOUND"
  | "PROMPT_FINGERPRINT_MISMATCH"
  | "QUESTION_COUNT_MISMATCH"
  | "INVALID_QUESTIONS"
  | "IDEMPOTENCY_CONFLICT"
  | "DATABASE_ERROR";

export class McpDomainError extends Error {
  code: McpErrorCode;
  details?: Record<string, unknown>;

  constructor(code: McpErrorCode, message: string, details?: Record<string, unknown>) {
    super(message);
    this.name = "McpDomainError";
    this.code = code;
    this.details = details;
  }
}

export function normalizeMcpLanguage(raw: unknown): string {
  const value = String(raw ?? "bilingual").trim().toLowerCase();
  return VALID_AI_LANGUAGES.has(value) ? value : "bilingual";
}

export function normalizeMcpDifficulty(raw: unknown): string {
  const value = String(raw ?? "mixed").trim().toLowerCase();
  return VALID_AI_DIFFICULTIES.has(value) ? value : "mixed";
}

export function resolveEffectiveExamPrompt(exam: ExamRow): string {
  return String(exam.ai_prompt || exam.generation_prompt || exam.custom_prompt_notes || "").trim();
}

export function resolveEffectiveExamSyllabus(exam: ExamRow): string {
  const syllabus = String(exam.syllabus || "").trim();
  const outline = String(exam.syllabus_outline || "").trim();
  if (syllabus && outline) {
    return `${syllabus}\n\n${outline}`;
  }
  return syllabus || outline;
}

/**
 * Deterministic SHA-256 fingerprint of an exam's saved generation prompt and
 * test-shaping configuration. Changes immediately whenever the admin edits
 * prompt fields, syllabus, question count, duration, language, difficulty,
 * or negative marking in D1.
 */
export async function computePromptFingerprint(exam: ExamRow): Promise<string> {
  const canonicalPayload = JSON.stringify({
    examId: String(exam.id || ""),
    aiPrompt: String(exam.ai_prompt ?? "").trim(),
    generationPrompt: String(exam.generation_prompt ?? "").trim(),
    customPromptNotes: String(exam.custom_prompt_notes ?? "").trim(),
    syllabus: String(exam.syllabus ?? "").trim(),
    syllabusOutline: String(exam.syllabus_outline ?? "").trim(),
    questionCount: Number(exam.question_count || 0),
    timeLimitMinutes: Number(exam.time_limit_minutes || 0),
    aiLanguage: normalizeMcpLanguage(exam.ai_language),
    aiDifficulty: normalizeMcpDifficulty(exam.ai_difficulty),
    negativeMarkingText: String(exam.negative_marking_text ?? "0").trim(),
    negativeMarkingValue: Number(exam.negative_marking_value ?? 0),
  });
  const encoded = new TextEncoder().encode(canonicalPayload);
  const digest = await crypto.subtle.digest("SHA-256", encoded);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export interface McpExamListItem {
  id: string;
  examName: string;
  category: string;
  parentExamId: string;
  isFolder: boolean;
  questionCount: number;
  timeLimitMinutes: number;
  language: string;
  difficulty: string;
  testNumber: string;
  hasSavedPrompt: boolean;
}

export async function listExamsForMcp(
  db: D1Database,
  options: { category?: string; includeFolders?: boolean } = {}
): Promise<{ exams: McpExamListItem[]; total: number }> {
  const { results } = await db
    .prepare("SELECT * FROM exams ORDER BY display_order ASC, exam_name ASC")
    .all<ExamRow>();

  const rows = results || [];
  const parentIds = new Set<string>();
  for (const row of rows) {
    const pid = String(row.parent_exam_id || "").trim();
    if (pid) parentIds.add(pid);
  }

  const categoryFilter = String(options.category || "").trim().toLowerCase();
  const includeFolders = options.includeFolders !== false;

  const exams: McpExamListItem[] = [];
  for (const row of rows) {
    const isFolder = parentIds.has(row.id);
    if (!includeFolders && isFolder) continue;
    if (categoryFilter && String(row.category || "").trim().toLowerCase() !== categoryFilter) {
      continue;
    }
    exams.push({
      id: row.id,
      examName: row.exam_name,
      category: String(row.category || ""),
      parentExamId: String(row.parent_exam_id || ""),
      isFolder,
      questionCount: Number(row.question_count || 0),
      timeLimitMinutes: Number(row.time_limit_minutes || 0),
      language: normalizeMcpLanguage(row.ai_language),
      difficulty: normalizeMcpDifficulty(row.ai_difficulty),
      testNumber: String(row.test_number || "Test 1"),
      hasSavedPrompt: resolveEffectiveExamPrompt(row).length > 0,
    });
  }

  return { exams, total: exams.length };
}

export interface McpExamGenerationContext {
  examId: string;
  examName: string;
  category: string;
  parentExamId: string;
  generationPrompt: string;
  aiPrompt: string;
  savedGenerationPrompt: string;
  customPromptNotes: string;
  syllabus: string;
  syllabusOutline: string;
  questionCount: number;
  timeLimitMinutes: number;
  negativeMarkingText: string;
  negativeMarkingValue: number;
  language: string;
  difficulty: string;
  testNumber: string;
  promptFingerprint: string;
  workflowNotice: string;
}

export async function getExamGenerationContextForMcp(
  db: D1Database,
  examIdRaw: string
): Promise<McpExamGenerationContext> {
  const examId = String(examIdRaw || "").trim();
  if (!examId) {
    throw new McpDomainError("INVALID_INPUT", "examId is required");
  }

  const exam = await db
    .prepare("SELECT * FROM exams WHERE id = ?")
    .bind(examId)
    .first<ExamRow>();

  if (!exam) {
    throw new McpDomainError("EXAM_NOT_FOUND", `Exam '${examId}' not found`);
  }

  const promptFingerprint = await computePromptFingerprint(exam);
  const language = normalizeMcpLanguage(exam.ai_language);
  const difficulty = normalizeMcpDifficulty(exam.ai_difficulty);

  return {
    examId: exam.id,
    examName: exam.exam_name,
    category: String(exam.category || ""),
    parentExamId: String(exam.parent_exam_id || ""),
    generationPrompt: resolveEffectiveExamPrompt(exam),
    aiPrompt: String(exam.ai_prompt ?? "").trim(),
    savedGenerationPrompt: String(exam.generation_prompt ?? "").trim(),
    customPromptNotes: String(exam.custom_prompt_notes ?? "").trim(),
    syllabus: String(exam.syllabus ?? "").trim(),
    syllabusOutline: String(exam.syllabus_outline ?? "").trim(),
    questionCount: Number(exam.question_count || 0),
    timeLimitMinutes: Number(exam.time_limit_minutes || 0),
    negativeMarkingText: String(exam.negative_marking_text || "0"),
    negativeMarkingValue: Number(exam.negative_marking_value ?? 0),
    language,
    difficulty,
    testNumber: String(exam.test_number || "Test 1"),
    promptFingerprint,
    workflowNotice:
      "Use this live D1 context directly for generation and pass promptFingerprint unchanged to eve_upload_generated_test. Do not cache or reuse prompts across generations.",
  };
}

export interface McpUploadGeneratedTestInput {
  examId: string;
  promptFingerprint: string;
  requestId: string;
  title?: string;
  testNumber?: string;
  provider?: string;
  model?: string;
  questions: unknown[];
}

export interface McpUploadGeneratedTestResult {
  testId: string;
  examId: string;
  examName: string;
  title: string;
  testNumber: string;
  status: string;
  reviewStatus: string;
  questionCount: number;
  timeLimitMinutes: number;
  provider: string;
  model: string;
  jobId: string;
  idempotentReplay: boolean;
}

function validateQuestionsForMcpUpload(
  rawQuestions: unknown[],
  expectedCount: number,
  language: string
): GeneratedQuestionItem[] {
  if (!Array.isArray(rawQuestions)) {
    throw new McpDomainError("INVALID_QUESTIONS", "questions must be a JSON array");
  }

  if (rawQuestions.length !== expectedCount) {
    throw new McpDomainError(
      "QUESTION_COUNT_MISMATCH",
      `Expected exactly ${expectedCount} questions for this exam, but received ${rawQuestions.length}`,
      { expectedCount, receivedCount: rawQuestions.length }
    );
  }

  // Enforce explicit non-empty explanations BEFORE parseAndValidateQuestions()
  // can fill in a default fallback string.
  for (let i = 0; i < rawQuestions.length; i++) {
    const item = rawQuestions[i] as Record<string, unknown> | null;
    if (!item || typeof item !== "object" || Array.isArray(item)) {
      throw new McpDomainError("INVALID_QUESTIONS", `Question #${i + 1} must be an object`);
    }
    const rawExplanation = item.explanation;
    if (typeof rawExplanation !== "string" || !rawExplanation.trim()) {
      throw new McpDomainError(
        "INVALID_QUESTIONS",
        `Question #${i + 1} is missing a non-empty explanation`
      );
    }
  }

  let validated: GeneratedQuestionItem[];
  try {
    validated = parseAndValidateQuestions(JSON.stringify(rawQuestions));
  } catch (err: any) {
    throw new McpDomainError(
      "INVALID_QUESTIONS",
      err?.message || "Questions failed schema validation"
    );
  }

  if (validated.length !== expectedCount) {
    throw new McpDomainError(
      "QUESTION_COUNT_MISMATCH",
      `Expected exactly ${expectedCount} valid questions, but validated ${validated.length}`,
      { expectedCount, validatedCount: validated.length }
    );
  }

  const seenNormalizedStems = new Set<string>();
  const seenNormalizedHindiStems = new Set<string>();
  const requiresBilingual = language === "bilingual";

  for (let i = 0; i < validated.length; i++) {
    const q = validated[i];

    // Normalized duplicate detection (ignores punctuation/whitespace/case)
    const normStem = normalizeQuestionText(q.questionText);
    if (!normStem) {
      throw new McpDomainError("INVALID_QUESTIONS", `Question #${i + 1} has empty normalized text`);
    }
    if (seenNormalizedStems.has(normStem)) {
      throw new McpDomainError(
        "INVALID_QUESTIONS",
        `Question #${i + 1} is a duplicate of an earlier question`
      );
    }
    seenNormalizedStems.add(normStem);

    if (requiresBilingual) {
      const qHi = String(q.questionTextHi || "").trim();
      const optAHi = String(q.optionAHi || "").trim();
      const optBHi = String(q.optionBHi || "").trim();
      const optCHi = String(q.optionCHi || "").trim();
      const optDHi = String(q.optionDHi || "").trim();
      const expHi = String(q.explanationHi || "").trim();

      if (!qHi || !optAHi || !optBHi || !optCHi || !optDHi || !expHi) {
        throw new McpDomainError(
          "INVALID_QUESTIONS",
          `Question #${i + 1} is missing required bilingual Hindi fields (questionTextHi, optionAHi..optionDHi, explanationHi)`
        );
      }

      const uniqueHiOptions = new Set([
        optAHi.toLowerCase(),
        optBHi.toLowerCase(),
        optCHi.toLowerCase(),
        optDHi.toLowerCase(),
      ]);
      if (uniqueHiOptions.size < 4) {
        throw new McpDomainError(
          "INVALID_QUESTIONS",
          `Question #${i + 1} must have 4 distinct Hindi options`
        );
      }

      const normHiStem = qHi.toLowerCase().replace(/\s+/g, " ");
      if (seenNormalizedHindiStems.has(normHiStem)) {
        throw new McpDomainError(
          "INVALID_QUESTIONS",
          `Question #${i + 1} has a duplicate Hindi questionTextHi`
        );
      }
      seenNormalizedHindiStems.add(normHiStem);
    }
  }

  return validated;
}

async function resolveExistingIdempotentUpload(
  db: D1Database,
  idempotencyKey: string,
  examId: string
): Promise<McpUploadGeneratedTestResult | null> {
  const previous = await db
    .prepare("SELECT id, exam_id, status, test_id FROM generation_jobs WHERE request_key = ?")
    .bind(idempotencyKey)
    .first<{ id: string; exam_id: string; status: string; test_id: string | null }>();

  if (!previous) return null;

  if (previous.exam_id !== examId) {
    throw new McpDomainError(
      "IDEMPOTENCY_CONFLICT",
      "This requestId was already used for a different exam"
    );
  }

  if (previous.status === "success" && previous.test_id) {
    const existingTest = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ? AND exam_id = ?")
      .bind(previous.test_id, examId)
      .first<GeneratedTestRow>();

    if (!existingTest) {
      throw new McpDomainError(
        "IDEMPOTENCY_CONFLICT",
        "Previous upload record exists but the generated test row is missing"
      );
    }

    return {
      testId: existingTest.id,
      examId: existingTest.exam_id,
      examName: existingTest.exam_name,
      title: existingTest.title,
      testNumber: existingTest.test_number,
      status: existingTest.status,
      reviewStatus: String(existingTest.review_status || "pending"),
      questionCount: Number(existingTest.question_count || 0),
      timeLimitMinutes: Number(existingTest.time_limit_minutes || 0),
      provider: String(existingTest.ai_provider || ""),
      model: String(existingTest.ai_model || ""),
      jobId: previous.id,
      idempotentReplay: true,
    };
  }

  throw new McpDomainError(
    "IDEMPOTENCY_CONFLICT",
    "This requestId was already processed with a non-replayable state"
  );
}

export async function uploadGeneratedTestForMcp(
  db: D1Database,
  input: McpUploadGeneratedTestInput
): Promise<McpUploadGeneratedTestResult> {
  const examId = String(input.examId || "").trim();
  const promptFingerprint = String(input.promptFingerprint || "").trim().toLowerCase();
  const requestId = String(input.requestId || "").trim();

  if (!examId) {
    throw new McpDomainError("INVALID_INPUT", "examId is required");
  }
  if (!promptFingerprint || !/^[a-f0-9]{64}$/.test(promptFingerprint)) {
    throw new McpDomainError(
      "INVALID_INPUT",
      "promptFingerprint must be the 64-char hex fingerprint from eve_get_exam_generation_context"
    );
  }
  if (!requestId || requestId.length > 128) {
    throw new McpDomainError(
      "INVALID_INPUT",
      "requestId is required and must be 1 to 128 characters"
    );
  }

  const idempotencyKey = `mcp:${requestId}`;

  // 1. Idempotency check BEFORE any validation mutations or writes
  const replayed = await resolveExistingIdempotentUpload(db, idempotencyKey, examId);
  if (replayed) {
    return replayed;
  }

  // 2. Verify exam exists directly in D1
  const exam = await db
    .prepare("SELECT * FROM exams WHERE id = ?")
    .bind(examId)
    .first<ExamRow>();

  if (!exam) {
    throw new McpDomainError("EXAM_NOT_FOUND", `Exam '${examId}' not found`);
  }

  const expectedCount = Number(exam.question_count || 0);
  if (!Number.isInteger(expectedCount) || expectedCount < 1 || expectedCount > 200) {
    throw new McpDomainError(
      "INVALID_INPUT",
      `Exam '${exam.id}' has an invalid configured question_count (${exam.question_count})`
    );
  }

  // 3. Verify saved prompt fingerprint has not changed
  const currentFingerprint = await computePromptFingerprint(exam);
  if (currentFingerprint !== promptFingerprint) {
    throw new McpDomainError(
      "PROMPT_FINGERPRINT_MISMATCH",
      "The saved exam prompt or settings have changed since context was fetched. Call eve_get_exam_generation_context again and regenerate.",
      { examId: exam.id }
    );
  }

  // 4. Enforce exact question count, schema, distinct options, answers, explanations, bilingual & duplicates
  const language = normalizeMcpLanguage(exam.ai_language);
  const validatedQuestions = validateQuestionsForMcpUpload(
    input.questions,
    expectedCount,
    language
  );

  // 5. Persist atomically in generated_tests + generation_jobs + generation_logs + admin_audit_log
  //    Never calls Gemini API, never touches Question Bank (questions table),
  //    never mutates exam settings, always saves as status='draft' and review_status='pending'.
  const now = Date.now();
  const testId = crypto.randomUUID();
  const jobId = crypto.randomUUID();
  const storedTestNumber =
    String(input.testNumber || exam.test_number || "Test 1").trim().slice(0, 64) || "Test 1";
  const title =
    String(input.title || "").trim().slice(0, 200) || `${exam.exam_name} - ${storedTestNumber}`;
  const provider =
    String(input.provider || "gemini-chat-mcp").trim().slice(0, 64) || "gemini-chat-mcp";
  const model = String(input.model || "gemini-chat").trim().slice(0, 128) || "gemini-chat";
  const timeLimitMinutes = Math.max(1, Number(exam.time_limit_minutes || 30));
  const promptUsed = resolveEffectiveExamPrompt(exam);
  const syllabusUsed = resolveEffectiveExamSyllabus(exam);
  const status = "draft";
  const reviewStatus = "pending";

  const gtCols = await getTableColumns(db, "generated_tests");
  const insertCols = [
    "id",
    "exam_id",
    "exam_name",
    "test_number",
    "title",
    "generated_at",
    "status",
    "question_count",
    "syllabus_used",
    "prompt_used",
    "questions_json",
    ...(gtCols.has("ai_provider") ? ["ai_provider"] : []),
    ...(gtCols.has("ai_model") ? ["ai_model"] : []),
    ...(gtCols.has("test_kind") ? ["test_kind"] : []),
    ...(gtCols.has("cycle_tag") ? ["cycle_tag"] : []),
    ...(gtCols.has("review_status") ? ["review_status"] : []),
    ...(gtCols.has("review_note") ? ["review_note"] : []),
    ...(gtCols.has("time_limit_minutes") ? ["time_limit_minutes"] : []),
  ];
  const insertBinds: Array<string | number | null> = [
    testId,
    exam.id,
    exam.exam_name,
    storedTestNumber,
    title,
    now,
    status,
    validatedQuestions.length,
    syllabusUsed,
    promptUsed,
    JSON.stringify(validatedQuestions),
    ...(gtCols.has("ai_provider") ? [provider] : []),
    ...(gtCols.has("ai_model") ? [model] : []),
    ...(gtCols.has("test_kind") ? ["full"] : []),
    ...(gtCols.has("cycle_tag") ? ["mcp_upload"] : []),
    ...(gtCols.has("review_status") ? [reviewStatus] : []),
    ...(gtCols.has("review_note") ? [""] : []),
    ...(gtCols.has("time_limit_minutes") ? [timeLimitMinutes] : []),
  ];

  const jobStmt = db
    .prepare(
      `INSERT INTO generation_jobs
       (id, exam_id, exam_name, source, requested_count, generated_count, failed_count, status, started_at, completed_at, error_category, retryable, test_id, request_key)
       VALUES (?, ?, ?, 'mcp', ?, ?, 0, 'success', ?, ?, '', 0, ?, ?)`
    )
    .bind(
      jobId,
      exam.id,
      exam.exam_name,
      expectedCount,
      validatedQuestions.length,
      now,
      now,
      testId,
      idempotencyKey
    );

  const testStmt = db
    .prepare(
      `INSERT INTO generated_tests (${insertCols.join(", ")})
       VALUES (${insertCols.map(() => "?").join(", ")})`
    )
    .bind(...insertBinds);

  const logStmt = db
    .prepare(
      `INSERT INTO generation_logs (id, exam_id, exam_name, status, message, timestamp)
       VALUES (?, ?, ?, 'success', ?, ?)`
    )
    .bind(
      jobId,
      exam.id,
      exam.exam_name,
      `Uploaded ${validatedQuestions.length}/${expectedCount} draft questions via MCP (${provider}:${model})`,
      now
    );

  const audit = prepareAdminAuditLog(db, MCP_AUDIT_ACTOR, {
    actionType: "GENERATED_TEST_MCP_UPLOADED",
    description: `Uploaded draft generated test '${title}' (${validatedQuestions.length} Qs) for exam '${exam.exam_name}' via MCP (${provider}:${model})`,
    targetType: "generated_test",
    targetId: testId,
    metadata: {
      examId: exam.id,
      examName: exam.exam_name,
      testId,
      jobId,
      requestId,
      testNumber: storedTestNumber,
      title,
      questionCount: validatedQuestions.length,
      timeLimitMinutes,
      provider,
      model,
      status,
      reviewStatus,
      promptFingerprint,
    },
    source: "server",
  });

  const statements = [jobStmt, testStmt, logStmt, audit.stmt];

  try {
    const results = await runBatch(db, statements);
    if (
      !Array.isArray(results) ||
      results.length !== statements.length ||
      results.some((r) => r?.success === false || Number(r?.meta?.changes ?? 0) !== 1)
    ) {
      throw new McpDomainError(
        "DATABASE_ERROR",
        "Generated test upload was not fully committed to D1"
      );
    }
  } catch (err: any) {
    if (err instanceof McpDomainError) throw err;
    const msg = String(err?.message || "");
    if (/UNIQUE constraint failed/i.test(msg)) {
      const racedReplay = await resolveExistingIdempotentUpload(db, idempotencyKey, examId);
      if (racedReplay) return racedReplay;
    }
    throw new McpDomainError(
      "DATABASE_ERROR",
      "Failed to persist generated test to D1"
    );
  }

  return {
    testId,
    examId: exam.id,
    examName: exam.exam_name,
    title,
    testNumber: storedTestNumber,
    status,
    reviewStatus,
    questionCount: validatedQuestions.length,
    timeLimitMinutes,
    provider,
    model,
    jobId,
    idempotentReplay: false,
  };
}

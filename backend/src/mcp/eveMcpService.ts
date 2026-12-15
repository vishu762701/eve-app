// ============================================================================
// EVE Remote MCP Domain Service (Direct D1 Read & Draft Test Upload)
// ============================================================================

import {
  GeneratedQuestionItem,
  hashQuestionText,
  incrementTestNumber,
  normalizeQuestionText,
  parseAndValidateQuestions,
} from "../util/questionValidation";
import { classifyQuestionMatch, ExistingQuestionDedupeEntry } from "../ai/dedupe";
import { loadExistingExamQuestionContext } from "../services/questionBank";
import { AuthUser, ExamRow, GeneratedTestRow } from "../types";
import { prepareAdminAuditLog, runBatch } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";

const VALID_AI_LANGUAGES = new Set(["english", "hindi", "bilingual"]);
const VALID_AI_DIFFICULTIES = new Set(["easy", "medium", "hard", "mixed", "adaptive"]);
const MCP_UPLOAD_LOCK_TTL_MS = 30_000;
const MCP_LEASE_RETRY_DELAYS_MS = [25, 50, 100];
const HISTORICAL_DUPLICATE_THRESHOLD = 0.72;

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
  | "MISSING_SAVED_PROMPT"
  | "PROMPT_FINGERPRINT_MISMATCH"
  | "QUESTION_COUNT_MISMATCH"
  | "INVALID_QUESTIONS"
  | "IDEMPOTENCY_CONFLICT"
  | "CONCURRENT_UPLOAD_CONFLICT"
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

/**
 * Resolves the canonical saved generation prompt from D1 exam prompt fields.
 * Intentionally does NOT fall back to custom_prompt_notes so an exam without
 * an explicit saved ai_prompt or generation_prompt is never silently accepted.
 */
export function resolveSavedExamPrompt(exam: ExamRow): string {
  return String(exam.ai_prompt || exam.generation_prompt || "").trim();
}

export function resolveEffectiveExamPrompt(exam: ExamRow): string {
  return resolveSavedExamPrompt(exam);
}

export function resolveEffectiveExamSyllabus(exam: ExamRow): string {
  const syllabus = String(exam.syllabus || "").trim();
  const outline = String(exam.syllabus_outline || "").trim();
  if (syllabus && outline) {
    return `${syllabus}\n\n${outline}`;
  }
  return syllabus || outline;
}

function normalizeStoredTestNumber(raw: unknown): string {
  const value = String(raw ?? "").trim();
  return value || "Test 1";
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
      testNumber: normalizeStoredTestNumber(row.test_number),
      hasSavedPrompt: resolveSavedExamPrompt(row).length > 0,
    });
  }

  return { exams, total: exams.length };
}

export interface McpExamGenerationContext {
  examId: string;
  examName: string;
  category: string;
  parentExamId: string;
  hasSavedPrompt: boolean;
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
  const savedPrompt = resolveSavedExamPrompt(exam);
  const hasSavedPrompt = savedPrompt.length > 0;

  return {
    examId: exam.id,
    examName: exam.exam_name,
    category: String(exam.category || ""),
    parentExamId: String(exam.parent_exam_id || ""),
    hasSavedPrompt,
    generationPrompt: savedPrompt,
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
    testNumber: normalizeStoredTestNumber(exam.test_number),
    promptFingerprint,
    workflowNotice: hasSavedPrompt
      ? "Use this live D1 context directly for generation and pass promptFingerprint unchanged to eve_upload_generated_test. The server assigns and advances testNumber from D1 automatically. Do not cache or reuse prompts across generations."
      : "This exam does not have a saved generation prompt in EVE (hasSavedPrompt=false). Do not generate or upload a test until an exam administrator saves a generation prompt.",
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
  nextTestNumber: string;
  status: string;
  reviewStatus: string;
  questionCount: number;
  timeLimitMinutes: number;
  provider: string;
  model: string;
  jobId: string;
  idempotentReplay: boolean;
}

interface ExistingExamQuestionsForDedupe {
  normalized: Set<string>;
  hashes: Set<string>;
  dedupeEntries: ExistingQuestionDedupeEntry[];
  bankEntryIds: Set<string>;
}

async function validateQuestionsForMcpUpload(
  rawQuestions: unknown[],
  expectedCount: number,
  language: string,
  existingContext: ExistingExamQuestionsForDedupe
): Promise<GeneratedQuestionItem[]> {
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

  // Enforce explicit non-empty explanations and actionable in-test exact duplicate
  // errors BEFORE parseAndValidateQuestions() can apply fallbacks or throw generic errors.
  const preSeenStems = new Map<string, number>();
  for (let i = 0; i < rawQuestions.length; i++) {
    const item = rawQuestions[i] as Record<string, unknown> | null;
    const qNum = i + 1;
    if (!item || typeof item !== "object" || Array.isArray(item)) {
      throw new McpDomainError("INVALID_QUESTIONS", `Question #${qNum} must be an object`, {
        questionNumber: qNum,
      });
    }
    const rawExplanation = item.explanation;
    if (typeof rawExplanation !== "string" || !rawExplanation.trim()) {
      throw new McpDomainError(
        "INVALID_QUESTIONS",
        `Question #${qNum} is missing a non-empty explanation`,
        { questionNumber: qNum }
      );
    }
    const rawText = typeof item.questionText === "string" ? item.questionText : "";
    const normPre = normalizeQuestionText(rawText);
    if (normPre && preSeenStems.has(normPre)) {
      const earlierNum = preSeenStems.get(normPre)!;
      throw new McpDomainError(
        "INVALID_QUESTIONS",
        `Question #${qNum} is an exact duplicate of earlier Question #${earlierNum} in this upload. Replace Question #${qNum} with a fresh question and retry.`,
        {
          questionNumber: qNum,
          duplicateSource: "incoming_test",
          similarityScore: 1,
        }
      );
    }
    if (normPre) {
      preSeenStems.set(normPre, qNum);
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

  const runningNormalized = new Set<string>(existingContext.normalized);
  const runningHashes = new Set<string>(existingContext.hashes);
  const runningEntries: ExistingQuestionDedupeEntry[] = [...existingContext.dedupeEntries];
  const incomingIndexById = new Map<string, number>();
  const seenNormalizedHindiStems = new Set<string>();
  const requiresBilingual = language === "bilingual";
  const annotatedQuestions: GeneratedQuestionItem[] = [];

  for (let i = 0; i < validated.length; i++) {
    const q = validated[i];
    const qNum = i + 1;

    const normStem = normalizeQuestionText(q.questionText);
    if (!normStem) {
      throw new McpDomainError("INVALID_QUESTIONS", `Question #${qNum} has empty normalized text`, {
        questionNumber: qNum,
      });
    }

    const stemHash = await hashQuestionText(q.questionText);
    const match = classifyQuestionMatch(
      q.questionText,
      q.topic || "",
      runningEntries,
      HISTORICAL_DUPLICATE_THRESHOLD
    );
    const isExactDuplicate = runningNormalized.has(normStem) || runningHashes.has(stemHash);

    if (isExactDuplicate || match.isDuplicate) {
      let duplicateSource: "incoming_test" | "question_bank" | "recent_generated_test" =
        "recent_generated_test";
      let sourceLabel = "a question in one of the recent generated tests for this exam";

      if (match.bestMatchId && incomingIndexById.has(match.bestMatchId)) {
        const earlierNum = incomingIndexById.get(match.bestMatchId)!;
        duplicateSource = "incoming_test";
        sourceLabel = `earlier Question #${earlierNum} in this upload`;
      } else if (match.bestMatchId && existingContext.bankEntryIds.has(match.bestMatchId)) {
        duplicateSource = "question_bank";
        sourceLabel = "an existing Question Bank question for this exam";
      }

      const similarityPct = Math.round((isExactDuplicate ? 1 : match.similarityScore) * 100);
      const duplicateKind = isExactDuplicate
        ? "an exact duplicate"
        : `a near-duplicate (${similarityPct}% similar)`;

      throw new McpDomainError(
        "INVALID_QUESTIONS",
        `Question #${qNum} is ${duplicateKind} of ${sourceLabel}. Replace Question #${qNum} with a fresh question and retry.`,
        {
          questionNumber: qNum,
          duplicateSource,
          similarityScore: isExactDuplicate ? 1 : match.similarityScore,
          ...(match.bestMatchId ? { matchedId: match.bestMatchId } : {}),
        }
      );
    }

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
          `Question #${qNum} is missing required bilingual Hindi fields (questionTextHi, optionAHi..optionDHi, explanationHi)`,
          { questionNumber: qNum }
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
          `Question #${qNum} must have 4 distinct Hindi options`,
          { questionNumber: qNum }
        );
      }

      const normHiStem = qHi.toLowerCase().replace(/\s+/g, " ");
      if (seenNormalizedHindiStems.has(normHiStem)) {
        throw new McpDomainError(
          "INVALID_QUESTIONS",
          `Question #${qNum} has a duplicate Hindi questionTextHi`,
          { questionNumber: qNum, duplicateSource: "incoming_test" }
        );
      }
      seenNormalizedHindiStems.add(normHiStem);
    }

    const incomingId = `incoming_${i}`;
    incomingIndexById.set(incomingId, qNum);
    runningNormalized.add(normStem);
    runningHashes.add(stemHash);
    runningEntries.push({
      id: incomingId,
      questionText: q.questionText,
      topic: q.topic || "",
      fingerprint: match.fingerprint,
      conceptKey: match.conceptKey,
    });

    annotatedQuestions.push({
      ...q,
      questionFingerprint: match.fingerprint,
      conceptKey: match.conceptKey,
      depthLevel: match.depthLevel,
      similarityScore: match.similarityScore,
    });
  }

  return annotatedQuestions;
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

    const testNumber = normalizeStoredTestNumber(existingTest.test_number);
    return {
      testId: existingTest.id,
      examId: existingTest.exam_id,
      examName: existingTest.exam_name,
      title: existingTest.title,
      testNumber,
      nextTestNumber: incrementTestNumber(testNumber),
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

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function generateLeaseToken(now: number): number {
  const rand = new Uint16Array(1);
  crypto.getRandomValues(rand);
  const jitter = (rand[0] % 997) + 1;
  return now + MCP_UPLOAD_LOCK_TTL_MS + jitter;
}

async function acquireExamUploadLease(
  db: D1Database,
  examId: string,
  idempotencyKey: string
): Promise<{ lockUntil: number; replayed?: McpUploadGeneratedTestResult }> {
  const maxAttempts = MCP_LEASE_RETRY_DELAYS_MS.length + 1;
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    const replayed = await resolveExistingIdempotentUpload(db, idempotencyKey, examId);
    if (replayed) {
      return { lockUntil: 0, replayed };
    }

    const now = Date.now();
    const lockUntil = generateLeaseToken(now);
    const lease = await db
      .prepare(
        `UPDATE exams
         SET generating_lock_until = ?
         WHERE id = ? AND (generating_lock_until IS NULL OR generating_lock_until <= ?)`
      )
      .bind(lockUntil, examId, now)
      .run();

    if (Number(lease?.meta?.changes ?? 0) === 1) {
      return { lockUntil };
    }

    if (attempt < MCP_LEASE_RETRY_DELAYS_MS.length) {
      await sleep(MCP_LEASE_RETRY_DELAYS_MS[attempt]);
    }
  }

  throw new McpDomainError(
    "CONCURRENT_UPLOAD_CONFLICT",
    "Another generation or MCP upload is currently in progress for this exam. Retry shortly.",
    { examId }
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

  // 1. Fast-path idempotency check BEFORE acquiring lease
  const initialReplay = await resolveExistingIdempotentUpload(db, idempotencyKey, examId);
  if (initialReplay) {
    return initialReplay;
  }

  // 2. Verify exam exists before attempting lease acquisition
  const examExists = await db
    .prepare("SELECT id FROM exams WHERE id = ?")
    .bind(examId)
    .first<{ id: string }>();
  if (!examExists) {
    throw new McpDomainError("EXAM_NOT_FOUND", `Exam '${examId}' not found`);
  }

  // 3. Acquire serialized exam lease so concurrent uploads cannot assign duplicate test numbers
  const leaseResult = await acquireExamUploadLease(db, examId, idempotencyKey);
  if (leaseResult.replayed) {
    return leaseResult.replayed;
  }
  const lockUntil = leaseResult.lockUntil;
  let leaseHeld = true;

  try {
    // Re-check idempotency once inside the serialized lease
    const lockedReplay = await resolveExistingIdempotentUpload(db, idempotencyKey, examId);
    if (lockedReplay) {
      return lockedReplay;
    }

    // Read fresh exam row under the lease so test_number and saved prompt are canonical
    const exam = await db
      .prepare("SELECT * FROM exams WHERE id = ?")
      .bind(examId)
      .first<ExamRow>();
    if (!exam) {
      throw new McpDomainError("EXAM_NOT_FOUND", `Exam '${examId}' not found`);
    }

    // 4. Require a non-empty saved generation prompt in D1
    const promptUsed = resolveSavedExamPrompt(exam);
    if (!promptUsed) {
      throw new McpDomainError(
        "MISSING_SAVED_PROMPT",
        "This exam does not have a saved generation prompt in EVE. Save a generation prompt for the exam before uploading a test.",
        { examId: exam.id, hasSavedPrompt: false }
      );
    }

    const expectedCount = Number(exam.question_count || 0);
    if (!Number.isInteger(expectedCount) || expectedCount < 1 || expectedCount > 200) {
      throw new McpDomainError(
        "INVALID_INPUT",
        `Exam '${exam.id}' has an invalid configured question_count (${exam.question_count})`
      );
    }

    // 5. Verify saved prompt fingerprint has not changed
    const currentFingerprint = await computePromptFingerprint(exam);
    if (currentFingerprint !== promptFingerprint) {
      throw new McpDomainError(
        "PROMPT_FINGERPRINT_MISMATCH",
        "The saved exam prompt or settings have changed since context was fetched. Call eve_get_exam_generation_context again and regenerate.",
        { examId: exam.id }
      );
    }

    // 6. Load Question Bank + most recent 10 generated tests for historical deduplication
    const existingQuestionContext = await loadExistingExamQuestionContext(db, exam.id, true);

    // 7. Enforce exact count, schema, distinct options, answers, explanations, bilingual & historical/in-test dedupe
    const language = normalizeMcpLanguage(exam.ai_language);
    const validatedQuestions = await validateQuestionsForMcpUpload(
      input.questions,
      expectedCount,
      language,
      existingQuestionContext
    );

    // 8. Derive canonical test_number & nextTestNumber from D1 (never trust stale client testNumber)
    const now = Date.now();
    const testId = crypto.randomUUID();
    const jobId = crypto.randomUUID();
    const storedTestNumber = normalizeStoredTestNumber(exam.test_number);
    const nextTestNumber = incrementTestNumber(storedTestNumber);
    const title =
      String(input.title || "").trim().slice(0, 200) || `${exam.exam_name} - ${storedTestNumber}`;
    const provider =
      String(input.provider || "gemini-chat-mcp").trim().slice(0, 64) || "gemini-chat-mcp";
    const model = String(input.model || "gemini-chat").trim().slice(0, 128) || "gemini-chat";
    const timeLimitMinutes = Math.max(1, Number(exam.time_limit_minutes || 30));
    const syllabusUsed = resolveEffectiveExamSyllabus(exam);
    const status = "draft";
    const reviewStatus = "pending";

    const [gtCols, examCols] = await Promise.all([
      getTableColumns(db, "generated_tests"),
      getTableColumns(db, "exams"),
    ]);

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

    const examSetClauses: string[] = [
      "generating_lock_until = 0",
      "test_number = ?",
      "last_generation_status = 'success'",
      "last_generation_error = ''",
      "last_generation_time = ?",
    ];
    const examSetBinds: Array<string | number> = [nextTestNumber, now];
    if (examCols.has("last_manual_generated_at")) {
      examSetClauses.push("last_manual_generated_at = ?");
      examSetBinds.push(now);
    }

    // 9. Persist atomically with lease + test_number guards across all 5 statements.
    //    Never calls Gemini API, never touches Question Bank (questions table),
    //    always saves as status='draft' and review_status='pending'.
    const jobStmt = db
      .prepare(
        `INSERT INTO generation_jobs
         (id, exam_id, exam_name, source, requested_count, generated_count, failed_count, status, started_at, completed_at, error_category, retryable, test_id, request_key)
         SELECT ?, ?, ?, 'mcp', ?, ?, 0, 'success', ?, ?, '', 0, ?, ?
         WHERE EXISTS (
           SELECT 1 FROM exams
           WHERE id = ?
             AND generating_lock_until = ?
             AND COALESCE(NULLIF(TRIM(test_number), ''), 'Test 1') = ?
         )`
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
        idempotencyKey,
        exam.id,
        lockUntil,
        storedTestNumber
      );

    const testStmt = db
      .prepare(
        `INSERT INTO generated_tests (${insertCols.join(", ")})
         SELECT ${insertCols.map(() => "?").join(", ")}
         WHERE EXISTS (
           SELECT 1 FROM exams
           WHERE id = ?
             AND generating_lock_until = ?
             AND COALESCE(NULLIF(TRIM(test_number), ''), 'Test 1') = ?
         )
           AND EXISTS (
             SELECT 1 FROM generation_jobs
             WHERE id = ? AND exam_id = ? AND status = 'success'
           )`
      )
      .bind(
        ...insertBinds,
        exam.id,
        lockUntil,
        storedTestNumber,
        jobId,
        exam.id
      );

    const examUpdateStmt = db
      .prepare(
        `UPDATE exams
         SET ${examSetClauses.join(", ")}
         WHERE id = ?
           AND generating_lock_until = ?
           AND COALESCE(NULLIF(TRIM(test_number), ''), 'Test 1') = ?
           AND EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)`
      )
      .bind(...examSetBinds, exam.id, lockUntil, storedTestNumber, testId, exam.id);

    const logStmt = db
      .prepare(
        `INSERT INTO generation_logs (id, exam_id, exam_name, status, message, timestamp)
         SELECT ?, ?, ?, 'success', ?, ?
         WHERE EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)
           AND EXISTS (SELECT 1 FROM generation_jobs WHERE id = ? AND status = 'success' AND test_id = ?)`
      )
      .bind(
        jobId,
        exam.id,
        exam.exam_name,
        `Uploaded ${validatedQuestions.length}/${expectedCount} draft questions (${storedTestNumber}) via MCP (${provider}:${model})`,
        now,
        testId,
        exam.id,
        jobId,
        testId
      );

    const audit = prepareAdminAuditLog(db, MCP_AUDIT_ACTOR, {
      actionType: "GENERATED_TEST_MCP_UPLOADED",
      description: `Uploaded draft generated test '${title}' (${storedTestNumber}, ${validatedQuestions.length} Qs) for exam '${exam.exam_name}' via MCP (${provider}:${model})`,
      targetType: "generated_test",
      targetId: testId,
      metadata: {
        examId: exam.id,
        examName: exam.exam_name,
        testId,
        jobId,
        requestId,
        testNumber: storedTestNumber,
        nextTestNumber,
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
      condition: {
        sql: `EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)
              AND EXISTS (SELECT 1 FROM generation_jobs WHERE id = ? AND status = 'success' AND test_id = ?)`,
        bindings: [testId, exam.id, jobId, testId],
      },
    });

    const statements = [jobStmt, testStmt, examUpdateStmt, logStmt, audit.stmt];

    try {
      const results = await runBatch(db, statements);
      if (
        !Array.isArray(results) ||
        results.length !== statements.length ||
        results.some((r) => r?.success === false || Number(r?.meta?.changes ?? 0) !== 1)
      ) {
        throw new McpDomainError(
          "CONCURRENT_UPLOAD_CONFLICT",
          "Generated test upload could not be committed atomically due to a concurrent exam state change."
        );
      }
      leaseHeld = false;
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
      nextTestNumber,
      status,
      reviewStatus,
      questionCount: validatedQuestions.length,
      timeLimitMinutes,
      provider,
      model,
      jobId,
      idempotentReplay: false,
    };
  } finally {
    if (leaseHeld) {
      try {
        await db
          .prepare("UPDATE exams SET generating_lock_until = 0 WHERE id = ? AND generating_lock_until = ?")
          .bind(examId, lockUntil)
          .run();
      } catch {
        // Lease expires automatically after MCP_UPLOAD_LOCK_TTL_MS if DB is temporarily unavailable.
      }
    }
  }
}

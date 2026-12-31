// ============================================================================
// Strict Bulk Question Import Service (Shared by /api/questions/batch and Mini App)
// Enforces explicit field allowlist, strict A-D canonical answers, bilingual Hindi
// and PYQ validation, single authoritative non-deleted target exam per batch,
// D1 bind byte cap, durable chunk idempotency receipts, and single atomic db.batch().
// Does NOT modify global AI/MCP/webhook validator (backend/src/util/questionValidation.ts).
// ============================================================================

import { Context } from "hono";
import { AuthUser, Env } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";

export const MAX_IMPORT_CHUNK_QUESTIONS = 300;
export const MAX_IMPORT_SQL_BIND_BYTES = 1_500_000;
export const MAX_IMPORT_RAW_BODY_BYTES = 2 * 1024 * 1024; // 2 MiB
export const MAX_IMPORT_ERRORS = 50;
export const MAX_CHUNK_INDEX = 10_000;

export const MAX_QUESTION_LEN = 2000;
export const MAX_OPTION_LEN = 500;
export const MAX_EXPLANATION_LEN = 3000;
export const MAX_TOPIC_LEN = 120;
export const MAX_PYQ_PAPER_LEN = 200;
export const MAX_ID_LEN = 128;
export const MIN_PYQ_YEAR = 1950;
export const MAX_PYQ_YEAR = 2035;

const SAFE_BATCH_ID_REGEX = /^[A-Za-z0-9._:-]+$/;
const CONTROL_CHAR_REGEX = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/;

const ANSWER_ALIAS_KEYS = [
  "answer",
  "correct_answer",
  "correctOption",
  "correct_option",
  "ans",
] as const;

const UNSUPPORTED_SCORING_KEYS = [
  "marks",
  "positiveMarks",
  "positive_marks",
  "negativeMarks",
  "negative_marks",
  "negativeMarking",
  "negative_marking",
  "negativeMarkingValue",
  "negative_marking_value",
  "negativeMarkingText",
  "negative_marking_text",
  "scoring",
  "scoringOverride",
  "scoring_override",
  "scoreOverride",
  "score_override",
  "omrFifthOptionEnabled",
  "omr_fifth_option_enabled",
  "optionEBonus",
  "option_e_bonus",
  "penalty",
] as const;

export interface ImportRowError {
  row: number;
  field: string;
  reason: string;
}

export interface NormalizedImportQuestion {
  explicitId: string | null;
  examId: string;
  questionText: string;
  optionA: string;
  optionB: string;
  optionC: string;
  optionD: string;
  correctAnswer: "A" | "B" | "C" | "D";
  explanation: string;
  topic: string;
  topicId: string;
  isPyq: 0 | 1;
  pyqYear: number;
  pyqPaper: string;
  questionTextHi: string;
  optionAHi: string;
  optionBHi: string;
  optionCHi: string;
  optionDHi: string;
  explanationHi: string;
}

export interface BulkImportValidationSuccess {
  ok: true;
  examId: string;
  questions: NormalizedImportQuestion[];
}

export interface BulkImportValidationFailure {
  ok: false;
  code: string;
  error: string;
  invalidCount: number;
  errors: ImportRowError[];
}

export interface BulkQuestionImportOptions {
  authoritativeExamId?: string;
  allowBareArray?: boolean;
  source: "api_batch" | "telegram_miniapp";
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

function isBulkImportPath(path: string): boolean {
  return (
    path === "/api/questions/batch" ||
    /^\/api\/telegram\/miniapp\/exams\/[^/]+\/questions\/import$/.test(path)
  );
}

export function isBulkQuestionImportPath(path: string): boolean {
  return isBulkImportPath(path);
}

function pushError(errors: ImportRowError[], counter: { count: number }, row: number, field: string, reason: string): void {
  counter.count++;
  if (errors.length < MAX_IMPORT_ERRORS) {
    errors.push({ row, field, reason });
  }
}

function validateOptionalText(
  raw: unknown,
  field: string,
  maxLen: number,
  row: number,
  errors: ImportRowError[],
  counter: { count: number }
): string {
  if (raw === undefined || raw === null) return "";
  if (typeof raw !== "string") {
    pushError(errors, counter, row, field, `${field} must be a string`);
    return "";
  }
  const trimmed = raw.trim();
  if (trimmed.length > maxLen) {
    pushError(errors, counter, row, field, `${field} cannot exceed ${maxLen} characters`);
    return "";
  }
  if (CONTROL_CHAR_REGEX.test(trimmed)) {
    pushError(errors, counter, row, field, `${field} contains invalid control characters`);
    return "";
  }
  return trimmed;
}

function validateRequiredText(
  raw: unknown,
  field: string,
  maxLen: number,
  row: number,
  errors: ImportRowError[],
  counter: { count: number }
): string {
  if (typeof raw !== "string") {
    pushError(errors, counter, row, field, `${field} is required and must be a string`);
    return "";
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    pushError(errors, counter, row, field, `${field} is required`);
    return "";
  }
  if (trimmed.length > maxLen) {
    pushError(errors, counter, row, field, `${field} cannot exceed ${maxLen} characters`);
    return "";
  }
  if (CONTROL_CHAR_REGEX.test(trimmed)) {
    pushError(errors, counter, row, field, `${field} contains invalid control characters`);
    return "";
  }
  return trimmed;
}

function isCanonicalAnswer(value: string): value is "A" | "B" | "C" | "D" {
  return value === "A" || value === "B" || value === "C" || value === "D";
}

function normalizeStemForChunkDedupe(text: string): string {
  return text.trim().toLowerCase().replace(/\s+/g, " ");
}

/**
 * Computes canonical SHA-256 hex digest over normalized persisted fields.
 * Independent of input JSON key ordering; excludes server-generated UUIDs;
 * includes explicit legacy client IDs and examId.
 */
export async function computeCanonicalImportPayloadHash(
  examId: string,
  questions: NormalizedImportQuestion[]
): Promise<string> {
  const canonicalRows = questions.map((q) => [
    q.explicitId,
    examId,
    q.questionText,
    q.optionA,
    q.optionB,
    q.optionC,
    q.optionD,
    q.correctAnswer,
    q.explanation,
    q.topic,
    q.topicId,
    q.isPyq,
    q.pyqYear,
    q.pyqPaper,
    q.questionTextHi,
    q.optionAHi,
    q.optionBHi,
    q.optionCHi,
    q.optionDHi,
    q.explanationHi,
  ]);
  const payload = JSON.stringify([examId, canonicalRows]);
  const bytes = new TextEncoder().encode(payload);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Reads a Request body while enforcing a hard UTF-8 byte cap before full allocation.
 */
export async function readBoundedJsonBody(
  request: Request,
  maxBytes: number = MAX_IMPORT_RAW_BODY_BYTES
): Promise<
  | { ok: true; value: unknown }
  | { ok: false; status: 400 | 413; code: string; error: string }
> {
  const clHeader = request.headers.get("content-length");
  if (clHeader !== null && clHeader.trim() !== "") {
    const parsedLen = Number(clHeader.trim());
    if (Number.isFinite(parsedLen) && parsedLen > maxBytes) {
      return {
        ok: false,
        status: 413,
        code: "PAYLOAD_TOO_LARGE",
        error: `Request body exceeds the ${maxBytes}-byte limit.`,
      };
    }
  }

  const stream = request.body;
  if (!stream) {
    return {
      ok: false,
      status: 400,
      code: "INVALID_JSON",
      error: "Provide a valid JSON request body.",
    };
  }

  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        try {
          await reader.cancel();
        } catch {
          // Ignore stream cancellation errors when rejecting oversized payloads.
        }
        return {
          ok: false,
          status: 413,
          code: "PAYLOAD_TOO_LARGE",
          error: `Request body exceeds the ${maxBytes}-byte limit.`,
        };
      }
      chunks.push(value);
    }
  } catch {
    return {
      ok: false,
      status: 400,
      code: "INVALID_BODY",
      error: "Failed to read request body.",
    };
  }

  if (totalBytes === 0) {
    return {
      ok: false,
      status: 400,
      code: "INVALID_JSON",
      error: "Request body cannot be empty.",
    };
  }

  const merged = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }

  let text: string;
  try {
    text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: false }).decode(merged);
  } catch {
    return {
      ok: false,
      status: 400,
      code: "INVALID_ENCODING",
      error: "Request body must be valid UTF-8.",
    };
  }

  try {
    return { ok: true, value: JSON.parse(text) };
  } catch {
    return {
      ok: false,
      status: 400,
      code: "INVALID_JSON",
      error: "Provide a valid JSON payload.",
    };
  }
}

/**
 * Validates and normalizes a bulk question import chunk strictly on an explicit field allowlist.
 */
export function validateBulkQuestionImportChunk(
  rawList: unknown[],
  explicitExamId: string | null
): BulkImportValidationSuccess | BulkImportValidationFailure {
  const errors: ImportRowError[] = [];
  const counter = { count: 0 };

  if (rawList.length === 0 || rawList.length > MAX_IMPORT_CHUNK_QUESTIONS) {
    return {
      ok: false,
      code: "VALIDATION_FAILED",
      error: `Provide between 1 and ${MAX_IMPORT_CHUNK_QUESTIONS} questions`,
      invalidCount: 1,
      errors: [{ row: 0, field: "questions", reason: `Provide between 1 and ${MAX_IMPORT_CHUNK_QUESTIONS} questions` }],
    };
  }

  let resolvedExamId = explicitExamId ? explicitExamId.trim() : "";
  const normalized: NormalizedImportQuestion[] = [];
  const seenStems = new Set<string>();
  const seenIds = new Set<string>();

  for (let i = 0; i < rawList.length; i++) {
    const rowNum = i + 1;
    const raw = rawList[i];
    if (!isPlainObject(raw)) {
      pushError(errors, counter, rowNum, "row", "Each question must be a JSON object");
      continue;
    }

    const rowErrorsBefore = counter.count;

    // 1. Reject nonempty optionE (preserve 4-option bank schema & OMR Option E scoring unchanged)
    for (const eKey of ["optionE", "option_e"] as const) {
      if (Object.prototype.hasOwnProperty.call(raw, eKey)) {
        const eVal = raw[eKey];
        if (eVal !== undefined && eVal !== null) {
          if (typeof eVal !== "string" || eVal.trim() !== "") {
            pushError(errors, counter, rowNum, "optionE", "optionE is not supported for 4-option question bank imports");
          }
        }
      }
    }

    // 2. Reject unsupported per-question scoring / negative-marking overrides
    for (const sKey of UNSUPPORTED_SCORING_KEYS) {
      if (Object.prototype.hasOwnProperty.call(raw, sKey)) {
        const sVal = raw[sKey];
        if (sVal !== undefined && sVal !== null) {
          pushError(errors, counter, rowNum, sKey, `Unsupported per-question override '${sKey}'`);
        }
      }
    }

    // 3. Explicit optional legacy client ID
    let explicitId: string | null = null;
    if (Object.prototype.hasOwnProperty.call(raw, "id") && raw.id !== undefined && raw.id !== null) {
      if (typeof raw.id !== "string") {
        pushError(errors, counter, rowNum, "id", "id must be a string");
      } else {
        const idTrim = raw.id.trim();
        if (!idTrim) {
          pushError(errors, counter, rowNum, "id", "id cannot be blank when provided");
        } else if (idTrim.length > MAX_ID_LEN) {
          pushError(errors, counter, rowNum, "id", `id cannot exceed ${MAX_ID_LEN} characters`);
        } else if (CONTROL_CHAR_REGEX.test(idTrim)) {
          pushError(errors, counter, rowNum, "id", "id contains invalid control characters");
        } else if (seenIds.has(idTrim)) {
          pushError(errors, counter, rowNum, "id", "Duplicate question id within chunk");
        } else {
          seenIds.add(idTrim);
          explicitId = idTrim;
        }
      }
    }

    // 4. Authoritative single target exam per batch
    let rowExamId = "";
    if (Object.prototype.hasOwnProperty.call(raw, "examId") && raw.examId !== undefined && raw.examId !== null) {
      if (typeof raw.examId !== "string") {
        pushError(errors, counter, rowNum, "examId", "examId must be a string");
      } else {
        const trimmedExam = raw.examId.trim();
        if (!trimmedExam) {
          pushError(errors, counter, rowNum, "examId", "examId cannot be blank");
        } else if (trimmedExam.length > MAX_ID_LEN || CONTROL_CHAR_REGEX.test(trimmedExam)) {
          pushError(errors, counter, rowNum, "examId", `examId is invalid or exceeds ${MAX_ID_LEN} characters`);
        } else {
          rowExamId = trimmedExam;
        }
      }
    }
    if (Object.prototype.hasOwnProperty.call(raw, "exam_id") && raw.exam_id !== undefined && raw.exam_id !== null) {
      if (typeof raw.exam_id !== "string") {
        pushError(errors, counter, rowNum, "examId", "exam_id must be a string");
      } else {
        const trimmedSnake = raw.exam_id.trim();
        if (!trimmedSnake) {
          pushError(errors, counter, rowNum, "examId", "exam_id cannot be blank");
        } else if (rowExamId && trimmedSnake !== rowExamId) {
          pushError(errors, counter, rowNum, "examId", "Conflicting examId and exam_id values");
        } else if (!rowExamId) {
          if (trimmedSnake.length > MAX_ID_LEN || CONTROL_CHAR_REGEX.test(trimmedSnake)) {
            pushError(errors, counter, rowNum, "examId", `exam_id is invalid or exceeds ${MAX_ID_LEN} characters`);
          } else {
            rowExamId = trimmedSnake;
          }
        }
      }
    }

    if (rowExamId) {
      if (!resolvedExamId) {
        resolvedExamId = rowExamId;
      } else if (rowExamId !== resolvedExamId) {
        pushError(errors, counter, rowNum, "examId", `Conflicting examId '${rowExamId}'; entire batch must target '${resolvedExamId}'`);
      }
    } else if (!resolvedExamId) {
      pushError(errors, counter, rowNum, "examId", "Every question requires examId");
    }

    // 5. Required text fields & options
    const questionText = validateRequiredText(raw.questionText, "questionText", MAX_QUESTION_LEN, rowNum, errors, counter);
    const optionA = validateRequiredText(raw.optionA, "optionA", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionB = validateRequiredText(raw.optionB, "optionB", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionC = validateRequiredText(raw.optionC, "optionC", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionD = validateRequiredText(raw.optionD, "optionD", MAX_OPTION_LEN, rowNum, errors, counter);

    if (optionA && optionB && optionC && optionD) {
      const seenOpts = new Set<string>();
      const opts: Array<[string, string]> = [
        ["optionA", optionA],
        ["optionB", optionB],
        ["optionC", optionC],
        ["optionD", optionD],
      ];
      for (const [optField, optVal] of opts) {
        const key = optVal.toLowerCase();
        if (seenOpts.has(key)) {
          pushError(errors, counter, rowNum, optField, "Options A, B, C, and D must be distinct");
        } else {
          seenOpts.add(key);
        }
      }
    }

    // 6. Strict canonical correctAnswer ("A" | "B" | "C" | "D" only) + reject conflicting aliases
    let correctAnswer: "A" | "B" | "C" | "D" | "" = "";
    if (!Object.prototype.hasOwnProperty.call(raw, "correctAnswer") || raw.correctAnswer === undefined || raw.correctAnswer === null) {
      pushError(errors, counter, rowNum, "correctAnswer", "correctAnswer is required and must be A, B, C, or D");
    } else if (typeof raw.correctAnswer !== "string") {
      pushError(errors, counter, rowNum, "correctAnswer", "correctAnswer must be a canonical string A, B, C, or D");
    } else {
      const ans = raw.correctAnswer.trim();
      if (!isCanonicalAnswer(ans)) {
        pushError(errors, counter, rowNum, "correctAnswer", "correctAnswer must be exactly 'A', 'B', 'C', or 'D'");
      } else {
        correctAnswer = ans;
      }
    }

    for (const aliasKey of ANSWER_ALIAS_KEYS) {
      if (Object.prototype.hasOwnProperty.call(raw, aliasKey) && raw[aliasKey] !== undefined) {
        const aliasVal = raw[aliasKey];
        if (aliasVal === null) {
          pushError(errors, counter, rowNum, "correctAnswer", `Conflicting or null answer alias '${aliasKey}'`);
        } else if (typeof aliasVal !== "string") {
          pushError(errors, counter, rowNum, "correctAnswer", `Invalid non-string answer alias '${aliasKey}'`);
        } else {
          const aliasTrim = aliasVal.trim();
          if (!isCanonicalAnswer(aliasTrim)) {
            pushError(errors, counter, rowNum, "correctAnswer", `Invalid answer alias '${aliasKey}'; expected A, B, C, or D`);
          } else if (correctAnswer && aliasTrim !== correctAnswer) {
            pushError(errors, counter, rowNum, "correctAnswer", `Conflicting answer alias '${aliasKey}' disagrees with correctAnswer`);
          }
        }
      }
    }

    // 7. Optional explanation, topic, topicId
    const explanation = validateOptionalText(raw.explanation, "explanation", MAX_EXPLANATION_LEN, rowNum, errors, counter);
    const topic = validateOptionalText(raw.topic, "topic", MAX_TOPIC_LEN, rowNum, errors, counter);
    const topicId = validateOptionalText(raw.topicId, "topicId", MAX_ID_LEN, rowNum, errors, counter);

    // 8. Strict PYQ fields (explicit boolean only — never coerce "false" to 1)
    let isPyq: 0 | 1 = 0;
    if (Object.prototype.hasOwnProperty.call(raw, "isPyq") && raw.isPyq !== undefined && raw.isPyq !== null) {
      if (typeof raw.isPyq !== "boolean") {
        pushError(errors, counter, rowNum, "isPyq", "isPyq must be an explicit boolean (true or false)");
      } else {
        isPyq = raw.isPyq ? 1 : 0;
      }
    }

    let pyqYear = 0;
    if (Object.prototype.hasOwnProperty.call(raw, "pyqYear") && raw.pyqYear !== undefined && raw.pyqYear !== null) {
      if (typeof raw.pyqYear !== "number" || !Number.isInteger(raw.pyqYear)) {
        pushError(errors, counter, rowNum, "pyqYear", "pyqYear must be an integer");
      } else if (raw.pyqYear === 0) {
        pyqYear = 0;
      } else if (isPyq === 0) {
        pushError(errors, counter, rowNum, "pyqYear", "pyqYear can only be set when isPyq is true");
      } else if (raw.pyqYear < MIN_PYQ_YEAR || raw.pyqYear > MAX_PYQ_YEAR) {
        pushError(errors, counter, rowNum, "pyqYear", `pyqYear must be between ${MIN_PYQ_YEAR} and ${MAX_PYQ_YEAR}`);
      } else {
        pyqYear = raw.pyqYear;
      }
    }

    const rawPyqPaper = validateOptionalText(raw.pyqPaper, "pyqPaper", MAX_PYQ_PAPER_LEN, rowNum, errors, counter);
    const pyqPaper = isPyq === 1 ? rawPyqPaper : "";

    // 9. Optional bilingual Hindi fields with equivalent bounds
    const questionTextHi = validateOptionalText(raw.questionTextHi, "questionTextHi", MAX_QUESTION_LEN, rowNum, errors, counter);
    const optionAHi = validateOptionalText(raw.optionAHi, "optionAHi", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionBHi = validateOptionalText(raw.optionBHi, "optionBHi", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionCHi = validateOptionalText(raw.optionCHi, "optionCHi", MAX_OPTION_LEN, rowNum, errors, counter);
    const optionDHi = validateOptionalText(raw.optionDHi, "optionDHi", MAX_OPTION_LEN, rowNum, errors, counter);
    const explanationHi = validateOptionalText(raw.explanationHi, "explanationHi", MAX_EXPLANATION_LEN, rowNum, errors, counter);

    // 10. In-chunk duplicate stem check
    if (questionText) {
      const stem = normalizeStemForChunkDedupe(questionText);
      if (seenStems.has(stem)) {
        pushError(errors, counter, rowNum, "questionText", "Duplicate question text within chunk");
      } else {
        seenStems.add(stem);
      }
    }

    if (counter.count === rowErrorsBefore && correctAnswer && resolvedExamId) {
      normalized.push({
        explicitId,
        examId: resolvedExamId,
        questionText,
        optionA,
        optionB,
        optionC,
        optionD,
        correctAnswer,
        explanation,
        topic,
        topicId,
        isPyq,
        pyqYear,
        pyqPaper,
        questionTextHi,
        optionAHi,
        optionBHi,
        optionCHi,
        optionDHi,
        explanationHi,
      });
    }
  }

  if (counter.count > 0) {
    return {
      ok: false,
      code: "VALIDATION_FAILED",
      error: `Batch contains ${counter.count} validation error(s). Zero questions were imported.`,
      invalidCount: counter.count,
      errors,
    };
  }

  if (!resolvedExamId) {
    return {
      ok: false,
      code: "VALIDATION_FAILED",
      error: "A single target examId is required for the batch.",
      invalidCount: 1,
      errors: [{ row: 0, field: "examId", reason: "A single target examId is required" }],
    };
  }

  return { ok: true, examId: resolvedExamId, questions: normalized };
}

function isReceiptPkConflictError(err: unknown): boolean {
  const msg = String((err as any)?.message || err || "");
  if (!/UNIQUE constraint failed|PRIMARY KEY constraint failed|constraint/i.test(msg)) {
    return false;
  }
  return /question_import_receipts/i.test(msg) || /UNIQUE constraint failed/i.test(msg);
}

interface ReceiptRow {
  actor_uid: string;
  batch_id: string;
  chunk_index: number;
  exam_id: string;
  payload_sha256: string;
  inserted_count: number;
  committed_at: number;
}

async function lookupReceipt(
  db: D1Database,
  actorUid: string,
  batchId: string,
  chunkIndex: number
): Promise<ReceiptRow | null> {
  return db
    .prepare(
      `SELECT actor_uid, batch_id, chunk_index, exam_id, payload_sha256, inserted_count, committed_at
       FROM question_import_receipts
       WHERE actor_uid = ? AND batch_id = ? AND chunk_index = ?
       LIMIT 1`
    )
    .bind(actorUid, batchId, chunkIndex)
    .first<ReceiptRow>();
}

function evaluateExistingReceipt(
  existing: ReceiptRow,
  examId: string,
  payloadSha256: string,
  batchId: string,
  chunkIndex: number
) {
  if (existing.exam_id !== examId) {
    return {
      status: 409 as const,
      body: {
        success: false,
        code: "IDEMPOTENCY_CONFLICT",
        error: "Idempotency key is already committed for a different exam.",
        batchId,
        chunkIndex,
      },
    };
  }
  if (existing.payload_sha256 !== payloadSha256) {
    return {
      status: 409 as const,
      body: {
        success: false,
        code: "IDEMPOTENCY_CONFLICT",
        error: "Idempotency key is already committed with a different payload.",
        batchId,
        chunkIndex,
      },
    };
  }
  return {
    status: 201 as const,
    body: {
      success: true,
      count: Number(existing.inserted_count),
      replayed: true,
      examId: existing.exam_id,
      batchId,
      chunkIndex,
      payloadSha256,
    },
  };
}

/**
 * Shared HTTP handler for bulk question import routes:
 * - POST /api/questions/batch
 * - POST /api/telegram/miniapp/exams/:id/questions/import
 */
export async function handleBulkQuestionImport(
  c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>,
  options: BulkQuestionImportOptions
): Promise<Response> {
  const user = c.get("user");
  const actorUid = String(user?.uid || "").trim();
  if (!actorUid || actorUid.length > MAX_ID_LEN) {
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Authenticated actor identity is required." }, 401);
  }

  let authoritativeExamId: string | null = null;
  if (options.authoritativeExamId !== undefined) {
    const trimmed = String(options.authoritativeExamId || "").trim();
    if (!trimmed || trimmed.length > MAX_ID_LEN || CONTROL_CHAR_REGEX.test(trimmed)) {
      return c.json({ success: false, code: "INVALID_REQUEST", error: "Invalid target exam ID." }, 400);
    }
    authoritativeExamId = trimmed;
  }

  const readRes = await readBoundedJsonBody(c.req.raw, MAX_IMPORT_RAW_BODY_BYTES);
  if (!readRes.ok) {
    return c.json({ success: false, code: readRes.code, error: readRes.error }, readRes.status);
  }

  const rawBody = readRes.value;
  let bodyExamId: string | null = authoritativeExamId;
  let batchId: string | null = null;
  let chunkIndex: number | null = null;
  let rawQuestions: unknown[] | null = null;

  if (Array.isArray(rawBody)) {
    if (!options.allowBareArray) {
      return c.json({ success: false, code: "INVALID_BODY", error: "Provide a JSON object containing a 'questions' array." }, 400);
    }
    rawQuestions = rawBody;
  } else if (isPlainObject(rawBody)) {
    if (Object.prototype.hasOwnProperty.call(rawBody, "examId") && rawBody.examId !== undefined && rawBody.examId !== null) {
      if (typeof rawBody.examId !== "string") {
        return c.json({ success: false, code: "INVALID_FIELD_TYPE", error: "examId must be a string." }, 400);
      }
      const trimmedTopExam = rawBody.examId.trim();
      if (!trimmedTopExam || trimmedTopExam.length > MAX_ID_LEN || CONTROL_CHAR_REGEX.test(trimmedTopExam)) {
        return c.json({ success: false, code: "VALIDATION_FAILED", error: "Invalid examId." }, 400);
      }
      if (authoritativeExamId && trimmedTopExam !== authoritativeExamId) {
        return c.json(
          {
            success: false,
            code: "VALIDATION_FAILED",
            error: "Body examId does not match target route examId.",
            invalidCount: 1,
            errors: [{ row: 0, field: "examId", reason: `Must match target exam '${authoritativeExamId}'` }],
          },
          400
        );
      }
      bodyExamId = trimmedTopExam;
    }

    if (Object.prototype.hasOwnProperty.call(rawBody, "batchId") && rawBody.batchId !== undefined && rawBody.batchId !== null) {
      if (typeof rawBody.batchId !== "string") {
        return c.json({ success: false, code: "INVALID_FIELD_TYPE", error: "batchId must be a string." }, 400);
      }
      const trimmedBatchId = rawBody.batchId.trim();
      if (!trimmedBatchId || trimmedBatchId.length > MAX_ID_LEN || !SAFE_BATCH_ID_REGEX.test(trimmedBatchId)) {
        return c.json(
          { success: false, code: "VALIDATION_FAILED", error: "batchId must be 1..128 safe characters (letters, digits, '.', '_', ':', '-')." },
          400
        );
      }
      batchId = trimmedBatchId;
    }

    if (Object.prototype.hasOwnProperty.call(rawBody, "chunkIndex") && rawBody.chunkIndex !== undefined) {
      if (!batchId) {
        return c.json(
          { success: false, code: "VALIDATION_FAILED", error: "batchId is required when chunkIndex is provided." },
          400
        );
      }
      if (typeof rawBody.chunkIndex !== "number" || !Number.isInteger(rawBody.chunkIndex) || rawBody.chunkIndex < 0 || rawBody.chunkIndex > MAX_CHUNK_INDEX) {
        return c.json(
          { success: false, code: "VALIDATION_FAILED", error: `chunkIndex must be an integer between 0 and ${MAX_CHUNK_INDEX}.` },
          400
        );
      }
      chunkIndex = rawBody.chunkIndex;
    } else if (batchId) {
      chunkIndex = 0;
    }

    if (Array.isArray(rawBody.questions)) {
      rawQuestions = rawBody.questions;
    } else {
      return c.json(
        {
          success: false,
          code: "VALIDATION_FAILED",
          error: `Provide between 1 and ${MAX_IMPORT_CHUNK_QUESTIONS} questions`,
          ...(chunkIndex !== null ? { chunkIndex } : {}),
          invalidCount: 1,
          errors: [{ row: 0, field: "questions", reason: "questions must be a non-empty array" }],
        },
        400
      );
    }
  } else {
    return c.json({ success: false, code: "INVALID_BODY", error: "Provide a JSON object." }, 400);
  }

  const validation = validateBulkQuestionImportChunk(rawQuestions, bodyExamId);
  if (!validation.ok) {
    return c.json(
      {
        success: false,
        code: validation.code,
        error: validation.error,
        ...(chunkIndex !== null ? { chunkIndex } : {}),
        invalidCount: validation.invalidCount,
        errors: validation.errors,
      },
      400
    );
  }

  const targetExamId = validation.examId;
  const questions = validation.questions;
  const records = questions.map((q) => ({
    id: q.explicitId || crypto.randomUUID(),
    examId: targetExamId,
    questionText: q.questionText,
    optionA: q.optionA,
    optionB: q.optionB,
    optionC: q.optionC,
    optionD: q.optionD,
    correctAnswer: q.correctAnswer,
    explanation: q.explanation,
    topic: q.topic,
    topicId: q.topicId,
    isPyq: q.isPyq,
    pyqYear: q.pyqYear,
    pyqPaper: q.pyqPaper,
    questionTextHi: q.questionTextHi,
    optionAHi: q.optionAHi,
    optionBHi: q.optionBHi,
    optionCHi: q.optionCHi,
    optionDHi: q.optionDHi,
    explanationHi: q.explanationHi,
  }));

  const bindJson = JSON.stringify(records);
  const bindBytes = new TextEncoder().encode(bindJson).byteLength;
  if (bindBytes > MAX_IMPORT_SQL_BIND_BYTES) {
    return c.json(
      {
        success: false,
        code: "PAYLOAD_TOO_LARGE",
        error: `Normalized chunk (${bindBytes} bytes) exceeds the ${MAX_IMPORT_SQL_BIND_BYTES}-byte D1 bind limit. Split into smaller chunks.`,
        ...(chunkIndex !== null ? { chunkIndex } : {}),
      },
      413
    );
  }

  const db = c.env.DB;
  const isKeyed = batchId !== null && chunkIndex !== null;
  const payloadSha256 = isKeyed
    ? await computeCanonicalImportPayloadHash(targetExamId, questions)
    : "";

  // On keyed chunks with topicId, resolve existing receipts FIRST so lost-response replays (201)
  // and conflicts (409) remain deterministic even if the exam or topic was later deleted.
  const topicIds = Array.from(new Set(questions.map((q) => q.topicId).filter(Boolean)));
  if (topicIds.length > 0 && isKeyed) {
    const existing = await lookupReceipt(db, actorUid, batchId!, chunkIndex!);
    if (existing) {
      const res = evaluateExistingReceipt(existing, targetExamId, payloadSha256, batchId!, chunkIndex!);
      return c.json(res.body, res.status);
    }
    const otherExamReceipt = await db
      .prepare(
        `SELECT exam_id FROM question_import_receipts
         WHERE actor_uid = ? AND batch_id = ? AND exam_id != ?
         LIMIT 1`
      )
      .bind(actorUid, batchId!, targetExamId)
      .first<{ exam_id: string }>();
    if (otherExamReceipt) {
      return c.json(
        {
          success: false,
          code: "IDEMPOTENCY_CONFLICT",
          error: "Batch ID is already bound to a different exam.",
          batchId: batchId!,
          chunkIndex: chunkIndex!,
        },
        409
      );
    }
  }

  // Verify topicId ownership ONLY when any row specifies topicId (zero extra queries on typical batches).
  if (topicIds.length > 0) {
    const examRow = await db
      .prepare("SELECT id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ? LIMIT 1")
      .bind(targetExamId)
      .first<{ id: string; deleted_at: number }>();
    if (!examRow || Number(examRow.deleted_at || 0) > 0) {
      return c.json(
        { success: false, code: "EXAM_NOT_FOUND", error: "Target exam not found or has been deleted." },
        404
      );
    }
    const { results: topicRows } = await db
      .prepare("SELECT id FROM exam_topics WHERE exam_id = ? AND id IN (SELECT value FROM json_each(?))")
      .bind(targetExamId, JSON.stringify(topicIds))
      .all<{ id: string }>();
    const validTopics = new Set((topicRows || []).map((t) => String(t.id)));
    const topicErrors: ImportRowError[] = [];
    const topicCounter = { count: 0 };
    for (let i = 0; i < questions.length; i++) {
      const tid = questions[i].topicId;
      if (tid && !validTopics.has(tid)) {
        pushError(topicErrors, topicCounter, i + 1, "topicId", `topicId '${tid}' does not belong to exam '${targetExamId}'`);
      }
    }
    if (topicCounter.count > 0) {
      return c.json(
        {
          success: false,
          code: "VALIDATION_FAILED",
          error: `Batch contains ${topicCounter.count} invalid topicId reference(s).`,
          ...(chunkIndex !== null ? { chunkIndex } : {}),
          invalidCount: topicCounter.count,
          errors: topicErrors,
        },
        400
      );
    }
  }

  const auditDesc =
    options.source === "telegram_miniapp"
      ? `Bulk imported ${questions.length} questions into '${targetExamId}' via Mini App`
      : `Batch imported ${questions.length} questions into '${targetExamId}'`;

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_BATCH_CREATED",
    description: auditDesc,
    targetType: "question",
    targetId: options.source === "telegram_miniapp" ? targetExamId : "batch",
    metadata: {
      examId: targetExamId,
      count: questions.length,
      source: options.source,
      ...(isKeyed ? { batchId, chunkIndex } : {}),
    },
    condition: { sql: "changes() = ?", bindings: [questions.length] },
  });

  if (!isKeyed) {
    const insertStmt = db
      .prepare(
        `INSERT INTO questions (
          id, exam_id, question_text, option_a, option_b, option_c, option_d,
          correct_answer, explanation, topic, is_pyq, pyq_year, pyq_paper,
          question_text_hi, option_a_hi, option_b_hi, option_c_hi, option_d_hi, explanation_hi, topic_id
        )
        SELECT json_extract(value, '$.id'), json_extract(value, '$.examId'),
          json_extract(value, '$.questionText'), json_extract(value, '$.optionA'), json_extract(value, '$.optionB'),
          json_extract(value, '$.optionC'), json_extract(value, '$.optionD'), json_extract(value, '$.correctAnswer'),
          json_extract(value, '$.explanation'), json_extract(value, '$.topic'), json_extract(value, '$.isPyq'),
          json_extract(value, '$.pyqYear'), json_extract(value, '$.pyqPaper'), json_extract(value, '$.questionTextHi'),
          json_extract(value, '$.optionAHi'), json_extract(value, '$.optionBHi'), json_extract(value, '$.optionCHi'),
          json_extract(value, '$.optionDHi'), json_extract(value, '$.explanationHi'), NULLIF(json_extract(value, '$.topicId'), '')
        FROM json_each(?)
        WHERE EXISTS (SELECT 1 FROM exams WHERE id = ? AND COALESCE(deleted_at, 0) = 0)`
      )
      .bind(bindJson, targetExamId);

    const results = await db.batch([insertStmt, auditStmt]);
    const inserted = Number(results[0]?.meta?.changes || 0);
    if (inserted === 0) {
      return c.json(
        { success: false, code: "EXAM_NOT_FOUND", error: "Target exam not found or has been deleted." },
        404
      );
    }
    if (inserted !== questions.length || Number(results[1]?.meta?.changes || 0) !== 1) {
      throw new Error("Question batch insert confirmation unavailable");
    }
    return c.json({ success: true, count: inserted, replayed: false, examId: targetExamId }, 201);
  }

  // Keyed path: single atomic db.batch([receiptStmt, insertStmt, auditStmt]).
  const keyedBatchId = batchId!;
  const keyedChunkIndex = chunkIndex!;
  const now = Date.now();
  const receiptStmt = db
    .prepare(
      `INSERT INTO question_import_receipts (
        actor_uid, batch_id, chunk_index, exam_id, payload_sha256, inserted_count, committed_at
      )
      SELECT ?, ?, ?, ?, ?, ?, ?
      WHERE EXISTS (SELECT 1 FROM exams WHERE id = ? AND COALESCE(deleted_at, 0) = 0)
        AND NOT EXISTS (
          SELECT 1 FROM question_import_receipts
          WHERE actor_uid = ? AND batch_id = ? AND exam_id != ?
          LIMIT 1
        )`
    )
    .bind(
      actorUid,
      keyedBatchId,
      keyedChunkIndex,
      targetExamId,
      payloadSha256,
      questions.length,
      now,
      targetExamId,
      actorUid,
      keyedBatchId,
      targetExamId
    );

  const insertStmt = db
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic, is_pyq, pyq_year, pyq_paper,
        question_text_hi, option_a_hi, option_b_hi, option_c_hi, option_d_hi, explanation_hi, topic_id
      )
      SELECT json_extract(value, '$.id'), json_extract(value, '$.examId'),
        json_extract(value, '$.questionText'), json_extract(value, '$.optionA'), json_extract(value, '$.optionB'),
        json_extract(value, '$.optionC'), json_extract(value, '$.optionD'), json_extract(value, '$.correctAnswer'),
        json_extract(value, '$.explanation'), json_extract(value, '$.topic'), json_extract(value, '$.isPyq'),
        json_extract(value, '$.pyqYear'), json_extract(value, '$.pyqPaper'), json_extract(value, '$.questionTextHi'),
        json_extract(value, '$.optionAHi'), json_extract(value, '$.optionBHi'), json_extract(value, '$.optionCHi'),
        json_extract(value, '$.optionDHi'), json_extract(value, '$.explanationHi'), NULLIF(json_extract(value, '$.topicId'), '')
      FROM json_each(?)
      WHERE EXISTS (SELECT 1 FROM exams WHERE id = ? AND COALESCE(deleted_at, 0) = 0)
        AND EXISTS (
          SELECT 1 FROM question_import_receipts
          WHERE actor_uid = ? AND batch_id = ? AND chunk_index = ? AND exam_id = ? AND payload_sha256 = ?
        )`
    )
    .bind(bindJson, targetExamId, actorUid, keyedBatchId, keyedChunkIndex, targetExamId, payloadSha256);

  try {
    const results = await db.batch([receiptStmt, insertStmt, auditStmt]);
    const receiptChanges = Number(results[0]?.meta?.changes || 0);
    if (receiptChanges === 0) {
      // Check existing receipt first so lost-response retries remain deterministic even if exam was later deleted.
      const existing = await lookupReceipt(db, actorUid, keyedBatchId, keyedChunkIndex);
      if (existing) {
        const res = evaluateExistingReceipt(existing, targetExamId, payloadSha256, keyedBatchId, keyedChunkIndex);
        return c.json(res.body, res.status);
      }
      const otherExamReceipt = await db
        .prepare(
          `SELECT exam_id FROM question_import_receipts
           WHERE actor_uid = ? AND batch_id = ? AND exam_id != ?
           LIMIT 1`
        )
        .bind(actorUid, keyedBatchId, targetExamId)
        .first<{ exam_id: string }>();
      if (otherExamReceipt) {
        return c.json(
          {
            success: false,
            code: "IDEMPOTENCY_CONFLICT",
            error: "Batch ID is already bound to a different exam.",
            batchId: keyedBatchId,
            chunkIndex: keyedChunkIndex,
          },
          409
        );
      }
      return c.json(
        { success: false, code: "EXAM_NOT_FOUND", error: "Target exam not found or has been deleted." },
        404
      );
    }

    const inserted = Number(results[1]?.meta?.changes || 0);
    if (receiptChanges !== 1 || inserted !== questions.length || Number(results[2]?.meta?.changes || 0) !== 1) {
      throw new Error("Keyed question batch confirmation unavailable");
    }

    return c.json(
      {
        success: true,
        count: inserted,
        replayed: false,
        examId: targetExamId,
        batchId: keyedBatchId,
        chunkIndex: keyedChunkIndex,
        payloadSha256,
      },
      201
    );
  } catch (err) {
    if (isReceiptPkConflictError(err)) {
      const existing = await lookupReceipt(db, actorUid, keyedBatchId, keyedChunkIndex);
      if (existing) {
        const res = evaluateExistingReceipt(existing, targetExamId, payloadSha256, keyedBatchId, keyedChunkIndex);
        return c.json(res.body, res.status);
      }
    }
    throw err;
  }
}

// ============================================================================
// Pure Question Bank Context & Zero-Cost Test Assembly Service
// ============================================================================

import { ExistingQuestionDedupeEntry } from "../ai/dedupe";
import { AuthUser, ExamRow, QuestionRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";
import {
  GeneratedQuestionItem,
  getIstTimeAndDate,
  hashQuestionText,
  incrementTestNumber,
  normalizeQuestionText,
} from "../util/questionValidation";
import { resolvePublishStatus } from "../util/publishMode";

export class InsufficientBankQuestionsError extends Error {
  availableCount: number;
  requestedCount: number;
  constructor(message: string, availableCount: number, requestedCount: number) {
    super(message);
    this.availableCount = availableCount;
    this.requestedCount = requestedCount;
  }
}

export interface AssembleFromBankOptions {
  testNumber?: string;
  title?: string;
  forceStatus?: "draft" | "paused" | "live";
  auditActor?: AuthUser;
  source?: string;
}

/**
 * Loads existing question bank items and recent generated test stems/concepts
 * for deterministic deduplication (used by EVE Remote MCP).
 */
export async function loadExistingExamQuestionContext(
  db: D1Database,
  examId: string,
  includeRecentGeneratedTests: boolean = true
): Promise<{
  normalized: Set<string>;
  hashes: Set<string>;
  stems: string[];
  concepts: string[];
  dedupeEntries: ExistingQuestionDedupeEntry[];
  bankEntryIds: Set<string>;
}> {
  const normalized = new Set<string>();
  const hashes = new Set<string>();
  const stems: string[] = [];
  const concepts: string[] = [];
  const conceptSet = new Set<string>();
  const dedupeEntries: ExistingQuestionDedupeEntry[] = [];
  const bankEntryIds = new Set<string>();

  const [bankRes, recentTestsRes] = await Promise.all([
    db
      .prepare("SELECT id, question_text, topic FROM questions WHERE exam_id = ? ORDER BY rowid DESC LIMIT 1000")
      .bind(examId)
      .all<{ id: string; question_text: string; topic?: string }>(),
    includeRecentGeneratedTests
      ? db
          .prepare("SELECT id, questions_json FROM generated_tests WHERE exam_id = ? ORDER BY generated_at DESC LIMIT 10")
          .bind(examId)
          .all<{ id: string; questions_json: string }>()
      : Promise.resolve({ results: [] as Array<{ id: string; questions_json: string }> }),
  ]);

  const rawEntries: Array<{ id: string; text: string; topic?: string; isBank?: boolean }> = [];
  for (const row of bankRes.results || []) {
    if (row.question_text) {
      rawEntries.push({ id: row.id, text: row.question_text, topic: row.topic || "", isBank: true });
    }
  }
  for (const testRow of recentTestsRes.results || []) {
    if (!testRow.questions_json) continue;
    try {
      const items = JSON.parse(testRow.questions_json);
      if (Array.isArray(items)) {
        for (let idx = 0; idx < items.length; idx++) {
          const q = items[idx];
          if (q && typeof q.questionText === "string" && q.questionText.trim()) {
            rawEntries.push({
              id: `${testRow.id}_${idx}`,
              text: q.questionText,
              topic: typeof q.topic === "string" ? q.topic : "",
            });
            if (typeof q.conceptKey === "string" && q.conceptKey && !conceptSet.has(q.conceptKey)) {
              conceptSet.add(q.conceptKey);
              concepts.push(q.conceptKey);
            }
          }
        }
      }
    } catch {}
  }

  for (const entry of rawEntries) {
    const norm = normalizeQuestionText(entry.text);
    if (norm && !normalized.has(norm)) {
      normalized.add(norm);
      hashes.add(await hashQuestionText(entry.text));
      stems.push(entry.text.trim());
      dedupeEntries.push({
        id: entry.id,
        questionText: entry.text,
        topic: entry.topic || "",
      });
      if (entry.isBank) {
        bankEntryIds.add(entry.id);
      }
    }
  }

  return { normalized, hashes, stems, concepts, dedupeEntries, bankEntryIds };
}

function normalizeBankCorrectAnswer(raw: string): string {
  const s = String(raw || "").trim().toUpperCase();
  if (s === "A" || s === "0") return "A";
  if (s === "B" || s === "1") return "B";
  if (s === "C" || s === "2") return "C";
  if (s === "D" || s === "3") return "D";
  return "";
}

function shuffleArrayInPlace<T>(arr: T[]): T[] {
  for (let i = arr.length - 1; i > 0; i--) {
    const rand = new Uint32Array(1);
    crypto.getRandomValues(rand);
    const j = rand[0] % (i + 1);
    const tmp = arr[i];
    arr[i] = arr[j];
    arr[j] = tmp;
  }
  return arr;
}

/**
 * Zero-cost Question Bank Auto-Assembler (<50ms, Rs 0 AI spend).
 * Builds a fresh mock test from verified bank `questions` preferring questions
 * not used in recent `generated_tests`.
 */
export async function assembleTestFromBank(
  db: D1Database,
  exam: ExamRow,
  count: number,
  options: AssembleFromBankOptions = {}
) {
  const startMs = Date.now();
  if (!Number.isInteger(count) || count < 1 || count > 200) {
    throw new InsufficientBankQuestionsError("questionCount must be an integer between 1 and 200", 0, count);
  }

  const [bankRes, recentTestsRes] = await Promise.all([
    db.prepare("SELECT * FROM questions WHERE exam_id = ?").bind(exam.id).all<QuestionRow>(),
    db
      .prepare("SELECT questions_json FROM generated_tests WHERE exam_id = ? ORDER BY generated_at DESC LIMIT 10")
      .bind(exam.id)
      .all<{ questions_json: string }>(),
  ]);

  const recentNorms = new Set<string>();
  for (const row of recentTestsRes.results || []) {
    if (!row.questions_json) continue;
    try {
      const items = JSON.parse(row.questions_json);
      if (Array.isArray(items)) {
        for (const item of items) {
          if (item && typeof item.questionText === "string") {
            const norm = normalizeQuestionText(item.questionText);
            if (norm) recentNorms.add(norm);
          }
        }
      }
    } catch {}
  }

  const uniqueBankItems: Array<{ norm: string; item: GeneratedQuestionItem }> = [];
  const seenBankNorms = new Set<string>();

  for (const row of bankRes.results || []) {
    const qt = String(row.question_text || "").trim();
    const a = String(row.option_a || "").trim();
    const b = String(row.option_b || "").trim();
    const cOpt = String(row.option_c || "").trim();
    const d = String(row.option_d || "").trim();
    const ans = normalizeBankCorrectAnswer(row.correct_answer);
    if (!qt || !a || !b || !cOpt || !d || !ans) continue;
    const distinctOpts = new Set([a.toLowerCase(), b.toLowerCase(), cOpt.toLowerCase(), d.toLowerCase()]);
    if (distinctOpts.size < 4) continue;
    const norm = normalizeQuestionText(qt);
    if (!norm || seenBankNorms.has(norm)) continue;
    seenBankNorms.add(norm);

    const item: GeneratedQuestionItem = {
      questionText: qt,
      optionA: a,
      optionB: b,
      optionC: cOpt,
      optionD: d,
      correctAnswer: ans,
      explanation: String(row.explanation || "").trim() || `Correct option is ${ans}.`,
    };
    if (row.question_text_hi) item.questionTextHi = row.question_text_hi;
    if (row.option_a_hi) item.optionAHi = row.option_a_hi;
    if (row.option_b_hi) item.optionBHi = row.option_b_hi;
    if (row.option_c_hi) item.optionCHi = row.option_c_hi;
    if (row.option_d_hi) item.optionDHi = row.option_d_hi;
    if (row.explanation_hi) item.explanationHi = row.explanation_hi;

    uniqueBankItems.push({ norm, item });
  }

  if (uniqueBankItems.length < count) {
    throw new InsufficientBankQuestionsError(
      `Question bank for '${exam.exam_name}' only has ${uniqueBankItems.length} valid unique questions, need ${count}.`,
      uniqueBankItems.length,
      count
    );
  }

  const freshPool = shuffleArrayInPlace(uniqueBankItems.filter((x) => !recentNorms.has(x.norm)));
  const recycledPool = shuffleArrayInPlace(uniqueBankItems.filter((x) => recentNorms.has(x.norm)));
  const selected = [...freshPool, ...recycledPool].slice(0, count).map((x) => x.item);

  const testNumber = String(options.testNumber || exam.test_number || "Test 1").trim();
  const nextTestNumber = incrementTestNumber(testNumber);
  const title = String(options.title || `${exam.exam_name} - ${testNumber}`).trim();
  const status = options.forceStatus || (await resolvePublishStatus(db, exam));
  const testId = crypto.randomUUID();
  const logId = crypto.randomUUID();
  const finish = Date.now();
  const freshUsedCount = Math.min(count, freshPool.length);

  const examCols = await getTableColumns(db, "exams");
  const isScheduledSource = options.source === "scheduled";
  const examUpdateSql = isScheduledSource
    ? (examCols.has("last_full_generated_date")
        ? "UPDATE exams SET test_number = ?, last_generated_date = ?, last_full_generated_date = ?, last_generation_time = ?, last_generation_status = 'success' WHERE id = ?"
        : "UPDATE exams SET test_number = ?, last_generated_date = ?, last_generation_time = ?, last_generation_status = 'success' WHERE id = ?")
    : (examCols.has("last_manual_generated_at")
        ? "UPDATE exams SET test_number = ?, last_manual_generated_at = ?, last_generation_time = ?, last_generation_status = 'success' WHERE id = ?"
        : "UPDATE exams SET test_number = ?, last_generation_time = ?, last_generation_status = 'success' WHERE id = ?");
  const todayIst = getIstTimeAndDate().todayDate;
  const examUpdateBinds = isScheduledSource
    ? (examCols.has("last_full_generated_date")
        ? [nextTestNumber, todayIst, todayIst, finish, exam.id]
        : [nextTestNumber, todayIst, finish, exam.id])
    : (examCols.has("last_manual_generated_at")
        ? [nextTestNumber, finish, finish, exam.id]
        : [nextTestNumber, finish, exam.id]);

  const statements = [
    db
      .prepare(
        `INSERT INTO generated_tests
        (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, syllabus_used, prompt_used, questions_json, difficulty, difficulty_mode, validation_status, validation_report_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        testId,
        exam.id,
        exam.exam_name,
        testNumber,
        title,
        finish,
        status,
        selected.length,
        "",
        "assembled_from_question_bank",
        JSON.stringify(selected),
        "mixed",
        "mixed",
        "clean",
        JSON.stringify({ summary: "Assembled from verified Question Bank", nearDuplicateCount: 0, missingTopicCount: 0, sectionMismatchCount: 0, nearDuplicates: [], warnings: [], checkedAt: finish })
      ),
    db
      .prepare(examUpdateSql)
      .bind(...examUpdateBinds),
    db
      .prepare(
        "INSERT INTO generation_logs (id, exam_id, exam_name, status, message, timestamp) VALUES (?, ?, ?, 'success', ?, ?)"
      )
      .bind(
        logId,
        exam.id,
        exam.exam_name,
        `Assembled ${selected.length} questions from Question Bank (${freshUsedCount} fresh, source=${options.source || "bank"})`,
        finish
      ),
  ];

  if (options.auditActor) {
    const audit = prepareAdminAuditLog(db, options.auditActor, {
      actionType: "ASSEMBLE_FROM_BANK",
      description: `Assembled test '${title}' (${selected.length} Qs) from question bank for '${exam.exam_name}'`,
      targetType: "generated_test",
      targetId: testId,
      metadata: {
        examId: exam.id,
        examName: exam.exam_name,
        questionCount: selected.length,
        freshUsedCount,
        testNumber,
        status,
      },
    });
    statements.push(audit.stmt);
  }

  const results = await db.batch(statements);
  if (results.length !== statements.length || results.some((r) => r?.success !== true)) {
    throw new Error("Bank test assembly could not be committed");
  }

  return {
    testId,
    questionCount: selected.length,
    freshUsedCount,
    testNumber,
    nextTestNumber,
    status,
    title,
    durationMs: Date.now() - startMs,
    sourceBankCount: uniqueBankItems.length,
  };
}

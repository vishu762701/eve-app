import {
  filterDuplicateQuestions,
  formatGenerationErrorDetail,
  formatTopicTestTitle,
  GeminiProviderError,
  GeneratedQuestionItem,
  getIstTimeAndDate,
  hashQuestionText,
  incrementTestNumber,
  isTransientGenerationError,
  normalizeQuestionText,
  resolveAdaptiveDifficulty,
  resolveEffectiveDifficulty,
  resolveTopicProgressiveDifficulty,
} from "../ai/generator";
import { classifyQuestionMatch, ExistingQuestionDedupeEntry } from "../ai/dedupe";
import { generateQuestionsWithRouter } from "./aiProviderRouter";
import { resolvePublishStatus } from "../util/publishMode";
import { AuthUser, Env, ExamRow, QuestionRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";

export const GENERATION_LOCK_TTL_MS = 240_000;

export class GenerationBusyError extends Error {}

export class InsufficientBankQuestionsError extends Error {
  availableCount: number;
  requestedCount: number;
  constructor(message: string, availableCount: number, requestedCount: number) {
    super(message);
    this.availableCount = availableCount;
    this.requestedCount = requestedCount;
  }
}

export interface RunGenerationOptions {
  forceStatus?: "draft" | "paused" | "live";
  aiProvider?: string;
  aiModel?: string;
  topicId?: string;
  topicTitle?: string;
  topicUnitName?: string;
  topicDifficultyOverride?: string;
  testKind?: "full" | "topic";
  overrideDifficulty?: boolean;
}

export interface AssembleFromBankOptions {
  testNumber?: string;
  title?: string;
  forceStatus?: "draft" | "paused" | "live";
  auditActor?: AuthUser;
  source?: string;
}

export async function computeAdaptiveExamScorePct(
  db: D1Database,
  examId: string,
  topicTitle?: string
): Promise<{ avgScorePct: number | null; attemptCount: number }> {
  const cleanTopic = String(topicTitle || "").trim();
  const examPrefix = `${examId}__%`;
  if (cleanTopic) {
    try {
      const topicAgg = await db
        .prepare(
          `SELECT COUNT(DISTINCT a.id) AS attempt_count,
                  AVG(CASE WHEN UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 100.0 ELSE 0.0 END) AS avg_pct
           FROM attempt_answers aa
           JOIN attempts a ON a.id = aa.attempt_id
           WHERE (a.exam_id = ? OR a.exam_id LIKE ?)
             AND LOWER(TRIM(COALESCE(aa.topic, ''))) = LOWER(?)
             AND COALESCE(a.counted, 1) = 1`
        )
        .bind(examId, examPrefix, cleanTopic)
        .first<{ attempt_count?: number; avg_pct?: number | null }>();
      const topicAttempts = Number(topicAgg?.attempt_count || 0);
      if (topicAttempts >= 3 && typeof topicAgg?.avg_pct === "number" && Number.isFinite(topicAgg.avg_pct)) {
        return { avgScorePct: topicAgg.avg_pct, attemptCount: topicAttempts };
      }
    } catch {}
  }

  try {
    const { results } = await db
      .prepare(
        `SELECT score, total
         FROM attempts
         WHERE (exam_id = ? OR exam_id LIKE ?)
           AND COALESCE(counted, 1) = 1
           AND total > 0
         ORDER BY timestamp DESC
         LIMIT 30`
      )
      .bind(examId, examPrefix)
      .all<{ score: number; total: number }>();
    const rows = results || [];
    if (rows.length < 3) {
      return { avgScorePct: null, attemptCount: rows.length };
    }
    let sumPct = 0;
    for (const r of rows) {
      sumPct += Math.max(0, Math.min(100, (Number(r.score || 0) * 100) / Math.max(1, Number(r.total || 1))));
    }
    return { avgScorePct: sumPct / rows.length, attemptCount: rows.length };
  } catch {
    return { avgScorePct: null, attemptCount: 0 };
  }
}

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

/** Manual and scheduled generation share one database lease and an atomic publish. */
export async function runGeneration(
  env: Env,
  exam: ExamRow,
  count: number,
  testNumber: string,
  prompt: string,
  source: string,
  requestKey?: string,
  auditActor?: AuthUser,
  options: RunGenerationOptions = {}
) {
  const db = env.DB;
  if (!Number.isInteger(count) || count < 1 || count > 200) throw new Error("Invalid question count");
  const now = Date.now();
  // Expire stale jobs before a repeated request key can short-circuit recovery.
  await db
    .prepare(
      "UPDATE generation_jobs SET status = 'failed', completed_at = ?, error_category = 'TIMEOUT', failed_count = requested_count, retryable = 1 WHERE status = 'running' AND started_at < ?"
    )
    .bind(now, now - GENERATION_LOCK_TTL_MS)
    .run();
  if (requestKey) {
    const previous = await db.prepare("SELECT * FROM generation_jobs WHERE request_key = ?").bind(requestKey).first<any>();
    if (previous?.exam_id !== undefined && previous.exam_id !== exam.id) {
      throw new GenerationBusyError("Request key belongs to a different exam");
    }
    if (previous?.status === "success") {
      const persisted = await db
        .prepare("SELECT id, question_count FROM generated_tests WHERE id = ? AND exam_id = ?")
        .bind(previous.test_id, exam.id)
        .first<{ id: string; question_count: number }>();
      if (
        !persisted ||
        !Number.isInteger(previous.generated_count) ||
        previous.generated_count < 1 ||
        persisted.question_count !== previous.generated_count
      ) {
        throw new GenerationBusyError("Completed generation is not confirmed. Refresh the system monitor.");
      }
      return { testId: persisted.id, questionCount: persisted.question_count, jobId: previous.id };
    }
    if (previous) throw new GenerationBusyError("This generation request was already processed. Refresh the monitor.");
  }

  const id = crypto.randomUUID();
  const lockUntil = now + GENERATION_LOCK_TTL_MS;
  const lease = await db
    .prepare(
      "UPDATE exams SET generating_lock_until = ?, last_generation_status = 'running', last_generation_time = ? WHERE id = ? AND (generating_lock_until IS NULL OR generating_lock_until <= ?)"
    )
    .bind(lockUntil, now, exam.id, now)
    .run();
  if (!lease.meta.changes) throw new GenerationBusyError("Generation already running for this exam");

  try {
    await db
      .prepare(
        "INSERT INTO generation_jobs (id, exam_id, exam_name, source, requested_count, status, started_at, request_key) VALUES (?, ?, ?, ?, ?, 'running', ?, ?)"
      )
      .bind(id, exam.id, exam.exam_name, source, count, now, requestKey || null)
      .run();

    const effectivePrompt = (prompt || exam.ai_prompt || exam.generation_prompt || exam.custom_prompt_notes || "").trim();
    const {
      normalized: existingNormalized,
      hashes: existingHashes,
      stems: existingStems,
      concepts: existingConcepts,
      dedupeEntries,
    } = await loadExistingExamQuestionContext(
      db,
      exam.id,
      source !== "retry"
    );

    const effectiveTestKind: "full" | "topic" =
      options.testKind === "topic" || Boolean(options.topicId) ? "topic" : "full";

    let existingTopicTestsCount = 0;
    let topicDifficultyOverride = String(options.topicDifficultyOverride || "").trim().toLowerCase();
    if (effectiveTestKind === "topic" && options.topicId) {
      try {
        const cntRow = await db
          .prepare("SELECT COUNT(*) AS cnt FROM generated_tests WHERE exam_id = ? AND topic_id = ?")
          .bind(exam.id, options.topicId)
          .first<{ cnt?: number }>();
        existingTopicTestsCount = Number(cntRow?.cnt || 0);
      } catch {}
      if (!topicDifficultyOverride) {
        try {
          const topicRow = await db
            .prepare("SELECT difficulty_override FROM exam_topics WHERE id = ? AND exam_id = ?")
            .bind(options.topicId, exam.id)
            .first<{ difficulty_override?: string }>();
          topicDifficultyOverride = String(topicRow?.difficulty_override || "").trim().toLowerCase();
        } catch {}
      }
    }
    const topicPartNumber = existingTopicTestsCount + 1;

    let resolvedDiff: { difficulty: "easy" | "medium" | "hard" | "mixed"; cycleTag: "easy_booster" | "base" | "adaptive" | "override" | "progressive" };
    if (effectiveTestKind === "topic") {
      if (options.overrideDifficulty) {
        const rawExamDiff = String(exam.ai_difficulty || "mixed").trim().toLowerCase();
        if (rawExamDiff === "adaptive") {
          const stats = await computeAdaptiveExamScorePct(db, exam.id, options.topicTitle);
          resolvedDiff = {
            difficulty: resolveAdaptiveDifficulty(stats.avgScorePct, stats.attemptCount),
            cycleTag: "adaptive",
          };
        } else {
          resolvedDiff = {
            difficulty: (rawExamDiff === "easy" || rawExamDiff === "medium" || rawExamDiff === "hard" ? rawExamDiff : "mixed"),
            cycleTag: "override",
          };
        }
      } else {
        const boosterCheck = !topicDifficultyOverride
          ? resolveEffectiveDifficulty(exam.ai_difficulty, exam.easy_every_n_tests, testNumber)
          : null;
        if (boosterCheck && boosterCheck.cycleTag === "easy_booster") {
          resolvedDiff = boosterCheck;
        } else {
          const topicDiff = resolveTopicProgressiveDifficulty(topicPartNumber, topicDifficultyOverride);
          if (topicDiff === "adaptive") {
            const stats = await computeAdaptiveExamScorePct(db, exam.id, options.topicTitle);
            resolvedDiff = {
              difficulty: resolveAdaptiveDifficulty(stats.avgScorePct, stats.attemptCount),
              cycleTag: "adaptive",
            };
          } else {
            resolvedDiff = {
              difficulty: topicDiff,
              cycleTag: topicDifficultyOverride ? "base" : "progressive",
            };
          }
        }
      }
    } else {
      const rawBaseDiff = String(exam.ai_difficulty || "mixed").trim().toLowerCase();
      const adaptiveStats =
        rawBaseDiff === "adaptive" ? await computeAdaptiveExamScorePct(db, exam.id) : undefined;
      resolvedDiff = resolveEffectiveDifficulty(
        exam.ai_difficulty,
        exam.easy_every_n_tests,
        testNumber,
        adaptiveStats
      );
    }

    const syllabusContext = [exam.syllabus_outline, exam.syllabus]
      .map((s) => String(s || "").trim())
      .filter(Boolean)
      .join("\n");

    const skippedModels = new Set<string>();
    const aiResult = await generateQuestionsWithRouter(
      env,
      exam.exam_name,
      syllabusContext,
      count,
      effectivePrompt,
      fetch,
      {
        language: exam.ai_language || "bilingual",
        difficulty: resolvedDiff.difficulty,
        aiProvider: options.aiProvider,
        aiModel: options.aiModel,
        excludedNormalizedTexts: existingNormalized,
        existingStems,
        existingConcepts,
        allowPartial: true,
        skippedModels,
        topicFocus: options.topicTitle
          ? { title: options.topicTitle, unitName: options.topicUnitName }
          : undefined,
      }
    );

    const runningNormalized = new Set<string>(existingNormalized);
    const runningHashes = new Set<string>(existingHashes);
    const runningEntries: ExistingQuestionDedupeEntry[] = [...dedupeEntries];
    const runningStems: string[] = [...existingStems];
    const runningConcepts: string[] = [...existingConcepts];
    const runningConceptSet = new Set<string>(existingConcepts);
    const dedupedQuestions: GeneratedQuestionItem[] = [];

    const collectUniqueBatch = async (candidates: GeneratedQuestionItem[], batchTag: string): Promise<number> => {
      const { unique: exactDeduped } = await filterDuplicateQuestions(
        candidates,
        runningNormalized,
        runningHashes
      );
      let added = 0;
      for (let idx = 0; idx < exactDeduped.length && dedupedQuestions.length < count; idx++) {
        const q = exactDeduped[idx];
        const topicName = options.topicTitle || q.topic || "";
        const match = classifyQuestionMatch(q.questionText, topicName, runningEntries, 0.72);
        if (match.isDuplicate) {
          continue;
        }
        const annotated: GeneratedQuestionItem = {
          ...q,
          ...(topicName ? { topic: topicName } : {}),
          questionFingerprint: match.fingerprint,
          conceptKey: match.conceptKey,
          depthLevel: match.depthLevel,
          similarityScore: match.similarityScore,
        };
        dedupedQuestions.push(annotated);
        added++;
        const norm = normalizeQuestionText(q.questionText);
        if (norm) runningNormalized.add(norm);
        runningHashes.add(await hashQuestionText(q.questionText));
        runningStems.unshift(q.questionText.trim());
        if (match.conceptKey && !runningConceptSet.has(match.conceptKey)) {
          runningConceptSet.add(match.conceptKey);
          runningConcepts.unshift(match.conceptKey);
        }
        runningEntries.push({
          id: `${batchTag}_${idx}`,
          questionText: q.questionText,
          topic: topicName,
          fingerprint: match.fingerprint,
          conceptKey: match.conceptKey,
        });
      }
      return added;
    };

    await collectUniqueBatch(aiResult.questions, "batch0");

    // Top-up missing unique questions (up to 2 targeted AI retries) to satisfy exact pattern count
    for (let topUpAttempt = 1; topUpAttempt <= 2 && dedupedQuestions.length < count; topUpAttempt++) {
      const missingCount = count - dedupedQuestions.length;
      if (missingCount <= 0) break;
      try {
        const topUpRes = await generateQuestionsWithRouter(
          env,
          exam.exam_name,
          syllabusContext,
          missingCount,
          effectivePrompt,
          fetch,
          {
            language: exam.ai_language || "bilingual",
            difficulty: resolvedDiff.difficulty,
            aiProvider: options.aiProvider,
            aiModel: options.aiModel,
            excludedNormalizedTexts: runningNormalized,
            existingStems: runningStems.slice(0, 30),
            existingConcepts: runningConcepts.slice(0, 30),
            allowPartial: true,
            skippedModels,
            topicFocus: options.topicTitle
              ? { title: options.topicTitle, unitName: options.topicUnitName }
              : undefined,
          }
        );
        const added = await collectUniqueBatch(topUpRes.questions, `topup${topUpAttempt}`);
        if (added === 0) break;
      } catch (topUpErr) {
        if (dedupedQuestions.length === 0) {
          throw topUpErr;
        }
        break;
      }
    }

    if (dedupedQuestions.length === 0) {
      throw new Error("Generated question count was incomplete after deduplication");
    }

    const finalQuestionCount = dedupedQuestions.length;
    const isIncomplete = finalQuestionCount < count;
    const testId = crypto.randomUUID();
    const finish = Date.now();
    const { todayDate } = getIstTimeAndDate();

    const storedTestNumber =
      effectiveTestKind === "topic" ? `Part ${topicPartNumber}` : testNumber;
    const nextTestNumber =
      effectiveTestKind === "topic" ? String(exam.test_number || "Test 1") : incrementTestNumber(testNumber);
    const resolvedStatus = isIncomplete
      ? "draft"
      : (options.forceStatus || (await resolvePublishStatus(db, exam)));
    const reviewStatus = isIncomplete
      ? "needs_review"
      : (resolvedStatus === "live" ? "approved" : "pending");
    const reviewNote = isIncomplete
      ? `Incomplete after deduplication/top-up (${finalQuestionCount}/${count} unique questions). Repair before publishing.`
      : "";
    const generatedTitle =
      effectiveTestKind === "topic"
        ? formatTopicTestTitle(options.topicTitle || "Topic Practice", topicPartNumber)
        : `${exam.exam_name} - ${testNumber}`;
    const testTimeLimitMinutes =
      effectiveTestKind === "topic"
        ? Math.max(10, Math.round(finalQuestionCount * 0.75))
        : Math.max(1, Number(exam.time_limit_minutes || 30));

    const [gtCols, examCols, topicCols] = await Promise.all([
      getTableColumns(db, "generated_tests"),
      getTableColumns(db, "exams"),
      getTableColumns(db, "exam_topics"),
    ]);
    const hasTopicIdCol = gtCols.has("topic_id");
    const hasTestKindCol = gtCols.has("test_kind");
    const hasCycleTagCol = gtCols.has("cycle_tag");
    const hasReviewStatusCol = gtCols.has("review_status");
    const hasReviewNoteCol = gtCols.has("review_note");
    const hasGtTimeLimitCol = gtCols.has("time_limit_minutes");

    const insertCols = [
      "id", "exam_id", "exam_name", "test_number", "title", "generated_at", "status",
      "question_count", "syllabus_used", "prompt_used", "questions_json", "ai_provider", "ai_model",
      ...(hasTopicIdCol ? ["topic_id"] : []),
      ...(hasTestKindCol ? ["test_kind"] : []),
      ...(hasCycleTagCol ? ["cycle_tag"] : []),
      ...(hasReviewStatusCol ? ["review_status"] : []),
      ...(hasReviewNoteCol ? ["review_note"] : []),
      ...(hasGtTimeLimitCol ? ["time_limit_minutes"] : []),
    ];
    const insertBinds: Array<string | number | null> = [
      testId,
      exam.id,
      exam.exam_name,
      storedTestNumber,
      generatedTitle,
      finish,
      resolvedStatus,
      finalQuestionCount,
      syllabusContext,
      prompt,
      JSON.stringify(dedupedQuestions),
      aiResult.provider,
      aiResult.model,
      ...(hasTopicIdCol ? [options.topicId || null] : []),
      ...(hasTestKindCol ? [effectiveTestKind] : []),
      ...(hasCycleTagCol ? [resolvedDiff.cycleTag] : []),
      ...(hasReviewStatusCol ? [reviewStatus] : []),
      ...(hasReviewNoteCol ? [reviewNote] : []),
      ...(hasGtTimeLimitCol ? [testTimeLimitMinutes] : []),
    ];

    const examSetClauses: string[] = [
      "generating_lock_until = 0",
      "last_generation_status = 'success'",
      "last_generation_error = ''",
      "last_generation_time = ?",
    ];
    const examSetBinds: Array<string | number> = [finish];

    if (effectiveTestKind === "topic") {
      if (examCols.has("topic_test_counter")) {
        examSetClauses.push("topic_test_counter = COALESCE(topic_test_counter, 0) + 1");
      }
      if (source === "scheduled_topic") {
        if (examCols.has("last_topic_generated_date")) {
          examSetClauses.push("last_topic_generated_date = ?");
          examSetBinds.push(todayDate);
        }
        if (examCols.has("topic_consecutive_gen_failures")) {
          examSetClauses.push("topic_consecutive_gen_failures = 0");
        }
        if (examCols.has("topic_next_retry_after")) {
          examSetClauses.push("topic_next_retry_after = 0");
        }
      } else if (examCols.has("last_manual_generated_at")) {
        examSetClauses.push("last_manual_generated_at = ?");
        examSetBinds.push(finish);
      }
    } else {
      examSetClauses.push("test_number = ?");
      examSetBinds.push(nextTestNumber);
      if (source === "scheduled") {
        examSetClauses.push("last_generated_date = ?");
        examSetBinds.push(todayDate);
        if (examCols.has("last_full_generated_date")) {
          examSetClauses.push("last_full_generated_date = ?");
          examSetBinds.push(todayDate);
        }
        if (examCols.has("consecutive_gen_failures")) {
          examSetClauses.push("consecutive_gen_failures = 0");
        }
        if (examCols.has("next_retry_after")) {
          examSetClauses.push("next_retry_after = 0");
        }
      } else if (examCols.has("last_manual_generated_at")) {
        examSetClauses.push("last_manual_generated_at = ?");
        examSetBinds.push(finish);
      }
    }

    const statements = [
      db
        .prepare(
          `INSERT INTO generated_tests
        (${insertCols.join(", ")})
        SELECT ${insertCols.map(() => "?").join(", ")}
        WHERE EXISTS (SELECT 1 FROM exams WHERE id = ? AND generating_lock_until = ?)
          AND EXISTS (SELECT 1 FROM generation_jobs WHERE id = ? AND exam_id = ? AND status = 'running')`
        )
        .bind(
          ...insertBinds,
          exam.id,
          lockUntil,
          id,
          exam.id
        ),
      db
        .prepare(
          `UPDATE exams
        SET ${examSetClauses.join(", ")}
        WHERE id = ? AND generating_lock_until = ?
          AND EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)`
        )
        .bind(...examSetBinds, exam.id, lockUntil, testId, exam.id),
      db
        .prepare(
          `UPDATE generation_jobs
        SET status = 'success', generated_count = ?, completed_at = ?, test_id = ?
        WHERE id = ? AND exam_id = ? AND status = 'running'
          AND EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)`
        )
        .bind(finalQuestionCount, finish, testId, id, exam.id, testId, exam.id),
      db
        .prepare(
          `INSERT INTO generation_logs (id, exam_id, exam_name, status, message, timestamp)
        SELECT ?, ?, ?, 'success', ?, ?
        WHERE EXISTS (SELECT 1 FROM generation_jobs WHERE id = ? AND status = 'success' AND test_id = ?)`
        )
        .bind(
          id,
          exam.id,
          exam.exam_name,
          `Generated ${finalQuestionCount}/${count} questions via ${aiResult.provider}:${aiResult.model} (${resolvedDiff.difficulty}/${resolvedDiff.cycleTag}${isIncomplete ? "/needs_review" : ""})`,
          finish,
          id,
          testId
        ),
    ];

    if (effectiveTestKind === "topic" && options.topicId && topicCols.has("last_generated_at")) {
      statements.push(
        db
          .prepare(
            `UPDATE exam_topics SET last_generated_at = ? WHERE id = ? AND exam_id = ?
             AND EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)`
          )
          .bind(finish, options.topicId, exam.id, testId, exam.id)
      );
    }

    if (auditActor) {
      const audit = prepareAdminAuditLog(db, auditActor, {
        actionType: "GENERATE_NOW_TRIGGERED",
        description: `Triggered AI generation for exam '${exam.exam_name}' (${exam.id}) via ${aiResult.provider}:${aiResult.model}`,
        targetType: "generated_test",
        targetId: exam.id,
        metadata: {
          examId: exam.id,
          examName: exam.exam_name,
          questionCount: finalQuestionCount,
          requestedCount: count,
          testNumber: storedTestNumber,
          title: generatedTitle,
          provider: aiResult.provider,
          model: aiResult.model,
          testKind: effectiveTestKind,
          topicId: options.topicId || "",
          cycleTag: resolvedDiff.cycleTag,
          effectiveDifficulty: resolvedDiff.difficulty,
          reviewStatus,
        },
        condition: {
          sql: `EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?)
                AND EXISTS (SELECT 1 FROM generation_jobs WHERE id = ? AND status = 'success' AND test_id = ?)`,
          bindings: [testId, exam.id, id, testId],
        },
      });
      statements.push(audit.stmt);
    }

    if (typeof db.batch !== "function") throw new Error("Atomic D1 batch is required for generation");
    const result = await db.batch(statements);
    if (
      result.length !== statements.length ||
      result.some((row) => row?.success !== true || row?.meta?.changes !== 1)
    ) {
      throw new Error("Generated test publication was not fully acknowledged");
    }

    return {
      testId,
      title: generatedTitle,
      questionCount: dedupedQuestions.length,
      requestedCount: count,
      isIncomplete,
      reviewStatus,
      reviewNote,
      timeLimitMinutes: testTimeLimitMinutes,
      testNumber: storedTestNumber,
      nextTestNumber,
      jobId: id,
      status: resolvedStatus,
      provider: aiResult.provider,
      model: aiResult.model,
      testKind: effectiveTestKind,
      topicId: options.topicId || "",
      partNumber: effectiveTestKind === "topic" ? topicPartNumber : undefined,
      cycleTag: resolvedDiff.cycleTag,
      effectiveDifficulty: resolvedDiff.difficulty,
    };
  } catch (err) {
    const category = err instanceof GeminiProviderError ? err.code : "GENERATION_FAILED";
    const retryable = isTransientGenerationError(err);
    const diagnostic = formatGenerationErrorDetail(err);
    const failedAt = Date.now();
    const shouldLogGenerationFailure = err instanceof GeminiProviderError;
    try {
      const failureStatements = [
        db
          .prepare(
            "UPDATE exams SET generating_lock_until = 0, last_generation_status = 'failed', last_generation_error = ?, last_generation_time = ? WHERE id = ? AND generating_lock_until = ?"
          )
          .bind(diagnostic, failedAt, exam.id, lockUntil),
        db
          .prepare(
            "UPDATE generation_jobs SET status = 'failed', failed_count = requested_count, completed_at = ?, error_category = ?, retryable = ? WHERE id = ?"
          )
          .bind(failedAt, category, retryable ? 1 : 0, id),
      ];
      if (shouldLogGenerationFailure) {
        failureStatements.push(
          db
            .prepare(
              "INSERT INTO generation_logs (id, exam_id, exam_name, status, message, timestamp) VALUES (?, ?, ?, 'failed', ?, ?)"
            )
            .bind(id, exam.id, exam.exam_name, diagnostic, failedAt)
        );
      }
      await db.batch(failureStatements);
    } catch {
      /* Fallback if generation_logs table is absent or DB is temporarily unavailable. */
      try {
        await db.batch([
          db
            .prepare(
              "UPDATE exams SET generating_lock_until = 0, last_generation_status = 'failed', last_generation_error = ?, last_generation_time = ? WHERE id = ? AND generating_lock_until = ?"
            )
            .bind(diagnostic, failedAt, exam.id, lockUntil),
          db
            .prepare(
              "UPDATE generation_jobs SET status = 'failed', failed_count = requested_count, completed_at = ?, error_category = ?, retryable = ? WHERE id = ?"
            )
            .bind(failedAt, category, retryable ? 1 : 0, id),
        ]);
      } catch {
        /* The lease expires even if the database is unavailable. */
      }
    }
    throw err;
  }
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
        (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, syllabus_used, prompt_used, questions_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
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
        JSON.stringify(selected)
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

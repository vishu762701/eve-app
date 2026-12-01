// ============================================================================
// Phase 4: Scheduled AI Test Generation Cron Handler (Every 5 minutes)
// ============================================================================

import { runGeneration, GenerationBusyError } from "../services/generation";
import { getIstTimeAndDate, GeminiProviderError, incrementTestNumber } from "../ai/generator";
import { Env, ExamRow } from "../types";

async function resolveInitialScheduledTestNumber(db: D1Database, exam: ExamRow): Promise<string> {
  const configured = String(exam.test_number || "Test 1").trim() || "Test 1";
  const match = configured.match(/^(.*?)(\d+)$/);
  if (!match) {
    return configured;
  }
  const prefix = match[1];
  let nextNum = parseInt(match[2], 10);
  try {
    const { results } = await db
      .prepare("SELECT test_number FROM generated_tests WHERE exam_id = ?")
      .bind(exam.id)
      .all<{ test_number?: string }>();
    for (const row of results || []) {
      const m = String(row?.test_number || "").trim().match(/(\d+)$/);
      if (m) {
        const existingNum = parseInt(m[1], 10);
        if (Number.isFinite(existingNum) && existingNum >= nextNum) {
          nextNum = existingNum + 1;
        }
      }
    }
  } catch {
    // Fallback to configured exam.test_number if query fails.
  }
  return `${prefix}${nextNum}`;
}

export async function handleScheduledTestGeneration(event: ScheduledEvent, env: Env, ctx: ExecutionContext) {
  const db = env.DB;
  const { todayDate, currentTime } = getIstTimeAndDate();
  const now = Date.now();

  // Cleanup rate limits and bounded monitoring retention; preserve offline attempt sessions
  try {
    const nowSec = Math.floor(now / 1000);
    await db.batch([
      db.prepare("UPDATE generation_jobs SET status = 'failed', completed_at = ?, error_category = 'TIMEOUT', failed_count = requested_count, retryable = 1 WHERE status = 'running' AND started_at < ?").bind(now, now - 180_000),
      db.prepare("UPDATE exams SET generating_lock_until = 0, last_generation_status = 'failed', last_generation_error = 'TIMEOUT', last_generation_time = ? WHERE last_generation_status = 'running' AND generating_lock_until > 0 AND generating_lock_until <= ?").bind(now, now),
      db.prepare("DELETE FROM rate_limits WHERE reset_at < ?").bind(nowSec - 3600),
      db.prepare("DELETE FROM operation_events WHERE timestamp < ?").bind(now - 30 * 86400_000),
      db.prepare("DELETE FROM generation_jobs WHERE status != 'running' AND started_at < ?").bind(now - 30 * 86400_000),
      db.prepare("DELETE FROM generation_logs WHERE timestamp < ?").bind(now - 30 * 86400_000),
    ]);
  } catch (err: any) {
    console.error("[Scheduler] Cleanup failed:", err.message);
  }

  // Promote due scheduled broadcasts when notification scheduling columns exist
  try {
    const { results: cols } = await db.prepare("PRAGMA table_info(notifications)").bind().all<{ name?: string }>();
    const names = new Set((cols || []).map((r) => String(r?.name || "")));
    if (names.has("status") && names.has("scheduled_at") && names.has("updated_at")) {
      await db
        .prepare(
          "UPDATE notifications SET status = 'sent', sent_at = CASE WHEN scheduled_at > 0 THEN scheduled_at ELSE ? END, updated_at = ? WHERE status = 'scheduled' AND scheduled_at > 0 AND scheduled_at <= ?"
        )
        .bind(now, now, now)
        .run();
    }
  } catch (err: any) {
    console.error("[Scheduler] Broadcast promotion failed:", err?.message || err);
  }

  const model = env.GEMINI_MODEL || "gemini-3.5-flash-lite";

  const { results: exams } = await db
    .prepare("SELECT * FROM exams WHERE auto_generation_enabled IS NULL OR auto_generation_enabled != 0")
    .bind()
    .all<ExamRow>();

  if (!exams || exams.length === 0) {
    console.log(`[Scheduler Start] IST: ${todayDate} ${currentTime}, Model: ${model}, Exams Scanned: 0, Eligible: 0`);
    console.log("[Scheduler] No active auto-generation exams found.");
    return;
  }

  const eligibleExams = exams.filter((e) => {
    const autoGenTime = String(e.auto_gen_time || "00:00").trim();
    const lastGenDate = String(e.last_generated_date || "").trim();
    return currentTime >= autoGenTime && lastGenDate !== todayDate;
  });

  console.log(
    `[Scheduler Start] IST: ${todayDate} ${currentTime}, Model: ${model}, Exams Scanned: ${exams.length}, Eligible: ${eligibleExams.length}`
  );

  for (const exam of exams) {
    const examId = exam.id;
    const examName = exam.exam_name || "Mock Test";
    const autoGenTime = String(exam.auto_gen_time || "00:00").trim();
    const lastGenDate = String(exam.last_generated_date || "").trim();

    // Skip auto-generation for any exam that has sub-exams
    const hasSubExams = await db
      .prepare("SELECT 1 FROM exams WHERE parent_exam_id = ? LIMIT 1")
      .bind(examId)
      .first();
    if (hasSubExams) {
      console.log(`[Scheduler] Exam '${examName}' (${examId}) skipped: has sub-exams`);
      continue;
    }

    // Condition 1: Current IST time must be >= scheduled autoGenTime
    if (currentTime < autoGenTime) {
      console.log(`[Scheduler] Exam '${examName}' (${examId}) skipped: time not reached (${currentTime} < ${autoGenTime})`);
      continue;
    }

    // Condition 2: Must not have already generated today
    if (lastGenDate === todayDate) {
      console.log(`[Scheduler] Exam '${examName}' (${examId}) skipped: already generated today (${todayDate})`);
      continue;
    }

    // Condition 3: Lock check for idempotency (10 minute lock)
    if (exam.generating_lock_until && now < exam.generating_lock_until) {
      console.log(`[Scheduler] Exam '${examName}' (${examId}) skipped: locked (generatingLockUntil: ${exam.generating_lock_until})`);
      continue;
    }

    const count = Math.max(1, Math.min(10, Number((exam as any).auto_gen_count || 1)));
    let currentTestNumber = await resolveInitialScheduledTestNumber(db, exam);
    const prompt = exam.ai_prompt || exam.generation_prompt || exam.custom_prompt_notes || "";

    for (let i = 0; i < count; i++) {
      const runTestNumber = currentTestNumber;
      const examForRun: ExamRow = { ...exam, test_number: runTestNumber };
      try {
        const result = await runGeneration(
          env,
          examForRun,
          Number(exam.question_count || 20),
          runTestNumber,
          prompt,
          "scheduled",
          `scheduled:${exam.id}:${todayDate}:${i + 1}`
        );
        currentTestNumber = result?.nextTestNumber || incrementTestNumber(runTestNumber);
      } catch (err) {
        console.warn(
          `Scheduled generation (${i + 1}/${count}) for ${examId}:`,
          err instanceof GenerationBusyError ? "BUSY" : err instanceof GeminiProviderError ? err.code : "GENERATION_FAILED"
        );
        currentTestNumber = incrementTestNumber(runTestNumber);
      }
    }
  }
}

// ============================================================================
// Phase 4: Scheduled AI Test Generation Cron Handler (Every 5 minutes)
// ============================================================================

import { runGeneration, GenerationBusyError, GENERATION_LOCK_TTL_MS } from "../services/generation";
import {
  formatGenerationErrorDetail,
  getIstTimeAndDate,
  GeminiProviderError,
  incrementTestNumber,
  isTransientGenerationError,
  resolveEffectiveDifficulty,
} from "../ai/generator";
import { Env, ExamRow, ExamTopicRow } from "../types";
import { readAppConfig } from "../util/appConfig";
import { dispatchRoomMessagePush } from "../util/fcmPush";
import { escapeTelegramHtml, notifyOwnersTelegram } from "../services/telegramAdminAlerts";
import { getTableColumns } from "../util/avatarMedia";

export const MAX_GENERATIONS_PER_CRON_TICK = 2;
export const TRANSIENT_NEXT_DAY_COOLDOWN_MS = 12 * 60 * 60_000;

export interface RetryBackoffDecision {
  nextFailures: number;
  delayMs: number;
  nextRetryAfter: number;
  autoPause: boolean;
  deferToNextDay: boolean;
}

/**
 * Self-healing 3-attempt exponential backoff:
 * Fail #1 -> retry after 15m; Fail #2 -> retry after 60m;
 * Fail #3+ on transient AI errors -> keep Autopilot ON, reset failures, defer 12h (next quota window);
 * Fail #3+ on hard config/auth errors -> auto-pause until admin intervenes.
 */
export function computeRetryBackoffDecision(
  currentFailures: number,
  nowMs: number = Date.now(),
  isTransient: boolean = true
): RetryBackoffDecision {
  const safeCurrent = Math.max(0, Math.floor(Number(currentFailures) || 0));
  const nextFailures = safeCurrent + 1;
  if (nextFailures === 1) {
    const delayMs = 15 * 60_000;
    return { nextFailures, delayMs, nextRetryAfter: nowMs + delayMs, autoPause: false, deferToNextDay: false };
  }
  if (nextFailures === 2) {
    const delayMs = 60 * 60_000;
    return { nextFailures, delayMs, nextRetryAfter: nowMs + delayMs, autoPause: false, deferToNextDay: false };
  }
  if (isTransient) {
    return {
      nextFailures: 0,
      delayMs: TRANSIENT_NEXT_DAY_COOLDOWN_MS,
      nextRetryAfter: nowMs + TRANSIENT_NEXT_DAY_COOLDOWN_MS,
      autoPause: false,
      deferToNextDay: true,
    };
  }
  return { nextFailures, delayMs: 0, nextRetryAfter: 0, autoPause: true, deferToNextDay: false };
}

/**
 * Weighted Round-Robin topic selector for Topic Autopilot:
 * 1. Active topics with existingSetCount < targetSetsPerTopic
 * 2. Lowest existingSetCount ASC (every topic gets Set 1 before any gets Set 2)
 * 3. Highest syllabus_weight DESC
 * 4. Oldest last_generated_at ASC
 * 5. Lowest sort_order ASC
 */
export function selectNextTopicForAutopilot(
  topics: ExamTopicRow[],
  existingSetCounts: Map<string, number>,
  targetSetsPerTopic: number = 3
): ExamTopicRow | null {
  const target = Math.max(1, Math.min(10, Math.floor(Number(targetSetsPerTopic) || 3)));
  const candidates = (topics || []).filter((t) => {
    if (!t || !t.id) return false;
    const isActive = t.is_active === undefined || t.is_active === null ? true : Number(t.is_active) !== 0;
    if (!isActive) return false;
    const count = existingSetCounts.get(t.id) || 0;
    return count < target;
  });
  if (candidates.length === 0) return null;

  candidates.sort((a, b) => {
    const countA = existingSetCounts.get(a.id) || 0;
    const countB = existingSetCounts.get(b.id) || 0;
    if (countA !== countB) return countA - countB;

    const weightA = Number(a.syllabus_weight || 0);
    const weightB = Number(b.syllabus_weight || 0);
    if (weightA !== weightB) return weightB - weightA;

    const lastA = Number(a.last_generated_at || 0);
    const lastB = Number(b.last_generated_at || 0);
    if (lastA !== lastB) return lastA - lastB;

    return Number(a.sort_order || 0) - Number(b.sort_order || 0);
  });

  return candidates[0];
}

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
      .prepare(
        "SELECT test_number FROM generated_tests WHERE exam_id = ? AND COALESCE(test_kind, 'full') != 'topic' AND (topic_id IS NULL OR topic_id = '')"
      )
      .bind(exam.id)
      .all<{ test_number?: string }>()
      .catch(async () =>
        db.prepare("SELECT test_number FROM generated_tests WHERE exam_id = ?").bind(exam.id).all<{ test_number?: string }>()
      );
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

export async function promoteDueScheduledRoomMessages(
  env: Env,
  now: number = Date.now(),
  ctx?: Pick<ExecutionContext, "waitUntil">
): Promise<number> {
  const db = env.DB;
  try {
    const tableExists = await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'eve_room_messages' LIMIT 1")
      .first();
    if (!tableExists) return 0;

    const { results: dueRows } = await db
      .prepare(
        `SELECT m.id, m.room_id, m.text, m.media_type, m.poll_json, m.is_silent, m.scheduled_at, r.title as room_title
         FROM eve_room_messages m
         LEFT JOIN eve_rooms r ON r.id = m.room_id
         WHERE m.status = 'scheduled' AND m.scheduled_at > 0 AND m.scheduled_at <= ?
         ORDER BY m.scheduled_at ASC, m.id ASC
         LIMIT 100`
      )
      .bind(now)
      .all<{
        id: number;
        room_id: string;
        text: string;
        media_type: string;
        poll_json: string;
        is_silent: number;
        scheduled_at: number;
        room_title?: string;
      }>();

    const rows = dueRows || [];
    if (rows.length === 0) return 0;

    let promoted = 0;
    const cfg = await readAppConfig(db).catch(() => null);
    for (const row of rows) {
      const effectiveAt = Number(row.scheduled_at || 0) > 0 ? Number(row.scheduled_at) : now;
      const batchRes = await db.batch([
        db
          .prepare(
            "UPDATE eve_room_messages SET status = 'sent', created_at = ? WHERE id = ? AND status = 'scheduled'"
          )
          .bind(effectiveAt, row.id),
        db
          .prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = ?")
          .bind(now, row.room_id),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT ?, 'message_created', ?, ?, ? WHERE EXISTS (SELECT 1 FROM eve_room_messages WHERE id = ? AND status = 'sent')"
          )
          .bind(
            row.room_id,
            row.id,
            JSON.stringify({ mediaType: row.media_type || "", isSilent: Boolean(row.is_silent), promotedFromScheduled: true }),
            now,
            row.id
          ),
      ]);
      if ((batchRes[0]?.meta?.changes ?? 0) === 1) {
        promoted++;
        if (!row.is_silent) {
          let previewText = String(row.text || "").trim();
          if (!previewText && row.poll_json) {
            try {
              previewText = String(JSON.parse(row.poll_json)?.question || "").trim();
            } catch {}
          }
          const roomTitle =
            row.room_id === "announcements" && cfg?.announcementChannelName
              ? cfg.announcementChannelName
              : String(row.room_title || "Announcements");
          const pushPromise = dispatchRoomMessagePush(env, {
            roomId: row.room_id,
            roomTitle,
            msgId: Number(row.id),
            previewText,
            mediaType: row.media_type || "",
            isSilent: false,
          }).catch(() => {});
          if (ctx && typeof ctx.waitUntil === "function") {
            ctx.waitUntil(pushPromise);
          } else {
            await pushPromise;
          }
        }
      }
    }
    return promoted;
  } catch (err: any) {
    console.error("[Scheduler] Room scheduled message promotion failed:", err?.message || err);
    return 0;
  }
}

export async function handleScheduledTestGeneration(event: ScheduledEvent, env: Env, ctx: ExecutionContext) {
  const db = env.DB;
  const { todayDate, currentTime } = getIstTimeAndDate();
  const now = Date.now();

  // Cleanup rate limits and bounded monitoring retention; preserve offline attempt sessions
  try {
    const nowSec = Math.floor(now / 1000);
    await db.batch([
      db.prepare("UPDATE generation_jobs SET status = 'failed', completed_at = ?, error_category = 'TIMEOUT', failed_count = requested_count, retryable = 1 WHERE status = 'running' AND started_at < ?").bind(now, now - GENERATION_LOCK_TTL_MS),
      db.prepare("UPDATE exams SET generating_lock_until = 0, last_generation_status = 'failed', last_generation_error = 'TIMEOUT', last_generation_time = ? WHERE last_generation_status = 'running' AND generating_lock_until > 0 AND generating_lock_until <= ?").bind(now, now),
      db.prepare("DELETE FROM rate_limits WHERE reset_at < ?").bind(nowSec - 3600),
      db.prepare("DELETE FROM operation_events WHERE timestamp < ?").bind(now - 30 * 86400_000),
      db.prepare("DELETE FROM generation_jobs WHERE status != 'running' AND started_at < ?").bind(now - 30 * 86400_000),
      db.prepare("DELETE FROM generation_logs WHERE timestamp < ?").bind(now - 30 * 86400_000),
    ]);
  } catch (err: any) {
    console.error("[Scheduler] Cleanup failed:", err.message);
  }

  // Promote due scheduled broadcasts
  try {
    await db
      .prepare(
        "UPDATE notifications SET status = 'sent', sent_at = CASE WHEN scheduled_at > 0 THEN scheduled_at ELSE ? END, updated_at = ? WHERE status = 'scheduled' AND scheduled_at > 0 AND scheduled_at <= ?"
      )
      .bind(now, now, now)
      .run();
  } catch (err: any) {
    console.error("[Scheduler] Broadcast promotion failed:", err?.message || err);
  }

  await promoteDueScheduledRoomMessages(env, now, ctx);

  const cfg = await readAppConfig(db).catch(() => null);
  const model = cfg?.aiModel || env.GEMINI_MODEL || "gemini-3.8-flash";
  const examCols = await getTableColumns(db, "exams");
  const hasTopicAutoGenCol = examCols.has("topic_auto_gen_enabled");
  const hasLastFullCol = examCols.has("last_full_generated_date");
  const hasLastTopicCol = examCols.has("last_topic_generated_date");
  const hasFailureCols = examCols.has("consecutive_gen_failures") && examCols.has("next_retry_after");
  const hasTopicFailureCols = examCols.has("topic_consecutive_gen_failures") && examCols.has("topic_next_retry_after");

  const whereClause = hasTopicAutoGenCol
    ? "WHERE auto_generation_enabled IS NULL OR auto_generation_enabled != 0 OR topic_auto_gen_enabled = 1"
    : "WHERE auto_generation_enabled IS NULL OR auto_generation_enabled != 0";

  const { results: exams } = await db
    .prepare(`SELECT * FROM exams ${whereClause}`)
    .bind()
    .all<ExamRow>();

  if (!exams || exams.length === 0) {
    console.log(`[Scheduler Start] IST: ${todayDate} ${currentTime}, Model: ${model}, Exams Scanned: 0, Eligible: 0`);
    console.log("[Scheduler] No active auto-generation exams found.");
    return;
  }

  const eligibleExams = exams.filter((e) => {
    const autoGenTime = String(e.auto_gen_time || "00:00").trim();
    const fullEnabled = e.auto_generation_enabled === undefined || e.auto_generation_enabled === null || Number(e.auto_generation_enabled) !== 0;
    const topicEnabled = Number(e.topic_auto_gen_enabled || 0) === 1;
    const lastFullDate = String((hasLastFullCol ? e.last_full_generated_date : "") || e.last_generated_date || "").trim();
    const lastTopicDate = String((hasLastTopicCol ? e.last_topic_generated_date : "") || "").trim();
    const fullDue = fullEnabled && currentTime >= autoGenTime && lastFullDate !== todayDate && now >= Number(e.next_retry_after || 0);
    const topicDue = topicEnabled && currentTime >= autoGenTime && lastTopicDate !== todayDate && now >= Number(e.topic_next_retry_after || 0);
    return fullDue || topicDue;
  });

  const getOldestDueDate = (e: ExamRow): string => {
    const fullEnabled = e.auto_generation_enabled === undefined || e.auto_generation_enabled === null || Number(e.auto_generation_enabled) !== 0;
    const topicEnabled = Number(e.topic_auto_gen_enabled || 0) === 1;
    const lastFullDate = String((hasLastFullCol ? e.last_full_generated_date : "") || e.last_generated_date || "").trim();
    const lastTopicDate = String((hasLastTopicCol ? e.last_topic_generated_date : "") || "").trim();
    const dates: string[] = [];
    if (fullEnabled && lastFullDate !== todayDate && now >= Number(e.next_retry_after || 0)) {
      dates.push(lastFullDate);
    }
    if (topicEnabled && lastTopicDate !== todayDate && now >= Number(e.topic_next_retry_after || 0)) {
      dates.push(lastTopicDate);
    }
    if (dates.length === 0) return "9999-99-99";
    dates.sort();
    return dates[0];
  };

  eligibleExams.sort((a, b) => getOldestDueDate(a).localeCompare(getOldestDueDate(b)));

  console.log(
    `[Scheduler Start] IST: ${todayDate} ${currentTime}, Model: ${model}, Exams Scanned: ${exams.length}, Eligible: ${eligibleExams.length}`
  );

  let processedDueExamsInTick = 0;

  for (const exam of eligibleExams) {
    if (processedDueExamsInTick >= MAX_GENERATIONS_PER_CRON_TICK) {
      console.log(
        `[Scheduler] Per-tick cap (${MAX_GENERATIONS_PER_CRON_TICK}) reached; remaining due exams deferred to next 5-min cron tick.`
      );
      break;
    }

    const examId = exam.id;
    const examName = exam.exam_name || "Mock Test";
    const autoGenTime = String(exam.auto_gen_time || "00:00").trim();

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

    // Condition 2: Lock check for idempotency
    if (exam.generating_lock_until && now < exam.generating_lock_until) {
      console.log(`[Scheduler] Exam '${examName}' (${examId}) skipped: locked (generatingLockUntil: ${exam.generating_lock_until})`);
      continue;
    }

    let examRanGenerationInTick = false;
    const prompt = exam.ai_prompt || exam.generation_prompt || exam.custom_prompt_notes || "";

    // --- Track A: Full-Mock Nightly Autopilot ---
    const fullEnabled =
      exam.auto_generation_enabled === undefined ||
      exam.auto_generation_enabled === null ||
      Number(exam.auto_generation_enabled) !== 0;
    const lastFullDate = String((hasLastFullCol ? exam.last_full_generated_date : "") || exam.last_generated_date || "").trim();
    const fullNextRetry = Number(exam.next_retry_after || 0);

    if (fullEnabled && lastFullDate !== todayDate && now >= fullNextRetry) {
      examRanGenerationInTick = true;
      const count = Math.max(1, Math.min(10, Number((exam as any).auto_gen_count || 1)));
      let currentTestNumber = await resolveInitialScheduledTestNumber(db, exam);

      for (let i = 0; i < count; i++) {
        const runTestNumber = currentTestNumber;
        const examForRun: ExamRow = { ...exam, test_number: runTestNumber };
        const cycleInfo = resolveEffectiveDifficulty(
          examForRun.ai_difficulty,
          examForRun.easy_every_n_tests,
          runTestNumber
        );
        try {
          console.log(
            `[Scheduler] Exam '${examName}' (${examId}) generating ${runTestNumber} with difficulty=${cycleInfo.difficulty} (${cycleInfo.cycleTag})`
          );
          const retryAttempt = Math.max(1, Number(exam.consecutive_gen_failures || 0) + 1);
          const requestKey =
            retryAttempt > 1
              ? `scheduled:${exam.id}:${todayDate}:${i + 1}:try${retryAttempt}`
              : `scheduled:${exam.id}:${todayDate}:${i + 1}`;
          const result = await runGeneration(
            env,
            examForRun,
            Number(exam.question_count || 20),
            runTestNumber,
            prompt,
            "scheduled",
            requestKey
          );
          currentTestNumber = result?.nextTestNumber || incrementTestNumber(runTestNumber);
        } catch (err) {
          const detail = formatGenerationErrorDetail(err);
          console.warn(`Scheduled generation (${i + 1}/${count}) for ${examId}: ${detail}`);
          if (err instanceof GenerationBusyError) {
            break;
          }
          if (hasFailureCols) {
            const isTransient = isTransientGenerationError(err);
            const decision = computeRetryBackoffDecision(Number(exam.consecutive_gen_failures || 0), Date.now(), isTransient);
            const errNote = decision.autoPause
              ? `AUTO_PAUSED_3_FAILURES: ${detail}`
              : decision.deferToNextDay
              ? `TRANSIENT_COOLDOWN_NEXT_DAY: ${detail}`
              : detail;
            await db
              .prepare(
                `UPDATE exams
                 SET consecutive_gen_failures = ?, next_retry_after = ?, last_generation_error = ?,
                     auto_generation_enabled = CASE WHEN ? = 1 THEN 0 ELSE auto_generation_enabled END
                 WHERE id = ?`
              )
              .bind(decision.nextFailures, decision.nextRetryAfter, errNote, decision.autoPause ? 1 : 0, examId)
              .run()
              .catch(() => {});
            if (decision.autoPause) {
              await notifyOwnersTelegram(
                env,
                `⚠️ <b>Auto-Generation Paused</b>\n` +
                  `📚 <b>Exam:</b> ${escapeTelegramHtml(examName)}\n` +
                  `🤖 <b>Mode:</b> Nightly Full Mock\n` +
                  `❌ <b>Reason:</b> 3 consecutive failures (<code>${escapeTelegramHtml(detail)}</code>)\n` +
                  `🛠 Open Exam → Autopilot to review & re-enable.`
              ).catch(() => {});
            } else if (decision.deferToNextDay) {
              await notifyOwnersTelegram(
                env,
                `⏳ <b>Auto-Generation Delayed to Tomorrow</b>\n` +
                  `📚 <b>Exam:</b> ${escapeTelegramHtml(examName)}\n` +
                  `🤖 <b>Mode:</b> Nightly Full Mock\n` +
                  `ℹ️ Delayed to tomorrow after 3 temporary AI retries — Autopilot remains ON.\n` +
                  `❌ <b>Reason:</b> <code>${escapeTelegramHtml(detail)}</code>`
              ).catch(() => {});
            }
          }
          break;
        }
      }
    }

    // --- Track B: Weighted Round-Robin Topic Autopilot ---
    const topicEnabled = Number(exam.topic_auto_gen_enabled || 0) === 1;
    const lastTopicDate = String((hasLastTopicCol ? exam.last_topic_generated_date : "") || "").trim();
    const topicNextRetry = Number(exam.topic_next_retry_after || 0);

    if (topicEnabled && lastTopicDate !== todayDate && now >= topicNextRetry) {
      examRanGenerationInTick = true;
      try {
        const [{ results: topicRows }, { results: existingCounts }] = await Promise.all([
          db
            .prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY sort_order ASC, created_at ASC")
            .bind(examId)
            .all<ExamTopicRow>(),
          db
            .prepare(
              "SELECT topic_id, COUNT(*) AS cnt FROM generated_tests WHERE exam_id = ? AND topic_id IS NOT NULL AND topic_id != '' GROUP BY topic_id"
            )
            .bind(examId)
            .all<{ topic_id: string; cnt: number }>(),
        ]);

        const countMap = new Map<string, number>();
        for (const row of existingCounts || []) {
          if (row?.topic_id) {
            countMap.set(row.topic_id, Number(row.cnt || 0));
          }
        }

        const topics = topicRows || [];
        const topicDailyCount = Math.max(1, Math.min(5, Number(exam.topic_daily_count ?? 1) || 1));
        const targetSets = Math.max(1, Math.min(10, Number(exam.topic_target_sets_per_topic ?? 3) || 3));
        const topicQs = Math.max(5, Math.min(50, Number(exam.topic_questions_per_test ?? 20) || 20));

        for (let tRun = 0; tRun < topicDailyCount; tRun++) {
          const picked = selectNextTopicForAutopilot(topics, countMap, targetSets);
          if (!picked) {
            console.log(`[Scheduler] Topic Autopilot for '${examName}' (${examId}): all active topics reached ${targetSets} sets`);
            break;
          }
          const currentSetCount = countMap.get(picked.id) || 0;
          try {
            console.log(
              `[Scheduler] Topic Autopilot '${examName}' (${examId}) generating '${picked.title}' (Part ${currentSetCount + 1}, ${topicQs} Qs)`
            );
            const topicRetryAttempt = Math.max(1, Number(exam.topic_consecutive_gen_failures || 0) + 1);
            const topicRequestKey =
              topicRetryAttempt > 1
                ? `scheduled_topic:${examId}:${todayDate}:${picked.id}:${tRun + 1}:try${topicRetryAttempt}`
                : `scheduled_topic:${examId}:${todayDate}:${picked.id}:${tRun + 1}`;
            await runGeneration(
              env,
              exam,
              topicQs,
              `Part ${currentSetCount + 1}`,
              prompt,
              "scheduled_topic",
              topicRequestKey,
              undefined,
              {
                topicId: picked.id,
                topicTitle: picked.title,
                topicUnitName: picked.unit_name || "",
                topicDifficultyOverride: picked.difficulty_override || "",
                testKind: "topic",
              }
            );
            countMap.set(picked.id, currentSetCount + 1);
            picked.last_generated_at = Date.now();
          } catch (err) {
            const detail = formatGenerationErrorDetail(err);
            console.warn(`Scheduled topic generation (${tRun + 1}/${topicDailyCount}) for ${examId}: ${detail}`);
            if (err instanceof GenerationBusyError) {
              break;
            }
            if (hasTopicFailureCols) {
              const isTransient = isTransientGenerationError(err);
              const decision = computeRetryBackoffDecision(Number(exam.topic_consecutive_gen_failures || 0), Date.now(), isTransient);
              const errNote = decision.autoPause
                ? `TOPIC_AUTO_PAUSED_3_FAILURES: ${detail}`
                : decision.deferToNextDay
                ? `TOPIC_TRANSIENT_COOLDOWN_NEXT_DAY: ${detail}`
                : detail;
              await db
                .prepare(
                  `UPDATE exams
                   SET topic_consecutive_gen_failures = ?, topic_next_retry_after = ?, last_generation_error = ?,
                       topic_auto_gen_enabled = CASE WHEN ? = 1 THEN 0 ELSE topic_auto_gen_enabled END
                   WHERE id = ?`
                )
                .bind(decision.nextFailures, decision.nextRetryAfter, errNote, decision.autoPause ? 1 : 0, examId)
                .run()
                .catch(() => {});
              if (decision.autoPause) {
                await notifyOwnersTelegram(
                  env,
                  `⚠️ <b>Topic Autopilot Paused</b>\n` +
                    `📚 <b>Exam:</b> ${escapeTelegramHtml(examName)}\n` +
                    `🎯 <b>Topic:</b> ${escapeTelegramHtml(picked.title)}\n` +
                    `❌ <b>Reason:</b> 3 consecutive failures (<code>${escapeTelegramHtml(detail)}</code>)\n` +
                    `🛠 Open Exam → Topics → Topic Autopilot to resume.`
                ).catch(() => {});
              } else if (decision.deferToNextDay) {
                await notifyOwnersTelegram(
                  env,
                  `⏳ <b>Topic Autopilot Delayed to Tomorrow</b>\n` +
                    `📚 <b>Exam:</b> ${escapeTelegramHtml(examName)}\n` +
                    `🎯 <b>Topic:</b> ${escapeTelegramHtml(picked.title)}\n` +
                    `ℹ️ Delayed to tomorrow after 3 temporary AI retries — Autopilot remains ON.\n` +
                    `❌ <b>Reason:</b> <code>${escapeTelegramHtml(detail)}</code>`
                ).catch(() => {});
              }
            }
            break;
          }
        }
      } catch (topicErr: any) {
        console.warn(`[Scheduler] Topic Autopilot load failed for ${examId}:`, topicErr?.message || topicErr);
      }
    }

    if (examRanGenerationInTick) {
      processedDueExamsInTick++;
    }
  }
}

// ============================================================================
// Pack 7B: Atomic Student Notification Inbox + D1 Push Outbox & Bounded Drain
// Reuses existing `student_notifications` table from migration 0057.
// ============================================================================

import { Env } from "../types";
import { sendSingleFcmPush } from "../util/fcmPush";

export const DISMISS_REASONS = ["verified_correct", "already_fixed", "unclear_report"] as const;
export type DismissReason = (typeof DISMISS_REASONS)[number];

export const OUTBOX_MAX_RECIPIENTS = 40;
export const OUTBOX_CONCURRENCY = 5;
export const OUTBOX_MAX_ATTEMPTS = 5;

export function isValidDismissReason(value: unknown): value is DismissReason {
  return typeof value === "string" && (DISMISS_REASONS as readonly string[]).includes(value.trim());
}

export function buildReportGroupKey(questionId: string, reportType: string, reportCycleId: number): string {
  const safeQ = String(questionId || "").trim();
  const safeT = String(reportType || "content").trim().toLowerCase() === "technical" ? "technical" : "content";
  const safeC = Math.max(1, Math.floor(Number(reportCycleId) || 1));
  return `${safeQ}::${safeT}::${safeC}`;
}

export function buildReportResolutionMessage(params: {
  outcome: "fixed" | "dismissed" | "deleted";
  examName?: string | null;
  dismissReason?: DismissReason | string | null;
  resolutionNote?: string | null;
}): { title: string; body: string; kind: string } {
  const examLabel = String(params.examName || "").trim();
  const inExam = examLabel ? ` in ${examLabel}` : "";
  const extraNote = String(params.resolutionNote || "").trim();
  const noteSuffix = extraNote ? ` Note: ${extraNote}` : "";

  if (params.outcome === "deleted") {
    return {
      kind: "report_fixed",
      title: "Reported Question Removed",
      body: `Thanks for flagging the issue${inExam}. We removed that question so your future practice stays accurate.${noteSuffix}`.slice(0, 480),
    };
  }
  if (params.outcome === "fixed") {
    return {
      kind: "report_fixed",
      title: "Reported Question Fixed",
      body: `Thank you for helping improve EVE! The question you reported${inExam} has been updated and fixed.${noteSuffix}`.slice(0, 480),
    };
  }

  const reason = String(params.dismissReason || "verified_correct").trim();
  if (reason === "already_fixed") {
    return {
      kind: "report_dismissed",
      title: "Report Update: Already Fixed",
      body: `Thanks for reporting the question${inExam}. This issue was already fixed in our latest update.${noteSuffix}`.slice(0, 480),
    };
  }
  if (reason === "unclear_report") {
    return {
      kind: "report_dismissed",
      title: "Could You Share More Details?",
      body: `We reviewed your report${inExam} but need a bit more detail to fix it. Please report again with a short note explaining the exact issue.${noteSuffix}`.slice(0, 480),
    };
  }
  return {
    kind: "report_dismissed",
    title: "Report Reviewed: Verified Correct",
    body: `Thank you for checking carefully! Our team reviewed the reported question${inExam} and verified the answer and content are correct.${noteSuffix}`.slice(0, 480),
  };
}

export function prepareReportNotificationStatements(
  db: D1Database,
  params: {
    userIds: string[];
    groupKey: string;
    questionId: string;
    examId?: string | null;
    examName?: string | null;
    reportCycleId: number;
    outcome: "fixed" | "dismissed" | "deleted";
    dismissReason?: string | null;
    resolutionNote?: string | null;
    now?: number;
  }
): D1PreparedStatement[] {
  const uniqueUsers = Array.from(
    new Set((params.userIds || []).map((id) => String(id || "").trim()).filter(Boolean))
  );
  if (uniqueUsers.length === 0) return [];

  const now = params.now ?? Date.now();
  const copy = buildReportResolutionMessage({
    outcome: params.outcome,
    examName: params.examName,
    dismissReason: params.dismissReason,
    resolutionNote: params.resolutionNote,
  });

  const metadataObj = {
    examId: String(params.examId || "").trim(),
    questionId: String(params.questionId || "").trim(),
    reportGroupKey: params.groupKey,
    reportCycleId: Math.max(1, Number(params.reportCycleId) || 1),
    outcome: params.outcome,
    ...(params.dismissReason ? { dismissReason: String(params.dismissReason).trim() } : {}),
  };
  const metadataJson = JSON.stringify(metadataObj);

  const pushPayload = {
    type: copy.kind,
    examId: metadataObj.examId,
    questionId: metadataObj.questionId,
    reportGroupKey: params.groupKey,
  };
  const pushPayloadJson = JSON.stringify(pushPayload);

  const stmts: D1PreparedStatement[] = [];
  for (const userId of uniqueUsers) {
    const idempotencyKey = `rep:${params.groupKey}:${userId}`.slice(0, 180);
    const notifId = `rn_${idempotencyKey}`.slice(0, 180);
    const outboxId = `ob_${idempotencyKey}`.slice(0, 180);

    // Insert into existing student_notifications table (migration 0057)
    // SELECT ... WHERE EXISTS ensures FK safety if a synthetic/deleted userId appears in legacy reports.
    stmts.push(
      db
        .prepare(
          `INSERT OR IGNORE INTO student_notifications
             (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
           SELECT ?, ?, ?, ?, ?, ?, ?, 0, ?
           WHERE EXISTS (SELECT 1 FROM users WHERE id = ?)`
        )
        .bind(notifId, userId, copy.title, copy.body, copy.kind, params.groupKey, metadataJson, now, userId)
    );
    stmts.push(
      db
        .prepare(
          `INSERT OR IGNORE INTO notification_push_outbox
             (id, idempotency_key, student_notification_id, user_id, title, body, payload_json, status, attempts, next_retry_at, last_error, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', 0, ?, '', ?)`
        )
        .bind(outboxId, idempotencyKey, notifId, userId, copy.title, copy.body, pushPayloadJson, now, now)
    );
  }
  return stmts;
}

export interface OutboxDrainResult {
  claimed: number;
  sent: number;
  retried: number;
  deadLettered: number;
  skippedNoToken: number;
  tokensCleared: number;
}

export async function drainNotificationOutbox(
  env: Env,
  options?: {
    now?: number;
    maxRecipients?: number;
    concurrency?: number;
    fetchImpl?: typeof fetch;
  }
): Promise<OutboxDrainResult> {
  const db = env.DB;
  const now = options?.now ?? Date.now();
  const maxRecipients = Math.max(1, Math.min(options?.maxRecipients ?? OUTBOX_MAX_RECIPIENTS, OUTBOX_MAX_RECIPIENTS));
  const concurrency = Math.max(1, Math.min(options?.concurrency ?? OUTBOX_CONCURRENCY, OUTBOX_CONCURRENCY));
  const fetchImpl = options?.fetchImpl ?? fetch;

  const summary: OutboxDrainResult = {
    claimed: 0,
    sent: 0,
    retried: 0,
    deadLettered: 0,
    skippedNoToken: 0,
    tokensCleared: 0,
  };
  if (!db) return summary;

  let rows: Array<{
    id: string;
    user_id: string;
    title: string;
    body: string;
    payload_json: string;
    attempts: number;
    fcm_token: string | null;
  }> = [];

  try {
    const res = await db
      .prepare(
        `SELECT o.id, o.user_id, o.title, o.body, o.payload_json, o.attempts, u.fcm_token
         FROM notification_push_outbox o
         LEFT JOIN users u ON u.id = o.user_id
         WHERE o.status = 'pending' AND o.next_retry_at <= ?
         ORDER BY o.next_retry_at ASC, o.created_at ASC
         LIMIT ?`
      )
      .bind(now, maxRecipients)
      .all<any>();
    rows = res.results || [];
  } catch {
    return summary;
  }

  summary.claimed = rows.length;
  if (rows.length === 0) return summary;

  for (let i = 0; i < rows.length; i += concurrency) {
    const slice = rows.slice(i, i + concurrency);
    await Promise.all(
      slice.map(async (row) => {
        const token = String(row.fcm_token || "").trim();
        if (!token) {
          summary.skippedNoToken++;
          await db
            .prepare(
              `UPDATE notification_push_outbox
               SET status = 'skipped', last_error = 'no_fcm_token', sent_at = ?
               WHERE id = ? AND status = 'pending'`
            )
            .bind(now, row.id)
            .run()
            .catch(() => {});
          return;
        }

        let dataMap: Record<string, string> = {};
        try {
          const parsed = JSON.parse(row.payload_json || "{}");
          if (parsed && typeof parsed === "object") {
            for (const [k, v] of Object.entries(parsed)) {
              if (v !== undefined && v !== null) dataMap[k] = String(v);
            }
          }
        } catch {}

        const pushRes = await sendSingleFcmPush(
          env,
          token,
          { title: row.title, body: row.body, data: dataMap },
          fetchImpl
        );

        if (pushRes.ok) {
          summary.sent++;
          await db
            .prepare(
              `UPDATE notification_push_outbox
               SET status = 'sent', sent_at = ?, attempts = attempts + 1, last_error = ''
               WHERE id = ? AND status = 'pending'`
            )
            .bind(now, row.id)
            .run()
            .catch(() => {});
          await db
            .prepare(
              `UPDATE users SET fcm_last_accepted_at = ?, fcm_last_error = '', fcm_token_invalid = 0 WHERE id = ?`
            )
            .bind(now, row.user_id)
            .run()
            .catch(() => {});
          return;
        }

        if (pushRes.unregistered) {
          const clearRes = await db
            .prepare(
              `UPDATE users
               SET fcm_token = '', fcm_token_invalid = 1, fcm_last_error = ?
               WHERE id = ? AND fcm_token = ?`
            )
            .bind(pushRes.error || "UNREGISTERED", row.user_id, token)
            .run()
            .catch(() => ({ meta: { changes: 0 } }));
          if (Number(clearRes?.meta?.changes || 0) === 1) {
            summary.tokensCleared++;
          }
          summary.deadLettered++;
          await db
            .prepare(
              `UPDATE notification_push_outbox
               SET status = 'dead_letter', attempts = attempts + 1, last_error = ?
               WHERE id = ? AND status = 'pending'`
            )
            .bind(pushRes.error || "UNREGISTERED", row.id)
            .run()
            .catch(() => {});
          return;
        }

        const nextAttempts = Number(row.attempts || 0) + 1;
        if (nextAttempts >= OUTBOX_MAX_ATTEMPTS) {
          summary.deadLettered++;
          await db
            .prepare(
              `UPDATE notification_push_outbox
               SET status = 'dead_letter', attempts = ?, last_error = ?
               WHERE id = ? AND status = 'pending'`
            )
            .bind(nextAttempts, (pushRes.error || "max_attempts_reached").slice(0, 200), row.id)
            .run()
            .catch(() => {});
        } else {
          summary.retried++;
          const backoffMs = Math.min(24 * 3_600_000, 60_000 * Math.pow(2, nextAttempts));
          await db
            .prepare(
              `UPDATE notification_push_outbox
               SET attempts = ?, next_retry_at = ?, last_error = ?
               WHERE id = ? AND status = 'pending'`
            )
            .bind(nextAttempts, now + backoffMs, (pushRes.error || "retry").slice(0, 200), row.id)
            .run()
            .catch(() => {});
        }
      })
    );
  }

  return summary;
}

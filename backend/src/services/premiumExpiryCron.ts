// ============================================================================
// Pack 6C: Deduplicated 3-Stage Premium Expiry Reminder Cron ('7D'|'1D'|'EXPIRED')
// ============================================================================

import { Env, PremiumEntitlementGrantRow } from "../types";
import { dispatchUserNotificationPush } from "../util/fcmPush";

export type ExpiryNotificationKind = "7D" | "1D" | "EXPIRED";

export interface ExpiryCronSummary {
  now: number;
  scanned: number;
  sent7d: number;
  sent1d: number;
  sentExpired: number;
  skippedDuplicate: number;
  pushAttempted: number;
  pushSent: number;
}

const HOUR_MS = 3_600_000;
const DAY_MS = 86_400_000;

function formatReminderCopy(
  grant: PremiumEntitlementGrantRow,
  kind: ExpiryNotificationKind
): { title: string; body: string; actionType: string } {
  const planLabel = (grant.plan_name || "EVE Premium").trim();
  const scopeNote =
    String(grant.scope_type || "GLOBAL").toUpperCase() === "EXAM" && grant.scope_exam_id
      ? ` (${grant.scope_exam_id})`
      : "";
  if (kind === "7D") {
    return {
      title: "Premium Expiring in 7 Days",
      body: `Your ${planLabel}${scopeNote} access expires in about 7 days. Renew early to keep uninterrupted practice.`,
      actionType: "premium_expiry_7d",
    };
  }
  if (kind === "1D") {
    return {
      title: "Premium Expires Tomorrow",
      body: `Your ${planLabel}${scopeNote} access ends within 24 hours. Renew now to avoid losing unlocked tests and analytics.`,
      actionType: "premium_expiry_1d",
    };
  }
  return {
    title: "Premium Access Expired",
    body: `Your ${planLabel}${scopeNote} access has expired. Open My Premium to reactivate anytime.`,
    actionType: "premium_expired",
  };
}

/**
 * Scans non-lifetime grants in `premium_entitlement_grants` for:
 * - 7D:      ACTIVE, remaining time in (6d, 7d]
 * - 1D:      ACTIVE, remaining time in (0, 24h]
 * - EXPIRED: ACTIVE/EXPIRED, expired within the last 48h (never REVOKED/REFUNDED)
 *
 * Atomically deduplicates via `INSERT OR IGNORE INTO premium_expiry_notifications`
 * and sends `student_notifications` + FCM push ONLY when `changes === 1`.
 */
export async function runPremiumExpiryReminders(
  env: Env,
  now: number = Date.now()
): Promise<ExpiryCronSummary> {
  const db = env.DB;
  const summary: ExpiryCronSummary = {
    now,
    scanned: 0,
    sent7d: 0,
    sent1d: 0,
    sentExpired: 0,
    skippedDuplicate: 0,
    pushAttempted: 0,
    pushSent: 0,
  };

  if (!db) return summary;

  const sixDaysLater = now + 6 * DAY_MS;
  const sevenDaysLater = now + 7 * DAY_MS;
  const oneDayLater = now + DAY_MS;
  const fortyEightHoursAgo = now - 48 * HOUR_MS;

  const [res7d, res1d, resExpired] = await Promise.all([
    db
      .prepare(
        `SELECT * FROM premium_entitlement_grants
         WHERE is_lifetime = 0
           AND UPPER(status) = 'ACTIVE'
           AND expires_at IS NOT NULL
           AND expires_at > ?
           AND expires_at <= ?`
      )
      .bind(sixDaysLater, sevenDaysLater)
      .all<PremiumEntitlementGrantRow>()
      .catch(() => ({ results: [] as PremiumEntitlementGrantRow[] })),
    db
      .prepare(
        `SELECT * FROM premium_entitlement_grants
         WHERE is_lifetime = 0
           AND UPPER(status) = 'ACTIVE'
           AND expires_at IS NOT NULL
           AND expires_at > ?
           AND expires_at <= ?`
      )
      .bind(now, oneDayLater)
      .all<PremiumEntitlementGrantRow>()
      .catch(() => ({ results: [] as PremiumEntitlementGrantRow[] })),
    db
      .prepare(
        `SELECT * FROM premium_entitlement_grants
         WHERE is_lifetime = 0
           AND UPPER(status) IN ('ACTIVE', 'EXPIRED')
           AND expires_at IS NOT NULL
           AND expires_at <= ?
           AND expires_at >= ?`
      )
      .bind(now, fortyEightHoursAgo)
      .all<PremiumEntitlementGrantRow>()
      .catch(() => ({ results: [] as PremiumEntitlementGrantRow[] })),
  ]);

  const buckets: Array<{ kind: ExpiryNotificationKind; rows: PremiumEntitlementGrantRow[] }> = [
    { kind: "7D", rows: res7d.results || [] },
    { kind: "1D", rows: res1d.results || [] },
    { kind: "EXPIRED", rows: resExpired.results || [] },
  ];

  for (const bucket of buckets) {
    for (const grant of bucket.rows) {
      summary.scanned++;
      if (!grant?.id || !grant?.user_id) continue;

      const dedupeRes = await db
        .prepare(
          `INSERT OR IGNORE INTO premium_expiry_notifications (id, grant_id, user_id, kind, sent_at)
           VALUES (?, ?, ?, ?, ?)`
        )
        .bind(`PEN_${crypto.randomUUID()}`, grant.id, grant.user_id, bucket.kind, now)
        .run()
        .catch(() => ({ meta: { changes: 0 } }));

      if (Number(dedupeRes?.meta?.changes || 0) !== 1) {
        summary.skippedDuplicate++;
        continue;
      }

      const copy = formatReminderCopy(grant, bucket.kind);
      const metadata = {
        grantId: grant.id,
        kind: bucket.kind,
        scopeType: grant.scope_type || "GLOBAL",
        scopeExamId: grant.scope_exam_id || "",
        expiresAt: Number(grant.expires_at || 0),
      };

      try {
        await db
          .prepare(
            `INSERT INTO student_notifications (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
             VALUES (?, ?, ?, ?, ?, NULL, ?, 0, ?)`
          )
          .bind(
            crypto.randomUUID(),
            grant.user_id,
            copy.title,
            copy.body,
            copy.actionType,
            JSON.stringify(metadata),
            now
          )
          .run();
      } catch (err) {
        // Notification row failure must not stop remaining reminders.
        console.error("[premiumExpiryCron] student_notifications insert failed:", grant.id, bucket.kind, err);
      }

      if (bucket.kind === "7D") summary.sent7d++;
      else if (bucket.kind === "1D") summary.sent1d++;
      else summary.sentExpired++;

      try {
        const pushResult = await dispatchUserNotificationPush(env, db, {
          userIds: [grant.user_id],
          title: copy.title,
          body: copy.body,
          data: {
            type: copy.actionType,
            grantId: grant.id,
            kind: bucket.kind,
            scopeType: String(grant.scope_type || "GLOBAL"),
            scopeExamId: String(grant.scope_exam_id || ""),
          },
        });
        summary.pushAttempted += Number(pushResult?.attempted || 0);
        summary.pushSent += Number(pushResult?.sent || 0);
      } catch {
        // Safe no-op when FCM credentials are unconfigured or delivery fails.
      }
    }
  }

  return summary;
}

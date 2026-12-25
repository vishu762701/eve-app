// ============================================================================
// Telegram Admin Webhook Secret Verification & Durable Replay/Lease Guard
// Fail-closed secret verification + atomic D1 update_id deduplication.
// ============================================================================

const enc = new TextEncoder();

export const MIN_WEBHOOK_SECRET_LENGTH = 12;
export const DEFAULT_WEBHOOK_LEASE_MS = 60_000;
const DONE_RETENTION_MS = 7 * 24 * 60 * 60 * 1000;
const STALE_PROCESSING_RETENTION_MS = 24 * 60 * 60 * 1000;

const WEAK_PLACEHOLDERS = new Set([
  "changeme",
  "change-me",
  "placeholder",
  "default",
  "secret",
  "test",
  "your-secret",
  "replace-me",
  "webhook-secret",
]);

async function digestSha256Bytes(value: string): Promise<Uint8Array> {
  const buf = await crypto.subtle.digest("SHA-256", enc.encode(value));
  return new Uint8Array(buf);
}

/**
 * Length-safe constant-time string comparison via fixed-size SHA-256 digests.
 */
export async function timingSafeEqualSecret(a: string, b: string): Promise<boolean> {
  const [da, db] = await Promise.all([digestSha256Bytes(a), digestSha256Bytes(b)]);
  let diff = 0;
  for (let i = 0; i < da.length; i++) {
    diff |= da[i] ^ db[i];
  }
  return diff === 0 && a.length === b.length;
}

export type WebhookSecretCheckResult =
  | { ok: true }
  | { ok: false; status: 401 | 503; code: "WEBHOOK_UNAVAILABLE" | "INVALID_WEBHOOK_SECRET"; error: string };

export function isValidConfiguredWebhookSecret(secretRaw: string | undefined | null): boolean {
  if (typeof secretRaw !== "string") return false;
  const trimmed = secretRaw.trim();
  if (trimmed.length < MIN_WEBHOOK_SECRET_LENGTH) return false;
  const lower = trimmed.toLowerCase();
  if (WEAK_PLACEHOLDERS.has(lower)) return false;
  if (/^(.)\1+$/.test(trimmed)) return false;
  return true;
}

export async function verifyTelegramWebhookSecret(
  providedHeader: string | undefined | null,
  configuredSecret: string | undefined | null
): Promise<WebhookSecretCheckResult> {
  if (!isValidConfiguredWebhookSecret(configuredSecret)) {
    return {
      ok: false,
      status: 503,
      code: "WEBHOOK_UNAVAILABLE",
      error: "Telegram webhook verification is not configured.",
    };
  }
  const expected = String(configuredSecret).trim();
  const provided = typeof providedHeader === "string" ? providedHeader.trim() : "";
  if (!provided) {
    return {
      ok: false,
      status: 401,
      code: "INVALID_WEBHOOK_SECRET",
      error: "Missing webhook secret token.",
    };
  }
  const matches = await timingSafeEqualSecret(provided, expected);
  if (!matches) {
    return {
      ok: false,
      status: 401,
      code: "INVALID_WEBHOOK_SECRET",
      error: "Invalid webhook secret token.",
    };
  }
  return { ok: true };
}

export type WebhookClaimResult =
  | { acquired: true }
  | { acquired: false; reason: "duplicate" | "in_flight" };

/**
 * Atomically claims a Telegram `update_id` with a bounded processing lease.
 * - First delivery inserts `PROCESSING` and proceeds.
 * - Completed (`DONE`) updates are permanently skipped until retention pruning.
 * - Live `PROCESSING` updates block concurrent duplicate delivery.
 * - Expired `PROCESSING` leases (prior crash/timeout) can be atomically retaken.
 * Throws if D1 is unavailable so privileged mutations fail closed.
 */
export async function claimWebhookUpdate(
  db: D1Database,
  updateId: number,
  updateType: string,
  nowMs: number = Date.now(),
  leaseMs: number = DEFAULT_WEBHOOK_LEASE_MS
): Promise<WebhookClaimResult> {
  const leaseUntil = nowMs + Math.max(5_000, leaseMs);
  const insertRes = await db
    .prepare(
      `INSERT OR IGNORE INTO telegram_webhook_updates
         (update_id, update_type, status, lease_expires_at, completed_at, created_at)
       VALUES (?, ?, 'PROCESSING', ?, NULL, ?)`
    )
    .bind(updateId, String(updateType || "").slice(0, 48), leaseUntil, nowMs)
    .run();

  if (Number(insertRes?.meta?.changes ?? 0) === 1) {
    return { acquired: true };
  }

  const existing = await db
    .prepare("SELECT status, lease_expires_at FROM telegram_webhook_updates WHERE update_id = ?")
    .bind(updateId)
    .first<{ status?: string; lease_expires_at?: number }>();

  if (!existing) {
    // Extremely rare race where row disappeared between INSERT OR IGNORE and SELECT; fail safe.
    return { acquired: false, reason: "in_flight" };
  }
  if (String(existing.status || "").toUpperCase() === "DONE") {
    return { acquired: false, reason: "duplicate" };
  }
  if (Number(existing.lease_expires_at || 0) > nowMs) {
    return { acquired: false, reason: "in_flight" };
  }

  const takeoverRes = await db
    .prepare(
      `UPDATE telegram_webhook_updates
       SET lease_expires_at = ?, update_type = ?
       WHERE update_id = ?
         AND status = 'PROCESSING'
         AND lease_expires_at <= ?`
    )
    .bind(leaseUntil, String(updateType || "").slice(0, 48), updateId, nowMs)
    .run();

  return Number(takeoverRes?.meta?.changes ?? 0) === 1
    ? { acquired: true }
    : { acquired: false, reason: "in_flight" };
}

export async function markWebhookUpdateDone(
  db: D1Database,
  updateId: number,
  nowMs: number = Date.now()
): Promise<void> {
  await db
    .prepare(
      `UPDATE telegram_webhook_updates
       SET status = 'DONE', completed_at = ?, lease_expires_at = ?
       WHERE update_id = ?`
    )
    .bind(nowMs, nowMs, updateId)
    .run();
}

/**
 * Releases an uncommitted `PROCESSING` lease after a transient failure so Telegram
 * can safely retry the update. Never removes a `DONE` record.
 */
export async function releaseWebhookUpdateClaim(
  db: D1Database,
  updateId: number
): Promise<void> {
  try {
    await db
      .prepare("DELETE FROM telegram_webhook_updates WHERE update_id = ? AND status = 'PROCESSING'")
      .bind(updateId)
      .run();
  } catch {
    // Lease expiration still provides eventual retry if cleanup fails.
  }
}

export async function pruneExpiredWebhookUpdates(
  db: D1Database,
  nowMs: number = Date.now()
): Promise<number> {
  const doneCutoff = nowMs - DONE_RETENTION_MS;
  const staleCutoff = nowMs - STALE_PROCESSING_RETENTION_MS;
  try {
    const res = await db
      .prepare(
        `DELETE FROM telegram_webhook_updates
         WHERE (status = 'DONE' AND COALESCE(completed_at, created_at) <= ?)
            OR (status = 'PROCESSING' AND lease_expires_at <= ?)`
      )
      .bind(doneCutoff, staleCutoff)
      .run();
    return Number(res?.meta?.changes ?? 0);
  } catch {
    return 0;
  }
}

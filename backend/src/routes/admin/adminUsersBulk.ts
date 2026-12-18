// ============================================================================
// Pack 4 Bulk Engine: Dry-Run Preview, Atomic Execute, <=40 Push Chunk &
// Ledger-Based 10-Minute Undo for up to 100 Students
// ============================================================================

import { Hono } from "hono";
import { getAdminPermissions, isOwnerEmail } from "../../auth";
import { requirePermission } from "../../middleware/authMiddleware";
import { AuthUser, Env, PremiumEntitlementRow } from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { dispatchUserNotificationPush } from "../../util/fcmPush";
import { AdminAppEnv, adminError } from "./common";

type BulkActionType = "grant_premium" | "grant_attempts" | "enable" | "suspend";

const MAX_BULK_STUDENTS = 100;
const MAX_PUSH_CHUNK_RECIPIENTS = 40;
const PREVIEW_TTL_MS = 15 * 60_000;
const UNDO_TTL_MS = 10 * 60_000;
const SELECT_CHUNK_SIZE = 50;

interface BulkUserRow {
  id: string;
  email: string;
  display_name: string;
  disabled: number;
  suspension_reason?: string;
}

interface NormalizedBulkParams {
  action: BulkActionType;
  planName: string;
  durationDays: number;
  isLifetime: boolean;
  confirmLifetime: boolean;
  attemptMode: "unlock" | "add";
  bonusCount: number;
  examId: string;
  reason: string;
  notify: boolean;
  notifyTitle: string;
  notifyMessage: string;
}

async function sha256Hex(text: string): Promise<string> {
  const bytes = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function defaultNotificationText(params: NormalizedBulkParams): { title: string; message: string } {
  switch (params.action) {
    case "grant_premium":
      return {
        title: "Premium Unlocked",
        message: params.isLifetime
          ? `Your ${params.planName} Lifetime Premium is now active.`
          : `Your ${params.planName} Premium has been extended/activated for ${params.durationDays} days.`,
      };
    case "grant_attempts":
      if (params.attemptMode === "add") {
        return {
          title: "Bonus Attempts Added",
          message: `You received +${params.bonusCount} bonus test attempt(s)${params.examId ? " for this exam" : ""}.`,
        };
      }
      return {
        title: "Attempts Unlocked",
        message: `Your attempt locks have been reset${params.examId ? " for this exam" : " across exams"}.`,
      };
    case "enable":
      return {
        title: "Account Re-enabled",
        message: "Your EVE account is active again. Welcome back!",
      };
    case "suspend":
      return {
        title: "Account Suspended",
        message: params.reason
          ? `Your EVE account was suspended: ${params.reason}`
          : "Your EVE account was suspended by an administrator.",
      };
  }
}

async function isActorOwnerOrSuperAdmin(
  db: D1Database,
  user: AuthUser,
  env: Env
): Promise<boolean> {
  if (isOwnerEmail(user.email, env)) return true;
  const perms = await getAdminPermissions(db, user.email, env).catch(() => null);
  return Boolean(perms?.isOwner);
}

function parseBulkParams(
  actionRaw: unknown,
  rawParams: Record<string, any> | null | undefined
): { ok: true; value: NormalizedBulkParams } | { ok: false; status: 400; code: string; error: string } {
  const action = String(actionRaw || "").trim().toLowerCase() as BulkActionType;
  if (!["grant_premium", "grant_attempts", "enable", "suspend"].includes(action)) {
    return {
      ok: false,
      status: 400,
      code: "INVALID_BULK_ACTION",
      error: "action must be grant_premium, grant_attempts, enable, or suspend",
    };
  }

  const params = rawParams && typeof rawParams === "object" && !Array.isArray(rawParams) ? rawParams : {};
  const planName = String(params.planName || "Premium Pro").trim().slice(0, 64) || "Premium Pro";
  const isLifetime = Boolean(params.isLifetime);
  const confirmLifetime = Boolean(params.confirmLifetime);
  let durationDays = 0;

  if (action === "grant_premium") {
    if (isLifetime) {
      if (!confirmLifetime) {
        return {
          ok: false,
          status: 400,
          code: "LIFETIME_CONFIRMATION_REQUIRED",
          error: "Lifetime Premium grants require explicit confirmation (confirmLifetime=true).",
        };
      }
    } else {
      const parsedDays = Number(params.durationDays);
      if (!Number.isInteger(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
        return {
          ok: false,
          status: 400,
          code: "INVALID_DURATION",
          error: "durationDays must be an integer between 1 and 3650",
        };
      }
      durationDays = parsedDays;
    }
  }

  const attemptModeRaw = String(params.mode || params.attemptMode || "unlock").trim().toLowerCase();
  const attemptMode: "unlock" | "add" = attemptModeRaw === "add" ? "add" : "unlock";
  let bonusCount = 0;
  let examId = typeof params.examId === "string" ? params.examId.trim().slice(0, 128) : "";
  if (examId.toLowerCase() === "all") examId = "";

  if (action === "grant_attempts" && attemptMode === "add") {
    const parsedBonus = Number(params.bonusCount ?? params.delta ?? 1);
    if (!Number.isInteger(parsedBonus) || parsedBonus < 1 || parsedBonus > 20) {
      return {
        ok: false,
        status: 400,
        code: "INVALID_BONUS_COUNT",
        error: "bonusCount must be an integer between 1 and 20",
      };
    }
    bonusCount = parsedBonus;
  }

  const reason = typeof params.reason === "string" ? params.reason.trim().slice(0, 240) : "";
  if (action === "suspend" && reason.length < 3) {
    return {
      ok: false,
      status: 400,
      code: "SUSPENSION_REASON_REQUIRED",
      error: "A suspension reason (at least 3 characters) is required.",
    };
  }

  const defaultNotify = action === "grant_premium" || action === "grant_attempts";
  const notify = typeof params.notify === "boolean" ? params.notify : defaultNotify;
  const defaults = defaultNotificationText({
    action,
    planName,
    durationDays,
    isLifetime,
    confirmLifetime,
    attemptMode,
    bonusCount,
    examId,
    reason,
    notify,
    notifyTitle: "",
    notifyMessage: "",
  });
  const notifyTitle =
    typeof params.notifyTitle === "string" && params.notifyTitle.trim()
      ? params.notifyTitle.trim().slice(0, 100)
      : defaults.title;
  const notifyMessage =
    typeof params.notifyMessage === "string" && params.notifyMessage.trim()
      ? params.notifyMessage.trim().slice(0, 300)
      : defaults.message;

  return {
    ok: true,
    value: {
      action,
      planName,
      durationDays,
      isLifetime,
      confirmLifetime,
      attemptMode,
      bonusCount,
      examId,
      reason,
      notify,
      notifyTitle,
      notifyMessage,
    },
  };
}

function normalizeTargetIds(rawIds: unknown): { ok: true; ids: string[] } | { ok: false; error: string } {
  if (!Array.isArray(rawIds)) {
    return { ok: false, error: "ids must be a non-empty array of student IDs" };
  }
  const unique = Array.from(
    new Set(rawIds.map((id) => String(id || "").trim()).filter((id) => id.length > 0 && id.length <= 160))
  );
  if (unique.length === 0) {
    return { ok: false, error: "Select at least 1 student" };
  }
  if (unique.length > MAX_BULK_STUDENTS) {
    return { ok: false, error: `Maximum ${MAX_BULK_STUDENTS} students allowed per bulk action` };
  }
  return { ok: true, ids: unique };
}

async function fetchUsersAndContextChunked(
  db: D1Database,
  env: Env,
  ids: string[],
  includeAttemptLocks: boolean
) {
  const userMap = new Map<string, BulkUserRow>();
  const entitlementMap = new Map<string, PremiumEntitlementRow>();
  const locksByUser = new Map<string, Array<{ id: string; exam_id: string; timestamp: number; source: string }>>();

  for (let i = 0; i < ids.length; i += SELECT_CHUNK_SIZE) {
    const chunk = ids.slice(i, i + SELECT_CHUNK_SIZE);
    const placeholders = chunk.map(() => "?").join(", ");
    const [uRes, eRes] = await Promise.all([
      db
        .prepare(
          `SELECT id, email, display_name, COALESCE(disabled, 0) AS disabled, COALESCE(suspension_reason, '') AS suspension_reason
           FROM users
           WHERE id IN (${placeholders})`
        )
        .bind(...chunk)
        .all<BulkUserRow>(),
      db
        .prepare(`SELECT * FROM premium_entitlements WHERE user_id IN (${placeholders})`)
        .bind(...chunk)
        .all<PremiumEntitlementRow>(),
    ]);
    for (const row of uRes.results || []) userMap.set(row.id, row);
    for (const ent of eRes.results || []) entitlementMap.set(ent.user_id, ent);

    if (includeAttemptLocks) {
      const lRes = await db
        .prepare(`SELECT id, user_id, exam_id, timestamp, source FROM attempt_locks WHERE user_id IN (${placeholders})`)
        .bind(...chunk)
        .all<{ id: string; user_id: string; exam_id: string; timestamp: number; source: string }>();
      for (const lock of lRes.results || []) {
        let list = locksByUser.get(lock.user_id);
        if (!list) {
          list = [];
          locksByUser.set(lock.user_id, list);
        }
        list.push(lock);
      }
    }
  }

  const protectedEmails = new Set<string>();
  const adminRows = await db.prepare("SELECT email FROM admins WHERE COALESCE(is_suspended, 0) = 0").bind().all<{ email: string }>().catch(() => ({ results: [] }));
  for (const r of adminRows.results || []) {
    if (r?.email) protectedEmails.add(String(r.email).trim().toLowerCase());
  }
  const ownerRaw = String(env?.OWNER_EMAILS || "");
  for (const part of ownerRaw.split(",")) {
    const clean = part.trim().toLowerCase();
    if (clean) protectedEmails.add(clean);
  }

  return { userMap, entitlementMap, locksByUser, protectedEmails };
}

interface EvaluatedBulkItem {
  userId: string;
  displayName: string;
  eligible: boolean;
  skipReason: string;
  previousExpiresAt: number;
  newExpiresAt: number | null;
  previousLifetime: boolean;
  newLifetime: boolean;
  matchingLocks: Array<{ id: string; exam_id: string; timestamp: number; source: string }>;
  existingUser: BulkUserRow | null;
  existingEntitlement: PremiumEntitlementRow | null;
}

function evaluateBulkItems(
  ids: string[],
  params: NormalizedBulkParams,
  now: number,
  ctx: Awaited<ReturnType<typeof fetchUsersAndContextChunked>>
): EvaluatedBulkItem[] {
  const results: EvaluatedBulkItem[] = [];
  for (const userId of ids) {
    const u = ctx.userMap.get(userId) || null;
    const ent = ctx.entitlementMap.get(userId) || null;
    const displayName = String(u?.display_name || "Unknown").trim() || "Unknown";

    const isEntActive = Boolean(
      ent && ent.status === "ACTIVE" && (ent.is_lifetime === 1 || !ent.expires_at || ent.expires_at > now)
    );
    const oldActiveExpiry =
      ent && ent.status === "ACTIVE" && ent.expires_at && ent.expires_at > now ? Number(ent.expires_at) : 0;
    const isOldLifetime = Boolean(ent && ent.status === "ACTIVE" && ent.is_lifetime === 1);

    if (!u) {
      results.push({
        userId,
        displayName,
        eligible: false,
        skipReason: "Student not found",
        previousExpiresAt: 0,
        newExpiresAt: null,
        previousLifetime: false,
        newLifetime: false,
        matchingLocks: [],
        existingUser: null,
        existingEntitlement: null,
      });
      continue;
    }

    if (params.action === "grant_premium") {
      if (Number(u.disabled) === 1) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Account suspended",
          previousExpiresAt: oldActiveExpiry,
          newExpiresAt: null,
          previousLifetime: isOldLifetime,
          newLifetime: isOldLifetime,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      if (isOldLifetime) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Already Lifetime Premium",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: true,
          newLifetime: true,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      const nextExpiry = params.isLifetime
        ? null
        : Math.max(now, oldActiveExpiry) + params.durationDays * 86_400_000;
      results.push({
        userId,
        displayName,
        eligible: true,
        skipReason: "",
        previousExpiresAt: oldActiveExpiry,
        newExpiresAt: nextExpiry,
        previousLifetime: false,
        newLifetime: params.isLifetime,
        matchingLocks: [],
        existingUser: u,
        existingEntitlement: ent,
      });
    } else if (params.action === "grant_attempts") {
      if (Number(u.disabled) === 1) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Account suspended",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: false,
          newLifetime: false,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      if (isEntActive) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Active Premium has unlimited attempts",
          previousExpiresAt: oldActiveExpiry,
          newExpiresAt: null,
          previousLifetime: isOldLifetime,
          newLifetime: isOldLifetime,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      const allLocks = ctx.locksByUser.get(userId) || [];
      const matchingLocks = params.examId
        ? allLocks.filter((l) => l.exam_id === params.examId)
        : allLocks;
      if (params.attemptMode === "unlock" && matchingLocks.length === 0) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "No active attempt locks",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: false,
          newLifetime: false,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      results.push({
        userId,
        displayName,
        eligible: true,
        skipReason: "",
        previousExpiresAt: 0,
        newExpiresAt: null,
        previousLifetime: false,
        newLifetime: false,
        matchingLocks,
        existingUser: u,
        existingEntitlement: ent,
      });
    } else if (params.action === "enable") {
      if (Number(u.disabled) !== 1) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Already active",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: false,
          newLifetime: false,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      results.push({
        userId,
        displayName,
        eligible: true,
        skipReason: "",
        previousExpiresAt: 0,
        newExpiresAt: null,
        previousLifetime: false,
        newLifetime: false,
        matchingLocks: [],
        existingUser: u,
        existingEntitlement: ent,
      });
    } else {
      // suspend
      const cleanEmail = String(u.email || "").trim().toLowerCase();
      if (cleanEmail && ctx.protectedEmails.has(cleanEmail)) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Protected admin account",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: false,
          newLifetime: false,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      if (Number(u.disabled) === 1) {
        results.push({
          userId,
          displayName,
          eligible: false,
          skipReason: "Already suspended",
          previousExpiresAt: 0,
          newExpiresAt: null,
          previousLifetime: false,
          newLifetime: false,
          matchingLocks: [],
          existingUser: u,
          existingEntitlement: ent,
        });
        continue;
      }
      results.push({
        userId,
        displayName,
        eligible: true,
        skipReason: "",
        previousExpiresAt: 0,
        newExpiresAt: null,
        previousLifetime: false,
        newLifetime: false,
        matchingLocks: [],
        existingUser: u,
        existingEntitlement: ent,
      });
    }
  }
  return results;
}

export function registerAdminUsersBulkRoutes(adminUsersRoutes: Hono<AdminAppEnv>): void {
  // POST /api/admin/users/bulk/preview - Server-authoritative Dry-Run Preview
  adminUsersRoutes.post("/users/bulk/preview", requirePermission("manage_users"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = await c.req.json().catch(() => null);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_BODY", "A JSON body is required");
    }

    const idsParsed = normalizeTargetIds(body.ids);
    if (!idsParsed.ok) {
      return adminError(c, 400, "INVALID_IDS", idsParsed.error);
    }

    const paramsParsed = parseBulkParams(body.action, body.params || body);
    if (!paramsParsed.ok) {
      return adminError(c, paramsParsed.status, paramsParsed.code, paramsParsed.error);
    }
    const params = paramsParsed.value;

    if (params.action === "grant_premium") {
      const isOwner = await isActorOwnerOrSuperAdmin(db, user, c.env);
      if (!isOwner) {
        return adminError(
          c,
          403,
          "OWNER_ONLY",
          "Bulk Premium grants are restricted to Owner / Super-Admin accounts."
        );
      }
    }

    const now = Date.now();
    const ctx = await fetchUsersAndContextChunked(
      db,
      c.env,
      idsParsed.ids,
      params.action === "grant_attempts"
    );
    const items = evaluateBulkItems(idsParsed.ids, params, now, ctx);
    const eligibleCount = items.filter((it) => it.eligible).length;
    const skippedCount = items.length - eligibleCount;

    const sortedIdsJson = JSON.stringify([...idsParsed.ids].sort());
    const targetIdsHash = await sha256Hex(sortedIdsJson);
    const canonicalParamsJson = JSON.stringify({
      action: params.action,
      planName: params.planName,
      durationDays: params.durationDays,
      isLifetime: params.isLifetime,
      attemptMode: params.attemptMode,
      bonusCount: params.bonusCount,
      examId: params.examId,
      reason: params.reason,
      notify: params.notify,
      notifyTitle: params.notifyTitle,
      notifyMessage: params.notifyMessage,
    });

    const previewItems = items.map((it) => ({
      userId: it.userId,
      displayName: it.displayName,
      eligible: it.eligible,
      skipReason: it.skipReason,
      ...(params.action === "grant_premium"
        ? {
            previousExpiresAt: it.previousExpiresAt,
            newExpiresAt: it.newExpiresAt,
            previousLifetime: it.previousLifetime,
            newLifetime: it.newLifetime,
          }
        : {}),
      ...(params.action === "grant_attempts" && params.attemptMode === "unlock"
        ? { lockCount: it.matchingLocks.length }
        : {}),
    }));

    const previewId = crypto.randomUUID();
    const expiresAt = now + PREVIEW_TTL_MS;

    await db.prepare("DELETE FROM admin_bulk_previews WHERE expires_at < ?").bind(now).run().catch(() => {});
    await db
      .prepare(
        `INSERT INTO admin_bulk_previews (
           preview_id, admin_uid, target_ids_hash, target_ids_json,
           action_type, params_json, result_json, created_at, expires_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        previewId,
        user.uid,
        targetIdsHash,
        sortedIdsJson,
        params.action,
        canonicalParamsJson,
        JSON.stringify({ eligibleCount, skippedCount }),
        now,
        expiresAt
      )
      .run();

    return c.json({
      success: true,
      data: {
        previewId,
        expiresAt,
        action: params.action,
        totalRequested: items.length,
        eligibleCount,
        skippedCount,
        notifyDefault: params.notify,
        notifyTitle: params.notifyTitle,
        notifyMessage: params.notifyMessage,
        items: previewItems,
      },
    });
  });

  // POST /api/admin/users/bulk/execute - Atomic Execution bound to Preview + Idempotency Key
  adminUsersRoutes.post("/users/bulk/execute", requirePermission("manage_users"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = await c.req.json().catch(() => null);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_BODY", "A JSON body is required");
    }

    const previewId = String(body.previewId || "").trim();
    const idempotencyKey = String(body.idempotencyKey || "").trim().slice(0, 128);
    if (!previewId) {
      return adminError(c, 400, "PREVIEW_ID_REQUIRED", "previewId is required from /bulk/preview");
    }
    if (!idempotencyKey) {
      return adminError(c, 400, "IDEMPOTENCY_KEY_REQUIRED", "idempotencyKey is required");
    }

    const priorBatch = await db
      .prepare("SELECT * FROM admin_bulk_batches WHERE idempotency_key = ?")
      .bind(idempotencyKey)
      .first<any>();
    if (priorBatch) {
      if (priorBatch.actor_uid !== user.uid) {
        return adminError(c, 409, "IDEMPOTENCY_CONFLICT", "idempotencyKey already used by another admin");
      }
      let summary = { requested: 0, applied: 0, skipped: 0, failed: 0 };
      try {
        summary = JSON.parse(String(priorBatch.summary_json || "{}"));
      } catch {}
      return c.json({
        success: true,
        data: {
          batchId: priorBatch.batch_id,
          action: priorBatch.action_type,
          undoExpiresAt: Number(priorBatch.undo_expires_at || 0),
          deduplicated: true,
          summary,
          pushPendingIds: [],
          skippedItems: [],
        },
      });
    }

    const preview = await db
      .prepare("SELECT * FROM admin_bulk_previews WHERE preview_id = ?")
      .bind(previewId)
      .first<any>();
    if (!preview) {
      return adminError(c, 404, "PREVIEW_NOT_FOUND", "Bulk preview was not found. Please run preview again.");
    }
    if (preview.admin_uid !== user.uid) {
      return adminError(c, 403, "PREVIEW_FORBIDDEN", "This preview belongs to another administrator.");
    }
    if (preview.consumed_at !== null && preview.consumed_at !== undefined) {
      return adminError(c, 409, "PREVIEW_ALREADY_USED", "This preview has already been executed.");
    }

    const now = Date.now();
    if (Number(preview.expires_at || 0) <= now) {
      return adminError(c, 409, "PREVIEW_EXPIRED", "This dry-run preview expired. Please re-run preview.");
    }

    let previewIds: string[] = [];
    let storedParams: any = {};
    try {
      previewIds = JSON.parse(String(preview.target_ids_json || "[]"));
      storedParams = JSON.parse(String(preview.params_json || "{}"));
    } catch {
      return adminError(c, 500, "CORRUPT_PREVIEW", "Stored preview state could not be read.");
    }

    if (Array.isArray(body.ids)) {
      const incomingParsed = normalizeTargetIds(body.ids);
      if (!incomingParsed.ok) {
        return adminError(c, 400, "INVALID_IDS", incomingParsed.error);
      }
      const incomingHash = await sha256Hex(JSON.stringify([...incomingParsed.ids].sort()));
      if (incomingHash !== preview.target_ids_hash) {
        return adminError(c, 409, "PREVIEW_MISMATCH", "Selected student IDs changed after preview.");
      }
    }
    if (body.action && String(body.action).trim().toLowerCase() !== preview.action_type) {
      return adminError(c, 409, "PREVIEW_MISMATCH", "Bulk action changed after preview.");
    }

    const effectiveNotify =
      typeof body.notify === "boolean" ? body.notify : Boolean(storedParams.notify);
    const effectiveTitle =
      typeof body.notifyTitle === "string" && body.notifyTitle.trim()
        ? body.notifyTitle.trim().slice(0, 100)
        : String(storedParams.notifyTitle || "Account Update");
    const effectiveMessage =
      typeof body.notifyMessage === "string" && body.notifyMessage.trim()
        ? body.notifyMessage.trim().slice(0, 300)
        : String(storedParams.notifyMessage || "");

    const parsedParams = parseBulkParams(preview.action_type, {
      ...storedParams,
      mode: storedParams.attemptMode,
      confirmLifetime: storedParams.isLifetime ? Boolean(body.confirmLifetime ?? true) : false,
      notify: effectiveNotify,
      notifyTitle: effectiveTitle,
      notifyMessage: effectiveMessage,
    });
    if (!parsedParams.ok) {
      return adminError(c, parsedParams.status, parsedParams.code, parsedParams.error);
    }
    const params = parsedParams.value;

    if (params.action === "grant_premium") {
      const isOwner = await isActorOwnerOrSuperAdmin(db, user, c.env);
      if (!isOwner) {
        return adminError(
          c,
          403,
          "OWNER_ONLY",
          "Bulk Premium grants are restricted to Owner / Super-Admin accounts."
        );
      }
    }

    // Re-validate eligibility right before committing
    const ctx = await fetchUsersAndContextChunked(
      db,
      c.env,
      previewIds,
      params.action === "grant_attempts"
    );
    const evaluated = evaluateBulkItems(previewIds, params, now, ctx);

    const batchId = crypto.randomUUID();
    const undoExpiresAt = now + UNDO_TTL_MS;
    const appliedIds: string[] = [];
    const skippedItems: Array<{ userId: string; displayName: string; reason: string }> = [];

    const statements: D1PreparedStatement[] = [
      db
        .prepare("UPDATE admin_bulk_previews SET consumed_at = ? WHERE preview_id = ? AND consumed_at IS NULL")
        .bind(now, previewId),
    ];

    // Pre-calculate summary counts so batch header and items commit together in one atomic db.batch().
    for (const item of evaluated) {
      if (item.eligible) appliedIds.push(item.userId);
      else skippedItems.push({ userId: item.userId, displayName: item.displayName, reason: item.skipReason });
    }
    const summary = {
      requested: evaluated.length,
      applied: appliedIds.length,
      skipped: skippedItems.length,
      failed: 0,
    };

    statements.push(
      db
        .prepare(
          `INSERT INTO admin_bulk_batches (
             batch_id, idempotency_key, action_type, actor_uid, actor_email,
             params_json, summary_json, created_at, undo_expires_at
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
        )
        .bind(
          batchId,
          idempotencyKey,
          params.action,
          user.uid,
          user.email || "admin",
          JSON.stringify(params),
          JSON.stringify(summary),
          now,
          undoExpiresAt
        )
    );

    // Every per-item statement stays well below D1's 100-bound-parameter limit.
    for (const item of evaluated) {
      const uid = item.userId;
      if (!item.eligible) {
        statements.push(
          db
            .prepare(
              `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
               VALUES (?, ?, ?, 'skipped', ?, '{}', '{}')`
            )
            .bind(crypto.randomUUID(), batchId, uid, item.skipReason)
        );
        continue;
      }

      if (params.action === "grant_premium") {
        const oldEnt = item.existingEntitlement;
        const beforeState = oldEnt
          ? {
              hadEntitlement: true,
              planId: oldEnt.plan_id,
              planName: oldEnt.plan_name,
              paymentOrderId: oldEnt.payment_order_id,
              paymentProviderId: oldEnt.payment_provider_id,
              activatedAt: oldEnt.activated_at,
              expiresAt: oldEnt.expires_at,
              isLifetime: oldEnt.is_lifetime,
              status: oldEnt.status,
              source: oldEnt.source,
            }
          : { hadEntitlement: false };

        const newIsLifetime = params.isLifetime ? 1 : 0;
        const newExpiresAt = params.isLifetime ? null : item.newExpiresAt;
        const afterState = {
          planName: params.planName,
          expiresAt: newExpiresAt,
          isLifetime: newIsLifetime,
        };

        statements.push(
          db
            .prepare(
              `INSERT INTO premium_entitlements (
                 user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
                 activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
               ) VALUES (?, 'admin_bulk_grant', ?, ?, ?, ?, ?, ?, 'ACTIVE', 'BULK_ADMIN', ?, ?)
               ON CONFLICT(user_id) DO UPDATE SET
                 plan_id = excluded.plan_id,
                 plan_name = excluded.plan_name,
                 payment_order_id = excluded.payment_order_id,
                 payment_provider_id = excluded.payment_provider_id,
                 activated_at = excluded.activated_at,
                 expires_at = excluded.expires_at,
                 is_lifetime = excluded.is_lifetime,
                 status = 'ACTIVE',
                 source = excluded.source,
                 updated_at = excluded.updated_at`
            )
            .bind(
              uid,
              params.planName,
              `BULK_${batchId}`,
              user.email || "admin",
              now,
              newExpiresAt,
              newIsLifetime,
              now,
              now
            )
        );
        statements.push(
          db
            .prepare(
              `INSERT INTO premium_entitlement_events (
                 id, user_id, action, plan_name, duration_days, is_lifetime,
                 previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
                 new_is_premium, new_plan_name, new_expires_at, new_lifetime,
                 batch_id, actor_uid, actor_email, reason, created_at
               ) VALUES (?, ?, 'bulk_grant', ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?)`
            )
            .bind(
              crypto.randomUUID(),
              uid,
              params.planName,
              params.durationDays,
              newIsLifetime,
              oldEnt && oldEnt.status === "ACTIVE" ? 1 : 0,
              oldEnt?.plan_name || "",
              Number(oldEnt?.expires_at || 0),
              oldEnt?.is_lifetime ? 1 : 0,
              params.planName,
              Number(newExpiresAt || 0),
              newIsLifetime,
              batchId,
              user.uid,
              user.email || "admin",
              `Bulk grant (${params.isLifetime ? "Lifetime" : `${params.durationDays}d`})`,
              now
            )
        );
        statements.push(
          db
            .prepare(
              `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
               VALUES (?, ?, ?, 'applied', '', ?, ?)`
            )
            .bind(crypto.randomUUID(), batchId, uid, JSON.stringify(beforeState), JSON.stringify(afterState))
        );
      } else if (params.action === "grant_attempts") {
        if (params.attemptMode === "add") {
          const bonusId = crypto.randomUUID();
          statements.push(
            db
              .prepare(
                `INSERT INTO user_bonus_attempts (
                   id, user_id, exam_id, delta, consumed_count, batch_id, reversed_at, created_at, created_by, reason
                 ) VALUES (?, ?, ?, ?, 0, ?, NULL, ?, ?, ?)`
              )
              .bind(
                bonusId,
                uid,
                params.examId,
                params.bonusCount,
                batchId,
                now,
                user.email || "admin",
                params.reason || `Bulk +${params.bonusCount} attempts`
              )
          );
          statements.push(
            db
              .prepare(
                `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
                 VALUES (?, ?, ?, 'applied', '', '{}', ?)`
              )
              .bind(
                crypto.randomUUID(),
                batchId,
                uid,
                JSON.stringify({ mode: "add", bonusRowId: bonusId, delta: params.bonusCount, examId: params.examId })
              )
          );
        } else {
          const resetId = crypto.randomUUID();
          statements.push(
            db
              .prepare(
                `INSERT INTO attempt_lock_resets (id, user_id, exam_id, reset_at, reset_by)
                 VALUES (?, ?, ?, ?, ?)`
              )
              .bind(resetId, uid, params.examId, now, user.email || "admin")
          );
          if (params.examId) {
            statements.push(
              db.prepare("DELETE FROM attempt_locks WHERE user_id = ? AND exam_id = ?").bind(uid, params.examId)
            );
          } else {
            statements.push(db.prepare("DELETE FROM attempt_locks WHERE user_id = ?").bind(uid));
          }
          statements.push(
            db
              .prepare(
                `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
                 VALUES (?, ?, ?, 'applied', '', ?, ?)`
              )
              .bind(
                crypto.randomUUID(),
                batchId,
                uid,
                JSON.stringify({ locks: item.matchingLocks }),
                JSON.stringify({ mode: "unlock", resetId, examId: params.examId, unlockedAt: now })
              )
          );
        }
      } else if (params.action === "enable") {
        const beforeState = {
          disabled: Number(item.existingUser?.disabled || 1),
          suspensionReason: String(item.existingUser?.suspension_reason || ""),
        };
        statements.push(
          db.prepare("UPDATE users SET disabled = 0, suspension_reason = '' WHERE id = ?").bind(uid)
        );
        statements.push(
          db
            .prepare(
              `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
               VALUES (?, ?, ?, 'applied', '', ?, ?)`
            )
            .bind(
              crypto.randomUUID(),
              batchId,
              uid,
              JSON.stringify(beforeState),
              JSON.stringify({ disabled: 0, suspensionReason: "" })
            )
        );
      } else {
        // suspend
        const beforeState = {
          disabled: Number(item.existingUser?.disabled || 0),
          suspensionReason: String(item.existingUser?.suspension_reason || ""),
        };
        statements.push(
          db.prepare("UPDATE users SET disabled = 1, suspension_reason = ? WHERE id = ?").bind(params.reason, uid)
        );
        statements.push(db.prepare("DELETE FROM user_presence_sessions WHERE user_id = ?").bind(uid));
        statements.push(
          db
            .prepare(
              `INSERT INTO admin_bulk_batch_items (id, batch_id, user_id, status, reason, before_state_json, after_state_json)
               VALUES (?, ?, ?, 'applied', '', ?, ?)`
            )
            .bind(
              crypto.randomUUID(),
              batchId,
              uid,
              JSON.stringify(beforeState),
              JSON.stringify({ disabled: 1, suspensionReason: params.reason })
            )
        );
      }

      if (params.notify) {
        statements.push(
          db
            .prepare(
              `INSERT INTO student_notifications (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)`
            )
            .bind(
              crypto.randomUUID(),
              uid,
              params.notifyTitle,
              params.notifyMessage,
              params.action,
              batchId,
              JSON.stringify({ batchId, action: params.action }),
              now
            )
        );
      }
    }

    const auditActionMap: Record<BulkActionType, string> = {
      grant_premium: "PREMIUM_BULK_GRANTED",
      grant_attempts: "USER_BULK_ATTEMPTS_GRANTED",
      enable: "USER_BULK_ENABLED",
      suspend: "USER_BULK_SUSPENDED",
    };
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: auditActionMap[params.action],
      description: `Bulk ${params.action}: applied ${summary.applied}, skipped ${summary.skipped} (batch ${batchId})`,
      targetType: "bulk_batch",
      targetId: batchId,
      metadata: {
        batchId,
        action: params.action,
        applied: summary.applied,
        skipped: summary.skipped,
        notify: params.notify,
      },
    });
    statements.push(auditStmt);

    await runBatch(db, statements);

    return c.json({
      success: true,
      data: {
        batchId,
        action: params.action,
        undoExpiresAt,
        deduplicated: false,
        summary,
        skippedItems,
        pushPendingIds: params.notify ? appliedIds : [],
        notifyTitle: params.notifyTitle,
        notifyMessage: params.notifyMessage,
      },
    });
  });

  // POST /api/admin/users/bulk/push-chunk - Dispatches <=40 FCM pushes per Worker invocation
  adminUsersRoutes.post("/users/bulk/push-chunk", requirePermission("manage_users"), async (c) => {
    const db = c.env.DB;
    const body = await c.req.json().catch(() => null);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_BODY", "A JSON body is required");
    }

    const batchId = String(body.batchId || "").trim();
    if (!batchId) {
      return adminError(c, 400, "BATCH_ID_REQUIRED", "batchId is required");
    }
    if (!Array.isArray(body.userIds)) {
      return adminError(c, 400, "USER_IDS_REQUIRED", "userIds array is required");
    }
    const uniqueIds = Array.from(
      new Set(body.userIds.map((id: any) => String(id || "").trim()).filter(Boolean))
    );
    if (uniqueIds.length === 0) {
      return adminError(c, 400, "USER_IDS_REQUIRED", "Provide at least 1 userId");
    }
    if (uniqueIds.length > MAX_PUSH_CHUNK_RECIPIENTS) {
      return adminError(
        c,
        400,
        "PUSH_CHUNK_LIMIT_EXCEEDED",
        `At most ${MAX_PUSH_CHUNK_RECIPIENTS} recipients may be pushed per invocation`
      );
    }

    const batch = await db
      .prepare("SELECT batch_id, action_type, params_json FROM admin_bulk_batches WHERE batch_id = ?")
      .bind(batchId)
      .first<{ batch_id: string; action_type: string; params_json: string }>();
    if (!batch) {
      return adminError(c, 404, "BATCH_NOT_FOUND", "Bulk batch not found");
    }

    let storedParams: any = {};
    try {
      storedParams = JSON.parse(String(batch.params_json || "{}"));
    } catch {}

    const title =
      typeof body.title === "string" && body.title.trim()
        ? body.title.trim().slice(0, 100)
        : String(storedParams.notifyTitle || "EVE Update").slice(0, 100);
    const message =
      typeof body.message === "string" && body.message.trim()
        ? body.message.trim().slice(0, 300)
        : String(storedParams.notifyMessage || "").slice(0, 300);

    const placeholders = uniqueIds.map(() => "?").join(", ");
    const validRes = await db
      .prepare(
        `SELECT user_id FROM admin_bulk_batch_items
         WHERE batch_id = ? AND status = 'applied' AND user_id IN (${placeholders})`
      )
      .bind(batchId, ...uniqueIds)
      .all<{ user_id: string }>();
    const validIds = (validRes.results || []).map((r) => r.user_id).filter(Boolean);

    if (validIds.length === 0) {
      return c.json({
        success: true,
        data: {
          batchId,
          attempted: 0,
          sent: 0,
          failed: 0,
          skipped: true,
          skippedReason: "no_eligible_batch_recipients",
          notifiedUserIds: [],
          failedUserIds: [],
          invalidTokenUserIds: [],
        },
      });
    }

    const pushResult = await dispatchUserNotificationPush(c.env, db, {
      userIds: validIds,
      title,
      body: message,
      data: { type: batch.action_type, batchId },
      updateTokenDiagnostics: true,
    }).catch(() => ({
      attempted: validIds.length,
      sent: 0,
      failed: validIds.length,
      skipped: true,
      skippedReason: "push_dispatch_error",
      notifiedUserIds: [] as string[],
      failedUserIds: validIds,
      invalidTokenUserIds: [] as string[],
    }));

    return c.json({
      success: true,
      data: {
        batchId,
        attempted: pushResult.attempted,
        sent: pushResult.sent,
        failed: pushResult.failed,
        skipped: pushResult.skipped,
        skippedReason: pushResult.skippedReason || "",
        notifiedUserIds: pushResult.notifiedUserIds || [],
        failedUserIds: pushResult.failedUserIds || [],
        invalidTokenUserIds: pushResult.invalidTokenUserIds || [],
      },
    });
  });

  // POST /api/admin/users/bulk/:batchId/undo - Ledger-based 10-minute Undo
  adminUsersRoutes.post("/users/bulk/:batchId/undo", requirePermission("manage_users"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const batchId = String(c.req.param("batchId") || "").trim();
    if (!batchId) {
      return adminError(c, 400, "BATCH_ID_REQUIRED", "batchId is required");
    }

    const batch = await db
      .prepare("SELECT * FROM admin_bulk_batches WHERE batch_id = ?")
      .bind(batchId)
      .first<any>();
    if (!batch) {
      return adminError(c, 404, "BATCH_NOT_FOUND", "Bulk batch not found");
    }

    const action = String(batch.action_type || "") as BulkActionType;
    if (action === "grant_premium") {
      const isOwner = await isActorOwnerOrSuperAdmin(db, user, c.env);
      if (!isOwner) {
        return adminError(
          c,
          403,
          "OWNER_ONLY",
          "Reversing Bulk Premium batches is restricted to Owner / Super-Admin accounts."
        );
      }
    }

    if (batch.undone_at !== null && batch.undone_at !== undefined) {
      return adminError(c, 409, "ALREADY_UNDONE", "This bulk batch has already been undone.");
    }

    const now = Date.now();
    if (now > Number(batch.undo_expires_at || 0)) {
      return adminError(c, 409, "UNDO_WINDOW_EXPIRED", "The 10-minute undo window has expired.");
    }

    const itemsRes = await db
      .prepare(
        "SELECT * FROM admin_bulk_batch_items WHERE batch_id = ? AND status = 'applied' AND undone_at IS NULL"
      )
      .bind(batchId)
      .all<any>();
    const items = itemsRes.results || [];
    const statements: D1PreparedStatement[] = [];
    let undoneCount = 0;
    const skipped: Array<{ userId: string; reason: string }> = [];

    for (const item of items) {
      const uid = String(item.user_id || "");
      let beforeState: any = {};
      let afterState: any = {};
      try {
        beforeState = JSON.parse(String(item.before_state_json || "{}"));
        afterState = JSON.parse(String(item.after_state_json || "{}"));
      } catch {}

      if (action === "grant_premium") {
        // Guardrail: NEVER overwrite a newer paid purchase or newer non-batch entitlement event.
        const newerEvent = await db
          .prepare(
            `SELECT id, action, source FROM (
               SELECT id, action, '' AS source, created_at, batch_id FROM premium_entitlement_events WHERE user_id = ?
             ) WHERE created_at > ? AND COALESCE(batch_id, '') != ? AND action IN ('purchase', 'extend', 'grant')
             LIMIT 1`
          )
          .bind(uid, Number(batch.created_at || 0), batchId)
          .first<any>()
          .catch(() => null);
        const currentEnt = await db
          .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
          .bind(uid)
          .first<PremiumEntitlementRow>();
        const hasNewerPayment =
          Boolean(newerEvent) ||
          Boolean(
            currentEnt &&
              currentEnt.source === "PAYMENT" &&
              Number(currentEnt.updated_at || 0) >= Number(batch.created_at || 0)
          );
        if (hasNewerPayment) {
          skipped.push({ userId: uid, reason: "Newer paid purchase or entitlement change" });
          statements.push(
            db
              .prepare("UPDATE admin_bulk_batch_items SET undo_skip_reason = ? WHERE id = ?")
              .bind("newer_purchase_or_change", item.id)
          );
          continue;
        }

        if (beforeState.hadEntitlement) {
          statements.push(
            db
              .prepare(
                `INSERT INTO premium_entitlements (
                   user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
                   activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
                 ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT(user_id) DO UPDATE SET
                   plan_id = excluded.plan_id,
                   plan_name = excluded.plan_name,
                   payment_order_id = excluded.payment_order_id,
                   payment_provider_id = excluded.payment_provider_id,
                   activated_at = excluded.activated_at,
                   expires_at = excluded.expires_at,
                   is_lifetime = excluded.is_lifetime,
                   status = excluded.status,
                   source = excluded.source,
                   updated_at = excluded.updated_at`
              )
              .bind(
                uid,
                String(beforeState.planId || "default"),
                String(beforeState.planName || "Premium Pro"),
                String(beforeState.paymentOrderId || ""),
                String(beforeState.paymentProviderId || ""),
                Number(beforeState.activatedAt || now),
                beforeState.expiresAt ?? null,
                beforeState.isLifetime ? 1 : 0,
                String(beforeState.status || "ACTIVE"),
                String(beforeState.source || "PAYMENT"),
                Number(beforeState.activatedAt || now),
                now
              )
          );
        } else {
          statements.push(db.prepare("DELETE FROM premium_entitlements WHERE user_id = ?").bind(uid));
        }

        statements.push(
          db
            .prepare(
              `INSERT INTO premium_entitlement_events (
                 id, user_id, action, plan_name, duration_days, is_lifetime,
                 previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
                 new_is_premium, new_plan_name, new_expires_at, new_lifetime,
                 batch_id, actor_uid, actor_email, reason, created_at
               ) VALUES (?, ?, 'bulk_undo', ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
            )
            .bind(
              crypto.randomUUID(),
              uid,
              String(afterState.planName || "Premium Pro"),
              currentEnt && currentEnt.status === "ACTIVE" ? 1 : 0,
              currentEnt?.plan_name || "",
              Number(currentEnt?.expires_at || 0),
              currentEnt?.is_lifetime ? 1 : 0,
              beforeState.hadEntitlement && beforeState.status === "ACTIVE" ? 1 : 0,
              String(beforeState.planName || ""),
              Number(beforeState.expiresAt || 0),
              beforeState.isLifetime ? 1 : 0,
              batchId,
              user.uid,
              user.email || "admin",
              `Undo bulk batch ${batchId}`,
              now
            )
        );
      } else if (action === "grant_attempts") {
        if (afterState.mode === "add" && afterState.bonusRowId) {
          const bonusRow = await db
            .prepare("SELECT id, delta, consumed_count, reversed_at FROM user_bonus_attempts WHERE id = ?")
            .bind(afterState.bonusRowId)
            .first<{ id: string; delta: number; consumed_count: number; reversed_at: number | null }>();
          if (!bonusRow) {
            skipped.push({ userId: uid, reason: "Bonus attempt entry missing" });
            statements.push(
              db
                .prepare("UPDATE admin_bulk_batch_items SET undo_skip_reason = ? WHERE id = ?")
                .bind("bonus_entry_missing", item.id)
            );
            continue;
          }
          const consumed = Number(bonusRow.consumed_count || 0);
          const delta = Number(bonusRow.delta || 0);
          if (consumed >= delta) {
            skipped.push({ userId: uid, reason: "Granted bonus attempts were already consumed" });
            statements.push(
              db
                .prepare("UPDATE admin_bulk_batch_items SET undo_skip_reason = ? WHERE id = ?")
                .bind("already_consumed", item.id)
            );
            continue;
          }
          // Preserve consumed_count intact; only freeze remaining unconsumed bonus via reversed_at.
          statements.push(
            db
              .prepare("UPDATE user_bonus_attempts SET reversed_at = ? WHERE id = ? AND reversed_at IS NULL")
              .bind(now, bonusRow.id)
          );
        } else {
          const resetAt = Number(afterState.unlockedAt || batch.created_at || 0);
          const newerAttempt = afterState.examId
            ? await db
                .prepare("SELECT 1 AS ok FROM attempts WHERE user_id = ? AND exam_id = ? AND timestamp > ? LIMIT 1")
                .bind(uid, String(afterState.examId), resetAt)
                .first()
            : await db
                .prepare("SELECT 1 AS ok FROM attempts WHERE user_id = ? AND timestamp > ? LIMIT 1")
                .bind(uid, resetAt)
                .first();
          if (newerAttempt) {
            skipped.push({ userId: uid, reason: "Student already took an attempt after unlock" });
            statements.push(
              db
                .prepare("UPDATE admin_bulk_batch_items SET undo_skip_reason = ? WHERE id = ?")
                .bind("attempt_already_taken", item.id)
            );
            continue;
          }
          if (afterState.resetId) {
            statements.push(
              db.prepare("DELETE FROM attempt_lock_resets WHERE id = ?").bind(String(afterState.resetId))
            );
          }
          const oldLocks = Array.isArray(beforeState.locks) ? beforeState.locks : [];
          for (const lk of oldLocks) {
            statements.push(
              db
                .prepare(
                  "INSERT INTO attempt_locks (id, user_id, exam_id, timestamp, source) VALUES (?, ?, ?, ?, ?) ON CONFLICT(id) DO NOTHING"
                )
                .bind(
                  String(lk.id || `${uid}_${lk.exam_id}`),
                  uid,
                  String(lk.exam_id || ""),
                  Number(lk.timestamp || now),
                  String(lk.source || "undo")
                )
            );
          }
        }
      } else {
        // enable / suspend revert
        statements.push(
          db
            .prepare("UPDATE users SET disabled = ?, suspension_reason = ? WHERE id = ?")
            .bind(beforeState.disabled ? 1 : 0, String(beforeState.suspensionReason || ""), uid)
        );
        if (beforeState.disabled) {
          statements.push(db.prepare("DELETE FROM user_presence_sessions WHERE user_id = ?").bind(uid));
        }
      }

      undoneCount++;
      statements.push(
        db.prepare("UPDATE admin_bulk_batch_items SET undone_at = ? WHERE id = ?").bind(now, item.id)
      );
      statements.push(
        db
          .prepare("DELETE FROM student_notifications WHERE batch_id = ? AND user_id = ? AND is_read = 0")
          .bind(batchId, uid)
      );
    }

    statements.push(
      db
        .prepare("UPDATE admin_bulk_batches SET undone_at = ?, undone_by = ? WHERE batch_id = ?")
        .bind(now, user.email || "admin", batchId)
    );
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: action === "grant_premium" ? "PREMIUM_BULK_UNDONE" : "USER_BULK_UNDONE",
      description: `Undid bulk ${action} batch ${batchId}: reverted ${undoneCount}, skipped ${skipped.length}`,
      targetType: "bulk_batch",
      targetId: batchId,
      metadata: { batchId, action, undoneCount, skippedCount: skipped.length },
    });
    statements.push(auditStmt);

    await runBatch(db, statements);

    return c.json({
      success: true,
      data: {
        batchId,
        undoneCount,
        skippedCount: skipped.length,
        skipped,
      },
    });
  });
}

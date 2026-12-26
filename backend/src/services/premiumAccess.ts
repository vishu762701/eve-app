// ============================================================================
// Central Scope-Aware Premium Access & Derived Legacy Cache Helpers
// ============================================================================

import { getAdminPermissions, isOwnerEmail } from "../auth";
import { AuthUser, Env, PremiumEntitlementGrantRow, PremiumEntitlementRow } from "../types";

export interface PremiumGrantSummary {
  id: string;
  planId: string;
  planName: string;
  scopeType: "GLOBAL" | "EXAM";
  scopeExamId: string;
  startsAt: number;
  expiresAt: number | null;
  isLifetime: boolean;
  status: "ACTIVE" | "EXPIRED" | "REVOKED" | "REFUNDED";
  effectiveStatus: "ACTIVE" | "QUEUED" | "EXPIRED" | "REVOKED" | "REFUNDED";
  source: string;
  orderId: string;
  createdAt: number;
  updatedAt: number;
}

export type StudentGrantRow = Pick<
  PremiumEntitlementGrantRow,
  | "id"
  | "plan_id"
  | "plan_name"
  | "scope_type"
  | "scope_exam_id"
  | "starts_at"
  | "expires_at"
  | "is_lifetime"
  | "status"
  | "source"
  | "order_id"
  | "created_at"
  | "updated_at"
>;

export interface PremiumAccessResult {
  hasAccess: boolean;
  scope: "PRIVILEGED" | "GLOBAL" | "EXAM" | "NONE";
  activeGrants: PremiumGrantSummary[];
  globalActive: boolean;
  examActive: boolean;
  isPrivileged: boolean;
  isOwner: boolean;
}

export interface GlobalEntitlementView {
  isPremium: boolean;
  status: string;
  planName: string;
  activatedAt: number;
  expiresAt: number | null;
  isLifetime: boolean;
  source: string;
}

const GLOBAL_ONLY_FEATURES = new Set(["global", "emoji", "emojis", "stickers", "banners"]);

const STUDENT_GRANT_COLUMNS = `id, plan_id, plan_name, scope_type, scope_exam_id,
  starts_at, expires_at, is_lifetime, status, source, order_id, created_at, updated_at`;

const FULL_GRANT_COLUMNS = `${STUDENT_GRANT_COLUMNS}, user_id, purchase_token_hash`;

const LEGACY_ENTITLEMENT_COLUMNS = `user_id, plan_id, plan_name, payment_order_id,
  activated_at, expires_at, is_lifetime, status, source, created_at, updated_at`;

function isMissingTableError(err: unknown, tableName: string): boolean {
  const msg = err instanceof Error ? err.message : String(err || "");
  return new RegExp(`no such table:\\s*${tableName}\\b`, "i").test(msg);
}

export async function getAdminOrOwnerPremiumAccess(
  db: D1Database,
  user?: Pick<AuthUser, "email" | "isAdmin"> | null,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): Promise<{ isPrivileged: boolean; isOwner: boolean }> {
  const email = user?.email ? user.email.trim().toLowerCase() : "";
  if (!email) {
    return { isPrivileged: false, isOwner: false };
  }
  const perms = await getAdminPermissions(db, email, env).catch(() => null);
  if (perms) {
    return { isPrivileged: true, isOwner: perms.isOwner };
  }
  if (user?.isAdmin) {
    return { isPrivileged: true, isOwner: isOwnerEmail(email, env) };
  }
  return { isPrivileged: false, isOwner: false };
}

export function toGrantSummary(row: StudentGrantRow, now: number = Date.now()): PremiumGrantSummary {
  const upperStatus = String(row.status || "ACTIVE").toUpperCase();
  const isLifetime = Number(row.is_lifetime || 0) === 1;
  const startsAt = Number(row.starts_at || 0);
  const expiresAt = row.expires_at === null || row.expires_at === undefined ? null : Number(row.expires_at);
  const isExpired = upperStatus === "ACTIVE" && !isLifetime && expiresAt !== null && expiresAt <= now;

  let status: PremiumGrantSummary["status"] = "ACTIVE";
  if (upperStatus === "REVOKED") status = "REVOKED";
  else if (upperStatus === "REFUNDED") status = "REFUNDED";
  else if (upperStatus === "EXPIRED" || isExpired) status = "EXPIRED";

  let effectiveStatus: PremiumGrantSummary["effectiveStatus"] = status;
  if (status === "ACTIVE" && startsAt > now) {
    effectiveStatus = "QUEUED";
  }

  return {
    id: row.id,
    planId: row.plan_id || "default",
    planName: row.plan_name || "Premium Pro",
    scopeType: String(row.scope_type || "GLOBAL").toUpperCase() === "EXAM" ? "EXAM" : "GLOBAL",
    scopeExamId: String(row.scope_exam_id || ""),
    startsAt,
    expiresAt,
    isLifetime,
    status,
    effectiveStatus,
    source: row.source || "PAYMENT",
    orderId: row.order_id || "",
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
  };
}

function legacyRowToGrantRow(
  row: Omit<PremiumEntitlementRow, "payment_provider_id">
): PremiumEntitlementGrantRow {
  const upperStatus = String(row.status || "ACTIVE").toUpperCase();
  const normalizedStatus: PremiumEntitlementGrantRow["status"] =
    upperStatus === "REVOKED" || upperStatus === "REFUNDED" || upperStatus === "EXPIRED"
      ? (upperStatus as PremiumEntitlementGrantRow["status"])
      : "ACTIVE";
  return {
    id: `legacy_${row.user_id}`,
    user_id: row.user_id,
    plan_id: row.plan_id || "default",
    plan_name: row.plan_name || "Premium Pro",
    scope_type: "GLOBAL",
    scope_exam_id: "",
    starts_at: Number(row.activated_at || row.created_at || 0),
    expires_at: row.expires_at ?? null,
    is_lifetime: Number(row.is_lifetime || 0),
    status: normalizedStatus,
    source: row.source || "PAYMENT",
    order_id: row.payment_order_id || "",
    purchase_token_hash: "",
    created_at: Number(row.created_at || 0),
    updated_at: Number(row.updated_at || 0),
  };
}

async function loadGrantRowsWithColumns<T>(
  db: D1Database,
  userId: string,
  columns: string
): Promise<T[]> {
  if (!userId) return [];
  try {
    const { results } = await db
      .prepare(
        `SELECT ${columns} FROM premium_entitlement_grants
         WHERE user_id = ?
         ORDER BY starts_at ASC, created_at ASC`
      )
      .bind(userId)
      .all<T>();
    if (results && results.length > 0) {
      return results;
    }
  } catch (err) {
    // Only fall back when the multi-grant table genuinely does not exist yet (pre-0060 test DBs).
    // Genuine database errors MUST fail closed instead of falling back to legacy entitlements.
    if (!isMissingTableError(err, "premium_entitlement_grants")) {
      throw err;
    }
  }

  try {
    const legacy = await db
      .prepare(`SELECT ${LEGACY_ENTITLEMENT_COLUMNS} FROM premium_entitlements WHERE user_id = ?`)
      .bind(userId)
      .first<Omit<PremiumEntitlementRow, "payment_provider_id">>();
    if (legacy) {
      return [legacyRowToGrantRow(legacy) as unknown as T];
    }
  } catch (err) {
    if (!isMissingTableError(err, "premium_entitlements")) {
      throw err;
    }
  }
  return [];
}

/**
 * Narrow student entitlement loader omitting sensitive payment metadata (e.g. purchase_token_hash).
 */
export async function loadStudentGrantRows(db: D1Database, userId: string): Promise<StudentGrantRow[]> {
  return loadGrantRowsWithColumns<StudentGrantRow>(db, userId, STUDENT_GRANT_COLUMNS);
}

/**
 * Full grant loader for settlement and administrative workflows requiring purchase_token_hash.
 */
export async function loadUserGrantRows(db: D1Database, userId: string): Promise<PremiumEntitlementGrantRow[]> {
  return loadGrantRowsWithColumns<PremiumEntitlementGrantRow>(db, userId, FULL_GRANT_COLUMNS);
}

async function resolveParentExamId(db: D1Database, baseId: string): Promise<string> {
  if (!baseId) return "";
  try {
    const examRow = await db
      .prepare("SELECT parent_exam_id FROM exams WHERE id = ?")
      .bind(baseId)
      .first<{ parent_exam_id?: string | null }>();
    return String(examRow?.parent_exam_id || "").trim();
  } catch (err) {
    if (!isMissingTableError(err, "exams")) {
      throw err;
    }
    return "";
  }
}

async function evaluateAccessFromSummaries(
  db: D1Database,
  summaries: PremiumGrantSummary[],
  examId?: string | null,
  feature?: string | null
): Promise<PremiumAccessResult> {
  const activeGrants = summaries.filter((g) => g.effectiveStatus === "ACTIVE");
  const globalActive = activeGrants.some((g) => g.scopeType === "GLOBAL");

  const normalizedFeature = String(feature || "").trim().toLowerCase();
  const forceGlobalOnly = GLOBAL_ONLY_FEATURES.has(normalizedFeature);

  let examActive = false;
  const cleanExamId = String(examId || "").trim();
  if (!forceGlobalOnly && cleanExamId) {
    const activeExamGrants = activeGrants.filter(
      (g) => g.scopeType === "EXAM" && Boolean(g.scopeExamId)
    );
    if (activeExamGrants.length > 0) {
      const baseId = cleanExamId.includes("__") ? cleanExamId.split("__")[0].trim() : cleanExamId;
      examActive = activeExamGrants.some(
        (g) => g.scopeExamId === cleanExamId || (Boolean(baseId) && g.scopeExamId === baseId)
      );
      if (!examActive && baseId) {
        // Resolve parent_exam_id only when active exam-scoped grants exist and direct/base match missed.
        const parentId = await resolveParentExamId(db, baseId);
        if (parentId) {
          examActive = activeExamGrants.some((g) => g.scopeExamId === parentId);
        }
      }
    }
  }

  const hasAccess = forceGlobalOnly ? globalActive : globalActive || examActive;
  const scope: PremiumAccessResult["scope"] = globalActive ? "GLOBAL" : examActive && hasAccess ? "EXAM" : "NONE";

  return {
    hasAccess,
    scope,
    activeGrants,
    globalActive,
    examActive,
    isPrivileged: false,
    isOwner: false,
  };
}

function buildLegacyViewFromGrants(grants: PremiumGrantSummary[]): GlobalEntitlementView {
  const globalGrants = grants.filter((g) => g.scopeType === "GLOBAL");

  if (globalGrants.length === 0) {
    return {
      isPremium: false,
      status: "NONE",
      planName: "",
      activatedAt: 0,
      expiresAt: null,
      isLifetime: false,
      source: "",
    };
  }

  const liveGlobals = globalGrants.filter((g) => g.effectiveStatus === "ACTIVE" || g.effectiveStatus === "QUEUED");
  const activeNow = globalGrants.filter((g) => g.effectiveStatus === "ACTIVE");

  if (activeNow.length > 0) {
    const isLifetime = liveGlobals.some((g) => g.isLifetime);
    const maxExpiresAt = isLifetime
      ? null
      : Math.max(...liveGlobals.map((g) => Number(g.expiresAt || 0)));
    const earliestStart = Math.min(...activeNow.map((g) => Number(g.startsAt || 0)));
    const representative =
      liveGlobals.find((g) => g.isLifetime) ||
      [...activeNow].sort((a, b) => Number(b.expiresAt || 0) - Number(a.expiresAt || 0) || b.updatedAt - a.updatedAt)[0];

    return {
      isPremium: true,
      status: "ACTIVE",
      planName: representative.planName,
      activatedAt: earliestStart,
      expiresAt: maxExpiresAt,
      isLifetime,
      source: representative.source,
    };
  }

  if (liveGlobals.length > 0) {
    const rep = liveGlobals[0];
    return {
      isPremium: false,
      status: "NONE",
      planName: rep.planName,
      activatedAt: rep.startsAt,
      expiresAt: rep.expiresAt,
      isLifetime: rep.isLifetime,
      source: rep.source,
    };
  }

  const latestTerminal = [...globalGrants].sort((a, b) => b.updatedAt - a.updatedAt || b.createdAt - a.createdAt)[0];
  return {
    isPremium: false,
    status: latestTerminal.status,
    planName: latestTerminal.planName,
    activatedAt: latestTerminal.startsAt,
    expiresAt: latestTerminal.expiresAt,
    isLifetime: latestTerminal.isLifetime,
    source: latestTerminal.source,
  };
}

/**
 * Central scope-aware authorization helper.
 * Exam-only grants satisfy matching `examId` checks, never `GLOBAL` checks.
 */
export async function getPremiumAccess(
  db: D1Database,
  userId: string,
  examId?: string | null,
  feature?: string | null,
  options?: {
    user?: Pick<AuthUser, "email" | "isAdmin"> | null;
    env?: Pick<Env, "OWNER_EMAILS"> | null;
    now?: number;
  }
): Promise<PremiumAccessResult> {
  const now = options?.now ?? Date.now();
  if (options?.user) {
    const adminAccess = await getAdminOrOwnerPremiumAccess(db, options.user, options.env);
    if (adminAccess.isPrivileged) {
      return {
        hasAccess: true,
        scope: "PRIVILEGED",
        activeGrants: [],
        globalActive: true,
        examActive: Boolean(examId),
        isPrivileged: true,
        isOwner: adminAccess.isOwner,
      };
    }
  }

  if (!userId) {
    return {
      hasAccess: false,
      scope: "NONE",
      activeGrants: [],
      globalActive: false,
      examActive: false,
      isPrivileged: false,
      isOwner: false,
    };
  }

  const rows = await loadStudentGrantRows(db, userId);
  const summaries = rows.map((r) => toGrantSummary(r, now));
  return evaluateAccessFromSummaries(db, summaries, examId, feature);
}

/**
 * Backward-compatible global premium check.
 * Exam-only grants NEVER report true here.
 */
export async function isUserPremium(db: D1Database, uid: string): Promise<boolean> {
  if (!uid) return false;
  const access = await getPremiumAccess(db, uid, undefined, "global");
  return access.globalActive;
}

/**
 * Single request-scoped evaluation deriving legacy global entitlement view,
 * grant breakdown, and scope-aware access from one consistent DB read and timestamp.
 */
export async function getStudentPremiumStatusAndAccess(
  db: D1Database,
  userId: string,
  examId?: string | null,
  options?: { now?: number }
): Promise<{ legacy: GlobalEntitlementView; grants: PremiumGrantSummary[]; access: PremiumAccessResult }> {
  const now = options?.now ?? Date.now();
  const rows = await loadStudentGrantRows(db, userId);
  const grants = rows.map((r) => toGrantSummary(r, now));
  const legacy = buildLegacyViewFromGrants(grants);
  const access = await evaluateAccessFromSummaries(db, grants, examId, undefined);
  return { legacy, grants, access };
}

/**
 * Builds the legacy global entitlement view (strictly GLOBAL grants only)
 * plus the full grants list for callers that do not need exam-scoped access evaluation.
 */
export async function getStudentPremiumStatusPayload(
  db: D1Database,
  userId: string,
  now: number = Date.now()
): Promise<{ legacy: GlobalEntitlementView; grants: PremiumGrantSummary[] }> {
  const rows = await loadStudentGrantRows(db, userId);
  const grants = rows.map((r) => toGrantSummary(r, now));
  return { legacy: buildLegacyViewFromGrants(grants), grants };
}

/**
 * Prepares derived-cache upsert statement for `premium_entitlements` (GLOBAL scope only)
 * so existing callers/APKs reading `premium_entitlements` stay synchronized atomically
 * without ever leaking EXAM-only grants into global Premium.
 */
export function prepareDerivedGlobalCacheStatement(
  db: D1Database,
  userId: string,
  allUserGrants: PremiumEntitlementGrantRow[],
  now: number,
  options?: {
    fallbackProviderId?: string;
    legacySourceOverride?: string;
    requireOrderIdSettled?: string;
    requireGrantNotRefundedId?: string;
    requireNotTokenRevokedHash?: string;
  }
): D1PreparedStatement | null {
  const globalRows = allUserGrants.filter(
    (g) => String(g.scope_type || "GLOBAL").toUpperCase() === "GLOBAL"
  );
  if (globalRows.length === 0) {
    return null;
  }

  const liveGlobals = globalRows.filter(
    (g) =>
      String(g.status || "").toUpperCase() === "ACTIVE" &&
      (Number(g.is_lifetime || 0) === 1 || g.expires_at === null || Number(g.expires_at || 0) > now)
  );
  const activeNowGlobals = liveGlobals.filter((g) => Number(g.starts_at || 0) <= now);

  if (activeNowGlobals.length > 0) {
    const isLifetime = liveGlobals.some((g) => Number(g.is_lifetime || 0) === 1) ? 1 : 0;
    const expiresAt = isLifetime
      ? null
      : Math.max(...liveGlobals.map((g) => Number(g.expires_at || 0)));
    const activatedAt = Math.min(...activeNowGlobals.map((g) => Number(g.starts_at || now)));
    const rep =
      liveGlobals.find((g) => Number(g.is_lifetime || 0) === 1) ||
      [...liveGlobals].sort(
        (a, b) => Number(b.expires_at || 0) - Number(a.expires_at || 0) || Number(b.updated_at || 0) - Number(a.updated_at || 0)
      )[0];

    const guardParts: string[] = [];
    const guardBinds: string[] = [];
    if (options?.requireOrderIdSettled) {
      guardParts.push("EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)");
      guardBinds.push(options.requireOrderIdSettled);
    }
    if (options?.requireGrantNotRefundedId) {
      guardParts.push("NOT EXISTS (SELECT 1 FROM premium_entitlement_grants WHERE id = ? AND UPPER(COALESCE(status, '')) = 'REFUNDED')");
      guardBinds.push(options.requireGrantNotRefundedId);
    }
    if (options?.requireNotTokenRevokedHash) {
      guardParts.push("NOT EXISTS (SELECT 1 FROM premium_payment_events WHERE event_type = 'RTDN_SUB_12' AND status_to = 'REFUNDED' AND json_extract(payload_json, '$.purchaseTokenHash') = ?)");
      guardBinds.push(options.requireNotTokenRevokedHash);
    }
    const guardClause = guardParts.length > 0 ? `WHERE ${guardParts.join(" AND ")}` : "WHERE 1=1";

    return db
      .prepare(
        `INSERT INTO premium_entitlements (
           user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
           activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
         )
         SELECT ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?
         ${guardClause}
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
        userId,
        rep.plan_id || "default",
        rep.plan_name || "Premium Pro",
        rep.order_id || "",
        options?.fallbackProviderId || rep.purchase_token_hash || rep.source || "",
        activatedAt,
        expiresAt,
        isLifetime,
        options?.legacySourceOverride || rep.source || "PAYMENT",
        Math.min(...globalRows.map((g) => Number(g.created_at || now))),
        now,
        ...guardBinds
      );
  }

  // No active GLOBAL grants remain; reflect latest terminal GLOBAL status in derived cache.
  const latest = [...globalRows].sort(
    (a, b) => Number(b.updated_at || 0) - Number(a.updated_at || 0) || Number(b.created_at || 0) - Number(a.created_at || 0)
  )[0];
  const rawStatus = String(latest.status || "EXPIRED").toUpperCase();
  const legacyStatus = rawStatus === "REFUNDED" ? "REVOKED" : rawStatus === "ACTIVE" ? "EXPIRED" : rawStatus;

  const termGuardParts: string[] = [];
  const termGuardBinds: string[] = [];
  if (options?.requireOrderIdSettled) {
    termGuardParts.push("EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)");
    termGuardBinds.push(options.requireOrderIdSettled);
  }
  if (options?.requireGrantNotRefundedId) {
    termGuardParts.push("NOT EXISTS (SELECT 1 FROM premium_entitlement_grants WHERE id = ? AND UPPER(COALESCE(status, '')) = 'REFUNDED')");
    termGuardBinds.push(options.requireGrantNotRefundedId);
  }
  if (options?.requireNotTokenRevokedHash) {
    termGuardParts.push("NOT EXISTS (SELECT 1 FROM premium_payment_events WHERE event_type = 'RTDN_SUB_12' AND status_to = 'REFUNDED' AND json_extract(payload_json, '$.purchaseTokenHash') = ?)");
    termGuardBinds.push(options.requireNotTokenRevokedHash);
  }
  const termGuardClause = termGuardParts.length > 0 ? `WHERE ${termGuardParts.join(" AND ")}` : "WHERE 1=1";

  return db
    .prepare(
      `INSERT INTO premium_entitlements (
         user_id, plan_id, plan_name, payment_order_id, payment_provider_id,
         activated_at, expires_at, is_lifetime, status, source, created_at, updated_at
       )
       SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
       ${termGuardClause}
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
      userId,
      latest.plan_id || "default",
      latest.plan_name || "Premium Pro",
      latest.order_id || "",
      options?.fallbackProviderId || latest.purchase_token_hash || latest.source || "",
      Number(latest.starts_at || now),
      latest.expires_at ?? null,
      Number(latest.is_lifetime || 0),
      legacyStatus,
      latest.source || "PAYMENT",
      Number(latest.created_at || now),
      now,
      ...termGuardBinds
    );
}

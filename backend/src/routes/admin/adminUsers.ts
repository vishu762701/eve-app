// ============================================================================
// Pack 4 Admin Users Directory, Live Presence, Masked Phone & Audit Reveal,
// Admin Meta, Attempt Bonus/Unlock & Student 360 Detail Routes
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { isUserAdmin } from "../../auth";
import { PremiumEntitlementRow } from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { dispatchUserNotificationPush } from "../../util/fcmPush";
import {
  buildPrefixBounds,
  dbPwdToApi,
  decodeStudentCursor,
  encodeStudentCursor,
  getIstDayBounds,
  maskPhoneNumber,
  normalizeCategory,
  normalizePhoneDigits,
  normalizeStudentSort,
  parseNullablePwdInput,
  StudentSortMode,
} from "../../util/studentProfile";
import { AdminAppEnv, adminError } from "./common";
import { registerAdminUsersBulkRoutes } from "./adminUsersBulk";

export const adminUsersRoutes = new Hono<AdminAppEnv>();

interface AdminUsersSchemaCaps {
  hasEveId: boolean;
  hasUsername: boolean;
  hasTelegramUsername: boolean;
  hasPhone: boolean;
  hasPhoneDigits: boolean;
  hasBio: boolean;
  hasPhotoUrl: boolean;
  hasPwd: boolean;
  hasAppVersion: boolean;
  hasAdminNote: boolean;
  hasSuspensionReason: boolean;
  hasFcmMeta: boolean;
  hasPresenceTable: boolean;
  hasAttemptLocksTable: boolean;
  hasAttemptResetsTable: boolean;
  hasBonusAttemptsTable: boolean;
  hasPremiumEventsTable: boolean;
  hasStudentNotificationsTable: boolean;
  hasPremiumTable: boolean;
  hasAttemptsTable: boolean;
  hasLeaderboardPublicIds: boolean;
}

async function getAdminUsersSchemaCaps(db: D1Database): Promise<AdminUsersSchemaCaps> {
  const [colsRes, tablesRes] = await Promise.all([
    db.prepare("PRAGMA table_info(users)").bind().all<{ name: string }>().catch(() => ({ results: [] as { name: string }[] })),
    db
      .prepare("SELECT name FROM sqlite_master WHERE type = 'table'")
      .bind()
      .all<{ name: string }>()
      .catch(() => ({ results: [] as { name: string }[] })),
  ]);
  const cols = new Set((colsRes.results || []).map((c) => String(c?.name || "").toLowerCase()));
  const tables = new Set((tablesRes.results || []).map((t) => String(t?.name || "").toLowerCase()));
  return {
    hasEveId: cols.has("eve_id"),
    hasUsername: cols.has("username"),
    hasTelegramUsername: cols.has("telegram_username"),
    hasPhone: cols.has("phone"),
    hasPhoneDigits: cols.has("phone_digits"),
    hasBio: cols.has("bio"),
    hasPhotoUrl: cols.has("photo_url"),
    hasPwd: cols.has("pwd"),
    hasAppVersion: cols.has("app_version"),
    hasAdminNote: cols.has("admin_note"),
    hasSuspensionReason: cols.has("suspension_reason"),
    hasFcmMeta: cols.has("fcm_token_updated_at"),
    hasPresenceTable: tables.has("user_presence_sessions"),
    hasAttemptLocksTable: tables.has("attempt_locks"),
    hasAttemptResetsTable: tables.has("attempt_lock_resets"),
    hasBonusAttemptsTable: tables.has("user_bonus_attempts"),
    hasPremiumEventsTable: tables.has("premium_entitlement_events"),
    hasStudentNotificationsTable: tables.has("student_notifications"),
    hasPremiumTable: tables.has("premium_entitlements"),
    hasAttemptsTable: tables.has("attempts"),
    hasLeaderboardPublicIds: tables.has("leaderboard_public_ids"),
  };
}

async function resolveTargetUserId(db: D1Database, rawId: string, caps: AdminUsersSchemaCaps): Promise<string> {
  const clean = decodeURIComponent(String(rawId || "")).trim();
  if (clean.startsWith("pub_") && caps.hasLeaderboardPublicIds) {
    try {
      const mapped = await db
        .prepare("SELECT user_id FROM leaderboard_public_ids WHERE public_id = ? LIMIT 1")
        .bind(clean)
        .first<{ user_id?: string }>();
      if (mapped?.user_id) {
        return String(mapped.user_id).trim();
      }
    } catch {}
  }
  return clean;
}

function categoryMatchClause(categoryFilter: string): { sql: string; bindings: any[] } | null {
  const raw = categoryFilter.trim();
  if (!raw || raw.toLowerCase() === "all") return null;
  const canonical = normalizeCategory(raw);
  const lower = canonical.toLowerCase();
  if (lower === "not set") {
    return {
      sql: "(COALESCE(TRIM(u.category), '') = '' OR LOWER(TRIM(COALESCE(u.category, ''))) IN ('not set', 'not_set', 'notset', 'unset', 'none'))",
      bindings: [],
    };
  }
  if (lower === "general") {
    return {
      sql: "LOWER(TRIM(COALESCE(u.category, ''))) IN ('general', 'gen', 'ur', 'unreserved')",
      bindings: [],
    };
  }
  if (lower === "obc (ncl)") {
    return {
      sql: "LOWER(TRIM(COALESCE(u.category, ''))) IN ('obc', 'obc ncl', 'obc-ncl', 'obc_ncl', 'obc(ncl)', 'obc (ncl)', 'obc non creamy layer', 'obc non-creamy layer')",
      bindings: [],
    };
  }
  if (lower === "mbc (ncl)") {
    return {
      sql: "LOWER(TRIM(COALESCE(u.category, ''))) IN ('mbc', 'mbc ncl', 'mbc-ncl', 'mbc_ncl', 'mbc(ncl)', 'mbc (ncl)', 'mbc non creamy layer', 'mbc non-creamy layer', 'sbc', 'sbc (ncl)')",
      bindings: [],
    };
  }
  return {
    sql: "LOWER(TRIM(COALESCE(u.category, ''))) = ?",
    bindings: [raw.toLowerCase()],
  };
}

function buildIndexedSearchCondition(
  q: string,
  caps: AdminUsersSchemaCaps
): { sql: string; bindings: any[] } | null {
  const clean = q.trim();
  if (!clean) return null;

  const orParts: string[] = [];
  const bindings: any[] = [];
  const digits = normalizePhoneDigits(clean);

  // 1. Digits-normalized indexed phone lookup (supports 4+ digits, optional +91 prefix)
  if (digits.length >= 4 && /^[+0-9 ()-]+$/.test(clean)) {
    if (caps.hasPhoneDigits) {
      const bounds = buildPrefixBounds(digits);
      if (bounds) {
        orParts.push("(u.phone_digits >= ? AND u.phone_digits < ?)");
        bindings.push(bounds.start, bounds.end);
      }
      if (!digits.startsWith("91") && digits.length <= 10) {
        const indiaBounds = buildPrefixBounds(`91${digits}`);
        if (indiaBounds) {
          orParts.push("(u.phone_digits >= ? AND u.phone_digits < ?)");
          bindings.push(indiaBounds.start, indiaBounds.end);
        }
      }
    } else if (caps.hasPhone) {
      const bounds = buildPrefixBounds(digits);
      if (bounds) {
        orParts.push("(u.phone >= ? AND u.phone < ?)");
        bindings.push(`+${bounds.start}`, `+${bounds.end}`);
      }
    }
  }

  // 2. Indexed exact/prefix EV-ID lookup
  if (caps.hasEveId) {
    const upper = clean.toUpperCase();
    const upperBounds = buildPrefixBounds(upper);
    if (upperBounds) {
      orParts.push("(u.eve_id >= ? AND u.eve_id < ?)");
      bindings.push(upperBounds.start, upperBounds.end);
    } else {
      orParts.push("u.eve_id = ?");
      bindings.push(upper);
    }
  }

  // 3. Indexed prefix username / telegram_username / email lookup
  const handle = clean.replace(/^@+/, "").trim().toLowerCase();
  if (handle.length >= 1) {
    const lowerBounds = buildPrefixBounds(handle);
    if (lowerBounds) {
      if (caps.hasUsername && /^[a-z0-9_]{2,}$/.test(handle)) {
        orParts.push("(LOWER(COALESCE(u.username, '')) >= ? AND LOWER(COALESCE(u.username, '')) < ?)");
        bindings.push(lowerBounds.start, lowerBounds.end);
      }
      if (caps.hasTelegramUsername && /^[a-z0-9_]{2,}$/.test(handle)) {
        orParts.push("(LOWER(COALESCE(u.telegram_username, '')) >= ? AND LOWER(COALESCE(u.telegram_username, '')) < ?)");
        bindings.push(lowerBounds.start, lowerBounds.end);
      }
      if (handle.length >= 2) {
        orParts.push("(LOWER(COALESCE(u.email, '')) >= ? AND LOWER(COALESCE(u.email, '')) < ?)");
        bindings.push(lowerBounds.start, lowerBounds.end);
      }
    }
  }

  // 4. Bounded prefix name search (>= 3 characters; avoids unbounded full-table %q% scans)
  const lowerName = clean.toLowerCase();
  if (lowerName.length >= 3) {
    const nameBounds = buildPrefixBounds(lowerName);
    if (nameBounds) {
      orParts.push("(LOWER(COALESCE(u.display_name, '')) >= ? AND LOWER(COALESCE(u.display_name, '')) < ?)");
      bindings.push(nameBounds.start, nameBounds.end);
    } else {
      orParts.push("LOWER(COALESCE(u.display_name, '')) = ?");
      bindings.push(lowerName);
    }
  }

  if (orParts.length === 0) {
    return { sql: "1 = 0", bindings: [] };
  }
  return { sql: `(${orParts.join(" OR ")})`, bindings };
}

function buildCursorCondition(
  sort: StudentSortMode,
  cursorRaw: string | undefined,
  onlineExpr: string,
  hasPresenceTable: boolean,
  now: number
): { sql: string; bindings: any[] } | null {
  if (!cursorRaw) return null;
  const cursor = decodeStudentCursor(cursorRaw, sort);
  if (!cursor) return null;

  if (cursor.s === "last_active") {
    return {
      sql: "(COALESCE(u.last_active, 0) < ? OR (COALESCE(u.last_active, 0) = ? AND u.id > ?))",
      bindings: [cursor.v, cursor.v, cursor.id],
    };
  }
  if (cursor.s === "newest") {
    return {
      sql: "(COALESCE(u.created_at, 0) < ? OR (COALESCE(u.created_at, 0) = ? AND u.id > ?))",
      bindings: [cursor.v, cursor.v, cursor.id],
    };
  }
  if (cursor.s === "name") {
    return {
      sql: "(LOWER(COALESCE(u.display_name, '')) > ? OR (LOWER(COALESCE(u.display_name, '')) = ? AND u.id > ?))",
      bindings: [cursor.v, cursor.v, cursor.id],
    };
  }
  // online_first: onlineExpr itself may contain a ? binding for expires_at > now
  const bindings: any[] = [];
  if (hasPresenceTable) bindings.push(now);
  bindings.push(cursor.on);
  if (hasPresenceTable) bindings.push(now);
  bindings.push(cursor.on, cursor.v, cursor.v, cursor.id);
  return {
    sql: `((${onlineExpr}) < ? OR ((${onlineExpr}) = ? AND (COALESCE(u.last_active, 0) < ? OR (COALESCE(u.last_active, 0) = ? AND u.id > ?))))`,
    bindings,
  };
}

function buildOrderBySql(sort: StudentSortMode, onlineExpr: string): string {
  switch (sort) {
    case "online_first":
      return `ORDER BY (${onlineExpr}) DESC, COALESCE(u.last_active, 0) DESC, u.id ASC`;
    case "newest":
      return "ORDER BY COALESCE(u.created_at, 0) DESC, u.id ASC";
    case "name":
      return "ORDER BY LOWER(COALESCE(u.display_name, '')) ASC, u.id ASC";
    case "last_active":
    default:
      return "ORDER BY COALESCE(u.last_active, 0) DESC, u.id ASC";
  }
}

async function computeDirectorySummary(
  db: D1Database,
  caps: AdminUsersSchemaCaps,
  now: number
): Promise<{ total: number; online: number; premium: number; banned: number }> {
  const onlineSubquery = caps.hasPresenceTable
    ? `SUM(CASE WHEN EXISTS (
         SELECT 1 FROM user_presence_sessions ups
         WHERE ups.user_id = u.id AND ups.expires_at > ?
       ) THEN 1 ELSE 0 END) AS online`
    : "0 AS online";
  const premiumSubquery = caps.hasPremiumTable
    ? `SUM(CASE WHEN EXISTS (
         SELECT 1 FROM premium_entitlements pe
         WHERE pe.user_id = u.id AND pe.status = 'ACTIVE'
           AND (pe.is_lifetime = 1 OR pe.expires_at IS NULL OR pe.expires_at > ?)
       ) THEN 1 ELSE 0 END) AS premium`
    : "0 AS premium";

  const binds: number[] = [];
  if (caps.hasPresenceTable) binds.push(now);
  if (caps.hasPremiumTable) binds.push(now);

  const row = await db
    .prepare(
      `SELECT
         COUNT(*) AS total,
         ${onlineSubquery},
         ${premiumSubquery},
         SUM(CASE WHEN COALESCE(u.disabled, 0) = 1 THEN 1 ELSE 0 END) AS banned
       FROM users u`
    )
    .bind(...binds)
    .first<{ total: number; online: number; premium: number; banned: number }>();

  return {
    total: Number(row?.total || 0),
    online: Number(row?.online || 0),
    premium: Number(row?.premium || 0),
    banned: Number(row?.banned || 0),
  };
}

// GET /api/admin/users - Keyset Paginated, Indexed Search, Real Presence & Smart Segments
adminUsersRoutes.get("/users", requirePermission("manage_users"), async (c) => {
  const q = String(c.req.query("q") || "").trim();
  const rawFilter = String(c.req.query("filter") || "all").trim().toLowerCase();
  const filter = rawFilter === "banned" ? "suspended" : rawFilter;
  const rawSegment = String(c.req.query("segment") || "").trim().toLowerCase();
  const categoryFilter = String(c.req.query("category") || "").trim();
  const pwdFilter = String(c.req.query("pwd") || "").trim().toLowerCase();
  const rawSort = String(c.req.query("sort") || "").trim();
  const sort = normalizeStudentSort(rawSort);
  const cursorRaw = String(c.req.query("cursor") || "").trim() || undefined;
  const rawLimit = c.req.query("limit");
  const rawPageSize = c.req.query("pageSize");
  const rawPage = c.req.query("page");

  if (q.length > 160) {
    return adminError(c, 400, "INVALID_SEARCH", "Search query too long (max 160 characters)");
  }
  if (!["all", "online", "premium", "free", "suspended"].includes(filter)) {
    return adminError(c, 400, "INVALID_FILTER", "filter must be all, online, premium, free, or suspended");
  }
  if (
    rawSegment &&
    rawSegment !== "all" &&
    !["expiring_7d", "inactive_7d", "attempt_locked", "new_today", "category_not_set"].includes(rawSegment)
  ) {
    return adminError(
      c,
      400,
      "INVALID_SEGMENT",
      "segment must be expiring_7d, inactive_7d, attempt_locked, new_today, or category_not_set"
    );
  }
  if (pwdFilter && !["all", "true", "false", "1", "0", "unset", "null"].includes(pwdFilter)) {
    return adminError(c, 400, "INVALID_PWD_FILTER", "pwd filter must be true, false, unset, or all");
  }
  if (cursorRaw && !decodeStudentCursor(cursorRaw, sort)) {
    return adminError(c, 400, "INVALID_CURSOR", "Malformed keyset cursor for the selected sort");
  }

  let pageSize = 25;
  if (rawLimit !== undefined) {
    const parsedLimit = Number(rawLimit);
    if (!Number.isInteger(parsedLimit) || parsedLimit < 1 || parsedLimit > 100) {
      return adminError(c, 400, "INVALID_LIMIT", "limit must be an integer between 1 and 100");
    }
    pageSize = parsedLimit;
  } else if (rawPageSize !== undefined) {
    const parsedPs = Number(rawPageSize);
    if (!Number.isInteger(parsedPs) || parsedPs < 1 || parsedPs > 200) {
      return adminError(c, 400, "INVALID_PAGINATION", "pageSize must be between 1 and 200");
    }
    pageSize = parsedPs;
  } else if (!cursorRaw && rawPage === undefined) {
    // Legacy unparameterized callers expect up to 200 records
    pageSize = 200;
  }

  let legacyPage = 1;
  if (!cursorRaw && rawPage !== undefined) {
    const parsedPage = Number(rawPage);
    if (!Number.isInteger(parsedPage) || parsedPage < 1 || parsedPage > 10_000) {
      return adminError(c, 400, "INVALID_PAGINATION", "page must be an integer between 1 and 10000");
    }
    legacyPage = parsedPage;
  }

  const db = c.env.DB;
  const now = Date.now();
  const caps = await getAdminUsersSchemaCaps(db);

  const onlineExpr = caps.hasPresenceTable
    ? `EXISTS (SELECT 1 FROM user_presence_sessions ups WHERE ups.user_id = u.id AND ups.expires_at > ?)`
    : "0";
  const premiumExpr = caps.hasPremiumTable
    ? `EXISTS (
         SELECT 1 FROM premium_entitlements pe_f
         WHERE pe_f.user_id = u.id AND pe_f.status = 'ACTIVE'
           AND (pe_f.is_lifetime = 1 OR pe_f.expires_at IS NULL OR pe_f.expires_at > ?)
       )`
    : "0";

  const baseConditions: string[] = [];
  const baseBindings: any[] = [];

  if (q) {
    const searchCond = buildIndexedSearchCondition(q, caps);
    if (searchCond) {
      baseConditions.push(searchCond.sql);
      baseBindings.push(...searchCond.bindings);
    }
  }

  if (filter === "online") {
    if (caps.hasPresenceTable) {
      baseConditions.push(onlineExpr);
      baseBindings.push(now);
    } else {
      baseConditions.push("1 = 0");
    }
  } else if (filter === "premium") {
    if (caps.hasPremiumTable) {
      baseConditions.push(premiumExpr);
      baseBindings.push(now);
    } else {
      baseConditions.push("1 = 0");
    }
  } else if (filter === "free") {
    if (caps.hasPremiumTable) {
      baseConditions.push(`NOT ${premiumExpr}`);
      baseBindings.push(now);
    }
  } else if (filter === "suspended") {
    baseConditions.push("COALESCE(u.disabled, 0) = 1");
  }

  if (rawSegment === "expiring_7d") {
    if (caps.hasPremiumTable) {
      baseConditions.push(
        `EXISTS (
          SELECT 1 FROM premium_entitlements pe_exp
          WHERE pe_exp.user_id = u.id AND pe_exp.status = 'ACTIVE'
            AND pe_exp.is_lifetime = 0 AND pe_exp.expires_at > ? AND pe_exp.expires_at <= ?
        )`
      );
      baseBindings.push(now, now + 7 * 86_400_000);
    } else {
      baseConditions.push("1 = 0");
    }
  } else if (rawSegment === "inactive_7d") {
    baseConditions.push("COALESCE(u.last_active, u.created_at, 0) < ?");
    baseBindings.push(now - 7 * 86_400_000);
  } else if (rawSegment === "attempt_locked") {
    if (caps.hasAttemptLocksTable) {
      baseConditions.push("EXISTS (SELECT 1 FROM attempt_locks al WHERE al.user_id = u.id)");
    } else {
      baseConditions.push("1 = 0");
    }
  } else if (rawSegment === "new_today") {
    const { startMs, endMs } = getIstDayBounds(now);
    baseConditions.push("(u.created_at >= ? AND u.created_at < ?)");
    baseBindings.push(startMs, endMs);
  } else if (rawSegment === "category_not_set") {
    baseConditions.push(
      "(COALESCE(TRIM(u.category), '') = '' OR LOWER(TRIM(COALESCE(u.category, ''))) IN ('not set', 'not_set', 'notset', 'unset', 'none'))"
    );
  }

  if (categoryFilter) {
    const catCond = categoryMatchClause(categoryFilter);
    if (catCond) {
      baseConditions.push(catCond.sql);
      baseBindings.push(...catCond.bindings);
    }
  }

  if (pwdFilter && pwdFilter !== "all" && caps.hasPwd) {
    if (pwdFilter === "true" || pwdFilter === "1") {
      baseConditions.push("u.pwd = 1");
    } else if (pwdFilter === "false" || pwdFilter === "0") {
      baseConditions.push("u.pwd = 0");
    } else if (pwdFilter === "unset" || pwdFilter === "null") {
      baseConditions.push("u.pwd IS NULL");
    }
  }

  const baseWhereSql = baseConditions.length > 0 ? `WHERE ${baseConditions.join(" AND ")}` : "";
  const cursorCond = buildCursorCondition(sort, cursorRaw, onlineExpr, caps.hasPresenceTable, now);
  const pageConditions = [...baseConditions];
  const selectExprBindings: any[] = [];
  if (caps.hasPresenceTable) selectExprBindings.push(now);
  if (caps.hasPremiumTable) selectExprBindings.push(now);

  const pageWhereBindings = [...baseBindings];
  if (cursorCond) {
    pageConditions.push(cursorCond.sql);
    pageWhereBindings.push(...cursorCond.bindings);
  }
  const pageWhereSql = pageConditions.length > 0 ? `WHERE ${pageConditions.join(" AND ")}` : "";

  const orderBySql = buildOrderBySql(sort, onlineExpr);
  const orderByBindings = sort === "online_first" && caps.hasPresenceTable ? [now] : [];

  const selectCols = [
    "u.id",
    caps.hasEveId ? "u.eve_id" : "'' AS eve_id",
    "u.email",
    "u.display_name",
    "u.dob",
    "u.category",
    caps.hasPwd ? "u.pwd" : "NULL AS pwd",
    caps.hasUsername ? "u.username" : "'' AS username",
    caps.hasTelegramUsername ? "u.telegram_username" : "'' AS telegram_username",
    caps.hasPhone ? "u.phone" : "'' AS phone",
    caps.hasBio ? "u.bio" : "'' AS bio",
    caps.hasPhotoUrl ? "u.photo_url" : "'' AS photo_url",
    caps.hasAppVersion ? "u.app_version" : "'' AS app_version",
    caps.hasSuspensionReason ? "u.suspension_reason" : "'' AS suspension_reason",
    "u.created_at",
    "u.last_active",
    "COALESCE(u.disabled, 0) AS disabled",
    `(${onlineExpr}) AS is_online_flag`,
    caps.hasPremiumTable
      ? `CASE WHEN pe.status = 'ACTIVE' AND (pe.is_lifetime = 1 OR pe.expires_at IS NULL OR pe.expires_at > ?) THEN 1 ELSE 0 END AS is_premium_active`
      : "0 AS is_premium_active",
    caps.hasPremiumTable ? "pe.plan_name AS premium_plan_name" : "'' AS premium_plan_name",
    caps.hasPremiumTable ? "pe.expires_at AS premium_expires_at" : "0 AS premium_expires_at",
    caps.hasPremiumTable ? "pe.is_lifetime AS premium_is_lifetime" : "0 AS premium_is_lifetime",
  ].join(", ");

  const premiumJoinSql = caps.hasPremiumTable ? "LEFT JOIN premium_entitlements pe ON pe.user_id = u.id" : "";

  const useOffsetClause = !cursorRaw && legacyPage > 1;
  const limitClause = useOffsetClause ? "LIMIT ? OFFSET ?" : "LIMIT ?";
  const limitBindings = useOffsetClause ? [pageSize + 1, (legacyPage - 1) * pageSize] : [pageSize + 1];

  const [summary, filteredCountRow, rowsRes] = await Promise.all([
    computeDirectorySummary(db, caps, now),
    db
      .prepare(`SELECT COUNT(*) AS cnt FROM users u ${baseWhereSql}`)
      .bind(...baseBindings)
      .first<{ cnt: number }>(),
    db
      .prepare(
        `SELECT ${selectCols}
         FROM users u
         ${premiumJoinSql}
         ${pageWhereSql}
         ${orderBySql}
         ${limitClause}`
      )
      .bind(...selectExprBindings, ...pageWhereBindings, ...orderByBindings, ...limitBindings)
      .all<any>(),
  ]);

  const rawRows = rowsRes.results || [];
  const hasMore = rawRows.length > pageSize;
  const sliced = hasMore ? rawRows.slice(0, pageSize) : rawRows;
  const filteredTotal = Number(filteredCountRow?.cnt || 0);
  const totalPages = Math.ceil(filteredTotal / pageSize);

  const users = sliced.map((row) => {
    const masked = maskPhoneNumber(row.phone);
    return {
      id: row.id,
      eveId: row.eve_id || "",
      email: row.email || "",
      displayName: row.display_name || "Student",
      dob: row.dob || "",
      category: normalizeCategory(row.category),
      pwd: dbPwdToApi(row.pwd),
      username: row.telegram_username || row.username || "",
      maskedPhone: masked.maskedPhone,
      hasPhone: masked.hasPhone,
      bio: row.bio || "",
      photoUrl: row.photo_url || "",
      appVersion: row.app_version || "",
      createdAt: Number(row.created_at || 0),
      lastActive: Number(row.last_active || 0),
      isOnline: Boolean(row.is_online_flag),
      disabled: Boolean(row.disabled),
      suspensionReason: row.suspension_reason || "",
      isPremium: Boolean(row.is_premium_active),
      isLifetime: Boolean(row.is_premium_active && row.premium_is_lifetime === 1),
      premiumPlanName: row.is_premium_active ? row.premium_plan_name || "Premium Pro" : "",
      premiumExpiresAt: Number(row.premium_expires_at || 0),
    };
  });

  let nextCursor: string | null = null;
  if (hasMore && sliced.length > 0) {
    const last = sliced[sliced.length - 1];
    if (sort === "name") {
      nextCursor = encodeStudentCursor({
        s: "name",
        v: String(last.display_name || "").toLowerCase(),
        id: String(last.id),
      });
    } else if (sort === "newest") {
      nextCursor = encodeStudentCursor({
        s: "newest",
        v: Number(last.created_at || 0),
        id: String(last.id),
      });
    } else if (sort === "online_first") {
      nextCursor = encodeStudentCursor({
        s: "online_first",
        on: last.is_online_flag ? 1 : 0,
        v: Number(last.last_active || 0),
        id: String(last.id),
      });
    } else {
      nextCursor = encodeStudentCursor({
        s: "last_active",
        v: Number(last.last_active || 0),
        id: String(last.id),
      });
    }
  }

  return c.json({
    success: true,
    data: users,
    summary,
    nextCursor,
    hasMore,
    pagination: {
      page: legacyPage,
      pageSize,
      limit: pageSize,
      total: filteredTotal,
      totalPages,
      hasNext: hasMore,
      hasMore,
      hasPrevious: Boolean(cursorRaw) || legacyPage > 1,
      nextCursor,
    },
  });
});

// POST /api/admin/users/presence - Lightweight visible-IDs presence polling
adminUsersRoutes.post("/users/presence", requirePermission("manage_users"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const rawIds = Array.isArray((body as any)?.ids) ? (body as any).ids : [];
  const uniqueIds: string[] = Array.from(
    new Set(rawIds.map((id: any) => String(id || "").trim()).filter(Boolean))
  );
  if (uniqueIds.length > 100) {
    return adminError(c, 400, "PRESENCE_LIMIT_EXCEEDED", "At most 100 visible IDs can be polled per request");
  }

  const db = c.env.DB;
  const now = Date.now();
  const caps = await getAdminUsersSchemaCaps(db);
  const onlineIds: string[] = [];

  if (caps.hasPresenceTable && uniqueIds.length > 0) {
    for (let i = 0; i < uniqueIds.length; i += 50) {
      const chunk = uniqueIds.slice(i, i + 50);
      const placeholders = chunk.map(() => "?").join(", ");
      const res = await db
        .prepare(
          `SELECT DISTINCT user_id
           FROM user_presence_sessions
           WHERE expires_at > ? AND user_id IN (${placeholders})`
        )
        .bind(now, ...chunk)
        .all<{ user_id: string }>();
      for (const row of res.results || []) {
        if (row?.user_id) onlineIds.push(row.user_id);
      }
    }
  }

  const summary = await computeDirectorySummary(db, caps, now);
  c.header("Cache-Control", "private, max-age=10");
  return c.json({
    success: true,
    data: {
      onlineIds,
      summary,
      serverNow: now,
    },
  });
});

// Register server-authoritative Bulk Engine routes BEFORE /users/:id wildcard
registerAdminUsersBulkRoutes(adminUsersRoutes);

// Legacy bulk-status alias retained cleanly for older scripts/tests
adminUsersRoutes.post("/users/bulk-status", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const rawIds = Array.isArray((body as any).ids)
    ? (body as any).ids
    : Array.isArray((body as any).userIds)
      ? (body as any).userIds
      : [];
  const disabled = Boolean((body as any).disabled);
  const reason = typeof (body as any).reason === "string" ? (body as any).reason.trim().slice(0, 240) : "";

  const cleanIds = Array.from(new Set(rawIds.map((id: any) => String(id || "").trim()).filter(Boolean))).slice(0, 100);
  if (cleanIds.length === 0) {
    return adminError(c, 400, "USER_IDS_REQUIRED", "Provide at least one student userId");
  }

  const db = c.env.DB;
  const caps = await getAdminUsersSchemaCaps(db);
  const placeholders = cleanIds.map(() => "?").join(",");
  const existing = await db
    .prepare(`SELECT id, email FROM users WHERE id IN (${placeholders})`)
    .bind(...cleanIds)
    .all<{ id: string; email: string }>();
  const validRows = existing.results || [];
  if (validRows.length === 0) {
    return adminError(c, 404, "NO_USERS_FOUND", "No matching student accounts found");
  }

  if (disabled) {
    for (const row of validRows) {
      if (row.id === user?.uid || (user?.email && row.email && row.email.toLowerCase() === user.email.toLowerCase())) {
        return adminError(c, 409, "CANNOT_DISABLE_SELF", "Cannot suspend your own administrator account");
      }
      if (row.email && (await isUserAdmin(db, row.email, c.env))) {
        return adminError(c, 409, "CANNOT_DISABLE_ADMIN", `Cannot suspend protected admin account '${row.email}'`);
      }
    }
  }

  const statements: D1PreparedStatement[] = [];
  for (const row of validRows) {
    if (caps.hasSuspensionReason) {
      statements.push(
        db.prepare("UPDATE users SET disabled = ?, suspension_reason = ? WHERE id = ?").bind(
          disabled ? 1 : 0,
          disabled ? reason : "",
          row.id
        )
      );
    } else {
      statements.push(db.prepare("UPDATE users SET disabled = ? WHERE id = ?").bind(disabled ? 1 : 0, row.id));
    }
    if (disabled && caps.hasPresenceTable) {
      statements.push(db.prepare("DELETE FROM user_presence_sessions WHERE user_id = ?").bind(row.id));
    }
  }
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: disabled ? "USER_BULK_SUSPENDED" : "USER_BULK_ENABLED",
    description: `${disabled ? "Suspended" : "Enabled"} ${validRows.length} student(s)` + (reason ? ` (${reason})` : ""),
    targetType: "user_batch",
    targetId: validRows.map((r) => r.id).join(",").slice(0, 128),
    metadata: { count: validRows.length, disabled, ...(reason ? { reason } : {}) },
  });
  statements.push(auditStmt);
  await runBatch(db, statements);

  return c.json({
    success: true,
    data: { updatedCount: validRows.length, disabled },
  });
});

// GET /api/admin/users/:id - Student 360 Detail (maskedPhone ONLY, never raw phone)
adminUsersRoutes.get("/users/:id", requirePermission("manage_users"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  const caps = await getAdminUsersSchemaCaps(db);
  const userId = await resolveTargetUserId(db, String(c.req.param("id") || ""), caps);
  if (!userId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "User ID is required");
  }

  const selectCols = [
    "u.id",
    caps.hasEveId ? "u.eve_id" : "'' AS eve_id",
    "u.email",
    "u.display_name",
    "u.dob",
    "u.category",
    caps.hasPwd ? "u.pwd" : "NULL AS pwd",
    caps.hasUsername ? "u.username" : "'' AS username",
    caps.hasTelegramUsername ? "u.telegram_username" : "'' AS telegram_username",
    caps.hasPhone ? "u.phone" : "'' AS phone",
    caps.hasBio ? "u.bio" : "'' AS bio",
    caps.hasPhotoUrl ? "u.photo_url" : "'' AS photo_url",
    caps.hasAppVersion ? "u.app_version" : "'' AS app_version",
    caps.hasAdminNote ? "u.admin_note" : "'' AS admin_note",
    caps.hasSuspensionReason ? "u.suspension_reason" : "'' AS suspension_reason",
    "u.fcm_token",
    caps.hasFcmMeta ? "u.fcm_token_updated_at" : "0 AS fcm_token_updated_at",
    caps.hasFcmMeta ? "u.fcm_last_accepted_at" : "0 AS fcm_last_accepted_at",
    caps.hasFcmMeta ? "u.fcm_last_error" : "'' AS fcm_last_error",
    caps.hasFcmMeta ? "u.fcm_token_invalid" : "0 AS fcm_token_invalid",
    "u.created_at",
    "u.last_active",
    "COALESCE(u.disabled, 0) AS disabled",
  ].join(", ");

  const user = await db
    .prepare(`SELECT ${selectCols} FROM users u WHERE u.id = ?`)
    .bind(userId)
    .first<any>();

  if (!user) {
    return adminError(c, 404, "USER_NOT_FOUND", "Student account not found");
  }

  const [
    presenceRow,
    entitlement,
    attemptsRes,
    locksRes,
    resetsRes,
    bonusRes,
    eventsRes,
  ] = await Promise.all([
    caps.hasPresenceTable
      ? db
          .prepare("SELECT 1 AS ok FROM user_presence_sessions WHERE user_id = ? AND expires_at > ? LIMIT 1")
          .bind(userId, now)
          .first<{ ok: number }>()
      : Promise.resolve(null),
    caps.hasPremiumTable
      ? db
          .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
          .bind(userId)
          .first<PremiumEntitlementRow>()
      : Promise.resolve(null),
    caps.hasAttemptsTable
      ? db
          .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC LIMIT 100")
          .bind(userId)
          .all<any>()
      : Promise.resolve({ results: [] as any[] }),
    caps.hasAttemptLocksTable
      ? db.prepare("SELECT * FROM attempt_locks WHERE user_id = ?").bind(userId).all<any>()
      : Promise.resolve({ results: [] as any[] }),
    caps.hasAttemptResetsTable
      ? db
          .prepare("SELECT exam_id, MAX(reset_at) AS last_reset FROM attempt_lock_resets WHERE user_id = ? GROUP BY exam_id")
          .bind(userId)
          .all<{ exam_id: string; last_reset: number }>()
      : Promise.resolve({ results: [] as { exam_id: string; last_reset: number }[] }),
    caps.hasBonusAttemptsTable
      ? db
          .prepare(
            "SELECT exam_id, delta, consumed_count, created_at FROM user_bonus_attempts WHERE user_id = ? AND reversed_at IS NULL"
          )
          .bind(userId)
          .all<{ exam_id: string; delta: number; consumed_count: number; created_at: number }>()
      : Promise.resolve({ results: [] as { exam_id: string; delta: number; consumed_count: number; created_at: number }[] }),
    caps.hasPremiumEventsTable
      ? db
          .prepare(
            `SELECT id, action, plan_name, duration_days, is_lifetime, previous_expires_at, new_expires_at,
                    batch_id, actor_email, reason, created_at
             FROM premium_entitlement_events
             WHERE user_id = ?
             ORDER BY created_at DESC
             LIMIT 30`
          )
          .bind(userId)
          .all<any>()
      : Promise.resolve({ results: [] as any[] }),
  ]);

  const attempts = attemptsRes.results || [];
  const totalAttempts = attempts.length;
  const countedAttempts = attempts.filter((a: any) => a.counted !== 0);
  const completedCount = countedAttempts.length;
  const avgScore =
    completedCount > 0
      ? Math.round((countedAttempts.reduce((acc: number, a: any) => acc + (a.score || 0), 0) / completedCount) * 100) / 100
      : 0;

  // Per-exam attempts used summary
  const resetMap = new Map<string, number>();
  let globalResetAt = 0;
  for (const r of resetsRes.results || []) {
    const eid = String(r.exam_id || "");
    const ts = Number(r.last_reset || 0);
    if (!eid) globalResetAt = Math.max(globalResetAt, ts);
    else resetMap.set(eid, ts);
  }
  const locksByExam = new Set((locksRes.results || []).map((l: any) => String(l.exam_id || "")));
  const examBuckets = new Map<
    string,
    { examId: string; examName: string; totalUsed: number; usedSinceReset: number; locked: boolean; bonusRemaining: number }
  >();
  for (const att of attempts) {
    const eid = String(att.exam_id || "");
    if (!eid) continue;
    let bucket = examBuckets.get(eid);
    if (!bucket) {
      bucket = {
        examId: eid,
        examName: String(att.exam_name || eid),
        totalUsed: 0,
        usedSinceReset: 0,
        locked: locksByExam.has(eid),
        bonusRemaining: 0,
      };
      examBuckets.set(eid, bucket);
    }
    bucket.totalUsed++;
    const effectiveReset = Math.max(globalResetAt, resetMap.get(eid) || 0);
    if (effectiveReset === 0 || Number(att.timestamp || 0) > effectiveReset) {
      bucket.usedSinceReset++;
    }
  }
  for (const b of bonusRes.results || []) {
    const rem = Math.max(0, Number(b.delta || 0) - Number(b.consumed_count || 0));
    if (rem <= 0) continue;
    if (b.exam_id && examBuckets.has(b.exam_id)) {
      examBuckets.get(b.exam_id)!.bonusRemaining += rem;
    }
  }
  const attemptsUsedByExam = Array.from(examBuckets.values()).slice(0, 25);

  const entitlementHistory = (eventsRes.results || []).map((ev: any) => ({
    id: ev.id,
    action: ev.action || "grant",
    planName: ev.plan_name || "",
    durationDays: Number(ev.duration_days || 0),
    isLifetime: Boolean(ev.is_lifetime),
    previousExpiresAt: Number(ev.previous_expires_at || 0),
    newExpiresAt: Number(ev.new_expires_at || 0),
    batchId: ev.batch_id || null,
    actorEmail: ev.actor_email || "",
    reason: ev.reason || "",
    createdAt: Number(ev.created_at || 0),
  }));
  if (entitlementHistory.length === 0 && entitlement) {
    entitlementHistory.push({
      id: `legacy_${userId}`,
      action: entitlement.status === "REVOKED" ? "revoke" : "grant",
      planName: entitlement.plan_name || "Premium Pro",
      durationDays: 0,
      isLifetime: Boolean(entitlement.is_lifetime),
      previousExpiresAt: 0,
      newExpiresAt: Number(entitlement.expires_at || 0),
      batchId: null,
      actorEmail: entitlement.payment_provider_id || entitlement.source || "",
      reason: entitlement.source || "",
      createdAt: Number(entitlement.activated_at || entitlement.created_at || 0),
    });
  }

  const isPremium = Boolean(
    entitlement &&
      entitlement.status === "ACTIVE" &&
      (entitlement.is_lifetime === 1 || !entitlement.expires_at || entitlement.expires_at > now)
  );
  const masked = maskPhoneNumber(user.phone);
  const hasFcmToken = Boolean(user.fcm_token && String(user.fcm_token).trim().length > 0);

  return c.json({
    success: true,
    data: {
      id: user.id,
      eveId: user.eve_id || "",
      email: user.email || "",
      displayName: user.display_name || "Student",
      dob: user.dob || "",
      category: normalizeCategory(user.category),
      pwd: dbPwdToApi(user.pwd),
      username: user.telegram_username || user.username || "",
      maskedPhone: masked.maskedPhone,
      hasPhone: masked.hasPhone,
      bio: user.bio || "",
      photoUrl: user.photo_url || "",
      appVersion: user.app_version || "",
      adminNote: user.admin_note || "",
      suspensionReason: user.suspension_reason || "",
      createdAt: Number(user.created_at || 0),
      lastActive: Number(user.last_active || 0),
      isOnline: Boolean(presenceRow),
      disabled: Boolean(user.disabled),
      fcmTokenStatus: {
        tokenRegistered: hasFcmToken,
        tokenUpdatedAt: Number(user.fcm_token_updated_at || 0),
        lastFcmAcceptedAt: Number(user.fcm_last_accepted_at || 0),
        tokenInvalid: Boolean(user.fcm_token_invalid),
        lastPushError: user.fcm_last_error || "",
      },
      isPremium,
      entitlement: entitlement || null,
      entitlementHistory,
      attemptsUsedByExam,
      stats: {
        totalAttempts,
        completedCount,
        avgScore,
        lockedCount: (locksRes.results || []).length,
      },
      attempts: attempts.slice(0, 50),
    },
  });
});

// POST /api/admin/users/:id/reveal-phone - Audit-logged phone reveal
adminUsersRoutes.post("/users/:id/reveal-phone", requirePermission("manage_users"), async (c) => {
  const adminUser = c.get("user");
  const userId = decodeURIComponent(String(c.req.param("id") || ""));
  const db = c.env.DB;
  const caps = await getAdminUsersSchemaCaps(db);

  const row = caps.hasPhone
    ? await db.prepare("SELECT id, phone FROM users WHERE id = ?").bind(userId).first<{ id: string; phone?: string }>()
    : await db.prepare("SELECT id FROM users WHERE id = ?").bind(userId).first<{ id: string }>();
  if (!row) {
    return adminError(c, 404, "USER_NOT_FOUND", "Student account not found");
  }

  const rawPhone = String((row as any).phone || "").trim();
  const { stmt: auditStmt } = prepareAdminAuditLog(db, adminUser, {
    actionType: "USER_PHONE_REVEALED",
    description: `Revealed full phone number for student '${userId}'`,
    targetType: "user",
    targetId: userId,
    metadata: { source: "student_detail_360", hasPhone: Boolean(rawPhone) },
  });
  await runBatch(db, [auditStmt]);

  return c.json({
    success: true,
    data: {
      userId,
      phone: rawPhone,
      hasPhone: Boolean(rawPhone),
    },
  });
});

// PUT /api/admin/users/:id/admin-meta - Update category, PwD flag & Admin Private Note (<= 300 chars)
adminUsersRoutes.put("/users/:id/admin-meta", requirePermission("manage_users"), async (c) => {
  const adminUser = c.get("user");
  const userId = decodeURIComponent(String(c.req.param("id") || ""));
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_BODY", "A JSON object is required");
  }

  const db = c.env.DB;
  const caps = await getAdminUsersSchemaCaps(db);
  const existing = await db.prepare("SELECT id, category FROM users WHERE id = ?").bind(userId).first<any>();
  if (!existing) {
    return adminError(c, 404, "USER_NOT_FOUND", "Student account not found");
  }

  const setClauses: string[] = [];
  const bindings: any[] = [];
  let updatedCategory: string | undefined;
  let updatedPwd: boolean | null | undefined;
  let updatedNote: string | undefined;

  if (Object.hasOwn(body, "category")) {
    if (typeof (body as any).category !== "string" || (body as any).category.length > 100) {
      return adminError(c, 400, "INVALID_CATEGORY", "category must be text of at most 100 characters");
    }
    updatedCategory = normalizeCategory((body as any).category);
    setClauses.push("category = ?");
    bindings.push(updatedCategory);
  }

  if (Object.hasOwn(body, "pwd")) {
    const pwdParsed = parseNullablePwdInput((body as any).pwd);
    if (!pwdParsed.valid) {
      return adminError(c, 400, "INVALID_PWD", pwdParsed.error);
    }
    updatedPwd = dbPwdToApi(pwdParsed.value);
    if (caps.hasPwd) {
      setClauses.push("pwd = ?");
      bindings.push(pwdParsed.value);
    }
  }

  if (Object.hasOwn(body, "adminNote")) {
    const rawNote = (body as any).adminNote;
    if (rawNote !== null && typeof rawNote !== "string") {
      return adminError(c, 400, "INVALID_ADMIN_NOTE", "adminNote must be a string");
    }
    const cleanNote = String(rawNote || "").trim();
    if (cleanNote.length > 300) {
      return adminError(c, 400, "ADMIN_NOTE_TOO_LONG", "adminNote cannot exceed 300 characters");
    }
    updatedNote = cleanNote;
    if (caps.hasAdminNote) {
      setClauses.push("admin_note = ?");
      bindings.push(cleanNote);
    }
  }

  if (setClauses.length === 0) {
    return adminError(c, 400, "NO_FIELDS_PROVIDED", "Provide category, pwd, or adminNote to update");
  }

  bindings.push(userId);
  const updateStmt = db.prepare(`UPDATE users SET ${setClauses.join(", ")} WHERE id = ?`).bind(...bindings);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, adminUser, {
    actionType: "USER_ADMIN_META_UPDATED",
    description: `Updated admin metadata for student '${userId}'`,
    targetType: "user",
    targetId: userId,
    metadata: {
      ...(updatedCategory !== undefined ? { category: updatedCategory } : {}),
      ...(updatedPwd !== undefined ? { pwd: updatedPwd } : {}),
      ...(updatedNote !== undefined ? { adminNoteUpdated: true, adminNoteLength: updatedNote.length } : {}),
    },
  });
  await runBatch(db, [updateStmt, auditStmt]);

  return c.json({
    success: true,
    data: {
      userId,
      ...(updatedCategory !== undefined ? { category: updatedCategory } : {}),
      ...(updatedPwd !== undefined ? { pwd: updatedPwd } : {}),
      ...(updatedNote !== undefined ? { adminNote: updatedNote } : {}),
    },
  });
});

// POST /api/admin/users/:id/status - Enable / Suspend user account (with reason & optional notification)
adminUsersRoutes.post("/users/:id/status", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const caps = await getAdminUsersSchemaCaps(db);
  const userId = await resolveTargetUserId(db, String(c.req.param("id") || ""), caps);
  let body: any;
  try {
    body = await c.req.json();
  } catch {
    return adminError(c, 400, "INVALID_JSON", "Invalid JSON body");
  }
  if (!body || typeof body !== "object" || Array.isArray(body) || typeof body.disabled !== "boolean") {
    return adminError(c, 400, "INVALID_DISABLED_FLAG", "disabled must be a boolean");
  }
  const disabled = body.disabled;
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 240) : "";

  const targetUser = await db.prepare("SELECT id, email FROM users WHERE id = ?").bind(userId).first<{ id: string; email: string }>();
  if (!targetUser) {
    return adminError(c, 404, "USER_NOT_FOUND", "User not found");
  }

  if (disabled) {
    const actingUid = user?.uid || "";
    const actingEmail = (user?.email || "").trim().toLowerCase();
    const targetEmail = (targetUser.email || "").trim().toLowerCase();
    if (userId === actingUid || (actingEmail && targetEmail && actingEmail === targetEmail)) {
      return adminError(c, 409, "CANNOT_DISABLE_SELF", "Cannot disable your own administrator account");
    }
    if (targetEmail && (await isUserAdmin(db, targetEmail, c.env))) {
      return adminError(c, 409, "CANNOT_DISABLE_ADMIN", "Cannot disable an administrator account");
    }
  }

  const statusStmt = caps.hasSuspensionReason
    ? db
        .prepare("UPDATE users SET disabled = ?, suspension_reason = ? WHERE id = ?")
        .bind(disabled ? 1 : 0, disabled ? reason : "", userId)
    : db.prepare("UPDATE users SET disabled = ? WHERE id = ?").bind(disabled ? 1 : 0, userId);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: disabled ? "USER_SUSPENDED" : "USER_ENABLED",
    description: `${disabled ? "Suspended" : "Enabled"} user '${targetUser.email || userId}'` + (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: userId,
    metadata: { targetEmail: targetUser.email, ...(reason ? { reason } : {}) },
  });

  const batchStmts: D1PreparedStatement[] = [statusStmt, auditStmt];
  if (disabled && caps.hasPresenceTable) {
    batchStmts.push(db.prepare("DELETE FROM user_presence_sessions WHERE user_id = ?").bind(userId));
  }

  const notify = (body as any).notify === true;
  const notifyTitle =
    typeof (body as any).notifyTitle === "string" && (body as any).notifyTitle.trim()
      ? (body as any).notifyTitle.trim().slice(0, 100)
      : disabled
        ? "Account Suspended"
        : "Account Re-enabled";
  const notifyMessage =
    typeof (body as any).notifyMessage === "string" && (body as any).notifyMessage.trim()
      ? (body as any).notifyMessage.trim().slice(0, 300)
      : disabled
        ? reason
          ? `Your account was suspended: ${reason}`
          : "Your account was suspended by an administrator."
        : "Your account has been re-enabled. Welcome back!";

  if (notify && caps.hasStudentNotificationsTable) {
    batchStmts.push(
      db
        .prepare(
          `INSERT INTO student_notifications (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
           VALUES (?, ?, ?, ?, ?, NULL, ?, 0, ?)`
        )
        .bind(
          crypto.randomUUID(),
          userId,
          notifyTitle,
          notifyMessage,
          disabled ? "suspend" : "enable",
          JSON.stringify({ action: disabled ? "suspend" : "enable" }),
          Date.now()
        )
    );
  }

  await runBatch(db, batchStmts);

  if (notify && !disabled) {
    await dispatchUserNotificationPush(c.env, db, {
      userIds: [userId],
      title: notifyTitle,
      body: notifyMessage,
      data: { type: "account_enabled", userId },
    }).catch(() => null);
  }

  return c.json({
    success: true,
    data: {
      id: userId,
      disabled,
      ...(disabled && reason ? { suspensionReason: reason } : {}),
    },
  });
});

// GET /api/admin/users/:id/audit-actions - Action logs related to a single student
adminUsersRoutes.get("/users/:id/audit-actions", requirePermission("manage_users"), async (c) => {
  const userId = decodeURIComponent(String(c.req.param("id") || ""));
  const limitParam = parseInt(c.req.query("limit") || "50", 10);
  const limit = Math.max(1, Math.min(isNaN(limitParam) ? 50 : limitParam, 100));
  const db = c.env.DB;

  const targetUser = await db.prepare("SELECT email FROM users WHERE id = ?").bind(userId).first<{ email: string }>();
  const targetEmail = targetUser?.email || "";

  let query = "SELECT * FROM admin_audit_log WHERE target_id = ?";
  const bindings: any[] = [userId];
  if (targetEmail) {
    query += " OR description LIKE ? ESCAPE '!'";
    const escapedEmail = targetEmail.replace(/[!%_]/g, "!$&");
    bindings.push(`%${escapedEmail}%`);
  }
  query += " ORDER BY timestamp DESC LIMIT ?";
  bindings.push(limit);

  const { results } = await db.prepare(query).bind(...bindings).all<any>();
  const data = (results || []).map((row) => ({
    id: row.id,
    actionType: row.action_type,
    description: row.description,
    adminEmail: row.admin_email,
    timestamp: row.timestamp,
    targetType: row.target_type || null,
    targetId: row.target_id || null,
  }));

  return c.json({ success: true, data });
});

// GET /api/admin/users/:id/attempts - Detailed attempt history for a single student
adminUsersRoutes.get("/users/:id/attempts", requirePermission("manage_users"), async (c) => {
  const userId = decodeURIComponent(String(c.req.param("id") || ""));
  const db = c.env.DB;
  const { results } = await db
    .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC LIMIT 100")
    .bind(userId)
    .all<any>();
  return c.json({ success: true, data: results || [] });
});

// POST /api/admin/users/:id/reset-attempt-lock - Unlock attempts and/or grant +1..+20 bonus attempts
adminUsersRoutes.post("/users/:id/reset-attempt-lock", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const userId = decodeURIComponent(String(c.req.param("id") || ""));
  const body = await c.req.json().catch(() => ({}));
  const examId = typeof (body as any)?.examId === "string" ? (body as any).examId.trim() : "";
  if (examId.length > 160) {
    return adminError(c, 400, "INVALID_EXAM_ID", "Invalid examId");
  }
  let bonusCount = 0;
  if ((body as any)?.bonusAttempts !== undefined && (body as any)?.bonusAttempts !== null) {
    const parsedBonus = Number((body as any).bonusAttempts);
    if (!Number.isInteger(parsedBonus) || parsedBonus < 0 || parsedBonus > 20) {
      return adminError(c, 400, "INVALID_BONUS_COUNT", "bonusAttempts must be an integer between 0 and 20");
    }
    bonusCount = parsedBonus;
  }

  const db = c.env.DB;
  const caps = await getAdminUsersSchemaCaps(db);
  const targetUser = await db
    .prepare("SELECT id, email, display_name FROM users WHERE id = ?")
    .bind(userId)
    .first<{ id: string; email: string; display_name: string }>();
  if (!targetUser) {
    return adminError(c, 404, "USER_NOT_FOUND", "Student account not found");
  }

  const now = Date.now();
  const lockStmt = examId
    ? db.prepare("DELETE FROM attempt_locks WHERE user_id = ? AND exam_id = ?").bind(userId, examId)
    : db.prepare("DELETE FROM attempt_locks WHERE user_id = ?").bind(userId);
  const sessionStmt = examId
    ? db.prepare("DELETE FROM attempt_sessions WHERE user_id = ? AND (exam_key = ? OR id = ?)").bind(userId, examId, `${userId}_${examId}`)
    : db.prepare("DELETE FROM attempt_sessions WHERE user_id = ?").bind(userId);

  const statements: D1PreparedStatement[] = [lockStmt, sessionStmt];
  if (caps.hasAttemptResetsTable && bonusCount === 0) {
    statements.push(
      db
        .prepare("INSERT INTO attempt_lock_resets (id, user_id, exam_id, reset_at, reset_by) VALUES (?, ?, ?, ?, ?)")
        .bind(crypto.randomUUID(), userId, examId, now, user?.email || "admin")
    );
  }
  if (bonusCount > 0 && caps.hasBonusAttemptsTable) {
    statements.push(
      db
        .prepare(
          `INSERT INTO user_bonus_attempts (id, user_id, exam_id, delta, consumed_count, batch_id, reversed_at, created_at, created_by, reason)
           VALUES (?, ?, ?, ?, 0, NULL, NULL, ?, ?, ?)`
        )
        .bind(
          crypto.randomUUID(),
          userId,
          examId,
          bonusCount,
          now,
          user?.email || "admin",
          `Single grant +${bonusCount} attempts`
        )
    );
  }

  const notify = (body as any)?.notify === true;
  const notifyTitle =
    typeof (body as any)?.notifyTitle === "string" && (body as any).notifyTitle.trim()
      ? (body as any).notifyTitle.trim().slice(0, 100)
      : bonusCount > 0
        ? "Bonus Attempts Added"
        : "Attempts Unlocked";
  const notifyMessage =
    typeof (body as any)?.notifyMessage === "string" && (body as any).notifyMessage.trim()
      ? (body as any).notifyMessage.trim().slice(0, 300)
      : bonusCount > 0
        ? `You received +${bonusCount} bonus test attempt(s).`
        : examId
          ? "Your attempt lock has been reset for this test."
          : "Your test attempt locks have been reset.";

  if (notify && caps.hasStudentNotificationsTable) {
    statements.push(
      db
        .prepare(
          `INSERT INTO student_notifications (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
           VALUES (?, ?, ?, ?, 'grant_attempts', NULL, ?, 0, ?)`
        )
        .bind(
          crypto.randomUUID(),
          userId,
          notifyTitle,
          notifyMessage,
          JSON.stringify({ examId: examId || "ALL", bonusAttempts: bonusCount }),
          now
        )
    );
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: bonusCount > 0 ? "USER_BONUS_ATTEMPTS_GRANTED" : "USER_ATTEMPT_LOCK_RESET",
    description:
      bonusCount > 0
        ? `Granted +${bonusCount} bonus attempt(s) for user '${userId}'${examId ? ` on '${examId}'` : ""}`
        : examId
          ? `Reset attempt lock for user '${userId}' on exam '${examId}'`
          : `Reset all attempt locks for user '${userId}'`,
    targetType: "user",
    targetId: userId,
    metadata: { examId: examId || "ALL", targetEmail: targetUser.email, bonusAttempts: bonusCount },
  });
  statements.push(auditStmt);

  const results = await runBatch(db, statements);
  const clearedLocks = Number(results[0]?.meta?.changes || 0);
  const clearedSessions = Number(results[1]?.meta?.changes || 0);

  if (notify) {
    try {
      await dispatchUserNotificationPush(c.env, db, {
        userIds: [userId],
        title: notifyTitle,
        body: notifyMessage,
        data: { type: "grant_attempts", userId },
      });
    } catch {}
  }

  return c.json({
    success: true,
    data: {
      userId,
      examId: examId || null,
      clearedLocks,
      clearedSessions,
      bonusAttempts: bonusCount,
      resetAt: now,
    },
  });
});

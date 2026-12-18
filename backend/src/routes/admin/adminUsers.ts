// ============================================================================
// Admin Student / User Management Routes
// ============================================================================

import { Hono } from "hono";
import { isUserAdmin } from "../../auth";
import { requirePermission } from "../../middleware/authMiddleware";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { AdminAppEnv, adminError } from "./common";

export const adminUsersRoutes = new Hono<AdminAppEnv>();

// GET /api/admin/users - Full-dataset search and bounded, deterministic pagination.
adminUsersRoutes.get("/users", requirePermission("manage_users"), async (c) => {
  const parsePositiveInt = (raw: string | undefined, fallback: number, maximum: number): number | null => {
    if (raw === undefined) return fallback;
    if (!/^[1-9][0-9]*$/.test(raw) || raw.length > 7) return null;
    const value = Number(raw);
    return Number.isSafeInteger(value) && value <= maximum ? value : null;
  };
  const legacy = c.req.query("page") === undefined && c.req.query("pageSize") === undefined;
  const page = parsePositiveInt(c.req.query("page"), 1, 1000000);
  const pageSize = parsePositiveInt(c.req.query("pageSize"), legacy ? 200 : 50, 200);
  if (page === null || pageSize === null) {
    return adminError(c, 400, "INVALID_PAGINATION", "Invalid page or pageSize");
  }
  const raw = (c.req.query("q") || "").trim();
  if (raw.length > 160) {
    return adminError(c, 400, "SEARCH_TOO_LONG", "Search query too long");
  }
  const q = raw.toLowerCase().replace(/[!%_]/g, (ch) => "!" + ch);
  const qNoAt = q.startsWith("@") ? q.slice(1) : q;
  const filterParam = String(c.req.query("filter") || "all").trim().toLowerCase();
  const filter = ["all", "online", "premium", "banned", "suspended"].includes(filterParam)
    ? (filterParam === "suspended" ? "banned" : filterParam)
    : "all";
  const categoryParam = String(c.req.query("category") || "").trim();
  const sortParam = String(c.req.query("sort") || "last_active").trim().toLowerCase();
  const db = c.env.DB;
  const offset = (page - 1) * pageSize;
  const order =
    sortParam === "newest"
      ? " ORDER BY created_at DESC, last_active DESC, id ASC LIMIT ? OFFSET ?"
      : sortParam === "name"
        ? " ORDER BY LOWER(COALESCE(display_name, '')) ASC, last_active DESC, id ASC LIMIT ? OFFSET ?"
        : " ORDER BY last_active DESC, created_at DESC, id ASC LIMIT ? OFFSET ?";
  const now = Date.now();
  const onlineCutoff = now - 5 * 60 * 1000;

  try {
    let availableColumns = new Set<string>();
    try {
      const tableInfo = await db.prepare("PRAGMA table_info(users)").all<{ name: string }>();
      availableColumns = new Set(
        (tableInfo.results || []).map((col) => String(col?.name || "").trim().toLowerCase()).filter(Boolean)
      );
    } catch {
      availableColumns = new Set<string>();
    }

    let hasPremiumTable = false;
    try {
      const tbl = await db
        .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'premium_entitlements' LIMIT 1")
        .first();
      hasPremiumTable = Boolean(tbl);
    } catch {
      hasPremiumTable = false;
    }

    const hasTableInfo = availableColumns.size > 0;
    const hasDisabled = !hasTableInfo || availableColumns.has("disabled");
    const hasUsername = availableColumns.has("username");
    const hasTelegramUsername = availableColumns.has("telegram_username");
    const hasTelegramUserId = availableColumns.has("telegram_user_id");
    const hasPhone = availableColumns.has("phone");
    const hasBio = availableColumns.has("bio");
    const photoColumn = availableColumns.has("photo_url")
      ? "photo_url"
      : (availableColumns.has("avatar_url") ? "avatar_url" : null);

    const searchClauses = [
      "LOWER(COALESCE(users.email, '')) LIKE ? ESCAPE '!'",
      "LOWER(COALESCE(users.display_name, '')) LIKE ? ESCAPE '!'",
      "LOWER(COALESCE(users.eve_id, '')) LIKE ? ESCAPE '!'",
    ];
    const params: any[] = q ? [`%${q}%`, `%${q}%`, `%${q}%`] : [];
    if (q && hasUsername) {
      searchClauses.push("LOWER(COALESCE(users.username, '')) LIKE ? ESCAPE '!'");
      params.push(`%${qNoAt}%`);
    }
    if (q && hasTelegramUsername) {
      searchClauses.push("LOWER(COALESCE(users.telegram_username, '')) LIKE ? ESCAPE '!'");
      params.push(`%${qNoAt}%`);
    }
    if (q && hasPhone) {
      searchClauses.push("LOWER(COALESCE(users.phone, '')) LIKE ? ESCAPE '!'");
      params.push(`%${q}%`);
    }
    const whereClauses: string[] = [];
    if (q) {
      whereClauses.push(`(${searchClauses.join(" OR ")})`);
    }
    const filterParams: any[] = [];
    const activePremiumSubquery = hasPremiumTable
      ? `EXISTS (SELECT 1 FROM premium_entitlements pe WHERE pe.user_id = users.id AND pe.status = 'ACTIVE' AND (pe.is_lifetime = 1 OR pe.expires_at IS NULL OR pe.expires_at > ${now}))`
      : "0";
    if (filter === "online") {
      whereClauses.push("users.last_active >= ?");
      filterParams.push(onlineCutoff);
    } else if (filter === "banned" && hasDisabled) {
      whereClauses.push("COALESCE(users.disabled, 0) = 1");
    } else if (filter === "premium") {
      if (hasPremiumTable) {
        whereClauses.push(activePremiumSubquery);
      } else {
        whereClauses.push("1 = 0");
      }
    }
    if (categoryParam && categoryParam.toLowerCase() !== "all") {
      whereClauses.push("LOWER(COALESCE(users.category, 'General')) = LOWER(?)");
      filterParams.push(categoryParam);
    }

    const searchWhere = q ? ` WHERE ${searchClauses.join(" OR ")}` : "";
    const where = whereClauses.length ? ` WHERE ${whereClauses.join(" AND ")}` : "";
    const fullParams = [...params, ...filterParams];

    const totalRow = await db.prepare("SELECT COUNT(*) AS total FROM users" + where).bind(...fullParams).first<{ total: number }>();
    const total = Number(totalRow?.total ?? 0);
    if (!Number.isSafeInteger(total) || total < 0) throw new Error("Invalid user count");

    const fetchSummary = async () => {
      try {
        const allUsersRow = await db.prepare("SELECT COUNT(*) AS c FROM users" + searchWhere).bind(...params).first<{ c: number }>();
        const onlineRow = await db
          .prepare(
            "SELECT COUNT(*) AS c FROM users" + (searchWhere ? `${searchWhere} AND users.last_active >= ?` : " WHERE users.last_active >= ?")
          )
          .bind(...params, onlineCutoff)
          .first<{ c: number }>();
        const bannedRow = hasDisabled
          ? await db
              .prepare(
                "SELECT COUNT(*) AS c FROM users" +
                  (searchWhere ? `${searchWhere} AND COALESCE(users.disabled, 0) = 1` : " WHERE COALESCE(users.disabled, 0) = 1")
              )
              .bind(...params)
              .first<{ c: number }>()
          : { c: 0 };
        const premiumRow = hasPremiumTable
          ? await db
              .prepare(
                "SELECT COUNT(*) AS c FROM users" +
                  (searchWhere ? `${searchWhere} AND ${activePremiumSubquery}` : ` WHERE ${activePremiumSubquery}`)
              )
              .bind(...params)
              .first<{ c: number }>()
          : { c: 0 };
        return {
          total: Number(allUsersRow?.c ?? 0),
          online: Number(onlineRow?.c ?? 0),
          banned: Number(bannedRow?.c ?? 0),
          premium: Number(premiumRow?.c ?? 0),
        };
      } catch {
        return { total, online: 0, banned: 0, premium: 0 };
      }
    };

    const fetchPage = async (includeDisabled: boolean) => {
      const selectCols = [
        "users.id",
        "users.eve_id",
        "users.email",
        "users.display_name",
        "users.dob",
        "users.category",
        "users.created_at",
        "users.last_active",
      ];
      if (includeDisabled) selectCols.push("COALESCE(users.disabled, 0) AS disabled");
      if (hasUsername) selectCols.push("COALESCE(users.username, '') AS username");
      if (hasTelegramUsername) selectCols.push("COALESCE(users.telegram_username, '') AS telegram_username");
      if (hasTelegramUserId) selectCols.push("COALESCE(users.telegram_user_id, '') AS telegram_user_id");
      if (hasPhone) selectCols.push("COALESCE(users.phone, '') AS phone");
      if (hasBio) selectCols.push("COALESCE(users.bio, '') AS bio");
      if (photoColumn) selectCols.push(`COALESCE(users.${photoColumn}, '') AS photo_url`);
      selectCols.push(`(${activePremiumSubquery}) AS is_premium`);
      return db.prepare("SELECT " + selectCols.join(", ") + " FROM users" + where + order).bind(...fullParams, pageSize, offset).all<any>();
    };

    const [summary, pageResult] = await Promise.all([
      fetchSummary(),
      (async () => {
        try {
          return (await fetchPage(hasDisabled)).results || [];
        } catch (error: any) {
          if (!/no such column:\s*disabled/i.test(String(error?.message || error))) throw error;
          return (await fetchPage(false)).results || [];
        }
      })(),
    ]);

    const rows = pageResult;
    const includeProfileExtras = hasUsername || hasPhone || hasBio || photoColumn !== null;
    const users = rows.map((u) => {
      const lastAct = Number(u.last_active || 0);
      const item: Record<string, any> = {
        id: u.id,
        eveId: u.eve_id || null,
        email: u.email,
        displayName: u.display_name || "Student",
        dob: u.dob || "",
        category: u.category || "General",
        createdAt: u.created_at || 0,
        lastActive: lastAct,
        disabled: Boolean(u.disabled),
        isPremium: Boolean(u.is_premium),
        isOnline: lastAct >= onlineCutoff,
      };
      if (includeProfileExtras) {
        if (hasUsername || hasTelegramUsername) {
          item.username = hasTelegramUsername && u.telegram_username ? u.telegram_username : u.username || "";
        }
        if (hasTelegramUserId && u.telegram_user_id) item.telegramUserId = u.telegram_user_id;
        if (hasPhone) item.phone = u.phone || "";
        if (hasBio) item.bio = u.bio || "";
        item.photoUrl = photoColumn ? u.photo_url || "" : "";
      }
      return item;
    });
    const totalPages = Math.ceil(total / pageSize);
    return c.json({
      success: true,
      data: users,
      summary,
      pagination: {
        page,
        pageSize,
        total,
        totalPages,
        hasNext: page < totalPages,
        hasPrevious: page > 1 && totalPages > 0,
      },
    });
  } catch (error: any) {
    console.error("[admin/users] load failed:", error);
    return adminError(c, 500, "USERS_LOAD_FAILED", "Unable to load users");
  }
});

// GET /api/admin/users/:id - Fetch single student profile by UID or opaque publicId for admin inspection
adminUsersRoutes.get("/users/:id", requirePermission("manage_users"), async (c) => {
  const rawUserId = (c.req.param("id") || "").trim();
  if (!rawUserId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "User ID is required");
  }
  const db = c.env.DB;
  let userId = rawUserId;
  if (rawUserId.startsWith("pub_")) {
    try {
      const mapped = await db
        .prepare("SELECT user_id FROM leaderboard_public_ids WHERE public_id = ? LIMIT 1")
        .bind(rawUserId)
        .first<{ user_id?: string }>();
      if (mapped?.user_id) {
        userId = String(mapped.user_id).trim();
      }
    } catch {
      // Optional table fallback
    }
  }
  try {
    let availableColumns = new Set<string>();
    try {
      const tableInfo = await db.prepare("PRAGMA table_info(users)").all<{ name: string }>();
      availableColumns = new Set(
        (tableInfo.results || []).map((col) => String(col?.name || "").trim().toLowerCase()).filter(Boolean)
      );
    } catch {
      availableColumns = new Set<string>();
    }
    const hasTableInfo = availableColumns.size > 0;
    const hasDisabled = !hasTableInfo || availableColumns.has("disabled");
    const hasUsername = availableColumns.has("username");
    const hasTelegramUsername = availableColumns.has("telegram_username");
    const hasTelegramUserId = availableColumns.has("telegram_user_id");
    const hasPhone = availableColumns.has("phone");
    const hasBio = availableColumns.has("bio");
    const photoColumn = availableColumns.has("photo_url")
      ? "photo_url"
      : (availableColumns.has("avatar_url") ? "avatar_url" : null);

    const selectCols = [
      "id",
      "eve_id",
      "email",
      "display_name",
      "dob",
      "category",
      "created_at",
      "last_active",
    ];
    if (hasDisabled) selectCols.push("COALESCE(disabled, 0) AS disabled");
    if (hasUsername) selectCols.push("COALESCE(username, '') AS username");
    if (hasTelegramUsername) selectCols.push("COALESCE(telegram_username, '') AS telegram_username");
    if (hasTelegramUserId) selectCols.push("COALESCE(telegram_user_id, '') AS telegram_user_id");
    if (hasPhone) selectCols.push("COALESCE(phone, '') AS phone");
    if (hasBio) selectCols.push("COALESCE(bio, '') AS bio");
    if (photoColumn) selectCols.push(`COALESCE(${photoColumn}, '') AS photo_url`);

    const u = await db
      .prepare("SELECT " + selectCols.join(", ") + " FROM users WHERE id = ? LIMIT 1")
      .bind(userId)
      .first<any>();
    if (!u) {
      return adminError(c, 404, "USER_NOT_FOUND", "Student not found");
    }
    let premiumData: {
      isPremium: boolean;
      premiumStatus: string;
      premiumExpiresAt: number;
      premiumIsLifetime: boolean;
      premiumPlanName: string;
    } = {
      isPremium: false,
      premiumStatus: "NONE",
      premiumExpiresAt: 0,
      premiumIsLifetime: false,
      premiumPlanName: "",
    };
    try {
      const hasPremium = Boolean(
        await db
          .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'premium_entitlements' LIMIT 1")
          .first()
      );
      if (hasPremium) {
        const ent = await db
          .prepare("SELECT plan_name, expires_at, is_lifetime, status FROM premium_entitlements WHERE user_id = ? LIMIT 1")
          .bind(userId)
          .first<{ plan_name?: string; expires_at?: number | null; is_lifetime?: number; status?: string }>();
        if (ent) {
          const now = Date.now();
          const st = String(ent.status || "").toUpperCase();
          const exp = Number(ent.expires_at || 0);
          const life = Number(ent.is_lifetime || 0) === 1;
          const active = st === "ACTIVE" && (life || !ent.expires_at || exp > now);
          premiumData = {
            isPremium: active,
            premiumStatus: st === "REVOKED" ? "REVOKED" : active ? "ACTIVE" : "EXPIRED",
            premiumExpiresAt: exp,
            premiumIsLifetime: life,
            premiumPlanName: String(ent.plan_name || "Eve Premium"),
          };
        }
      }
    } catch {
      // Optional premium_entitlements lookup failure keeps NONE defaults.
    }

    return c.json({
      success: true,
      data: {
        id: u.id,
        eveId: u.eve_id || null,
        email: u.email,
        displayName: u.display_name || "Student",
        dob: u.dob || "",
        category: u.category || "General",
        createdAt: u.created_at || 0,
        lastActive: u.last_active || 0,
        disabled: Boolean(u.disabled),
        ...premiumData,
        username: hasTelegramUsername && u.telegram_username ? u.telegram_username : hasUsername ? u.username || "" : "",
        ...(hasTelegramUserId && u.telegram_user_id ? { telegramUserId: u.telegram_user_id } : {}),
        phone: hasPhone ? u.phone || "" : "",
        bio: hasBio ? u.bio || "" : "",
        photoUrl: photoColumn ? u.photo_url || "" : "",
      },
    });
  } catch (err: any) {
    console.error("[admin/users/:id] load failed:", err);
    return adminError(c, 500, "USER_PROFILE_LOAD_FAILED", "Unable to load student profile");
  }
});

// POST /api/admin/users/:id/status - Toggle user disabled/ban status
adminUsersRoutes.post("/users/:id/status", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  let body: unknown;
  try {
    body = await c.req.json();
  } catch {
    return adminError(c, 400, "INVALID_JSON", "Invalid JSON body");
  }
  if (
    !body ||
    typeof body !== "object" ||
    Array.isArray(body) ||
    typeof (body as Record<string, unknown>).disabled !== "boolean"
  ) {
    return adminError(c, 400, "INVALID_DISABLED_FLAG", "disabled must be a boolean");
  }
  const disabled = (body as { disabled: boolean }).disabled ? 1 : 0;
  const rawReason = (body as Record<string, unknown>).reason;
  const reason = typeof rawReason === "string" ? rawReason.trim().slice(0, 240) : "";
  const db = c.env.DB;

  const targetUser = await db
    .prepare("SELECT id, email FROM users WHERE id = ?")
    .bind(id)
    .first<{ id: string; email: string }>();

  if (!targetUser) {
    return adminError(c, 404, "USER_NOT_FOUND", "User not found");
  }

  if (disabled === 1) {
    const actingUid = user?.uid || "";
    const actingEmail = (user?.email || "").trim().toLowerCase();
    const targetEmail = (targetUser.email || "").trim().toLowerCase();

    if (id === actingUid || (actingEmail && targetEmail && actingEmail === targetEmail)) {
      return adminError(c, 409, "CANNOT_DISABLE_SELF", "Cannot disable your own administrator account");
    }

    if (targetEmail) {
      const isTargetAdmin = await isUserAdmin(db, targetEmail);
      if (isTargetAdmin) {
        return adminError(c, 409, "CANNOT_DISABLE_ADMIN", "Cannot disable an administrator account");
      }
    }
  }

  const updateStmt = db.prepare("UPDATE users SET disabled = ? WHERE id = ?").bind(disabled, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "USER_STATUS_TOGGLED",
    description: `${disabled ? "Suspended" : "Enabled"} student account '${id}'` + (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: id,
    metadata: { disabled: Boolean(disabled), ...(reason ? { reason } : {}), targetEmail: targetUser.email },
  });

  await runBatch(db, [updateStmt, auditStmt]);
  return c.json({ success: true, data: { id, disabled: Boolean(disabled), ...(reason ? { reason } : {}) } });
});

// GET /api/admin/users/:id/audit-actions - Recent admin audit log actions targeting this student
adminUsersRoutes.get("/users/:id/audit-actions", requirePermission("manage_users"), async (c) => {
  const userId = c.req.param("id");
  const db = c.env.DB;
  try {
    const { results } = await db
      .prepare(
        `SELECT id, action_type, description, admin_email, timestamp
         FROM admin_audit_log
         WHERE target_type = 'user' AND target_id = ?
         ORDER BY timestamp DESC
         LIMIT 25`
      )
      .bind(userId)
      .all<any>();
    const list = (results || []).map((row) => ({
      id: row.id,
      actionType: row.action_type,
      description: row.description,
      adminEmail: row.admin_email || "",
      timestamp: row.timestamp || 0,
    }));
    return c.json({ success: true, data: list });
  } catch (err) {
    console.error("[admin/users/:id/audit-actions] query failed:", err);
    return adminError(c, 500, "USER_AUDIT_ACTIONS_FAILED", "Unable to load student audit actions");
  }
});

// GET /api/admin/users/:id/attempts - Get user test attempts
adminUsersRoutes.get("/users/:id/attempts", requirePermission("manage_users"), async (c) => {
  const userId = c.req.param("id");
  const db = c.env.DB;
  try {
    const { results } = await db
      .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC LIMIT 50")
      .bind(userId)
      .all<any>();
    const attempts = (results || []).map((a) => ({
      id: a.id,
      userId: a.user_id,
      displayName: a.display_name,
      examId: a.exam_id,
      examName: a.exam_name,
      category: a.category,
      score: a.score,
      total: a.total,
      correct: a.correct,
      wrong: a.wrong,
      unattempted: a.unattempted,
      timestamp: a.timestamp,
    }));
    return c.json({ success: true, data: attempts });
  } catch (err: any) {
    console.error("[admin/users/:id/attempts] query failed:", err);
    return adminError(c, 500, "USER_ATTEMPTS_FAILED", "Unable to load user attempts");
  }
});

// POST /api/admin/users/bulk-status - Multi-select bulk enable/suspend students
adminUsersRoutes.post("/users/bulk-status", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  const rawIds: unknown = body && typeof body === "object" && !Array.isArray(body) ? (body as any).ids : null;
  const disabledFlag = body && typeof body === "object" && !Array.isArray(body) ? (body as any).disabled : null;

  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds).size !== rawIds.length ||
    typeof disabledFlag !== "boolean"
  ) {
    return adminError(c, 400, "INVALID_BULK_STATUS_INPUT", "Provide 1 to 100 unique user IDs and boolean disabled flag");
  }

  const ids = rawIds as string[];
  const disabled = disabledFlag ? 1 : 0;
  const db = c.env.DB;
  const jsonIds = JSON.stringify(ids);

  const { results: targetUsers } = await db
    .prepare("SELECT id, email FROM users WHERE id IN (SELECT value FROM json_each(?))")
    .bind(jsonIds)
    .all<{ id: string; email: string }>();

  if (!targetUsers || targetUsers.length === 0) {
    return adminError(c, 404, "USERS_NOT_FOUND", "No matching student accounts found");
  }

  if (disabled === 1) {
    const actingUid = user?.uid || "";
    const actingEmail = (user?.email || "").trim().toLowerCase();
    for (const target of targetUsers) {
      const targetEmail = (target.email || "").trim().toLowerCase();
      if (target.id === actingUid || (actingEmail && targetEmail && actingEmail === targetEmail)) {
        return adminError(c, 409, "CANNOT_DISABLE_SELF", "Cannot suspend your own administrator account");
      }
      if (targetEmail && (await isUserAdmin(db, targetEmail))) {
        return adminError(c, 409, "CANNOT_DISABLE_ADMIN", `Cannot suspend administrator account '${targetEmail}'`);
      }
    }
  }

  const foundIds = targetUsers.map((t) => t.id);
  const updateStmt = db
    .prepare("UPDATE users SET disabled = ? WHERE id IN (SELECT value FROM json_each(?))")
    .bind(disabled, JSON.stringify(foundIds));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "USER_BULK_STATUS_TOGGLED",
    description: `${disabled ? "Suspended" : "Enabled"} ${foundIds.length} student accounts`,
    targetType: "user",
    targetId: "batch",
    metadata: { disabled: Boolean(disabled), count: foundIds.length },
  });

  const results = await runBatch(db, [updateStmt, auditStmt]);
  const updatedCount = Number(results[0]?.meta?.changes || 0);
  return c.json({ success: true, data: { updatedCount, disabled: Boolean(disabled) } });
});

// POST /api/admin/users/:id/reset-attempt-lock - Clear attempt locks/sessions and reset limit window + audit
adminUsersRoutes.post("/users/:id/reset-attempt-lock", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const userId = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  const examId = typeof (body as any)?.examId === "string" ? (body as any).examId.trim() : "";
  if (examId.length > 160) {
    return adminError(c, 400, "INVALID_EXAM_ID", "Invalid examId");
  }

  const db = c.env.DB;
  const targetUser = await db
    .prepare("SELECT id, email, display_name FROM users WHERE id = ?")
    .bind(userId)
    .first<{ id: string; email: string; display_name: string }>();
  if (!targetUser) {
    return adminError(c, 404, "USER_NOT_FOUND", "Student account not found");
  }

  const now = Date.now();
  const hasResetsTable = Boolean(
    await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'attempt_lock_resets'")
      .bind()
      .first()
  );

  const lockStmt = examId
    ? db.prepare("DELETE FROM attempt_locks WHERE user_id = ? AND exam_id = ?").bind(userId, examId)
    : db.prepare("DELETE FROM attempt_locks WHERE user_id = ?").bind(userId);
  const sessionStmt = examId
    ? db.prepare("DELETE FROM attempt_sessions WHERE user_id = ? AND (exam_key = ? OR id = ?)").bind(userId, examId, `${userId}_${examId}`)
    : db.prepare("DELETE FROM attempt_sessions WHERE user_id = ?").bind(userId);

  const statements: D1PreparedStatement[] = [lockStmt, sessionStmt];
  if (hasResetsTable) {
    statements.push(
      db
        .prepare("INSERT INTO attempt_lock_resets (id, user_id, exam_id, reset_at, reset_by) VALUES (?, ?, ?, ?, ?)")
        .bind(crypto.randomUUID(), userId, examId, now, user?.email || "admin")
    );
  }
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "USER_ATTEMPT_LOCK_RESET",
    description: examId
      ? `Reset attempt lock for user '${userId}' on exam '${examId}'`
      : `Reset all attempt locks for user '${userId}'`,
    targetType: "user",
    targetId: userId,
    metadata: { examId: examId || "ALL", targetEmail: targetUser.email },
  });
  statements.push(auditStmt);

  const results = await runBatch(db, statements);
  const clearedLocks = Number(results[0]?.meta?.changes || 0);
  const clearedSessions = Number(results[1]?.meta?.changes || 0);

  return c.json({
    success: true,
    data: {
      userId,
      examId: examId || null,
      clearedLocks,
      clearedSessions,
      resetAt: now,
    },
  });
});

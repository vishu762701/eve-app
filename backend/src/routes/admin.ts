// ============================================================================
// Admin Dashboard & Analytics Routes
// ============================================================================

import { Hono } from "hono";
import { requireAdmin, requirePermission } from "../middleware/authMiddleware";
import { AuthUser, Env, ExamRow, PremiumConfigRow, PremiumEntitlementRow, PremiumOrderRow, QuestionRow } from "../types";
import { activateUserPremium, getPremiumConfig } from "./premium";
import { getGeminiApiKeys, getModelChain, classifyGeminiError } from "../ai/generator";
import { checkRateLimit } from "../middleware/rateLimiter";
import { isUserAdmin, HARDCODED_ADMIN_EMAILS, ALL_ADMIN_RIGHTS, AdminRight, isOwnerEmail, getAdminPermissions } from "../auth";
import { prepareAdminAuditLog, recordAdminAction, runBatch } from "../util/auditLog";
import { getMonthlyApiUsage, trackGeminiCall } from "../util/usageTracker";
import { validateReformatInput, reformatExplanationWithAi } from "../ai/explanationReformat";
import { normalizeAppConfigObject, readAppConfig, sanitizeTelegramAtUsername, VALID_AI_PROVIDERS } from "../util/appConfig";
import { getReadDb } from "../util/d1Session";
import { purgeEdgeCache } from "../util/edgeCache";
import { callTelegramBotApi } from "../services/telegramAdminAlerts";
import { AssetStorage } from "../storage";
import {
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractAvatarEmojiFromRequest,
  extractStorageAvatarKey,
  parseAvatarUploadPayload,
} from "../util/avatarMedia";

const EMAIL_REGEX = /^[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+$/;

export const adminRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

// All routes here strictly require admin authorization
adminRoutes.use("*", requireAdmin);

// GET /api/admin/me - Returns caller's owner flag, rights set and custom title
adminRoutes.get("/me", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const perms = await getAdminPermissions(db, user?.email);
  if (!perms) return c.json({ success: false, error: "Admin permissions could not be verified" }, 403);
  return c.json({
    success: true,
    data: {
      email: user?.email || "",
      isOwner: perms?.isOwner ?? false,
      rights: perms?.rights ?? [],
      customTitle: perms?.customTitle ?? null,
    },
  });
});

// GET /api/admin/dashboard - Single-call aggregated Admin Control Center summary
adminRoutes.get("/dashboard", async (c) => {
  const startedAt = Date.now();
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const perms = await getAdminPermissions(db, user?.email);
  if (!perms) return c.json({ success: false, error: "Admin permissions could not be verified" }, 403);

  const rightSet = new Set<string>(perms.rights || []);
  const hasRight = (right: string) => perms.isOwner || rightSet.has(right);

  const canManageUsers = hasRight("manage_users");
  const canViewAnalytics = hasRight("view_analytics_logs");
  const canManagePremium = hasRight("manage_premium");
  const canModerate = hasRight("moderate_feedback");
  const canViewExamCatalog = hasRight("manage_exams") || hasRight("manage_generated_tests") || hasRight("manage_questions");

  const partialErrors: string[] = [];
  const runSafely = async <T>(label: string, fallback: T, fn: () => Promise<T>): Promise<T> => {
    try {
      return await fn();
    } catch (err: any) {
      partialErrors.push(`${label}: ${err?.message || "query failed"}`);
      return fallback;
    }
  };

  const ONLINE_WINDOW_MS = 5 * 60 * 1000;
  const cutoff = startedAt - ONLINE_WINDOW_MS;

  const [examsResult, testsAgg, usersAgg, attemptsAgg, auditRows, ordersAgg, premiumAgg, reportsAgg] = await Promise.all([
    runSafely("exams", [] as any[], async () => {
      const { results } = await db
        .prepare("SELECT * FROM exams ORDER BY exam_name ASC")
        .all<any>();
      return results || [];
    }),
    runSafely("generated_tests", { total: 0, live_count: 0 }, async () => {
      const row = await db
        .prepare(
          `SELECT COUNT(*) AS total,
                  COALESCE(SUM(CASE WHEN LOWER(status) IN ('live', 'published') THEN 1 ELSE 0 END), 0) AS live_count
           FROM generated_tests`
        )
        .first<{ total: number; live_count: number }>();
      return row || { total: 0, live_count: 0 };
    }),
    canManageUsers
      ? runSafely("users", { total: 0, active: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(SUM(CASE WHEN last_active >= ? THEN 1 ELSE 0 END), 0) AS active
               FROM users`
            )
            .bind(cutoff)
            .first<{ total: number; active: number }>();
          return row || { total: 0, active: 0 };
        })
      : Promise.resolve({ total: 0, active: 0 }),
    canViewAnalytics
      ? runSafely("attempts", { total: 0, avg_score: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(AVG(score), 0.0) AS avg_score
               FROM attempts
               WHERE counted = 1`
            )
            .first<{ total: number; avg_score: number }>();
          return row || { total: 0, avg_score: 0 };
        })
      : Promise.resolve({ total: 0, avg_score: 0 }),
    canViewAnalytics
      ? runSafely("audit_log", [] as any[], async () => {
          const { results } = await db
            .prepare(
              `SELECT id, action_type, description, admin_email, timestamp
               FROM admin_audit_log
               ORDER BY timestamp DESC
               LIMIT 5`
            )
            .all<any>();
          return results || [];
        })
      : Promise.resolve([] as any[]),
    canManagePremium
      ? runSafely("premium_orders", { total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(SUM(CASE WHEN status IN ('PAID', 'SUCCESS') THEN 1 ELSE 0 END), 0) AS paid_count,
                      COALESCE(SUM(CASE WHEN status IN ('PENDING', 'CREATED') THEN 1 ELSE 0 END), 0) AS pending_count,
                      COALESCE(SUM(CASE WHEN status IN ('PAID', 'SUCCESS') THEN amount ELSE 0 END), 0) AS revenue_inr
               FROM premium_orders`
            )
            .first<{ total: number; paid_count: number; pending_count: number; revenue_inr: number }>();
          return row || { total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 };
        })
      : Promise.resolve({ total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 }),
    canManagePremium
      ? runSafely("premium_entitlements", { active_count: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS active_count
               FROM premium_entitlements
               WHERE status = 'ACTIVE'
                 AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?)`
            )
            .bind(startedAt)
            .first<{ active_count: number }>();
          return row || { active_count: 0 };
        })
      : Promise.resolve({ active_count: 0 }),
    canModerate
      ? runSafely("question_reports", { pending_count: 0 }, async () => {
          const row = await db
            .prepare(`SELECT COUNT(*) AS pending_count FROM question_reports WHERE status = 'pending'`)
            .first<{ pending_count: number }>();
          return row || { pending_count: 0 };
        })
      : Promise.resolve({ pending_count: 0 }),
  ]);

  let publishedExams = 0;
  let draftExams = 0;
  const exams = examsResult.map((r) => {
    const mode = String(r.publish_mode || "inherit").toLowerCase();
    if (mode === "paused") {
      draftExams++;
    } else {
      publishedExams++;
    }
    let parsedCutoffs: Record<string, number> = {};
    try {
      const raw = JSON.parse(String(r.cutoffs_json || "{}"));
      if (raw && typeof raw === "object" && !Array.isArray(raw)) {
        parsedCutoffs = raw;
      }
    } catch {}
    return {
      id: r.id,
      examName: r.exam_name,
      category: r.category || "General",
      timeLimitMinutes: r.time_limit_minutes ?? 30,
      questionCount: r.question_count ?? 20,
      testNumber: r.test_number || "Test 1",
      negativeMarkingText: r.negative_marking_text || "0",
      publishMode: mode,
      parentExamId: r.parent_exam_id || "",
      syllabusFileName: r.syllabus_file_name || "",
      syllabusUrl: r.syllabus_url || "",
      imageUrl: r.image_url || "",
      avatarUrl: String(r.avatar_url || r.image_url || "").trim(),
      avatarEmoji: String(r.avatar_emoji || "").trim(),
      avatarColor: typeof r.avatar_color === "number" ? r.avatar_color : null,
      generationPrompt: r.generation_prompt || "",
      customPromptNotes: r.custom_prompt_notes || "",
      aiPrompt: String(r.ai_prompt ?? r.generation_prompt ?? "").trim(),
      aiLanguage: String(r.ai_language || "english").trim().toLowerCase() || "english",
      aiDifficulty: String(r.ai_difficulty || "mixed").trim().toLowerCase() || "mixed",
      cutoffs: parsedCutoffs,
      autoGenerationEnabled: Boolean(r.auto_generation_enabled),
      autoGenTime: String(r.auto_gen_time || "00:00"),
      lastGeneratedDate: String(r.last_generated_date || ""),
      lastGenerationStatus: String(r.last_generation_status || ""),
      lastGenerationError: String(r.last_generation_error || ""),
      lastGenerationTime: Number(r.last_generation_time || 0),
    };
  });

  const totalTests = Number(testsAgg.total || 0);
  const liveTests = Number(testsAgg.live_count || 0);
  const draftTests = Math.max(0, totalTests - liveTests);
  const totalAttempts = Number(attemptsAgg.total || 0);
  const avgScorePct = Math.round(Number(attemptsAgg.avg_score || 0) * 10.0) / 10.0;

  return c.json({
    success: true,
    data: {
      adminProfile: {
        email: user?.email || "",
        isOwner: perms.isOwner ?? false,
        rights: perms.rights ?? [],
        customTitle: perms.customTitle ?? null,
      },
      metrics: {
        totalStudents: Number(usersAgg.total || 0),
        activeStudents: Number(usersAgg.active || 0),
        totalExams: exams.length,
        publishedExams,
        draftExams,
        totalTests,
        liveTests,
        draftTests,
        totalAttempts,
        completedAttempts: totalAttempts,
        averageScorePct: avgScorePct,
        totalTransactions: Number(ordersAgg.total || 0),
        paidTransactions: Number(ordersAgg.paid_count || 0),
        pendingTransactions: Number(ordersAgg.pending_count || 0),
        totalRevenueInr: Number(ordersAgg.revenue_inr || 0),
        activePremiumUsers: Number(premiumAgg.active_count || 0),
        pendingReports: Number(reportsAgg.pending_count || 0),
      },
      exams: canViewExamCatalog ? exams : [],
      recentActions: auditRows.map((row) => ({
        id: row.id,
        actionType: row.action_type || "",
        description: row.description || "",
        adminEmail: row.admin_email || "",
        timestamp: Number(row.timestamp || 0),
      })),
      partialErrors,
      loadedAt: startedAt,
      durationMs: Math.max(1, Date.now() - startedAt),
    },
  });
});

// GET /api/admin/admins - List dynamic admins with rights and titles
adminRoutes.get("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const db = c.env.DB;
  const { results: admins } = await db.prepare("SELECT email, created_at FROM admins ORDER BY email ASC").all<{ email: string; created_at?: number }>();
  const { results: rightsList } = await db.prepare("SELECT email, rights, custom_title, updated_at FROM admin_rights").all<{ email: string; rights: string; custom_title?: string | null; updated_at: number }>();

  const rightsMap = new Map<string, { rights: string[]; customTitle: string | null }>();
  for (const r of rightsList || []) {
    let parsed: string[] = [];
    try {
      parsed = JSON.parse(r.rights);
      if (!Array.isArray(parsed)) parsed = [];
    } catch {
      parsed = [];
    }
    rightsMap.set(r.email.toLowerCase(), {
      rights: parsed,
      customTitle: r.custom_title || "Admin",
    });
  }

  const data = (admins || []).map((a) => {
    const norm = a.email.toLowerCase();
    const isOwner = isOwnerEmail(norm);
    const rightsInfo = rightsMap.get(norm);
    return {
      email: a.email,
      isOwner,
      rights: isOwner ? [...ALL_ADMIN_RIGHTS] : (rightsInfo?.rights || []),
      customTitle: isOwner ? "Owner" : (rightsInfo?.customTitle || "Admin"),
      createdAt: a.created_at || 0,
    };
  });

  return c.json({ success: true, data });
});

// POST /api/admin/admins - Add dynamic admin with explicit rights selection
adminRoutes.post("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "An admin object is required" }, 400);
  }
  const email = String(body.email || "").trim().toLowerCase();
  const db = c.env.DB;

  if (!email || email.length > 254 || !EMAIL_REGEX.test(email)) {
    return c.json({ success: false, error: "A valid email address (max 254 characters) is required" }, 400);
  }

  const callerPerms = await getAdminPermissions(db, user?.email);
  if (!callerPerms) return c.json({ success: false, error: "Admin permissions could not be verified" }, 403);
  if (body.rights !== undefined && (!Array.isArray(body.rights) ||
      body.rights.some((right: unknown) => typeof right !== "string" || !ALL_ADMIN_RIGHTS.includes(right as AdminRight)))) {
    return c.json({ success: false, error: "Rights must be an array of recognized admin permissions" }, 400);
  }
  // Old Android clients omit rights. Preserve owner defaults while limiting
  // delegated creation to the caller's actual rights. An explicit [] means none.
  const requestedRights: AdminRight[] = body.rights === undefined ? [...callerPerms.rights] : body.rights;
  const customTitle = body.customTitle !== undefined ? String(body.customTitle).trim().substring(0, 64) : "Admin";

  // Caller cannot grant rights they do not hold unless owner
  if (!callerPerms?.isOwner) {
    const callerRightsSet = new Set<string>(callerPerms?.rights || []);
    for (const r of requestedRights) {
      if (!callerRightsSet.has(r)) {
        return c.json({ success: false, error: `Cannot grant permission '${r}' which you do not possess` }, 403);
      }
    }
  }

  const validRights = [...new Set(requestedRights)];
  const rightsJson = JSON.stringify(validRights);
  const now = Date.now();

  const insertStmt = db
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?) ON CONFLICT(email) DO NOTHING")
    .bind(email, now);

  const insertRightsStmt = db
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?) ON CONFLICT(email) DO NOTHING")
    .bind(email, rightsJson, customTitle, now);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_ADDED",
    description: `Added dynamic admin '${email}'`,
    targetType: "admin",
    targetId: email,
    metadata: { rights: validRights, customTitle },
  });

  await runBatch(db, [insertStmt, insertRightsStmt, auditStmt]);

  return c.json({ success: true, data: { email, rights: validRights, customTitle } }, 201);
});

// PUT /api/admin/admins/:email/rights - Update admin rights and custom title
adminRoutes.put("/admins/:email/rights", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const targetEmail = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;
  const callerEmail = (user?.email || "").trim().toLowerCase();

  const body = await c.req.json().catch(() => ({}));
  const requestedRights: string[] = Array.isArray(body.rights) ? body.rights.map(String) : [];
  const customTitle = body.customTitle !== undefined && body.customTitle !== null ? String(body.customTitle).trim().substring(0, 64) : null;

  // 1. Built-in owner rights cannot be modified by anyone
  if (isOwnerEmail(targetEmail)) {
    return c.json({ success: false, error: "Built-in owner permissions and role cannot be modified" }, 403);
  }

  // 2. Check target exists in admins table
  const targetAdmin = await db.prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?").bind(targetEmail).first<{ email: string }>();
  if (!targetAdmin) {
    return c.json({ success: false, error: "Admin not found" }, 404);
  }

  // 3. Resolve caller permissions
  const callerPerms = await getAdminPermissions(db, callerEmail);
  const targetPerms = await getAdminPermissions(db, targetEmail);
  if (!callerPerms || !targetPerms) {
    return c.json({ success: false, error: "Admin permissions could not be verified" }, 403);
  }

  // 4. Caller cannot self-escalate
  if (callerEmail === targetEmail && !callerPerms?.isOwner) {
    const currentRights = new Set<string>(callerPerms?.rights || []);
    for (const r of requestedRights) {
      if (!currentRights.has(r)) {
        return c.json({ success: false, error: "Self-escalation is not allowed: you cannot grant yourself rights you do not currently hold" }, 403);
      }
    }
  }

  // 5. Caller cannot edit an admin whose rights exceed caller's (Telegram rule)
  if (!callerPerms?.isOwner) {
    const callerRightsSet = new Set<string>(callerPerms?.rights || []);
    const targetRights = targetPerms?.rights || [];
    const targetHasExceeding = targetRights.some((r) => !callerRightsSet.has(r));
    if (targetHasExceeding) {
      return c.json({ success: false, error: "Cannot modify permissions of an administrator whose rights exceed yours" }, 403);
    }

    // 6. Caller cannot grant rights they do not hold
    for (const r of requestedRights) {
      if (!callerRightsSet.has(r)) {
        return c.json({ success: false, error: `Cannot grant permission '${r}' which you do not possess` }, 403);
      }
    }
  }

  // 7. Last holder of manage_admins_rights protection
  const targetHadManageAdmins = targetPerms?.rights.includes("manage_admins_rights");
  const targetWillHaveManageAdmins = requestedRights.includes("manage_admins_rights");
  if (targetHadManageAdmins && !targetWillHaveManageAdmins) {
    const ownersCount = HARDCODED_ADMIN_EMAILS.size;
    const otherAdmins = await db.prepare("SELECT email, rights FROM admin_rights WHERE LOWER(TRIM(email)) != ?").bind(targetEmail).all<{ email: string; rights: string }>();
    const otherDynamicHolders = (otherAdmins.results || []).filter((r) => {
      try {
        const rights = JSON.parse(r.rights);
        return Array.isArray(rights) && rights.includes("manage_admins_rights");
      } catch {
        return false;
      }
    });

    if (ownersCount === 0 && otherDynamicHolders.length === 0) {
      return c.json({ success: false, error: "The last holder of manage_admins_rights cannot lose this permission" }, 400);
    }
  }

  // Filter requestedRights to valid canonical rights
  const validRights = requestedRights.filter((r) => ALL_ADMIN_RIGHTS.includes(r as any));
  const rightsJson = JSON.stringify(validRights);
  const now = Date.now();

  const updateRightsStmt = db
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT(email) DO UPDATE SET rights = ?2, custom_title = COALESCE(?3, custom_title), updated_at = ?4")
    .bind(targetEmail, rightsJson, customTitle, now);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_RIGHTS_CHANGED",
    description: `Updated permissions for '${targetEmail}' (${validRights.length} rights, title: ${customTitle || 'unchanged'})`,
    targetType: "admin",
    targetId: targetEmail,
    metadata: { newRights: validRights, customTitle },
  });

  await runBatch(db, [updateRightsStmt, auditStmt]);

  return c.json({
    success: true,
    data: {
      email: targetEmail,
      rights: validRights,
      customTitle: customTitle || targetPerms?.customTitle || "Admin",
    },
  });
});

// DELETE /api/admin/admins/:email - Remove dynamic admin
adminRoutes.delete("/admins/:email", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const email = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;

  // 1. Reject removing yourself
  const actingEmail = (user?.email || "").trim().toLowerCase();
  if (actingEmail && actingEmail === email) {
    return c.json({ success: false, error: "Cannot remove yourself from the admin list" }, 409);
  }

  // 2. Reject removing hardcoded built-in admin
  if (HARDCODED_ADMIN_EMAILS.has(email)) {
    return c.json({ success: false, error: "Cannot remove built-in system administrator" }, 409);
  }

  // 3. Keep at least one effective admin at all times
  const dynamicRow = await db.prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?").bind(email).first<{ email: string }>();
  if (!dynamicRow) {
    return c.json({ success: false, error: "Admin not found" }, 404);
  }

  const totalDynamicAdmins = await db.prepare("SELECT COUNT(*) as count FROM admins").first<{ count: number }>();
  const totalEffectiveAdmins = HARDCODED_ADMIN_EMAILS.size + (totalDynamicAdmins?.count ?? 0);
  if (totalEffectiveAdmins <= 1) {
    return c.json({ success: false, error: "Cannot remove the last remaining administrator" }, 409);
  }

  // 4. Last holder of manage_admins_rights check
  const callerPerms = await getAdminPermissions(db, actingEmail);
  const targetPerms = await getAdminPermissions(db, email);
  if (!callerPerms || !targetPerms) {
    return c.json({ success: false, error: "Admin permissions could not be verified" }, 403);
  }
  if (!callerPerms.isOwner && targetPerms.rights.some(right => !callerPerms.rights.includes(right))) {
    return c.json({ success: false, error: "Cannot remove an administrator whose rights exceed yours" }, 403);
  }
  if (targetPerms?.rights.includes("manage_admins_rights")) {
    const ownersCount = HARDCODED_ADMIN_EMAILS.size;
    const otherAdmins = await db.prepare("SELECT email, rights FROM admin_rights WHERE LOWER(TRIM(email)) != ?").bind(email).all<{ email: string; rights: string }>();
    const otherDynamicHolders = (otherAdmins.results || []).filter((r) => {
      try {
        const rights = JSON.parse(r.rights);
        return Array.isArray(rights) && rights.includes("manage_admins_rights");
      } catch {
        return false;
      }
    });
    if (ownersCount === 0 && otherDynamicHolders.length === 0) {
      return c.json({ success: false, error: "Cannot remove the last holder of manage_admins_rights" }, 409);
    }
  }

  const deleteAdminStmt = db.prepare("DELETE FROM admins WHERE LOWER(TRIM(email)) = ?").bind(email);
  const deleteRightsStmt = db.prepare("DELETE FROM admin_rights WHERE LOWER(TRIM(email)) = ?").bind(email);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_REMOVED",
    description: `Removed dynamic admin '${email}'`,
    targetType: "admin",
    targetId: email,
  });

  const batchRes = await runBatch(db, [deleteAdminStmt, deleteRightsStmt, auditStmt]);
  if ((batchRes[0]?.meta?.changes ?? 0) === 0) {
    return c.json({ success: false, error: "Admin not found" }, 404);
  }
  return c.json({ success: true, message: `Admin ${email} removed successfully` });
});

// GET /api/admin/analytics/exams - Pre-aggregated exam analytics
adminRoutes.get("/analytics/exams", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);
  const days = parseInt(c.req.query("days") || "0", 10);
  const cutoff = days > 0 ? Date.now() - days * 24 * 60 * 60 * 1000 : 0;
  try {
    const query = cutoff > 0
      ? `
        SELECT 
          e.id as exam_id,
          e.exam_name,
          e.category,
          COUNT(a.id) as attempt_count,
          COUNT(DISTINCT a.user_id) as unique_users,
          COALESCE(MAX(a.timestamp), 0) as last_attempt_at,
          COALESCE(AVG(a.score), 0.0) as average_score,
          COALESCE(MAX(a.score), 0.0) as highest_score
        FROM exams e
        LEFT JOIN attempts a ON (e.id = a.exam_id OR substr(a.exam_id, 1, length(e.id) + 2) = e.id || '__') AND a.counted = 1 AND a.timestamp >= ?
        GROUP BY e.id, e.exam_name, e.category
        ORDER BY attempt_count DESC, e.exam_name ASC
      `
      : `
        SELECT 
          e.id as exam_id,
          e.exam_name,
          e.category,
          COUNT(a.id) as attempt_count,
          COUNT(DISTINCT a.user_id) as unique_users,
          COALESCE(MAX(a.timestamp), 0) as last_attempt_at,
          COALESCE(AVG(a.score), 0.0) as average_score,
          COALESCE(MAX(a.score), 0.0) as highest_score
        FROM exams e
        LEFT JOIN attempts a ON (e.id = a.exam_id OR substr(a.exam_id, 1, length(e.id) + 2) = e.id || '__') AND a.counted = 1
        GROUP BY e.id, e.exam_name, e.category
        ORDER BY attempt_count DESC, e.exam_name ASC
      `;

    const stmt = cutoff > 0 ? db.prepare(query).bind(cutoff) : db.prepare(query);
    const { results } = await stmt.all<any>();

    const list = (results || []).map((r) => ({
      examId: r.exam_id,
      examName: r.exam_name,
      category: r.category,
      attemptCount: r.attempt_count || 0,
      uniqueUsers: r.unique_users || 0,
      lastAttemptAt: r.last_attempt_at || 0,
      averageScore: Math.round((r.average_score || 0.0) * 10.0) / 10.0,
      highestScore: Math.round((r.highest_score || 0.0) * 10.0) / 10.0,
    }));

    return c.json({ success: true, data: list });
  } catch (_: any) {
    const { results } = await db
      .prepare("SELECT * FROM admin_analytics_exams ORDER BY attempt_count DESC, exam_name ASC")
      .all<any>();

    const list = (results || []).map((r) => ({
      examId: r.exam_id,
      examName: r.exam_name,
      category: r.category,
      attemptCount: r.attempt_count,
      uniqueUsers: r.unique_users,
      lastAttemptAt: r.last_attempt_at,
      averageScore: 0.0,
      highestScore: 0.0,
    }));

    return c.json({ success: true, data: list });
  }
});

// GET /api/admin/analytics/questions - Pre-aggregated question analytics
adminRoutes.get("/analytics/questions", requirePermission("view_analytics_logs"), async (c) => {
  const examId = c.req.query("examId");
  const db = getReadDb(c.env.DB);

  let query = "SELECT * FROM admin_analytics_questions";
  const params: any[] = [];
  if (examId) {
    query += " WHERE exam_id = ?";
    params.push(examId.trim());
  }

  const { results } = await db.prepare(query).bind(...params).all<any>();

  const list = (results || []).map((r) => {
    const attempts = r.attempts || 0;
    const wrong = r.wrong || 0;
    const correct = r.correct || 0;
    const wrongRate = attempts > 0 ? (wrong * 100.0) / attempts : 0.0;
    const accuracy = attempts > 0 ? (correct * 100.0) / attempts : 0.0;

    return {
      id: r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      questionId: r.question_id,
      questionNumber: r.question_number,
      questionText: r.question_text,
      topic: r.topic,
      attempts,
      correct,
      wrong,
      unattempted: r.unattempted,
      wrongRate,
      accuracy,
    };
  });

  list.sort((a, b) => b.wrongRate - a.wrongRate || b.wrong - a.wrong || a.questionNumber - b.questionNumber);
  return c.json({ success: true, data: list });
});

// GET /api/admin/stats/users - Total and online user counts
adminRoutes.get("/stats/users", requirePermission("manage_users"), async (c) => {
  const db = c.env.DB;
  const ONLINE_WINDOW_MS = 5 * 60 * 1000;
  const cutoff = Date.now() - ONLINE_WINDOW_MS;

  const total = await db.prepare("SELECT COUNT(*) as count FROM users").first<{ count: number }>();
  const online = await db
    .prepare("SELECT COUNT(*) as count FROM users WHERE last_active >= ?")
    .bind(cutoff)
    .first<{ count: number }>();

  return c.json({
    success: true,
    data: {
      totalUsers: total?.count || 0,
      onlineUsers: online?.count || 0,
    },
  });
});

// GET /api/admin/users - Full-dataset search and bounded, deterministic pagination.
// Backward compatibility: callers that omit pagination parameters retain 200 rows.
adminRoutes.get("/users", requirePermission("manage_users"), async (c) => {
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
    return c.json({ success: false, error: "Invalid page or pageSize" }, 400);
  }
  const raw = (c.req.query("q") || "").trim();
  if (raw.length > 160) return c.json({ success: false, error: "Search query too long" }, 400);
  // ! is the SQL LIKE escape character. Literal %, _ and ! in search
  // must never become wildcards or change the predicate.
  const q = raw.toLowerCase().replace(/[!%_]/g, (ch) => "!" + ch);
  const qNoAt = q.startsWith("@") ? q.slice(1) : q;
  const filterParam = String(c.req.query("filter") || "all").trim().toLowerCase();
  const filter = ["all", "online", "premium", "banned"].includes(filterParam) ? filterParam : "all";
  const db = c.env.DB;
  const offset = (page - 1) * pageSize;
  const order = " ORDER BY last_active DESC, created_at DESC, id ASC LIMIT ? OFFSET ?";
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

    const searchWhere = q ? ` WHERE ${searchClauses.join(" OR ")}` : "";
    const where = whereClauses.length ? ` WHERE ${whereClauses.join(" AND ")}` : "";
    const fullParams = [...params, ...filterParams];

    const totalRow = await db.prepare("SELECT COUNT(*) AS total FROM users" + where)
      .bind(...fullParams).first<{ total: number }>();
    const total = Number(totalRow?.total ?? 0);
    if (!Number.isSafeInteger(total) || total < 0) throw new Error("Invalid user count");

    const fetchSummary = async () => {
      try {
        const allUsersRow = await db.prepare("SELECT COUNT(*) AS c FROM users" + searchWhere)
          .bind(...params).first<{ c: number }>();
        const onlineRow = await db.prepare(
          "SELECT COUNT(*) AS c FROM users" + (searchWhere ? `${searchWhere} AND users.last_active >= ?` : " WHERE users.last_active >= ?")
        ).bind(...params, onlineCutoff).first<{ c: number }>();
        const bannedRow = hasDisabled
          ? await db.prepare(
              "SELECT COUNT(*) AS c FROM users" + (searchWhere ? `${searchWhere} AND COALESCE(users.disabled, 0) = 1` : " WHERE COALESCE(users.disabled, 0) = 1")
            ).bind(...params).first<{ c: number }>()
          : { c: 0 };
        const premiumRow = hasPremiumTable
          ? await db.prepare(
              "SELECT COUNT(*) AS c FROM users" + (searchWhere ? `${searchWhere} AND ${activePremiumSubquery}` : ` WHERE ${activePremiumSubquery}`)
            ).bind(...params).first<{ c: number }>()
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
      return db.prepare("SELECT " + selectCols.join(", ") + " FROM users" + where + order)
        .bind(...fullParams, pageSize, offset).all<any>();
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
          item.username = (hasTelegramUsername && u.telegram_username) ? u.telegram_username : (u.username || "");
        }
        if (hasTelegramUserId && u.telegram_user_id) item.telegramUserId = u.telegram_user_id;
        if (hasPhone) item.phone = u.phone || "";
        if (hasBio) item.bio = u.bio || "";
        item.photoUrl = photoColumn ? (u.photo_url || "") : "";
      }
      return item;
    });
    const totalPages = Math.ceil(total / pageSize);
    return c.json({
      success: true,
      data: users,
      summary,
      pagination: {
        page, pageSize, total, totalPages,
        hasNext: page < totalPages,
        hasPrevious: page > 1 && totalPages > 0,
      },
    });
  } catch (_error: any) {
    return c.json({ success: false, error: "Unable to load users" }, 500);
  }
});

// GET /api/admin/users/:id - Fetch single student profile by UID for admin inspection
adminRoutes.get("/users/:id", requirePermission("manage_users"), async (c) => {
  const userId = (c.req.param("id") || "").trim();
  if (!userId) {
    return c.json({ success: false, error: "User ID is required" }, 400);
  }
  const db = c.env.DB;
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
      return c.json({ success: false, error: "Student not found" }, 404);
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
        username: (hasTelegramUsername && u.telegram_username) ? u.telegram_username : (hasUsername ? (u.username || "") : ""),
        ...(hasTelegramUserId && u.telegram_user_id ? { telegramUserId: u.telegram_user_id } : {}),
        phone: hasPhone ? (u.phone || "") : "",
        bio: hasBio ? (u.bio || "") : "",
        photoUrl: photoColumn ? (u.photo_url || "") : "",
      },
    });
  } catch (_err: any) {
    return c.json({ success: false, error: "Unable to load student profile" }, 500);
  }
});

// POST /api/admin/users/:id/status - Toggle user disabled/ban status
adminRoutes.post("/users/:id/status", requirePermission("manage_users"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  // A missing or malformed disabled flag must never silently enable an account.
  // Authorization still runs in the route middleware before this validation.
  let body: unknown;
  try {
    body = await c.req.json();
  } catch {
    return c.json({ success: false, error: "Invalid JSON body" }, 400);
  }
  if (!body || typeof body !== "object" || Array.isArray(body) ||
      typeof (body as Record<string, unknown>).disabled !== "boolean") {
    return c.json({ success: false, error: "disabled must be a boolean" }, 400);
  }
  const disabled = (body as { disabled: boolean }).disabled ? 1 : 0;
  const db = c.env.DB;

  // 1. Fetch user to check existence and email
  const targetUser = await db
    .prepare("SELECT id, email FROM users WHERE id = ?")
    .bind(id)
    .first<{ id: string; email: string }>();

  if (!targetUser) {
    return c.json({ success: false, error: "User not found" }, 404);
  }

  // 2. If attempting to disable, enforce admin self/peer protection
  if (disabled === 1) {
    const actingUid = user?.uid || "";
    const actingEmail = (user?.email || "").trim().toLowerCase();
    const targetEmail = (targetUser.email || "").trim().toLowerCase();

    if (id === actingUid || (actingEmail && targetEmail && actingEmail === targetEmail)) {
      return c.json({ success: false, error: "Cannot disable your own administrator account" }, 409);
    }

    if (targetEmail) {
      const isTargetAdmin = await isUserAdmin(db, targetEmail);
      if (isTargetAdmin) {
        return c.json({ success: false, error: "Cannot disable an administrator account" }, 409);
      }
    }
  }

  // 3. Update status (no request-time ALTER)
  const updateStmt = db.prepare("UPDATE users SET disabled = ? WHERE id = ?").bind(disabled, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "USER_STATUS_TOGGLED",
    description: `${disabled ? "Disabled" : "Enabled"} user account '${id}'`,
    targetType: "user",
    targetId: id,
    metadata: { disabled: Boolean(disabled), targetEmail: targetUser.email },
  });

  await runBatch(db, [updateStmt, auditStmt]);
  return c.json({ success: true, data: { id, disabled: Boolean(disabled) } });
});

// GET /api/admin/users/:id/attempts - Get user test attempts
adminRoutes.get("/users/:id/attempts", requirePermission("manage_users"), async (c) => {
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
    return c.json({ success: false, error: err.message }, 500);
  }
});

// PUT /api/admin/config - Update app configuration
adminRoutes.put("/config", requirePermission("manage_config_maintenance"), async (c) => {
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Configuration must be a JSON object" }, 400);
  }
  const db = c.env.DB;

  let prevConfig: any = {};
  try {
    const existing = await db
      .prepare("SELECT body FROM app_content WHERE id = 'app_config'")
      .first<{ body: string }>();
    if (existing && existing.body) {
      prevConfig = JSON.parse(existing.body);
      if (!prevConfig || typeof prevConfig !== "object" || Array.isArray(prevConfig) ||
          (prevConfig.maintenance_mode !== undefined && typeof prevConfig.maintenance_mode !== "boolean")) {
        throw new Error("Invalid stored configuration");
      }
    }
  } catch {
    return c.json({ success: false, error: "Cannot read current configuration; no changes saved" }, 503);
  }

  // 1. Validate minimum_supported_version_code
  const rawVerProvided =
    body.minimum_supported_version_code !== undefined
      ? body.minimum_supported_version_code
      : body.minSupportedVersionCode;
  let minVersion = prevConfig.minimum_supported_version_code !== undefined ? Number(prevConfig.minimum_supported_version_code) : 1;
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    const v = Number(rawVerProvided);
    if (typeof rawVerProvided === "boolean" || !Number.isInteger(v) || isNaN(v) || v < 0) {
      return c.json({ success: false, error: "minimum_supported_version_code must be a non-negative integer" }, 400);
    }
    minVersion = v;
  }

  // 2. Validate maintenance_mode
  const rawMaintModeProvided =
    body.maintenance_mode !== undefined ? body.maintenance_mode : body.maintenanceMode;
  let maintenanceMode = prevConfig.maintenance_mode !== undefined ? Boolean(prevConfig.maintenance_mode) : false;
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    if (typeof rawMaintModeProvided !== "boolean") {
      return c.json({ success: false, error: "maintenance_mode must be a boolean" }, 400);
    }
    maintenanceMode = rawMaintModeProvided;
  }

  // 3. Validate maintenance_message
  const rawMaintMsgProvided =
    body.maintenance_message !== undefined ? body.maintenance_message : body.maintenanceMessage;
  let maintenanceMessage = prevConfig.maintenance_message !== undefined
    ? String(prevConfig.maintenance_message)
    : "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    if (typeof rawMaintMsgProvided !== "string" || rawMaintMsgProvided.length > 1000) {
      return c.json({ success: false, error: "maintenance_message must be a string up to 1000 characters" }, 400);
    }
    maintenanceMessage = rawMaintMsgProvided.trim();
  }

  // 4. Validate default_publish_mode
  const rawPubProvided =
    body.default_publish_mode !== undefined ? body.default_publish_mode : body.defaultPublishMode;
  let defaultPublishMode = prevConfig.default_publish_mode || "paused";
  if (rawPubProvided !== undefined && rawPubProvided !== null) {
    const mode = String(rawPubProvided).trim().toLowerCase();
    if (mode !== "paused" && mode !== "live" && mode !== "draft") {
      return c.json({ success: false, error: "default_publish_mode must be 'paused', 'live', or 'draft'" }, 400);
    }
    defaultPublishMode = mode;
  }

  // 5. Validate announcement channel metadata
  const rawChNameProvided =
    body.announcement_channel_name !== undefined
      ? body.announcement_channel_name
      : body.announcementChannelName;
  let announcementChannelName =
    typeof (prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName) === "string" &&
    String(prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName).trim()
      ? String(prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName).trim()
      : "Announcements";
  if (rawChNameProvided !== undefined && rawChNameProvided !== null) {
    if (typeof rawChNameProvided !== "string" || rawChNameProvided.trim().length > 60) {
      return c.json({ success: false, error: "announcementChannelName must be a string up to 60 characters" }, 400);
    }
    announcementChannelName = rawChNameProvided.trim() || "Announcements";
  }

  const rawChAvatarProvided =
    body.announcement_channel_avatar_url !== undefined
      ? body.announcement_channel_avatar_url
      : body.announcementChannelAvatarUrl;
  let announcementChannelAvatarUrl = String(
    prevConfig.announcement_channel_avatar_url ?? prevConfig.announcementChannelAvatarUrl ?? ""
  ).trim();
  if (rawChAvatarProvided !== undefined && rawChAvatarProvided !== null) {
    if (typeof rawChAvatarProvided !== "string" || rawChAvatarProvided.length > 1024) {
      return c.json({ success: false, error: "announcementChannelAvatarUrl must be a string up to 1024 characters" }, 400);
    }
    announcementChannelAvatarUrl = rawChAvatarProvided.trim();
  }

  // 6. Validate optional Official Telegram Channel & Support usernames
  const rawTgChannelProvided =
    body.official_telegram_channel_username !== undefined
      ? body.official_telegram_channel_username
      : body.officialTelegramChannelUsername;
  let officialTelegramChannelUsername = sanitizeTelegramAtUsername(
    prevConfig.official_telegram_channel_username ?? prevConfig.officialTelegramChannelUsername
  ).value;
  if (rawTgChannelProvided !== undefined && rawTgChannelProvided !== null) {
    const parsed = sanitizeTelegramAtUsername(rawTgChannelProvided);
    if (!parsed.valid) {
      return c.json({ success: false, error: `officialTelegramChannelUsername: ${parsed.error}` }, 400);
    }
    officialTelegramChannelUsername = parsed.value;
  }

  const rawTgSupportProvided =
    body.official_telegram_support_username !== undefined
      ? body.official_telegram_support_username
      : body.officialTelegramSupportUsername;
  let officialTelegramSupportUsername = sanitizeTelegramAtUsername(
    prevConfig.official_telegram_support_username ?? prevConfig.officialTelegramSupportUsername
  ).value;
  if (rawTgSupportProvided !== undefined && rawTgSupportProvided !== null) {
    const parsed = sanitizeTelegramAtUsername(rawTgSupportProvided);
    if (!parsed.valid) {
      return c.json({ success: false, error: `officialTelegramSupportUsername: ${parsed.error}` }, 400);
    }
    officialTelegramSupportUsername = parsed.value;
  }

  // 6. Validate AI Provider & Model settings
  const rawAiProviderProvided =
    body.ai_provider !== undefined ? body.ai_provider : body.aiProvider;
  let aiProvider = String(prevConfig.ai_provider ?? prevConfig.aiProvider ?? "auto")
    .trim()
    .toLowerCase();
  if (!(VALID_AI_PROVIDERS as readonly string[]).includes(aiProvider)) {
    aiProvider = "auto";
  }
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    if (typeof rawAiProviderProvided !== "string") {
      return c.json({ success: false, error: "aiProvider must be a string" }, 400);
    }
    const candidate = rawAiProviderProvided.trim().toLowerCase();
    if (!(VALID_AI_PROVIDERS as readonly string[]).includes(candidate)) {
      return c.json(
        { success: false, error: `aiProvider must be one of: ${VALID_AI_PROVIDERS.join(", ")}` },
        400
      );
    }
    aiProvider = candidate;
  }

  const rawAiModelProvided =
    body.ai_model !== undefined ? body.ai_model : body.aiModel;
  let aiModel = String(prevConfig.ai_model ?? prevConfig.aiModel ?? "").trim();
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    if (typeof rawAiModelProvided !== "string" || rawAiModelProvided.trim().length > 160) {
      return c.json({ success: false, error: "aiModel must be a string up to 160 characters" }, 400);
    }
    aiModel = rawAiModelProvided.trim();
  }

  const configObj: Record<string, any> = {
    ...prevConfig,
    minimum_supported_version_code: minVersion,
    maintenance_mode: maintenanceMode,
    maintenance_message: maintenanceMessage,
    default_publish_mode: defaultPublishMode,
    ai_provider: aiProvider,
    aiProvider,
    ai_model: aiModel,
    aiModel,
  };
  if (rawChNameProvided !== undefined || prevConfig.announcement_channel_name !== undefined) {
    configObj.announcement_channel_name = announcementChannelName;
  }
  if (rawChAvatarProvided !== undefined || prevConfig.announcement_channel_avatar_url !== undefined) {
    configObj.announcement_channel_avatar_url = announcementChannelAvatarUrl;
  }
  if (rawTgChannelProvided !== undefined || prevConfig.official_telegram_channel_username !== undefined) {
    configObj.official_telegram_channel_username = officialTelegramChannelUsername;
  }
  if (rawTgSupportProvided !== undefined || prevConfig.official_telegram_support_username !== undefined) {
    configObj.official_telegram_support_username = officialTelegramSupportUsername;
  }

  const patch: Record<string, any> = {};
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    patch.minimum_supported_version_code = minVersion;
  }
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    patch.maintenance_mode = maintenanceMode;
  }
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    patch.maintenance_message = maintenanceMessage;
  }
  if (rawPubProvided !== undefined && rawPubProvided !== null) {
    patch.default_publish_mode = defaultPublishMode;
  }
  if (rawChNameProvided !== undefined && rawChNameProvided !== null) {
    patch.announcement_channel_name = announcementChannelName;
  }
  if (rawChAvatarProvided !== undefined && rawChAvatarProvided !== null) {
    patch.announcement_channel_avatar_url = announcementChannelAvatarUrl;
  }
  if (rawTgChannelProvided !== undefined && rawTgChannelProvided !== null) {
    patch.official_telegram_channel_username = officialTelegramChannelUsername;
  }
  if (rawTgSupportProvided !== undefined && rawTgSupportProvided !== null) {
    patch.official_telegram_support_username = officialTelegramSupportUsername;
  }
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    patch.ai_provider = aiProvider;
    patch.aiProvider = aiProvider;
  }
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    patch.ai_model = aiModel;
    patch.aiModel = aiModel;
  }
  try {
    const user = c.get("user");
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(configObj), Date.now(), user?.email || "admin", JSON.stringify(patch));

    const actionType = Boolean(prevConfig.maintenance_mode) !== maintenanceMode ? "MAINTENANCE_TOGGLED" : "CONFIG_UPDATED";
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType,
      description: `Updated app configuration (maintenance=${maintenanceMode}, minVersion=${minVersion}, aiProvider=${aiProvider}, channel=${announcementChannelName})`,
      targetType: "app_content",
      targetId: "app_config",
      metadata: {
        maintenanceMode,
        minVersion,
        defaultPublishMode,
        aiProvider,
        aiModel,
        announcementChannelName,
        officialTelegramChannelUsername,
        officialTelegramSupportUsername,
      },
    });

    await runBatch(db, [saveStmt, auditStmt]);
    await purgeEdgeCache(c, ["/api/app-config"]);

    const saved = await db.prepare("SELECT body FROM app_content WHERE id = 'app_config'").first<{ body: string }>();
    if (!saved) throw new Error("Configuration readback unavailable");
    return c.json({ success: true, data: JSON.parse(saved.body) });
  } catch (err: any) {
    return c.json({ success: false, error: err.message }, 500);
  }
});

async function requireAnnouncementChannelEditor(db: D1Database, email: string): Promise<boolean> {
  const perms = await getAdminPermissions(db, email);
  if (!perms) return false;
  return (
    perms.isOwner ||
    perms.rights.includes("send_broadcasts") ||
    perms.rights.includes("manage_config_maintenance")
  );
}

// PUT /api/admin/announcement-channel - Update Home Announcements Channel display name
adminRoutes.put("/announcement-channel", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email))) {
    return c.json({ success: false, error: "Missing send_broadcasts or config permission" }, 403);
  }
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Provide channel settings" }, 400);
  }
  const rawName = body.announcementChannelName ?? body.announcement_channel_name ?? body.name;
  if (typeof rawName !== "string" || rawName.trim().length > 60) {
    return c.json({ success: false, error: "Channel name must be a string up to 60 characters" }, 400);
  }
  const name = rawName.trim() || "Announcements";
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const updated = normalizeAppConfigObject({ ...prev, announcement_channel_name: name });
  const patch = { announcement_channel_name: name, announcementChannelName: name };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_UPDATED",
    description: `Renamed Announcements channel to '${name}'`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: { announcementChannelName: name },
  });
  await runBatch(db, [saveStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/app-config"]);
  return c.json({ success: true, data: updated });
});

// POST /api/admin/announcement-channel/avatar - Upload Home Announcements Channel circular avatar
adminRoutes.post("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email))) {
    return c.json({ success: false, error: "Missing send_broadcasts or config permission" }, 403);
  }
  const parsed = await parseAvatarUploadPayload(c);
  if (parsed.error) {
    return c.json({ success: false, error: parsed.error }, 400);
  }
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const oldKey = extractStorageAvatarKey(prev.announcementChannelAvatarUrl, "channel-avatars/");
  const storage = new AssetStorage(c.env);

  if (parsed.imageBytes === null) {
    const emojiRaw = extractAvatarEmojiFromRequest(c, parsed.parsedBody);
    if (!emojiRaw) {
      return c.json({ success: false, error: "Provide an avatar image file, base64 payload, or avatarEmoji" }, 400);
    }
    const updated = normalizeAppConfigObject({
      ...prev,
      announcement_channel_avatar_url: "",
      announcement_channel_avatar_emoji: emojiRaw,
    });
    const patch = {
      announcement_channel_avatar_url: "",
      announcementChannelAvatarUrl: "",
      announcement_channel_avatar_emoji: emojiRaw,
      announcementChannelAvatarEmoji: emojiRaw,
    };
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED",
      description: "Updated Announcements channel emoji avatar",
      targetType: "app_content",
      targetId: "app_config",
      metadata: { mode: "emoji", avatarEmoji: emojiRaw },
    });
    await runBatch(db, [saveStmt, auditStmt]);
    if (oldKey) {
      try { await storage.deleteFiles([oldKey]); } catch {}
    }
    await purgeEdgeCache(c, ["/api/app-config"]);
    return c.json({ success: true, data: updated });
  }

  const detected = detectAvatarImage(parsed.imageBytes, parsed.declaredMime);
  if (!detected) {
    return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
  }

  const storagePath = `channel-avatars/${crypto.randomUUID()}.${detected.ext}`;
  const storedLocation = await storage.uploadFile(storagePath, parsed.imageBytes, detected.mime);
  const avatarUrl = buildAvatarProxyUrl(
    "/api/announcement-channel/avatar",
    storagePath,
    storedLocation
  );

  const headerEmoji = extractAvatarEmojiFromRequest(c, parsed.parsedBody);

  const updated = normalizeAppConfigObject({
    ...prev,
    announcement_channel_avatar_url: avatarUrl,
    announcement_channel_avatar_emoji: headerEmoji,
  });
  const patch = {
    announcement_channel_avatar_url: avatarUrl,
    announcementChannelAvatarUrl: avatarUrl,
    announcement_channel_avatar_emoji: headerEmoji,
    announcementChannelAvatarEmoji: headerEmoji,
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED",
    description: `Updated Announcements channel avatar (${detected.ext.toUpperCase()})`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: { mime: detected.mime },
  });
  try {
    await runBatch(db, [saveStmt, auditStmt]);
  } catch {
    try { await storage.deleteFiles([storagePath]); } catch {}
    return c.json({ success: false, error: "Could not save channel avatar; please retry" }, 409);
  }
  if (oldKey && oldKey !== storagePath) {
    try { await storage.deleteFiles([oldKey]); } catch {}
  }
  await purgeEdgeCache(c, ["/api/app-config"]);
  return c.json({ success: true, data: updated });
});

// DELETE /api/admin/announcement-channel/avatar - Clear Home Announcements Channel avatar
adminRoutes.delete("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email))) {
    return c.json({ success: false, error: "Missing send_broadcasts or config permission" }, 403);
  }
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const oldKey = extractStorageAvatarKey(prev.announcementChannelAvatarUrl, "channel-avatars/");
  const updated = normalizeAppConfigObject({
    ...prev,
    announcement_channel_avatar_url: "",
    announcement_channel_avatar_emoji: "",
  });
  const patch = {
    announcement_channel_avatar_url: "",
    announcementChannelAvatarUrl: "",
    announcement_channel_avatar_emoji: "",
    announcementChannelAvatarEmoji: "",
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_DELETED",
    description: "Cleared Announcements channel avatar",
    targetType: "app_content",
    targetId: "app_config",
  });
  await runBatch(db, [saveStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/app-config"]);
  if (oldKey) {
    try { await new AssetStorage(c.env).deleteFiles([oldKey]); } catch {}
  }
  return c.json({ success: true, data: updated });
});

function validateFloatingLinkUrl(rawUrl: string): { valid: boolean; error?: string; cleanUrl: string } {
  const trimmed = rawUrl.trim();
  if (!trimmed) {
    return { valid: true, cleanUrl: "" };
  }

  if (trimmed.length > 500) {
    return { valid: false, error: "URL exceeds maximum length of 500 characters", cleanUrl: "" };
  }

  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return { valid: false, error: "Invalid URL format", cleanUrl: "" };
  }

  if (parsed.protocol !== "https:") {
    return { valid: false, error: "Only HTTPS URLs are allowed", cleanUrl: "" };
  }

  if (parsed.username || parsed.password) {
    return { valid: false, error: "Embedded credentials are not allowed", cleanUrl: "" };
  }

  return { valid: true, cleanUrl: parsed.toString() };
}

// GET /api/admin/floating-link
adminRoutes.get("/floating-link", requirePermission("manage_content"), async (c) => {
  const db = c.env.DB;
  try {
    const row = await db.prepare("SELECT body FROM app_content WHERE id = 'floating_link'").first<{ body: string }>();
    if (!row || !row.body) {
      return c.json({ success: true, data: { url: "", x: null, y: null }, url: "" });
    }
    let url = "";
    let x: number | null = null;
    let y: number | null = null;
    const trimmed = row.body.trim();
    if (trimmed.startsWith("{")) {
      try {
        const parsed = JSON.parse(trimmed);
        url = typeof parsed.url === "string" ? parsed.url.trim() : "";
        x = typeof parsed.x === "number" && !isNaN(parsed.x) ? parsed.x : null;
        y = typeof parsed.y === "number" && !isNaN(parsed.y) ? parsed.y : null;
      } catch {
        url = trimmed;
      }
    } else {
      url = trimmed;
    }
    return c.json({ success: true, data: { url, x, y }, url, x, y });
  } catch (err: any) {
    return c.json({ success: false, error: err.message }, 500);
  }
});

// PUT /api/admin/floating-link
adminRoutes.put("/floating-link", requirePermission("manage_content"), async (c) => {
  const body = await c.req.json().catch(() => ({}));

  const db = c.env.DB;
  let existingUrl = "";
  let existingX: number | null = null;
  let existingY: number | null = null;
  try {
    const existingRow = await db.prepare("SELECT body FROM app_content WHERE id = 'floating_link'").first<{ body: string }>();
    if (existingRow?.body) {
      const trimmed = existingRow.body.trim();
      if (trimmed.startsWith("{")) {
        try {
          const parsed = JSON.parse(trimmed);
          existingUrl = typeof parsed.url === "string" ? parsed.url.trim() : "";
          existingX = typeof parsed.x === "number" && !isNaN(parsed.x) ? parsed.x : null;
          existingY = typeof parsed.y === "number" && !isNaN(parsed.y) ? parsed.y : null;
        } catch {
          existingUrl = trimmed;
        }
      } else {
        existingUrl = trimmed;
      }
    }
  } catch {}

  let rawUrl = body.url !== undefined ? String(body.url).trim() : (body.link !== undefined ? String(body.link).trim() : existingUrl);
  if (rawUrl && !rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
    rawUrl = `https://${rawUrl}`;
  }
  const validation = validateFloatingLinkUrl(rawUrl);
  if (!validation.valid) {
    return c.json({ success: false, error: validation.error }, 400);
  }

  let newX: number | null = existingX;
  if (typeof body.x === "number" && !isNaN(body.x)) {
    newX = Math.max(0, Math.min(1, body.x));
  } else if (body.x === null) {
    newX = null;
  }

  let newY: number | null = existingY;
  if (typeof body.y === "number" && !isNaN(body.y)) {
    newY = Math.max(0, Math.min(1, body.y));
  } else if (body.y === null) {
    newY = null;
  }

  const cleanUrl = validation.cleanUrl || "";
  if (!cleanUrl && newX === null && newY === null) {
    const user = c.get("user");
    const deleteStmt = db.prepare("DELETE FROM app_content WHERE id = 'floating_link'");
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "FLOATING_LINK_UPDATED",
      description: "Cleared floating link",
      targetType: "app_content",
      targetId: "floating_link",
    });
    await runBatch(db, [deleteStmt, auditStmt]);
    return c.json({ success: true, data: { url: "", x: null, y: null }, url: "", x: null, y: null });
  }

  const user = c.get("user");
  const updatedBy = user?.email || "admin";
  const now = Date.now();
  const payload = JSON.stringify({ url: cleanUrl, x: newX, y: newY });

  try {
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('floating_link', 'Floating Link', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = excluded.body, updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(payload, now, updatedBy);

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "FLOATING_LINK_UPDATED",
      description: `Updated floating link to '${cleanUrl}'`,
      targetType: "app_content",
      targetId: "floating_link",
      metadata: { url: cleanUrl, x: newX, y: newY },
    });

    await runBatch(db, [saveStmt, auditStmt]);

    return c.json({ success: true, data: { url: cleanUrl, x: newX, y: newY }, url: cleanUrl, x: newX, y: newY });
  } catch (err: any) {
    return c.json({ success: false, error: err.message }, 500);
  }
});

// ============================================================================
// Admin Premium Management Routes
// ============================================================================

// GET /api/admin/premium/config - Get current premium plan & payment configuration
adminRoutes.get("/premium/config", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const config = await getPremiumConfig(db);
  // Legacy D1 signing values are retired and must not be sent to clients.
  const { webhook_secret: _retiredWebhookSecret, ...safeConfig } = config;
  let benefits: string[] = [];
  try {
    benefits = JSON.parse(config.benefits_json);
  } catch (_e) {
    benefits = [
      "Access to all eligible tests",
      "Unlimited eligible reattempts",
      "No normal 3-attempt restriction while Premium is active"
    ];
  }
  return c.json({
    success: true,
    data: {
      ...safeConfig,
      isEnabled: Boolean(config.is_enabled),
      isLifetime: Boolean(config.is_lifetime),
      qrEnabled: Boolean(config.qr_enabled),
      upiEnabled: Boolean(config.upi_enabled),
      benefits
    }
  });
});

// PUT /api/admin/premium/config - Update premium plan & payment configuration
adminRoutes.put("/premium/config", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const parsed: unknown = await c.req.json().catch(() => null);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return c.json({ success: false, error: "A complete premium configuration object is required" }, 400);
  }
  const body = parsed as Record<string, unknown>;
  // This is the existing Android full-config PUT, not a default-reset or coercion API.
  // Bounds match the shipped admin editor; entitlement/payment policy is unchanged.
  const integerInRange = (value: unknown, min: number, max: number): value is number =>
    typeof value === "number" && Number.isSafeInteger(value) && value >= min && value <= max;
  const nonblank = (value: unknown): value is string => typeof value === "string" && value.trim().length > 0;
  if (!["isEnabled", "isLifetime", "qrEnabled", "upiEnabled"].every(key => typeof body[key] === "boolean") ||
      !integerInRange(body.priceInr, 1, 1000000) || !integerInRange(body.durationDays, 1, 3650) ||
      !integerInRange(body.sessionExpiryMinutes, 1, 1440) ||
      !nonblank(body.planName) || body.planName.trim().length > 100 ||
      typeof body.currency !== "string" || body.currency.trim().toUpperCase() !== "INR" ||
      !nonblank(body.description) || !nonblank(body.merchantVpa) || !nonblank(body.merchantName) ||
      !Array.isArray(body.benefits) || !body.benefits.every(nonblank)) {
    return c.json({ success: false, error: "Invalid or incomplete premium configuration" }, 400);
  }
  const now = Date.now();
  const updatedBy = user?.email || "admin";
  const isEnabled = body.isEnabled ? 1 : 0;
  const planName = body.planName.trim();
  const priceInr = body.priceInr;
  const currency = body.currency.trim().toUpperCase();
  const durationDays = body.durationDays;
  const isLifetime = body.isLifetime ? 1 : 0;
  const description = body.description.trim();
  const benefitsJson = JSON.stringify(body.benefits);
  const qrEnabled = body.qrEnabled ? 1 : 0;
  const upiEnabled = body.upiEnabled ? 1 : 0;
  const sessionExpiryMinutes = body.sessionExpiryMinutes;
  const merchantVpa = body.merchantVpa.trim();
  const merchantName = body.merchantName.trim();
  // The webhook signing key is managed only as a Cloudflare Worker secret.
  // The legacy database column stays empty for migration compatibility.
  const webhookSecret = "";

  const configStmt = db
    .prepare(
      `INSERT INTO premium_config (
         id, is_enabled, plan_name, price_inr, currency, duration_days, is_lifetime,
         description, benefits_json, qr_enabled, upi_enabled, session_expiry_minutes,
         merchant_vpa, merchant_name, webhook_secret, updated_at, updated_by
       ) VALUES ('default', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         is_enabled = excluded.is_enabled,
         plan_name = excluded.plan_name,
         price_inr = excluded.price_inr,
         currency = excluded.currency,
         duration_days = excluded.duration_days,
         is_lifetime = excluded.is_lifetime,
         description = excluded.description,
         benefits_json = excluded.benefits_json,
         qr_enabled = excluded.qr_enabled,
         upi_enabled = excluded.upi_enabled,
         session_expiry_minutes = excluded.session_expiry_minutes,
         merchant_vpa = excluded.merchant_vpa,
         merchant_name = excluded.merchant_name,
         webhook_secret = excluded.webhook_secret,
         updated_at = excluded.updated_at,
         updated_by = excluded.updated_by`
    )
    .bind(
      isEnabled,
      planName,
      priceInr,
      currency,
      durationDays,
      isLifetime,
      description,
      benefitsJson,
      qrEnabled,
      upiEnabled,
      sessionExpiryMinutes,
      merchantVpa,
      merchantName,
      webhookSecret,
      now,
      updatedBy
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_CONFIG_UPDATED",
    description: `Updated premium configuration (${planName}, ₹${priceInr})`,
    targetType: "premium_config",
    targetId: "default",
    metadata: { planName, priceInr, currency, durationDays, isLifetime: Boolean(isLifetime) },
  });

  const results = await runBatch(db, [configStmt, auditStmt]);
  if (results.length !== 2 || results.some(result => result?.success === false || result?.meta?.changes !== 1)) {
    return c.json({ success: false, error: "Premium configuration write was not confirmed" }, 500);
  }
  return c.json({ success: true });
});

// GET /api/admin/premium/transactions - List all payment orders / transactions
adminRoutes.get("/premium/transactions", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const limit = parseInt(c.req.query("limit") || "100", 10);
  const statusFilter = c.req.query("status") || "";

  let query = "SELECT * FROM premium_orders";
  const params: any[] = [];
  if (statusFilter) {
    query += " WHERE status = ?";
    params.push(statusFilter.toUpperCase());
  }
  query += " ORDER BY created_at DESC LIMIT ?";
  params.push(limit);

  const stmt = db.prepare(query);
  const { results } = await (params.length === 1 ? stmt.bind(params[0]) : stmt.bind(params[0], params[1])).all<PremiumOrderRow>();

  return c.json({
    success: true,
    data: (results || []).map((o) => ({
      orderId: o.id,
      userId: o.user_id,
      userEmail: o.user_email,
      planId: o.plan_id,
      planName: o.plan_name,
      amount: o.amount,
      currency: o.currency,
      durationDays: o.duration_days,
      isLifetime: Boolean(o.is_lifetime),
      paymentMethod: o.payment_method,
      providerOrderId: o.provider_order_id,
      providerPaymentId: o.provider_payment_id,
      status: o.status,
      createdAt: o.created_at,
      expiresAt: o.expires_at,
      paidAt: o.paid_at
    }))
  });
});

// GET /api/admin/premium/users - List premium users
adminRoutes.get("/premium/users", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();

  const { results } = await db
    .prepare(
      `SELECT pe.*, u.email as user_email, u.display_name
       FROM premium_entitlements pe
       LEFT JOIN users u ON pe.user_id = u.id
       ORDER BY pe.updated_at DESC LIMIT 200`
    )
    .all<any>();

  const list = (results || []).map((r) => {
    const isExpired = r.is_lifetime === 0 && r.expires_at !== null && r.expires_at <= now;
    return {
      userId: r.user_id,
      email: r.user_email || "",
      displayName: r.display_name || "Student",
      planId: r.plan_id,
      planName: r.plan_name,
      paymentOrderId: r.payment_order_id,
      providerPaymentId: r.payment_provider_id,
      activatedAt: r.activated_at,
      expiresAt: r.expires_at,
      isLifetime: Boolean(r.is_lifetime),
      status: isExpired ? "EXPIRED" : r.status,
      source: r.source,
      createdAt: r.created_at,
      updatedAt: r.updated_at
    };
  });

  return c.json({ success: true, data: list });
});

// POST /api/admin/premium/users/grant - Manually grant Premium (marked ADMIN_GRANTED)
adminRoutes.post("/premium/users/grant", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userIdOrEmail = String(body.userIdOrEmail || body.userId || "").trim();
  const isLifetime = Boolean(body.isLifetime);

  if (!userIdOrEmail) {
    return c.json({ success: false, error: "userId or email is required" }, 400);
  }

  // 1. Validate planName
  let planName = typeof body.planName === "string" ? body.planName.trim() : "Admin Premium Access";
  if (!planName) planName = "Admin Premium Access";
  if (planName.length > 100) {
    return c.json({ success: false, error: "planName cannot exceed 100 characters" }, 400);
  }

  // 2. Validate durationDays and lifetime confirmation
  let durationDays = 30;
  if (isLifetime) {
    if (body.confirmLifetime !== true) {
      return c.json(
        {
          success: false,
          error: "Explicit confirmation (confirmLifetime: true) is required to grant lifetime premium access",
        },
        400
      );
    }
    durationDays = 0;
  } else {
    const rawDays = body.durationDays;
    if (rawDays === undefined || rawDays === null || rawDays === "") {
      return c.json({ success: false, error: "durationDays is required when isLifetime is false" }, 400);
    }
    const parsedDays = Number(rawDays);
    if (!Number.isInteger(parsedDays) || isNaN(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
      return c.json({ success: false, error: "durationDays must be an integer between 1 and 3650" }, 400);
    }
    durationDays = parsedDays;
  }

  // Resolve user UID if email was passed
  let targetUid = userIdOrEmail;
  if (userIdOrEmail.includes("@")) {
    const userRow = await db.prepare("SELECT id FROM users WHERE LOWER(email) = LOWER(?)").bind(userIdOrEmail).first<{ id: string }>();
    if (!userRow) {
      return c.json({ success: false, error: `User with email ${userIdOrEmail} not found` }, 404);
    }
    targetUid = userRow.id;
  } else {
    const userRow = await db.prepare("SELECT id FROM users WHERE id = ?").bind(targetUid).first<{ id: string }>();
    if (!userRow) {
      return c.json({ success: false, error: `User '${targetUid}' not found` }, 404);
    }
  }

  const entitlement = await activateUserPremium(
    db,
    targetUid,
    "admin_grant",
    planName,
    `ADMIN_${Date.now()}`,
    user.email || "admin",
    durationDays,
    isLifetime,
    "ADMIN_GRANTED",
    {
      user,
      options: {
        actionType: "PREMIUM_GRANTED",
        description: `Granted ${isLifetime ? "Lifetime" : `${durationDays}d`} premium to user '${targetUid}'`,
        targetType: "user",
        targetId: targetUid,
        metadata: { planName, durationDays, isLifetime },
      },
    }
  );

  return c.json({ success: true, data: entitlement });
});

// POST /api/admin/premium/users/extend - Extend existing Premium expiry
adminRoutes.post("/premium/users/extend", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();

  if (!userId) {
    return c.json({ success: false, error: "userId is required" }, 400);
  }

  const rawAdditionalDays = body.additionalDays;
  if (rawAdditionalDays === undefined || rawAdditionalDays === null || rawAdditionalDays === "") {
    return c.json({ success: false, error: "additionalDays is required" }, 400);
  }
  const parsedDays = Number(rawAdditionalDays);
  if (!Number.isInteger(parsedDays) || isNaN(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
    return c.json({ success: false, error: "additionalDays must be an integer between 1 and 3650" }, 400);
  }
  const additionalDays = parsedDays;

  const existing = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>();

  if (!existing) {
    return c.json({ success: false, error: "User has no existing premium entitlement" }, 404);
  }

  if (existing.is_lifetime === 1) {
    return c.json({ success: false, error: "User already has Lifetime Premium" }, 409);
  }

  const now = Date.now();
  const baseTime = (existing.expires_at && existing.expires_at > now) ? existing.expires_at : now;
  const newExpiresAt = baseTime + additionalDays * 86400000;

  const updateStmt = db
    .prepare("UPDATE premium_entitlements SET expires_at = ?, status = 'ACTIVE', updated_at = ? WHERE user_id = ?")
    .bind(newExpiresAt, now, userId);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_EXTENDED",
    description: `Extended premium for user '${userId}' by ${additionalDays} days`,
    targetType: "user",
    targetId: userId,
    metadata: { additionalDays, newExpiresAt },
  });

  await runBatch(db, [updateStmt, auditStmt]);

  return c.json({ success: true, data: { userId, expiresAt: newExpiresAt } });
});

// POST /api/admin/premium/users/revoke - Revoke Premium
adminRoutes.post("/premium/users/revoke", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();

  if (!userId) {
    return c.json({ success: false, error: "userId is required" }, 400);
  }

  const existing = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>();

  if (!existing) {
    return c.json({ success: false, error: "User has no existing premium entitlement" }, 404);
  }

  const now = Date.now();
  const revokeStmt = db
    .prepare("UPDATE premium_entitlements SET status = 'REVOKED', updated_at = ? WHERE user_id = ?")
    .bind(now, userId);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_REVOKED",
    description: `Revoked premium for user '${userId}'`,
    targetType: "user",
    targetId: userId,
  });

  await runBatch(db, [revokeStmt, auditStmt]);

  return c.json({ success: true, data: { userId, status: "REVOKED" } });
});

// POST /api/admin/ai-health - Test AI connection per key slot and model chain (Rate-limited: 1 call per 10s)
adminRoutes.post("/ai-health", requirePermission("manage_questions"), async (c) => {
  const db = c.env.DB;
  const { limited, retryAfter } = await checkRateLimit(db, "rate:admin:ai-health", 1, 10);
  if (limited) {
    c.header("Retry-After", String(retryAfter));
    return c.json(
      {
        success: false,
        error: `AI health check rate limit exceeded. Please wait ${retryAfter}s before testing again.`,
      },
      429
    );
  }

  const candidateKeys = getGeminiApiKeys(c.env);
  const modelChain = getModelChain(c.env);
  const primaryModel = modelChain[0] || "gemini-3.5-flash-lite";

  if (candidateKeys.length === 0) {
    return c.json({
      success: true,
      data: {
        primaryModel,
        workingModel: null,
        slots: [],
      },
    });
  }

  const slots: Array<{
    slot: string;
    ok: boolean;
    latencyMs: number;
    providerStatus: string;
    message: string;
  }> = [];

  let primaryWorked = false;

  for (let i = 0; i < candidateKeys.length; i++) {
    const key = candidateKeys[i];
    const slotLabel = `Key ${i + 1}`;
    const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(primaryModel)}:generateContent`;
    const start = Date.now();
    let ok = false;
    let latencyMs = 0;
    let providerStatus = "UNKNOWN";
    let message = "";

    try {
      const res = await fetch(endpoint, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-goog-api-key": key,
        },
        body: JSON.stringify({
          contents: [{ parts: [{ text: "ping" }] }],
        }),
      });
      latencyMs = Date.now() - start;

      if (res.ok) {
        ok = true;
        providerStatus = "OK";
        message = "Healthy";
        primaryWorked = true;
      } else {
        const errText = await res.text();
        const classified = classifyGeminiError(res.status, errText, { keysToRedact: candidateKeys });
        providerStatus = classified.providerStatus || (res.status === 429 ? "RESOURCE_EXHAUSTED" : res.status === 404 ? "NOT_FOUND" : `HTTP_${res.status}`);
        message = classified.userFacingMessage;
      }
    } catch (e: any) {
      latencyMs = Date.now() - start;
      providerStatus = "NETWORK_ERROR";
      message = "Network connection failed";
    }

    slots.push({
      slot: slotLabel,
      ok,
      latencyMs,
      providerStatus,
      message,
    });
    if (db) {
      await trackGeminiCall(db, ok).catch(() => {});
    }
  }

  let workingModel: string | null = null;
  if (primaryWorked) {
    workingModel = primaryModel;
  } else {
    // If primary model failed across all slots, test fallback models in the chain
    fallbackSearch: for (let m = 1; m < modelChain.length; m++) {
      const testModel = modelChain[m];
      for (const key of candidateKeys) {
        try {
          const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(testModel)}:generateContent`;
          const res = await fetch(endpoint, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-goog-api-key": key,
            },
            body: JSON.stringify({
              contents: [{ parts: [{ text: "ping" }] }],
            }),
          });
          if (res.ok) {
            workingModel = testModel;
            if (db) {
              await trackGeminiCall(db, true).catch(() => {});
            }
            break fallbackSearch;
          } else if (db) {
            await trackGeminiCall(db, false).catch(() => {});
          }
        } catch {
          if (db) {
            await trackGeminiCall(db, false).catch(() => {});
          }
        }
      }
    }
  }

  return c.json({
    success: true,
    data: {
      primaryModel,
      workingModel,
      slots,
    },
  });
});

// GET /api/admin/api-usage - Truthful server-side API usage & cost monitor metrics
adminRoutes.get("/api-usage", requirePermission("view_analytics_logs"), async (c) => {
  const monthParam = c.req.query("month")?.trim();
  if (monthParam && !/^(\d{4})-(0[1-9]|1[0-2])$/.test(monthParam)) {
    return c.json({ success: false, error: "Query parameter 'month' must be in YYYY-MM format" }, 400);
  }

  try {
    const usage = await getMonthlyApiUsage(c.env.DB, monthParam);
    return c.json({ success: true, data: usage });
  } catch (err: any) {
    return c.json({ success: false, error: err.message || "Failed to retrieve monthly API usage" }, 500);
  }
});

// POST /api/admin/questions/reformat-explanation - Reformat question explanation with Gemini AI (rate-limited, sanitized)
adminRoutes.post("/questions/reformat-explanation", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const ip = c.req.header("cf-connecting-ip") || c.req.header("x-forwarded-for") || "unknown";

  // Rate limit: 20 calls per minute per user/IP
  const rl = await checkRateLimit(c.env.DB, `reformat:${user.uid || ip}`, 20, 60);
  if (rl.limited) {
    return c.json({ success: false, error: "Too many reformat requests. Please try again in a few moments." }, 429);
  }

  const rawBody = await c.req.json().catch(() => ({}));
  const validation = validateReformatInput(rawBody);
  if (!validation.valid || !validation.input) {
    return c.json({ success: false, error: validation.error || "Invalid reformat input" }, 400);
  }

  try {
    const reformattedExplanation = await reformatExplanationWithAi(c.env, validation.input);
    return c.json({
      success: true,
      data: { reformattedExplanation },
    });
  } catch (err: any) {
    const status = typeof err.statusCode === "number" ? err.statusCode : 502;
    return c.json({
      success: false,
      error: err.userFacingMessage || err.message || "AI reformat service is temporarily unavailable",
      errorCode: err.code || "REFORMAT_FAILED",
    }, status);
  }
});

// GET /api/admin/export/exams - Safe, chunked one-call export of exam content & questions (NO user/student PII)
adminRoutes.get("/export/exams", requirePermission("export_data"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");

  const offsetParam = c.req.query("offset");
  const limitParam = c.req.query("limit");

  let offset = 0;
  if (offsetParam !== undefined) {
    if (!/^\d+$/.test(offsetParam)) {
      return c.json({ success: false, error: "Query parameter 'offset' must be a non-negative integer" }, 400);
    }
    offset = parseInt(offsetParam, 10);
  }

  let limit = 50;
  if (limitParam !== undefined) {
    if (!/^[1-9]\d*$/.test(limitParam)) {
      return c.json({ success: false, error: "Query parameter 'limit' must be a positive integer between 1 and 100" }, 400);
    }
    limit = parseInt(limitParam, 10);
    if (limit > 100) limit = 100;
  }

  try {
    // 1. Get total exams and questions count
    const totalExamsRow = await db.prepare("SELECT COUNT(*) as count FROM exams").first<{ count: number }>();
    const totalQuestionsRow = await db.prepare("SELECT COUNT(*) as count FROM questions").first<{ count: number }>();
    const totalExams = totalExamsRow?.count || 0;
    const totalQuestions = totalQuestionsRow?.count || 0;

    // 2. Fetch exams for this chunk
    const { results: examRows } = await db
      .prepare("SELECT * FROM exams ORDER BY id ASC LIMIT ? OFFSET ?")
      .bind(limit, offset)
      .all<ExamRow>();

    const exams: ExamRow[] = examRows || [];

    // 3. Fetch questions for these exams
    const questionsByExam: Record<string, QuestionRow[]> = {};
    if (exams.length > 0) {
      const examIds = exams.map((e) => e.id);
      const placeholders = examIds.map(() => "?").join(",");
      const { results: questionRows } = await db
        .prepare(`SELECT * FROM questions WHERE exam_id IN (${placeholders}) ORDER BY exam_id ASC, id ASC`)
        .bind(...examIds)
        .all<QuestionRow>();

      for (const q of questionRows || []) {
        if (!questionsByExam[q.exam_id]) {
          questionsByExam[q.exam_id] = [];
        }
        questionsByExam[q.exam_id].push(q);
      }
    }

    // 4. Map to clean export structure containing NO student PII
    let chunkQuestionCount = 0;
    const mappedExams = exams.map((exam) => {
      const qList = questionsByExam[exam.id] || [];
      chunkQuestionCount += qList.length;

      return {
        id: exam.id,
        examName: exam.exam_name,
        category: exam.category || "Other",
        timeLimitMinutes: exam.time_limit_minutes,
        questionCount: qList.length,
        autoGenerationEnabled: Boolean(exam.auto_generation_enabled),
        autoGenTime: exam.auto_gen_time || "00:00",
        generationPrompt: exam.generation_prompt || "",
        syllabusFileName: exam.syllabus_file_name || "",
        syllabusUrl: exam.syllabus_url || "",
        questions: qList.map((q) => ({
          id: q.id,
          examId: q.exam_id,
          questionText: q.question_text,
          optionA: q.option_a,
          optionB: q.option_b,
          optionC: q.option_c,
          optionD: q.option_d,
          correctAnswer: q.correct_answer,
          explanation: q.explanation || "",
          topic: q.topic || "",
          questionTextHi: q.question_text_hi || "",
          optionAHi: q.option_a_hi || "",
          optionBHi: q.option_b_hi || "",
          optionCHi: q.option_c_hi || "",
          optionDHi: q.option_d_hi || "",
          explanationHi: q.explanation_hi || "",
        })),
      };
    });

    // 5. Audit log recorded server-side
    await recordAdminAction(db, user, {
      actionType: "EXAM_EXPORTED",
      description: `Exported backup of ${mappedExams.length} exams and ${chunkQuestionCount} questions (offset ${offset}, limit ${limit})`,
      targetType: "system",
      targetId: "export_exams",
      metadata: {
        offset,
        limit,
        examCount: mappedExams.length,
        questionCount: chunkQuestionCount,
        totalExams,
        totalQuestions,
      },
    });

    const hasMore = offset + mappedExams.length < totalExams;

    return c.json({
      success: true,
      data: {
        exams: mappedExams,
        pagination: {
          offset,
          limit,
          totalExams,
          totalQuestions,
          hasMore,
        },
      },
    });
  } catch (err: any) {
    return c.json({ success: false, error: err.message || "Failed to assemble exam export" }, 500);
  }
});

// POST /api/admin/telegram/setup-webhook - One-time Owner registration of Telegram Bot webhook & Mini App menu button
adminRoutes.post("/telegram/setup-webhook", async (c) => {
  const user = c.get("user");
  if (!isOwnerEmail(user?.email)) {
    return c.json({ success: false, error: "Forbidden: Owner access required" }, 403);
  }
  const token = String(c.env.TELEGRAM_BOT_TOKEN || "").trim();
  if (!token) {
    return c.json({ success: false, error: "TELEGRAM_BOT_TOKEN is not configured" }, 400);
  }

  const body = await c.req.json().catch(() => ({}));
  const reqOrigin = new URL(c.req.url).origin;
  const customBaseUrl = typeof body?.baseUrl === "string" ? body.baseUrl.trim().replace(/\/+$/, "") : "";
  const origin = customBaseUrl && customBaseUrl.startsWith("https://") ? customBaseUrl : reqOrigin;
  const webhookUrl = `${origin}/api/telegram/webhook`;
  const miniAppUrl = `${origin}/admin-miniapp`;
  const secretToken = String(c.env.TELEGRAM_WEBHOOK_SECRET || "").trim();

  const webhookResult = await callTelegramBotApi(c.env, "setWebhook", {
    url: webhookUrl,
    ...(secretToken ? { secret_token: secretToken } : {}),
    allowed_updates: ["message", "callback_query"],
  });

  if (!webhookResult || webhookResult.ok !== true) {
    return c.json(
      {
        success: false,
        error: "Telegram setWebhook API call failed",
        telegramResponse: webhookResult,
      },
      502
    );
  }

  const [menuResult, commandsResult] = await Promise.all([
    callTelegramBotApi(c.env, "setChatMenuButton", {
      menu_button: {
        type: "web_app",
        text: "⚙️ Eve Admin",
        web_app: { url: miniAppUrl },
      },
    }),
    callTelegramBotApi(c.env, "setMyCommands", {
      commands: [
        { command: "admin", description: "Open Admin Control Center menu" },
        { command: "status", description: "Live stats & AI provider status" },
        { command: "generate", description: "AI generate draft test (/generate <exam>)" },
        { command: "assemble", description: "0ms assemble bank test (/assemble <exam>)" },
        { command: "model", description: "Set AI provider & model (/model <p> <m>)" },
        { command: "maintenance", description: "Toggle maintenance (/maintenance on|off)" },
        { command: "broadcast", description: "Send broadcast (/broadcast Title | Msg)" },
      ],
    }),
  ]);

  await recordAdminAction(c.env.DB, user, {
    actionType: "TELEGRAM_WEBHOOK_CONFIGURED",
    description: `Registered Telegram webhook (${webhookUrl}) and Mini App (${miniAppUrl})`,
    targetType: "system",
    targetId: "telegram_bot",
    metadata: { webhookUrl, miniAppUrl, hasSecretToken: Boolean(secretToken) },
  });

  return c.json({
    success: true,
    data: {
      webhookUrl,
      miniAppUrl,
      secretTokenConfigured: Boolean(secretToken),
      webhookResult,
      menuResult,
      commandsResult,
    },
  });
});

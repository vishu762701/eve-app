// ============================================================================
// Authentication & Admin Authorization Middleware
// ============================================================================

import { Context, Next } from "hono";
import { AdminRight, getAdminPermissions, hasStudentJwtSecret, isUserAdmin, peekJwtAlgorithm, verifyFirebaseIdToken, verifyStudentSessionToken } from "../auth";
import { AuthUser, Env } from "../types";
import { isMaintenanceWindowActive, readAppConfig } from "../util/appConfig";
import { shouldEmitThrottledEvent } from "../util/performanceMetrics";

const LAST_ACTIVE_THROTTLE_MS = 120_000;

function shouldEmitLastActiveUpdate(db: D1Database | undefined, uid: string, nowMs: number): boolean {
  if (!db || !uid) return false;
  return shouldEmitThrottledEvent(db, `la:${uid}`, LAST_ACTIVE_THROTTLE_MS, nowMs);
}

export type MaintenanceRoutePolicy = "ALLOW" | "BLOCK" | "ACTIVE_ATTEMPT_ONLY";

export function getStudentMaintenanceRoutePolicy(
  path: string,
  method: string = "GET"
): MaintenanceRoutePolicy {
  const cleanMethod = (method || "GET").toUpperCase();

  // 1. Explicitly ALLOW: health, diagnostics, app-config, sync, legal, verified admin routes, MCP, OAuth, Telegram webhooks
  if (
    path === "/api/health" ||
    path.startsWith("/api/health/") ||
    path.startsWith("/api/diag/") ||
    path === "/api/app-config" ||
    path === "/api/sync" ||
    path.startsWith("/api/sync/") ||
    path === "/legal" ||
    path.startsWith("/legal/") ||
    path === "/api/admin" ||
    path.startsWith("/api/admin/") ||
    path === "/mcp" ||
    path.startsWith("/mcp/") ||
    path.startsWith("/oauth/") ||
    path.startsWith("/.well-known/") ||
    path === "/admin-miniapp" ||
    path === "/api/telegram/webhook" ||
    path.startsWith("/api/telegram/miniapp/")
  ) {
    return "ALLOW";
  }

  // 2. Explicitly ALLOW: Auth routes (while /api/users/sync and /api/auth/sync remain guarded under maintenance)
  if (
    path === "/api/auth/me" ||
    path === "/api/auth/telegram-student-session" ||
    path === "/api/auth/fcm-token" ||
    path === "/api/users/fcm-token" ||
    path === "/api/auth/presence" ||
    path === "/api/users/presence" ||
    path === "/api/auth/profile" ||
    path === "/api/users/profile" ||
    path === "/api/users/avatar" ||
    path === "/api/auth/username/check" ||
    path === "/api/users/username/check" ||
    path === "/api/auth/account" ||
    path === "/api/users/account"
  ) {
    return "ALLOW";
  }

  // 3. Explicitly ALLOW: Payment webhooks, Play RTDN/verify, order status verification, and entitlement status
  if (
    path === "/api/premium/webhook" ||
    path === "/api/premium/play/rtdn" ||
    path === "/api/premium/play/verify" ||
    path === "/api/premium/status" ||
    /^\/api\/premium\/orders\/[^/]+\/status$/.test(path)
  ) {
    return "ALLOW";
  }

  // 4. Explicitly ALLOW: Read-only media, avatar, syllabus, and public content reads
  if (
    cleanMethod === "GET" &&
    (path === "/api/floating-link" ||
      path === "/api/typography/published" ||
      path.startsWith("/api/app-content/") ||
      path === "/api/announcement-channel/avatar" ||
      path === "/api/maintenance/avatar" ||
      path.startsWith("/api/emoji/assets/") ||
      (path.startsWith("/api/banners/") && (path.endsWith("/media") || path.endsWith("/poster"))) ||
      (path.startsWith("/api/broadcasts/") && path.endsWith("/media")) ||
      (path.startsWith("/api/exams/") && (path.endsWith("/avatar") || path.endsWith("/syllabus"))) ||
      (path.startsWith("/api/generated-tests/") && path.endsWith("/avatar")) ||
      (path.startsWith("/api/users/") && path.endsWith("/avatar")) ||
      (path.startsWith("/api/rooms/") && path.endsWith("/media") && !path.includes("/messages/")))
  ) {
    return "ALLOW";
  }

  // 5. ACTIVE_ATTEMPT_ONLY: Permit continuation/submission only for an authenticated user's existing IN_PROGRESS attempt
  if (
    path === "/api/attempts/start" ||
    path === "/api/attempts/pause" ||
    path === "/api/attempts/resume" ||
    path === "/api/attempts/submit" ||
    path === "/api/attempts/heartbeat" ||
    path === "/api/attempts/autosave" ||
    path === "/api/attempts/sessions" ||
    /^\/api\/attempts\/sessions\/[^/]+$/.test(path)
  ) {
    return "ACTIVE_ATTEMPT_ONLY";
  }

  // 6. Default fail-closed: BLOCK all other student API endpoints during Full-App maintenance
  return "BLOCK";
}

export function isStudentMaintenanceGuardedPath(path: string, method: string = "GET"): boolean {
  return getStudentMaintenanceRoutePolicy(path, method) !== "ALLOW";
}

async function hasActiveInFlightAttempt(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  user: AuthUser,
  path: string
): Promise<boolean> {
  const db = c.env.DB;
  if (!db || !user?.uid) return false;

  if (path === "/api/attempts/sessions") {
    const row = await db
      .prepare(
        `SELECT 1 AS ok FROM attempt_sessions
         WHERE user_id = ? AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED', 'IN_PROGRESS')
         LIMIT 1`
      )
      .bind(user.uid)
      .first<{ ok: number }>();
    return Boolean(row);
  }

  let body: Record<string, any> | null = null;
  try {
    if (c.req.raw && typeof c.req.raw.clone === "function") {
      body = (await c.req.raw.clone().json().catch(() => null)) as Record<string, any> | null;
    }
  } catch {
    body = null;
  }

  const rawExamId = typeof body?.examId === "string" ? body.examId.trim() : "";
  const clientAttemptId = typeof body?.clientAttemptId === "string" ? body.clientAttemptId.trim() : "";

  if (path === "/api/attempts/submit" && clientAttemptId) {
    const submitted = await db
      .prepare(
        "SELECT 1 AS ok FROM attempts WHERE user_id = ? AND (client_attempt_id = ? OR server_session_id = ?) LIMIT 1"
      )
      .bind(user.uid, clientAttemptId, clientAttemptId)
      .first<{ ok: number }>();
    if (submitted) return true;
  }

  if (rawExamId) {
    let resolvedExamKey = rawExamId;
    if (!rawExamId.includes("__")) {
      const direct = await db
        .prepare("SELECT exam_id FROM generated_tests WHERE id = ?")
        .bind(rawExamId)
        .first<{ exam_id: string }>();
      if (direct?.exam_id) {
        resolvedExamKey = `${direct.exam_id}__${rawExamId}`;
      }
    }

    const activeByKey = await db
      .prepare(
        `SELECT id FROM attempt_sessions
         WHERE (id = ? OR id = ?) AND user_id = ?
           AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED', 'IN_PROGRESS')
         LIMIT 1`
      )
      .bind(`${user.uid}_${resolvedExamKey}`, `${user.uid}_${rawExamId}`, user.uid)
      .first<{ id: string }>();
    if (activeByKey) return true;
  }

  if (clientAttemptId) {
    const activeByInstance = await db
      .prepare(
        `SELECT id FROM attempt_sessions
         WHERE user_id = ? AND session_instance_id = ?
           AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED', 'IN_PROGRESS')
         LIMIT 1`
      )
      .bind(user.uid, clientAttemptId)
      .first<{ id: string }>();
    if (activeByInstance) return true;
  }

  return false;
}

async function recordSecurityEvent(
  db: D1Database | undefined,
  operation: string,
  category: "AUTHENTICATION" | "AUTHORIZATION",
  status: number,
  path: string,
  detail: string
) {
  if (!db || !path.startsWith("/api/admin")) return;
  try {
    const safePath = path.slice(0, 80);
    const safeDetail = detail.slice(0, 80);
    const stmt = db
      .prepare(
        "INSERT INTO operation_events (id, operation, timestamp, category, status, retryable, correlation_id) VALUES (?, ?, ?, ?, ?, 0, ?)"
      )
      .bind(crypto.randomUUID(), operation, Date.now(), category, status, `path=${safePath}|${safeDetail}`);
    if (typeof stmt?.run === "function") {
      await stmt.run().catch(() => {});
    }
  } catch {
    // Telemetry must never fail or alter an auth response.
  }
}

export async function enforceStudentMaintenanceMode(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  user: AuthUser,
  path: string
) {
  const policy = getStudentMaintenanceRoutePolicy(path, c.req.method);
  if (policy === "ALLOW") {
    return null;
  }

  let config: Awaited<ReturnType<typeof readAppConfig>>;
  try {
    config = await readAppConfig(c.env.DB);
  } catch {
    // Never return MAINTENANCE_ACTIVE if D1 itself fails to read config.
    return null;
  }

  const bypass = Boolean(user?.isAdmin && config.maintenanceAdminBypass);
  if (bypass || !isMaintenanceWindowActive(config)) {
    return null;
  }

  if (policy === "ACTIVE_ATTEMPT_ONLY") {
    try {
      if (await hasActiveInFlightAttempt(c, user, path)) {
        return null;
      }
    } catch {
      // Do not falsely return MAINTENANCE_ACTIVE if D1 fails during session verification.
      return null;
    }
  }

  const serverNow = Date.now();
  const endAt = config.maintenanceEndAt > 0 ? config.maintenanceEndAt : 0;
  c.header("Cache-Control", "no-store");
  if (endAt > serverNow) {
    c.header("Retry-After", String(Math.max(1, Math.ceil((endAt - serverNow) / 1000))));
  }
  return c.json(
    {
      success: false,
      code: "MAINTENANCE_ACTIVE",
      error: config.maintenanceMessage,
      maintenanceMessage: config.maintenanceMessage,
      eta: config.maintenanceEta || "",
      endAt,
      serverNow,
      bannerType: config.maintenanceBannerType || "info",
      maintenanceTimerStyle: config.maintenanceTimerStyle || "minimal_bold",
    },
    503
  );
}

export async function authMiddleware(c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>, next: Next) {
  const path = c.req.path;
  const method = c.req.method;

  // Public allowlist - read-only / diagnostic endpoints handled with their own auth
  if (
    (path === "/api/health" && method === "GET") ||
    path.startsWith("/api/health/") ||
    path.startsWith("/api/diag/") ||
    path === "/api/app-config" ||
    path === "/api/floating-link" ||
    (path === "/api/premium/plan" && method === "GET") ||
    path === "/api/premium/webhook" ||
    (path === "/api/premium/play/rtdn" && method === "POST") ||
    (path === "/api/telegram/webhook" && method === "POST") ||
    (path === "/admin-miniapp" && method === "GET") ||
    path.startsWith("/api/telegram/miniapp/") ||
    (path.startsWith("/api/app-content/") && method === "GET") ||
    (path === "/api/banners" && method === "GET") ||
    (path.startsWith("/api/banners/") && (path.endsWith("/media") || path.endsWith("/poster")) && method === "GET") ||
    (path === "/api/typography/published" && method === "GET") ||
    (path.startsWith("/api/exams/") && (path.endsWith("/avatar") || path.endsWith("/syllabus")) && method === "GET") ||
    (path.startsWith("/api/generated-tests/") && path.endsWith("/avatar") && method === "GET") ||
    (path.startsWith("/api/users/") && path.endsWith("/avatar") && method === "GET") ||
    (path.startsWith("/api/rooms/") && path.endsWith("/media") && !path.includes("/messages/") && method === "GET") ||
    (path === "/api/announcement-channel/avatar" && method === "GET") ||
    (path === "/api/maintenance/avatar" && method === "GET") ||
    (path === "/api/auth/telegram-student-session" && method === "POST")
  ) {
    return next();
  }

  const authHeader = c.req.header("Authorization");
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "missing_bearer");
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Missing or malformed Authorization header" }, 401);
  }

  const token = authHeader.substring(7).trim();
  if (!token || /\s/.test(token)) {
    await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "empty_bearer");
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Empty or malformed Bearer token" }, 401);
  }

  let user: AuthUser;
  const alg = peekJwtAlgorithm(token);
  try {
    if (alg === "HS256") {
      if (!hasStudentJwtSecret(c.env)) {
        return c.json(
          {
            success: false,
            code: "SESSION_SIGNING_UNAVAILABLE",
            error: "Student session verification is temporarily unavailable.",
          },
          503
        );
      }
      user = await verifyStudentSessionToken(token, c.env);
    } else if (alg === "RS256") {
      user = await verifyFirebaseIdToken(token, c.env.FIREBASE_PROJECT_ID);
      user.tokenType = "firebase";
    } else {
      await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "unsupported_alg");
      return c.json({ success: false, code: "AUTH_REQUIRED", error: "Invalid or expired authentication. Please sign in again." }, 401);
    }
  } catch {
    await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "invalid_token");
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Invalid or expired authentication. Please sign in again." }, 401);
  }
  try {
    // Double check dynamic admin list from D1 (strictly restricted to verified Google Firebase tokens)
    const isAdmin =
      user.tokenType === "firebase" &&
      user.emailVerified === true &&
      Boolean(user.email && user.email.trim()) &&
      await isUserAdmin(c.env.DB, user.email, c.env);
    user.isAdmin = isAdmin;

    let disabledRow: { disabled?: number; suspension_reason?: string } | null = null;
    try {
      disabledRow = await c.env.DB
        .prepare("SELECT disabled, COALESCE(suspension_reason, '') AS suspension_reason FROM users WHERE id = ?")
        .bind(user.uid)
        .first<{ disabled?: number; suspension_reason?: string }>();
    } catch (disabledErr: any) {
      if (!/no such column/i.test(String(disabledErr?.message || disabledErr || ""))) {
        throw disabledErr;
      }
      disabledRow = await c.env.DB
        .prepare("SELECT disabled FROM users WHERE id = ?")
        .bind(user.uid)
        .first<{ disabled?: number }>();
    }
    if (disabledRow?.disabled === 1) {
      const reason = String(disabledRow.suspension_reason || "").trim();
      c.header("Cache-Control", "no-store");
      return c.json(
        {
          success: false,
          code: "ACCOUNT_DISABLED",
          error: reason
            ? `This account is suspended: ${reason}`
            : "This account is disabled. Contact an administrator.",
          ...(reason ? { suspensionReason: reason } : {}),
        },
        403
      );
    }
    c.set("user", user);

    if ((path === "/api/admin" || path.startsWith("/api/admin/")) && !user.isAdmin) {
      await recordSecurityEvent(c.env.DB, "admin_access_denied", "AUTHORIZATION", 403, path, user.tokenType === "worker_student" ? "student_jwt" : "not_admin");
      c.header("Cache-Control", "no-store");
      return c.json({ success: false, code: "ADMIN_REQUIRED", error: "Admin privileges required" }, 403);
    }

    // Server-side Maintenance Mode enforcement for student API endpoints (Admins/Owners always bypass).
    const maintenanceBlocked = await enforceStudentMaintenanceMode(c, user, path);
    if (maintenanceBlocked) {
      return maintenanceBlocked;
    }

    // Prevent shared/edge caches from storing private authenticated responses.
    if (
      path.startsWith("/api/auth/") ||
      path.startsWith("/api/users/") ||
      path.startsWith("/api/attempts") ||
      path.startsWith("/api/bookmarks") ||
      path.startsWith("/api/sync") ||
      path.startsWith("/api/questions") ||
      path.startsWith("/api/admin")
    ) {
      c.header("Cache-Control", "no-store");
    }

    // Keep 'Online Now' truthful by updating last_active at most once per 2 minutes per user.
    // Pre-throttle per isolate to avoid firing redundant D1 UPDATE statements on active bursts.
    try {
      const now = Date.now();
      if (shouldEmitLastActiveUpdate(c.env.DB, user.uid, now)) {
        const updateStmt = c.env.DB.prepare(
          "UPDATE users SET last_active = ?1 WHERE id = ?2 AND (?1 - COALESCE(last_active, 0)) > 120000"
        ).bind(now, user.uid);
        if (typeof updateStmt.run === "function") {
          updateStmt.run().catch(() => {});
        }
      }
    } catch {}

    return next();
  } catch (err: any) {
    console.error("[authMiddleware] auth lookup error:", err?.name || "error");
    return c.json({ success: false, code: "AUTH_UNAVAILABLE", error: "Authentication services are temporarily unavailable. Please retry." }, 503);
  }
}

export async function requireAdmin(c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>, next: Next) {
  const user = c.get("user");
  if (!user || !user.isAdmin) {
    await recordSecurityEvent(c.env.DB, "admin_access_denied", "AUTHORIZATION", 403, c.req.path, "not_admin");
    return c.json({ success: false, code: "ADMIN_REQUIRED", error: "Admin privileges required" }, 403);
  }
  return next();
}

export function requireAnyPermission(...permissions: AdminRight[]) {
  return async (c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>, next: Next) => {
    const user = c.get("user");
    if (!user || !user.isAdmin) {
      await recordSecurityEvent(
        c.env.DB,
        "admin_access_denied",
        "AUTHORIZATION",
        403,
        c.req.path,
        `not_admin:${permissions.join("|")}`
      );
      return c.json({ success: false, code: "ADMIN_REQUIRED", error: "Admin privileges required" }, 403);
    }

    if (permissions.length === 0) {
      return c.json({ success: false, code: "MISSING_PERMISSION", error: "Missing required permission" }, 403);
    }

    const perms = await getAdminPermissions(c.env.DB, user.email, c.env);
    if (perms) {
      const hasAny = permissions.some((permission) => perms.rights.includes(permission));
      if (!hasAny) {
        const detail = permissions.length === 1 ? `missing:${permissions[0]}` : `missing_any:${permissions.join("|")}`;
        const message =
          permissions.length === 1
            ? `Missing required permission: ${permissions[0]}`
            : `Missing required permission: one of [${permissions.join(", ")}]`;
        await recordSecurityEvent(c.env.DB, "admin_permission_denied", "AUTHORIZATION", 403, c.req.path, detail);
        return c.json({ success: false, code: "MISSING_PERMISSION", error: message }, 403);
      }
      return next();
    }

    // Missing membership or an unavailable permission store must fail closed.
    // Tests must provide a real owner or explicit permissions, just like callers.
    return c.json({ success: false, code: "PERMISSIONS_UNVERIFIED", error: "Admin permissions could not be verified" }, 403);
  };
}

export function requirePermission(permission: AdminRight) {
  return requireAnyPermission(permission);
}

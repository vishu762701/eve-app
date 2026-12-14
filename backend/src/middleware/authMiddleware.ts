// ============================================================================
// Authentication & Admin Authorization Middleware
// ============================================================================

import { Context, Next } from "hono";
import { AdminRight, getAdminPermissions, isUserAdmin, peekJwtAlgorithm, verifyFirebaseIdToken, verifyStudentSessionToken } from "../auth";
import { AuthUser, Env } from "../types";
import { isMaintenanceWindowActive, readAppConfig } from "../util/appConfig";

export function isStudentMaintenanceGuardedPath(path: string): boolean {
  return (
    path === "/api/users/sync" ||
    path === "/api/auth/sync" ||
    path === "/api/exams" ||
    path.startsWith("/api/exams/") ||
    path === "/api/generated-tests" ||
    path.startsWith("/api/generated-tests/") ||
    path === "/api/attempts" ||
    path.startsWith("/api/attempts/") ||
    path === "/api/leaderboard" ||
    path.startsWith("/api/leaderboard/") ||
    path === "/api/polls" ||
    path.startsWith("/api/polls/")
  );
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
  if (isStudentMaintenanceGuardedPath(path)) {
    try {
      const config = await readAppConfig(c.env.DB);
      const bypass = Boolean(user.isAdmin && config.maintenanceAdminBypass);
      if (!bypass && isMaintenanceWindowActive(config)) {
        return c.json(
          {
            success: false,
            code: "MAINTENANCE_ACTIVE",
            error: config.maintenanceMessage,
            maintenanceMessage: config.maintenanceMessage,
            eta: config.maintenanceEta || "",
            bannerType: config.maintenanceBannerType || "info",
            maintenanceTimerStyle: config.maintenanceTimerStyle || "minimal_bold",
          },
          503
        );
      }
    } catch {
      // Keep API functional if optional config row is temporarily unreadable.
    }
  }
  return null;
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
    (path === "/api/telegram/webhook" && method === "POST") ||
    (path === "/admin-miniapp" && method === "GET") ||
    path.startsWith("/api/telegram/miniapp/") ||
    (path.startsWith("/api/app-content/") && method === "GET") ||
    (path === "/api/banners" && method === "GET") ||
    (path.startsWith("/api/banners/") && path.endsWith("/media") && method === "GET") ||
    (path === "/api/typography/published" && method === "GET") ||
    (path.startsWith("/api/exams/") && (path.endsWith("/avatar") || path.endsWith("/syllabus")) && method === "GET") ||
    (path.startsWith("/api/generated-tests/") && path.endsWith("/avatar") && method === "GET") ||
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
  if (!token) {
    await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "empty_bearer");
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Empty Bearer token" }, 401);
  }

  let user: AuthUser;
  const alg = peekJwtAlgorithm(token);
  try {
    if (alg === "HS256") {
      user = await verifyStudentSessionToken(token, c.env);
    } else {
      user = await verifyFirebaseIdToken(token, c.env.FIREBASE_PROJECT_ID);
      user.tokenType = "firebase";
    }
  } catch {
    await recordSecurityEvent(c.env.DB, "admin_auth_probe", "AUTHENTICATION", 401, path, "invalid_token");
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Invalid or expired authentication. Please sign in again." }, 401);
  }
  try {
    // Double check dynamic admin list from D1 (strictly restricted to verified Google Firebase tokens)
    const isAdmin =
      user.tokenType !== "worker_student" &&
      user.emailVerified === true &&
      Boolean(user.email && user.email.trim()) &&
      await isUserAdmin(c.env.DB, user.email);
    user.isAdmin = isAdmin;

    const profile = await c.env.DB.prepare("SELECT disabled FROM users WHERE id = ?").bind(user.uid).first<{ disabled?: number }>();
    if (profile?.disabled === 1) return c.json({ success: false, code: "ACCOUNT_DISABLED", error: "This account is disabled. Contact an administrator." }, 403);
    c.set("user", user);

    if ((path === "/api/admin" || path.startsWith("/api/admin/")) && !user.isAdmin) {
      await recordSecurityEvent(c.env.DB, "admin_access_denied", "AUTHORIZATION", 403, path, user.tokenType === "worker_student" ? "student_jwt" : "not_admin");
      return c.json({ success: false, code: "ADMIN_REQUIRED", error: "Admin privileges required" }, 403);
    }

    // Server-side Maintenance Mode enforcement for student API endpoints (Admins/Owners always bypass).
    const maintenanceBlocked = await enforceStudentMaintenanceMode(c, user, path);
    if (maintenanceBlocked) {
      return maintenanceBlocked;
    }

    // Keep 'Online Now' truthful by updating last_active on authenticated activity (throttled to at most once per 2 minutes)
    try {
      const now = Date.now();
      const updateStmt = c.env.DB.prepare(
        "UPDATE users SET last_active = ?1 WHERE id = ?2 AND (?1 - COALESCE(last_active, 0)) > 120000"
      ).bind(now, user.uid);
      if (typeof updateStmt.run === "function") {
        updateStmt.run().catch(() => {});
      }
    } catch {}

    return next();
  } catch (err: any) {
    console.error("[authMiddleware] auth lookup error:", err);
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

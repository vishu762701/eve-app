// ============================================================================
// Admin Roles & Permissions Management Routes
// ============================================================================

import { Hono } from "hono";
import {
  ADMIN_ROLE_PRESETS,
  ALL_ADMIN_RIGHTS,
  AdminRight,
  getAdminPermissions,
  getOwnerEmails,
  isOwnerEmail,
} from "../../auth";
import { requirePermission } from "../../middleware/authMiddleware";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { AdminAppEnv, adminError, EMAIL_REGEX } from "./common";

export const adminRolesRoutes = new Hono<AdminAppEnv>();

interface AdminFullRow {
  email: string;
  created_at?: number;
  is_owner?: number;
  expires_at?: number;
  is_suspended?: number;
}

async function listAdminRows(db: D1Database): Promise<AdminFullRow[]> {
  try {
    const { results } = await db
      .prepare(
        `SELECT email, created_at,
                COALESCE(is_owner, 0) AS is_owner,
                COALESCE(expires_at, 0) AS expires_at,
                COALESCE(is_suspended, 0) AS is_suspended
         FROM admins
         ORDER BY email ASC`
      )
      .all<AdminFullRow>();
    return results || [];
  } catch (err: any) {
    if (!/no such column/i.test(String(err?.message || err))) {
      throw err;
    }
    const { results } = await db
      .prepare("SELECT email, created_at FROM admins ORDER BY email ASC")
      .all<{ email: string; created_at?: number }>();
    return (results || []).map((r) => ({
      email: r.email,
      created_at: r.created_at,
      is_owner: 0,
      expires_at: 0,
      is_suspended: 0,
    }));
  }
}

async function readSingleAdminRow(db: D1Database, email: string): Promise<AdminFullRow | null> {
  try {
    const row = await db
      .prepare(
        `SELECT email, created_at,
                COALESCE(is_owner, 0) AS is_owner,
                COALESCE(expires_at, 0) AS expires_at,
                COALESCE(is_suspended, 0) AS is_suspended
         FROM admins
         WHERE LOWER(TRIM(email)) = ?`
      )
      .bind(email)
      .first<AdminFullRow>();
    return row || null;
  } catch (err: any) {
    if (!/no such column/i.test(String(err?.message || err))) {
      throw err;
    }
    const row = await db
      .prepare("SELECT email, created_at FROM admins WHERE LOWER(TRIM(email)) = ?")
      .bind(email)
      .first<{ email: string; created_at?: number }>();
    return row ? { email: row.email, created_at: row.created_at, is_owner: 0, expires_at: 0, is_suspended: 0 } : null;
  }
}

async function countOtherActiveOwners(
  db: D1Database,
  env: AdminAppEnv["Bindings"],
  excludeEmail: string,
  now: number = Date.now()
): Promise<number> {
  const rows = await listAdminRows(db);
  const cleanExclude = excludeEmail.trim().toLowerCase();
  const activeOwners = new Set<string>();
  for (const r of rows) {
    const norm = String(r.email || "").trim().toLowerCase();
    if (!norm || norm === cleanExclude) continue;
    const isSusp = Number(r.is_suspended || 0) === 1;
    const exp = Number(r.expires_at || 0);
    const isExp = exp > 0 && exp <= now;
    if (isSusp || isExp) continue;
    if (Number(r.is_owner || 0) === 1 || isOwnerEmail(norm, env)) {
      activeOwners.add(norm);
    }
  }
  return activeOwners.size;
}

// GET /api/admin/admins - List dynamic admins with DB-backed owner, expiry, suspension, rights and presets
adminRolesRoutes.get("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  try {
    // Seed any configured OWNER_EMAILS already present (or if DB has zero active owners, keep emergency seed idempotent)
    const ownerEmails = getOwnerEmails(c.env);
    if (ownerEmails.size > 0) {
      try {
        for (const oe of ownerEmails) {
          await db
            .prepare("UPDATE admins SET is_owner = 1 WHERE LOWER(TRIM(email)) = ? AND COALESCE(is_owner, 0) = 0")
            .bind(oe)
            .run();
        }
      } catch {
        // Optional column fallback on pre-0055 fixtures
      }
    }

    const admins = await listAdminRows(db);
    const { results: rightsList } = await db
      .prepare("SELECT email, rights, custom_title, updated_at FROM admin_rights")
      .all<{ email: string; rights: string; custom_title?: string | null; updated_at: number }>();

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

    const userMetaMap = new Map<string, { name: string; lastActive: number }>();
    try {
      const { results: userRows } = await db
        .prepare("SELECT LOWER(email) AS norm_email, COALESCE(display_name, '') AS display_name, COALESCE(last_active, 0) AS last_active FROM users WHERE LOWER(email) IN (SELECT LOWER(email) FROM admins)")
        .all<{ norm_email: string; display_name: string; last_active: number }>();
      for (const u of userRows || []) {
        userMetaMap.set(String(u.norm_email || "").trim(), {
          name: String(u.display_name || "").trim(),
          lastActive: Number(u.last_active || 0),
        });
      }
    } catch {
      // Optional enrichment if users table lacks columns in a minimal fixture.
    }

    const addedByMap = new Map<string, string>();
    try {
      const { results: addedRows } = await db
        .prepare("SELECT LOWER(target_id) AS norm_email, admin_email FROM admin_audit_log WHERE action_type = 'ADMIN_ADDED' ORDER BY timestamp DESC LIMIT 200")
        .all<{ norm_email: string; admin_email: string }>();
      for (const row of addedRows || []) {
        const target = String(row.norm_email || "").trim();
        if (target && !addedByMap.has(target)) {
          addedByMap.set(target, String(row.admin_email || "").trim());
        }
      }
    } catch {
      // Optional audit lookup in minimal fixtures.
    }

    const data = (admins || []).map((a) => {
      const norm = a.email.toLowerCase();
      const isOwner = Number(a.is_owner || 0) === 1 || isOwnerEmail(norm, c.env);
      const isSuspended = Number(a.is_suspended || 0) === 1;
      const expiresAt = Math.max(0, Number(a.expires_at || 0));
      const isExpired = expiresAt > 0 && expiresAt <= now;
      const rightsInfo = rightsMap.get(norm);
      const userMeta = userMetaMap.get(norm);
      const addedBy = isOwner ? "Built-in owner" : (addedByMap.get(norm) || "");
      return {
        email: a.email,
        name: userMeta?.name || "",
        lastActive: userMeta?.lastActive || 0,
        addedBy,
        isOwner,
        isSuspended,
        expiresAt,
        isExpired,
        rights: isOwner ? [...ALL_ADMIN_RIGHTS] : (rightsInfo?.rights || []),
        customTitle: isOwner ? "Owner" : (rightsInfo?.customTitle || "Admin"),
        createdAt: a.created_at || 0,
      };
    });

    return c.json({ success: true, data, presets: ADMIN_ROLE_PRESETS });
  } catch (err: any) {
    console.error("[admin/admins] list failed:", err);
    return adminError(c, 500, "ADMINS_LOAD_FAILED", "Unable to load administrators");
  }
});

// POST /api/admin/admins - Add dynamic admin with explicit rights, optional preset, expiry, and owner flag
adminRolesRoutes.post("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_ADMIN_PAYLOAD", "An admin object is required");
  }
  const email = String(body.email || "").trim().toLowerCase();
  const db = c.env.DB;
  const now = Date.now();

  if (!email || email.length > 254 || !EMAIL_REGEX.test(email)) {
    return adminError(c, 400, "INVALID_EMAIL", "A valid email address (max 254 characters) is required");
  }

  const callerPerms = await getAdminPermissions(db, user?.email, c.env);
  if (!callerPerms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }
  if (
    body.rights !== undefined &&
    (!Array.isArray(body.rights) ||
      body.rights.some((right: unknown) => typeof right !== "string" || !ALL_ADMIN_RIGHTS.includes(right as AdminRight)))
  ) {
    return adminError(c, 400, "INVALID_RIGHTS", "Rights must be an array of recognized admin permissions");
  }

  const presetId = typeof body.presetId === "string" ? body.presetId.trim() : "";
  if (presetId === "full_admin" && !callerPerms.isOwner) {
    return adminError(c, 403, "OWNER_REQUIRED", "Full Admin preset can only be assigned by an Owner");
  }

  const reqIsOwner = body.isOwner === true;
  if (reqIsOwner && !callerPerms.isOwner) {
    return adminError(c, 403, "OWNER_REQUIRED", "Only an active Owner can grant Owner status");
  }

  let expiresAt = 0;
  if (body.expiresAt !== undefined && body.expiresAt !== null && Number(body.expiresAt) !== 0) {
    const parsedExp = Number(body.expiresAt);
    if (!Number.isSafeInteger(parsedExp) || parsedExp <= now) {
      return adminError(c, 400, "INVALID_EXPIRY", "expiresAt must be 0 (Never) or a future timestamp");
    }
    expiresAt = parsedExp;
  }

  const requestedRights: AdminRight[] = reqIsOwner
    ? [...ALL_ADMIN_RIGHTS]
    : body.rights === undefined
      ? [...callerPerms.rights]
      : body.rights;
  const customTitle = reqIsOwner
    ? "Owner"
    : body.customTitle !== undefined
      ? String(body.customTitle).trim().substring(0, 64)
      : "Admin";

  if (!callerPerms.isOwner) {
    const callerRightsSet = new Set<string>(callerPerms.rights || []);
    for (const r of requestedRights) {
      if (!callerRightsSet.has(r)) {
        return adminError(c, 403, "PERMISSION_ESCALATION_DENIED", `Cannot grant permission '${r}' which you do not possess`);
      }
    }
  }

  const validRights = [...new Set(requestedRights)];
  const rightsJson = JSON.stringify(validRights);

  const insertStmt = db
    .prepare(
      "INSERT INTO admins (email, created_at, is_owner, expires_at, is_suspended) VALUES (?, ?, ?, ?, 0) ON CONFLICT(email) DO NOTHING"
    )
    .bind(email, now, reqIsOwner ? 1 : 0, reqIsOwner ? 0 : expiresAt);

  const insertRightsStmt = db
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?) ON CONFLICT(email) DO NOTHING")
    .bind(email, rightsJson, customTitle, now);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_ADDED",
    description: `Added dynamic admin '${email}'${presetId ? ` (preset: ${presetId})` : ""}`,
    targetType: "admin",
    targetId: email,
    metadata: {
      rights: validRights,
      customTitle,
      isOwner: reqIsOwner,
      expiresAt: reqIsOwner ? 0 : expiresAt,
      ...(presetId ? { presetId } : {}),
    },
  });

  await runBatch(db, [insertStmt, insertRightsStmt, auditStmt]);

  return c.json(
    {
      success: true,
      data: {
        email,
        rights: validRights,
        customTitle,
        isOwner: reqIsOwner,
        expiresAt: reqIsOwner ? 0 : expiresAt,
        isSuspended: false,
      },
    },
    201
  );
});

// PUT /api/admin/admins/:email/rights - Update admin rights, title, owner flag, expiry, suspension
adminRolesRoutes.put("/admins/:email/rights", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const targetEmail = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;
  const callerEmail = (user?.email || "").trim().toLowerCase();
  const now = Date.now();

  const body = await c.req.json().catch(() => ({}));
  const requestedRights: string[] = Array.isArray(body.rights) ? body.rights.map(String) : [];
  const customTitle = body.customTitle !== undefined && body.customTitle !== null ? String(body.customTitle).trim().substring(0, 64) : null;
  const presetId = typeof body.presetId === "string" ? body.presetId.trim() : "";

  if (isOwnerEmail(targetEmail, c.env)) {
    return adminError(c, 403, "CANNOT_MODIFY_OWNER", "Built-in owner permissions and role cannot be modified");
  }

  const targetAdmin = await readSingleAdminRow(db, targetEmail);
  if (!targetAdmin) {
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }

  const callerPerms = await getAdminPermissions(db, callerEmail, c.env);
  const targetPerms = await getAdminPermissions(db, targetEmail, c.env);
  const targetWasSuspendedOrExpired = !isAdminRowActiveHelper(targetAdmin, now);
  if (!callerPerms || (!targetPerms && !targetWasSuspendedOrExpired)) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }

  const targetDbIsOwner = Number(targetAdmin.is_owner || 0) === 1;
  if (targetDbIsOwner && !callerPerms.isOwner) {
    return adminError(c, 403, "EXCEEDING_ADMIN_RIGHTS", "Cannot modify permissions of an Owner");
  }
  if (body.isOwner !== undefined && Boolean(body.isOwner) !== targetDbIsOwner && !callerPerms.isOwner) {
    return adminError(c, 403, "OWNER_REQUIRED", "Only an active Owner can change Owner status");
  }
  if (presetId === "full_admin" && !callerPerms.isOwner) {
    return adminError(c, 403, "OWNER_REQUIRED", "Full Admin preset can only be assigned by an Owner");
  }

  const nextIsOwner = body.isOwner !== undefined ? Boolean(body.isOwner) : targetDbIsOwner;
  const nextIsSuspended =
    body.isSuspended !== undefined ? Boolean(body.isSuspended) : Number(targetAdmin.is_suspended || 0) === 1;

  let nextExpiresAt = Math.max(0, Number(targetAdmin.expires_at || 0));
  if (body.expiresAt !== undefined && body.expiresAt !== null) {
    const parsedExp = Number(body.expiresAt);
    if (parsedExp === 0) {
      nextExpiresAt = 0;
    } else if (!Number.isSafeInteger(parsedExp) || parsedExp <= now) {
      return adminError(c, 400, "INVALID_EXPIRY", "expiresAt must be 0 (Never) or a future timestamp");
    } else {
      nextExpiresAt = parsedExp;
    }
  }

  if (callerEmail === targetEmail && nextIsSuspended) {
    return adminError(c, 409, "CANNOT_SUSPEND_SELF", "Cannot suspend your own admin account");
  }
  if (targetDbIsOwner && (!nextIsOwner || nextIsSuspended || (nextExpiresAt > 0 && nextExpiresAt <= now))) {
    const otherOwners = await countOtherActiveOwners(db, c.env, targetEmail, now);
    if (otherOwners < 1) {
      return adminError(
        c,
        409,
        "LAST_OWNER_PROTECTED",
        "The last active Owner can never be demoted, suspended, or expired"
      );
    }
  }

  if (callerEmail === targetEmail && !callerPerms.isOwner) {
    const currentRights = new Set<string>(callerPerms.rights || []);
    for (const r of requestedRights) {
      if (!currentRights.has(r)) {
        return adminError(
          c,
          403,
          "SELF_ESCALATION_DENIED",
          "Self-escalation is not allowed: you cannot grant yourself rights you do not currently hold"
        );
      }
    }
  }

  const existingRights = targetPerms?.rights || [];
  if (!callerPerms.isOwner) {
    const callerRightsSet = new Set<string>(callerPerms.rights || []);
    const targetHasExceeding = existingRights.some((r) => !callerRightsSet.has(r));
    if (targetHasExceeding) {
      return adminError(
        c,
        403,
        "EXCEEDING_ADMIN_RIGHTS",
        "Cannot modify permissions of an administrator whose rights exceed yours"
      );
    }

    for (const r of requestedRights) {
      if (!callerRightsSet.has(r)) {
        return adminError(c, 403, "PERMISSION_ESCALATION_DENIED", `Cannot grant permission '${r}' which you do not possess`);
      }
    }
  }

  const targetHadManageAdmins = existingRights.includes("manage_admins_rights");
  const targetWillHaveManageAdmins = nextIsOwner || requestedRights.includes("manage_admins_rights");
  if (targetHadManageAdmins && !targetWillHaveManageAdmins) {
    const ownersCount = await countOtherActiveOwners(db, c.env, "", now);
    const otherAdmins = await db
      .prepare("SELECT email, rights FROM admin_rights WHERE LOWER(TRIM(email)) != ?")
      .bind(targetEmail)
      .all<{ email: string; rights: string }>();
    const otherDynamicHolders = (otherAdmins.results || []).filter((r) => {
      try {
        const rights = JSON.parse(r.rights);
        return Array.isArray(rights) && rights.includes("manage_admins_rights");
      } catch {
        return false;
      }
    });

    if (ownersCount === 0 && otherDynamicHolders.length === 0) {
      return adminError(c, 400, "LAST_ADMIN_MANAGER", "The last holder of manage_admins_rights cannot lose this permission");
    }
  }

  const validRights = nextIsOwner
    ? [...ALL_ADMIN_RIGHTS]
    : requestedRights.filter((r) => ALL_ADMIN_RIGHTS.includes(r as any));
  const rightsJson = JSON.stringify(validRights);
  const finalTitle = nextIsOwner ? "Owner" : customTitle;

  const stmts: D1PreparedStatement[] = [
    db
      .prepare(
        "INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT(email) DO UPDATE SET rights = ?2, custom_title = COALESCE(?3, custom_title), updated_at = ?4"
      )
      .bind(targetEmail, rightsJson, finalTitle, now),
    db
      .prepare("UPDATE admins SET is_owner = ?, expires_at = ?, is_suspended = ? WHERE LOWER(TRIM(email)) = ?")
      .bind(nextIsOwner ? 1 : 0, nextIsOwner ? 0 : nextExpiresAt, nextIsSuspended ? 1 : 0, targetEmail),
  ];

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_RIGHTS_CHANGED",
    description: `Updated permissions for '${targetEmail}' (${validRights.length} rights, title: ${finalTitle || "unchanged"})`,
    targetType: "admin",
    targetId: targetEmail,
    metadata: {
      newRights: validRights,
      customTitle: finalTitle,
      isOwner: nextIsOwner,
      expiresAt: nextIsOwner ? 0 : nextExpiresAt,
      isSuspended: nextIsSuspended,
      ...(presetId ? { presetId } : {}),
    },
  });
  stmts.push(auditStmt);

  await runBatch(db, stmts);

  return c.json({
    success: true,
    data: {
      email: targetEmail,
      rights: validRights,
      customTitle: finalTitle || targetPerms?.customTitle || "Admin",
      isOwner: nextIsOwner,
      expiresAt: nextIsOwner ? 0 : nextExpiresAt,
      isSuspended: nextIsSuspended,
    },
  });
});

function isAdminRowActiveHelper(row: AdminFullRow, now: number): boolean {
  if (Number(row.is_suspended || 0) === 1) return false;
  const exp = Number(row.expires_at || 0);
  return exp === 0 || exp > now;
}

// PUT /api/admin/admins/:email/suspend (and POST alias) - 1-tap Suspend or Resume admin access
async function handleSuspendAdmin(c: any) {
  const user = c.get("user");
  const targetEmail = (c.req.param("email") || "").trim().toLowerCase();
  const callerEmail = (user?.email || "").trim().toLowerCase();
  const db = c.env.DB;
  const now = Date.now();

  const body = await c.req.json().catch(() => ({}));
  if (typeof body?.suspended !== "boolean") {
    return adminError(c, 400, "INVALID_SUSPEND_FLAG", "suspended must be a boolean");
  }
  const suspend = Boolean(body.suspended);
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 200) : "";

  if (callerEmail && callerEmail === targetEmail && suspend) {
    return adminError(c, 409, "CANNOT_SUSPEND_SELF", "Cannot suspend your own admin access");
  }
  if (isOwnerEmail(targetEmail, c.env)) {
    return adminError(c, 403, "CANNOT_MODIFY_OWNER", "Built-in owner cannot be suspended");
  }

  const targetAdmin = await readSingleAdminRow(db, targetEmail);
  if (!targetAdmin) {
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }
  const callerPerms = await getAdminPermissions(db, callerEmail, c.env);
  if (!callerPerms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }

  const targetDbIsOwner = Number(targetAdmin.is_owner || 0) === 1;
  if (targetDbIsOwner) {
    if (!callerPerms.isOwner) {
      return adminError(c, 403, "EXCEEDING_ADMIN_RIGHTS", "Cannot suspend an Owner");
    }
    if (suspend && (await countOtherActiveOwners(db, c.env, targetEmail, now)) < 1) {
      return adminError(c, 409, "LAST_OWNER_PROTECTED", "The last active Owner can never be suspended");
    }
  } else if (!callerPerms.isOwner) {
    const rightsRow = (await db
      .prepare("SELECT rights FROM admin_rights WHERE LOWER(TRIM(email)) = ?")
      .bind(targetEmail)
      .first()) as { rights?: string } | null;
    let targetRights: string[] = [];
    try {
      targetRights = JSON.parse(rightsRow?.rights || "[]");
    } catch {}
    if (Array.isArray(targetRights) && targetRights.some((r) => !callerPerms.rights.includes(r as AdminRight))) {
      return adminError(
        c,
        403,
        "EXCEEDING_ADMIN_RIGHTS",
        "Cannot suspend an administrator whose rights exceed yours"
      );
    }
  }

  const updateStmt = db
    .prepare("UPDATE admins SET is_suspended = ? WHERE LOWER(TRIM(email)) = ?")
    .bind(suspend ? 1 : 0, targetEmail);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: suspend ? "ADMIN_SUSPENDED" : "ADMIN_RESUMED",
    description: `${suspend ? "Suspended" : "Resumed"} admin access for '${targetEmail}'${reason ? `: ${reason}` : ""}`,
    targetType: "admin",
    targetId: targetEmail,
    metadata: { suspended: suspend, ...(reason ? { reason } : {}) },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  await runBatch(db, [updateStmt, auditStmt]);

  return c.json({
    success: true,
    data: {
      email: targetEmail,
      isSuspended: suspend,
    },
  });
}

adminRolesRoutes.put("/admins/:email/suspend", requirePermission("manage_admins_rights"), handleSuspendAdmin);
adminRolesRoutes.post("/admins/:email/suspend", requirePermission("manage_admins_rights"), handleSuspendAdmin);

// DELETE /api/admin/admins/:email - Remove dynamic admin (enforcing last-owner protection)
adminRolesRoutes.delete("/admins/:email", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const email = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;
  const now = Date.now();

  const actingEmail = (user?.email || "").trim().toLowerCase();
  if (actingEmail && actingEmail === email) {
    return adminError(c, 409, "CANNOT_REMOVE_SELF", "Cannot remove yourself from the admin list");
  }

  if (isOwnerEmail(email, c.env)) {
    return adminError(c, 409, "CANNOT_REMOVE_OWNER", "Cannot remove built-in system administrator");
  }

  const dynamicRow = await readSingleAdminRow(db, email);
  if (!dynamicRow) {
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }

  const totalDynamicAdmins = await db.prepare("SELECT COUNT(*) as count FROM admins").first<{ count: number }>();
  const totalEffectiveAdmins = getOwnerEmails(c.env).size + (totalDynamicAdmins?.count ?? 0);
  if (totalEffectiveAdmins <= 1) {
    return adminError(c, 409, "LAST_ADMIN_REQUIRED", "Cannot remove the last remaining administrator");
  }

  const callerPerms = await getAdminPermissions(db, actingEmail, c.env);
  if (!callerPerms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }

  if (Number(dynamicRow.is_owner || 0) === 1) {
    if (!callerPerms.isOwner) {
      return adminError(c, 403, "EXCEEDING_ADMIN_RIGHTS", "Cannot remove an Owner");
    }
    if ((await countOtherActiveOwners(db, c.env, email, now)) < 1) {
      return adminError(c, 409, "LAST_OWNER_PROTECTED", "The last active Owner can never be removed");
    }
  } else {
    const targetPerms = await getAdminPermissions(db, email, c.env);
    const targetRights = targetPerms?.rights || [];
    if (!callerPerms.isOwner && targetRights.some((right) => !callerPerms.rights.includes(right))) {
      return adminError(c, 403, "EXCEEDING_ADMIN_RIGHTS", "Cannot remove an administrator whose rights exceed yours");
    }
    if (targetRights.includes("manage_admins_rights")) {
      const ownersCount = await countOtherActiveOwners(db, c.env, "", now);
      const otherAdmins = await db
        .prepare("SELECT email, rights FROM admin_rights WHERE LOWER(TRIM(email)) != ?")
        .bind(email)
        .all<{ email: string; rights: string }>();
      const otherDynamicHolders = (otherAdmins.results || []).filter((r) => {
        try {
          const rights = JSON.parse(r.rights);
          return Array.isArray(rights) && rights.includes("manage_admins_rights");
        } catch {
          return false;
        }
      });
      if (ownersCount === 0 && otherDynamicHolders.length === 0) {
        return adminError(c, 409, "LAST_ADMIN_MANAGER", "Cannot remove the last holder of manage_admins_rights");
      }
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
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }
  return c.json({ success: true, message: `Admin ${email} removed successfully` });
});

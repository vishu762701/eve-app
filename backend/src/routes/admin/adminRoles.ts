// ============================================================================
// Admin Roles & Permissions Management Routes
// ============================================================================

import { Hono } from "hono";
import {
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

// GET /api/admin/admins - List dynamic admins with rights and titles
adminRolesRoutes.get("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const db = c.env.DB;
  try {
    const { results: admins } = await db
      .prepare("SELECT email, created_at FROM admins ORDER BY email ASC")
      .all<{ email: string; created_at?: number }>();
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
      const isOwner = isOwnerEmail(norm, c.env);
      const rightsInfo = rightsMap.get(norm);
      const userMeta = userMetaMap.get(norm);
      const addedBy = isOwner ? "Built-in owner" : (addedByMap.get(norm) || "");
      return {
        email: a.email,
        name: userMeta?.name || "",
        lastActive: userMeta?.lastActive || 0,
        addedBy,
        isOwner,
        rights: isOwner ? [...ALL_ADMIN_RIGHTS] : (rightsInfo?.rights || []),
        customTitle: isOwner ? "Owner" : (rightsInfo?.customTitle || "Admin"),
        createdAt: a.created_at || 0,
      };
    });

    return c.json({ success: true, data });
  } catch (err: any) {
    console.error("[admin/admins] list failed:", err);
    return adminError(c, 500, "ADMINS_LOAD_FAILED", "Unable to load administrators");
  }
});

// POST /api/admin/admins - Add dynamic admin with explicit rights selection
adminRolesRoutes.post("/admins", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_ADMIN_PAYLOAD", "An admin object is required");
  }
  const email = String(body.email || "").trim().toLowerCase();
  const db = c.env.DB;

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
  const requestedRights: AdminRight[] = body.rights === undefined ? [...callerPerms.rights] : body.rights;
  const customTitle = body.customTitle !== undefined ? String(body.customTitle).trim().substring(0, 64) : "Admin";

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
adminRolesRoutes.put("/admins/:email/rights", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const targetEmail = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;
  const callerEmail = (user?.email || "").trim().toLowerCase();

  const body = await c.req.json().catch(() => ({}));
  const requestedRights: string[] = Array.isArray(body.rights) ? body.rights.map(String) : [];
  const customTitle = body.customTitle !== undefined && body.customTitle !== null ? String(body.customTitle).trim().substring(0, 64) : null;

  if (isOwnerEmail(targetEmail, c.env)) {
    return adminError(c, 403, "CANNOT_MODIFY_OWNER", "Built-in owner permissions and role cannot be modified");
  }

  const targetAdmin = await db
    .prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?")
    .bind(targetEmail)
    .first<{ email: string }>();
  if (!targetAdmin) {
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }

  const callerPerms = await getAdminPermissions(db, callerEmail, c.env);
  const targetPerms = await getAdminPermissions(db, targetEmail, c.env);
  if (!callerPerms || !targetPerms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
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

  if (!callerPerms.isOwner) {
    const callerRightsSet = new Set<string>(callerPerms.rights || []);
    const targetRights = targetPerms.rights || [];
    const targetHasExceeding = targetRights.some((r) => !callerRightsSet.has(r));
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

  const targetHadManageAdmins = targetPerms.rights.includes("manage_admins_rights");
  const targetWillHaveManageAdmins = requestedRights.includes("manage_admins_rights");
  if (targetHadManageAdmins && !targetWillHaveManageAdmins) {
    const ownersCount = getOwnerEmails(c.env).size;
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

  const validRights = requestedRights.filter((r) => ALL_ADMIN_RIGHTS.includes(r as any));
  const rightsJson = JSON.stringify(validRights);
  const now = Date.now();

  const updateRightsStmt = db
    .prepare(
      "INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT(email) DO UPDATE SET rights = ?2, custom_title = COALESCE(?3, custom_title), updated_at = ?4"
    )
    .bind(targetEmail, rightsJson, customTitle, now);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ADMIN_RIGHTS_CHANGED",
    description: `Updated permissions for '${targetEmail}' (${validRights.length} rights, title: ${customTitle || "unchanged"})`,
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
      customTitle: customTitle || targetPerms.customTitle || "Admin",
    },
  });
});

// DELETE /api/admin/admins/:email - Remove dynamic admin
adminRolesRoutes.delete("/admins/:email", requirePermission("manage_admins_rights"), async (c) => {
  const user = c.get("user");
  const email = (c.req.param("email") || "").trim().toLowerCase();
  const db = c.env.DB;

  const actingEmail = (user?.email || "").trim().toLowerCase();
  if (actingEmail && actingEmail === email) {
    return adminError(c, 409, "CANNOT_REMOVE_SELF", "Cannot remove yourself from the admin list");
  }

  if (isOwnerEmail(email, c.env)) {
    return adminError(c, 409, "CANNOT_REMOVE_OWNER", "Cannot remove built-in system administrator");
  }

  const dynamicRow = await db
    .prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?")
    .bind(email)
    .first<{ email: string }>();
  if (!dynamicRow) {
    return adminError(c, 404, "ADMIN_NOT_FOUND", "Admin not found");
  }

  const totalDynamicAdmins = await db.prepare("SELECT COUNT(*) as count FROM admins").first<{ count: number }>();
  const totalEffectiveAdmins = getOwnerEmails(c.env).size + (totalDynamicAdmins?.count ?? 0);
  if (totalEffectiveAdmins <= 1) {
    return adminError(c, 409, "LAST_ADMIN_REQUIRED", "Cannot remove the last remaining administrator");
  }

  const callerPerms = await getAdminPermissions(db, actingEmail, c.env);
  const targetPerms = await getAdminPermissions(db, email, c.env);
  if (!callerPerms || !targetPerms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }
  if (!callerPerms.isOwner && targetPerms.rights.some((right) => !callerPerms.rights.includes(right))) {
    return adminError(c, 403, "EXCEEDING_ADMIN_RIGHTS", "Cannot remove an administrator whose rights exceed yours");
  }
  if (targetPerms.rights.includes("manage_admins_rights")) {
    const ownersCount = getOwnerEmails(c.env).size;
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

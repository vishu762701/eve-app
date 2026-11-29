// ============================================================================
// Admin Premium Plan, Orders & Entitlements Routes
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { PremiumEntitlementRow, PremiumOrderRow } from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { activateUserPremium, getPremiumConfig } from "../premium";
import { AdminAppEnv, adminError } from "./common";

export const adminPremiumRoutes = new Hono<AdminAppEnv>();

// GET /api/admin/premium/config - Get current premium plan & payment configuration
adminPremiumRoutes.get("/premium/config", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const config = await getPremiumConfig(db);
  const { webhook_secret: _retiredWebhookSecret, ...safeConfig } = config;
  let benefits: string[] = [];
  try {
    benefits = JSON.parse(config.benefits_json);
  } catch {
    benefits = [
      "Access to all eligible tests",
      "Unlimited eligible reattempts",
      "No normal 3-attempt restriction while Premium is active",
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
      benefits,
    },
  });
});

// PUT /api/admin/premium/config - Update premium plan & payment configuration
adminPremiumRoutes.put("/premium/config", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const parsed: unknown = await c.req.json().catch(() => null);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return adminError(c, 400, "INVALID_PREMIUM_CONFIG", "A complete premium configuration object is required");
  }
  const body = parsed as Record<string, unknown>;
  const integerInRange = (value: unknown, min: number, max: number): value is number =>
    typeof value === "number" && Number.isSafeInteger(value) && value >= min && value <= max;
  const nonblank = (value: unknown): value is string => typeof value === "string" && value.trim().length > 0;
  if (
    !["isEnabled", "isLifetime", "qrEnabled", "upiEnabled"].every((key) => typeof body[key] === "boolean") ||
    !integerInRange(body.priceInr, 1, 1000000) ||
    !integerInRange(body.durationDays, 1, 3650) ||
    !integerInRange(body.sessionExpiryMinutes, 1, 1440) ||
    !nonblank(body.planName) ||
    body.planName.trim().length > 100 ||
    typeof body.currency !== "string" ||
    body.currency.trim().toUpperCase() !== "INR" ||
    !nonblank(body.description) ||
    !nonblank(body.merchantVpa) ||
    !nonblank(body.merchantName) ||
    !Array.isArray(body.benefits) ||
    !body.benefits.every(nonblank)
  ) {
    return adminError(c, 400, "INVALID_PREMIUM_CONFIG", "Invalid or incomplete premium configuration");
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
  if (results.length !== 2 || results.some((result) => result?.success === false || result?.meta?.changes !== 1)) {
    return adminError(c, 500, "PREMIUM_CONFIG_SAVE_FAILED", "Premium configuration write was not confirmed");
  }
  return c.json({ success: true });
});

// GET /api/admin/premium/transactions - List all payment orders / transactions
adminPremiumRoutes.get("/premium/transactions", requirePermission("manage_premium"), async (c) => {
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
      paidAt: o.paid_at,
    })),
  });
});

// GET /api/admin/premium/users - List premium users
adminPremiumRoutes.get("/premium/users", requirePermission("manage_premium"), async (c) => {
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
      updatedAt: r.updated_at,
    };
  });

  return c.json({ success: true, data: list });
});

// POST /api/admin/premium/users/grant - Manually grant Premium (marked ADMIN_GRANTED)
adminPremiumRoutes.post("/premium/users/grant", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userIdOrEmail = String(body.userIdOrEmail || body.userId || "").trim();
  const isLifetime = Boolean(body.isLifetime);

  if (!userIdOrEmail) {
    return adminError(c, 400, "USER_REQUIRED", "userId or email is required");
  }

  let planName = typeof body.planName === "string" ? body.planName.trim() : "Admin Premium Access";
  if (!planName) planName = "Admin Premium Access";
  if (planName.length > 100) {
    return adminError(c, 400, "INVALID_PLAN_NAME", "planName cannot exceed 100 characters");
  }

  let durationDays = 30;
  if (isLifetime) {
    if (body.confirmLifetime !== true) {
      return adminError(
        c,
        400,
        "LIFETIME_CONFIRMATION_REQUIRED",
        "Explicit confirmation (confirmLifetime: true) is required to grant lifetime premium access"
      );
    }
    durationDays = 0;
  } else {
    const rawDays = body.durationDays;
    if (rawDays === undefined || rawDays === null || rawDays === "") {
      return adminError(c, 400, "DURATION_REQUIRED", "durationDays is required when isLifetime is false");
    }
    const parsedDays = Number(rawDays);
    if (!Number.isInteger(parsedDays) || isNaN(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
      return adminError(c, 400, "INVALID_DURATION", "durationDays must be an integer between 1 and 3650");
    }
    durationDays = parsedDays;
  }

  let targetUid = userIdOrEmail;
  if (userIdOrEmail.includes("@")) {
    const userRow = await db.prepare("SELECT id FROM users WHERE LOWER(email) = LOWER(?)").bind(userIdOrEmail).first<{ id: string }>();
    if (!userRow) {
      return adminError(c, 404, "USER_NOT_FOUND", `User with email ${userIdOrEmail} not found`);
    }
    targetUid = userRow.id;
  } else {
    const userRow = await db.prepare("SELECT id FROM users WHERE id = ?").bind(targetUid).first<{ id: string }>();
    if (!userRow) {
      return adminError(c, 404, "USER_NOT_FOUND", `User '${targetUid}' not found`);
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
adminPremiumRoutes.post("/premium/users/extend", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();

  if (!userId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "userId is required");
  }

  const rawAdditionalDays = body.additionalDays;
  if (rawAdditionalDays === undefined || rawAdditionalDays === null || rawAdditionalDays === "") {
    return adminError(c, 400, "ADDITIONAL_DAYS_REQUIRED", "additionalDays is required");
  }
  const parsedDays = Number(rawAdditionalDays);
  if (!Number.isInteger(parsedDays) || isNaN(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
    return adminError(c, 400, "INVALID_ADDITIONAL_DAYS", "additionalDays must be an integer between 1 and 3650");
  }
  const additionalDays = parsedDays;

  const existing = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>();

  if (!existing) {
    return adminError(c, 404, "ENTITLEMENT_NOT_FOUND", "User has no existing premium entitlement");
  }

  if (existing.is_lifetime === 1) {
    return adminError(c, 409, "ALREADY_LIFETIME_PREMIUM", "User already has Lifetime Premium");
  }

  const now = Date.now();
  const baseTime = existing.expires_at && existing.expires_at > now ? existing.expires_at : now;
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
adminPremiumRoutes.post("/premium/users/revoke", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();

  if (!userId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "userId is required");
  }

  const existing = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>();

  if (!existing) {
    return adminError(c, 404, "ENTITLEMENT_NOT_FOUND", "User has no existing premium entitlement");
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

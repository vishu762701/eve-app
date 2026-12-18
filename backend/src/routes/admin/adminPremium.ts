// ============================================================================
// Admin Premium Plan, Orders & Entitlements Routes
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { PremiumEntitlementRow, PremiumOrderRow } from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { dispatchUserNotificationPush } from "../../util/fcmPush";
import { activateUserPremium, getPremiumConfig } from "../premium";
import { AdminAppEnv, adminError } from "./common";

export const adminPremiumRoutes = new Hono<AdminAppEnv>();

async function maybeSendStudentPremiumNotification(
  env: any,
  db: D1Database,
  userId: string,
  actionType: string,
  defaultTitle: string,
  defaultMessage: string,
  body: Record<string, any> | null | undefined
): Promise<void> {
  if (!body || body.notify !== true) return;
  const title =
    typeof body.notifyTitle === "string" && body.notifyTitle.trim()
      ? body.notifyTitle.trim().slice(0, 100)
      : defaultTitle;
  const message =
    typeof body.notifyMessage === "string" && body.notifyMessage.trim()
      ? body.notifyMessage.trim().slice(0, 300)
      : defaultMessage;
  const now = Date.now();
  try {
    await db
      .prepare(
        `INSERT INTO student_notifications (id, user_id, title, message, type, batch_id, metadata_json, is_read, created_at)
         VALUES (?, ?, ?, ?, ?, NULL, ?, 0, ?)`
      )
      .bind(crypto.randomUUID(), userId, title, message, actionType, JSON.stringify({ actionType }), now)
      .run();
  } catch {}
  try {
    await dispatchUserNotificationPush(env, db, {
      userIds: [userId],
      title,
      body: message,
      data: { type: actionType, userId },
    });
  } catch {}
}

const UPI_VPA_REGEX = /^[a-zA-Z0-9._-]{2,64}@[a-zA-Z0-9]{2,32}$/;
const BLOCKED_TEXT_PATTERNS = [
  /\blorem\s+ipsum\b/i,
  /\basdf+\b/i,
  /\bqwerty+\b/i,
  /\bplaceholder\b/i,
  /\bsample\s+description\b/i,
  /\bdummy\b/i,
  /\btest123\b/i,
  /\b(fuck|shit|bitch|asshole|bastard)\b/i,
];

function containsBlockedText(value: string): boolean {
  const normalized = value.trim();
  if (!normalized) return false;
  return BLOCKED_TEXT_PATTERNS.some((re) => re.test(normalized));
}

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
    body.description.trim().length > 400 ||
    !nonblank(body.merchantVpa) ||
    !nonblank(body.merchantName) ||
    body.merchantName.trim().length > 100 ||
    !Array.isArray(body.benefits) ||
    body.benefits.length > 20 ||
    !body.benefits.every((item) => nonblank(item) && item.trim().length <= 160)
  ) {
    return adminError(c, 400, "INVALID_PREMIUM_CONFIG", "Invalid or incomplete premium configuration");
  }

  if (!UPI_VPA_REGEX.test(body.merchantVpa.trim())) {
    return adminError(c, 400, "INVALID_UPI_VPA", "Merchant UPI VPA must match a valid ID like name@bank");
  }

  const allTextFields = [
    body.planName.trim(),
    body.description.trim(),
    body.merchantName.trim(),
    ...body.benefits.map((b) => String(b).trim()),
  ];
  if (allTextFields.some(containsBlockedText)) {
    return adminError(
      c,
      400,
      "BLOCKED_PLACEHOLDER_TEXT",
      "Remove placeholder, dummy, or inappropriate words before saving"
    );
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

// POST /api/admin/premium/demo/reset - Reset premium plan copy to neutral baseline
adminPremiumRoutes.post("/premium/demo/reset", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const now = Date.now();
  const updatedBy = user?.email || "admin";
  const current = await getPremiumConfig(db);

  const planName = "Eve Premium";
  const description = "Unlock eligible mock tests and additional exam practice attempts.";
  const benefitsJson = "[]";

  const resetStmt = db
    .prepare(
      `INSERT INTO premium_config (
         id, is_enabled, plan_name, price_inr, currency, duration_days, is_lifetime,
         description, benefits_json, qr_enabled, upi_enabled, session_expiry_minutes,
         merchant_vpa, merchant_name, webhook_secret, updated_at, updated_by
       ) VALUES ('default', ?, ?, ?, 'INR', ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         plan_name = excluded.plan_name,
         description = excluded.description,
         benefits_json = excluded.benefits_json,
         updated_at = excluded.updated_at,
         updated_by = excluded.updated_by`
    )
    .bind(
      current.is_enabled,
      planName,
      current.price_inr,
      current.duration_days,
      current.is_lifetime,
      description,
      benefitsJson,
      current.qr_enabled,
      current.upi_enabled,
      current.session_expiry_minutes,
      current.merchant_vpa,
      current.merchant_name,
      now,
      updatedBy
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_DEMO_RESET",
    description: "Reset premium plan copy to neutral defaults with empty benefits list",
    targetType: "premium_config",
    targetId: "default",
    metadata: { planName, benefitsCount: 0 },
  });

  await runBatch(db, [resetStmt, auditStmt]);

  return c.json({
    success: true,
    data: { planName, description, benefits: [] },
  });
});

// POST /api/admin/premium/orders/clear-test - Remove verified sandbox/test payment orders only
adminPremiumRoutes.post("/premium/orders/clear-test", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");

  const rawBody = await c.req.json().catch(() => ({} as Record<string, unknown>));
  const dryRunQuery = String(c.req.query("dryRun") || "").trim().toLowerCase();
  const dryRun =
    dryRunQuery === "true" ||
    dryRunQuery === "1" ||
    (rawBody !== null && typeof rawBody === "object" && (rawBody as any).dryRun === true);

  // Never match by status alone: real customer UPI/QR orders in CREATED/PENDING/EXPIRED/FAILED must be preserved.
  const whereClause =
    "LOWER(COALESCE(payment_method, '')) = 'sandbox' " +
    "OR UPPER(id) LIKE 'SANDBOX\\_%' ESCAPE '\\' " +
    "OR UPPER(id) LIKE 'TEST\\_%' ESCAPE '\\' " +
    "OR LOWER(COALESCE(provider_order_id, '')) LIKE 'sandbox%' " +
    "OR LOWER(COALESCE(provider_payment_id, '')) LIKE 'sandbox%'";

  const countRow = await db
    .prepare(`SELECT COUNT(*) as cnt FROM premium_orders WHERE ${whereClause}`)
    .first<{ cnt: number }>();
  const targetCount = Number(countRow?.cnt || 0);

  if (dryRun) {
    return c.json({
      success: true,
      data: {
        dryRun: true,
        wouldDeleteCount: targetCount,
      },
    });
  }

  const delStmt = db.prepare(`DELETE FROM premium_orders WHERE ${whereClause}`);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_TEST_ORDERS_CLEARED",
    description: `Cleared ${targetCount} sandbox/test payment order(s)`,
    targetType: "premium_orders",
    targetId: "cleanup",
    metadata: { deletedCount: targetCount },
  });

  const batchResults = await runBatch(db, [delStmt, auditStmt]);
  const deletedCount = Number(batchResults?.[0]?.meta?.changes ?? targetCount);

  return c.json({
    success: true,
    data: { deletedCount },
  });
});

// GET /api/admin/premium/transactions - List all payment orders / transactions
adminPremiumRoutes.get("/premium/transactions", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const rawLimit = c.req.query("limit");
  const parsedLimit = rawLimit !== undefined && rawLimit.trim() !== "" ? Number(rawLimit) : NaN;
  const limit = Number.isInteger(parsedLimit) && parsedLimit >= 1 ? Math.min(200, parsedLimit) : 100;
  const statusFilter = (c.req.query("status") || "").trim();

  let query = "SELECT * FROM premium_orders";
  const params: any[] = [];
  if (statusFilter) {
    query += " WHERE status = ?";
    params.push(statusFilter.toUpperCase());
  }
  query += " ORDER BY created_at DESC LIMIT ?";
  params.push(limit);

  const now = Date.now();
  const listStmt = db.prepare(query);
  const reconStmt = db
    .prepare(
      `SELECT
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED') THEN 1 ELSE 0 END), 0) AS paid_count,
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('CREATED', 'PENDING') AND (COALESCE(expires_at, 0) <= 0 OR expires_at > ?) THEN 1 ELSE 0 END), 0) AS pending_count,
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('CREATED', 'PENDING') AND COALESCE(expires_at, 0) > 0 AND expires_at <= ? THEN 1 ELSE 0 END), 0) AS stale_pending_count,
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('FAILED', 'CANCELLED') THEN 1 ELSE 0 END), 0) AS failed_count,
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'EXPIRED' THEN 1 ELSE 0 END), 0) AS expired_count,
         COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'REFUNDED' THEN 1 ELSE 0 END), 0) AS refunded_count
       FROM premium_orders`
    )
    .bind(now, now);

  const [{ results }, reconRow] = await Promise.all([
    (params.length === 1 ? listStmt.bind(params[0]) : listStmt.bind(params[0], params[1])).all<PremiumOrderRow>(),
    reconStmt.first<{
      paid_count: number;
      pending_count: number;
      stale_pending_count: number;
      failed_count: number;
      expired_count: number;
      refunded_count: number;
    }>(),
  ]);

  return c.json({
    success: true,
    reconciliation: {
      paid: Number(reconRow?.paid_count || 0),
      pending: Number(reconRow?.pending_count || 0),
      stalePending: Number(reconRow?.stale_pending_count || 0),
      failed: Number(reconRow?.failed_count || 0),
      expired: Number(reconRow?.expired_count || 0),
      refunded: Number(reconRow?.refunded_count || 0),
    },
    data: (results || []).map((o) => {
      let failureReason = "";
      try {
        const meta = o.metadata_json ? JSON.parse(o.metadata_json) : null;
        if (meta && typeof meta === "object") {
          failureReason = String(
            meta.failureReason || meta.failure_reason || meta.errorDescription || meta.reason || ""
          ).trim();
        }
      } catch {
        failureReason = "";
      }
      const upperStatus = String(o.status || "").toUpperCase();
      if (!failureReason) {
        if (upperStatus === "EXPIRED" || ((upperStatus === "CREATED" || upperStatus === "PENDING") && o.expires_at > 0 && o.expires_at <= now)) {
          failureReason = "Payment session expired before confirmation";
        } else if (upperStatus === "FAILED") {
          failureReason = "Payment failed or declined";
        } else if (upperStatus === "REFUNDED") {
          failureReason = "Marked refunded by payment gateway";
        }
      }
      return {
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
        failureReason,
        createdAt: o.created_at,
        expiresAt: o.expires_at,
        paidAt: o.paid_at,
      };
    }),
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

  await maybeSendStudentPremiumNotification(
    c.env,
    db,
    targetUid,
    "premium_granted",
    "Premium Unlocked",
    isLifetime
      ? `Your ${planName} Lifetime access is now active.`
      : `Your ${planName} access is active for ${durationDays} days.`,
    body
  );

  return c.json({ success: true, data: entitlement });
});

// POST /api/admin/premium/users/extend - Extend existing Premium expiry (idempotent via requestId)
adminPremiumRoutes.post("/premium/users/extend", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();
  const requestId = typeof body.requestId === "string" ? body.requestId.trim() : "";
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 240) : "";

  if (!userId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "userId is required");
  }
  if (requestId.length > 128) {
    return adminError(c, 400, "INVALID_REQUEST_ID", "requestId cannot exceed 128 characters");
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

  if (requestId) {
    const prior = await db
      .prepare("SELECT request_id, user_id, new_expires_at FROM premium_extend_requests WHERE request_id = ?")
      .bind(requestId)
      .first<{ request_id: string; user_id: string; new_expires_at: number }>();
    if (prior) {
      return c.json({
        success: true,
        data: { userId: prior.user_id, expiresAt: prior.new_expires_at, deduplicated: true },
      });
    }
  }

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
    description: `Extended premium for user '${userId}' by ${additionalDays} days` + (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: userId,
    metadata: { additionalDays, newExpiresAt, ...(reason ? { reason } : {}), ...(requestId ? { requestId } : {}) },
  });

  const batch: D1PreparedStatement[] = [updateStmt, auditStmt];
  try {
    const hasEventTable = await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'premium_entitlement_events'")
      .bind()
      .first();
    if (hasEventTable) {
      batch.push(
        db
          .prepare(
            `INSERT INTO premium_entitlement_events (
               id, user_id, action, plan_name, duration_days, is_lifetime,
               previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
               new_is_premium, new_plan_name, new_expires_at, new_lifetime,
               batch_id, actor_uid, actor_email, reason, created_at
             ) VALUES (?, ?, 'extend', ?, ?, 0, ?, ?, ?, ?, 1, ?, ?, 0, NULL, ?, ?, ?, ?)`
          )
          .bind(
            crypto.randomUUID(),
            userId,
            existing.plan_name || "Premium Pro",
            additionalDays,
            existing.status === "ACTIVE" ? 1 : 0,
            existing.plan_name || "",
            Number(existing.expires_at || 0),
            existing.is_lifetime ? 1 : 0,
            existing.plan_name || "Premium Pro",
            newExpiresAt,
            user.uid || "",
            user.email || "admin",
            reason || `Extended by ${additionalDays}d`,
            now
          )
      );
    }
  } catch {}
  if (requestId) {
    batch.push(
      db
        .prepare(
          `INSERT INTO premium_extend_requests (request_id, user_id, additional_days, reason, new_expires_at, admin_email, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)`
        )
        .bind(requestId, userId, additionalDays, reason, newExpiresAt, user.email || "admin", now)
    );
  }

  await runBatch(db, batch);

  await maybeSendStudentPremiumNotification(
    c.env,
    db,
    userId,
    "premium_extended",
    "Premium Extended",
    `Your Premium subscription has been extended by ${additionalDays} days.`,
    body
  );

  return c.json({ success: true, data: { userId, expiresAt: newExpiresAt, deduplicated: false } });
});

// POST /api/admin/premium/users/revoke - Revoke Premium
adminPremiumRoutes.post("/premium/users/revoke", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 240) : "";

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
    description: `Revoked premium for user '${userId}'` + (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: userId,
    metadata: reason ? { reason } : {},
  });

  const batch: D1PreparedStatement[] = [revokeStmt, auditStmt];
  try {
    const hasEventTable = await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'premium_entitlement_events'")
      .bind()
      .first();
    if (hasEventTable) {
      batch.push(
        db
          .prepare(
            `INSERT INTO premium_entitlement_events (
               id, user_id, action, plan_name, duration_days, is_lifetime,
               previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
               new_is_premium, new_plan_name, new_expires_at, new_lifetime,
               batch_id, actor_uid, actor_email, reason, created_at
             ) VALUES (?, ?, 'revoke', ?, 0, 0, ?, ?, ?, ?, 0, ?, ?, ?, NULL, ?, ?, ?, ?)`
          )
          .bind(
            crypto.randomUUID(),
            userId,
            existing.plan_name || "Premium Pro",
            existing.status === "ACTIVE" ? 1 : 0,
            existing.plan_name || "",
            Number(existing.expires_at || 0),
            existing.is_lifetime ? 1 : 0,
            existing.plan_name || "",
            Number(existing.expires_at || 0),
            existing.is_lifetime ? 1 : 0,
            user.uid || "",
            user.email || "admin",
            reason || "Revoked by admin",
            now
          )
      );
    }
  } catch {}

  await runBatch(db, batch);

  await maybeSendStudentPremiumNotification(
    c.env,
    db,
    userId,
    "premium_revoked",
    "Premium Access Updated",
    reason ? `Your Premium access was revoked: ${reason}` : "Your Premium subscription was revoked by an administrator.",
    body
  );

  return c.json({ success: true, data: { userId, status: "REVOKED" } });
});

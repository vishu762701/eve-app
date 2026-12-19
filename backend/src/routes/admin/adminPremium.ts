// ============================================================================
// Admin Premium Plan, Orders & Entitlements Routes
// ============================================================================

import { Hono } from "hono";
import { getAdminPermissions } from "../../auth";
import { requirePermission } from "../../middleware/authMiddleware";
import { prepareDerivedGlobalCacheStatement, toGrantSummary } from "../../services/premiumAccess";
import { getPremiumGates } from "../../services/premiumGates";
import { revokeOrderGrant, settlePremiumOrder } from "../../services/premiumSettlement";
import {
  PremiumEntitlementGrantRow,
  PremiumEntitlementRow,
  PremiumOrderRow,
  PremiumPaymentEventRow,
  PremiumPlanRow,
} from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { dispatchUserNotificationPush } from "../../util/fcmPush";
import { getIstDayBounds, maskPhoneNumber, normalizePhoneDigits } from "../../util/studentProfile";
import { getPremiumConfig } from "../premium";
import { registerAdminPremiumCatalogRoutes } from "./adminPremiumCatalog";
import { AdminAppEnv, adminError } from "./common";

export const adminPremiumRoutes = new Hono<AdminAppEnv>();
registerAdminPremiumCatalogRoutes(adminPremiumRoutes);

const IST_OFFSET_MS = 19_800_000; // UTC+5:30

function encodeCursor(obj: Record<string, unknown>): string {
  const bytes = new TextEncoder().encode(JSON.stringify(obj));
  let binary = "";
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function decodeCursor<T extends Record<string, unknown>>(raw?: string | null): T | null {
  if (!raw || typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.length > 512) return null;
  try {
    const b64 = trimmed.replace(/-/g, "+").replace(/_/g, "/");
    const padded = b64 + "=".repeat((4 - (b64.length % 4)) % 4);
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    const parsed = JSON.parse(new TextDecoder().decode(bytes));
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? (parsed as T) : null;
  } catch {
    return null;
  }
}

function toIstDateKey(epochMs: number): string {
  return new Date(epochMs + IST_OFFSET_MS).toISOString().slice(0, 10);
}

function parseJsonObjectSafe(raw?: string | null): Record<string, unknown> {
  if (!raw) return {};
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : {};
  } catch {
    return {};
  }
}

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

  // Enforce Owner-only whenever merchantVpa is changed
  const currentConfig = await getPremiumConfig(db);
  const previousVpa = String(currentConfig.merchant_vpa || "").trim();
  const vpaChanged = previousVpa !== merchantVpa;
  if (vpaChanged) {
    const perms = await getAdminPermissions(db, user?.email, c.env);
    if (!perms?.isOwner) {
      return adminError(
        c,
        403,
        "OWNER_REQUIRED",
        "Only the Owner can modify the merchant UPI VPA"
      );
    }
  }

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
    description: vpaChanged
      ? `Updated premium configuration (${planName}, ₹${priceInr}) and changed merchant VPA from '${previousVpa}' to '${merchantVpa}'`
      : `Updated premium configuration (${planName}, ₹${priceInr})`,
    targetType: "premium_config",
    targetId: "default",
    metadata: {
      planName,
      priceInr,
      currency,
      durationDays,
      isLifetime: Boolean(isLifetime),
      ...(vpaChanged ? { previousVpa, newVpa: merchantVpa } : {}),
    },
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

  const rawText = await c.req.text().catch(() => "");
  let rawBody: Record<string, unknown> = {};
  if (rawText.trim().length > 0) {
    try {
      const parsed = JSON.parse(rawText);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return adminError(c, 400, "INVALID_REQUEST", "Provide a valid JSON object");
      }
      rawBody = parsed as Record<string, unknown>;
    } catch {
      return adminError(c, 400, "INVALID_JSON", "Provide a valid JSON object");
    }
  }

  const dryRunQuery = String(c.req.query("dryRun") || "").trim().toLowerCase();
  const dryRun =
    dryRunQuery === "true" ||
    dryRunQuery === "1" ||
    rawBody.dryRun === true;

  if (!dryRun) {
    const confirmQuery = String(c.req.query("confirm") || "").trim().toLowerCase();
    if (confirmQuery === "false" || confirmQuery === "0") {
      return adminError(
        c,
        400,
        "CONFIRMATION_REQUIRED",
        "Explicit confirmation (confirm: true) is required to delete test orders"
      );
    }
    if (rawText.trim().length > 0 && rawBody.confirm !== true) {
      return adminError(
        c,
        400,
        "CONFIRMATION_REQUIRED",
        "Explicit confirmation (confirm: true) is required to delete test orders"
      );
    }
  }

  // Never match by status alone: real customer UPI/QR/Play orders must be preserved.
  const whereClause =
    "COALESCE(is_test, 0) = 1 " +
    "OR LOWER(COALESCE(payment_method, '')) = 'sandbox' " +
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

// GET /api/admin/premium/summary - Single SQL-aggregated overview with IST 14-day revenue buckets
adminPremiumRoutes.get("/premium/summary", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  const in7d = now + 7 * 86_400_000;
  const last7dStart = now - 7 * 86_400_000;
  const last30dStart = now - 30 * 86_400_000;
  const { startMs: todayIstStart } = getIstDayBounds(now);
  const window14StartMs = todayIstStart - 13 * 86_400_000;

  const [subRow, orderAggRow, salesByPlanRes, daily14Res, countsRow, gates] = await Promise.all([
    db
      .prepare(
        `SELECT
           COALESCE(SUM(CASE WHEN UPPER(status) = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?) THEN 1 ELSE 0 END), 0) AS active_grants,
           COALESCE(SUM(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 0 AND expires_at IS NOT NULL AND expires_at > ? AND expires_at <= ? THEN 1 ELSE 0 END), 0) AS expiring_7d,
           COALESCE(SUM(CASE WHEN UPPER(status) = 'EXPIRED' OR (UPPER(status) = 'ACTIVE' AND is_lifetime = 0 AND expires_at IS NOT NULL AND expires_at <= ?) THEN 1 ELSE 0 END), 0) AS expired_grants,
           COALESCE(SUM(CASE WHEN UPPER(status) IN ('REVOKED', 'REFUNDED') THEN 1 ELSE 0 END), 0) AS revoked_grants,
           COUNT(DISTINCT CASE WHEN UPPER(status) = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?) THEN user_id END) AS active_users,
           COUNT(DISTINCT CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 0 AND expires_at IS NOT NULL AND expires_at > ? AND expires_at <= ? THEN user_id END) AS expiring_7d_users
         FROM premium_entitlement_grants`
      )
      .bind(now, now, in7d, now, now, now, in7d)
      .first<{
        active_grants: number;
        expiring_7d: number;
        expired_grants: number;
        revoked_grants: number;
        active_users: number;
        expiring_7d_users: number;
      }>()
      .catch(() => null),
    db
      .prepare(
        `SELECT
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN 1 ELSE 0 END), 0) AS paid_orders,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('CREATED', 'PENDING') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN 1 ELSE 0 END), 0) AS pending_orders,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('FAILED', 'CANCELLED', 'EXPIRED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN 1 ELSE 0 END), 0) AS failed_orders,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'REFUNDED' AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN 1 ELSE 0 END), 0) AS refunded_orders,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED', 'REFUNDED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN (CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END) ELSE 0 END), 0) AS gross_collections_paise,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN COALESCE(discount_paise, 0) ELSE 0 END), 0) AS discount_total_paise,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'REFUNDED' AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' THEN (CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END) ELSE 0 END), 0) AS refund_total_paise,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' AND COALESCE(NULLIF(paid_at, 0), created_at) >= ? THEN (CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END) ELSE 0 END), 0) AS last_7d_revenue_paise,
           COALESCE(SUM(CASE WHEN UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED') AND COALESCE(is_test, 0) = 0 AND LOWER(COALESCE(payment_method, '')) != 'admin_grant' AND COALESCE(NULLIF(paid_at, 0), created_at) >= ? THEN (CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END) ELSE 0 END), 0) AS last_30d_revenue_paise
         FROM premium_orders`
      )
      .bind(last7dStart, last30dStart)
      .first<{
        paid_orders: number;
        pending_orders: number;
        failed_orders: number;
        refunded_orders: number;
        gross_collections_paise: number;
        discount_total_paise: number;
        refund_total_paise: number;
        last_7d_revenue_paise: number;
        last_30d_revenue_paise: number;
      }>()
      .catch(() => null),
    db
      .prepare(
        `SELECT
           COALESCE(NULLIF(plan_id, ''), 'default') AS plan_id,
           COALESCE(NULLIF(plan_name, ''), 'Premium Pro') AS plan_name,
           COUNT(*) AS orders_count,
           COALESCE(SUM(CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END), 0) AS revenue_paise,
           COALESCE(SUM(COALESCE(discount_paise, 0)), 0) AS discount_paise
         FROM premium_orders
         WHERE UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED')
           AND COALESCE(is_test, 0) = 0
           AND LOWER(COALESCE(payment_method, '')) != 'admin_grant'
         GROUP BY COALESCE(NULLIF(plan_id, ''), 'default'), COALESCE(NULLIF(plan_name, ''), 'Premium Pro')
         ORDER BY revenue_paise DESC, orders_count DESC
         LIMIT 50`
      )
      .all<{ plan_id: string; plan_name: string; orders_count: number; revenue_paise: number; discount_paise: number }>()
      .catch(() => ({ results: [] as any[] })),
    db
      .prepare(
        `SELECT
           date(CAST((COALESCE(NULLIF(paid_at, 0), created_at) + ${IST_OFFSET_MS}) / 1000 AS INTEGER), 'unixepoch') AS ist_date,
           COUNT(*) AS paid_orders,
           COALESCE(SUM(CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ROUND(amount * 100) END), 0) AS revenue_paise,
           COALESCE(SUM(COALESCE(discount_paise, 0)), 0) AS discount_paise
         FROM premium_orders
         WHERE UPPER(COALESCE(status, '')) IN ('SUCCESS', 'PAID', 'CAPTURED')
           AND COALESCE(is_test, 0) = 0
           AND LOWER(COALESCE(payment_method, '')) != 'admin_grant'
           AND COALESCE(NULLIF(paid_at, 0), created_at) >= ?
         GROUP BY ist_date
         ORDER BY ist_date ASC`
      )
      .bind(window14StartMs)
      .all<{ ist_date: string; paid_orders: number; revenue_paise: number; discount_paise: number }>()
      .catch(() => ({ results: [] as any[] })),
    db
      .prepare(
        `SELECT
           (SELECT COUNT(*) FROM premium_plans WHERE is_active = 1 AND COALESCE(is_archived, 0) = 0) AS active_plans_count,
           (SELECT COUNT(*) FROM premium_coupons WHERE is_active = 1 AND COALESCE(is_archived, 0) = 0) AS active_coupons_count`
      )
      .first<{ active_plans_count: number; active_coupons_count: number }>()
      .catch(() => ({ active_plans_count: 0, active_coupons_count: 0 })),
    getPremiumGates(db),
  ]);

  const paidOrders = Number(orderAggRow?.paid_orders || 0);
  const pendingOrders = Number(orderAggRow?.pending_orders || 0);
  const failedOrders = Number(orderAggRow?.failed_orders || 0);
  const refundedOrders = Number(orderAggRow?.refunded_orders || 0);
  const totalOrdersForRate = paidOrders + failedOrders + refundedOrders;
  const orderSuccessRatePct =
    totalOrdersForRate > 0 ? Math.round((paidOrders * 1000) / totalOrdersForRate) / 10 : 0;

  const grossCollectionsPaise = Number(orderAggRow?.gross_collections_paise || 0);
  const discountTotalPaise = Number(orderAggRow?.discount_total_paise || 0);
  const refundTotalPaise = Number(orderAggRow?.refund_total_paise || 0);
  const netCollectionsPaise = Math.max(0, grossCollectionsPaise - refundTotalPaise);
  const last7dRevenuePaise = Number(orderAggRow?.last_7d_revenue_paise || 0);
  const last30dRevenuePaise = Number(orderAggRow?.last_30d_revenue_paise || 0);

  const dailyMap = new Map<string, { paidOrders: number; revenuePaise: number; discountPaise: number }>();
  for (const row of daily14Res.results || []) {
    if (!row?.ist_date) continue;
    dailyMap.set(String(row.ist_date), {
      paidOrders: Number(row.paid_orders || 0),
      revenuePaise: Number(row.revenue_paise || 0),
      discountPaise: Number(row.discount_paise || 0),
    });
  }

  const daily14dBreakdown: Array<{
    date: string;
    paidOrders: number;
    revenuePaise: number;
    revenueInr: number;
    discountPaise: number;
  }> = [];
  for (let i = 0; i < 14; i++) {
    const dayKey = toIstDateKey(window14StartMs + i * 86_400_000);
    const bucket = dailyMap.get(dayKey);
    const revenuePaise = bucket?.revenuePaise || 0;
    daily14dBreakdown.push({
      date: dayKey,
      paidOrders: bucket?.paidOrders || 0,
      revenuePaise,
      revenueInr: Math.round(revenuePaise) / 100,
      discountPaise: bucket?.discountPaise || 0,
    });
  }

  const salesByPlan = (salesByPlanRes.results || []).map((p) => {
    const rev = Number(p.revenue_paise || 0);
    return {
      planId: p.plan_id,
      planName: p.plan_name,
      ordersCount: Number(p.orders_count || 0),
      revenuePaise: rev,
      revenueInr: Math.round(rev) / 100,
      discountPaise: Number(p.discount_paise || 0),
    };
  });

  const activeSubscribers = Number(subRow?.active_users ?? subRow?.active_grants ?? 0);
  const expiring7d = Number(subRow?.expiring_7d_users ?? subRow?.expiring_7d ?? 0);
  const expired = Number(subRow?.expired_grants || 0);
  const revoked = Number(subRow?.revoked_grants || 0);

  return c.json({
    success: true,
    data: {
      timezone: "Asia/Kolkata",
      subscribers: {
        active: activeSubscribers,
        expiring7d,
        expired,
        revoked,
      },
      grossCollectionsPaise,
      discountTotalPaise,
      refundTotalPaise,
      netCollectionsPaise,
      last7dRevenuePaise,
      last30dRevenuePaise,
      grossCollectionsInr: Math.round(grossCollectionsPaise) / 100,
      discountTotalInr: Math.round(discountTotalPaise) / 100,
      refundTotalInr: Math.round(refundTotalPaise) / 100,
      netCollectionsInr: Math.round(netCollectionsPaise) / 100,
      last7dRevenueInr: Math.round(last7dRevenuePaise) / 100,
      last30dRevenueInr: Math.round(last30dRevenuePaise) / 100,
      orderSuccessRatePct,
      paidOrders,
      pendingOrders,
      failedOrders,
      refundedOrders,
      salesByPlan,
      daily14dBreakdown,
      activePlansCount: Number(countsRow?.active_plans_count || 0),
      activeCouponsCount: Number(countsRow?.active_coupons_count || 0),
      gates,
    },
  });
});

// GET /api/admin/premium/transactions - Cursor-paginated payment orders with masked identity join & filters
adminPremiumRoutes.get("/premium/transactions", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  const rawLimit = c.req.query("limit");
  const parsedLimit = rawLimit !== undefined && rawLimit.trim() !== "" ? Number(rawLimit) : NaN;
  const limit = Number.isInteger(parsedLimit) && parsedLimit >= 1 ? Math.min(200, parsedLimit) : 100;
  const statusFilter = (c.req.query("status") || "").trim().toUpperCase();
  const planIdFilter = (c.req.query("planId") || "").trim();
  const couponFilter = (c.req.query("couponCode") || "").trim().toUpperCase();
  const qFilter = (c.req.query("q") || "").trim();
  const cursorObj = decodeCursor<{ t: number; id: string }>(c.req.query("cursor"));

  const [colsRes, tablesRes] = await Promise.all([
    db.prepare("PRAGMA table_info(users)").all<{ name: string }>().catch(() => ({ results: [] as { name: string }[] })),
    db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all<{ name: string }>().catch(() => ({ results: [] as { name: string }[] })),
  ]);
  const uCols = new Set((colsRes.results || []).map((r) => String(r?.name || "").toLowerCase()));
  const tables = new Set((tablesRes.results || []).map((r) => String(r?.name || "").toLowerCase()));
  const hasPubIds = tables.has("leaderboard_public_ids");

  const whereParts: string[] = [];
  const bindings: any[] = [];

  if (statusFilter && statusFilter !== "ALL") {
    whereParts.push("UPPER(COALESCE(o.status, '')) = ?");
    bindings.push(statusFilter);
  }
  if (planIdFilter) {
    whereParts.push("o.plan_id = ?");
    bindings.push(planIdFilter);
  }
  if (couponFilter) {
    whereParts.push("UPPER(COALESCE(o.coupon_code, '')) = ?");
    bindings.push(couponFilter);
  }
  if (qFilter) {
    const like = `%${qFilter.toLowerCase()}%`;
    const qParts: string[] = [
      "LOWER(o.id) LIKE ?",
      "LOWER(COALESCE(o.provider_payment_id, '')) LIKE ?",
      "LOWER(COALESCE(o.coupon_code, '')) LIKE ?",
      "LOWER(COALESCE(o.plan_name, '')) LIKE ?",
      "LOWER(COALESCE(o.user_email, '')) LIKE ?",
      "LOWER(COALESCE(u.display_name, '')) LIKE ?",
      "LOWER(COALESCE(u.email, '')) LIKE ?",
    ];
    bindings.push(like, like, like, like, like, like, like);
    if (uCols.has("eve_id")) {
      qParts.push("LOWER(COALESCE(u.eve_id, '')) LIKE ?");
      bindings.push(like);
    }
    if (uCols.has("username")) {
      qParts.push("LOWER(COALESCE(u.username, '')) LIKE ?");
      bindings.push(like);
    }
    if (uCols.has("telegram_username")) {
      qParts.push("LOWER(COALESCE(u.telegram_username, '')) LIKE ?");
      bindings.push(like);
    }
    if (hasPubIds) {
      qParts.push("LOWER(COALESCE(lpi.public_id, '')) LIKE ?");
      bindings.push(like);
    }
    const qDigits = normalizePhoneDigits(qFilter);
    if (qDigits.length >= 4) {
      if (uCols.has("phone_digits")) {
        qParts.push("COALESCE(u.phone_digits, '') LIKE ?");
        bindings.push(`%${qDigits}%`);
      } else if (uCols.has("phone")) {
        qParts.push("COALESCE(u.phone, '') LIKE ?");
        bindings.push(`%${qDigits}%`);
      }
    }
    whereParts.push(`(${qParts.join(" OR ")})`);
  }
  if (cursorObj && Number.isFinite(Number(cursorObj.t)) && typeof cursorObj.id === "string" && cursorObj.id) {
    whereParts.push("(o.created_at < ? OR (o.created_at = ? AND o.id > ?))");
    bindings.push(Number(cursorObj.t), Number(cursorObj.t), cursorObj.id);
  }

  const userSelect = [
    "u.display_name AS user_display_name",
    uCols.has("phone") ? "u.phone AS user_phone" : "'' AS user_phone",
    uCols.has("eve_id") ? "u.eve_id AS user_eve_id" : "'' AS user_eve_id",
    uCols.has("username") ? "u.username AS user_username" : "'' AS user_username",
    uCols.has("telegram_username") ? "u.telegram_username AS user_tg_username" : "'' AS user_tg_username",
    uCols.has("photo_url") ? "u.photo_url AS user_photo_url" : "'' AS user_photo_url",
    hasPubIds ? "lpi.public_id AS user_public_id" : "'' AS user_public_id",
  ].join(", ");

  const whereSql = whereParts.length > 0 ? `WHERE ${whereParts.join(" AND ")}` : "";
  const listSql = `
    SELECT o.*, ${userSelect}
    FROM premium_orders o
    LEFT JOIN users u ON u.id = o.user_id
    ${hasPubIds ? "LEFT JOIN leaderboard_public_ids lpi ON lpi.user_id = o.user_id" : ""}
    ${whereSql}
    ORDER BY o.created_at DESC, o.id ASC
    LIMIT ?
  `;
  const listBindings = [...bindings, limit + 1];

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

  const [{ results: rawRows }, reconRow] = await Promise.all([
    db.prepare(listSql).bind(...listBindings).all<any>(),
    reconStmt.first<{
      paid_count: number;
      pending_count: number;
      stale_pending_count: number;
      failed_count: number;
      expired_count: number;
      refunded_count: number;
    }>(),
  ]);

  const rows = rawRows || [];
  const hasMore = rows.length > limit;
  const pageRows = hasMore ? rows.slice(0, limit) : rows;
  const lastRow = pageRows[pageRows.length - 1];
  const nextCursor =
    hasMore && lastRow ? encodeCursor({ t: Number(lastRow.created_at || 0), id: String(lastRow.id) }) : null;

  return c.json({
    success: true,
    nextCursor,
    hasMore,
    reconciliation: {
      paid: Number(reconRow?.paid_count || 0),
      pending: Number(reconRow?.pending_count || 0),
      stalePending: Number(reconRow?.stale_pending_count || 0),
      failed: Number(reconRow?.failed_count || 0),
      expired: Number(reconRow?.expired_count || 0),
      refunded: Number(reconRow?.refunded_count || 0),
    },
    data: pageRows.map((o) => {
      const meta = parseJsonObjectSafe(o.metadata_json);
      let failureReason = String(
        meta.failureReason || meta.failure_reason || meta.errorDescription || meta.reason || ""
      ).trim();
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
      const masked = maskPhoneNumber(o.user_phone);
      const amountPaise = Number(o.amount_paise || Math.round(Number(o.amount || 0) * 100));
      const originalAmountPaise = Number(o.original_amount_paise || amountPaise);
      return {
        orderId: o.id,
        userId: o.user_id,
        userEmail: o.user_email,
        displayName: o.user_display_name || "Student",
        maskedPhone: masked.maskedPhone,
        hasPhone: masked.hasPhone,
        publicId: o.user_public_id || "",
        eveId: o.user_eve_id || "",
        username: o.user_tg_username || o.user_username || "",
        photoUrl: o.user_photo_url || "",
        planId: o.plan_id,
        planName: o.plan_name,
        amount: o.amount,
        amountPaise,
        originalAmountPaise,
        discountPaise: Number(o.discount_paise || 0),
        couponCode: o.coupon_code || "",
        googlePlayProductId: o.google_play_product_id || "",
        isTest: Boolean(o.is_test),
        planSnapshot: parseJsonObjectSafe(o.plan_snapshot_json),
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

// GET /api/admin/premium/orders/:orderId/events - Full payment event timeline + linked grant
adminPremiumRoutes.get("/premium/orders/:orderId/events", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const orderId = (c.req.param("orderId") || "").trim();
  if (!orderId) return adminError(c, 400, "ORDER_ID_REQUIRED", "orderId is required");

  const [order, eventsRes, grantRow, couponRow] = await Promise.all([
    db.prepare("SELECT * FROM premium_orders WHERE id = ? LIMIT 1").bind(orderId).first<PremiumOrderRow>(),
    db
      .prepare("SELECT * FROM premium_payment_events WHERE order_id = ? ORDER BY created_at DESC")
      .bind(orderId)
      .all<PremiumPaymentEventRow>()
      .catch(() => ({ results: [] as PremiumPaymentEventRow[] })),
    db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
      .bind(orderId)
      .first<PremiumEntitlementGrantRow>()
      .catch(() => null),
    db
      .prepare("SELECT * FROM premium_coupon_redemptions WHERE order_id = ? LIMIT 1")
      .bind(orderId)
      .first<any>()
      .catch(() => null),
  ]);

  if (!order && !grantRow && (!eventsRes.results || eventsRes.results.length === 0)) {
    return adminError(c, 404, "ORDER_NOT_FOUND", `Order '${orderId}' not found`);
  }

  return c.json({
    success: true,
    data: {
      orderId,
      order: order
        ? {
            orderId: order.id,
            userId: order.user_id,
            userEmail: order.user_email,
            planId: order.plan_id,
            planName: order.plan_name,
            amount: order.amount,
            amountPaise: Number(order.amount_paise || Math.round(Number(order.amount || 0) * 100)),
            originalAmountPaise: Number(order.original_amount_paise || 0),
            discountPaise: Number(order.discount_paise || 0),
            couponCode: order.coupon_code || "",
            status: order.status,
            paymentMethod: order.payment_method,
            providerPaymentId: order.provider_payment_id,
            googlePlayProductId: order.google_play_product_id || "",
            isTest: Boolean(order.is_test),
            createdAt: order.created_at,
            paidAt: order.paid_at,
            expiresAt: order.expires_at,
          }
        : null,
      grant: grantRow ? toGrantSummary(grantRow) : null,
      couponRedemption: couponRow
        ? {
            id: couponRow.id,
            couponId: couponRow.coupon_id,
            couponCode: couponRow.coupon_code,
            status: couponRow.status,
            discountPaise: Number(couponRow.discount_paise || 0),
            reservedAt: Number(couponRow.reserved_at || 0),
            redeemedAt: couponRow.redeemed_at ?? null,
            releasedAt: couponRow.released_at ?? null,
          }
        : null,
      events: (eventsRes.results || []).map((ev) => ({
        id: ev.id,
        orderId: ev.order_id,
        provider: ev.provider,
        providerEventId: ev.provider_event_id,
        eventType: ev.event_type,
        statusFrom: ev.status_from,
        statusTo: ev.status_to,
        payload: parseJsonObjectSafe(ev.payload_json),
        createdAt: Number(ev.created_at || 0),
      })),
    },
  });
});

// POST /api/admin/premium/orders/:orderId/refund - Atomically refund order & revoke linked grant
adminPremiumRoutes.post("/premium/orders/:orderId/refund", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const orderId = (c.req.param("orderId") || "").trim();
  const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;
  const reason = typeof body?.reason === "string" ? body.reason.trim().slice(0, 240) : "";

  if (!orderId) return adminError(c, 400, "ORDER_ID_REQUIRED", "orderId is required");
  if (!reason) return adminError(c, 400, "REASON_REQUIRED", "A non-empty refund reason is required");

  const order = await db
    .prepare("SELECT * FROM premium_orders WHERE id = ? LIMIT 1")
    .bind(orderId)
    .first<PremiumOrderRow>();
  if (!order) {
    return adminError(c, 404, "ORDER_NOT_FOUND", `Order '${orderId}' not found`);
  }

  const upperStatus = String(order.status || "").toUpperCase();
  if (upperStatus === "REFUNDED") {
    return adminError(c, 409, "ALREADY_REFUNDED", `Order '${orderId}' is already refunded`);
  }
  const hasGrant = await db
    .prepare("SELECT id FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
    .bind(orderId)
    .first<{ id: string }>()
    .catch(() => null);
  if (!["SUCCESS", "PAID", "CAPTURED"].includes(upperStatus) && !hasGrant) {
    return adminError(c, 400, "ORDER_NOT_REFUNDABLE", `Order with status '${upperStatus}' cannot be refunded`);
  }

  const now = Date.now();
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_ORDER_REFUNDED",
    description: `Refunded order '${orderId}' (${reason})`,
    targetType: "premium_order",
    targetId: orderId,
    metadata: {
      userId: order.user_id,
      amountPaise: Number(order.amount_paise || Math.round(Number(order.amount || 0) * 100)),
      reason,
      previousStatus: order.status,
    },
  });

  const res = await revokeOrderGrant(db, { orderId }, reason, user?.email || "admin", {
    grantStatus: "REFUNDED",
    markOrderRefunded: true,
    provider: "ADMIN_GRANT",
    eventType: "ADMIN_ORDER_REFUNDED",
    payloadJson: JSON.stringify({ orderId, reason, refundedBy: user?.email || "admin" }),
    extraStatements: [auditStmt],
    now,
  });

  if (res.notFound) {
    return adminError(c, 404, "ORDER_NOT_FOUND", `Order '${orderId}' not found`);
  }

  if (res.userId) {
    await maybeSendStudentPremiumNotification(
      c.env,
      db,
      res.userId,
      "premium_refunded",
      "Premium Order Refunded",
      `Your order ${orderId} was refunded: ${reason}`,
      body as Record<string, any>
    );
  }

  return c.json({
    success: true,
    data: {
      orderId,
      userId: res.userId || order.user_id,
      grantId: res.grantId || null,
      status: "REFUNDED",
      reason,
    },
  });
});

// Helper: resolve student user by UID, email, public_id, eve_id, username, or phone
async function resolveTargetStudentId(
  db: D1Database,
  rawIdentifier: string
): Promise<{ uid: string; email: string } | null> {
  const clean = rawIdentifier.trim();
  if (!clean) return null;

  if (clean.startsWith("pub_")) {
    try {
      const pubRow = await db
        .prepare("SELECT user_id FROM leaderboard_public_ids WHERE public_id = ? LIMIT 1")
        .bind(clean)
        .first<{ user_id?: string }>();
      if (pubRow?.user_id) {
        const u = await db
          .prepare("SELECT id, email FROM users WHERE id = ? LIMIT 1")
          .bind(pubRow.user_id)
          .first<{ id: string; email?: string }>();
        if (u) return { uid: u.id, email: u.email || "" };
      }
    } catch {}
  }

  if (clean.includes("@") && !clean.startsWith("@")) {
    const u = await db
      .prepare("SELECT id, email FROM users WHERE LOWER(email) = LOWER(?) LIMIT 1")
      .bind(clean)
      .first<{ id: string; email?: string }>();
    if (u) return { uid: u.id, email: u.email || "" };
    return null;
  }

  const byId = await db
    .prepare("SELECT id, email FROM users WHERE id = ? LIMIT 1")
    .bind(clean)
    .first<{ id: string; email?: string }>();
  if (byId) return { uid: byId.id, email: byId.email || "" };

  try {
    const handle = clean.startsWith("@") ? clean.slice(1).trim() : clean;
    const byProfile = await db
      .prepare(
        `SELECT id, email FROM users
         WHERE LOWER(COALESCE(eve_id, '')) = LOWER(?)
            OR LOWER(COALESCE(username, '')) = LOWER(?)
            OR LOWER(COALESCE(telegram_username, '')) = LOWER(?)
         LIMIT 1`
      )
      .bind(clean, handle, handle)
      .first<{ id: string; email?: string }>();
    if (byProfile) return { uid: byProfile.id, email: byProfile.email || "" };
  } catch {}

  const digits = normalizePhoneDigits(clean);
  if (digits.length >= 6) {
    try {
      const byPhone = await db
        .prepare("SELECT id, email FROM users WHERE phone_digits = ? LIMIT 1")
        .bind(digits)
        .first<{ id: string; email?: string }>();
      if (byPhone) return { uid: byPhone.id, email: byPhone.email || "" };
    } catch {}
    if (!digits.startsWith("91") && digits.length === 10) {
      try {
        const byIndiaPhone = await db
          .prepare("SELECT id, email FROM users WHERE phone_digits = ? LIMIT 1")
          .bind(`91${digits}`)
          .first<{ id: string; email?: string }>();
        if (byIndiaPhone) return { uid: byIndiaPhone.id, email: byIndiaPhone.email || "" };
      } catch {}
    }
    try {
      const byRawPhone = await db
        .prepare(
          "SELECT id, email FROM users WHERE REPLACE(REPLACE(REPLACE(REPLACE(COALESCE(phone, ''), '+', ''), ' ', ''), '-', ''), '(', '') LIKE ? LIMIT 1"
        )
        .bind(`%${digits}`)
        .first<{ id: string; email?: string }>();
      if (byRawPhone) return { uid: byRawPhone.id, email: byRawPhone.email || "" };
    } catch {}
  }

  return null;
}

// GET /api/admin/premium/users - Cursor-paginated, filterable, phone-first subscribers directory
adminPremiumRoutes.get("/premium/users", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  const in7d = now + 7 * 86_400_000;

  const rawLimit = c.req.query("limit");
  const parsedLimit = rawLimit !== undefined && rawLimit.trim() !== "" ? Number(rawLimit) : NaN;
  const limit = Number.isInteger(parsedLimit) && parsedLimit >= 1 ? Math.min(100, parsedLimit) : 50;
  const statusFilter = (c.req.query("status") || "ALL").trim().toUpperCase();
  const sortMode = (c.req.query("sort") || "EXPIRY").trim().toUpperCase();
  const qFilter = (c.req.query("q") || "").trim();
  const cursorObj = decodeCursor<{ s: string; v: number | string; id: string }>(c.req.query("cursor"));

  const [colsRes, tablesRes] = await Promise.all([
    db.prepare("PRAGMA table_info(users)").all<{ name: string }>().catch(() => ({ results: [] as { name: string }[] })),
    db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all<{ name: string }>().catch(() => ({ results: [] as { name: string }[] })),
  ]);
  const uCols = new Set((colsRes.results || []).map((r) => String(r?.name || "").toLowerCase()));
  const tables = new Set((tablesRes.results || []).map((r) => String(r?.name || "").toLowerCase()));

  const hasPubIds = tables.has("leaderboard_public_ids");
  const hasGrantsTable = tables.has("premium_entitlement_grants");

  const userSelectFields = [
    "u.email AS user_email",
    "u.display_name AS display_name",
    uCols.has("phone") ? "u.phone AS user_phone" : "'' AS user_phone",
    uCols.has("eve_id") ? "u.eve_id AS user_eve_id" : "'' AS user_eve_id",
    uCols.has("username") ? "u.username AS user_username" : "'' AS user_username",
    uCols.has("telegram_username") ? "u.telegram_username AS user_tg_username" : "'' AS user_tg_username",
    uCols.has("photo_url") ? "u.photo_url AS user_photo_url" : "'' AS user_photo_url",
    hasPubIds ? "lpi.public_id AS user_public_id" : "'' AS user_public_id",
  ].join(", ");

  // Unified subscriber summary per user across multi-grant table & legacy-only rows
  const sourceUnionSql = hasGrantsTable
    ? `SELECT
         user_id,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ${now}) THEN 1 ELSE 0 END) AS has_active,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 1 THEN 1 ELSE 0 END) AS has_lifetime,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 0 AND expires_at IS NOT NULL AND expires_at > ${now} AND expires_at <= ${in7d} THEN 1 ELSE 0 END) AS has_expiring,
         MAX(CASE WHEN UPPER(status) IN ('REVOKED', 'REFUNDED') THEN 1 ELSE 0 END) AS has_revoked,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 1 THEN 9999999999999 WHEN UPPER(status) = 'ACTIVE' THEN COALESCE(expires_at, 9999999999999) ELSE COALESCE(expires_at, 0) END) AS effective_expiry,
         MAX(updated_at) AS last_updated_at,
         MIN(created_at) AS first_created_at
       FROM (
         SELECT user_id, status, is_lifetime, expires_at, updated_at, created_at FROM premium_entitlement_grants
         UNION ALL
         SELECT pe.user_id, pe.status, pe.is_lifetime, pe.expires_at, pe.updated_at, pe.created_at
         FROM premium_entitlements pe
         WHERE NOT EXISTS (SELECT 1 FROM premium_entitlement_grants peg WHERE peg.user_id = pe.user_id)
       ) combined
       GROUP BY user_id`
    : `SELECT
         user_id,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ${now}) THEN 1 ELSE 0 END) AS has_active,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 1 THEN 1 ELSE 0 END) AS has_lifetime,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 0 AND expires_at IS NOT NULL AND expires_at > ${now} AND expires_at <= ${in7d} THEN 1 ELSE 0 END) AS has_expiring,
         MAX(CASE WHEN UPPER(status) IN ('REVOKED', 'REFUNDED') THEN 1 ELSE 0 END) AS has_revoked,
         MAX(CASE WHEN UPPER(status) = 'ACTIVE' AND is_lifetime = 1 THEN 9999999999999 WHEN UPPER(status) = 'ACTIVE' THEN COALESCE(expires_at, 9999999999999) ELSE COALESCE(expires_at, 0) END) AS effective_expiry,
         MAX(updated_at) AS last_updated_at,
         MIN(created_at) AS first_created_at
       FROM premium_entitlements
       GROUP BY user_id`;

  const whereParts: string[] = [];
  const bindings: any[] = [];

  if (statusFilter === "ACTIVE") {
    whereParts.push("s.has_active = 1");
  } else if (statusFilter === "EXPIRING") {
    whereParts.push("s.has_active = 1 AND s.has_lifetime = 0 AND s.has_expiring = 1");
  } else if (statusFilter === "EXPIRED") {
    whereParts.push("s.has_active = 0 AND s.has_revoked = 0");
  } else if (statusFilter === "REVOKED") {
    whereParts.push("s.has_active = 0 AND s.has_revoked = 1");
  }

  if (qFilter) {
    const like = `%${qFilter.toLowerCase()}%`;
    const qParts: string[] = [
      "LOWER(s.user_id) LIKE ?",
      "LOWER(COALESCE(u.display_name, '')) LIKE ?",
      "LOWER(COALESCE(u.email, '')) LIKE ?",
    ];
    bindings.push(like, like, like);
    if (uCols.has("eve_id")) {
      qParts.push("LOWER(COALESCE(u.eve_id, '')) LIKE ?");
      bindings.push(like);
    }
    if (uCols.has("username")) {
      qParts.push("LOWER(COALESCE(u.username, '')) LIKE ?");
      bindings.push(like);
    }
    if (uCols.has("telegram_username")) {
      qParts.push("LOWER(COALESCE(u.telegram_username, '')) LIKE ?");
      bindings.push(like);
    }
    if (hasPubIds) {
      qParts.push("LOWER(COALESCE(lpi.public_id, '')) LIKE ?");
      bindings.push(like);
    }
    const qDigits = normalizePhoneDigits(qFilter);
    if (qDigits.length >= 4) {
      if (uCols.has("phone_digits")) {
        qParts.push("COALESCE(u.phone_digits, '') LIKE ?");
        bindings.push(`%${qDigits}%`);
      } else if (uCols.has("phone")) {
        qParts.push("COALESCE(u.phone, '') LIKE ?");
        bindings.push(`%${qDigits}%`);
      }
    }
    whereParts.push(`(${qParts.join(" OR ")})`);
  }

  const effectiveSort = sortMode === "NAME" ? "NAME" : sortMode === "NEWEST" ? "NEWEST" : "EXPIRY";
  if (cursorObj && cursorObj.s === effectiveSort && typeof cursorObj.id === "string" && cursorObj.id) {
    if (effectiveSort === "NAME") {
      const v = String(cursorObj.v || "").toLowerCase();
      whereParts.push(
        "(LOWER(COALESCE(u.display_name, 'student')) > ? OR (LOWER(COALESCE(u.display_name, 'student')) = ? AND s.user_id > ?))"
      );
      bindings.push(v, v, cursorObj.id);
    } else if (effectiveSort === "NEWEST") {
      const v = Number(cursorObj.v || 0);
      whereParts.push("(s.last_updated_at < ? OR (s.last_updated_at = ? AND s.user_id > ?))");
      bindings.push(v, v, cursorObj.id);
    } else {
      const v = Number(cursorObj.v || 0);
      whereParts.push("(s.effective_expiry < ? OR (s.effective_expiry = ? AND s.user_id > ?))");
      bindings.push(v, v, cursorObj.id);
    }
  }

  const orderBySql =
    effectiveSort === "NAME"
      ? "LOWER(COALESCE(u.display_name, 'student')) ASC, s.user_id ASC"
      : effectiveSort === "NEWEST"
      ? "s.last_updated_at DESC, s.user_id ASC"
      : "s.effective_expiry DESC, s.user_id ASC";

  const whereSql = whereParts.length > 0 ? `WHERE ${whereParts.join(" AND ")}` : "";
  const pageSql = `
    WITH sub AS (${sourceUnionSql})
    SELECT s.*, ${userSelectFields}
    FROM sub s
    LEFT JOIN users u ON u.id = s.user_id
    ${hasPubIds ? "LEFT JOIN leaderboard_public_ids lpi ON lpi.user_id = s.user_id" : ""}
    ${whereSql}
    ORDER BY ${orderBySql}
    LIMIT ?
  `;

  const { results: rawPageRows } = await db
    .prepare(pageSql)
    .bind(...bindings, limit + 1)
    .all<any>();

  const rows = rawPageRows || [];
  const hasMore = rows.length > limit;
  const pageRows = hasMore ? rows.slice(0, limit) : rows;
  const pageUserIds = pageRows.map((r) => String(r.user_id || "")).filter(Boolean);

  const legacyByUser = new Map<string, PremiumEntitlementRow>();
  const grantsByUser = new Map<string, any[]>();

  if (pageUserIds.length > 0) {
    const placeholders = pageUserIds.map(() => "?").join(",");
    const [legacyRes, grantsRes] = await Promise.all([
      db
        .prepare(`SELECT * FROM premium_entitlements WHERE user_id IN (${placeholders})`)
        .bind(...pageUserIds)
        .all<PremiumEntitlementRow>()
        .catch(() => ({ results: [] as PremiumEntitlementRow[] })),
      hasGrantsTable
        ? db
            .prepare(
              `SELECT * FROM premium_entitlement_grants
               WHERE user_id IN (${placeholders})
               ORDER BY updated_at DESC, created_at DESC`
            )
            .bind(...pageUserIds)
            .all<PremiumEntitlementGrantRow>()
            .catch(() => ({ results: [] as PremiumEntitlementGrantRow[] }))
        : Promise.resolve({ results: [] as PremiumEntitlementGrantRow[] }),
    ]);
    for (const l of legacyRes.results || []) {
      legacyByUser.set(l.user_id, l);
    }
    for (const g of grantsRes.results || []) {
      if (!grantsByUser.has(g.user_id)) grantsByUser.set(g.user_id, []);
      grantsByUser.get(g.user_id)!.push(toGrantSummary(g, now));
    }
  }

  const list = pageRows.map((row) => {
    const uid = String(row.user_id || "");
    const legacy = legacyByUser.get(uid);
    const userGrants = grantsByUser.get(uid) || [];
    const activeGrant = userGrants.find((g) => g.effectiveStatus === "ACTIVE") || userGrants[0];
    const masked = maskPhoneNumber(row.user_phone);

    let status = "EXPIRED";
    if (Number(row.has_active || 0) === 1) status = "ACTIVE";
    else if (Number(row.has_revoked || 0) === 1) status = "REVOKED";
    else if (legacy && String(legacy.status || "").toUpperCase() === "REVOKED") status = "REVOKED";

    return {
      userId: uid,
      email: row.user_email || "",
      displayName: row.display_name || "Student",
      maskedPhone: masked.maskedPhone,
      hasPhone: masked.hasPhone,
      eveId: row.user_eve_id || "",
      publicId: row.user_public_id || "",
      username: row.user_tg_username || row.user_username || "",
      photoUrl: row.user_photo_url || "",
      planId: legacy?.plan_id || activeGrant?.planId || "default",
      planName: legacy?.plan_name || activeGrant?.planName || "Premium Pro",
      scopeType: activeGrant?.scopeType || "GLOBAL",
      scopeExamId: activeGrant?.scopeExamId || "",
      paymentOrderId: legacy?.payment_order_id || activeGrant?.orderId || "",
      providerPaymentId: legacy?.payment_provider_id || activeGrant?.source || "",
      activatedAt: legacy?.activated_at ?? activeGrant?.startsAt ?? 0,
      expiresAt: legacy ? legacy.expires_at : activeGrant?.expiresAt ?? null,
      isLifetime: Boolean(row.has_lifetime || legacy?.is_lifetime || activeGrant?.isLifetime),
      status,
      source: legacy?.source || activeGrant?.source || "",
      createdAt: Number(legacy?.created_at || row.first_created_at || 0),
      updatedAt: Number(legacy?.updated_at || row.last_updated_at || 0),
      grants: userGrants,
    };
  });

  const lastRow = pageRows[pageRows.length - 1];
  const nextCursor =
    hasMore && lastRow
      ? encodeCursor({
          s: effectiveSort,
          v:
            effectiveSort === "NAME"
              ? String(lastRow.display_name || "student").toLowerCase()
              : effectiveSort === "NEWEST"
              ? Number(lastRow.last_updated_at || 0)
              : Number(lastRow.effective_expiry || 0),
          id: String(lastRow.user_id),
        })
      : null;

  return c.json({
    success: true,
    nextCursor,
    hasMore,
    data: list,
  });
});

// POST /api/admin/premium/users/grant - Manually grant Premium (phone/EV-ID/username/email/userId, planId defaults, atomic settlement)
adminPremiumRoutes.post("/premium/users/grant", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = (await c.req.json().catch(() => ({}))) as Record<string, any>;
  const userIdOrEmail = String(
    body.userIdOrEmail ||
      body.userId ||
      body.identifier ||
      body.publicId ||
      body.phone ||
      body.username ||
      body.email ||
      ""
  ).trim();
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 240) : "";

  if (!userIdOrEmail) {
    return adminError(c, 400, "USER_REQUIRED", "userId, email, phone, publicId, or username is required");
  }

  let planRow: PremiumPlanRow | null = null;
  const requestedPlanId = typeof body.planId === "string" ? body.planId.trim() : "";
  if (requestedPlanId && requestedPlanId !== "admin_grant") {
    planRow = await db
      .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
      .bind(requestedPlanId)
      .first<PremiumPlanRow>()
      .catch(() => null);
  }

  const rawScopeType = String(
    body.scopeType !== undefined ? body.scopeType : planRow?.scope_type || "GLOBAL"
  )
    .trim()
    .toUpperCase();
  if (rawScopeType !== "GLOBAL" && rawScopeType !== "EXAM") {
    return adminError(c, 400, "INVALID_SCOPE_TYPE", "scopeType must be GLOBAL or EXAM");
  }
  const scopeType: "GLOBAL" | "EXAM" = rawScopeType === "EXAM" ? "EXAM" : "GLOBAL";
  const scopeExamId =
    scopeType === "EXAM"
      ? String(body.scopeExamId !== undefined ? body.scopeExamId : planRow?.scope_exam_id || "").trim()
      : "";

  if (scopeType === "EXAM") {
    if (!scopeExamId) {
      return adminError(c, 400, "EXAM_ID_REQUIRED", "scopeExamId is required when scopeType is EXAM");
    }
    const examExists = await db
      .prepare("SELECT id FROM exams WHERE id = ? LIMIT 1")
      .bind(scopeExamId)
      .first<{ id: string }>()
      .catch(() => null);
    if (!examExists) {
      return adminError(c, 404, "EXAM_NOT_FOUND", `Exam '${scopeExamId}' not found`);
    }
  }

  let planName =
    typeof body.planName === "string" && body.planName.trim()
      ? body.planName.trim()
      : planRow?.name || "Admin Premium Access";
  if (planName.length > 100) {
    return adminError(c, 400, "INVALID_PLAN_NAME", "planName cannot exceed 100 characters");
  }

  const isLifetime = body.isLifetime !== undefined ? Boolean(body.isLifetime) : Boolean(planRow?.is_lifetime);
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
    const rawDays = body.durationDays !== undefined ? body.durationDays : planRow?.duration_days;
    if (rawDays === undefined || rawDays === null || rawDays === "") {
      return adminError(c, 400, "DURATION_REQUIRED", "durationDays is required when isLifetime is false");
    }
    const parsedDays = Number(rawDays);
    if (!Number.isInteger(parsedDays) || isNaN(parsedDays) || parsedDays < 1 || parsedDays > 3650) {
      return adminError(c, 400, "INVALID_DURATION", "durationDays must be an integer between 1 and 3650");
    }
    durationDays = parsedDays;
  }

  const resolvedUser = await resolveTargetStudentId(db, userIdOrEmail);
  if (!resolvedUser) {
    return adminError(c, 404, "USER_NOT_FOUND", `User '${userIdOrEmail}' not found`);
  }
  const targetUid = resolvedUser.uid;
  const now = Date.now();
  const orderId = `ADMIN_${now}_${crypto.randomUUID().slice(0, 8).toUpperCase()}`;
  const effectivePlanId = requestedPlanId || planRow?.id || "admin_grant";

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_GRANTED",
    description:
      `Granted ${isLifetime ? "Lifetime" : `${durationDays}d`} ${scopeType}${scopeExamId ? `:${scopeExamId}` : ""} premium to user '${targetUid}'` +
      (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: targetUid,
    metadata: {
      planId: effectivePlanId,
      planName,
      durationDays,
      isLifetime,
      scopeType,
      ...(scopeExamId ? { scopeExamId } : {}),
      ...(reason ? { reason } : {}),
    },
  });

  const settlement = await settlePremiumOrder(db, {
    orderId,
    userId: targetUid,
    userEmail: resolvedUser.email,
    planId: effectivePlanId,
    planName,
    scopeType,
    scopeExamId,
    durationDays,
    isLifetime,
    amount: 0,
    amountPaise: 0,
    currency: "INR",
    paymentMethod: "admin_grant",
    provider: "ADMIN_GRANT",
    providerOrderId: orderId,
    providerPaymentId: user.email || "admin",
    settlementPaymentId: "",
    grantSource: "ADMIN_GRANTED",
    settledBy: user.email || "admin",
    eventType: "ADMIN_GRANT_CREATED",
    planSnapshotJson: planRow
      ? JSON.stringify({
          id: planRow.id,
          slug: planRow.slug,
          name: planRow.name,
          pricePaise: planRow.price_paise,
          scopeType,
          scopeExamId,
          durationDays,
          isLifetime,
        })
      : JSON.stringify({ id: effectivePlanId, name: planName, scopeType, scopeExamId, durationDays, isLifetime }),
    metadataJson: JSON.stringify({ ...(reason ? { reason } : {}), grantedBy: user.email || "admin" }),
    extraStatements: [auditStmt],
    now,
  });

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

  return c.json({
    success: true,
    data: {
      ...(settlement.legacyEntitlement || {
        user_id: targetUid,
        plan_id: effectivePlanId,
        plan_name: planName,
        payment_order_id: orderId,
        is_lifetime: isLifetime ? 1 : 0,
        status: "ACTIVE",
        source: "ADMIN_GRANTED",
      }),
      grant: settlement.grant || null,
      scopeType,
      scopeExamId,
      orderId,
    },
  });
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
    const latestGlobalGrant = await db
      .prepare(
        `SELECT id FROM premium_entitlement_grants
         WHERE user_id = ? AND scope_type = 'GLOBAL'
         ORDER BY COALESCE(expires_at, 0) DESC, updated_at DESC LIMIT 1`
      )
      .bind(userId)
      .first<{ id: string }>()
      .catch(() => null);
    if (latestGlobalGrant?.id) {
      batch.push(
        db
          .prepare("UPDATE premium_entitlement_grants SET expires_at = ?, status = 'ACTIVE', updated_at = ? WHERE id = ?")
          .bind(newExpiresAt, now, latestGlobalGrant.id)
      );
    }
  } catch {}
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

// POST /api/admin/premium/users/revoke - Revoke Premium (supports targeted grantId/orderId or full user revoke)
adminPremiumRoutes.post("/premium/users/revoke", requirePermission("manage_premium"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const userId = String(body.userId || "").trim();
  const grantId = String(body.grantId || "").trim();
  const orderId = String(body.orderId || "").trim();
  const reason = typeof body.reason === "string" ? body.reason.trim().slice(0, 240) : "";

  if (!userId && !grantId && !orderId) {
    return adminError(c, 400, "USER_ID_REQUIRED", "userId is required");
  }

  const now = Date.now();

  // Isolated single-grant / single-order revocation path
  if (grantId || orderId) {
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_REVOKED",
      description: `Revoked grant '${grantId || orderId}'` + (reason ? ` (${reason})` : ""),
      targetType: "user",
      targetId: userId || grantId || orderId,
      metadata: { ...(grantId ? { grantId } : {}), ...(orderId ? { orderId } : {}), ...(reason ? { reason } : {}) },
    });
    const res = await revokeOrderGrant(
      db,
      { grantId: grantId || undefined, orderId: orderId || undefined },
      reason || "Revoked by admin",
      user.email || "admin",
      {
        grantStatus: "REVOKED",
        markOrderRefunded: false,
        provider: "ADMIN_GRANT",
        eventType: "ADMIN_GRANT_REVOKED",
        extraStatements: [auditStmt],
        now,
      }
    );
    if (res.notFound) {
      return adminError(c, 404, "ENTITLEMENT_NOT_FOUND", "Target grant or order not found");
    }
    if (res.userId) {
      await maybeSendStudentPremiumNotification(
        c.env,
        db,
        res.userId,
        "premium_revoked",
        "Premium Access Updated",
        reason ? `Your Premium access was revoked: ${reason}` : "Your Premium subscription was revoked by an administrator.",
        body
      );
    }
    return c.json({ success: true, data: { userId: res.userId || userId, grantId: res.grantId, status: "REVOKED" } });
  }

  const existing = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>();
  const existingGrants = await db
    .prepare("SELECT * FROM premium_entitlement_grants WHERE user_id = ?")
    .bind(userId)
    .all<PremiumEntitlementGrantRow>()
    .then((r) => r.results || [])
    .catch(() => []);

  if (!existing && existingGrants.length === 0) {
    return adminError(c, 404, "ENTITLEMENT_NOT_FOUND", "User has no existing premium entitlement");
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "PREMIUM_REVOKED",
    description: `Revoked premium for user '${userId}'` + (reason ? ` (${reason})` : ""),
    targetType: "user",
    targetId: userId,
    metadata: reason ? { reason } : {},
  });

  const batch: D1PreparedStatement[] = [auditStmt];
  if (existing) {
    batch.unshift(
      db.prepare("UPDATE premium_entitlements SET status = 'REVOKED', updated_at = ? WHERE user_id = ?").bind(now, userId)
    );
  }
  if (existingGrants.length > 0) {
    batch.unshift(
      db
        .prepare("UPDATE premium_entitlement_grants SET status = 'REVOKED', updated_at = ? WHERE user_id = ? AND status = 'ACTIVE'")
        .bind(now, userId)
    );
  } else {
    // Keep derived cache statement happy if only grants existed
    const updatedGrants = existingGrants.map((g) => ({ ...g, status: "REVOKED" as const, updated_at: now }));
    const derived = prepareDerivedGlobalCacheStatement(db, userId, updatedGrants, now);
    if (derived) batch.push(derived);
  }

  try {
    const hasEventTable = await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'premium_entitlement_events'")
      .bind()
      .first();
    if (hasEventTable) {
      const refName = existing?.plan_name || existingGrants[0]?.plan_name || "Premium Pro";
      const refExp = Number(existing?.expires_at || existingGrants[0]?.expires_at || 0);
      const refLife = existing?.is_lifetime ?? existingGrants[0]?.is_lifetime ? 1 : 0;
      const wasActive =
        existing?.status === "ACTIVE" || existingGrants.some((g) => g.status === "ACTIVE") ? 1 : 0;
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
            refName,
            wasActive,
            refName,
            refExp,
            refLife,
            refName,
            refExp,
            refLife,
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

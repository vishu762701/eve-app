// ============================================================================
// Automated Premium Purchase, Google Play Billing & Verification Routes
// ============================================================================

import { Hono } from "hono";
import { checkRateLimit } from "../middleware/rateLimiter";
import {
  defaultPlayBillingProvider,
  getConfiguredPlayPackageName,
  PaymentProvider,
  sha256Hex,
  timingSafeEqualStrings,
} from "../services/playBillingProvider";
import {
  getAdminOrOwnerPremiumAccess,
  getPremiumAccess,
  getStudentPremiumStatusAndAccess,
  getStudentPremiumStatusPayload,
  isUserPremium,
} from "../services/premiumAccess";
import {
  evaluateCouponEligibility,
  releaseCouponReservation,
  reserveCouponAtomically,
} from "../services/premiumCoupons";
import { getPremiumGates } from "../services/premiumGates";
import {
  GrantSource,
  hasDurableRefundTombstone,
  hasTokenWideSubscriptionRevocation,
  reconcileSubscriptionGrantsByToken,
  revokeOrderGrant,
  settlePremiumOrder,
  SettlementProvider,
} from "../services/premiumSettlement";
import { alertNewUpiOrder } from "../services/telegramAdminAlerts";
import {
  AuthUser,
  Env,
  PremiumConfigRow,
  PremiumEntitlementGrantRow,
  PremiumEntitlementRow,
  PremiumOrderRow,
  PremiumPlanRow,
} from "../types";
import { AuditActionOptions, prepareAdminAuditLog } from "../util/auditLog";

export { getAdminOrOwnerPremiumAccess, getPremiumAccess, isUserPremium };

const DEFAULT_CONFIG: PremiumConfigRow = {
  id: "default",
  is_enabled: 1,
  plan_name: "Premium Pro",
  price_inr: 99,
  currency: "INR",
  duration_days: 30,
  is_lifetime: 0,
  description: "Unlock all eligible tests & unlimited reattempts without the 3-attempt restriction.",
  benefits_json: JSON.stringify([
    "Access to all eligible tests",
    "Unlimited eligible reattempts",
    "No normal 3-attempt restriction while Premium is active",
  ]),
  qr_enabled: 1,
  upi_enabled: 1,
  session_expiry_minutes: 10,
  merchant_vpa: "evemocktest@upi",
  merchant_name: "Eve Mock Test",
  webhook_secret: "", // retired: never trust a database or client default for payment authorization
  updated_at: 0,
  updated_by: "admin",
};

/**
 * Production webhooks require a strong server-only signing secret.
 * A previously shipped, publicly known development value must never authorize payments.
 */
export function premiumWebhookSecret(env: Env): string | null {
  const secret = env.PREMIUM_WEBHOOK_SECRET?.trim();
  if (!secret || secret.length < 32 || secret === "eve_whsec_dev") return null;
  return secret;
}

export function resolveCheckoutMode(env: Pick<Env, "PREMIUM_CHECKOUT_MODE">): "play_billing" | "legacy_upi" {
  const raw = String(env.PREMIUM_CHECKOUT_MODE || "").trim().toLowerCase();
  return raw === "legacy_upi" ? "legacy_upi" : "play_billing";
}

export async function getPremiumConfig(db: D1Database): Promise<PremiumConfigRow> {
  try {
    const row = await db.prepare("SELECT * FROM premium_config WHERE id = 'default'").first<PremiumConfigRow>();
    if (row) return row;
  } catch (_e) {}
  return DEFAULT_CONFIG;
}

export async function activateUserPremium(
  db: D1Database,
  userId: string,
  planId: string,
  planName: string,
  paymentOrderId: string,
  providerPaymentId: string,
  durationDays: number,
  isLifetime: boolean,
  source: string = "PAYMENT",
  adminAudit?: { user: AuthUser; options: AuditActionOptions },
  scopeOptions?: { scopeType?: "GLOBAL" | "EXAM"; scopeExamId?: string }
): Promise<PremiumEntitlementRow> {
  const now = Date.now();
  const normalizedSource = String(source || "PAYMENT").toUpperCase();
  const grantSource: GrantSource =
    normalizedSource === "PLAY_BILLING"
      ? "PLAY_BILLING"
      : normalizedSource === "PAYMENT"
      ? "PAYMENT"
      : normalizedSource === "TRIAL"
      ? "TRIAL"
      : "ADMIN_GRANTED";
  const provider: SettlementProvider =
    grantSource === "PLAY_BILLING"
      ? "PLAY_BILLING"
      : grantSource === "PAYMENT"
      ? "LEGACY_WEBHOOK"
      : "ADMIN_GRANT";

  const extraStatements: D1PreparedStatement[] = [];
  if (adminAudit) {
    const { stmt: auditStmt } = prepareAdminAuditLog(db, adminAudit.user, adminAudit.options);
    extraStatements.push(auditStmt);
  }

  const settlement = await settlePremiumOrder(db, {
    orderId: paymentOrderId,
    userId,
    planId: planId || "default",
    planName: planName || "Premium Pro",
    scopeType: scopeOptions?.scopeType === "EXAM" ? "EXAM" : "GLOBAL",
    scopeExamId: scopeOptions?.scopeType === "EXAM" ? String(scopeOptions.scopeExamId || "").trim() : "",
    durationDays,
    isLifetime,
    amount: 0,
    amountPaise: 0,
    currency: "INR",
    paymentMethod: provider === "ADMIN_GRANT" ? "admin_grant" : "legacy",
    provider,
    providerOrderId: paymentOrderId,
    providerPaymentId,
    settlementPaymentId: provider === "LEGACY_WEBHOOK" ? providerPaymentId : "",
    grantSource,
    settledBy: adminAudit?.user?.email || (provider === "LEGACY_WEBHOOK" ? "legacy_webhook" : "system"),
    legacySourceOverride: source,
    legacyProviderIdOverride: providerPaymentId,
    extraStatements,
    now,
  });

  if (settlement.legacyEntitlement) {
    return settlement.legacyEntitlement;
  }

  const fallbackRow = await db
    .prepare("SELECT * FROM premium_entitlements WHERE user_id = ?")
    .bind(userId)
    .first<PremiumEntitlementRow>()
    .catch(() => null);
  if (fallbackRow) return fallbackRow;

  return {
    user_id: userId,
    plan_id: planId,
    plan_name: planName,
    payment_order_id: paymentOrderId,
    payment_provider_id: providerPaymentId,
    activated_at: now,
    expires_at: isLifetime ? null : now + durationDays * 86400000,
    is_lifetime: isLifetime ? 1 : 0,
    status: "ACTIVE",
    source,
    created_at: now,
    updated_at: now,
  };
}

// Helper for HMAC-SHA256 signature verification in Web Crypto
async function verifyHmacSha256(secret: string, bodyText: string, expectedSignatureHex: string): Promise<boolean> {
  try {
    const encoder = new TextEncoder();
    const key = await crypto.subtle.importKey(
      "raw",
      encoder.encode(secret),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["verify"]
    );
    if (!/^[0-9a-fA-F]{64}$/.test(expectedSignatureHex)) return false;
    const signature = new Uint8Array(expectedSignatureHex.match(/.{2}/g)!.map((b) => parseInt(b, 16)));
    return await crypto.subtle.verify("HMAC", key, signature, encoder.encode(bodyText));
  } catch (_e) {
    return false;
  }
}

const RECOGNIZED_NON_PURCHASED_SUB_STATES = new Set([
  "SUBSCRIPTION_STATE_CANCELED",
  "SUBSCRIPTION_STATE_ON_HOLD",
  "SUBSCRIPTION_STATE_PAUSED",
  "SUBSCRIPTION_STATE_EXPIRED",
  "SUBSCRIPTION_STATE_PENDING",
  "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED",
]);

function isUniqueConstraintErr(err: unknown): boolean {
  const msg = String((err as any)?.message || err || "").toLowerCase();
  return (
    msg.includes("unique constraint") ||
    msg.includes("constraint failed") ||
    msg.includes("sqlite_constraint")
  );
}

async function isRecoverableTokenSuspension(
  db: D1Database,
  grant: { order_id: string; status: string } | null
): Promise<boolean> {
  if (!grant || String(grant.status || "").toUpperCase() !== "REVOKED") return false;
  if (!grant.order_id) return false;
  const lastStateEvent = await db
    .prepare(
      `SELECT status_to FROM premium_payment_events
       WHERE order_id = ?
         AND status_to NOT IN ('DEDUPLICATED', 'OUT_OF_ORDER_IGNORED', 'RECORDED', 'OK', 'PENDING')
         AND status_to NOT LIKE 'SUB_%'
       ORDER BY created_at DESC, rowid DESC LIMIT 1`
    )
    .bind(grant.order_id)
    .first<{ status_to: string }>()
    .catch(() => null);
  const statusTo = String(lastStateEvent?.status_to || "").toUpperCase();
  return statusTo === "ON_HOLD" || statusTo === "PAUSED";
}

async function matchesExternalAccount(boundAccountId: string, userId: string): Promise<boolean> {
  const clean = boundAccountId.trim();
  if (!clean) return false;
  if (clean === userId) return true;
  const uidHash = await sha256Hex(userId);
  return clean.toLowerCase() === uidHash.toLowerCase();
}

async function recordRtdnEventSafely(
  db: D1Database,
  params: {
    orderId: string;
    providerEventId: string;
    eventType: string;
    statusFrom: string;
    statusTo: string;
    payloadJson: string;
    now: number;
  }
): Promise<{ deduplicated: boolean }> {
  try {
    await db
      .prepare(
        `INSERT INTO premium_payment_events (
           id, order_id, provider, provider_event_id, event_type,
           status_from, status_to, payload_json, created_at
         ) VALUES (?, ?, 'PLAY_BILLING', ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        `PEV_${crypto.randomUUID()}`,
        params.orderId,
        params.providerEventId,
        params.eventType,
        params.statusFrom,
        params.statusTo,
        params.payloadJson,
        params.now
      )
      .run();
    return { deduplicated: false };
  } catch (err) {
    if (isUniqueConstraintErr(err)) return { deduplicated: true };
    throw err;
  }
}

function decodeBase64Utf8(b64: string): string {
  const normalized = b64.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(normalized);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return new TextDecoder().decode(bytes);
}

function parseJsonSafe<T = any>(raw: string | undefined | null, fallback: T): T {
  if (!raw) return fallback;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

export function createPremiumRoutes(deps?: {
  playProvider?: PaymentProvider;
  fetchImpl?: typeof fetch;
}) {
  const playProvider = deps?.playProvider ?? defaultPlayBillingProvider;
  const fetchImpl = deps?.fetchImpl ?? fetch;

  const router = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

  // GET /api/premium/plan - Public/Student plan details, multi-plan catalog, and checkout mode
  router.get("/plan", async (c) => {
    const db = c.env.DB;
    const config = await getPremiumConfig(db);

    let benefits: string[] = [];
    try {
      benefits = JSON.parse(config.benefits_json);
    } catch (_e) {
      benefits = [
        "Access to all eligible tests",
        "Unlimited eligible reattempts",
        "No normal 3-attempt restriction while Premium is active",
      ];
    }

    const checkoutMode = resolveCheckoutMode(c.env);
    const playReady = playProvider.isConfigured(c.env);
    const legacyReady = Boolean(premiumWebhookSecret(c.env));
    const paymentReady = checkoutMode === "play_billing" ? playReady : legacyReady;

    const paymentMethods: string[] = [];
    if (paymentReady && config.is_enabled) {
      if (checkoutMode === "play_billing") {
        paymentMethods.push("play_billing");
      } else {
        if (config.qr_enabled) paymentMethods.push("qr");
        if (config.upi_enabled) paymentMethods.push("upi");
      }
    }

    let plans: Array<Record<string, unknown>> = [];
    try {
      const { results } = await db
        .prepare(
          `SELECT * FROM premium_plans
           WHERE is_active = 1 AND COALESCE(is_archived, 0) = 0
           ORDER BY sort_order ASC, created_at ASC`
        )
        .all<PremiumPlanRow>();
      plans = (results || []).map((p) => {
        const pricePaise = Number(p.price_paise || p.price_inr * 100);
        const compareAt = p.compare_at_price_paise === null || p.compare_at_price_paise === undefined
          ? null
          : Number(p.compare_at_price_paise);
        const discountPct =
          compareAt !== null && compareAt > pricePaise && compareAt > 0
            ? Math.round(((compareAt - pricePaise) * 100) / compareAt)
            : 0;
        return {
          id: p.id,
          slug: p.slug,
          name: p.name,
          description: p.description,
          pricePaise,
          compareAtPricePaise: compareAt,
          priceInr: Number(p.price_inr || Math.round((p.price_paise || 0) / 100)),
          discountPct,
          currency: p.currency || "INR",
          durationDays: Number(p.duration_days || 30),
          isLifetime: Boolean(p.is_lifetime),
          validUntil: p.valid_until ?? null,
          scopeType: p.scope_type || "GLOBAL",
          scopeExamId: p.scope_exam_id || "",
          googlePlayProductId: p.google_play_product_id || "",
          googlePlayBasePlanId: p.google_play_base_plan_id || "",
          badgeText: p.badge_text || "",
          benefits: parseJsonSafe<string[]>(p.benefits_json, []),
          sortOrder: Number(p.sort_order || 0),
        };
      });
    } catch {
      plans = [];
    }

    const gates = await getPremiumGates(db);

    return c.json({
      success: true,
      data: {
        isEnabled: Boolean(config.is_enabled) && paymentReady,
        checkoutMode,
        planId: config.id,
        planName: config.plan_name,
        priceInr: config.price_inr,
        currency: config.currency,
        durationDays: config.duration_days,
        isLifetime: Boolean(config.is_lifetime),
        description: config.description,
        benefits,
        paymentMethods,
        qrEnabled: checkoutMode === "legacy_upi" && Boolean(config.qr_enabled),
        upiEnabled: checkoutMode === "legacy_upi" && Boolean(config.upi_enabled),
        sessionExpiryMinutes: config.session_expiry_minutes,
        plans,
        gates,
      },
    });
  });

  // GET /api/premium/status - Authenticated student's current Premium entitlement status + multi-grant breakdown
  router.get("/status", async (c) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return c.json({ success: false, error: "Unauthorized" }, 401);
    }

    const db = c.env.DB;
    const now = Date.now();
    const examId = (c.req.query("examId") || "").trim() || undefined;

    try {
      const adminAccess = await getAdminOrOwnerPremiumAccess(db, user, c.env);
      if (adminAccess.isPrivileged) {
        return c.json({
          success: true,
          data: {
            isPremium: true,
            status: "ACTIVE",
            planName: adminAccess.isOwner ? "EVE Owner Access" : "EVE Admin Access",
            activatedAt: 0,
            expiresAt: null,
            isLifetime: true,
            source: adminAccess.isOwner ? "OWNER" : "ADMIN",
            globalActive: true,
            examActive: Boolean(examId),
            hasAccess: true,
            grants: [],
          },
        });
      }

      const { legacy, grants, access } = await getStudentPremiumStatusAndAccess(db, user.uid, examId, { now });

      return c.json({
        success: true,
        data: {
          isPremium: legacy.isPremium,
          status: legacy.status,
          planName: legacy.planName,
          activatedAt: legacy.activatedAt,
          expiresAt: legacy.expiresAt,
          isLifetime: legacy.isLifetime,
          source: legacy.source,
          globalActive: access.globalActive,
          ...(examId ? { examActive: access.examActive, hasAccess: access.hasAccess } : {}),
          grants,
        },
      });
    } catch (err: any) {
      // R26: Never leak internal D1/runtime exception messages to HTTP 500 clients.
      console.error("[premium/status] error:", err);
      return c.json({ success: false, error: "Failed to load premium status." }, 500);
    }
  });

  // POST /api/premium/coupons/validate - Rate-limited student coupon check
  router.post("/coupons/validate", async (c) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return c.json({ success: false, error: "Unauthorized" }, 401);
    }

    const db = c.env.DB;
    const { limited, retryAfter } = await checkRateLimit(db, `uid:${user.uid}:coupon_validate`, 15, 600);
    if (limited) {
      c.header("Retry-After", String(retryAfter));
      return c.json(
        {
          success: false,
          code: "RATE_LIMITED",
          error: "Too many coupon checks. Please wait before trying again.",
        },
        429
      );
    }

    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return c.json({ success: false, code: "INVALID_REQUEST", error: "JSON object body is required" }, 400);
    }

    const couponCode = typeof body.couponCode === "string" ? body.couponCode.trim() : typeof body.code === "string" ? body.code.trim() : "";
    const planId = typeof body.planId === "string" && body.planId.trim() ? body.planId.trim() : "default";

    let plan = await db
      .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
      .bind(planId)
      .first<PremiumPlanRow>()
      .catch(() => null);
    let originalAmountPaise = 0;

    if (plan) {
      if (Number(plan.is_archived || 0) === 1 || Number(plan.is_active || 0) !== 1) {
        return c.json({ success: false, code: "PLAN_INACTIVE", error: "Selected plan is inactive or archived." }, 400);
      }
      originalAmountPaise = Number(plan.price_paise || Number(plan.price_inr || 0) * 100);
    } else if (planId === "default") {
      const config = await getPremiumConfig(db);
      if (!config.is_enabled) {
        return c.json({ success: false, code: "PLAN_INACTIVE", error: "Selected plan is inactive." }, 400);
      }
      originalAmountPaise = Number(config.price_inr || 0) * 100;
    } else {
      return c.json({ success: false, code: "PLAN_NOT_FOUND", error: "Selected plan not found." }, 404);
    }

    const result = await evaluateCouponEligibility(db, {
      code: couponCode,
      userId: user.uid,
      planId,
      originalAmountPaise,
    });

    return c.json({
      success: true,
      data: {
        valid: result.valid,
        couponCode: result.couponCode,
        discountPaise: result.discountPaise,
        finalAmountPaise: result.finalAmountPaise,
        originalAmountPaise: result.originalAmountPaise,
        ...(result.valid ? {} : { code: result.code, error: result.error }),
      },
    });
  });

  // POST /api/premium/play/verify - Server-side Google Play Billing purchase verification + atomic settlement
  router.post("/play/verify", async (c) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return c.json({ success: false, error: "Unauthorized" }, 401);
    }

    if (!playProvider.isConfigured(c.env)) {
      return c.json(
        { success: false, code: "PLAY_BILLING_UNAVAILABLE", error: "Google Play verification is not configured." },
        503
      );
    }

    const db = c.env.DB;
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return c.json({ success: false, code: "INVALID_REQUEST", error: "JSON object body is required" }, 400);
    }

    const productId = typeof body.productId === "string" ? body.productId.trim() : "";
    const purchaseToken = typeof body.purchaseToken === "string" ? body.purchaseToken.trim() : "";
    const packageName = typeof body.packageName === "string" ? body.packageName.trim() : "";
    const basePlanId = typeof body.basePlanId === "string" ? body.basePlanId.trim() : "";
    const requestedPlanId = typeof body.planId === "string" ? body.planId.trim() : "";
    const requestedKind = typeof body.kind === "string" ? body.kind.trim().toLowerCase() : "";

    if (!productId || !purchaseToken) {
      return c.json(
        { success: false, code: "MISSING_PLAY_FIELDS", error: "productId and purchaseToken are required" },
        400
      );
    }

    const configuredPackage = getConfiguredPlayPackageName(c.env);
    if (packageName && packageName !== configuredPackage) {
      return c.json(
        { success: false, code: "PACKAGE_NAME_MISMATCH", error: "Android packageName does not match configuration" },
        400
      );
    }

    // Match against an active, non-archived catalog plan (never trust client price/scope/duration)
    let plan: PremiumPlanRow | null = null;
    let foundInactivePlan = false;
    let foundAmbiguousPlan = false;
    try {
      if (requestedPlanId) {
        const requestedRow = await db
          .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
          .bind(requestedPlanId)
          .first<PremiumPlanRow>();
        if (requestedRow && (Number(requestedRow.is_active || 0) !== 1 || Number(requestedRow.is_archived || 0) === 1)) {
          foundInactivePlan = true;
        }
      }
      const { results } = await db
        .prepare(
          `SELECT * FROM premium_plans
           WHERE google_play_product_id = ?
           ORDER BY is_archived ASC, is_active DESC, sort_order ASC, created_at ASC`
        )
        .bind(productId)
        .all<PremiumPlanRow>();
      const allCandidates = results || [];
      const activeCandidates = allCandidates.filter(
        (p) => Number(p.is_active || 0) === 1 && Number(p.is_archived || 0) === 0
      );
      if (requestedPlanId) {
        plan = activeCandidates.find((p) => p.id === requestedPlanId) || null;
      } else if (basePlanId) {
        const baseMatches = activeCandidates.filter((p) => (p.google_play_base_plan_id || "") === basePlanId);
        if (baseMatches.length === 1) {
          plan = baseMatches[0];
        } else if (baseMatches.length > 1) {
          foundAmbiguousPlan = true;
        }
      } else if (activeCandidates.length === 1) {
        plan = activeCandidates[0];
      } else if (activeCandidates.length > 1) {
        foundAmbiguousPlan = true;
      }
      if (!plan && !foundAmbiguousPlan && allCandidates.length > 0 && activeCandidates.length === 0) {
        foundInactivePlan = true;
      }
    } catch {
      plan = null;
    }

    if (foundAmbiguousPlan) {
      return c.json(
        {
          success: false,
          code: "PLAN_AMBIGUOUS",
          error: "Multiple active premium plans match this Google Play product. Specify the exact plan.",
        },
        409
      );
    }

    if (foundInactivePlan && !plan) {
      return c.json(
        { success: false, code: "PLAN_INACTIVE", error: "This premium plan is inactive or archived." },
        400
      );
    }

    if (!plan) {
      return c.json(
        { success: false, code: "PLAN_NOT_FOUND", error: "No active premium plan matches this Google Play product" },
        404
      );
    }

    const purchaseTokenHash = await sha256Hex(purchaseToken);

    // Pre-check ownership and revocation before calling Google Play API.
    // Same-owner non-revoked replays proceed through verification so pending acknowledgements reconcile.
    const existingTokenGrant = await db
      .prepare("SELECT user_id, order_id, status FROM premium_entitlement_grants WHERE purchase_token_hash = ? ORDER BY created_at DESC LIMIT 1")
      .bind(purchaseTokenHash)
      .first<{ user_id: string; order_id: string; status: string }>()
      .catch(() => null);
    let existingTokenIsRecoverable = false;
    if (existingTokenGrant) {
      if (existingTokenGrant.user_id !== user.uid) {
        return c.json(
          {
            success: false,
            code: "DUPLICATE_PROVIDER_PAYMENT",
            error: "This purchase token has already been claimed by another account",
          },
          409
        );
      }
      const existingGrantStatus = String(existingTokenGrant.status || "").toUpperCase();
      if (existingGrantStatus === "REVOKED") {
        existingTokenIsRecoverable = await isRecoverableTokenSuspension(db, existingTokenGrant);
        if (!existingTokenIsRecoverable) {
          return c.json(
            {
              success: false,
              code: "ORDER_REFUNDED",
              error: "This purchase has already been refunded or revoked",
            },
            409
          );
        }
      }
    }

    const existingTokenOrder = await db
      .prepare("SELECT id, user_id, status FROM premium_orders WHERE purchase_token_hash = ? ORDER BY created_at DESC LIMIT 1")
      .bind(purchaseTokenHash)
      .first<{ id: string; user_id: string; status: string }>()
      .catch(() => null);
    if (existingTokenOrder && existingTokenOrder.user_id !== user.uid) {
      return c.json(
        {
          success: false,
          code: "DUPLICATE_PROVIDER_PAYMENT",
          error: "This purchase token has already been claimed by another account",
        },
        409
      );
    }

    const kind: "product" | "subscription" =
      requestedKind === "subscription" || Boolean(plan.google_play_base_plan_id) ? "subscription" : "product";

    const verification = await playProvider.verifyPurchase(
      c.env,
      {
        productId,
        purchaseToken,
        kind,
        basePlanId: plan.google_play_base_plan_id || basePlanId || undefined,
      },
      fetchImpl
    );

    const now = Date.now();
    if (verification.packageName && verification.packageName !== configuredPackage) {
      return c.json(
        {
          success: false,
          code: "PACKAGE_NAME_MISMATCH",
          error: "Verified package name does not match configuration",
        },
        400
      );
    }

    const isCanceledWithPaidAccess =
      kind === "subscription" &&
      verification.rawState === "SUBSCRIPTION_STATE_CANCELED" &&
      verification.expiryTimeMillis !== null &&
      verification.expiryTimeMillis !== undefined &&
      Number.isFinite(verification.expiryTimeMillis) &&
      verification.expiryTimeMillis > now;

    if ((!verification.valid || verification.purchaseState !== "PURCHASED") && !isCanceledWithPaidAccess) {
      const status = verification.httpStatus && verification.httpStatus >= 500 ? 502 : 400;
      return c.json(
        {
          success: false,
          code: "PLAY_PURCHASE_NOT_COMPLETED",
          error: verification.error || `Purchase is not active (${verification.purchaseState})`,
        },
        status
      );
    }

    if (kind === "subscription") {
      if (
        verification.expiryTimeMillis === null ||
        verification.expiryTimeMillis === undefined ||
        !Number.isFinite(verification.expiryTimeMillis)
      ) {
        return c.json(
          {
            success: false,
            code: "PLAY_VERIFICATION_INCOMPLETE",
            error: "Google Play subscription verification is missing authoritative expiry",
          },
          502
        );
      }
      if (verification.expiryTimeMillis <= now) {
        return c.json(
          {
            success: false,
            code: "PLAY_PURCHASE_NOT_COMPLETED",
            error: "Subscription has already expired",
          },
          400
        );
      }
      if (!verification.orderId) {
        return c.json(
          {
            success: false,
            code: "PLAY_VERIFICATION_INCOMPLETE",
            error: "Google Play subscription verification is missing authoritative order identity",
          },
          502
        );
      }
    }

    // Verify obfuscated account binding to authenticated student UID
    const boundAccountId = String(verification.obfuscatedExternalAccountId || "").trim();
    if (!(await matchesExternalAccount(boundAccountId, user.uid))) {
      return c.json(
        {
          success: false,
          code: "ACCOUNT_BINDING_MISMATCH",
          error: "Purchase account binding does not match authenticated user",
        },
        403
      );
    }

    // Durable atomic settlement MUST succeed before acknowledging externally with Google Play.
    const playOrderId =
      kind === "subscription"
        ? verification.orderId
        : verification.orderId || `PLAY_${purchaseTokenHash.slice(0, 20)}`;

    // Check exact commercial order refund tombstone (or token-wide RTDN_SUB_12 revocation)
    // before settlement or acknowledgement; never block a separate legitimate renewal order.
    let isOrderOrTokenRevoked = false;
    try {
      isOrderOrTokenRevoked =
        (await hasDurableRefundTombstone(db, playOrderId, purchaseTokenHash)) ||
        (kind === "subscription" && (await hasTokenWideSubscriptionRevocation(db, purchaseTokenHash)));
    } catch {
      return c.json(
        { success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure checking refund status" },
        500
      );
    }
    if (isOrderOrTokenRevoked) {
      return c.json(
        { success: false, code: "ORDER_REFUNDED", error: "This purchase has already been refunded or revoked" },
        409
      );
    }

    const isSubscriptionRenewal =
      kind === "subscription" &&
      Boolean(existingTokenOrder || existingTokenGrant) &&
      existingTokenOrder?.id !== playOrderId &&
      existingTokenGrant?.order_id !== playOrderId;

    // Recover suspended (ON_HOLD / PAUSED) same-order subscription grant cleanly
    if (
      kind === "subscription" &&
      existingTokenIsRecoverable &&
      existingTokenGrant &&
      existingTokenGrant.order_id === playOrderId
    ) {
      await reconcileSubscriptionGrantsByToken(db, {
        userId: user.uid,
        purchaseTokenHash,
        orderId: playOrderId,
        targetStatus: "ACTIVE",
        eventStatusTo: isCanceledWithPaidAccess ? "CANCELED_AUTO_RENEW" : "RECOVERED",
        eventType: "PLAY_SUBSCRIPTION_RECOVERED",
        providerEventId: `verify_${playOrderId}_${verification.expiryTimeMillis}_${crypto.randomUUID().slice(0, 8)}`,
        reason: "Verified Google Play subscription recovery",
        actor: "play_verify",
        expiryTimeMillis: verification.expiryTimeMillis,
        now,
      });
    }

    const settlement = await settlePremiumOrder(db, {
      orderId: playOrderId,
      userId: user.uid,
      userEmail: user.email || "",
      planId: plan.id,
      planName: plan.name,
      scopeType: plan.scope_type === "EXAM" ? "EXAM" : "GLOBAL",
      scopeExamId: plan.scope_type === "EXAM" ? plan.scope_exam_id : "",
      durationDays: Number(plan.duration_days || 30),
      isLifetime: Boolean(plan.is_lifetime),
      amount: Number(plan.price_inr || Math.round((plan.price_paise || 0) / 100)),
      amountPaise: Number(plan.price_paise || plan.price_inr * 100),
      originalAmountPaise: Number(plan.compare_at_price_paise || plan.price_paise || plan.price_inr * 100),
      currency: plan.currency || "INR",
      paymentMethod: "play_billing",
      provider: "PLAY_BILLING",
      providerOrderId: playOrderId,
      providerPaymentId: playOrderId,
      purchaseTokenHash,
      settlementPurchaseTokenHash: isSubscriptionRenewal ? "" : purchaseTokenHash,
      isSubscriptionRenewal,
      googlePlayProductId: productId,
      grantSource: "PLAY_BILLING",
      settledBy: "play_verify",
      eventType: kind === "subscription" ? "PLAY_SUBSCRIPTION_VERIFIED" : "PLAY_PRODUCT_VERIFIED",
      planSnapshotJson: JSON.stringify({
        id: plan.id,
        slug: plan.slug,
        name: plan.name,
        pricePaise: plan.price_paise,
        durationDays: plan.duration_days,
        isLifetime: Boolean(plan.is_lifetime),
        scopeType: plan.scope_type,
        scopeExamId: plan.scope_exam_id,
        googlePlayProductId: plan.google_play_product_id,
      }),
      payloadJson: JSON.stringify({
        productId,
        kind,
        orderId: playOrderId,
        purchaseState: verification.purchaseState,
        subscriptionState: verification.rawState || undefined,
        basePlanId: verification.basePlanId || undefined,
        isTestPurchase: Boolean(verification.isTestPurchase),
      }),
      isTest: Boolean(verification.isTestPurchase),
      createOrderIfMissing: true,
      overrideExpiresAt: kind === "subscription" ? verification.expiryTimeMillis : undefined,
      now,
    });

    if (settlement.conflict) {
      return c.json(
        {
          success: false,
          code: "DUPLICATE_PROVIDER_PAYMENT",
          error: settlement.error || "Purchase token or payment ID has already been settled",
        },
        409
      );
    }

    if (settlement.code === "ORDER_REFUNDED") {
      return c.json(
        {
          success: false,
          code: "ORDER_REFUNDED",
          error: settlement.error || "This purchase has already been refunded or revoked",
        },
        409
      );
    }

    if (!settlement.settled && !settlement.deduplicated) {
      return c.json(
        {
          success: false,
          code: settlement.code || "SETTLEMENT_FAILED",
          error: settlement.error || "Could not durably record purchase entitlement",
        },
        500
      );
    }

    // Explicitly verify durable fulfillment matches the exact settled order, owner, token, and non-refunded state before ack.
    const verifiedGrantRow = await db
      .prepare(
        `SELECT id, user_id, order_id, status, purchase_token_hash
         FROM premium_entitlement_grants
         WHERE order_id = ?
         LIMIT 1`
      )
      .bind(settlement.orderId)
      .first<{ id: string; user_id: string; order_id: string; status: string; purchase_token_hash: string }>();
    if (
      !verifiedGrantRow ||
      verifiedGrantRow.order_id !== settlement.orderId ||
      verifiedGrantRow.user_id !== user.uid ||
      (verifiedGrantRow.purchase_token_hash && verifiedGrantRow.purchase_token_hash !== purchaseTokenHash)
    ) {
      return c.json(
        {
          success: false,
          code: "SETTLEMENT_VERIFICATION_FAILED",
          error: "Could not verify durable entitlement ownership",
        },
        500
      );
    }
    const verifiedGrantStatus = String(verifiedGrantRow.status || "").toUpperCase();
    if (verifiedGrantStatus === "REFUNDED" || verifiedGrantStatus === "REVOKED") {
      return c.json(
        {
          success: false,
          code: "ORDER_REFUNDED",
          error: "This purchase has already been refunded or revoked",
        },
        409
      );
    }
    if (
      (await hasDurableRefundTombstone(db, settlement.orderId, purchaseTokenHash)) ||
      (kind === "subscription" && (await hasTokenWideSubscriptionRevocation(db, purchaseTokenHash)))
    ) {
      return c.json(
        {
          success: false,
          code: "ORDER_REFUNDED",
          error: "This purchase has already been refunded or revoked",
        },
        409
      );
    }

    let acknowledged = verification.acknowledgementState === "ACKNOWLEDGED";
    if (!acknowledged) {
      const ack = await playProvider.acknowledgePurchase(
        c.env,
        { productId, purchaseToken, kind },
        fetchImpl
      );
      if (!ack.acknowledged) {
        // Keep the durable entitlement intact; return 502 so the client retries acknowledgement reconciliation.
        return c.json(
          {
            success: false,
            code: "PLAY_ACKNOWLEDGE_PENDING",
            error: ack.error || "Purchase was recorded, but Google Play acknowledgement is pending. Please retry.",
            data: {
              orderId: settlement.orderId,
              deduplicated: settlement.deduplicated,
              entitlementActivated: settlement.settled,
              settlementPersisted: true,
              acknowledged: false,
            },
          },
          502
        );
      }
      acknowledged = true;
    }

    const statusPayload = await getStudentPremiumStatusPayload(db, user.uid, now);
    return c.json({
      success: true,
      data: {
        orderId: settlement.orderId,
        deduplicated: settlement.deduplicated,
        entitlementActivated: settlement.settled,
        acknowledged,
        grant: settlement.grant || null,
        status: statusPayload.legacy,
        grants: statusPayload.grants,
      },
    });
  });

  // POST /api/premium/play/rtdn - Google Cloud Pub/Sub Real-Time Developer Notifications
  router.post("/play/rtdn", async (c) => {
    const expectedToken = String(c.env.GOOGLE_PLAY_RTDN_TOKEN || "").trim();
    if (!expectedToken) {
      return c.json(
        { success: false, code: "RTDN_UNAVAILABLE", error: "Google Play RTDN verification is not configured." },
        503
      );
    }

    const authHeader = c.req.header("Authorization") || "";
    const bearerToken = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
    const providedToken =
      (c.req.query("token") || "").trim() ||
      (c.req.header("X-Eve-Rtdn-Token") || "").trim() ||
      bearerToken;

    if (!providedToken || !timingSafeEqualStrings(providedToken, expectedToken)) {
      return c.json({ success: false, code: "INVALID_RTDN_TOKEN", error: "Invalid RTDN verification token" }, 401);
    }

    const rawBody = await c.req.text();
    let envelope: Record<string, any> | null = null;
    try {
      envelope = JSON.parse(rawBody);
    } catch {
      return c.json({ success: false, error: "Invalid Pub/Sub JSON payload" }, 400);
    }

    const message = envelope?.message;
    if (!message || typeof message.data !== "string" || !message.data.trim()) {
      return c.json({ success: false, error: "Missing Pub/Sub message.data" }, 400);
    }

    let rtdn: Record<string, any> | null = null;
    try {
      rtdn = JSON.parse(decodeBase64Utf8(message.data.trim()));
    } catch {
      return c.json({ success: false, error: "Invalid base64 RTDN data" }, 400);
    }
    if (!rtdn || typeof rtdn !== "object") {
      return c.json({ success: false, error: "Invalid RTDN notification payload" }, 400);
    }

    const configuredPackage = getConfiguredPlayPackageName(c.env);
    if (rtdn.packageName && String(rtdn.packageName).trim() !== configuredPackage) {
      return c.json({ success: false, error: "Package name mismatch" }, 400);
    }

    const db = c.env.DB;
    const now = Date.now();
    const providerEventId = String(message.messageId || "").trim() || `rtdn_${await sha256Hex(rawBody)}`;

    const existingEvent = await db
      .prepare("SELECT id, order_id, event_type, status_to, payload_json FROM premium_payment_events WHERE provider_event_id = ? LIMIT 1")
      .bind(providerEventId)
      .first<{ id: string; order_id: string; event_type: string; status_to: string; payload_json: string }>();
    if (existingEvent) {
      // Self-heal if a prior pending refund tombstone was persisted concurrently with settlement
      if (
        existingEvent.status_to === "REFUND_PENDING_SETTLEMENT" &&
        existingEvent.event_type === "RTDN_VOIDED_PURCHASE"
      ) {
        const eventPayload = parseJsonSafe<Record<string, unknown>>(existingEvent.payload_json, {});
        const pendingOrderId = String(existingEvent.order_id || eventPayload.orderId || "").trim();
        const pendingTokenHash = String(eventPayload.purchaseTokenHash || "").trim();
        if (pendingOrderId || pendingTokenHash) {
          const reconciled = await revokeOrderGrant(
            db,
            { orderId: pendingOrderId || undefined, purchaseTokenHash: pendingTokenHash || undefined },
            "Reconciling duplicate pending voided purchase",
            "play_rtdn",
            {
              grantStatus: "REFUNDED",
              markOrderRefunded: true,
              persistIfMissing: false,
              skipPaymentEventInsert: true,
              provider: "PLAY_BILLING",
              now,
            }
          );
          if (reconciled.conflict) {
            return c.json({ success: false, code: reconciled.code || "REFUND_IDENTITY_MISMATCH", error: reconciled.error }, 409);
          }
          if (reconciled.revoked) {
            await db
              .prepare(
                `INSERT INTO premium_payment_events (
                   id, order_id, provider, provider_event_id, event_type,
                   status_from, status_to, payload_json, created_at
                 ) VALUES (?, ?, 'PLAY_BILLING', ?, 'RTDN_VOIDED_RECONCILED', 'REFUND_PENDING_SETTLEMENT', 'REFUNDED', ?, ?)`
              )
              .bind(
                `PEV_${crypto.randomUUID()}`,
                reconciled.orderId,
                `${providerEventId}_reconciled_${crypto.randomUUID().slice(0, 8)}`,
                JSON.stringify({ originalEventId: providerEventId, orderId: reconciled.orderId }),
                now
              )
              .run();
            return c.json({
              success: true,
              deduplicated: true,
              data: { eventType: "RTDN_VOIDED_PURCHASE", revoked: true, reconciled: true },
            });
          }
        }
      }
      return c.json({ success: true, deduplicated: true });
    }

    if (rtdn.testNotification) {
      await db
        .prepare(
          `INSERT INTO premium_payment_events (
             id, order_id, provider, provider_event_id, event_type,
             status_from, status_to, payload_json, created_at
           ) VALUES (?, '', 'PLAY_BILLING', ?, 'RTDN_TEST', '', 'OK', ?, ?)`
        )
        .bind(`PEV_${crypto.randomUUID()}`, providerEventId, JSON.stringify({ version: rtdn.testNotification.version }), now)
        .run();
      return c.json({ success: true, data: { eventType: "RTDN_TEST" } });
    }

    // Handle voided purchases (refunds / chargebacks) with durable refund-before-settlement & partial-refund safety
    if (rtdn.voidedPurchaseNotification) {
      const vp = rtdn.voidedPurchaseNotification;
      const tokenHash = vp.purchaseToken ? await sha256Hex(String(vp.purchaseToken)) : "";
      const targetOrderId = String(vp.orderId || "").trim();
      const refundType = vp.refundType;

      if (!targetOrderId && !tokenHash) {
        return c.json({ success: false, error: "Missing voided purchase identity" }, 400);
      }

      // Google Play refundType = 2 (QUANTITY_BASED_PARTIAL_REFUND):
      // EVE products are single-quantity only; record evidence for review without revoking full access.
      if (refundType === 2) {
        try {
          const rec = await recordRtdnEventSafely(db, {
            orderId: targetOrderId,
            providerEventId,
            eventType: "RTDN_VOIDED_PARTIAL_REFUND",
            statusFrom: "",
            statusTo: "PARTIAL_REFUND_RECORDED",
            payloadJson: JSON.stringify({
              orderId: targetOrderId || undefined,
              purchaseTokenHash: tokenHash || undefined,
              productType: vp.productType,
              refundType: 2,
              requiresReview: true,
            }),
            now,
          });
          return c.json({
            success: true,
            deduplicated: rec.deduplicated || undefined,
            data: {
              eventType: "RTDN_VOIDED_PURCHASE",
              refundType: 2,
              partialRefund: true,
              revoked: false,
              recordedForReview: true,
            },
          });
        } catch {
          return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure recording partial refund" }, 500);
        }
      }

      // Unknown refund types are preserved for review without blind full revocation.
      if (refundType !== undefined && refundType !== null && Number(refundType) !== 1) {
        try {
          const rec = await recordRtdnEventSafely(db, {
            orderId: targetOrderId,
            providerEventId,
            eventType: "RTDN_VOIDED_PURCHASE",
            statusFrom: "",
            statusTo: "REFUND_REVIEW_REQUIRED",
            payloadJson: JSON.stringify({
              orderId: targetOrderId || undefined,
              purchaseTokenHash: tokenHash || undefined,
              productType: vp.productType,
              refundType,
              requiresReview: true,
            }),
            now,
          });
          return c.json({
            success: true,
            deduplicated: rec.deduplicated || undefined,
            data: {
              eventType: "RTDN_VOIDED_PURCHASE",
              refundType,
              revoked: false,
              recordedForReview: true,
            },
          });
        } catch {
          return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure recording refund" }, 500);
        }
      }

      let revoked;
      try {
        revoked = await revokeOrderGrant(
          db,
          { orderId: targetOrderId || undefined, purchaseTokenHash: tokenHash || undefined },
          `Google Play voided purchase (type=${refundType ?? 1})`,
          "play_rtdn",
          {
            grantStatus: "REFUNDED",
            markOrderRefunded: true,
            persistIfMissing: true,
            provider: "PLAY_BILLING",
            providerEventId,
            eventType: "RTDN_VOIDED_PURCHASE",
            payloadJson: JSON.stringify({
              orderId: targetOrderId || undefined,
              purchaseTokenHash: tokenHash || undefined,
              productType: vp.productType,
              refundType: refundType ?? 1,
            }),
            now,
          }
        );
      } catch {
        return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure processing refund" }, 500);
      }

      if (revoked.conflict) {
        return c.json(
          { success: false, code: revoked.code || "REFUND_IDENTITY_MISMATCH", error: revoked.error || "Refund identity mismatch" },
          409
        );
      }
      if (revoked.pendingSettlementRecorded) {
        return c.json({
          success: true,
          deduplicated: revoked.alreadyRecorded || undefined,
          data: {
            eventType: "RTDN_VOIDED_PURCHASE",
            revoked: false,
            pendingSettlementRecorded: true,
          },
        });
      }
      return c.json({
        success: true,
        deduplicated: revoked.alreadyRevoked || undefined,
        data: {
          eventType: "RTDN_VOIDED_PURCHASE",
          revoked: revoked.revoked,
          alreadyRevoked: revoked.alreadyRevoked || undefined,
        },
      });
    }

    // Handle subscription lifecycle events strictly via authoritative Google Play verification
    if (rtdn.subscriptionNotification) {
      const sub = rtdn.subscriptionNotification;
      const notificationType = Number(sub.notificationType);
      const subProductId = String(sub.subscriptionId || "").trim();
      const purchaseToken = String(sub.purchaseToken || "").trim();
      if (!purchaseToken) {
        return c.json({ success: false, error: "Missing subscription purchaseToken" }, 400);
      }

      if (!playProvider.isConfigured(c.env)) {
        return c.json({ success: false, code: "PLAY_PROVIDER_UNAVAILABLE", error: "Google Play verification provider is not configured." }, 503);
      }

      const tokenHash = await sha256Hex(purchaseToken);
      const priorGrants = (await db
        .prepare("SELECT * FROM premium_entitlement_grants WHERE purchase_token_hash = ? ORDER BY created_at DESC")
        .bind(tokenHash)
        .all<PremiumEntitlementGrantRow>()
        .catch(() => ({ results: [] as PremiumEntitlementGrantRow[] }))).results || [];
      const priorGrant = priorGrants[0] || null;
      const priorOrder = await db
        .prepare("SELECT * FROM premium_orders WHERE purchase_token_hash = ? ORDER BY created_at DESC LIMIT 1")
        .bind(tokenHash)
        .first<PremiumOrderRow>()
        .catch(() => null);

      const userId = priorGrant?.user_id || priorOrder?.user_id || "";
      const lookupProductId = subProductId || priorOrder?.google_play_product_id || "";
      const eventType = `RTDN_SUB_${notificationType}`;

      let plan: PremiumPlanRow | null = (priorGrant?.plan_id || priorOrder?.plan_id)
        ? await db.prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1").bind(priorGrant?.plan_id || priorOrder?.plan_id).first<PremiumPlanRow>().catch(() => null)
        : null;
      if (lookupProductId && (!plan || (plan.google_play_product_id && plan.google_play_product_id !== lookupProductId))) {
        const matched = (await db
          .prepare("SELECT * FROM premium_plans WHERE google_play_product_id = ? AND is_active = 1 AND is_archived = 0 ORDER BY sort_order ASC, created_at ASC")
          .bind(lookupProductId)
          .all<PremiumPlanRow>()
          .catch(() => ({ results: [] as PremiumPlanRow[] }))).results || [];
        if (matched.length === 1) plan = matched[0];
        else if (matched.length > 1) return c.json({ success: false, code: "PLAN_AMBIGUOUS", error: "Multiple active premium plans match this Google Play subscription product" }, 409);
        else if (subProductId && plan?.google_play_product_id && plan.google_play_product_id !== subProductId) {
          return c.json({ success: false, code: "PLAY_PRODUCT_MISMATCH", error: "Subscription product does not match any active catalog plan" }, 409);
        }
      }

      const verified = await playProvider.verifyPurchase(
        c.env,
        { productId: lookupProductId, purchaseToken, kind: "subscription", basePlanId: String(plan?.google_play_base_plan_id || "").trim() || undefined },
        fetchImpl
      );
      if (verified.packageName && verified.packageName !== configuredPackage) {
        return c.json({ success: false, code: "PLAY_PACKAGE_MISMATCH", error: "Verified subscription package name does not match configuration" }, 409);
      }

      const verifiedState = String(verified.rawState || "").trim();
      const isAuthoritativeNonPurchased =
        RECOGNIZED_NON_PURCHASED_SUB_STATES.has(verifiedState) &&
        !verified.error &&
        !verified.httpStatus &&
        verified.purchaseState !== "UNKNOWN";
      if (!verified.valid && !isAuthoritativeNonPurchased) {
        const isMismatch = !verified.httpStatus;
        return c.json(
          { success: false, code: isMismatch ? "PLAY_VERIFICATION_MISMATCH" : "PLAY_VERIFICATION_FAILED", error: verified.error || "Google Play subscription verification failed" },
          isMismatch ? 409 : 502
        );
      }
      if (plan?.google_play_product_id && verified.productId && verified.productId !== plan.google_play_product_id) {
        return c.json({ success: false, code: "PLAY_PRODUCT_MISMATCH", error: "Verified subscription product does not match plan" }, 409);
      }

      if (!userId) {
        const rec = await recordRtdnEventSafely(db, {
          orderId: "", providerEventId, eventType, statusFrom: "", statusTo: "UNLINKED",
          payloadJson: JSON.stringify({ notificationType, subscriptionId: verified.productId || subProductId, subscriptionState: verifiedState, unlinked: true }),
          now,
        });
        return c.json({ success: true, deduplicated: rec.deduplicated || undefined, data: { notificationType, unlinked: true } });
      }

      const boundAccountId = String(verified.obfuscatedExternalAccountId || "").trim();
      if (boundAccountId && !(await matchesExternalAccount(boundAccountId, userId))) {
        return c.json({ success: false, code: "ACCOUNT_BINDING_MISMATCH", error: "Subscription account binding does not match token owner" }, 403);
      }

      const verifiedExpiry = verified.expiryTimeMillis !== null && verified.expiryTimeMillis !== undefined && Number.isFinite(verified.expiryTimeMillis) ? Number(verified.expiryTimeMillis) : null;
      const verifiedOrderId = String(verified.orderId || "").trim();
      const payloadJson = JSON.stringify({
        notificationType, subscriptionId: verified.productId || subProductId, basePlanId: verified.basePlanId || undefined,
        subscriptionState: verifiedState, orderId: verifiedOrderId || undefined, expiryTimeMillis: verifiedExpiry ?? undefined,
        purchaseTokenHash: tokenHash,
      });

      const latestActiveGrant = priorGrants
        .filter((g) => String(g.status || "").toUpperCase() === "ACTIVE")
        .sort((a, b) => Number(b.expires_at || 0) - Number(a.expires_at || 0))[0] || null;
      const hasNewerActiveOrder =
        Boolean(latestActiveGrant && verifiedOrderId && latestActiveGrant.order_id !== verifiedOrderId) &&
        Boolean(verifiedExpiry !== null && Number(latestActiveGrant?.expires_at || 0) > verifiedExpiry);

      const ignoreOutOfOrder = async () => {
        const rec = await recordRtdnEventSafely(db, { orderId: latestActiveGrant!.order_id, providerEventId, eventType, statusFrom: "ACTIVE", statusTo: "OUT_OF_ORDER_IGNORED", payloadJson, now });
        return c.json({ success: true, deduplicated: rec.deduplicated || undefined, data: { notificationType, orderId: verifiedOrderId || undefined, ignoredOutOfOrder: true } });
      };

      const reconcileOrReply = async (
        opts: { targetStatus: "ACTIVE" | "EXPIRED" | "REVOKED" | "REFUNDED"; eventStatusTo: string; reason: string; orderId?: string; expiryTimeMillis?: number | null; markOrderRefunded?: boolean },
        buildData: (updated: number) => Record<string, unknown>
      ) => {
        try {
          const res = await reconcileSubscriptionGrantsByToken(db, {
            userId, purchaseTokenHash: tokenHash, eventType, providerEventId, actor: "play_rtdn", payloadJson, now, ...opts,
          });
          if (res.skippedDueToRefund) {
            return c.json({ success: false, code: "ORDER_REFUNDED", error: "Order was refunded before reconciliation completed" }, 409);
          }
          return c.json({ success: true, data: buildData(res.updated) });
        } catch (err) {
          if (isUniqueConstraintErr(err)) return c.json({ success: true, deduplicated: true });
          return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure reconciling subscription" }, 500);
        }
      };

      if (verifiedState === "SUBSCRIPTION_STATE_PENDING") {
        const rec = await recordRtdnEventSafely(db, { orderId: priorGrant?.order_id || priorOrder?.id || "", providerEventId, eventType, statusFrom: priorGrant?.status || "", statusTo: "PENDING", payloadJson, now });
        return c.json({ success: true, deduplicated: rec.deduplicated || undefined, data: { notificationType, state: "PENDING" } });
      }

      if (verifiedState === "SUBSCRIPTION_STATE_ON_HOLD" || verifiedState === "SUBSCRIPTION_STATE_PAUSED" || verifiedState === "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED") {
        if (hasNewerActiveOrder) return await ignoreOutOfOrder();
        const statusTo = verifiedState === "SUBSCRIPTION_STATE_ON_HOLD" ? "ON_HOLD" : verifiedState === "SUBSCRIPTION_STATE_PAUSED" ? "PAUSED" : "PENDING_PURCHASE_CANCELED";
        return await reconcileOrReply(
          { targetStatus: "REVOKED", eventStatusTo: statusTo, reason: `Google Play subscription ${statusTo.toLowerCase()}`, orderId: verifiedOrderId || priorGrant?.order_id || priorOrder?.id, markOrderRefunded: false },
          (updated) => ({ notificationType, state: statusTo, updated })
        );
      }

      if (verifiedState === "SUBSCRIPTION_STATE_EXPIRED" || (verifiedState === "SUBSCRIPTION_STATE_CANCELED" && verifiedExpiry !== null && verifiedExpiry <= now)) {
        if (hasNewerActiveOrder) return await ignoreOutOfOrder();
        const isRevoked = notificationType === 12;
        return await reconcileOrReply(
          { targetStatus: isRevoked ? "REFUNDED" : "EXPIRED", eventStatusTo: isRevoked ? "REFUNDED" : "EXPIRED", reason: isRevoked ? "Google Play subscription revoked" : "Google Play subscription expired", orderId: verifiedOrderId || priorGrant?.order_id || priorOrder?.id, expiryTimeMillis: verifiedExpiry, markOrderRefunded: isRevoked },
          (updated) => ({ notificationType, state: isRevoked ? "REFUNDED" : "EXPIRED", revoked: isRevoked ? updated > 0 : undefined, expired: !isRevoked ? updated > 0 : undefined })
        );
      }

      if (verifiedState === "SUBSCRIPTION_STATE_ACTIVE" || verifiedState === "SUBSCRIPTION_STATE_IN_GRACE_PERIOD" || verifiedState === "SUBSCRIPTION_STATE_CANCELED") {
        if (verifiedExpiry === null) {
          return c.json({ success: false, code: "PLAY_VERIFICATION_INCOMPLETE", error: "Subscription verification is missing authoritative expiry" }, 502);
        }
        if (verifiedExpiry <= now) {
          return await reconcileOrReply(
            { targetStatus: "EXPIRED", eventStatusTo: "EXPIRED", reason: "Google Play subscription expiry reached", orderId: verifiedOrderId || priorGrant?.order_id || priorOrder?.id, expiryTimeMillis: verifiedExpiry },
            (updated) => ({ notificationType, state: "EXPIRED", expired: updated > 0 })
          );
        }
        if (!verifiedOrderId) {
          return c.json({ success: false, code: "PLAY_VERIFICATION_INCOMPLETE", error: "Subscription verification is missing authoritative order identity" }, 502);
        }

        // Block only if this exact order is refunded (or the subscription token was revoked via RTDN_SUB_12).
        // A historical refunded order must never block a separate legitimate renewal order.
        let orderOrTokenRevoked = false;
        try {
          orderOrTokenRevoked =
            (await hasDurableRefundTombstone(db, verifiedOrderId, tokenHash)) ||
            (await hasTokenWideSubscriptionRevocation(db, tokenHash));
        } catch {
          return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure checking refund status" }, 500);
        }
        if (orderOrTokenRevoked) {
          return c.json({ success: false, code: "ORDER_REFUNDED", error: "Refunded subscription order cannot be reactivated" }, 409);
        }

        const existingGrantForOrder = await db
          .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
          .bind(verifiedOrderId)
          .first<PremiumEntitlementGrantRow>()
          .catch(() => null);

        if (existingGrantForOrder) {
          if (existingGrantForOrder.user_id !== userId) {
            return c.json({ success: false, code: "DUPLICATE_PROVIDER_PAYMENT", error: "Order belongs to another account" }, 409);
          }
          const existingStatus = String(existingGrantForOrder.status || "").toUpperCase();
          if (existingStatus === "REFUNDED" || (existingStatus === "REVOKED" && !(await isRecoverableTokenSuspension(db, existingGrantForOrder)))) {
            return c.json({ success: false, code: "ORDER_REFUNDED", error: "Order has already been refunded or revoked" }, 409);
          }

          const stateStatusTo =
            verifiedState === "SUBSCRIPTION_STATE_CANCELED" ? "CANCELED_AUTO_RENEW"
            : verifiedState === "SUBSCRIPTION_STATE_IN_GRACE_PERIOD" ? "IN_GRACE_PERIOD"
            : existingStatus === "REVOKED" || existingStatus === "EXPIRED" ? "RECOVERED"
            : "DEDUPLICATED";

          if (existingStatus !== "ACTIVE" || Number(existingGrantForOrder.expires_at ?? -1) !== verifiedExpiry) {
            if (hasNewerActiveOrder) return await ignoreOutOfOrder();
            return await reconcileOrReply(
              { targetStatus: "ACTIVE", eventStatusTo: stateStatusTo === "DEDUPLICATED" ? "ACTIVE" : stateStatusTo, reason: `Reconciled verified state ${verifiedState}`, orderId: verifiedOrderId, expiryTimeMillis: verifiedExpiry },
              (updated) => ({ notificationType, orderId: verifiedOrderId, state: stateStatusTo, reconciled: updated > 0, settled: false, deduplicated: updated === 0 })
            );
          }

          await recordRtdnEventSafely(db, { orderId: verifiedOrderId, providerEventId, eventType, statusFrom: existingStatus, statusTo: stateStatusTo, payloadJson, now });
          return c.json({ success: true, deduplicated: true, data: { notificationType, orderId: verifiedOrderId, state: verifiedState, deduplicated: true, settled: false } });
        }

        if (hasNewerActiveOrder) return await ignoreOutOfOrder();
        if (priorGrant && String(priorGrant.status || "").toUpperCase() === "REVOKED" && !(await isRecoverableTokenSuspension(db, priorGrant))) {
          return c.json({ success: false, code: "ORDER_REFUNDED", error: "Subscription has been irreversibly revoked" }, 409);
        }

        const isRenewal = Boolean(priorOrder || priorGrant);
        const planId = plan?.id || priorGrant?.plan_id || priorOrder?.plan_id || "default";
        let settled;
        try {
          settled = await settlePremiumOrder(db, {
            orderId: verifiedOrderId,
            userId,
            userEmail: priorOrder?.user_email || "",
            planId,
            planName: plan?.name || priorGrant?.plan_name || priorOrder?.plan_name || "Premium Pro",
            scopeType: (plan?.scope_type || priorGrant?.scope_type || "GLOBAL") === "EXAM" ? "EXAM" : "GLOBAL",
            scopeExamId: plan?.scope_exam_id || priorGrant?.scope_exam_id || "",
            durationDays: Number(plan?.duration_days || priorOrder?.duration_days || 30),
            isLifetime: false,
            amount: Number(plan?.price_inr || priorOrder?.amount || 0),
            amountPaise: Number(plan?.price_paise || priorOrder?.amount_paise || 0),
            currency: plan?.currency || priorOrder?.currency || "INR",
            paymentMethod: "play_billing",
            provider: "PLAY_BILLING",
            providerOrderId: verifiedOrderId,
            providerPaymentId: verifiedOrderId,
            purchaseTokenHash: tokenHash,
            settlementPurchaseTokenHash: isRenewal ? "" : tokenHash,
            isSubscriptionRenewal: isRenewal,
            googlePlayProductId: verified.productId || lookupProductId,
            providerEventId,
            grantSource: "PLAY_BILLING",
            settledBy: "play_rtdn",
            eventType,
            payloadJson,
            isTest: Boolean(priorOrder?.is_test) || Boolean(verified.isTestPurchase),
            createOrderIfMissing: true,
            overrideExpiresAt: verifiedExpiry,
            now,
          });
        } catch (err) {
          if (isUniqueConstraintErr(err)) return c.json({ success: true, deduplicated: true });
          return c.json({ success: false, code: "SETTLEMENT_FAILED", error: "Temporary database failure settling subscription" }, 500);
        }

        if (settled.conflict) {
          return c.json({ success: false, code: settled.code || "DUPLICATE_PROVIDER_PAYMENT", error: settled.error || "Subscription order conflicts with an existing settlement" }, 409);
        }
        if (settled.code === "ORDER_REFUNDED") {
          return c.json({ success: false, code: "ORDER_REFUNDED", error: settled.error || "Subscription order has already been refunded or revoked" }, 409);
        }
        if (!settled.settled && !settled.deduplicated) {
          return c.json({ success: false, code: settled.code || "SETTLEMENT_FAILED", error: settled.error || "Could not durably settle subscription" }, 500);
        }

        return c.json({
          success: true,
          deduplicated: settled.deduplicated || undefined,
          data: { notificationType, orderId: settled.orderId, deduplicated: settled.deduplicated, settled: settled.settled },
        });
      }

      return c.json({ success: false, code: "PLAY_VERIFICATION_INCOMPLETE", error: `Unsupported subscription state: ${verifiedState || "UNKNOWN"}` }, 502);
    }

    // One-time product notification (1 = PURCHASED, 2 = CANCELED)
    if (rtdn.oneTimeProductNotification) {
      const otp = rtdn.oneTimeProductNotification;
      const notificationType = Number(otp.notificationType);
      const tokenHash = otp.purchaseToken ? await sha256Hex(String(otp.purchaseToken)) : "";

      if (notificationType === 2 && tokenHash) {
        const revoked = await revokeOrderGrant(
          db,
          { purchaseTokenHash: tokenHash },
          "Google Play one-time purchase canceled",
          "play_rtdn",
          {
            grantStatus: "REFUNDED",
            markOrderRefunded: true,
            provider: "PLAY_BILLING",
            providerEventId,
            eventType: "RTDN_OTP_CANCELED",
            payloadJson: JSON.stringify({ notificationType, sku: otp.sku }),
            now,
          }
        );
        return c.json({ success: true, data: { notificationType, revoked: revoked.revoked } });
      }

      await db
        .prepare(
          `INSERT INTO premium_payment_events (
             id, order_id, provider, provider_event_id, event_type,
             status_from, status_to, payload_json, created_at
           ) VALUES (?, '', 'PLAY_BILLING', ?, ?, '', 'RECORDED', ?, ?)`
        )
        .bind(
          `PEV_${crypto.randomUUID()}`,
          providerEventId,
          `RTDN_OTP_${notificationType}`,
          JSON.stringify({ notificationType, sku: otp.sku }),
          now
        )
        .run();
      return c.json({ success: true, data: { notificationType, recorded: true } });
    }

    return c.json({ success: true, data: { ignored: true } });
  });

  // POST /api/premium/orders/create - Create payment order (legacy UPI/QR only when legacy_upi mode is active)
  router.post("/orders/create", async (c) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return c.json({ success: false, error: "Unauthorized" }, 401);
    }

    const db = c.env.DB;
    const body = await c.req.json().catch(() => ({}));
    const paymentMethod = String(body.paymentMethod || "qr").toLowerCase().trim();

    const config = await getPremiumConfig(db);
    if (!config.is_enabled) {
      return c.json({ success: false, error: "Premium purchases are currently disabled." }, 403);
    }
    if (!premiumWebhookSecret(c.env)) {
      return c.json({ success: false, error: "Premium payments are temporarily unavailable." }, 503);
    }

    const checkoutMode = resolveCheckoutMode(c.env);
    if (checkoutMode === "play_billing") {
      return c.json(
        {
          success: false,
          code: "PLAY_BILLING_REQUIRED",
          error: "Direct UPI checkout is disabled; complete purchase via Google Play Billing.",
        },
        403
      );
    }

    if (paymentMethod === "qr" && !config.qr_enabled) {
      return c.json({ success: false, error: "QR payment method is disabled." }, 400);
    }
    if (paymentMethod === "upi" && !config.upi_enabled) {
      return c.json({ success: false, error: "UPI payment method is disabled." }, 400);
    }
    if (paymentMethod !== "qr" && paymentMethod !== "upi") {
      return c.json({ success: false, error: "Unsupported payment method." }, 400);
    }

    const now = Date.now();
    const sessionDurationMs = (config.session_expiry_minutes || 10) * 60 * 1000;
    const expiresAt = now + sessionDurationMs;

    const requestedPlanId = typeof body.planId === "string" && body.planId.trim() ? body.planId.trim() : "";
    let planId = config.id;
    let planName = config.plan_name;
    let originalAmountPaise = Number(config.price_inr || 0) * 100;
    let currency = config.currency || "INR";
    let durationDays = Number(config.duration_days || 30);
    let isLifetime = Number(config.is_lifetime || 0);
    let googlePlayProductId = "";
    let planSnapshot: Record<string, unknown> = {
      id: config.id,
      name: config.plan_name,
      pricePaise: originalAmountPaise,
      durationDays,
      isLifetime: Boolean(isLifetime),
      scopeType: "GLOBAL",
      scopeExamId: "",
    };

    if (requestedPlanId) {
      const planRow = await db
        .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
        .bind(requestedPlanId)
        .first<PremiumPlanRow>()
        .catch(() => null);
      if (!planRow) {
        return c.json({ success: false, code: "PLAN_NOT_FOUND", error: "Selected plan not found." }, 404);
      }
      if (Number(planRow.is_archived || 0) === 1 || Number(planRow.is_active || 0) !== 1) {
        return c.json({ success: false, code: "PLAN_INACTIVE", error: "Selected plan is inactive or archived." }, 400);
      }
      planId = planRow.id;
      planName = planRow.name;
      originalAmountPaise = Number(planRow.price_paise || Number(planRow.price_inr || 0) * 100);
      currency = planRow.currency || "INR";
      durationDays = Number(planRow.duration_days || 30);
      isLifetime = Number(planRow.is_lifetime || 0);
      googlePlayProductId = planRow.google_play_product_id || "";
      planSnapshot = {
        id: planRow.id,
        slug: planRow.slug,
        name: planRow.name,
        pricePaise: originalAmountPaise,
        durationDays,
        isLifetime: Boolean(isLifetime),
        scopeType: planRow.scope_type || "GLOBAL",
        scopeExamId: planRow.scope_exam_id || "",
        googlePlayProductId,
      };
    }

    const randomSuffix = Math.random().toString(36).substring(2, 8).toUpperCase();
    const orderId = `ORD_${now}_${randomSuffix}`;

    const rawCouponCode =
      typeof body.couponCode === "string" && body.couponCode.trim()
        ? body.couponCode.trim()
        : "";
    let discountPaise = 0;
    let finalAmountPaise = originalAmountPaise;
    let appliedCouponCode = "";

    if (rawCouponCode) {
      const reservation = await reserveCouponAtomically(db, {
        couponCode: rawCouponCode,
        userId: user.uid,
        orderId,
        planId,
        originalAmountPaise,
        expiresAt,
        now,
      });
      if (!reservation.reserved) {
        return c.json(
          {
            success: false,
            code: reservation.code || "COUPON_INVALID",
            error: reservation.error || "Could not apply coupon code.",
          },
          400
        );
      }
      discountPaise = reservation.discountPaise;
      finalAmountPaise = reservation.finalAmountPaise;
      appliedCouponCode = reservation.couponCode;
    }

    const finalAmountInr = Math.max(0, Number((finalAmountPaise / 100).toFixed(2)));
    const vpa = config.merchant_vpa || "evemocktest@upi";
    const merchantName = encodeURIComponent(config.merchant_name || "Eve Mock Test");
    const note = encodeURIComponent(`Eve Premium ${orderId}`);
    const upiUri = `upi://pay?pa=${vpa}&pn=${merchantName}&am=${finalAmountInr}&tr=${orderId}&tn=${note}&cu=INR`;

    try {
      await db
        .prepare(
          `INSERT INTO premium_orders (
             id, user_id, user_email, plan_id, plan_name, amount, currency,
             duration_days, is_lifetime, payment_method, provider_order_id,
             status, created_at, expires_at, paid_at, metadata_json,
             amount_paise, original_amount_paise, discount_paise, coupon_code,
             plan_snapshot_json, google_play_product_id
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED', ?, ?, 0, ?, ?, ?, ?, ?, ?, ?)`
        )
        .bind(
          orderId,
          user.uid,
          user.email || "",
          planId,
          planName,
          finalAmountInr,
          currency,
          durationDays,
          isLifetime,
          paymentMethod,
          orderId,
          now,
          expiresAt,
          JSON.stringify({ vpa, merchantName: config.merchant_name }),
          finalAmountPaise,
          originalAmountPaise,
          discountPaise,
          appliedCouponCode,
          JSON.stringify(planSnapshot),
          googlePlayProductId
        )
        .run();
    } catch (err) {
      if (appliedCouponCode) {
        await releaseCouponReservation(db, orderId, "RELEASED", now);
      }
      throw err;
    }

    alertNewUpiOrder(c, {
      orderId,
      userEmail: user.email || "",
      userId: user.uid,
      amount: finalAmountInr,
      planName,
      paymentMethod,
    });

    return c.json({
      success: true,
      data: {
        orderId,
        planId,
        planName,
        amount: finalAmountInr,
        amountPaise: finalAmountPaise,
        originalAmountPaise,
        discountPaise,
        couponCode: appliedCouponCode,
        currency,
        durationDays,
        isLifetime: Boolean(isLifetime),
        paymentMethod,
        createdAt: now,
        expiresAt,
        sessionExpiryMinutes: config.session_expiry_minutes,
        upiUri,
        qrData: upiUri,
      },
    });
  });

  // GET /api/premium/orders/:orderId/status - Poll/check payment session status
  router.get("/orders/:orderId/status", async (c) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return c.json({ success: false, error: "Unauthorized" }, 401);
    }

    const orderId = c.req.param("orderId");
    const db = c.env.DB;
    const now = Date.now();

    const order = await db
      .prepare("SELECT * FROM premium_orders WHERE id = ?")
      .bind(orderId)
      .first<PremiumOrderRow>();

    if (!order) {
      return c.json({ success: false, error: "Order not found" }, 404);
    }

    if (order.user_id !== user.uid && !user.isAdmin) {
      return c.json({ success: false, error: "Forbidden" }, 403);
    }

    let status = order.status;
    if ((status === "CREATED" || status === "PENDING") && order.expires_at <= now) {
      status = "EXPIRED";
      await db.prepare("UPDATE premium_orders SET status = 'EXPIRED' WHERE id = ?").bind(orderId).run();
      await releaseCouponReservation(db, orderId, "EXPIRED", now);
    }

    const adminAccess = await getAdminOrOwnerPremiumAccess(db, user, c.env);
    const isPremium = adminAccess.isPrivileged || (await isUserPremium(db, user.uid));

    return c.json({
      success: true,
      data: {
        orderId: order.id,
        status,
        amount: order.amount,
        currency: order.currency,
        paymentMethod: order.payment_method,
        createdAt: order.created_at,
        expiresAt: order.expires_at,
        paidAt: order.paid_at,
        isPremium,
      },
    });
  });

  // POST /api/premium/webhook - Legacy Merchant/Payment Provider Server Webhook Handler (Atomic Settlement)
  router.post("/webhook", async (c) => {
    const secret = premiumWebhookSecret(c.env);
    if (!secret) {
      return c.json({ success: false, error: "Payment verification is unavailable." }, 503);
    }
    const db = c.env.DB;
    const rawBody = await c.req.text();
    const signatureHeader = c.req.header("X-Eve-Signature") || c.req.header("X-Webhook-Signature") || "";

    const isValid = await verifyHmacSha256(secret, rawBody, signatureHeader);
    if (!isValid) {
      return c.json({ success: false, error: "Invalid webhook signature" }, 401);
    }

    let payload: any = {};
    try {
      payload = JSON.parse(rawBody);
    } catch (_e) {
      return c.json({ success: false, error: "Invalid JSON payload" }, 400);
    }

    const orderId = String(payload.orderId || payload.order_id || "").trim();
    const providerPaymentId = String(payload.providerPaymentId || payload.payment_id || "").trim();
    const status = String(payload.status || "").toUpperCase().trim();
    const amount = Number(payload.amount);
    const currency = String(payload.currency || "INR").toUpperCase();

    if (!orderId) {
      return c.json({ success: false, error: "orderId is required" }, 400);
    }

    const order = await db
      .prepare("SELECT * FROM premium_orders WHERE id = ?")
      .bind(orderId)
      .first<PremiumOrderRow>();

    if (!order) {
      return c.json({ success: false, error: "Order not found" }, 404);
    }

    if (order.status === status && status === "SUCCESS") {
      return c.json({
        success: true,
        message: "Order already verified and processed",
        data: { orderId, status: order.status, entitlementActivated: false, deduplicated: true },
      });
    }

    const now = Date.now();

    if (status === "SUCCESS") {
      if (isNaN(amount) || amount < order.amount || currency !== order.currency) {
        return c.json({ success: false, error: "Payment amount/currency mismatch or missing" }, 400);
      }

      if (String(order.status || "").toUpperCase() === "REFUNDED") {
        return c.json({
          success: true,
          message: "Order was refunded and cannot be re-activated",
          data: { orderId, status: order.status, entitlementActivated: false, deduplicated: true },
        });
      }

      const effectiveProviderPaymentId = providerPaymentId || `PAY_${now}_${orderId}`;
      const plan = await db
        .prepare("SELECT scope_type, scope_exam_id FROM premium_plans WHERE id = ?")
        .bind(order.plan_id || "default")
        .first<{ scope_type?: string; scope_exam_id?: string }>()
        .catch(() => null);

      const settlement = await settlePremiumOrder(db, {
        orderId: order.id,
        userId: order.user_id,
        userEmail: order.user_email,
        planId: order.plan_id || "default",
        planName: order.plan_name,
        scopeType: plan?.scope_type === "EXAM" ? "EXAM" : "GLOBAL",
        scopeExamId: plan?.scope_type === "EXAM" ? String(plan.scope_exam_id || "") : "",
        durationDays: order.duration_days,
        isLifetime: Boolean(order.is_lifetime),
        amount: order.amount,
        amountPaise: Number(order.amount_paise || order.amount * 100),
        currency: order.currency,
        paymentMethod: order.payment_method,
        provider: "LEGACY_WEBHOOK",
        providerOrderId: order.provider_order_id || order.id,
        providerPaymentId: effectiveProviderPaymentId,
        grantSource: "PAYMENT",
        settledBy: "legacy_webhook",
        eventType: "LEGACY_WEBHOOK_SUCCESS",
        payloadJson: JSON.stringify({ orderId, providerPaymentId: effectiveProviderPaymentId, status, amount, currency }),
        now,
      });

      if (settlement.conflict) {
        return c.json(
          {
            success: false,
            code: "DUPLICATE_PROVIDER_PAYMENT",
            error: "Provider payment ID has already been settled on another order",
          },
          409
        );
      }

      if (settlement.deduplicated) {
        return c.json({
          success: true,
          message: "Order already verified and processed",
          data: { orderId, status: order.status, entitlementActivated: false, deduplicated: true },
        });
      }

      return c.json({
        success: true,
        data: {
          orderId,
          status: "SUCCESS",
          entitlementActivated: true,
        },
      });
    } else if (status === "REFUNDED") {
      await revokeOrderGrant(db, { orderId }, "Refunded via legacy payment webhook", "legacy_webhook", {
        grantStatus: "REFUNDED",
        markOrderRefunded: true,
        provider: "LEGACY_WEBHOOK",
        eventType: "LEGACY_WEBHOOK_REFUNDED",
        payloadJson: JSON.stringify({ orderId, status }),
        now,
      });

      return c.json({ success: true, data: { orderId, status: "REFUNDED" } });
    } else {
      const targetStatus = status === "CANCELLED" ? "CANCELLED" : "FAILED";
      await db
        .prepare("UPDATE premium_orders SET status = ? WHERE id = ? AND UPPER(COALESCE(status, '')) NOT IN ('SUCCESS', 'REFUNDED')")
        .bind(targetStatus, orderId)
        .run();
      await releaseCouponReservation(db, orderId, "RELEASED", now);

      const refreshed = await db
        .prepare("SELECT status FROM premium_orders WHERE id = ?")
        .bind(orderId)
        .first<{ status: string }>();

      return c.json({ success: true, data: { orderId, status: refreshed?.status || targetStatus } });
    }
  });

  // POST /api/premium/orders/:orderId/simulate-sandbox-payment
  router.post("/orders/:orderId/simulate-sandbox-payment", async (c) => {
    const user = c.get("user");
    if (!user || !user.isAdmin || c.env.PREMIUM_SANDBOX_ENABLED !== "true") {
      return c.json({ success: false, error: "Sandbox payment simulation is unavailable." }, 403);
    }

    const orderId = c.req.param("orderId");
    const db = c.env.DB;

    const order = await db
      .prepare("SELECT * FROM premium_orders WHERE id = ?")
      .bind(orderId)
      .first<PremiumOrderRow>();

    if (!order) {
      return c.json({ success: false, error: "Order not found" }, 404);
    }

    if (order.user_id !== user.uid) {
      return c.json({ success: false, error: "Sandbox testing is limited to the administrator's own orders." }, 403);
    }

    const now = Date.now();
    if (order.expires_at <= now && order.status !== "SUCCESS") {
      await db
        .prepare("UPDATE premium_orders SET status = 'EXPIRED' WHERE id = ? AND UPPER(COALESCE(status, '')) NOT IN ('SUCCESS', 'REFUNDED')")
        .bind(orderId)
        .run();
      return c.json({ success: false, error: "Payment session expired. Cannot simulate payment on expired order." }, 400);
    }

    if (order.status === "SUCCESS") {
      return c.json({ success: true, message: "Order already verified and processed" });
    }

    const providerPaymentId = `SANDBOX_PAY_${now}_${Math.random().toString(36).substring(2, 7).toUpperCase()}`;
    const settlement = await settlePremiumOrder(db, {
      orderId: order.id,
      userId: order.user_id,
      userEmail: order.user_email,
      planId: order.plan_id || "default",
      planName: order.plan_name,
      scopeType: "GLOBAL",
      durationDays: order.duration_days,
      isLifetime: Boolean(order.is_lifetime),
      amount: order.amount,
      amountPaise: Number(order.amount_paise || order.amount * 100),
      currency: order.currency,
      paymentMethod: order.payment_method,
      provider: "LEGACY_WEBHOOK",
      providerOrderId: order.provider_order_id || order.id,
      providerPaymentId,
      grantSource: "PAYMENT",
      settledBy: user.email || "sandbox_admin",
      eventType: "SANDBOX_PAYMENT_SIMULATED",
      isTest: true,
      now,
    });

    if (settlement.deduplicated) {
      return c.json({ success: true, message: "Order already verified and processed", data: { orderId, deduplicated: true } });
    }

    return c.json({
      success: true,
      data: {
        orderId,
        status: "SUCCESS",
        providerPaymentId,
        entitlement: settlement.legacyEntitlement,
      },
    });
  });

  return router;
}

export const premiumRoutes = createPremiumRoutes();

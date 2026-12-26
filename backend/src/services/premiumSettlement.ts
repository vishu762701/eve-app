// ============================================================================
// Atomic Premium Settlement, Queued Grant Stacking & Isolated Revocation
// ============================================================================

import {
  PremiumEntitlementGrantRow,
  PremiumEntitlementRow,
  PremiumOrderRow,
  PremiumSettlementRow,
} from "../types";
import {
  loadUserGrantRows,
  prepareDerivedGlobalCacheStatement,
  toGrantSummary,
  PremiumGrantSummary,
} from "./premiumAccess";
import { prepareCouponSettlementStatements } from "./premiumCoupons";

export type SettlementProvider = "PLAY_BILLING" | "ADMIN_GRANT" | "LEGACY_WEBHOOK";
export type GrantSource = "PLAY_BILLING" | "PAYMENT" | "ADMIN_GRANTED" | "TRIAL";

export interface SettlePremiumOrderInput {
  orderId: string;
  userId: string;
  userEmail?: string;
  planId: string;
  planName: string;
  scopeType: "GLOBAL" | "EXAM";
  scopeExamId?: string;
  durationDays: number;
  isLifetime: boolean;
  amount: number;
  amountPaise: number;
  originalAmountPaise?: number;
  discountPaise?: number;
  couponCode?: string;
  currency?: string;
  paymentMethod: string;
  provider: SettlementProvider;
  providerOrderId?: string;
  providerPaymentId?: string;
  settlementPaymentId?: string; // Unique key for premium_settlements.provider_payment_id (empty string allowed for ADMIN_GRANT)
  purchaseTokenHash?: string;
  settlementPurchaseTokenHash?: string; // Optional override for subscription renewals sharing the original purchaseTokenHash
  isSubscriptionRenewal?: boolean;
  googlePlayProductId?: string;
  providerEventId?: string;
  grantSource: GrantSource;
  settledBy: string;
  eventType?: string;
  payloadJson?: string;
  planSnapshotJson?: string;
  metadataJson?: string;
  isTest?: boolean;
  createOrderIfMissing?: boolean;
  overrideExpiresAt?: number | null;
  legacySourceOverride?: string;
  legacyProviderIdOverride?: string;
  extraStatements?: D1PreparedStatement[];
  now?: number;
}

export interface SettlePremiumOrderResult {
  settled: boolean;
  deduplicated: boolean;
  conflict: boolean;
  code?: string;
  error?: string;
  orderId: string;
  grant?: PremiumGrantSummary;
  legacyEntitlement?: PremiumEntitlementRow;
}

export interface RevokeOrderGrantResult {
  revoked: boolean;
  alreadyRevoked: boolean;
  notFound: boolean;
  conflict?: boolean;
  code?: string;
  error?: string;
  pendingSettlementRecorded?: boolean;
  alreadyRecorded?: boolean;
  orderId: string;
  grantId?: string;
  userId?: string;
}

/**
 * Checks durable payment-event evidence for a full refund or voided purchase
 * targeting this exact commercial orderId (or a token-only refund lacking orderId).
 * Never swallows DB errors so callers fail closed on D1 outages.
 */
export async function hasDurableRefundTombstone(
  db: D1Database,
  orderId: string,
  purchaseTokenHash: string = ""
): Promise<boolean> {
  const cleanOrderId = String(orderId || "").trim();
  const cleanTokenHash = String(purchaseTokenHash || "").trim();
  if (!cleanOrderId && !cleanTokenHash) return false;
  const row = await db
    .prepare(
      `SELECT id FROM premium_payment_events
       WHERE event_type IN ('RTDN_VOIDED_PURCHASE', 'ORDER_REFUNDED')
         AND status_to IN ('REFUNDED', 'REFUND_PENDING_SETTLEMENT')
         AND (
           (? != '' AND order_id = ?)
           OR (
             (order_id IS NULL OR order_id = '')
             AND ? != ''
             AND json_extract(payload_json, '$.purchaseTokenHash') = ?
           )
         )
       LIMIT 1`
    )
    .bind(cleanOrderId, cleanOrderId, cleanTokenHash, cleanTokenHash)
    .first<{ id: string }>();
  return Boolean(row);
}

/**
 * Checks whether a subscription token was irreversibly revoked subscription-wide
 * via Play RTDN_SUB_12 (distinct from an order-scoped historical refund).
 */
export async function hasTokenWideSubscriptionRevocation(
  db: D1Database,
  purchaseTokenHash: string
): Promise<boolean> {
  const cleanTokenHash = String(purchaseTokenHash || "").trim();
  if (!cleanTokenHash) return false;
  const row = await db
    .prepare(
      `SELECT id FROM premium_payment_events
       WHERE event_type = 'RTDN_SUB_12'
         AND status_to = 'REFUNDED'
         AND json_extract(payload_json, '$.purchaseTokenHash') = ?
       LIMIT 1`
    )
    .bind(cleanTokenHash)
    .first<{ id: string }>();
  return Boolean(row);
}

function isUniqueConstraintError(err: unknown): boolean {
  const msg = String((err as any)?.message || err || "").toLowerCase();
  return (
    msg.includes("unique constraint") ||
    msg.includes("constraint failed") ||
    msg.includes("sqlite_constraint")
  );
}

export async function settlePremiumOrder(
  db: D1Database,
  input: SettlePremiumOrderInput
): Promise<SettlePremiumOrderResult> {
  const now = input.now ?? Date.now();
  const scopeType: "GLOBAL" | "EXAM" =
    String(input.scopeType || "GLOBAL").toUpperCase() === "EXAM" ? "EXAM" : "GLOBAL";
  const scopeExamId = scopeType === "EXAM" ? String(input.scopeExamId || "").trim() : "";
  const currency = String(input.currency || "INR").toUpperCase();
  const providerPaymentId = String(input.providerPaymentId || "").trim();
  const settlementPaymentId =
    input.settlementPaymentId !== undefined ? String(input.settlementPaymentId).trim() : providerPaymentId;
  const purchaseTokenHash = String(input.purchaseTokenHash || "").trim();
  const settlementPurchaseTokenHash =
    input.settlementPurchaseTokenHash !== undefined
      ? String(input.settlementPurchaseTokenHash).trim()
      : purchaseTokenHash;
  const providerEventId = String(input.providerEventId || "").trim();

  // Check existing order state first so refunded orders never re-activate
  const existingOrder = await db
    .prepare("SELECT * FROM premium_orders WHERE id = ?")
    .bind(input.orderId)
    .first<PremiumOrderRow>()
    .catch(() => null);

  if (existingOrder) {
    const existingOwner = String(existingOrder.user_id || "").trim();
    if (existingOwner !== input.userId) {
      return {
        settled: false,
        deduplicated: false,
        conflict: true,
        code: "DUPLICATE_PROVIDER_PAYMENT",
        error: "Order has already been claimed by another account",
        orderId: input.orderId,
      };
    }
    const upperOrderStatus = String(existingOrder.status || "").toUpperCase();
    if (upperOrderStatus === "REFUNDED") {
      return {
        settled: false,
        deduplicated: false,
        conflict: false,
        code: "ORDER_REFUNDED",
        error: "Order has already been refunded",
        orderId: input.orderId,
      };
    }
    if (upperOrderStatus === "SUCCESS") {
      const existingTokenHash = String(existingOrder.purchase_token_hash || "").trim();
      if (purchaseTokenHash && existingTokenHash && existingTokenHash !== purchaseTokenHash) {
        return {
          settled: false,
          deduplicated: false,
          conflict: true,
          code: "DUPLICATE_PROVIDER_PAYMENT",
          error: "Order belongs to a different purchase token",
          orderId: input.orderId,
        };
      }
      const existingGrant = await db
        .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
        .bind(input.orderId)
        .first<PremiumEntitlementGrantRow>()
        .catch(() => null);
      if (existingGrant) {
        if (String(existingGrant.user_id || "").trim() !== input.userId) {
          return {
            settled: false,
            deduplicated: false,
            conflict: true,
            code: "DUPLICATE_PROVIDER_PAYMENT",
            error: "Order grant belongs to another account",
            orderId: input.orderId,
          };
        }
        const upperGrantStatus = String(existingGrant.status || "").toUpperCase();
        if (upperGrantStatus === "REFUNDED" || upperGrantStatus === "REVOKED") {
          return {
            settled: false,
            deduplicated: false,
            conflict: false,
            code: "ORDER_REFUNDED",
            error: "Order grant has already been refunded or revoked",
            orderId: input.orderId,
          };
        }
        return {
          settled: false,
          deduplicated: true,
          conflict: false,
          orderId: input.orderId,
          grant: toGrantSummary(existingGrant, now),
        };
      }
      const existingSettlement = await db
        .prepare("SELECT * FROM premium_settlements WHERE order_id = ? LIMIT 1")
        .bind(input.orderId)
        .first<PremiumSettlementRow>()
        .catch(() => null);
      if (existingSettlement) {
        return {
          settled: false,
          deduplicated: true,
          conflict: false,
          orderId: input.orderId,
        };
      }
      return {
        settled: false,
        deduplicated: false,
        conflict: false,
        code: "SETTLEMENT_INCOMPLETE",
        error: "Order is marked successful without a verified settlement or grant",
        orderId: input.orderId,
      };
    }
  }

  // Reject before settling if durable full-refund or terminal token-wide revocation exists
  if (
    (await hasDurableRefundTombstone(db, input.orderId, purchaseTokenHash)) ||
    (input.provider === "PLAY_BILLING" &&
      purchaseTokenHash &&
      (await hasTokenWideSubscriptionRevocation(db, purchaseTokenHash)))
  ) {
    return {
      settled: false,
      deduplicated: false,
      conflict: false,
      code: "ORDER_REFUNDED",
      error: "Order has already been refunded",
      orderId: input.orderId,
    };
  }

  // Load user's existing grants (includes legacy fallback) for scope-aware queuing & derived cache
  const existingGrants = await loadUserGrantRows(db, input.userId);
  const sameScopeActive = existingGrants.filter(
    (g) =>
      String(g.scope_type || "GLOBAL").toUpperCase() === scopeType &&
      String(g.scope_exam_id || "") === scopeExamId &&
      String(g.status || "").toUpperCase() === "ACTIVE" &&
      (Number(g.is_lifetime || 0) === 1 || g.expires_at === null || Number(g.expires_at || 0) > now)
  );

  // Every grant preserves its own purchased lifetime flag and duration;
  // an existing lifetime grant must never convert a separate timed purchase into lifetime.
  const effectiveIsLifetime = input.isLifetime ? 1 : 0;

  let startsAt = now;
  let expiresAt: number | null = null;

  if (effectiveIsLifetime === 1) {
    startsAt = now;
    expiresAt = null;
  } else if (input.overrideExpiresAt !== undefined && input.overrideExpiresAt !== null) {
    startsAt = now;
    expiresAt = Number(input.overrideExpiresAt);
  } else {
    const timedSameScopeActive = sameScopeActive.filter((g) => Number(g.is_lifetime || 0) !== 1);
    const latestExpiry = timedSameScopeActive.reduce(
      (max, g) => Math.max(max, Number(g.expires_at || 0)),
      0
    );
    startsAt = Math.max(now, latestExpiry);
    expiresAt = startsAt + Math.max(0, Number(input.durationDays || 0)) * 86_400_000;
  }

  const grantId = `GR_${crypto.randomUUID()}`;
  const newGrantRow: PremiumEntitlementGrantRow = {
    id: grantId,
    user_id: input.userId,
    plan_id: input.planId || "default",
    plan_name: input.planName || "Premium Pro",
    scope_type: scopeType,
    scope_exam_id: scopeExamId,
    starts_at: startsAt,
    expires_at: expiresAt,
    is_lifetime: effectiveIsLifetime,
    status: "ACTIVE",
    source: input.grantSource,
    order_id: input.orderId,
    purchase_token_hash: purchaseTokenHash,
    created_at: now,
    updated_at: now,
  };

  // STATEMENT #1: Atomic settlement lock guarded at the D1 mutation boundary against
  // concurrent full-refund tombstones. Any duplicate order_id, provider_payment_id,
  // or purchase_token_hash throws a UNIQUE constraint error and rolls back the batch.
  const settlementStmt = db
    .prepare(
      `INSERT INTO premium_settlements (
         id, order_id, provider, provider_payment_id, purchase_token_hash, settled_at, settled_by
       )
       SELECT ?, ?, ?, ?, ?, ?, ?
       WHERE NOT EXISTS (
         SELECT 1 FROM premium_orders
         WHERE id = ? AND UPPER(COALESCE(status, '')) = 'REFUNDED'
       )
       AND NOT EXISTS (
         SELECT 1 FROM premium_payment_events
         WHERE event_type IN ('RTDN_VOIDED_PURCHASE', 'ORDER_REFUNDED')
           AND status_to IN ('REFUNDED', 'REFUND_PENDING_SETTLEMENT')
           AND (
             order_id = ?
             OR (
               (order_id IS NULL OR order_id = '')
               AND ? != ''
               AND json_extract(payload_json, '$.purchaseTokenHash') = ?
             )
           )
       )
       AND NOT EXISTS (
         SELECT 1 FROM premium_payment_events
         WHERE event_type = 'RTDN_SUB_12'
           AND status_to = 'REFUNDED'
           AND ? != ''
           AND json_extract(payload_json, '$.purchaseTokenHash') = ?
       )`
    )
    .bind(
      `STL_${crypto.randomUUID()}`,
      input.orderId,
      input.provider,
      settlementPaymentId,
      settlementPurchaseTokenHash,
      now,
      input.settledBy,
      input.orderId,
      input.orderId,
      purchaseTokenHash,
      purchaseTokenHash,
      purchaseTokenHash,
      purchaseTokenHash
    );

  // STATEMENT #2: Order state transition (or insert for Play verify / RTDN / Admin Grant)
  const orderStmt = existingOrder
    ? db
        .prepare(
          `UPDATE premium_orders
           SET status = 'SUCCESS',
               provider_payment_id = ?,
               paid_at = ?,
               amount_paise = CASE WHEN COALESCE(amount_paise, 0) > 0 THEN amount_paise ELSE ? END,
               google_play_product_id = COALESCE(NULLIF(?, ''), google_play_product_id),
               purchase_token_hash = COALESCE(NULLIF(?, ''), purchase_token_hash),
               provider_event_id = COALESCE(NULLIF(?, ''), provider_event_id),
               plan_snapshot_json = CASE WHEN COALESCE(plan_snapshot_json, '{}') != '{}' THEN plan_snapshot_json ELSE ? END,
               is_test = CASE WHEN ? = 1 THEN 1 ELSE COALESCE(is_test, 0) END
           WHERE id = ?
             AND UPPER(COALESCE(status, '')) NOT IN ('SUCCESS', 'REFUNDED')
             AND EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)`
        )
        .bind(
          providerPaymentId,
          now,
          input.amountPaise,
          input.googlePlayProductId || "",
          purchaseTokenHash,
          providerEventId,
          input.planSnapshotJson || "{}",
          input.isTest ? 1 : 0,
          input.orderId,
          input.orderId
        )
    : db
        .prepare(
          `INSERT INTO premium_orders (
             id, user_id, user_email, plan_id, plan_name, amount, currency,
             duration_days, is_lifetime, payment_method, provider_order_id, provider_payment_id,
             status, created_at, expires_at, paid_at, metadata_json,
             amount_paise, original_amount_paise, discount_paise, coupon_code,
             plan_snapshot_json, google_play_product_id, purchase_token_hash, provider_event_id, is_test
           )
           SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
           WHERE EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)`
        )
        .bind(
          input.orderId,
          input.userId,
          input.userEmail || "",
          input.planId || "default",
          input.planName || "Premium Pro",
          input.amount,
          currency,
          input.durationDays,
          effectiveIsLifetime,
          input.paymentMethod,
          input.providerOrderId || input.orderId,
          providerPaymentId,
          now,
          expiresAt ?? now,
          now,
          input.metadataJson || "{}",
          input.amountPaise,
          input.originalAmountPaise ?? input.amountPaise,
          input.discountPaise ?? 0,
          input.couponCode || "",
          input.planSnapshotJson || "{}",
          input.googlePlayProductId || "",
          purchaseTokenHash,
          providerEventId,
          input.isTest ? 1 : 0,
          input.orderId
        );

  // STATEMENT #3: Insert multi-grant entitlement row
  const grantStmt = db
    .prepare(
      `INSERT INTO premium_entitlement_grants (
         id, user_id, plan_id, plan_name, scope_type, scope_exam_id,
         starts_at, expires_at, is_lifetime, status, source,
         order_id, purchase_token_hash, created_at, updated_at
       )
       SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?
       WHERE EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)`
    )
    .bind(
      newGrantRow.id,
      newGrantRow.user_id,
      newGrantRow.plan_id,
      newGrantRow.plan_name,
      newGrantRow.scope_type,
      newGrantRow.scope_exam_id,
      newGrantRow.starts_at,
      newGrantRow.expires_at,
      newGrantRow.is_lifetime,
      newGrantRow.source,
      newGrantRow.order_id,
      newGrantRow.purchase_token_hash,
      newGrantRow.created_at,
      newGrantRow.updated_at,
      input.orderId
    );

  const batch: D1PreparedStatement[] = [settlementStmt, orderStmt, grantStmt];

  // STATEMENT #4: Update derived GLOBAL cache in `premium_entitlements` (strictly GLOBAL only)
  const mergedGrants = [...existingGrants, newGrantRow];
  const derivedStmt = prepareDerivedGlobalCacheStatement(db, input.userId, mergedGrants, now, {
    fallbackProviderId: input.legacyProviderIdOverride || providerPaymentId || input.settledBy,
    legacySourceOverride: input.legacySourceOverride,
    requireOrderIdSettled: input.orderId,
  });
  if (derivedStmt) {
    batch.push(derivedStmt);
  }

  // STATEMENT #5: Immutable entitlement event ledger
  const prevGlobalActive = existingGrants.filter(
    (g) =>
      String(g.scope_type || "GLOBAL").toUpperCase() === "GLOBAL" &&
      String(g.status || "").toUpperCase() === "ACTIVE" &&
      Number(g.starts_at || 0) <= now &&
      (Number(g.is_lifetime || 0) === 1 || g.expires_at === null || Number(g.expires_at || 0) > now)
  );
  const prevSameScope = sameScopeActive[sameScopeActive.length - 1];
  const entAction =
    input.grantSource === "PLAY_BILLING" || input.grantSource === "PAYMENT"
      ? "purchase"
      : sameScopeActive.length > 0
      ? "extend"
      : "grant";

  batch.push(
    db
      .prepare(
        `INSERT INTO premium_entitlement_events (
           id, user_id, action, plan_name, duration_days, is_lifetime,
           previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
           new_is_premium, new_plan_name, new_expires_at, new_lifetime,
           batch_id, actor_uid, actor_email, reason, created_at
         )
         SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, NULL, ?, ?, ?, ?
         WHERE EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)`
      )
      .bind(
        crypto.randomUUID(),
        input.userId,
        entAction,
        input.planName,
        input.durationDays,
        effectiveIsLifetime,
        prevGlobalActive.length > 0 || prevSameScope ? 1 : 0,
        prevSameScope?.plan_name || "",
        Number(prevSameScope?.expires_at || 0),
        prevSameScope?.is_lifetime ? 1 : 0,
        input.planName,
        Number(expiresAt || 0),
        effectiveIsLifetime,
        input.settledBy,
        input.userEmail || input.settledBy,
        `${scopeType}${scopeExamId ? `:${scopeExamId}` : ""} (${input.provider})`,
        now,
        input.orderId
      )
  );

  // STATEMENT #6: Payment event audit log
  batch.push(
    db
      .prepare(
        `INSERT INTO premium_payment_events (
           id, order_id, provider, provider_event_id, event_type,
           status_from, status_to, payload_json, created_at
         )
         SELECT ?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?
         WHERE EXISTS (SELECT 1 FROM premium_settlements WHERE order_id = ?)`
      )
      .bind(
        `PEV_${crypto.randomUUID()}`,
        input.orderId,
        input.provider,
        providerEventId,
        input.eventType || "ORDER_SETTLED",
        existingOrder?.status || "NEW",
        input.payloadJson || "{}",
        now,
        input.orderId
      )
  );

  // STATEMENT #7: Settle any RESERVED coupon atomically in the same batch (RESERVED -> REDEEMED + used_count++)
  const couponStmts = await prepareCouponSettlementStatements(db, input.orderId, now);
  if (couponStmts.length > 0) {
    batch.push(...couponStmts);
  }

  if (input.extraStatements && input.extraStatements.length > 0) {
    batch.push(...input.extraStatements);
  }

  let batchResults: D1Result<unknown>[] = [];
  try {
    batchResults = await db.batch(batch);
  } catch (err) {
    if (isUniqueConstraintError(err)) {
      // Distinguish idempotent replay on the same order/user vs cross-order/cross-user conflict
      const existingOrderById = await db
        .prepare("SELECT * FROM premium_orders WHERE id = ? LIMIT 1")
        .bind(input.orderId)
        .first<PremiumOrderRow>()
        .catch(() => null);
      if (existingOrderById) {
        if (String(existingOrderById.user_id || "").trim() !== input.userId) {
          return {
            settled: false,
            deduplicated: false,
            conflict: true,
            code: "DUPLICATE_PROVIDER_PAYMENT",
            error: "Order has already been settled by another account",
            orderId: input.orderId,
          };
        }
        const existingTokenHash = String(existingOrderById.purchase_token_hash || "").trim();
        if (purchaseTokenHash && existingTokenHash && existingTokenHash !== purchaseTokenHash) {
          return {
            settled: false,
            deduplicated: false,
            conflict: true,
            code: "DUPLICATE_PROVIDER_PAYMENT",
            error: "Order belongs to a different purchase token",
            orderId: input.orderId,
          };
        }
        if (String(existingOrderById.status || "").toUpperCase() === "REFUNDED") {
          return {
            settled: false,
            deduplicated: false,
            conflict: false,
            code: "ORDER_REFUNDED",
            error: "Order has already been refunded",
            orderId: input.orderId,
          };
        }
        const existingGrantByOrder = await db
          .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
          .bind(input.orderId)
          .first<PremiumEntitlementGrantRow>()
          .catch(() => null);
        if (existingGrantByOrder) {
          if (String(existingGrantByOrder.user_id || "").trim() !== input.userId) {
            return {
              settled: false,
              deduplicated: false,
              conflict: true,
              code: "DUPLICATE_PROVIDER_PAYMENT",
              error: "Order grant belongs to another account",
              orderId: input.orderId,
            };
          }
          const upperGrantStatus = String(existingGrantByOrder.status || "").toUpperCase();
          if (upperGrantStatus === "REFUNDED" || upperGrantStatus === "REVOKED") {
            return {
              settled: false,
              deduplicated: false,
              conflict: false,
              code: "ORDER_REFUNDED",
              error: "Order grant has already been refunded or revoked",
              orderId: input.orderId,
            };
          }
          return {
            settled: false,
            deduplicated: true,
            conflict: false,
            orderId: input.orderId,
            grant: toGrantSummary(existingGrantByOrder, now),
          };
        }
      }

      if (purchaseTokenHash && !input.isSubscriptionRenewal) {
        const existingGrantByToken = await db
          .prepare("SELECT * FROM premium_entitlement_grants WHERE purchase_token_hash = ? ORDER BY created_at DESC LIMIT 1")
          .bind(purchaseTokenHash)
          .first<PremiumEntitlementGrantRow>()
          .catch(() => null);
        if (existingGrantByToken && String(existingGrantByToken.user_id || "").trim() === input.userId) {
          const upperGrantStatus = String(existingGrantByToken.status || "").toUpperCase();
          if (upperGrantStatus === "REFUNDED" || upperGrantStatus === "REVOKED") {
            return {
              settled: false,
              deduplicated: false,
              conflict: false,
              code: "ORDER_REFUNDED",
              error: "Order grant has already been refunded or revoked",
              orderId: existingGrantByToken.order_id || input.orderId,
            };
          }
          return {
            settled: false,
            deduplicated: true,
            conflict: false,
            orderId: existingGrantByToken.order_id || input.orderId,
            grant: toGrantSummary(existingGrantByToken, now),
          };
        }
      }

      return {
        settled: false,
        deduplicated: false,
        conflict: true,
        code: "DUPLICATE_PROVIDER_PAYMENT",
        error: "Payment or purchase token has already been settled on another order",
        orderId: input.orderId,
      };
    }
    throw err;
  }

  if (Number(batchResults[0]?.meta?.changes || 0) === 0) {
    return {
      settled: false,
      deduplicated: false,
      conflict: false,
      code: "ORDER_REFUNDED",
      error: "Order was refunded before settlement completed",
      orderId: input.orderId,
    };
  }

  const legacyEntitlement: PremiumEntitlementRow = {
    user_id: input.userId,
    plan_id: newGrantRow.plan_id,
    plan_name: newGrantRow.plan_name,
    payment_order_id: input.orderId,
    payment_provider_id: input.legacyProviderIdOverride || providerPaymentId || input.settledBy,
    activated_at: startsAt,
    expires_at: expiresAt,
    is_lifetime: effectiveIsLifetime,
    status: "ACTIVE",
    source: input.legacySourceOverride || input.grantSource,
    created_at: now,
    updated_at: now,
  };

  return {
    settled: true,
    deduplicated: false,
    conflict: false,
    orderId: input.orderId,
    grant: toGrantSummary(newGrantRow, now),
    legacyEntitlement,
  };
}

/**
 * Isolated refund/revocation: revokes ONLY the grant tied to `orderId` / `purchaseTokenHash`
 * without harming unrelated Global, Exam, or Admin grants, and atomically refreshes
 * the derived `premium_entitlements` cache.
 */
export async function revokeOrderGrant(
  db: D1Database,
  target: { orderId?: string; purchaseTokenHash?: string; grantId?: string },
  reason: string,
  actor: string,
  options?: {
    grantStatus?: "REFUNDED" | "REVOKED" | "EXPIRED";
    markOrderRefunded?: boolean;
    persistIfMissing?: boolean;
    skipPaymentEventInsert?: boolean;
    provider?: string;
    providerEventId?: string;
    eventType?: string;
    payloadJson?: string;
    extraStatements?: D1PreparedStatement[];
    now?: number;
    _reconcilePass?: number;
  }
): Promise<RevokeOrderGrantResult> {
  const now = options?.now ?? Date.now();
  const grantStatus = options?.grantStatus || "REFUNDED";
  const markOrderRefunded = options?.markOrderRefunded ?? grantStatus === "REFUNDED";
  const explicitOrderId = String(target.orderId || "").trim();
  const tokenHash = String(target.purchaseTokenHash || "").trim();
  const reconcilePass = options?._reconcilePass ?? 0;

  let grantRow: PremiumEntitlementGrantRow | null = null;
  if (target.grantId) {
    grantRow = await db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE id = ?")
      .bind(target.grantId)
      .first<PremiumEntitlementGrantRow>();
  }
  if (!grantRow && explicitOrderId) {
    grantRow = await db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
      .bind(explicitOrderId)
      .first<PremiumEntitlementGrantRow>();
  }
  // Never fall back to another grant sharing the purchase token when an explicit orderId was given;
  // fail safely on ambiguous token-only lookups spanning multiple orders.
  if (!grantRow && !explicitOrderId && !target.grantId && tokenHash) {
    const tokenGrantMatches = (await db
      .prepare(
        `SELECT * FROM premium_entitlement_grants
         WHERE purchase_token_hash = ?
         ORDER BY created_at DESC LIMIT 2`
      )
      .bind(tokenHash)
      .all<PremiumEntitlementGrantRow>()).results || [];
    const distinctGrantOrders = new Set(tokenGrantMatches.map((g) => String(g.order_id || "").trim()).filter(Boolean));
    if (distinctGrantOrders.size > 1) {
      return {
        revoked: false,
        alreadyRevoked: false,
        notFound: false,
        conflict: true,
        code: "REFUND_AMBIGUOUS",
        error: "Multiple orders share this purchase token; explicit orderId is required",
        orderId: "",
      };
    }
    grantRow = tokenGrantMatches[0] || null;
  }

  let effectiveOrderId = String(explicitOrderId || grantRow?.order_id || "").trim();
  if (!effectiveOrderId && !grantRow && tokenHash) {
    const tokenOrderMatches = (await db
      .prepare(
        `SELECT * FROM premium_orders
         WHERE purchase_token_hash = ?
         ORDER BY created_at DESC LIMIT 2`
      )
      .bind(tokenHash)
      .all<PremiumOrderRow>()).results || [];
    if (tokenOrderMatches.length > 1) {
      return {
        revoked: false,
        alreadyRevoked: false,
        notFound: false,
        conflict: true,
        code: "REFUND_AMBIGUOUS",
        error: "Multiple orders share this purchase token; explicit orderId is required",
        orderId: "",
      };
    }
    effectiveOrderId = String(tokenOrderMatches[0]?.id || "").trim();
  }

  const orderRow = effectiveOrderId
    ? await db
        .prepare("SELECT * FROM premium_orders WHERE id = ?")
        .bind(effectiveOrderId)
        .first<PremiumOrderRow>()
    : null;

  // Close grant/order read-skew window: if orderRow appeared after grantRow read null, re-read grantRow.
  if (!grantRow && effectiveOrderId && orderRow) {
    grantRow = await db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
      .bind(effectiveOrderId)
      .first<PremiumEntitlementGrantRow>();
  }

  // Validate consistency across orderId, purchaseTokenHash, and owner identity
  if (
    tokenHash &&
    ((grantRow?.purchase_token_hash && grantRow.purchase_token_hash !== tokenHash) ||
      (orderRow?.purchase_token_hash && orderRow.purchase_token_hash !== tokenHash))
  ) {
    return {
      revoked: false,
      alreadyRevoked: false,
      notFound: false,
      conflict: true,
      code: "REFUND_IDENTITY_MISMATCH",
      error: "Refund order ID and purchase token do not match",
      orderId: effectiveOrderId,
    };
  }
  if (grantRow && orderRow && grantRow.user_id !== orderRow.user_id) {
    return {
      revoked: false,
      alreadyRevoked: false,
      notFound: false,
      conflict: true,
      code: "REFUND_IDENTITY_MISMATCH",
      error: "Grant and order ownership do not match",
      orderId: effectiveOrderId,
    };
  }

  if (!grantRow && !orderRow) {
    if (options?.persistIfMissing) {
      const existingPending = await hasDurableRefundTombstone(db, effectiveOrderId, tokenHash);
      const basePayload = (() => {
        try {
          const parsed = options.payloadJson ? JSON.parse(options.payloadJson) : {};
          return JSON.stringify({
            ...(parsed && typeof parsed === "object" ? parsed : {}),
            orderId: effectiveOrderId || undefined,
            purchaseTokenHash: tokenHash || undefined,
          });
        } catch {
          return JSON.stringify({
            reason,
            orderId: effectiveOrderId || undefined,
            purchaseTokenHash: tokenHash || undefined,
          });
        }
      })();
      try {
        // Guard tombstone insert at D1 mutation boundary against concurrent settlement committing
        // between our reads and this insert.
        const insertRes = await db
          .prepare(
            `INSERT INTO premium_payment_events (
               id, order_id, provider, provider_event_id, event_type,
               status_from, status_to, payload_json, created_at
             )
             SELECT ?, ?, ?, ?, ?, 'MISSING', 'REFUND_PENDING_SETTLEMENT', ?, ?
             WHERE NOT EXISTS (
               SELECT 1 FROM premium_orders WHERE id = ? AND ? != ''
             )
             AND NOT EXISTS (
               SELECT 1 FROM premium_entitlement_grants WHERE order_id = ? AND ? != ''
             )
             AND NOT EXISTS (
               SELECT 1 FROM premium_entitlement_grants WHERE purchase_token_hash = ? AND ? = '' AND ? != ''
             )
             AND NOT EXISTS (
               SELECT 1 FROM premium_orders WHERE purchase_token_hash = ? AND ? = '' AND ? != ''
             )`
          )
          .bind(
            `PEV_${crypto.randomUUID()}`,
            effectiveOrderId,
            options.provider || "PLAY_BILLING",
            options.providerEventId || "",
            options.eventType || "RTDN_VOIDED_PURCHASE",
            basePayload,
            now,
            effectiveOrderId,
            effectiveOrderId,
            effectiveOrderId,
            effectiveOrderId,
            tokenHash,
            effectiveOrderId,
            tokenHash,
            tokenHash,
            effectiveOrderId,
            tokenHash
          )
          .run();
        if (Number(insertRes.meta?.changes || 0) === 0 && reconcilePass < 2) {
          return await revokeOrderGrant(db, target, reason, actor, {
            ...options,
            _reconcilePass: reconcilePass + 1,
          });
        }
        return {
          revoked: false,
          alreadyRevoked: false,
          notFound: true,
          pendingSettlementRecorded: true,
          alreadyRecorded: existingPending,
          orderId: effectiveOrderId,
        };
      } catch (err) {
        if (isUniqueConstraintError(err)) {
          return {
            revoked: false,
            alreadyRevoked: false,
            notFound: true,
            pendingSettlementRecorded: true,
            alreadyRecorded: true,
            orderId: effectiveOrderId,
          };
        }
        throw err;
      }
    }
    return {
      revoked: false,
      alreadyRevoked: false,
      notFound: true,
      orderId: effectiveOrderId,
    };
  }

  const userId = String(grantRow?.user_id || orderRow?.user_id || "").trim();
  if (
    grantRow &&
    String(grantRow.status || "").toUpperCase() === grantStatus &&
    (!markOrderRefunded || !orderRow || String(orderRow.status || "").toUpperCase() === "REFUNDED")
  ) {
    return {
      revoked: false,
      alreadyRevoked: true,
      notFound: false,
      orderId: effectiveOrderId,
      grantId: grantRow.id,
      userId,
    };
  }

  const batch: D1PreparedStatement[] = [];

  if (markOrderRefunded && effectiveOrderId) {
    batch.push(
      db
        .prepare(
          `UPDATE premium_orders
           SET status = 'REFUNDED'
           WHERE id = ? AND UPPER(COALESCE(status, '')) != 'REFUNDED'`
        )
        .bind(effectiveOrderId)
    );
  }

  if (grantRow) {
    batch.push(
      db
        .prepare(
          `UPDATE premium_entitlement_grants
           SET status = ?, updated_at = ?
           WHERE id = ? AND UPPER(COALESCE(status, '')) != 'REFUNDED'`
        )
        .bind(grantStatus, now, grantRow.id)
    );

    const allGrants = await loadUserGrantRows(db, userId);
    const updatedGrants = allGrants.map((g) =>
      g.id === grantRow!.id ? { ...g, status: grantStatus, updated_at: now } : g
    );
    const derivedStmt = prepareDerivedGlobalCacheStatement(db, userId, updatedGrants, now);
    if (derivedStmt) {
      batch.push(derivedStmt);
    }

    batch.push(
      db
        .prepare(
          `INSERT INTO premium_entitlement_events (
             id, user_id, action, plan_name, duration_days, is_lifetime,
             previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
             new_is_premium, new_plan_name, new_expires_at, new_lifetime,
             batch_id, actor_uid, actor_email, reason, created_at
           ) VALUES (?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)`
        )
        .bind(
          crypto.randomUUID(),
          userId,
          grantStatus === "REFUNDED" ? "refund" : grantStatus === "EXPIRED" ? "expire" : "revoke",
          grantRow.plan_name,
          grantRow.status === "ACTIVE" ? 1 : 0,
          grantRow.plan_name,
          Number(grantRow.expires_at || 0),
          grantRow.is_lifetime ? 1 : 0,
          updatedGrants.some(
            (g) =>
              g.scope_type === "GLOBAL" &&
              g.status === "ACTIVE" &&
              g.starts_at <= now &&
              (g.is_lifetime === 1 || g.expires_at === null || g.expires_at > now)
          )
            ? 1
            : 0,
          grantRow.plan_name,
          Number(grantRow.expires_at || 0),
          grantRow.is_lifetime ? 1 : 0,
          actor,
          actor,
          reason || grantStatus,
          now
        )
    );
  } else if (userId) {
    // Fallback for legacy orders without a grant row (guarded strictly by payment_order_id)
    const legacyEnt = await db
      .prepare("SELECT * FROM premium_entitlements WHERE user_id = ? AND payment_order_id = ?")
      .bind(userId, effectiveOrderId)
      .first<PremiumEntitlementRow>();
    if (legacyEnt) {
      batch.push(
        db
          .prepare(
            `UPDATE premium_entitlements
             SET status = 'REVOKED', updated_at = ?
             WHERE user_id = ? AND payment_order_id = ?`
          )
          .bind(now, userId, effectiveOrderId)
      );
    }
  }

  if (!options?.skipPaymentEventInsert) {
    batch.push(
      db
        .prepare(
          `INSERT INTO premium_payment_events (
             id, order_id, provider, provider_event_id, event_type,
             status_from, status_to, payload_json, created_at
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
        )
        .bind(
          `PEV_${crypto.randomUUID()}`,
          effectiveOrderId,
          options?.provider || "SYSTEM",
          options?.providerEventId || "",
          options?.eventType || (grantStatus === "REFUNDED" ? "ORDER_REFUNDED" : "GRANT_REVOKED"),
          orderRow?.status || grantRow?.status || "",
          markOrderRefunded ? "REFUNDED" : grantStatus,
          options?.payloadJson || JSON.stringify({ reason }),
          now
        )
    );
  }

  if (options?.extraStatements && options.extraStatements.length > 0) {
    batch.push(...options.extraStatements);
  }

  if (batch.length > 0) {
    await db.batch(batch);
  }

  return {
    revoked: true,
    alreadyRevoked: false,
    notFound: false,
    orderId: effectiveOrderId,
    grantId: grantRow?.id,
    userId,
  };
}

export interface ReconcileSubscriptionTokenInput {
  userId: string;
  purchaseTokenHash: string;
  targetStatus: "ACTIVE" | "EXPIRED" | "REVOKED" | "REFUNDED";
  eventStatusTo: string;
  eventType: string;
  providerEventId: string;
  reason: string;
  actor: string;
  payloadJson?: string;
  orderId?: string;
  expiryTimeMillis?: number | null;
  markOrderRefunded?: boolean;
  now?: number;
}

/**
 * Atomically transitions grants belonging strictly to (userId, purchaseTokenHash),
 * leaving unrelated GLOBAL, EXAM, lifetime, and admin grants intact, and updates
 * the derived GLOBAL cache in the same D1 batch.
 */
export async function reconcileSubscriptionGrantsByToken(
  db: D1Database,
  input: ReconcileSubscriptionTokenInput
): Promise<{ updated: number; alreadySynced: boolean; skippedDueToRefund?: boolean; orderId: string }> {
  const now = input.now ?? Date.now();
  const allGrants = await loadUserGrantRows(db, input.userId);
  const tokenGrants = allGrants.filter(
    (g) => String(g.purchase_token_hash || "").trim() === input.purchaseTokenHash
  );

  const candidates =
    input.targetStatus === "ACTIVE"
      ? tokenGrants.filter(
          (g) =>
            (!input.orderId || g.order_id === input.orderId) &&
            String(g.status || "").toUpperCase() !== "REFUNDED"
        )
      : input.targetStatus === "REFUNDED"
      ? tokenGrants.filter((g) => String(g.status || "").toUpperCase() !== "REFUNDED")
      : tokenGrants.filter((g) => String(g.status || "").toUpperCase() === "ACTIVE");

  const refOrderId = String(
    input.orderId || candidates[candidates.length - 1]?.order_id || tokenGrants[tokenGrants.length - 1]?.order_id || ""
  ).trim();

  const effectiveGrantsToUpdate = candidates.filter((g) => {
    const curStatus = String(g.status || "").toUpperCase();
    if (input.targetStatus === "ACTIVE") {
      return (
        curStatus !== "ACTIVE" ||
        (input.expiryTimeMillis !== undefined &&
          input.expiryTimeMillis !== null &&
          Number(g.expires_at ?? -1) !== Number(input.expiryTimeMillis))
      );
    }
    return curStatus !== input.targetStatus;
  });

  const batch: D1PreparedStatement[] = [];
  const updatedIds = new Set(effectiveGrantsToUpdate.map((g) => g.id));

  if (input.markOrderRefunded) {
    const orderIds = Array.from(
      new Set(
        [...tokenGrants.map((g) => g.order_id), input.orderId || ""].filter((id) => Boolean(id && id.trim()))
      )
    );
    for (const oid of orderIds) {
      batch.push(
        db
          .prepare(
            `UPDATE premium_orders
             SET status = 'REFUNDED'
             WHERE id = ? AND user_id = ? AND UPPER(COALESCE(status, '')) != 'REFUNDED'`
          )
          .bind(oid, input.userId)
      );
    }
  }

  for (const g of effectiveGrantsToUpdate) {
    const nextExpiresAt =
      input.targetStatus === "ACTIVE" && input.expiryTimeMillis !== undefined && input.expiryTimeMillis !== null
        ? Number(input.expiryTimeMillis)
        : input.targetStatus === "EXPIRED" &&
          input.expiryTimeMillis !== undefined &&
          input.expiryTimeMillis !== null &&
          g.expires_at !== null
        ? Math.min(Number(g.expires_at), Number(input.expiryTimeMillis))
        : g.expires_at;

    batch.push(
      db
        .prepare(
          `UPDATE premium_entitlement_grants
           SET status = ?, expires_at = ?, updated_at = ?
           WHERE id = ? AND user_id = ?
             AND UPPER(COALESCE(status, '')) != 'REFUNDED'
             AND (
               ? != 'ACTIVE'
               OR (
                 NOT EXISTS (
                   SELECT 1 FROM premium_orders
                   WHERE id = premium_entitlement_grants.order_id
                     AND UPPER(COALESCE(status, '')) = 'REFUNDED'
                 )
                 AND NOT EXISTS (
                   SELECT 1 FROM premium_payment_events
                   WHERE event_type IN ('RTDN_VOIDED_PURCHASE', 'ORDER_REFUNDED')
                     AND status_to IN ('REFUNDED', 'REFUND_PENDING_SETTLEMENT')
                     AND order_id = premium_entitlement_grants.order_id
                     AND order_id != ''
                 )
                 AND NOT EXISTS (
                   SELECT 1 FROM premium_payment_events
                   WHERE event_type = 'RTDN_SUB_12'
                     AND status_to = 'REFUNDED'
                     AND ? != ''
                     AND json_extract(payload_json, '$.purchaseTokenHash') = ?
                 )
               )
             )`
        )
        .bind(input.targetStatus, nextExpiresAt, now, g.id, input.userId, input.targetStatus, input.purchaseTokenHash, input.purchaseTokenHash)
    );
  }

  const updatedAllGrants = allGrants.map((g) => {
    if (!updatedIds.has(g.id)) return g;
    const nextExpiresAt =
      input.targetStatus === "ACTIVE" && input.expiryTimeMillis !== undefined && input.expiryTimeMillis !== null
        ? Number(input.expiryTimeMillis)
        : input.targetStatus === "EXPIRED" &&
          input.expiryTimeMillis !== undefined &&
          input.expiryTimeMillis !== null &&
          g.expires_at !== null
        ? Math.min(Number(g.expires_at), Number(input.expiryTimeMillis))
        : g.expires_at;
    return { ...g, status: input.targetStatus, expires_at: nextExpiresAt, updated_at: now };
  });

  const updateStartIdx = batch.length - effectiveGrantsToUpdate.length;
  if (effectiveGrantsToUpdate.length > 0) {
    const sample = effectiveGrantsToUpdate[effectiveGrantsToUpdate.length - 1];
    const derivedStmt = prepareDerivedGlobalCacheStatement(db, input.userId, updatedAllGrants, now, {
      requireGrantNotRefundedId: input.targetStatus === "ACTIVE" ? sample.id : undefined,
      requireNotTokenRevokedHash: input.targetStatus === "ACTIVE" ? input.purchaseTokenHash : undefined,
    });
    if (derivedStmt) {
      batch.push(derivedStmt);
    }
    const hasGlobalActiveNow = updatedAllGrants.some(
      (g) =>
        String(g.scope_type || "GLOBAL").toUpperCase() === "GLOBAL" &&
        String(g.status || "").toUpperCase() === "ACTIVE" &&
        Number(g.starts_at || 0) <= now &&
        (Number(g.is_lifetime || 0) === 1 || g.expires_at === null || Number(g.expires_at || 0) > now)
    );
    const entAction =
      input.targetStatus === "REFUNDED"
        ? "refund"
        : input.targetStatus === "EXPIRED"
        ? "expire"
        : input.targetStatus === "ACTIVE"
        ? "restore"
        : "revoke";
    batch.push(
      db
        .prepare(
          `INSERT INTO premium_entitlement_events (
             id, user_id, action, plan_name, duration_days, is_lifetime,
             previous_is_premium, previous_plan_name, previous_expires_at, previous_lifetime,
             new_is_premium, new_plan_name, new_expires_at, new_lifetime,
             batch_id, actor_uid, actor_email, reason, created_at
           ) VALUES (?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)`
        )
        .bind(
          crypto.randomUUID(),
          input.userId,
          entAction,
          sample.plan_name,
          sample.status === "ACTIVE" ? 1 : 0,
          sample.plan_name,
          Number(sample.expires_at || 0),
          sample.is_lifetime ? 1 : 0,
          hasGlobalActiveNow ? 1 : 0,
          sample.plan_name,
          Number(
            (input.targetStatus === "ACTIVE" && input.expiryTimeMillis !== undefined && input.expiryTimeMillis !== null
              ? input.expiryTimeMillis
              : sample.expires_at) || 0
          ),
          sample.is_lifetime ? 1 : 0,
          input.actor,
          input.actor,
          input.reason || input.eventStatusTo,
          now
        )
    );
  }

  if (input.targetStatus === "ACTIVE" && effectiveGrantsToUpdate.length > 0) {
    // Guard event inserts so a losing concurrent recovery never writes misleading RECOVERED audit rows
    const guardSql =
      `WHERE EXISTS (SELECT 1 FROM premium_entitlement_grants WHERE id = ? AND status = 'ACTIVE')
       AND NOT EXISTS (SELECT 1 FROM premium_payment_events WHERE event_type = 'RTDN_SUB_12' AND status_to = 'REFUNDED' AND ? != '' AND json_extract(payload_json, '$.purchaseTokenHash') = ?)`;
    batch.push(
      db
        .prepare(
          `INSERT INTO premium_payment_events (
             id, order_id, provider, provider_event_id, event_type,
             status_from, status_to, payload_json, created_at
           )
           SELECT ?, ?, 'PLAY_BILLING', ?, ?, ?, ?, ?, ?
           ${guardSql}`
        )
        .bind(
          `PEV_${crypto.randomUUID()}`,
          refOrderId,
          input.providerEventId,
          input.eventType,
          tokenGrants[tokenGrants.length - 1]?.status || "",
          input.eventStatusTo,
          input.payloadJson || JSON.stringify({ reason: input.reason }),
          now,
          effectiveGrantsToUpdate[effectiveGrantsToUpdate.length - 1].id,
          input.purchaseTokenHash,
          input.purchaseTokenHash
        )
    );
  } else {
    batch.push(
      db
        .prepare(
          `INSERT INTO premium_payment_events (
             id, order_id, provider, provider_event_id, event_type,
             status_from, status_to, payload_json, created_at
           ) VALUES (?, ?, 'PLAY_BILLING', ?, ?, ?, ?, ?, ?)`
        )
        .bind(
          `PEV_${crypto.randomUUID()}`,
          refOrderId,
          input.providerEventId,
          input.eventType,
          tokenGrants[tokenGrants.length - 1]?.status || "",
          input.eventStatusTo,
          input.payloadJson || JSON.stringify({ reason: input.reason }),
          now
        )
    );
  }

  const batchResults = await db.batch(batch);
  let actualUpdated = 0;
  for (let i = 0; i < effectiveGrantsToUpdate.length; i++) {
    actualUpdated += Number(batchResults[updateStartIdx + i]?.meta?.changes || 0);
  }
  const skippedDueToRefund =
    input.targetStatus === "ACTIVE" &&
    effectiveGrantsToUpdate.length > 0 &&
    actualUpdated < effectiveGrantsToUpdate.length;
  return {
    updated: actualUpdated,
    alreadySynced: effectiveGrantsToUpdate.length === 0,
    skippedDueToRefund: skippedDueToRefund || undefined,
    orderId: refOrderId,
  };
}

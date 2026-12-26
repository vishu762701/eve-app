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
  orderId: string;
  grantId?: string;
  userId?: string;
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

  // Load user's existing grants (includes legacy fallback) for scope-aware queuing & derived cache
  const existingGrants = await loadUserGrantRows(db, input.userId);
  const sameScopeActive = existingGrants.filter(
    (g) =>
      String(g.scope_type || "GLOBAL").toUpperCase() === scopeType &&
      String(g.scope_exam_id || "") === scopeExamId &&
      String(g.status || "").toUpperCase() === "ACTIVE" &&
      (Number(g.is_lifetime || 0) === 1 || g.expires_at === null || Number(g.expires_at || 0) > now)
  );

  const hasLifetimeSameScope = sameScopeActive.some((g) => Number(g.is_lifetime || 0) === 1);
  const effectiveIsLifetime = input.isLifetime || hasLifetimeSameScope ? 1 : 0;

  let startsAt = now;
  let expiresAt: number | null = null;

  if (effectiveIsLifetime === 1) {
    startsAt = now;
    expiresAt = null;
  } else if (input.overrideExpiresAt !== undefined && input.overrideExpiresAt !== null) {
    startsAt = now;
    expiresAt = Number(input.overrideExpiresAt);
  } else {
    const latestExpiry = sameScopeActive.reduce(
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

  // STATEMENT #1: Atomic settlement lock. Any duplicate order_id, provider_payment_id,
  // or purchase_token_hash throws a UNIQUE constraint error and rolls back the batch.
  const settlementStmt = db
    .prepare(
      `INSERT INTO premium_settlements (
         id, order_id, provider, provider_payment_id, purchase_token_hash, settled_at, settled_by
       ) VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      `STL_${crypto.randomUUID()}`,
      input.orderId,
      input.provider,
      settlementPaymentId,
      settlementPurchaseTokenHash,
      now,
      input.settledBy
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
           WHERE id = ? AND UPPER(COALESCE(status, '')) NOT IN ('SUCCESS', 'REFUNDED')`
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
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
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
          input.isTest ? 1 : 0
        );

  // STATEMENT #3: Insert multi-grant entitlement row
  const grantStmt = db
    .prepare(
      `INSERT INTO premium_entitlement_grants (
         id, user_id, plan_id, plan_name, scope_type, scope_exam_id,
         starts_at, expires_at, is_lifetime, status, source,
         order_id, purchase_token_hash, created_at, updated_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)`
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
      newGrantRow.updated_at
    );

  const batch: D1PreparedStatement[] = [settlementStmt, orderStmt, grantStmt];

  // STATEMENT #4: Update derived GLOBAL cache in `premium_entitlements` (strictly GLOBAL only)
  const mergedGrants = [...existingGrants, newGrantRow];
  const derivedStmt = prepareDerivedGlobalCacheStatement(db, input.userId, mergedGrants, now, {
    fallbackProviderId: input.legacyProviderIdOverride || providerPaymentId || input.settledBy,
    legacySourceOverride: input.legacySourceOverride,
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
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, NULL, ?, ?, ?, ?)`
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
        now
      )
  );

  // STATEMENT #6: Payment event audit log
  batch.push(
    db
      .prepare(
        `INSERT INTO premium_payment_events (
           id, order_id, provider, provider_event_id, event_type,
           status_from, status_to, payload_json, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?)`
      )
      .bind(
        `PEV_${crypto.randomUUID()}`,
        input.orderId,
        input.provider,
        providerEventId,
        input.eventType || "ORDER_SETTLED",
        existingOrder?.status || "NEW",
        input.payloadJson || "{}",
        now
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

  try {
    await db.batch(batch);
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
    provider?: string;
    providerEventId?: string;
    eventType?: string;
    payloadJson?: string;
    extraStatements?: D1PreparedStatement[];
    now?: number;
  }
): Promise<RevokeOrderGrantResult> {
  const now = options?.now ?? Date.now();
  const grantStatus = options?.grantStatus || "REFUNDED";
  const markOrderRefunded = options?.markOrderRefunded ?? grantStatus === "REFUNDED";

  let grantRow: PremiumEntitlementGrantRow | null = null;
  if (target.grantId) {
    grantRow = await db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE id = ?")
      .bind(target.grantId)
      .first<PremiumEntitlementGrantRow>()
      .catch(() => null);
  }
  if (!grantRow && target.orderId) {
    grantRow = await db
      .prepare("SELECT * FROM premium_entitlement_grants WHERE order_id = ? LIMIT 1")
      .bind(target.orderId)
      .first<PremiumEntitlementGrantRow>()
      .catch(() => null);
  }
  if (!grantRow && target.purchaseTokenHash) {
    grantRow = await db
      .prepare(
        `SELECT * FROM premium_entitlement_grants
         WHERE purchase_token_hash = ?
         ORDER BY created_at DESC LIMIT 1`
      )
      .bind(target.purchaseTokenHash)
      .first<PremiumEntitlementGrantRow>()
      .catch(() => null);
  }

  const effectiveOrderId = String(target.orderId || grantRow?.order_id || "").trim();
  const orderRow = effectiveOrderId
    ? await db
        .prepare("SELECT * FROM premium_orders WHERE id = ?")
        .bind(effectiveOrderId)
        .first<PremiumOrderRow>()
        .catch(() => null)
    : null;

  if (!grantRow && !orderRow) {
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
        .prepare("UPDATE premium_entitlement_grants SET status = ?, updated_at = ? WHERE id = ?")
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
    // Fallback for legacy orders without a grant row
    const legacyEnt = await db
      .prepare("SELECT * FROM premium_entitlements WHERE user_id = ? AND payment_order_id = ?")
      .bind(userId, effectiveOrderId)
      .first<PremiumEntitlementRow>()
      .catch(() => null);
    if (legacyEnt) {
      batch.push(
        db
          .prepare("UPDATE premium_entitlements SET status = 'REVOKED', updated_at = ? WHERE user_id = ?")
          .bind(now, userId)
      );
    }
  }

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
): Promise<{ updated: number; alreadySynced: boolean; orderId: string }> {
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
           WHERE id = ? AND user_id = ?`
        )
        .bind(input.targetStatus, nextExpiresAt, now, g.id, input.userId)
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

  if (effectiveGrantsToUpdate.length > 0) {
    const derivedStmt = prepareDerivedGlobalCacheStatement(db, input.userId, updatedAllGrants, now);
    if (derivedStmt) {
      batch.push(derivedStmt);
    }
    const sample = effectiveGrantsToUpdate[effectiveGrantsToUpdate.length - 1];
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

  await db.batch(batch);
  return {
    updated: effectiveGrantsToUpdate.length,
    alreadySynced: effectiveGrantsToUpdate.length === 0,
    orderId: refOrderId,
  };
}

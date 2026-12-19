// ============================================================================
// Atomic Concurrency-Safe Coupon Engine & Redemptions Ledger
// ============================================================================

import { PremiumCouponRedemptionRow, PremiumCouponRow } from "../types";

export const COUPON_CODE_REGEX = /^[A-Z0-9][A-Z0-9_-]{2,31}$/;

export function normalizeCouponCode(raw: unknown): string {
  return String(raw || "").trim().toUpperCase();
}

export function parseCouponPlanIds(raw: string | null | undefined): string[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return Array.from(
      new Set(
        parsed
          .map((item) => String(item || "").trim())
          .filter((item) => item.length > 0 && item.length <= 128)
      )
    );
  } catch {
    return [];
  }
}

export function toCouponApiView(row: PremiumCouponRow, liveUsedCount?: number, liveReservedCount?: number) {
  return {
    id: row.id,
    code: row.code,
    description: row.description || "",
    discountType: row.discount_type,
    discountValue: Number(row.discount_value || 0),
    maxDiscountPaise: row.max_discount_paise === null || row.max_discount_paise === undefined ? null : Number(row.max_discount_paise),
    minOrderPaise: Number(row.min_order_paise || 0),
    planIds: parseCouponPlanIds(row.plan_ids_json),
    startsAt: Number(row.starts_at || 0),
    expiresAt: row.expires_at === null || row.expires_at === undefined ? null : Number(row.expires_at),
    maxUses: row.max_uses === null || row.max_uses === undefined ? null : Number(row.max_uses),
    perUserLimit: Number(row.per_user_limit ?? 1),
    usedCount: Number(liveUsedCount ?? row.used_count ?? 0),
    reservedCount: Number(liveReservedCount ?? 0),
    isActive: Boolean(row.is_active),
    isArchived: Boolean(row.is_archived),
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
    createdBy: row.created_by || "",
  };
}

export function computeCouponDiscountPaise(
  coupon: Pick<PremiumCouponRow, "discount_type" | "discount_value" | "max_discount_paise">,
  originalAmountPaise: number
): number {
  const original = Math.max(0, Math.floor(Number(originalAmountPaise || 0)));
  if (original <= 0) return 0;

  let rawDiscount = 0;
  if (coupon.discount_type === "PERCENT") {
    const pct = Math.max(0, Math.min(100, Number(coupon.discount_value || 0)));
    rawDiscount = Math.floor((original * pct) / 100);
    if (coupon.max_discount_paise !== null && coupon.max_discount_paise !== undefined && Number(coupon.max_discount_paise) > 0) {
      rawDiscount = Math.min(rawDiscount, Math.floor(Number(coupon.max_discount_paise)));
    }
  } else {
    rawDiscount = Math.max(0, Math.floor(Number(coupon.discount_value || 0)));
  }

  return Math.min(original, Math.max(0, rawDiscount));
}

export interface CouponValidationResult {
  valid: boolean;
  code?: string;
  error?: string;
  coupon?: PremiumCouponRow;
  couponCode: string;
  discountPaise: number;
  originalAmountPaise: number;
  finalAmountPaise: number;
}

export async function expireStaleCouponReservations(
  db: D1Database,
  now: number = Date.now(),
  couponId?: string
): Promise<void> {
  try {
    if (couponId) {
      await db
        .prepare(
          `UPDATE premium_coupon_redemptions
           SET status = 'EXPIRED', released_at = ?
           WHERE coupon_id = ? AND status = 'RESERVED' AND expires_at <= ?`
        )
        .bind(now, couponId, now)
        .run();
    } else {
      await db
        .prepare(
          `UPDATE premium_coupon_redemptions
           SET status = 'EXPIRED', released_at = ?
           WHERE status = 'RESERVED' AND expires_at <= ?`
        )
        .bind(now, now)
        .run();
    }
  } catch {
    // Best-effort cleanup; live cap checks already filter by expires_at > now.
  }
}

export async function evaluateCouponEligibility(
  db: D1Database,
  input: {
    code: string;
    userId: string;
    planId: string;
    originalAmountPaise: number;
    now?: number;
  }
): Promise<CouponValidationResult> {
  const now = input.now ?? Date.now();
  const couponCode = normalizeCouponCode(input.code);
  const originalAmountPaise = Math.max(0, Math.floor(Number(input.originalAmountPaise || 0)));

  if (!couponCode || !COUPON_CODE_REGEX.test(couponCode)) {
    return {
      valid: false,
      code: "INVALID_COUPON_CODE",
      error: "Enter a valid coupon code.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  const coupon = await db
    .prepare("SELECT * FROM premium_coupons WHERE code = ? LIMIT 1")
    .bind(couponCode)
    .first<PremiumCouponRow>()
    .catch(() => null);

  if (!coupon || Number(coupon.is_archived || 0) === 1 || Number(coupon.is_active || 0) !== 1) {
    return {
      valid: false,
      code: "COUPON_INVALID",
      error: "Coupon code is invalid or no longer active.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  if (Number(coupon.starts_at || 0) > now) {
    return {
      valid: false,
      code: "COUPON_NOT_STARTED",
      error: "This coupon is not active yet.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  if (coupon.expires_at !== null && coupon.expires_at !== undefined && Number(coupon.expires_at) <= now) {
    return {
      valid: false,
      code: "COUPON_EXPIRED",
      error: "This coupon has expired.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  const allowedPlanIds = parseCouponPlanIds(coupon.plan_ids_json);
  if (allowedPlanIds.length > 0 && (!input.planId || !allowedPlanIds.includes(input.planId))) {
    return {
      valid: false,
      code: "COUPON_PLAN_INELIGIBLE",
      error: "This coupon is not applicable to the selected plan.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  if (originalAmountPaise < Number(coupon.min_order_paise || 0)) {
    const minInr = Math.ceil(Number(coupon.min_order_paise || 0) / 100);
    return {
      valid: false,
      code: "COUPON_MIN_ORDER_NOT_MET",
      error: `Minimum order value for this coupon is ₹${minInr}.`,
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  const counts = await db
    .prepare(
      `SELECT
         COALESCE(SUM(CASE WHEN status = 'REDEEMED' OR (status = 'RESERVED' AND expires_at > ?) THEN 1 ELSE 0 END), 0) AS global_held,
         COALESCE(SUM(CASE WHEN user_id = ? AND (status = 'REDEEMED' OR (status = 'RESERVED' AND expires_at > ?)) THEN 1 ELSE 0 END), 0) AS user_held
       FROM premium_coupon_redemptions
       WHERE coupon_id = ?`
    )
    .bind(now, input.userId, now, coupon.id)
    .first<{ global_held: number; user_held: number }>();

  const globalHeld = Number(counts?.global_held || 0);
  const userHeld = Number(counts?.user_held || 0);

  if (coupon.max_uses !== null && coupon.max_uses !== undefined && globalHeld >= Number(coupon.max_uses)) {
    return {
      valid: false,
      code: "COUPON_MAX_USES_REACHED",
      error: "This coupon has reached its maximum usage limit.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  const perUserLimit = Math.max(1, Number(coupon.per_user_limit ?? 1));
  if (userHeld >= perUserLimit) {
    return {
      valid: false,
      code: "COUPON_USER_LIMIT_REACHED",
      error: "You have already used this coupon the maximum number of times.",
      couponCode,
      discountPaise: 0,
      originalAmountPaise,
      finalAmountPaise: originalAmountPaise,
    };
  }

  const discountPaise = computeCouponDiscountPaise(coupon, originalAmountPaise);
  const finalAmountPaise = Math.max(0, originalAmountPaise - discountPaise);

  return {
    valid: true,
    coupon,
    couponCode: coupon.code,
    discountPaise,
    originalAmountPaise,
    finalAmountPaise,
  };
}

export interface ReserveCouponResult {
  reserved: boolean;
  code?: string;
  error?: string;
  redemptionId?: string;
  couponId?: string;
  couponCode: string;
  discountPaise: number;
  originalAmountPaise: number;
  finalAmountPaise: number;
}

/**
 * Single-statement atomic conditional reservation in `premium_coupon_redemptions`.
 * Concurrent requests racing for the final global or per-user slot cannot both succeed.
 */
export async function reserveCouponAtomically(
  db: D1Database,
  input: {
    couponCode: string;
    userId: string;
    orderId: string;
    planId: string;
    originalAmountPaise: number;
    expiresAt: number;
    now?: number;
  }
): Promise<ReserveCouponResult> {
  const now = input.now ?? Date.now();
  const check = await evaluateCouponEligibility(db, {
    code: input.couponCode,
    userId: input.userId,
    planId: input.planId,
    originalAmountPaise: input.originalAmountPaise,
    now,
  });

  if (!check.valid || !check.coupon) {
    return {
      reserved: false,
      code: check.code || "COUPON_INVALID",
      error: check.error || "Coupon is not valid",
      couponCode: check.couponCode,
      discountPaise: 0,
      originalAmountPaise: check.originalAmountPaise,
      finalAmountPaise: check.originalAmountPaise,
    };
  }

  await expireStaleCouponReservations(db, now, check.coupon.id);

  const redemptionId = `CRD_${crypto.randomUUID()}`;
  const res = await db
    .prepare(
      `INSERT INTO premium_coupon_redemptions (
         id, coupon_id, coupon_code, user_id, order_id, status,
         discount_paise, reserved_at, expires_at, redeemed_at, released_at
       )
       SELECT ?, c.id, c.code, ?, ?, 'RESERVED', ?, ?, ?, NULL, NULL
       FROM premium_coupons c
       WHERE c.id = ?
         AND c.is_active = 1
         AND COALESCE(c.is_archived, 0) = 0
         AND c.starts_at <= ?
         AND (c.expires_at IS NULL OR c.expires_at > ?)
         AND ? >= c.min_order_paise
         AND (
           c.max_uses IS NULL
           OR (
             SELECT COUNT(*) FROM premium_coupon_redemptions r
             WHERE r.coupon_id = c.id
               AND (r.status = 'REDEEMED' OR (r.status = 'RESERVED' AND r.expires_at > ?))
           ) < c.max_uses
         )
         AND (
           SELECT COUNT(*) FROM premium_coupon_redemptions r
           WHERE r.coupon_id = c.id
             AND r.user_id = ?
             AND (r.status = 'REDEEMED' OR (r.status = 'RESERVED' AND r.expires_at > ?))
         ) < c.per_user_limit`
    )
    .bind(
      redemptionId,
      input.userId,
      input.orderId,
      check.discountPaise,
      now,
      input.expiresAt,
      check.coupon.id,
      now,
      now,
      check.originalAmountPaise,
      now,
      input.userId,
      now
    )
    .run();

  if (Number(res?.meta?.changes || 0) !== 1) {
    return {
      reserved: false,
      code: "COUPON_MAX_USES_REACHED",
      error: "Coupon usage limit was just reached. Please try another code or continue without a coupon.",
      couponCode: check.coupon.code,
      discountPaise: 0,
      originalAmountPaise: check.originalAmountPaise,
      finalAmountPaise: check.originalAmountPaise,
    };
  }

  return {
    reserved: true,
    redemptionId,
    couponId: check.coupon.id,
    couponCode: check.coupon.code,
    discountPaise: check.discountPaise,
    originalAmountPaise: check.originalAmountPaise,
    finalAmountPaise: check.finalAmountPaise,
  };
}

/**
 * Prepares atomic statements to transition a RESERVED coupon redemption to REDEEMED
 * and increment `premium_coupons.used_count` strictly when the transition occurred.
 * Included directly inside `settlePremiumOrder`'s D1 batch.
 */
export async function prepareCouponSettlementStatements(
  db: D1Database,
  orderId: string,
  now: number
): Promise<D1PreparedStatement[]> {
  if (!orderId) return [];
  const reserved = await db
    .prepare(
      `SELECT id, coupon_id, status FROM premium_coupon_redemptions
       WHERE order_id = ? AND status = 'RESERVED' LIMIT 1`
    )
    .bind(orderId)
    .first<Pick<PremiumCouponRedemptionRow, "id" | "coupon_id" | "status">>()
    .catch(() => null);

  if (!reserved) return [];

  const redeemStmt = db
    .prepare(
      `UPDATE premium_coupon_redemptions
       SET status = 'REDEEMED', redeemed_at = ?
       WHERE id = ? AND order_id = ? AND status = 'RESERVED'`
    )
    .bind(now, reserved.id, orderId);

  const incrementStmt = db
    .prepare(
      `UPDATE premium_coupons
       SET used_count = used_count + 1, updated_at = ?
       WHERE id = ? AND changes() = 1`
    )
    .bind(now, reserved.coupon_id);

  return [redeemStmt, incrementStmt];
}

export function prepareCouponReleaseStatement(
  db: D1Database,
  orderId: string,
  status: "RELEASED" | "EXPIRED",
  now: number = Date.now()
): D1PreparedStatement {
  return db
    .prepare(
      `UPDATE premium_coupon_redemptions
       SET status = ?, released_at = ?
       WHERE order_id = ? AND status = 'RESERVED'`
    )
    .bind(status, now, orderId);
}

export async function releaseCouponReservation(
  db: D1Database,
  orderId: string,
  status: "RELEASED" | "EXPIRED" = "RELEASED",
  now: number = Date.now()
): Promise<boolean> {
  if (!orderId) return false;
  try {
    const res = await prepareCouponReleaseStatement(db, orderId, status, now).run();
    return Number(res?.meta?.changes || 0) === 1;
  } catch {
    return false;
  }
}

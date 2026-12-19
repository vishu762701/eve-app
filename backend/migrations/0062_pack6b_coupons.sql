-- ============================================================================
-- Migration 0062: Pack 6B Atomic Coupons & Redemptions Ledger
-- Additive, idempotent, D1/SQLite safe.
-- ============================================================================

CREATE TABLE IF NOT EXISTS premium_coupons (
    id TEXT PRIMARY KEY,
    code TEXT NOT NULL UNIQUE CHECK (code = UPPER(code)),
    description TEXT NOT NULL DEFAULT '',
    discount_type TEXT NOT NULL CHECK (discount_type IN ('PERCENT', 'FLAT_PAISE')),
    discount_value INTEGER NOT NULL CHECK (discount_value > 0),
    max_discount_paise INTEGER DEFAULT NULL,
    min_order_paise INTEGER NOT NULL DEFAULT 0,
    plan_ids_json TEXT NOT NULL DEFAULT '[]',
    starts_at INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER DEFAULT NULL,
    max_uses INTEGER DEFAULT NULL,
    per_user_limit INTEGER NOT NULL DEFAULT 1,
    used_count INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL DEFAULT 1,
    is_archived INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    created_by TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_premium_coupons_active
    ON premium_coupons (is_active, is_archived, code);

CREATE TABLE IF NOT EXISTS premium_coupon_redemptions (
    id TEXT PRIMARY KEY,
    coupon_id TEXT NOT NULL,
    coupon_code TEXT NOT NULL,
    user_id TEXT NOT NULL,
    order_id TEXT NOT NULL UNIQUE,
    status TEXT NOT NULL CHECK (status IN ('RESERVED', 'REDEEMED', 'RELEASED', 'EXPIRED')),
    discount_paise INTEGER NOT NULL DEFAULT 0,
    reserved_at INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER NOT NULL DEFAULT 0,
    redeemed_at INTEGER DEFAULT NULL,
    released_at INTEGER DEFAULT NULL
);

CREATE INDEX IF NOT EXISTS idx_coupon_redemptions_coupon_status
    ON premium_coupon_redemptions (coupon_id, status);

CREATE INDEX IF NOT EXISTS idx_coupon_redemptions_coupon_user_status
    ON premium_coupon_redemptions (coupon_id, user_id, status);

CREATE INDEX IF NOT EXISTS idx_coupon_redemptions_status_expires
    ON premium_coupon_redemptions (status, expires_at);

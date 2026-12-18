-- ============================================================================
-- Migration 0060: Pack 6A Premium Plans Catalog & Multi-Grant Entitlements
-- Additive & D1/SQLite safe; preserves premium_config & premium_entitlements.
-- ============================================================================

CREATE TABLE IF NOT EXISTS premium_plans (
    id TEXT PRIMARY KEY,
    slug TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    price_paise INTEGER NOT NULL DEFAULT 0,
    compare_at_price_paise INTEGER DEFAULT NULL,
    price_inr INTEGER NOT NULL DEFAULT 0,
    currency TEXT NOT NULL DEFAULT 'INR',
    duration_days INTEGER NOT NULL DEFAULT 30,
    is_lifetime INTEGER NOT NULL DEFAULT 0,
    valid_until INTEGER DEFAULT NULL,
    scope_type TEXT NOT NULL DEFAULT 'GLOBAL' CHECK (scope_type IN ('GLOBAL', 'EXAM')),
    scope_exam_id TEXT NOT NULL DEFAULT '',
    google_play_product_id TEXT NOT NULL DEFAULT '',
    google_play_base_plan_id TEXT NOT NULL DEFAULT '',
    badge_text TEXT NOT NULL DEFAULT '',
    benefits_json TEXT NOT NULL DEFAULT '[]',
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL DEFAULT 1,
    is_archived INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_premium_plans_active_scope
    ON premium_plans (is_active, is_archived, scope_type, scope_exam_id, sort_order);

CREATE INDEX IF NOT EXISTS idx_premium_plans_play_product
    ON premium_plans (google_play_product_id)
    WHERE google_play_product_id != '';

-- Idempotently backfill the default plan from legacy premium_config
INSERT OR IGNORE INTO premium_plans (
    id, slug, name, description, price_paise, compare_at_price_paise, price_inr, currency,
    duration_days, is_lifetime, valid_until, scope_type, scope_exam_id,
    google_play_product_id, google_play_base_plan_id, badge_text, benefits_json,
    sort_order, is_active, is_archived, created_at, updated_at
)
SELECT
    id,
    'default',
    plan_name,
    description,
    price_inr * 100,
    NULL,
    price_inr,
    currency,
    duration_days,
    is_lifetime,
    NULL,
    'GLOBAL',
    '',
    '',
    '',
    '',
    benefits_json,
    0,
    is_enabled,
    0,
    updated_at,
    updated_at
FROM premium_config
WHERE id = 'default';

INSERT OR IGNORE INTO premium_plans (
    id, slug, name, description, price_paise, compare_at_price_paise, price_inr, currency,
    duration_days, is_lifetime, valid_until, scope_type, scope_exam_id,
    google_play_product_id, google_play_base_plan_id, badge_text, benefits_json,
    sort_order, is_active, is_archived, created_at, updated_at
) VALUES (
    'default',
    'default',
    'Premium Pro',
    'Unlock all eligible tests & unlimited reattempts without the 3-attempt restriction.',
    9900,
    NULL,
    99,
    'INR',
    30,
    0,
    NULL,
    'GLOBAL',
    '',
    '',
    '',
    '',
    '["Access to all eligible tests","Unlimited eligible reattempts","No normal 3-attempt restriction while Premium is active"]',
    0,
    1,
    0,
    0,
    0
);

-- Multi-Grant Entitlements (supports concurrent GLOBAL + multiple EXAM grants)
CREATE TABLE IF NOT EXISTS premium_entitlement_grants (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    plan_id TEXT NOT NULL DEFAULT 'default',
    plan_name TEXT NOT NULL DEFAULT 'Premium Pro',
    scope_type TEXT NOT NULL DEFAULT 'GLOBAL' CHECK (scope_type IN ('GLOBAL', 'EXAM')),
    scope_exam_id TEXT NOT NULL DEFAULT '',
    starts_at INTEGER NOT NULL,
    expires_at INTEGER DEFAULT NULL,
    is_lifetime INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'EXPIRED', 'REVOKED', 'REFUNDED')),
    source TEXT NOT NULL DEFAULT 'PAYMENT',
    order_id TEXT NOT NULL DEFAULT '',
    purchase_token_hash TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_premium_grants_user_scope
    ON premium_entitlement_grants (user_id, status, scope_type, scope_exam_id);

CREATE INDEX IF NOT EXISTS idx_premium_grants_token_hash
    ON premium_entitlement_grants (purchase_token_hash)
    WHERE purchase_token_hash != '';

CREATE UNIQUE INDEX IF NOT EXISTS idx_premium_grants_order_id_unique
    ON premium_entitlement_grants (order_id)
    WHERE order_id IS NOT NULL AND order_id != '';

-- Idempotently backfill existing rows from legacy premium_entitlements as GLOBAL grants
INSERT OR IGNORE INTO premium_entitlement_grants (
    id, user_id, plan_id, plan_name, scope_type, scope_exam_id,
    starts_at, expires_at, is_lifetime, status, source,
    order_id, purchase_token_hash, created_at, updated_at
)
SELECT
    'legacy_' || user_id,
    user_id,
    COALESCE(NULLIF(plan_id, ''), 'default'),
    COALESCE(NULLIF(plan_name, ''), 'Premium Pro'),
    'GLOBAL',
    '',
    activated_at,
    expires_at,
    is_lifetime,
    CASE
        WHEN UPPER(COALESCE(status, 'ACTIVE')) IN ('ACTIVE', 'EXPIRED', 'REVOKED', 'REFUNDED') THEN UPPER(status)
        ELSE 'ACTIVE'
    END,
    CASE
        WHEN UPPER(COALESCE(source, 'PAYMENT')) IN ('PLAY_BILLING', 'PAYMENT', 'ADMIN_GRANTED', 'TRIAL') THEN UPPER(source)
        WHEN UPPER(COALESCE(source, '')) IN ('BULK_ADMIN', 'TELEGRAM_ADMIN_APPROVAL', 'TELEGRAM_MINIAPP_APPROVAL') THEN 'ADMIN_GRANTED'
        ELSE 'PAYMENT'
    END,
    COALESCE(payment_order_id, ''),
    '',
    created_at,
    updated_at
FROM premium_entitlements;

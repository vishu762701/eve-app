-- ============================================================================
-- Migration 0061: Pack 6A Orders Extensions, Atomic Settlement Lock & Payment Events
-- Additive & D1/SQLite safe; preserves existing premium_orders rows.
-- ============================================================================

ALTER TABLE premium_orders ADD COLUMN amount_paise INTEGER NOT NULL DEFAULT 0;
ALTER TABLE premium_orders ADD COLUMN original_amount_paise INTEGER NOT NULL DEFAULT 0;
ALTER TABLE premium_orders ADD COLUMN discount_paise INTEGER NOT NULL DEFAULT 0;
ALTER TABLE premium_orders ADD COLUMN coupon_code TEXT NOT NULL DEFAULT '';
ALTER TABLE premium_orders ADD COLUMN plan_snapshot_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE premium_orders ADD COLUMN google_play_product_id TEXT NOT NULL DEFAULT '';
ALTER TABLE premium_orders ADD COLUMN purchase_token_hash TEXT NOT NULL DEFAULT '';
ALTER TABLE premium_orders ADD COLUMN provider_event_id TEXT NOT NULL DEFAULT '';
ALTER TABLE premium_orders ADD COLUMN is_test INTEGER NOT NULL DEFAULT 0;

UPDATE premium_orders
SET amount_paise = amount * 100,
    original_amount_paise = amount * 100
WHERE amount_paise = 0 AND amount > 0;

CREATE INDEX IF NOT EXISTS idx_premium_orders_token_hash
    ON premium_orders (purchase_token_hash)
    WHERE purchase_token_hash != '';

CREATE INDEX IF NOT EXISTS idx_premium_orders_is_test
    ON premium_orders (is_test)
    WHERE is_test = 1;

-- Atomic D1 Settlement Lock: inserted as Statement #1 of every settlement batch
CREATE TABLE IF NOT EXISTS premium_settlements (
    id TEXT PRIMARY KEY,
    order_id TEXT NOT NULL UNIQUE,
    provider TEXT NOT NULL CHECK (provider IN ('PLAY_BILLING', 'ADMIN_GRANT', 'LEGACY_WEBHOOK')),
    provider_payment_id TEXT NOT NULL DEFAULT '',
    purchase_token_hash TEXT NOT NULL DEFAULT '',
    settled_at INTEGER NOT NULL,
    settled_by TEXT NOT NULL DEFAULT ''
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_premium_settlements_provider_payment_unique
    ON premium_settlements (provider_payment_id)
    WHERE provider_payment_id IS NOT NULL AND provider_payment_id != '';

CREATE UNIQUE INDEX IF NOT EXISTS idx_premium_settlements_token_hash_unique
    ON premium_settlements (purchase_token_hash)
    WHERE purchase_token_hash IS NOT NULL AND purchase_token_hash != '';

-- Immutable Payment & RTDN Audit Timeline + Event Deduplication
CREATE TABLE IF NOT EXISTS premium_payment_events (
    id TEXT PRIMARY KEY,
    order_id TEXT NOT NULL DEFAULT '',
    provider TEXT NOT NULL,
    provider_event_id TEXT NOT NULL DEFAULT '',
    event_type TEXT NOT NULL,
    status_from TEXT NOT NULL DEFAULT '',
    status_to TEXT NOT NULL DEFAULT '',
    payload_json TEXT NOT NULL DEFAULT '{}',
    created_at INTEGER NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_premium_payment_events_event_id_unique
    ON premium_payment_events (provider_event_id)
    WHERE provider_event_id IS NOT NULL AND provider_event_id != '';

CREATE INDEX IF NOT EXISTS idx_premium_payment_events_order_created
    ON premium_payment_events (order_id, created_at DESC);

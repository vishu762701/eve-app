-- ============================================================================
-- Migration 0063: Pack 6B Premium Gates, Expiry Notifications & Query Indexes
-- Additive, idempotent, D1/SQLite safe.
-- ============================================================================

CREATE TABLE IF NOT EXISTS premium_gates (
    id TEXT PRIMARY KEY DEFAULT 'default',
    free_attempts_per_test INTEGER NOT NULL DEFAULT 3,
    lock_topic_tests INTEGER NOT NULL DEFAULT 0,
    lock_pyq_tests INTEGER NOT NULL DEFAULT 0,
    lock_explanations INTEGER NOT NULL DEFAULT 0,
    lock_rank_analytics INTEGER NOT NULL DEFAULT 0,
    lock_cutoff_analytics INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    updated_by TEXT NOT NULL DEFAULT 'admin'
);

INSERT OR IGNORE INTO premium_gates (
    id,
    free_attempts_per_test,
    lock_topic_tests,
    lock_pyq_tests,
    lock_explanations,
    lock_rank_analytics,
    lock_cutoff_analytics,
    updated_at,
    updated_by
) VALUES (
    'default',
    3,
    0,
    0,
    0,
    0,
    0,
    0,
    'admin'
);

CREATE TABLE IF NOT EXISTS premium_expiry_notifications (
    id TEXT PRIMARY KEY,
    grant_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('7D', '1D', 'EXPIRED')),
    sent_at INTEGER NOT NULL,
    UNIQUE(grant_id, kind)
);

CREATE INDEX IF NOT EXISTS idx_premium_expiry_notifications_user
    ON premium_expiry_notifications (user_id, sent_at DESC);

CREATE INDEX IF NOT EXISTS idx_premium_orders_created_id
    ON premium_orders (created_at DESC, id);

CREATE INDEX IF NOT EXISTS idx_premium_orders_status_paid
    ON premium_orders (status, paid_at DESC);

CREATE INDEX IF NOT EXISTS idx_premium_grants_status_expires
    ON premium_entitlement_grants (status, expires_at);

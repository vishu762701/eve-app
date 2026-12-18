-- Migration 0057: Pack 4 Students Directory, Real Presence, Indian/Rajasthan Categories, Bulk Ledger & Student 360
-- Additive & D1/SQLite safe; preserves all existing users/entitlements/attempt rows.

ALTER TABLE users ADD COLUMN phone_digits TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN pwd INTEGER DEFAULT NULL;
ALTER TABLE users ADD COLUMN photo_url TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN app_version TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN admin_note TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN suspension_reason TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN fcm_token_updated_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN fcm_last_accepted_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN fcm_last_error TEXT NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN fcm_token_invalid INTEGER NOT NULL DEFAULT 0;

-- Deterministic, idempotent backfill of normalized phone digits for indexed lookup
UPDATE users
SET phone_digits = REPLACE(
  REPLACE(
    REPLACE(
      REPLACE(
        REPLACE(
          REPLACE(COALESCE(phone, ''), '+', ''),
          ' ', ''
        ),
        '-', ''
      ),
      '(', ''
    ),
    ')', ''
  ),
  '.', ''
)
WHERE COALESCE(phone, '') != '' AND COALESCE(phone_digits, '') = '';

-- Indexed student lookup & keyset pagination indexes
CREATE INDEX IF NOT EXISTS idx_users_phone_digits ON users (phone_digits);
CREATE INDEX IF NOT EXISTS idx_users_eve_id ON users (eve_id);
CREATE INDEX IF NOT EXISTS idx_users_username ON users (username);
CREATE INDEX IF NOT EXISTS idx_users_username_lower ON users (LOWER(COALESCE(username, '')));
CREATE INDEX IF NOT EXISTS idx_users_tg_username_lower ON users (LOWER(COALESCE(telegram_username, '')));
CREATE INDEX IF NOT EXISTS idx_users_email_lower ON users (LOWER(COALESCE(email, '')));
CREATE INDEX IF NOT EXISTS idx_users_last_active_id ON users (last_active DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_users_created_at_id ON users (created_at DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_users_display_name_lower_id ON users (LOWER(COALESCE(display_name, '')), id ASC);

-- Immutable Premium Entitlement Ledger
CREATE TABLE IF NOT EXISTS premium_entitlement_events (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  action TEXT NOT NULL,
  plan_name TEXT NOT NULL DEFAULT '',
  duration_days INTEGER NOT NULL DEFAULT 0,
  is_lifetime INTEGER NOT NULL DEFAULT 0,
  previous_is_premium INTEGER NOT NULL DEFAULT 0,
  previous_plan_name TEXT NOT NULL DEFAULT '',
  previous_expires_at INTEGER NOT NULL DEFAULT 0,
  previous_lifetime INTEGER NOT NULL DEFAULT 0,
  new_is_premium INTEGER NOT NULL DEFAULT 0,
  new_plan_name TEXT NOT NULL DEFAULT '',
  new_expires_at INTEGER NOT NULL DEFAULT 0,
  new_lifetime INTEGER NOT NULL DEFAULT 0,
  batch_id TEXT DEFAULT NULL,
  actor_uid TEXT NOT NULL DEFAULT '',
  actor_email TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_premium_events_user_created ON premium_entitlement_events (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_premium_events_batch ON premium_entitlement_events (batch_id) WHERE batch_id IS NOT NULL;

-- Bonus Attempt Grants & Consumption Ledger
CREATE TABLE IF NOT EXISTS user_bonus_attempts (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  exam_id TEXT NOT NULL DEFAULT '',
  delta INTEGER NOT NULL,
  consumed_count INTEGER NOT NULL DEFAULT 0,
  batch_id TEXT DEFAULT NULL,
  reversed_at INTEGER DEFAULT NULL,
  created_at INTEGER NOT NULL,
  created_by TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_bonus_attempts_user_exam ON user_bonus_attempts (user_id, exam_id, reversed_at, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_bonus_attempts_batch ON user_bonus_attempts (batch_id) WHERE batch_id IS NOT NULL;

-- Server-Authoritative Bulk Previews (Dry-Run)
CREATE TABLE IF NOT EXISTS admin_bulk_previews (
  preview_id TEXT PRIMARY KEY,
  admin_uid TEXT NOT NULL,
  target_ids_hash TEXT NOT NULL,
  target_ids_json TEXT NOT NULL,
  action_type TEXT NOT NULL,
  params_json TEXT NOT NULL,
  result_json TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  consumed_at INTEGER DEFAULT NULL
);
CREATE INDEX IF NOT EXISTS idx_bulk_previews_expires ON admin_bulk_previews (expires_at);

-- Server-Authoritative Bulk Execution Batches & Per-Student Undo Ledger
CREATE TABLE IF NOT EXISTS admin_bulk_batches (
  batch_id TEXT PRIMARY KEY,
  idempotency_key TEXT NOT NULL UNIQUE,
  action_type TEXT NOT NULL,
  actor_uid TEXT NOT NULL,
  actor_email TEXT NOT NULL DEFAULT '',
  params_json TEXT NOT NULL DEFAULT '{}',
  summary_json TEXT NOT NULL DEFAULT '{}',
  created_at INTEGER NOT NULL,
  undo_expires_at INTEGER NOT NULL,
  undone_at INTEGER DEFAULT NULL,
  undone_by TEXT DEFAULT NULL
);
CREATE INDEX IF NOT EXISTS idx_bulk_batches_created ON admin_bulk_batches (created_at DESC);

CREATE TABLE IF NOT EXISTS admin_bulk_batch_items (
  id TEXT PRIMARY KEY,
  batch_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  status TEXT NOT NULL,
  reason TEXT NOT NULL DEFAULT '',
  before_state_json TEXT NOT NULL DEFAULT '{}',
  after_state_json TEXT NOT NULL DEFAULT '{}',
  undone_at INTEGER DEFAULT NULL,
  undo_skip_reason TEXT NOT NULL DEFAULT '',
  FOREIGN KEY (batch_id) REFERENCES admin_bulk_batches (batch_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_bulk_batch_items_batch ON admin_bulk_batch_items (batch_id, status);

-- Dedicated Per-Student In-App Notifications (never leaks via public broadcasts table)
CREATE TABLE IF NOT EXISTS student_notifications (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  title TEXT NOT NULL,
  message TEXT NOT NULL,
  type TEXT NOT NULL DEFAULT 'system',
  batch_id TEXT DEFAULT NULL,
  metadata_json TEXT NOT NULL DEFAULT '{}',
  is_read INTEGER NOT NULL DEFAULT 0,
  read_at INTEGER DEFAULT NULL,
  created_at INTEGER NOT NULL,
  FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_student_notifications_user_created ON student_notifications (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_student_notifications_batch ON student_notifications (batch_id) WHERE batch_id IS NOT NULL;

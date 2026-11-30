-- D1 Migration 0040: Idempotent Admin Premium Extend Tracking
CREATE TABLE IF NOT EXISTS premium_extend_requests (
  request_id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  additional_days INTEGER NOT NULL,
  reason TEXT NOT NULL DEFAULT '',
  new_expires_at INTEGER NOT NULL,
  admin_email TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_premium_extend_requests_user ON premium_extend_requests(user_id, created_at DESC);

-- Phase 1 Security & Trust Hardening (Append-Only Migration)
-- 1. Durable cross-isolate replay protection for Telegram student proof exchange.
-- 2. Durable cross-isolate replay/lease protection for Telegram admin webhook updates.
-- 3. Supporting indexes for O(log N) session-instance idempotency and owner-scoped bookmark joins.

CREATE TABLE IF NOT EXISTS telegram_proof_replays (
  proof_hash TEXT PRIMARY KEY,
  telegram_user_id TEXT NOT NULL,
  auth_date INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_tg_proof_replays_expires
  ON telegram_proof_replays (expires_at);

CREATE TABLE IF NOT EXISTS telegram_webhook_updates (
  update_id INTEGER PRIMARY KEY,
  update_type TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'PROCESSING',
  lease_expires_at INTEGER NOT NULL,
  completed_at INTEGER,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_tg_webhook_updates_status_lease
  ON telegram_webhook_updates (status, lease_expires_at);

CREATE INDEX IF NOT EXISTS idx_attempts_user_server_session
  ON attempts (user_id, server_session_id);

CREATE INDEX IF NOT EXISTS idx_attempt_answers_attempt_question
  ON attempt_answers (attempt_id, question_id);

-- Pack 8A: Admin AI Copilot D1 Lookup Cache & Quota Usage Tables
-- Additive & idempotent on fresh and existing production D1 databases.

CREATE TABLE IF NOT EXISTS ai_copilot_cache (
  cache_key TEXT PRIMARY KEY,
  kind TEXT NOT NULL,
  response_json TEXT NOT NULL,
  model_used TEXT NOT NULL,
  prompt_version TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ai_copilot_cache_expires_at
  ON ai_copilot_cache(expires_at);

CREATE TABLE IF NOT EXISTS ai_copilot_usage (
  id TEXT PRIMARY KEY,
  admin_email TEXT NOT NULL,
  endpoint TEXT NOT NULL,
  mode TEXT NOT NULL,
  status TEXT NOT NULL,
  model_used TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ai_copilot_usage_admin_created
  ON ai_copilot_usage(admin_email, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_ai_copilot_usage_created
  ON ai_copilot_usage(created_at DESC);

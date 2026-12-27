-- EVE Phase 3 Part 3 (R2, R4, R11, R13): Durable Evidence Spend Accounting,
-- Correction Scope Isolation, and Nationwide Official Exam Catalog Directory.
-- Append-only forward migration on top of 0001..0078 (historical migrations remain immutable).
-- DO NOT apply remotely in MODE 3; exercised against local SQLite D1 in automated tests.

CREATE TABLE IF NOT EXISTS official_evidence_spend_ledger (
  id TEXT PRIMARY KEY,
  day_bucket TEXT NOT NULL,
  pdf_sha256 TEXT NOT NULL,
  scope_key TEXT NOT NULL DEFAULT '',
  reserved_tokens INTEGER NOT NULL DEFAULT 0,
  reserved_usd REAL NOT NULL DEFAULT 0,
  actual_tokens INTEGER NOT NULL DEFAULT 0,
  actual_usd REAL NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'reserved'
    CHECK (status IN ('reserved', 'settled', 'released', 'failed')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ev_spend_ledger_day_status
  ON official_evidence_spend_ledger(day_bucket, status);

CREATE TABLE IF NOT EXISTS official_exam_correction_scopes (
  correction_id TEXT PRIMARY KEY,
  exam_id TEXT NOT NULL,
  source_sha256 TEXT NOT NULL,
  scope_key TEXT NOT NULL DEFAULT '',
  page_range TEXT NOT NULL DEFAULT '',
  source_page INTEGER,
  field_key TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ev_corr_scopes_lookup
  ON official_exam_correction_scopes(exam_id, source_sha256, scope_key, field_key, created_at DESC);

CREATE TABLE IF NOT EXISTS official_exam_catalog_entries (
  id TEXT PRIMARY KEY,
  normalized_name TEXT NOT NULL,
  display_name TEXT NOT NULL,
  aliases_json TEXT NOT NULL DEFAULT '[]',
  board_key TEXT NOT NULL DEFAULT '',
  board_name TEXT NOT NULL DEFAULT '',
  state_code TEXT NOT NULL DEFAULT 'IN',
  category TEXT NOT NULL DEFAULT '',
  portal_url TEXT NOT NULL DEFAULT '',
  listing_url TEXT NOT NULL DEFAULT '',
  official_year INTEGER,
  source_category TEXT NOT NULL DEFAULT 'directory_seed'
    CHECK (source_category IN ('directory_seed', 'vault_verified', 'adapter_listing', 'admin_curated')),
  last_verified_at INTEGER,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_exam_catalog_norm_name
  ON official_exam_catalog_entries(normalized_name);

CREATE INDEX IF NOT EXISTS idx_exam_catalog_board_state
  ON official_exam_catalog_entries(board_key, state_code);

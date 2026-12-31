-- Mission EVE-2026-01 (R7): Durable Vault Operation Receipts
-- Forward-only append-only migration on top of 0001..0079 (historical migrations remain immutable).
-- Records low-frequency admin syllabus Vault mutation outcomes (UPLOAD, REPLACE, DETACH, DELETE)
-- without storing raw Telegram references, bot tokens, review tokens, or PDF bytes.

CREATE TABLE IF NOT EXISTS vault_operation_receipts (
  operation_id TEXT PRIMARY KEY,
  idempotency_key TEXT NOT NULL UNIQUE,
  operation TEXT NOT NULL CHECK (operation IN ('UPLOAD', 'REPLACE', 'DETACH', 'DELETE')),
  status TEXT NOT NULL CHECK (status IN ('PENDING', 'COMMITTED', 'SKIPPED_SHARED', 'RETAINED', 'FAILED', 'UNKNOWN')),
  exam_id TEXT,
  document_id TEXT,
  pdf_sha256 TEXT,
  previous_ref_hash TEXT,
  result_ref_hash TEXT,
  actor_uid TEXT NOT NULL,
  error_code TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_vault_receipts_exam_created
  ON vault_operation_receipts(exam_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_vault_receipts_doc_status
  ON vault_operation_receipts(document_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_vault_receipts_status_updated
  ON vault_operation_receipts(status, updated_at DESC);

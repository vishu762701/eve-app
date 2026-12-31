-- Mission EVE-2026-02 (R2): Durable Question Import Chunk Idempotency Receipts
-- Forward-only append-only migration on top of 0001..0080 (historical migrations remain immutable).
-- Stores committed-only chunk receipts so retries, replays, and concurrent duplicates return the
-- original committed count without duplicate inserts, while conflicting payload/exam retries fail closed (409).

CREATE TABLE IF NOT EXISTS question_import_receipts (
  actor_uid TEXT NOT NULL CHECK (length(trim(actor_uid)) > 0 AND length(actor_uid) <= 128),
  batch_id TEXT NOT NULL CHECK (length(trim(batch_id)) > 0 AND length(batch_id) <= 128),
  chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0 AND chunk_index <= 10000),
  exam_id TEXT NOT NULL CHECK (length(trim(exam_id)) > 0 AND length(exam_id) <= 128),
  payload_sha256 TEXT NOT NULL CHECK (length(payload_sha256) = 64 AND payload_sha256 NOT GLOB '*[^0-9a-f]*'),
  inserted_count INTEGER NOT NULL CHECK (inserted_count >= 1 AND inserted_count <= 300),
  committed_at INTEGER NOT NULL CHECK (committed_at > 0),
  PRIMARY KEY (actor_uid, batch_id, chunk_index)
);

CREATE INDEX IF NOT EXISTS idx_question_import_receipts_batch_exam
  ON question_import_receipts(actor_uid, batch_id, exam_id);

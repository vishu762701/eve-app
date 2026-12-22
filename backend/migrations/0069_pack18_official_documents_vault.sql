-- Pack 18: Permanent Official Documents Vault
-- Forward-only & idempotent on fresh and existing production D1 databases.
-- Stores whole authentic official Notification / Vigyapti / Syllabus PDFs permanently
-- with Telegram Vault refs, capture method, verification status, and syllabus page range.

CREATE TABLE IF NOT EXISTS official_documents (
  id TEXT PRIMARY KEY,
  sha256 TEXT NOT NULL UNIQUE,
  board_name TEXT NOT NULL DEFAULT '',
  exam_key TEXT NOT NULL DEFAULT '',
  exam_name TEXT NOT NULL DEFAULT '',
  official_year INTEGER,
  source_url TEXT NOT NULL DEFAULT '',
  source_host TEXT NOT NULL DEFAULT '',
  capture_method TEXT NOT NULL CHECK (capture_method IN ('worker_fetch', 'webview_capture', 'admin_upload')),
  verification_status TEXT NOT NULL CHECK (verification_status IN ('verified_official', 'admin_uploaded')),
  syllabus_page_range TEXT NOT NULL DEFAULT '',
  file_name TEXT NOT NULL,
  file_size_bytes INTEGER NOT NULL DEFAULT 0,
  vault_file_id TEXT NOT NULL DEFAULT '',
  vault_message_id TEXT NOT NULL DEFAULT '',
  storage_ref TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_official_documents_exam_year
  ON official_documents(exam_key, official_year DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_official_documents_board_year
  ON official_documents(board_name, official_year DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_official_documents_storage_ref
  ON official_documents(storage_ref);

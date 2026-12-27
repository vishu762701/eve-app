-- EVE Phase 3 Part 2: Scanned PDF Evidence Cache, Admin Field Corrections Audit,
-- Official Previous-Question-Paper (PYQ) Registry, and Freshness URL Snapshots.
-- Append-only forward migration on top of 0001..0077 (historical migrations remain immutable).
-- DO NOT apply remotely in MODE 3; exercised against local SQLite D1 in automated tests.

CREATE TABLE IF NOT EXISTS official_exam_evidence_cache (
  id TEXT PRIMARY KEY,
  pdf_sha256 TEXT NOT NULL,
  scope_key TEXT NOT NULL DEFAULT '',
  page_range TEXT NOT NULL DEFAULT '',
  verifier_version TEXT NOT NULL,
  document_kind TEXT NOT NULL DEFAULT 'digital'
    CHECK (document_kind IN ('digital', 'scanned', 'mixed', 'legacy_hindi', 'unreadable')),
  extraction_method TEXT NOT NULL DEFAULT 'local_text'
    CHECK (extraction_method IN ('local_text', 'gemini_files_vision', 'hybrid_local_and_vision', 'manual_review')),
  provider_file_uri TEXT NOT NULL DEFAULT '',
  provider_file_name TEXT NOT NULL DEFAULT '',
  provider_file_expires_at INTEGER NOT NULL DEFAULT 0,
  authenticity_status TEXT NOT NULL DEFAULT 'admin_uploaded_unverified',
  accuracy_status TEXT NOT NULL DEFAULT 'review_required'
    CHECK (accuracy_status IN ('verified_consistent', 'review_required', 'unreadable', 'admin_corrected')),
  review_required INTEGER NOT NULL DEFAULT 1,
  provider_call_count INTEGER NOT NULL DEFAULT 0,
  estimated_tokens INTEGER NOT NULL DEFAULT 0,
  evidence_json TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(pdf_sha256, scope_key, page_range, verifier_version)
);

CREATE INDEX IF NOT EXISTS idx_exam_evidence_cache_sha
  ON official_exam_evidence_cache(pdf_sha256, updated_at DESC);

CREATE TABLE IF NOT EXISTS official_exam_field_corrections (
  id TEXT PRIMARY KEY,
  exam_id TEXT NOT NULL,
  field_key TEXT NOT NULL,
  corrected_value_json TEXT NOT NULL,
  prior_extracted_value_json TEXT NOT NULL DEFAULT '',
  source_document_id TEXT NOT NULL DEFAULT '',
  source_sha256 TEXT NOT NULL DEFAULT '',
  source_page INTEGER,
  source_kind TEXT NOT NULL DEFAULT 'admin_correction'
    CHECK (source_kind = 'admin_correction'),
  reason TEXT NOT NULL DEFAULT '',
  corrected_by TEXT NOT NULL,
  corrected_at INTEGER NOT NULL,
  supersedes_before_ms INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_exam_field_corrections_exam_field
  ON official_exam_field_corrections(exam_id, field_key, corrected_at DESC);

CREATE TABLE IF NOT EXISTS previous_paper_records (
  id TEXT PRIMARY KEY,
  exam_id TEXT NOT NULL,
  title TEXT NOT NULL,
  origin_type TEXT NOT NULL
    CHECK (origin_type IN ('official_original', 'admin_labelled_pyq', 'generated_mock')),
  authenticity_status TEXT NOT NULL DEFAULT 'unverified'
    CHECK (authenticity_status IN ('official_verified', 'admin_labelled', 'generated', 'unverified', 'revoked')),
  source_document_id TEXT NOT NULL DEFAULT '',
  pdf_sha256 TEXT NOT NULL DEFAULT '',
  source_url TEXT NOT NULL DEFAULT '',
  board_key TEXT NOT NULL DEFAULT '',
  post_key TEXT NOT NULL DEFAULT '',
  stage_key TEXT NOT NULL DEFAULT '',
  paper_key TEXT NOT NULL DEFAULT '',
  subject_key TEXT NOT NULL DEFAULT '',
  exam_year INTEGER NOT NULL,
  page_range TEXT NOT NULL DEFAULT '',
  question_count INTEGER NOT NULL DEFAULT 0,
  written_marks REAL NOT NULL DEFAULT 0,
  time_limit_minutes INTEGER NOT NULL DEFAULT 0,
  negative_marking_text TEXT NOT NULL DEFAULT '',
  review_status TEXT NOT NULL DEFAULT 'pending_review'
    CHECK (review_status IN ('pending_review', 'approved', 'rejected')),
  review_notes TEXT NOT NULL DEFAULT '',
  reviewed_by TEXT NOT NULL DEFAULT '',
  reviewed_at INTEGER,
  created_by TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  revoked_at INTEGER,
  revoke_reason TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_prev_paper_exam_scope
  ON previous_paper_records(exam_id, review_status, exam_year DESC);

CREATE INDEX IF NOT EXISTS idx_prev_paper_sha
  ON previous_paper_records(pdf_sha256);

CREATE TABLE IF NOT EXISTS previous_paper_question_evidence (
  id TEXT PRIMARY KEY,
  paper_id TEXT NOT NULL,
  question_number INTEGER NOT NULL,
  question_id TEXT NOT NULL DEFAULT '',
  topic TEXT NOT NULL DEFAULT '',
  subtopic TEXT NOT NULL DEFAULT '',
  source_page INTEGER,
  excerpt TEXT NOT NULL DEFAULT '',
  confidence TEXT NOT NULL DEFAULT 'medium'
    CHECK (confidence IN ('high', 'medium', 'low')),
  verified_by TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  UNIQUE(paper_id, question_number)
);

CREATE INDEX IF NOT EXISTS idx_prev_paper_q_ev_paper
  ON previous_paper_question_evidence(paper_id, topic);

CREATE TABLE IF NOT EXISTS syllabus_url_snapshots (
  source_url TEXT PRIMARY KEY,
  board_id TEXT NOT NULL,
  last_sha256 TEXT NOT NULL DEFAULT '',
  last_etag TEXT NOT NULL DEFAULT '',
  last_modified TEXT NOT NULL DEFAULT '',
  last_content_length INTEGER NOT NULL DEFAULT 0,
  last_http_status INTEGER NOT NULL DEFAULT 0,
  last_outcome TEXT NOT NULL DEFAULT '',
  change_kind TEXT NOT NULL DEFAULT 'none'
    CHECK (change_kind IN ('none', 'new', 'same_url_changed_bytes', 'moved_identical_file', 'revised_notification', 'corrigendum', 'withdrawn', 'temporary_outage')),
  consecutive_failures INTEGER NOT NULL DEFAULT 0,
  next_check_after_ms INTEGER NOT NULL DEFAULT 0,
  last_checked_at INTEGER NOT NULL DEFAULT 0,
  last_changed_at INTEGER NOT NULL DEFAULT 0,
  history_json TEXT NOT NULL DEFAULT '[]',
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_syllabus_url_snapshots_board_due
  ON syllabus_url_snapshots(board_id, next_check_after_ms);

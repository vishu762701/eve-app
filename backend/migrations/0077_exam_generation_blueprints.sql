-- EVE Phase 3 S3 Package B: Scope-Bound Verified Generation Blueprints
-- Forward-only append-only migration on top of 0001..0076 (historical migrations remain immutable).
-- Stores one reusable, scope-bound, server-authoritative generation blueprint per compatible
-- exam/document/link/page-range/scheme/extraction version so repeated mock generations avoid
-- redundant PDF storage reads and never leak cross-paper content or trust stale sources.

CREATE TABLE IF NOT EXISTS exam_generation_blueprints (
  id TEXT PRIMARY KEY,
  scope_key TEXT NOT NULL UNIQUE,
  exam_id TEXT NOT NULL,
  document_id TEXT NOT NULL,
  link_id TEXT NOT NULL DEFAULT '',
  pdf_sha256 TEXT NOT NULL,
  board_key TEXT NOT NULL DEFAULT '',
  post_key TEXT NOT NULL DEFAULT '',
  department_key TEXT NOT NULL DEFAULT '',
  stage_key TEXT NOT NULL DEFAULT '',
  level_key TEXT NOT NULL DEFAULT '',
  paper_key TEXT NOT NULL DEFAULT '',
  paper_role TEXT NOT NULL DEFAULT '',
  subject_key TEXT NOT NULL DEFAULT '',
  cycle_year INTEGER NOT NULL DEFAULT 0,
  verified_page_range TEXT NOT NULL DEFAULT '',
  section_boundary_label TEXT NOT NULL DEFAULT '',
  scheme_hash TEXT NOT NULL,
  extraction_version TEXT NOT NULL,
  verification_version TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'review_required',
  status_reason TEXT NOT NULL DEFAULT '',
  blueprint_json TEXT NOT NULL,
  blueprint_hash TEXT NOT NULL,
  pdf_read_count INTEGER NOT NULL DEFAULT 1,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  invalidated_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_gen_blueprints_exam_status
  ON exam_generation_blueprints(exam_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_gen_blueprints_doc_status
  ON exam_generation_blueprints(document_id, status);

CREATE INDEX IF NOT EXISTS idx_gen_blueprints_link_status
  ON exam_generation_blueprints(link_id, status);

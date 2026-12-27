-- EVE Phase 3 S2A/S2B Package A: Per-Link Paper Identity, Verification Evidence & Full Canonical UNIQUE Constraint
-- Forward-only append-only migration on top of 0001..0075 (historical migrations remain immutable).
-- Rebuilds official_document_links (preserving all populated historical rows and edition history)
-- so associations sharing legacy 7-column identity but differing in stage_key, paper_role, board_key,
-- post_key, or recruitment cycle (cycle_year_key) never collide, overwrite, or silently deduplicate.
-- Never upgrades verification_status or invents paper_role for ambiguous legacy records.

CREATE TABLE IF NOT EXISTS official_document_links_v2 (
  id TEXT PRIMARY KEY,
  document_id TEXT NOT NULL,
  exam_id TEXT NOT NULL DEFAULT '',
  exam_key TEXT NOT NULL,
  board_key TEXT NOT NULL DEFAULT '',
  post_key TEXT NOT NULL DEFAULT '',
  department_key TEXT NOT NULL DEFAULT '',
  subject_key TEXT NOT NULL DEFAULT '',
  paper_key TEXT NOT NULL DEFAULT '',
  level_key TEXT NOT NULL DEFAULT '',
  stage_key TEXT NOT NULL DEFAULT '',
  paper_role TEXT NOT NULL DEFAULT '',
  cycle_year_key INTEGER NOT NULL DEFAULT 0,
  syllabus_page_range TEXT NOT NULL DEFAULT '',
  section_label TEXT NOT NULL DEFAULT '',
  verify_json TEXT NOT NULL DEFAULT '',
  verification_status TEXT NOT NULL DEFAULT '',
  capture_method TEXT NOT NULL DEFAULT '',
  source_url TEXT NOT NULL DEFAULT '',
  file_name TEXT NOT NULL DEFAULT '',
  official_year INTEGER,
  edition_rank INTEGER NOT NULL DEFAULT 0,
  is_latest INTEGER NOT NULL DEFAULT 1,
  superseded_at INTEGER,
  superseded_by_doc_id TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(
    document_id,
    exam_id,
    exam_key,
    board_key,
    post_key,
    department_key,
    subject_key,
    paper_key,
    level_key,
    stage_key,
    paper_role,
    cycle_year_key
  )
);

-- Read-preserving copy of all historical 0071 rows with scoped evidence seeded from official_documents.
-- Leaves stage_key = '' and paper_role = '' on legacy rows (no silent inference or status upgrade).
INSERT OR IGNORE INTO official_document_links_v2 (
  id,
  document_id,
  exam_id,
  exam_key,
  board_key,
  post_key,
  department_key,
  subject_key,
  paper_key,
  level_key,
  stage_key,
  paper_role,
  cycle_year_key,
  syllabus_page_range,
  section_label,
  verify_json,
  verification_status,
  capture_method,
  source_url,
  file_name,
  official_year,
  edition_rank,
  is_latest,
  superseded_at,
  superseded_by_doc_id,
  created_at,
  updated_at
)
SELECT
  l.id,
  l.document_id,
  l.exam_id,
  l.exam_key,
  l.board_key,
  l.post_key,
  l.department_key,
  l.subject_key,
  l.paper_key,
  l.level_key,
  '',
  '',
  COALESCE(l.official_year, 0),
  COALESCE(d.syllabus_page_range, ''),
  '',
  COALESCE(d.verify_json, ''),
  COALESCE(d.verification_status, ''),
  COALESCE(d.capture_method, ''),
  COALESCE(d.source_url, ''),
  COALESCE(d.file_name, ''),
  l.official_year,
  l.edition_rank,
  l.is_latest,
  l.superseded_at,
  l.superseded_by_doc_id,
  l.created_at,
  l.updated_at
FROM official_document_links l
LEFT JOIN official_documents d ON d.id = l.document_id;

DROP TABLE official_document_links;
ALTER TABLE official_document_links_v2 RENAME TO official_document_links;

CREATE INDEX IF NOT EXISTS idx_odoc_links_lookup
  ON official_document_links(exam_key, is_latest, official_year DESC, edition_rank DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_odoc_links_exam_id
  ON official_document_links(exam_id, paper_key, is_latest, edition_rank DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_odoc_links_scope
  ON official_document_links(board_key, post_key, department_key, subject_key, paper_key, level_key, is_latest);

CREATE INDEX IF NOT EXISTS idx_odoc_links_exam_doc
  ON official_document_links(exam_id, document_id, is_latest);

CREATE INDEX IF NOT EXISTS idx_odoc_links_role_scope
  ON official_document_links(exam_key, board_key, post_key, paper_role, is_latest);

-- Pack 21 R2: Multi-Subject / Multi-Paper Document Associations & Latest Edition Versioning
-- Forward-only migration on top of 0069 & 0070 (existing migrations 0001..0070 remain immutable).

ALTER TABLE official_documents ADD COLUMN is_latest INTEGER NOT NULL DEFAULT 1;
ALTER TABLE official_documents ADD COLUMN superseded_at INTEGER;
ALTER TABLE official_documents ADD COLUMN superseded_by_doc_id TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN edition_label TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN department TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN subject TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN paper TEXT NOT NULL DEFAULT '';

CREATE INDEX IF NOT EXISTS idx_official_documents_latest
  ON official_documents(is_latest, doc_type, revoked_at, approved_at);

CREATE TABLE IF NOT EXISTS official_document_links (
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
  official_year INTEGER,
  edition_rank INTEGER NOT NULL DEFAULT 0,
  is_latest INTEGER NOT NULL DEFAULT 1,
  superseded_at INTEGER,
  superseded_by_doc_id TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(document_id, exam_key, department_key, subject_key, paper_key, level_key, exam_id)
);

CREATE INDEX IF NOT EXISTS idx_odoc_links_lookup
  ON official_document_links(exam_key, is_latest, official_year DESC, edition_rank DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_odoc_links_exam_id
  ON official_document_links(exam_id, paper_key, is_latest, edition_rank DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_odoc_links_scope
  ON official_document_links(board_key, post_key, department_key, subject_key, paper_key, level_key, is_latest);

-- Backfill approved non-revoked legacy official_documents rows into official_document_links
INSERT OR IGNORE INTO official_document_links (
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
  official_year,
  edition_rank,
  is_latest,
  superseded_at,
  superseded_by_doc_id,
  created_at,
  updated_at
)
SELECT
  'odlnk_' || id,
  id,
  '',
  exam_key,
  LOWER(TRIM(board_name)),
  '',
  LOWER(TRIM(department)),
  LOWER(TRIM(subject)),
  LOWER(TRIM(paper)),
  '',
  official_year,
  COALESCE(official_year, 0) * 1000000,
  is_latest,
  superseded_at,
  superseded_by_doc_id,
  created_at,
  updated_at
FROM official_documents
WHERE TRIM(exam_key) != ''
  AND doc_type IN ('syllabus', 'notification_with_syllabus')
  AND approved_at IS NOT NULL
  AND revoked_at IS NULL;

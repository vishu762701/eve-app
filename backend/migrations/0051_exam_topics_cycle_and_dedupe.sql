-- Migration 0051: Exam Topics, Smart Difficulty Rotation Cycle, and Question Freshness/Dedupe
-- 100% additive & safe for existing production D1 rows.

CREATE TABLE IF NOT EXISTS exam_topics (
  id TEXT PRIMARY KEY,
  exam_id TEXT NOT NULL,
  title TEXT NOT NULL,
  unit_name TEXT DEFAULT '',
  syllabus_weight INTEGER DEFAULT 0,
  sort_order INTEGER DEFAULT 0,
  is_active INTEGER DEFAULT 1,
  created_at TEXT DEFAULT '',
  updated_at TEXT DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_exam_topics_exam_order ON exam_topics (exam_id, sort_order);

ALTER TABLE exams ADD COLUMN easy_every_n_tests INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN syllabus_outline TEXT DEFAULT '';

ALTER TABLE generated_tests ADD COLUMN topic_id TEXT;
ALTER TABLE generated_tests ADD COLUMN test_kind TEXT NOT NULL DEFAULT 'full';
ALTER TABLE generated_tests ADD COLUMN cycle_tag TEXT DEFAULT '';

ALTER TABLE questions ADD COLUMN topic_id TEXT;
ALTER TABLE questions ADD COLUMN question_fingerprint TEXT DEFAULT '';
ALTER TABLE questions ADD COLUMN concept_key TEXT DEFAULT '';
ALTER TABLE questions ADD COLUMN depth_level TEXT NOT NULL DEFAULT 'standard';
ALTER TABLE questions ADD COLUMN duplicate_of_id TEXT;
ALTER TABLE questions ADD COLUMN similarity_score REAL NOT NULL DEFAULT 0;

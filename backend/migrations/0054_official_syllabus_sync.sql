-- Migration 0054: Official Syllabus URL tracking & SHA-256 change detection
-- 100% additive & safe for existing production D1 rows.

ALTER TABLE exams ADD COLUMN official_syllabus_url TEXT DEFAULT '';
ALTER TABLE exams ADD COLUMN syllabus_hash TEXT DEFAULT '';
ALTER TABLE exams ADD COLUMN syllabus_checked_at INTEGER DEFAULT 0;

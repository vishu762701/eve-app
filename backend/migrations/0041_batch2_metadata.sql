-- Migration 0041: Additive Batch 2 metadata for Exam ordering, Syllabus metadata, and AI provider provenance.
-- Defensive getTableColumns checks keep pre-0041 schemas compatible.
ALTER TABLE exams ADD COLUMN display_order INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN syllabus_size_bytes INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN syllabus_uploaded_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE generated_tests ADD COLUMN ai_provider TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN ai_model TEXT NOT NULL DEFAULT '';

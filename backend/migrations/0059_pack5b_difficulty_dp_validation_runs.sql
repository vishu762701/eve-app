-- Migration 0059: Pack 5B Resolved Difficulty Engine, Auto-Inherited Exam DP,
-- Deterministic Generation Run Tokens & Validation Reports.
-- Additive & D1/SQLite safe; keeps exams.ai_difficulty and generated_tests rows backward-compatible.

ALTER TABLE generated_tests ADD COLUMN difficulty TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN difficulty_mode TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN generation_run_id TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN prompt_fingerprint TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN validation_status TEXT NOT NULL DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN validation_report_json TEXT NOT NULL DEFAULT '';

CREATE TABLE IF NOT EXISTS generation_run_tokens (
  run_id TEXT PRIMARY KEY,
  exam_id TEXT NOT NULL,
  difficulty_mode TEXT NOT NULL,
  resolved_difficulty TEXT NOT NULL,
  cycle_tag TEXT NOT NULL DEFAULT 'base',
  prompt_fingerprint TEXT NOT NULL DEFAULT '',
  sample_count INTEGER NOT NULL DEFAULT 0,
  window_days INTEGER NOT NULL DEFAULT 30,
  evidence_json TEXT NOT NULL DEFAULT '{}',
  created_at INTEGER NOT NULL,
  FOREIGN KEY (exam_id) REFERENCES exams(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_generation_run_tokens_exam_time
  ON generation_run_tokens (exam_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_generated_tests_review_validation
  ON generated_tests (review_status, validation_status);

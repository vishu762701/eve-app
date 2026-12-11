-- Migration 0052: Topic Autopilot, Separate Run Markers, Per-Topic Difficulty, Adaptive & Reliability
-- 100% additive & safe for existing production D1 rows.

ALTER TABLE exams ADD COLUMN topic_auto_gen_enabled INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN topic_questions_per_test INTEGER NOT NULL DEFAULT 20;
ALTER TABLE exams ADD COLUMN topic_target_sets_per_topic INTEGER NOT NULL DEFAULT 3;
ALTER TABLE exams ADD COLUMN topic_daily_count INTEGER NOT NULL DEFAULT 1;
ALTER TABLE exams ADD COLUMN last_full_generated_date TEXT DEFAULT '';
ALTER TABLE exams ADD COLUMN last_topic_generated_date TEXT DEFAULT '';
ALTER TABLE exams ADD COLUMN last_manual_generated_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN topic_test_counter INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN consecutive_gen_failures INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN next_retry_after INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN topic_consecutive_gen_failures INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN topic_next_retry_after INTEGER NOT NULL DEFAULT 0;

ALTER TABLE exam_topics ADD COLUMN difficulty_override TEXT DEFAULT '';
ALTER TABLE exam_topics ADD COLUMN last_generated_at INTEGER NOT NULL DEFAULT 0;

ALTER TABLE generated_tests ADD COLUMN review_status TEXT DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN review_note TEXT DEFAULT '';
ALTER TABLE generated_tests ADD COLUMN time_limit_minutes INTEGER NOT NULL DEFAULT 0;

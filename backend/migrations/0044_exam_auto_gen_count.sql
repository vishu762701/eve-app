-- Add per-exam back-to-back scheduled test count (1..10, default 1).
ALTER TABLE exams ADD COLUMN auto_gen_count INTEGER NOT NULL DEFAULT 1;

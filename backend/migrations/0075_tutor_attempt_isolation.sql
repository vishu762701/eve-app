-- W2.2 Server-Authoritative Tutor Mode Competitive Isolation (Append-Only Migration)
-- 1. Durable session-level and attempt-level tutor assistance flags.
--    Existing rows default to 0 (no fabricated historical tutor classifications).
-- 2. Durable owner+test record for legacy sessionless tutor-check disclosures so a
--    subsequent /start cannot gain competitive credit from already-disclosed answers.
--    Standard session-bound Tutor Mode does NOT write to this table, preserving clean
--    future competitive reattempts and free/bonus allowance semantics.
--    No new secondary indexes are added; existing PK and idx_attempts_user_exam suffice.

ALTER TABLE attempt_sessions ADD COLUMN tutor_assisted INTEGER NOT NULL DEFAULT 0;
ALTER TABLE attempt_sessions ADD COLUMN tutor_assisted_at INTEGER NOT NULL DEFAULT 0;

ALTER TABLE attempts ADD COLUMN tutor_assisted INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS tutor_assistance_records (
  user_id TEXT NOT NULL,
  exam_key TEXT NOT NULL,
  first_assisted_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, exam_key)
);

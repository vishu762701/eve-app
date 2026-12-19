-- Pack 7B: Reported Questions issue-cycle grouping, partial unique pending index & D1 push outbox
-- Additive & idempotent on fresh and existing production D1 databases.
-- Note: Reuses existing `student_notifications` table created in 0057_pack4_students_360_bulk_presence.sql.

ALTER TABLE question_reports ADD COLUMN report_cycle_id INTEGER NOT NULL DEFAULT 1;
ALTER TABLE question_reports ADD COLUMN dismiss_reason TEXT NOT NULL DEFAULT '';
ALTER TABLE question_reports ADD COLUMN resolution_note TEXT NOT NULL DEFAULT '';
ALTER TABLE question_reports ADD COLUMN resolved_by TEXT NOT NULL DEFAULT '';
ALTER TABLE question_reports ADD COLUMN resolved_at INTEGER;

-- Deduplicate any pre-existing duplicate pending rows per (student_id, question_id),
-- keeping the earliest pending row (by timestamp ASC, id ASC) before creating the partial unique index.
UPDATE question_reports
SET status = 'dismissed',
    dismiss_reason = 'already_fixed',
    resolution_note = 'Merged duplicate pending report during migration 0065'
WHERE status = 'pending'
  AND id NOT IN (
    SELECT id FROM (
      SELECT id,
             ROW_NUMBER() OVER (PARTITION BY student_id, question_id ORDER BY timestamp ASC, id ASC) AS rn
      FROM question_reports
      WHERE status = 'pending'
    )
    WHERE rn = 1
  );

CREATE UNIQUE INDEX IF NOT EXISTS idx_question_reports_unique_pending
  ON question_reports(student_id, question_id)
  WHERE status = 'pending';

CREATE INDEX IF NOT EXISTS idx_question_reports_group_cover
  ON question_reports(status, report_type, question_id, report_cycle_id);

CREATE TABLE IF NOT EXISTS notification_push_outbox (
  id TEXT PRIMARY KEY,
  idempotency_key TEXT NOT NULL UNIQUE,
  student_notification_id TEXT,
  user_id TEXT NOT NULL,
  title TEXT NOT NULL,
  body TEXT NOT NULL,
  payload_json TEXT NOT NULL DEFAULT '{}',
  status TEXT NOT NULL DEFAULT 'pending',
  attempts INTEGER NOT NULL DEFAULT 0,
  next_retry_at INTEGER NOT NULL,
  last_error TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  sent_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_notification_push_outbox_pending
  ON notification_push_outbox(status, next_retry_at);

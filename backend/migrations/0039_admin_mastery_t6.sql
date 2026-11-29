-- Migration 0039: Admin Mastery T6 (Scheduled Broadcasts, Unified Moderation Inbox, Attempt Lock Resets)

ALTER TABLE notifications ADD COLUMN scheduled_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE notifications ADD COLUMN status TEXT NOT NULL DEFAULT 'sent';
ALTER TABLE notifications ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_notifications_status_sched ON notifications (status, scheduled_at);

ALTER TABLE question_reports ADD COLUMN admin_reply TEXT NOT NULL DEFAULT '';
ALTER TABLE question_reports ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;

ALTER TABLE feedback_messages ADD COLUMN moderation_status TEXT NOT NULL DEFAULT 'new';
ALTER TABLE feedback_messages ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS attempt_lock_resets (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  exam_id TEXT NOT NULL DEFAULT '',
  reset_at INTEGER NOT NULL,
  reset_by TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_attempt_lock_resets_lookup ON attempt_lock_resets (user_id, exam_id, reset_at DESC);

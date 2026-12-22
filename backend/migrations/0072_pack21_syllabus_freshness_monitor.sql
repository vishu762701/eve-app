-- Pack 21 R3: Always-Latest Daily Freshness Monitoring & Pending Admin Approval Queue
-- Stores per-board round-robin cursor + seen listing URLs and pending official syllabus
-- updates awaiting explicit admin approval (never silently overwriting live exams).

CREATE TABLE IF NOT EXISTS syllabus_freshness_state (
  board_id TEXT PRIMARY KEY,
  last_checked_at INTEGER NOT NULL DEFAULT 0,
  last_status TEXT NOT NULL DEFAULT '',
  last_links_json TEXT NOT NULL DEFAULT '[]',
  last_error TEXT NOT NULL DEFAULT '',
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS syllabus_pending_updates (
  id TEXT PRIMARY KEY,
  board_id TEXT NOT NULL,
  board_name TEXT NOT NULL DEFAULT '',
  source_url TEXT NOT NULL UNIQUE,
  file_name TEXT NOT NULL DEFAULT '',
  sha256 TEXT NOT NULL,
  storage_ref TEXT NOT NULL DEFAULT '',
  detected_exam_name TEXT NOT NULL DEFAULT '',
  detected_subject TEXT NOT NULL DEFAULT '',
  detected_paper TEXT NOT NULL DEFAULT '',
  detected_department TEXT NOT NULL DEFAULT '',
  official_year INTEGER,
  edition_label TEXT NOT NULL DEFAULT '',
  doc_type TEXT NOT NULL DEFAULT '',
  verify_json TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'dismissed')),
  matched_exam_id TEXT NOT NULL DEFAULT '',
  notified_at INTEGER,
  reviewed_at INTEGER,
  reviewed_by TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_syllabus_pending_updates_status_created
  ON syllabus_pending_updates(status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_syllabus_pending_updates_board_status
  ON syllabus_pending_updates(board_id, status, created_at DESC);

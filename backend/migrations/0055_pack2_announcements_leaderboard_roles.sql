-- Migration 0055: Pack 2 Hardening (Canonical Announcements/Polls, Audience Targeting, Pin Expiry, Leaderboard Snapshots & Opaque IDs, DB-backed Admin Owner/Expiry/Suspension)
-- 100% additive & idempotent for D1 and SQLite.

-- 1. Announcements & Polls canonical room bridge + audience targeting + silent delivery + pin expiry
ALTER TABLE notifications ADD COLUMN is_silent INTEGER NOT NULL DEFAULT 0;
ALTER TABLE notifications ADD COLUMN pinned_until INTEGER NOT NULL DEFAULT 0;
ALTER TABLE notifications ADD COLUMN room_msg_id INTEGER NOT NULL DEFAULT 0;
ALTER TABLE notifications ADD COLUMN target_exam_id TEXT NOT NULL DEFAULT '';

ALTER TABLE polls ADD COLUMN room_msg_id INTEGER NOT NULL DEFAULT 0;
ALTER TABLE polls ADD COLUMN target_category TEXT NOT NULL DEFAULT 'All Users';
ALTER TABLE polls ADD COLUMN target_exam_id TEXT NOT NULL DEFAULT '';
ALTER TABLE polls ADD COLUMN is_silent INTEGER NOT NULL DEFAULT 0;

ALTER TABLE eve_rooms ADD COLUMN pinned_until INTEGER NOT NULL DEFAULT 0;

ALTER TABLE eve_room_messages ADD COLUMN target_category TEXT NOT NULL DEFAULT 'All Users';
ALTER TABLE eve_room_messages ADD COLUMN target_exam_id TEXT NOT NULL DEFAULT '';
ALTER TABLE eve_room_messages ADD COLUMN legacy_broadcast_id TEXT NOT NULL DEFAULT '';
ALTER TABLE eve_room_messages ADD COLUMN legacy_poll_id TEXT NOT NULL DEFAULT '';

CREATE INDEX IF NOT EXISTS idx_eve_room_msgs_poll ON eve_room_messages (legacy_poll_id) WHERE legacy_poll_id != '';
CREATE INDEX IF NOT EXISTS idx_eve_room_msgs_broadcast ON eve_room_messages (legacy_broadcast_id) WHERE legacy_broadcast_id != '';
CREATE INDEX IF NOT EXISTS idx_eve_room_msgs_audience ON eve_room_messages (room_id, status, target_category, target_exam_id);
CREATE INDEX IF NOT EXISTS idx_polls_room_msg ON polls (room_msg_id);
CREATE INDEX IF NOT EXISTS idx_notifications_room_msg ON notifications (room_msg_id);

-- Backfill existing polls into canonical 'announcements' room (idempotent)
INSERT INTO eve_room_messages (
  room_id, sender_uid, sender_name, text, entities_json, reply_to_msg_id,
  media_type, media_url, media_meta_json, poll_json,
  grouped_id, thread_top_msg_id, views_count, is_silent, scheduled_at, status, edited_at, created_at,
  target_category, target_exam_id, legacy_poll_id
)
SELECT
  'announcements',
  COALESCE(NULLIF(trim(p.created_by), ''), 'admin'),
  'Announcements',
  '',
  '[]',
  0,
  'poll',
  '',
  '{}',
  json_object(
    'question', p.question,
    'options', json(p.options_json),
    'isQuiz', CASE WHEN COALESCE(p.is_quiz, 1) != 0 THEN json('true') ELSE json('false') END,
    'anonymous', json('true'),
    'multipleChoice', json('false'),
    'closed', CASE WHEN COALESCE(p.active, 1) = 0 THEN json('true') ELSE json('false') END,
    'correctOptionIndex', COALESCE(p.correct_option_index, -1),
    'explanation', COALESCE(p.explanation, ''),
    'pollId', p.id
  ),
  0, 0, 0, COALESCE(p.is_silent, 0), 0, 'sent', 0, COALESCE(p.created_at, 0),
  COALESCE(NULLIF(p.target_category, ''), 'All Users'),
  COALESCE(p.target_exam_id, ''),
  p.id
FROM polls p
WHERE EXISTS (SELECT 1 FROM eve_rooms WHERE id = 'announcements')
  AND json_valid(p.options_json)
  AND NOT EXISTS (
    SELECT 1 FROM eve_room_messages m
    WHERE m.room_id = 'announcements' AND m.legacy_poll_id = p.id
  );

UPDATE polls
SET room_msg_id = COALESCE((
  SELECT m.id FROM eve_room_messages m
  WHERE m.room_id = 'announcements' AND m.legacy_poll_id = polls.id
  ORDER BY m.id DESC LIMIT 1
), 0)
WHERE COALESCE(room_msg_id, 0) = 0;

INSERT OR IGNORE INTO eve_room_poll_votes (room_id, msg_id, user_id, option_index, created_at)
SELECT
  'announcements',
  p.room_msg_id,
  pv.user_id,
  pv.option_index,
  COALESCE(pv.voted_at, 0)
FROM poll_votes pv
JOIN polls p ON p.id = pv.poll_id
WHERE p.room_msg_id > 0;

-- Backfill existing broadcast notifications into canonical 'announcements' room (idempotent)
INSERT INTO eve_room_messages (
  room_id, sender_uid, sender_name, text, entities_json, reply_to_msg_id,
  media_type, media_url, media_meta_json, poll_json,
  grouped_id, thread_top_msg_id, views_count, is_silent, scheduled_at, status, edited_at, created_at,
  target_category, target_exam_id, legacy_broadcast_id
)
SELECT
  'announcements',
  COALESCE(NULLIF(trim(n.sent_by), ''), 'admin'),
  'Announcements',
  CASE
    WHEN COALESCE(trim(n.title), '') != '' AND COALESCE(trim(n.message), '') != '' THEN trim(n.title) || char(10) || char(10) || trim(n.message)
    ELSE COALESCE(NULLIF(trim(n.title), ''), trim(n.message), '')
  END,
  '[]',
  0,
  CASE
    WHEN COALESCE(n.image_url, '') != '' THEN 'photo'
    WHEN COALESCE(n.sticker_doc_id, '') != '' THEN 'sticker'
    ELSE ''
  END,
  COALESCE(n.image_url, ''),
  CASE
    WHEN COALESCE(n.sticker_doc_id, '') != '' THEN json_object(
      'stickerDocId', n.sticker_doc_id,
      'stickerAccessHash', COALESCE(n.sticker_access_hash, ''),
      'stickerDcId', COALESCE(n.sticker_dc_id, 0),
      'stickerEmoji', COALESCE(n.sticker_emoji, ''),
      'stickerSetId', COALESCE(n.sticker_set_id, ''),
      'stickerSetAccessHash', COALESCE(n.sticker_set_access_hash, ''),
      'stickerMimeType', COALESCE(n.sticker_mime_type, ''),
      'mediaKey', COALESCE(n.media_key, '')
    )
    WHEN COALESCE(n.media_key, '') != '' THEN json_object('mediaKey', n.media_key)
    ELSE '{}'
  END,
  '',
  0, 0, 0, COALESCE(n.is_silent, 0), COALESCE(n.scheduled_at, 0),
  CASE WHEN COALESCE(n.status, 'sent') IN ('sent', 'scheduled') THEN COALESCE(n.status, 'sent') ELSE 'sent' END,
  0,
  COALESCE(n.sent_at, 0),
  COALESCE(NULLIF(n.target_category, ''), 'All Users'),
  COALESCE(n.target_exam_id, ''),
  n.id
FROM notifications n
WHERE EXISTS (SELECT 1 FROM eve_rooms WHERE id = 'announcements')
  AND COALESCE(n.status, 'sent') IN ('sent', 'scheduled')
  AND NOT EXISTS (
    SELECT 1 FROM eve_room_messages m
    WHERE m.room_id = 'announcements'
      AND (
        m.legacy_broadcast_id = n.id
        OR (m.created_at = n.sent_at AND COALESCE(m.legacy_poll_id, '') = '')
      )
  );

UPDATE notifications
SET room_msg_id = COALESCE((
  SELECT m.id FROM eve_room_messages m
  WHERE m.room_id = 'announcements'
    AND (m.legacy_broadcast_id = notifications.id OR (m.created_at = notifications.sent_at AND COALESCE(m.legacy_poll_id, '') = ''))
  ORDER BY m.id DESC LIMIT 1
), 0)
WHERE COALESCE(room_msg_id, 0) = 0;

-- 2. Leaderboard period snapshots & privacy-safe opaque IDs
CREATE TABLE IF NOT EXISTS leaderboard_rank_snapshots (
  scope_key TEXT NOT NULL,
  period TEXT NOT NULL,
  snapshot_day TEXT NOT NULL,
  user_id TEXT NOT NULL,
  rank INTEGER NOT NULL,
  score REAL NOT NULL,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (scope_key, period, snapshot_day, user_id)
);
CREATE INDEX IF NOT EXISTS idx_lb_snapshots_lookup ON leaderboard_rank_snapshots (scope_key, period, snapshot_day, rank);

CREATE TABLE IF NOT EXISTS leaderboard_public_ids (
  public_id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL UNIQUE,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_lb_public_uid ON leaderboard_public_ids (user_id);

-- 3. Admin DB-backed owner flag, access expiry, and suspension
ALTER TABLE admins ADD COLUMN is_owner INTEGER NOT NULL DEFAULT 0;
ALTER TABLE admins ADD COLUMN expires_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE admins ADD COLUMN is_suspended INTEGER NOT NULL DEFAULT 0;

UPDATE admins
SET is_owner = 1
WHERE LOWER(TRIM(email)) IN (
  'pronlike9@gmail.com',
  'own.keni@gmail.com',
  'anyqueairdrop@gmail.com',
  'ghatisarkar56@gmail.com'
);

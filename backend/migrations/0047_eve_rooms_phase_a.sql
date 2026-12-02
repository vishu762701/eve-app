-- Migration 0047: EVE Rooms Phase A (Channels, Messages, Reactions, Polls, Read State & Delta Events)

CREATE TABLE IF NOT EXISTS eve_rooms (
  id TEXT PRIMARY KEY,
  slug TEXT UNIQUE NOT NULL,
  room_type TEXT NOT NULL DEFAULT 'channel',
  title TEXT NOT NULL,
  description TEXT DEFAULT '',
  avatar_url TEXT DEFAULT '',
  avatar_emoji TEXT DEFAULT '',
  pinned_msg_id INTEGER DEFAULT 0,
  settings_json TEXT DEFAULT '{}',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS eve_room_messages (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  room_id TEXT NOT NULL,
  sender_uid TEXT NOT NULL,
  sender_name TEXT NOT NULL,
  text TEXT DEFAULT '',
  entities_json TEXT DEFAULT '[]',
  reply_to_msg_id INTEGER DEFAULT 0,
  media_type TEXT DEFAULT '',
  media_url TEXT DEFAULT '',
  media_meta_json TEXT DEFAULT '{}',
  poll_json TEXT DEFAULT '',
  views_count INTEGER NOT NULL DEFAULT 0,
  is_silent INTEGER NOT NULL DEFAULT 0,
  scheduled_at INTEGER DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'sent',
  edited_at INTEGER DEFAULT 0,
  created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS eve_room_reactions (
  room_id TEXT NOT NULL,
  msg_id INTEGER NOT NULL,
  user_id TEXT NOT NULL,
  emoji TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (room_id, msg_id, user_id, emoji)
);

CREATE TABLE IF NOT EXISTS eve_room_poll_votes (
  room_id TEXT NOT NULL,
  msg_id INTEGER NOT NULL,
  user_id TEXT NOT NULL,
  option_index INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (room_id, msg_id, user_id)
);

CREATE TABLE IF NOT EXISTS eve_room_read_state (
  room_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  last_read_msg_id INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
);

CREATE TABLE IF NOT EXISTS eve_room_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  room_id TEXT NOT NULL,
  event_type TEXT NOT NULL,
  msg_id INTEGER NOT NULL DEFAULT 0,
  payload_json TEXT DEFAULT '{}',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_eve_room_messages_room_status_id
  ON eve_room_messages (room_id, status, id DESC);

CREATE INDEX IF NOT EXISTS idx_eve_room_messages_scheduled
  ON eve_room_messages (status, scheduled_at);

CREATE INDEX IF NOT EXISTS idx_eve_room_reactions_room_msg
  ON eve_room_reactions (room_id, msg_id);

CREATE INDEX IF NOT EXISTS idx_eve_room_poll_votes_room_msg
  ON eve_room_poll_votes (room_id, msg_id);

CREATE INDEX IF NOT EXISTS idx_eve_room_events_room_id
  ON eve_room_events (room_id, id ASC);

CREATE INDEX IF NOT EXISTS idx_eve_room_events_room_ts
  ON eve_room_events (room_id, created_at ASC, id ASC);

INSERT OR IGNORE INTO eve_rooms (
  id,
  slug,
  room_type,
  title,
  description,
  avatar_url,
  avatar_emoji,
  pinned_msg_id,
  settings_json,
  created_at,
  updated_at
) VALUES (
  'announcements',
  'announcements',
  'channel',
  'Announcements',
  'Official Eve updates, exam alerts, and polls',
  '',
  '',
  0,
  '{}',
  CAST(strftime('%s', 'now') AS INTEGER) * 1000,
  CAST(strftime('%s', 'now') AS INTEGER) * 1000
);

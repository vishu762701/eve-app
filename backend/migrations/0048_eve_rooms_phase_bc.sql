-- Migration 0048: EVE Rooms Phase B & C (Groups, Roles, Slow Mode, Mute, Invites, Admin Log, Comments, Albums)

ALTER TABLE eve_rooms ADD COLUMN slow_mode_seconds INTEGER NOT NULL DEFAULT 0;
ALTER TABLE eve_rooms ADD COLUMN default_permissions_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE eve_rooms ADD COLUMN comments_enabled INTEGER NOT NULL DEFAULT 0;
ALTER TABLE eve_rooms ADD COLUMN linked_discussion_room_id TEXT NOT NULL DEFAULT '';

ALTER TABLE eve_room_messages ADD COLUMN grouped_id INTEGER NOT NULL DEFAULT 0;
ALTER TABLE eve_room_messages ADD COLUMN thread_top_msg_id INTEGER NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_eve_room_messages_thread
  ON eve_room_messages(room_id, thread_top_msg_id, status, id DESC);

CREATE TABLE IF NOT EXISTS eve_room_members (
  room_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  display_name TEXT NOT NULL DEFAULT '',
  role TEXT NOT NULL DEFAULT 'member', -- creator | admin | member | restricted | banned
  permissions_json TEXT NOT NULL DEFAULT '{}',
  muted_until INTEGER NOT NULL DEFAULT 0,
  last_sent_at INTEGER NOT NULL DEFAULT 0,
  joined_at INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_eve_room_members_user
  ON eve_room_members(user_id, room_id);

CREATE TABLE IF NOT EXISTS eve_room_invites (
  code TEXT PRIMARY KEY,
  room_id TEXT NOT NULL,
  created_by_uid TEXT NOT NULL,
  title TEXT NOT NULL DEFAULT '',
  expires_at INTEGER NOT NULL DEFAULT 0,
  usage_limit INTEGER NOT NULL DEFAULT 0,
  usage_count INTEGER NOT NULL DEFAULT 0,
  revoked INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_eve_room_invites_room
  ON eve_room_invites(room_id, created_at DESC);

CREATE TABLE IF NOT EXISTS eve_room_admin_log (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  room_id TEXT NOT NULL,
  actor_uid TEXT NOT NULL,
  actor_name TEXT NOT NULL DEFAULT '',
  action TEXT NOT NULL,
  target_user_id TEXT NOT NULL DEFAULT '',
  target_msg_id INTEGER NOT NULL DEFAULT 0,
  details_json TEXT NOT NULL DEFAULT '{}',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_eve_room_admin_log_room
  ON eve_room_admin_log(room_id, id DESC);

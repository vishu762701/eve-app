-- Migration 0050: Per-user notification mute state for EVE Rooms (does not restrict room access)

CREATE TABLE IF NOT EXISTS eve_room_notification_mutes (
  room_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  muted INTEGER NOT NULL DEFAULT 0,
  muted_until INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_eve_room_notification_mutes_room
  ON eve_room_notification_mutes(room_id, muted);

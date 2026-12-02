-- Add broadcast pinning column and per-user emoji reactions table for Announcements.
ALTER TABLE notifications ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS broadcast_reactions (
  broadcast_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  emoji TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (broadcast_id, user_id),
  FOREIGN KEY (broadcast_id) REFERENCES notifications(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_broadcast_reactions_broadcast
  ON broadcast_reactions(broadcast_id);

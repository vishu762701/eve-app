-- Migration 0042: Additive image/photo attachment columns for notifications (EVE Announcements).
-- Defensive PRAGMA table_info checks keep pre-0042 databases safe until migrated.
ALTER TABLE notifications ADD COLUMN image_url TEXT NOT NULL DEFAULT '';
ALTER TABLE notifications ADD COLUMN media_key TEXT NOT NULL DEFAULT '';

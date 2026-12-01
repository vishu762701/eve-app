-- Persist Telegram sticker set & mime metadata on broadcast notifications so student devices can resolve non-installed sticker packs reliably.
ALTER TABLE notifications ADD COLUMN sticker_set_id TEXT NOT NULL DEFAULT '';
ALTER TABLE notifications ADD COLUMN sticker_set_access_hash TEXT NOT NULL DEFAULT '';
ALTER TABLE notifications ADD COLUMN sticker_mime_type TEXT NOT NULL DEFAULT '';

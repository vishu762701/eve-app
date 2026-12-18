-- Migration 0056: Pack 3 Banners, Promotions & Festival Wishes Engine
-- Additive & D1/SQLite safe; preserves all existing home_banners rows with safe defaults.

ALTER TABLE home_banners ADD COLUMN placement TEXT NOT NULL DEFAULT 'home';
ALTER TABLE home_banners ADD COLUMN target_exam_id TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN content_kind TEXT NOT NULL DEFAULT 'media';
ALTER TABLE home_banners ADD COLUMN size_preset TEXT NOT NULL DEFAULT 'standard_28_1';
ALTER TABLE home_banners ADD COLUMN custom_height_dp INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN link_display_mode TEXT NOT NULL DEFAULT 'hidden';
ALTER TABLE home_banners ADD COLUMN action_type TEXT NOT NULL DEFAULT 'none';
ALTER TABLE home_banners ADD COLUMN action_target TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN sticker_descriptor TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN wish_title TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN wish_subtitle TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN wish_bg_colors TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN hide_close_button INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN auto_dismiss_seconds INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN target_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN timezone TEXT NOT NULL DEFAULT 'Asia/Kolkata';
ALTER TABLE home_banners ADD COLUMN countdown_expired_mode TEXT NOT NULL DEFAULT 'hide';
ALTER TABLE home_banners ADD COLUMN countdown_expired_text TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN max_impressions_per_device INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN frequency_window TEXT NOT NULL DEFAULT 'lifetime';
ALTER TABLE home_banners ADD COLUMN cap_version INTEGER NOT NULL DEFAULT 1;
ALTER TABLE home_banners ADD COLUMN starts_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN ends_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN status TEXT NOT NULL DEFAULT 'active';
ALTER TABLE home_banners ADD COLUMN poster_url TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN poster_storage_path TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN fallback_media_url TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN content_description TEXT NOT NULL DEFAULT '';
ALTER TABLE home_banners ADD COLUMN deleted_at INTEGER DEFAULT NULL;
ALTER TABLE home_banners ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE home_banners ADD COLUMN target_tier TEXT NOT NULL DEFAULT 'all';

-- Backfill legacy rows deterministically (idempotent)
UPDATE home_banners
SET
  status = CASE WHEN COALESCE(active, 1) = 1 THEN 'active' ELSE 'paused' END,
  action_type = CASE WHEN COALESCE(TRIM(link_url), '') != '' THEN 'url' ELSE 'none' END,
  action_target = COALESCE(TRIM(link_url), ''),
  link_display_mode = CASE WHEN COALESCE(TRIM(link_label), '') != '' THEN 'custom_name' ELSE 'hidden' END,
  updated_at = CASE WHEN COALESCE(updated_at, 0) = 0 THEN COALESCE(uploaded_at, 0) ELSE updated_at END
WHERE status = 'active' AND action_type = 'none' AND link_display_mode = 'hidden' AND updated_at = 0;

CREATE INDEX IF NOT EXISTS idx_home_banners_placement_order
  ON home_banners (deleted_at, placement, status, order_index ASC);
CREATE INDEX IF NOT EXISTS idx_home_banners_exam
  ON home_banners (target_exam_id) WHERE target_exam_id != '';

-- Separate D1-safe daily analytics table (never write per-event counters to home_banners)
CREATE TABLE IF NOT EXISTS banner_stats (
  banner_id TEXT NOT NULL,
  stat_date_ist TEXT NOT NULL,
  impressions INTEGER NOT NULL DEFAULT 0,
  clicks INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (banner_id, stat_date_ist)
);

CREATE INDEX IF NOT EXISTS idx_banner_stats_date ON banner_stats (stat_date_ist);

-- Idempotent batch tracking table so retried client session flushes never double-count
CREATE TABLE IF NOT EXISTS banner_stat_batches (
  batch_id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  received_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_banner_stat_batches_received ON banner_stat_batches (received_at);

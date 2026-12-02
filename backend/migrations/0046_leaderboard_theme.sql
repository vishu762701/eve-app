-- Migration 0046: Add per-exam leaderboard_theme JSON column for custom animated podium icons
ALTER TABLE exams ADD COLUMN leaderboard_theme TEXT NOT NULL DEFAULT '';

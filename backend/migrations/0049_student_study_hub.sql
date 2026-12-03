-- Mission 6: Student Study Hub (bookmark personal notes & daily study goals)

ALTER TABLE bookmarks ADD COLUMN personal_note TEXT DEFAULT '';
ALTER TABLE bookmarks ADD COLUMN note_updated_at INTEGER DEFAULT 0;

CREATE TABLE IF NOT EXISTS student_study_goals (
  user_id TEXT PRIMARY KEY,
  daily_question_goal INTEGER NOT NULL DEFAULT 20,
  updated_at INTEGER NOT NULL
);

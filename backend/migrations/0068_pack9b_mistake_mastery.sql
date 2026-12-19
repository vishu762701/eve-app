-- Pack 9B: Student mistake mastery tracking for Mistake Notebook & Practice Drill
CREATE TABLE IF NOT EXISTS student_mistake_mastery (
  user_id TEXT NOT NULL,
  question_id TEXT NOT NULL,
  mastered_at INTEGER NOT NULL,
  source TEXT NOT NULL DEFAULT 'drill',
  PRIMARY KEY (user_id, question_id)
);

CREATE INDEX IF NOT EXISTS idx_student_mistake_mastery_user_time
  ON student_mistake_mastery (user_id, mastered_at DESC);

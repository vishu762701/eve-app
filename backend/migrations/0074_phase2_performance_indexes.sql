-- Phase 2 Scale & Performance Indexes (Append-Only Migration)
-- Evidence-backed covering and ordering indexes verified via EXPLAIN QUERY PLAN.
-- Preserves all existing tables, data, constraints, and migrations 0001..0073.

-- 1. Owner-scoped active sessions (eliminates SCAN attempt_sessions in /api/sync & maintenance)
CREATE INDEX IF NOT EXISTS idx_attempt_sessions_user_status
  ON attempt_sessions (user_id, status);

-- 2. Deterministic bounded user attempt history pagination (eliminates TEMP B-TREE on id DESC)
CREATE INDEX IF NOT EXISTS idx_attempts_user_time_id
  ON attempts (user_id, timestamp DESC, id DESC);

-- 3. Covering index for peer percentile & exam score distribution (no table lookup per peer row)
CREATE INDEX IF NOT EXISTS idx_attempts_exam_counted_score
  ON attempts (exam_id, counted, score);

-- 4. Windowed exam leaderboard (weekly/monthly) & overall windowed leaderboard
CREATE INDEX IF NOT EXISTS idx_attempts_exam_counted_ts
  ON attempts (exam_id, counted, timestamp DESC);

CREATE INDEX IF NOT EXISTS idx_attempts_counted_ts
  ON attempts (counted, timestamp DESC);

-- 5. Ordered attempt answer reads (eliminates TEMP B-TREE on question_number ASC)
CREATE INDEX IF NOT EXISTS idx_attempt_answers_attempt_qnum
  ON attempt_answers (attempt_id, question_number ASC);

-- 6. Exam leaderboard exact tie-break ordering & owner lookup (eliminates TEMP B-TREE sort)
CREATE INDEX IF NOT EXISTS idx_leaderboard_exam_rank
  ON leaderboard (exam_id, score DESC, time_taken_seconds ASC, timestamp ASC);

CREATE INDEX IF NOT EXISTS idx_leaderboard_exam_user
  ON leaderboard (exam_id, user_id);

-- 7. Overall leaderboard exact tie-break ordering (eliminates SCAN + TEMP B-TREE sort)
CREATE INDEX IF NOT EXISTS idx_overall_lb_rank
  ON overall_leaderboard (score DESC, accuracy DESC, timestamp ASC);

-- 8. Bounded rate-limit expiry cleanup (eliminates SCAN rate_limits every 5 minutes)
CREATE INDEX IF NOT EXISTS idx_rate_limits_reset_at
  ON rate_limits (reset_at);

-- 9. Student generated-test catalog listing ordered by generated_at ASC
CREATE INDEX IF NOT EXISTS idx_generated_tests_status_gen
  ON generated_tests (status, generated_at ASC);

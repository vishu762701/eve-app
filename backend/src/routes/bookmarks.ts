// ============================================================================
// Bookmarked Questions Routes
// ============================================================================

import { Hono } from "hono";
import { loadExplanationEntitlementChecker } from "../services/attemptAuthorization";
import { AuthUser, Env } from "../types";
import { getReadDb } from "../util/d1Session";

export const bookmarkRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

// GET /api/bookmarks/ids - Get all bookmarked question IDs
bookmarkRoutes.get("/ids", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = c.env.DB;

  const { results } = await db
    .prepare("SELECT question_id, id FROM bookmarks WHERE user_id = ?")
    .bind(user.uid)
    .all<{ question_id: string; id: string }>();

  const list = (results || []).map((r) => r.question_id || r.id);
  return c.json({ success: true, data: list });
});

export async function fetchBookmarksPayload(
  db: D1Database,
  userId: string,
  options?: { isAdmin?: boolean }
) {
  const { results } = await db
    .prepare(
      `WITH ranked_submitted AS (
         SELECT
           aa.question_id,
           a.exam_id,
           aa.correct,
           aa.explanation,
           aa.explanation_hi,
           ROW_NUMBER() OVER (
             PARTITION BY aa.question_id, a.exam_id
             ORDER BY a.timestamp DESC, aa.id DESC
           ) AS rn
         FROM attempt_answers aa
         JOIN attempts a ON aa.attempt_id = a.id
         WHERE a.user_id = ?
       )
       SELECT b.*,
              rs.correct AS submitted_correct,
              rs.explanation AS submitted_explanation,
              rs.explanation_hi AS submitted_explanation_hi
       FROM bookmarks b
       LEFT JOIN ranked_submitted rs
         ON rs.rn = 1
        AND rs.question_id = b.question_id
        AND (
          b.exam_id = ''
          OR rs.exam_id = b.exam_id
          OR substr(rs.exam_id, 1, length(b.exam_id) + 2) = b.exam_id || '__'
        )
       WHERE b.user_id = ?
       ORDER BY b.bookmarked_at DESC`
    )
    .bind(userId, userId)
    .all<any>();

  const rows = results || [];
  const dedupedRows: any[] = [];
  const seenBookmarkIds = new Set<string>();
  for (const r of rows) {
    const key = String(r.id || r.question_id || "");
    if (key && seenBookmarkIds.has(key)) continue;
    if (key) seenBookmarkIds.add(key);
    dedupedRows.push(r);
  }

  const examIds = Array.from(
    new Set(dedupedRows.map((r) => String(r.exam_id || "").trim()).filter(Boolean))
  );
  const entChecker = await loadExplanationEntitlementChecker(db, userId, {
    isAdmin: options?.isAdmin,
    examIds,
  });

  return dedupedRows.map((r) => {
    const hasSubmitted = Boolean(r.submitted_correct);
    const examId = String(r.exam_id || "").trim();
    const explanationsLocked =
      hasSubmitted && entChecker.lockEnabled && entChecker.isLockedForExam(examId);
    return {
      questionId: r.question_id || r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      questionNumber: r.question_number,
      questionText: r.question_text,
      questionTextHi: r.question_text_hi || "",
      optionA: r.option_a,
      optionB: r.option_b,
      optionC: r.option_c,
      optionD: r.option_d,
      optionAHi: r.option_a_hi || "",
      optionBHi: r.option_b_hi || "",
      optionCHi: r.option_c_hi || "",
      optionDHi: r.option_d_hi || "",
      correctAnswer: hasSubmitted ? String(r.submitted_correct || "") : "",
      explanation: !hasSubmitted || explanationsLocked ? "" : String(r.submitted_explanation || ""),
      explanationHi: !hasSubmitted || explanationsLocked ? "" : String(r.submitted_explanation_hi || ""),
      ...(explanationsLocked ? { explanationsLocked: true } : {}),
      topic: r.topic || "",
      isPyq: Boolean(r.is_pyq),
      pyqYear: r.pyq_year || 0,
      pyqPaper: r.pyq_paper || "",
      bookmarkedAt: r.bookmarked_at,
      personalNote: String(r.personal_note || ""),
      noteUpdatedAt: Number(r.note_updated_at || 0),
    };
  });
}

// GET /api/bookmarks - Get full bookmarked question details
// Only return correct answers for questions the user has already submitted under the same exam,
// and strictly enforce premium explanation gating.
bookmarkRoutes.get("/", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const list = await fetchBookmarksPayload(db, user.uid, { isAdmin: user.isAdmin });
  return c.json({ success: true, data: list });
});

// PUT /api/bookmarks/:questionId/note - Save/update student personal note (max 500 chars)
bookmarkRoutes.put("/:questionId/note", async (c) => {
  const user = c.get("user");
  const questionId = decodeURIComponent(String(c.req.param("questionId") || "")).trim();
  if (!questionId) {
    return c.json({ success: false, error: "questionId is required" }, 400);
  }

  const body = await c.req.json().catch(() => ({}));
  const rawNote = body.personalNote !== undefined ? body.personalNote : body.note;
  const personalNote = String(rawNote ?? "").trim();
  if (personalNote.length > 500) {
    return c.json({ success: false, error: "Personal note must be 500 characters or less" }, 400);
  }

  const db = c.env.DB;
  const compositeId = `${user.uid}_${questionId}`;
  const existing = await db
    .prepare("SELECT id, question_id FROM bookmarks WHERE (id = ? OR id = ? OR question_id = ?) AND user_id = ? LIMIT 1")
    .bind(compositeId, questionId, questionId, user.uid)
    .first<{ id: string; question_id: string }>();

  if (!existing) {
    return c.json({ success: false, error: "Bookmark not found" }, 404);
  }

  const now = Date.now();
  await db
    .prepare("UPDATE bookmarks SET personal_note = ?, note_updated_at = ? WHERE id = ? AND user_id = ?")
    .bind(personalNote, now, existing.id, user.uid)
    .run();

  return c.json({
    success: true,
    data: {
      questionId: existing.question_id || questionId,
      personalNote,
      noteUpdatedAt: now,
    },
  });
});

// POST /api/bookmarks - Add bookmark
bookmarkRoutes.post("/", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const db = c.env.DB;

  const questionId = String(body.questionId || "").trim();
  if (!questionId) {
    return c.json({ success: false, error: "questionId is required" }, 400);
  }

  const now = Date.now();
  const bookmarkId = `${user.uid}_${questionId}`;

  // Store empty string for correct_answer, explanation, and explanation_hi to avoid leaks
  await db
    .prepare(
      `INSERT INTO bookmarks (
        id, user_id, question_id, exam_id, exam_name, question_number,
        question_text, question_text_hi, option_a, option_b, option_c, option_d,
        option_a_hi, option_b_hi, option_c_hi, option_d_hi, correct_answer,
        explanation, explanation_hi, topic, is_pyq, pyq_year, pyq_paper, bookmarked_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(id) DO UPDATE SET
        bookmarked_at = excluded.bookmarked_at`
    )
    .bind(
      bookmarkId,
      user.uid,
      questionId,
      String(body.examId || ""),
      String(body.examName || ""),
      Number(body.questionNumber || 1),
      String(body.questionText || ""),
      String(body.questionTextHi || ""),
      String(body.optionA || ""),
      String(body.optionB || ""),
      String(body.optionC || ""),
      String(body.optionD || ""),
      String(body.optionAHi || ""),
      String(body.optionBHi || ""),
      String(body.optionCHi || ""),
      String(body.optionDHi || ""),
      "",
      "",
      "",
      String(body.topic || ""),
      body.isPyq ? 1 : 0,
      Number(body.pyqYear || 0),
      String(body.pyqPaper || ""),
      now
    )
    .run();

  return c.json({ success: true }, 201);
});

// DELETE /api/bookmarks/:id - Remove bookmark
bookmarkRoutes.delete("/:id", async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;
  const compositeId = `${user.uid}_${id}`;

  await db
    .prepare("DELETE FROM bookmarks WHERE (id = ? OR id = ? OR question_id = ?) AND user_id = ?")
    .bind(compositeId, id, id, user.uid)
    .run();
  return c.json({ success: true });
});

// POST /api/bookmarks/toggle - Toggle bookmark state
bookmarkRoutes.post("/toggle", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const questionId = String(body.questionId || "").trim();
  const db = c.env.DB;

  if (!questionId) {
    return c.json({ success: false, error: "questionId is required" }, 400);
  }

  const compositeId = `${user.uid}_${questionId}`;
  const existing = await db
    .prepare("SELECT 1 FROM bookmarks WHERE (id = ? OR id = ? OR question_id = ?) AND user_id = ?")
    .bind(compositeId, questionId, questionId, user.uid)
    .first();

  if (existing) {
    await db
      .prepare("DELETE FROM bookmarks WHERE (id = ? OR id = ? OR question_id = ?) AND user_id = ?")
      .bind(compositeId, questionId, questionId, user.uid)
      .run();
    return c.json({ success: true, data: { isBookmarked: false } });
  } else {
    const now = Date.now();
    await db
      .prepare(
        `INSERT INTO bookmarks (
          id, user_id, question_id, exam_id, exam_name, question_number,
          question_text, question_text_hi, option_a, option_b, option_c, option_d,
          option_a_hi, option_b_hi, option_c_hi, option_d_hi, correct_answer,
          explanation, explanation_hi, topic, is_pyq, pyq_year, pyq_paper, bookmarked_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET
          bookmarked_at = excluded.bookmarked_at`
      )
      .bind(
        compositeId,
        user.uid,
        questionId,
        String(body.examId || ""),
        String(body.examName || ""),
        Number(body.questionNumber || 1),
        String(body.questionText || ""),
        String(body.questionTextHi || ""),
        String(body.optionA || ""),
        String(body.optionB || ""),
        String(body.optionC || ""),
        String(body.optionD || ""),
        String(body.optionAHi || ""),
        String(body.optionBHi || ""),
        String(body.optionCHi || ""),
        String(body.optionDHi || ""),
        "",
        "",
        "",
        String(body.topic || ""),
        body.isPyq ? 1 : 0,
        Number(body.pyqYear || 0),
        String(body.pyqPaper || ""),
        now
      )
      .run();

    return c.json({ success: true, data: { isBookmarked: true } });
  }
});

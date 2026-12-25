// ============================================================================
// Question Bank Routes
// ============================================================================

import { parseAndValidateQuestions } from "../util/questionValidation";
import { Hono } from "hono";
import { requirePermission } from "../middleware/authMiddleware";
import { AuthUser, Env, GeneratedTestRow, QuestionRow } from "../types";
import { hideAnswers } from "../util/clientProtocol";
import { getAdminPermissions } from "../auth";
import { prepareAdminAuditLog } from "../util/auditLog";
import { isExamRowVisibleToStudents } from "../util/publishMode";
import { stripPreSubmitQuestionAnswers } from "../services/attemptAuthorization";
import { parseGeneratedQuestionId } from "./attempts";

export const questionRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

function mapQuestionRow(row: QuestionRow) {
  return {
    id: row.id,
    examId: row.exam_id,
    questionText: row.question_text,
    optionA: row.option_a,
    optionB: row.option_b,
    optionC: row.option_c,
    optionD: row.option_d,
    correctAnswer: row.correct_answer,
    explanation: row.explanation || "",
    topic: row.topic || "",
    isPyq: Boolean(row.is_pyq),
    pyqYear: row.pyq_year || 0,
    pyqPaper: row.pyq_paper || "",
    questionTextHi: row.question_text_hi || "",
    optionAHi: row.option_a_hi || "",
    optionBHi: row.option_b_hi || "",
    optionCHi: row.option_c_hi || "",
    optionDHi: row.option_d_hi || "",
    explanationHi: row.explanation_hi || "",
  };
}

// GET /api/questions/stats?ids=a,b,c (max 50 ids, auth required)
questionRoutes.get("/stats", async (c) => {
  const idsParam = c.req.query("ids") || "";
  const ids = idsParam
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);

  if (ids.length === 0) {
    return c.json({ success: true, data: {} });
  }

  const clampedIds = ids.slice(0, 50);
  const placeholders = clampedIds.map(() => "?").join(",");
  const db = c.env.DB;

  const { results: rows } = await db
    .prepare(
      `SELECT question_id,
              SUM(attempts) as attempts,
              SUM(correct) as correct,
              SUM(wrong) as wrong,
              SUM(unattempted) as unattempted,
              SUM(total_time_seconds) as total_time_seconds
       FROM admin_analytics_questions
       WHERE question_id IN (${placeholders})
       GROUP BY question_id`
    )
    .bind(...clampedIds)
    .all<{
      question_id: string;
      attempts: number;
      correct: number;
      wrong: number;
      unattempted: number;
      total_time_seconds: number;
    }>();

  const data: Record<
    string,
    { attempts: number; correct: number; wrong: number; unattempted: number; avgTimeSeconds: number }
  > = {};

  for (const id of clampedIds) {
    data[id] = { attempts: 0, correct: 0, wrong: 0, unattempted: 0, avgTimeSeconds: 0 };
  }

  for (const r of rows || []) {
    const attempts = r.attempts || 0;
    const avgTimeSeconds = attempts > 0 ? Math.round((r.total_time_seconds || 0) / attempts) : 0;
    data[r.question_id] = {
      attempts,
      correct: r.correct || 0,
      wrong: r.wrong || 0,
      unattempted: r.unattempted || 0,
      avgTimeSeconds,
    };
  }

  return c.json({ success: true, data });
});

// GET /api/exams/:examId/questions - Query questions with optional filters
questionRoutes.get("/exam/:examId", async (c) => {
  c.header("Cache-Control", "no-store");
  const examId = c.req.param("examId");
  const isPyqParam = c.req.query("isPyq");
  const topic = c.req.query("topic");
  const pyqYear = c.req.query("pyqYear");
  const pyqPaper = c.req.query("pyqPaper");

  const db = c.env.DB;
  // The Worker must enforce manage_questions even for authenticated admins.
  // Admin membership by itself does not grant access to answer keys.
  const user = c.get("user");
  const canReadAnswers = user?.isAdmin === true &&
    (await getAdminPermissions(db, user.email, c.env))?.rights.includes("manage_questions") === true;

  if (!canReadAnswers) {
    try {
      const examRow = await db
        .prepare("SELECT id, publish_mode, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ? LIMIT 1")
        .bind(examId)
        .first<any>();
      if (!examRow || Number(examRow.deleted_at || 0) > 0) {
        return c.json({ success: false, error: "Exam not found" }, 404);
      }
      if (!(await isExamRowVisibleToStudents(db, examRow))) {
        return c.json({ success: false, error: "Exam is not available" }, 403);
      }
    } catch (visErr: any) {
      if (!/no such column/i.test(String(visErr?.message || visErr || ""))) {
        return c.json({ success: false, error: "Unable to verify exam availability" }, 503);
      }
    }
  }

  let query = "SELECT * FROM questions WHERE exam_id = ?";
  const params: any[] = [examId];

  if (isPyqParam !== undefined) {
    const isPyq = isPyqParam === "true" || isPyqParam === "1" ? 1 : 0;
    query += " AND is_pyq = ?";
    params.push(isPyq);
  }

  if (topic) {
    query += " AND LOWER(topic) = LOWER(?)";
    params.push(topic.trim());
  }

  if (pyqYear) {
    query += " AND pyq_year = ?";
    params.push(parseInt(pyqYear, 10));
  }

  if (pyqPaper) {
    query += " AND LOWER(pyq_paper) = LOWER(?)";
    params.push(pyqPaper.trim());
  }

  const { results } = await db.prepare(query).bind(...params).all<QuestionRow>();
  const shouldHide = !canReadAnswers || hideAnswers(c);
  const flagCounts = new Map<string, number>();
  if (canReadAnswers) {
    try {
      const { results: flags } = await db
        .prepare("SELECT question_id, COUNT(*) as flag_count FROM question_reports WHERE exam_id = ? AND status = 'pending' GROUP BY question_id")
        .bind(examId)
        .all<{ question_id: string; flag_count: number }>();
      for (const f of flags || []) {
        if (f?.question_id) {
          flagCounts.set(f.question_id, Number(f.flag_count || 0));
        }
      }
    } catch {}
  }
  const list = (results || []).map((row) => {
    const q = mapQuestionRow(row);
    const flags = flagCounts.get(row.id) || 0;
    const enriched = canReadAnswers ? { ...q, isFlagged: flags > 0, flagCount: flags } : q;
    if (shouldHide) {
      return stripPreSubmitQuestionAnswers(enriched);
    }
    return enriched;
  });
  return c.json({ success: true, data: list });
});

// GET /api/questions/:id - Single question lookup (bank question OR generated test question '<testId>_<index>')
questionRoutes.get("/:id", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = c.env.DB;
  const perms = user?.isAdmin ? await getAdminPermissions(db, user.email, c.env) : null;
  const canInspectQuestion =
    perms?.isOwner === true ||
    perms?.rights.includes("manage_questions") === true ||
    perms?.rights.includes("moderate_feedback") === true;
  if (!canInspectQuestion) {
    return c.json({ success: false, error: "Forbidden: missing question inspection permission" }, 403);
  }

  const id = (c.req.param("id") || "").trim();
  if (!id) {
    return c.json({ success: false, error: "Question ID is required" }, 400);
  }

  const row = await db.prepare("SELECT * FROM questions WHERE id = ?").bind(id).first<QuestionRow>();
  if (row) {
    return c.json({
      success: true,
      data: {
        ...mapQuestionRow(row),
        sourceType: "bank",
      },
    });
  }

  const parsedGen = parseGeneratedQuestionId(id);
  if (parsedGen) {
    const test = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ?")
      .bind(parsedGen.testId)
      .first<GeneratedTestRow>();
    if (test && test.questions_json) {
      try {
        const parsedJson = JSON.parse(test.questions_json);
        const list = Array.isArray(parsedJson)
          ? parsedJson
          : Array.isArray(parsedJson?.questions)
          ? parsedJson.questions
          : [];
        const q = list[parsedGen.index];
        if (q && typeof q === "object") {
          return c.json({
            success: true,
            data: {
              id,
              examId: test.exam_id,
              generatedTestId: test.id,
              questionIndex: parsedGen.index,
              sourceType: "generated_test",
              questionText: String(q.question_text || q.questionText || ""),
              optionA: String(q.option_a || q.optionA || ""),
              optionB: String(q.option_b || q.optionB || ""),
              optionC: String(q.option_c || q.optionC || ""),
              optionD: String(q.option_d || q.optionD || ""),
              correctAnswer: String(q.correct_answer || q.correctAnswer || q.answer || "").trim().toUpperCase(),
              explanation: String(q.explanation || ""),
              topic: String(q.topic || ""),
              isPyq: false,
              pyqYear: 0,
              pyqPaper: "",
              questionTextHi: String(q.question_text_hi || q.questionTextHi || ""),
              optionAHi: String(q.option_a_hi || q.optionAHi || ""),
              optionBHi: String(q.option_b_hi || q.optionBHi || ""),
              optionCHi: String(q.option_c_hi || q.optionCHi || ""),
              optionDHi: String(q.option_d_hi || q.optionDHi || ""),
              explanationHi: String(q.explanation_hi || q.explanationHi || ""),
            },
          });
        }
      } catch {}
    }
  }

  return c.json({ success: false, error: "Question not found" }, 404);
});

// POST /api/questions - Add single question (Admin)
questionRoutes.post("/", requirePermission("manage_questions"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const examId = String(body.examId || "").trim();
  const questionText = String(body.questionText || "").trim();
  const optionA = String(body.optionA || "").trim();
  const optionB = String(body.optionB || "").trim();
  const optionC = String(body.optionC || "").trim();
  const optionD = String(body.optionD || "").trim();
  let correctAnswer: string;

  if (!examId || !questionText || !optionA || !optionB || !optionC || !optionD) {
    return c.json({ success: false, error: "Missing required question fields" }, 400);
  }

  try { const valid = parseAndValidateQuestions(JSON.stringify([body]))[0]; correctAnswer = valid.correctAnswer; Object.assign(body, valid); } catch { return c.json({ success: false, error: "Question fields, options or answer are invalid" }, 400); }
  const user = c.get("user");
  const id = crypto.randomUUID();
  const db = c.env.DB;

  const insertStmt = db
    .prepare(
      `INSERT INTO questions (
        id, exam_id, question_text, option_a, option_b, option_c, option_d,
        correct_answer, explanation, topic, is_pyq, pyq_year, pyq_paper,
        question_text_hi, option_a_hi, option_b_hi, option_c_hi, option_d_hi, explanation_hi
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      id,
      examId,
      questionText,
      optionA,
      optionB,
      optionC,
      optionD,
      correctAnswer,
      String(body.explanation || ""),
      String(body.topic || ""),
      body.isPyq ? 1 : 0,
      Number(body.pyqYear) || 0,
      String(body.pyqPaper || ""),
      String(body.questionTextHi || ""),
      String(body.optionAHi || ""),
      String(body.optionBHi || ""),
      String(body.optionCHi || ""),
      String(body.optionDHi || ""),
      String(body.explanationHi || "")
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_CREATED",
    description: `Added question '${id}' to exam '${examId}'`,
    targetType: "question",
    targetId: id,
    metadata: { examId, topic: String(body.topic || "") },
  });

  await db.batch([insertStmt, auditStmt]);

  return c.json({ success: true, data: { id } }, 201);
});

// POST /api/questions/batch - Batch add questions (Admin)
questionRoutes.post("/batch", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const questions: any[] = Array.isArray(body.questions) ? body.questions : [];

  if (questions.length === 0 || questions.length > 300) {
    return c.json({ success: false, error: "Provide between 1 and 300 questions" }, 400);
  }

  try { const valid = parseAndValidateQuestions(JSON.stringify(questions)); questions.forEach((q, i) => Object.assign(q, valid[i])); } catch { return c.json({ success: false, error: "Batch contains invalid or duplicate questions" }, 400); }
  if (questions.some((q) => !q.examId)) return c.json({ success: false, error: "Every question requires examId" }, 400);
  const db = c.env.DB;
  const records = questions.map((q) => ({
    ...q, id: q.id || crypto.randomUUID(), explanation: String(q.explanation || ""),
    topic: String(q.topic || ""), isPyq: q.isPyq ? 1 : 0, pyqYear: Number(q.pyqYear) || 0,
    pyqPaper: String(q.pyqPaper || ""), questionTextHi: String(q.questionTextHi || ""),
    optionAHi: String(q.optionAHi || ""), optionBHi: String(q.optionBHi || ""),
    optionCHi: String(q.optionCHi || ""), optionDHi: String(q.optionDHi || ""),
    explanationHi: String(q.explanationHi || ""),
  }));
  // A single set insert is atomic and avoids one D1 query per imported question.
  const insertStmt = db.prepare(`INSERT INTO questions (
    id, exam_id, question_text, option_a, option_b, option_c, option_d,
    correct_answer, explanation, topic, is_pyq, pyq_year, pyq_paper,
    question_text_hi, option_a_hi, option_b_hi, option_c_hi, option_d_hi, explanation_hi
  ) SELECT json_extract(value, '$.id'), json_extract(value, '$.examId'),
    json_extract(value, '$.questionText'), json_extract(value, '$.optionA'), json_extract(value, '$.optionB'),
    json_extract(value, '$.optionC'), json_extract(value, '$.optionD'), json_extract(value, '$.correctAnswer'),
    json_extract(value, '$.explanation'), json_extract(value, '$.topic'), json_extract(value, '$.isPyq'),
    json_extract(value, '$.pyqYear'), json_extract(value, '$.pyqPaper'), json_extract(value, '$.questionTextHi'),
    json_extract(value, '$.optionAHi'), json_extract(value, '$.optionBHi'), json_extract(value, '$.optionCHi'),
    json_extract(value, '$.optionDHi'), json_extract(value, '$.explanationHi') FROM json_each(?)`)
    .bind(JSON.stringify(records));

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_BATCH_CREATED",
    description: `Batch imported ${questions.length} questions`,
    targetType: "question",
    targetId: "batch",
    metadata: { count: questions.length },
  });

  await db.batch([insertStmt, auditStmt]);

  return c.json({ success: true, count: questions.length }, 201);
});

// PUT /api/questions/:id - Update single question (Admin)
questionRoutes.put("/:id", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  try { Object.assign(body, parseAndValidateQuestions(JSON.stringify([body]))[0]); } catch { return c.json({ success: false, error: "Question fields, options or answer are invalid" }, 400); }
  const db = c.env.DB;

  const updateStmt = db
    .prepare(
      `UPDATE questions SET
        exam_id = ?,
        question_text = ?,
        option_a = ?,
        option_b = ?,
        option_c = ?,
        option_d = ?,
        correct_answer = ?,
        explanation = ?,
        topic = ?,
        is_pyq = ?,
        pyq_year = ?,
        pyq_paper = ?,
        question_text_hi = ?,
        option_a_hi = ?,
        option_b_hi = ?,
        option_c_hi = ?,
        option_d_hi = ?,
        explanation_hi = ?
       WHERE id = ?`
    )
    .bind(
      String(body.examId || ""),
      String(body.questionText || ""),
      String(body.optionA || ""),
      String(body.optionB || ""),
      String(body.optionC || ""),
      String(body.optionD || ""),
      body.correctAnswer,
      String(body.explanation || ""),
      String(body.topic || ""),
      body.isPyq ? 1 : 0,
      Number(body.pyqYear) || 0,
      String(body.pyqPaper || ""),
      String(body.questionTextHi || ""),
      String(body.optionAHi || ""),
      String(body.optionBHi || ""),
      String(body.optionCHi || ""),
      String(body.optionDHi || ""),
      String(body.explanationHi || ""),
      id
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_EDITED",
    description: `Updated question '${id}'`,
    targetType: "question",
    targetId: id,
    metadata: { examId: String(body.examId || ""), topic: String(body.topic || "") },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const results = await db.batch([updateStmt, auditStmt]);
  if (results[0]?.meta?.changes === 0) {
    return c.json({ success: false, error: "Question not found" }, 404);
  }
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    throw new Error("Question update confirmation unavailable");
  }
  return c.json({ success: true });
});

// DELETE /api/questions/:id - Delete question (Admin)
questionRoutes.delete("/:id", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;

  const deleteStmt = db.prepare("DELETE FROM questions WHERE id = ?").bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_DELETED",
    description: `Deleted question '${id}'`,
    targetType: "question",
    targetId: id,
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const results = await db.batch([deleteStmt, auditStmt]);
  const changed = results[0]?.meta?.changes;
  if ((changed !== 0 && changed !== 1) ||
      (changed === 1 && results[1]?.meta?.changes !== 1)) {
    throw new Error("Question deletion confirmation unavailable");
  }
  // Preserve idempotent absence confirmation; audit only an actual deletion.
  return c.json({ success: true });
});

// POST /api/questions/bulk-delete - Multi-select bulk delete questions (Admin)
questionRoutes.post("/bulk-delete", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  const rawIds: unknown = body && typeof body === "object" && !Array.isArray(body) ? (body as any).ids : null;
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 100 distinct valid question IDs" }, 400);
  }
  const ids = rawIds as string[];
  const db = c.env.DB;
  const jsonIds = JSON.stringify(ids);
  const deleteStmt = db.prepare("DELETE FROM questions WHERE id IN (SELECT value FROM json_each(?))").bind(jsonIds);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_BULK_DELETED",
    description: `Bulk deleted ${ids.length} question(s)`,
    targetType: "question",
    targetId: "batch",
    metadata: { requested: ids.length },
    condition: { sql: "changes() > 0", bindings: [] },
  });
  const results = await db.batch([deleteStmt, auditStmt]);
  const deletedCount = Number(results[0]?.meta?.changes || 0);
  if (deletedCount < 1) {
    return c.json({ success: false, error: "No matching questions remain" }, 404);
  }
  return c.json({ success: true, count: deletedCount, data: { count: deletedCount, requested: ids.length } });
});

// POST /api/questions/bulk-topic - Multi-select bulk topic reassignment (Admin)
questionRoutes.post("/bulk-topic", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  const rawIds = body && !Array.isArray(body) ? body.ids : null;
  const rawTopic = body && !Array.isArray(body) && typeof body.topic === "string" ? body.topic.trim() : "";
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds.map((id) => String(id).trim())).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 100 distinct valid question IDs" }, 400);
  }
  if (rawTopic.length > 120) {
    return c.json({ success: false, error: "Topic cannot exceed 120 characters" }, 400);
  }
  const ids = rawIds.map((id) => String(id).trim());
  const db = c.env.DB;
  const jsonIds = JSON.stringify(ids);
  const updateStmt = db
    .prepare("UPDATE questions SET topic = ? WHERE id IN (SELECT value FROM json_each(?))")
    .bind(rawTopic, jsonIds);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "QUESTION_BULK_TOPIC_UPDATED",
    description: `Bulk updated topic to '${rawTopic || "(empty)"}' for ${ids.length} question(s)`,
    targetType: "question",
    targetId: "batch",
    metadata: { requested: ids.length, topic: rawTopic },
    condition: { sql: "changes() > 0", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  const updatedCount = Number(results[0]?.meta?.changes || 0);
  if (updatedCount < 1) {
    return c.json({ success: false, error: "No matching questions remain" }, 404);
  }
  return c.json({ success: true, count: updatedCount, data: { count: updatedCount, topic: rawTopic } });
});

// ============================================================================
// Question Reports & Admin Audit Log Routes
// ============================================================================

import { Hono } from "hono";
import { parseAndValidateQuestions } from "../util/questionValidation";
import { getAdminPermissions } from "../auth";
import { requireAdmin, requireAnyPermission, requirePermission } from "../middleware/authMiddleware";
import { checkRateLimit } from "../middleware/rateLimiter";
import { alertFlaggedQuestion } from "../services/telegramAdminAlerts";
import { AuthUser, Env, GeneratedTestRow, QuestionReportRow, AdminAuditLogRow, QuestionRow } from "../types";
import {
  AUDIT_CATEGORY_PREDICATES,
  maskInlinePhones,
  prepareAdminAuditLog,
  recordAdminAction,
  runBatch,
} from "../util/auditLog";
import { parseGeneratedQuestionId } from "./attempts";

export const reportRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();
export const adminReportRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();
export const adminModerationRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();
export const adminAuditLogRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

export const CONTENT_ISSUES = [
  "Wrong Question",
  "No Solution",
  "Wrong Translation",
  "Out of Syllabus",
];

export const TECHNICAL_ISSUES = [
  "Question and Options not visible",
  "Blinking Screen Issue",
  "Formatting Issues",
  "Scroll Not Working",
  "Dark Mode Issue",
  "Question not visible but Options visible",
];

export const VALID_REASONS = new Set([
  ...CONTENT_ISSUES,
  ...TECHNICAL_ISSUES,
  "Other",
]);

export function isContentIssue(reason: string): boolean {
  return CONTENT_ISSUES.includes(reason) || reason === "Other" || reason.startsWith("Wrong");
}

// ----------------------------------------------------------------------------
// 1. Submit Question Report (Student)
// POST /api/reports
// ----------------------------------------------------------------------------
reportRoutes.post("/", async (c) => {
  const user = c.get("user");
  if (!user || !user.uid) {
    return c.json({ success: false, error: "Unauthorized" }, 401);
  }

  // Rate limit: 15 reports / minute per user
  const { limited, retryAfter } = await checkRateLimit(c.env.DB, `uid:${user.uid}:reports`, 15, 60);
  if (limited) {
    c.header("Retry-After", String(retryAfter));
    return c.json({ success: false, error: "Too many reports submitted. Please wait before retrying." }, 429);
  }

  const body = await c.req.json().catch(() => ({}));
  const questionId = String(body.questionId || "").trim();
  const examId = String(body.examId || "").trim();
  const examName = String(body.examName || "").trim();
  const rawQuestionText = String(body.questionText || "").trim();
  const reason = String(body.reason || "").trim();
  const rawComment = String(body.comment || "").trim();

  if (!questionId) {
    return c.json({ success: false, error: "questionId is required" }, 400);
  }
  if (!reason) {
    return c.json({ success: false, error: "reason is required" }, 400);
  }
  if (!VALID_REASONS.has(reason) && !reason.startsWith("Wrong")) {
    return c.json({ success: false, error: "Invalid report reason" }, 400);
  }
  if (rawComment.length > 500) {
    return c.json({ success: false, error: "Comment cannot exceed 500 characters" }, 400);
  }

  const comment = rawComment.slice(0, 500);
  const questionText = rawQuestionText.slice(0, 1000);
  const reportType = isContentIssue(reason) ? "content" : "technical";
  const studentId = user.uid;
  const studentEmail = user.email || "Student";
  const db = c.env.DB;

  // De-duplicate: same user + same question + same reason still pending -> return success without duplicate
  const existing = await db
    .prepare("SELECT id FROM question_reports WHERE student_id = ? AND question_id = ? AND reason = ? AND status = 'pending'")
    .bind(studentId, questionId, reason)
    .first<{ id: string }>();

  if (existing) {
    return c.json({ success: true, message: "Report already submitted", data: { id: existing.id } });
  }

  const id = crypto.randomUUID();
  const now = Date.now();

  await db
    .prepare(
      `INSERT INTO question_reports (
        id, question_id, exam_id, exam_name, question_text, reason, comment,
        student_id, student_email, timestamp, status, report_type
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)`
    )
    .bind(
      id,
      questionId,
      examId,
      examName,
      questionText,
      reason,
      comment,
      studentId,
      studentEmail,
      now,
      reportType
    )
    .run();

  alertFlaggedQuestion(c, {
    reportId: id,
    examName,
    reason,
    studentEmail,
    questionText,
    comment,
  });

  return c.json({ success: true, data: { id } }, 201);
});

async function fetchPendingReports(db: any, typeParam?: string) {
  let query = "SELECT * FROM question_reports WHERE status = 'pending'";
  const params: any[] = [];

  if (typeParam === "content" || typeParam === "technical") {
    query += " AND report_type = ?";
    params.push(typeParam);
  }
  query += " ORDER BY timestamp DESC";

  const stmt = params.length > 0 ? db.prepare(query).bind(...params) : db.prepare(query);
  const { results } = await stmt.all();

  return (results || []).map((r: any) => ({
    id: r.id,
    questionId: r.question_id,
    examId: r.exam_id,
    examName: r.exam_name,
    questionText: r.question_text,
    reason: r.reason,
    comment: r.comment || "",
    studentId: r.student_id,
    studentEmail: r.student_email,
    timestamp: r.timestamp,
    status: r.status,
    reportType: r.report_type,
  }));
}

// Also allow GET /api/reports for convenience (admin only)
reportRoutes.get("/", requirePermission("moderate_feedback"), async (c) => {
  const typeParam = c.req.query("type")?.trim().toLowerCase();
  const list = await fetchPendingReports(c.env.DB, typeParam);
  return c.json({ success: true, data: list });
});

// ----------------------------------------------------------------------------
// 2. Admin Question Reports
adminReportRoutes.use("*", requirePermission("moderate_feedback"));

adminReportRoutes.get("/", async (c) => {
  const typeParam = c.req.query("type")?.trim().toLowerCase();
  const list = await fetchPendingReports(c.env.DB, typeParam);
  return c.json({ success: true, data: list });
});

function validReportId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 128 &&
    value === value.trim();
}

adminReportRoutes.put("/:id/dismiss", async (c) => {
  const id = c.req.param("id");
  if (!validReportId(id)) return c.json({ success: false, error: "Invalid report ID" }, 400);
  const db = c.env.DB;
  const pending = await db.prepare("SELECT id FROM question_reports WHERE id = ? AND status = 'pending'")
    .bind(id).first<{ id: string }>();
  if (!pending) return c.json({ success: false, error: "Pending report not found" }, 404);

  const update = db.prepare("UPDATE question_reports SET status = 'dismissed' WHERE id = ? AND status = 'pending'").bind(id);
  // D1 executes the ordered batch on one SQLite connection. changes() reflects
  // the immediately preceding UPDATE, so a racing dismissal cannot forge an audit.
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "REPORT_DISMISSED",
    description: `Dismissed question report '${id}'`,
    targetType: "question_report",
    targetId: id,
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await runBatch(db, [update, audit]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Report dismissal not confirmed; reload before retrying" }, 409);
  }
  return c.json({ success: true });
});

// PUT /api/admin/reports/:id/fix-question - Atomically update reported question + dismiss pending reports + audit
adminReportRoutes.put("/:id/fix-question", async (c) => {
  const id = c.req.param("id");
  if (!validReportId(id)) {
    return c.json({ success: false, error: "Invalid report ID" }, 400);
  }
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Provide question fields to fix" }, 400);
  }

  let validated: ReturnType<typeof parseAndValidateQuestions>[0];
  try {
    validated = parseAndValidateQuestions(JSON.stringify([body]))[0];
  } catch (err: any) {
    return c.json({ success: false, error: err?.message || "Invalid question text, options, or answer" }, 400);
  }

  const db = c.env.DB;
  const user = c.get("user");
  const report = await db
    .prepare("SELECT * FROM question_reports WHERE id = ?")
    .bind(id)
    .first<QuestionReportRow>();
  if (!report) {
    return c.json({ success: false, error: "Report not found" }, 404);
  }

  const qId = String(report.question_id || "").trim();
  const topic = typeof body.topic === "string" ? body.topic.trim() : undefined;
  const qTextHi = typeof body.questionTextHi === "string" ? body.questionTextHi.trim() : undefined;
  const optAHi = typeof body.optionAHi === "string" ? body.optionAHi.trim() : undefined;
  const optBHi = typeof body.optionBHi === "string" ? body.optionBHi.trim() : undefined;
  const optCHi = typeof body.optionCHi === "string" ? body.optionCHi.trim() : undefined;
  const optDHi = typeof body.optionDHi === "string" ? body.optionDHi.trim() : undefined;
  const expHi = typeof body.explanationHi === "string" ? body.explanationHi.trim() : undefined;

  const bankRow = await db.prepare("SELECT * FROM questions WHERE id = ?").bind(qId).first<QuestionRow>();
  if (bankRow) {
    const updateQuestion = db
      .prepare(
        `UPDATE questions SET
          question_text = ?, option_a = ?, option_b = ?, option_c = ?, option_d = ?,
          correct_answer = ?, explanation = ?, topic = ?,
          question_text_hi = ?, option_a_hi = ?, option_b_hi = ?, option_c_hi = ?, option_d_hi = ?, explanation_hi = ?
         WHERE id = ?`
      )
      .bind(
        validated.questionText,
        validated.optionA,
        validated.optionB,
        validated.optionC,
        validated.optionD,
        validated.correctAnswer,
        validated.explanation,
        topic !== undefined ? topic : (bankRow.topic || ""),
        qTextHi !== undefined ? qTextHi : (bankRow.question_text_hi || ""),
        optAHi !== undefined ? optAHi : (bankRow.option_a_hi || ""),
        optBHi !== undefined ? optBHi : (bankRow.option_b_hi || ""),
        optCHi !== undefined ? optCHi : (bankRow.option_c_hi || ""),
        optDHi !== undefined ? optDHi : (bankRow.option_d_hi || ""),
        expHi !== undefined ? expHi : (bankRow.explanation_hi || ""),
        qId
      );
    const resolveReports = db
      .prepare("UPDATE question_reports SET status = 'dismissed' WHERE question_id = ? AND status = 'pending'")
      .bind(qId);
    const { stmt: audit } = prepareAdminAuditLog(db, user, {
      actionType: "FLAGGED_QUESTION_FIXED",
      description: `Fixed flagged question '${qId}' via report '${id}'`,
      targetType: "question",
      targetId: qId,
      metadata: { reportId: id, sourceType: "bank" },
    });
    const results = await runBatch(db, [updateQuestion, resolveReports, audit]);
    if (results[0]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
      return c.json({ success: false, error: "Question fix was not confirmed; retry" }, 409);
    }
    return c.json({
      success: true,
      data: {
        reportId: id,
        questionId: qId,
        resolvedReportsCount: Number(results[1]?.meta?.changes || 0),
        sourceType: "bank",
      },
    });
  }

  const parsedGen = parseGeneratedQuestionId(qId);
  if (parsedGen) {
    const test = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ?")
      .bind(parsedGen.testId)
      .first<GeneratedTestRow>();
    if (test && test.questions_json) {
      let parsedJson: any = null;
      try { parsedJson = JSON.parse(test.questions_json); } catch {}
      const list = Array.isArray(parsedJson)
        ? parsedJson
        : Array.isArray(parsedJson?.questions)
        ? parsedJson.questions
        : null;
      if (list && parsedGen.index >= 0 && parsedGen.index < list.length) {
        const existingItem = list[parsedGen.index] && typeof list[parsedGen.index] === "object"
          ? list[parsedGen.index]
          : {};
        list[parsedGen.index] = {
          ...existingItem,
          id: qId,
          questionText: validated.questionText,
          optionA: validated.optionA,
          optionB: validated.optionB,
          optionC: validated.optionC,
          optionD: validated.optionD,
          correctAnswer: validated.correctAnswer,
          explanation: validated.explanation,
          ...(topic !== undefined ? { topic } : {}),
          ...(qTextHi !== undefined ? { questionTextHi: qTextHi } : {}),
          ...(optAHi !== undefined ? { optionAHi: optAHi } : {}),
          ...(optBHi !== undefined ? { optionBHi: optBHi } : {}),
          ...(optCHi !== undefined ? { optionCHi: optCHi } : {}),
          ...(optDHi !== undefined ? { optionDHi: optDHi } : {}),
          ...(expHi !== undefined ? { explanationHi: expHi } : {}),
        };
        const updatedJson = Array.isArray(parsedJson)
          ? JSON.stringify(list)
          : JSON.stringify({ ...parsedJson, questions: list });
        const updateTest = db
          .prepare("UPDATE generated_tests SET questions_json = ? WHERE id = ?")
          .bind(updatedJson, test.id);
        const resolveReports = db
          .prepare("UPDATE question_reports SET status = 'dismissed' WHERE question_id = ? AND status = 'pending'")
          .bind(qId);
        const { stmt: audit } = prepareAdminAuditLog(db, user, {
          actionType: "FLAGGED_QUESTION_FIXED",
          description: `Fixed flagged test question '${qId}' via report '${id}'`,
          targetType: "generated_test",
          targetId: test.id,
          metadata: { reportId: id, questionId: qId, sourceType: "generated_test" },
        });
        const results = await runBatch(db, [updateTest, resolveReports, audit]);
        if (results[0]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
          return c.json({ success: false, error: "Generated test question fix was not confirmed; retry" }, 409);
        }
        return c.json({
          success: true,
          data: {
            reportId: id,
            questionId: qId,
            resolvedReportsCount: Number(results[1]?.meta?.changes || 0),
            sourceType: "generated_test",
          },
        });
      }
    }
  }

  return c.json({ success: false, error: "Referenced question not found" }, 404);
});

// DELETE /api/admin/reports/:id/question - Delete bad question + dismiss pending reports for it
adminReportRoutes.delete("/:id/question", async (c) => {
  const id = c.req.param("id");
  if (!validReportId(id)) {
    return c.json({ success: false, error: "Invalid report ID" }, 400);
  }
  const db = c.env.DB;
  const user = c.get("user");
  const report = await db
    .prepare("SELECT * FROM question_reports WHERE id = ?")
    .bind(id)
    .first<QuestionReportRow>();
  if (!report) {
    return c.json({ success: false, error: "Report not found" }, 404);
  }

  const qId = String(report.question_id || "").trim();
  const bankRow = await db.prepare("SELECT id FROM questions WHERE id = ?").bind(qId).first<{ id: string }>();
  if (bankRow) {
    const deleteQ = db.prepare("DELETE FROM questions WHERE id = ?").bind(qId);
    const resolveReports = db
      .prepare("UPDATE question_reports SET status = 'dismissed' WHERE question_id = ? AND status = 'pending'")
      .bind(qId);
    const { stmt: audit } = prepareAdminAuditLog(db, user, {
      actionType: "FLAGGED_QUESTION_DELETED",
      description: `Deleted flagged question '${qId}' via report '${id}'`,
      targetType: "question",
      targetId: qId,
      metadata: { reportId: id, sourceType: "bank" },
    });
    const results = await runBatch(db, [deleteQ, resolveReports, audit]);
    if (results[0]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
      return c.json({ success: false, error: "Question deletion was not confirmed; retry" }, 409);
    }
    return c.json({ success: true, data: { questionId: qId, resolvedReportsCount: Number(results[1]?.meta?.changes || 0) } });
  }

  const parsedGen = parseGeneratedQuestionId(qId);
  if (parsedGen) {
    const test = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ?")
      .bind(parsedGen.testId)
      .first<GeneratedTestRow>();
    if (test && test.questions_json) {
      let parsedJson: any = null;
      try { parsedJson = JSON.parse(test.questions_json); } catch {}
      const list = Array.isArray(parsedJson)
        ? parsedJson
        : Array.isArray(parsedJson?.questions)
        ? parsedJson.questions
        : null;
      if (list && parsedGen.index >= 0 && parsedGen.index < list.length) {
        if (list.length <= 1) {
          return c.json({
            success: false,
            error: "Cannot remove the only remaining question in a generated test; edit it or delete the test.",
          }, 409);
        }
        const nextList = list.filter((_: any, idx: number) => idx !== parsedGen.index);
        const updatedJson = Array.isArray(parsedJson)
          ? JSON.stringify(nextList)
          : JSON.stringify({ ...parsedJson, questions: nextList });
        const updateTest = db
          .prepare("UPDATE generated_tests SET questions_json = ?, question_count = ? WHERE id = ?")
          .bind(updatedJson, nextList.length, test.id);
        const resolveReports = db
          .prepare("UPDATE question_reports SET status = 'dismissed' WHERE question_id = ? AND status = 'pending'")
          .bind(qId);
        const { stmt: audit } = prepareAdminAuditLog(db, user, {
          actionType: "FLAGGED_QUESTION_DELETED",
          description: `Removed flagged test question '${qId}' from '${test.id}'`,
          targetType: "generated_test",
          targetId: test.id,
          metadata: { reportId: id, questionId: qId, sourceType: "generated_test" },
        });
        const results = await runBatch(db, [updateTest, resolveReports, audit]);
        if (results[0]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
          return c.json({ success: false, error: "Generated test question removal was not confirmed; retry" }, 409);
        }
        return c.json({ success: true, data: { questionId: qId, resolvedReportsCount: Number(results[1]?.meta?.changes || 0) } });
      }
    }
  }

  return c.json({ success: false, error: "Referenced question not found" }, 404);
});

adminReportRoutes.post("/dismiss-batch", async (c) => {
  const body = await c.req.json().catch(() => null);
  const rawIds: unknown = body && typeof body === "object" && !Array.isArray(body) ? body.ids : null;
  if (!Array.isArray(rawIds) || rawIds.length < 1 || rawIds.length > 1000 ||
      !rawIds.every(validReportId) || new Set(rawIds).size !== rawIds.length) {
    return c.json({ success: false, error: "Provide 1 to 1000 unique valid report IDs" }, 400);
  }
  const ids: string[] = rawIds;
  const db = c.env.DB;
  // Cloudflare D1 permits only 100 bind parameters per statement. A variable
  // IN (?, ?, ...) duplicated in the WHERE clause exceeds that limit after 49
  // report IDs. Its supported SQLite JSON extension keeps this to <= 3 binds.
  const jsonIds = JSON.stringify(ids);
  const found = await db.prepare(
    "SELECT COUNT(*) AS count FROM question_reports WHERE status = 'pending' AND id IN (SELECT value FROM json_each(?))"
  ).bind(jsonIds).first<{ count: number }>();
  if (found?.count !== ids.length) {
    return c.json({ success: false, error: "Some pending reports are unavailable; reload before retrying" }, 409);
  }

  // One conditional UPDATE, rather than N independent writes, prevents partial
  // dismissal if even one report changes between preflight and the D1 transaction.
  const update = db.prepare(
    `UPDATE question_reports SET status = 'dismissed'
     WHERE status = 'pending' AND id IN (SELECT value FROM json_each(?))
       AND (SELECT COUNT(*) FROM question_reports
            WHERE status = 'pending' AND id IN (SELECT value FROM json_each(?))) = ?`
  ).bind(jsonIds, jsonIds, ids.length);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "REPORT_BATCH_DISMISSED",
    description: `Batch dismissed ${ids.length} question reports`,
    targetType: "question_report",
    targetId: "batch",
    metadata: { count: ids.length },
    condition: { sql: "changes() = ?", bindings: [ids.length] },
  });
  const results = await runBatch(db, [update, audit]);
  if (results[0]?.meta?.changes !== ids.length || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Batch dismissal not confirmed; reload before retrying" }, 409);
  }
  return c.json({ success: true });
});

adminReportRoutes.delete("/:id", async (c) => {
  const id = c.req.param("id");
  if (!validReportId(id)) return c.json({ success: false, error: "Invalid report ID" }, 400);
  const db = c.env.DB;
  const row = await db.prepare("SELECT id FROM question_reports WHERE id = ?").bind(id).first<{ id: string }>();
  if (!row) return c.json({ success: false, error: "Report not found" }, 404);

  const removal = db.prepare("DELETE FROM question_reports WHERE id = ?").bind(id);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "REPORT_DELETED",
    description: `Deleted question report '${id}'`,
    targetType: "question_report",
    targetId: id,
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await runBatch(db, [removal, audit]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Report deletion not confirmed; reload before retrying" }, 409);
  }
  return c.json({ success: true });
});

adminReportRoutes.post("/bulk-delete", async (c) => {
  const body = await c.req.json().catch(() => null);
  const rawIds: unknown = body && typeof body === "object" && !Array.isArray(body) ? (body as any).ids : null;
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    !rawIds.every(validReportId) ||
    new Set(rawIds).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 100 unique valid report IDs" }, 400);
  }
  const ids = rawIds as string[];
  const db = c.env.DB;
  const jsonIds = JSON.stringify(ids);
  const deletion = db.prepare("DELETE FROM question_reports WHERE id IN (SELECT value FROM json_each(?))").bind(jsonIds);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "REPORT_BATCH_DELETED",
    description: `Bulk deleted ${ids.length} question reports`,
    targetType: "question_report",
    targetId: "batch",
    metadata: { requested: ids.length },
    condition: { sql: "changes() > 0", bindings: [] },
  });
  const results = await runBatch(db, [deletion, audit]);
  const deletedCount = Number(results[0]?.meta?.changes || 0);
  if (deletedCount < 1) {
    return c.json({ success: false, error: "No matching question reports remain" }, 404);
  }
  return c.json({ success: true, count: deletedCount, data: { deletedCount } });
});

// ----------------------------------------------------------------------------
// 2B. Unified Content Moderation Inbox (Reported Questions + Student Feedback)
// GET /api/admin/moderation/inbox?status=all|new|in_progress|resolved&kind=all|report|feedback
// PUT /api/admin/moderation/:kind/:id
// ----------------------------------------------------------------------------
adminModerationRoutes.use("*", requirePermission("moderate_feedback"));

function normalizeModerationStatus(rawStatus: string, isReadFeedback?: boolean): "new" | "in_progress" | "resolved" {
  const st = String(rawStatus || "").trim().toLowerCase();
  if (st === "resolved" || st === "dismissed") return "resolved";
  if (st === "in_progress") return "in_progress";
  if (st === "pending" || st === "new" || !st) {
    return isReadFeedback ? "in_progress" : "new";
  }
  return "new";
}

adminModerationRoutes.get("/inbox", async (c) => {
  const statusFilter = String(c.req.query("status") || "all").trim().toLowerCase();
  const kindFilter = String(c.req.query("kind") || "all").trim().toLowerCase();
  if (!["all", "new", "in_progress", "resolved"].includes(statusFilter)) {
    return c.json({ success: false, error: "status must be all, new, in_progress, or resolved" }, 400);
  }
  if (!["all", "report", "feedback"].includes(kindFilter)) {
    return c.json({ success: false, error: "kind must be all, report, or feedback" }, 400);
  }
  const db = c.env.DB;
  const items: any[] = [];

  if (kindFilter === "all" || kindFilter === "report") {
    const { results: rRows } = await db
      .prepare("SELECT * FROM question_reports ORDER BY timestamp DESC LIMIT 150")
      .bind()
      .all<any>();
    for (const r of rRows || []) {
      const normalized = normalizeModerationStatus(String(r.status || "pending"));
      items.push({
        id: String(r.id || ""),
        kind: "report",
        status: normalized,
        rawStatus: String(r.status || "pending"),
        title: `${r.exam_name || "Exam"} • ${r.reason || "Flagged Question"}`,
        snippet: String(r.question_text || r.comment || ""),
        reason: String(r.reason || ""),
        comment: String(r.comment || ""),
        studentEmail: String(r.student_email || ""),
        studentName: String(r.student_email || "Student"),
        questionId: String(r.question_id || ""),
        examId: String(r.exam_id || ""),
        examName: String(r.exam_name || ""),
        adminReply: String(r.admin_reply || ""),
        timestamp: Number(r.timestamp || 0),
      });
    }
  }

  if (kindFilter === "all" || kindFilter === "feedback") {
    const { results: fRows } = await db
      .prepare(
        "SELECT fm.*, fr.reply_text AS saved_reply_text, fr.replied_at AS saved_replied_at FROM feedback_messages fm LEFT JOIN feedback_admin_replies fr ON fr.message_id = fm.id ORDER BY fm.timestamp DESC LIMIT 150"
      )
      .bind()
      .all<any>();
    for (const f of fRows || []) {
      const replyText = String(f.saved_reply_text ?? f.reply_text ?? "");
      const rawMod = String(f.moderation_status || "");
      const normalized = rawMod
        ? normalizeModerationStatus(rawMod, Boolean(f.read))
        : normalizeModerationStatus(replyText ? "resolved" : (f.read ? "in_progress" : "new"), Boolean(f.read));
      items.push({
        id: String(f.id || ""),
        kind: "feedback",
        status: normalized,
        rawStatus: rawMod || (f.read ? "in_progress" : "new"),
        title: String(f.post_title || (f.user_name ? `Feedback from ${f.user_name}` : "Student Feedback")),
        snippet: String(f.message || ""),
        reason: "Student Feedback",
        comment: String(f.message || ""),
        studentEmail: String(f.user_email || ""),
        studentName: String(f.user_name || "Student"),
        questionId: "",
        examId: "",
        examName: String(f.post_title || ""),
        adminReply: replyText,
        timestamp: Number(f.timestamp || 0),
      });
    }
  }

  items.sort((a, b) => b.timestamp - a.timestamp);
  const filtered = statusFilter === "all" ? items : items.filter((item) => item.status === statusFilter);
  return c.json({ success: true, data: filtered });
});

adminModerationRoutes.put("/:kind/:id", async (c) => {
  const kind = String(c.req.param("kind") || "").trim().toLowerCase();
  const id = String(c.req.param("id") || "").trim();
  if ((kind !== "report" && kind !== "feedback") || !validReportId(id)) {
    return c.json({ success: false, error: "Invalid moderation target" }, 400);
  }
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid moderation update payload" }, 400);
  }
  const rawStatus = (body as any).status;
  const rawReply = (body as any).reply;
  const nextStatus = typeof rawStatus === "string" ? rawStatus.trim().toLowerCase() : "";
  if (nextStatus && !["new", "in_progress", "resolved"].includes(nextStatus)) {
    return c.json({ success: false, error: "status must be new, in_progress, or resolved" }, 400);
  }
  const reply = typeof rawReply === "string" ? rawReply.trim() : undefined;
  if (reply !== undefined && reply.length > 1000) {
    return c.json({ success: false, error: "reply cannot exceed 1000 characters" }, 400);
  }
  if (!nextStatus && reply === undefined) {
    return c.json({ success: false, error: "Provide status or reply to update" }, 400);
  }

  const db = c.env.DB;
  const user = c.get("user");
  const now = Date.now();

  if (kind === "report") {
    const existing = await db.prepare("SELECT id FROM question_reports WHERE id = ?").bind(id).first();
    if (!existing) return c.json({ success: false, error: "Report not found" }, 404);
    const dbStatus = nextStatus === "resolved" ? "dismissed" : (nextStatus === "in_progress" ? "in_progress" : "pending");
    const sets: string[] = [];
    const binds: any[] = [];
    if (nextStatus) {
      sets.push("status = ?");
      binds.push(dbStatus);
    }
    if (reply !== undefined) {
      sets.push("admin_reply = ?", "updated_at = ?");
      binds.push(reply, now);
    }
    if (sets.length === 0) {
      return c.json({ success: false, error: "No editable fields provided" }, 400);
    }
    binds.push(id);
    const updateStmt = db.prepare(`UPDATE question_reports SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
    const { stmt: audit } = prepareAdminAuditLog(db, user, {
      actionType: "MODERATION_ITEM_UPDATED",
      description: `Updated flagged report '${id}'${nextStatus ? ` -> ${nextStatus}` : ""}`,
      targetType: "question_report",
      targetId: id,
      metadata: { kind, status: nextStatus || undefined, hasReply: Boolean(reply) },
    });
    await runBatch(db, [updateStmt, audit]);
    return c.json({ success: true, data: { id, kind, status: nextStatus || undefined, reply: reply ?? undefined } });
  }

  const existingFb = await db.prepare("SELECT id FROM feedback_messages WHERE id = ?").bind(id).first();
  if (!existingFb) return c.json({ success: false, error: "Feedback message not found" }, 404);

  const stmts: D1PreparedStatement[] = [];
  if (reply !== undefined && reply.length > 0) {
    stmts.push(
      db
        .prepare(
          "INSERT INTO feedback_admin_replies(message_id, reply_text, replied_at) VALUES (?, ?, ?) ON CONFLICT(message_id) DO UPDATE SET reply_text = excluded.reply_text, replied_at = excluded.replied_at"
        )
        .bind(id, reply, now)
    );
  }
  const effectiveStatus = nextStatus || (reply ? "resolved" : "");
  const readVal = effectiveStatus === "new" ? 0 : 1;
  if (effectiveStatus) {
    stmts.push(
      db
        .prepare("UPDATE feedback_messages SET read = ?, moderation_status = ?, updated_at = ? WHERE id = ?")
        .bind(readVal, effectiveStatus, now, id)
    );
  } else {
    stmts.push(db.prepare("UPDATE feedback_messages SET read = ? WHERE id = ?").bind(readVal, id));
  }
  const { stmt: audit } = prepareAdminAuditLog(db, user, {
    actionType: "MODERATION_ITEM_UPDATED",
    description: `Updated feedback '${id}'${effectiveStatus ? ` -> ${effectiveStatus}` : ""}`,
    targetType: "feedback_message",
    targetId: id,
    metadata: { kind, status: effectiveStatus || undefined, hasReply: Boolean(reply) },
  });
  stmts.push(audit);
  await runBatch(db, stmts);
  return c.json({ success: true, data: { id, kind, status: effectiveStatus || undefined, reply: reply ?? undefined } });
});

// ----------------------------------------------------------------------------
// 3. Admin Audit Log Routes (Append-Only Recent Actions Feed)
// GET /api/admin/audit-log?range=today|7d|all&cursor=<ts>:<id>&before=<ts>&beforeTs=<ts>&beforeId=<id>&admin=email&category=cat&type=TYPE&q=search&limit=50
// GET /api/admin/audit-log/types
// DELETE /api/admin/audit-log -> permanently removed (append-only DB triggers active)
// POST /api/admin/audit-log -> locked down (403 CLIENT_AUDIT_DISABLED)
// ----------------------------------------------------------------------------

const FORBIDDEN_METADATA_KEY_REGEX = /(token|secret|password|auth|answer|credential|phone|username|api_?key|secret_?key)/i;

function safeFormatMetadata(raw: any): Record<string, any> | null {
  if (!raw) return null;
  let obj = raw;
  if (typeof raw === "string") {
    try {
      obj = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (typeof obj !== "object" || obj === null) return null;
  const safe: Record<string, any> = {};
  for (const [k, v] of Object.entries(obj)) {
    if (FORBIDDEN_METADATA_KEY_REGEX.test(k)) continue;
    if (typeof v === "string") {
      const masked = maskInlinePhones(v);
      safe[k] = masked.length > 200 ? masked.substring(0, 200) + "..." : masked;
    } else if (typeof v === "number" || typeof v === "boolean" || v === null) {
      safe[k] = v;
    } else if (Array.isArray(v)) {
      safe[k] = v
        .slice(0, 20)
        .filter((item) => typeof item === "string" || typeof item === "number" || typeof item === "boolean")
        .map((item) => (typeof item === "string" ? maskInlinePhones(item) : item));
    } else if (typeof v === "object") {
      safe[k] = safeFormatMetadata(v);
    }
  }
  return safe;
}

function parseCompositeCursor(
  cursorParam?: string | null,
  beforeParam?: string | null,
  beforeTsParam?: string | null,
  beforeIdParam?: string | null
): { ts: number; id: string | null } | null {
  const tryParsePair = (raw: string): { ts: number; id: string | null } | null => {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    const colonIdx = trimmed.indexOf(":");
    if (colonIdx > 0) {
      const ts = parseInt(trimmed.slice(0, colonIdx), 10);
      const id = trimmed.slice(colonIdx + 1).trim();
      if (!isNaN(ts) && ts > 0 && id) {
        return { ts, id };
      }
      return null;
    }
    const tsOnly = parseInt(trimmed, 10);
    if (!isNaN(tsOnly) && tsOnly > 0) {
      return { ts: tsOnly, id: null };
    }
    return null;
  };

  if (beforeTsParam && beforeTsParam.trim()) {
    const ts = parseInt(beforeTsParam.trim(), 10);
    const id = beforeIdParam?.trim() || null;
    if (!isNaN(ts) && ts > 0) return { ts, id };
  }
  if (cursorParam && cursorParam.trim()) {
    const parsed = tryParsePair(cursorParam);
    if (parsed) return parsed;
  }
  if (beforeParam && beforeParam.trim()) {
    const parsed = tryParsePair(beforeParam);
    if (parsed) return parsed;
  }
  return null;
}

adminAuditLogRoutes.get("/types", requireAnyPermission("view_analytics_logs", "manage_config_maintenance"), async (c) => {
  const db = c.env.DB;
  const { results } = await db
    .prepare("SELECT DISTINCT action_type FROM admin_audit_log ORDER BY action_type ASC")
    .all<{ action_type: string }>();
  const types = (results || []).map((r) => r.action_type).filter(Boolean);
  return c.json({ success: true, data: types });
});

adminAuditLogRoutes.post("/", requirePermission("view_analytics_logs"), async (c) => {
  return c.json(
    {
      success: false,
      code: "CLIENT_AUDIT_DISABLED",
      error: "Client-submitted audit entries are disabled; all admin mutations are audited server-side.",
    },
    403
  );
});

function buildAuditFilterClause(params: {
  range: string;
  category: string;
  admin: string;
  type: string;
  targetUserId: string;
  q: string;
  cursorObj?: { ts: number; id: string | null } | null;
}): { whereClause: string; bindings: any[] } {
  const now = Date.now();
  let cutoff = 0;
  if (params.range === "today") {
    const istOffset = 5.5 * 3600 * 1000;
    const istNow = new Date(now + istOffset);
    istNow.setUTCHours(0, 0, 0, 0);
    cutoff = istNow.getTime() - istOffset;
  } else if (params.range === "7d") {
    cutoff = now - 7 * 86400 * 1000;
  }

  const conditions: string[] = [];
  const bindings: any[] = [];

  if (cutoff > 0) {
    conditions.push("timestamp >= ?");
    bindings.push(cutoff);
  }
  if (params.cursorObj) {
    if (params.cursorObj.id) {
      conditions.push("(timestamp < ? OR (timestamp = ? AND id < ?))");
      bindings.push(params.cursorObj.ts, params.cursorObj.ts, params.cursorObj.id);
    } else {
      conditions.push("timestamp < ?");
      bindings.push(params.cursorObj.ts);
    }
  }
  if (params.category && params.category !== "all") {
    if (params.category === "system") {
      const nonSys = Object.values(AUDIT_CATEGORY_PREDICATES).join(" OR ");
      conditions.push(`NOT (${nonSys})`);
    } else if (params.category === "exams") {
      conditions.push(`(${AUDIT_CATEGORY_PREDICATES.exams} OR ${AUDIT_CATEGORY_PREDICATES.tests})`);
    } else if (params.category === "students") {
      conditions.push(`(${AUDIT_CATEGORY_PREDICATES.students} OR ${AUDIT_CATEGORY_PREDICATES.premium})`);
    } else if (params.category === "content") {
      conditions.push(`(${AUDIT_CATEGORY_PREDICATES.content} OR ${AUDIT_CATEGORY_PREDICATES.reports})`);
    } else if (AUDIT_CATEGORY_PREDICATES[params.category]) {
      conditions.push(AUDIT_CATEGORY_PREDICATES[params.category]);
    }
  }
  if (params.admin && params.admin !== "all") {
    conditions.push("LOWER(admin_email) = ?");
    bindings.push(params.admin);
  }
  if (params.type && params.type !== "ALL") {
    conditions.push("action_type = ?");
    bindings.push(params.type);
  }
  if (params.targetUserId) {
    conditions.push("target_id = ?");
    bindings.push(params.targetUserId);
  }
  if (params.q) {
    const escaped = `%${params.q.replace(/[%_\\]/g, "\\$&")}%`;
    conditions.push("(description LIKE ? ESCAPE '\\' OR target_id LIKE ? ESCAPE '\\' OR admin_email LIKE ? ESCAPE '\\' OR action_type LIKE ? ESCAPE '\\')");
    bindings.push(escaped, escaped, escaped, escaped);
  }

  return {
    whereClause: conditions.length > 0 ? "WHERE " + conditions.join(" AND ") : "",
    bindings,
  };
}

function escapeAuditCsvCell(value: unknown): string {
  let str = value === null || value === undefined ? "" : String(value);
  if (/^\s*[=+\-@\t\r]/.test(str)) {
    str = `'${str}`;
  }
  if (/[",\r\n]/.test(str)) {
    return `"${str.replace(/"/g, '""')}"`;
  }
  return str;
}

const AUDIT_EXPORT_MAX_ROWS = 5000;

adminAuditLogRoutes.get("/export", requirePermission("view_analytics_logs"), async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const range = c.req.query("range")?.trim().toLowerCase() || "all";
  const category = c.req.query("category")?.trim().toLowerCase() || "all";
  const admin = c.req.query("admin")?.trim().toLowerCase() || "";
  const type = c.req.query("type")?.trim().toUpperCase() || "";
  const targetUserId = (c.req.query("targetId") || c.req.query("targetUserId") || "").trim();
  const q = c.req.query("q")?.trim() || "";

  const { whereClause, bindings } = buildAuditFilterClause({ range, category, admin, type, targetUserId, q });
  const { results } = await db
    .prepare(`SELECT id, timestamp, action_type, admin_email, actor_uid, target_type, target_id, description, metadata, source FROM admin_audit_log ${whereClause} ORDER BY timestamp DESC, id DESC LIMIT ?`)
    .bind(...bindings, AUDIT_EXPORT_MAX_ROWS)
    .all<AdminAuditLogRow>();

  const rows = results || [];
  const header = ["ID", "Timestamp EpochMs", "Timestamp IST", "Action Type", "Actor", "Actor UID", "Target Type", "Target ID", "Source", "Summary", "Metadata JSON"];
  const istFormatter = new Intl.DateTimeFormat("en-IN", {
    timeZone: "Asia/Kolkata",
    year: "numeric",
    month: "short",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: true,
  });
  const lines = [header.map(escapeAuditCsvCell).join(",")];
  for (const r of rows) {
    const safeMeta = safeFormatMetadata(r.metadata);
    const istText = r.timestamp ? istFormatter.format(new Date(Number(r.timestamp))) : "";
    lines.push([
      r.id,
      r.timestamp,
      istText,
      r.action_type,
      r.admin_email,
      r.actor_uid || "",
      r.target_type || "",
      r.target_id || "",
      r.source || "server",
      maskInlinePhones(r.description || ""),
      safeMeta ? JSON.stringify(safeMeta) : "",
    ].map(escapeAuditCsvCell).join(","));
  }
  const csv = lines.join("\r\n");
  const filename = `eve_audit_log_${new Date().toISOString().slice(0, 10)}.csv`;

  await recordAdminAction(db, user, {
    actionType: "AUDIT_LOG_EXPORTED",
    description: `Exported ${rows.length} audit log row(s) (${category}, ${range})`,
    targetType: "export",
    targetId: "audit_log",
    metadata: { rowCount: rows.length, range, category, hasAdminFilter: Boolean(admin && admin !== "all"), hasTypeFilter: Boolean(type && type !== "ALL"), hasQuery: Boolean(q) },
  });

  return c.json({
    success: true,
    data: { filename, rowCount: rows.length, capped: rows.length >= AUDIT_EXPORT_MAX_ROWS, csv },
  });
});

adminAuditLogRoutes.get("/", requireAnyPermission("view_analytics_logs", "manage_config_maintenance"), async (c) => {
  const range = c.req.query("range")?.trim().toLowerCase() || "all";
  const categoryFilter = c.req.query("category")?.trim().toLowerCase() || "all";
  const adminFilter = c.req.query("admin")?.trim().toLowerCase() || "";
  const typeFilter = c.req.query("type")?.trim().toUpperCase() || "";
  const targetUserIdFilter = (c.req.query("targetId") || c.req.query("targetUserId") || "").trim();
  const searchQuery = c.req.query("q")?.trim() || "";
  const limitParam = parseInt(c.req.query("limit") || "50", 10);
  const limit = Math.max(1, Math.min(isNaN(limitParam) ? 50 : limitParam, 100));

  const cursorObj = parseCompositeCursor(
    c.req.query("cursor"),
    c.req.query("before"),
    c.req.query("beforeTs"),
    c.req.query("beforeId")
  );

  const { whereClause, bindings } = buildAuditFilterClause({
    range,
    category: categoryFilter,
    admin: adminFilter,
    type: typeFilter,
    targetUserId: targetUserIdFilter,
    q: searchQuery,
    cursorObj,
  });

  const query = `SELECT * FROM admin_audit_log ${whereClause} ORDER BY timestamp DESC, id DESC LIMIT ?`;
  bindings.push(limit + 1);

  const db = c.env.DB;
  const { results } = await db.prepare(query).bind(...bindings).all<AdminAuditLogRow>();
  const rows = results || [];
  const hasMore = rows.length > limit;
  const listRows = hasMore ? rows.slice(0, limit) : rows;

  const list = listRows.map((r) => {
    return {
      id: r.id,
      actionType: r.action_type,
      description: maskInlinePhones(r.description || ""),
      adminEmail: r.admin_email,
      timestamp: r.timestamp,
      actorUid: r.actor_uid || null,
      targetType: r.target_type || null,
      targetId: r.target_id || null,
      metadata: safeFormatMetadata(r.metadata),
      source: r.source || "server",
    };
  });

  const last = hasMore && list.length > 0 ? list[list.length - 1] : null;
  const nextCursor = last ? `${last.timestamp}:${last.id}` : null;

  return c.json({
    success: true,
    data: list,
    nextCursor,
    nextBeforeTs: last ? last.timestamp : null,
    nextBeforeId: last ? last.id : null,
    hasMore,
  });
});

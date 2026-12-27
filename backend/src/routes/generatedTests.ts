import { cascadeDeleteRecord, deletionInfo } from '../services/deletion';
// ============================================================================
// AI Generated Tests Management Routes
// ============================================================================

import {
  assembleTestFromBank,
  InsufficientBankQuestionsError,
} from "../services/questionBank";
import { normalizeTestKind, parseAndValidateQuestions } from "../util/questionValidation";
import { loadExamAvatarMap, resolveTestAvatar } from "../util/avatarInheritance";
import { parseExamSectionsSafe, validateTestPayloadWithReport } from "../util/difficultyEngine";
import { verifyTestGenerationEvidenceForPublish } from "../mcp/eveMcpService";
import { buildAtomicEvidenceGuardSql, AtomicEvidenceGuardInput } from "../services/examGenerationBlueprint";
import {
  extractQuestionsListFromJson,
  resolveEffectiveMarkingRulesWithStatus,
  resolveEffectiveTestDuration,
} from "../util/examScoring";
import { hideAnswers } from "../util/clientProtocol";
import { getAdminPermissions } from "../auth";
import { Hono } from "hono";
import { requireAnyPermission, requirePermission } from "../middleware/authMiddleware";
import { AuthUser, Env, ExamRow, GeneratedTestRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { AssetStorage } from "../storage";
import { loadUserGrantRows, toGrantSummary } from "../services/premiumAccess";
import { stripPreSubmitQuestionAnswers } from "../services/attemptAuthorization";
import { getPremiumGates } from "../services/premiumGates";
import { matchPublicJsonCache, purgeEdgeCache, storePublicJsonCache } from "../util/edgeCache";
import { getReadDb } from "../util/d1Session";
import { isExamRowVisibleToStudents, loadVisibleExamIdSet } from "../util/publishMode";
import {
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractAvatarEmojiFromRequest,
  extractStorageAvatarKey,
  parseAvatarUploadPayload,
  serveStoredAvatarResponse,
} from "../util/avatarMedia";

export const generatedTestRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

// GET /api/generated-tests - List generated tests
generatedTestRoutes.get("/", async (c) => {
  const user = c.get("user");
  const examId = c.req.query("examId");
  const db = getReadDb(c.env.DB);
  const isStaff = Boolean(user?.isAdmin);
  // Admin membership alone must not disclose drafts or answer keys.
  const canManage = isStaff && (await getAdminPermissions(db, user.email, c.env))?.rights.includes("manage_generated_tests") === true;

  const publicCacheKey = examId
    ? `https://eve-edge-cache.internal/api/generated-tests?examId=${encodeURIComponent(examId.trim())}`
    : "https://eve-edge-cache.internal/api/generated-tests";

  const attachStudentPremiumLocks = async (items: Array<Record<string, any>>) => {
    if (isStaff || items.length === 0) return items;
    const now = Date.now();
    const gates = await getPremiumGates(db);
    const examIds = Array.from(new Set(items.map((r) => String(r.examId || "").trim()).filter(Boolean)));
    const examMetaMap = new Map<string, { accessRule: string; parentExamId: string }>();
    if (examIds.length > 0) {
      try {
        const placeholders = examIds.map(() => "?").join(",");
        const { results: examMetaRows } = await db
          .prepare(
            `SELECT id, COALESCE(access_rule, 'free') AS access_rule, COALESCE(parent_exam_id, '') AS parent_exam_id
             FROM exams WHERE id IN (${placeholders})`
          )
          .bind(...examIds)
          .all<{ id: string; access_rule: string; parent_exam_id: string }>();
        for (const em of examMetaRows || []) {
          examMetaMap.set(em.id, {
            accessRule: String(em.access_rule || "free").trim().toLowerCase(),
            parentExamId: String(em.parent_exam_id || "").trim(),
          });
        }
      } catch {}
    }

    const grantRows = user?.uid ? await loadUserGrantRows(db, user.uid) : [];
    const activeGrants = grantRows
      .map((g) => toGrantSummary(g, now))
      .filter((g) => g.effectiveStatus === "ACTIVE");
    const hasGlobal = activeGrants.some((g) => g.scopeType === "GLOBAL");
    const unlockedExamIds = new Set(
      activeGrants.filter((g) => g.scopeType === "EXAM" && g.scopeExamId).map((g) => g.scopeExamId)
    );

    return items.map((item) => {
      const eId = String(item.examId || "").trim();
      const meta = examMetaMap.get(eId);
      const hasExamGrant =
        unlockedExamIds.has(eId) || (Boolean(meta?.parentExamId) && unlockedExamIds.has(meta!.parentExamId));
      const hasAccess = hasGlobal || hasExamGrant;
      let isLockedByPremium = false;
      if (!hasAccess) {
        const tk = String(item.testKind || "full").trim().toLowerCase();
        if (meta?.accessRule === "premium") {
          isLockedByPremium = true;
        } else if (tk === "topic" && gates.lockTopicTests) {
          isLockedByPremium = true;
        } else if (tk === "pyq" && gates.lockPyqTests) {
          isLockedByPremium = true;
        }
      }
      return { ...item, isLockedByPremium };
    });
  };

  if (!isStaff) {
    const cached = await matchPublicJsonCache<{ serverNow: number; data: Array<Record<string, any>> }>(c, publicCacheKey);
    if (cached && Array.isArray(cached.data)) {
      const personalized = await attachStudentPremiumLocks(cached.data);
      c.header("Cache-Control", "no-store");
      c.header("X-Eve-Edge-Cache", "HIT");
      return c.json({ success: true, serverNow: cached.serverNow || Date.now(), data: personalized });
    }
  }

  const selectCols = canManage
    ? "*"
    : `id, exam_id, exam_name, test_number, title, generated_at, status,
       question_count, available_from, avatar_url, avatar_emoji, avatar_color,
       test_kind, topic_id, cycle_tag, review_status, review_note, time_limit_minutes,
       marking_rules_json, difficulty, difficulty_mode, generation_run_id,
       prompt_fingerprint, validation_status, validation_report_json`;
  let query = `SELECT ${selectCols} FROM generated_tests`;
  const params: any[] = [];
  const conditions: string[] = [];

  if (examId) {
    conditions.push("exam_id = ?");
    params.push(examId.trim());
  }

  // Non-admins only see 'live' or 'published' tests
  if (!canManage) {
    conditions.push("status IN ('live', 'published')");
  }

  if (conditions.length > 0) {
    query += " WHERE " + conditions.join(" AND ");
  }

  query += " ORDER BY generated_at ASC";

  const [{ results }, visibleExamIds, examModulesRes] = await Promise.all([
    db.prepare(query).bind(...params).all<GeneratedTestRow>(),
    isStaff ? Promise.resolve<Set<string> | null>(null) : loadVisibleExamIdSet(db),
    isStaff
      ? Promise.resolve({ results: [] as any[] })
      : db
          .prepare(
            `SELECT id, COALESCE(enable_full_tests, 1) AS eft,
                    COALESCE(enable_topic_tests, 1) AS ett,
                    COALESCE(enable_pyq_tests, 1) AS ept
             FROM exams`
          )
          .all<{ id: string; eft: number; ett: number; ept: number }>()
          .catch(() => ({ results: [] as any[] })),
  ]);
  const examModuleMap = new Map<string, { eft: boolean; ett: boolean; ept: boolean }>();
  for (const em of examModulesRes.results || []) {
    if (em?.id) {
      examModuleMap.set(em.id, {
        eft: Boolean(em.eft ?? 1),
        ett: Boolean(em.ett ?? 1),
        ept: Boolean(em.ept ?? 1),
      });
    }
  }
  const visibleResults = visibleExamIds
    ? (results || []).filter((r) => {
        if (!visibleExamIds.has(r.exam_id)) return false;
        const mod = examModuleMap.get(r.exam_id);
        if (!mod) return true;
        const tk = normalizeTestKind(r.test_kind, r.topic_id);
        if (tk === "pyq") return mod.ept;
        if (tk === "topic") return mod.ett;
        return mod.eft;
      })
    : (results || []);
  const serverNow = Date.now();
  const topicTitleMap = new Map<string, string>();
  const examIds = Array.from(new Set(visibleResults.map((r) => String(r.exam_id || "").trim()).filter(Boolean)));
  const examAvatarMap = await loadExamAvatarMap(db, examIds);
  try {
    const { results: topicRows } = await db.prepare("SELECT id, title FROM exam_topics").all<{ id: string; title: string }>();
    for (const tr of topicRows || []) {
      if (tr?.id) topicTitleMap.set(tr.id, String(tr.title || ""));
    }
  } catch {}

  const list = visibleResults.map((r) => {
    let questionCount = r.question_count;
    if (!questionCount && r.questions_json) {
      try {
        questionCount = JSON.parse(r.questions_json).length;
      } catch (_e) {}
    }

    let validationError = "";
    if (canManage) {
      try { if (parseAndValidateQuestions(r.questions_json).length !== questionCount) throw new Error(); }
      catch { validationError = "Invalid questions, duplicate options, answer keys or question count"; }
    }
    const topicId = String(r.topic_id || "").trim();
    const testKind = normalizeTestKind(r.test_kind, topicId);
    const resolvedAvatar = resolveTestAvatar(r, examAvatarMap);
    return {
      validationError,
      id: r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      testNumber: r.test_number,
      title: r.title,
      generatedAt: r.generated_at,
      status: r.status,
      questionCount: questionCount || 0,
      availableFrom: r.available_from || 0,
      avatarUrl: resolvedAvatar.avatarUrl,
      avatarEmoji: resolvedAvatar.avatarEmoji,
      avatarColor: resolvedAvatar.avatarColor,
      hasCustomAvatar: resolvedAvatar.hasCustomAvatar,
      avatarSource: resolvedAvatar.avatarSource,
      difficulty: String(r.difficulty || "").trim(),
      difficultyMode: String(r.difficulty_mode || "").trim(),
      generationRunId: String(r.generation_run_id || "").trim(),
      promptFingerprint: String(r.prompt_fingerprint || "").trim(),
      validationStatus: String(r.validation_status || "").trim(),
      validationReportJson: String(r.validation_report_json || "").trim(),
      testKind,
      topicId,
      topicTitle: topicId ? (topicTitleMap.get(topicId) || "") : "",
      cycleTag: String(r.cycle_tag || ""),
      reviewStatus: String(r.review_status || ""),
      reviewNote: String(r.review_note || ""),
      timeLimitMinutes: Number(r.time_limit_minutes || 0),
      ...(canManage ? {
        promptUsed: String(r.prompt_used || ""),
        syllabusUsed: String(r.syllabus_used || ""),
        aiProvider: String(r.ai_provider || ""),
        aiModel: String(r.ai_model || ""),
      } : {}),
      questions: [],
    };
  });

  if (!isStaff) {
    await storePublicJsonCache(c, publicCacheKey, { serverNow, data: list });
    const personalized = await attachStudentPremiumLocks(list);
    c.header("Cache-Control", "no-store");
    c.header("X-Eve-Edge-Cache", "MISS");
    return c.json({ success: true, serverNow, data: personalized });
  }
  return c.json({ success: true, serverNow, data: list });
});

// GET /api/generated-tests/failures - Recent failed generation attempts for Review Queue (Admin)
generatedTestRoutes.get(
  "/failures",
  requireAnyPermission("manage_generated_tests", "view_analytics_logs", "manage_exams"),
  async (c) => {
  const db = getReadDb(c.env.DB);
  const items: Array<{
    id: string;
    examId: string;
    examName: string;
    errorMessage: string;
    source: string;
    questionCount: number;
    timestamp: number;
  }> = [];

  try {
    const { results: jobs } = await db
      .prepare(
        `SELECT j.id, j.exam_id,
                COALESCE(NULLIF(j.exam_name, ''), e.exam_name, '') as exam_name,
                COALESCE(NULLIF(e.last_generation_error, ''), NULLIF(j.error_category, ''), 'Generation failed') as error_message,
                j.source, j.requested_count as question_count,
                COALESCE(j.completed_at, j.started_at) as ts
         FROM generation_jobs j
         LEFT JOIN exams e ON e.id = j.exam_id
         WHERE j.status = 'failed'
         ORDER BY ts DESC
         LIMIT 50`
      )
      .all<{
        id: string;
        exam_id: string;
        exam_name: string;
        error_message: string;
        source: string;
        question_count: number;
        ts: number;
      }>();
    for (const r of jobs || []) {
      items.push({
        id: r.id,
        examId: r.exam_id,
        examName: r.exam_name || "Exam",
        errorMessage: r.error_message || "Generation failed",
        source: r.source || "manual",
        questionCount: Number(r.question_count || 0),
        timestamp: Number(r.ts || 0),
      });
    }
  } catch {}

  if (items.length === 0) {
    try {
      const { results: logs } = await db
        .prepare(
          `SELECT id, exam_id, exam_name, message, timestamp
           FROM generation_logs
           WHERE status = 'failed'
           ORDER BY timestamp DESC
           LIMIT 50`
        )
        .all<{ id: string; exam_id: string; exam_name: string; message: string; timestamp: number }>();
      for (const r of logs || []) {
        items.push({
          id: r.id,
          examId: r.exam_id,
          examName: r.exam_name || "Exam",
          errorMessage: r.message || "Generation failed",
          source: "log",
          questionCount: 0,
          timestamp: Number(r.timestamp || 0),
        });
      }
    } catch {}
  }

  return c.json({ success: true, data: items });
});

// POST /api/generated-tests/bulk-status - Bulk approve/reject generated tests (Admin)
generatedTestRoutes.post("/bulk-status", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  const rawIds = body && !Array.isArray(body) ? body.ids : null;
  const rawStatus = body && !Array.isArray(body) && typeof body.status === "string" ? body.status.trim().toLowerCase() : "";
  const status = rawStatus === "approved" ? "live" : rawStatus;
  if (!["live", "rejected", "paused", "draft"].includes(status)) {
    return c.json({ success: false, error: "Invalid bulk test status" }, 400);
  }
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds.map((id) => String(id).trim())).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 100 distinct valid test IDs" }, 400);
  }
  const ids = rawIds.map((id) => String(id).trim());
  const db = c.env.DB;

  if (status === "live") {
    const placeholders = ids.map(() => "?").join(",");
    const { results: rows } = await db
      .prepare(
        `SELECT id, exam_id, question_count, questions_json, validation_status, validation_report_json,
                prompt_fingerprint, generation_run_id, ai_provider
         FROM generated_tests
         WHERE id IN (${placeholders})`
      )
      .bind(...ids)
      .all<any>();
    const foundRows = rows || [];
    const guardsById = new Map<string, AtomicEvidenceGuardInput | null>();
    for (const r of foundRows) {
      const gate = await verifyTestGenerationEvidenceForPublish(db, r);
      if (!gate.ok) {
        return c.json({ success: false, code: gate.code, error: gate.error }, 400);
      }
      guardsById.set(r.id, gate.evidenceGuard);
    }
    if (foundRows.length === 0) {
      return c.json({ success: false, error: "No matching generated tests found" }, 404);
    }
    const updateStmts = foundRows.map((r) => {
      const g = guardsById.get(r.id);
      const guard = g ? buildAtomicEvidenceGuardSql(g) : { clauses: [], bindings: [] };
      const extraWhere = guard.clauses.length > 0 ? ` AND ${guard.clauses.join(" AND ")}` : "";
      return db
        .prepare(`UPDATE generated_tests SET status = 'live', review_status = 'approved' WHERE id = ?${extraWhere}`)
        .bind(r.id, ...guard.bindings);
    });
    // Only record audit when at least one row committed cleanly.
    const results = await db.batch(updateStmts);
    const updatedIds = foundRows.filter((_, i) => Number(results[i]?.meta?.changes || 0) === 1).map((r) => r.id);
    const conflictIds = foundRows.filter((_, i) => Number(results[i]?.meta?.changes || 0) !== 1).map((r) => r.id);
    if (updatedIds.length < 1) {
      return c.json(
        {
          success: false,
          code: "CONCURRENT_UPLOAD_CONFLICT",
          error: "No tests could be published atomically due to concurrent source or blueprint changes.",
          conflictIds,
        },
        409
      );
    }
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "GENERATED_TESTS_BULK_STATUS_UPDATED",
      description: `Bulk updated ${updatedIds.length} generated test(s) to 'live'`,
      targetType: "generated_test",
      targetId: "batch",
      metadata: { count: updatedIds.length, status, updatedIds, ...(conflictIds.length > 0 ? { conflictIds } : {}) },
    });
    await db.batch([auditStmt]);
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({
      success: true,
      count: updatedIds.length,
      data: { count: updatedIds.length, status, ...(conflictIds.length > 0 ? { conflictIds } : {}) },
    });
  }

  const updateStmt = db
    .prepare("UPDATE generated_tests SET status = ?, review_status = ? WHERE id IN (SELECT value FROM json_each(?))")
    .bind(status, status === "rejected" ? "rejected" : "pending", JSON.stringify(ids));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TESTS_BULK_STATUS_UPDATED",
    description: `Bulk updated ${ids.length} generated test(s) to '${status}'`,
    targetType: "generated_test",
    targetId: "batch",
    metadata: { count: ids.length, status },
    condition: { sql: "changes() > 0", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  const updatedCount = Number(results[0]?.meta?.changes || 0);
  if (updatedCount < 1) {
    return c.json({ success: false, error: "No matching generated tests found" }, 404);
  }
  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  return c.json({ success: true, count: updatedCount, data: { count: updatedCount, status } });
});

// POST /api/generated-tests/approve-all-clean - Server-verified batch approve of clean pending tests (Admin)
generatedTestRoutes.post("/approve-all-clean", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({})) as Record<string, unknown>;
  const scopedExamId = typeof body?.examId === "string" ? body.examId.trim() : "";
  const requestedIds = Array.isArray(body?.ids)
    ? Array.from(new Set(body.ids.map((id) => String(id || "").trim()).filter(Boolean)))
    : null;
  if (requestedIds && requestedIds.length === 0) {
    return c.json({ success: false, error: "No valid test IDs supplied" }, 400);
  }

  const db = c.env.DB;
  let query =
    `SELECT * FROM generated_tests
     WHERE LOWER(COALESCE(status, 'draft')) NOT IN ('live', 'published', 'rejected')
       AND LOWER(COALESCE(review_status, 'pending')) <> 'rejected'
       AND LOWER(COALESCE(validation_status, '')) = 'clean'`;
  const binds: string[] = [];
  if (scopedExamId) {
    query += " AND exam_id = ?";
    binds.push(scopedExamId);
  }
  if (requestedIds && requestedIds.length > 0) {
    const placeholders = requestedIds.map(() => "?").join(", ");
    query += ` AND id IN (${placeholders})`;
    binds.push(...requestedIds.slice(0, 100));
  }

  const stmt = binds.length > 0 ? db.prepare(query).bind(...binds) : db.prepare(query);
  const { results: candidates } = await stmt.all<GeneratedTestRow>();
  const rows = candidates || [];
  if (rows.length === 0) {
    return c.json({ success: true, count: 0, data: { count: 0, approvedIds: [], skippedCount: 0 } });
  }

  // Load exam sections + existing bank stems by exam_id to re-verify clean status on the server
  const examIds = Array.from(new Set(rows.map((r) => String(r.exam_id || "").trim()).filter(Boolean)));
  const examMap = new Map<string, ExamRow>();
  if (examIds.length > 0) {
    const eHolders = examIds.map(() => "?").join(", ");
    const { results: examRows } = await db
      .prepare(`SELECT * FROM exams WHERE id IN (${eHolders})`)
      .bind(...examIds)
      .all<ExamRow>();
    for (const ex of examRows || []) {
      if (ex?.id) examMap.set(ex.id, ex);
    }
  }

  const approvedIds: string[] = [];
  const reportById = new Map<string, string>();
  const guardById = new Map<string, AtomicEvidenceGuardInput | null>();
  let skippedCount = 0;

  for (const r of rows) {
    try {
      const gate = await verifyTestGenerationEvidenceForPublish(db, r);
      if (!gate.ok) {
        skippedCount++;
        continue;
      }
      const exam = examMap.get(r.exam_id);
      const sections = exam ? parseExamSectionsSafe(exam.sections_json, exam.question_count || r.question_count) : [];
      const revalidated = validateTestPayloadWithReport(r.questions_json, { sections });
      if (revalidated.questions.length !== r.question_count || revalidated.validationStatus !== "clean") {
        skippedCount++;
        continue;
      }
      // Preserve recorded generationEvidence so future publish checks still enforce source integrity
      let finalReportJson = revalidated.validationReportJson;
      try {
        const prev = JSON.parse(String(r.validation_report_json || "{}"));
        if (prev && typeof prev === "object" && prev.generationEvidence) {
          finalReportJson = JSON.stringify({ ...revalidated.validationReport, generationEvidence: prev.generationEvidence });
        }
      } catch {}
      approvedIds.push(r.id);
      reportById.set(r.id, finalReportJson);
      guardById.set(r.id, gate.evidenceGuard);
    } catch {
      skippedCount++;
    }
  }

  if (approvedIds.length === 0) {
    return c.json({
      success: true,
      count: 0,
      data: { count: 0, approvedIds: [], skippedCount },
    });
  }

  const now = Date.now();
  const updateStmts = approvedIds.map((id) => {
    const g = guardById.get(id);
    const guard = g ? buildAtomicEvidenceGuardSql(g) : { clauses: [], bindings: [] };
    const extraWhere = guard.clauses.length > 0 ? ` AND ${guard.clauses.join(" AND ")}` : "";
    return db
      .prepare(
        `UPDATE generated_tests
         SET status = 'live', review_status = 'approved', validation_status = 'clean',
             validation_report_json = ?, available_from = CASE WHEN COALESCE(available_from, 0) > 0 THEN available_from ELSE ? END
         WHERE id = ?
           AND LOWER(COALESCE(status, 'draft')) NOT IN ('live', 'published', 'rejected')${extraWhere}`
      )
      .bind(reportById.get(id) || "{}", now, id, ...guard.bindings);
  });

  const updateResults = await db.batch(updateStmts);
  const committedIds = approvedIds.filter((_, i) => Number(updateResults[i]?.meta?.changes || 0) === 1);
  const finalSkippedCount = skippedCount + (approvedIds.length - committedIds.length);
  if (committedIds.length > 0) {
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "GENERATED_TESTS_APPROVE_ALL_CLEAN",
      description: `Server-verified and approved ${committedIds.length} clean pending test(s)${scopedExamId ? ` for exam '${scopedExamId}'` : ""}`,
      targetType: "generated_test",
      targetId: scopedExamId || "batch",
      metadata: { approvedCount: committedIds.length, skippedCount: finalSkippedCount, approvedIds: committedIds },
    });
    await db.batch([auditStmt]);
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  }
  return c.json({
    success: true,
    count: committedIds.length,
    data: { count: committedIds.length, approvedIds: committedIds, skippedCount: finalSkippedCount },
  });
});

// GET /api/generated-tests/:id - Single generated test details
generatedTestRoutes.get("/:id", async (c) => {
  const id = c.req.param("id") || "";
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const serverNow = Date.now();
  const isStaff = Boolean(user?.isAdmin);
  const canManage = isStaff && (await getAdminPermissions(db, user.email, c.env))?.rights.includes("manage_generated_tests") === true;

  const row = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!row) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }

  if (!canManage && row.status !== "live" && row.status !== "published") {
    return c.json({ success: false, error: "Test is not available" }, 403);
  }
  const examRow = await db
    .prepare(
      `SELECT id, publish_mode, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at,
              COALESCE(enable_full_tests, 1) AS enable_full_tests,
              COALESCE(enable_topic_tests, 1) AS enable_topic_tests,
              COALESCE(enable_pyq_tests, 1) AS enable_pyq_tests,
              time_limit_minutes, question_count, negative_marking_text,
              negative_marking_value, marking_rules_json
       FROM exams WHERE id = ?`
    )
    .bind(row.exam_id)
    .first<ExamRow>();

  if (!isStaff) {
    if (!(await isExamRowVisibleToStudents(db, examRow))) {
      return c.json({ success: false, error: "Test is not available" }, 403);
    }
    const testKind = normalizeTestKind(row.test_kind, row.topic_id);
    if (
      (testKind === "full" && examRow && examRow.enable_full_tests === 0) ||
      (testKind === "topic" && examRow && examRow.enable_topic_tests === 0) ||
      (testKind === "pyq" && examRow && examRow.enable_pyq_tests === 0)
    ) {
      return c.json({ success: false, code: "MODULE_DISABLED", error: "This test module is disabled for this exam." }, 403);
    }
  }

  if (!canManage && (row.available_from || 0) > serverNow) return c.json({ success: false, error: "Test not open yet" }, 403);
  let questionCount = row.question_count;
  const extractedQuestions = row.questions_json ? extractQuestionsListFromJson(row.questions_json) : null;
  let questions: any[] = extractedQuestions ? [...extractedQuestions] : [];
  if (!questionCount && questions.length > 0) {
    questionCount = questions.length;
  }

  let validationError = "";
  try {
    if (parseAndValidateQuestions(row.questions_json).length !== questionCount) throw new Error();
  } catch {
    validationError = "Invalid questions or answer keys";
  }
  if (!canManage && validationError) return c.json({ success: false, error: "This test needs administrator repair before it can be attempted" }, 409);

  const effectiveRulesResult = resolveEffectiveMarkingRulesWithStatus(
    examRow,
    {
      question_count: questionCount || row.question_count,
      marking_rules_json: row.marking_rules_json,
    },
    questionCount || examRow?.question_count || 100
  );
  if (!effectiveRulesResult.ok) {
    if (!canManage) {
      return c.json(
        {
          success: false,
          code: effectiveRulesResult.code,
          error: "This test has invalid marking rules and requires administrator repair.",
        },
        409
      );
    }
    validationError = validationError
      ? `${validationError}; ${effectiveRulesResult.error}`
      : effectiveRulesResult.error;
  }
  const effectiveRules = effectiveRulesResult.ok ? effectiveRulesResult.rules : null;
  const effectiveDuration = effectiveRules
    ? resolveEffectiveTestDuration(examRow?.time_limit_minutes, row.time_limit_minutes, effectiveRules)
    : null;

  let topicTitle = "";
  const topicId = String(row.topic_id || "").trim();
  if (topicId) {
    try {
      const tr = await db.prepare("SELECT title FROM exam_topics WHERE id = ?").bind(topicId).first<{ title?: string }>();
      topicTitle = String(tr?.title || "");
    } catch {}
  }
  const testKind = normalizeTestKind(row.test_kind, topicId);
  const examAvatarMap = await loadExamAvatarMap(db, [row.exam_id]);
  const resolvedAvatar = resolveTestAvatar(row, examAvatarMap);

  const canonicalQuestions = questions.map((q, idx) =>
    q && typeof q === "object" && !Array.isArray(q)
      ? { ...q, id: `${row.id}_${idx}` }
      : q
  );

  c.header("Cache-Control", "no-store");
  return c.json({
    success: true,
    serverNow,
    data: {
      validationError,
      id: row.id,
      examId: row.exam_id,
      examName: row.exam_name,
      testNumber: row.test_number,
      title: row.title,
      generatedAt: row.generated_at,
      status: row.status,
      questionCount: questionCount || 0,
      availableFrom: row.available_from || 0,
      avatarUrl: resolvedAvatar.avatarUrl,
      avatarEmoji: resolvedAvatar.avatarEmoji,
      avatarColor: resolvedAvatar.avatarColor,
      hasCustomAvatar: resolvedAvatar.hasCustomAvatar,
      avatarSource: resolvedAvatar.avatarSource,
      difficulty: String(row.difficulty || "").trim(),
      difficultyMode: String(row.difficulty_mode || "").trim(),
      generationRunId: String(row.generation_run_id || "").trim(),
      promptFingerprint: String(row.prompt_fingerprint || "").trim(),
      validationStatus: String(row.validation_status || "").trim(),
      validationReportJson: String(row.validation_report_json || "").trim(),
      testKind,
      topicId,
      topicTitle,
      cycleTag: String(row.cycle_tag || ""),
      reviewStatus: String(row.review_status || ""),
      reviewNote: String(row.review_note || ""),
      timeLimitMinutes: Number(row.time_limit_minutes || 0),
      ...(effectiveDuration
        ? {
            baseTimeLimitMinutes: effectiveDuration.baseTimeLimitMinutes,
            extraMinutesForE: effectiveDuration.extraMinutesForE,
            effectiveTimeLimitMinutes: effectiveDuration.effectiveTimeLimitMinutes,
            effectiveTimeLimitSeconds: effectiveDuration.effectiveTimeLimitSeconds,
          }
        : {}),
      ...(effectiveRules
        ? {
            omrFifthOptionEnabled: effectiveRules.omrFifthOptionEnabled,
            markingRules: effectiveRules,
          }
        : {}),
      ...(canManage ? {
        promptUsed: String(row.prompt_used || ""),
        syllabusUsed: String(row.syllabus_used || ""),
        aiProvider: String(row.ai_provider || ""),
        aiModel: String(row.ai_model || ""),
      } : {}),
      questions: (!canManage || hideAnswers(c))
        ? canonicalQuestions.map((q) => stripPreSubmitQuestionAnswers(q))
        : canonicalQuestions,
    },
  });
});

// GET /api/generated-tests/:id/avatar - Public asset reader for mock test avatars
generatedTestRoutes.get("/:id/avatar", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!row) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }
  const storedUrl = String(row.avatar_url || "").trim();
  return serveStoredAvatarResponse(c, storedUrl, "test-avatars/");
});

// POST /api/generated-tests/:id/avatar - Upload photo/GIF/WebP or emoji avatar for mock test (Admin)
generatedTestRoutes.post("/:id/avatar", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!existing) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }

  const oldKey = extractStorageAvatarKey(String(existing.avatar_url || ""), "test-avatars/");
  const parsed = await parseAvatarUploadPayload(c);
  if (parsed.error) {
    return c.json({ success: false, error: parsed.error }, 400);
  }
  const { imageBytes, declaredMime, parsedBody } = parsed;
  const storage = new AssetStorage(c.env);

  if (imageBytes !== null) {
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }
    const storagePath = `test-avatars/${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, imageBytes, detected.mime);
    const cleanupRef = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    const avatarUrl = buildAvatarProxyUrl(
      `/api/generated-tests/${encodeURIComponent(id)}/avatar`,
      storagePath,
      storedLocation
    );

    const headerEmoji = extractAvatarEmojiFromRequest(c, parsedBody);

    const updateStmt = db
      .prepare("UPDATE generated_tests SET avatar_url = ?, avatar_emoji = ?, avatar_color = NULL WHERE id = ?")
      .bind(avatarUrl, headerEmoji, id);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "GENERATED_TEST_AVATAR_UPDATED",
      description: `Uploaded ${detected.ext.toUpperCase()} avatar for test '${existing.title}'`,
      targetType: "generated_test",
      targetId: id,
      metadata: { mode: headerEmoji ? "animated_emoji" : "image", mime: detected.mime, avatarEmoji: headerEmoji },
    });
    try {
      const results = await db.batch([updateStmt, auditStmt]);
      if ((results[0]?.meta?.changes ?? 0) !== 1) throw new Error("Test update not confirmed");
    } catch {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
      return c.json({ success: false, error: "Could not save test avatar; please retry" }, 409);
    }
    if (oldKey && oldKey !== cleanupRef) {
      try { await storage.deleteFiles([oldKey]); } catch {}
    }
    await purgeEdgeCache(c, ["/api/generated-tests"]);
    return c.json({ success: true, data: { avatarUrl, avatarEmoji: headerEmoji, avatarColor: null } });
  }

  const emojiRaw = typeof parsedBody?.avatarEmoji === "string" ? parsedBody.avatarEmoji.trim() : "";
  if (emojiRaw.length > 128) {
    return c.json({ success: false, error: "avatarEmoji must be 128 characters or fewer" }, 400);
  }
  let avatarColor: number | null = null;
  if (parsedBody?.avatarColor !== undefined && parsedBody.avatarColor !== null && parsedBody.avatarColor !== "") {
    const num = Number(parsedBody.avatarColor);
    if (!Number.isInteger(num) || num < 0 || num > 31) {
      return c.json({ success: false, error: "avatarColor must be an integer between 0 and 31" }, 400);
    }
    avatarColor = num;
  }
  if (!emojiRaw && avatarColor === null) {
    return c.json({ success: false, error: "Provide an image file or emoji/color avatar (use DELETE to reset)" }, 400);
  }

  const preserveAvatarUrl = parsedBody?.preserveAvatarUrl === true;
  const sets: string[] = [];
  const binds: Array<string | number | null> = [];
  if (!preserveAvatarUrl) sets.push("avatar_url = ''");
  sets.push("avatar_emoji = ?");
  binds.push(emojiRaw);
  if (!preserveAvatarUrl || parsedBody?.avatarColor !== undefined) {
    sets.push("avatar_color = ?");
    binds.push(avatarColor);
  }
  binds.push(id);

  const updateStmt = db.prepare(`UPDATE generated_tests SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TEST_AVATAR_UPDATED",
    description: `Set emoji/color avatar for test '${existing.title}'`,
    targetType: "generated_test",
    targetId: id,
    metadata: { mode: "emoji", avatarEmoji: emojiRaw, avatarColor, preserveAvatarUrl },
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/generated-tests"]);
  if (oldKey && !preserveAvatarUrl) {
    try { await storage.deleteFiles([oldKey]); } catch {}
  }
  return c.json({
    success: true,
    data: {
      avatarUrl: preserveAvatarUrl ? String(existing.avatar_url || "") : "",
      avatarEmoji: emojiRaw,
      avatarColor: preserveAvatarUrl && parsedBody?.avatarColor === undefined ? (existing.avatar_color ?? null) : avatarColor,
    },
  });
});

// DELETE /api/generated-tests/:id/avatar - Clear mock test avatar (Admin)
generatedTestRoutes.delete("/:id/avatar", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!existing) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }
  const oldKey = extractStorageAvatarKey(String(existing.avatar_url || ""), "test-avatars/");
  const updateStmt = db
    .prepare("UPDATE generated_tests SET avatar_url = '', avatar_emoji = '', avatar_color = NULL WHERE id = ?")
    .bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TEST_AVATAR_DELETED",
    description: `Cleared avatar for test '${existing.title}'`,
    targetType: "generated_test",
    targetId: id,
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/generated-tests"]);
  if (oldKey) {
    try { await new AssetStorage(c.env).deleteFiles([oldKey]); } catch {}
  }
  const examAvatarMap = await loadExamAvatarMap(db, [existing.exam_id]);
  const fallbackAvatar = resolveTestAvatar(
    { exam_id: existing.exam_id, avatar_url: "", avatar_emoji: "", avatar_color: null },
    examAvatarMap
  );
  return c.json({
    success: true,
    data: {
      avatarUrl: fallbackAvatar.avatarUrl,
      avatarEmoji: fallbackAvatar.avatarEmoji,
      avatarColor: fallbackAvatar.avatarColor,
      hasCustomAvatar: false,
      avatarSource: fallbackAvatar.avatarSource,
    },
  });
});

// PUT /api/generated-tests/:id/schedule - Schedule test (Admin)
generatedTestRoutes.put("/:id/schedule", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  // Null, strings and unsafe numbers must never silently become a midnight schedule.
  const availableFrom = body && !Array.isArray(body) ? body.availableFrom : undefined;
  if (typeof availableFrom !== "number" || !Number.isSafeInteger(availableFrom) || availableFrom < 0) {
    return c.json({ success: false, error: "availableFrom must be a non-negative safe integer" }, 400);
  }

  const db = c.env.DB;
  if (!await db.prepare("SELECT id FROM generated_tests WHERE id = ?").bind(id).first()) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }
  const updateStmt = db.prepare("UPDATE generated_tests SET available_from = ? WHERE id = ?").bind(availableFrom, id);
  // A deletion between the read and transaction must neither create a phantom audit nor report success.
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TEST_SCHEDULE_UPDATED",
    description: `Updated schedule for test '${id}' (availableFrom=${availableFrom})`,
    targetType: "generated_test",
    targetId: id,
    metadata: { availableFrom },
    condition: { sql: "EXISTS (SELECT 1 FROM generated_tests WHERE id = ?)", bindings: [id] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Schedule update was not confirmed; reload before retrying" }, 409);
  }
  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  return c.json({ success: true, data: { id, availableFrom } });
});

// PUT /api/generated-tests/:id/status - Update test status (Admin)
generatedTestRoutes.put("/:id/status", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body) || typeof body.status !== "string") {
    return c.json({ success: false, error: "status is required" }, 400);
  }
  const rawStatus = body.status.trim().toLowerCase();
  const status = rawStatus === "approved" ? "live" : rawStatus;
  const db = c.env.DB;

  if (!["draft", "paused", "live", "published", "unpublished", "rejected"].includes(status)) {
    return c.json({ success: false, error: "Invalid test status" }, 400);
  }
  const test = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!test) return c.json({ success: false, error: "Test not found" }, 404);
  let publishGuard: AtomicEvidenceGuardInput | null = null;
  if (["live", "published"].includes(status)) {
    const gate = await verifyTestGenerationEvidenceForPublish(db, test);
    if (!gate.ok) {
      return c.json({ success: false, code: gate.code, error: gate.error }, 400);
    }
    publishGuard = gate.evidenceGuard;
  }

  const nextReviewStatus = ["live", "published"].includes(status)
    ? "approved"
    : status === "rejected"
    ? "rejected"
    : "pending";
  const guardSql = publishGuard ? buildAtomicEvidenceGuardSql(publishGuard) : { clauses: [], bindings: [] };
  const extraWhere = guardSql.clauses.length > 0 ? ` AND ${guardSql.clauses.join(" AND ")}` : "";
  const updateStmt = db
    .prepare(`UPDATE generated_tests SET status = ?, review_status = ? WHERE id = ?${extraWhere}`)
    .bind(status, nextReviewStatus, id, ...guardSql.bindings);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TEST_STATUS_UPDATED",
    description: `Updated test status for '${id}' to '${status}'`,
    targetType: "generated_test",
    targetId: id,
    metadata: { status },
    condition: {
      sql: `EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND status = ?)${extraWhere}`,
      bindings: [id, status, ...guardSql.bindings],
    },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Status update was not confirmed; reload before retrying" }, 409);
  }
  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  // Keep the existing data-less status response compatible with ApiResponse<Unit>.
  return c.json({ success: true });
});

// PUT /api/generated-tests/:id/kind - Update test kind ('full' | 'topic' | 'pyq') cleanly (Admin)
generatedTestRoutes.put("/:id/kind", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  if (!body || typeof body !== "object" || Array.isArray(body) || typeof body.testKind !== "string") {
    return c.json({ success: false, error: "testKind is required ('full', 'topic', or 'pyq')" }, 400);
  }
  const nextKind = body.testKind.trim().toLowerCase();
  if (nextKind !== "full" && nextKind !== "topic" && nextKind !== "pyq") {
    return c.json({ success: false, error: "testKind must be 'full', 'topic', or 'pyq'" }, 400);
  }

  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM generated_tests WHERE id = ?").bind(id).first<GeneratedTestRow>();
  if (!existing) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }

  let nextTopicId = "";
  let nextTopicTitle = "";
  if (nextKind === "topic") {
    const requestedTopicId = typeof body.topicId === "string" ? body.topicId.trim() : String(existing.topic_id || "").trim();
    if (requestedTopicId) {
      const topicRow = await db
        .prepare("SELECT id, title FROM exam_topics WHERE id = ? AND exam_id = ?")
        .bind(requestedTopicId, existing.exam_id)
        .first<{ id: string; title: string }>();
      if (!topicRow) {
        return c.json({ success: false, error: "topicId does not exist for this exam" }, 400);
      }
      nextTopicId = topicRow.id;
      nextTopicTitle = String(topicRow.title || "");
    }
  }

  const updateStmt = db
    .prepare("UPDATE generated_tests SET test_kind = ?, topic_id = ? WHERE id = ?")
    .bind(nextKind, nextTopicId, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "GENERATED_TEST_KIND_UPDATED",
    description: `Updated test kind for '${existing.title || id}' to '${nextKind}'`,
    targetType: "generated_test",
    targetId: id,
    metadata: { testKind: nextKind, topicId: nextTopicId },
    condition: { sql: "EXISTS (SELECT 1 FROM generated_tests WHERE id = ?)", bindings: [id] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Test kind update was not confirmed; reload before retrying" }, 409);
  }
  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  return c.json({
    success: true,
    data: {
      id,
      testKind: nextKind,
      topicId: nextTopicId,
      topicTitle: nextTopicTitle,
    },
  });
});

// DELETE /api/generated-tests/:id - Delete generated test (Admin)
generatedTestRoutes.get("/:id/deletion-info", requirePermission("manage_generated_tests"), async (c) => {
  const id = c.req.param("id") || "";
  if (!await c.env.DB.prepare("SELECT id FROM generated_tests WHERE id = ?").bind(id).first()) return c.json({ success: false, error: "Record not found" }, 404);
  return c.json({ success: true, data: await deletionInfo(c.env.DB, id, 'test') });
});

generatedTestRoutes.delete("/:id", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const res = await cascadeDeleteRecord(db, id, "test", user);
  if (!res.deleted) {
    return c.json({ success: false, error: "Record not found" }, 404);
  }

  if (res.avatarKeys.length > 0) {
    try { await new AssetStorage(c.env).deleteFiles(res.avatarKeys); } catch {}
  }

  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  return c.json({ success: true });
});

// POST /api/generated-tests/assemble-from-bank - Zero-cost Question Bank Auto-Assembler (Admin)
generatedTestRoutes.post("/assemble-from-bank", requirePermission("manage_generated_tests"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const examId = String(body.examId || "").trim();
  const db = c.env.DB;

  if (!examId) {
    return c.json({ success: false, error: "examId is required" }, 400);
  }

  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const targetCount = Number(body.questionCount ?? exam.question_count ?? 20);
  if (!Number.isInteger(targetCount) || targetCount < 1 || targetCount > 200) {
    return c.json({ success: false, error: "questionCount must be an integer between 1 and 200" }, 400);
  }

  const requestedStatusRaw = typeof body.status === "string" ? body.status.trim().toLowerCase() : "";
  const forceStatus =
    requestedStatusRaw === "draft" || requestedStatusRaw === "paused" || requestedStatusRaw === "live"
      ? (requestedStatusRaw as "draft" | "paused" | "live")
      : undefined;

  try {
    const data = await assembleTestFromBank(db, exam, targetCount, {
      testNumber: body.testNumber ? String(body.testNumber).trim() : undefined,
      title: body.title ? String(body.title).trim() : undefined,
      forceStatus,
      auditActor: user,
      source: "admin_api",
    });
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({ success: true, data });
  } catch (err: any) {
    if (err instanceof InsufficientBankQuestionsError) {
      return c.json(
        {
          success: false,
          error: err.message,
          code: "INSUFFICIENT_BANK_QUESTIONS",
          availableCount: err.availableCount,
          requestedCount: err.requestedCount,
        },
        400
      );
    }
    return c.json({ success: false, error: err?.message || "Failed to assemble test from bank" }, 500);
  }
});

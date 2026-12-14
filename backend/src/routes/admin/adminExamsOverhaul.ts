// ============================================================================
// Admin Exam Overhaul Routes: AI Discovery/Import, Topics Hub, Question Freshness
// ============================================================================

import { Hono } from "hono";
import { requireAnyPermission, requirePermission } from "../../middleware/authMiddleware";
import { GeminiProviderError } from "../../ai/generator";
import { findNearDuplicatePairs, NearDuplicatePair } from "../../ai/dedupe";
import { parseNegativeMarking } from "../exams";
import {
  autoGenerateTopicsForExam,
  DiscoveredExamBlueprint,
  discoverIndianExamsWithAi,
  normalizeExamBlueprint,
} from "../../services/examDiscoveryAndTopics";
import { ExamRow, ExamTopicRow, GeneratedTestRow, QuestionRow } from "../../types";
import { prepareAdminAuditLog } from "../../util/auditLog";
import { getTableColumns } from "../../util/avatarMedia";
import { purgeEdgeCache } from "../../util/edgeCache";
import { AdminAppEnv, adminError } from "./common";
import { runGeneration, GenerationBusyError } from "../../services/generation";
import { ingestStoredSyllabusPdfForExam } from "../../services/pdfSyllabusIngest";
import { getIstTimeAndDate } from "../../ai/generator";

const VALID_TOPIC_DIFFICULTY_OVERRIDES = new Set(["", "easy", "medium", "hard", "mixed", "adaptive"]);

function computeNextRunTimestampMs(autoGenTime: string, alreadyRanToday: boolean, nextRetryAfter: number): number {
  const now = Date.now();
  if (nextRetryAfter > now) {
    return nextRetryAfter;
  }
  const cleanTime = String(autoGenTime || "00:00").trim();
  const [hStr, mStr] = cleanTime.split(":");
  const hour = Math.max(0, Math.min(23, Number.parseInt(hStr || "0", 10) || 0));
  const minute = Math.max(0, Math.min(59, Number.parseInt(mStr || "0", 10) || 0));
  const { todayDate } = getIstTimeAndDate();
  const [y, mo, d] = todayDate.split("-").map((v) => Number(v));
  // IST is UTC+05:30 -> UTC ms for today's HH:mm IST
  const istOffsetMs = (5 * 60 + 30) * 60_000;
  let targetUtcMs = Date.UTC(y, mo - 1, d, hour, minute, 0, 0) - istOffsetMs;
  if (alreadyRanToday || targetUtcMs <= now) {
    targetUtcMs += 86_400_000;
  }
  return targetUtcMs;
}

export const adminExamsOverhaulRoutes = new Hono<AdminAppEnv>();

interface FreshnessItem {
  id: string;
  sourceType: "bank" | "generated_test";
  testId?: string;
  questionIndex?: number;
  questionText: string;
  topic: string;
  depthLevel: string;
}

export interface ExamFreshnessSummary {
  examId: string;
  totalQuestions: number;
  uniqueCount: number;
  uniquenessPct: number;
  duplicateCount: number;
  twistedCount: number;
  deepCount: number;
  duplicatePairs: NearDuplicatePair[];
}

async function loadExamFreshnessItems(db: D1Database, examId: string): Promise<{
  items: FreshnessItem[];
  bankRows: QuestionRow[];
  testRows: GeneratedTestRow[];
}> {
  const [bankRes, testRes] = await Promise.all([
    db.prepare("SELECT * FROM questions WHERE exam_id = ? ORDER BY rowid ASC").bind(examId).all<QuestionRow>(),
    db.prepare("SELECT * FROM generated_tests WHERE exam_id = ? ORDER BY generated_at ASC").bind(examId).all<GeneratedTestRow>(),
  ]);
  const bankRows = bankRes.results || [];
  const testRows = testRes.results || [];
  const items: FreshnessItem[] = [];

  for (const q of bankRows) {
    items.push({
      id: q.id,
      sourceType: "bank",
      questionText: String(q.question_text || ""),
      topic: String(q.topic || ""),
      depthLevel: String(q.depth_level || "standard"),
    });
  }

  for (const t of testRows) {
    if (!t.questions_json) continue;
    try {
      const list = JSON.parse(t.questions_json);
      if (Array.isArray(list)) {
        for (let idx = 0; idx < list.length; idx++) {
          const item = list[idx];
          if (!item || typeof item !== "object") continue;
          const qt = String(item.questionText || item.question_text || "");
          if (!qt.trim()) continue;
          items.push({
            id: `${t.id}_${idx}`,
            sourceType: "generated_test",
            testId: t.id,
            questionIndex: idx,
            questionText: qt,
            topic: String(item.topic || ""),
            depthLevel: String(item.depthLevel || "standard"),
          });
        }
      }
    } catch {}
  }

  return { items, bankRows, testRows };
}

function summarizeFreshness(examId: string, items: FreshnessItem[]): {
  summary: ExamFreshnessSummary;
  classifications: ReturnType<typeof findNearDuplicatePairs>["classifications"];
} {
  const { pairs, classifications } = findNearDuplicatePairs(items, 0.72);
  let twistedCount = 0;
  let deepCount = 0;
  for (const item of items) {
    const cls = classifications.get(item.id);
    const depth = cls?.depthLevel || item.depthLevel || "standard";
    if (depth === "twisted") twistedCount++;
    else if (depth === "deep") deepCount++;
  }
  const totalQuestions = items.length;
  const duplicateCount = pairs.length;
  const uniqueCount = Math.max(0, totalQuestions - duplicateCount);
  const uniquenessPct =
    totalQuestions === 0 ? 100 : Math.round((uniqueCount / totalQuestions) * 1000) / 10;

  return {
    summary: {
      examId,
      totalQuestions,
      uniqueCount,
      uniquenessPct,
      duplicateCount,
      twistedCount,
      deepCount,
      duplicatePairs: pairs,
    },
    classifications,
  };
}

function parseGeneratedQuestionKey(questionId: string): { testId: string; index: number } | null {
  const idx = questionId.lastIndexOf("_");
  if (idx <= 0 || idx >= questionId.length - 1) return null;
  const testId = questionId.slice(0, idx);
  const qIndex = Number(questionId.slice(idx + 1));
  if (!Number.isInteger(qIndex) || qIndex < 0) return null;
  return { testId, index: qIndex };
}

// POST /api/admin/exams/ai-discover
adminExamsOverhaulRoutes.post("/exams/ai-discover", requirePermission("manage_exams"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const query = typeof body?.query === "string" ? body.query.trim() : "";
  const category = typeof body?.category === "string" ? body.category.trim() : "";
  const count = body?.count !== undefined ? Number(body.count) : 5;
  if (!Number.isFinite(count) || count < 1 || count > 8) {
    return adminError(c, 400, "INVALID_COUNT", "count must be between 1 and 8");
  }

  try {
    const result = await discoverIndianExamsWithAi(c.env, { query, category, count });
    return c.json({
      success: true,
      data: {
        blueprints: result.blueprints,
        provider: result.provider,
        model: result.model,
      },
    });
  } catch (err: any) {
    if (err instanceof GeminiProviderError) {
      return adminError(c, err.httpStatus === 400 ? 400 : 502, err.code, err.userFacingMessage);
    }
    return adminError(c, 500, "AI_DISCOVER_FAILED", err?.message || "Failed to discover Indian exams");
  }
});

// POST /api/admin/exams/ai-import
adminExamsOverhaulRoutes.post("/exams/ai-import", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const body = await c.req.json().catch(() => null);
  const rawList: any[] = Array.isArray(body?.blueprints)
    ? body.blueprints
    : body?.blueprint
    ? [body.blueprint]
    : Array.isArray(body)
    ? body
    : [];

  if (rawList.length === 0 || rawList.length > 10) {
    return adminError(c, 400, "INVALID_BLUEPRINTS", "Provide 1 to 10 exam blueprints to import");
  }

  const blueprints: DiscoveredExamBlueprint[] = [];
  for (const item of rawList) {
    const bp = normalizeExamBlueprint(item);
    if (!bp) {
      return adminError(c, 400, "INVALID_BLUEPRINT", "Each blueprint must include a valid examName");
    }
    // Enforce STRICT OWNER QUALITY RULE: Master AI Prompt MUST ALWAYS be ""
    bp.customPrompt = "";
    bp.aiLanguage = "bilingual";
    blueprints.push(bp);
  }

  const { results: existingRows } = await db
    .prepare("SELECT exam_name FROM exams WHERE COALESCE(parent_exam_id, '') = ''")
    .all<{ exam_name: string }>();
  const existingNames = new Set((existingRows || []).map((r) => String(r.exam_name || "").trim().toLowerCase()));
  const maxOrderRow = await db.prepare("SELECT MAX(display_order) AS m FROM exams").first<{ m: number | null }>();
  let nextDisplayOrder = (maxOrderRow?.m ?? -1) + 1;

  const examCols = await getTableColumns(db, "exams");
  const hasEasyCycle = examCols.has("easy_every_n_tests");
  const hasSyllabusOutline = examCols.has("syllabus_outline");

  const stmts: D1PreparedStatement[] = [];
  const importedExamIds: string[] = [];
  const importedSubExamIds: string[] = [];
  const skippedExisting: string[] = [];
  let importedTopicsCount = 0;
  const nowIso = new Date().toISOString();

  const pushExamInsert = (
    examId: string,
    examName: string,
    category: string,
    timeLimitMinutes: number,
    questionCount: number,
    negativeMarkingText: string,
    parentExamId: string,
    cutoffsJson: string,
    syllabusOutline: string
  ) => {
    const negParsed = parseNegativeMarking(negativeMarkingText) || { text: "0", value: 0 };
    const cols = [
      "id", "exam_name", "time_limit_minutes", "category", "test_number", "question_count",
      "auto_generation_enabled", "auto_gen_time", "timezone", "generation_prompt",
      "image_url", "negative_marking_text", "negative_marking_value", "parent_exam_id",
      "publish_mode", "ai_prompt", "ai_language", "ai_difficulty", "cutoffs_json",
      "auto_gen_count", "display_order",
      ...(hasEasyCycle ? ["easy_every_n_tests"] : []),
      ...(hasSyllabusOutline ? ["syllabus_outline"] : []),
    ];
    const vals: Array<string | number> = [
      examId, examName, timeLimitMinutes, category, "Test 1", questionCount,
      1, "00:00", "Asia/Kolkata", "",
      "", negParsed.text, negParsed.value, parentExamId,
      "inherit", "", "bilingual", "mixed", cutoffsJson,
      1, nextDisplayOrder++,
      ...(hasEasyCycle ? [0] : []),
      ...(hasSyllabusOutline ? [syllabusOutline] : []),
    ];
    stmts.push(
      db.prepare(`INSERT INTO exams (${cols.join(", ")}) VALUES (${cols.map(() => "?").join(", ")})`).bind(...vals)
    );
  };

  for (const bp of blueprints) {
    if (existingNames.has(bp.examName.toLowerCase())) {
      skippedExisting.push(bp.examName);
      continue;
    }
    existingNames.add(bp.examName.toLowerCase());

    const examId = crypto.randomUUID();
    const cutoffsJson = JSON.stringify(bp.cutoffs);
    pushExamInsert(
      examId,
      bp.examName,
      bp.category,
      bp.timeLimitMinutes,
      bp.questionCount,
      bp.negativeMarkingText,
      "",
      cutoffsJson,
      bp.syllabusOutline
    );
    importedExamIds.push(examId);

    if (bp.subExams.length === 0) {
      bp.topics.forEach((t, idx) => {
        importedTopicsCount++;
        stmts.push(
          db
            .prepare(
              `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
            )
            .bind(crypto.randomUUID(), examId, t.title, t.unitName, t.weight, idx, nowIso, nowIso)
        );
      });
    } else {
      for (const sub of bp.subExams) {
        const subId = crypto.randomUUID();
        pushExamInsert(
          subId,
          sub.examName,
          bp.category,
          sub.timeLimitMinutes,
          sub.questionCount,
          sub.negativeMarkingText,
          examId,
          cutoffsJson,
          sub.syllabusOutline || bp.syllabusOutline
        );
        importedSubExamIds.push(subId);
        const subTopics = sub.topics.length > 0 ? sub.topics : bp.topics;
        subTopics.forEach((t, idx) => {
          importedTopicsCount++;
          stmts.push(
            db
              .prepare(
                `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
              )
              .bind(crypto.randomUUID(), subId, t.title, t.unitName, t.weight, idx, nowIso, nowIso)
          );
        });
      }
    }
  }

  if (importedExamIds.length === 0) {
    return adminError(c, 409, "ALL_EXAMS_EXIST", "All selected exams already exist in your catalog");
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAMS_AI_IMPORTED",
    description: `Imported ${importedExamIds.length} AI-discovered exam(s), ${importedSubExamIds.length} sub-exam(s), and ${importedTopicsCount} topics`,
    targetType: "exam",
    targetId: importedExamIds[0],
    metadata: { importedExamIds, importedSubExamIds, importedTopicsCount, skippedExisting },
  });
  stmts.push(auditStmt);

  await db.batch(stmts);
  await purgeEdgeCache(c, ["/api/exams"]);

  return c.json(
    {
      success: true,
      data: {
        importedExamIds,
        importedSubExamIds,
        importedTopicsCount,
        skippedExisting,
        aiLanguage: "bilingual",
        customPrompt: "",
      },
    },
    201
  );
});

// GET /api/admin/exams/:id/topics
adminExamsOverhaulRoutes.get(
  "/exams/:id/topics",
  requireAnyPermission("manage_exams", "manage_syllabus", "manage_generated_tests", "manage_questions"),
  async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT id, exam_name FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const { results: topicRows } = await db
    .prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY sort_order ASC, created_at ASC")
    .bind(examId)
    .all<ExamTopicRow>();

  const testCountByTopic = new Map<string, number>();
  const qCountByTopicId = new Map<string, number>();
  const qCountByTopicTitle = new Map<string, number>();

  const [{ results: testRows }, { results: bankRows }] = await Promise.all([
    db.prepare("SELECT topic_id, question_count FROM generated_tests WHERE exam_id = ?")
      .bind(examId)
      .all<{ topic_id?: string | null; question_count?: number }>(),
    db.prepare("SELECT topic_id, topic FROM questions WHERE exam_id = ?")
      .bind(examId)
      .all<{ topic_id?: string | null; topic?: string }>(),
  ]);

  for (const t of testRows || []) {
    const tid = String(t?.topic_id || "").trim();
    if (!tid) continue;
    testCountByTopic.set(tid, (testCountByTopic.get(tid) || 0) + 1);
    qCountByTopicId.set(tid, (qCountByTopicId.get(tid) || 0) + Number(t?.question_count || 0));
  }
  for (const q of bankRows || []) {
    const tid = String(q?.topic_id || "").trim();
    if (tid) {
      qCountByTopicId.set(tid, (qCountByTopicId.get(tid) || 0) + 1);
    } else if (q?.topic) {
      const key = String(q.topic).trim().toLowerCase();
      qCountByTopicTitle.set(key, (qCountByTopicTitle.get(key) || 0) + 1);
    }
  }

  const topics = (topicRows || []).map((row) => {
    const titleKey = String(row.title || "").trim().toLowerCase();
    return {
      id: row.id,
      examId: row.exam_id,
      title: row.title,
      unitName: String(row.unit_name || ""),
      syllabusWeight: Number(row.syllabus_weight || 0),
      sortOrder: Number(row.sort_order || 0),
      isActive: Boolean(row.is_active ?? 1),
      difficultyOverride: String(row.difficulty_override || "").trim().toLowerCase(),
      lastGeneratedAt: Number(row.last_generated_at || 0),
      testCount: testCountByTopic.get(row.id) || 0,
      questionCount: (qCountByTopicId.get(row.id) || 0) + (qCountByTopicTitle.get(titleKey) || 0),
      createdAt: String(row.created_at || ""),
      updatedAt: String(row.updated_at || ""),
    };
  });

  return c.json({ success: true, data: { examId, topics } });
});

// POST /api/admin/exams/:id/topics/auto-generate
adminExamsOverhaulRoutes.post("/exams/:id/topics/auto-generate", requireAnyPermission("manage_exams", "manage_syllabus"), async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  try {
    const result = await autoGenerateTopicsForExam(c.env, exam);
    if (result.skippedReason === "no_ai_secrets") {
      return adminError(c, 400, "AI_NOT_CONFIGURED", "Configure an AI provider key in AI Test Factory first");
    }
    const { results: allRows } = await db
      .prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY sort_order ASC, created_at ASC")
      .bind(examId)
      .all<ExamTopicRow>();
    await purgeEdgeCache(c, ["/api/exams"]);
    return c.json({
      success: true,
      data: {
        insertedCount: result.insertedTopics.length,
        totalTopics: (allRows || []).length,
        topics: (allRows || []).map((row) => ({
          id: row.id,
          examId: row.exam_id,
          title: row.title,
          unitName: String(row.unit_name || ""),
          syllabusWeight: Number(row.syllabus_weight || 0),
          sortOrder: Number(row.sort_order || 0),
          isActive: Boolean(row.is_active ?? 1),
        })),
      },
    });
  } catch (err: any) {
    if (err instanceof GeminiProviderError) {
      return adminError(c, err.httpStatus === 400 ? 400 : 502, err.code, err.userFacingMessage);
    }
    return adminError(c, 500, "TOPICS_AUTOGEN_FAILED", err?.message || "Failed to auto-generate topics");
  }
});

// POST /api/admin/exams/:id/topics
adminExamsOverhaulRoutes.post("/exams/:id/topics", requireAnyPermission("manage_exams", "manage_syllabus"), async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(examId).first();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const body = await c.req.json().catch(() => ({}));
  const title = String(body?.title || "").trim().slice(0, 160);
  if (!title) return adminError(c, 400, "INVALID_TOPIC", "Topic title cannot be empty");
  const unitName = String(body?.unitName ?? body?.unit_name ?? "").trim().slice(0, 120);
  const weightRaw = Number(body?.syllabusWeight ?? body?.weight ?? 0);
  const syllabusWeight = Number.isFinite(weightRaw) && weightRaw >= 0 ? Math.min(100, Math.round(weightRaw)) : 0;

  const dup = await db
    .prepare("SELECT 1 FROM exam_topics WHERE exam_id = ? AND LOWER(title) = LOWER(?) LIMIT 1")
    .bind(examId, title)
    .first();
  if (dup) return adminError(c, 409, "DUPLICATE_TOPIC", "A topic with this title already exists for this exam");

  const maxOrder = await db
    .prepare("SELECT MAX(sort_order) AS m FROM exam_topics WHERE exam_id = ?")
    .bind(examId)
    .first<{ m: number | null }>();
  const sortOrder = (maxOrder?.m ?? -1) + 1;
  const id = crypto.randomUUID();
  const nowIso = new Date().toISOString();

  await db
    .prepare(
      `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
    )
    .bind(id, examId, title, unitName, syllabusWeight, sortOrder, nowIso, nowIso)
    .run();

  return c.json(
    {
      success: true,
      data: { id, examId, title, unitName, syllabusWeight, sortOrder, isActive: true, testCount: 0, questionCount: 0 },
    },
    201
  );
});

// PUT /api/admin/exams/:id/topics/:topicId
adminExamsOverhaulRoutes.put("/exams/:id/topics/:topicId", requireAnyPermission("manage_exams", "manage_syllabus"), async (c) => {
  const examId = c.req.param("id") || "";
  const topicId = c.req.param("topicId") || "";
  const db = c.env.DB;
  const existing = await db
    .prepare("SELECT * FROM exam_topics WHERE id = ? AND exam_id = ?")
    .bind(topicId, examId)
    .first<ExamTopicRow>();
  if (!existing) return adminError(c, 404, "TOPIC_NOT_FOUND", "Topic not found");

  const body = await c.req.json().catch(() => ({}));
  const title = body?.title !== undefined ? String(body.title).trim().slice(0, 160) : existing.title;
  if (!title) return adminError(c, 400, "INVALID_TOPIC", "Topic title cannot be empty");
  const unitName = body?.unitName !== undefined || body?.unit_name !== undefined
    ? String(body.unitName ?? body.unit_name ?? "").trim().slice(0, 120)
    : String(existing.unit_name || "");
  const weightRaw = body?.syllabusWeight ?? body?.weight;
  const syllabusWeight = weightRaw !== undefined
    ? Math.max(0, Math.min(100, Math.round(Number(weightRaw) || 0)))
    : Number(existing.syllabus_weight || 0);
  const isActive = body?.isActive !== undefined ? (body.isActive ? 1 : 0) : Number(existing.is_active ?? 1);
  let difficultyOverride = String(existing.difficulty_override || "").trim().toLowerCase();
  const hasDiffOverride = body?.difficultyOverride !== undefined || body?.difficulty_override !== undefined;
  if (hasDiffOverride) {
    const rawDiff = String(body.difficultyOverride ?? body.difficulty_override ?? "").trim().toLowerCase();
    const normDiff = rawDiff === "inherit" ? "" : rawDiff;
    if (!VALID_TOPIC_DIFFICULTY_OVERRIDES.has(normDiff)) {
      return adminError(
        c,
        400,
        "INVALID_DIFFICULTY",
        "difficultyOverride must be '', 'easy', 'medium', 'hard', 'mixed', or 'adaptive'"
      );
    }
    difficultyOverride = normDiff;
  }
  const nowIso = new Date().toISOString();

  const topicCols = await getTableColumns(db, "exam_topics");
  if (hasDiffOverride && topicCols.has("difficulty_override")) {
    await db
      .prepare(
        "UPDATE exam_topics SET title = ?, unit_name = ?, syllabus_weight = ?, is_active = ?, difficulty_override = ?, updated_at = ? WHERE id = ? AND exam_id = ?"
      )
      .bind(title, unitName, syllabusWeight, isActive, difficultyOverride, nowIso, topicId, examId)
      .run();
  } else {
    await db
      .prepare("UPDATE exam_topics SET title = ?, unit_name = ?, syllabus_weight = ?, is_active = ?, updated_at = ? WHERE id = ? AND exam_id = ?")
      .bind(title, unitName, syllabusWeight, isActive, nowIso, topicId, examId)
      .run();
  }

  return c.json({ success: true, data: { id: topicId, difficultyOverride } });
});

// POST /api/admin/exams/:id/syllabus/ingest - Extract syllabus PDF text into editable syllabus_outline
adminExamsOverhaulRoutes.post(
  "/exams/:id/syllabus/ingest",
  requireAnyPermission("manage_exams", "manage_syllabus"),
  async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const result = await ingestStoredSyllabusPdfForExam(c.env, exam);
  if (result.updated) {
    await purgeEdgeCache(c, ["/api/exams"]);
  }
  return c.json({
    success: true,
    data: {
      examId,
      syllabusOutline: result.syllabusOutline,
      extractedChars: result.extractedChars,
      method: result.method,
      updated: result.updated,
      message: result.message,
    },
  });
});

// POST /api/admin/exams/:id/topics/fill-missing - Generate Set 1 for up to 3 uncovered topics
adminExamsOverhaulRoutes.post("/exams/:id/topics/fill-missing", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const [{ results: topicRows }, { results: topicTests }] = await Promise.all([
    db
      .prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY syllabus_weight DESC, sort_order ASC")
      .bind(examId)
      .all<ExamTopicRow>(),
    db
      .prepare("SELECT topic_id FROM generated_tests WHERE exam_id = ? AND topic_id IS NOT NULL AND topic_id != ''")
      .bind(examId)
      .all<{ topic_id: string }>(),
  ]);

  const coveredSet = new Set((topicTests || []).map((r) => String(r?.topic_id || "").trim()).filter(Boolean));
  const missingTopics = (topicRows || []).filter((t) => {
    const active = t.is_active === undefined || t.is_active === null ? true : Number(t.is_active) !== 0;
    return active && !coveredSet.has(t.id);
  });

  if (missingTopics.length === 0) {
    return c.json({
      success: true,
      data: {
        generatedCount: 0,
        generated: [],
        remainingMissing: 0,
        totalMissingBefore: 0,
      },
    });
  }

  const batch = missingTopics.slice(0, 3);
  const qsPerTest = Math.max(5, Math.min(50, Number(exam.topic_questions_per_test ?? 20) || 20));
  const prompt = exam.ai_prompt || exam.generation_prompt || exam.custom_prompt_notes || "";
  const generated: Array<{ topicId: string; title: string; testId: string; testTitle: string; questionCount: number }> = [];
  const errors: Array<{ topicId: string; title: string; code: string }> = [];

  for (const topic of batch) {
    try {
      const res = await runGeneration(
        c.env,
        exam,
        qsPerTest,
        "Part 1",
        prompt,
        "manual",
        undefined,
        user,
        {
          topicId: topic.id,
          topicTitle: topic.title,
          topicUnitName: topic.unit_name || "",
          topicDifficultyOverride: topic.difficulty_override || "",
          testKind: "topic",
        }
      );
      generated.push({
        topicId: topic.id,
        title: topic.title,
        testId: res.testId,
        testTitle: res.title || topic.title,
        questionCount: res.questionCount,
      });
    } catch (err: any) {
      const code =
        err instanceof GenerationBusyError
          ? "GENERATION_BUSY"
          : err instanceof GeminiProviderError
          ? err.code
          : "GENERATION_FAILED";
      errors.push({ topicId: topic.id, title: topic.title, code });
      if (err instanceof GenerationBusyError) break;
    }
  }

  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  const remainingMissing = Math.max(0, missingTopics.length - generated.length);
  return c.json({
    success: true,
    data: {
      generatedCount: generated.length,
      generated,
      remainingMissing,
      totalMissingBefore: missingTopics.length,
      errors,
    },
  });
});

// GET /api/admin/exams/:id/health - Per-Exam Health Summary
adminExamsOverhaulRoutes.get(
  "/exams/:id/health",
  requireAnyPermission("manage_exams", "manage_syllabus", "manage_generated_tests", "manage_questions", "view_analytics_logs"),
  async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first<ExamRow>();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const [{ results: topicRows }, bankCntRow, { results: topicTestRows }, { results: attemptTopicStats }] =
    await Promise.all([
      db
        .prepare("SELECT id, title, is_active FROM exam_topics WHERE exam_id = ?")
        .bind(examId)
        .all<{ id: string; title: string; is_active?: number }>(),
      db
        .prepare("SELECT COUNT(*) AS cnt FROM questions WHERE exam_id = ?")
        .bind(examId)
        .first<{ cnt: number }>()
        .catch(() => ({ cnt: 0 })),
      db
        .prepare("SELECT DISTINCT topic_id FROM generated_tests WHERE exam_id = ? AND topic_id IS NOT NULL AND topic_id != ''")
        .bind(examId)
        .all<{ topic_id: string }>(),
      db
        .prepare(
          `SELECT TRIM(aa.topic) AS topic_name,
                  COUNT(*) AS total_answers,
                  SUM(CASE WHEN UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS correct_answers,
                  COUNT(DISTINCT a.id) AS attempt_count
           FROM attempt_answers aa
           JOIN attempts a ON a.id = aa.attempt_id
           WHERE (a.exam_id = ? OR a.exam_id LIKE ?)
             AND TRIM(COALESCE(aa.topic, '')) != ''
           GROUP BY LOWER(TRIM(aa.topic))`
        )
        .bind(examId, `${examId}__%`)
        .all<{ topic_name: string; total_answers: number; correct_answers: number; attempt_count: number }>()
        .catch(() => ({ results: [] as Array<{ topic_name: string; total_answers: number; correct_answers: number; attempt_count: number }> })),
    ]);

  const activeTopics = (topicRows || []).filter(
    (t) => t.is_active === undefined || t.is_active === null || Number(t.is_active) !== 0
  );
  const coveredSet = new Set((topicTestRows || []).map((r) => String(r?.topic_id || "").trim()).filter(Boolean));
  const coveredTopics = activeTopics.filter((t) => coveredSet.has(t.id)).length;
  const totalTopics = activeTopics.length;
  const topicCoveragePct = totalTopics > 0 ? Math.round((coveredTopics / totalTopics) * 100) : 0;

  const topicByLowerTitle = new Map<string, { id: string; title: string }>();
  for (const t of topicRows || []) {
    if (t?.title) topicByLowerTitle.set(String(t.title).trim().toLowerCase(), { id: t.id, title: t.title });
  }

  let weakestTopic: { topicId: string; title: string; avgScorePct: number; attempts: number } | null = null;
  for (const row of attemptTopicStats || []) {
    const totalAns = Number(row?.total_answers || 0);
    if (totalAns <= 0) continue;
    const avgPct = Math.round((Number(row.correct_answers || 0) * 1000) / totalAns) / 10;
    const matched = topicByLowerTitle.get(String(row.topic_name || "").trim().toLowerCase());
    if (!weakestTopic || avgPct < weakestTopic.avgScorePct) {
      weakestTopic = {
        topicId: matched?.id || "",
        title: matched?.title || String(row.topic_name || "").trim(),
        avgScorePct: avgPct,
        attempts: Number(row.attempt_count || 0),
      };
    }
  }

  const { todayDate } = getIstTimeAndDate();
  const fullEnabled =
    exam.auto_generation_enabled === undefined ||
    exam.auto_generation_enabled === null ||
    Number(exam.auto_generation_enabled) !== 0;
  const topicEnabled = Number(exam.topic_auto_gen_enabled || 0) === 1;
  const lastFullDate = String(exam.last_full_generated_date || exam.last_generated_date || "").trim();
  const lastTopicDate = String(exam.last_topic_generated_date || "").trim();
  const consecutiveFailures = Number(exam.consecutive_gen_failures || 0);
  const topicConsecutiveFailures = Number(exam.topic_consecutive_gen_failures || 0);
  const autoPaused =
    !fullEnabled &&
    (consecutiveFailures >= 3 || String(exam.last_generation_error || "").includes("AUTO_PAUSED_3_FAILURES"));
  const topicAutoPaused =
    !topicEnabled &&
    (topicConsecutiveFailures >= 3 || String(exam.last_generation_error || "").includes("TOPIC_AUTO_PAUSED_3_FAILURES"));

  return c.json({
    success: true,
    data: {
      examId,
      bankSize: Number(bankCntRow?.cnt || 0),
      totalTopics,
      coveredTopics,
      topicCoveragePct,
      weakestTopic,
      nextFullRunAt: fullEnabled
        ? computeNextRunTimestampMs(String(exam.auto_gen_time || "00:00"), lastFullDate === todayDate, Number(exam.next_retry_after || 0))
        : 0,
      nextTopicRunAt: topicEnabled
        ? computeNextRunTimestampMs(String(exam.auto_gen_time || "00:00"), lastTopicDate === todayDate, Number(exam.topic_next_retry_after || 0))
        : 0,
      consecutiveFailures,
      topicConsecutiveFailures,
      autoPaused,
      topicAutoPaused,
    },
  });
});

// DELETE /api/admin/exams/:id/topics/:topicId
adminExamsOverhaulRoutes.delete("/exams/:id/topics/:topicId", requireAnyPermission("manage_exams", "manage_syllabus"), async (c) => {
  const examId = c.req.param("id") || "";
  const topicId = c.req.param("topicId") || "";
  const db = c.env.DB;
  const res = await db.prepare("DELETE FROM exam_topics WHERE id = ? AND exam_id = ?").bind(topicId, examId).run();
  if ((res?.meta?.changes ?? 0) !== 1) return adminError(c, 404, "TOPIC_NOT_FOUND", "Topic not found");
  try {
    await db.batch([
      db.prepare("UPDATE generated_tests SET topic_id = NULL WHERE exam_id = ? AND topic_id = ?").bind(examId, topicId),
      db.prepare("UPDATE questions SET topic_id = NULL WHERE exam_id = ? AND topic_id = ?").bind(examId, topicId),
    ]);
  } catch {}
  return c.json({ success: true });
});

// POST /api/admin/exams/:id/topics/reorder
adminExamsOverhaulRoutes.post("/exams/:id/topics/reorder", requireAnyPermission("manage_exams", "manage_syllabus"), async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const body = await c.req.json().catch(() => null);
  const rawIds = body && Array.isArray(body.orderedIds) ? body.orderedIds : null;
  if (!rawIds || rawIds.length === 0 || rawIds.some((id: any) => typeof id !== "string" || !id.trim())) {
    return adminError(c, 400, "INVALID_ORDER", "Provide orderedIds array");
  }
  const orderedIds = rawIds.map((id: string) => id.trim());
  const { results } = await db.prepare("SELECT id FROM exam_topics WHERE exam_id = ?").bind(examId).all<{ id: string }>();
  const existingSet = new Set((results || []).map((r) => r.id));
  if (orderedIds.some((id: string) => !existingSet.has(id))) {
    return adminError(c, 404, "TOPIC_NOT_FOUND", "One or more topic IDs do not belong to this exam");
  }
  const nowIso = new Date().toISOString();
  await db.batch(
    orderedIds.map((tid: string, idx: number) =>
      db.prepare("UPDATE exam_topics SET sort_order = ?, updated_at = ? WHERE id = ? AND exam_id = ?").bind(idx, nowIso, tid, examId)
    )
  );
  return c.json({ success: true, data: { orderedIds } });
});

// GET /api/admin/exams/:id/freshness
adminExamsOverhaulRoutes.get(
  "/exams/:id/freshness",
  requireAnyPermission("manage_exams", "manage_questions"),
  async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(examId).first();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const { items } = await loadExamFreshnessItems(db, examId);
  const { summary } = summarizeFreshness(examId, items);
  return c.json({ success: true, data: summary });
});

// POST /api/admin/exams/:id/freshness/scan
adminExamsOverhaulRoutes.post(
  "/exams/:id/freshness/scan",
  requireAnyPermission("manage_exams", "manage_questions"),
  async (c) => {
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(examId).first();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const { items, bankRows, testRows } = await loadExamFreshnessItems(db, examId);
  const { summary, classifications } = summarizeFreshness(examId, items);

  const qCols = await getTableColumns(db, "questions");
  const hasDedupeCols = qCols.has("question_fingerprint") && qCols.has("concept_key") && qCols.has("depth_level");
  const stmts: D1PreparedStatement[] = [];

  if (hasDedupeCols) {
    for (const q of bankRows) {
      const cls = classifications.get(q.id);
      if (!cls) continue;
      stmts.push(
        db
          .prepare(
            `UPDATE questions
             SET question_fingerprint = ?, concept_key = ?, depth_level = ?, duplicate_of_id = ?, similarity_score = ?
             WHERE id = ? AND exam_id = ?`
          )
          .bind(
            cls.fingerprint,
            cls.conceptKey,
            cls.depthLevel,
            cls.isDuplicate ? cls.bestMatchId : null,
            cls.similarityScore,
            q.id,
            examId
          )
      );
    }
  }

  for (const t of testRows) {
    if (!t.questions_json) continue;
    try {
      const list = JSON.parse(t.questions_json);
      if (!Array.isArray(list)) continue;
      let changed = false;
      const updated = list.map((item: any, idx: number) => {
        if (!item || typeof item !== "object") return item;
        const cls = classifications.get(`${t.id}_${idx}`);
        if (!cls) return item;
        changed = true;
        return {
          ...item,
          questionFingerprint: cls.fingerprint,
          conceptKey: cls.conceptKey,
          depthLevel: cls.depthLevel,
          duplicateOfId: cls.isDuplicate ? cls.bestMatchId : null,
          similarityScore: cls.similarityScore,
        };
      });
      if (changed) {
        stmts.push(
          db.prepare("UPDATE generated_tests SET questions_json = ? WHERE id = ? AND exam_id = ?").bind(JSON.stringify(updated), t.id, examId)
        );
      }
    } catch {}
  }

  if (stmts.length > 0) {
    await db.batch(stmts);
  }
  return c.json({ success: true, data: summary });
});

// POST /api/admin/exams/:id/freshness/resolve
adminExamsOverhaulRoutes.post(
  "/exams/:id/freshness/resolve",
  requireAnyPermission("manage_exams", "manage_questions"),
  async (c) => {
  const user = c.get("user");
  const examId = c.req.param("id") || "";
  const db = c.env.DB;
  const exam = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(examId).first();
  if (!exam) return adminError(c, 404, "EXAM_NOT_FOUND", "Exam not found");

  const body = await c.req.json().catch(() => ({}));
  const questionId = String(body?.questionId || "").trim();
  const action = String(body?.action || "").trim();
  if (!questionId || (action !== "delete_duplicate" && action !== "keep_twisted")) {
    return adminError(c, 400, "INVALID_RESOLVE_REQUEST", "Provide questionId and action ('delete_duplicate' | 'keep_twisted')");
  }

  const bankRow = await db
    .prepare("SELECT * FROM questions WHERE id = ? AND exam_id = ?")
    .bind(questionId, examId)
    .first<QuestionRow>();

  if (bankRow) {
    if (action === "delete_duplicate") {
      const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
        actionType: "FRESHNESS_DUPLICATE_DELETED",
        description: `Deleted near-duplicate bank question '${questionId}' from exam '${examId}'`,
        targetType: "question",
        targetId: questionId,
        metadata: { examId, sourceType: "bank" },
      });
      await db.batch([
        db.prepare("DELETE FROM questions WHERE id = ? AND exam_id = ?").bind(questionId, examId),
        auditStmt,
      ]);
    } else {
      const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
        actionType: "FRESHNESS_KEPT_TWISTED",
        description: `Kept bank question '${questionId}' as twisted variant in exam '${examId}'`,
        targetType: "question",
        targetId: questionId,
        metadata: { examId, sourceType: "bank" },
      });
      await db.batch([
        db.prepare("UPDATE questions SET depth_level = 'twisted', duplicate_of_id = NULL WHERE id = ? AND exam_id = ?").bind(questionId, examId),
        auditStmt,
      ]);
    }
  } else {
    const parsed = parseGeneratedQuestionKey(questionId);
    if (!parsed) {
      return adminError(c, 404, "QUESTION_NOT_FOUND", "Question not found in exam");
    }
    const testRow = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ? AND exam_id = ?")
      .bind(parsed.testId, examId)
      .first<GeneratedTestRow>();
    if (!testRow || !testRow.questions_json) {
      return adminError(c, 404, "QUESTION_NOT_FOUND", "Generated test question not found");
    }
    const list = JSON.parse(testRow.questions_json);
    if (!Array.isArray(list) || parsed.index >= list.length) {
      return adminError(c, 404, "QUESTION_NOT_FOUND", "Generated test question index out of range");
    }
    if (action === "delete_duplicate") {
      if (list.length <= 1) {
        return adminError(c, 400, "LAST_TEST_QUESTION", "Cannot delete the only remaining question in a generated test");
      }
      list.splice(parsed.index, 1);
      const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
        actionType: "FRESHNESS_DUPLICATE_DELETED",
        description: `Removed near-duplicate question '${questionId}' from test '${testRow.id}'`,
        targetType: "generated_test",
        targetId: testRow.id,
        metadata: { examId, questionId, sourceType: "generated_test" },
      });
      await db.batch([
        db.prepare("UPDATE generated_tests SET questions_json = ?, question_count = ? WHERE id = ? AND exam_id = ?")
          .bind(JSON.stringify(list), list.length, testRow.id, examId),
        auditStmt,
      ]);
    } else {
      list[parsed.index] = {
        ...list[parsed.index],
        depthLevel: "twisted",
        duplicateOfId: null,
      };
      const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
        actionType: "FRESHNESS_KEPT_TWISTED",
        description: `Kept question '${questionId}' as twisted variant in test '${testRow.id}'`,
        targetType: "generated_test",
        targetId: testRow.id,
        metadata: { examId, questionId, sourceType: "generated_test" },
      });
      await db.batch([
        db.prepare("UPDATE generated_tests SET questions_json = ? WHERE id = ? AND exam_id = ?")
          .bind(JSON.stringify(list), testRow.id, examId),
        auditStmt,
      ]);
    }
  }

  await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
  const { items } = await loadExamFreshnessItems(db, examId);
  const { summary } = summarizeFreshness(examId, items);
  return c.json({ success: true, data: summary });
});

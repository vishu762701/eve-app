import { cleanupMedia } from '../services/mediaCleanup';
import { cascadeDeleteRecord, deletionInfo } from '../services/deletion';
// ============================================================================
// Exam Management Routes
// ============================================================================

import { Hono } from "hono";
import { requireAdmin, requirePermission } from "../middleware/authMiddleware";
import { AssetStorage } from "../storage";
import { AuthUser, EmojiPlacementPublic, Env, ExamRow } from "../types";
import { prepareAdminAuditLog, recordAdminAction, runBatch } from "../util/auditLog";
import {
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractAvatarEmojiFromRequest,
  extractStorageAvatarKey,
  getTableColumns,
  parseAvatarUploadPayload,
  serveStoredAvatarResponse,
} from "../util/avatarMedia";
import { serveCachedStorageMedia } from "../util/mediaCache";
import { matchStudentEdgeCache, purgeEdgeCache, storeStudentEdgeCache } from "../util/edgeCache";
import { getReadDb } from "../util/d1Session";
import { getActiveEmojiPlacements } from "./emoji";
import { hasCustomLeaderboardTheme, normalizeLeaderboardTheme, serializeLeaderboardTheme } from "../util/appConfig";
import { getAdminPermissions } from "../auth";
import { normalizeDiscoveredTopics, normalizeTestKind, parseAndValidateQuestions, parseNegativeMarking } from "../util/questionValidation";
import { GeneratedTestRow } from "../types";
import { extractTextFromPdfBytes } from "../util/pdfText";
import { filterVisibleExamsForStudents, isExamRowVisibleToStudents } from "../util/publishMode";
import { computeStoredSyllabusHash, validateOfficialSyllabusUrl } from "../util/syllabusSync";

export { parseNegativeMarking };

const VALID_AI_LANGUAGES = new Set(["english", "hindi", "bilingual"]);
const VALID_AI_DIFFICULTIES = new Set(["easy", "medium", "hard", "extra_hard", "mixed", "adaptive"]);

export function parseEasyEveryNTests(raw: unknown): { provided: boolean; value: number; valid: boolean } {
  if (raw === undefined || raw === null || raw === "") {
    return { provided: false, value: 0, valid: true };
  }
  const num = Number(raw);
  if (!Number.isInteger(num) || (num !== 0 && (num < 2 || num > 10))) {
    return { provided: true, value: 0, valid: false };
  }
  return { provided: true, value: num, valid: true };
}

function normalizeAiLanguage(raw: unknown): string {
  const value = String(raw ?? "bilingual").trim().toLowerCase();
  return VALID_AI_LANGUAGES.has(value) ? value : "bilingual";
}

function normalizeAiDifficulty(raw: unknown): string {
  const value = String(raw ?? "mixed").trim().toLowerCase();
  return VALID_AI_DIFFICULTIES.has(value) ? value : "mixed";
}

function parseAutoGenCount(raw: unknown): { provided: boolean; value: number; valid: boolean } {
  if (raw === undefined || raw === null || raw === "") {
    return { provided: false, value: 1, valid: true };
  }
  const num = Number(raw);
  if (!Number.isInteger(num) || num < 1 || num > 10) {
    return { provided: true, value: 1, valid: false };
  }
  return { provided: true, value: num, valid: true };
}

export const examRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

/** Same bounded PDF header/trailer contract as the Android picker. */
export function validSyllabusPdf(bytes: Uint8Array): boolean {
  if (bytes.length < 12 || bytes.length > 20 * 1024 * 1024) return false;
  const headerLimit = Math.min(bytes.length - 4, 1024);
  let header = false;
  for (let i = 0; i < headerLimit; i++) {
    if (bytes[i] === 0x25 && bytes[i + 1] === 0x50 &&
        bytes[i + 2] === 0x44 && bytes[i + 3] === 0x46 &&
        bytes[i + 4] === 0x2d) { header = true; break; }
  }
  if (!header) return false;
  const footerStart = Math.max(0, bytes.length - 1024);
  for (let i = footerStart; i + 4 < bytes.length; i++) {
    if (bytes[i] === 0x25 && bytes[i + 1] === 0x25 &&
        bytes[i + 2] === 0x45 && bytes[i + 3] === 0x4f &&
        bytes[i + 4] === 0x46) return true;
  }
  return false;
}

export function safeSyllabusFilename(value: unknown): string {
  const clean = String(value || "syllabus.pdf").replace(/[\\/\x00-\x1f\x7f]/g, "_").trim().slice(0, 180);
  return clean || "syllabus.pdf";
}

const cutoffCategories = new Set(["General", "OBC", "SC", "ST", "EWS"]);
function normalizeCutoffs(value: unknown): Record<string, number> | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const result: Record<string, number> = {};
  for (const [category, cutoff] of Object.entries(value)) {
    if (!cutoffCategories.has(category) || typeof cutoff !== "number" || !Number.isFinite(cutoff) || cutoff < 0) return null;
    result[category] = cutoff;
  }
  return result;
}
function storedCutoffs(raw: string | undefined): Record<string, number> {
  const value = normalizeCutoffs(JSON.parse(raw || "{}"));
  if (!value) throw new Error("Stored exam cutoff settings are invalid");
  return value;
}

/** Shared destination guard for both name-edit entry points. Values remain bound. */
function examDestinationGuard(name?: string, parent?: string): { sql: string; bindings: string[] } {
  if (name === undefined && parent === undefined) return { sql: "1", bindings: [] };
  const nameSql = name === undefined ? "exams.exam_name" : "?";
  const parentSql = parent === undefined ? "exams.parent_exam_id" : "?";
  const pair = [...(name === undefined ? [] : [name]), ...(parent === undefined ? [] : [parent])];
  return {
    sql: `((LOWER(exams.exam_name) = LOWER(${nameSql}) AND COALESCE(exams.parent_exam_id, '') = COALESCE(${parentSql}, ''))
      OR NOT EXISTS (SELECT 1 FROM exams AS sibling WHERE LOWER(sibling.exam_name) = LOWER(${nameSql})
      AND COALESCE(sibling.parent_exam_id, '') = COALESCE(${parentSql}, '') AND sibling.id != exams.id))`,
    bindings: [...pair, ...pair],
  };
}
/** A fresh audit witness gates the existing denormalized-name updates. */
function examNameCascades(db: D1Database, id: string, name: string, auditId: string): D1PreparedStatement[] {
  return [
    db.prepare("UPDATE generated_tests SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE attempts SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE leaderboard SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE bookmarks SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
  ];
}

function resolveSyllabusUploadedAt(row: ExamRow): number {
  const direct = Number(row.syllabus_uploaded_at || 0);
  if (direct > 0) return direct;
  const rawUrl = String(row.syllabus_url || "");
  const match = rawUrl.match(/[?&]v=(\d{10,16})/);
  if (match) {
    const parsed = Number(match[1]);
    if (Number.isFinite(parsed) && parsed > 0) return parsed;
  }
  return 0;
}

export async function canViewExamPrompts(
  db: D1Database,
  user: AuthUser | undefined,
  env: Env
): Promise<boolean> {
  if (!user?.isAdmin || !user.email) return false;
  try {
    const perms = await getAdminPermissions(db, user.email, env);
    return Boolean(
      perms &&
        (perms.rights.includes("manage_exams") ||
          perms.rights.includes("manage_generated_tests"))
    );
  } catch {
    return false;
  }
}

export function mapExamRow(
  row: ExamRow,
  emojiPlacement?: EmojiPlacementPublic,
  bankQuestionCount?: number,
  topicCount?: number,
  includeAdminPrompts: boolean = false
) {
  return {
    id: row.id,
    examName: row.exam_name,
    timeLimitMinutes: row.time_limit_minutes,
    category: row.category,
    syllabus: row.syllabus || "",
    questionCount: row.question_count,
    ...(typeof bankQuestionCount === "number" ? { bankQuestionCount } : {}),
    ...(typeof topicCount === "number" ? { topicCount } : {}),
    cutoffs: storedCutoffs(row.cutoffs_json),
    ...(includeAdminPrompts ? { customPromptNotes: row.custom_prompt_notes || "" } : {}),
    autoGenerationEnabled: Boolean(row.auto_generation_enabled),
    autoGenTime: row.auto_gen_time,
    autoGenCount: Math.max(1, Math.min(10, Number(row.auto_gen_count ?? 1) || 1)),
    timezone: row.timezone,
    testNumber: row.test_number,
    syllabusUrl: row.syllabus_url || "",
    syllabusFileName: row.syllabus_file_name || "",
    syllabusSizeBytes: Number(row.syllabus_size_bytes || 0),
    syllabusUploadedAt: resolveSyllabusUploadedAt(row),
    ...(includeAdminPrompts
      ? {
          generationPrompt: row.generation_prompt || "",
          aiPrompt: String(row.ai_prompt ?? row.generation_prompt ?? "").trim(),
        }
      : {}),
    aiLanguage: normalizeAiLanguage(row.ai_language),
    aiDifficulty: normalizeAiDifficulty(row.ai_difficulty),
    imageUrl: row.image_url || "",
    avatarUrl: String(row.avatar_url || row.image_url || "").trim(),
    avatarEmoji: String(row.avatar_emoji || "").trim(),
    avatarColor: typeof row.avatar_color === "number" ? row.avatar_color : null,
    lastGeneratedDate: row.last_generated_date || "",
    lastFullGeneratedDate: row.last_full_generated_date || "",
    lastTopicGeneratedDate: row.last_topic_generated_date || "",
    lastManualGeneratedAt: Number(row.last_manual_generated_at || 0),
    topicTestCounter: Number(row.topic_test_counter || 0),
    consecutiveGenFailures: Number(row.consecutive_gen_failures || 0),
    nextRetryAfter: Number(row.next_retry_after || 0),
    topicConsecutiveGenFailures: Number(row.topic_consecutive_gen_failures || 0),
    topicNextRetryAfter: Number(row.topic_next_retry_after || 0),
    topicAutoGenEnabled: Boolean(row.topic_auto_gen_enabled),
    topicQuestionsPerTest: Math.max(5, Math.min(50, Number(row.topic_questions_per_test ?? 20) || 20)),
    topicTargetSetsPerTopic: Math.max(1, Math.min(10, Number(row.topic_target_sets_per_topic ?? 3) || 3)),
    topicDailyCount: Math.max(1, Math.min(5, Number(row.topic_daily_count ?? 1) || 1)),
    lastGenerationStatus: row.last_generation_status || "",
    lastGenerationError: row.last_generation_error || "",
    lastGenerationTime: row.last_generation_time || 0,
    negativeMarkingText: row.negative_marking_text || "0",
    negativeMarkingValue: row.negative_marking_value ?? 0,
    parentExamId: row.parent_exam_id || "",
    publishMode: row.publish_mode || "inherit",
    displayOrder: Number(row.display_order || 0),
    easyEveryNTests: Number(row.easy_every_n_tests || 0),
    syllabusOutline: String(row.syllabus_outline || ""),
    officialSyllabusUrl: String(row.official_syllabus_url || ""),
    syllabusHash: String(row.syllabus_hash || ""),
    syllabusCheckedAt: Number(row.syllabus_checked_at || 0),
    leaderboardTheme: normalizeLeaderboardTheme(row.leaderboard_theme),
    ...(emojiPlacement ? { emoji: emojiPlacement } : {}),
  };
}

// GET /api/exams - List all exams
examRoutes.get("/", async (c) => {
  const db = getReadDb(c.env.DB);
  const isStaff = Boolean(c.get("user")?.isAdmin);
  const includeAdminPrompts = await canViewExamPrompts(db, c.get("user"), c.env);
  if (!isStaff) {
    const cached = await matchStudentEdgeCache(c);
    if (cached) return cached;
  }
  const { results } = await db
    .prepare("SELECT * FROM exams ORDER BY display_order ASC, exam_name ASC")
    .all<ExamRow>();
  const visibleRows = isStaff ? (results || []) : filterVisibleExamsForStudents(results || []);

  let examPlacements = new Map<string, EmojiPlacementPublic>();
  let categoryPlacements: Record<string, EmojiPlacementPublic> = {};
  try {
    const placements = await getActiveEmojiPlacements(db, c.env);
    examPlacements = placements.examPlacements;
    categoryPlacements = placements.categoryPlacements;
  } catch {}

  const bankCountMap = new Map<string, number>();
  const topicCountMap = new Map<string, number>();
  await Promise.all([
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .then(({ results: qCounts }) => {
        for (const qRow of qCounts || []) {
          if (qRow?.exam_id) {
            bankCountMap.set(qRow.exam_id, Number(qRow.cnt || 0));
          }
        }
      })
      .catch(() => {}),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM exam_topics GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .then(({ results: tCounts }) => {
        for (const tRow of tCounts || []) {
          if (tRow?.exam_id) {
            topicCountMap.set(tRow.exam_id, Number(tRow.cnt || 0));
          }
        }
      })
      .catch(() => {}),
  ]);

  const list = visibleRows.map((r) =>
    mapExamRow(
      r,
      examPlacements.get(r.id),
      bankCountMap.get(r.id) ?? 0,
      topicCountMap.get(r.id) ?? 0,
      includeAdminPrompts
    )
  );
  if (!isStaff) {
    return storeStudentEdgeCache(c, c.json({ success: true, data: list, categoryEmoji: categoryPlacements }));
  }
  return c.json({ success: true, data: list, categoryEmoji: categoryPlacements });
});

// GET /api/exams/:id - Single exam details
examRoutes.get("/:id", async (c) => {
  const id = c.req.param("id") || "";
  const db = getReadDb(c.env.DB);
  const isStaff = Boolean(c.get("user")?.isAdmin);
  const row = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();

  if (!row) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  if (!isStaff && !(await isExamRowVisibleToStudents(db, row))) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }

  let emojiPlacement: EmojiPlacementPublic | undefined;
  try {
    const { examPlacements } = await getActiveEmojiPlacements(db, c.env);
    emojiPlacement = examPlacements.get(id);
  } catch {}

  let bankQuestionCount = 0;
  let topicCount = 0;
  await Promise.all([
    db
      .prepare("SELECT COUNT(*) AS cnt FROM questions WHERE exam_id = ?")
      .bind(id)
      .first<{ cnt: number }>()
      .then((cntRow) => {
        bankQuestionCount = Number(cntRow?.cnt || 0);
      })
      .catch(() => {}),
    db
      .prepare("SELECT COUNT(*) AS cnt FROM exam_topics WHERE exam_id = ?")
      .bind(id)
      .first<{ cnt: number }>()
      .then((tRow) => {
        topicCount = Number(tRow?.cnt || 0);
      })
      .catch(() => {}),
  ]);

  const includeAdminPrompts = await canViewExamPrompts(db, c.get("user"), c.env);
  return c.json({
    success: true,
    data: mapExamRow(row, emojiPlacement, bankQuestionCount, topicCount, includeAdminPrompts),
  });
});

// GET /api/exams/:id/tests - Student-safe tests list for a single exam (includes testKind & topicId/topicTitle)
examRoutes.get("/:id/tests", async (c) => {
  const id = c.req.param("id") || "";
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const isStaff = Boolean(user?.isAdmin);
  if (!isStaff) {
    const examRow = await db
      .prepare("SELECT id, publish_mode, parent_exam_id FROM exams WHERE id = ?")
      .bind(id)
      .first<{ id: string; publish_mode: string; parent_exam_id: string }>();
    if (!examRow) {
      return c.json({ success: false, error: "Exam not found" }, 404);
    }
    if (!(await isExamRowVisibleToStudents(db, examRow))) {
      return c.json({ success: false, error: "Exam is not available" }, 403);
    }
  }
  const canManage = isStaff && (await getAdminPermissions(db, user.email, c.env))?.rights.includes("manage_generated_tests") === true;

  let query = "SELECT * FROM generated_tests WHERE exam_id = ?";
  if (!canManage) {
    query += " AND status IN ('live', 'published')";
  }
  query += " ORDER BY generated_at ASC";

  const { results } = await db.prepare(query).bind(id).all<GeneratedTestRow>();
  const topicTitleMap = new Map<string, string>();
  try {
    const { results: topicRows } = await db
      .prepare("SELECT id, title FROM exam_topics WHERE exam_id = ?")
      .bind(id)
      .all<{ id: string; title: string }>();
    for (const tr of topicRows || []) {
      if (tr?.id) topicTitleMap.set(tr.id, String(tr.title || ""));
    }
  } catch {}

  const list = (results || []).map((r) => {
    let questionCount = r.question_count;
    if (!questionCount && r.questions_json) {
      try {
        questionCount = JSON.parse(r.questions_json).length;
      } catch {}
    }
    let validationError = "";
    if (canManage) {
      try { if (parseAndValidateQuestions(r.questions_json).length !== questionCount) throw new Error(); }
      catch { validationError = "Invalid questions, duplicate options, answer keys or question count"; }
    }
    const topicId = String(r.topic_id || "").trim();
    const testKind = normalizeTestKind(r.test_kind, topicId);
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
      avatarUrl: String(r.avatar_url || "").trim(),
      avatarEmoji: String(r.avatar_emoji || "").trim(),
      avatarColor: typeof r.avatar_color === "number" ? r.avatar_color : null,
      testKind,
      topicId,
      topicTitle: topicId ? (topicTitleMap.get(topicId) || "") : "",
      cycleTag: String(r.cycle_tag || ""),
      reviewStatus: String(r.review_status || ""),
      reviewNote: String(r.review_note || ""),
      timeLimitMinutes: Number(r.time_limit_minutes || 0),
      questions: [],
    };
  });

  return c.json({ success: true, serverNow: Date.now(), data: list });
});

// POST /api/exams - Create exam (Admin)
examRoutes.post("/", requirePermission("manage_exams"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const name = String(body.examName || "").trim();
  const minutes = body.timeLimitMinutes !== undefined ? Number(body.timeLimitMinutes) : 30;
  const category = String(body.category || "Other").trim();
  const testNumber = String(body.testNumber || "Test 1").trim();
  const questionCount = Number(body.questionCount) || 20;
  const autoGenEnabled = body.autoGenEnabled !== false && body.autoGenerationEnabled !== false ? 1 : 0;
  const autoGenTime = String(body.autoGenTime || "00:00").trim();
  const parsedAutoGenCount = parseAutoGenCount(body.autoGenCount ?? body.auto_gen_count);
  if (!parsedAutoGenCount.valid) {
    return c.json({ success: false, error: "autoGenCount must be an integer between 1 and 10" }, 400);
  }
  const autoGenCount = parsedAutoGenCount.value;
  const parsedEasyCycle = parseEasyEveryNTests(body.easyEveryNTests ?? body.easy_every_n_tests);
  if (!parsedEasyCycle.valid) {
    return c.json({ success: false, error: "easyEveryNTests must be 0 or an integer between 2 and 10" }, 400);
  }
  const easyEveryNTests = parsedEasyCycle.value;
  const syllabusOutline = String(body.syllabusOutline ?? body.syllabus_outline ?? "").trim();
  if (syllabusOutline.length > 4000) {
    return c.json({ success: false, error: "syllabusOutline cannot exceed 4000 characters" }, 400);
  }
  const syllabusText = String(body.syllabus ?? "").trim();
  if (syllabusText.length > 10_000) {
    return c.json({ success: false, error: "syllabus cannot exceed 10000 characters" }, 400);
  }
  const officialUrlCheck = validateOfficialSyllabusUrl(body.officialSyllabusUrl ?? body.official_syllabus_url);
  if (!officialUrlCheck.valid) {
    return c.json({ success: false, error: officialUrlCheck.error || "Invalid officialSyllabusUrl" }, 400);
  }
  const officialSyllabusUrl = officialUrlCheck.url;
  const initialSyllabusHash = await computeStoredSyllabusHash(syllabusText, syllabusOutline);
  const timezone = String(body.timezone || "Asia/Kolkata").trim();
  const rawAiPrompt = body.aiPrompt !== undefined ? String(body.aiPrompt).trim() : "";
  const rawGenPrompt = body.generationPrompt !== undefined ? String(body.generationPrompt).trim() : "";
  const effectivePrompt = rawGenPrompt || rawAiPrompt;
  if (effectivePrompt.length > 4000) {
    return c.json({ success: false, error: "AI prompt cannot exceed 4000 characters" }, 400);
  }
  let aiLanguage = "bilingual";
  if (body.aiLanguage !== undefined && body.aiLanguage !== null && String(body.aiLanguage).trim() !== "") {
    const lang = String(body.aiLanguage).trim().toLowerCase();
    if (!VALID_AI_LANGUAGES.has(lang)) {
      return c.json({ success: false, error: "aiLanguage must be 'english', 'hindi', or 'bilingual'" }, 400);
    }
    aiLanguage = lang;
  }
  let aiDifficulty = "mixed";
  if (body.aiDifficulty !== undefined && body.aiDifficulty !== null && String(body.aiDifficulty).trim() !== "") {
    const diff = String(body.aiDifficulty).trim().toLowerCase();
    if (!VALID_AI_DIFFICULTIES.has(diff)) {
      return c.json({ success: false, error: "aiDifficulty must be 'easy', 'medium', 'hard', 'extra_hard', 'mixed', or 'adaptive'" }, 400);
    }
    aiDifficulty = diff;
  }
  const imageUrl = String(body.imageUrl || "").trim();
  const parentExamId = String(body.parentExamId || "").trim();

  let publishMode = "inherit";
  if (body.publishMode !== undefined && body.publishMode !== null) {
    const mode = String(body.publishMode).trim().toLowerCase();
    if (mode !== "inherit" && mode !== "live" && mode !== "paused" && mode !== "draft" && mode !== "archived") {
      return c.json({ success: false, error: "publishMode must be 'inherit', 'live', 'paused', 'draft', or 'archived'" }, 400);
    }
    publishMode = mode;
  }

  let cutoffsJson = "{}";
  if (body.cutoffs !== undefined) {
    const cutoffs = normalizeCutoffs(body.cutoffs);
    if (!cutoffs) {
      return c.json({ success: false, error: "Cutoffs must contain non-negative numeric General/OBC/SC/ST/EWS values" }, 400);
    }
    cutoffsJson = JSON.stringify(cutoffs);
  }

  if (!name) {
    return c.json({ success: false, error: "Exam name cannot be empty" }, 400);
  }
  if (isNaN(minutes) || minutes < 1 || minutes > 600) {
    return c.json({ success: false, error: "Enter minutes between 1 and 600" }, 400);
  }

  let negText = "0";
  let negValue = 0;
  if (body.negativeMarkingText !== undefined && body.negativeMarkingText !== null) {
    const parsed = parseNegativeMarking(String(body.negativeMarkingText));
    if (!parsed) {
      return c.json({ success: false, error: "Enter like 1/3, 1/4, 0.25 or 0" }, 400);
    }
    negText = parsed.text;
    negValue = parsed.value;
  }

  const db = c.env.DB;

  if (parentExamId) {
    const parent = await db.prepare("SELECT id, parent_exam_id FROM exams WHERE id = ?").bind(parentExamId).first<ExamRow>();
    if (!parent) {
      return c.json({ success: false, error: "Parent exam not found" }, 400);
    }
    if (parent.parent_exam_id && parent.parent_exam_id.trim() !== "") {
      return c.json({ success: false, error: "Parent exam cannot be a sub-exam (only one level of nesting allowed)" }, 400);
    }
  }

  const duplicate = await db
    .prepare("SELECT 1 FROM exams WHERE LOWER(exam_name) = LOWER(?) AND COALESCE(parent_exam_id, '') = ?")
    .bind(name, parentExamId)
    .first();
  if (duplicate) {
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }

  const id = crypto.randomUUID();
  const maxOrder = await db.prepare("SELECT MAX(display_order) as m FROM exams").first<{ m: number | null }>();
  const examCols = await getTableColumns(db, "exams");
  const hasEasyCycleCol = examCols.has("easy_every_n_tests");
  const hasSyllabusOutlineCol = examCols.has("syllabus_outline");
  const hasOfficialSyllabusUrlCol = examCols.has("official_syllabus_url");
  const hasSyllabusHashCol = examCols.has("syllabus_hash");
  const insertCols = [
    "id",
    "exam_name",
    "time_limit_minutes",
    "category",
    "syllabus",
    "test_number",
    "question_count",
    "auto_generation_enabled",
    "auto_gen_time",
    "timezone",
    "generation_prompt",
    "image_url",
    "negative_marking_text",
    "negative_marking_value",
    "parent_exam_id",
    "publish_mode",
    "ai_prompt",
    "ai_language",
    "ai_difficulty",
    "cutoffs_json",
    "auto_gen_count",
    "display_order",
    ...(hasEasyCycleCol ? ["easy_every_n_tests"] : []),
    ...(hasSyllabusOutlineCol ? ["syllabus_outline"] : []),
    ...(hasOfficialSyllabusUrlCol ? ["official_syllabus_url"] : []),
    ...(hasSyllabusHashCol ? ["syllabus_hash"] : []),
  ];
  const insertVals: Array<string | number> = [
    id,
    name,
    minutes,
    category,
    syllabusText,
    testNumber,
    questionCount,
    autoGenEnabled,
    autoGenTime,
    timezone,
    effectivePrompt,
    imageUrl,
    negText,
    negValue,
    parentExamId,
    publishMode,
    effectivePrompt,
    aiLanguage,
    aiDifficulty,
    cutoffsJson,
    autoGenCount,
    (maxOrder?.m ?? -1) + 1,
    ...(hasEasyCycleCol ? [easyEveryNTests] : []),
    ...(hasSyllabusOutlineCol ? [syllabusOutline] : []),
    ...(hasOfficialSyllabusUrlCol ? [officialSyllabusUrl] : []),
    ...(hasSyllabusHashCol ? [initialSyllabusHash] : []),
  ];

  const insertStmt = db
    .prepare(
      `INSERT INTO exams (${insertCols.join(", ")}) VALUES (${insertCols.map(() => "?").join(", ")})`
    )
    .bind(...insertVals);

  const user = c.get("user");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_CREATED",
    description: `Created exam '${name}' (${category})`,
    targetType: "exam",
    targetId: id,
    metadata: { examName: name, category, parentExamId },
  });

  const suppliedTopics = normalizeDiscoveredTopics(body.topics, 30);
  const topicStmts: D1PreparedStatement[] = [];
  if (suppliedTopics.length > 0) {
    try {
      const hasTopicsTable = await db
        .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'exam_topics' LIMIT 1")
        .first();
      if (hasTopicsTable) {
        const nowIso = new Date().toISOString();
        suppliedTopics.forEach((t, idx) => {
          topicStmts.push(
            db
              .prepare(
                `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
              )
              .bind(crypto.randomUUID(), id, t.title, t.unitName, t.weight, idx, nowIso, nowIso)
          );
        });
      }
    } catch {}
  }

  await db.batch([insertStmt, auditStmt, ...topicStmts]);
  await purgeEdgeCache(c, ["/api/exams"]);

  const topicAutoGenScheduled = false;

  return c.json(
    {
      success: true,
      data: {
        id,
        publishMode,
        aiLanguage,
        cutoffs: JSON.parse(cutoffsJson),
        autoGenerationEnabled: autoGenEnabled === 1,
        autoGenTime,
        autoGenCount,
        easyEveryNTests,
        syllabusOutline,
        officialSyllabusUrl,
        syllabusHash: initialSyllabusHash,
        syllabusCheckedAt: 0,
        topicAutoGenScheduled,
      },
    },
    201
  );
});

// PUT /api/exams/reorder - Persist Home & Admin exam display order (Admin)
examRoutes.put("/reorder", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  const rawIds = body && !Array.isArray(body) ? body.orderedIds : null;
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 200 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds.map((id) => String(id).trim())).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 200 unique exam IDs in orderedIds" }, 400);
  }
  const orderedIds = rawIds.map((id) => String(id).trim());
  const db = c.env.DB;
  const { results: existing } = await db.prepare("SELECT id FROM exams").all<{ id: string }>();
  const existingSet = new Set((existing || []).map((r) => r.id));
  if (orderedIds.some((id) => !existingSet.has(id))) {
    return c.json({ success: false, error: "One or more exams do not exist" }, 404);
  }

  const updateStmts = orderedIds.map((examId, idx) =>
    db.prepare("UPDATE exams SET display_order = ? WHERE id = ?").bind(idx, examId)
  );
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAMS_REORDERED",
    description: `Reordered ${orderedIds.length} exam(s)`,
    targetType: "exam",
    targetId: "batch",
    metadata: { count: orderedIds.length },
  });
  await db.batch([...updateStmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({ success: true, data: { orderedIds } });
});

// PUT /api/exams/:id - Full settings update (Admin)
examRoutes.put("/:id", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) return c.json({ success: false, error: "Provide exam settings" }, 400);
  if (body.examName !== undefined && typeof body.examName !== "string") return c.json({ success: false, error: "Provide a nonempty exam name" }, 400);
  const db = c.env.DB;

  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const examName = body.examName !== undefined ? String(body.examName).trim() : existing.exam_name;
  if (!examName) {
    return c.json({ success: false, error: "Exam name cannot be empty" }, 400);
  }

  let minutes = existing.time_limit_minutes;
  if (body.timeLimitMinutes !== undefined && body.timeLimitMinutes !== null) {
    const parsed = Number(body.timeLimitMinutes);
    if (isNaN(parsed) || parsed < 1 || parsed > 600) {
      return c.json({ success: false, error: "Enter minutes between 1 and 600" }, 400);
    }
    minutes = parsed;
  }

  let negText = existing.negative_marking_text || "0";
  let negValue = existing.negative_marking_value ?? 0;
  if (body.negativeMarkingText !== undefined && body.negativeMarkingText !== null) {
    const parsed = parseNegativeMarking(String(body.negativeMarkingText));
    if (!parsed) {
      return c.json({ success: false, error: "Enter like 1/3, 1/4, 0.25 or 0" }, 400);
    }
    negText = parsed.text;
    negValue = parsed.value;
  }

  const testNumber = body.testNumber !== undefined ? String(body.testNumber).trim() : existing.test_number;
  const questionCount = body.questionCount !== undefined ? Number(body.questionCount) : existing.question_count;
  let cutoffsJson = existing.cutoffs_json || "{}";
  if (body.cutoffs !== undefined) {
    const cutoffs = normalizeCutoffs(body.cutoffs);
    if (!cutoffs) return c.json({ success: false, error: "Cutoffs must contain non-negative numeric General/OBC/SC/ST/EWS values" }, 400);
    cutoffsJson = JSON.stringify(cutoffs);
  }
  const autoGenEnabled = body.autoGenEnabled !== undefined
    ? (body.autoGenEnabled ? 1 : 0)
    : (body.autoGenerationEnabled !== undefined ? (body.autoGenerationEnabled ? 1 : 0) : existing.auto_generation_enabled);
  const autoGenTime = body.autoGenTime !== undefined ? String(body.autoGenTime).trim() : existing.auto_gen_time;
  const parsedAutoGenCount = parseAutoGenCount(body.autoGenCount ?? body.auto_gen_count);
  if (!parsedAutoGenCount.valid) {
    return c.json({ success: false, error: "autoGenCount must be an integer between 1 and 10" }, 400);
  }
  const autoGenCount = parsedAutoGenCount.provided
    ? parsedAutoGenCount.value
    : Math.max(1, Math.min(10, Number(existing.auto_gen_count ?? 1) || 1));
  const parsedEasyCycle = parseEasyEveryNTests(body.easyEveryNTests ?? body.easy_every_n_tests);
  if (!parsedEasyCycle.valid) {
    return c.json({ success: false, error: "easyEveryNTests must be 0 or an integer between 2 and 10" }, 400);
  }
  const easyEveryNTests = parsedEasyCycle.provided
    ? parsedEasyCycle.value
    : Number(existing.easy_every_n_tests || 0);
  const hasSyllabusOutlineUpdate = body.syllabusOutline !== undefined || body.syllabus_outline !== undefined;
  const syllabusOutline = hasSyllabusOutlineUpdate
    ? String(body.syllabusOutline ?? body.syllabus_outline ?? "").trim()
    : String(existing.syllabus_outline || "");
  if (syllabusOutline.length > 4000) {
    return c.json({ success: false, error: "syllabusOutline cannot exceed 4000 characters" }, 400);
  }
  const hasSyllabusTextUpdate = body.syllabus !== undefined;
  if (hasSyllabusTextUpdate && typeof body.syllabus !== "string") {
    return c.json({ success: false, error: "syllabus must be a string" }, 400);
  }
  const syllabusText = hasSyllabusTextUpdate
    ? String(body.syllabus).trim()
    : String(existing.syllabus || "");
  if (syllabusText.length > 10_000) {
    return c.json({ success: false, error: "syllabus cannot exceed 10000 characters" }, 400);
  }
  const hasOfficialUrlUpdate = body.officialSyllabusUrl !== undefined || body.official_syllabus_url !== undefined;
  const rawOfficialUrl = body.officialSyllabusUrl !== undefined ? body.officialSyllabusUrl : body.official_syllabus_url;
  const officialUrlCheck = validateOfficialSyllabusUrl(rawOfficialUrl);
  if (hasOfficialUrlUpdate && !officialUrlCheck.valid) {
    return c.json({ success: false, error: officialUrlCheck.error || "Invalid officialSyllabusUrl" }, 400);
  }
  const officialSyllabusUrl = hasOfficialUrlUpdate
    ? officialUrlCheck.url
    : String(existing.official_syllabus_url || "");
  const officialUrlChanged =
    hasOfficialUrlUpdate && officialSyllabusUrl !== String(existing.official_syllabus_url || "");
  const syllabusContentUpdated = hasSyllabusOutlineUpdate || hasSyllabusTextUpdate;
  const syllabusHash = syllabusContentUpdated
    ? await computeStoredSyllabusHash(syllabusText, syllabusOutline)
    : String(existing.syllabus_hash || "");
  const syllabusCheckedAt = officialUrlChanged && !syllabusContentUpdated
    ? 0
    : Number(existing.syllabus_checked_at || 0);
  const syllabusUrl = body.syllabusUrl !== undefined ? String(body.syllabusUrl).trim() : (existing.syllabus_url || "");
  const syllabusFileName = body.syllabusFileName !== undefined ? String(body.syllabusFileName).trim() : (existing.syllabus_file_name || "");
  const hasPromptUpdate = body.generationPrompt !== undefined || body.aiPrompt !== undefined;
  let generationPrompt = String(existing.generation_prompt || "");
  let aiPrompt = String(existing.ai_prompt ?? existing.generation_prompt ?? "");
  if (hasPromptUpdate) {
    if ((body.aiPrompt !== undefined && typeof body.aiPrompt !== "string") ||
        (body.generationPrompt !== undefined && typeof body.generationPrompt !== "string")) {
      return c.json({ success: false, error: "AI prompt must be a string" }, 400);
    }
    const updatedPrompt = String(body.aiPrompt !== undefined ? body.aiPrompt : body.generationPrompt).trim();
    if (updatedPrompt.length > 4000) {
      return c.json({ success: false, error: "AI prompt cannot exceed 4000 characters" }, 400);
    }
    generationPrompt = updatedPrompt;
    aiPrompt = updatedPrompt;
  }
  let aiLanguage = normalizeAiLanguage(existing.ai_language);
  if (body.aiLanguage !== undefined && body.aiLanguage !== null) {
    if (typeof body.aiLanguage !== "string" || !VALID_AI_LANGUAGES.has(body.aiLanguage.trim().toLowerCase())) {
      return c.json({ success: false, error: "aiLanguage must be 'english', 'hindi', or 'bilingual'" }, 400);
    }
    aiLanguage = body.aiLanguage.trim().toLowerCase();
  }
  let aiDifficulty = normalizeAiDifficulty(existing.ai_difficulty);
  if (body.aiDifficulty !== undefined && body.aiDifficulty !== null) {
    if (typeof body.aiDifficulty !== "string" || !VALID_AI_DIFFICULTIES.has(body.aiDifficulty.trim().toLowerCase())) {
      return c.json({ success: false, error: "aiDifficulty must be 'easy', 'medium', 'hard', 'extra_hard', 'mixed', or 'adaptive'" }, 400);
    }
    aiDifficulty = body.aiDifficulty.trim().toLowerCase();
  }
  const hasTopicAutoGenUpdate = body.topicAutoGenEnabled !== undefined || body.topic_auto_gen_enabled !== undefined;
  const topicAutoGenEnabled = hasTopicAutoGenUpdate
    ? ((body.topicAutoGenEnabled ?? body.topic_auto_gen_enabled) ? 1 : 0)
    : Number(existing.topic_auto_gen_enabled || 0);
  const rawTopicQs = body.topicQuestionsPerTest ?? body.topic_questions_per_test;
  const hasTopicQsUpdate = rawTopicQs !== undefined && rawTopicQs !== null && rawTopicQs !== "";
  let topicQuestionsPerTest = Math.max(5, Math.min(50, Number(existing.topic_questions_per_test ?? 20) || 20));
  if (hasTopicQsUpdate) {
    const n = Number(rawTopicQs);
    if (!Number.isInteger(n) || n < 5 || n > 50) {
      return c.json({ success: false, error: "topicQuestionsPerTest must be an integer between 5 and 50" }, 400);
    }
    topicQuestionsPerTest = n;
  }
  const rawTopicSets = body.topicTargetSetsPerTopic ?? body.topic_target_sets_per_topic;
  const hasTopicSetsUpdate = rawTopicSets !== undefined && rawTopicSets !== null && rawTopicSets !== "";
  let topicTargetSetsPerTopic = Math.max(1, Math.min(10, Number(existing.topic_target_sets_per_topic ?? 3) || 3));
  if (hasTopicSetsUpdate) {
    const n = Number(rawTopicSets);
    if (!Number.isInteger(n) || n < 1 || n > 10) {
      return c.json({ success: false, error: "topicTargetSetsPerTopic must be an integer between 1 and 10" }, 400);
    }
    topicTargetSetsPerTopic = n;
  }
  const rawTopicDaily = body.topicDailyCount ?? body.topic_daily_count;
  const hasTopicDailyUpdate = rawTopicDaily !== undefined && rawTopicDaily !== null && rawTopicDaily !== "";
  let topicDailyCount = Math.max(1, Math.min(5, Number(existing.topic_daily_count ?? 1) || 1));
  if (hasTopicDailyUpdate) {
    const n = Number(rawTopicDaily);
    if (!Number.isInteger(n) || n < 1 || n > 5) {
      return c.json({ success: false, error: "topicDailyCount must be an integer between 1 and 5" }, 400);
    }
    topicDailyCount = n;
  }
  const category = body.category !== undefined ? String(body.category).trim() : existing.category;
  const parentExamId = body.parentExamId !== undefined ? String(body.parentExamId).trim() : (existing.parent_exam_id || "");

  let publishMode = existing.publish_mode || "inherit";
  if (body.publishMode !== undefined && body.publishMode !== null) {
    const mode = String(body.publishMode).trim().toLowerCase();
    if (mode !== "inherit" && mode !== "live" && mode !== "paused" && mode !== "draft" && mode !== "archived") {
      return c.json({ success: false, error: "publishMode must be 'inherit', 'live', 'paused', 'draft', or 'archived'" }, 400);
    }
    publishMode = mode;
  }

  if (parentExamId) {
    if (parentExamId === id) {
      return c.json({ success: false, error: "An exam cannot be its own parent" }, 400);
    }
    const parent = await db.prepare("SELECT id, parent_exam_id FROM exams WHERE id = ?").bind(parentExamId).first<ExamRow>();
    if (!parent) {
      return c.json({ success: false, error: "Parent exam not found" }, 400);
    }
    if (parent.parent_exam_id && parent.parent_exam_id.trim() !== "") {
      return c.json({ success: false, error: "Parent exam cannot be a sub-exam (only one level of nesting allowed)" }, 400);
    }
    const hasChildren = await db.prepare("SELECT 1 FROM exams WHERE parent_exam_id = ? LIMIT 1").bind(id).first();
    if (hasChildren) {
      return c.json({ success: false, error: "This exam has sub-exams and cannot become a sub-exam" }, 400);
    }
  }

  const nameChanged = examName.toLowerCase() !== existing.exam_name.toLowerCase();
  const parentChanged = parentExamId !== (existing.parent_exam_id || "");
  if (nameChanged || parentChanged) {
    const duplicate = await db
      .prepare("SELECT 1 FROM exams WHERE LOWER(exam_name) = LOWER(?) AND COALESCE(parent_exam_id, '') = ? AND id != ?")
      .bind(examName, parentExamId, id)
      .first();
    if (duplicate) {
      return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
    }
  }

  // Omitted columns retain their WRITE-time values rather than an earlier snapshot.
  const examCols = await getTableColumns(db, "exams");
  const assignments: string[] = [];
  const values: (string | number)[] = [];
  const add = (column: string, value: string | number, provided: boolean) => {
    if (provided) { assignments.push(`${column} = ?`); values.push(value); }
  };
  add("exam_name", examName, body.examName !== undefined);
  add("time_limit_minutes", minutes, body.timeLimitMinutes != null);
  add("category", category, body.category !== undefined);
  add("test_number", testNumber, body.testNumber !== undefined);
  add("question_count", questionCount, body.questionCount !== undefined);
  add("auto_generation_enabled", autoGenEnabled, body.autoGenEnabled !== undefined || body.autoGenerationEnabled !== undefined);
  const autoGenReenabled = (body.autoGenEnabled !== undefined || body.autoGenerationEnabled !== undefined) && autoGenEnabled === 1;
  add("consecutive_gen_failures", 0, autoGenReenabled && examCols.has("consecutive_gen_failures"));
  add("next_retry_after", 0, autoGenReenabled && examCols.has("next_retry_after"));
  add("topic_auto_gen_enabled", topicAutoGenEnabled, hasTopicAutoGenUpdate && examCols.has("topic_auto_gen_enabled"));
  const topicAutoReenabled = hasTopicAutoGenUpdate && topicAutoGenEnabled === 1;
  add("topic_consecutive_gen_failures", 0, topicAutoReenabled && examCols.has("topic_consecutive_gen_failures"));
  add("topic_next_retry_after", 0, topicAutoReenabled && examCols.has("topic_next_retry_after"));
  add("topic_questions_per_test", topicQuestionsPerTest, hasTopicQsUpdate && examCols.has("topic_questions_per_test"));
  add("topic_target_sets_per_topic", topicTargetSetsPerTopic, hasTopicSetsUpdate && examCols.has("topic_target_sets_per_topic"));
  add("topic_daily_count", topicDailyCount, hasTopicDailyUpdate && examCols.has("topic_daily_count"));
  add("auto_gen_time", autoGenTime, body.autoGenTime !== undefined);
  add("auto_gen_count", autoGenCount, parsedAutoGenCount.provided);
  add("easy_every_n_tests", easyEveryNTests, parsedEasyCycle.provided && examCols.has("easy_every_n_tests"));
  add("syllabus_outline", syllabusOutline, hasSyllabusOutlineUpdate && examCols.has("syllabus_outline"));
  add("syllabus", syllabusText, hasSyllabusTextUpdate && examCols.has("syllabus"));
  add("official_syllabus_url", officialSyllabusUrl, hasOfficialUrlUpdate && examCols.has("official_syllabus_url"));
  add(
    "syllabus_hash",
    syllabusHash,
    (syllabusContentUpdated || officialUrlChanged) && examCols.has("syllabus_hash")
  );
  add("syllabus_checked_at", syllabusCheckedAt, officialUrlChanged && examCols.has("syllabus_checked_at"));
  add("syllabus_url", syllabusUrl, body.syllabusUrl !== undefined);
  add("syllabus_file_name", syllabusFileName, body.syllabusFileName !== undefined);
  add("generation_prompt", generationPrompt, hasPromptUpdate);
  add("ai_prompt", aiPrompt, hasPromptUpdate && examCols.has("ai_prompt"));
  add("ai_language", aiLanguage, body.aiLanguage != null && examCols.has("ai_language"));
  add("ai_difficulty", aiDifficulty, body.aiDifficulty != null && examCols.has("ai_difficulty"));
  add("negative_marking_text", negText, body.negativeMarkingText != null);
  add("negative_marking_value", negValue, body.negativeMarkingText != null);
  add("parent_exam_id", parentExamId, body.parentExamId !== undefined);
  add("publish_mode", publishMode, body.publishMode != null);
  add("cutoffs_json", cutoffsJson, body.cutoffs !== undefined);
  const hasThemeUpdate = body.leaderboardTheme !== undefined || body.leaderboard_theme !== undefined;
  let leaderboardThemeJson = existing.leaderboard_theme || "";
  if (hasThemeUpdate) {
    const rawTheme = body.leaderboardTheme !== undefined ? body.leaderboardTheme : body.leaderboard_theme;
    leaderboardThemeJson = serializeLeaderboardTheme(normalizeLeaderboardTheme(rawTheme));
  }
  add("leaderboard_theme", leaderboardThemeJson, hasThemeUpdate);
  if (!assignments.length) return c.json({ success: false, error: "No editable exam fields provided" }, 400);
  const destination = examDestinationGuard(body.examName !== undefined ? examName : undefined,
    body.parentExamId !== undefined ? parentExamId : undefined);
  const updateStmt = db.prepare(`UPDATE exams SET ${assignments.join(", ")} WHERE id = ? AND ${destination.sql}`)
    .bind(...values, id, ...destination.bindings);
  const user = c.get("user");
  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_EDITED",
    description: `Updated exam '${examName}' (${id})`,
    targetType: "exam", targetId: id,
    metadata: {
      ...(body.examName !== undefined ? { examName } : {}),
      ...(body.category !== undefined ? { category } : {}),
      ...(body.timeLimitMinutes != null ? { minutes } : {}),
      ...(body.publishMode != null ? { publishMode } : {}),
      updatedFields: assignments.map(x => x.split(" ")[0]),
    },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt,
    ...(body.examName !== undefined ? examNameCascades(db, id, examName, auditId) : [])]);
  if (results[0]?.meta?.changes === 0) {
    const exists = await db.prepare("SELECT 1 FROM exams WHERE id = ?").bind(id).first();
    if (!exists) return c.json({ success: false, error: "Exam not found" }, 404);
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) throw new Error("Exam update confirmation unavailable");
  const perExamTestsKey = `/api/generated-tests?examId=${encodeURIComponent(id)}`;
  await purgeEdgeCache(
    c,
    hasThemeUpdate
      ? ["/api/exams", "/api/generated-tests", perExamTestsKey, "/api/leaderboard"]
      : ["/api/exams", "/api/generated-tests", perExamTestsKey]
  );
  return c.json({
    success: true,
    data: {
      officialSyllabusUrl,
      syllabusHash,
      syllabusCheckedAt,
    },
  });
});

// PUT /api/exams/:id/leaderboard-theme - Update or reset per-exam (or multi-selected exams) leaderboard theme override (Admin)
examRoutes.put("/:id/leaderboard-theme", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Provide leaderboard theme settings" }, 400);
  }
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id, exam_name FROM exams WHERE id = ?").bind(id).first<{ id: string; exam_name: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let targetIds: string[] = [id];
  if (body.examIds !== undefined) {
    if (!Array.isArray(body.examIds)) {
      return c.json({ success: false, error: "examIds must be an array of exam IDs" }, 400);
    }
    const dedup = new Set<string>();
    dedup.add(id);
    for (const rawId of body.examIds) {
      if (typeof rawId === "string" && rawId.trim().length > 0 && rawId.trim().length <= 128) {
        dedup.add(rawId.trim());
        if (dedup.size >= 200) break;
      }
    }
    targetIds = Array.from(dedup);
  }

  const resetToGlobal = body.resetToGlobal === true;
  const savedTheme = resetToGlobal
    ? normalizeLeaderboardTheme({})
    : normalizeLeaderboardTheme(body.leaderboardTheme ?? body.leaderboard_theme ?? body);
  const serialized = resetToGlobal ? "" : serializeLeaderboardTheme(savedTheme);

  const placeholders = targetIds.map(() => "?").join(", ");
  const updateStmt = db
    .prepare(`UPDATE exams SET leaderboard_theme = ? WHERE id IN (${placeholders})`)
    .bind(serialized, ...targetIds);
  const user = c.get("user");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_LEADERBOARD_THEME_UPDATED",
    description: resetToGlobal
      ? `Reset leaderboard theme to global default for '${existing.exam_name}'`
      : targetIds.length > 1
        ? `Updated leaderboard theme override for ${targetIds.length} selected exams`
        : `Updated leaderboard theme override for '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
    metadata: { resetToGlobal, leaderboardTheme: savedTheme, examIds: targetIds },
  });
  await runBatch(db, [updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams", "/api/leaderboard"]);
  return c.json({
    success: true,
    data: {
      examId: id,
      examIds: targetIds,
      appliedCount: targetIds.length,
      leaderboardTheme: savedTheme,
      isOverride: hasCustomLeaderboardTheme(savedTheme),
    },
  });
});

// PUT /api/exams/:id/image - Update image URL or base64 (Admin)
examRoutes.put("/:id/image", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({}));
  const imageUrl = String(body.imageUrl || "").trim();
  const db = c.env.DB;

  const updateStmt = db.prepare("UPDATE exams SET image_url = ? WHERE id = ?").bind(imageUrl, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_IMAGE_UPDATED",
    description: `Updated image for exam '${id}'`,
    targetType: "exam",
    targetId: id,
  });

  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({ success: true });
});

// PUT /api/exams/:id/rename - Rename exam with cascading updates (Admin)
examRoutes.put("/:id/rename", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({}));
  // Canonical newName plus compatibility for already-installed Android clients.
  const rawName = body && !Array.isArray(body) && typeof body === "object"
    ? (body.newName !== undefined ? body.newName : body.examName) : undefined;
  if (typeof rawName !== "string" || !rawName.trim()) {
    return c.json({ success: false, error: "Provide a nonempty new exam name" }, 400);
  }
  const newName = rawName.trim();
  const db = c.env.DB;

  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_RENAMED",
    description: `Renamed exam '${id}' to '${newName}'`,
    targetType: "exam",
    targetId: id,
    metadata: { newName },
    // Immediately follows the target UPDATE in this atomic batch.
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const destination = examDestinationGuard(newName);
  const results = await db.batch([
    db.prepare(`UPDATE exams SET exam_name = ? WHERE id = ? AND ${destination.sql}`)
      .bind(newName, id, ...destination.bindings),
    auditStmt,
    ...examNameCascades(db, id, newName, auditId),
  ]);
  if (results[0]?.meta?.changes === 0) {
    const exists = await db.prepare("SELECT 1 FROM exams WHERE id = ?").bind(id).first();
    if (!exists) return c.json({ success: false, error: "Exam not found" }, 404);
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    throw new Error("Exam rename confirmation unavailable");
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);

  return c.json({ success: true });
});

// DELETE /api/exams/:id - Delete exam and associated test data (Admin)
examRoutes.get("/:id/deletion-info", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  if (!await c.env.DB.prepare("SELECT id FROM exams WHERE id = ?").bind(id).first()) return c.json({ success: false, error: "Record not found" }, 404);
  return c.json({ success: true, data: await deletionInfo(c.env.DB, id, 'exam') });
});

examRoutes.post('/:id/unpublish-tests', requirePermission("manage_exams"), async (c) => {
  const db = c.env.DB;
  const id = c.req.param('id') || '';
  if (!id || !await db.prepare('SELECT id FROM exams WHERE id = ?').bind(id).first()) {
    return c.json({ success: false, error: 'Exam not found' }, 404);
  }
  // Keep the existing active-session and saved-attempt data unchanged.
  const pause = db.prepare("UPDATE generated_tests SET status = 'paused' WHERE exam_id = ? AND EXISTS (SELECT 1 FROM exams WHERE id = ?)").bind(id, id);
  const disable = db.prepare('UPDATE exams SET auto_generation_enabled = 0 WHERE id = ?').bind(id);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get('user'), {
    actionType: 'EXAM_TESTS_UNPUBLISHED',
    description: `Unpublished tests and disabled auto generation for exam '${id}'`,
    targetType: 'exam',
    targetId: id,
    condition: { sql: 'changes() = 1', bindings: [] },
  });
  const results = await runBatch(db, [pause, disable, audit]);
  if (results[1]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
    return c.json({ success: false, error: 'Exam changed during unpublication; reload and retry' }, 409);
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({ success: true, message: 'Tests unpublished and automatic generation disabled. History and ongoing sessions preserved.' });
});

examRoutes.delete("/:id", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const res = await cascadeDeleteRecord(db, id, "exam", user);
  if (!res.deleted) {
    return c.json({ success: false, error: "Record not found" }, 404);
  }

  if (res.avatarKeys.length > 0) {
    try { await new AssetStorage(c.env).deleteFiles(res.avatarKeys); } catch {}
  }

  let allSyllabusClean = true;
  const reqId = c.res.headers.get("X-Request-ID");
  for (const path of res.syllabusPaths) {
    if (!await isSyllabusRefStillUsed(db, path) && !await cleanupMedia(c.env, path, reqId)) {
      allSyllabusClean = false;
    }
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  if (!allSyllabusClean) {
    return c.json({ success: true, message: "Exam deleted. Media cleanup was not completed; check System Monitor." });
  }

  return c.json({ success: true });
});


/** Single audited SQL mutation for a syllabus transfer. Never copy entire exam snapshots. */
examRoutes.post("/:id/syllabus/reassign", requirePermission("manage_syllabus"), async (c) => {
  const sourceId = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body) ||
      typeof body.targetExamId !== "string" || typeof body.expectedSyllabusUrl !== "string" ||
      typeof body.expectedSyllabusFileName !== "string") {
    return c.json({ success: false, error: "Provide an exact source syllabus and destination exam" }, 400);
  }
  const targetId = body.targetExamId;
  if (!sourceId || !targetId || sourceId === targetId ||
      sourceId.length > 128 || targetId.length > 128 ||
      sourceId.trim() !== sourceId || targetId.trim() !== targetId ||
      !body.expectedSyllabusUrl.trim() || body.expectedSyllabusUrl.length > 4096 ||
      body.expectedSyllabusFileName.length > 180) {
    return c.json({ success: false, error: "Invalid syllabus source or destination" }, 400);
  }
  const db = c.env.DB;
  const source = await db.prepare(
    "SELECT syllabus_url, syllabus_file_name FROM exams WHERE id = ?"
  ).bind(sourceId).first<{ syllabus_url: string | null; syllabus_file_name: string | null }>();
  if (!source) return c.json({ success: false, error: "Source exam not found" }, 404);
  const url = source.syllabus_url || "";
  const fileName = source.syllabus_file_name || "";
  if (!url || url !== body.expectedSyllabusUrl || fileName !== body.expectedSyllabusFileName) {
    return c.json({ success: false, error: "Source syllabus changed; reload before reassigning" }, 409);
  }

  // Both original rows must exist in the same SQL snapshot. Guard source
  // identity against stale clients and refuse to orphan an occupied target PDF.
  const transferSql = [
    "UPDATE exams SET syllabus_url = CASE WHEN id = ? THEN '' ELSE ? END,",
    "syllabus_file_name = CASE WHEN id = ? THEN '' ELSE ? END",
    "WHERE id IN (?, ?) AND EXISTS (SELECT 1 FROM exams AS src",
    "WHERE src.id = ? AND COALESCE(src.syllabus_url, '') = ?",
    "AND COALESCE(src.syllabus_file_name, '') = ?)",
    "AND EXISTS (SELECT 1 FROM exams AS dst WHERE dst.id = ?",
    "AND COALESCE(dst.syllabus_url, '') = '' AND COALESCE(dst.syllabus_file_name, '') = '')"
  ].join(" ");
  const transfer = db.prepare(transferSql).bind(
    sourceId, url, sourceId, fileName, sourceId, targetId, sourceId, url, fileName, targetId);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "SYLLABUS_REASSIGNED",
    description: "Reassigned syllabus from '" + sourceId + "' to '" + targetId + "'",
    targetType: "exam", targetId,
    metadata: { sourceExamId: sourceId, targetExamId: targetId, fileName },
    condition: { sql: "changes() = 2", bindings: [] },
  });
  const results = await runBatch(db, [transfer, audit]);
  if (results[0]?.success !== true || results[0]?.meta?.changes !== 2 ||
      results[1]?.success !== true || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Syllabus transfer unconfirmed; reload both exams" }, 409);
  }
  return c.json({ success: true, data: {
    sourceExamId: sourceId, targetExamId: targetId,
    syllabusUrl: url, syllabusFileName: fileName,
  } });
});

async function isSyllabusRefStillUsed(db: D1Database, storageRef: string, excludeExamId?: string): Promise<boolean> {
  if (!storageRef) return false;
  try {
    const query = excludeExamId
      ? db.prepare("SELECT syllabus_url FROM exams WHERE id != ? AND syllabus_url != ''").bind(excludeExamId)
      : db.prepare("SELECT syllabus_url FROM exams WHERE syllabus_url != ''");
    const { results } = await query.all<{ syllabus_url?: string }>();
    for (const row of results || []) {
      if (extractSyllabusStorageRef(String(row?.syllabus_url || "")) === storageRef) {
        return true;
      }
    }
  } catch {}
  return false;
}

/** Share a parent exam's attached syllabus PDF to all of its sub-exams cleanly. */
examRoutes.post("/:id/syllabus/share-sub-exams", requirePermission("manage_syllabus"), async (c) => {
  const parentId = c.req.param("id") || "";
  const db = c.env.DB;
  const parent = await db
    .prepare("SELECT id, exam_name, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at FROM exams WHERE id = ?")
    .bind(parentId)
    .first<ExamRow>();
  if (!parent) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const parentUrl = String(parent.syllabus_url || "").trim();
  const parentFileName = String(parent.syllabus_file_name || "").trim();
  if (!parentUrl && !parentFileName) {
    return c.json({ success: false, error: "Upload a syllabus PDF on the parent exam first" }, 400);
  }
  const { results: subExams } = await db
    .prepare("SELECT id FROM exams WHERE parent_exam_id = ?")
    .bind(parentId)
    .all<{ id: string }>();
  const children = subExams || [];
  if (children.length === 0) {
    return c.json({ success: false, error: "This exam has no sub-exams to share with" }, 400);
  }

  const ref = extractSyllabusStorageRef(parentUrl);
  const sizeBytes = Number(parent.syllabus_size_bytes || 0);
  const uploadedAt = resolveSyllabusUploadedAt(parent) || Date.now();
  const stmts: D1PreparedStatement[] = children.map((child) => {
    const childUrl = ref
      ? `/api/exams/${encodeURIComponent(child.id)}/syllabus?k=${encodeURIComponent(ref)}&v=${uploadedAt}`
      : parentUrl;
    return db
      .prepare("UPDATE exams SET syllabus_url = ?, syllabus_file_name = ?, syllabus_size_bytes = ?, syllabus_uploaded_at = ? WHERE id = ?")
      .bind(childUrl, parentFileName || "syllabus.pdf", sizeBytes, uploadedAt, child.id);
  });
  const { stmt: auditStmt } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "SYLLABUS_SHARED_TO_SUB_EXAMS",
    description: `Shared syllabus '${parentFileName || "syllabus.pdf"}' from '${parent.exam_name}' to ${children.length} sub-exam(s)`,
    targetType: "exam",
    targetId: parentId,
    metadata: { sharedCount: children.length, fileName: parentFileName },
  });
  await db.batch([...stmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({ success: true, data: { sharedCount: children.length, syllabusFileName: parentFileName } });
});

function extractSyllabusStorageRef(rawUrl: string): string {
  const value = String(rawUrl || "").trim();
  if (!value) return "";
  if (value.startsWith("tg:")) return value;
  if (value.startsWith("r2://")) return value.slice("r2://".length).replace(/^\/+/, "");
  if (value.includes("/syllabus")) {
    try {
      const parsed = new URL(value, "https://eve.local");
      const keyParam = parsed.searchParams.get("k");
      if (keyParam && (keyParam.startsWith("tg:") || keyParam.startsWith("syllabi/"))) {
        return keyParam;
      }
    } catch {}
  }
  return "";
}

// GET /api/exams/:id/syllabus - Public cached proxy for exam syllabus PDF
examRoutes.get("/:id/syllabus", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db
    .prepare("SELECT syllabus_url, syllabus_file_name FROM exams WHERE id = ?")
    .bind(id)
    .first<{ syllabus_url?: string; syllabus_file_name?: string }>();
  if (!row) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const storageRef =
    extractSyllabusStorageRef(String(row.syllabus_url || "")) ||
    extractSyllabusStorageRef(c.req.url);
  if (!storageRef) {
    return c.json({ success: false, error: "Syllabus PDF not found" }, 404);
  }
  const safeName = safeSyllabusFilename(row.syllabus_file_name || "syllabus.pdf").replace(/"/g, "");
  return serveCachedStorageMedia(c, storageRef, {
    notFoundMessage: "Syllabus media unavailable",
    fallbackContentType: "application/pdf",
    contentDisposition: `inline; filename="${safeName}"`,
  });
});

// POST /api/exams/:id/syllabus - Upload syllabus PDF (Admin)
examRoutes.post("/:id/syllabus", requirePermission("manage_syllabus"), async (c) => {
  const id = c.req.param("id") || "";
  const contentType = c.req.header("content-type") || "";
  const db = c.env.DB;
  const existingExam = await db
    .prepare("SELECT id, exam_name, syllabus, syllabus_outline, syllabus_hash FROM exams WHERE id = ?")
    .bind(id)
    .first<ExamRow>();
  if (!id || !existingExam) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let fileName = "syllabus.pdf";
  let pdfBytes: ArrayBuffer;

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const file = formData.get("file") as File | null;
    if (!file) {
      return c.json({ success: false, error: "No file provided in form-data" }, 400);
    }
    fileName = file.name || "syllabus.pdf";
    pdfBytes = await file.arrayBuffer();
  } else if (contentType.includes("application/pdf") || contentType.includes("application/octet-stream")) {
    fileName = c.req.header("x-file-name") || "syllabus.pdf";
    pdfBytes = await c.req.arrayBuffer();
  } else {
    // Alternatively accept base64 JSON payload
    const body = await c.req.json().catch(() => ({}));
    if (!body.base64) {
      return c.json({ success: false, error: "Expected PDF file upload or base64 payload" }, 400);
    }
    fileName = String(body.fileName || "syllabus.pdf");
    if (typeof body.base64 !== "string" ||
        body.base64.length > Math.ceil(20 * 1024 * 1024 * 4 / 3) + 4) {
      return c.json({ success: false, error: "Invalid or oversized PDF payload" }, 400);
    }
    let binary: string;
    try { binary = atob(body.base64); }
    catch { return c.json({ success: false, error: "Invalid PDF encoding" }, 400); }
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    pdfBytes = bytes.buffer;
  }

  // Reject malformed/oversized bytes before uploading any remote object.
  if (!validSyllabusPdf(new Uint8Array(pdfBytes))) {
    return c.json({ success: false, error: "Invalid PDF document or exceeds 20MB limit" }, 400);
  }
  fileName = safeSyllabusFilename(fileName);

  const storage = new AssetStorage(c.env);
  // Non-user-controlled keys avoid path injection and timestamp collisions.
  const path = `syllabi/${crypto.randomUUID()}.pdf`;
  const storedLocation = await storage.uploadFile(path, pdfBytes, "application/pdf");
  const uploadedAt = Date.now();
  const syllabusSizeBytes = pdfBytes.byteLength;
  const refForUrl = storedLocation.startsWith("tg:") ? storedLocation : path;
  const downloadUrl = `/api/exams/${encodeURIComponent(id)}/syllabus?k=${encodeURIComponent(refForUrl)}&v=${uploadedAt}`;

  const examCols = await getTableColumns(db, "exams");
  const ingestResult = await extractTextFromPdfBytes(new Uint8Array(pdfBytes))
    .catch(() => ({ text: "", method: "sparse" as const, extractedChars: 0 }));
  const shouldWriteOutline = ingestResult.extractedChars >= 40 && examCols.has("syllabus_outline");
  const nextSyllabusOutline = shouldWriteOutline
    ? ingestResult.text
    : String(existingExam.syllabus_outline || "");
  const nextSyllabusHash = shouldWriteOutline
    ? await computeStoredSyllabusHash(String(existingExam.syllabus || ""), nextSyllabusOutline)
    : String(existingExam.syllabus_hash || "");

  const updateSets = [
    "syllabus_url = ?",
    "syllabus_file_name = ?",
    "syllabus_size_bytes = ?",
    "syllabus_uploaded_at = ?",
  ];
  const updateBinds: (string | number)[] = [downloadUrl, fileName, syllabusSizeBytes, uploadedAt];
  if (shouldWriteOutline) {
    updateSets.push("syllabus_outline = ?");
    updateBinds.push(nextSyllabusOutline);
  }
  if (shouldWriteOutline && examCols.has("syllabus_hash")) {
    updateSets.push("syllabus_hash = ?");
    updateBinds.push(nextSyllabusHash);
  }
  const updateStmt = db
    .prepare(`UPDATE exams SET ${updateSets.join(", ")} WHERE id = ?`)
    .bind(...updateBinds, id);

  const user = c.get("user");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "SYLLABUS_UPDATED",
    description: `Uploaded syllabus '${fileName}' for exam '${id}'`,
    targetType: "exam",
    targetId: id,
    metadata: {
      fileName,
      syllabusSizeBytes,
      uploadedAt,
      extractedChars: ingestResult.extractedChars,
      ingestMethod: ingestResult.method,
    },
  });

  try {
    const results = await db.batch([updateStmt, auditStmt]);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      throw new Error("Exam changed before syllabus upload was confirmed");
    }
  } catch {
    // Remote upload can succeed before D1 rejects the mutation.
    // Existing cleanup monitor records any failed compensation.
    await cleanupMedia(c.env, refForUrl, c.res.headers.get("X-Request-ID"));
    return c.json({ success: false, error: "Syllabus not linked; verify exam state before retrying" }, 409);
  }

  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({
    success: true,
    data: {
      syllabusUrl: downloadUrl,
      syllabusFileName: fileName,
      syllabusSizeBytes,
      syllabusUploadedAt: uploadedAt,
      syllabusOutline: nextSyllabusOutline,
      syllabusHash: nextSyllabusHash,
      extractedChars: ingestResult.extractedChars,
      ingestMethod: ingestResult.method,
    },
  });
});

// DELETE /api/exams/:id/syllabus - Remove syllabus PDF (Admin)
examRoutes.delete("/:id/syllabus", requirePermission("manage_syllabus"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const exam = await db.prepare("SELECT syllabus_url FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!exam) return c.json({ success: false, error: 'Exam not found' }, 404);

  const updateStmt = db
    .prepare("UPDATE exams SET syllabus_url = '', syllabus_file_name = '', syllabus_size_bytes = 0, syllabus_uploaded_at = 0 WHERE id = ?")
    .bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "SYLLABUS_DELETED",
    description: `Removed syllabus for exam '${id}'`,
    targetType: "exam",
    targetId: id,
  });

  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);

  const path = extractSyllabusStorageRef(String(exam.syllabus_url || ""));
  if (path && !await isSyllabusRefStillUsed(db, path, id) && !await cleanupMedia(c.env, path, c.res.headers.get('X-Request-ID'))) {
    return c.json({ success: true, message: 'Syllabus removed from the exam. Media cleanup was not completed; check System Monitor.' });
  }
  return c.json({ success: true });
});

async function getExamColumnNames(db: D1Database): Promise<Set<string>> {
  return getTableColumns(db, "exams");
}

function extractExamAvatarKey(rawUrl: string): string {
  return extractStorageAvatarKey(rawUrl, "exam-avatars/");
}

// GET /api/exams/:id/avatar - Public asset reader for R2/Worker-hosted exam avatars
examRoutes.get("/:id/avatar", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!row) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const storedUrl = String(row.avatar_url || row.image_url || "").trim();
  return serveStoredAvatarResponse(c, storedUrl, "exam-avatars/");
});

// POST /api/exams/:id/avatar - Set uploaded photo/GIF/WebP OR emoji+color avatar (Admin)
examRoutes.post("/:id/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const cols = await getExamColumnNames(db);
  const hasAvatarUrl = cols.has("avatar_url");
  const hasAvatarEmoji = cols.has("avatar_emoji");
  const hasAvatarColor = cols.has("avatar_color");
  const oldKey = extractExamAvatarKey(String(existing.avatar_url || existing.image_url || ""));

  const parsedPayload = await parseAvatarUploadPayload(c);
  if (parsedPayload.error) {
    return c.json({ success: false, error: parsedPayload.error }, 400);
  }
  const { imageBytes, declaredMime, parsedBody } = parsedPayload;

  const storage = new AssetStorage(c.env);

  // Branch 1: Image/GIF/WebP upload
  if (imageBytes !== null) {
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }

    const storagePath = `exam-avatars/${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, imageBytes, detected.mime);
    const cleanupRef = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    const avatarUrl = buildAvatarProxyUrl(
      `/api/exams/${encodeURIComponent(id)}/avatar`,
      storagePath,
      storedLocation
    );

    const headerEmoji = extractAvatarEmojiFromRequest(c, parsedPayload.parsedBody);

    const sets: string[] = ["image_url = ?"];
    const binds: Array<string | number | null> = [avatarUrl];
    if (hasAvatarUrl) {
      sets.push("avatar_url = ?");
      binds.push(avatarUrl);
    }
    if (hasAvatarEmoji) {
      sets.push("avatar_emoji = ?");
      binds.push(headerEmoji);
    }
    if (hasAvatarColor) {
      sets.push("avatar_color = NULL");
    }
    binds.push(id);

    const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "EXAM_AVATAR_UPDATED",
      description: `Uploaded ${detected.ext.toUpperCase()} avatar for exam '${existing.exam_name}'`,
      targetType: "exam",
      targetId: id,
      metadata: { mode: headerEmoji ? "animated_emoji" : "image", mime: detected.mime, avatarEmoji: headerEmoji },
    });

    try {
      const results = await db.batch([updateStmt, auditStmt]);
      if ((results[0]?.meta?.changes ?? 0) !== 1) {
        throw new Error("Exam update not confirmed");
      }
    } catch {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
      return c.json({ success: false, error: "Could not save exam avatar; please retry" }, 409);
    }

    if (oldKey && oldKey !== cleanupRef) {
      try { await storage.deleteFiles([oldKey]); } catch {}
    }

    await purgeEdgeCache(c, ["/api/exams"]);
    return c.json({
      success: true,
      data: {
        avatarUrl,
        avatarEmoji: headerEmoji,
        avatarColor: null,
      },
    });
  }

  // Branch 2: Emoji / Color Avatar
  if (!hasAvatarEmoji && !hasAvatarColor) {
    return c.json({ success: false, error: "Exam avatar emoji columns require migration 0033 first" }, 503);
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
    return c.json({ success: false, error: "Provide avatarEmoji or avatarColor (use DELETE to reset)" }, 400);
  }

  const preserveAvatarUrl = parsedBody?.preserveAvatarUrl === true;
  const sets: string[] = [];
  const binds: Array<string | number | null> = [];
  if (!preserveAvatarUrl) {
    sets.push("image_url = ''");
    if (hasAvatarUrl) {
      sets.push("avatar_url = ''");
    }
  }
  if (hasAvatarEmoji) {
    sets.push("avatar_emoji = ?");
    binds.push(emojiRaw);
  }
  if (hasAvatarColor && (!preserveAvatarUrl || parsedBody?.avatarColor !== undefined)) {
    sets.push("avatar_color = ?");
    binds.push(avatarColor);
  }
  if (sets.length === 0) {
    return c.json({ success: false, error: "Nothing to update on exam avatar" }, 400);
  }
  binds.push(id);

  const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_AVATAR_UPDATED",
    description: `Set emoji/color avatar for exam '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
    metadata: { mode: "emoji", avatarEmoji: emojiRaw, avatarColor, preserveAvatarUrl },
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);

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

// DELETE /api/exams/:id/avatar - Reset exam avatar back to default initials (Admin)
examRoutes.delete("/:id/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const cols = await getExamColumnNames(db);
  const oldKey = extractExamAvatarKey(String(existing.avatar_url || existing.image_url || ""));

  const sets: string[] = ["image_url = ''"];
  if (cols.has("avatar_url")) sets.push("avatar_url = ''");
  if (cols.has("avatar_emoji")) sets.push("avatar_emoji = ''");
  if (cols.has("avatar_color")) sets.push("avatar_color = NULL");

  const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_AVATAR_DELETED",
    description: `Reset avatar for exam '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);

  if (oldKey) {
    try { await new AssetStorage(c.env).deleteFiles([oldKey]); } catch {}
  }

  return c.json({
    success: true,
    data: {
      avatarUrl: "",
      avatarEmoji: "",
      avatarColor: null,
    },
  });
});

// GET /api/exams/:id/tests/avatar - Public asset reader for bulk-applied mock test avatars
examRoutes.get("/:id/tests/avatar", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(id).first<{ id: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  return serveStoredAvatarResponse(c, "", "generated-test-avatars/");
});

const VALID_AVATAR_PLAYBACK_MODES = new Set(["loop", "1x", "2x", "3x", "off"]);

export function applyAvatarPlaybackMode(rawDescriptor: string, playbackMode: string): string | null {
  const trimmed = String(rawDescriptor || "").trim();
  if (!trimmed.startsWith("tg_anim:") && !trimmed.startsWith("tg_anim_st:")) {
    return null;
  }
  const pipeIdx = trimmed.lastIndexOf("|");
  const base = pipeIdx > 0 ? trimmed.slice(0, pipeIdx).trim() : trimmed;
  if (!base.startsWith("tg_anim:") && !base.startsWith("tg_anim_st:")) {
    return null;
  }
  const norm = String(playbackMode || "").trim().toLowerCase();
  if (!VALID_AVATAR_PLAYBACK_MODES.has(norm)) {
    return null;
  }
  if (norm === "loop") {
    return base.slice(0, 128);
  }
  const suffix = `|${norm}`;
  const maxBase = 128 - suffix.length;
  let trimmedBase = base.length > maxBase ? base.slice(0, Math.max(0, maxBase)) : base;
  if (base.length > maxBase && trimmedBase.lastIndexOf(",") > trimmedBase.lastIndexOf(":")) {
    trimmedBase = trimmedBase.slice(0, trimmedBase.lastIndexOf(","));
  }
  return `${trimmedBase}${suffix}`;
}

// POST /api/exams/:id/tests/avatar - Bulk apply an avatar/animated emoji or playback mode to all mock tests of an exam (Admin)
examRoutes.post("/:id/tests/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const parsedPayload = await parseAvatarUploadPayload(c);
  if (parsedPayload.error) {
    return c.json({ success: false, error: parsedPayload.error }, 400);
  }
  const { imageBytes, declaredMime, parsedBody } = parsedPayload;
  const rawPlayback =
    parsedBody?.playbackMode !== undefined && parsedBody?.playbackMode !== null
      ? String(parsedBody.playbackMode).trim()
      : String(c.req.header("x-eve-avatar-playback-mode") || "").trim();
  let requestedPlaybackMode: string | null = null;
  if (rawPlayback !== "") {
    const lowerPlayback = rawPlayback.toLowerCase();
    if (!VALID_AVATAR_PLAYBACK_MODES.has(lowerPlayback)) {
      return c.json({ success: false, error: "playbackMode must be 'loop', '1x', '2x', '3x', or 'off'" }, 400);
    }
    requestedPlaybackMode = lowerPlayback;
  }

  const storage = new AssetStorage(c.env);

  let nextAvatarUrl = "";
  let nextAvatarEmoji = "";
  let nextAvatarColor: number | null = null;
  let mode = "emoji";
  let cleanupRef = "";

  const sets: string[] = [];
  const binds: Array<string | number | null> = [];

  if (imageBytes !== null) {
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }
    const storagePath = `generated-test-avatars/exam-${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, imageBytes, detected.mime);
    cleanupRef = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    nextAvatarUrl = buildAvatarProxyUrl(
      `/api/exams/${encodeURIComponent(id)}/tests/avatar`,
      storagePath,
      storedLocation
    );
    nextAvatarEmoji = extractAvatarEmojiFromRequest(c, parsedBody);
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    nextAvatarColor = null;
    mode = nextAvatarEmoji ? "animated_emoji" : "image";

    sets.push("avatar_url = ?", "avatar_emoji = ?", "avatar_color = NULL");
    binds.push(nextAvatarUrl, nextAvatarEmoji);
  } else if (parsedBody?.copyFromExam === true) {
    nextAvatarUrl = String(existing.avatar_url || existing.image_url || "").trim();
    nextAvatarEmoji = String(existing.avatar_emoji || "").trim();
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    nextAvatarColor = existing.avatar_color !== undefined && existing.avatar_color !== null
      ? Number(existing.avatar_color)
      : null;
    if (!nextAvatarUrl && !nextAvatarEmoji && nextAvatarColor === null) {
      return c.json({ success: false, error: "This exam does not have a custom DP set yet" }, 400);
    }
    mode = "copy_from_exam";
    sets.push("avatar_url = ?", "avatar_emoji = ?", "avatar_color = ?");
    binds.push(nextAvatarUrl, nextAvatarEmoji, nextAvatarColor);
  } else {
    const emojiRaw = typeof parsedBody?.avatarEmoji === "string" ? parsedBody.avatarEmoji.trim() : "";
    if (emojiRaw.length > 128) {
      return c.json({ success: false, error: "avatarEmoji must be 128 characters or fewer" }, 400);
    }
    let hasColorInput = false;
    if (parsedBody?.avatarColor !== undefined && parsedBody.avatarColor !== null && parsedBody.avatarColor !== "") {
      const num = Number(parsedBody.avatarColor);
      if (!Number.isInteger(num) || num < 0 || num > 31) {
        return c.json({ success: false, error: "avatarColor must be an integer between 0 and 31" }, 400);
      }
      nextAvatarColor = num;
      hasColorInput = true;
    }

    if (!emojiRaw && !hasColorInput && requestedPlaybackMode) {
      const { results: testRows } = await db
        .prepare("SELECT id, avatar_emoji FROM generated_tests WHERE exam_id = ?")
        .bind(id)
        .all<{ id: string; avatar_emoji?: string }>();
      const rows = testRows || [];
      const updateStmts: D1PreparedStatement[] = [];
      for (const row of rows) {
        const patched = applyAvatarPlaybackMode(String(row.avatar_emoji || ""), requestedPlaybackMode);
        if (patched !== null) {
          updateStmts.push(
            db.prepare("UPDATE generated_tests SET avatar_emoji = ? WHERE id = ? AND exam_id = ?")
              .bind(patched, row.id, id)
          );
        }
      }
      let updatedCount = 0;
      try {
        if (updateStmts.length > 0) {
          const updateResults = await db.batch(updateStmts);
          for (const res of updateResults) {
            updatedCount += Number(res?.meta?.changes ?? 0);
          }
        }
        const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
          actionType: "EXAM_TESTS_BULK_AVATAR_UPDATED",
          description: `Bulk updated DP animation playback (${requestedPlaybackMode}) on ${updatedCount} animated mock test(s) of '${existing.exam_name}'`,
          targetType: "exam",
          targetId: id,
          metadata: {
            mode: "playback",
            playbackMode: requestedPlaybackMode,
            updatedCount,
            totalTests: rows.length,
          },
        });
        await db.batch([auditStmt]);
      } catch {
        return c.json({ success: false, error: "Could not update mock test DP playback; please retry" }, 500);
      }
      await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
      return c.json({
        success: true,
        data: {
          updatedCount,
          totalTests: rows.length,
          playbackMode: requestedPlaybackMode,
        },
      });
    }

    if (!emojiRaw && nextAvatarColor === null) {
      return c.json({ success: false, error: "Provide copyFromExam, playbackMode, avatar image, avatarEmoji, or avatarColor" }, 400);
    }
    const preserveAvatarUrl = parsedBody?.preserveAvatarUrl === true;
    nextAvatarEmoji = emojiRaw;
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    if (!preserveAvatarUrl) {
      sets.push("avatar_url = ''");
    }
    sets.push("avatar_emoji = ?");
    binds.push(nextAvatarEmoji);
    if (!preserveAvatarUrl || parsedBody?.avatarColor !== undefined) {
      sets.push("avatar_color = ?");
      binds.push(nextAvatarColor);
    }
  }

  if (sets.length === 0) {
    if (cleanupRef) {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
    }
    return c.json({ success: false, error: "Nothing to update on mock test avatars" }, 400);
  }

  binds.push(id);
  const updateStmt = db.prepare(`UPDATE generated_tests SET ${sets.join(", ")} WHERE exam_id = ?`).bind(...binds);
  let updatedCount = 0;
  try {
    const updateRes = await updateStmt.run();
    updatedCount = Number(updateRes?.meta?.changes ?? 0);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "EXAM_TESTS_BULK_AVATAR_UPDATED",
      description: `Bulk applied DP (${mode}) to ${updatedCount} mock test(s) of '${existing.exam_name}'`,
      targetType: "exam",
      targetId: id,
      metadata: {
        mode,
        updatedCount,
        avatarEmoji: nextAvatarEmoji,
        avatarColor: nextAvatarColor,
        hasAvatarUrl: Boolean(nextAvatarUrl),
      },
    });
    await db.batch([auditStmt]);
  } catch {
    if (cleanupRef) {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
    }
    return c.json({ success: false, error: "Could not bulk update mock test avatars; please retry" }, 500);
  }

  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({
    success: true,
    data: {
      updatedCount,
      avatarUrl: nextAvatarUrl,
      avatarEmoji: nextAvatarEmoji,
      avatarColor: nextAvatarColor,
    },
  });
});

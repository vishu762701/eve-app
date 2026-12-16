// ============================================================================
// Unified Delta-Sync Endpoint (GET /api/sync)
// Single-roundtrip catalog + user attempt/session state with version fast-path.
// Strictly omits questions_json and answer keys to preserve answer secrecy.
// ============================================================================

import { Hono } from "hono";
import { getAdminPermissions } from "../auth";
import {
  AttemptAnswerRow,
  AttemptRow,
  AttemptSessionRow,
  AuthUser,
  EmojiPlacementPublic,
  Env,
  ExamRow,
  GeneratedTestRow,
} from "../types";
import { getReadDb } from "../util/d1Session";
import { normalizeTestKind } from "../util/questionValidation";
import { getActiveEmojiPlacements } from "./emoji";
import { canViewExamPrompts, mapExamRow } from "./exams";

export const syncRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

async function sha256Hex(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function computeSyncVersion(
  db: D1Database,
  userId: string,
  canManageTests: boolean,
  includeAdminPrompts: boolean
): Promise<string> {
  const testsWhere = canManageTests ? "" : "WHERE status IN ('live', 'published')";

  const [
    examsRes,
    testsRes,
    pinsRes,
    attemptsRes,
    sessionsRes,
    emojiRes,
    topicsRes,
  ] = await Promise.all([
    db
      .prepare(
        `SELECT id, exam_name, COALESCE(publish_mode, 'inherit') AS pm, test_number,
                question_count, time_limit_minutes, COALESCE(negative_marking_text, '0') AS nm,
                COALESCE(parent_exam_id, '') AS pid, COALESCE(display_order, 0) AS dord,
                COALESCE(last_generation_time, 0) AS lgt,
                COALESCE(avatar_url, image_url, '') AS av, COALESCE(avatar_emoji, '') AS aem,
                COALESCE(ai_language, '') AS ail, COALESCE(official_syllabus_url, '') AS osu,
                COALESCE(syllabus_hash, '') AS sh
         FROM exams
         ORDER BY id ASC`
      )
      .all<Record<string, unknown>>(),
    db
      .prepare(
        `SELECT id, exam_id, status, COALESCE(test_kind, 'full') AS tk,
                COALESCE(topic_id, '') AS tid, COALESCE(review_status, '') AS rs,
                generated_at, question_count, COALESCE(title, '') AS title,
                COALESCE(available_from, 0) AS af, COALESCE(time_limit_minutes, 0) AS tlm
         FROM generated_tests ${testsWhere}
         ORDER BY id ASC`
      )
      .all<Record<string, unknown>>(),
    db
      .prepare("SELECT exam_id, COALESCE(pinned_at, 0) AS pa FROM pinned_exams WHERE user_id = ? ORDER BY exam_id ASC")
      .bind(userId)
      .all<Record<string, unknown>>(),
    db
      .prepare("SELECT id, exam_id, timestamp, score, COALESCE(counted, 1) AS c FROM attempts WHERE user_id = ? ORDER BY id ASC")
      .bind(userId)
      .all<Record<string, unknown>>(),
    db
      .prepare(
        `SELECT exam_key, COALESCE(status, 'RUNNING') AS st, started_at,
                COALESCE(last_resumed_at, 0) AS lra,
                COALESCE(accumulated_active_seconds, 0) AS aas
         FROM attempt_sessions
         WHERE user_id = ? AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
         ORDER BY exam_key ASC`
      )
      .bind(userId)
      .all<Record<string, unknown>>(),
    db
      .prepare("SELECT id, slot_type, target_id, item_id, updated_at FROM emoji_placements ORDER BY id ASC")
      .all<Record<string, unknown>>()
      .catch(() => ({ results: [] as Record<string, unknown>[] })),
    db
      .prepare("SELECT id, exam_id, title FROM exam_topics ORDER BY id ASC")
      .all<Record<string, unknown>>()
      .catch(() => ({ results: [] as Record<string, unknown>[] })),
  ]);

  const fingerprint = JSON.stringify({
    role: canManageTests ? "mgr" : includeAdminPrompts ? "adm" : "stu",
    e: examsRes.results || [],
    t: testsRes.results || [],
    p: pinsRes.results || [],
    a: attemptsRes.results || [],
    s: sessionsRes.results || [],
    em: emojiRes.results || [],
    tp: topicsRes.results || [],
  });

  const hash = await sha256Hex(fingerprint);
  return `v1:${hash.slice(0, 32)}`;
}

// GET /api/sync?sinceVersion=...
syncRoutes.get("/", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const sinceVersion = String(c.req.query("sinceVersion") || "").trim();

  const [includeAdminPrompts, adminPerms] = await Promise.all([
    canViewExamPrompts(db, user, c.env),
    user.isAdmin && user.email
      ? getAdminPermissions(db, user.email, c.env).catch(() => null)
      : Promise.resolve(null),
  ]);
  const canManageTests = Boolean(
    user.isAdmin && adminPerms?.rights.includes("manage_generated_tests")
  );

  const version = await computeSyncVersion(db, user.uid, canManageTests, includeAdminPrompts);
  if (sinceVersion && sinceVersion === version) {
    return c.json({
      success: true,
      unchanged: true,
      version,
    });
  }

  const testsWhere = canManageTests ? "" : "WHERE status IN ('live', 'published')";

  const [
    examsResult,
    placementsResult,
    bankCountsResult,
    topicCountsResult,
    testsResult,
    topicsResult,
    pinsResult,
    attemptsResult,
    answersResult,
    sessionsResult,
  ] = await Promise.all([
    db.prepare("SELECT * FROM exams ORDER BY display_order ASC, exam_name ASC").all<ExamRow>(),
    getActiveEmojiPlacements(db, c.env).catch(() => ({
      examPlacements: new Map<string, EmojiPlacementPublic>(),
      categoryPlacements: {} as Record<string, EmojiPlacementPublic>,
    })),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .catch(() => ({ results: [] as Array<{ exam_id: string; cnt: number }> })),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM exam_topics GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .catch(() => ({ results: [] as Array<{ exam_id: string; cnt: number }> })),
    // Strictly select metadata columns only — NEVER select questions_json.
    db
      .prepare(
        `SELECT id, exam_id, exam_name, test_number, title, generated_at, status,
                question_count, available_from, avatar_url, avatar_emoji, avatar_color,
                test_kind, topic_id, cycle_tag, review_status, review_note, time_limit_minutes
         FROM generated_tests ${testsWhere}
         ORDER BY generated_at ASC`
      )
      .all<Omit<GeneratedTestRow, "questions_json">>(),
    db
      .prepare("SELECT id, title FROM exam_topics")
      .all<{ id: string; title: string }>()
      .catch(() => ({ results: [] as Array<{ id: string; title: string }> })),
    db
      .prepare("SELECT exam_id FROM pinned_exams WHERE user_id = ?")
      .bind(user.uid)
      .all<{ exam_id: string }>(),
    db
      .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC")
      .bind(user.uid)
      .all<AttemptRow>(),
    db
      .prepare(
        `SELECT aa.*
         FROM attempt_answers aa
         JOIN attempts a ON a.id = aa.attempt_id
         WHERE a.user_id = ?
         ORDER BY aa.question_number ASC`
      )
      .bind(user.uid)
      .all<AttemptAnswerRow>(),
    // Strictly select session metadata only — NEVER select attempt_sessions.questions_json.
    db
      .prepare(
        `SELECT exam_key, started_at, time_limit_seconds, accumulated_active_seconds,
                status, last_resumed_at, session_instance_id
         FROM attempt_sessions
         WHERE user_id = ?
           AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
         ORDER BY COALESCE(NULLIF(last_resumed_at, 0), started_at) DESC`
      )
      .bind(user.uid)
      .all<AttemptSessionRow>(),
  ]);

  const bankCountMap = new Map<string, number>();
  for (const qRow of bankCountsResult.results || []) {
    if (qRow?.exam_id) bankCountMap.set(qRow.exam_id, Number(qRow.cnt || 0));
  }
  const topicCountMap = new Map<string, number>();
  const topicTitleMap = new Map<string, string>();
  for (const tRow of topicCountsResult.results || []) {
    if (tRow?.exam_id) topicCountMap.set(tRow.exam_id, Number(tRow.cnt || 0));
  }
  for (const tr of topicsResult.results || []) {
    if (tr?.id) topicTitleMap.set(tr.id, String(tr.title || ""));
  }

  const exams = (examsResult.results || []).map((r) =>
    mapExamRow(
      r,
      placementsResult.examPlacements.get(r.id),
      bankCountMap.get(r.id) ?? 0,
      topicCountMap.get(r.id) ?? 0,
      includeAdminPrompts
    )
  );

  const tests = (testsResult.results || []).map((r) => {
    const topicId = String(r.topic_id || "").trim();
    const testKind = normalizeTestKind(r.test_kind, topicId);
    return {
      validationError: "",
      id: r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      testNumber: r.test_number,
      title: r.title,
      generatedAt: r.generated_at,
      status: r.status,
      questionCount: Number(r.question_count || 0),
      availableFrom: r.available_from || 0,
      avatarUrl: String(r.avatar_url || "").trim(),
      avatarEmoji: String(r.avatar_emoji || "").trim(),
      avatarColor: typeof r.avatar_color === "number" ? r.avatar_color : null,
      testKind,
      topicId,
      topicTitle: topicId ? topicTitleMap.get(topicId) || "" : "",
      cycleTag: String(r.cycle_tag || ""),
      reviewStatus: String(r.review_status || ""),
      reviewNote: String(r.review_note || ""),
      timeLimitMinutes: Number(r.time_limit_minutes || 0),
      questions: [],
    };
  });

  const pinnedExamIds = (pinsResult.results || []).map((r) => r.exam_id);

  const answersByAttempt = new Map<string, any[]>();
  for (const ans of answersResult.results || []) {
    let list = answersByAttempt.get(ans.attempt_id);
    if (!list) {
      list = [];
      answersByAttempt.set(ans.attempt_id, list);
    }
    list.push({
      questionId: ans.question_id || "",
      number: ans.question_number || 0,
      questionText: ans.question_text || "",
      selected: ans.selected || "",
      selectedText: ans.selected_text || "",
      correct: ans.correct || "",
      correctText: ans.correct_text || "",
      explanation: ans.explanation || "",
      isBookmarked: Boolean(ans.is_bookmarked),
      topic: ans.topic || "",
      questionTextHi: ans.question_text_hi || "",
      selectedTextHi: ans.selected_text_hi || "",
      correctTextHi: ans.correct_text_hi || "",
      explanationHi: ans.explanation_hi || "",
      timeTakenSeconds: ans.time_taken_seconds || 0,
      optionA: "",
      optionB: "",
      optionC: "",
      optionD: "",
      optionAHi: "",
      optionBHi: "",
      optionCHi: "",
      optionDHi: "",
    });
  }

  const attempts = (attemptsResult.results || []).map((a) => ({
    id: a.id,
    userId: a.user_id,
    displayName: a.display_name,
    examId: a.exam_id,
    examName: a.exam_name,
    category: a.category,
    score: a.score,
    total: a.total,
    correct: a.correct,
    wrong: a.wrong,
    unattempted: a.unattempted,
    timestamp: a.timestamp,
    timeTakenSeconds: a.time_taken_seconds || 0,
    counted: a.counted !== undefined ? a.counted : 1,
    answers: answersByAttempt.get(a.id) || [],
  }));

  const sessions = (sessionsResult.results || []).map((row) => {
    const startedAt = Number(row.started_at || 0);
    const lastResumedAt = Number(row.last_resumed_at || 0);
    const rawStatus = String(row.status || "RUNNING").trim().toUpperCase();
    const status = rawStatus === "PAUSED" ? "PAUSED" : "RUNNING";
    return {
      examId: row.exam_key,
      status,
      startedAt,
      timeLimitSeconds: Number(row.time_limit_seconds || 0),
      accumulatedActiveSeconds: Number(row.accumulated_active_seconds || 0),
      lastResumedAt,
      updatedAt: Math.max(startedAt, lastResumedAt),
      clientAttemptId: row.session_instance_id || "",
    };
  });

  return c.json({
    success: true,
    unchanged: false,
    version,
    serverNow: Date.now(),
    exams,
    tests,
    pinnedExamIds,
    attempts,
    sessions,
  });
});

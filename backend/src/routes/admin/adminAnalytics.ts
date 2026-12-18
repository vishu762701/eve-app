// ============================================================================
// Admin Analytics & Quality Intelligence Routes (Mission 5)
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { getReadDb } from "../../util/d1Session";
import { loadExamPerformanceEvidence } from "../../util/difficultyEngine";
import {
  buildDeclaredDifficultyMeta,
  buildExamAttemptPredicate,
  parseAnalyticsDays,
  resolveAnalyticsScope,
} from "../../util/analyticsScope";
import { AdminAppEnv, adminError } from "./common";

const DEFAULT_QUALITY_LIMIT = 50;
const MAX_QUALITY_LIMIT = 100;
const GAP_LIST_LIMIT = 25;
const PAID_ORDER_STATUSES = new Set(["SUCCESS", "PAID", "CAPTURED"]);

export const adminAnalyticsRoutes = new Hono<AdminAppEnv>();

function clampInt(raw: string | undefined, fallback: number, min: number, max: number): number {
  const n = Number.parseInt(raw || "", 10);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(min, Math.min(max, n));
}

function round1(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.round(value * 10) / 10;
}

function pct(numerator: number, denominator: number): number {
  if (!Number.isFinite(numerator) || !Number.isFinite(denominator) || denominator <= 0) {
    return 0;
  }
  return round1((numerator * 100) / denominator);
}

// GET /api/admin/analytics/weak-topics?examId=<optional>&includeChildren=1&days=<7|30|0>
adminAnalyticsRoutes.get("/analytics/weak-topics", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);
  const examId = (c.req.query("examId") || "").trim();
  const includeChildren = c.req.query("includeChildren") === "1" || c.req.query("includeChildren") === "true";
  const { days, cutoffMs: cutoff } = parseAnalyticsDays(c.req.query("days"));

  try {
    const scope = await resolveAnalyticsScope(db, examId, includeChildren);
    const pred = examId
      ? buildExamAttemptPredicate(scope.scopedExamIds, "a.exam_id")
      : { clause: "1 = 1", bindings: [] as string[] };
    const timeSql = cutoff > 0 ? " AND a.timestamp >= ?" : "";
    const answerFilter = `WHERE a.counted = 1 AND ${pred.clause}${timeSql}`;
    const answerBindings: (string | number)[] = cutoff > 0 ? [...pred.bindings, cutoff] : [...pred.bindings];

    const answerQuery = `
      SELECT
        CASE WHEN TRIM(COALESCE(aa.topic, '')) = '' THEN 'General' ELSE TRIM(aa.topic) END AS topic,
        COUNT(*) AS total_answers,
        SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS correct_count,
        SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) <> UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS wrong_count,
        SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) = '' THEN 1 ELSE 0 END) AS unattempted_count,
        SUM(COALESCE(aa.time_taken_seconds, 0)) AS total_time_seconds
      FROM attempt_answers aa
      INNER JOIN attempts a ON aa.attempt_id = a.id
      ${answerFilter}
      GROUP BY CASE WHEN TRIM(COALESCE(aa.topic, '')) = '' THEN 'General' ELSE TRIM(aa.topic) END
    `;

    const [{ results: answerRows }, sampleRow] = await Promise.all([
      db.prepare(answerQuery).bind(...answerBindings).all<any>(),
      db
        .prepare(`SELECT COUNT(*) AS cnt FROM attempts a WHERE a.counted = 1 AND ${pred.clause}${timeSql}`)
        .bind(...answerBindings)
        .first<{ cnt: number }>()
        .catch(() => ({ cnt: 0 })),
    ]);

    let topics = (answerRows || []).map((r) => {
      const total = Number(r.total_answers || 0);
      const correct = Number(r.correct_count || 0);
      const wrong = Number(r.wrong_count || 0);
      const unattempted = Number(r.unattempted_count || 0);
      const totalTime = Number(r.total_time_seconds || 0);
      return {
        topic: String(r.topic || "General"),
        totalAnswers: total,
        correctCount: correct,
        wrongCount: wrong,
        unattemptedCount: unattempted,
        accuracyPct: pct(correct, total),
        wrongRatePct: pct(wrong, total),
        avgTimeSeconds: total > 0 ? round1(totalTime / total) : 0,
      };
    });

    // Fallback to pre-aggregated admin_analytics_questions only for all-time (days=0) when attempt_answers is empty
    if (topics.length === 0 && days === 0) {
      const aggPred = examId
        ? buildExamAttemptPredicate(scope.scopedExamIds, "exam_id")
        : { clause: "1 = 1", bindings: [] as string[] };
      const aggStmt = db.prepare(
        `SELECT
           CASE WHEN TRIM(COALESCE(topic, '')) = '' THEN 'General' ELSE TRIM(topic) END AS topic,
           SUM(COALESCE(attempts, 0)) AS total_answers,
           SUM(COALESCE(correct, 0)) AS correct_count,
           SUM(COALESCE(wrong, 0)) AS wrong_count,
           SUM(COALESCE(unattempted, 0)) AS unattempted_count,
           SUM(COALESCE(total_time_seconds, 0)) AS total_time_seconds
         FROM admin_analytics_questions
         WHERE ${aggPred.clause}
         GROUP BY CASE WHEN TRIM(COALESCE(topic, '')) = '' THEN 'General' ELSE TRIM(topic) END`
      );
      const { results: aggRows } = await (aggPred.bindings.length > 0 ? aggStmt.bind(...aggPred.bindings) : aggStmt).all<any>();
      topics = (aggRows || [])
        .map((r) => {
          const total = Number(r.total_answers || 0);
          const correct = Number(r.correct_count || 0);
          const wrong = Number(r.wrong_count || 0);
          const unattempted = Number(r.unattempted_count || 0);
          const totalTime = Number(r.total_time_seconds || 0);
          return {
            topic: String(r.topic || "General"),
            totalAnswers: total,
            correctCount: correct,
            wrongCount: wrong,
            unattemptedCount: unattempted,
            accuracyPct: pct(correct, total),
            wrongRatePct: pct(wrong, total),
            avgTimeSeconds: total > 0 ? round1(totalTime / total) : 0,
          };
        })
        .filter((t) => t.totalAnswers > 0);
    }

    topics.sort((a, b) => {
      if (a.accuracyPct !== b.accuracyPct) return a.accuracyPct - b.accuracyPct;
      if (b.wrongCount !== a.wrongCount) return b.wrongCount - a.wrongCount;
      return b.totalAnswers - a.totalAnswers;
    });

    const targetDiffMeta = buildDeclaredDifficultyMeta(scope.targetExam?.ai_difficulty || "mixed");
    const perfEvidence = await loadExamPerformanceEvidence(db, examId ? scope.scopedExamIds : Array.from(scope.examById.keys()), days);

    return c.json({
      success: true,
      data: {
        examId: examId || null,
        parentExamName: scope.parentExamName || null,
        windowDays: days,
        sampleCount: Number(sampleRow?.cnt || 0),
        difficultySummary: {
          ...targetDiffMeta,
          avgNormalizedPct: perfEvidence.summary.avgNormalizedPct,
          difficultyBreakdown: perfEvidence.summary.difficultyBreakdown,
        },
        totalTopics: topics.length,
        topics: topics.slice(0, 50),
      },
    });
  } catch (err: any) {
    return adminError(c, 500, "WEAK_TOPICS_ERROR", err?.message || "Failed to load weak topics");
  }
});

// GET /api/admin/analytics/funnel
adminAnalyticsRoutes.get("/analytics/funnel", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);
  const now = Date.now();
  const sevenDaysAgo = now - 7 * 24 * 60 * 60 * 1000;
  const thirtyDaysAgo = now - 30 * 24 * 60 * 60 * 1000;

  try {
    const [usersAgg, sessionsAgg, completedAgg, repeatAgg, abandonedAgg] = await Promise.all([
      db
        .prepare(
          `SELECT
             COUNT(*) AS total_users,
             SUM(CASE WHEN COALESCE(disabled, 0) = 0 THEN 1 ELSE 0 END) AS active_accounts,
             SUM(CASE WHEN COALESCE(disabled, 0) = 0 AND COALESCE(last_active, 0) >= ? THEN 1 ELSE 0 END) AS active_7d,
             SUM(CASE WHEN COALESCE(disabled, 0) = 0 AND COALESCE(last_active, 0) >= ? THEN 1 ELSE 0 END) AS active_30d
           FROM users`
        )
        .bind(sevenDaysAgo, thirtyDaysAgo)
        .first<any>(),
      db
        .prepare(
          `SELECT
             COUNT(*) AS total_sessions_started,
             COUNT(DISTINCT user_id) AS unique_users_started
           FROM attempt_sessions`
        )
        .first<any>(),
      db
        .prepare(
          `SELECT
             COUNT(*) AS total_completed_attempts,
             COUNT(DISTINCT user_id) AS unique_users_completed
           FROM attempts
           WHERE COALESCE(counted, 1) = 1`
        )
        .first<any>(),
      db
        .prepare(
          `SELECT COUNT(*) AS repeat_users
           FROM (
             SELECT user_id
             FROM attempts
             WHERE COALESCE(counted, 1) = 1
             GROUP BY user_id
             HAVING COUNT(*) >= 2
           )`
        )
        .first<any>(),
      db
        .prepare(
          `SELECT COUNT(*) AS abandoned_sessions
           FROM attempt_sessions s
           WHERE NOT EXISTS (
             SELECT 1 FROM attempts a
             WHERE a.user_id = s.user_id
               AND a.exam_id = s.exam_key
               AND a.timestamp >= s.started_at
           )`
        )
        .first<any>(),
    ]);

    // Per-exam completion rates (maps exam_key / sub-test prefix to parent exam)
    const [{ results: sessionExamRows }, { results: attemptExamRows }, { results: examMetaRows }] = await Promise.all([
      db.prepare(`SELECT exam_key, COUNT(*) AS cnt FROM attempt_sessions GROUP BY exam_key`).all<any>(),
      db.prepare(`SELECT exam_id, MAX(exam_name) AS exam_name, COUNT(*) AS cnt FROM attempts WHERE COALESCE(counted, 1) = 1 GROUP BY exam_id`).all<any>(),
      db.prepare(`SELECT id, exam_name FROM exams WHERE COALESCE(publish_mode, 'inherit') <> 'archived'`).all<any>(),
    ]);

    const perExamMap = new Map<string, { examId: string; examName: string; sessionsStarted: number; completedAttempts: number }>();
    for (const ex of examMetaRows || []) {
      const eid = String(ex.id || "");
      if (eid) {
        perExamMap.set(eid, { examId: eid, examName: String(ex.exam_name || eid), sessionsStarted: 0, completedAttempts: 0 });
      }
    }
    const baseId = (rawKey: string) => {
      const idx = rawKey.indexOf("__");
      return idx > 0 ? rawKey.slice(0, idx) : rawKey;
    };
    for (const s of sessionExamRows || []) {
      const rawKey = String(s.exam_key || "");
      const eid = perExamMap.has(rawKey) ? rawKey : baseId(rawKey);
      if (!eid) continue;
      const cur = perExamMap.get(eid) || { examId: eid, examName: eid, sessionsStarted: 0, completedAttempts: 0 };
      cur.sessionsStarted += Number(s.cnt || 0);
      perExamMap.set(eid, cur);
    }
    for (const a of attemptExamRows || []) {
      const rawId = String(a.exam_id || "");
      const eid = perExamMap.has(rawId) ? rawId : baseId(rawId);
      if (!eid) continue;
      const cur = perExamMap.get(eid) || { examId: eid, examName: String(a.exam_name || eid), sessionsStarted: 0, completedAttempts: 0 };
      if (!cur.examName || cur.examName === cur.examId) {
        cur.examName = String(a.exam_name || cur.examName);
      }
      cur.completedAttempts += Number(a.cnt || 0);
      perExamMap.set(eid, cur);
    }

    const perExamFunnel = Array.from(perExamMap.values())
      .filter((x) => x.sessionsStarted > 0 || x.completedAttempts > 0)
      .map((x) => {
        const denom = x.sessionsStarted > 0 ? x.sessionsStarted : x.completedAttempts;
        return {
          examId: x.examId,
          examName: x.examName,
          sessionsStarted: x.sessionsStarted,
          completedAttempts: x.completedAttempts,
          completionRatePct: Math.min(100, pct(x.completedAttempts, denom)),
        };
      })
      .sort((a, b) => {
        const byStart = (b.sessionsStarted + b.completedAttempts) - (a.sessionsStarted + a.completedAttempts);
        return byStart !== 0 ? byStart : a.examName.localeCompare(b.examName);
      })
      .slice(0, 25);

    const totalUsers = Number(usersAgg?.total_users || 0);
    const activeAccounts = Number(usersAgg?.active_accounts || 0);
    const active7d = Number(usersAgg?.active_7d || 0);
    const active30d = Number(usersAgg?.active_30d || 0);
    const totalSessionsStarted = Number(sessionsAgg?.total_sessions_started || 0);
    const studentsStarted = Number(sessionsAgg?.unique_users_started || 0);
    const totalCompletedAttempts = Number(completedAgg?.total_completed_attempts || 0);
    const studentsCompleted = Number(completedAgg?.unique_users_completed || 0);
    const repeatUsers = Number(repeatAgg?.repeat_users || 0);
    const abandonedSessions = Number(abandonedAgg?.abandoned_sessions || 0);

    const completionBasis = totalSessionsStarted > 0 ? totalSessionsStarted : totalCompletedAttempts;
    const completedFromSessions = totalSessionsStarted > 0
      ? Math.max(0, totalSessionsStarted - abandonedSessions)
      : totalCompletedAttempts;

    return c.json({
      success: true,
      data: {
        totalUsers,
        totalStudents: activeAccounts,
        studentsStarted,
        studentsCompleted,
        repeatStudents: repeatUsers,
        activeStudents7d: active7d,
        activeStudents30d: active30d,
        totalSessionsStarted,
        totalCompletedAttempts,
        abandonedSessions,
        activationRatePct: pct(studentsCompleted, activeAccounts),
        sessionCompletionRatePct: pct(completedFromSessions, completionBasis),
        repeatAttemptRatePct: pct(repeatUsers, studentsCompleted),
        retention7dPct: pct(active7d, activeAccounts),
        retention30dPct: pct(active30d, activeAccounts),
        perExamFunnel,
      },
    });
  } catch (err: any) {
    return adminError(c, 500, "FUNNEL_ANALYTICS_ERROR", err?.message || "Failed to load funnel analytics");
  }
});

// GET /api/admin/analytics/question-quality?examId=<optional>&limit=50
adminAnalyticsRoutes.get("/analytics/question-quality", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);
  const examId = (c.req.query("examId") || "").trim();
  const includeChildren = c.req.query("includeChildren") === "1" || c.req.query("includeChildren") === "true";
  const { days, cutoffMs: cutoff } = parseAnalyticsDays(c.req.query("days"));
  const limit = clampInt(c.req.query("limit"), DEFAULT_QUALITY_LIMIT, 1, MAX_QUALITY_LIMIT);

  try {
    const scope = await resolveAnalyticsScope(db, examId, includeChildren);
    const repPred = examId
      ? buildExamAttemptPredicate(scope.scopedExamIds, "exam_id")
      : { clause: "1 = 1", bindings: [] as string[] };
    const repTimeSql = cutoff > 0 ? " AND timestamp >= ?" : "";
    const reportBindings: (string | number)[] = cutoff > 0 ? [...repPred.bindings, cutoff] : [...repPred.bindings];
    const reportsStmt = db.prepare(
      `SELECT
         question_id,
         MAX(exam_id) AS exam_id,
         MAX(exam_name) AS exam_name,
         MAX(question_text) AS question_text,
         COUNT(*) AS report_count,
         SUM(CASE WHEN LOWER(COALESCE(status, 'pending')) IN ('pending', 'new', 'in_progress') THEN 1 ELSE 0 END) AS open_report_count
       FROM question_reports
       WHERE TRIM(COALESCE(question_id, '')) <> '' AND ${repPred.clause}${repTimeSql}
       GROUP BY question_id`
    );
    const { results: reportRows } = await (reportBindings.length > 0 ? reportsStmt.bind(...reportBindings) : reportsStmt).all<any>();

    const reportByQid = new Map<string, { reportCount: number; openReportCount: number; examId: string; examName: string; questionText: string }>();
    for (const r of reportRows || []) {
      const qid = String(r.question_id || "").trim();
      if (!qid) continue;
      reportByQid.set(qid, {
        reportCount: Number(r.report_count || 0),
        openReportCount: Number(r.open_report_count || 0),
        examId: String(r.exam_id || ""),
        examName: String(r.exam_name || ""),
        questionText: String(r.question_text || ""),
      });
    }

    const ansPred = examId
      ? buildExamAttemptPredicate(scope.scopedExamIds, "a.exam_id")
      : { clause: "1 = 1", bindings: [] as string[] };
    const ansTimeSql = cutoff > 0 ? " AND a.timestamp >= ?" : "";
    const ansBindings: (string | number)[] = cutoff > 0 ? [...ansPred.bindings, cutoff] : [...ansPred.bindings];
    const ansStmt = db.prepare(
      `SELECT
         aa.question_id,
         MAX(a.exam_id) AS exam_id,
         MAX(a.exam_name) AS exam_name,
         MAX(aa.question_number) AS question_number,
         MAX(aa.question_text) AS question_text,
         MAX(aa.topic) AS topic,
         COUNT(*) AS attempts,
         SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS correct_count,
         SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) <> UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS wrong_count,
         SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) = '' THEN 1 ELSE 0 END) AS unattempted_count,
         SUM(COALESCE(aa.time_taken_seconds, 0)) AS total_time_seconds
       FROM attempt_answers aa
       INNER JOIN attempts a ON aa.attempt_id = a.id
       WHERE a.counted = 1 AND ${ansPred.clause}${ansTimeSql}
       GROUP BY aa.question_id`
    );
    const [{ results: ansRows }, sampleRow] = await Promise.all([
      (ansBindings.length > 0 ? ansStmt.bind(...ansBindings) : ansStmt).all<any>(),
      db
        .prepare(`SELECT COUNT(*) AS cnt FROM attempts a WHERE a.counted = 1 AND ${ansPred.clause}${ansTimeSql}`)
        .bind(...ansBindings)
        .first<{ cnt: number }>()
        .catch(() => ({ cnt: 0 })),
    ]);

    let statRows = ansRows || [];
    if (statRows.length === 0 && days === 0) {
      const aggPred = examId
        ? buildExamAttemptPredicate(scope.scopedExamIds, "exam_id")
        : { clause: "1 = 1", bindings: [] as string[] };
      const aggStmt = db.prepare(
        `SELECT
           question_id,
           MAX(exam_id) AS exam_id,
           MAX(exam_name) AS exam_name,
           MAX(question_number) AS question_number,
           MAX(question_text) AS question_text,
           MAX(topic) AS topic,
           SUM(COALESCE(attempts, 0)) AS attempts,
           SUM(COALESCE(correct, 0)) AS correct_count,
           SUM(COALESCE(wrong, 0)) AS wrong_count,
           SUM(COALESCE(unattempted, 0)) AS unattempted_count,
           SUM(COALESCE(total_time_seconds, 0)) AS total_time_seconds
         FROM admin_analytics_questions
         WHERE ${aggPred.clause}
         GROUP BY question_id`
      );
      const { results: aggRows } = await (aggPred.bindings.length > 0 ? aggStmt.bind(...aggPred.bindings) : aggStmt).all<any>();
      statRows = aggRows || [];
    }

    const combined = new Map<string, any>();
    for (const r of statRows) {
      const qid = String(r.question_id || "").trim();
      if (!qid) continue;
      const attempts = Number(r.attempts || 0);
      const correctCount = Number(r.correct_count || 0);
      const wrongCount = Number(r.wrong_count || 0);
      const unattemptedCount = Number(r.unattempted_count || 0);
      const totalTime = Number(r.total_time_seconds || 0);
      const avgTimeSeconds = attempts > 0 ? round1(totalTime / attempts) : 0;
      const accuracyPct = pct(correctCount, attempts);
      const errorRatePct = pct(wrongCount, attempts);
      const skipRatePct = pct(unattemptedCount, attempts);
      const rep = reportByQid.get(qid);

      const flags: string[] = [];
      if (rep && rep.reportCount > 0) flags.push("student_flagged");
      if (attempts >= 3 && errorRatePct >= 65) flags.push("high_error_rate");
      if (attempts >= 3 && skipRatePct >= 40) flags.push("frequently_skipped");
      if (attempts >= 3 && avgTimeSeconds > 0 && avgTimeSeconds < 5) flags.push("anomaly_too_fast");

      const severityScore =
        (rep ? rep.openReportCount * 100 + rep.reportCount * 40 : 0) +
        errorRatePct +
        skipRatePct * 0.5;

      const rawEid = String(r.exam_id || rep?.examId || "");
      const sep = rawEid.indexOf("__");
      const ownerId = sep > 0 ? rawEid.slice(0, sep) : rawEid;
      const ownerExam = scope.examById.get(ownerId);
      const parentName = ownerExam?.parent_exam_id
        ? (scope.examById.get(ownerExam.parent_exam_id)?.exam_name || "")
        : scope.parentExamName;

      combined.set(qid, {
        questionId: qid,
        examId: ownerId,
        examName: ownerExam?.exam_name || String(r.exam_name || rep?.examName || ""),
        parentExamName: parentName || "",
        questionNumber: Number(r.question_number || 0),
        questionText: String(r.question_text || rep?.questionText || ""),
        topic: String(r.topic || "General") || "General",
        attempts,
        correctCount,
        wrongCount,
        unattemptedCount,
        accuracyPct,
        errorRatePct,
        skipRatePct,
        avgTimeSeconds,
        reportCount: rep?.reportCount || 0,
        openReportCount: rep?.openReportCount || 0,
        flags,
        severityScore: round1(severityScore),
      });
    }

    for (const [qid, rep] of reportByQid.entries()) {
      if (combined.has(qid)) continue;
      const ownerExam = scope.examById.get(rep.examId);
      const parentName = ownerExam?.parent_exam_id
        ? (scope.examById.get(ownerExam.parent_exam_id)?.exam_name || "")
        : scope.parentExamName;
      combined.set(qid, {
        questionId: qid,
        examId: rep.examId,
        examName: ownerExam?.exam_name || rep.examName,
        parentExamName: parentName || "",
        questionNumber: 0,
        questionText: rep.questionText,
        topic: "General",
        attempts: 0,
        correctCount: 0,
        wrongCount: 0,
        unattemptedCount: 0,
        accuracyPct: 0,
        errorRatePct: 0,
        skipRatePct: 0,
        avgTimeSeconds: 0,
        reportCount: rep.reportCount,
        openReportCount: rep.openReportCount,
        flags: ["student_flagged"],
        severityScore: round1(rep.openReportCount * 100 + rep.reportCount * 40),
      });
    }

    const items = Array.from(combined.values())
      .filter((x) => x.attempts > 0 || x.reportCount > 0)
      .sort((a, b) => {
        if (b.severityScore !== a.severityScore) return b.severityScore - a.severityScore;
        return b.attempts - a.attempts;
      });

    return c.json({
      success: true,
      data: {
        examId: examId || null,
        parentExamName: scope.parentExamName || null,
        windowDays: days,
        sampleCount: Number(sampleRow?.cnt || 0),
        totalTracked: items.length,
        flaggedCount: items.filter((x) => x.flags.length > 0).length,
        questions: items.slice(0, limit),
      },
    });
  } catch (err: any) {
    return adminError(c, 500, "QUESTION_QUALITY_ERROR", err?.message || "Failed to load question quality");
  }
});

// GET /api/admin/analytics/content-gaps
adminAnalyticsRoutes.get("/analytics/content-gaps", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);

  try {
    const [examRowsRes, qCountsRes, gtCountsRes, attemptCountsRes] = await Promise.all([
      db
        .prepare(
          `SELECT
             id,
             exam_name,
             category,
             COALESCE(publish_mode, 'inherit') AS publish_mode,
             COALESCE(syllabus_url, '') AS syllabus_url,
             COALESCE(syllabus_file_name, '') AS syllabus_file_name,
             COALESCE(syllabus, '') AS syllabus,
             COALESCE(last_generation_status, '') AS last_generation_status,
             COALESCE(last_generation_error, '') AS last_generation_error
           FROM exams
           WHERE COALESCE(publish_mode, 'inherit') <> 'archived'
           ORDER BY exam_name ASC`
        )
        .all<any>(),
      db.prepare(`SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id`).all<any>(),
      db
        .prepare(
          `SELECT
             exam_id,
             SUM(CASE WHEN LOWER(COALESCE(status, 'paused')) IN ('live', 'published') THEN 1 ELSE 0 END) AS live_tests,
             SUM(CASE WHEN LOWER(COALESCE(status, 'paused')) IN ('paused', 'draft') THEN 1 ELSE 0 END) AS pending_tests,
             COUNT(*) AS total_tests
           FROM generated_tests
           GROUP BY exam_id`
        )
        .all<any>(),
      db
        .prepare(`SELECT exam_id, COUNT(*) AS cnt FROM attempts WHERE COALESCE(counted, 1) = 1 GROUP BY exam_id`)
        .all<any>(),
    ]);

    const exams = examRowsRes.results || [];
    const qMap = new Map<string, number>();
    for (const r of qCountsRes.results || []) {
      qMap.set(String(r.exam_id || ""), Number(r.cnt || 0));
    }

    const gtMap = new Map<string, { live: number; pending: number; total: number }>();
    for (const r of gtCountsRes.results || []) {
      gtMap.set(String(r.exam_id || ""), {
        live: Number(r.live_tests || 0),
        pending: Number(r.pending_tests || 0),
        total: Number(r.total_tests || 0),
      });
    }

    const rawAttemptRows = attemptCountsRes.results || [];
    const directAttemptMap = new Map<string, number>();
    for (const r of rawAttemptRows) {
      const aid = String(r.exam_id || "");
      const cnt = Number(r.cnt || 0);
      directAttemptMap.set(aid, (directAttemptMap.get(aid) || 0) + cnt);
      const sepIdx = aid.indexOf("__");
      if (sepIdx > 0) {
        const parentKey = aid.slice(0, sepIdx);
        directAttemptMap.set(parentKey, (directAttemptMap.get(parentKey) || 0) + cnt);
      }
    }

    const missingSyllabus: any[] = [];
    const zeroQuestionBank: any[] = [];
    const failedGeneration: any[] = [];
    const zeroAttempts: any[] = [];
    let pendingReviewTestsCount = 0;

    for (const e of exams) {
      const id = String(e.id || "");
      const hasSyllabus =
        String(e.syllabus_url || "").trim() !== "" ||
        String(e.syllabus_file_name || "").trim() !== "" ||
        String(e.syllabus || "").trim() !== "";
      const qCount = qMap.get(id) || 0;
      const gt = gtMap.get(id) || { live: 0, pending: 0, total: 0 };
      const attemptCount = directAttemptMap.get(id) || 0;
      pendingReviewTestsCount += gt.pending;

      const summary = {
        id,
        examName: String(e.exam_name || ""),
        category: String(e.category || "Other"),
        publishMode: String(e.publish_mode || "inherit"),
      };

      if (!hasSyllabus) {
        missingSyllabus.push(summary);
      }
      if (qCount === 0 && gt.total === 0) {
        zeroQuestionBank.push(summary);
      }
      if (String(e.last_generation_status || "").toLowerCase() === "failed") {
        failedGeneration.push({
          ...summary,
          error: String(e.last_generation_error || ""),
        });
      }
      if (attemptCount === 0) {
        zeroAttempts.push(summary);
      }
    }

    return c.json({
      success: true,
      data: {
        totalActiveExams: exams.length,
        missingSyllabusCount: missingSyllabus.length,
        zeroQuestionBankCount: zeroQuestionBank.length,
        failedGenerationCount: failedGeneration.length,
        zeroAttemptsCount: zeroAttempts.length,
        pendingReviewTestsCount,
        missingSyllabus: missingSyllabus.slice(0, GAP_LIST_LIMIT),
        zeroQuestionBank: zeroQuestionBank.slice(0, GAP_LIST_LIMIT),
        failedGeneration: failedGeneration.slice(0, GAP_LIST_LIMIT),
        zeroAttempts: zeroAttempts.slice(0, GAP_LIST_LIMIT),
      },
    });
  } catch (err: any) {
    return adminError(c, 500, "CONTENT_GAPS_ERROR", err?.message || "Failed to load content gaps");
  }
});

// GET /api/admin/analytics/revenue (Strictly requires manage_premium permission)
adminAnalyticsRoutes.get("/analytics/revenue", requirePermission("manage_premium"), async (c) => {
  const db = getReadDb(c.env.DB);
  const now = Date.now();
  const oneDayMs = 24 * 60 * 60 * 1000;
  const sevenDaysAgo = now - 7 * oneDayMs;
  const fourteenDaysAgo = now - 14 * oneDayMs;
  const thirtyDaysAgo = now - 30 * oneDayMs;
  const nextSevenDays = now + 7 * oneDayMs;

  try {
    const [{ results: orderRows }, entAgg] = await Promise.all([
      db
        .prepare(`SELECT amount, status, created_at, paid_at, expires_at FROM premium_orders`)
        .all<any>(),
      db
        .prepare(
          `SELECT
             SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'ACTIVE' AND (COALESCE(is_lifetime, 0) = 1 OR expires_at IS NULL OR expires_at > ?) THEN 1 ELSE 0 END) AS active_subscribers,
             SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'ACTIVE' AND COALESCE(is_lifetime, 0) = 1 THEN 1 ELSE 0 END) AS lifetime_subscribers,
             SUM(CASE WHEN UPPER(COALESCE(status, '')) = 'ACTIVE' AND COALESCE(is_lifetime, 0) = 0 AND expires_at IS NOT NULL AND expires_at > ? AND expires_at <= ? THEN 1 ELSE 0 END) AS expiring_7d
           FROM premium_entitlements`
        )
        .bind(now, now, nextSevenDays)
        .first<any>(),
    ]);

    let grossRevenueInr = 0;
    let last7dRevenueInr = 0;
    let last14dRevenueInr = 0;
    let last30dRevenueInr = 0;
    let paidOrdersCount = 0;
    let failedOrdersCount = 0;
    let pendingOrdersCount = 0;
    let refundedOrdersCount = 0;

    // 14-day UTC daily buckets (oldest -> today)
    const dayBucketMap = new Map<string, { date: string; revenueInr: number; paidCount: number }>();
    for (let offset = 13; offset >= 0; offset--) {
      const dateStr = new Date(now - offset * oneDayMs).toISOString().slice(0, 10);
      dayBucketMap.set(dateStr, { date: dateStr, revenueInr: 0, paidCount: 0 });
    }

    for (const o of orderRows || []) {
      const status = String(o.status || "").toUpperCase();
      const amount = Number(o.amount || 0);
      const ts = Number(o.paid_at || 0) > 0 ? Number(o.paid_at) : Number(o.created_at || 0);
      const exp = Number(o.expires_at || 0);

      if (PAID_ORDER_STATUSES.has(status)) {
        paidOrdersCount += 1;
        grossRevenueInr += amount;
        if (ts >= sevenDaysAgo) last7dRevenueInr += amount;
        if (ts >= fourteenDaysAgo) last14dRevenueInr += amount;
        if (ts >= thirtyDaysAgo) last30dRevenueInr += amount;
        if (ts > 0) {
          const dayKey = new Date(ts).toISOString().slice(0, 10);
          const bucket = dayBucketMap.get(dayKey);
          if (bucket) {
            bucket.revenueInr += amount;
            bucket.paidCount += 1;
          }
        }
      } else if (status === "REFUNDED") {
        refundedOrdersCount += 1;
      } else if (status === "FAILED" || status === "EXPIRED" || ((status === "CREATED" || status === "PENDING") && exp > 0 && exp <= now)) {
        failedOrdersCount += 1;
      } else if (status === "CREATED" || status === "PENDING") {
        pendingOrdersCount += 1;
      }
    }

    const totalOrders = (orderRows || []).length;
    const finalizedAttempts = paidOrdersCount + failedOrdersCount;
    const daily14dBreakdown = Array.from(dayBucketMap.values());

    return c.json({
      success: true,
      data: {
        currency: "INR",
        grossRevenueInr,
        last7dRevenueInr,
        last14dRevenueInr,
        last30dRevenueInr,
        totalOrders,
        paidOrdersCount,
        failedOrdersCount,
        pendingOrdersCount,
        refundedOrdersCount,
        orderSuccessRatePct: pct(paidOrdersCount, finalizedAttempts),
        activeSubscribers: Number(entAgg?.active_subscribers || 0),
        lifetimeSubscribers: Number(entAgg?.lifetime_subscribers || 0),
        expiringSoon7d: Number(entAgg?.expiring_7d || 0),
        daily14dBreakdown,
      },
    });
  } catch (err: any) {
    return adminError(c, 500, "REVENUE_ANALYTICS_ERROR", err?.message || "Failed to load revenue analytics");
  }
});

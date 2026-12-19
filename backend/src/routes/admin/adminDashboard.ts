// ============================================================================
// Admin Dashboard, Analytics, Stats & Export Routes
// ============================================================================

import { Hono } from "hono";
import { getAdminPermissions } from "../../auth";
import { requirePermission } from "../../middleware/authMiddleware";
import { ExamRow, QuestionRow } from "../../types";
import { recordAdminAction } from "../../util/auditLog";
import { normalizeLeaderboardTheme, readAppConfig } from "../../util/appConfig";
import { getReadDb } from "../../util/d1Session";
import { maskPhoneNumber } from "../../util/studentProfile";
import { AdminAppEnv, adminError } from "./common";
import { loadExamGroupedCounts } from "../exams";
import { resolveCanonicalMarkingRules, safeStoredCutoffs } from "../../util/examScoring";
import { loadExamPerformanceEvidence } from "../../util/difficultyEngine";
import {
  buildDeclaredDifficultyMeta,
  buildExamAttemptPredicate,
  parseAnalyticsDays,
  resolveAnalyticsScope,
} from "../../util/analyticsScope";

const DEFAULT_DASHBOARD_EXAMS_LIMIT = 100;
const MAX_DASHBOARD_EXAMS_LIMIT = 200;

export const adminDashboardRoutes = new Hono<AdminAppEnv>();

// GET /api/admin/me - Returns caller's owner flag, rights set and custom title
adminDashboardRoutes.get("/me", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const perms = await getAdminPermissions(db, user?.email, c.env);
  if (!perms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }
  return c.json({
    success: true,
    data: {
      email: user?.email || "",
      isOwner: perms.isOwner ?? false,
      rights: perms.rights ?? [],
      customTitle: perms.customTitle ?? null,
    },
  });
});

// GET /api/admin/dashboard - Single-call aggregated Admin Control Center summary
adminDashboardRoutes.get("/dashboard", async (c) => {
  const startedAt = Date.now();
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const perms = await getAdminPermissions(db, user?.email, c.env);
  if (!perms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }

  const rawLimit = c.req.query("limit");
  const rawOffset = c.req.query("offset");

  let examLimit = DEFAULT_DASHBOARD_EXAMS_LIMIT;
  if (rawLimit !== undefined) {
    if (!/^[1-9]\d*$/.test(rawLimit)) {
      return adminError(c, 400, "INVALID_PAGINATION", "Query parameter 'limit' must be a positive integer");
    }
    examLimit = Math.min(MAX_DASHBOARD_EXAMS_LIMIT, parseInt(rawLimit, 10));
  }

  let examOffset = 0;
  if (rawOffset !== undefined) {
    if (!/^\d+$/.test(rawOffset)) {
      return adminError(c, 400, "INVALID_PAGINATION", "Query parameter 'offset' must be a non-negative integer");
    }
    examOffset = parseInt(rawOffset, 10);
  }

  const rightSet = new Set<string>(perms.rights || []);
  const hasRight = (right: string) => perms.isOwner || rightSet.has(right);

  const canManageUsers = hasRight("manage_users");
  const canViewAnalytics = hasRight("view_analytics_logs");
  const canManagePremium = hasRight("manage_premium");
  const canModerate = hasRight("moderate_feedback");
  const canViewExamCatalog =
    hasRight("manage_exams") ||
    hasRight("manage_syllabus") ||
    hasRight("manage_generated_tests") ||
    hasRight("manage_questions");

  const partialErrors: string[] = [];
  const runSafely = async <T>(errorCode: string, fallback: T, fn: () => Promise<T>): Promise<T> => {
    try {
      return await fn();
    } catch (err: any) {
      console.error(`[admin/dashboard] ${errorCode}:`, err);
      partialErrors.push(errorCode);
      return fallback;
    }
  };

  const ONLINE_WINDOW_MS = 5 * 60 * 1000;
  const cutoff = startedAt - ONLINE_WINDOW_MS;
  const emptyExamsAgg = { total: 0, published_count: 0, draft_count: 0, paused_count: 0, archived_count: 0 };

  const appConfig = await readAppConfig(c.env.DB).catch(() => null);
  const defaultMode = appConfig?.defaultPublishMode === "live" ? "live" : "draft";

  const [examsAgg, examsResult, testsAgg, usersAgg, attemptsAgg, auditRows, ordersAgg, premiumAgg, reportsAgg, questionCounts, topicCounts] = await Promise.all([
    canViewExamCatalog
      ? runSafely("EXAMS_STATS_QUERY_FAILED", emptyExamsAgg, async () => {
          const row = await db
            .prepare(
              `SELECT
                 COUNT(*) AS total,
                 COALESCE(SUM(CASE WHEN effective_mode = 'live' THEN 1 ELSE 0 END), 0) AS published_count,
                 COALESCE(SUM(CASE WHEN effective_mode = 'draft' THEN 1 ELSE 0 END), 0) AS draft_count,
                 COALESCE(SUM(CASE WHEN effective_mode = 'paused' THEN 1 ELSE 0 END), 0) AS paused_count,
                 COALESCE(SUM(CASE WHEN effective_mode = 'archived' THEN 1 ELSE 0 END), 0) AS archived_count
               FROM (
                 SELECT CASE
                   WHEN LOWER(COALESCE(NULLIF(TRIM(publish_mode), ''), 'inherit')) IN ('live', 'paused', 'draft', 'archived')
                     THEN LOWER(TRIM(publish_mode))
                   ELSE ?
                 END AS effective_mode
                 FROM exams
                 WHERE COALESCE(deleted_at, 0) = 0
               )`
            )
            .bind(defaultMode)
            .first<{
              total: number;
              published_count: number;
              draft_count: number;
              paused_count: number;
              archived_count: number;
            }>();
          return row || emptyExamsAgg;
        })
      : Promise.resolve(emptyExamsAgg),
    canViewExamCatalog
      ? runSafely("EXAMS_QUERY_FAILED", [] as any[], async () => {
          const { results } = await db
            .prepare("SELECT * FROM exams WHERE COALESCE(deleted_at, 0) = 0 ORDER BY display_order ASC, exam_name ASC LIMIT ? OFFSET ?")
            .bind(examLimit, examOffset)
            .all<any>();
          return results || [];
        })
      : Promise.resolve([] as any[]),
    canViewExamCatalog
      ? runSafely(
          "GENERATED_TESTS_QUERY_FAILED",
          { total: 0, live_count: 0, draft_count: 0, paused_count: 0, rejected_count: 0, pending_review_count: 0 },
          async () => {
            const row = await db
              .prepare(
                `SELECT COUNT(*) AS total,
                        COALESCE(SUM(CASE WHEN LOWER(COALESCE(status, '')) IN ('live', 'published') THEN 1 ELSE 0 END), 0) AS live_count,
                        COALESCE(SUM(CASE WHEN LOWER(COALESCE(status, '')) = 'rejected' OR LOWER(COALESCE(review_status, '')) = 'rejected' THEN 1 ELSE 0 END), 0) AS rejected_count,
                        COALESCE(SUM(CASE WHEN LOWER(COALESCE(status, '')) = 'paused' AND LOWER(COALESCE(review_status, '')) != 'rejected' THEN 1 ELSE 0 END), 0) AS paused_count,
                        COALESCE(SUM(CASE WHEN LOWER(COALESCE(status, 'draft')) NOT IN ('live', 'published', 'paused', 'rejected') AND LOWER(COALESCE(review_status, '')) != 'rejected' THEN 1 ELSE 0 END), 0) AS draft_count,
                        COALESCE(SUM(CASE
                          WHEN LOWER(COALESCE(review_status, '')) = 'pending'
                               OR (LOWER(COALESCE(status, 'draft')) NOT IN ('live', 'published', 'paused', 'rejected')
                                   AND LOWER(COALESCE(review_status, '')) NOT IN ('rejected', 'approved'))
                          THEN 1 ELSE 0 END), 0) AS pending_review_count
                 FROM generated_tests`
              )
              .first<{
                total: number;
                live_count: number;
                draft_count: number;
                paused_count: number;
                rejected_count: number;
                pending_review_count: number;
              }>();
            return row || { total: 0, live_count: 0, draft_count: 0, paused_count: 0, rejected_count: 0, pending_review_count: 0 };
          }
        )
      : Promise.resolve({ total: 0, live_count: 0, draft_count: 0, paused_count: 0, rejected_count: 0, pending_review_count: 0 }),
    canManageUsers
      ? runSafely("USERS_QUERY_FAILED", { total: 0, active: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(SUM(CASE WHEN last_active >= ? THEN 1 ELSE 0 END), 0) AS active
               FROM users`
            )
            .bind(cutoff)
            .first<{ total: number; active: number }>();
          return row || { total: 0, active: 0 };
        })
      : Promise.resolve({ total: 0, active: 0 }),
    canViewAnalytics
      ? runSafely("ATTEMPTS_QUERY_FAILED", { total: 0, avg_score: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(AVG(score), 0.0) AS avg_score
               FROM attempts
               WHERE counted = 1`
            )
            .first<{ total: number; avg_score: number }>();
          return row || { total: 0, avg_score: 0 };
        })
      : Promise.resolve({ total: 0, avg_score: 0 }),
    canViewAnalytics
      ? runSafely("AUDIT_LOG_QUERY_FAILED", [] as any[], async () => {
          const { results } = await db
            .prepare(
              `SELECT id, action_type, description, admin_email, timestamp
               FROM admin_audit_log
               ORDER BY timestamp DESC
               LIMIT 5`
            )
            .all<any>();
          return results || [];
        })
      : Promise.resolve([] as any[]),
    canManagePremium
      ? runSafely("PREMIUM_ORDERS_QUERY_FAILED", { total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS total,
                      COALESCE(SUM(CASE WHEN status IN ('PAID', 'SUCCESS') THEN 1 ELSE 0 END), 0) AS paid_count,
                      COALESCE(SUM(CASE WHEN status IN ('PENDING', 'CREATED') THEN 1 ELSE 0 END), 0) AS pending_count,
                      COALESCE(SUM(CASE WHEN status IN ('PAID', 'SUCCESS') THEN amount ELSE 0 END), 0) AS revenue_inr
               FROM premium_orders`
            )
            .first<{ total: number; paid_count: number; pending_count: number; revenue_inr: number }>();
          return row || { total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 };
        })
      : Promise.resolve({ total: 0, paid_count: 0, pending_count: 0, revenue_inr: 0 }),
    canManagePremium
      ? runSafely("PREMIUM_ENTITLEMENTS_QUERY_FAILED", { active_count: 0 }, async () => {
          const row = await db
            .prepare(
              `SELECT COUNT(*) AS active_count
               FROM premium_entitlements
               WHERE status = 'ACTIVE'
                 AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?)`
            )
            .bind(startedAt)
            .first<{ active_count: number }>();
          return row || { active_count: 0 };
        })
      : Promise.resolve({ active_count: 0 }),
    canModerate
      ? runSafely("QUESTION_REPORTS_QUERY_FAILED", { pending_count: 0 }, async () => {
          const row = await db
            .prepare(`SELECT COUNT(*) AS pending_count FROM question_reports WHERE status = 'pending'`)
            .first<{ pending_count: number }>();
          return row || { pending_count: 0 };
        })
      : Promise.resolve({ pending_count: 0 }),
    canViewExamCatalog
      ? runSafely("QUESTION_COUNTS_QUERY_FAILED", new Map<string, number>(), async () => {
          const { results } = await db
            .prepare("SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id")
            .all<{ exam_id: string; cnt: number }>();
          const map = new Map<string, number>();
          for (const row of results || []) {
            if (row?.exam_id) map.set(row.exam_id, Number(row.cnt || 0));
          }
          return map;
        })
      : Promise.resolve(new Map<string, number>()),
    canViewExamCatalog
      ? runSafely("TOPIC_COUNTS_QUERY_FAILED", new Map<string, number>(), async () => {
          const { results } = await db
            .prepare("SELECT exam_id, COUNT(*) AS cnt FROM exam_topics GROUP BY exam_id")
            .all<{ exam_id: string; cnt: number }>();
          const map = new Map<string, number>();
          for (const row of results || []) {
            if (row?.exam_id) map.set(row.exam_id, Number(row.cnt || 0));
          }
          return map;
        })
      : Promise.resolve(new Map<string, number>()),
  ]);

  const groupedCounts = canViewExamCatalog && examsResult.length > 0
    ? await loadExamGroupedCounts(db, examsResult)
    : new Map();

  const exams = examsResult.map((r) => {
    const mode = String(r.publish_mode || "inherit").toLowerCase();
    const parsedCutoffs = safeStoredCutoffs(r.cutoffs_json);
    const officialCutoffs = safeStoredCutoffs(r.official_cutoffs_json);
    let parsedSections: any[] = [];
    try {
      const sec = JSON.parse(String(r.sections_json || "[]"));
      if (Array.isArray(sec)) parsedSections = sec;
    } catch {}
    let rawMarking: Record<string, unknown> = {};
    try {
      const mr = JSON.parse(String(r.marking_rules_json || "{}"));
      if (mr && typeof mr === "object" && !Array.isArray(mr)) rawMarking = mr;
    } catch {}
    const markingRules = resolveCanonicalMarkingRules(rawMarking, {
      questionCount: r.question_count ?? 20,
      negativeMarkingText: r.negative_marking_text || "0",
    });
    const counts = groupedCounts.get(r.id);
    const bankCount = counts ? counts.questionBankCount : (questionCounts.get(r.id) ?? 0);
    const tCount = counts ? counts.topicCount : (topicCounts.get(r.id) ?? 0);
    return {
      id: r.id,
      examName: r.exam_name,
      category: r.category || "General",
      timeLimitMinutes: r.time_limit_minutes ?? 30,
      questionCount: r.question_count ?? 20,
      bankQuestionCount: bankCount,
      questionBankCount: bankCount,
      topicCount: tCount,
      liveTestCount: counts ? counts.liveTestCount : 0,
      totalTestCount: counts ? counts.totalTestCount : 0,
      subExamCount: counts ? counts.subExamCount : 0,
      testNumber: r.test_number || "Test 1",
      negativeMarkingText: r.negative_marking_text || "0",
      publishMode: mode,
      parentExamId: r.parent_exam_id || "",
      syllabusFileName: r.syllabus_file_name || "",
      syllabusUrl: r.syllabus_url || "",
      imageUrl: r.image_url || "",
      avatarUrl: String(r.avatar_url || r.image_url || "").trim(),
      avatarEmoji: String(r.avatar_emoji || "").trim(),
      avatarColor: typeof r.avatar_color === "number" ? r.avatar_color : null,
      generationPrompt: r.generation_prompt || "",
      customPromptNotes: r.custom_prompt_notes || "",
      aiPrompt: String(r.ai_prompt ?? r.generation_prompt ?? "").trim(),
      aiLanguage: String(r.ai_language || "english").trim().toLowerCase() || "english",
      aiDifficulty: String(r.ai_difficulty || "mixed").trim().toLowerCase() || "mixed",
      cutoffs: parsedCutoffs,
      officialCutoffs,
      officialCutoffYear: Math.max(0, Number(r.official_cutoff_year || 0)),
      cutoffMode: String(r.cutoff_mode || "off"),
      autoCutoffMinSample: Math.max(5, Number(r.auto_cutoff_min_sample ?? 30) || 30),
      accessRule: String(r.access_rule || "free"),
      freeMockLimit: Math.max(0, Number(r.free_mock_limit || 0)),
      targetExamDate: String(r.target_exam_date || ""),
      enableFullTests: r.enable_full_tests === undefined ? true : Boolean(r.enable_full_tests),
      enableTopicTests: r.enable_topic_tests === undefined ? true : Boolean(r.enable_topic_tests),
      enablePyqTests: r.enable_pyq_tests === undefined ? true : Boolean(r.enable_pyq_tests),
      enableLeaderboard: r.enable_leaderboard === undefined ? true : Boolean(r.enable_leaderboard),
      markingRules,
      sections: parsedSections,
      displayOrder: Number(r.display_order || 0),
      syllabusOutline: String(r.syllabus_outline || ""),
      officialSyllabusUrl: String(r.official_syllabus_url || ""),
      syllabusHash: String(r.syllabus_hash || ""),
      syllabusCheckedAt: Number(r.syllabus_checked_at || 0),
      leaderboardTheme: normalizeLeaderboardTheme(r.leaderboard_theme),
    };
  });

  const totalExams = canViewExamCatalog ? Number(examsAgg.total || 0) : 0;
  const publishedExams = canViewExamCatalog ? Number(examsAgg.published_count || 0) : 0;
  const draftExams = canViewExamCatalog ? Number(examsAgg.draft_count || 0) : 0;
  const pausedExams = canViewExamCatalog ? Number(examsAgg.paused_count || 0) : 0;
  const archivedExams = canViewExamCatalog ? Number(examsAgg.archived_count || 0) : 0;
  const totalTests = canViewExamCatalog ? Number(testsAgg.total || 0) : 0;
  const liveTests = canViewExamCatalog ? Number(testsAgg.live_count || 0) : 0;
  const draftTests = canViewExamCatalog ? Number(testsAgg.draft_count || 0) : 0;
  const pausedTests = canViewExamCatalog ? Number(testsAgg.paused_count || 0) : 0;
  const rejectedTests = canViewExamCatalog ? Number(testsAgg.rejected_count || 0) : 0;
  const pendingReviewTests = canViewExamCatalog ? Number(testsAgg.pending_review_count || 0) : 0;
  const openReportsCount = canModerate ? Number(reportsAgg.pending_count || 0) : 0;
  const totalAttempts = Number(attemptsAgg.total || 0);
  const avgScorePct = Math.round(Number(attemptsAgg.avg_score || 0) * 10.0) / 10.0;

  return c.json({
    success: true,
    data: {
      adminProfile: {
        email: user?.email || "",
        isOwner: perms.isOwner ?? false,
        rights: perms.rights ?? [],
        customTitle: perms.customTitle ?? null,
      },
      appStatus: appConfig
        ? {
            maintenanceMode: Boolean(appConfig.maintenanceMode),
            maintenanceStartedAt: Number(appConfig.maintenanceStartedAt || 0),
            maintenanceEndAt: Number(appConfig.maintenanceEndAt || 0),
            minSupportedVersionCode: Math.max(1, Number(appConfig.minSupportedVersionCode || 1)),
          }
        : null,
      metrics: {
        totalStudents: Number(usersAgg.total || 0),
        activeStudents: Number(usersAgg.active || 0),
        totalExams,
        publishedExams,
        draftExams,
        pausedExams,
        archivedExams,
        totalTests,
        liveTests,
        pendingReviewTests,
        draftTests,
        pausedTests,
        rejectedTests,
        totalAttempts,
        completedAttempts: totalAttempts,
        averageScorePct: avgScorePct,
        totalTransactions: Number(ordersAgg.total || 0),
        paidTransactions: Number(ordersAgg.paid_count || 0),
        pendingTransactions: Number(ordersAgg.pending_count || 0),
        totalRevenueInr: Number(ordersAgg.revenue_inr || 0),
        activePremiumUsers: Number(premiumAgg.active_count || 0),
        pendingReports: openReportsCount,
        openReportsCount,
      },
      exams: canViewExamCatalog ? exams : [],
      examPagination: {
        limit: examLimit,
        offset: examOffset,
        total: totalExams,
        hasMore: examOffset + exams.length < totalExams,
      },
      recentActions: auditRows.map((row) => ({
        id: row.id,
        actionType: row.action_type || "",
        description: row.description || "",
        adminEmail: row.admin_email || "",
        timestamp: Number(row.timestamp || 0),
      })),
      partialErrors,
      loadedAt: startedAt,
      durationMs: Math.max(1, Date.now() - startedAt),
    },
  });
});

// GET /api/admin/analytics/exams - Pre-aggregated exam analytics
adminDashboardRoutes.get("/analytics/exams", requirePermission("view_analytics_logs"), async (c) => {
  const db = getReadDb(c.env.DB);
  const { days, cutoffMs: cutoff } = parseAnalyticsDays(c.req.query("days"));
  const requestedExamId = (c.req.query("examId") || "").trim();
  const includeChildren = c.req.query("includeChildren") === "1" || c.req.query("includeChildren") === "true";

  try {
    const scope = await resolveAnalyticsScope(db, requestedExamId, includeChildren);
    const visibleExams = requestedExamId
      ? scope.scopedExamIds
          .map((eid) => scope.examById.get(eid))
          .filter((x): x is NonNullable<typeof x> => Boolean(x))
      : Array.from(scope.examById.values());

    // Fetch raw counted attempts once for exact matching & parent-level raw aggregation (never avg-of-avgs)
    const predicate = requestedExamId
      ? buildExamAttemptPredicate(scope.scopedExamIds, "exam_id")
      : { clause: "1 = 1", bindings: [] as string[] };
    const timeSql = cutoff > 0 ? " AND timestamp >= ?" : "";
    const attemptBinds = cutoff > 0 ? [...predicate.bindings, cutoff] : [...predicate.bindings];
    const { results: rawAttempts } = await db
      .prepare(
        `SELECT exam_id, user_id, score, total, timestamp,
                COALESCE(marking_rules_snapshot_json, '') AS marking_rules_snapshot_json
         FROM attempts
         WHERE counted = 1 AND ${predicate.clause}${timeSql}`
      )
      .bind(...attemptBinds)
      .all<{
        exam_id: string;
        user_id: string;
        score: number;
        total: number;
        timestamp: number;
        marking_rules_snapshot_json?: string;
      }>();

    // Map each attempt to its exact owning leaf exam_id (exact id or <leafId>__<testId>)
    interface ExamStatsAcc {
      attemptCount: number;
      users: Set<string>;
      lastAttemptAt: number;
      sumScore: number;
      highestScore: number;
      sumNormalizedPct: number;
    }
    const perExamAcc = new Map<string, ExamStatsAcc>();
    const totalAcc: ExamStatsAcc = {
      attemptCount: 0,
      users: new Set<string>(),
      lastAttemptAt: 0,
      sumScore: 0,
      highestScore: 0,
      sumNormalizedPct: 0,
    };

    for (const a of rawAttempts || []) {
      const rawAttemptExamId = String(a.exam_id || "").trim();
      const sepIdx = rawAttemptExamId.indexOf("__");
      const ownerExamId = sepIdx > 0 ? rawAttemptExamId.slice(0, sepIdx) : rawAttemptExamId;
      const totalQ = Number(a.total || 0);
      let maxScore = totalQ > 0 ? totalQ : 100;
      if (a.marking_rules_snapshot_json) {
        try {
          const parsed = resolveCanonicalMarkingRules(JSON.parse(String(a.marking_rules_snapshot_json)), {
            questionCount: totalQ || 100,
          });
          if (parsed && parsed.totalMarks > 0) {
            maxScore = parsed.totalMarks;
          } else if (parsed && parsed.marksPerQuestionDen > 0 && totalQ > 0) {
            maxScore = (totalQ * parsed.marksPerQuestionNum) / parsed.marksPerQuestionDen;
          }
        } catch {}
      }
      const score = Number(a.score || 0);
      const normPct = maxScore > 0 ? Math.max(-100, Math.min(100, (score * 100) / maxScore)) : 0;

      // Update scoped total accumulator directly from raw attempt
      totalAcc.attemptCount++;
      if (a.user_id) totalAcc.users.add(a.user_id);
      if (Number(a.timestamp || 0) > totalAcc.lastAttemptAt) totalAcc.lastAttemptAt = Number(a.timestamp || 0);
      totalAcc.sumScore += score;
      if (totalAcc.attemptCount === 1 || score > totalAcc.highestScore) totalAcc.highestScore = score;
      totalAcc.sumNormalizedPct += normPct;

      let acc = perExamAcc.get(ownerExamId);
      if (!acc) {
        acc = { attemptCount: 0, users: new Set<string>(), lastAttemptAt: 0, sumScore: 0, highestScore: score, sumNormalizedPct: 0 };
        perExamAcc.set(ownerExamId, acc);
      }
      acc.attemptCount++;
      if (a.user_id) acc.users.add(a.user_id);
      if (Number(a.timestamp || 0) > acc.lastAttemptAt) acc.lastAttemptAt = Number(a.timestamp || 0);
      acc.sumScore += score;
      if (acc.attemptCount === 1 || score > acc.highestScore) acc.highestScore = score;
      acc.sumNormalizedPct += normPct;
    }

    const list = visibleExams
      .filter((e) => {
        // When viewing parent with includeChildren=1, hide the empty container itself if only children hold tests/attempts, OR keep if it has direct attempts
        if (requestedExamId && scope.isParentContainer && e.id === requestedExamId) {
          return (perExamAcc.get(e.id)?.attemptCount || 0) > 0;
        }
        return true;
      })
      .map((e) => {
        const acc = perExamAcc.get(e.id);
        const attemptCount = acc ? acc.attemptCount : 0;
        const avgScore = attemptCount > 0 && acc ? Math.round((acc.sumScore / attemptCount) * 10.0) / 10.0 : 0.0;
        const highestScore = attemptCount > 0 && acc ? Math.round(acc.highestScore * 10.0) / 10.0 : 0.0;
        const avgNormalizedPct = attemptCount > 0 && acc ? Math.round((acc.sumNormalizedPct / attemptCount) * 10.0) / 10.0 : 0.0;
        const parentName = e.parent_exam_id ? (scope.examById.get(e.parent_exam_id)?.exam_name || "") : "";
        const diffMeta = buildDeclaredDifficultyMeta(e.ai_difficulty);
        return {
          examId: e.id,
          examName: e.exam_name,
          category: e.category,
          parentExamId: e.parent_exam_id || "",
          parentExamName: parentName,
          attemptCount,
          uniqueUsers: acc ? acc.users.size : 0,
          lastAttemptAt: acc ? acc.lastAttemptAt : 0,
          averageScore: avgScore,
          highestScore,
          avgNormalizedPct,
          ...diffMeta,
        };
      })
      .sort((a, b) => b.attemptCount - a.attemptCount || a.examName.localeCompare(b.examName));

    let scopeSummary: Record<string, unknown> | null = null;
    if (requestedExamId) {
      const targetDiffMeta = buildDeclaredDifficultyMeta(scope.targetExam?.ai_difficulty || "mixed");
      const perfEvidence = await loadExamPerformanceEvidence(db, scope.scopedExamIds, days);
      scopeSummary = {
        examId: requestedExamId,
        examName: scope.targetExam?.exam_name || "",
        parentExamName: scope.parentExamName,
        isParentContainer: scope.isParentContainer,
        childCount: scope.childExams.length,
        windowDays: days,
        sampleCount: totalAcc.attemptCount,
        attemptCount: totalAcc.attemptCount,
        uniqueUsers: totalAcc.users.size,
        lastAttemptAt: totalAcc.lastAttemptAt,
        averageScore: totalAcc.attemptCount > 0 ? Math.round((totalAcc.sumScore / totalAcc.attemptCount) * 10) / 10 : 0,
        highestScore: totalAcc.attemptCount > 0 ? Math.round(totalAcc.highestScore * 10) / 10 : 0,
        avgNormalizedPct: totalAcc.attemptCount > 0 ? Math.round((totalAcc.sumNormalizedPct / totalAcc.attemptCount) * 10) / 10 : 0,
        ...targetDiffMeta,
        difficultyBreakdown: perfEvidence.summary.difficultyBreakdown,
      };
    }

    return c.json({
      success: true,
      parentExamName: scope.parentExamName || null,
      windowDays: days,
      sampleCount: totalAcc.attemptCount,
      scopeSummary,
      data: list,
    });
  } catch (err: any) {
    console.error("[admin/analytics/exams] primary query failed, falling back:", err);
    try {
      const { results } = await db
        .prepare("SELECT * FROM admin_analytics_exams ORDER BY attempt_count DESC, exam_name ASC")
        .all<any>();

      const list = (results || []).map((r) => ({
        examId: r.exam_id,
        examName: r.exam_name,
        category: r.category,
        parentExamId: "",
        parentExamName: "",
        attemptCount: r.attempt_count,
        uniqueUsers: r.unique_users,
        lastAttemptAt: r.last_attempt_at,
        averageScore: 0.0,
        highestScore: 0.0,
        avgNormalizedPct: 0.0,
        declaredDifficulty: "mixed",
        declaredDifficultyLabel: "Mixed",
      }));

      return c.json({ success: true, data: list });
    } catch (fallbackErr: any) {
      console.error("[admin/analytics/exams] fallback failed:", fallbackErr);
      return adminError(c, 500, "ANALYTICS_EXAMS_FAILED", "Unable to load exam analytics");
    }
  }
});

// GET /api/admin/analytics/questions - Scoped raw-answer question analytics (with legacy pre-agg fallback for all-time)
adminDashboardRoutes.get("/analytics/questions", requirePermission("view_analytics_logs"), async (c) => {
  const examId = (c.req.query("examId") || "").trim();
  const includeChildren = c.req.query("includeChildren") === "1" || c.req.query("includeChildren") === "true";
  const { days, cutoffMs: cutoff } = parseAnalyticsDays(c.req.query("days"));
  const db = getReadDb(c.env.DB);

  try {
    const scope = await resolveAnalyticsScope(db, examId, includeChildren);
    const pred = examId
      ? buildExamAttemptPredicate(scope.scopedExamIds, "a.exam_id")
      : { clause: "1 = 1", bindings: [] as string[] };
    const timeSql = cutoff > 0 ? " AND a.timestamp >= ?" : "";
    const rawBinds = cutoff > 0 ? [...pred.bindings, cutoff] : [...pred.bindings];

    const { results: rawRows } = await db
      .prepare(
        `SELECT
           aa.question_id,
           MAX(a.exam_id) AS exam_id,
           MAX(a.exam_name) AS exam_name,
           MAX(aa.question_number) AS question_number,
           MAX(aa.question_text) AS question_text,
           MAX(aa.topic) AS topic,
           COUNT(*) AS attempts,
           SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS correct,
           SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) <> UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS wrong,
           SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) = '' THEN 1 ELSE 0 END) AS unattempted
         FROM attempt_answers aa
         INNER JOIN attempts a ON aa.attempt_id = a.id
         WHERE a.counted = 1 AND ${pred.clause}${timeSql}
         GROUP BY aa.question_id`
      )
      .bind(...rawBinds)
      .all<any>();

    let rows = rawRows || [];
    // Legacy all-time fallback when attempt_answers is empty and days == 0
    if (rows.length === 0 && days === 0) {
      let query = "SELECT * FROM admin_analytics_questions";
      const params: string[] = [];
      if (examId) {
        const aggPred = buildExamAttemptPredicate(scope.scopedExamIds, "exam_id");
        query += ` WHERE ${aggPred.clause}`;
        params.push(...aggPred.bindings);
      }
      const { results: aggRows } = await db.prepare(query).bind(...params).all<any>();
      rows = aggRows || [];
    }

    const list = rows.map((r) => {
      const attempts = Number(r.attempts || 0);
      const wrong = Number(r.wrong || 0);
      const correct = Number(r.correct || 0);
      const wrongRate = attempts > 0 ? (wrong * 100.0) / attempts : 0.0;
      const accuracy = attempts > 0 ? (correct * 100.0) / attempts : 0.0;
      const rawEid = String(r.exam_id || "");
      const sep = rawEid.indexOf("__");
      const ownerId = sep > 0 ? rawEid.slice(0, sep) : rawEid;
      const ownerExam = scope.examById.get(ownerId);
      const parentName = ownerExam?.parent_exam_id
        ? (scope.examById.get(ownerExam.parent_exam_id)?.exam_name || "")
        : scope.parentExamName;

      return {
        id: r.id || `${ownerId}:${r.question_id}`,
        examId: ownerId,
        examName: ownerExam?.exam_name || r.exam_name || "",
        parentExamName: parentName || "",
        questionId: r.question_id,
        questionNumber: Number(r.question_number || 0),
        questionText: String(r.question_text || ""),
        topic: String(r.topic || ""),
        attempts,
        correct,
        wrong,
        unattempted: Number(r.unattempted || 0),
        wrongRate,
        accuracy,
      };
    });

    list.sort((a, b) => b.wrongRate - a.wrongRate || b.wrong - a.wrong || a.questionNumber - b.questionNumber);
    return c.json({
      success: true,
      parentExamName: scope.parentExamName || null,
      windowDays: days,
      sampleCount: list.reduce((sum, x) => sum + x.attempts, 0),
      data: list,
    });
  } catch (err: any) {
    console.error("[admin/analytics/questions] query failed:", err);
    return adminError(c, 500, "ANALYTICS_QUESTIONS_FAILED", "Unable to load question analytics");
  }
});

// GET /api/admin/stats/users - Total and online user counts
adminDashboardRoutes.get("/stats/users", requirePermission("manage_users"), async (c) => {
  const db = c.env.DB;
  const ONLINE_WINDOW_MS = 5 * 60 * 1000;
  const cutoff = Date.now() - ONLINE_WINDOW_MS;

  try {
    const total = await db.prepare("SELECT COUNT(*) as count FROM users").first<{ count: number }>();
    const online = await db
      .prepare("SELECT COUNT(*) as count FROM users WHERE last_active >= ?")
      .bind(cutoff)
      .first<{ count: number }>();

    return c.json({
      success: true,
      data: {
        totalUsers: total?.count || 0,
        onlineUsers: online?.count || 0,
      },
    });
  } catch (err: any) {
    console.error("[admin/stats/users] query failed:", err);
    return adminError(c, 500, "USER_STATS_FAILED", "Unable to load user statistics");
  }
});

// GET /api/admin/export/exams - Safe, chunked one-call export of exam content & questions (NO user/student PII)
adminDashboardRoutes.get("/export/exams", requirePermission("export_data"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");

  const offsetParam = c.req.query("offset");
  const limitParam = c.req.query("limit");

  let offset = 0;
  if (offsetParam !== undefined) {
    if (!/^\d+$/.test(offsetParam)) {
      return adminError(c, 400, "INVALID_OFFSET", "Query parameter 'offset' must be a non-negative integer");
    }
    offset = parseInt(offsetParam, 10);
  }

  let limit = 50;
  if (limitParam !== undefined) {
    if (!/^[1-9]\d*$/.test(limitParam)) {
      return adminError(c, 400, "INVALID_LIMIT", "Query parameter 'limit' must be a positive integer between 1 and 100");
    }
    limit = parseInt(limitParam, 10);
    if (limit > 100) limit = 100;
  }

  try {
    const totalExamsRow = await db.prepare("SELECT COUNT(*) as count FROM exams").first<{ count: number }>();
    const totalQuestionsRow = await db.prepare("SELECT COUNT(*) as count FROM questions").first<{ count: number }>();
    const totalExams = totalExamsRow?.count || 0;
    const totalQuestions = totalQuestionsRow?.count || 0;

    const { results: examRows } = await db
      .prepare("SELECT * FROM exams ORDER BY id ASC LIMIT ? OFFSET ?")
      .bind(limit, offset)
      .all<ExamRow>();

    const exams: ExamRow[] = examRows || [];

    const questionsByExam: Record<string, QuestionRow[]> = {};
    if (exams.length > 0) {
      const examIds = exams.map((e) => e.id);
      const placeholders = examIds.map(() => "?").join(",");
      const { results: questionRows } = await db
        .prepare(`SELECT * FROM questions WHERE exam_id IN (${placeholders}) ORDER BY exam_id ASC, id ASC`)
        .bind(...examIds)
        .all<QuestionRow>();

      for (const q of questionRows || []) {
        if (!questionsByExam[q.exam_id]) {
          questionsByExam[q.exam_id] = [];
        }
        questionsByExam[q.exam_id].push(q);
      }
    }

    let chunkQuestionCount = 0;
    const mappedExams = exams.map((exam) => {
      const qList = questionsByExam[exam.id] || [];
      chunkQuestionCount += qList.length;

      return {
        id: exam.id,
        examName: exam.exam_name,
        category: exam.category || "Other",
        timeLimitMinutes: exam.time_limit_minutes,
        questionCount: qList.length,
        generationPrompt: exam.generation_prompt || "",
        syllabusFileName: exam.syllabus_file_name || "",
        syllabusUrl: exam.syllabus_url || "",
        questions: qList.map((q) => ({
          id: q.id,
          examId: q.exam_id,
          questionText: q.question_text,
          optionA: q.option_a,
          optionB: q.option_b,
          optionC: q.option_c,
          optionD: q.option_d,
          correctAnswer: q.correct_answer,
          explanation: q.explanation || "",
          topic: q.topic || "",
          questionTextHi: q.question_text_hi || "",
          optionAHi: q.option_a_hi || "",
          optionBHi: q.option_b_hi || "",
          optionCHi: q.option_c_hi || "",
          optionDHi: q.option_d_hi || "",
          explanationHi: q.explanation_hi || "",
        })),
      };
    });

    await recordAdminAction(db, user, {
      actionType: "EXAM_EXPORTED",
      description: `Exported backup of ${mappedExams.length} exams and ${chunkQuestionCount} questions (offset ${offset}, limit ${limit})`,
      targetType: "system",
      targetId: "export_exams",
      metadata: {
        offset,
        limit,
        examCount: mappedExams.length,
        questionCount: chunkQuestionCount,
        totalExams,
        totalQuestions,
      },
    });

    const hasMore = offset + mappedExams.length < totalExams;

    return c.json({
      success: true,
      data: {
        exams: mappedExams,
        pagination: {
          offset,
          limit,
          totalExams,
          totalQuestions,
          hasMore,
        },
      },
    });
  } catch (err: any) {
    console.error("[admin/export/exams] export failed:", err);
    return adminError(c, 500, "EXPORT_EXAMS_FAILED", "Failed to assemble exam export");
  }
});

function escapeCsvCell(value: unknown): string {
  let str = value === null || value === undefined ? "" : String(value);
  if (/^\s*[=+\-@\t\r]/.test(str)) {
    str = `'${str}`;
  }
  if (/[",\r\n]/.test(str)) {
    return `"${str.replace(/"/g, '""')}"`;
  }
  return str;
}

function formatCsvTable(headers: string[], rows: unknown[][]): string {
  const lines = [headers.map(escapeCsvCell).join(",")];
  for (const row of rows) {
    lines.push(row.map(escapeCsvCell).join(","));
  }
  return lines.join("\r\n");
}

// GET /api/admin/search?q=... - Permission-scoped Global Admin Search across EVE modules
adminDashboardRoutes.get("/search", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const perms = await getAdminPermissions(db, user?.email, c.env);
  if (!perms) {
    return adminError(c, 403, "PERMISSIONS_UNVERIFIED", "Admin permissions could not be verified");
  }

  const rawQ = (c.req.query("q") || "").trim();
  if (!rawQ) {
    return c.json({
      success: true,
      data: { query: "", students: [], exams: [], generatedTests: [], questions: [], broadcasts: [] },
    });
  }
  if (rawQ.length > 120) {
    return adminError(c, 400, "SEARCH_TOO_LONG", "Search query too long");
  }

  const escaped = rawQ.toLowerCase().replace(/[!%_]/g, (ch) => "!" + ch);
  const pattern = `%${escaped}%`;
  const rawLimit = Number(c.req.query("limit") || 10);
  const limit = Number.isInteger(rawLimit) && rawLimit >= 1 && rawLimit <= 25 ? rawLimit : 10;

  const rightSet = new Set<string>(perms.rights || []);
  const hasRight = (right: string) => perms.isOwner || rightSet.has(right);

  const canUsers = hasRight("manage_users");
  const canExams =
    hasRight("manage_exams") ||
    hasRight("manage_syllabus") ||
    hasRight("manage_generated_tests") ||
    hasRight("manage_questions");
  const canQuestions = hasRight("manage_questions");
  const canBroadcasts = hasRight("send_broadcasts");

  const [students, exams, generatedTests, questions, broadcasts] = await Promise.all([
    canUsers
      ? db
          .prepare(
            `SELECT id, eve_id, email, display_name, category, username, phone, last_active, disabled
             FROM users
             WHERE LOWER(COALESCE(display_name, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(email, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(username, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(category, '')) LIKE ? ESCAPE '!'
             ORDER BY last_active DESC LIMIT ?`
          )
          .bind(pattern, pattern, pattern, pattern, limit)
          .all<any>()
          .then((r) =>
            (r.results || []).map((u) => ({
              id: u.id,
              email: u.email || "",
              displayName: u.display_name || "Student",
              category: u.category || "General",
              username: u.username || "",
              disabled: Boolean(u.disabled),
              lastActive: u.last_active || 0,
            }))
          )
      : Promise.resolve([]),
    canExams
      ? db
          .prepare(
            `SELECT id, exam_name, category, publish_mode, question_count, time_limit_minutes, parent_exam_id
             FROM exams
             WHERE LOWER(COALESCE(exam_name, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(category, '')) LIKE ? ESCAPE '!'
             ORDER BY exam_name ASC LIMIT ?`
          )
          .bind(pattern, pattern, limit)
          .all<any>()
          .then((r) =>
            (r.results || []).map((e) => ({
              id: e.id,
              examName: e.exam_name || "Exam",
              category: e.category || "General",
              publishMode: e.publish_mode || "inherit",
              questionCount: e.question_count || 0,
              timeLimitMinutes: e.time_limit_minutes || 30,
              parentExamId: e.parent_exam_id || "",
            }))
          )
      : Promise.resolve([]),
    canExams
      ? db
          .prepare(
            `SELECT id, exam_id, exam_name, test_number, title, status, question_count, generated_at
             FROM generated_tests
             WHERE LOWER(COALESCE(title, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(exam_name, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(test_number, '')) LIKE ? ESCAPE '!'
             ORDER BY generated_at DESC LIMIT ?`
          )
          .bind(pattern, pattern, pattern, limit)
          .all<any>()
          .then((r) =>
            (r.results || []).map((t) => ({
              id: t.id,
              examId: t.exam_id || "",
              examName: t.exam_name || "",
              testNumber: t.test_number || "",
              title: t.title || "Mock Test",
              status: t.status || "draft",
              questionCount: t.question_count || 0,
              generatedAt: t.generated_at || 0,
            }))
          )
      : Promise.resolve([]),
    canQuestions
      ? db
          .prepare(
            `SELECT q.id, q.exam_id, q.question_text, q.topic, e.exam_name
             FROM questions q
             LEFT JOIN exams e ON e.id = q.exam_id
             WHERE LOWER(COALESCE(q.question_text, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(q.topic, '')) LIKE ? ESCAPE '!'
             ORDER BY q.id DESC LIMIT ?`
          )
          .bind(pattern, pattern, limit)
          .all<any>()
          .then((r) =>
            (r.results || []).map((q) => ({
              id: q.id,
              examId: q.exam_id || "",
              examName: q.exam_name || "",
              questionText: q.question_text || "",
              topic: q.topic || "",
            }))
          )
      : Promise.resolve([]),
    canBroadcasts
      ? db
          .prepare(
            `SELECT id, title, message, sent_at, sent_by
             FROM notifications
             WHERE LOWER(COALESCE(title, '')) LIKE ? ESCAPE '!'
                OR LOWER(COALESCE(message, '')) LIKE ? ESCAPE '!'
             ORDER BY sent_at DESC LIMIT ?`
          )
          .bind(pattern, pattern, limit)
          .all<any>()
          .then((r) =>
            (r.results || []).map((b) => ({
              id: b.id,
              title: b.title || "",
              message: b.message || "",
              sentAt: b.sent_at || 0,
              sentBy: b.sent_by || "",
            }))
          )
      : Promise.resolve([]),
  ]);

  return c.json({
    success: true,
    data: { query: rawQ, students, exams, generatedTests, questions, broadcasts },
  });
});

// GET /api/admin/export/csv?type=students|attempts|questions - CSV Export (export_data right only)
adminDashboardRoutes.get("/export/csv", requirePermission("export_data"), async (c) => {
  const type = String(c.req.query("type") || "").trim().toLowerCase();
  const db = c.env.DB;
  const user = c.get("user");
  const EXPORT_LIMIT = 5000;

  if (!["students", "attempts", "questions"].includes(type)) {
    return adminError(c, 400, "INVALID_EXPORT_TYPE", "Export type must be 'students', 'attempts', or 'questions'");
  }

  let csv = "";
  let rowCount = 0;
  const stamp = new Date().toISOString().slice(0, 10);
  const filename = `eve_${type}_${stamp}.csv`;

  if (type === "students") {
    const perms = await getAdminPermissions(db, user?.email, c.env);
    if (!perms?.isOwner) {
      return adminError(c, 403, "OWNER_ONLY", "Only the Owner can export student PII CSV");
    }
    const { results } = await db
      .prepare(
        `SELECT id, display_name, email, username, phone, category, disabled, last_active, created_at
         FROM users ORDER BY created_at DESC LIMIT ?`
      )
      .bind(EXPORT_LIMIT)
      .all<any>();
    const rows = results || [];
    rowCount = rows.length;
    csv = formatCsvTable(
      ["User ID", "Display Name", "Email", "Username", "Masked Phone", "Category", "Disabled", "Last Active EpochMs", "Created EpochMs"],
      rows.map((u) => [
        u.id || "",
        u.display_name || "",
        u.email || "",
        u.username || "",
        maskPhoneNumber(u.phone).maskedPhone,
        u.category || "General",
        Boolean(u.disabled) ? "true" : "false",
        u.last_active || 0,
        u.created_at || 0,
      ])
    );
  } else if (type === "attempts") {
    const { results } = await db
      .prepare(
        `SELECT id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp
         FROM attempts ORDER BY timestamp DESC LIMIT ?`
      )
      .bind(EXPORT_LIMIT)
      .all<any>();
    const rows = results || [];
    rowCount = rows.length;
    csv = formatCsvTable(
      ["Attempt ID", "User ID", "Student Name", "Exam ID", "Exam Name", "Category", "Score", "Total", "Correct", "Wrong", "Unattempted", "Timestamp EpochMs"],
      rows.map((a) => [
        a.id || "",
        a.user_id || "",
        a.display_name || "",
        a.exam_id || "",
        a.exam_name || "",
        a.category || "",
        a.score ?? 0,
        a.total ?? 0,
        a.correct ?? 0,
        a.wrong ?? 0,
        a.unattempted ?? 0,
        a.timestamp || 0,
      ])
    );
  } else {
    const { results } = await db
      .prepare(
        `SELECT q.id, q.exam_id, e.exam_name, q.topic, q.question_text, q.option_a, q.option_b, q.option_c, q.option_d, q.correct_answer, q.explanation
         FROM questions q LEFT JOIN exams e ON e.id = q.exam_id
         ORDER BY q.exam_id ASC, q.id ASC LIMIT ?`
      )
      .bind(EXPORT_LIMIT)
      .all<any>();
    const rows = results || [];
    rowCount = rows.length;
    csv = formatCsvTable(
      ["Question ID", "Exam ID", "Exam Name", "Topic", "Question", "Option A", "Option B", "Option C", "Option D", "Correct Answer", "Explanation"],
      rows.map((q) => [
        q.id || "",
        q.exam_id || "",
        q.exam_name || "",
        q.topic || "",
        q.question_text || "",
        q.option_a || "",
        q.option_b || "",
        q.option_c || "",
        q.option_d || "",
        q.correct_answer || "",
        q.explanation || "",
      ])
    );
  }

  await recordAdminAction(db, user, {
    actionType: "CSV_EXPORTED",
    description: `Exported ${rowCount} ${type} rows to CSV (${filename})`,
    targetType: "export",
    targetId: type,
    metadata: { type, filename, rowCount },
  });

  return c.json({
    success: true,
    data: { type, filename, csv, rowCount },
  });
});

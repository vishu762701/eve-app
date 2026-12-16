// ============================================================================
// Leaderboard & Rank Routes
// ============================================================================

import { Hono } from "hono";
import { AuthUser, Env, LeaderboardRow, OverallLeaderboardRow } from "../types";
import { EMPTY_LEADERBOARD_THEME, LeaderboardTheme, readAppConfig, resolveLeaderboardTheme } from "../util/appConfig";
import { batchReadRows, getReadDb } from "../util/d1Session";
import {
  matchPublicJsonCache,
  matchStudentEdgeCache,
  storePublicJsonCache,
  storeStudentEdgeCache,
} from "../util/edgeCache";

export const leaderboardRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

export const CUTOFF_CATEGORIES = ["General", "OBC", "EWS", "SC", "ST"] as const;
export type CutoffCategory = (typeof CUTOFF_CATEGORIES)[number];

const CATEGORY_PERCENTILE: Record<CutoffCategory, number> = {
  General: 0.75,
  EWS: 0.70,
  OBC: 0.68,
  SC: 0.60,
  ST: 0.55,
};

const CATEGORY_RATIO_TO_GENERAL: Record<CutoffCategory, number> = {
  General: 1.0,
  EWS: 0.93,
  OBC: 0.90,
  SC: 0.80,
  ST: 0.74,
};

export function normalizeStudentCategory(raw?: string | null): CutoffCategory {
  const clean = String(raw || "").trim().toLowerCase();
  if (clean === "obc" || clean.includes("obc")) return "OBC";
  if (clean === "ews") return "EWS";
  if (clean === "sc") return "SC";
  if (clean === "st") return "ST";
  return "General";
}

function roundHalfMark(val: number): number {
  return Math.round(Math.max(0, val) * 2) / 2;
}

function percentileScore(sortedDesc: number[], percentile: number): number {
  if (sortedDesc.length === 0) return 0;
  if (sortedDesc.length === 1) return sortedDesc[0];
  const sortedAsc = [...sortedDesc].sort((a, b) => a - b);
  const idx = (sortedAsc.length - 1) * percentile;
  const lo = Math.floor(idx);
  const hi = Math.ceil(idx);
  if (lo === hi) return sortedAsc[lo];
  const frac = idx - lo;
  return sortedAsc[lo] * (1 - frac) + sortedAsc[hi] * frac;
}

export interface DynamicCutoffComputation {
  dynamicCutoffs: Record<string, number>;
  manualCutoffs: Record<string, number>;
  effectiveCutoffs: Record<string, number>;
  cutoffSource: "none" | "auto" | "manual" | "mixed";
  mode: "auto" | "manual" | "mixed";
  calibrating: boolean;
}

/**
 * Computes dynamic category-wise qualifying cutoffs from live student leaderboard scores.
 * Requires at least 3 ranked participants before publishing live auto-cutoffs (otherwise marks
 * calibrating: true). Uses direct category percentiles when >= 3 ranked students exist in a
 * category and falls back to standard competitive exam ratios relative to General.
 * Explicit admin manual overrides take precedence per category.
 */
export function computeDynamicCategoryCutoffs(
  rows: Array<{ score: number; total?: number | null; studentCategory?: string | null }>,
  manualCutoffsInput?: Record<string, number> | null
): DynamicCutoffComputation {
  const manualCutoffs: Record<string, number> = {};
  if (manualCutoffsInput && typeof manualCutoffsInput === "object") {
    for (const cat of CUTOFF_CATEGORIES) {
      const v = manualCutoffsInput[cat];
      if (typeof v === "number" && Number.isFinite(v) && v >= 0) {
        manualCutoffs[cat] = Math.round(v * 100) / 100;
      }
    }
  }

  const allScores: number[] = [];
  const byCategory: Record<CutoffCategory, number[]> = {
    General: [],
    OBC: [],
    EWS: [],
    SC: [],
    ST: [],
  };

  for (const row of rows || []) {
    const score = Number(row?.score);
    if (!Number.isFinite(score)) continue;
    allScores.push(score);
    const cat = normalizeStudentCategory(row?.studentCategory);
    byCategory[cat].push(score);
  }

  const calibrating = allScores.length < 3;
  const dynamicCutoffs: Record<string, number> = {};
  if (!calibrating) {
    allScores.sort((a, b) => b - a);
    const generalPool = byCategory.General.length >= 3
      ? [...byCategory.General].sort((a, b) => b - a)
      : allScores;

    const generalCutoff = roundHalfMark(percentileScore(generalPool, CATEGORY_PERCENTILE.General));
    dynamicCutoffs.General = generalCutoff;
    dynamicCutoffs.overall = generalCutoff;

    for (const cat of CUTOFF_CATEGORIES) {
      if (cat === "General") continue;
      const pool = byCategory[cat];
      let val: number;
      if (pool.length >= 3) {
        const sorted = [...pool].sort((a, b) => b - a);
        const rawPct = roundHalfMark(percentileScore(sorted, CATEGORY_PERCENTILE[cat]));
        val = Math.min(generalCutoff, rawPct);
      } else {
        val = roundHalfMark(generalCutoff * CATEGORY_RATIO_TO_GENERAL[cat]);
      }
      dynamicCutoffs[cat] = Math.max(0, val);
    }
  }

  const effectiveCutoffs: Record<string, number> = {};
  for (const cat of CUTOFF_CATEGORIES) {
    if (manualCutoffs[cat] !== undefined) {
      effectiveCutoffs[cat] = manualCutoffs[cat];
    } else if (dynamicCutoffs[cat] !== undefined) {
      effectiveCutoffs[cat] = dynamicCutoffs[cat];
    }
  }
  if (dynamicCutoffs.overall !== undefined && effectiveCutoffs.General !== undefined) {
    effectiveCutoffs.overall = effectiveCutoffs.General;
  }

  const manualKeys = Object.keys(manualCutoffs).length;
  const dynamicKeys = Object.keys(dynamicCutoffs).length;
  let cutoffSource: "none" | "auto" | "manual" | "mixed" = "none";
  if (manualKeys > 0 && dynamicKeys > 0 && manualKeys < CUTOFF_CATEGORIES.length) {
    cutoffSource = "mixed";
  } else if (manualKeys > 0) {
    cutoffSource = "manual";
  } else if (dynamicKeys > 0) {
    cutoffSource = "auto";
  }
  const mode: "auto" | "manual" | "mixed" =
    cutoffSource === "manual" ? "manual" : (cutoffSource === "mixed" ? "mixed" : "auto");

  return {
    dynamicCutoffs,
    manualCutoffs,
    effectiveCutoffs,
    cutoffSource,
    mode,
    calibrating: manualKeys === 0 && calibrating,
  };
}

interface OverallRankSummary {
  rank: number;
  totalParticipants: number;
  score: number;
  total: number;
}

interface ExamPublicStatsBase {
  participants: number;
  topperScore: number;
  averageScore: number;
  mode: "auto" | "manual" | "mixed";
  calibrating: boolean;
  cutoffs: Record<string, number>;
  dynamicCutoffs: Record<string, number>;
  manualCutoffs: Record<string, number>;
  cutoffSource: "none" | "auto" | "manual" | "mixed";
}

interface CachedOverallLeaderboardPublic {
  data: Array<Record<string, any>>;
  theme: LeaderboardTheme;
  totalParticipants: number;
}

interface CachedExamLeaderboardPublic {
  data: Array<Record<string, any>>;
  theme: LeaderboardTheme;
  publicStats: ExamPublicStatsBase;
}

function parseManualCutoffsJson(rawCutoffsStr: string | null | undefined): Record<string, number> {
  try {
    const parsed = JSON.parse(String(rawCutoffsStr || "{}"));
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed;
    }
  } catch {}
  return {};
}

async function fetchCutoffScoreRows(
  db: D1Database,
  examId: string,
  participants: number
): Promise<Array<{ score: number; total?: number | null; studentCategory?: string | null }>> {
  if (participants <= 0) {
    return [];
  }
  try {
    const { results } = await db
      .prepare(
        "SELECT l.score, l.total, COALESCE(u.category, 'General') AS studentCategory FROM leaderboard l LEFT JOIN users u ON u.uid = l.user_id WHERE l.exam_id = ?"
      )
      .bind(examId)
      .all<{ score: number; total?: number | null; studentCategory?: string | null }>();
    return results || [];
  } catch {
    const { results } = await db
      .prepare("SELECT score, total FROM leaderboard WHERE exam_id = ?")
      .bind(examId)
      .all<{ score: number; total?: number | null }>();
    return results || [];
  }
}

function buildExamPublicStatsBase(
  agg: { participants?: number; topperScore?: number | null; avgScore?: number | null } | undefined,
  cutoffScoreRows: Array<{ score: number; total?: number | null; studentCategory?: string | null }>,
  rawCutoffsStr: string | null | undefined
): ExamPublicStatsBase {
  const participants = Number(agg?.participants || 0);
  const topperScore = agg?.topperScore !== null && agg?.topperScore !== undefined ? Number(agg.topperScore) : 0;
  const averageScore =
    agg?.avgScore !== null && agg?.avgScore !== undefined ? Math.round(Number(agg.avgScore) * 10) / 10 : 0;
  const parsedManualCutoffs = parseManualCutoffsJson(rawCutoffsStr);
  const cutoffInfo = computeDynamicCategoryCutoffs(cutoffScoreRows, parsedManualCutoffs);
  return {
    participants,
    topperScore,
    averageScore,
    mode: cutoffInfo.mode,
    calibrating: cutoffInfo.calibrating,
    cutoffs: cutoffInfo.effectiveCutoffs,
    dynamicCutoffs: cutoffInfo.dynamicCutoffs,
    manualCutoffs: cutoffInfo.manualCutoffs,
    cutoffSource: cutoffInfo.cutoffSource,
  };
}

async function resolveOverallUserRank(
  db: D1Database,
  userId: string,
  knownTotalParticipants?: number
): Promise<{ myRank: OverallRankSummary | null; totalParticipants: number }> {
  const myStmt = db
    .prepare("SELECT score, total, accuracy, timestamp FROM overall_leaderboard WHERE user_id = ?")
    .bind(userId);
  let myDoc: any = null;
  let totalParticipants = knownTotalParticipants ?? 0;

  if (knownTotalParticipants === undefined) {
    const totalStmt = db.prepare("SELECT COUNT(*) as count FROM overall_leaderboard");
    const [myRows, totalRows] = await batchReadRows<any>(db, [myStmt, totalStmt]);
    myDoc = myRows[0] || null;
    totalParticipants = Number((totalRows[0] as any)?.count || 0);
  } else {
    myDoc = await myStmt.first<any>();
  }

  if (!myDoc) {
    return { myRank: null, totalParticipants };
  }

  const myAccuracy = myDoc.accuracy || 0;
  const higher = await db
    .prepare(
      `SELECT COUNT(*) as count FROM overall_leaderboard
       WHERE score > ?
          OR (score = ? AND accuracy > ?)
          OR (score = ? AND accuracy = ? AND timestamp < ?)`
    )
    .bind(myDoc.score, myDoc.score, myAccuracy, myDoc.score, myAccuracy, myDoc.timestamp)
    .first<{ count: number }>();

  const rank = (higher?.count || 0) + 1;
  return {
    totalParticipants: Math.max(1, totalParticipants),
    myRank: {
      rank,
      totalParticipants: Math.max(1, totalParticipants),
      score: myDoc.score,
      total: myDoc.total,
    },
  };
}

async function resolveExamUserRank(
  db: D1Database,
  examId: string,
  userId: string,
  participants: number,
  prefetchedMyDoc?: { score: number; time_taken_seconds: number; timestamp: number } | null
): Promise<{
  myRank: number | null;
  myScore: number | null;
  myTimeSeconds: number | null;
  myPercentile: number | null;
}> {
  const myDoc =
    prefetchedMyDoc !== undefined
      ? prefetchedMyDoc
      : await db
          .prepare("SELECT score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
          .bind(examId, userId)
          .first<{ score: number; time_taken_seconds: number; timestamp: number }>();

  if (!myDoc) {
    return { myRank: null, myScore: null, myTimeSeconds: null, myPercentile: null };
  }

  const myTime = myDoc.time_taken_seconds || 0;
  const higher = await db
    .prepare(
      `SELECT COUNT(*) as count FROM leaderboard
       WHERE exam_id = ?
         AND (score > ?
              OR (score = ? AND time_taken_seconds < ?)
              OR (score = ? AND time_taken_seconds = ? AND timestamp < ?))`
    )
    .bind(examId, myDoc.score, myDoc.score, myTime, myDoc.score, myTime, myDoc.timestamp)
    .first<{ count: number }>();

  const myRank = (higher?.count || 0) + 1;
  const effectiveParticipants = Math.max(1, participants);
  const myPercentile =
    effectiveParticipants <= 1
      ? 100
      : Math.round((((effectiveParticipants - myRank) / (effectiveParticipants - 1)) * 100) * 10) / 10;

  return {
    myRank,
    myScore: myDoc.score,
    myTimeSeconds: myTime,
    myPercentile,
  };
}

// GET /api/leaderboard - Top scorers for an exam or overall (optionally with stats & myRank in 1 call)
leaderboardRoutes.get("/", async (c) => {
  const examId = c.req.query("examId") || "overall";
  const limit = Math.min(100, Math.max(1, parseInt(c.req.query("limit") || "50", 10)));
  const includeStatsRaw = String(c.req.query("includeStats") || "").trim().toLowerCase();
  const includeStats = includeStatsRaw === "1" || includeStatsRaw === "true";

  if (!includeStats) {
    const cached = await matchStudentEdgeCache(c, undefined, { allowPublicAdminRead: true });
    if (cached) return cached;
  }

  const db = getReadDb(c.env.DB);
  const user = c.get("user");

  if (examId === "overall") {
    if (!includeStats) {
      const [appConfig, { results }] = await Promise.all([
        readAppConfig(db).catch(() => null),
        db
          .prepare(
            "SELECT user_id, display_name, score, total, timestamp, accuracy FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT ?"
          )
          .bind(limit)
          .all<OverallLeaderboardRow>(),
      ]);
      const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
      const list = (results || []).map((r) => ({
        userId: r.user_id,
        examId: "overall",
        examName: "Overall",
        displayName: r.display_name || "Student",
        score: r.score,
        total: r.total,
        timestamp: r.timestamp,
        accuracy: r.accuracy || 0,
        timeTakenSeconds: 0,
      }));
      return storeStudentEdgeCache(
        c,
        c.json({ success: true, data: list, theme: globalTheme }),
        undefined,
        { allowPublicAdminRead: true }
      );
    }

    const publicCacheKey = `https://eve-edge-cache.internal/api/leaderboard?examId=overall&limit=${limit}&publicStats=1`;
    let publicPayload = await matchPublicJsonCache<CachedOverallLeaderboardPublic>(c, publicCacheKey);
    const cacheStatus = publicPayload ? "HIT" : "MISS";

    if (!publicPayload) {
      const [appConfig, topRows, totalRows] = await Promise.all([
        readAppConfig(db).catch(() => null),
        db
          .prepare(
            "SELECT user_id, display_name, score, total, timestamp, accuracy FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT ?"
          )
          .bind(limit)
          .all<OverallLeaderboardRow>(),
        db.prepare("SELECT COUNT(*) as count FROM overall_leaderboard").first<{ count: number }>(),
      ]);
      const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
      const list = (topRows.results || []).map((r) => ({
        userId: r.user_id,
        examId: "overall",
        examName: "Overall",
        displayName: r.display_name || "Student",
        score: r.score,
        total: r.total,
        timestamp: r.timestamp,
        accuracy: r.accuracy || 0,
        timeTakenSeconds: 0,
      }));
      publicPayload = {
        data: list,
        theme: globalTheme,
        totalParticipants: Number(totalRows?.count || list.length),
      };
      await storePublicJsonCache(c, publicCacheKey, publicPayload);
    }

    const { myRank, totalParticipants } = await resolveOverallUserRank(
      db,
      user.uid,
      publicPayload.totalParticipants
    );
    const topperScore = publicPayload.data.length > 0 ? Number(publicPayload.data[0].score || 0) : (myRank?.score ?? 0);
    const effectiveParticipants = myRank ? myRank.totalParticipants : publicPayload.totalParticipants;
    const myPercentile =
      myRank == null
        ? null
        : effectiveParticipants <= 1
        ? 100
        : Math.round((((effectiveParticipants - myRank.rank) / (effectiveParticipants - 1)) * 100) * 10) / 10;

    c.header("Cache-Control", "no-store");
    c.header("X-Eve-Edge-Cache", cacheStatus);
    return c.json({
      success: true,
      data: publicPayload.data,
      theme: publicPayload.theme,
      myRank,
      stats: {
        participants: effectiveParticipants,
        topperScore,
        averageScore: 0,
        myRank: myRank ? myRank.rank : null,
        myScore: myRank ? myRank.score : null,
        myTimeSeconds: null,
        myPercentile,
        rank: myRank ? myRank.rank : null,
        totalParticipants: effectiveParticipants,
        score: myRank ? myRank.score : null,
        total: myRank ? myRank.total : null,
      },
    });
  }

  const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;
  if (!includeStats) {
    const [appConfig, { results }, examThemeRow] = await Promise.all([
      readAppConfig(db).catch(() => null),
      db
        .prepare(
          "SELECT * FROM leaderboard WHERE exam_id = ? ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT ?"
        )
        .bind(examId, limit)
        .all<LeaderboardRow>(),
      baseExamId
        ? db
            .prepare("SELECT leaderboard_theme FROM exams WHERE id = ?")
            .bind(baseExamId)
            .first<{ leaderboard_theme?: string | null }>()
            .catch(() => null)
        : Promise.resolve(null),
    ]);
    const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
    const list = (results || []).map((r) => ({
      userId: r.user_id,
      examId: r.exam_id,
      examName: r.exam_name,
      displayName: r.display_name || "Student",
      score: r.score,
      total: r.total,
      timestamp: r.timestamp,
      timeTakenSeconds: r.time_taken_seconds || 0,
    }));
    const theme = resolveLeaderboardTheme(examThemeRow?.leaderboard_theme, globalTheme);
    return storeStudentEdgeCache(
      c,
      c.json({ success: true, data: list, theme }),
      undefined,
      { allowPublicAdminRead: true }
    );
  }

  const publicCacheKey = `https://eve-edge-cache.internal/api/leaderboard?examId=${encodeURIComponent(examId)}&limit=${limit}&publicStats=1`;
  let publicPayload = await matchPublicJsonCache<CachedExamLeaderboardPublic>(c, publicCacheKey);
  const cacheStatus = publicPayload ? "HIT" : "MISS";
  let prefetchedMyDoc: { score: number; time_taken_seconds: number; timestamp: number } | null | undefined;

  if (!publicPayload) {
    const [appConfig, lbBatch] = await Promise.all([
      readAppConfig(db).catch(() => null),
      batchReadRows<any>(db, [
        db
          .prepare(
            "SELECT * FROM leaderboard WHERE exam_id = ? ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT ?"
          )
          .bind(examId, limit),
        db
          .prepare("SELECT leaderboard_theme, cutoffs_json FROM exams WHERE id = ?")
          .bind(baseExamId),
        db
          .prepare(
            "SELECT COUNT(*) as participants, MAX(score) as topperScore, AVG(score) as avgScore FROM leaderboard WHERE exam_id = ?"
          )
          .bind(examId),
        db
          .prepare("SELECT score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
          .bind(examId, user.uid),
      ]),
    ]);
    const [topRows, examRows, aggRows, myRows] = lbBatch;
    const examRow = examRows[0] as { leaderboard_theme?: string | null; cutoffs_json?: string | null } | undefined;
    const agg = aggRows[0] as { participants: number; topperScore: number | null; avgScore: number | null } | undefined;
    prefetchedMyDoc = (myRows[0] || null) as { score: number; time_taken_seconds: number; timestamp: number } | null;

    const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
    const theme = resolveLeaderboardTheme(examRow?.leaderboard_theme, globalTheme);
    const list = ((topRows || []) as LeaderboardRow[]).map((r) => ({
      userId: r.user_id,
      examId: r.exam_id,
      examName: r.exam_name,
      displayName: r.display_name || "Student",
      score: r.score,
      total: r.total,
      timestamp: r.timestamp,
      timeTakenSeconds: r.time_taken_seconds || 0,
    }));

    const participants = Number(agg?.participants || 0);
    const cutoffScoreRows = await fetchCutoffScoreRows(db, examId, participants);
    const publicStats = buildExamPublicStatsBase(agg, cutoffScoreRows, examRow?.cutoffs_json);

    publicPayload = { data: list, theme, publicStats };
    await storePublicJsonCache(c, publicCacheKey, publicPayload);
  }

  const userRank = await resolveExamUserRank(
    db,
    examId,
    user.uid,
    publicPayload.publicStats.participants,
    prefetchedMyDoc
  );

  c.header("Cache-Control", "no-store");
  c.header("X-Eve-Edge-Cache", cacheStatus);
  return c.json({
    success: true,
    data: publicPayload.data,
    theme: publicPayload.theme,
    stats: {
      ...publicPayload.publicStats,
      ...userRank,
    },
  });
});

// GET /api/leaderboard/rank - User rank for an exam or overall
leaderboardRoutes.get("/rank", async (c) => {
  const user = c.get("user");
  const examId = c.req.query("examId") || "overall";
  const db = getReadDb(c.env.DB);

  if (examId === "overall") {
    const { myRank } = await resolveOverallUserRank(db, user.uid);
    return c.json({
      success: true,
      data: myRank,
    });
  }

  const [myDoc, total] = await Promise.all([
    db
      .prepare("SELECT score, total, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
      .bind(examId, user.uid)
      .first<{ score: number; total: number; time_taken_seconds: number; timestamp: number }>(),
    db
      .prepare("SELECT COUNT(*) as count FROM leaderboard WHERE exam_id = ?")
      .bind(examId)
      .first<{ count: number }>(),
  ]);

  if (!myDoc) {
    return c.json({ success: true, data: null });
  }

  const myTime = myDoc.time_taken_seconds || 0;
  const higher = await db
    .prepare(
      `SELECT COUNT(*) as count FROM leaderboard
       WHERE exam_id = ?
         AND (score > ?
              OR (score = ? AND time_taken_seconds < ?)
              OR (score = ? AND time_taken_seconds = ? AND timestamp < ?))`
    )
    .bind(examId, myDoc.score, myDoc.score, myTime, myDoc.score, myTime, myDoc.timestamp)
    .first<{ count: number }>();

  const rank = (higher?.count || 0) + 1;
  const totalParticipants = total?.count || 1;

  return c.json({
    success: true,
    data: {
      rank,
      totalParticipants,
      score: myDoc.score,
      total: myDoc.total,
      timeTakenSeconds: myTime,
    },
  });
});

// GET /api/leaderboard/stats?examId=<key>
leaderboardRoutes.get("/stats", async (c) => {
  const user = c.get("user");
  const examId = c.req.query("examId");
  if (!examId) {
    return c.json({ success: false, error: "examId is required" }, 400);
  }

  const db = getReadDb(c.env.DB);
  const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;

  const [aggRows, myRows, examCutoffRow] = await batchReadRows<any>(db, [
    db
      .prepare(
        "SELECT COUNT(*) as participants, MAX(score) as topperScore, AVG(score) as avgScore FROM leaderboard WHERE exam_id = ?"
      )
      .bind(examId),
    db
      .prepare("SELECT score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
      .bind(examId, user.uid),
    db
      .prepare("SELECT cutoffs_json FROM exams WHERE id = ?")
      .bind(baseExamId),
  ]);
  const agg = aggRows[0] as { participants: number; topperScore: number | null; avgScore: number | null } | undefined;
  const myDoc = (myRows[0] || null) as { score: number; time_taken_seconds: number; timestamp: number } | null;
  const rawCutoffsStr = String((examCutoffRow[0] as { cutoffs_json?: string } | undefined)?.cutoffs_json || "{}");

  const participants = Number(agg?.participants || 0);
  const cutoffScoreRows = await fetchCutoffScoreRows(db, examId, participants);
  const publicStats = buildExamPublicStatsBase(agg, cutoffScoreRows, rawCutoffsStr);
  const userRank = await resolveExamUserRank(db, examId, user.uid, participants, myDoc);

  return c.json({
    success: true,
    data: {
      ...publicStats,
      ...userRank,
    },
  });
});

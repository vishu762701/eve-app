// ============================================================================
// Leaderboard & Rank Routes
// ============================================================================

import { Hono } from "hono";
import { AuthUser, Env, LeaderboardRow, OverallLeaderboardRow } from "../types";
import { EMPTY_LEADERBOARD_THEME, readAppConfig, resolveLeaderboardTheme } from "../util/appConfig";
import { batchReadRows, getReadDb } from "../util/d1Session";
import { matchStudentEdgeCache, storeStudentEdgeCache } from "../util/edgeCache";

export const leaderboardRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

// GET /api/leaderboard - Top scorers for an exam or overall
leaderboardRoutes.get("/", async (c) => {
  const cached = await matchStudentEdgeCache(c);
  if (cached) return cached;
  const examId = c.req.query("examId") || "overall";
  const limit = Math.min(100, Math.max(1, parseInt(c.req.query("limit") || "50", 10)));
  const db = getReadDb(c.env.DB);

  const appConfig = await readAppConfig(db).catch(() => null);
  const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;

  if (examId === "overall") {
    const { results } = await db
      .prepare(
        "SELECT user_id, display_name, score, total, timestamp, accuracy FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT ?"
      )
      .bind(limit)
      .all<OverallLeaderboardRow>();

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

    return storeStudentEdgeCache(c, c.json({ success: true, data: list, theme: globalTheme }));
  }

  const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;
  const [{ results }, examThemeRow] = await Promise.all([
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
  return storeStudentEdgeCache(c, c.json({ success: true, data: list, theme }));
});

// GET /api/leaderboard/rank - User rank for an exam or overall
leaderboardRoutes.get("/rank", async (c) => {
  const user = c.get("user");
  const examId = c.req.query("examId") || "overall";
  const db = getReadDb(c.env.DB);

  if (examId === "overall") {
    const myStmt = db
      .prepare("SELECT score, total, accuracy, timestamp FROM overall_leaderboard WHERE user_id = ?")
      .bind(user.uid);
    const totalStmt = db.prepare("SELECT COUNT(*) as count FROM overall_leaderboard");
    const [myRows, totalRows] = await batchReadRows<any>(db, [myStmt, totalStmt]);
    const myDoc = myRows[0] || null;
    const totalRes = totalRows[0] || null;

    if (!myDoc) {
      return c.json({ success: true, data: null });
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
    const totalParticipants = totalRes?.count || 1;

    return c.json({
      success: true,
      data: {
        rank,
        totalParticipants,
        score: myDoc.score,
        total: myDoc.total,
      },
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

  const [aggRows, myRows] = await batchReadRows<any>(db, [
    db
      .prepare(
        "SELECT COUNT(*) as participants, MAX(score) as topperScore, AVG(score) as avgScore FROM leaderboard WHERE exam_id = ?"
      )
      .bind(examId),
    db
      .prepare("SELECT score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
      .bind(examId, user.uid),
  ]);
  const agg = aggRows[0] as { participants: number; topperScore: number | null; avgScore: number | null } | undefined;
  const myDoc = (myRows[0] || null) as { score: number; time_taken_seconds: number; timestamp: number } | null;

  const participants = Number(agg?.participants || 0);
  const topperScore = agg?.topperScore !== null && agg?.topperScore !== undefined ? Number(agg.topperScore) : 0;
  const averageScore =
    agg?.avgScore !== null && agg?.avgScore !== undefined ? Math.round(Number(agg.avgScore) * 10) / 10 : 0;

  if (!myDoc) {
    return c.json({
      success: true,
      data: {
        participants,
        topperScore,
        averageScore,
        myRank: null,
        myScore: null,
        myTimeSeconds: null,
        myPercentile: null,
      },
    });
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
  const myPercentile =
    participants <= 1 ? 100 : Math.round((((participants - myRank) / (participants - 1)) * 100) * 10) / 10;

  return c.json({
    success: true,
    data: {
      participants,
      topperScore,
      averageScore,
      myRank,
      myScore: myDoc.score,
      myTimeSeconds: myTime,
      myPercentile,
    },
  });
});

// ============================================================================
// Leaderboard & Rank Routes
// ============================================================================

import { Hono } from "hono";
import { AuthUser, Env, LeaderboardRow, OverallLeaderboardRow } from "../types";
import { EMPTY_LEADERBOARD_THEME, LeaderboardTheme, readAppConfig, resolveLeaderboardTheme } from "../util/appConfig";
import { batchReadRows, getReadDb } from "../util/d1Session";
import {
  normalizeCutoffCategoryKey,
  normalizeFlexibleCutoffs,
  safeStoredCutoffs,
  STANDARD_CUTOFF_CATEGORIES,
} from "../util/examScoring";
import { getPremiumAccess } from "../services/premiumAccess";
import { buildPremiumRequiredPayload, getPremiumGates } from "../services/premiumGates";
import {
  matchPublicJsonCache,
  matchStudentEdgeCache,
  storePublicJsonCache,
  storeStudentEdgeCache,
} from "../util/edgeCache";
import {
  filterUnseenPublicIdEntries,
  findExamNextRankScore,
  findOverallNextRankScore,
  shouldPersistLeaderboardSnapshot,
} from "../services/leaderboardPerformance";

export const leaderboardRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

export type LeaderboardPeriod = "all_time" | "weekly" | "monthly";

const DAY_MS = 86_400_000;
const WEEK_MS = 7 * DAY_MS;
const MONTH_MS = 30 * DAY_MS;

function normalizeLeaderboardPhotoUrl(raw: unknown): string {
  const val = String(raw || "").trim();
  if (!val) return "";
  if (val.startsWith("/api/") || val.startsWith("https://") || val.startsWith("http://")) {
    return val;
  }
  return "";
}

async function loadUserPhotoUrlMap(db: D1Database, rawUserIds: string[]): Promise<Map<string, string>> {
  const out = new Map<string, string>();
  const unique = Array.from(new Set(rawUserIds.map((u) => String(u || "").trim()).filter(Boolean)));
  if (unique.length === 0) return out;
  try {
    for (let i = 0; i < unique.length; i += 80) {
      const chunk = unique.slice(i, i + 80);
      const placeholders = chunk.map(() => "?").join(", ");
      const { results } = await db
        .prepare(`SELECT id, photo_url FROM users WHERE id IN (${placeholders})`)
        .bind(...chunk)
        .all<{ id: string; photo_url?: string | null }>();
      for (const row of results || []) {
        const uid = String(row?.id || "").trim();
        const photo = normalizeLeaderboardPhotoUrl(row?.photo_url);
        if (uid && photo) {
          out.set(uid, photo);
        }
      }
    }
  } catch {
    // Best-effort for legacy/minimal test schemas without users.photo_url
  }
  return out;
}

export function normalizeLeaderboardPeriod(raw?: string | null): LeaderboardPeriod {
  const clean = String(raw || "").trim().toLowerCase();
  if (clean === "weekly" || clean === "week" || clean === "7d") return "weekly";
  if (clean === "monthly" || clean === "month" || clean === "30d") return "monthly";
  return "all_time";
}

export async function makeOpaqueLeaderboardId(
  userId: string,
  env?: Partial<Pick<Env, "STUDENT_JWT_SECRET" | "FIREBASE_PROJECT_ID">> | null
): Promise<string> {
  const cleanUid = String(userId || "").trim();
  if (!cleanUid) return "";
  const salt = String(env?.STUDENT_JWT_SECRET || env?.FIREBASE_PROJECT_ID || "eve-lb-public-id");
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(`${cleanUid}|${salt}`)
  );
  const bytes = new Uint8Array(digest);
  let hex = "";
  for (let i = 0; i < 8; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return `pub_${hex}`;
}

function getUtcDayKey(nowMs: number): string {
  return new Date(nowMs).toISOString().slice(0, 10);
}

export const CUTOFF_CATEGORIES = STANDARD_CUTOFF_CATEGORIES;

const CATEGORY_PERCENTILE: Record<string, number> = {
  General: 0.75,
  EWS: 0.70,
  "OBC (NCL)": 0.68,
  "MBC (NCL)": 0.66,
  SC: 0.60,
  ST: 0.55,
  PwD: 0.50,
};

export function normalizeStudentCategory(raw?: string | null, isPwd?: boolean): string {
  return normalizeCutoffCategoryKey(raw, isPwd);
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

export interface SmartAutoCategoryEntry {
  status: "ready" | "insufficient_data";
  cutoff: number | null;
  sampleCount: number;
  requiredSample: number;
  estimated: true;
}

export interface SmartAutoCutoffsSummary {
  estimated: true;
  minSample: number;
  totalSampleCount: number;
  sampleCount: Record<string, number>;
  statusByCategory: Record<string, "ready" | "insufficient_data">;
  categories: Record<string, SmartAutoCategoryEntry>;
}

export interface DynamicCutoffComputation {
  dynamicCutoffs: Record<string, number>;
  manualCutoffs: Record<string, number>;
  officialCutoffs: Record<string, number>;
  officialCutoffYear: number;
  effectiveCutoffs: Record<string, number>;
  cutoffMode: "off" | "manual" | "auto";
  cutoffSource: "none" | "auto" | "manual" | "mixed" | "official";
  mode: "auto" | "manual" | "mixed";
  calibrating: boolean;
  estimated: boolean;
  smartAutoCutoffs: SmartAutoCutoffsSummary;
}

export interface CutoffComputationOptions {
  minSample?: number;
  cutoffMode?: "off" | "manual" | "auto" | null;
  officialCutoffs?: Record<string, number> | null;
  officialCutoffYear?: number;
}

/**
 * Computes honest category-wise Smart Auto Cutoffs + Manual Overrides + Official PY Cutoffs:
 * - Extensible keyed category registry (General, EWS, OBC (NCL), MBC (NCL), SC, ST, PwD, plus custom keys)
 * - Smart Auto Cutoff always sets `estimated: true`, per-category `sampleCount`, and `"insufficient_data"`
 *   whenever a category has fewer than `minSample` (default 30) real EVE attempts — never fabricating
 *   synthetic estimates for unrepresented categories or conflating estimates with official cutoffs.
 */
export function computeDynamicCategoryCutoffs(
  rows: Array<{ score: number; total?: number | null; studentCategory?: string | null; isPwd?: number | boolean | null }>,
  manualCutoffsInput?: Record<string, number> | null,
  options?: CutoffComputationOptions
): DynamicCutoffComputation {
  const minSample = Math.max(1, Math.round(Number(options?.minSample ?? 30) || 30));
  const manualCutoffs = normalizeFlexibleCutoffs(manualCutoffsInput) || {};
  const officialCutoffs = normalizeFlexibleCutoffs(options?.officialCutoffs) || {};
  const officialCutoffYear = Math.max(0, Math.round(Number(options?.officialCutoffYear || 0)));

  const orderedCategories = new Set<string>(CUTOFF_CATEGORIES);
  for (const k of Object.keys(manualCutoffs)) orderedCategories.add(k);
  for (const k of Object.keys(officialCutoffs)) orderedCategories.add(k);

  const byCategory = new Map<string, number[]>();
  for (const cat of orderedCategories) {
    byCategory.set(cat, []);
  }

  let totalSampleCount = 0;
  for (const row of rows || []) {
    const score = Number(row?.score);
    if (!Number.isFinite(score)) continue;
    totalSampleCount++;
    const cat = normalizeStudentCategory(row?.studentCategory, Boolean(row?.isPwd));
    if (!byCategory.has(cat)) {
      orderedCategories.add(cat);
      byCategory.set(cat, []);
    }
    byCategory.get(cat)!.push(score);
  }

  const sampleCount: Record<string, number> = {};
  const statusByCategory: Record<string, "ready" | "insufficient_data"> = {};
  const smartCategories: Record<string, SmartAutoCategoryEntry> = {};
  const dynamicCutoffs: Record<string, number> = {};

  const generalScores = byCategory.get("General") || [];
  let generalCutoff: number | null = null;
  if (generalScores.length >= minSample) {
    const sortedGen = [...generalScores].sort((a, b) => b - a);
    generalCutoff = roundHalfMark(percentileScore(sortedGen, CATEGORY_PERCENTILE.General));
  }

  for (const cat of orderedCategories) {
    const pool = byCategory.get(cat) || [];
    const cnt = pool.length;
    sampleCount[cat] = cnt;
    if (cnt >= minSample) {
      const sorted = [...pool].sort((a, b) => b - a);
      const pct = CATEGORY_PERCENTILE[cat] ?? 0.68;
      let val = roundHalfMark(percentileScore(sorted, pct));
      if (cat !== "General" && generalCutoff !== null) {
        val = Math.min(generalCutoff, val);
      }
      val = Math.max(0, val);
      dynamicCutoffs[cat] = val;
      statusByCategory[cat] = "ready";
      smartCategories[cat] = {
        status: "ready",
        cutoff: val,
        sampleCount: cnt,
        requiredSample: minSample,
        estimated: true,
      };
    } else {
      statusByCategory[cat] = "insufficient_data";
      smartCategories[cat] = {
        status: "insufficient_data",
        cutoff: null,
        sampleCount: cnt,
        requiredSample: minSample,
        estimated: true,
      };
    }
  }
  if (dynamicCutoffs.General !== undefined) {
    dynamicCutoffs.overall = dynamicCutoffs.General;
  }

  const manualKeys = Object.keys(manualCutoffs).length;
  const dynamicKeys = Object.keys(dynamicCutoffs).filter((k) => k !== "overall").length;
  const requestedMode = options?.cutoffMode ?? null;
  const resolvedCutoffMode: "off" | "manual" | "auto" =
    requestedMode === "off" || requestedMode === "manual" || requestedMode === "auto"
      ? requestedMode
      : dynamicKeys > 0
      ? "auto"
      : manualKeys > 0
      ? "manual"
      : "auto";

  const effectiveCutoffs: Record<string, number> = {};
  if (resolvedCutoffMode === "manual") {
    for (const [k, v] of Object.entries(manualCutoffs)) {
      effectiveCutoffs[k] = v;
    }
  } else if (resolvedCutoffMode === "auto") {
    for (const cat of orderedCategories) {
      if (manualCutoffs[cat] !== undefined) {
        effectiveCutoffs[cat] = manualCutoffs[cat];
      } else if (dynamicCutoffs[cat] !== undefined) {
        effectiveCutoffs[cat] = dynamicCutoffs[cat];
      }
    }
    // Preserve direct legacy "OBC" key if provided manually
    if (manualCutoffs.OBC !== undefined && effectiveCutoffs.OBC === undefined) {
      effectiveCutoffs.OBC = manualCutoffs.OBC;
    }
  }
  if (effectiveCutoffs.General !== undefined) {
    effectiveCutoffs.overall = effectiveCutoffs.General;
  }

  let cutoffSource: "none" | "auto" | "manual" | "mixed" | "official" = "none";
  if (resolvedCutoffMode === "off") {
    cutoffSource = Object.keys(officialCutoffs).length > 0 ? "official" : "none";
  } else if (manualKeys > 0 && dynamicKeys > 0 && resolvedCutoffMode === "auto") {
    cutoffSource = "mixed";
  } else if (manualKeys > 0) {
    cutoffSource = "manual";
  } else if (dynamicKeys > 0) {
    cutoffSource = "auto";
  } else if (Object.keys(officialCutoffs).length > 0) {
    cutoffSource = "official";
  }

  const mode: "auto" | "manual" | "mixed" =
    cutoffSource === "manual" ? "manual" : cutoffSource === "mixed" ? "mixed" : "auto";
  const calibrating =
    resolvedCutoffMode === "auto" && manualKeys === 0 && dynamicKeys === 0;

  return {
    dynamicCutoffs,
    manualCutoffs,
    officialCutoffs,
    officialCutoffYear,
    effectiveCutoffs,
    cutoffMode: resolvedCutoffMode,
    cutoffSource,
    mode,
    calibrating,
    estimated: resolvedCutoffMode === "auto" && dynamicKeys > 0,
    smartAutoCutoffs: {
      estimated: true,
      minSample,
      totalSampleCount,
      sampleCount,
      statusByCategory,
      categories: smartCategories,
    },
  };
}

interface OverallRankSummary {
  rank: number;
  totalParticipants: number;
  score: number;
  total: number;
  rankDelta?: number | null;
  nextRankScoreGap?: number | null;
  nextRankTargetRank?: number | null;
  nextRankScore?: number | null;
  publicId?: string;
}

interface ExamPublicStatsBase {
  participants: number;
  topperScore: number;
  averageScore: number;
  mode: "auto" | "manual" | "mixed";
  cutoffMode: "off" | "manual" | "auto";
  calibrating: boolean;
  estimated: boolean;
  cutoffs: Record<string, number>;
  dynamicCutoffs: Record<string, number>;
  manualCutoffs: Record<string, number>;
  officialCutoffs: Record<string, number>;
  officialCutoffYear: number;
  smartAutoCutoffs: SmartAutoCutoffsSummary;
  cutoffSource: "none" | "auto" | "manual" | "mixed" | "official";
  showRankDelta: boolean;
}

interface CachedOverallLeaderboardPublic {
  data: Array<Record<string, any>>;
  theme: LeaderboardTheme;
  totalParticipants: number;
  showRankDelta: boolean;
  rawScoresByRank?: number[];
  prevRankByUid?: Record<string, number>;
}

interface CachedExamLeaderboardPublic {
  data: Array<Record<string, any>>;
  theme: LeaderboardTheme;
  publicStats: ExamPublicStatsBase;
  rawScoresByRank?: number[];
  prevRankByUid?: Record<string, number>;
}

interface WindowedRankedRow {
  userId: string;
  displayName: string;
  examId: string;
  examName: string;
  score: number;
  total: number;
  accuracy: number;
  timestamp: number;
  timeTakenSeconds: number;
  testsTaken?: number;
}

async function queryWindowedRankedRows(
  db: D1Database,
  examId: string,
  minTimestampInclusive: number,
  maxTimestampExclusive: number | null = null
): Promise<WindowedRankedRow[]> {
  const isOverall = examId === "overall";
  const hasMax = maxTimestampExclusive !== null;
  const maxClause = hasMax ? " AND timestamp < ?" : "";
  try {
    if (isOverall) {
      const binds: any[] = [minTimestampInclusive, ...(hasMax ? [maxTimestampExclusive] : [])];
      const { results } = await db
        .prepare(
          `SELECT a.user_id,
                  COALESCE(NULLIF(NULLIF(MAX(a.display_name), ''), 'Student'), NULLIF(MAX(u.display_name), ''), 'Student') AS display_name,
                  ROUND(SUM(a.score), 2) AS score,
                  SUM(a.total) AS total,
                  SUM(a.correct) AS total_correct,
                  COUNT(*) AS tests_taken,
                  MAX(a.timestamp) AS timestamp
           FROM attempts a
           LEFT JOIN users u ON u.id = a.user_id
           WHERE COALESCE(a.counted, 1) = 1
             AND a.timestamp >= ?${maxClause.replace(/timestamp/g, "a.timestamp")}
           GROUP BY a.user_id`
        )
        .bind(...binds)
        .all<{
          user_id: string;
          display_name: string;
          score: number;
          total: number;
          total_correct: number;
          tests_taken: number;
          timestamp: number;
        }>();

      const rows: WindowedRankedRow[] = (results || []).map((r) => {
        const tot = Number(r.total || 0);
        const corr = Number(r.total_correct || 0);
        return {
          userId: String(r.user_id || ""),
          displayName: String(r.display_name || "Student"),
          examId: "overall",
          examName: "Overall",
          score: Number(r.score || 0),
          total: tot,
          accuracy: tot > 0 ? Math.round((corr * 100) / tot) : 0,
          timestamp: Number(r.timestamp || 0),
          timeTakenSeconds: 0,
          testsTaken: Number(r.tests_taken || 0),
        };
      });
      rows.sort((a, b) => {
        if (b.score !== a.score) return b.score - a.score;
        if (b.accuracy !== a.accuracy) return b.accuracy - a.accuracy;
        return a.timestamp - b.timestamp;
      });
      return rows;
    }

    const binds: any[] = [examId, minTimestampInclusive, ...(hasMax ? [maxTimestampExclusive] : [])];
    const { results } = await db
      .prepare(
        `SELECT a.user_id, a.exam_id, a.exam_name,
                COALESCE(NULLIF(NULLIF(a.display_name, ''), 'Student'), NULLIF(u.display_name, ''), 'Student') AS display_name,
                a.score, a.total, a.correct,
                COALESCE(a.time_taken_seconds, 0) AS time_taken_seconds, a.timestamp
         FROM attempts a
         LEFT JOIN users u ON u.id = a.user_id
         WHERE a.exam_id = ?
           AND COALESCE(a.counted, 1) = 1
           AND a.timestamp >= ?${maxClause.replace(/timestamp/g, "a.timestamp")}`
      )
      .bind(...binds)
      .all<{
        user_id: string;
        exam_id: string;
        exam_name: string;
        display_name: string;
        score: number;
        total: number;
        correct: number;
        time_taken_seconds: number;
        timestamp: number;
      }>();

    const bestByUser = new Map<string, WindowedRankedRow>();
    for (const r of results || []) {
      const uid = String(r.user_id || "");
      if (!uid) continue;
      const tot = Number(r.total || 0);
      const acc = tot > 0 ? Math.round((Number(r.correct || 0) * 100) / tot) : 0;
      const candidate: WindowedRankedRow = {
        userId: uid,
        displayName: String(r.display_name || "Student"),
        examId: String(r.exam_id || examId),
        examName: String(r.exam_name || "Mock Test"),
        score: Number(r.score || 0),
        total: tot,
        accuracy: acc,
        timestamp: Number(r.timestamp || 0),
        timeTakenSeconds: Number(r.time_taken_seconds || 0),
      };
      const prev = bestByUser.get(uid);
      if (
        !prev ||
        candidate.score > prev.score ||
        (candidate.score === prev.score &&
          ((prev.timeTakenSeconds === 0 && candidate.timeTakenSeconds > 0 ? false : candidate.timeTakenSeconds < prev.timeTakenSeconds) ||
            (candidate.timeTakenSeconds === prev.timeTakenSeconds && candidate.timestamp < prev.timestamp)))
      ) {
        bestByUser.set(uid, candidate);
      }
    }
    const rows = Array.from(bestByUser.values());
    rows.sort((a, b) => {
      if (b.score !== a.score) return b.score - a.score;
      if (a.timeTakenSeconds !== b.timeTakenSeconds) return a.timeTakenSeconds - b.timeTakenSeconds;
      return a.timestamp - b.timestamp;
    });
    return rows;
  } catch {
    return [];
  }
}

async function resolvePreviousRankMap(
  db: D1Database,
  scopeKey: string,
  period: LeaderboardPeriod,
  nowMs: number
): Promise<Map<string, number>> {
  const prevMap = new Map<string, number>();
  const todayDay = getUtcDayKey(nowMs);
  try {
    const snapDayRow = await db
      .prepare(
        `SELECT snapshot_day
         FROM leaderboard_rank_snapshots
         WHERE scope_key = ? AND period = ? AND snapshot_day != ?
         ORDER BY updated_at DESC, snapshot_day DESC
         LIMIT 1`
      )
      .bind(scopeKey, period, todayDay)
      .first<{ snapshot_day?: string }>();
    if (snapDayRow?.snapshot_day) {
      const { results } = await db
        .prepare(
          "SELECT user_id, rank FROM leaderboard_rank_snapshots WHERE scope_key = ? AND period = ? AND snapshot_day = ?"
        )
        .bind(scopeKey, period, snapDayRow.snapshot_day)
        .all<{ user_id: string; rank: number }>();
      for (const r of results || []) {
        if (r.user_id && Number(r.rank) > 0) {
          prevMap.set(String(r.user_id), Number(r.rank));
        }
      }
      if (prevMap.size > 0) return prevMap;
    }
  } catch {
    // Snapshot table optional in minimal pre-0055 fixtures
  }

  let prevStart = 0;
  let prevEnd = nowMs - DAY_MS;
  if (period === "weekly") {
    prevStart = nowMs - 2 * WEEK_MS;
    prevEnd = nowMs - WEEK_MS;
  } else if (period === "monthly") {
    prevStart = nowMs - 2 * MONTH_MS;
    prevEnd = nowMs - MONTH_MS;
  }
  const prevRows = await queryWindowedRankedRows(db, scopeKey, prevStart, prevEnd);
  for (let i = 0; i < prevRows.length; i++) {
    prevMap.set(prevRows[i].userId, i + 1);
  }
  return prevMap;
}

async function persistSnapshotAndPublicIdsBestEffort(
  db: D1Database,
  scopeKey: string,
  period: LeaderboardPeriod,
  entries: Array<{ rawUserId: string; publicId: string; rank: number; score: number }>,
  nowMs: number
): Promise<void> {
  if (entries.length === 0) return;
  const todayDay = getUtcDayKey(nowMs);
  try {
    const slice = entries.slice(0, 100);
    const stmts: D1PreparedStatement[] = [];
    const unseenPublicIds = filterUnseenPublicIdEntries(db, slice, nowMs);
    for (const item of unseenPublicIds) {
      stmts.push(
        db
          .prepare(
            "INSERT OR IGNORE INTO leaderboard_public_ids (public_id, user_id, created_at) VALUES (?, ?, ?)"
          )
          .bind(item.publicId, item.rawUserId, nowMs)
      );
    }
    if (shouldPersistLeaderboardSnapshot(db, scopeKey, period, todayDay, nowMs)) {
      for (const item of slice) {
        if (!item.rawUserId || !item.publicId) continue;
        stmts.push(
          db
            .prepare(
              "INSERT OR IGNORE INTO leaderboard_rank_snapshots (scope_key, period, snapshot_day, user_id, rank, score, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
            )
            .bind(scopeKey, period, todayDay, item.rawUserId, item.rank, item.score, nowMs)
        );
      }
    }
    if (stmts.length > 0) {
      await db.batch(stmts);
    }
  } catch {
    // Best-effort snapshot/id mapping; never fail leaderboard reads on read-replica or pre-0055 fixtures
  }
}

function parseManualCutoffsJson(rawCutoffsStr: string | null | undefined): Record<string, number> {
  return safeStoredCutoffs(rawCutoffsStr);
}

async function fetchCutoffScoreRows(
  db: D1Database,
  examId: string,
  participants: number
): Promise<Array<{ score: number; total?: number | null; studentCategory?: string | null; isPwd?: number | boolean | null }>> {
  if (participants <= 0) {
    return [];
  }
  try {
    const { results } = await db
      .prepare(
        `SELECT l.score, l.total, COALESCE(u.category, 'General') AS studentCategory, COALESCE(u.pwd, 0) AS isPwd
         FROM leaderboard l
         LEFT JOIN users u ON (u.id = l.user_id OR u.uid = l.user_id)
         WHERE l.exam_id = ?`
      )
      .bind(examId)
      .all<{ score: number; total?: number | null; studentCategory?: string | null; isPwd?: number | null }>();
    return results || [];
  } catch {
    try {
      const { results } = await db
        .prepare(
          `SELECT l.score, l.total, COALESCE(u.category, 'General') AS studentCategory
           FROM leaderboard l
           LEFT JOIN users u ON (u.id = l.user_id OR u.uid = l.user_id)
           WHERE l.exam_id = ?`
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
}

interface ExamCutoffRowMeta {
  cutoffs_json?: string | null;
  cutoff_mode?: string | null;
  official_cutoff_year?: number | null;
  official_cutoffs_json?: string | null;
  auto_cutoff_min_sample?: number | null;
  enable_leaderboard?: number | null;
}

function buildExamPublicStatsBase(
  agg: { participants?: number; topperScore?: number | null; avgScore?: number | null } | undefined,
  cutoffScoreRows: Array<{ score: number; total?: number | null; studentCategory?: string | null; isPwd?: number | boolean | null }>,
  examRowOrCutoffs: string | ExamCutoffRowMeta | null | undefined,
  showRankDelta: boolean = true
): ExamPublicStatsBase {
  const participants = Number(agg?.participants || 0);
  const topperScore = agg?.topperScore !== null && agg?.topperScore !== undefined ? Number(agg.topperScore) : 0;
  const averageScore =
    agg?.avgScore !== null && agg?.avgScore !== undefined ? Math.round(Number(agg.avgScore) * 10) / 10 : 0;
  const meta: ExamCutoffRowMeta =
    typeof examRowOrCutoffs === "string" || !examRowOrCutoffs
      ? { cutoffs_json: typeof examRowOrCutoffs === "string" ? examRowOrCutoffs : "{}" }
      : examRowOrCutoffs;
  const parsedManualCutoffs = parseManualCutoffsJson(meta.cutoffs_json);
  const parsedOfficialCutoffs = parseManualCutoffsJson(meta.official_cutoffs_json);
  const officialYear = Math.max(0, Number(meta.official_cutoff_year || 0));
  const minSample = Math.max(1, Number(meta.auto_cutoff_min_sample ?? 30) || 30);
  const rawMode = String(meta.cutoff_mode || "").trim().toLowerCase();
  const explicitMode: "off" | "manual" | "auto" | null =
    rawMode === "off" || rawMode === "manual" || rawMode === "auto" ? rawMode : null;
  const cutoffInfo = computeDynamicCategoryCutoffs(cutoffScoreRows, parsedManualCutoffs, {
    minSample,
    cutoffMode: explicitMode,
    officialCutoffs: parsedOfficialCutoffs,
    officialCutoffYear: officialYear,
  });
  return {
    participants,
    topperScore,
    averageScore,
    mode: cutoffInfo.mode,
    cutoffMode: cutoffInfo.cutoffMode,
    calibrating: cutoffInfo.calibrating,
    estimated: cutoffInfo.estimated,
    cutoffs: cutoffInfo.effectiveCutoffs,
    dynamicCutoffs: cutoffInfo.dynamicCutoffs,
    manualCutoffs: cutoffInfo.manualCutoffs,
    officialCutoffs: cutoffInfo.officialCutoffs,
    officialCutoffYear: cutoffInfo.officialCutoffYear,
    smartAutoCutoffs: cutoffInfo.smartAutoCutoffs,
    cutoffSource: cutoffInfo.cutoffSource,
    showRankDelta,
  };
}

async function resolveOverallUserRank(
  db: D1Database,
  userId: string,
  knownTotalParticipants?: number
): Promise<{
  myRank: OverallRankSummary | null;
  totalParticipants: number;
  nextRankScoreGap: number | null;
  nextRankTargetRank: number | null;
  nextRankScore: number | null;
}> {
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
    return {
      myRank: null,
      totalParticipants,
      nextRankScoreGap: null,
      nextRankTargetRank: null,
      nextRankScore: null,
    };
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
  let nextRankScoreGap: number | null = 0;
  let nextRankTargetRank: number | null = 1;
  let nextRankScore: number | null = Number(myDoc.score || 0);
  if (rank > 1) {
    nextRankTargetRank = rank - 1;
    const aboveScore = await findOverallNextRankScore(db, Number(myDoc.score || 0), myAccuracy, Number(myDoc.timestamp || 0));
    if (typeof aboveScore === "number") {
      nextRankScore = aboveScore;
      nextRankScoreGap = Math.max(0, Math.round((nextRankScore - Number(myDoc.score || 0)) * 100) / 100);
    } else {
      nextRankScore = null;
      nextRankScoreGap = null;
    }
  }
  return {
    totalParticipants: Math.max(1, totalParticipants),
    nextRankScoreGap,
    nextRankTargetRank,
    nextRankScore,
    myRank: {
      rank,
      totalParticipants: Math.max(1, totalParticipants),
      score: myDoc.score,
      total: myDoc.total,
      nextRankScoreGap,
      nextRankTargetRank,
      nextRankScore,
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
  nextRankScoreGap: number | null;
  nextRankTargetRank: number | null;
  nextRankScore: number | null;
}> {
  const myDoc =
    prefetchedMyDoc !== undefined
      ? prefetchedMyDoc
      : await db
          .prepare("SELECT score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = ? AND user_id = ?")
          .bind(examId, userId)
          .first<{ score: number; time_taken_seconds: number; timestamp: number }>();

  if (!myDoc) {
    return {
      myRank: null,
      myScore: null,
      myTimeSeconds: null,
      myPercentile: null,
      nextRankScoreGap: null,
      nextRankTargetRank: null,
      nextRankScore: null,
    };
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

  let nextRankScoreGap: number | null = 0;
  let nextRankTargetRank: number | null = 1;
  let nextRankScore: number | null = Number(myDoc.score || 0);
  if (myRank > 1) {
    nextRankTargetRank = myRank - 1;
    const aboveScore = await findExamNextRankScore(db, examId, Number(myDoc.score || 0), myTime, Number(myDoc.timestamp || 0));
    if (typeof aboveScore === "number") {
      nextRankScore = aboveScore;
      nextRankScoreGap = Math.max(0, Math.round((nextRankScore - Number(myDoc.score || 0)) * 100) / 100);
    } else {
      nextRankScore = null;
      nextRankScoreGap = null;
    }
  }

  return {
    myRank,
    myScore: myDoc.score,
    myTimeSeconds: myTime,
    myPercentile,
    nextRankScoreGap,
    nextRankTargetRank,
    nextRankScore,
  };
}

// GET /api/leaderboard - Top scorers for an exam or overall (All-Time / Weekly / Monthly, rankDelta, opaque IDs)
leaderboardRoutes.get("/", async (c) => {
  const examId = c.req.query("examId") || "overall";
  const period = normalizeLeaderboardPeriod(c.req.query("period"));
  const limit = Math.min(100, Math.max(1, parseInt(c.req.query("limit") || "50", 10)));
  const includeStatsRaw = String(c.req.query("includeStats") || "").trim().toLowerCase();
  const includeStats = includeStatsRaw === "1" || includeStatsRaw === "true";

  const db = getReadDb(c.env.DB);
  const writeDb = c.env.DB;
  const user = c.get("user");
  const now = Date.now();
  const baseExamIdForToggle = examId.includes("__") ? examId.split("__")[0] : examId;
  if (examId !== "overall" && baseExamIdForToggle && !user?.isAdmin) {
    try {
      const lbRow = await db
        .prepare("SELECT COALESCE(enable_leaderboard, 1) AS elb FROM exams WHERE id = ?")
        .bind(baseExamIdForToggle)
        .first<{ elb: number }>();
      if (lbRow && lbRow.elb === 0) {
        return c.json(
          { success: false, code: "LEADERBOARD_DISABLED", error: "Leaderboard is disabled for this exam." },
          403
        );
      }
    } catch {}
  }

  if (!includeStats && period === "all_time") {
    const cached = await matchStudentEdgeCache(c, undefined, { allowPublicAdminRead: true });
    if (cached) return cached;
  }

  const selfPublicId = user?.uid ? await makeOpaqueLeaderboardId(user.uid, c.env) : "";

  if (period !== "all_time") {
    const windowStart = period === "weekly" ? now - WEEK_MS : now - MONTH_MS;
    const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;
    const [appConfig, examMeta, rankedAll, prevRankMap] = await Promise.all([
      readAppConfig(db).catch(() => null),
      examId !== "overall" && baseExamId
        ? db
            .prepare(
              `SELECT leaderboard_theme, cutoffs_json,
                      COALESCE(cutoff_mode, 'off') AS cutoff_mode,
                      COALESCE(official_cutoff_year, 0) AS official_cutoff_year,
                      COALESCE(official_cutoffs_json, '{}') AS official_cutoffs_json,
                      COALESCE(auto_cutoff_min_sample, 30) AS auto_cutoff_min_sample,
                      COALESCE(enable_leaderboard, 1) AS enable_leaderboard
               FROM exams WHERE id = ?`
            )
            .bind(baseExamId)
            .first<ExamCutoffRowMeta & { leaderboard_theme?: string | null }>()
            .catch(() => null)
        : Promise.resolve(null),
      queryWindowedRankedRows(db, examId, windowStart, null),
      resolvePreviousRankMap(db, examId, period, now),
    ]);
    const showRankDelta = appConfig ? appConfig.showLeaderboardRankDelta : true;
    const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
    const theme =
      examId === "overall"
        ? globalTheme
        : resolveLeaderboardTheme(examMeta?.leaderboard_theme, globalTheme);

    const photoUrlMap = await loadUserPhotoUrlMap(
      db,
      rankedAll.slice(0, limit).map((r) => r.userId)
    );
    const snapshotInputs: Array<{ rawUserId: string; publicId: string; rank: number; score: number }> = [];
    const list: Array<Record<string, any>> = [];
    for (let i = 0; i < rankedAll.length && i < limit; i++) {
      const r = rankedAll[i];
      const rank = i + 1;
      const publicId = await makeOpaqueLeaderboardId(r.userId, c.env);
      const prevRank = prevRankMap.get(r.userId);
      const rankDelta = showRankDelta && prevRank !== undefined ? prevRank - rank : null;
      snapshotInputs.push({ rawUserId: r.userId, publicId, rank, score: r.score });
      list.push({
        userId: publicId,
        publicId,
        rank,
        examId: r.examId,
        examName: r.examName,
        displayName: r.displayName,
        photoUrl: photoUrlMap.get(r.userId) || "",
        score: r.score,
        total: r.total,
        accuracy: r.accuracy,
        timestamp: r.timestamp,
        timeTakenSeconds: r.timeTakenSeconds,
        rankDelta,
      });
    }

    await persistSnapshotAndPublicIdsBestEffort(writeDb, examId, period, snapshotInputs, now);

    const participants = rankedAll.length;
    const myIdx = user?.uid ? rankedAll.findIndex((r) => r.userId === user.uid) : -1;
    const myRow = myIdx >= 0 ? rankedAll[myIdx] : null;
    const myRankNum = myIdx >= 0 ? myIdx + 1 : null;
    const myPrevRank = user?.uid ? prevRankMap.get(user.uid) : undefined;
    const myRankDelta =
      showRankDelta && myRankNum !== null && myPrevRank !== undefined ? myPrevRank - myRankNum : null;
    let nextRankScoreGap: number | null = null;
    let nextRankTargetRank: number | null = null;
    let nextRankScore: number | null = null;
    if (myRankNum !== null && myRow !== null) {
      if (myRankNum === 1) {
        nextRankScoreGap = 0;
        nextRankTargetRank = 1;
        nextRankScore = myRow.score;
      } else {
        const above = rankedAll[myRankNum - 2];
        nextRankTargetRank = myRankNum - 1;
        nextRankScore = above ? above.score : null;
        nextRankScoreGap = above ? Math.max(0, Math.round((above.score - myRow.score) * 100) / 100) : null;
      }
    }

    const topperScore = rankedAll.length > 0 ? rankedAll[0].score : 0;
    const avgScore =
      rankedAll.length > 0
        ? Math.round((rankedAll.reduce((acc, r) => acc + r.score, 0) / rankedAll.length) * 10) / 10
        : 0;
    const myPercentile =
      myRankNum === null
        ? null
        : participants <= 1
          ? 100
          : Math.round((((participants - myRankNum) / (participants - 1)) * 100) * 10) / 10;

    c.header("Cache-Control", "no-store");
    if (examId === "overall") {
      const myRankObj: OverallRankSummary | null =
        myRankNum !== null && myRow
          ? {
              rank: myRankNum,
              totalParticipants: Math.max(1, participants),
              score: myRow.score,
              total: myRow.total,
              rankDelta: myRankDelta,
              nextRankScoreGap,
              nextRankTargetRank,
              nextRankScore,
              publicId: selfPublicId,
            }
          : null;
      return c.json({
        success: true,
        period,
        showRankDelta,
        selfPublicId,
        data: list,
        theme,
        myRank: myRankObj,
        stats: {
          participants,
          topperScore,
          averageScore: avgScore,
          myRank: myRankNum,
          myScore: myRow ? myRow.score : null,
          myTimeSeconds: myRow ? myRow.timeTakenSeconds : null,
          myPercentile,
          myRankDelta,
          rankDelta: myRankDelta,
          nextRankScoreGap,
          nextRankTargetRank,
          nextRankScore,
          selfPublicId,
          showRankDelta,
          rank: myRankNum,
          totalParticipants: participants,
          score: myRow ? myRow.score : null,
          total: myRow ? myRow.total : null,
        },
      });
    }

    const cutoffRows = rankedAll.map((r) => ({ score: r.score, total: r.total }));
    const publicStats = buildExamPublicStatsBase(
      { participants, topperScore, avgScore },
      cutoffRows,
      examMeta,
      showRankDelta
    );
    return c.json({
      success: true,
      period,
      showRankDelta,
      selfPublicId,
      data: list,
      theme,
      stats: {
        ...publicStats,
        myRank: myRankNum,
        myScore: myRow ? myRow.score : null,
        myTimeSeconds: myRow ? myRow.timeTakenSeconds : null,
        myPercentile,
        myRankDelta,
        nextRankScoreGap,
        nextRankTargetRank,
        nextRankScore,
        selfPublicId,
      },
    });
  }

  if (examId === "overall") {
    if (!includeStats) {
      const [appConfig, { results }, prevRankMap] = await Promise.all([
        readAppConfig(db).catch(() => null),
        db
          .prepare(
            "SELECT user_id, display_name, score, total, timestamp, accuracy FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT ?"
          )
          .bind(limit)
          .all<OverallLeaderboardRow>(),
        resolvePreviousRankMap(db, "overall", "all_time", now),
      ]);
      const photoUrlMap = await loadUserPhotoUrlMap(
        db,
        (results || []).map((r) => r.user_id)
      );
      const showRankDelta = appConfig ? appConfig.showLeaderboardRankDelta : true;
      const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
      const snapshotInputs: Array<{ rawUserId: string; publicId: string; rank: number; score: number }> = [];
      const list = await Promise.all(
        (results || []).map(async (r, i) => {
          const rank = i + 1;
          const publicId = await makeOpaqueLeaderboardId(r.user_id, c.env);
          const prevRank = prevRankMap.get(r.user_id);
          const rankDelta = showRankDelta && prevRank !== undefined ? prevRank - rank : null;
          snapshotInputs.push({ rawUserId: r.user_id, publicId, rank, score: r.score });
          return {
            userId: publicId,
            publicId,
            rank,
            examId: "overall",
            examName: "Overall",
            displayName: r.display_name || "Student",
            photoUrl: photoUrlMap.get(r.user_id) || "",
            score: r.score,
            total: r.total,
            timestamp: r.timestamp,
            accuracy: r.accuracy || 0,
            timeTakenSeconds: 0,
            rankDelta,
          };
        })
      );
      await persistSnapshotAndPublicIdsBestEffort(writeDb, "overall", "all_time", snapshotInputs, now);
      return storeStudentEdgeCache(
        c,
        c.json({ success: true, period: "all_time", showRankDelta, data: list, theme: globalTheme }),
        undefined,
        { allowPublicAdminRead: true }
      );
    }

    const publicCacheKey = `https://eve-edge-cache.internal/api/leaderboard?examId=overall&period=all_time&limit=${limit}&publicStats=1`;
    let publicPayload = await matchPublicJsonCache<CachedOverallLeaderboardPublic>(c, publicCacheKey);
    const cacheStatus = publicPayload ? "HIT" : "MISS";

    if (!publicPayload) {
      const [appConfig, topRows, totalRows, prevRankMap] = await Promise.all([
        readAppConfig(db).catch(() => null),
        db
          .prepare(
            "SELECT user_id, display_name, score, total, timestamp, accuracy FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT ?"
          )
          .bind(limit)
          .all<OverallLeaderboardRow>(),
        db.prepare("SELECT COUNT(*) as count FROM overall_leaderboard").first<{ count: number }>(),
        resolvePreviousRankMap(db, "overall", "all_time", now),
      ]);
      const photoUrlMap = await loadUserPhotoUrlMap(
        db,
        (topRows.results || []).map((r) => r.user_id)
      );
      const showRankDelta = appConfig ? appConfig.showLeaderboardRankDelta : true;
      const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
      const snapshotInputs: Array<{ rawUserId: string; publicId: string; rank: number; score: number }> = [];
      const list = await Promise.all(
        (topRows.results || []).map(async (r, i) => {
          const rank = i + 1;
          const publicId = await makeOpaqueLeaderboardId(r.user_id, c.env);
          const prevRank = prevRankMap.get(r.user_id);
          const rankDelta = showRankDelta && prevRank !== undefined ? prevRank - rank : null;
          snapshotInputs.push({ rawUserId: r.user_id, publicId, rank, score: r.score });
          return {
            userId: publicId,
            publicId,
            rank,
            examId: "overall",
            examName: "Overall",
            displayName: r.display_name || "Student",
            photoUrl: photoUrlMap.get(r.user_id) || "",
            score: r.score,
            total: r.total,
            timestamp: r.timestamp,
            accuracy: r.accuracy || 0,
            timeTakenSeconds: 0,
            rankDelta,
          };
        })
      );
      await persistSnapshotAndPublicIdsBestEffort(writeDb, "overall", "all_time", snapshotInputs, now);
      const prevRankObj: Record<string, number> = {};
      for (const [k, v] of prevRankMap.entries()) prevRankObj[k] = v;
      publicPayload = {
        data: list,
        theme: globalTheme,
        totalParticipants: Number(totalRows?.count || list.length),
        showRankDelta,
        prevRankByUid: prevRankObj,
      };
      await storePublicJsonCache(c, publicCacheKey, publicPayload);
    }

    const { myRank, nextRankScoreGap, nextRankTargetRank, nextRankScore } = await resolveOverallUserRank(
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
    const prevRankSelf = publicPayload.prevRankByUid?.[user.uid];
    const myRankDelta =
      publicPayload.showRankDelta && myRank != null && prevRankSelf !== undefined
        ? prevRankSelf - myRank.rank
        : null;
    if (myRank) {
      myRank.rankDelta = myRankDelta;
      myRank.publicId = selfPublicId;
    }

    c.header("Cache-Control", "no-store");
    c.header("X-Eve-Edge-Cache", cacheStatus);
    return c.json({
      success: true,
      period: "all_time",
      showRankDelta: publicPayload.showRankDelta,
      selfPublicId,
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
        myRankDelta,
        nextRankScoreGap,
        nextRankTargetRank,
        nextRankScore,
        selfPublicId,
        showRankDelta: publicPayload.showRankDelta,
        rank: myRank ? myRank.rank : null,
        totalParticipants: effectiveParticipants,
        score: myRank ? myRank.score : null,
        total: myRank ? myRank.total : null,
      },
    });
  }

  const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;
  if (!includeStats) {
    const [appConfig, { results }, examThemeRow, prevRankMap] = await Promise.all([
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
      resolvePreviousRankMap(db, examId, "all_time", now),
    ]);
    const photoUrlMap = await loadUserPhotoUrlMap(
      db,
      (results || []).map((r) => r.user_id)
    );
    const showRankDelta = appConfig ? appConfig.showLeaderboardRankDelta : true;
    const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
    const snapshotInputs: Array<{ rawUserId: string; publicId: string; rank: number; score: number }> = [];
    const list = await Promise.all(
      (results || []).map(async (r, i) => {
        const rank = i + 1;
        const publicId = await makeOpaqueLeaderboardId(r.user_id, c.env);
        const prevRank = prevRankMap.get(r.user_id);
        const rankDelta = showRankDelta && prevRank !== undefined ? prevRank - rank : null;
        snapshotInputs.push({ rawUserId: r.user_id, publicId, rank, score: r.score });
        return {
          userId: publicId,
          publicId,
          rank,
          examId: r.exam_id,
          examName: r.exam_name,
          displayName: r.display_name || "Student",
          photoUrl: photoUrlMap.get(r.user_id) || "",
          score: r.score,
          total: r.total,
          timestamp: r.timestamp,
          timeTakenSeconds: r.time_taken_seconds || 0,
          rankDelta,
        };
      })
    );
    await persistSnapshotAndPublicIdsBestEffort(writeDb, examId, "all_time", snapshotInputs, now);
    const theme = resolveLeaderboardTheme(examThemeRow?.leaderboard_theme, globalTheme);
    return storeStudentEdgeCache(
      c,
      c.json({ success: true, period: "all_time", showRankDelta, data: list, theme }),
      undefined,
      { allowPublicAdminRead: true }
    );
  }

  const publicCacheKey = `https://eve-edge-cache.internal/api/leaderboard?examId=${encodeURIComponent(examId)}&period=all_time&limit=${limit}&publicStats=1`;
  let publicPayload = await matchPublicJsonCache<CachedExamLeaderboardPublic>(c, publicCacheKey);
  const cacheStatus = publicPayload ? "HIT" : "MISS";
  let prefetchedMyDoc: { score: number; time_taken_seconds: number; timestamp: number } | null | undefined;

  if (!publicPayload) {
    const [appConfig, lbBatch, prevRankMap] = await Promise.all([
      readAppConfig(db).catch(() => null),
      batchReadRows<any>(db, [
        db
          .prepare(
            "SELECT * FROM leaderboard WHERE exam_id = ? ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT ?"
          )
          .bind(examId, limit),
        db
          .prepare(
            `SELECT leaderboard_theme, cutoffs_json,
                    COALESCE(cutoff_mode, 'off') AS cutoff_mode,
                    COALESCE(official_cutoff_year, 0) AS official_cutoff_year,
                    COALESCE(official_cutoffs_json, '{}') AS official_cutoffs_json,
                    COALESCE(auto_cutoff_min_sample, 30) AS auto_cutoff_min_sample
             FROM exams WHERE id = ?`
          )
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
      resolvePreviousRankMap(db, examId, "all_time", now),
    ]);
    const [topRows, examRows, aggRows, myRows] = lbBatch;
    const examRow = examRows[0] as (ExamCutoffRowMeta & { leaderboard_theme?: string | null }) | undefined;
    const agg = aggRows[0] as { participants: number; topperScore: number | null; avgScore: number | null } | undefined;
    prefetchedMyDoc = (myRows[0] || null) as { score: number; time_taken_seconds: number; timestamp: number } | null;

    const photoUrlMap = await loadUserPhotoUrlMap(
      db,
      ((topRows || []) as LeaderboardRow[]).map((r) => r.user_id)
    );
    const showRankDelta = appConfig ? appConfig.showLeaderboardRankDelta : true;
    const globalTheme = appConfig ? appConfig.leaderboardTheme : EMPTY_LEADERBOARD_THEME;
    const theme = resolveLeaderboardTheme(examRow?.leaderboard_theme, globalTheme);
    const snapshotInputs: Array<{ rawUserId: string; publicId: string; rank: number; score: number }> = [];
    const list = await Promise.all(
      ((topRows || []) as LeaderboardRow[]).map(async (r, i) => {
        const rank = i + 1;
        const publicId = await makeOpaqueLeaderboardId(r.user_id, c.env);
        const prevRank = prevRankMap.get(r.user_id);
        const rankDelta = showRankDelta && prevRank !== undefined ? prevRank - rank : null;
        snapshotInputs.push({ rawUserId: r.user_id, publicId, rank, score: r.score });
        return {
          userId: publicId,
          publicId,
          rank,
          examId: r.exam_id,
          examName: r.exam_name,
          displayName: r.display_name || "Student",
          photoUrl: photoUrlMap.get(r.user_id) || "",
          score: r.score,
          total: r.total,
          timestamp: r.timestamp,
          timeTakenSeconds: r.time_taken_seconds || 0,
          rankDelta,
        };
      })
    );
    await persistSnapshotAndPublicIdsBestEffort(writeDb, examId, "all_time", snapshotInputs, now);

    const participants = Number(agg?.participants || 0);
    const cutoffScoreRows = await fetchCutoffScoreRows(db, examId, participants);
    const publicStats = buildExamPublicStatsBase(agg, cutoffScoreRows, examRow, showRankDelta);
    const prevRankObj: Record<string, number> = {};
    for (const [k, v] of prevRankMap.entries()) prevRankObj[k] = v;

    publicPayload = { data: list, theme, publicStats, prevRankByUid: prevRankObj };
    await storePublicJsonCache(c, publicCacheKey, publicPayload);
  }

  const userRank = await resolveExamUserRank(
    db,
    examId,
    user.uid,
    publicPayload.publicStats.participants,
    prefetchedMyDoc
  );
  const prevRankSelf = publicPayload.prevRankByUid?.[user.uid];
  const myRankDelta =
    publicPayload.publicStats.showRankDelta && userRank.myRank != null && prevRankSelf !== undefined
      ? prevRankSelf - userRank.myRank
      : null;

  const baseExamIdForGate = examId.includes("__") ? examId.split("__")[0] : examId;
  const lbGates = user?.isAdmin ? null : await getPremiumGates(db);
  let lbHasAccess = Boolean(user?.isAdmin);
  if (!user?.isAdmin && (lbGates?.lockRankAnalytics || lbGates?.lockCutoffAnalytics)) {
    const acc = await getPremiumAccess(db, user.uid, baseExamIdForGate, "rank_analytics");
    lbHasAccess = acc.hasAccess;
  }
  const rankAnalyticsLocked = Boolean(!user?.isAdmin && lbGates?.lockRankAnalytics && !lbHasAccess);
  const cutoffAnalyticsLocked = Boolean(!user?.isAdmin && lbGates?.lockCutoffAnalytics && !lbHasAccess);
  const rankPaywall = rankAnalyticsLocked
    ? await buildPremiumRequiredPayload(db, { feature: "rank_analytics", examId: baseExamIdForGate })
    : undefined;
  const cutoffPaywall = cutoffAnalyticsLocked
    ? await buildPremiumRequiredPayload(db, { feature: "cutoff_analytics", examId: baseExamIdForGate })
    : undefined;

  const redactedPublicStats = cutoffAnalyticsLocked
    ? {
        ...publicPayload.publicStats,
        cutoffs: {},
        dynamicCutoffs: {},
        manualCutoffs: {},
        officialCutoffs: {},
        smartAutoCutoffs: {},
        cutoffAnalyticsLocked: true,
        ...(cutoffPaywall ? { cutoffPaywall } : {}),
      }
    : { ...publicPayload.publicStats, cutoffAnalyticsLocked: false };

  const redactedUserRank = rankAnalyticsLocked
    ? {
        ...userRank,
        myRank: null,
        percentile: null,
        nextRankTargetRank: null,
        nextRankGap: null,
        aboveAverage: null,
        rankAnalyticsLocked: true,
        ...(rankPaywall ? { rankPaywall } : {}),
      }
    : { ...userRank, rankAnalyticsLocked: false };

  c.header("Cache-Control", "no-store");
  c.header("X-Eve-Edge-Cache", cacheStatus);
  return c.json({
    success: true,
    period: "all_time",
    showRankDelta: publicPayload.publicStats.showRankDelta,
    selfPublicId,
    data: publicPayload.data,
    theme: publicPayload.theme,
    stats: {
      ...redactedPublicStats,
      ...redactedUserRank,
      myRankDelta: rankAnalyticsLocked ? null : myRankDelta,
      selfPublicId,
    },
  });
});

// GET /api/leaderboard/rank - User rank for an exam or overall
leaderboardRoutes.get("/rank", async (c) => {
  const user = c.get("user");
  const examId = c.req.query("examId") || "overall";
  const db = getReadDb(c.env.DB);

  const baseExamId = examId.includes("__") ? examId.split("__")[0] : examId;
  if (!user?.isAdmin) {
    const rankGates = await getPremiumGates(db);
    if (rankGates.lockRankAnalytics) {
      const acc = await getPremiumAccess(db, user.uid, examId === "overall" ? undefined : baseExamId, "rank_analytics");
      if (!acc.hasAccess) {
        const paywall = await buildPremiumRequiredPayload(db, {
          feature: "rank_analytics",
          examId: examId === "overall" ? undefined : baseExamId,
        });
        return c.json(paywall, 403);
      }
    }
  }

  if (examId === "overall") {
    const { myRank } = await resolveOverallUserRank(db, user.uid);
    return c.json({
      success: true,
      data: myRank,
    });
  }

  if (baseExamId && !user?.isAdmin) {
    try {
      const lbRow = await db
        .prepare("SELECT COALESCE(enable_leaderboard, 1) AS elb FROM exams WHERE id = ?")
        .bind(baseExamId)
        .first<{ elb: number }>();
      if (lbRow && lbRow.elb === 0) {
        return c.json(
          { success: false, code: "LEADERBOARD_DISABLED", error: "Leaderboard is disabled for this exam." },
          403
        );
      }
    } catch {}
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
      .prepare(
        `SELECT cutoffs_json,
                COALESCE(cutoff_mode, 'off') AS cutoff_mode,
                COALESCE(official_cutoff_year, 0) AS official_cutoff_year,
                COALESCE(official_cutoffs_json, '{}') AS official_cutoffs_json,
                COALESCE(auto_cutoff_min_sample, 30) AS auto_cutoff_min_sample,
                COALESCE(enable_leaderboard, 1) AS enable_leaderboard
         FROM exams WHERE id = ?`
      )
      .bind(baseExamId),
  ]);
  const examMeta = (examCutoffRow[0] || {}) as ExamCutoffRowMeta;
  if (!user?.isAdmin && examMeta.enable_leaderboard === 0) {
    return c.json(
      { success: false, code: "LEADERBOARD_DISABLED", error: "Leaderboard is disabled for this exam." },
      403
    );
  }
  const agg = aggRows[0] as { participants: number; topperScore: number | null; avgScore: number | null } | undefined;
  const myDoc = (myRows[0] || null) as { score: number; time_taken_seconds: number; timestamp: number } | null;

  const participants = Number(agg?.participants || 0);
  const cutoffScoreRows = await fetchCutoffScoreRows(db, examId, participants);
  const publicStats = buildExamPublicStatsBase(agg, cutoffScoreRows, examMeta);
  const userRank = await resolveExamUserRank(db, examId, user.uid, participants, myDoc);

  const statsGates = user?.isAdmin ? null : await getPremiumGates(db);
  let statsHasAccess = Boolean(user?.isAdmin);
  if (!user?.isAdmin && (statsGates?.lockRankAnalytics || statsGates?.lockCutoffAnalytics)) {
    const acc = await getPremiumAccess(db, user.uid, baseExamId, "rank_analytics");
    statsHasAccess = acc.hasAccess;
  }
  const statsRankLocked = Boolean(!user?.isAdmin && statsGates?.lockRankAnalytics && !statsHasAccess);
  const statsCutoffLocked = Boolean(!user?.isAdmin && statsGates?.lockCutoffAnalytics && !statsHasAccess);
  const statsRankPaywall = statsRankLocked
    ? await buildPremiumRequiredPayload(db, { feature: "rank_analytics", examId: baseExamId })
    : undefined;
  const statsCutoffPaywall = statsCutoffLocked
    ? await buildPremiumRequiredPayload(db, { feature: "cutoff_analytics", examId: baseExamId })
    : undefined;

  const outPublicStats = statsCutoffLocked
    ? {
        ...publicStats,
        cutoffs: {},
        dynamicCutoffs: {},
        manualCutoffs: {},
        officialCutoffs: {},
        smartAutoCutoffs: {},
        cutoffAnalyticsLocked: true,
        ...(statsCutoffPaywall ? { cutoffPaywall: statsCutoffPaywall } : {}),
      }
    : { ...publicStats, cutoffAnalyticsLocked: false };

  const outUserRank = statsRankLocked
    ? {
        ...userRank,
        myRank: null,
        percentile: null,
        nextRankTargetRank: null,
        nextRankGap: null,
        aboveAverage: null,
        rankAnalyticsLocked: true,
        ...(statsRankPaywall ? { rankPaywall: statsRankPaywall } : {}),
      }
    : { ...userRank, rankAnalyticsLocked: false };

  return c.json({
    success: true,
    data: {
      ...outPublicStats,
      ...outUserRank,
    },
  });
});

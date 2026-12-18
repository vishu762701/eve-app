// ============================================================================
// Shared Announcements Audience Targeting & Pin Expiry Utilities
// ============================================================================

import { AuthUser } from "../types";

export type CanonicalAudienceCategory =
  | "All Users"
  | "Free Only"
  | "Premium Only"
  | "Specific Exam";

export interface NormalizedAudience {
  valid: boolean;
  targetCategory: CanonicalAudienceCategory;
  targetExamId: string;
  error?: string;
}

export interface StudentAudienceContext {
  isElevated: boolean;
  isPremium: boolean;
  examIds: Set<string>;
}

/**
 * Normalizes UI / API audience targeting inputs into canonical DB storage values.
 */
export function normalizeAudienceInput(
  rawCategory: unknown,
  rawExamId?: unknown
): NormalizedAudience {
  const catStr = typeof rawCategory === "string" ? rawCategory.trim() : "";
  const lower = catStr.toLowerCase();
  const examIdStr = typeof rawExamId === "string" ? rawExamId.trim().slice(0, 128) : "";

  if (!catStr || lower === "all" || lower === "all users" || lower === "all students") {
    return { valid: true, targetCategory: "All Users", targetExamId: "" };
  }
  if (lower === "free" || lower === "free only" || lower === "free users" || lower === "free students") {
    return { valid: true, targetCategory: "Free Only", targetExamId: "" };
  }
  if (lower === "premium" || lower === "premium only" || lower === "premium users" || lower === "premium students") {
    return { valid: true, targetCategory: "Premium Only", targetExamId: "" };
  }
  if (lower === "specific exam" || lower === "exam" || lower.startsWith("exam:")) {
    const extracted = lower.startsWith("exam:") ? catStr.slice(5).trim().slice(0, 128) : examIdStr;
    if (!extracted) {
      return {
        valid: false,
        targetCategory: "Specific Exam",
        targetExamId: "",
        error: "Select an exam when targeting Specific Exam audience",
      };
    }
    return { valid: true, targetCategory: "Specific Exam", targetExamId: extracted };
  }

  return {
    valid: false,
    targetCategory: "All Users",
    targetExamId: "",
    error: "Unsupported audience target. Use All Students, Specific Exam, Free Only, or Premium Only.",
  };
}

export function isPublicAllAudience(row: { target_category?: string | null; targetCategory?: string | null }): boolean {
  const raw = String(row.target_category ?? row.targetCategory ?? "").trim().toLowerCase();
  return !raw || raw === "all users" || raw === "all students" || raw === "all";
}

export async function resolveStudentAudienceContext(
  db: D1Database,
  user: AuthUser | undefined,
  isElevated: boolean,
  now: number = Date.now()
): Promise<StudentAudienceContext> {
  if (isElevated) {
    return { isElevated: true, isPremium: true, examIds: new Set<string>() };
  }
  if (!user?.uid) {
    return { isElevated: false, isPremium: false, examIds: new Set<string>() };
  }

  let isPremium = false;
  try {
    const ent = await db
      .prepare(
        `SELECT 1 FROM premium_entitlements
         WHERE user_id = ? AND status = 'ACTIVE'
           AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?)
         LIMIT 1`
      )
      .bind(user.uid, now)
      .first();
    isPremium = Boolean(ent);
  } catch {
    isPremium = false;
  }

  const examIds = new Set<string>();
  const addExamKey = (raw: string | null | undefined) => {
    const clean = String(raw || "").trim();
    if (!clean) return;
    examIds.add(clean);
    const sep = clean.indexOf("__");
    if (sep > 0) {
      examIds.add(clean.slice(0, sep));
    }
  };

  try {
    const { results } = await db
      .prepare("SELECT DISTINCT exam_id FROM attempts WHERE user_id = ?")
      .bind(user.uid)
      .all<{ exam_id?: string }>();
    for (const r of results || []) addExamKey(r.exam_id);
  } catch {}

  try {
    const { results } = await db
      .prepare("SELECT DISTINCT exam_id FROM pinned_exams WHERE user_id = ?")
      .bind(user.uid)
      .all<{ exam_id?: string }>();
    for (const r of results || []) addExamKey(r.exam_id);
  } catch {}

  try {
    const { results } = await db
      .prepare("SELECT DISTINCT exam_key FROM attempt_sessions WHERE user_id = ?")
      .bind(user.uid)
      .all<{ exam_key?: string }>();
    for (const r of results || []) addExamKey(r.exam_key);
  } catch {}

  return { isElevated: false, isPremium, examIds };
}

export function isUserEligibleForAudience(
  row: {
    target_category?: string | null;
    target_exam_id?: string | null;
    targetCategory?: string | null;
    targetExamId?: string | null;
  },
  ctx: StudentAudienceContext
): boolean {
  if (ctx.isElevated) return true;
  if (isPublicAllAudience(row)) return true;

  const norm = normalizeAudienceInput(
    row.target_category ?? row.targetCategory ?? "All Users",
    row.target_exam_id ?? row.targetExamId ?? ""
  );
  if (norm.targetCategory === "Free Only") {
    return !ctx.isPremium;
  }
  if (norm.targetCategory === "Premium Only") {
    return ctx.isPremium;
  }
  if (norm.targetCategory === "Specific Exam") {
    const targetExam = norm.targetExamId.trim();
    if (!targetExam) return false;
    const baseExam = targetExam.includes("__") ? targetExam.split("__")[0] : targetExam;
    return ctx.examIds.has(targetExam) || ctx.examIds.has(baseExam);
  }
  return false;
}

/**
 * Resolves eligible FCM tokens for a targeted room message while respecting room mute preferences.
 */
export async function queryTargetedRoomPushTokens(
  db: D1Database,
  roomId: string,
  targetCategory: string = "All Users",
  targetExamId: string = "",
  now: number = Date.now()
): Promise<string[]> {
  const norm = normalizeAudienceInput(targetCategory, targetExamId);
  const cat = norm.valid ? norm.targetCategory : "All Users";
  const examId = norm.valid ? norm.targetExamId : "";

  const muteClause =
    "NOT (COALESCE(m.muted, 0) = 1 AND (COALESCE(m.muted_until, 0) = 0 OR m.muted_until > ?))";
  const activePremiumSql =
    `EXISTS (SELECT 1 FROM premium_entitlements pe WHERE pe.user_id = u.id AND pe.status = 'ACTIVE' AND (pe.is_lifetime = 1 OR pe.expires_at IS NULL OR pe.expires_at > ?))`;

  let extraWhere = "";
  const extraBindings: any[] = [];
  if (cat === "Premium Only") {
    extraWhere = ` AND ${activePremiumSql}`;
    extraBindings.push(now);
  } else if (cat === "Free Only") {
    extraWhere = ` AND NOT ${activePremiumSql}`;
    extraBindings.push(now);
  } else if (cat === "Specific Exam" && examId) {
    const baseExam = examId.includes("__") ? examId.split("__")[0] : examId;
    const prefixLike = `${baseExam}__%`;
    extraWhere = ` AND (
      EXISTS (SELECT 1 FROM attempts a WHERE a.user_id = u.id AND (a.exam_id = ? OR a.exam_id = ? OR a.exam_id LIKE ?))
      OR EXISTS (SELECT 1 FROM pinned_exams p WHERE p.user_id = u.id AND (p.exam_id = ? OR p.exam_id = ?))
      OR EXISTS (SELECT 1 FROM attempt_sessions s WHERE s.user_id = u.id AND (s.exam_key = ? OR s.exam_key = ? OR s.exam_key LIKE ?))
    )`;
    extraBindings.push(examId, baseExam, prefixLike, examId, baseExam, examId, baseExam, prefixLike);
  }

  let results: Array<{ fcm_token?: string }> | undefined;
  try {
    const q = await db
      .prepare(
        `SELECT u.fcm_token
         FROM users u
         LEFT JOIN eve_room_notification_mutes m
           ON m.room_id = ? AND m.user_id = u.id
         WHERE u.fcm_token IS NOT NULL AND u.fcm_token != '' AND COALESCE(u.disabled, 0) = 0
           AND ${muteClause}${extraWhere}
         LIMIT 500`
      )
      .bind(roomId, now, ...extraBindings)
      .all<{ fcm_token?: string }>();
    results = q.results;
  } catch {
    // Fallback if optional mute/pin tables aren't present in a minimal fixture (still fail closed for audience!)
    if (cat === "All Users") {
      const fallback = await db
        .prepare(
          "SELECT fcm_token FROM users WHERE fcm_token IS NOT NULL AND fcm_token != '' AND COALESCE(disabled, 0) = 0 LIMIT 500"
        )
        .all<{ fcm_token?: string }>();
      results = fallback.results;
    } else {
      results = [];
    }
  }

  return Array.from(
    new Set(
      (results || [])
        .map((r) => String(r?.fcm_token || "").trim())
        .filter(Boolean)
    )
  );
}

/**
 * Checks read-time pin expiry (`pinned_until > now`, or `pinned_until == 0` for non-expiring pins).
 */
export function isRoomPinActive(
  pinnedMsgId: number,
  pinnedUntil: number | null | undefined,
  now: number = Date.now()
): boolean {
  if (!pinnedMsgId || pinnedMsgId <= 0) return false;
  const exp = Number(pinnedUntil || 0);
  if (exp > 0 && exp <= now) return false;
  return true;
}

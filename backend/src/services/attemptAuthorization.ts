// ============================================================================
// Attempt Authorization, Client Version Parsing, Redaction & Bulk Entitlement
// Helpers shared across attempts, tutor-check, bookmarks, sync & generatedTests.
// ============================================================================

import { loadUserGrantRows, toGrantSummary } from "./premiumAccess";
import { getPremiumGates } from "./premiumGates";

/**
 * Parses `X-Eve-Client` strictly as a positive integer version.
 * Missing, malformed, non-integer, or downgraded values return 0.
 * Never treat this compatibility header as authentication or authorization proof.
 */
export function parseEveClientVersion(rawHeader: string | undefined | null): number {
  if (typeof rawHeader !== "string") return 0;
  const trimmed = rawHeader.trim();
  if (!/^[1-9]\d{0,4}$/.test(trimmed)) return 0;
  const num = Number(trimmed);
  return Number.isSafeInteger(num) ? num : 0;
}

export function resolveSessionInstanceBinding(
  bodyValue: unknown,
  headerValue: string | undefined | null
): { ok: true; value: string } | { ok: false; code: "SESSION_INSTANCE_MISMATCH" | "INVALID_SESSION_INSTANCE"; error: string } {
  if (bodyValue !== undefined && bodyValue !== null && typeof bodyValue !== "string") {
    return {
      ok: false,
      code: "INVALID_SESSION_INSTANCE",
      error: "sessionInstanceId must be a string.",
    };
  }
  const bodyInst = typeof bodyValue === "string" ? bodyValue.trim() : "";
  const headerInst = typeof headerValue === "string" ? headerValue.trim() : "";
  if (bodyInst.length > 100 || headerInst.length > 100) {
    return {
      ok: false,
      code: "INVALID_SESSION_INSTANCE",
      error: "sessionInstanceId exceeds maximum allowed length.",
    };
  }
  if (bodyInst && headerInst && bodyInst !== headerInst) {
    return {
      ok: false,
      code: "SESSION_INSTANCE_MISMATCH",
      error: "Conflicting session instance identities in request body and header.",
    };
  }
  return { ok: true, value: bodyInst || headerInst };
}

export const ACTIVE_SESSION_STATUSES = new Set(["RUNNING", "ACTIVE", "PAUSED", "IN_PROGRESS"]);

export function isActiveSessionStatus(status: unknown): boolean {
  const normalized = String(status ?? "RUNNING").trim().toUpperCase();
  return ACTIVE_SESSION_STATUSES.has(normalized);
}

/**
 * Strips all answer-key and explanation representations from a pre-submission question object.
 */
export function stripPreSubmitQuestionAnswers<T extends Record<string, any>>(q: T): T {
  return {
    ...q,
    correctAnswer: "",
    correct_answer: "",
    answer: "",
    answerKey: "",
    answer_key: "",
    correctOption: "",
    correct_option: "",
    correctOptionText: "",
    correct_option_text: "",
    correctText: "",
    correct_text: "",
    correctTextHi: "",
    correct_text_hi: "",
    explanation: "",
    explanationHi: "",
    explanation_hi: "",
    explanationImageUrl: "",
    explanation_image_url: "",
    solution: "",
    solutionHi: "",
    solution_hi: "",
  };
}

/**
 * Strips explanation/solution representations while preserving correctness feedback
 * when explanations are gated behind Premium.
 */
export function stripLockedExplanationFields<T extends Record<string, any>>(obj: T): T {
  const out: Record<string, any> = {
    ...obj,
    explanation: "",
    explanationHi: "",
    explanationImageUrl: "",
  };
  if ("explanation_hi" in out) out.explanation_hi = "";
  if ("explanation_image_url" in out) out.explanation_image_url = "";
  if ("solution" in out) out.solution = "";
  if ("solutionHi" in out) out.solutionHi = "";
  if ("solution_hi" in out) out.solution_hi = "";
  return out as T;
}

/**
 * Checks whether a user has BOTH bookmarked AND previously submitted every requested
 * question ID under the same owning account & exam scope. Used to authorize bookmark
 * revision practice without turning `practice: true` into an answer-key oracle.
 */
export async function hasAuthorizedBookmarkRevisionAccess(
  db: D1Database,
  userId: string,
  examKey: string,
  sourceExamId: string,
  questionIds: string[]
): Promise<boolean> {
  if (!userId || questionIds.length === 0 || questionIds.length > 500) {
    return false;
  }
  const uniqueIds = Array.from(new Set(questionIds.map((id) => String(id || "").trim()).filter(Boolean)));
  if (uniqueIds.length === 0) {
    return false;
  }
  const idsJson = JSON.stringify(uniqueIds);

  const [bookmarkRes, submittedRes] = await Promise.all([
    db
      .prepare(
        `SELECT COUNT(DISTINCT question_id) AS cnt
         FROM bookmarks
         WHERE user_id = ?
           AND question_id IN (SELECT value FROM json_each(?))`
      )
      .bind(userId, idsJson)
      .first<{ cnt: number }>(),
    db
      .prepare(
        `SELECT COUNT(DISTINCT aa.question_id) AS cnt
         FROM attempt_answers aa
         JOIN attempts a ON a.id = aa.attempt_id
         WHERE a.user_id = ?
           AND (a.exam_id = ? OR a.exam_id = ? OR substr(a.exam_id, 1, length(?) + 2) = ? || '__')
           AND aa.question_id IN (SELECT value FROM json_each(?))`
      )
      .bind(userId, examKey, sourceExamId, sourceExamId, sourceExamId, idsJson)
      .first<{ cnt: number }>(),
  ]);

  return (
    Number(bookmarkRes?.cnt || 0) === uniqueIds.length &&
    Number(submittedRes?.cnt || 0) === uniqueIds.length
  );
}

/**
 * Bulk per-request explanation entitlement loader to avoid N+1 D1 queries across
 * bookmarks, sync, and attempt history payloads.
 */
export interface ExplanationEntitlementChecker {
  lockEnabled: boolean;
  isLockedForExam: (examKeyOrId: string) => boolean;
}

export async function loadExplanationEntitlementChecker(
  db: D1Database,
  userId: string,
  options?: { isAdmin?: boolean; examIds?: string[]; now?: number }
): Promise<ExplanationEntitlementChecker> {
  if (options?.isAdmin || !userId) {
    return {
      lockEnabled: false,
      isLockedForExam: () => false,
    };
  }
  const gates = await getPremiumGates(db);
  if (!gates.lockExplanations) {
    return {
      lockEnabled: false,
      isLockedForExam: () => false,
    };
  }
  const now = options?.now ?? Date.now();
  const grants = (await loadUserGrantRows(db, userId))
    .map((g) => toGrantSummary(g, now))
    .filter((g) => g.effectiveStatus === "ACTIVE");
  const hasGlobal = grants.some((g) => g.scopeType === "GLOBAL");
  if (hasGlobal) {
    return {
      lockEnabled: true,
      isLockedForExam: () => false,
    };
  }
  const unlockedExamIds = new Set(
    grants.filter((g) => g.scopeType === "EXAM" && g.scopeExamId).map((g) => g.scopeExamId)
  );
  const parentByExamId = new Map<string, string>();
  if (unlockedExamIds.size > 0 && Array.isArray(options?.examIds) && options!.examIds.length > 0) {
    const baseIds = Array.from(
      new Set(
        options!.examIds
          .map((id) => {
            const clean = String(id || "").trim();
            return clean.includes("__") ? clean.split("__")[0].trim() : clean;
          })
          .filter(Boolean)
      )
    );
    if (baseIds.length > 0) {
      try {
        const { results } = await db
          .prepare("SELECT id, COALESCE(parent_exam_id, '') AS parent_exam_id FROM exams WHERE id IN (SELECT value FROM json_each(?))")
          .bind(JSON.stringify(baseIds))
          .all<{ id: string; parent_exam_id: string }>();
        for (const r of results || []) {
          if (r?.id && r.parent_exam_id) {
            parentByExamId.set(String(r.id), String(r.parent_exam_id).trim());
          }
        }
      } catch {
        // Fail closed: without parent mapping, only direct exam grants match.
      }
    }
  }
  return {
    lockEnabled: true,
    isLockedForExam: (examKeyOrId: string) => {
      const clean = String(examKeyOrId || "").trim();
      if (!clean) return true;
      const baseId = clean.includes("__") ? clean.split("__")[0].trim() : clean;
      if (unlockedExamIds.has(clean) || unlockedExamIds.has(baseId)) return false;
      const parentId = parentByExamId.get(baseId);
      if (parentId && unlockedExamIds.has(parentId)) return false;
      return true;
    },
  };
}

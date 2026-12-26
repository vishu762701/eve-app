// ============================================================================
// Server-Enforced Free vs Premium Gates & Structured Paywall Payload Helper
// ============================================================================

import { PremiumGatesRow, PremiumPlanRow } from "../types";

export type PremiumGateFeature =
  | "exam"
  | "free_mock_limit"
  | "topic_tests"
  | "pyq_tests"
  | "explanations"
  | "rank_analytics"
  | "cutoff_analytics";

export interface PremiumGatesView {
  freeAttemptsPerTest: number;
  lockTopicTests: boolean;
  lockPyqTests: boolean;
  lockExplanations: boolean;
  lockRankAnalytics: boolean;
  lockCutoffAnalytics: boolean;
  updatedAt: number;
  updatedBy: string;
}

export const DEFAULT_PREMIUM_GATES: PremiumGatesView = {
  freeAttemptsPerTest: 3,
  lockTopicTests: false,
  lockPyqTests: false,
  lockExplanations: false,
  lockRankAnalytics: false,
  lockCutoffAnalytics: false,
  updatedAt: 0,
  updatedBy: "admin",
};

export interface PremiumRequiredPayload {
  success: false;
  code: "PREMIUM_REQUIRED";
  feature: PremiumGateFeature;
  examId: string;
  suggestedPlanIds: string[];
  error: string;
}

export function toPremiumGatesView(row?: Partial<PremiumGatesRow> | null): PremiumGatesView {
  if (!row) return { ...DEFAULT_PREMIUM_GATES };
  const rawFreeAttempts = Number(row.free_attempts_per_test);
  const freeAttemptsPerTest =
    Number.isInteger(rawFreeAttempts) && rawFreeAttempts >= 0 && rawFreeAttempts <= 100
      ? rawFreeAttempts
      : DEFAULT_PREMIUM_GATES.freeAttemptsPerTest;
  return {
    freeAttemptsPerTest,
    lockTopicTests: Boolean(row.lock_topic_tests),
    lockPyqTests: Boolean(row.lock_pyq_tests),
    lockExplanations: Boolean(row.lock_explanations),
    lockRankAnalytics: Boolean(row.lock_rank_analytics),
    lockCutoffAnalytics: Boolean(row.lock_cutoff_analytics),
    updatedAt: Number(row.updated_at || 0),
    updatedBy: String(row.updated_by || "admin"),
  };
}

export async function getPremiumGates(db: D1Database): Promise<PremiumGatesView> {
  try {
    const row = await db
      .prepare(
        `SELECT free_attempts_per_test, lock_topic_tests, lock_pyq_tests,
                lock_explanations, lock_rank_analytics, lock_cutoff_analytics,
                updated_at, updated_by
         FROM premium_gates
         WHERE id = 'default'
         LIMIT 1`
      )
      .first<PremiumGatesRow>();
    return toPremiumGatesView(row);
  } catch {
    return { ...DEFAULT_PREMIUM_GATES };
  }
}

/**
 * Returns active non-archived plan IDs ordered with matching EXAM plans first
 * (including parent exam plans) followed by active GLOBAL plans.
 */
export async function getSuggestedPlanIds(
  db: D1Database,
  examId?: string | null
): Promise<string[]> {
  const cleanExamId = String(examId || "").trim();
  const baseExamId = cleanExamId.includes("__") ? cleanExamId.split("__")[0].trim() : cleanExamId;
  const matchingExamIds = new Set<string>();
  if (cleanExamId) matchingExamIds.add(cleanExamId);
  if (baseExamId) matchingExamIds.add(baseExamId);

  if (baseExamId) {
    try {
      const parentRow = await db
        .prepare("SELECT parent_exam_id FROM exams WHERE id = ? LIMIT 1")
        .bind(baseExamId)
        .first<{ parent_exam_id?: string | null }>();
      const parentId = String(parentRow?.parent_exam_id || "").trim();
      if (parentId) matchingExamIds.add(parentId);
    } catch {}
  }

  let plans: Array<Pick<PremiumPlanRow, "id" | "scope_type" | "scope_exam_id" | "sort_order">> = [];
  try {
    const { results } = await db
      .prepare(
        `SELECT id, scope_type, scope_exam_id, sort_order
         FROM premium_plans
         WHERE is_active = 1 AND COALESCE(is_archived, 0) = 0
         ORDER BY sort_order ASC, created_at ASC`
      )
      .all<Pick<PremiumPlanRow, "id" | "scope_type" | "scope_exam_id" | "sort_order">>();
    plans = results || [];
  } catch {
    return [];
  }

  const examPlanIds: string[] = [];
  const globalPlanIds: string[] = [];
  for (const p of plans) {
    const scope = String(p.scope_type || "GLOBAL").toUpperCase();
    if (scope === "EXAM") {
      if (p.scope_exam_id && matchingExamIds.has(p.scope_exam_id)) {
        examPlanIds.push(p.id);
      }
    } else {
      globalPlanIds.push(p.id);
    }
  }
  return [...examPlanIds, ...globalPlanIds];
}

export async function buildPremiumRequiredPayload(
  db: D1Database,
  input: {
    feature: PremiumGateFeature;
    examId?: string | null;
    error?: string;
  }
): Promise<PremiumRequiredPayload> {
  const cleanExamId = String(input.examId || "").trim();
  const baseExamId = cleanExamId.includes("__") ? cleanExamId.split("__")[0].trim() : cleanExamId;
  const suggestedPlanIds = await getSuggestedPlanIds(db, baseExamId || undefined);

  const defaultMessages: Record<PremiumGateFeature, string> = {
    exam: "This exam requires EVE Premium.",
    free_mock_limit: "Free mock limit reached. Upgrade to EVE Premium to unlock all tests.",
    topic_tests: "Topic tests require EVE Premium.",
    pyq_tests: "PYQ tests require EVE Premium.",
    explanations: "Detailed explanations require EVE Premium.",
    rank_analytics: "Rank and percentile analytics require EVE Premium.",
    cutoff_analytics: "Cutoff analytics require EVE Premium.",
  };

  return {
    success: false,
    code: "PREMIUM_REQUIRED",
    feature: input.feature,
    examId: baseExamId,
    suggestedPlanIds,
    error: input.error || defaultMessages[input.feature],
  };
}

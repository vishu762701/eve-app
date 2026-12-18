// ============================================================================
// Pack 5B Analytics Scoping & Raw Parent-Child Aggregation Helpers
// Always resolves parent -> child exams via exams.parent_exam_id (never ID prefix).
// ============================================================================

import { formatDifficultyLabel, normalizeExamDifficultyMode } from "./difficultyEngine";

export interface ScopedExamMeta {
  id: string;
  exam_name: string;
  category: string;
  parent_exam_id: string;
  ai_difficulty: string;
  negative_marking_text: string;
  question_count: number;
}

export interface AnalyticsScopeResolution {
  requestedExamId: string;
  includeChildren: boolean;
  isParentContainer: boolean;
  parentExamName: string;
  targetExam: ScopedExamMeta | null;
  childExams: ScopedExamMeta[];
  scopedExamIds: string[];
  examById: Map<string, ScopedExamMeta>;
}

export function parseAnalyticsDays(raw: string | undefined): { days: number; cutoffMs: number } {
  const parsed = Number.parseInt(String(raw ?? "0").trim(), 10);
  if (!Number.isFinite(parsed) || parsed <= 0) {
    return { days: 0, cutoffMs: 0 };
  }
  const days = Math.min(3650, Math.max(1, parsed));
  return { days, cutoffMs: Date.now() - days * 24 * 60 * 60 * 1000 };
}

export function buildExamAttemptPredicate(
  examIds: string[],
  columnRef: string = "a.exam_id"
): { clause: string; bindings: string[] } {
  const cleanIds = Array.from(new Set(examIds.map((x) => String(x || "").trim()).filter(Boolean)));
  if (cleanIds.length === 0) {
    return { clause: "1 = 0", bindings: [] };
  }
  const parts: string[] = [];
  const bindings: string[] = [];
  for (const eid of cleanIds) {
    const escaped = eid.replace(/([%_\\])/g, "\\$1");
    parts.push(`(${columnRef} = ? OR ${columnRef} LIKE ? ESCAPE '\\')`);
    bindings.push(eid, `${escaped}\\_\\_%`);
  }
  return { clause: `(${parts.join(" OR ")})`, bindings };
}

export async function resolveAnalyticsScope(
  db: D1Database,
  requestedExamIdRaw: string | undefined,
  includeChildren: boolean
): Promise<AnalyticsScopeResolution> {
  const requestedExamId = String(requestedExamIdRaw || "").trim();
  const examById = new Map<string, ScopedExamMeta>();
  const childrenByParent = new Map<string, ScopedExamMeta[]>();

  try {
    const { results } = await db
      .prepare(
        `SELECT id, exam_name, category, COALESCE(parent_exam_id, '') AS parent_exam_id,
                COALESCE(ai_difficulty, 'mixed') AS ai_difficulty,
                COALESCE(negative_marking_text, '0') AS negative_marking_text,
                COALESCE(question_count, 0) AS question_count
         FROM exams
         WHERE COALESCE(deleted_at, 0) = 0
         ORDER BY COALESCE(display_order, 0) ASC, exam_name ASC`
      )
      .all<ScopedExamMeta>();

    for (const row of results || []) {
      if (!row?.id) continue;
      examById.set(row.id, row);
      const pid = String(row.parent_exam_id || "").trim();
      if (pid) {
        const list = childrenByParent.get(pid) || [];
        list.push(row);
        childrenByParent.set(pid, list);
      }
    }
  } catch {
    // Minimal table fallback
  }

  if (!requestedExamId) {
    return {
      requestedExamId: "",
      includeChildren,
      isParentContainer: false,
      parentExamName: "",
      targetExam: null,
      childExams: [],
      scopedExamIds: Array.from(examById.keys()),
      examById,
    };
  }

  const targetExam = examById.get(requestedExamId) || null;
  const childExams = childrenByParent.get(requestedExamId) || [];
  const isParentContainer = childExams.length > 0;
  let parentExamName = "";
  if (targetExam?.parent_exam_id) {
    parentExamName = examById.get(targetExam.parent_exam_id)?.exam_name || "";
  } else if (isParentContainer && targetExam) {
    parentExamName = targetExam.exam_name;
  }

  const scopedExamIds =
    includeChildren && childExams.length > 0
      ? [requestedExamId, ...childExams.map((c) => c.id)]
      : [requestedExamId];

  return {
    requestedExamId,
    includeChildren,
    isParentContainer,
    parentExamName,
    targetExam,
    childExams,
    scopedExamIds,
    examById,
  };
}

export function buildDeclaredDifficultyMeta(rawDifficulty: unknown): {
  declaredDifficulty: string;
  declaredDifficultyLabel: string;
} {
  const mode = normalizeExamDifficultyMode(rawDifficulty);
  return {
    declaredDifficulty: mode,
    declaredDifficultyLabel: formatDifficultyLabel(mode),
  };
}

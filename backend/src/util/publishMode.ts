import { ExamRow } from "../types";

export type PublishStatus = "live" | "paused" | "draft";

export interface ExamVisibilityRow {
  id?: string;
  publish_mode?: string | null;
  parent_exam_id?: string | null;
  deleted_at?: number | null;
}

const HIDDEN_EXAM_PUBLISH_MODES = new Set(["paused", "draft", "archived"]);

export function isOwnExamHidden(publishMode?: string | null, deletedAt?: number | null): boolean {
  if (Number(deletedAt || 0) > 0) return true;
  const normalized = String(publishMode || "inherit").trim().toLowerCase();
  return HIDDEN_EXAM_PUBLISH_MODES.has(normalized);
}

export function filterVisibleExamsForStudents<T extends ExamVisibilityRow>(exams: readonly T[]): T[] {
  const byId = new Map<string, T>();
  for (const exam of exams) {
    if (exam?.id) byId.set(exam.id, exam);
  }
  return exams.filter((exam) => {
    if (!exam || isOwnExamHidden(exam.publish_mode, exam.deleted_at)) return false;
    const parentId = String(exam.parent_exam_id || "").trim();
    if (!parentId) return true;
    const parent = byId.get(parentId);
    return Boolean(parent && !isOwnExamHidden(parent.publish_mode, parent.deleted_at));
  });
}

export async function isExamRowVisibleToStudents(
  db: D1Database,
  exam: ExamVisibilityRow | null | undefined
): Promise<boolean> {
  if (!exam || isOwnExamHidden(exam.publish_mode, exam.deleted_at)) return false;
  const parentId = String(exam.parent_exam_id || "").trim();
  if (!parentId) return true;
  const parent = await db
    .prepare("SELECT id, publish_mode, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ?")
    .bind(parentId)
    .first<ExamVisibilityRow>();
  return Boolean(parent && !isOwnExamHidden(parent.publish_mode, parent.deleted_at));
}

export async function loadVisibleExamIdSet(db: D1Database): Promise<Set<string>> {
  const { results } = await db
    .prepare("SELECT id, publish_mode, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams")
    .all<ExamVisibilityRow>();
  const visible = filterVisibleExamsForStudents(results || []);
  const out = new Set<string>();
  for (const row of visible) {
    if (row.id) out.add(row.id);
  }
  return out;
}

export async function resolvePublishStatus(
  db: D1Database,
  exam: { publish_mode?: string; [key: string]: any } | ExamRow
): Promise<PublishStatus> {
  const examMode = (exam.publish_mode || "").trim().toLowerCase();
  if (examMode === "live") return "live";
  if (examMode === "paused") return "paused";
  if (examMode === "draft" || examMode === "archived") return "draft";

  try {
    const row = await db
      .prepare("SELECT body FROM app_content WHERE id = 'app_config'")
      .first<{ body: string }>();

    if (row && row.body) {
      const config = JSON.parse(row.body);
      const defaultMode = (config.default_publish_mode || "").trim().toLowerCase();
      if (defaultMode === "live") return "live";
      if (defaultMode === "paused") return "paused";
      if (defaultMode === "draft") return "draft";
    }
  } catch (_e) {
    // Missing or invalid config -> fallback to draft
  }

  return "draft";
}

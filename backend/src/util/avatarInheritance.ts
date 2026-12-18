// ============================================================================
// Pack 5B Automatic Exam DP Inheritance Resolver
// Precedence: Test Custom DP -> Leaf Exam DP -> Parent Exam DP -> App Default DP
// ============================================================================

export type AvatarSource = "test" | "exam" | "parent" | "default";

export interface ExamAvatarCandidate {
  id: string;
  parent_exam_id?: string | null;
  image_url?: string | null;
  avatar_url?: string | null;
  avatar_emoji?: string | null;
  avatar_color?: number | null;
}

export interface TestAvatarCandidate {
  exam_id?: string | null;
  avatar_url?: string | null;
  avatar_emoji?: string | null;
  avatar_color?: number | null;
}

export interface ResolvedAvatarResult {
  avatarUrl: string;
  avatarEmoji: string;
  avatarColor: number | null;
  hasCustomAvatar: boolean;
  avatarSource: AvatarSource;
}

export function hasExplicitAvatarOverride(row: {
  avatar_url?: string | null;
  image_url?: string | null;
  avatar_emoji?: string | null;
  avatar_color?: number | null;
} | null | undefined): boolean {
  if (!row) return false;
  const url = String(row.avatar_url || row.image_url || "").trim();
  const emoji = String(row.avatar_emoji || "").trim();
  const color = typeof row.avatar_color === "number" && Number.isFinite(row.avatar_color) ? row.avatar_color : -1;
  return Boolean(url || emoji || color >= 0);
}

function extractAvatarFields(row: {
  avatar_url?: string | null;
  image_url?: string | null;
  avatar_emoji?: string | null;
  avatar_color?: number | null;
}): { avatarUrl: string; avatarEmoji: string; avatarColor: number | null } {
  const avatarUrl = String(row.avatar_url || row.image_url || "").trim();
  const avatarEmoji = String(row.avatar_emoji || "").trim();
  const rawColor = row.avatar_color;
  const avatarColor =
    typeof rawColor === "number" && Number.isFinite(rawColor) && rawColor >= 0 ? rawColor : null;
  return { avatarUrl, avatarEmoji, avatarColor };
}

/**
 * Resolves a test's display picture automatically:
 * 1. Test Custom DP (if explicitly set on generated_tests row) -> source="test", hasCustomAvatar=true
 * 2. Leaf Exam DP -> source="exam", hasCustomAvatar=false
 * 3. Parent Exam DP -> source="parent", hasCustomAvatar=false
 * 4. App Default DP (deterministic empty/default sentinel for client AvatarDrawable) -> source="default", hasCustomAvatar=false
 */
export function resolveTestAvatar(
  testRow: TestAvatarCandidate,
  examById: Map<string, ExamAvatarCandidate>
): ResolvedAvatarResult {
  if (hasExplicitAvatarOverride(testRow)) {
    const fields = extractAvatarFields(testRow);
    return {
      ...fields,
      hasCustomAvatar: true,
      avatarSource: "test",
    };
  }

  const leafExamId = String(testRow.exam_id || "").trim();
  const leafExam = leafExamId ? examById.get(leafExamId) : undefined;
  if (leafExam && hasExplicitAvatarOverride(leafExam)) {
    const fields = extractAvatarFields(leafExam);
    return {
      ...fields,
      hasCustomAvatar: false,
      avatarSource: "exam",
    };
  }

  const parentExamId = String(leafExam?.parent_exam_id || "").trim();
  const parentExam = parentExamId ? examById.get(parentExamId) : undefined;
  if (parentExam && hasExplicitAvatarOverride(parentExam)) {
    const fields = extractAvatarFields(parentExam);
    return {
      ...fields,
      hasCustomAvatar: false,
      avatarSource: "parent",
    };
  }

  return {
    avatarUrl: "",
    avatarEmoji: "",
    avatarColor: null,
    hasCustomAvatar: false,
    avatarSource: "default",
  };
}

/**
 * Loads exam + parent exam avatar metadata in at most 2 lightweight SELECT queries
 * (never N+1 per test row).
 */
export async function loadExamAvatarMap(
  db: D1Database,
  examIds?: string[]
): Promise<Map<string, ExamAvatarCandidate>> {
  const map = new Map<string, ExamAvatarCandidate>();
  try {
    if (!examIds) {
      const { results } = await db
        .prepare("SELECT id, parent_exam_id, image_url, avatar_url, avatar_emoji, avatar_color FROM exams")
        .all<ExamAvatarCandidate>();
      for (const row of results || []) {
        if (row?.id) map.set(row.id, row);
      }
      return map;
    }

    const cleanIds = Array.from(new Set(examIds.map((x) => String(x || "").trim()).filter(Boolean)));
    if (cleanIds.length === 0) return map;
    const placeholders = cleanIds.map(() => "?").join(", ");
    const { results: leafRows } = await db
      .prepare(`SELECT id, parent_exam_id, image_url, avatar_url, avatar_emoji, avatar_color FROM exams WHERE id IN (${placeholders})`)
      .bind(...cleanIds)
      .all<ExamAvatarCandidate>();

    const parentIds = new Set<string>();
    for (const row of leafRows || []) {
      if (row?.id) map.set(row.id, row);
      const pid = String(row?.parent_exam_id || "").trim();
      if (pid && !map.has(pid)) parentIds.add(pid);
    }

    if (parentIds.size > 0) {
      const pList = Array.from(parentIds);
      const pHolders = pList.map(() => "?").join(", ");
      const { results: parentRows } = await db
        .prepare(`SELECT id, parent_exam_id, image_url, avatar_url, avatar_emoji, avatar_color FROM exams WHERE id IN (${pHolders})`)
        .bind(...pList)
        .all<ExamAvatarCandidate>();
      for (const row of parentRows || []) {
        if (row?.id) map.set(row.id, row);
      }
    }
  } catch {
    // Best-effort lookup in minimal SQLite fixtures
  }
  return map;
}

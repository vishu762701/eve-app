// ============================================================================
// Pack 5B Resolved Difficulty Engine, Deterministic Run Token Resolution,
// Section Quota Verification & Validation Status Reporting
// ============================================================================

import { findNearDuplicatePairs, normalizeForDedupe } from "../ai/dedupe";
import { ExamRow } from "../types";
import { ExamSectionRule, resolveCanonicalMarkingRules, validateAndNormalizeSections } from "./examScoring";
import {
  extractNumericTestIndex,
  GeneratedQuestionItem,
  parseAndValidateQuestions,
} from "./questionValidation";

export type ResolvedDifficultyValue = "easy" | "medium" | "hard" | "extra_hard" | "mixed";
export type ExamDifficultyMode = ResolvedDifficultyValue | "random" | "adaptive";
export type ValidationStatus = "clean" | "warnings" | "needs_review";

export const RESOLVED_DIFFICULTY_LIST: readonly ResolvedDifficultyValue[] = [
  "easy",
  "medium",
  "hard",
  "extra_hard",
  "mixed",
] as const;

export const VALID_RESOLVED_DIFFICULTIES = new Set<string>(RESOLVED_DIFFICULTY_LIST);

export const VALID_EXAM_DIFFICULTIES = new Set<string>([
  "easy",
  "medium",
  "hard",
  "extra_hard",
  "mixed",
  "random",
  "adaptive",
]);

export const DIFFICULTY_DISPLAY_LABELS: Record<string, string> = {
  easy: "Easy",
  medium: "Medium",
  hard: "Hard",
  extra_hard: "Extreme",
  mixed: "Mixed",
  random: "Random",
  adaptive: "Performance-Guided",
};

export function formatDifficultyLabel(raw: unknown): string {
  const key = String(raw ?? "").trim().toLowerCase();
  if (!key) return "";
  return DIFFICULTY_DISPLAY_LABELS[key] || "Mixed";
}

export function normalizeExamDifficultyMode(raw: unknown): ExamDifficultyMode {
  const key = String(raw ?? "mixed").trim().toLowerCase();
  return (VALID_EXAM_DIFFICULTIES.has(key) ? key : "mixed") as ExamDifficultyMode;
}

export function normalizeResolvedDifficulty(raw: unknown): ResolvedDifficultyValue | null {
  const key = String(raw ?? "").trim().toLowerCase();
  if (!key || !VALID_RESOLVED_DIFFICULTIES.has(key)) return null;
  return key as ResolvedDifficultyValue;
}

/**
 * Deterministic 32-bit FNV-1a selection over RESOLVED_DIFFICULTY_LIST so repeated fetches
 * for the same generationRunId always yield the exact same resolvedDifficulty.
 */
export function pickDeterministicRandomDifficulty(runId: string): ResolvedDifficultyValue {
  const seed = String(runId || "").trim() || "default";
  let hash = 0x811c9dc5;
  for (let i = 0; i < seed.length; i++) {
    hash ^= seed.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193);
  }
  const idx = (hash >>> 0) % RESOLVED_DIFFICULTY_LIST.length;
  return RESOLVED_DIFFICULTY_LIST[idx];
}

export interface AdaptiveEvidenceSummary {
  sampleCount: number;
  windowDays: number;
  avgNormalizedPct: number | null;
  weakTopics: Array<{ topic: string; accuracyPct: number; attempts: number }>;
  rationale: string;
}

/**
 * Honest Performance-Guided (adaptive) difficulty resolver.
 * Enforces minimum sample guard (< 5 counted attempts -> safe "medium" fallback).
 */
export function resolvePerformanceGuidedDifficulty(evidence: {
  sampleCount: number;
  avgNormalizedPct: number | null;
  weakTopicCount?: number;
}): { resolvedDifficulty: ResolvedDifficultyValue; rationale: string } {
  const sampleCount = Math.max(0, Math.floor(Number(evidence.sampleCount || 0)));
  const avgPct = evidence.avgNormalizedPct;
  if (sampleCount < 5 || avgPct === null || !Number.isFinite(avgPct)) {
    return {
      resolvedDifficulty: "medium",
      rationale: `Insufficient attempt sample (${sampleCount}/5 minimum in window); defaulted safely to medium`,
    };
  }
  if (avgPct < 42) {
    return {
      resolvedDifficulty: "easy",
      rationale: `Low recent normalized average (${avgPct.toFixed(1)}% over ${sampleCount} attempts); stepping down to easy to rebuild fundamentals`,
    };
  }
  if (avgPct < 65) {
    if ((evidence.weakTopicCount || 0) >= 2 && avgPct >= 55) {
      return {
        resolvedDifficulty: "mixed",
        rationale: `Moderate average (${avgPct.toFixed(1)}%) with ${evidence.weakTopicCount} weak topics; choosing mixed spread`,
      };
    }
    return {
      resolvedDifficulty: "medium",
      rationale: `Moderate recent normalized average (${avgPct.toFixed(1)}% over ${sampleCount} attempts); locking medium`,
    };
  }
  if (avgPct < 82) {
    return {
      resolvedDifficulty: "hard",
      rationale: `Strong recent normalized average (${avgPct.toFixed(1)}% over ${sampleCount} attempts); raising challenge to hard`,
    };
  }
  return {
    resolvedDifficulty: "extra_hard",
    rationale: `High recent normalized average (${avgPct.toFixed(1)}% over ${sampleCount} attempts); raising challenge to extreme`,
  };
}

export interface GenerationRunResolution {
  generationRunId: string;
  difficultyMode: ExamDifficultyMode;
  resolvedDifficulty: ResolvedDifficultyValue;
  resolvedDifficultyLabel: string;
  difficultyModeLabel: string;
  cycleTag: "easy_booster" | "base" | "adaptive" | "random";
  evidence: AdaptiveEvidenceSummary;
  reusedToken: boolean;
}

export interface StoredDifficultyPerformanceSummary {
  sampleCount: number;
  windowDays: number;
  avgNormalizedPct: number | null;
  difficultyBreakdown: Array<{
    difficulty: string;
    label: string;
    attemptCount: number;
    avgNormalizedPct: number;
  }>;
}

/**
 * Computes raw attempt sample & normalized score metrics for an exam (no average-of-averages),
 * optionally scoped across child exam IDs and grouped by test declared difficulty.
 */
export async function loadExamPerformanceEvidence(
  db: D1Database,
  examIds: string[],
  windowDays: number = 30
): Promise<{
  summary: StoredDifficultyPerformanceSummary;
  weakTopics: Array<{ topic: string; accuracyPct: number; attempts: number }>;
}> {
  const cleanIds = Array.from(new Set(examIds.map((x) => String(x || "").trim()).filter(Boolean)));
  if (cleanIds.length === 0) {
    return {
      summary: { sampleCount: 0, windowDays, avgNormalizedPct: null, difficultyBreakdown: [] },
      weakTopics: [],
    };
  }

  const cutoff = windowDays > 0 ? Date.now() - windowDays * 24 * 60 * 60 * 1000 : 0;
  const clauses = cleanIds.map(() => "(a.exam_id = ? OR a.exam_id LIKE ? ESCAPE '\\')");
  const examBinds: (string | number)[] = [];
  for (const eid of cleanIds) {
    const escaped = eid.replace(/([%_\\])/g, "\\$1");
    examBinds.push(eid, `${escaped}\\_\\_%`);
  }
  const timeClause = cutoff > 0 ? " AND a.timestamp >= ?" : "";
  const binds = cutoff > 0 ? [...examBinds, cutoff] : [...examBinds];

  const attemptRowsRes = await db
    .prepare(
      `SELECT
         a.exam_id,
         a.score,
         a.total,
         a.marking_rules_snapshot_json,
         gt.difficulty AS test_difficulty
       FROM attempts a
       LEFT JOIN generated_tests gt
         ON instr(a.exam_id, '__') > 0
        AND gt.id = substr(a.exam_id, instr(a.exam_id, '__') + 2)
       WHERE a.counted = 1 AND (${clauses.join(" OR ")})${timeClause}`
    )
    .bind(...binds)
    .all<{
      exam_id: string;
      score: number;
      total: number;
      marking_rules_snapshot_json?: string;
      test_difficulty?: string;
    }>();

  const attemptRows = attemptRowsRes.results || [];
  let sumNorm = 0;
  let validCount = 0;
  const byDiff = new Map<string, { count: number; sumNorm: number }>();

  for (const r of attemptRows) {
    const totalQ = Number(r.total || 0);
    let maxScore = totalQ > 0 ? totalQ : 100;
    if (r.marking_rules_snapshot_json) {
      try {
        const parsedObj = JSON.parse(String(r.marking_rules_snapshot_json));
        const parsedRules = resolveCanonicalMarkingRules(parsedObj, { questionCount: totalQ || 100 });
        if (parsedRules && parsedRules.totalMarks > 0) {
          maxScore = parsedRules.totalMarks;
        } else if (parsedRules && parsedRules.marksPerQuestionDen > 0 && totalQ > 0) {
          maxScore = (totalQ * parsedRules.marksPerQuestionNum) / parsedRules.marksPerQuestionDen;
        }
      } catch {}
    }
    const normPct = maxScore > 0 ? Math.max(-100, Math.min(100, (Number(r.score || 0) * 100) / maxScore)) : 0;
    sumNorm += normPct;
    validCount++;

    const diffKey = String(r.test_difficulty || "").trim().toLowerCase() || "untagged";
    const entry = byDiff.get(diffKey) || { count: 0, sumNorm: 0 };
    entry.count++;
    entry.sumNorm += normPct;
    byDiff.set(diffKey, entry);
  }

  const weakRes = await db
    .prepare(
      `SELECT
         CASE WHEN TRIM(COALESCE(aa.topic, '')) = '' THEN 'General' ELSE TRIM(aa.topic) END AS topic,
         COUNT(*) AS total_answers,
         SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) <> '' AND UPPER(TRIM(aa.selected)) = UPPER(TRIM(aa.correct)) THEN 1 ELSE 0 END) AS correct_count
       FROM attempt_answers aa
       INNER JOIN attempts a ON aa.attempt_id = a.id
       WHERE a.counted = 1 AND (${clauses.join(" OR ")})${timeClause}
       GROUP BY CASE WHEN TRIM(COALESCE(aa.topic, '')) = '' THEN 'General' ELSE TRIM(aa.topic) END
       HAVING COUNT(*) >= 3`
    )
    .bind(...binds)
    .all<{ topic: string; total_answers: number; correct_count: number }>();

  const weakTopics = (weakRes.results || [])
    .map((w) => {
      const attempts = Number(w.total_answers || 0);
      const correct = Number(w.correct_count || 0);
      const accuracyPct = attempts > 0 ? Math.round((correct * 1000) / attempts) / 10 : 0;
      return {
        topic: String(w.topic || "General"),
        accuracyPct,
        attempts,
      };
    })
    .sort((a, b) => a.accuracyPct - b.accuracyPct || b.attempts - a.attempts)
    .slice(0, 8);

  const difficultyBreakdown = Array.from(byDiff.entries())
    .map(([difficulty, stat]) => ({
      difficulty,
      label: difficulty === "untagged" ? "Legacy / Untagged" : formatDifficultyLabel(difficulty),
      attemptCount: stat.count,
      avgNormalizedPct: stat.count > 0 ? Math.round((stat.sumNorm / stat.count) * 10) / 10 : 0,
    }))
    .sort((a, b) => b.attemptCount - a.attemptCount);

  return {
    summary: {
      sampleCount: validCount,
      windowDays,
      avgNormalizedPct: validCount > 0 ? Math.round((sumNorm / validCount) * 10) / 10 : null,
      difficultyBreakdown,
    },
    weakTopics,
  };
}

/**
 * Resolves and persists a generationRunId token so repeated fetches for the same runId
 * return the exact same locked resolvedDifficulty (critical for Random and Performance-Guided modes).
 */
export async function resolveAndPersistGenerationRun(
  db: D1Database,
  exam: Pick<ExamRow, "id" | "ai_difficulty" | "easy_every_n_tests">,
  promptFingerprint: string,
  nextTestNumber: number | string,
  requestedRunId?: string
): Promise<GenerationRunResolution> {
  const cleanRequestedId = String(requestedRunId || "").trim().slice(0, 128);
  const difficultyMode = normalizeExamDifficultyMode(exam.ai_difficulty);

  if (cleanRequestedId) {
    try {
      const existing = await db
        .prepare("SELECT * FROM generation_run_tokens WHERE run_id = ? AND exam_id = ?")
        .bind(cleanRequestedId, exam.id)
        .first<any>();
      if (existing) {
        const storedResolved = normalizeResolvedDifficulty(existing.resolved_difficulty) || "medium";
        const storedMode = normalizeExamDifficultyMode(existing.difficulty_mode);
        let parsedEvidence: AdaptiveEvidenceSummary = {
          sampleCount: Number(existing.sample_count || 0),
          windowDays: Number(existing.window_days || 30),
          avgNormalizedPct: null,
          weakTopics: [],
          rationale: "Reused existing generation run token",
        };
        try {
          const evObj = JSON.parse(String(existing.evidence_json || "{}"));
          if (evObj && typeof evObj === "object") {
            parsedEvidence = {
              sampleCount: Number(evObj.sampleCount ?? existing.sample_count ?? 0),
              windowDays: Number(evObj.windowDays ?? existing.window_days ?? 30),
              avgNormalizedPct: typeof evObj.avgNormalizedPct === "number" ? evObj.avgNormalizedPct : null,
              weakTopics: Array.isArray(evObj.weakTopics) ? evObj.weakTopics : [],
              rationale: String(evObj.rationale || parsedEvidence.rationale),
            };
          }
        } catch {}
        return {
          generationRunId: String(existing.run_id),
          difficultyMode: storedMode,
          resolvedDifficulty: storedResolved,
          resolvedDifficultyLabel: formatDifficultyLabel(storedResolved),
          difficultyModeLabel: formatDifficultyLabel(storedMode),
          cycleTag: (String(existing.cycle_tag || "base") as any),
          evidence: parsedEvidence,
          reusedToken: true,
        };
      }
    } catch {
      // Fall through if table isn't initialized in an isolated unit fixture without migrations
    }
  }

  const runId = cleanRequestedId || `run_${crypto.randomUUID()}`;
  const cadence = Number(exam.easy_every_n_tests ?? 0);
  const testNum = extractNumericTestIndex(nextTestNumber);

  let resolvedDifficulty: ResolvedDifficultyValue = "medium";
  let cycleTag: "easy_booster" | "base" | "adaptive" | "random" = "base";
  const evidencePayload = await loadExamPerformanceEvidence(db, [exam.id], 30);
  const weakCountBelow55 = evidencePayload.weakTopics.filter((t) => t.accuracyPct < 55).length;

  let rationale = `Configured mode '${formatDifficultyLabel(difficultyMode)}'`;
  if (Number.isInteger(cadence) && cadence >= 2 && cadence <= 10 && testNum > 0 && testNum % cadence === 0) {
    resolvedDifficulty = "easy";
    cycleTag = "easy_booster";
    rationale = `Easy Booster Cycle triggered on test #${testNum} (every ${cadence} tests)`;
  } else if (difficultyMode === "random") {
    resolvedDifficulty = pickDeterministicRandomDifficulty(runId);
    cycleTag = "random";
    rationale = `Random mode deterministically locked '${formatDifficultyLabel(resolvedDifficulty)}' for run '${runId}'`;
  } else if (difficultyMode === "adaptive") {
    const guided = resolvePerformanceGuidedDifficulty({
      sampleCount: evidencePayload.summary.sampleCount,
      avgNormalizedPct: evidencePayload.summary.avgNormalizedPct,
      weakTopicCount: weakCountBelow55,
    });
    resolvedDifficulty = guided.resolvedDifficulty;
    cycleTag = "adaptive";
    rationale = guided.rationale;
  } else {
    resolvedDifficulty = normalizeResolvedDifficulty(difficultyMode) || "medium";
    cycleTag = "base";
  }

  const evidence: AdaptiveEvidenceSummary = {
    sampleCount: evidencePayload.summary.sampleCount,
    windowDays: evidencePayload.summary.windowDays,
    avgNormalizedPct: evidencePayload.summary.avgNormalizedPct,
    weakTopics: evidencePayload.weakTopics,
    rationale,
  };

  try {
    await db
      .prepare(
        `INSERT OR IGNORE INTO generation_run_tokens (
           run_id, exam_id, difficulty_mode, resolved_difficulty, cycle_tag,
           prompt_fingerprint, sample_count, window_days, evidence_json, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        runId,
        exam.id,
        difficultyMode,
        resolvedDifficulty,
        cycleTag,
        promptFingerprint,
        evidence.sampleCount,
        evidence.windowDays,
        JSON.stringify(evidence),
        Date.now()
      )
      .run();
  } catch {
    // Non-fatal in minimal test tables without generation_run_tokens
  }

  return {
    generationRunId: runId,
    difficultyMode,
    resolvedDifficulty,
    resolvedDifficultyLabel: formatDifficultyLabel(resolvedDifficulty),
    difficultyModeLabel: formatDifficultyLabel(difficultyMode),
    cycleTag,
    evidence,
    reusedToken: false,
  };
}

export interface ValidationReportPayload {
  summary: string;
  nearDuplicateCount: number;
  missingTopicCount: number;
  sectionMismatchCount: number;
  nearDuplicates: Array<{
    questionNumber: number;
    questionText: string;
    matchedSource: "internal" | "existing_bank";
    matchedQuestionText: string;
    similarity: number;
  }>;
  warnings: string[];
  hardErrors?: string[];
  wrongPaperTopicCount?: number;
  unmappedTopicCount?: number;
  missingUnitCount?: number;
  historicalPatternStatus?: "available" | "unavailable";
  evidenceDisclosures?: string[];
  unsupportedOfficialMetadata?: string[];
  semanticVerificationNote?: string;
  checkedAt: number;
}

export interface ValidatedTestWithReportResult {
  questions: GeneratedQuestionItem[];
  validationStatus: ValidationStatus;
  validationReport: ValidationReportPayload;
  validationReportJson: string;
}

export function parseExamSectionsSafe(rawSectionsJson: unknown, expectedCount: number): ExamSectionRule[] {
  const checked = validateAndNormalizeSections(rawSectionsJson, expectedCount);
  if (checked.valid) return checked.sections;
  // Fallback lenient parse if legacy total count differs slightly
  if (typeof rawSectionsJson === "string") {
    try {
      const parsed = JSON.parse(rawSectionsJson);
      if (Array.isArray(parsed)) {
        return parsed
          .filter((x) => x && typeof x === "object" && Number((x as any).questionCount) > 0)
          .map((x: any, idx: number) => ({
            id: String(x.id || `sec_${idx + 1}`),
            name: String(x.name || x.title || `Section ${idx + 1}`),
            questionCount: Math.round(Number(x.questionCount || 0)),
          }));
      }
    } catch {}
  }
  return [];
}

/**
 * Validates section-wise question counts whenever an exam defines sections.
 * Hard-rejects when total != sum(sections) or per-section question counts do not match.
 */
export function validateSectionDistribution(
  questions: GeneratedQuestionItem[],
  sections: ExamSectionRule[]
): { valid: true } | { valid: false; error: string } {
  if (!Array.isArray(sections) || sections.length === 0) {
    return { valid: true };
  }
  const expectedTotal = sections.reduce((acc, s) => acc + s.questionCount, 0);
  if (questions.length !== expectedTotal) {
    return {
      valid: false,
      error: `Exam defines ${sections.length} section(s) totaling ${expectedTotal} questions, but got ${questions.length}`,
    };
  }

  const byId = new Map<string, ExamSectionRule>();
  const byName = new Map<string, ExamSectionRule>();
  const counts = new Map<string, number>();
  for (const s of sections) {
    byId.set(s.id.trim().toLowerCase(), s);
    byName.set(s.name.trim().toLowerCase(), s);
    counts.set(s.id, 0);
  }

  let unmapped = 0;
  for (const q of questions) {
    const sid = String(q.sectionId || "").trim().toLowerCase();
    const sname = String(q.sectionName || "").trim().toLowerCase();
    const matched = (sid && byId.get(sid)) || (sname && byName.get(sname)) || (sid && byName.get(sid)) || (sname && byId.get(sname));
    if (matched) {
      counts.set(matched.id, (counts.get(matched.id) || 0) + 1);
    } else {
      unmapped++;
    }
  }

  if (unmapped > 0) {
    const expectedList = sections.map((s) => `${s.name} (${s.id}: ${s.questionCount})`).join(", ");
    return {
      valid: false,
      error: `${unmapped} question(s) are missing a valid sectionId/sectionName matching exam sections [${expectedList}]`,
    };
  }

  for (const s of sections) {
    const actual = counts.get(s.id) || 0;
    if (actual !== s.questionCount) {
      return {
        valid: false,
        error: `Section "${s.name}" (${s.id}) expects ${s.questionCount} questions, got ${actual}`,
      };
    }
  }

  return { valid: true };
}

/**
 * Wraps existing parseAndValidateQuestions (never rewrites it from scratch):
 * - Hard-rejects structural errors, invalid options/keys, exact duplicate stems, and invalid section counts.
 * - Soft-reports near-duplicates against existing bank/test stems + metadata quality into validationStatus/reportJson.
 */
export function validateTestPayloadWithReport(
  rawJsonOrArray: string | unknown[],
  options?: {
    sections?: ExamSectionRule[];
    existingQuestions?: Array<{ id?: string; questionText: string }>;
    allowedTopics?: string[];
    forbiddenWrongPaperTopics?: string[];
    requiredUnitTitles?: string[];
    historicalPatternStatus?: "available" | "unavailable";
    unsupportedOfficialMetadata?: string[];
  }
): ValidatedTestWithReportResult {
  const rawString = typeof rawJsonOrArray === "string" ? rawJsonOrArray : JSON.stringify(rawJsonOrArray);
  const questions = parseAndValidateQuestions(rawString);

  // Hard exact-duplicate check across normalized stems (punctuation/number insensitive via normalizeForDedupe)
  const seenNormalized = new Set<string>();
  for (let i = 0; i < questions.length; i++) {
    const norm = normalizeForDedupe(questions[i].questionText);
    if (!norm) {
      throw new Error(`Question #${i + 1} stem becomes empty after normalization`);
    }
    if (seenNormalized.has(norm)) {
      throw new Error(`Exact duplicate normalized question stem found at #${i + 1}`);
    }
    seenNormalized.add(norm);
  }

  const sections = options?.sections || [];
  if (sections.length > 0) {
    const secCheck = validateSectionDistribution(questions, sections);
    if (!secCheck.valid) {
      throw new Error(secCheck.error);
    }
  }

  const forbiddenTopics = (options?.forbiddenWrongPaperTopics || [])
    .map((t) => String(t || "").trim().toLowerCase())
    .filter((t) => t.length >= 3);
  if (forbiddenTopics.length > 0) {
    const forbiddenSet = new Set(forbiddenTopics);
    for (let i = 0; i < questions.length; i++) {
      const qTopic = String(questions[i].topic || "").trim().toLowerCase();
      if (qTopic && forbiddenSet.has(qTopic)) {
        throw new Error(`Question #${i + 1} references wrong-paper topic '${questions[i].topic}'`);
      }
    }
  }

  const warnings: string[] = [];
  const nearDuplicates: ValidationReportPayload["nearDuplicates"] = [];

  // Intra-test near-duplicate check
  const internalScan = findNearDuplicatePairs(
    questions.map((q, idx) => ({
      id: `q_${idx + 1}`,
      sourceType: "generated_test" as const,
      questionText: q.questionText,
      topic: q.topic || "",
    })),
    0.72
  );
  for (const p of internalScan.pairs.slice(0, 25)) {
    const qNum = Number(String(p.questionId).replace("q_", "")) || 0;
    nearDuplicates.push({
      questionNumber: qNum,
      questionText: p.questionText.slice(0, 140),
      matchedSource: "internal",
      matchedQuestionText: p.matchedQuestionText.slice(0, 140),
      similarity: Math.round(p.similarityScore * 100) / 100,
    });
  }

  // Existing exam bank/test near-duplicate check (soft warning, hard exact match rejected by upload handler when enabled)
  const existing = options?.existingQuestions || [];
  if (existing.length > 0) {
    const existingSet = existing.slice(0, 250).map((e, idx) => ({
      id: `ex_${e.id || idx}`,
      sourceType: "bank" as const,
      questionText: e.questionText,
    }));
    const crossScan = findNearDuplicatePairs(
      [
        ...existingSet,
        ...questions.map((q, idx) => ({
          id: `new_${idx + 1}`,
          sourceType: "generated_test" as const,
          questionText: q.questionText,
          topic: q.topic || "",
        })),
      ],
      0.75
    );
    const crossPairs = crossScan.pairs
      .filter((p) => p.questionId.startsWith("new_") && p.duplicateOfId.startsWith("ex_"))
      .slice(0, 40);

    for (const p of crossPairs) {
      const qNum = Number(p.questionId.replace("new_", "")) || 0;
      nearDuplicates.push({
        questionNumber: qNum,
        questionText: p.questionText.slice(0, 140),
        matchedSource: "existing_bank",
        matchedQuestionText: p.matchedQuestionText.slice(0, 140),
        similarity: Math.round(p.similarityScore * 100) / 100,
      });
    }
  }

  let missingTopicCount = 0;
  let unmappedTopicCount = 0;
  const allowedNorms = (options?.allowedTopics || [])
    .map((t) => String(t || "").trim().toLowerCase())
    .filter((t) => t.length >= 2);
  const allowedSet = new Set(allowedNorms);

  const presentTopicsLower: string[] = [];
  for (const q of questions) {
    const qTopic = String(q.topic || "").trim();
    if (!qTopic) {
      missingTopicCount++;
    } else {
      const low = qTopic.toLowerCase();
      presentTopicsLower.push(low);
      if (allowedSet.size > 0) {
        const matched = allowedSet.has(low) || allowedNorms.some((a) => a.includes(low) || low.includes(a));
        if (!matched) unmappedTopicCount++;
      }
    }
  }
  if (missingTopicCount > Math.ceil(questions.length * 0.5) && questions.length >= 4) {
    warnings.push(`${missingTopicCount}/${questions.length} questions have no topic tag`);
  }
  if (unmappedTopicCount > 0) {
    warnings.push(`${unmappedTopicCount} question(s) carry topic tags not directly matched in the active syllabus reference list (review recommended)`);
  }

  let missingUnitCount = 0;
  const reqUnits = (options?.requiredUnitTitles || []).map((u) => String(u || "").trim()).filter((u) => u.length >= 3);
  if (reqUnits.length > 0 && questions.length >= reqUnits.length) {
    for (const unit of reqUnits) {
      const uLow = unit.toLowerCase();
      const hit = presentTopicsLower.some((t) => t.includes(uLow) || uLow.includes(t));
      if (!hit) missingUnitCount++;
    }
    if (missingUnitCount > 0) {
      warnings.push(`${missingUnitCount} syllabus unit(s) have no directly tagged question in this test`);
    }
  }

  const evidenceDisclosures: string[] = [];
  if (options?.unsupportedOfficialMetadata && options.unsupportedOfficialMetadata.length > 0) {
    warnings.push(`Unsupported official metadata claim(s): ${options.unsupportedOfficialMetadata.slice(0, 5).join(", ")}`);
  }
  if (options?.historicalPatternStatus === "unavailable") {
    evidenceDisclosures.push("Historical PYQ pattern evidence is unavailable; alignment relies on the verified official syllabus only.");
  }
  if (nearDuplicates.length > 0) {
    warnings.push(`${nearDuplicates.length} near-duplicate stem pair(s) detected`);
  }

  let validationStatus: ValidationStatus = "clean";
  const highRiskNearDupes = nearDuplicates.filter((d) => d.similarity >= 0.85).length;
  if (highRiskNearDupes > 0 || nearDuplicates.length >= 3) {
    validationStatus = "needs_review";
  } else if (nearDuplicates.length > 0 || warnings.length > 0) {
    validationStatus = "warnings";
  }

  const summary =
    validationStatus === "clean"
      ? "Clean — all structural, section, and duplicate checks passed"
      : validationStatus === "warnings"
      ? `Warnings (${warnings.length} item${warnings.length === 1 ? "" : "s"} requiring review)`
      : `Needs Review (${nearDuplicates.length} high-similarity duplicate warning${nearDuplicates.length === 1 ? "" : "s"})`;

  const report: ValidationReportPayload = {
    summary,
    nearDuplicateCount: nearDuplicates.length,
    missingTopicCount,
    sectionMismatchCount: 0,
    nearDuplicates: nearDuplicates.slice(0, 20),
    warnings,
    hardErrors: [],
    wrongPaperTopicCount: 0,
    unmappedTopicCount,
    missingUnitCount,
    ...(options?.historicalPatternStatus ? { historicalPatternStatus: options.historicalPatternStatus } : {}),
    ...(evidenceDisclosures.length > 0 ? { evidenceDisclosures } : {}),
    ...(options?.unsupportedOfficialMetadata && options.unsupportedOfficialMetadata.length > 0
      ? { unsupportedOfficialMetadata: options.unsupportedOfficialMetadata.slice(0, 10) }
      : {}),
    semanticVerificationNote:
      "Structural validation does not establish factual accuracy, mathematical correctness, or Hindi-English translation equivalence.",
    checkedAt: Date.now(),
  };

  return {
    questions,
    validationStatus,
    validationReport: report,
    validationReportJson: JSON.stringify(report),
  };
}

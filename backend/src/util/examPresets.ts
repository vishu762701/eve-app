// ============================================================================
// Pack 5A Server-Driven Exam Presets Mapper, Validator & Staleness Helper
// ============================================================================

import {
  CanonicalMarkingRules,
  ExamSectionRule,
  normalizeFlexibleCutoffs,
  resolveCanonicalMarkingRules,
  safeStoredCutoffs,
  validateAndNormalizeSections,
  validateMarkingRulesInput,
} from "./examScoring";

export interface ExamPresetSubExamBlueprint {
  examName: string;
  category: string;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  markingRules: CanonicalMarkingRules;
  sections: ExamSectionRule[];
}

export interface ExamPresetDto {
  id: string;
  slug: string;
  name: string;
  category: string;
  region: "Rajasthan" | "India";
  isBundle: boolean;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  aiLanguage: "bilingual" | "hindi" | "english";
  avatarEmoji: string;
  avatarColor: number;
  officialSourceUrl: string;
  verifiedOn: string;
  isStale: boolean;
  markingRules: CanonicalMarkingRules;
  sections: ExamSectionRule[];
  cutoffs: Record<string, number>;
  officialCutoffYear: number;
  officialCutoffs: Record<string, number>;
  bundleSubExams: ExamPresetSubExamBlueprint[];
  sortOrder: number;
  updatedAt: number;
}

const STALE_THRESHOLD_MS = 365 * 24 * 60 * 60 * 1000;

export function isPresetVerifiedStale(verifiedOn: string | undefined | null, nowMs: number = Date.now()): boolean {
  const clean = String(verifiedOn || "").trim();
  if (!clean) return true;
  const parsed = Date.parse(clean);
  if (!Number.isFinite(parsed)) return true;
  return nowMs - parsed > STALE_THRESHOLD_MS;
}

export function validateOfficialSourceUrlInput(raw: unknown): { valid: boolean; value: string; error?: string } {
  const url = String(raw ?? "").trim();
  if (!url) return { valid: true, value: "" };
  try {
    const parsed = new URL(url);
    if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
      return { valid: false, value: "", error: "officialSourceUrl must start with http:// or https://" };
    }
    if (parsed.username || parsed.password) {
      return { valid: false, value: "", error: "officialSourceUrl must not include credentials" };
    }
    return { valid: true, value: url.slice(0, 500) };
  } catch {
    return { valid: false, value: "", error: "officialSourceUrl must be a valid URL" };
  }
}

export function validateVerifiedOnInput(raw: unknown): { valid: boolean; value: string; error?: string } {
  const val = String(raw ?? "").trim();
  if (!val) return { valid: true, value: "" };
  if (!/^\d{4}-\d{2}-\d{2}$/.test(val) || !Number.isFinite(Date.parse(val))) {
    return { valid: false, value: "", error: "verifiedOn must use YYYY-MM-DD format" };
  }
  return { valid: true, value: val };
}

export function mapExamPresetRow(row: Record<string, any>, nowMs: number = Date.now()): ExamPresetDto {
  const questionCount = Math.max(1, Number(row.default_question_count ?? 100) || 100);
  let rawRules: Record<string, unknown> = {};
  try {
    rawRules = JSON.parse(String(row.marking_rules_json || "{}"));
  } catch {}
  const markingRules = resolveCanonicalMarkingRules(rawRules, {
    questionCount,
    negativeMarkingText: String(row.default_negative_marking_text || "0"),
  });

  let sections: ExamSectionRule[] = [];
  try {
    const parsedSec = JSON.parse(String(row.sections_json || "[]"));
    if (Array.isArray(parsedSec)) sections = parsedSec;
  } catch {}

  let bundleSubExams: ExamPresetSubExamBlueprint[] = [];
  try {
    const parsedSub = JSON.parse(String(row.bundle_sub_exams_json || "[]"));
    if (Array.isArray(parsedSub)) {
      bundleSubExams = parsedSub.map((sub: any) => {
        const subQs = Math.max(1, Number(sub.questionCount ?? questionCount) || questionCount);
        const subRules = resolveCanonicalMarkingRules(sub.markingRules || {}, {
          questionCount: subQs,
          negativeMarkingText: String(sub.negativeMarkingText || row.default_negative_marking_text || "0"),
        });
        return {
          examName: String(sub.examName || "").trim(),
          category: String(sub.category || row.category || "General").trim(),
          timeLimitMinutes: Math.max(1, Number(sub.timeLimitMinutes ?? row.default_time_limit_minutes ?? 60) || 60),
          questionCount: subQs,
          negativeMarkingText: subRules.wrongPenaltyText,
          markingRules: subRules,
          sections: Array.isArray(sub.sections) ? sub.sections : [],
        };
      }).filter((s) => s.examName.length > 0);
    }
  } catch {}

  const region = String(row.region || "India").trim().toLowerCase() === "rajasthan" ? "Rajasthan" : "India";
  const langRaw = String(row.default_ai_language || "bilingual").trim().toLowerCase();
  const aiLanguage = langRaw === "hindi" || langRaw === "english" ? langRaw : "bilingual";
  const verifiedOn = String(row.verified_on || "").trim();

  return {
    id: String(row.id || ""),
    slug: String(row.slug || ""),
    name: String(row.name || ""),
    category: String(row.category || "General"),
    region,
    isBundle: Boolean(row.is_bundle),
    timeLimitMinutes: Math.max(1, Number(row.default_time_limit_minutes ?? 60) || 60),
    questionCount,
    negativeMarkingText: markingRules.wrongPenaltyText,
    aiLanguage,
    avatarEmoji: String(row.default_avatar_emoji || ""),
    avatarColor: row.default_avatar_color !== null && row.default_avatar_color !== undefined ? Number(row.default_avatar_color) : -1,
    officialSourceUrl: String(row.official_source_url || ""),
    verifiedOn,
    isStale: isPresetVerifiedStale(verifiedOn, nowMs),
    markingRules,
    sections,
    cutoffs: safeStoredCutoffs(row.cutoffs_json),
    officialCutoffYear: Math.max(0, Number(row.official_cutoff_year ?? 0) || 0),
    officialCutoffs: safeStoredCutoffs(row.official_cutoffs_json),
    bundleSubExams,
    sortOrder: Number(row.sort_order ?? 0) || 0,
    updatedAt: Number(row.updated_at ?? 0) || 0,
  };
}

export function validatePresetMutationPayload(
  body: Record<string, unknown>,
  existing?: Record<string, any> | null
): { valid: true; normalized: Record<string, any> } | { valid: false; error: string } {
  const name = body.name !== undefined ? String(body.name || "").trim() : String(existing?.name || "").trim();
  if (!name || name.length > 140) {
    return { valid: false, error: "Preset name is required and must be <= 140 characters." };
  }
  const slugRaw =
    body.slug !== undefined
      ? String(body.slug || "").trim().toLowerCase()
      : existing?.slug || name.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "");
  const slug = slugRaw.slice(0, 96);
  if (!slug || !/^[a-z0-9-]+$/.test(slug)) {
    return { valid: false, error: "Preset slug must contain only lowercase letters, numbers, and hyphens." };
  }

  const category =
    body.category !== undefined ? String(body.category || "").trim() || "General" : String(existing?.category || "General");
  const regionRaw = body.region !== undefined ? String(body.region || "India").trim().toLowerCase() : String(existing?.region || "India").toLowerCase();
  const region = regionRaw === "rajasthan" ? "Rajasthan" : "India";
  const isBundle = body.isBundle !== undefined ? Boolean(body.isBundle) : Boolean(existing?.is_bundle);
  const timeLimitMinutes =
    body.timeLimitMinutes !== undefined ? Number(body.timeLimitMinutes) : Number(existing?.default_time_limit_minutes ?? 60);
  if (!Number.isInteger(timeLimitMinutes) || timeLimitMinutes < 1 || timeLimitMinutes > 600) {
    return { valid: false, error: "timeLimitMinutes must be an integer between 1 and 600." };
  }
  const questionCount =
    body.questionCount !== undefined ? Number(body.questionCount) : Number(existing?.default_question_count ?? 100);
  if (!Number.isInteger(questionCount) || questionCount < 1 || questionCount > 500) {
    return { valid: false, error: "questionCount must be an integer between 1 and 500." };
  }

  const srcCheck = validateOfficialSourceUrlInput(
    body.officialSourceUrl !== undefined ? body.officialSourceUrl : existing?.official_source_url
  );
  if (!srcCheck.valid) return { valid: false, error: srcCheck.error || "Invalid officialSourceUrl" };

  const verCheck = validateVerifiedOnInput(
    body.verifiedOn !== undefined ? body.verifiedOn : existing?.verified_on
  );
  if (!verCheck.valid) return { valid: false, error: verCheck.error || "Invalid verifiedOn" };

  const existingRules = existing?.marking_rules_json ? JSON.parse(String(existing.marking_rules_json || "{}")) : {};
  const rulesInput = body.markingRules !== undefined ? body.markingRules : existingRules;
  const mergedRulesInput =
    typeof rulesInput === "object" && rulesInput !== null && !Array.isArray(rulesInput)
      ? {
          ...(rulesInput as Record<string, unknown>),
          ...(body.negativeMarkingText !== undefined ? { negativeMarkingText: body.negativeMarkingText } : {}),
        }
      : {};
  const rulesVal = validateMarkingRulesInput(mergedRulesInput, questionCount);
  if (!rulesVal.valid) return { valid: false, error: rulesVal.error };

  const sectionsInput =
    body.sections !== undefined
      ? body.sections
      : existing?.sections_json
      ? JSON.parse(String(existing.sections_json || "[]"))
      : [];
  const secVal = validateAndNormalizeSections(sectionsInput, questionCount);
  if (!secVal.valid) return { valid: false, error: secVal.error };

  const cutoffsInput =
    body.cutoffs !== undefined ? body.cutoffs : safeStoredCutoffs(existing?.cutoffs_json);
  const cutoffs = normalizeFlexibleCutoffs(cutoffsInput);
  if (!cutoffs) return { valid: false, error: "Invalid cutoffs map." };

  const officialCutoffsInput =
    body.officialCutoffs !== undefined ? body.officialCutoffs : safeStoredCutoffs(existing?.official_cutoffs_json);
  const officialCutoffs = normalizeFlexibleCutoffs(officialCutoffsInput);
  if (!officialCutoffs) return { valid: false, error: "Invalid officialCutoffs map." };

  const officialCutoffYear =
    body.officialCutoffYear !== undefined
      ? Math.round(Number(body.officialCutoffYear))
      : Number(existing?.official_cutoff_year ?? 0);
  if (!Number.isInteger(officialCutoffYear) || officialCutoffYear < 0 || (officialCutoffYear > 0 && (officialCutoffYear < 1990 || officialCutoffYear > 2100))) {
    return { valid: false, error: "officialCutoffYear must be 0 or between 1990 and 2100." };
  }

  let bundleSubExams: ExamPresetSubExamBlueprint[] = [];
  const rawBundle =
    body.bundleSubExams !== undefined
      ? body.bundleSubExams
      : existing?.bundle_sub_exams_json
      ? JSON.parse(String(existing.bundle_sub_exams_json || "[]"))
      : [];
  if (Array.isArray(rawBundle)) {
    if (rawBundle.length > 10) {
      return { valid: false, error: "Preset bundle cannot contain more than 10 sub-exams." };
    }
    for (const rawSub of rawBundle) {
      if (!rawSub || typeof rawSub !== "object") continue;
      const subName = String((rawSub as any).examName || "").trim();
      if (!subName) return { valid: false, error: "Each bundle sub-exam must have a non-empty examName." };
      const subQs = Math.round(Number((rawSub as any).questionCount ?? questionCount));
      const subMins = Math.round(Number((rawSub as any).timeLimitMinutes ?? timeLimitMinutes));
      const subRulesVal = validateMarkingRulesInput((rawSub as any).markingRules || {}, subQs);
      if (!subRulesVal.valid) return { valid: false, error: `Bundle sub-exam "${subName}": ${subRulesVal.error}` };
      const subSecVal = validateAndNormalizeSections((rawSub as any).sections || [], subQs);
      if (!subSecVal.valid) return { valid: false, error: `Bundle sub-exam "${subName}": ${subSecVal.error}` };
      bundleSubExams.push({
        examName: subName,
        category: String((rawSub as any).category || category).trim() || category,
        timeLimitMinutes: Math.max(1, Math.min(600, subMins)),
        questionCount: subQs,
        negativeMarkingText: subRulesVal.rules.wrongPenaltyText,
        markingRules: subRulesVal.rules,
        sections: subSecVal.sections,
      });
    }
  }

  const aiLangRaw =
    body.aiLanguage !== undefined
      ? String(body.aiLanguage || "bilingual").trim().toLowerCase()
      : String(existing?.default_ai_language || "bilingual").toLowerCase();
  const aiLanguage = aiLangRaw === "hindi" || aiLangRaw === "english" ? aiLangRaw : "bilingual";
  const avatarEmoji =
    body.avatarEmoji !== undefined ? String(body.avatarEmoji || "").trim().slice(0, 64) : String(existing?.default_avatar_emoji || "");
  const avatarColor =
    body.avatarColor !== undefined ? Number(body.avatarColor) : Number(existing?.default_avatar_color ?? -1);
  const sortOrder =
    body.sortOrder !== undefined ? Math.round(Number(body.sortOrder)) : Number(existing?.sort_order ?? 500);

  return {
    valid: true,
    normalized: {
      name,
      slug,
      category,
      region,
      isBundle: isBundle || bundleSubExams.length > 0 ? 1 : 0,
      timeLimitMinutes,
      questionCount,
      negativeMarkingText: rulesVal.rules.wrongPenaltyText,
      aiLanguage,
      avatarEmoji,
      avatarColor: Number.isInteger(avatarColor) && avatarColor >= -1 ? avatarColor : -1,
      officialSourceUrl: srcCheck.value,
      verifiedOn: verCheck.value,
      markingRulesJson: JSON.stringify(rulesVal.rules),
      sectionsJson: JSON.stringify(secVal.sections),
      cutoffsJson: JSON.stringify(cutoffs),
      officialCutoffYear,
      officialCutoffsJson: JSON.stringify(officialCutoffs),
      bundleSubExamsJson: JSON.stringify(bundleSubExams),
      sortOrder: Number.isFinite(sortOrder) ? sortOrder : 500,
    },
  };
}

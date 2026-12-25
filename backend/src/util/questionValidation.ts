// ============================================================================
// Pure Question Validation, Normalization, Dedupe, Difficulty & Exam Helpers
// ============================================================================

import { normalizeForDedupe, QuestionDepthLevel } from "../ai/dedupe";
import { normalizeFlexibleCutoffs } from "./examScoring";

export interface GeneratedQuestionItem {
  questionText: string;
  optionA: string;
  optionB: string;
  optionC: string;
  optionD: string;
  correctAnswer: string;
  explanation: string;
  topic?: string;
  questionFingerprint?: string;
  conceptKey?: string;
  depthLevel?: QuestionDepthLevel;
  duplicateOfId?: string | null;
  similarityScore?: number;
  questionTextHi?: string;
  optionAHi?: string;
  optionBHi?: string;
  optionCHi?: string;
  optionDHi?: string;
  explanationHi?: string;
  sectionId?: string;
  sectionName?: string;
}

export type TestKind = "full" | "topic" | "pyq";

/**
 * Normalizes a generated test kind into `"full" | "topic" | "pyq"`.
 * Explicit `"pyq"` and `"topic"` win; legacy empty/`"full"` rows with a non-empty `topicId`
 * resolve to `"topic"`, otherwise defaulting to `"full"`.
 */
export function normalizeTestKind(rawKind: unknown, topicId?: unknown): TestKind {
  const kind = String(rawKind ?? "").trim().toLowerCase();
  if (kind === "pyq") return "pyq";
  if (kind === "topic") return "topic";
  const topic = String(topicId ?? "").trim();
  return topic ? "topic" : "full";
}

export interface EffectiveDifficultyResult {
  difficulty: "easy" | "medium" | "hard" | "extra_hard" | "mixed";
  cycleTag: "easy_booster" | "base" | "adaptive";
}

function normalizeDifficultyOption(difficulty?: string): "easy" | "medium" | "hard" | "extra_hard" | "mixed" {
  const value = String(difficulty || "mixed").trim().toLowerCase();
  if (
    value === "easy" ||
    value === "medium" ||
    value === "hard" ||
    value === "extra_hard" ||
    value === "mixed"
  ) {
    return value;
  }
  return "mixed";
}

/**
 * Resolves concrete difficulty from recent student average score percentage.
 * Falls back to `"mixed"` when `< 3` recent attempts exist or score is unavailable.
 */
export function resolveAdaptiveDifficulty(
  avgScorePct: number | null | undefined,
  attemptCount?: number | null
): "easy" | "medium" | "hard" | "mixed" {
  if (typeof attemptCount === "number" && attemptCount < 3) {
    return "mixed";
  }
  if (typeof avgScorePct !== "number" || !Number.isFinite(avgScorePct)) {
    return "mixed";
  }
  if (avgScorePct < 45) {
    return "easy";
  }
  if (avgScorePct <= 72) {
    return "medium";
  }
  return "hard";
}

/**
 * Resolves topic-wise test difficulty:
 * - Explicit `difficultyOverride` (`easy` | `medium` | `hard` | `extra_hard` | `mixed` | `adaptive`) wins.
 * - Otherwise progressive default by set number: Part 1 = easy, Part 2 = medium, Part 3+ = hard.
 */
export function resolveTopicProgressiveDifficulty(
  partNumber: number,
  difficultyOverride?: string | null
): "easy" | "medium" | "hard" | "extra_hard" | "mixed" | "adaptive" {
  const override = String(difficultyOverride || "").trim().toLowerCase();
  if (
    override === "easy" ||
    override === "medium" ||
    override === "hard" ||
    override === "extra_hard" ||
    override === "mixed" ||
    override === "adaptive"
  ) {
    return override;
  }
  if (partNumber <= 1) return "easy";
  if (partNumber === 2) return "medium";
  return "hard";
}

/**
 * Computes topic-named test title:
 * Part 1 -> `<Topic Title>`, Part 2+ -> `<Topic Title> — Part N`.
 */
export function formatTopicTestTitle(topicTitle: string, partNumber: number): string {
  const cleanTitle = String(topicTitle || "").trim() || "Topic Practice";
  const part = Math.max(1, Math.floor(Number(partNumber) || 1));
  return part <= 1 ? cleanTitle : `${cleanTitle} — Part ${part}`;
}

export function extractNumericTestIndex(nextTestNumber: number | string | undefined | null): number {
  if (typeof nextTestNumber === "number") {
    return Number.isFinite(nextTestNumber) && nextTestNumber > 0 ? Math.floor(nextTestNumber) : 0;
  }
  const str = String(nextTestNumber || "").trim();
  if (!str) return 0;
  const match = str.match(/(\d+)\s*$/);
  if (!match) return 0;
  const parsed = parseInt(match[1], 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
}

/**
 * Resolves effective difficulty for a given test number.
 * When `easyEveryNTests` is 2..10 and `nextTestNumber` is a positive multiple of it,
 * returns an `"easy"` booster test tagged `"easy_booster"`.
 */
export function resolveEffectiveDifficulty(
  baseDifficulty: string | undefined | null,
  easyEveryNTests: number | undefined | null,
  nextTestNumber: number | string | undefined | null,
  adaptiveFallback?: { avgScorePct: number | null; attemptCount: number }
): EffectiveDifficultyResult {
  const rawBase = String(baseDifficulty || "mixed").trim().toLowerCase();
  const cadence = Number(easyEveryNTests ?? 0);
  const testNum = extractNumericTestIndex(nextTestNumber);
  if (Number.isInteger(cadence) && cadence >= 2 && cadence <= 10 && testNum > 0 && testNum % cadence === 0) {
    return { difficulty: "easy", cycleTag: "easy_booster" };
  }
  if (rawBase === "adaptive") {
    const resolved = adaptiveFallback
      ? resolveAdaptiveDifficulty(adaptiveFallback.avgScorePct, adaptiveFallback.attemptCount)
      : "mixed";
    return { difficulty: resolved, cycleTag: "adaptive" };
  }
  const normalizedBase = normalizeDifficultyOption(baseDifficulty ?? undefined);
  return { difficulty: normalizedBase, cycleTag: "base" };
}

/**
 * Normalizes a question stem for deterministic cross-bank deduplication.
 * Strips whitespace, punctuation noise, and leading question numbers (e.g. "Q1.", "12)").
 */
export function normalizeQuestionText(text: string): string {
  return normalizeForDedupe(text);
}

/**
 * Computes a SHA-256 hex digest of the normalized question stem.
 */
export async function hashQuestionText(text: string): Promise<string> {
  const normalized = normalizeQuestionText(text);
  const bytes = new TextEncoder().encode(normalized);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Filters out candidate questions that match existing normalized stems or hashes.
 */
export async function filterDuplicateQuestions(
  candidates: GeneratedQuestionItem[],
  existingNormalizedOrHashes: Set<string>,
  existingHashes?: Set<string>
): Promise<{ unique: GeneratedQuestionItem[]; skippedCount: number }> {
  const unique: GeneratedQuestionItem[] = [];
  let skippedCount = 0;
  const seenLocal = new Set<string>();
  const hashSet = existingHashes || existingNormalizedOrHashes;

  for (const item of candidates) {
    const norm = normalizeQuestionText(item.questionText);
    if (!norm) {
      skippedCount++;
      continue;
    }
    const hash = await hashQuestionText(item.questionText);
    if (
      existingNormalizedOrHashes.has(norm) ||
      hashSet.has(hash) ||
      seenLocal.has(hash)
    ) {
      skippedCount++;
      continue;
    }
    seenLocal.add(hash);
    unique.push(item);
  }
  return { unique, skippedCount };
}

/**
 * Increments a trailing numeric suffix in a test label (e.g. "Test 1" -> "Test 2").
 */
export function incrementTestNumber(current: string): string {
  const str = String(current || "Test 1").trim();
  const match = str.match(/(\d+)$/);
  if (match) {
    const num = parseInt(match[1], 10);
    const prefix = str.substring(0, match.index);
    return `${prefix}${num + 1}`;
  }
  return `${str} 2`;
}

/**
 * Returns the current date (YYYY-MM-DD) and time (HH:mm) in IST (Asia/Kolkata).
 */
export function getIstTimeAndDate(): { todayDate: string; currentTime: string } {
  const now = new Date();
  const dateFormatter = new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Kolkata" });
  const todayDate = dateFormatter.format(now);

  const timeFormatter = new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Kolkata",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
  const currentTime = timeFormatter.format(now);
  return { todayDate, currentTime };
}

/**
 * Tolerant JSON parser and validator for MCQ payloads:
 * 1. Strips markdown code fences (```json ... ``` or ``` ... ```)
 * 2. Extracts outermost JSON array [...] or object { questions: [...] }
 * 3. Normalizes answers and verifies 4 distinct options and unique stems
 */
export function parseAndValidateQuestions(rawText: string): GeneratedQuestionItem[] {
  if (!rawText || !rawText.trim()) {
    throw new Error("Empty questions payload");
  }

  let text = rawText.trim();

  const fenceMatch = text.match(/```(?:json)?\s*([\s\S]*?)\s*```/);
  if (fenceMatch) {
    text = fenceMatch[1].trim();
  }

  let parsed: any = null;
  try {
    parsed = JSON.parse(text);
  } catch {
    const firstBracket = text.indexOf("[");
    const lastBracket = text.lastIndexOf("]");
    if (firstBracket !== -1 && lastBracket > firstBracket) {
      try {
        parsed = JSON.parse(text.substring(firstBracket, lastBracket + 1));
      } catch {
        // Fall through
      }
    }

    if (!parsed) {
      const firstBrace = text.indexOf("{");
      const lastBrace = text.lastIndexOf("}");
      if (firstBrace !== -1 && lastBrace > firstBrace) {
        try {
          parsed = JSON.parse(text.substring(firstBrace, lastBrace + 1));
        } catch {
          // Fall through
        }
      }
    }
  }

  if (!parsed) {
    throw new Error("Failed to extract valid JSON from questions payload");
  }

  const list: any[] = Array.isArray(parsed)
    ? parsed
    : Array.isArray(parsed.questions)
    ? parsed.questions
    : Array.isArray(parsed.data)
    ? parsed.data
    : [];

  if (!Array.isArray(list) || list.length === 0) {
    throw new Error("Questions payload did not contain an array of questions");
  }

  const validQuestions: GeneratedQuestionItem[] = [];
  const validAnswers = new Set(["A", "B", "C", "D"]);

  const field = (value: unknown): string => {
    if (value === undefined || value === null) return "";
    if (typeof value !== "string") throw new Error("Question text and options must be strings");
    return value.trim();
  };
  const seen = new Set<string>();
  for (const q of list) {
    if (!q || typeof q !== "object") throw new Error("Invalid question object");

    const questionText = field(q.questionText || q.question_text || q.question || "");
    const optionA = field(q.optionA || q.option_a || q.a || q.options?.A || q.options?.[0] || "");
    const optionB = field(q.optionB || q.option_b || q.b || q.options?.B || q.options?.[1] || "");
    const optionC = field(q.optionC || q.option_c || q.c || q.options?.C || q.options?.[2] || "");
    const optionD = field(q.optionD || q.option_d || q.d || q.options?.D || q.options?.[3] || "");

    let correctAnswer = String(q.correctAnswer || q.answer || q.correct_answer || "").trim().toUpperCase();

    if (!validAnswers.has(correctAnswer)) {
      if (correctAnswer === "1" || correctAnswer === optionA.toUpperCase()) correctAnswer = "A";
      else if (correctAnswer === "2" || correctAnswer === optionB.toUpperCase()) correctAnswer = "B";
      else if (correctAnswer === "3" || correctAnswer === optionC.toUpperCase()) correctAnswer = "C";
      else if (correctAnswer === "4" || correctAnswer === optionD.toUpperCase()) correctAnswer = "D";
      else throw new Error("Invalid correct answer; expected A, B, C or D");
    }

    const explanation = String(q.explanation || "").trim();

    if (!questionText || !optionA || !optionB || !optionC || !optionD) {
      throw new Error("Missing question text or option");
    }

    const uniqueOptions = new Set([
      optionA.toLowerCase(),
      optionB.toLowerCase(),
      optionC.toLowerCase(),
      optionD.toLowerCase(),
    ]);
    if (uniqueOptions.size < 4) {
      throw new Error("Question options must be distinct");
    }

    const questionTextHi = field(q.questionTextHi || q.question_text_hi || "");
    const optionAHi = field(q.optionAHi || q.option_a_hi || "");
    const optionBHi = field(q.optionBHi || q.option_b_hi || "");
    const optionCHi = field(q.optionCHi || q.option_c_hi || "");
    const optionDHi = field(q.optionDHi || q.option_d_hi || "");
    const explanationHi = field(q.explanationHi || q.explanation_hi || "");
    const topic = typeof q.topic === "string" ? q.topic.trim() : "";
    const sectionId = typeof q.sectionId === "string" ? q.sectionId.trim() : typeof q.section_id === "string" ? q.section_id.trim() : "";
    const sectionName = typeof q.sectionName === "string" ? q.sectionName.trim() : typeof q.section_name === "string" ? q.section_name.trim() : typeof q.section === "string" ? q.section.trim() : "";

    const normalized = questionText.toLowerCase().replace(/\s+/g, " ");
    if (seen.has(normalized)) throw new Error("Duplicate question in payload");
    seen.add(normalized);
    validQuestions.push({
      questionText,
      optionA,
      optionB,
      optionC,
      optionD,
      correctAnswer,
      explanation: explanation || `Option ${correctAnswer} is the correct answer.`,
      ...(topic ? { topic } : {}),
      ...(sectionId ? { sectionId } : {}),
      ...(sectionName ? { sectionName } : {}),
      ...(questionTextHi ? { questionTextHi } : {}),
      ...(optionAHi ? { optionAHi } : {}),
      ...(optionBHi ? { optionBHi } : {}),
      ...(optionCHi ? { optionCHi } : {}),
      ...(optionDHi ? { optionDHi } : {}),
      ...(explanationHi ? { explanationHi } : {}),
    });
  }

  return validQuestions;
}

/** Parses fractional or decimal negative marking strings (e.g., "1/3", "0.25", "0"). */
export function parseNegativeMarking(raw: string): { text: string; value: number } | null {
  const trimmed = (raw ?? "").toString().trim();
  if (!trimmed || trimmed.includes(" ")) return null;
  if (trimmed === "0" || trimmed === "0.0" || trimmed === "0.00") {
    return { text: trimmed, value: 0 };
  }
  if (trimmed.includes("/")) {
    const parts = trimmed.split("/");
    if (parts.length !== 2) return null;
    if (!/^\d+$/.test(parts[0]) || !/^\d+$/.test(parts[1])) return null;
    const a = parseInt(parts[0], 10);
    const b = parseInt(parts[1], 10);
    if (isNaN(a) || isNaN(b)) return null;
    if (a < 1 || b < 1 || a > b || b > 100) return null;
    return { text: trimmed, value: a / b };
  }
  if (!/^\d+(\.\d+)?$/.test(trimmed)) return null;
  const num = Number(trimmed);
  if (isNaN(num) || num < 0 || num > 1) return null;
  return { text: trimmed, value: num };
}

export interface DiscoveredTopicBlueprint {
  title: string;
  unitName: string;
  weight: number;
}

export interface DiscoveredSubExamBlueprint {
  examName: string;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  syllabusOutline: string;
  topics: DiscoveredTopicBlueprint[];
}

export interface DiscoveredExamBlueprint {
  examName: string;
  category: string;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  aiLanguage: "bilingual";
  customPrompt: "";
  cutoffs: Record<string, number>;
  syllabusOutline: string;
  subExams: DiscoveredSubExamBlueprint[];
  topics: DiscoveredTopicBlueprint[];
}

function normalizeCutoffsObject(raw: any): Record<string, number> {
  const defaults: Record<string, number> = {
    General: 65,
    EWS: 60,
    "OBC (NCL)": 60,
    "MBC (NCL)": 58,
    SC: 52,
    ST: 48,
    PwD: 45,
  };
  const normalized = normalizeFlexibleCutoffs(raw);
  if (!normalized || Object.keys(normalized).length === 0) return defaults;
  return { ...defaults, ...normalized };
}

/** Normalizes and deduplicates an array of topic descriptors. */
export function normalizeDiscoveredTopics(rawTopics: unknown, maxCount: number = 24): DiscoveredTopicBlueprint[] {
  if (!Array.isArray(rawTopics)) return [];
  const seen = new Set<string>();
  const out: DiscoveredTopicBlueprint[] = [];
  for (const item of rawTopics) {
    if (!item) continue;
    const title = typeof item === "string"
      ? item.trim()
      : String((item as any).title || (item as any).name || (item as any).topic || "").trim();
    if (!title) continue;
    const key = title.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    const unitName = typeof item === "object"
      ? String((item as any).unitName || (item as any).unit_name || (item as any).unit || "").trim().slice(0, 120)
      : "";
    const rawWeight = typeof item === "object" ? Number((item as any).weight ?? (item as any).syllabusWeight ?? 0) : 0;
    const weight = Number.isFinite(rawWeight) && rawWeight >= 0 ? Math.min(100, Math.round(rawWeight)) : 0;
    out.push({
      title: title.slice(0, 160),
      unitName,
      weight,
    });
    if (out.length >= maxCount) break;
  }
  return out;
}

export const EXAM_MIN_QUESTIONS = 1;
export const EXAM_MAX_QUESTIONS = 500;
export const EXAM_MIN_MINUTES = 1;
export const EXAM_MAX_MINUTES = 600;

/**
 * Parses an exam/blueprint question count strictly:
 * - When absent (undefined, null, or blank string), returns the provided fallback.
 * - When explicitly provided, must be a finite integer in [EXAM_MIN_QUESTIONS, EXAM_MAX_QUESTIONS].
 *   Never coerces invalid, fractional, negative, zero, or >500 values into a fallback.
 */
export function parseExplicitQuestionCount(raw: unknown, fallback: number): number | null {
  if (raw === undefined || raw === null) return fallback;
  if (typeof raw === "boolean" || typeof raw === "object") return null;
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (trimmed === "") return fallback;
    if (!/^\d+$/.test(trimmed)) return null;
    const n = Number(trimmed);
    return Number.isSafeInteger(n) && n >= EXAM_MIN_QUESTIONS && n <= EXAM_MAX_QUESTIONS ? n : null;
  }
  if (typeof raw === "number") {
    return Number.isInteger(raw) && raw >= EXAM_MIN_QUESTIONS && raw <= EXAM_MAX_QUESTIONS ? raw : null;
  }
  return null;
}

function clampMinutes(raw: unknown, fallback: number = 120): number {
  const n = Math.round(Number(raw));
  return Number.isFinite(n) && n >= EXAM_MIN_MINUTES && n <= EXAM_MAX_MINUTES ? n : fallback;
}

function safeNegText(raw: unknown, fallback: string = "1/3"): string {
  const str = String(raw ?? fallback).trim();
  return parseNegativeMarking(str) ? str : fallback;
}

/** Normalizes an exam blueprint payload for manual/structured exam import. */
export function normalizeExamBlueprint(raw: any): DiscoveredExamBlueprint | null {
  if (!raw || typeof raw !== "object") return null;
  const examName = String(raw.examName || raw.exam_name || raw.name || "").trim().slice(0, 140);
  if (!examName) return null;
  const category = String(raw.category || "Competitive").trim().slice(0, 80) || "Competitive";
  const timeLimitMinutes = clampMinutes(raw.timeLimitMinutes ?? raw.time_limit_minutes, 120);
  const questionCount = parseExplicitQuestionCount(raw.questionCount ?? raw.question_count, 100);
  if (questionCount === null) return null;
  const negativeMarkingText = safeNegText(raw.negativeMarkingText ?? raw.negative_marking_text, "1/3");
  const syllabusOutline = String(raw.syllabusOutline ?? raw.syllabus_outline ?? "").trim().slice(0, 4000);
  const topics = normalizeDiscoveredTopics(raw.topics, 24);
  const subExamsRaw = Array.isArray(raw.subExams) ? raw.subExams : Array.isArray(raw.sub_exams) ? raw.sub_exams : [];
  const subExams: DiscoveredSubExamBlueprint[] = [];
  const seenSub = new Set<string>();
  for (const s of subExamsRaw) {
    if (!s || typeof s !== "object") continue;
    const subName = String(s.examName || s.exam_name || s.name || "").trim().slice(0, 140);
    if (!subName || seenSub.has(subName.toLowerCase())) continue;
    seenSub.add(subName.toLowerCase());
    const subQuestionCount = parseExplicitQuestionCount(s.questionCount ?? s.question_count, questionCount);
    if (subQuestionCount === null) return null;
    subExams.push({
      examName: subName,
      timeLimitMinutes: clampMinutes(s.timeLimitMinutes ?? s.time_limit_minutes, timeLimitMinutes),
      questionCount: subQuestionCount,
      negativeMarkingText: safeNegText(s.negativeMarkingText ?? s.negative_marking_text, negativeMarkingText),
      syllabusOutline: String(s.syllabusOutline ?? s.syllabus_outline ?? "").trim().slice(0, 4000),
      topics: normalizeDiscoveredTopics(s.topics, 20),
    });
    if (subExams.length >= 8) break;
  }
  return {
    examName,
    category,
    timeLimitMinutes,
    questionCount,
    negativeMarkingText,
    aiLanguage: "bilingual",
    customPrompt: "",
    cutoffs: normalizeCutoffsObject(raw.cutoffs),
    syllabusOutline,
    subExams,
    topics,
  };
}

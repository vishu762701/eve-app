// ============================================================================
// Gemini AI Question Generation Engine (Self-Healing & Tolerant)
// ============================================================================

import { Env } from "../types";
import {
  AiThinkingLevel,
  DEFAULT_AI_TIMEOUT_MS,
  DEFAULT_GEMINI_MODEL,
  isMinimalThinkingUnsupportedModel,
  MAX_AI_TIMEOUT_MS,
  MIN_AI_TIMEOUT_MS,
  normalizeAiThinkingLevel,
} from "../util/appConfig";
import { trackGeminiCall } from "../util/usageTracker";
import { normalizeForDedupe, QuestionDepthLevel } from "./dedupe";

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
}

export interface PromptGenerationOptions {
  language?: string;
  difficulty?: string;
  preferredModel?: string;
  thinkingLevel?: AiThinkingLevel | string;
  timeoutMs?: number;
  excludedNormalizedTexts?: Iterable<string>;
  existingStems?: string[];
  existingConcepts?: string[];
  topicFocus?: { title: string; unitName?: string };
  allowPartial?: boolean;
  skippedModels?: Set<string>;
  onModelUsed?: (model: string) => void;
}

export interface EffectiveDifficultyResult {
  difficulty: "easy" | "medium" | "hard" | "mixed";
  cycleTag: "easy_booster" | "base" | "adaptive";
}

/**
 * Resolves concrete AI difficulty from recent student average score percentage.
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
 * - Explicit `difficultyOverride` (`easy` | `medium` | `hard` | `mixed` | `adaptive`) wins.
 * - Otherwise progressive default by set number: Part 1 = easy, Part 2 = medium, Part 3+ = hard.
 */
export function resolveTopicProgressiveDifficulty(
  partNumber: number,
  difficultyOverride?: string | null
): "easy" | "medium" | "hard" | "mixed" | "adaptive" {
  const override = String(difficultyOverride || "").trim().toLowerCase();
  if (
    override === "easy" ||
    override === "medium" ||
    override === "hard" ||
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
 * Resolves effective AI generation difficulty for a given test number.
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

export async function hashQuestionText(text: string): Promise<string> {
  const normalized = normalizeQuestionText(text);
  const bytes = new TextEncoder().encode(normalized);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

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

export function getIstTimeAndDate(): { todayDate: string; currentTime: string } {
  const now = new Date();
  const dateFormatter = new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Kolkata" }); // YYYY-MM-DD
  const todayDate = dateFormatter.format(now);

  const timeFormatter = new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Kolkata",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
  const currentTime = timeFormatter.format(now); // "HH:mm"
  return { todayDate, currentTime };
}

export function redactSecrets(text: string, keysToRedact: string[] = []): string {
  if (!text) return "";
  let result = text.replace(/AIza[0-9A-Za-z_-]{20,}/g, "[REDACTED_KEY]");
  for (const k of keysToRedact) {
    if (k && k.length > 5) {
      result = result.split(k).join("[REDACTED_KEY]");
    }
  }
  return result;
}

export interface ParsedGeminiErrorBody {
  code?: number;
  message?: string;
  status?: string;
}

export function parseGeminiErrorBody(rawText: string): ParsedGeminiErrorBody {
  try {
    const data = JSON.parse(rawText);
    if (data && typeof data === "object") {
      if (data.error && typeof data.error === "object") {
        return {
          code: typeof data.error.code === "number" ? data.error.code : undefined,
          message: typeof data.error.message === "string" ? data.error.message : undefined,
          status: typeof data.error.status === "string" ? data.error.status : undefined,
        };
      }
    }
  } catch {
    // Non-JSON error payload
  }
  return {};
}

function normalizeLanguageOption(language?: string): "english" | "hindi" | "bilingual" {
  const value = String(language || "bilingual").trim().toLowerCase();
  if (value === "english" || value === "hindi" || value === "bilingual") return value;
  return "bilingual";
}

function normalizeDifficultyOption(difficulty?: string): "easy" | "medium" | "hard" | "mixed" {
  const value = String(difficulty || "mixed").trim().toLowerCase();
  if (value === "easy" || value === "medium" || value === "hard" || value === "mixed") return value;
  return "mixed";
}

export function buildPrompt(
  examName: string,
  syllabusText: string,
  questionCount: number,
  customPromptNotes: string,
  options: PromptGenerationOptions = {}
): string {
  const language = normalizeLanguageOption(options.language);
  const difficulty = normalizeDifficultyOption(options.difficulty);

  let languageInstruction =
    "Medium: English only. Write questionText, options A/B/C/D, and explanation in clear competitive-exam English.";
  let schemaHint = `[
  {
    "questionText": "...",
    "optionA": "...",
    "optionB": "...",
    "optionC": "...",
    "optionD": "...",
    "correctAnswer": "A",
    "explanation": "..."
  }
]`;
  if (language === "hindi") {
    languageInstruction =
      "Medium: Hindi (Devanagari script / हिंदी) only. Write questionText, options A/B/C/D, and explanation in natural competitive-exam Hindi while keeping JSON property keys in English and correctAnswer as A/B/C/D.";
  } else if (language === "bilingual") {
    languageInstruction =
      "Medium: Bilingual (English + Hindi). Provide clear English in questionText, optionA..optionD, explanation AND accurate Devanagari Hindi translations in questionTextHi, optionAHi, optionBHi, optionCHi, optionDHi, explanationHi.";
    schemaHint = `[
  {
    "questionText": "...",
    "optionA": "...",
    "optionB": "...",
    "optionC": "...",
    "optionD": "...",
    "correctAnswer": "A",
    "explanation": "...",
    "questionTextHi": "...",
    "optionAHi": "...",
    "optionBHi": "...",
    "optionCHi": "...",
    "optionDHi": "...",
    "explanationHi": "..."
  }
]`;
  }

  let difficultyInstruction =
    "Target Difficulty: MIXED (approx 30% Easy, 50% Medium, 20% Hard).";
  if (difficulty === "easy") {
    difficultyInstruction =
      "Target Difficulty: EASY (foundational concepts, direct recall, single-step reasoning).";
  } else if (difficulty === "medium") {
    difficultyInstruction =
      "Target Difficulty: MEDIUM (standard multi-step competitive exam application level).";
  } else if (difficulty === "hard") {
    difficultyInstruction =
      "Target Difficulty: HARD (analytical, multi-concept, statement/assertion-reason level).";
  }

  const topicDirective = options.topicFocus?.title
    ? `\nTopic Scope (STRICT): Focus 100% of questions tightly on the syllabus topic "${options.topicFocus.title}"${
        options.topicFocus.unitName ? ` (Unit: ${options.topicFocus.unitName})` : ""
      }. Set "topic" on every question to "${options.topicFocus.title}".`
    : "";

  const stemsList = (options.existingStems || [])
    .map((s) => String(s || "").trim().slice(0, 140))
    .filter(Boolean)
    .slice(0, 25);
  const conceptsList = (options.existingConcepts || [])
    .map((c) => String(c || "").trim().slice(0, 60))
    .filter(Boolean)
    .slice(0, 25);

  const antiRepetitionDirective = `
Anti-Repetition & Deep Thinking Directive (Mandatory):
- NEVER repeat any prior question verbatim or near-verbatim (avoid rewording the same stem with identical answer pattern).
- You may re-test ~15–20% high-yield concepts ONLY through genuinely twisted/deep analytical angles (assertion-reason, multi-statement I/II/III, reverse exception logic, chronological/application scenarios).${
    stemsList.length > 0
      ? `\n- Avoid repeating or closely paraphrasing these prior stems:\n${stemsList.map((s, idx) => `  ${idx + 1}. ${s}`).join("\n")}`
      : ""
  }${
    conceptsList.length > 0
      ? `\n- Previously tested concept keys (use fresh angles only if re-testing): ${conceptsList.join(", ")}`
      : ""
  }`;

  return `You are a Senior Paper-Setter & Subject-Matter Expert for ${examName}, a high-stakes Indian competitive/entrance examination (UPSC/SSC/State PSC/Banking/Railway standard).
Generate exactly ${questionCount} original, non-trivial, factually verified multiple-choice questions strictly aligned with this exam pattern and syllabus:
Syllabus & Blueprint: ${syllabusText || "General competitive exam topics including General Awareness, Logical Reasoning, Quantitative Aptitude, and English Comprehension."}
${languageInstruction}
${difficultyInstruction}${topicDirective}
Admin Instructions & Focus Areas: ${customPromptNotes || "Maintain authentic Indian competitive exam rigor, negative-marking trap plausibility, and balanced topic spread."}
${antiRepetitionDirective}

Paper-Setter Rubric (Mandatory):
1. Question Quality: Match official ${examName} exam patterns (concept application, multi-statement I/II/III where suited, chronological/matching or numerical elimination—avoid trivial copybook definitions).
2. Self-Verification Before Output: Solve every numerical/reasoning problem step-by-step and cross-check dates, Articles, Amendments, formulas, and units before assigning correctAnswer ("A" | "B" | "C" | "D"). Ensure ONLY ONE option is unambiguously correct.
3. Distractor Design: Provide 4 distinct, mutually exclusive, plausible options (A, B, C, D) modeled on realistic student misconceptions. Never use "All of the above" / "None of the above" unless strictly required by an assertion pattern, and never duplicate option text.
4. Pedagogical Explanation: Write a crisp 3–4 sentence solution explaining why the keyed option is right AND briefly eliminating the main trap distractors.
5. Output Contract: Return ONLY a valid JSON array matching the exact schema below (with no markdown fences, comments, or extra prose).

JSON Schema:
${schemaHint}`;
}

/**
 * Tolerant JSON parser for Gemini outputs:
 * 1. Strips markdown code fences (```json ... ``` or ``` ... ```)
 * 2. Extracts outermost JSON array [...] or object { questions: [...] }
 * 3. Ignores preamble or trailing text
 * 4. Normalizes answers and verifies 4 distinct options
 */
export function parseAndValidateQuestions(rawText: string): GeneratedQuestionItem[] {
  if (!rawText || !rawText.trim()) {
    throw new Error("Empty text from AI provider");
  }

  let text = rawText.trim();

  // Strip code fences if present
  const fenceMatch = text.match(/```(?:json)?\s*([\s\S]*?)\s*```/);
  if (fenceMatch) {
    text = fenceMatch[1].trim();
  }

  let parsed: any = null;
  try {
    parsed = JSON.parse(text);
  } catch {
    // Extract outermost JSON array [...]
    const firstBracket = text.indexOf("[");
    const lastBracket = text.lastIndexOf("]");
    if (firstBracket !== -1 && lastBracket > firstBracket) {
      try {
        parsed = JSON.parse(text.substring(firstBracket, lastBracket + 1));
      } catch {
        // Fall through
      }
    }

    // Extract outermost JSON object {...} (e.g. { questions: [...] })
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
    throw new Error("Failed to extract valid JSON from Gemini output");
  }

  const list: any[] = Array.isArray(parsed)
    ? parsed
    : Array.isArray(parsed.questions)
    ? parsed.questions
    : Array.isArray(parsed.data)
    ? parsed.data
    : [];

  if (!Array.isArray(list) || list.length === 0) {
    throw new Error("Gemini response did not contain an array of questions");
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

    const normalized = questionText.toLowerCase().replace(/\s+/g, " ");
    if (seen.has(normalized)) throw new Error("Duplicate question in AI response");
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

export enum GeminiErrorCode {
  CONFIGURATION_MISSING = "CONFIGURATION_MISSING",
  AUTH_ACCOUNT_INVALID = "AUTH_ACCOUNT_INVALID",
  AUTH_INVALID = "AUTH_INVALID",
  PERMISSION_DENIED = "PERMISSION_DENIED",
  FAILED_PRECONDITION = "FAILED_PRECONDITION",
  QUOTA_EXCEEDED = "QUOTA_EXCEEDED",
  RATE_LIMITED = "RATE_LIMITED",
  MODEL_NOT_FOUND = "MODEL_NOT_FOUND",
  TEMPORARY_PROVIDER_ERROR = "TEMPORARY_PROVIDER_ERROR",
  NETWORK_ERROR = "NETWORK_ERROR",
  INVALID_GEMINI_RESPONSE = "INVALID_GEMINI_RESPONSE",
  INVALID_GENERATED_QUESTIONS = "INVALID_GENERATED_QUESTIONS",
  SAFETY_BLOCKED = "SAFETY_BLOCKED",
  TRUNCATED_OUTPUT = "TRUNCATED_OUTPUT",
}

export class GeminiProviderError extends Error {
  code: GeminiErrorCode;
  httpStatus: number;
  userFacingMessage: string;
  isCredentialFailure: boolean;
  isPreconditionFailure: boolean;
  isTransient: boolean;
  providerStatus?: string;
  providerMessage?: string;
  correlationId?: string;
  model?: string;
  attempt?: number;
  collectedCount?: number;
  targetCount?: number;

  constructor(
    code: GeminiErrorCode,
    httpStatus: number,
    userFacingMessage: string,
    options?: {
      providerStatus?: string;
      providerMessage?: string;
      correlationId?: string;
      model?: string;
      attempt?: number;
      collectedCount?: number;
      targetCount?: number;
      isCredentialFailure?: boolean;
      isPreconditionFailure?: boolean;
      isTransient?: boolean;
    }
  ) {
    super(userFacingMessage);
    this.name = "GeminiProviderError";
    this.code = code;
    this.httpStatus = httpStatus;
    this.userFacingMessage = userFacingMessage;
    this.providerStatus = options?.providerStatus;
    this.providerMessage = options?.providerMessage;
    this.correlationId = options?.correlationId;
    this.model = options?.model;
    this.attempt = options?.attempt;
    this.collectedCount = options?.collectedCount;
    this.targetCount = options?.targetCount;
    this.isCredentialFailure =
      options?.isCredentialFailure ??
      (code === GeminiErrorCode.AUTH_ACCOUNT_INVALID ||
        code === GeminiErrorCode.AUTH_INVALID ||
        code === GeminiErrorCode.PERMISSION_DENIED);
    this.isPreconditionFailure =
      options?.isPreconditionFailure ?? (code === GeminiErrorCode.FAILED_PRECONDITION);
    this.isTransient =
      options?.isTransient ??
      (code === GeminiErrorCode.RATE_LIMITED ||
        code === GeminiErrorCode.TEMPORARY_PROVIDER_ERROR ||
        code === GeminiErrorCode.NETWORK_ERROR ||
        httpStatus === 429 ||
        (httpStatus >= 500 && httpStatus <= 599));
  }
}

export function getGeminiApiKeys(env: Env): string[] {
  const keys: string[] = [];
  if (env.GEMINI_API_KEY) keys.push(env.GEMINI_API_KEY.trim());
  if (env.GEMINI_API_KEY_1) keys.push(env.GEMINI_API_KEY_1.trim());
  if (env.GEMINI_API_KEY_2) keys.push(env.GEMINI_API_KEY_2.trim());
  if (env.GEMINI_API_KEY_3) keys.push(env.GEMINI_API_KEY_3.trim());
  if (env.GEMINI_API_KEY_4) keys.push(env.GEMINI_API_KEY_4.trim());
  if (env.GEMINI_API_KEYS) {
    const list = env.GEMINI_API_KEYS.split(/[,;\s]+/).map((k) => k.trim()).filter(Boolean);
    keys.push(...list);
  }
  return Array.from(new Set(keys.filter((k) => k.length > 0)));
}

/**
 * Resolves the candidate model fallback chain:
 * Primary: env.GEMINI_MODEL (default: gemini-3.8-flash)
 * Fallbacks: env.GEMINI_FALLBACK_MODELS (default: "gemini-3.6-flash,gemini-3.5-flash-lite")
 * Explicitly excludes 2.0 / 2.5 models as instructed.
 */
export function getModelChain(env: Env): string[] {
  const primary = (env.GEMINI_MODEL || DEFAULT_GEMINI_MODEL).trim();
  const fallbacksStr = env.GEMINI_FALLBACK_MODELS || "gemini-3.6-flash,gemini-3.5-flash-lite";
  const fallbacks = fallbacksStr.split(/[,;\s]+/).map((m) => m.trim()).filter(Boolean);

  const rawList = [primary, ...fallbacks];
  // Do NOT use 2.0/2.5 models
  const isExcluded = (m: string) => /gemini-2\.[05]/i.test(m);

  const filtered = rawList.filter((m) => m.length > 0 && !isExcluded(m));
  const unique = Array.from(new Set(filtered));

  return unique.length > 0 ? unique : [DEFAULT_GEMINI_MODEL];
}

export function resolveEffectiveThinkingLevel(
  model: string,
  requested?: string
): AiThinkingLevel {
  const normalized = normalizeAiThinkingLevel(requested);
  if (normalized === "minimal" && isMinimalThinkingUnsupportedModel(model)) {
    return "low";
  }
  return normalized;
}

export function buildGeminiThinkingConfig(
  model: string,
  thinkingLevel?: string
): { thinkingLevel: "MINIMAL" | "LOW" | "MEDIUM" | "HIGH" } {
  const resolved = resolveEffectiveThinkingLevel(model, thinkingLevel);
  return {
    thinkingLevel: resolved.toUpperCase() as "MINIMAL" | "LOW" | "MEDIUM" | "HIGH",
  };
}

/**
 * Classifies Gemini errors by provider status first, then HTTP status code.
 * Sanitizes and caps providerMessage to 300 characters, redacting any API keys.
 */
export function classifyGeminiError(
  status: number,
  errText: string,
  meta?: { correlationId?: string; model?: string; attempt?: number; keysToRedact?: string[] }
): GeminiProviderError {
  const parsed = parseGeminiErrorBody(errText);
  const rawMsg = parsed.message || errText || "";
  const sanitizedMsg = redactSecrets(rawMsg, meta?.keysToRedact).slice(0, 300);
  const providerStatus = (parsed.status || "").toUpperCase().trim();
  const lowerMsg = sanitizedMsg.toLowerCase();

  const baseOptions = {
    providerStatus: providerStatus || undefined,
    providerMessage: sanitizedMsg || undefined,
    correlationId: meta?.correlationId,
    model: meta?.model,
    attempt: meta?.attempt,
  };

  // 1. Classify by provider status first
  if (providerStatus === "FAILED_PRECONDITION") {
    let msg = "AI generation is unavailable due to account precondition requirements (e.g. region availability or billing).";
    if (lowerMsg.includes("location") || lowerMsg.includes("region") || lowerMsg.includes("country")) {
      msg = "AI generation is not supported in the current service region (FAILED_PRECONDITION).";
    } else if (lowerMsg.includes("billing")) {
      msg = "AI generation requires billing to be enabled on the Google Cloud project (FAILED_PRECONDITION).";
    }
    return new GeminiProviderError(
      GeminiErrorCode.FAILED_PRECONDITION,
      status || 400,
      msg,
      { ...baseOptions, isPreconditionFailure: true }
    );
  }

  if (providerStatus === "INVALID_ARGUMENT") {
    if (
      lowerMsg.includes("api_key_invalid") ||
      lowerMsg.includes("api key not valid") ||
      (lowerMsg.includes("invalid") && lowerMsg.includes("key"))
    ) {
      return new GeminiProviderError(
        GeminiErrorCode.AUTH_INVALID,
        status || 400,
        "AI generation is temporarily unavailable because the AI service credentials are inactive or invalid.",
        { ...baseOptions, isCredentialFailure: true }
      );
    }
    return new GeminiProviderError(
      GeminiErrorCode.INVALID_GEMINI_RESPONSE,
      status || 400,
      "AI generation request was invalid or rejected by provider.",
      baseOptions
    );
  }

  if (providerStatus === "UNAUTHENTICATED") {
    return new GeminiProviderError(
      GeminiErrorCode.AUTH_INVALID,
      status || 401,
      "AI generation is temporarily unavailable because the AI service credentials are inactive or invalid.",
      { ...baseOptions, isCredentialFailure: true }
    );
  }

  if (providerStatus === "PERMISSION_DENIED") {
    return new GeminiProviderError(
      GeminiErrorCode.PERMISSION_DENIED,
      status || 403,
      "AI generation is temporarily unavailable due to insufficient permissions on the AI service.",
      { ...baseOptions, isCredentialFailure: true }
    );
  }

  if (providerStatus === "RESOURCE_EXHAUSTED") {
    if (lowerMsg.includes("quota")) {
      return new GeminiProviderError(
        GeminiErrorCode.QUOTA_EXCEEDED,
        status || 429,
        "AI generation quota has been reached. Please try again later.",
        { ...baseOptions, isTransient: true }
      );
    }
    return new GeminiProviderError(
      GeminiErrorCode.RATE_LIMITED,
      status || 429,
      "AI generation is currently rate-limited. Please wait a moment and try again.",
      { ...baseOptions, isTransient: true }
    );
  }

  if (providerStatus === "NOT_FOUND") {
    return new GeminiProviderError(
      GeminiErrorCode.MODEL_NOT_FOUND,
      status || 404,
      "The configured AI generation model is currently unavailable.",
      baseOptions
    );
  }

  // 2. Classify by HTTP status code fallback
  if (status === 401) {
    if (
      lowerMsg.includes("account_state_invalid") ||
      lowerMsg.includes("deleted or disabled") ||
      lowerMsg.includes("service account")
    ) {
      return new GeminiProviderError(
        GeminiErrorCode.AUTH_ACCOUNT_INVALID,
        401,
        "AI generation is temporarily unavailable because the AI service credentials are inactive or invalid.",
        { ...baseOptions, isCredentialFailure: true }
      );
    }
    return new GeminiProviderError(
      GeminiErrorCode.AUTH_INVALID,
      401,
      "AI generation is temporarily unavailable because the AI service credentials are inactive or invalid.",
      { ...baseOptions, isCredentialFailure: true }
    );
  }

  if (status === 400) {
    if (
      lowerMsg.includes("api_key_invalid") ||
      lowerMsg.includes("api key not valid") ||
      (lowerMsg.includes("invalid") && lowerMsg.includes("key"))
    ) {
      return new GeminiProviderError(
        GeminiErrorCode.AUTH_INVALID,
        400,
        "AI generation is temporarily unavailable because the AI service credentials are inactive or invalid.",
        { ...baseOptions, isCredentialFailure: true }
      );
    }
    if (lowerMsg.includes("failed_precondition") || lowerMsg.includes("location") || lowerMsg.includes("billing")) {
      return new GeminiProviderError(
        GeminiErrorCode.FAILED_PRECONDITION,
        400,
        "AI generation is unavailable due to account precondition requirements (e.g. region availability or billing).",
        { ...baseOptions, isPreconditionFailure: true }
      );
    }
    return new GeminiProviderError(
      GeminiErrorCode.INVALID_GEMINI_RESPONSE,
      400,
      "AI generation request was invalid or rejected by provider.",
      baseOptions
    );
  }

  if (status === 403) {
    return new GeminiProviderError(
      GeminiErrorCode.PERMISSION_DENIED,
      403,
      "AI generation is temporarily unavailable due to insufficient permissions on the AI service.",
      { ...baseOptions, isCredentialFailure: true }
    );
  }

  if (status === 404) {
    return new GeminiProviderError(
      GeminiErrorCode.MODEL_NOT_FOUND,
      404,
      "The configured AI generation model is currently unavailable.",
      baseOptions
    );
  }

  if (status === 429) {
    if (lowerMsg.includes("resource_exhausted") || lowerMsg.includes("quota")) {
      return new GeminiProviderError(
        GeminiErrorCode.QUOTA_EXCEEDED,
        429,
        "AI generation quota has been reached. Please try again later.",
        { ...baseOptions, isTransient: true }
      );
    }
    return new GeminiProviderError(
      GeminiErrorCode.RATE_LIMITED,
      429,
      "AI generation is currently rate-limited. Please wait a moment and try again.",
      { ...baseOptions, isTransient: true }
    );
  }

  if (status >= 500 && status <= 599) {
    return new GeminiProviderError(
      GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
      status,
      "AI service is temporarily unavailable. Please try again shortly.",
      { ...baseOptions, isTransient: true }
    );
  }

  return new GeminiProviderError(
    GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
    status,
    "AI service is temporarily unavailable. Please try again shortly.",
    baseOptions
  );
}

function parseRetryAfterMs(headerVal: string | null): number {
  if (!headerVal) return 0;
  const numSec = parseFloat(headerVal);
  if (!isNaN(numSec) && numSec > 0) {
    return Math.min(10000, Math.round(numSec * 1000));
  }
  const dateMs = Date.parse(headerVal);
  if (!isNaN(dateMs)) {
    const diff = dateMs - Date.now();
    return diff > 0 ? Math.min(10000, diff) : 0;
  }
  return 0;
}

export const GENERATION_TIME_BUDGET_MS = 180_000;
export const FAST_FAILOVER_RETRY_DELAY_CAP_MS = 2_000;

export function computeChunkSize(targetCount: number): number {
  const count = Math.floor(Number(targetCount) || 0);
  if (count >= 50) return 25;
  if (count >= 25) return 15;
  return 10;
}

export function isTransientGenerationError(err: unknown): boolean {
  if (err instanceof GeminiProviderError) {
    switch (err.code) {
      case GeminiErrorCode.CONFIGURATION_MISSING:
      case GeminiErrorCode.AUTH_ACCOUNT_INVALID:
      case GeminiErrorCode.AUTH_INVALID:
      case GeminiErrorCode.PERMISSION_DENIED:
      case GeminiErrorCode.FAILED_PRECONDITION:
      case GeminiErrorCode.MODEL_NOT_FOUND:
      case GeminiErrorCode.SAFETY_BLOCKED:
        return false;
      case GeminiErrorCode.RATE_LIMITED:
      case GeminiErrorCode.QUOTA_EXCEEDED:
      case GeminiErrorCode.TEMPORARY_PROVIDER_ERROR:
      case GeminiErrorCode.NETWORK_ERROR:
      case GeminiErrorCode.INVALID_GEMINI_RESPONSE:
      case GeminiErrorCode.INVALID_GENERATED_QUESTIONS:
      case GeminiErrorCode.TRUNCATED_OUTPUT:
        return true;
      default:
        return Boolean(err.isTransient);
    }
  }
  const msg = String((err as any)?.message || "").toUpperCase();
  if (
    msg.includes("AUTH_INVALID") ||
    msg.includes("FAILED_PRECONDITION") ||
    msg.includes("CONFIGURATION_MISSING") ||
    msg.includes("MODEL_NOT_FOUND")
  ) {
    return false;
  }
  return true;
}

export function formatGenerationErrorDetail(err: unknown, keysToRedact: string[] = []): string {
  const isGemErr = err instanceof GeminiProviderError;
  const code = isGemErr
    ? err.code
    : (err as any)?.name === "GenerationBusyError"
    ? "BUSY"
    : "GENERATION_FAILED";
  const httpStatus = isGemErr && typeof err.httpStatus === "number" && err.httpStatus > 0 ? err.httpStatus : undefined;
  const model = isGemErr && err.model ? String(err.model).trim() : "";
  const hasProgress =
    isGemErr && typeof err.targetCount === "number" && err.targetCount > 0;
  const collectedCount = hasProgress && typeof err.collectedCount === "number" ? Math.max(0, err.collectedCount) : 0;

  const rawDetail = isGemErr
    ? err.providerMessage || err.userFacingMessage || err.message || ""
    : String((err as any)?.message || err || "");
  let cleanMsg = redactSecrets(rawDetail, keysToRedact)
    .replace(/Bearer\s+[A-Za-z0-9._-]+/gi, "Bearer [REDACTED]")
    .replace(/([?&]key=)[^&\s]+/gi, "$1[REDACTED]")
    .replace(/\s+/g, " ")
    .trim();
  if (cleanMsg.length > 180) {
    cleanMsg = `${cleanMsg.slice(0, 177)}...`;
  }

  const metaParts: string[] = [];
  if (httpStatus !== undefined) {
    metaParts.push(model ? `HTTP ${httpStatus} on ${model}` : `HTTP ${httpStatus}`);
  } else if (model) {
    metaParts.push(`on ${model}`);
  }
  if (hasProgress) {
    metaParts.push(`${collectedCount}/${err.targetCount} Qs`);
  }

  const metaStr = metaParts.join(", ");
  const suffix = cleanMsg
    ? metaStr
      ? `${metaStr}: ${cleanMsg}`
      : cleanMsg
    : metaStr;
  return suffix ? `${code} (${suffix})` : code;
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Self-healing AI question generation engine.
 * - Dynamic chunk sizing (10 / 15 / 25) with MAX_TOKENS/truncation halving
 * - Fast failover on 429 quota/rate limits, 5xx, and timeouts + per-run skippedModels cache
 * - Model fallback chain
 * - Tolerant parsing and retry without responseMimeType on 400/404
 * - Immediate stop on FAILED_PRECONDITION
 * - Max 180s overall budget
 * - Remainder requesting (up to 2 extra rounds) for target question count
 */
export async function generateQuestions(
  env: Env,
  examName: string,
  syllabus: string,
  targetCount: number,
  customPrompt: string,
  fetchFn: typeof fetch = fetch,
  options: PromptGenerationOptions = {}
): Promise<GeneratedQuestionItem[]> {
  if (!Number.isInteger(targetCount) || targetCount < 1 || targetCount > 200) {
    throw new Error("questionCount must be an integer between 1 and 200");
  }
  const candidateKeys = getGeminiApiKeys(env);
  if (candidateKeys.length === 0) {
    throw new GeminiProviderError(
      GeminiErrorCode.CONFIGURATION_MISSING,
      500,
      "AI generation is not configured correctly. Please contact the administrator.",
      { collectedCount: 0, targetCount }
    );
  }

  const baseChain = getModelChain(env);
  const preferred = options.preferredModel?.trim();
  const modelChain = preferred
    ? [preferred, ...baseChain.filter((m) => m !== preferred)]
    : baseChain;
  const chunkSize = computeChunkSize(targetCount);
  const skippedModels = options.skippedModels ?? new Set<string>();
  const collected: GeneratedQuestionItem[] = [];
  const seenTexts = new Set<string>(options.excludedNormalizedTexts || []);

  const startTime = Date.now();
  const TIME_BUDGET_MS = GENERATION_TIME_BUDGET_MS;
  const rawTimeout = Number(options.timeoutMs ?? DEFAULT_AI_TIMEOUT_MS);
  const perCallTimeoutMs =
    Number.isFinite(rawTimeout) && rawTimeout >= MIN_AI_TIMEOUT_MS && rawTimeout <= MAX_AI_TIMEOUT_MS
      ? Math.floor(rawTimeout)
      : DEFAULT_AI_TIMEOUT_MS;
  const correlationId = crypto.randomUUID();

  let keyIndex = 0;
  let extraRounds = 0;
  const MAX_EXTRA_ROUNDS = 2;

  while (collected.length < targetCount) {
    if (Date.now() - startTime >= TIME_BUDGET_MS) {
      throw new GeminiProviderError(
        GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
        504,
        "AI question generation timed out after 180 seconds. Please try again.",
        {
          correlationId,
          model: modelChain[0],
          collectedCount: collected.length,
          targetCount,
          providerMessage: "timed out after 180s budget",
          isTransient: true,
        }
      );
    }

    const neededCount = Math.min(chunkSize, targetCount - collected.length);
    if (neededCount <= 0) break;

    let chunkQuestions: GeneratedQuestionItem[] = [];
    let chunkSuccess = false;
    let lastError: GeminiProviderError | Error | null = null;

    modelLoop: for (let mIdx = 0; mIdx < modelChain.length; mIdx++) {
      const currentModel = modelChain[mIdx];
      if (skippedModels.has(currentModel)) {
        continue modelLoop;
      }
      let useResponseMimeType = true;
      let useThinkingConfig = true;
      let didRetryWithoutMimeType = false;
      let didRetryWithoutThinking = false;
      let currentChunkRequestCount = neededCount;

      attemptLoop: for (let attempt = 1; attempt <= 3; attempt++) {
        const remainingBudgetMs = TIME_BUDGET_MS - (Date.now() - startTime);
        if (remainingBudgetMs <= 0) {
          throw new GeminiProviderError(
            GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
            504,
            "AI question generation timed out after 180 seconds. Please try again.",
            {
              correlationId,
              model: currentModel,
              attempt,
              collectedCount: collected.length,
              targetCount,
              providerMessage: "timed out after 180s budget",
              isTransient: true,
            }
          );
        }

        const apiKey = candidateKeys[keyIndex % candidateKeys.length];
        const prompt = buildPrompt(examName, syllabus, currentChunkRequestCount, customPrompt, options);
        const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(currentModel)}:generateContent`;

        const body: any = {
          contents: [{ parts: [{ text: prompt }] }],
        };
        const genConfig: Record<string, any> = {};
        if (useResponseMimeType) {
          genConfig.responseMimeType = "application/json";
        }
        if (useThinkingConfig) {
          genConfig.thinkingConfig = buildGeminiThinkingConfig(currentModel, options.thinkingLevel);
        }
        if (Object.keys(genConfig).length > 0) {
          body.generationConfig = genConfig;
        }

        const callStartedAt = Date.now();
        try {
          const res = await fetchFn(endpoint, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-goog-api-key": apiKey,
            },
            body: JSON.stringify(body),
            signal: AbortSignal.timeout(Math.max(1, Math.min(perCallTimeoutMs, remainingBudgetMs))),
          });

          if (!res.ok) {
            if (env.DB) {
              await trackGeminiCall(env.DB, false).catch(() => {});
            }
            const errText = await res.text();
            const providerErr = classifyGeminiError(res.status, errText, {
              correlationId,
              model: currentModel,
              attempt,
              keysToRedact: candidateKeys,
            });
            providerErr.collectedCount = collected.length;
            providerErr.targetCount = targetCount;
            lastError = providerErr;

            console.warn(
              `[Gemini Diagnostics] Slot ${keyIndex % candidateKeys.length} HTTP ${res.status} [${providerErr.code}], model: ${currentModel}, attempt: ${attempt}, correlationId: ${correlationId}`
            );

            // 1. FAILED_PRECONDITION (region/billing): stop immediately, surface exact reason
            if (providerErr.isPreconditionFailure) {
              throw providerErr;
            }

            // 2. Credential error (401/403/invalid key): advance to next key slot
            if (providerErr.isCredentialFailure) {
              keyIndex++;
              if (candidateKeys.length > 1) {
                continue attemptLoop;
              } else {
                skippedModels.add(currentModel);
                break attemptLoop;
              }
            }

            // 3. 400 INVALID_ARGUMENT or 404: retry once without thinkingConfig, then without responseMimeType, then try next model
            if (res.status === 400 || res.status === 404) {
              if (res.status === 400 && useThinkingConfig && !didRetryWithoutThinking) {
                useThinkingConfig = false;
                didRetryWithoutThinking = true;
                continue attemptLoop;
              }
              if (useResponseMimeType && !didRetryWithoutMimeType) {
                useResponseMimeType = false;
                useThinkingConfig = false;
                didRetryWithoutMimeType = true;
                continue attemptLoop;
              }
              if (res.status === 404) {
                skippedModels.add(currentModel);
              }
              break attemptLoop;
            }

            // 4. 429 Rate limit / Daily quota: skip exhausted model immediately, or allow at most 1 short retry
            if (res.status === 429) {
              const isQuotaExhausted =
                providerErr.code === GeminiErrorCode.QUOTA_EXCEEDED ||
                providerErr.providerStatus === "RESOURCE_EXHAUSTED" ||
                /quota|daily|day|resource_exhausted/i.test(providerErr.providerMessage || "");
              if (isQuotaExhausted) {
                skippedModels.add(currentModel);
                break attemptLoop;
              }
              if (attempt < 2) {
                const retryAfterMs = parseRetryAfterMs(res.headers.get("Retry-After"));
                const jitterMs = 500 + Math.random() * 300;
                const waitMs = Math.min(
                  FAST_FAILOVER_RETRY_DELAY_CAP_MS,
                  Math.max(retryAfterMs, jitterMs),
                  Math.max(0, TIME_BUDGET_MS - (Date.now() - startTime))
                );
                if (waitMs > 0) await sleep(waitMs);
                continue attemptLoop;
              }
              skippedModels.add(currentModel);
              break attemptLoop;
            }

            // 5. Transient 5xx (503 overloaded, etc.): at most 1 short retry <= 2000ms then switch model immediately
            if (providerErr.isTransient && attempt < 2) {
              const retryAfterMs = parseRetryAfterMs(res.headers.get("Retry-After"));
              const jitterMs = 500 + Math.random() * 300;
              const waitMs = Math.min(
                FAST_FAILOVER_RETRY_DELAY_CAP_MS,
                Math.max(retryAfterMs, jitterMs),
                Math.max(0, TIME_BUDGET_MS - (Date.now() - startTime))
              );
              if (waitMs > 0) await sleep(waitMs);
              continue attemptLoop;
            }

            break attemptLoop;
          }

          const data = (await res.json()) as any;

          // Check for promptFeedback blockReason (e.g. SAFETY)
          if (data.promptFeedback?.blockReason) {
            const blockReason = data.promptFeedback.blockReason;
            throw new GeminiProviderError(
              GeminiErrorCode.SAFETY_BLOCKED,
              400,
              `The question generation was blocked by AI safety filters (${blockReason}). Please refine the syllabus or prompts.`,
              { correlationId, model: currentModel, collectedCount: collected.length, targetCount }
            );
          }

          const candidate = data.candidates?.[0];
          if (!candidate) {
            lastError = new GeminiProviderError(
              GeminiErrorCode.INVALID_GEMINI_RESPONSE,
              500,
              "AI service returned an empty candidate list.",
              { correlationId, model: currentModel, attempt, collectedCount: collected.length, targetCount, isTransient: true }
            );
            if (attempt < 2) continue attemptLoop;
            break attemptLoop;
          }

          // Handle candidate finishReason
          if (candidate.finishReason === "SAFETY") {
            throw new GeminiProviderError(
              GeminiErrorCode.SAFETY_BLOCKED,
              400,
              "The question generation was blocked by AI safety filters.",
              { correlationId, model: currentModel, collectedCount: collected.length, targetCount }
            );
          }

          if (candidate.finishReason === "MAX_TOKENS") {
            // Retry with a smaller chunk size if possible
            if (currentChunkRequestCount > 4 && attempt < 3) {
              currentChunkRequestCount = Math.max(3, Math.floor(currentChunkRequestCount / 2));
              continue attemptLoop;
            }
          }

          const rawText = candidate.content?.parts?.map((part: any) => part.text || "").join("");
          if (!rawText) {
            lastError = new GeminiProviderError(
              GeminiErrorCode.INVALID_GEMINI_RESPONSE,
              500,
              "AI service returned an empty response part.",
              { correlationId, model: currentModel, attempt, collectedCount: collected.length, targetCount, isTransient: true }
            );
            if (attempt < 2) continue attemptLoop;
            break attemptLoop;
          }

          let parsed: GeneratedQuestionItem[];
          try {
            parsed = parseAndValidateQuestions(rawText);
          } catch {
            lastError = new GeminiProviderError(
              GeminiErrorCode.INVALID_GENERATED_QUESTIONS,
              502,
              "AI returned invalid questions. Please retry.",
              {
                correlationId,
                model: currentModel,
                attempt,
                collectedCount: collected.length,
                targetCount,
                providerMessage: "malformed or truncated JSON response",
                isTransient: true,
              }
            );
            if (currentChunkRequestCount > 4 && attempt < 3) {
              currentChunkRequestCount = Math.max(3, Math.floor(currentChunkRequestCount / 2));
              continue attemptLoop;
            }
            break attemptLoop;
          }
          if (parsed.length === 0) {
            lastError = new GeminiProviderError(
              GeminiErrorCode.INVALID_GENERATED_QUESTIONS,
              500,
              "Failed to produce valid multiple-choice questions from AI output.",
              { correlationId, model: currentModel, attempt, collectedCount: collected.length, targetCount, isTransient: true }
            );
            if (attempt < 2) continue attemptLoop;
            break attemptLoop;
          }

          chunkQuestions = parsed;
          chunkSuccess = true;
          options.onModelUsed?.(currentModel);
          if (env.DB) {
            await trackGeminiCall(env.DB, true).catch(() => {});
          }
          break modelLoop;
        } catch (err: any) {
          if (env.DB) {
            await trackGeminiCall(env.DB, false).catch(() => {});
          }
          const callElapsedMs = Date.now() - callStartedAt;
          if (err instanceof GeminiProviderError) {
            err.collectedCount = err.collectedCount ?? collected.length;
            err.targetCount = err.targetCount ?? targetCount;
            lastError = err;
            if (err.isPreconditionFailure || err.code === GeminiErrorCode.SAFETY_BLOCKED) {
              throw err;
            }
          } else {
            const rawErrMsg = String(err?.message || "network error");
            const isTimeout =
              err?.name === "AbortError" ||
              err?.name === "TimeoutError" ||
              /timeout|timed out|aborted/i.test(rawErrMsg);
            lastError = new GeminiProviderError(
              GeminiErrorCode.NETWORK_ERROR,
              isTimeout ? 504 : 503,
              isTimeout
                ? "AI generation request timed out. Retrying with fallback model."
                : "Unable to connect to AI generation service. Please try again.",
              {
                providerMessage: redactSecrets(rawErrMsg, candidateKeys).slice(0, 180),
                correlationId,
                model: currentModel,
                attempt,
                collectedCount: collected.length,
                targetCount,
                isTransient: true,
              }
            );
          }

          // At most 1 short retry <= 2000ms on fast transient network/timeout errors, else switch model immediately
          if (attempt < 2 && callElapsedMs < 15_000) {
            const waitMs = Math.min(
              FAST_FAILOVER_RETRY_DELAY_CAP_MS,
              500 + Math.random() * 300,
              Math.max(0, TIME_BUDGET_MS - (Date.now() - startTime))
            );
            if (waitMs > 0) await sleep(waitMs);
            continue attemptLoop;
          }
          break attemptLoop;
        }
      }
    }

    if (!chunkSuccess) {
      if (lastError instanceof GeminiProviderError) {
        lastError.collectedCount = lastError.collectedCount ?? collected.length;
        lastError.targetCount = lastError.targetCount ?? targetCount;
        throw lastError;
      }
      throw (
        lastError ||
        new GeminiProviderError(
          GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
          500,
          "Failed to generate questions with all configured models and credentials.",
          { correlationId, collectedCount: collected.length, targetCount }
        )
      );
    }

    let addedFromChunk = 0;
    for (const q of chunkQuestions) {
      const norm = normalizeQuestionText(q.questionText);
      if (norm && !seenTexts.has(norm)) {
        seenTexts.add(norm);
        collected.push(q);
        addedFromChunk++;
        if (collected.length >= targetCount) break;
      }
    }

    // If chunk returned fewer valid questions than asked and we still haven't met target:
    // stop immediately on 0 progress; only burn extraRounds when a chunk yields < half of neededCount.
    if (collected.length < targetCount && addedFromChunk < neededCount) {
      if (addedFromChunk === 0) {
        break;
      }
      if (addedFromChunk < Math.ceil(neededCount / 2)) {
        if (extraRounds >= MAX_EXTRA_ROUNDS) {
          break;
        }
        extraRounds++;
      }
    }
  }

  if (collected.length !== targetCount && !(options.allowPartial && collected.length > 0)) {
    throw new GeminiProviderError(
      GeminiErrorCode.INVALID_GENERATED_QUESTIONS,
      500,
      `AI produced ${collected.length} of ${targetCount} required questions. No test was published.`,
      {
        correlationId,
        model: modelChain[0],
        collectedCount: collected.length,
        targetCount,
        isTransient: true,
      }
    );
  }

  return collected;
}

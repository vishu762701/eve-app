// ============================================================================
// Pack 5A Central Exact Rational Scoring Engine, OMR 5th-Option Engine,
// Section Validator & Extensible Keyed Cutoff Registry
// ============================================================================

export interface RationalFraction {
  num: number;
  den: number;
}

export interface CanonicalMarkingRules {
  totalMarks: number;
  questionCount: number;
  marksPerQuestionNum: number;
  marksPerQuestionDen: number;
  wrongPenaltyNum: number;
  wrongPenaltyDen: number;
  wrongPenaltyText: string;
  omrFifthOptionEnabled: boolean;
  explicitEPenaltyNum: number;
  explicitEPenaltyDen: number;
  explicitEPenaltyText: string;
  blankPenaltyNum: number;
  blankPenaltyDen: number;
  blankPenaltyText: string;
  disqualifyBlankPct: number;
  extraMinutesForE: number;
  officialName?: string;
  conductingBoard?: string;
  officialVerified?: boolean;
}

export interface ExamSectionRule {
  id: string;
  name: string;
  questionCount: number;
  marksPerQuestionNum?: number;
  marksPerQuestionDen?: number;
  timeLimitMinutes?: number;
}

export type AccessRule = "free" | "premium" | "first_n_free";
export type CutoffMode = "off" | "manual" | "auto";

export const STANDARD_CUTOFF_CATEGORIES = [
  "General",
  "EWS",
  "OBC (NCL)",
  "MBC (NCL)",
  "SC",
  "ST",
  "PwD",
] as const;

const CUTOFF_CANONICAL_LOOKUP: Record<string, string> = {
  general: "General",
  gen: "General",
  ur: "General",
  unreserved: "General",
  ews: "EWS",
  obc: "OBC (NCL)",
  "obc (ncl)": "OBC (NCL)",
  "obc-ncl": "OBC (NCL)",
  "obc ncl": "OBC (NCL)",
  mbc: "MBC (NCL)",
  "mbc (ncl)": "MBC (NCL)",
  "mbc-ncl": "MBC (NCL)",
  "mbc ncl": "MBC (NCL)",
  sc: "SC",
  st: "ST",
  pwd: "PwD",
  ph: "PwD",
  divyang: "PwD",
  tsp: "TSP",
  "non-tsp": "Non-TSP",
  "tsp / non-tsp": "TSP / Non-TSP",
  widow: "Widow",
  "ex-serviceman": "Ex-Serviceman",
  exserviceman: "Ex-Serviceman",
};

function gcdBig(a: bigint, b: bigint): bigint {
  let x = a < 0n ? -a : a;
  let y = b < 0n ? -b : b;
  while (y !== 0n) {
    const t = x % y;
    x = y;
    y = t;
  }
  return x === 0n ? 1n : x;
}

export function reduceRational(num: number, den: number): RationalFraction {
  if (!Number.isFinite(num) || !Number.isFinite(den) || den === 0) {
    return { num: 0, den: 1 };
  }
  if (num === 0) {
    return { num: 0, den: 1 };
  }
  // Convert finite decimals to exact integer ratio cleanly
  const scale = 1_000_000;
  let n = Number.isInteger(num) && Number.isInteger(den) ? BigInt(num) : BigInt(Math.round(num * scale));
  let d = Number.isInteger(num) && Number.isInteger(den) ? BigInt(den) : BigInt(Math.round(den * scale));
  if (d < 0n) {
    n = -n;
    d = -d;
  }
  const g = gcdBig(n, d);
  return {
    num: Number(n / g),
    den: Number(d / g),
  };
}

export function roundBigRationalTo2(num: bigint, den: bigint): number {
  if (den === 0n) return 0;
  let n = num;
  let d = den;
  if (d < 0n) {
    n = -n;
    d = -d;
  }
  const sign = n < 0n ? -1n : 1n;
  const absN = n < 0n ? -n : n;
  // Round half up on scaled cents (absN * 100 / d)
  const scaled = absN * 100n;
  const q = scaled / d;
  const r = scaled % d;
  const roundedCents = r * 2n >= d ? q + 1n : q;
  const signedCents = Number(sign * roundedCents);
  const val = signedCents / 100;
  return Object.is(val, -0) ? 0 : val;
}

export function roundRationalTo2(num: number, den: number): number {
  const red = reduceRational(num, den);
  return roundBigRationalTo2(BigInt(red.num), BigInt(red.den));
}

export function formatRationalLabel(num: number, den: number): string {
  const red = reduceRational(num, den);
  if (red.num === 0) return "0";
  if (red.den === 1) return String(red.num);
  return `${red.num}/${red.den}`;
}

/**
 * Parses a positive/non-negative fraction ("1/3", "4/3", "1/8") or decimal ("0.25", "1.3333", "0")
 * into an exact reduced RationalFraction. Rejects negative numbers or denominators <= 0.
 */
export function parseRationalInput(
  raw: unknown,
  opts?: { allowZero?: boolean; maxRatio?: number }
): (RationalFraction & { text: string; value: number }) | null {
  const allowZero = opts?.allowZero !== false;
  const maxRatio = opts?.maxRatio ?? 1000;
  if (raw === null || raw === undefined) return null;

  if (typeof raw === "number") {
    if (!Number.isFinite(raw) || raw < 0 || raw > maxRatio) return null;
    if (!allowZero && raw === 0) return null;
    const red = decimalToExactRational(String(raw));
    if (!red) return null;
    return {
      ...red,
      text: formatRationalLabel(red.num, red.den),
      value: red.num / red.den,
    };
  }

  const trimmed = String(raw).trim();
  if (!trimmed || trimmed.includes(" ")) return null;

  if (trimmed.includes("/")) {
    const parts = trimmed.split("/");
    if (parts.length !== 2) return null;
    if (!/^\d+$/.test(parts[0]) || !/^\d+$/.test(parts[1])) return null;
    const a = Number.parseInt(parts[0], 10);
    const b = Number.parseInt(parts[1], 10);
    if (!Number.isSafeInteger(a) || !Number.isSafeInteger(b) || b < 1 || b > 10_000) return null;
    if (!allowZero && a === 0) return null;
    const val = a / b;
    if (val > maxRatio) return null;
    const red = reduceRational(a, b);
    return { ...red, text: trimmed, value: val };
  }

  if (!/^\d+(\.\d+)?$/.test(trimmed)) return null;
  const val = Number(trimmed);
  if (!Number.isFinite(val) || val < 0 || val > maxRatio) return null;
  if (!allowZero && val === 0) return null;
  const red = decimalToExactRational(trimmed);
  if (!red) return null;
  return { ...red, text: trimmed, value: red.num / red.den };
}

function decimalToExactRational(dec: string): RationalFraction | null {
  const s = dec.trim();
  if (!/^\d+(\.\d+)?$/.test(s)) return null;
  if (!s.includes(".")) {
    const n = Number.parseInt(s, 10);
    if (!Number.isSafeInteger(n)) return null;
    return { num: n, den: 1 };
  }
  const [intPart, fracPartRaw] = s.split(".");
  const fracPart = fracPartRaw.slice(0, 6);
  const den = Math.pow(10, fracPart.length);
  const num = Number.parseInt(intPart, 10) * den + Number.parseInt(fracPart || "0", 10);
  if (!Number.isSafeInteger(num) || !Number.isSafeInteger(den)) return null;
  return reduceRational(num, den);
}

/**
 * Resolves exact canonical marking rules from raw request fields, stored exam row columns,
 * or historical session snapshot fields. Never mutates historical default semantics (1/question
 * when totalMarks/marksPerQuestion are unspecified).
 */
export function resolveCanonicalMarkingRules(
  input: Record<string, unknown> | null | undefined,
  defaults?: {
    questionCount?: number;
    negativeMarkingText?: string;
    negativeMarkingValue?: number;
  }
): CanonicalMarkingRules {
  const obj = input && typeof input === "object" ? input : {};
  const questionCountRaw = Number(obj.questionCount ?? obj.question_count ?? defaults?.questionCount ?? 100);
  const questionCount =
    Number.isFinite(questionCountRaw) && questionCountRaw >= 1 && questionCountRaw <= 500
      ? Math.round(questionCountRaw)
      : Math.max(1, Math.round(Number(defaults?.questionCount ?? 100) || 100));

  // Resolve exact rational marks per question:
  // 1) Explicit marksPerQuestionNum/Den if provided cleanly
  // 2) totalMarks / questionCount exact reduced fraction
  // 3) Fallback 1/1 (preserves historical 1-mark-per-question behavior)
  let mpq: RationalFraction = { num: 1, den: 1 };
  const explicitNum = Number(obj.marksPerQuestionNum ?? obj.marks_per_question_num);
  const explicitDen = Number(obj.marksPerQuestionDen ?? obj.marks_per_question_den);
  const explicitMpqStr = obj.marksPerQuestion ?? obj.marks_per_question;
  const totalMarksRaw = Number(obj.totalMarks ?? obj.total_marks);

  if (
    Number.isInteger(explicitNum) &&
    Number.isInteger(explicitDen) &&
    explicitNum > 0 &&
    explicitDen > 0 &&
    explicitNum / explicitDen <= 1000
  ) {
    mpq = reduceRational(explicitNum, explicitDen);
  } else if (explicitMpqStr !== undefined && explicitMpqStr !== null && String(explicitMpqStr).trim() !== "") {
    const parsedMpq = parseRationalInput(explicitMpqStr, { allowZero: false, maxRatio: 1000 });
    if (parsedMpq) {
      mpq = { num: parsedMpq.num, den: parsedMpq.den };
    }
  } else if (Number.isFinite(totalMarksRaw) && totalMarksRaw > 0 && questionCount > 0) {
    const totalAsRational = parseRationalInput(totalMarksRaw, { allowZero: false, maxRatio: 100_000 });
    if (totalAsRational) {
      mpq = reduceRational(totalAsRational.num, totalAsRational.den * questionCount);
    }
  }

  const totalMarks =
    Number.isFinite(totalMarksRaw) && totalMarksRaw > 0
      ? roundRationalTo2(
          Math.round(totalMarksRaw * 1000),
          1000
        )
      : roundRationalTo2(mpq.num * questionCount, mpq.den);

  // Wrong penalty ratio relative to marks-per-question
  let wrong: RationalFraction & { text: string } = { num: 0, den: 1, text: "0" };
  const wrongNumRaw = Number(obj.wrongPenaltyNum ?? obj.wrong_penalty_num);
  const wrongDenRaw = Number(obj.wrongPenaltyDen ?? obj.wrong_penalty_den);
  if (
    Number.isInteger(wrongNumRaw) &&
    Number.isInteger(wrongDenRaw) &&
    wrongNumRaw >= 0 &&
    wrongDenRaw > 0 &&
    wrongNumRaw / wrongDenRaw <= 5
  ) {
    const red = reduceRational(wrongNumRaw, wrongDenRaw);
    wrong = {
      ...red,
      text: typeof obj.wrongPenaltyText === "string" && obj.wrongPenaltyText.trim()
        ? obj.wrongPenaltyText.trim()
        : formatRationalLabel(red.num, red.den),
    };
  } else {
    const rawWrongStr =
      obj.wrongPenalty ??
      obj.wrong_penalty ??
      obj.wrongPenaltyText ??
      obj.negativeMarkingText ??
      obj.negative_marking_text ??
      defaults?.negativeMarkingText;
    const parsedWrong = parseRationalInput(rawWrongStr, { allowZero: true, maxRatio: 5 });
    const legacyNumericRaw = obj.negativeMarkingValue ?? defaults?.negativeMarkingValue;
    const hasNumericOverride =
      typeof legacyNumericRaw === "number" &&
      Number.isFinite(legacyNumericRaw) &&
      legacyNumericRaw >= 0 &&
      (obj.wrongPenalty === undefined && obj.negativeMarkingText === undefined) &&
      (!parsedWrong || Math.abs(parsedWrong.value - legacyNumericRaw) > 0.001);

    if (hasNumericOverride) {
      const parsedVal = parseRationalInput(legacyNumericRaw, { allowZero: true, maxRatio: 5 });
      if (parsedVal) {
        wrong = { num: parsedVal.num, den: parsedVal.den, text: parsedVal.text };
      }
    } else if (parsedWrong) {
      wrong = { num: parsedWrong.num, den: parsedWrong.den, text: parsedWrong.text };
    } else if (typeof legacyNumericRaw === "number" && Number.isFinite(legacyNumericRaw)) {
      const parsedVal = parseRationalInput(Math.max(0, legacyNumericRaw), { allowZero: true, maxRatio: 5 });
      if (parsedVal) {
        wrong = { num: parsedVal.num, den: parsedVal.den, text: parsedVal.text };
      }
    }
  }

  const omrFifthOptionEnabled = Boolean(
    obj.omrFifthOptionEnabled ?? obj.omr_fifth_option_enabled ?? false
  );

  // Explicit 'E' option penalty ratio (default 0)
  let explicitE: RationalFraction & { text: string } = { num: 0, den: 1, text: "0" };
  const expENum = Number(obj.explicitEPenaltyNum ?? obj.explicit_e_penalty_num);
  const expEDen = Number(obj.explicitEPenaltyDen ?? obj.explicit_e_penalty_den);
  if (
    Number.isInteger(expENum) &&
    Number.isInteger(expEDen) &&
    expENum >= 0 &&
    expEDen > 0 &&
    expENum / expEDen <= 5
  ) {
    const red = reduceRational(expENum, expEDen);
    explicitE = { ...red, text: formatRationalLabel(red.num, red.den) };
  } else if (obj.explicitEPenalty !== undefined || obj.explicit_e_penalty !== undefined) {
    const parsedE = parseRationalInput(obj.explicitEPenalty ?? obj.explicit_e_penalty, { allowZero: true, maxRatio: 5 });
    if (parsedE) explicitE = { num: parsedE.num, den: parsedE.den, text: parsedE.text };
  }

  // Completely blank penalty ratio (separate from wrongPenalty so REET wrong=0 & blank=1/3 works)
  let blank: RationalFraction & { text: string } = { num: 0, den: 1, text: "0" };
  const blankNum = Number(obj.blankPenaltyNum ?? obj.blank_penalty_num);
  const blankDen = Number(obj.blankPenaltyDen ?? obj.blank_penalty_den);
  if (
    Number.isInteger(blankNum) &&
    Number.isInteger(blankDen) &&
    blankNum >= 0 &&
    blankDen > 0 &&
    blankNum / blankDen <= 5
  ) {
    const red = reduceRational(blankNum, blankDen);
    blank = {
      ...red,
      text: typeof obj.blankPenaltyText === "string" && obj.blankPenaltyText.trim()
        ? obj.blankPenaltyText.trim()
        : formatRationalLabel(red.num, red.den),
    };
  } else if (obj.blankPenalty !== undefined || obj.blank_penalty !== undefined || obj.blankPenaltyText !== undefined) {
    const parsedBlank = parseRationalInput(
      obj.blankPenalty ?? obj.blank_penalty ?? obj.blankPenaltyText,
      { allowZero: true, maxRatio: 5 }
    );
    if (parsedBlank) blank = { num: parsedBlank.num, den: parsedBlank.den, text: parsedBlank.text };
  } else if (omrFifthOptionEnabled && wrong.num === 0 && defaults?.negativeMarkingText === undefined) {
    // Only when OMR toggle explicitly sent without blank ratio, leave 0 unless explicitly set
    blank = { num: 0, den: 1, text: "0" };
  }

  const rawDisqPct = Number(obj.disqualifyBlankPct ?? obj.disqualify_blank_pct ?? 10);
  const disqualifyBlankPct =
    Number.isFinite(rawDisqPct) && rawDisqPct >= 1 && rawDisqPct <= 100
      ? Math.round(rawDisqPct * 100) / 100
      : 10;

  const rawExtraMin = Number(obj.extraMinutesForE ?? obj.extra_minutes_for_e ?? 0);
  const extraMinutesForE =
    omrFifthOptionEnabled && Number.isFinite(rawExtraMin) && rawExtraMin >= 0 && rawExtraMin <= 60
      ? Math.round(rawExtraMin)
      : 0;

  const rawOfficialName =
    typeof (obj.officialName ?? obj.official_name) === "string"
      ? String(obj.officialName ?? obj.official_name).trim().slice(0, 160)
      : "";
  const rawConductingBoard =
    typeof (obj.conductingBoard ?? obj.conducting_board) === "string"
      ? String(obj.conductingBoard ?? obj.conducting_board).trim().slice(0, 160)
      : "";
  const hasOfficialVerified =
    obj.officialVerified !== undefined || obj.official_verified !== undefined;
  const rawOfficialVerified = Boolean(obj.officialVerified ?? obj.official_verified);

  return {
    totalMarks,
    questionCount,
    marksPerQuestionNum: mpq.num,
    marksPerQuestionDen: mpq.den,
    wrongPenaltyNum: wrong.num,
    wrongPenaltyDen: wrong.den,
    wrongPenaltyText: wrong.text,
    omrFifthOptionEnabled,
    explicitEPenaltyNum: explicitE.num,
    explicitEPenaltyDen: explicitE.den,
    explicitEPenaltyText: explicitE.text,
    blankPenaltyNum: blank.num,
    blankPenaltyDen: blank.den,
    blankPenaltyText: blank.text,
    disqualifyBlankPct,
    extraMinutesForE,
    ...(rawOfficialName ? { officialName: rawOfficialName } : {}),
    ...(rawConductingBoard ? { conductingBoard: rawConductingBoard } : {}),
    ...(hasOfficialVerified ? { officialVerified: rawOfficialVerified } : {}),
  };
}

export type EffectiveMarkingRulesResult =
  | { ok: true; rules: CanonicalMarkingRules; testOverridesApplied: boolean }
  | { ok: false; code: "INVALID_MARKING_RULES" | "CONFLICTING_MARKING_RULES"; error: string };

export interface EffectiveTestDuration {
  baseTimeLimitMinutes: number;
  extraMinutesForE: number;
  effectiveTimeLimitMinutes: number;
  effectiveTimeLimitSeconds: number;
}

export interface MarkingRuleRowInput {
  question_count?: unknown;
  marking_rules_json?: unknown;
  negative_marking_text?: unknown;
  negative_marking_value?: unknown;
}

function isPlainObject(v: unknown): v is Record<string, unknown> {
  return Boolean(v) && typeof v === "object" && !Array.isArray(v);
}

function isPresent(v: unknown): boolean {
  return v !== undefined && v !== null;
}

function isEmptyTextOrMissing(v: unknown): boolean {
  return v === undefined || v === null || (typeof v === "string" && v.trim() === "");
}

function parseStrictJsonLayer(
  raw: unknown,
  label: string
): { ok: true; obj: Record<string, unknown>; hasAnyKeys: boolean } | { ok: false; code: "INVALID_MARKING_RULES"; error: string } {
  if (raw === undefined || raw === null) {
    return { ok: true, obj: {}, hasAnyKeys: false };
  }
  if (isPlainObject(raw)) {
    return { ok: true, obj: raw, hasAnyKeys: Object.keys(raw).length > 0 };
  }
  if (typeof raw !== "string") {
    return { ok: false, code: "INVALID_MARKING_RULES", error: `${label} marking rules must be a JSON object.` };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: true, obj: {}, hasAnyKeys: false };
  }
  try {
    const parsed = JSON.parse(trimmed);
    if (!isPlainObject(parsed)) {
      return { ok: false, code: "INVALID_MARKING_RULES", error: `${label} marking rules must be a JSON object.` };
    }
    return { ok: true, obj: parsed, hasAnyKeys: Object.keys(parsed).length > 0 };
  } catch {
    return { ok: false, code: "INVALID_MARKING_RULES", error: `${label} marking rules contain malformed JSON.` };
  }
}

function parseStrictIntegerValue(raw: unknown): number | null {
  if (typeof raw === "number") {
    return Number.isSafeInteger(raw) ? raw : null;
  }
  if (typeof raw === "string") {
    const t = raw.trim();
    if (!/^-?\d+$/.test(t)) return null;
    const n = Number.parseInt(t, 10);
    return Number.isSafeInteger(n) ? n : null;
  }
  return null;
}

function parseStrictFiniteNumber(raw: unknown): number | null {
  if (typeof raw === "number") {
    return Number.isFinite(raw) ? raw : null;
  }
  if (typeof raw === "string") {
    const t = raw.trim();
    if (!/^-?\d+(\.\d+)?$/.test(t)) return null;
    const n = Number(t);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

function parseStrictBooleanField(
  obj: Record<string, unknown>,
  keys: string[],
  fieldLabel: string
): { ok: true; present: boolean; value?: boolean } | { ok: false; code: "INVALID_MARKING_RULES" | "CONFLICTING_MARKING_RULES"; error: string } {
  let found = false;
  let resolved = false;
  for (const key of keys) {
    if (!isPresent(obj[key])) continue;
    const raw = obj[key];
    let parsed: boolean;
    if (typeof raw === "boolean") {
      parsed = raw;
    } else if (raw === 1 || raw === 0) {
      parsed = raw === 1;
    } else {
      return { ok: false, code: "INVALID_MARKING_RULES", error: `${fieldLabel} must be a boolean.` };
    }
    if (found && resolved !== parsed) {
      return { ok: false, code: "CONFLICTING_MARKING_RULES", error: `Conflicting ${fieldLabel} values in marking rules.` };
    }
    found = true;
    resolved = parsed;
  }
  return found ? { ok: true, present: true, value: resolved } : { ok: true, present: false };
}

function ratiosEqual(a: RationalFraction, b: RationalFraction): boolean {
  return BigInt(a.num) * BigInt(b.den) === BigInt(b.num) * BigInt(a.den);
}

function parseStrictRationalValue(
  raw: unknown,
  opts: { allowZero: boolean; maxRatio: number }
): (RationalFraction & { text: string; value: number }) | null {
  if (typeof raw === "boolean" || (typeof raw === "object" && raw !== null)) {
    return null;
  }
  return parseRationalInput(raw, opts);
}

interface ParsedRationalFamily {
  present: boolean;
  value?: RationalFraction & { text: string };
}

function parseRationalFamily(
  obj: Record<string, unknown>,
  cfg: {
    label: string;
    numKeys: string[];
    denKeys: string[];
    valueKeys: string[];
    textKeys?: string[];
    legacyNumericKeys?: string[];
    allowZero: boolean;
    maxRatio: number;
    strict: boolean;
  }
): { ok: true; field: ParsedRationalFamily } | { ok: false; code: "INVALID_MARKING_RULES" | "CONFLICTING_MARKING_RULES"; error: string } {
  let rawNum: unknown = undefined;
  let hasNum = false;
  for (const k of cfg.numKeys) {
    if (isPresent(obj[k])) {
      rawNum = obj[k];
      hasNum = true;
      break;
    }
  }
  let rawDen: unknown = undefined;
  let hasDen = false;
  for (const k of cfg.denKeys) {
    if (isPresent(obj[k])) {
      rawDen = obj[k];
      hasDen = true;
      break;
    }
  }

  let pairVal: (RationalFraction & { text: string }) | null = null;
  if (hasNum || hasDen) {
    if (!hasNum || !hasDen) {
      if (cfg.strict) {
        return {
          ok: false,
          code: "INVALID_MARKING_RULES",
          error: `${cfg.label} requires both numerator and denominator.`,
        };
      }
    } else {
      const n = parseStrictIntegerValue(rawNum);
      const d = parseStrictIntegerValue(rawDen);
      const minNum = cfg.allowZero ? 0 : 1;
      if (n === null || d === null || n < minNum || d < 1 || d > 10_000 || n / d > cfg.maxRatio) {
        if (cfg.strict) {
          return {
            ok: false,
            code: "INVALID_MARKING_RULES",
            error: `${cfg.label} numerator/denominator pair is invalid.`,
          };
        }
      } else {
        const red = reduceRational(n, d);
        pairVal = { ...red, text: formatRationalLabel(red.num, red.den) };
      }
    }
  }

  let exprVal: (RationalFraction & { text: string }) | null = null;
  const allValueKeys = [...cfg.valueKeys, ...(cfg.textKeys || [])];
  for (const k of allValueKeys) {
    if (isEmptyTextOrMissing(obj[k])) continue;
    const parsed = parseStrictRationalValue(obj[k], { allowZero: cfg.allowZero, maxRatio: cfg.maxRatio });
    if (!parsed) {
      if (cfg.strict) {
        return {
          ok: false,
          code: "INVALID_MARKING_RULES",
          error: `${cfg.label} must be a valid non-negative fraction or decimal.`,
        };
      }
      continue;
    }
    const candidate = {
      num: parsed.num,
      den: parsed.den,
      text: parsed.num === 0 ? "0" : parsed.text,
    };
    if (exprVal && !ratiosEqual(exprVal, candidate)) {
      if (cfg.strict) {
        return {
          ok: false,
          code: "CONFLICTING_MARKING_RULES",
          error: `Conflicting ${cfg.label} values in marking rules.`,
        };
      }
    } else if (!exprVal) {
      exprVal = candidate;
    }
  }

  let legacyNumVal: (RationalFraction & { text: string }) | null = null;
  for (const k of cfg.legacyNumericKeys || []) {
    if (isEmptyTextOrMissing(obj[k])) continue;
    const num = parseStrictFiniteNumber(obj[k]);
    if (num === null || num < (cfg.allowZero ? 0 : Number.EPSILON) || num > cfg.maxRatio) {
      if (cfg.strict) {
        return {
          ok: false,
          code: "INVALID_MARKING_RULES",
          error: `${cfg.label} numeric value is invalid.`,
        };
      }
      continue;
    }
    const parsed = parseRationalInput(num, { allowZero: cfg.allowZero, maxRatio: cfg.maxRatio });
    if (parsed) {
      legacyNumVal = {
        num: parsed.num,
        den: parsed.den,
        text: parsed.num === 0 ? "0" : formatRationalLabel(parsed.num, parsed.den),
      };
    }
    break;
  }

  if (pairVal && exprVal && !ratiosEqual(pairVal, exprVal)) {
    if (cfg.strict) {
      return {
        ok: false,
        code: "CONFLICTING_MARKING_RULES",
        error: `Conflicting rational and textual ${cfg.label} values in marking rules.`,
      };
    }
  }

  if (pairVal && legacyNumVal && Math.abs(pairVal.num / pairVal.den - legacyNumVal.num / legacyNumVal.den) > 0.001) {
    if (cfg.strict) {
      return {
        ok: false,
        code: "CONFLICTING_MARKING_RULES",
        error: `Conflicting rational and numeric ${cfg.label} values in marking rules.`,
      };
    }
  }

  if (exprVal && legacyNumVal && Math.abs(exprVal.num / exprVal.den - legacyNumVal.num / legacyNumVal.den) > 0.001) {
    if (cfg.strict) {
      return {
        ok: false,
        code: "CONFLICTING_MARKING_RULES",
        error: `Conflicting textual and numeric ${cfg.label} values in marking rules.`,
      };
    }
  }

  if (pairVal) {
    const labelText =
      exprVal && exprVal.num === pairVal.num && exprVal.den === pairVal.den
        ? exprVal.text
        : pairVal.num === 0
        ? "0"
        : formatRationalLabel(pairVal.num, pairVal.den);
    return { ok: true, field: { present: true, value: { num: pairVal.num, den: pairVal.den, text: labelText } } };
  }
  if (exprVal) {
    return { ok: true, field: { present: true, value: exprVal } };
  }
  if (legacyNumVal) {
    return { ok: true, field: { present: true, value: legacyNumVal } };
  }
  return { ok: true, field: { present: false } };
}

/**
 * Resolves effective marking rules for a generated test overriding its parent exam
 * by logical property family rather than raw object spread.
 * Never mixes an inherited numerator with a test-level denominator, and distinguishes
 * missing values from explicit false, zero, fractions, and malformed/conflicting inputs.
 */
export function resolveEffectiveMarkingRulesWithStatus(
  examRow: MarkingRuleRowInput | null | undefined,
  generatedTestRow?: MarkingRuleRowInput | null,
  fallbackQuestionCount: number = 100
): EffectiveMarkingRulesResult {
  const examLayerParsed = parseStrictJsonLayer(examRow?.marking_rules_json, "Exam");
  const examObj = examLayerParsed.ok ? examLayerParsed.obj : {};

  const testLayerParsed = parseStrictJsonLayer(generatedTestRow?.marking_rules_json, "Test");
  if (!testLayerParsed.ok) {
    return testLayerParsed;
  }
  const testObj = testLayerParsed.obj;

  const examQCountRaw = parseStrictIntegerValue(examRow?.question_count);
  const testQCountRaw = parseStrictIntegerValue(generatedTestRow?.question_count);
  const fallbackQCountRaw = parseStrictIntegerValue(fallbackQuestionCount);
  const questionCount =
    (testQCountRaw !== null && testQCountRaw >= 1 && testQCountRaw <= 500
      ? testQCountRaw
      : null) ??
    (fallbackQCountRaw !== null && fallbackQCountRaw >= 1 && fallbackQCountRaw <= 500
      ? fallbackQCountRaw
      : null) ??
    (examQCountRaw !== null && examQCountRaw >= 1 && examQCountRaw <= 500
      ? examQCountRaw
      : 100);

  const examMpq = parseRationalFamily(examObj, {
    label: "marksPerQuestion",
    numKeys: ["marksPerQuestionNum", "marks_per_question_num"],
    denKeys: ["marksPerQuestionDen", "marks_per_question_den"],
    valueKeys: ["marksPerQuestion", "marks_per_question"],
    allowZero: false,
    maxRatio: 1000,
    strict: false,
  });
  const testMpq = parseRationalFamily(testObj, {
    label: "marksPerQuestion",
    numKeys: ["marksPerQuestionNum", "marks_per_question_num"],
    denKeys: ["marksPerQuestionDen", "marks_per_question_den"],
    valueKeys: ["marksPerQuestion", "marks_per_question"],
    allowZero: false,
    maxRatio: 1000,
    strict: true,
  });
  if (!testMpq.ok) return testMpq;

  const examTotalRaw = examObj.totalMarks ?? examObj.total_marks;
  const examTotalParsed = !isEmptyTextOrMissing(examTotalRaw) ? parseStrictFiniteNumber(examTotalRaw) : null;
  const examTotalValid = examTotalParsed !== null && examTotalParsed > 0 && examTotalParsed <= 100_000 ? examTotalParsed : null;

  const testTotalRaw = testObj.totalMarks ?? testObj.total_marks;
  let testTotalValid: number | null = null;
  if (!isEmptyTextOrMissing(testTotalRaw)) {
    const parsed = parseStrictFiniteNumber(testTotalRaw);
    if (parsed === null || parsed <= 0 || parsed > 100_000) {
      return { ok: false, code: "INVALID_MARKING_RULES", error: "Test totalMarks must be greater than 0 and at most 100000." };
    }
    testTotalValid = parsed;
  }

  let mpq: RationalFraction = { num: 1, den: 1 };
  let totalMarks = questionCount;
  if (testMpq.ok && testMpq.field.present && testMpq.field.value) {
    mpq = { num: testMpq.field.value.num, den: testMpq.field.value.den };
    const derivedTotal = roundBigRationalTo2(BigInt(mpq.num) * BigInt(questionCount), BigInt(mpq.den));
    if (testTotalValid !== null) {
      if (Math.abs(derivedTotal - roundRationalTo2(Math.round(testTotalValid * 1000), 1000)) > 0.01) {
        return {
          ok: false,
          code: "CONFLICTING_MARKING_RULES",
          error: "Test totalMarks conflicts with marksPerQuestion and questionCount.",
        };
      }
      totalMarks = roundRationalTo2(Math.round(testTotalValid * 1000), 1000);
    } else {
      totalMarks = derivedTotal;
    }
  } else if (testTotalValid !== null) {
    const totalAsRational = parseRationalInput(testTotalValid, { allowZero: false, maxRatio: 100_000 });
    if (!totalAsRational) {
      return { ok: false, code: "INVALID_MARKING_RULES", error: "Test totalMarks is invalid." };
    }
    mpq = reduceRational(totalAsRational.num, totalAsRational.den * questionCount);
    totalMarks = roundRationalTo2(Math.round(testTotalValid * 1000), 1000);
  } else if (examMpq.ok && examMpq.field.present && examMpq.field.value) {
    mpq = { num: examMpq.field.value.num, den: examMpq.field.value.den };
    const sameQuestionCount = examQCountRaw === null || examQCountRaw === questionCount;
    totalMarks =
      sameQuestionCount && examTotalValid !== null
        ? roundRationalTo2(Math.round(examTotalValid * 1000), 1000)
        : roundBigRationalTo2(BigInt(mpq.num) * BigInt(questionCount), BigInt(mpq.den));
  } else if (examTotalValid !== null) {
    const baseQCount = examQCountRaw !== null && examQCountRaw >= 1 && examQCountRaw <= 500 ? examQCountRaw : questionCount;
    const totalAsRational = parseRationalInput(examTotalValid, { allowZero: false, maxRatio: 100_000 });
    if (totalAsRational) {
      mpq = reduceRational(totalAsRational.num, totalAsRational.den * baseQCount);
    }
    totalMarks =
      baseQCount === questionCount
        ? roundRationalTo2(Math.round(examTotalValid * 1000), 1000)
        : roundBigRationalTo2(BigInt(mpq.num) * BigInt(questionCount), BigInt(mpq.den));
  }

  // Wrong penalty: exam layer falls back to legacy negative_marking_text/value columns only if JSON omits wrong penalty
  const examWrong = parseRationalFamily(examObj, {
    label: "wrongPenalty",
    numKeys: ["wrongPenaltyNum", "wrong_penalty_num"],
    denKeys: ["wrongPenaltyDen", "wrong_penalty_den"],
    valueKeys: ["wrongPenalty", "wrong_penalty", "negativeMarkingText", "negative_marking_text"],
    textKeys: ["wrongPenaltyText", "wrong_penalty_text"],
    legacyNumericKeys: ["negativeMarkingValue", "negative_marking_value"],
    allowZero: true,
    maxRatio: 5,
    strict: false,
  });
  const testWrong = parseRationalFamily(testObj, {
    label: "wrongPenalty",
    numKeys: ["wrongPenaltyNum", "wrong_penalty_num"],
    denKeys: ["wrongPenaltyDen", "wrong_penalty_den"],
    valueKeys: ["wrongPenalty", "wrong_penalty", "negativeMarkingText", "negative_marking_text"],
    textKeys: ["wrongPenaltyText", "wrong_penalty_text"],
    legacyNumericKeys: ["negativeMarkingValue", "negative_marking_value"],
    allowZero: true,
    maxRatio: 5,
    strict: true,
  });
  if (!testWrong.ok) return testWrong;

  let wrong: RationalFraction & { text: string } = { num: 0, den: 1, text: "0" };
  if (testWrong.field.present && testWrong.field.value) {
    wrong = testWrong.field.value;
  } else if (examWrong.ok && examWrong.field.present && examWrong.field.value) {
    wrong = examWrong.field.value;
  } else {
    const legacyText = examRow?.negative_marking_text;
    const legacyVal = examRow?.negative_marking_value;
    const parsedLegacyText = !isEmptyTextOrMissing(legacyText)
      ? parseRationalInput(legacyText, { allowZero: true, maxRatio: 5 })
      : null;
    const parsedLegacyNum =
      typeof legacyVal === "number" && Number.isFinite(legacyVal) && legacyVal >= 0
        ? parseRationalInput(legacyVal, { allowZero: true, maxRatio: 5 })
        : null;
    if (
      parsedLegacyNum &&
      (!parsedLegacyText || Math.abs(parsedLegacyText.value - parsedLegacyNum.value) > 0.001)
    ) {
      wrong = {
        num: parsedLegacyNum.num,
        den: parsedLegacyNum.den,
        text: parsedLegacyNum.num === 0 ? "0" : parsedLegacyNum.text,
      };
    } else if (parsedLegacyText) {
      wrong = {
        num: parsedLegacyText.num,
        den: parsedLegacyText.den,
        text: parsedLegacyText.num === 0 ? "0" : parsedLegacyText.text,
      };
    }
  }

  // OMR 5th option toggle
  const examOmr = parseStrictBooleanField(
    examObj,
    ["omrFifthOptionEnabled", "omr_fifth_option_enabled"],
    "omrFifthOptionEnabled"
  );
  const testOmr = parseStrictBooleanField(
    testObj,
    ["omrFifthOptionEnabled", "omr_fifth_option_enabled"],
    "omrFifthOptionEnabled"
  );
  if (!testOmr.ok) return testOmr;
  const omrFifthOptionEnabled = testOmr.present
    ? Boolean(testOmr.value)
    : examOmr.ok && examOmr.present
    ? Boolean(examOmr.value)
    : false;

  // Explicit Option E penalty
  const examExplicitE = parseRationalFamily(examObj, {
    label: "explicitEPenalty",
    numKeys: ["explicitEPenaltyNum", "explicit_e_penalty_num"],
    denKeys: ["explicitEPenaltyDen", "explicit_e_penalty_den"],
    valueKeys: ["explicitEPenalty", "explicit_e_penalty"],
    textKeys: ["explicitEPenaltyText", "explicit_e_penalty_text"],
    allowZero: true,
    maxRatio: 5,
    strict: false,
  });
  const testExplicitE = parseRationalFamily(testObj, {
    label: "explicitEPenalty",
    numKeys: ["explicitEPenaltyNum", "explicit_e_penalty_num"],
    denKeys: ["explicitEPenaltyDen", "explicit_e_penalty_den"],
    valueKeys: ["explicitEPenalty", "explicit_e_penalty"],
    textKeys: ["explicitEPenaltyText", "explicit_e_penalty_text"],
    allowZero: true,
    maxRatio: 5,
    strict: true,
  });
  if (!testExplicitE.ok) return testExplicitE;
  const explicitE =
    testExplicitE.field.present && testExplicitE.field.value
      ? testExplicitE.field.value
      : examExplicitE.ok && examExplicitE.field.present && examExplicitE.field.value
      ? examExplicitE.field.value
      : { num: 0, den: 1, text: "0" };

  // Blank penalty
  const examBlank = parseRationalFamily(examObj, {
    label: "blankPenalty",
    numKeys: ["blankPenaltyNum", "blank_penalty_num"],
    denKeys: ["blankPenaltyDen", "blank_penalty_den"],
    valueKeys: ["blankPenalty", "blank_penalty"],
    textKeys: ["blankPenaltyText", "blank_penalty_text"],
    allowZero: true,
    maxRatio: 5,
    strict: false,
  });
  const testBlank = parseRationalFamily(testObj, {
    label: "blankPenalty",
    numKeys: ["blankPenaltyNum", "blank_penalty_num"],
    denKeys: ["blankPenaltyDen", "blank_penalty_den"],
    valueKeys: ["blankPenalty", "blank_penalty"],
    textKeys: ["blankPenaltyText", "blank_penalty_text"],
    allowZero: true,
    maxRatio: 5,
    strict: true,
  });
  if (!testBlank.ok) return testBlank;
  const blank =
    testBlank.field.present && testBlank.field.value
      ? testBlank.field.value
      : examBlank.ok && examBlank.field.present && examBlank.field.value
      ? examBlank.field.value
      : { num: 0, den: 1, text: "0" };

  // Disqualification blank percentage (1..100, default 10)
  let disqualifyBlankPct = 10;
  const examDisqRaw = examObj.disqualifyBlankPct ?? examObj.disqualify_blank_pct;
  if (!isEmptyTextOrMissing(examDisqRaw)) {
    const p = parseStrictFiniteNumber(examDisqRaw);
    if (p !== null && p >= 1 && p <= 100) {
      disqualifyBlankPct = Math.round(p * 100) / 100;
    }
  }
  const testDisqRaw = testObj.disqualifyBlankPct ?? testObj.disqualify_blank_pct;
  if (!isEmptyTextOrMissing(testDisqRaw)) {
    const p = parseStrictFiniteNumber(testDisqRaw);
    if (p === null || p < 1 || p > 100) {
      return { ok: false, code: "INVALID_MARKING_RULES", error: "Test disqualifyBlankPct must be between 1 and 100." };
    }
    disqualifyBlankPct = Math.round(p * 100) / 100;
  }

  // Extra minutes for Option E (0..60, effective 0 when OMR 5th option is disabled)
  let rawExtraMinutes = 0;
  const examExtraRaw = examObj.extraMinutesForE ?? examObj.extra_minutes_for_e;
  if (!isEmptyTextOrMissing(examExtraRaw)) {
    const p = parseStrictFiniteNumber(examExtraRaw);
    if (p !== null && p >= 0 && p <= 60) {
      rawExtraMinutes = Math.round(p);
    }
  }
  const testExtraRaw = testObj.extraMinutesForE ?? testObj.extra_minutes_for_e;
  if (!isEmptyTextOrMissing(testExtraRaw)) {
    const p = parseStrictFiniteNumber(testExtraRaw);
    if (p === null || p < 0 || p > 60) {
      return { ok: false, code: "INVALID_MARKING_RULES", error: "Test extraMinutesForE must be between 0 and 60." };
    }
    rawExtraMinutes = Math.round(p);
  }
  const extraMinutesForE = omrFifthOptionEnabled ? rawExtraMinutes : 0;

  // Optional metadata (preserve exam defaults unless explicitly overridden by test)
  const pickStringMeta = (keys: string[]): string => {
    for (const src of [testObj, examObj]) {
      for (const k of keys) {
        if (typeof src[k] === "string" && String(src[k]).trim()) {
          return String(src[k]).trim().slice(0, 160);
        }
      }
    }
    return "";
  };
  const officialName = pickStringMeta(["officialName", "official_name"]);
  const conductingBoard = pickStringMeta(["conductingBoard", "conducting_board"]);
  const examVerified = parseStrictBooleanField(examObj, ["officialVerified", "official_verified"], "officialVerified");
  const testVerified = parseStrictBooleanField(testObj, ["officialVerified", "official_verified"], "officialVerified");
  const hasOfficialVerified = testVerified.ok && testVerified.present ? true : examVerified.ok && examVerified.present;
  const officialVerified = testVerified.ok && testVerified.present ? Boolean(testVerified.value) : examVerified.ok && Boolean(examVerified.value);

  return {
    ok: true,
    testOverridesApplied: testLayerParsed.hasAnyKeys,
    rules: {
      totalMarks,
      questionCount,
      marksPerQuestionNum: mpq.num,
      marksPerQuestionDen: mpq.den,
      wrongPenaltyNum: wrong.num,
      wrongPenaltyDen: wrong.den,
      wrongPenaltyText: wrong.num === 0 ? "0" : wrong.text,
      omrFifthOptionEnabled,
      explicitEPenaltyNum: explicitE.num,
      explicitEPenaltyDen: explicitE.den,
      explicitEPenaltyText: explicitE.num === 0 ? "0" : explicitE.text,
      blankPenaltyNum: blank.num,
      blankPenaltyDen: blank.den,
      blankPenaltyText: blank.num === 0 ? "0" : blank.text,
      disqualifyBlankPct,
      extraMinutesForE,
      ...(officialName ? { officialName } : {}),
      ...(conductingBoard ? { conductingBoard } : {}),
      ...(hasOfficialVerified ? { officialVerified } : {}),
    },
  };
}

/**
 * Resolves base and effective duration for a test without double-applying extraMinutesForE.
 * Preserves untimed papers (base <= 0 => effective = 0) and generated test inheritance (0 => exam base).
 */
export function resolveEffectiveTestDuration(
  examTimeLimitMinutes: unknown,
  testTimeLimitMinutes: unknown,
  rules: Pick<CanonicalMarkingRules, "omrFifthOptionEnabled" | "extraMinutesForE">
): EffectiveTestDuration {
  const testMin = typeof testTimeLimitMinutes === "number" ? testTimeLimitMinutes : Number(testTimeLimitMinutes || 0);
  const examMin = typeof examTimeLimitMinutes === "number" ? examTimeLimitMinutes : Number(examTimeLimitMinutes || 0);
  const baseTimeLimitMinutes =
    Number.isFinite(testMin) && testMin > 0
      ? testMin
      : Number.isFinite(examMin) && examMin > 0
      ? examMin
      : 0;
  const extraMinutesForE = rules.omrFifthOptionEnabled && Number.isFinite(rules.extraMinutesForE) && rules.extraMinutesForE > 0
    ? Math.round(rules.extraMinutesForE)
    : 0;
  const effectiveTimeLimitMinutes = baseTimeLimitMinutes > 0 ? baseTimeLimitMinutes + extraMinutesForE : 0;
  return {
    baseTimeLimitMinutes,
    extraMinutesForE,
    effectiveTimeLimitMinutes,
    effectiveTimeLimitSeconds: Math.round(effectiveTimeLimitMinutes * 60),
  };
}

/**
 * Extracts raw question array from all supported stored JSON shapes:
 * direct array [...], { questions: [...] }, or { data: [...] }.
 */
export function extractQuestionsListFromJson(raw: unknown): any[] | null {
  let parsed = raw;
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      return null;
    }
  }
  if (Array.isArray(parsed)) return parsed;
  if (isPlainObject(parsed)) {
    if (Array.isArray(parsed.questions)) return parsed.questions;
    if (Array.isArray(parsed.data)) return parsed.data;
  }
  return null;
}

export function validateMarkingRulesInput(
  rawInput: unknown,
  questionCount: number
): { valid: true; rules: CanonicalMarkingRules } | { valid: false; error: string } {
  if (rawInput !== undefined && rawInput !== null && (typeof rawInput !== "object" || Array.isArray(rawInput))) {
    return { valid: false, error: "markingRules must be a JSON object." };
  }
  const obj = (rawInput || {}) as Record<string, unknown>;
  if (!Number.isInteger(questionCount) || questionCount < 1 || questionCount > 500) {
    return { valid: false, error: "questionCount must be between 1 and 500." };
  }
  if (obj.totalMarks !== undefined && obj.totalMarks !== null && String(obj.totalMarks).trim() !== "") {
    const tm = Number(obj.totalMarks);
    if (!Number.isFinite(tm) || tm <= 0 || tm > 100_000) {
      return { valid: false, error: "totalMarks must be greater than 0 and at most 100000." };
    }
  }
  for (const ratioKey of ["wrongPenalty", "explicitEPenalty", "blankPenalty"] as const) {
    const candidate = obj[ratioKey];
    if (candidate !== undefined && candidate !== null && String(candidate).trim() !== "") {
      const parsed = parseRationalInput(candidate, { allowZero: true, maxRatio: 5 });
      if (!parsed) {
        return { valid: false, error: `${ratioKey} must be a valid non-negative fraction or decimal (e.g. 0, 1/3, 1/4, 0.25).` };
      }
    }
  }
  if (obj.disqualifyBlankPct !== undefined && obj.disqualifyBlankPct !== null && String(obj.disqualifyBlankPct).trim() !== "") {
    const pct = Number(obj.disqualifyBlankPct);
    if (!Number.isFinite(pct) || pct < 1 || pct > 100) {
      return { valid: false, error: "disqualifyBlankPct must be between 1 and 100." };
    }
  }
  if (obj.extraMinutesForE !== undefined && obj.extraMinutesForE !== null && String(obj.extraMinutesForE).trim() !== "") {
    const mins = Number(obj.extraMinutesForE);
    if (!Number.isFinite(mins) || mins < 0 || mins > 60) {
      return { valid: false, error: "extraMinutesForE must be between 0 and 60." };
    }
  }
  const rules = resolveCanonicalMarkingRules({ ...obj, questionCount }, { questionCount });
  if (rules.marksPerQuestionNum <= 0 || rules.marksPerQuestionDen <= 0) {
    return { valid: false, error: "Marks per question must be positive." };
  }
  return { valid: true, rules };
}

export function validateAndNormalizeSections(
  rawSections: unknown,
  expectedQuestionCount: number
): { valid: true; sections: ExamSectionRule[] } | { valid: false; error: string } {
  if (rawSections === undefined || rawSections === null) {
    return { valid: true, sections: [] };
  }
  let parsed = rawSections;
  if (typeof parsed === "string") {
    const trimmed = parsed.trim();
    if (!trimmed) return { valid: true, sections: [] };
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      return { valid: false, error: "sections must be a valid JSON array." };
    }
  }
  if (!Array.isArray(parsed)) {
    return { valid: false, error: "sections must be an array." };
  }
  if (parsed.length === 0) {
    return { valid: true, sections: [] };
  }
  if (parsed.length > 20) {
    return { valid: false, error: "At most 20 sections are allowed per exam." };
  }

  const out: ExamSectionRule[] = [];
  let sumQ = 0;
  for (let i = 0; i < parsed.length; i++) {
    const item = parsed[i];
    if (!item || typeof item !== "object" || Array.isArray(item)) {
      return { valid: false, error: `Section #${i + 1} must be an object.` };
    }
    const row = item as Record<string, unknown>;
    const name = String(row.name ?? row.title ?? "").trim().slice(0, 100);
    if (!name) {
      return { valid: false, error: `Section #${i + 1} name cannot be empty.` };
    }
    const qCount = Math.round(Number(row.questionCount ?? row.question_count ?? 0));
    if (!Number.isInteger(qCount) || qCount < 1 || qCount > 500) {
      return { valid: false, error: `Section "${name}" must have a valid positive questionCount.` };
    }
    sumQ += qCount;
    const sec: ExamSectionRule = {
      id: String(row.id || `sec_${i + 1}`).trim().slice(0, 64) || `sec_${i + 1}`,
      name,
      questionCount: qCount,
    };
    const mNum = Number(row.marksPerQuestionNum);
    const mDen = Number(row.marksPerQuestionDen);
    if (Number.isInteger(mNum) && Number.isInteger(mDen) && mNum > 0 && mDen > 0) {
      const red = reduceRational(mNum, mDen);
      sec.marksPerQuestionNum = red.num;
      sec.marksPerQuestionDen = red.den;
    } else if (row.marksPerQuestion !== undefined && row.marksPerQuestion !== null && String(row.marksPerQuestion).trim() !== "") {
      const parsedMpq = parseRationalInput(row.marksPerQuestion, { allowZero: false, maxRatio: 1000 });
      if (!parsedMpq) {
        return { valid: false, error: `Section "${name}" has invalid marksPerQuestion.` };
      }
      sec.marksPerQuestionNum = parsedMpq.num;
      sec.marksPerQuestionDen = parsedMpq.den;
    }
    if (row.timeLimitMinutes !== undefined && row.timeLimitMinutes !== null && String(row.timeLimitMinutes).trim() !== "") {
      const mins = Math.round(Number(row.timeLimitMinutes));
      if (!Number.isInteger(mins) || mins < 1 || mins > 600) {
        return { valid: false, error: `Section "${name}" has invalid timeLimitMinutes.` };
      }
      sec.timeLimitMinutes = mins;
    }
    out.push(sec);
  }

  if (sumQ !== expectedQuestionCount) {
    return {
      valid: false,
      error: `Section question counts sum to ${sumQ}, which does not match exam questionCount (${expectedQuestionCount}).`,
    };
  }
  return { valid: true, sections: out };
}

/**
 * Normalizes an extensible keyed cutoff map:
 * - Preserves standard & Rajasthan keys ("General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "PwD")
 * - Preserves legacy "OBC" key when submitted directly for strict contract backward compatibility
 * - Allows custom keys like "TSP", "Non-TSP", "Widow", "Ex-Serviceman" without migrations
 */
export function normalizeFlexibleCutoffs(value: unknown): Record<string, number> | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const entries = Object.entries(value as Record<string, unknown>);
  if (entries.length > 24) return null;
  const result: Record<string, number> = {};
  for (const [rawKey, rawVal] of entries) {
    const keyTrimmed = String(rawKey || "").trim();
    if (!keyTrimmed || keyTrimmed.length > 40) return null;
    if (/^[{\[\]]/.test(keyTrimmed) || /[<>]/.test(keyTrimmed)) return null;
    if (typeof rawVal !== "number" || !Number.isFinite(rawVal) || rawVal < 0 || rawVal > 100_000) {
      return null;
    }
    // Keep "OBC" literal if explicitly passed as "OBC" (backward compatibility with existing tests),
    // canonicalize case variants like "general" -> "General", "obc (ncl)" -> "OBC (NCL)", "mbc" -> "MBC (NCL)"
    const lower = keyTrimmed.toLowerCase();
    const key =
      keyTrimmed === "OBC"
        ? "OBC"
        : CUTOFF_CANONICAL_LOOKUP[lower] || keyTrimmed;
    result[key] = Math.round(rawVal * 100) / 100;
  }
  return result;
}

export function safeStoredCutoffs(raw: string | undefined | null): Record<string, number> {
  try {
    const parsed = JSON.parse(raw || "{}");
    const norm = normalizeFlexibleCutoffs(parsed);
    return norm || {};
  } catch {
    return {};
  }
}

export function normalizeCutoffCategoryKey(rawCategory: string | null | undefined, isPwd?: boolean): string {
  if (isPwd) return "PwD";
  const trimmed = String(rawCategory || "").trim();
  if (!trimmed) return "General";
  const canonical = CUTOFF_CANONICAL_LOOKUP[trimmed.toLowerCase()];
  if (canonical) return canonical;
  return trimmed.slice(0, 40);
}

export interface ScoredQuestionAnswerInput {
  correctAnswer: string;
  selected: string;
}

export interface RationalScoreEvaluation {
  score: number;
  maxScore: number;
  total: number;
  correct: number;
  wrong: number;
  unattempted: number;
  explicitECount: number;
  unmarkedCount: number;
  positiveTotal: number;
  wrongPenaltyTotal: number;
  explicitEPenaltyTotal: number;
  blankPenaltyTotal: number;
  disqualifiedBlankRule: boolean;
}

export interface RationalCountsInput {
  correct: number;
  wrong: number;
  explicitECount: number;
  unmarkedCount: number;
}

export interface HistoricalAttemptRowInput {
  score?: number | null;
  total?: number | null;
  correct?: number | null;
  wrong?: number | null;
  unattempted?: number | null;
  unmarked_count?: number | null;
  blank_penalty_total?: number | null;
  disqualified_blank_rule?: number | null;
  marking_rules_snapshot_json?: string | null;
}

export interface HistoricalAttemptBreakdownFields {
  maxScore: number;
  positiveTotal: number;
  wrongPenaltyTotal: number;
  explicitECount: number;
  explicitEPenaltyTotal: number;
  unmarkedCount: number;
  blankPenaltyTotal: number;
  disqualifiedBlankRule: boolean;
  markingRulesSnapshot: Record<string, unknown>;
}

function isSafeNonNegInt(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

function isSafePosInt(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

function parseStrictFrozenRules(
  rawJson: string | null | undefined,
  attemptTotal: number
): { snapshot: Record<string, unknown>; rules: CanonicalMarkingRules } | null {
  if (typeof rawJson !== "string") return null;
  const trimmed = rawJson.trim();
  if (!trimmed) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return null;
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return null;
  }
  const obj = parsed as Record<string, unknown>;

  const mpqNum = obj.marksPerQuestionNum;
  const mpqDen = obj.marksPerQuestionDen;
  const wrongNum = obj.wrongPenaltyNum;
  const wrongDen = obj.wrongPenaltyDen;
  const omrEnabled = obj.omrFifthOptionEnabled;
  if (
    !isSafePosInt(mpqNum) ||
    !isSafePosInt(mpqDen) ||
    mpqNum / mpqDen > 1000 ||
    !isSafeNonNegInt(wrongNum) ||
    !isSafePosInt(wrongDen) ||
    wrongNum / wrongDen > 5 ||
    typeof omrEnabled !== "boolean"
  ) {
    return null;
  }

  let expENum = 0;
  let expEDen = 1;
  let blankNum = 0;
  let blankDen = 1;
  let disqPct = 10;

  if (omrEnabled) {
    if (
      !isSafeNonNegInt(obj.explicitEPenaltyNum) ||
      !isSafePosInt(obj.explicitEPenaltyDen) ||
      obj.explicitEPenaltyNum / obj.explicitEPenaltyDen > 5 ||
      !isSafeNonNegInt(obj.blankPenaltyNum) ||
      !isSafePosInt(obj.blankPenaltyDen) ||
      obj.blankPenaltyNum / obj.blankPenaltyDen > 5 ||
      typeof obj.disqualifyBlankPct !== "number" ||
      !Number.isFinite(obj.disqualifyBlankPct) ||
      obj.disqualifyBlankPct < 0 ||
      obj.disqualifyBlankPct > 100
    ) {
      return null;
    }
    expENum = obj.explicitEPenaltyNum;
    expEDen = obj.explicitEPenaltyDen;
    blankNum = obj.blankPenaltyNum;
    blankDen = obj.blankPenaltyDen;
    disqPct = obj.disqualifyBlankPct;
  } else {
    if (obj.explicitEPenaltyNum !== undefined || obj.explicitEPenaltyDen !== undefined) {
      if (
        !isSafeNonNegInt(obj.explicitEPenaltyNum) ||
        !isSafePosInt(obj.explicitEPenaltyDen) ||
        obj.explicitEPenaltyNum / obj.explicitEPenaltyDen > 5
      ) {
        return null;
      }
      expENum = obj.explicitEPenaltyNum;
      expEDen = obj.explicitEPenaltyDen;
    }
    if (obj.blankPenaltyNum !== undefined || obj.blankPenaltyDen !== undefined) {
      if (
        !isSafeNonNegInt(obj.blankPenaltyNum) ||
        !isSafePosInt(obj.blankPenaltyDen) ||
        obj.blankPenaltyNum / obj.blankPenaltyDen > 5
      ) {
        return null;
      }
      blankNum = obj.blankPenaltyNum;
      blankDen = obj.blankPenaltyDen;
    }
    if (obj.disqualifyBlankPct !== undefined) {
      if (
        typeof obj.disqualifyBlankPct !== "number" ||
        !Number.isFinite(obj.disqualifyBlankPct) ||
        obj.disqualifyBlankPct < 0 ||
        obj.disqualifyBlankPct > 100
      ) {
        return null;
      }
      disqPct = obj.disqualifyBlankPct;
    }
  }

  let questionCount = attemptTotal > 0 ? attemptTotal : 1;
  if (obj.questionCount !== undefined) {
    if (!isSafePosInt(obj.questionCount) || obj.questionCount > 500) {
      return null;
    }
    questionCount = obj.questionCount;
  }

  const totalMarks =
    typeof obj.totalMarks === "number" && Number.isFinite(obj.totalMarks) && obj.totalMarks >= 0
      ? obj.totalMarks
      : roundBigRationalTo2(BigInt(questionCount) * BigInt(mpqNum), BigInt(mpqDen));

  return {
    snapshot: obj,
    rules: {
      totalMarks,
      questionCount,
      marksPerQuestionNum: mpqNum,
      marksPerQuestionDen: mpqDen,
      wrongPenaltyNum: wrongNum,
      wrongPenaltyDen: wrongDen,
      wrongPenaltyText: typeof obj.wrongPenaltyText === "string" ? obj.wrongPenaltyText : "",
      omrFifthOptionEnabled: omrEnabled,
      explicitEPenaltyNum: expENum,
      explicitEPenaltyDen: expEDen,
      explicitEPenaltyText: typeof obj.explicitEPenaltyText === "string" ? obj.explicitEPenaltyText : "",
      blankPenaltyNum: blankNum,
      blankPenaltyDen: blankDen,
      blankPenaltyText: typeof obj.blankPenaltyText === "string" ? obj.blankPenaltyText : "",
      disqualifyBlankPct: disqPct,
      extraMinutesForE:
        typeof obj.extraMinutesForE === "number" && Number.isFinite(obj.extraMinutesForE) && obj.extraMinutesForE >= 0
          ? obj.extraMinutesForE
          : 0,
    },
  };
}

/**
 * Computes exact rational scoring over 4 OMR states from already-tallied counts:
 * 1) A/B/C/D correct -> +marks
 * 2) A/B/C/D wrong -> -(wrongPenalty * marks)
 * 3) E selected (explicit "Question Not Attempted") -> -(explicitEPenalty * marks), default 0
 * 4) Completely unmarked ("") -> -(blankPenalty * marks), plus >disqualifyBlankPct disqualification flag
 * Rounds ONLY once at final 2-decimal precision using exact BigInt ratios.
 */
export function computeRationalBreakdownFromCounts(
  counts: RationalCountsInput,
  rules: CanonicalMarkingRules
): RationalScoreEvaluation {
  const { correct, wrong, explicitECount, unmarkedCount } = counts;
  const unattempted = explicitECount + unmarkedCount;
  const total = correct + wrong + unattempted;

  const mpqN = BigInt(rules.marksPerQuestionNum);
  const mpqD = BigInt(rules.marksPerQuestionDen);
  const wrongN = BigInt(rules.wrongPenaltyNum);
  const wrongD = BigInt(rules.wrongPenaltyDen);
  const expEN = BigInt(rules.explicitEPenaltyNum);
  const expED = BigInt(rules.explicitEPenaltyDen);
  const blankN = BigInt(rules.blankPenaltyNum);
  const blankD = BigInt(rules.blankPenaltyDen);

  // Common denominator: mpqD * wrongD * expED * blankD
  const commonDen = mpqD * wrongD * expED * blankD;
  const posNum = BigInt(correct) * mpqN * wrongD * expED * blankD;
  const wrongDedNum = BigInt(wrong) * mpqN * wrongN * expED * blankD;
  const expEDedNum = rules.omrFifthOptionEnabled
    ? BigInt(explicitECount) * mpqN * expEN * wrongD * blankD
    : 0n;
  const blankDedNum = rules.omrFifthOptionEnabled
    ? BigInt(unmarkedCount) * mpqN * blankN * wrongD * expED
    : 0n;

  const netNum = posNum - wrongDedNum - expEDedNum - blankDedNum;

  const positiveTotal = roundBigRationalTo2(BigInt(correct) * mpqN, mpqD);
  const wrongPenaltyTotal = roundBigRationalTo2(BigInt(wrong) * mpqN * wrongN, mpqD * wrongD);
  const explicitEPenaltyTotal = rules.omrFifthOptionEnabled
    ? roundBigRationalTo2(BigInt(explicitECount) * mpqN * expEN, mpqD * expED)
    : 0;
  const blankPenaltyTotal = rules.omrFifthOptionEnabled
    ? roundBigRationalTo2(BigInt(unmarkedCount) * mpqN * blankN, mpqD * blankD)
    : 0;

  const maxScore = total > 0 ? roundBigRationalTo2(BigInt(total) * mpqN, mpqD) : rules.totalMarks;
  const score = roundBigRationalTo2(netNum, commonDen);

  // Integer cross-multiplication check: unmarkedCount / total > disqualifyBlankPct / 100
  const disqScaled = Math.round(rules.disqualifyBlankPct * 100);
  const disqualifiedBlankRule =
    rules.omrFifthOptionEnabled &&
    total > 0 &&
    unmarkedCount * 10_000 > total * disqScaled;

  return {
    score,
    maxScore,
    total,
    correct,
    wrong,
    unattempted,
    explicitECount,
    unmarkedCount,
    positiveTotal,
    wrongPenaltyTotal,
    explicitEPenaltyTotal,
    blankPenaltyTotal,
    disqualifiedBlankRule,
  };
}

/**
 * Evaluates exact rational scoring over an answer array by tallying the 4 OMR states
 * and delegating to `computeRationalBreakdownFromCounts` (single scoring source of truth).
 */
export function evaluateAttemptRational(
  items: ScoredQuestionAnswerInput[],
  rules: CanonicalMarkingRules
): RationalScoreEvaluation {
  let correct = 0;
  let wrong = 0;
  let explicitECount = 0;
  let unmarkedCount = 0;

  for (const item of items) {
    const sel = String(item.selected || "").trim().toUpperCase();
    const corr = String(item.correctAnswer || "").trim().toUpperCase();
    if (!sel) {
      unmarkedCount++;
    } else if (sel === "E") {
      explicitECount++;
    } else if (sel === corr) {
      correct++;
    } else {
      wrong++;
    }
  }

  return computeRationalBreakdownFromCounts({ correct, wrong, explicitECount, unmarkedCount }, rules);
}

/**
 * Reconstructs immutable historical breakdown strictly from an attempt row's frozen
 * marking snapshot and persisted counts without reading attempt_answers or fabricating
 * unavailable legacy fields. Returns null when snapshot is absent, corrupt, or inconsistent
 * with persisted counts/score/blank metadata.
 */
export function resolveHistoricalAttemptBreakdown(
  row: HistoricalAttemptRowInput | null | undefined
): HistoricalAttemptBreakdownFields | null {
  if (!row) return null;
  const total = row.total;
  const correct = row.correct;
  const wrong = row.wrong;
  const unattempted = row.unattempted;
  const unmarkedCount = row.unmarked_count;
  const storedScore = row.score;

  if (
    !isSafeNonNegInt(total) ||
    !isSafeNonNegInt(correct) ||
    !isSafeNonNegInt(wrong) ||
    !isSafeNonNegInt(unattempted) ||
    !isSafeNonNegInt(unmarkedCount) ||
    typeof storedScore !== "number" ||
    !Number.isFinite(storedScore)
  ) {
    return null;
  }

  if (correct + wrong + unattempted !== total || unmarkedCount > unattempted) {
    return null;
  }

  const parsed = parseStrictFrozenRules(row.marking_rules_snapshot_json, total);
  if (!parsed) return null;

  const explicitECount = unattempted - unmarkedCount;
  if (!parsed.rules.omrFifthOptionEnabled && explicitECount !== 0) {
    return null;
  }

  const computed = computeRationalBreakdownFromCounts(
    { correct, wrong, explicitECount, unmarkedCount },
    parsed.rules
  );

  // Guard against corrupt/tampered snapshots or mismatched persisted totals.
  if (Math.abs(computed.score - storedScore) > 0.001) {
    return null;
  }
  if (
    row.blank_penalty_total !== undefined &&
    row.blank_penalty_total !== null &&
    (!Number.isFinite(Number(row.blank_penalty_total)) ||
      Math.abs(computed.blankPenaltyTotal - Number(row.blank_penalty_total)) > 0.001)
  ) {
    return null;
  }
  if (
    row.disqualified_blank_rule !== undefined &&
    row.disqualified_blank_rule !== null &&
    Boolean(row.disqualified_blank_rule) !== computed.disqualifiedBlankRule
  ) {
    return null;
  }

  return {
    maxScore: computed.maxScore,
    positiveTotal: computed.positiveTotal,
    wrongPenaltyTotal: computed.wrongPenaltyTotal,
    explicitECount: computed.explicitECount,
    explicitEPenaltyTotal: computed.explicitEPenaltyTotal,
    unmarkedCount: computed.unmarkedCount,
    blankPenaltyTotal: computed.blankPenaltyTotal,
    disqualifiedBlankRule: computed.disqualifiedBlankRule,
    markingRulesSnapshot: parsed.snapshot,
  };
}

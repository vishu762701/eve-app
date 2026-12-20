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

export function lookupCategoryCutoffValue(
  cutoffs: Record<string, number> | null | undefined,
  studentCategory: string | null | undefined
): { key: string; value: number } | null {
  if (!cutoffs) return null;
  const entries = Object.entries(cutoffs);
  if (entries.length === 0) return null;

  const trimmed = String(studentCategory || "General").trim();
  const normalized = normalizeCutoffCategoryKey(trimmed);

  // 1. Exact match (case-insensitive)
  for (const [k, v] of entries) {
    if (k.toLowerCase() === trimmed.toLowerCase()) return { key: k, value: v };
  }
  // 2. Canonical match ("OBC (NCL)" <-> "OBC", "MBC (NCL)" <-> "MBC", etc.)
  for (const [k, v] of entries) {
    if (normalizeCutoffCategoryKey(k) === normalized) return { key: k, value: v };
  }
  // 3. Fallback to General or overall
  if (typeof cutoffs.General === "number") return { key: "General", value: cutoffs.General };
  if (typeof cutoffs.overall === "number") return { key: "overall", value: cutoffs.overall };
  return null;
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

/**
 * Computes exact rational scoring over 4 OMR states:
 * 1) A/B/C/D correct -> +marks
 * 2) A/B/C/D wrong -> -(wrongPenalty * marks)
 * 3) E selected (explicit "Question Not Attempted") -> -(explicitEPenalty * marks), default 0
 * 4) Completely unmarked ("") -> -(blankPenalty * marks), plus >disqualifyBlankPct disqualification flag
 * Rounds ONLY once at final 2-decimal precision using exact BigInt ratios.
 */
export function evaluateAttemptRational(
  items: ScoredQuestionAnswerInput[],
  rules: CanonicalMarkingRules
): RationalScoreEvaluation {
  const total = items.length;
  const mpqN = BigInt(rules.marksPerQuestionNum);
  const mpqD = BigInt(rules.marksPerQuestionDen);
  const wrongN = BigInt(rules.wrongPenaltyNum);
  const wrongD = BigInt(rules.wrongPenaltyDen);
  const expEN = BigInt(rules.explicitEPenaltyNum);
  const expED = BigInt(rules.explicitEPenaltyDen);
  const blankN = BigInt(rules.blankPenaltyNum);
  const blankD = BigInt(rules.blankPenaltyDen);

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

  const unattempted = explicitECount + unmarkedCount;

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

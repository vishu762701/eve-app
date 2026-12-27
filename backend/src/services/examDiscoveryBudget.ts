// ============================================================================
// EVE Phase 3: Shared Operation Deadlines, Query Normalization, Coalescing,
// Structured Retry Classification & Official Authority Registry Hints.
// Zero external AI calls, zero guessed PDF URLs, zero fabricated credentials.
// ============================================================================

export const LOOKUP_OPERATION_BUDGET_MS = 32_000; // Fits cleanly inside Android 45s read timeout
export const SUGGEST_OPERATION_BUDGET_MS = 14_000; // Fits cleanly inside Android 20s read timeout
export const STAGE_OPERATION_BUDGET_MS = 26_000; // Fits cleanly inside Android 35s read timeout
export const MIN_GEMINI_ATTEMPT_BUDGET_MS = 1_200;
export const MIN_HTTP_FETCH_BUDGET_MS = 350;

/**
 * Operation-level deadline shared across every network hop, failover,
 * redirect, discovery fetch, Files API upload, poll, and verification call.
 * NEVER resets an expired 0ms budget back to a full per-attempt timeout.
 */
export class OperationDeadline {
  readonly startedMs: number;
  readonly totalBudgetMs: number;
  private readonly nowFn: () => number;
  private cancelled = false;

  constructor(totalBudgetMs: number, nowFn: () => number = () => Date.now(), startedMs?: number) {
    this.nowFn = nowFn;
    this.startedMs = startedMs ?? nowFn();
    this.totalBudgetMs = Math.max(0, Math.round(totalBudgetMs));
  }

  cancel(): void {
    this.cancelled = true;
  }

  isCancelled(): boolean {
    return this.cancelled;
  }

  elapsedMs(): number {
    return Math.max(0, this.nowFn() - this.startedMs);
  }

  remainingMs(): number {
    if (this.cancelled) return 0;
    return Math.max(0, this.totalBudgetMs - this.elapsedMs());
  }

  isExhausted(): boolean {
    return this.cancelled || this.remainingMs() <= 0;
  }

  hasBudgetFor(minMs: number): boolean {
    return !this.cancelled && this.remainingMs() >= Math.max(1, minMs);
  }

  canRetry(minMs: number = MIN_GEMINI_ATTEMPT_BUDGET_MS): boolean {
    return this.hasBudgetFor(minMs);
  }

  /**
   * Returns min(perAttemptMs, remainingMs) when remaining >= minMs, else 0.
   * Callers MUST abort immediately on 0 instead of issuing a doomed request.
   */
  cappedTimeout(perAttemptMs: number, minMs: number = MIN_HTTP_FETCH_BUDGET_MS): number {
    const rem = this.remainingMs();
    if (this.cancelled || rem < Math.max(1, minMs)) return 0;
    return Math.min(Math.max(minMs, Math.round(perAttemptMs)), rem);
  }
}

export type RetryableOutcomeCategory =
  | "timeout"
  | "network_unavailable"
  | "rate_limit"
  | "auth_expired"
  | "authority_unavailable"
  | "budget_exhausted"
  | "invalid_input"
  | "not_configured"
  | "invalid_output"
  | "provider_error";

export interface RetryableOutcome {
  category: RetryableOutcomeCategory;
  retryable: boolean;
  safeMessage: string;
}

export function classifyRetryableOutcome(input: {
  status?: number;
  code?: string;
  message?: string;
}): RetryableOutcome {
  const status = Number(input.status || 0);
  const code = String(input.code || "").toUpperCase();

  if (code === "BUDGET_EXHAUSTED" || code === "DEADLINE_EXCEEDED") {
    return {
      category: "budget_exhausted",
      retryable: true,
      safeMessage: "Discovery time budget reached. Retry to continue.",
    };
  }
  if (code === "AI_TIMEOUT" || status === 504 || code === "TIMEOUT") {
    return {
      category: "timeout",
      retryable: true,
      safeMessage: "Examination lookup delayed. Retry or continue with official discovery.",
    };
  }
  if (code === "AI_NETWORK_ERROR" || code === "NETWORK_ERROR") {
    return {
      category: "network_unavailable",
      retryable: true,
      safeMessage: "Network unavailable while contacting upstream service.",
    };
  }
  if (status === 429 || code === "AI_PROVIDER_RATE_LIMIT" || code === "RATE_LIMITED") {
    return {
      category: "rate_limit",
      retryable: true,
      safeMessage: "Rate limit reached. Cached/official results remain available.",
    };
  }
  if (status === 401 || code === "AUTH_REQUIRED" || code === "AUTH_EXPIRED") {
    return {
      category: "auth_expired",
      retryable: false,
      safeMessage: "Authentication expired. Please sign in again.",
    };
  }
  if (code === "AI_NOT_CONFIGURED" || status === 503) {
    return {
      category: "not_configured",
      retryable: false,
      safeMessage: "Optional AI enrichment is currently unavailable; official discovery stays active.",
    };
  }
  if (code === "AI_INVALID_OUTPUT") {
    return {
      category: "invalid_output",
      retryable: true,
      safeMessage: "Optional AI response could not be parsed; continuing with official sources.",
    };
  }
  if (status === 400 || code === "INVALID_INPUT") {
    return {
      category: "invalid_input",
      retryable: false,
      safeMessage: "Invalid search input.",
    };
  }
  if (code === "HTTP_403_WAF" || code === "HTTP_5XX" || status === 502) {
    return {
      category: "authority_unavailable",
      retryable: true,
      safeMessage: "Official authority portal temporarily unavailable. Retry or use device capture.",
    };
  }
  return {
    category: "provider_error",
    retryable: status >= 500 || status === 0,
    safeMessage: "Upstream lookup could not complete. Retry available.",
  };
}

/** Convert Devanagari digits (०-९) to ASCII digits (0-9). */
export function convertDevanagariDigits(raw: string): string {
  return String(raw || "").replace(/[\u0966-\u096F]/g, (ch) => String(ch.charCodeAt(0) - 0x0966));
}

const ROMAN_PAPER_MAP: Readonly<Record<string, string>> = {
  i: "1",
  ii: "2",
  iii: "3",
  iv: "4",
  v: "5",
};

/**
 * Normalizes ordinary Indian exam queries across English, Hindi, Devanagari digits,
 * Roman numerals, abbreviations, and extra whitespace.
 */
export function normalizeExamSearchQuery(raw: string): string {
  let s = convertDevanagariDigits(String(raw || ""))
    .replace(/[\u200B-\u200D\uFEFF]/g, "")
    .replace(/\s+/g, " ")
    .trim()
    .toLowerCase();
  if (!s) return "";
  s = s.replace(/\b(paper|पेपर|प्रश्न[\s_-]*पत्र)\s*(iv|iii|ii|i|v)\b/gi, (_, p, r) => {
    const mapped = ROMAN_PAPER_MAP[String(r).toLowerCase()] || r;
    return `paper ${mapped}`;
  });
  return s.replace(/[^\p{L}\p{M}\p{N}\s./-]+/gu, " ").replace(/\s+/g, " ").trim();
}

/** Expand verified Indian exam aliases so First Grade / 1st Grade match School Lecturer, etc. */
export function expandExamSearchTokens(raw: string): string[] {
  const norm = normalizeExamSearchQuery(raw);
  if (!norm) return [];
  const expanded = new Set<string>([norm]);
  if (/\b(first\s*grade|1st\s*grade|grade\s*-?\s*1)\b|प्रथम\s*श्रेणी|स्कूल\s*व्याख्याता/i.test(norm)) {
    expanded.add("rpsc school lecturer");
    expanded.add("school lecturer");
  }
  if (/\b(second\s*grade|2nd\s*grade|grade\s*-?\s*2)\b|द्वितीय\s*श्रेणी|वरिष्ठ\s*अध्यापक/i.test(norm)) {
    expanded.add("rpsc senior teacher");
    expanded.add("senior teacher");
  }
  if (/\bras\b|आरएएस/i.test(norm)) {
    expanded.add("rpsc ras");
    expanded.add("rajasthan administrative service");
  }
  if (/\bcgl\b/i.test(norm)) {
    expanded.add("ssc cgl");
    expanded.add("combined graduate level");
  }
  if (/\b(cse|civil\s*services|ias)\b/i.test(norm)) {
    expanded.add("upsc civil services");
  }
  if (/\breet\b|रीट/i.test(norm)) {
    expanded.add("reet");
    expanded.add("rbse reet");
  }
  if (/\bneet\b/i.test(norm)) {
    expanded.add("neet ug");
  }
  if (/\bntpc\b/i.test(norm)) {
    expanded.add("rrb ntpc");
  }
  if (/\b(ugc\s*net|net\s*jrf)\b/i.test(norm)) {
    expanded.add("ugc net");
  }
  if (/\b(raj(?:asthan)?\s*police)\b|राजस्थान\s*पुलिस/i.test(norm)) {
    expanded.add("rajasthan police");
  }
  return Array.from(expanded);
}

/**
 * In-flight coalescer preventing duplicate concurrent upstream calls for
 * identical normalized queries inside the same Worker isolate.
 */
export class InFlightCoalescer<T> {
  private readonly pending = new Map<string, Promise<T>>();

  run(key: string, fn: () => Promise<T>): { promise: Promise<T>; coalesced: boolean } {
    const existing = this.pending.get(key);
    if (existing) {
      return { promise: existing, coalesced: true };
    }
    const created = Promise.resolve()
      .then(fn)
      .finally(() => {
        this.pending.delete(key);
      });
    this.pending.set(key, created);
    return { promise: created, coalesced: false };
  }

  size(): number {
    return this.pending.size;
  }
}

export interface OfficialRegistryHint {
  officialName: string;
  conductingBoard: string;
  category: string;
  officialWebsiteUrl: string;
  isBundle: boolean;
  keywords: readonly string[];
  shortMeta: string;
}

/**
 * Verified authority-backed registry hints for deterministic non-AI autocomplete.
 * Strictly NO guessed PDF URLs, NO fabricated marks/counts, and ALWAYS unverified
 * until an approved Vault PDF verifies the scoped paper.
 */
export const OFFICIAL_EXAM_REGISTRY_HINTS: readonly OfficialRegistryHint[] = [
  {
    officialName: "RPSC School Lecturer (First Grade)",
    conductingBoard: "RPSC",
    category: "Teaching",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["rpsc", "first grade", "1st grade", "grade 1", "school lecturer", "pratham shreni", "प्रथम श्रेणी", "स्कूल व्याख्याता"],
    shortMeta: "RPSC • Teaching • Select Paper",
  },
  {
    officialName: "RPSC Senior Teacher (Second Grade)",
    conductingBoard: "RPSC",
    category: "Teaching",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["rpsc", "second grade", "2nd grade", "grade 2", "senior teacher", "वरिष्ठ अध्यापक", "द्वितीय श्रेणी"],
    shortMeta: "RPSC • Teaching • Select Paper",
  },
  {
    officialName: "RPSC RAS / RTS Combined Competitive Exam",
    conductingBoard: "RPSC",
    category: "RAS / State PCS",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["rpsc", "ras", "rts", "rajasthan administrative", "आरएएस", "state pcs"],
    shortMeta: "RPSC • RAS / State PCS • Multi-Paper",
  },
  {
    officialName: "Rajasthan Police Constable / SI",
    conductingBoard: "Rajasthan Police",
    category: "Police & Defence",
    officialWebsiteUrl: "https://police.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["rajasthan police", "raj police", "constable", "sub inspector", "si", "राजस्थान पुलिस"],
    shortMeta: "Rajasthan Police • Select Post",
  },
  {
    officialName: "RSSB (RSMSSB) Recruitment Examination",
    conductingBoard: "RSSB",
    category: "Rajasthan Govt",
    officialWebsiteUrl: "https://rssb.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["rssb", "rsmssb", "cet", "patwar", "ldc", "vdo", "gram sevak"],
    shortMeta: "RSSB • Rajasthan Govt • Select Post",
  },
  {
    officialName: "RBSE REET (Rajasthan Eligibility Exam for Teachers)",
    conductingBoard: "RBSE",
    category: "Teaching",
    officialWebsiteUrl: "https://rajeduboard.rajasthan.gov.in/",
    isBundle: true,
    keywords: ["reet", "rbse", "रीट", "level 1", "level 2"],
    shortMeta: "RBSE • Teaching • Level 1 / 2",
  },
  {
    officialName: "UPSC Civil Services Examination",
    conductingBoard: "UPSC",
    category: "UPSC / Civil Services",
    officialWebsiteUrl: "https://upsc.gov.in/",
    isBundle: true,
    keywords: ["upsc", "civil services", "cse", "ias", "ips", "सिविल सेवा"],
    shortMeta: "UPSC • Prelims / Mains • Multi-Paper",
  },
  {
    officialName: "SSC CGL (Combined Graduate Level)",
    conductingBoard: "SSC",
    category: "SSC",
    officialWebsiteUrl: "https://ssc.gov.in/",
    isBundle: true,
    keywords: ["ssc", "cgl", "combined graduate level", "ssc cgl"],
    shortMeta: "SSC • Tier I / Tier II",
  },
  {
    officialName: "NTA UGC NET",
    conductingBoard: "NTA",
    category: "Teaching",
    officialWebsiteUrl: "https://ugcnet.nta.ac.in/",
    isBundle: true,
    keywords: ["ugc net", "nta net", "net jrf", "ugc", "नेट"],
    shortMeta: "NTA • Paper I / Subject Paper II",
  },
  {
    officialName: "NTA NEET UG",
    conductingBoard: "NTA",
    category: "Medical & Engineering",
    officialWebsiteUrl: "https://neet.nta.nic.in/",
    isBundle: false,
    keywords: ["neet", "neet ug", "medical", "nmc", "नीट"],
    shortMeta: "NTA • Medical Entrance",
  },
  {
    officialName: "RRB NTPC (Railway Recruitment Board)",
    conductingBoard: "RRB",
    category: "Railways",
    officialWebsiteUrl: "https://www.rrbcdg.gov.in/",
    isBundle: true,
    keywords: ["rrb", "railway", "ntpc", "group d", "alp", "रेलवे"],
    shortMeta: "RRB • Railways • CBT 1 / 2",
  },
  {
    officialName: "IBPS PO / Clerk Examination",
    conductingBoard: "IBPS",
    category: "Banking",
    officialWebsiteUrl: "https://www.ibps.in/",
    isBundle: true,
    keywords: ["ibps", "ibps po", "ibps clerk", "banking"],
    shortMeta: "IBPS • Banking • Prelims / Mains",
  },
  {
    officialName: "SBI PO / Clerk Examination",
    conductingBoard: "SBI",
    category: "Banking",
    officialWebsiteUrl: "https://sbi.co.in/",
    isBundle: true,
    keywords: ["sbi", "sbi po", "sbi clerk", "state bank"],
    shortMeta: "SBI • Banking • Prelims / Mains",
  },
];

export function matchOfficialRegistryHints(rawQuery: string, limit: number = 6): OfficialRegistryHint[] {
  const expanded = expandExamSearchTokens(rawQuery);
  if (expanded.length === 0) return [];
  const primary = expanded[0];
  const primaryTokens = primary.split(/\s+/).filter((t) => t.length >= 2);
  const scored: Array<{ score: number; hint: OfficialRegistryHint }> = [];

  for (const hint of OFFICIAL_EXAM_REGISTRY_HINTS) {
    const nameLower = hint.officialName.toLowerCase();
    let score = 0;
    for (const term of expanded) {
      if (nameLower.includes(term)) score += 6;
      for (const kw of hint.keywords) {
        if (term === kw) score += 10;
        else if (term.includes(kw) || kw.includes(term)) score += 4;
      }
    }
    for (const tok of primaryTokens) {
      if (nameLower.includes(tok)) score += 2;
      if (hint.keywords.some((kw) => kw.includes(tok))) score += 2;
    }
    if (score > 0) scored.push({ score, hint });
  }

  return scored
    .sort((a, b) => b.score - a.score)
    .slice(0, Math.max(1, limit))
    .map((s) => s.hint);
}

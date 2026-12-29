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

/** A generic constable label is a search family, not the General post.
 * Return explicit search scopes (not claims of available exams or PDFs).
 * The caller still establishes each choice against official content.
 */
export function unscopedRajasthanConstableChoices(examName: string, boardName = "", post = "", officialYear?: number|null): string[] {
  const norm=normalizeExamSearchQuery(examName);
  const board=normalizeExamSearchQuery(boardName);
  const combined=norm+" "+board;
  if (!/(?:\b(?:rajasthan|raj)\s+police\b|राजस्थान\s*पुलिस)/iu.test(combined) ||
      !/\bconstable\b|कांस्टेबल|कॉन्स्टेबल|कानिस्टेबल|कानीस्टेबल/iu.test(norm)) return [];
  // Only accept a genuinely unqualified family. Unknown additional terms
  // are never silently stripped or converted to General.
  const remainder = norm.replace(/\b(?:rajasthan|raj|police|constable|recruitment|examination|exam|test|written|syllabus|notification)\b|राजस्थान|पुलिस|कांस्टेबल|कॉन्स्टेबल|कानिस्टेबल|कानीस्टेबल|भर्ती|परीक्षा|लिखित|पाठ्यक्रम|विज्ञप्ति/giu," ")
    .replace(/\b(?:19|20)\d{2}\b/g," ").replace(/[\s./-]+/g,"").trim();
  const normalizedPost=normalizeExamSearchQuery(post);
  if (remainder || (normalizedPost && !/^(?:constable|कांस्टेबल|कॉन्स्टेबल|कानिस्टेबल|कानीस्टेबल)$/iu.test(normalizedPost))) return [];
  const typedYear=norm.match(/\b(?:19|20)\d{2}\b/)?.[0];
  const year=officialYear && officialYear>=1990 && officialYear<=2100 ? String(officialYear) : typedYear;
  return ["General","Driver","Band","Mounted","Telecom"].map(variant=>"Rajasthan Police Constable "+variant+(year?" "+year:""));
}

/** The legacy registry generic Constable hint is retained for family matching;
 * when displayed as an explicit post picker, label the General search lead. */
export function explicitRegistryPostLabel(hint: OfficialRegistryHint): string {
  return hint.officialName === "Rajasthan Police Constable" && hint.post === "Constable"
    ? "Rajasthan Police Constable General" : hint.officialName;
}

/** Expand verified Indian exam aliases so First Grade / 1st Grade match School Lecturer, etc. */
export function expandExamSearchTokens(raw: string): string[] {
  const norm = normalizeExamSearchQuery(raw);
  if (!norm) return [];
  const expanded = new Set<string>([norm]);
  const hasRpscGradeContext = /\b(rpsc|rajasthan|school\s*lecturer|lecturer|senior\s*teacher|teacher|adhyapak|pgt|tgt)\b|प्रथम\s*श्रेणी|द्वितीय\s*श्रेणी|स्कूल\s*व्याख्याता|वरिष्ठ\s*अध्यापक/i.test(norm);
  const isExplicitFirstGradeAlias = /\b(first\s*grade|1st\s*grade)\b|प्रथम\s*श्रेणी|स्कूल\s*व्याख्याता/i.test(norm);
  const isExplicitSecondGradeAlias = /\b(second\s*grade|2nd\s*grade)\b|द्वितीय\s*श्रेणी|वरिष्ठ\s*अध्यापक/i.test(norm);
  if (isExplicitFirstGradeAlias || (hasRpscGradeContext && /\bgrade\s*-?\s*1\b/i.test(norm))) {
    expanded.add("rpsc school lecturer");
    expanded.add("school lecturer");
  }
  if (isExplicitSecondGradeAlias || (hasRpscGradeContext && /\bgrade\s*-?\s*2\b/i.test(norm))) {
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
 * EVE-4B-1.5 R4: Pure category inference from confirmed official identity text.
 * Returns empty string "" (neutral) when category cannot be inferred confidently.
 */
export function inferCategoryFromExamIdentity(raw: string | undefined | null): string {
  const s = expandExamSearchTokens(String(raw || "")).join(" ");
  if (!s) return "";
  if (/\b(school lecturer|senior teacher|primary teacher|assistant professor|reet|rtet|ctet|tet|pgt|tgt|prt|1st\s*grade|2nd\s*grade)\b|शिक्षक|व्याख्याता|अध्यापक/i.test(s)
      || (/\b(rpsc|rajasthan|teacher|lecturer|school|adhyapak|shikshak)\b/i.test(s) && /\bgrade\s*[12]\b/i.test(s))) {
    return "Teaching";
  }
  if (/\b(police|constable|sub[\s_-]*inspector|si\b|bsf|cisf|crpf|nda|cds|afcat|army|navy|air\s*force|defence|defense|jail\s*prahari|forest\s*guard)\b|पुलिस|कांस्टेबल/i.test(s)) {
    return "Police & Defence";
  }
  if (/\b(ras|rts|state pcs|uppsc|bpsc|mppsc|gpsc|mpsc|kpsc|tnpsc|opsc|keralapsc|rpsc ras)\b/i.test(s)) {
    return "RAS / State PCS";
  }
  if (/\b(upsc|civil services|ias|ips|ifs|capf)\b/i.test(s)) {
    return "UPSC / Civil Services";
  }
  if (/\b(ssc|cgl|chsl|mts|cpo|steno)\b/i.test(s)) {
    return "SSC";
  }
  if (/\b(rrb|railway|ntpc|alp|group\s*d)\b/i.test(s)) {
    return "Railways";
  }
  if (/\b(ibps|sbi|rbi|nabard|bank\s*po|bank\s*clerk|banking)\b/i.test(s)) {
    return "Banking";
  }
  if (/\b(neet|jee|gate|aiims|nmc)\b/i.test(s)) {
    return "Medical & Engineering";
  }
  if (/\b(cuet|ugc\s*net|cat\b|clat|ignou|university entrance)\b/i.test(s)) {
    return "University Entrance";
  }
  return "";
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

export type ExamSelectionDimension = "none" | "post" | "paper" | "stage" | "subject" | "cycle";

export interface OfficialRegistryHint {
  officialName: string;
  conductingBoard: string;
  category: string;
  officialWebsiteUrl: string;
  isBundle: boolean;
  selectionDimension?: ExamSelectionDimension;
  post?: string;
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
    officialName: "RPSC Revenue Officer Grade-II & Executive Officer Grade-IV (EO/RO)",
    conductingBoard: "RPSC",
    category: "Rajasthan Govt",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: false,
    selectionDimension: "none",
    post: "EO/RO",
    keywords: [
      "rpsc eo ro", "rpsc eo/ro", "rpsc eo", "rpsc ro", "eo/ro", "eo ro", "ro/eo",
      "revenue officer", "executive officer", "revenue officer grade ii", "executive officer grade iv",
      "राजस्व अधिकारी", "अधिशासी अधिकारी",
    ],
    shortMeta: "RPSC • Local Self Govt • Combined EO/RO",
  },
  {
    officialName: "RPSC School Lecturer (First Grade)",
    conductingBoard: "RPSC",
    category: "Teaching",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "paper",
    keywords: ["rpsc", "first grade", "1st grade", "school lecturer", "pratham shreni", "प्रथम श्रेणी", "स्कूल व्याख्याता"],
    shortMeta: "RPSC • Teaching • Select Paper",
  },
  {
    officialName: "RPSC Senior Teacher (Second Grade)",
    conductingBoard: "RPSC",
    category: "Teaching",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "paper",
    keywords: ["rpsc", "second grade", "2nd grade", "senior teacher", "वरिष्ठ अध्यापक", "द्वितीय श्रेणी"],
    shortMeta: "RPSC • Teaching • Select Paper",
  },
  {
    officialName: "RPSC RAS / RTS Combined Competitive Exam",
    conductingBoard: "RPSC",
    category: "RAS / State PCS",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "stage",
    keywords: ["rpsc", "ras", "rts", "rajasthan administrative", "आरएएस", "state pcs"],
    shortMeta: "RPSC • RAS / State PCS • Multi-Paper",
  },
  {
    officialName: "Rajasthan Police Constable / SI",
    conductingBoard: "Rajasthan Police",
    category: "Police & Defence",
    officialWebsiteUrl: "https://police.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "post",
    keywords: ["rajasthan police", "raj police", "राजस्थान पुलिस"],
    shortMeta: "Rajasthan Police • Select Post",
  },
  {
    officialName: "Rajasthan Police Constable",
    conductingBoard: "Rajasthan Police",
    category: "Police & Defence",
    officialWebsiteUrl: "https://police.rajasthan.gov.in/",
    isBundle: false,
    selectionDimension: "none",
    post: "Constable",
    keywords: ["rajasthan police constable", "raj police constable", "police constable", "constable general", "constable", "कांस्टेबल"],
    shortMeta: "Rajasthan Police • Constable • Select Post Scope",
  },
  {
    officialName: "Rajasthan Police Constable Driver",
    conductingBoard: "Rajasthan Police",
    category: "Police & Defence",
    officialWebsiteUrl: "https://police.rajasthan.gov.in/",
    isBundle: false,
    selectionDimension: "none",
    post: "Constable Driver",
    keywords: ["rajasthan police constable driver", "constable driver", "police driver", "चालक कांस्टेबल"],
    shortMeta: "Rajasthan Police • Constable Driver",
  },
  {
    officialName: "Rajasthan Police Constable Band",
    conductingBoard: "Rajasthan Police",
    category: "Police & Defence",
    officialWebsiteUrl: "https://police.rajasthan.gov.in/",
    isBundle: false,
    selectionDimension: "none",
    post: "Constable Band",
    keywords: ["rajasthan police constable band", "constable band", "police band", "बैंड कांस्टेबल"],
    shortMeta: "Rajasthan Police • Constable Band",
  },
  {
    officialName: "Rajasthan Police Sub Inspector (SI)",
    conductingBoard: "RPSC",
    category: "Police & Defence",
    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "paper",
    post: "Sub Inspector",
    keywords: ["rajasthan police si", "raj police si", "sub inspector", "rpsc si", "पुलिस उप निरीक्षक", "एसआई"],
    shortMeta: "RPSC • Sub Inspector • Select Paper",
  },
  {
    officialName: "RSSB (RSMSSB) Recruitment Examination",
    conductingBoard: "RSSB",
    category: "Rajasthan Govt",
    officialWebsiteUrl: "https://rssb.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "post",
    keywords: ["rssb", "rsmssb", "rajasthan staff selection"],
    shortMeta: "RSSB • Rajasthan Govt • Select Post",
  },
  {
    officialName: "RSSB Patwar Examination",
    conductingBoard: "RSSB",
    category: "Rajasthan Govt",
    officialWebsiteUrl: "https://rssb.rajasthan.gov.in/",
    isBundle: false,
    selectionDimension: "none",
    post: "Patwar",
    keywords: ["patwar", "patwari", "rssb patwar", "rsmssb patwari", "पटवारी"],
    shortMeta: "RSSB • Patwar • Written Exam",
  },
  {
    officialName: "RSSB CET (Common Eligibility Test)",
    conductingBoard: "RSSB",
    category: "Rajasthan Govt",
    officialWebsiteUrl: "https://rssb.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "paper",
    post: "CET",
    keywords: ["cet", "rssb cet", "rsmssb cet"],
    shortMeta: "RSSB • CET • Select Level",
  },
  {
    officialName: "RBSE REET (Rajasthan Eligibility Exam for Teachers)",
    conductingBoard: "RBSE",
    category: "Teaching",
    officialWebsiteUrl: "https://rajeduboard.rajasthan.gov.in/",
    isBundle: true,
    selectionDimension: "stage",
    keywords: ["reet", "rbse", "रीट", "level 1", "level 2"],
    shortMeta: "RBSE • Teaching • Level 1 / 2",
  },
  {
    officialName: "UPSC Civil Services Examination",
    conductingBoard: "UPSC",
    category: "UPSC / Civil Services",
    officialWebsiteUrl: "https://upsc.gov.in/",
    isBundle: true,
    selectionDimension: "stage",
    keywords: ["upsc", "civil services", "cse", "ias", "ips", "सिविल सेवा"],
    shortMeta: "UPSC • Prelims / Mains • Multi-Paper",
  },
  {
    officialName: "SSC CGL (Combined Graduate Level)",
    conductingBoard: "SSC",
    category: "SSC",
    officialWebsiteUrl: "https://ssc.gov.in/",
    isBundle: true,
    selectionDimension: "stage",
    keywords: ["ssc", "cgl", "combined graduate level", "ssc cgl"],
    shortMeta: "SSC • Tier I / Tier II",
  },
  {
    officialName: "NTA UGC NET",
    conductingBoard: "NTA",
    category: "Teaching",
    officialWebsiteUrl: "https://ugcnet.nta.ac.in/",
    isBundle: true,
    selectionDimension: "paper",
    keywords: ["ugc net", "nta net", "net jrf", "ugc", "नेट"],
    shortMeta: "NTA • Paper I / Subject Paper II",
  },
  {
    officialName: "JEE Advanced",
    conductingBoard: "IIT (Organizing Institute)",
    category: "Medical & Engineering",
    officialWebsiteUrl: "https://jeeadv.ac.in/",
    isBundle: true,
    selectionDimension: "paper",
    keywords: ["jee advanced", "jee advance", "jee adv", "iit jee"],
    shortMeta: "IIT • Engineering • Paper 1 / Paper 2",
  },
  {
    officialName: "JEE Main",
    conductingBoard: "NTA",
    category: "Medical & Engineering",
    officialWebsiteUrl: "https://jeemain.nta.nic.in/",
    isBundle: false,
    selectionDimension: "paper",
    keywords: ["jee main", "jee mains", "jee"],
    shortMeta: "NTA • Engineering Entrance",
  },
  {
    officialName: "NTA NEET UG",
    conductingBoard: "NTA",
    category: "Medical & Engineering",
    officialWebsiteUrl: "https://neet.nta.nic.in/",
    isBundle: false,
    selectionDimension: "none",
    keywords: ["neet", "neet ug", "medical", "nmc", "नीट"],
    shortMeta: "NTA • Medical Entrance",
  },
  {
    officialName: "RRB NTPC (Railway Recruitment Board)",
    conductingBoard: "RRB",
    category: "Railways",
    officialWebsiteUrl: "https://www.rrbcdg.gov.in/",
    isBundle: true,
    selectionDimension: "stage",
    keywords: ["rrb", "railway", "ntpc", "group d", "alp", "रेलवे"],
    shortMeta: "RRB • Railways • CBT 1 / 2",
  },
  {
    officialName: "IBPS PO / Clerk Examination",
    conductingBoard: "IBPS",
    category: "Banking",
    officialWebsiteUrl: "https://www.ibps.in/",
    isBundle: true,
    selectionDimension: "post",
    keywords: ["ibps", "banking"],
    shortMeta: "IBPS • Banking • Select Post",
  },
  {
    officialName: "IBPS PO (Probationary Officer)",
    conductingBoard: "IBPS",
    category: "Banking",
    officialWebsiteUrl: "https://www.ibps.in/",
    isBundle: true,
    selectionDimension: "stage",
    post: "Probationary Officer",
    keywords: ["ibps po", "probationary officer"],
    shortMeta: "IBPS • PO • Prelims / Mains",
  },
  {
    officialName: "IBPS Clerk (CSA)",
    conductingBoard: "IBPS",
    category: "Banking",
    officialWebsiteUrl: "https://www.ibps.in/",
    isBundle: true,
    selectionDimension: "stage",
    post: "Clerk",
    keywords: ["ibps clerk", "ibps csa"],
    shortMeta: "IBPS • Clerk • Prelims / Mains",
  },
  {
    officialName: "SBI PO / Clerk Examination",
    conductingBoard: "SBI",
    category: "Banking",
    officialWebsiteUrl: "https://sbi.co.in/",
    isBundle: true,
    selectionDimension: "post",
    keywords: ["sbi", "state bank"],
    shortMeta: "SBI • Banking • Select Post",
  },
  {
    officialName: "SBI PO (Probationary Officer)",
    conductingBoard: "SBI",
    category: "Banking",
    officialWebsiteUrl: "https://sbi.co.in/",
    isBundle: true,
    selectionDimension: "stage",
    post: "Probationary Officer",
    keywords: ["sbi po"],
    shortMeta: "SBI • PO • Prelims / Mains",
  },
  {
    officialName: "SBI Clerk (Junior Associate)",
    conductingBoard: "SBI",
    category: "Banking",
    officialWebsiteUrl: "https://sbi.co.in/",
    isBundle: true,
    selectionDimension: "stage",
    post: "Clerk",
    keywords: ["sbi clerk", "junior associate"],
    shortMeta: "SBI • Clerk • Prelims / Mains",
  },
];

export interface ExamAmbiguityClassification {
  dimension: ExamSelectionDimension;
  needsSelection: boolean;
  reason: string;
}

/**
 * R7: Distinguish post, paper, stage, subject, and recruitment cycle ambiguity
 * so an explicit query (e.g. "Rajasthan Police Constable") is never forced through
 * unrelated post ambiguity (e.g. SI).
 */
export function classifyExamAmbiguity(input: {
  query?: string;
  post?: string;
  paper?: string;
  stage?: string;
  subject?: string;
  availablePosts?: string[];
  availablePapers?: string[];
  availableStages?: string[];
  availableSubjects?: string[];
  availableCycles?: number[];
}): ExamAmbiguityClassification {
  const posts = (input.availablePosts || []).filter(Boolean);
  const papers = (input.availablePapers || []).filter(Boolean);
  const stages = (input.availableStages || []).filter(Boolean);
  const subjects = (input.availableSubjects || []).filter(Boolean);
  const cycles = (input.availableCycles || []).filter((y) => Number.isInteger(y) && y >= 1990);

  if (posts.length > 1 && !String(input.post || "").trim()) {
    return { dimension: "post", needsSelection: true, reason: "Select a specific post before attaching credentials or documents." };
  }
  if (stages.length > 1 && !String(input.stage || "").trim()) {
    return { dimension: "stage", needsSelection: true, reason: "Select a specific examination stage/tier." };
  }
  if (papers.length > 1 && !String(input.paper || "").trim()) {
    return { dimension: "paper", needsSelection: true, reason: "Select a specific paper." };
  }
  if (subjects.length > 1 && !String(input.subject || "").trim()) {
    return { dimension: "subject", needsSelection: true, reason: "Select a specific subject for this paper." };
  }
  if (cycles.length > 1) {
    return { dimension: "cycle", needsSelection: true, reason: "Multiple recruitment cycles detected — choose the cycle year." };
  }
  return { dimension: "none", needsSelection: false, reason: "" };
}

export interface BilingualResearchQueryInput {
  query: string;
  boardName?: string;
  department?: string;
  post?: string;
  stage?: string;
  level?: string;
  paper?: string;
  paperRole?: string;
  subject?: string;
  officialYear?: number | null;
  maxQueries?: number;
}

/**
 * R6: Construct bounded, targeted bilingual (English + Hindi) official research queries
 * covering syllabus, examination scheme, detailed advertisement / notification, written exam
 * pattern, subject-specific syllabus, and revisions/corrigenda.
 */
export function buildBilingualExamResearchQueries(input: BilingualResearchQueryInput): string[] {
  const maxQueries = Math.max(1, Math.min(8, input.maxQueries ?? 6));
  const clean = (v?: string | null) => String(v || "").replace(/\s+/g, " ").trim();
  const baseQuery = clean(input.query);
  const parts: string[] = [];
  if (clean(input.boardName) && !baseQuery.toLowerCase().includes(clean(input.boardName).toLowerCase())) {
    parts.push(clean(input.boardName));
  }
  if (baseQuery) parts.push(baseQuery);
  const pushMissing = (val?: string | null) => {
    const s = clean(val);
    if (!s) return;
    const hay = parts.join(" ").toLowerCase();
    if (!hay.includes(s.toLowerCase())) parts.push(s);
  };
  pushMissing(input.department);
  pushMissing(input.post);
  pushMissing(input.level);
  pushMissing(input.stage);
  pushMissing(input.paper);
  pushMissing(input.subject);
  if (typeof input.officialYear === "number" && Number.isInteger(input.officialYear) && input.officialYear >= 1990) {
    pushMissing(String(input.officialYear));
  }
  const core = parts.join(" ").trim();
  if (!core) return [];

  const queries: string[] = [];
  const add = (q: string) => {
    const trimmed = q.replace(/\s+/g, " ").trim();
    if (trimmed && !queries.includes(trimmed)) queries.push(trimmed);
  };

  add(`${core} official syllabus exam scheme written exam pattern pdf`);
  add(`${core} detailed advertisement recruitment notification pdf`);
  if (clean(input.subject)) {
    add(`${core} ${clean(input.subject)} subject syllabus पाठ्यक्रम pdf`);
  }
  // Include alias expansion when applicable (e.g., First Grade <-> School Lecturer)
  const aliases = expandExamSearchTokens(core).filter((t) => t !== normalizeExamSearchQuery(core));
  if (aliases.length > 0) {
    add(`${aliases[0]} official syllabus notification scheme pdf`);
  }
  // Hindi bilingual research query (vigyapti / pathyakram / sanshodhan)
  add(`${core} विस्तृत विज्ञप्ति पाठ्यक्रम परीक्षा योजना लिखित परीक्षा पैटर्न`);
  add(`${core} corrigendum revised syllabus amendment शुद्धिपत्र संशोधित पाठ्यक्रम`);

  return queries.slice(0, maxQueries);
}

const GENERIC_HINT_MATCH_TOKENS = new Set([
  "grade", "level", "paper", "part", "step", "tier", "stage", "test", "exam", "general", "group",
]);

const BOARD_ONLY_HINT_TOKENS = new Set([
  "rpsc", "upsc", "ssc", "nta", "rssb", "rsmssb", "rrb", "ibps", "sbi", "cbse", "rbse", "bser",
  "rajasthan", "national", "india", "indian", "staff", "selection", "commission", "board",
  "public", "service", "exam", "exams", "examination", "recruitment", "official",
]);

export function matchOfficialRegistryHints(rawQuery: string, limit: number = 6): OfficialRegistryHint[] {
  const expanded = expandExamSearchTokens(rawQuery);
  if (expanded.length === 0) return [];
  const primary = expanded[0];
  const primaryTokens = primary
    .split(/[^\p{L}\p{M}\p{N}]+/u)
    .filter((t) => t.length >= 2 && !GENERIC_HINT_MATCH_TOKENS.has(t));
  const decisiveTokens = primaryTokens.filter((t) => !BOARD_ONLY_HINT_TOKENS.has(t));
  const scored: Array<{ score: number; hint: OfficialRegistryHint }> = [];

  const hasExplicitConstable = /\bconstable\b|कांस्टेबल/i.test(primary);
  const hasExplicitDriver = /\bdriver\b|चालक/i.test(primary);
  const hasExplicitBand = /\bband\b|बैंड/i.test(primary);
  const hasExplicitSi = /\b(si|sub\s*inspector)\b|उप\s*निरीक्षक|एसआई/i.test(primary);
  const hasExplicitEoRo = /\b(eo|ro|revenue\s*officer|executive\s*officer)\b|राजस्व\s*अधिकारी|अधिशासी\s*अधिकारी/i.test(primary);
  const hasExplicitPo = /\bpo\b|probationary\s*officer/i.test(primary);
  const hasExplicitClerk = /\bclerk\b|csa|junior\s*associate/i.test(primary);

  const tokenMatchesWord = (text: string, tok: string): boolean => {
    const words = text.toLowerCase().split(/[^\p{L}\p{M}\p{N}]+/u).filter(Boolean);
    return words.some((w) => w === tok || (tok.length >= 4 && w.startsWith(tok)));
  };

  for (const hint of OFFICIAL_EXAM_REGISTRY_HINTS) {
    const nameLower = hint.officialName.toLowerCase();
    const hintHaystack = `${nameLower} ${hint.post || ""} ${hint.keywords.join(" ")}`.toLowerCase();

    // R7: Do not surface generic bundle/other-post hints ahead of an explicit post query.
    if (hasExplicitConstable && !hasExplicitSi && hint.selectionDimension === "post" && nameLower.includes("constable / si")) {
      continue;
    }
    if (hasExplicitConstable && !hasExplicitDriver && nameLower.includes("constable driver")) {
      continue;
    }
    if (hasExplicitConstable && !hasExplicitBand && nameLower.includes("constable band")) {
      continue;
    }
    if (hasExplicitSi && !hasExplicitConstable && hint.selectionDimension === "post" && nameLower.includes("constable / si")) {
      continue;
    }
    if (hasExplicitEoRo && !(hint.post === "EO/RO" || /\beo\s*\/\s*ro\b|\brevenue\s+officer\b|\bexecutive\s+officer\b/i.test(hintHaystack))) {
      continue;
    }
    if ((hasExplicitPo || hasExplicitClerk) && !(hasExplicitPo && hasExplicitClerk) && hint.selectionDimension === "post" && nameLower.includes("po / clerk")) {
      continue;
    }

    // When decisive non-board qualifiers are present (e.g. "eo", "ro", "si", "ras", "patwar"),
    // NEVER boost unrelated exams solely because they share a board prefix like "rpsc".
    if (decisiveTokens.length > 0) {
      const matchedDecisive = decisiveTokens.some((tok) =>
        tokenMatchesWord(nameLower, tok) ||
        hint.keywords.some((kw) => tokenMatchesWord(kw, tok)) ||
        (hint.post ? tokenMatchesWord(hint.post, tok) : false)
      );
      if (!matchedDecisive) {
        continue;
      }
    }

    let score = 0;
    for (const term of expanded) {
      if (nameLower.includes(term)) score += 6;
      for (const kw of hint.keywords) {
        const kwClean = kw.toLowerCase().trim();
        if (BOARD_ONLY_HINT_TOKENS.has(kwClean) && decisiveTokens.length > 0) continue;
        if (term === kwClean) score += 12;
        else if (kwClean.length >= 3 && term.includes(kwClean)) score += 5;
        else if (term.length >= 3 && kwClean.includes(term)) score += 3;
      }
    }
    for (const tok of primaryTokens) {
      if (BOARD_ONLY_HINT_TOKENS.has(tok) && decisiveTokens.length > 0) continue;
      if (tokenMatchesWord(nameLower, tok)) score += 2;
      if (hint.keywords.some((kw) => tokenMatchesWord(kw, tok))) score += 2;
    }
    if (hint.post && primary.includes(hint.post.toLowerCase())) {
      score += 10;
    }
    if (hasExplicitEoRo && hint.post === "EO/RO") {
      score += 16;
    }
    if (score > 0) scored.push({ score, hint });
  }

  return scored
    .sort((a, b) => b.score - a.score)
    .slice(0, Math.max(1, limit))
    .map((s) => s.hint);
}

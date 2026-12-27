// ============================================================================
// Pack 21 R1: Board-Wise Dedicated Official Syllabus Discovery Adapters
// Checks each major Indian/Rajasthan exam board's actual official syllabus and
// notification listing pages first, ranks candidate PDFs with strict post/level/
// subject/department/edition-year discrimination, and passes every PDF through
// the BLIND officialDocGate before returning NEEDS_CONFIRM / NEEDS_SUBJECT.
// ============================================================================

import { Env } from "../types";
import {
  classifyFetchFailureReason,
  CopilotError,
  extractPaperNumbers,
  extractStageToken,
  FetchFailureReason,
  fetchOfficialUrlSafe,
  isAllowlistedOfficialHost,
  isAllowlistedOfficialUrl,
  MAX_PDF_BYTES,
  OFFICIAL_FETCH_TIMEOUT_MS,
  pickMoreSpecificFailureReason,
  sanitizeDisplayUrl,
  sha256Hex,
  stripDepartmentMentions,
  upgradeAllowlistedHttpToHttps,
  validatePdfBase64,
} from "./adminAiCopilot";
import {
  canonicalBoard,
  canonicalSubject,
  checkPreAiDenyList,
  detectKnownSubjects,
  detectPosts,
  extractDepartmentToken,
  extractPaperToken,
  extractQualificationLevel,
  isPrioritizedOfficialSyllabusUrl,
  OfficialDocGateResult,
  OfficialDocTargetExam,
  OfficialPdfClassifierFn,
  runOfficialDocGate,
} from "./officialDocGate";

export type BoardAdapterId =
  | "rpsc"
  | "rssb"
  | "raj_police"
  | "upsc"
  | "ssc"
  | "nta"
  | "nmc"
  | "rrb"
  | "ibps"
  | "sbi"
  | "rbse_reet"
  | "generic_official";

export interface OfficialBoardAdapter {
  id: BoardAdapterId;
  displayName: string;
  canonicalBoardId: string;
  officialHosts: readonly string[];
  listingUrls: readonly string[];
  matchKeywords: readonly RegExp[];
  boardPriorityScore?: (url: string, contextText: string, target: OfficialDocTargetExam) => number;
}

export interface BoardPdfLinkCandidate {
  url: string;
  fileName: string;
  anchorText?: string;
  contextText: string;
  cycleYear: number;
  isRevised: boolean;
  detectedSubjects: string[];
  detectedPaper: string;
  score: number;
}

export interface BoardSubPageCandidate {
  url: string;
  contextText: string;
  score: number;
}

export interface DiscoveryBudgetStats {
  listingFetches: number;
  docFetches: number;
  aiCalls: number;
  visitedCount: number;
  aborted: boolean;
  elapsedMs: number;
}

export class DiscoveryBudget {
  readonly maxListingFetches: number;
  readonly maxDocFetches: number;
  readonly maxAiCalls: number;
  readonly deadlineMs: number;
  readonly startedMs: number;
  readonly visitedUrls = new Set<string>();
  readonly abortController = new AbortController();
  listingFetches = 0;
  docFetches = 0;
  aiCalls = 0;

  constructor(opts?: {
    maxListingFetches?: number;
    maxDocFetches?: number;
    maxAiCalls?: number;
    totalBudgetMs?: number;
    startedMs?: number;
  }) {
    this.maxListingFetches = Math.max(1, opts?.maxListingFetches ?? DEFAULT_MAX_LISTING_PAGES + DEFAULT_MAX_SUBPAGES);
    this.maxDocFetches = Math.max(1, opts?.maxDocFetches ?? DEFAULT_MAX_CANDIDATE_PDFS);
    this.maxAiCalls = Math.max(0, opts?.maxAiCalls ?? DEFAULT_MAX_CANDIDATE_PDFS);
    this.startedMs = opts?.startedMs ?? Date.now();
    this.deadlineMs = this.startedMs + Math.max(500, opts?.totalBudgetMs ?? 12_000);
  }

  remainingMs(nowMs = Date.now()): number {
    return Math.max(0, this.deadlineMs - nowMs);
  }

  isExhausted(nowMs = Date.now()): boolean {
    if (this.abortController.signal.aborted || this.remainingMs(nowMs) <= 0) {
      if (!this.abortController.signal.aborted) this.abortController.abort();
      return true;
    }
    return false;
  }

  markVisited(url: string): boolean {
    const key = normalizeDiscoveryUrlKey(url);
    if (!key || this.visitedUrls.has(key)) return false;
    this.visitedUrls.add(key);
    return true;
  }

  canFetchListing(nowMs = Date.now()): boolean {
    return !this.isExhausted(nowMs) && this.listingFetches < this.maxListingFetches;
  }

  canFetchDoc(nowMs = Date.now()): boolean {
    return !this.isExhausted(nowMs) && this.docFetches < this.maxDocFetches;
  }

  canCallAi(nowMs = Date.now()): boolean {
    return !this.isExhausted(nowMs) && this.aiCalls < this.maxAiCalls;
  }

  stats(nowMs = Date.now()): DiscoveryBudgetStats {
    return {
      listingFetches: this.listingFetches,
      docFetches: this.docFetches,
      aiCalls: this.aiCalls,
      visitedCount: this.visitedUrls.size,
      aborted: this.abortController.signal.aborted,
      elapsedMs: Math.max(0, nowMs - this.startedMs),
    };
  }
}

function normalizeDiscoveryUrlKey(rawUrl: string): string {
  try {
    const u = new URL(rawUrl.trim());
    u.hash = "";
    u.hostname = u.hostname.toLowerCase();
    const sortedParams = Array.from(u.searchParams.entries()).sort(([a], [b]) => a.localeCompare(b));
    u.search = "";
    for (const [k, v] of sortedParams) u.searchParams.append(k, v);
    return u.toString().replace(/\/+$/, "");
  } catch {
    return rawUrl.trim().toLowerCase();
  }
}

export interface BoardAdapterDiscoveryResult {
  found: boolean;
  adapterId?: BoardAdapterId;
  adapterName?: string;
  recommendedPortalUrl?: string;
  pdfBytes?: Uint8Array;
  sha256?: string;
  fileName?: string;
  sourceUrl?: string;
  gateResult?: OfficialDocGateResult;
  needsSubjectResult?: OfficialDocGateResult;
  needsPaperResult?: OfficialDocGateResult;
  availableSubjects?: string[];
  availablePapers?: string[];
  budgetStats?: DiscoveryBudgetStats;
  failureReason?: FetchFailureReason;
  lastRejectReason?: string;
  attemptedUrls: string[];
}

const DEFAULT_ADAPTER_TIMEOUT_MS = 8_000;
const DEFAULT_MAX_LISTING_PAGES = 3;
const DEFAULT_MAX_SUBPAGES = 2;
const DEFAULT_MAX_CANDIDATE_PDFS = 3;

const TRAINING_TRAP_RE =
  /\b(training[\s_-]*course|basic[\s_-]*course|police[\s_-]*academy|induction[\s_-]*course|probationer|in[\s_-]*service[\s_-]*training)\b/i;

const REVISED_EDITION_RE =
  /\b(revis(?:ed|ion)|updated|modified|amended|new[\s_-]*syllabus|latest[\s_-]*syllabus)\b|संशोधित/i;

// R32: Include official recruitment/standing-order/notification-with-syllabus signals across ALL boards
// (never Rajasthan-only). Pre-AI deny rules (admit card, result, answer key, cutoff, press note,
// interview, physical/PET/PST, medical, DV, withdrawn/cancelled, training) still strictly block traps.
const SYLLABUS_CONTEXT_RE =
  /(?:^|[^a-z0-9\u0900-\u097f])(?:syllabus|syllabi|syallbus|curriculum|scheme|exam[\s_-]*pattern|detailed[\s_-]*syllabus|course[\s_-]*content|written[\s_-]*exam|standing[\s_-]*order|recruitment|bharti|vigyapti|advertisement|advt|notification|information[\s_-]*bulletin|brochure|pathyakram|पाठ्यक्रम|सिलेबस|परीक्षा[\s_-]*योजना|विज्ञप्ति|अधिसूचना|भर्ती)(?:$|[^a-z0-9\u0900-\u097f])/i;

const SUBPAGE_LINK_RE =
  /\b(syllabus|syllabi|curriculum|scheme|recruitment|notification|advt|advertisement|vigyapti|active[\s_-]*exam|examination|medical[\s_-]*ug|career|current[\s_-]*openings|vacancy|vacancies|download|downloads|circular|cet|reet|constable|cgl|ntpc)\b|पाठ्यक्रम|विज्ञप्ति/i;

const IGNORED_EXT_RE =
  /\.(png|jpe?g|gif|svg|webp|ico|css|js|woff2?|ttf|eot|zip|rar|7z|mp3|mp4|webm|avi|docx?|xlsx?|pptx?)(\?|$|#)/i;

const STOP_WORDS = new Set([
  "the",
  "and",
  "for",
  "with",
  "from",
  "exam",
  "examination",
  "recruitment",
  "bharti",
  "syllabus",
  "official",
  "latest",
  "new",
  "pdf",
  "paper",
  "prelims",
  "mains",
  "2020",
  "2021",
  "2022",
  "2023",
  "2024",
  "2025",
  "2026",
  "2027",
  "2028",
]);

export const OFFICIAL_BOARD_ADAPTERS: readonly OfficialBoardAdapter[] = [
  {
    id: "rpsc",
    displayName: "RPSC (Rajasthan Public Service Commission)",
    canonicalBoardId: "rpsc",
    officialHosts: ["rpsc.rajasthan.gov.in"],
    listingUrls: [
      "https://rpsc.rajasthan.gov.in/syllabus",
      "https://rpsc.rajasthan.gov.in/Static/Syllabus/",
    ],
    matchKeywords: [
      /\b(rpsc|rajasthan public service commission)\b/i,
      /\b(ras|rts|school lecturer|1st grade|2nd grade|assistant professor)\b/i,
      /आरपीएससी|राजस्थान लोक सेवा आयोग/i,
    ],
    boardPriorityScore: (url, contextText) => {
      let boost = 0;
      if (url.toLowerCase().includes("/static/syllabus/")) boost += 70;
      if (url.toLowerCase().includes("/syllabus")) boost += 30;
      if (/\b(college education|sanskrit education)\b/i.test(contextText)) boost += 15;
      return boost;
    },
  },
  {
    id: "rssb",
    displayName: "RSSB / RSMSSB (Rajasthan Staff Selection Board)",
    canonicalBoardId: "rssb",
    officialHosts: ["rssb.rajasthan.gov.in", "rsmssb.rajasthan.gov.in"],
    listingUrls: [
      "https://rssb.rajasthan.gov.in/syllabus",
      "https://rssb.rajasthan.gov.in/",
    ],
    matchKeywords: [
      /\b(rssb|rsmssb|rajasthan staff selection|rajasthan subordinate)\b/i,
      /\b(patwari|vdo|gram vikas|rajasthan ldc|cet graduation|cet senior secondary|cet 12th|lab assistant|junior accountant)\b/i,
      /कर्मचारी चयन बोर्ड|पटवारी|समान पात्रता परीक्षा/i,
    ],
    boardPriorityScore: (url, contextText) => {
      let boost = 0;
      if (url.toLowerCase().includes("/syllabus")) boost += 40;
      if (/\b(cet|patwari|vdo|ldc)\b/i.test(contextText)) boost += 20;
      return boost;
    },
  },
  {
    id: "raj_police",
    displayName: "Rajasthan Police",
    canonicalBoardId: "raj_police",
    officialHosts: ["police.rajasthan.gov.in"],
    listingUrls: [
      "https://police.rajasthan.gov.in/",
      "https://police.rajasthan.gov.in/Recruitment",
    ],
    matchKeywords: [
      /\b(rajasthan police|raj police|rprpb)\b/i,
      /राजस्थान पुलिस|पुलिस कांस्टेबल/i,
    ],
    boardPriorityScore: (_url, contextText) => {
      if (/\b(standing order|recruitment|bharti|constable)\b/i.test(contextText)) return 25;
      return 0;
    },
  },
  {
    id: "rbse_reet",
    displayName: "RBSE / REET (Board of Secondary Education Rajasthan)",
    canonicalBoardId: "reet",
    officialHosts: ["rajeduboard.rajasthan.gov.in", "education.rajasthan.gov.in"],
    listingUrls: [
      "https://rajeduboard.rajasthan.gov.in/",
      "https://education.rajasthan.gov.in/",
    ],
    matchKeywords: [
      /\b(reet|rtet|rbse|bser|board of secondary education rajasthan)\b/i,
      /रीट|माध्यमिक शिक्षा बोर्ड/i,
    ],
    boardPriorityScore: (_url, contextText) => {
      if (/\b(reet|rtet)\b/i.test(contextText)) return 40;
      return 0;
    },
  },
  {
    id: "upsc",
    displayName: "UPSC (Union Public Service Commission)",
    canonicalBoardId: "upsc",
    officialHosts: ["upsc.gov.in"],
    listingUrls: [
      "https://upsc.gov.in/examinations/active-exams",
      "https://upsc.gov.in/syllabus",
      "https://upsc.gov.in/",
    ],
    matchKeywords: [
      /\b(upsc|union public service commission|civil services examination|upsc cse|ias|cds|nda|capf)\b/i,
      /संघ लोक सेवा आयोग/i,
    ],
    boardPriorityScore: (url, contextText) => {
      let boost = 0;
      if (url.toLowerCase().includes("/syllabus") || url.toLowerCase().includes("/examinations/")) boost += 35;
      if (/\b(cse|civil services|preliminary|mains)\b/i.test(contextText)) boost += 20;
      return boost;
    },
  },
  {
    id: "ssc",
    displayName: "SSC (Staff Selection Commission)",
    canonicalBoardId: "ssc",
    officialHosts: ["ssc.gov.in", "ssc.nic.in"],
    listingUrls: [
      "https://ssc.gov.in/",
      "https://ssc.gov.in/home/syllabus",
      "https://ssc.gov.in/portal/notices",
    ],
    matchKeywords: [
      /\b(ssc|staff selection commission|ssc cgl|ssc chsl|ssc gd|ssc mts|ssc cpo|ssc je)\b/i,
      /कर्मचारी चयन आयोग/i,
    ],
    boardPriorityScore: (url) => (url.toLowerCase().includes("syllabus") ? 35 : 0),
  },
  {
    id: "nmc",
    displayName: "NMC (National Medical Commission)",
    canonicalBoardId: "nmc",
    officialHosts: ["www.nmc.org.in", "nmc.org.in"],
    listingUrls: [
      "https://www.nmc.org.in/information-desk/for-students-to-study-in-india/medical-ug/",
      "https://www.nmc.org.in/",
    ],
    matchKeywords: [
      /\b(nmc|national medical commission|neet|neet ug)\b/i,
    ],
    boardPriorityScore: (url, contextText) => {
      let boost = 0;
      if (url.toLowerCase().includes("medical-ug") || url.toLowerCase().includes("syllabus")) boost += 40;
      if (/\b(neet|ug|competency|syllabus)\b/i.test(contextText)) boost += 20;
      return boost;
    },
  },
  {
    id: "nta",
    displayName: "NTA (National Testing Agency)",
    canonicalBoardId: "nta",
    officialHosts: ["nta.ac.in", "jeemain.nta.nic.in", "neet.nta.nic.in", "exams.nta.ac.in"],
    listingUrls: [
      "https://nta.ac.in/",
      "https://jeemain.nta.nic.in/",
      "https://neet.nta.nic.in/",
    ],
    matchKeywords: [
      /\b(nta|national testing agency|jee|jee main|jee advanced|neet|cuet|ugc net)\b/i,
    ],
    boardPriorityScore: (url, contextText, target) => {
      const targetLower = `${target.examName || ""} ${target.boardName || ""}`.toLowerCase();
      let boost = 0;
      if (/\bjee\b/.test(targetLower) && url.toLowerCase().includes("jeemain.nta.nic.in")) boost += 55;
      if (/\bneet\b/.test(targetLower) && url.toLowerCase().includes("neet.nta.nic.in")) boost += 55;
      if (/\b(information bulletin|syllabus)\b/i.test(contextText)) boost += 25;
      return boost;
    },
  },
  {
    id: "rrb",
    displayName: "RRB (Railway Recruitment Board)",
    canonicalBoardId: "rrb",
    officialHosts: ["www.rrbcdg.gov.in", "rrbcdg.gov.in", "indianrailways.gov.in"],
    listingUrls: [
      "https://www.rrbcdg.gov.in/",
      "https://indianrailways.gov.in/",
    ],
    matchKeywords: [
      /\b(rrb|railway recruitment board|rrb ntpc|rrb alp|rrb group d|rrb je|railways?)\b/i,
      /रेलवे भर्ती बोर्ड/i,
    ],
    boardPriorityScore: (_url, contextText) => {
      if (/\b(cen|ntpc|alp|cbt|syllabus)\b/i.test(contextText)) return 25;
      return 0;
    },
  },
  {
    id: "ibps",
    displayName: "IBPS (Institute of Banking Personnel Selection)",
    canonicalBoardId: "ibps",
    officialHosts: ["www.ibps.in", "ibps.in"],
    listingUrls: [
      "https://www.ibps.in/",
      "https://www.ibps.in/career/",
    ],
    matchKeywords: [
      /\b(ibps|institute of banking personnel selection|ibps po|ibps clerk|ibps so|ibps rrb)\b/i,
    ],
    boardPriorityScore: (_url, contextText) => {
      if (/\b(crp|po|mt|clerk|notification|syllabus)\b/i.test(contextText)) return 25;
      return 0;
    },
  },
  {
    id: "sbi",
    displayName: "SBI Careers (State Bank of India)",
    canonicalBoardId: "sbi",
    officialHosts: ["sbi.bank.in", "sbi.co.in"],
    listingUrls: [
      "https://sbi.bank.in/web/careers",
      "https://sbi.bank.in/web/careers/current-openings",
      "https://sbi.co.in/web/careers",
    ],
    matchKeywords: [
      /\b(sbi|state bank of india|sbi po|sbi clerk|sbi so|junior associate)\b/i,
      /भारतीय स्टेट बैंक/i,
    ],
    boardPriorityScore: (url, contextText) => {
      let boost = 0;
      if (url.toLowerCase().includes("sbi.bank.in")) boost += 30;
      if (/\b(current-openings|careers)\b/i.test(url)) boost += 15;
      if (/\b(probationary|po\b|clerk|junior associate|advertisement)\b/i.test(contextText)) boost += 20;
      return boost;
    },
  },
];

export function getBoardAdapterById(id: string): OfficialBoardAdapter | null {
  const clean = String(id || "").trim().toLowerCase();
  return OFFICIAL_BOARD_ADAPTERS.find((a) => a.id === clean) || null;
}

export function resolveBoardAdaptersForExam(
  examName: string,
  boardName?: string,
  sourceUrls: string[] = []
): OfficialBoardAdapter[] {
  const combinedText = `${boardName || ""} ${examName || ""}`.trim();
  const boardOnlyText = String(boardName || "").trim();
  const normBoard = canonicalBoard(boardOnlyText) || canonicalBoard(combinedText);
  const posts = detectPosts(combinedText);
  const hosts = new Set<string>();

  for (const raw of sourceUrls) {
    try {
      const h = new URL(upgradeAllowlistedHttpToHttps(raw)).hostname.toLowerCase();
      if (h) hosts.add(h);
    } catch {
      // ignore invalid URL
    }
  }

  const scored: Array<{ adapter: OfficialBoardAdapter; score: number }> = [];
  for (const adapter of OFFICIAL_BOARD_ADAPTERS) {
    let score = 0;
    if (normBoard && adapter.canonicalBoardId === normBoard) {
      score += 200;
    }
    for (const h of hosts) {
      if (adapter.officialHosts.some((ah) => h === ah || h.endsWith(`.${ah}`))) {
        score += 180;
      }
    }
    for (const kw of adapter.matchKeywords) {
      if (boardOnlyText && kw.test(boardOnlyText)) score += 120;
      if (combinedText && kw.test(combinedText)) score += 60;
    }
    // Special joint NEET authority: include both NMC (UG syllabus) and NTA (NEET portal)
    if (posts.includes("neet")) {
      if (adapter.id === "nmc") score += 140;
      if (adapter.id === "nta") score += 130;
    }
    // For JEE, boost NTA and avoid NMC
    if (posts.includes("jee") && adapter.id === "nta") {
      score += 120;
    }
    if (score > 0) {
      scored.push({ adapter, score });
    }
  }

  return scored
    .sort((a, b) => b.score - a.score || a.adapter.id.localeCompare(b.adapter.id))
    .map((x) => x.adapter);
}

export function getBoardListingUrlsForTarget(
  target: OfficialDocTargetExam,
  explicitUrls: string[] = []
): string[] {
  const adapters = resolveBoardAdaptersForExam(target.examName, target.boardName, explicitUrls);
  const targetLower = `${target.examName || ""} ${target.boardName || ""}`.toLowerCase();
  const out: string[] = [];
  for (const adapter of adapters) {
    for (const url of adapter.listingUrls) {
      // Avoid fetching jeemain portal for NEET or neet portal for JEE
      if (adapter.id === "nta") {
        if (/\bneet\b/.test(targetLower) && url.includes("jeemain.nta.nic.in")) continue;
        if (/\bjee\b/.test(targetLower) && url.includes("neet.nta.nic.in")) continue;
      }
      if (!out.includes(url)) out.push(url);
    }
  }
  return out;
}

function stripTags(html: string): string {
  return html
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
    .replace(/<!--[\s\S]*?-->/g, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/&amp;/gi, "&")
    .replace(/&nbsp;/gi, " ")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/gi, "'")
    .replace(/\s+/g, " ")
    .trim();
}

function safeDecode(raw: string): string {
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}

function fileNameFromUrl(urlStr: string): string {
  try {
    const parsed = new URL(urlStr);
    const last = parsed.pathname.split("/").filter(Boolean).pop() || "";
    const decoded = safeDecode(last).replace(/[^\w.\-() ]+/g, "_").trim();
    if (decoded.toLowerCase().endsWith(".pdf")) return decoded.slice(0, 140);
    return decoded ? `${decoded.slice(0, 120)}.pdf` : "official-syllabus.pdf";
  } catch {
    return "official-syllabus.pdf";
  }
}

function extractCycleYear(text: string): number {
  let maxYear = 0;
  for (const m of text.matchAll(/\b(20[12]\d)\b/g)) {
    const y = Number.parseInt(m[1], 10);
    if (y > maxYear) maxYear = y;
  }
  return maxYear;
}

function tokenizeTarget(raw: string): string[] {
  const norm = String(raw || "")
    .normalize("NFC")
    .toLowerCase()
    .replace(/[^\p{L}\p{M}\p{N}]+/gu, " ")
    .trim();
  if (!norm) return [];
  return Array.from(
    new Set(norm.split(/\s+/).filter((t) => t.length >= 2 && !STOP_WORDS.has(t)))
  );
}

function resolveOfficialUrl(rawHref: string, baseUrl: string): URL | null {
  const cleaned = rawHref
    .replace(/&amp;/gi, "&")
    .replace(/ /g, "%20")
    .trim();
  if (!cleaned) return null;
  const lower = cleaned.toLowerCase();
  if (
    lower.startsWith("#") ||
    lower.startsWith("javascript:") ||
    lower.startsWith("mailto:") ||
    lower.startsWith("tel:") ||
    lower.startsWith("data:")
  ) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(cleaned, baseUrl);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
  if (parsed.protocol === "http:" && isAllowlistedOfficialHost(parsed.hostname)) {
    parsed.protocol = "https:";
  }
  parsed.hash = "";
  if (!isAllowlistedOfficialUrl(parsed.toString())) return null;
  return parsed;
}

function extractAnchorContext(html: string, startIdx: number, endIdx: number, anchorText: string): string {
  const lower = html.toLowerCase();
  for (const tag of ["tr", "li"]) {
    const openIdx = lower.lastIndexOf(`<${tag}`, startIdx);
    const closeBefore = lower.lastIndexOf(`</${tag}`, startIdx);
    if (openIdx >= 0 && openIdx > closeBefore && startIdx - openIdx < 1600) {
      const closeAfter = lower.indexOf(`</${tag}>`, endIdx);
      if (closeAfter > endIdx && closeAfter - openIdx < 2400) {
        return stripTags(html.slice(openIdx, closeAfter + tag.length + 3)).slice(0, 420);
      }
    }
  }
  const winStart = Math.max(0, startIdx - 140);
  const winEnd = Math.min(html.length, endIdx + 100);
  return `${anchorText} ${stripTags(html.slice(winStart, winEnd))}`.trim().slice(0, 420);
}

const WITHDRAWN_TRAP_RE =
  /(?:^|[^a-z0-9\u0900-\u097f])(?:withdrawn|cancell?ed|superseded|revoked|replaced[\s_-]*by|निरस्त|रद्द|वापस[\s_-]*लिया|अधिक्रमित)(?:$|[^a-z0-9\u0900-\u097f])/i;

function isConflictingLinkForTarget(
  combinedSignal: string,
  target: OfficialDocTargetExam
): boolean {
  const targetName = stripDepartmentMentions(String(target.examName || "").trim()) || String(target.examName || "").trim();
  const candStripped = stripDepartmentMentions(combinedSignal);
  const targetPosts = detectPosts(`${target.post || ""} ${targetName}`);
  const candPosts = detectPosts(combinedSignal);
  if (targetPosts.length > 0 && candPosts.length > 0) {
    const overlap = targetPosts.some((p) => candPosts.includes(p));
    if (!overlap) return true;
  }

  const targetLevel = extractQualificationLevel(target.level) || extractQualificationLevel(targetName);
  const candLevel = extractQualificationLevel(combinedSignal);
  if (targetLevel && candLevel && targetLevel !== candLevel) {
    return true;
  }

  const targetDept = extractDepartmentToken(target.department) || extractDepartmentToken(target.examName);
  const candDept = extractDepartmentToken(combinedSignal);
  if (targetDept && candDept && targetDept !== candDept) {
    return true;
  }

  const targetStage = extractStageToken(target.stage) || extractStageToken(target.examName);
  const candStage = extractStageToken(combinedSignal);
  if (targetStage && candStage && targetStage !== candStage) {
    return true;
  }

  const targetPaperNums = extractPaperNumbers(`${target.paper || ""} ${targetName}`);
  const targetPaper =
    (targetPaperNums.length === 1 ? targetPaperNums[0] : "") ||
    extractPaperToken(target.paper) ||
    (targetPaperNums.length > 1 ? "" : extractPaperToken(targetName));
  const candPaperNums = extractPaperNumbers(candStripped || combinedSignal);
  if (targetPaper && candPaperNums.length > 0 && !candPaperNums.includes(targetPaper)) {
    return true;
  }

  const explicitSub = canonicalSubject(target.subject);
  const nameSubs = detectKnownSubjects(target.examName);
  const targetSubs = explicitSub ? [explicitSub] : nameSubs;
  const candSubs = detectKnownSubjects(combinedSignal);
  if (targetSubs.length > 0 && candSubs.length > 0) {
    const overlap = targetSubs.some((ts) => candSubs.some((cs) => cs === ts || cs.includes(ts) || ts.includes(cs)));
    if (!overlap) return true;
  }

  return false;
}

export function extractBoardCandidateLinksFromHtml(
  rawHtml: string,
  pageUrl: string,
  target: OfficialDocTargetExam,
  adapter?: OfficialBoardAdapter | null
): {
  pdfCandidates: BoardPdfLinkCandidate[];
  subPageCandidates: BoardSubPageCandidate[];
  discoveredSubjects: string[];
} {
  if (!rawHtml || !pageUrl) {
    return { pdfCandidates: [], subPageCandidates: [], discoveredSubjects: [] };
  }
  let parsedBase: URL;
  try {
    parsedBase = new URL(pageUrl);
  } catch {
    return { pdfCandidates: [], subPageCandidates: [], discoveredSubjects: [] };
  }

  const targetTokens = tokenizeTarget(`${target.examName || ""} ${target.subject || ""} ${target.paper || ""}`);
  const targetPosts = detectPosts(`${target.post || ""} ${target.examName || ""}`);
  const targetLevel = extractQualificationLevel(target.level) || extractQualificationLevel(target.examName);
  const targetPaper = extractPaperToken(target.paper) || extractPaperToken(target.examName);
  const targetDept = extractDepartmentToken(target.department) || extractDepartmentToken(target.examName);
  const targetSub = canonicalSubject(target.subject) || detectKnownSubjects(target.examName)[0] || "";

  const pdfByUrl = new Map<string, BoardPdfLinkCandidate>();
  const subByUrl = new Map<string, BoardSubPageCandidate>();
  const subjectsFound = new Set<string>();

  const considerPdf = (rawHref: string, contextText: string, anchorText: string) => {
    const resolved = resolveOfficialUrl(rawHref, pageUrl);
    if (!resolved) return;
    if (IGNORED_EXT_RE.test(resolved.pathname + resolved.search)) return;
    const urlStr = resolved.toString();
    const fileName = fileNameFromUrl(urlStr);
    const decodedPath = safeDecode(resolved.pathname + resolved.search);
    // R6: Recognize both .pdf URLs and extensionless official document-delivery endpoints
    // (actual bytes are validated via %PDF- magic header before acceptance).
    const isPdfLink =
      /\.pdf(\?|$)/i.test(resolved.pathname) ||
      /\.pdf(\b|&|$)/i.test(resolved.search) ||
      /[?&](file|doc|document|download|pdf)=[^&]*\.pdf/i.test(resolved.search) ||
      /\/(getfile|downloadfile|downloadpdf|document\/view|attachment\/download)(\/|\?|$)/i.test(resolved.pathname + resolved.search);
    if (!isPdfLink) return;

    const combined = `${decodedPath} ${fileName} ${contextText}`;
    if (checkPreAiDenyList({ url: urlStr, fileName, linkText: anchorText || contextText }).denied) {
      return;
    }
    if (TRAINING_TRAP_RE.test(combined) || WITHDRAWN_TRAP_RE.test(combined)) {
      return;
    }

    const candSubjects = detectKnownSubjects(combined);
    for (const s of candSubjects) subjectsFound.add(s);

    if (isConflictingLinkForTarget(combined, target)) {
      return;
    }

    const hasSyllabusSignal = SYLLABUS_CONTEXT_RE.test(combined) || isPrioritizedOfficialSyllabusUrl(urlStr);
    if (!hasSyllabusSignal) return;

    const lowerCombined = combined.toLowerCase();
    const cycleYear = extractCycleYear(combined);
    const isRevised = REVISED_EDITION_RE.test(combined);
    const candPaper = extractPaperToken(combined);

    let score = 40;
    if (isPrioritizedOfficialSyllabusUrl(urlStr)) score += 60;
    if (SYLLABUS_CONTEXT_RE.test(anchorText || decodedPath)) score += 45;
    if (isRevised) score += 45;
    if (cycleYear >= 2020) {
      score += (cycleYear - 2019) * 12;
      if (target.officialYear && cycleYear === target.officialYear) score += 30;
    }

    for (const tok of targetTokens) {
      if (lowerCombined.includes(tok)) score += 25;
    }
    for (const p of targetPosts) {
      if (detectPosts(combined).includes(p)) score += 35;
    }
    if (targetLevel && extractQualificationLevel(combined) === targetLevel) score += 40;
    if (targetDept && extractDepartmentToken(combined) === targetDept) score += 40;
    if (targetPaper && candPaper === targetPaper) score += 40;
    if (targetSub && candSubjects.includes(targetSub)) score += 50;

    if (adapter?.boardPriorityScore) {
      score += adapter.boardPriorityScore(urlStr, contextText, target);
    }

    const prev = pdfByUrl.get(urlStr);
    if (!prev || score > prev.score) {
      pdfByUrl.set(urlStr, {
        url: urlStr,
        fileName,
        anchorText,
        contextText,
        cycleYear,
        isRevised,
        detectedSubjects: candSubjects,
        detectedPaper: candPaper,
        score,
      });
    }
  };

  const considerSubPage = (rawHref: string, contextText: string, anchorText: string) => {
    const resolved = resolveOfficialUrl(rawHref, pageUrl);
    if (!resolved) return;
    if (resolved.hostname.toLowerCase() !== parsedBase.hostname.toLowerCase()) return;
    if (IGNORED_EXT_RE.test(resolved.pathname + resolved.search)) return;
    if (/\.pdf(\?|$)/i.test(resolved.pathname)) return;
    const urlStr = resolved.toString();
    if (urlStr === pageUrl || resolved.pathname === "/" || resolved.pathname === "") return;
    const combined = `${safeDecode(resolved.pathname + resolved.search)} ${contextText}`;
    if (checkPreAiDenyList({ url: urlStr, linkText: anchorText || contextText }).denied) return;
    if (TRAINING_TRAP_RE.test(combined)) return;
    if (!SUBPAGE_LINK_RE.test(combined) && !isPrioritizedOfficialSyllabusUrl(urlStr)) return;
    if (isConflictingLinkForTarget(combined, target)) return;

    const lowerCombined = combined.toLowerCase();
    let score = 20;
    if (isPrioritizedOfficialSyllabusUrl(urlStr)) score += 45;
    if (SYLLABUS_CONTEXT_RE.test(combined)) score += 35;
    for (const tok of targetTokens) {
      if (lowerCombined.includes(tok)) score += 20;
    }
    if (adapter?.boardPriorityScore) {
      score += adapter.boardPriorityScore(urlStr, contextText, target);
    }
    const prev = subByUrl.get(urlStr);
    if (!prev || score > prev.score) {
      subByUrl.set(urlStr, { url: urlStr, contextText, score });
    }
  };

  let match: RegExpExecArray | null;
  const anchorRe = /<a\b[^>]*\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))[^>]*>([\s\S]*?)<\/a>/gi;
  while ((match = anchorRe.exec(rawHtml)) !== null) {
    const href = match[1] ?? match[2] ?? match[3] ?? "";
    const anchorText = stripTags(String(match[4] || ""));
    const startIdx = match.index ?? 0;
    const endIdx = startIdx + match[0].length;
    const contextText = extractAnchorContext(rawHtml, startIdx, endIdx, anchorText);
    considerPdf(href, contextText, anchorText);
    considerSubPage(href, contextText, anchorText);
  }

  const attrRe = /\b(?:data-href|data-url|data-file|data-pdf)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))/gi;
  while ((match = attrRe.exec(rawHtml)) !== null) {
    const href = match[1] ?? match[2] ?? match[3] ?? "";
    considerPdf(href, "", "");
  }

  const embedRe = /<(?:iframe|embed|object)\b[^>]*\b(?:src|data)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))[^>]*>/gi;
  while ((match = embedRe.exec(rawHtml)) !== null) {
    const href = match[1] ?? match[2] ?? match[3] ?? "";
    considerPdf(href, "", "");
  }

  const pdfCandidates = Array.from(pdfByUrl.values()).sort(
    (a, b) => b.score - a.score || b.cycleYear - a.cycleYear || a.url.localeCompare(b.url)
  );
  const subPageCandidates = Array.from(subByUrl.values()).sort(
    (a, b) => b.score - a.score || a.url.localeCompare(b.url)
  );

  return {
    pdfCandidates,
    subPageCandidates,
    discoveredSubjects: Array.from(subjectsFound),
  };
}

export async function listBoardListingPdfs(params: {
  adapter: OfficialBoardAdapter;
  fetchImpl?: typeof fetch;
  timeoutMs?: number;
  maxListingPages?: number;
}): Promise<{
  ok: boolean;
  attemptedUrls: string[];
  links: Array<{ url: string; fileName: string; title: string; cycleYear: number; listingUrl: string }>;
  failureReason?: FetchFailureReason;
}> {
  const fetchImpl = params.fetchImpl ?? fetch;
  const timeoutMs = params.timeoutMs ?? DEFAULT_ADAPTER_TIMEOUT_MS;
  const maxPages = params.maxListingPages ?? params.adapter.listingUrls.length;
  const attemptedUrls: string[] = [];
  const seen = new Map<string, { url: string; fileName: string; title: string; cycleYear: number; listingUrl: string }>();
  let bestFailure: FetchFailureReason | undefined;
  let fetchedAnyHtml = false;

  for (const listingUrl of params.adapter.listingUrls.slice(0, maxPages)) {
    attemptedUrls.push(listingUrl);
    try {
      const doc = await fetchOfficialUrlSafe(listingUrl, fetchImpl, timeoutMs);
      if (doc.kind !== "html" || !doc.rawHtml) continue;
      fetchedAnyHtml = true;
      const extracted = extractBoardCandidateLinksFromHtml(
        doc.rawHtml,
        doc.finalUrl,
        { examName: params.adapter.displayName, boardName: params.adapter.displayName },
        params.adapter
      );
      for (const cand of extracted.pdfCandidates) {
        if (!seen.has(cand.url)) {
          seen.set(cand.url, {
            url: cand.url,
            fileName: cand.fileName,
            title: cand.anchorText || cand.contextText || cand.fileName,
            cycleYear: cand.cycleYear,
            listingUrl: doc.finalUrl,
          });
        }
      }
    } catch (err) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
    }
  }

  return {
    ok: fetchedAnyHtml,
    attemptedUrls,
    links: Array.from(seen.values()),
    failureReason: fetchedAnyHtml ? undefined : bestFailure || "network_error",
  };
}

export async function discoverSyllabusFromBoardAdapter(params: {
  env: Env;
  targetExam: OfficialDocTargetExam;
  explicitUrls?: string[];
  fetchImpl?: typeof fetch;
  nowMs?: number;
  classifier?: OfficialPdfClassifierFn;
  timeoutMs?: number;
  maxListingPages?: number;
  maxCandidatePdfs?: number;
  budget?: DiscoveryBudget;
}): Promise<BoardAdapterDiscoveryResult> {
  const attemptedUrls: string[] = [];
  const fetchImpl = params.fetchImpl ?? fetch;
  const nowMs = params.nowMs ?? Date.now();
  const timeoutMs = params.timeoutMs ?? DEFAULT_ADAPTER_TIMEOUT_MS;
  const maxListingPages = params.maxListingPages ?? DEFAULT_MAX_LISTING_PAGES;
  const maxCandidatePdfs = params.maxCandidatePdfs ?? DEFAULT_MAX_CANDIDATE_PDFS;
  const budget =
    params.budget ??
    new DiscoveryBudget({
      maxListingFetches: maxListingPages + DEFAULT_MAX_SUBPAGES,
      maxDocFetches: maxCandidatePdfs,
      maxAiCalls: maxCandidatePdfs,
      totalBudgetMs: Math.max(timeoutMs * 2, 12_000),
      startedMs: Date.now(),
    });

  const adapters = resolveBoardAdaptersForExam(
    params.targetExam.examName,
    params.targetExam.boardName,
    params.explicitUrls || []
  );
  if (adapters.length === 0) {
    // R8: Reusable discovery path for allowlisted non-adapter official authorities (e.g. UPPSC, BPSC, MPSC, etc.)
    // Strictly limited to already-allowlisted official URLs — zero blanket allowlist expansion.
    const validExplicit = Array.from(
      new Set(
        (params.explicitUrls || [])
          .map((u) => sanitizeDisplayUrl(upgradeAllowlistedHttpToHttps(u)))
          .filter((u) => u && isAllowlistedOfficialUrl(u))
      )
    ).slice(0, maxListingPages);
    if (validExplicit.length === 0) {
      return { found: false, attemptedUrls, budgetStats: budget.stats() };
    }
    const hosts = Array.from(
      new Set(
        validExplicit
          .map((u) => {
            try {
              return new URL(u).hostname.toLowerCase();
            } catch {
              return "";
            }
          })
          .filter(Boolean)
      )
    );
    adapters.push({
      id: "generic_official",
      displayName: String(params.targetExam.boardName || hosts[0] || "Official Authority").trim(),
      canonicalBoardId: canonicalBoard(params.targetExam.boardName || hosts[0] || ""),
      officialHosts: hosts,
      listingUrls: validExplicit,
      matchKeywords: [],
    });
  }

  const primaryAdapter = adapters[0];
  const recommendedPortalUrl = primaryAdapter.listingUrls[0] || "";
  const listingCandidates: Array<{ url: string; adapter: OfficialBoardAdapter }> = [];
  const seenListing = new Set<string>();
  const targetLower = `${params.targetExam.examName || ""} ${params.targetExam.boardName || ""}`.toLowerCase();

  for (const adapter of adapters) {
    for (const url of adapter.listingUrls) {
      if (adapter.id === "nta") {
        if (/\bneet\b/.test(targetLower) && url.includes("jeemain.nta.nic.in")) continue;
        if (/\bjee\b/.test(targetLower) && url.includes("neet.nta.nic.in")) continue;
      }
      const key = normalizeDiscoveryUrlKey(url);
      if (!seenListing.has(key)) {
        seenListing.add(key);
        listingCandidates.push({ url, adapter });
      }
    }
  }

  let bestFailure: FetchFailureReason | undefined;
  let lastRejectReason = "";
  const discoveredSubjects = new Set<string>();
  const discoveredPapers = new Set<string>();

  const perRequestTimeout = () => {
    const rem = budget.remainingMs();
    return rem >= 300 ? Math.min(timeoutMs, rem) : 0;
  };

  const evaluatePrefetchedPdf = async (
    fetchedPdf: Awaited<ReturnType<typeof fetchOfficialUrlSafe>>,
    adapter: OfficialBoardAdapter,
    fileNameHint?: string
  ): Promise<BoardAdapterDiscoveryResult | null> => {
    if (!budget.canCallAi()) return null;
    if (fetchedPdf.kind !== "pdf" || !fetchedPdf.pdfBase64) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "non_pdf_html");
      return null;
    }
    if (checkPreAiDenyList({ url: fetchedPdf.finalUrl, fileName: fileNameHint }).denied) {
      return null;
    }
    // Deduplicate final URL if distinct from the already-visited entry URL, without dropping direct PDFs.
    budget.markVisited(fetchedPdf.finalUrl);
    const validated = await validatePdfBase64(fetchedPdf.pdfBase64);
    if (validated.bytes.byteLength > MAX_PDF_BYTES) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "too_large");
      return null;
    }
    const gateTimeout = perRequestTimeout();
    if (gateTimeout === 0) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "timeout");
      return null;
    }
    const fName = fileNameHint || fileNameFromUrl(fetchedPdf.finalUrl);
    budget.aiCalls++;
    const gateRes = await runOfficialDocGate({
      env: params.env,
      pdfBytes: validated.bytes,
      targetExam: params.targetExam,
      sourceUrl: fetchedPdf.finalUrl,
      fileName: fName,
      fetchImpl,
      nowMs,
      timeoutMs: gateTimeout,
      classifier: params.classifier,
    });

    if (gateRes.decision === "NEEDS_CONFIRM") {
      return {
        found: true,
        adapterId: adapter.id,
        adapterName: adapter.displayName,
        recommendedPortalUrl,
        pdfBytes: validated.bytes,
        sha256: validated.sha256,
        fileName: fName,
        sourceUrl: fetchedPdf.finalUrl,
        gateResult: gateRes,
        budgetStats: budget.stats(),
        attemptedUrls,
      };
    }
    if (gateRes.decision === "NEEDS_SUBJECT") {
      return {
        found: false,
        adapterId: adapter.id,
        adapterName: adapter.displayName,
        recommendedPortalUrl,
        needsSubjectResult: gateRes,
        availableSubjects: Array.from(discoveredSubjects),
        budgetStats: budget.stats(),
        failureReason: "needs_subject",
        lastRejectReason: gateRes.reason,
        attemptedUrls,
      };
    }
    if (gateRes.decision === "NEEDS_PAPER") {
      for (const p of gateRes.availablePapers || []) discoveredPapers.add(p);
      return {
        found: false,
        adapterId: adapter.id,
        adapterName: adapter.displayName,
        recommendedPortalUrl,
        needsPaperResult: gateRes,
        availablePapers: Array.from(discoveredPapers),
        budgetStats: budget.stats(),
        failureReason: "doc_gate_rejected",
        lastRejectReason: gateRes.reason,
        attemptedUrls,
      };
    }
    bestFailure = pickMoreSpecificFailureReason(bestFailure, "doc_gate_rejected");
    lastRejectReason = gateRes.reason || lastRejectReason;
    return null;
  };

  const tryEvaluatePdfUrl = async (
    pdfUrl: string,
    adapter: OfficialBoardAdapter,
    fileNameHint?: string
  ): Promise<BoardAdapterDiscoveryResult | null> => {
    if (!budget.canFetchDoc() || !budget.canCallAi()) return null;
    const reqTimeout = perRequestTimeout();
    if (reqTimeout === 0) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "timeout");
      return null;
    }
    if (checkPreAiDenyList({ url: pdfUrl, fileName: fileNameHint }).denied) return null;
    if (!budget.markVisited(pdfUrl)) return null;
    budget.docFetches++;
    attemptedUrls.push(pdfUrl);

    try {
      const fetchedPdf = await fetchOfficialUrlSafe(pdfUrl, fetchImpl, reqTimeout);
      return await evaluatePrefetchedPdf(fetchedPdf, adapter, fileNameHint);
    } catch (err: any) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
      if (err instanceof CopilotError && err.message && !lastRejectReason) {
        lastRejectReason = err.message;
      }
      return null;
    }
  };

  // Bounded concurrent fetch for primary listing pages (concurrency = 2) to prevent sequential timeout multiplication.
  const primaryBatch = listingCandidates.slice(0, maxListingPages);
  const fetchedListings: Array<{
    adapter: OfficialBoardAdapter;
    doc: Awaited<ReturnType<typeof fetchOfficialUrlSafe>>;
  }> = [];
  for (let i = 0; i < primaryBatch.length; i += 2) {
    if (!budget.canFetchListing()) break;
    const chunk = primaryBatch.slice(i, i + 2).filter((item) => budget.markVisited(item.url));
    if (chunk.length === 0) continue;
    const settled = await Promise.all(
      chunk.map(async (item) => {
        if (!budget.canFetchListing()) return null;
        budget.listingFetches++;
        attemptedUrls.push(item.url);
        try {
          const doc = await fetchOfficialUrlSafe(item.url, fetchImpl, perRequestTimeout());
          return { adapter: item.adapter, doc };
        } catch (err: any) {
          bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
          return null;
        }
      })
    );
    for (const s of settled) {
      if (s) fetchedListings.push(s);
    }
  }

  for (const { doc, adapter } of fetchedListings) {
    if (!budget.canCallAi()) break;

    if (doc.kind === "pdf" && doc.pdfBase64) {
      // R9: Reuse the already-retrieved PDF bytes directly instead of re-fetching or dropping on markVisited!
      try {
        const hit = await evaluatePrefetchedPdf(doc, adapter);
        if (hit) return hit;
      } catch (err: any) {
        bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
        if (err instanceof CopilotError && err.message && !lastRejectReason) {
          lastRejectReason = err.message;
        }
      }
      continue;
    }
    if (doc.kind !== "html" || !doc.rawHtml) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "non_pdf_html");
      continue;
    }

    const extracted = extractBoardCandidateLinksFromHtml(
      doc.rawHtml,
      doc.finalUrl,
      params.targetExam,
      adapter
    );
    for (const s of extracted.discoveredSubjects) discoveredSubjects.add(s);

    for (const cand of extracted.pdfCandidates.slice(0, maxCandidatePdfs)) {
      if (!budget.canFetchDoc()) break;
      const hit = await tryEvaluatePdfUrl(cand.url, adapter, cand.fileName);
      if (hit) return hit;
    }

    // 1-hop subpage traversal if direct listing PDFs did not succeed
    for (const sub of extracted.subPageCandidates.slice(0, DEFAULT_MAX_SUBPAGES)) {
      if (!budget.canFetchDoc() || !budget.canFetchListing()) break;
      if (!budget.markVisited(sub.url)) continue;
      budget.listingFetches++;
      attemptedUrls.push(sub.url);
      try {
        const subDoc = await fetchOfficialUrlSafe(sub.url, fetchImpl, perRequestTimeout());
        if (subDoc.kind === "pdf" && subDoc.pdfBase64) {
          const hit = await evaluatePrefetchedPdf(subDoc, adapter);
          if (hit) return hit;
          continue;
        }
        if (subDoc.kind === "html" && subDoc.rawHtml) {
          const subExtracted = extractBoardCandidateLinksFromHtml(
            subDoc.rawHtml,
            subDoc.finalUrl,
            params.targetExam,
            adapter
          );
          for (const s of subExtracted.discoveredSubjects) discoveredSubjects.add(s);
          for (const cand of subExtracted.pdfCandidates.slice(0, maxCandidatePdfs)) {
            if (!budget.canFetchDoc()) break;
            const hit = await tryEvaluatePdfUrl(cand.url, adapter, cand.fileName);
            if (hit) return hit;
          }
        }
      } catch (err: any) {
        bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
      }
    }
  }

  return {
    found: false,
    adapterId: primaryAdapter.id,
    adapterName: primaryAdapter.displayName,
    recommendedPortalUrl,
    availableSubjects: Array.from(discoveredSubjects),
    availablePapers: Array.from(discoveredPapers),
    budgetStats: budget.stats(),
    failureReason: bestFailure || "non_pdf_html",
    lastRejectReason: lastRejectReason || undefined,
    attemptedUrls,
  };
}

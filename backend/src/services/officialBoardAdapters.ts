// ============================================================================
// Pack 21 R1: Board-Wise Dedicated Official Syllabus Discovery Adapters
// Checks each major Indian/Rajasthan exam board's actual official syllabus and
// notification listing pages first, ranks candidate PDFs with strict post/level/
// subject/department/edition-year discrimination, and passes every PDF through
// the BLIND officialDocGate before returning NEEDS_CONFIRM / NEEDS_SUBJECT.
// ============================================================================

import { Env } from "../types";
import { expandExamSearchTokens } from "./examDiscoveryBudget";
import { collectSyllabusRestrictions, postScopeVariants } from "./officialSyllabusVerification";
import {
  classifyFetchFailureReason,
  CopilotError,
  extractPaperNumbers,
  extractStageToken,
  FetchFailureReason,
  fetchOfficialUrlSafe,
  isAllowlistedOfficialHost,
  isAllowlistedOfficialUrl,
  isDelegatedOfficialCdnUrl,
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
  isOfficialVerifierFailure,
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
  detectedLanguage?: "hindi" | "english" | "";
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

/** Public JSON feeds are discovery sources, not human-facing portal recovery pages. */
export function isMachineListingUrl(url: string): boolean {
  try { return /^\/(?:api|cms)\//i.test(new URL(url).pathname); }
  catch { return false; }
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
  listingPaperChoices?: string[];
  listingStageChoices?: string[];
  listingCycleYear?: number;
  providerFailure?: OfficialDocGateResult;
  reviewCandidate?: { sourceUrl: string; listingUrl: string; sha256: string; sizeBytes: number; reason: string; gateResult: OfficialDocGateResult };
  availableSubjects?: string[];
  availablePapers?: string[];
  candidateMatches?: Array<{ url: string; fileName?: string; reason?: string; scopeTitle?: string }>;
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
  /(?:^|[^a-z0-9\u0900-\u097f])(?:syllabus|syllabi|syallbus|curriculum|scheme|exam[\s_-]*pattern|detailed[\s_-]*syllabus|course[\s_-]*content|written[\s_-]*exam|standing[\s_-]*order|recruitment|bharti|vigyapti|advertisement|advt|notification|exam(?:ination)?[\s_-]*notice|notice[\s_-]*[eh]\.pdf|information[\s_-]*bulletin|brochure|pathyakram|पाठ्यक्रम|सिलेबस|परीक्षा[\s_-]*योजना|विज्ञप्ति|अधिसूचना|भर्ती)(?:$|[^a-z0-9\u0900-\u097f])/i;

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
      "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL",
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
      // Public, unauthenticated feed used by the issuer's own recruitment listing.
      "https://police.rajasthan.gov.in/cms/recruitments?sort%5B0%5D=id%3Adesc&pagination%5Bpage%5D=1&pagination%5BpageSize%5D=100&populate=*&locale=hi",
      "https://police.rajasthan.gov.in/portal/RecruitmentsResults",
      "https://police.rajasthan.gov.in/",
      "https://police.rajasthan.gov.in/portal/JoinTheForce",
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
    officialHosts: ["upsc.gov.in", "www.upsc.gov.in"],
    listingUrls: [
      "https://www.upsc.gov.in/previous-exam-details/",
      "https://www.upsc.gov.in/active-examinations/",
      "https://upsc.gov.in/examinations/active-exams",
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
      "https://ssc.gov.in/api/general-website/portal/notice-boards?page=1&limit=100&contentType=notice-boards&key=createdAt&order=DESC&isAttachment=true&language=english&attributes=id,headline,examId,startDate",
      "https://ssc.gov.in/portal/notices",
      "https://ssc.gov.in/for-candidates/syllabus",
      "https://ssc.gov.in/home/syllabus",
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
    displayName: "NTA / JEE Official Portals",
    canonicalBoardId: "nta",
    officialHosts: ["nta.ac.in", "jeemain.nta.nic.in", "jeeadv.ac.in", "neet.nta.nic.in", "exams.nta.ac.in"],
    listingUrls: [
      "https://jeemain.nta.nic.in/",
      "https://neet.nta.nic.in/",
      "https://jeeadv.ac.in/",
      "https://nta.ac.in/",
    ],
    matchKeywords: [
      /\b(nta|national testing agency|jee|jee main|jee adv(?:ance|anced)?|neet|cuet|ugc net)\b/i,
    ],
    boardPriorityScore: (url, contextText, target) => {
      const targetLower = `${target.examName || ""} ${target.boardName || ""}`.toLowerCase();
      let urlHost = "";
      try { urlHost = new URL(url).hostname.toLowerCase(); } catch { urlHost = ""; }
      const matchesHost = (d: string) => urlHost === d || urlHost.endsWith("." + d);
      const isJeeAdv = /\bjee\s*adv(?:ance|anced)?\b/.test(targetLower);
      let boost = 0;
      if (isJeeAdv) {
        if (matchesHost("jeeadv.ac.in")) boost += 95;
        if (matchesHost("jeemain.nta.nic.in")) boost -= 80;
      } else if (/\bjee\b/.test(targetLower)) {
        if (matchesHost("jeemain.nta.nic.in")) boost += 95;
        if (matchesHost("jeeadv.ac.in")) boost -= 80;
      }
      if (/\bneet\b/.test(targetLower) && matchesHost("neet.nta.nic.in")) boost += 95;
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
  const combinedText = `${boardName || ""} ${examName || ""} ${expandExamSearchTokens(examName || "").join(" ")}`.trim();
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

  const isSpecificStateSsc =
    /\b(hssc|jssc|bssc|ossc|uksssc|upsssc|haryana staff selection|jharkhand staff selection)\b/i.test(combinedText) ||
    /(हरियाणा|झारखंड|बिहार|उत्तराखंड|उत्तर प्रदेश)\s*कर्मचारी\s*चयन/i.test(combinedText);
  const scored: Array<{ adapter: OfficialBoardAdapter; score: number }> = [];
  for (const adapter of OFFICIAL_BOARD_ADAPTERS) {
    const jointNeet = posts.includes("neet") && (normBoard === "nta" || normBoard === "nmc")
      && (adapter.id === "nta" || adapter.id === "nmc");
    if (normBoard && adapter.canonicalBoardId !== normBoard && !jointNeet) continue;
    if (adapter.canonicalBoardId === "ssc" && isSpecificStateSsc) continue;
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
        const isJeeAdv = /\bjee\s*adv(?:ance|anced)?\b/.test(targetLower);
        if (!isJeeAdv && url.includes("jeeadv.ac.in")) continue;
        if (isJeeAdv && (url.includes("jeemain.nta.nic.in") || url.includes("neet.nta.nic.in") || url.includes("nta.ac.in"))) continue;
        if (/\bneet\b/.test(targetLower) && (url.includes("jeemain.nta.nic.in") || url.includes("jeeadv.ac.in"))) continue;
        if (/\bjee\b/.test(targetLower) && !isJeeAdv && url.includes("neet.nta.nic.in")) continue;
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

/**
 * Listing rows often include a publication date preceding the examination title.
 * Prefer an explicitly labelled examination/recruitment year over that date.
 * Otherwise retain the existing year heuristic; content verification is authoritative.
 */
function extractListedExamYear(context: string): number {
  const years = new Set(Array.from(context.matchAll(/(?:\b(?:exam(?:ination)?|recruitment)|भर्ती(?:\s*वर्ष)?|परीक्षा(?:\s*वर्ष)?)[\s,:._–—-]*(20[12]\d)\b/giu), m => Number(m[1])));
  return years.size === 1 ? [...years][0] : 0;
}

function tokenizeTarget(raw: string): string[] {
  const norm = String(raw || "")
    .normalize("NFC")
    .toLowerCase()
    .replace(/\b(group|paper|part|tier|stage|grade)\s+ii\s*a\b/g, "$1 2a")
    .replace(/\b(group|paper|part|tier|stage|grade)\s+iia\b/g, "$1 2a")
    .replace(/\b(group|paper|part|tier|stage|grade)\s+iv\b/g, "$1 4")
    .replace(/\b(group|paper|part|tier|stage|grade)\s+iii\b/g, "$1 3")
    .replace(/\b(group|paper|part|tier|stage|grade)\s+ii\b/g, "$1 2")
    .replace(/\b(group|paper|part|tier|stage|grade)\s+i\b/g, "$1 1")
    .replace(/[^\p{L}\p{M}\p{N}]+/gu, " ")
    .trim();
  if (!norm) return [];
  return Array.from(
    new Set(norm.split(/\s+/).filter((t) => (t.length >= 2 || /^\d$/.test(t)) && !STOP_WORDS.has(t)))
  );
}

function tokenMatchesWholeWord(lowerText: string, token: string): boolean {
  if (!token) return false;
  if (token.length <= 4 || /^\d+[a-z]?$/.test(token)) {
    const escaped = token.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    return new RegExp(`(?:^|[^\\p{L}\\p{N}])${escaped}(?:$|[^\\p{L}\\p{N}])`, "iu").test(lowerText);
  }
  return lowerText.includes(token);
}

function detectExplicitEditionLanguage(urlOrPrimary: string, fallbackContext = ""): "hindi" | "english" | "" {
  const check = (text: string): "hindi" | "english" | "" => {
    const s = String(text || "").toLowerCase();
    const isHindi =
      /\b(hindi\s*version|in\s*hindi|notice[\s_-]*h\.pdf|[\s_-]h\.pdf|[\s_-]hindi[\s_-]|[\s_-]hin[\s_-]|\(hindi\))\b/i.test(s) ||
      /हिन्दी|हिंदी/.test(text);
    const isEnglish =
      /\b(english\s*version|in\s*english|notice[\s_-]*e\.pdf|[\s_-]e\.pdf|[\s_-]english[\s_-]|[\s_-]engl?[\s_-]|\(english\))\b/i.test(s);
    if (isHindi && !isEnglish) return "hindi";
    if (isEnglish && !isHindi) return "english";
    return "";
  };
  const fromPrimary = check(urlOrPrimary);
  if (fromPrimary) return fromPrimary;
  return fallbackContext ? check(fallbackContext) : "";
}

const NON_SYLLABUS_NOTICE_PENALTY_RE =
  /(?:^|[^a-z0-9])(?:scribe|corrigendum|addendum|errata|e-?summon|time[\s_-]*table|windowcaf|name[\s_-]*list|roll[\s_-]*list)(?:$|[^a-z0-9])/i;

function normalizeGroupOrdinals(raw: string): string {
  return String(raw || "")
    .toLowerCase()
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+ii[\s\-_]*a\b/g, "$1$2 2a")
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+iia\b/g, "$1$2 2a")
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+iv\b/g, "$1$2 4")
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+iii\b/g, "$1$2 3")
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+ii\b/g, "$1$2 2")
    .replace(/(^|[^a-z0-9])(group|paper|part|tier|stage|grade)[\s\-_]+i\b/g, "$1$2 1");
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

// A generic button caption must not hide the actual document title.
function documentLabel(anchor: string, context: string): string {
  return !anchor || /^(?:download|view|pdf|open|click here|download pdf)$/i.test(anchor.trim())
    ? context : anchor;
}

function extractAnchorContext(html: string, lower: string, startIdx: number, endIdx: number, anchorText: string): string {
  for (const tag of ["tr", "li"]) {
    const openIdx = lower.lastIndexOf(`<${tag}`, startIdx);
    const closeBefore = lower.lastIndexOf(`</${tag}`, startIdx);
    if (openIdx >= 0 && openIdx > closeBefore && startIdx - openIdx < 1600) {
      const closeAfter = lower.indexOf(`</${tag}>`, endIdx);
      if (closeAfter >= endIdx && closeAfter - openIdx < 2400) {
        const rowText = stripTags(html.slice(openIdx, closeAfter + tag.length + 3));
        if (tag === "tr") {
          // Official syllabus tables often put the examination/stage in a
          // preceding full-width header row, with icon-only links beneath it.
          // Limit to the current table and a bounded window of preceding rows.
          const tableStart = lower.lastIndexOf("<table", openIdx);
          const tableEnd = lower.lastIndexOf("</table", openIdx);
          if (tableStart > tableEnd) {
            const preceding = html.slice(Math.max(tableStart, openIdx - 20_000), openIdx);
            const headings = [...preceding.matchAll(/<tr\b[^>]*>\s*<(?:td|th)\b[^>]*\bcolspan\s*=\s*["']?\d+["']?[^>]*>([\s\S]*?)<\/(?:td|th)>\s*<\/tr>/gi)];
            const latest = headings.at(-1);
            if (latest && !/<a\b/i.test(latest[1])) {
              const title = stripTags(latest[1]).slice(0, 170);
              if (/\b(?:exam(?:ination)?|group|recruitment|syllabus)\b|परीक्षा|पाठ्यक्रम/iu.test(title)) {
                return (title + " " + rowText).slice(0, 520);
              }
            }
          }
        }
        return rowText.slice(0, 520);
      }
    }
  }
  // Support modern card/row layouts (e.g. RPSC <div class='release-row'> where title precedes download icon anchor).
  const rowMarkerIdx = lower.lastIndexOf("release-row", startIdx);
  if (rowMarkerIdx >= 0 && startIdx - rowMarkerIdx < 1400) {
    const divStart = lower.lastIndexOf("<div", rowMarkerIdx);
    const nextRowIdx = lower.indexOf("release-row", endIdx);
    const sliceStart = divStart >= 0 ? divStart : rowMarkerIdx;
    const sliceEnd = nextRowIdx > endIdx ? Math.min(html.length, nextRowIdx) : Math.min(html.length, endIdx + 120);
    if (sliceEnd > sliceStart && sliceEnd - sliceStart < 2400) {
      const cardText = stripTags(html.slice(sliceStart, sliceEnd)).slice(0, 520);
      if (cardText) return `${anchorText} ${cardText}`.trim().slice(0, 520);
    }
  }
  // Fallback when anchor is not inside <tr>, <li>, or <div class='release-row'>:
  // clamp strictly between neighboring sibling </a> and <a tags so words like "Withdrawn"
  // on an adjacent link NEVER bleed into this candidate's context!
  const prevAnchorClose = lower.lastIndexOf("</a>", startIdx);
  const nextAnchorOpen = lower.indexOf("<a", endIdx);
  const winStart = Math.max(prevAnchorClose >= 0 ? prevAnchorClose + 4 : 0, Math.max(0, startIdx - 140));
  const winEnd = Math.min(nextAnchorOpen >= 0 ? nextAnchorOpen : html.length, Math.min(html.length, endIdx + 100));
  return `${anchorText} ${stripTags(html.slice(winStart, winEnd))}`.trim().slice(0, 520);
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
  // Do NOT confuse exam stage "Tier I" (mapped to level_1 by extractLevelNumber) with a qualification
  // level like "graduation" in "Combined Graduate Level Examination" notices.
  const isTierVsQualConflict =
    (targetLevel.startsWith("level_") && !candLevel.startsWith("level_") && /\btier\b/i.test(`${target.level || ""} ${targetName}`)) ||
    (candLevel.startsWith("level_") && !targetLevel.startsWith("level_") && /\btier\b/i.test(combinedSignal));
  if (targetLevel && candLevel && targetLevel !== candLevel && !isTierVsQualConflict) {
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

  // Discriminate Group C vs D, Group 2 vs 2A vs 20, Group I vs II vs IV (never collapse distinct groups).
  const normGroupToken = (raw: string): string => {
    const m = raw.toLowerCase().match(/\bgroup[\s\-_]*(iv|iii|ii[\s\-]*a|iia|ii|i|\d+a|[a-f]|\d+)\b/i);
    if (!m) return "";
    const tok = m[1].toLowerCase().replace(/[\s\-_]+/g, "");
    if (tok === "i") return "1";
    if (tok === "ii") return "2";
    if (tok === "iia") return "2a";
    if (tok === "iii") return "3";
    if (tok === "iv") return "4";
    return tok;
  };
  const targetGroup = normGroupToken(targetName);
  const candGroup = normGroupToken(candStripped || combinedSignal);
  if (targetGroup && candGroup && targetGroup !== candGroup) {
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

  // Commented-out historical links are not published document options.
  rawHtml = rawHtml.replace(/<!--[\s\S]*?-->/g, "");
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
    if (checkPreAiDenyList({ url: urlStr, fileName, linkText: documentLabel(anchorText, contextText) }).denied) {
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

    const hasSyllabusSignal = SYLLABUS_CONTEXT_RE.test(combined)
      || /\bnotice[\s_-]+(?:of|for)[\s_-]+[^\n]{1,180}\bexam(?:ination)?\b/i.test(contextText)
      || isPrioritizedOfficialSyllabusUrl(urlStr);
    if (!hasSyllabusSignal) return;

    const lowerCombined = normalizeGroupOrdinals(combined);
    const listedExamYear = extractListedExamYear(contextText);
    const cycleYear = listedExamYear || extractCycleYear(combined);
    // A labelled older/newer examination is not the requested cycle, even if
    // published or amended in the requested calendar year.
    const requestedYear = target.officialYear || extractCycleYear(target.examName || "");
    if (target.requireExactExamIdentity && requestedYear && listedExamYear && listedExamYear !== requestedYear) return;
    const isRevised = REVISED_EDITION_RE.test(combined);
    const candPaper = extractPaperToken(combined);
    const candPosts = detectPosts(combined);
    const candLang = detectExplicitEditionLanguage(decodedPath, `${anchorText || ""} ${contextText}`);
    const targetLang = detectExplicitEditionLanguage(target.examName || "");
    const targetGroupMatch = normalizeGroupOrdinals(target.examName || "").match(/\bgroup\s+(\d+a?|[a-f])\b/i);
    const targetGroupTok = targetGroupMatch ? targetGroupMatch[1].toLowerCase() : "";

    let score = 40;
    if (isPrioritizedOfficialSyllabusUrl(urlStr)) score += 60;
    if (SYLLABUS_CONTEXT_RE.test(anchorText || decodedPath)) score += 45;
    if (isRevised) score += 20;
    if (NON_SYLLABUS_NOTICE_PENALTY_RE.test(combined)) score -= 220;
    if (targetLang && candLang === targetLang) score += 60;
    if (cycleYear >= 2020) {
      score += (cycleYear - 2019) * 6;
      if (target.officialYear && cycleYear === target.officialYear) score += 20;
    }

    for (const tok of targetTokens) {
      if (tokenMatchesWholeWord(lowerCombined, tok)) score += 35;
    }
    for (const p of targetPosts) {
      if (candPosts.includes(p)) score += 160;
    }
    if (targetGroupTok) {
      const grpRe = new RegExp(`(?:^|[^a-z0-9])group[\\s\\-_]+${targetGroupTok.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}(?:$|[^a-z0-9])`, "i");
      if (grpRe.test(lowerCombined)) score += 180;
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
        detectedLanguage: candLang,
        score,
      });
    }
  };

  const considerSubPage = (rawHref: string, contextText: string, anchorText: string) => {
    const resolved = resolveOfficialUrl(rawHref, pageUrl);
    if (!resolved) return;
    const baseApex = parsedBase.hostname.toLowerCase().replace(/^www\./, "");
    const candApex = resolved.hostname.toLowerCase().replace(/^www\./, "");
    if (candApex !== baseApex) return;
    if (IGNORED_EXT_RE.test(resolved.pathname + resolved.search)) return;
    if (/\.pdf(\?|$)/i.test(resolved.pathname)) return;
    const urlStr = resolved.toString();
    if (urlStr === pageUrl || resolved.pathname === "/" || resolved.pathname === "") return;
    const combined = `${safeDecode(resolved.pathname + resolved.search)} ${contextText}`;
    if (checkPreAiDenyList({ url: urlStr, linkText: documentLabel(anchorText, contextText) }).denied) return;
    if (TRAINING_TRAP_RE.test(combined)) return;
    if (/(?:^|\/)(?:login|signin|signup|register|logout)(?:\/|$)/i.test(new URL(urlStr).pathname)) return;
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
  const lowerHtml = rawHtml.toLowerCase();
  const anchorRe = /<a\b[^>]*\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))[^>]*>([\s\S]*?)<\/a>/gi;
  while ((match = anchorRe.exec(rawHtml)) !== null) {
    const href = match[1] ?? match[2] ?? match[3] ?? "";
    const anchorText = stripTags(String(match[4] || ""));
    const startIdx = match.index ?? 0;
    const endIdx = startIdx + match[0].length;
    const contextText = extractAnchorContext(rawHtml, lowerHtml, startIdx, endIdx, anchorText);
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

  // Extract PDF links embedded in SSR hydration JSON (e.g. UPSC Next.js RSC payloads)
  // and official JSON notice feeds (e.g. SSC portal notice-boards API).
  const jsonUrlRe = /\\?"(?:url|urlHindi|pdfUrl|link|href)\\?"\s*:\s*\\?"(https?:\/\/[^"\\]+?\.pdf(?:\?[^"\\]*)?)\\?"/gi;
  while ((match = jsonUrlRe.exec(rawHtml)) !== null) {
    const rawUrl = String(match[1] || "").replace(/\\\//g, "/");
    const mIdx = match.index ?? 0;
    // UPSC archive hydration exposes the examination label and its document
    // category separately from each attachment. Retain that actual label, not
    // dateOfUpload/availableUpTo or a guessed identity from the filename.
    if (/(^|\.)upsc\.gov\.in$/i.test(parsedBase.hostname)) {
      const prefix = rawHtml.slice(Math.max(0, mIdx - 40_000), mIdx).replace(/\\+"/g, '"');
      const examLabels = [...prefix.matchAll(/"id"\s*:\s*"[^"]{1,40}"\s*,\s*"label"\s*:\s*"([^"]{1,200})"/g)];
      const label = examLabels.at(-1);
      if (label) {
        const tail = prefix.slice((label.index || 0) + label[0].length);
        const category = [...tail.matchAll(/"type"\s*:\s*"([^"]{1,80})"\s*,\s*"slug"\s*:\s*"([^"]{1,80})"/g)].at(-1);
        if (category && /^(?:examination-notice|syllabus)$/i.test(category[2])) {
          considerPdf(rawUrl, label[1] + " " + category[1], "");
        }
        continue;
      }
    }
    const objOpen = rawHtml.lastIndexOf("{", mIdx);
    const sectionHintStart = rawHtml.lastIndexOf("examination-notice", mIdx);
    const sliceStart =
      sectionHintStart >= 0 && mIdx - sectionHintStart < 600
        ? Math.max(0, sectionHintStart - 40)
        : objOpen >= 0 && mIdx - objOpen < 400
          ? objOpen
          : Math.max(0, mIdx - 220);
    const objClose = rawHtml.indexOf("}", mIdx + match[0].length);
    const sliceEnd =
      objClose > mIdx && objClose - mIdx < 400
        ? objClose + 1
        : Math.min(rawHtml.length, mIdx + match[0].length + 40);
    const ctxSlice = rawHtml
      .slice(sliceStart, sliceEnd)
      .replace(/\\"/g, '"')
      .replace(/\b(?:url|urlHindi|pdfUrl|link|href)"\s*:\s*"[^"]*"/gi, "")
      .replace(/\s+/g, " ");
    considerPdf(rawUrl, ctxSlice, "");
  }

  if (parsedBase.hostname.toLowerCase().endsWith("ssc.gov.in") && rawHtml.trimStart().startsWith("{")) {
    try {
      const parsedJson = JSON.parse(rawHtml);
      const rows = Array.isArray(parsedJson?.data) ? parsedJson.data : [];
      // Reuse the issuer's pagination response only on this same public notice feed.
      // No synthesized exam IDs or document paths beyond its actual listed attachments.
      if (parsedBase.hostname === "ssc.gov.in" && parsedBase.pathname === "/api/general-website/portal/notice-boards") {
        const current = Number(parsedBase.searchParams.get("page") || "1");
        const next = Number(parsedJson?.paginate?.nextPage);
        const total = Number(parsedJson?.paginate?.totalPage);
        if (Number.isSafeInteger(next) && next === current + 1 && next <= total && next <= 1000) {
          const nextUrl = new URL(parsedBase.toString());
          nextUrl.searchParams.set("page", String(next));
          subByUrl.set(nextUrl.toString(), { url: nextUrl.toString(), contextText: "Official notices next page", score: 100 });
        }
      }
      for (const row of rows.slice(0, 120)) {
        const headline = String(row?.headline || "").replace(/<[^>]+>/g, " ").trim();
        const atts = Array.isArray(row?.attachments) ? row.attachments : [];
        for (const att of atts) {
          const rawPath = String(att?.path || "").replace(/\\+/g, "/").replace(/^\/+/, "");
          if (!rawPath || !rawPath.toLowerCase().endsWith(".pdf")) continue;
          const fullUrl = `https://ssc.gov.in/api/attachment/${rawPath}`;
          considerPdf(fullUrl, `${headline} ${String(att?.fileName || "")}`, headline);
        }
      }
    } catch {
      // Malformed JSON response — ignore cleanly without crashing HTML extraction.
    }
  }

  if (parsedBase.hostname === "police.rajasthan.gov.in" && parsedBase.pathname === "/cms/recruitments" &&
      rawHtml.trimStart().startsWith("{")) {
    try {
      const parsed = JSON.parse(rawHtml);
      const rows = Array.isArray(parsed?.data) ? parsed.data : [];
      const reject = /(?:संशोधित|संशोधन|प्रेस[ -]*नोट|परिणाम|नियुक्ति|निरस्त|स्थगित|योग्यात्मक|पदोन्नति|पदौन्नति|उत्तर कुंजी|दस्तावेज सत्यापन|शारीरिक दक्षता|(?:खिलाड़ी|खिलाड़ी|खिलाडी) कोटा|amendment|corrigendum|result|press note|promotion|sports quota)/iu;
      for (const row of rows.slice(0, 100)) {
        const title = typeof row?.post === "string" ? stripTags(row.post).trim().slice(0, 240) : "";
        if (!title || reject.test(title) || /स्थाय[ीि] आदेश|स्थाई आदेश|आवेदन तिथि|अस्वीकृत|रोजगार उत्सव|परीक्षा तिथि|के संबंध|के सम्बंध/iu.test(title) ||
            !/(?:भर्ती|विज्ञप्ति|recruitment|advertisement|syllabus)/iu.test(title)) continue;
        const attachments = Array.isArray(row.advertisementFile) ? row.advertisementFile : [];
        for (const item of attachments.slice(0, 3)) {
          const raw = typeof item?.url === "string" ? item.url : "";
          if (!raw.startsWith("/uploads/") || !/\.pdf$/i.test(raw)) continue;
          // Source rows carry recruitment title; do not use issue date as cycle year.
          considerPdf(raw, title, title);
        }
      }
      const pagination = parsed?.meta?.pagination;
      const current = Number(parsedBase.searchParams.get("pagination[page]") || "1");
      if (Number(pagination?.page) === current && current < Math.min(3, Number(pagination?.pageCount))) {
        const next = new URL(parsedBase.toString());
        next.searchParams.set("pagination[page]", String(current + 1));
        subByUrl.set(next.toString(), { url: next.toString(), contextText: "Official recruitment next page", score: 100 });
      }
    } catch { /* A malformed feed cannot become a verified document. */ }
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
  interactiveStage?: boolean;
  localIssuers?: import("./officialDocGate").RunOfficialDocGateParams["localIssuers"];
  deterministic?: boolean;
  directoryEvidence?: import("./officialExamDiscovery").DirectoryAuthorityEvidence;
  fetchImpl?: typeof fetch;
  nowMs?: number;
  classifier?: OfficialPdfClassifierFn;
  timeoutMs?: number;
  maxListingPages?: number;
  maxCandidatePdfs?: number;
  budget?: DiscoveryBudget;
}): Promise<BoardAdapterDiscoveryResult> {
  const attemptedUrls: string[] = [];
  const localOnly = params.deterministic === true;
  const canVerify = (budget: DiscoveryBudget) => localOnly ? !budget.isExhausted() : budget.canCallAi();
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
      maxAiCalls: localOnly ? 0 : maxCandidatePdfs,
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
          .filter((u) => u && isAllowlistedOfficialUrl(u) && !checkPreAiDenyList({ url: u }).denied)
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
  const recommendedPortalUrl = primaryAdapter.listingUrls.find(u => !isMachineListingUrl(u)) || primaryAdapter.listingUrls[0] || "";
  const listingCandidates: Array<{ url: string; adapter: OfficialBoardAdapter }> = [];
  const seenListing = new Set<string>();
  const targetLower = `${params.targetExam.examName || ""} ${params.targetExam.boardName || ""}`.toLowerCase();

  for (const adapter of adapters) {
    // User-supplied official HTML leads can be traversed, but never
    // authorize a direct PDF. The listing and document still pass the
    // same host, scope, and page-evidence gates.
    const explicitListings = localOnly ? (params.explicitUrls || []).filter(raw => {
      try {
        const u = new URL(raw);
        return isAllowlistedOfficialUrl(raw) && !/\.pdf$/i.test(u.pathname) &&
          adapter.officialHosts.some(h => u.hostname === h || u.hostname.endsWith("." + h));
      } catch { return false; }
    }) : [];
    for (const url of [...explicitListings, ...adapter.listingUrls]) {
      if (adapter.id === "nta") {
        const isJeeAdv = /\bjee\s*adv(?:ance|anced)?\b/.test(targetLower);
        if (!isJeeAdv && url.includes("jeeadv.ac.in")) continue;
        if (isJeeAdv && (url.includes("jeemain.nta.nic.in") || url.includes("neet.nta.nic.in") || url.includes("nta.ac.in"))) continue;
        if (/\bneet\b/.test(targetLower) && (url.includes("jeemain.nta.nic.in") || url.includes("jeeadv.ac.in"))) continue;
        if (/\bjee\b/.test(targetLower) && !isJeeAdv && url.includes("neet.nta.nic.in")) continue;
      }
      if (checkPreAiDenyList({ url }).denied) continue;
      const key = normalizeDiscoveryUrlKey(url);
      if (!seenListing.has(key)) {
        seenListing.add(key);
        listingCandidates.push({ url, adapter });
      }
    }
  }

  // Prioritize exam-specific NTA portals ahead of generic homepages without disturbing
  // structured API/viewcommon-first ordering on RPSC/SSC/etc.
  listingCandidates.sort((a, b) => {
    if (a.adapter.id !== "nta" || b.adapter.id !== "nta") return 0;
    const scoreA = a.adapter.boardPriorityScore ? a.adapter.boardPriorityScore(a.url, "", params.targetExam) : 0;
    const scoreB = b.adapter.boardPriorityScore ? b.adapter.boardPriorityScore(b.url, "", params.targetExam) : 0;
    return scoreB - scoreA;
  });

  let bestFailure: FetchFailureReason | undefined;
  let lastRejectReason = "";
  const discoveredSubjects = new Set<string>();
  const discoveredPapers = new Set<string>();
  let reviewCandidate: BoardAdapterDiscoveryResult["reviewCandidate"];

  const perRequestTimeout = () => {
    const rem = budget.remainingMs();
    return rem >= 300 ? Math.min(timeoutMs, rem) : 0;
  };

  const evaluatePrefetchedPdf = async (
    fetchedPdf: Awaited<ReturnType<typeof fetchOfficialUrlSafe>>,
    adapter: OfficialBoardAdapter,
    fileNameHint?: string,
    listingEvidence?: { url: string; title: string }
  ): Promise<BoardAdapterDiscoveryResult | null> => {
    if (!canVerify(budget)) return null;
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
    // Files upload, activation and blind verification share one deadline.
    // Keep portal GETs short and reserve time for persistence after verification.
    const remaining = budget.remainingMs() - 1_500;
    const gateTimeout = params.interactiveStage
      ? (remaining >= 1_200 ? Math.min(params.timeoutMs ?? 20_000, remaining) : 0)
      : perRequestTimeout();
    if (gateTimeout === 0) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, "timeout");
      return null;
    }
    const fName = fileNameHint || fileNameFromUrl(fetchedPdf.finalUrl);
    if (!localOnly) budget.aiCalls++;
    const gateRes = await runOfficialDocGate({
      localIssuers: params.localIssuers,
      env: params.env,
      pdfBytes: validated.bytes,
      targetExam: params.interactiveStage
        ? { ...params.targetExam, requireExactExamIdentity: true }
        : params.targetExam,
      sourceUrl: fetchedPdf.finalUrl,
      fileName: fName,
      fetchImpl,
      nowMs,
      timeoutMs: gateTimeout,
      classifier: params.classifier,
      deterministic: localOnly,
      reserveVisualCall: localOnly && params.interactiveStage ? ()=>{if(!budget.canCallAi()) return false;budget.aiCalls++;return true;} : undefined,
      listingEvidence,
      directoryEvidence: params.directoryEvidence,
    });

    if (localOnly && ["DOCUMENT_READABILITY_GAP","UNSUPPORTED_DOCUMENT"].includes(gateRes.errorCode || "") && listingEvidence &&
        listingScopeMatches(listingEvidence.title, adapter, listingEvidence.url) && isAllowlistedOfficialUrl(fetchedPdf.finalUrl) &&
        adapter.officialHosts.some(h => {
          const host = new URL(fetchedPdf.finalUrl).hostname;
          const listingHost = new URL(listingEvidence.url).hostname;
          return ((host === h || host.endsWith("." + h)) || isDelegatedOfficialCdnUrl(fetchedPdf.finalUrl)) &&
            (listingHost === h || listingHost.endsWith("." + h));
        })) {
      // Fetched bytes remain unverified. Return a digest-bound review candidate.
      reviewCandidate ||= { sourceUrl: fetchedPdf.finalUrl, listingUrl: isMachineListingUrl(listingEvidence.url) ? recommendedPortalUrl : listingEvidence.url,
        sha256: validated.sha256, sizeBytes: validated.bytes.byteLength, reason: gateRes.reason, gateResult:gateRes };
    }

    if (params.interactiveStage && isOfficialVerifierFailure(gateRes.errorCode)) {
      // A verifier timeout says nothing about the next candidate. Do not burn more calls.
      return { found: false, providerFailure: gateRes, adapterId: adapter.id,
        recommendedPortalUrl, lastRejectReason: gateRes.reason, attemptedUrls,
        budgetStats: budget.stats() };
    }
    if (gateRes.decision === "NEEDS_CONFIRM") {
      return {
        found: true,
        adapterId: adapter.id,
        adapterName: adapter.displayName,
        recommendedPortalUrl: listingEvidence?.url && isMachineListingUrl(listingEvidence.url) ? recommendedPortalUrl : (listingEvidence?.url || recommendedPortalUrl),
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

  const isExamSpecificListingMatch = (listingUrl: string | undefined, targetExamName: string, title: string): boolean => {
    if (!listingUrl) return false;
    let host = "";
    try { host = new URL(listingUrl).hostname.toLowerCase(); } catch { return false; }
    const matchesHost = (d: string) => host === d || host.endsWith("." + d);
    const targetLower = targetExamName.toLowerCase();
    const titleLower = title.toLowerCase();
    if (!/\bsyllab(?:us|i)\b|\bcurriculum\b|\binformation\s+bulletin\b|पाठ्यक्रम/iu.test(title)) return false;
    if (matchesHost("jeemain.nta.nic.in") && /\bjee\b/.test(targetLower) && !/\bjee\s*adv/.test(targetLower)) {
      if (/\bjee\s*adv/.test(titleLower) || /\bneet\b/.test(titleLower)) return false;
      return true;
    }
    if (matchesHost("jeeadv.ac.in") && /\bjee\s*adv/.test(targetLower)) {
      if (/\bjee\s*main/.test(titleLower) || /\bneet\b/.test(titleLower)) return false;
      return true;
    }
    if (matchesHost("neet.nta.nic.in") && /\bneet\b/.test(targetLower)) {
      if (/\bjee\b/.test(titleLower)) return false;
      return true;
    }
    return false;
  };

  const listingScopeMatches = (title: string, adapter?: OfficialBoardAdapter, listingUrl?: string) => {
    const target = params.targetExam;
    const intended=postScopeVariants([target.examName,target.post].join(" "));
    if(localOnly && collectSyllabusRestrictions([{pageNumber:0,text:title}]).some(r=>!r.variants.length||intended.some(v=>r.variants.includes(v)))) return false;
    const requested = detectPosts([target.examName, target.post].join(" "));
    const listed = detectPosts(title);
    const examSpecificHostMatch = isExamSpecificListingMatch(listingUrl, target.examName || "", title);
    if (requested.length && !requested.every(p => listed.includes(p)) && !examSpecificHostMatch) return false;
    const requestedStage = extractStageToken(target.stage || target.examName);
    const listedStage = extractStageToken(title);
    if (requestedStage && listedStage && requestedStage !== listedStage) return false;
    if (!requested.length && !examSpecificHostMatch) {
      // An unknown post cannot be established by issuer-only keywords. Require
      // exact non-issuer words before even offering a review candidate.
      const authorityTokens = new Set([target.boardName, adapter?.displayName, adapter?.canonicalBoardId,
        ...((params.localIssuers || []).map(a => a.boardKey))]
        .filter(Boolean).join(" ").toLowerCase().split(/[^\p{L}\p{M}\p{N}]+/u));
      const titleTokens = new Set(normalizeGroupOrdinals(title).split(/[^\p{L}\p{M}\p{N}]+/u));
      const ignored = /^(?:exam|examination|syllabus|recruitment|notice|advertisement|paper|part|group|stage|tier|prelim|prelims|preliminary|main|mains|in|hindi|english|of|for|the|and|\d+)$/i;
      const terms = normalizeGroupOrdinals(target.examName).split(/[^\p{L}\p{M}\p{N}]+/u)
        .filter(t => t && !authorityTokens.has(t) && !ignored.test(t));
      if (terms.some(t => !titleTokens.has(t))) return false;
      if (!terms.length && !/\bgroup\s+(?:\d+a?|[a-f])\b/i.test(normalizeGroupOrdinals(target.examName))) return false;
    }
    const variantGroups = [
      /\btelecom(?:munication)?\b|दूर[ं\s]*संचार|दूरंसचार/iu,
      /\b(?:sports|sportsperson)\b|खिलाड़ी|खिलाड़ी|खिलाडी/iu,
    ];
    for (const variant of variantGroups) {
      if (variant.test([target.examName, target.post].join(" ")) !== variant.test(title)) return false;
    }
    const requestedGroup = normalizeGroupOrdinals(target.examName).match(/\bgroup\s+(\d+a?|[a-f])\b/i)?.[1];
    if (requestedGroup && normalizeGroupOrdinals(title).match(/\bgroup\s+(\d+a?|[a-f])\b/i)?.[1] !== requestedGroup) return false;
    const desiredPaper = extractPaperToken(target.paper) || extractPaperToken(target.examName);
    if (desiredPaper && extractPaperToken(title) !== desiredPaper) return false;
    const requestedCycle = target.officialYear || extractCycleYear(target.examName);
    if (requestedCycle && (extractListedExamYear(title) || extractCycleYear(title)) !== requestedCycle) return false;
    return true;
  };

  let latestObservedCycle = 0;
  const observedRevisedScopes=new Set<string>();
  const scopedCandidates = (rows: BoardPdfLinkCandidate[], adapter: OfficialBoardAdapter, listingUrl?: string) => {
    if (!localOnly) return rows;
    const matches = rows.filter(row => listingScopeMatches(row.contextText, adapter, listingUrl));
    const explicitCycle = params.targetExam.officialYear || extractCycleYear(params.targetExam.examName || "");
    if (!explicitCycle) {
      latestObservedCycle = Math.max(latestObservedCycle, ...matches.map(row => extractListedExamYear(row.contextText)), 0);
    }
    // An unreadable current edition is not permission to silently attach an
    // older edition. Only compare explicitly labelled recruitment cycles.
    const current = latestObservedCycle > 0
      ? matches.filter(row => extractListedExamYear(row.contextText) === latestObservedCycle)
      : matches;
    // A revision must match the selected paper/language as well as cycle. When
    // paper/language remains ambiguous, let the existing picker resolve it.
    const revisionScope=(r:BoardPdfLinkCandidate)=>`${extractListedExamYear(r.contextText)}:${r.detectedPaper}:${r.detectedLanguage||""}`;
    for(const row of current) if(row.isRevised && extractListedExamYear(row.contextText)>0) {
      observedRevisedScopes.add(revisionScope(row));
    }
    return current.filter(r=>r.isRevised || !observedRevisedScopes.has(revisionScope(r)));
  };

  const tryEvaluatePdfUrl = async (
    pdfUrl: string,
    adapter: OfficialBoardAdapter,
    fileNameHint?: string,
    listingEvidence?: { url: string; title: string }
  ): Promise<BoardAdapterDiscoveryResult | null> => {
    if (!budget.canFetchDoc() || !canVerify(budget)) return null;
    if (localOnly && (!listingEvidence || !listingScopeMatches(listingEvidence.title, adapter, listingEvidence.url))) return null;
    const requestedLanguage = detectExplicitEditionLanguage(params.targetExam.examName);
    const listedLanguage = detectExplicitEditionLanguage(pdfUrl, listingEvidence?.title || "");
    if (localOnly && requestedLanguage && listedLanguage !== requestedLanguage) return null;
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
      const hasValidatedListingHost = Boolean(
        listingEvidence?.url &&
        adapter.officialHosts.some((h) => {
          try {
            const lh = new URL(listingEvidence.url).hostname.toLowerCase();
            return lh === h || lh.endsWith("." + h);
          } catch { return false; }
        })
      );
      const fetchedPdf = await fetchOfficialUrlSafe(
        pdfUrl,
        fetchImpl,
        reqTimeout,
        localOnly ? adapter.officialHosts : undefined,
        hasValidatedListingHost
      );
      return await evaluatePrefetchedPdf(fetchedPdf, adapter, fileNameHint, listingEvidence);
    } catch (err: any) {
      bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
      if (err instanceof CopilotError && err.message && !lastRejectReason) {
        lastRejectReason = err.message;
      }
      return null;
    }
  };

  // Only split matching sibling titles on the same listing. Never infer
  // verification, an official PDF URL or a document ID from listing text.
  const paperChoice = (rows: BoardPdfLinkCandidate[], adapter: OfficialBoardAdapter): BoardAdapterDiscoveryResult | null => {
    const target = params.targetExam;
    if (!params.interactiveStage || target.paper || target.subject || extractPaperNumbers(target.examName).length) return null;
    const first = rows[0];
    if (!first?.detectedPaper || !first.cycleYear || !/^[1-5]$/.test(first.detectedPaper)) return null;
    const year = target.officialYear || extractCycleYear(target.examName || "");
    if (year && year !== first.cycleYear) return null;
    const posts = detectPosts([target.examName, target.post].join(" "));
    const matched = detectPosts(first.contextText);
    if (posts.length !== 1 || !matched.includes(posts[0])) return null;
    const family = (row: BoardPdfLinkCandidate) => row.contextText.toLowerCase()
      .replace(/\bpaper[\s._-]*(?:iv|iii|ii|i|v|[1-5])\b/g, "paper")
      .replace(/\s+/g, " ").trim();
    const title = family(first);
    const papers = new Set<string>();
    for (const row of rows) {
      if (row.cycleYear !== first.cycleYear || family(row) !== title) continue;
      if (!/^[1-5]$/.test(row.detectedPaper)) return null;
      papers.add(row.detectedPaper);
    }
    if (papers.size < 2) return null;
    return { found: false, adapterId: adapter.id, recommendedPortalUrl, attemptedUrls,
      listingPaperChoices: [...papers].sort().map(n => "Paper " + n),
      listingCycleYear: first.cycleYear,
      budgetStats: budget.stats() };
  };

  const stageChoice = (rows: BoardPdfLinkCandidate[], adapter: OfficialBoardAdapter): BoardAdapterDiscoveryResult | null => {
    const target = params.targetExam;
    if (!localOnly || !params.interactiveStage || extractStageToken(target.stage || target.examName) ||
        target.paper || extractPaperNumbers(target.examName).length) return null;
    const stages = new Set(rows.filter(row => listingScopeMatches(row.contextText, adapter))
      .map(row => extractStageToken(row.contextText)).filter(Boolean));
    // Do not infer that a generic group query means the preliminary or main examination.
    if (!stages.has("prelims") || !stages.has("mains")) return null;
    return { found: false, adapterId: adapter.id, recommendedPortalUrl, attemptedUrls,
      listingStageChoices: [target.examName + " Prelims", target.examName + " Mains"],
      budgetStats: budget.stats() };
  };

  // Interactive: fetch one prioritized listing at a time; background: at most two. Discard raw HTML after extraction.
  const primaryBatch = listingCandidates.slice(0, maxListingPages);
  const batchSize = params.interactiveStage ? 1 : 2;
  for (let i = 0; i < primaryBatch.length; i += batchSize) {
    if (!budget.canFetchListing()) break;
    const rawChunk = primaryBatch.slice(i, i + batchSize).filter((item) => budget.markVisited(item.url));
    if (rawChunk.length === 0) continue;
    const remainingSlots = Math.max(0, budget.maxListingFetches - budget.listingFetches);
    if (remainingSlots <= 0) break;
    const chunk = rawChunk.slice(0, remainingSlots);
    budget.listingFetches += chunk.length;
    const settled = await Promise.all(
      chunk.map(async (item) => {
        attemptedUrls.push(item.url);
        try {
          const doc = await fetchOfficialUrlSafe(item.url, fetchImpl, perRequestTimeout(), localOnly ? item.adapter.officialHosts : undefined);
          if (doc.kind === "pdf" && doc.pdfBase64) {
            return { adapter: item.adapter, kind: "pdf" as const, pdfDoc: doc };
          }
          if (doc.kind === "html" && doc.rawHtml) {
            const extracted = extractBoardCandidateLinksFromHtml(
              doc.rawHtml,
              doc.finalUrl,
              params.interactiveStage ? { ...params.targetExam, requireExactExamIdentity: true } : params.targetExam,
              item.adapter
            );
            return { adapter: item.adapter, kind: "html" as const, extracted, listingUrl: doc.finalUrl };
          }
          return { adapter: item.adapter, kind: "html" as const };
        } catch (err: any) {
          bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
          return null;
        }
      })
    );
    // Evaluate the prioritized listing before fetching more fallback portals.
    for (const entry of settled) {
      if (!entry) continue;
      if (!canVerify(budget)) break;
      const { adapter } = entry;

      if (entry.kind === "pdf" && entry.pdfDoc?.pdfBase64) {
        // R9: Reuse the already-retrieved PDF bytes directly instead of re-fetching or dropping on markVisited!
        try {
          const hit = await evaluatePrefetchedPdf(entry.pdfDoc, adapter);
          if (hit) return hit;
        } catch (err: any) {
          bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
          if (err instanceof CopilotError && err.message && !lastRejectReason) {
            lastRejectReason = err.message;
          }
        }
        continue;
      }
      if (!entry.extracted) {
        bestFailure = pickMoreSpecificFailureReason(bestFailure, "non_pdf_html");
        continue;
      }

      const extracted = entry.extracted;
      if (localOnly) extracted.pdfCandidates = scopedCandidates(extracted.pdfCandidates, adapter, entry.listingUrl);
      for (const s of extracted.discoveredSubjects) discoveredSubjects.add(s);

      const choice = stageChoice(extracted.pdfCandidates, adapter) || paperChoice(extracted.pdfCandidates, adapter);
      if (choice) return choice;
      // R2: Preserve explicit Hindi/English official edition ties instead of picking arbitrarily by DOM order.
      const targetRequestedLang = detectExplicitEditionLanguage(params.targetExam.examName || "");
      if (!targetRequestedLang && extracted.pdfCandidates.length >= 2) {
        const c0 = extracted.pdfCandidates[0];
        const c1 = extracted.pdfCandidates[1];
        if (
          c0.score === c1.score &&
          c0.detectedLanguage &&
          c1.detectedLanguage &&
          c0.detectedLanguage !== c1.detectedLanguage
        ) {
          return {
            found: false,
            adapterId: adapter.id,
            adapterName: adapter.displayName,
            recommendedPortalUrl,
            candidateMatches: [
              { url: c0.url, fileName: c0.fileName, reason: `Official ${c0.detectedLanguage} edition`, scopeTitle: c0.contextText },
              { url: c1.url, fileName: c1.fileName, reason: `Official ${c1.detectedLanguage} edition`, scopeTitle: c1.contextText },
            ],
            availableSubjects: Array.from(discoveredSubjects),
            availablePapers: Array.from(discoveredPapers),
            budgetStats: budget.stats(),
            failureReason: "non_pdf_html",
            lastRejectReason: "Both Hindi and English official editions match. Select a preferred language.",
            attemptedUrls,
          };
        }
      }

      for (const cand of extracted.pdfCandidates.slice(0, maxCandidatePdfs)) {
        if (!budget.canFetchDoc()) break;
        const hit = await tryEvaluatePdfUrl(cand.url, adapter, cand.fileName, { url: entry.listingUrl || recommendedPortalUrl, title: cand.contextText });
        if (hit) return hit;
      }

      // Follow relevant nested issuer pages (including the next notice-feed page)
      // within the same listing/document/deadline budgets.
      const subQueue = extracted.subPageCandidates.slice(0, DEFAULT_MAX_SUBPAGES).map(sub => ({ sub, depth: 1 }));
      let traversed = 0;
      while (subQueue.length && traversed < DEFAULT_MAX_SUBPAGES) {
        traversed++;
        const { sub, depth } = subQueue.shift()!;
        if (!budget.canFetchDoc() || !budget.canFetchListing()) break;
        if (!budget.markVisited(sub.url)) continue;
        budget.listingFetches++;
        attemptedUrls.push(sub.url);
        try {
          const subDoc = await fetchOfficialUrlSafe(sub.url, fetchImpl, perRequestTimeout(), localOnly ? adapter.officialHosts : undefined);
          if (subDoc.kind === "pdf" && subDoc.pdfBase64) {
            const hit = await evaluatePrefetchedPdf(subDoc, adapter);
            if (hit) return hit;
            continue;
          }
          if (subDoc.kind === "html" && subDoc.rawHtml) {
            const subExtracted = extractBoardCandidateLinksFromHtml(
              subDoc.rawHtml,
              subDoc.finalUrl,
              params.interactiveStage ? { ...params.targetExam, requireExactExamIdentity: true } : params.targetExam,
              adapter
            );
            for (const s of subExtracted.discoveredSubjects) discoveredSubjects.add(s);
            if (depth < 2) {
              for (const next of subExtracted.subPageCandidates.slice(0, DEFAULT_MAX_SUBPAGES)) {
                if (!subQueue.some(e => e.sub.url === next.url)) subQueue.push({ sub: next, depth: depth + 1 });
              }
            }
            if (localOnly) subExtracted.pdfCandidates = scopedCandidates(subExtracted.pdfCandidates, adapter);
            const subChoice = stageChoice(subExtracted.pdfCandidates, adapter) || paperChoice(subExtracted.pdfCandidates, adapter);
            if (subChoice) return subChoice;
            for (const cand of subExtracted.pdfCandidates.slice(0, maxCandidatePdfs)) {
              if (!budget.canFetchDoc()) break;
              const hit = await tryEvaluatePdfUrl(cand.url, adapter, cand.fileName, { url: subDoc.finalUrl, title: cand.contextText });
              if (hit) return hit;
            }
          }
        } catch (err: any) {
          bestFailure = pickMoreSpecificFailureReason(bestFailure, classifyFetchFailureReason(err));
        }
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
    ...(reviewCandidate ? { reviewCandidate } : {}),
    lastRejectReason: lastRejectReason || undefined,
    attemptedUrls,
  };
}

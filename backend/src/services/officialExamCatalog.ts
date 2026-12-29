// ============================================================================
// EVE Phase 3 Part 3 (R1–R7): Nationwide Official Exam Authority Catalog,
// Candidate Role Classification, Safe Discovery Trace, and Distinct Error Taxonomy.
//
// Core Guarantees:
// 1. Zero hardcoded exam answers or production PDF URLs.
// 2. Supports central/state boards, renamed authorities, abbreviations, Hindi,
//    English, transliteration, and shared exam names across states.
// 3. Homepages & listing pages are ALWAYS classified as 'discovery_seed'
//    (NEVER direct downloadable syllabus PDFs).
// 4. Rejects result / admit-card / answer-key / cutoff / withdrawn URLs BEFORE
//    consuming fetch budget.
// 5. Safe discovery trace NEVER logs tokens, raw queries, PII, PDF bodies, or signed URLs.
// 6. Keeps portal, quota, auth, AI, verifier, and storage failures distinct.
// ============================================================================

import { isAllowlistedOfficialHost, isAllowlistedOfficialUrl } from "./adminAiCopilot";
import { OFFICIAL_EXAM_REGISTRY_HINTS, explicitRegistryPostLabel, unscopedRajasthanConstableChoices } from "./examDiscoveryBudget";
import { canonicalBoard, checkPreAiDenyList } from "./officialDocGate";
import { hasEligibleLocalProof, LOCAL_VERIFIER_VERSION } from "./officialSyllabusVerification";

export type DiscoveryCandidateRole =
  | "direct_pdf"
  | "extensionless_pdf_candidate"
  | "discovery_seed_listing"
  | "discovery_seed_homepage"
  | "rejected_non_syllabus"
  | "rejected_untrusted_host";

export type DiscoveryFailureCategory =
  | "portal_unavailable"
  | "quota_exceeded"
  | "auth_denied"
  | "ai_unavailable"
  | "verifier_outage"
  | "storage_error"
  | "no_syllabus_published";

export interface AuthorityDirectoryEntry {
  boardKey: string;
  displayName: string;
  stateCode: string;
  officialHosts: readonly string[];
  aliases: readonly string[];
  listingUrls?: readonly string[];
}

export interface CatalogSearchMatch {
  id: string;
  displayName: string;
  boardKey: string;
  boardName: string;
  stateCode: string;
  category: string;
  officialYear: number | null;
  portalSeedUrl: string;
  sourceCategory: "scope_option" | "directory_seed" | "vault_verified" | "adapter_listing" | "admin_curated";
  score: number;
  requiresScopeSelection: boolean;
}

export interface SafeDiscoveryTraceEvent {
  stage: string;
  elapsedMs: number;
  candidateCount: number;
  rejectedCount: number;
  sourceCategory: string;
  outcome: string;
  appVersion?: string;
  workerVersion?: string;
}

// General authority identity aliases (NO exam answers, NO PDF URLs — strictly public board names & renames).
const EXTRA_AUTHORITY_DIRECTORY: readonly AuthorityDirectoryEntry[] = [
  {
    boardKey: "upsc",
    displayName: "Union Public Service Commission (UPSC)",
    stateCode: "IN",
    officialHosts: ["upsc.gov.in", "www.upsc.gov.in"],
    aliases: ["upsc", "union public service commission", "संघ लोक सेवा आयोग"],
    listingUrls: [
      "https://www.upsc.gov.in/previous-exam-details/",
      "https://www.upsc.gov.in/active-examinations/",
      "https://upsc.gov.in/examinations/active-exams",
    ],
  },
  {
    boardKey: "ssc",
    displayName: "Staff Selection Commission (SSC)",
    stateCode: "IN",
    officialHosts: ["ssc.gov.in", "ssc.nic.in"],
    aliases: ["ssc", "staff selection commission", "कर्मचारी चयन आयोग"],
    listingUrls: ["https://ssc.gov.in/home/syllabus", "https://ssc.gov.in/portal/notices"],
  },
  {
    boardKey: "uppsc",
    displayName: "Uttar Pradesh Public Service Commission (UPPSC)",
    stateCode: "UP",
    officialHosts: ["uppsc.up.nic.in"],
    aliases: ["uppsc", "up psc", "uttar pradesh public service commission", "उत्तर प्रदेश लोक सेवा आयोग"],
  },
  {
    boardKey: "bpsc",
    displayName: "Bihar Public Service Commission (BPSC)",
    stateCode: "BR",
    officialHosts: ["bpsc.bih.nic.in", "bpsc.bihar.gov.in"],
    aliases: ["bpsc", "bihar public service commission", "बिहार लोक सेवा आयोग"],
  },
  {
    boardKey: "mppsc",
    displayName: "Madhya Pradesh Public Service Commission (MPPSC)",
    stateCode: "MP",
    officialHosts: ["mppsc.mp.gov.in"],
    aliases: ["mppsc", "mp psc", "madhya pradesh public service commission", "मध्य प्रदेश लोक सेवा आयोग"],
    listingUrls: ["https://mppsc.mp.gov.in/Syllabus"],
  },
  {
    boardKey: "rbi",
    displayName: "Reserve Bank of India (RBI)",
    stateCode: "IN",
    officialHosts: ["rbi.org.in", "opportunities.rbi.org.in"],
    aliases: ["rbi", "reserve bank of india", "भारतीय रिजर्व बैंक"],
  },
  {
    boardKey: "cbse",
    displayName: "Central Board of Secondary Education (CBSE / CTET)",
    stateCode: "IN",
    officialHosts: ["cbse.gov.in", "ctet.nic.in"],
    aliases: ["cbse", "ctet", "central board of secondary education", "केन्द्रीय माध्यमिक शिक्षा बोर्ड"],
  },
  {
    boardKey: "gpsc",
    displayName: "Gujarat Public Service Commission (GPSC)",
    stateCode: "GJ",
    officialHosts: ["gpsc.gujarat.gov.in"],
    aliases: ["gpsc", "gujarat public service commission", "गुजरात लोक सेवा आयोग", "ગુજરાત જાહેર સેવા આયોગ"],
  },
  {
    boardKey: "mpsc",
    displayName: "Maharashtra Public Service Commission (MPSC)",
    stateCode: "MH",
    officialHosts: ["mpsc.gov.in"],
    aliases: ["mpsc", "maharashtra public service commission", "महाराष्ट्र लोक सेवा आयोग"],
  },
  {
    boardKey: "kpsc",
    displayName: "Karnataka Public Service Commission (KPSC)",
    stateCode: "KA",
    officialHosts: ["kpsc.kar.nic.in"],
    aliases: ["kpsc", "karnataka public service commission", "कर्नाटक लोक सेवा आयोग", "ಕರ್ನಾಟಕ ಲೋಕಸೇವಾ ಆಯೋಗ"],
  },
  {
    boardKey: "tnpsc",
    displayName: "Tamil Nadu Public Service Commission (TNPSC)",
    stateCode: "TN",
    officialHosts: ["www.tnpsc.gov.in", "tnpsc.gov.in"],
    aliases: ["tnpsc", "tamil nadu public service commission", "தமிழ்நாடு அரசுப் பணியாளர் தேர்வாணையம்"],
    listingUrls: ["https://www.tnpsc.gov.in/English/Syllabus.html"],
  },
  {
    boardKey: "hssc",
    displayName: "Haryana Staff Selection Commission (HSSC)",
    stateCode: "HR",
    officialHosts: ["hssc.gov.in"],
    aliases: ["hssc", "haryana staff selection commission", "हरियाणा कर्मचारी चयन आयोग"],
    listingUrls: ["https://www.hssc.gov.in/examsyllabus", "https://hssc.gov.in/advertisement"],
  },
  {
    boardKey: "opsc",
    displayName: "Odisha Public Service Commission (OPSC)",
    stateCode: "OD",
    officialHosts: ["opsc.gov.in"],
    aliases: ["opsc", "odisha public service commission", "orissa public service commission", "ओडिशा लोक सेवा आयोग"],
    listingUrls: ["https://opsc.gov.in/syllabus/", "https://opsc.gov.in/advertisement/"],
  },
  {
    boardKey: "keralapsc",
    displayName: "Kerala Public Service Commission",
    stateCode: "KL",
    officialHosts: ["keralapsc.gov.in", "www.keralapsc.gov.in"],
    aliases: ["keralapsc", "kerala psc", "kerala public service commission", "केरल लोक सेवा आयोग"],
    listingUrls: ["https://www.keralapsc.gov.in/index.php/syllabus1?page=1&tid=All"],
  },
  {
    boardKey: "jssc",
    displayName: "Jharkhand Staff Selection Commission (JSSC)",
    stateCode: "JH",
    officialHosts: ["jssc.nic.in", "jssc.jharkhand.gov.in"],
    aliases: ["jssc", "jharkhand staff selection commission", "झारखंड कर्मचारी चयन आयोग"],
  },
];

const DEVANAGARI_DIGITS = "०१२३४५६७८९";
const MAX_TOKENS_PER_DOC = 64;
const MAX_TOKEN_LEN = 48;
const TOKEN_LOOKUP_CAP = 250;
const MAX_QUERY_TOKENS = 16;

function isMissingTableError(err: unknown, tableName: string): boolean {
  const msg = String((err as any)?.message || err || "");
  return new RegExp(`no such table:\\s*${tableName}\\b`, "i").test(msg);
}

function escapeLikePattern(raw: string): string {
  return raw.replace(/\\/g, "\\\\").replace(/%/g, "\\%").replace(/_/g, "\\_");
}

const SEARCH_STOP_WORDS = new Set([
  "of",
  "the",
  "and",
  "for",
  "in",
  "on",
  "at",
  "to",
  "by",
  "or",
  "ka",
  "ki",
  "ke",
]);

function safeDecodeUrlForRoleCheck(raw: string): string {
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}

export function normalizeCatalogQuery(raw: string): string {
  const mappedDigits = String(raw || "").replace(/[०-९]/g, (d) => String(DEVANAGARI_DIGITS.indexOf(d)));
  return mappedDigits
    .replace(/[\u200B-\u200D\uFEFF]/g, "")
    .toLowerCase()
    .replace(/[._/\-–—(),:;!?'"`[\]{}|\\]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

/**
 * R1: Deterministic whole-token extractor for inverted B-tree / LIKE search filtering.
 * - Preserves Devanagari and regional Indic script words plus Latin/numeric tokens.
 * - Preserves single-letter ASCII identity tokens (Group C vs D, Part A vs B).
 * - Maps Devanagari digits (०-९ -> 0-9) and Roman ordinals (Paper II -> paper 2, Group IIA -> group 2a).
 * - Never emits substring fragments (hssc NEVER yields ssc; jssc NEVER yields ssc).
 */
export function extractSearchTokens(rawInputs: Array<string | number | null | undefined>, maxTokens = MAX_TOKENS_PER_DOC): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  const push = (tok: string) => {
    const clean = tok.trim().slice(0, MAX_TOKEN_LEN);
    if (!clean || seen.has(clean) || SEARCH_STOP_WORDS.has(clean)) return;
    const isAscii = /^[a-z0-9]+$/.test(clean);
    if (!isAscii && clean.length < 2) return;
    seen.add(clean);
    out.push(clean);
  };

  for (const raw of rawInputs) {
    if (raw === null || raw === undefined) continue;
    let norm = normalizeCatalogQuery(String(raw));
    if (!norm) continue;
    norm = norm
      .replace(/\b(paper|group|part|tier|stage|grade)\s+ii\s*a\b/g, "$1 2a")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iia\b/g, "$1 2a")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iv\b/g, "$1 4")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iii\b/g, "$1 3")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+ii\b/g, "$1 2")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+vi\b/g, "$1 6")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+v\b/g, "$1 5")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+i\b/g, "$1 1")
      .replace(/\b(\d+)\s+a\b/g, "$1a");
    for (const part of norm.split(" ")) {
      if (!part) continue;
      push(part);
      if (out.length >= maxTokens) return out;
    }
  }
  return out;
}

const EXTENSIONLESS_PDF_HINT_RE = /\b(download|getfile|viewpdf|doc|file|pdf|attachment|syllabus|notification)\b/i;

/**
 * R6: Classify every candidate URL BEFORE consuming fetch budget.
 * - Bare homepages & listings remain 'discovery_seed_*' (NEVER attachable PDF URLs).
 * - Reuses checkPreAiDenyList (URL-decoding + Hindi/press-note/result/admit-card/answer-key/
 *   cutoff/interview/physical/medical/DV/withdrawn/superseded/revoked) so zero regex drift exists.
 */
export function classifyCandidateRole(rawUrl: string): DiscoveryCandidateRole {
  const trimmed = String(rawUrl || "").trim();
  if (!trimmed) return "rejected_untrusted_host";
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return "rejected_untrusted_host";
  }
  if (parsed.protocol !== "https:" || !isAllowlistedOfficialUrl(trimmed) || !isAllowlistedOfficialHost(parsed.hostname)) {
    return "rejected_untrusted_host";
  }
  if (checkPreAiDenyList({ url: trimmed }).denied) {
    return "rejected_non_syllabus";
  }
  const decodedPathLower = safeDecodeUrlForRoleCheck(`${parsed.pathname}${parsed.search}`).toLowerCase();
  if (/\/(?:static\/)?(?:merit[\s_-]*list|score[\s_-]*card|hall[\s_-]*ticket)(?:[^a-z0-9]|$)/i.test(decodedPathLower)) {
    return "rejected_non_syllabus";
  }
  const cleanPath = parsed.pathname.replace(/\/+$/, "");
  if (!cleanPath || cleanPath === "/") {
    return "discovery_seed_homepage";
  }
  if (parsed.pathname.toLowerCase().endsWith(".pdf")) {
    return "direct_pdf";
  }
  if (EXTENSIONLESS_PDF_HINT_RE.test(decodedPathLower) && parsed.search.length > 0) {
    return "extensionless_pdf_candidate";
  }
  return "discovery_seed_listing";
}

export function classifyDistinctDiscoveryFailure(params: {
  httpStatus?: number;
  errorCode?: string;
  message?: string;
}): DiscoveryFailureCategory {
  const code = String(params.errorCode || "").toUpperCase();
  const status = Number(params.httpStatus || 0);
  if (status === 401 || status === 403 || code.includes("AUTH") || code.includes("FORBIDDEN")) {
    return "auth_denied";
  }
  if (status === 429 || code.includes("QUOTA") || code.includes("RATE_LIMIT")) {
    return "quota_exceeded";
  }
  if (code.includes("STORAGE") || code.includes("VAULT")) {
    return "storage_error";
  }
  if (code.includes("VERIF") || code.includes("DOC_GATE_UNAVAILABLE") || code.includes("TIMEOUT")) {
    return "verifier_outage";
  }
  if (code.includes("AI_NOT_CONFIGURED") || code.includes("AI_")) {
    return "ai_unavailable";
  }
  if (status >= 500 || code.includes("NETWORK") || code.includes("PORTAL")) {
    return "portal_unavailable";
  }
  return "no_syllabus_published";
}

// Static local issuer aliases & trusted-host metadata preserved after retiring online board scrapers.
export interface StaticIssuerMetadata {
  id: string;
  displayName: string;
  canonicalBoardId: string;
  officialHosts: readonly string[];
  listingUrls: readonly string[];
  matchKeywords: readonly RegExp[];
}

export const STATIC_ISSUER_METADATA: readonly StaticIssuerMetadata[] = [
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
  },
  {
    id: "raj_police",
    displayName: "Rajasthan Police",
    canonicalBoardId: "raj_police",
    officialHosts: ["police.rajasthan.gov.in"],
    listingUrls: [
      "https://police.rajasthan.gov.in/cms/recruitments?sort%5B0%5D=id%3Adesc&pagination%5Bpage%5D=1&pagination%5BpageSize%5D=100&populate=*&locale=hi",
      "https://police.rajasthan.gov.in/portal/RecruitmentsResults",
      "https://police.rajasthan.gov.in/",
      "https://police.rajasthan.gov.in/portal/JoinTheForce",
    ],
    matchKeywords: [
      /\b(rajasthan police|raj police|rprpb)\b/i,
      /राजस्थान पुलिस|पुलिस कांस्टेबल/i,
    ],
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
  },
];

export function resolveMatchingAuthorities(query: string): AuthorityDirectoryEntry[] {
  const norm = normalizeCatalogQuery(query);
  if (!norm) return [];
  const tokens = norm.split(" ").filter((t) => t.length >= 2);
  const seen = new Set<string>();
  const matches: AuthorityDirectoryEntry[] = [];

  const hasSpecificStateSsc =
    /\b(hssc|jssc|bssc|ossc|uksssc|upsssc|haryana staff selection|jharkhand staff selection)\b/i.test(query) ||
    /(हरियाणा|झारखंड|बिहार|उत्तराखंड|उत्तर प्रदेश)\s*कर्मचारी\s*चयन/i.test(query);
  const paddedNorm = ` ${norm} `;
  for (const extra of EXTRA_AUTHORITY_DIRECTORY) {
    if (extra.boardKey === "ssc" && hasSpecificStateSsc) continue;
    const hit = extra.aliases.some((a) => {
      const na = normalizeCatalogQuery(a);
      return na.length > 0 && paddedNorm.includes(` ${na} `);
    }) || tokens.some((t) => t === extra.boardKey);
    if (hit && !seen.has(extra.boardKey)) {
      seen.add(extra.boardKey);
      matches.push(extra);
    }
  }
  const hasDirectoryMatch = matches.length > 0;
  for (const adapter of STATIC_ISSUER_METADATA) {
    if (adapter.id === "generic_official" || seen.has(adapter.canonicalBoardId)) continue;
    if (hasDirectoryMatch && !seen.has(adapter.canonicalBoardId)
        && !(adapter.id === "nmc" && seen.has("nta") && /\bneet\b/i.test(query))) continue;
    if (adapter.canonicalBoardId === "ssc" && (hasSpecificStateSsc || seen.has("hssc") || seen.has("jssc"))) continue;
    const hit = adapter.matchKeywords.some((re) => re.test(query));
    if (hit) {
      seen.add(adapter.canonicalBoardId);
      matches.push({
        boardKey: adapter.canonicalBoardId,
        displayName: adapter.displayName,
        stateCode: adapter.canonicalBoardId.startsWith("raj") || adapter.canonicalBoardId === "rpsc" || adapter.canonicalBoardId === "rssb" || adapter.canonicalBoardId === "rbse_reet" ? "RJ" : "IN",
        officialHosts: adapter.officialHosts,
        aliases: [adapter.canonicalBoardId],
        listingUrls: adapter.listingUrls,
      });
    }
  }
  return matches;
}

/**
 * R2: Resolve verified allowlisted official authority portal/listing seed URLs
 * for zero-URL nationwide discovery (covers both 11 adapters and directory-listed boards).
 */
export function resolveAuthoritySeedUrls(query: string, boardName?: string): string[] {
  const combined = `${boardName || ""} ${query || ""}`.trim();
  const authorities = resolveMatchingAuthorities(combined);
  const out: string[] = [];
  const seen = new Set<string>();
  const add = (raw: string) => {
    const clean = String(raw || "").trim();
    if (!clean || seen.has(clean)) return;
    if (!isAllowlistedOfficialUrl(clean)) return;
    if (checkPreAiDenyList({ url: clean }).denied) return;
    seen.add(clean);
    out.push(clean);
  };
  for (const auth of authorities) {
    for (const u of auth.listingUrls || []) add(u);
    for (const h of auth.officialHosts || []) add(`https://${h}/`);
  }
  return out;
}

function isVaultDocEligibleForVerifiedCatalog(row: {
  verification_status?: string | null;
  capture_method?: string | null;
  approved_at?: number | null;
  revoked_at?: number | null;
  is_latest?: number | boolean | null;
  doc_type?: string | null;
  source_url?: string | null;
  verifier_version?: string | null;
  verify_json?: string | null;
  sha256?: string | null;
}): boolean {
  if (!hasEligibleLocalProof(String(row.verifier_version||""),row.verify_json||undefined,row.sha256||undefined,row.source_url||undefined)) return false;
  if (String(row.verification_status || "") !== "verified_official" || row.capture_method!=="worker_fetch") return false;
  if (row.approved_at === null || row.approved_at === undefined || Number(row.approved_at) <= 0) return false;
  if (row.revoked_at !== null && row.revoked_at !== undefined) return false;
  if (row.is_latest === 0 || row.is_latest === false) return false;
  const docType = String(row.doc_type || "");
  if (docType !== "syllabus" && docType !== "notification_with_syllabus") return false;
  const sourceUrl = String(row.source_url || "").trim();
  if (!sourceUrl || !isAllowlistedOfficialUrl(sourceUrl)) return false;
  return true;
}

export { isVaultDocEligibleForVerifiedCatalog };

function buildRowAliasesForVaultDoc(row: {
  exam_name?: string | null;
  board_name?: string | null;
  board_key?: string | null;
  department?: string | null;
  subject?: string | null;
  paper?: string | null;
  official_year?: number | null;
}): string[] {
  const seen = new Set<string>();
  const aliases: string[] = [];
  const add = (val: string) => {
    const clean = val.trim();
    if (!clean) return;
    const key = normalizeCatalogQuery(clean);
    if (!key || seen.has(key)) return;
    seen.add(key);
    aliases.push(clean);
  };
  const boardRaw = String(row.board_name || "");
  const boardKey = String(row.board_key || "") || canonicalBoard(boardRaw || String(row.exam_name || ""));
  if (boardRaw) add(boardRaw);
  if (boardKey) add(boardKey);
  for (const extra of EXTRA_AUTHORITY_DIRECTORY) {
    if (extra.boardKey === boardKey) {
      for (const a of extra.aliases) add(a);
    }
  }
  if (row.department) add(String(row.department));
  if (row.subject) add(String(row.subject));
  if (row.paper) add(String(row.paper));
  if (row.official_year && Number(row.official_year) >= 1990) add(String(row.official_year));
  return aliases.slice(0, 20);
}

/**
 * R1: Trusted, idempotent catalog sync for an authoritative `official_documents` row
 * using existing migration `0079` (`official_exam_catalog_entries`) — zero schema changes.
 * - Populates/refreshes `cat_vdoc_<docId>` strictly when `isVaultDocEligibleForVerifiedCatalog(row)` holds.
 * - Immediately deletes stale (`is_latest=0`), revoked, downgraded, unapproved, or mirror rows.
 * - Never crashes legacy DBs missing migration 0079.
 */
export async function syncCatalogEligibilityForDocument(
  db: D1Database | undefined,
  docIdOrSha: string,
  nowMs = Date.now()
): Promise<{ synced: boolean; eligible: boolean; entryId: string }> {
  const key = String(docIdOrSha || "").trim();
  if (!db || !key) return { synced: false, eligible: false, entryId: "" };

  let row: any = null;
  try {
    row = await db
      .prepare(
        `SELECT id, sha256, board_name, exam_key, exam_name, official_year,
                source_url, verification_status, capture_method, doc_type, approved_at, revoked_at,
                is_latest, department, subject, paper, verifier_version, verify_json
         FROM official_documents
         WHERE id = ? OR sha256 = ? OR storage_ref = ?
         LIMIT 1`
      )
      .bind(key, key.toLowerCase(), key)
      .first<any>();
  } catch (err) {
    if (isMissingTableError(err, "official_documents")) {
      return { synced: false, eligible: false, entryId: "" };
    }
    throw err;
  }
  if (!row || !row.id) return { synced: false, eligible: false, entryId: "" };

  const docId = String(row.id);
  const entryId = `cat_vdoc_${docId}`;
  const eligible = isVaultDocEligibleForVerifiedCatalog(row);
  const displayName = String(row.exam_name || row.exam_key || "").trim();
  const normName = normalizeCatalogQuery(displayName);

  try {
    if (!eligible || !displayName || normName.length < 2) {
      await db.prepare("DELETE FROM official_exam_catalog_entries WHERE id = ?").bind(entryId).run();
      return { synced: true, eligible: false, entryId };
    }

    const boardName = String(row.board_name || "").trim();
    const resolvedAuth = resolveMatchingAuthorities(boardName || displayName)[0];
    const boardKey = resolvedAuth?.boardKey || canonicalBoard(boardName || displayName) || "";
    const extraAuth = EXTRA_AUTHORITY_DIRECTORY.find((a) => a.boardKey === boardKey);
    const stateCode = extraAuth?.stateCode ||
      (boardKey === "rpsc" || boardKey === "rssb" || boardKey === "raj_police" || boardKey === "reet" ? "RJ" : "IN");
    const aliases = buildRowAliasesForVaultDoc({
      exam_name: displayName,
      board_name: boardName,
      board_key: boardKey,
      department: row.department,
      subject: row.subject,
      paper: row.paper,
      official_year: row.official_year,
    });
    const officialYear = row.official_year && Number(row.official_year) >= 1990 ? Number(row.official_year) : null;
    const sourceUrl = String(row.source_url || "").trim();
    const verifiedAt = Number(row.approved_at || nowMs);

    await db
      .prepare(
        `INSERT INTO official_exam_catalog_entries (
           id, normalized_name, display_name, aliases_json, board_key, board_name,
           state_code, category, portal_url, listing_url, official_year,
           source_category, last_verified_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'vault_verified', ?, ?)
         ON CONFLICT(id) DO UPDATE SET
           normalized_name = excluded.normalized_name,
           display_name = excluded.display_name,
           aliases_json = excluded.aliases_json,
           board_key = excluded.board_key,
           board_name = excluded.board_name,
           state_code = excluded.state_code,
           portal_url = excluded.portal_url,
           listing_url = excluded.listing_url,
           official_year = excluded.official_year,
           source_category = 'vault_verified',
           last_verified_at = excluded.last_verified_at,
           updated_at = excluded.updated_at`
      )
      .bind(
        entryId,
        normName,
        displayName,
        JSON.stringify(aliases),
        boardKey,
        boardName,
        stateCode,
        "",
        sourceUrl,
        sourceUrl,
        officialYear,
        verifiedAt,
        nowMs
      )
      .run();

    return { synced: true, eligible: true, entryId };
  } catch (err) {
    const msg = String((err as any)?.message || err || "");
    if (/no such table:\s*official_exam_catalog_entries/i.test(msg)) {
      return { synced: false, eligible, entryId };
    }
    throw err;
  }
}

function isExactIdentityToken(tok: string): boolean {
  // Numbers (2, 20, 2026), alphanumeric codes (2a, 3b), and short 1-2 char tokens (c, d, po, je)
  // MUST match exact whole tokens to prevent Group 2 -> 20/2A or Group C -> Group D collisions.
  return /\d/.test(tok) || tok.length <= 2;
}

function extractNormalizedQualifierPairs(rawInputs: Array<string | number | null | undefined>): Map<string, Set<string>> {
  const pairs = new Map<string, Set<string>>();
  const add = (kind: string, val: string) => {
    let set = pairs.get(kind);
    if (!set) {
      set = new Set<string>();
      pairs.set(kind, set);
    }
    set.add(val);
  };
  for (const raw of rawInputs) {
    if (raw === null || raw === undefined) continue;
    const norm = normalizeCatalogQuery(String(raw))
      .replace(/\b(paper|group|part|tier|stage|grade)\s+ii\s*a\b/g, "$1 2a")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iia\b/g, "$1 2a")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iv\b/g, "$1 4")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+iii\b/g, "$1 3")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+ii\b/g, "$1 2")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+vi\b/g, "$1 6")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+v\b/g, "$1 5")
      .replace(/\b(paper|group|part|tier|stage|grade)\s+i\b/g, "$1 1")
      .replace(/\b(\d+)\s+a\b/g, "$1a");
    for (const m of norm.matchAll(/\b(paper|group|part|tier|stage|grade)\s+([a-z0-9]+)\b/g)) {
      add(m[1], m[2]);
    }
  }
  return pairs;
}

function matchesQualifierPairs(
  queryPairs: Map<string, Set<string>>,
  candPairs: Map<string, Set<string>>
): boolean {
  for (const [kind, vals] of queryPairs.entries()) {
    const cVals = candPairs.get(kind);
    if (!cVals) return false;
    for (const v of vals) {
      if (!cVals.has(v)) return false;
    }
  }
  return true;
}

function rowMatchesAllQueryTokens(haystackTokens: Set<string>, queryTokens: string[]): { matched: boolean; exactCount: number } {
  let exactCount = 0;
  for (const qt of queryTokens) {
    if (haystackTokens.has(qt)) {
      exactCount += 1;
      continue;
    }
    if (isExactIdentityToken(qt)) {
      return { matched: false, exactCount: 0 };
    }
    let prefixHit = false;
    for (const ht of haystackTokens) {
      if (ht.startsWith(qt)) {
        prefixHit = true;
        break;
      }
    }
    if (!prefixHit) return { matched: false, exactCount: 0 };
  }
  return { matched: true, exactCount };
}

function sqlTokenFilterHints(queryTokens: string[], boardKeys: string[]): string[] {
  const boardSet = new Set(boardKeys.map((b) => b.toLowerCase()));
  // Prefer selective non-board tokens (up to 4) so board partition scans filter tightly in SQL.
  const nonBoard = queryTokens.filter((t) => !boardSet.has(t.toLowerCase()) && t.length >= 2);
  const pool = nonBoard.length > 0 ? nonBoard : queryTokens.filter((t) => t.length >= 2);
  return pool.slice().sort((a, b) => b.length - a.length).slice(0, 4);
}

/**
 * R2/R3 + EVE-P3-4A R1/R4: Deterministic local catalog search on existing `0079` schema:
 *   1) `official_exam_catalog_entries` (uses `idx_exam_catalog_board_state` / `idx_exam_catalog_norm_name`),
 *      revalidating every `cat_vdoc_*` row against authoritative `official_documents` (zero read-path writes).
 *   2) Eligible `official_documents` Vault rows (verified_official + approved + unrevoked + latest + allowlisted URL).
 *   3) Authority directory matches (Hindi/regional/abbreviations, zero HSSC/JSSC->SSC collision).
 * ZERO AI calls, ZERO D1 writes per keystroke. Distinguishes missing legacy schema from real D1 errors.
 */
export async function searchOfficialExamCatalogLocal(
  db: D1Database,
  rawQuery: string,
  limit = 12
): Promise<{ matches: CatalogSearchMatch[]; authorities: AuthorityDirectoryEntry[]; elapsedMs: number }> {
  const started = Date.now();
  const boundedLimit = Math.max(1, Math.min(25, Math.floor(limit || 12)));
  const norm = normalizeCatalogQuery(rawQuery);
  const authorities = resolveMatchingAuthorities(rawQuery);
  if (!norm || norm.length < 2) {
    return { matches: [], authorities, elapsedMs: Date.now() - started };
  }
  const constableChoices=unscopedRajasthanConstableChoices(rawQuery);
  if (constableChoices.length) {
    const matches=constableChoices.slice(0,boundedLimit).map(displayName=>({
      id:"scope_"+normalizeCatalogQuery(displayName).replace(/ /g,"_"),displayName,
      boardKey:"raj_police",boardName:"Rajasthan Police",category:"Police & Defence",stateCode:"RJ",
      officialYear:Number(displayName.match(/\b(?:19|20)\d{2}\b/)?.[0])||null,
      portalSeedUrl:"https://police.rajasthan.gov.in/",sourceCategory:"scope_option" as const,
      score:40,requiresScopeSelection:false,
    }));
    return {matches,authorities:[],elapsedMs:Date.now()-started};
  }
  // A department name is a scope picker, never a fillable exam. Reuse registry families
  // only on exact broad queries; qualified queries keep every user-specified token.
  const family = OFFICIAL_EXAM_REGISTRY_HINTS.find(h => h.selectionDimension === "post" &&
    h.keywords.some(k => normalizeCatalogQuery(k) === norm));
  if (family) {
    const prefix = normalizeCatalogQuery(family.conductingBoard) + " ";
    const options = OFFICIAL_EXAM_REGISTRY_HINTS.filter(h => h !== family && h.post &&
      normalizeCatalogQuery(h.officialName).startsWith(prefix) && isAllowlistedOfficialUrl(h.officialWebsiteUrl));
    if (options.length > 1) {
      const matches = options.slice(0, boundedLimit).map(h => ({
        id: "scope_" + normalizeCatalogQuery(explicitRegistryPostLabel(h)).replace(/ /g, "_"),
        displayName: explicitRegistryPostLabel(h), boardKey: canonicalBoard(h.conductingBoard),
        boardName: h.conductingBoard, category: h.category, stateCode: authorities[0]?.stateCode || "IN",
        officialYear: null, portalSeedUrl: h.officialWebsiteUrl, sourceCategory: "scope_option" as const,
        score: 40, requiresScopeSelection: false,
      }));
      return { matches, authorities: [], elapsedMs: Date.now() - started };
    }
  }
  // Preserve ALL decisive query tokens (do NOT drop short words like c, d, 2, 2a, 1, 2026 beyond 4 longest!).
  const queryTokens = extractSearchTokens([norm], MAX_QUERY_TOKENS);
  const queryQualifierPairs = extractNormalizedQualifierPairs([norm]);
  const normCanonTokens = queryTokens.join(" ");
  const likePattern = `%${escapeLikePattern(norm)}%`;
  const boardKeys = authorities.map((a) => a.boardKey).filter(Boolean).slice(0, 4);
  const results: CatalogSearchMatch[] = [];
  const seenIds = new Set<string>();
  const seenDocKeys = new Set<string>();
  const rawCatalogRows: any[] = [];
  const seenRawCatIds = new Set<string>();
  const pushRawCat = (rows: any[] | undefined) => {
    for (const r of rows || []) {
      const id = String(r.id || "");
      if (!id || seenRawCatIds.has(id)) continue;
      seenRawCatIds.add(id);
      rawCatalogRows.push(r);
    }
  };

  // 1) Dynamic nationwide catalog table (0079 — index-scoped seeks + single LEFT JOIN revalidation)
  // Using LEFT JOIN avoids D1's 100-bind-parameter limit and excludes stale cat_vdoc_* BEFORE LIMIT.
  const vdocJoinCols = `c.id, c.display_name, c.normalized_name, c.aliases_json, c.board_key, c.board_name,
                        c.state_code, c.category, c.portal_url, c.official_year, c.source_category, c.last_verified_at,
                        d.source_url AS live_doc_source_url, d.verifier_version AS live_verifier_version, d.verify_json AS live_verify_json, d.sha256 AS live_doc_sha256`;
  const vdocJoinClause = `LEFT JOIN official_documents d ON c.id LIKE 'cat_vdoc_%' AND d.id = SUBSTR(c.id, 10)`;
  const vdocEligiblePred = `(
    c.id NOT LIKE 'cat_vdoc_%'
    OR (
      d.id IS NOT NULL
      AND d.verification_status = 'verified_official'
      AND d.approved_at IS NOT NULL AND d.approved_at > 0
      AND d.revoked_at IS NULL
      AND d.is_latest = 1
      AND d.capture_method = 'worker_fetch' AND d.verifier_version = '${LOCAL_VERIFIER_VERSION}'
      AND d.doc_type IN ('syllabus', 'notification_with_syllabus')
      AND d.source_url IS NOT NULL AND d.source_url != ''
    )
  )`;
  let vaultTableAvailable = true;

  const runCatalogQuery = async (
    buildSql: (withJoin: boolean) => string,
    binds: Array<string | number>
  ): Promise<any[]> => {
    try {
      const res = await db.prepare(buildSql(vaultTableAvailable)).bind(...binds).all<any>();
      return res.results || [];
    } catch (err) {
      if (vaultTableAvailable && isMissingTableError(err, "official_documents")) {
        vaultTableAvailable = false;
        const res = await db.prepare(buildSql(false)).bind(...binds).all<any>();
        return res.results || [];
      }
      throw err;
    }
  };

  try {
    // Fast exact/prefix B-tree seek first so an exact older match is NEVER dropped by a 250-row board cap!
    const exactPrefixRows = await runCatalogQuery(
      (withJoin) =>
        withJoin
          ? `SELECT ${vdocJoinCols}
             FROM official_exam_catalog_entries c
             ${vdocJoinClause}
             WHERE c.normalized_name >= ? AND c.normalized_name < ?
               AND ${vdocEligiblePred}
             ORDER BY c.normalized_name ASC
             LIMIT ?`
          : `SELECT id, display_name, normalized_name, aliases_json, board_key, board_name,
                    state_code, category, portal_url, official_year, source_category, last_verified_at
             FROM official_exam_catalog_entries
             WHERE normalized_name >= ? AND normalized_name < ?
             ORDER BY normalized_name ASC
             LIMIT ?`,
      [norm, `${norm}\uffff`, Math.min(TOKEN_LOOKUP_CAP, boundedLimit * 4)]
    );
    pushRawCat(exactPrefixRows);

    if (boardKeys.length > 0) {
      const boardPlaceholders = boardKeys.map(() => "?").join(", ");
      const hints = sqlTokenFilterHints(queryTokens, boardKeys);
      const tokenBinds: string[] = [];
      for (const h of hints) {
        const pat = `%${escapeLikePattern(h)}%`;
        tokenBinds.push(pat, pat);
      }
      const boardRows = await runCatalogQuery(
        (withJoin) =>
          withJoin
            ? `SELECT ${vdocJoinCols}
               FROM official_exam_catalog_entries c
               ${vdocJoinClause}
               WHERE c.board_key IN (${boardPlaceholders})
                 ${hints.length ? `AND ${hints.map(() => "(c.normalized_name LIKE ? ESCAPE '\\' OR LOWER(c.aliases_json) LIKE ? ESCAPE '\\')").join(" AND ")}` : ""}
                 AND ${vdocEligiblePred}
               ORDER BY COALESCE(c.last_verified_at, 0) DESC, c.updated_at DESC
               LIMIT ?`
            : `SELECT id, display_name, normalized_name, aliases_json, board_key, board_name,
                      state_code, category, portal_url, official_year, source_category, last_verified_at
               FROM official_exam_catalog_entries
               WHERE board_key IN (${boardPlaceholders})
                 ${hints.length ? `AND ${hints.map(() => "(normalized_name LIKE ? ESCAPE '\\' OR LOWER(aliases_json) LIKE ? ESCAPE '\\')").join(" AND ")}` : ""}
               ORDER BY COALESCE(last_verified_at, 0) DESC, updated_at DESC
               LIMIT ?`,
        [...boardKeys, ...tokenBinds, TOKEN_LOOKUP_CAP]
      );
      pushRawCat(boardRows);

      // Bounded board fallback for Roman/Devanagari variants when SQL token filter returned few rows.
      if (rawCatalogRows.length < boundedLimit && hints.length > 0) {
        const fbRows = await runCatalogQuery(
          (withJoin) =>
            withJoin
              ? `SELECT ${vdocJoinCols}
                 FROM official_exam_catalog_entries c
                 ${vdocJoinClause}
                 WHERE c.board_key IN (${boardPlaceholders})
                   AND ${vdocEligiblePred}
                 ORDER BY COALESCE(c.last_verified_at, 0) DESC, c.updated_at DESC
                 LIMIT ?`
              : `SELECT id, display_name, normalized_name, aliases_json, board_key, board_name,
                        state_code, category, portal_url, official_year, source_category, last_verified_at
                 FROM official_exam_catalog_entries
                 WHERE board_key IN (${boardPlaceholders})
                 ORDER BY COALESCE(last_verified_at, 0) DESC, updated_at DESC
                 LIMIT ?`,
          [...boardKeys, TOKEN_LOOKUP_CAP]
        );
        pushRawCat(fbRows);
      }
    } else if (rawCatalogRows.length < boundedLimit) {
      // Bounded secondary lookup for middle-word & alias queries (e.g. "Group 2", Hindi aliases)
      const hints = sqlTokenFilterHints(queryTokens, []);
      if (hints.length > 0) {
        const tokenBinds: string[] = [];
        for (const h of hints) {
          const pat = `%${escapeLikePattern(h)}%`;
          tokenBinds.push(pat, pat);
        }
        const aliasRows = await runCatalogQuery(
          (withJoin) =>
            withJoin
              ? `SELECT ${vdocJoinCols}
                 FROM official_exam_catalog_entries c
                 ${vdocJoinClause}
                 WHERE ${hints.map(() => "(c.normalized_name LIKE ? ESCAPE '\\' OR LOWER(c.aliases_json) LIKE ? ESCAPE '\\')").join(" AND ")}
                   AND ${vdocEligiblePred}
                 ORDER BY COALESCE(c.last_verified_at, 0) DESC, c.updated_at DESC
                 LIMIT ?`
              : `SELECT id, display_name, normalized_name, aliases_json, board_key, board_name,
                        state_code, category, portal_url, official_year, source_category, last_verified_at
                 FROM official_exam_catalog_entries
                 WHERE ${hints.map(() => "(normalized_name LIKE ? ESCAPE '\\' OR LOWER(aliases_json) LIKE ? ESCAPE '\\')").join(" AND ")}
                 ORDER BY COALESCE(last_verified_at, 0) DESC, updated_at DESC
                 LIMIT ?`,
          [...tokenBinds, Math.min(TOKEN_LOOKUP_CAP, boundedLimit * 10)]
        );
        pushRawCat(aliasRows);
      }
    }
  } catch (err) {
    if (!isMissingTableError(err, "official_exam_catalog_entries")) {
      throw err;
    }
  }

  for (const r of rawCatalogRows) {
    if (String(r.id||"").startsWith("cat_vdoc_") && !hasEligibleLocalProof(String(r.live_verifier_version||""),r.live_verify_json,r.live_doc_sha256,r.live_doc_source_url)) continue;
    const id = String(r.id || "");
    if (!id || seenIds.has(id)) continue;
    const rawCat = String(r.source_category || "directory_seed");

    // Final JS host-allowlist verification on live joined official_documents.source_url
    if (id.startsWith("cat_vdoc_") && vaultTableAvailable) {
      const liveSrc = String(r.live_doc_source_url || "").trim();
      if (!liveSrc || !isAllowlistedOfficialUrl(liveSrc)) {
        continue;
      }
    }

    let aliases: string[] = [];
    try {
      const parsed = JSON.parse(String(r.aliases_json || "[]"));
      if (Array.isArray(parsed)) aliases = parsed.map((x) => String(x || ""));
    } catch {
      aliases = [];
    }
    const hayTokens = new Set(
      extractSearchTokens([r.display_name, r.normalized_name, r.board_key, r.board_name, r.official_year, ...aliases], 96)
    );
    const matchInfo =
      queryTokens.length > 0
        ? rowMatchesAllQueryTokens(hayTokens, queryTokens)
        : { matched: true, exactCount: 0 };
    if (!matchInfo.matched) continue;
    if (queryQualifierPairs.size > 0) {
      const candPairs = extractNormalizedQualifierPairs([r.display_name, r.normalized_name, ...aliases]);
      if (!matchesQualifierPairs(queryQualifierPairs, candPairs)) continue;
    }

    seenIds.add(id);
    if (id.startsWith("cat_vdoc_")) seenDocKeys.add(id.slice("cat_vdoc_".length));
    const portalUrl = String(r.portal_url || "").trim();
    const verifiedEligible =
      rawCat === "vault_verified" &&
      r.last_verified_at !== null &&
      r.last_verified_at !== undefined &&
      Number(r.last_verified_at) > 0 &&
      Boolean(portalUrl && isAllowlistedOfficialUrl(portalUrl));
    const effectiveCategory: CatalogSearchMatch["sourceCategory"] =
      rawCat === "vault_verified"
        ? (verifiedEligible ? "vault_verified" : "admin_curated")
        : rawCat === "adapter_listing" || rawCat === "admin_curated"
          ? rawCat
          : "directory_seed";
    const rowNorm = normalizeCatalogQuery(String(r.normalized_name || r.display_name || ""));
    const exactNormMatch = rowNorm === norm || (normCanonTokens.length > 0 && extractSearchTokens([rowNorm], MAX_QUERY_TOKENS).join(" ") === normCanonTokens);
    const baseScore = effectiveCategory === "vault_verified" ? 100 : effectiveCategory === "admin_curated" ? 80 : 70;
    const matchBonus = (exactNormMatch ? 1000 : 0) + (matchInfo.exactCount * 20);
    results.push({
      id,
      displayName: String(r.display_name || ""),
      boardKey: String(r.board_key || ""),
      boardName: String(r.board_name || ""),
      stateCode: String(r.state_code || "IN"),
      category: String(r.category || ""),
      officialYear: r.official_year ? Number(r.official_year) : null,
      portalSeedUrl: portalUrl,
      sourceCategory: effectiveCategory,
      score: baseScore + matchBonus,
      requiresScopeSelection: effectiveCategory === "directory_seed",
    });
  }

  // 2) Eligible Vault documents (strict provenance: verified_official + approved + unrevoked + latest + allowlisted URL)
  if (vaultTableAvailable) {
    try {
      const vaultRes = await db
        .prepare(
          `SELECT id, exam_name, board_name, official_year, source_url, subject, paper,
                  department, verification_status, capture_method, doc_type, approved_at, revoked_at, is_latest, verifier_version, verify_json, sha256
           FROM official_documents
           WHERE is_latest = 1
             AND doc_type IN ('syllabus', 'notification_with_syllabus')
             AND revoked_at IS NULL
             AND approved_at IS NOT NULL
             AND verification_status = 'verified_official' AND capture_method = 'worker_fetch' AND verifier_version = '${LOCAL_VERIFIER_VERSION}'
             AND (LOWER(exam_name) LIKE ? ESCAPE '\\' OR LOWER(board_name) LIKE ? ESCAPE '\\')
           ORDER BY COALESCE(official_year, 0) DESC, updated_at DESC
           LIMIT ?`
        )
        .bind(likePattern, likePattern, Math.max(1, Math.min(20, boundedLimit)))
        .all<any>();
      for (const r of vaultRes.results || []) {
        if (!isVaultDocEligibleForVerifiedCatalog(r)) continue;
        const rawDocId = String(r.id || "");
        if (!rawDocId || seenDocKeys.has(rawDocId)) continue;
        const hayTokens = new Set(
          extractSearchTokens([r.exam_name, r.board_name, r.department, r.subject, r.paper, r.official_year], 64)
        );
        const matchInfo =
          queryTokens.length > 0
            ? rowMatchesAllQueryTokens(hayTokens, queryTokens)
            : { matched: true, exactCount: 0 };
        if (!matchInfo.matched) continue;
        if (queryQualifierPairs.size > 0) {
          const candPairs = extractNormalizedQualifierPairs([r.exam_name, r.paper, r.subject, r.department]);
          if (!matchesQualifierPairs(queryQualifierPairs, candPairs)) continue;
        }
        const id = `vault_${rawDocId}`;
        if (seenIds.has(id)) continue;
        seenIds.add(id);
        seenDocKeys.add(rawDocId);
        const rowNorm = normalizeCatalogQuery(String(r.exam_name || ""));
        const exactNormMatch = rowNorm === norm;
        results.push({
          id,
          displayName: String(r.exam_name || ""),
          boardKey: canonicalBoard(String(r.board_name || "")) || "",
          boardName: String(r.board_name || ""),
          stateCode: "IN",
          category: "",
          officialYear: r.official_year ? Number(r.official_year) : null,
          portalSeedUrl: String(r.source_url || ""),
          sourceCategory: "vault_verified",
          score: 100 + (exactNormMatch ? 1000 : 0) + (matchInfo.exactCount * 20),
          requiresScopeSelection: Boolean(!r.paper && !r.subject),
        });
      }
    } catch (err) {
      if (!isMissingTableError(err, "official_documents")) {
        throw err;
      }
    }
  }

  // 3) Authority directory entries are returned separately via `authorities` for portal-seed metadata ONLY.
  //    Never expose generic `directory_seed` entries as selectable exam items (EVE-4B Batch 2.1 R3).
  //    R5 (EVE-4B Batch 2.2): Collapse multiple official cycles for the same canonical exam to the
  //    latest applicable confirmed cycle while keeping distinct exams/papers separate.
  const currentMaxYear = new Date().getUTCFullYear() + 1;
  const isWithdrawnOrTentative = (name: string): boolean =>
    /\b(withdrawn|superseded|cancelled|canceled|archived|tentative|unconfirmed|upcoming|expected)\b/i.test(name);
  const effectiveYearOf = (item: CatalogSearchMatch): number => {
    const y = item.officialYear && item.officialYear >= 1990 && item.officialYear <= 2100 ? item.officialYear : 0;
    return y > 0 && y <= currentMaxYear ? y : 0;
  };
  const canonicalCycleKey = (item: CatalogSearchMatch): string => {
    const stripped = normalizeCatalogQuery(item.displayName)
      .replace(/\b(?:199\d|20\d{2})\s*[-–/]\s*(?:\d{2}|(?:199\d|20\d{2}))\b/g, " ")
      .replace(/\b(?:199\d|20\d{2})\b/g, " ")
      .replace(/\s+/g, " ")
      .trim();
    return `${item.boardKey}|${stripped}`;
  };
  const bestByCycle = new Map<string, CatalogSearchMatch>();
  const unkeyedResults: CatalogSearchMatch[] = [];
  const preferCandidate = (incumbent: CatalogSearchMatch, candidate: CatalogSearchMatch): boolean => {
    const badInc = isWithdrawnOrTentative(incumbent.displayName) ? 1 : 0;
    const badCand = isWithdrawnOrTentative(candidate.displayName) ? 1 : 0;
    if (badCand !== badInc) return badCand < badInc;
    const yrDiff = effectiveYearOf(candidate) - effectiveYearOf(incumbent);
    if (yrDiff !== 0) return yrDiff > 0;
    if (candidate.score !== incumbent.score) return candidate.score > incumbent.score;
    return candidate.displayName.localeCompare(incumbent.displayName) < 0;
  };
  for (const item of results) {
    const key = canonicalCycleKey(item);
    if (!key || key.endsWith("|")) {
      unkeyedResults.push(item);
      continue;
    }
    const incumbent = bestByCycle.get(key);
    if (!incumbent || preferCandidate(incumbent, item)) {
      bestByCycle.set(key, item);
    }
  }
  const collapsedResults: CatalogSearchMatch[] = [...bestByCycle.values(), ...unkeyedResults];
  collapsedResults.sort((a, b) => {
    const badA = isWithdrawnOrTentative(a.displayName) ? 1 : 0;
    const badB = isWithdrawnOrTentative(b.displayName) ? 1 : 0;
    if (badA !== badB) return badA - badB;
    if (b.score !== a.score) return b.score - a.score;
    const yrDiff = effectiveYearOf(b) - effectiveYearOf(a);
    if (yrDiff !== 0) return yrDiff;
    return a.displayName.localeCompare(b.displayName);
  });
  return {
    matches: collapsedResults.slice(0, boundedLimit),
    authorities,
    elapsedMs: Date.now() - started,
  };
}

/**
 * R1: Build a strictly redacted discovery trace event.
 * NEVER includes auth tokens, raw user queries, PII, PDF bytes, or signed URLs.
 */
export function buildSafeDiscoveryTrace(params: {
  stage: string;
  elapsedMs: number;
  candidateCount: number;
  rejectedCount: number;
  sourceCategory: string;
  outcome: string;
  appVersion?: string;
  workerVersion?: string;
}): SafeDiscoveryTraceEvent {
  return {
    stage: String(params.stage || "").slice(0, 48),
    elapsedMs: Math.max(0, Math.round(Number(params.elapsedMs || 0))),
    candidateCount: Math.max(0, Math.floor(Number(params.candidateCount || 0))),
    rejectedCount: Math.max(0, Math.floor(Number(params.rejectedCount || 0))),
    sourceCategory: String(params.sourceCategory || "unknown").slice(0, 40),
    outcome: String(params.outcome || "unknown").slice(0, 64),
    ...(params.appVersion ? { appVersion: String(params.appVersion).slice(0, 32) } : {}),
    ...(params.workerVersion ? { workerVersion: String(params.workerVersion).slice(0, 32) } : {}),
  };
}

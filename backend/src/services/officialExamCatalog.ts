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
import { OFFICIAL_BOARD_ADAPTERS } from "./officialBoardAdapters";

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
  sourceCategory: "directory_seed" | "vault_verified" | "adapter_listing" | "admin_curated";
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
    officialHosts: ["upsc.gov.in"],
    aliases: ["upsc", "union public service commission", "संघ लोक सेवा आयोग"],
  },
  {
    boardKey: "ssc",
    displayName: "Staff Selection Commission (SSC)",
    stateCode: "IN",
    officialHosts: ["ssc.gov.in", "ssc.nic.in"],
    aliases: ["ssc", "staff selection commission", "कर्मचारी चयन आयोग"],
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
    aliases: ["mppsc", "mp psc", "madhya pradesh public service commission"],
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
    aliases: ["gpsc", "gujarat public service commission"],
  },
  {
    boardKey: "mpsc",
    displayName: "Maharashtra Public Service Commission (MPSC)",
    stateCode: "MH",
    officialHosts: ["mpsc.gov.in"],
    aliases: ["mpsc", "maharashtra public service commission"],
  },
  {
    boardKey: "kpsc",
    displayName: "Karnataka Public Service Commission (KPSC)",
    stateCode: "KA",
    officialHosts: ["kpsc.kar.nic.in"],
    aliases: ["kpsc", "karnataka public service commission"],
  },
  {
    boardKey: "tnpsc",
    displayName: "Tamil Nadu Public Service Commission (TNPSC)",
    stateCode: "TN",
    officialHosts: ["tnpsc.gov.in"],
    aliases: ["tnpsc", "tamil nadu public service commission"],
  },
  {
    boardKey: "hssc",
    displayName: "Haryana Staff Selection Commission (HSSC)",
    stateCode: "HR",
    officialHosts: ["hssc.gov.in"],
    aliases: ["hssc", "haryana staff selection commission"],
  },
];

const DEVANAGARI_DIGITS = "०१२३४५६७८९";

export function normalizeCatalogQuery(raw: string): string {
  const mappedDigits = String(raw || "").replace(/[०-९]/g, (d) => String(DEVANAGARI_DIGITS.indexOf(d)));
  return mappedDigits
    .toLowerCase()
    .replace(/[._/\-–—(),:;]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

const NON_SYLLABUS_PATH_RE =
  /\/(?:static\/)?(?:result|results|admit[\s_-]*card|hall[\s_-]*ticket|answer[\s_-]*key|cutoff|cut[\s_-]*off|merit[\s_-]*list|score[\s_-]*card|interview[\s_-]*schedule|withdrawn|cancelled)\b/i;

const EXTENSIONLESS_PDF_HINT_RE = /\b(download|getfile|viewpdf|doc|file|pdf|attachment|syllabus|notification)\b/i;

/**
 * R6: Classify every candidate URL BEFORE consuming fetch budget.
 * - Bare homepages & listings remain 'discovery_seed_*' (NEVER attachable PDF URLs).
 * - Wrong /result/, /admit-card/, /answer-key/, /cutoff/, withdrawn URLs are rejected immediately.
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
  const pathLower = `${parsed.pathname}${parsed.search}`.toLowerCase();
  if (NON_SYLLABUS_PATH_RE.test(pathLower)) {
    return "rejected_non_syllabus";
  }
  const cleanPath = parsed.pathname.replace(/\/+$/, "");
  if (!cleanPath || cleanPath === "/") {
    return "discovery_seed_homepage";
  }
  if (parsed.pathname.toLowerCase().endsWith(".pdf")) {
    return "direct_pdf";
  }
  if (EXTENSIONLESS_PDF_HINT_RE.test(pathLower) && parsed.search.length > 0) {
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

export function resolveMatchingAuthorities(query: string): AuthorityDirectoryEntry[] {
  const norm = normalizeCatalogQuery(query);
  if (!norm) return [];
  const tokens = norm.split(" ").filter((t) => t.length >= 2);
  const seen = new Set<string>();
  const matches: AuthorityDirectoryEntry[] = [];

  for (const extra of EXTRA_AUTHORITY_DIRECTORY) {
    const hit = extra.aliases.some((a) => norm.includes(normalizeCatalogQuery(a))) ||
      tokens.some((t) => t === extra.boardKey);
    if (hit && !seen.has(extra.boardKey)) {
      seen.add(extra.boardKey);
      matches.push(extra);
    }
  }
  for (const adapter of OFFICIAL_BOARD_ADAPTERS) {
    if (adapter.id === "generic_official" || seen.has(adapter.canonicalBoardId)) continue;
    const hit = adapter.matchKeywords.some((re) => re.test(query));
    if (hit) {
      seen.add(adapter.canonicalBoardId);
      matches.push({
        boardKey: adapter.canonicalBoardId,
        displayName: adapter.displayName,
        stateCode: adapter.canonicalBoardId.startsWith("raj") || adapter.canonicalBoardId === "rpsc" || adapter.canonicalBoardId === "rssb" || adapter.canonicalBoardId === "rbse_reet" ? "RJ" : "IN",
        officialHosts: adapter.officialHosts,
        aliases: [adapter.canonicalBoardId],
      });
    }
  }
  return matches;
}

/**
 * R2/R3: Fast deterministic local catalog search across DB catalog entries + Vault approved
 * docs + authority directory — ZERO AI calls, ZERO D1 writes per keystroke!
 */
export async function searchOfficialExamCatalogLocal(
  db: D1Database,
  rawQuery: string,
  limit = 12
): Promise<{ matches: CatalogSearchMatch[]; authorities: AuthorityDirectoryEntry[]; elapsedMs: number }> {
  const started = Date.now();
  const norm = normalizeCatalogQuery(rawQuery);
  const authorities = resolveMatchingAuthorities(rawQuery);
  if (!norm || norm.length < 2) {
    return { matches: [], authorities, elapsedMs: Date.now() - started };
  }
  const likePattern = `%${norm}%`;
  const results: CatalogSearchMatch[] = [];
  const seenIds = new Set<string>();

  // 1) Dynamic nationwide catalog table (0079) — searchable without APK release or per-exam code!
  try {
    const catRes = await db
      .prepare(
        `SELECT id, display_name, board_key, board_name, state_code, category,
                portal_url, official_year, source_category
         FROM official_exam_catalog_entries
         WHERE normalized_name LIKE ? OR LOWER(aliases_json) LIKE ? OR LOWER(board_key) LIKE ?
         ORDER BY COALESCE(last_verified_at, 0) DESC, updated_at DESC
         LIMIT ?`
      )
      .bind(likePattern, likePattern, likePattern, Math.max(1, Math.min(25, limit)))
      .all<any>();
    for (const r of catRes.results || []) {
      const id = String(r.id || "");
      if (!id || seenIds.has(id)) continue;
      seenIds.add(id);
      results.push({
        id,
        displayName: String(r.display_name || ""),
        boardKey: String(r.board_key || ""),
        boardName: String(r.board_name || ""),
        stateCode: String(r.state_code || "IN"),
        category: String(r.category || ""),
        officialYear: r.official_year ? Number(r.official_year) : null,
        portalSeedUrl: String(r.portal_url || ""),
        sourceCategory: r.source_category || "directory_seed",
        score: 90,
        requiresScopeSelection: false,
      });
    }
  } catch {
    // Migration 0079 not yet applied on legacy DB — continue cleanly.
  }

  // 2) Existing approved Vault documents (including offerings without an exam row yet!)
  try {
    const vaultRes = await db
      .prepare(
        `SELECT id, exam_name, board_name, official_year, source_url, subject, paper
         FROM official_documents
         WHERE approved_at IS NOT NULL AND revoked_at IS NULL
           AND (LOWER(exam_name) LIKE ? OR LOWER(board_name) LIKE ?)
         ORDER BY COALESCE(official_year, 0) DESC, updated_at DESC
         LIMIT ?`
      )
      .bind(likePattern, likePattern, Math.max(1, Math.min(20, limit)))
      .all<any>();
    for (const r of vaultRes.results || []) {
      const id = `vault_${String(r.id || "")}`;
      if (seenIds.has(id)) continue;
      seenIds.add(id);
      results.push({
        id,
        displayName: String(r.exam_name || ""),
        boardKey: "",
        boardName: String(r.board_name || ""),
        stateCode: "IN",
        category: "",
        officialYear: r.official_year ? Number(r.official_year) : null,
        portalSeedUrl: String(r.source_url || ""),
        sourceCategory: "vault_verified",
        score: 100,
        requiresScopeSelection: Boolean(!r.paper && !r.subject),
      });
    }
  } catch {
    // ignore
  }

  // 3) Authority directory matches (so unseen name-only exams on ANY state/central board are immediately discoverable!)
  for (const auth of authorities) {
    const id = `dir_${auth.boardKey}`;
    if (seenIds.has(id)) continue;
    seenIds.add(id);
    results.push({
      id,
      displayName: auth.displayName,
      boardKey: auth.boardKey,
      boardName: auth.displayName,
      stateCode: auth.stateCode,
      category: "",
      officialYear: null,
      portalSeedUrl: auth.officialHosts.length > 0 ? `https://${auth.officialHosts[0]}/` : "",
      sourceCategory: "directory_seed",
      score: 60,
      requiresScopeSelection: true,
    });
  }

  results.sort((a, b) => b.score - a.score);
  return {
    matches: results.slice(0, limit),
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

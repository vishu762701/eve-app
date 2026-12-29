// ============================================================================
// EVE-4B Batch 2.0 (R2): Identity-First Exam Resolver (India + World)
// Strictly separates structured Exam Identity Cards from raw Tavily web URLs.
// Reuses:
//   - migration 0079 official_exam_catalog_entries (searchOfficialExamCatalogLocal)
//   - verified authority registry hints (matchOfficialRegistryHints)
//   - Gemini structured JSON pipeline (provided by caller with failover/D1 cache)
// Guarantees:
//   - At most 5 deduplicated, human-readable Exam Identity Cards
//   - Zero fabricated exams, zero raw coaching/blog URLs in Exam Name dropdown
//   - Server-side validation of untrusted candidate officialDomain
//   - 24h versioned D1 cache + single-flight request coalescing
// ============================================================================

import { z } from "zod";
import {
  InFlightCoalescer,
  inferCategoryFromExamIdentity,
  matchOfficialRegistryHints,
  normalizeExamSearchQuery,
} from "./examDiscoveryBudget";
import { searchOfficialExamCatalogLocal } from "./officialExamCatalog";
import {
  isAllowlistedOfficialUrl,
  isSafePublicHttpsHost,
  isSpamOrCoachingHost,
  sha256Hex,
  SUPPORTED_EXAM_CATEGORIES,
} from "./adminAiCopilot";
import { formatRationalLabel, parseRationalInput, reduceRational } from "../util/examScoring";
import type { AuthUser, Env } from "../types";

export const EXAM_IDENTITY_CACHE_VERSION = "exam-identity-v1";
export const EXAM_IDENTITY_CACHE_KIND = "exam_identity";
export const EXAM_IDENTITY_CACHE_TTL_MS = 24 * 60 * 60 * 1000; // 24h
export const MAX_IDENTITY_CARDS = 5;

const identityCoalescer = new InFlightCoalescer<ExamIdentityResolveResult>();

export const examIdentityCardSchema = z.object({
  officialName: z.string().trim().min(2).max(160),
  conductingBoard: z.string().trim().max(160).default(""),
  category: z.string().trim().max(80).default("General"),
  aliases: z.array(z.string().trim().min(1).max(80)).max(8).default([]),
  paperVariants: z.array(z.string().trim().min(1).max(80)).max(12).optional().default([]),
  officialDomain: z.string().trim().max(200).default(""),
  officialDomainAllowlisted: z.boolean().default(false),
  portalSeedUrl: z.string().trim().max(500).default(""),
  officialYear: z.number().int().min(1990).max(2100).nullable().optional().default(null),
  isBundle: z.boolean().default(false),
  isCatalogLead: z.boolean().default(false),
  timeLimitMinutes: z.number().int().positive().max(600).nullable().optional().default(null),
  negativeMarkFraction: z.string().trim().max(32).default(""),
  shortMeta: z.string().trim().max(140).default(""),
  source: z.enum(["vault_verified", "catalog", "registry", "gemini"]),
  verificationStatus: z.enum(["verified_official", "unverified"]).default("unverified"),
  // R4 (EVE-4B Batch 2.2): 3 independent verification states
  identityVerificationStatus: z.enum(["verified_official", "issuer_backed", "unverified"]).default("unverified"),
  documentVerificationStatus: z.enum(["verified_official", "admin_uploaded", "unverified"]).default("unverified"),
  metadataVerificationStatus: z.enum(["verified_official", "partial", "unverified"]).default("unverified"),
  advisoryFifthOption: z.object({
    suggested: z.boolean().default(false),
    reason: z.string().trim().max(240).default(""),
  }).default({ suggested: false, reason: "" }),
});

export type ExamIdentityCard = z.infer<typeof examIdentityCardSchema>;

export interface ExamIdentityDiagnostics {
  catalogCount: number;
  registryCount: number;
  geminiCount: number;
  returnedCardCount: number;
  cacheHit: boolean;
  aiStatus: string;
  errorCode?: string;
  fallbackAttempted?: boolean;
  officialFallbackCount?: number;
}

export interface ExamIdentityResolveResult {
  query: string;
  identityCards: ExamIdentityCard[];
  cached: boolean;
  policyVersion: string;
  fetchedAt: number;
  diagnostics: ExamIdentityDiagnostics;
}

const BARE_PUBLIC_SUFFIX_RE =
  /^(?:gov|nic|edu|ac|org|com|net|co|io|in|uk|us|jp|au|eu|de|fr|ca|sg)$|^(?:gov|nic|edu|ac|org|co|com|net)\.[a-z]{2}$/i;

/**
 * Validate an untrusted candidate domain (from Gemini, catalog, or registry).
 * Never trusts model output directly: extracts clean hostname only, rejects
 * credentials/IPs/localhost/bare public suffixes/coaching/spam/social hosts.
 */
export function validateCandidateOfficialDomain(raw: string | undefined | null): {
  domain: string;
  allowlisted: boolean;
} {
  const input = String(raw || "").trim();
  if (!input) return { domain: "", allowlisted: false };
  let host = "";
  try {
    const candidate = /^https?:\/\//i.test(input) ? input : `https://${input}`;
    const parsed = new URL(candidate);
    if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
      return { domain: "", allowlisted: false };
    }
    if (parsed.username || parsed.password) {
      return { domain: "", allowlisted: false };
    }
    host = parsed.hostname.toLowerCase().replace(/^www\./, "").replace(/\.+$/, "");
  } catch {
    return { domain: "", allowlisted: false };
  }
  if (!host || !host.includes(".") || BARE_PUBLIC_SUFFIX_RE.test(host)) {
    return { domain: "", allowlisted: false };
  }
  if (!isSafePublicHttpsHost(host) || isSpamOrCoachingHost(host)) {
    return { domain: "", allowlisted: false };
  }
  const allowlisted = isAllowlistedOfficialUrl(`https://${host}/`);
  return { domain: host, allowlisted };
}

function safeCategory(raw: string | undefined | null, examName: string): string {
  const trimmed = String(raw || "").trim();
  const matched = SUPPORTED_EXAM_CATEGORIES.find(
    (c) => c.toLowerCase() === trimmed.toLowerCase()
  );
  if (matched && matched !== "General") return matched;
  const inferred = inferCategoryFromExamIdentity(examName);
  if (inferred) return inferred;
  return matched || "General";
}

function safeNegativeFraction(raw: string | number | null | undefined): string {
  if (raw === null || raw === undefined) return "";
  const txt = String(raw).trim();
  if (!txt) return "";
  try {
    const parsed = parseRationalInput(txt, { allowZero: true });
    if (!parsed) return "";
    const reduced = reduceRational(parsed.num, parsed.den);
    return formatRationalLabel(reduced.num, reduced.den);
  } catch {
    return "";
  }
}

function normalizeDedupKey(name: string, board: string): string {
  const n = normalizeExamSearchQuery(name)
    .replace(/\([^)]*\)/g, " ")
    .replace(/\s+/g, " ")
    .trim();
  const b = normalizeExamSearchQuery(board);
  return `${n}|${b ? b.split(" ")[0] : ""}`;
}

function normalizeNameOnlyKey(name: string): string {
  return normalizeExamSearchQuery(name)
    .replace(/\s+/g, " ")
    .trim();
}

const WITHDRAWN_OR_SUPERSEDED_RE = /\b(withdrawn|superseded|cancelled|canceled|archived|revoked|obsolete)\b/i;
const FUTURE_UNCONFIRMED_RE = /\b(tentative|unconfirmed|expected|upcoming|proposed|draft\s+notification)\b/i;
const RAW_WEB_BADGE_RE = /\[(?:web\s*page|web\s*pdf|unverified\s*pdf)\]/i;

export function extractCycleYearFromLabel(raw: string | undefined | null): number | null {
  const s = String(raw || "");
  const matches = s.match(/\b((?:199\d|20\d{2}))\b/g);
  if (!matches || matches.length === 0) return null;
  let best = 0;
  for (const m of matches) {
    const y = Number(m);
    if (Number.isInteger(y) && y >= 1990 && y <= 2100 && y > best) {
      best = y;
    }
  }
  return best > 0 ? best : null;
}

export function canonicalExamKeyWithoutYear(name: string, board = ""): string {
  // Preserve parenthetical paper/stage/track qualifiers (e.g., "(Paper 1)", "(UG)", "(Prelims)")
  // while stripping only year/cycle tokens so distinct exams/papers never collapse together.
  const n = normalizeExamSearchQuery(name)
    .replace(/\b(?:199\d|20\d{2})\s*[-–/]\s*(?:\d{2}|(?:199\d|20\d{2}))\b/g, " ")
    .replace(/\b(?:199\d|20\d{2})\b/g, " ")
    .replace(/\b(?:cycle|edition|session|notification|syllabus|official|latest)\b/gi, " ")
    .replace(/[()]/g, " ")
    .replace(/\s+/g, " ")
    .trim();
  const b = normalizeExamSearchQuery(board);
  return `${n}|${b ? b.split(" ")[0] : ""}`;
}

export interface CycleCandidateLike {
  officialName: string;
  conductingBoard?: string;
  officialYear?: number | null;
  source?: string;
  shortMeta?: string;
}

/**
 * R5 (EVE-4B Batch 2.2): Collapse multiple official cycles for the same canonical exam
 * to the **latest applicable official cycle** (e.g., 2026 drops superseded 2025/2024).
 * Never blindly picks future unconfirmed cycles (> referenceYear + 1 or tentative/expected),
 * never picks withdrawn/superseded/cancelled entries over active ones, and NEVER collapses
 * distinct exams or papers (e.g., JEE Main vs JEE Advanced, Paper 1 vs Paper 2).
 */
export function collapseLatestApplicableCycles<T extends CycleCandidateLike>(
  items: T[],
  options?: { referenceYear?: number }
): T[] {
  const refYear = options?.referenceYear ?? new Date().getUTCFullYear();
  const maxConfirmedYear = refYear + 1;
  const groups = new Map<string, T[]>();
  const order: string[] = [];

  for (const item of items) {
    const key = canonicalExamKeyWithoutYear(item.officialName, item.conductingBoard || "");
    if (!key || key.startsWith("|")) continue;
    let bucket = groups.get(key);
    if (!bucket) {
      bucket = [];
      groups.set(key, bucket);
      order.push(key);
    }
    bucket.push(item);
  }

  const pickScore = (item: T): { eligible: boolean; year: number; sourceRank: number } => {
    const text = `${item.officialName} ${item.shortMeta || ""}`;
    const withdrawn = WITHDRAWN_OR_SUPERSEDED_RE.test(text);
    const unconfirmedFuture = FUTURE_UNCONFIRMED_RE.test(text);
    const rawYear =
      item.officialYear && item.officialYear >= 1990 && item.officialYear <= 2100
        ? item.officialYear
        : extractCycleYearFromLabel(item.officialName);
    const effectiveYear = rawYear && rawYear <= maxConfirmedYear ? rawYear : 0;
    const isTooFarFuture = rawYear !== null && rawYear > maxConfirmedYear;
    const eligible = !withdrawn && !unconfirmedFuture && !isTooFarFuture;
    const sourceRank =
      item.source === "vault_verified" ? 4
      : item.source === "catalog" ? 3
      : item.source === "registry" ? 2
      : 1;
    return { eligible, year: effectiveYear, sourceRank };
  };

  const out: T[] = [];
  for (const key of order) {
    const bucket = groups.get(key)!;
    if (bucket.length === 1) {
      const only = bucket[0];
      const text = `${only.officialName} ${only.shortMeta || ""}`;
      if (WITHDRAWN_OR_SUPERSEDED_RE.test(text) && items.length > 1) continue;
      out.push(only);
      continue;
    }
    const eligible = bucket.filter((it) => pickScore(it).eligible);
    const pool = eligible.length > 0 ? eligible : bucket;
    pool.sort((a, b) => {
      const sa = pickScore(a);
      const sb = pickScore(b);
      if (sb.year !== sa.year) return sb.year - sa.year;
      return sb.sourceRank - sa.sourceRank;
    });
    out.push(pool[0]);
  }
  return out;
}

function detectAdvisoryFifthOption(name: string, board: string, modelHint?: { suggested?: boolean; reason?: string }) {
  const combined = `${name} ${board}`;
  if (/\b(rpsc|rssb|rsmssb|rajasthan public service|rajasthan staff selection)\b/i.test(combined)) {
    return {
      suggested: true,
      reason: "Conducting board uses a 5th OMR option (E); kept OFF by default.",
    };
  }
  if (modelHint?.suggested === true) {
    return {
      suggested: true,
      reason: String(modelHint.reason || "5th option suggested by source; kept OFF by default.").slice(0, 240),
    };
  }
  return { suggested: false, reason: "" };
}

function buildCompactMeta(card: {
  conductingBoard: string;
  category: string;
  isBundle: boolean;
  timeLimitMinutes: number | null;
  officialDomain: string;
  source: ExamIdentityCard["source"];
}): string {
  const parts: string[] = [];
  if (card.conductingBoard) parts.push(card.conductingBoard);
  if (card.category && card.category !== "General") parts.push(card.category);
  if (card.isBundle) parts.push("Multi-Paper");
  else if (card.timeLimitMinutes && card.timeLimitMinutes > 0) parts.push(`${card.timeLimitMinutes} min`);
  if (card.officialDomain && parts.length < 3) parts.push(card.officialDomain);
  if (parts.length === 0) {
    return card.source === "vault_verified" ? "Verified Vault" : "Exam Identity";
  }
  return parts.join(" \u2022 ").slice(0, 140);
}

/**
 * Pure helper to convert raw catalog/registry/Gemini candidates into at most 5
 * deduplicated, Zod-validated Exam Identity Cards. Never fabricates exams.
 */
export function mergeAndCapIdentityCards(params: {
  vaultAndCatalog: Array<{
    officialName: string;
    conductingBoard?: string;
    category?: string;
    aliases?: string[];
    paperVariants?: string[];
    officialDomain?: string;
    portalSeedUrl?: string;
    officialYear?: number | null;
    isBundle?: boolean;
    source: "vault_verified" | "catalog";
    verificationStatus?: "verified_official" | "unverified";
  }>;
  registry: Array<{
    officialName: string;
    conductingBoard?: string;
    category?: string;
    officialWebsiteUrl?: string;
    officialYear?: number | null;
    isBundle?: boolean;
    shortMeta?: string;
  }>;
  gemini: Array<{
    officialName: string;
    conductingBoard?: string;
    category?: string;
    aliases?: string[];
    paperVariants?: string[];
    officialDomain?: string;
    officialWebsiteUrl?: string;
    officialYear?: number | null;
    isBundle?: boolean;
    timeLimitMinutes?: number | null;
    negativeMarkFraction?: string | number | null;
    shortMeta?: string;
    advisoryFifthOption?: { suggested?: boolean; reason?: string };
  }>;
  maxCards?: number;
  referenceYear?: number;
}): ExamIdentityCard[] {
  const cap = Math.max(1, Math.min(MAX_IDENTITY_CARDS, params.maxCards ?? MAX_IDENTITY_CARDS));
  const candidates: ExamIdentityCard[] = [];
  const seenExact = new Set<string>();
  const seenBroad = new Set<string>();

  const tryPush = (candidate: {
    officialName: string;
    conductingBoard?: string;
    category?: string;
    aliases?: string[];
    paperVariants?: string[];
    officialDomain?: string;
    officialDomainAllowlisted?: boolean;
    portalSeedUrl?: string;
    officialYear?: number | null;
    isBundle?: boolean;
    isCatalogLead?: boolean;
    timeLimitMinutes?: number | null;
    negativeMarkFraction?: string;
    shortMeta?: string;
    source: ExamIdentityCard["source"];
    verificationStatus?: "verified_official" | "unverified";
    advisoryFifthOption?: { suggested?: boolean; reason?: string };
  }) => {
    const cleanName = candidate.officialName.replace(/\s+/g, " ").trim();
    if (cleanName.length < 2) return;
    // Never emit a raw URL, hash PDF filename, or raw web/unverified PDF badge row as an Exam Identity Card.
    if (
      /^https?:\/\//i.test(cleanName) ||
      /^[a-f0-9_-]{20,}\.pdf$/i.test(cleanName) ||
      /\.pdf$/i.test(cleanName) ||
      RAW_WEB_BADGE_RE.test(cleanName)
    ) {
      return;
    }
    const nameKey = normalizeNameOnlyKey(cleanName);
    const broadKey = normalizeDedupKey(cleanName, candidate.conductingBoard || "");
    if (!nameKey || seenExact.has(nameKey) || seenBroad.has(broadKey)) return;

    const domainCheck = validateCandidateOfficialDomain(candidate.officialDomain || candidate.portalSeedUrl);
    // Reject explicit coaching/spam hosts from appearing as official Exam Identity Cards across ALL sources.
    if ((candidate.officialDomain || candidate.portalSeedUrl) && !domainCheck.domain) {
      if (isSpamOrCoachingHost(String(candidate.officialDomain || candidate.portalSeedUrl || ""))) return;
    }
    const safePortalUrl =
      candidate.portalSeedUrl && isAllowlistedOfficialUrl(candidate.portalSeedUrl)
        ? candidate.portalSeedUrl
        : domainCheck.allowlisted && domainCheck.domain
          ? `https://${domainCheck.domain}/`
          : "";

    const board = (candidate.conductingBoard || "").replace(/\s+/g, " ").trim();
    const cat = safeCategory(candidate.category, `${cleanName} ${board}`);
    const aliases = Array.from(
      new Set((candidate.aliases || []).map((a) => a.trim()).filter((a) => a.length >= 2 && a.toLowerCase() !== cleanName.toLowerCase()))
    ).slice(0, 8);
    const paperVariants = Array.from(
      new Set((candidate.paperVariants || []).map((p) => p.trim()).filter((p) => p.length >= 1))
    ).slice(0, 12);

    const resolvedYear =
      candidate.officialYear && candidate.officialYear >= 1990 && candidate.officialYear <= 2100
        ? candidate.officialYear
        : extractCycleYearFromLabel(cleanName);

    const isVaultVerified = candidate.source === "vault_verified" && candidate.verificationStatus === "verified_official";
    const identityVerificationStatus: ExamIdentityCard["identityVerificationStatus"] =
      isVaultVerified || ((candidate.source === "catalog" || candidate.source === "registry" || candidate.source === "gemini") && domainCheck.allowlisted)
        ? "verified_official"
        : (candidate.source === "catalog" || candidate.source === "registry"
            ? "issuer_backed"
            : "unverified");
    const documentVerificationStatus: ExamIdentityCard["documentVerificationStatus"] =
      isVaultVerified ? "verified_official" : "unverified";
    const metadataVerificationStatus: ExamIdentityCard["metadataVerificationStatus"] =
      candidate.timeLimitMinutes && candidate.timeLimitMinutes > 0 && candidate.negativeMarkFraction
        ? "partial"
        : "unverified";

    const parsed = examIdentityCardSchema.safeParse({
      officialName: cleanName,
      conductingBoard: board,
      category: cat,
      aliases,
      paperVariants,
      officialDomain: domainCheck.domain,
      officialDomainAllowlisted: domainCheck.allowlisted,
      portalSeedUrl: safePortalUrl,
      officialYear: resolvedYear ?? null,
      isBundle: Boolean(candidate.isBundle),
      isCatalogLead: Boolean(candidate.isCatalogLead),
      timeLimitMinutes:
        candidate.timeLimitMinutes && candidate.timeLimitMinutes > 0 && candidate.timeLimitMinutes <= 600
          ? Math.round(candidate.timeLimitMinutes)
          : null,
      negativeMarkFraction: candidate.negativeMarkFraction || "",
      shortMeta:
        (candidate.shortMeta || "").trim() ||
        buildCompactMeta({
          conductingBoard: board,
          category: cat,
          isBundle: Boolean(candidate.isBundle),
          timeLimitMinutes: candidate.timeLimitMinutes ?? null,
          officialDomain: domainCheck.domain,
          source: candidate.source,
        }),
      source: candidate.source,
      verificationStatus: isVaultVerified ? "verified_official" : "unverified",
      identityVerificationStatus,
      documentVerificationStatus,
      metadataVerificationStatus,
      advisoryFifthOption: detectAdvisoryFifthOption(cleanName, board, candidate.advisoryFifthOption),
    });

    if (!parsed.success) return;
    seenExact.add(nameKey);
    seenBroad.add(broadKey);
    candidates.push(parsed.data);
  };

  // Priority: 1. Verified Vault -> 2. Catalog (incl. real scope_option families) -> 3. Deterministic Registry -> 4. Gemini
  for (const v of params.vaultAndCatalog) {
    if (v.source === "vault_verified") tryPush(v);
  }
  for (const c of params.vaultAndCatalog) {
    if (c.source === "catalog") tryPush(c);
  }
  for (const r of params.registry) {
    tryPush({
      officialName: r.officialName,
      conductingBoard: r.conductingBoard || "",
      category: r.category || "General",
      aliases: [],
      paperVariants: [],
      officialDomain: r.officialWebsiteUrl || "",
      officialDomainAllowlisted: false,
      portalSeedUrl: r.officialWebsiteUrl || "",
      officialYear: r.officialYear ?? null,
      isBundle: Boolean(r.isBundle),
      isCatalogLead: true,
      timeLimitMinutes: null,
      negativeMarkFraction: "",
      shortMeta: r.shortMeta,
      source: "registry",
      verificationStatus: "unverified",
      advisoryFifthOption: { suggested: false, reason: "" },
    });
  }
  for (const g of params.gemini) {
    tryPush({
      officialName: g.officialName,
      conductingBoard: g.conductingBoard || "",
      category: g.category || "General",
      aliases: g.aliases || [],
      paperVariants: g.paperVariants || [],
      officialDomain: g.officialDomain || g.officialWebsiteUrl || "",
      officialDomainAllowlisted: false,
      portalSeedUrl: g.officialWebsiteUrl || "",
      officialYear: g.officialYear ?? null,
      isBundle: Boolean(g.isBundle),
      isCatalogLead: false,
      timeLimitMinutes: g.timeLimitMinutes ?? null,
      negativeMarkFraction: safeNegativeFraction(g.negativeMarkFraction),
      shortMeta: g.shortMeta,
      source: "gemini",
      verificationStatus: "unverified",
      advisoryFifthOption: g.advisoryFifthOption
        ? { suggested: Boolean(g.advisoryFifthOption.suggested), reason: g.advisoryFifthOption.reason || "" }
        : { suggested: false, reason: "" },
    });
  }

  return collapseLatestApplicableCycles(candidates, { referenceYear: params.referenceYear }).slice(0, cap);
}

/**
 * Load deterministic catalog + registry identity candidates (zero AI calls).
 * Reuses migration 0079 `official_exam_catalog_entries` via `searchOfficialExamCatalogLocal`.
 */
export async function loadLocalIdentityCandidates(db: D1Database | undefined, rawQuery: string) {
  const vaultAndCatalog: Parameters<typeof mergeAndCapIdentityCards>[0]["vaultAndCatalog"] = [];
  if (db) {
    try {
      const cat = await searchOfficialExamCatalogLocal(db, rawQuery, 8);
      for (const m of cat.matches || []) {
        // Include real scope_option family entries; exclude generic directory_seed echoes.
        if (!m.displayName || m.sourceCategory === "directory_seed") continue;
        vaultAndCatalog.push({
          officialName: m.displayName,
          conductingBoard: m.boardName || "",
          category: m.category || "",
          aliases: [],
          paperVariants: [],
          officialDomain: m.portalSeedUrl || "",
          portalSeedUrl: m.portalSeedUrl || "",
          officialYear: m.officialYear ?? null,
          isBundle: m.requiresScopeSelection,
          source: m.sourceCategory === "vault_verified" ? "vault_verified" : "catalog",
          verificationStatus: m.sourceCategory === "vault_verified" ? "verified_official" : "unverified",
        });
      }
    } catch {
      // Optional catalog table may be missing in minimal unit test DBs
    }
  }
  const registry = matchOfficialRegistryHints(rawQuery, 5).map((h) => ({
    officialName: h.officialName,
    conductingBoard: h.conductingBoard,
    category: h.category,
    officialWebsiteUrl: h.officialWebsiteUrl,
    isBundle: h.isBundle,
    shortMeta: h.shortMeta,
  }));
  return { vaultAndCatalog, registry };
}

async function readIdentityCache(
  db: D1Database | undefined,
  cacheKey: string,
  nowMs: number
): Promise<ExamIdentityResolveResult | null> {
  if (!db) return null;
  try {
    const row = await db
      .prepare(
        `SELECT response_json, expires_at FROM ai_copilot_cache
         WHERE cache_key = ? AND kind = ? AND prompt_version = ? LIMIT 1`
      )
      .bind(cacheKey, EXAM_IDENTITY_CACHE_KIND, EXAM_IDENTITY_CACHE_VERSION)
      .first<{ response_json?: string; expires_at?: number }>();
    if (!row?.response_json || Number(row.expires_at || 0) <= nowMs) return null;
    const parsed = JSON.parse(row.response_json) as ExamIdentityResolveResult;
    if (!parsed || !Array.isArray(parsed.identityCards)) return null;
    return {
      ...parsed,
      cached: true,
      diagnostics: {
        ...parsed.diagnostics,
        cacheHit: true,
      },
    };
  } catch {
    return null;
  }
}

async function writeIdentityCache(
  db: D1Database | undefined,
  cacheKey: string,
  result: ExamIdentityResolveResult,
  nowMs: number
): Promise<void> {
  if (!db) return;
  try {
    await db
      .prepare(
        `INSERT OR REPLACE INTO ai_copilot_cache
         (cache_key, kind, response_json, model_used, prompt_version, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        cacheKey,
        EXAM_IDENTITY_CACHE_KIND,
        JSON.stringify({ ...result, cached: false }),
        "identity-resolver",
        EXAM_IDENTITY_CACHE_VERSION,
        nowMs,
        nowMs + EXAM_IDENTITY_CACHE_TTL_MS
      )
      .run();
  } catch {
    // Non-fatal cache write error
  }
}

/**
 * Full versioned + coalesced resolver for Exam Identity Cards.
 * Accepts an optional `geminiSuggestions` array (from `runAdminExamSuggest`) or
 * `geminiStatus` so there is zero duplicate Gemini network call.
 */
export async function resolveExamIdentityCards(params: {
  db?: D1Database;
  env?: Env;
  user?: AuthUser;
  query: string;
  geminiSuggestions?: Parameters<typeof mergeAndCapIdentityCards>[0]["gemini"];
  aiStatus?: string;
  nowMs?: number;
  allowCache?: boolean;
}): Promise<ExamIdentityResolveResult> {
  const nowMs = params.nowMs ?? Date.now();
  const cleanQuery = String(params.query || "").replace(/\s+/g, " ").trim();
  const canonical = normalizeExamSearchQuery(cleanQuery) || cleanQuery.toLowerCase();
  const hash = await sha256Hex(canonical);
  const cacheKey = `${EXAM_IDENTITY_CACHE_VERSION}:${hash}`;
  const hasGeminiInput = Array.isArray(params.geminiSuggestions) && params.geminiSuggestions.length > 0;
  const allowCache = params.allowCache !== false && !hasGeminiInput;

  if (allowCache) {
    const cached = await readIdentityCache(params.db, cacheKey, nowMs);
    if (cached) return cached;
  }

  return identityCoalescer.run(cacheKey, async (): Promise<ExamIdentityResolveResult> => {
    const local = await loadLocalIdentityCandidates(params.db, cleanQuery);
    const geminiList = params.geminiSuggestions || [];
    const cards = mergeAndCapIdentityCards({
      vaultAndCatalog: local.vaultAndCatalog,
      registry: local.registry,
      gemini: geminiList,
      maxCards: MAX_IDENTITY_CARDS,
    });
    const result: ExamIdentityResolveResult = {
      query: cleanQuery,
      identityCards: cards,
      cached: false,
      policyVersion: EXAM_IDENTITY_CACHE_VERSION,
      fetchedAt: nowMs,
      diagnostics: {
        catalogCount: local.vaultAndCatalog.length,
        registryCount: local.registry.length,
        geminiCount: geminiList.length,
        returnedCardCount: cards.length,
        cacheHit: false,
        aiStatus: params.aiStatus || (geminiList.length > 0 ? "ok" : "local_only"),
      },
    };
    if (cards.length > 0 && params.db && (params.aiStatus === "ok" || !params.aiStatus)) {
      await writeIdentityCache(params.db, cacheKey, result, nowMs);
    }
    return result;
  }).promise;
}

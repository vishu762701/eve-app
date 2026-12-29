// Universal India + World plugin-free Tavily discovery + public authority bootstrap.
// Zero calls on autocomplete/typing (Stage 1 catalog-search reads only cached leads).
// Worker-safe redirect:"manual" + strict 3xx rejection + Unicode-safe cache keys + fail-closed quota.
import {
  fetchOfficialUrlSafe,
  isAllowlistedOfficialUrl,
  isSafePublicHttpsHost,
  isSpamOrCoachingHost,
  sanitizePublicHttpsUrl,
  sha256Hex,
  SPAM_OR_COACHING_HOSTS,
  upgradeAllowlistedHttpToHttps,
} from "./adminAiCopilot";
import { normalizeCatalogQuery, resolveMatchingAuthorities } from "./officialExamCatalog";
import {
  extractBoardCandidateLinksFromHtml,
  isMachineListingUrl,
  resolveBoardAdaptersForExam,
  type OfficialBoardAdapter,
} from "./officialBoardAdapters";
import {
  expandExamSearchTokens,
  inferCategoryFromExamIdentity,
  InFlightCoalescer,
  OperationDeadline,
} from "./examDiscoveryBudget";
import { checkPreAiDenyList, canonicalBoard } from "./officialDocGate";
import type { AuthUser, Env } from "../types";

export interface DirectoryAuthorityEvidence {
  directoryUrl: string;
  title: string;
  homepage: string;
}

// Bumped in EVE-4B-BATCH-1.7 to invalidate pre-repair cached entries.
export const OFFICIAL_SEARCH_POLICY_VERSION = "tavily-universal-v4";
export const OFFICIAL_SEARCH_CACHE_KIND = "official_search";
export const HOST_RECOVERY_CACHE_KIND = "official_host_recovery";
export const OFFICIAL_SEARCH_ENDPOINT = "/api/admin/ai/official-search";

// R5: 24-hour positive D1 cache TTL; empty/transient <= 60s.
export const OFFICIAL_SEARCH_POSITIVE_TTL_MS = 24 * 60 * 60 * 1000; // 24h
export const OFFICIAL_SEARCH_NO_RESULT_TTL_MS = 60 * 1000;           // 60s
export const OFFICIAL_SEARCH_TRANSIENT_TTL_MS = 60 * 1000;           // 60s

export const DEFAULT_TAVILY_MONTHLY_CAP = 900;
export const DEFAULT_TAVILY_DAILY_PER_ADMIN_CAP = 50;
// Strictly below Android's 15s read timeout across ALL key attempts + JSON body read.
export const OFFICIAL_SEARCH_TOTAL_BUDGET_MS = 11_000;
export const TAVILY_FETCH_TIMEOUT_MS = 7_500;
export const TAVILY_COOLDOWN_AUTH_MS = 15 * 60 * 1000;     // 15m
export const TAVILY_COOLDOWN_429_DEFAULT_MS = 60 * 1000;   // 60s
export const TAVILY_COOLDOWN_432_MS = 24 * 60 * 60 * 1000; // 24h plan/workspace exhaustion
export const TAVILY_COOLDOWN_5XX_MS = 60 * 1000;           // 60s

export type TavilyKeySlot = "tavily_1" | "tavily_2" | "tavily_default";

export interface ResolvedTavilyKey {
  slot: TavilyKeySlot;
  key: string;
}

export interface OfficialSearchRequest {
  query: string;
  boardName?: string;
  department?: string;
  post?: string;
  stage?: string;
  level?: string;
  paper?: string;
  subject?: string;
  officialYear?: number | null;
  forceRefresh?: boolean;
  maxResults?: number;
  searchPurpose?: "universal" | "host_recovery";
  restrictHost?: string;
  restrictHosts?: string[];
}

export type OfficialLeadResultType =
  | "official_pdf"
  | "official_portal"
  | "web_pdf"
  | "web_page"
  | "verified_vault";

export interface OfficialSearchLead {
  candidateId: string;
  url: string;
  title: string;
  snippet: string;
  host: string;
  isPdf: boolean;
  docKind: "pdf" | "portal";
  resultType: OfficialLeadResultType;
  badgeLabel: "[Official PDF]" | "[Official Portal]" | "[Unverified PDF]" | "[Official Host]" | "[Web PDF]" | "[Web Page]" | "[Verified Vault]";
  sourceKind: "official_allowlisted" | "web_source" | "verified_vault";
  verificationStatus: "unverified" | "verified_vault";
  inferredCategory: string;
  cycleYear: number | null;
  scopeLabels: string[];
  boardName?: string;
  isOfficialAllowlisted: boolean;
  trustTier: 1 | 2 | 3;
  score: number;
}

export type OfficialSearchStatus =
  | "ok"
  | "no_results"
  | "not_configured"
  | "quota_exceeded"
  | "provider_limit_reached"
  | "provider_unavailable"
  | "invalid_query";

export interface OfficialSearchResult {
  status: OfficialSearchStatus;
  errorCode?: string;
  message: string;
  query: string;
  searchQueryUsed: string;
  policyVersion: string;
  cacheKey: string;
  cached: boolean;
  leads: OfficialSearchLead[];
  officialPdfUrls: string[];
  officialPageUrls: string[];
  webPdfUrls: string[];
  webPageUrls: string[];
  recommendedPortalUrl: string;
  examIdentityStatus: "resolved" | "ambiguous" | "unavailable";
  retryable: boolean;
  creditsUsed: number;
  providerSlot?: TavilyKeySlot;
  quota?: {
    adminDailyUsed: number;
    adminDailyCap: number;
    monthlyUsed: number;
    monthlyCap: number;
  };
  fetchedAt: number;
}

const tavilySlotCooldowns = new Map<TavilyKeySlot, number>();
const officialSearchCoalescer = new InFlightCoalescer<OfficialSearchResult>();

export function resetTavilyStateForTests(): void {
  tavilySlotCooldowns.clear();
}

export function resolveTavilyKeys(env: Env): ResolvedTavilyKey[] {
  const candidates: Array<{ slot: TavilyKeySlot; raw: string | undefined }> = [
    { slot: "tavily_1", raw: env.TAVILY_API_KEY_1 },
    { slot: "tavily_2", raw: env.TAVILY_API_KEY_2 },
    { slot: "tavily_default", raw: env.TAVILY_API_KEY },
  ];
  const seen = new Set<string>();
  const resolved: ResolvedTavilyKey[] = [];
  for (const c of candidates) {
    const key = String(c.raw || "").trim();
    if (!key || seen.has(key)) continue;
    seen.add(key);
    resolved.push({ slot: c.slot, key });
  }
  return resolved;
}

function isTavilySlotCoolingDown(slot: TavilyKeySlot, nowMs: number): boolean {
  const until = tavilySlotCooldowns.get(slot);
  if (until === undefined) return false;
  if (until <= nowMs) {
    tavilySlotCooldowns.delete(slot);
    return false;
  }
  return true;
}

function markTavilySlotCooldown(slot: TavilyKeySlot, durationMs: number, nowMs: number): void {
  if (durationMs <= 0) return;
  tavilySlotCooldowns.set(slot, nowMs + durationMs);
}

function parseRetryAfterMs(headerVal: string | null, nowMs: number): number {
  const raw = String(headerVal || "").trim();
  if (!raw) return TAVILY_COOLDOWN_429_DEFAULT_MS;
  const secs = Number(raw);
  if (Number.isFinite(secs) && secs > 0) {
    return Math.min(15 * 60 * 1000, Math.max(10_000, Math.round(secs * 1000)));
  }
  const dateMs = Date.parse(raw);
  if (Number.isFinite(dateMs) && dateMs > nowMs) {
    return Math.min(15 * 60 * 1000, Math.max(10_000, dateMs - nowMs));
  }
  return TAVILY_COOLDOWN_429_DEFAULT_MS;
}

/**
 * R4: Unicode-safe normalization using \p{L}\p{N} so Japanese, Tamil, Bengali, Hindi,
 * Arabic, and Latin queries NEVER collapse or collide.
 */
export function normalizeUnicodeScopeToken(raw: string | undefined | null): string {
  return String(raw || "")
    .normalize("NFC")
    .replace(/[०-९]/g, (d) => String("०१२३४५६७८९".indexOf(d)))
    .toLowerCase()
    .replace(/\bpaper[\s._-]*iv\b/gu, "paper 4")
    .replace(/\bpaper[\s._-]*iii\b/gu, "paper 3")
    .replace(/\bpaper[\s._-]*ii\b/gu, "paper 2")
    .replace(/\bpaper[\s._-]*i\b/gu, "paper 1")
    .replace(/\bpaper[\s._-]*v\b/gu, "paper 5")
    .replace(/\bgroup[\s._-]*iia\b/gu, "group 2a")
    .replace(/\bgroup[\s._-]*ii\b/gu, "group 2")
    .replace(/\bgroup[\s._-]*i\b/gu, "group 1")
    .replace(/\bgrade[\s._-]*(1st|first|1)\b/gu, "grade 1")
    .replace(/\bgrade[\s._-]*(2nd|second|2)\b/gu, "grade 2")
    .replace(/\b(1st|first)[\s._-]*grade\b/gu, "grade 1")
    .replace(/\b(2nd|second)[\s._-]*grade\b/gu, "grade 2")
    .replace(/[^\p{L}\p{N}\p{M}]+/gu, " ")
    .replace(/\s+/gu, " ")
    .trim();
}

function extractYearFromText(text: string): number | null {
  const m = String(text || "").match(/\b(199\d|20[0-3]\d)\b/);
  if (!m) return null;
  const y = Number(m[1]);
  return Number.isInteger(y) && y >= 1990 && y <= 2039 ? y : null;
}

function extractScopeLabels(text: string): string[] {
  const labels = new Set<string>();
  const s = String(text || "");
  const hasTeachingOrRpscCtx = /\b(rpsc|rajasthan|school|lecturer|teacher|adhyapak|shikshak|pgt|tgt)\b|व्याख्याता|अध्यापक/iu.test(s);
  if (/\b(?:school lecturer|1st grade|first grade|pgt)\b|व्याख्याता/iu.test(s)
      || (hasTeachingOrRpscCtx && /\bgrade[\s_-]*1\b/iu.test(s))) labels.add("School Lecturer (Grade 1)");
  if (/\b(?:senior teacher|2nd grade|second grade|tgt)\b|वरिष्ठ अध्यापक/iu.test(s)
      || (hasTeachingOrRpscCtx && /\bgrade[\s_-]*2\b/iu.test(s))) labels.add("Senior Teacher (Grade 2)");
  if (/\bconstable\s+driver\b|\bdriver\b|चालक/iu.test(s)) labels.add("Constable Driver");
  if (/\bconstable\s+general\b/iu.test(s)) labels.add("Constable General");
  if (/\b(?:sub[\s_-]*inspector|si\b)\s*(?:combined)\b/iu.test(s)) labels.add("SI Combined");
  if (/\b(?:sub[\s_-]*inspector|si\b)\s*(?:telecom)\b/iu.test(s)) labels.add("SI Telecom");
  else if (/\b(?:sub[\s_-]*inspector|si\b)\b|उप निरीक्षक/iu.test(s)) labels.add("Sub Inspector (SI)");
  if (/\bgroup[\s_-]*2a\b|\bgroup[\s_-]*iia\b/iu.test(s)) labels.add("Group IIA");
  else if (/\bgroup[\s._-]*2\b|\bgroup[\s._-]*ii\b/iu.test(s)) labels.add("Group II");
  if (/\bstep[\s_-]*1\b/iu.test(s)) labels.add("Step 1");
  if (/\bstep[\s_-]*2\b/iu.test(s)) labels.add("Step 2");
  if (/\blevel[\s_-]*([1-3]|i{1,3})\b/iu.test(s)) {
    const lv = s.match(/\blevel[\s_-]*([1-3]|i{1,3})\b/iu)?.[1];
    if (lv) labels.add(`Level ${lv.toUpperCase()}`);
  }
  if (/\bpaper[\s_-]*(?:ii|2)\b/iu.test(s)) labels.add("Paper II");
  else if (/\bpaper[\s_-]*(?:i|1)\b/iu.test(s)) labels.add("Paper I");
  if (/\bprelims?\b|preliminary|प्रारंभिक/iu.test(s)) labels.add("Prelims");
  if (/\bmains?\b|मुख्य/iu.test(s)) labels.add("Mains");
  return Array.from(labels);
}

/**
 * Deterministic Unicode-safe cache key preserving exact authority, group, grade, paper, and post.
 */
export function normalizeRestrictHost(rawHost: string | undefined | null): string {
  const host = String(rawHost || "").trim().toLowerCase().replace(/\.+$/, "");
  if (!host || !isSafePublicHttpsHost(host) || isSpamOrCoachingHost(host)) return "";
  // Reject bare public suffixes / single-label hosts.
  if (!host.includes(".") || /^(?:gov|edu|org|com|net|ac|co|in|uk|jp|au)$/.test(host)) return "";
  if (/^(?:gov|nic|edu|ac|org|co)\.[a-z]{2}$/.test(host)) return "";
  return host;
}

export function resolveOfficialDomainPolicy(req: OfficialSearchRequest): {
  purpose: "universal" | "host_recovery";
  includeDomains: string[];
  includeDomainsMode: "restrict" | "prefer" | "";
  cacheKind: string;
} {
  if (req.searchPurpose === "host_recovery") {
    const hostSet = new Set<string>();
    const single = normalizeRestrictHost(req.restrictHost);
    if (single) hostSet.add(single);
    if (Array.isArray(req.restrictHosts)) {
      for (const raw of req.restrictHosts) {
        const normalized = normalizeRestrictHost(raw);
        if (normalized) hostSet.add(normalized);
      }
    }
    const hosts = Array.from(hostSet).sort().slice(0, 8);
    if (hosts.length > 0) {
      return {
        purpose: "host_recovery",
        includeDomains: hosts,
        includeDomainsMode: "restrict",
        cacheKind: HOST_RECOVERY_CACHE_KIND,
      };
    }
  }
  const authInput = [req.boardName, req.query].filter(Boolean).join(" ");
  // R4 (EVE-4B Batch 2.0): JEE Advanced resolves specifically to jeeadv.ac.in (aligned with allowlist),
  // never falling onto jeemain.nta.nic.in.
  if (/\bjee\s*adv(?:ance|anced)?\b/i.test(authInput)) {
    return {
      purpose: "universal",
      includeDomains: ["jeeadv.ac.in"],
      includeDomainsMode: "prefer",
      cacheKind: OFFICIAL_SEARCH_CACHE_KIND,
    };
  }
  const matched = resolveMatchingAuthorities(authInput);
  const preferred = new Set<string>();
  for (const auth of matched) {
    for (const rawHost of auth.officialHosts || []) {
      const safe = normalizeRestrictHost(rawHost);
      if (safe) preferred.add(safe);
    }
  }
  const domains = Array.from(preferred).slice(0, 8).sort();
  return {
    purpose: "universal",
    includeDomains: domains,
    includeDomainsMode: domains.length > 0 ? "prefer" : "",
    cacheKind: OFFICIAL_SEARCH_CACHE_KIND,
  };
}

export async function buildOfficialSearchCacheKey(req: OfficialSearchRequest): Promise<string> {
  const normQuery = normalizeUnicodeScopeToken(req.query);
  const authorityToken = canonicalBoard(req.boardName || req.query) || normalizeUnicodeScopeToken(req.boardName);
  const domainPolicy = resolveOfficialDomainPolicy(req);
  const tuple = [
    OFFICIAL_SEARCH_POLICY_VERSION,
    domainPolicy.purpose,
    domainPolicy.includeDomainsMode,
    domainPolicy.includeDomains.join(","),
    normQuery,
    authorityToken,
    req.officialYear && Number.isInteger(req.officialYear) ? String(req.officialYear) : "",
    normalizeUnicodeScopeToken(req.department),
    normalizeUnicodeScopeToken(req.post),
    normalizeUnicodeScopeToken(req.stage),
    normalizeUnicodeScopeToken(req.level),
    normalizeUnicodeScopeToken(req.paper),
    normalizeUnicodeScopeToken(req.subject),
  ];
  const digest = await sha256Hex(JSON.stringify(tuple));
  return `${domainPolicy.cacheKind}:${OFFICIAL_SEARCH_POLICY_VERSION}:${digest}`;
}

/**
 * R4: Concise, non-redundant Unicode-safe query builder.
 * Fixes duplicate alias stacking ("Rpsc grade 1 rpsc school lecturer school lecturer...")
 * and never injects irrelevant India-only qualifiers for global exams.
 */
export function buildTavilySearchQuery(req: OfficialSearchRequest): string {
  const rawParts = [
    req.boardName,
    req.query,
    req.post,
    req.department,
    req.stage,
    req.level,
    req.paper,
    req.subject,
    req.officialYear ? String(req.officialYear) : "",
  ]
    .map((p) => String(p || "").trim())
    .filter(Boolean);

  // Token-level deduplication preserving word order & Unicode characters
  const dedupedParts: string[] = [];
  const seenPhrases = new Set<string>();
  for (const part of rawParts) {
    const key = normalizeUnicodeScopeToken(part);
    if (!key || seenPhrases.has(key)) continue;
    seenPhrases.add(key);
    dedupedParts.push(part);
  }
  const base = dedupedParts.join(" ").replace(/\s+/g, " ").trim();
  if (!base) return "";

  const expanded = expandExamSearchTokens(base);
  const lowerBaseTokens = new Set(normalizeUnicodeScopeToken(base).split(" ").filter(Boolean));
  const extraAliasTokens: string[] = [];
  for (const phrase of expanded) {
    for (const tok of phrase.split(/\s+/)) {
      const clean = normalizeUnicodeScopeToken(tok);
      if (!clean || lowerBaseTokens.has(clean)) continue;
      lowerBaseTokens.add(clean);
      extraAliasTokens.push(tok);
      if (extraAliasTokens.length >= 2) break;
    }
    if (extraAliasTokens.length >= 2) break;
  }

  const hasSyllabusWord = /\b(syllab(?:us|i)|curriculum|specification|outline|handbook|blueprint)\b|पाठ्यक्रम|試験範囲/iu.test(base);
  const parts = [base, ...extraAliasTokens, hasSyllabusWord ? "pdf" : "syllabus official pdf"];
  return parts.join(" ").replace(/\s+/g, " ").trim().slice(0, 240);
}

function isAcademicOrGovHost(host: string): boolean {
  const h = host.toLowerCase();
  return (
    /(?:^|\.)gov(?:\.[a-z]{2})?$/.test(h) ||
    h.endsWith(".nic.in") ||
    /(?:^|\.)edu(?:\.[a-z]{2})?$/.test(h) ||
    /(?:^|\.)ac\.[a-z]{2}$/.test(h)
  );
}

function parsePositiveInt(raw: string | undefined, fallback: number, min: number, max: number): number {
  const n = Number(String(raw ?? "").trim());
  if (!Number.isFinite(n) || n < min) return fallback;
  return Math.min(max, Math.floor(n));
}

async function readOfficialSearchQuota(
  db: D1Database | undefined,
  adminEmail: string,
  env: Env,
  nowMs: number
): Promise<{ adminDailyUsed: number; adminDailyCap: number; monthlyUsed: number; monthlyCap: number; unavailable?: boolean }> {
  const adminDailyCap = parsePositiveInt(env.TAVILY_DAILY_PER_ADMIN_CAP, DEFAULT_TAVILY_DAILY_PER_ADMIN_CAP, 1, 500);
  const monthlyCap = parsePositiveInt(env.TAVILY_MONTHLY_CAP, DEFAULT_TAVILY_MONTHLY_CAP, 1, 10_000);
  if (!db) {
    return { adminDailyUsed: adminDailyCap, adminDailyCap, monthlyUsed: monthlyCap, monthlyCap, unavailable: true };
  }
  const dayStart = nowMs - 24 * 60 * 60 * 1000;
  const monthStart = new Date(nowMs);
  monthStart.setUTCDate(1);
  monthStart.setUTCHours(0, 0, 0, 0);
  try {
    const [dailyRow, monthlyRow] = await Promise.all([
      db
        .prepare(
          `SELECT COUNT(*) AS cnt FROM ai_copilot_usage
           WHERE endpoint = ? AND admin_email = ? AND created_at >= ?`
        )
        .bind(OFFICIAL_SEARCH_ENDPOINT, adminEmail || "unknown", dayStart)
        .first<{ cnt?: number }>(),
      db
        .prepare(
          `SELECT COUNT(*) AS cnt FROM ai_copilot_usage
           WHERE endpoint = ? AND created_at >= ?`
        )
        .bind(OFFICIAL_SEARCH_ENDPOINT, monthStart.getTime())
        .first<{ cnt?: number }>(),
    ]);
    return {
      adminDailyUsed: Number(dailyRow?.cnt || 0),
      adminDailyCap,
      monthlyUsed: Number(monthlyRow?.cnt || 0),
      monthlyCap,
    };
  } catch {
    // R5: Fail closed on D1 quota-check failure.
    return { adminDailyUsed: adminDailyCap, adminDailyCap, monthlyUsed: monthlyCap, monthlyCap, unavailable: true };
  }
}

async function reserveOfficialSearchQuotaAtomic(
  db: D1Database | undefined,
  adminEmail: string,
  slot: string,
  env: Env,
  nowMs: number
): Promise<
  | { ok: true; adminDailyCap: number; monthlyCap: number }
  | { ok: false; reason: "unavailable" | "daily_exceeded" | "monthly_exceeded"; adminDailyCap: number; monthlyCap: number }
> {
  const adminDailyCap = parsePositiveInt(env.TAVILY_DAILY_PER_ADMIN_CAP, DEFAULT_TAVILY_DAILY_PER_ADMIN_CAP, 1, 500);
  const monthlyCap = parsePositiveInt(env.TAVILY_MONTHLY_CAP, DEFAULT_TAVILY_MONTHLY_CAP, 1, 10_000);
  if (!db) {
    return { ok: false, reason: "unavailable", adminDailyCap, monthlyCap };
  }
  const dayStart = nowMs - 24 * 60 * 60 * 1000;
  const monthStart = new Date(nowMs);
  monthStart.setUTCDate(1);
  monthStart.setUTCHours(0, 0, 0, 0);
  const monthStartMs = monthStart.getTime();
  const safeAdmin = adminEmail || "unknown";
  try {
    const res = await db
      .prepare(
        `INSERT INTO ai_copilot_usage (id, admin_email, endpoint, mode, status, model_used, created_at)
         SELECT ?, ?, ?, 'search', 'attempt_reserved', ?, ?
         WHERE (SELECT COUNT(*) FROM ai_copilot_usage WHERE endpoint = ? AND admin_email = ? AND created_at >= ?) < ?
           AND (SELECT COUNT(*) FROM ai_copilot_usage WHERE endpoint = ? AND created_at >= ?) < ?`
      )
      .bind(
        crypto.randomUUID(),
        safeAdmin,
        OFFICIAL_SEARCH_ENDPOINT,
        slot,
        nowMs,
        OFFICIAL_SEARCH_ENDPOINT,
        safeAdmin,
        dayStart,
        adminDailyCap,
        OFFICIAL_SEARCH_ENDPOINT,
        monthStartMs,
        monthlyCap
      )
      .run();
    const changes = Number((res as any)?.meta?.changes ?? 0);
    if (changes === 1) {
      return { ok: true, adminDailyCap, monthlyCap };
    }
    const after = await readOfficialSearchQuota(db, safeAdmin, env, nowMs);
    if (after.unavailable) return { ok: false, reason: "unavailable", adminDailyCap, monthlyCap };
    if (after.monthlyUsed >= after.monthlyCap) return { ok: false, reason: "monthly_exceeded", adminDailyCap, monthlyCap };
    return { ok: false, reason: "daily_exceeded", adminDailyCap, monthlyCap };
  } catch {
    return { ok: false, reason: "unavailable", adminDailyCap, monthlyCap };
  }
}

async function readCachedOfficialSearch(
  db: D1Database | undefined,
  cacheKey: string,
  nowMs: number,
  cacheKind: string = OFFICIAL_SEARCH_CACHE_KIND
): Promise<OfficialSearchResult | null> {
  if (!db) return null;
  try {
    const row = await db
      .prepare(
        `SELECT response_json, expires_at FROM ai_copilot_cache
         WHERE cache_key = ? AND kind = ? AND prompt_version = ? LIMIT 1`
      )
      .bind(cacheKey, cacheKind, OFFICIAL_SEARCH_POLICY_VERSION)
      .first<{ response_json?: string; expires_at?: number }>();
    if (!row || !row.response_json || Number(row.expires_at || 0) <= nowMs) return null;
    const parsed = JSON.parse(row.response_json) as Partial<OfficialSearchResult>;
    if (!parsed || typeof parsed !== "object" || !Array.isArray(parsed.leads)) return null;
    // R5: Never leak another admin's quota or providerSlot from shared D1 cache!
    const { quota: _q, providerSlot: _ps, ...clean } = parsed;
    return { ...(clean as OfficialSearchResult), cached: true };
  } catch {
    return null;
  }
}

async function writeCachedOfficialSearch(
  db: D1Database | undefined,
  cacheKey: string,
  result: OfficialSearchResult,
  ttlMs: number,
  nowMs: number,
  cacheKind: string = OFFICIAL_SEARCH_CACHE_KIND
): Promise<void> {
  if (!db || ttlMs <= 0) return;
  try {
    // R5: Strip per-admin quota and providerSlot before persisting in shared cache.
    const { quota: _q, providerSlot: _ps, ...sharedPayload } = result;
    await db
      .prepare(
        `INSERT OR REPLACE INTO ai_copilot_cache
         (cache_key, kind, response_json, model_used, prompt_version, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        cacheKey,
        cacheKind,
        JSON.stringify({ ...sharedPayload, cached: false }),
        cacheKind === HOST_RECOVERY_CACHE_KIND ? "tavily-host-recovery" : "tavily-universal",
        OFFICIAL_SEARCH_POLICY_VERSION,
        nowMs,
        nowMs + ttlMs
      )
      .run();
  } catch {
    // Cache write errors are non-fatal
  }
}

/**
 * EVE-4B Batch 2.1 (R4): Initial Exam Name dropdown no longer renders raw cached web leads,
 * so skip scanning 20 cached JSON records in D1 on every keystroke.
 */
export async function lookupCachedOfficialLeadsForCatalog(
  _db: D1Database | undefined,
  _rawQuery: string,
  _nowMs: number = Date.now(),
  _limit: number = 6
): Promise<OfficialSearchLead[]> {
  return [];
}

/**
 * R5 (EVE-4B Batch 2.0): Detect raw hash / UUID / opaque numeric filenames
 * (e.g., "B1994A82C3D4E5F6.pdf", "doc_829104829102.pdf", "550e8400-e29b-41d4-a716-446655440000.pdf").
 */
export function isOpaqueHashTitle(raw: string | undefined | null): boolean {
  const s = String(raw || "").trim();
  if (!s) return true;
  const stem = s.replace(/\.pdf$/i, "").replace(/^https?:\/\/[^/]+\/?/i, "").trim();
  if (!stem) return true;
  // Pure hex/hash/alphanumeric opaque IDs >= 10 chars with few spaces and mostly digits/hex
  if (/^[0-9a-f]{10,}$/i.test(stem.replace(/[-_]/g, ""))) return true;
  if (/^[A-Za-z]{0,4}\d{6,}[A-Za-z0-9_-]*$/.test(stem)) return true;
  if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(stem)) return true;
  if (/^([A-Za-z0-9_-]{14,})$/.test(stem) && (stem.match(/\d/g) || []).length >= 5) return true;
  // Generic bare labels that lose meaning without exam name
  if (/^(?:untitled|document|download|viewpdf|file|notice|syllabus|click\s*here|pdf)$/i.test(stem)) return true;
  return false;
}

/**
 * R4 (EVE-4B Batch 2.1): Derive a human-readable document title ONLY from document/listing evidence.
 * NEVER fabricate "<typedQuery> — Official Syllabus PDF" titles from user search text!
 */
export function deriveHumanReadableDocTitle(input: {
  listingTitle?: string | null;
  page1Heading?: string | null;
  sectionHeading?: string | null;
  pdfMetadataTitle?: string | null;
  examName?: string | null;
  fileName?: string | null;
  host?: string | null;
  isPdf?: boolean;
}): string {
  const cleanCandidate = (val?: string | null): string => {
    const t = textOnly(String(val || "")).replace(/\s+/g, " ").trim();
    if (!t || t.length < 4 || /^https?:\/\//i.test(t) || isOpaqueHashTitle(t)) return "";
    return t.slice(0, 180);
  };
  const fromListing = cleanCandidate(input.listingTitle);
  if (fromListing) return fromListing;
  const fromPage1 = cleanCandidate(input.page1Heading);
  if (fromPage1) return fromPage1;
  const fromSection = cleanCandidate(input.sectionHeading);
  if (fromSection) return fromSection;
  const fromMeta = cleanCandidate(input.pdfMetadataTitle);
  if (fromMeta) return fromMeta;
  const fromFile = cleanCandidate(
    String(input.fileName || "")
      .replace(/\.pdf$/i, "")
      .replace(/[_-]+/g, " ")
  );
  if (fromFile) return fromFile;
  const hostClean = String(input.host || "").trim();
  if (hostClean) {
    return (input.isPdf ? `PDF document (${hostClean})` : `Page (${hostClean})`).slice(0, 180);
  }
  return input.isPdf ? "Unverified PDF document" : "External page";
}

function isGenericPortalTitle(title: string): boolean {
  const norm = normalizeUnicodeScopeToken(title);
  if (!norm) return true;
  if (/^(?:[a-z]{2,8}\s+)?(?:syllabus|official syllabus|home|portal|notifications?|downloads?|examinations?)$/.test(norm)) {
    return true;
  }
  return false;
}

async function sanitizeTavilyLeads(rawResults: unknown[], fallbackQuery: string): Promise<OfficialSearchLead[]> {
  const seen = new Set<string>();
  const leads: OfficialSearchLead[] = [];
  const qNorm = normalizeUnicodeScopeToken(fallbackQuery);

  for (const item of rawResults) {
    if (!item || typeof item !== "object") continue;
    const row = item as Record<string, unknown>;
    const rawUrl = String(row.url || "").trim();
    const upgraded = isAllowlistedOfficialUrl(upgradeAllowlistedHttpToHttps(rawUrl))
      ? upgradeAllowlistedHttpToHttps(rawUrl)
      : sanitizePublicHttpsUrl(rawUrl);
    if (!upgraded || seen.has(upgraded)) continue;
    let parsed: URL;
    try {
      parsed = new URL(upgraded);
    } catch {
      continue;
    }
    const host = parsed.hostname.toLowerCase();
    // Narrow spam/coaching/social filter without blanket country blocks!
    if (isSpamOrCoachingHost(host)) continue;

    const rawTitle = textOnly(String(row.title || "")).slice(0, 220);
    const snippet = textOnly(String(row.content || "")).slice(0, 320);
    if (checkPreAiDenyList({ url: upgraded, linkText: rawTitle }).denied) continue;

    // Prevent Group 2 vs Group IIA cross-contamination when query specifies Group 2 only.
    const hitNorm = normalizeUnicodeScopeToken(`${rawTitle} ${upgraded}`);
    if (
      /\bgroup 2\b/.test(qNorm) &&
      !/\bgroup 2a\b/.test(qNorm) &&
      /\bgroup 2a\b/.test(hitNorm) &&
      !/\bgroup 2\b(?!a)/.test(hitNorm.replace(/\bgroup 2a\b/g, ""))
    ) {
      continue;
    }

    seen.add(upgraded);
    const isPdf = /\.pdf(\?|$|#)/i.test(parsed.pathname + parsed.search) || /\bpdf\b/i.test(parsed.searchParams.get("format") || "");
    const rawFileName = parsed.pathname.split("/").filter(Boolean).pop() || "";
    const title = deriveHumanReadableDocTitle({
      listingTitle: rawTitle,
      fileName: rawFileName,
      host,
      isPdf,
    });
    const isOfficialAllowlisted = isAllowlistedOfficialUrl(upgraded);
    const isGovOrEdu = isAcademicOrGovHost(host);
    // Trust tier: 3 = allowlisted official issuer, 2 = international gov/edu/ac, 1 = general web.
    const trustTier: 1 | 2 | 3 = isOfficialAllowlisted ? 3 : isGovOrEdu ? 2 : 1;

    // R4: Never inflate pre-verification search leads with [Official PDF] before PDF bytes are verified!
    const resultType: OfficialLeadResultType = isOfficialAllowlisted
      ? (isPdf ? "official_pdf" : "official_portal")
      : (isPdf ? "web_pdf" : "web_page");
    const badgeLabel: OfficialSearchLead["badgeLabel"] =
      resultType === "official_pdf" ? "[Unverified PDF]"
      : resultType === "official_portal" ? "[Official Host]"
      : resultType === "web_pdf" ? "[Web PDF]"
      : "[Web Page]";

    const rawScore = Number(row.score || 0);
    const score =
      (Number.isFinite(rawScore) ? rawScore : 0) +
      (trustTier === 3 ? 4 : trustTier === 2 ? 2 : 0) +
      (isPdf ? 3 : 0) +
      (/syllab|curriculum|specification|content outline|handbook|blueprint|पाठ्यक्रम/iu.test(`${upgraded} ${title}`) ? 1.5 : 0);

    // R4: NEVER mix user query tokens into candidate document scope/category/board inference!
    const combinedText = `${rawTitle} ${title} ${snippet}`;
    const candidateId = (await sha256Hex(upgraded)).slice(0, 16);

    leads.push({
      candidateId,
      url: upgraded,
      title,
      snippet,
      host,
      isPdf,
      docKind: isPdf ? "pdf" : "portal",
      resultType,
      badgeLabel,
      sourceKind: isOfficialAllowlisted ? "official_allowlisted" : "web_source",
      verificationStatus: "unverified",
      inferredCategory: inferCategoryFromExamIdentity(combinedText),
      cycleYear: extractYearFromText(`${title} ${upgraded}`),
      scopeLabels: extractScopeLabels(combinedText),
      boardName: canonicalBoard(`${title} ${host}`) || undefined,
      isOfficialAllowlisted,
      trustTier,
      score,
    });
  }
  const tierOf = (lead: OfficialSearchLead): number => {
    if (lead.isOfficialAllowlisted) return 4;
    if (lead.trustTier === 2) return 3; // gov / edu / academic institutional
    if (lead.isPdf) return 2; // general web PDF
    return 1; // remaining web pages
  };
  const maxConfirmedCycleYear = new Date().getUTCFullYear() + 1;
  const isWithdrawnOrTentativeLead = (lead: OfficialSearchLead): boolean =>
    /\b(withdrawn|superseded|cancelled|canceled|archived|tentative|unconfirmed|upcoming|expected)\b/i.test(
      `${lead.title} ${lead.snippet || ""}`
    );
  const confirmedCycleYearOf = (lead: OfficialSearchLead): number => {
    const y = lead.cycleYear && lead.cycleYear >= 1990 && lead.cycleYear <= 2100 ? lead.cycleYear : 0;
    return y > 0 && y <= maxConfirmedCycleYear ? y : 0;
  };
  const canonicalLeadCycleKey = (lead: OfficialSearchLead): string => {
    const strippedTitle = normalizeUnicodeScopeToken(lead.title)
      .replace(/\b(?:199\d|20\d{2})\s*[-–/]\s*(?:\d{2}|(?:199\d|20\d{2}))\b/g, " ")
      .replace(/\b(?:199\d|20\d{2})\b/g, " ")
      .replace(/\b(?:withdrawn|superseded|cancelled|canceled|archived|tentative|unconfirmed|upcoming|expected)\b/gi, " ")
      .replace(/\s+/g, " ")
      .trim();
    return `${lead.host}::${lead.isPdf ? "pdf" : "portal"}::${strippedTitle}::${(lead.scopeLabels || []).join("|")}`;
  };
  leads.sort((a, b) => {
    const tierDiff = tierOf(b) - tierOf(a);
    if (tierDiff !== 0) return tierDiff;
    if (b.isPdf !== a.isPdf) return b.isPdf ? 1 : -1;
    const badA = isWithdrawnOrTentativeLead(a) ? 1 : 0;
    const badB = isWithdrawnOrTentativeLead(b) ? 1 : 0;
    if (badA !== badB) return badA - badB;
    const yrDiff = confirmedCycleYearOf(b) - confirmedCycleYearOf(a);
    if (yrDiff !== 0) return yrDiff;
    return b.score - a.score;
  });
  // R5 (EVE-4B Batch 2.0 + Batch 2.2): Deduplicate visually identical portal rows AND collapse
  // superseded older cycles for the same canonical exam/document to the latest applicable confirmed cycle,
  // while preserving distinct PDFs, distinct paper scopes, and distinct exams.
  const seenVisualKey = new Set<string>();
  const seenCycleKey = new Set<string>();
  const hostCounts = new Map<string, number>();
  const deduped: OfficialSearchLead[] = [];
  const isSyntheticFallbackPdfTitle = (title: string, host: string): boolean => {
    const t = String(title || "").trim().toLowerCase();
    const h = String(host || "").trim().toLowerCase();
    return (
      t === "unverified pdf document" ||
      (h.length > 0 && t === `pdf document (${h})`)
    );
  };
  for (const lead of leads) {
    const normTitle = normalizeUnicodeScopeToken(lead.title);
    const hasSyntheticTitle = lead.isPdf && isSyntheticFallbackPdfTitle(lead.title, lead.host);
    const visualKey = lead.isPdf
      ? (hasSyntheticTitle
          ? `${lead.host}::pdf_url::${lead.url}`
          : `${lead.host}::pdf::${normTitle}::${(lead.scopeLabels || []).join("|")}::${lead.cycleYear || ""}`)
      : `${lead.host}::portal::${normTitle}`;
    if ((hasSyntheticTitle || normTitle.length >= 4) && seenVisualKey.has(visualKey)) continue;
    // Also collapse repeated generic portal titles on the same host (e.g. "RPSC | Syllabus").
    if (!lead.isPdf && isGenericPortalTitle(lead.title)) {
      const genericKey = `${lead.host}::generic_portal`;
      if (seenVisualKey.has(genericKey)) continue;
      seenVisualKey.add(genericKey);
    }
    if (!hasSyntheticTitle && normTitle.length >= 6 && confirmedCycleYearOf(lead) > 0) {
      const cycleKey = canonicalLeadCycleKey(lead);
      if (seenCycleKey.has(cycleKey)) continue;
      if (!isWithdrawnOrTentativeLead(lead)) {
        seenCycleKey.add(cycleKey);
      }
    }
    seenVisualKey.add(visualKey);
    const count = hostCounts.get(lead.host) || 0;
    const isDistinctPaper = lead.isPdf && (lead.isOfficialAllowlisted || (lead.scopeLabels && lead.scopeLabels.length > 0));
    if (count >= 3 && !isDistinctPaper) continue;
    hostCounts.set(lead.host, count + 1);
    deduped.push(lead);
  }
  return deduped;
}

/**
 * Explicit or Stage-2 automatic universal India + World Tavily discovery service.
 * Worker-safe redirect:"manual" + strict 3xx rejection + single <=11s deadline + fail-closed quota.
 */
export async function searchOfficialExamSources(params: {
  db?: D1Database;
  env: Env;
  user: AuthUser;
  request: OfficialSearchRequest;
  fetchImpl?: typeof fetch;
  nowMs?: number;
  timeoutMs?: number;
}): Promise<OfficialSearchResult> {
  const nowMs = params.nowMs ?? Date.now();
  const fetchImpl = params.fetchImpl ?? fetch;
  const req = params.request;
  const cleanQuery = String(req.query || "").trim();
  const domainPolicyPreview = resolveOfficialDomainPolicy(req);
  const isHostRecovery = domainPolicyPreview.purpose === "host_recovery" && domainPolicyPreview.includeDomains.length > 0;
  const cacheKind = isHostRecovery ? HOST_RECOVERY_CACHE_KIND : OFFICIAL_SEARCH_CACHE_KIND;
  const searchQueryUsed = buildTavilySearchQuery(req);
  const cacheKey = await buildOfficialSearchCacheKey(req);

  const overallBudgetMs = Math.max(
    1_000,
    Math.min(OFFICIAL_SEARCH_TOTAL_BUDGET_MS, params.timeoutMs ?? OFFICIAL_SEARCH_TOTAL_BUDGET_MS)
  );
  const deadline = new OperationDeadline(overallBudgetMs);

  const emptyBase = (
    status: OfficialSearchStatus,
    message: string,
    extra?: Partial<OfficialSearchResult>
  ): OfficialSearchResult => ({
    status,
    message,
    query: cleanQuery,
    searchQueryUsed,
    policyVersion: OFFICIAL_SEARCH_POLICY_VERSION,
    cacheKey,
    cached: false,
    leads: [],
    officialPdfUrls: [],
    officialPageUrls: [],
    webPdfUrls: [],
    webPageUrls: [],
    recommendedPortalUrl: "",
    examIdentityStatus: "unavailable",
    retryable: false,
    creditsUsed: 0,
    fetchedAt: nowMs,
    ...extra,
  });

  if (cleanQuery.length < 2 || !searchQueryUsed) {
    return emptyBase("invalid_query", "Enter at least 2 characters to search official sources.", {
      errorCode: "INVALID_QUERY",
    });
  }

  // 1. Check D1 cache first (zero Tavily credit spend; never bypass quota on forceRefresh)
  if (!req.forceRefresh) {
    const cached = await readCachedOfficialSearch(params.db, cacheKey, nowMs, cacheKind);
    if (cached) return cached;
  }

  // 2. Single-flight deduplication across concurrent identical requests
  return officialSearchCoalescer.run(cacheKey, async () => {
    if (!req.forceRefresh) {
      const cachedInner = await readCachedOfficialSearch(params.db, cacheKey, nowMs, cacheKind);
      if (cachedInner) return cachedInner;
    }

    const keys = resolveTavilyKeys(params.env);
    if (keys.length === 0) {
      return emptyBase(
        "not_configured",
        "Online search is not configured. Use the official portal or attach a PDF manually.",
        { errorCode: "OFFICIAL_SEARCH_NOT_CONFIGURED", retryable: false }
      );
    }

    // 3. Distributed per-admin daily + global monthly quota guard (fail-closed!)
    const quota = await readOfficialSearchQuota(params.db, params.user.email || params.user.uid, params.env, nowMs);
    if (quota.unavailable) {
      return emptyBase(
        "provider_unavailable",
        "Search quota check is temporarily unavailable. Retry shortly or open the portal directly.",
        { errorCode: "QUOTA_CHECK_UNAVAILABLE", quota, retryable: true }
      );
    }
    if (quota.adminDailyUsed >= quota.adminDailyCap) {
      return emptyBase(
        "quota_exceeded",
        `Daily search limit reached (${quota.adminDailyCap}/day). Cached results remain available.`,
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: false }
      );
    }
    if (quota.monthlyUsed >= quota.monthlyCap) {
      return emptyBase(
        "quota_exceeded",
        `Monthly search limit reached (${quota.monthlyCap}/month). Open the portal directly or attach a PDF manually.`,
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: false }
      );
    }

    // Reserve quota slot atomically BEFORE every billable upstream attempt (including key rotation & forceRefresh).
    const adminId = params.user.email || params.user.uid;
    const maxResults = Math.max(8, Math.min(15, Math.floor(req.maxResults ?? 15)));
    const domainPolicy = resolveOfficialDomainPolicy(req);

    let sawPlanExhausted = false;
    let sawRateLimit = false;
    let sawAuthError = false;
    let sawTransient = false;
    let sawRedirect = false;
    let attemptedAny = false;

    for (const keyEntry of keys) {
      if (isTavilySlotCoolingDown(keyEntry.slot, nowMs)) {
        sawRateLimit = true;
        continue;
      }
      const attemptTimeout = deadline.cappedTimeout(TAVILY_FETCH_TIMEOUT_MS, 500);
      if (attemptTimeout === 0) {
        sawTransient = true;
        break;
      }
      const reservation = await reserveOfficialSearchQuotaAtomic(params.db, adminId, keyEntry.slot, params.env, nowMs);
      if (!reservation.ok) {
        if (reservation.reason === "unavailable") {
          return emptyBase(
            "provider_unavailable",
            "Search quota reservation is temporarily unavailable. Retry shortly or open the portal directly.",
            { errorCode: "QUOTA_CHECK_UNAVAILABLE", quota, retryable: true }
          );
        }
        return emptyBase(
          "quota_exceeded",
          reservation.reason === "monthly_exceeded"
            ? `Monthly search limit reached (${reservation.monthlyCap}/month). Open the portal directly or attach a PDF manually.`
            : `Daily search limit reached (${reservation.adminDailyCap}/day). Cached results remain available.`,
          { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: false }
        );
      }
      attemptedAny = true;

      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), attemptTimeout);
      let res: Response;
      let rawBodyText = "";
      try {
        res = await fetchImpl("https://api.tavily.com/search", {
          method: "POST",
          // R1: Worker-safe redirect:"manual" (2024-09-23 rejects redirect:"error")
          // with explicit 3xx rejection below so Bearer API keys never cross redirects.
          redirect: "manual",
          headers: {
            "Content-Type": "application/json",
            Authorization: `Bearer ${keyEntry.key}`,
          },
          body: JSON.stringify({
            query: searchQueryUsed,
            search_depth: "basic",
            auto_parameters: false,
            max_results: maxResults,
            include_answer: false,
            include_raw_content: false,
            include_images: false,
            include_usage: true,
            exclude_domains: [...SPAM_OR_COACHING_HOSTS],
            ...(domainPolicy.includeDomains.length > 0 && domainPolicy.includeDomainsMode
              ? {
                  include_domains: domainPolicy.includeDomains,
                  include_domains_mode: domainPolicy.includeDomainsMode,
                }
              : {}),
          }),
          signal: controller.signal,
        });
        if (res.status >= 300 && res.status < 400) {
          clearTimeout(timer);
          markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_5XX_MS, nowMs);
          sawRedirect = true;
          sawTransient = true;
          continue;
        }
        if (res.ok) {
          rawBodyText = await res.text();
        }
      } catch {
        clearTimeout(timer);
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_5XX_MS, nowMs);
        sawTransient = true;
        continue;
      }
      clearTimeout(timer);

      if (res.status === 432) {
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_432_MS, nowMs);
        sawPlanExhausted = true;
        continue;
      }
      if (res.status === 429) {
        const retryAfterMs = parseRetryAfterMs(res.headers.get("retry-after"), nowMs);
        markTavilySlotCooldown(keyEntry.slot, retryAfterMs, nowMs);
        sawRateLimit = true;
        continue;
      }
      if (res.status === 401 || res.status === 403) {
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_AUTH_MS, nowMs);
        sawAuthError = true;
        continue;
      }
      if (!res.ok) {
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_5XX_MS, nowMs);
        sawTransient = true;
        continue;
      }

      let payload: any = null;
      try {
        payload = rawBodyText ? JSON.parse(rawBodyText) : await res.json();
      } catch {
        sawTransient = true;
        continue;
      }

      const rawResults = Array.isArray(payload?.results) ? payload.results : [];
      const creditsUsed = Number(payload?.usage?.credits ?? 1) || 1;
      const leads = await sanitizeTavilyLeads(rawResults, [req.query, req.post, req.paper].filter(Boolean).join(" "));
      const officialPdfUrls = leads.filter((l) => l.isOfficialAllowlisted && l.isPdf).map((l) => l.url);
      const officialPageUrls = leads.filter((l) => l.isOfficialAllowlisted && !l.isPdf).map((l) => l.url);
      const webPdfUrls = leads.filter((l) => !l.isOfficialAllowlisted && l.isPdf).map((l) => l.url);
      const webPageUrls = leads.filter((l) => !l.isOfficialAllowlisted && !l.isPdf).map((l) => l.url);
      const recommendedPortalUrl = officialPageUrls[0] || officialPdfUrls[0] || webPageUrls[0] || webPdfUrls[0] || "";

      const okResult: OfficialSearchResult = {
        status: leads.length > 0 ? "ok" : "no_results",
        message:
          leads.length > 0
            ? `Found ${leads.length} selectable result(s).`
            : "No matching syllabus documents found for this query.",
        query: cleanQuery,
        searchQueryUsed,
        policyVersion: OFFICIAL_SEARCH_POLICY_VERSION,
        cacheKey,
        cached: false,
        leads,
        officialPdfUrls,
        officialPageUrls,
        webPdfUrls,
        webPageUrls,
        recommendedPortalUrl,
        examIdentityStatus: leads.length === 0 ? "unavailable" : leads.some((l) => l.isOfficialAllowlisted) ? "resolved" : "ambiguous",
        retryable: false,
        creditsUsed,
        providerSlot: keyEntry.slot,
        quota: {
          adminDailyUsed: quota.adminDailyUsed + 1,
          adminDailyCap: quota.adminDailyCap,
          monthlyUsed: quota.monthlyUsed + 1,
          monthlyCap: quota.monthlyCap,
        },
        fetchedAt: nowMs,
      };
      await writeCachedOfficialSearch(
        params.db,
        cacheKey,
        okResult,
        leads.length > 0 ? OFFICIAL_SEARCH_POSITIVE_TTL_MS : OFFICIAL_SEARCH_NO_RESULT_TTL_MS,
        nowMs,
        cacheKind
      );
      return okResult;
    }

    if (sawPlanExhausted || (sawRateLimit && !sawTransient) || (!attemptedAny && keys.length > 0)) {
      const limitRes = emptyBase(
        "provider_limit_reached",
        sawPlanExhausted
          ? "Search provider quota is exhausted. Open the official portal directly or attach a PDF manually."
          : "Search provider is temporarily rate-limited. Retry shortly or open the portal.",
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: !sawPlanExhausted }
      );
      await writeCachedOfficialSearch(params.db, cacheKey, limitRes, OFFICIAL_SEARCH_TRANSIENT_TTL_MS, nowMs, cacheKind);
      return limitRes;
    }

    const failRes = emptyBase(
      "provider_unavailable",
      sawRedirect
        ? "Search provider returned a blocked redirect."
        : sawAuthError && !sawTransient
          ? "Search provider authentication failed."
          : "Search provider timed out or is temporarily unavailable. Retry shortly.",
      {
        errorCode: sawRedirect ? "PROVIDER_REDIRECT_BLOCKED" : sawAuthError && !sawTransient ? "PROVIDER_AUTH_ERROR" : "PROVIDER_UNAVAILABLE",
        quota,
        retryable: sawTransient && !sawRedirect,
      }
    );
    await writeCachedOfficialSearch(params.db, cacheKey, failRes, OFFICIAL_SEARCH_TRANSIENT_TTL_MS, nowMs, cacheKind);
    return failRes;
  }).promise;
}

function textOnly(html: string): string {
  return html.replace(/<[^>]*>/g, " ").replace(/&amp;/g, "&").replace(/&nbsp;/g, " ").replace(/\s+/g, " ").trim();
}

export async function discoverDirectoryAuthority(
  query: string, fetchImpl: typeof fetch = fetch
): Promise<DirectoryAuthorityEvidence | null> {
  const normalized = normalizeCatalogQuery(query);
  const authorityPrefix = normalized.match(/^(.+?\b(?:commission|board|department|authority|university|council)\b)/i)?.[1];
  const q = authorityPrefix || (/^[a-z]{3,10}$/i.test(normalized) ? normalized : "");
  if (!q || q.length > 120) return null;
  const url = "https://igod.gov.in/search?keyword=" + encodeURIComponent(q);
  const page = await fetchOfficialUrlSafe(url, fetchImpl, 8_000, ["igod.gov.in"]).catch(() => null);
  if (!page || page.kind !== "html" || !page.rawHtml || new URL(page.finalUrl).hostname !== "igod.gov.in") return null;
  const hits = new Map<string, DirectoryAuthorityEvidence>();
  for (const m of page.rawHtml.matchAll(/<a\b[^>]*href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)<\/a>/gi)) {
    const title = textOnly(m[2]).slice(0, 220);
    const norm = normalizeCatalogQuery(title);
    if (!(" " + norm + " ").includes(" " + q + " ")) continue;
    const raw = m[1].replace(/&amp;/g, "&");
    if (!isAllowlistedOfficialUrl(raw)) continue;
    const host = new URL(raw).hostname.toLowerCase();
    if (host === "igod.gov.in") continue;
    hits.set(host, { directoryUrl: page.finalUrl, title, homepage: raw });
  }
  return hits.size === 1 ? [...hits.values()][0] : null;
}

export function isAuthorityOnlyQuery(query: string, boardName: string): boolean {
  const q = normalizeCatalogQuery(query);
  if (!q) return false;
  const auth = resolveMatchingAuthorities(boardName || query);
  return auth.some(a => [a.displayName, a.boardKey, ...a.aliases, boardName].some(label =>
    normalizeCatalogQuery(label) === q));
}

export async function discoverAuthorityExamChoices(query: string, boardName: string, fetchImpl: typeof fetch) {
  const authorities = resolveMatchingAuthorities([query, boardName].join(" "));
  const adapters = resolveBoardAdaptersForExam(query, boardName);
  const seeds = new Map<string, OfficialBoardAdapter | undefined>();
  for (const a of adapters) for (const u of a.listingUrls) seeds.set(u, a);
  for (const a of authorities) for (const u of a.listingUrls || a.officialHosts.map(h => "https://" + h + "/")) {
    if (!seeds.has(u)) seeds.set(u, undefined);
  }
  const options = new Set<string>();
  let portal = "";
  const started = Date.now();
  for (const [url, adapter] of [...seeds.entries()].slice(0, 4)) {
    if (Date.now() - started > 13_000) break;
    const page = await fetchOfficialUrlSafe(url, fetchImpl, 4_000, adapter?.officialHosts || authorities.flatMap(a => a.officialHosts)).catch(() => null);
    if (!page || page.kind !== "html" || !page.rawHtml) continue;
    const host = new URL(page.finalUrl).hostname;
    if (!authorities.some(a => a.officialHosts.some(h => host === h || host.endsWith("." + h)))) continue;
    const candidatePortal = isMachineListingUrl(page.finalUrl) ? ([...seeds.keys()].find(u => !isMachineListingUrl(u)) || "") : page.finalUrl;
    const rows = extractBoardCandidateLinksFromHtml(page.rawHtml, page.finalUrl, { examName: query, boardName }, adapter);
    for (const row of rows.pdfCandidates) {
      const title = textOnly(row.contextText || row.anchorText || "").slice(0, 180);
      if (title.length < 12 || !row.cycleYear ||
          /\b(?:result|admit card|answer key|press note|standing order|amendment|corrigendum|extension)\b|परिणाम|प्रेस नोट|उत्तर कुंजी|प्रवेश पत्र|स्थाय[ीि] आदेश|स्थाई आदेश|आवेदन तिथि|अस्वीकृत|रोजगार उत्सव|परीक्षा तिथि|के संबंध|के सम्बंध/iu.test(title)) continue;
      options.add(title);
      if (!portal) portal = candidatePortal;
      if (options.size >= 12) break;
    }
    if (options.size >= 12) break;
  }
  return { options: [...options], portal: portal || [...seeds.keys()].find(u => !isMachineListingUrl(u)) || "" };
}

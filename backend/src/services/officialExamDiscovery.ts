// Public official authority bootstrap + explicit plugin-free Tavily official discovery.
// Zero calls on autocomplete/typing. Strict allowlist + D1 cache + quota/cooldown safety.
import {
  fetchOfficialUrlSafe,
  isAllowlistedOfficialUrl,
  isDiscoveryLeadUrl,
  sanitizeDisplayUrl,
  sha256Hex,
  upgradeAllowlistedHttpToHttps,
} from "./adminAiCopilot";
import { normalizeCatalogQuery, resolveMatchingAuthorities } from "./officialExamCatalog";
import {
  extractBoardCandidateLinksFromHtml,
  isMachineListingUrl,
  resolveBoardAdaptersForExam,
  type OfficialBoardAdapter,
} from "./officialBoardAdapters";
import { InFlightCoalescer } from "./examDiscoveryBudget";
import { checkPreAiDenyList, canonicalBoard } from "./officialDocGate";
import type { AuthUser, Env } from "../types";

export interface DirectoryAuthorityEvidence {
  directoryUrl: string;
  title: string;
  homepage: string;
}

export const OFFICIAL_SEARCH_POLICY_VERSION = "tavily-official-v1";
export const OFFICIAL_SEARCH_CACHE_KIND = "official_search";
export const OFFICIAL_SEARCH_ENDPOINT = "/api/admin/ai/official-search";

export const OFFICIAL_SEARCH_POSITIVE_TTL_MS = 6 * 60 * 60 * 1000; // 6h
export const OFFICIAL_SEARCH_NO_RESULT_TTL_MS = 15 * 60 * 1000;    // 15m
export const OFFICIAL_SEARCH_TRANSIENT_TTL_MS = 60 * 1000;         // 60s (within 30-120s)

export const DEFAULT_TAVILY_MONTHLY_CAP = 900;
export const DEFAULT_TAVILY_DAILY_PER_ADMIN_CAP = 50;
export const TAVILY_FETCH_TIMEOUT_MS = 8_000;
export const TAVILY_COOLDOWN_AUTH_MS = 15 * 60 * 1000;     // 15m
export const TAVILY_COOLDOWN_429_DEFAULT_MS = 60 * 1000;   // 60s
export const TAVILY_COOLDOWN_432_MS = 24 * 60 * 60 * 1000; // 24h plan/workspace exhaustion
export const TAVILY_COOLDOWN_5XX_MS = 60 * 1000;           // 60s

const DEFAULT_TAVILY_RESTRICT_DOMAINS = [
  "gov.in",
  "nic.in",
  "ibps.in",
  "sbi.bank.in",
  "sbi.co.in",
  "rbi.org.in",
  "nmc.org.in",
  "nta.ac.in",
  "jeeadv.ac.in",
  "iimcat.ac.in",
  "consortiumofnlus.ac.in",
  "aiimsexams.ac.in",
  "ac.in",
  "edu.in",
] as const;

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
}

export interface OfficialSearchLead {
  url: string;
  title: string;
  snippet: string;
  host: string;
  isPdf: boolean;
  isOfficialAllowlisted: boolean;
  isDiscoveryLead: boolean;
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
  discoveryLeadUrls: string[];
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

function normalizeScopeToken(raw: string | undefined | null): string {
  return String(raw || "")
    .normalize("NFC")
    .replace(/[०-९]/g, (d) => String("०१२३४५६७८९".indexOf(d)))
    .toLowerCase()
    .replace(/\bpaper[\s._-]*iv\b/g, "paper 4")
    .replace(/\bpaper[\s._-]*iii\b/g, "paper 3")
    .replace(/\bpaper[\s._-]*ii\b/g, "paper 2")
    .replace(/\bpaper[\s._-]*i\b/g, "paper 1")
    .replace(/\bpaper[\s._-]*v\b/g, "paper 5")
    .replace(/\bgroup[\s._-]*iia\b/g, "group 2a")
    .replace(/\bgroup[\s._-]*ii\b/g, "group 2")
    .replace(/\bgroup[\s._-]*i\b/g, "group 1")
    .replace(/[^a-z0-9\u0900-\u097f]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

/**
 * Deterministic cache key preserving exact authority (HSSC vs SSC),
 * group (Group 2 vs 2A), paper (Paper I vs II), and post (SI Combined vs Telecom).
 */
export async function buildOfficialSearchCacheKey(req: OfficialSearchRequest): Promise<string> {
  const normQuery = normalizeScopeToken(req.query);
  const authorityToken = canonicalBoard(req.boardName || req.query) || normalizeScopeToken(req.boardName);
  const tuple = [
    OFFICIAL_SEARCH_POLICY_VERSION,
    normQuery,
    authorityToken,
    req.officialYear && Number.isInteger(req.officialYear) ? String(req.officialYear) : "",
    normalizeScopeToken(req.department),
    normalizeScopeToken(req.post),
    normalizeScopeToken(req.stage),
    normalizeScopeToken(req.level),
    normalizeScopeToken(req.paper),
    normalizeScopeToken(req.subject),
  ];
  const digest = await sha256Hex(JSON.stringify(tuple));
  return `${OFFICIAL_SEARCH_CACHE_KIND}:${OFFICIAL_SEARCH_POLICY_VERSION}:${digest}`;
}

export function buildTavilySearchQuery(req: OfficialSearchRequest): string {
  const parts = [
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
  const base = Array.from(new Set(parts)).join(" ").replace(/\s+/g, " ").trim();
  if (!base) return "";
  if (/\bsyllab(?:us|i)\b|पाठ्यक्रम/i.test(base)) return `${base} official pdf`.slice(0, 260);
  return `${base} official syllabus pdf`.slice(0, 260);
}

function resolveIncludeDomains(req: OfficialSearchRequest): string[] {
  const authorities = resolveMatchingAuthorities([req.boardName || "", req.query || ""].join(" ").trim());
  const scopedHosts = new Set<string>();
  for (const a of authorities) {
    for (const h of a.officialHosts) {
      const clean = h.toLowerCase().replace(/^www\./, "").trim();
      if (clean) scopedHosts.add(clean);
    }
  }
  if (scopedHosts.size > 0) {
    return Array.from(scopedHosts).slice(0, 20);
  }
  return [...DEFAULT_TAVILY_RESTRICT_DOMAINS];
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
): Promise<{ adminDailyUsed: number; adminDailyCap: number; monthlyUsed: number; monthlyCap: number }> {
  const adminDailyCap = parsePositiveInt(env.TAVILY_DAILY_PER_ADMIN_CAP, DEFAULT_TAVILY_DAILY_PER_ADMIN_CAP, 1, 500);
  const monthlyCap = parsePositiveInt(env.TAVILY_MONTHLY_CAP, DEFAULT_TAVILY_MONTHLY_CAP, 1, 10_000);
  if (!db) {
    return { adminDailyUsed: 0, adminDailyCap, monthlyUsed: 0, monthlyCap };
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
    return { adminDailyUsed: 0, adminDailyCap, monthlyUsed: 0, monthlyCap };
  }
}

async function recordOfficialSearchUsage(
  db: D1Database | undefined,
  adminEmail: string,
  status: string,
  slot: string,
  nowMs: number
): Promise<void> {
  if (!db) return;
  try {
    await db
      .prepare(
        `INSERT INTO ai_copilot_usage (id, admin_email, endpoint, mode, status, model_used, created_at)
         VALUES (?, ?, ?, 'search', ?, ?, ?)`
      )
      .bind(crypto.randomUUID(), adminEmail || "unknown", OFFICIAL_SEARCH_ENDPOINT, status, slot, nowMs)
      .run();
  } catch {
    // Usage logging failure must not crash discovery
  }
}

async function readCachedOfficialSearch(
  db: D1Database | undefined,
  cacheKey: string,
  nowMs: number
): Promise<OfficialSearchResult | null> {
  if (!db) return null;
  try {
    const row = await db
      .prepare(
        `SELECT response_json, expires_at FROM ai_copilot_cache
         WHERE cache_key = ? AND kind = ? AND prompt_version = ? LIMIT 1`
      )
      .bind(cacheKey, OFFICIAL_SEARCH_CACHE_KIND, OFFICIAL_SEARCH_POLICY_VERSION)
      .first<{ response_json?: string; expires_at?: number }>();
    if (!row || !row.response_json || Number(row.expires_at || 0) <= nowMs) return null;
    const parsed = JSON.parse(row.response_json) as OfficialSearchResult;
    if (!parsed || typeof parsed !== "object" || !Array.isArray(parsed.leads)) return null;
    return { ...parsed, cached: true };
  } catch {
    return null;
  }
}

async function writeCachedOfficialSearch(
  db: D1Database | undefined,
  cacheKey: string,
  result: OfficialSearchResult,
  ttlMs: number,
  nowMs: number
): Promise<void> {
  if (!db || ttlMs <= 0) return;
  try {
    await db
      .prepare(
        `INSERT OR REPLACE INTO ai_copilot_cache
         (cache_key, kind, response_json, model_used, prompt_version, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        cacheKey,
        OFFICIAL_SEARCH_CACHE_KIND,
        JSON.stringify({ ...result, cached: false }),
        result.providerSlot || "tavily",
        OFFICIAL_SEARCH_POLICY_VERSION,
        nowMs,
        nowMs + ttlMs
      )
      .run();
  } catch {
    // Cache write errors are non-fatal
  }
}

function classifyExamIdentityStatus(
  req: OfficialSearchRequest,
  leads: OfficialSearchLead[]
): "resolved" | "ambiguous" | "unavailable" {
  if (isAuthorityOnlyQuery(req.query, req.boardName || "")) return "ambiguous";
  if (leads.length === 0) return "unavailable";
  return leads.some((l) => l.isOfficialAllowlisted) ? "resolved" : "ambiguous";
}

function sanitizeTavilyLeads(rawResults: unknown[]): OfficialSearchLead[] {
  const seen = new Set<string>();
  const leads: OfficialSearchLead[] = [];
  for (const item of rawResults) {
    if (!item || typeof item !== "object") continue;
    const row = item as Record<string, unknown>;
    const upgraded = sanitizeDisplayUrl(upgradeAllowlistedHttpToHttps(String(row.url || "")));
    if (!upgraded || seen.has(upgraded)) continue;
    let parsed: URL;
    try {
      parsed = new URL(upgraded);
    } catch {
      continue;
    }
    if (parsed.protocol !== "https:" || parsed.username || parsed.password) continue;
    const isOfficial = isAllowlistedOfficialUrl(upgraded);
    const isLead = isOfficial || isDiscoveryLeadUrl(upgraded);
    // Drop arbitrary .org.in / .bank.in / .co.in / .com / coaching domains immediately.
    if (!isLead) continue;
    const title = textOnly(String(row.title || "")).slice(0, 220);
    const snippet = textOnly(String(row.content || "")).slice(0, 320);
    if (checkPreAiDenyList({ url: upgraded, linkText: title }).denied) continue;
    seen.add(upgraded);
    const isPdf = /\.pdf(\?|$|#)/i.test(parsed.pathname + parsed.search);
    const rawScore = Number(row.score || 0);
    const score =
      (Number.isFinite(rawScore) ? rawScore : 0) +
      (isOfficial ? 2 : 0) +
      (isPdf ? 3 : 0) +
      (/syllab|curriculum|पाठ्यक्रम/i.test(`${upgraded} ${title}`) ? 1.5 : 0);
    leads.push({
      url: upgraded,
      title: title || parsed.hostname,
      snippet,
      host: parsed.hostname.toLowerCase(),
      isPdf,
      isOfficialAllowlisted: isOfficial,
      isDiscoveryLead: !isOfficial,
      score,
    });
  }
  leads.sort((a, b) => b.score - a.score);
  return leads;
}

/**
 * Explicit plugin-free Tavily official discovery service.
 * NEVER called on autocomplete/typing. Shared cleanly between POST /api/admin/ai/official-search
 * and POST /api/admin/ai/syllabus-stage (preventing double-billing).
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
  const searchQueryUsed = buildTavilySearchQuery(req);
  const cacheKey = await buildOfficialSearchCacheKey(req);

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
    discoveryLeadUrls: [],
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

  // 1. Check D1 cache first (zero Tavily credit spend!)
  if (!req.forceRefresh) {
    const cached = await readCachedOfficialSearch(params.db, cacheKey, nowMs);
    if (cached) return cached;
  }

  // 2. Single-flight deduplication across concurrent identical requests
  return officialSearchCoalescer.run(cacheKey, async () => {
    if (!req.forceRefresh) {
      const cachedInner = await readCachedOfficialSearch(params.db, cacheKey, nowMs);
      if (cachedInner) return cachedInner;
    }

    const keys = resolveTavilyKeys(params.env);
    if (keys.length === 0) {
      return emptyBase(
        "not_configured",
        "Official online search is not configured. Use the official portal or upload a PDF manually.",
        { errorCode: "OFFICIAL_SEARCH_NOT_CONFIGURED", retryable: false }
      );
    }

    // 3. Distributed per-admin daily + global monthly quota guard
    const quota = await readOfficialSearchQuota(params.db, params.user.email || params.user.uid, params.env, nowMs);
    if (quota.adminDailyUsed >= quota.adminDailyCap) {
      return emptyBase(
        "quota_exceeded",
        `Daily official search limit reached (${quota.adminDailyCap}/day). Use cached results or open the official portal.`,
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: false }
      );
    }
    if (quota.monthlyUsed >= quota.monthlyCap) {
      return emptyBase(
        "quota_exceeded",
        `Monthly official search limit reached (${quota.monthlyCap}/month). Open the official portal or attach a PDF manually.`,
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: false }
      );
    }

    const includeDomains = resolveIncludeDomains(req);
    const maxResults = Math.max(8, Math.min(10, Math.floor(req.maxResults ?? 8)));
    const timeoutMs = Math.max(1_000, Math.min(TAVILY_FETCH_TIMEOUT_MS, params.timeoutMs ?? TAVILY_FETCH_TIMEOUT_MS));

    let sawPlanExhausted = false;
    let sawRateLimit = false;
    let sawAuthError = false;
    let sawTransient = false;
    let attemptedAny = false;

    for (const keyEntry of keys) {
      if (isTavilySlotCoolingDown(keyEntry.slot, nowMs)) {
        sawRateLimit = true;
        continue;
      }
      attemptedAny = true;
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), timeoutMs);
      let res: Response;
      try {
        res = await fetchImpl("https://api.tavily.com/search", {
          method: "POST",
          redirect: "error",
          headers: {
            "Content-Type": "application/json",
            Authorization: `Bearer ${keyEntry.key}`,
          },
          body: JSON.stringify({
            query: searchQueryUsed,
            search_depth: "basic",
            auto_parameters: false,
            include_domains_mode: "restrict",
            include_domains: includeDomains,
            max_results: maxResults,
            include_answer: false,
            include_raw_content: false,
            include_images: false,
            include_usage: true,
          }),
          signal: controller.signal,
        });
      } catch {
        clearTimeout(timer);
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_5XX_MS, nowMs);
        sawTransient = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, "network_error", keyEntry.slot, nowMs);
        continue;
      }
      clearTimeout(timer);

      if (res.status === 432) {
        // Workspace/plan exhaustion: long cooldown, NEVER retry storm.
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_432_MS, nowMs);
        sawPlanExhausted = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, "http_432", keyEntry.slot, nowMs);
        continue;
      }
      if (res.status === 429) {
        const retryAfterMs = parseRetryAfterMs(res.headers.get("retry-after"), nowMs);
        markTavilySlotCooldown(keyEntry.slot, retryAfterMs, nowMs);
        sawRateLimit = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, "http_429", keyEntry.slot, nowMs);
        continue;
      }
      if (res.status === 401 || res.status === 403) {
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_AUTH_MS, nowMs);
        sawAuthError = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, `http_${res.status}`, keyEntry.slot, nowMs);
        continue;
      }
      if (!res.ok) {
        markTavilySlotCooldown(keyEntry.slot, TAVILY_COOLDOWN_5XX_MS, nowMs);
        sawTransient = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, `http_${res.status}`, keyEntry.slot, nowMs);
        continue;
      }

      let payload: any = null;
      try {
        payload = await res.json();
      } catch {
        sawTransient = true;
        await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, "invalid_json", keyEntry.slot, nowMs);
        continue;
      }

      const rawResults = Array.isArray(payload?.results) ? payload.results : [];
      const creditsUsed = Number(payload?.usage?.credits ?? 1) || 1;
      const leads = sanitizeTavilyLeads(rawResults);
      const officialPdfUrls = leads.filter((l) => l.isOfficialAllowlisted && l.isPdf).map((l) => l.url);
      const officialPageUrls = leads.filter((l) => l.isOfficialAllowlisted && !l.isPdf).map((l) => l.url);
      const discoveryLeadUrls = leads.filter((l) => l.isDiscoveryLead).map((l) => l.url);
      const recommendedPortalUrl = officialPageUrls[0] || officialPdfUrls[0] || discoveryLeadUrls[0] || "";
      const examIdentityStatus = classifyExamIdentityStatus(req, leads);

      const okResult: OfficialSearchResult = {
        status: leads.length > 0 ? "ok" : "no_results",
        message:
          leads.length > 0
            ? `Found ${leads.length} official/academic lead(s).`
            : "No matching official syllabus links found for this search.",
        query: cleanQuery,
        searchQueryUsed,
        policyVersion: OFFICIAL_SEARCH_POLICY_VERSION,
        cacheKey,
        cached: false,
        leads,
        officialPdfUrls,
        officialPageUrls,
        discoveryLeadUrls,
        recommendedPortalUrl,
        examIdentityStatus,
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
      await recordOfficialSearchUsage(params.db, params.user.email || params.user.uid, okResult.status, keyEntry.slot, nowMs);
      await writeCachedOfficialSearch(
        params.db,
        cacheKey,
        okResult,
        leads.length > 0 ? OFFICIAL_SEARCH_POSITIVE_TTL_MS : OFFICIAL_SEARCH_NO_RESULT_TTL_MS,
        nowMs
      );
      return okResult;
    }

    if (sawPlanExhausted || (sawRateLimit && !sawTransient) || (!attemptedAny && keys.length > 0)) {
      const limitRes = emptyBase(
        "provider_limit_reached",
        sawPlanExhausted
          ? "Official search provider quota is exhausted. Open the official portal directly or upload a PDF manually."
          : "Official search provider is temporarily rate-limited. Retry shortly or open the official portal.",
        { errorCode: "PROVIDER_LIMIT_REACHED", quota, retryable: !sawPlanExhausted }
      );
      await writeCachedOfficialSearch(params.db, cacheKey, limitRes, OFFICIAL_SEARCH_TRANSIENT_TTL_MS, nowMs);
      return limitRes;
    }

    const failRes = emptyBase(
      "provider_unavailable",
      sawAuthError && !sawTransient
        ? "Official search provider authentication failed."
        : "Official search provider is temporarily unavailable. Retry or open the official portal.",
      { errorCode: sawAuthError && !sawTransient ? "PROVIDER_AUTH_ERROR" : "PROVIDER_UNAVAILABLE", quota, retryable: sawTransient }
    );
    await writeCachedOfficialSearch(params.db, cacheKey, failRes, OFFICIAL_SEARCH_TRANSIENT_TTL_MS, nowMs);
    return failRes;
  }).promise;
}

function textOnly(html: string): string {
  return html.replace(/<[^>]*>/g, " ").replace(/&amp;/g, "&").replace(/&nbsp;/g, " ").replace(/\s+/g, " ").trim();
}

/** Search explicitly named authorities in the NIC-maintained IGOD directory.
 * Do not derive guessed hosts or treat arbitrary search results as issuer evidence.
 */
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
    // All typed words must establish an exact, contiguous authority name.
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

/** Return actual linked notice titles for an unscoped authority, never fill fields from a directory lead. */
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

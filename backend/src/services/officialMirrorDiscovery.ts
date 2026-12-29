// ============================================================================
// Pack 20B: Tier-3 Trusted Official-Mirror Discovery Fallback
// Bounded direct HTTPS fetch of curated mirror index pages (zero Gemini Search
// Grounding). Used ONLY after Tier 1 (Approved Vault) and Tier 2 (Direct .gov.in)
// fail to yield a gate-passing official syllabus PDF.
// Every downloaded PDF is validated with %PDF- magic bytes, <= 15 MB cap, and
// run through the BLIND officialDocGate (requiring is_original_govt_document=true
// and has_third_party_branding=false for mirror-hosted PDFs).
// ============================================================================

import { Env } from "../types";
import { isAllowlistedOfficialUrl, sha256Hex } from "./adminAiCopilot";
import {
  checkPreAiDenyList,
  OfficialDocGateResult,
  OfficialPdfClassifierFn,
  runOfficialDocGate,
} from "./officialDocGate";

export const MIRROR_INDEX_SYLLABUS = "https://www.sarkariresult.com/syllabus/";
export const MIRROR_INDEX_RPSC = "https://www.sarkariresult.com/rpsc/";
export const MIRROR_INDEX_LATEST_JOB = "https://www.sarkariresult.com/latestjob/";
export const FREEJOBALERT_INDEX_SYLLABUS = "https://www.freejobalert.com/syllabus/";

// Strictly exact vetted HTTPS notice hosts (zero fake clones, zero subdomain wildcards).
const VETTED_NOTICE_HTML_HOSTS = new Set([
  "sarkariresult.com",
  "www.sarkariresult.com",
  "freejobalert.com",
  "www.freejobalert.com",
]);
const MIRROR_HTML_HOSTS = VETTED_NOTICE_HTML_HOSTS;
const MIRROR_PDF_HOSTS = new Set(["doc.sarkariresults.org.in"]);

export function isVettedNoticePortalHost(rawUrl: string): boolean {
  try {
    const parsed = new URL(rawUrl);
    if (parsed.protocol !== "https:") return false;
    if (parsed.username || parsed.password) return false;
    if (parsed.port && parsed.port !== "443") return false;
    return VETTED_NOTICE_HTML_HOSTS.has(parsed.hostname.toLowerCase());
  } catch {
    return false;
  }
}

export function isCloneOfVettedNoticeHost(rawUrl: string): boolean {
  try {
    const host = new URL(rawUrl).hostname.toLowerCase();
    if (VETTED_NOTICE_HTML_HOSTS.has(host) || MIRROR_PDF_HOSTS.has(host)) return false;
    return /(?:sarkari[\s_-]*result|free[\s_-]*job[\s_-]*alert)/i.test(host);
  } catch {
    return false;
  }
}

const MIRROR_FETCH_TIMEOUT_MS = 10_000;
const MIRROR_MAX_HTML_BYTES = 1_500_000;
const MIRROR_MAX_PDF_BYTES = 15 * 1024 * 1024;
const MIRROR_MAX_REDIRECT_HOPS = 4;
const MIRROR_MAX_CANDIDATE_PDFS = 2;
const MIRROR_MAX_DETAIL_PAGES = 2;
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);

const SKIP_DETAIL_PAGE_RE =
  /(?:^|[^a-z0-9])(?:admit[\s_-]*cards?|results?|answer[\s_-]*keys?|cut[\s_-]*offs?|corrections?|date[\s_-]*extended|press[\s_-]*notes?|interviews?|score[\s_-]*cards?|counsel(?:l)?ing|edit[\s_-]*form)(?:$|[^a-z0-9])/i;

const SKIP_PDF_LINK_RE =
  /(?:^|[^a-z0-9])(?:corrections?|date[\s_-]*extended|admit(?:[\s_-]*cards?)?|results?|answer[\s_-]*keys?|press[\s_-]*notes?|cut[\s_-]*offs?|interviews?|notice[\s_-]*for[\s_-]*date)(?:$|[^a-z0-9])/i;

const SYLLABUS_SIGNAL_RE = /\b(syllabus|exam[\s_-]*pattern|scheme[\s_-]*of[\s_-]*exam)\b/i;
const NOTIFICATION_SIGNAL_RE = /\b(notification|vigyapti|advt|advertisement|information[\s_-]*bulletin|brochure)\b/i;

// Data-driven optional board index hints (never RPSC-only hardcoded discovery).
const BOARD_NOTICE_INDEX_HINTS: ReadonlyArray<{ match: RegExp; urls: readonly string[] }> = [
  { match: /\b(rajasthan|rpsc|rssb|rsmssb|raj[\s_-]*police|reet|rbse|bser)\b/i, urls: [MIRROR_INDEX_RPSC] },
];

const MONTH_SLUG_YEAR_RE =
  /(?:^|[-_/])(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*[-_]?(\d{2})(?:$|[-_/.])/i;

const FULL_YEAR_RE = /\b(20[12]\d)\b/g;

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
  "online",
  "form",
  "apply",
  "syllabus",
  "notification",
  "latest",
  "new",
  "pdf",
  "download",
  "direct",
  "link",
  "official",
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

const DISTINCT_POST_CONFLICTS: ReadonlyArray<[string, RegExp]> = [
  ["cgl", /\b(cgl|combined[\s_-]*graduate[\s_-]*level)\b/i],
  ["chsl", /\b(chsl|combined[\s_-]*higher[\s_-]*secondary)\b/i],
  ["gd", /\b(gd|general[\s_-]*duty)\b/i],
  ["mts", /\b(mts|multi[\s_-]*tasking)\b/i],
  ["cpo", /\b(cpo)\b/i],
  ["je", /\b(je|junior[\s_-]*engineer)\b/i],
  ["ae", /\b(ae|assistant[\s_-]*engineer)\b/i],
  ["constable", /\b(constable)\b/i],
  ["sub_inspector", /\b(sub[\s_-]*inspector|\bsi\b)\b/i],
  ["patwari", /\b(patwari)\b/i],
  ["vdo", /\b(vdo|gram[\s_-]*vikas)\b/i],
  ["ldc", /\b(ldc|lower[\s_-]*division[\s_-]*clerk)\b/i],
  ["po", /\b(\bpo\b|probationary[\s_-]*officer)\b/i],
  ["clerk", /\b(clerk|junior[\s_-]*associate)\b/i],
  ["ras", /\b(\bras\b|\brts\b)\b/i],
  ["school_lecturer", /\b(school[\s_-]*lecturer|1st[\s_-]*grade|first[\s_-]*grade|pgt)\b/i],
  ["senior_teacher", /\b(senior[\s_-]*teacher|2nd[\s_-]*grade|second[\s_-]*grade|tgt)\b/i],
  ["assistant_professor", /\b(assistant[\s_-]*professor|asst[\s._-]*prof)\b/i],
  ["ntpc", /\b(ntpc)\b/i],
  ["group_d", /\b(group[\s_-]*d)\b/i],
  ["alp", /\b(\balp\b|assistant[\s_-]*loco[\s_-]*pilot)\b/i],
];

export interface MirrorDetailPageCandidate {
  url: string;
  title: string;
  indexUrl: string;
  year: number;
  score: number;
}

export interface MirrorPdfLinkCandidate {
  url: string;
  fileName: string;
  contextText: string;
  sourceIsMirror: boolean;
  sourceMirrorHost: string;
  isSyllabus: boolean;
  score: number;
}

export interface MirrorDiscoveryResult {
  found: boolean;
  pdfBytes?: Uint8Array;
  sha256?: string;
  fileName?: string;
  sourceUrl?: string;
  mirrorSourceUrl?: string;
  sourceMirrorHost?: string;
  sourceIsMirror?: boolean;
  verificationStatus?: "admin_uploaded" | "unverified";
  officialVerified?: false;
  requiresExplicitReview?: boolean;
  gateResult?: OfficialDocGateResult;
  lastRejectReason?: string;
  attemptedUrls: string[];
}

function isMirrorHtmlUrl(rawUrl: string): boolean {
  try {
    const parsed = new URL(rawUrl);
    if (parsed.protocol !== "https:") return false;
    if (parsed.username || parsed.password) return false;
    if (parsed.port && parsed.port !== "443") return false;
    return MIRROR_HTML_HOSTS.has(parsed.hostname.toLowerCase());
  } catch {
    return false;
  }
}

function isMirrorPdfUrl(rawUrl: string): boolean {
  try {
    const parsed = new URL(rawUrl);
    if (parsed.protocol !== "https:") return false;
    if (parsed.username || parsed.password) return false;
    if (parsed.port && parsed.port !== "443") return false;
    return MIRROR_PDF_HOSTS.has(parsed.hostname.toLowerCase());
  } catch {
    return false;
  }
}

function stripTags(html: string): string {
  return html
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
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
    const segs = parsed.pathname.split("/").filter(Boolean);
    const last = segs[segs.length - 1] || "";
    const decoded = safeDecode(last).replace(/[^\w.\-() ]+/g, "_").trim();
    if (decoded.toLowerCase().endsWith(".pdf")) {
      return decoded.slice(0, 140);
    }
    return decoded ? `${decoded.slice(0, 120)}.pdf` : "official-syllabus.pdf";
  } catch {
    return "official-syllabus.pdf";
  }
}

function tokenize(raw: string): string[] {
  const norm = String(raw || "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim();
  if (!norm) return [];
  return Array.from(
    new Set(
      norm
        .split(/\s+/)
        .filter((t) => t.length >= 2 && !STOP_WORDS.has(t))
    )
  );
}

function detectPosts(text: string): string[] {
  const found: string[] = [];
  for (const [id, re] of DISTINCT_POST_CONFLICTS) {
    if (re.test(text)) found.push(id);
  }
  return found;
}

function extractLevelNumber(text: string): number | null {
  const m = text.match(/\b(?:level|tier|grade)[\s._-]*(iv|iii|ii|i|[1-4])\b/i);
  if (!m) return null;
  const v = m[1].toLowerCase();
  if (v === "i" || v === "1") return 1;
  if (v === "ii" || v === "2") return 2;
  if (v === "iii" || v === "3") return 3;
  if (v === "iv" || v === "4") return 4;
  return null;
}

export function extractCycleYearFromTextOrSlug(title: string, url: string): number {
  let maxYear = 0;
  const combined = `${title} ${safeDecode(url)}`;
  for (const m of combined.matchAll(FULL_YEAR_RE)) {
    const y = Number.parseInt(m[1], 10);
    if (y > maxYear) maxYear = y;
  }
  let pathname = url;
  try {
    pathname = new URL(url).pathname;
  } catch {
    // keep raw
  }
  const slugMatch = pathname.match(MONTH_SLUG_YEAR_RE);
  if (slugMatch) {
    const yy = Number.parseInt(slugMatch[1], 10);
    const full = 2000 + yy;
    if (full >= 2015 && full <= 2035 && full > maxYear) {
      maxYear = full;
    }
  }
  return maxYear;
}

export function selectMirrorIndexPages(examName: string, boardName?: string): string[] {
  const combined = `${examName || ""} ${boardName || ""}`;
  const urls: string[] = [];
  const seen = new Set<string>();
  const add = (u: string) => {
    if (!seen.has(u) && isVettedNoticePortalHost(u)) {
      seen.add(u);
      urls.push(u);
    }
  };
  for (const hint of BOARD_NOTICE_INDEX_HINTS) {
    if (hint.match.test(combined)) {
      for (const u of hint.urls) add(u);
    }
  }
  add(MIRROR_INDEX_SYLLABUS);
  add(FREEJOBALERT_INDEX_SYLLABUS);
  add(MIRROR_INDEX_LATEST_JOB);
  return urls;
}

export function extractMirrorDetailPageCandidates(
  html: string,
  indexUrl: string,
  examName: string,
  boardName?: string
): MirrorDetailPageCandidate[] {
  const targetTokens = tokenize(examName);
  const boardTokens = tokenize(boardName || "");
  if (targetTokens.length === 0) return [];

  const targetText = `${examName} ${boardName || ""}`;
  const targetPosts = detectPosts(targetText);
  const targetLevel = extractLevelNumber(targetText);

  const byUrl = new Map<string, MirrorDetailPageCandidate>();
  const anchorRe = /<a\b[^>]*href\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>]+))[^>]*>([\s\S]*?)<\/a>/gi;

  for (const match of html.matchAll(anchorRe)) {
    const rawHref = (match[1] || match[2] || match[3] || "").trim();
    if (!rawHref || rawHref.startsWith("#") || rawHref.toLowerCase().startsWith("javascript:")) {
      continue;
    }
    let resolvedUrl: string;
    try {
      const parsed = new URL(rawHref, indexUrl);
      if (parsed.protocol === "http:" && MIRROR_HTML_HOSTS.has(parsed.hostname.toLowerCase())) {
        parsed.protocol = "https:";
      }
      parsed.hash = "";
      resolvedUrl = parsed.toString();
    } catch {
      continue;
    }
    if (!isMirrorHtmlUrl(resolvedUrl)) continue;

    // Skip index/category links themselves
    try {
      const p = new URL(resolvedUrl).pathname.toLowerCase();
      if (
        p === "/" ||
        p === "/syllabus/" ||
        p === "/rpsc/" ||
        p === "/latestjob/" ||
        p === "/admitcard/" ||
        p === "/result/" ||
        p === "/answerkey/" ||
        p.endsWith(".pdf")
      ) {
        continue;
      }
    } catch {
      continue;
    }

    const title = stripTags(match[4] || "");
    const decodedUrl = safeDecode(resolvedUrl);
    const haystack = `${title} ${decodedUrl}`.toLowerCase();

    // Reject Admit Card / Result / Answer Key / Cutoff / Correction / Date Extended pages
    if (SKIP_DETAIL_PAGE_RE.test(title) || SKIP_DETAIL_PAGE_RE.test(decodedUrl)) {
      continue;
    }

    // Reject conflicting post or level
    const candPosts = detectPosts(haystack);
    if (targetPosts.length > 0 && candPosts.length > 0) {
      const hasOverlap = targetPosts.some((p) => candPosts.includes(p));
      if (!hasOverlap) continue;
    }
    const candLevel = extractLevelNumber(haystack);
    if (targetLevel !== null && candLevel !== null && targetLevel !== candLevel) {
      continue;
    }

    const candTokens = tokenize(`${title} ${decodedUrl.replace(/[-_/]/g, " ")}`);
    const candSet = new Set(candTokens);

    let matchedExamTokens = 0;
    for (const tok of targetTokens) {
      if (candSet.has(tok) || haystack.includes(tok)) {
        matchedExamTokens++;
      }
    }
    const minRequired = targetTokens.length <= 2 ? targetTokens.length : Math.max(2, Math.ceil(targetTokens.length * 0.6));
    if (matchedExamTokens < minRequired) {
      continue;
    }

    let matchedBoardTokens = 0;
    for (const tok of boardTokens) {
      if (candSet.has(tok) || haystack.includes(tok)) {
        matchedBoardTokens++;
      }
    }

    const year = extractCycleYearFromTextOrSlug(title, resolvedUrl);
    const syllabusBoost = indexUrl.includes("/syllabus/") || /\bsyllabus\b/i.test(title) ? 15 : 0;
    const score = matchedExamTokens * 25 + matchedBoardTokens * 10 + syllabusBoost;

    const existing = byUrl.get(resolvedUrl);
    if (!existing || year > existing.year || (year === existing.year && score > existing.score)) {
      byUrl.set(resolvedUrl, { url: resolvedUrl, title, indexUrl, year, score });
    }
  }

  return Array.from(byUrl.values()).sort((a, b) => {
    if (b.year !== a.year) return b.year - a.year;
    if (b.score !== a.score) return b.score - a.score;
    return a.url.localeCompare(b.url);
  });
}

function extractContextForAnchor(html: string, anchorStart: number, anchorEnd: number, anchorText: string): string {
  // Prefer enclosing <tr>...</tr> row text (classic SarkariResult table layout)
  const trStart = html.toLowerCase().lastIndexOf("<tr", anchorStart);
  const prevTrClose = html.toLowerCase().lastIndexOf("</tr", anchorStart);
  if (trStart >= 0 && trStart > prevTrClose && anchorStart - trStart < 2000) {
    const trEnd = html.toLowerCase().indexOf("</tr>", anchorEnd);
    if (trEnd > anchorEnd && trEnd - trStart < 2500) {
      return stripTags(html.slice(trStart, trEnd + 5)).slice(0, 400);
    }
  }
  const winStart = Math.max(0, anchorStart - 160);
  const winEnd = Math.min(html.length, anchorEnd + 80);
  return `${anchorText} ${stripTags(html.slice(winStart, winEnd))}`.trim().slice(0, 400);
}

export function extractMirrorPdfCandidates(html: string, pageUrl: string): MirrorPdfLinkCandidate[] {
  const byUrl = new Map<string, MirrorPdfLinkCandidate>();
  const anchorRe = /<a\b[^>]*href\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>]+))[^>]*>([\s\S]*?)<\/a>/gi;

  for (const match of html.matchAll(anchorRe)) {
    const rawHref = (match[1] || match[2] || match[3] || "").trim();
    if (!rawHref || rawHref.startsWith("#") || rawHref.toLowerCase().startsWith("javascript:")) {
      continue;
    }
    let resolvedUrl: string;
    let host: string;
    try {
      const parsed = new URL(rawHref, pageUrl);
      if (parsed.protocol === "http:" && (MIRROR_PDF_HOSTS.has(parsed.hostname.toLowerCase()) || isAllowlistedOfficialUrl(`https://${parsed.hostname}${parsed.pathname}`))) {
        parsed.protocol = "https:";
      }
      parsed.hash = "";
      resolvedUrl = parsed.toString();
      host = parsed.hostname.toLowerCase();
    } catch {
      continue;
    }

    const lowerPath = safeDecode(resolvedUrl.split("?")[0]).toLowerCase();
    if (!lowerPath.endsWith(".pdf")) continue;

    const isDirectOfficial = isAllowlistedOfficialUrl(resolvedUrl);
    const isAllowedMirrorPdf = isMirrorPdfUrl(resolvedUrl);
    if (!isDirectOfficial && !isAllowedMirrorPdf) continue;

    const anchorText = stripTags(match[4] || "");
    const matchStart = match.index ?? 0;
    const matchEnd = matchStart + match[0].length;
    const contextText = extractContextForAnchor(html, matchStart, matchEnd, anchorText);
    const fileName = fileNameFromUrl(resolvedUrl);
    const combinedSignal = `${fileName} ${contextText}`;

    // Skip correction / date extended / admit / result / answer key / press note / cutoff / interview
    if (SKIP_PDF_LINK_RE.test(fileName) || SKIP_PDF_LINK_RE.test(contextText) || SKIP_PDF_LINK_RE.test(safeDecode(resolvedUrl))) {
      continue;
    }
    if (checkPreAiDenyList({ url: resolvedUrl, fileName, linkText: contextText }).denied) {
      continue;
    }

    const isSyllabus = SYLLABUS_SIGNAL_RE.test(combinedSignal);
    const isNotification = NOTIFICATION_SIGNAL_RE.test(combinedSignal);

    // For mirror-hosted PDFs, require Syllabus or Notification signal
    if (!isDirectOfficial && !isSyllabus && !isNotification) {
      continue;
    }

    // Prefer (1) direct allowlisted .gov.in/.nic.in PDFs first, then (2) doc.sarkariresults.org.in
    // Within each tier, prefer Syllabus over Notification.
    let score = isDirectOfficial ? 1000 : 500;
    if (isSyllabus) score += 200;
    else if (isNotification) score += 100;

    const existing = byUrl.get(resolvedUrl);
    if (!existing || score > existing.score) {
      byUrl.set(resolvedUrl, {
        url: resolvedUrl,
        fileName,
        contextText,
        sourceIsMirror: !isDirectOfficial,
        sourceMirrorHost: isDirectOfficial ? "" : host,
        isSyllabus,
        score,
      });
    }
  }

  return Array.from(byUrl.values()).sort((a, b) => {
    if (b.score !== a.score) return b.score - a.score;
    return a.url.localeCompare(b.url);
  });
}

async function readBoundedBytes(response: Response, maxBytes: number): Promise<Uint8Array | null> {
  const contentLengthHeader = response.headers.get("content-length");
  if (contentLengthHeader) {
    const cl = Number.parseInt(contentLengthHeader, 10);
    if (Number.isFinite(cl) && cl > maxBytes) {
      return null;
    }
  }
  const reader = response.body?.getReader();
  if (!reader) {
    const buf = new Uint8Array(await response.arrayBuffer());
    return buf.byteLength <= maxBytes ? buf : null;
  }
  const chunks: Uint8Array[] = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    if (!value) continue;
    total += value.byteLength;
    if (total > maxBytes) {
      try {
        await reader.cancel();
      } catch {
        // ignore
      }
      return null;
    }
    chunks.push(value);
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const ch of chunks) {
    out.set(ch, offset);
    offset += ch.byteLength;
  }
  return out;
}

function hasPdfMagicBytes(bytes: Uint8Array): boolean {
  return (
    bytes.byteLength >= 5 &&
    bytes[0] === 0x25 && // %
    bytes[1] === 0x50 && // P
    bytes[2] === 0x44 && // D
    bytes[3] === 0x46 && // F
    bytes[4] === 0x2d // -
  );
}

async function fetchAllowlistedWithManualRedirects(
  rawUrl: string,
  allowedCheck: (url: string) => boolean,
  maxBytes: number,
  fetchImpl: typeof fetch,
  timeoutMs: number
): Promise<{ finalUrl: string; bytes: Uint8Array } | null> {
  if (!allowedCheck(rawUrl)) return null;
  let currentUrl = rawUrl;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    for (let hop = 0; hop <= MIRROR_MAX_REDIRECT_HOPS; hop++) {
      let referer = "";
      try {
        referer = new URL(currentUrl).origin + "/";
      } catch {
        referer = "";
      }
      const res = await fetchImpl(currentUrl, {
        method: "GET",
        redirect: "manual",
        signal: controller.signal,
        headers: {
          Accept: "application/pdf,text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
          "Accept-Language": "en-IN,en-US;q=0.9,en;q=0.8",
          ...(referer ? { Referer: referer } : {}),
          "User-Agent":
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        },
      });
      if (REDIRECT_STATUSES.has(res.status)) {
        const location = res.headers.get("location");
        if (!location || hop >= MIRROR_MAX_REDIRECT_HOPS) return null;
        let nextUrl: string;
        try {
          nextUrl = new URL(location, currentUrl).toString();
        } catch {
          return null;
        }
        if (!allowedCheck(nextUrl)) return null;
        currentUrl = nextUrl;
        continue;
      }
      if (!res.ok) return null;
      const bytes = await readBoundedBytes(res, maxBytes);
      if (!bytes || bytes.byteLength === 0) return null;
      return { finalUrl: currentUrl, bytes };
    }
    return null;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

export async function discoverSyllabusFromTrustedMirror(params: {
  env: Env;
  examName: string;
  boardName?: string;
  officialYear?: number | null;
  fetchImpl?: typeof fetch;
  nowMs?: number;
  classifier?: OfficialPdfClassifierFn;
  timeoutMs?: number;
}): Promise<MirrorDiscoveryResult> {
  const attemptedUrls: string[] = [];
  const examName = String(params.examName || "").trim();
  const boardName = String(params.boardName || "").trim();
  if (!examName) {
    return { found: false, attemptedUrls };
  }
  const fetchImpl = params.fetchImpl ?? fetch;
  const nowMs = params.nowMs ?? Date.now();
  const timeoutMs = params.timeoutMs ?? MIRROR_FETCH_TIMEOUT_MS;

  const indexPages = selectMirrorIndexPages(examName, boardName);
  const allDetailCandidates = new Map<string, MirrorDetailPageCandidate>();

  for (const indexUrl of indexPages) {
    attemptedUrls.push(indexUrl);
    const fetched = await fetchAllowlistedWithManualRedirects(
      indexUrl,
      isMirrorHtmlUrl,
      MIRROR_MAX_HTML_BYTES,
      fetchImpl,
      timeoutMs
    );
    if (!fetched) continue;
    const html = new TextDecoder("utf-8").decode(fetched.bytes);
    const matches = extractMirrorDetailPageCandidates(html, fetched.finalUrl, examName, boardName);
    for (const m of matches) {
      const prev = allDetailCandidates.get(m.url);
      if (!prev || m.year > prev.year || (m.year === prev.year && m.score > prev.score)) {
        allDetailCandidates.set(m.url, m);
      }
    }
    // Stop scanning further index pages once we have a fresh strong match on the primary index
    if (matches.length > 0 && matches[0].year >= 2025) {
      break;
    }
  }

  const rankedPages = Array.from(allDetailCandidates.values())
    .sort((a, b) => {
      if (b.year !== a.year) return b.year - a.year;
      if (b.score !== a.score) return b.score - a.score;
      return a.url.localeCompare(b.url);
    })
    .slice(0, MIRROR_MAX_DETAIL_PAGES);

  let lastRejectReason = "";
  let pdfsChecked = 0;

  for (const detailPage of rankedPages) {
    if (pdfsChecked >= MIRROR_MAX_CANDIDATE_PDFS) break;
    attemptedUrls.push(detailPage.url);
    const fetchedPage = await fetchAllowlistedWithManualRedirects(
      detailPage.url,
      isMirrorHtmlUrl,
      MIRROR_MAX_HTML_BYTES,
      fetchImpl,
      timeoutMs
    );
    if (!fetchedPage) continue;
    const detailHtml = new TextDecoder("utf-8").decode(fetchedPage.bytes);
    const pdfCandidates = extractMirrorPdfCandidates(detailHtml, fetchedPage.finalUrl);

    for (const cand of pdfCandidates) {
      if (pdfsChecked >= MIRROR_MAX_CANDIDATE_PDFS) break;
      pdfsChecked++;
      attemptedUrls.push(cand.url);

      const allowedPdfCheck = (url: string) => isAllowlistedOfficialUrl(url) || isMirrorPdfUrl(url);
      const fetchedPdf = await fetchAllowlistedWithManualRedirects(
        cand.url,
        allowedPdfCheck,
        MIRROR_MAX_PDF_BYTES,
        fetchImpl,
        timeoutMs
      );
      if (!fetchedPdf) continue;
      if (!hasPdfMagicBytes(fetchedPdf.bytes)) continue;

      const finalIsDirectOfficial = isAllowlistedOfficialUrl(fetchedPdf.finalUrl);
      const finalIsMirror = !finalIsDirectOfficial;
      let finalMirrorHost = "";
      if (finalIsMirror) {
        try {
          finalMirrorHost = new URL(fetchedPdf.finalUrl).hostname.toLowerCase();
        } catch {
          finalMirrorHost = cand.sourceMirrorHost;
        }
      }

      const gateRes = await runOfficialDocGate({
        env: params.env,
        pdfBytes: fetchedPdf.bytes,
        targetExam: {
          examName,
          boardName,
          subject: (params as any).subject,
          paper: (params as any).paper,
          level: (params as any).level,
          post: (params as any).post,
          department: (params as any).department,
          stage: (params as any).stage,
          paperRole: (params as any).paperRole,
          officialYear: params.officialYear ?? (detailPage.year || null),
        },
        sourceUrl: fetchedPdf.finalUrl,
        sourceIsMirror: finalIsMirror,
        sourceMirrorHost: finalMirrorHost,
        fileName: cand.fileName,
        fetchImpl,
        nowMs,
        classifier: params.classifier,
      });

      if (gateRes.decision === "NEEDS_CONFIRM") {
        const sha256 = await sha256Hex(fetchedPdf.bytes);
        return {
          found: true,
          pdfBytes: fetchedPdf.bytes,
          sha256,
          fileName: cand.fileName,
          sourceUrl: fetchedPdf.finalUrl,
          mirrorSourceUrl: detailPage.url,
          sourceMirrorHost: finalMirrorHost || (finalIsMirror ? "doc.sarkariresults.org.in" : "www.sarkariresult.com"),
          sourceIsMirror: finalIsMirror,
          // Tier-2 policy (R6): notice-hosted PDFs are NEVER elevated to verified_official.
          verificationStatus: finalIsMirror ? "admin_uploaded" : undefined,
          officialVerified: false,
          requiresExplicitReview: finalIsMirror,
          gateResult: gateRes,
          attemptedUrls,
        };
      }
      lastRejectReason = gateRes.reason || lastRejectReason;
    }
  }

  return {
    found: false,
    lastRejectReason: lastRejectReason || undefined,
    attemptedUrls,
  };
}

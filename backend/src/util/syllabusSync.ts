// ============================================================================
// Official Syllabus URL Validation, Safe Fetch, Text Normalization & SHA-256 Hash
// ============================================================================

import { extractTextFromPdfBytes } from "./pdfText";

export const MAX_OFFICIAL_SYLLABUS_BYTES = 5 * 1024 * 1024; // 5 MB
export const OFFICIAL_SYLLABUS_TIMEOUT_MS = 10_000; // 10 seconds
export const MAX_STORED_SYLLABUS_CHARS = 10_000;
const MAX_REDIRECTS = 3;

export function normalizeSyllabusForHash(raw: string): string {
  return String(raw || "")
    .replace(/\r\n?/g, "\n")
    .replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g, " ")
    .replace(/[^\S\n]+/g, " ")
    .split("\n")
    .map((line) => line.trim())
    .join("\n")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

export async function sha256Hex(text: string): Promise<string> {
  const bytes = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export async function computeStoredSyllabusHash(
  syllabus: string | undefined,
  syllabusOutline?: string | undefined
): Promise<string> {
  const normSyllabus = normalizeSyllabusForHash(syllabus || "");
  const normOutline = normalizeSyllabusForHash(syllabusOutline || "");
  if (!normSyllabus && !normOutline) {
    return "";
  }
  const canonical =
    normSyllabus && normOutline && normSyllabus !== normOutline
      ? `${normSyllabus}\n\n${normOutline}`
      : normSyllabus || normOutline;
  return sha256Hex(canonical);
}

function isPrivateOrLocalHost(hostname: string): boolean {
  const host = hostname.trim().toLowerCase().replace(/^\[|\]$/g, "");
  if (!host) return true;
  if (
    host === "localhost" ||
    host.endsWith(".localhost") ||
    host.endsWith(".local") ||
    host.endsWith(".internal") ||
    host === "::1" ||
    host === "::" ||
    host.startsWith("fe80:") ||
    host.startsWith("fc") ||
    host.startsWith("fd")
  ) {
    return true;
  }
  const ipv4 = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (ipv4) {
    const a = Number(ipv4[1]);
    const b = Number(ipv4[2]);
    if (
      a === 0 ||
      a === 10 ||
      a === 127 ||
      (a === 169 && b === 254) ||
      (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && b === 168) ||
      (a === 100 && b >= 64 && b <= 127)
    ) {
      return true;
    }
  }
  return false;
}

export function validateOfficialSyllabusUrl(raw: unknown): {
  valid: boolean;
  url: string;
  error?: string;
} {
  if (raw === undefined || raw === null) {
    return { valid: true, url: "" };
  }
  if (typeof raw !== "string") {
    return { valid: false, url: "", error: "officialSyllabusUrl must be a string" };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { valid: true, url: "" };
  }
  if (trimmed.length > 1024) {
    return { valid: false, url: "", error: "officialSyllabusUrl cannot exceed 1024 characters" };
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return { valid: false, url: "", error: "officialSyllabusUrl must be a valid http:// or https:// URL" };
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    return { valid: false, url: "", error: "officialSyllabusUrl must use http:// or https://" };
  }
  if (parsed.username || parsed.password) {
    return { valid: false, url: "", error: "officialSyllabusUrl cannot contain embedded credentials" };
  }
  if (isPrivateOrLocalHost(parsed.hostname)) {
    return { valid: false, url: "", error: "officialSyllabusUrl cannot target private or local network hosts" };
  }
  return { valid: true, url: parsed.toString() };
}

function decodeHtmlEntities(text: string): string {
  return text
    .replace(/&nbsp;/gi, " ")
    .replace(/&amp;/gi, "&")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&#(\d+);/g, (_m, dec) => {
      const code = Number.parseInt(dec, 10);
      return Number.isFinite(code) && code >= 32 && code <= 0x10ffff ? String.fromCodePoint(code) : " ";
    })
    .replace(/&#x([0-9a-f]+);/gi, (_m, hex) => {
      const code = Number.parseInt(hex, 16);
      return Number.isFinite(code) && code >= 32 && code <= 0x10ffff ? String.fromCodePoint(code) : " ";
    });
}

export function stripHtmlToSyllabusText(html: string): string {
  const withoutBlocks = String(html || "")
    .replace(/<!--[\s\S]*?-->/g, " ")
    .replace(/<(script|style|noscript|svg|head)\b[^>]*>[\s\S]*?<\/\1>/gi, " ")
    .replace(/<(?:br|hr)\b[^>]*\/?>/gi, "\n")
    .replace(/<\/(?:p|div|li|tr|h[1-6]|section|article|header|footer|aside|table|ul|ol|blockquote)>/gi, "\n")
    .replace(/<(?:td|th)\b[^>]*>/gi, " ")
    .replace(/<[^>]+>/g, " ");
  return normalizeSyllabusForHash(decodeHtmlEntities(withoutBlocks));
}

function looksLikePdfBytes(bytes: Uint8Array): boolean {
  if (bytes.length < 5) return false;
  const limit = Math.min(bytes.length - 4, 64);
  for (let i = 0; i <= limit; i++) {
    if (
      bytes[i] === 0x25 &&
      bytes[i + 1] === 0x50 &&
      bytes[i + 2] === 0x44 &&
      bytes[i + 3] === 0x46 &&
      bytes[i + 4] === 0x2d
    ) {
      return true;
    }
  }
  return false;
}

export type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

export interface FetchedOfficialSyllabus {
  finalUrl: string;
  contentKind: "pdf" | "html" | "text";
  text: string;
  hash: string;
  fetchedBytes: number;
  fetchedChars: number;
}

async function readBoundedResponseBytes(
  res: Response,
  maxBytes: number
): Promise<Uint8Array> {
  const contentLenRaw = res.headers.get("content-length");
  if (contentLenRaw) {
    const declared = Number(contentLenRaw);
    if (Number.isFinite(declared) && declared > maxBytes) {
      throw new Error(`Official syllabus response exceeds ${Math.round(maxBytes / (1024 * 1024))}MB limit`);
    }
  }
  if (!res.body) {
    const ab = await res.arrayBuffer();
    if (ab.byteLength > maxBytes) {
      throw new Error(`Official syllabus response exceeds ${Math.round(maxBytes / (1024 * 1024))}MB limit`);
    }
    return new Uint8Array(ab);
  }
  const reader = res.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value && value.byteLength > 0) {
        total += value.byteLength;
        if (total > maxBytes) {
          await reader.cancel().catch(() => {});
          throw new Error(`Official syllabus response exceeds ${Math.round(maxBytes / (1024 * 1024))}MB limit`);
        }
        chunks.push(value);
      }
    }
  } finally {
    reader.releaseLock();
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    out.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return out;
}

export async function fetchAndHashOfficialSyllabus(
  rawUrl: string,
  options: {
    fetchImpl?: FetchLike;
    timeoutMs?: number;
    maxBytes?: number;
  } = {}
): Promise<FetchedOfficialSyllabus> {
  const checked = validateOfficialSyllabusUrl(rawUrl);
  if (!checked.valid || !checked.url) {
    throw new Error(checked.error || "Invalid officialSyllabusUrl");
  }

  const fetchImpl = options.fetchImpl || globalThis.fetch;
  if (typeof fetchImpl !== "function") {
    throw new Error("Fetch API is unavailable in this runtime");
  }

  const timeoutMs = Math.max(500, options.timeoutMs ?? OFFICIAL_SYLLABUS_TIMEOUT_MS);
  const maxBytes = Math.max(1024, options.maxBytes ?? MAX_OFFICIAL_SYLLABUS_BYTES);

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);

  try {
    let currentUrl = checked.url;
    let res: Response | null = null;
    for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
      res = await fetchImpl(currentUrl, {
        method: "GET",
        redirect: "manual",
        signal: controller.signal,
        headers: {
          "User-Agent": "EVE-Official-Syllabus-Sync/1.0",
          Accept: "application/pdf,text/html,text/plain;q=0.9,*/*;q=0.5",
        },
      });
      if (res.status >= 300 && res.status < 400) {
        const location = res.headers.get("location");
        if (!location || hop === MAX_REDIRECTS) {
          throw new Error("Official syllabus URL exceeded maximum redirects");
        }
        const resolvedNext = new URL(location, currentUrl).toString();
        const nextCheck = validateOfficialSyllabusUrl(resolvedNext);
        if (!nextCheck.valid || !nextCheck.url) {
          throw new Error(nextCheck.error || "Redirect target is not a valid public URL");
        }
        currentUrl = nextCheck.url;
        continue;
      }
      break;
    }

    if (!res) {
      throw new Error("No response received from official syllabus URL");
    }
    if (!res.ok) {
      const err: any = new Error(`Official syllabus URL returned HTTP ${res.status}`);
      err.httpStatus = res.status;
      throw err;
    }

    const bytes = await readBoundedResponseBytes(res, maxBytes);
    const contentType = String(res.headers.get("content-type") || "").toLowerCase();
    const isPdf =
      contentType.includes("application/pdf") ||
      currentUrl.toLowerCase().split("?")[0].endsWith(".pdf") ||
      looksLikePdfBytes(bytes);

    let contentKind: "pdf" | "html" | "text";
    let normalizedText = "";

    if (isPdf) {
      contentKind = "pdf";
      const pdfResult = await extractTextFromPdfBytes(bytes);
      normalizedText = normalizeSyllabusForHash(pdfResult.text);
    } else {
      const decoded = new TextDecoder("utf-8", { fatal: false, ignoreBOM: false }).decode(bytes);
      const looksHtml =
        contentType.includes("text/html") ||
        contentType.includes("application/xhtml+xml") ||
        /^\s*(?:<!doctype\s+html|<html[\s>])/i.test(decoded);
      if (looksHtml) {
        contentKind = "html";
        normalizedText = stripHtmlToSyllabusText(decoded);
      } else {
        contentKind = "text";
        normalizedText = normalizeSyllabusForHash(decoded);
      }
    }

    const storedText = normalizedText.slice(0, MAX_STORED_SYLLABUS_CHARS).trim();
    if (storedText.length < 20) {
      throw new Error(
        isPdf
          ? "Official syllabus PDF did not yield enough readable text (it may be scanned or image-only)"
          : "Official syllabus URL did not yield enough readable syllabus text"
      );
    }

    const hash = await sha256Hex(storedText);
    return {
      finalUrl: currentUrl,
      contentKind,
      text: storedText,
      hash,
      fetchedBytes: bytes.byteLength,
      fetchedChars: storedText.length,
    };
  } catch (err: any) {
    if (err?.name === "AbortError") {
      throw new Error(`Official syllabus fetch timed out after ${Math.round(timeoutMs / 1000)}s`);
    }
    throw err;
  } finally {
    clearTimeout(timer);
  }
}

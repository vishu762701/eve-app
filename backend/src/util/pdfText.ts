// ============================================================================
// Pure Local PDF Syllabus Text Extractor (Zero External AI Calls)
// ============================================================================

import { AssetStorage } from "../storage";
import { Env, ExamRow } from "../types";
import { getTableColumns } from "./avatarMedia";
import { computeStoredSyllabusHash } from "./syllabusSync";

export interface PdfExtractionResult {
  text: string;
  method: "pdf_text_streams" | "pdf_deflate_streams" | "sparse";
  extractedChars: number;
}

export function extractSyllabusStorageRefFromUrl(rawUrl: string): string {
  const value = String(rawUrl || "").trim();
  if (!value) return "";
  if (value.startsWith("tg:")) return value;
  if (value.startsWith("r2://")) return value.slice("r2://".length).replace(/^\/+/, "");
  if (value.includes("/syllabus")) {
    try {
      const parsed = new URL(value, "https://eve.local");
      const keyParam = parsed.searchParams.get("k");
      if (keyParam && (keyParam.startsWith("tg:") || keyParam.startsWith("syllabi/"))) {
        return keyParam;
      }
    } catch {}
  }
  return "";
}

function unescapePdfLiteral(raw: string): string {
  let out = "";
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (ch !== "\\") {
      out += ch;
      continue;
    }
    i++;
    if (i >= raw.length) break;
    const esc = raw[i];
    if (esc === "n") out += "\n";
    else if (esc === "r") out += "\r";
    else if (esc === "t") out += "\t";
    else if (esc === "b") out += "\b";
    else if (esc === "f") out += "\f";
    else if (esc === "(" || esc === ")" || esc === "\\") out += esc;
    else if (esc >= "0" && esc <= "7") {
      let oct = esc;
      if (i + 1 < raw.length && raw[i + 1] >= "0" && raw[i + 1] <= "7") oct += raw[++i];
      if (i + 1 < raw.length && raw[i + 1] >= "0" && raw[i + 1] <= "7") oct += raw[++i];
      const code = parseInt(oct, 8);
      if (code >= 32 || code === 9 || code === 10) out += String.fromCharCode(code);
    } else if (esc === "\r" || esc === "\n") {
      if (esc === "\r" && raw[i + 1] === "\n") i++;
    } else {
      out += esc;
    }
  }
  if (out.length >= 2 && out.charCodeAt(0) === 0xfe && out.charCodeAt(1) === 0xff) {
    let decoded = "";
    for (let i = 2; i + 1 < out.length; i += 2) {
      const cp = (out.charCodeAt(i) << 8) | out.charCodeAt(i + 1);
      if (cp >= 32 || cp === 9 || cp === 10) decoded += String.fromCharCode(cp);
    }
    return decoded;
  }
  return out;
}

function extractPdfOperatorsText(content: string): string[] {
  const chunks: string[] = [];
  let i = 0;
  while (i < content.length) {
    const ch = content[i];
    if (ch === "(") {
      let depth = 1;
      let j = i + 1;
      while (j < content.length && depth > 0) {
        if (content[j] === "\\") {
          j += 2;
          continue;
        }
        if (content[j] === "(") depth++;
        else if (content[j] === ")") depth--;
        j++;
      }
      const literal = content.slice(i + 1, Math.max(i + 1, j - 1));
      const tail = content.slice(j, j + 16);
      if (/^\s*(?:Tj|'|"|\s*\])/.test(tail) || /^\s*-?\d/.test(tail)) {
        const cleaned = unescapePdfLiteral(literal).trim();
        if (cleaned) chunks.push(cleaned);
      }
      i = j;
    } else {
      i++;
    }
  }
  return chunks;
}

async function tryInflateStream(slice: Uint8Array): Promise<string> {
  if (typeof DecompressionStream !== "function" || slice.length < 4 || slice.length > 1024 * 1024) {
    return "";
  }
  for (const format of ["deflate", "deflate-raw"] as const) {
    try {
      const stream = new Blob([new Uint8Array(slice) as unknown as ArrayBuffer]).stream().pipeThrough(new DecompressionStream(format));
      const reader = stream.getReader();
      const outChunks: Uint8Array[] = [];
      let total = 0;
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (value) {
          total += value.byteLength;
          if (total > 512 * 1024) {
            await reader.cancel().catch(() => {});
            break;
          }
          outChunks.push(value);
        }
      }
      if (outChunks.length === 0) continue;
      const merged = new Uint8Array(total);
      let offset = 0;
      for (const part of outChunks) {
        merged.set(part, offset);
        offset += part.byteLength;
      }
      return new TextDecoder("latin1").decode(merged);
    } catch {
      // Try next format or skip malformed/encrypted stream
    }
  }
  return "";
}

function normalizeExtractedText(raw: string): string {
  return String(raw || "")
    .replace(/\r\n?/g, "\n")
    .replace(/[^\S\n]+/g, " ")
    .replace(/\n{3,}/g, "\n\n")
    .replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g, " ")
    .trim()
    .slice(0, 4000);
}

function isReadableSyllabusText(text: string): boolean {
  if (!text || text.length < 30) return false;
  const alphaWords = text.match(/[A-Za-z\u0900-\u097F]{2,}/g) || [];
  return alphaWords.length >= 5;
}

export interface ExtractedPdfPage {
  pageNumber: number;
  text: string;
  chars: number;
  quality: "readable" | "garbled" | "empty" | "incomplete";
  detectedPaperMarkers: string[];
  detectedSubjects: string[];
  combinedPaperWarning: boolean;
}

export interface PdfPagesExtractionResult {
  pages: ExtractedPdfPage[];
  totalPages: number;
  readablePageCount: number;
  method: PdfExtractionResult["method"];
  qualityStatus: "ok" | "scanned_or_empty" | "garbled_text" | "incomplete";
  qualityReason: string;
}

const KNOWN_PAPER_SUBJECT_PATTERNS: ReadonlyArray<[string, RegExp]> = [
  ["history", /\bhistory\b|इतिहास/i],
  ["geography", /\bgeography\b|भूगोल/i],
  ["polity", /\b(polity|political\s+science|constitution)\b|राजनीति/i],
  ["economics", /\beconomics?\b|अर्थशास्त्र/i],
  ["mathematics", /\b(mathematics|maths)\b|गणित/i],
  ["physics", /\bphysics\b|भौतिक/i],
  ["chemistry", /\bchemistry\b|रसायन/i],
  ["biology", /\bbiology\b|जीव\s*विज्ञान/i],
  ["hindi", /\bhindi\s+(?:literature|sahitya|subject)\b|हिन्दी\s+साहित्य/i],
  ["english", /\benglish\s+literature\b/i],
  ["sociology", /\bsociology\b|समाजशास्त्र/i],
];

function normalizeDevanagariDigitsLocal(raw: string): string {
  return String(raw || "").replace(/[०-९]/g, (ch) => String(ch.charCodeAt(0) - 0x0966));
}

function detectPaperMarkersInText(text: string): string[] {
  const norm = normalizeDevanagariDigitsLocal(text);
  const found = new Set<string>();
  const map: Record<string, string> = { i: "1", ii: "2", iii: "3", iv: "4", v: "5" };
  for (const m of norm.matchAll(/\bpaper[\s._:-]*(iv|iii|ii|i|v|[1-5])\b/gi)) {
    const tok = m[1].toLowerCase();
    found.add(map[tok] || tok);
  }
  for (const m of norm.matchAll(/(?:प्रथम|पहला)\s*(?:प्रश्न[\s_-]*पत्र|पेपर)/gi)) {
    if (m[0]) found.add("1");
  }
  for (const m of norm.matchAll(/(?:द्वितीय|दूसरा)\s*(?:प्रश्न[\s_-]*पत्र|पेपर)/gi)) {
    if (m[0]) found.add("2");
  }
  for (const m of norm.matchAll(/(?:तृतीय|तीसरा)\s*(?:प्रश्न[\s_-]*पत्र|पेपर)/gi)) {
    if (m[0]) found.add("3");
  }
  for (const m of norm.matchAll(/(?:प्रश्न[\s_-]*पत्र|पेपर)[\s._:-]*([1-5])/gi)) {
    found.add(m[1]);
  }
  return Array.from(found).sort();
}

function detectSubjectHeadersInText(text: string): string[] {
  const found: string[] = [];
  // Look for explicit subject/paper header patterns so General Studies topics
  // (e.g. "History of Rajasthan", "Geography of Rajasthan") do not cause false positives.
  const headerSlices: string[] = [];
  for (const m of text.matchAll(/(?:subject|paper\s*(?:iv|iii|ii|i|v|[1-5])|विषय)[\s._:\-–—]+([^\n.;]{2,40})/gi)) {
    if (m[1]) headerSlices.push(m[1]);
  }
  const haystack = headerSlices.join(" \n ");
  if (!haystack) return found;
  for (const [subj, re] of KNOWN_PAPER_SUBJECT_PATTERNS) {
    if (re.test(haystack)) found.push(subj);
  }
  return found;
}

export function classifyTextQuality(text: string): {
  quality: ExtractedPdfPage["quality"];
  reason: string;
} {
  const clean = String(text || "").trim();
  if (!clean || clean.length < 15) {
    return { quality: "empty", reason: "No readable text extracted (empty or scanned image-only page)." };
  }
  const replacementCount = (clean.match(/\uFFFD/g) || []).length;
  const privateUseCount = (clean.match(/[\uE000-\uF8FF]/g) || []).length;
  const weirdControlCount = (clean.match(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g) || []).length;
  const garbledChars = replacementCount + privateUseCount + weirdControlCount;
  if (garbledChars >= 3 && garbledChars / Math.max(1, clean.length) > 0.03) {
    return {
      quality: "garbled",
      reason: "Extracted text contains garbled or broken font glyphs (unreliable Unicode/Devanagari mapping).",
    };
  }
  // Check for mojibake / KrutiDev-style ASCII garbage where punctuation/symbols dominate words
  const tokens = clean.split(/\s+/).filter(Boolean);
  const validWords = clean.match(/[A-Za-z\u0900-\u097F]{2,}/g) || [];
  const symbolHeavyRatio =
    tokens.length > 0
      ? tokens.filter((t) => /[^A-Za-z0-9\u0900-\u097F.,;:()\-\/%+&'"[\]{}—–•·]/.test(t)).length / tokens.length
      : 1;
  if (symbolHeavyRatio > 0.35 || validWords.length < 3) {
    return {
      quality: "garbled",
      reason: "Extracted text appears garbled or lacks sufficient readable language tokens.",
    };
  }
  // Suspiciously short text ending abruptly might be incomplete
  if (clean.length < 30) {
    return { quality: "incomplete", reason: "Extracted page text is too short to verify syllabus completeness." };
  }
  return { quality: "readable", reason: "" };
}

/**
 * Parses a page range string like "Pages 5-12", "Page 3", "1-3, 5", or "पेज ५-८".
 * Returns sorted unique 1-based page numbers capped to 1..500.
 */
export function parsePageRangeSpec(raw: string | undefined | null): number[] {
  const norm = normalizeDevanagariDigitsLocal(String(raw || "").trim())
    .replace(/\b(?:pages?|pg\.?|pp\.?)\b|पेज|पृष्ठ/gi, " ")
    .replace(/[–—]/g, "-")
    .trim();
  if (!norm) return [];
  const out = new Set<number>();
  for (const part of norm.split(/[,;&]+/)) {
    const seg = part.trim();
    if (!seg) continue;
    const rangeMatch = seg.match(/^(\d{1,3})\s*(?:-|to)\s*(\d{1,3})$/i);
    if (rangeMatch) {
      const a = Number(rangeMatch[1]);
      const b = Number(rangeMatch[2]);
      if (Number.isInteger(a) && Number.isInteger(b) && a >= 1 && b >= a && b <= 500) {
        for (let p = a; p <= b && out.size < 200; p++) out.add(p);
      }
      continue;
    }
    const singleMatch = seg.match(/^(\d{1,3})$/);
    if (singleMatch) {
      const p = Number(singleMatch[1]);
      if (Number.isInteger(p) && p >= 1 && p <= 500 && out.size < 200) out.add(p);
    }
  }
  return Array.from(out).sort((a, b) => a - b);
}

function normalizePageText(raw: string): string {
  return String(raw || "")
    .replace(/\r\n?/g, "\n")
    .replace(/[^\S\n]+/g, " ")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

function buildExtractedPage(pageNumber: number, rawText: string): ExtractedPdfPage {
  const text = normalizePageText(rawText).slice(0, 12_000);
  const { quality } = classifyTextQuality(text);
  const detectedPaperMarkers = detectPaperMarkersInText(text);
  const detectedSubjects = detectSubjectHeadersInText(text);
  const combinedPaperWarning = detectedPaperMarkers.length > 1 || detectedSubjects.length > 1;
  return {
    pageNumber,
    text,
    chars: text.length,
    quality,
    detectedPaperMarkers,
    detectedSubjects,
    combinedPaperWarning,
  };
}

/**
 * Extracts per-page text safely from PDF bytes in Cloudflare Worker / Node
 * without external API calls. Supports:
 *   1. Form-feed (`\f`) / explicit `%%PAGE` delimited streams.
 *   2. Per-stream PDF `/FlateDecode` and `BT...ET` object mapping.
 * Never promotes garbled, empty, or scanned PDFs to verified generation text.
 */
export async function extractPagesFromPdfBytes(bytes: Uint8Array): Promise<PdfPagesExtractionResult> {
  if (!bytes || bytes.length === 0) {
    return {
      pages: [],
      totalPages: 0,
      readablePageCount: 0,
      method: "sparse",
      qualityStatus: "scanned_or_empty",
      qualityReason: "PDF file is empty.",
    };
  }

  const latin = new TextDecoder("latin1").decode(bytes);
  const directPageTexts: string[] = [];
  const inflatedPageTexts: string[] = [];

  // Parse uncompressed BT...ET blocks grouped per PDF object or explicit form-feed
  const objMatches = latin.match(/\b\d+\s+\d+\s+obj\b[\s\S]*?\bendobj\b/g) || [];
  let sawMultipleObjPages = false;
  for (const objBlock of objMatches.slice(0, 200)) {
    if (!/\bBT\b[\s\S]*?\bET\b/.test(objBlock)) continue;
    if (/\/FlateDecode\b/.test(objBlock)) continue;
    const btBlocks = objBlock.match(/BT[\s\S]{1,24000}?ET/g) || [];
    const parts: string[] = [];
    for (const block of btBlocks) {
      parts.push(...extractPdfOperatorsText(block));
    }
    const joined = normalizePageText(parts.join("\n"));
    if (joined) {
      if (joined.includes("\f")) {
        for (const piece of joined.split("\f")) {
          if (piece.trim()) directPageTexts.push(piece.trim());
        }
      } else {
        directPageTexts.push(joined);
      }
      if (directPageTexts.length > 1) sawMultipleObjPages = true;
    }
  }
  if (!sawMultipleObjPages && directPageTexts.length === 0) {
    const btMatches = latin.match(/BT[\s\S]{1,24000}?ET/g) || [];
    const parts: string[] = [];
    for (const block of btMatches.slice(0, 200)) {
      parts.push(...extractPdfOperatorsText(block));
    }
    const joined = parts.join("\n");
    if (joined.trim()) {
      for (const piece of joined.split("\f")) {
        if (piece.trim()) directPageTexts.push(piece.trim());
      }
    }
  }

  // Parse FlateDecode streams (up to 64 streams bounded for Worker CPU safety)
  let streamCursor = 0;
  let streamsInspected = 0;
  while (streamsInspected < 64) {
    const streamIdx = latin.indexOf("stream", streamCursor);
    if (streamIdx === -1) break;
    const dictWindow = latin.slice(Math.max(0, streamIdx - 220), streamIdx);
    let dataStart = streamIdx + 6;
    if (latin[dataStart] === "\r" && latin[dataStart + 1] === "\n") dataStart += 2;
    else if (latin[dataStart] === "\n" || latin[dataStart] === "\r") dataStart += 1;

    const endIdx = latin.indexOf("endstream", dataStart);
    if (endIdx === -1) break;
    streamCursor = endIdx + 9;
    streamsInspected++;

    if (!/\/FlateDecode\b/.test(dictWindow) && bytes[dataStart] !== 0x78) {
      continue;
    }
    let dataEnd = endIdx;
    while (dataEnd > dataStart && (latin[dataEnd - 1] === "\n" || latin[dataEnd - 1] === "\r")) {
      dataEnd--;
    }
    if (dataEnd <= dataStart) continue;
    const inflated = await tryInflateStream(bytes.subarray(dataStart, dataEnd));
    if (inflated) {
      const ops = extractPdfOperatorsText(inflated);
      if (ops.length > 0) {
        const pageStr = ops.join("\n");
        for (const piece of pageStr.split("\f")) {
          if (piece.trim()) inflatedPageTexts.push(piece.trim());
        }
      }
    }
  }

  const useInflated =
    inflatedPageTexts.reduce((s, p) => s + p.length, 0) >
    directPageTexts.reduce((s, p) => s + p.length, 0);
  const chosenTexts = useInflated ? inflatedPageTexts : directPageTexts;
  const method: PdfExtractionResult["method"] =
    chosenTexts.length === 0 ? "sparse" : useInflated ? "pdf_deflate_streams" : "pdf_text_streams";

  const pages = chosenTexts.map((txt, idx) => buildExtractedPage(idx + 1, txt));
  const readablePages = pages.filter((p) => p.quality === "readable");
  const garbledPages = pages.filter((p) => p.quality === "garbled");

  if (pages.length === 0 || (readablePages.length === 0 && garbledPages.length === 0)) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: 0,
      method: "sparse",
      qualityStatus: "scanned_or_empty",
      qualityReason: "PDF yielded no readable text (likely scanned/image-only or unsupported font encoding).",
    };
  }
  if (readablePages.length === 0 && garbledPages.length > 0) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: 0,
      method,
      qualityStatus: "garbled_text",
      qualityReason: "PDF text extraction produced garbled glyphs (cannot safely verify syllabus text).",
    };
  }
  if (garbledPages.length > readablePages.length) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: readablePages.length,
      method,
      qualityStatus: "incomplete",
      qualityReason: "Majority of PDF pages failed readable text extraction.",
    };
  }
  return {
    pages,
    totalPages: pages.length,
    readablePageCount: readablePages.length,
    method,
    qualityStatus: "ok",
    qualityReason: "",
  };
}

/**
 * Isolates ONLY the requested paper's verified page range from extracted pages.
 * Refuses to silently leak another paper's text if page boundaries are missing,
 * out-of-range, or contain combined multi-paper/multi-subject headers without isolation.
 */
export function isolatePaperPages(
  extraction: PdfPagesExtractionResult,
  options: {
    pageRange?: string;
    targetPaperKey?: string;
    targetSubjectKey?: string;
    isSharedDocument?: boolean;
  }
): {
  ok: boolean;
  status: "ready" | "review_required" | "extraction_unavailable";
  reason: string;
  selectedPages: ExtractedPdfPage[];
  combinedText: string;
} {
  if (extraction.qualityStatus === "scanned_or_empty") {
    return {
      ok: false,
      status: "extraction_unavailable",
      reason: extraction.qualityReason || "PDF is scanned or empty.",
      selectedPages: [],
      combinedText: "",
    };
  }
  if (extraction.qualityStatus === "garbled_text" || extraction.qualityStatus === "incomplete") {
    return {
      ok: false,
      status: "review_required",
      reason: extraction.qualityReason || "PDF extraction quality is insufficient for automated generation.",
      selectedPages: [],
      combinedText: "",
    };
  }

  const requestedPageNums = parsePageRangeSpec(options.pageRange);
  let selected: ExtractedPdfPage[];
  if (requestedPageNums.length > 0) {
    const byNum = new Map<number, ExtractedPdfPage>();
    for (const p of extraction.pages) byNum.set(p.pageNumber, p);
    const missing = requestedPageNums.filter((n) => !byNum.has(n));
    if (missing.length > 0) {
      return {
        ok: false,
        status: "review_required",
        reason: `Requested syllabus page(s) ${missing.join(", ")} could not be isolated from the PDF (${extraction.totalPages} extracted page(s)).`,
        selectedPages: [],
        combinedText: "",
      };
    }
    selected = requestedPageNums.map((n) => byNum.get(n)!);
  } else {
    // No explicit page range — refuse entire combined PDF if multiple papers/subjects exist!
    const allPaperMarkers = new Set<string>();
    const allSubjects = new Set<string>();
    for (const p of extraction.pages) {
      for (const m of p.detectedPaperMarkers) allPaperMarkers.add(m);
      for (const s of p.detectedSubjects) allSubjects.add(s);
    }
    if (
      options.isSharedDocument ||
      (options.targetPaperKey && allPaperMarkers.size > 1) ||
      (options.targetSubjectKey && allSubjects.size > 1)
    ) {
      return {
        ok: false,
        status: "review_required",
        reason: "Shared/combined syllabus PDF requires an exact verified page range before paper-isolated generation.",
        selectedPages: [],
        combinedText: "",
      };
    }
    selected = extraction.pages;
  }

  // Quality gate on selected pages ONLY
  const badPages = selected.filter((p) => p.quality === "garbled" || p.quality === "empty");
  if (badPages.length > 0) {
    return {
      ok: false,
      status: "review_required",
      reason: `Selected syllabus page(s) ${badPages.map((p) => p.pageNumber).join(", ")} are unreadable or garbled.`,
      selectedPages: [],
      combinedText: "",
    };
  }

  // Negative cross-paper & cross-subject isolation check on selected pages!
  const rawTargetPaper = String(options.targetPaperKey || "").trim().toLowerCase();
  const targetPaper = rawTargetPaper
    ? (detectPaperMarkersInText(rawTargetPaper)[0] || rawTargetPaper.replace(/^(?:paper|पेपर|प्रश्न[\s_-]*पत्र)[\s._-]*/i, "").trim())
    : "";
  const targetSubject = String(options.targetSubjectKey || "").trim().toLowerCase();
  for (const page of selected) {
    if (page.combinedPaperWarning) {
      return {
        ok: false,
        status: "review_required",
        reason: `Page ${page.pageNumber} combines multiple paper/subject sections (${[
          ...page.detectedPaperMarkers.map((m) => `Paper ${m}`),
          ...page.detectedSubjects,
        ].join(", ")}); manual section boundary review required.`,
        selectedPages: [],
        combinedText: "",
      };
    }
    if (
      targetPaper &&
      page.detectedPaperMarkers.length === 1 &&
      page.detectedPaperMarkers[0] !== targetPaper
    ) {
      return {
        ok: false,
        status: "review_required",
        reason: `Page ${page.pageNumber} contains Paper ${page.detectedPaperMarkers[0]} content, not target Paper ${targetPaper}.`,
        selectedPages: [],
        combinedText: "",
      };
    }
    if (
      targetSubject &&
      page.detectedSubjects.length === 1 &&
      page.detectedSubjects[0] !== targetSubject
    ) {
      return {
        ok: false,
        status: "review_required",
        reason: `Page ${page.pageNumber} contains ${page.detectedSubjects[0]} content, not target subject '${targetSubject}'.`,
        selectedPages: [],
        combinedText: "",
      };
    }
  }

  const combinedText = selected
    .map((p) => p.text)
    .filter(Boolean)
    .join("\n\n")
    .trim();
  if (combinedText.length < 30) {
    return {
      ok: false,
      status: "extraction_unavailable",
      reason: "Isolated page range did not yield enough readable syllabus text.",
      selectedPages: [],
      combinedText: "",
    };
  }
  return {
    ok: true,
    status: "ready",
    reason: "",
    selectedPages: selected,
    combinedText,
  };
}

/**
 * Extracts readable text safely from PDF bytes in Cloudflare Worker / Node
 * without external API calls.
 */
export async function extractTextFromPdfBytes(bytes: Uint8Array): Promise<PdfExtractionResult> {
  if (!bytes || bytes.length === 0) {
    return { text: "", method: "sparse", extractedChars: 0 };
  }

  const latin = new TextDecoder("latin1").decode(bytes);
  const directParts: string[] = [];
  const inflatedParts: string[] = [];

  const btMatches = latin.match(/BT[\s\S]{1,12000}?ET/g) || [];
  for (const block of btMatches.slice(0, 200)) {
    directParts.push(...extractPdfOperatorsText(block));
  }
  if (directParts.length === 0) {
    directParts.push(...extractPdfOperatorsText(latin.slice(0, 512 * 1024)).slice(0, 400));
  }

  let streamCursor = 0;
  let streamsInspected = 0;
  while (streamsInspected < 24) {
    const streamIdx = latin.indexOf("stream", streamCursor);
    if (streamIdx === -1) break;
    const dictWindow = latin.slice(Math.max(0, streamIdx - 220), streamIdx);
    let dataStart = streamIdx + 6;
    if (latin[dataStart] === "\r" && latin[dataStart + 1] === "\n") dataStart += 2;
    else if (latin[dataStart] === "\n" || latin[dataStart] === "\r") dataStart += 1;

    const endIdx = latin.indexOf("endstream", dataStart);
    if (endIdx === -1) break;
    streamCursor = endIdx + 9;
    streamsInspected++;

    if (!/\/FlateDecode\b/.test(dictWindow) && bytes[dataStart] !== 0x78) {
      continue;
    }
    let dataEnd = endIdx;
    while (dataEnd > dataStart && (latin[dataEnd - 1] === "\n" || latin[dataEnd - 1] === "\r")) {
      dataEnd--;
    }
    if (dataEnd <= dataStart) continue;
    const inflated = await tryInflateStream(bytes.subarray(dataStart, dataEnd));
    if (inflated) {
      const ops = extractPdfOperatorsText(inflated);
      if (ops.length > 0) {
        inflatedParts.push(...ops);
      }
    }
  }

  const combinedDirect = normalizeExtractedText(directParts.join(" "));
  const combinedInflated = normalizeExtractedText(inflatedParts.join(" "));
  const bestText =
    combinedInflated.length > combinedDirect.length
      ? combinedInflated
      : combinedDirect;

  if (isReadableSyllabusText(bestText)) {
    return {
      text: bestText,
      method: combinedInflated.length > combinedDirect.length ? "pdf_deflate_streams" : "pdf_text_streams",
      extractedChars: bestText.length,
    };
  }

  return { text: "", method: "sparse", extractedChars: 0 };
}

/**
 * Extracts syllabus outline locally from a stored PDF attachment in AssetStorage.
 * Scanned/image-only PDFs return `method: "sparse"` without external AI calls.
 */
export async function ingestStoredSyllabusPdfLocally(
  env: Env,
  exam: ExamRow
): Promise<{
  syllabusOutline: string;
  syllabusHash: string;
  extractedChars: number;
  method: PdfExtractionResult["method"] | "no_pdf" | "storage_unavailable";
  updated: boolean;
  message: string;
}> {
  const storageRef = extractSyllabusStorageRefFromUrl(String(exam.syllabus_url || ""));
  if (!storageRef) {
    return {
      syllabusOutline: String(exam.syllabus_outline || ""),
      syllabusHash: String(exam.syllabus_hash || ""),
      extractedChars: 0,
      method: "no_pdf",
      updated: false,
      message: "No syllabus PDF attached to this exam.",
    };
  }

  const obj = await new AssetStorage(env).getObjectBytes(storageRef).catch(() => null);
  if (!obj || !obj.body || obj.body.byteLength === 0) {
    return {
      syllabusOutline: String(exam.syllabus_outline || ""),
      syllabusHash: String(exam.syllabus_hash || ""),
      extractedChars: 0,
      method: "storage_unavailable",
      updated: false,
      message: "Stored syllabus PDF bytes could not be read.",
    };
  }

  const result = await extractTextFromPdfBytes(obj.body);
  if (result.extractedChars >= 40) {
    const examCols = await getTableColumns(env.DB, "exams");
    const syllabusHash = await computeStoredSyllabusHash(String(exam.syllabus || ""), result.text);
    if (examCols.has("syllabus_hash")) {
      await env.DB.prepare("UPDATE exams SET syllabus_outline = ?, syllabus_hash = ? WHERE id = ?")
        .bind(result.text, syllabusHash, exam.id)
        .run();
    } else {
      await env.DB.prepare("UPDATE exams SET syllabus_outline = ? WHERE id = ?")
        .bind(result.text, exam.id)
        .run();
    }
    return {
      syllabusOutline: result.text,
      syllabusHash,
      extractedChars: result.extractedChars,
      method: result.method,
      updated: true,
      message: `Extracted ${result.extractedChars} characters from syllabus PDF.`,
    };
  }

  return {
    syllabusOutline: String(exam.syllabus_outline || ""),
    syllabusHash: String(exam.syllabus_hash || ""),
    extractedChars: result.extractedChars,
    method: "sparse",
    updated: false,
    message: "PDF appears scanned or image-only; edit Syllabus Outline manually.",
  };
}

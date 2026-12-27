// ============================================================================
// Pure Local PDF Syllabus Text Extractor (Zero External AI Calls)
// ============================================================================

import { AssetStorage } from "../storage";
import { Env, ExamRow } from "../types";
import { getTableColumns } from "./avatarMedia";
import { computeStoredSyllabusHash } from "./syllabusSync";

export interface PdfExtractionResult {
  text: string;
  method: "pdf_page_tree" | "pdf_text_streams" | "pdf_deflate_streams" | "sparse";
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

function decodeHexPdfString(hexRaw: string): string {
  const clean = hexRaw.replace(/\s+/g, "");
  if (!clean) return "";
  const padded = clean.length % 2 === 1 ? clean + "0" : clean;
  const outBytes: number[] = [];
  for (let i = 0; i < padded.length; i += 2) {
    const val = parseInt(padded.slice(i, i + 2), 16);
    if (!Number.isFinite(val)) return "";
    outBytes.push(val);
  }
  if (outBytes.length >= 2 && outBytes[0] === 0xfe && outBytes[1] === 0xff) {
    let decoded = "";
    for (let i = 2; i + 1 < outBytes.length; i += 2) {
      const cp = (outBytes[i] << 8) | outBytes[i + 1];
      if (cp >= 32 || cp === 9 || cp === 10) decoded += String.fromCharCode(cp);
    }
    return decoded;
  }
  if (outBytes.length >= 3 && outBytes[0] === 0xef && outBytes[1] === 0xbb && outBytes[2] === 0xbf) {
    try {
      return new TextDecoder("utf-8").decode(new Uint8Array(outBytes.slice(3)));
    } catch {
      return "";
    }
  }
  let out = "";
  for (const b of outBytes) {
    if (b >= 32 || b === 9 || b === 10) out += String.fromCharCode(b);
  }
  return out;
}

function extractPdfOperatorsText(content: string): string[] {
  const chunks: string[] = [];
  let i = 0;
  let lineBuf = "";
  let inArray = false;
  let arrayParts: string[] = [];
  const flushLine = () => {
    const trimmed = lineBuf.trim();
    if (trimmed) chunks.push(trimmed);
    lineBuf = "";
  };
  while (i < content.length) {
    const ch = content[i];
    if (ch === "%") {
      while (i < content.length && content[i] !== "\n" && content[i] !== "\r") i++;
      continue;
    }
    if (ch === "[") {
      inArray = true;
      arrayParts = [];
      i++;
      continue;
    }
    if (ch === "]" && inArray) {
      const tail = content.slice(i + 1, i + 16);
      if (/^\s*TJ\b/.test(tail)) {
        const joined = arrayParts.join("");
        if (joined.trim()) {
          lineBuf += joined;
          flushLine();
        }
      }
      inArray = false;
      arrayParts = [];
      i++;
      continue;
    }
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
      const cleaned = unescapePdfLiteral(literal);
      if (inArray) {
        if (cleaned) arrayParts.push(cleaned);
      } else {
        const tail = content.slice(j, j + 16);
        if (/^\s*(?:Tj|'|"|\s*\])/.test(tail) || /^\s*-?\d/.test(tail)) {
          if (cleaned.trim()) chunks.push(cleaned.trim());
        }
      }
      i = j;
      continue;
    }
    if (ch === "<" && content[i + 1] !== "<") {
      const closeIdx = content.indexOf(">", i + 1);
      if (closeIdx !== -1) {
        const decoded = decodeHexPdfString(content.slice(i + 1, closeIdx));
        if (inArray) {
          if (decoded) arrayParts.push(decoded);
        } else {
          const tail = content.slice(closeIdx + 1, closeIdx + 16);
          if (/^\s*(?:Tj|'|"|\s*\])/.test(tail)) {
            if (decoded.trim()) chunks.push(decoded.trim());
          }
        }
        i = closeIdx + 1;
        continue;
      }
    }
    i++;
  }
  flushLine();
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
  unsupportedReason?: string;
}

export interface PdfPagesExtractionResult {
  pages: ExtractedPdfPage[];
  totalPages: number;
  readablePageCount: number;
  method: PdfExtractionResult["method"];
  qualityStatus: "ok" | "scanned_or_empty" | "garbled_text" | "incomplete" | "extraction_unavailable";
  qualityReason: string;
  pageAssociationVerified: boolean;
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

const LEGACY_DEVANAGARI_HINT_RE = /\b(jktLFkku|iqfyl|ijkØe|;kstuk|ikB~;Øe|ijh\{kk|fu;qfDr|foKfIr|iz'u[\s-]*i=|vad|le;|Hkkx|vH;FkhZ|fyf\[kr)\b/;

export function hasLegacyDevanagariMojibake(text: string): boolean {
  const s = String(text || "");
  if (s.length < 20) return false;
  const matches = s.match(new RegExp(LEGACY_DEVANAGARI_HINT_RE.source, "g"));
  return Boolean(matches && matches.length >= 2);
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
  if (hasLegacyDevanagariMojibake(clean)) {
    return {
      quality: "garbled",
      reason: "Legacy Devanagari font encoding detected (e.g. KrutiDev/DevLys); manual or vision-assisted review required.",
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
interface ParsedPdfObject {
  objNum: number;
  genNum: number;
  dict: string;
  hasStream: boolean;
  streamBytes: Uint8Array | null;
}

const UNSUPPORTED_TEXT_FILTERS = [
  "LZWDecode",
  "ASCII85Decode",
  "ASCIIHexDecode",
  "RunLengthDecode",
  "Crypt",
  "JBIG2Decode",
  "CCITTFaxDecode",
];

function extractPdfDictSlice(body: string): { dict: string; streamKeywordRel: number } {
  const streamIdx = body.indexOf("stream");
  const headerPart = streamIdx >= 0 ? body.slice(0, streamIdx) : body;
  const open = headerPart.indexOf("<<");
  if (open < 0) return { dict: headerPart.trim(), streamKeywordRel: streamIdx };
  let depth = 0;
  let end = -1;
  for (let i = open; i < headerPart.length - 1; i++) {
    const ch = headerPart[i];
    if (ch === "(") {
      let pDepth = 1;
      i++;
      while (i < headerPart.length && pDepth > 0) {
        if (headerPart[i] === "\\") i += 2;
        else if (headerPart[i] === "(") { pDepth++; i++; }
        else if (headerPart[i] === ")") { pDepth--; i++; }
        else i++;
      }
      i--;
      continue;
    }
    if (headerPart[i] === "<" && headerPart[i + 1] === "<") {
      depth++;
      i++;
    } else if (headerPart[i] === ">" && headerPart[i + 1] === ">") {
      depth--;
      i++;
      if (depth === 0) {
        end = i + 1;
        break;
      }
    }
  }
  return {
    dict: end > open ? headerPart.slice(open, end) : headerPart.slice(open),
    streamKeywordRel: streamIdx,
  };
}

function parsePdfIndirectObjects(bytes: Uint8Array, latin: string): {
  objects: Map<number, ParsedPdfObject>;
  rootRef: number | null;
  hasEncrypt: boolean;
  hasObjStm: boolean;
  hasXRefStream: boolean;
} {
  const objects = new Map<number, ParsedPdfObject>();
  const objHeaderRe = /(?:^|[\r\n\s])(\d+)\s+(\d+)\s+obj(?:\s|<<|\[|\(|\/|%)/g;
  let hasEncrypt = false;
  let hasObjStm = false;
  let hasXRefStream = false;

  let m: RegExpExecArray | null;
  let guard = 0;
  while ((m = objHeaderRe.exec(latin)) !== null && guard < 2000) {
    guard++;
    const objNum = Number(m[1]);
    const genNum = Number(m[2]);
    const matchStr = m[0];
    const objWordIdx = matchStr.indexOf("obj");
    const bodyStart = m.index + objWordIdx + 3;
    const endObjIdx = latin.indexOf("endobj", bodyStart);
    if (endObjIdx === -1) break;

    // Peek dictionary ONLY within this object (bounded by endObjIdx) before scanning binary stream
    const prelimWindow = latin.slice(bodyStart, Math.min(endObjIdx, bodyStart + 4096));
    const streamRel = prelimWindow.search(/[\r\n\s>]stream(?:\r\n|\n|\r)/);
    let dict = "";
    let hasStream = false;
    let streamBytes: Uint8Array | null = null;
    let nextCursor = endObjIdx + 6;

    if (streamRel >= 0) {
      const kwIdx = prelimWindow.indexOf("stream", streamRel);
      const dictEnd = bodyStart + kwIdx;
      const dictText = latin.slice(bodyStart, dictEnd);
      dict = extractPdfDictSlice(dictText).dict;
      let dataStart = dictEnd + 6;
      if (latin[dataStart] === "\r" && latin[dataStart + 1] === "\n") dataStart += 2;
      else if (latin[dataStart] === "\n" || latin[dataStart] === "\r") dataStart += 1;

      const lenMatch = dict.match(/\/Length\s+(\d+)\b(?!\s+\d+\s+R)/);
      let dataEnd = -1;
      if (lenMatch) {
        const declared = Number(lenMatch[1]);
        if (Number.isInteger(declared) && declared >= 0 && dataStart + declared <= bytes.length) {
          const after = latin.slice(dataStart + declared, Math.min(latin.length, dataStart + declared + 32));
          if (/^\s*endstream\b/.test(after)) {
            dataEnd = dataStart + declared;
          }
        }
      }
      if (dataEnd < 0) {
        dataEnd = latin.indexOf("endstream", dataStart);
        if (dataEnd > dataStart) {
          while (dataEnd > dataStart && (latin[dataEnd - 1] === "\n" || latin[dataEnd - 1] === "\r")) {
            dataEnd--;
          }
        }
      }
      if (dataEnd >= dataStart) {
        hasStream = true;
        streamBytes = bytes.subarray(dataStart, dataEnd);
        const afterStream = latin.indexOf("endstream", dataEnd);
        if (afterStream >= 0) {
          const realEndObj = latin.indexOf("endobj", afterStream + 9);
          if (realEndObj >= 0) nextCursor = realEndObj + 6;
        }
      }
    } else {
      const body = latin.slice(bodyStart, endObjIdx);
      dict = extractPdfDictSlice(body).dict;
    }

    if (/\/Type\s*\/ObjStm\b/.test(dict)) hasObjStm = true;
    if (/\/Type\s*\/XRef\b/.test(dict)) hasXRefStream = true;

    // Later object definition wins (handles incremental PDF updates)
    objects.set(objNum, { objNum, genNum, dict, hasStream, streamBytes });
    objHeaderRe.lastIndex = nextCursor;
  }

  let rootRef: number | null = null;
  const trailerRe = /\btrailer\s*<<([\s\S]*?)>>/g;
  let tm: RegExpExecArray | null;
  while ((tm = trailerRe.exec(latin)) !== null) {
    const tDict = tm[1] || "";
    if (/\/Encrypt\b/.test(tDict)) hasEncrypt = true;
    const rm = tDict.match(/\/Root\s+(\d+)\s+\d+\s+R\b/);
    if (rm) rootRef = Number(rm[1]);
  }
  if (/\/Encrypt\s+\d+\s+\d+\s+R\b/.test(latin)) hasEncrypt = true;

  // Fallback for valid PDFs whose trailer dict had nested dicts or missing trailer keyword:
  // ONLY accept when there is a UNIQUE /Type /Catalog object.
  if (rootRef === null) {
    const catalogs: number[] = [];
    for (const [id, obj] of objects.entries()) {
      if (/\/Type\s*\/Catalog\b/.test(obj.dict)) catalogs.push(id);
    }
    if (catalogs.length === 1) rootRef = catalogs[0];
  }

  return { objects, rootRef, hasEncrypt, hasObjStm, hasXRefStream };
}

function getDictEntryRefOrInline(dict: string, key: string, objects: Map<number, ParsedPdfObject>): string {
  const re = new RegExp(`/${key}\\s+(?:(\\d+)\\s+\\d+\\s+R|(\\[[\\s\\S]*?\\])|(<<[\\s\\S]*?>>))`);
  const m = dict.match(re);
  if (!m) return "";
  if (m[1]) {
    const target = objects.get(Number(m[1]));
    return target ? target.dict : "";
  }
  return m[2] || m[3] || "";
}

function getDictValueRef(dict: string, key: string): number | null {
  const m = dict.match(new RegExp(`/${key}\\s+(\\d+)\\s+\\d+\\s+R\\b`));
  return m ? Number(m[1]) : null;
}

function parseRefList(raw: string): number[] {
  const refs: number[] = [];
  for (const m of raw.matchAll(/(\d+)\s+\d+\s+R\b/g)) {
    refs.push(Number(m[1]));
  }
  return refs;
}

function getStreamFilters(dict: string): string[] {
  const arrMatch = dict.match(/\/Filter\s*\[([^\]]*)\]/);
  if (arrMatch) {
    return Array.from(arrMatch[1].matchAll(/\/([A-Za-z0-9]+)/g)).map((m) => m[1]);
  }
  const single = dict.match(/\/Filter\s*\/([A-Za-z0-9]+)/);
  return single ? [single[1]] : [];
}

function extractXObjectMap(resourcesDict: string, objects: Map<number, ParsedPdfObject>): Map<string, number> {
  const map = new Map<string, number>();
  if (!resourcesDict) return map;
  const xObjBlock = getDictEntryRefOrInline(resourcesDict, "XObject", objects);
  if (!xObjBlock) return map;
  for (const m of xObjBlock.matchAll(/\/([A-Za-z0-9._-]+)\s+(\d+)\s+\d+\s+R\b/g)) {
    map.set(m[1], Number(m[2]));
  }
  return map;
}

async function decodeContentStreamObj(
  obj: ParsedPdfObject | undefined
): Promise<{ ok: true; text: string } | { ok: false; reason: string }> {
  if (!obj || !obj.hasStream || !obj.streamBytes) {
    return { ok: false, reason: "Referenced PDF content stream is missing or unreadable." };
  }
  const filters = getStreamFilters(obj.dict);
  for (const f of filters) {
    if (UNSUPPORTED_TEXT_FILTERS.includes(f)) {
      return { ok: false, reason: `Unsupported PDF stream filter /${f} prevents verified page extraction.` };
    }
    if (f !== "FlateDecode") {
      return { ok: false, reason: `Unsupported PDF stream filter /${f} prevents verified page extraction.` };
    }
  }
  if (filters.length === 0) {
    return { ok: true, text: new TextDecoder("latin1").decode(obj.streamBytes) };
  }
  if (filters.length > 1) {
    return { ok: false, reason: "Chained PDF stream filters are unsupported for verified page extraction." };
  }
  const inflated = await tryInflateStream(obj.streamBytes);
  if (!inflated) {
    return { ok: false, reason: "Compressed PDF content stream failed decompression." };
  }
  return { ok: true, text: inflated };
}

async function extractTextFromStreamWithXObjects(
  streamText: string,
  resourcesDict: string,
  objects: Map<number, ParsedPdfObject>,
  visitedForms: Set<number>,
  depth: number
): Promise<{ textParts: string[]; unsupportedReason: string }> {
  const textParts = extractPdfOperatorsText(streamText);
  let unsupportedReason = "";
  if (depth > 4) {
    return { textParts, unsupportedReason: "Nested Form XObject depth exceeded." };
  }
  const xObjects = extractXObjectMap(resourcesDict, objects);
  for (const m of streamText.matchAll(/\/([A-Za-z0-9._-]+)\s+Do\b/g)) {
    const name = m[1];
    const refId = xObjects.get(name);
    if (refId === undefined) continue;
    const xObj = objects.get(refId);
    if (!xObj) {
      unsupportedReason = `Referenced XObject /${name} is missing.`;
      continue;
    }
    if (/\/Subtype\s*\/Image\b/.test(xObj.dict)) {
      // Image XObject (scanned graphic) contains no extractable text; preserve physical page.
      continue;
    }
    if (/\/Subtype\s*\/Form\b/.test(xObj.dict)) {
      if (visitedForms.has(refId)) continue;
      visitedForms.add(refId);
      const decoded = await decodeContentStreamObj(xObj);
      if (!decoded.ok) {
        unsupportedReason = decoded.reason;
        continue;
      }
      const formRes = getDictEntryRefOrInline(xObj.dict, "Resources", objects) || resourcesDict;
      const nested = await extractTextFromStreamWithXObjects(
        decoded.text,
        formRes,
        objects,
        visitedForms,
        depth + 1
      );
      if (nested.textParts.length > 0) textParts.push(...nested.textParts);
      if (nested.unsupportedReason && !unsupportedReason) {
        unsupportedReason = nested.unsupportedReason;
      }
    }
  }
  return { textParts, unsupportedReason };
}

function collectPhysicalPagesFromTree(
  objects: Map<number, ParsedPdfObject>,
  rootRef: number
): { ok: true; pages: Array<{ obj: ParsedPdfObject; inheritedResources: string }> } | { ok: false; reason: string } {
  const catalog = objects.get(rootRef);
  if (!catalog) {
    return { ok: false, reason: "PDF /Catalog root object is missing." };
  }
  const pagesRootRef = getDictValueRef(catalog.dict, "Pages");
  if (pagesRootRef === null) {
    return { ok: false, reason: "PDF /Catalog does not reference a /Pages tree." };
  }

  const ordered: Array<{ obj: ParsedPdfObject; inheritedResources: string }> = [];
  const visitedNodes = new Set<number>();

  const walk = (nodeRef: number, parentResources: string): string => {
    if (visitedNodes.has(nodeRef)) {
      return "Cycle detected in PDF /Pages tree.";
    }
    visitedNodes.add(nodeRef);
    if (ordered.length >= 500) {
      return "PDF exceeds maximum supported page count (500) for verified isolation.";
    }
    const node = objects.get(nodeRef);
    if (!node) {
      return `PDF page tree node ${nodeRef} is missing; physical page numbering cannot be verified.`;
    }
    const ownResources = getDictEntryRefOrInline(node.dict, "Resources", objects);
    const effectiveResources = ownResources || parentResources;

    const kidsInline = node.dict.match(/\/Kids\s*\[([\s\S]*?)\]/);
    const kidsRef = getDictValueRef(node.dict, "Kids");
    const isPagesNode = /\/Type\s*\/Pages\b/.test(node.dict) || Boolean(kidsInline) || kidsRef !== null;
    if (isPagesNode) {
      let kidsRaw = kidsInline ? kidsInline[1] : "";
      if (!kidsRaw && kidsRef !== null) {
        const kidsObj = objects.get(kidsRef);
        const km = kidsObj?.dict.match(/\[([\s\S]*?)\]/);
        if (km) kidsRaw = km[1];
      }
      const kidRefs = parseRefList(kidsRaw);
      if (kidRefs.length === 0 && /\/Count\s+[1-9]/.test(node.dict)) {
        return "PDF /Pages node declares non-zero /Count but /Kids references could not be read.";
      }
      for (const kidRef of kidRefs) {
        const err = walk(kidRef, effectiveResources);
        if (err) return err;
      }
      return "";
    }

    if (/\/Type\s*\/Page\b/.test(node.dict) || !isPagesNode) {
      ordered.push({ obj: node, inheritedResources: effectiveResources });
      return "";
    }
    return "";
  };

  const err = walk(pagesRootRef, "");
  if (err) return { ok: false, reason: err };
  if (ordered.length === 0) {
    return { ok: false, reason: "PDF /Pages tree yielded zero physical pages." };
  }
  return { ok: true, pages: ordered };
}

/**
 * R4: Real physical PDF page-tree extractor for Cloudflare Worker / Node.
 * - Traverses /Catalog -> /Pages -> /Kids strictly in physical reading order.
 * - Never relies on indirect object numbering or stream ordering as physical page order.
 * - Supports multiple content streams per page, mixed FlateDecode/uncompressed streams,
 *   blank/scanned physical pages, shared Form XObjects, and UTF-16BE Hindi/English text.
 * - Fails honestly (pageAssociationVerified=false) when PDF structure is encrypted,
 *   uses unsupported object/xref streams, or lacks a verifiable page tree.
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
      pageAssociationVerified: false,
    };
  }

  const latin = new TextDecoder("latin1").decode(bytes);
  const parsed = parsePdfIndirectObjects(bytes, latin);

  if (parsed.hasEncrypt) {
    return {
      pages: [],
      totalPages: 0,
      readablePageCount: 0,
      method: "sparse",
      qualityStatus: "extraction_unavailable",
      qualityReason: "Encrypted PDF cannot be verified for physical page isolation.",
      pageAssociationVerified: false,
    };
  }

  if (parsed.rootRef === null) {
    const why = parsed.hasObjStm || parsed.hasXRefStream
      ? "PDF uses compressed object/xref streams (/ObjStm or /XRef) unsupported by the lightweight Worker extractor."
      : "PDF lacks a verifiable /Catalog -> /Pages -> /Kids page tree; refusing to infer page numbers from stream order.";
    return {
      pages: [],
      totalPages: 0,
      readablePageCount: 0,
      method: "sparse",
      qualityStatus: "extraction_unavailable",
      qualityReason: why,
      pageAssociationVerified: false,
    };
  }

  const tree = collectPhysicalPagesFromTree(parsed.objects, parsed.rootRef);
  if (!tree.ok) {
    const why = parsed.hasObjStm || parsed.hasXRefStream
      ? `${tree.reason} (PDF uses /ObjStm or /XRef compressed structures.)`
      : tree.reason;
    return {
      pages: [],
      totalPages: 0,
      readablePageCount: 0,
      method: "sparse",
      qualityStatus: "extraction_unavailable",
      qualityReason: why,
      pageAssociationVerified: false,
    };
  }

  const pages: ExtractedPdfPage[] = [];
  for (let idx = 0; idx < tree.pages.length; idx++) {
    const pageEntry = tree.pages[idx];
    const pageNumber = idx + 1;
    const pageDict = pageEntry.obj.dict;
    const contentsArrayInline = pageDict.match(/\/Contents\s*\[([\s\S]*?)\]/);
    const singleContentsRef = getDictValueRef(pageDict, "Contents");

    const contentRefs: number[] = [];
    if (contentsArrayInline) {
      contentRefs.push(...parseRefList(contentsArrayInline[1]));
    } else if (singleContentsRef !== null) {
      const target = parsed.objects.get(singleContentsRef);
      if (target && !target.hasStream && /^\s*\[/.test(target.dict)) {
        contentRefs.push(...parseRefList(target.dict));
      } else {
        contentRefs.push(singleContentsRef);
      }
    }

    const pageParts: string[] = [];
    let unsupportedReason = "";
    const visitedForms = new Set<number>();

    for (const cRef of contentRefs) {
      const cObj = parsed.objects.get(cRef);
      const decoded = await decodeContentStreamObj(cObj);
      if (!decoded.ok) {
        unsupportedReason = decoded.reason;
        continue;
      }
      const res = await extractTextFromStreamWithXObjects(
        decoded.text,
        pageEntry.inheritedResources,
        parsed.objects,
        visitedForms,
        0
      );
      if (res.textParts.length > 0) pageParts.push(...res.textParts);
      if (res.unsupportedReason && !unsupportedReason) {
        unsupportedReason = res.unsupportedReason;
      }
    }

    const joined = normalizePageText(pageParts.join("\n"));
    const pageObj = buildExtractedPage(pageNumber, joined);
    if (unsupportedReason) {
      pageObj.unsupportedReason = unsupportedReason;
      // Unsupported text stream filter/missing stream prevents trusting partial page text!
      pageObj.quality = "garbled";
    }
    pages.push(pageObj);
  }

  const readablePages = pages.filter((p) => p.quality === "readable");
  const unsupportedPages = pages.filter((p) => Boolean(p.unsupportedReason));
  const garbledPages = pages.filter((p) => p.quality === "garbled" && !p.unsupportedReason);

  if (readablePages.length === 0 && unsupportedPages.length > 0) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: 0,
      method: "pdf_page_tree",
      qualityStatus: "extraction_unavailable",
      qualityReason: unsupportedPages[0].unsupportedReason || "Unsupported PDF content stream.",
      pageAssociationVerified: true,
    };
  }
  if (pages.length === 0 || (readablePages.length === 0 && garbledPages.length === 0)) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: 0,
      method: "pdf_page_tree",
      qualityStatus: "scanned_or_empty",
      qualityReason: "PDF yielded no readable text (likely scanned/image-only or blank pages).",
      pageAssociationVerified: true,
    };
  }
  if (readablePages.length === 0 && garbledPages.length > 0) {
    return {
      pages,
      totalPages: pages.length,
      readablePageCount: 0,
      method: "pdf_page_tree",
      qualityStatus: "garbled_text",
      qualityReason: "PDF text extraction produced garbled glyphs (cannot safely verify syllabus text).",
      pageAssociationVerified: true,
    };
  }
  return {
    pages,
    totalPages: pages.length,
    readablePageCount: readablePages.length,
    method: "pdf_page_tree",
    qualityStatus: "ok",
    qualityReason: "",
    pageAssociationVerified: true,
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
  if (extraction.qualityStatus === "extraction_unavailable" || !extraction.pageAssociationVerified) {
    return {
      ok: false,
      status: "extraction_unavailable",
      reason: extraction.qualityReason || "Verified physical PDF page association could not be established.",
      selectedPages: [],
      combinedText: "",
    };
  }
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
  const unsupportedPages = selected.filter((p) => Boolean(p.unsupportedReason));
  if (unsupportedPages.length > 0) {
    return {
      ok: false,
      status: "review_required",
      reason: unsupportedPages[0].unsupportedReason || `Selected syllabus page(s) ${unsupportedPages.map((p) => p.pageNumber).join(", ")} could not be reliably extracted.`,
      selectedPages: [],
      combinedText: "",
    };
  }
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

export interface ExtractedWrittenCredentialSection {
  name: string;
  questionCount: number | null;
  marks: number | null;
  pageNumber: number;
}

export interface ExtractedWrittenExamCredentials {
  questionCount: number | null;
  writtenMarks: number | null;
  timeLimitMinutes: number | null;
  negativeMarkFraction: string | null;
  sections: ExtractedWrittenCredentialSection[];
  excludedStageTotals: Array<{ label: string; marks: number; pageNumber: number }>;
  sourcePages: number[];
  factSource: "pdf_extracted";
  confidence: "high" | "partial" | "review_required" | "none";
  reviewRequired: boolean;
  warnings: string[];
}

function reduceFraction(num: number, den: number): string | null {
  if (!Number.isInteger(num) || !Number.isInteger(den) || den <= 0 || num < 0) return null;
  if (num === 0) return "0";
  if (num > den) return null;
  const gcd = (a: number, b: number): number => (b === 0 ? a : gcd(b, a % b));
  const d = gcd(num, den);
  return `${num / d}/${den / d}`;
}

function reducePercentToFraction(pct: number): string | null {
  if (!Number.isFinite(pct) || pct < 0 || pct > 100) return null;
  if (pct === 0) return "0";
  const rounded = Math.round(pct * 100);
  return reduceFraction(rounded, 10000);
}

const QUALIFYING_MARK_LINE_RE =
  /(?:qualifying|passing|pass\s+mark|cut[\s-]*off|minimum\s+(?:marks?|score|percentage)|reservation|उत्तीर्णांक|न्यूनतम\s+(?:अंक|योग्यता|उत्तीर्ण)|पास\s+होने|आरक्षण)/iu;

const WRITTEN_HEADING_RE =
  /(?:written\s+(?:exam(?:ination)?|test)|लिखित\s*परीक्षा)/iu;

const STAGE_TOTAL_LINE_RE =
  /(?:overall(?:\s+total|\s+stage|\s+merit)?|grand\s+total|total\s+selection\s+marks|recruitment\s+(?:stage\s+)?total|physical\s+(?:efficiency|standard)|proficiency\s+test|skill\s+test|\bpet\b|\bpst\b|pet\s*\/\s*pst|total\s+marks\s*\(\s*(?:written|stage)|शारीरिक\s*(?:दक्षता|मापदंड|मानक)|दक्षता\s*परीक्षा|कौशल\s*परीक्षा|महायोग|संपूर्ण\s*योग|कुल\s*चयन\s*अंक|चयन\s*प्रक्रिया\s*कुल)/iu;

const SECTION_ROW_RE =
  /^(?:part|section|भाग|खण्ड|खंड)[\s\-–—.:]*([A-Za-z0-9\u0905-\u0939]{1,4})[\s:.\-–—)]+(.+?)\s+(\d{1,3})\s*(?:qs?|questions?|प्रश्नों|प्रश्न)?\s+(\d{1,4})\s*(?:marks?|अंकों|अंक)(?![\p{L}\p{N}])/iu;

const SECTION_INLINE_RE =
  /(?:part|section|भाग|खण्ड|खंड)[\s\-–—.:]*([A-Za-z0-9\u0905-\u0939]{1,4})(?![\p{L}\p{N}])/iu;

function extractStageTotalMarks(line: string): number | null {
  const m = line.match(/(?<![\p{N}])(\d{2,4})\s*(?:marks?|अंकों|अंक)(?![\p{L}\p{N}])/iu);
  if (m) {
    const val = Number(m[1]);
    return Number.isInteger(val) && val > 0 && val <= 5000 ? val : null;
  }
  return null;
}

/**
 * R11/R12/R13: Deterministically extract written-examination credentials from isolated PDF pages
 * using Unicode-aware Hindi + English patterns while separating overall recruitment-stage totals
 * (PET/PST/proficiency/overall total) and validating cross-page & section-sum consistency.
 * Zero hardcoded exam values.
 */
export function extractWrittenExamCredentialsFromPages(
  pages: ExtractedPdfPage[]
): ExtractedWrittenExamCredentials {
  let questionCount: number | null = null;
  let writtenMarks: number | null = null;
  let timeLimitMinutes: number | null = null;
  let negativeMarkFraction: string | null = null;
  const sections: ExtractedWrittenCredentialSection[] = [];
  const excludedStageTotals: Array<{ label: string; marks: number; pageNumber: number }> = [];
  const sourcePages = new Set<number>();
  const warnings: string[] = [];
  const seenWarnings = new Set<string>();
  const addWarning = (w: string) => {
    if (!seenWarnings.has(w)) {
      seenWarnings.add(w);
      warnings.push(w);
    }
  };
  let reviewRequired = false;

  const recordNumeric = (
    label: string,
    current: number | null,
    next: number,
    pageNum: number
  ): number => {
    if (current === null) {
      sourcePages.add(pageNum);
      return next;
    }
    if (current !== next) {
      addWarning(`Conflicting ${label} across pages: ${current} vs ${next} (page ${pageNum})`);
      reviewRequired = true;
    }
    return current;
  };

  const recordFraction = (
    current: string | null,
    next: string,
    pageNum: number
  ): string => {
    if (current === null) {
      sourcePages.add(pageNum);
      return next;
    }
    if (current !== next) {
      addWarning(`Conflicting negativeMarkFraction across pages: ${current} vs ${next} (page ${pageNum})`);
      reviewRequired = true;
    }
    return current;
  };

  for (const page of pages || []) {
    if (!page || page.quality !== "readable" || !page.text) continue;
    const norm = normalizeDevanagariDigitsLocal(page.text)
      .replace(/[\u200B-\u200D\uFEFF]/g, "")
      .replace(/[ \t]+/g, " ");
    const lines = norm.split(/\r?\n+/).map((l) => l.trim()).filter(Boolean);

    let inWrittenContext = WRITTEN_HEADING_RE.test(norm);
    for (const line of lines) {
      const hasWrittenHeading = WRITTEN_HEADING_RE.test(line);
      if (hasWrittenHeading) {
        inWrittenContext = true;
      }

      const isHardStageBreak =
        /(?:physical\s+(?:efficiency|standard)|\bpet\s*\/?\s*pst\b|proficiency\s+test|skill\s+test|overall\s+stage|grand\s+total|शारीरिक\s*(?:दक्षता|मापदंड|मानक)|दक्षता\s*परीक्षा|कौशल\s*परीक्षा|महायोग|कुल\s*चयन\s*अंक)/iu.test(line);
      if (isHardStageBreak && !hasWrittenHeading) {
        const mTotal = extractStageTotalMarks(line);
        if (mTotal !== null) {
          excludedStageTotals.push({
            label: line.slice(0, 120),
            marks: mTotal,
            pageNumber: page.pageNumber,
          });
        }
        inWrittenContext = false;
        continue;
      }

      if (STAGE_TOTAL_LINE_RE.test(line) && !hasWrittenHeading) {
        const mTotal = extractStageTotalMarks(line);
        if (mTotal !== null) {
          excludedStageTotals.push({
            label: line.slice(0, 120),
            marks: mTotal,
            pageNumber: page.pageNumber,
          });
        }
        continue;
      }

      if (!inWrittenContext) continue;

      // Section row parsing first so section-level numbers don't get misclassified as exam totals
      const secMatch = line.match(SECTION_ROW_RE);
      if (secMatch) {
        const sQs = Number(secMatch[3]);
        const sMarks = Number(secMatch[4]);
        if (Number.isInteger(sQs) && sQs > 0 && sQs <= 500 && Number.isFinite(sMarks) && sMarks > 0 && sMarks <= 5000) {
          sections.push({
            name: `${secMatch[1]}: ${secMatch[2].trim()}`.slice(0, 140),
            questionCount: sQs,
            marks: sMarks,
            pageNumber: page.pageNumber,
          });
          sourcePages.add(page.pageNumber);
        }
        continue;
      }

      // Question count (Unicode-safe for Hindi & English)
      const qMatch =
        line.match(/(?<![\p{N}])(\d{2,3})\s*(?:objective\s+|mcq\s+|वस्तुनिष्ठ\s+)?(?:questions?|qs\.?|प्रश्नों|प्रश्न)(?![\p{L}\p{N}])/iu) ||
        line.match(/(?:total\s+questions?|questions?|कुल\s*प्रश्न)\s*[:=\-–—]?\s*(\d{2,3})(?![\p{N}])/iu);
      if (qMatch && !SECTION_INLINE_RE.test(line)) {
        const val = Number(qMatch[1]);
        if (Number.isInteger(val) && val > 0 && val <= 500) {
          questionCount = recordNumeric("questionCount", questionCount, val, page.pageNumber);
        }
      }

      // Written marks (skip qualifying/passing lines and section lines)
      if (!QUALIFYING_MARK_LINE_RE.test(line) && !SECTION_INLINE_RE.test(line)) {
        const mMatch =
          line.match(/(?:written(?:\s+exam(?:ination)?)?(?:\s+marks?)?|लिखित\s*परीक्षा(?:\s*के)?\s*(?:कुल\s*)?(?:अंक)?)\s*[:=\-–—]?\s*(\d{2,4})\s*(?:marks?|अंकों|अंक)?(?![\p{N}])/iu) ||
          line.match(/(?:maximum\s+marks?|total\s+marks?|पूर्णांक|कुल\s*अंक)\s*[:=\-–—]?\s*(\d{2,4})(?![\p{N}])/iu) ||
          line.match(/(?<![\p{N}])(\d{2,4})\s*(?:written\s+)?(?:marks?|अंकों|अंक)(?:\s*का\s*(?:होगा|पत्र|प्रश्न\s*पत्र))?(?![\p{L}\p{N}])/iu);
        if (mMatch && !/negative|penalty|deduct|ऋणात्मक|नकारात्मक|काटा|कटौती/iu.test(mMatch[0])) {
          const val = Number(mMatch[1]);
          if (Number.isInteger(val) && val > 0 && val <= 5000) {
            writtenMarks = recordNumeric("writtenMarks", writtenMarks, val, page.pageNumber);
          }
        }
      }

      // Time limit (supports combined "2 घंटे 30 मिनट" / "2 hours 30 minutes", minutes-only, hours-only)
      const comboMatch = line.match(/(?<![\p{N}])(\d)\s*(?:hours?|hrs?\.?|घंटे|घंटा|घंटों|घण्टे)\s*(?:and|और|\s)?\s*(\d{1,2})\s*(?:minutes?|mins?\.?|मिनटों|मिनट)(?![\p{L}\p{N}])/iu);
      const minMatch = line.match(/(?<![\p{N}])(\d{2,3})\s*(?:minutes?|mins?\.?|मिनटों|मिनट)(?![\p{L}\p{N}])/iu);
      const hrMatch = line.match(/(?<![\p{N}])(\d)\s*(?:hours?|hrs?\.?|घंटे|घंटा|घंटों|घण्टे)(?![\p{L}\p{N}])/iu);
      if (comboMatch) {
        const val = Number(comboMatch[1]) * 60 + Number(comboMatch[2]);
        if (val > 0 && val <= 600) {
          timeLimitMinutes = recordNumeric("timeLimitMinutes", timeLimitMinutes, val, page.pageNumber);
        }
      } else if (minMatch) {
        const val = Number(minMatch[1]);
        if (val > 0 && val <= 600) {
          timeLimitMinutes = recordNumeric("timeLimitMinutes", timeLimitMinutes, val, page.pageNumber);
        }
      } else if (hrMatch) {
        const val = Number(hrMatch[1]) * 60;
        if (val > 0 && val <= 600) {
          timeLimitMinutes = recordNumeric("timeLimitMinutes", timeLimitMinutes, val, page.pageNumber);
        }
      }

      // Negative marking (explicit zero vs fraction vs percent; NEVER confuse qualifying marks % with negative marking!)
      const isNegativeLine =
        /(?:negative\s+mark(?:ing)?|penalty|deduct(?:ed|ion)?|wrong\s+answer|ऋणात्मक|नकारात्मक|नेगेटिव|गलत\s*उत्तर|अंक\s*(?:काटा|काटे|काटी|कटौती|घटाया))/iu.test(line);
      if (isNegativeLine && !QUALIFYING_MARK_LINE_RE.test(line)) {
        const zeroMatch =
          /(?:no\s+negative\s+mark(?:ing)?|zero\s+negative|without\s+negative|कोई\s*(?:भी\s*)?(?:ऋणात्मक|नकारात्मक)\s*अंक(?:न)?\s*नहीं|(?:ऋणात्मक|नकारात्मक)\s*अंक(?:न)?\s*नहीं(?:\s*(?:है|होगा))?|नो\s*नेगेटिव\s*मार्किंग)/iu.test(line);
        const fracMatch =
          line.match(/(?:negative\s+mark(?:ing)?|ऋणात्मक\s*अंक(?:न)?|नकारात्मक\s*अंक(?:न)?|नेगेटिव\s*मार्किंग|गलत\s*उत्तर)[^0-9]{0,36}(\d{1,2})\s*\/\s*(\d{1,2})(?![\p{N}])/iu) ||
          line.match(/(?<![\p{N}])(\d{1,2})\s*\/\s*(\d{1,2})\s*(?:negative|deduct(?:ed|ion)?|penalty|ऋणात्मक|नकारात्मक|अंक\s*(?:काटा|काटे|कटौती))/iu);
        const pctMatch =
          line.match(/(?<![\p{N}])(\d{1,2}(?:\.\d+)?)\s*%\s*(?:negative|deduct(?:ed|ion)?|penalty|mark[s]?\s*(?:deducted|will\s+be\s+deducted)|ऋणात्मक|नकारात्मक|अंक\s*(?:काटा|काटे|काटी|कटौती|घटाया))/iu) ||
          line.match(/(?:negative\s+mark(?:ing)?|penalty|deduct(?:ed|ion)?|wrong\s+answer|ऋणात्मक|नकारात्मक|गलत\s*उत्तर)[^0-9%]{0,40}(\d{1,2}(?:\.\d+)?)\s*%/iu);

        if (zeroMatch) {
          negativeMarkFraction = recordFraction(negativeMarkFraction, "0", page.pageNumber);
        } else if (fracMatch) {
          const frac = reduceFraction(Number(fracMatch[1]), Number(fracMatch[2]));
          if (frac !== null) {
            negativeMarkFraction = recordFraction(negativeMarkFraction, frac, page.pageNumber);
          } else {
            addWarning(`Invalid negative marking fraction "${fracMatch[1]}/${fracMatch[2]}" on page ${page.pageNumber}`);
            reviewRequired = true;
          }
        } else if (pctMatch) {
          const frac = reducePercentToFraction(Number(pctMatch[1]));
          if (frac !== null) {
            negativeMarkFraction = recordFraction(negativeMarkFraction, frac, page.pageNumber);
          }
        }
      }
    }
  }

  // R13: Validate section totals against extracted written totals
  if (sections.length > 0) {
    const sumQs = sections.reduce((acc, s) => acc + (s.questionCount ?? 0), 0);
    const sumMarks = sections.reduce((acc, s) => acc + (s.marks ?? 0), 0);
    if (questionCount !== null && sumQs > 0 && sumQs !== questionCount) {
      addWarning(`Section question sum (${sumQs}) does not match written questionCount (${questionCount})`);
      reviewRequired = true;
    }
    if (writtenMarks !== null && sumMarks > 0 && Math.abs(sumMarks - writtenMarks) > 0.01) {
      addWarning(`Section marks sum (${sumMarks}) does not match writtenMarks (${writtenMarks})`);
      reviewRequired = true;
    }
  }

  const foundCount = [questionCount, writtenMarks, timeLimitMinutes, negativeMarkFraction].filter((v) => v !== null).length;
  let confidence: ExtractedWrittenExamCredentials["confidence"];
  if (reviewRequired) {
    confidence = "review_required";
  } else if (foundCount >= 3) {
    confidence = "high";
  } else if (foundCount > 0 || sections.length > 0) {
    confidence = "partial";
  } else {
    confidence = "none";
  }

  return {
    questionCount,
    writtenMarks,
    timeLimitMinutes,
    negativeMarkFraction,
    sections,
    excludedStageTotals,
    sourcePages: Array.from(sourcePages).sort((a, b) => a - b),
    factSource: "pdf_extracted",
    confidence,
    reviewRequired,
    warnings,
  };
}

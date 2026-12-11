// ============================================================================
// Syllabus PDF Text Extraction & Safe Worker Ingestion Service
// ============================================================================

import { getGeminiApiKeys, getModelChain } from "../ai/generator";
import { AssetStorage } from "../storage";
import { Env, ExamRow } from "../types";

export interface PdfExtractionResult {
  text: string;
  method: "pdf_text_streams" | "pdf_deflate_streams" | "ai_pdf_fallback" | "sparse";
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
  // Handle UTF-16BE BOM inside PDF string literal if present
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
  // Match Tj and TJ operators inside content streams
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

/**
 * Extracts readable text safely from PDF bytes in Cloudflare Worker / Node
 * without crashing on compressed or scanned/image PDFs.
 */
export async function extractTextFromPdfBytes(bytes: Uint8Array): Promise<PdfExtractionResult> {
  if (!bytes || bytes.length === 0) {
    return { text: "", method: "sparse", extractedChars: 0 };
  }

  const latin = new TextDecoder("latin1").decode(bytes);
  const directParts: string[] = [];
  const inflatedParts: string[] = [];

  // 1. Scan uncompressed BT ... ET or direct Tj/TJ literals
  const btMatches = latin.match(/BT[\s\S]{1,12000}?ET/g) || [];
  for (const block of btMatches.slice(0, 200)) {
    directParts.push(...extractPdfOperatorsText(block));
  }
  if (directParts.length === 0) {
    directParts.push(...extractPdfOperatorsText(latin.slice(0, 512 * 1024)).slice(0, 400));
  }

  // 2. Scan FlateDecode streams (bounded to keep Worker CPU predictable)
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

function bytesToBase64(bytes: Uint8Array): string {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

async function tryGeminiPdfMultimodalExtract(
  env: Env,
  examName: string,
  bytes: Uint8Array,
  fetchFn: typeof fetch = fetch
): Promise<string> {
  const keys = getGeminiApiKeys(env);
  if (keys.length === 0 || bytes.length === 0 || bytes.length > 4 * 1024 * 1024) {
    return "";
  }
  const model = getModelChain(env)[0] || "gemini-3.5-flash-lite";
  const b64 = bytesToBase64(bytes);
  try {
    const res = await fetchFn(
      `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent?key=${encodeURIComponent(keys[0])}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          contents: [
            {
              parts: [
                {
                  text: `Extract a clean, structured plain-text syllabus outline (units, topics, weightage) for "${examName}" from this syllabus PDF. Max 3800 characters. Output plain text only.`,
                },
                {
                  inlineData: {
                    mimeType: "application/pdf",
                    data: b64,
                  },
                },
              ],
            },
          ],
          generationConfig: { temperature: 0.1, maxOutputTokens: 2048 },
        }),
        signal: AbortSignal.timeout(20_000),
      }
    );
    if (!res.ok) return "";
    const payload = (await res.json().catch(() => null)) as any;
    const text = String(
      payload?.candidates?.[0]?.content?.parts?.map((p: any) => p?.text || "").join("\n") || ""
    );
    return normalizeExtractedText(text);
  } catch {
    return "";
  }
}

export async function extractSyllabusOutlineFromPdf(
  env: Env,
  examName: string,
  bytes: Uint8Array,
  fetchFn: typeof fetch = fetch
): Promise<PdfExtractionResult> {
  const direct = await extractTextFromPdfBytes(bytes);
  if (direct.extractedChars >= 40) {
    return direct;
  }
  const aiText = await tryGeminiPdfMultimodalExtract(env, examName, bytes, fetchFn);
  if (isReadableSyllabusText(aiText)) {
    return {
      text: aiText,
      method: "ai_pdf_fallback",
      extractedChars: aiText.length,
    };
  }
  return direct;
}

export async function ingestStoredSyllabusPdfForExam(
  env: Env,
  exam: ExamRow,
  fetchFn: typeof fetch = fetch
): Promise<{
  syllabusOutline: string;
  extractedChars: number;
  method: PdfExtractionResult["method"] | "no_pdf" | "storage_unavailable";
  updated: boolean;
  message: string;
}> {
  const storageRef = extractSyllabusStorageRefFromUrl(String(exam.syllabus_url || ""));
  if (!storageRef) {
    return {
      syllabusOutline: String(exam.syllabus_outline || ""),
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
      extractedChars: 0,
      method: "storage_unavailable",
      updated: false,
      message: "Stored syllabus PDF bytes could not be read.",
    };
  }

  const result = await extractSyllabusOutlineFromPdf(env, exam.exam_name, obj.body, fetchFn);
  if (result.extractedChars >= 40) {
    await env.DB.prepare("UPDATE exams SET syllabus_outline = ? WHERE id = ?")
      .bind(result.text, exam.id)
      .run();
    return {
      syllabusOutline: result.text,
      extractedChars: result.extractedChars,
      method: result.method,
      updated: true,
      message: `Extracted ${result.extractedChars} characters from syllabus PDF.`,
    };
  }

  return {
    syllabusOutline: String(exam.syllabus_outline || ""),
    extractedChars: result.extractedChars,
    method: "sparse",
    updated: false,
    message: "PDF appears scanned or image-only; edit Syllabus Outline manually.",
  };
}

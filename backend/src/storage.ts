// ============================================================================
// Unified Asset Storage Helper (Cloudflare R2 preferred, Telegram Media Vault)
// ============================================================================

import { TelegramMediaVault } from "./telegramMediaVault";
import { Env } from "./types";

export type CanonicalStorageRef =
  | { kind: "empty" }
  | { kind: "bundled"; canonical: string }
  | {
      kind: "telegram";
      canonical: string;
      messageId: string | null;
      fileId: string;
      legacyFileOnly: boolean;
    }
  | { kind: "r2"; canonical: string; key: string }
  | { kind: "external"; canonical: string; url: string }
  | { kind: "malformed"; raw: string; reason: string };

const SAFE_TG_TOKEN_RE = /^[A-Za-z0-9_.-]+$/;
const SAFE_TG_MSG_ID_RE = /^[1-9][0-9]{0,19}$/;
const ENCODED_TRAVERSAL_RE = /%2e|%2f|%5c|%25/i;
const CONTROL_OR_SPACE_RE = /[\x00-\x1f\x7f\s\\]/;

function isSafeR2Key(key: string): boolean {
  if (!key || key.length > 512) return false;
  if (CONTROL_OR_SPACE_RE.test(key) || ENCODED_TRAVERSAL_RE.test(key)) return false;
  if (key.includes("://") || key.includes("?") || key.includes("#") || key.includes("..")) {
    return false;
  }
  const parts = key.split("/");
  if (parts.length === 0) return false;
  for (const part of parts) {
    if (!part || part === "." || part === ".." || !/^[A-Za-z0-9._-]+$/.test(part)) {
      return false;
    }
  }
  return true;
}

function parseDirectStorageRefToken(raw: string): CanonicalStorageRef {
  const value = String(raw ?? "").trim();
  if (!value) return { kind: "empty" };
  if (value.length > 512) {
    return { kind: "malformed", raw: value.slice(0, 64), reason: "REF_TOO_LONG" };
  }
  if (CONTROL_OR_SPACE_RE.test(value)) {
    return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_CHARS" };
  }
  if (value.startsWith("res:raw/")) {
    return { kind: "bundled", canonical: value };
  }
  if (value.startsWith("tg:")) {
    if (value.includes("..") || value.includes("://") || value.includes("?") || value.includes("#") || ENCODED_TRAVERSAL_RE.test(value)) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "UNSAFE_TELEGRAM_REF" };
    }
    const rest = value.slice(3);
    if (!rest) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "EMPTY_TELEGRAM_REF" };
    }
    const colonIdx = rest.indexOf(":");
    if (colonIdx === -1) {
      // Legacy file-only reference: tg:<fileId>
      if (!SAFE_TG_TOKEN_RE.test(rest)) {
        return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_TELEGRAM_FILE_ID" };
      }
      return {
        kind: "telegram",
        canonical: `tg:${rest}`,
        messageId: null,
        fileId: rest,
        legacyFileOnly: true,
      };
    }
    const maybeMessageId = rest.slice(0, colonIdx);
    const fileId = rest.slice(colonIdx + 1);
    if (!SAFE_TG_MSG_ID_RE.test(maybeMessageId)) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_TELEGRAM_MESSAGE_ID" };
    }
    if (!fileId || fileId.includes(":") || !SAFE_TG_TOKEN_RE.test(fileId)) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_TELEGRAM_FILE_ID" };
    }
    return {
      kind: "telegram",
      canonical: `tg:${maybeMessageId}:${fileId}`,
      messageId: maybeMessageId,
      fileId,
      legacyFileOnly: false,
    };
  }
  if (value.startsWith("r2://")) {
    const key = value.slice("r2://".length).replace(/^\/+/, "");
    if (!isSafeR2Key(key)) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_R2_KEY" };
    }
    return { kind: "r2", canonical: key, key };
  }
  const stripped = value.replace(/^\/+/, "");
  if (stripped.includes("://") || stripped.includes("?") || stripped.includes("#") || !isSafeR2Key(stripped)) {
    return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_STORAGE_REF" };
  }
  return { kind: "r2", canonical: stripped, key: stripped };
}

/**
 * Canonical storage reference parser supporting:
 * - tg:<messageId>:<fileId>
 * - legacy file-only tg:<fileId>
 * - r2://<key> and direct storage keys (e.g., syllabi/...)
 * - proxy URLs carrying ?k= / ?ref= (rejects conflicting or double-encoded params)
 */
export function parseCanonicalStorageRef(rawRef: string | null | undefined): CanonicalStorageRef {
  const value = String(rawRef ?? "").trim();
  if (!value) return { kind: "empty" };
  if (value.startsWith("tg:") || value.startsWith("r2://") || value.startsWith("res:raw/")) {
    return parseDirectStorageRefToken(value);
  }
  if (
    value.startsWith("http://") ||
    value.startsWith("https://") ||
    value.startsWith("/") ||
    value.includes("/syllabus") ||
    value.includes("?")
  ) {
    if (CONTROL_OR_SPACE_RE.test(value)) {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "INVALID_CHARS" };
    }
    // Plain leading-slash storage keys (e.g. "/banners/home-1.png", "/avatars/u1.png")
    // are NOT proxy URLs; preserve existing R2/non-syllabus cleanup parity.
    if (
      value.startsWith("/") &&
      !value.includes("?") &&
      !value.includes("#") &&
      !/^\/api(?:\/|$)/i.test(value) &&
      !/(?:^|\/)syllabus(?:\/|$)/i.test(value)
    ) {
      return parseDirectStorageRefToken(value);
    }
    try {
      const parsed = new URL(value, "https://eve.local");
      const kValues = parsed.searchParams.getAll("k").map((v) => v.trim()).filter(Boolean);
      const refValues = parsed.searchParams.getAll("ref").map((v) => v.trim()).filter(Boolean);
      const candidates = [...kValues, ...refValues];
      if (candidates.length === 0) {
        const isProxyPath =
          /(?:^|\/)api\//i.test(parsed.pathname) ||
          /\/exams\/[^/]+\/syllabus(?:\/|$)/i.test(parsed.pathname) ||
          /^\/syllabus(?:\/|$)/i.test(parsed.pathname);
        if (
          !isProxyPath &&
          (value.startsWith("http://") || value.startsWith("https://"))
        ) {
          if (ENCODED_TRAVERSAL_RE.test(value)) {
            return { kind: "malformed", raw: value.slice(0, 64), reason: "DOUBLE_ENCODED_REF" };
          }
          return { kind: "external", canonical: value, url: value };
        }
        return { kind: "malformed", raw: value.slice(0, 64), reason: "MISSING_PROXY_KEY" };
      }
      const parsedCandidates: CanonicalStorageRef[] = [];
      for (const candidate of candidates) {
        if (ENCODED_TRAVERSAL_RE.test(candidate)) {
          return { kind: "malformed", raw: candidate.slice(0, 64), reason: "DOUBLE_ENCODED_REF" };
        }
        const sub = parseDirectStorageRefToken(candidate);
        if (sub.kind !== "telegram" && sub.kind !== "r2") {
          return { kind: "malformed", raw: candidate.slice(0, 64), reason: "INVALID_PROXY_KEY" };
        }
        parsedCandidates.push(sub);
      }
      let winner = parsedCandidates[0];
      for (let i = 1; i < parsedCandidates.length; i++) {
        const cmp = canonicalRefsMatch(winner, parsedCandidates[i]);
        if (cmp !== "same") {
          return { kind: "malformed", raw: value.slice(0, 64), reason: "CONFLICTING_PROXY_KEYS" };
        }
        // Prefer full tg:<msgId>:<fileId> over legacy tg:<fileId>
        if (
          winner.kind === "telegram" &&
          parsedCandidates[i].kind === "telegram" &&
          winner.legacyFileOnly &&
          !(parsedCandidates[i] as Extract<CanonicalStorageRef, { kind: "telegram" }>).legacyFileOnly
        ) {
          winner = parsedCandidates[i];
        }
      }
      return winner;
    } catch {
      return { kind: "malformed", raw: value.slice(0, 64), reason: "MALFORMED_URL" };
    }
  }
  return parseDirectStorageRefToken(value);
}

export function canonicalRefsMatch(
  a: CanonicalStorageRef,
  b: CanonicalStorageRef
): "same" | "different" | "ambiguous" {
  if (a.kind === "malformed" || b.kind === "malformed") return "ambiguous";
  if (a.kind === "empty" || b.kind === "empty") return "different";
  if (a.kind !== b.kind) return "different";
  if (a.kind === "bundled" && b.kind === "bundled") {
    return a.canonical === b.canonical ? "same" : "different";
  }
  if (a.kind === "r2" && b.kind === "r2") {
    return a.key === b.key ? "same" : "different";
  }
  if (a.kind === "external" && b.kind === "external") {
    return a.canonical === b.canonical ? "same" : "different";
  }
  if (a.kind === "telegram" && b.kind === "telegram") {
    if (a.messageId && b.messageId && a.messageId === b.messageId) {
      return "same";
    }
    if (a.fileId === b.fileId) {
      return "same";
    }
    // Two distinct numeric message IDs and distinct file IDs -> definitely different messages.
    if (a.messageId && b.messageId && a.messageId !== b.messageId) {
      return "different";
    }
    // Legacy file-only vs message-bound ref with different fileId: cannot prove distinct message
    // safely if messageId is unknown -> treat as different only if caller checks message IDs,
    // actually safest is "different" for unrelated fileIds unless identical fileId/messageId.
    return "different";
  }
  return "ambiguous";
}

export function telegramRefsMatchSameAsset(
  rawA: string | null | undefined,
  rawB: string | null | undefined
): "same" | "different" | "ambiguous" {
  return canonicalRefsMatch(parseCanonicalStorageRef(rawA), parseCanonicalStorageRef(rawB));
}

export function isSyllabusStorageRefPath(rawRef: string | null | undefined): boolean {
  const value = String(rawRef ?? "").trim();
  if (!value) return false;
  if (value.startsWith("syllabi/") || value.startsWith("r2://syllabi/")) return true;
  if (value.includes("/syllabus")) return true;
  const parsed = parseCanonicalStorageRef(value);
  return parsed.kind === "r2" && parsed.key.startsWith("syllabi/");
}

export class AssetStorage {
  private env: Env;
  private telegramVault: TelegramMediaVault;

  constructor(env: Env) {
    this.env = env;
    this.telegramVault = new TelegramMediaVault(env);
  }

  hasR2(): boolean {
    return Boolean(this.env.EMOJI_BUCKET);
  }

  hasTelegramVault(): boolean {
    return this.telegramVault.isConfigured();
  }

  getStorageBackendLabel(): "r2" | "telegram" {
    return this.hasR2() ? "r2" : "telegram";
  }

  getPublicOrWorkerUrl(itemId: string, storageKey: string): string {
    if (storageKey.startsWith("res:raw/")) {
      return storageKey;
    }
    return `/api/emoji/assets/${encodeURIComponent(itemId)}`;
  }

  async uploadFile(path: string, data: ArrayBuffer | Uint8Array, contentType: string): Promise<string> {
    return this.putObject(path, data, contentType);
  }

  async putObject(path: string, data: ArrayBuffer | Uint8Array, contentType: string): Promise<string> {
    const cleanPath = path.replace(/^\/+/, "");
    if (this.env.EMOJI_BUCKET) {
      await this.env.EMOJI_BUCKET.put(cleanPath, data, {
        httpMetadata: { contentType },
      });
      return `r2://${cleanPath}`;
    }
    return this.telegramVault.uploadFile(cleanPath, data, contentType);
  }

  async getObjectBytes(storageRef: string): Promise<{ body: Uint8Array; contentType: string } | null> {
    const trimmed = String(storageRef || "").trim();
    if (!trimmed) {
      return null;
    }
    if (trimmed.startsWith("tg:")) {
      return this.telegramVault.getObjectBytes(trimmed);
    }
    const cleanPath = trimmed.replace(/^r2:\/\//, "").replace(/^\/+/, "");
    if (this.env.EMOJI_BUCKET) {
      const obj = await this.env.EMOJI_BUCKET.get(cleanPath);
      if (!obj) {
        return null;
      }
      const bytes = new Uint8Array(await obj.arrayBuffer());
      const contentType = obj.httpMetadata?.contentType || "application/octet-stream";
      return { body: bytes, contentType };
    }
    return this.telegramVault.getObjectBytes(trimmed);
  }

  async deleteFiles(refs: string[]): Promise<void> {
    const normalized = [
      ...new Set(
        refs
          .map((r) => String(r || "").trim())
          .filter((r) => r && !r.startsWith("res:raw/"))
      ),
    ];
    if (!normalized.length) return;

    const tgRefs = normalized.filter((r) => r.startsWith("tg:"));
    const r2Keys = normalized
      .filter((r) => !r.startsWith("tg:"))
      .map((r) => r.replace(/^r2:\/\//, "").replace(/^\/+/, ""))
      .filter(Boolean);

    if (tgRefs.length) {
      await this.telegramVault.deleteFiles(tgRefs);
    }
    if (r2Keys.length && this.env.EMOJI_BUCKET) {
      await this.env.EMOJI_BUCKET.delete(r2Keys);
    }
  }
}

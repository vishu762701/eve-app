// ============================================================================
// Pack 4 Domain Helpers: Indian/Rajasthan Categories, PwD Flag, Phone Masking,
// Avatar URL Safety, Indexed Prefix Bounds & Per-Sort Keyset Cursors
// ============================================================================

export const CANONICAL_CATEGORIES = [
  "General",
  "EWS",
  "OBC (NCL)",
  "MBC (NCL)",
  "SC",
  "ST",
  "Not set",
] as const;

export type CanonicalCategory = (typeof CANONICAL_CATEGORIES)[number];

const CATEGORY_ALIAS_MAP: Record<string, CanonicalCategory> = {
  general: "General",
  gen: "General",
  ur: "General",
  unreserved: "General",
  ews: "EWS",
  "gen-ews": "EWS",
  "gen ews": "EWS",
  obc: "OBC (NCL)",
  "obc ncl": "OBC (NCL)",
  "obc-ncl": "OBC (NCL)",
  obc_ncl: "OBC (NCL)",
  "obc(ncl)": "OBC (NCL)",
  "obc (ncl)": "OBC (NCL)",
  "obc non creamy layer": "OBC (NCL)",
  "obc non-creamy layer": "OBC (NCL)",
  mbc: "MBC (NCL)",
  "mbc ncl": "MBC (NCL)",
  "mbc-ncl": "MBC (NCL)",
  mbc_ncl: "MBC (NCL)",
  "mbc(ncl)": "MBC (NCL)",
  "mbc (ncl)": "MBC (NCL)",
  "mbc non creamy layer": "MBC (NCL)",
  "mbc non-creamy layer": "MBC (NCL)",
  sbc: "MBC (NCL)",
  "sbc (ncl)": "MBC (NCL)",
  sc: "SC",
  "scheduled caste": "SC",
  st: "ST",
  "scheduled tribe": "ST",
  "not set": "Not set",
  not_set: "Not set",
  notset: "Not set",
  unset: "Not set",
  none: "Not set",
};

/**
 * Normalizes known Indian + Rajasthan category variants while preserving unknown
 * legacy strings (such as exam-track legacy values "SSC"/"Banking") verbatim so
 * historical student data is never silently coerced to "General".
 */
export function normalizeCategory(raw: unknown): string {
  if (raw === null || raw === undefined) return "Not set";
  const trimmed = String(raw).trim();
  if (!trimmed) return "Not set";
  const key = trimmed.toLowerCase().replace(/\s+/g, " ");
  if (CATEGORY_ALIAS_MAP[key]) {
    return CATEGORY_ALIAS_MAP[key];
  }
  const compact = key.replace(/[^a-z]/g, "");
  if (compact === "obcncl") return "OBC (NCL)";
  if (compact === "mbcncl") return "MBC (NCL)";
  if (compact === "notset") return "Not set";
  return trimmed.slice(0, 100);
}

/**
 * Parses nullable PwD boolean/int representations into DB storage (0 | 1 | null).
 */
export function parseNullablePwdInput(
  raw: unknown
): { valid: true; value: 0 | 1 | null } | { valid: false; error: string } {
  if (raw === undefined || raw === null) {
    return { valid: true, value: null };
  }
  if (typeof raw === "boolean") {
    return { valid: true, value: raw ? 1 : 0 };
  }
  if (typeof raw === "number") {
    if (raw === 1) return { valid: true, value: 1 };
    if (raw === 0) return { valid: true, value: 0 };
    return { valid: false, error: "pwd must be boolean, 0, 1, or null" };
  }
  if (typeof raw === "string") {
    const clean = raw.trim().toLowerCase();
    if (!clean || clean === "null" || clean === "unset" || clean === "not_set") {
      return { valid: true, value: null };
    }
    if (clean === "true" || clean === "1" || clean === "yes") {
      return { valid: true, value: 1 };
    }
    if (clean === "false" || clean === "0" || clean === "no") {
      return { valid: true, value: 0 };
    }
  }
  return { valid: false, error: "pwd must be true, false, or null" };
}

export function dbPwdToApi(dbVal: unknown): boolean | null {
  if (dbVal === 1 || dbVal === true) return true;
  if (dbVal === 0 || dbVal === false) return false;
  return null;
}

export function normalizePhoneDigits(raw: unknown): string {
  if (raw === null || raw === undefined) return "";
  return String(raw).replace(/\D+/g, "").slice(0, 20);
}

export function maskPhoneNumber(raw: unknown): { maskedPhone: string; hasPhone: boolean } {
  if (raw === null || raw === undefined) {
    return { maskedPhone: "", hasPhone: false };
  }
  const trimmed = String(raw).trim();
  const digits = normalizePhoneDigits(trimmed);
  if (!trimmed || digits.length === 0) {
    return { maskedPhone: "", hasPhone: false };
  }
  if (digits.length <= 4) {
    return { maskedPhone: "••••", hasPhone: true };
  }
  if (digits.length < 8) {
    const tail = digits.slice(-2);
    const hiddenCount = Math.max(4, digits.length - 2);
    return { maskedPhone: `${"•".repeat(hiddenCount)}${tail}`, hasPhone: true };
  }
  const hasPlus = trimmed.startsWith("+");
  let countryPrefix = "";
  let nationalLen = digits.length;
  if (hasPlus && digits.length >= 11) {
    const ccLen = Math.min(3, Math.max(1, digits.length - 10));
    countryPrefix = `+${digits.slice(0, ccLen)} `;
    nationalLen = digits.length - ccLen;
  } else if (digits.length === 12 && digits.startsWith("91")) {
    countryPrefix = "+91 ";
    nationalLen = 10;
  }
  const last4 = digits.slice(-4);
  const bulletCount = Math.max(4, nationalLen - 4);
  return {
    maskedPhone: `${countryPrefix}${"•".repeat(bulletCount)}${last4}`,
    hasPhone: true,
  };
}

/**
 * Validates student photo URLs to ensure Telegram Bot API URLs containing bot
 * tokens or arbitrary schemes are NEVER persisted or logged.
 */
export function sanitizeStudentPhotoUrl(
  raw: unknown
): { valid: true; value: string } | { valid: false; error: string } {
  if (raw === undefined || raw === null) {
    return { valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { valid: false, error: "photoUrl must be a string" };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { valid: true, value: "" };
  }
  if (trimmed.length > 512) {
    return { valid: false, error: "photoUrl cannot exceed 512 characters" };
  }
  const lower = trimmed.toLowerCase();
  if (
    lower.includes("api.telegram.org") ||
    /\/file\/bot[0-9]+:/i.test(trimmed) ||
    /bot\d{5,}:[a-z0-9_-]{10,}/i.test(trimmed)
  ) {
    return {
      valid: false,
      error: "Telegram Bot API token URLs are forbidden; upload via /api/users/avatar instead.",
    };
  }
  if (trimmed.startsWith("/api/users/") && trimmed.includes("/avatar")) {
    return { valid: true, value: trimmed };
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== "https:") {
      return { valid: false, error: "photoUrl must use https:// or EVE /api/users/:id/avatar" };
    }
    return { valid: true, value: parsed.toString() };
  } catch {
    return { valid: false, error: "photoUrl is not a valid URL" };
  }
}

export type StudentSortMode = "last_active" | "online_first" | "newest" | "name";

export function normalizeStudentSort(raw: unknown): StudentSortMode {
  const clean = String(raw || "").trim().toLowerCase();
  if (clean === "online_first" || clean === "online") return "online_first";
  if (clean === "newest" || clean === "joined" || clean === "created_at") return "newest";
  if (clean === "name" || clean === "alphabetical") return "name";
  return "last_active";
}

export type EncodedStudentCursor =
  | { s: "last_active"; v: number; id: string }
  | { s: "newest"; v: number; id: string }
  | { s: "name"; v: string; id: string }
  | { s: "online_first"; on: 0 | 1; v: number; id: string };

function toBase64Url(input: string): string {
  const bytes = new TextEncoder().encode(input);
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromBase64Url(token: string): string {
  const b64 = token.replace(/-/g, "+").replace(/_/g, "/");
  const padLen = (4 - (b64.length % 4)) % 4;
  const padded = b64 + "=".repeat(padLen);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return new TextDecoder().decode(bytes);
}

export function encodeStudentCursor(cursor: EncodedStudentCursor): string {
  return toBase64Url(JSON.stringify(cursor));
}

export function decodeStudentCursor(
  raw: string | undefined | null,
  expectedSort: StudentSortMode
): EncodedStudentCursor | null {
  if (!raw || typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.length > 512) return null;
  try {
    const parsed = JSON.parse(fromBase64Url(trimmed));
    if (!parsed || typeof parsed !== "object" || parsed.s !== expectedSort) {
      return null;
    }
    const id = typeof parsed.id === "string" ? parsed.id.trim() : "";
    if (!id || id.length > 200) return null;
    if (expectedSort === "name") {
      if (typeof parsed.v !== "string") return null;
      return { s: "name", v: parsed.v.slice(0, 120), id };
    }
    const v = Number(parsed.v);
    if (!Number.isFinite(v) || v < 0) return null;
    if (expectedSort === "online_first") {
      const on = parsed.on === 1 ? 1 : 0;
      return { s: "online_first", on, v, id };
    }
    return { s: expectedSort, v, id };
  } catch {
    return null;
  }
}

/**
 * Computes half-open lexicographical B-tree range [start, end) for indexed
 * prefix queries without SQLite LIKE case-sensitivity pitfalls.
 */
export function buildPrefixBounds(rawPrefix: string): { start: string; end: string } | null {
  if (!rawPrefix) return null;
  const lastIdx = rawPrefix.length - 1;
  const lastCode = rawPrefix.charCodeAt(lastIdx);
  if (lastCode >= 0xfffe) return null;
  return {
    start: rawPrefix,
    end: rawPrefix.slice(0, lastIdx) + String.fromCharCode(lastCode + 1),
  };
}

export function getIstDayBounds(nowMs: number = Date.now()): { startMs: number; endMs: number } {
  const istOffset = 5.5 * 3600 * 1000;
  const istDate = new Date(nowMs + istOffset);
  istDate.setUTCHours(0, 0, 0, 0);
  const startMs = istDate.getTime() - istOffset;
  return { startMs, endMs: startMs + 86_400_000 };
}

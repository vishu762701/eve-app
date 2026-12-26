// ============================================================================
// Shared Media Avatar Validation, Upload Parsing & Asset Serving Helpers
// ============================================================================

import { Context } from "hono";
import { Env } from "../types";
import { serveCachedStorageMedia } from "./mediaCache";

export const MAX_AVATAR_BYTES = 5 * 1024 * 1024;
const ALLOWED_AVATAR_MIMES = new Set([
  "image/jpeg",
  "image/png",
  "image/webp",
  "image/gif",
]);

const tableColumnsCache = new WeakMap<object, Map<string, Set<string>>>();
const inFlightTableColumns = new WeakMap<object, Map<string, Promise<Set<string>>>>();

export async function getTableColumns(
  db: D1Database,
  tableName: string,
  options?: { useCache?: boolean }
): Promise<Set<string>> {
  const safeTable = String(tableName || "").replace(/[^a-zA-Z0-9_]/g, "");
  if (!safeTable) return new Set();
  const useCache = Boolean(options?.useCache);
  const scope = useCache && typeof db === "object" && db !== null ? (db as unknown as object) : null;
  if (scope) {
    const dbMap = tableColumnsCache.get(scope);
    const cached = dbMap?.get(safeTable);
    if (cached && cached.size > 0) {
      return cached;
    }
    const existingFlight = inFlightTableColumns.get(scope)?.get(safeTable);
    if (existingFlight) {
      return existingFlight;
    }
  }

  const loadColumns = async (): Promise<Set<string>> => {
    const cols = new Set<string>();
    try {
      const stmt = db.prepare(`PRAGMA table_info(${safeTable})`);
      const bound = typeof stmt.bind === "function" ? stmt.bind() : stmt;
      const { results } = await bound.all<{ name: string }>();
      for (const row of results || []) {
        if (row?.name) cols.add(String(row.name).trim());
      }
      if (scope && cols.size > 0) {
        let dbMap = tableColumnsCache.get(scope);
        if (!dbMap) {
          dbMap = new Map<string, Set<string>>();
          tableColumnsCache.set(scope, dbMap);
        }
        dbMap.set(safeTable, cols);
      }
    } catch {
      // Failed or empty reads must never poison the cache; callers treat empty sets safely.
    }
    return cols;
  };

  if (!scope) {
    return loadColumns();
  }

  const flight = loadColumns().finally(() => {
    const dbFlights = inFlightTableColumns.get(scope);
    if (dbFlights?.get(safeTable) === flight) {
      dbFlights.delete(safeTable);
    }
  });
  let dbFlights = inFlightTableColumns.get(scope);
  if (!dbFlights) {
    dbFlights = new Map<string, Promise<Set<string>>>();
    inFlightTableColumns.set(scope, dbFlights);
  }
  dbFlights.set(safeTable, flight);
  return flight;
}

export function getCachedTableColumns(db: D1Database, tableName: string): Promise<Set<string>> {
  return getTableColumns(db, tableName, { useCache: true });
}

export function detectAvatarImage(
  bytes: Uint8Array,
  declaredMime?: string
): { mime: string; ext: string } | null {
  if (bytes.length < 12 || bytes.length > MAX_AVATAR_BYTES) return null;
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return { mime: "image/jpeg", ext: "jpg" };
  }
  if (
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47
  ) {
    return { mime: "image/png", ext: "png" };
  }
  if (
    bytes[0] === 0x47 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x38
  ) {
    return { mime: "image/gif", ext: "gif" };
  }
  if (
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    return { mime: "image/webp", ext: "webp" };
  }
  const cleanMime = String(declaredMime || "")
    .split(";")[0]
    .trim()
    .toLowerCase();
  if (ALLOWED_AVATAR_MIMES.has(cleanMime)) {
    const ext =
      cleanMime === "image/png"
        ? "png"
        : cleanMime === "image/webp"
        ? "webp"
        : cleanMime === "image/gif"
        ? "gif"
        : "jpg";
    return { mime: cleanMime, ext };
  }
  return null;
}

export function extractStorageAvatarKey(rawUrl: string, prefix: string): string {
  const value = (rawUrl || "").trim();
  if (!value) return "";
  if (value.startsWith("tg:")) {
    return value;
  }
  if (value.startsWith("r2://")) {
    return value.slice("r2://".length).replace(/^\/+/, "");
  }
  if (value.includes("/avatar")) {
    try {
      const parsed = new URL(value, "https://eve.local");
      const keyParam = parsed.searchParams.get("k");
      if (keyParam && (keyParam.startsWith("tg:") || keyParam.startsWith(prefix))) {
        return keyParam;
      }
    } catch {}
  }
  return "";
}

export function buildAvatarProxyUrl(
  routePath: string,
  storagePath: string,
  storedLocation: string
): string {
  const ref = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
  return `${routePath}?k=${encodeURIComponent(ref)}&v=${Date.now()}`;
}

export async function parseAvatarUploadPayload(
  c: Context
): Promise<{
  imageBytes: Uint8Array | null;
  declaredMime: string;
  parsedBody: Record<string, unknown> | null;
  error?: string;
}> {
  const contentType = (c.req.header("content-type") || "").toLowerCase();
  let imageBytes: Uint8Array | null = null;
  let declaredMime = "";
  let parsedBody: Record<string, unknown> | null = null;

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const formEmoji = formData.get("avatarEmoji");
    const formColor = formData.get("avatarColor");
    if (typeof formEmoji === "string" || typeof formColor === "string") {
      parsedBody = {};
      if (typeof formEmoji === "string") parsedBody.avatarEmoji = formEmoji;
      if (typeof formColor === "string") parsedBody.avatarColor = formColor;
    }
    const fileValue: unknown = formData.get("file");
    if (
      fileValue &&
      typeof fileValue === "object" &&
      "arrayBuffer" in fileValue &&
      typeof fileValue.arrayBuffer === "function"
    ) {
      const file = fileValue as File;
      declaredMime = file.type || "";
      imageBytes = new Uint8Array(await file.arrayBuffer());
    } else if (!parsedBody) {
      return {
        imageBytes: null,
        declaredMime: "",
        parsedBody: null,
        error: "No avatar image file provided",
      };
    }
  } else if (contentType.startsWith("image/")) {
    declaredMime = contentType.split(";")[0];
    imageBytes = new Uint8Array(await c.req.arrayBuffer());
  } else {
    const rawJson = await c.req.json().catch(() => null);
    if (!rawJson || typeof rawJson !== "object" || Array.isArray(rawJson)) {
      return {
        imageBytes: null,
        declaredMime: "",
        parsedBody: null,
        error: "Provide an avatar image or emoji payload",
      };
    }
    parsedBody = rawJson as Record<string, unknown>;
    if (typeof parsedBody.base64 === "string" && parsedBody.base64.trim()) {
      const rawB64 = parsedBody.base64.trim();
      const commaIdx = rawB64.indexOf(",");
      const b64Clean =
        rawB64.startsWith("data:") && commaIdx > 0
          ? rawB64.slice(commaIdx + 1)
          : rawB64;
      if (b64Clean.length > Math.ceil((MAX_AVATAR_BYTES * 4) / 3) + 16) {
        return {
          imageBytes: null,
          declaredMime: "",
          parsedBody: null,
          error: "Avatar image exceeds 5MB limit",
        };
      }
      try {
        const bin = atob(b64Clean);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        imageBytes = bytes;
      } catch {
        return {
          imageBytes: null,
          declaredMime: "",
          parsedBody: null,
          error: "Invalid base64 image encoding",
        };
      }
      declaredMime =
        typeof parsedBody.mimeType === "string" ? parsedBody.mimeType : "";
    }
  }

  return { imageBytes, declaredMime, parsedBody };
}

export function extractAvatarEmojiFromRequest(
  c: Context,
  parsedBody?: Record<string, unknown> | null
): string {
  const fromHeader = (
    c.req.header("X-Eve-Avatar-Emoji") ||
    c.req.header("x-eve-avatar-emoji") ||
    ""
  ).trim();
  const fromBody =
    typeof parsedBody?.avatarEmoji === "string" ? parsedBody.avatarEmoji.trim() : "";
  const fromQuery = (c.req.query("avatarEmoji") || "").trim();
  const candidate = fromHeader || fromBody || fromQuery;
  return candidate.length <= 128 ? candidate : "";
}

export async function serveStoredAvatarResponse(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  storedUrl: string,
  prefix: string
) {
  const key =
    extractStorageAvatarKey(storedUrl, prefix) ||
    extractStorageAvatarKey(c.req.url, prefix);
  if (!key) {
    return c.json({ success: false, error: "Avatar image not set" }, 404);
  }
  return serveCachedStorageMedia(c, key, {
    notFoundMessage: "Avatar media not found",
    fallbackContentType: "image/jpeg",
  });
}

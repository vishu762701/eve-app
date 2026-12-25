// ============================================================================
// Server-Verifiable Telegram WebApp initData Proof Verification & Replay Guard
// Uses official Telegram Bot API HMAC-SHA256("WebAppData", TELEGRAM_BOT_TOKEN).
// ============================================================================

import { Env } from "../types";

export const STUDENT_PROOF_MAX_AGE_SECONDS = 300;
export const STUDENT_PROOF_MAX_FUTURE_SKEW_SECONDS = 60;
export const MAX_INIT_DATA_BYTES = 4096;

export interface VerifiedTelegramInitData {
  valid: true;
  telegramUserId: number;
  telegramUserIdStr: string;
  username: string;
  displayName: string;
  firstName: string;
  lastName: string;
  authDate: number;
  queryId: string;
  proofHash: string;
}

export interface RejectedTelegramInitData {
  valid: false;
  code:
    | "PROOF_CONFIG_MISSING"
    | "PROOF_REQUIRED"
    | "PROOF_INVALID"
    | "PROOF_EXPIRED"
    | "PROOF_REPLAYED"
    | "PROOF_STORE_UNAVAILABLE";
  status: 401 | 503;
  reason: string;
  telegramUserId?: number;
}

export type TelegramInitDataCryptoResult = VerifiedTelegramInitData | RejectedTelegramInitData;

const enc = new TextEncoder();

async function sha256Hex(input: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", enc.encode(input));
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function timingSafeEqualHex(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function isPlaceholderBotToken(token: string): boolean {
  const lower = token.toLowerCase();
  return (
    lower === "placeholder" ||
    lower === "changeme" ||
    lower === "your-bot-token" ||
    lower === "replace-me" ||
    lower.includes("placeholder")
  );
}

/**
 * Pure cryptographic verification of official Telegram WebApp `initData`.
 * Rejects duplicate query parameters, malformed hashes, expired/future timestamps,
 * non-object user payloads, and invalid HMAC-SHA256 signatures.
 * Does NOT perform owner authorization — callers enforce owner-only vs student policy.
 */
export async function verifyTelegramWebAppInitDataCrypto(
  initDataRaw: string,
  botTokenRaw: string | undefined | null,
  options?: {
    nowSeconds?: number;
    maxAgeSeconds?: number;
    maxFutureSkewSeconds?: number;
  }
): Promise<TelegramInitDataCryptoResult> {
  const botToken = typeof botTokenRaw === "string" ? botTokenRaw.trim() : "";
  if (!botToken || isPlaceholderBotToken(botToken)) {
    return {
      valid: false,
      code: "PROOF_CONFIG_MISSING",
      status: 503,
      reason: "Telegram verification is not configured.",
    };
  }

  if (typeof initDataRaw !== "string") {
    return {
      valid: false,
      code: "PROOF_REQUIRED",
      status: 401,
      reason: "Missing Telegram identity proof.",
    };
  }

  const raw = initDataRaw.trim();
  if (!raw) {
    return {
      valid: false,
      code: "PROOF_REQUIRED",
      status: 401,
      reason: "Missing Telegram identity proof.",
    };
  }

  if (enc.encode(raw).byteLength > MAX_INIT_DATA_BYTES) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Telegram identity proof exceeds maximum allowed size.",
    };
  }

  const params = new URLSearchParams(raw);
  const seenKeys = new Set<string>();
  const entries: Array<[string, string]> = [];
  let hash = "";
  let authDateRaw = "";
  let userRaw = "";
  let queryId = "";

  for (const [key, value] of params.entries()) {
    if (!key) {
      return {
        valid: false,
        code: "PROOF_INVALID",
        status: 401,
        reason: "Malformed Telegram identity proof parameter.",
      };
    }
    if (seenKeys.has(key)) {
      return {
        valid: false,
        code: "PROOF_INVALID",
        status: 401,
        reason: "Ambiguous duplicate parameter in Telegram identity proof.",
      };
    }
    seenKeys.add(key);

    if (key === "hash") {
      hash = value.trim().toLowerCase();
    } else {
      entries.push([key, value]);
      if (key === "auth_date") authDateRaw = value.trim();
      else if (key === "user") userRaw = value;
      else if (key === "query_id") queryId = value.trim();
    }
  }

  if (!/^[0-9a-f]{64}$/.test(hash)) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Malformed Telegram proof signature hash.",
    };
  }

  if (!/^\d{1,12}$/.test(authDateRaw)) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Invalid or missing auth_date in Telegram identity proof.",
    };
  }

  const authDate = Number(authDateRaw);
  if (!Number.isSafeInteger(authDate) || authDate <= 0) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Invalid auth_date in Telegram identity proof.",
    };
  }

  const nowSeconds = options?.nowSeconds ?? Math.floor(Date.now() / 1000);
  const maxAgeSeconds = options?.maxAgeSeconds ?? STUDENT_PROOF_MAX_AGE_SECONDS;
  const maxFutureSkewSeconds = options?.maxFutureSkewSeconds ?? STUDENT_PROOF_MAX_FUTURE_SKEW_SECONDS;

  if (nowSeconds - authDate > maxAgeSeconds || authDate - nowSeconds > maxFutureSkewSeconds) {
    return {
      valid: false,
      code: "PROOF_EXPIRED",
      status: 401,
      reason: "Telegram identity proof has expired or is not yet valid.",
    };
  }

  entries.sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));
  const dataCheckString = entries.map(([k, v]) => `${k}=${v}`).join("\n");

  const webAppKey = await crypto.subtle.importKey(
    "raw",
    enc.encode("WebAppData"),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const secretKeyBytes = await crypto.subtle.sign("HMAC", webAppKey, enc.encode(botToken));
  const dataKey = await crypto.subtle.importKey(
    "raw",
    secretKeyBytes,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const signatureBytes = await crypto.subtle.sign("HMAC", dataKey, enc.encode(dataCheckString));
  const expectedHex = Array.from(new Uint8Array(signatureBytes))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  if (!timingSafeEqualHex(expectedHex, hash)) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Invalid Telegram identity proof signature.",
    };
  }

  let parsedUser: unknown = null;
  try {
    parsedUser = JSON.parse(userRaw);
  } catch {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Malformed user payload in Telegram identity proof.",
    };
  }

  if (!parsedUser || typeof parsedUser !== "object" || Array.isArray(parsedUser)) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Missing user object in Telegram identity proof.",
    };
  }

  const userObj = parsedUser as Record<string, unknown>;
  const tgId = userObj.id;
  if (typeof tgId !== "number" || !Number.isSafeInteger(tgId) || tgId <= 0) {
    return {
      valid: false,
      code: "PROOF_INVALID",
      status: 401,
      reason: "Missing valid numeric Telegram user ID in proof.",
    };
  }

  const firstName = typeof userObj.first_name === "string" ? userObj.first_name.trim() : "";
  const lastName = typeof userObj.last_name === "string" ? userObj.last_name.trim() : "";
  const username = typeof userObj.username === "string" ? userObj.username.trim().replace(/^@+/, "") : "";
  const displayName = [firstName, lastName].filter(Boolean).join(" ").trim().slice(0, 100);
  const proofHash = await sha256Hex(`tg-student-proof-v1:${dataCheckString}:${hash}`);

  return {
    valid: true,
    telegramUserId: tgId,
    telegramUserIdStr: String(tgId),
    username,
    displayName,
    firstName,
    lastName,
    authDate,
    queryId,
    proofHash,
  };
}

/**
 * Verifies a student Telegram WebApp `initData` proof AND atomically consumes it
 * in D1 `telegram_proof_replays` so replayed proofs are rejected across all isolates.
 * Fails closed (503) if the bot token or D1 replay store is unavailable.
 */
export async function verifyAndConsumeTelegramStudentProof(
  db: D1Database,
  initDataRaw: string,
  env: Pick<Env, "TELEGRAM_BOT_TOKEN">,
  options?: {
    nowSeconds?: number;
    maxAgeSeconds?: number;
    maxFutureSkewSeconds?: number;
  }
): Promise<TelegramInitDataCryptoResult> {
  const nowSeconds = options?.nowSeconds ?? Math.floor(Date.now() / 1000);
  const maxAgeSeconds = options?.maxAgeSeconds ?? STUDENT_PROOF_MAX_AGE_SECONDS;
  const verified = await verifyTelegramWebAppInitDataCrypto(initDataRaw, env?.TELEGRAM_BOT_TOKEN, {
    nowSeconds,
    maxAgeSeconds,
    maxFutureSkewSeconds: options?.maxFutureSkewSeconds ?? STUDENT_PROOF_MAX_FUTURE_SKEW_SECONDS,
  });
  if (!verified.valid) {
    return verified;
  }

  const expiresAtSec = verified.authDate + maxAgeSeconds + 60;
  try {
    const res = await db
      .prepare(
        `INSERT OR IGNORE INTO telegram_proof_replays
           (proof_hash, telegram_user_id, auth_date, expires_at, created_at)
         VALUES (?, ?, ?, ?, ?)`
      )
      .bind(verified.proofHash, verified.telegramUserIdStr, verified.authDate, expiresAtSec, nowSeconds * 1000)
      .run();
    const changes = Number(res?.meta?.changes ?? 0);
    if (changes !== 1) {
      return {
        valid: false,
        code: "PROOF_REPLAYED",
        status: 401,
        reason: "Telegram identity proof has already been used. Request a fresh verification.",
      };
    }
  } catch (err: any) {
    const msg = String(err?.message || err || "");
    if (/UNIQUE constraint failed/i.test(msg)) {
      return {
        valid: false,
        code: "PROOF_REPLAYED",
        status: 401,
        reason: "Telegram identity proof has already been used. Request a fresh verification.",
      };
    }
    return {
      valid: false,
      code: "PROOF_STORE_UNAVAILABLE",
      status: 503,
      reason: "Verification replay store is temporarily unavailable. Please retry.",
    };
  }

  return verified;
}

/**
 * Deletes expired proof replay entries to keep `telegram_proof_replays` bounded.
 */
export async function pruneExpiredTelegramProofReplays(
  db: D1Database,
  nowMs: number = Date.now(),
  batchLimit: number = 500
): Promise<number> {
  const nowSeconds = Math.floor(nowMs / 1000);
  const safeLimit = Math.max(1, Math.min(Math.floor(batchLimit || 500), 2000));
  try {
    const res = await db
      .prepare(
        "DELETE FROM telegram_proof_replays WHERE proof_hash IN (SELECT proof_hash FROM telegram_proof_replays WHERE expires_at <= ? LIMIT ?)"
      )
      .bind(nowSeconds, safeLimit)
      .run();
    return Number(res?.meta?.changes ?? 0);
  } catch {
    return 0;
  }
}

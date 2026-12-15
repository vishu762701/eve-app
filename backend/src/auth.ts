// ============================================================================
// Firebase ID Token Verification & Admin Authorization
// ============================================================================

import { AuthUser, Env } from "./types";

export function getOwnerEmails(env?: Pick<Env, "OWNER_EMAILS"> | null): Set<string> {
  const raw = String(env?.OWNER_EMAILS || "").trim();
  if (!raw) return new Set();
  return new Set(
    raw
      .split(",")
      .map((entry) => entry.toLowerCase().trim())
      .filter(Boolean)
  );
}

interface JwkKey {
  kty: string;
  alg: string;
  use: string;
  kid: string;
  n: string;
  e: string;
}

interface JwksResponse {
  keys: JwkKey[];
}

let cachedJwks: { keys: JwkKey[]; expiresAt: number } | null = null;

async function fetchGoogleJwks(forceRefresh: boolean = false): Promise<JwkKey[]> {
  const now = Date.now();
  if (!forceRefresh && cachedJwks && cachedJwks.expiresAt > now) {
    return cachedJwks.keys;
  }

  const res = await fetch(
    "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com",
    { signal: AbortSignal.timeout(5000) }
  );
  if (!res.ok) {
    throw new Error(`Failed to fetch Google JWKS: ${res.statusText}`);
  }

  const cacheControl = res.headers.get("cache-control") || "";
  const maxAgeMatch = cacheControl.match(/max-age=(\d+)/);
  const maxAgeSeconds = maxAgeMatch ? parseInt(maxAgeMatch[1], 10) : 3600;

  const data = (await res.json()) as JwksResponse;
  cachedJwks = {
    keys: data.keys,
    expiresAt: now + maxAgeSeconds * 1000,
  };

  return data.keys;
}

function base64UrlDecode(str: string): Uint8Array {
  let base64 = str.replace(/-/g, "+").replace(/_/g, "/");
  while (base64.length % 4) {
    base64 += "=";
  }
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function base64UrlDecodeJson<T = any>(str: string): T {
  const bytes = base64UrlDecode(str);
  const decoded = new TextDecoder().decode(bytes);
  return JSON.parse(decoded);
}

function base64UrlEncodeBytes(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlEncodeJson(obj: unknown): string {
  return base64UrlEncodeBytes(new TextEncoder().encode(JSON.stringify(obj)));
}

export function resolveStudentJwtSecret(env?: Partial<Env> | null): string {
  const candidates = [
    env?.STUDENT_JWT_SECRET,
    env?.TELEGRAM_WEBHOOK_SECRET,
    env?.TELEGRAM_BOT_TOKEN,
    env?.DIAGNOSTIC_KEY,
    env?.PREMIUM_WEBHOOK_SECRET,
  ];
  for (const raw of candidates) {
    if (typeof raw === "string" && raw.trim().length > 0) {
      return raw.trim();
    }
  }
  throw new Error("Student session signing secret is not configured");
}

export function hasStudentJwtSecret(env?: Partial<Env> | null): boolean {
  try {
    return resolveStudentJwtSecret(env).length > 0;
  } catch {
    return false;
  }
}

async function importStudentHmacKey(secret: string, usages: ("sign" | "verify")[]): Promise<CryptoKey> {
  // Domain-separate derived key bytes via SHA-256 so raw Worker secrets are never used directly as HMAC keys.
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(`eve-student-jwt-v1:${secret}`)
  );
  return crypto.subtle.importKey(
    "raw",
    digest,
    { name: "HMAC", hash: "SHA-256" },
    false,
    usages
  );
}

export async function signStudentSessionToken(
  params: { telegramUserId: string; displayName?: string },
  env?: Partial<Env> | null,
  ttlSeconds: number = 7 * 24 * 60 * 60
): Promise<{ token: string; uid: string; expiresAt: number; expiresInSeconds: number }> {
  const cleanTgId = String(params.telegramUserId || "").trim();
  if (!/^[a-zA-Z0-9_-]{1,32}$/.test(cleanTgId)) {
    throw new Error("Valid telegramUserId is required");
  }
  const secret = resolveStudentJwtSecret(env);
  const nowSec = Math.floor(Date.now() / 1000);
  const safeTtl = Math.max(60, Math.min(Math.floor(ttlSeconds || 604800), 30 * 24 * 60 * 60));
  const expSec = nowSec + safeTtl;
  const uid = `tg:${cleanTgId}`;
  const cleanDisplayName = String(params.displayName || "").trim().slice(0, 100) || "Student";

  const headerB64 = base64UrlEncodeJson({ alg: "HS256", typ: "JWT", ver: 1 });
  const payloadB64 = base64UrlEncodeJson({
    iss: "eve-worker-student",
    aud: "eve-student",
    sub: uid,
    uid,
    tgId: cleanTgId,
    displayName: cleanDisplayName,
    iat: nowSec,
    exp: expSec,
  });
  const signingInput = `${headerB64}.${payloadB64}`;
  const key = await importStudentHmacKey(secret, ["sign"]);
  const sigBuffer = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(signingInput));
  const sigB64 = base64UrlEncodeBytes(new Uint8Array(sigBuffer));
  return {
    token: `${signingInput}.${sigB64}`,
    uid,
    expiresAt: expSec * 1000,
    expiresInSeconds: safeTtl,
  };
}

export async function verifyStudentSessionToken(
  token: string,
  env?: Partial<Env> | null
): Promise<AuthUser> {
  const parts = String(token || "").split(".");
  if (parts.length !== 3) {
    throw new Error("Invalid student token format");
  }
  const [headerB64, payloadB64, signatureB64] = parts;
  const header = base64UrlDecodeJson<{ alg?: string; typ?: string }>(headerB64);
  if (header?.alg !== "HS256") {
    throw new Error(`Unsupported student token algorithm: ${header?.alg || "unknown"}`);
  }
  const secret = resolveStudentJwtSecret(env);
  const key = await importStudentHmacKey(secret, ["verify"]);
  const sigBytes = base64UrlDecode(signatureB64);
  const dataBytes = new TextEncoder().encode(`${headerB64}.${payloadB64}`);
  const ok = await crypto.subtle.verify("HMAC", key, sigBytes, dataBytes);
  if (!ok) {
    throw new Error("Invalid student token signature");
  }

  const payload = base64UrlDecodeJson<{
    iss?: string;
    aud?: string;
    sub?: string;
    uid?: string;
    tgId?: string;
    displayName?: string;
    iat?: number;
    exp?: number;
  }>(payloadB64);

  const nowSec = Math.floor(Date.now() / 1000);
  if (payload?.iss !== "eve-worker-student" || payload?.aud !== "eve-student") {
    throw new Error("Invalid student token issuer or audience");
  }
  if (!payload.tgId || !/^[a-zA-Z0-9_-]{1,32}$/.test(String(payload.tgId))) {
    throw new Error("Student token missing valid tgId");
  }
  const expectedUid = `tg:${payload.tgId}`;
  if (payload.sub !== expectedUid || payload.uid !== expectedUid) {
    throw new Error("Student token uid mismatch");
  }
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowSec) {
    throw new Error("Student token expired");
  }

  return {
    uid: expectedUid,
    email: "",
    displayName: String(payload.displayName || "Student").trim().slice(0, 100) || "Student",
    isAdmin: false,
    emailVerified: false,
    tokenType: "worker_student",
    telegramUserId: String(payload.tgId),
  };
}

export function peekJwtAlgorithm(token: string): string {
  try {
    const parts = String(token || "").split(".");
    if (parts.length !== 3) return "";
    const header = base64UrlDecodeJson<{ alg?: string }>(parts[0]);
    return typeof header?.alg === "string" ? header.alg : "";
  } catch {
    return "";
  }
}

const FIREBASE_CLOCK_SKEW_SECONDS = 60;

function parseFirebaseNumericClaim(value: unknown, claimName: string): number {
  if (typeof value !== "number" || !Number.isFinite(value) || value <= 0) {
    throw new Error(`Invalid or missing token ${claimName} claim`);
  }
  return value;
}

export async function verifyFirebaseIdToken(token: string, projectId: string): Promise<AuthUser> {
  if (typeof token !== "string") {
    throw new Error("Invalid token format");
  }
  const parts = token.split(".");
  if (parts.length !== 3) {
    throw new Error("Invalid token format");
  }

  const [headerB64, payloadB64, signatureB64] = parts;
  const header = base64UrlDecodeJson<{ kid?: unknown; alg?: unknown }>(headerB64);
  if (!header || typeof header !== "object" || Array.isArray(header)) {
    throw new Error("Invalid token header");
  }
  if (header.alg !== "RS256") {
    throw new Error(`Unsupported algorithm: ${String(header.alg || "unknown")}`);
  }
  if (typeof header.kid !== "string" || !header.kid.trim()) {
    throw new Error("Token header missing kid");
  }

  let jwks = await fetchGoogleJwks();
  let jwk = jwks.find((k) => k.kid === header.kid);
  if (!jwk) {
    jwks = await fetchGoogleJwks(true);
    jwk = jwks.find((k) => k.kid === header.kid);
  }
  if (!jwk) {
    throw new Error("Matching public key not found in Google JWKS");
  }

  // Import public key into Web Crypto API
  const cryptoKey = await crypto.subtle.importKey(
    "jwk",
    jwk,
    {
      name: "RSASSA-PKCS1-v1_5",
      hash: "SHA-256",
    },
    false,
    ["verify"]
  );

  const dataToVerify = new TextEncoder().encode(`${headerB64}.${payloadB64}`);
  const signature = base64UrlDecode(signatureB64);

  const isValid = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    cryptoKey,
    signature,
    dataToVerify
  );

  if (!isValid) {
    throw new Error("Token signature verification failed");
  }

  const payload = base64UrlDecodeJson<{
    iss?: unknown;
    aud?: unknown;
    sub?: unknown;
    exp?: unknown;
    iat?: unknown;
    auth_time?: unknown;
    email?: unknown;
    email_verified?: unknown;
    name?: unknown;
    firebase?: {
      identities?: {
        email?: unknown[];
      };
    };
  }>(payloadB64);

  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    throw new Error("Invalid token payload");
  }

  const nowSeconds = Math.floor(Date.now() / 1000);
  // Allow 60 seconds of clock skew tolerance across exp, iat, and auth_time.
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= 0) {
    throw new Error("Token expired or missing valid exp claim");
  }
  if (payload.exp <= nowSeconds - FIREBASE_CLOCK_SKEW_SECONDS) {
    throw new Error("Token expired");
  }

  const iat = parseFirebaseNumericClaim(payload.iat, "iat");
  if (iat > nowSeconds + FIREBASE_CLOCK_SKEW_SECONDS) {
    throw new Error("Token issued in the future (invalid iat claim)");
  }

  const authTime = parseFirebaseNumericClaim(payload.auth_time, "auth_time");
  if (authTime > nowSeconds + FIREBASE_CLOCK_SKEW_SECONDS) {
    throw new Error("Token authentication time is in the future (invalid auth_time claim)");
  }

  const configuredProjectId =
    typeof projectId === "string" && projectId.trim().length > 0
      ? projectId.trim()
      : "eve-fb0e3";
  if (/^\d+$/.test(configuredProjectId)) {
    throw new Error("Invalid Firebase project ID configuration");
  }

  if (typeof payload.aud !== "string" || payload.aud !== configuredProjectId) {
    throw new Error(`Invalid audience: expected ${configuredProjectId}, got ${String(payload.aud)}`);
  }

  const expectedIssuer = `https://securetoken.google.com/${configuredProjectId}`;
  if (typeof payload.iss !== "string" || payload.iss !== expectedIssuer) {
    throw new Error(`Invalid issuer: expected ${expectedIssuer}, got ${String(payload.iss)}`);
  }

  if (typeof payload.sub !== "string" || payload.sub.trim().length === 0) {
    throw new Error("Invalid subject in token");
  }

  const rawEmail =
    typeof payload.email === "string"
      ? payload.email
      : typeof payload.firebase?.identities?.email?.[0] === "string"
        ? payload.firebase.identities.email[0]
        : "";
  const email = rawEmail.toLowerCase().trim();

  const displayName =
    typeof payload.name === "string" && payload.name.length > 0
      ? payload.name
      : "Student";

  return {
    uid: payload.sub,
    email,
    displayName,
    emailVerified: payload.email_verified === true,
    isAdmin: false, // D1 membership, resolved by middleware, alone grants admin authority.
  };
}

export const ALL_ADMIN_RIGHTS = [
  "manage_exams",
  "manage_questions",
  "manage_generated_tests",
  "manage_syllabus",
  "manage_users",
  "manage_admins_rights",
  "manage_premium",
  "send_broadcasts",
  "moderate_feedback",
  "manage_config_maintenance",
  "manage_content",
  "view_analytics_logs",
  "export_data",
] as const;

export type AdminRight = (typeof ALL_ADMIN_RIGHTS)[number];

export function isOwnerEmail(
  email?: string | null,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): boolean {
  if (!email) return false;
  const ownerEmails = getOwnerEmails(env);
  if (ownerEmails.size === 0) return false;
  return ownerEmails.has(email.toLowerCase().trim());
}

export async function isUserAdmin(db: D1Database, email: string): Promise<boolean> {
  const cleanEmail = email.toLowerCase().trim();
  if (!cleanEmail) return false;

  const res = await db.prepare("SELECT 1 FROM admins WHERE LOWER(TRIM(email)) = ?")
    .bind(cleanEmail).first();
  return res !== null && res !== undefined;
}

export async function getAdminPermissions(
  db: D1Database,
  email?: string | null,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): Promise<{ isOwner: boolean; rights: AdminRight[]; customTitle: string | null } | null> {
  if (!email) return null;
  const normalized = email.toLowerCase().trim();

  try {
    // A rights record must never outlive the membership that authorizes it.
    const adminRow = await db
      .prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?")
      .bind(normalized)
      .first<{ email: string }>();
    if (!adminRow) return null;
    if (isOwnerEmail(normalized, env)) {
      return {
        isOwner: true,
        rights: [...ALL_ADMIN_RIGHTS],
        customTitle: "Owner",
      };
    }

    // Migration 0022 backfilled existing admins. Missing rights now grant none.
    const rightsRow = await db
      .prepare("SELECT rights, custom_title FROM admin_rights WHERE LOWER(TRIM(email)) = ?")
      .bind(normalized)
      .first<{ rights: string; custom_title?: string | null }>();

    if (rightsRow) {
      let parsed: AdminRight[] = [];
      try {
        const arr = JSON.parse(rightsRow.rights);
        if (Array.isArray(arr)) {
          parsed = arr.filter((r) => ALL_ADMIN_RIGHTS.includes(r as any)) as AdminRight[];
        }
      } catch {
        parsed = [];
      }
      return {
        isOwner: false,
        rights: parsed,
        customTitle: rightsRow.custom_title || "Admin",
      };
    }

    return { isOwner: false, rights: [], customTitle: "Admin" };
  } catch (_e) {
    return null;
  }
}

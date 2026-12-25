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

export const MIN_STUDENT_JWT_SECRET_LENGTH = 32;
export const STUDENT_JWT_VERSION = 2;
export const STUDENT_JWT_ISSUER = "eve-worker-student-v2";
export const STUDENT_JWT_AUDIENCE = "eve-student-app";
export const STUDENT_JWT_PURPOSE = "student_session";
export const STUDENT_JWT_PROOF_METHOD = "telegram_webapp_init_data";
export const STUDENT_JWT_MAX_TTL_SECONDS = 7 * 24 * 60 * 60;
const STUDENT_JWT_CLOCK_SKEW_SECONDS = 60;
const CANONICAL_TG_ID_PATTERN = /^[1-9]\d{0,15}$/;

const WEAK_SECRET_SUBSTRINGS = [
  "changeme",
  "change-me",
  "placeholder",
  "your-secret",
  "default-secret",
  "replace-me",
];

function isWeakStudentJwtSecret(secret: string): boolean {
  if (secret.length < MIN_STUDENT_JWT_SECRET_LENGTH) return true;
  if (/^(.)\1+$/.test(secret)) return true;
  const lower = secret.toLowerCase();
  return WEAK_SECRET_SUBSTRINGS.some((needle) => lower.includes(needle));
}

export function resolveStudentJwtSecret(env?: Partial<Env> | null): string {
  const raw = env?.STUDENT_JWT_SECRET;
  const secret = typeof raw === "string" ? raw.trim() : "";
  if (!secret) {
    throw new Error("Student session signing secret is not configured");
  }
  if (isWeakStudentJwtSecret(secret)) {
    throw new Error("Student session signing secret does not meet minimum strength requirements");
  }
  // Defense-in-depth: forbid reusing unrelated service/webhook credentials as STUDENT_JWT_SECRET.
  const forbiddenShared = [
    env?.TELEGRAM_WEBHOOK_SECRET,
    env?.TELEGRAM_BOT_TOKEN,
    env?.DIAGNOSTIC_KEY,
    env?.PREMIUM_WEBHOOK_SECRET,
    env?.EVE_MCP_SECRET,
  ];
  for (const other of forbiddenShared) {
    if (typeof other === "string" && other.trim().length > 0 && other.trim() === secret) {
      throw new Error("Student session signing secret must be dedicated and distinct from other secrets");
    }
  }
  return secret;
}

export function hasStudentJwtSecret(env?: Partial<Env> | null): boolean {
  try {
    return resolveStudentJwtSecret(env).length >= MIN_STUDENT_JWT_SECRET_LENGTH;
  } catch {
    return false;
  }
}

async function importStudentHmacKey(secret: string, usages: ("sign" | "verify")[]): Promise<CryptoKey> {
  // Domain-separate v2 key bytes via SHA-256 so raw secrets are never used directly
  // and legacy v1 unverified student JWTs fail signature verification immediately.
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(`eve-student-jwt-v2:${secret}`)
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
  params: { telegramUserId: string; displayName?: string; proofAuthDate?: number; proofMethod?: string },
  env?: Partial<Env> | null,
  ttlSeconds: number = STUDENT_JWT_MAX_TTL_SECONDS
): Promise<{ token: string; uid: string; expiresAt: number; expiresInSeconds: number }> {
  const cleanTgId = String(params.telegramUserId || "").trim();
  if (!CANONICAL_TG_ID_PATTERN.test(cleanTgId)) {
    throw new Error("Valid canonical numeric telegramUserId is required");
  }
  const secret = resolveStudentJwtSecret(env);
  const nowSec = Math.floor(Date.now() / 1000);
  const safeTtl = Math.max(60, Math.min(Math.floor(ttlSeconds || STUDENT_JWT_MAX_TTL_SECONDS), STUDENT_JWT_MAX_TTL_SECONDS));
  const expSec = nowSec + safeTtl;
  const uid = `tg:${cleanTgId}`;
  const cleanDisplayName = String(params.displayName || "").trim().slice(0, 100) || "Student";
  const proofAuthDate =
    typeof params.proofAuthDate === "number" && Number.isSafeInteger(params.proofAuthDate) && params.proofAuthDate > 0
      ? params.proofAuthDate
      : nowSec;
  const proofMethod = STUDENT_JWT_PROOF_METHOD;

  const headerB64 = base64UrlEncodeJson({ alg: "HS256", typ: "JWT", ver: STUDENT_JWT_VERSION });
  const payloadB64 = base64UrlEncodeJson({
    iss: STUDENT_JWT_ISSUER,
    aud: STUDENT_JWT_AUDIENCE,
    purpose: STUDENT_JWT_PURPOSE,
    proofMethod,
    proofAuthDate,
    jti: crypto.randomUUID(),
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
  if (typeof token !== "string") {
    throw new Error("Invalid student token format");
  }
  const parts = token.split(".");
  if (parts.length !== 3 || !parts[0] || !parts[1] || !parts[2]) {
    throw new Error("Invalid student token format");
  }
  const [headerB64, payloadB64, signatureB64] = parts;
  const header = base64UrlDecodeJson<{ alg?: unknown; typ?: unknown; ver?: unknown }>(headerB64);
  if (!header || typeof header !== "object" || Array.isArray(header)) {
    throw new Error("Invalid student token header");
  }
  if (header.alg !== "HS256" || header.typ !== "JWT" || header.ver !== STUDENT_JWT_VERSION) {
    throw new Error("Unsupported or deprecated student token version");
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
    iss?: unknown;
    aud?: unknown;
    purpose?: unknown;
    proofMethod?: unknown;
    proofAuthDate?: unknown;
    jti?: unknown;
    sub?: unknown;
    uid?: unknown;
    tgId?: unknown;
    displayName?: unknown;
    iat?: unknown;
    exp?: unknown;
  }>(payloadB64);
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    throw new Error("Invalid student token payload");
  }

  const nowSec = Math.floor(Date.now() / 1000);
  if (payload.iss !== STUDENT_JWT_ISSUER || payload.aud !== STUDENT_JWT_AUDIENCE) {
    throw new Error("Invalid student token issuer or audience");
  }
  if (payload.purpose !== STUDENT_JWT_PURPOSE || payload.proofMethod !== STUDENT_JWT_PROOF_METHOD) {
    throw new Error("Invalid student token purpose or proof method");
  }
  if (typeof payload.proofAuthDate !== "number" || !Number.isSafeInteger(payload.proofAuthDate) || payload.proofAuthDate <= 0) {
    throw new Error("Student token missing verified proofAuthDate");
  }
  if (typeof payload.tgId !== "string" || !CANONICAL_TG_ID_PATTERN.test(payload.tgId)) {
    throw new Error("Student token missing canonical numeric tgId");
  }
  const expectedUid = `tg:${payload.tgId}`;
  if (payload.sub !== expectedUid || payload.uid !== expectedUid) {
    throw new Error("Student token uid mismatch");
  }
  if (typeof payload.iat !== "number" || !Number.isFinite(payload.iat) || payload.iat <= 0 || payload.iat > nowSec + STUDENT_JWT_CLOCK_SKEW_SECONDS) {
    throw new Error("Invalid student token iat claim");
  }
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowSec) {
    throw new Error("Student token expired");
  }
  if (payload.exp <= payload.iat || payload.exp - payload.iat > STUDENT_JWT_MAX_TTL_SECONDS + STUDENT_JWT_CLOCK_SKEW_SECONDS) {
    throw new Error("Student token lifetime exceeds policy");
  }

  return {
    uid: expectedUid,
    email: "",
    displayName: String(payload.displayName || "Student").trim().slice(0, 100) || "Student",
    isAdmin: false,
    emailVerified: false,
    tokenType: "worker_student",
    telegramUserId: payload.tgId,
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

  const configuredProjectId = typeof projectId === "string" ? projectId.trim() : "";
  if (!configuredProjectId || /^\d+$/.test(configuredProjectId)) {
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

export interface AdminRolePresetDefinition {
  id: string;
  title: string;
  ownerOnly: boolean;
  rights: AdminRight[];
}

export const ADMIN_ROLE_PRESETS: readonly AdminRolePresetDefinition[] = [
  {
    id: "content_exam_manager",
    title: "Content & Exam Manager",
    ownerOnly: false,
    rights: ["manage_exams", "manage_questions", "manage_generated_tests", "manage_syllabus", "manage_content"],
  },
  {
    id: "community_manager",
    title: "Community Manager",
    ownerOnly: false,
    rights: ["send_broadcasts", "moderate_feedback", "manage_content"],
  },
  {
    id: "support_moderator",
    title: "Support / Moderator",
    ownerOnly: false,
    rights: ["manage_users", "moderate_feedback", "view_analytics_logs"],
  },
  {
    id: "full_admin",
    title: "Full Admin",
    ownerOnly: true,
    rights: [...ALL_ADMIN_RIGHTS],
  },
] as const;

export function isOwnerEmail(
  email?: string | null,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): boolean {
  if (!email) return false;
  const ownerEmails = getOwnerEmails(env);
  if (ownerEmails.size === 0) return false;
  return ownerEmails.has(email.toLowerCase().trim());
}

interface AdminMembershipRow {
  email: string;
  is_owner: number;
  expires_at: number;
  is_suspended: number;
}

async function readAdminMembershipRow(
  db: D1Database,
  cleanEmail: string
): Promise<AdminMembershipRow | null> {
  try {
    const row = await db
      .prepare(
        `SELECT email,
                COALESCE(is_owner, 0) AS is_owner,
                COALESCE(expires_at, 0) AS expires_at,
                COALESCE(is_suspended, 0) AS is_suspended
         FROM admins
         WHERE LOWER(TRIM(email)) = ?`
      )
      .bind(cleanEmail)
      .first<AdminMembershipRow>();
    return row || null;
  } catch (err: any) {
    if (!/no such column/i.test(String(err?.message || err))) {
      throw err;
    }
    const row = await db
      .prepare("SELECT email FROM admins WHERE LOWER(TRIM(email)) = ?")
      .bind(cleanEmail)
      .first<{ email: string }>();
    if (!row) return null;
    return { email: row.email, is_owner: 0, expires_at: 0, is_suspended: 0 };
  }
}

async function hasAnyActiveDbOwner(db: D1Database, now: number = Date.now()): Promise<boolean> {
  try {
    const row = await db
      .prepare(
        `SELECT 1 FROM admins
         WHERE COALESCE(is_owner, 0) = 1
           AND COALESCE(is_suspended, 0) = 0
           AND (COALESCE(expires_at, 0) = 0 OR expires_at > ?)
         LIMIT 1`
      )
      .bind(now)
      .first();
    return Boolean(row);
  } catch (err: any) {
    if (!/no such column/i.test(String(err?.message || err))) {
      throw err;
    }
    const fallbackRow = await db.prepare("SELECT 1 FROM admins LIMIT 1").first();
    return Boolean(fallbackRow);
  }
}

function isAdminMembershipActive(row: AdminMembershipRow | null | undefined, now: number = Date.now()): boolean {
  if (!row) return false;
  if (Number(row.is_suspended || 0) === 1) return false;
  const exp = Number(row.expires_at || 0);
  if (exp > 0 && exp <= now) return false;
  return true;
}

export async function isUserAdmin(
  db: D1Database,
  email: string,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): Promise<boolean> {
  const cleanEmail = email.toLowerCase().trim();
  if (!cleanEmail) return false;

  const now = Date.now();
  const row = await readAdminMembershipRow(db, cleanEmail);
  if (row) {
    return isAdminMembershipActive(row, now);
  }
  if (env && isOwnerEmail(cleanEmail, env) && !(await hasAnyActiveDbOwner(db, now))) {
    return true;
  }
  return false;
}

export async function getAdminPermissions(
  db: D1Database,
  email?: string | null,
  env?: Pick<Env, "OWNER_EMAILS"> | null
): Promise<{ isOwner: boolean; rights: AdminRight[]; customTitle: string | null } | null> {
  if (!email) return null;
  const normalized = email.toLowerCase().trim();
  if (!normalized) return null;

  const now = Date.now();
  try {
    // A rights record must never outlive the active, unsuspended, unexpired membership that authorizes it.
    const adminRow = await readAdminMembershipRow(db, normalized);
    if (!adminRow) {
      if (env && isOwnerEmail(normalized, env) && !(await hasAnyActiveDbOwner(db, now))) {
        return {
          isOwner: true,
          rights: [...ALL_ADMIN_RIGHTS],
          customTitle: "Owner",
        };
      }
      return null;
    }
    if (!isAdminMembershipActive(adminRow, now)) {
      return null;
    }
    if (Number(adminRow.is_owner || 0) === 1 || isOwnerEmail(normalized, env)) {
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

// ============================================================================
// EVE Remote MCP — OAuth 2.1 + PKCE (S256) + Dynamic Client Registration
// Compatible with Google Gemini Apps Developer Mode / Connected Apps
// ============================================================================

import { Context, Hono, Next } from "hono";
import { getAdminPermissions, verifyFirebaseIdToken } from "../auth";
import { checkRateLimit } from "../middleware/rateLimiter";
import { AuthUser, Env } from "../types";

export const MCP_OAUTH_SCOPES = ["mcp:exams.read", "mcp:tests.draft", "mcp:admin.write"] as const;
export type McpOAuthScope = (typeof MCP_OAUTH_SCOPES)[number];
export const DEFAULT_MCP_OAUTH_SCOPE = "mcp:exams.read mcp:tests.draft mcp:admin.write";

const ACCESS_TOKEN_TTL_MS = 3600 * 1000; // 1 hour
const REFRESH_TOKEN_TTL_MS = 30 * 24 * 3600 * 1000; // 30 days
const AUTH_CODE_TTL_MS = 5 * 60 * 1000; // 5 minutes
const CSRF_TTL_MS = 15 * 60 * 1000; // 15 minutes
const CSRF_COOKIE_NAME = "eve_mcp_oauth_csrf";

// Per-IP D1 rate limits (60-second window) for public OAuth endpoints.
// Sized to allow legitimate Gemini DCR, authorization, and refresh traffic
// while protecting against registration spam and brute-force attacks.
export const OAUTH_RATE_LIMITS = {
  register: { limit: 15, windowSeconds: 60 },
  authorize: { limit: 30, windowSeconds: 60 },
  token: { limit: 60, windowSeconds: 60 },
  revoke: { limit: 30, windowSeconds: 60 },
} as const;

const ALLOWED_GOOGLE_REDIRECT_HOSTS = new Set([
  "oauth-redirect.googleusercontent.com",
  "oauth-redirect-sandbox.googleusercontent.com",
  "oauth-redirect-test.googleusercontent.com",
]);

type OAuthContext = Context<{ Bindings: Env; Variables: { user: AuthUser } }>;

interface OAuthClientRow {
  client_id: string;
  client_name: string;
  client_secret_hash: string | null;
  redirect_uris_json: string;
  grant_types_json: string;
  response_types_json: string;
  token_endpoint_auth_method: string;
  scope: string;
  created_at: number;
  revoked_at: number | null;
}

interface OAuthCodeRow {
  code_hash: string;
  client_id: string;
  user_uid: string;
  user_email: string;
  redirect_uri: string;
  scope: string;
  resource: string;
  code_challenge: string;
  code_challenge_method: string;
  expires_at: number;
  used_at: number | null;
  created_at: number;
}

interface OAuthTokenRow {
  id: string;
  token_family_id: string;
  client_id: string;
  user_uid: string;
  user_email: string;
  scope: string;
  resource: string;
  access_token_hash: string;
  refresh_token_hash: string | null;
  access_expires_at: number;
  refresh_expires_at: number;
  rotated_at: number | null;
  revoked_at: number | null;
  created_at: number;
}

export interface VerifiedMcpOAuthToken {
  ok: true;
  userUid: string;
  userEmail: string;
  clientId: string;
  scopes: Set<string>;
}

export interface FailedMcpOAuthToken {
  ok: false;
  status: 401 | 403 | 503;
  error: string;
  oauthError?: "invalid_token" | "insufficient_scope";
}

function base64UrlEncode(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export async function sha256Base64Url(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return base64UrlEncode(new Uint8Array(digest));
}

export function timingSafeEqualStrings(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

export function generateOpaqueToken(prefix: string, byteLength: number = 32): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  return `${prefix}${base64UrlEncode(bytes)}`;
}

export function getRequestOrigin(requestUrl: string): string {
  return new URL(requestUrl).origin;
}

export function getProtectedResourceUrl(origin: string): string {
  return `${origin}/mcp`;
}

export function getProtectedResourceMetadataUrl(origin: string): string {
  return `${origin}/.well-known/oauth-protected-resource/mcp`;
}

export function isAllowedGoogleRedirectUri(rawUri: string): boolean {
  if (typeof rawUri !== "string") return false;
  const trimmed = rawUri.trim();
  if (!trimmed || trimmed.length > 1024 || trimmed.includes("*")) return false;
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return false;
  }
  if (parsed.protocol !== "https:") return false;
  if (parsed.username || parsed.password || parsed.port || parsed.hash) return false;

  const host = parsed.hostname.toLowerCase();
  if (ALLOWED_GOOGLE_REDIRECT_HOSTS.has(host)) {
    return (
      (parsed.pathname.startsWith("/r/") && parsed.pathname.length > 3) ||
      (parsed.pathname.startsWith("/a/") && parsed.pathname.length > 3)
    );
  }
  if (host === "vertexaisearch.cloud.google.com") {
    return parsed.pathname === "/oauth-redirect" || parsed.pathname.startsWith("/oauth-redirect/");
  }
  return false;
}

export function parseAndValidateScopes(
  rawScope: string | undefined | null,
  allowedScopes: readonly string[] = MCP_OAUTH_SCOPES
): { ok: true; scopes: string[]; scopeString: string } | { ok: false; error: string } {
  const trimmed = typeof rawScope === "string" ? rawScope.trim() : "";
  if (!trimmed) {
    const defaults = [...allowedScopes];
    return { ok: true, scopes: defaults, scopeString: defaults.join(" ") };
  }
  const requested = Array.from(new Set(trimmed.split(/\s+/).filter(Boolean)));
  if (requested.length === 0) {
    const defaults = [...allowedScopes];
    return { ok: true, scopes: defaults, scopeString: defaults.join(" ") };
  }
  for (const s of requested) {
    if (!allowedScopes.includes(s)) {
      return { ok: false, error: `Unsupported or unauthorized scope: ${s}` };
    }
  }
  return { ok: true, scopes: requested, scopeString: requested.join(" ") };
}

function isValidResourceIndicator(rawResource: string | undefined | null, origin: string): boolean {
  if (!rawResource) return true;
  const trimmed = rawResource.trim().replace(/\/+$/, "");
  const expectedMcp = getProtectedResourceUrl(origin);
  return trimmed === expectedMcp || trimmed === origin;
}

export async function verifyAdminRightsForScopes(
  db: D1Database,
  email: string,
  env: Env,
  scopes: string[]
): Promise<{ ok: true; isOwner: boolean; rights: string[] } | { ok: false; error: string }> {
  const perms = await getAdminPermissions(db, email, env);
  if (!perms) {
    return { ok: false, error: "EVE admin membership is required to grant MCP access." };
  }
  if (perms.isOwner) {
    return { ok: true, isOwner: true, rights: perms.rights };
  }
  const needsRead = scopes.includes("mcp:exams.read");
  const needsDraft = scopes.includes("mcp:tests.draft");
  const needsAdminWrite = scopes.includes("mcp:admin.write");
  if (needsRead && !perms.rights.includes("manage_exams") && !perms.rights.includes("manage_generated_tests")) {
    return { ok: false, error: "Missing required EVE admin right: manage_exams or manage_generated_tests." };
  }
  if (needsDraft && !perms.rights.includes("manage_generated_tests")) {
    return { ok: false, error: "Missing required EVE admin right: manage_generated_tests." };
  }
  if (
    needsAdminWrite &&
    (!perms.rights.includes("manage_exams") ||
      !perms.rights.includes("manage_generated_tests") ||
      !perms.rights.includes("manage_questions") ||
      !perms.rights.includes("moderate_feedback"))
  ) {
    return {
      ok: false,
      error:
        "Missing required EVE admin rights for mcp:admin.write (requires owner or manage_exams, manage_generated_tests, manage_questions, moderate_feedback).",
    };
  }
  return { ok: true, isOwner: false, rights: perms.rights };
}

/**
 * Checks whether a user account is disabled in D1.
 * Accounts without a `users` profile row are treated as not disabled (`false`).
 * Any database lookup error is propagated so callers fail closed.
 */
export async function isUserDisabled(db: D1Database, uid: string): Promise<boolean> {
  const row = await db
    .prepare("SELECT disabled FROM users WHERE id = ?")
    .bind(uid)
    .first<{ disabled?: number | null }>();
  if (!row) {
    return false;
  }
  return Number(row.disabled) === 1;
}

/**
 * Resolves the HMAC secret for OAuth authorization CSRF tokens.
 * Only accepts dedicated MCP_OAUTH_CSRF_SECRET or the strong EVE_MCP_SECRET.
 * Fails closed (returns null) if neither is configured; never falls back to public or unrelated values.
 */
export function resolveCsrfSecret(
  env: Pick<Env, "MCP_OAUTH_CSRF_SECRET" | "EVE_MCP_SECRET">
): string | null {
  const dedicated = typeof env.MCP_OAUTH_CSRF_SECRET === "string" ? env.MCP_OAUTH_CSRF_SECRET.trim() : "";
  if (dedicated) return dedicated;
  const mcpSecret = typeof env.EVE_MCP_SECRET === "string" ? env.EVE_MCP_SECRET.trim() : "";
  if (mcpSecret) return mcpSecret;
  return null;
}

async function signCsrfToken(secret: string, nonce: string, issuedAt: number): Promise<string> {
  const payload = `${nonce}.${issuedAt}`;
  const key = await crypto.subtle.importKey(
    "raw",
    await crypto.subtle.digest("SHA-256", new TextEncoder().encode(`eve-mcp-csrf-v1:${secret}`)),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(payload));
  return `${payload}.${base64UrlEncode(new Uint8Array(sig))}`;
}

async function verifyCsrfToken(secret: string, token: string, cookieValue: string | null): Promise<boolean> {
  if (!token || !cookieValue || !timingSafeEqualStrings(token, cookieValue)) {
    return false;
  }
  const parts = token.split(".");
  if (parts.length !== 3) return false;
  const [nonce, issuedAtStr] = parts;
  const issuedAt = Number(issuedAtStr);
  if (!nonce || !Number.isFinite(issuedAt) || Date.now() - issuedAt > CSRF_TTL_MS || issuedAt > Date.now() + 60_000) {
    return false;
  }
  const expected = await signCsrfToken(secret, nonce, issuedAt);
  return timingSafeEqualStrings(token, expected);
}

function getCookie(request: Request, name: string): string | null {
  const raw = request.headers.get("Cookie") || "";
  for (const part of raw.split(";")) {
    const idx = part.indexOf("=");
    if (idx <= 0) continue;
    const k = part.slice(0, idx).trim();
    if (k === name) {
      return decodeURIComponent(part.slice(idx + 1).trim());
    }
  }
  return null;
}

function getClientIp(c: OAuthContext): string {
  const cfIp = c.req.header("cf-connecting-ip");
  if (cfIp && cfIp.trim()) return cfIp.trim();
  const xff = c.req.header("x-forwarded-for");
  if (xff && xff.trim()) {
    const first = xff.split(",")[0].trim();
    if (first) return first;
  }
  return "unknown";
}

function oauthIpRateLimit(bucket: keyof typeof OAUTH_RATE_LIMITS) {
  const { limit, windowSeconds } = OAUTH_RATE_LIMITS[bucket];
  return async (c: OAuthContext, next: Next) => {
    if (!c.env.DB) {
      return oauthJsonError(503, "temporarily_unavailable", "Request protection is temporarily unavailable. Please retry.");
    }
    const ip = getClientIp(c);
    const key = `oauth:${bucket}:ip:${ip}`;
    try {
      const { limited, retryAfter } = await checkRateLimit(c.env.DB, key, limit, windowSeconds);
      if (limited) {
        return oauthJsonError(
          429,
          "temporarily_unavailable",
          "Too many OAuth requests. Please wait before retrying.",
          { "Retry-After": String(retryAfter) }
        );
      }
    } catch {
      return oauthJsonError(503, "temporarily_unavailable", "Request protection is temporarily unavailable. Please retry.");
    }
    return next();
  };
}

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function resolveFirebaseWebApiKey(env: Env): string {
  return typeof env.FIREBASE_WEB_API_KEY === "string" ? env.FIREBASE_WEB_API_KEY.trim() : "";
}

function renderAuthorizeHtml(params: {
  clientName: string;
  redirectHost: string;
  redirectUri: string;
  clientId: string;
  responseType: string;
  state: string;
  codeChallenge: string;
  codeChallengeMethod: string;
  scope: string;
  resource: string;
  csrfToken: string;
  projectId: string;
  firebaseApiKey: string;
  errorMessage?: string;
}): string {
  const scopeList = params.scope.split(/\s+/).filter(Boolean);
  const scopeDescriptions: Record<string, string> = {
    "mcp:exams.read": "Read EVE exam list, prompts, syllabus, tests, stats, and student question reports",
    "mcp:tests.draft": "Upload AI-generated mock tests (saved as Drafts unless exam publish_mode is live)",
    "mcp:admin.write": "Publish/unpublish/delete tests, edit exam prompts/syllabus/topics/questions, and resolve reports",
  };
  const scopeItemsHtml = scopeList
    .map(
      (s) =>
        `<li><strong><code>${escapeHtml(s)}</code></strong> — ${escapeHtml(
          scopeDescriptions[s] || "Access authorized MCP capability"
        )}</li>`
    )
    .join("");

  const firebaseAvailable = Boolean(params.firebaseApiKey && params.projectId);

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Authorize EVE MCP Access</title>
  <style>
    :root { color-scheme: light dark; }
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; margin: 0; padding: 24px 16px; background: #0f172a; color: #e2e8f0; display: flex; justify-content: center; }
    .card { max-width: 460px; width: 100%; background: #1e293b; border: 1px solid #334155; border-radius: 14px; padding: 24px; box-shadow: 0 12px 32px rgba(0,0,0,0.35); }
    h1 { font-size: 20px; margin: 0 0 8px; color: #f8fafc; }
    p { font-size: 14px; line-height: 1.5; color: #cbd5e1; margin: 0 0 14px; }
    .badge { display: inline-block; background: #1d4ed8; color: #eff6ff; font-size: 12px; font-weight: 600; padding: 3px 10px; border-radius: 999px; margin-bottom: 12px; }
    .box { background: #0f172a; border: 1px solid #334155; border-radius: 10px; padding: 12px 14px; margin: 14px 0; }
    ul { margin: 8px 0 0; padding-left: 18px; font-size: 13px; color: #cbd5e1; }
    li { margin-bottom: 6px; }
    .btn { width: 100%; border: 0; border-radius: 10px; padding: 11px 16px; font-size: 14px; font-weight: 600; cursor: pointer; margin-top: 8px; }
    .btn-primary { background: #2563eb; color: #fff; }
    .btn-primary:disabled { opacity: 0.45; cursor: not-allowed; }
    .btn-google { background: #f8fafc; color: #0f172a; }
    .btn-secondary { background: #334155; color: #e2e8f0; }
    .error { background: #450a0a; border: 1px solid #dc2626; color: #fecaca; border-radius: 10px; padding: 10px 12px; font-size: 13px; margin-bottom: 14px; }
    .status { font-size: 13px; color: #86efac; margin: 10px 0; }
    input[type="email"], input[type="password"] { width: 100%; box-sizing: border-box; padding: 10px 12px; border-radius: 8px; border: 1px solid #475569; background: #0f172a; color: #f8fafc; margin-bottom: 8px; font-size: 14px; }
    .muted { font-size: 12px; color: #94a3b8; }
    .hidden { display: none; }
  </style>
</head>
<body>
  <main class="card">
    <span class="badge">EVE Admin OAuth 2.1</span>
    <h1>Authorize ${escapeHtml(params.clientName)}</h1>
    <p>An external MCP client is requesting permission to connect to your EVE Remote MCP Server and redirect back to <strong>${escapeHtml(params.redirectHost)}</strong>.</p>
    ${params.errorMessage ? `<div class="error" id="server-error">${escapeHtml(params.errorMessage)}</div>` : ""}
    <div id="client-error" class="error hidden"></div>

    <div class="box">
      <div style="font-size:12px;text-transform:uppercase;letter-spacing:.04em;color:#94a3b8;">Requested Permissions</div>
      <ul>${scopeItemsHtml}</ul>
    </div>

    <div id="auth-section" class="box">
      <div style="font-size:13px;font-weight:600;margin-bottom:8px;">Step 1: Verify EVE Admin Identity</div>
      ${
        firebaseAvailable
          ? `<button type="button" id="google-signin-btn" class="btn btn-google">Sign in with Google (Firebase Admin)</button>
             <div style="margin-top:10px;">
               <a href="#" id="toggle-email-btn" class="muted">Or sign in with Admin Email &amp; Password</a>
             </div>
             <div id="email-signin-box" class="hidden" style="margin-top:10px;">
               <input type="email" id="admin-email" placeholder="Admin email" autocomplete="email" />
               <input type="password" id="admin-password" placeholder="Password" autocomplete="current-password" />
               <button type="button" id="email-signin-btn" class="btn btn-secondary">Sign in with Email</button>
             </div>`
          : `<div class="error">Firebase Web Client configuration is unavailable on this server.</div>`
      }
      <div id="signed-in-status" class="status hidden"></div>
    </div>

    <form method="POST" action="/oauth/authorize" id="consent-form">
      <input type="hidden" name="client_id" value="${escapeHtml(params.clientId)}" />
      <input type="hidden" name="redirect_uri" value="${escapeHtml(params.redirectUri)}" />
      <input type="hidden" name="response_type" value="${escapeHtml(params.responseType)}" />
      <input type="hidden" name="state" value="${escapeHtml(params.state)}" />
      <input type="hidden" name="code_challenge" value="${escapeHtml(params.codeChallenge)}" />
      <input type="hidden" name="code_challenge_method" value="${escapeHtml(params.codeChallengeMethod)}" />
      <input type="hidden" name="scope" value="${escapeHtml(params.scope)}" />
      <input type="hidden" name="resource" value="${escapeHtml(params.resource)}" />
      <input type="hidden" name="csrf_token" value="${escapeHtml(params.csrfToken)}" />
      <input type="hidden" name="firebase_id_token" id="firebase_id_token" value="" />
      <button type="submit" name="action" value="approve" id="approve-btn" class="btn btn-primary" disabled>Approve &amp; Connect</button>
      <button type="submit" name="action" value="deny" class="btn btn-secondary">Deny</button>
    </form>
  </main>

  ${
    firebaseAvailable
      ? `<script src="https://www.gstatic.com/firebasejs/10.14.1/firebase-app-compat.js"></script>
  <script src="https://www.gstatic.com/firebasejs/10.14.1/firebase-auth-compat.js"></script>
  <script>
    (function () {
      var errEl = document.getElementById("client-error");
      var statusEl = document.getElementById("signed-in-status");
      var tokenInput = document.getElementById("firebase_id_token");
      var approveBtn = document.getElementById("approve-btn");
      function showError(msg) {
        errEl.textContent = msg;
        errEl.classList.remove("hidden");
      }
      function clearError() {
        errEl.textContent = "";
        errEl.classList.add("hidden");
      }
      firebase.initializeApp({
        apiKey: ${JSON.stringify(params.firebaseApiKey)},
        authDomain: ${JSON.stringify(`${params.projectId}.firebaseapp.com`)},
        projectId: ${JSON.stringify(params.projectId)}
      });
      var auth = firebase.auth();
      auth.onAuthStateChanged(function (user) {
        if (user) {
          user.getIdToken(true).then(function (idToken) {
            tokenInput.value = idToken;
            approveBtn.disabled = false;
            statusEl.textContent = "Signed in as " + (user.email || user.uid);
            statusEl.classList.remove("hidden");
          }).catch(function (err) {
            showError("Failed to read Firebase ID token: " + (err && err.message ? err.message : String(err)));
          });
        } else {
          tokenInput.value = "";
          approveBtn.disabled = true;
          statusEl.classList.add("hidden");
        }
      });
      document.getElementById("google-signin-btn").addEventListener("click", function () {
        clearError();
        var provider = new firebase.auth.GoogleAuthProvider();
        provider.setCustomParameters({ prompt: "select_account" });
        auth.signInWithPopup(provider).catch(function (err) {
          if (err && err.code === "auth/unauthorized-domain") {
            showError("Add " + window.location.hostname + " to Firebase Authentication Authorized Domains in Firebase Console.");
          } else {
            showError((err && err.message) ? err.message : "Google sign-in failed.");
          }
        });
      });
      document.getElementById("toggle-email-btn").addEventListener("click", function (e) {
        e.preventDefault();
        document.getElementById("email-signin-box").classList.toggle("hidden");
      });
      document.getElementById("email-signin-btn").addEventListener("click", function () {
        clearError();
        var email = document.getElementById("admin-email").value.trim();
        var pass = document.getElementById("admin-password").value;
        auth.signInWithEmailAndPassword(email, pass).catch(function (err) {
          showError((err && err.message) ? err.message : "Email sign-in failed.");
        });
      });
    })();
  </script>`
      : ""
  }
</body>
</html>`;
}

function redirectWithOAuthError(
  redirectUri: string,
  state: string,
  error: string,
  description: string,
  issuer: string
): Response {
  const url = new URL(redirectUri);
  url.searchParams.set("error", error);
  url.searchParams.set("error_description", description);
  if (state) url.searchParams.set("state", state);
  url.searchParams.set("iss", issuer);
  return new Response(null, {
    status: 302,
    headers: {
      Location: url.toString(),
      "Cache-Control": "no-store",
    },
  });
}

function oauthJsonError(
  status: 400 | 401 | 403 | 429 | 503,
  error: string,
  errorDescription: string,
  extraHeaders: Record<string, string> = {}
): Response {
  return new Response(
    JSON.stringify({
      error,
      error_description: errorDescription,
    }),
    {
      status,
      headers: {
        "Content-Type": "application/json; charset=UTF-8",
        "Cache-Control": "no-store",
        Pragma: "no-cache",
        ...extraHeaders,
      },
    }
  );
}

async function parseTokenOrRevokeParams(request: Request): Promise<Record<string, string>> {
  const contentType = (request.headers.get("Content-Type") || "").toLowerCase();
  if (contentType.includes("application/json")) {
    const json = await request.json().catch(() => null);
    if (!json || typeof json !== "object" || Array.isArray(json)) return {};
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(json)) {
      if (typeof v === "string") out[k] = v;
    }
    return out;
  }
  const text = await request.text();
  const params = new URLSearchParams(text);
  const out: Record<string, string> = {};
  params.forEach((v, k) => {
    out[k] = v;
  });
  return out;
}

function parseBasicAuthHeader(request: Request): { clientId: string; clientSecret: string } | null {
  const authHeader = request.headers.get("Authorization") || "";
  const match = authHeader.match(/^Basic\s+(.+)$/i);
  if (!match) return null;
  try {
    const decoded = atob(match[1].trim());
    const idx = decoded.indexOf(":");
    if (idx < 0) return null;
    return {
      clientId: decodeURIComponent(decoded.slice(0, idx)),
      clientSecret: decodeURIComponent(decoded.slice(idx + 1)),
    };
  } catch {
    return null;
  }
}

async function authenticateOAuthClient(
  db: D1Database,
  request: Request,
  body: Record<string, string>
): Promise<
  | { ok: true; client: OAuthClientRow }
  | { ok: false; status: 400 | 401; error: string; description: string }
> {
  const basic = parseBasicAuthHeader(request);
  const clientId = (basic?.clientId || body.client_id || "").trim();
  const clientSecret = basic ? basic.clientSecret : (body.client_secret || "");

  if (!clientId) {
    return { ok: false, status: 400, error: "invalid_client", description: "client_id is required." };
  }

  const client = await db
    .prepare("SELECT * FROM mcp_oauth_clients WHERE client_id = ? AND revoked_at IS NULL")
    .bind(clientId)
    .first<OAuthClientRow>();

  if (!client) {
    return { ok: false, status: 401, error: "invalid_client", description: "Unknown or revoked client_id." };
  }

  if (client.token_endpoint_auth_method === "none") {
    if (basic && basic.clientSecret) {
      return { ok: false, status: 401, error: "invalid_client", description: "Unexpected client_secret for public client." };
    }
    return { ok: true, client };
  }

  if (!client.client_secret_hash || !clientSecret) {
    return { ok: false, status: 401, error: "invalid_client", description: "Client authentication failed." };
  }

  const providedHash = await sha256Hex(clientSecret);
  if (!timingSafeEqualStrings(providedHash, client.client_secret_hash)) {
    return { ok: false, status: 401, error: "invalid_client", description: "Invalid client credentials." };
  }

  return { ok: true, client };
}

export async function verifyMcpOAuthAccessToken(
  token: string,
  requestUrl: string,
  env: Env
): Promise<VerifiedMcpOAuthToken | FailedMcpOAuthToken> {
  if (!env.DB) {
    return { ok: false, status: 503, error: "OAuth token store unavailable." };
  }

  const tokenHash = await sha256Hex(token);
  const row = await env.DB
    .prepare("SELECT * FROM mcp_oauth_tokens WHERE access_token_hash = ?")
    .bind(tokenHash)
    .first<OAuthTokenRow>();

  if (!row || row.revoked_at !== null) {
    return { ok: false, status: 401, oauthError: "invalid_token", error: "Invalid or revoked OAuth access token." };
  }

  const now = Date.now();
  if (row.access_expires_at <= now) {
    return { ok: false, status: 401, oauthError: "invalid_token", error: "OAuth access token expired." };
  }

  const origin = getRequestOrigin(requestUrl);
  const expectedResource = getProtectedResourceUrl(origin);
  if (row.resource && row.resource !== expectedResource && row.resource !== origin) {
    return { ok: false, status: 401, oauthError: "invalid_token", error: "OAuth token audience/resource mismatch." };
  }

  let disabled: boolean;
  try {
    disabled = await isUserDisabled(env.DB, row.user_uid);
  } catch {
    return { ok: false, status: 503, error: "Unable to verify administrator account status. Please retry." };
  }
  if (disabled) {
    return { ok: false, status: 403, oauthError: "invalid_token", error: "Admin account is disabled." };
  }

  const scopes = row.scope.split(/\s+/).filter(Boolean);
  const rightsCheck = await verifyAdminRightsForScopes(env.DB, row.user_email, env, scopes);
  if (!rightsCheck.ok) {
    return { ok: false, status: 403, oauthError: "insufficient_scope", error: rightsCheck.error };
  }

  return {
    ok: true,
    userUid: row.user_uid,
    userEmail: row.user_email,
    clientId: row.client_id,
    scopes: new Set(scopes),
  };
}

export const mcpOAuthRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

// Apply D1-backed per-IP rate limiting to public OAuth endpoints
mcpOAuthRoutes.use("/oauth/register", oauthIpRateLimit("register"));
mcpOAuthRoutes.use("/oauth/authorize", oauthIpRateLimit("authorize"));
mcpOAuthRoutes.use("/oauth/token", oauthIpRateLimit("token"));
mcpOAuthRoutes.use("/oauth/revoke", oauthIpRateLimit("revoke"));

// 1. Protected Resource Metadata (RFC 9728)
function handleProtectedResourceMetadata(requestUrl: string): Response {
  const origin = getRequestOrigin(requestUrl);
  return new Response(
    JSON.stringify({
      resource: getProtectedResourceUrl(origin),
      authorization_servers: [origin],
      scopes_supported: [...MCP_OAUTH_SCOPES],
      bearer_methods_supported: ["header"],
      resource_name: "EVE Remote MCP Server",
    }),
    {
      status: 200,
      headers: {
        "Content-Type": "application/json; charset=UTF-8",
        "Cache-Control": "no-store",
      },
    }
  );
}

mcpOAuthRoutes.get("/.well-known/oauth-protected-resource", (c) => handleProtectedResourceMetadata(c.req.url));
mcpOAuthRoutes.get("/.well-known/oauth-protected-resource/mcp", (c) => handleProtectedResourceMetadata(c.req.url));

// 2. Authorization Server Metadata (RFC 8414 & OIDC discovery alias)
function handleAuthServerMetadata(requestUrl: string): Response {
  const origin = getRequestOrigin(requestUrl);
  return new Response(
    JSON.stringify({
      issuer: origin,
      authorization_endpoint: `${origin}/oauth/authorize`,
      token_endpoint: `${origin}/oauth/token`,
      registration_endpoint: `${origin}/oauth/register`,
      revocation_endpoint: `${origin}/oauth/revoke`,
      response_types_supported: ["code"],
      response_modes_supported: ["query"],
      grant_types_supported: ["authorization_code", "refresh_token"],
      code_challenge_methods_supported: ["S256"],
      token_endpoint_auth_methods_supported: ["none", "client_secret_post", "client_secret_basic"],
      revocation_endpoint_auth_methods_supported: ["none", "client_secret_post", "client_secret_basic"],
      authorization_response_iss_parameter_supported: true,
      scopes_supported: [...MCP_OAUTH_SCOPES],
      service_documentation: `${origin}/mcp`,
    }),
    {
      status: 200,
      headers: {
        "Content-Type": "application/json; charset=UTF-8",
        "Cache-Control": "no-store",
      },
    }
  );
}

mcpOAuthRoutes.get("/.well-known/oauth-authorization-server", (c) => handleAuthServerMetadata(c.req.url));
mcpOAuthRoutes.get("/.well-known/openid-configuration", (c) => handleAuthServerMetadata(c.req.url));

// 3. Dynamic Client Registration (RFC 7591)
mcpOAuthRoutes.post("/oauth/register", async (c) => {
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return oauthJsonError(400, "invalid_client_metadata", "JSON registration payload is required.");
  }

  const rawRedirects = (body as any).redirect_uris;
  if (!Array.isArray(rawRedirects) || rawRedirects.length === 0 || rawRedirects.length > 10) {
    return oauthJsonError(400, "invalid_redirect_uri", "redirect_uris must be a non-empty array (max 10).");
  }
  const redirectUris: string[] = [];
  for (const uri of rawRedirects) {
    if (typeof uri !== "string" || !isAllowedGoogleRedirectUri(uri)) {
      return oauthJsonError(
        400,
        "invalid_redirect_uri",
        "redirect_uris must use an allowed Google OAuth redirect URI."
      );
    }
    redirectUris.push(uri.trim());
  }

  const rawClientName = typeof (body as any).client_name === "string" ? (body as any).client_name.trim() : "";
  const clientName = rawClientName.slice(0, 120) || "Gemini MCP Client";

  const allowedGrants = new Set(["authorization_code", "refresh_token"]);
  const grantTypes = Array.isArray((body as any).grant_types)
    ? (body as any).grant_types.filter((g: unknown): g is string => typeof g === "string")
    : ["authorization_code", "refresh_token"];
  if (
    grantTypes.length === 0 ||
    !grantTypes.includes("authorization_code") ||
    grantTypes.some((g: string) => !allowedGrants.has(g))
  ) {
    return oauthJsonError(400, "invalid_client_metadata", "Unsupported grant_types.");
  }

  const responseTypes = Array.isArray((body as any).response_types)
    ? (body as any).response_types.filter((r: unknown): r is string => typeof r === "string")
    : ["code"];
  if (responseTypes.length !== 1 || responseTypes[0] !== "code") {
    return oauthJsonError(400, "invalid_client_metadata", "Only response_type 'code' is supported.");
  }

  const requestedAuthMethod =
    typeof (body as any).token_endpoint_auth_method === "string"
      ? (body as any).token_endpoint_auth_method.trim()
      : "none";
  if (!["none", "client_secret_post", "client_secret_basic"].includes(requestedAuthMethod)) {
    return oauthJsonError(400, "invalid_client_metadata", "Unsupported token_endpoint_auth_method.");
  }

  const parsedScope = parseAndValidateScopes((body as any).scope);
  if (!parsedScope.ok) {
    return oauthJsonError(400, "invalid_client_metadata", parsedScope.error);
  }

  const now = Date.now();
  const clientId = generateOpaqueToken("eve_mcp_", 18);
  const isConfidential = requestedAuthMethod !== "none";
  const clientSecret = isConfidential ? generateOpaqueToken("eve_cs_", 32) : undefined;
  const clientSecretHash = clientSecret ? await sha256Hex(clientSecret) : null;

  await c.env.DB
    .prepare(
      `INSERT INTO mcp_oauth_clients (
        client_id, client_name, client_secret_hash, redirect_uris_json,
        grant_types_json, response_types_json, token_endpoint_auth_method, scope, created_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      clientId,
      clientName,
      clientSecretHash,
      JSON.stringify(redirectUris),
      JSON.stringify(grantTypes),
      JSON.stringify(responseTypes),
      requestedAuthMethod,
      parsedScope.scopeString,
      now
    )
    .run();

  return new Response(
    JSON.stringify({
      client_id: clientId,
      client_id_issued_at: Math.floor(now / 1000),
      ...(clientSecret ? { client_secret: clientSecret, client_secret_expires_at: 0 } : {}),
      client_name: clientName,
      redirect_uris: redirectUris,
      grant_types: grantTypes,
      response_types: responseTypes,
      token_endpoint_auth_method: requestedAuthMethod,
      scope: parsedScope.scopeString,
    }),
    {
      status: 201,
      headers: {
        "Content-Type": "application/json; charset=UTF-8",
        "Cache-Control": "no-store",
      },
    }
  );
});

async function validateAuthorizeParams(
  db: D1Database,
  origin: string,
  raw: Record<string, string>
): Promise<
  | {
      ok: true;
      client: OAuthClientRow;
      redirectUri: string;
      state: string;
      codeChallenge: string;
      codeChallengeMethod: "S256";
      scopes: string[];
      scopeString: string;
      resource: string;
    }
  | {
      ok: false;
      canRedirect: boolean;
      redirectUri?: string;
      state?: string;
      error: string;
      description: string;
    }
> {
  const clientId = (raw.client_id || "").trim();
  const redirectUri = (raw.redirect_uri || "").trim();
  const responseType = (raw.response_type || "").trim();
  const state = typeof raw.state === "string" ? raw.state : "";
  const codeChallenge = (raw.code_challenge || "").trim();
  const codeChallengeMethod = (raw.code_challenge_method || "").trim();
  const resource = (raw.resource || "").trim() || getProtectedResourceUrl(origin);

  if (!clientId || !redirectUri) {
    return { ok: false, canRedirect: false, error: "invalid_request", description: "client_id and redirect_uri are required." };
  }

  const client = await db
    .prepare("SELECT * FROM mcp_oauth_clients WHERE client_id = ? AND revoked_at IS NULL")
    .bind(clientId)
    .first<OAuthClientRow>();
  if (!client) {
    return { ok: false, canRedirect: false, error: "unauthorized_client", description: "Unknown or revoked client_id." };
  }

  let registeredRedirects: string[] = [];
  try {
    registeredRedirects = JSON.parse(client.redirect_uris_json);
  } catch {
    registeredRedirects = [];
  }
  if (!registeredRedirects.includes(redirectUri) || !isAllowedGoogleRedirectUri(redirectUri)) {
    return { ok: false, canRedirect: false, error: "invalid_request", description: "redirect_uri does not match registered client." };
  }

  if (responseType !== "code") {
    return { ok: false, canRedirect: true, redirectUri, state, error: "unsupported_response_type", description: "Only response_type=code is supported." };
  }
  if (!state.trim() || state.length > 4096) {
    return { ok: false, canRedirect: true, redirectUri, state, error: "invalid_request", description: "state parameter is required." };
  }
  if (codeChallengeMethod !== "S256") {
    return { ok: false, canRedirect: true, redirectUri, state, error: "invalid_request", description: "PKCE code_challenge_method=S256 is required." };
  }
  if (!/^[A-Za-z0-9_-]{43,128}$/.test(codeChallenge)) {
    return { ok: false, canRedirect: true, redirectUri, state, error: "invalid_request", description: "Valid S256 code_challenge is required." };
  }
  if (!isValidResourceIndicator(resource, origin)) {
    return { ok: false, canRedirect: true, redirectUri, state, error: "invalid_target", description: "Invalid resource parameter." };
  }

  const clientAllowedScopes = client.scope.split(/\s+/).filter(Boolean);
  const parsedScope = parseAndValidateScopes(raw.scope || client.scope, clientAllowedScopes);
  if (!parsedScope.ok) {
    return { ok: false, canRedirect: true, redirectUri, state, error: "invalid_scope", description: parsedScope.error };
  }

  return {
    ok: true,
    client,
    redirectUri,
    state,
    codeChallenge,
    codeChallengeMethod: "S256",
    scopes: parsedScope.scopes,
    scopeString: parsedScope.scopeString,
    resource: getProtectedResourceUrl(origin),
  };
}

// 4. Authorization Endpoint (GET consent page)
mcpOAuthRoutes.get("/oauth/authorize", async (c) => {
  const csrfSecret = resolveCsrfSecret(c.env);
  if (!csrfSecret) {
    return oauthJsonError(503, "server_error", "OAuth authorization CSRF protection is not configured.");
  }

  const origin = getRequestOrigin(c.req.url);
  const query = c.req.query();
  const validated = await validateAuthorizeParams(c.env.DB, origin, query);
  if (!validated.ok) {
    if (validated.canRedirect && validated.redirectUri) {
      return redirectWithOAuthError(validated.redirectUri, validated.state || "", validated.error, validated.description, origin);
    }
    return oauthJsonError(400, validated.error, validated.description);
  }

  const csrfToken = await signCsrfToken(csrfSecret, generateOpaqueToken("csrf_", 16), Date.now());
  const isHttps = new URL(c.req.url).protocol === "https:";
  const cookieFlags = [
    `${CSRF_COOKIE_NAME}=${encodeURIComponent(csrfToken)}`,
    "Path=/oauth/authorize",
    "HttpOnly",
    "SameSite=Lax",
    `Max-Age=${Math.floor(CSRF_TTL_MS / 1000)}`,
    ...(isHttps ? ["Secure"] : []),
  ].join("; ");

  const projectId = typeof c.env.FIREBASE_PROJECT_ID === "string" ? c.env.FIREBASE_PROJECT_ID.trim() : "";

  const html = renderAuthorizeHtml({
    clientName: validated.client.client_name,
    redirectHost: new URL(validated.redirectUri).hostname,
    redirectUri: validated.redirectUri,
    clientId: validated.client.client_id,
    responseType: "code",
    state: validated.state,
    codeChallenge: validated.codeChallenge,
    codeChallengeMethod: validated.codeChallengeMethod,
    scope: validated.scopeString,
    resource: validated.resource,
    csrfToken,
    projectId,
    firebaseApiKey: resolveFirebaseWebApiKey(c.env),
  });

  return new Response(html, {
    status: 200,
    headers: {
      "Content-Type": "text/html; charset=UTF-8",
      "Cache-Control": "no-store",
      "X-Frame-Options": "DENY",
      "Set-Cookie": cookieFlags,
    },
  });
});

// 5. Authorization Endpoint (POST consent submission)
mcpOAuthRoutes.post("/oauth/authorize", async (c) => {
  const csrfSecret = resolveCsrfSecret(c.env);
  if (!csrfSecret) {
    return oauthJsonError(503, "server_error", "OAuth authorization CSRF protection is not configured.");
  }

  const origin = getRequestOrigin(c.req.url);
  const body = await parseTokenOrRevokeParams(c.req.raw);
  const validated = await validateAuthorizeParams(c.env.DB, origin, body);
  if (!validated.ok) {
    if (validated.canRedirect && validated.redirectUri) {
      return redirectWithOAuthError(validated.redirectUri, validated.state || "", validated.error, validated.description, origin);
    }
    return oauthJsonError(400, validated.error, validated.description);
  }

  const csrfCookie = getCookie(c.req.raw, CSRF_COOKIE_NAME);
  if (!(await verifyCsrfToken(csrfSecret, body.csrf_token || "", csrfCookie))) {
    return oauthJsonError(403, "access_denied", "Invalid or expired authorization session. Please reload and try again.");
  }

  if ((body.action || "").trim().toLowerCase() === "deny") {
    return redirectWithOAuthError(validated.redirectUri, validated.state, "access_denied", "The administrator denied the request.", origin);
  }

  const authHeader = c.req.header("Authorization") || "";
  const bearerIdToken = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
  const firebaseIdToken = (body.firebase_id_token || bearerIdToken || "").trim();
  if (!firebaseIdToken) {
    return oauthJsonError(401, "access_denied", "Firebase admin authentication is required.");
  }

  let authUser: AuthUser;
  try {
    authUser = await verifyFirebaseIdToken(firebaseIdToken, c.env.FIREBASE_PROJECT_ID);
  } catch {
    return oauthJsonError(401, "access_denied", "Invalid or expired Firebase ID token.");
  }

  if (!authUser.emailVerified || !authUser.email) {
    return oauthJsonError(403, "access_denied", "A verified Firebase admin email is required.");
  }

  let disabled: boolean;
  try {
    disabled = await isUserDisabled(c.env.DB, authUser.uid);
  } catch {
    return oauthJsonError(503, "server_error", "Unable to verify administrator account status. Please retry.");
  }
  if (disabled) {
    return oauthJsonError(403, "access_denied", "This administrator account is disabled.");
  }

  const rightsCheck = await verifyAdminRightsForScopes(c.env.DB, authUser.email, c.env, validated.scopes);
  if (!rightsCheck.ok) {
    return oauthJsonError(403, "access_denied", rightsCheck.error);
  }

  const now = Date.now();
  const code = generateOpaqueToken("eve_code_", 32);
  const codeHash = await sha256Hex(code);

  await c.env.DB
    .prepare(
      `INSERT INTO mcp_oauth_codes (
        code_hash, client_id, user_uid, user_email, redirect_uri, scope, resource,
        code_challenge, code_challenge_method, expires_at, used_at, created_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)`
    )
    .bind(
      codeHash,
      validated.client.client_id,
      authUser.uid,
      authUser.email,
      validated.redirectUri,
      validated.scopeString,
      validated.resource,
      validated.codeChallenge,
      "S256",
      now + AUTH_CODE_TTL_MS,
      now
    )
    .run();

  const redirectUrl = new URL(validated.redirectUri);
  redirectUrl.searchParams.set("code", code);
  redirectUrl.searchParams.set("state", validated.state);
  redirectUrl.searchParams.set("iss", origin);

  return new Response(null, {
    status: 302,
    headers: {
      Location: redirectUrl.toString(),
      "Cache-Control": "no-store",
    },
  });
});

// 6. Token Endpoint (authorization_code + PKCE S256 & atomic refresh_token rotation)
mcpOAuthRoutes.post("/oauth/token", async (c) => {
  const origin = getRequestOrigin(c.req.url);
  const body = await parseTokenOrRevokeParams(c.req.raw);

  const clientAuth = await authenticateOAuthClient(c.env.DB, c.req.raw, body);
  if (!clientAuth.ok) {
    const extra: Record<string, string> =
      clientAuth.status === 401 ? { "WWW-Authenticate": 'Basic realm="eve-oauth"' } : {};
    return oauthJsonError(clientAuth.status, clientAuth.error, clientAuth.description, extra);
  }
  const client = clientAuth.client;
  const grantType = (body.grant_type || "").trim();

  let registeredGrants: string[] = [];
  try {
    registeredGrants = JSON.parse(client.grant_types_json);
  } catch {
    registeredGrants = ["authorization_code"];
  }
  if (!registeredGrants.includes(grantType)) {
    return oauthJsonError(400, "unauthorized_client", `Client is not authorized for grant_type=${grantType || "missing"}.`);
  }

  const now = Date.now();

  if (grantType === "authorization_code") {
    const code = (body.code || "").trim();
    const redirectUri = (body.redirect_uri || "").trim();
    const codeVerifier = (body.code_verifier || "").trim();
    const resource = (body.resource || "").trim();

    if (!code || !redirectUri || !codeVerifier) {
      return oauthJsonError(400, "invalid_request", "code, redirect_uri, and code_verifier are required.");
    }
    if (!/^[A-Za-z0-9._~-]{43,128}$/.test(codeVerifier)) {
      return oauthJsonError(400, "invalid_grant", "Malformed PKCE code_verifier.");
    }

    const codeHash = await sha256Hex(code);
    const codeRow = await c.env.DB
      .prepare("SELECT * FROM mcp_oauth_codes WHERE code_hash = ?")
      .bind(codeHash)
      .first<OAuthCodeRow>();

    if (!codeRow || codeRow.used_at !== null) {
      return oauthJsonError(400, "invalid_grant", "Invalid or already used authorization code.");
    }
    if (codeRow.client_id !== client.client_id) {
      return oauthJsonError(400, "invalid_grant", "Authorization code was issued to another client.");
    }
    if (codeRow.redirect_uri !== redirectUri) {
      return oauthJsonError(400, "invalid_grant", "redirect_uri mismatch.");
    }
    if (codeRow.expires_at <= now) {
      return oauthJsonError(400, "invalid_grant", "Authorization code expired.");
    }
    if (resource && !isValidResourceIndicator(resource, origin)) {
      return oauthJsonError(400, "invalid_target", "Token resource mismatch.");
    }

    const computedChallenge = await sha256Base64Url(codeVerifier);
    if (!timingSafeEqualStrings(computedChallenge, codeRow.code_challenge)) {
      return oauthJsonError(400, "invalid_grant", "PKCE code_verifier verification failed.");
    }

    let disabled: boolean;
    try {
      disabled = await isUserDisabled(c.env.DB, codeRow.user_uid);
    } catch {
      return oauthJsonError(503, "server_error", "Unable to verify administrator account status. Please retry.");
    }
    if (disabled) {
      return oauthJsonError(403, "invalid_grant", "Admin account is disabled.");
    }
    const grantedScopes = codeRow.scope.split(/\s+/).filter(Boolean);
    const rightsCheck = await verifyAdminRightsForScopes(c.env.DB, codeRow.user_email, c.env, grantedScopes);
    if (!rightsCheck.ok) {
      return oauthJsonError(403, "invalid_grant", rightsCheck.error);
    }

    const consumeRes = await c.env.DB
      .prepare("UPDATE mcp_oauth_codes SET used_at = ? WHERE code_hash = ? AND used_at IS NULL")
      .bind(now, codeHash)
      .run();
    if (!consumeRes.meta?.changes || consumeRes.meta.changes !== 1) {
      return oauthJsonError(400, "invalid_grant", "Authorization code already consumed.");
    }

    const accessToken = generateOpaqueToken("eve_at_", 32);
    const refreshToken = generateOpaqueToken("eve_rt_", 32);
    const [accessHash, refreshHash] = await Promise.all([sha256Hex(accessToken), sha256Hex(refreshToken)]);
    const tokenId = crypto.randomUUID();
    const familyId = crypto.randomUUID();

    await c.env.DB
      .prepare(
        `INSERT INTO mcp_oauth_tokens (
          id, token_family_id, client_id, user_uid, user_email, scope, resource,
          access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
          rotated_at, revoked_at, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?)`
      )
      .bind(
        tokenId,
        familyId,
        client.client_id,
        codeRow.user_uid,
        codeRow.user_email,
        codeRow.scope,
        codeRow.resource,
        accessHash,
        refreshHash,
        now + ACCESS_TOKEN_TTL_MS,
        now + REFRESH_TOKEN_TTL_MS,
        now
      )
      .run();

    return new Response(
      JSON.stringify({
        access_token: accessToken,
        token_type: "Bearer",
        expires_in: Math.floor(ACCESS_TOKEN_TTL_MS / 1000),
        refresh_token: refreshToken,
        scope: codeRow.scope,
      }),
      {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=UTF-8",
          "Cache-Control": "no-store",
          Pragma: "no-cache",
        },
      }
    );
  }

  if (grantType === "refresh_token") {
    const refreshToken = (body.refresh_token || "").trim();
    const resource = (body.resource || "").trim();
    if (!refreshToken) {
      return oauthJsonError(400, "invalid_request", "refresh_token is required.");
    }
    if (resource && !isValidResourceIndicator(resource, origin)) {
      return oauthJsonError(400, "invalid_target", "Token resource mismatch.");
    }

    const refreshHash = await sha256Hex(refreshToken);
    const existing = await c.env.DB
      .prepare("SELECT * FROM mcp_oauth_tokens WHERE refresh_token_hash = ?")
      .bind(refreshHash)
      .first<OAuthTokenRow>();

    if (!existing) {
      return oauthJsonError(400, "invalid_grant", "Invalid refresh_token.");
    }
    if (existing.client_id !== client.client_id) {
      return oauthJsonError(400, "invalid_grant", "refresh_token belongs to another client.");
    }
    if (existing.revoked_at !== null) {
      return oauthJsonError(400, "invalid_grant", "Refresh token has been revoked.");
    }
    if (existing.refresh_expires_at <= now) {
      return oauthJsonError(400, "invalid_grant", "Refresh token expired.");
    }

    const existingScopes = existing.scope.split(/\s+/).filter(Boolean);
    const requestedScope = parseAndValidateScopes(body.scope || existing.scope, existingScopes);
    if (!requestedScope.ok) {
      return oauthJsonError(400, "invalid_scope", requestedScope.error);
    }

    let disabled: boolean;
    try {
      disabled = await isUserDisabled(c.env.DB, existing.user_uid);
    } catch {
      return oauthJsonError(503, "server_error", "Unable to verify administrator account status. Please retry.");
    }
    if (disabled) {
      return oauthJsonError(403, "invalid_grant", "Admin account is disabled.");
    }
    const rightsCheck = await verifyAdminRightsForScopes(c.env.DB, existing.user_email, c.env, requestedScope.scopes);
    if (!rightsCheck.ok) {
      return oauthJsonError(403, "invalid_grant", rightsCheck.error);
    }

    const newAccessToken = generateOpaqueToken("eve_at_", 32);
    const newAccessHash = await sha256Hex(newAccessToken);
    const extendedRefreshExpiry = now + REFRESH_TOKEN_TTL_MS;

    // Google Persistent Linking: preserve the persistent refresh_token and extend its
    // sliding expiration window, while atomically minting a new access_token row in the same
    // token_family_id only if the anchor row remains unrevoked and unexpired.
    let batchResults: D1Result[];
    try {
      batchResults = await c.env.DB.batch([
        c.env.DB
          .prepare(
            "UPDATE mcp_oauth_tokens SET refresh_expires_at = ? WHERE id = ? AND revoked_at IS NULL AND refresh_expires_at > ?"
          )
          .bind(extendedRefreshExpiry, existing.id, now),
        c.env.DB
          .prepare(
            `INSERT INTO mcp_oauth_tokens (
              id, token_family_id, client_id, user_uid, user_email, scope, resource,
              access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
              rotated_at, revoked_at, created_at
            )
            SELECT ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, NULL, ?
            WHERE changes() = 1`
          )
          .bind(
            crypto.randomUUID(),
            existing.token_family_id,
            client.client_id,
            existing.user_uid,
            existing.user_email,
            requestedScope.scopeString,
            existing.resource,
            newAccessHash,
            now + ACCESS_TOKEN_TTL_MS,
            extendedRefreshExpiry,
            now
          ),
      ]);
    } catch {
      return oauthJsonError(503, "server_error", "Token refresh could not be completed. Please retry.");
    }

    const updatedChanges = Number(batchResults?.[0]?.meta?.changes || 0);
    const insertedChanges = Number(batchResults?.[1]?.meta?.changes || 0);
    if (updatedChanges !== 1 || insertedChanges !== 1) {
      return oauthJsonError(400, "invalid_grant", "Refresh token has been revoked or expired.");
    }

    return new Response(
      JSON.stringify({
        access_token: newAccessToken,
        token_type: "Bearer",
        expires_in: Math.floor(ACCESS_TOKEN_TTL_MS / 1000),
        refresh_token: refreshToken,
        scope: requestedScope.scopeString,
      }),
      {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=UTF-8",
          "Cache-Control": "no-store",
          Pragma: "no-cache",
        },
      }
    );
  }

  return oauthJsonError(400, "unsupported_grant_type", "Supported grant_types: authorization_code, refresh_token.");
});

// 7. Token Revocation Endpoint (RFC 7009)
mcpOAuthRoutes.post("/oauth/revoke", async (c) => {
  const body = await parseTokenOrRevokeParams(c.req.raw);
  const clientAuth = await authenticateOAuthClient(c.env.DB, c.req.raw, body);
  if (!clientAuth.ok) {
    const extra: Record<string, string> =
      clientAuth.status === 401 ? { "WWW-Authenticate": 'Basic realm="eve-oauth"' } : {};
    return oauthJsonError(clientAuth.status, clientAuth.error, clientAuth.description, extra);
  }

  const token = (body.token || "").trim();
  if (token) {
    const tokenHash = await sha256Hex(token);
    const now = Date.now();
    const matched = await c.env.DB
      .prepare(
        "SELECT id, token_family_id, refresh_token_hash FROM mcp_oauth_tokens WHERE client_id = ? AND (access_token_hash = ? OR refresh_token_hash = ?) LIMIT 1"
      )
      .bind(clientAuth.client.client_id, tokenHash, tokenHash)
      .first<{ id: string; token_family_id: string; refresh_token_hash: string | null }>();

    if (matched) {
      if (matched.refresh_token_hash === tokenHash) {
        // Revoking a persistent refresh token revokes the entire token family (all derived access tokens).
        await c.env.DB
          .prepare("UPDATE mcp_oauth_tokens SET revoked_at = COALESCE(revoked_at, ?) WHERE client_id = ? AND token_family_id = ?")
          .bind(now, clientAuth.client.client_id, matched.token_family_id)
          .run();
      } else {
        await c.env.DB
          .prepare("UPDATE mcp_oauth_tokens SET revoked_at = COALESCE(revoked_at, ?) WHERE client_id = ? AND id = ?")
          .bind(now, clientAuth.client.client_id, matched.id)
          .run();
      }
    }
  }

  return new Response(null, {
    status: 200,
    headers: {
      "Cache-Control": "no-store",
    },
  });
});

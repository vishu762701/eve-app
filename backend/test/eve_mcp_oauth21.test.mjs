import test from "node:test";
import assert from "node:assert/strict";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { OAUTH_RATE_LIMITS, sha256Base64Url } from "../src/mcp/mcpOAuth.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const ORIGIN = "https://eve-backend.anyqueairdrop.workers.dev";
const PROJECT_ID = "eve-mock-test";
const FIREBASE_WEB_API_KEY = "AIzaSyD2c5avus_egdF7maXVI9GOUvGuGh5mdP4";
const REDIRECT_URI = "https://oauth-redirect.googleusercontent.com/r/gemini-eve-test";
const MCP_SECRET = "eve-mcp-static-secret-9f8e7d6c5b4a3210";

function base64Url(bytes) {
  return Buffer.from(bytes)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/g, "");
}

async function createTestFirebaseRsa() {
  const { publicKey, privateKey } = await crypto.subtle.generateKey(
    {
      name: "RSASSA-PKCS1-v1_5",
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: "SHA-256",
    },
    true,
    ["sign", "verify"]
  );
  const jwk = await crypto.subtle.exportKey("jwk", publicKey);
  const kid = "test-kid-oauth21";
  const jwks = {
    keys: [
      {
        ...jwk,
        kid,
        alg: "RS256",
        use: "sig",
      },
    ],
  };

  async function signIdToken({ uid, email, emailVerified = true, name = "EVE Admin" }) {
    const now = Math.floor(Date.now() / 1000);
    const header = base64Url(Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT", kid })));
    const payload = base64Url(
      Buffer.from(
        JSON.stringify({
          iss: `https://securetoken.google.com/${PROJECT_ID}`,
          aud: PROJECT_ID,
          sub: uid,
          email,
          email_verified: emailVerified,
          name,
          iat: now,
          auth_time: now,
          exp: now + 3600,
        })
      )
    );
    const signingInput = `${header}.${payload}`;
    const sig = await crypto.subtle.sign(
      "RSASSA-PKCS1-v1_5",
      privateKey,
      new TextEncoder().encode(signingInput)
    );
    return `${signingInput}.${base64Url(new Uint8Array(sig))}`;
  }

  return { jwks, signIdToken };
}

let cachedTestRsaPromise = null;
function getTestFirebaseRsa() {
  if (!cachedTestRsaPromise) {
    cachedTestRsaPromise = createTestFirebaseRsa();
  }
  return cachedTestRsaPromise;
}

function seedData(sqlite) {
  const now = Date.now();
  sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)").run(
    "uid-owner-1",
    "owner@eve.app",
    "Owner Admin",
    now,
    now
  );
  sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)").run(
    "uid-limited-1",
    "limited@eve.app",
    "Limited Admin",
    now,
    now
  );
  sqlite.prepare("INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)").run(
    "uid-student-1",
    "student@eve.app",
    "Student User",
    now,
    now
  );

  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", now);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)").run(
    "owner@eve.app",
    JSON.stringify(["manage_exams", "manage_generated_tests"]),
    "Owner",
    now
  );

  // Admin without a `users` profile row (must still be allowed)
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("noprofile@eve.app", now);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)").run(
    "noprofile@eve.app",
    JSON.stringify(["manage_exams", "manage_generated_tests"]),
    "Content Admin",
    now
  );

  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("limited@eve.app", now);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)").run(
    "limited@eve.app",
    JSON.stringify(["moderate_feedback"]),
    "Moderator",
    now
  );

  sqlite
    .prepare(
      `INSERT INTO exams (
        id, exam_name, time_limit_minutes, category, syllabus, syllabus_outline,
        question_count, generation_prompt, ai_prompt, ai_language, ai_difficulty, test_number
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run(
      "exam-oauth-1",
      "SSC CGL Polity",
      30,
      "SSC",
      "Indian Constitution & Polity",
      "Unit 1: Fundamental Rights",
      1,
      "Generate 1 SSC CGL Polity question.",
      "Generate 1 SSC CGL Polity question.",
      "english",
      "medium",
      "Test 1"
    );
}

function makeEnv(d1, overrides = {}) {
  return {
    DB: d1,
    FIREBASE_PROJECT_ID: PROJECT_ID,
    FIREBASE_WEB_API_KEY,
    EVE_MCP_SECRET: MCP_SECRET,
    OWNER_EMAILS: "owner@eve.app",
    ...overrides,
  };
}

function extractCsrfAndCookie(getAuthRes, html) {
  const setCookie = getAuthRes.headers.get("Set-Cookie") || "";
  const cookiePair = setCookie.split(";")[0];
  const match = html.match(/name="csrf_token"\s+value="([^"]+)"/);
  assert.ok(match && match[1], "Expected csrf_token hidden input in authorize HTML");
  assert.ok(cookiePair.includes("eve_mcp_oauth_csrf="), "Expected CSRF cookie on GET /oauth/authorize");
  return { csrfToken: match[1], cookiePair };
}

function mockGoogleJwks(t, jwks) {
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (input, init) => {
    const url = typeof input === "string" ? input : input.url;
    if (url.startsWith("https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com")) {
      return new Response(JSON.stringify(jwks), {
        status: 200,
        headers: { "Content-Type": "application/json", "Cache-Control": "public, max-age=3600" },
      });
    }
    return origFetch(input, init);
  };
  t.after(() => {
    globalThis.fetch = origFetch;
  });
}

async function registerPublicClient(env, ip = "203.0.113.10") {
  const regRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "CF-Connecting-IP": ip,
      },
      body: JSON.stringify({
        client_name: "Gemini Developer Mode",
        redirect_uris: [REDIRECT_URI],
        token_endpoint_auth_method: "none",
      }),
    }),
    env,
    {}
  );
  assert.equal(regRes.status, 201);
  return regRes.json();
}

async function completeOAuthPkceFlow(
  env,
  { clientId, clientSecret, authMethod = "none", idToken, scope = "mcp:exams.read mcp:tests.draft", ip = "203.0.113.10" }
) {
  const codeVerifier = "verifier_abcdefghijklmnopqrstuvwxyz_0123456789_ABCDEF";
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const state = "state_random_12345678";

  const authUrl = new URL(`${ORIGIN}/oauth/authorize`);
  authUrl.searchParams.set("response_type", "code");
  authUrl.searchParams.set("client_id", clientId);
  authUrl.searchParams.set("redirect_uri", REDIRECT_URI);
  authUrl.searchParams.set("state", state);
  authUrl.searchParams.set("code_challenge", codeChallenge);
  authUrl.searchParams.set("code_challenge_method", "S256");
  authUrl.searchParams.set("scope", scope);

  const getRes = await worker.fetch(
    new Request(authUrl.toString(), { headers: { "CF-Connecting-IP": ip } }),
    env,
    {}
  );
  assert.equal(getRes.status, 200);
  const html = await getRes.text();
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getRes, html);

  const form = new URLSearchParams({
    client_id: clientId,
    redirect_uri: REDIRECT_URI,
    response_type: "code",
    state,
    code_challenge: codeChallenge,
    code_challenge_method: "S256",
    scope,
    resource: `${ORIGIN}/mcp`,
    csrf_token: csrfToken,
    firebase_id_token: idToken,
    action: "approve",
  });

  const postRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Cookie: cookiePair,
        "CF-Connecting-IP": ip,
      },
      body: form.toString(),
    }),
    env,
    {}
  );
  assert.equal(postRes.status, 302);
  const location = new URL(postRes.headers.get("Location"));
  assert.equal(location.origin + location.pathname, REDIRECT_URI);
  assert.equal(location.searchParams.get("state"), state);
  assert.equal(location.searchParams.get("iss"), ORIGIN);
  const code = location.searchParams.get("code");
  assert.ok(code && code.startsWith("eve_code_"));

  const tokenParams = new URLSearchParams({
    grant_type: "authorization_code",
    code,
    redirect_uri: REDIRECT_URI,
    code_verifier: codeVerifier,
  });
  const tokenHeaders = {
    "Content-Type": "application/x-www-form-urlencoded",
    "CF-Connecting-IP": ip,
  };
  if (authMethod === "client_secret_basic") {
    tokenHeaders["Authorization"] = `Basic ${btoa(`${encodeURIComponent(clientId)}:${encodeURIComponent(clientSecret)}`)}`;
  } else {
    tokenParams.set("client_id", clientId);
    if (authMethod === "client_secret_post") {
      tokenParams.set("client_secret", clientSecret);
    }
  }

  const tokenRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: tokenHeaders,
      body: tokenParams.toString(),
    }),
    env,
    {}
  );
  assert.equal(tokenRes.status, 200);
  const tokenJson = await tokenRes.json();
  return { code, codeVerifier, tokenJson };
}

test("OAuth 2.1 discovery metadata and /mcp WWW-Authenticate resource_metadata", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);

  const prRes = await worker.fetch(new Request(`${ORIGIN}/.well-known/oauth-protected-resource/mcp`), env, {});
  assert.equal(prRes.status, 200);
  const prJson = await prRes.json();
  assert.equal(prJson.resource, `${ORIGIN}/mcp`);
  assert.deepEqual(prJson.authorization_servers, [ORIGIN]);
  assert.deepEqual(prJson.scopes_supported, ["mcp:exams.read", "mcp:tests.draft", "mcp:admin.write"]);

  const asRes = await worker.fetch(new Request(`${ORIGIN}/.well-known/oauth-authorization-server`), env, {});
  assert.equal(asRes.status, 200);
  const asJson = await asRes.json();
  assert.equal(asJson.issuer, ORIGIN);
  assert.equal(asJson.authorization_endpoint, `${ORIGIN}/oauth/authorize`);
  assert.equal(asJson.token_endpoint, `${ORIGIN}/oauth/token`);
  assert.equal(asJson.registration_endpoint, `${ORIGIN}/oauth/register`);
  assert.equal(asJson.revocation_endpoint, `${ORIGIN}/oauth/revoke`);
  assert.equal(asJson.authorization_response_iss_parameter_supported, true);
  assert.deepEqual(asJson.code_challenge_methods_supported, ["S256"]);

  const oidcRes = await worker.fetch(new Request(`${ORIGIN}/.well-known/openid-configuration`), env, {});
  assert.equal(oidcRes.status, 200);
  const oidcJson = await oidcRes.json();
  assert.equal(oidcJson.issuer, asJson.issuer);
  assert.equal(oidcJson.authorization_response_iss_parameter_supported, true);

  const unauthMcp = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json, text/event-stream" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(unauthMcp.status, 401);
  const wwwAuth = unauthMcp.headers.get("WWW-Authenticate") || "";
  assert.ok(wwwAuth.includes(`resource_metadata="${ORIGIN}/.well-known/oauth-protected-resource/mcp"`));
});

test("Dynamic Client Registration enforces Google redirect URI allowlist and hashes confidential secrets", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);

  const badRedirect = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        client_name: "Evil Client",
        redirect_uris: ["https://evil.example.com/callback"],
      }),
    }),
    env,
    {}
  );
  assert.equal(badRedirect.status, 400);

  const regRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        client_name: "Gemini Connected App",
        redirect_uris: ["https://oauth-redirect-sandbox.googleusercontent.com/a/eve-app"],
        token_endpoint_auth_method: "client_secret_post",
      }),
    }),
    env,
    {}
  );
  assert.equal(regRes.status, 201);
  const regJson = await regRes.json();
  assert.ok(regJson.client_id.startsWith("eve_mcp_"));
  assert.ok(regJson.client_secret.startsWith("eve_cs_"));

  const row = sqlite.prepare("SELECT client_secret_hash FROM mcp_oauth_clients WHERE client_id = ?").get(regJson.client_id);
  assert.ok(row && row.client_secret_hash);
  assert.notEqual(row.client_secret_hash, regJson.client_secret);
});

test("OAuth 2.1 end-to-end: Firebase Admin auth, PKCE S256, code replay, persistent refresh, revocation, and /mcp scopes", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  const { client_id: clientId } = await registerPublicClient(env);

  const codeChallenge = await sha256Base64Url("verifier_abcdefghijklmnopqrstuvwxyz_0123456789_ABCDEF");
  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st12345678&code_challenge=${codeChallenge}&code_challenge_method=S256`
    ),
    env,
    {}
  );
  assert.equal(getAuth.status, 200);
  const authHtml = await getAuth.text();
  assert.ok(authHtml.includes('authDomain: "eve-mock-test.firebaseapp.com"'));
  assert.ok(authHtml.includes(`apiKey: "${FIREBASE_WEB_API_KEY}"`));
  assert.ok(authHtml.includes('projectId: "eve-mock-test"'));
  assert.ok(!authHtml.includes("eve-fb0e3"));
  assert.ok(!authHtml.includes("AIzaSyDU4mfiVHg0YOm74VorHUOTXkgguWTfg_Y"));
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, authHtml);

  const studentToken = await signIdToken({ uid: "uid-student-1", email: "student@eve.app" });
  const limitedToken = await signIdToken({ uid: "uid-limited-1", email: "limited@eve.app" });
  const unverifiedOwnerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app", emailVerified: false });

  for (const badToken of [studentToken, limitedToken, unverifiedOwnerToken]) {
    const res = await worker.fetch(
      new Request(`${ORIGIN}/oauth/authorize`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded", Cookie: cookiePair },
        body: new URLSearchParams({
          client_id: clientId,
          redirect_uri: REDIRECT_URI,
          response_type: "code",
          state: "st12345678",
          code_challenge: codeChallenge,
          code_challenge_method: "S256",
          scope: "mcp:exams.read mcp:tests.draft",
          csrf_token: csrfToken,
          firebase_id_token: badToken,
          action: "approve",
        }).toString(),
      }),
      env,
      {}
    );
    assert.equal(res.status, 403);
  }

  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app", emailVerified: true });
  const readFlow = await completeOAuthPkceFlow(env, {
    clientId,
    idToken: ownerToken,
    scope: "mcp:exams.read",
  });
  const readAccessToken = readFlow.tokenJson.access_token;
  assert.ok(readAccessToken.startsWith("eve_at_"));

  const codeRow = sqlite.prepare("SELECT code_hash, used_at FROM mcp_oauth_codes WHERE client_id = ?").get(clientId);
  assert.ok(codeRow && codeRow.used_at !== null);
  assert.notEqual(codeRow.code_hash, readFlow.code);

  const replayCodeRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "authorization_code",
        client_id: clientId,
        code: readFlow.code,
        redirect_uri: REDIRECT_URI,
        code_verifier: readFlow.codeVerifier,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(replayCodeRes.status, 400);

  const listRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${readAccessToken}`,
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 1,
        method: "tools/call",
        params: { name: "eve_list_exams", arguments: {} },
      }),
    }),
    env,
    {}
  );
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.equal(Boolean(listJson.result.isError), false);

  const blockedUploadRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${readAccessToken}`,
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 2,
        method: "tools/call",
        params: {
          name: "eve_upload_generated_test",
          arguments: {
            examId: "exam-oauth-1",
            promptFingerprint: "0".repeat(64),
            requestId: "req-scope-check",
            questions: [
              {
                questionText: "Q1?",
                optionA: "A",
                optionB: "B",
                optionC: "C",
                optionD: "D",
                correctAnswer: "A",
                explanation: "Exp",
              },
            ],
          },
        },
      }),
    }),
    env,
    {}
  );
  assert.equal(blockedUploadRes.status, 200);
  const blockedUploadJson = await blockedUploadRes.json();
  assert.equal(blockedUploadJson.result.isError, true);
  assert.equal(JSON.parse(blockedUploadJson.result.content[0].text).code, "INSUFFICIENT_SCOPE");

  const refresh1Res = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: readFlow.tokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(refresh1Res.status, 200);
  const refresh1Json = await refresh1Res.json();
  assert.equal(refresh1Json.refresh_token, readFlow.tokenJson.refresh_token);
  assert.notEqual(refresh1Json.access_token, readAccessToken);

  const refresh2Res = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: readFlow.tokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(refresh2Res.status, 200);
  const refresh2Json = await refresh2Res.json();
  assert.equal(refresh2Json.refresh_token, readFlow.tokenJson.refresh_token);

  const refreshedMcpRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${refresh2Json.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 3, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(refreshedMcpRes.status, 200);

  const revokeRefreshRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/revoke`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: clientId,
        token: readFlow.tokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(revokeRefreshRes.status, 200);

  const afterRevokeRefresh = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: readFlow.tokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(afterRevokeRefresh.status, 400);

  const revokedMcpRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${refresh1Json.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 3, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(revokedMcpRes.status, 401);

  const fullFlow = await completeOAuthPkceFlow(env, {
    clientId,
    idToken: ownerToken,
    scope: "mcp:exams.read mcp:tests.draft",
  });
  const fullAccessToken = fullFlow.tokenJson.access_token;

  const ctxRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${fullAccessToken}`,
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 4,
        method: "tools/call",
        params: { name: "eve_get_exam_generation_context", arguments: { examId: "exam-oauth-1" } },
      }),
    }),
    env,
    {}
  );
  const ctxJson = await ctxRes.json();
  const ctxData = JSON.parse(ctxJson.result.content[0].text);

  const uploadRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${fullAccessToken}`,
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 5,
        method: "tools/call",
        params: {
          name: "eve_upload_generated_test",
          arguments: {
            examId: "exam-oauth-1",
            promptFingerprint: ctxData.promptFingerprint,
            requestId: "req-oauth-upload-1",
            questions: [
              {
                questionText: "Which Article of the Indian Constitution guarantees Right to Equality?",
                optionA: "Article 12",
                optionB: "Article 14",
                optionC: "Article 19",
                optionD: "Article 21",
                correctAnswer: "B",
                explanation: "Article 14 guarantees equality before the law.",
              },
            ],
          },
        },
      }),
    }),
    env,
    {}
  );
  assert.equal(uploadRes.status, 200);
  const uploadJson = await uploadRes.json();
  assert.equal(Boolean(uploadJson.result.isError), false);
  const uploadData = JSON.parse(uploadJson.result.content[0].text);
  assert.equal(uploadData.status, "draft");

  const revokeRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/revoke`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ client_id: clientId, token: fullAccessToken }).toString(),
    }),
    env,
    {}
  );
  assert.equal(revokeRes.status, 200);

  const afterRevoke = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${fullAccessToken}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 6, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(afterRevoke.status, 401);
});

test("Security fix 1: isUserDisabled fails closed on DB errors while allowing admins without a users profile row", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  const { client_id: clientId } = await registerPublicClient(env);

  // 1. Admin without a `users` profile row is still allowed through full flow & /mcp
  const noProfileToken = await signIdToken({ uid: "uid-noprofile-99", email: "noprofile@eve.app" });
  const okFlow = await completeOAuthPkceFlow(env, { clientId, idToken: noProfileToken });
  const mcpOk = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${okFlow.tokenJson.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(mcpOk.status, 200);

  // 2. Wrap D1 so `SELECT disabled FROM users` throws a DB error
  let failUsersLookup = true;
  const failingD1 = {
    prepare(sql) {
      if (failUsersLookup && sql.includes("SELECT disabled FROM users")) {
        const failStmt = {
          bind() {
            return failStmt;
          },
          async first() {
            throw new Error("D1_USERS_LOOKUP_UNAVAILABLE");
          },
        };
        return failStmt;
      }
      return d1.prepare(sql);
    },
    batch(stmts) {
      return d1.batch(stmts);
    },
  };
  const failingEnv = makeEnv(failingD1);

  // 2a. POST /oauth/authorize fails closed with 503
  const codeVerifier = "verifier_failclosed_0123456789_abcdefghijklmnopqrstuvwxyz";
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st_fail&code_challenge=${codeChallenge}&code_challenge_method=S256`
    ),
    failingEnv,
    {}
  );
  assert.equal(getAuth.status, 200);
  const authHtml = await getAuth.text();
  assert.ok(authHtml.includes('authDomain: "eve-mock-test.firebaseapp.com"'));
  assert.ok(authHtml.includes(`apiKey: "${FIREBASE_WEB_API_KEY}"`));
  assert.ok(authHtml.includes('projectId: "eve-mock-test"'));
  assert.ok(!authHtml.includes("eve-fb0e3"));
  assert.ok(!authHtml.includes("AIzaSyDU4mfiVHg0YOm74VorHUOTXkgguWTfg_Y"));
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, authHtml);

  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app" });
  const authPostRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", Cookie: cookiePair },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: REDIRECT_URI,
        response_type: "code",
        state: "st_fail",
        code_challenge: codeChallenge,
        code_challenge_method: "S256",
        scope: "mcp:exams.read",
        csrf_token: csrfToken,
        firebase_id_token: ownerToken,
        action: "approve",
      }).toString(),
    }),
    failingEnv,
    {}
  );
  assert.equal(authPostRes.status, 503);
  const authPostJson = await authPostRes.json();
  assert.equal(authPostJson.error, "server_error");

  // 2b. POST /oauth/token (refresh_token) fails closed with 503 and does NOT rotate token
  const refreshFailRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: okFlow.tokenJson.refresh_token,
      }).toString(),
    }),
    failingEnv,
    {}
  );
  assert.equal(refreshFailRes.status, 503);

  // 2c. /mcp access token verification fails closed with 503
  const mcpFailRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${okFlow.tokenJson.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 2, method: "tools/list", params: {} }),
    }),
    failingEnv,
    {}
  );
  assert.equal(mcpFailRes.status, 503);
});

test("Security fix 2: CSRF secret hardening fails closed when both MCP_OAUTH_CSRF_SECRET and EVE_MCP_SECRET are missing", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);

  // Unrelated secrets + FIREBASE_PROJECT_ID must NEVER be used as CSRF fallback
  const noCsrfEnv = makeEnv(d1, {
    MCP_OAUTH_CSRF_SECRET: "",
    EVE_MCP_SECRET: "",
    STUDENT_JWT_SECRET: "unrelated-student-secret",
    DIAGNOSTIC_KEY: "unrelated-diag-key",
    TELEGRAM_BOT_TOKEN: "unrelated-bot-token",
    FIREBASE_PROJECT_ID: PROJECT_ID,
  });

  const { client_id: clientId } = await registerPublicClient(noCsrfEnv);
  const codeChallenge = await sha256Base64Url("verifier_csrf_0123456789_abcdefghijklmnopqrstuvwxyz_A");

  const getRes = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st_csrf&code_challenge=${codeChallenge}&code_challenge_method=S256`
    ),
    noCsrfEnv,
    {}
  );
  assert.equal(getRes.status, 503);
  const getJson = await getRes.json();
  assert.equal(getJson.error, "server_error");

  const postRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: REDIRECT_URI,
        response_type: "code",
        state: "st_csrf",
        code_challenge: codeChallenge,
        code_challenge_method: "S256",
        action: "approve",
      }).toString(),
    }),
    noCsrfEnv,
    {}
  );
  assert.equal(postRes.status, 503);

  // Dedicated MCP_OAUTH_CSRF_SECRET alone succeeds even when EVE_MCP_SECRET is unset
  const dedicatedCsrfEnv = makeEnv(d1, {
    MCP_OAUTH_CSRF_SECRET: "dedicated-strong-csrf-secret-1234567890",
    EVE_MCP_SECRET: "",
  });
  const okGet = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st_csrf_ok&code_challenge=${codeChallenge}&code_challenge_method=S256`
    ),
    dedicatedCsrfEnv,
    {}
  );
  assert.equal(okGet.status, 200);
});

test("Security fix 3: concurrent Promise.all persistent refreshes succeed safely, revocation revokes family, and failed insert rolls back cleanly", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  const { client_id: clientId } = await registerPublicClient(env);
  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app" });

  // Part A: Simultaneous persistent refresh requests with Promise.all both succeed cleanly
  const flowA = await completeOAuthPkceFlow(env, { clientId, idToken: ownerToken });
  const sharedRefreshToken = flowA.tokenJson.refresh_token;

  const makeRefreshReq = () =>
    worker.fetch(
      new Request(`${ORIGIN}/oauth/token`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          grant_type: "refresh_token",
          client_id: clientId,
          refresh_token: sharedRefreshToken,
        }).toString(),
      }),
      env,
      {}
    );

  const [r1, r2] = await Promise.all([makeRefreshReq(), makeRefreshReq()]);
  assert.equal(r1.status, 200);
  assert.equal(r2.status, 200);
  const [j1, j2] = await Promise.all([r1.json(), r2.json()]);
  assert.equal(j1.refresh_token, sharedRefreshToken);
  assert.equal(j2.refresh_token, sharedRefreshToken);
  assert.notEqual(j1.access_token, j2.access_token);

  for (const at of [j1.access_token, j2.access_token]) {
    const mcpOk = await worker.fetch(
      new Request(`${ORIGIN}/mcp`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
          Authorization: `Bearer ${at}`,
        },
        body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
      }),
      env,
      {}
    );
    assert.equal(mcpOk.status, 200);
  }

  // Revoking the persistent refresh token revokes the entire token family (all issued access tokens)
  const revokeFamilyRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/revoke`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: clientId,
        token: sharedRefreshToken,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(revokeFamilyRes.status, 200);

  const familyRows = sqlite.prepare("SELECT revoked_at FROM mcp_oauth_tokens WHERE client_id = ?").all(clientId);
  assert.ok(familyRows.length >= 3);
  for (const row of familyRows) {
    assert.ok(row.revoked_at !== null, "Every token in the revoked persistent family must be revoked");
  }

  for (const at of [j1.access_token, j2.access_token]) {
    const revokedMcpRes = await worker.fetch(
      new Request(`${ORIGIN}/mcp`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
          Authorization: `Bearer ${at}`,
        },
        body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
      }),
      env,
      {}
    );
    assert.equal(revokedMcpRes.status, 401);
  }

  // Part B: Failure-injection test proving a failed token INSERT rolls back the old token rotation
  const flowB = await completeOAuthPkceFlow(env, { clientId, idToken: ownerToken });
  let injectInsertFailure = true;
  const flakyD1 = {
    prepare(sql) {
      const stmt = d1.prepare(sql);
      if (injectInsertFailure && sql.includes("INSERT INTO mcp_oauth_tokens")) {
        const wrap = (bound) => ({
          bind(...args) {
            return wrap(bound.bind(...args));
          },
          execute() {
            throw new Error("INJECTED_D1_INSERT_FAILURE");
          },
          async run() {
            throw new Error("INJECTED_D1_INSERT_FAILURE");
          },
        });
        return wrap(stmt);
      }
      return stmt;
    },
    batch(stmts) {
      return d1.batch(stmts);
    },
  };

  const failedRotateRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: flowB.tokenJson.refresh_token,
      }).toString(),
    }),
    makeEnv(flakyD1),
    {}
  );
  assert.equal(failedRotateRes.status, 503);

  // Recovery: old refresh token must remain unrotated and usable after the rolled-back failure
  injectInsertFailure = false;
  const recoveredRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: flowB.tokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(recoveredRes.status, 200);
  const recoveredJson = await recoveredRes.json();
  assert.ok(recoveredJson.access_token.startsWith("eve_at_"));
});

test("Security fix 4: D1-backed per-IP rate limiting protects /oauth/register, /oauth/authorize, /oauth/token, and /oauth/revoke", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);

  const ip1 = "198.51.100.10";
  const ip2 = "198.51.100.20";

  // 1. Exhaust /oauth/register limit for ip1
  for (let i = 0; i < OAUTH_RATE_LIMITS.register.limit; i++) {
    const res = await worker.fetch(
      new Request(`${ORIGIN}/oauth/register`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip1 },
        body: JSON.stringify({
          client_name: `Client ${i}`,
          redirect_uris: [REDIRECT_URI],
        }),
      }),
      env,
      {}
    );
    assert.equal(res.status, 201);
  }

  const limitedReg = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip1 },
      body: JSON.stringify({
        client_name: "Over Limit",
        redirect_uris: [REDIRECT_URI],
      }),
    }),
    env,
    {}
  );
  assert.equal(limitedReg.status, 429);
  assert.ok(Number(limitedReg.headers.get("Retry-After")) >= 1);

  // Confirm rate limit counter is persisted in D1 rate_limits table
  const rlRow = sqlite.prepare("SELECT count FROM rate_limits WHERE key = ?").get(`oauth:register:ip:${ip1}`);
  assert.ok(rlRow && rlRow.count > OAUTH_RATE_LIMITS.register.limit);

  // Different IP is unaffected
  const otherIpReg = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip2 },
      body: JSON.stringify({
        client_name: "Legitimate Gemini Client",
        redirect_uris: [REDIRECT_URI],
      }),
    }),
    env,
    {}
  );
  assert.equal(otherIpReg.status, 201);

  // 2. Verify /oauth/authorize, /oauth/token, and /oauth/revoke also enforce D1 rate limits
  const nowSec = Math.floor(Date.now() / 1000);
  for (const [bucket, path, method] of [
    ["authorize", "/oauth/authorize", "GET"],
    ["token", "/oauth/token", "POST"],
    ["revoke", "/oauth/revoke", "POST"],
  ]) {
    sqlite
      .prepare("INSERT OR REPLACE INTO rate_limits (key, count, reset_at) VALUES (?, ?, ?)")
      .run(`oauth:${bucket}:ip:${ip1}`, OAUTH_RATE_LIMITS[bucket].limit, nowSec + 60);

    const res = await worker.fetch(
      new Request(`${ORIGIN}${path}`, {
        method,
        headers: {
          "Content-Type": "application/x-www-form-urlencoded",
          "CF-Connecting-IP": ip1,
        },
        ...(method === "POST" ? { body: "" } : {}),
      }),
      env,
      {}
    );
    assert.equal(res.status, 429, `Expected 429 on ${path}`);
    assert.ok(Number(res.headers.get("Retry-After")) >= 1);
  }
});

test("OAuth consent fails closed when FIREBASE_WEB_API_KEY or FIREBASE_PROJECT_ID is missing", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);

  const envWithoutApiKey = makeEnv(d1, { FIREBASE_WEB_API_KEY: "" });
  const { client_id: clientId } = await registerPublicClient(envWithoutApiKey, "198.51.100.30");
  const codeChallenge = await sha256Base64Url("verifier_missing_api_key_0123456789_abcdefghijklmnop");

  const authorizeUrl = `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st_no_key&code_challenge=${codeChallenge}&code_challenge_method=S256`;
  const missingKeyRes = await worker.fetch(
    new Request(authorizeUrl, { headers: { "CF-Connecting-IP": "198.51.100.30" } }),
    envWithoutApiKey,
    {}
  );
  assert.equal(missingKeyRes.status, 200);
  const missingKeyHtml = await missingKeyRes.text();
  assert.ok(missingKeyHtml.includes("Firebase Web Client configuration is unavailable on this server."));
  assert.ok(!missingKeyHtml.includes("firebase.initializeApp("));
  assert.ok(!missingKeyHtml.includes("AIzaSyDU4mfiVHg0YOm74VorHUOTXkgguWTfg_Y"));
  assert.ok(!missingKeyHtml.includes("eve-fb0e3"));

  const envWithoutProject = makeEnv(d1, { FIREBASE_PROJECT_ID: "" });
  const missingProjectRes = await worker.fetch(
    new Request(authorizeUrl, { headers: { "CF-Connecting-IP": "198.51.100.31" } }),
    envWithoutProject,
    {}
  );
  assert.equal(missingProjectRes.status, 200);
  const missingProjectHtml = await missingProjectRes.text();
  assert.ok(missingProjectHtml.includes("Firebase Web Client configuration is unavailable on this server."));
  assert.ok(!missingProjectHtml.includes("firebase.initializeApp("));
  assert.ok(!missingProjectHtml.includes("eve-fb0e3"));
});

test("Google Gemini RFC 9207: metadata issuer, success redirect iss, error redirects iss, exact state preservation, and unvalidated redirect rejection", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  const asRes = await worker.fetch(new Request(`${ORIGIN}/.well-known/oauth-authorization-server`), env, {});
  assert.equal(asRes.status, 200);
  const asJson = await asRes.json();
  assert.equal(asJson.issuer, ORIGIN);
  assert.equal(asJson.authorization_response_iss_parameter_supported, true);

  const { client_id: clientId } = await registerPublicClient(env, "198.51.100.40");
  const codeVerifier = "verifier_gemini_rfc9207_0123456789_abcdefghijklmnopqrstuvwxyz";
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const exactState = "  gemini_state+1/2=3~raw  ";

  // 1. Unregistered / disallowed redirect_uri must NEVER redirect (returns 400 JSON)
  const unregGet = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent("https://oauth-redirect.googleusercontent.com/r/other-client")}&state=${encodeURIComponent(exactState)}&code_challenge=${codeChallenge}&code_challenge_method=S256`,
      { headers: { "CF-Connecting-IP": "198.51.100.40" } }
    ),
    env,
    {}
  );
  assert.equal(unregGet.status, 400);
  assert.equal(unregGet.headers.get("Location"), null);

  // 2. OAuth error redirects on GET /oauth/authorize must include iss matching metadata issuer and exact state
  for (const [badQuery, expectedError] of [
    [`response_type=token&code_challenge=${codeChallenge}&code_challenge_method=S256`, "unsupported_response_type"],
    [`response_type=code&code_challenge=${codeChallenge}&code_challenge_method=plain`, "invalid_request"],
    [`response_type=code&code_challenge=${codeChallenge}&code_challenge_method=S256&scope=mcp`, "invalid_scope"],
    [`response_type=code&code_challenge=${codeChallenge}&code_challenge_method=S256&resource=${encodeURIComponent("https://evil.example.com/mcp")}`, "invalid_target"],
  ]) {
    const errRes = await worker.fetch(
      new Request(
        `${ORIGIN}/oauth/authorize?client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=${encodeURIComponent(exactState)}&${badQuery}`,
        { headers: { "CF-Connecting-IP": "198.51.100.41" } }
      ),
      env,
      {}
    );
    assert.equal(errRes.status, 302);
    const errLoc = new URL(errRes.headers.get("Location"));
    assert.equal(errLoc.origin + errLoc.pathname, REDIRECT_URI);
    assert.equal(errLoc.searchParams.get("error"), expectedError);
    assert.equal(errLoc.searchParams.get("state"), exactState);
    assert.equal(errLoc.searchParams.get("iss"), asJson.issuer);
  }

  // 3. Successful consent & deny redirects must include iss matching metadata issuer and exact state
  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=${encodeURIComponent(exactState)}&code_challenge=${codeChallenge}&code_challenge_method=S256&access_type=offline&prompt=consent`,
      { headers: { "CF-Connecting-IP": "198.51.100.42" } }
    ),
    env,
    {}
  );
  assert.equal(getAuth.status, 200);
  const authHtml = await getAuth.text();
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, authHtml);

  const denyRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Cookie: cookiePair,
        "CF-Connecting-IP": "198.51.100.42",
      },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: REDIRECT_URI,
        response_type: "code",
        state: exactState,
        code_challenge: codeChallenge,
        code_challenge_method: "S256",
        csrf_token: csrfToken,
        action: "deny",
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(denyRes.status, 302);
  const denyLoc = new URL(denyRes.headers.get("Location"));
  assert.equal(denyLoc.searchParams.get("error"), "access_denied");
  assert.equal(denyLoc.searchParams.get("state"), exactState);
  assert.equal(denyLoc.searchParams.get("iss"), asJson.issuer);

  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app" });
  const approveRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Cookie: cookiePair,
        "CF-Connecting-IP": "198.51.100.42",
      },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: REDIRECT_URI,
        response_type: "code",
        state: exactState,
        code_challenge: codeChallenge,
        code_challenge_method: "S256",
        scope: "mcp:exams.read mcp:tests.draft",
        resource: `${ORIGIN}/mcp`,
        csrf_token: csrfToken,
        firebase_id_token: ownerToken,
        action: "approve",
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(approveRes.status, 302);
  const approveLoc = new URL(approveRes.headers.get("Location"));
  assert.equal(approveLoc.origin + approveLoc.pathname, REDIRECT_URI);
  assert.equal(approveLoc.searchParams.get("state"), exactState);
  assert.equal(approveLoc.searchParams.get("iss"), asJson.issuer);
  assert.ok(approveLoc.searchParams.get("code")?.startsWith("eve_code_"));
});

test("Google Gemini DCR, PKCE validation, Persistent Linking refresh, and authorized MCP access", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  // 1. Google production, sandbox, test, and vertexaisearch redirect URIs succeed as public PKCE clients
  const googleRedirects = [
    "https://oauth-redirect.googleusercontent.com/r/gemini-prod-app",
    "https://oauth-redirect-sandbox.googleusercontent.com/r/gemini-sandbox-app",
    "https://oauth-redirect-test.googleusercontent.com/a/gemini-test-app",
    "https://vertexaisearch.cloud.google.com/oauth-redirect",
  ];
  const registeredClients = [];
  for (let i = 0; i < googleRedirects.length; i++) {
    const regRes = await worker.fetch(
      new Request(`${ORIGIN}/oauth/register`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "CF-Connecting-IP": `198.51.100.${50 + i}` },
        body: JSON.stringify({
          client_name: `Gemini Client ${i}`,
          redirect_uris: [googleRedirects[i]],
          grant_types: ["authorization_code", "refresh_token"],
          response_types: ["code"],
          token_endpoint_auth_method: "none",
        }),
      }),
      env,
      {}
    );
    assert.equal(regRes.status, 201);
    const regJson = await regRes.json();
    assert.ok(regJson.client_id.startsWith("eve_mcp_"));
    assert.equal(regJson.client_secret, undefined);
    assert.equal(regJson.token_endpoint_auth_method, "none");
    assert.equal(regJson.scope, "mcp:exams.read mcp:tests.draft mcp:admin.write");
    registeredClients.push({ clientId: regJson.client_id, redirectUri: googleRedirects[i] });
  }

  // Generic "mcp" scope must remain rejected in DCR
  const genericScopeDcr = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": "198.51.100.60" },
      body: JSON.stringify({
        client_name: "Generic Scope Client",
        redirect_uris: [googleRedirects[0]],
        scope: "mcp",
      }),
    }),
    env,
    {}
  );
  assert.equal(genericScopeDcr.status, 400);

  // 2. PKCE token exchange validates code, client_id, redirect_uri, code_verifier, expiry, and resource
  const { clientId, redirectUri } = registeredClients[0];
  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app" });
  const verifier = "verifier_pkce_gemini_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ";
  const challenge = await sha256Base64Url(verifier);
  const state = "gemini_pkce_state_99";

  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(redirectUri)}&state=${state}&code_challenge=${challenge}&code_challenge_method=S256`,
      { headers: { "CF-Connecting-IP": "198.51.100.61" } }
    ),
    env,
    {}
  );
  const authHtml = await getAuth.text();
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, authHtml);

  const postAuth = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Cookie: cookiePair,
        "CF-Connecting-IP": "198.51.100.61",
      },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: redirectUri,
        response_type: "code",
        state,
        code_challenge: challenge,
        code_challenge_method: "S256",
        scope: "mcp:exams.read mcp:tests.draft",
        resource: `${ORIGIN}/mcp`,
        csrf_token: csrfToken,
        firebase_id_token: ownerToken,
        action: "approve",
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(postAuth.status, 302);
  const loc = new URL(postAuth.headers.get("Location"));
  assert.equal(loc.searchParams.get("iss"), ORIGIN);
  const code = loc.searchParams.get("code");

  // Wrong verifier, wrong redirect_uri, wrong client_id, and wrong resource must fail
  for (const [badParams, expectedStatus] of [
    [{ client_id: clientId, redirect_uri: redirectUri, code_verifier: "wrong_verifier_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ" }, 400],
    [{ client_id: clientId, redirect_uri: googleRedirects[1], code_verifier: verifier }, 400],
    [{ client_id: registeredClients[1].clientId, redirect_uri: redirectUri, code_verifier: verifier }, 400],
    [{ client_id: clientId, redirect_uri: redirectUri, code_verifier: verifier, resource: "https://other.example.com/mcp" }, 400],
  ]) {
    const badRes = await worker.fetch(
      new Request(`${ORIGIN}/oauth/token`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded", "CF-Connecting-IP": "198.51.100.62" },
        body: new URLSearchParams({ grant_type: "authorization_code", code, ...badParams }).toString(),
      }),
      env,
      {}
    );
    assert.equal(badRes.status, expectedStatus);
  }

  // Valid PKCE exchange with trailing slash on resource succeeds
  const okTokenRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "CF-Connecting-IP": "198.51.100.62" },
      body: new URLSearchParams({
        grant_type: "authorization_code",
        client_id: clientId,
        code,
        redirect_uri: redirectUri,
        code_verifier: verifier,
        resource: `${ORIGIN}/mcp/`,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(okTokenRes.status, 200);
  const okTokenJson = await okTokenRes.json();
  assert.ok(okTokenJson.access_token.startsWith("eve_at_"));
  assert.ok(okTokenJson.refresh_token.startsWith("eve_rt_"));
  assert.equal(okTokenJson.token_type, "Bearer");

  // 3. Persistent Linking refresh extends refresh_expires_at and preserves refresh_token
  const beforeRow = sqlite
    .prepare("SELECT refresh_expires_at FROM mcp_oauth_tokens WHERE client_id = ? AND refresh_token_hash IS NOT NULL")
    .get(clientId);
  sqlite
    .prepare("UPDATE mcp_oauth_tokens SET refresh_expires_at = ? WHERE client_id = ? AND refresh_token_hash IS NOT NULL")
    .run(Date.now() + 60_000, clientId);

  const badRefreshResource = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "CF-Connecting-IP": "198.51.100.63" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: okTokenJson.refresh_token,
        resource: "https://other.example.com/mcp",
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(badRefreshResource.status, 400);

  const refreshRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "CF-Connecting-IP": "198.51.100.63" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: okTokenJson.refresh_token,
        resource: `${ORIGIN}/mcp`,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(refreshRes.status, 200);
  const refreshJson = await refreshRes.json();
  assert.equal(refreshJson.refresh_token, okTokenJson.refresh_token);
  assert.notEqual(refreshJson.access_token, okTokenJson.access_token);

  const afterRow = sqlite
    .prepare("SELECT refresh_expires_at FROM mcp_oauth_tokens WHERE client_id = ? AND refresh_token_hash IS NOT NULL")
    .get(clientId);
  assert.ok(afterRow.refresh_expires_at >= beforeRow.refresh_expires_at);

  // Authorized /mcp access works with refreshed token
  const mcpListRes = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${refreshJson.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(mcpListRes.status, 200);
  const mcpListJson = await mcpListRes.json();
  const toolNames = mcpListJson.result.tools.map((tool) => tool.name);
  assert.ok(toolNames.includes("eve_list_exams"));
  assert.ok(toolNames.includes("eve_get_exam_generation_context"));
  assert.ok(toolNames.includes("eve_upload_generated_test"));

  // Disabling the admin account blocks both refresh and /mcp access
  sqlite.prepare("UPDATE users SET disabled = 1 WHERE id = ?").run("uid-owner-1");
  const disabledRefresh = await worker.fetch(
    new Request(`${ORIGIN}/oauth/token`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "CF-Connecting-IP": "198.51.100.64" },
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: clientId,
        refresh_token: okTokenJson.refresh_token,
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(disabledRefresh.status, 403);

  const disabledMcp = await worker.fetch(
    new Request(`${ORIGIN}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        Authorization: `Bearer ${refreshJson.access_token}`,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 2, method: "tools/list", params: {} }),
    }),
    env,
    {}
  );
  assert.equal(disabledMcp.status, 403);
});

test("Google Gemini long OAuth state (>512 chars) renders consent page instead of 302 error", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const redirectUri = "https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-a13b9dd84672ff1e2b84f21b";

  const regRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": "198.51.100.70" },
      body: JSON.stringify({
        client_name: "Gemini Long State Client",
        redirect_uris: [redirectUri],
        token_endpoint_auth_method: "none",
      }),
    }),
    env,
    {}
  );
  assert.equal(regRes.status, 201);
  const { client_id: clientId } = await regRes.json();

  const verifier = "long-state-pkce-verifier-0123456789abcdefghijklmnopqrstuvwxyz";
  const challenge = await sha256Base64Url(verifier);
  const longState = "gstate_".concat("a".repeat(1024));

  const okAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(redirectUri)}&response_type=code&state=${encodeURIComponent(longState)}&code_challenge=${encodeURIComponent(challenge)}&code_challenge_method=S256&scope=${encodeURIComponent("mcp:exams.read mcp:tests.draft")}&resource=${encodeURIComponent(`${ORIGIN}/mcp`)}`,
      { headers: { "CF-Connecting-IP": "198.51.100.71" } }
    ),
    env,
    {}
  );
  assert.equal(okAuth.status, 200);
  const html = await okAuth.text();
  assert.ok(html.includes(longState));

  const oversizedState = "x".repeat(4097);
  const tooLongAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(redirectUri)}&response_type=code&state=${encodeURIComponent(oversizedState)}&code_challenge=${encodeURIComponent(challenge)}&code_challenge_method=S256`,
      { headers: { "CF-Connecting-IP": "198.51.100.72" } }
    ),
    env,
    {}
  );
  assert.equal(tooLongAuth.status, 302);
  const errLoc = new URL(tooLongAuth.headers.get("location"));
  assert.equal(errLoc.searchParams.get("error"), "invalid_request");
  assert.equal(errLoc.searchParams.get("iss"), ORIGIN);
});

test("OAuth 2.1 owner email audit attribution and mcp:admin.write scope enforcement", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await getTestFirebaseRsa();
  mockGoogleJwks(t, jwks);

  const { client_id: clientId } = await registerPublicClient(env, "198.51.100.80");
  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app" });
  const partialAdminToken = await signIdToken({ uid: "uid-noprofile-99", email: "noprofile@eve.app" });

  // 1. Partial admin without manage_questions/moderate_feedback cannot obtain mcp:admin.write
  const challenge = await sha256Base64Url("verifier_partial_admin_scope_check_0123456789_abcdef");
  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st_partial&code_challenge=${challenge}&code_challenge_method=S256&scope=${encodeURIComponent("mcp:exams.read mcp:tests.draft mcp:admin.write")}`,
      { headers: { "CF-Connecting-IP": "198.51.100.81" } }
    ),
    env,
    {}
  );
  const html = await getAuth.text();
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, html);
  const deniedAdminWrite = await worker.fetch(
    new Request(`${ORIGIN}/oauth/authorize`, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Cookie: cookiePair,
        "CF-Connecting-IP": "198.51.100.81",
      },
      body: new URLSearchParams({
        client_id: clientId,
        redirect_uri: REDIRECT_URI,
        response_type: "code",
        state: "st_partial",
        code_challenge: challenge,
        code_challenge_method: "S256",
        scope: "mcp:exams.read mcp:tests.draft mcp:admin.write",
        csrf_token: csrfToken,
        firebase_id_token: partialAdminToken,
        action: "approve",
      }).toString(),
    }),
    env,
    {}
  );
  assert.equal(deniedAdminWrite.status, 403);

  // 2. Token with only mcp:exams.read + mcp:tests.draft cannot call mcp:admin.write tools or publish live
  const draftOnlyFlow = await completeOAuthPkceFlow(env, {
    clientId,
    idToken: ownerToken,
    scope: "mcp:exams.read mcp:tests.draft",
    ip: "198.51.100.82",
  });
  const draftAccessToken = draftOnlyFlow.tokenJson.access_token;

  const callOAuthTool = async (accessToken, name, args) => {
    const res = await worker.fetch(
      new Request(`${ORIGIN}/mcp`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 1,
          method: "tools/call",
          params: { name, arguments: args },
        }),
      }),
      env,
      {}
    );
    assert.equal(res.status, 200);
    const json = await res.json();
    return {
      isError: Boolean(json.result.isError),
      data: JSON.parse(json.result.content[0].text),
    };
  };

  const ctx = await callOAuthTool(draftAccessToken, "eve_get_exam_generation_context", {
    examId: "exam-oauth-1",
  });
  assert.equal(ctx.isError, false);

  const blockedOverrideLive = await callOAuthTool(draftAccessToken, "eve_upload_generated_test", {
    examId: "exam-oauth-1",
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-blocked-live-override",
    publishModeOverride: "live",
    questions: [
      {
        questionText: "Who is known as the Father of the Indian Constitution?",
        optionA: "Mahatma Gandhi",
        optionB: "B. R. Ambedkar",
        optionC: "Rajendra Prasad",
        optionD: "Sardar Patel",
        correctAnswer: "B",
        explanation: "Dr. B. R. Ambedkar chaired the Drafting Committee.",
      },
    ],
  });
  assert.equal(blockedOverrideLive.isError, true);
  assert.equal(blockedOverrideLive.data.code, "INSUFFICIENT_SCOPE");

  const blockedPromptUpdate = await callOAuthTool(draftAccessToken, "eve_update_exam_prompt", {
    examId: "exam-oauth-1",
    aiDifficulty: "extra_hard",
  });
  assert.equal(blockedPromptUpdate.isError, true);
  assert.equal(blockedPromptUpdate.data.code, "INSUFFICIENT_SCOPE");

  // 3. Full OAuth owner token records real owner email & uid in admin_audit_log across all mutations
  const fullOwnerFlow = await completeOAuthPkceFlow(env, {
    clientId,
    idToken: ownerToken,
    scope: "mcp:exams.read mcp:tests.draft mcp:admin.write",
    ip: "198.51.100.83",
  });
  const ownerAccessToken = fullOwnerFlow.tokenJson.access_token;

  const liveUpload = await callOAuthTool(ownerAccessToken, "eve_upload_generated_test", {
    examId: "exam-oauth-1",
    promptFingerprint: ctx.data.promptFingerprint,
    requestId: "req-oauth-owner-live-1",
    publishModeOverride: "live",
    questions: [
      {
        questionText: "Which schedule of the Indian Constitution lists official languages?",
        optionA: "Seventh Schedule",
        optionB: "Eighth Schedule",
        optionC: "Ninth Schedule",
        optionD: "Tenth Schedule",
        correctAnswer: "B",
        explanation: "The Eighth Schedule lists the 22 recognized languages.",
      },
    ],
  });
  assert.equal(liveUpload.isError, false);
  assert.equal(liveUpload.data.status, "live");

  const promptEdit = await callOAuthTool(ownerAccessToken, "eve_update_exam_prompt", {
    examId: "exam-oauth-1",
    aiDifficulty: "extra_hard",
    publishMode: "live",
  });
  assert.equal(promptEdit.isError, false);
  assert.equal(promptEdit.data.difficulty, "extra_hard");

  const auditRows = sqlite
    .prepare("SELECT action_type, admin_email, actor_uid FROM admin_audit_log ORDER BY timestamp ASC")
    .all();
  assert.ok(auditRows.length >= 2);
  for (const row of auditRows) {
    assert.equal(row.admin_email, "owner@eve.app");
    assert.equal(row.actor_uid, "uid-owner-1");
  }
});

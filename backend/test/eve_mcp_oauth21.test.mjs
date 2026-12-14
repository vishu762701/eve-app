import test from "node:test";
import assert from "node:assert/strict";
import workerMod from "../src/index.ts";
const worker = workerMod.default ?? workerMod;
import { sha256Base64Url } from "../src/mcp/mcpOAuth.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const ORIGIN = "https://eve-backend.anyqueairdrop.workers.dev";
const PROJECT_ID = "eve-fb0e3";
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

async function completeOAuthPkceFlow(env, { clientId, clientSecret, authMethod = "none", idToken, scope = "mcp:exams.read mcp:tests.draft" }) {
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

  const getRes = await worker.fetch(new Request(authUrl.toString()), env, {});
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
  const code = location.searchParams.get("code");
  assert.ok(code && code.startsWith("eve_code_"));

  const tokenParams = new URLSearchParams({
    grant_type: "authorization_code",
    code,
    redirect_uri: REDIRECT_URI,
    code_verifier: codeVerifier,
  });
  const tokenHeaders = { "Content-Type": "application/x-www-form-urlencoded" };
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
  assert.deepEqual(prJson.scopes_supported, ["mcp:exams.read", "mcp:tests.draft"]);

  const asRes = await worker.fetch(new Request(`${ORIGIN}/.well-known/oauth-authorization-server`), env, {});
  assert.equal(asRes.status, 200);
  const asJson = await asRes.json();
  assert.equal(asJson.issuer, ORIGIN);
  assert.equal(asJson.authorization_endpoint, `${ORIGIN}/oauth/authorize`);
  assert.equal(asJson.token_endpoint, `${ORIGIN}/oauth/token`);
  assert.equal(asJson.registration_endpoint, `${ORIGIN}/oauth/register`);
  assert.equal(asJson.revocation_endpoint, `${ORIGIN}/oauth/revoke`);
  assert.deepEqual(asJson.code_challenge_methods_supported, ["S256"]);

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

  // Reject arbitrary external redirect_uri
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

  // Accept valid confidential registration on sandbox googleusercontent.com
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

test("OAuth 2.1 end-to-end: Firebase Admin auth, PKCE S256, code replay, refresh rotation, revocation, and /mcp scopes", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  seedData(sqlite);
  const env = makeEnv(d1);
  const { jwks, signIdToken } = await createTestFirebaseRsa();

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

  // 1. Register public PKCE client
  const regRes = await worker.fetch(
    new Request(`${ORIGIN}/oauth/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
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
  const { client_id: clientId } = await regRes.json();

  // 2. Reject non-admin & limited-admin Firebase tokens on POST /oauth/authorize
  const codeChallenge = await sha256Base64Url("verifier_abcdefghijklmnopqrstuvwxyz_0123456789_ABCDEF");
  const getAuth = await worker.fetch(
    new Request(
      `${ORIGIN}/oauth/authorize?response_type=code&client_id=${encodeURIComponent(clientId)}&redirect_uri=${encodeURIComponent(REDIRECT_URI)}&state=st12345678&code_challenge=${codeChallenge}&code_challenge_method=S256`
    ),
    env,
    {}
  );
  assert.equal(getAuth.status, 200);
  const { csrfToken, cookiePair } = extractCsrfAndCookie(getAuth, await getAuth.text());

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

  // 3. Complete full PKCE flow with read-only scope first
  const ownerToken = await signIdToken({ uid: "uid-owner-1", email: "owner@eve.app", emailVerified: true });
  const readFlow = await completeOAuthPkceFlow(env, {
    clientId,
    idToken: ownerToken,
    scope: "mcp:exams.read",
  });
  const readAccessToken = readFlow.tokenJson.access_token;
  assert.ok(readAccessToken.startsWith("eve_at_"));

  // Verify raw code/tokens are never stored in D1
  const codeRow = sqlite.prepare("SELECT code_hash, used_at FROM mcp_oauth_codes WHERE client_id = ?").get(clientId);
  assert.ok(codeRow && codeRow.used_at !== null);
  assert.notEqual(codeRow.code_hash, readFlow.code);

  // Replay authorization code -> must fail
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

  // Read-only OAuth token can call eve_list_exams, blocked on eve_upload_generated_test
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

  // 4. Refresh token rotation + replay detection revokes token family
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
  assert.notEqual(refresh1Json.refresh_token, readFlow.tokenJson.refresh_token);

  // Replaying old refresh token revokes the entire family
  const replayRefreshRes = await worker.fetch(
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
  assert.equal(replayRefreshRes.status, 400);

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

  // 5. Full scope flow + draft upload + revocation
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

  // Revoke token -> /mcp returns 401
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

import test from "node:test";
import assert from "node:assert/strict";
import workerMod from "../src/index.ts";
import { verifyFirebaseIdToken } from "../src/auth.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const worker = workerMod.default ?? workerMod;
const PROJECT_ID = "eve-mock-test";
const PROJECT_NUMBER = "124008784124";
const KID = "test-kid-firebase-verify";

function base64Url(bytes) {
  return Buffer.from(bytes)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/g, "");
}

let cachedRsaPromise = null;
function getTestRsa() {
  if (!cachedRsaPromise) {
    cachedRsaPromise = (async () => {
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
      const jwks = {
        keys: [
          {
            ...jwk,
            kid: KID,
            alg: "RS256",
            use: "sig",
          },
        ],
      };

      async function signToken(overrides = {}, omitKeys = []) {
        const now = Math.floor(Date.now() / 1000);
        const payloadObj = {
          iss: `https://securetoken.google.com/${PROJECT_ID}`,
          aud: PROJECT_ID,
          sub: "firebase-uid-123",
          email: "admin@eve.app",
          email_verified: true,
          name: "EVE Admin",
          iat: now,
          auth_time: now,
          exp: now + 3600,
          ...overrides,
        };
        for (const key of omitKeys) {
          delete payloadObj[key];
        }

        const headerB64 = base64Url(Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT", kid: KID })));
        const payloadB64 = base64Url(Buffer.from(JSON.stringify(payloadObj)));
        const signingInput = `${headerB64}.${payloadB64}`;
        const sig = await crypto.subtle.sign(
          "RSASSA-PKCS1-v1_5",
          privateKey,
          new TextEncoder().encode(signingInput)
        );
        return `${signingInput}.${base64Url(new Uint8Array(sig))}`;
      }

      return { jwks, signToken };
    })();
  }
  return cachedRsaPromise;
}

function mockJwksFetch(t, jwks) {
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

test("verifyFirebaseIdToken accepts genuine EVE project tokens and enforces skew-safe time bounds", async (t) => {
  const { jwks, signToken } = await getTestRsa();
  mockJwksFetch(t, jwks);

  const validToken = await signToken();
  const verified = await verifyFirebaseIdToken(validToken, PROJECT_ID);
  assert.equal(verified.uid, "firebase-uid-123");
  assert.equal(verified.email, "admin@eve.app");
  assert.equal(verified.emailVerified, true);
  assert.equal(verified.isAdmin, false);

  // Older auth_time from an earlier login session refreshed into a newer token is valid,
  // and minor <= 60s clock skew is tolerated on exp, iat, and auth_time.
  const now = Math.floor(Date.now() / 1000);
  const refreshedSkewedToken = await signToken({
    auth_time: now - 86400,
    iat: now + 30,
    exp: now - 30,
  });
  const verifiedSkewed = await verifyFirebaseIdToken(refreshedSkewedToken, PROJECT_ID);
  assert.equal(verifiedSkewed.uid, "firebase-uid-123");
  assert.equal(verifiedSkewed.isAdmin, false);

  const authTimeSkewedToken = await signToken({
    auth_time: now + 30,
    iat: now + 30,
    exp: now + 3600,
  });
  const verifiedAuthSkewed = await verifyFirebaseIdToken(authTimeSkewedToken, PROJECT_ID);
  assert.equal(verifiedAuthSkewed.uid, "firebase-uid-123");
});

test("verifyFirebaseIdToken rejects project number and invalid audience or issuer claims", async (t) => {
  const { jwks, signToken } = await getTestRsa();
  mockJwksFetch(t, jwks);

  // Reject project number as aud/iss
  const projectNumberAud = await signToken({ aud: PROJECT_NUMBER });
  await assert.rejects(verifyFirebaseIdToken(projectNumberAud, PROJECT_ID), /audience/i);

  const projectNumberBoth = await signToken({
    aud: PROJECT_NUMBER,
    iss: `https://securetoken.google.com/${PROJECT_NUMBER}`,
  });
  await assert.rejects(verifyFirebaseIdToken(projectNumberBoth, PROJECT_ID), /audience/i);

  const projectNumberIss = await signToken({
    iss: `https://securetoken.google.com/${PROJECT_NUMBER}`,
  });
  await assert.rejects(verifyFirebaseIdToken(projectNumberIss, PROJECT_ID), /issuer/i);

  // Reject another Firebase project's audience/issuer
  const foreignAud = await signToken({ aud: "foreign-project-id" });
  await assert.rejects(verifyFirebaseIdToken(foreignAud, PROJECT_ID), /audience/i);

  const foreignIss = await signToken({ iss: "https://securetoken.google.com/foreign-project-id" });
  await assert.rejects(verifyFirebaseIdToken(foreignIss, PROJECT_ID), /issuer/i);

  // Reject missing / malformed audience or issuer
  await assert.rejects(verifyFirebaseIdToken(await signToken({}, ["aud"]), PROJECT_ID), /audience/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ aud: [PROJECT_ID] }), PROJECT_ID), /audience/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({}, ["iss"]), PROJECT_ID), /issuer/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iss: 12345 }), PROJECT_ID), /issuer/i);

  // Reject purely numeric project number or missing project ID if passed as projectId configuration
  await assert.rejects(verifyFirebaseIdToken(await signToken({ aud: PROJECT_NUMBER, iss: `https://securetoken.google.com/${PROJECT_NUMBER}` }), PROJECT_NUMBER), /project ID/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken(), ""), /project ID/i);
});

test("verifyFirebaseIdToken rejects expired, missing, non-numeric, and future time claims (exp, iat, auth_time)", async (t) => {
  const { jwks, signToken } = await getTestRsa();
  mockJwksFetch(t, jwks);
  const now = Math.floor(Date.now() / 1000);

  // Expired / invalid exp
  await assert.rejects(verifyFirebaseIdToken(await signToken({ exp: now - 65 }), PROJECT_ID), /expired/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({}, ["exp"]), PROJECT_ID), /expired/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ exp: String(now + 3600) }), PROJECT_ID), /expired/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ exp: 0 }), PROJECT_ID), /expired/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ exp: -100 }), PROJECT_ID), /expired/i);

  // Missing / non-numeric / future iat
  await assert.rejects(verifyFirebaseIdToken(await signToken({}, ["iat"]), PROJECT_ID), /iat/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: null }), PROJECT_ID), /iat/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: String(now) }), PROJECT_ID), /iat/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: 0 }), PROJECT_ID), /iat/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: -1 }), PROJECT_ID), /iat/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: now + 65 }), PROJECT_ID), /iat|future/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ iat: now + 3600 }), PROJECT_ID), /iat|future/i);

  // Missing / non-numeric / future auth_time
  await assert.rejects(verifyFirebaseIdToken(await signToken({}, ["auth_time"]), PROJECT_ID), /auth_time/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: null }), PROJECT_ID), /auth_time/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: String(now) }), PROJECT_ID), /auth_time/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: 0 }), PROJECT_ID), /auth_time/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: -1 }), PROJECT_ID), /auth_time/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: now + 65 }), PROJECT_ID), /auth_time|future/i);
  await assert.rejects(verifyFirebaseIdToken(await signToken({ auth_time: now + 3600 }), PROJECT_ID), /auth_time|future/i);
});

test("authMiddleware rejects invalid Firebase claims and keeps D1 admins, admin_rights, and disabled checks authoritative", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const { jwks, signToken } = await getTestRsa();
  mockJwksFetch(t, jwks);

  const nowMs = Date.now();
  sqlite.prepare("INSERT INTO users (id, email, display_name, disabled, created_at, last_active) VALUES (?, ?, ?, ?, ?, ?)").run(
    "firebase-uid-123",
    "admin@eve.app",
    "EVE Admin",
    0,
    nowMs,
    nowMs
  );
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("admin@eve.app", nowMs);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)").run(
    "admin@eve.app",
    JSON.stringify(["manage_exams"]),
    "Content Admin",
    nowMs
  );

  const env = {
    DB: d1,
    FIREBASE_PROJECT_ID: PROJECT_ID,
  };

  // Valid token + D1 admin membership works
  const validToken = await signToken();
  const validRes = await worker.fetch(
    new Request("https://eve.test/api/auth/me", {
      headers: { Authorization: `Bearer ${validToken}` },
    }),
    env,
    {}
  );
  assert.equal(validRes.status, 200);
  const validJson = await validRes.json();
  assert.equal(validJson.data.isAdmin, true);
  assert.equal(validJson.data.isOwner, false);

  // D1 admin_rights authorizes manage_exams endpoint (404 = passed auth + RBAC, exam absent)
  const permittedRes = await worker.fetch(
    new Request("https://eve.test/api/exams/nonexistent/deletion-info", {
      headers: { Authorization: `Bearer ${validToken}` },
    }),
    env,
    {}
  );
  assert.equal(permittedRes.status, 404);

  // Removing manage_exams from D1 admin_rights revokes permission even with valid Firebase token + admin row
  sqlite.prepare("UPDATE admin_rights SET rights = ? WHERE email = ?").run(JSON.stringify(["moderate_feedback"]), "admin@eve.app");
  const deniedPermRes = await worker.fetch(
    new Request("https://eve.test/api/exams/nonexistent/deletion-info", {
      headers: { Authorization: `Bearer ${validToken}` },
    }),
    env,
    {}
  );
  assert.equal(deniedPermRes.status, 403);

  // Invalid tokens fail at authentication (401)
  for (const badToken of [
    await signToken({ aud: PROJECT_NUMBER, iss: `https://securetoken.google.com/${PROJECT_NUMBER}` }),
    await signToken({}, ["iat"]),
    await signToken({}, ["auth_time"]),
    await signToken({ auth_time: Math.floor(Date.now() / 1000) + 120 }),
  ]) {
    const res = await worker.fetch(
      new Request("https://eve.test/api/auth/me", {
        headers: { Authorization: `Bearer ${badToken}` },
      }),
      env,
      {}
    );
    assert.equal(res.status, 401);
  }

  // Disabled user check in D1 remains authoritative even with a valid Firebase token
  sqlite.prepare("UPDATE users SET disabled = 1 WHERE id = ?").run("firebase-uid-123");
  const disabledRes = await worker.fetch(
    new Request("https://eve.test/api/auth/me", {
      headers: { Authorization: `Bearer ${await signToken()}` },
    }),
    env,
    {}
  );
  assert.equal(disabledRes.status, 403);

  // Removing D1 admin row revokes admin privilege even with a valid Firebase token
  sqlite.prepare("UPDATE users SET disabled = 0 WHERE id = ?").run("firebase-uid-123");
  sqlite.prepare("DELETE FROM admins WHERE email = ?").run("admin@eve.app");
  const nonAdminRes = await worker.fetch(
    new Request("https://eve.test/api/auth/me", {
      headers: { Authorization: `Bearer ${await signToken()}` },
    }),
    env,
    {}
  );
  assert.equal(nonAdminRes.status, 200);
  const nonAdminJson = await nonAdminRes.json();
  assert.equal(nonAdminJson.data.isAdmin, false);
  assert.equal(nonAdminJson.data.isOwner, false);
});

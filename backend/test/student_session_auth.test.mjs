import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { authMiddleware } from "../src/middleware/authMiddleware.ts";
import { authRoutes } from "../src/routes/auth.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { signStudentSessionToken, verifyStudentSessionToken } from "../src/auth.ts";

const TEST_STUDENT_SECRET = "eve-phase1-test-student-jwt-secret-0123456789";
const TEST_OTHER_SECRET = "eve-phase1-other-student-jwt-secret-9876543210";
const TEST_BOT_TOKEN = "123456789:TEST_BOT_TOKEN_FOR_CI_HMAC_ONLY_999";

function buildSignedInitData({
  userId,
  firstName = "Student",
  username = "",
  botToken = TEST_BOT_TOKEN,
  authDate = Math.floor(Date.now() / 1000),
}) {
  const userJson = JSON.stringify({
    id: Number(userId),
    first_name: firstName,
    ...(username ? { username } : {}),
  });
  const params = new URLSearchParams();
  params.set("auth_date", String(authDate));
  params.set("user", userJson);
  const sorted = Array.from(params.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([k, v]) => `${k}=${v}`)
    .join("\n");
  const secretKey = crypto.createHmac("sha256", "WebAppData").update(botToken).digest();
  const hash = crypto.createHmac("sha256", secretKey).update(sorted).digest("hex");
  params.set("hash", hash);
  return params.toString();
}

function createTestWorkerApp(d1, envOverrides = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      FIREBASE_PROJECT_ID: "test-project",
      OWNER_EMAILS: "owner@example.com",
      ...envOverrides,
    };
    await next();
  });
  app.use("/api/*", authMiddleware);
  app.route("/api/auth", authRoutes);
  app.route("/api/users", authRoutes);
  app.route("/api/admin", adminRoutes);
  app.route("/api/exams", examRoutes);
  return app;
}

test("POST /api/auth/telegram-student-session fails closed (503) when no dedicated signing secret is configured", async () => {
  const { d1 } = isolatedD1();
  const app = createTestWorkerApp(d1, {
    TELEGRAM_WEBHOOK_SECRET: "wh-secret-must-never-sign-student-jwt-123456",
    TELEGRAM_BOT_TOKEN: TEST_BOT_TOKEN,
  });

  const res = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildSignedInitData({ userId: 70012345, firstName: "Aarav" }),
      displayName: "Aarav",
    }),
  });
  assert.equal(res.status, 503);
  const body = await res.json();
  assert.equal(body.success, false);
  assert.equal(body.code, "SESSION_SIGNING_UNAVAILABLE");

  await assert.rejects(
    () =>
      signStudentSessionToken(
        { telegramUserId: "70012345", displayName: "Aarav" },
        { TELEGRAM_WEBHOOK_SECRET: "wh-secret-must-never-sign-student-jwt-123456" }
      ),
    /not configured|STUDENT_JWT_SECRET/i
  );
});

test("POST /api/auth/telegram-student-session rejects ID-only requests and issues v2 HS256 JWT with verified initData", async () => {
  const { d1 } = isolatedD1();
  const env = { STUDENT_JWT_SECRET: TEST_STUDENT_SECRET, TELEGRAM_BOT_TOKEN: TEST_BOT_TOKEN };
  const app = createTestWorkerApp(d1, env);

  // Unsigned ID-only request must be rejected.
  const idOnlyRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramUserId: "99887766", displayName: "Spoof" }),
  });
  assert.equal(idOnlyRes.status, 401);
  assert.equal((await idOnlyRes.json()).code, "TELEGRAM_PROOF_REQUIRED");

  const badRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildSignedInitData({ userId: 99887766, firstName: "Priya" }),
      telegramUserId: "bad id!",
    }),
  });
  assert.equal(badRes.status, 400);

  const issueRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildSignedInitData({ userId: 99887766, firstName: "Priya Verma", username: "priya_v" }),
      telegramUserId: "99887766",
      displayName: "Priya Verma",
      username: "priya_v",
    }),
  });
  assert.equal(issueRes.status, 200);
  const issued = await issueRes.json();
  assert.equal(issued.success, true);
  assert.equal(issued.data.uid, "tg:99887766");
  assert.equal(issued.data.telegramUserId, "99887766");
  assert.ok(issued.data.token.split(".").length === 3);
  assert.ok(issued.data.expiresAt > Date.now());

  const token = issued.data.token;

  const meRes = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${token}` },
  });
  assert.equal(meRes.status, 200);
  const meJson = await meRes.json();
  assert.equal(meJson.success, true);
  assert.equal(meJson.data.uid, "tg:99887766");
  assert.equal(meJson.data.email, "");
  assert.equal(meJson.data.emailVerified, false);
  assert.equal(meJson.data.isAdmin, false);
  assert.equal(meJson.data.isOwner, false);

  const syncRes = await app.request("http://localhost/api/users/sync", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      displayName: "Priya Verma",
      telegramUserId: "99887766",
      username: "priya_v",
      bio: "SSC CGL 2026",
    }),
  });
  assert.equal(syncRes.status, 200);
  const syncJson = await syncRes.json();
  assert.equal(syncJson.success, true);
  assert.ok(syncJson.data.eveId.startsWith("EV-"));

  const profilePutRes = await app.request("http://localhost/api/users/profile", {
    method: "PUT",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      bio: "Target UPSC CSE",
      category: "UPSC",
    }),
  });
  assert.equal(profilePutRes.status, 200);

  const profileGetRes = await app.request("http://localhost/api/users/profile", {
    headers: { Authorization: `Bearer ${token}` },
  });
  assert.equal(profileGetRes.status, 200);
  const profileJson = await profileGetRes.json();
  assert.equal(profileJson.data.id, "tg:99887766");
  assert.equal(profileJson.data.bio, "Target UPSC CSE");
  assert.equal(profileJson.data.category, "UPSC");

  const examsRes = await app.request("http://localhost/api/exams", {
    headers: { Authorization: `Bearer ${token}` },
  });
  assert.equal(examsRes.status, 200);
  const examsJson = await examsRes.json();
  assert.equal(examsJson.success, true);
});

test("Worker-signed student JWT is strictly rejected (403) on /api/admin/* endpoints", async () => {
  const { d1 } = isolatedD1();
  const env = {
    STUDENT_JWT_SECRET: TEST_STUDENT_SECRET,
    OWNER_EMAILS: "owner@example.com",
  };
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind("", Date.now()).run();

  const app = createTestWorkerApp(d1, env);
  const { token } = await signStudentSessionToken(
    { telegramUserId: "12345678", displayName: "Student User" },
    env
  );

  for (const adminPath of ["/api/admin/dashboard", "/api/admin/roles", "/api/admin/config"]) {
    const res = await app.request(`http://localhost${adminPath}`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(res.status, 403, `Expected 403 for student JWT on ${adminPath}`);
    const body = await res.json();
    assert.equal(body.success, false);
    assert.equal(body.code, "ADMIN_REQUIRED");
  }
});

test("Tampered, wrong-secret, alg=none, legacy v1, and expired student JWTs are rejected with 401", async () => {
  const { d1 } = isolatedD1();
  const env = { STUDENT_JWT_SECRET: TEST_STUDENT_SECRET };
  const app = createTestWorkerApp(d1, env);

  const { token } = await signStudentSessionToken({ telegramUserId: "555111" }, env);
  const parts = token.split(".");
  const tamperedToken = `${parts[0]}.${parts[1]}.${parts[2].slice(0, -2)}AA`;

  const tamperedRes = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${tamperedToken}` },
  });
  assert.equal(tamperedRes.status, 401);

  const wrongSecretSigned = await signStudentSessionToken(
    { telegramUserId: "555111" },
    { STUDENT_JWT_SECRET: TEST_OTHER_SECRET }
  );
  const wrongSecretRes = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${wrongSecretSigned.token}` },
  });
  assert.equal(wrongSecretRes.status, 401);

  const algNoneHeader = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const algNoneToken = `${algNoneHeader}.${parts[1]}.`;
  const algNoneRes = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${algNoneToken}` },
  });
  assert.equal(algNoneRes.status, 401);

  // Legacy v1 token signed with old derivation key prefix must fail verification.
  const v1Header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
  const nowSec = Math.floor(Date.now() / 1000);
  const v1Payload = Buffer.from(
    JSON.stringify({
      iss: "eve-worker-student",
      aud: "eve-student",
      sub: "tg:555111",
      uid: "tg:555111",
      tgId: "555111",
      iat: nowSec,
      exp: nowSec + 3600,
    })
  ).toString("base64url");
  const v1Sig = crypto
    .createHmac("sha256", `eve-student-jwt-v1:${TEST_STUDENT_SECRET}`)
    .update(`${v1Header}.${v1Payload}`)
    .digest("base64url");
  const v1Token = `${v1Header}.${v1Payload}.${v1Sig}`;
  const v1Res = await app.request("http://localhost/api/auth/me", {
    headers: { Authorization: `Bearer ${v1Token}` },
  });
  assert.equal(v1Res.status, 401);

  const expiredSec = nowSec - 60;
  await assert.rejects(
    () =>
      verifyStudentSessionToken(
        `${parts[0]}.${Buffer.from(
          JSON.stringify({
            iss: "eve-worker-student-v2",
            aud: "eve-student-app",
            purpose: "student_session",
            sub: "tg:555111",
            uid: "tg:555111",
            tgId: "555111",
            exp: expiredSec,
          })
        ).toString("base64url")}.${parts[2]}`,
        env
      ),
    /signature|expired/i
  );
});

test("Disabled student user cannot mint new student session token (403 ACCOUNT_DISABLED)", async () => {
  const { d1 } = isolatedD1();
  const env = { STUDENT_JWT_SECRET: TEST_STUDENT_SECRET, TELEGRAM_BOT_TOKEN: TEST_BOT_TOKEN };
  await d1
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, 1)")
    .bind("tg:444333", "", "Blocked Student", Date.now(), Date.now())
    .run();

  const app = createTestWorkerApp(d1, env);
  const res = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramInitData: buildSignedInitData({ userId: 444333, firstName: "Blocked Student" }),
      telegramUserId: "444333",
    }),
  });
  assert.equal(res.status, 403);
  const body = await res.json();
  assert.equal(body.code, "ACCOUNT_DISABLED");
});

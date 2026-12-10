import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { authMiddleware } from "../src/middleware/authMiddleware.ts";
import { authRoutes } from "../src/routes/auth.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { signStudentSessionToken, verifyStudentSessionToken } from "../src/auth.ts";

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

test("POST /api/auth/telegram-student-session fails closed (503) when no signing secret is configured", async () => {
  const { d1 } = isolatedD1();
  const app = createTestWorkerApp(d1, {});

  const res = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      telegramUserId: "70012345",
      displayName: "Aarav",
    }),
  });
  assert.equal(res.status, 503);
  const body = await res.json();
  assert.equal(body.success, false);
  assert.equal(body.code, "SESSION_SIGNING_UNAVAILABLE");

  await assert.rejects(
    () => signStudentSessionToken({ telegramUserId: "70012345", displayName: "Aarav" }, {}),
    /not configured/i
  );
});

test("POST /api/auth/telegram-student-session issues HS256 JWT and authorizes student endpoints end-to-end", async () => {
  const { d1 } = isolatedD1();
  const env = { STUDENT_JWT_SECRET: "test-secret-key-for-ci-only" };
  const app = createTestWorkerApp(d1, env);

  const badRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramUserId: "bad id!" }),
  });
  assert.equal(badRes.status, 400);

  const issueRes = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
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
    TELEGRAM_WEBHOOK_SECRET: "wh-secret-derived-jwt-test",
    OWNER_EMAILS: "owner@example.com",
  };
  // Even if admins table somehow had an empty-email row, student JWT MUST still fail closed with 403.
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

test("Tampered, wrong-secret, alg=none, and expired student JWTs are rejected with 401", async () => {
  const { d1 } = isolatedD1();
  const env = { STUDENT_JWT_SECRET: "secret-one" };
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
    { STUDENT_JWT_SECRET: "different-secret" }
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

  // Build an already-expired signed payload using verifyStudentSessionToken guard check
  const expiredSec = Math.floor(Date.now() / 1000) - 60;
  await assert.rejects(
    () =>
      verifyStudentSessionToken(
        `${parts[0]}.${Buffer.from(
          JSON.stringify({
            iss: "eve-worker-student",
            aud: "eve-student",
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
  const env = { STUDENT_JWT_SECRET: "secret-disable-check" };
  await d1
    .prepare("INSERT INTO users (id, email, display_name, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, 1)")
    .bind("tg:444333", "", "Blocked Student", Date.now(), Date.now())
    .run();

  const app = createTestWorkerApp(d1, env);
  const res = await app.request("http://localhost/api/auth/telegram-student-session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ telegramUserId: "444333" }),
  });
  assert.equal(res.status, 403);
  const body = await res.json();
  assert.equal(body.code, "ACCOUNT_DISABLED");
});

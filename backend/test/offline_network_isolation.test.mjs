import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import https from "node:https";
import http2 from "node:http2";
import net from "node:net";
import tls from "node:tls";
import dns from "node:dns";
import dgram from "node:dgram";
import { spawnSync } from "node:child_process";
import { Hono } from "hono";
import {
  captureViolationsForTest,
  classifyServiceCategory,
  withMockedFetch,
} from "./support/offlineNetworkGuard.mjs";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { monitoringRoutes, resetHealthCacheForTests } from "../src/routes/monitoring.ts";

const JWKS_URL = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";

test("Offline guard blocks fetch, HTTP/HTTPS, HTTP2, TCP, TLS, DNS and UDP to external targets with redacted categories", async () => {
  const { violations } = await captureViolationsForTest(async () => {
    await assert.rejects(() => fetch(JWKS_URL), /firebase_jwks/);
    await assert.rejects(() => fetch("https://api.telegram.org/botSECRET_TOKEN_123/getMe"), /telegram_api/);
    assert.throws(() => http.request("http://example.com/secret?token=abc"), /external_http/);
    assert.throws(() => https.get("https://oauth2.googleapis.com/token"), /google_oauth/);
    assert.throws(() => http2.connect("https://fcm.googleapis.com"), /firebase_fcm/);
    assert.throws(() => net.connect({ host: "example.com", port: 80 }), /external_network/);
    assert.throws(() => tls.connect({ host: "example.com", port: 443 }), /external_network/);
    await assert.rejects(() => dns.promises.lookup("example.com"), /external_network/);
    await assert.rejects(() => dns.promises.resolve4("example.com"), /external_network/);
    const udp = dgram.createSocket("udp4");
    try {
      assert.throws(() => udp.send(Buffer.from("x"), 53, "1.1.1.1"), /external_network/);
      assert.throws(() => udp.connect(53, "1.1.1.1"), /external_network/);
    } finally {
      udp.close();
    }
  });

  assert.equal(violations.length, 11);
  // Ensure NO secrets, query strings, or tokens leak into violation metadata
  const serialized = JSON.stringify(violations);
  assert.ok(!serialized.includes("SECRET_TOKEN_123"));
  assert.ok(!serialized.includes("token=abc"));
  assert.equal(classifyServiceCategory("https://generativelanguage.googleapis.com/v1beta/models?key=MY_SECRET"), "gemini_api");
});

test("Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard", () => {
  const child = spawnSync(
    process.execPath,
    [
      "--import",
      "./test/support/offlineNetworkGuard.mjs",
      "--input-type=module",
      "-e",
      `try { await fetch("${JWKS_URL}"); } catch { /* swallowed like monitoring.ts runTimedCheck */ }`,
    ],
    { cwd: new URL("..", import.meta.url), encoding: "utf8" }
  );
  assert.equal(child.status, 1, `Expected nonzero exit on caught outbound attempt, got ${child.status}`);
  assert.match(child.stderr, /\[offline-network-guard\] FAIL: 1 unexpected outbound attempt\(s\): fetch:firebase_jwks=1/);
});

test("Offline guard allows isolated loopback HTTP server and in-process Hono requests", async () => {
  const server = http.createServer((_req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true }));
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    const addr = server.address();
    const resp = await fetch(`http://127.0.0.1:${addr.port}/ping`);
    assert.equal(resp.status, 200);
    assert.deepEqual(await resp.json(), { ok: true });
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }

  const app = new Hono();
  app.get("/health", (c) => c.json({ ok: true }));
  const r = await app.request("http://localhost/health");
  assert.equal(r.status, 200);
});

test("monitoring /health JWKS fixture covers verified, unavailable, cache hit, and unmocked capture", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  resetHealthCacheForTests();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES ('owner@eve.test', 1000)").run();
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES ('owner@eve.test', '[]', 'Owner', 1000)").run();

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "u-owner", email: "owner@eve.test", displayName: "Owner", isAdmin: true, emailVerified: true });
    c.env = { DB: d1, FIREBASE_PROJECT_ID: "eve-mock-test", OWNER_EMAILS: "owner@eve.test" };
    await next();
  });
  app.route("/api/admin/system", monitoringRoutes);

  // 1. Success fixture + cache hit (no second JWKS call without refresh=1)
  let calls = 0;
  await withMockedFetch(async (url) => {
    assert.equal(String(url), JWKS_URL);
    calls++;
    return Response.json({ keys: [{ kty: "RSA", kid: "k1", use: "sig", alg: "RS256", n: "AQAB", e: "AQAB" }] });
  }, async () => {
    const r1 = await app.request("http://localhost/api/admin/system/health?refresh=1");
    assert.equal(r1.status, 200);
    const j1 = await r1.json();
    assert.equal(j1.data.firebase_auth.status, "verified");

    const r2 = await app.request("http://localhost/api/admin/system/health");
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.equal(j2.deployment.cached, true);
  });
  assert.equal(calls, 1);

  // 2. Unavailable JWKS fixture -> degraded
  await withMockedFetch(async () => new Response("unavailable", { status: 503 }), async () => {
    const r = await app.request("http://localhost/api/admin/system/health?refresh=1");
    assert.equal(r.status, 200);
    const j = await r.json();
    assert.equal(j.data.firebase_auth.status, "degraded");
  });

  // 3. Unmocked attempt inside runTimedCheck catch block is still captured by offline guard
  const { result: unmockedRes, violations } = await captureViolationsForTest(async () => {
    return app.request("http://localhost/api/admin/system/health?refresh=1");
  });
  assert.equal(unmockedRes.status, 200);
  const unmockedJson = await unmockedRes.json();
  assert.equal(unmockedJson.data.firebase_auth.status, "unavailable");
  assert.equal(violations.length, 1);
  assert.equal(violations[0].category, "firebase_jwks");

  // 4. withMockedFetch reliably restores prior fetch even on throw
  const before = globalThis.fetch;
  await assert.rejects(() => withMockedFetch(async () => Response.json({}), async () => {
    throw new Error("boom");
  }), /boom/);
  assert.equal(globalThis.fetch, before);
});

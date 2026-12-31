import test from "node:test";
import assert from "node:assert/strict";
import workerModule, {
  classifyTlsKeyExchangeGroup,
  inspectRequestTransportSecurity,
} from "../src/index.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const worker = workerModule.default || workerModule;

function makeRequestWithCf(url: string, init: RequestInit = {}, cf?: Record<string, unknown>): Request {
  const req = new Request(url, init);
  if (cf !== undefined) {
    Object.defineProperty(req, "cf", { value: cf, configurable: true });
  }
  return req;
}

test("classifyTlsKeyExchangeGroup distinguishes hybrid PQ, classical, and unknown groups", () => {
  assert.deepEqual(classifyTlsKeyExchangeGroup("X25519MLKEM768"), {
    negotiation: "HYBRID_POST_QUANTUM",
    keyExchangeGroup: "X25519MLKEM768",
  });
  assert.deepEqual(classifyTlsKeyExchangeGroup("SecP256r1MLKEM768"), {
    negotiation: "HYBRID_POST_QUANTUM",
    keyExchangeGroup: "SecP256r1MLKEM768",
  });
  assert.deepEqual(classifyTlsKeyExchangeGroup("SecP384r1MLKEM1024"), {
    negotiation: "HYBRID_POST_QUANTUM",
    keyExchangeGroup: "SecP384r1MLKEM1024",
  });

  for (const group of ["X25519", "X448", "P-256", "P-384", "P-521", "secp256r1", "prime256v1", "ffdhe2048"]) {
    assert.deepEqual(classifyTlsKeyExchangeGroup(group), {
      negotiation: "CLASSICAL",
      keyExchangeGroup: group,
    });
  }

  for (const missing of [undefined, null, "", "   ", "UNK", "unknown", "none", 123, {}]) {
    assert.deepEqual(classifyTlsKeyExchangeGroup(missing), {
      negotiation: "UNKNOWN",
      keyExchangeGroup: null,
    });
  }

  // Draft or unrecognized groups must NOT claim standardized hybrid PQ.
  assert.deepEqual(classifyTlsKeyExchangeGroup("X25519Kyber768Draft00"), {
    negotiation: "UNKNOWN",
    keyExchangeGroup: "X25519Kyber768Draft00",
  });

  // Malformed values are scrubbed rather than echoed.
  assert.deepEqual(classifyTlsKeyExchangeGroup("bad group\n<script>"), {
    negotiation: "UNKNOWN",
    keyExchangeGroup: null,
  });
});

test("inspectRequestTransportSecurity never infers hybrid PQ from TLS 1.3 alone", () => {
  const tls13Only = makeRequestWithCf("https://eve.test/api/diag/d1", {}, { tlsVersion: "TLSv1.3" });
  assert.deepEqual(inspectRequestTransportSecurity(tls13Only), {
    negotiation: "UNKNOWN",
    keyExchangeGroup: null,
    tlsVersion: "TLSv1.3",
    postEdgeObservation: true,
  });

  const hybrid = makeRequestWithCf(
    "https://eve.test/api/diag/d1",
    {},
    { tlsClientKeyExchangeGroup: "X25519MLKEM768", tlsVersion: "TLSv1.3" }
  );
  assert.deepEqual(inspectRequestTransportSecurity(hybrid), {
    negotiation: "HYBRID_POST_QUANTUM",
    keyExchangeGroup: "X25519MLKEM768",
    tlsVersion: "TLSv1.3",
    postEdgeObservation: true,
  });

  const invalidTls = makeRequestWithCf(
    "https://eve.test/api/diag/d1",
    {},
    { tlsClientKeyExchangeGroup: "X25519", tlsVersion: "TLSv9.9-bogus" }
  );
  assert.deepEqual(inspectRequestTransportSecurity(invalidTls), {
    negotiation: "CLASSICAL",
    keyExchangeGroup: "X25519",
    tlsVersion: null,
    postEdgeObservation: true,
  });

  const noCf = makeRequestWithCf("https://eve.test/api/diag/d1");
  assert.deepEqual(inspectRequestTransportSecurity(noCf), {
    negotiation: "UNKNOWN",
    keyExchangeGroup: null,
    tlsVersion: null,
    postEdgeObservation: true,
  });
});

test("/api/diag/d1 reports transport metadata read-only with zero D1 writes and safe headers/errors", async () => {
  const { sqlite, d1 } = isolatedD1();
  const executedSql: string[] = [];
  const trackedD1 = {
    prepare(sql: string) {
      executedSql.push(sql);
      return d1.prepare(sql);
    },
    batch: d1.batch ? d1.batch.bind(d1) : undefined,
  };
  const env = {
    DB: trackedD1 as unknown as D1Database,
    FIREBASE_PROJECT_ID: "test-project",
    DIAGNOSTIC_KEY: "synth-diag-key-transport-test-123456",
  };

  try {
    // 1. Unauthenticated caller gets 401 with security headers and no transport disclosure
    const unauth = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/diag/d1",
        {},
        { tlsClientKeyExchangeGroup: "X25519MLKEM768", tlsVersion: "TLSv1.3" }
      ),
      env,
      {}
    );
    assert.equal(unauth.status, 401);
    assert.equal(unauth.headers.get("Cache-Control"), "no-store");
    assert.equal(unauth.headers.get("X-Content-Type-Options"), "nosniff");
    assert.equal(unauth.headers.get("Referrer-Policy"), "no-referrer");
    const unauthBody = await unauth.json() as Record<string, unknown>;
    assert.equal(unauthBody.transport, undefined);

    // 2. Authorized hybrid connection
    const hybridRes = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/diag/d1",
        {
          headers: {
            "X-Diagnostic-Key": env.DIAGNOSTIC_KEY,
            "cf-connecting-ip": "203.0.113.42",
            "X-Student-Id": "tg:99999",
          },
        },
        { tlsClientKeyExchangeGroup: "X25519MLKEM768", tlsVersion: "TLSv1.3" }
      ),
      env,
      {}
    );
    assert.equal(hybridRes.status, 200);
    assert.equal(hybridRes.headers.get("Cache-Control"), "no-store");
    assert.equal(hybridRes.headers.get("X-Content-Type-Options"), "nosniff");
    assert.equal(hybridRes.headers.get("Referrer-Policy"), "no-referrer");
    const hybridBody = await hybridRes.json() as Record<string, any>;
    assert.deepEqual(hybridBody.transport, {
      negotiation: "HYBRID_POST_QUANTUM",
      keyExchangeGroup: "X25519MLKEM768",
      tlsVersion: "TLSv1.3",
      postEdgeObservation: true,
    });
    const serialized = JSON.stringify(hybridBody.transport);
    assert.equal(serialized.includes("203.0.113.42"), false);
    assert.equal(serialized.includes("99999"), false);
    assert.equal(serialized.includes(env.DIAGNOSTIC_KEY), false);

    // 3. Authorized classical connection
    const classicalRes = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/health/d1",
        { headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY } },
        { tlsClientKeyExchangeGroup: "X25519", tlsVersion: "TLSv1.3" }
      ),
      env,
      {}
    );
    assert.equal(classicalRes.status, 200);
    assert.equal(classicalRes.headers.get("Cache-Control"), "no-store");
    const classicalBody = await classicalRes.json() as Record<string, any>;
    assert.equal(classicalBody.transport.negotiation, "CLASSICAL");
    assert.equal(classicalBody.transport.keyExchangeGroup, "X25519");

    // 4. Authorized request with missing metadata reports UNKNOWN
    const unknownRes = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/diag/d1",
        { headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY } }
      ),
      env,
      {}
    );
    assert.equal(unknownRes.status, 200);
    assert.equal(unknownRes.headers.get("Cache-Control"), "no-store");
    const unknownBody = await unknownRes.json() as Record<string, any>;
    assert.equal(unknownBody.transport.negotiation, "UNKNOWN");
    assert.equal(unknownBody.transport.keyExchangeGroup, null);

    // Zero D1 writes across all diagnostic calls
    assert.equal(
      executedSql.some((sql) => /\b(INSERT|UPDATE|DELETE|ALTER|DROP|CREATE)\b/i.test(sql)),
      false,
      "Diagnostic transport observability must perform zero D1 writes"
    );

    // 5. Public /api/health does NOT expose transport metadata
    const pubHealth = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/health",
        {},
        { tlsClientKeyExchangeGroup: "X25519MLKEM768", tlsVersion: "TLSv1.3" }
      ),
      env,
      {}
    );
    assert.equal(pubHealth.status, 200);
    assert.equal(pubHealth.headers.get("X-Content-Type-Options"), "nosniff");
    const pubBody = await pubHealth.json() as Record<string, unknown>;
    assert.equal(pubBody.transport, undefined);

    // 6. D1 failure returns sanitized 500 error without raw SQL/internal message
    const brokenEnv = {
      ...env,
      DB: {
        prepare() {
          return {
            async first() {
              throw new Error("SQLITE_SECRET_INTERNAL_DETAIL_12345");
            },
            async all() {
              throw new Error("SQLITE_SECRET_INTERNAL_DETAIL_12345");
            },
          };
        },
      } as unknown as D1Database,
    };
    const diagErr = await worker.fetch(
      new Request("https://eve.test/api/diag/d1", {
        headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY },
      }),
      brokenEnv,
      {}
    );
    assert.equal(diagErr.status, 500);
    assert.equal(diagErr.headers.get("Cache-Control"), "no-store");
    assert.equal(diagErr.headers.get("X-Content-Type-Options"), "nosniff");
    assert.equal(diagErr.headers.get("Referrer-Policy"), "no-referrer");
    const diagErrText = await diagErr.text();
    assert.equal(diagErrText.includes("SQLITE_SECRET_INTERNAL_DETAIL_12345"), false);

    const floatErr = await worker.fetch(new Request("https://eve.test/api/floating-link"), brokenEnv, {});
    assert.equal(floatErr.status, 500);
    const floatErrText = await floatErr.text();
    assert.equal(floatErrText.includes("SQLITE_SECRET_INTERNAL_DETAIL_12345"), false);
  } finally {
    sqlite.close();
  }
});

test("all protected diagnostic aliases enforce Cache-Control: no-store, auth, RBAC, and sanitized errors while preserving public caching", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  const executedSql: string[] = [];
  const trackedD1 = {
    prepare(sql: string) {
      executedSql.push(sql);
      return d1.prepare(sql);
    },
    batch: d1.batch ? d1.batch.bind(d1) : undefined,
  };
  const email = "diag-cache-admin@example.test";
  const pair = await crypto.subtle.generateKey(
    {
      name: "RSASSA-PKCS1-v1_5",
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: "SHA-256",
    },
    true,
    ["sign", "verify"]
  );
  const jwk = {
    ...(await crypto.subtle.exportKey("jwk", pair.publicKey)),
    kid: "diag-cache-key",
    alg: "RS256",
    use: "sig",
  };
  t.mock.method(globalThis, "fetch", async () =>
    new Response(JSON.stringify({ keys: [jwk] }), { headers: { "Cache-Control": "max-age=300" } })
  );

  const mintToken = async (claims: Record<string, unknown> = {}) => {
    const now = Math.floor(Date.now() / 1000);
    const header = Buffer.from(JSON.stringify({ alg: "RS256", kid: jwk.kid })).toString("base64url");
    const payload = Buffer.from(
      JSON.stringify({
        iss: "https://securetoken.google.com/test-project",
        aud: "test-project",
        sub: "diag-cache-uid",
        email,
        email_verified: true,
        iat: now,
        auth_time: now,
        exp: now + 3600,
        ...claims,
      })
    ).toString("base64url");
    const sig = await crypto.subtle.sign(
      "RSASSA-PKCS1-v1_5",
      pair.privateKey,
      new TextEncoder().encode(`${header}.${payload}`)
    );
    return `${header}.${payload}.${Buffer.from(sig).toString("base64url")}`;
  };

  const memoryStore = new Map<string, Uint8Array>();
  const mockBucket = {
    async put(key: string, value: ArrayBuffer | Uint8Array | string) {
      const bytes =
        value instanceof Uint8Array
          ? value
          : typeof value === "string"
            ? new TextEncoder().encode(value)
            : new Uint8Array(value);
      memoryStore.set(key, bytes);
    },
    async delete(keys: string | string[]) {
      for (const k of Array.isArray(keys) ? keys : [keys]) {
        memoryStore.delete(k);
      }
    },
    async get(key: string) {
      const val = memoryStore.get(key);
      return val ? { arrayBuffer: async () => val.buffer } : null;
    },
  };

  const env = {
    DB: trackedD1 as unknown as D1Database,
    FIREBASE_PROJECT_ID: "test-project",
    DIAGNOSTIC_KEY: "synth-diag-key-all-aliases-123456",
    EMOJI_BUCKET: mockBucket as unknown as R2Bucket,
  };

  const diagPaths = [
    "/api/diag/d1",
    "/api/health/d1",
    "/api/diag/storage",
    "/api/health/storage",
  ];

  const assertPrivateHeaders = (res: Response, path: string, label: string) => {
    assert.equal(res.headers.get("Cache-Control"), "no-store", `${path} (${label}) missing Cache-Control: no-store`);
    assert.equal(res.headers.get("X-Content-Type-Options"), "nosniff", `${path} (${label}) missing nosniff`);
    assert.equal(res.headers.get("Referrer-Policy"), "no-referrer", `${path} (${label}) missing no-referrer`);
  };

  try {
    const adminToken = await mintToken();
    sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(email, 1);
    sqlite.prepare("INSERT INTO admin_rights (email, rights, updated_at) VALUES (?, ?, ?)")
      .run(email, JSON.stringify(["manage_questions"]), 1);

    for (const path of diagPaths) {
      // Missing credentials -> 401 no-store
      const missingRes = await worker.fetch(new Request(`https://eve.test${path}`), env, {});
      assert.equal(missingRes.status, 401, `${path} missing creds`);
      assertPrivateHeaders(missingRes, path, "missing");

      // Invalid diagnostic key -> 401 no-store
      const badKeyRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { "X-Diagnostic-Key": "wrong-key" } }),
        env,
        {}
      );
      assert.equal(badKeyRes.status, 401, `${path} wrong key`);
      assertPrivateHeaders(badKeyRes, path, "bad-key");

      // Malformed bearer token -> 401 no-store
      const malformedRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { Authorization: "Bearer not-a-jwt" } }),
        env,
        {}
      );
      assert.equal(malformedRes.status, 401, `${path} malformed bearer`);
      assertPrivateHeaders(malformedRes, path, "malformed");

      // Valid admin without view_analytics_logs -> 401 no-store
      const noRightRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { Authorization: `Bearer ${adminToken}` } }),
        env,
        {}
      );
      assert.equal(noRightRes.status, 401, `${path} missing view_analytics_logs`);
      assertPrivateHeaders(noRightRes, path, "missing-right");
    }

    // Grant view_analytics_logs -> all 4 aliases succeed with no-store
    sqlite.prepare("UPDATE admin_rights SET rights = ? WHERE email = ?")
      .run(JSON.stringify(["view_analytics_logs"]), email);
    for (const path of diagPaths) {
      const okRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { Authorization: `Bearer ${adminToken}` } }),
        env,
        {}
      );
      assert.equal(okRes.status, 200, `${path} authorized admin`);
      assertPrivateHeaders(okRes, path, "authorized-admin");
      const body = await okRes.json() as Record<string, unknown>;
      assert.equal(body.success, true);
    }

    // Disabled admin -> 401 no-store on all aliases
    sqlite.prepare(
      "INSERT INTO users (id, email, display_name, dob, category, disabled, created_at, last_active) VALUES (?, ?, ?, '', 'General', 1, 1, 1)"
    ).run("diag-cache-uid", email, "Disabled");
    for (const path of diagPaths) {
      const disabledRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { Authorization: `Bearer ${adminToken}` } }),
        env,
        {}
      );
      assert.equal(disabledRes.status, 401, `${path} disabled admin`);
      assertPrivateHeaders(disabledRes, path, "disabled");
    }

    // Storage diagnostic unconfigured -> 500 no-store
    const noStorageEnv = { ...env, EMOJI_BUCKET: undefined };
    for (const path of ["/api/diag/storage", "/api/health/storage"]) {
      const errRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY } }),
        noStorageEnv,
        {}
      );
      assert.equal(errRes.status, 500, `${path} unconfigured`);
      assertPrivateHeaders(errRes, path, "unconfigured-500");
    }

    // Storage diagnostic thrown error -> sanitized 500 no-store
    const throwingBucketEnv = {
      ...env,
      EMOJI_BUCKET: {
        async put() {
          throw new Error("INTERNAL_BUCKET_SECRET_DETAIL_999");
        },
        async delete() {},
      } as unknown as R2Bucket,
    };
    for (const path of ["/api/diag/storage", "/api/health/storage"]) {
      const errRes = await worker.fetch(
        new Request(`https://eve.test${path}`, { headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY } }),
        throwingBucketEnv,
        {}
      );
      assert.equal(errRes.status, 500, `${path} throwing`);
      assertPrivateHeaders(errRes, path, "throwing-500");
      const text = await errRes.text();
      assert.equal(text.includes("INTERNAL_BUCKET_SECRET_DETAIL_999"), false);
    }

    // Zero D1 writes from any diagnostic handler call (only test setup wrote to sqlite directly)
    assert.equal(
      executedSql.some((sql) => /\b(INSERT|UPDATE|DELETE|ALTER|DROP|CREATE)\b/i.test(sql)),
      false,
      "Diagnostic routes must perform zero D1 writes"
    );

    // Public legal page keeps its existing public cache header (not overridden by no-store)
    const legalRes = await worker.fetch(new Request("https://eve.test/legal/privacy"), env, {});
    assert.equal(legalRes.headers.get("Cache-Control"), "public, max-age=300");

    // Public /api/health does NOT gain no-store or expose transport metadata
    const pubHealth = await worker.fetch(
      makeRequestWithCf(
        "https://eve.test/api/health",
        {},
        { tlsClientKeyExchangeGroup: "X25519MLKEM768", tlsVersion: "TLSv1.3" }
      ),
      env,
      {}
    );
    assert.equal(pubHealth.status, 200);
    assert.equal(pubHealth.headers.get("Cache-Control"), null);
    assert.equal((await pubHealth.json() as Record<string, unknown>).transport, undefined);
  } finally {
    sqlite.close();
  }
});

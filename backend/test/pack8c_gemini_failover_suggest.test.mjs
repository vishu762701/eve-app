import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  COOLDOWN_429_MS,
  COOLDOWN_AUTH_MS,
  COOLDOWN_GROUNDING_MS,
  isGroundingCoolingDown,
  isKeyModelCoolingDown,
  PER_ADMIN_HOURLY_LIMIT,
  PER_ADMIN_SUGGEST_HOURLY_LIMIT,
  resetGeminiFailoverStateForTests,
  resolveGeminiKeys,
  resolveGeminiModelLadder,
  SUGGEST_ENDPOINT,
} from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { approvedClassifier } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";
const LIMITED_ADMIN_EMAIL = "mod@eve.test";
const KEY_1 = "secret-gemini-key-one-xyz-9991";
const KEY_2 = "secret-gemini-key-two-xyz-9992";
const KEY_3 = "secret-gemini-key-three-xyz-9993";
const KEY_4 = "secret-gemini-key-four-xyz-9994";
const KEY_LEGACY = "secret-gemini-key-legacy-9995";

function createHarness(db, actorState, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorState.user) {
      c.set("user", { ...actorState.user });
    }
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));

  const env = {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY_1: KEY_1,
    GEMINI_API_KEY_2: KEY_2,
    GEMINI_API_KEY_3: KEY_3,
    GEMINI_API_KEY_4: KEY_4,
    ...envOverrides,
  };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(LIMITED_ADMIN_EMAIL, now);
  sqlite
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(LIMITED_ADMIN_EMAIL, JSON.stringify(["moderate_feedback"]), "Moderator", now);
}

function parseGeminiCall(url) {
  const u = new URL(String(url));
  const match = u.pathname.match(/\/models\/([^/:]+):generateContent/);
  return {
    model: match ? decodeURIComponent(match[1]) : "",
    key: u.searchParams.get("key") || "",
  };
}

function geminiJsonResponse(obj, groundingUrls = []) {
  return new Response(
    JSON.stringify({
      candidates: [
        {
          content: { parts: [{ text: JSON.stringify(obj) }] },
          groundingMetadata:
            groundingUrls.length > 0
              ? { groundingChunks: groundingUrls.map((uri) => ({ web: { uri } })) }
              : undefined,
        },
      ],
    }),
    { status: 200, headers: { "Content-Type": "application/json" } }
  );
}

test("resolveGeminiKeys orders GEMINI_API_KEY_1..4 then legacy fallback, trims blanks, and deduplicates", () => {
  const keys = resolveGeminiKeys({
    DB: {},
    FIREBASE_PROJECT_ID: "test",
    GEMINI_API_KEY_1: `  ${KEY_1}  `,
    GEMINI_API_KEY_2: "",
    GEMINI_API_KEY_3: KEY_1, // duplicate of key_1 -> dropped
    GEMINI_API_KEY_4: KEY_4,
    GEMINI_API_KEY: KEY_LEGACY,
  });
  assert.deepEqual(keys, [
    { slot: "key_1", key: KEY_1 },
    { slot: "key_4", key: KEY_4 },
    { slot: "key_default", key: KEY_LEGACY },
  ]);

  assert.deepEqual(
    resolveGeminiModelLadder({ DB: {}, FIREBASE_PROJECT_ID: "test" }),
    ["gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite"]
  );
  assert.deepEqual(
    resolveGeminiModelLadder({ DB: {}, FIREBASE_PROJECT_ID: "test", GEMINI_MODEL: "gemini-3.8-flash" }),
    ["gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite"]
  );
  assert.deepEqual(
    resolveGeminiModelLadder({ DB: {}, FIREBASE_PROJECT_ID: "test", GEMINI_MODEL: "gemini-3.9-flash" }),
    ["gemini-3.9-flash", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite"]
  );
});

test("Failover rotates keys on the SAME highest model on non-grounded 429/401/403, breaks inner loop on 404, cools down failing slots, and never leaks keys", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_100_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  // 1. Genuine non-grounded 429 on key_1 -> rotates to key_2 on SAME gemini-3.8-flash!
  const calls1 = [];
  const h1 = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url) => {
        const info = parseGeminiCall(url);
        calls1.push(info);
        if (info.key === KEY_1 && info.model === "gemini-3.8-flash") {
          return new Response("RESOURCE_EXHAUSTED", { status: 429 });
        }
        return geminiJsonResponse({
          suggestions: [
            { officialName: "RPSC RAS Prelims", conductingBoard: "RPSC", category: "RAS / State PCS", questionCount: 150, totalMarks: 200, timeLimitMinutes: 180, marksPerQuestion: "4/3", negativeMarkFraction: "1/3" },
          ],
        });
      },
    }
  );
  const r1 = await h1.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "RPSC RAS" }),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.modelUsed, "gemini-3.8-flash");
  assert.equal(j1.data.keySlot, "key_2");
  assert.equal(calls1.length, 2);
  assert.equal(calls1[0].model, "gemini-3.8-flash");
  assert.equal(calls1[1].model, "gemini-3.8-flash");
  assert.equal(isKeyModelCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_429_MS - 1), true);
  assert.equal(isKeyModelCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_429_MS + 1), false);
  const body1Str = JSON.stringify(j1);
  for (const k of [KEY_1, KEY_2, KEY_3, KEY_4]) {
    assert.equal(body1Str.includes(k), false, "Response must never leak raw API keys");
  }

  // 2. 404 on gemini-3.8-flash MUST break inner key loop immediately (only 1 call on 2.5-flash!) and step down to gemini-3.6-flash
  resetGeminiFailoverStateForTests();
  const calls2 = [];
  const h2 = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url) => {
        const info = parseGeminiCall(url);
        calls2.push(info);
        if (info.model === "gemini-3.8-flash") {
          return new Response("models/gemini-3.8-flash is not found", { status: 404 });
        }
        return geminiJsonResponse({
          suggestions: [
            { officialName: "JEE Main", conductingBoard: "NTA", category: "Medical & Engineering", questionCount: 75, totalMarks: 300, timeLimitMinutes: 180, marksPerQuestion: "4", negativeMarkFraction: "1/4" },
          ],
        });
      },
    }
  );
  const r2 = await h2.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "JEE" }),
  });
  assert.equal(r2.status, 200);
  const j2 = await r2.json();
  assert.equal(j2.data.modelUsed, "gemini-3.6-flash");
  assert.equal(j2.data.keySlot, "key_1");
  assert.equal(calls2.filter((c) => c.model === "gemini-3.8-flash").length, 1, "404 must not retry all 4 keys on dead model");
  assert.equal(calls2.length, 2);

  // 3. 401/403 puts key on 15-min cooldown and rotates to next key on same model
  resetGeminiFailoverStateForTests();
  const h3 = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url) => {
        const info = parseGeminiCall(url);
        if (info.key === KEY_1) return new Response("API key not valid", { status: 401 });
        if (info.key === KEY_2) return new Response("Permission denied", { status: 403 });
        return geminiJsonResponse({
          suggestions: [{ officialName: "UP Police SI", conductingBoard: "UPPRPB", category: "Police & Defence" }],
        });
      },
    }
  );
  const r3 = await h3.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "UP Police" }),
  });
  assert.equal(r3.status, 200);
  const j3 = await r3.json();
  assert.equal(j3.data.keySlot, "key_3");
  assert.equal(isKeyModelCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_AUTH_MS - 1), true);
  assert.equal(isKeyModelCoolingDown("key_2", "gemini-3.8-flash", now + COOLDOWN_AUTH_MS - 1), true);

  // 4. All 4 keys return non-grounded 429 -> crisp diagnostic message without leaking any key
  resetGeminiFailoverStateForTests();
  const h4 = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async () => new Response("RESOURCE_EXHAUSTED", { status: 429 }),
    }
  );
  const r4 = await h4.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "NEET UG" }),
  });
  assert.equal(r4.status, 429);
  const j4 = await r4.json();
  assert.match(j4.error, /All 4 Gemini keys exhausted quota \(429\)/);
  for (const k of [KEY_1, KEY_2, KEY_3, KEY_4]) {
    assert.equal(JSON.stringify(j4).includes(k), false);
  }

  // 5. No keys configured -> crisp 503 message
  resetGeminiFailoverStateForTests();
  const hNone = createHarness(
    d1,
    actor,
    { GEMINI_API_KEY_1: "", GEMINI_API_KEY_2: "", GEMINI_API_KEY_3: "", GEMINI_API_KEY_4: "", GEMINI_API_KEY: "" },
    { now: () => now, fetchImpl: async () => { throw new Error("Should not call fetch"); } }
  );
  const rNone = await hNone.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "SSC CGL" }),
  });
  assert.equal(rNone.status, 503);
  const jNone = await rNone.json();
  assert.match(jNone.error, /No Gemini API keys configured on Worker/);
});

test("exam-suggest enforces RBAC, validation, runs directly WITHOUT google_search tools, dedupes, caches, logs keySlot, and uses separate 60/hr budget", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_200_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: null };

  let fetchCount = 0;
  const h = createHarness(
    d1,
    actor,
    { GEMINI_DAILY_CAP: "100" },
    {
      now: () => now,
      fetchImpl: async (_url, init) => {
        fetchCount++;
        const body = JSON.parse(String(init?.body || "{}"));
        assert.equal(body.tools, undefined, "exam-suggest MUST NOT send tools: [{ google_search: {} }]");
        return geminiJsonResponse({
          suggestions: [
            { officialName: "JEE Advanced", conductingBoard: "IIT (Organizing Institute)", category: "Medical & Engineering", questionCount: 54, totalMarks: 180, timeLimitMinutes: 180, marksPerQuestion: "10/3", negativeMarkFraction: "1/3", officialWebsiteUrl: "https://jeeadv.ac.in/" },
            { officialName: "jee advanced", conductingBoard: "Duplicate", category: "General" },
            { officialName: "JEE Main", conductingBoard: "NTA", category: "Medical & Engineering", questionCount: 75, totalMarks: 300, timeLimitMinutes: 180, marksPerQuestion: "4", negativeMarkFraction: "1/4", officialWebsiteUrl: "https://jeemain.nta.nic.in/" },
            { officialName: "RPSC RAS Prelims", conductingBoard: "RPSC", category: "RAS / State PCS", questionCount: 150, totalMarks: 200, timeLimitMinutes: 180, marksPerQuestion: "4/3", negativeMarkFraction: "1/3" },
          ],
        });
      },
    }
  );

  // 401 unauthenticated
  const r401 = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "JEE" }),
  });
  assert.equal(r401.status, 401);

  // 403 missing manage_exams
  actor.user = { uid: "m1", email: LIMITED_ADMIN_EMAIL, isAdmin: true };
  const r403 = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "JEE" }),
  });
  assert.equal(r403.status, 403);

  // 400 validation (<2 chars, >80 chars)
  actor.user = { uid: "o1", email: OWNER_EMAIL, isAdmin: true };
  const rShort = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "J" }),
  });
  assert.equal(rShort.status, 400);

  const rLong = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "A".repeat(81) }),
  });
  assert.equal(rLong.status, 400);

  // Direct single non-grounded call on key_1
  const rOk = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "  JEE  " }),
  });
  assert.equal(rOk.status, 200);
  const jOk = await rOk.json();
  assert.equal(jOk.data.cached, false);
  assert.equal(jOk.data.grounded, false);
  assert.equal(jOk.data.keySlot, "key_1");
  assert.equal(jOk.data.modelUsed, "gemini-3.8-flash");
  assert.equal(jOk.data.suggestions.length, 3, "Duplicate suggestion must be deduped");
  assert.equal(jOk.data.suggestions[0].shortMeta, "54 Qs \u2022 Medical & Engineering");
  assert.equal(jOk.data.suggestions[0].verificationStatus, "unverified");
  assert.equal(jOk.data.suggestions[2].advisoryFifthOption.suggested, true, "RPSC must trigger Option E advisory");
  assert.equal(fetchCount, 1, "Direct non-grounded suggest must execute in a single call");

  // Repeated lowercase/uppercase query hits cache (0 extra Gemini calls!)
  const rCache = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "jee" }),
  });
  assert.equal(rCache.status, 200);
  const jCache = await rCache.json();
  assert.equal(jCache.data.cached, true);
  assert.equal(fetchCount, 1);

  // Audit log records EXAM_AI_SUGGEST with safe keySlot and NO raw keys
  const audits = sqlite.prepare("SELECT action_type, metadata FROM admin_audit_log WHERE action_type = 'EXAM_AI_SUGGEST'").all();
  assert.equal(audits.length, 2);
  const meta0 = JSON.parse(audits[0].metadata);
  assert.equal(meta0.keySlot, "key_1");
  assert.equal(meta0.modelUsed, "gemini-3.8-flash");
  for (const k of [KEY_1, KEY_2, KEY_3, KEY_4]) {
    assert.equal(audits[0].metadata.includes(k), false);
  }

  // Separate suggest hourly budget (60/hr) must NOT consume heavy lookup 20/hr budget
  const insertUsage = sqlite.prepare(
    "INSERT INTO ai_copilot_usage (id, admin_email, endpoint, mode, status, model_used, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
  );
  for (let i = 0; i < PER_ADMIN_HOURLY_LIMIT + 5; i++) {
    insertUsage.run(`sug-${i}`, OWNER_EMAIL, SUGGEST_ENDPOINT, "search", "ok", "gemini-3.8-flash", now - 1000);
  }
  const rHeavy = await h.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "SSC CGL" }),
  });
  assert.notEqual(rHeavy.status, 429, "Suggest calls must not exhaust the 20/hr heavy lookup budget");

  // Fill remaining suggest budget to hit exact 60/hr -> 429
  const currentSugCount = sqlite
    .prepare("SELECT COUNT(*) AS cnt FROM ai_copilot_usage WHERE endpoint = ? AND status NOT IN ('cache_hit', 'rate_limited')")
    .get(SUGGEST_ENDPOINT).cnt;
  for (let i = currentSugCount; i < PER_ADMIN_SUGGEST_HOURLY_LIMIT; i++) {
    insertUsage.run(`sug-fill-${i}`, OWNER_EMAIL, SUGGEST_ENDPOINT, "search", "ok", "gemini-3.8-flash", now - 1000);
  }
  const rSug429 = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "GATE CSE" }),
  });
  assert.equal(rSug429.status, 429);
  assert.ok(rSug429.headers.get("Retry-After"));
});

test("syllabus-fetch and syllabus-topics rotate across GEMINI_API_KEY_1..4 cleanly", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_300_000_000;
  seedAdmins(sqlite, now);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes) VALUES (?, ?, ?, ?, ?)")
    .run("exam-pack8c", "RPSC 2nd Grade", "Teaching", 150, 150);

  const actor = { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } };
  const h = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      classifyOfficialPdf: approvedClassifier(),
      fetchImpl: async (url) => {
        const u = String(url);
        if (u.startsWith("https://rpsc.rajasthan.gov.in")) {
          return new Response("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n", {
            status: 200,
            headers: { "Content-Type": "application/pdf" },
          });
        }
        const info = parseGeminiCall(u);
        if (info.key === KEY_1) {
          return new Response("RESOURCE_EXHAUSTED", { status: 429 });
        }
        if (info.model === "gemini-3.8-flash" && u.includes(":generateContent")) {
          return geminiJsonResponse({
            syllabusOutline: "Unit 1: Rajasthan History\nUnit 2: Polity",
            units: [
              { id: "U1", text: "Rajasthan History" },
              { id: "U2", text: "Polity" },
            ],
            officialYear: 2026,
            scannedOrGarbled: false,
          });
        }
        return new Response("unexpected", { status: 500 });
      },
    }
  );

  const rFetch = await h.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "exam-pack8c", mode: "url", officialUrl: "https://rpsc.rajasthan.gov.in/syllabus.pdf" }),
  });
  assert.equal(rFetch.status, 200);
  const jFetch = await rFetch.json();
  assert.equal(jFetch.data.keySlot, "key_2");
  assert.equal(jFetch.data.modelUsed, "gemini-3.8-flash");
});

test("Pack 9A: free-tier grounding 429 separates grounding cooldown from regular cooldown and falls back seamlessly on SAME key_1", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_400_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } };

  let groundedCalls = 0;
  let plainCalls = 0;
  const h = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const info = parseGeminiCall(url);
        const body = JSON.parse(String(init?.body || "{}"));
        if (Array.isArray(body.tools) && body.tools.length > 0) {
          groundedCalls++;
          return new Response(
            JSON.stringify({
              error: {
                code: 429,
                status: "RESOURCE_EXHAUSTED",
                message: "Quota exceeded for metric: search_grounding_requests, limit: 0",
              },
            }),
            { status: 429 }
          );
        }
        plainCalls++;
        assert.equal(info.key, KEY_1, "Non-grounded fallback must reuse SAME fresh key_1");
        assert.equal(info.model, "gemini-3.8-flash");
        return geminiJsonResponse({
          officialName: "RRB NTPC",
          conductingBoard: "RRB",
          category: "Railways",
          questionCount: 100,
          totalMarks: 100,
          timeLimitMinutes: 90,
          marksPerQuestion: "1",
          negativeMarkFraction: "1/3",
        });
      },
    }
  );

  // First lookup: 1 grounded 429 -> grounding cooldown ONLY -> immediate non-grounded success on key_1!
  const r1 = await h.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "RRB NTPC" }),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.keySlot, "key_1");
  assert.equal(j1.data.modelUsed, "gemini-3.8-flash");
  assert.equal(j1.data.verificationStatus, "unverified");
  assert.equal(groundedCalls, 1);
  assert.equal(plainCalls, 1);
  assert.equal(isKeyModelCoolingDown("key_1", "gemini-3.8-flash", now + 1000), false, "Regular cooldown MUST stay clear");
  assert.equal(isGroundingCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_GROUNDING_MS - 1), true);

  // Second lookup during grounding cooldown skips doomed grounded call completely (0 extra groundedCalls!)
  const r2 = await h.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "SSC CHSL" }),
  });
  assert.equal(r2.status, 200);
  assert.equal(groundedCalls, 1, "Must skip grounded call while grounding cooldown is active");
  assert.equal(plainCalls, 2);

  // Cooldown expires cleanly after COOLDOWN_GROUNDING_MS
  assert.equal(isGroundingCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_GROUNDING_MS + 1), false);
});

test("EVE-4B Batch 2.2: transient HTTP 503 rotates across alternate models instead of exhausting all 3 attempts on one failing model", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_500_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } };

  const calledModels = [];
  const h = createHarness(
    d1,
    actor,
    {
      GEMINI_API_KEY_1: KEY_1,
      GEMINI_API_KEY_2: KEY_2,
      GEMINI_API_KEY_3: KEY_3,
      GEMINI_MODEL: "gemini-3.8-flash",
    },
    {
      now: () => now,
      fetchImpl: async (url) => {
        const info = parseGeminiCall(url);
        calledModels.push(info.model);
        if (info.model === "gemini-3.8-flash") {
          return new Response("Service Unavailable", { status: 503 });
        }
        return geminiJsonResponse({
          suggestions: [{ officialName: "TNPSC Group 2", conductingBoard: "TNPSC", category: "RAS / State PCS", officialWebsiteUrl: "https://tnpsc.gov.in/" }],
        });
      },
    }
  );

  const res = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "TNPSC Group 2" }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.suggestions[0].officialName, "TNPSC Group 2");
  // Must have tried gemini-3.8-flash ONCE and rotated immediately to an alternate model!
  assert.equal(calledModels.filter((m) => m === "gemini-3.8-flash").length, 1);
  assert.ok(calledModels.length >= 2 && calledModels[1] !== "gemini-3.8-flash");
});

test("EVE-4B Batch 2.2: non-catalog universal query triggers independent official-source fallback when Gemini is unconfigured", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_600_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } };

  const h = createHarness(
    d1,
    actor,
    {
      GEMINI_API_KEY_1: "",
      GEMINI_API_KEY_2: "",
      GEMINI_API_KEY_3: "",
      GEMINI_API_KEY_4: "",
      GEMINI_API_KEY: "",
      TAVILY_API_KEY_1: "tvly-fallback-test",
    },
    {
      now: () => now,
      fetchImpl: async (url) => {
        if (String(url).includes("api.tavily.com/search")) {
          return new Response(JSON.stringify({
            results: [
              { title: "TNPSC Group 4 Official Syllabus 2026", url: "https://tnpsc.gov.in/english/syllabus.aspx", content: "Official syllabus" },
              { title: "TNPSC Coaching Blog", url: "https://testbook.com/tnpsc-group-4", content: "Coaching spam" },
            ],
            usage: { credits: 1 },
          }), { status: 200, headers: { "Content-Type": "application/json" } });
        }
        throw new Error(`Unexpected URL ${url}`);
      },
    }
  );

  const res = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "TNPSC Group 4" }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.aiEnrichmentStatus, "unavailable");
  assert.equal(json.data.diagnostics?.errorCode, "AI_NOT_CONFIGURED");
  assert.equal(json.data.diagnostics?.configuredKeyCount, 0);
  assert.ok(json.data.identityCards.length >= 1);
  assert.equal(json.data.identityCards[0].officialDomain, "tnpsc.gov.in");
  assert.equal(json.data.identityCards.some((c) => /testbook/i.test(c.officialDomain)), false);
  assert.ok(!JSON.stringify(json).includes("tvly-fallback-test"));
});

test("EVE-4B Batch 2.2 review: non-allowlisted Gemini URL stays unverified (never issuer_backed)", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_700_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } };

  const h = createHarness(
    d1,
    actor,
    {
      GEMINI_API_KEY_1: KEY_1,
      GEMINI_MODEL: "gemini-3.8-flash",
    },
    {
      now: () => now,
      fetchImpl: async () =>
        geminiJsonResponse({
          suggestions: [
            {
              officialName: "Unofficial Blog Exam",
              conductingBoard: "Blog",
              category: "General",
              officialWebsiteUrl: "https://myrandomblog.example/syllabus",
            },
          ],
        }),
    }
  );

  const res = await h.req(SUGGEST_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: "Unofficial Blog Exam" }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.suggestions[0].identityVerificationStatus, "unverified");
  assert.equal(json.data.suggestions[0].documentVerificationStatus, "unverified");
});

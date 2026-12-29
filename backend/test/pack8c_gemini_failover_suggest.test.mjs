import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  COOLDOWN_429_MS,
  COOLDOWN_AUTH_MS,
  isKeyModelCoolingDown,
  resetGeminiFailoverStateForTests,
  resolveGeminiKeys,
  resolveGeminiModelLadder,
} from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const KEY_1 = "secret-gemini-key-one-xyz-9991";
const KEY_2 = "secret-gemini-key-two-xyz-9992";
const KEY_3 = "secret-gemini-key-three-xyz-9993";
const KEY_4 = "secret-gemini-key-four-xyz-9994";
const KEY_LEGACY = "secret-gemini-key-legacy-9995";

function createHarness(db, actorState, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorState.user) c.set("user", actorState.user);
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
    GEMINI_API_KEY: KEY_LEGACY,
    ...envOverrides,
  };
  return {
    req: (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {}),
  };
}

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

function parseGeminiCall(url) {
  const u = new URL(String(url));
  const m = u.pathname.match(/models\/([^:]+):/);
  return { model: m ? m[1] : "", key: u.searchParams.get("key") || "" };
}

function geminiJsonResponse(payload) {
  return new Response(
    JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(payload) }] } }] }),
    { status: 200, headers: { "Content-Type": "application/json" } }
  );
}

test("resolveGeminiKeys orders GEMINI_API_KEY_1..4 then legacy fallback, trims blanks, and deduplicates", () => {
  const keys = resolveGeminiKeys({
    GEMINI_API_KEY_1: `  ${KEY_1}  `,
    GEMINI_API_KEY_2: "   ",
    GEMINI_API_KEY_3: KEY_1,
    GEMINI_API_KEY_4: KEY_4,
    GEMINI_API_KEY: KEY_LEGACY,
  });
  assert.deepEqual(
    keys.map((k) => k.slot),
    ["key_1", "key_4", "key_default"]
  );
  const ladder = resolveGeminiModelLadder({ GEMINI_MODEL: "gemini-3.9-flash" });
  assert.equal(ladder[0], "gemini-3.9-flash");
  assert.ok(ladder.includes("gemini-3.8-flash"));
});

test("Failover rotates GEMINI_API_KEY_1..4 cleanly on syllabus-topics and cools down failing slots without leaking keys", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_300_000_000;
  seedAdmins(sqlite, now);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes) VALUES (?, ?, ?, ?, ?)")
    .run("exam-pack8c", "RPSC 2nd Grade", "Teaching", 150, 150);

  const calls = [];
  const h = createHarness(
    d1,
    { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const info = parseGeminiCall(url);
        calls.push(info);
        const body = JSON.parse(String(init?.body || "{}"));
        assert.equal(body.tools, undefined, "syllabus-topics must NOT send google_search tool");
        if (info.key === KEY_1) return new Response("RESOURCE_EXHAUSTED", { status: 429 });
        if (info.key === KEY_2) return new Response("UNAUTHENTICATED", { status: 401 });
        return geminiJsonResponse({
          clusters: [
            { title: "Rajasthan History", unitName: "Paper I", unitIds: ["U1"], subtopics: ["Ancient"], rawWeight: 50, weightSource: "official_blueprint", pyqYearsUsed: "" },
            { title: "Polity", unitName: "Paper I", unitIds: ["U2"], subtopics: ["Constitution"], rawWeight: 50, weightSource: "official_blueprint", pyqYearsUsed: "" },
          ],
          scannedOrGarbled: false,
        });
      },
    }
  );

  const res = await h.req("/api/admin/ai/syllabus-topics", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "exam-pack8c",
      units: [
        { id: "U1", text: "Rajasthan History" },
        { id: "U2", text: "Polity" },
      ],
    }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.keySlot, "key_3");
  assert.equal(json.data.modelUsed, "gemini-3.8-flash");
  assert.equal(isKeyModelCoolingDown("key_1", "gemini-3.8-flash", now + COOLDOWN_429_MS - 1), true);
  assert.equal(isKeyModelCoolingDown("key_2", "gemini-3.8-flash", now + COOLDOWN_AUTH_MS - 1), true);
  const serialized = JSON.stringify(json);
  for (const secret of [KEY_1, KEY_2, KEY_3, KEY_4, KEY_LEGACY]) {
    assert.equal(serialized.includes(secret), false, "Response must never leak Gemini API keys");
  }
});

test("Mission 3 regression: retired exam-suggest, exam-lookup, official-search, catalog-search, syllabus-fetch, syllabus-attach, check-now return 404 with zero outbound calls", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_400_000_000;
  seedAdmins(sqlite, now);
  let outboundCalls = 0;
  const h = createHarness(
    d1,
    { user: { uid: "o1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    {
      now: () => now,
      fetchImpl: async () => {
        outboundCalls++;
        return new Response("unexpected", { status: 500 });
      },
    }
  );

  for (const [method, path] of [
    ["POST", "/api/admin/ai/exam-suggest"],
    ["POST", "/api/admin/ai/exam-lookup"],
    ["POST", "/api/admin/ai/official-search"],
    ["GET", "/api/admin/ai/catalog-search?q=RPSC"],
    ["POST", "/api/admin/ai/syllabus-fetch"],
    ["POST", "/api/admin/ai/syllabus-attach"],
    ["POST", "/api/admin/ai/syllabus-updates/check-now"],
  ]) {
    const res = await h.req(path, {
      method,
      ...(method === "POST" ? { headers: { "Content-Type": "application/json" }, body: "{}" } : {}),
    });
    assert.equal(res.status, 404, `Expected 404 for retired ${method} ${path}`);
  }
  assert.equal(outboundCalls, 0);
});

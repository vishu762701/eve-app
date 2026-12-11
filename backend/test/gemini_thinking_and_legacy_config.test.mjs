import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { generateQuestions, getModelChain, resolveEffectiveThinkingLevel } from "../src/ai/generator.ts";
import { completeJsonWithRouter, generateQuestionsWithRouter } from "../src/services/aiProviderRouter.ts";
import {
  DEFAULT_AI_TIMEOUT_MS,
  DEFAULT_GEMINI_MODEL,
  normalizeAiModel,
  normalizeAiProvider,
  normalizeAiThinkingLevel,
  normalizeAppConfigObject,
  readAppConfig,
  toPublicAppConfig,
  validateGeminiModel,
} from "../src/util/appConfig.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function makeAuthedAdminApp(d1, sqlite, envOverrides = {}) {
  const email = "pronlike9@gmail.com";
  sqlite.prepare("INSERT OR IGNORE INTO admins(email, created_at) VALUES (?, 1)").run(email);
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      OWNER_EMAILS: email,
      FIREBASE_PROJECT_ID: "test-project",
      GEMINI_API_KEY: "test-gemini-key",
      ...envOverrides,
    };
    c.set("user", { uid: "u-owner", email, isAdmin: true, emailVerified: true });
    await next();
  });
  app.route("/api/admin", adminRoutes);
  return app;
}

test("Default model chain, timeout, and resolveEffectiveThinkingLevel clamping", () => {
  assert.equal(DEFAULT_GEMINI_MODEL, "gemini-3.8-flash");
  assert.equal(DEFAULT_AI_TIMEOUT_MS, 45_000);
  assert.deepEqual(getModelChain({}), ["gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite"]);
  assert.deepEqual(
    getModelChain({ GEMINI_MODEL: "gemini-2.5-flash", GEMINI_FALLBACK_MODELS: "gemini-3.6-flash,gemini-2.0-flash,gemini-3.5-flash-lite" }),
    ["gemini-3.6-flash", "gemini-3.5-flash-lite"]
  );

  assert.equal(resolveEffectiveThinkingLevel("gemini-3.8-flash", undefined), "medium");
  assert.equal(resolveEffectiveThinkingLevel("gemini-3.8-flash", "minimal"), "low");
  assert.equal(resolveEffectiveThinkingLevel("gemini-3.7-flash", "minimal"), "low");
  assert.equal(resolveEffectiveThinkingLevel("gemini-4-flash", "minimal"), "low");
  assert.equal(resolveEffectiveThinkingLevel("gemini-3.6-flash", "minimal"), "minimal");
  assert.equal(resolveEffectiveThinkingLevel("gemini-3.5-flash-lite", "minimal"), "minimal");
  assert.equal(resolveEffectiveThinkingLevel("gemini-3.8-flash", "high"), "high");
});

test("Legacy D1 app_config with openrouter/auto/groq normalizes cleanly on read and PUT without 400 errors", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  sqlite
    .prepare(
      `INSERT INTO app_content (id, title, body, updated_at, updated_by)
       VALUES ('app_config', 'App Configuration', ?, ?, ?)`
    )
    .run(
      JSON.stringify({
        minimum_supported_version_code: 5,
        maintenance_mode: false,
        maintenance_message: "Maintenance",
        default_publish_mode: "draft",
        ai_provider: "openrouter",
        aiProvider: "openrouter",
        ai_model: "openrouter/free",
        aiModel: "openrouter/free",
        ai_enabled_providers: { openrouter: true, groq: true, openai: false, gemini: true },
        ai_failover_order: ["openrouter", "groq", "openai", "gemini"],
      }),
      1700000000000,
      "legacy@eve.app"
    );

  const cfg = await readAppConfig(d1);
  assert.equal(cfg.aiProvider, "gemini");
  assert.equal(cfg.aiModel, "");
  assert.equal(cfg.aiThinkingLevel, "medium");
  assert.equal(cfg.aiTimeoutMs, 45_000);
  assert.equal("aiEnabledProviders" in cfg, false);
  assert.equal("aiFailoverOrder" in cfg, false);

  const app = makeAuthedAdminApp(d1, sqlite);
  const putRes = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ maintenanceMode: true }),
  });
  assert.equal(putRes.status, 200);
  const savedBody = (await putRes.json()).data;
  assert.equal(savedBody.maintenance_mode, true);
  assert.equal(savedBody.aiProvider, "gemini");
  assert.equal(savedBody.aiModel, "");
  assert.equal("aiEnabledProviders" in savedBody, false);
  assert.equal("aiFailoverOrder" in savedBody, false);

  const getRes = await app.request("http://localhost/api/admin/app-config");
  assert.equal(getRes.status, 200);
  const getCfg = (await getRes.json()).data;
  assert.equal(getCfg.aiProvider, "gemini");
  assert.equal(getCfg.aiModel, "");
  assert.equal(getCfg.aiThinkingLevel, "medium");
  assert.equal(getCfg.aiTimeoutMs, 45_000);

  const pub = toPublicAppConfig(await readAppConfig(d1));
  assert.equal("aiThinkingLevel" in pub, false);
  assert.equal("aiModel" in pub, false);
  assert.equal("aiProvider" in pub, false);
});

test("Gemini model validation and thinkingLevel persistence", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const app = makeAuthedAdminApp(d1, sqlite);

  assert.equal(normalizeAiProvider("groq"), "gemini");
  assert.equal(normalizeAiModel("openrouter/free"), "");
  assert.equal(normalizeAiModel("gemini-2.5-flash"), "");
  assert.equal(normalizeAiModel("gemini-3.8-flash"), "gemini-3.8-flash");
  assert.equal(normalizeAiThinkingLevel("minimal"), "minimal");
  assert.equal(normalizeAiThinkingLevel("invalid"), "medium");
  assert.equal(validateGeminiModel("gpt-4o-mini").error, "Gemini model IDs must start with 'gemini-'.");
  assert.equal(validateGeminiModel("gemini-2.5-pro").valid, false);
  assert.equal(validateGeminiModel("gemini-custom-exp-01").valid, true);

  // Save gemini-3.8-flash + minimal -> persisted cleanly (runtime clamps to low)
  let res = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ aiModel: "gemini-3.8-flash", aiThinkingLevel: "minimal", aiTimeoutMs: 60000 }),
  });
  assert.equal(res.status, 200);
  let data = (await res.json()).data;
  assert.equal(data.aiModel, "gemini-3.8-flash");
  assert.equal(data.aiThinkingLevel, "minimal");
  assert.equal(data.aiTimeoutMs, 60000);

  // Reject non-gemini-* model override
  res = await app.request("http://localhost/api/admin/config", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ aiModel: "llama-3.3-70b-versatile" }),
  });
  assert.equal(res.status, 400);
  assert.equal((await res.json()).error, "Gemini model IDs must start with 'gemini-'.");
});

test("generateQuestions & completeJsonWithRouter send thinkingConfig, clamp minimal->low on 3.8-flash, and retry without thinkingConfig on HTTP 400", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const capturedBodies = [];
  const mockFetch = async (_url, init) => {
    const parsed = JSON.parse(String(init?.body || "{}"));
    capturedBodies.push(parsed);
    return new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify([
                    {
                      questionText: "Sample question 1?",
                      optionA: "Opt A",
                      optionB: "Opt B",
                      optionC: "Opt C",
                      optionD: "Opt D",
                      correctAnswer: "A",
                      explanation: "Explanation 1",
                    },
                  ]),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  await generateQuestions(
    { GEMINI_API_KEY: "test-key", DB: d1 },
    "SSC",
    "Polity",
    1,
    "",
    mockFetch,
    { preferredModel: "gemini-3.8-flash", thinkingLevel: "minimal", timeoutMs: 60000 }
  );
  assert.equal(capturedBodies[0].generationConfig.thinkingConfig.thinkingLevel, "LOW");

  // Save gemini-3.6-flash + minimal in DB and invoke router without explicit options
  const norm = normalizeAppConfigObject({ ai_model: "gemini-3.6-flash", ai_thinking_level: "minimal", ai_timeout_ms: 45000 });
  sqlite
    .prepare("INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, 1, 'admin')")
    .run(JSON.stringify(norm));

  const routerRes = await generateQuestionsWithRouter({ GEMINI_API_KEY: "test-key", DB: d1 }, "UPSC", "History", 1, "", mockFetch);
  assert.equal(routerRes.provider, "gemini");
  assert.equal(routerRes.model, "gemini-3.6-flash");
  assert.equal(capturedBodies[1].generationConfig.thinkingConfig.thinkingLevel, "MINIMAL");

  // 400 fallback without thinkingConfig in generateQuestions
  const retryBodies = [];
  let genAttempt = 0;
  const retryFetch = async (_url, init) => {
    genAttempt++;
    const parsed = JSON.parse(String(init?.body || "{}"));
    retryBodies.push(parsed);
    if (genAttempt === 1) {
      return new Response(JSON.stringify({ error: { code: 400, message: "Bad request" } }), { status: 400 });
    }
    return new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify([
                    {
                      questionText: "Retry worked?",
                      optionA: "Yes",
                      optionB: "No",
                      optionC: "Maybe",
                      optionD: "None",
                      correctAnswer: "A",
                      explanation: "Yes",
                    },
                  ]),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };
  const retriedQs = await generateQuestions({ GEMINI_API_KEY: "test-key" }, "Exam", "Syl", 1, "", retryFetch, {
    preferredModel: "gemini-custom-model",
    thinkingLevel: "high",
  });
  assert.equal(retriedQs.length, 1);
  assert.equal(Boolean(retryBodies[0].generationConfig.thinkingConfig), true);
  assert.equal(Boolean(retryBodies[1].generationConfig.thinkingConfig), false);
  assert.equal(retryBodies[1].generationConfig.responseMimeType, "application/json");

  // completeJsonWithRouter sends thinkingConfig & retries without thinkingConfig on HTTP 400
  const jsonBodies = [];
  let jsonAttempt = 0;
  const jsonFetch = async (_url, init) => {
    jsonAttempt++;
    jsonBodies.push(JSON.parse(String(init?.body || "{}")));
    if (jsonAttempt === 1) {
      return new Response(JSON.stringify({ error: { code: 400, message: "Unsupported field" } }), { status: 400 });
    }
    return new Response(
      JSON.stringify({
        candidates: [{ content: { parts: [{ text: JSON.stringify({ topics: [{ title: "Algebra", unitName: "Math", weight: 20 }] }) }] } }],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };
  const jsonRes = await completeJsonWithRouter({ GEMINI_API_KEY: "test-key", DB: d1 }, "sys", "usr", jsonFetch);
  assert.equal(jsonRes.provider, "gemini");
  assert.equal(Boolean(jsonBodies[0].generationConfig.thinkingConfig), true);
  assert.equal(Boolean(jsonBodies[1].generationConfig.thinkingConfig), false);
});

test("POST /api/admin/ai-health rejects non-Gemini providers and returns tested model + effectiveThinkingLevel", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const app = makeAuthedAdminApp(d1, sqlite);

  const badProv = await app.request("http://localhost/api/admin/ai-health", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ provider: "groq" }),
  });
  assert.equal(badProv.status, 400);

  const origFetch = globalThis.fetch;
  let probedPayload = null;
  let probedUrl = "";
  globalThis.fetch = async (url, init) => {
    probedUrl = String(url);
    probedPayload = JSON.parse(String(init?.body || "{}"));
    return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "OK" }] } }] }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };
  try {
    const okRes = await app.request("http://localhost/api/admin/ai-health", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ provider: "gemini", model: "gemini-3.8-flash", thinkingLevel: "minimal" }),
    });
    assert.equal(okRes.status, 200);
    const body = (await okRes.json()).data;
    assert.equal(body.provider, "gemini");
    assert.equal(body.model, "gemini-3.8-flash");
    assert.equal(body.thinkingLevel, "minimal");
    assert.equal(body.effectiveThinkingLevel, "low");
    assert.equal(body.ok, true);
    assert.equal(body.reachable, true);
    assert.ok(probedUrl.includes("gemini-3.8-flash"));
    assert.equal(probedPayload.generationConfig.thinkingConfig.thinkingLevel, "LOW");
  } finally {
    globalThis.fetch = origFetch;
  }
});

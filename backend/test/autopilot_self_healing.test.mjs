import test from "node:test";
import assert from "node:assert/strict";
import {
  computeChunkSize,
  formatGenerationErrorDetail,
  GeminiErrorCode,
  GeminiProviderError,
  generateQuestions,
  isTransientGenerationError,
} from "../src/ai/generator.ts";
import {
  handleScheduledTestGeneration,
  MAX_GENERATIONS_PER_CRON_TICK,
  TRANSIENT_NEXT_DAY_COOLDOWN_MS,
} from "../src/cron/scheduledTestGeneration.ts";
import { runGeneration } from "../src/services/generation.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function makeQ(stem, suffix = "") {
  return {
    questionText: stem,
    optionA: `Option A ${suffix}`,
    optionB: `Option B ${suffix}`,
    optionC: `Option C ${suffix}`,
    optionD: `Option D ${suffix}`,
    correctAnswer: "A",
    explanation: "Clear concise explanation.",
  };
}

test("computeChunkSize scales dynamically for small, medium, and full mocks", () => {
  assert.equal(computeChunkSize(10), 10);
  assert.equal(computeChunkSize(20), 10);
  assert.equal(computeChunkSize(24), 10);
  assert.equal(computeChunkSize(25), 15);
  assert.equal(computeChunkSize(49), 15);
  assert.equal(computeChunkSize(50), 25);
  assert.equal(computeChunkSize(100), 25);
  assert.equal(computeChunkSize(150), 25);
});

test("formatGenerationErrorDetail formats code, HTTP status, model, progress, and redacts secrets", () => {
  const timeoutErr = new GeminiProviderError(
    GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
    504,
    "AI generation timed out",
    {
      model: "gemini-3.8-flash",
      collectedCount: 40,
      targetCount: 100,
      providerMessage: "timed out with AIzaSySecretTokenValue1234567890",
    }
  );
  const formattedTimeout = formatGenerationErrorDetail(timeoutErr);
  assert.ok(formattedTimeout.startsWith("TEMPORARY_PROVIDER_ERROR (HTTP 504 on gemini-3.8-flash, 40/100 Qs: "));
  assert.ok(formattedTimeout.includes("timed out"));
  assert.ok(!formattedTimeout.includes("AIzaSySecretTokenValue"));
  assert.ok(formattedTimeout.includes("[REDACTED_KEY]"));

  const rateErr = new GeminiProviderError(GeminiErrorCode.RATE_LIMITED, 429, "Rate limited", {
    model: "gemini-3.8-flash",
    providerMessage: "quota exceeded",
  });
  assert.equal(
    formatGenerationErrorDetail(rateErr),
    "RATE_LIMITED (HTTP 429 on gemini-3.8-flash: quota exceeded)"
  );
});

test("fast failover skips 429 quota-exhausted primary model across chunks and top-up rounds", async () => {
  const { d1 } = isolatedD1();
  const origBatch = d1.batch.bind(d1);
  d1.batch = async (stmts) => (await origBatch(stmts)).map((r) => ({ success: true, ...r }));
  const exam = {
    id: "ex-fast-failover",
    exam_name: "SSC CGL Tier 1",
    category: "SSC",
    time_limit_minutes: 60,
    question_count: 30,
    test_number: "Test 1",
    ai_language: "english",
    ai_difficulty: "mixed",
  };
  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, auto_generation_enabled)
       VALUES (?, ?, ?, ?, ?, ?, 1)`
    )
    .bind(exam.id, exam.exam_name, exam.category, exam.time_limit_minutes, exam.question_count, exam.test_number)
    .run();

  const callsByModel = [];
  let seq = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const model = decodeURIComponent(String(url).split("/models/")[1].split(":")[0]);
    callsByModel.push(model);
    if (model === "gemini-3.8-flash") {
      return new Response(
        JSON.stringify({
          error: { code: 429, status: "RESOURCE_EXHAUSTED", message: "Daily quota exceeded" },
        }),
        { status: 429 }
      );
    }
    seq++;
    // Return 14 on first chunk (needed 15 -> triggers topUp or chunk2) so multiple rounds run
    const count = seq === 1 ? 14 : 16;
    const batch = Array.from({ length: count }, (_, idx) =>
      makeQ(`Unique question ${seq}-${idx} on constitutional governance topic ${seq * 100 + idx}?`, `${seq}_${idx}`)
    );
    return new Response(
      JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(batch) }] } }] }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const env = { DB: d1, GEMINI_API_KEY: "test-key" };
    const result = await runGeneration(env, exam, 30, "Test 1", "", "manual");
    assert.equal(result.questionCount, 30);
    assert.equal(result.model, "gemini-3.6-flash");
    const primaryHits = callsByModel.filter((m) => m === "gemini-3.8-flash").length;
    assert.equal(primaryHits, 1, "429 RESOURCE_EXHAUSTED model must be hit at most once and skipped on remaining chunks");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("transient 503 failover caps retries at 1 short retry <=2000ms before switching to fallback model", async () => {
  const env = { GEMINI_API_KEY: "test-key" };
  const calls = [];
  const startedAt = Date.now();
  const mockFetch = async (url) => {
    const model = decodeURIComponent(String(url).split("/models/")[1].split(":")[0]);
    calls.push(model);
    if (model === "gemini-3.8-flash") {
      return new Response(
        JSON.stringify({ error: { code: 503, status: "UNAVAILABLE", message: "Overloaded" } }),
        { status: 503 }
      );
    }
    return new Response(
      JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify([makeQ("Fallback question 1?")]) }] } }] }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  const questions = await generateQuestions(env, "Polity", "", 1, "", mockFetch);
  const elapsedMs = Date.now() - startedAt;
  assert.equal(questions.length, 1);
  assert.deepEqual(calls, ["gemini-3.8-flash", "gemini-3.8-flash", "gemini-3.6-flash"]);
  assert.ok(elapsedMs < 3500, `Fast failover should complete quickly, took ${elapsedMs}ms`);
});

test("transient 3rd failure keeps Autopilot ON with next-day cooldown, resets failure counter, and sends Telegram alert", async () => {
  const { d1 } = isolatedD1();
  const origBatch = d1.batch.bind(d1);
  d1.batch = async (stmts) => (await origBatch(stmts)).map((r) => ({ success: true, ...r }));

  await d1
    .prepare(
      `INSERT INTO exams (
         id, exam_name, category, time_limit_minutes, question_count, test_number,
         auto_generation_enabled, auto_gen_time, topic_auto_gen_enabled,
         topic_questions_per_test, topic_daily_count
       ) VALUES ('ex-transient', 'Transient Test Exam', 'UPSC', 60, 5, 'Test 1', 1, '00:00', 1, 5, 1)`
    )
    .run();
  await d1
    .prepare(
      `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active)
       VALUES ('top-1', 'ex-transient', 'Modern History', 'GS', 100, 0, 1)`
    )
    .run();

  const telegramPayloads = [];
  const env = {
    DB: d1,
    GEMINI_API_KEY: "test-key",
    TELEGRAM_BOT_TOKEN: "bot-token",
    TELEGRAM_OWNER_ID: "999888",
  };
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const u = String(url);
    if (u.includes("api.telegram.org")) {
      telegramPayloads.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ ok: true, result: { message_id: 1 } }), { status: 200 });
    }
    return new Response(
      JSON.stringify({ error: { code: 429, status: "RESOURCE_EXHAUSTED", message: "Quota exhausted" } }),
      { status: 429 }
    );
  };

  assert.equal(isTransientGenerationError(new GeminiProviderError(GeminiErrorCode.QUOTA_EXCEEDED, 429, "quota")), true);
  assert.equal(isTransientGenerationError(new GeminiProviderError(GeminiErrorCode.AUTH_INVALID, 401, "bad key")), false);

  try {
    // Failure 1 -> 15m backoff
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    let row = await d1.prepare("SELECT * FROM exams WHERE id = 'ex-transient'").first();
    assert.equal(row.consecutive_gen_failures, 1);
    assert.equal(row.topic_consecutive_gen_failures, 1);
    assert.equal(row.auto_generation_enabled, 1);
    assert.equal(row.topic_auto_gen_enabled, 1);
    assert.ok(row.last_generation_error.includes("QUOTA_EXCEEDED"));
    assert.ok(row.last_generation_error.includes("HTTP 429"));

    // Clear retry windows -> Failure 2 -> 60m backoff
    await d1.prepare("UPDATE exams SET next_retry_after = 0, topic_next_retry_after = 0 WHERE id = 'ex-transient'").run();
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    row = await d1.prepare("SELECT * FROM exams WHERE id = 'ex-transient'").first();
    assert.equal(row.consecutive_gen_failures, 2);
    assert.equal(row.topic_consecutive_gen_failures, 2);

    // Clear retry windows -> Failure 3 -> stays ON, resets failure counters to 0, sets 12h cooldown, sends alerts
    const beforeTick = Date.now();
    await d1.prepare("UPDATE exams SET next_retry_after = 0, topic_next_retry_after = 0 WHERE id = 'ex-transient'").run();
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    row = await d1.prepare("SELECT * FROM exams WHERE id = 'ex-transient'").first();
    assert.equal(row.auto_generation_enabled, 1, "Full Mock Autopilot must stay ON after 3 transient errors");
    assert.equal(row.topic_auto_gen_enabled, 1, "Topic Autopilot must stay ON after 3 transient errors");
    assert.equal(row.consecutive_gen_failures, 0);
    assert.equal(row.topic_consecutive_gen_failures, 0);
    assert.ok(row.next_retry_after >= beforeTick + TRANSIENT_NEXT_DAY_COOLDOWN_MS - 5000);
    assert.ok(row.topic_next_retry_after >= beforeTick + TRANSIENT_NEXT_DAY_COOLDOWN_MS - 5000);
    assert.ok(row.last_generation_error.includes("TRANSIENT_COOLDOWN_NEXT_DAY"));
    assert.equal(telegramPayloads.length, 2);
    assert.ok(telegramPayloads[0].text.includes("Delayed to tomorrow after 3 temporary AI retries — Autopilot remains ON"));
    assert.ok(telegramPayloads[0].text.includes("HTTP 429"));

    // Confirm failed diagnostic is also written to generation_logs
    const failedLogs = await d1.prepare("SELECT status, message FROM generation_logs WHERE exam_id = 'ex-transient'").all();
    assert.ok(failedLogs.results.length >= 1);
    assert.equal(failedLogs.results[0].status, "failed");
    assert.ok(failedLogs.results[0].message.includes("QUOTA_EXCEEDED (HTTP 429"));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("per-cron-tick cap processes at most MAX_GENERATIONS_PER_CRON_TICK oldest due exams per tick", async () => {
  assert.equal(MAX_GENERATIONS_PER_CRON_TICK, 2);
  const { d1 } = isolatedD1();
  const origBatch = d1.batch.bind(d1);
  d1.batch = async (stmts) => (await origBatch(stmts)).map((r) => ({ success: true, ...r }));

  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, auto_generation_enabled, auto_gen_time, last_generated_date, last_full_generated_date)
       VALUES
         ('ex-new', 'Exam Newest', 'SSC', 30, 1, 'Test 1', 1, '00:00', '2026-01-03', '2026-01-03'),
         ('ex-mid', 'Exam Middle', 'SSC', 30, 1, 'Test 1', 1, '00:00', '2026-01-02', '2026-01-02'),
         ('ex-old', 'Exam Oldest', 'SSC', 30, 1, 'Test 1', 1, '00:00', '2026-01-01', '2026-01-01')`
    )
    .run();

  let seq = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    seq++;
    return new Response(
      JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify([makeQ(`Tick Q${seq}?`, `${seq}`)]) }] } }] }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const env = { DB: d1, GEMINI_API_KEY: "test-key" };
    // Tick 1: processes oldest 2 ('ex-old', 'ex-mid')
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    const afterTick1 = await d1.prepare("SELECT exam_id FROM generated_tests ORDER BY generated_at ASC").all();
    assert.deepEqual(afterTick1.results.map((r) => r.exam_id), ["ex-old", "ex-mid"]);

    // Tick 2: automatically picks up the remaining exam ('ex-new')
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    const afterTick2 = await d1.prepare("SELECT exam_id FROM generated_tests ORDER BY generated_at ASC").all();
    assert.deepEqual(afterTick2.results.map((r) => r.exam_id), ["ex-old", "ex-mid", "ex-new"]);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

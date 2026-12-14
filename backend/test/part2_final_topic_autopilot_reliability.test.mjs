import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import {
  formatTopicTestTitle,
  resolveAdaptiveDifficulty,
  resolveTopicProgressiveDifficulty,
} from "../src/ai/generator.ts";
import {
  computeRetryBackoffDecision,
  handleScheduledTestGeneration,
  selectNextTopicForAutopilot,
} from "../src/cron/scheduledTestGeneration.ts";
import { extractTextFromPdfBytes } from "../src/services/pdfSyllabusIngest.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function makeQ(stem, topic = "Grammar", suffix = "") {
  return {
    questionText: stem,
    optionA: `Option A ${suffix}`,
    optionB: `Option B ${suffix}`,
    optionC: `Option C ${suffix}`,
    optionD: `Option D ${suffix}`,
    correctAnswer: "A",
    explanation: "Detailed explanation.",
    topic,
    questionTextHi: `${stem} (HI)`,
    optionAHi: `विकल्प A ${suffix}`,
    optionBHi: `विकल्प B ${suffix}`,
    optionCHi: `विकल्प C ${suffix}`,
    optionDHi: `विकल्प D ${suffix}`,
    explanationHi: "विस्तृत व्याख्या।",
  };
}

function buildApp(activeUserRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUserRef.current);
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/admin", adminRoutes);
  return app;
}

async function seedOwner(d1) {
  const origBatch = d1.batch.bind(d1);
  d1.batch = async (stmts) => (await origBatch(stmts)).map((r) => ({ success: true, ...r }));
  const now = Date.now();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, 'Owner', ?)")
    .bind(
      OWNER_EMAIL,
      JSON.stringify(["manage_exams", "manage_questions", "manage_generated_tests", "manage_syllabus"]),
      now
    )
    .run();
}

test("resolveAdaptiveDifficulty & resolveTopicProgressiveDifficulty enforce thresholds and overrides", () => {
  assert.equal(resolveAdaptiveDifficulty(30, 2), "mixed");
  assert.equal(resolveAdaptiveDifficulty(null, 5), "mixed");
  assert.equal(resolveAdaptiveDifficulty(44.9, 3), "easy");
  assert.equal(resolveAdaptiveDifficulty(45, 3), "medium");
  assert.equal(resolveAdaptiveDifficulty(72, 4), "medium");
  assert.equal(resolveAdaptiveDifficulty(72.1, 4), "hard");

  assert.equal(resolveTopicProgressiveDifficulty(1, ""), "easy");
  assert.equal(resolveTopicProgressiveDifficulty(2, ""), "medium");
  assert.equal(resolveTopicProgressiveDifficulty(3, ""), "hard");
  assert.equal(resolveTopicProgressiveDifficulty(4, ""), "hard");
  assert.equal(resolveTopicProgressiveDifficulty(1, "hard"), "hard");
  assert.equal(resolveTopicProgressiveDifficulty(2, "adaptive"), "adaptive");

  assert.equal(formatTopicTestTitle("Tenses & Verb Forms", 1), "Tenses & Verb Forms");
  assert.equal(formatTopicTestTitle("Tenses & Verb Forms", 2), "Tenses & Verb Forms — Part 2");
});

test("selectNextTopicForAutopilot uses weighted round-robin and skips paused/completed topics", () => {
  const topics = [
    { id: "t1", exam_id: "ex1", title: "Low Weight", syllabus_weight: 10, sort_order: 0, is_active: 1, last_generated_at: 0 },
    { id: "t2", exam_id: "ex1", title: "High Weight", syllabus_weight: 40, sort_order: 1, is_active: 1, last_generated_at: 0 },
    { id: "t3", exam_id: "ex1", title: "Paused High", syllabus_weight: 90, sort_order: 2, is_active: 0, last_generated_at: 0 },
  ];
  const counts = new Map([["t1", 0], ["t2", 0], ["t3", 0]]);
  assert.equal(selectNextTopicForAutopilot(topics, counts, 3)?.id, "t2");

  // Once t2 has 1 set, round-robin gives t1 Set 1 before t2 gets Set 2
  counts.set("t2", 1);
  assert.equal(selectNextTopicForAutopilot(topics, counts, 3)?.id, "t1");

  // When all active topics reach targetSetsPerTopic, returns null
  counts.set("t1", 3);
  counts.set("t2", 3);
  assert.equal(selectNextTopicForAutopilot(topics, counts, 3), null);
});

test("computeRetryBackoffDecision applies 15m -> 60m -> next-day cooldown on transient errors and auto-pause on hard errors", () => {
  const now = 1_000_000;
  const f1 = computeRetryBackoffDecision(0, now, true);
  assert.equal(f1.nextFailures, 1);
  assert.equal(f1.autoPause, false);
  assert.equal(f1.deferToNextDay, false);
  assert.equal(f1.nextRetryAfter, now + 15 * 60_000);

  const f2 = computeRetryBackoffDecision(1, now, true);
  assert.equal(f2.nextFailures, 2);
  assert.equal(f2.autoPause, false);
  assert.equal(f2.deferToNextDay, false);
  assert.equal(f2.nextRetryAfter, now + 60 * 60_000);

  const f3Transient = computeRetryBackoffDecision(2, now, true);
  assert.equal(f3Transient.nextFailures, 0);
  assert.equal(f3Transient.autoPause, false);
  assert.equal(f3Transient.deferToNextDay, true);
  assert.equal(f3Transient.nextRetryAfter, now + 12 * 60 * 60_000);

  const f3Hard = computeRetryBackoffDecision(2, now, false);
  assert.equal(f3Hard.nextFailures, 3);
  assert.equal(f3Hard.autoPause, true);
  assert.equal(f3Hard.deferToNextDay, false);
  assert.equal(f3Hard.nextRetryAfter, 0);
});

test("extractTextFromPdfBytes extracts uncompressed PDF BT/ET text safely and ignores sparse input", async () => {
  const samplePdf = Buffer.from(
    "%PDF-1.4\n1 0 obj\n<< /Length 90 >>\nstream\nBT\n(Unit 1 Indian Polity Constitution Parliament Judiciary Rights Duties)\nTj\nET\nendstream\nendobj\n%%EOF",
    "latin1"
  );
  const res = await extractTextFromPdfBytes(new Uint8Array(samplePdf));
  assert.ok(res.extractedChars >= 40);
  assert.ok(res.text.includes("Indian Polity Constitution"));

  const sparse = await extractTextFromPdfBytes(new Uint8Array(Buffer.from("%PDF-1.4\n%%EOF")));
  assert.equal(sparse.method, "sparse");
  assert.equal(sparse.extractedChars, 0);
});

test("manual & topic runs NEVER block nightly full cron and topic tests get topic-named titles", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" };

  // Create leaf exam with live publish mode and auto-gen enabled at 00:00
  const createRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "SSC English",
        category: "SSC",
        timeLimitMinutes: 60,
        questionCount: 2,
        publishMode: "live",
        autoGenEnabled: true,
        autoGenTime: "00:00",
        topics: [
          { title: "Tenses & Verb Forms", unitName: "Grammar", weight: 30 },
          { title: "Active & Passive Voice", unitName: "Grammar", weight: 20 },
        ],
      }),
    }),
    env,
    {}
  );
  assert.equal(createRes.status, 201);
  const examId = (await createRes.json()).data.id;

  const topicsRes = await app.fetch(new Request(`https://example.test/api/admin/exams/${examId}/topics`), env, {});
  const topics = (await topicsRes.json()).data.topics;
  const tensesId = topics.find((t) => t.title === "Tenses & Verb Forms").id;

  let qSeq = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    qSeq += 2;
    const batch = [
      makeQ(`Unique grammar question alpha ${qSeq} on conditional clauses?`, "Tenses & Verb Forms", `${qSeq}a`),
      makeQ(`Unique grammar question beta ${qSeq + 1} on subjunctive mood?`, "Tenses & Verb Forms", `${qSeq}b`),
    ];
    return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(batch) }] } }] }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };

  try {
    // 1. Manual Full Mock run -> updates last_manual_generated_at ONLY, leaves last_full_generated_date empty
    const manualRes = await app.fetch(
      new Request("https://example.test/api/generated-tests/generate-now", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId, questionCount: 2 }),
      }),
      env,
      {}
    );
    assert.equal(manualRes.status, 200);

    // 2. Topic-Wise Part 1 & Part 2 -> NEVER increment exams.test_number (stays "Test 2")
    const topic1Res = await app.fetch(
      new Request("https://example.test/api/generated-tests/generate-now", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId, topicId: tensesId, testKind: "topic", questionCount: 2 }),
      }),
      env,
      {}
    );
    assert.equal(topic1Res.status, 200);
    const t1Json = (await topic1Res.json()).data;
    assert.equal(t1Json.title, "Tenses & Verb Forms");
    assert.equal(t1Json.effectiveDifficulty, "easy");
    assert.equal(t1Json.timeLimitMinutes, 10);

    const topic2Res = await app.fetch(
      new Request("https://example.test/api/generated-tests/generate-now", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId, topicId: tensesId, testKind: "topic", questionCount: 2 }),
      }),
      env,
      {}
    );
    assert.equal(topic2Res.status, 200);
    const t2Json = (await topic2Res.json()).data;
    assert.equal(t2Json.title, "Tenses & Verb Forms — Part 2");
    assert.equal(t2Json.effectiveDifficulty, "medium");

    const examBeforeCron = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(examBeforeCron.test_number, "Test 2");
    assert.equal(examBeforeCron.last_full_generated_date, "");
    assert.equal(examBeforeCron.last_generated_date, "");
    assert.ok(examBeforeCron.last_manual_generated_at > 0);
    assert.equal(examBeforeCron.topic_test_counter, 2);

    // 3. Nightly cron MUST still run Test 2 Full Mock (not blocked by manual/topic runs!)
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    const examAfterCron = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(examAfterCron.test_number, "Test 3");
    assert.ok(examAfterCron.last_full_generated_date.length === 10);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("exact pattern count top-up retries and forces incomplete test to draft + needs_review", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" };

  const createRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Patwari Live",
        category: "RSSB",
        timeLimitMinutes: 30,
        questionCount: 4,
        publishMode: "live",
        topics: [{ title: "Polity", unitName: "GS", weight: 50 }],
      }),
    }),
    env,
    {}
  );
  const examId = (await createRes.json()).data.id;

  // Seed an existing question so initial AI batch suffers a duplicate
  await d1
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
       VALUES ('q-dup', ?, 'Who is the constitutional head of India?', 'President', 'PM', 'CJI', 'Speaker', 'A', 'Polity')`
    )
    .bind(examId)
    .run();

  let call = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    call++;
    if (call === 1) {
      // Initial returns 4 items, 1 is duplicate of q-dup -> leaves 3/4
      return new Response(
        JSON.stringify({
          candidates: [
            {
              content: {
                parts: [
                  {
                    text: JSON.stringify([
                      makeQ("Who is the constitutional head of India?", "Polity", "dup"),
                      makeQ("Which Article guarantees Equality before Law in India?", "Polity", "1"),
                      makeQ("Under which Schedule are Official Languages listed?", "Polity", "2"),
                      makeQ("How many members are nominated to Rajya Sabha?", "Polity", "3"),
                    ]),
                  },
                ],
              },
            },
          ],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    // Top-up also returns duplicate -> final stays 3/4 < 4
    return new Response(
      JSON.stringify({
        candidates: [{ content: { parts: [{ text: JSON.stringify([makeQ("Who is the constitutional head of India?", "Polity", "dup2")]) }] } }],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const genRes = await app.fetch(
      new Request("https://example.test/api/generated-tests/generate-now", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ examId, questionCount: 4 }),
      }),
      env,
      {}
    );
    assert.equal(genRes.status, 200);
    const data = (await genRes.json()).data;
    assert.equal(data.questionCount, 3);
    assert.equal(data.isIncomplete, true);
    assert.equal(data.status, "draft"); // NEVER auto-published Live!
    assert.equal(data.reviewStatus, "needs_review");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("3-attempt backoff auto-pauses schedule and sends Telegram owner alert, then resets on re-enable", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(activeUser);
  const telegramPayloads = [];
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY: "test-gemini",
    TELEGRAM_BOT_TOKEN: "bot-token",
    TELEGRAM_OWNER_ID: "999888",
  };

  const createRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Failing Exam",
        category: "SSC",
        timeLimitMinutes: 30,
        questionCount: 5,
        autoGenEnabled: true,
        autoGenTime: "00:00",
        topics: [{ title: "Algebra", unitName: "Math", weight: 20 }],
      }),
    }),
    env,
    {}
  );
  const examId = (await createRes.json()).data.id;

  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const u = String(url);
    if (u.includes("api.telegram.org")) {
      telegramPayloads.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ ok: true, result: { message_id: 1 } }), { status: 200 });
    }
    return new Response(
      JSON.stringify({ error: { code: 401, status: "UNAUTHENTICATED", message: "API key invalid" } }),
      { status: 401 }
    );
  };

  try {
    // Attempt 1 -> consecutive_gen_failures = 1, next_retry_after > now
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    let row = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(row.consecutive_gen_failures, 1);
    assert.equal(row.auto_generation_enabled, 1);
    assert.ok(row.next_retry_after > Date.now());

    // Immediate cron tick respects backoff (no increment)
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    row = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(row.consecutive_gen_failures, 1);

    // Clear retry window -> Attempt 2
    await d1.prepare("UPDATE exams SET next_retry_after = 0 WHERE id = ?").bind(examId).run();
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    row = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(row.consecutive_gen_failures, 2);
    assert.equal(row.auto_generation_enabled, 1);

    // Clear retry window -> Attempt 3 -> auto-pauses & sends Telegram alert
    await d1.prepare("UPDATE exams SET next_retry_after = 0 WHERE id = ?").bind(examId).run();
    await handleScheduledTestGeneration({ scheduledTime: Date.now(), cron: "*/5 * * * *" }, env, { waitUntil: () => {} });
    row = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(row.consecutive_gen_failures, 3);
    assert.equal(row.auto_generation_enabled, 0);
    assert.ok(row.last_generation_error.includes("AUTO_PAUSED_3_FAILURES"));
    assert.equal(telegramPayloads.length, 1);
    assert.equal(telegramPayloads[0].chat_id, 999888);

    // Manual re-enable resets failure count & retry window
    const reenableRes = await app.fetch(
      new Request(`https://example.test/api/exams/${examId}`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ autoGenEnabled: true }),
      }),
      env,
      {}
    );
    assert.equal(reenableRes.status, 200);
    row = await d1.prepare("SELECT * FROM exams WHERE id = ?").bind(examId).first();
    assert.equal(row.auto_generation_enabled, 1);
    assert.equal(row.consecutive_gen_failures, 0);
    assert.equal(row.next_retry_after, 0);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("/api/admin/exams/:id/health, topicCount in /api/exams & /dashboard, and fill-missing work end-to-end", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY: "test-gemini" };

  const createRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RAS Mains",
        category: "RPSC",
        timeLimitMinutes: 120,
        questionCount: 10,
        aiDifficulty: "adaptive",
        topics: [
          { title: "History", unitName: "GS", weight: 30 },
          { title: "Economy", unitName: "GS", weight: 25 },
          { title: "Geography", unitName: "GS", weight: 20 },
          { title: "Ethics", unitName: "GS", weight: 15 },
        ],
      }),
    }),
    env,
    {}
  );
  assert.equal(createRes.status, 201);
  const examId = (await createRes.json()).data.id;

  // Catalog & Dashboard include topicCount = 4
  const examsListJson = await (await app.fetch(new Request("https://example.test/api/exams"), env, {})).json();
  assert.equal(examsListJson.data.find((e) => e.id === examId).topicCount, 4);
  const dashJson = await (await app.fetch(new Request("https://example.test/api/admin/dashboard"), env, {})).json();
  assert.equal(dashJson.data.exams.find((e) => e.id === examId).topicCount, 4);

  // Seed 2 bank questions and weak attempt answers on Economy
  await d1
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
       VALUES ('bq1', ?, 'Q1', 'A', 'B', 'C', 'D', 'A', 'History'), ('bq2', ?, 'Q2', 'A', 'B', 'C', 'D', 'A', 'Economy')`
    )
    .bind(examId, examId)
    .run();
  await d1
    .prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp) VALUES ('att1', 'u1', ?, 'RAS Mains', 1, 2, 1, 1, 0, ?)")
    .bind(examId, Date.now())
    .run();
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic)
       VALUES ('aa1', 'att1', 'q1', 1, 'Q1', 'A', 'A', 'A', 'A', 'History'),
              ('aa2', 'att1', 'q2', 2, 'Q2', 'B', 'B', 'A', 'A', 'Economy')`
    )
    .run();

  // Fill missing generates up to 3 topics and reports remainingMissing = 1
  let seq = 0;
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    seq++;
    const items = Array.from({ length: 20 }, (_, i) =>
      makeQ(`Topic practice question ${seq}-${i} on exam concept ${seq * 100 + i}?`, "General", `${seq}_${i}`)
    );
    return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(items) }] } }] }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };
  try {
    const fillRes = await app.fetch(
      new Request(`https://example.test/api/admin/exams/${examId}/topics/fill-missing`, { method: "POST" }),
      env,
      {}
    );
    assert.equal(fillRes.status, 200);
    const fillData = (await fillRes.json()).data;
    assert.equal(fillData.generatedCount, 3);
    assert.equal(fillData.remainingMissing, 1);

    const healthRes = await app.fetch(new Request(`https://example.test/api/admin/exams/${examId}/health`), env, {});
    assert.equal(healthRes.status, 200);
    const health = (await healthRes.json()).data;
    assert.equal(health.bankSize, 2);
    assert.equal(health.totalTopics, 4);
    assert.equal(health.coveredTopics, 3);
    assert.equal(health.topicCoveragePct, 75);
    assert.equal(health.weakestTopic.title, "Economy");
    assert.equal(health.weakestTopic.avgScorePct, 0);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

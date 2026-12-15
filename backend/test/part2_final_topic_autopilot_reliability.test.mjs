import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import {
  formatTopicTestTitle,
  resolveAdaptiveDifficulty,
  resolveTopicProgressiveDifficulty,
} from "../src/util/questionValidation.ts";
import { extractTextFromPdfBytes } from "../src/util/pdfText.ts";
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

test("/api/admin/exams/:id/health, topicCount in /api/exams & /dashboard, and retired fill-missing 410 contract", async () => {
  const { d1 } = isolatedD1();
  await seedOwner(d1);
  const activeUser = { current: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true } };
  const app = buildApp(activeUser);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };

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

  const examsListJson = await (await app.fetch(new Request("https://example.test/api/exams"), env, {})).json();
  assert.equal(examsListJson.data.find((e) => e.id === examId).topicCount, 4);
  const dashJson = await (await app.fetch(new Request("https://example.test/api/admin/dashboard"), env, {})).json();
  assert.equal(dashJson.data.exams.find((e) => e.id === examId).topicCount, 4);

  const topicsRes = await app.fetch(new Request(`https://example.test/api/admin/exams/${examId}/topics`), env, {});
  const topics = (await topicsRes.json()).data.topics;
  const coveredTopics = topics.slice(0, 3);
  for (let i = 0; i < coveredTopics.length; i++) {
    await d1
      .prepare(
        `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, test_kind, topic_id)
         VALUES (?, ?, 'RAS Mains', 'Part 1', ?, ?, 'live', 1, ?, 'topic', ?)`
      )
      .bind(
        `gt-cov-${i}`,
        examId,
        coveredTopics[i].title,
        Date.now(),
        JSON.stringify([makeQ(`Question ${i}`, coveredTopics[i].title, String(i))]),
        coveredTopics[i].id
      )
      .run();
  }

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

  const fillRes = await app.fetch(
    new Request(`https://example.test/api/admin/exams/${examId}/topics/fill-missing`, { method: "POST" }),
    env,
    {}
  );
  assert.equal(fillRes.status, 410);

  const healthRes = await app.fetch(new Request(`https://example.test/api/admin/exams/${examId}/health`), env, {});
  assert.equal(healthRes.status, 200);
  const health = (await healthRes.json()).data;
  assert.equal(health.bankSize, 2);
  assert.equal(health.totalTopics, 4);
  assert.equal(health.coveredTopics, 3);
  assert.equal(health.topicCoveragePct, 75);
  assert.equal(health.weakestTopic.title, "Economy");
  assert.equal(health.weakestTopic.avgScorePct, 0);
});

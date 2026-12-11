import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { buildPrompt } from "../src/ai/generator.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { computeDynamicCategoryCutoffs, leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

test("computeDynamicCategoryCutoffs computes category cutoffs from scores and respects manual overrides", () => {
  const rows = [
    { score: 92, total: 100, studentCategory: "General" },
    { score: 84, total: 100, studentCategory: "General" },
    { score: 78, total: 100, studentCategory: "General" },
    { score: 70, total: 100, studentCategory: "General" },
    { score: 80, total: 100, studentCategory: "OBC" },
    { score: 72, total: 100, studentCategory: "OBC" },
    { score: 66, total: 100, studentCategory: "OBC" },
    { score: 58, total: 100, studentCategory: "OBC" },
    { score: 64, total: 100, studentCategory: "SC" },
  ];

  const sparse = computeDynamicCategoryCutoffs(rows.slice(0, 2), {});
  assert.equal(sparse.mode, "auto");
  assert.equal(sparse.calibrating, true);
  assert.deepEqual(sparse.dynamicCutoffs, {});

  const autoOnly = computeDynamicCategoryCutoffs(rows, {});
  assert.equal(autoOnly.cutoffSource, "auto");
  assert.equal(autoOnly.mode, "auto");
  assert.equal(autoOnly.calibrating, false);
  assert.equal(autoOnly.dynamicCutoffs.overall, autoOnly.dynamicCutoffs.General);
  assert.equal(typeof autoOnly.dynamicCutoffs.General, "number");
  assert.equal(typeof autoOnly.dynamicCutoffs.OBC, "number");
  assert.equal(typeof autoOnly.dynamicCutoffs.EWS, "number");
  assert.equal(typeof autoOnly.dynamicCutoffs.SC, "number");
  assert.equal(typeof autoOnly.dynamicCutoffs.ST, "number");
  assert.ok(autoOnly.dynamicCutoffs.General >= autoOnly.dynamicCutoffs.OBC);
  assert.ok(autoOnly.dynamicCutoffs.General >= autoOnly.dynamicCutoffs.EWS);
  assert.ok(autoOnly.dynamicCutoffs.SC >= autoOnly.dynamicCutoffs.ST);

  const mixed = computeDynamicCategoryCutoffs(rows, { OBC: 77.5 });
  assert.equal(mixed.cutoffSource, "mixed");
  assert.equal(mixed.effectiveCutoffs.OBC, 77.5);
  assert.equal(mixed.effectiveCutoffs.General, autoOnly.dynamicCutoffs.General);
});

test("GET /api/leaderboard/stats returns live category auto-cutoffs and POST /api/exams defaults to bilingual", async () => {
  await isolatedD1(async ({ db }) => {
    await db
      .prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)")
      .bind(OWNER_EMAIL, OWNER_EMAIL, Date.now())
      .run();

    const activeUser = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", activeUser);
      await next();
    });
    app.route("/api/exams", examRoutes);
    app.route("/api/leaderboard", leaderboardRoutes);

    const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
    const req = (path, init = {}) => app.fetch(new Request("https://example.test" + path, init), env, {});

    // Create exam without specifying aiLanguage -> defaults to "bilingual"
    const createRes = await req("/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "REET Level 1",
        timeLimitMinutes: 90,
        category: "Teaching",
        questionCount: 150,
        negativeMarkingText: "0",
        publishMode: "live",
      }),
    });
    assert.equal(createRes.status, 201);
    const createJson = await createRes.json();
    assert.equal(createJson.data.aiLanguage, "bilingual");
    const examId = createJson.data.id;

    // Explicit English exam still stays "english"
    const enRes = await req("/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Banking English Special",
        timeLimitMinutes: 30,
        category: "Banking",
        questionCount: 30,
        aiLanguage: "english",
      }),
    });
    assert.equal(enRes.status, 201);
    const enJson = await enRes.json();
    assert.equal(enJson.data.aiLanguage, "english");

    // Seed student users & leaderboard entries across categories
    const testKey = `${examId}__mock1`;
    const students = [
      ["u1", "General", 132],
      ["u2", "General", 120],
      ["u3", "General", 108],
      ["u4", "General", 96],
      ["u5", "OBC", 118],
      ["u6", "SC", 94],
    ];
    for (const [uid, cat, score] of students) {
      await db
        .prepare("INSERT INTO users (uid, email, display_name, category) VALUES (?, ?, ?, ?)")
        .bind(uid, `${uid}@eve.test`, `Student ${uid}`, cat)
        .run();
      await db
        .prepare(
          "INSERT INTO leaderboard (id, user_id, exam_id, exam_name, category, display_name, score, total, timestamp, time_taken_seconds) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        )
        .bind(`${testKey}_${uid}`, uid, testKey, "REET Level 1", "Teaching", `Student ${uid}`, score, 150, Date.now(), 900)
        .run();
    }

    activeUser.uid = "u2";
    activeUser.email = "u2@eve.test";
    activeUser.isAdmin = false;

    const statsRes = await req(`/api/leaderboard/stats?examId=${encodeURIComponent(testKey)}`);
    assert.equal(statsRes.status, 200);
    const statsJson = await statsRes.json();
    assert.equal(statsJson.success, true);
    assert.equal(statsJson.data.participants, 6);
    assert.equal(statsJson.data.cutoffSource, "auto");
    assert.ok(statsJson.data.dynamicCutoffs.General > 0);
    assert.ok(statsJson.data.dynamicCutoffs.OBC > 0);
    assert.ok(statsJson.data.dynamicCutoffs.SC > 0);
    assert.ok(statsJson.data.dynamicCutoffs.ST > 0);
    assert.ok(statsJson.data.dynamicCutoffs.EWS > 0);
    assert.deepEqual(statsJson.data.cutoffs, statsJson.data.dynamicCutoffs);
  });
});

test("buildPrompt defaults unset language to bilingual and share-sub-exams copies parent syllabus cleanly", async () => {
  const prompt = buildPrompt("RPSC 1st Grade", "Indian History", 50, "");
  assert.ok(prompt.includes("Bilingual (English + Hindi)"));
  assert.ok(prompt.includes("questionTextHi"));

  await isolatedD1(async ({ db }) => {
    await db
      .prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)")
      .bind(OWNER_EMAIL, OWNER_EMAIL, Date.now())
      .run();

    const activeUser = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", activeUser);
      await next();
    });
    app.route("/api/exams", examRoutes);
    const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
    const req = (path, init = {}) => app.fetch(new Request("https://example.test" + path, init), env, {});

    await db.prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at, ai_language) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    ).bind("parent-1", "1st Grade", "Teaching", 180, 150, "/api/exams/parent-1/syllabus?k=syllabi%2Fabc.pdf&v=1234", "grade1.pdf", 2048, 1234, "").run();
    await db.prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, parent_exam_id) VALUES (?, ?, ?, ?, ?, ?)"
    ).bind("sub-1", "English", "Teaching", 180, 150, "parent-1").run();

    const listJson = await (await req("/api/exams")).json();
    const parentRow = listJson.data.find((e) => e.id === "parent-1");
    assert.equal(parentRow.aiLanguage, "bilingual");

    const shareRes = await req("/api/exams/parent-1/syllabus/share-sub-exams", { method: "POST" });
    assert.equal(shareRes.status, 200);
    const shareJson = await shareRes.json();
    assert.equal(shareJson.data.sharedCount, 1);

    const subJson = await (await req("/api/exams/sub-1")).json();
    assert.equal(subJson.data.syllabusFileName, "grade1.pdf");
    assert.equal(subJson.data.syllabusSizeBytes, 2048);
    assert.ok(subJson.data.syllabusUrl.includes("syllabi%2Fabc.pdf"));
  });
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { examRoutes } from "../src/routes/exams.ts";
import { computeDynamicCategoryCutoffs, leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

test("computeDynamicCategoryCutoffs enforces honest sample thresholds, extensible categories, and manual overrides", () => {
  const sparseRows = [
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

  // With default minSample = 30, 9 samples must honestly return insufficient_data (never fabricate estimates)
  const defaultMinCheck = computeDynamicCategoryCutoffs(sparseRows, {});
  assert.equal(defaultMinCheck.cutoffMode, "auto");
  assert.equal(defaultMinCheck.calibrating, true);
  assert.equal(defaultMinCheck.smartAutoCutoffs.estimated, true);
  assert.equal(defaultMinCheck.smartAutoCutoffs.minSample, 30);
  assert.equal(defaultMinCheck.smartAutoCutoffs.statusByCategory.General, "insufficient_data");
  assert.equal(defaultMinCheck.smartAutoCutoffs.categories["OBC (NCL)"].sampleCount, 4);
  assert.equal(defaultMinCheck.smartAutoCutoffs.categories["OBC (NCL)"].status, "insufficient_data");
  assert.deepEqual(defaultMinCheck.dynamicCutoffs, {});

  // With >= 30 samples in General & OBC (NCL), only those categories become ready while SC remains insufficient_data
  const largeRows = [];
  for (let i = 0; i < 32; i++) {
    largeRows.push({ score: 65 + i, total: 100, studentCategory: "General" });
    largeRows.push({ score: 58 + i, total: 100, studentCategory: "OBC (NCL)" });
  }
  largeRows.push({ score: 60, total: 100, studentCategory: "SC" });
  const autoReady = computeDynamicCategoryCutoffs(largeRows, {});
  assert.equal(autoReady.cutoffSource, "auto");
  assert.equal(autoReady.estimated, true);
  assert.equal(autoReady.calibrating, false);
  assert.equal(autoReady.smartAutoCutoffs.statusByCategory.General, "ready");
  assert.equal(autoReady.smartAutoCutoffs.statusByCategory["OBC (NCL)"], "ready");
  assert.equal(autoReady.smartAutoCutoffs.statusByCategory.SC, "insufficient_data");
  assert.equal(typeof autoReady.dynamicCutoffs.General, "number");
  assert.equal(typeof autoReady.dynamicCutoffs["OBC (NCL)"], "number");
  assert.equal(autoReady.dynamicCutoffs.SC, undefined);
  assert.ok(autoReady.dynamicCutoffs.General >= autoReady.dynamicCutoffs["OBC (NCL)"]);

  // Manual override on MBC (NCL) + PwD produces mixed source without fabricating missing categories
  const mixed = computeDynamicCategoryCutoffs(largeRows, { "MBC (NCL)": 77.5, PwD: 55 });
  assert.equal(mixed.cutoffSource, "mixed");
  assert.equal(mixed.effectiveCutoffs["MBC (NCL)"], 77.5);
  assert.equal(mixed.effectiveCutoffs.PwD, 55);
  assert.equal(mixed.effectiveCutoffs.General, autoReady.dynamicCutoffs.General);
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

    // Create exam in auto cutoff mode (minSample = 5) without specifying aiLanguage -> defaults to "bilingual"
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
        cutoffMode: "auto",
        autoCutoffMinSample: 5,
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

    // Seed student users & leaderboard entries across categories (5 General + 1 OBC + 1 SC)
    const testKey = `${examId}__mock1`;
    const students = [
      ["u1", "General", 132],
      ["u2", "General", 120],
      ["u3", "General", 108],
      ["u4", "General", 96],
      ["u4b", "General", 114],
      ["u5", "OBC (NCL)", 118],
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
    assert.equal(statsJson.data.participants, 7);
    assert.equal(statsJson.data.cutoffSource, "auto");
    assert.equal(statsJson.data.estimated, true);
    assert.ok(statsJson.data.dynamicCutoffs.General > 0);
    assert.equal(statsJson.data.smartAutoCutoffs.statusByCategory.General, "ready");
    assert.equal(statsJson.data.smartAutoCutoffs.statusByCategory["OBC (NCL)"], "insufficient_data");
    assert.equal(statsJson.data.smartAutoCutoffs.statusByCategory.SC, "insufficient_data");
    assert.equal(statsJson.data.dynamicCutoffs.SC, undefined);
    assert.deepEqual(statsJson.data.cutoffs, statsJson.data.dynamicCutoffs);
  });
});

test("share-sub-exams copies parent syllabus cleanly and defaults unset language to bilingual", async () => {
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

    // Without an approved official_documents row, share-sub-exams must reject (no gatekeeper bypass)
    const blockedShare = await req("/api/exams/parent-1/syllabus/share-sub-exams", { method: "POST" });
    assert.equal(blockedShare.status, 400);
    assert.equal((await blockedShare.json()).code, "DOC_GATE_REQUIRED");

    // Once approved in official_documents, sharing succeeds cleanly
    await db.prepare(
      `INSERT INTO official_documents (
         id, sha256, storage_ref, file_name, capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at
       ) VALUES (?, ?, ?, ?, 'admin_upload', 'admin_uploaded', 'syllabus', ?, NULL, ?, ?)`
    ).bind("doc-parent-1", "a".repeat(64), "syllabi/abc.pdf", "grade1.pdf", 1234, 1234, 1234).run();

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

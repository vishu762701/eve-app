import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { examRoutes } from "../src/routes/exams.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { readAppConfig } from "../src/util/appConfig.ts";

function createMockR2Bucket() {
  const objects = new Map();
  return {
    objects,
    async put(key, body, opts = {}) {
      const buf = body instanceof ArrayBuffer ? new Uint8Array(body) : new Uint8Array(body);
      objects.set(key, { bytes: buf, httpMetadata: opts.httpMetadata || {} });
    },
    async get(key) {
      const entry = objects.get(key);
      if (!entry) return null;
      return {
        httpMetadata: entry.httpMetadata,
        async arrayBuffer() {
          return entry.bytes.buffer.slice(entry.bytes.byteOffset, entry.bytes.byteOffset + entry.bytes.byteLength);
        },
      };
    },
    async delete(keys) {
      const list = Array.isArray(keys) ? keys : [keys];
      for (const k of list) objects.delete(k);
    },
  };
}

function buildApp(d1, user, r2Bucket = null) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      ...(r2Bucket ? { EMOJI_BUCKET: r2Bucket } : {}),
    };
    if (user) {
      c.set("user", user);
    }
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  app.route("/api/admin", adminRoutes);
  app.get("/api/app-config", async (c) => {
    const config = await readAppConfig(c.env.DB);
    return c.json({ success: true, data: config });
  });
  return app;
}

function seedAdminsAndExam(sqlite) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("pronlike9@gmail.com", 1000);
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("noperm@eve.app", 1000);
  sqlite
    .prepare("INSERT OR IGNORE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run("noperm@eve.app", JSON.stringify(["view_analytics_logs"]), "Viewer", 1000);

  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, negative_marking_text, publish_mode)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("ex-1", "UPSC Prelims", "UPSC", 120, 100, "Test 1", "1/3", "live");
}

test("GET /api/generated-tests returns generated tests in natural ascending creation order", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);

  const qJson = JSON.stringify([
    {
      id: "q-1",
      questionText: "Capital of India?",
      optionA: "Delhi",
      optionB: "Mumbai",
      optionC: "Kolkata",
      optionD: "Chennai",
      correctAnswer: "A",
      explanation: "New Delhi",
    },
  ]);
  const insert = sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, available_from)
     VALUES (?, ?, ?, ?, ?, ?, 'live', 1, ?, 0)`
  );
  // Insert out of order
  insert.run("gt-3", "ex-1", "UPSC Prelims", "Test 3", "Test 3", 3000, qJson);
  insert.run("gt-1", "ex-1", "UPSC Prelims", "Test 1", "Test 1", 1000, qJson);
  insert.run("gt-2", "ex-1", "UPSC Prelims", "Test 2", "Test 2", 2000, qJson);
  insert.run("gt-4", "ex-1", "UPSC Prelims", "Test 4", "Test 4", 4000, qJson);

  const studentApp = buildApp(d1, { uid: "stu-1", email: "student@example.com", isAdmin: false });
  const res = await studentApp.request("http://localhost/api/generated-tests?examId=ex-1");
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.success, true);
  assert.deepEqual(
    body.data.map((t) => t.testNumber),
    ["Test 1", "Test 2", "Test 3", "Test 4"]
  );
});

test("Exam avatar supports R2 image upload/replace, public fetch, emoji/color set, DELETE reset, and manage_exams guard", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);
  const r2 = createMockR2Bucket();

  const ownerApp = buildApp(d1, { uid: "owner-1", email: "pronlike9@gmail.com", isAdmin: true }, r2);
  const noPermApp = buildApp(d1, { uid: "mod-1", email: "noperm@eve.app", isAdmin: true }, r2);

  // Forbidden without manage_exams right
  const denied = await noPermApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ avatarEmoji: "📘", avatarColor: 2 }),
  });
  assert.equal(denied.status, 403);

  // Set emoji & color avatar
  const emojiRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ avatarEmoji: "📘", avatarColor: 3 }),
  });
  assert.equal(emojiRes.status, 200);
  const emojiJson = await emojiRes.json();
  assert.equal(emojiJson.data.avatarEmoji, "📘");
  assert.equal(emojiJson.data.avatarColor, 3);
  assert.equal(emojiJson.data.avatarUrl, "");

  // GET /api/exams exposes avatar fields
  const listAfterEmoji = await (await ownerApp.request("http://localhost/api/exams")).json();
  assert.equal(listAfterEmoji.data[0].avatarEmoji, "📘");
  assert.equal(listAfterEmoji.data[0].avatarColor, 3);

  // Upload PNG image to R2
  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 1, 1, 2, 3, 4]);
  const pngBase64 = Buffer.from(pngBytes).toString("base64");
  const imgRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ base64: pngBase64, mimeType: "image/png" }),
  });
  assert.equal(imgRes.status, 200);
  const imgJson = await imgRes.json();
  assert.ok(imgJson.data.avatarUrl.startsWith("/api/exams/ex-1/avatar?k=exam-avatars"));
  assert.equal(imgJson.data.avatarEmoji, "");
  assert.equal(r2.objects.size, 1);
  const firstKey = [...r2.objects.keys()][0];

  // Public GET /api/exams/:id/avatar fetches R2 bytes cleanly
  const publicApp = buildApp(d1, null, r2);
  const mediaRes = await publicApp.request(`http://localhost${imgJson.data.avatarUrl}`);
  assert.equal(mediaRes.status, 200);
  assert.equal(mediaRes.headers.get("content-type"), "image/png");
  const servedBytes = new Uint8Array(await mediaRes.arrayBuffer());
  assert.deepEqual(servedBytes, pngBytes);

  // Replace with GIF cleans up old PNG from R2
  const gifBytes = new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0, 0, 0, 0x3b]);
  const gifRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ base64: Buffer.from(gifBytes).toString("base64"), mimeType: "image/gif" }),
  });
  assert.equal(gifRes.status, 200);
  assert.equal(r2.objects.size, 1);
  assert.equal(r2.objects.has(firstKey), false);

  // Reject non-image invalid format
  const badRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ base64: Buffer.from("not-an-image-payload").toString("base64"), mimeType: "text/plain" }),
  });
  assert.equal(badRes.status, 400);

  // DELETE /api/exams/:id/avatar clears avatar and deletes R2 object
  const delRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", { method: "DELETE" });
  assert.equal(delRes.status, 200);
  assert.equal(r2.objects.size, 0);
  const listAfterDel = await (await ownerApp.request("http://localhost/api/exams")).json();
  assert.equal(listAfterDel.data[0].avatarUrl, "");
  assert.equal(listAfterDel.data[0].avatarEmoji, "");
  assert.equal(listAfterDel.data[0].avatarColor, null);
});

test("Exam routes degrade gracefully when pre-0033 D1 exams table lacks avatar columns", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);
  sqlite.exec("ALTER TABLE exams DROP COLUMN avatar_url");
  sqlite.exec("ALTER TABLE exams DROP COLUMN avatar_emoji");
  sqlite.exec("ALTER TABLE exams DROP COLUMN avatar_color");

  const ownerApp = buildApp(d1, { uid: "owner-1", email: "pronlike9@gmail.com", isAdmin: true });
  const examsRes = await ownerApp.request("http://localhost/api/exams");
  assert.equal(examsRes.status, 200);
  const examsJson = await examsRes.json();
  assert.equal(examsJson.data[0].avatarEmoji, "");
  assert.equal(examsJson.data[0].avatarColor, null);

  const dashRes = await ownerApp.request("http://localhost/api/admin/dashboard");
  assert.equal(dashRes.status, 200);
});

test("Animated emoji (tg_anim) and sticker (tg_anim_st) avatars persist across multipart, binary+header, and JSON and return on public student GETs", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);
  const qJson = JSON.stringify([
    {
      id: "q-1",
      questionText: "Q1?",
      optionA: "A",
      optionB: "B",
      optionC: "C",
      optionD: "D",
      correctAnswer: "A",
      explanation: "Exp",
    },
  ]);
  sqlite
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, available_from)
       VALUES (?, ?, ?, ?, ?, ?, 'live', 1, ?, 0)`
    )
    .run("gt-1", "ex-1", "UPSC Prelims", "Test 1", "Test 1", 1000, qJson);

  const r2 = createMockR2Bucket();
  const ownerApp = buildApp(d1, { uid: "owner-1", email: "pronlike9@gmail.com", isAdmin: true }, r2);
  const studentApp = buildApp(d1, { uid: "stu-1", email: "student@example.com", isAdmin: false }, r2);
  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 1, 1, 2, 3, 4]);
  const emojiDescriptor = "tg_anim:123456:FF112233,FF445566";
  const stickerDescriptor = "tg_anim_st:100:200:300:112233,445566";

  // 1. Exam avatar via multipart/form-data with avatarEmoji field
  const examForm = new FormData();
  examForm.append("file", new File([pngBytes], "avatar.png", { type: "image/png" }));
  examForm.append("avatarEmoji", emojiDescriptor);
  const examUpRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    body: examForm,
  });
  assert.equal(examUpRes.status, 200);
  const examUpJson = await examUpRes.json();
  assert.equal(examUpJson.data.avatarEmoji, emojiDescriptor);

  const studentExams = await (await studentApp.request("http://localhost/api/exams")).json();
  assert.equal(studentExams.data[0].avatarEmoji, emojiDescriptor);

  // 2. Exam avatar via binary image/* + X-Eve-Avatar-Emoji with tg_anim_st:...
  const examStickerRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: {
      "Content-Type": "image/png",
      "X-Eve-Avatar-Emoji": stickerDescriptor,
    },
    body: pngBytes,
  });
  assert.equal(examStickerRes.status, 200);
  const studentExams2 = await (await studentApp.request("http://localhost/api/exams")).json();
  assert.equal(studentExams2.data[0].avatarEmoji, stickerDescriptor);

  // 3. Generated test avatar via multipart/form-data and binary+header
  const testForm = new FormData();
  testForm.append("file", new File([pngBytes], "test.png", { type: "image/png" }));
  testForm.append("avatarEmoji", emojiDescriptor);
  const testUpRes = await ownerApp.request("http://localhost/api/generated-tests/gt-1/avatar", {
    method: "POST",
    body: testForm,
  });
  assert.equal(testUpRes.status, 200);
  assert.equal((await testUpRes.json()).data.avatarEmoji, emojiDescriptor);

  const studentTests = await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json();
  assert.equal(studentTests.data[0].avatarEmoji, emojiDescriptor);

  const testStickerRes = await ownerApp.request("http://localhost/api/generated-tests/gt-1/avatar", {
    method: "POST",
    headers: {
      "Content-Type": "image/png",
      "X-Eve-Avatar-Emoji": stickerDescriptor,
    },
    body: pngBytes,
  });
  assert.equal(testStickerRes.status, 200);
  const studentTests2 = await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json();
  assert.equal(studentTests2.data[0].avatarEmoji, stickerDescriptor);

  // 4. Announcement channel avatar via multipart/form-data -> public GET /api/app-config
  const chForm = new FormData();
  chForm.append("file", new File([pngBytes], "channel.png", { type: "image/png" }));
  chForm.append("avatarEmoji", emojiDescriptor);
  const chRes = await ownerApp.request("http://localhost/api/admin/announcement-channel/avatar", {
    method: "POST",
    body: chForm,
  });
  assert.equal(chRes.status, 200);
  assert.equal((await chRes.json()).data.announcementChannelAvatarEmoji, emojiDescriptor);

  const publicCfg = await (await studentApp.request("http://localhost/api/app-config")).json();
  assert.equal(publicCfg.data.announcementChannelAvatarEmoji, emojiDescriptor);
});

test("POST /api/exams/:id/tests/avatar supports copyFromExam, animated emoji playback, image upload, and RBAC 403", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);
  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, test_number, negative_marking_text, publish_mode)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("ex-2", "SSC CGL", "SSC", 60, 50, "Test 1", "0.5", "live");

  const qJson = JSON.stringify([
    {
      id: "q-1",
      questionText: "Q1?",
      optionA: "A",
      optionB: "B",
      optionC: "C",
      optionD: "D",
      correctAnswer: "A",
      explanation: "Exp",
    },
  ]);
  const insTest = sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, available_from)
     VALUES (?, ?, ?, ?, ?, ?, 'live', 1, ?, 0)`
  );
  insTest.run("gt-1", "ex-1", "UPSC Prelims", "Test 1", "Test 1", 1000, qJson);
  insTest.run("gt-2", "ex-1", "UPSC Prelims", "Test 2", "Test 2", 2000, qJson);
  insTest.run("gt-other", "ex-2", "SSC CGL", "Test 1", "Test 1", 3000, qJson);

  const r2 = createMockR2Bucket();
  const ownerApp = buildApp(d1, { uid: "owner-1", email: "pronlike9@gmail.com", isAdmin: true }, r2);
  const noPermApp = buildApp(d1, { uid: "viewer-1", email: "noperm@eve.app", isAdmin: true }, r2);
  const studentApp = buildApp(d1, { uid: "stu-1", email: "student@example.com", isAdmin: false }, r2);

  // 1. RBAC 403 without manage_exams
  const forbiddenRes = await noPermApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ copyFromExam: true }),
  });
  assert.equal(forbiddenRes.status, 403);

  // 2. Upload exam DP then bulk copyFromExam -> applies to gt-1 & gt-2 only, not gt-other
  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 1, 9, 8, 7, 6]);
  const emojiDescriptor = "tg_anim:777888:112233,445566:loop";
  const examRes = await ownerApp.request("http://localhost/api/exams/ex-1/avatar", {
    method: "POST",
    headers: {
      "Content-Type": "image/png",
      "X-Eve-Avatar-Emoji": emojiDescriptor,
    },
    body: pngBytes,
  });
  assert.equal(examRes.status, 200);
  const examData = (await examRes.json()).data;

  const copyRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ copyFromExam: true }),
  });
  assert.equal(copyRes.status, 200);
  const copyJson = await copyRes.json();
  assert.equal(copyJson.data.updatedCount, 2);
  assert.equal(copyJson.data.avatarUrl, examData.avatarUrl);
  assert.equal(copyJson.data.avatarEmoji, emojiDescriptor);

  const ex1Tests = (await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json()).data;
  assert.equal(ex1Tests.length, 2);
  assert.equal(ex1Tests[0].avatarUrl, examData.avatarUrl);
  assert.equal(ex1Tests[0].avatarEmoji, emojiDescriptor);
  assert.equal(ex1Tests[1].avatarUrl, examData.avatarUrl);
  assert.equal(ex1Tests[1].avatarEmoji, emojiDescriptor);

  const ex2Tests = (await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-2")).json()).data;
  assert.equal(ex2Tests[0].avatarUrl, "");
  assert.equal(ex2Tests[0].avatarEmoji, "");

  // 3. Playback/emoji-only update preserving existing image URL
  const nextDescriptor = "tg_anim:777888:112233,445566:1x";
  const playRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ avatarEmoji: nextDescriptor, preserveAvatarUrl: true }),
  });
  assert.equal(playRes.status, 200);
  const ex1TestsAfter = (await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json()).data;
  assert.equal(ex1TestsAfter[0].avatarUrl, examData.avatarUrl);
  assert.equal(ex1TestsAfter[0].avatarEmoji, nextDescriptor);
  assert.equal(ex1TestsAfter[1].avatarEmoji, nextDescriptor);

  // 4. Direct image upload once -> updates all tests and serves media bytes
  const bulkUploadRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: {
      "Content-Type": "image/png",
      "X-Eve-Avatar-Emoji": "tg_anim:999000:FF0000:loop",
    },
    body: pngBytes,
  });
  assert.equal(bulkUploadRes.status, 200);
  const bulkUploadJson = await bulkUploadRes.json();
  assert.equal(bulkUploadJson.data.updatedCount, 2);
  assert.match(bulkUploadJson.data.avatarUrl, /\/api\/exams\/ex-1\/tests\/avatar\?/);

  const mediaRes = await studentApp.request(`http://localhost${bulkUploadJson.data.avatarUrl}`);
  assert.equal(mediaRes.status, 200);
  const served = new Uint8Array(await mediaRes.arrayBuffer());
  assert.deepEqual(served, pngBytes);

  // Audit log entry recorded
  const auditRow = sqlite
    .prepare("SELECT action_type FROM admin_audit_log WHERE action_type = 'EXAM_TESTS_BULK_AVATAR_UPDATED' LIMIT 1")
    .get();
  assert.equal(auditRow?.action_type, "EXAM_TESTS_BULK_AVATAR_UPDATED");
});

test("POST /api/exams/:id/tests/avatar bulk playbackMode updates existing animated DPs without re-uploading", async () => {
  const { sqlite, d1 } = isolatedD1();
  seedAdminsAndExam(sqlite);
  const qJson = JSON.stringify([
    { id: "q-1", questionText: "Q1?", optionA: "A", optionB: "B", optionC: "C", optionD: "D", correctAnswer: "A", explanation: "Exp" },
  ]);
  const insTest = sqlite.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, questions_json, available_from, avatar_url, avatar_emoji)
     VALUES (?, ?, ?, ?, ?, ?, 'live', 1, ?, 0, ?, ?)`
  );
  insTest.run("gt-anim-1", "ex-1", "UPSC Prelims", "Test 1", "Test 1", 1000, qJson, "/api/generated-tests/gt-anim-1/avatar?k=x", "tg_anim:111222:AABBCCDD,11223344");
  insTest.run("gt-anim-2", "ex-1", "UPSC Prelims", "Test 2", "Test 2", 2000, qJson, "/api/generated-tests/gt-anim-2/avatar?k=y", "tg_anim_st:99:88:77:112233,445566|off");
  insTest.run("gt-static", "ex-1", "UPSC Prelims", "Test 3", "Test 3", 3000, qJson, "/api/generated-tests/gt-static/avatar?k=z", "\uD83D\uDCDA");

  const r2 = createMockR2Bucket();
  const ownerApp = buildApp(d1, { uid: "owner-1", email: "pronlike9@gmail.com", isAdmin: true }, r2);
  const studentApp = buildApp(d1, { uid: "stu-1", email: "student@example.com", isAdmin: false }, r2);

  // Invalid playbackMode returns 400
  const badRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ playbackMode: "5x" }),
  });
  assert.equal(badRes.status, 400);

  // Set playbackMode = "2x" across all existing animated DPs
  const set2xRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ playbackMode: "2x" }),
  });
  assert.equal(set2xRes.status, 200);
  const set2xJson = await set2xRes.json();
  assert.equal(set2xJson.data.updatedCount, 2);
  assert.equal(set2xJson.data.totalTests, 3);
  assert.equal(set2xJson.data.playbackMode, "2x");

  const testsAfter2x = (await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json()).data;
  const byId2x = Object.fromEntries(testsAfter2x.map((t) => [t.id, t]));
  assert.equal(byId2x["gt-anim-1"].avatarEmoji, "tg_anim:111222:AABBCCDD,11223344|2x");
  assert.equal(byId2x["gt-anim-1"].avatarUrl, "/api/generated-tests/gt-anim-1/avatar?k=x");
  assert.equal(byId2x["gt-anim-2"].avatarEmoji, "tg_anim_st:99:88:77:112233,445566|2x");
  assert.equal(byId2x["gt-static"].avatarEmoji, "\uD83D\uDCDA");

  // Set playbackMode = "loop" -> removes pipe suffix
  const setLoopRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ playbackMode: "loop" }),
  });
  assert.equal(setLoopRes.status, 200);
  const testsAfterLoop = (await (await studentApp.request("http://localhost/api/generated-tests?examId=ex-1")).json()).data;
  const byIdLoop = Object.fromEntries(testsAfterLoop.map((t) => [t.id, t]));
  assert.equal(byIdLoop["gt-anim-1"].avatarEmoji, "tg_anim:111222:AABBCCDD,11223344");
  assert.equal(byIdLoop["gt-anim-2"].avatarEmoji, "tg_anim_st:99:88:77:112233,445566");

  // Supports playbackMode alongside copyFromExam
  sqlite.prepare("UPDATE exams SET avatar_emoji = 'tg_anim:555666:11223344' WHERE id = 'ex-1'").run();
  const copy3xRes = await ownerApp.request("http://localhost/api/exams/ex-1/tests/avatar", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ copyFromExam: true, playbackMode: "3x" }),
  });
  assert.equal(copy3xRes.status, 200);
  const copy3xJson = await copy3xRes.json();
  assert.equal(copy3xJson.data.avatarEmoji, "tg_anim:555666:11223344|3x");

  const auditRow = sqlite
    .prepare("SELECT metadata FROM admin_audit_log WHERE action_type = 'EXAM_TESTS_BULK_AVATAR_UPDATED' ORDER BY timestamp DESC LIMIT 1")
    .get();
  assert.ok(auditRow?.metadata);
});

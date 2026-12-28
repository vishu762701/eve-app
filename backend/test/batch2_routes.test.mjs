import {readableFixturePdf} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { bannerRoutes } from "../src/routes/banners.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { questionRoutes } from "../src/routes/questions.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { maybeHandleGeminiGateFetch } from "./support/recordedDocGate.mjs";

function makeR2Mock() {
  const objects = new Map();
  return {
    objects,
    async put(key, body) {
      objects.set(key, body instanceof ArrayBuffer ? new Uint8Array(body) : new Uint8Array(body));
    },
    async get(key) {
      const val = objects.get(key);
      if (!val) return null;
      return {
        async arrayBuffer() {
          return val.buffer.slice(val.byteOffset, val.byteOffset + val.byteLength);
        },
      };
    },
    async delete(keys) {
      const arr = Array.isArray(keys) ? keys : [keys];
      for (const k of arr) objects.delete(k);
    },
  };
}

function makeApp(d1, sqlite, user = { uid: "u-owner", email: "owner@example.test", isAdmin: true }, r2 = makeR2Mock()) {
  if (user?.isAdmin) {
    sqlite.prepare("INSERT OR IGNORE INTO admins(email, created_at) VALUES (?, 1)").run(user.email);
  }
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      EMOJI_BUCKET: r2,
      OWNER_EMAILS: "owner@example.test",
      FIREBASE_PROJECT_ID: "test-project",
      GEMINI_API_KEY_1: "synthetic-fixture-only",
    };
    if (user) c.set("user", user);
    await next();
  });
  app.route("/api/banners", bannerRoutes);
  app.route("/api/exams", examRoutes);
  app.route("/api/questions", questionRoutes);
  app.route("/api/generated-tests", generatedTestRoutes);
  return { app, r2 };
}

test("Batch 2 Banners: enforces https://-only links, hidden upload flag, and bulk drag reorder", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const { app } = makeApp(d1, sqlite);

  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4]);

  // Reject http:// on upload
  let res = await app.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(pngBytes).toString("base64"),
      mimeType: "image/png",
      linkUrl: "http://insecure.example.com",
      linkLabel: "Bad",
    }),
  });
  assert.equal(res.status, 400);

  // Hidden upload via active: false + https:// link
  res = await app.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(pngBytes).toString("base64"),
      mimeType: "image/png",
      linkUrl: "https://eve.example/offer",
      linkLabel: "Hidden Promo",
      active: false,
    }),
  });
  assert.equal(res.status, 201);
  const b1 = (await res.json()).data;
  assert.equal(b1.active, false);

  // Active upload
  res = await app.request("http://localhost/api/banners", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      base64: Buffer.from(pngBytes).toString("base64"),
      mimeType: "image/png",
      linkUrl: "https://eve.example/live",
      linkLabel: "Live Banner",
      active: true,
    }),
  });
  assert.equal(res.status, 201);
  const b2 = (await res.json()).data;
  assert.equal(b2.active, true);

  // Reject http:// on link update
  res = await app.request(`http://localhost/api/banners/${b2.id}/link`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ linkUrl: "http://example.com", linkLabel: "Nope" }),
  });
  assert.equal(res.status, 400);

  // Bulk reorder [b2.id, b1.id]
  res = await app.request("http://localhost/api/banners/reorder", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ orderedIds: [b2.id, b1.id] }),
  });
  assert.equal(res.status, 200);

  const manageList = await (await app.request("http://localhost/api/banners/manage")).json();
  assert.deepEqual(manageList.data.map((x) => x.id), [b2.id, b1.id]);
});

test("Batch 2 Exams & Syllabus: PUT /api/exams/reorder persists order and syllabus stores size/timestamp", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const { app } = makeApp(d1, sqlite);

  const createExam = async (name) => {
    const r = await app.request("http://localhost/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examName: name, category: "SSC", timeLimitMinutes: 60, questionCount: 25 }),
    });
    assert.equal(r.status, 201);
    return (await r.json()).data.id;
  };

  const idA = await createExam("Alpha Exam");
  const idB = await createExam("Beta Exam");

  // Reorder [idB, idA] -> GET /api/exams reflects new display_order
  const reorderRes = await app.request("http://localhost/api/exams/reorder", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ orderedIds: [idB, idA] }),
  });
  assert.equal(reorderRes.status, 200);

  const listJson = await (await app.request("http://localhost/api/exams")).json();
  assert.deepEqual(listJson.data.map((e) => e.id), [idB, idA]);

  // Upload syllabus PDF -> sizeBytes & uploadedAt returned and persisted
  const pdfHeader = readableFixturePdf("Alpha Exam",2026);
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const gateResp = maybeHandleGeminiGateFetch(url, init);
    if (gateResp) return gateResp;
    return origFetch(url, init);
  };
  let upRes;
  try {
    upRes = await app.request(`http://localhost/api/exams/${idA}/syllabus`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ fileName: "ssc_cgl_syllabus.pdf", base64: Buffer.from(pdfHeader).toString("base64") }),
    });
  } finally {
    globalThis.fetch = origFetch;
  }
  assert.equal(upRes.status, 200);
  const upBody = await upRes.json();
  assert.equal(upBody.data.syllabusFileName, "ssc_cgl_syllabus.pdf");
  assert.equal(upBody.data.syllabusSizeBytes, pdfHeader.byteLength);
  assert.ok(upBody.data.syllabusUploadedAt > 0);

  const getExam = await (await app.request(`http://localhost/api/exams/${idA}`)).json();
  assert.equal(getExam.data.syllabusSizeBytes, pdfHeader.byteLength);
  assert.ok(getExam.data.syllabusUploadedAt > 0);

  // Remove syllabus clears size & timestamp
  const delRes = await app.request(`http://localhost/api/exams/${idA}/syllabus`, { method: "DELETE" });
  assert.equal(delRes.status, 200);
  const afterDel = await (await app.request(`http://localhost/api/exams/${idA}`)).json();
  assert.equal(afterDel.data.syllabusFileName, "");
  assert.equal(afterDel.data.syllabusSizeBytes, 0);
});

test("Batch 2 Questions: bulk-topic updates topic cleanly and GET attaches isFlagged for admins", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const { app } = makeApp(d1, sqlite);

  sqlite.prepare(
    "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count) VALUES ('ex-q', 'SSC Bank', 60, 'SSC', 25)"
  ).run();
  sqlite.prepare(
    `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
     VALUES ('q1', 'ex-q', 'Question 1?', 'A1', 'B1', 'C1', 'D1', 'A', 'Old'),
            ('q2', 'ex-q', 'Question 2?', 'A2', 'B2', 'C2', 'D2', 'B', '')`
  ).run();
  sqlite.prepare(
    `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, student_id, student_email, timestamp, status, report_type)
     VALUES ('rep-1', 'q1', 'ex-q', 'SSC Bank', 'Question 1?', 'Wrong option', 'stu-1', 'stu@example.com', 1000, 'pending', 'wrong_answer')`
  ).run();

  const bulkRes = await app.request("http://localhost/api/questions/bulk-topic", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["q1", "q2"], topic: "Indian Polity" }),
  });
  assert.equal(bulkRes.status, 200);
  assert.equal((await bulkRes.json()).count, 2);

  const listBody = await (await app.request("http://localhost/api/questions/exam/ex-q")).json();
  const q1 = listBody.data.find((q) => q.id === "q1");
  const q2 = listBody.data.find((q) => q.id === "q2");
  assert.equal(q1.topic, "Indian Polity");
  assert.equal(q2.topic, "Indian Polity");
  assert.equal(q1.isFlagged, true);
  assert.equal(q1.flagCount, 1);
  assert.equal(q2.isFlagged, false);
});

test("Batch 2 Review Queue: bulk-status, failures route, and provenance visibility", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());
  const { app: adminApp } = makeApp(d1, sqlite, { uid: "u-owner", email: "owner@example.test", isAdmin: true });
  const { app: studentApp } = makeApp(d1, sqlite, { uid: "u-stu", email: "stu@example.com", isAdmin: false });

  sqlite.prepare(
    "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count) VALUES ('ex-rev', 'CGL Mains', 60, 'SSC', 1)"
  ).run();
  const validJson = JSON.stringify([
    { questionText: "2+2?", optionA: "3", optionB: "4", optionC: "5", optionD: "6", correctAnswer: "B", explanation: "Math" },
  ]);
  sqlite.prepare(
    `INSERT INTO generated_tests
      (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, syllabus_used, prompt_used, questions_json, ai_provider, ai_model)
     VALUES ('gt-1', 'ex-rev', 'CGL Mains', 'Test 1', 'CGL Mains - Test 1', 1700000000000, 'draft', 1, 'Polity PDF', 'Focus on Polity', ?, 'groq', 'llama-3.3-70b-versatile')`
  ).run(validJson);
  sqlite.prepare(
    `INSERT INTO generation_jobs (id, exam_id, exam_name, source, requested_count, status, started_at, completed_at, error_category)
     VALUES ('job-1', 'ex-rev', 'CGL Mains', 'manual', 25, 'failed', 1700000001000, 1700000005000, 'Provider timeout (504)')`
  ).run();

  // Admin sees provenance; student never sees promptUsed/aiProvider
  const adminTests = await (await adminApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(adminTests.data[0].aiProvider, "groq");
  assert.equal(adminTests.data[0].promptUsed, "Focus on Polity");
  assert.equal(adminTests.data[0].syllabusUsed, "Polity PDF");

  // Bulk approve gt-1 -> live
  const bulkApprove = await adminApp.request("http://localhost/api/generated-tests/bulk-status", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ids: ["gt-1"], status: "approved" }),
  });
  assert.equal(bulkApprove.status, 200);

  const studentTests = await (await studentApp.request("http://localhost/api/generated-tests")).json();
  assert.equal(studentTests.data.length, 1);
  assert.equal("promptUsed" in studentTests.data[0], false);
  assert.equal("aiProvider" in studentTests.data[0], false);

  // Failures list
  const failRes = await adminApp.request("http://localhost/api/generated-tests/failures");
  assert.equal(failRes.status, 200);
  const failJson = await failRes.json();
  assert.equal(failJson.data.length, 1);
  assert.equal(failJson.data[0].errorMessage, "Provider timeout (504)");
});

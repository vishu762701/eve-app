import {readableFixturePdf} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { buildExamSyllabusVaultPath } from "../src/services/adminSyllabusCopilot.ts";
import { resetGeminiFailoverStateForTests } from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { approvedClassifier, maybeHandleGeminiGateFetch } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";
const SAMPLE_PDF_BYTES=readableFixturePdf("National Testing Agency NEET UG",2026);

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

test("Pack 12 R2.D2: buildExamSyllabusVaultPath produces human-readable exam-named vault path", () => {
  const { vaultPath, displayFileName } = buildExamSyllabusVaultPath("NEET UG", "abcdef1234567890");
  assert.equal(displayFileName, "NEET_UG_Syllabus.pdf");
  assert.equal(vaultPath, "syllabi/NEET_UG_Syllabus_abcdef.pdf");

  const dupSuffix = buildExamSyllabusVaultPath("Rajasthan Police Syllabus.pdf", "112233445566");
  assert.equal(dupSuffix.displayFileName, "Rajasthan_Police_Syllabus.pdf");
  assert.equal(dupSuffix.vaultPath, "syllabi/Rajasthan_Police_Syllabus_112233.pdf");
});

test("Pack 12 R2.D1+D2: stage + save and stage + attach trigger Media Vault uploadFile exactly 1 time with exam name", async () => {
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite, now);

  let uploadCalls = 0;
  let lastUploadedFileName = "";
  let lastUploadedCaption = "";
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("api.telegram.org") && String(url).includes("/sendDocument")) {
      uploadCalls++;
      const form = init?.body;
      if (form && typeof form.get === "function") {
        const doc = form.get("document");
        lastUploadedFileName = doc?.name || "";
        lastUploadedCaption = String(form.get("caption") || "");
      }
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 777, document: { file_id: "TG_DEDUP_777" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if(String(url).includes("api.telegram.org") && String(url).includes("/getFile"))return Response.json({ok:true,result:{file_path:"documents/fixture.pdf"}});
    if(String(url).includes("api.telegram.org/file/"))return new Response(SAMPLE_PDF_BYTES,{headers:{"content-type":"application/pdf"}});
    return origFetch(url, init);
  };

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", {
        uid: "owner",
        email: OWNER_EMAIL,
        isAdmin: true,
        isOwner: true,
        rights: ["manage_exams", "manage_syllabus"],
      });
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({
      now: () => now,
      fetchImpl: async (url) => {
        if(String(url)==="https://nta.ac.in/")return new Response('<li>National Testing Agency NEET UG Examination 2026 Syllabus <a href="/neet_ug_syllabus.pdf">Download</a></li>',{headers:{"content-type":"text/html"}});
        if (String(url) === "https://nta.ac.in/neet_ug_syllabus.pdf") {
          return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        return new Response("not found", { status: 404 });
      },
    }));
    app.route("/api/exams", examRoutes);

    const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, TELEGRAM_BOT_TOKEN: "123:TOK", TELEGRAM_MEDIA_CHANNEL_ID: "-1001" };

    // 1. Stage official syllabus PDF
    const rStage1 = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        officialSyllabusUrl: "https://nta.ac.in/neet_ug_syllabus.pdf",
        examName: "NEET UG",
      }),
    }), env, {});
    assert.equal(rStage1.status, 200);
    const jStage1 = await rStage1.json();
    assert.equal(jStage1.data.staged, true,JSON.stringify(jStage1.data));
    assert.equal(uploadCalls, 1);
    assert.ok(lastUploadedFileName.includes("NEET_UG_Syllabus"));
    assert.ok(lastUploadedFileName.endsWith(".pdf"));
    assert.ok(lastUploadedCaption.includes("syllabi/NEET_UG_Syllabus_"));

    // 2. Stage identical PDF again -> deduplicated, still 1 upload!
    const rStage2 = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        officialSyllabusUrl: "https://nta.ac.in/neet_ug_syllabus.pdf",
        examName: "NEET UG",
      }),
    }), env, {});
    assert.equal(rStage2.status, 200);
    const jStage2 = await rStage2.json();
    assert.equal(jStage2.data.staged, true);
    assert.equal(jStage2.data.deduplicated, true);
    assert.equal(uploadCalls, 1);

    // 3. Save new exam using stagedSyllabusUrl -> still 1 upload!
    const rCreate = await app.fetch(new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "NEET UG",
        category: "Medical & Engineering",
        questionCount: 180,
        timeLimitMinutes: 180,
        syllabusUrl: jStage1.data.syllabusUrl,
        syllabusFileName: jStage1.data.syllabusFileName,
        officialSyllabusUrl: "https://nta.ac.in/neet_ug_syllabus.pdf",
      }),
    }), env, {});
    assert.equal(rCreate.status, 201);
    const created = (await rCreate.json()).data;
    assert.equal(uploadCalls, 1);

    // 4. Attach same staged PDF via /syllabus-attach -> still 1 upload!
    const rAttach = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-attach", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId: created.id,
        stagedSyllabusUrl: jStage1.data.syllabusUrl,
        syllabusHash: jStage1.data.sha256,
        syllabusOutline: "Physics, Chemistry, Biology",
      }),
    }), env, {});
    assert.equal(rAttach.status, 200, await rAttach.clone().text());
    assert.equal(uploadCalls, 1);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Pack 12 R2.D3: homepage timeout falls back to 2nd candidate .pdf -> verified + staged PDF; syllabus-fetch populates outline on timeout", async () => {
  resetGeminiFailoverStateForTests();
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite, now);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, ?, ?, ?)")
    .run("ex_raj", "Rajasthan Police Constable General", "Police & Defence", 120, 150);

  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes("api.telegram.org")) {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 888, document: { file_id: "TG_RAJ_888" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url);
  };

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", { uid: "owner", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] });
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({
      now: () => now,

      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          if (Array.isArray(body.tools) && body.tools.length > 0) {
            return new Response("Search grounding quota 0", { status: 403 });
          }
          const txt = JSON.stringify(body);
          if (txt.includes("syllabusOutline")) {
            return new Response(
              JSON.stringify({
                candidates: [{
                  content: {
                    parts: [{
                      text: JSON.stringify({
                        syllabusOutline: "Unit 1: Reasoning\nUnit 2: Rajasthan GK",
                        units: [
                          { id: "U1", text: "Reasoning & Computer" },
                          { id: "U2", text: "Rajasthan GK & Current Affairs" },
                        ],
                        officialYear: 2026,
                        scannedOrGarbled: false,
                      }),
                    }],
                  },
                }],
              }),
              { status: 200, headers: { "Content-Type": "application/json" } }
            );
          }
          return new Response(
            JSON.stringify({
              candidates: [{
                content: {
                  parts: [{
                    text: JSON.stringify({
                      officialName: "Rajasthan Police Constable General",
                      conductingBoard: "Rajasthan Police",
                      category: "Police & Defence",
                      questionCount: 150,
                      totalMarks: 150,
                      timeLimitMinutes: 120,
                      marksPerQuestion: "1",
                      negativeMarkFraction: "1/4",
                      officialWebsiteUrl: "https://police.rajasthan.gov.in/",
                      officialSyllabusUrl: "",
                      sourceUrls: [
                        "https://police.rajasthan.gov.in/",
                        "https://police.rajasthan.gov.in/uploads/constable_syllabus.pdf",
                      ],
                    }),
                  }],
                },
              }],
            }),
            { status: 200, headers: { "Content-Type": "application/json" } }
          );
        }
        // Homepage times out
        if (s === "https://police.rajasthan.gov.in/") {
          const err = new Error("The operation was aborted");
          err.name = "AbortError";
          throw err;
        }
        // Independent official listing corroborates the second candidate.
        if (s.startsWith("https://police.rajasthan.gov.in/") && !s.endsWith(".pdf")) {
          return new Response('<a href="/uploads/constable_syllabus.pdf">Rajasthan Police Constable General Examination 2026 Syllabus</a>', {headers:{"Content-Type":"text/html"}});
        }
        // 2nd candidate .pdf succeeds
        if (s === "https://police.rajasthan.gov.in/uploads/constable_syllabus.pdf") {
          return new Response(readableFixturePdf("Rajasthan Police Constable General",2026), { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        return new Response("not found", { status: 404 });
      },
    }));

    const env = {
      DB: d1,
      OWNER_EMAILS: OWNER_EMAIL,
      GEMINI_API_KEY: "test-key",
      TELEGRAM_BOT_TOKEN: "123:TOK",
      TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
    };

    const rLookup = await app.fetch(new Request("https://example.test/api/admin/ai/exam-lookup", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mode: "search", query: "Rajasthan Police Constable General" }),
    }), env, {});
    assert.equal(rLookup.status, 200);
    const jLookup = await rLookup.json();
    assert.equal(jLookup.data.verificationStatus, "unverified");
    assert.equal(jLookup.data.verifiedByLiveFetch, false);

    // Stage with explicit homepage + 2nd candidate PDF -> stages 2nd candidate PDF
    const rStage = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        officialWebsiteUrl: "https://police.rajasthan.gov.in/",
        sourceUrls: [
          "https://police.rajasthan.gov.in/",
          "https://police.rajasthan.gov.in/uploads/constable_syllabus.pdf",
        ],
        examName: "Rajasthan Police Constable General",
      }),
    }), env, {});
    assert.equal(rStage.status, 200);
    const jStage = await rStage.json();
    assert.equal(jStage.data.staged, true, JSON.stringify(jStage.data));
    assert.equal(jStage.data.verificationStatus, "verified_official");
    assert.equal(jStage.data.officialSyllabusUrl, "https://police.rajasthan.gov.in/uploads/constable_syllabus.pdf");

    // syllabus-fetch when official URL times out -> returns honest empty outline & timeout failureReason (zero AI-memory fabrication)
    const rFetchTimeout = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-fetch", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examId: "ex_raj",
        mode: "url",
        officialUrl: "https://police.rajasthan.gov.in/",
      }),
    }), env, {});
    assert.equal(rFetchTimeout.status, 200);
    const jFetchTimeout = await rFetchTimeout.json();
    assert.equal(jFetchTimeout.data.syllabusOutline, "");
    assert.deepEqual(jFetchTimeout.data.units, []);
    assert.equal(jFetchTimeout.data.verificationStatus, "unverified");
    assert.equal(jFetchTimeout.data.failureReason, "timeout");
  } finally {
    globalThis.fetch = origFetch;
  }
});

function bytesToBase64(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    bin += String.fromCharCode(...bytes.subarray(i, Math.min(i + 0x8000, bytes.length)));
  }
  return btoa(bin);
}

function extractRefParam(urlStr) {
  return new URL(urlStr, "https://example.test").searchParams.get("k") || "";
}

test("Pack 16 R3: sequential and concurrent PDF uploads/staging/attach invoke Media Vault uploadFile strictly once (uploadCount === 1) without relying on exams.syllabus_hash", async () => {
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite, now);

  let uploadCount = 0;
  let uploadedBytes;
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (uploadedBytes && String(url).includes("/getFile")) return Response.json({ok:true,result:{file_path:"documents/dedup.pdf"}});
    if (uploadedBytes && String(url).includes("api.telegram.org/file/")) return new Response(uploadedBytes);
    const gateResp = maybeHandleGeminiGateFetch(url, init);
    if (gateResp) return gateResp;
    if (String(url).includes("api.telegram.org") && String(url).includes("/sendDocument")) {
      uploadCount++;
      const current = uploadCount;
      uploadedBytes = readableFixturePdf("Pack16 Dedup Exam", 2026, "Common syllabus for Exam 1 and Exam 2");
      await new Promise((r) => setTimeout(r, 25));
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 900 + current, document: { file_id: `TG_PACK16_${current}` } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url, init);
  };

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", {
        uid: "owner",
        email: OWNER_EMAIL,
        isAdmin: true,
        isOwner: true,
        rights: ["manage_exams", "manage_syllabus"],
      });
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({ now: () => now }));
    app.route("/api/exams", examRoutes);

    const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, TELEGRAM_BOT_TOKEN: "123:TOK", TELEGRAM_MEDIA_CHANNEL_ID: "-1001", GEMINI_API_KEY_1: "test-pack16-key" };

    // Create two exams with text syllabus so exams.syllabus_hash holds an outline TEXT hash (not PDF SHA-256)
    const createExam = async (name) => {
      const res = await app.fetch(new Request("https://example.test/api/exams", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          examName: name,
          category: "Police & Defence",
          questionCount: 150,
          timeLimitMinutes: 120,
          syllabus: "Unit 1: Reasoning\nUnit 2: Rajasthan GK",
        }),
      }), env, {});
      assert.equal(res.status, 201);
      return (await res.json()).data;
    };

    const exam1 = await createExam("Pack16 Dedup Exam 1");
    const exam2 = await createExam("Pack16 Dedup Exam 2");
    const initialTextHash = sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = ?").get(exam1.id).syllabus_hash;
    assert.ok(initialTextHash.length === 64);

    // 1. Concurrent burst: 2x POST /api/exams/:id/syllabus + 1x syllabus-stage + 1x syllabus-attach with identical PDF bytes
    const sharedPdf = readableFixturePdf("Pack16 Dedup Exam", 2026, "Common syllabus for Exam 1 and Exam 2");
    const sharedBase64 = bytesToBase64(sharedPdf);
    const sharedDigest = await crypto.subtle.digest("SHA-256", sharedPdf);
    const sharedSha = Array.from(new Uint8Array(sharedDigest)).map((b) => b.toString(16).padStart(2, "0")).join("");
    assert.notEqual(initialTextHash, sharedSha);

    const [rPost1, rPost2, rStage, rAttach] = await Promise.all([
      app.fetch(new Request(`https://example.test/api/exams/${exam1.id}/syllabus`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ base64: sharedBase64, fileName: "pack16.pdf" }),
      }), env, {}),
      app.fetch(new Request(`https://example.test/api/exams/${exam1.id}/syllabus`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ base64: sharedBase64, fileName: "pack16-dup.pdf" }),
      }), env, {}),
      app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pdfBase64: sharedBase64, examName: "Pack16 Dedup Exam" }),
      }), env, {}),
      app.fetch(new Request("https://example.test/api/admin/ai/syllabus-attach", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          examId: exam2.id,
          pdfBase64: sharedBase64,
          syllabusHash: sharedSha,
          syllabusOutline: "Unit 1: Reasoning",
          fileName: "pack16.pdf",
        }),
      }), env, {}),
    ]);

    assert.equal(rPost1.status, 200, await rPost1.clone().text());
    assert.equal(rPost2.status, 200, await rPost2.clone().text());
    assert.equal(rStage.status, 200);
    assert.equal(rAttach.status, 200, await rAttach.clone().text());
    assert.equal(uploadCount, 1);

    const ref1 = extractRefParam((await rPost1.json()).data.syllabusUrl);
    const ref2 = extractRefParam((await rPost2.json()).data.syllabusUrl);
    const refStage = extractRefParam((await rStage.json()).data.syllabusUrl);
    const refAttach = extractRefParam((await rAttach.json()).data.syllabusUrl);
    assert.ok(ref1.startsWith("tg:"));
    assert.equal(ref2, ref1);
    assert.equal(refStage, ref1);
    assert.equal(refAttach, ref1);

    // 2. Sequential re-upload of identical PDF bytes to exam1 (whose syllabus_hash is still text hash) -> still uploadCount === 1
    const rSeq = await app.fetch(new Request(`https://example.test/api/exams/${exam1.id}/syllabus`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ base64: sharedBase64, fileName: "pack16-again.pdf" }),
    }), env, {});
    assert.equal(rSeq.status, 200);
    assert.equal(uploadCount, 1);
    assert.equal(extractRefParam((await rSeq.json()).data.syllabusUrl), ref1);
  } finally {
    globalThis.fetch = origFetch;
  }
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  extractCandidatePdfUrlsFromHtml,
  fetchOfficialUrlSafe,
  inspectOfficialPdfMetadata,
  MAX_PDF_BYTES,
  resetGeminiFailoverStateForTests,
  SUBPAGE_KEYWORD_RE,
  SYLLABUS_KEYWORD_RE,
  validatePdfBytes,
} from "../src/services/adminAiCopilot.ts";
import {
  lookupOfficialDocumentByExam,
  lookupOfficialDocumentByHash,
  runSyllabusFetchPreview,
  stageOfficialSyllabusPdf,
  upsertOfficialDocument,
} from "../src/services/adminSyllabusCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const TEST_KEY = "test-pack18-gemini-key";
const SAMPLE_PDF_BYTES = new TextEncoder().encode("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n");

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

function makeApp(db, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", {
      uid: "owner-1",
      email: OWNER_EMAIL,
      isAdmin: true,
      isOwner: true,
      rights: ["manage_exams", "manage_syllabus"],
    });
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  const env = {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY_1: TEST_KEY,
    TELEGRAM_BOT_TOKEN: "123:TOK",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
  };
  return {
    env,
    req: (path, init) => app.fetch(new Request(`https://example.test${path}`, init), env, {}),
  };
}

test("R1_officialDocumentsVault_permanentReuseBeyond30DaysAndPreservesMetadata", async () => {
  const { d1, sqlite } = isolatedD1();
  const t0 = 1_700_000_000_000;
  seedOwner(sqlite, t0);

  const hash = "a".repeat(64);
  await upsertOfficialDocument(d1, {
    sha256: hash,
    storageRef: "tg:501:FILE_501",
    fileName: "Rajasthan_Police_Constable_Vigyapti_2025.pdf",
    fileSizeBytes: 6_500_000,
    boardName: "Rajasthan Police Recruitment and Promotion Board",
    examName: "Rajasthan Police Constable 2025",
    officialYear: 2025,
    sourceUrl: "https://police.rajasthan.gov.in/uploads/Rajasthan_Police_Constable_Vigyapti_2025.pdf",
    captureMethod: "webview_capture",
    verificationStatus: "verified_official",
    syllabusPageRange: "Pages 11-15",
    nowMs: t0,
  });

  // 400 days later (far beyond old 30-day VAULT_DEDUP_TTL_MS): MUST still exist and be reused permanently!
  const later = t0 + 400 * 24 * 60 * 60 * 1000;
  const byHash = await lookupOfficialDocumentByHash(d1, hash);
  assert.ok(byHash);
  assert.equal(byHash.storageRef, "tg:501:FILE_501");
  assert.equal(byHash.vaultMessageId, "501");
  assert.equal(byHash.vaultFileId, "FILE_501");
  assert.equal(byHash.verificationStatus, "verified_official");
  assert.equal(byHash.captureMethod, "webview_capture");
  assert.equal(byHash.syllabusPageRange, "Pages 11-15");

  const byExam = await lookupOfficialDocumentByExam(d1, {
    examName: "Rajasthan Police Constable",
    officialYear: 2025,
  });
  assert.ok(byExam);
  assert.equal(byExam.sha256, hash);

  // Attempting to overwrite with admin_upload must NOT downgrade verified_official
  const afterReuse = await upsertOfficialDocument(d1, {
    sha256: hash,
    storageRef: "tg:501:FILE_501",
    fileName: "manual_copy.pdf",
    fileSizeBytes: 6_500_000,
    sourceUrl: "",
    captureMethod: "admin_upload",
    verificationStatus: "admin_uploaded",
    nowMs: later,
  });
  assert.equal(afterReuse.verificationStatus, "verified_official");
  assert.equal(afterReuse.captureMethod, "webview_capture");

  // stageOfficialSyllabusPdf MUST return the stored vault PDF immediately without fetching .gov.in!
  let fetchCalls = 0;
  const staged = await stageOfficialSyllabusPdf(
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL },
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    {
      examName: "Rajasthan Police Constable",
      officialYear: 2025,
      officialSyllabusUrl: "https://police.rajasthan.gov.in/uploads/should_not_fetch.pdf",
    },
    {
      now: () => later,
      fetchImpl: async () => {
        fetchCalls++;
        return new Response("should not be called", { status: 500 });
      },
    }
  );
  assert.equal(fetchCalls, 0);
  assert.equal(staged.staged, true);
  assert.equal(staged.reusedFromVault, true);
  assert.equal(staged.verificationStatus, "verified_official");
  assert.equal(staged.syllabusPageRange, "Pages 11-15");
  assert.equal(staged.syllabusFileName, "Rajasthan_Police_Constable_Vigyapti_2025.pdf");
});

test("R2_regex15MbAndMultipartBinaryUpload_acceptsLargePdfWithoutBase64", async () => {
  // D1: Underscore & Hindi notification regex checks
  assert.equal(SYLLABUS_KEYWORD_RE.test("Constable_Syllabus.pdf"), true);
  assert.equal(SYLLABUS_KEYWORD_RE.test("police_vigyapti_2025.pdf"), true);
  assert.equal(SYLLABUS_KEYWORD_RE.test("standing_order_constable.pdf"), true);
  assert.equal(SYLLABUS_KEYWORD_RE.test("detailed_advertisement_2026.pdf"), true);
  assert.equal(SYLLABUS_KEYWORD_RE.test("pathyakram_ras.pdf"), true);
  assert.equal(SYLLABUS_KEYWORD_RE.test("विज्ञप्ति 2026 पाठ्यक्रम"), true);
  assert.equal(SUBPAGE_KEYWORD_RE.test("/raj/police/police_vigyapti_2025"), true);
  assert.equal(SUBPAGE_KEYWORD_RE.test("/downloads/standing_order_constable"), true);

  // D2: 15 MB limit + raw Uint8Array magic validation
  assert.equal(MAX_PDF_BYTES, 15 * 1024 * 1024);
  const sixMb = new Uint8Array(6 * 1024 * 1024);
  sixMb.set(SAMPLE_PDF_BYTES, 0);
  const okSixMb = await validatePdfBytes(sixMb);
  assert.equal(okSixMb.bytes.byteLength, 6 * 1024 * 1024);
  assert.equal(okSixMb.sha256.length, 64);

  const over15Mb = new Uint8Array(15 * 1024 * 1024 + 10);
  over15Mb.set(SAMPLE_PDF_BYTES, 0);
  await assert.rejects(
    () => validatePdfBytes(over15Mb),
    (err) => err.status === 413 && err.extra?.failureReason === "too_large"
  );
  await assert.rejects(
    () => validatePdfBytes(new TextEncoder().encode("<html>not a pdf</html>")),
    (err) => err.status === 400 && err.extra?.failureReason === "invalid_pdf_magic"
  );

  // D3: multipart/form-data binary upload on POST /api/admin/ai/syllabus-stage (zero base64!)
  const { d1, sqlite } = isolatedD1();
  const now = 1_772_000_000_000;
  seedOwner(sqlite, now);
  const origFetch = globalThis.fetch;
  let tgUploads = 0;
  globalThis.fetch = async (url) => {
    if (String(url).includes("api.telegram.org") && String(url).includes("/sendDocument")) {
      tgUploads++;
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 901 + tgUploads, document: { file_id: `TG_BIN_${tgUploads}` } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url);
  };
  try {
    const h = makeApp(d1, { now: () => now });
    const form = new FormData();
    form.set("file", new File([SAMPLE_PDF_BYTES], "Constable_Standing_Order_2025.pdf", { type: "application/pdf" }));
    form.set("sourceUrl", "https://police.rajasthan.gov.in/uploads/Constable_Standing_Order_2025.pdf");
    form.set("captureMethod", "webview_capture");
    form.set("boardName", "Rajasthan Police");
    form.set("examName", "Rajasthan Police Constable");
    form.set("officialYear", "2025");
    form.set("syllabusPageRange", "Pages 7-10");

    const r1 = await h.req("/api/admin/ai/syllabus-stage", { method: "POST", body: form });
    assert.equal(r1.status, 200);
    const j1 = await r1.json();
    assert.equal(j1.data.staged, true);
    assert.equal(j1.data.verificationStatus, "verified_official");
    assert.equal(j1.data.captureMethod, "webview_capture");
    assert.equal(j1.data.syllabusPageRange, "Pages 7-10");
    assert.equal(j1.data.syllabusFileName, "Constable_Standing_Order_2025.pdf");
    assert.equal(tgUploads, 1);

    // Manual admin upload (even with a pasted .gov.in URL) MUST be marked admin_uploaded, NOT verified_official
    const manualPdf = new TextEncoder().encode("%PDF-1.4\n% manual copy\n%%EOF\n");
    const manualForm = new FormData();
    manualForm.set("file", new File([manualPdf], "my_manual_syllabus.pdf", { type: "application/pdf" }));
    manualForm.set("sourceUrl", "https://police.rajasthan.gov.in/uploads/manual.pdf");
    manualForm.set("captureMethod", "admin_upload");
    const r2 = await h.req("/api/admin/ai/syllabus-stage", { method: "POST", body: manualForm });
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.equal(j2.data.staged, true);
    assert.equal(j2.data.verificationStatus, "admin_uploaded");
    assert.equal(j2.data.captureMethod, "admin_upload");
    assert.equal(tgUploads, 2);

    // Raw application/pdf upload with metadata headers works too
    const r3 = await h.req("/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: {
        "Content-Type": "application/pdf",
        "x-file-name": "raw_upload_2026.pdf",
        "x-source-url": "https://rpsc.rajasthan.gov.in/raw_upload_2026.pdf",
        "x-capture-method": "webview_capture",
        "x-exam-name": "RPSC RAS",
        "x-syllabus-page-range": "Pages 2-4",
      },
      body: new TextEncoder().encode("%PDF-1.4\n% raw\n%%EOF\n"),
    });
    assert.equal(r3.status, 200);
    const j3 = await r3.json();
    assert.equal(j3.data.staged, true);
    assert.equal(j3.data.verificationStatus, "verified_official");
    assert.equal(j3.data.syllabusPageRange, "Pages 2-4");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("R3_honestErrorsAndZeroAiMemoryFallback_404And403NeverVerifiedAndNeverFabricated", async () => {
  // Exact failureReason mapping (404 != timeout, 403 -> http_403_waf, 503 -> http_5xx, SSL -> ssl_error)
  await assert.rejects(
    () => fetchOfficialUrlSafe("https://police.rajasthan.gov.in/missing.pdf", async () => new Response("Not Found", { status: 404 })),
    (err) => err.extra?.failureReason === "http_404" && err.code === "OFFICIAL_HTTP_404"
  );
  await assert.rejects(
    () => fetchOfficialUrlSafe("https://police.rajasthan.gov.in/blocked.pdf", async () => new Response("Forbidden", { status: 403 })),
    (err) => err.extra?.failureReason === "http_403_waf" && err.code === "OFFICIAL_HTTP_403"
  );
  await assert.rejects(
    () => fetchOfficialUrlSafe("https://police.rajasthan.gov.in/down.pdf", async () => new Response("Error", { status: 503 })),
    (err) => err.extra?.failureReason === "http_5xx" && err.code === "OFFICIAL_HTTP_5XX"
  );
  await assert.rejects(
    () => fetchOfficialUrlSafe("https://police.rajasthan.gov.in/ssl.pdf", async () => {
      throw new Error("TLS certificate verification failed");
    }),
    (err) => err.extra?.failureReason === "ssl_error" && err.code === "OFFICIAL_SSL_ERROR"
  );
  await assert.rejects(
    () => fetchOfficialUrlSafe("https://police.rajasthan.gov.in/fake.pdf", async () => new Response("<html>fake</html>", {
      status: 200,
      headers: { "Content-Type": "application/pdf" },
    })),
    (err) => err.extra?.failureReason === "invalid_pdf_magic"
  );

  // stageOfficialSyllabusPdf returns exact failureReason (never verified_official!) on 404
  const { d1, sqlite } = isolatedD1();
  const now = 1_772_100_000_000;
  seedOwner(sqlite, now);
  sqlite.prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, ?, ?, ?)")
    .run("ex_raj_18", "Rajasthan Police Constable", "Police & Defence", 120, 150);

  const stage404 = await stageOfficialSyllabusPdf(
    { DB: d1 },
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    { officialSyllabusUrl: "https://police.rajasthan.gov.in/404.pdf", examName: "Rajasthan Police Constable" },
    { now: () => now, fetchImpl: async () => new Response("Not Found", { status: 404 }) }
  );
  assert.equal(stage404.staged, false);
  assert.equal(stage404.failureReason, "http_404");

  // runSyllabusFetchPreview on 404/403 returns EMPTY outline (zero AI-memory fabrication) & never calls Gemini!
  let geminiCalls = 0;
  const fetchRes = await runSyllabusFetchPreview(
    d1,
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY_1: TEST_KEY },
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    { examId: "ex_raj_18", mode: "url", officialUrl: "https://police.rajasthan.gov.in/404.pdf" },
    {
      now: () => now,
      fetchImpl: async (url) => {
        if (String(url).includes("generativelanguage.googleapis.com")) {
          geminiCalls++;
          return new Response("should never call Gemini", { status: 500 });
        }
        return new Response("Not found", { status: 404 });
      },
    }
  );
  assert.equal(geminiCalls, 0);
  assert.equal(fetchRes.verificationStatus, "unverified");
  assert.equal(fetchRes.failureReason, "http_404");
  assert.equal(fetchRes.syllabusOutline, "");
  assert.deepEqual(fetchRes.units, []);

  // Candidate PDF ranking puts exam + syllabus/vigyapti match first (never blindly first link)
  const html = `
    <html><body>
      <a href="/uploads/notice_2025.pdf">Notice</a>
      <a href="/uploads/constable_vigyapti_syllabus_2025.pdf">Rajasthan Police Constable Detailed Syllabus</a>
      <a href="/uploads/tender_cars.pdf">Tender</a>
    </body></html>
  `;
  const ranked = extractCandidatePdfUrlsFromHtml(html, "https://police.rajasthan.gov.in/raj/police", ["Rajasthan Police Constable"]);
  assert.equal(ranked[0], "https://police.rajasthan.gov.in/uploads/constable_vigyapti_syllabus_2025.pdf");
});

test("R4_pdfMetadataExtractor_extractsStructuredFieldsStrictlyFromAttachedPdf", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_772_200_000_000;
  seedOwner(sqlite, now);

  let sawInlinePdf = false;
  let sawSearchTool = false;
  const mockFetch = async (_url, init) => {
    const body = JSON.parse(String(init?.body || "{}"));
    if (Array.isArray(body.tools) && body.tools.length > 0) sawSearchTool = true;
    const parts = body?.contents?.[0]?.parts || [];
    if (parts.some((p) => p?.inline_data?.mime_type === "application/pdf")) sawInlinePdf = true;
    return new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    boardName: "Rajasthan Police Recruitment and Promotion Board",
                    examName: "Constable General Recruitment 2025",
                    officialYear: 2025,
                    syllabusPageRange: "Pages 10-14",
                    syllabusOutline: "Part A: Reasoning & Computer (60 Qs)\nPart B: General Knowledge (45 Qs)",
                    isNotificationPdf: true,
                    scannedOrGarbled: false,
                  }),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  const direct = await inspectOfficialPdfMetadata(
    d1,
    { DB: d1, OWNER_EMAILS: OWNER_EMAIL, GEMINI_API_KEY_1: TEST_KEY },
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    { bytes: SAMPLE_PDF_BYTES, fileName: "Constable_Vigyapti_2025.pdf" },
    { now: () => now, fetchImpl: mockFetch }
  );
  assert.equal(sawInlinePdf, true);
  assert.equal(sawSearchTool, false);
  assert.equal(direct.boardName, "Rajasthan Police Recruitment and Promotion Board");
  assert.equal(direct.examName, "Constable General Recruitment 2025");
  assert.equal(direct.officialYear, 2025);
  assert.equal(direct.syllabusPageRange, "Pages 10-14");
  assert.equal(direct.isNotificationPdf, true);
  assert.equal(direct.sha256.length, 64);

  // HTTP multipart route check
  const h = makeApp(d1, { now: () => now, fetchImpl: mockFetch });
  const form = new FormData();
  form.set("file", new File([SAMPLE_PDF_BYTES], "Constable_Vigyapti_2025.pdf", { type: "application/pdf" }));
  const res = await h.req("/api/admin/ai/pdf-metadata", { method: "POST", body: form });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.success, true);
  assert.equal(json.data.syllabusPageRange, "Pages 10-14");
  assert.equal(json.data.isNotificationPdf, true);
});

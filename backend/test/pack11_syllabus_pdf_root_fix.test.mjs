import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes, isValidStoredSyllabusRef, mapExamRow } from "../src/routes/exams.ts";
import { extractCandidatePdfUrlsFromHtml } from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { readableFixturePdf } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";
const SAMPLE_PDF_BYTES = readableFixturePdf("RPSC EO/RO Grade II", 2026);

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

test("Pack 11 Bug #1: isValidStoredSyllabusRef rejects HTML webpage URLs and accepts vault refs", () => {
  assert.equal(isValidStoredSyllabusRef("https://rpsc.rajasthan.gov.in/syllabus"), false);
  assert.equal(isValidStoredSyllabusRef("https://rpsc.rajasthan.gov.in/Static/Syllabus/EO_RO.pdf"), false);
  assert.equal(isValidStoredSyllabusRef(""), false);
  assert.equal(isValidStoredSyllabusRef("tg:101:BQAC_valid"), true);
  assert.equal(isValidStoredSyllabusRef("syllabi/abc.pdf"), true);
  assert.equal(isValidStoredSyllabusRef("/api/exams/ex1/syllabus?k=tg%3A101%3ABQAC_valid&v=123"), true);
  assert.equal(isValidStoredSyllabusRef("/api/admin/ai/syllabus-stage/preview?k=tg%3A101%3ABQAC_valid&name=s.pdf"), true);
});

test("Pack 11 Bug #1: extractCandidatePdfUrlsFromHtml ranks syllabus PDFs and enforces SSRF allowlist", () => {
  const html = `
    <html><body>
      <a href="/Static/Notice/tender_2026.pdf">Download Tender PDF</a>
      <a href="https://evil.example.org/syllabus.pdf">EO RO Syllabus PDF</a>
      <a href="javascript:void(0)">JS Link</a>
      <a href="/Static/Logo.png">Logo</a>
      <a href="/Static/Syllabus/EO_RO_Grade_II_Syllabus.pdf?v=2&amp;dl=1">EO/RO Grade-II Detailed Syllabus PDF</a>
      <a href="https://rssb.rajasthan.gov.in/uploads/general_syllabus.pdf">General Syllabus</a>
    </body></html>
  `;
  const ranked = extractCandidatePdfUrlsFromHtml(
    html,
    "https://rpsc.rajasthan.gov.in/syllabus",
    ["eo_ro_grade_ii_syllabus.pdf"]
  );
  assert.ok(ranked.length >= 2);
  assert.equal(ranked[0], "https://rpsc.rajasthan.gov.in/Static/Syllabus/EO_RO_Grade_II_Syllabus.pdf?v=2&dl=1");
  assert.equal(ranked.some((u) => u.includes("evil.example.org")), false);
  assert.equal(ranked.some((u) => u.startsWith("javascript:")), false);
});

test("Pack 11 Bug #1: stageOfficialSyllabusPdf discovers real PDF from official HTML page & rejects non-PDF", async () => {
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite, now);
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("api.telegram.org")) {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 501, document: { file_id: "TG_PACK11_PDF" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url, init);
  };

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", { uid: "owner", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] });
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({

      fetchImpl: async (url) => {
        const s = String(url);
        if (s === "https://rpsc.rajasthan.gov.in/syllabus-page") {
          return new Response(
            `<html><body><a href="/Static/Syllabus/eoro_2026.pdf">RPSC EO/RO Grade II Examination 2026 Syllabus</a></body></html>`,
            { status: 200, headers: { "Content-Type": "text/html" } }
          );
        }
        if (s === "https://rpsc.rajasthan.gov.in/Static/Syllabus/eoro_2026.pdf") {
          return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        if (s === "https://rpsc.rajasthan.gov.in/html-only") {
          return new Response(
            `<html><body><a href="https://evil.example.com/fake.pdf">External PDF</a></body></html>`,
            { status: 200, headers: { "Content-Type": "text/html" } }
          );
        }
        return new Response("not found", { status: 404 });
      },
    }));

    const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL, TELEGRAM_BOT_TOKEN: "123:TOK", TELEGRAM_MEDIA_CHANNEL_ID: "-1001" };

    // Discovers real .pdf inside HTML page on allowlisted host
    const rOk = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/syllabus-page",
        fileName: "eoro_syllabus.pdf",
        examName: "RPSC EO/RO Grade II", boardName: "RPSC", officialYear: 2026,
      }),
    }), env, {});
    assert.equal(rOk.status, 200);
    const jOk = await rOk.json();
    assert.equal(jOk.data.staged, true, JSON.stringify(jOk.data));
    assert.ok(jOk.data.syllabusUrl.startsWith("/api/admin/ai/syllabus-stage/preview?k=tg%3A"));
    assert.equal(jOk.data.officialSyllabusUrl, "https://rpsc.rajasthan.gov.in/Static/Syllabus/eoro_2026.pdf");

    // External-only link inside HTML -> staged: false
    const rNone = await app.fetch(new Request("https://example.test/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/html-only" }),
    }), env, {});
    assert.equal(rNone.status, 200);
    assert.equal((await rNone.json()).data.staged, false);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Pack 11 Bug #1: POST/PUT /api/exams never store HTML URL in syllabus_url & mapExamRow hides legacy HTML URLs", async () => {
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite, now);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "owner", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams", "manage_syllabus"] });
    await next();
  });
  app.route("/api/exams", examRoutes);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };

  // POST with HTML webpage URL in syllabusUrl -> syllabus_url stays empty, webpage routed to official_syllabus_url
  const rCreate = await app.fetch(new Request("https://example.test/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "RPSC EO/RO Grade-II",
      category: "Rajasthan Govt",
      questionCount: 120,
      timeLimitMinutes: 120,
      syllabusUrl: "https://rpsc.rajasthan.gov.in/syllabus",
    }),
  }), env, {});
  assert.equal(rCreate.status, 201);
  const created = (await rCreate.json()).data;
  const rowAfterCreate = sqlite.prepare("SELECT syllabus_url, official_syllabus_url FROM exams WHERE id = ?").get(created.id);
  assert.equal(rowAfterCreate.syllabus_url || "", "");
  assert.equal(rowAfterCreate.official_syllabus_url, "https://rpsc.rajasthan.gov.in/syllabus");

  // Seed a real vault PDF ref, then attempt PUT with an HTML URL -> must NOT overwrite vault ref
  const validVaultUrl = `/api/exams/${created.id}/syllabus?k=tg%3A99%3ABQAC_real&v=1700000000000`;
  sqlite.prepare("UPDATE exams SET syllabus_url = ?, syllabus_file_name = 'real.pdf' WHERE id = ?").run(validVaultUrl, created.id);

  const rUpdate = await app.fetch(new Request(`https://example.test/api/exams/${created.id}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "RPSC EO/RO Grade-II Updated", syllabusUrl: "https://rpsc.rajasthan.gov.in/another-page.html" }),
  }), env, {});
  assert.equal(rUpdate.status, 200);
  const rowAfterUpdate = sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = ?").get(created.id);
  assert.equal(rowAfterUpdate.syllabus_url, validVaultUrl);

  // mapExamRow suppresses legacy corrupted HTML URLs in syllabus_url
  const mappedCorrupt = mapExamRow({
    id: "corrupt",
    exam_name: "Legacy Corrupt",
    category: "General",
    time_limit_minutes: 60,
    question_count: 100,
    auto_generation_enabled: 0,
    auto_gen_time: "09:00",
    timezone: "Asia/Kolkata",
    test_number: 1,
    syllabus: "",
    syllabus_url: "https://rpsc.rajasthan.gov.in/webpage",
    syllabus_file_name: "webpage.html",
    negative_marking_text: "0",
    negative_marking_value: 0,
    generation_prompt: "",
  });
  assert.equal(mappedCorrupt.syllabusUrl, "");
  assert.equal(mappedCorrupt.syllabusFileName, "");
});

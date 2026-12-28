import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  applyAdminCorrectionsToEvidence,
  extractOrReuseOfficialExamEvidence,
  recordAdminFieldCorrection,
} from "../src/services/officialExamEvidence.ts";
import { runDailySyllabusFreshnessCheck } from "../src/services/syllabusFreshnessMonitor.ts";
import { getOrBuildExamGenerationBlueprint, loadVerifiedBlueprintPyqContext } from "../src/services/examGenerationBlueprint.ts";
import { pickMoreSpecificFailureReason } from "../src/services/adminAiCopilot.ts";
import { discoverSyllabusFromBoardAdapter } from "../src/services/officialBoardAdapters.ts";
import { canonicalBoard, evaluateOfficialDocGate } from "../src/services/officialDocGate.ts";
import { Hono } from "hono";
import { examRoutes } from "../src/routes/exams.ts";
import { searchOfficialExamCatalogLocal, resolveAuthoritySeedUrls } from "../src/services/officialExamCatalog.ts";
import { linkOfficialDocumentToTargets, stageOfficialSyllabusPdf, upsertOfficialDocument } from "../src/services/adminSyllabusCopilot.ts";
import {
  importPreviousPaperRecord,
  reviewPreviousPaperRecord,
  upsertPreviousPaperQuestionEvidence,
} from "../src/services/previousPaperEvidence.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function makeDigitalPdf(label) {
  const safe = String(label || "Written exam 75 questions 150 marks 90 minutes Negative marking 1/4")
    .replace(/[()]/g, " ")
    .padEnd(280, " ");
  const raw = `%PDF-1.4\n1 0 obj<< /Type /Catalog /Pages 2 0 R >>endobj\n2 0 obj<< /Type /Pages /Kids [3 0 R] /Count 1 >>endobj\n3 0 obj<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>endobj\n4 0 obj<< /Length ${safe.length + 12} >>stream\nBT (${safe}) Tj ET\nendstream\nendobj\n%%EOF\n`;
  return new TextEncoder().encode(raw);
}

function makePortableScannedPdf() {
  const raw = `%PDF-1.4\n1 0 obj<< /Type /Catalog /Pages 2 0 R >>endobj\n2 0 obj<< /Type /Pages /Kids [3 0 R] /Count 1 >>endobj\n3 0 obj<< /Type /Page /Parent 2 0 R /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>endobj\n4 0 obj<< /Type /XObject /Subtype /Image /Width 120 /Height 120 /Length 8 >>stream\nJPEGDATA\nendstream\nendobj\n5 0 obj<< /Length 20 >>stream\nq 120 0 0 120 0 0 cm /Im0 Do Q\nendstream\nendobj\n%%EOF\n`;
  return new TextEncoder().encode(raw);
}

test("R11: admin correction on source A (sha_A) NEVER alters unrelated source B (sha_B) or sibling scope", async () => {
  const { d1 } = isolatedD1();
  const pdfA = makeDigitalPdf("Source A Written exam 150 questions 150 marks 120 minutes");
  const pdfB = makeDigitalPdf("Source B Written exam 75 questions 150 marks 90 minutes");

  const evA = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {},
    pdfBytes: pdfA,
    scopeKey: "paper-1",
    pageRange: "1",
    nowMs: 1_700_000_000_000,
  });
  const evB = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {},
    pdfBytes: pdfB,
    scopeKey: "paper-1",
    pageRange: "1",
    nowMs: 1_700_000_000_000,
  });
  const evASibling = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {},
    pdfBytes: pdfA,
    scopeKey: "paper-2",
    pageRange: "2",
    nowMs: 1_700_000_000_000,
  });
  assert.notEqual(evA.pdfSha256, evB.pdfSha256);

  await recordAdminFieldCorrection({
    db: d1,
    examId: "exam_1",
    fieldKey: "questionCount",
    correctedValue: 151,
    priorExtractedValue: evA.fields.questionCount.value,
    sourceSha256: evA.pdfSha256,
    scopeKey: "paper-1",
    pageRange: "1",
    sourcePage: 1,
    reason: "Corrigendum page 1",
    correctedBy: "owner@eve.app",
    nowMs: 1_700_000_010_000,
  });

  const mergedA = await applyAdminCorrectionsToEvidence(d1, "exam_1", evA);
  const mergedB = await applyAdminCorrectionsToEvidence(d1, "exam_1", evB);
  const mergedSibling = await applyAdminCorrectionsToEvidence(d1, "exam_1", evASibling);

  assert.equal(mergedA.fields.questionCount.value, 151);
  assert.equal(mergedA.fields.questionCount.source, "admin_correction");
  assert.notEqual(mergedB.fields.questionCount.value, 151, "Correction on source A MUST NOT alter source B!");
  assert.notEqual(mergedSibling.fields.questionCount.value, 151, "Correction on paper-1 MUST NOT bleed onto paper-2!");
});

test("R12/R17: malformed page range never expands; incomplete scanned doc retries when vision enabled; warm hit calls 0 times", async () => {
  const { d1 } = isolatedD1();
  const scanned = makePortableScannedPdf();

  // Malformed page range MUST NOT expand to all pages
  const badRange = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {},
    pdfBytes: scanned,
    scopeKey: "portable-scan",
    pageRange: "invalid-range-xyz",
    nowMs: 1_700_000_000_000,
  });
  assert.equal(badRange.reviewRequired, true);
  assert.match(badRange.warnings.join(" "), /Invalid page range/i);

  // 1st run with vision disabled -> cached as unreadable (0 provider calls)
  let calls = 0;
  const offRun = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {},
    pdfBytes: scanned,
    scopeKey: "retry-scope",
    pageRange: "1",
    visionProvider: async () => {
      calls += 1;
      return { questionCount: 100, writtenMarks: 100, sourcePages: [1] };
    },
    nowMs: 1_700_000_000_000,
  });
  assert.equal(calls, 0);
  assert.equal(offRun.accuracyStatus, "unreadable");

  // 2nd run with vision enabled -> retries incomplete cached entry ONCE!
  const envPaid = {
    GEMINI_PAID_EVIDENCE_ENABLED: "true",
    GEMINI_EVIDENCE_DAILY_SPEND_CAP_USD: "1.00",
    GEMINI_EVIDENCE_MAX_TOKENS: "2048",
  };
  const onRun = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: envPaid,
    pdfBytes: scanned,
    scopeKey: "retry-scope",
    pageRange: "1",
    visionProvider: async () => {
      calls += 1;
      return { questionCount: 100, writtenMarks: 100, sourcePages: [1], estimatedTokens: 800 };
    },
    nowMs: 1_700_000_005_000,
  });
  assert.equal(calls, 1);
  assert.equal(onRun.fields.questionCount.value, 100);
  assert.equal(onRun.accuracyStatus, "verified_consistent");

  // 3rd run completed warm hit -> ZERO provider calls!
  const warmRun = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: envPaid,
    pdfBytes: scanned,
    scopeKey: "retry-scope",
    pageRange: "1",
    visionProvider: async () => {
      calls += 1;
      throw new Error("Completed warm hit must NEVER call provider again");
    },
    nowMs: 1_700_000_010_000,
  });
  assert.equal(calls, 1);
  assert.equal(warmRun.cacheHit, true);
});

test("R13: spend accounting failure FAILS CLOSED (never treats DB error as zero spend)", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.exec("DROP TABLE official_evidence_spend_ledger");
  const scanned = makePortableScannedPdf();
  let calls = 0;
  const res = await extractOrReuseOfficialExamEvidence({
    db: d1,
    env: {
      GEMINI_PAID_EVIDENCE_ENABLED: "true",
      GEMINI_EVIDENCE_DAILY_SPEND_CAP_USD: "10.00",
      GEMINI_EVIDENCE_MAX_TOKENS: "2048",
    },
    pdfBytes: scanned,
    scopeKey: "fail-closed-ledger",
    pageRange: "1",
    visionProvider: async () => {
      calls += 1;
      return { questionCount: 100, writtenMarks: 100 };
    },
    nowMs: 1_700_000_000_000,
  });
  assert.equal(calls, 0, "Missing/broken spend ledger must fail closed with ZERO paid provider calls!");
  assert.match(res.warnings.join(" "), /accounting unavailable|failing closed/i);
});

test("R14: freshness monitor with 1-PDF budget processes A on run 1 and B on run 2 (zero starvation)", async () => {
  const { d1 } = isolatedD1();
  const baseNow = 1_700_000_000_000;
  const urlA = "https://rpsc.rajasthan.gov.in/uploads/syllabus_a.pdf";
  const urlB = "https://rpsc.rajasthan.gov.in/uploads/syllabus_b.pdf";
  const pdfA = makeDigitalPdf("Syllabus A Unique Document Content");
  const pdfB = makeDigitalPdf("Syllabus B Unique Document Content");
  const stored = new Map();
  const mockEnv = {
    DB: d1,
    EMOJI_BUCKET: {
      async put(k, v) { stored.set(k, v); },
      async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k) } : null; },
    },
  };
  const mockFetch = async (url) => {
    const u = String(url);
    if (u === "https://rpsc.rajasthan.gov.in/syllabus" || u.includes("/Static/Syllabus")) {
      return new Response(
        `<html><body><a href="${urlA}">Syllabus A</a><a href="${urlB}">Syllabus B</a></body></html>`,
        { status: 200, headers: { "content-type": "text/html" } }
      );
    }
    if (u === urlA) return new Response(pdfA, { status: 200, headers: { "content-type": "application/pdf" } });
    if (u === urlB) return new Response(pdfB, { status: 200, headers: { "content-type": "application/pdf" } });
    return new Response("nf", { status: 404 });
  };
  const mockClassifier = async () => ({
    classification: {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC Syllabus",
      board: "RPSC",
      department: "",
      post: "",
      level: "",
      subject: "",
      paper: "1",
      advt_no: "",
      issue_date: "2026-01-01",
      cycle_year: 2026,
      syllabus_pages: [1, 2],
      topic_samples: [
        { page: 1, text: "Polity and Constitution" },
        { page: 1, text: "Modern Indian History" },
        { page: 2, text: "Economy and Geography" },
      ],
    },
    modelUsed: "mock",
  });

  // Run 1 with budget = 1 -> processes A only; B must NOT be starved as 'seen'!
  await runDailySyllabusFreshnessCheck(mockEnv, baseNow, {
    boardId: "rpsc",
    maxNewPdfsPerRun: 1,
    fetchImpl: mockFetch,
    classifier: mockClassifier,
  });
  const snapAfter1 = await d1.prepare("SELECT source_url FROM syllabus_url_snapshots").all();
  assert.equal(snapAfter1.results.length, 1);

  // Run 2 with budget = 1 -> MUST pick up the unprocessed URL (B)!
  await runDailySyllabusFreshnessCheck(mockEnv, baseNow + 3600_000, {
    boardId: "rpsc",
    maxNewPdfsPerRun: 1,
    fetchImpl: mockFetch,
    classifier: mockClassifier,
  });
  const snapAfter2 = await d1.prepare("SELECT source_url FROM syllabus_url_snapshots ORDER BY source_url").all();
  assert.equal(snapAfter2.results.length, 2, "Second run must process the remaining URL B instead of starving it!");
  assert.deepEqual(snapAfter2.results.map((r) => r.source_url), [urlA, urlB]);
});

test("R16: verified PYQ context distinguishes official vs admin-labelled and ignores generated mocks", async () => {
  const { d1 } = isolatedD1();
  const exam = { id: "ex_pyq", exam_name: "Demo Exam", question_count: 100, time_limit_minutes: 90, negative_marking_text: "1/3" };
  const p = await importPreviousPaperRecord({
    db: d1,
    examId: "ex_pyq",
    title: "2024 Admin PYQ",
    originType: "admin_labelled_pyq",
    examYear: 2024,
    questionCount: 100,
    timeLimitMinutes: 90,
    createdBy: "admin@eve.app",
  });
  await reviewPreviousPaperRecord({ db: d1, paperId: p.id, decision: "approved", reviewedBy: "owner@eve.app" });
  await upsertPreviousPaperQuestionEvidence({
    db: d1, paperId: p.id, questionNumber: 1, topic: "Polity", sourcePage: 3, verifiedBy: "owner@eve.app",
  });
  const ctx = await loadVerifiedBlueprintPyqContext(d1, exam);
  assert.equal(ctx.samplePaperCount, 1);
  assert.equal(ctx.adminLabelledPyqCount, 1);
  assert.equal(ctx.officialOriginalCount, 0);
  assert.equal(ctx.isOfficialWeightage, false);
  assert.equal(ctx.latestRulesOverrideHistorical, true);
});

test("EVE-P3-4A R3/R5: rejected press-note URL never masks recoverable portal failures (403/timeout/404) or triggers generic re-fetch", async () => {
  // Precedence invariants: genuine PDF doc_gate_rejected stays above portal errors
  // so provider outages / real gate rejects are never masked by an unrelated 404!
  assert.equal(pickMoreSpecificFailureReason("doc_gate_rejected", "http_403_waf"), "doc_gate_rejected");
  assert.equal(pickMoreSpecificFailureReason("doc_gate_rejected", "http_404"), "doc_gate_rejected");
  assert.equal(pickMoreSpecificFailureReason("http_403_waf", "doc_gate_rejected"), "doc_gate_rejected");
  assert.equal(pickMoreSpecificFailureReason("doc_gate_rejected", "needs_subject"), "needs_subject");
  assert.equal(pickMoreSpecificFailureReason("non_pdf_html", "http_403_waf"), "http_403_waf");
  assert.equal(pickMoreSpecificFailureReason("network_error", "timeout"), "timeout");

  // generic_official MUST NOT fetch denied press-note/result URLs
  const fetchedUrls = [];
  const denyOnlyRes = await discoverSyllabusFromBoardAdapter({
    env: { DB: isolatedD1().d1 },
    targetExam: { examName: "TNPSC Group 2", boardName: "TNPSC" },
    explicitUrls: [
      "https://tnpsc.gov.in/Static/PressNotes/notice_2026.pdf",
      "https://tnpsc.gov.in/Static/Result/group2_2026.pdf",
    ],
    fetchImpl: async (url) => {
      fetchedUrls.push(String(url));
      return new Response("should never fetch", { status: 500 });
    },
  });
  assert.equal(fetchedUrls.length, 0, `Denied press-note/result URLs must NEVER be fetched (got ${JSON.stringify(fetchedUrls)})`);
  assert.equal(denyOnlyRes.found, false);

  // Mixed-link stageOfficialSyllabusPdf: press-note first, valid listing returns 403 WAF -> must return http_403_waf!
  const { d1 } = isolatedD1();
  const stored = new Map();
  const mockEnv = {
    DB: d1,
    EMOJI_BUCKET: {
      async put(k, v) { stored.set(k, v); },
      async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k) } : null; },
    },
  };
  const wafRes = await stageOfficialSyllabusPdf(
    mockEnv,
    { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true },
    {
      examName: "TNPSC Group 2",
      boardName: "TNPSC",
      sourceUrls: [
        "https://tnpsc.gov.in/Static/PressNotes/notice_2026.pdf",
        "https://tnpsc.gov.in/syllabus/group2_2026.pdf",
      ],
    },
    {
      fetchImpl: async (url) => {
        const u = String(url);
        if (u.includes("PressNotes")) {
          throw new Error("PressNote URL must not be fetched!");
        }
        return new Response("Forbidden", { status: 403 });
      },
    }
  );
  assert.equal(wafRes.staged, false);
  assert.equal(wafRes.failureReason, "http_403_waf", "Recoverable 403 WAF must surface instead of press-note doc_gate_rejected!");

  // Mixed-link: press-note first, valid non-adapter TNPSC PDF succeeds & stages cleanly!
  const validPdf = makeDigitalPdf("TNPSC Group 2 Official Syllabus General Studies");
  const okRes = await stageOfficialSyllabusPdf(
    mockEnv,
    { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true },
    {
      examName: "TNPSC Group 2",
      boardName: "TNPSC",
      officialYear: 2026,
      sourceUrls: [
        "https://tnpsc.gov.in/Static/PressNotes/notice_2026.pdf",
        "https://tnpsc.gov.in/syllabus/group2_2026.pdf",
      ],
    },
    {
      fetchImpl: async (url) => {
        const u = String(url);
        if (u.includes("PressNotes")) {
          throw new Error("PressNote URL must not be fetched!");
        }
        return new Response(validPdf, { status: 200, headers: { "content-type": "application/pdf" } });
      },
      classifyOfficialPdf: async () => ({
        classification: {
          doc_type: "syllabus",
          is_original_govt_document: true,
          has_third_party_branding: false,
          page1_heading: "TNPSC Group 2 Syllabus 2026",
          board: "TNPSC",
          department: "",
          post: "Group 2",
          level: "Graduation",
          subject: "",
          paper: "",
          advt_no: "01/2026",
          issue_date: "2026-01-10",
          cycle_year: 2026,
          syllabus_pages: [1, 1],
          topic_samples: [
            { page: 1, text: "General Studies" },
            { page: 1, text: "Aptitude and Mental Ability" },
            { page: 1, text: "History of India" },
          ],
        },
        modelUsed: "mock-gate",
      }),
    }
  );
  assert.equal(okRes.staged, true, `Expected valid TNPSC PDF to stage (got failureReason=${okRes.failureReason}, reason=${okRes.reason})`);
  assert.equal(okRes.verificationStatus, "verified_official");
  assert.ok(okRes.sha256 && okRes.sha256.length === 64);

  // R1 end-to-end: fresh DB discovers TNPSC Group 2 -> real catalog row exists -> subsequent search finds it!
  const catSearch = await searchOfficialExamCatalogLocal(d1, "TNPSC Group 2", 10);
  assert.ok(
    catSearch.matches.some((m) => m.id.startsWith("cat_vdoc_") && m.sourceCategory === "vault_verified"),
    `Expected verified Vault catalog row after stageOfficialSyllabusPdf (got ${JSON.stringify(catSearch.matches)})`
  );
});

test("EVE-P3-4A R4/R5: create, admin read-after-write vs stale replica, replace A->B (omitted & conflicting URL), outline-only hash preserve, clear, and 409 stale guard", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", now);
  const shaA = "1".repeat(64);
  const shaB = "2".repeat(64);
  const refA = "tg:msg1:fileA";
  const refB = "tg:msg2:fileB";
  const urlA = "https://tnpsc.gov.in/syllabus/g2_2025.pdf";
  const urlB = "https://tnpsc.gov.in/syllabus/g2_2026.pdf";

  // Seed two distinct verified official Vault docs A and B with identical filename!
  const docA = await upsertOfficialDocument(d1, {
    sha256: shaA,
    boardName: "TNPSC",
    examName: "TNPSC Group 2",
    officialYear: 2025,
    sourceUrl: urlA,
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "1-2",
    fileName: "syllabus.pdf",
    fileSizeBytes: 1200,
    storageRef: refA,
    docType: "syllabus",
    verifyJson: JSON.stringify({ doc_type: "syllabus", board: "TNPSC" }),
    verifierVersion: "v2",
    approvedAt: now,
    nowMs: now,
  });
  const docB = await upsertOfficialDocument(d1, {
    sha256: shaB,
    boardName: "TNPSC",
    examName: "TNPSC Group 2",
    officialYear: 2026,
    sourceUrl: urlB,
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "1-3",
    fileName: "syllabus.pdf",
    fileSizeBytes: 2400,
    storageRef: refB,
    docType: "syllabus",
    verifyJson: JSON.stringify({ doc_type: "syllabus", board: "TNPSC" }),
    verifierVersion: "v2",
    approvedAt: now + 10,
    nowMs: now + 10,
  });
  assert.ok(docA && docB);

  // Wrap D1 with a stale replica simulator for withSession("first-unconstrained")
  const staleDb = {
    prepare() {
      return {
        bind() { return this; },
        async first() { return null; },
        async all() { return { results: [] }; },
      };
    },
    async batch() { return []; },
  };
  const wrappedDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    withSession(mode) {
      if (mode === "first-unconstrained") return staleDb;
      return d1;
    },
  });
  const env = { DB: wrappedDb, OWNER_EMAILS: "owner@eve.app" };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true, isOwner: true, rights: ["manage_exams"] });
    await next();
  });
  app.route("/api/exams", examRoutes);

  // 1) POST with explicit conflicting URL -> 400 OFFICIAL_SOURCE_MISMATCH
  const badCreate = await app.request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "TNPSC Group 2 Conflict",
      category: "State PSC",
      timeLimitMinutes: 180,
      questionCount: 200,
      syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(refA)}`,
      officialSyllabusUrl: "https://tnpsc.gov.in/syllabus/WRONG_FILE.pdf",
      boardName: "TNPSC",
    }),
  }, env);
  assert.equal(badCreate.status, 400);
  const badCreateJson = await badCreate.json();
  assert.equal(badCreateJson.code, "OFFICIAL_SOURCE_MISMATCH");

  // 2) POST valid exam with doc A
  const createRes = await app.request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "TNPSC Group 2 Live",
      category: "State PSC",
      timeLimitMinutes: 180,
      questionCount: 200,
      syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(refA)}`,
      officialSyllabusUrl: urlA,
      boardName: "TNPSC",
      officialYear: 2025,
    }),
  }, env);
  assert.equal(createRes.status, 201);
  const created = await createRes.json();
  const examId = created.data.id;
  const sylUrlA = created.data.syllabusUrl;
  assert.equal(created.data.officialSyllabusUrl, urlA);
  assert.equal(created.data.syllabusHash, shaA);

  // 3) Admin GET /api/exams list AND GET /api/exams/:id MUST read primary DB (ignore stale first-unconstrained replica!)
  const listResA = await app.request("/api/exams", { method: "GET" }, env);
  assert.equal(listResA.status, 200);
  const listJsonA = await listResA.json();
  const listHitA = (listJsonA.data || []).find((e) => e.id === examId);
  assert.ok(listHitA, "Admin GET /api/exams list must return newly created exam from primary DB");
  assert.equal(listHitA.officialSyllabusUrl, urlA);
  assert.equal(listHitA.syllabusHash, shaA);

  const getResA = await app.request(`/api/exams/${encodeURIComponent(examId)}`, { method: "GET" }, env);
  assert.equal(getResA.status, 200);
  const getJsonA = await getResA.json();
  assert.equal(getJsonA.data.officialSyllabusUrl, urlA);
  assert.equal(getJsonA.data.syllabusHash, shaA);

  // 4) PUT replace A -> B with officialSyllabusUrl OMITTED -> binds B's URL, hash, filename, and links!
  const repRes = await app.request(`/api/exams/${encodeURIComponent(examId)}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(refB)}`,
      expectedSyllabusUrl: sylUrlA,
      boardName: "TNPSC",
      officialYear: 2026,
    }),
  }, env);
  assert.equal(repRes.status, 200);
  const repJson = await repRes.json();
  assert.equal(repJson.data.officialSyllabusUrl, urlB, "PUT response must return new doc B URL, not stale doc A URL");
  assert.equal(repJson.data.syllabusHash, shaB, "PUT response must return new doc B SHA-256");

  // 5) Fresh GET confirms B persisted in DB & active official_document_links points to B
  const getResB = await app.request(`/api/exams/${encodeURIComponent(examId)}`, { method: "GET" }, env);
  const getJsonB = await getResB.json();
  assert.equal(getJsonB.data.officialSyllabusUrl, urlB);
  assert.equal(getJsonB.data.syllabusHash, shaB);
  const activeLinks = await d1
    .prepare("SELECT document_id FROM official_document_links WHERE exam_id = ? AND is_latest = 1")
    .bind(examId)
    .all();
  assert.ok(activeLinks.results.some((l) => l.document_id === docB.id), "Active link must include doc B");

  // 6) PUT outline-only edit MUST preserve B's PDF SHA-256 digest!
  const outlineRes = await app.request(`/api/exams/${encodeURIComponent(examId)}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      syllabusOutline: "Updated manual outline notes only",
    }),
  }, env);
  assert.equal(outlineRes.status, 200);
  const outlineJson = await outlineRes.json();
  assert.equal(outlineJson.data.syllabusHash, shaB, "Outline-only edit must preserve PDF SHA-256");

  // 7) PUT with explicit conflicting officialSyllabusUrl -> 400 OFFICIAL_SOURCE_MISMATCH
  const badPut = await app.request(`/api/exams/${encodeURIComponent(examId)}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(refA)}`,
      officialSyllabusUrl: urlB,
    }),
  }, env);
  assert.equal(badPut.status, 400);
  assert.equal((await badPut.json()).code, "OFFICIAL_SOURCE_MISMATCH");

  // 8) Concurrent stale expectedSyllabusUrl -> 409 STALE_ATTACHMENT
  const stalePut = await app.request(`/api/exams/${encodeURIComponent(examId)}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      syllabusUrl: "",
      expectedSyllabusUrl: sylUrlA,
    }),
  }, env);
  assert.equal(stalePut.status, 409);
  assert.equal((await stalePut.json()).code, "STALE_ATTACHMENT");

  // 9) Clear removes URL, hash, filename, and active links without resurrecting A or B
  const clearRes = await app.request(`/api/exams/${encodeURIComponent(examId)}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      syllabusUrl: "",
      expectedSyllabusUrl: repJson.data.syllabusUrl,
    }),
  }, env);
  assert.equal(clearRes.status, 200);
  const clearJson = await clearRes.json();
  assert.equal(clearJson.data.officialSyllabusUrl, "");
  assert.equal(clearJson.data.syllabusHash, "");
  const remainingActive = await d1
    .prepare("SELECT COUNT(*) AS c FROM official_document_links WHERE exam_id = ? AND is_latest = 1")
    .bind(examId)
    .first();
  assert.equal(Number(remainingActive.c), 0);
});

test("EVE-P3-4A R5: failed remaining-link COUNT(*) in linkOfficialDocumentToTargets NEVER falsely supersedes oldDocId", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  const docOld = await upsertOfficialDocument(d1, {
    sha256: "3".repeat(64),
    boardName: "RPSC",
    examName: "RPSC RAS",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2025.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "1-4",
    fileName: "ras.pdf",
    fileSizeBytes: 1500,
    storageRef: "tg:msg3:fileOld",
    docType: "syllabus",
    verifyJson: "{}",
    verifierVersion: "v2",
    approvedAt: now,
    nowMs: now,
  });
  // Seed docOld linked as active (is_latest=1), then insert docNew via raw SQL so faultDb runs the FIRST supersession!
  await d1
    .prepare(
      `INSERT INTO official_documents (
         id, sha256, board_name, exam_key, exam_name, official_year,
         source_url, source_host, capture_method, verification_status,
         syllabus_page_range, file_name, file_size_bytes,
         vault_file_id, vault_message_id, storage_ref,
         doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
         is_latest, department, subject, paper, created_at, updated_at
       ) VALUES (?, ?, 'RPSC', 'rpsc ras', 'RPSC RAS', 2026,
                 'https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf', 'rpsc.rajasthan.gov.in',
                 'worker_fetch', 'verified_official', '1-4', 'ras.pdf', 1600, '', '', 'tg:msg4:fileNew',
                 'syllabus', '{}', 'v2', ?, NULL, '', 1, '', '', '', ?, ?)`
    )
    .bind("odoc_fault_new", "4".repeat(64), now + 10, now + 10, now + 10)
    .run();
  const docNew = { id: "odoc_fault_new" };
  assert.ok(docOld && docNew);

  // Inject failure ONLY on the remaining-link COUNT(*) query
  const origPrepare = d1.prepare.bind(d1);
  const faultDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    prepare(sql) {
      if (/SELECT COUNT\(\*\) AS cnt FROM official_document_links/i.test(sql)) {
        return {
          bind() { return this; },
          async first() { throw new Error("INJECTED_COUNT_FAILURE"); },
        };
      }
      return origPrepare(sql);
    },
  });

  await linkOfficialDocumentToTargets(faultDb, {
    documentId: docNew.id,
    targets: [
      {
        examName: "RPSC RAS",
        boardName: "RPSC",
        verificationStatus: "verified_official",
        captureMethod: "worker_fetch",
        sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf",
        fileName: "ras.pdf",
      },
    ],
    officialYear: 2026,
    approvedAt: now + 20,
    nowMs: now + 20,
  });

  const oldRow = await d1.prepare("SELECT is_latest FROM official_documents WHERE id = ?").bind(docOld.id).first();
  assert.equal(Number(oldRow.is_latest), 1, "Failed COUNT(*) must NEVER falsely supersede oldDocId!");
});

test("EVE-P3-4A R2: RPSC >1MB release-row HTML parses syllabus PDF past 250KB cap & Tier 2D recovers non-adapter TNPSC/UPPSC/BPSC/HSSC/JSSC from name alone", async () => {
  const { d1 } = isolatedD1();
  const rpscPdf = makeDigitalPdf("RPSC RAS Prelims Official Syllabus 2026 Written Exam 150 questions 200 marks 180 minutes Negative 1/3");
  const padding = "<!-- " + "X".repeat(1_050_000) + " -->";
  const rpscHtml = `<html><head><title>RPSC | Syllabus(s)</title></head><body>${padding}
    <div class='release-row bhashini-skip-translation'>
      <div class='release-date'><div class='day'>09</div><div class='month'>Jan 2026</div></div>
      <div class='release-info'>
        <div class='release-title'>Syllabus for Raj. State And Sub. Services Comb. Comp (Prelims) Exam</div>
        <div class='release-meta'>RAS PRELIMS - 2026</div>
      </div>
      <div class='release-action'><a href='/Static/Syllabus/ras_prelims_2026.pdf'><i class='fa-solid fa-download'></i></a></div>
    </div></body></html>`;

  const requestedUrls = [];
  const origFetch = globalThis.fetch;
  let tgMsgSeq = 900;
  globalThis.fetch = async (url) => {
    const u = String(url);
    if (u.includes("api.telegram.org")) {
      tgMsgSeq += 1;
      return new Response(
        JSON.stringify({
          ok: true,
          result: { message_id: tgMsgSeq, document: { file_id: `tg_file_${tgMsgSeq}`, file_name: "syllabus.pdf" } },
        }),
        { status: 200, headers: { "content-type": "application/json" } }
      );
    }
    return new Response("Unexpected fetch", { status: 500 });
  };
  const vaultEnv = {
    DB: d1,
    TELEGRAM_BOT_TOKEN: "123:TESTTOK",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
  };
  try {
    const resRpsc = await stageOfficialSyllabusPdf(
      vaultEnv,
      { uid: "admin", isAdmin: true, email: "a@eve.app" },
      { examName: "RPSC RAS Prelims 2026", boardName: "RPSC", allowMirrorFallback: false },
      {
        fetchImpl: async (url) => {
          const u = String(url);
          requestedUrls.push(u);
          if (u === "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL") {
            return new Response(rpscHtml, { status: 200, headers: { "content-type": "text/html; charset=utf-8" } });
          }
          if (u === "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_prelims_2026.pdf") {
            return new Response(rpscPdf, { status: 200, headers: { "content-type": "application/pdf" } });
          }
          return new Response("Not Found", { status: 404 });
        },
        classifyOfficialPdf: async () => ({
          modelUsed: "mock-blind",
          classification: {
            doc_type: "syllabus",
            is_original_govt_document: true,
            has_third_party_branding: false,
            page1_heading: "RPSC RAS Prelims Syllabus 2026",
            board: "RPSC",
            post: "RAS",
            level: "",
            subject: "",
            paper: "",
            advt_no: "",
            issue_date: "2026-01-09",
            cycle_year: 2026,
            syllabus_pages: [1, 1],
            topic_samples: [
              { page: 1, text: "General Studies and Rajasthan History" },
              { page: 1, text: "Indian Economy and Polity" },
              { page: 1, text: "Written exam 150 questions 200 marks" },
            ],
          },
        }),
      }
    );
    assert.equal(resRpsc.staged, true, `Expected RPSC >1MB release-row staging to succeed, got: ${JSON.stringify(resRpsc)}`);
    assert.equal(resRpsc.sourceUrl, "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_prelims_2026.pdf");
    assert.equal(resRpsc.verificationStatus, "verified_official");
    assert.ok(requestedUrls.includes("https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL"));

    // Non-adapter cold zero-URL discovery via Tier 2D directory seeds: TNPSC Group 2
    const tnpscPdf = makeDigitalPdf("TNPSC Group 2 Prelims Syllabus 2026 200 questions 300 marks 180 minutes");
    const tnpscHtml = `<html><body><a href="https://www.tnpsc.gov.in/static_pdf/syllabus/group_2_prelims_2026.pdf">Combined Civil Services Group II Syllabus 2026</a></body></html>`;
    const resTnpsc = await stageOfficialSyllabusPdf(
      vaultEnv,
      { uid: "admin", isAdmin: true, email: "a@eve.app" },
      { examName: "TNPSC Group 2 Prelims 2026", allowMirrorFallback: false },
      {
        fetchImpl: async (url) => {
          const u = String(url);
          if (u === "https://www.tnpsc.gov.in/English/Syllabus.html") {
            return new Response(tnpscHtml, { status: 200, headers: { "content-type": "text/html" } });
          }
          if (u === "https://www.tnpsc.gov.in/static_pdf/syllabus/group_2_prelims_2026.pdf") {
            return new Response(tnpscPdf, { status: 200, headers: { "content-type": "application/pdf" } });
          }
          return new Response("Not Found", { status: 404 });
        },
        classifyOfficialPdf: async () => ({
          modelUsed: "mock-blind",
          classification: {
            doc_type: "syllabus",
            is_original_govt_document: true,
            has_third_party_branding: false,
            page1_heading: "TNPSC Group 2 Prelims Syllabus 2026",
            board: "TNPSC",
            post: "Group 2",
            level: "",
            subject: "",
            paper: "",
            advt_no: "",
            issue_date: "2026-01-10",
            cycle_year: 2026,
            syllabus_pages: [1, 1],
            topic_samples: [
              { page: 1, text: "General Studies 200 questions" },
              { page: 1, text: "Indian National Movement and Polity" },
              { page: 1, text: "Aptitude and Mental Ability" },
            ],
          },
        }),
      }
    );
    assert.equal(resTnpsc.staged, true, `Expected TNPSC Tier 2D cold discovery to succeed, got: ${JSON.stringify(resTnpsc)}`);
    assert.equal(resTnpsc.sourceUrl, "https://www.tnpsc.gov.in/static_pdf/syllabus/group_2_prelims_2026.pdf");
    assert.equal(resTnpsc.verificationStatus, "verified_official");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("EVE-P3-4A R4: linkOfficialDocumentToTargets atomically rolls back old-link retirement on INSERT failure & fails closed on prior-link read failure", async () => {
  const { d1 } = isolatedD1();
  const now = 1_760_000_300_000;
  const insertDoc = async (id, sha, year, url) => {
    await d1
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes,
           vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, edition_label, department, subject, paper, created_at, updated_at
         ) VALUES (?, ?, 'RPSC', 'rpsc_ras', 'RPSC RAS', ?, ?, 'rpsc.rajasthan.gov.in',
                   'worker_fetch', 'verified_official',
                   '1-4', 'ras.pdf', 1500, '', '', ?, 'syllabus', '{}', 'v2', ?, NULL, '', 1, ?, '', '', '', ?, ?)`
      )
      .bind(id, sha, year, url, `tg:${id}`, now, String(year), now, now)
      .run();
  };

  await insertDoc("odoc_a_atom", "1".repeat(64), 2025, "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2025.pdf");
  await insertDoc("odoc_b_atom", "2".repeat(64), 2026, "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf");

  // Link doc A cleanly first
  await linkOfficialDocumentToTargets(d1, {
    documentId: "odoc_a_atom",
    targets: [{ examId: "ex_atom", examName: "RPSC RAS", boardName: "RPSC", verificationStatus: "verified_official", captureMethod: "worker_fetch" }],
    officialYear: 2025,
    approvedAt: now,
    nowMs: now,
  });

  // 1) Inject failure on prior-link SELECT -> MUST reject and leave doc A active!
  const origPrepare = d1.prepare.bind(d1);
  const readFaultDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    prepare(sql) {
      if (/FROM official_document_links l/i.test(sql)) {
        return {
          bind() { return this; },
          async all() { throw new Error("INJECTED_PRIOR_READ_FAILURE"); },
        };
      }
      return origPrepare(sql);
    },
  });
  await assert.rejects(
    () => linkOfficialDocumentToTargets(readFaultDb, {
      documentId: "odoc_b_atom",
      targets: [{ examId: "ex_atom", examName: "RPSC RAS", boardName: "RPSC", verificationStatus: "verified_official", captureMethod: "worker_fetch" }],
      officialYear: 2026,
      approvedAt: now + 10,
      nowMs: now + 10,
    }),
    /INJECTED_PRIOR_READ_FAILURE/
  );
  let active = await d1.prepare("SELECT document_id FROM official_document_links WHERE exam_id = 'ex_atom' AND is_latest = 1").all();
  assert.deepEqual((active.results || []).map((r) => r.document_id), ["odoc_a_atom"]);

  // 2) Inject failure on INSERT into official_document_links inside atomic batch -> old link A MUST stay active!
  const origBatch = d1.batch.bind(d1);
  const insertFaultDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    async batch(stmts) {
      // Throw inside transaction when the batch includes an INSERT INTO official_document_links
      throw new Error("INJECTED_ATOMIC_INSERT_FAILURE");
    },
  });
  await assert.rejects(
    () => linkOfficialDocumentToTargets(insertFaultDb, {
      documentId: "odoc_b_atom",
      targets: [{ examId: "ex_atom", examName: "RPSC RAS", boardName: "RPSC", verificationStatus: "verified_official", captureMethod: "worker_fetch" }],
      officialYear: 2026,
      approvedAt: now + 20,
      nowMs: now + 20,
    }),
    /INJECTED_ATOMIC_INSERT_FAILURE/
  );
  assert.ok(origBatch);
  active = await d1.prepare("SELECT document_id FROM official_document_links WHERE exam_id = 'ex_atom' AND is_latest = 1").all();
  assert.deepEqual((active.results || []).map((r) => r.document_id), ["odoc_a_atom"], "Atomic batch failure MUST preserve prior active link set!");

  // 3) Retry succeeds cleanly -> exact active link set is strictly [odoc_b_atom]
  await linkOfficialDocumentToTargets(d1, {
    documentId: "odoc_b_atom",
    targets: [{ examId: "ex_atom", examName: "RPSC RAS", boardName: "RPSC", verificationStatus: "verified_official", captureMethod: "worker_fetch" }],
    officialYear: 2026,
    approvedAt: now + 30,
    nowMs: now + 30,
  });
  active = await d1.prepare("SELECT document_id FROM official_document_links WHERE exam_id = 'ex_atom' AND is_latest = 1").all();
  assert.deepEqual((active.results || []).map((r) => r.document_id), ["odoc_b_atom"]);
});

test("EVE-P3-4A R2/R3: preserves Hindi/English ties without arbitrary pick & deprioritizes scribe/corrigendum notices", async () => {
  const { d1 } = isolatedD1();
  const tiedHtml = `<html><body>
    <div class='release-row'><div class='release-info'><div class='release-title'>Syllabus for Raj. State And Sub. Services Comb. Comp (Pre) Exam (Hindi Version)</div><div class='release-meta'>RAS - 2026</div></div><div class='release-action'><a href='/Static/Syllabus/ras_pre_hindi_2026.pdf'>Download</a></div></div>
    <div class='release-row'><div class='release-info'><div class='release-title'>Syllabus for Raj. State And Sub. Services Comb. Comp (Pre) Exam (English Version)</div><div class='release-meta'>RAS - 2026</div></div><div class='release-action'><a href='/Static/Syllabus/ras_pre_english_2026.pdf'>Download</a></div></div>
    <div class='release-row'><div class='release-info'><div class='release-title'>Notice for use of Scribe RAS Prelims 2026</div></div><div class='release-action'><a href='/Static/Syllabus/ras_scribe_2026.pdf'>Download</a></div></div>
  </body></html>`;

  const resTie = await stageOfficialSyllabusPdf(
    { DB: d1 },
    { uid: "admin", isAdmin: true, email: "a@eve.app" },
    { examName: "RPSC RAS Prelims 2026", boardName: "RPSC", allowMirrorFallback: false },
    {
      fetchImpl: async (url) => {
        if (String(url) === "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL") {
          return new Response(tiedHtml, { status: 200, headers: { "content-type": "text/html" } });
        }
        return new Response("Not Found", { status: 404 });
      },
    }
  );
  assert.equal(resTie.staged, false);
  assert.equal(resTie.discoveryStatus, "multiple_exams_found");
  assert.equal(resTie.candidateMatches?.length, 2);
  const tiedUrls = resTie.candidateMatches.map((m) => m.url).sort();
  assert.deepEqual(tiedUrls, [
    "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_pre_english_2026.pdf",
    "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_pre_hindi_2026.pdf",
  ]);

  // UPSC Next.js SSR JSON embedded Notice-E / Notice-H tie preservation + SSC public JSON notice feed parsing
  const upscSsrHtml = `<html><head><script>self.__next_f.push([1,"{\\"label\\":\\"Examination Notice\\",\\"slug\\":\\"examination-notice\\",\\"items\\":[{\\"title\\":\\"Notice\\",\\"url\\":\\"https://www.upsc.gov.in/uploads/2026/05/Civil-Services-Preliminary-Examination-2026-Notice-E.pdf\\",\\"urlHindi\\":\\"https://www.upsc.gov.in/uploads/2026/05/Civil-Services-Preliminary-Examination-2026-Notice-H.pdf\\",\\"dateOfUpload\\":\\"04/02/2026\\"}]}"])</script></head><body>UPSC</body></html>`;
  const upscTie = await stageOfficialSyllabusPdf(
    { DB: d1 },
    { uid: "admin", isAdmin: true, email: "a@eve.app" },
    { examName: "UPSC Civil Services Preliminary Examination 2026", boardName: "UPSC", allowMirrorFallback: false },
    {
      fetchImpl: async (url) => {
        if (String(url) === "https://www.upsc.gov.in/previous-exam-details/") {
          return new Response(upscSsrHtml, { status: 200, headers: { "content-type": "text/html" } });
        }
        return new Response("Not Found", { status: 404 });
      },
    }
  );
  assert.equal(upscTie.staged, false);
  assert.equal(upscTie.discoveryStatus, "multiple_exams_found");
  assert.deepEqual(
    (upscTie.candidateMatches || []).map((m) => m.url).sort(),
    [
      "https://www.upsc.gov.in/uploads/2026/05/Civil-Services-Preliminary-Examination-2026-Notice-E.pdf",
      "https://www.upsc.gov.in/uploads/2026/05/Civil-Services-Preliminary-Examination-2026-Notice-H.pdf",
    ]
  );

  // SSC official JSON feed parsing returns real notice PDFs while denying writeup/result notices
  const sscJson = JSON.stringify({
    statusCode: "200",
    data: [
      { headline: "Write-up of Result CGL 2026", attachments: [{ fileName: "writeup_cgl_2026.pdf", path: "uploads\\masterData\\NoticeBoards\\writeup_cgl_2026.pdf" }] },
      { headline: "Notice of Combined Graduate Level Examination, 2026 (Notification with Syllabus)", attachments: [{ fileName: "Notice_of_adv_cgl_2026.pdf", path: "uploads\\masterData\\NoticeBoards\\Notice_of_adv_cgl_2026.pdf" }] },
    ],
  });
  const sscPdfBytes = makeDigitalPdf("SSC CGL 2026 Tier I Scheme and Syllabus 100 questions 200 marks 60 minutes");
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes("api.telegram.org")) {
      return new Response(JSON.stringify({ ok: true, result: { message_id: 777, document: { file_id: "ssc_file_777" } } }), { status: 200, headers: { "content-type": "application/json" } });
    }
    return new Response("Unexpected", { status: 500 });
  };
  try {
    const sscRes = await stageOfficialSyllabusPdf(
      { DB: d1, TELEGRAM_BOT_TOKEN: "123:T", TELEGRAM_MEDIA_CHANNEL_ID: "-1001" },
      { uid: "admin", isAdmin: true, email: "a@eve.app" },
      { examName: "SSC CGL 2026 Tier I", boardName: "SSC", allowMirrorFallback: false },
      {
        fetchImpl: async (url) => {
          const u = String(url);
          if (u.includes("api/general-website/portal/notice-boards")) {
            return new Response(sscJson, { status: 200, headers: { "content-type": "application/json" } });
          }
          if (u === "https://ssc.gov.in/api/attachment/uploads/masterData/NoticeBoards/Notice_of_adv_cgl_2026.pdf") {
            return new Response(sscPdfBytes, { status: 200, headers: { "content-type": "application/pdf" } });
          }
          return new Response("Not Found", { status: 404 });
        },
        classifyOfficialPdf: async () => ({
          modelUsed: "mock-blind",
          classification: {
            doc_type: "notification_with_syllabus",
            is_original_govt_document: true,
            has_third_party_branding: false,
            page1_heading: "SSC Combined Graduate Level Examination 2026 Notice",
            board: "SSC",
            post: "CGL",
            level: "",
            subject: "",
            paper: "Tier I",
            advt_no: "",
            issue_date: "2026-05-21",
            cycle_year: 2026,
            syllabus_pages: [1, 1],
            topic_samples: [
              { page: 1, text: "General Intelligence and Reasoning" },
              { page: 1, text: "Quantitative Aptitude" },
              { page: 1, text: "English Comprehension" },
            ],
          },
        }),
      }
    );
    assert.equal(sscRes.staged, true, `Expected SSC JSON feed staging to succeed, got: ${JSON.stringify(sscRes)}`);
    assert.equal(sscRes.sourceUrl, "https://ssc.gov.in/api/attachment/uploads/masterData/NoticeBoards/Notice_of_adv_cgl_2026.pdf");
    assert.equal(sscRes.verificationStatus, "verified_official");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Name-only SI separates written papers before verification, then stages only the chosen PDF", async () => {
  const { d1 } = isolatedD1();
  const portal = "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL";
  const rows = [
    "Scheme of Physical Test for Sub Inspector Comp. Exam - 2025",
    "27 Oct 2025 Syllabus for Sub Inspector Comb. Comp. Exam - 2025 (Paper II)",
    "27 Oct 2025 Syllabus for Sub Inspector Comb. Comp. Exam - 2025 (Paper I)",
    "24 Jan 2025 Syllabus for Sub Inspector (Telecom) Comp. Exam - 2024 (Paper I)",
    "24 Jan 2025 Syllabus for Sub Inspector (Telecom) Comp. Exam - 2024 (Paper II)",
  ];
  const listing = rows.map((title, i) =>
    `<div class="release-row"><span>${title}</span><a href="/Static/Syllabus/${i}.pdf">Download</a></div>`
  ).join("");
  const files = [];
  const verified = [];
  const stored = new Map();
  const env = { DB: d1, EMOJI_BUCKET: {
    async put(k, v) { stored.set(k, v); },
    async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k) } : null; },
  } };
  const admin = { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true };
  const deps = {
    fetchImpl: async url => {
      if (String(url) === portal) return new Response(listing, { headers: { "content-type": "text/html" } });
      if (!String(url).endsWith(".pdf")) return new Response("Unavailable", { status: 404 });
      files.push(String(url));
      return new Response(makeDigitalPdf("RPSC Sub Inspector Paper II"), { headers: { "content-type": "application/pdf" } });
    },
    classifyOfficialPdf: async ({ sourceUrl }) => {
      verified.push(sourceUrl);
      return { modelUsed: "test", classification: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Sub Inspector Combined Competitive Exam 2025 Paper II",
        board: "RPSC", department: "", post: "Sub Inspector", level: "", subject: "",
        paper: "Paper II", advt_no: "", issue_date: "2025-10-27", cycle_year: 2025,
        syllabus_pages: [1, 1], topic_samples: ["Indian History", "General Science", "Indian Geography"]
          .map(text => ({ page: 1, text })),
      } };
    },
  };
  const request = { examName: "Rpsc si", boardName: "RPSC", allowMirrorFallback: false };
  for (const sourceUrls of [[], [portal]]) {
    const choice = await stageOfficialSyllabusPdf(env, admin, { ...request, sourceUrls }, deps);
    assert.equal(choice.discoveryStatus, "paper_selection_required", choice.reason);
    assert.deepEqual(choice.availablePapers, ["Paper 1", "Paper 2"]);
    assert.equal(choice.officialYear, 2025);
    assert.equal(choice.staged, false);
    assert.ok(!choice.officialSyllabusUrl);
    assert.deepEqual(files, []);
    assert.deepEqual(verified, []);
  }
  const staged = await stageOfficialSyllabusPdf(env, admin, { ...request, paper: "Paper 2" }, deps);
  const exact = "https://rpsc.rajasthan.gov.in/Static/Syllabus/1.pdf";
  assert.deepEqual(files, [exact]);
  assert.deepEqual(verified, [exact]);
  assert.equal(staged.discoveryStatus, "verified_document", staged.reason);
  assert.equal(staged.officialSyllabusUrl, exact);
  assert.match(staged.sha256, /^[a-f0-9]{64}$/);
});

test("SI verifier upload timeout is retryable and does not trigger another paper or grounding", async () => {
  const { d1 } = isolatedD1();
  const files = [];
  let uploads = 0;
  const result = await stageOfficialSyllabusPdf(
    { DB: d1, GEMINI_API_KEY: "test-only" },
    { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true },
    { examName: "Rpsc si", boardName: "RPSC", paper: "Paper 1", allowMirrorFallback: false },
    { fetchImpl: async url => {
      const u = String(url);
      if (u.includes("/upload/v1beta/files")) {
        uploads++;
        return new Response("timeout", { status: 504 });
      }
      if (u.endsWith(".pdf")) {
        files.push(u);
        return new Response(makeDigitalPdf("Sub Inspector Paper I"), { headers: { "content-type": "application/pdf" } });
      }
      const listing = [2025, 2021].map(year =>
        `<li><a href="/Static/Syllabus/${year}.pdf">Sub Inspector Syllabus ${year} Paper I</a></li>`
      ).join("");
      return new Response(listing, { headers: { "content-type": "text/html" } });
    } }
  );
  assert.equal(result.staged, false);
  assert.equal(result.discoveryStatus, "retryable_provider_failure");
  assert.equal(result.gateResult?.errorCode, "AI_TIMEOUT");
  assert.equal(uploads, 1);
  assert.deepEqual(files, ["https://rpsc.rajasthan.gov.in/Static/Syllabus/2025.pdf"]);
});

function makeReadableSiPdf() {
  const content = "BT /F1 18 Tf 45 760 Td (RPSC Sub Inspector Paper II) Tj 0 -35 Td /F1 12 Tf (General Knowledge and General Science) Tj ET";
  const objects = [
    "<< /Type /Catalog /Pages 2 0 R >>",
    "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    "<< /Length " + Buffer.byteLength(content) + " >>\nstream\n" + content + "\nendstream",
  ];
  let pdf = "%PDF-1.4\n";
  const offsets = [0];
  for (const [i, obj] of objects.entries()) {
    offsets.push(Buffer.byteLength(pdf));
    pdf += (i + 1) + " 0 obj\n" + obj + "\nendobj\n";
  }
  const xref = Buffer.byteLength(pdf);
  pdf += "xref\n0 " + offsets.length + "\n0000000000 65535 f \n";
  for (const offset of offsets.slice(1)) pdf += String(offset).padStart(10, "0") + " 00000 n \n";
  pdf += "trailer\n<< /Size " + offsets.length + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n";
  return new Uint8Array(Buffer.from(pdf));
}

test("SI connected HTTP routes: name-only scope, verified bytes, save, fresh reopen and preview digest", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", Date.now());
  const portal = "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL";
  const source = "https://rpsc.rajasthan.gov.in/Static/Syllabus/si2-fixture.pdf";
  const pdf = makeReadableSiPdf();
  const digest = createHash("sha256").update(pdf).digest("hex");
  const stored = new Map();
  const fetched = [];
  let calls = 0;
  const env = { DB: d1, OWNER_EMAILS: "owner@eve.app", EMOJI_BUCKET: {
    async put(k, bytes) { stored.set(k, new Uint8Array(bytes).slice()); },
    async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k).slice().buffer, httpMetadata: { contentType: "application/pdf" } } : null; }
  } };
  const deps = {
    fetchImpl: async url => {
      fetched.push(String(url));
      if (String(url) === portal) return new Response(
        '<li>Scheme of Physical Test for Sub Inspector 2025 <a href="/Static/Syllabus/physical.pdf">Download</a></li>' +
        '<li>Syllabus for Sub Inspector Combined Competitive Exam 2025 Paper I <a href="/Static/Syllabus/si1-fixture.pdf">Download</a></li>' +
        '<li>Syllabus for Sub Inspector Combined Competitive Exam 2025 Paper II <a href="/Static/Syllabus/si2-fixture.pdf">Download</a></li>',
        { headers: { "content-type": "text/html" } });
      if (String(url) === source) return new Response(pdf, { headers: { "content-type": "application/pdf" } });
      return new Response("Not found", { status: 404 });
    },
    classifyOfficialPdf: async ({ sourceUrl }) => {
      calls++;
      assert.equal(sourceUrl, source);
      return { modelUsed: "controlled-fixture", classification: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Sub Inspector Combined Competitive Exam 2025 Paper II",
        board: "RPSC", department: "", post: "Sub Inspector", level: "", subject: "",
        paper: "Paper II", advt_no: "", issue_date: "2025-10-27", cycle_year: 2025,
        syllabus_pages: [1, 1], topic_samples: ["Indian History", "General Science", "Indian Geography"].map(text => ({ page: 1, text })),
      } };
    },
  };
  const buildApp = () => {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", { uid: "admin-1", email: "owner@eve.app", displayName: "Owner", isAdmin: true, isOwner: true, rights: ["manage_exams"] });
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
    app.route("/api/exams", examRoutes);
    return app;
  };
  const json = (body) => ({ method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
  let app = buildApp();
  const target = { examName: "Rpsc si", boardName: "RPSC" };
  const choice = await app.request("/api/admin/ai/syllabus-stage", json(target), env);
  assert.equal(choice.status, 200);
  const choiceData = (await choice.json()).data;
  assert.deepEqual(choiceData.availablePapers, ["Paper 1", "Paper 2"], JSON.stringify(choiceData));
  assert.equal(choiceData.officialYear, 2025);
  assert.equal(calls, 0);
  const stage = await app.request("/api/admin/ai/syllabus-stage", json({ ...target, paper: "Paper 2", officialYear: choiceData.officialYear }), env);
  assert.equal(stage.status, 200);
  const staged = (await stage.json()).data;
  assert.equal(staged.discoveryStatus, "verified_document", staged.reason);
  assert.equal(staged.officialSyllabusUrl, source);
  assert.equal(staged.sha256, digest);
  assert.ok(staged.documentId);
  assert.equal(calls, 1);
  assert.deepEqual(fetched, [portal, portal, source]);
  const firstPreview = await app.request(staged.syllabusUrl, {}, env);
  assert.equal(firstPreview.status, 200);
  assert.equal(createHash("sha256").update(new Uint8Array(await firstPreview.arrayBuffer())).digest("hex"), digest);
  const saved = await app.request("/api/exams", json({
    ...target, name: target.examName, category: "State PSC", timeLimitMinutes: 120,
    questionCount: 100, officialYear: 2025, paper: "Paper 2",
    syllabusUrl: staged.syllabusUrl, syllabusFileName: staged.syllabusFileName,
    officialSyllabusUrl: source, syllabusHash: digest,
  }), env);
  const savedBody = await saved.json();
  assert.equal(saved.status, 201, JSON.stringify(savedBody));
  const examId = savedBody.data.id;
  app = buildApp(); // New HTTP app instance, no client cache: same persisted D1 and object store.
  const reopened = await app.request("/api/exams/" + encodeURIComponent(examId), {}, env);
  assert.equal(reopened.status, 200);
  const exam = (await reopened.json()).data;
  assert.equal(exam.officialSyllabusUrl, source);
  assert.equal(exam.syllabusHash, digest);
  const link = await d1.prepare("SELECT document_id FROM official_document_links WHERE exam_id = ? AND is_latest = 1").bind(examId).first();
  assert.equal(link.document_id, staged.documentId);
  const bytes = await app.request(exam.syllabusUrl, {}, env);
  assert.equal(bytes.status, 200);
  assert.equal(createHash("sha256").update(new Uint8Array(await bytes.arrayBuffer())).digest("hex"), digest);
  assert.equal(calls, 1);
});

test("Expanded state commission identities never collapse into central SSC or Karnataka", () => {
  assert.equal(canonicalBoard("Haryana Staff Selection Commission"), "hssc");
  assert.equal(canonicalBoard("Jharkhand Staff Selection Commission"), "jssc");
  assert.equal(canonicalBoard("Staff Selection Commission"), "ssc");
  assert.equal(canonicalBoard("Kerala Public Service Commission"), "keralapsc");
  assert.equal(canonicalBoard("Karnataka Public Service Commission"), "kpsc");
  assert.ok(resolveAuthoritySeedUrls("OPSC Civil Services").includes("https://opsc.gov.in/syllabus/"));
  assert.ok(resolveAuthoritySeedUrls("Kerala PSC High School Teacher").some(u => u.includes("keralapsc.gov.in")));
  const result = evaluateOfficialDocGate({
    doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
    page1_heading: "Staff Selection Commission Group C Syllabus", board: "Staff Selection Commission",
    department: "", post: "", level: "", subject: "", paper: "", advt_no: "", issue_date: "2026-01-01",
    cycle_year: 2026, syllabus_pages: [1, 1], topic_samples: ["English", "Mathematics", "Reasoning"].map(text => ({ page: 1, text }))
  }, { examName: "HSSC Group C", boardName: "Haryana Staff Selection Commission" },
  { sourceUrl: "https://ssc.gov.in/official-fixture.pdf" });
  assert.equal(result.errorCode, "BOARD_MISMATCH", result.reason);
});

test("SSC public notice pagination resolves a notification-contained syllabus without a supplied PDF URL", async () => {
  const pdf = makeReadableSiPdf();
  const seen = [];
  const result = await discoverSyllabusFromBoardAdapter({
    env: {}, targetExam: { examName: "SSC CGL 2026", boardName: "SSC", officialYear: 2026 },
    interactiveStage: true,
    fetchImpl: async url => {
      const u = new URL(String(url)); seen.push(u.toString());
      if (u.pathname === "/api/general-website/portal/notice-boards") {
        const page = Number(u.searchParams.get("page"));
        return Response.json({ data: page === 1
          ? [{ headline: "Declaration of result", attachments: [{ path: "uploads/Result.pdf" }] }]
          : [{ headline: "Notice of Combined Graduate Level Examination, 2026", attachments: [{ path: "uploads/masterData/NoticeBoards/cgl-fixture.pdf" }] }],
          paginate: { nextPage: page === 1 ? 2 : 0, totalPage: 2 } });
      }
      if (u.pathname.endsWith("/cgl-fixture.pdf")) return new Response(pdf, { headers: { "content-type": "application/pdf" } });
      return new Response("Unexpected URL", { status: 404 });
    },
    classifier: async () => ({ modelUsed: "controlled-fixture", classification: {
      doc_type: "notification_with_syllabus", is_original_govt_document: true, has_third_party_branding: false,
      page1_heading: "SSC Combined Graduate Level Examination 2026", board: "SSC",
      department: "", post: "CGL", level: "", subject: "", paper: "", advt_no: "",
      issue_date: "2026-01-01", cycle_year: 2026, syllabus_pages: [1, 1],
      topic_samples: ["English", "Quantitative Aptitude", "Reasoning"].map(text => ({ page: 1, text })),
    } }),
  });
  assert.equal(result.found, true, JSON.stringify(result));
  assert.equal(result.sourceUrl, "https://ssc.gov.in/api/attachment/uploads/masterData/NoticeBoards/cgl-fixture.pdf");
  assert.equal(seen.length, 3);
  assert.ok(seen[1].includes("page=2"));
});

test("A same-board unrelated syllabus or wrong cycle cannot verify an unfamiliar exam title", () => {
  const doc = {
    doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
    page1_heading: "Kerala Public Service Commission UP School Teacher English", board: "Kerala Public Service Commission",
    department: "", post: "UP School Teacher", level: "", subject: "English", paper: "", advt_no: "", issue_date: "2025-01-01",
    cycle_year: 2025, syllabus_pages: [1, 1],
    topic_samples: ["Grammar", "Pedagogy", "English Literature"].map(text => ({ page: 1, text }))
  };
  const result = evaluateOfficialDocGate(doc,
    { examName: "Kerala PSC High School Teacher English", boardName: "Kerala PSC", requireExactExamIdentity: true },
    { sourceUrl: "https://keralapsc.gov.in/teacher-fixture.pdf" });
  assert.equal(result.errorCode, "EXAM_IDENTITY_UNESTABLISHED");
  assert.equal(evaluateOfficialDocGate({ ...doc, page1_heading: "Kerala Public Service Commission High School Teacher English", post: "High School Teacher" },
    { examName: "Kerala PSC High School Teacher English", boardName: "Kerala PSC", officialYear: 2024, requireExactExamIdentity: true },
    { sourceUrl: "https://keralapsc.gov.in/teacher-fixture.pdf" }).errorCode, "CYCLE_MISMATCH");
});

test("Hybrid: broad department resolves to scope choices before the editor applies defaults", async () => {
  const { d1 } = isolatedD1();
  const result = await searchOfficialExamCatalogLocal(d1, "Rajasthan police");
  assert.deepEqual(result.authorities, []);
  assert.equal(result.matches.length, 4);
  assert.ok(result.matches.every(m => m.sourceCategory === "scope_option" && m.category === "Police & Defence"));
  assert.equal(result.matches.find(m => /Inspector/.test(m.displayName)).boardName, "RPSC");
  const narrowed = await searchOfficialExamCatalogLocal(d1, "Rajasthan police constable driver");
  assert.ok(!narrowed.matches.some(m => m.sourceCategory === "scope_option"));
});

test("Hybrid: no-key text verification binds issuer, year, paper and post and refuses scans and mirrors", async () => {
  const { runOfficialDocGate } = await import("../src/services/officialDocGate.ts");
  const { resolveMatchingAuthorities } = await import("../src/services/officialExamCatalog.ts");
  const targetExam = { examName: "RPSC SI 2025", boardName: "RPSC", paper: "Paper 2" };
  const lines = ["Rajasthan Public Service Commission, Ajmer", "Syllabus for Sub Inspector Examination 202", "5", "PAPER II",
    "History and Geography of Rajasthan", "Indian Constitution and Public Administration",
    "Medieval History and Freedom Movement", "Geography of India and major rivers",
    "Political institutions and civil liberties", "Science and technology in everyday life",
    "Local government and village councils", "Art and culture of Rajasthan",
    "History of major dynasties and forts", "Natural resources of the Aravali region"];
  const pdfBytes = makeDigitalPdf(lines.join("\n"));
  const check = overrides => runOfficialDocGate({
    env: {}, targetExam, pdfBytes, sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/exam.pdf",
    localIssuers: resolveMatchingAuthorities(targetExam.examName), ...overrides
  });
  const good = await check({});
  assert.equal(good.decision, "NEEDS_CONFIRM", JSON.stringify(good));
  assert.equal(good.modelUsed, "local-page-text-v1");
  const fromPicker = await check({ targetExam: { ...targetExam, examName: "Rajasthan Police Sub Inspector (SI)" } });
  assert.equal(fromPicker.decision, "NEEDS_CONFIRM", fromPicker.reason);
  for (const wrong of [
    { targetExam: { ...targetExam, paper: "Paper I" } },
    { targetExam: { ...targetExam, officialYear: 2024 } },
    { targetExam: { ...targetExam, examName: "RPSC SI Telecom" } },
    { sourceUrl: "https://ssc.gov.in/syllabus.pdf" },
    { sourceUrl: "https://rpsc.rajasthan.gov.in/PressNotes/xyz.pdf" },
    { sourceIsMirror: true }, { pdfBytes: makePortableScannedPdf() }, { localIssuers: [] },
  ]) assert.notEqual((await check(wrong)).decision, "NEEDS_CONFIRM");
});

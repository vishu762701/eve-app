import test from "node:test";
import assert from "node:assert/strict";
import {
  applyAdminCorrectionsToEvidence,
  extractOrReuseOfficialExamEvidence,
  recordAdminFieldCorrection,
} from "../src/services/officialExamEvidence.ts";
import { runDailySyllabusFreshnessCheck } from "../src/services/syllabusFreshnessMonitor.ts";
import { getOrBuildExamGenerationBlueprint, loadVerifiedBlueprintPyqContext } from "../src/services/examGenerationBlueprint.ts";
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

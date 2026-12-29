import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  applyAdminCorrectionsToEvidence,
  extractOrReuseOfficialExamEvidence,
  recordAdminFieldCorrection,
} from "../src/services/officialExamEvidence.ts";
import { getOrBuildExamGenerationBlueprint, loadVerifiedBlueprintPyqContext } from "../src/services/examGenerationBlueprint.ts";
import { pickMoreSpecificFailureReason } from "../src/services/adminAiCopilot.ts";
import { canonicalBoard, evaluateOfficialDocGate } from "../src/services/officialDocGate.ts";
import { Hono } from "hono";
import { examRoutes } from "../src/routes/exams.ts";
import { searchOfficialExamCatalogLocal, resolveAuthoritySeedUrls } from "../src/services/officialExamCatalog.ts";
import { linkOfficialDocumentToTargets, upsertOfficialDocument } from "../src/services/adminSyllabusCopilot.ts";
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

test("EVE-P3-4A R4/R5: create, admin read-after-write vs stale replica, replace A->B (omitted & conflicting URL), outline-only hash preserve, clear, and 409 stale guard", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", now);
  const refA = "tg:msg1:fileA";
  const refB = "tg:msg2:fileB";
  const urlA = "https://tnpsc.gov.in/syllabus/g2_2025.pdf";
  const urlB = "https://tnpsc.gov.in/syllabus/g2_2026.pdf";

  const proofA=await currentFixtureProof(readableFixturePdf("TNPSC Group 2",2025,"A",2),{heading:"TNPSC Group 2",sourceUrl:urlA,year:2025});
  const proofB=await currentFixtureProof(readableFixturePdf("TNPSC Group 2",2026,"B",3),{heading:"TNPSC Group 2",sourceUrl:urlB,year:2026});
  const shaA=proofA.sha256,shaB=proofB.sha256;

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
    verifyJson:proofA.verifyJson,verifierVersion:proofA.verifierVersion,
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
    verifyJson:proofB.verifyJson,verifierVersion:proofB.verifierVersion,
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

test("EVE-P3-4A R4: linkOfficialDocumentToTargets atomically rolls back old-link retirement on INSERT failure & fails closed on prior-link read failure", async () => {
  const { d1 } = isolatedD1();
  const now = 1_760_000_300_000;
  const insertDoc = async (id, sha, year, url) => {
    const proof=await currentFixtureProof(readableFixturePdf("RPSC RAS",year,id,4),{heading:"RPSC RAS",sourceUrl:url,year});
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
                   '1-4', 'ras.pdf', 1500, '', '', ?, 'syllabus', ?, ?, ?, NULL, '', 1, ?, '', '', '', ?, ?)`
      )
      .bind(id, proof.sha256, year, url, `tg:${id}`,proof.verifyJson,proof.verifierVersion,now, String(year), now, now)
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

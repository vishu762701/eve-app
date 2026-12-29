import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import {
  DEFAULT_GEMINI_MODEL,
  extractCandidatePdfUrlsFromHtml,
  extractCandidateSubPageUrlsFromHtml,
  extractGroundingUrls,
  GEMINI_MODEL_LADDER,
  isAllowlistedOfficialUrl,
  isGoogleGroundingRedirectUrl,
  isKeyModelCoolingDown,
  resetGeminiFailoverStateForTests,
  SUBPAGE_KEYWORD_RE,
} from "../src/services/adminAiCopilot.ts";
import {
  lookupCachedVaultSyllabusByHash,
  lookupOfficialDocumentByExam,
  runSyllabusFetchPreview,
  stageBinaryOfficialSyllabusPdf,
  stageOfficialSyllabusPdf,
  SYLLABUS_PROMPT_VERSION,
  upsertOfficialDocument,
} from "../src/services/adminSyllabusCopilot.ts";
import {
  checkPreAiDenyList,
  evaluateOfficialDocGate,
  isPrioritizedOfficialSyllabusUrl,
  OFFICIAL_DOC_VERIFIER_VERSION,
  runOfficialDocGate,
} from "../src/services/officialDocGate.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const TEST_KEY = "test-pack20-gemini-key";
const SAMPLE_PDF_BYTES = new TextEncoder().encode(
  "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n"
);
const SAMPLE_PDF_B64 = Buffer.from(SAMPLE_PDF_BYTES).toString("base64");

function seedOwnerAndExam(sqlite, now, examId = "ex_rpsc_sanskrit", examName = "RPSC Assistant Professor Sanskrit") {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, publish_mode)
       VALUES (?, ?, 'Teaching', 180, 150, 'draft')`
    )
    .run(examId, examName);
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
  app.route("/api/exams", examRoutes);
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

const VALID_SANSKRIT_SYLLABUS = {
  doc_type: "syllabus",
  page1_heading: "Rajasthan Public Service Commission - Assistant Professor (College Education) Sanskrit Paper I",
  board: "RPSC",
  post: "Assistant Professor",
  level: "",
  subject: "Sanskrit",
  paper: "Paper I",
  advt_no: "01/2025-26",
  issue_date: "2025-02-10",
  cycle_year: 2025,
  syllabus_pages: [1, 4],
  topic_samples: [
    { page: 1, text: "Vedic Literature: Rigveda, Samaveda, Upanishads" },
    { page: 2, text: "Sanskrit Grammar: Laghusiddhanta Kaumudi, Samasa, Karaka" },
    { page: 3, text: "Poetics and Aesthetics: Kavyaprakasha, Dhvanyaloka" },
  ],
};

const VALID_HISTORY_SYLLABUS = {
  ...VALID_SANSKRIT_SYLLABUS,
  page1_heading: "Rajasthan Public Service Commission - Assistant Professor History Paper I",
  subject: "History",
  topic_samples: [
    { page: 1, text: "Ancient Indian History: Indus Valley Civilization" },
    { page: 2, text: "Medieval India: Delhi Sultanate and Mughal Empire" },
    { page: 3, text: "Modern Indian National Movement" },
  ],
};

const RPSC_INTERVIEW_PRESS_NOTE = {
  doc_type: "press_note",
  page1_heading: "प्रेस-नोट — साक्षात्कार दिनांक (Interview Schedule Notice)",
  board: "RPSC",
  post: "Assistant Professor",
  level: "",
  subject: "Sanskrit",
  paper: "",
  advt_no: "01/2025-26",
  issue_date: "2026-01-15",
  cycle_year: 2026,
  syllabus_pages: [0, 0],
  topic_samples: [],
};

test("Pack20A_R1_R2_rpscInterviewPressNoteRejectedAcrossAllPathsAndExamUnchanged", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_773_000_000_000;
  seedOwnerAndExam(sqlite, now, "ex_press", "RPSC Assistant Professor Sanskrit");

  // 1. Pre-AI deny list blocks URL path, filename, and Hindi/English link text
  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/PressNotes/abc123.pdf" }).denied,
    true
  );
  assert.equal(
    checkPreAiDenyList({ fileName: "प्रेस-नोट_साक्षात्कार_2026.pdf" }).denied,
    true
  );
  assert.equal(
    checkPreAiDenyList({ linkText: "Press Note regarding Interview Date" }).denied,
    true
  );

  // 2. Deterministic gate rejects press_note & interview_schedule with clear English reasons
  const gatePress = evaluateOfficialDocGate(RPSC_INTERVIEW_PRESS_NOTE, {
    examName: "RPSC Assistant Professor Sanskrit",
  });
  assert.equal(gatePress.decision, "REJECT");
  assert.equal(gatePress.approved, false);
  assert.match(gatePress.reason.toLowerCase(), /press note/);

  const gateInterview = evaluateOfficialDocGate(
    { ...RPSC_INTERVIEW_PRESS_NOTE, doc_type: "interview_schedule" },
    { examName: "RPSC Assistant Professor Sanskrit" }
  );
  assert.equal(gateInterview.decision, "REJECT");
  assert.match(gateInterview.reason.toLowerCase(), /interview schedule/);

  const deps = {
    now: () => now,
    classifyOfficialPdf: async () => ({ classification: RPSC_INTERVIEW_PRESS_NOTE, modelUsed: "recorded-json" }),
    fetchImpl: async () =>
      new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } }),
  };
  const { env, req } = makeApp(d1, deps);

  // 3. stageOfficialSyllabusPdf (worker_fetch from /Static/PressNotes/) rejected
  const stagedUrlRes = await stageOfficialSyllabusPdf(
    env,
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    {
      examId: "ex_press",
      examName: "RPSC Assistant Professor Sanskrit",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/PressNotes/interview_2026.pdf",
    },
    deps
  );
  assert.equal(stagedUrlRes.staged, false);
  assert.equal(stagedUrlRes.failureReason, "doc_gate_rejected");

  // 4. stageOfficialSyllabusPdf (webview_capture / pdfBase64) rejected by BLIND gate
  const stagedB64Res = await stageOfficialSyllabusPdf(
    env,
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    {
      examId: "ex_press",
      examName: "RPSC Assistant Professor Sanskrit",
      fileName: "doc.pdf",
      pdfBase64: SAMPLE_PDF_B64,
      captureMethod: "webview_capture",
    },
    deps
  );
  assert.equal(stagedB64Res.staged, false);
  assert.equal(stagedB64Res.gateDecision, "REJECT");

  // 5. Mission 1 R1: stageBinaryOfficialSyllabusPdf is decoupled from the retiring BLIND gate
  //    so valid admin-selected PDFs stage safely as unverified admin_uploaded with deferred association.
  const bucketStore = new Map();
  const stageBinEnv = {
    ...env,
    EMOJI_BUCKET: {
      async put(k, body) { bucketStore.set(k, new Uint8Array(body)); },
      async get(k) { const b = bucketStore.get(k); return b ? { body: b, arrayBuffer: async () => b.slice().buffer } : null; },
    },
  };
  const stagedBinRes = await stageBinaryOfficialSyllabusPdf(
    stageBinEnv,
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    {
      examId: "ex_press",
      examName: "RPSC Assistant Professor Sanskrit",
      fileName: "doc.pdf",
      bytes: SAMPLE_PDF_BYTES,
      captureMethod: "admin_upload",
    },
    deps
  );
  assert.equal(stagedBinRes.staged, true);
  assert.equal(stagedBinRes.verificationStatus, "admin_uploaded");
  assert.equal(stagedBinRes.officialVerified, false);
  assert.equal(stagedBinRes.captureMethod, "admin_upload");

  // 6. runSyllabusFetchPreview rejected by BLIND gate
  const fetchPrev = await runSyllabusFetchPreview(
    d1,
    env,
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
    { examId: "ex_press", mode: "pdf", pdfBase64: SAMPLE_PDF_B64, fileName: "doc.pdf" },
    deps
  );
  assert.equal(fetchPrev.verificationStatus, "unverified");
  assert.equal(fetchPrev.gateDecision, "REJECT");
  assert.equal(fetchPrev.syllabusOutline, "");
  assert.deepEqual(fetchPrev.units, []);

  // 7. syllabus-attach route rejected with 400
  const rAttach = await req("/api/admin/ai/syllabus-attach", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_press", pdfBase64: SAMPLE_PDF_B64, fileName: "doc.pdf" }),
  });
  assert.equal(rAttach.status, 400);
  const jAttach = await rAttach.json();
  assert.equal(jAttach.code, "DOC_GATE_REJECTED");

  // 8. Exam row remains completely unchanged; zero approved/verified official_documents and zero links attached to ex_press
  const examRow = sqlite.prepare("SELECT syllabus_url, syllabus_hash FROM exams WHERE id = ?").get("ex_press");
  assert.equal(examRow.syllabus_url || "", "");
  assert.equal(examRow.syllabus_hash || "", "");
  const approvedCount = sqlite.prepare("SELECT COUNT(*) AS cnt FROM official_documents WHERE verification_status = 'verified_official' OR (approved_at IS NOT NULL AND approved_at > 0)").get().cnt;
  assert.equal(approvedCount, 0);
  const attachedLinkCount = sqlite.prepare("SELECT COUNT(*) AS cnt FROM official_document_links WHERE exam_id = 'ex_press'").get().cnt;
  assert.equal(attachedLinkCount, 0);
});

test("Pack20A_R1_historySyllabusForSanskritRejectedAndGenericExamReturnsNeedsSubject", () => {
  // History syllabus for Sanskrit exam -> REJECT
  const mismatch = evaluateOfficialDocGate(VALID_HISTORY_SYLLABUS, {
    examName: "RPSC Assistant Professor Sanskrit",
  });
  assert.equal(mismatch.decision, "REJECT");
  assert.equal(mismatch.errorCode, "SUBJECT_MISMATCH");
  assert.match(mismatch.reason, /History/);
  assert.match(mismatch.reason, /Sanskrit/);

  // CGL notice for GD exam -> REJECT (post mismatch)
  const postMismatch = evaluateOfficialDocGate(
    {
      ...VALID_SANSKRIT_SYLLABUS,
      board: "SSC",
      post: "SSC CGL",
      subject: "",
      page1_heading: "Staff Selection Commission Combined Graduate Level (CGL) Examination Syllabus",
    },
    { examName: "SSC GD Constable" }
  );
  assert.equal(postMismatch.decision, "REJECT");
  assert.equal(postMismatch.errorCode, "POST_MISMATCH");

  // Level 2 for Level 1 -> REJECT
  const levelMismatch = evaluateOfficialDocGate(
    {
      ...VALID_SANSKRIT_SYLLABUS,
      board: "RBSE",
      post: "REET",
      level: "Level 2",
      subject: "",
      page1_heading: "REET Level 2 Detailed Syllabus",
    },
    { examName: "REET Level 1" }
  );
  assert.equal(levelMismatch.decision, "REJECT");
  assert.equal(levelMismatch.errorCode, "LEVEL_MISMATCH");

  // Generic target exam with NO subject + subject-specific PDF -> NEEDS_SUBJECT (never attach!)
  const needsSubject = evaluateOfficialDocGate(VALID_HISTORY_SYLLABUS, {
    examName: "RPSC Assistant Professor",
  });
  assert.equal(needsSubject.decision, "NEEDS_SUBJECT");
  assert.equal(needsSubject.approved, false);
  assert.equal(needsSubject.subject, "History");
});

test("Pack20A_R2_fullNotificationMentioningInterviewAndAdmitCardPassesGateAndCrawler", () => {
  const fullNotifUrl = "https://rssb.rajasthan.gov.in/uploads/patwari_notification_syllabus_2025.pdf";
  // URL / filename / link text do NOT match deny list
  assert.equal(
    checkPreAiDenyList({
      url: fullNotifUrl,
      fileName: "patwari_notification_syllabus_2025.pdf",
      linkText: "Detailed Recruitment Notification & Syllabus 2025",
    }).denied,
    false
  );

  // Even when body text / topic samples mention "interview" & "admit card" rules, gate MUST pass!
  const notifClassification = {
    doc_type: "notification_with_syllabus",
    page1_heading: "RSSB Patwari Recruitment Notification 2025 (mentions interview & admit card instructions)",
    board: "RSSB",
    post: "Patwari",
    level: "",
    subject: "",
    paper: "",
    advt_no: "04/2025",
    issue_date: "2025-03-01",
    cycle_year: 2025,
    syllabus_pages: [12, 18],
    topic_samples: [
      { page: 12, text: "General Science, History, Polity and Geography of India" },
      { page: 14, text: "Geography, History, Culture and Polity of Rajasthan" },
      { page: 16, text: "General English & Hindi, Mental Ability and Basic Computer" },
    ],
  };
  const gate = evaluateOfficialDocGate(notifClassification, { examName: "RSSB Patwari" }, { sourceUrl: fullNotifUrl });
  assert.equal(gate.decision, "NEEDS_CONFIRM");
  assert.equal(gate.approved, true);
  assert.deepEqual(gate.syllabus_pages, [12, 18]);
  assert.equal(gate.topic_samples.length, 3);
  assert.equal(gate.sourceUrl, fullNotifUrl);

  // Crawler: SUBPAGE_KEYWORD_RE no longer matches "press note"; random direct PDFs without positive signal rejected
  assert.equal(SUBPAGE_KEYWORD_RE.test("/press-note-2026"), false);
  assert.equal(SUBPAGE_KEYWORD_RE.test("Press Note"), false);

  const html = `
    <html><body>
      <a href="/Static/PressNotes/01_2026.pdf">Press Note Interview Schedule</a>
      <a href="/Static/Result/final_result.pdf">Final Result</a>
      <a href="/uploads/random_circular_99.pdf">Click here</a>
      <a href="/Static/Syllabus/Sanskrit_2025.pdf">Sanskrit Exam Syllabus</a>
      <a href="/uploads/patwari_notification_2025.pdf">Detailed Notification</a>
    </body></html>
  `;
  const pdfs = extractCandidatePdfUrlsFromHtml(html, "https://rpsc.rajasthan.gov.in/", ["Sanskrit"]);
  assert.equal(pdfs[0], "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf");
  assert.equal(pdfs.some((u) => u.includes("PressNotes")), false);
  assert.equal(pdfs.some((u) => u.includes("Result")), false);
  assert.equal(pdfs.some((u) => u.includes("random_circular_99.pdf")), false);

  const subPages = extractCandidateSubPageUrlsFromHtml(
    `<a href="/Static/PressNotes/list">Press Notes</a><a href="/Static/Syllabus/index">Syllabus</a>`,
    "https://rpsc.rajasthan.gov.in/"
  );
  assert.deepEqual(subPages, ["https://rpsc.rajasthan.gov.in/Static/Syllabus/index"]);
});

test("Pack20A_R3_legacyUncheckedAndRevokedRowsQuarantinedAndBoardOnlyLookupRemoved", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_773_100_000_000;
  seedOwnerAndExam(sqlite, now, "ex_q", "RPSC Assistant Professor Sanskrit");

  // 1. Legacy row inserted with default doc_type='unchecked' (simulates pre-0070 migration data)
  sqlite
    .prepare(
      `INSERT INTO official_documents (
         id, sha256, board_name, exam_key, exam_name, official_year,
         source_url, source_host, capture_method, verification_status,
         syllabus_page_range, file_name, file_size_bytes,
         vault_file_id, vault_message_id, storage_ref, created_at, updated_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'worker_fetch', 'verified_official', '', 'bad_press_note.pdf', 1234, 'F1', '1', 'tg:1:F1', ?, ?)`
    )
    .run("odoc_legacy", "1".repeat(64), "RPSC", "rpsc assistant professor sanskrit", "RPSC Assistant Professor Sanskrit", 2025, "https://rpsc.rajasthan.gov.in/Static/PressNotes/bad.pdf", "rpsc.rajasthan.gov.in", now, now);

  const legacyRow = sqlite.prepare("SELECT doc_type FROM official_documents WHERE id = ?").get("odoc_legacy");
  assert.equal(legacyRow.doc_type, "unchecked");

  assert.equal(
    await lookupOfficialDocumentByExam(d1, { examName: "RPSC Assistant Professor Sanskrit", boardName: "RPSC" }),
    null
  );
  assert.equal(await lookupCachedVaultSyllabusByHash(d1, "1".repeat(64)), null);

  // 2. Approved syllabus row IS returned for exact examName
  const proof=await currentFixtureProof(readableFixturePdf("RPSC Assistant Professor Sanskrit",2025),{heading:"RPSC Assistant Professor Sanskrit",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",year:2025});
  await upsertOfficialDocument(d1, {
    sha256:proof.sha256,
    storageRef: "tg:2:F2",
    fileName: "sanskrit_syllabus.pdf",
    fileSizeBytes: 5000,
    boardName: "RPSC",
    examName: "RPSC Assistant Professor Sanskrit",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    verifierVersion:proof.verifierVersion,verifyJson:proof.verifyJson,
    approvedAt: now,
    revokedAt: null,
    nowMs: now,
  });

  const approvedHit = await lookupOfficialDocumentByExam(d1, {
    examName: "RPSC Assistant Professor Sanskrit",
    boardName: "RPSC",
  });
  assert.ok(approvedHit);
  assert.equal(approvedHit.storageRef, "tg:2:F2");

  // 3. Board-only lookup with empty examName MUST return null!
  const boardOnlyMiss = await lookupOfficialDocumentByExam(d1, {
    examName: "",
    boardName: "RPSC",
  });
  assert.equal(boardOnlyMiss, null);

  // 4. Revoked row MUST never be served
  await upsertOfficialDocument(d1, {
    sha256:proof.sha256,
    storageRef: "tg:2:F2",
    fileName: "sanskrit_syllabus.pdf",
    fileSizeBytes: 5000,
    boardName: "RPSC",
    examName: "RPSC Assistant Professor Sanskrit",
    revokedAt: now + 1000,
    revokeReason: "Revoked in test",
    nowMs: now + 1000,
  });
  assert.equal(
    await lookupOfficialDocumentByExam(d1, { examName: "RPSC Assistant Professor Sanskrit", boardName: "RPSC" }),
    null
  );
  assert.equal(await lookupCachedVaultSyllabusByHash(d1, proof.sha256), null);
});

test("Pack20A_R3_syllabusRecheckEndpointRevokesAndClearsBadAttachedPdf", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_773_200_000_000;
  const badPdf=readableFixturePdf("",2025,"",1,{pageTexts:[["RPSC Assistant Professor Sanskrit Press Note", "Interview schedule for recruitment 2025", "Candidates shall bring original documents for interview verification", "The commission will issue interview letters separately"]]});
  const digest=Buffer.from(await crypto.subtle.digest("SHA-256",badPdf)).toString("hex");
  seedOwnerAndExam(sqlite, now, "ex_bad", "RPSC Assistant Professor Sanskrit");
  sqlite
    .prepare(
      `UPDATE exams
       SET syllabus_url = '/api/exams/ex_bad/syllabus?k=tg%3A777%3ABAD_FILE&v=1000',
           syllabus_file_name = 'misc_notice.pdf',
           syllabus_size_bytes = 2048,
           syllabus_uploaded_at = 1000,
           syllabus_hash = ?,
           syllabus_outline = 'Wrong outline',
           official_syllabus_url = 'https://rpsc.rajasthan.gov.in/Static/Syllabus/misc.pdf'
       WHERE id = 'ex_bad'`
    )
    .run(digest);
  sqlite
    .prepare(
      `INSERT INTO official_documents (
         id, sha256, board_name, exam_key, exam_name, official_year,
         source_url, source_host, capture_method, verification_status,
         syllabus_page_range, file_name, file_size_bytes,
         vault_file_id, vault_message_id, storage_ref,
         doc_type, approved_at, created_at, updated_at
       ) VALUES ('odoc_bad', ?, 'RPSC', 'rpsc assistant professor sanskrit', 'RPSC Assistant Professor Sanskrit', 2025,
                 'https://rpsc.rajasthan.gov.in/Static/Syllabus/misc.pdf', 'rpsc.rajasthan.gov.in',
                 'worker_fetch', 'verified_official', 'Pages 1-2', 'misc_notice.pdf', 2048,
                 'BAD_FILE', '777', 'tg:777:BAD_FILE', 'syllabus', ?, ?, ?)`
    )
    .run(digest, now - 5000, now - 5000, now - 5000);

  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const s = String(url);
    if (s.includes("api.telegram.org") && s.includes("/getFile")) {
      return new Response(
        JSON.stringify({ ok: true, result: { file_id: "BAD_FILE", file_path: "documents/bad.pdf" } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (s.includes("api.telegram.org/file/")) {
      return new Response(badPdf, { status: 200, headers: { "Content-Type": "application/pdf" } });
    }
    return origFetch(url);
  };

  try {
    const { req } = makeApp(d1, {
      now: () => now,
      classifyOfficialPdf: async () => ({ classification: RPSC_INTERVIEW_PRESS_NOTE, modelUsed: "recorded-json" }),
    });
    const res = await req("/api/admin/ai/syllabus-recheck", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examId: "ex_bad" }),
    });
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.data.rechecked, true);
    assert.equal(json.data.revoked, true);
    assert.equal(json.data.gateDecision, "REJECT");

    const examAfter = sqlite.prepare("SELECT syllabus_url, syllabus_file_name, syllabus_hash, syllabus_outline FROM exams WHERE id = 'ex_bad'").get();
    assert.equal(examAfter.syllabus_url, "");
    assert.equal(examAfter.syllabus_file_name, "");
    assert.equal(examAfter.syllabus_hash, "");
    assert.equal(examAfter.syllabus_outline, "");

    const docAfter = sqlite.prepare("SELECT doc_type, revoked_at, revoke_reason FROM official_documents WHERE id = 'odoc_bad'").get();
    assert.equal(docAfter.doc_type, "press_note");
    assert.equal(docAfter.revoked_at, now);
    assert.match(docAfter.revoke_reason.toLowerCase(), /press note/);

    const audit = sqlite.prepare("SELECT action_type FROM admin_audit_log WHERE target_id = 'ex_bad' ORDER BY timestamp DESC LIMIT 1").get();
    assert.equal(audit.action_type, "SYLLABUS_RECHECK_REVOKED");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Pack20A_R1_classifierTimeoutErrorAndInvalidJsonAlwaysRejectAndFilesApiIsBlind", async () => {
  const { env } = makeApp(undefined);

  // Timeout/error -> REJECT
  const errGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/s.pdf",
    classifier: async () => {
      throw new Error("timeout");
    },
  });
  assert.equal(errGate.decision, "REJECT");
  assert.equal(errGate.approved, false);

  // Invalid JSON -> REJECT
  const badJsonGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/s.pdf",
    classifier: async () => ({ classification: { doc_type: "syllabus" } }),
  });
  assert.equal(badJsonGate.decision, "REJECT");

  // Gemini Files API path: header auth (no ?key=), single uploadType=media protocol, raw bytes, blind prompt, deletes file after!
  const calls = [];
  let deleted = false;
  resetGeminiFailoverStateForTests();
  const filesApiGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "UNIQUE_SECRET_EXAM_NAME_XYZ Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    fileName: "Sanskrit_2025.pdf",
    fetchImpl: async (url, init) => {
      const s = String(url);
      const headers = new Headers(init?.headers);
      assert.equal(s.includes("key="), false, `API key must NOT appear in URL query string: ${s}`);
      assert.equal(headers.get("x-goog-api-key"), env.GEMINI_API_KEY_1, `Expected x-goog-api-key header on ${s}`);
      calls.push({ url: s, method: init?.method || "GET", body: init?.body });
      if (s.includes("/upload/v1beta/files")) {
        assert.equal(s, "https://generativelanguage.googleapis.com/upload/v1beta/files?uploadType=media");
        assert.equal(headers.get("x-goog-upload-protocol"), null, "Must not mix uploadType=media with X-Goog-Upload-Protocol");
        assert.equal(headers.get("x-goog-upload-command"), null, "Must not mix uploadType=media with X-Goog-Upload-Command");
        assert.ok(init?.body instanceof ArrayBuffer, "Files API upload must send raw bytes, not base64 JSON");
        return new Response(
          JSON.stringify({ file: { name: "files/abc123", uri: "https://generativelanguage.googleapis.com/v1beta/files/abc123", mimeType: "application/pdf", state: "ACTIVE" } }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (s.includes(":generateContent")) {
        const bodyText = String(init?.body || "");
        assert.equal(bodyText.includes("UNIQUE_SECRET_EXAM_NAME_XYZ"), false, "Classifier MUST be BLIND (no target exam name in prompt)");
        assert.equal(bodyText.includes("inline_data"), false, "Gate must use file_data.file_uri, not base64 inline_data");
        assert.equal(bodyText.includes("files/abc123"), true);
        return new Response(
          JSON.stringify({
            candidates: [{ content: { parts: [{ text: JSON.stringify(VALID_SANSKRIT_SYLLABUS) }] } }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (init?.method === "DELETE" && s.includes("files/abc123")) {
        deleted = true;
        return new Response("{}", { status: 200 });
      }
      return new Response("unexpected", { status: 500 });
    },
  });
  assert.equal(filesApiGate.decision, "NEEDS_CONFIRM");
  assert.equal(filesApiGate.approved, true);
  assert.equal(deleted, true);
});

test("Pack22_R1_filesApiPollsUntilActiveHandlesFailedExpiredTimeoutAndMarksCooldowns", async () => {
  const nowMs = 1_774_000_000_000;
  const { env } = makeApp(undefined);

  // 1. PROCESSING -> PROCESSING -> ACTIVE succeeds and deletes file
  resetGeminiFailoverStateForTests();
  let pollCount = 0;
  let deleted1 = false;
  const polledOk = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    pollIntervalMs: 0,
    maxPollAttempts: 5,
    fetchImpl: async (url, init) => {
      const s = String(url);
      const method = init?.method || "GET";
      assert.equal(s.includes("key="), false);
      if (s.includes("/upload/v1beta/files")) {
        return new Response(
          JSON.stringify({ file: { name: "files/proc1", uri: "https://generativelanguage.googleapis.com/v1beta/files/proc1", mimeType: "application/pdf", state: "PROCESSING" } }),
          { status: 200 }
        );
      }
      if (method === "GET" && s.endsWith("/v1beta/files/proc1")) {
        pollCount++;
        const state = pollCount >= 2 ? "ACTIVE" : "PROCESSING";
        return new Response(
          JSON.stringify({ name: "files/proc1", uri: "https://generativelanguage.googleapis.com/v1beta/files/proc1", mimeType: "application/pdf", state }),
          { status: 200 }
        );
      }
      if (s.includes(":generateContent")) {
        assert.equal(pollCount, 2, "Must wait until state is ACTIVE before calling generateContent");
        return new Response(
          JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(VALID_SANSKRIT_SYLLABUS) }] } }] }),
          { status: 200 }
        );
      }
      if (method === "DELETE" && s.endsWith("/v1beta/files/proc1")) {
        deleted1 = true;
        return new Response("{}", { status: 200 });
      }
      return new Response("unexpected", { status: 500 });
    },
  });
  assert.equal(polledOk.decision, "NEEDS_CONFIRM");
  assert.equal(pollCount, 2);
  assert.equal(deleted1, true);

  // 2. FAILED state rejects cleanly without calling generateContent
  resetGeminiFailoverStateForTests();
  let genCalledOnFail = false;
  let deleted2 = false;
  const failedGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    pollIntervalMs: 0,
    fetchImpl: async (url, init) => {
      const s = String(url);
      if (s.includes("/upload/v1beta/files")) {
        return new Response(
          JSON.stringify({ file: { name: "files/fail1", uri: "https://generativelanguage.googleapis.com/v1beta/files/fail1", state: "PROCESSING" } }),
          { status: 200 }
        );
      }
      if ((init?.method || "GET") === "GET" && s.endsWith("/v1beta/files/fail1")) {
        return new Response(JSON.stringify({ name: "files/fail1", state: "FAILED" }), { status: 200 });
      }
      if (s.includes(":generateContent")) genCalledOnFail = true;
      if (init?.method === "DELETE") deleted2 = true;
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(failedGate.decision, "REJECT");
  assert.equal(failedGate.errorCode, "FILES_API_FAILED");
  assert.equal(genCalledOnFail, false);
  assert.equal(deleted2, true);

  // 3. Expired expirationTime rejects cleanly
  resetGeminiFailoverStateForTests();
  const expiredGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    pollIntervalMs: 0,
    fetchImpl: async (url) => {
      if (String(url).includes("/upload/v1beta/files")) {
        return new Response(
          JSON.stringify({
            file: {
              name: "files/exp1",
              uri: "https://generativelanguage.googleapis.com/v1beta/files/exp1",
              state: "ACTIVE",
              expirationTime: new Date(nowMs - 10_000).toISOString(),
            },
          }),
          { status: 200 }
        );
      }
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(expiredGate.decision, "REJECT");
  assert.equal(expiredGate.errorCode, "FILES_API_EXPIRED");

  // 4. Stuck PROCESSING hits bounded maxPollAttempts -> AI_TIMEOUT
  resetGeminiFailoverStateForTests();
  let stuckPolls = 0;
  const timeoutGate = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    pollIntervalMs: 0,
    maxPollAttempts: 3,
    fetchImpl: async (url, init) => {
      const s = String(url);
      if (s.includes("/upload/v1beta/files")) {
        return new Response(
          JSON.stringify({ file: { name: "files/stuck1", uri: "https://generativelanguage.googleapis.com/v1beta/files/stuck1", state: "PROCESSING" } }),
          { status: 200 }
        );
      }
      if ((init?.method || "GET") === "GET" && s.endsWith("/v1beta/files/stuck1")) {
        stuckPolls++;
        return new Response(JSON.stringify({ name: "files/stuck1", state: "PROCESSING" }), { status: 200 });
      }
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(timeoutGate.decision, "REJECT");
  assert.equal(timeoutGate.errorCode, "AI_TIMEOUT");
  assert.equal(stuckPolls, 3);

  // 5. Upload 429 & 403 trigger markKeyModelCooldown and fail over to next key
  resetGeminiFailoverStateForTests();
  const multiKeyEnv = { ...env, GEMINI_API_KEY_1: "k1", GEMINI_API_KEY_2: "k2" };
  let uploadAttempt = 0;
  const failover429 = await runOfficialDocGate({
    env: multiKeyEnv,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    pollIntervalMs: 0,
    fetchImpl: async (url, init) => {
      const s = String(url);
      const headers = new Headers(init?.headers);
      if (s.includes("/upload/v1beta/files")) {
        uploadAttempt++;
        if (headers.get("x-goog-api-key") === "k1") {
          return new Response("rate limited", { status: 429 });
        }
        return new Response(
          JSON.stringify({ file: { name: "files/ok2", uri: "https://generativelanguage.googleapis.com/v1beta/files/ok2", state: "ACTIVE" } }),
          { status: 200 }
        );
      }
      if (s.includes(":generateContent")) {
        assert.equal(headers.get("x-goog-api-key"), "k2");
        return new Response(
          JSON.stringify({ candidates: [{ content: { parts: [{ text: JSON.stringify(VALID_SANSKRIT_SYLLABUS) }] } }] }),
          { status: 200 }
        );
      }
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(failover429.decision, "NEEDS_CONFIRM");
  assert.equal(uploadAttempt, 2);
  assert.equal(isKeyModelCoolingDown("key_1", DEFAULT_GEMINI_MODEL, nowMs), true);

  // Subsequent upload 401/403 marks auth cooldown on key_2
  resetGeminiFailoverStateForTests();
  const authFail = await runOfficialDocGate({
    env: { ...env, GEMINI_API_KEY_1: "bad-key" },
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "RPSC Assistant Professor Sanskrit" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit_2025.pdf",
    nowMs,
    fetchImpl: async () => new Response("forbidden", { status: 403 }),
  });
  assert.equal(authFail.decision, "REJECT");
  assert.equal(authFail.errorCode, "FILES_API_403");
  assert.equal(isKeyModelCoolingDown("key_1", DEFAULT_GEMINI_MODEL, nowMs), true);
  resetGeminiFailoverStateForTests();
});

test("Pack20A_R4_allowlistHostsModelLadderAndPromptVersion", () => {
  assert.equal(isAllowlistedOfficialUrl("https://sbi.bank.in/web/careers/syllabus.pdf"), true);
  assert.equal(isAllowlistedOfficialUrl("https://sbi.co.in/web/careers/syllabus.pdf"), true);
  assert.equal(isAllowlistedOfficialUrl("https://www.nmc.org.in/information-desk/syllabus.pdf"), true);
  assert.equal(isAllowlistedOfficialUrl("https://evil-sbi.bank.in.example.com/s.pdf"), false);

  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/PressNotes/abc.pdf" }).denied,
    true
  );
  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/Result/abc.pdf" }).denied,
    true
  );
  assert.equal(
    isPrioritizedOfficialSyllabusUrl("https://rpsc.rajasthan.gov.in/Static/Syllabus/Sanskrit.pdf"),
    true
  );

  assert.notEqual(DEFAULT_GEMINI_MODEL, "gemini-2.5-flash");
  assert.equal(GEMINI_MODEL_LADDER.includes("gemini-2.5-flash"), false);
  assert.equal(GEMINI_MODEL_LADDER.includes("gemini-2.5-flash-lite"), false);
  assert.equal(DEFAULT_GEMINI_MODEL, "gemini-3.8-flash");
  assert.equal(SYLLABUS_PROMPT_VERSION, "pack20a-v1");
});

test("S2B_PackageB_groundingBoundarySanskritDeptHindiPapersWithdrawnAndCycles", () => {
  // R4: Google Search Grounding redirect URLs MUST NEVER be collected or crawled
  assert.equal(
    isGoogleGroundingRedirectUrl("https://vertexaisearch.cloud.google.com/grounding-api-redirect/AUZIYQ123abc"),
    true
  );
  assert.equal(
    isGoogleGroundingRedirectUrl("https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS.pdf"),
    false
  );
  const extractedUrls = extractGroundingUrls({
    candidates: [
      {
        groundingMetadata: {
          groundingChunks: [
            { web: { uri: "https://vertexaisearch.cloud.google.com/grounding-api-redirect/AUZIYQ_SECRET" } },
            { web: { uri: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS.pdf" } },
          ],
        },
      },
    ],
  });
  assert.deepEqual(extractedUrls, ["https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS.pdf"]);

  // R6: Sanskrit Education department MUST NOT silently become Sanskrit subject
  const histSanskritDept = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC Assistant Professor (Sanskrit Education) History Paper II",
      board: "RPSC",
      department: "Sanskrit Education",
      post: "Assistant Professor",
      level: "",
      subject: "History",
      paper: "Paper II",
      advt_no: "02/2026",
      issue_date: "2026-01-15",
      cycle_year: 2026,
      syllabus_pages: [1, 6],
      topic_samples: [
        { page: 1, text: "Ancient Indian History and Culture" },
        { page: 2, text: "Medieval India Administrative Reforms" },
        { page: 3, text: "Modern Indian Freedom Struggle" },
      ],
    },
    {
      examName: "RPSC Assistant Professor History (Sanskrit Education) Paper II",
      boardName: "RPSC",
      department: "Sanskrit Education",
      paper: "Paper II",
    }
  );
  assert.equal(histSanskritDept.decision, "NEEDS_CONFIRM");

  // History PDF rejected for Geography target
  const geoReject = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC School Lecturer Paper II History",
      board: "RPSC",
      department: "Secondary Education",
      post: "School Lecturer",
      level: "",
      subject: "History",
      paper: "Paper II",
      advt_no: "",
      issue_date: "2026-01-15",
      cycle_year: 2026,
      syllabus_pages: [1, 4],
      topic_samples: [
        { page: 1, text: "Ancient India" },
        { page: 2, text: "Medieval India" },
        { page: 3, text: "Modern India" },
      ],
    },
    {
      examName: "RPSC School Lecturer Paper II Geography",
      boardName: "RPSC",
      subject: "Geography",
      paper: "Paper II",
    }
  );
  assert.equal(geoReject.decision, "REJECT");
  assert.equal(geoReject.errorCode, "SUBJECT_MISMATCH");

  // Hindi paper label matched against Roman Paper II
  const hindiPaperOk = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "आरपीएससी द्वितीय प्रश्न पत्र इतिहास",
      board: "RPSC",
      department: "",
      post: "School Lecturer",
      level: "",
      subject: "History",
      paper: "द्वितीय प्रश्न पत्र",
      advt_no: "",
      issue_date: "2026-01-01",
      cycle_year: 2026,
      syllabus_pages: [1, 5],
      topic_samples: [
        { page: 1, text: "मौर्य साम्राज्य" },
        { page: 2, text: "गुप्त काल" },
        { page: 3, text: "आधुनिक भारत" },
      ],
    },
    { examName: "RPSC School Lecturer History Paper II", boardName: "RPSC", subject: "History", paper: "Paper II" }
  );
  assert.equal(hindiPaperOk.decision, "NEEDS_CONFIRM");

  // Combined multi-paper PDF with no target paper returns NEEDS_PAPER
  const multiPaperNoTarget = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC School Lecturer Paper I & II Combined Syllabus",
      board: "RPSC",
      department: "",
      post: "School Lecturer",
      level: "",
      subject: "",
      paper: "Paper I & II",
      advt_no: "",
      issue_date: "2026-01-01",
      cycle_year: 2026,
      syllabus_pages: [1, 10],
      topic_samples: [
        { page: 1, text: "History of Rajasthan" },
        { page: 2, text: "Mental Ability Test" },
        { page: 5, text: "Subject Knowledge" },
      ],
    },
    { examName: "RPSC School Lecturer", boardName: "RPSC" }
  );
  assert.equal(multiPaperNoTarget.decision, "NEEDS_PAPER");
  assert.deepEqual(multiPaperNoTarget.availablePapers, ["Paper 1", "Paper 2"]);

  // Selecting Paper II inside combined PDF succeeds!
  const multiPaperWithTarget = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC School Lecturer Paper I & II Combined Syllabus",
      board: "RPSC",
      department: "",
      post: "School Lecturer",
      level: "",
      subject: "",
      paper: "Paper I & II",
      advt_no: "",
      issue_date: "2026-01-01",
      cycle_year: 2026,
      syllabus_pages: [1, 10],
      topic_samples: [
        { page: 1, text: "History of Rajasthan" },
        { page: 2, text: "Mental Ability Test" },
        { page: 5, text: "Subject Knowledge" },
      ],
    },
    { examName: "RPSC School Lecturer Paper II", boardName: "RPSC", paper: "Paper II" }
  );
  assert.equal(multiPaperWithTarget.decision, "NEEDS_CONFIRM");

  // Missing latest syllabus: explicitly requested 2026 MUST NOT silently accept 2024 edition
  const olderCycle = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      is_original_govt_document: true,
      has_third_party_branding: false,
      page1_heading: "RPSC RAS Syllabus 2024",
      board: "RPSC",
      department: "",
      post: "RAS",
      level: "",
      subject: "",
      paper: "",
      advt_no: "",
      issue_date: "2026-05-01", // Upload/issue date MUST NOT override cycle_year 2024!
      cycle_year: 2024,
      syllabus_pages: [1, 8],
      topic_samples: [
        { page: 1, text: "Rajasthan History" },
        { page: 2, text: "Indian Polity" },
        { page: 3, text: "Economy" },
      ],
    },
    { examName: "RPSC RAS", boardName: "RPSC", officialYear: 2026 }
  );
  assert.equal(olderCycle.decision, "REJECT");
  assert.equal(olderCycle.errorCode, "LATEST_EDITION_UNESTABLISHED");

  // Withdrawn / cancelled EN + HI pre-AI deny list
  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Withdrawn_2025.pdf" }).denied,
    true
  );
  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/doc_123.pdf", linkText: "निरस्त पाठ्यक्रम 2025" }).denied,
    true
  );
  assert.equal(
    checkPreAiDenyList({ url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/doc_456.pdf", linkText: "रद्द विज्ञप्ति" }).denied,
    true
  );
});

test("S2C_PackageA_truthfulStatusAndDirectUrlBudgetAndZeroGroundingFetch", async () => {
  const { classifyStageDiscoveryStatus } = await import("../src/services/adminSyllabusCopilot.ts");

  // R1: Successful staging alone MUST NEVER imply verified_document!
  assert.equal(
    classifyStageDiscoveryStatus({ staged: true, verificationStatus: "admin_uploaded", captureMethod: "admin_upload" }),
    "unverified_manual_attachment"
  );
  assert.equal(
    classifyStageDiscoveryStatus({ staged: true, verificationStatus: "admin_uploaded", captureMethod: "webview_capture" }),
    "unverified_manual_attachment"
  );
  assert.equal(
    classifyStageDiscoveryStatus({
      staged: true,
      verificationStatus: "verified_official",
      captureMethod: "worker_fetch",
      sourceMirrorHost: "doc.sarkariresults.org.in",
    }),
    "unverified_manual_attachment"
  );
  assert.equal(
    classifyStageDiscoveryStatus({
      staged: true,
      verificationStatus: "verified_official",
      captureMethod: "worker_fetch",
    }),
    "verified_document"
  );
  assert.equal(
    classifyStageDiscoveryStatus({ staged: false, failureReason: "budget_exhausted" }),
    "retryable_provider_failure"
  );
});

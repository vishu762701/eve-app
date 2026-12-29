import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import {
  buildBilingualExamResearchQueries,
  classifyExamAmbiguity,
  matchOfficialRegistryHints,
  OperationDeadline,
} from "../src/services/examDiscoveryBudget.ts";
import {
  PROMPT_VERSION,
  resetGeminiFailoverStateForTests,
  resolveBundleTotals,
  splitBaseAndOptionETime,
} from "../src/services/adminAiCopilot.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";
import {
  classifyTextQuality,
  extractWrittenExamCredentialsFromPages,
  hasLegacyDevanagariMojibake,
} from "../src/util/pdfText.ts";
import {
  lookupOfficialDocumentByExam,
  stageBinaryOfficialSyllabusPdf,
} from "../src/services/adminSyllabusCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const ADMIN_USER = {
  uid: "admin-phase3",
  email: "owner@eve.app",
  isAnonymous: false,
  isAdmin: true,
  role: "owner",
};

function makeMinimalPdfBytes(label = "Official Syllabus") {
  const raw = `%PDF-1.4\n1 0 obj<< /Type /Catalog /Pages 2 0 R >>endobj\n2 0 obj<< /Type /Pages /Kids [3 0 R] /Count 1 >>endobj\n3 0 obj<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>endobj\n4 0 obj<< /Length ${label.length + 20} >>stream\nBT (${label}) Tj ET\nendstream\nendobj\n%%EOF\n`;
  return new TextEncoder().encode(raw);
}

test("R2: splitBaseAndOptionETime and resolveBundleTotals never fabricate 60m on unknown duration", () => {
  const unknownSplit = splitBaseAndOptionETime(null, false, null, null);
  assert.equal(unknownSplit.baseTimeLimitMinutes, 0);
  assert.equal(unknownSplit.timeUnknown, true);
  assert.equal(unknownSplit.omrExtraMinutesUnknown, true);

  const explicitZeroExtra = splitBaseAndOptionETime(120, true, 120, 0);
  assert.equal(explicitZeroExtra.baseTimeLimitMinutes, 120);
  assert.equal(explicitZeroExtra.omrFifthOptionExtraMinutes, 0);
  assert.equal(explicitZeroExtra.omrExtraMinutesUnknown, undefined);

  const unknownBundle = resolveBundleTotals(null, null, null, false, []);
  assert.equal(unknownBundle.questionCount, 0);
  assert.equal(unknownBundle.totalMarks, 0);
  assert.equal(unknownBundle.timeLimitMinutes, 0);
  assert.equal(unknownBundle.totalsUnknown, true);
  assert.equal(unknownBundle.timeUnknown, true);
});

test("R6/R7: bilingual query builder and post vs paper disambiguation", () => {
  const queries = buildBilingualExamResearchQueries({
    query: "RPSC First Grade",
    post: "School Lecturer",
    paper: "Paper II",
    subject: "History",
    officialYear: 2025,
  });
  assert.ok(queries.some((q) => /school lecturer/i.test(q)));
  assert.ok(queries.some((q) => /पाठ्यक्रम/.test(q)));
  assert.ok(queries.some((q) => /corrigendum|शुद्धिपत्र/i.test(q)));

  // Explicit Constable query must NOT force SI post ambiguity
  const constableHints = matchOfficialRegistryHints("Rajasthan Police Constable");
  assert.equal(constableHints[0].officialName, "Rajasthan Police Constable");
  assert.equal(constableHints[0].isBundle, false);
  assert.ok(!constableHints.some((h) => h.officialName.includes("Constable / SI")));

  // Generic Rajasthan Police query keeps post-selection bundle
  const genericHints = matchOfficialRegistryHints("Rajasthan Police");
  assert.ok(genericHints.some((h) => h.officialName === "Rajasthan Police Constable / SI" && h.isBundle === true && h.selectionDimension === "post"));

  // Ambiguity classification separates post vs paper vs subject vs stage vs cycle
  assert.equal(classifyExamAmbiguity({ availablePosts: ["Constable", "SI"] }).dimension, "post");
  assert.equal(classifyExamAmbiguity({ post: "School Lecturer", availablePapers: ["Paper I", "Paper II"] }).dimension, "paper");
  assert.equal(classifyExamAmbiguity({ post: "School Lecturer", paper: "Paper II", availableSubjects: ["History", "Geography"] }).dimension, "subject");
  assert.equal(classifyExamAmbiguity({ availableCycles: [2024, 2025] }).dimension, "cycle");
  assert.equal(classifyExamAmbiguity({ post: "Constable" }).needsSelection, false);
});

test("R11/R12: legacy Devanagari detection and written-exam credential extraction excludes stage totals", () => {
  // R11: KrutiDev/DevLys style mojibake flagged as garbled
  const krutiSample = "jktLFkku iqfyl fyf[kr ijh{kk ;kstuk ikB~;Øe iz'u i= vad le;";
  assert.equal(hasLegacyDevanagariMojibake(krutiSample), true);
  assert.equal(classifyTextQuality(krutiSample).quality, "garbled");

  // R12: Synthetic multi-line page modeling a written-exam block alongside stage totals (NOT claimed as real PDF bytes)
  const pages = [
    {
      pageNumber: 7,
      chars: 400,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: [
        "Written Examination Scheme",
        "Total Questions: 150 objective questions",
        "Written Exam Marks: 150 marks",
        "Duration: 120 minutes",
        "Negative Marking: 25% penalty for wrong answer",
        "Part A: Reasoning & Computer 60 60 marks",
        "Part B: General Knowledge & Science 45 45 marks",
        "Part C: Rajasthan GK & History 45 45 marks",
        "Physical Efficiency Test (PET/PST): 30 marks",
        "Overall Recruitment Stage Total: 180 marks",
        "Grand Total Constable General: 170 marks",
      ].join("\n"),
    },
  ];
  const creds = extractWrittenExamCredentialsFromPages(pages);
  assert.equal(creds.questionCount, 150);
  assert.equal(creds.writtenMarks, 150, "Written marks must NOT be replaced by stage totals 170/180/30");
  assert.equal(creds.timeLimitMinutes, 120);
  assert.equal(creds.negativeMarkFraction, "1/4");
  assert.equal(creds.sections.length, 3);
  assert.ok(creds.excludedStageTotals.some((t) => t.marks === 180));
  assert.ok(creds.excludedStageTotals.some((t) => t.marks === 170));
  assert.deepEqual(creds.sourcePages, [7]);
  assert.equal(creds.factSource, "pdf_extracted");
});

test("R14: lookupOfficialDocumentByExam propagates post filter", async () => {
  const { d1: db } = isolatedD1();
  const proof=await currentFixtureProof(readableFixturePdf("Rajasthan Police Constable General",2025,"",8),{heading:"Rajasthan Police Constable General",sourceUrl:"https://police.rajasthan.gov.in/uploads/constable_2025.pdf",year:2025,pageRange:[7,8]});
  await db
    .prepare(
      `INSERT INTO official_documents (
        id, sha256, board_name, exam_key, exam_name, official_year, source_url, file_name,
        file_size_bytes, storage_ref, capture_method, verification_status, doc_type,
        syllabus_page_range, verify_json, verifier_version, approved_at, created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "doc-constable",
      proof.sha256,
      "Rajasthan Police",
      "rajasthan police constable general",
      "Rajasthan Police Constable General",
      2025,
      "https://police.rajasthan.gov.in/uploads/constable_2025.pdf",
      "constable_2025.pdf",
      2048,
      "tg:constable-2025",
      "worker_fetch",
      "verified_official",
      "syllabus",
      "Pages 7-8",
      proof.verifyJson,proof.verifierVersion,
      1_700_000_000_000,
      1_700_000_000_000,
      1_700_000_000_000
    )
    .run();

  const hit = await lookupOfficialDocumentByExam(db, {
    examName: "Rajasthan Police Constable General",
    boardName: "Rajasthan Police",
    post: "Constable",
    officialYear: 2025,
  });
  assert.ok(hit);
  assert.equal(hit.id, "doc-constable");
});

test("R17: officialDocGate rejects when shared deadline expires instead of resetting timer", async () => {
  resetGeminiFailoverStateForTests();
  let calls = 0;
  const mockFetch = async () => {
    calls++;
    return new Response(JSON.stringify({ file: { name: "files/123", uri: "https://example.invalid/f", state: "PROCESSING" } }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  const res = await runOfficialDocGate({
    env: { GEMINI_API_KEY: "test-key-synthetic" },
    pdfBytes: makeMinimalPdfBytes("Deadline Check"),
    targetExam: { examName: "Test Exam", boardName: "UPSC" },
    sourceUrl: "https://upsc.gov.in/sites/default/files/syllabus.pdf",
    fileName: "syllabus.pdf",
    timeoutMs: 100, // Below MIN_HTTP_FETCH_BUDGET_MS -> must abort immediately without network call
    fetchImpl: mockFetch,
  });
  assert.equal(res.decision, "REJECT");
  assert.equal(res.errorCode, "BUDGET_EXHAUSTED");
  assert.equal(calls, 0, "Must never issue request when deadline budget is already exhausted");
});

test("R11/R13/R14: Unicode Hindi phrases, Devanagari numerals, invalid fractions, qualifying %, contradictions, and realistic RP page-7 fixture", () => {
  // Exact Hindi phrases from R11 (NOT claimed as actual retrieved binary PDF bytes)
  const hindiPage = [
    "लिखित परीक्षा योजना (Constable Recruitment 2025)",
    "कुल १५० प्रश्नों का प्रश्न पत्र होगा।",
    "लिखित परीक्षा १५० अंकों का होगा।",
    "समयावधि २ घंटे (१२० मिनट)",
    "गलत उत्तर देने पर 25% अंक काटा जायेगा",
    "न्यूनतम उत्तीर्णांक 40% होगा",
    "भाग अ - विवेचना एवं कम्प्यूटर 60 प्रश्न 60 अंक",
    "भाग ब - सामान्य ज्ञान एवं विज्ञान 45 प्रश्न 45 अंक",
    "भाग स - राजस्थान सामान्य ज्ञान 45 प्रश्न 45 अंक",
    "शारीरिक दक्षता परीक्षा (PET/PST) 30 अंक",
    "कुल चयन अंक महायोग 180 अंक",
    "अन्य पद कुल योग 170 अंक",
  ].join("\n");

  const creds = extractWrittenExamCredentialsFromPages([
    { pageNumber: 7, chars: hindiPage.length, quality: "readable", detectedPaperMarkers: [], detectedSubjects: [], combinedPaperWarning: false, text: hindiPage },
  ]);
  assert.equal(creds.questionCount, 150);
  assert.equal(creds.writtenMarks, 150, "Stage totals 170/180/30 must NEVER replace written marks 150");
  assert.equal(creds.timeLimitMinutes, 120);
  assert.equal(creds.negativeMarkFraction, "1/4", "25% wrong-answer deduction must reduce to 1/4 (not qualifying 40%)");
  assert.equal(creds.sections.length, 3);
  assert.equal(creds.reviewRequired, false);
  assert.equal(creds.confidence, "high");
  assert.deepEqual(creds.sourcePages, [7]);

  // Explicit zero Hindi negative marking + combined hours/minutes
  const zeroNeg = extractWrittenExamCredentialsFromPages([
    {
      pageNumber: 2,
      chars: 200,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: "लिखित परीक्षा\n150 प्रश्न\n150 अंक\nसमयावधि 2 घंटे 30 मिनट\nकोई ऋणात्मक अंक नहीं\nन्यूनतम उत्तीर्णांक 35%",
    },
  ]);
  assert.equal(zeroNeg.questionCount, 150);
  assert.equal(zeroNeg.writtenMarks, 150);
  assert.equal(zeroNeg.timeLimitMinutes, 150);
  assert.equal(zeroNeg.negativeMarkFraction, "0");
  assert.equal(zeroNeg.confidence, "high");

  // Hindi fraction negative marking "ऋणात्मक अंकन 1/4"
  const fracNeg = extractWrittenExamCredentialsFromPages([
    {
      pageNumber: 1,
      chars: 120,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: "लिखित परीक्षा\n100 प्रश्न\n200 अंक\n120 मिनट\nऋणात्मक अंकन 1/4",
    },
  ]);
  assert.equal(fracNeg.negativeMarkFraction, "1/4");

  // Qualifying percentage alone MUST stay null (never negative penalty!)
  const qualOnly = extractWrittenExamCredentialsFromPages([
    {
      pageNumber: 1,
      chars: 100,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: "Written Exam\n100 questions\n100 marks\n60 minutes\nMinimum qualifying marks: 40%",
    },
  ]);
  assert.equal(qualOnly.negativeMarkFraction, null);

  // Invalid fraction (zero denominator) MUST flag review_required
  const badFrac = extractWrittenExamCredentialsFromPages([
    {
      pageNumber: 1,
      chars: 100,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: "Written Exam\n100 questions\n100 marks\n60 minutes\nNegative marking 1/0",
    },
  ]);
  assert.equal(badFrac.negativeMarkFraction, null);
  assert.equal(badFrac.reviewRequired, true);
  assert.equal(badFrac.confidence, "review_required");

  // Contradiction across pages MUST flag review_required
  const conflict = extractWrittenExamCredentialsFromPages([
    { pageNumber: 1, chars: 60, quality: "readable", detectedPaperMarkers: [], detectedSubjects: [], combinedPaperWarning: false, text: "Written Exam\n150 questions\n150 marks\n120 minutes" },
    { pageNumber: 2, chars: 60, quality: "readable", detectedPaperMarkers: [], detectedSubjects: [], combinedPaperWarning: false, text: "Written Exam\n120 questions\n150 marks\n120 minutes" },
  ]);
  assert.equal(conflict.reviewRequired, true);
  assert.equal(conflict.confidence, "review_required");
  assert.ok(conflict.warnings.some((w) => w.includes("Conflicting questionCount")));

  // Section sum mismatch MUST flag review_required
  const secMismatch = extractWrittenExamCredentialsFromPages([
    {
      pageNumber: 1,
      chars: 140,
      quality: "readable",
      detectedPaperMarkers: [],
      detectedSubjects: [],
      combinedPaperWarning: false,
      text: "Written Exam\n150 questions\n150 marks\n120 minutes\nPart A: GK 60 60 marks\nPart B: Math 40 40 marks",
    },
  ]);
  assert.equal(secMismatch.reviewRequired, true);
  assert.equal(secMismatch.confidence, "review_required");
  assert.ok(secMismatch.warnings.some((w) => w.includes("Section question sum")));
});

test("R2/R3: counterexamples A & B, wrapped Hindi sentences, standalone Devanagari table rows, marks-first order, and strict confidence", () => {
  const mkPage = (pageNumber, text) => ({
    pageNumber,
    chars: text.length,
    quality: "readable",
    detectedPaperMarkers: [],
    detectedSubjects: [],
    combinedPaperWarning: false,
    text,
  });

  // Counterexample A: "Written exam 75 questions 150 marks 90 minutes" must NOT bind 75 as writtenMarks
  const resA = extractWrittenExamCredentialsFromPages([
    mkPage(1, "Written exam 75 questions 150 marks 90 minutes\nNegative marking 1/4"),
  ]);
  assert.equal(resA.questionCount, 75);
  assert.equal(resA.writtenMarks, 150);
  assert.equal(resA.timeLimitMinutes, 90);
  assert.equal(resA.negativeMarkFraction, "1/4");
  assert.equal(resA.confidence, "high");
  assert.equal(resA.reviewRequired, false);

  // Counterexample B: Eligibility 80 marks before Written exam must NEVER leak into writtenMarks
  const resB = extractWrittenExamCredentialsFromPages([
    mkPage(1, "Eligibility 80 marks\nWritten exam\n75 questions\n90 minutes\nNegative marking 1/4"),
  ]);
  assert.equal(resB.questionCount, 75);
  assert.equal(resB.writtenMarks, null);
  assert.equal(resB.timeLimitMinutes, 90);
  assert.equal(resB.negativeMarkFraction, "1/4");
  assert.equal(resB.confidence, "partial", "Missing writtenMarks must NOT report high confidence");
  assert.ok(resB.excludedStageTotals.some((t) => t.marks === 80));

  // Synthetic Hindi wrapped sentence + standalone table cells without repeated question/marks labels (NOT real PDF bytes)
  const hindi = extractWrittenExamCredentialsFromPages([
    mkPage(
      7,
      [
        "लिखित परीक्षा",
        "प्रश्न पत्र कुल 150 प्रश्नों का होगा और कुल अंक 150 होंगे।",
        "समयावधि 120 मिनट रहेगी।",
        "गलत उत्तर के लिए",
        "1/4 अंक काटा जाएगा।",
        "भाग विषय प्रश्न अंक",
        "अ विवेचना एवं तार्किक योग्यता 60 60",
        "ब सामान्य ज्ञान एवं सामान्य विज्ञान 45 45",
        "स राज्य का इतिहास एवं संस्कृति 45 45",
        "कुल 150 150",
        "शारीरिक दक्षता परीक्षा 30 अंक",
        "महायोग 180 अंक",
        "संपूर्ण योग 170 अंक",
      ].join("\n")
    ),
  ]);
  assert.equal(hindi.questionCount, 150);
  assert.equal(hindi.writtenMarks, 150);
  assert.equal(hindi.timeLimitMinutes, 120);
  assert.equal(hindi.negativeMarkFraction, "1/4");
  assert.deepEqual(
    hindi.sections.map((s) => [s.questionCount, s.marks]),
    [
      [60, 60],
      [45, 45],
      [45, 45],
    ]
  );
  assert.ok(hindi.excludedStageTotals.some((t) => t.marks === 30));
  assert.ok(hindi.excludedStageTotals.some((t) => t.marks === 180));
  assert.ok(hindi.excludedStageTotals.some((t) => t.marks === 170));
  assert.deepEqual(hindi.sourcePages, [7]);
  assert.equal(hindi.confidence, "high");

  // Marks-first column ordering
  const marksFirst = extractWrittenExamCredentialsFromPages([
    mkPage(
      2,
      "Written Exam\nSubject Marks Questions\nA General Awareness 100 50\nB Quantitative Aptitude 100 50\nTotal 200 100\nDuration 60 minutes\nNegative marking 1/2"
    ),
  ]);
  assert.equal(marksFirst.questionCount, 100);
  assert.equal(marksFirst.writtenMarks, 200);
  assert.deepEqual(
    marksFirst.sections.map((s) => [s.questionCount, s.marks]),
    [
      [50, 100],
      [50, 100],
    ]
  );
  assert.equal(marksFirst.confidence, "high");
});

test("R8/R10: exams routes reject explicit post mismatch and untimed (0 min) duration", async () => {
  const { d1: db, sqlite } = isolatedD1();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(ADMIN_USER.email, 1_750_000_000_000);
  const proof=await currentFixtureProof(readableFixturePdf("Rajasthan Police Sub Inspector",2025),{heading:"Rajasthan Police Sub Inspector",sourceUrl:"https://police.rajasthan.gov.in/uploads/si_2025.pdf",year:2025,classification:{post:"Sub Inspector",level:"Graduate"}});
  const docSha=proof.sha256;
  await db
    .prepare(
      `INSERT INTO official_documents (
        id, sha256, board_name, exam_key, exam_name, official_year, source_url, file_name,
        file_size_bytes, storage_ref, capture_method, verification_status, doc_type,
        syllabus_page_range, verify_json, verifier_version, approved_at, created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "doc-si-only",
      docSha,
      "Rajasthan Police",
      "rajasthan police",
      "Rajasthan Police Sub Inspector",
      2025,
      "https://police.rajasthan.gov.in/uploads/si_2025.pdf",
      "si_2025.pdf",
      4096,
      "syllabi/si_2025.pdf",
      "worker_fetch",
      "verified_official",
      "syllabus",
      "Page 1",
      proof.verifyJson,proof.verifierVersion,
      1_750_000_000_000,
      1_750_000_000_000,
      1_750_000_000_000
    )
    .run();

  const testEnv = { DB: db, OWNER_EMAILS: ADMIN_USER.email };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { ...ADMIN_USER, isOwner: true, rights: ["manage_exams", "manage_syllabus"] });
    await next();
  });
  app.route("/api/exams", examRoutes);

  // R10: POST /api/exams rejects timeLimitMinutes: 0 explicitly
  const untimedPost = await app.request(
    "/api/exams",
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ examName: "Untimed Test", timeLimitMinutes: 0, questionCount: 50 }),
    },
    testEnv
  );
  assert.equal(untimedPost.status, 400);
  const untimedPostBody = await untimedPost.json();
  assert.equal(untimedPostBody.code, "UNTIMED_NOT_SUPPORTED");

  // R8: POST /api/exams rejects explicit post mismatch ("Constable" vs doc "Sub Inspector")
  const postMismatch = await app.request(
    "/api/exams",
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        examName: "Rajasthan Police Exam",
        boardName: "Rajasthan Police",
        post: "Constable",
        timeLimitMinutes: 120,
        questionCount: 150,
        syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=syllabi%2Fsi_2025.pdf&name=si_2025.pdf",
      }),
    },
    testEnv
  );
  assert.equal(postMismatch.status, 400);
  const mismatchBody = await postMismatch.json();
  assert.equal(mismatchBody.code, "SCOPED_VERIFICATION_MISMATCH");
  assert.equal(mismatchBody.mismatchCode, "POST_MISMATCH");

  // Create valid exam, then verify PUT /api/exams/:id rejects untimed (0 min) and post mismatch
  const validCreate = await app.request(
    "/api/exams",
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        examName: "Rajasthan Police Sub Inspector",
        boardName: "Rajasthan Police",
        post: "Sub Inspector",
        timeLimitMinutes: 120,
        questionCount: 100,
      }),
    },
    testEnv
  );
  assert.equal(validCreate.status, 201);
  const createdId = (await validCreate.json()).data.id;

  const untimedPut = await app.request(
    `/api/exams/${createdId}`,
    {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ timeLimitMinutes: 0 }),
    },
    testEnv
  );
  assert.equal(untimedPut.status, 400);
  assert.equal((await untimedPut.json()).code, "UNTIMED_NOT_SUPPORTED");

  const putMismatch = await app.request(
    `/api/exams/${createdId}`,
    {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        post: "Constable",
        syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=syllabi%2Fsi_2025.pdf&name=si_2025.pdf",
      }),
    },
    testEnv
  );
  assert.equal(putMismatch.status, 400);
  const putMismatchBody = await putMismatch.json();
  assert.equal(putMismatchBody.code, "SCOPED_VERIFICATION_MISMATCH");
  assert.equal(putMismatchBody.mismatchCode, "POST_MISMATCH");
});

test("R3: newer requested cycle MUST NOT inherit older or undated Vault edition", async () => {
  const { d1: db } = isolatedD1();
  const proof=await currentFixtureProof(readableFixturePdf("Rajasthan Police Constable General",2024,"",7),{heading:"Rajasthan Police Constable General",sourceUrl:"https://police.rajasthan.gov.in/uploads/constable_2024.pdf",year:2024,pageRange:[7,7]});
  const ins = db.prepare(
    `INSERT INTO official_documents (
      id, sha256, board_name, exam_key, exam_name, official_year, source_url, file_name,
      file_size_bytes, storage_ref, capture_method, verification_status, doc_type,
      syllabus_page_range, verify_json, verifier_version, approved_at, created_at, updated_at
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
  );
  await ins
    .bind(
      "doc-undated", "d".repeat(64), "Rajasthan Police", "rajasthan police constable general",
      "Rajasthan Police Constable General", null, "https://police.rajasthan.gov.in/uploads/old_undated.pdf",
      "old_undated.pdf", 2048, "syllabi/old_undated.pdf", "worker_fetch", "verified_official",
      "syllabus", "Page 7", JSON.stringify({ post: "Constable" }), "v1", 1_700_000_000_000, 1_700_000_000_000, 1_700_000_000_000
    )
    .run();
  await ins
    .bind(
      "doc-2024", proof.sha256, "Rajasthan Police", "rajasthan police constable general",
      "Rajasthan Police Constable General", 2024, "https://police.rajasthan.gov.in/uploads/constable_2024.pdf",
      "constable_2024.pdf", 2048, "syllabi/constable_2024.pdf", "worker_fetch", "verified_official",
      "syllabus", "Page 7", proof.verifyJson,proof.verifierVersion, 1_710_000_000_000, 1_710_000_000_000, 1_710_000_000_000
    )
    .run();

  const req2026 = await lookupOfficialDocumentByExam(db, {
    examName: "Rajasthan Police Constable General",
    boardName: "Rajasthan Police",
    post: "Constable",
    officialYear: 2026,
  });
  assert.equal(req2026, null, "Requested 2026 cycle must NEVER inherit 2024 or undated Vault docs");

  const req2024 = await lookupOfficialDocumentByExam(db, {
    examName: "Rajasthan Police Constable General",
    boardName: "Rajasthan Police",
    post: "Constable",
    officialYear: 2024,
  });
  assert.equal(req2024?.id, "doc-2024");
});

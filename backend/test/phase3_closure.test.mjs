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
  runAdminExamLookup,
  resolveBundleTotals,
  splitBaseAndOptionETime,
} from "../src/services/adminAiCopilot.ts";
import { discoverSyllabusFromBoardAdapter } from "../src/services/officialBoardAdapters.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";
import {
  classifyTextQuality,
  extractWrittenExamCredentialsFromPages,
  hasLegacyDevanagariMojibake,
} from "../src/util/pdfText.ts";
import {
  lookupOfficialDocumentByExam,
  stageBinaryOfficialSyllabusPdf,
  stageOfficialSyllabusPdf,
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

test("R1/R2/R4/R5/R6: full paper-specific subExams contract, unknown vs zero, and bilingual research queries", async () => {
  const { d1: db } = isolatedD1();
  const capturedBodies = [];

  const mockFetch = async (url, init) => {
    capturedBodies.push({ url: String(url), body: init?.body ? JSON.parse(String(init.body)) : null });
    return new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    officialName: "RPSC School Lecturer (First Grade)",
                    conductingBoard: "RPSC",
                    category: "Teaching",
                    isBundle: true,
                    post: "School Lecturer",
                    department: "Secondary Education",
                    officialYear: 2025,
                    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
                    officialSyllabusUrl: "",
                    questionCount: null,
                    totalMarks: null,
                    timeLimitMinutes: null,
                    negativeMarkFraction: null,
                    omrFifthOptionExtraMinutes: null,
                    subExams: [
                      {
                        examName: "Paper I - General Awareness & General Studies",
                        officialName: "RPSC School Lecturer Paper I",
                        conductingBoard: "RPSC",
                        category: "Teaching",
                        post: "School Lecturer",
                        department: "Secondary Education",
                        stage: "Written Exam",
                        paper: "Paper I",
                        paperRole: "common",
                        subject: "",
                        sectionLabel: "General Paper",
                        officialYear: 2025,
                        questionCount: 75,
                        totalMarks: 150,
                        timeLimitMinutes: 90,
                        baseTimeLimitMinutes: 90,
                        omrFifthOptionExtraMinutes: 0,
                        marksPerQuestion: "2",
                        negativeMarkFraction: "0",
                        instructions: "Compulsory common paper for all subjects.",
                        syllabusOutline: "History of Rajasthan, Mental Ability, Current Affairs",
                        syllabusPageRange: "Pages 1-2",
                        officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_Paper1.pdf",
                        officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
                        sourceUrls: ["https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_Paper1.pdf"],
                        documentCandidates: [
                          {
                            url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_Paper1.pdf",
                            label: "Paper I Syllabus",
                            kind: "pdf",
                            pageRange: "Pages 1-2",
                          },
                        ],
                        sections: [{ name: "History of Rajasthan", questionCount: 15, marks: 30, timeMinutes: null }],
                        availablePapers: ["Paper I", "Paper II"],
                        availableSubjects: ["History", "Geography"],
                      },
                      {
                        examName: "Paper II - History",
                        officialName: "RPSC School Lecturer Paper II History",
                        conductingBoard: "RPSC",
                        category: "Teaching",
                        post: "School Lecturer",
                        department: "Secondary Education",
                        stage: "Written Exam",
                        paper: "Paper II",
                        paperRole: "subject_specific",
                        subject: "History",
                        officialYear: 2025,
                        questionCount: 150,
                        totalMarks: 300,
                        timeLimitMinutes: 180,
                        marksPerQuestion: "2",
                        negativeMarkFraction: null,
                        omrFifthOptionExtraMinutes: null,
                        syllabusOutline: "Ancient, Medieval and Modern History",
                        officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_History_P2.pdf",
                        sourceUrls: ["https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_History_P2.pdf"],
                      },
                    ],
                  }),
                },
              ],
            },
            groundingMetadata: {
              groundingChunks: [
                { web: { uri: "https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_Paper1.pdf" } },
                { web: { uri: "https://vertexaisearch.cloud.google.com/grounding-api-redirect/opaque-token" } },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "content-type": "application/json" } }
    );
  };

  const res = await runAdminExamLookup(
    db,
    { DB: db, GEMINI_API_KEY: "test-key-synthetic" },
    ADMIN_USER,
    {
      mode: "search",
      query: "RPSC First Grade",
      boardName: "RPSC",
      department: "Secondary Education",
      post: "School Lecturer",
      officialYear: 2025,
      forceRefresh: true,
    },
    { fetchImpl: mockFetch, now: () => 1_700_000_000_000 }
  );

  // R1 cache version bumped from pack14-v1 -> pack15-v1
  assert.equal(PROMPT_VERSION, "pack15-v1");
  assert.equal(res.promptVersion, "pack15-v1");

  // R5: Search remains honestly unverified while surfacing allowlisted direct candidates (and dropping grounding redirect)
  assert.equal(res.verificationStatus, "unverified");
  assert.ok(Array.isArray(res.documentCandidates) && res.documentCandidates.length >= 1);
  assert.ok(res.documentCandidates.every((c) => !c.url.includes("grounding-api-redirect")));

  // R6: Bilingual research queries actually sent in provider prompt
  assert.ok(Array.isArray(res.researchQueriesUsed) && res.researchQueriesUsed.length >= 3);
  const promptText = capturedBodies[0].body.contents[0].parts[0].text;
  assert.ok(promptText.includes("विस्तृत विज्ञप्ति"), "Hindi research query must reach Gemini prompt");
  assert.ok(promptText.includes("Secondary Education"), "Department dimension must reach Gemini prompt");
  assert.ok(promptText.includes("2025"), "Cycle year must reach Gemini prompt");

  // R2: Top-level missing negativeMarkFraction stays unknown (NOT "0")
  assert.equal(res.negativeMarkFraction, "");
  assert.equal(res.negativeMarkUnknown, true);

  // R1/R2: Asymmetric Paper I vs Paper II fields preserved end-to-end
  assert.equal(res.subExams.length, 2);
  const p1 = res.subExams[0];
  assert.equal(p1.paperRole, "common");
  assert.equal(p1.department, "Secondary Education");
  assert.equal(p1.syllabusPageRange, "Pages 1-2");
  assert.equal(p1.instructions, "Compulsory common paper for all subjects.");
  assert.equal(p1.omrFifthOptionExtraMinutes, 0);
  assert.equal(p1.negativeMarkFraction, "0");
  assert.equal(p1.negativeMarkUnknown, undefined);
  assert.deepEqual(p1.availableSubjects, ["History", "Geography"]);

  const p2 = res.subExams[1];
  assert.equal(p2.paperRole, "subject_specific");
  assert.equal(p2.subject, "History");
  assert.equal(p2.negativeMarkFraction, "");
  assert.equal(p2.negativeMarkUnknown, true);
  assert.equal(p2.omrFifthOptionExtraMinutes, null);
  assert.equal(p2.omrExtraMinutesUnknown, true);
});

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

test("R8/R9: direct PDF returned by listing URL and extensionless redirected PDF evaluated once without re-fetch", async () => {
  const pdfBytes = makeMinimalPdfBytes("Direct Official Notification PDF");
  let fetchCalls = 0;

  // Non-adapter official state commission authority (UPPSC) returning an extensionless PDF after redirect
  const mockFetch = async (url) => {
    fetchCalls++;
    const u = String(url);
    if (u === "https://uppsc.up.nic.in/download-doc?id=101") {
      return new Response(null, {
        status: 302,
        headers: { Location: "https://uppsc.up.nic.in/files/notification_syllabus" },
      });
    }
    if (u === "https://uppsc.up.nic.in/files/notification_syllabus") {
      return new Response(pdfBytes, {
        status: 200,
        headers: { "content-type": "application/pdf" },
      });
    }
    return new Response("not found", { status: 404 });
  };

  let classifierCalls = 0;
  const result = await discoverSyllabusFromBoardAdapter({
    env: {},
    targetExam: { examName: "UPPSC PCS Prelims", boardName: "UPPSC", officialYear: 2025 },
    explicitUrls: ["https://uppsc.up.nic.in/download-doc?id=101"],
    fetchImpl: mockFetch,
    classifier: async () => {
      classifierCalls++;
      return {
        modelUsed: "synthetic-gate",
        classification: {
          doc_type: "syllabus",
          exam_name: "UPPSC PCS Prelims",
          board: "UPPSC",
          year: 2025,
          page1_heading: "UPPSC Combined State / Upper Subordinate Services Prelims Syllabus 2025",
          syllabus_pages: [1, 1],
          topic_samples: [
            { page: 1, text: "General Studies Paper I: Current Events & History" },
            { page: 1, text: "Indian Polity, Governance and Economy" },
            { page: 1, text: "CSAT Paper II: Comprehension and Reasoning" },
          ],
          is_hindi_garbled: false,
        },
      };
    },
  });

  assert.equal(result.found, true, "R9: prefetched direct PDF must be evaluated instead of dropped on markVisited");
  assert.equal(classifierCalls, 1, "PDF must be evaluated exactly once");
  assert.equal(fetchCalls, 2, "Should only fetch initial URL + 1 redirect hop, NEVER re-download final PDF");
  assert.equal(result.sourceUrl, "https://uppsc.up.nic.in/files/notification_syllabus");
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

test("R1: provider response with null in every permitted nullable field succeeds without AI_INVALID_OUTPUT", async () => {
  const { d1: db } = isolatedD1();
  const mockFetch = async () =>
    new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    officialName: "UPPSC PCS Combined State Exam",
                    conductingBoard: "UPPSC",
                    category: "State PSC",
                    post: null,
                    department: null,
                    level: null,
                    stage: null,
                    paper: null,
                    paperRole: null,
                    subject: null,
                    sectionLabel: null,
                    isBundle: true,
                    subExams: [
                      {
                        examName: "Paper I General Studies",
                        officialName: null,
                        conductingBoard: null,
                        category: "State PSC",
                        post: null,
                        department: null,
                        level: null,
                        stage: null,
                        paper: null,
                        paperRole: null,
                        subject: null,
                        sectionLabel: null,
                        officialYear: null,
                        questionCount: 150,
                        totalMarks: 200,
                        timeLimitMinutes: null,
                        baseTimeLimitMinutes: null,
                        omrFifthOptionExtraMinutes: 0,
                        isUntimed: true,
                        marksPerQuestion: null,
                        negativeMarkFraction: null,
                        sections: [],
                        instructions: null,
                        topicsSummary: null,
                        syllabusPageRange: null,
                        officialWebsiteUrl: null,
                        officialSyllabusUrl: null,
                        sourceUrls: null,
                        documentCandidates: [
                          {
                            url: "https://uppsc.up.nic.in/files/pcs_paper1.pdf",
                            label: null,
                            kind: null,
                            pageRange: null,
                          },
                        ],
                        availablePapers: null,
                        availableSubjects: null,
                        advisoryFifthOption: null,
                      },
                    ],
                    questionCount: null,
                    totalMarks: null,
                    timeLimitMinutes: null,
                    baseTimeLimitMinutes: null,
                    omrFifthOptionExtraMinutes: null,
                    isUntimed: null,
                    marksPerQuestion: null,
                    negativeMarkFraction: null,
                    sections: [],
                    instructions: null,
                    topicsSummary: null,
                    syllabusPageRange: null,
                    officialWebsiteUrl: null,
                    officialSyllabusUrl: null,
                    sourceUrls: null,
                    documentCandidates: null,
                    availablePapers: null,
                    availableSubjects: null,
                    scannedOrGarbled: null,
                    officialYear: null,
                    advisoryFifthOption: null,
                  }),
                },
              ],
            },
            groundingMetadata: {
              groundingChunks: [
                { web: { uri: "https://uppsc.up.nic.in/Syllabus.aspx", title: "UPPSC Syllabus" } },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "content-type": "application/json" } }
    );

  const res = await runAdminExamLookup(
    db,
    { GEMINI_API_KEY: "test-key-synthetic" },
    ADMIN_USER,
    { mode: "search", query: "UPPSC PCS Combined State Exam" },
    { fetchImpl: mockFetch, now: () => 1_750_000_000_000 }
  );

  assert.equal(res.officialName, "UPPSC PCS Combined State Exam");
  assert.equal(res.subExams.length, 1);
  assert.equal(res.subExams[0].isUntimed, true);
  assert.equal(res.subExams[0].totalsUnknown, false, "Untimed paper with Qs+Marks must NOT be marked totalsUnknown");
  assert.equal(res.subExams[0].omrFifthOptionExtraMinutes, 0);
  assert.equal(res.subExams[0].omrExtraMinutesUnknown, undefined);
  assert.equal(res.subExams[0].negativeMarkUnknown, true);
  assert.equal(res.subExams[0].documentCandidates[0].url, "https://uppsc.up.nic.in/files/pcs_paper1.pdf");

  // Strict rejection of genuinely invalid required/typed fields remains intact
  const badFetch = async () =>
    new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [
                {
                  text: JSON.stringify({
                    officialName: "X", // too short (min 2)
                    conductingBoard: "UPPSC",
                    negativeMarkFraction: "1/0",
                  }),
                },
              ],
            },
          },
        ],
      }),
      { status: 200, headers: { "content-type": "application/json" } }
    );
  await assert.rejects(
    () =>
      runAdminExamLookup(
        db,
        { GEMINI_API_KEY: "test-key-synthetic" },
        ADMIN_USER,
        { mode: "search", query: "Bad Exam Payload Test" },
        { fetchImpl: badFetch, now: () => 1_750_000_000_100 }
      ),
    (err) => err && err.code === "AI_INVALID_OUTPUT"
  );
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

test("R7/R12: stageOfficialSyllabusPdf wires extractedCredentials and keeps Branch 0/1/2 metadata consistent", async () => {
  const { d1: db } = isolatedD1();
  const memStore = new Map();
  const mockR2 = {
    async put(key, val) {
      memStore.set(key, val instanceof Uint8Array ? val : new Uint8Array(val));
    },
    async get(key) {
      const data = memStore.get(key);
      if (!data) return null;
      return {
        body: data,
        size: data.byteLength,
        async arrayBuffer() {
          return data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);
        },
      };
    },
    async head(key) {
      const data = memStore.get(key);
      return data ? { size: data.byteLength } : null;
    },
  };
  const pdfText =
    "Written Examination Scheme 150 questions 150 marks 120 minutes Negative marking 1/4";
  const pdfBytes = readableFixturePdf("Rajasthan Police Constable General 12th Written Exam Paper I",2025,pdfText);
  const env = { DB: db, EMOJI_BUCKET: mockR2, GEMINI_API_KEY: "test-key-synthetic" };

  const mockFetch = async () =>
    new Response(pdfBytes, { status: 200, headers: { "content-type": "application/pdf" } });

  // Branch 2: fresh upload + Vault storage + real production credential extraction wiring
  const fresh = await stageOfficialSyllabusPdf(
    env,
    ADMIN_USER,
    {
      examName: "Rajasthan Police Constable General",
      boardName: "Rajasthan Police",
      post: "Constable",
      level: "12th",
      stage: "Written Exam",
      paper: "Paper I",
      paperRole: "standalone",
      sectionLabel: "Written",
      officialYear: 2025,
      officialSyllabusUrl: "https://police.rajasthan.gov.in/uploads/constable_2025_test.pdf",
      allowMirrorFallback: false,
    },
    { fetchImpl: mockFetch, now: () => 1_750_000_000_000 }
  );
  assert.equal(fresh.staged, true);
  assert.ok(fresh.documentId, "Branch 2 must emit documentId");
  assert.equal(fresh.post, "Constable");
  assert.equal(fresh.level, "12th");
  assert.equal(fresh.stage, "Written Exam");
  assert.equal(fresh.paperRole, "standalone");
  assert.equal(fresh.sectionLabel, "Written");
  assert.equal(fresh.verificationStatus, "verified_official");
  assert.ok(fresh.extractedCredentials, "R12: finalizeStagedPdf must invoke extractWrittenExamCredentialsFromPages");
  assert.equal(fresh.extractedCredentials.factSource, "pdf_extracted");
  assert.equal(fresh.extractedCredentials.questionCount, 150);
  assert.equal(fresh.extractedCredentials.writtenMarks, 150);
  assert.equal(fresh.extractedCredentials.timeLimitMinutes, 120);
  assert.equal(fresh.extractedCredentials.negativeMarkFraction, "1/4");

  // Branch 0: Vault reuse returns identical metadata + persisted extractedCredentials
  const reused = await stageOfficialSyllabusPdf(
    env,
    ADMIN_USER,
    {
      examName: "Rajasthan Police Constable General",
      boardName: "Rajasthan Police",
      post: "Constable",
      level: "12th",
      stage: "Written Exam",
      paper: "Paper I",
      paperRole: "standalone",
      officialYear: 2025,
      allowMirrorFallback: false,
    },
    { fetchImpl: async () => { throw new Error("Branch 0 must reuse Vault without HTTP fetch"); }, now: () => 1_750_000_001_000 }
  );
  assert.equal(reused.staged, true);
  assert.equal(reused.reusedFromVault, true);
  assert.equal(reused.documentId, fresh.documentId);
  assert.equal(reused.post, "Constable");
  assert.equal(reused.level, "12th");
  assert.equal(reused.stage, "Written Exam");
  assert.equal(reused.paperRole, "standalone");
  assert.equal(reused.sectionLabel, "Written");
  assert.equal(reused.extractedCredentials?.questionCount, 150);
  assert.equal(reused.extractedCredentials?.negativeMarkFraction, "1/4");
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

test("R5/R6/R7: Branch 1 existing exam SHA reuse and manual binary upload matching verified Vault SHA stay isolated", async () => {
  const { d1: db } = isolatedD1();
  const memStore = new Map();
  const mockR2 = {
    async put(key, val) {
      memStore.set(key, val instanceof Uint8Array ? val : new Uint8Array(val));
    },
    async get(key) {
      const data = memStore.get(key);
      if (!data) return null;
      return {
        body: data,
        size: data.byteLength,
        async arrayBuffer() {
          return data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);
        },
      };
    },
    async head(key) {
      const data = memStore.get(key);
      return data ? { size: data.byteLength } : null;
    },
  };
  const pdfBytes = makeMinimalPdfBytes(
    "Written Examination 75 questions 150 marks 90 minutes Negative marking 1/4"
  );
  const env = { DB: db, EMOJI_BUCKET: mockR2, GEMINI_API_KEY: "test-key-synthetic" };
  const classifier = async () => ({
    modelUsed: "synthetic-gate",
    classification: {
      doc_type: "syllabus",
      exam_name: "SSC Combined Clerk",
      board: "Staff Selection Commission",
      year: 2025,
      page1_heading: "SSC Combined Clerk Written Syllabus 2025",
      syllabus_pages: [1, 1],
      topic_samples: [
        { page: 1, text: "Hindi Language & Comprehension" },
        { page: 1, text: "English Grammar & Usage" },
        { page: 1, text: "Arithmetic & Quantitative Reasoning" },
      ],
      is_hindi_garbled: false,
    },
  });

  // 1. Fresh worker_fetch staging (Branch 2) -> verified_official
  const fresh = await stageOfficialSyllabusPdf(
    env,
    ADMIN_USER,
    {
      examName: "SSC Combined Clerk",
      boardName: "Staff Selection Commission",
      post: "Clerk Grade II",
      level: "12th",
      stage: "Written Exam",
      paper: "Paper I",
      paperRole: "standalone",
      sectionLabel: "Written",
      officialYear: 2025,
      officialSyllabusUrl: "https://ssc.gov.in/uploads/clerk_2025.pdf",
      allowMirrorFallback: false,
    },
    {
      fetchImpl: async () => new Response(pdfBytes, { status: 200, headers: { "content-type": "application/pdf" } }),
      classifyOfficialPdf: classifier,
      now: () => 1_750_000_100_000,
    }
  );
  assert.equal(fresh.staged, true, JSON.stringify(fresh));
  assert.equal(fresh.verificationStatus, "verified_official");
  assert.equal(fresh.captureMethod, "worker_fetch");
  assert.equal(fresh.extractedCredentials?.writtenMarks, 150);

  // Seed exams row referencing the same SHA & storageRef to explicitly exercise Branch 1!
  const kParam = new URL(fresh.syllabusUrl, "https://eve.local").searchParams.get("k");
  await db
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, syllabus_url, syllabus_hash, syllabus_file_name)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("exam-b1", "SSC Combined Clerk", "SSC", 90, 75, `/api/exams/exam-b1/syllabus?k=${encodeURIComponent(kParam)}`, fresh.sha256, "existing-clerk.pdf")
    .run();

  // 2. Branch 1: existing exam SHA match with independent scope + custom page range (must NOT mint verified_official)
  const branch1 = await stageOfficialSyllabusPdf(
    env,
    ADMIN_USER,
    {
      examId: "exam-b1",
      examName: "SSC Combined Clerk",
      boardName: "Staff Selection Commission",
      post: "Clerk Grade II",
      level: "12th",
      stage: "Mains",
      paper: "Paper II",
      paperRole: "common",
      sectionLabel: "Paper II",
      officialYear: 2025,
      syllabusPageRange: "1-2",
      forceRefresh: true,
      officialSyllabusUrl: "https://ssc.gov.in/uploads/clerk_2025.pdf",
      allowMirrorFallback: false,
    },
    {
      fetchImpl: async () => new Response(pdfBytes, { status: 200, headers: { "content-type": "application/pdf" } }),
      classifyOfficialPdf: classifier,
      now: () => 1_750_000_105_000,
    }
  );
  assert.equal(branch1.staged, true, JSON.stringify(branch1));
  assert.equal(branch1.deduplicated, true);
  assert.equal(branch1.post, "Clerk Grade II");
  assert.equal(branch1.level, "12th");
  assert.equal(branch1.stage, "Mains");
  assert.equal(branch1.paper, "Paper II");
  assert.equal(branch1.syllabusPageRange, "1-2");
  assert.equal(branch1.verificationStatus, "admin_uploaded", "Custom page range must NOT mint verified_official");

  // 3. Binary manual upload matching already-verified Vault SHA MUST stay admin_uploaded and emit full fields
  const manualBin = await stageBinaryOfficialSyllabusPdf(
    env,
    ADMIN_USER,
    {
      bytes: pdfBytes,
      fileName: "manual-clerk.pdf",
      boardName: "Staff Selection Commission",
      examName: "SSC Combined Clerk",
      post: "Junior Assistant",
      level: "Graduate",
      stage: "Tier 1",
      paper: "Paper I",
      paperRole: "standalone",
      sectionLabel: "Manual",
      officialYear: 2025,
      captureMethod: "admin_upload",
    },
    { classifyOfficialPdf: classifier, now: () => 1_750_000_110_000 }
  );
  assert.equal(manualBin.staged, true, JSON.stringify(manualBin));
  assert.equal(manualBin.deduplicated, true);
  assert.equal(manualBin.reusedFromVault, false);
  assert.equal(manualBin.verificationStatus, "admin_uploaded", "Manual upload matching verified SHA must NEVER inherit verified_official");
  assert.equal(manualBin.captureMethod, "admin_upload");
  assert.equal(manualBin.post, "Junior Assistant");
  assert.equal(manualBin.level, "Graduate");
  assert.equal(manualBin.extractedCredentials?.questionCount, 75);
  assert.equal(manualBin.extractedCredentials?.writtenMarks, 150);
  assert.equal(manualBin.extractedCredentials?.negativeMarkFraction, "1/4");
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

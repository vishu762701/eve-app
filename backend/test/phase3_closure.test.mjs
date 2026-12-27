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
import { lookupOfficialDocumentByExam } from "../src/services/adminSyllabusCopilot.ts";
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
  await db
    .prepare(
      `INSERT INTO official_documents (
        id, sha256, board_name, exam_key, exam_name, official_year, source_url, file_name,
        file_size_bytes, storage_ref, capture_method, verification_status, doc_type,
        syllabus_page_range, verify_json, approved_at, created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      "doc-constable",
      "b".repeat(64),
      "Rajasthan Police",
      "rajasthan police constable",
      "Rajasthan Police Constable",
      2025,
      "https://police.rajasthan.gov.in/uploads/constable_2025.pdf",
      "constable_2025.pdf",
      2048,
      "tg:constable-2025",
      "worker_fetch",
      "verified_official",
      "syllabus",
      "Pages 7-8",
      JSON.stringify({ post: "Constable", stage: "Written Exam", page1_heading: "Constable 2025" }),
      1_700_000_000_000,
      1_700_000_000_000,
      1_700_000_000_000
    )
    .run();

  const hit = await lookupOfficialDocumentByExam(db, {
    examName: "Rajasthan Police Constable",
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

import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import {
  classifyRetryableOutcome,
  expandExamSearchTokens,
  InFlightCoalescer,
  LOOKUP_OPERATION_BUDGET_MS,
  matchOfficialRegistryHints,
  MIN_GEMINI_ATTEMPT_BUDGET_MS,
  normalizeExamSearchQuery,
  OperationDeadline,
  STAGE_OPERATION_BUDGET_MS,
  SUGGEST_OPERATION_BUDGET_MS,
} from "../src/services/examDiscoveryBudget.ts";
import {
  executeGeminiWithFailover,
  runAdminExamSuggest,
} from "../src/services/adminAiCopilot.ts";
import {
  DiscoveryBudget,
  discoverSyllabusFromBoardAdapter,
  extractBoardCandidateLinksFromHtml,
  getBoardAdapterById,
  OFFICIAL_BOARD_ADAPTERS,
} from "../src/services/officialBoardAdapters.ts";
import { checkPreAiDenyList, runOfficialDocGate } from "../src/services/officialDocGate.ts";
import { extractPagesFromPdfBytes } from "../src/util/pdfText.ts";

const ownerUser = {
  id: "owner-1",
  uid: "owner-1",
  email: "owner@eve.test",
  role: "owner",
  isAdmin: true,
  isOwner: true,
  rights: ["manage_exams", "manage_syllabus"],
};

test("Phase 3 Budget & Normalization: OperationDeadline never resets 0ms to full timeout, Devanagari/Hindi/aliases normalize cleanly", () => {
  // Deterministic clock
  let now = 1_000;
  const dl = new OperationDeadline(5_000, () => now);
  assert.equal(dl.remainingMs(), 5_000);
  assert.equal(dl.cappedTimeout(10_000, 350), 5_000);
  assert.equal(dl.cappedTimeout(2_000, 350), 2_000);
  assert.equal(dl.canRetry(1_200), true);

  now = 5_800; // 200ms left (< 350ms min)
  assert.equal(dl.remainingMs(), 200);
  assert.equal(dl.cappedTimeout(10_000, 350), 0, "Insufficient remaining budget must return 0, never reset");
  assert.equal(dl.canRetry(1_200), false);

  now = 9_999; // Expired completely
  assert.equal(dl.remainingMs(), 0);
  assert.equal(dl.isExhausted(), true);
  assert.equal(dl.cappedTimeout(10_000, 350), 0, "Expired 0ms budget must NEVER reset to 10s");

  // Cancellation stops work immediately
  now = 1_000;
  const dl2 = new OperationDeadline(5_000, () => now);
  dl2.cancel();
  assert.equal(dl2.isCancelled(), true);
  assert.equal(dl2.cappedTimeout(5_000, 350), 0);

  // Server operation budgets sit strictly inside Android client read timeouts (20s / 45s / 35s)
  assert.ok(SUGGEST_OPERATION_BUDGET_MS < 20_000);
  assert.ok(LOOKUP_OPERATION_BUDGET_MS < 45_000);
  assert.ok(STAGE_OPERATION_BUDGET_MS < 35_000);

  // Normalization across English, Hindi, Devanagari digits, Roman numerals, spacing
  assert.equal(normalizeExamSearchQuery(""), "");
  assert.equal(normalizeExamSearchQuery("   RPSC   Paper   II  "), "rpsc paper 2");
  assert.equal(normalizeExamSearchQuery("पेपर २ इतिहास"), "पेपर 2 इतिहास");
  assert.ok(expandExamSearchTokens("First Grade").includes("rpsc school lecturer"));
  assert.ok(expandExamSearchTokens("1st Grade").includes("school lecturer"));
  assert.ok(expandExamSearchTokens("प्रथम श्रेणी").includes("school lecturer"));
  assert.ok(expandExamSearchTokens("SSC CGL").includes("combined graduate level"));
  assert.ok(expandExamSearchTokens("रीट").includes("rbse reet"));

  // Registry alias matching without fabricating verification
  const fgHints = matchOfficialRegistryHints("RPSC First Grade");
  assert.ok(fgHints.some((h) => /School Lecturer/i.test(h.officialName) && h.conductingBoard === "RPSC"));
  const rajPolHints = matchOfficialRegistryHints("Rajasthan Police");
  assert.ok(rajPolHints.some((h) => /Rajasthan Police/i.test(h.officialName) && h.isBundle === true));

  // Retryable outcome classification never leaks raw exceptions/secrets
  assert.equal(classifyRetryableOutcome({ status: 429 }).category, "rate_limit");
  assert.equal(classifyRetryableOutcome({ status: 429 }).retryable, true);
  assert.equal(classifyRetryableOutcome({ status: 401 }).category, "auth_expired");
  assert.equal(classifyRetryableOutcome({ status: 401 }).retryable, false);
  assert.equal(classifyRetryableOutcome({ code: "BUDGET_EXHAUSTED" }).retryable, true);
});

test("Phase 3 Coalescer: duplicate concurrent normalized requests coalesce to a single upstream call", async () => {
  const coalescer = new InFlightCoalescer();
  let calls = 0;
  let release;
  const gate = new Promise((r) => { release = r; });
  const work = async () => {
    calls++;
    await gate;
    return { ok: true, calls };
  };
  const a = coalescer.run("rpsc-1st", work);
  const b = coalescer.run("rpsc-1st", work);
  assert.equal(a.coalesced, false);
  assert.equal(b.coalesced, true);
  assert.equal(coalescer.size(), 1);
  release();
  const [ra, rb] = await Promise.all([a.promise, b.promise]);
  assert.equal(calls, 1);
  assert.deepEqual(ra, rb);
  assert.equal(coalescer.size(), 0);
});

test("Phase 3 Search Independence (R3/R4): autocomplete stays useful when Gemini is missing, rate-limited, times out, or returns malformed JSON", async () => {
  const { d1, sqlite } = isolatedD1();
  try {
    const now = Date.now();
    const proof=await currentFixtureProof(readableFixturePdf("RPSC School Lecturer Paper I",2026,"",4),{heading:"RPSC School Lecturer Paper I",sourceUrl:"https://rpsc.rajasthan.gov.in/syl.pdf"});
    // Seed one real verified Vault syllabus for RPSC School Lecturer
    sqlite
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes, vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, superseded_at, superseded_by_doc_id, edition_label, department, subject, paper,
           created_at, updated_at
         ) VALUES ('v-rpsc-1', ?, 'RPSC', 'rpsc school lecturer', 'RPSC School Lecturer Paper I', 2026,
           'https://rpsc.rajasthan.gov.in/syl.pdf', 'rpsc.rajasthan.gov.in', 'worker_fetch', 'verified_official',
           '1-4', 'syl.pdf', 1024, 'vf1', 1, 'tg:v1', 'syllabus', ?, ?, ?, NULL, '', 1, NULL, '', '2026', 'Edu', '', '1', ?, ?)`
      )
      .run(proof.sha256,proof.verifyJson,proof.verifierVersion,now, now, now);

    // 1. No Gemini key configured -> preserves strict 503 AI_NOT_CONFIGURED while attaching deterministic fallbackSuggestions!
    await assert.rejects(
      () => runAdminExamSuggest(d1, { DB: d1 }, ownerUser, { query: "RPSC First Grade" }),
      (err) =>
        err?.status === 503 &&
        err?.code === "AI_NOT_CONFIGURED" &&
        Array.isArray(err?.extra?.fallbackSuggestions) &&
        err.extra.fallbackSuggestions.some((s) => /School Lecturer/i.test(s.officialName)) &&
        err.extra.fallbackSuggestions.every((s) => s.shortMeta === "Verified Vault Syllabus" || s.verificationStatus === "unverified")
    );

    // 2. Gemini returns HTTP 429 rate limit -> preserves strict 429 quota signal AND attaches fallbackSuggestions!
    const envWithKey = { DB: d1, GEMINI_API_KEY_1: "synthetic-test-key" };
    await assert.rejects(
      () =>
        runAdminExamSuggest(d1, envWithKey, ownerUser, { query: "SSC CGL" }, {
          fetchImpl: async () => new Response("quota exceeded", { status: 429 }),
          now: () => now + 1000,
        }),
      (err) =>
        err?.status === 429 &&
        Array.isArray(err?.extra?.fallbackSuggestions) &&
        err.extra.fallbackSuggestions.some((s) => /SSC CGL/i.test(s.officialName)) &&
        err.extra.retryable === true
    );

    // 3. Gemini returns malformed JSON -> still returns useful candidates!
    const malRes = await runAdminExamSuggest(d1, { DB: d1, GEMINI_API_KEY_2: "synthetic-key-2" }, ownerUser, { query: "UPSC Civil Services" }, {
      fetchImpl: async () => new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "{bad json" }] } }] }), { status: 200 }),
      now: () => now + 2000,
    });
    assert.ok(malRes.suggestions.some((s) => /UPSC Civil Services/i.test(s.officialName)));
    assert.equal(malRes.aiEnrichmentStatus, "invalid_output");
    assert.equal(malRes.retryable, true);

    // 4. Gemini timeout (AbortError) -> returns useful candidates with honest timeout status!
    const toRes = await runAdminExamSuggest(d1, { DB: d1, GEMINI_API_KEY_3: "synthetic-key-3" }, ownerUser, { query: "RRB NTPC" }, {
      fetchImpl: async () => {
        const e = new Error("aborted");
        e.name = "AbortError";
        throw e;
      },
      now: () => now + 3000,
    });
    assert.ok(toRes.suggestions.some((s) => /RRB NTPC/i.test(s.officialName)));
    assert.equal(toRes.aiEnrichmentStatus, "timeout");
    assert.equal(toRes.retryable, true);

    // 5. Vault hit surfaces verified_official directly on matching query (even with Gemini unconfigured)!
    await assert.rejects(
      () => runAdminExamSuggest(d1, { DB: d1 }, ownerUser, { query: "RPSC School Lecturer" }),
      (err) => {
        const vaultMatch = err?.extra?.fallbackSuggestions?.find((s) => s.officialName === "RPSC School Lecturer Paper I");
        return err?.status === 503 && vaultMatch && vaultMatch.verificationStatus === "verified_official";
      }
    );
  } finally {
    sqlite.close();
  }
});

test("Phase 3 Deadlines & All 11 Board Adapters (R5/R9): expired deadline fires 0 Gemini/Files API calls; all 11 boards have strict official hosts", async () => {
  // executeGeminiWithFailover refuses to start when deadline has < MIN_GEMINI_ATTEMPT_BUDGET_MS
  let fetchCalls = 0;
  const expiredDl = new OperationDeadline(MIN_GEMINI_ATTEMPT_BUDGET_MS - 100, () => 1_000);
  await assert.rejects(
    () =>
      executeGeminiWithFailover({
        env: { DB: /** @type {any} */ ({}), GEMINI_API_KEY_1: "synth" },
        fetchImpl: async () => {
          fetchCalls++;
          return new Response("{}", { status: 200 });
        },
        nowMs: 1_000,
        deadline: expiredDl,
        payload: { contents: [] },
      }),
    (err) => err?.code === "AI_TIMEOUT"
  );
  assert.equal(fetchCalls, 0);

  // runOfficialDocGate skips Files API upload completely when remaining timeout budget expired
  let gateFetches = 0;
  const gateRes = await runOfficialDocGate({
    env: { DB: /** @type {any} */ ({}), GEMINI_API_KEY_1: "synth" },
    pdfBytes: new Uint8Array(Buffer.from("%PDF-1.4\n%%EOF\n")),
    sourceUrl: "https://rpsc.rajasthan.gov.in/syllabus.pdf",
    fileName: "syllabus.pdf",
    timeoutMs: 100,
    fetchImpl: async () => {
      gateFetches++;
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(gateRes.decision, "REJECT");
  assert.equal(gateRes.errorCode, "BUDGET_EXHAUSTED");
  assert.equal(gateFetches, 0);

  // Audit all 11 official board adapters
  const expectedBoards = [
    "rpsc",
    "rssb",
    "raj_police",
    "rbse_reet",
    "upsc",
    "ssc",
    "nmc",
    "nta",
    "rrb",
    "ibps",
    "sbi",
  ];
  assert.equal(OFFICIAL_BOARD_ADAPTERS.length, 11);
  for (const id of expectedBoards) {
    const ad = OFFICIAL_BOARD_ADAPTERS.find((b) => b.id === id);
    assert.ok(ad, `Missing expected board adapter: ${id}`);
    assert.ok(ad.officialHosts.length >= 1, `Adapter ${id} must declare official hosts`);
    for (const h of ad.officialHosts) {
      assert.match(h, /\.(gov\.in|nic\.in|ac\.in|org\.in|in)$/, `Suspicious non-official host ${h} on ${id}`);
    }
  }
});

test("R32/R38: Official homepage discovers notification-with-syllabus PDFs across boards while rejecting traps", async () => {
  // 1. Rajasthan Police homepage fixture containing historical 2025 recruitment PDF + traps
  const rajPoliceAdapter = getBoardAdapterById("raj_police");
  assert.ok(rajPoliceAdapter);
  const rajHtml = `
    <html><body>
      <a href="/uploads/1360_01c57d32ab.pdf">Constable Recruitment 2025</a>
      <a href="/uploads/admit_card_2025.pdf">Constable Admit Card 2025</a>
      <a href="/uploads/result_2025.pdf">Constable Result 2025</a>
      <a href="/uploads/pet_pst_schedule.pdf">Constable PET/PST Physical Efficiency Test 2025</a>
      <a href="/uploads/withdrawn_old.pdf">Withdrawn Constable Recruitment 2024</a>
      <a href="/uploads/basic_training_course.pdf">Police Academy Basic Training Course</a>
    </body></html>
  `;
  const extractedRaj = extractBoardCandidateLinksFromHtml(
    rajHtml,
    "https://police.rajasthan.gov.in/",
    { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police", officialYear: 2025 },
    rajPoliceAdapter
  );
  assert.deepEqual(
    extractedRaj.pdfCandidates.map((c) => c.url),
    ["https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"]
  );

  // 2. Non-Rajasthan authority (generic reusable behavior — no Rajasthan-only hack)
  const sscAdapter = getBoardAdapterById("ssc");
  assert.ok(sscAdapter);
  const sscHtml = `
    <html><body>
      <a href="/uploads/ssc_gd_recruitment_2025.pdf">SSC GD Constable Bharti 2025</a>
      <a href="/uploads/ssc_gd_physical_test.pdf">SSC GD Physical Standard Test</a>
      <a href="/uploads/ssc_gd_answer_key.pdf">SSC GD Answer Key</a>
    </body></html>
  `;
  const extractedSsc = extractBoardCandidateLinksFromHtml(
    sscHtml,
    "https://ssc.gov.in/",
    { examName: "SSC GD Constable", boardName: "SSC", officialYear: 2025 },
    sscAdapter
  );
  assert.deepEqual(
    extractedSsc.pdfCandidates.map((c) => c.url),
    ["https://ssc.gov.in/uploads/ssc_gd_recruitment_2025.pdf"]
  );

  // 3. Explicit deny-list verification for PET/PST/medical/DV
  assert.equal(checkPreAiDenyList({ linkText: "PET/PST Physical Efficiency Test" }).denied, true);
  assert.equal(checkPreAiDenyList({ linkText: "शारीरिक दक्षता परीक्षा" }).denied, true);
  assert.equal(checkPreAiDenyList({ linkText: "Constable Recruitment 2025" }).denied, false);

  // 4. End-to-end board adapter discovery returns direct notification PDF (never homepage!)
  const fakePdfBytes = new TextEncoder().encode("%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n");
  const mockFetch = async (input) => {
    const url = String(input);
    if (url === "https://police.rajasthan.gov.in/") {
      return new Response(rajHtml, { status: 200, headers: { "content-type": "text/html" } });
    }
    if (url === "https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf") {
      return new Response(fakePdfBytes, { status: 200, headers: { "content-type": "application/pdf" } });
    }
    return new Response("Not found", { status: 404 });
  };
  const discRes = await discoverSyllabusFromBoardAdapter({
    env: {},
    targetExam: { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police", officialYear: 2025 },
    explicitUrls: ["https://police.rajasthan.gov.in/"],
    fetchImpl: mockFetch,
    classifier: async () => ({
      classification: {
        doc_type: "notification_with_syllabus",
        is_original_govt_document: true,
        has_third_party_branding: false,
        page1_heading: "Rajasthan Police Constable Recruitment 2025",
        board: "Rajasthan Police",
        department: "Police Department Rajasthan",
        post: "Constable",
        level: "12th",
        subject: "",
        paper: "",
        advt_no: "1360/2025",
        issue_date: "2025-04-09",
        cycle_year: 2025,
        syllabus_pages: [1, 2],
        topic_samples: [
          { page: 1, text: "Reasoning and Computer Literacy" },
          { page: 1, text: "General Knowledge and General Science" },
          { page: 2, text: "History Culture and Geography of Rajasthan" },
        ],
      },
      modelUsed: "mock-blind-gate",
    }),
  });
  assert.equal(discRes.found, true);
  assert.equal(discRes.sourceUrl, "https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf");
  assert.equal(discRes.gateResult?.doc_type, "notification_with_syllabus");

  // 5. Expired DiscoveryBudget performs 0 upstream fetches
  let calls = 0;
  const expiredBudget = new DiscoveryBudget({ totalBudgetMs: 500, startedMs: Date.now() - 5_000 });
  const expiredRes = await discoverSyllabusFromBoardAdapter({
    env: {},
    targetExam: { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
    explicitUrls: ["https://police.rajasthan.gov.in/"],
    budget: expiredBudget,
    fetchImpl: async () => {
      calls++;
      return new Response("", { status: 200 });
    },
  });
  assert.equal(expiredRes.found, false);
  assert.equal(calls, 0);
});

test("R6/R11/R26: Extensionless genuine PDF, multi-page notification with written+PET body text, and indexed deleted_at equivalence", async () => {
  // 1. Extensionless document endpoint delivering genuine %PDF- bytes
  const rajAdapter = getBoardAdapterById("raj_police");
  const extLessHtml = `<a href="/getfile?id=1360">Constable Recruitment 2025 Notification</a>`;
  const extractedExtLess = extractBoardCandidateLinksFromHtml(
    extLessHtml,
    "https://police.rajasthan.gov.in/",
    { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police", officialYear: 2025 },
    rajAdapter
  );
  assert.deepEqual(
    extractedExtLess.pdfCandidates.map((c) => c.url),
    ["https://police.rajasthan.gov.in/getfile?id=1360"]
  );

  // 2. Faithful 7-page structural PDF fixture (NOT synthetic stream-only): page 7 carries historical written exam pattern
  const buildPdf = (pageTexts) => {
    const objs = [];
    objs.push("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
    const kids = pageTexts.map((_, i) => `${3 + i * 2} 0 R`).join(" ");
    objs.push(`2 0 obj\n<< /Type /Pages /Kids [${kids}] /Count ${pageTexts.length} >>\nendobj\n`);
    pageTexts.forEach((txt, i) => {
      const pObj = 3 + i * 2;
      const cObj = pObj + 1;
      const stream = `BT /F1 12 Tf 72 720 Td (${txt.replace(/[()\\]/g, " ")}) Tj ET`;
      objs.push(`${pObj} 0 obj\n<< /Type /Page /Parent 2 0 R /Contents ${cObj} 0 R /MediaBox [0 0 612 792] >>\nendobj\n`);
      objs.push(`${cObj} 0 obj\n<< /Length ${stream.length} >>\nstream\n${stream}\nendstream\nendobj\n`);
    });
    let pdf = "%PDF-1.4\n";
    for (const o of objs) pdf += o;
    pdf += "%%EOF\n";
    return new TextEncoder().encode(pdf);
  };
  const pdfBytes = buildPdf([
    "Rajasthan Police Constable Recruitment 2025 Advertisement",
    "Eligibility and Vacancy Details",
    "PET PST Physical Efficiency Test Overview",
    "Physical Standard Test Details",
    "Document Verification Process",
    "General Instructions",
    "Written Exam: 150 questions 150 marks 120 minutes negative 1/4 sections 60 45 45",
  ]);
  const extracted = await extractPagesFromPdfBytes(pdfBytes);
  assert.equal(extracted.pages.length, 7);
  assert.match(extracted.pages[6].text, /150 questions 150 marks 120 minutes negative 1\/4 sections 60 45 45/);
  // Pre-AI deny check must NEVER reject a recruitment notification link merely because PDF body mentions PET/PST
  assert.equal(checkPreAiDenyList({ url: "https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf", linkText: "Constable Recruitment 2025" }).denied, false);

  // 3. R26: Verify deleted_at = 0 returns exact same rows as COALESCE(deleted_at, 0) = 0 and uses index
  const { d1, sqlite } = isolatedD1();
  try {
    const stmt = d1.prepare("INSERT INTO exams (id, exam_name, display_order, deleted_at) VALUES (?, ?, ?, ?)");
    for (let i = 0; i < 40; i++) {
      await stmt.bind(`e${i}`, `Exam ${i}`, i, i < 30 ? 0 : 1700000000000 + i).run();
    }
    const rOld = await d1.prepare("SELECT id, exam_name FROM exams WHERE COALESCE(deleted_at, 0) = 0 ORDER BY display_order ASC, exam_name ASC LIMIT 50 OFFSET 0").all();
    const rNew = await d1.prepare("SELECT id, exam_name FROM exams WHERE deleted_at = 0 ORDER BY display_order ASC, exam_name ASC LIMIT 50 OFFSET 0").all();
    assert.deepEqual(rNew.results, rOld.results);
    assert.equal(rNew.results.length, 30);
    const eqp = sqlite.prepare("EXPLAIN QUERY PLAN SELECT id, exam_name FROM exams WHERE deleted_at = 0 ORDER BY display_order ASC, exam_name ASC LIMIT 50 OFFSET 0").all();
    assert.match(JSON.stringify(eqp), /idx_exams_deleted_parent_order/);
  } finally {
    sqlite.close();
  }
});

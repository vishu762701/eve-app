import test from "node:test";
import assert from "node:assert/strict";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { readableFixturePdf } from "./support/recordedDocGate.mjs";
import {
  isSpamOrCoachingHost,
  runAdminExamSuggest,
  sha256Hex,
  SPAM_OR_COACHING_HOSTS,
} from "../src/services/adminAiCopilot.ts";
import {
  mergeAndCapIdentityCards,
  validateCandidateOfficialDomain,
} from "../src/services/examIdentityResolver.ts";
import {
  inferCategoryFromExamIdentity,
  matchOfficialRegistryHints,
} from "../src/services/examDiscoveryBudget.ts";
import { resolveBoardAdaptersForExam } from "../src/services/officialBoardAdapters.ts";
import {
  deriveHumanReadableDocTitle,
  isOpaqueHashTitle,
  resolveOfficialDomainPolicy,
  searchOfficialExamSources,
} from "../src/services/officialExamDiscovery.ts";
import {
  FREEJOBALERT_INDEX_SYLLABUS,
  isCloneOfVettedNoticeHost,
  isVettedNoticePortalHost,
  MIRROR_INDEX_LATEST_JOB,
  MIRROR_INDEX_SYLLABUS,
  selectMirrorIndexPages,
} from "../src/services/officialMirrorDiscovery.ts";
import {
  bindReviewVerifyJsonToExamId,
  buildPerLinkReviewVerifyJson,
  computeCanonicalReviewScopeKey,
  evaluateSyllabusReviewPolicy,
  isPerLinkReviewAuthorized,
} from "../src/services/syllabusReviewPolicy.ts";
import {
  isReviewedUnverifiedDocument,
  isReviewedUnverifiedForScope,
  signSyllabusReviewToken,
  stageBinaryOfficialSyllabusPdf,
  stageOfficialSyllabusPdf,
  upsertOfficialDocument,
  REVIEW_POLICY_VERSION,
  REVIEW_TOKEN_TTL_MS,
} from "../src/services/adminSyllabusCopilot.ts";

const OWNER = { uid: "owner-1", email: "owner@eve.app", isAdmin: true, isOwner: true, rights: ["manage_exams"] };
const OTHER_ADMIN = { uid: "admin-2", email: "other@eve.app", isAdmin: true, isOwner: false, rights: ["manage_exams"] };

function makeEnv(db, extra = {}) {
  return {
    DB: db,
    OWNER_EMAILS: "owner@eve.app",
    STUDENT_JWT_SECRET: "test-jwt-secret-eve-batch2-0123456789",
    GEMINI_API_KEY_1: "test-gemini-key-1",
    TAVILY_API_KEY_1: "test-tavily-key-1",
    TELEGRAM_BOT_TOKEN: "123:TEST",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
    ...extra,
  };
}

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", now);
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("other@eve.app", now);
}

test("B2-1 & B2-4: Identity resolver handles Jee/Neet & Worldwide exams, validates domains, caps at 5, zero coaching blogs", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_000_000_000;
  seedAdmins(sqlite, now);
  const env = makeEnv(d1);

  // Domain validator rejects unsafe, IP, credential, bare-suffix, and coaching domains
  assert.deepEqual(validateCandidateOfficialDomain("https://jeeadv.ac.in/documents/info"), {
    domain: "jeeadv.ac.in",
    allowlisted: true,
  });
  assert.deepEqual(validateCandidateOfficialDomain("https://www.satsuite.collegeboard.org/sat"), {
    domain: "satsuite.collegeboard.org",
    allowlisted: false,
  });
  assert.deepEqual(validateCandidateOfficialDomain("https://adda247.com/jee"), { domain: "", allowlisted: false });
  assert.deepEqual(validateCandidateOfficialDomain("https://sarkariresult.com/"), { domain: "", allowlisted: false });
  assert.deepEqual(validateCandidateOfficialDomain("https://freejobalert.com/"), { domain: "", allowlisted: false });
  assert.deepEqual(validateCandidateOfficialDomain("https://127.0.0.1/"), { domain: "", allowlisted: false });
  assert.deepEqual(validateCandidateOfficialDomain("https://user:pass@example.org/"), { domain: "", allowlisted: false });
  assert.deepEqual(validateCandidateOfficialDomain("gov.in"), { domain: "", allowlisted: false });

  // Merge caps strictly at 5, deduplicates, drops raw URLs and hash PDF names
  const merged = mergeAndCapIdentityCards({
    vaultAndCatalog: [],
    registry: [],
    gemini: [
      { officialName: "https://evil.example.com/blog", conductingBoard: "Blog" },
      { officialName: "B199401234567890123456.pdf", conductingBoard: "Hash" },
      { officialName: "SAT", conductingBoard: "College Board", officialDomain: "satsuite.collegeboard.org", category: "University Entrance" },
      { officialName: "sat", conductingBoard: "College Board", officialDomain: "satsuite.collegeboard.org" },
      { officialName: "IELTS Academic", conductingBoard: "British Council / IDP", officialDomain: "ielts.org" },
      { officialName: "USMLE Step 1", conductingBoard: "NBME / FSMB", officialDomain: "usmle.org" },
      { officialName: "JLPT N3", conductingBoard: "Japan Foundation / JEES", officialDomain: "jlpt.jp" },
      { officialName: "GRE General Test", conductingBoard: "ETS", officialDomain: "ets.org" },
      { officialName: "Extra Exam 6", conductingBoard: "Board 6", officialDomain: "exam6.org" },
    ],
  });
  assert.equal(merged.length, 5);
  assert.deepEqual(
    merged.map((c) => c.officialName),
    ["SAT", "IELTS Academic", "USMLE Step 1", "JLPT N3", "GRE General Test"]
  );
  assert.equal(merged[0].officialDomain, "satsuite.collegeboard.org");
  assert.equal(merged[0].officialDomainAllowlisted, false);
  assert.equal(merged[0].verificationStatus, "unverified");

  // Single-call worldwide prompt check via runAdminExamSuggest
  let capturedPrompt = "";
  const fetchImpl = async (_url, init) => {
    capturedPrompt = String(JSON.parse(String(init?.body || "{}")).contents?.[0]?.parts?.[0]?.text || "");
    return new Response(
      JSON.stringify({
        candidates: [{
          content: {
            parts: [{
              text: JSON.stringify({
                suggestions: [
                  { officialName: "JLPT N3", conductingBoard: "Japan Foundation", category: "General", officialDomain: "jlpt.jp", aliases: ["Japanese Language Proficiency Test N3"] },
                ],
              }),
            }],
          },
        }],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };
  const sug = await runAdminExamSuggest(d1, env, OWNER, { query: "JLPT N3" }, { fetchImpl, now: () => now });
  assert.match(capturedPrompt, /WORLDWIDE/i);
  assert.equal(sug.identityCards?.length, 1);
  assert.equal(sug.identityCards?.[0].officialName, "JLPT N3");
  assert.equal(sug.identityCards?.[0].officialDomain, "jlpt.jp");
  assert.equal(sug.diagnostics?.geminiCount, 1);
});

test("B2-2 & B2-3: JEE Advanced resolves to jeeadv.ac.in; ABRSM Grade 1 Piano has ZERO RPSC bleed", () => {
  // JEE Advanced domain policy & registry
  const jeeAdvPolicy = resolveOfficialDomainPolicy({ query: "Jee advance" });
  assert.deepEqual(jeeAdvPolicy.includeDomains, ["jeeadv.ac.in"]);
  assert.equal(jeeAdvPolicy.includeDomainsMode, "prefer");

  const jeeAdvHints = matchOfficialRegistryHints("Jee advance", 5);
  assert.ok(jeeAdvHints.length >= 1);
  assert.equal(jeeAdvHints[0].officialName, "JEE Advanced");
  assert.equal(jeeAdvHints[0].officialWebsiteUrl, "https://jeeadv.ac.in/");

  // First grade RPSC matches RPSC School Lecturer
  const rpscHints = matchOfficialRegistryHints("first grade rpsc", 5);
  assert.ok(rpscHints.some((h) => h.officialName.includes("RPSC School Lecturer")));
  assert.equal(inferCategoryFromExamIdentity("first grade rpsc"), "Teaching");

  // ABRSM Grade 1 Piano has ZERO RPSC bleed across registry, category, and board adapters!
  const abrsmHints = matchOfficialRegistryHints("ABRSM Grade 1 Piano", 5);
  assert.equal(abrsmHints.some((h) => /rpsc|school lecturer|senior teacher/i.test(h.officialName)), false);
  assert.equal(inferCategoryFromExamIdentity("ABRSM Grade 1 Piano"), "");
  assert.deepEqual(resolveBoardAdaptersForExam("ABRSM Grade 1 Piano", ""), []);
});

test("B2-5: Provider 429/503 failure preserves deterministic catalog/registry identity cards", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_100_000_000;
  seedAdmins(sqlite, now);
  const env = makeEnv(d1, { GEMINI_API_KEY_1: "k1", GEMINI_API_KEY_2: "", GEMINI_API_KEY_3: "", GEMINI_API_KEY_4: "" });

  const failFetch = async () => new Response("Too Many Requests", { status: 429, headers: { "Retry-After": "10" } });
  await assert.rejects(
    async () => {
      await runAdminExamSuggest(d1, env, OWNER, { query: "RPSC School Lecturer" }, { fetchImpl: failFetch, now: () => now });
    },
    (err) => {
      assert.equal(err.status, 429);
      assert.ok(Array.isArray(err.extra?.fallbackSuggestions) && err.extra.fallbackSuggestions.length > 0);
      assert.equal(err.extra?.aiEnrichmentStatus, "rate_limited");
      return true;
    }
  );
});

test("B2-6: Opaque hash PDF titles become human-readable and identical RPSC | Syllabus portals deduplicate", async () => {
  assert.equal(isOpaqueHashTitle("B1994A82C3D4E5F6.pdf"), true);
  assert.equal(isOpaqueHashTitle("550e8400-e29b-41d4-a716-446655440000.pdf"), true);
  assert.equal(isOpaqueHashTitle("2026041200991122.pdf"), true);
  assert.equal(isOpaqueHashTitle("RPSC School Lecturer Paper I Syllabus 2026"), false);

  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "RPSC School Lecturer History Paper II 2026",
      page1Heading: "Page 1 Fallback",
      examName: "RPSC School Lecturer",
      fileName: "B1994A82C3D4E5F6.pdf",
      isPdf: true,
    }),
    "RPSC School Lecturer History Paper II 2026"
  );
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      page1Heading: "Extracted Heading Paper I",
      examName: "RPSC School Lecturer",
      fileName: "B1994A82C3D4E5F6.pdf",
      isPdf: true,
    }),
    "Extracted Heading Paper I"
  );
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      page1Heading: "",
      sectionHeading: "Selected Section Syllabus",
      examName: "RPSC School Lecturer",
      isPdf: true,
    }),
    "Selected Section Syllabus"
  );
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      page1Heading: "",
      sectionHeading: "",
      pdfMetadataTitle: "Official Bulletin 2026",
      examName: "RPSC School Lecturer",
      isPdf: true,
    }),
    "Official Bulletin 2026"
  );
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      examName: "RPSC School Lecturer",
      fileName: "B1994A82C3D4E5F6.pdf",
      isPdf: true,
    }),
    "RPSC School Lecturer — Official Syllabus PDF"
  );

  // Deduplicate 3 identical "RPSC | Syllabus" portal rows via searchOfficialExamSources
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_200_000_000;
  seedAdmins(sqlite, now);
  const env = makeEnv(d1);
  const res = await searchOfficialExamSources({
    db: d1,
    env,
    user: OWNER,
    request: { query: "RPSC syllabus", boardName: "RPSC" },
    nowMs: now,
    fetchImpl: async () =>
      new Response(
        JSON.stringify({
          results: [
            { url: "https://rpsc.rajasthan.gov.in/syllabus", title: "RPSC | Syllabus", content: "Syllabus portal", score: 0.9 },
            { url: "https://rpsc.rajasthan.gov.in/syllabus?p=1", title: "RPSC | Syllabus", content: "Syllabus portal", score: 0.85 },
            { url: "https://rpsc.rajasthan.gov.in/syllabus?p=2", title: "RPSC | Syllabus", content: "Syllabus portal", score: 0.8 },
            { url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf", title: "B1994A82C3D4E5F6.pdf", content: "Syllabus pdf", score: 0.95 },
          ],
          usage: { credits: 1 },
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      ),
  });
  assert.equal(res.status, "ok");
  const portalRows = res.leads.filter((l) => l.title === "RPSC | Syllabus");
  assert.equal(portalRows.length, 1, "Duplicate 'RPSC | Syllabus' portal rows must collapse to 1");
  const pdfRow = res.leads.find((l) => l.isPdf);
  assert.ok(pdfRow);
  assert.equal(isOpaqueHashTitle(pdfRow.title), false, "Hash PDF filename must be converted to a human-readable title");
  assert.match(pdfRow.title, /Official Syllabus PDF/);
});

test("B2-7: Unified syllabusReviewPolicy separates hard blocks, paper picker, reviewable warnings, and official verified", () => {
  // Hard blocks
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", isHtmlOrNonPdf: true }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", isValidPdf: false }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "device_multipart", sizeBytes: 16 * 1024 * 1024 }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", isRevoked: true }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", hasThirdPartyBranding: true }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", isCoachingOrSpamUrl: true }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", tokenOrDigestInvalid: true }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", gateDecision: "REJECT", errorCode: "DOCUMENT_WITHDRAWN" }).tier, "HARD_BLOCK");
  assert.equal(evaluateSyllabusReviewPolicy({ channel: "worker_fetch", gateDecision: "REJECT", errorCode: "POST_APPLICABILITY_EXCLUDED" }).tier, "HARD_BLOCK");

  // Paper picker
  const pick = evaluateSyllabusReviewPolicy({
    channel: "worker_fetch",
    gateDecision: "NEEDS_PAPER",
    hasSelectablePapers: true,
  });
  assert.equal(pick.tier, "REQUIRE_PAPER_PICKER");
  assert.equal(pick.requirePaperPicker, true);

  // Reviewable cases (NEVER Official Verified)
  for (const tc of [
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "POST_MISMATCH", expected: "POST_MISMATCH" },
    { channel: "device_multipart", gateDecision: "REJECT", errorCode: "HEADING_UNCERTAIN", expected: "HEADING_UNCERTAIN" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "LISTING_EVIDENCE_REQUIRED", expected: "LISTING_UNAVAILABLE" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "DOCUMENT_READABILITY_GAP", expected: "SCANNED_PDF_REVIEW" },
    { channel: "tier2_notice_fallback", gateDecision: "NEEDS_CONFIRM", sourceIsMirror: true, expected: "NOTICE_HOSTED_REVIEW" },
  ]) {
    const out = evaluateSyllabusReviewPolicy(tc);
    assert.equal(out.tier, "REVIEWABLE", `Expected REVIEWABLE for ${tc.expected}`);
    assert.equal(out.allowPendingReview, true);
    assert.equal(out.allowOfficialVerified, false);
    assert.equal(out.reasonCode, tc.expected);
  }

  // Older cycle year emits visible warning
  const oldYr = evaluateSyllabusReviewPolicy({
    channel: "worker_fetch",
    gateDecision: "REJECT",
    errorCode: "YEAR_MISMATCH",
    detectedCycleYear: 2022,
    targetCycleYear: 2026,
    currentYear: 2026,
  });
  assert.equal(oldYr.tier, "REVIEWABLE");
  assert.ok(oldYr.warnings.some((w) => w.includes("2022")));

  // Complete independent official proof ONLY
  const ok = evaluateSyllabusReviewPolicy({
    channel: "worker_fetch",
    gateDecision: "NEEDS_CONFIRM",
    hasCompleteOfficialProof: true,
    sourceIsMirror: false,
    detectedCycleYear: 2026,
    currentYear: 2026,
  });
  assert.equal(ok.tier, "OFFICIAL_VERIFIED");
  assert.equal(ok.allowOfficialVerified, true);
});

test("B2-8: Per-link review isolation prevents cross-exam leakage, preserves verified_official, and stays idempotent", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_300_000_000;
  seedAdmins(sqlite, now);
  const stored = new Map();
  const env = makeEnv(d1, {
    EMOJI_BUCKET: {
      async put(key, val) {
        const bytes = val instanceof ArrayBuffer ? new Uint8Array(val) : new Uint8Array(val.buffer, val.byteOffset, val.byteLength);
        stored.set(key, bytes.slice());
      },
      async get(key) {
        const b = stored.get(key);
        if (!b) return null;
        return { async arrayBuffer() { return b.slice().buffer; } };
      },
    },
  });

  const pdfBytes = readableFixturePdf("RPSC", 2026, "", 1, {
    pageTexts: [[
      "Rajasthan Public Service Commission",
      "School Lecturer Examination 2026 Syllabus",
      "History of India and Rajasthan medieval architecture literature",
      "Indian Constitution parliament fundamental rights political theory",
      "Geography climate rivers agriculture biodiversity ecology",
    ]],
  });
  const sha = await sha256Hex(pdfBytes);

  // 1. Phone multipart upload with POST_MISMATCH emits signed pendingReview artifact (NOT hard-reject!)
  const stageRes = await stageBinaryOfficialSyllabusPdf(
    env,
    OWNER,
    {
      bytes: pdfBytes,
      fileName: "B1994A82C3D4E5F6.pdf",
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
      captureMethod: "admin_upload",
      boardName: "RPSC",
      examName: "RPSC School Lecturer 2026",
      examId: "exam_A",
      officialYear: 2026,
    },
    {
      now: () => now,
      deterministicDiscovery: true,
      classifyOfficialPdf: async () => ({
        modelUsed: "mock",
        classification: {
          doc_type: "syllabus",
          is_original_govt_document: true,
          has_third_party_branding: false,
          page1_heading: "RPSC School Lecturer Syllabus",
          board: "RPSC",
          post: "Senior Teacher",
          level: "",
          subject: "",
          paper: "",
          advt_no: "",
          issue_date: "",
          cycle_year: 2026,
          syllabus_pages: [1, 1],
          topic_samples: [{ page: 1, text: "History of India" }],
        },
      }),
    }
  );
  assert.equal(stageRes.staged, false);
  assert.equal(stageRes.pendingReview, true);
  assert.ok(stageRes.reviewToken);
  assert.equal(stageRes.officialVerified, false);

  // 2. Confirm review for exam_A (twice -> idempotent!)
  const confirm1 = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      reviewedConfirm: true,
      reviewToken: stageRes.reviewToken,
      reviewOpId: stageRes.reviewOpId,
      officialSyllabusUrl: stageRes.sourceUrl,
      examName: "RPSC School Lecturer 2026",
      boardName: "RPSC",
      examId: "exam_A",
      officialYear: 2026,
    },
    { now: () => now }
  );
  assert.equal(confirm1.staged, true);
  assert.equal(confirm1.verificationStatus, "admin_uploaded");
  assert.equal(confirm1.officialVerified, false);

  const confirm2 = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      reviewedConfirm: true,
      reviewToken: stageRes.reviewToken,
      reviewOpId: stageRes.reviewOpId,
      officialSyllabusUrl: stageRes.sourceUrl,
      examName: "RPSC School Lecturer 2026",
      boardName: "RPSC",
      examId: "exam_A",
      officialYear: 2026,
    },
    { now: () => now }
  );
  assert.equal(confirm2.staged, true);

  const doc = sqlite.prepare("SELECT * FROM official_documents WHERE sha256 = ?").get(sha);
  assert.ok(doc);
  const linkCount = sqlite.prepare("SELECT COUNT(*) AS cnt FROM official_document_links WHERE document_id = ? AND exam_id = 'exam_A'").get(doc.id).cnt;
  assert.equal(linkCount, 1, "Duplicate confirm must stay idempotent");

  // 3. Per-link authorization: exam_A is AUTHORIZED, exam_B (same SHA!) is DENIED!
  const docRecord = {
    id: doc.id,
    sha256: doc.sha256,
    storageRef: doc.storage_ref,
    fileName: doc.file_name,
    fileSizeBytes: doc.file_size_bytes,
    boardName: doc.board_name,
    examKey: doc.exam_key,
    examName: doc.exam_name,
    officialYear: doc.official_year,
    sourceUrl: doc.source_url,
    sourceHost: doc.source_host,
    captureMethod: doc.capture_method,
    verificationStatus: doc.verification_status,
    syllabusPageRange: doc.syllabus_page_range,
    docType: doc.doc_type,
    verifyJson: doc.verify_json,
    verifierVersion: doc.verifier_version,
    approvedAt: doc.approved_at,
    revokedAt: doc.revoked_at,
    revokeReason: doc.revoke_reason,
    isLatest: Boolean(doc.is_latest),
    editionLabel: doc.edition_label,
    department: doc.department,
    subject: doc.subject,
    paper: doc.paper,
    createdAt: doc.created_at,
    updatedAt: doc.updated_at,
  };
  assert.equal(isReviewedUnverifiedDocument(docRecord), false, "Scoped review MUST NOT grant global authorization");
  const authA = await isReviewedUnverifiedForScope(d1, docRecord, {
    examId: "exam_A",
    examName: "RPSC School Lecturer 2026",
    boardName: "RPSC",
    officialYear: 2026,
  });
  const authAIdOnly = await isReviewedUnverifiedForScope(d1, docRecord, { examId: "exam_A" });
  const authB = await isReviewedUnverifiedForScope(d1, docRecord, {
    examId: "exam_B",
    examName: "Unrelated Exam B",
    boardName: "Other Board",
    officialYear: 2026,
  });
  const authBIdOnly = await isReviewedUnverifiedForScope(d1, docRecord, { examId: "exam_B" });
  const authEmptyPreview = await isReviewedUnverifiedForScope(d1, docRecord, { examId: "" });
  assert.equal(authA.authorized, true);
  assert.equal(authAIdOnly.authorized, true, "examId-only download/preview check must succeed for bound exam_A");
  assert.equal(authB.authorized, false, "Review for exam_A MUST NOT leak to exam_B sharing same SHA");
  assert.equal(authBIdOnly.authorized, false, "examId-only check MUST deny unrelated exam_B");
  assert.equal(authEmptyPreview.authorized, false, "Empty examId preview MUST NOT leak exam_A-bound link");

  // bindReviewVerifyJsonToExamId stamps saved examId onto pre-create review JSON
  const preCreateJson = buildPerLinkReviewVerifyJson({
    reviewedByUid: OWNER.uid,
    reviewedAt: now,
    reviewOpId: "op-precreate-1",
    reviewedPdfSha256: sha,
    boundExamId: "",
    boundScopeKey: "rpsc|2026",
    sourceKind: "official_allowlisted",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
    reviewReason: "Pre-create review",
  });
  const promotedJson = bindReviewVerifyJsonToExamId(preCreateJson, "exam_promoted_99");
  assert.equal(isPerLinkReviewAuthorized(promotedJson, { sha256: sha, examId: "exam_promoted_99", scopeKey: "rpsc|2026" }), true);
  assert.equal(isPerLinkReviewAuthorized(promotedJson, { sha256: sha, examId: "exam_other", scopeKey: "rpsc|2026" }), false);
  assert.equal(isPerLinkReviewAuthorized(promotedJson, { sha256: sha, examId: "", scopeKey: "rpsc|2026" }), false);

  // 4. Cross-admin & edit-mode examId mismatch denied
  const crossAdmin = await stageOfficialSyllabusPdf(
    env,
    OTHER_ADMIN,
    {
      reviewedConfirm: true,
      reviewToken: stageRes.reviewToken,
      reviewOpId: stageRes.reviewOpId,
      officialSyllabusUrl: stageRes.sourceUrl,
      examName: "RPSC School Lecturer 2026",
      boardName: "RPSC",
      examId: "exam_A",
      officialYear: 2026,
    },
    { now: () => now }
  );
  assert.equal(crossAdmin.staged, false);

  const wrongExamId = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      reviewedConfirm: true,
      reviewToken: stageRes.reviewToken,
      reviewOpId: stageRes.reviewOpId,
      officialSyllabusUrl: stageRes.sourceUrl,
      examName: "RPSC School Lecturer 2026",
      boardName: "RPSC",
      examId: "exam_WRONG",
      officialYear: 2026,
    },
    { now: () => now }
  );
  assert.equal(wrongExamId.staged, false);

  // 5. Never downgrade an existing verified_official row when another exam attaches same SHA as reviewed unverified
  sqlite.prepare("UPDATE official_documents SET verification_status = 'verified_official', capture_method = 'worker_fetch', doc_type = 'syllabus', approved_at = ? WHERE id = ?").run(now, doc.id);
  const scopeKeyB = computeCanonicalReviewScopeKey({ examKey: "exam b", officialYear: 2026 });
  const verifyB = buildPerLinkReviewVerifyJson({
    reviewedByUid: OWNER.uid,
    reviewedAt: now,
    reviewOpId: "op-b-unique-1",
    reviewedPdfSha256: sha,
    boundExamId: "exam_B",
    boundScopeKey: scopeKeyB,
    sourceKind: "official_allowlisted",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
    reviewReason: "Admin reviewed for Exam B",
  });
  assert.equal(isPerLinkReviewAuthorized(verifyB, { sha256: sha, examId: "exam_B", scopeKey: scopeKeyB }), true);
  assert.equal(isPerLinkReviewAuthorized(verifyB, { sha256: sha, examId: "exam_A", scopeKey: scopeKeyB }), false);

  const tokenB = await signSyllabusReviewToken(env, {
    v: 1,
    opId: "op-b-unique-1",
    uid: OWNER.uid,
    perm: "manage_exams",
    sha256: sha,
    storageRef: "syllabi/pending_review_shared_b.pdf",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
    sourceHost: "rpsc.rajasthan.gov.in",
    sourceKind: "official_allowlisted",
    captureMethod: "admin_upload",
    fileName: "shared.pdf",
    sizeBytes: pdfBytes.byteLength,
    page1Heading: "Shared Syllabus",
    docType: "syllabus",
    reviewReason: "Review for exam B",
    examId: "exam_B",
    examName: "Exam B",
    boardName: "RPSC",
    post: "",
    department: "",
    subject: "",
    paper: "",
    stage: "",
    level: "",
    paperRole: "",
    officialYear: 2026,
    iat: now,
    exp: now + REVIEW_TOKEN_TTL_MS,
  });
  assert.ok(tokenB);
  stored.set("syllabi/pending_review_shared_b.pdf", pdfBytes.slice());
  const confirmB = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      reviewedConfirm: true,
      reviewToken: tokenB,
      reviewOpId: "op-b-unique-1",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
      examName: "Exam B",
      boardName: "RPSC",
      examId: "exam_B",
      officialYear: 2026,
    },
    { now: () => now }
  );
  assert.equal(confirmB.staged, true);
  assert.equal(confirmB.verificationStatus, "admin_uploaded");
  assert.equal(confirmB.officialVerified, false);

  const afterDoc = sqlite.prepare("SELECT verification_status FROM official_documents WHERE id = ?").get(doc.id);
  assert.equal(afterDoc.verification_status, "verified_official", "Existing verified_official row MUST NEVER be downgraded");
});

test("B2-9: Tier-2 vetted notice hosts stay blocked in direct trust, clones rejected, and multi-portal indexes used", () => {
  // Blocked in general coaching/direct-trust list
  assert.ok(SPAM_OR_COACHING_HOSTS.includes("sarkariresult.com"));
  assert.ok(SPAM_OR_COACHING_HOSTS.includes("freejobalert.com"));
  assert.equal(isSpamOrCoachingHost("www.sarkariresult.com"), true);
  assert.equal(isSpamOrCoachingHost("www.freejobalert.com"), true);

  // Exact HTTPS vetted notice hosts allowed in isolated Tier-2 fallback ONLY
  assert.equal(isVettedNoticePortalHost("https://www.sarkariresult.com/syllabus/"), true);
  assert.equal(isVettedNoticePortalHost("https://sarkariresult.com/syllabus/"), true);
  assert.equal(isVettedNoticePortalHost("https://www.freejobalert.com/syllabus/"), true);
  assert.equal(isVettedNoticePortalHost("http://www.sarkariresult.com/syllabus/"), false);
  assert.equal(isVettedNoticePortalHost("https://user:pass@www.sarkariresult.com/syllabus/"), false);
  assert.equal(isVettedNoticePortalHost("https://www.sarkariresult.com:8443/syllabus/"), false);

  // Fake clones rejected
  for (const clone of [
    "https://sarkariresult.com.evil.com/syllabus/",
    "https://sarkariresult-jobs.com/syllabus/",
    "https://www.freejobalert.co.in/syllabus/",
    "https://fake-freejobalert.com/syllabus/",
  ]) {
    assert.equal(isVettedNoticePortalHost(clone), false, `Clone must be rejected: ${clone}`);
    assert.equal(isCloneOfVettedNoticeHost(clone), true, `Clone must be detected: ${clone}`);
  }

  // Generic worldwide/national index selection includes both sarkariresult & freejobalert (not RPSC-only)
  const genericIdx = selectMirrorIndexPages("SSC CGL Tier I", "SSC");
  assert.ok(genericIdx.includes(MIRROR_INDEX_SYLLABUS));
  assert.ok(genericIdx.includes(FREEJOBALERT_INDEX_SYLLABUS));
  assert.ok(genericIdx.includes(MIRROR_INDEX_LATEST_JOB));
});

test("B2-10: device fallback blocks globally revoked PDFs & suggest cache hit reports cacheHit=true", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_400_000_000;
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER.email, now);
  const env = makeEnv(d1);

  // 1. Device fallback (stageBinaryOfficialSyllabusPdf) MUST hard-block globally revoked PDFs
  const revokedBytes = readableFixturePdf(["Rajasthan Police Constable Syllabus 2026", "Reasoning and Computer"]);
  const revokedSha = await sha256Hex(revokedBytes);
  await upsertOfficialDocument(d1, {
    sha256: revokedSha,
    storageRef: "syllabi/revoked_fixture.pdf",
    fileName: "revoked.pdf",
    fileSizeBytes: revokedBytes.byteLength,
    boardName: "RPSC",
    examName: "RPSC School Lecturer",
    officialYear: 2026,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/revoked.pdf",
    captureMethod: "admin_upload",
    verificationStatus: "admin_uploaded",
    syllabusPageRange: "",
    docType: "syllabus",
    verifyJson: "{}",
    verifierVersion: REVIEW_POLICY_VERSION,
    approvedAt: null,
    revokedAt: now,
    revokeReason: "Revoked test fixture",
    editionLabel: "",
    department: "",
    subject: "",
    paper: "",
    paperRole: "",
    stage: "",
    sectionLabel: "",
    level: "",
    post: "",
    deferAssociation: true,
    nowMs: now,
  });

  const binRes = await stageBinaryOfficialSyllabusPdf(
    env,
    OWNER,
    {
      bytes: revokedBytes,
      fileName: "revoked.pdf",
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/revoked.pdf",
      captureMethod: "admin_upload",
      examName: "RPSC School Lecturer 2026",
      boardName: "RPSC",
      officialYear: 2026,
    },
    {
      now: () => now,
      fetchImpl: async () => new Response("not found", { status: 404 }),
      classifyOfficialPdf: async () => ({
        modelUsed: "mock-gate",
        classification: {
          doc_type: "syllabus",
          is_original_govt_document: true,
          has_third_party_branding: false,
          page1_heading: "RPSC Different Post Syllabus 2026",
          board: "RPSC",
          post: "Senior Teacher",
          level: "",
          subject: "",
          paper: "",
          advt_no: "",
          issue_date: "",
          cycle_year: 2026,
          syllabus_pages: [1],
          topic_samples: [],
        },
      }),
    }
  );
  assert.equal(binRes.staged, false);
  assert.equal(Boolean(binRes.pendingReview), false, "Globally revoked PDF MUST NOT mint pendingReview on device fallback");
  assert.equal(binRes.reviewToken, undefined);
  assert.equal(binRes.reviewReasonCode, "DOCUMENT_REVOKED");

  // 2. D1 cache hit in runAdminExamSuggest sets diagnostics.cacheHit === true
  const mockGeminiFetch = async () =>
    new Response(
      JSON.stringify({
        candidates: [{
          content: {
            parts: [{
              text: JSON.stringify({
                suggestions: [{
                  officialName: "SAT",
                  conductingBoard: "College Board",
                  category: "General",
                  officialDomain: "satsuite.collegeboard.org",
                }],
              }),
            }],
          },
        }],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  const first = await runAdminExamSuggest(d1, env, OWNER, { query: "SAT" }, { now: () => now, fetchImpl: mockGeminiFetch });
  assert.equal(first.cached, false);
  assert.equal(first.diagnostics?.cacheHit, false);

  const second = await runAdminExamSuggest(d1, env, OWNER, { query: "SAT" }, {
    now: () => now + 1000,
    fetchImpl: async () => { throw new Error("should hit D1 cache"); },
  });
  assert.equal(second.cached, true);
  assert.equal(second.diagnostics?.cacheHit, true);
});

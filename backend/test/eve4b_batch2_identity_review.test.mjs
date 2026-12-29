import test from "node:test";
import assert from "node:assert/strict";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { readableFixturePdf } from "./support/recordedDocGate.mjs";
import {
  isSpamOrCoachingHost,
  resetGeminiFailoverStateForTests,
  runAdminExamSuggest,
  sha256Hex,
  SPAM_OR_COACHING_HOSTS,
} from "../src/services/adminAiCopilot.ts";
import {
  collapseLatestApplicableCycles,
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
import { detectPosts, evaluateOfficialDocGate } from "../src/services/officialDocGate.ts";
import { extractScopedSyllabusOutline, verifyOfficialSyllabusText } from "../src/services/officialSyllabusVerification.ts";
import { discoverSyllabusFromBoardAdapter } from "../src/services/officialBoardAdapters.ts";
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

test("B2-5: Actual HTTP 429 and actual HTTP 503 preserve deterministic cards and surface sanitized diagnostics", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_100_000_000;
  seedAdmins(sqlite, now);
  const env = makeEnv(d1, { GEMINI_API_KEY_1: "k1", GEMINI_API_KEY_2: "", GEMINI_API_KEY_3: "", GEMINI_API_KEY_4: "" });

  // 1) Actual HTTP 429 -> preserves 429 + fallbackSuggestions + rate_limited
  const fail429Fetch = async () => new Response("Too Many Requests", { status: 429, headers: { "Retry-After": "10" } });
  await assert.rejects(
    async () => {
      await runAdminExamSuggest(d1, env, OWNER, { query: "RPSC School Lecturer" }, { fetchImpl: fail429Fetch, now: () => now });
    },
    (err) => {
      assert.equal(err.status, 429);
      assert.ok(Array.isArray(err.extra?.fallbackSuggestions) && err.extra.fallbackSuggestions.length > 0);
      assert.equal(err.extra?.aiEnrichmentStatus, "rate_limited");
      return true;
    }
  );

  // 2) Actual HTTP 503 AI_NOT_CONFIGURED (keys=0) -> preserves 503 + sanitized diagnostics (configuredKeyCount=0)
  const envNoKeys = makeEnv(d1, { GEMINI_API_KEY_1: "", GEMINI_API_KEY_2: "", GEMINI_API_KEY_3: "", GEMINI_API_KEY_4: "", TAVILY_API_KEY_1: "" });
  await assert.rejects(
    async () => {
      await runAdminExamSuggest(d1, envNoKeys, OWNER, { query: "RPSC School Lecturer" }, { fetchImpl: fail429Fetch, now: () => now });
    },
    (err) => {
      assert.equal(err.status, 503);
      assert.equal(err.code, "AI_NOT_CONFIGURED");
      assert.equal(err.extra?.configuredKeyCount, 0);
      assert.ok(Array.isArray(err.extra?.fallbackSuggestions) && err.extra.fallbackSuggestions.length > 0);
      assert.equal(err.extra?.aiEnrichmentStatus, "unavailable");
      return true;
    }
  );

  // 3) Actual upstream Gemini HTTP 503 (provider transient failure) -> degrades honestly to deterministic fallback
  //    with sanitized diagnostics.errorCode (never blankets over 503 auth/rate-limit errors)
  resetGeminiFailoverStateForTests();
  const fail503Fetch = async () => new Response("Service Unavailable", { status: 503 });
  const res503 = await runAdminExamSuggest(
    d1,
    env,
    OWNER,
    { query: "RPSC School Lecturer" },
    { fetchImpl: fail503Fetch, now: () => now + 60_000 }
  );
  assert.equal(res503.aiEnrichmentStatus, "unavailable");
  assert.ok(Array.isArray(res503.identityCards) && res503.identityCards.length > 0);
  assert.equal(res503.diagnostics?.fallbackAttempted, true);
  assert.equal(res503.diagnostics?.errorCode, "AI_PROVIDER_ERROR");
  assert.ok(!JSON.stringify(res503.diagnostics || {}).includes("k1"));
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
  // R4 (EVE-4B Batch 2.1): Never fabricate "<typedQuery> — Official Syllabus PDF" titles from user queries!
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      examName: "RPSC School Lecturer",
      fileName: "B1994A82C3D4E5F6.pdf",
      host: "rpsc.rajasthan.gov.in",
      isPdf: true,
    }),
    "PDF document (rpsc.rajasthan.gov.in)"
  );
  assert.equal(
    deriveHumanReadableDocTitle({
      listingTitle: "B1994A82C3D4E5F6.pdf",
      examName: "RPSC School Lecturer",
      fileName: "B1994A82C3D4E5F6.pdf",
      isPdf: true,
    }),
    "Unverified PDF document"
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
  assert.equal(isOpaqueHashTitle(pdfRow.title), false, "Hash PDF filename must not remain raw hash");
  assert.equal(pdfRow.title, "PDF document (rpsc.rajasthan.gov.in)");
  assert.equal(pdfRow.badgeLabel, "[Unverified PDF]", "Pre-verification search lead must NOT claim [Official PDF]");
  assert.doesNotMatch(pdfRow.title, /Official Syllabus PDF/, "Must never fabricate query-derived Official Syllabus PDF title");
});

test("B2-7: Fail-closed syllabusReviewPolicy hard-blocks wrong/training/mirror/web/unreadable/unknown codes", () => {
  // Hard blocks (safety & confirmed exclusions)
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

  // STRICT FAIL-CLOSED: EVERY non-verified error, training course, mirror, web, unreadable, and UNKNOWN code is HARD_BLOCK!
  for (const tc of [
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "DOC_TYPE_TRAINING_COURSE", expected: "DOC_TYPE_TRAINING_COURSE" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "POST_MISMATCH", expected: "WRONG_EXAM_OR_POST" },
    { channel: "device_multipart", gateDecision: "REJECT", errorCode: "HEADING_UNCERTAIN", expected: "PROOF_INCOMPLETE_OR_CONFLICTING" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "LISTING_EVIDENCE_REQUIRED", expected: "PROOF_INCOMPLETE_OR_CONFLICTING" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "DOCUMENT_READABILITY_GAP", expected: "UNSUPPORTED_OR_UNREADABLE_PDF" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "UNSUPPORTED_DOCUMENT", expected: "UNSUPPORTED_OR_UNREADABLE_PDF" },
    { channel: "worker_fetch", gateDecision: "REJECT", errorCode: "SOME_UNKNOWN_FUTURE_CODE", expected: "UNKNOWN_GATE_ERROR" },
    { channel: "tier2_notice_fallback", gateDecision: "NEEDS_CONFIRM", sourceIsMirror: true, expected: "SOURCE_NOT_VERIFIED" },
    { channel: "web_source", gateDecision: "NEEDS_CONFIRM", expected: "SOURCE_NOT_VERIFIED" },
    { channel: "device_multipart", gateDecision: "NEEDS_CONFIRM", expected: "PROOF_INCOMPLETE_OR_CONFLICTING" },
  ]) {
    const out = evaluateSyllabusReviewPolicy(tc);
    assert.equal(out.tier, "HARD_BLOCK", `Expected HARD_BLOCK for ${tc.errorCode || tc.channel}`);
    assert.equal(out.allowPendingReview, false);
    assert.equal(out.allowOfficialVerified, false);
    assert.equal(out.reasonCode, tc.expected);
  }

  // Older cycle year is hard-blocked (never downgraded to reviewable)
  const oldYr = evaluateSyllabusReviewPolicy({
    channel: "worker_fetch",
    gateDecision: "REJECT",
    errorCode: "YEAR_MISMATCH",
    detectedCycleYear: 2022,
    targetCycleYear: 2026,
    currentYear: 2026,
  });
  assert.equal(oldYr.tier, "HARD_BLOCK");
  assert.equal(oldYr.allowPendingReview, false);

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

  const mismatchPdfBytes = readableFixturePdf("RPSC", 2026, "", 1, {
    pageTexts: [[
      "Rajasthan Public Service Commission",
      "Senior Teacher Examination 2026 Syllabus",
      "History of India and Rajasthan medieval architecture literature",
      "Indian Constitution parliament fundamental rights political theory",
      "Geography climate rivers agriculture biodiversity ecology",
    ]],
  });

  // 1. Phone multipart upload with REAL POST_MISMATCH (Senior Teacher PDF vs School Lecturer exam)
  //    must be strictly HARD-BLOCKED (zero attachment, zero pendingReview popup!).
  const stageRes = await stageBinaryOfficialSyllabusPdf(
    env,
    OWNER,
    {
      bytes: mismatchPdfBytes,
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
          page1_heading: "RPSC Senior Teacher Syllabus",
          board: "RPSC",
          post: "Senior Teacher",
          level: "",
          subject: "",
          paper: "",
          advt_no: "",
          issue_date: "",
          cycle_year: 2026,
          syllabus_pages: [1, 1],
          topic_samples: [
            { page: 1, text: "History of India" },
            { page: 1, text: "Indian Constitution" },
            { page: 1, text: "Geography of Rajasthan" },
          ],
        },
      }),
    }
  );
  // 1. Mission 1 (R1): Manual binary upload is decoupled from runOfficialDocGate/evaluateSyllabusReviewPolicy
  //    so valid non-revoked PDFs stage safely as unverified admin_uploaded (never officialVerified=true).
  assert.equal(stageRes.staged, true);
  assert.equal(stageRes.verificationStatus, "admin_uploaded");
  assert.equal(stageRes.officialVerified, false);
  assert.equal(stageRes.captureMethod, "admin_upload");
  assert.equal(stageRes.discoveryStatus, "unverified_manual_attachment");

  // 2. Explicit signed reviewToken confirmation flow (historical/manual path) stays isolated & idempotent!
  const explicitTokenA = await signSyllabusReviewToken(env, {
    v: 1,
    opId: "op-a-explicit-1",
    uid: OWNER.uid,
    perm: "manage_exams",
    sha256: sha,
    storageRef: "syllabi/pending_review_explicit_a.pdf",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
    sourceHost: "rpsc.rajasthan.gov.in",
    sourceKind: "official_allowlisted",
    captureMethod: "admin_upload",
    fileName: "B1994A82C3D4E5F6.pdf",
    sizeBytes: pdfBytes.byteLength,
    page1Heading: "RPSC School Lecturer Syllabus",
    docType: "syllabus",
    reviewReason: "Explicit manual confirm fixture",
    examId: "exam_A",
    examName: "RPSC School Lecturer 2026",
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
  assert.ok(explicitTokenA);
  stored.set("syllabi/pending_review_explicit_a.pdf", pdfBytes.slice());
  const confirm1 = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      reviewedConfirm: true,
      reviewToken: explicitTokenA,
      reviewOpId: "op-a-explicit-1",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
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
      reviewToken: explicitTokenA,
      reviewOpId: "op-a-explicit-1",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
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
      reviewToken: explicitTokenA,
      reviewOpId: "op-a-explicit-1",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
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
      reviewToken: explicitTokenA,
      reviewOpId: "op-a-explicit-1",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/B1994A82C3D4E5F6.pdf",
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

test("B2.1-R9-1: EO/RO combined identity & Political Science Lecturer hard-rejected against SI and EO/RO", () => {
  for (const q of ["Rpsc eo/ro", "Rpsc eo", "Rpsc ro"]) {
    const hints = matchOfficialRegistryHints(q, 5);
    assert.ok(hints.length >= 1, `Expected EO/RO match for '${q}'`);
    assert.equal(hints[0].officialName, "RPSC Revenue Officer Grade-II & Executive Officer Grade-IV (EO/RO)");
    assert.equal(hints.some((h) => /School Lecturer|Senior Teacher|RAS|Sub Inspector/i.test(h.officialName)), false,
      `Shared 'rpsc' token must not boost unrelated exams for '${q}'`);
  }

  assert.deepEqual(detectPosts("LECTURER IN POLITICAL SCIENCE (SCHOOL EDUCATION)"), ["school_lecturer"]);
  assert.deepEqual(detectPosts("Revenue Officer Grade-II & Executive Officer Grade-IV (EO/RO)"), ["eo_ro"]);

  const polSciFixture = {
    doc_type: "syllabus",
    is_original_govt_document: true,
    has_third_party_branding: false,
    page1_heading: "RAJASTHAN PUBLIC SERVICE COMMISSION — LECTURER IN POLITICAL SCIENCE (SCHOOL EDUCATION) 2026",
    board: "RPSC",
    post: "",
    department: "School Education",
    level: "",
    subject: "Political Science",
    paper: "Paper II",
    advt_no: "",
    issue_date: "",
    cycle_year: 2026,
    syllabus_pages: [1, 1],
    topic_samples: [
      { page: 1, text: "Western Political Thought Plato Aristotle" },
      { page: 1, text: "Indian Constitution Fundamental Rights" },
      { page: 1, text: "International Relations Cold War" },
    ],
  };

  for (const target of [
    { examName: "Rajasthan Police Sub Inspector (SI)", boardName: "RPSC", post: "Sub Inspector" },
    { examName: "RPSC Revenue Officer Grade-II & Executive Officer Grade-IV (EO/RO)", boardName: "RPSC", post: "EO/RO" },
  ]) {
    const gate = evaluateOfficialDocGate(polSciFixture, target, {
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/polsci.pdf",
    });
    assert.equal(gate.decision, "REJECT");
    assert.equal(gate.errorCode, "POST_MISMATCH");
    const policy = evaluateSyllabusReviewPolicy({
      channel: "worker_fetch",
      gateDecision: gate.decision,
      errorCode: gate.errorCode,
      gateReason: gate.reason,
    });
    assert.equal(policy.tier, "HARD_BLOCK");
    assert.equal(policy.allowPendingReview, false);
  }
});

test("B2.1-R9-2: Basic training syllabus (bcsi-style) hard-rejected; legitimate recruitment notice preserved", async () => {
  const trainingPdf = readableFixturePdf("Rajasthan Police", 2009, "", 1, {
    pageTexts: [[
      "Rajasthan Police Academy Jaipur",
      "BASIC TRAINING SYLLABUS FOR SUB INSPECTOR 2009",
      "Indoor Subjects: Law, IPC, CrPC, Police Act",
      "Outdoor Training: Drill, Weapon Handling, Passing Out Parade",
      "Physical endurance and academy discipline sessions",
    ]],
  });
  const trainingVer = await verifyOfficialSyllabusText({
    pdfBytes: trainingPdf,
    sourceUrl: "https://police.rajasthan.gov.in/uploads/opaque_doc_1234.pdf",
    target: { examName: "Rajasthan Police Sub Inspector (SI)", boardName: "Rajasthan Police", post: "Sub Inspector" },
    listing: { url: "https://police.rajasthan.gov.in/syllabus", title: "Sub Inspector Training Curriculum 2009" },
  });
  assert.equal(trainingVer.approved, false);
  assert.equal(trainingVer.errorCode, "DOC_TYPE_TRAINING_COURSE");

  const policy = evaluateSyllabusReviewPolicy({
    channel: "worker_fetch",
    gateDecision: trainingVer.decision,
    errorCode: trainingVer.errorCode,
    gateReason: trainingVer.reason,
  });
  assert.equal(policy.tier, "HARD_BLOCK");
  assert.equal(policy.allowPendingReview, false);
});

test("B2.1-R9-3: JEE Main delegated cdnbbsr.s3waas.gov.in CDN verified ONLY via valid official listing + auto outline", async () => {
  const jeeMainPdf = readableFixturePdf("NTA", 2026, "", 1, {
    pageTexts: [[
      "National Testing Agency",
      "Syllabus for JEE (Main) Paper 1",
      "Physics and measurement dimensional analysis significant figures errors",
      "Kinematics straight line motion projectile motion relative velocity vectors",
      "Thermodynamics oscillations electrostatics optics semiconductors mechanics",
      "UNIT 1: Physics and Measurement",
      "Pattern of Question Paper:",
      "Maximum Marks 300 Duration 180 Minutes Negative Marking 1/4",
    ]],
  });

  // 1. Standalone delegated CDN PDF WITHOUT official listing MUST be HARD-REJECTED!
  const unbacked = await verifyOfficialSyllabusText({
    pdfBytes: jeeMainPdf,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/syllabus.pdf",
    target: { examName: "JEE Main 2026", boardName: "NTA", officialYear: 2026, requireExactExamIdentity: true },
  });
  assert.equal(unbacked.approved, false);
  assert.equal(unbacked.errorCode, "ISSUER_UNESTABLISHED");

  // 2. Valid official listing on jeemain.nta.nic.in linking to cdnbbsr.s3waas.gov.in -> VERIFIED + syllabusOutline!
  const backed = await verifyOfficialSyllabusText({
    pdfBytes: jeeMainPdf,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/syllabus.pdf",
    target: { examName: "JEE Main 2026", boardName: "NTA", officialYear: 2026, requireExactExamIdentity: true },
    listing: { url: "https://jeemain.nta.nic.in/", title: "Syllabus 2026" },
  });
  assert.equal(backed.approved, true, JSON.stringify(backed));
  assert.equal(backed.cycle_year, 2026);
  assert.equal(backed.syllabusOutlineStatus, "extracted");
  assert.ok(backed.syllabusOutline && backed.syllabusOutline.length <= 4000);
  assert.match(backed.syllabusOutline, /UNIT 1: Physics and Measurement/);
  assert.doesNotMatch(backed.syllabusOutline, /Negative Marking 1\/4/);

  // 3. Conflicting cycle year in authoritative listing still rejected!
  const stale = await verifyOfficialSyllabusText({
    pdfBytes: jeeMainPdf,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2024/01/syllabus.pdf",
    target: { examName: "JEE Main 2026", boardName: "NTA", officialYear: 2026, requireExactExamIdentity: true },
    listing: { url: "https://jeemain.nta.nic.in/", title: "Syllabus 2024" },
  });
  assert.equal(stale.approved, false);
  assert.equal(stale.errorCode, "CYCLE_UNESTABLISHED");

  // 4. JEE Main adapter NEVER visits jeeadv.ac.in; JEE Advanced NEVER visits jeemain.nta.nic.in
  const jeeMainVisited = [];
  await discoverSyllabusFromBoardAdapter({
    env: {},
    targetExam: { examName: "JEE Main 2026", boardName: "NTA", officialYear: 2026 },
    localOnly: true,
    fetchImpl: async (url) => {
      jeeMainVisited.push(String(url));
      return new Response("<html><body>Empty</body></html>", { status: 200, headers: { "Content-Type": "text/html" } });
    },
  });
  assert.ok(jeeMainVisited.some((u) => u.includes("jeemain.nta.nic.in")));
  assert.equal(jeeMainVisited.some((u) => u.includes("jeeadv.ac.in")), false);

  const jeeAdvVisited = [];
  await discoverSyllabusFromBoardAdapter({
    env: {},
    targetExam: { examName: "JEE Advanced 2026", boardName: "IIT", officialYear: 2026 },
    localOnly: true,
    fetchImpl: async (url) => {
      jeeAdvVisited.push(String(url));
      return new Response("<html><body>Empty</body></html>", { status: 200, headers: { "Content-Type": "text/html" } });
    },
  });
  assert.ok(jeeAdvVisited.some((u) => u.includes("jeeadv.ac.in")));
  assert.equal(jeeAdvVisited.some((u) => u.includes("jeemain.nta.nic.in")), false);
});

test("B2.1-R9-4 & R9-5: Scoped syllabusOutline extraction excludes unrelated pages, caps <=4000 chars, never fabricates", () => {
  const pages = [
    {
      pageNumber: 1,
      text: "Paper I\nGeneral Instructions\nUNIT 1: History of India\nIndus Valley Civilization, Vedic Age, Mauryan Empire\nUNIT 2: Indian Polity\nFundamental Rights, Parliament, Judiciary\nPattern of Question Paper:\nTotal Marks 200 Duration 120 Minutes",
    },
    {
      pageNumber: 2,
      text: "Paper II\nUNIT 9: Organic Chemistry\nHydrocarbons, Alcohols, Aldehydes, Ketones",
    },
  ];
  const p1Only = extractScopedSyllabusOutline(pages, [1, 1], 4000);
  assert.equal(p1Only.status, "extracted");
  assert.equal(p1Only.pages, "1");
  assert.match(p1Only.outline, /UNIT 1: History of India/);
  assert.doesNotMatch(p1Only.outline, /Organic Chemistry/);
  assert.doesNotMatch(p1Only.outline, /Total Marks 200/);

  const empty = extractScopedSyllabusOutline([{ pageNumber: 1, text: "Note\n" }], [1, 1], 4000);
  assert.equal(empty.status, "unavailable");
  assert.equal(empty.outline, "");

  // Missing Gemini keys still preserve deterministic registry cards without 500 crash
  const gradeHints = matchOfficialRegistryHints("Rpsc grade", 6);
  assert.ok(gradeHints.some((h) => h.officialName.includes("School Lecturer")));
  assert.ok(gradeHints.some((h) => h.officialName.includes("Senior Teacher")));
  const policeHints = matchOfficialRegistryHints("Rajasthan Police", 6);
  assert.ok(policeHints.some((h) => h.officialName.includes("Constable")));
  assert.ok(policeHints.some((h) => h.officialName.includes("Sub Inspector")));
});

test("B2.1-REVIEW-1: Distinct opaque-UUID PDFs on same official host survive visual dedup", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_500_000_000;
  seedAdmins(sqlite, now);
  const env = makeEnv(d1);
  const urlA = "https://rpsc.rajasthan.gov.in/Static/Syllabus/11111111-1111-4111-8111-111111111111.pdf";
  const urlB = "https://rpsc.rajasthan.gov.in/Static/Syllabus/22222222-2222-4222-8222-222222222222.pdf";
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
            { url: urlA, title: "11111111-1111-4111-8111-111111111111.pdf", content: "Official doc A", score: 0.9 },
            { url: urlB, title: "22222222-2222-4222-8222-222222222222.pdf", content: "Official doc B", score: 0.85 },
          ],
          usage: { credits: 1 },
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      ),
  });
  assert.equal(res.status, "ok");
  const pdfUrls = res.leads.filter((l) => l.isPdf).map((l) => l.url);
  assert.ok(pdfUrls.includes(urlA), "First opaque-UUID PDF must be preserved");
  assert.ok(pdfUrls.includes(urlB), "Second opaque-UUID PDF must NOT collapse into first PDF's fallback title");
});

test("B2.1-REVIEW-2: Spoofed substring hostname never confirms JEE Main delegated CDN delivery", async () => {
  const jeeMainPdf = readableFixturePdf("NTA", 2026, "", 1, {
    pageTexts: [[
      "National Testing Agency",
      "Syllabus for JEE (Main) Paper 1",
      "Physics and measurement dimensional analysis significant figures errors",
      "Kinematics straight line motion projectile motion relative velocity vectors",
      "Thermodynamics oscillations electrostatics optics semiconductors mechanics",
      "UNIT 1: Physics and Measurement",
    ]],
  });
  for (const spoofUrl of [
    "https://evil-jeemain.nta.nic.in.example/syllabus",
    "https://not-jeemain.nta.nic.in/syllabus",
  ]) {
    const res = await verifyOfficialSyllabusText({
      pdfBytes: jeeMainPdf,
      sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/syllabus.pdf",
      target: { examName: "JEE Main 2026", boardName: "NTA", officialYear: 2026, requireExactExamIdentity: true },
      listing: { url: spoofUrl, title: "Syllabus 2026" },
    });
    assert.equal(res.approved, false, `Spoofed listing host ${spoofUrl} must be rejected`);
  }
});

test("B2.1-REVIEW-3: Shared PDF across Paper 1 and Paper 2 isolates syllabusOutline per paper on Vault reuse", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_600_000_000;
  seedAdmins(sqlite, now);
  const sharedPdf = readableFixturePdf("NTA", 2026, "", 2, {
    pageTexts: [
      [
        "National Testing Agency",
        "Syllabus for JEE (Main) Examination 2026 Paper 1",
        "UNIT 1: Physics and Measurement",
        "Kinematics, Gravitation, Electrostatics, Optics, Semiconductors",
        "Mathematics: Matrices, Determinants, Calculus, Vectors, Probability",
      ],
      [
        "National Testing Agency",
        "Syllabus for JEE (Main) Examination 2026 Paper 2",
        "UNIT 1: Architecture and Drawing Aptitude",
        "Geometry trigonometry algebra calculus coordinates and matrices for architecture",
        "History of architecture painting culture buildings and visual composition",
        "Three dimensional visualization perspective geometry and spatial mathematics",
      ],
    ],
  });
  const sharedSha = await sha256Hex(sharedPdf);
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

  const p1 = await verifyOfficialSyllabusText({
    pdfBytes: sharedPdf,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/jee_both.pdf",
    target: { examName: "JEE Main 2026 Paper 1", boardName: "NTA", paper: "Paper 1", officialYear: 2026, requireExactExamIdentity: true },
    listing: { url: "https://jeemain.nta.nic.in/", title: "Syllabus 2026 Paper 1" },
  });
  const p2 = await verifyOfficialSyllabusText({
    pdfBytes: sharedPdf,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/jee_both.pdf",
    target: { examName: "JEE Main 2026 Paper 2", boardName: "NTA", paper: "Paper 2", officialYear: 2026, requireExactExamIdentity: true },
    listing: { url: "https://jeemain.nta.nic.in/", title: "Syllabus 2026 Paper 2" },
  });
  assert.equal(p1.approved, true, JSON.stringify(p1));
  assert.equal(p2.approved, true, JSON.stringify(p2));

  const p1Key = "p:paper 1|s:|po:|st:|pr:|pg:1";
  const p2Key = "p:paper 2|s:|po:|st:|pr:|pg:2";
  const savedP1 = await upsertOfficialDocument(d1, {
    sha256: sharedSha,
    storageRef: "tg:shared_jee",
    fileName: "jee_both.pdf",
    fileSizeBytes: sharedPdf.byteLength,
    boardName: "NTA",
    examName: "JEE Main 2026 Paper 1",
    officialYear: 2026,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/jee_both.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "1",
    docType: p1.doc_type,
    verifierVersion: p1.verifierVersion,
    approvedAt: now,
    paper: "Paper 1",
    verifyJson: JSON.stringify({
      ...p1.classification,
      scopeEvidence: p1.scopeEvidence,
      verifiedPdfSha256: sharedSha,
      syllabus_pages: p1.syllabus_pages,
      paper: "Paper 1",
      syllabusOutline: p1.syllabusOutline,
      syllabusOutlineStatus: p1.syllabusOutlineStatus,
      syllabusOutlinePages: p1.syllabusOutlinePages,
      syllabusOutlinesByScope: { [p1Key]: { outline: p1.syllabusOutline, pages: p1.syllabusOutlinePages } },
    }),
    nowMs: now,
  });
  assert.ok(savedP1);

  const savedP2 = await upsertOfficialDocument(d1, {
    sha256: sharedSha,
    storageRef: "tg:shared_jee",
    fileName: "jee_both.pdf",
    fileSizeBytes: sharedPdf.byteLength,
    boardName: "NTA",
    examName: "JEE Main 2026 Paper 2",
    officialYear: 2026,
    sourceUrl: "https://cdnbbsr.s3waas.gov.in/s3f8/uploads/2026/01/jee_both.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "2",
    docType: p2.doc_type,
    verifierVersion: p2.verifierVersion,
    approvedAt: now + 1,
    paper: "Paper 2",
    verifyJson: JSON.stringify({
      ...p2.classification,
      scopeEvidence: p2.scopeEvidence,
      verifiedPdfSha256: sharedSha,
      syllabus_pages: p2.syllabus_pages,
      paper: "Paper 2",
      syllabusOutline: p2.syllabusOutline,
      syllabusOutlineStatus: p2.syllabusOutlineStatus,
      syllabusOutlinePages: p2.syllabusOutlinePages,
      syllabusOutlinesByScope: { [p2Key]: { outline: p2.syllabusOutline, pages: p2.syllabusOutlinePages } },
    }),
    nowMs: now + 1,
  });
  assert.ok(savedP2);

  // Confirm stored verify_json merged BOTH scoped outlines without wiping Paper 1's outline or proof!
  const storedJson = JSON.parse(sqlite.prepare("SELECT verify_json FROM official_documents WHERE sha256 = ?").get(sharedSha).verify_json);
  assert.equal(storedJson.verifiedPdfSha256, sharedSha);
  assert.match(storedJson.syllabusOutlinesByScope[p1Key].outline, /Physics and Measurement/);
  assert.doesNotMatch(storedJson.syllabusOutlinesByScope[p1Key].outline, /Architecture and Drawing/);
  assert.match(storedJson.syllabusOutlinesByScope[p2Key].outline, /Architecture and Drawing/);
  assert.doesNotMatch(storedJson.syllabusOutlinesByScope[p2Key].outline, /Physics and Measurement/);
  assert.ok(storedJson.syllabusOutlinesByScope[p2Key].pages === "2");
});

test("B2.2-R1/R2: Full pipeline bare homepage -> issuer-scoped multi-domain discovery -> listing evidence preserved -> delegated CDN VERIFIED_OFFICIAL + outline", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_500_000_000;
  seedAdmins(sqlite, now);
  const bucketStore = new Map();
  const env = makeEnv(d1, {
    GEMINI_API_KEY_1: "",
    TAVILY_API_KEY_1: "tvly-test-key",
    EMOJI_BUCKET: {
      put: async (key, data) => { bucketStore.set(key, new Uint8Array(data)); },
      get: async (key) => {
        const bytes = bucketStore.get(key);
        if (!bytes) return null;
        return { arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength), httpMetadata: { contentType: "application/pdf" } };
      },
      delete: async (key) => { bucketStore.delete(key); },
    },
  });

  const cdnPdfUrl = "https://cdnbbsr.s3waas.gov.in/s37bc1ec1d9c3426357e69acd5bf320061/uploads/2026/01/neet_ug_2026_syllabus.pdf";
  const siblingListingUrl = "https://neet.nta.nic.in/syllabus/";
  const validNeetPdfBytes = readableFixturePdf([
    "NATIONAL TESTING AGENCY\nNEET (UG) 2026\nOFFICIAL SYLLABUS\nUNIT 1: Physics and Measurement\nUnits of measurements, System of Units, SI Units.\nUNIT 2: Kinematics and Laws of Motion\nFrame of reference, Motion in a straight line.\nUNIT 3: Organic Chemistry and Biomolecules\nPurification and characterisation of organic compounds.",
  ]);
  const validNeetPdfBuf = Buffer.from(validNeetPdfBytes);

  let capturedTavilyDomains = [];
  const fetchImpl = async (url, init) => {
    const u = String(url);
    // Telegram vault upload stub
    if (u.includes("api.telegram.org")) {
      return new Response(JSON.stringify({
        ok: true,
        result: { message_id: 901, document: { file_id: "tg_file_neet_2026", file_unique_id: "uniq_neet_2026", file_size: validNeetPdfBytes.byteLength } },
      }), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    // Tavily issuer-scoped multi-domain recovery search
    if (u.includes("api.tavily.com/search")) {
      const body = JSON.parse(String(init?.body || "{}"));
      capturedTavilyDomains = body.include_domains || [];
      assert.equal(body.include_domains_mode, "restrict");
      // Must include sibling NEET issuer host alongside nta.ac.in, and isolate out jeemain/jeeadv!
      assert.ok(capturedTavilyDomains.includes("neet.nta.nic.in"));
      assert.ok(capturedTavilyDomains.includes("nta.ac.in"));
      assert.ok(!capturedTavilyDomains.includes("jeemain.nta.nic.in"));
      assert.ok(!capturedTavilyDomains.includes("jeeadv.ac.in"));
      return new Response(JSON.stringify({
        results: [
          {
            title: "NEET (UG) 2026 Syllabus | NTA",
            url: siblingListingUrl,
            content: "Official syllabus page for NEET UG 2026",
          },
          {
            title: "NEET (UG) 2026 Syllabus PDF",
            url: cdnPdfUrl,
            content: "Direct CDN link",
          },
        ],
        usage: { credits: 1 },
      }), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    // Bare homepage nta.ac.in returns shell HTML with no PDF links
    if (u === "https://nta.ac.in/" || u === "https://nta.ac.in") {
      return new Response("<html><body><h1>National Testing Agency</h1><p>Welcome portal</p></body></html>", {
        status: 200,
        headers: { "Content-Type": "text/html; charset=utf-8" },
      });
    }
    // Authoritative sibling issuer listing page links to delegated gov CDN PDF
    if (u === siblingListingUrl) {
      return new Response(
        `<html><body><h1>NEET (UG) 2026</h1><a href="${cdnPdfUrl}">NEET (UG) 2026 Official Syllabus PDF</a></body></html>`,
        { status: 200, headers: { "Content-Type": "text/html; charset=utf-8" } }
      );
    }
    // Delegated gov CDN PDF download
    if (u === cdnPdfUrl) {
      return new Response(validNeetPdfBuf, {
        status: 200,
        headers: { "Content-Type": "application/pdf" },
      });
    }
    // Other NTA pages return empty HTML shell so discovery exercises the recovery path cleanly
    return new Response("<html><body><h1>Portal</h1></body></html>", {
      status: 200,
      headers: { "Content-Type": "text/html; charset=utf-8" },
    });
  };

  const staged = await stageOfficialSyllabusPdf(
    env,
    OWNER,
    {
      examName: "NEET UG 2026",
      boardName: "NTA",
      officialWebsiteUrl: "https://nta.ac.in/",
      officialYear: 2026,
    },
    {
      fetchImpl,
      now: () => now,
      deterministicDiscovery: true,
      allowOnlineDiscovery: true,
      allowMirrorFallback: false,
    }
  );
  assert.equal(staged.staged, true, `Expected staged=true, got failure=${staged.failureReason} reason=${staged.reason}`);
  assert.equal(staged.verificationStatus, "verified_official");
  assert.equal(staged.officialSyllabusUrl, cdnPdfUrl);
  assert.match(String(staged.syllabusOutline || ""), /Physics and Measurement/);
  assert.ok(capturedTavilyDomains.includes("neet.nta.nic.in"));

  // Negative check: shared CDN PDF WITHOUT listing evidence MUST still be rejected!
  const noListingCheck = await verifyOfficialSyllabusText({
    pdfBytes: validNeetPdfBytes,
    sourceUrl: cdnPdfUrl,
    target: { examName: "NEET UG 2026", boardName: "NTA", officialYear: 2026, requireExactExamIdentity: true },
  });
  assert.equal(noListingCheck.decision, "REJECT");
  assert.equal(noListingCheck.errorCode, "ISSUER_UNESTABLISHED");
});

test("B2.2-R4/R5: 3-state verification model, raw-lead filtering, and latest-applicable-cycle collapse", () => {
  const refYear = 2026;
  const merged = mergeAndCapIdentityCards({
    referenceYear: refYear,
    vaultAndCatalog: [
      {
        officialName: "NEET UG 2024",
        conductingBoard: "NTA",
        category: "Medical & Engineering",
        officialDomain: "neet.nta.nic.in",
        officialYear: 2024,
        source: "catalog",
      },
      {
        officialName: "NEET UG 2025",
        conductingBoard: "NTA",
        category: "Medical & Engineering",
        officialDomain: "neet.nta.nic.in",
        officialYear: 2025,
        source: "catalog",
      },
      {
        officialName: "NEET UG 2026",
        conductingBoard: "NTA",
        category: "Medical & Engineering",
        officialDomain: "neet.nta.nic.in",
        officialYear: 2026,
        source: "catalog",
      },
      {
        officialName: "NEET UG 2026 Withdrawn",
        conductingBoard: "NTA",
        officialDomain: "neet.nta.nic.in",
        officialYear: 2026,
        shortMeta: "withdrawn notification",
        source: "catalog",
      },
      {
        officialName: "NEET UG 2029",
        conductingBoard: "NTA",
        officialDomain: "neet.nta.nic.in",
        officialYear: 2029,
        shortMeta: "tentative future",
        source: "catalog",
      },
    ],
    registry: [
      {
        officialName: "JEE Main 2026",
        conductingBoard: "NTA",
        category: "Medical & Engineering",
        officialWebsiteUrl: "https://jeemain.nta.nic.in/",
        officialYear: 2026,
      },
      {
        officialName: "JEE Advanced 2026",
        conductingBoard: "IIT",
        category: "Medical & Engineering",
        officialWebsiteUrl: "https://jeeadv.ac.in/",
        officialYear: 2026,
      },
      {
        officialName: "Some Coaching Syllabus [Web Page]",
        conductingBoard: "Blog",
        officialWebsiteUrl: "https://testbook.com/neet",
      },
      {
        officialName: "Random File [Unverified PDF]",
        conductingBoard: "Blog",
        officialWebsiteUrl: "https://example.com/file.pdf",
      },
    ],
    gemini: [],
    maxCards: 5,
  });

  // 1) Non-vault official catalog/registry exams appear with verified identity while document stays unverified
  const neet = merged.find((c) => /NEET UG/i.test(c.officialName));
  assert.ok(neet);
  assert.equal(neet.officialYear, 2026);
  assert.equal(neet.identityVerificationStatus, "verified_official");
  assert.equal(neet.documentVerificationStatus, "unverified");
  assert.equal(neet.metadataVerificationStatus, "unverified");

  // 2) Superseded 2024/2025, withdrawn, and far-future 2029 cycles collapsed/excluded
  assert.equal(merged.filter((c) => /NEET UG/i.test(c.officialName)).length, 1);

  // 3) Distinct JEE Main & JEE Advanced are NOT collapsed into each other
  assert.ok(merged.some((c) => c.officialName === "JEE Main 2026"));
  assert.ok(merged.some((c) => c.officialName === "JEE Advanced 2026"));

  // 4) Zero raw [Web Page] coaching / [Unverified PDF] rows
  assert.equal(merged.some((c) => /\[Web Page\]|\[Unverified PDF\]/i.test(c.officialName)), false);

  // Direct helper check on withdrawn-only vs active future confirmation
  const collapsed = collapseLatestApplicableCycles(
    [
      { officialName: "SSC CGL 2024", conductingBoard: "SSC", officialYear: 2024 },
      { officialName: "SSC CGL 2026", conductingBoard: "SSC", officialYear: 2026 },
      { officialName: "SSC CGL 2028", conductingBoard: "SSC", officialYear: 2028, shortMeta: "tentative" },
    ],
    { referenceYear: 2026 }
  );
  assert.equal(collapsed.length, 1);
  assert.equal(collapsed[0].officialYear, 2026);

  // Parenthetical paper/stage qualifiers MUST NOT collapse distinct exams/papers
  const distinctPapers = collapseLatestApplicableCycles(
    [
      { officialName: "CTET (Paper 1) 2026", conductingBoard: "CBSE", officialYear: 2026 },
      { officialName: "CTET (Paper 2) 2026", conductingBoard: "CBSE", officialYear: 2026 },
      { officialName: "CTET (Paper 1) 2025", conductingBoard: "CBSE", officialYear: 2025 },
      { officialName: "UPSC CSE (Prelims) 2026", conductingBoard: "UPSC", officialYear: 2026 },
      { officialName: "UPSC CSE (Mains) 2026", conductingBoard: "UPSC", officialYear: 2026 },
    ],
    { referenceYear: 2026 }
  );
  assert.equal(distinctPapers.length, 4);
  assert.ok(distinctPapers.some((c) => c.officialName === "CTET (Paper 1) 2026"));
  assert.ok(distinctPapers.some((c) => c.officialName === "CTET (Paper 2) 2026"));
  assert.ok(!distinctPapers.some((c) => c.officialName === "CTET (Paper 1) 2025"));
  assert.ok(distinctPapers.some((c) => c.officialName === "UPSC CSE (Prelims) 2026"));
  assert.ok(distinctPapers.some((c) => c.officialName === "UPSC CSE (Mains) 2026"));

  // Non-allowlisted Gemini domain MUST stay unverified (never "issuer_backed") & coaching host rejected for ALL sources
  const adversarialMerge = mergeAndCapIdentityCards({
    referenceYear: 2026,
    vaultAndCatalog: [
      {
        officialName: "Coaching Catalog Row",
        conductingBoard: "Blog",
        officialDomain: "testbook.com",
        source: "catalog",
      },
    ],
    registry: [],
    gemini: [
      {
        officialName: "Unverified Blog Exam",
        conductingBoard: "Unknown Org",
        officialDomain: "myrandomblog.example",
      },
    ],
    maxCards: 5,
  });
  assert.equal(adversarialMerge.some((c) => /Coaching Catalog Row/i.test(c.officialName)), false);
  const blogCard = adversarialMerge.find((c) => c.officialName === "Unverified Blog Exam");
  assert.ok(blogCard);
  assert.equal(blogCard.identityVerificationStatus, "unverified");
  assert.equal(blogCard.documentVerificationStatus, "unverified");
});

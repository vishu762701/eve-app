import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  isAllowlistedOfficialHost,
  isAllowlistedOfficialUrl,
  isDiscoveryLeadHost,
  isDiscoveryLeadUrl,
  resetGeminiFailoverStateForTests,
} from "../src/services/adminAiCopilot.ts";
import {
  buildOfficialSearchCacheKey,
  resetTavilyStateForTests,
  searchOfficialExamSources,
} from "../src/services/officialExamDiscovery.ts";
import {
  checkPreAiPublicDisclosureSafe,
  runOfficialDocGate,
} from "../src/services/officialDocGate.ts";
import {
  computeThreeWayStatus,
  stageOfficialSyllabusPdf,
} from "../src/services/adminSyllabusCopilot.ts";
import {
  buildNonEmptySecretsPayload,
  validateDeploymentConfig,
} from "../scripts/validate-deployment-config.mjs";
import { readableFixturePdf } from "./support/recordedDocGate.mjs";
import { examRoutes } from "../src/routes/exams.ts";

function sha256(bytes) {
  return createHash("sha256").update(bytes).digest("hex");
}

function makeScannedFixturePdf(lines) {
  const safe = lines.map((l) => String(l).replace(/[()\\]/g, "\\$&"));
  const stream = "BT /F1 10 Tf 36 780 Td\n" + safe.map((l) => `(${l}) Tj 0 -14 Td`).join("\n") + "\nET";
  // Mark PDF with an embedded XObject image marker & omit readable Unicode mapping / text so deterministic v5 triggers DOCUMENT_READABILITY_GAP
  const imgStream = "0 0 0";
  const objects = [
    "1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n",
    "2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n",
    "3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >> endobj\n",
    `4 0 obj << /Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Length ${imgStream.length} >> stream\n${imgStream}\nendstream endobj\n`,
    `5 0 obj << /Length ${Buffer.byteLength("q 100 0 0 100 0 0 cm /Im0 Do Q")} >> stream\nq 100 0 0 100 0 0 cm /Im0 Do Q\nendstream endobj\n`,
  ];
  let out = "%PDF-1.4\n";
  const offsets = [0];
  for (const o of objects) {
    offsets.push(Buffer.byteLength(out));
    out += o;
  }
  const xref = Buffer.byteLength(out);
  out += `xref\n0 ${offsets.length}\n0000000000 65535 f \n`;
  for (let i = 1; i < offsets.length; i++) {
    out += String(offsets[i]).padStart(10, "0") + " 00000 n \n";
  }
  out += `trailer << /Size ${offsets.length} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return new Uint8Array(Buffer.from(out, "binary"));
}

function makeTestDb() {
  const { sqlite, d1 } = isolatedD1();
  sqlite
    .prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)")
    .run("admin@eve.test", 1_767_000_000_000);
  return d1;
}

const ADMIN_USER = {
  uid: "admin-1",
  email: "admin@eve.test",
  displayName: "Admin",
  isAdmin: true,
  isOwner: true,
  emailVerified: true,
  rights: ["manage_exams", "manage_syllabus"],
};

test("R3 domain policy parity: official allowlist vs .ac.in/.edu.in leads vs rejected arbitrary domains", () => {
  // Exact & suffix official allowlist
  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in"), true);
  assert.equal(isAllowlistedOfficialHost("ssc.nic.in"), true);
  assert.equal(isAllowlistedOfficialHost("sbi.bank.in"), true);
  assert.equal(isAllowlistedOfficialHost("nmc.org.in"), true);
  assert.equal(isAllowlistedOfficialHost("ibps.in"), true);
  assert.equal(isAllowlistedOfficialHost("nta.ac.in"), true);

  // Arbitrary .ac.in/.edu.in are discovery leads ONLY, NOT auto-approved official
  assert.equal(isAllowlistedOfficialHost("somecollege.ac.in"), false);
  assert.equal(isAllowlistedOfficialHost("myuniversity.edu.in"), false);
  assert.equal(isDiscoveryLeadHost("somecollege.ac.in"), true);
  assert.equal(isDiscoveryLeadHost("myuniversity.edu.in"), true);
  assert.equal(isDiscoveryLeadUrl("https://somecollege.ac.in/syllabus.pdf"), true);

  // Arbitrary .org.in, .bank.in, .co.in, .com are strictly rejected everywhere
  for (const bad of ["evil.org.in", "fake.bank.in", "coaching.co.in", "adda247.com", "localhost", "127.0.0.1"]) {
    assert.equal(isAllowlistedOfficialHost(bad), false, bad);
    assert.equal(isDiscoveryLeadHost(bad), false, bad);
  }
  assert.equal(isAllowlistedOfficialUrl("http://rpsc.rajasthan.gov.in/a.pdf"), false);
});

test("R1/R2 cache keys preserve distinct authorities, groups, papers, and posts", async () => {
  const kHssc = await buildOfficialSearchCacheKey({ query: "HSSC Clerk 2025", boardName: "HSSC" });
  const kSsc = await buildOfficialSearchCacheKey({ query: "SSC Clerk 2025", boardName: "SSC" });
  assert.notEqual(kHssc, kSsc);

  const kG2 = await buildOfficialSearchCacheKey({ query: "Group 2 Syllabus 2025" });
  const kG2A = await buildOfficialSearchCacheKey({ query: "Group 2A Syllabus 2025" });
  assert.notEqual(kG2, kG2A);

  const kP1 = await buildOfficialSearchCacheKey({ query: "RPSC RAS Mains", paper: "Paper I" });
  const kP2 = await buildOfficialSearchCacheKey({ query: "RPSC RAS Mains", paper: "Paper II" });
  assert.notEqual(kP1, kP2);

  const kComb = await buildOfficialSearchCacheKey({ query: "SI Combined 2025", post: "Combined" });
  const kTele = await buildOfficialSearchCacheKey({ query: "SI Telecom 2025", post: "Telecom" });
  assert.notEqual(kComb, kTele);
});

test("R1/R2 catalog-search generates zero Tavily calls; explicit official-search caches, filters, and caps credits", async () => {
  resetTavilyStateForTests();
  const db = makeTestDb();
  let tavilyCalls = 0;
  let lastBody = null;
  const fetchImpl = async (url, init) => {
    const u = String(url);
    assert.equal(u, "https://api.tavily.com/search");
    tavilyCalls++;
    lastBody = JSON.parse(init.body);
    return new Response(
      JSON.stringify({
        results: [
          {
            url: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_2025.pdf",
            title: "RPSC RAS 2025 Syllabus PDF",
            content: "Official syllabus",
            score: 0.9,
          },
          {
            url: "https://example-coaching.co.in/ras-syllabus.pdf",
            title: "Coaching Notes",
            content: "Should be dropped",
            score: 0.99,
          },
          {
            url: "https://randomuniv.edu.in/notice.pdf",
            title: "University Lead",
            content: "Discovery lead only",
            score: 0.7,
          },
          {
            url: "https://rpsc.rajasthan.gov.in/Static/Result/RAS_Result_2025.pdf",
            title: "Final Result",
            content: "Should be pre-AI denied",
            score: 0.85,
          },
        ],
        usage: { credits: 1 },
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", ADMIN_USER);
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes({ fetchImpl, now: () => 1_767_000_000_000 }));
  const env = {
    DB: db,
    FIREBASE_PROJECT_ID: "eve-test",
    OWNER_EMAILS: "admin@eve.test",
    TAVILY_API_KEY_1: "tvly-fixture-1",
    TAVILY_DAILY_PER_ADMIN_CAP: "2",
    TAVILY_MONTHLY_CAP: "10",
  };

  // 1. Typing/autocomplete catalog-search MUST make 0 Tavily calls
  const catRes = await app.request("/api/admin/ai/catalog-search?q=RPSC+RAS", {}, env);
  assert.equal(catRes.status, 200);
  assert.equal(tavilyCalls, 0);

  // 2. Explicit official-search fires safe Tavily request (Worker-safe redirect:"manual", universal - no Indian restrict!)
  const s1 = await app.request(
    "/api/admin/ai/official-search",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "RPSC RAS 2025", boardName: "RPSC" }),
    },
    env
  );
  assert.equal(s1.status, 200);
  const j1 = await s1.json();
  assert.equal(tavilyCalls, 1);
  assert.equal(lastBody.search_depth, "basic");
  assert.equal(lastBody.auto_parameters, false);
  assert.equal(lastBody.include_domains_mode, "prefer");
  assert.ok(Array.isArray(lastBody.include_domains) && lastBody.include_domains.includes("rpsc.rajasthan.gov.in"));
  assert.equal(lastBody.include_answer, false);
  assert.equal(lastBody.include_raw_content, false);
  assert.equal(lastBody.include_images, false);
  assert.equal(lastBody.include_usage, true);
  assert.deepEqual(j1.data.officialPdfUrls, ["https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_2025.pdf"]);
  assert.ok(j1.data.webPdfUrls.includes("https://randomuniv.edu.in/notice.pdf"));
  assert.equal(j1.data.leads.find((l) => l.url.includes("randomuniv.edu.in")).trustTier, 2);
  assert.equal(j1.data.leads.find((l) => l.url.includes("randomuniv.edu.in")).badgeLabel, "[Web PDF]");
  assert.equal(j1.data.leads.some((l) => l.url.includes("Result")), false);
  assert.equal(j1.data.cached, false);

  // 3. Repeat identical call hits D1 cache (0 extra Tavily call, NO leaked quota/providerSlot!)
  const s2 = await app.request(
    "/api/admin/ai/official-search",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "RPSC RAS 2025", boardName: "RPSC" }),
    },
    env
  );
  const j2 = await s2.json();
  assert.equal(tavilyCalls, 1);
  assert.equal(j2.data.cached, true);
  assert.equal(j2.data.quota, undefined);
  assert.equal(j2.data.providerSlot, undefined);

  // 4. R4 (EVE-4B Batch 2.1): Stage 1 catalog-search skips scanning 20 cached JSON web leads (0 Tavily credits).
  const catWarm = await app.request("/api/admin/ai/catalog-search?q=RPSC+RAS", {}, env);
  const catWarmJson = await catWarm.json();
  assert.equal(tavilyCalls, 1);
  assert.deepEqual(catWarmJson.data.cachedLeads, []);
});

test("R2 Tavily 429 respects Retry-After failover and 432 triggers long cooldown without retry storm", async () => {
  resetTavilyStateForTests();
  const db = makeTestDb();
  const calls = [];
  const fetchImpl = async (_url, init) => {
    const auth = new Headers(init.headers).get("authorization");
    calls.push(auth);
    if (auth === "Bearer tvly-k1") {
      return new Response("rate limited", { status: 429, headers: { "Retry-After": "120" } });
    }
    if (auth === "Bearer tvly-k2") {
      return new Response("plan exhausted", { status: 432 });
    }
    return new Response(JSON.stringify({ results: [], usage: { credits: 1 } }), { status: 200 });
  };
  const env = {
    DB: db,
    FIREBASE_PROJECT_ID: "eve-test",
    TAVILY_API_KEY_1: "tvly-k1",
    TAVILY_API_KEY_2: "tvly-k2",
    TAVILY_API_KEY: "tvly-k3",
  };
  const nowMs = 1_767_000_000_000;
  const r1 = await searchOfficialExamSources({
    db,
    env,
    user: ADMIN_USER,
    request: { query: "UPPSC PCS 2025", boardName: "UPPSC" },
    fetchImpl,
    nowMs,
  });
  assert.equal(r1.status, "no_results");
  assert.equal(r1.providerSlot, "tavily_default");
  assert.deepEqual(calls, ["Bearer tvly-k1", "Bearer tvly-k2", "Bearer tvly-k3"]);

  // Next distinct query within cooldown MUST skip cooling keys k1 and k2 (no retry storm!)
  calls.length = 0;
  const r2 = await searchOfficialExamSources({
    db,
    env,
    user: ADMIN_USER,
    request: { query: "BPSC CCE 2025", boardName: "BPSC" },
    fetchImpl,
    nowMs: nowMs + 10_000,
  });
  assert.equal(r2.status, "no_results");
  assert.deepEqual(calls, ["Bearer tvly-k3"]);
});

test("R4 visual verification uses GEMINI_API_KEY_1..4 pool, blocks PII/result/manual PDFs, distinguishes limit errors", async () => {
  resetGeminiFailoverStateForTests();
  // Disclosure gate blocks result/admit-card/candidate-list/roll-number
  assert.equal(checkPreAiPublicDisclosureSafe({ sourceUrl: "https://ssc.gov.in/final_result_2025.pdf" }).safe, false);
  assert.equal(checkPreAiPublicDisclosureSafe({ fileName: "admit_card_2025.pdf" }).safe, false);
  assert.equal(checkPreAiPublicDisclosureSafe({ extractedText: "Candidate List Roll No 100234" }).safe, false);
  assert.equal(checkPreAiPublicDisclosureSafe({ sourceUrl: "https://police.rajasthan.gov.in/constable_syllabus_2025.pdf" }).safe, true);

  const lines = [
    "Rajasthan Police",
    "Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver",
    "Reasoning and logic ability",
    "General knowledge of India and Constitution",
    "Rajasthan history, art, culture and geography",
    "General science and current affairs",
  ];
  const scanPdf = makeScannedFixturePdf(lines);
  let seenKeys = [];
  const resPool = await runOfficialDocGate({
    env: {
      GEMINI_OFFICIAL_VISUAL_FREE_ENABLED: "true",
      GEMINI_API_KEY_1: "gem-k1",
      GEMINI_API_KEY_2: "gem-k2",
      GEMINI_MODEL: "gemini-3.8-flash",
    },
    pdfBytes: scanPdf,
    sourceUrl: "https://police.rajasthan.gov.in/uploads/constable_syllabus_2025.pdf",
    targetExam: { examName: "Rajasthan Police Constable Driver 2025", boardName: "Rajasthan Police", officialYear: 2025 },
    deterministic: true,
    reserveVisualCall: () => true,
    fetchImpl: async (_url, init) => {
      const k = new Headers(init.headers).get("x-goog-api-key");
      seenKeys.push(k);
      if (k === "gem-k1") return new Response("quota", { status: 429 });
      return new Response(
        JSON.stringify({
          candidates: [
            {
              finishReason: "STOP",
              content: { parts: [{ text: JSON.stringify({ pages: [{ page: 1, complete: true, text: lines.join("\n") }] }) }] },
            },
          ],
        }),
        { status: 200 }
      );
    },
  });
  assert.deepEqual(seenKeys, ["gem-k1", "gem-k2"]);
  assert.equal(resPool.approved, true, JSON.stringify(resPool));

  // Manual upload NEVER sent to visual provider
  let manualCalls = 0;
  const manualRes = await runOfficialDocGate({
    env: { GEMINI_OFFICIAL_VISUAL_FREE_ENABLED: "true", GEMINI_API_KEY_1: "gem-k1" },
    pdfBytes: scanPdf,
    sourceUrl: "https://police.rajasthan.gov.in/uploads/constable_syllabus_2025.pdf",
    targetExam: { examName: "Rajasthan Police Constable Driver 2025", boardName: "Rajasthan Police", officialYear: 2025 },
    deterministic: true,
    manualEvidence: true,
    fetchImpl: async () => {
      manualCalls++;
      throw new Error("Must never send manual upload");
    },
  });
  assert.equal(manualCalls, 0);
  assert.equal(manualRes.errorCode, "DOCUMENT_READABILITY_GAP");

  // >5 MiB scanned PDF returns DOCUMENT_LIMIT_EXCEEDED (not DOCUMENT_REJECTED)
  const big = new Uint8Array(5 * 1024 * 1024 + 10);
  big.set(scanPdf);
  const bigRes = await runOfficialDocGate({
    env: { GEMINI_OFFICIAL_VISUAL_FREE_ENABLED: "true", GEMINI_API_KEY_1: "gem-k1" },
    pdfBytes: big,
    sourceUrl: "https://police.rajasthan.gov.in/uploads/big_syllabus.pdf",
    targetExam: { examName: "Rajasthan Police Constable Driver 2025", boardName: "Rajasthan Police", officialYear: 2025 },
    deterministic: true,
    fetchImpl: async () => {
      throw new Error("Must not upload >5MB");
    },
  });
  assert.equal(bigRes.errorCode, "DOCUMENT_LIMIT_EXCEEDED");
});

test("R5 3-way separation: verified PDF attaches despite uncertain metadata; draft save avoids 20/30 defaults", async () => {
  const status = computeThreeWayStatus({
    staged: true,
    verificationStatus: "verified_official",
    captureMethod: "worker_fetch",
    extractedCredentials: {
      questionCount: null,
      writtenMarks: 200,
      timeLimitMinutes: 120,
      negativeMarkFraction: "1/3",
      sections: [],
      excludedStageTotals: [],
      sourcePages: [1],
      factSource: "pdf_extracted",
      confidence: "review_required",
      reviewRequired: true,
      warnings: ["Question count mismatch (150 vs 450) — review manually."],
    },
  });
  assert.equal(status.examIdentityStatus, "resolved");
  assert.equal(status.documentStatus, "verified_attached");
  assert.equal(status.metadataStatus, "partial");
  assert.equal(status.metadataFields.timeLimitMinutes.status, "verified");
  assert.equal(status.metadataFields.questionCount.status, "review_required");
  assert.equal(status.actionableState, "METADATA_REVIEW_REQUIRED");

  // Exams route: draft save with unresolved metadata stores 0/0 (never 20/30), live publish blocked!
  const db = makeTestDb();
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", ADMIN_USER);
    await next();
  });
  app.route("/api/exams", examRoutes);
  const env = { DB: db, FIREBASE_PROJECT_ID: "eve-test", OWNER_EMAILS: "admin@eve.test" };

  const liveBlocked = await app.request(
    "/api/exams",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Uncertain Metadata Live Exam",
        category: "Rajasthan Govt",
        publishMode: "live",
        metadataStatus: "review_required",
      }),
    },
    env
  );
  assert.equal(liveBlocked.status, 400);
  const liveBody = await liveBlocked.json();
  assert.equal(liveBody.code, "METADATA_CONFIRMATION_REQUIRED");

  const draftOk = await app.request(
    "/api/exams",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Uncertain Metadata Draft Exam",
        category: "Rajasthan Govt",
        publishMode: "draft",
        metadataStatus: "review_required",
      }),
    },
    env
  );
  assert.equal(draftOk.status, 201);
  const draftBody = await draftOk.json();
  assert.equal(draftBody.data.questionCount, 0);
  assert.equal(draftBody.data.timeLimitMinutes, 0);
});

test("R1/R5 direct-PDF-first fetch ordering, verified attachment with listing proof, and rejection without proof", async () => {
  const db = makeTestDb();
  const goodPdf = readableFixturePdf("Rajasthan Public Service Commission RAS");
  const selectedUrl = "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_2026.pdf";
  const listingUrl = "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL";
  const callOrder = [];

  // Case A: Direct PDF fetched FIRST, then listing evidence confirms -> staged: true, verified_attached!
  const resWithListing = await stageOfficialSyllabusPdf(
    {
      DB: db,
      FIREBASE_PROJECT_ID: "eve-test",
      EMOJI_BUCKET: {
        put: async () => {},
        get: async () => ({ arrayBuffer: async () => goodPdf.buffer.slice(goodPdf.byteOffset, goodPdf.byteOffset + goodPdf.byteLength) }),
      },
    },
    ADMIN_USER,
    {
      examName: "RPSC RAS",
      boardName: "RPSC",
      officialSyllabusUrl: selectedUrl,
      officialYear: 2026,
    },
    {
      deterministicDiscovery: true,
      enforceDeterministicV5: true,
      allowOnlineDiscovery: false,
      allowMirrorFallback: false,
      fetchImpl: async (url) => {
        const u = String(url);
        callOrder.push(u);
        if (u === selectedUrl) {
          return new Response(goodPdf, { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        if (u === listingUrl) {
          return new Response(
            `<ul><li>RPSC RAS Examination 2026 Syllabus <a href="${selectedUrl}">Download</a></li></ul>`,
            { status: 200, headers: { "Content-Type": "text/html" } }
          );
        }
        return new Response("not found", { status: 404 });
      },
    }
  );
  assert.equal(callOrder[0], selectedUrl, "Selected direct PDF MUST be fetched FIRST before board listings");
  assert.equal(callOrder.filter((u) => u === selectedUrl).length, 1, "Must reuse downloaded bytes (zero double PDF download)");
  assert.equal(resWithListing.staged, true, JSON.stringify(resWithListing));
  assert.equal(resWithListing.documentStatus, "verified_attached");
  assert.equal(resWithListing.sourceUrl, selectedUrl);

  // Case B: No matching listing proof -> MUST strictly reject (no fake snippet approval, no escape hatch!)
  const resNoListing = await stageOfficialSyllabusPdf(
    { DB: makeTestDb(), FIREBASE_PROJECT_ID: "eve-test" },
    ADMIN_USER,
    {
      examName: "RPSC RAS",
      boardName: "RPSC",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Unlisted_2026.pdf",
      officialYear: 2026,
    },
    {
      deterministicDiscovery: true,
      enforceDeterministicV5: true,
      allowOnlineDiscovery: false,
      allowMirrorFallback: false,
      fetchImpl: async (url) => {
        if (String(url).endsWith(".pdf")) {
          return new Response(goodPdf, { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        return new Response("<html><body>No matching notice</body></html>", { status: 200, headers: { "Content-Type": "text/html" } });
      },
    }
  );
  assert.equal(resNoListing.staged, false);
  assert.equal(resNoListing.gateResult?.errorCode, "LISTING_EVIDENCE_REQUIRED");
  assert.notEqual(resNoListing.failureReason, "http_403_waf");
});

test("EVE-4B-1.6 R1/R4/R5/R6/R7: Worker redirect manual, Unicode cache keys, global exams, non-redundant query & SSRF public HTTPS fetch", async () => {
  const {
    buildOfficialSearchCacheKey,
    buildTavilySearchQuery,
    OFFICIAL_SEARCH_POLICY_VERSION,
    OFFICIAL_SEARCH_POSITIVE_TTL_MS,
    OFFICIAL_SEARCH_NO_RESULT_TTL_MS,
    OFFICIAL_SEARCH_TOTAL_BUDGET_MS,
  } = await import("../src/services/officialExamDiscovery.ts");
  const { fetchPublicHttpsDocumentSafe, isSafePublicHttpsHost, sanitizePublicHttpsUrl } = await import("../src/services/adminAiCopilot.ts");
  const { inferCategoryFromExamIdentity } = await import("../src/services/examDiscoveryBudget.ts");

  assert.equal(OFFICIAL_SEARCH_POLICY_VERSION, "tavily-universal-v4");
  assert.equal(OFFICIAL_SEARCH_POSITIVE_TTL_MS, 24 * 60 * 60 * 1000);
  assert.equal(OFFICIAL_SEARCH_NO_RESULT_TTL_MS, 60 * 1000);
  assert.ok(OFFICIAL_SEARCH_TOTAL_BUDGET_MS < 15_000);

  // Non-redundant query builder (no "rpsc school lecturer school lecturer" stacking!)
  const qGrade1 = buildTavilySearchQuery({ query: "Rpsc grade 1" });
  assert.match(qGrade1, /school|lecturer/i);
  assert.equal((qGrade1.match(/school/gi) || []).length <= 1, true);
  assert.equal(inferCategoryFromExamIdentity("Rpsc grade 1"), "Teaching");
  assert.equal(inferCategoryFromExamIdentity("Unknown Mystery Board 2026"), "");

  // Unicode-safe cache keys: Japanese JLPT N3 vs N2, Hindi vs Tamil NEVER collide!
  const kJp3 = await buildOfficialSearchCacheKey({ query: "日本語能力試験 N3" });
  const kJp2 = await buildOfficialSearchCacheKey({ query: "日本語能力試験 N2" });
  const kTa = await buildOfficialSearchCacheKey({ query: "தமிழ் தேர்வு 2026" });
  assert.notEqual(kJp3, kJp2);
  assert.notEqual(kJp3, kTa);

  // R1: Tavily fetch uses Worker-safe redirect:"manual" and rejects 3xx without forwarding Bearer key!
  resetTavilyStateForTests();
  let seenRedirect = "";
  const r3xx = await searchOfficialExamSources({
    db: makeTestDb(),
    env: { DB: makeTestDb(), FIREBASE_PROJECT_ID: "eve-test", TAVILY_API_KEY_1: "tvly-secret-test" },
    user: ADMIN_USER,
    request: { query: "SAT Digital Test Specifications" },
    fetchImpl: async (_url, init) => {
      seenRedirect = init.redirect;
      return new Response("", { status: 302, headers: { Location: "https://evil.example/steal" } });
    },
  });
  assert.equal(seenRedirect, "manual");
  assert.equal(r3xx.status, "provider_unavailable");
  assert.equal(r3xx.errorCode, "PROVIDER_REDIRECT_BLOCKED");

  // Global SAT/IELTS/JLPT/USMLE results get honest [Web PDF]/[Web Page] badges (never forged [Official PDF])
  resetTavilyStateForTests();
  const resGlobal = await searchOfficialExamSources({
    db: makeTestDb(),
    env: { DB: makeTestDb(), FIREBASE_PROJECT_ID: "eve-test", TAVILY_API_KEY_1: "tvly-test-v3" },
    user: ADMIN_USER,
    request: { query: "SAT Digital Test Specifications" },
    fetchImpl: async () =>
      new Response(
        JSON.stringify({
          results: [
            { url: "https://satsuite.collegeboard.org/media/pdf/assessment-framework.pdf", title: "SAT Digital Assessment Framework", content: "Test Specifications", score: 0.92 },
            { url: "https://www.jlpt.jp/e/about/levelsummary.html", title: "JLPT N3 Level Summary", content: "Language proficiency", score: 0.85 },
            { url: "https://www.adda247.com/sat-prep", title: "Coaching spam", content: "Prep", score: 0.99 },
          ],
          usage: { credits: 1 },
        }),
        { status: 200 }
      ),
  });
  assert.equal(resGlobal.status, "ok");
  assert.equal(resGlobal.leads.some((l) => l.host.includes("adda247")), false);
  const satPdf = resGlobal.leads.find((l) => l.host.includes("collegeboard.org"));
  assert.equal(satPdf.badgeLabel, "[Web PDF]");
  assert.equal(satPdf.sourceKind, "web_source");
  assert.equal(satPdf.verificationStatus, "unverified");
  assert.ok(satPdf.candidateId && satPdf.candidateId.length === 16);

  // R6: SSRF-safe public HTTPS fetch preserves long signed URLs (>500 chars), blocks private/IP/metadata hosts, supports extensionless PDFs
  const longSigned = "https://cdn.example.org/doc?sig=" + "a".repeat(600);
  assert.equal(sanitizePublicHttpsUrl(longSigned).length, longSigned.length);
  assert.equal(isSafePublicHttpsHost("127.0.0.1"), false);
  assert.equal(isSafePublicHttpsHost("localhost"), false);
  assert.equal(isSafePublicHttpsHost("metadata.google.internal"), false);
  assert.equal(isSafePublicHttpsHost("satsuite.collegeboard.org"), true);

  const extlessPdf = new Uint8Array(Buffer.from("%PDF-1.4\nSAT Test Specifications\n%%EOF\n"));
  const fetchedExtless = await fetchPublicHttpsDocumentSafe(
    "https://cdn.collegeboard.org/download?id=999",
    async () => new Response(extlessPdf, { status: 200, headers: { "Content-Type": "application/octet-stream" } }),
    3000
  );
  assert.equal(fetchedExtless.kind, "pdf");

  // R6: Redirect to private IP blocked immediately!
  await assert.rejects(() =>
    fetchPublicHttpsDocumentSafe(
      "https://cdn.collegeboard.org/redir",
      async () => new Response("", { status: 302, headers: { Location: "http://127.0.0.1/secret" } }),
      3000
    )
  );

  // R7: D1 quota query failure FAILS CLOSED
  resetTavilyStateForTests();
  const brokenDb = { prepare: () => { throw new Error("D1 down"); } };
  let upstreamCalled = false;
  const resQuotaFail = await searchOfficialExamSources({
    db: brokenDb,
    env: { DB: brokenDb, FIREBASE_PROJECT_ID: "eve-test", TAVILY_API_KEY_1: "tvly-test-v3" },
    user: ADMIN_USER,
    request: { query: "BPSC Exam 2025" },
    fetchImpl: async () => { upstreamCalled = true; return new Response("{}", { status: 200 }); },
  });
  assert.equal(upstreamCalled, false);
  assert.equal(resQuotaFail.errorCode, "QUOTA_CHECK_UNAVAILABLE");

  // R10 regression matrix: worldwide & Indian distinct queries never collide or inject bad qualifiers
  const qUsmle = buildTavilySearchQuery({ query: "USMLE Step 1 Content Outline" });
  const qCfa = buildTavilySearchQuery({ query: "CFA Level 1 Curriculum" });
  const qIelts = buildTavilySearchQuery({ query: "IELTS Academic Test Format" });
  const qUpsc = buildTavilySearchQuery({ query: "UPSC CSE Prelims 2026" });
  assert.match(qUsmle, /USMLE Step 1/i);
  assert.match(qCfa, /CFA Level 1/i);
  assert.match(qIelts, /IELTS/i);
  assert.match(qUpsc, /UPSC CSE/i);
  assert.equal(await buildOfficialSearchCacheKey({ query: "TNPSC Group 2" }) !== await buildOfficialSearchCacheKey({ query: "TNPSC Group IIA" }), true);

  // R7: Public web PDF staging requires review with HMAC reviewToken & NEVER mints verified_official
  const memBucket = new Map();
  const mockR2 = {
    put: async (k, v) => { memBucket.set(k, v instanceof ArrayBuffer ? new Uint8Array(v) : new Uint8Array(v)); },
    get: async (k) => memBucket.has(k) ? { arrayBuffer: async () => memBucket.get(k).slice().buffer, httpMetadata: { contentType: "application/pdf" } } : null,
    delete: async (ks) => { for (const k of Array.isArray(ks) ? ks : [ks]) memBucket.delete(k); },
  };
  const webStage = await stageOfficialSyllabusPdf(
    {
      DB: makeTestDb(),
      EMOJI_BUCKET: mockR2,
      STUDENT_JWT_SECRET: "synthetic-test-review-secret-key-0123456789",
      FIREBASE_PROJECT_ID: "eve-test",
      GEMINI_OFFICIAL_VISUAL_FREE_ENABLED: "true",
      GEMINI_API_KEY_1: "must-not-call",
    },
    ADMIN_USER,
    {
      examName: "SAT Digital",
      officialSyllabusUrl: "https://satsuite.collegeboard.org/media/pdf/assessment-framework.pdf",
      sourceKind: "web_source",
    },
    {
      deterministicDiscovery: true,
      allowOnlineDiscovery: false,
      allowVisualVerification: false,
      fetchImpl: async () => new Response(extlessPdf, { status: 200, headers: { "Content-Type": "application/pdf" } }),
    }
  );
  // EVE-4B Batch 2.1 (R1): Strictly fail-closed — external web PDFs never auto-stage or emit pendingReview popups.
  assert.equal(webStage.staged, false);
  assert.equal(webStage.pendingReview, false);
  assert.equal(webStage.reviewToken, undefined);
  assert.equal(webStage.officialVerified, false);
  assert.equal(webStage.sourceKind, "web_source");
  assert.equal(webStage.reviewReasonCode, "SOURCE_NOT_VERIFIED");
  assert.equal(webStage.discoveryStatus, "official_document_unavailable");
});

test("R7 deployment validator preserves optional Tavily keys without empty overrides", () => {
  const baseEnv = {
    CLOUDFLARE_API_TOKEN: "cf-tok-fixture",
    STUDENT_JWT_SECRET: "Zx9!qL2#mK8$vN5@pR7^wT4&yB1*cF6(eH3)jM0",
    TELEGRAM_BOT_TOKEN: "123456:ABCDEF_fixture_token",
    TELEGRAM_WEBHOOK_SECRET: "whsec_fixture_12345",
    TELEGRAM_OWNER_ID: "123456789",
    TELEGRAM_AUTH_BOT_USERNAME: "eve_fixture_bot",
    TELEGRAM_AUTH_WEBAPP_URL: "https://eve.example.com/auth",
  };
  const checked = validateDeploymentConfig(baseEnv, {}, { mode: "deploy" });
  assert.equal(checked.ok, true, JSON.stringify(checked.errors));
  assert.equal(checked.status.TAVILY_API_KEY_1, "unset");
  const payload = buildNonEmptySecretsPayload(baseEnv);
  assert.equal("TAVILY_API_KEY_1" in payload, false);
  assert.equal("TAVILY_API_KEY_2" in payload, false);
  assert.equal("TAVILY_API_KEY" in payload, false);
});

test("EVE-4B-BATCH-1.7: HMAC review token lifecycle, tamper/expiry/cross-user/replay/bare-confirm rejection, and canonical ref parity", async () => {
  const {
    extractSyllabusStorageRef,
    isPendingReviewStorageRef,
    isReviewedUnverifiedDocument,
    signSyllabusReviewToken,
    verifySyllabusReviewToken,
  } = await import("../src/services/adminSyllabusCopilot.ts");
  const { isSpamOrCoachingUrl, sanitizeCanonicalUrl } = await import("../src/services/adminAiCopilot.ts");
  const { validateOfficialSyllabusUrl } = await import("../src/util/syllabusSync.ts");

  // 1. Canonical storage ref parser parity (raw/wrapped R2, traversal, double-encoding, conflicting params)
  assert.equal(extractSyllabusStorageRef("r2://syllabi/Test_Syllabus.pdf"), "syllabi/Test_Syllabus.pdf");
  assert.equal(
    extractSyllabusStorageRef("/api/exams/e1/syllabus?k=r2%3A%2F%2Fsyllabi%2FTest_Syllabus.pdf"),
    "syllabi/Test_Syllabus.pdf"
  );
  assert.equal(extractSyllabusStorageRef("r2://other/secret.pdf"), "");
  assert.equal(extractSyllabusStorageRef("syllabi/../secret.pdf"), "");
  assert.equal(extractSyllabusStorageRef("/api/exams/e1/syllabus?k=syllabi%2F%252e%252e%2Fsecret.pdf"), "");
  assert.equal(extractSyllabusStorageRef("/api/exams/e1/syllabus?k=tg:a&ref=tg:b"), "");
  assert.equal(isPendingReviewStorageRef("syllabi/pending_review_abc123_op1.pdf"), true);
  assert.equal(isPendingReviewStorageRef("syllabi/Normal_Syllabus.pdf"), false);

  // 2. Canonical 2048-char transport URLs preserved (never truncated at 500 chars)
  const url1500 = "https://example.org/syllabus.pdf?sig=" + "x".repeat(1450);
  assert.equal(sanitizeCanonicalUrl(url1500).length, url1500.length);
  assert.equal(validateOfficialSyllabusUrl(url1500).valid, true);
  assert.equal(validateOfficialSyllabusUrl(url1500).url.length, url1500.length);
  assert.equal(validateOfficialSyllabusUrl("https://example.org/" + "y".repeat(2100)).valid, false);

  // 3. Expanded coaching/aggregator blocklist (exact host + subdomains)
  for (const badHost of ["myexams.ai", "cdn.clcsikar.com", "trackprep.in", "sub.careersadda.in", "matricbiharboard.com"]) {
    assert.equal(isSpamOrCoachingUrl(`https://${badHost}/syllabus.pdf`), true, badHost);
  }

  // 4. Stateless HMAC review token checks
  const env = { STUDENT_JWT_SECRET: "batch17-synthetic-secret-key-0123456789" };
  const now = 1_760_000_000_000;
  const sha = "a".repeat(64);
  const tok = await signSyllabusReviewToken(env, {
    v: 1,
    opId: "op_batch17_1",
    uid: "admin_1",
    perm: "manage_exams",
    sha256: sha,
    storageRef: "syllabi/pending_review_aaaa_op1.pdf",
    sourceUrl: "https://satsuite.collegeboard.org/sat.pdf",
    sourceHost: "satsuite.collegeboard.org",
    sourceKind: "web_source",
    captureMethod: "worker_fetch",
    fileName: "sat.pdf",
    sizeBytes: 1234,
    page1Heading: "SAT Assessment Framework",
    docType: "syllabus",
    reviewReason: "Review before attach",
    examId: "",
    examName: "SAT Digital",
    boardName: "College Board",
    post: "",
    department: "",
    subject: "",
    paper: "",
    stage: "",
    level: "",
    paperRole: "",
    officialYear: 2026,
    iat: now,
    exp: now + 30 * 60 * 1000,
  });
  assert.ok(tok);

  // Valid confirmation
  const okCheck = await verifySyllabusReviewToken(env, tok, {
    uid: "admin_1",
    hasManageExamsPermission: true,
    nowMs: now + 1000,
    examId: "",
    examName: "SAT Digital",
    boardName: "College Board",
    officialYear: 2026,
    enforceScopeMatch: true,
  });
  assert.equal(okCheck.ok, true);

  // Reject missing secret (fail closed)
  const noSecret = await verifySyllabusReviewToken({}, tok, { uid: "admin_1", hasManageExamsPermission: true, nowMs: now + 1000 });
  assert.equal(noSecret.ok, false);
  // Reject cross-account replay
  const wrongUid = await verifySyllabusReviewToken(env, tok, { uid: "admin_2", hasManageExamsPermission: true, nowMs: now + 1000 });
  assert.equal(wrongUid.ok, false);
  // Reject expired token
  const expired = await verifySyllabusReviewToken(env, tok, { uid: "admin_1", hasManageExamsPermission: true, nowMs: now + 31 * 60 * 1000 });
  assert.equal(expired.ok, false);
  // Reject modified scope / replay across unrelated exam
  const wrongScope = await verifySyllabusReviewToken(env, tok, {
    uid: "admin_1",
    hasManageExamsPermission: true,
    nowMs: now + 1000,
    examId: "other-exam-id",
    examName: "SAT Digital",
    boardName: "College Board",
    officialYear: 2026,
    enforceScopeMatch: true,
  });
  assert.equal(wrongScope.ok, false);
  // Reject SHA mismatch
  const wrongSha = await verifySyllabusReviewToken(env, tok, {
    uid: "admin_1",
    hasManageExamsPermission: true,
    nowMs: now + 1000,
    sha256: "b".repeat(64),
  });
  assert.equal(wrongSha.ok, false);
  // Reject tampered signature
  const tampered = tok.slice(0, -1) + (tok.endsWith("A") ? "B" : "A");
  const badSig = await verifySyllabusReviewToken(env, tampered, { uid: "admin_1", hasManageExamsPermission: true, nowMs: now + 1000 });
  assert.equal(badSig.ok, false);

  // Reject bare reviewedConfirm=true without token
  const bareRes = await stageOfficialSyllabusPdf(
    { DB: makeTestDb(), STUDENT_JWT_SECRET: "batch17-synthetic-secret-key-0123456789" },
    ADMIN_USER,
    { examName: "SAT Digital", officialSyllabusUrl: "https://satsuite.collegeboard.org/sat.pdf", sourceKind: "web_source", reviewedConfirm: true },
    { deterministicDiscovery: true, allowOnlineDiscovery: false, allowVisualVerification: false }
  );
  assert.equal(bareRes.staged, false);
  assert.equal(bareRes.failureReason, "doc_gate_rejected");

  // Confirm coaching host blocked on staging
  const coachRes = await stageOfficialSyllabusPdf(
    { DB: makeTestDb(), STUDENT_JWT_SECRET: "batch17-synthetic-secret-key-0123456789" },
    ADMIN_USER,
    { examName: "NEET", officialSyllabusUrl: "https://myexams.ai/neet-syllabus.pdf", sourceKind: "web_source" },
    { deterministicDiscovery: true, allowOnlineDiscovery: false, allowVisualVerification: false }
  );
  assert.equal(coachRes.staged, false);
  assert.equal(coachRes.failureReason, "doc_gate_rejected");

  // Reviewed attachment policy requires exact SHA + policy + UID + opId
  assert.equal(
    isReviewedUnverifiedDocument({
      sha256: sha,
      storageRef: "syllabi/Sat_Syllabus.pdf",
      sourceUrl: "https://satsuite.collegeboard.org/sat.pdf",
      verificationStatus: "admin_uploaded",
      revokedAt: null,
      verifyJson: JSON.stringify({
        reviewedAttachment: true,
        reviewPolicy: "admin-reviewed-v1",
        reviewedByUid: "admin_1",
        reviewOpId: "op_1",
        reviewedPdfSha256: sha,
      }),
    }),
    true
  );
});

test("EVE-4B-BATCH-1.7: Grade 1 alias bleed fix, NEET tiered ranking, domain-mode parity, and atomic concurrent quota reservations", async () => {
  const { expandExamSearchTokens } = await import("../src/services/examDiscoveryBudget.ts");
  const { resolveOfficialDomainPolicy } = await import("../src/services/officialExamDiscovery.ts");

  // 1. Generic worldwide "Grade 1" must NOT inject RPSC School Lecturer alias
  const genericTokens = expandExamSearchTokens("ABRSM Grade 1 Piano");
  assert.equal(genericTokens.some((t) => t.includes("rpsc")), false);
  const bareGrade1 = expandExamSearchTokens("Grade 1");
  assert.equal(bareGrade1.some((t) => t.includes("rpsc")), false);
  const bareGrade2 = expandExamSearchTokens("Grade 2");
  assert.equal(bareGrade2.some((t) => t.includes("rpsc")), false);
  // Grounded "RPSC Grade 1" MUST preserve RPSC alias
  const rpscTokens = expandExamSearchTokens("RPSC Grade 1");
  assert.equal(rpscTokens.some((t) => t.includes("rpsc school lecturer")), true);

  // 2. Domain mode parity: omitted without issuer, prefer with issuer, restrict on host_recovery
  const worldPolicy = resolveOfficialDomainPolicy({ query: "JLPT N3" });
  assert.equal(worldPolicy.includeDomains.length, 0);
  assert.equal(worldPolicy.includeDomainsMode, "");
  const rpscPolicy = resolveOfficialDomainPolicy({ query: "RPSC RAS 2026", boardName: "RPSC" });
  assert.equal(rpscPolicy.includeDomainsMode, "prefer");
  assert.ok(rpscPolicy.includeDomains.includes("rpsc.rajasthan.gov.in"));
  const hostPolicy = resolveOfficialDomainPolicy({ query: "RPSC RAS 2026", searchPurpose: "host_recovery", restrictHost: "rpsc.rajasthan.gov.in" });
  assert.equal(hostPolicy.includeDomainsMode, "restrict");
  assert.deepEqual(hostPolicy.includeDomains, ["rpsc.rajasthan.gov.in"]);

  // 3. SEO-heavy NEET fixture: official portals outrank coaching/unrelated PDFs, coaching hosts dropped
  resetTavilyStateForTests();
  const db = makeTestDb();
  let capturedBody = null;
  const neetRes = await searchOfficialExamSources({
    db,
    env: { DB: db, TAVILY_API_KEY_1: "tvly-batch17-key" },
    user: ADMIN_USER,
    request: { query: "NEET UG 2026" },
    fetchImpl: async (_url, init) => {
      capturedBody = JSON.parse(String(init?.body || "{}"));
      return new Response(
        JSON.stringify({
          results: [
            { url: "https://myexams.ai/neet-2026-syllabus.pdf", title: "NEET Syllabus PDF", content: "SEO", score: 0.99 },
            { url: "https://trackprep.in/neet.pdf", title: "NEET Prep PDF", content: "SEO", score: 0.98 },
            { url: "https://example.com/random-neet-notes.pdf", title: "Random Notes PDF", content: "blog", score: 0.95 },
            { url: "https://neet.nta.nic.in/information-bulletin/", title: "NTA NEET UG Official", content: "Official", score: 0.6 },
            { url: "https://www.nmc.org.in/neet-ug-syllabus-2026.pdf", title: "NMC NEET Syllabus 2026", content: "Official", score: 0.7 },
          ],
          usage: { credits: 1 },
        }),
        { status: 200 }
      );
    },
  });
  assert.equal(neetRes.status, "ok");
  assert.equal(neetRes.leads.some((l) => l.host.includes("myexams.ai") || l.host.includes("trackprep.in")), false);
  assert.ok(neetRes.leads[0].isOfficialAllowlisted);
  assert.ok(capturedBody.exclude_domains.includes("myexams.ai"));

  // 4. Atomic concurrent quota reservations near per-admin limit (ZERO overshoot!)
  resetTavilyStateForTests();
  const quotaDb = makeTestDb();
  let upstreamHits = 0;
  let worldWireBody = null;
  const envCap2 = { DB: quotaDb, TAVILY_API_KEY_1: "tvly-batch17-q1", TAVILY_DAILY_PER_ADMIN_CAP: "2", TAVILY_MONTHLY_CAP: "2" };
  const results = await Promise.all([
    searchOfficialExamSources({
      db: quotaDb,
      env: envCap2,
      user: ADMIN_USER,
      request: { query: "USMLE Step 1", forceRefresh: true },
      fetchImpl: async (_url, init) => {
        worldWireBody = JSON.parse(String(init?.body || "{}"));
        upstreamHits++;
        return new Response(JSON.stringify({ results: [], usage: { credits: 1 } }), { status: 200 });
      },
    }),
    searchOfficialExamSources({
      db: quotaDb,
      env: envCap2,
      user: ADMIN_USER,
      request: { query: "CFA Level 1", forceRefresh: true },
      fetchImpl: async () => { upstreamHits++; return new Response(JSON.stringify({ results: [], usage: { credits: 1 } }), { status: 200 }); },
    }),
    searchOfficialExamSources({
      db: quotaDb,
      env: envCap2,
      user: ADMIN_USER,
      request: { query: "IELTS Academic", forceRefresh: true },
      fetchImpl: async () => { upstreamHits++; return new Response(JSON.stringify({ results: [], usage: { credits: 1 } }), { status: 200 }); },
    }),
  ]);
  assert.equal(upstreamHits, 2);
  assert.equal(results.filter((r) => r.status === "quota_exceeded").length, 1);
  if (worldWireBody) {
    assert.equal("include_domains" in worldWireBody, false);
    assert.equal("include_domains_mode" in worldWireBody, false);
  }
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  extractCandidatePdfUrlsFromHtml,
  extractCandidateSubPageUrlsFromHtml,
  fetchOfficialUrlSafe,
  isAllowlistedOfficialHost,
  isBareHomepageUrl,
  isCacheableLookupResult,
  synthesizeSyllabusOutline,
  validateOfficialUrl,
  PROMPT_VERSION,
  PER_ADMIN_HOURLY_LIMIT,
  MAX_PDF_BYTES,
  resetGeminiFailoverStateForTests,
} from "../src/services/adminAiCopilot.ts";
import { stageOfficialSyllabusPdf } from "../src/services/adminSyllabusCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const LIMITED_ADMIN_EMAIL = "mod@eve.test";
const TEST_KEY = "test-gemini-secret-key-never-leak";

function createHarness(db, actorState, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorState.user) {
      c.set("user", { ...actorState.user });
    }
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));

  const env = {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY: TEST_KEY,
    GEMINI_MODEL: "gemini-2.5-flash",
    ...envOverrides,
  };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(LIMITED_ADMIN_EMAIL, now);
  sqlite
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(LIMITED_ADMIN_EMAIL, JSON.stringify(["moderate_feedback"]), "Moderator", now);
}

function geminiJsonResponse(obj, groundingUrls = []) {
  return new Response(
    JSON.stringify({
      candidates: [
        {
          content: { parts: [{ text: JSON.stringify(obj) }] },
          groundingMetadata:
            groundingUrls.length > 0
              ? { groundingChunks: groundingUrls.map((uri) => ({ web: { uri } })) }
              : undefined,
        },
      ],
    }),
    { status: 200, headers: { "Content-Type": "application/json" } }
  );
}

function samplePdfBase64(extraBytes = 64) {
  const header = new TextEncoder().encode("%PDF-1.4\n%Test Notification\n");
  const buf = new Uint8Array(header.length + extraBytes);
  buf.set(header, 0);
  buf.fill(0x20, header.length);
  let bin = "";
  for (let i = 0; i < buf.length; i += 0x8000) {
    bin += String.fromCharCode(...buf.subarray(i, Math.min(i + 0x8000, buf.length)));
  }
  return btoa(bin);
}

test("SSRF domain allowlist accepts official Indian exam hosts and rejects spoofs, http, private IPs, and unsafe redirects", async () => {
  // Allowed hosts
  for (const url of [
    "https://rpsc.rajasthan.gov.in/syllabus",
    "https://nta.ac.in/Download/Notice.pdf",
    "https://ibps.in/",
    "https://www.ibps.in/crp-po/",
    "https://sbi.co.in/web/careers",
    "https://rbi.org.in/",
    "https://cbse.gov.in/",
    "https://ctet.nic.in/",
    "https://iitk.ac.in/gate",
    "https://du.edu.in/admission",
  ]) {
    assert.doesNotThrow(() => validateOfficialUrl(url), `Should allow ${url}`);
  }

  // Rejected hosts / protocols / credentials / IPs
  for (const bad of [
    "https://rpsc.rajasthan.gov.in.evil.com/x",
    "https://fakeibps.in/",
    "http://rpsc.rajasthan.gov.in/syllabus",
    "https://127.0.0.1/admin",
    "https://169.254.169.254/latest/meta-data",
    "https://10.0.0.1/internal",
    "https://192.168.1.1/",
    "https://[::1]/",
    "https://localhost/test",
    "https://user:pass@rpsc.rajasthan.gov.in/",
    "https://gov.in/",
    "https://rpsc.rajasthan.gov.in:8443/",
  ]) {
    assert.throws(() => validateOfficialUrl(bad), `Should reject ${bad}`);
  }

  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in.evil.com"), false);
  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in"), true);

  // Unsafe redirect hop to evil domain must be rejected
  await assert.rejects(
    () =>
      fetchOfficialUrlSafe("https://rpsc.rajasthan.gov.in/start", async () =>
        new Response(null, { status: 302, headers: { Location: "https://evil.example.com/phish" } })
      ),
    (err) => err.status === 400 && err.code === "DISALLOWED_DOMAIN"
  );

  // Redirect loop exceeding 3 hops must be rejected
  await assert.rejects(
    () =>
      fetchOfficialUrlSafe("https://rpsc.rajasthan.gov.in/hop", async (url) =>
        new Response(null, { status: 302, headers: { Location: `${url}1` } })
      ),
    (err) => err.status === 400 && err.code === "TOO_MANY_REDIRECTS"
  );

  // Safe redirect within allowlist succeeds
  let calls = 0;
  const okDoc = await fetchOfficialUrlSafe("https://rpsc.rajasthan.gov.in/a", async (url) => {
    calls++;
    if (calls === 1) {
      return new Response(null, { status: 301, headers: { Location: "https://rssb.rajasthan.gov.in/b" } });
    }
    return new Response("<html><body>RPSC 2nd Grade Exam Pattern</body></html>", {
      status: 200,
      headers: { "Content-Type": "text/html" },
    });
  });
  assert.equal(calls, 2);
  assert.equal(okDoc.finalUrl, "https://rssb.rajasthan.gov.in/b");
  assert.equal(okDoc.kind, "html");
});

test("RBAC returns 401 when unauthenticated and 403 when missing manage_exams permission", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  seedAdmins(sqlite, now);

  // 401 unauthenticated
  const unauth = createHarness(d1, { user: null });
  const r401 = await unauth.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "UP Police SI" }),
  });
  assert.equal(r401.status, 401);

  // 403 admin without manage_exams
  const mod = createHarness(d1, { user: { uid: "u2", email: LIMITED_ADMIN_EMAIL, isAdmin: true } });
  const r403 = await mod.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "UP Police SI" }),
  });
  assert.equal(r403.status, 403);
});

test("Exam lookup search verifies grounding, preserves rational fractions, keeps 5th option OFF (advisory only), zero cutoffs, duplicate check, cache hit/miss & audit log", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);

  // Existing exam to test duplicate warning
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, ?, ?, ?)")
    .run("exam_existing_1", "RPSC 2nd Grade Teacher", "Teaching", 120, 100);

  let geminiCalls = 0;
  const mockFetch = async (_url, init) => {
    geminiCalls++;
    const reqBody = String(init?.body || "");
    // Ensure admin email and API key are never placed inside prompt body
    assert.equal(reqBody.includes(OWNER_EMAIL), false);
    assert.equal(reqBody.includes(TEST_KEY), false);
    assert.ok(reqBody.includes("DATA ONLY"));
    return geminiJsonResponse(
      {
        officialName: "RPSC 2nd Grade Teacher",
        conductingBoard: "Rajasthan Public Service Commission (RPSC)",
        category: "Teaching",
        isBundle: true,
        subExams: [
          {
            examName: "RPSC 2nd Grade Paper I (GK)",
            category: "Teaching",
            questionCount: 100,
            totalMarks: 200,
            timeLimitMinutes: 120,
            marksPerQuestion: "2",
            negativeMarkFraction: "1/3",
            sections: [{ name: "Rajasthan & World GK", questionCount: 100, marks: 200, timeMinutes: 120 }],
          },
          {
            examName: "RPSC 2nd Grade Paper II (Subject)",
            category: "Teaching",
            questionCount: 150,
            totalMarks: 300,
            timeLimitMinutes: 150,
            marksPerQuestion: "2",
            negativeMarkFraction: "0.33", // Should normalize to exact "1/3"
            sections: [],
          },
        ],
        questionCount: 150,
        totalMarks: 200,
        timeLimitMinutes: 120,
        marksPerQuestion: "4/3",
        negativeMarkFraction: "1/3",
        sections: [{ name: "General Knowledge", questionCount: 150, marks: 200, timeMinutes: 120 }],
        officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/",
        officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/syllabus",
        sourceUrls: ["https://fake-model-link.com/ignore"],
        cutoffs: { General: 250 }, // Must be stripped!
        scannedOrGarbled: false,
        officialYear: 2026,
        advisoryFifthOption: { suggested: true, reason: "RPSC mandates 5th option E on OMR sheets." },
      },
      ["https://rpsc.rajasthan.gov.in/syllabus"]
    );
  };

  const { req } = createHarness(
    d1,
    { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    { fetchImpl: mockFetch, now: () => now }
  );

  // First call: cache miss -> calls Gemini
  const res1 = await req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "RPSC 2nd Grade" }),
  });
  assert.equal(res1.status, 200);
  const json1 = await res1.json();
  assert.equal(json1.success, true);
  assert.equal(geminiCalls, 1);
  assert.equal(json1.data.cached, false);
  assert.equal(json1.data.verificationStatus, "verified");
  assert.deepEqual(json1.data.sourceUrls, ["https://rpsc.rajasthan.gov.in/syllabus"]);
  assert.equal(json1.data.marksPerQuestion, "4/3");
  assert.equal(json1.data.negativeMarkFraction, "1/3");
  assert.equal(json1.data.subExams[1].negativeMarkFraction, "1/3");
  assert.equal(json1.data.omrFifthOptionEnabled, false);
  assert.equal(json1.data.advisoryFifthOption.suggested, true);
  assert.equal("cutoffs" in json1.data, false);
  assert.equal(json1.data.officialYear, 2026);
  assert.deepEqual(json1.data.existingMatch, { id: "exam_existing_1", name: "RPSC 2nd Grade Teacher" });
  assert.equal(json1.data.promptVersion, PROMPT_VERSION);
  assert.equal(JSON.stringify(json1).includes(TEST_KEY), false);

  // Ensure exams table was NOT mutated
  const examCount = sqlite.prepare("SELECT COUNT(*) AS c FROM exams").get().c;
  assert.equal(examCount, 1);

  // Second call: cache hit -> zero extra Gemini calls
  const res2 = await req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "  rpsc   2nd grade " }),
  });
  assert.equal(res2.status, 200);
  const json2 = await res2.json();
  assert.equal(json2.data.cached, true);
  assert.equal(geminiCalls, 1);

  // Audit log entries created for both attempts
  const audits = sqlite
    .prepare("SELECT action_type, metadata FROM admin_audit_log WHERE action_type = 'EXAM_AI_LOOKUP' ORDER BY timestamp ASC")
    .all();
  assert.equal(audits.length, 2);
  assert.equal(JSON.parse(audits[0].metadata).cached, false);
  assert.equal(JSON.parse(audits[1].metadata).cached, true);
});

test("Rate limit enforces exact 20/hr per admin (429 + Retry-After) and global daily cap", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);

  // Seed 20 calls in the last hour
  const ins = sqlite.prepare(
    "INSERT INTO ai_copilot_usage (id, admin_email, endpoint, mode, status, model_used, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
  );
  for (let i = 0; i < PER_ADMIN_HOURLY_LIMIT; i++) {
    ins.run(`u-${i}`, OWNER_EMAIL, "/api/admin/ai/exam-lookup", "search", "ok", "gemini-2.5-flash", now - 60_000 + i * 1000);
  }

  const { req } = createHarness(
    d1,
    { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    { fetchImpl: async () => assert.fail("Must not call Gemini when rate limited"), now: () => now }
  );

  const r429 = await req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "SSC CPO", forceRefresh: true }),
  });
  assert.equal(r429.status, 429);
  assert.ok(Number(r429.headers.get("Retry-After")) >= 1);

  // Global daily cap (using a second admin email with manage_exams)
  const admin2 = "owner2@eve.test";
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(admin2, now);
  const dailyHarness = createHarness(
    d1,
    { user: { uid: "u3", email: admin2, isAdmin: true } },
    { OWNER_EMAILS: `${OWNER_EMAIL},${admin2}`, GEMINI_DAILY_CAP: "20" },
    { fetchImpl: async () => assert.fail("Must not call Gemini over daily cap"), now: () => now }
  );
  const rDaily = await dailyHarness.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Bihar Daroga" }),
  });
  assert.equal(rDaily.status, 429);
  const dj = await rDaily.json();
  assert.equal(dj.code, "DAILY_QUOTA_EXCEEDED");
});

test("PDF validation enforces %PDF- magic bytes and 5 MB 413 cap; URL mode enforces 504 timeout and invalid AI schema returns 502", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);

  const baseActor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  // 1. Missing %PDF- magic bytes -> 400
  const badMagic = createHarness(d1, baseActor, {}, { now: () => now });
  const rMagic = await badMagic.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "pdf", pdfBase64: btoa("NOT A PDF FILE"), fileName: "fake.pdf" }),
  });
  assert.equal(rMagic.status, 400);

  // 2. Oversized >5MB PDF -> 413
  const bigBuf = new Uint8Array(MAX_PDF_BYTES + 128);
  bigBuf.set(new TextEncoder().encode("%PDF-1.4\n"), 0);
  let bigBin = "";
  for (let i = 0; i < bigBuf.length; i += 0x8000) {
    bigBin += String.fromCharCode(...bigBuf.subarray(i, Math.min(i + 0x8000, bigBuf.length)));
  }
  const r413 = await badMagic.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "pdf", pdfBase64: btoa(bigBin), fileName: "huge.pdf" }),
  });
  assert.equal(r413.status, 413);

  // 3. Valid PDF -> unverified (no live grounding) & scannedOrGarbled preserved
  const pdfOk = createHarness(
    d1,
    baseActor,
    {},
    {
      now: () => now,
      fetchImpl: async () =>
        geminiJsonResponse({
          officialName: "UP Police SI",
          conductingBoard: "UPPRPB",
          category: "Police & Defence",
          questionCount: 160,
          totalMarks: 400,
          timeLimitMinutes: 120,
          marksPerQuestion: "5/2",
          negativeMarkFraction: "0",
          scannedOrGarbled: true,
          officialYear: null,
          sourceUrls: ["https://uppbpb.gov.in/"],
        }),
    }
  );
  const rPdf = await pdfOk.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "pdf", pdfBase64: samplePdfBase64(), fileName: "upsi.pdf" }),
  });
  assert.equal(rPdf.status, 200);
  const pdfJson = await rPdf.json();
  assert.equal(pdfJson.data.verificationStatus, "unverified");
  assert.equal(pdfJson.data.scannedOrGarbled, true);
  assert.equal(pdfJson.data.marksPerQuestion, "5/2");
  assert.equal(pdfJson.data.officialYear, null);

  // 4. Official URL timeout -> 504
  const timeoutHarness = createHarness(
    d1,
    baseActor,
    {},
    {
      now: () => now,
      fetchImpl: async () => {
        const err = new Error("Aborted");
        err.name = "AbortError";
        throw err;
      },
    }
  );
  const r504 = await timeoutHarness.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "url", officialUrl: "https://ssc.gov.in/notice" }),
  });
  assert.equal(r504.status, 504);

  // 5. Invalid AI JSON schema -> 502
  const badSchemaHarness = createHarness(
    d1,
    baseActor,
    {},
    {
      now: () => now,
      fetchImpl: async (url) => {
        if (String(url).startsWith("https://ssc.gov.in")) {
          return new Response("<html><body>SSC CPO</body></html>", { status: 200, headers: { "Content-Type": "text/html" } });
        }
        return geminiJsonResponse({ badField: true });
      },
    }
  );
  const r502 = await badSchemaHarness.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "url", officialUrl: "https://ssc.gov.in/cpo" }),
  });
  assert.equal(r502.status, 502);
  const j502 = await r502.json();
  assert.equal(j502.code, "AI_INVALID_OUTPUT");
});

test("Grounding unavailable on free Gemini key returns clean non-crash response; 2-step fallback works when schema+tool rejected", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  // 1. Grounding unavailable on free Gemini key seamlessly falls back to non-grounded on SAME key (unverified)
  const noGround = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (_url, init) => {
        const body = JSON.parse(String(init?.body || "{}"));
        if (Array.isArray(body.tools) && body.tools.length > 0) {
          return new Response("Search grounding is not supported on this key", { status: 403 });
        }
        return geminiJsonResponse({
          officialName: "DSSSB PRT",
          conductingBoard: "DSSSB",
          category: "Teaching",
          questionCount: 200,
          totalMarks: 200,
          timeLimitMinutes: 120,
          marksPerQuestion: "1",
          negativeMarkFraction: "1/4",
          officialYear: 2026,
        });
      },
    }
  );
  const rNoGround = await noGround.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "DSSSB PRT" }),
  });
  assert.equal(rNoGround.status, 200);
  const jNoGround = await rNoGround.json();
  assert.equal(jNoGround.data.officialName, "DSSSB PRT");
  assert.equal(jNoGround.data.verificationStatus, "unverified");
  assert.equal(jNoGround.data.negativeMarkFraction, "1/4");

  // 2. 2-step fallback (schema+tool rejected with 400 -> step1 grounded text -> step2 JSON)
  resetGeminiFailoverStateForTests();
  let step = 0;
  const twoStep = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async () => {
        step++;
        if (step === 1) {
          return new Response("controlled generation responseMimeType is not supported with google_search tool", { status: 400 });
        }
        if (step === 2) {
          return new Response(
            JSON.stringify({
              candidates: [
                {
                  content: { parts: [{ text: "DSSSB PRT has 200 questions, 200 marks, 120 minutes, 1/4 negative." }] },
                  groundingMetadata: { groundingChunks: [{ web: { uri: "https://dsssb.delhi.gov.in/notices/prt-syllabus.pdf" } }] },
                },
              ],
            }),
            { status: 200, headers: { "Content-Type": "application/json" } }
          );
        }
        return geminiJsonResponse({
          officialName: "DSSSB PRT",
          conductingBoard: "DSSSB",
          category: "Teaching",
          questionCount: 200,
          totalMarks: 200,
          timeLimitMinutes: 120,
          marksPerQuestion: "1",
          negativeMarkFraction: "1/4",
          officialYear: 2026,
        });
      },
    }
  );
  const rTwo = await twoStep.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "DSSSB PRT", forceRefresh: true }),
  });
  assert.equal(rTwo.status, 200);
  assert.equal(step, 3);
  const jTwo = await rTwo.json();
  assert.equal(jTwo.data.verificationStatus, "verified");
  assert.equal(jTwo.data.negativeMarkFraction, "1/4");
  assert.deepEqual(jTwo.data.sourceUrls, ["https://dsssb.delhi.gov.in/notices/prt-syllabus.pdf"]);
});

test("Pack 14 R5: unverified/bare-homepage cache entries are bypassed & never cached; bare homepage triggers 2nd deep-PDF search; syllabusOutline synthesized", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_500_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  // Unit helper checks
  assert.equal(isBareHomepageUrl("https://police.rajasthan.gov.in/"), true);
  assert.equal(isBareHomepageUrl("https://police.rajasthan.gov.in"), true);
  assert.equal(isBareHomepageUrl("https://police.rajasthan.gov.in/uploads/syllabus.pdf"), false);
  assert.equal(isCacheableLookupResult({ officialName: "Test", verificationStatus: "unverified", officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/s.pdf", syllabusOutline: "Unit 1" }), false);
  assert.equal(isCacheableLookupResult({ officialName: "Test", verificationStatus: "verified", officialSyllabusUrl: "https://police.rajasthan.gov.in/", syllabusOutline: "Unit 1" }), false);
  const synthesized = synthesizeSyllabusOutline("", [{ name: "Rajasthan GK", questionCount: 60, marks: 60, timeMinutes: 45 }], [], "Rajasthan Police");
  assert.ok(synthesized.includes("Unit 1: Rajasthan GK"));

  // D1: Seed stale unverified cache row directly in ai_copilot_cache and verify it is treated as cache MISS
  const normBytes = new TextEncoder().encode("ssc gd constable");
  const digest = await crypto.subtle.digest("SHA-256", normBytes);
  const keyHash = Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");
  const staleKey = `${PROMPT_VERSION}:search:${keyHash}`;
  sqlite.prepare(
    `INSERT INTO ai_copilot_cache (cache_key, kind, response_json, model_used, prompt_version, created_at, expires_at)
     VALUES (?, 'search', ?, 'gemini-2.5-flash', ?, ?, ?)`
  ).run(
    staleKey,
    JSON.stringify({
      officialName: "SSC GD Constable",
      conductingBoard: "SSC",
      category: "Police & Defence",
      questionCount: 80,
      totalMarks: 160,
      timeLimitMinutes: 60,
      marksPerQuestion: "2",
      negativeMarkFraction: "1/8",
      sections: [],
      syllabusOutline: "",
      officialWebsiteUrl: "https://ssc.gov.in/",
      officialSyllabusUrl: "",
      sourceUrls: [],
      verificationStatus: "unverified",
      modelUsed: "gemini-2.5-flash",
      promptVersion: PROMPT_VERSION,
      fetchedAt: now - 1000,
    }),
    PROMPT_VERSION,
    now - 1000,
    now + 86_400_000
  );

  let gdCalls = 0;
  const hUnv = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (_url, init) => {
        gdCalls++;
        const body = JSON.parse(String(init?.body || "{}"));
        if (Array.isArray(body.tools) && body.tools.length > 0) {
          return new Response("Search grounding is not supported on this key", { status: 403 });
        }
        return geminiJsonResponse({
          officialName: "SSC GD Constable",
          conductingBoard: "SSC",
          category: "Police & Defence",
          questionCount: 80,
          totalMarks: 160,
          timeLimitMinutes: 60,
          marksPerQuestion: "2",
          negativeMarkFraction: "1/8",
          sections: [{ name: "Elementary Mathematics", questionCount: 20, marks: 40, timeMinutes: null }],
        });
      },
    }
  );

  // Call 1 MUST bypass stale unverified cache row (cached === false) and synthesize outline from sections
  const rUnv1 = await hUnv.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "SSC GD Constable" }),
  });
  assert.equal(rUnv1.status, 200);
  const jUnv1 = await rUnv1.json();
  assert.equal(jUnv1.data.cached, false);
  assert.equal(jUnv1.data.verificationStatus, "unverified");
  assert.ok(jUnv1.data.syllabusOutline.includes("Unit 1: Elementary Mathematics"));

  // Call 2 MUST NOT hit cache either because unverified response is never cached
  const rUnv2 = await hUnv.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "SSC GD Constable" }),
  });
  assert.equal(rUnv2.status, 200);
  const jUnv2 = await rUnv2.json();
  assert.equal(jUnv2.data.cached, false);
  assert.ok(gdCalls >= 3);

  // D2: Bare homepage ("https://police.rajasthan.gov.in/") triggers 2nd Gemini search querying official syllabus pdf and finds .pdf
  resetGeminiFailoverStateForTests();
  let searchPrompts = [];
  const hDeep = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          const promptText = String(body?.contents?.[0]?.parts?.[0]?.text || "");
          searchPrompts.push(promptText);
          if (promptText.includes("official syllabus pdf")) {
            return geminiJsonResponse(
              {
                officialSyllabusUrl: "https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf",
                sourceUrls: ["https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf"],
                topicsSummary: "Unit 1: Reasoning & Logical Thinking\nUnit 2: Rajasthan History & Polity",
              },
              ["https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf"]
            );
          }
          return geminiJsonResponse(
            {
              officialName: "Rajasthan Police Constable",
              conductingBoard: "Rajasthan Police",
              category: "Police & Defence",
              questionCount: 150,
              totalMarks: 150,
              timeLimitMinutes: 120,
              marksPerQuestion: "1",
              negativeMarkFraction: "1/4",
              sections: [
                { name: "Reasoning & Computer Knowledge", questionCount: 60, marks: 60, timeMinutes: null },
                { name: "General Knowledge & Science", questionCount: 45, marks: 45, timeMinutes: null },
              ],
              officialWebsiteUrl: "https://police.rajasthan.gov.in/",
              officialSyllabusUrl: "https://police.rajasthan.gov.in/",
              sourceUrls: ["https://police.rajasthan.gov.in/"],
              officialYear: 2026,
            },
            ["https://police.rajasthan.gov.in/"]
          );
        }
        if (s === "https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf") {
          return new Response(new TextEncoder().encode("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n"), {
            status: 200,
            headers: { "Content-Type": "application/pdf" },
          });
        }
        return new Response("<html><body>Rajasthan Police</body></html>", {
          status: 200,
          headers: { "Content-Type": "text/html" },
        });
      },
    }
  );

  const rDeep = await hDeep.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Rajasthan Police Constable" }),
  });
  assert.equal(rDeep.status, 200);
  const jDeep = await rDeep.json();
  assert.equal(searchPrompts.length, 2);
  assert.ok(searchPrompts[1].includes('"Rajasthan Police Constable" official syllabus pdf'));
  assert.equal(jDeep.data.verificationStatus, "verified");
  assert.equal(jDeep.data.verifiedByLiveFetch, true);
  assert.equal(jDeep.data.officialSyllabusUrl, "https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf");
  assert.ok(jDeep.data.syllabusOutline.length > 0);
});

test("Pack 16 R2: Rajasthan Police Constable geo-blocked/403 portal keeps grounded official verified status, sets workerFetchTimedOut, prefers deep .pdf, bypasses stale bare-homepage cache, and keeps ungrounded/non-official unverified", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_771_000_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  // Seed stale bare-homepage cache row (even marked verified) and assert bypass
  const rajBytes = new TextEncoder().encode("rajasthan police constable");
  const rajDigest = await crypto.subtle.digest("SHA-256", rajBytes);
  const rajKey = `${PROMPT_VERSION}:search:${Array.from(new Uint8Array(rajDigest)).map((b) => b.toString(16).padStart(2, "0")).join("")}`;
  sqlite.prepare(
    `INSERT INTO ai_copilot_cache (cache_key, kind, response_json, model_used, prompt_version, created_at, expires_at)
     VALUES (?, 'search', ?, 'gemini-2.5-flash', ?, ?, ?)`
  ).run(
    rajKey,
    JSON.stringify({
      officialName: "Rajasthan Police Constable",
      conductingBoard: "Rajasthan Police",
      category: "Police & Defence",
      questionCount: 150,
      totalMarks: 150,
      timeLimitMinutes: 120,
      marksPerQuestion: "1",
      negativeMarkFraction: "1/4",
      sections: [{ name: "Reasoning", questionCount: 60, marks: 60, timeMinutes: null }],
      syllabusOutline: "Unit 1: Reasoning",
      officialWebsiteUrl: "https://police.rajasthan.gov.in/",
      officialSyllabusUrl: "https://police.rajasthan.gov.in/",
      sourceUrls: ["https://police.rajasthan.gov.in/"],
      verificationStatus: "verified",
      modelUsed: "gemini-2.5-flash",
      promptVersion: PROMPT_VERSION,
      fetchedAt: now - 1000,
    }),
    PROMPT_VERSION,
    now - 1000,
    now + 86_400_000
  );

  // Case 1: Grounded .gov.in portal + 403/timeout on live Worker fetch, deep search returns .pdf URL (also 403 geo-blocked)
  const prompts = [];
  const geoBlockedWithDeepPdf = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          const promptText = String(body?.contents?.[0]?.parts?.[0]?.text || "");
          prompts.push(promptText);
          if (promptText.includes("official syllabus pdf")) {
            return geminiJsonResponse(
              {
                officialSyllabusUrl: "https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf",
                sourceUrls: ["https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf"],
                topicsSummary: "Unit 1: Reasoning & Computer\nUnit 2: Rajasthan GK",
              },
              ["https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf"]
            );
          }
          return geminiJsonResponse(
            {
              officialName: "Rajasthan Police Constable",
              conductingBoard: "Rajasthan Police",
              category: "Police & Defence",
              questionCount: 150,
              totalMarks: 150,
              timeLimitMinutes: 120,
              marksPerQuestion: "1",
              negativeMarkFraction: "1/4",
              sections: [{ name: "Reasoning & Computer", questionCount: 60, marks: 60, timeMinutes: null }],
              officialWebsiteUrl: "https://police.rajasthan.gov.in/",
              officialSyllabusUrl: "https://police.rajasthan.gov.in/",
              sourceUrls: ["https://police.rajasthan.gov.in/"],
              officialYear: 2026,
            },
            ["https://police.rajasthan.gov.in/"]
          );
        }
        if (s === "https://police.rajasthan.gov.in/") {
          const err = new Error("Timed out");
          err.name = "AbortError";
          throw err;
        }
        return new Response("Forbidden - geo-blocked", { status: 403 });
      },
    }
  );

  const r1 = await geoBlockedWithDeepPdf.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Rajasthan Police Constable" }),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.cached, false);
  assert.equal(prompts.length, 2);
  assert.ok(prompts[1].includes("site:police.rajasthan.gov.in filetype:pdf"));
  assert.equal(j1.data.verificationStatus, "verified");
  assert.equal(j1.data.verifiedByLiveFetch, false);
  assert.equal(j1.data.workerFetchTimedOut, true);
  assert.equal(j1.data.officialSyllabusUrl, "https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf");
  assert.ok(j1.data.verificationWarning.includes("geo-block"));

  // Case 2: Grounded bare homepage only (deep search finds no PDF) + 403 -> stays verified, workerFetchTimedOut=true, NOT cached
  resetGeminiFailoverStateForTests();
  const bareOnly = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          const promptText = String(body?.contents?.[0]?.parts?.[0]?.text || "");
          if (promptText.includes("official syllabus pdf")) {
            return geminiJsonResponse({ officialSyllabusUrl: "", sourceUrls: [], topicsSummary: "" }, []);
          }
          return geminiJsonResponse(
            {
              officialName: "Rajasthan Police SI",
              conductingBoard: "RPSC",
              category: "Police & Defence",
              questionCount: 200,
              totalMarks: 400,
              timeLimitMinutes: 120,
              marksPerQuestion: "2",
              negativeMarkFraction: "1/3",
              officialWebsiteUrl: "https://police.rajasthan.gov.in/",
              officialSyllabusUrl: "https://police.rajasthan.gov.in/",
              sourceUrls: ["https://police.rajasthan.gov.in/"],
            },
            ["https://police.rajasthan.gov.in/"]
          );
        }
        return new Response("Forbidden - geo-blocked", { status: 403 });
      },
    }
  );
  const rBare1 = await bareOnly.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Rajasthan Police SI" }),
  });
  const jBare1 = await rBare1.json();
  assert.equal(rBare1.status, 200);
  assert.equal(jBare1.data.verificationStatus, "verified");
  assert.equal(jBare1.data.workerFetchTimedOut, true);
  assert.equal(isCacheableLookupResult(jBare1.data), false);

  const rBare2 = await bareOnly.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Rajasthan Police SI" }),
  });
  const jBare2 = await rBare2.json();
  assert.equal(jBare2.data.cached, false);

  // Case 3: Non-official / ungrounded domain stays unverified even if Gemini mentions a .gov.in URL without grounding
  resetGeminiFailoverStateForTests();
  const ungrounded = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          if (Array.isArray(body.tools) && body.tools.length > 0) {
            return new Response("Search grounding is not supported on this key", { status: 403 });
          }
          return geminiJsonResponse({
            officialName: "Ungrounded Portal Exam",
            conductingBoard: "State Board",
            category: "General",
            questionCount: 100,
            totalMarks: 100,
            timeLimitMinutes: 90,
            marksPerQuestion: "1",
            negativeMarkFraction: "0",
            officialWebsiteUrl: "https://police.rajasthan.gov.in/",
            officialSyllabusUrl: "https://police.rajasthan.gov.in/",
            sourceUrls: ["https://fake-coaching.example.com/syllabus.pdf"],
          });
        }
        return new Response("Forbidden", { status: 403 });
      },
    }
  );
  const rUng = await ungrounded.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Ungrounded Portal Exam" }),
  });
  const jUng = await rUng.json();
  assert.equal(rUng.status, 200);
  assert.equal(jUng.data.verificationStatus, "unverified");
  assert.equal(jUng.data.workerFetchTimedOut, true);
  assert.equal(isCacheableLookupResult({ officialName: "Test", verificationStatus: "verified", officialSyllabusUrl: "https://evil.example.com/s.pdf", syllabusOutline: "Unit 1" }), false);
});

test("examLookup_deepGovInHtmlPathWithWorker403_returnsVerifiedAndTriggersDeepPdfSearch", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_771_100_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  const deepPrompts = [];
  const h = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          const promptText = String(body?.contents?.[0]?.parts?.[0]?.text || "");
          deepPrompts.push(promptText);
          if (Array.isArray(body.tools) && body.tools.length > 0 && !promptText.includes("official syllabus pdf")) {
            return new Response("Search grounding is not supported on this key", { status: 403 });
          }
          if (promptText.includes("official syllabus pdf")) {
            return geminiJsonResponse(
              {
                officialSyllabusUrl: "http://police.rajasthan.gov.in/raj/police/constable_syllabus_2026.pdf",
                sourceUrls: ["http://police.rajasthan.gov.in/raj/police/constable_syllabus_2026.pdf"],
                topicsSummary: "Unit 1: Reasoning\nUnit 2: Rajasthan GK",
              },
              []
            );
          }
          return geminiJsonResponse({
            officialName: "Rajasthan Police Constable",
            conductingBoard: "Rajasthan Police Recruitment and Promotion Board",
            category: "Police & Defence",
            questionCount: 150,
            totalMarks: 150,
            timeLimitMinutes: 120,
            marksPerQuestion: "1",
            negativeMarkFraction: "1/4",
            sections: [{ name: "Reasoning & Computer", questionCount: 60, marks: 60, timeMinutes: null }],
            officialWebsiteUrl: "https://police.rajasthan.gov.in/",
            officialSyllabusUrl: "https://police.rajasthan.gov.in/raj/police/constable-syllabus",
            sourceUrls: ["https://police.rajasthan.gov.in/raj/police/constable-syllabus"],
          });
        }
        return new Response("Forbidden - geo-blocked", { status: 403 });
      },
    }
  );

  const res = await h.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Rajasthan Police Constable" }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.verificationStatus, "verified");
  assert.equal(json.data.workerFetchTimedOut, true);
  assert.ok(deepPrompts.some((p) => p.includes("site:police.rajasthan.gov.in filetype:pdf")));
  assert.equal(json.data.officialSyllabusUrl, "https://police.rajasthan.gov.in/raj/police/constable_syllabus_2026.pdf");
});

test("syllabusDiscovery_govInHtmlAttrsIframeAndSubPage_extractsAndStagesPdf", async () => {
  const html = `
    <html><body>
      <a href="/raj/police/recruitment-syllabus">Constable Recruitment Syllabus</a>
      <button data-href="http://police.rajasthan.gov.in/uploads/constable syllabus.pdf">Download</button>
      <iframe src="/embed/viewer.pdf?doc=syllabus"></iframe>
      <a href="https://evil.example.com/syllabus.pdf">Fake</a>
      <a href="/tender/tender_notice.pdf">Tender</a>
    </body></html>
  `;
  const pdfLinks = extractCandidatePdfUrlsFromHtml(
    html,
    "https://police.rajasthan.gov.in/raj/police/home",
    ["Rajasthan Police Constable"]
  );
  assert.ok(pdfLinks.includes("https://police.rajasthan.gov.in/uploads/constable%20syllabus.pdf"));
  assert.ok(pdfLinks.includes("https://police.rajasthan.gov.in/embed/viewer.pdf?doc=syllabus"));
  assert.equal(pdfLinks.some((u) => u.includes("evil.example.com")), false);

  const subPages = extractCandidateSubPageUrlsFromHtml(
    html,
    "https://police.rajasthan.gov.in/raj/police/home",
    ["Rajasthan Police Constable"]
  );
  assert.deepEqual(subPages, ["https://police.rajasthan.gov.in/raj/police/recruitment-syllabus"]);

  // Verify 1-hop sub-page HTML->PDF extraction and safe HTTP->HTTPS redirect upgrade in stageOfficialSyllabusPdf
  const { d1, sqlite } = isolatedD1();
  const now = 1_771_150_000_000;
  seedAdmins(sqlite, now);
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    TELEGRAM_BOT_TOKEN: "123:TOK",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
  };
  const pdfBytes = new TextEncoder().encode("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n");
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes("api.telegram.org") && String(url).includes("/sendDocument")) {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 888, document: { file_id: "TG_PACK17_888" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url);
  };
  let staged;
  try {
    staged = await stageOfficialSyllabusPdf(
      env,
      { uid: "u1", email: OWNER_EMAIL, isAdmin: true },
      {
        officialSyllabusUrl: "https://police.rajasthan.gov.in/raj/police/home",
        officialWebsiteUrl: "https://police.rajasthan.gov.in/",
        examName: "Rajasthan Police Constable",
      },
      {
        now: () => now,
        fetchImpl: async (url) => {
          const s = String(url);
          if (s === "https://police.rajasthan.gov.in/raj/police/home") {
            return new Response(
              `<html><body><a href="/raj/police/constable-recruitment">Constable Recruitment</a></body></html>`,
              { status: 200, headers: { "Content-Type": "text/html" } }
            );
          }
          if (s === "https://police.rajasthan.gov.in/raj/police/constable-recruitment") {
            return new Response(null, {
              status: 302,
              headers: { Location: "http://police.rajasthan.gov.in/raj/police/recruitment-details" },
            });
          }
          if (s === "https://police.rajasthan.gov.in/raj/police/recruitment-details") {
            return new Response(
              `<html><body><button data-url="/uploads/raj_constable_syllabus.pdf">Syllabus</button></body></html>`,
              { status: 200, headers: { "Content-Type": "text/html" } }
            );
          }
          if (s === "https://police.rajasthan.gov.in/uploads/raj_constable_syllabus.pdf") {
            return new Response(pdfBytes, {
              status: 200,
              headers: { "Content-Type": "application/pdf" },
            });
          }
          return new Response("Not found", { status: 404 });
        },
      }
    );
  } finally {
    globalThis.fetch = origFetch;
  }
  assert.equal(staged.staged, true);
  assert.equal(staged.officialSyllabusUrl, "https://police.rajasthan.gov.in/uploads/raj_constable_syllabus.pdf");
  assert.ok(String(staged.syllabusUrl || "").includes("/api/admin/ai/syllabus-stage/preview?k="));
});

test("examLookup_nonOfficialDomainWithWorker403_staysUnverified", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = 1_771_200_000_000;
  seedAdmins(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } };

  const h = createHarness(
    d1,
    actor,
    {},
    {
      now: () => now,
      fetchImpl: async (url, init) => {
        const s = String(url);
        if (s.includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(String(init?.body || "{}"));
          if (Array.isArray(body.tools) && body.tools.length > 0) {
            return new Response("Search grounding is not supported on this key", { status: 403 });
          }
          return geminiJsonResponse({
            officialName: "Unofficial Coaching Mock Exam",
            conductingBoard: "Private Coaching",
            category: "General",
            questionCount: 100,
            totalMarks: 100,
            timeLimitMinutes: 60,
            marksPerQuestion: "1",
            negativeMarkFraction: "0",
            officialWebsiteUrl: "https://unofficial-coaching.example.com/",
            officialSyllabusUrl: "https://unofficial-coaching.example.com/syllabus/constable.pdf",
            sourceUrls: ["https://unofficial-coaching.example.com/syllabus/constable.pdf"],
          });
        }
        return new Response("Forbidden", { status: 403 });
      },
    }
  );

  const res = await h.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "Unofficial Coaching Mock Exam" }),
  });
  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.data.verificationStatus, "unverified");
  assert.equal(isCacheableLookupResult(json.data), false);
});


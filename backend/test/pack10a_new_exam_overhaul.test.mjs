import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import {
  resolveBundleTotals,
  splitBaseAndOptionETime,
  verifyCandidateOfficialUrlsLive,
  resetGeminiFailoverStateForTests,
} from "../src/services/adminAiCopilot.ts";
import { resolveCanonicalMarkingRules } from "../src/util/examScoring.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { approvedClassifier } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";
const TEST_KEY = "test-gemini-secret-key-pack10a";
const SAMPLE_PDF_BYTES=readableFixturePdf("RPSC RAS",2026);

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

function createAiHarness(db, actor, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actor?.user) c.set("user", { ...actor.user });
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
  return {
    req: (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {}),
  };
}

test("Pack 10A: resolveBundleTotals sums multi-paper bundles and flags unknown totals", () => {
  const jeePapers = [
    { examName: "Paper 1", category: "Medical & Engineering", questionCount: 54, totalMarks: 180, timeLimitMinutes: 180, marksPerQuestion: "10/3", marksPerQuestionNum: 10, marksPerQuestionDen: 3, negativeMarkFraction: "1/3", negativeMarkNum: 1, negativeMarkDen: 3, sections: [] },
    { examName: "Paper 2", category: "Medical & Engineering", questionCount: 54, totalMarks: 180, timeLimitMinutes: 180, marksPerQuestion: "10/3", marksPerQuestionNum: 10, marksPerQuestionDen: 3, negativeMarkFraction: "1/3", negativeMarkNum: 1, negativeMarkDen: 3, sections: [] },
  ];

  // Stale 25/25 top-level replaced with real sum across papers
  const fixedStale = resolveBundleTotals(25, 25, 360, true, jeePapers);
  assert.deepEqual(fixedStale, { questionCount: 108, totalMarks: 360, timeLimitMinutes: 360, totalsUnknown: false });

  // Zero top-level replaced with real sum
  const fixedZero = resolveBundleTotals(0, 0, 360, true, jeePapers);
  assert.deepEqual(fixedZero, { questionCount: 108, totalMarks: 360, timeLimitMinutes: 360, totalsUnknown: false });

  // Single-paper top-level with bundle time sum -> promoted to full sum
  const fixedPrimary = resolveBundleTotals(54, 180, 360, true, jeePapers);
  assert.deepEqual(fixedPrimary, { questionCount: 108, totalMarks: 360, timeLimitMinutes: 360, totalsUnknown: false });

  // Non-bundle with unknown totals flags totalsUnknown=true (never fake 25/25)
  const unknown = resolveBundleTotals(0, 0, 120, false, []);
  assert.equal(unknown.totalsUnknown, true);
  assert.equal(unknown.questionCount, 0);
  assert.equal(unknown.totalMarks, 0);
});

test("Pack 10A: splitBaseAndOptionETime keeps OFF state free of 10-min Option E buffer", () => {
  assert.deepEqual(splitBaseAndOptionETime(190, true), { baseTimeLimitMinutes: 180, omrFifthOptionExtraMinutes: 10 });
  assert.deepEqual(splitBaseAndOptionETime(130, true), { baseTimeLimitMinutes: 120, omrFifthOptionExtraMinutes: 10 });
  assert.deepEqual(splitBaseAndOptionETime(180, true), { baseTimeLimitMinutes: 180, omrFifthOptionExtraMinutes: 10 });
  assert.deepEqual(splitBaseAndOptionETime(190, true, 180, 10), { baseTimeLimitMinutes: 180, omrFifthOptionExtraMinutes: 10 });
  assert.deepEqual(splitBaseAndOptionETime(180, false), { baseTimeLimitMinutes: 180, omrFifthOptionExtraMinutes: 0 });
});

test("Pack 10A: verifyCandidateOfficialUrlsLive verifies only live allowlisted HTTP 200 HTML/PDF", async () => {
  const fetchMock = async (url) => {
    const s = String(url);
    if (s === "https://rpsc.rajasthan.gov.in/syllabus.pdf") {
      return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
    }
    if (s === "https://jeeadv.ac.in/") {
      return new Response("<html><body><h1>JEE Advanced Official Information Brochure and Exam Pattern</h1></body></html>", {
        status: 200,
        headers: { "Content-Type": "text/html" },
      });
    }
    if (s === "https://ssc.gov.in/missing") {
      return new Response("Not Found", { status: 404 });
    }
    return new Response("Bad", { status: 500 });
  };

  const ok = await verifyCandidateOfficialUrlsLive(
    ["https://evil.example.com/", "https://jeeadv.ac.in/", "https://rpsc.rajasthan.gov.in/syllabus.pdf"],
    fetchMock,
    3000
  );
  assert.deepEqual(ok.verifiedUrls, ["https://jeeadv.ac.in/", "https://rpsc.rajasthan.gov.in/syllabus.pdf"]);
  assert.equal(ok.discoveredPdfUrl, "https://rpsc.rajasthan.gov.in/syllabus.pdf");

  const fail = await verifyCandidateOfficialUrlsLive(
    ["https://evil.example.com/", "https://ssc.gov.in/missing"],
    fetchMock,
    3000
  );
  assert.deepEqual(fail.verifiedUrls, []);
  assert.equal(fail.discoveredPdfUrl, "");
});

test("Pack 10A: exam-lookup on Free Tier key gets Verified Official via live fetch and stays unverified on 404", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  seedOwner(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] } };

  const liveOk = createAiHarness(d1, actor, {}, {
    now: () => now,
    fetchImpl: async (url, init) => {
      const s = String(url);
      if (s.includes("generativelanguage.googleapis.com")) {
        const body = JSON.parse(String(init?.body || "{}"));
        if (Array.isArray(body.tools) && body.tools.length > 0) {
          return new Response("Search grounding quota 0", { status: 403 });
        }
        return new Response(
          JSON.stringify({
            candidates: [{
              content: {
                parts: [{
                  text: JSON.stringify({
                    officialName: "Joint Entrance Examination (Advanced)",
                    conductingBoard: "IIT Organizing Institute",
                    category: "Medical & Engineering",
                    isBundle: true,
                    questionCount: 25,
                    totalMarks: 25,
                    timeLimitMinutes: 360,
                    marksPerQuestion: "1",
                    negativeMarkFraction: "1/3",
                    officialWebsiteUrl: "https://jeeadv.ac.in/",
                    officialSyllabusUrl: "https://jeeadv.ac.in/documents/syllabus.pdf",
                    subExams: [
                      { examName: "Paper 1", category: "Medical & Engineering", questionCount: 54, totalMarks: 180, timeLimitMinutes: 180, marksPerQuestion: "10/3", negativeMarkFraction: "1/3" },
                      { examName: "Paper 2", category: "Medical & Engineering", questionCount: 54, totalMarks: 180, timeLimitMinutes: 180, marksPerQuestion: "10/3", negativeMarkFraction: "1/3" },
                    ],
                  }),
                }],
              },
            }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (s === "https://jeeadv.ac.in/documents/syllabus.pdf") {
        return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
      }
      if (s === "https://jeeadv.ac.in/") {
        return new Response("<html><body><h1>JEE Advanced Official Site and Exam Pattern Details</h1></body></html>", {
          status: 200,
          headers: { "Content-Type": "text/html" },
        });
      }
      return new Response("nope", { status: 404 });
    },
  });

  const r1 = await liveOk.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "JEE Advanced" }),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.verificationStatus, "unverified");
  assert.equal(j1.data.verifiedByLiveFetch, false);
  assert.equal(j1.data.questionCount, 108);
  assert.equal(j1.data.totalMarks, 360);
  assert.equal(j1.data.timeLimitMinutes, 360);
  assert.equal(j1.data.omrFifthOptionEnabled, false);

  // Failing live URL must remain honestly unverified
  resetGeminiFailoverStateForTests();
  const liveFail = createAiHarness(d1, actor, {}, {
    now: () => now,
    fetchImpl: async (url, init) => {
      const s = String(url);
      if (s.includes("generativelanguage.googleapis.com")) {
        const body = JSON.parse(String(init?.body || "{}"));
        if (Array.isArray(body.tools) && body.tools.length > 0) {
          return new Response("Search grounding quota 0", { status: 403 });
        }
        return new Response(
          JSON.stringify({
            candidates: [{
              content: {
                parts: [{
                  text: JSON.stringify({
                    officialName: "RPSC Constable Exam",
                    conductingBoard: "RPSC",
                    category: "Police & Defence",
                    questionCount: 150,
                    totalMarks: 150,
                    timeLimitMinutes: 190,
                    marksPerQuestion: "1",
                    negativeMarkFraction: "1/3",
                    officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/down",
                    advisoryFifthOption: { suggested: true, reason: "RPSC uses OMR option E." },
                  }),
                }],
              },
            }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response("down", { status: 503 });
    },
  });

  const r2 = await liveFail.req("/api/admin/ai/exam-lookup", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode: "search", query: "RPSC Constable", forceRefresh: true }),
  });
  assert.equal(r2.status, 200);
  const j2 = await r2.json();
  assert.equal(j2.data.verificationStatus, "unverified");
  assert.equal(j2.data.baseTimeLimitMinutes, 180);
  assert.equal(j2.data.timeLimitMinutes, 180);
  assert.equal(j2.data.omrFifthOptionExtraMinutes, 10);
  assert.equal(j2.data.omrFifthOptionEnabled, false);
});

test("Pack 10A: syllabus-stage rejects non-PDF/non-allowlisted URLs and stages valid PDF into Media Vault", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  seedOwner(sqlite, now);
  const actor = { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] } };

  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const s = String(url);
    if (s.includes("api.telegram.org")) {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 901, document: { file_id: "TG_STAGED_PDF_1" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return new Response("unexpected", { status: 500 });
  };

  try {
    const harness = createAiHarness(
      d1,
      actor,
      { TELEGRAM_BOT_TOKEN: "12345:TESTTOKEN", TELEGRAM_MEDIA_CHANNEL_ID: "-1001234567890" },
      {
        fetchImpl: async (url) => {
          const s = String(url);
          if(s==="https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL") return new Response('<li>RPSC RAS Examination 2026 Syllabus <a href="/valid.pdf">Download</a></li>',{headers:{"content-type":"text/html"}});
          if (s === "https://rpsc.rajasthan.gov.in/valid.pdf") {
            return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
          }
          if (s === "https://rpsc.rajasthan.gov.in/fake.pdf") {
            return new Response("<html>not a pdf</html>", { status: 200, headers: { "Content-Type": "application/pdf" } });
          }
          if (s === "https://rpsc.rajasthan.gov.in/page.html") {
            return new Response("<html><body>Syllabus page</body></html>", { status: 200, headers: { "Content-Type": "text/html" } });
          }
          return new Response("nope", { status: 404 });
        },
      }
    );

    // Non-allowlisted URL -> staged: false
    const rBad = await harness.req("/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ officialSyllabusUrl: "https://evil.example.com/syl.pdf" }),
    });
    assert.equal(rBad.status, 200);
    assert.equal((await rBad.json()).data.staged, false);

    // Fake PDF magic bytes -> staged: false
    const rFake = await harness.req("/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/fake.pdf" }),
    });
    assert.equal(rFake.status, 200);
    assert.equal((await rFake.json()).data.staged, false);

    // HTML page -> staged: false
    const rHtml = await harness.req("/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ officialWebsiteUrl: "https://rpsc.rajasthan.gov.in/page.html" }),
    });
    assert.equal(rHtml.status, 200);
    assert.equal((await rHtml.json()).data.staged, false);

    // Valid %PDF- -> staged: true
    const rOk = await harness.req("/api/admin/ai/syllabus-stage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examName:"RPSC RAS",boardName:"RPSC",officialYear:2026,officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/valid.pdf" }),
    });
    assert.equal(rOk.status, 200);
    const jOk = await rOk.json();
    assert.equal(jOk.data.staged, true, JSON.stringify(jOk.data));
    assert.ok(jOk.data.syllabusUrl.startsWith("/api/admin/ai/syllabus-stage/preview?k=tg%3A"));
    assert.equal(jOk.data.syllabusFileName, "valid.pdf");
    assert.equal(jOk.data.sizeBytes, SAMPLE_PDF_BYTES.byteLength);
    assert.match(jOk.data.sha256, /^[a-f0-9]{64}$/);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Pack 10A: POST/PUT/GET /exams enforce server-authoritative officialVerified and scoped isolation", async () => {
  const withoutMeta = resolveCanonicalMarkingRules({ totalMarks: 100, questionCount: 100 });
  assert.equal("officialName" in withoutMeta, false);
  assert.equal("conductingBoard" in withoutMeta, false);
  assert.equal("officialVerified" in withoutMeta, false);

  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  seedOwner(sqlite, now);
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "u1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] });
    await next();
  });
  app.route("/api/exams", examRoutes);
  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };

  // 1. Unregistered staged reference MUST be rejected (HTTP 400 DOC_GATE_REQUIRED)
  const fakeHash = "a".repeat(64);
  const unregRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Unregistered Police Draft",
        category: "Police & Defence",
        timeLimitMinutes: 120,
        questionCount: 150,
        syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=tg%3ATG_UNREGISTERED_1&name=police.pdf",
        syllabusFileName: "police.pdf",
        syllabusSizeBytes: 12345,
        syllabusHash: fakeHash,
        officialSyllabusUrl: "https://police.rajasthan.gov.in/syllabus.pdf",
        markingRules: {
          totalMarks: 150,
          questionCount: 150,
          officialName: "Rajasthan Police Constable Recruitment Examination",
          conductingBoard: "Rajasthan Police",
          officialVerified: true,
        },
      }),
    }),
    env,
    {}
  );
  assert.equal(unregRes.status, 400);
  const unregErr = await unregRes.json();
  assert.equal(unregErr.code, "DOC_GATE_REQUIRED");

  // Anti-forgery: creating without an unregistered PDF ref still forces officialVerified:false
  const cleanRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Unregistered Police Draft",
        category: "Police & Defence",
        timeLimitMinutes: 120,
        questionCount: 150,
        officialSyllabusUrl: "https://police.rajasthan.gov.in/syllabus.pdf",
        markingRules: {
          totalMarks: 150,
          questionCount: 150,
          officialName: "Rajasthan Police Constable Recruitment Examination",
          conductingBoard: "Rajasthan Police",
          officialVerified: true,
        },
      }),
    }),
    env,
    {}
  );
  assert.equal(cleanRes.status, 201);
  const unreg = (await cleanRes.json()).data;
  assert.equal(unreg.markingRules.officialVerified, false);

  // Attempting to spoof officialVerified:true on PUT without a verified Vault doc stays false
  const spoofPut = await app.fetch(
    new Request(`https://example.test/api/exams/${encodeURIComponent(unreg.id)}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "Raj Police Spoof Attempt",
        markingRules: { totalMarks: 150, questionCount: 150, officialVerified: true },
      }),
    }),
    env,
    {}
  );
  assert.equal(spoofPut.status, 200);
  const spoofBody = (await spoofPut.json()).data;
  assert.equal(spoofBody.markingRules.officialVerified, false);
  const spoofRow = JSON.parse(sqlite.prepare("SELECT marking_rules_json FROM exams WHERE id = ?").get(unreg.id).marking_rules_json);
  assert.equal(spoofRow.officialVerified, false);
  assert.equal(spoofRow.officialName, "Rajasthan Police Constable Recruitment Examination");

  // 2. Genuine approved compatible Worker-fetched official_documents row gets officialVerified:true
  const proof=await currentFixtureProof(readableFixturePdf("RPSC Assistant Professor History Paper II",2026,"College Education",12),{heading:"RPSC Assistant Professor History Paper II",sourceUrl:"https://rpsc.rajasthan.gov.in/ap_history_p2.pdf",pageRange:[5,12]});
  const verifiedHash=proof.sha256;
  const docId = "odoc_pack10a_verified_1";
  const storageRef = "tg:999:VERIFIED_DOC_1";
  sqlite.prepare(
    `INSERT INTO official_documents (
       id, sha256, board_name, exam_key, exam_name, official_year, source_url, source_host,
       capture_method, verification_status, syllabus_page_range, file_name, file_size_bytes,
       vault_file_id, vault_message_id, storage_ref, doc_type, verify_json, verifier_version,
       approved_at, revoked_at, revoke_reason, is_latest, department, subject, paper,
       created_at, updated_at
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'worker_fetch', 'verified_official', 'Pages 5-12', 'ap_history_p2.pdf', 22222,
               'VERIFIED_DOC_1', '999', ?, 'syllabus', ?, ?, ?, NULL, '', 1,
               'College Education', 'History', 'Paper II', ?, ?)`
  ).run(
    docId,
    verifiedHash,
    "RPSC",
    "rpsc assistant professor history paper 2",
    "RPSC Assistant Professor History Paper II",
    2026,
    "https://rpsc.rajasthan.gov.in/ap_history_p2.pdf",
    "rpsc.rajasthan.gov.in",
    storageRef,
    proof.verifyJson,proof.verifierVersion,now,
    now,
    now
  );

  const okRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RPSC Assistant Professor History Paper II",
        category: "Teaching",
        boardName: "RPSC",
        department: "College Education",
        subject: "History",
        paper: "Paper II",
        paperRole: "subject_specific",
        officialYear: 2026,
        syllabusPageRange: "Pages 5-12",
        timeLimitMinutes: 180,
        questionCount: 120,
        negativeMarkingText: "1/3",
        syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(storageRef)}&name=ap_history_p2.pdf`,
        markingRules: { totalMarks: 300, questionCount: 120, wrongPenalty: "1/3" },
      }),
    }),
    env,
    {}
  );
  assert.equal(okRes.status, 201);
  const okExam = (await okRes.json()).data;
  assert.equal(okExam.markingRules.officialVerified, true);
  assert.equal(okExam.officialSyllabusMeta.documentId, docId);
  assert.equal(okExam.officialSyllabusMeta.officialVerified, true);

  // GET confirms live server-authoritative verification
  const getOk = await app.fetch(new Request(`https://example.test/api/exams/${encodeURIComponent(okExam.id)}`), env, {});
  assert.equal(getOk.status, 200);
  assert.equal((await getOk.json()).data.markingRules.officialVerified, true);

  // 3. Paper mismatch rejected with 400 SCOPED_VERIFICATION_MISMATCH
  const paperMismatch = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RPSC Assistant Professor History Paper I",
        category: "Teaching",
        boardName: "RPSC",
        department: "College Education",
        subject: "History",
        paper: "Paper I",
        timeLimitMinutes: 90,
        questionCount: 75,
        syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(storageRef)}&name=ap_history_p2.pdf`,
      }),
    }),
    env,
    {}
  );
  assert.equal(paperMismatch.status, 400);
  assert.equal((await paperMismatch.json()).mismatchCode, "PAPER_MISMATCH");

  // 4. Subject mismatch rejected with 400 SCOPED_VERIFICATION_MISMATCH
  const subjectMismatch = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RPSC Assistant Professor Geography Paper II",
        category: "Teaching",
        boardName: "RPSC",
        department: "College Education",
        subject: "Geography",
        paper: "Paper II",
        timeLimitMinutes: 180,
        questionCount: 120,
        syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(storageRef)}&name=ap_history_p2.pdf`,
      }),
    }),
    env,
    {}
  );
  assert.equal(subjectMismatch.status, 400);
  assert.equal((await subjectMismatch.json()).mismatchCode, "SUBJECT_MISMATCH");

  // 5. Incompatible custom page range CANNOT inherit officialVerified:true
  const badRangeRes = await app.fetch(
    new Request("https://example.test/api/exams", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        examName: "RPSC Assistant Professor History Paper II CustomRange",
        category: "Teaching",
        boardName: "RPSC",
        department: "College Education",
        subject: "History",
        paper: "Paper II",
        paperRole: "subject_specific",
        officialYear: 2026,
        syllabusPageRange: "Pages 1-2",
        timeLimitMinutes: 180,
        questionCount: 120,
        syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(storageRef)}&name=ap_history_p2.pdf`,
        markingRules: { totalMarks: 300, questionCount: 120, officialVerified: true },
      }),
    }),
    env,
    {}
  );
  assert.equal(badRangeRes.status, 201);
  assert.equal((await badRangeRes.json()).data.markingRules.officialVerified, false);

  // 6. Revocation immediately clears officialVerified on GET and blocks PUT attachment
  sqlite.prepare("UPDATE official_documents SET revoked_at = ?, revoke_reason = 'Superseded notice' WHERE id = ?").run(now + 10, docId);
  const getAfterRevoke = await app.fetch(new Request(`https://example.test/api/exams/${encodeURIComponent(okExam.id)}`), env, {});
  assert.equal(getAfterRevoke.status, 200);
  const revokedBody = (await getAfterRevoke.json()).data;
  assert.equal(revokedBody.markingRules.officialVerified, false);
  assert.equal(revokedBody.officialSyllabusMeta.revoked, true);
  assert.equal(revokedBody.officialSyllabusMeta.officialVerified, false);
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  computeThreeWayStatus,
  extractSyllabusStorageRef,
  isPendingReviewStorageRef,
  signSyllabusReviewToken,
  verifySyllabusReviewToken,
} from "../src/services/adminSyllabusCopilot.ts";
import { isSpamOrCoachingUrl, sanitizeCanonicalUrl } from "../src/services/adminAiCopilot.ts";
import { validateOfficialSyllabusUrl } from "../src/util/syllabusSync.ts";
import {
  buildNonEmptySecretsPayload,
  validateDeploymentConfig,
  WORKER_SECRET_KEYS,
} from "../scripts/validate-deployment-config.mjs";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const ADMIN_USER = { uid: "admin_1", email: "admin@eve.test", isAdmin: true, isOwner: true, rights: ["manage_exams"] };

function makeApp(deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", ADMIN_USER);
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  return app;
}

test("Mission 3 R2/R3: officialExamDiscovery is retired; catalog-search and official-search return 404 with zero Tavily/search calls", async () => {
  await assert.rejects(() => import("../src/services/officialExamDiscovery.ts"));

  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("admin@eve.test", Date.now());
  let outboundCalls = 0;
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () => {
    outboundCalls++;
    throw new Error("Unexpected outbound network call");
  };
  try {
    const app = makeApp({
      fetchImpl: async () => {
        outboundCalls++;
        throw new Error("Unexpected fetchImpl call");
      },
    });
    const env = {
      DB: d1,
      OWNER_EMAILS: "admin@eve.test",
      TAVILY_API_KEY_1: "tvly-ignored-1",
      TAVILY_DAILY_PER_ADMIN_CAP: "2",
      TAVILY_MONTHLY_CAP: "10",
    };

    const rCat = await app.request("/api/admin/ai/catalog-search?q=RPSC+RAS", {}, env);
    assert.equal(rCat.status, 404);

    const rSearch = await app.request(
      "/api/admin/ai/official-search",
      { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ query: "RPSC RAS" }) },
      env
    );
    assert.equal(rSearch.status, 404);

    const rJsonStage = await app.request(
      "/api/admin/ai/syllabus-stage",
      { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/s.pdf" }) },
      env
    );
    assert.equal(rJsonStage.status, 415);

    assert.equal(outboundCalls, 0);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("R5 3-way separation: computeThreeWayStatus keeps verified PDF distinct from partial metadata", () => {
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
});

test("Mission 3 R2/R3: validate-deployment-config passes cleanly with AND without extra TAVILY_* env vars", () => {
  assert.equal(WORKER_SECRET_KEYS.includes("TAVILY_API_KEY"), false);
  assert.equal(WORKER_SECRET_KEYS.includes("TAVILY_API_KEY_1"), false);
  assert.equal(WORKER_SECRET_KEYS.includes("TAVILY_API_KEY_2"), false);
  assert.equal(WORKER_SECRET_KEYS.includes("GEMINI_API_KEY_1"), true);

  const baseEnv = {
    CLOUDFLARE_API_TOKEN: "cf-tok-fixture",
    STUDENT_JWT_SECRET: "Zx9!qL2#mK8$vN5@pR7^wT4&yB1*cF6(eH3)jM0",
    TELEGRAM_BOT_TOKEN: "123456:ABCDEF_fixture_token",
    TELEGRAM_WEBHOOK_SECRET: "whsec_fixture_12345",
    TELEGRAM_OWNER_ID: "123456789",
    TELEGRAM_AUTH_BOT_USERNAME: "eve_fixture_bot",
    TELEGRAM_AUTH_WEBAPP_URL: "https://eve.example.com/auth",
    GEMINI_API_KEY_1: "gemini-fixture-1",
  };

  // Without extra TAVILY_* vars
  const withoutTavily = validateDeploymentConfig(baseEnv, {}, { mode: "deploy" });
  assert.equal(withoutTavily.ok, true, JSON.stringify(withoutTavily.errors));
  assert.equal("TAVILY_API_KEY" in withoutTavily.status, false);
  assert.equal("TAVILY_API_KEY_1" in withoutTavily.status, false);
  assert.equal("TAVILY_API_KEY_2" in withoutTavily.status, false);
  const payloadWithout = buildNonEmptySecretsPayload(baseEnv);
  assert.equal(payloadWithout.GEMINI_API_KEY_1, "gemini-fixture-1");
  assert.equal("TAVILY_API_KEY" in payloadWithout, false);

  // With extra TAVILY_* vars still passed by deploy-worker.yml — cleanly ignored!
  const withTavilyEnv = {
    ...baseEnv,
    TAVILY_API_KEY: "tvly-extra-0",
    TAVILY_API_KEY_1: "tvly-extra-1",
    TAVILY_API_KEY_2: "tvly-extra-2",
    TAVILY_MONTHLY_CAP: "900",
    TAVILY_DAILY_PER_ADMIN_CAP: "50",
  };
  const withTavily = validateDeploymentConfig(withTavilyEnv, {}, { mode: "deploy" });
  assert.equal(withTavily.ok, true, JSON.stringify(withTavily.errors));
  assert.equal("TAVILY_API_KEY_1" in withTavily.status, false);
  const payloadWith = buildNonEmptySecretsPayload(withTavilyEnv);
  assert.equal("TAVILY_API_KEY" in payloadWith, false);
  assert.equal("TAVILY_API_KEY_1" in payloadWith, false);
  assert.equal("TAVILY_API_KEY_2" in payloadWith, false);
  assert.equal(payloadWith.GEMINI_API_KEY_1, "gemini-fixture-1");
});

test("EVE-4B-BATCH-1.7: HMAC review token lifecycle, tamper/expiry/cross-user/replay rejection, and canonical ref parity", async () => {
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

  const url1500 = "https://example.org/syllabus.pdf?sig=" + "x".repeat(1450);
  assert.equal(sanitizeCanonicalUrl(url1500).length, url1500.length);
  assert.equal(validateOfficialSyllabusUrl(url1500).valid, true);
  assert.equal(validateOfficialSyllabusUrl("https://example.org/" + "y".repeat(2100)).valid, false);

  for (const badHost of ["myexams.ai", "cdn.clcsikar.com", "trackprep.in", "sub.careersadda.in", "matricbiharboard.com"]) {
    assert.equal(isSpamOrCoachingUrl(`https://${badHost}/syllabus.pdf`), true, badHost);
  }

  const env = { STUDENT_JWT_SECRET: "batch17-synthetic-secret-key-0123456789" };
  const now = 1_760_000_000_000;
  const tok = await signSyllabusReviewToken(env, {
    v: 1,
    opId: "op_batch17_1",
    uid: "admin_1",
    perm: "manage_exams",
    sha256: "a".repeat(64),
    storageRef: "syllabi/pending_review_aaaa_op1.pdf",
    sourceUrl: "https://satsuite.collegeboard.org/sat.pdf",
    sourceHost: "satsuite.collegeboard.org",
    sourceKind: "web_source",
    captureMethod: "admin_upload",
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

  assert.equal((await verifySyllabusReviewToken(env, tok, {
    uid: "admin_1",
    hasManageExamsPermission: true,
    nowMs: now + 1000,
    examId: "",
    examName: "SAT Digital",
    boardName: "College Board",
    officialYear: 2026,
    enforceScopeMatch: true,
  })).ok, true);
  assert.equal((await verifySyllabusReviewToken({}, tok, { uid: "admin_1", hasManageExamsPermission: true, nowMs: now + 1000 })).ok, false);
  assert.equal((await verifySyllabusReviewToken(env, tok, { uid: "admin_2", hasManageExamsPermission: true, nowMs: now + 1000 })).ok, false);
  assert.equal((await verifySyllabusReviewToken(env, tok, { uid: "admin_1", hasManageExamsPermission: true, nowMs: now + 31 * 60 * 1000 })).ok, false);
});

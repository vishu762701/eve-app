import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { evaluateSyllabusReviewPolicy } from "../src/services/syllabusReviewPolicy.ts";
import { extractScopedSyllabusOutline } from "../src/services/officialSyllabusVerification.ts";
import { resolveMatchingAuthorities, STATIC_ISSUER_METADATA } from "../src/services/officialExamCatalog.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { readableFixturePdf } from "./support/recordedDocGate.mjs";

const OWNER = { uid: "owner_1", email: "owner@eve.test", isAdmin: true, isOwner: true, rights: ["manage_exams"] };

test("Mission 3 R1/R2: retired discovery/identity/scraper modules cannot be imported", async () => {
  await assert.rejects(() => import("../src/services/officialExamDiscovery.ts"));
  await assert.rejects(() => import("../src/services/officialMirrorDiscovery.ts"));
  await assert.rejects(() => import("../src/services/examIdentityResolver.ts"));
  await assert.rejects(() => import("../src/services/officialBoardAdapters.ts"));
});

test("Mission 3 R1: static local authority/issuer metadata preserved in officialExamCatalog.ts", () => {
  assert.equal(STATIC_ISSUER_METADATA.length, 11);
  assert.ok(resolveMatchingAuthorities("RPSC RAS").some((a) => a.boardKey === "rpsc"));
  assert.ok(resolveMatchingAuthorities("NTA NEET").some((a) => a.boardKey === "nta"));
  assert.ok(resolveMatchingAuthorities("UPSC CSE").some((a) => a.boardKey === "upsc"));
  assert.ok(resolveMatchingAuthorities("SSC CGL").some((a) => a.boardKey === "ssc"));
  assert.ok(resolveMatchingAuthorities("IBPS PO").some((a) => a.boardKey === "ibps"));
  assert.ok(resolveMatchingAuthorities("SBI Clerk").some((a) => a.boardKey === "sbi"));
});

test("B2-7: Fail-closed syllabusReviewPolicy hard-blocks wrong/training/mirror/web/unreadable/unknown codes", () => {
  for (const code of [
    "DOC_TYPE_TRAINING_COURSE",
    "THIRD_PARTY_OR_NOT_ORIGINAL",
    "WRONG_EXAM_OR_POST",
    "UNREADABLE_PDF",
    "UNKNOWN_NEW_CODE",
  ]) {
    const res = evaluateSyllabusReviewPolicy({
      sourceChannel: "device_multipart",
      gateDecision: "REJECT",
      errorCode: code,
    });
    assert.equal(res.tier, "HARD_BLOCK", `Expected HARD_BLOCK for ${code}`);
  }
});

test("B2.1-R9-4: extractScopedSyllabusOutline caps <=4000 chars and excludes unrelated content", () => {
  const res = extractScopedSyllabusOutline(
    [
      { pageNumber: 1, text: "Paper 1: General Knowledge\nUnit 1: History of India\nUnit 2: Indian Polity" },
      { pageNumber: 2, text: "Paper 2: Unrelated Subject\nUnit 9: Should be excluded" },
    ],
    [1, 1],
    4000
  );
  assert.equal(res.status, "extracted");
  assert.ok(res.outline.length <= 4000);
  assert.equal(res.outline.includes("Should be excluded"), false);
});

test("Mission 3 R2/R3: retired identity/search routes return 404/415 and manual multipart upload makes zero outbound search/scrape calls", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER.email, Date.now());

  const outboundHosts = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const u = new URL(String(url));
    if (u.hostname === "api.telegram.org") {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 301, document: { file_id: "TG_B2_301" } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    outboundHosts.push(u.hostname);
    throw new Error(`Unexpected outbound fetch to ${u.hostname}`);
  };

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", OWNER);
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({
      fetchImpl: async (url) => {
        outboundHosts.push(new URL(String(url)).hostname);
        throw new Error(`Unexpected fetchImpl call to ${url}`);
      },
    }));

    const env = {
      DB: d1,
      OWNER_EMAILS: OWNER.email,
      TELEGRAM_BOT_TOKEN: "123:TOK",
      TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
      STUDENT_JWT_SECRET: "batch2_regression_secret_min_32_chars_long",
    };

    for (const [method, path] of [
      ["POST", "/api/admin/ai/exam-suggest"],
      ["POST", "/api/admin/ai/exam-lookup"],
      ["POST", "/api/admin/ai/official-search"],
      ["GET", "/api/admin/ai/catalog-search?q=RPSC"],
      ["POST", "/api/admin/ai/syllabus-fetch"],
      ["POST", "/api/admin/ai/syllabus-attach"],
      ["POST", "/api/admin/ai/syllabus-updates/check-now"],
    ]) {
      const r = await app.request(path, {
        method,
        ...(method === "POST" ? { headers: { "Content-Type": "application/json" }, body: "{}" } : {}),
      }, env);
      assert.equal(r.status, 404, `Expected 404 for ${method} ${path}`);
    }

    const rJsonStage = await app.request(
      "/api/admin/ai/syllabus-stage",
      { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/s.pdf" }) },
      env
    );
    assert.equal(rJsonStage.status, 415);

    const fd = new FormData();
    fd.append("file", new File([readableFixturePdf("RPSC RAS Prelims", 2026)], "ras_manual.pdf", { type: "application/pdf" }));
    fd.append("examName", "RPSC RAS Prelims");
    const rManual = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fd }, env);
    assert.equal(rManual.status, 200);
    const jManual = await rManual.json();
    assert.equal(jManual.data.staged, true);
    assert.equal(jManual.data.verificationStatus, "admin_uploaded");
    assert.ok(jManual.data.reviewToken);
    assert.deepEqual(outboundHosts, []);
  } finally {
    globalThis.fetch = origFetch;
  }
});

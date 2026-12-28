import { readableFixturePdf } from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { adminExamsOverhaulRoutes } from "../src/routes/admin/adminExamsOverhaul.ts";
import {
  autoSplitHeavyClusters,
  computeRecommendedQuestions,
  findUnmappedUnits,
  normalizeWeightsLargestRemainder,
  splitSyllabusIntoUnits,
} from "../src/services/adminSyllabusCopilot.ts";
import { MAX_PDF_BYTES, PER_ADMIN_HOURLY_LIMIT, sha256Hex } from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { approvedClassifier } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";
const LIMITED_ADMIN_EMAIL = "mod@eve.test";
const TEST_KEY = "test-gemini-secret-pack8b";

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(LIMITED_ADMIN_EMAIL, now);
  sqlite
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(LIMITED_ADMIN_EMAIL, JSON.stringify(["moderate_feedback"]), "Moderator", now);
}

function makePdfBytes(label = "Official Syllabus PDF") {
  const txt = `%PDF-1.4\n%${label}\n1 0 obj<<>>endobj\n%%EOF`;
  return new TextEncoder().encode(txt);
}

function bytesToBase64(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    bin += String.fromCharCode(...bytes.subarray(i, Math.min(i + 0x8000, bytes.length)));
  }
  return btoa(bin);
}

function createHarness(db, actorState, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorState.user) c.set("user", { ...actorState.user });
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  app.route("/api/admin", adminExamsOverhaulRoutes);

  const env = {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY: TEST_KEY,
    GEMINI_MODEL: "gemini-2.5-flash",
    ...envOverrides,
  };
  const req = (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function geminiJson(obj, groundingUrls = []) {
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

test("Pure helpers: largest-remainder normalization, 502 on bad weight sums, >18% auto-split, recommendedQuestions, unmappedUnits", () => {
  // Exact Hamilton largest-remainder normalization sums to exact 100
  const norm = normalizeWeightsLargestRemainder([33.3, 33.3, 33.3]);
  assert.equal(norm.reduce((a, b) => a + b, 0), 100);
  assert.deepEqual(norm, [34, 33, 33]);

  // Wildly invalid sums (<70 or >130) throw 502
  assert.throws(() => normalizeWeightsLargestRemainder([20, 20, 20]), (err) => err.status === 502 && err.code === "AI_INVALID_WEIGHT_SUM");
  assert.throws(() => normalizeWeightsLargestRemainder([60, 60, 30]), (err) => err.status === 502 && err.code === "AI_INVALID_WEIGHT_SUM");

  // recommendedQuestions bounds
  assert.equal(computeRecommendedQuestions(4), 20);
  assert.equal(computeRecommendedQuestions(5), 20);
  assert.equal(computeRecommendedQuestions(8), 25);
  assert.equal(computeRecommendedQuestions(12), 30);
  assert.equal(computeRecommendedQuestions(18), 30);

  // >18% auto-split preserves total weight exactly and creates Part 1 / Part 2
  const split = autoSplitHeavyClusters([
    {
      title: "Rajasthan History & Culture",
      unitName: "Paper I",
      unitIds: ["U1", "U2", "U3", "U4"],
      subtopics: ["Ancient", "Medieval", "Modern", "Folk Arts"],
      weight: 28,
      weightSource: "official_blueprint",
      pyqYearsUsed: "",
      sourceUrls: [],
    },
    {
      title: "Basic Computer",
      unitName: "Paper I",
      unitIds: ["U5"],
      subtopics: ["MS Office"],
      weight: 5,
      weightSource: "pyq_trend",
      pyqYearsUsed: "2022–2025",
      sourceUrls: [],
    },
  ]);
  assert.equal(split.length, 3);
  assert.equal(split[0].title, "Rajasthan History & Culture — Part 1");
  assert.equal(split[1].title, "Rajasthan History & Culture — Part 2");
  assert.equal(split[0].wasAutoSplit, true);
  assert.equal(split[0].weight + split[1].weight, 28);
  assert.equal(split[2].recommendedQuestions, 20);
  assert.equal(split.reduce((s, c) => s + c.weight, 0), 33);

  // Unmapped units detection
  const units = splitSyllabusIntoUnits("Unit 1: History of India\nUnit 2: Polity\nUnit 3: Geography");
  assert.equal(units.length, 3);
  const unmapped = findUnmappedUnits(units, [{ unitIds: ["U1", "U3"] }]);
  assert.equal(unmapped.length, 1);
  assert.equal(unmapped[0].id, "U2");
});

test("RBAC (401/403), SSRF allowlist, %PDF- magic bytes, 413 cap & 429 rate limit on Pack 8B endpoints", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, ?, ?, ?)")
    .run("ex_1", "RPSC 2nd Grade", "Teaching", 120, 100);

  // 401 unauthenticated
  const unauth = createHarness(d1, { user: null });
  for (const path of ["/api/admin/ai/syllabus-fetch", "/api/admin/ai/syllabus-attach", "/api/admin/ai/syllabus-topics", "/api/admin/ai/syllabus-topics/apply"]) {
    const r = await unauth.req(path, { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
    assert.equal(r.status, 401, `Expected 401 on ${path}`);
  }

  // 403 missing manage_exams
  const mod = createHarness(d1, { user: { uid: "u2", email: LIMITED_ADMIN_EMAIL, isAdmin: true } });
  const r403 = await mod.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_1", mode: "url", officialUrl: "https://rpsc.rajasthan.gov.in/s.pdf" }),
  });
  assert.equal(r403.status, 403);

  // SSRF disallowed host on syllabus-fetch
  const owner = createHarness(d1, { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } }, {}, { now: () => now });
  const rSsrf = await owner.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_1", mode: "url", officialUrl: "https://rpsc.rajasthan.gov.in.evil.com/s.pdf" }),
  });
  assert.equal(rSsrf.status, 400);

  // Missing %PDF- magic bytes
  const rBadMagic = await owner.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_1", mode: "pdf", pdfBase64: btoa("NOT_A_PDF"), fileName: "fake.pdf" }),
  });
  assert.equal(rBadMagic.status, 400);

  // Oversized >5MB PDF -> 413
  const big = new Uint8Array(MAX_PDF_BYTES + 128);
  big.set(new TextEncoder().encode("%PDF-1.4\n"), 0);
  const r413 = await owner.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_1", mode: "pdf", pdfBase64: bytesToBase64(big), fileName: "big.pdf" }),
  });
  assert.equal(r413.status, 413);

  // 429 rate limit
  const ins = sqlite.prepare(
    "INSERT INTO ai_copilot_usage (id, admin_email, endpoint, mode, status, model_used, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
  );
  for (let i = 0; i < PER_ADMIN_HOURLY_LIMIT; i++) {
    ins.run(`rl-${i}`, OWNER_EMAIL, "/api/admin/ai/syllabus-fetch", "url", "ok", "gemini-2.5-flash", now - 30_000 + i * 100);
  }
  const r429 = await owner.req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_1", mode: "search", forceRefresh: true }),
  });
  assert.equal(r429.status, 429);
  assert.ok(Number(r429.headers.get("Retry-After")) >= 1);
});

test("syllabus-fetch dedupes via SHA-256 ('Already attached'), never mutates exams; syllabus-attach writes via R2/Vault & audit log", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);
  const pdfBytes = makePdfBytes("RPSC 2nd Grade Official 2026");
  const pdfHash = await sha256Hex(pdfBytes);

  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, syllabus_hash) VALUES (?, ?, ?, ?, ?, ?)")
    .run("ex_dup", "RPSC 2nd Grade", "Teaching", 120, 100, pdfHash);

  const mockR2Store = new Map();
  const fakeR2 = {
    async put(key, val) {
      mockR2Store.set(key, val);
    },
    async delete(key) {
      mockR2Store.delete(key);
    },
  };

  const { req } = createHarness(
    d1,
    { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } },
    { EMOJI_BUCKET: fakeR2 },
    {
      now: () => now,
      classifyOfficialPdf: approvedClassifier(),
      fetchImpl: async (url) => {
        if (String(url).startsWith("https://rpsc.rajasthan.gov.in")) {
          return new Response(pdfBytes, { status: 200, headers: { "Content-Type": "application/pdf" } });
        }
        return geminiJson({
          syllabusOutline: "Unit 1: Rajasthan Geography\nUnit 2: Rajasthan History\nUnit 3: Current Affairs",
          units: [
            { id: "U1", text: "Rajasthan Geography" },
            { id: "U2", text: "Rajasthan History" },
            { id: "U3", text: "Current Affairs" },
          ],
          officialYear: 2026,
          scannedOrGarbled: false,
        });
      },
    }
  );

  // Preview fetch detects identical hash -> alreadyAttached: true, zero DB mutation
  const rPrev = await req("/api/admin/ai/syllabus-fetch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_dup", mode: "url", officialUrl: "https://rpsc.rajasthan.gov.in/2nd-grade.pdf" }),
  });
  assert.equal(rPrev.status, 200);
  const jPrev = await rPrev.json();
  assert.equal(jPrev.data.alreadyAttached, true);
  assert.equal(jPrev.data.statusMessage, "Already attached");
  assert.equal(jPrev.data.verificationStatus, "verified_official");
  assert.equal(jPrev.data.syllabusHash, pdfHash);
  assert.equal(jPrev.data.units.length, 3);
  const beforeRow = sqlite.prepare("SELECT syllabus_outline FROM exams WHERE id = 'ex_dup'").get();
  assert.equal(beforeRow.syllabus_outline, "");

  // Attach new PDF with different bytes -> uploads to AssetStorage (EMOJI_BUCKET fallback in test) & updates exams + audit log
  const newPdfBytes = readableFixturePdf("RPSC 2nd Grade", 2026, "Revised version 2");
  const newHash = await sha256Hex(newPdfBytes);
  const rAttach = await req("/api/admin/ai/syllabus-attach", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "ex_dup",
      officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/2nd-grade-v2.pdf",
      syllabusOutline: "Updated syllabus outline text",
      syllabusHash: newHash,
      pdfBase64: bytesToBase64(newPdfBytes),
      fileName: "rpsc-2nd-grade-v2.pdf",
    }),
  });
  assert.equal(rAttach.status, 200);
  const jAttach = await rAttach.json();
  assert.equal(jAttach.data.uploadedNewPdf, true);
  assert.equal(jAttach.data.alreadyAttached, false);
  assert.ok(jAttach.data.syllabusUrl.includes("/api/exams/ex_dup/syllabus?k="));
  assert.equal(mockR2Store.size, 1);

  const afterRow = sqlite.prepare("SELECT syllabus_hash, syllabus_outline, syllabus_file_name FROM exams WHERE id = 'ex_dup'").get();
  assert.equal(afterRow.syllabus_hash, newHash);
  assert.equal(afterRow.syllabus_outline, "Updated syllabus outline text");
  assert.equal(afterRow.syllabus_file_name, "rpsc-2nd-grade-v2.pdf");

  const auditAttach = sqlite.prepare("SELECT action_type FROM admin_audit_log WHERE action_type = 'SYLLABUS_AI_ATTACHED'").all();
  assert.equal(auditAttach.length, 1);
});

test("syllabus-topics preview normalizes weights to 100, flags unmappedUnits, auto-splits >18%, and apply safely upserts preserving existing topic.id", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_770_000_000_000;
  seedAdmins(sqlite, now);
  sqlite
    .prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, syllabus_outline) VALUES (?, ?, ?, ?, ?, ?)")
    .run(
      "ex_topics",
      "RSSB Patwari",
      "Rajasthan Govt",
      180,
      150,
      "Unit 1: Rajasthan History\nUnit 2: India Polity\nUnit 3: Reasoning\nUnit 4: Computer"
    );

  // Existing topic that MUST keep its exact ID across re-run!
  sqlite
    .prepare("INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)")
    .run("keep-me-id-123", "ex_topics", "Reasoning & Mental Ability", "Paper I", 20, 0, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z");

  const { req } = createHarness(
    d1,
    { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    {
      now: () => now,
      fetchImpl: async () =>
        geminiJson({
          clusters: [
            {
              title: "Rajasthan History & Culture",
              unitName: "Paper I",
              unitIds: ["U1"],
              subtopics: ["Ancient Rajasthan", "Rajput Kingdoms", "Peasant Movements", "Folk Dances"],
              rawWeight: 42,
              weightSource: "official_blueprint",
              pyqYearsUsed: "",
            },
            {
              title: "India Polity",
              unitName: "Paper I",
              unitIds: ["U2"],
              subtopics: ["Constitution", "Parliament"],
              rawWeight: 30,
              weightSource: "pyq_trend",
              pyqYearsUsed: "2021–2025",
            },
            {
              title: "Reasoning & Mental Ability",
              unitName: "Paper I",
              unitIds: ["U3"],
              subtopics: ["Series", "Coding"],
              rawWeight: 28,
              weightSource: "official_blueprint",
              pyqYearsUsed: "",
            },
          ],
          scannedOrGarbled: false,
        }),
    }
  );

  // 1. Preview only — must NOT mutate exam_topics
  const rPrev = await req("/api/admin/ai/syllabus-topics", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "ex_topics" }),
  });
  assert.equal(rPrev.status, 200);
  const jPrev = await rPrev.json();
  assert.equal(jPrev.data.totalWeight, 100);
  assert.equal(jPrev.data.unmappedUnits.length, 1);
  assert.equal(jPrev.data.unmappedUnits[0].id, "U4");
  assert.ok(jPrev.data.clusters.some((c) => c.wasAutoSplit === true), "Heavy >18% clusters should auto-split");
  assert.ok(jPrev.data.clusters.every((c) => c.weight <= 18));
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM exam_topics WHERE exam_id = 'ex_topics'").get().c, 1);

  // 2. Apply safe upsert — preserves keep-me-id-123!
  const rApply = await req("/api/admin/ai/syllabus-topics/apply", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examId: "ex_topics",
      clusters: [
        {
          title: "Reasoning & Mental Ability",
          unitName: "Paper I",
          subtopics: ["Series", "Coding", "Blood Relations"],
          weight: 25,
          weightSource: "official_blueprint",
          pyqYearsUsed: "",
        },
        {
          title: "Rajasthan History",
          unitName: "Paper I",
          subtopics: ["Ancient", "Modern"],
          weight: 25,
          weightSource: "pyq_trend",
          pyqYearsUsed: "2021–2025",
        },
      ],
    }),
  });
  assert.equal(rApply.status, 200);
  const jApply = await rApply.json();
  assert.equal(jApply.data.updatedCount, 1);
  assert.equal(jApply.data.createdCount, 1);
  assert.deepEqual(jApply.data.preservedIds, ["keep-me-id-123"]);

  // Verify GET /api/admin/exams/:id/topics exposes Pack 8B extended columns
  const rList = await req("/api/admin/exams/ex_topics/topics");
  assert.equal(rList.status, 200);
  const jList = await rList.json();
  const kept = jList.data.topics.find((t) => t.id === "keep-me-id-123");
  assert.ok(kept, "Existing topic ID must be preserved");
  assert.deepEqual(kept.subtopics, ["Series", "Coding", "Blood Relations"]);
  assert.equal(kept.weightSource, "official_blueprint");
  assert.equal(kept.syllabusWeight, 25);

  const created = jList.data.topics.find((t) => t.title === "Rajasthan History");
  assert.equal(created.weightSource, "pyq_trend");
  assert.equal(created.pyqYearsUsed, "2021–2025");

  const upsertAudit = sqlite.prepare("SELECT action_type FROM admin_audit_log WHERE action_type = 'EXAM_TOPICS_AI_UPSERTED'").all();
  assert.equal(upsertAudit.length, 1);
});

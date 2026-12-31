import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import fs from "node:fs";
import path from "node:path";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes, validSyllabusPdf } from "../src/routes/exams.ts";
import { MAX_PDF_BYTES, sha256Hex } from "../src/services/adminAiCopilot.ts";
import {
  MANUAL_STAGE_TOKEN_TTL_MS,
  stageBinaryOfficialSyllabusPdf,
  upsertOfficialDocument,
  signSyllabusReviewToken,
} from "../src/services/adminSyllabusCopilot.ts";
import {
  buildPerLinkReviewVerifyJson,
  isPerLinkReviewAuthorized,
} from "../src/services/syllabusReviewPolicy.ts";
import { computeStoredSyllabusHash } from "../src/util/syllabusSync.ts";

const OWNER_EMAIL = "owner@eve.test";
const ADMIN_A = { uid: "admin-a", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams", "manage_syllabus"] };
const ADMIN_B = { uid: "admin-b", email: "adminb@eve.test", isAdmin: true, isOwner: false, rights: ["manage_exams", "manage_syllabus"] };
const STUDENT = { uid: "student-1", email: "student@eve.test", isAdmin: false, isOwner: false, rights: [] };
const SECRET = "mission1-test-jwt-secret-0123456789abcdef";

function createTestD1() {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec(`
    CREATE TABLE admins (email TEXT PRIMARY KEY, created_at INTEGER DEFAULT 0);
    CREATE TABLE admin_rights (email TEXT PRIMARY KEY, rights TEXT DEFAULT '[]', custom_title TEXT DEFAULT '');
    CREATE TABLE admin_audit_log (
      id TEXT PRIMARY KEY, action_type TEXT, description TEXT, admin_email TEXT,
      timestamp INTEGER, actor_uid TEXT, target_type TEXT, target_id TEXT, metadata TEXT, source TEXT
    );
    CREATE TABLE exams (
      id TEXT PRIMARY KEY, exam_name TEXT NOT NULL, time_limit_minutes INTEGER DEFAULT 60,
      category TEXT DEFAULT 'General', syllabus TEXT DEFAULT '', test_number INTEGER DEFAULT 1,
      question_count INTEGER DEFAULT 100, auto_generation_enabled INTEGER DEFAULT 0,
      auto_gen_time TEXT DEFAULT '08:00', timezone TEXT DEFAULT 'Asia/Kolkata',
      generation_prompt TEXT DEFAULT '', ai_prompt TEXT DEFAULT '', ai_language TEXT DEFAULT 'bilingual',
      ai_difficulty TEXT DEFAULT 'medium', image_url TEXT DEFAULT '', avatar_url TEXT DEFAULT '',
      avatar_emoji TEXT DEFAULT '', avatar_color INTEGER, negative_marking_text TEXT DEFAULT '0',
      negative_marking_value REAL DEFAULT 0, parent_exam_id TEXT DEFAULT '', publish_mode TEXT DEFAULT 'live',
      display_order INTEGER DEFAULT 0, cutoffs_json TEXT DEFAULT '{}', official_cutoffs_json TEXT DEFAULT '{}',
      official_cutoff_year INTEGER DEFAULT 0, cutoff_mode TEXT DEFAULT 'auto', auto_cutoff_min_sample INTEGER DEFAULT 5,
      auto_gen_count INTEGER DEFAULT 1, easy_every_n_tests INTEGER DEFAULT 0,
      syllabus_url TEXT DEFAULT '', syllabus_file_name TEXT DEFAULT '', syllabus_size_bytes INTEGER DEFAULT 0,
      syllabus_uploaded_at INTEGER DEFAULT 0, syllabus_outline TEXT DEFAULT '',
      official_syllabus_url TEXT DEFAULT '', syllabus_hash TEXT DEFAULT '', syllabus_checked_at INTEGER DEFAULT 0,
      access_rule TEXT DEFAULT 'free', free_mock_limit INTEGER DEFAULT 1, target_exam_date TEXT DEFAULT '',
      enable_full_tests INTEGER DEFAULT 1, enable_topic_tests INTEGER DEFAULT 1,
      enable_pyq_tests INTEGER DEFAULT 1, enable_leaderboard INTEGER DEFAULT 1,
      marking_rules_json TEXT DEFAULT '{}', sections_json TEXT DEFAULT '[]',
      custom_prompt_notes TEXT DEFAULT '', leaderboard_theme TEXT DEFAULT '',
      deleted_at INTEGER DEFAULT 0
    );
    CREATE TABLE generated_tests (id TEXT PRIMARY KEY, exam_id TEXT, exam_name TEXT, status TEXT DEFAULT 'live', is_published INTEGER DEFAULT 1, test_kind TEXT DEFAULT 'full');
    CREATE TABLE attempts (id TEXT PRIMARY KEY, exam_id TEXT, exam_name TEXT);
    CREATE TABLE leaderboard (id TEXT PRIMARY KEY, exam_id TEXT, exam_name TEXT);
    CREATE TABLE bookmarks (id TEXT PRIMARY KEY, exam_id TEXT, exam_name TEXT);
    CREATE TABLE exam_topics (id TEXT PRIMARY KEY, exam_id TEXT, name TEXT, weight REAL DEFAULT 0);
    CREATE TABLE exam_generation_blueprints (
      id TEXT PRIMARY KEY, exam_id TEXT, document_id TEXT, link_id TEXT, status TEXT,
      status_reason TEXT DEFAULT '', invalidated_at INTEGER, invalidation_reason TEXT, updated_at INTEGER
    );
    CREATE TABLE official_exam_catalog (
      id TEXT PRIMARY KEY, canonical_name TEXT, normalized_name TEXT, board_name TEXT,
      exam_slug TEXT, official_document_id TEXT, eligibility_status TEXT, updated_at INTEGER
    );
    CREATE TABLE official_exam_evidence (
      id TEXT PRIMARY KEY, pdf_sha256 TEXT, scope_key TEXT, page_range TEXT,
      authenticity_status TEXT, payload_json TEXT, created_at INTEGER, updated_at INTEGER,
      UNIQUE(pdf_sha256, scope_key, page_range)
    );
    CREATE TABLE ai_copilot_usage (
      id TEXT PRIMARY KEY, admin_email TEXT, endpoint TEXT, mode TEXT, status TEXT,
      model_used TEXT, created_at INTEGER
    );
    CREATE TABLE ai_copilot_cache (
      cache_key TEXT PRIMARY KEY, response_json TEXT, expires_at INTEGER, updated_at INTEGER
    );
  `);
  const migDir = path.resolve(import.meta.dirname, "../migrations");
  for (const fname of [
    "0069_pack18_official_documents_vault.sql",
    "0070_pack20_official_doc_gate.sql",
    "0071_pack21_syllabus_versions_and_links.sql",
    "0076_paper_document_isolation.sql",
    "0080_vault_operation_receipts.sql",
  ]) {
    const fpath = path.join(migDir, fname);
    assert.ok(fs.existsSync(fpath), `Expected real migration file ${fname} to exist`);
    const sql = fs.readFileSync(fpath, "utf8");
    sqlite.exec(sql);
  }
  // Ensure required tables/columns exist even if migrations overlap
  sqlite.exec(`
    CREATE TABLE IF NOT EXISTS official_documents (
      id TEXT PRIMARY KEY, sha256 TEXT UNIQUE NOT NULL, board_name TEXT DEFAULT '',
      exam_key TEXT DEFAULT '', exam_name TEXT DEFAULT '', official_year INTEGER,
      source_url TEXT DEFAULT '', source_host TEXT DEFAULT '', capture_method TEXT DEFAULT 'admin_upload',
      verification_status TEXT DEFAULT 'admin_uploaded', syllabus_page_range TEXT DEFAULT '',
      file_name TEXT DEFAULT '', file_size_bytes INTEGER DEFAULT 0, vault_file_id TEXT DEFAULT '',
      vault_message_id TEXT DEFAULT '', storage_ref TEXT DEFAULT '', doc_type TEXT DEFAULT 'unchecked',
      verify_json TEXT DEFAULT '', verifier_version TEXT DEFAULT '', approved_at INTEGER,
      revoked_at INTEGER, revoke_reason TEXT DEFAULT '', is_latest INTEGER DEFAULT 1,
      superseded_at INTEGER, superseded_by_doc_id TEXT DEFAULT '', edition_label TEXT DEFAULT '',
      department TEXT DEFAULT '', subject TEXT DEFAULT '', paper TEXT DEFAULT '',
      created_at INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS official_document_links (
      id TEXT PRIMARY KEY, document_id TEXT NOT NULL, exam_id TEXT DEFAULT '',
      exam_key TEXT DEFAULT '', board_key TEXT DEFAULT '', post_key TEXT DEFAULT '',
      department_key TEXT DEFAULT '', subject_key TEXT DEFAULT '', paper_key TEXT DEFAULT '',
      level_key TEXT DEFAULT '', stage_key TEXT DEFAULT '', paper_role TEXT DEFAULT '',
      cycle_year_key INTEGER DEFAULT 0, syllabus_page_range TEXT DEFAULT '', section_label TEXT DEFAULT '',
      verify_json TEXT DEFAULT '', verification_status TEXT DEFAULT 'admin_uploaded',
      capture_method TEXT DEFAULT 'admin_upload', source_url TEXT DEFAULT '', file_name TEXT DEFAULT '',
      official_year INTEGER, edition_rank INTEGER DEFAULT 0, is_latest INTEGER DEFAULT 1,
      superseded_at INTEGER, superseded_by_doc_id TEXT DEFAULT '',
      created_at INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0,
      UNIQUE(document_id, exam_id, exam_key, board_key, post_key, department_key, subject_key, paper_key, level_key, stage_key, paper_role, cycle_year_key)
    );
  `);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, 1000);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(ADMIN_B.email, 1000);
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title) VALUES (?, ?, 'Owner')")
    .run(OWNER_EMAIL, JSON.stringify(["manage_exams", "manage_syllabus"]));
  sqlite.prepare("INSERT INTO admin_rights (email, rights, custom_title) VALUES (?, ?, 'Editor')")
    .run(ADMIN_B.email, JSON.stringify(["manage_exams", "manage_syllabus"]));

  const wrapStmt = (sql, binds = []) => ({
    bind: (...args) => wrapStmt(sql, args),
    first: async () => {
      const row = sqlite.prepare(sql).get(...binds);
      return row === undefined ? null : row;
    },
    all: async () => ({ results: sqlite.prepare(sql).all(...binds) }),
    run: async () => {
      const res = sqlite.prepare(sql).run(...binds);
      return { success: true, meta: { changes: Number(res.changes || 0), last_row_id: Number(res.lastInsertRowid || 0) } };
    },
  });
  const d1 = {
    prepare: (sql) => wrapStmt(sql),
    exec: async (sql) => { sqlite.exec(sql); return { success: true }; },
    batch: async (stmts) => {
      sqlite.exec("BEGIN");
      try {
        const out = [];
        for (const s of stmts) out.push(await s.run());
        sqlite.exec("COMMIT");
        return out;
      } catch (e) {
        sqlite.exec("ROLLBACK");
        throw e;
      }
    },
  };
  return { d1, sqlite };
}

function makeMemoryBucket() {
  const objects = new Map();
  return {
    objects,
    put: async (key, body) => {
      const u8 = body instanceof Uint8Array ? body.slice() : new Uint8Array(body);
      objects.set(key, u8);
    },
    get: async (key) => {
      const data = objects.get(key);
      if (!data) return null;
      return {
        body: data,
        httpMetadata: { contentType: "application/pdf" },
        arrayBuffer: async () => data.slice().buffer,
      };
    },
    delete: async (key) => { objects.delete(key); },
  };
}

function buildTextPdf(lines, extraPaddingBytes = 0) {
  const safe = (s) => s.replace(/\\/g, "\\\\").replace(/\(/g, "\\(").replace(/\)/g, "\\)");
  const content = "BT\n/F1 12 Tf\n" + lines.map((l, i) => `1 0 0 1 40 ${760 - i * 18} Tm (${safe(l)}) Tj`).join("\n") + "\nET\n";
  const objs = [
    "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
    "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
    "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >>\nendobj\n",
    `4 0 obj\n<< /Length ${Buffer.byteLength(content, "latin1")} >>\nstream\n${content}endstream\nendobj\n`,
  ];
  let pdf = "%PDF-1.4\n";
  for (const o of objs) pdf += o;
  if (extraPaddingBytes > 0) {
    const prefixLen = Buffer.byteLength(pdf, "latin1");
    const footer = "%%EOF\n";
    const padLen = Math.max(0, extraPaddingBytes - prefixLen - footer.length);
    const out = new Uint8Array(extraPaddingBytes);
    out.set(Buffer.from(pdf, "latin1"), 0);
    if (padLen > 0) out.fill(0x20, prefixLen, prefixLen + padLen);
    out.set(Buffer.from(footer, "latin1"), prefixLen + padLen);
    return out;
  }
  return new Uint8Array(Buffer.from(pdf + "%%EOF\n", "latin1"));
}

function buildHindiUtf16Pdf(lines) {
  const hexLines = lines.map((line) => {
    const buf = Buffer.from(line, "utf16le");
    // Swap to UTF-16BE with BOM
    const be = Buffer.alloc(2 + buf.length);
    be[0] = 0xfe; be[1] = 0xff;
    for (let i = 0; i < buf.length; i += 2) {
      be[2 + i] = buf[i + 1];
      be[2 + i + 1] = buf[i];
    }
    return `<${be.toString("hex").toUpperCase()}>`;
  });
  const content = "BT\n/F1 12 Tf\n" + hexLines.map((h, i) => `1 0 0 1 40 ${760 - i * 18} Tm ${h} Tj`).join("\n") + "\nET\n";
  const pdf =
    "%PDF-1.4\n" +
    "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
    "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
    "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >>\nendobj\n" +
    `4 0 obj\n<< /Length ${Buffer.byteLength(content, "latin1")} >>\nstream\n${content}endstream\nendobj\n` +
    "%%EOF\n";
  return new Uint8Array(Buffer.from(pdf, "latin1"));
}

function buildScannedPdf() {
  const pdf =
    "%PDF-1.4\n" +
    "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
    "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
    "3 0 obj\n<< /Type /Page /Parent 2 0 R /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n" +
    "4 0 obj\n<< /Type /XObject /Subtype /Image /Width 600 /Height 800 /Length 8 >>\nstream\nJPEGDATA\nendstream\nendobj\n" +
    "5 0 obj\n<< /Length 22 >>\nstream\nq 600 0 0 800 0 0 cm /Im0 Do Q\nendstream\nendobj\n" +
    "%%EOF\n";
  return new Uint8Array(Buffer.from(pdf, "latin1"));
}

function buildObjStmPdf() {
  const pdf =
    "%PDF-1.7\n" +
    "1 0 obj\n<< /Type /ObjStm /N 1 /First 5 /Length 20 >>\nstream\n10 0 << /Dummy 1 >>\nendstream\nendobj\n" +
    "%%EOF\n";
  return new Uint8Array(Buffer.from(pdf, "latin1"));
}

function makeApp(d1, bucket, currentUserRef, deps) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (currentUserRef.user) c.set("user", currentUserRef.user);
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  app.route("/api/exams", examRoutes);
  const env = {
    DB: d1,
    EMOJI_BUCKET: bucket,
    OWNER_EMAILS: OWNER_EMAIL,
    STUDENT_JWT_SECRET: SECRET,
  };
  return { app, env };
}

test("Mission 1 R1/R2: valid English & Hindi text PDFs stage cleanly with top-level syllabusOutline and stay officialVerified=false", async () => {
  const { d1 } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const now = 1_800_000_000_000;
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => now });

  // 1. English text PDF via multipart /api/admin/ai/syllabus-stage
  const engPdf = buildTextPdf([
    "Unit 1: Indian History and Culture",
    "Indus Valley Civilization, Vedic Age, Mauryan Empire",
    "Unit 2: Indian Polity and Constitution",
    "Fundamental Rights, Directive Principles, Parliament and Judiciary",
    "Exam Pattern: 100 questions negative marking 1/3",
  ]);
  const formEng = new FormData();
  formEng.set("file", new File([engPdf], "english_syllabus.pdf", { type: "application/pdf" }));
  formEng.set("examName", "Test Civil Services");
  formEng.set("boardName", "UPSC");
  formEng.set("officialYear", "2026");

  const rEng = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: formEng }, env);
  assert.equal(rEng.status, 200);
  const jEng = await rEng.json();
  assert.equal(jEng.success, true);
  assert.equal(jEng.data.staged, true);
  assert.equal(jEng.data.captureMethod, "admin_upload");
  assert.equal(jEng.data.verificationStatus, "admin_uploaded");
  assert.equal(jEng.data.officialVerified, false);
  assert.equal(jEng.data.syllabusOutlineStatus, "extracted");
  assert.match(jEng.data.syllabusOutline, /Unit 1: Indian History/i);
  assert.match(jEng.data.syllabusOutline, /Unit 2: Indian Polity/i);
  assert.doesNotMatch(jEng.data.syllabusOutline, /Exam Pattern/i);
  assert.ok(jEng.data.syllabusOutlinePages.length >= 1);
  assert.ok(Array.isArray(jEng.data.units) && jEng.data.units.length >= 2);
  assert.ok(jEng.data.reviewToken, "Expected signed reviewToken bound to UID/scope/digest");
  assert.equal(jEng.data.sha256, await sha256Hex(engPdf));
  assert.notEqual(jEng.data.syllabusOutlineHash, jEng.data.sha256);

  // 2. Hindi Devanagari text PDF via multipart /api/admin/ai/syllabus-stage
  const hiPdf = buildHindiUtf16Pdf([
    "इकाई 1: भारतीय इतिहास और संस्कृति",
    "सिंधु घाटी सभ्यता, मौर्य साम्राज्य और स्वतंत्रता आंदोलन",
    "इकाई 2: भारतीय संविधान एवं राजव्यवस्था",
    "मौलिक अधिकार, संसद, न्यायपालिका और नीति निदेशक तत्व",
  ]);
  const formHi = new FormData();
  formHi.set("file", new File([hiPdf], "hindi_syllabus.pdf", { type: "application/pdf" }));
  formHi.set("examName", "Rajasthan Lecturer");
  formHi.set("boardName", "RPSC");
  formHi.set("officialYear", "2026");

  const rHi = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: formHi }, env);
  assert.equal(rHi.status, 200);
  const jHi = await rHi.json();
  assert.equal(jHi.data.staged, true);
  assert.equal(jHi.data.verificationStatus, "admin_uploaded");
  assert.equal(jHi.data.officialVerified, false);
  assert.equal(jHi.data.syllabusOutlineStatus, "extracted");
  assert.match(jHi.data.syllabusOutline, /इकाई 1/);
  assert.match(jHi.data.syllabusOutline, /इकाई 2/);
  assert.ok(jHi.data.units.length >= 2);
});

test("Mission 1 R1/R2: scanned PDF and unparseable /ObjStm PDF attach cleanly with syllabusOutlineStatus=unavailable", async () => {
  const { d1, sqlite } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => 1_800_000_000_000 });
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_outline) VALUES (?, ?, ?)")
    .run("ex_manual", "Manual Exam", "Admin custom outline line 1\nAdmin custom outline line 2");

  // 1. Scanned PDF stages cleanly
  const scanned = buildScannedPdf();
  const f1 = new FormData();
  f1.set("file", new File([scanned], "scanned.pdf", { type: "application/pdf" }));
  f1.set("examName", "Manual Exam");
  const r1 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: f1 }, env);
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.staged, true);
  assert.equal(j1.data.syllabusOutlineStatus, "unavailable");
  assert.equal(j1.data.syllabusOutline, "");
  assert.equal(j1.data.officialVerified, false);

  // 2. Direct POST /api/exams/:id/syllabus with scanned PDF attaches cleanly AND preserves admin's manual outline
  const f2 = new FormData();
  f2.set("file", new File([scanned], "scanned_direct.pdf", { type: "application/pdf" }));
  const r2 = await app.request("/api/exams/ex_manual/syllabus", { method: "POST", body: f2 }, env);
  assert.equal(r2.status, 200);
  const j2 = await r2.json();
  assert.equal(j2.data.officialVerified, false);
  assert.equal(j2.data.verificationStatus, "admin_uploaded");
  assert.equal(j2.data.syllabusOutlineStatus, "unavailable");
  assert.equal(j2.data.syllabusHash, await sha256Hex(scanned));
  const row = sqlite.prepare("SELECT syllabus_outline, syllabus_hash FROM exams WHERE id = 'ex_manual'").get();
  assert.equal(row.syllabus_outline, "Admin custom outline line 1\nAdmin custom outline line 2");
  assert.equal(row.syllabus_hash, await sha256Hex(scanned));

  // 3. Direct POST with valid English text PDF still MUST NOT overwrite existing manual outline
  const eng = buildTextPdf(["Unit 1: Physics Mechanics", "Unit 2: Chemistry Organic"]);
  const f3 = new FormData();
  f3.set("file", new File([eng], "eng_direct.pdf", { type: "application/pdf" }));
  const r3 = await app.request("/api/exams/ex_manual/syllabus", { method: "POST", body: f3 }, env);
  assert.equal(r3.status, 200);
  const rowAfterEng = sqlite.prepare("SELECT syllabus_outline, syllabus_hash FROM exams WHERE id = 'ex_manual'").get();
  assert.equal(rowAfterEng.syllabus_outline, "Admin custom outline line 1\nAdmin custom outline line 2");
  assert.equal(rowAfterEng.syllabus_hash, await sha256Hex(eng));

  // 4. Extraction failure (/ObjStm PDF) still stages cleanly with syllabusOutlineStatus=unavailable
  const objStm = buildObjStmPdf();
  const f4 = new FormData();
  f4.set("file", new File([objStm], "compressed.pdf", { type: "application/pdf" }));
  f4.set("examName", "Manual Exam");
  const r4 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: f4 }, env);
  assert.equal(r4.status, 200);
  const j4 = await r4.json();
  assert.equal(j4.data.staged, true);
  assert.equal(j4.data.syllabusOutlineStatus, "unavailable");
  assert.equal(j4.data.officialVerified, false);
});

test("Mission 1 R1: invalid PDFs rejected, >15 MiB rejected with 413, exact 15 MiB accepted, and historical >15 MiB preview still readable", async () => {
  const { d1 } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const now = 1_800_000_000_000;
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => now });

  // Invalid PDFs
  const missingHeader = new Uint8Array(Buffer.from("<html>not a pdf</html>\n%%EOF\n"));
  const fBad1 = new FormData();
  fBad1.set("file", new File([missingHeader], "bad.pdf", { type: "application/pdf" }));
  const rBad1 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fBad1 }, env);
  assert.equal(rBad1.status, 200);
  assert.equal((await rBad1.json()).data.staged, false);

  const missingFooter = new Uint8Array(Buffer.from("%PDF-1.4\n1 0 obj<<>>endobj\ntruncated"));
  const fBad2 = new FormData();
  fBad2.set("file", new File([missingFooter], "trunc.pdf", { type: "application/pdf" }));
  const rBad2 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fBad2 }, env);
  assert.equal(rBad2.status, 200);
  const jBad2 = await rBad2.json();
  assert.equal(jBad2.data.staged, false);
  assert.equal(jBad2.data.failureReason, "invalid_pdf_magic");

  // Exact 15 MiB boundary accepted
  const exact15 = buildTextPdf(["Unit 1: Boundary Test", "Unit 2: Exact Fifteen MiB"], MAX_PDF_BYTES);
  assert.equal(exact15.byteLength, MAX_PDF_BYTES);
  assert.equal(validSyllabusPdf(exact15), true);
  const rExact = await app.request(
    "/api/admin/ai/syllabus-stage",
    {
      method: "POST",
      headers: { "Content-Type": "application/pdf", "x-file-name": "exact15.pdf" },
      body: exact15,
    },
    env
  );
  assert.equal(rExact.status, 200);
  assert.equal((await rExact.json()).data.staged, true);

  // 15 MiB + 1 rejected with 413 on stage & validator
  const over15 = buildTextPdf(["Unit 1: Over Limit", "Unit 2: Rejected"], MAX_PDF_BYTES + 1);
  assert.equal(over15.byteLength, MAX_PDF_BYTES + 1);
  assert.equal(validSyllabusPdf(over15), false);
  const rOver = await app.request(
    "/api/admin/ai/syllabus-stage",
    {
      method: "POST",
      headers: { "Content-Type": "application/pdf", "x-file-name": "over15.pdf" },
      body: over15,
    },
    env
  );
  assert.equal(rOver.status, 413);

  // Historical >15 MiB stored PDF remains readable on read-only admin preview (digest-verified)
  const histBytes = buildTextPdf(["Unit 1: Legacy Large", "Unit 2: Historical Syllabus"], MAX_PDF_BYTES + 4096);
  const histSha = await sha256Hex(histBytes);
  const histRef = "syllabi/legacy_large_hist.pdf";
  await bucket.put(histRef, histBytes);
  await upsertOfficialDocument(d1, {
    sha256: histSha,
    storageRef: histRef,
    fileName: "legacy_large_hist.pdf",
    fileSizeBytes: histBytes.byteLength,
    docType: "syllabus",
    approvedAt: now - 1000,
    revokedAt: null,
    verificationStatus: "admin_uploaded",
    captureMethod: "admin_upload",
    nowMs: now - 1000,
  });
  const rHistPreview = await app.request(
    `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(histRef)}&name=legacy_large_hist.pdf`,
    {},
    env
  );
  assert.equal(rHistPreview.status, 200);
  assert.equal((await rHistPreview.arrayBuffer()).byteLength, histBytes.byteLength);
});

test("Mission 1 R1: cross-account, cross-exam, expired, raw-ref, and revoked PDFs rejected; no verified_official inheritance", async () => {
  const { d1, sqlite } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const now = 1_800_000_000_000;
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => now });
  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('exam_a', 'Exam Alpha'), ('exam_b', 'Exam Beta')").run();

  const pdfBytes = buildTextPdf(["Unit 1: Security Test", "Unit 2: Scoping Isolation"]);
  const pdfSha = await sha256Hex(pdfBytes);

  // Admin A stages PDF for exam_a
  const fA = new FormData();
  fA.set("file", new File([pdfBytes], "sec.pdf", { type: "application/pdf" }));
  fA.set("examId", "exam_a");
  fA.set("examName", "Exam Alpha");
  const rStageA = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fA }, env);
  const jStageA = await rStageA.json();
  assert.equal(jStageA.data.staged, true);
  const stagedUrlA = jStageA.data.syllabusUrl;
  const rawRefOnly = new URL(stagedUrlA, "https://eve.local").searchParams.get("k");

  // 1. Cross-account: Admin B cannot attach Admin A's staged URL (with token OR raw ref)
  userRef.user = ADMIN_B;
  const rCrossAcctTok = await app.request("/api/exams/exam_a", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Exam Alpha", syllabusUrl: stagedUrlA }),
  }, env);
  assert.equal(rCrossAcctTok.status, 403);
  assert.equal((await rCrossAcctTok.json()).code, "REVIEW_TOKEN_FORBIDDEN");

  const rCrossAcctRaw = await app.request("/api/exams/exam_a", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Exam Alpha", syllabusUrl: `/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(rawRefOnly)}` }),
  }, env);
  assert.equal(rCrossAcctRaw.status, 400);
  assert.equal((await rCrossAcctRaw.json()).code, "DOC_GATE_REJECTED");

  // 2. Cross-exam: Admin A cannot attach exam_a's staged ref onto exam_b
  userRef.user = ADMIN_A;
  const rCrossExam = await app.request("/api/exams/exam_b", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Exam Beta", syllabusUrl: stagedUrlA }),
  }, env);
  assert.equal(rCrossExam.status, 400);
  assert.equal((await rCrossExam.json()).code, "REVIEW_TOKEN_SCOPE_MISMATCH");

  // 3. Expired token rejected
  const expiredToken = await signSyllabusReviewToken(env, {
    v: 1,
    opId: "expired-op",
    uid: ADMIN_A.uid,
    perm: "manage_exams",
    sha256: pdfSha,
    storageRef: rawRefOnly,
    sourceUrl: "",
    sourceHost: "",
    sourceKind: "web_source",
    captureMethod: "admin_upload",
    fileName: "sec.pdf",
    sizeBytes: pdfBytes.byteLength,
    page1Heading: "",
    docType: "syllabus",
    reviewReason: "Expired test",
    examId: "exam_a",
    examName: "Exam Alpha",
    boardName: "",
    post: "",
    department: "",
    subject: "",
    paper: "",
    stage: "",
    level: "",
    paperRole: "",
    officialYear: null,
    iat: Date.now() - MANUAL_STAGE_TOKEN_TTL_MS - 10_000,
    exp: Date.now() - 10_000,
  });
  const rExpired = await app.request("/api/exams/exam_a", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Exam Alpha", syllabusUrl: rawRefOnly, reviewToken: expiredToken }),
  }, env);
  assert.equal(rExpired.status, 400);
  assert.equal((await rExpired.json()).code, "REVIEW_TOKEN_EXPIRED");

  // 4. Revoked PDF rejected on stage, direct upload, and PUT
  const revokedBytes = buildTextPdf(["Unit 1: Revoked Doc", "Unit 2: Do Not Attach"]);
  const revokedSha = await sha256Hex(revokedBytes);
  await upsertOfficialDocument(d1, {
    sha256: revokedSha,
    storageRef: "syllabi/revoked_m1.pdf",
    fileName: "revoked_m1.pdf",
    fileSizeBytes: revokedBytes.byteLength,
    docType: "syllabus",
    revokedAt: now,
    revokeReason: "Withdrawn by board",
    nowMs: now,
  });
  const revStage = await stageBinaryOfficialSyllabusPdf(env, ADMIN_A, { bytes: revokedBytes, fileName: "rev.pdf" }, { now: () => now });
  assert.equal(revStage.staged, false);
  assert.equal(revStage.reviewReasonCode, "DOCUMENT_REVOKED");

  const fRevDirect = new FormData();
  fRevDirect.set("file", new File([revokedBytes], "rev.pdf", { type: "application/pdf" }));
  const rRevDirect = await app.request("/api/exams/exam_a/syllabus", { method: "POST", body: fRevDirect }, env);
  assert.equal(rRevDirect.status, 400);
  assert.equal((await rRevDirect.json()).code, "DOC_REVOKED");

  // 5. Public syllabus GET NEVER exposes newly staged/draft references
  const rPubDraftList = await app.request("/api/exams/exam_a/syllabi", {}, env);
  assert.equal(rPubDraftList.status, 200);
  assert.equal((await rPubDraftList.json()).data.documents.length, 0);

  const rPubUnattached = await app.request(`/api/exams/exam_a/syllabus?k=${encodeURIComponent(rawRefOnly)}`, {}, env);
  assert.equal(rPubUnattached.status, 404);

  // Even if a draft/staging preview URL were placed directly on an exams row, public GET blocks it!
  sqlite.prepare("UPDATE exams SET syllabus_url = ? WHERE id = 'exam_b'").run(stagedUrlA);
  const rPubExamRow = await app.request("/api/exams/exam_b", {}, env);
  assert.equal((await rPubExamRow.json()).data.syllabusUrl, "");
  const rPubExamPdf = await app.request("/api/exams/exam_b/syllabus", {}, env);
  assert.equal(rPubExamPdf.status, 404);

  // 6. Manual upload sharing SHA-256 with a verified_official Vault doc NEVER inherits verified_official
  const sharedBytes = buildTextPdf(["Unit 1: Shared Bytes", "Unit 2: Isolation Check"]);
  const sharedSha = await sha256Hex(sharedBytes);
  const sharedRef = "syllabi/verified_shared_m1.pdf";
  await bucket.put(sharedRef, sharedBytes);
  sqlite.prepare(
    `INSERT INTO official_documents (
       id, sha256, storage_ref, file_name, file_size_bytes, source_url,
       capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at
     ) VALUES (?, ?, ?, ?, ?, ?, 'worker_fetch', 'verified_official', 'syllabus', ?, NULL, ?, ?)`
  ).run(
    "doc_verified_shared", sharedSha, sharedRef, "verified_shared_m1.pdf", sharedBytes.byteLength,
    "https://upsc.gov.in/syllabus.pdf", now - 5000, now - 5000, now - 5000
  );
  const fShared = new FormData();
  fShared.set("file", new File([sharedBytes], "manual_copy.pdf", { type: "application/pdf" }));
  fShared.set("examId", "exam_a");
  fShared.set("examName", "Exam Alpha");
  const rShared = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fShared }, env);
  const jShared = await rShared.json();
  assert.equal(jShared.data.staged, true);
  assert.equal(jShared.data.deduplicated, true);
  assert.equal(jShared.data.verificationStatus, "admin_uploaded");
  assert.equal(jShared.data.officialVerified, false);
  assert.equal(jShared.data.captureMethod, "admin_upload");
  // Global doc row MUST NOT be downgraded
  const globalRow = sqlite.prepare("SELECT verification_status, capture_method FROM official_documents WHERE sha256 = ?").get(sharedSha);
  assert.equal(globalRow.verification_status, "verified_official");
  assert.equal(globalRow.capture_method, "worker_fetch");
});

test("Mission 1 R3: unrelated PUT without syllabusUrl or with unguarded empty syllabusUrl preserves attachment; explicit clear removes it", async () => {
  const { d1, sqlite } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => 1_800_000_000_000 });
  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('ex_keep', 'Preserve Exam')").run();

  const pdf = buildTextPdf(["Unit 1: Keep Me", "Unit 2: Do Not Wipe"]);
  const form = new FormData();
  form.set("file", new File([pdf], "keep.pdf", { type: "application/pdf" }));
  const up = await app.request("/api/exams/ex_keep/syllabus", { method: "POST", body: form }, env);
  assert.equal(up.status, 200);
  const upJson = await up.json();
  const originalUrl = upJson.data.syllabusUrl;
  const originalHash = upJson.data.syllabusHash;

  // 1. Unrelated edit omitting syllabusUrl preserves attachment
  const putOmit = await app.request("/api/exams/ex_keep", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Preserve Exam Renamed" }),
  }, env);
  assert.equal(putOmit.status, 200);
  const afterOmit = sqlite.prepare("SELECT syllabus_url, syllabus_file_name, syllabus_hash FROM exams WHERE id = 'ex_keep'").get();
  assert.equal(afterOmit.syllabus_url, originalUrl);
  assert.equal(afterOmit.syllabus_file_name, "keep.pdf");
  assert.equal(afterOmit.syllabus_hash, originalHash);

  // 2. Unrelated edit sending empty syllabusUrl WITHOUT explicit guard preserves attachment
  const putEmpty = await app.request("/api/exams/ex_keep", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Preserve Exam Again", syllabusUrl: "", syllabusFileName: "" }),
  }, env);
  assert.equal(putEmpty.status, 200);
  const afterEmpty = sqlite.prepare("SELECT syllabus_url, syllabus_file_name, syllabus_hash FROM exams WHERE id = 'ex_keep'").get();
  assert.equal(afterEmpty.syllabus_url, originalUrl);
  assert.equal(afterEmpty.syllabus_file_name, "keep.pdf");
  assert.equal(afterEmpty.syllabus_hash, originalHash);

  // 3. Explicit clearSyllabus: true removes attachment cleanly
  const putClear = await app.request("/api/exams/ex_keep", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ clearSyllabus: true, expectedSyllabusUrl: originalUrl }),
  }, env);
  assert.equal(putClear.status, 200);
  const afterClear = sqlite.prepare("SELECT syllabus_url, syllabus_hash FROM exams WHERE id = 'ex_keep'").get();
  assert.equal(afterClear.syllabus_url, "");
  assert.equal(afterClear.syllabus_hash, "");
});

test("Mission 1 R2 + RBAC: evidence/extract reads tg: ref via AssetStorage (no EMOJI_BUCKET required); RBAC enforces 401/403", async () => {
  const { d1 } = createTestD1();
  const userRef = { user: null };
  const tgPdf = buildTextPdf(["Unit 1: Telegram Vault PDF", "Unit 2: AssetStorage Abstraction"]);
  const tgSha = await sha256Hex(tgPdf);
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const s = String(url);
    if (s.includes("api.telegram.org") && s.includes("/getFile")) {
      return Response.json({ ok: true, result: { file_path: "docs/tg_test.pdf" } });
    }
    if (s.includes("api.telegram.org/file/")) {
      return new Response(tgPdf, { status: 200, headers: { "Content-Type": "application/pdf" } });
    }
    return origFetch(url);
  };
  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      if (userRef.user) c.set("user", userRef.user);
      await next();
    });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes({ now: () => 1_800_000_000_000 }));
    const envNoR2 = {
      DB: d1,
      OWNER_EMAILS: OWNER_EMAIL,
      TELEGRAM_BOT_TOKEN: "12345:TEST_TOKEN",
      TELEGRAM_MEDIA_CHANNEL_ID: "-100999",
      STUDENT_JWT_SECRET: SECRET,
      // Intentionally omit EMOJI_BUCKET to prove AssetStorage abstraction handles tg: refs!
    };
    const doc = await upsertOfficialDocument(d1, {
      sha256: tgSha,
      storageRef: "tg:777:BQAC_TG_TEST",
      fileName: "tg_test.pdf",
      fileSizeBytes: tgPdf.byteLength,
      docType: "syllabus",
      verificationStatus: "admin_uploaded",
      nowMs: 1_800_000_000_000,
    });

    // Unauthenticated -> 401
    const r401 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST" }, envNoR2);
    assert.equal(r401.status, 401);

    // Student -> 403
    userRef.user = STUDENT;
    const r403 = await app.request("/api/admin/ai/syllabus-stage", { method: "POST" }, envNoR2);
    assert.equal(r403.status, 403);

    // Admin reads tg: ref via /api/admin/ai/evidence/extract with NO R2 binding
    userRef.user = ADMIN_A;
    const rExt = await app.request("/api/admin/ai/evidence/extract", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ documentId: doc.id }),
    }, envNoR2);
    assert.equal(rExt.status, 200);
    const jExt = await rExt.json();
    assert.equal(jExt.success, true);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Mission 1 regression fixes: fail-closed storageRef/expiresAt, raw-ref rejected even for same admin, >2048 Hindi staged URL accepted, committed manual link survives TTL across admins, and draft preview isolated", async () => {
  const { d1, sqlite } = createTestD1();
  const bucket = makeMemoryBucket();
  const userRef = { user: ADMIN_A };
  const now = 1_800_000_000_000;
  const { app, env } = makeApp(d1, bucket, userRef, { now: () => now });
  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('exam_raw', 'Raw Ref Exam'), ('exam_ttl', 'TTL Exam')").run();

  // 1. isPerLinkReviewAuthorized fails closed when boundStorageRef is set and storageRef or expiresAt is missing
  const fakeSha = "a".repeat(64);
  const boundMeta = buildPerLinkReviewVerifyJson({
    reviewedByUid: ADMIN_A.uid,
    reviewedAt: now,
    reviewOpId: "op-fail-closed",
    reviewedPdfSha256: fakeSha,
    boundExamId: "exam_raw",
    boundScopeKey: "scope-1",
    boundStorageRef: "syllabi/bound.pdf",
    sourceKind: "web_source",
    sourceUrl: "",
    reviewReason: "manual",
  });
  assert.equal(isPerLinkReviewAuthorized(boundMeta, { sha256: fakeSha, examId: "exam_raw", storageRef: "" }), false);
  assert.equal(isPerLinkReviewAuthorized(boundMeta, { sha256: fakeSha, examId: "exam_raw" }), false);
  assert.equal(
    isPerLinkReviewAuthorized(boundMeta, {
      sha256: fakeSha,
      examId: "exam_raw",
      storageRef: "syllabi/bound.pdf",
      enforceExpiry: true,
      nowMs: now + 1000,
    }),
    false
  );

  // 2. Raw storage ref alone (NO reviewToken) MUST be rejected even for the SAME admin UID
  const pdf = buildTextPdf(["Unit 1: Raw Ref Block", "Unit 2: Require Signed Token"]);
  const fStage = new FormData();
  fStage.set("file", new File([pdf], "raw_ref.pdf", { type: "application/pdf" }));
  fStage.set("examId", "exam_raw");
  fStage.set("examName", "Raw Ref Exam");
  const jStage = await (await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fStage }, env)).json();
  assert.equal(jStage.data.staged, true);
  const rawRef = new URL(jStage.data.syllabusUrl, "https://eve.local").searchParams.get("k");
  const rSameAdminRaw = await app.request("/api/exams/exam_raw", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Raw Ref Exam", syllabusUrl: rawRef }),
  }, env);
  assert.equal(rSameAdminRaw.status, 400);
  assert.equal((await rSameAdminRaw.json()).code, "REVIEW_TOKEN_REQUIRED");

  // 3. Unattached new-exam draft preview without reviewToken is denied to ADMIN_B
  const fDraft = new FormData();
  fDraft.set("file", new File([pdf], "draft_priv.pdf", { type: "application/pdf" }));
  fDraft.set("examName", "Unattached Draft Exam");
  const jDraft = await (await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fDraft }, env)).json();
  const draftRef = new URL(jDraft.data.syllabusUrl, "https://eve.local").searchParams.get("k");
  userRef.user = ADMIN_B;
  const rDraftB = await app.request(`/api/admin/ai/syllabus-stage/preview?k=${encodeURIComponent(draftRef)}`, {}, env);
  assert.equal(rDraftB.status, 409);

  // 4. Hindi/long-scoped staged URL > 2048 chars succeeds on POST /api/exams and stores short canonical URL
  userRef.user = ADMIN_A;
  const hindiName = "राजस्थान लोक सेवा आयोग वरिष्ठ अध्यापक परीक्षा 2026 मुख्य प्रश्नपत्र द्वितीय";
  const hindiFile = "राजस्थान_लोक_सेवा_आयोग_वरिष्ठ_अध्यापक_सिलेबस_2026_हिन्दी_माध्यम.pdf";
  const fHi = new FormData();
  fHi.set("file", new File([pdf], hindiFile, { type: "application/pdf" }));
  fHi.set("examName", hindiName);
  fHi.set("boardName", "राजस्थान लोक सेवा आयोग");
  fHi.set("subject", "हिन्दी साहित्य एवं व्याकरण");
  fHi.set("paper", "प्रश्नपत्र द्वितीय");
  const jHi = await (await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: fHi }, env)).json();
  assert.equal(jHi.data.staged, true);
  assert.ok(jHi.data.syllabusUrl.length > 2048, "Expected staged Hindi reviewToken URL to exceed 2048 chars");
  const rCreateHi = await app.request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: hindiName,
      boardName: "राजस्थान लोक सेवा आयोग",
      subject: "हिन्दी साहित्य एवं व्याकरण",
      paper: "प्रश्नपत्र द्वितीय",
      syllabusUrl: jHi.data.syllabusUrl,
    }),
  }, env);
  assert.equal(rCreateHi.status, 201);
  const jCreateHi = await rCreateHi.json();
  assert.ok(jCreateHi.data.syllabusUrl.startsWith("/api/exams/"));
  assert.ok(jCreateHi.data.syllabusUrl.length < 512);
  assert.equal(jCreateHi.data.markingRules.officialVerified, false);

  // 5. Direct POST /api/exams/:id/syllabus returns units, and committed attachment stays re-savable past 2h TTL across admins
  const fDir = new FormData();
  fDir.set("file", new File([pdf], "ttl.pdf", { type: "application/pdf" }));
  const rDir = await app.request("/api/exams/exam_ttl/syllabus", { method: "POST", body: fDir }, env);
  assert.equal(rDir.status, 200);
  const jDir = await rDir.json();
  assert.ok(Array.isArray(jDir.data.units) && jDir.data.units.length >= 2);
  const origNow = Date.now;
  Date.now = () => origNow() + MANUAL_STAGE_TOKEN_TTL_MS + 3_600_000;
  try {
    userRef.user = ADMIN_B;
    const rResave = await app.request("/api/exams/exam_ttl", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ examName: "TTL Exam Renamed", syllabusUrl: jDir.data.syllabusUrl }),
    }, env);
    assert.equal(rResave.status, 200);
    const jResave = await rResave.json();
    const origK = new URL(jDir.data.syllabusUrl, "https://eve.local").searchParams.get("k");
    const newK = new URL(jResave.data.syllabusUrl, "https://eve.local").searchParams.get("k");
    assert.equal(newK, origK);
    assert.equal(jResave.data.markingRules.officialVerified, false);
  } finally {
    Date.now = origNow;
  }
});

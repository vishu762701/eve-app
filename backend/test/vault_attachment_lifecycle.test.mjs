import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { examRoutes } from "../src/routes/exams.ts";
import { bannerRoutes } from "../src/routes/banners.ts";
import { telegramMiniAppApi } from "../src/routes/telegramMiniApp.ts";
import { telegramWebhookRoutes } from "../src/routes/telegramWebhook.ts";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  parseCanonicalStorageRef,
  telegramRefsMatchSameAsset,
} from "../src/storage.ts";
import {
  inspectSyllabusRefUsage,
  retainSyllabusMedia,
  cleanupMedia,
} from "../src/services/mediaCleanup.ts";
import {
  buildReplaceExamAttachmentStatements,
} from "../src/services/syllabusAttachment.ts";
import {
  deleteCachedVaultSyllabusByHash,
  uploadOrReuseVaultSyllabusPdf,
  upsertOfficialDocument,
} from "../src/services/adminSyllabusCopilot.ts";
import { ingestStoredSyllabusPdfLocally } from "../src/util/pdfText.ts";
import {
  updateExamSyllabusForMcp,
  syncOfficialSyllabusForMcp,
} from "../src/mcp/eveMcpService.ts";
import { MAX_PDF_BYTES, sha256Hex } from "../src/services/adminAiCopilot.ts";
import { maybeHandleGeminiGateFetch, readableFixturePdf, currentFixtureProof } from "./support/recordedDocGate.mjs";
import { resetGeminiFailoverStateForTests } from "../src/services/adminAiCopilot.ts";

const OWNER_EMAIL = "owner@eve.test";
const TG_OWNER_ID = 987654321;
const BOT_TOKEN = "123456:TEST_BOT_TOKEN_REDACT_ME";
const WEBHOOK_SECRET = "test-webhook-secret-xyz";
const JWT_SECRET = "lifecycle-test-jwt-secret-0123456789abcdef";

async function buildInitData(botToken, tgUserId, nowSec = Math.floor(Date.now() / 1000)) {
  const userJson = JSON.stringify({ id: tgUserId, username: "owner", first_name: "Eve" });
  const pairs = [
    ["auth_date", String(nowSec)],
    ["user", userJson],
  ].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));
  const dataCheckString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");
  const enc = new TextEncoder();
  const webAppKey = await crypto.subtle.importKey("raw", enc.encode("WebAppData"), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const secretBytes = await crypto.subtle.sign("HMAC", webAppKey, enc.encode(botToken));
  const dataKey = await crypto.subtle.importKey("raw", secretBytes, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sigBytes = await crypto.subtle.sign("HMAC", dataKey, enc.encode(dataCheckString));
  const hash = Array.from(new Uint8Array(sigBytes)).map((b) => b.toString(16).padStart(2, "0")).join("");
  const params = new URLSearchParams(pairs);
  params.set("hash", hash);
  return params.toString();
}

function buildTextPdf(lines, exactSizeBytes = 0) {
  const safe = (s) => s.replace(/\\/g, "\\\\").replace(/\(/g, "\\(").replace(/\)/g, "\\)");
  const content = "BT\n/F1 12 Tf\n" + lines.map((l, i) => `1 0 0 1 40 ${760 - i * 18} Tm (${safe(l)}) Tj`).join("\n") + "\nET\n";
  const pdf =
    "%PDF-1.4\n" +
    "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
    "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
    "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >>\nendobj\n" +
    `4 0 obj\n<< /Length ${Buffer.byteLength(content, "latin1")} >>\nstream\n${content}endstream\nendobj\n` +
    "%%EOF\n";
  if (exactSizeBytes > 0) {
    const prefix = Buffer.from(pdf.slice(0, -6), "latin1");
    const footer = Buffer.from("%%EOF\n", "latin1");
    const out = new Uint8Array(exactSizeBytes);
    out.set(prefix, 0);
    out.fill(0x20, prefix.length, exactSizeBytes - footer.length);
    out.set(footer, exactSizeBytes - footer.length);
    return out;
  }
  return new Uint8Array(Buffer.from(pdf, "latin1"));
}

function buildHindiUtf16Pdf(lines) {
  const hexLines = lines.map((line) => {
    const buf = Buffer.from(line, "utf16le");
    const be = Buffer.alloc(2 + buf.length);
    be[0] = 0xfe; be[1] = 0xff;
    for (let i = 0; i < buf.length; i += 2) {
      be[2 + i] = buf[i + 1];
      be[2 + i + 1] = buf[i];
    }
    return `<${be.toString("hex").toUpperCase()}>`;
  });
  const content = "BT\n/F1 12 Tf\n" + hexLines.map((h, i) => `1 0 0 1 40 ${760 - i * 18} Tm ${h} Tj`).join("\n") + "\nET\n";
  return new Uint8Array(
    Buffer.from(
      "%PDF-1.4\n" +
        "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
        "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
        "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >>\nendobj\n" +
        `4 0 obj\n<< /Length ${Buffer.byteLength(content, "latin1")} >>\nstream\n${content}endstream\nendobj\n` +
        "%%EOF\n",
      "latin1"
    )
  );
}

function buildScannedPdf() {
  return new Uint8Array(
    Buffer.from(
      "%PDF-1.4\n" +
        "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
        "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
        "3 0 obj\n<< /Type /Page /Parent 2 0 R /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n" +
        "4 0 obj\n<< /Type /XObject /Subtype /Image /Width 600 /Height 800 /Length 8 >>\nstream\nJPEGDATA\nendstream\nendobj\n" +
        "5 0 obj\n<< /Length 22 >>\nstream\nq 600 0 0 800 0 0 cm /Im0 Do Q\nendstream\nendobj\n" +
        "%%EOF\n",
      "latin1"
    )
  );
}

function makeApp(d1, userRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (userRef?.user) c.set("user", userRef.user);
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/banners", bannerRoutes);
  app.route("/api/telegram/miniapp", telegramMiniAppApi);
  app.route("/api/telegram/webhook", telegramWebhookRoutes);
  app.route("/api/admin/ai", createAdminAiCopilotRoutes());
  return app;
}

function makeBaseEnv(d1, extra = {}) {
  return {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    STUDENT_JWT_SECRET: JWT_SECRET,
    TELEGRAM_BOT_TOKEN: BOT_TOKEN,
    TELEGRAM_MEDIA_CHANNEL_ID: "-100999",
    TELEGRAM_OWNER_ID: String(TG_OWNER_ID),
    TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    GEMINI_API_KEY_1: "test-gate-key",
    ...extra,
  };
}

function seedOwner(sqlite) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  sqlite.prepare("INSERT OR IGNORE INTO admin_rights (email, rights, custom_title) VALUES (?, ?, 'Owner')")
    .run(OWNER_EMAIL, JSON.stringify(["manage_exams", "manage_syllabus", "manage_content"]));
}

test("R1: canonical Telegram reference parsing handles full, legacy, differing representations, and malformed/ambiguous refs", () => {
  const full = parseCanonicalStorageRef("tg:701:BQAC_FILE_A");
  assert.equal(full.kind, "telegram");
  assert.equal(full.messageId, "701");
  assert.equal(full.fileId, "BQAC_FILE_A");
  assert.equal(full.legacyFileOnly, false);

  const legacy = parseCanonicalStorageRef("tg:BQAC_FILE_A");
  assert.equal(legacy.kind, "telegram");
  assert.equal(legacy.messageId, null);
  assert.equal(legacy.fileId, "BQAC_FILE_A");
  assert.equal(legacy.legacyFileOnly, true);

  assert.equal(telegramRefsMatchSameAsset("tg:701:BQAC_FILE_A", "tg:BQAC_FILE_A"), "same");
  assert.equal(telegramRefsMatchSameAsset("tg:701:BQAC_FILE_A", "tg:701:BQAC_FILE_B"), "same");
  assert.equal(telegramRefsMatchSameAsset("/api/exams/e1/syllabus?k=tg%3A701%3ABQAC_FILE_A&v=9", "tg:701:BQAC_FILE_A"), "same");
  assert.equal(telegramRefsMatchSameAsset("tg:701:BQAC_FILE_A", "tg:702:BQAC_FILE_B"), "different");

  // Malformed and ambiguous forms fail safe as "ambiguous"
  for (const bad of [
    "tg:",
    "tg::FILE_A",
    "tg:0:FILE_A",
    "tg:notanumber:FILE_A",
    "tg:701:",
    "tg:701:FILE_A:EXTRA",
    "/api/exams/e1/syllabus?k=tg%253A701%253AFILE_A",
    "/api/exams/e1/syllabus?k=tg:701:A&ref=tg:702:B",
    "syllabi/../secret.pdf",
  ]) {
    assert.equal(parseCanonicalStorageRef(bad).kind, "malformed", `Expected malformed for ${bad}`);
    assert.equal(telegramRefsMatchSameAsset(bad, "tg:701:FILE_A"), "ambiguous", `Expected ambiguous for ${bad}`);
  }
});

test("R1: shared PDF survives single delete, cascade delete, Mini App clear, Mini App delete, and pending refs with zero deleteMessage calls", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwner(sqlite);

  const deleteCalls = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    const s = String(url);
    if (s.includes("/deleteMessage")) deleteCalls.push({ url: s, body: String(init?.body || "") });
    return Response.json({ ok: true, result: true });
  });

  const now = 1_800_000_000_000;
  const sharedRef = "tg:501:SHARED_SYL_PDF";
  const sharedSha = "a".repeat(64);
  sqlite.prepare(
    `INSERT INTO official_documents (
       id, sha256, storage_ref, vault_message_id, vault_file_id, file_name, file_size_bytes,
       capture_method, verification_status, doc_type, approved_at, revoked_at, created_at, updated_at
     ) VALUES ('odoc_shared', ?, ?, '501', 'SHARED_SYL_PDF', 'shared.pdf', 1024, 'admin_upload', 'admin_uploaded', 'syllabus', ?, NULL, ?, ?)`
  ).run(sharedSha, sharedRef, now, now, now);

  sqlite.prepare(
    `INSERT INTO exams (id, exam_name, syllabus_url, syllabus_file_name, syllabus_hash, avatar_url, image_url)
     VALUES
       ('ex_parent', 'Parent Exam', '/api/exams/ex_parent/syllabus?k=tg%3A501%3ASHARED_SYL_PDF&v=1', 'shared.pdf', ?, '/api/exams/ex_parent/avatar?k=tg%3A900%3AAV_PARENT', '/api/exams/ex_parent/avatar?k=tg%3A900%3AAV_PARENT'),
       ('ex_child', 'Child Exam', '/api/exams/ex_child/syllabus?k=tg%3A501%3ASHARED_SYL_PDF&v=1', 'shared.pdf', ?, '', ''),
       ('ex_other', 'Other Exam', '/api/exams/ex_other/syllabus?k=tg%3ASHARED_SYL_PDF&v=1', 'shared.pdf', ?, '', ''),
       ('ex_mini', 'Mini Exam', '/api/exams/ex_mini/syllabus?k=tg%3A501%3ASHARED_SYL_PDF&v=1', 'shared.pdf', ?, '', '')`
  ).run(sharedSha, sharedSha, sharedSha, sharedSha);
  sqlite.prepare("UPDATE exams SET parent_exam_id = 'ex_parent' WHERE id = 'ex_child'").run();

  const insLink = sqlite.prepare(
    `INSERT INTO official_document_links (
       id, document_id, exam_id, exam_key, is_latest, created_at, updated_at
     ) VALUES (?, 'odoc_shared', ?, ?, 1, ?, ?)`
  );
  insLink.run("lnk_p", "ex_parent", "parent exam", now, now);
  insLink.run("lnk_c", "ex_child", "child exam", now, now);
  insLink.run("lnk_o", "ex_other", "other exam", now, now);
  insLink.run("lnk_m", "ex_mini", "mini exam", now, now);
  insLink.run("lnk_staged", "", "staged exam", now, now);

  sqlite.prepare(
    `INSERT INTO syllabus_pending_updates (
       id, board_id, board_name, source_url, file_name, sha256, storage_ref, status, created_at, updated_at
     ) VALUES ('upd_p1', 'rpsc', 'RPSC', 'https://rpsc.rajasthan.gov.in/a.pdf', 'shared.pdf', ?, ?, 'pending', ?, ?)`
  ).run(sharedSha, sharedRef, now, now);

  const userRef = { user: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true } };
  const app = makeApp(d1, userRef);
  const env = makeBaseEnv(d1);

  // 1. Parent cascade delete deletes ex_parent + ex_child, removes parent avatar (non-syllabus),
  //    RETAINS shared syllabus (ZERO deleteMessage for 501!), and records SKIPPED_SHARED receipt.
  const delParent = await app.request("/api/exams/ex_parent", { method: "DELETE" }, env);
  assert.equal(delParent.status, 200);
  assert.equal(deleteCalls.some((c) => c.body.includes("501")), false, "Shared syllabus message 501 must NEVER be deleted");
  assert.equal(deleteCalls.some((c) => c.body.includes("900")), true, "Non-syllabus avatar message 900 cleanup must remain intact");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM official_documents WHERE id = 'odoc_shared'").get().n, 1);
  assert.equal(sqlite.prepare("SELECT is_latest FROM official_document_links WHERE id = 'lnk_p'").get().is_latest, 0);
  assert.equal(sqlite.prepare("SELECT is_latest FROM official_document_links WHERE id = 'lnk_c'").get().is_latest, 0);
  assert.equal(sqlite.prepare("SELECT is_latest FROM official_document_links WHERE id = 'lnk_o'").get().is_latest, 1);

  // 2. Mini App syllabus clear detaches ex_mini completely, keeps shared Vault bytes, records receipt.
  const initData = await buildInitData(BOT_TOKEN, TG_OWNER_ID);
  const clearMini = await app.request("/api/telegram/miniapp/exams/ex_mini/syllabus", {
    method: "DELETE",
    headers: { "X-Telegram-Init-Data": initData },
  }, env);
  assert.equal(clearMini.status, 200);
  const miniRow = sqlite.prepare("SELECT syllabus_url, syllabus_hash, syllabus_size_bytes FROM exams WHERE id = 'ex_mini'").get();
  assert.equal(miniRow.syllabus_url, "");
  assert.equal(miniRow.syllabus_hash, "");
  assert.equal(miniRow.syllabus_size_bytes, 0);
  assert.equal(deleteCalls.some((c) => c.body.includes("501")), false);

  // 3. Mini App exam delete removes ex_mini, never calls deleteMessage on syllabus ref.
  const delMiniExam = await app.request("/api/telegram/miniapp/exams/ex_mini", {
    method: "DELETE",
    headers: { "X-Telegram-Init-Data": initData },
  }, env);
  assert.equal(delMiniExam.status, 200);
  assert.equal(deleteCalls.some((c) => c.body.includes("501")), false);

  // 4. Staged/pending refs block unused status even after ex_other is detached.
  sqlite.prepare("UPDATE exams SET syllabus_url = '' WHERE id = 'ex_other'").run();
  sqlite.prepare("UPDATE official_document_links SET is_latest = 0 WHERE id = 'lnk_o'").run();
  const usageWithPending = await inspectSyllabusRefUsage(d1, sharedRef);
  assert.equal(usageWithPending.status, "in_use");
  assert.ok(usageWithPending.reasons.includes("official_document") || usageWithPending.reasons.includes("pending_update"));

  // 5. cleanupMedia fails safe on malformed ref & syllabi/ ref (never calls deleteMessage)
  const beforeLen = deleteCalls.length;
  assert.equal(await cleanupMedia(env, "tg:notnumeric:BAD", "req-malformed"), false);
  assert.equal(await cleanupMedia(env, "syllabi/test_keep.pdf", "req-syl"), true);
  assert.equal(deleteCalls.length, beforeLen);

  // 6. Verify receipts contain ZERO raw Telegram refs or bot tokens
  const allReceipts = sqlite.prepare("SELECT * FROM vault_operation_receipts").all();
  assert.ok(allReceipts.length >= 2);
  const serialized = JSON.stringify(allReceipts);
  assert.equal(serialized.includes("SHARED_SYL_PDF"), false);
  assert.equal(serialized.includes("tg:501"), false);
  assert.equal(serialized.includes(BOT_TOKEN), false);
});

test("R1/R2: deleteCachedVaultSyllabusByHash NEVER deletes another exam's link/doc and fails safe on DB lookup errors", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  const sha = "b".repeat(64);
  sqlite.prepare(
    `INSERT INTO official_documents (
       id, sha256, storage_ref, file_name, file_size_bytes, capture_method, verification_status,
       doc_type, approved_at, revoked_at, created_at, updated_at
     ) VALUES ('odoc_b', ?, 'tg:601:DOC_B', 'doc_b.pdf', 512, 'admin_upload', 'admin_uploaded', 'syllabus', ?, NULL, ?, ?)`
  ).run(sha, now, now, now);
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url) VALUES ('ex_a', 'Exam A', '/api/exams/ex_a/syllabus?k=tg%3A601%3ADOC_B&v=1')").run();
  sqlite.prepare("INSERT INTO official_document_links (id, document_id, exam_id, exam_key, is_latest, created_at, updated_at) VALUES ('lnk_a', 'odoc_b', 'ex_a', 'exam a', 1, ?, ?)").run(now, now);

  // Legacy 2-arg call from a failing upload on another exam MUST skip deletion!
  const res1 = await deleteCachedVaultSyllabusByHash(d1, sha);
  assert.equal(res1.deleted, false);
  assert.equal(res1.status, "SKIPPED_SHARED");
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM official_documents WHERE id = 'odoc_b'").get().n, 1);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM official_document_links WHERE id = 'lnk_a'").get().n, 1);

  // Owner-scoped call for exam_b cannot touch exam_a's link or doc!
  const res2 = await deleteCachedVaultSyllabusByHash(d1, sha, { ownerExamId: "ex_b", allowDeleteUnreferencedRow: true });
  assert.equal(res2.deleted, false);
  assert.equal(res2.status, "SKIPPED_SHARED");

  // Lookup error fails safe
  const brokenDb = {
    prepare: () => ({
      bind() { return this; },
      first: async () => { throw new Error("D1_TRANSIENT_ERROR"); },
      all: async () => { throw new Error("D1_TRANSIENT_ERROR"); },
      run: async () => { throw new Error("D1_TRANSIENT_ERROR"); },
    }),
  };
  const resErr = await deleteCachedVaultSyllabusByHash(brokenDb, sha);
  assert.equal(resErr.deleted, false);
  assert.equal(resErr.status, "LOOKUP_ERROR");

  const retErr = await retainSyllabusMedia({ DB: brokenDb }, {
    storageRef: "tg:601:DOC_B",
    operation: "DELETE",
    actorUid: "owner-1",
    examId: "ex_b",
  });
  assert.equal(retErr.status, "SKIPPED_SHARED");
  assert.equal(retErr.usage.status, "lookup_error");
  sqlite.close();
});

test("R2: cross-isolate ON CONFLICT(sha256) upload race always returns persisted canonical D1 storage_ref", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());

  const pdfBytes = buildTextPdf(["Unit 1: Cross Isolate Dedup", "Unit 2: Canonical Winner Ref"]);
  const sha = await sha256Hex(pdfBytes);

  // Wrap D1 in TWO distinct object references so WeakMap in uploadOrReuseVaultSyllabusPdf does NOT coalesce them!
  let msgSeq = 700;
  let uploadCount = 0;
  t.mock.method(globalThis, "fetch", async (url) => {
    if (String(url).includes("/sendDocument")) {
      uploadCount++;
      const mid = ++msgSeq;
      return Response.json({ ok: true, result: { message_id: mid, document: { file_id: `FILE_${mid}` } } });
    }
    return Response.json({ ok: true, result: true });
  });

  const makeIsolateDb = () => ({
    prepare: (sql) => d1.prepare(sql),
    batch: (stmts) => d1.batch(stmts),
  });
  const env = makeBaseEnv(d1);

  const [r1, r2] = await Promise.all([
    uploadOrReuseVaultSyllabusPdf({
      db: makeIsolateDb(),
      env,
      sha256: sha,
      pdfBytes,
      vaultPath: `syllabi/iso1_${sha.slice(0, 6)}.pdf`,
      fileName: "iso1.pdf",
      nowMs: 1_800_000_000_001,
      verificationStatus: "admin_uploaded",
      captureMethod: "admin_upload",
      docType: "syllabus",
      deferAssociation: true,
    }),
    uploadOrReuseVaultSyllabusPdf({
      db: makeIsolateDb(),
      env,
      sha256: sha,
      pdfBytes,
      vaultPath: `syllabi/iso2_${sha.slice(0, 6)}.pdf`,
      fileName: "iso2.pdf",
      nowMs: 1_800_000_000_002,
      verificationStatus: "admin_uploaded",
      captureMethod: "admin_upload",
      docType: "syllabus",
      deferAssociation: true,
    }),
  ]);

  const canonical = sqlite.prepare("SELECT storage_ref, vault_message_id, vault_file_id FROM official_documents WHERE sha256 = ?").get(sha);
  assert.ok(canonical);
  assert.equal(r1.storageRef, canonical.storage_ref, "Isolate 1 MUST return canonical persisted storage_ref");
  assert.equal(r2.storageRef, canonical.storage_ref, "Isolate 2 MUST return canonical persisted storage_ref");
  assert.equal(r1.officialDoc.storageRef, canonical.storage_ref);
  assert.equal(r2.officialDoc.storageRef, canonical.storage_ref);
  assert.ok(canonical.storage_ref.includes(`tg:${canonical.vault_message_id}:${canonical.vault_file_id}`));
  if (uploadCount === 2) {
    assert.ok(r1.deduplicated || r2.deduplicated, "Losing isolate must report deduplicated=true");
  }
});

test("R3: full metadata parity across REST upload, Mini App upload/clear, and Telegram Webhook upload", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwner(sqlite);

  const fixtureBytes = readableFixturePdf("Parity Exam", 2026);
  const fixtureSha = await sha256Hex(fixtureBytes);
  let msgSeq = 800;
  resetGeminiFailoverStateForTests();
  t.mock.method(globalThis, "fetch", async (url, init) => {
    const gate = maybeHandleGeminiGateFetch(url, init);
    if (gate) return gate;
    const s = String(url);
    if (s.includes("/sendDocument")) {
      const mid = ++msgSeq;
      return Response.json({ ok: true, result: { message_id: mid, document: { file_id: `PARITY_${mid}` } } });
    }
    if (s.includes("/getFile")) {
      return Response.json({ ok: true, result: { file_path: "docs/parity.pdf" } });
    }
    if (s.includes("/file/bot")) {
      return new Response(fixtureBytes, { status: 200, headers: { "Content-Type": "application/pdf" } });
    }
    if (s.includes("/sendMessage")) {
      return Response.json({ ok: true, result: { message_id: 999 } });
    }
    if (s.includes("/deleteMessage")) {
      throw new Error("Physical deleteMessage MUST NOT be called for syllabus PDFs");
    }
    return new Response("unexpected", { status: 500 });
  });

  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_outline, marking_rules_json) VALUES (?, ?, ?, ?)").run(
    "ex_rest", "Parity Exam", "Manual REST Outline", JSON.stringify({ officialVerified: true })
  );
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_outline, marking_rules_json) VALUES (?, ?, ?, ?)").run(
    "ex_mini", "Parity Exam Mini", "", JSON.stringify({ officialVerified: true })
  );
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_outline, marking_rules_json) VALUES (?, ?, ?, ?)").run(
    "ex_hook", "Parity Exam Hook", "", JSON.stringify({ officialVerified: true })
  );

  const userRef = { user: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true } };
  const app = makeApp(d1, userRef);
  const env = makeBaseEnv(d1);

  // 1. REST upload (manual outline preserved, officialVerified reset to false, hash = PDF SHA-256)
  const restRes = await app.request("/api/exams/ex_rest/syllabus", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ base64: Buffer.from(fixtureBytes).toString("base64"), fileName: "rest.pdf", sourceUrl: "https://rpsc.rajasthan.gov.in/rest.pdf" }),
  }, env);
  assert.equal(restRes.status, 200);

  // 2. Mini App upload
  const initData = await buildInitData(BOT_TOKEN, TG_OWNER_ID);
  const miniRes = await app.request("/api/telegram/miniapp/exams/ex_mini/syllabus", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Init-Data": initData },
    body: JSON.stringify({ base64: Buffer.from(fixtureBytes).toString("base64"), fileName: "mini.pdf", sourceUrl: "https://rpsc.rajasthan.gov.in/mini.pdf" }),
  }, env);
  assert.equal(miniRes.status, 200);

  // 3. Webhook upload
  const hookRes = await app.request("/api/telegram/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
    body: JSON.stringify({
      update_id: 900001,
      message: {
        from: { id: TG_OWNER_ID, first_name: "Owner" },
        chat: { id: TG_OWNER_ID, type: "private" },
        caption: "/syllabus Parity Exam Hook",
        document: { file_id: "tg_hook_doc", file_name: "hook.pdf" },
      },
    }),
  }, env);
  assert.equal(hookRes.status, 200);

  for (const [eid, expectedName] of [["ex_rest", "rest.pdf"], ["ex_mini", "mini.pdf"], ["ex_hook", "hook.pdf"]]) {
    const row = sqlite.prepare("SELECT * FROM exams WHERE id = ?").get(eid);
    assert.ok(row.syllabus_url.includes(`/api/exams/${eid}/syllabus?k=`), `${eid} url mismatch`);
    assert.equal(row.syllabus_file_name, expectedName);
    assert.equal(row.syllabus_size_bytes, fixtureBytes.byteLength);
    assert.ok(row.syllabus_uploaded_at > 0);
    assert.equal(row.syllabus_hash, fixtureSha, `${eid} must store PDF byte SHA-256`);
    assert.equal(JSON.parse(row.marking_rules_json).officialVerified, false, `${eid} must reset officialVerified`);
    const link = sqlite.prepare("SELECT is_latest, verification_status FROM official_document_links WHERE exam_id = ? AND is_latest = 1").get(eid);
    assert.ok(link, `${eid} must have active official_document_links row`);
  }
  assert.equal(sqlite.prepare("SELECT syllabus_outline FROM exams WHERE id = 'ex_rest'").get().syllabus_outline, "Manual REST Outline");
  assert.equal(sqlite.prepare("SELECT official_syllabus_url FROM exams WHERE id = 'ex_mini'").get().official_syllabus_url, "https://rpsc.rajasthan.gov.in/mini.pdf");
});

test("R3: manual Pick PDF accepts scanned, Hindi, and exact 15 MiB PDFs without doc gate and enforces PUT clear guards", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwner(sqlite);

  let uploadSeq = 910;
  let geminiCalled = false;
  t.mock.method(globalThis, "fetch", async (url) => {
    if (String(url).includes("generativelanguage.googleapis.com")) {
      geminiCalled = true;
      return new Response("SHOULD_NOT_CALL_GEMINI", { status: 500 });
    }
    const mid = ++uploadSeq;
    return Response.json({ ok: true, result: { message_id: mid, document: { file_id: `MAN_${mid}` } } });
  });

  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('ex_man', 'Manual Guard Exam')").run();
  const userRef = { user: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true } };
  const app = makeApp(d1, userRef);
  const env = makeBaseEnv(d1);

  // Scanned PDF
  const scanned = buildScannedPdf();
  const rScan = await app.request("/api/exams/ex_man/syllabus", {
    method: "POST",
    headers: { "Content-Type": "application/pdf", "x-file-name": "scanned.pdf" },
    body: scanned,
  }, env);
  assert.equal(rScan.status, 200);
  assert.equal(geminiCalled, false);

  // Hindi UTF-16 PDF
  const hindi = buildHindiUtf16Pdf(["इकाई 1: भारतीय इतिहास", "सिंधु घाटी सभ्यता और मौर्य साम्राज्य"]);
  const rHi = await app.request("/api/exams/ex_man/syllabus", {
    method: "POST",
    headers: { "Content-Type": "application/pdf", "x-file-name": "hindi.pdf" },
    body: hindi,
  }, env);
  assert.equal(rHi.status, 200);
  assert.equal(geminiCalled, false);

  // Exact 15 MiB boundary accepted
  const exact15 = buildTextPdf(["Unit 1: Exact Fifteen MiB Boundary"], MAX_PDF_BYTES);
  const r15 = await app.request("/api/exams/ex_man/syllabus", {
    method: "POST",
    headers: { "Content-Type": "application/pdf", "x-file-name": "exact15.pdf" },
    body: exact15,
  }, env);
  assert.equal(r15.status, 200);
  const currentUrl = (await r15.json()).data.syllabusUrl;
  assert.equal(geminiCalled, false);

  // Stale expectedSyllabusUrl returns 409 STALE_ATTACHMENT
  const rStale = await app.request("/api/exams/ex_man", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ clearSyllabus: true, expectedSyllabusUrl: "/api/exams/ex_man/syllabus?k=tg%3A1%3AOLD" }),
  }, env);
  assert.equal(rStale.status, 409);
  assert.equal((await rStale.json()).code, "STALE_ATTACHMENT");

  // removeSyllabus: true with matching expectedSyllabusUrl clears cleanly
  const rClear = await app.request("/api/exams/ex_man", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ removeSyllabus: true, expectedSyllabusUrl: currentUrl }),
  }, env);
  assert.equal(rClear.status, 200);
  assert.equal(sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'ex_man'").get().syllabus_url, "");
});

test("R4: reassign, share-sub-exams, pdfText ingest, and MCP updates preserve URL/hash/size consistency", async () => {
  const { d1, sqlite } = isolatedD1();
  seedOwner(sqlite);

  const now = 1_800_000_000_000;
  const pdfBytes = readableFixturePdf("R4 Source Exam", 2026);
  const pdfSha = await sha256Hex(pdfBytes);
  const ref = "syllabi/r4_shared.pdf";
  const bucketMap = new Map([[ref, pdfBytes]]);
  const bucket = {
    get: async (k) => {
      const b = bucketMap.get(k);
      return b ? { arrayBuffer: async () => b.slice().buffer, httpMetadata: { contentType: "application/pdf" } } : null;
    },
    put: async (k, v) => { bucketMap.set(k, new Uint8Array(v)); },
    delete: async (k) => { bucketMap.delete(k); },
  };
  const r4Proof = await currentFixtureProof(pdfBytes, {
    heading: "R4 Source Exam",
    sourceUrl: "https://rpsc.rajasthan.gov.in/r4.pdf",
    year: 2026,
    manual: true,
  });

  await upsertOfficialDocument(d1, {
    sha256: pdfSha,
    storageRef: ref,
    fileName: "r4_shared.pdf",
    fileSizeBytes: pdfBytes.byteLength,
    boardName: "RPSC",
    examName: "R4 Source Exam",
    sourceUrl: "https://rpsc.rajasthan.gov.in/r4.pdf",
    captureMethod: "admin_upload",
    verificationStatus: "admin_uploaded",
    docType: "syllabus",
    verifyJson: r4Proof.verifyJson,
    verifierVersion: r4Proof.verifierVersion,
    approvedAt: now,
    revokedAt: null,
    nowMs: now,
  });

  const srcUrl = `/api/exams/ex_r4_src/syllabus?k=${encodeURIComponent(ref)}&v=${now}`;
  sqlite.prepare(
    `INSERT INTO exams (id, exam_name, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at, syllabus_hash, official_syllabus_url)
     VALUES ('ex_r4_src', 'R4 Source Exam', ?, 'r4_shared.pdf', ?, ?, ?, 'https://rpsc.rajasthan.gov.in/r4.pdf')`
  ).run(srcUrl, pdfBytes.byteLength, now, pdfSha);
  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('ex_r4_dst', 'R4 Dest Exam')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, parent_exam_id) VALUES ('ex_r4_sub1', 'R4 Source Exam', 'ex_r4_dst')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, parent_exam_id, syllabus_url) VALUES ('ex_r4_sub2', 'R4 Source Exam', 'ex_r4_dst', '/api/exams/ex_r4_sub2/syllabus?k=syllabi%2Fother.pdf&v=1')").run();

  const userRef = { user: { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true } };
  const app = makeApp(d1, userRef);
  const env = makeBaseEnv(d1, { EMOJI_BUCKET: bucket });

  // 1. Reassign rewrites proxy path to target ID & transfers hash/size/official URL/link
  const reRes = await app.request("/api/exams/ex_r4_src/syllabus/reassign", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      targetExamId: "ex_r4_dst",
      expectedSyllabusUrl: srcUrl,
      expectedSyllabusFileName: "r4_shared.pdf",
    }),
  }, env);
  const reBody = await reRes.clone().json();
  assert.equal(reRes.status, 200, JSON.stringify(reBody));
  const srcAfter = sqlite.prepare("SELECT syllabus_url, syllabus_hash, syllabus_size_bytes FROM exams WHERE id = 'ex_r4_src'").get();
  const dstAfter = sqlite.prepare("SELECT syllabus_url, syllabus_hash, syllabus_size_bytes, official_syllabus_url FROM exams WHERE id = 'ex_r4_dst'").get();
  assert.equal(srcAfter.syllabus_url, "");
  assert.equal(srcAfter.syllabus_hash, "");
  assert.equal(srcAfter.syllabus_size_bytes, 0);
  assert.match(dstAfter.syllabus_url, /^\/api\/exams\/ex_r4_dst\/syllabus\?k=/);
  assert.equal(dstAfter.syllabus_hash, pdfSha);
  assert.equal(dstAfter.syllabus_size_bytes, pdfBytes.byteLength);
  assert.equal(dstAfter.official_syllabus_url, "https://rpsc.rajasthan.gov.in/r4.pdf");
  assert.equal(sqlite.prepare("SELECT is_latest FROM official_document_links WHERE exam_id = 'ex_r4_dst'").get().is_latest, 1);

  // 2. share-sub-exams updates empty child & preserves independent child
  const shareRes = await app.request("/api/exams/ex_r4_dst/syllabus/share-sub-exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({}),
  }, env);
  const shareJson = await shareRes.json();
  assert.equal(shareRes.status, 200, JSON.stringify(shareJson));
  assert.equal(shareJson.data.sharedCount, 1);
  assert.equal(shareJson.data.skippedCount, 1);
  const sub1 = sqlite.prepare("SELECT syllabus_url, syllabus_hash, syllabus_size_bytes FROM exams WHERE id = 'ex_r4_sub1'").get();
  assert.match(sub1.syllabus_url, /^\/api\/exams\/ex_r4_sub1\/syllabus\?k=/);
  assert.equal(sub1.syllabus_hash, pdfSha);
  assert.equal(sub1.syllabus_size_bytes, pdfBytes.byteLength);
  assert.equal(sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'ex_r4_sub2'").get().syllabus_url, "/api/exams/ex_r4_sub2/syllabus?k=syllabi%2Fother.pdf&v=1");

  // 3. pdfText.ingestStoredSyllabusPdfLocally NEVER overwrites PDF byte SHA-256
  const dstRow = sqlite.prepare("SELECT * FROM exams WHERE id = 'ex_r4_dst'").get();
  const ingRes = await ingestStoredSyllabusPdfLocally(env, dstRow);
  assert.equal(ingRes.updated, true);
  assert.equal(ingRes.syllabusHash, pdfSha);
  assert.equal(sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = 'ex_r4_dst'").get().syllabus_hash, pdfSha);

  // 4. MCP updateExamSyllabusForMcp & syncOfficialSyllabusForMcp NEVER overwrite attached PDF byte SHA-256
  await updateExamSyllabusForMcp(d1, { examId: "ex_r4_dst", syllabus: "Updated text syllabus", syllabusOutline: "Updated outline" }, userRef.user);
  assert.equal(sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = 'ex_r4_dst'").get().syllabus_hash, pdfSha);
  await syncOfficialSyllabusForMcp(d1, {
    examId: "ex_r4_dst",
    officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/r4-page",
    applyUpdate: true,
  }, userRef.user, async () => new Response("Official syllabus body text for sync check 1234567890", { status: 200, headers: { "Content-Type": "text/plain" } }));
  assert.equal(sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = 'ex_r4_dst'").get().syllabus_hash, pdfSha);
  sqlite.close();
});

test("R6: protected syllabus routes bypass pre-populated edge cache, emit private, no-store, preserve 200/206/416, no Bearer required, and write zero receipts", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwner(sqlite);

  const pdfBytes = buildTextPdf(["Unit 1: Range Requests 200 206 416"]);
  const ref = "tg:950:RANGE_PDF";
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url, syllabus_file_name) VALUES ('ex_rng', 'Range Exam', ?, 'range.pdf')")
    .run(`/api/exams/ex_rng/syllabus?k=${encodeURIComponent(ref)}&v=1`);
  sqlite.prepare("INSERT INTO home_banners (id, image_url, storage_path, uploaded_at, media_type) VALUES ('ban_pub', '/api/banners/ban_pub/media?v=1', 'tg:951:PUB_BANNER', 1, 'image')").run();

  const edgeStore = new Map();
  let edgeMatchCalls = 0;
  let edgePutCalls = 0;
  const origCaches = globalThis.caches;
  globalThis.caches = {
    default: {
      async match(req) { edgeMatchCalls++; const hit = edgeStore.get(req.url); return hit ? hit.clone() : undefined; },
      async put(req, res) { edgePutCalls++; edgeStore.set(req.url, res.clone()); },
    },
  };
  t.after(() => { globalThis.caches = origCaches; });

  t.mock.method(globalThis, "fetch", async (url) => {
    const s = String(url);
    if (s.includes("file_id=RANGE_PDF")) return Response.json({ ok: true, result: { file_path: "docs/range.pdf" } });
    if (s.includes("docs/range.pdf")) return new Response(pdfBytes);
    if (s.includes("file_id=PUB_BANNER")) return Response.json({ ok: true, result: { file_path: "docs/pub.jpg" } });
    if (s.includes("docs/pub.jpg")) return new Response(new Uint8Array([0xff, 0xd8, 0xff, 0xe0]));
    return new Response("not found", { status: 404 });
  });

  // Unauthenticated student client (NO Bearer header, matching EvePdfHelper.java!)
  const app = makeApp(d1, { user: null });
  const env = makeBaseEnv(d1);

  // Poison edge cache
  edgeStore.set(
    `http://localhost/api/exams/ex_rng/syllabus?k=${encodeURIComponent(ref)}&v=1&__ref=${encodeURIComponent(ref)}`,
    new Response("POISONED", { status: 200, headers: { "Content-Type": "application/pdf" } })
  );

  // HTTP 200
  const r200 = await app.request(`http://localhost/api/exams/ex_rng/syllabus?k=${encodeURIComponent(ref)}&v=1`, {}, env);
  assert.equal(r200.status, 200);
  assert.equal(r200.headers.get("Cache-Control"), "private, no-store");
  assert.deepEqual(new Uint8Array(await r200.arrayBuffer()), pdfBytes);

  // HTTP 206
  const r206 = await app.request(`http://localhost/api/exams/ex_rng/syllabus?k=${encodeURIComponent(ref)}&v=1`, { headers: { Range: "bytes=0-7" } }, env);
  assert.equal(r206.status, 206);
  assert.equal(r206.headers.get("Cache-Control"), "private, no-store");
  assert.equal(r206.headers.get("Content-Range"), `bytes 0-7/${pdfBytes.byteLength}`);
  assert.deepEqual(new Uint8Array(await r206.arrayBuffer()), pdfBytes.subarray(0, 8));

  // HTTP 416
  const r416 = await app.request(`http://localhost/api/exams/ex_rng/syllabus?k=${encodeURIComponent(ref)}&v=1`, { headers: { Range: `bytes=${pdfBytes.byteLength + 10}-` } }, env);
  assert.equal(r416.status, 416);
  assert.equal(r416.headers.get("Cache-Control"), "private, no-store");

  // /syllabi also emits private, no-store
  const rList = await app.request("http://localhost/api/exams/ex_rng/syllabi", {}, env);
  assert.equal(rList.status, 200);
  assert.equal(rList.headers.get("Cache-Control"), "private, no-store");

  assert.equal(edgeMatchCalls, 0);
  assert.equal(edgePutCalls, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM vault_operation_receipts").get().n, 0, "Zero receipt writes on student GETs");

  // Public banner remains publicly cached
  const rb = await app.request("http://localhost/api/banners/ban_pub/media?v=1", {}, env);
  assert.equal(rb.status, 200);
  assert.equal(rb.headers.get("Cache-Control"), "public, max-age=86400");
  assert.equal(edgePutCalls, 1);
});

test("Regression: external HTTPS syllabus_url never poisons ref usage, cleanupMedia preserves leading-slash/non-syllabus deletes and protects direct tg: syllabus refs, and replace retires legacy refs", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());

  const shaOld = "1".repeat(64);
  const shaNew = "2".repeat(64);
  const legacyFileId = "LEGACY_SYL_FILE_99";
  const fullOldRef = `tg:910:${legacyFileId}`;
  const fullNewRef = "tg:920:NEW_SYL_FILE_99";
  const nonSylBannerTgRef = "tg:930:BANNER_MEDIA_99";
  const now = Date.now();

  // Unrelated exam carries a legitimate external official HTTPS syllabus_url (no ?k= param).
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url) VALUES ('ex_ext', 'External URL Exam', 'https://upsc.gov.in/docs/notice-2026.pdf')").run();
  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url, syllabus_hash, syllabus_uploaded_at) VALUES ('ex_leg', 'Legacy Ref Exam', ?, ?, ?)").run(
    `/api/exams/ex_leg/syllabus?k=${encodeURIComponent(`tg:${legacyFileId}`)}&v=1`,
    shaOld,
    100
  );
  sqlite.prepare("INSERT INTO official_documents (id, sha256, storage_ref, vault_message_id, vault_file_id, file_name, file_size_bytes, verification_status, capture_method, created_at, updated_at) VALUES ('odoc_old', ?, ?, '910', ?, 'old.pdf', 100, 'admin_uploaded', 'admin_upload', ?, ?)").run(
    shaOld, fullOldRef, legacyFileId, now, now
  );
  sqlite.prepare("INSERT INTO official_documents (id, sha256, storage_ref, vault_message_id, vault_file_id, file_name, file_size_bytes, verification_status, capture_method, created_at, updated_at) VALUES ('odoc_new', ?, ?, '920', 'NEW_SYL_FILE_99', 'new.pdf', 200, 'admin_uploaded', 'admin_upload', ?, ?)").run(
    shaNew, fullNewRef, now, now
  );
  sqlite.prepare(
    `INSERT INTO official_document_links (
       id, document_id, exam_id, exam_key, board_key, post_key, department_key, subject_key, paper_key, level_key,
       stage_key, paper_role, cycle_year_key, is_latest, created_at, updated_at
     ) VALUES ('lnk_old', 'odoc_old', 'ex_leg', 'legacy ref exam', '', '', '', '', '', '', '', 'common', 0, 1, ?, ?)`
  ).run(now, now);

  // 1. External HTTPS URL must NOT trigger AMBIGUOUS_STORAGE_REF / lookup_error.
  assert.equal(parseCanonicalStorageRef("https://upsc.gov.in/docs/notice-2026.pdf").kind, "external");
  assert.equal(parseCanonicalStorageRef("/banners/home-123.png").kind, "r2");
  assert.equal(parseCanonicalStorageRef("/api/exams/ex_1/syllabus").kind, "malformed");

  const usageUnused = await inspectSyllabusRefUsage(d1, "tg:999:COMPLETELY_UNUSED");
  assert.equal(usageUnused.status, "unused");

  const usageExternalTarget = await inspectSyllabusRefUsage(d1, "https://upsc.gov.in/docs/notice-2026.pdf");
  assert.equal(usageExternalTarget.status, "malformed");

  const shaUnused = "3".repeat(64);
  sqlite.prepare("INSERT INTO official_documents (id, sha256, storage_ref, file_name, file_size_bytes, verification_status, capture_method, created_at, updated_at) VALUES ('odoc_unused', ?, 'tg:998:UNUSED_DOC', 'unused.pdf', 50, 'admin_uploaded', 'admin_upload', ?, ?)").run(
    shaUnused, now, now
  );
  const delRes = await deleteCachedVaultSyllabusByHash(d1, shaUnused);
  assert.equal(delRes.status, "RETAINED");

  // 2. cleanupMedia: leading-slash R2 banner deletes, non-syllabus tg: deletes, direct syllabus tg: is RETAINED.
  const deletedR2Keys = [];
  const deletedTgMsgIds = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (String(url).includes("/deleteMessage")) {
      const body = JSON.parse(String(init?.body || "{}"));
      deletedTgMsgIds.push(body.message_id);
      return Response.json({ ok: true, result: true });
    }
    return new Response("not found", { status: 404 });
  });
  const envWithR2 = {
    ...makeBaseEnv(d1),
    EMOJI_BUCKET: {
      async delete(keys) {
        deletedR2Keys.push(...(Array.isArray(keys) ? keys : [keys]));
      },
    },
  };
  assert.equal(await cleanupMedia(envWithR2, "/banners/home-123.png", "req-r2"), true);
  assert.deepEqual(deletedR2Keys, ["banners/home-123.png"]);

  assert.equal(await cleanupMedia(makeBaseEnv(d1), fullOldRef, "req-syl-tg"), true);
  assert.deepEqual(deletedTgMsgIds, [], "Direct tg: syllabus ref MUST NOT call deleteMessage");

  assert.equal(await cleanupMedia(makeBaseEnv(d1), nonSylBannerTgRef, "req-ban-tg"), true);
  assert.deepEqual(deletedTgMsgIds, [930], "Non-syllabus tg: media ref should still be deleted");

  // 3. Replacing a legacy file-only tg:<fileId> URL must supersede its tg:<msgId>:<fileId> link.
  sqlite.prepare("INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp, actor_uid, target_type, target_id, metadata, source) VALUES ('aud_leg', 'SYLLABUS_UPDATED', 'test', 'o@e.t', ?, 'u1', 'exam', 'ex_leg', '{}', 'server')").run(now);
  const newDoc = {
    id: "odoc_new", sha256: shaNew, storageRef: fullNewRef, fileName: "new.pdf", fileSizeBytes: 200,
    boardName: "", department: "", subject: "", paper: "", officialYear: null, editionLabel: "",
    sourceUrl: "", syllabusPageRange: "", verifyJson: "", verificationStatus: "admin_uploaded",
    captureMethod: "admin_upload", approvedAt: now, revokedAt: null, isLatest: true,
    supersededAt: null, supersededByDocId: "", createdAt: now, updatedAt: now,
  };
  const replaceStmts = await buildReplaceExamAttachmentStatements(
    d1, "ex_leg", "aud_leg", now + 10,
    `/api/exams/ex_leg/syllabus?k=${encodeURIComponent(`tg:${legacyFileId}`)}&v=1`,
    newDoc,
    { examId: "ex_leg", examName: "Legacy Ref Exam", fileName: "new.pdf", forceAdminUploaded: true }
  );
  await d1.batch(replaceStmts);
  const oldLinkAfter = sqlite.prepare("SELECT is_latest, superseded_by_doc_id FROM official_document_links WHERE id = 'lnk_old'").get();
  assert.equal(oldLinkAfter.is_latest, 0, "Legacy file-only ref replacement must retire the canonical message-bound link");
  assert.equal(oldLinkAfter.superseded_by_doc_id, "odoc_new");
});

test("Regression: share-sub-exams overwriteExisting retains displaced child ref and uses per-child receipt keys", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  seedOwner(sqlite);
  const now = Date.now();
  const parentBytes = readableFixturePdf("Parent Share Exam", 2026);
  const shaParent = await sha256Hex(parentBytes);
  const shaChild = "b".repeat(64);
  const parentRef = "tg:950:PARENT_SHARED_PDF";
  const childOldRef = "tg:951:CHILD_OLD_PDF";
  const parentProof = await currentFixtureProof(parentBytes, {
    heading: "Parent Share Exam",
    sourceUrl: "https://rpsc.rajasthan.gov.in/parent.pdf",
    year: 2026,
    manual: true,
  });

  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at, syllabus_hash) VALUES ('ex_p', 'Parent Share Exam', ?, 'parent.pdf', ?, ?, ?)").run(
    `/api/exams/ex_p/syllabus?k=${encodeURIComponent(parentRef)}&v=${now}`, parentBytes.byteLength, now, shaParent
  );
  sqlite.prepare("INSERT INTO exams (id, exam_name, parent_exam_id, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at, syllabus_hash) VALUES ('ex_c', 'Child Share Exam', 'ex_p', ?, 'child_old.pdf', 150, ?, ?)").run(
    `/api/exams/ex_c/syllabus?k=${encodeURIComponent(childOldRef)}&v=${now - 100}`, now - 100, shaChild
  );
  sqlite.prepare("INSERT INTO official_documents (id, sha256, storage_ref, vault_message_id, vault_file_id, file_name, file_size_bytes, board_name, exam_name, source_url, verification_status, capture_method, doc_type, verify_json, verifier_version, approved_at, created_at, updated_at) VALUES ('odoc_p', ?, ?, '950', 'PARENT_SHARED_PDF', 'parent.pdf', ?, 'RPSC', 'Parent Share Exam', 'https://rpsc.rajasthan.gov.in/parent.pdf', 'admin_uploaded', 'admin_upload', 'syllabus', ?, ?, ?, ?, ?)").run(
    shaParent, parentRef, parentBytes.byteLength, parentProof.verifyJson, parentProof.verifierVersion, now, now, now
  );
  sqlite.prepare("INSERT INTO official_documents (id, sha256, storage_ref, vault_message_id, vault_file_id, file_name, file_size_bytes, verification_status, capture_method, approved_at, created_at, updated_at) VALUES ('odoc_c', ?, ?, '951', 'CHILD_OLD_PDF', 'child_old.pdf', 150, 'admin_uploaded', 'admin_upload', ?, ?, ?)").run(
    shaChild, childOldRef, now - 100, now - 100, now - 100
  );
  sqlite.prepare(
    `INSERT INTO official_document_links (
       id, document_id, exam_id, exam_key, board_key, post_key, department_key, subject_key, paper_key, level_key,
       stage_key, paper_role, cycle_year_key, is_latest, created_at, updated_at
     ) VALUES ('lnk_c', 'odoc_c', 'ex_c', 'child share exam', '', '', '', '', '', '', '', 'common', 0, 1, ?, ?)`
  ).run(now - 100, now - 100);

  const deletedMessages = [];
  t.mock.method(globalThis, "fetch", async (url) => {
    if (String(url).includes("/deleteMessage")) {
      deletedMessages.push(String(url));
      return Response.json({ ok: true, result: true });
    }
    return new Response("not found", { status: 404 });
  });

  const admin = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, permissions: ["manage_syllabus", "manage_exams"] };
  const app = makeApp(d1, { user: admin });
  const env = makeBaseEnv(d1);

  const res = await app.request(
    "http://localhost/api/exams/ex_p/syllabus/share-sub-exams",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ overwriteExisting: true }),
    },
    env
  );
  assert.equal(res.status, 200);
  assert.equal(deletedMessages.length, 0, "Overwriting child syllabus MUST NOT call deleteMessage");

  const receipts = sqlite.prepare("SELECT operation, status, exam_id, idempotency_key FROM vault_operation_receipts WHERE exam_id = 'ex_c' ORDER BY created_at ASC").all();
  assert.ok(receipts.some((r) => r.operation === "DETACH" && (r.status === "RETAINED" || r.status === "SKIPPED_SHARED")), "Expected DETACH retention receipt for displaced child ref");
  assert.ok(receipts.some((r) => r.operation === "REPLACE" && r.status === "COMMITTED"), "Expected REPLACE COMMITTED receipt for overwritten child");
});

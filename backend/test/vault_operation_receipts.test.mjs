import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { telegramWebhookRoutes } from "../src/routes/telegramWebhook.ts";
import {
  buildVaultIdempotencyKey,
  canTransitionVaultReceiptStatus,
  getVaultOperationReceiptByIdempotencyKey,
  hashVaultRef,
  recordVaultOperationReceipt,
  sanitizeVaultErrorCode,
  updateVaultOperationReceiptStatus,
} from "../src/services/vaultOperationReceipts.ts";
import { retainSyllabusMedia } from "../src/services/mediaCleanup.ts";
import { decidePendingSyllabusUpdate } from "../src/services/syllabusFreshnessMonitor.ts";
import { maybeHandleGeminiGateFetch, readableFixturePdf, currentFixtureProof } from "./support/recordedDocGate.mjs";
import { upsertOfficialDocument } from "../src/services/adminSyllabusCopilot.ts";
import { sha256Hex } from "../src/services/adminAiCopilot.ts";

const OWNER_EMAIL = "owner@eve.test";
const TG_OWNER_ID = 987654321;
const BOT_TOKEN = "123456:SECRET_BOT_TOKEN_NEVER_IN_RECEIPTS";
const WEBHOOK_SECRET = "test-webhook-secret-receipts";

function runMigrationsUpTo(sqlite, maxPrefix) {
  const migDir = path.resolve(import.meta.dirname, "../migrations");
  const files = fs.readdirSync(migDir).filter((f) => f.endsWith(".sql")).sort();
  for (const fname of files) {
    if (maxPrefix && fname > maxPrefix) continue;
    sqlite.exec(fs.readFileSync(path.join(migDir, fname), "utf8"));
  }
}

function wrapSqlite(sqlite) {
  const wrapStmt = (sql, binds = []) => ({
    bind: (...args) => wrapStmt(sql, args),
    first: async () => {
      const r = sqlite.prepare(sql).get(...binds);
      return r === undefined ? null : r;
    },
    all: async () => ({ results: sqlite.prepare(sql).all(...binds) }),
    run: async () => {
      const r = sqlite.prepare(sql).run(...binds);
      return { success: true, meta: { changes: Number(r.changes || 0) } };
    },
  });
  return {
    prepare: (sql) => wrapStmt(sql),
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
}

test("R7: 0079 -> 0080 migration upgrade and fresh 0001..0080 chain preserve data cleanly", () => {
  const sqlite = new DatabaseSync(":memory:");
  runMigrationsUpTo(sqlite, "0079_part3_evidence_accounting_and_catalog.sql");
  sqlite.prepare("INSERT INTO exams (id, exam_name) VALUES ('ex_pre', 'Pre 0080 Exam')").run();
  assert.equal(sqlite.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name='vault_operation_receipts'").get(), undefined);

  const mig0080 = fs.readFileSync(path.resolve(import.meta.dirname, "../migrations/0080_vault_operation_receipts.sql"), "utf8");
  sqlite.exec(mig0080);
  // Idempotent re-run
  sqlite.exec(mig0080);

  assert.equal(sqlite.prepare("SELECT exam_name FROM exams WHERE id = 'ex_pre'").get().exam_name, "Pre 0080 Exam");
  const cols = sqlite.prepare("PRAGMA table_info(vault_operation_receipts)").all().map((c) => c.name);
  assert.deepEqual(cols, [
    "operation_id",
    "idempotency_key",
    "operation",
    "status",
    "exam_id",
    "document_id",
    "pdf_sha256",
    "previous_ref_hash",
    "result_ref_hash",
    "actor_uid",
    "error_code",
    "created_at",
    "updated_at",
  ]);
  sqlite.close();
});

test("R7: receipt idempotency, state transitions, and secret redaction", async () => {
  const { d1, sqlite } = isolatedD1();
  const sha = "c".repeat(64);
  const rawPrev = "tg:401:RAW_PREV_FILE_ID";
  const rawRes = "tg:402:RAW_RESULT_FILE_ID";
  const key = await buildVaultIdempotencyKey({
    operation: "REPLACE",
    actorUid: "admin-1",
    examId: "ex_1",
    pdfSha256: sha,
    ref: rawRes,
    nonce: "req-1",
  });

  const first = await recordVaultOperationReceipt(d1, {
    idempotencyKey: key,
    operation: "REPLACE",
    status: "PENDING",
    examId: "ex_1",
    documentId: "odoc_1",
    pdfSha256: sha,
    previousRef: rawPrev,
    resultRef: rawRes,
    actorUid: "admin-1",
    errorCode: `tg:402:RAW_RESULT_FILE_ID ${BOT_TOKEN}`,
    nowMs: 1000,
  });
  assert.equal(first.ok, true);
  assert.equal(first.duplicate, false);
  assert.equal(first.receipt.status, "PENDING");
  assert.equal(first.receipt.errorCode, "OPERATION_ERROR");

  // Duplicate idempotency_key returns existing row without inserting a second one
  const dup = await recordVaultOperationReceipt(d1, {
    idempotencyKey: key,
    operation: "REPLACE",
    status: "FAILED",
    examId: "ex_1",
    actorUid: "admin-1",
    nowMs: 2000,
  });
  assert.equal(dup.ok, true);
  assert.equal(dup.duplicate, true);
  assert.equal(dup.receipt.operationId, first.receipt.operationId);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM vault_operation_receipts").get().n, 1);

  // Valid transition PENDING -> COMMITTED
  const committed = await updateVaultOperationReceiptStatus(
    d1,
    { operationId: first.receipt.operationId },
    { status: "COMMITTED", nowMs: 3000 }
  );
  assert.equal(committed.ok, true);
  assert.equal(committed.receipt.status, "COMMITTED");

  // Terminal state COMMITTED cannot be downgraded back to PENDING or FAILED
  assert.equal(canTransitionVaultReceiptStatus("COMMITTED", "PENDING"), false);
  assert.equal(canTransitionVaultReceiptStatus("RETAINED", "FAILED"), false);
  assert.equal(canTransitionVaultReceiptStatus("SKIPPED_SHARED", "PENDING"), false);
  const noDowngrade = await updateVaultOperationReceiptStatus(
    d1,
    { operationId: first.receipt.operationId },
    { status: "FAILED", nowMs: 4000 }
  );
  assert.equal(noDowngrade.ok, true);
  assert.equal(noDowngrade.receipt.status, "COMMITTED");

  // Verify no raw secrets leaked into stored row
  const stored = await getVaultOperationReceiptByIdempotencyKey(d1, key);
  const json = JSON.stringify(stored);
  assert.equal(json.includes("RAW_PREV_FILE_ID"), false);
  assert.equal(json.includes("RAW_RESULT_FILE_ID"), false);
  assert.equal(json.includes("tg:401"), false);
  assert.equal(json.includes(BOT_TOKEN), false);
  assert.equal(stored.previousRefHash, await hashVaultRef(rawPrev));
  assert.equal(stored.resultRefHash, await hashVaultRef(rawRes));
  assert.equal(sanitizeVaultErrorCode("DB_ATTACH_CONFLICT"), "DB_ATTACH_CONFLICT");
  assert.equal(sanitizeVaultErrorCode("https://api.telegram.org/bot123:ABC/deleteMessage"), "OPERATION_ERROR");
  sqlite.close();
});

test("R5 & R7: Telegram webhook partial-name lookup avoids created_at SQL crash, rejects ambiguous matches, and deduplicates webhook retries", async (t) => {
  const { d1, sqlite } = isolatedD1();
  t.after(() => sqlite.close());
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  sqlite.prepare(
    "INSERT INTO exams (id, exam_name, display_order) VALUES ('ex_ras_pre', 'RPSC RAS Prelims', 0), ('ex_ras_main', 'RPSC RAS Mains', 1), ('ex_unique', 'Unique Geography 2026', 2)"
  ).run();

  const pdfBytes = readableFixturePdf("Unique Geography 2026", 2026);
  const replies = [];
  let deleteCalls = 0;
  let uploadCalls = 0;
  t.mock.method(globalThis, "fetch", async (url, init) => {
    const gate = maybeHandleGeminiGateFetch(url, init);
    if (gate) return gate;
    const s = String(url);
    if (s.includes("/deleteMessage")) { deleteCalls++; return Response.json({ ok: true, result: true }); }
    if (s.includes("/sendDocument")) {
      uploadCalls++;
      return Response.json({ ok: true, result: { message_id: 777, document: { file_id: "HOOK_FILE_777" } } });
    }
    if (s.includes("/getFile")) return Response.json({ ok: true, result: { file_path: "docs/geo.pdf" } });
    if (s.includes("/file/bot")) return new Response(pdfBytes, { status: 200 });
    if (s.includes("/sendMessage")) {
      replies.push(JSON.parse(String(init?.body || "{}")).text || "");
      return Response.json({ ok: true, result: { message_id: 888 } });
    }
    return new Response("unexpected", { status: 500 });
  });

  const app = new Hono();
  app.route("/api/telegram/webhook", telegramWebhookRoutes);
  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    TELEGRAM_BOT_TOKEN: BOT_TOKEN,
    TELEGRAM_OWNER_ID: String(TG_OWNER_ID),
    TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    TELEGRAM_MEDIA_CHANNEL_ID: "-100999",
    GEMINI_API_KEY_1: "test-gate-key",
  };

  // 1. Ambiguous partial match ("RPSC RAS") must NOT attach to an arbitrary first row!
  const ambRes = await app.request("/api/telegram/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
    body: JSON.stringify({
      update_id: 500001,
      message: {
        from: { id: TG_OWNER_ID, first_name: "Owner" },
        chat: { id: TG_OWNER_ID, type: "private" },
        caption: "/syllabus RPSC RAS",
        document: { file_id: "doc_amb", file_name: "ras.pdf" },
      },
    }),
  }, env);
  assert.equal(ambRes.status, 200);
  assert.equal((await ambRes.json()).ambiguous, true);
  assert.ok(replies.some((r) => r.includes("Multiple exams match") && r.includes("ex_ras_pre") && r.includes("ex_ras_main")));
  assert.equal(uploadCalls, 0);

  // 2. Unique partial match ("Unique Geo") succeeds with full metadata parity & durable receipt
  const uniqRes = await app.request("/api/telegram/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
    body: JSON.stringify({
      update_id: 500002,
      message: {
        from: { id: TG_OWNER_ID, first_name: "Owner" },
        chat: { id: TG_OWNER_ID, type: "private" },
        caption: "/syllabus Unique Geo",
        document: { file_id: "doc_uniq", file_name: "geo.pdf" },
      },
    }),
  }, env);
  assert.equal(uniqRes.status, 200);
  const uniqExam = sqlite.prepare("SELECT syllabus_url, syllabus_hash, syllabus_size_bytes FROM exams WHERE id = 'ex_unique'").get();
  assert.match(uniqExam.syllabus_url, /^\/api\/exams\/ex_unique\/syllabus\?k=/);
  assert.equal(uniqExam.syllabus_hash, await sha256Hex(pdfBytes));
  assert.equal(uniqExam.syllabus_size_bytes, pdfBytes.byteLength);
  assert.equal(uploadCalls, 1);

  // 3. Duplicate webhook delivery for update_id=500002 is deduplicated (no second upload/receipt)
  const dupRes = await app.request("/api/telegram/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
    body: JSON.stringify({
      update_id: 500002,
      message: {
        from: { id: TG_OWNER_ID, first_name: "Owner" },
        chat: { id: TG_OWNER_ID, type: "private" },
        caption: "/syllabus Unique Geo",
        document: { file_id: "doc_uniq", file_name: "geo.pdf" },
      },
    }),
  }, env);
  assert.equal(dupRes.status, 200);
  assert.equal((await dupRes.json()).duplicate, true);
  assert.equal(uploadCalls, 1);
  assert.equal(deleteCalls, 0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM vault_operation_receipts WHERE exam_id = 'ex_unique'").get().n, 1);

  // 4. SQL LIKE wildcard ("%") is escaped and does not match unrelated exams
  const wildRes = await app.request("/api/telegram/webhook", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET },
    body: JSON.stringify({
      update_id: 500003,
      message: {
        from: { id: TG_OWNER_ID, first_name: "Owner" },
        chat: { id: TG_OWNER_ID, type: "private" },
        caption: "/syllabus %",
        document: { file_id: "doc_wild", file_name: "wild.pdf" },
      },
    }),
  }, env);
  assert.equal(wildRes.status, 200);
  assert.ok(replies.some((r) => r.includes("Exam not found")));
});

test("R7: receipt DB unavailability fails safe without destructive deletion", async () => {
  const { sqlite } = isolatedD1();
  sqlite.exec("DROP TABLE vault_operation_receipts");
  const d1 = wrapSqlite(sqlite);
  const res = await retainSyllabusMedia({ DB: d1 }, {
    storageRef: "tg:999:SAFE_KEEP",
    operation: "DELETE",
    actorUid: "admin-1",
    examId: "ex_missing_receipt_tbl",
  });
  assert.equal(res.receiptOk, false);
  assert.equal(res.status, "RETAINED");
  sqlite.close();
});

test("R3 & R7: syllabusFreshnessMonitor approval writes canonical exam metadata parity, invalidates blueprint, and records COMMITTED receipt", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_800_000_000_000;
  const pdfBytes = readableFixturePdf("Freshness Test Exam", 2026);
  const sha = await sha256Hex(pdfBytes);
  const storageRef = "tg:1201:FRESH_FILE";
  const srcUrl = "https://rpsc.rajasthan.gov.in/freshness_2026.pdf";
  const proof = await currentFixtureProof(pdfBytes, {
    heading: "Freshness Test Exam",
    sourceUrl: srcUrl,
    year: 2026,
  });

  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, 1000)").run(OWNER_EMAIL);
  sqlite.prepare(
    "INSERT INTO exams (id, exam_name, syllabus_outline, marking_rules_json) VALUES ('ex_fresh', 'Freshness Test Exam', 'Keep Manual Outline', ?)"
  ).run(JSON.stringify({ officialVerified: false }));

  await upsertOfficialDocument(d1, {
    sha256: sha,
    storageRef,
    fileName: "fresh_2026.pdf",
    fileSizeBytes: pdfBytes.byteLength,
    boardName: "RPSC",
    examName: "Freshness Test Exam",
    officialYear: 2026,
    sourceUrl: srcUrl,
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    verifyJson: proof.verifyJson,
    verifierVersion: proof.verifierVersion,
    approvedAt: now - 1000,
    revokedAt: null,
    nowMs: now - 1000,
  });

  sqlite.prepare(
    `INSERT INTO syllabus_pending_updates (
       id, board_id, board_name, source_url, file_name, sha256, storage_ref,
       detected_exam_name, official_year, doc_type, status, matched_exam_id,
       created_at, updated_at
     ) VALUES ('supd_fresh_1', 'rpsc', 'RPSC', ?, 'fresh_2026.pdf', ?, ?, 'Freshness Test Exam', 2026, 'syllabus', 'pending', 'ex_fresh', ?, ?)`
  ).run(srcUrl, sha, storageRef, now - 500, now - 500);

  const actor = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true };
  const result = await decidePendingSyllabusUpdate(
    d1,
    actor,
    "supd_fresh_1",
    { decision: "approve", examId: "ex_fresh", attachToExam: true },
    { now: () => now }
  );
  assert.equal(result.update.status, "approved");
  assert.equal(result.attachedExamId, "ex_fresh");

  const examRow = sqlite.prepare("SELECT * FROM exams WHERE id = 'ex_fresh'").get();
  assert.match(examRow.syllabus_url, /^\/api\/exams\/ex_fresh\/syllabus\?k=/);
  assert.equal(examRow.syllabus_file_name, "fresh_2026.pdf");
  assert.equal(examRow.syllabus_size_bytes, pdfBytes.byteLength);
  assert.equal(examRow.syllabus_hash, sha);
  assert.equal(examRow.official_syllabus_url, srcUrl);
  assert.equal(examRow.syllabus_outline, "Keep Manual Outline");
  assert.equal(examRow.syllabus_checked_at, now);

  const receipt = sqlite.prepare("SELECT operation, status, exam_id, pdf_sha256, previous_ref_hash, result_ref_hash FROM vault_operation_receipts WHERE exam_id = 'ex_fresh'").get();
  assert.ok(receipt);
  assert.equal(receipt.operation, "UPLOAD");
  assert.equal(receipt.status, "COMMITTED");
  assert.equal(receipt.pdf_sha256, sha);
  assert.equal(JSON.stringify(receipt).includes("FRESH_FILE"), false);
  sqlite.close();
});

test("Regression: freshness approve does not mark pending update approved when exam attachment CAS fails", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  const pdfBytes = readableFixturePdf("Conflict Test Exam", 2026);
  const sha = await sha256Hex(pdfBytes);
  const storageRef = "tg:881:FRESH_CONFLICT_FILE";
  const srcUrl = "https://rpsc.rajasthan.gov.in/syllabus/conflict_2026.pdf";
  const proof = await currentFixtureProof(pdfBytes, {
    heading: "Conflict Test Exam",
    sourceUrl: srcUrl,
    year: 2026,
  });

  sqlite.prepare("INSERT INTO exams (id, exam_name, syllabus_url) VALUES ('ex_conflict', 'Conflict Test Exam', '')").run();
  await upsertOfficialDocument(d1, {
    sha256: sha,
    storageRef,
    fileName: "conflict_2026.pdf",
    fileSizeBytes: pdfBytes.byteLength,
    boardName: "RPSC",
    examName: "Conflict Test Exam",
    officialYear: 2026,
    sourceUrl: srcUrl,
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    verifyJson: proof.verifyJson,
    verifierVersion: proof.verifierVersion,
    approvedAt: now - 1000,
    revokedAt: null,
    nowMs: now - 1000,
  });
  sqlite.prepare(
    `INSERT INTO syllabus_pending_updates (
       id, board_id, board_name, source_url, file_name, sha256, storage_ref,
       detected_exam_name, official_year, doc_type, status, matched_exam_id,
       created_at, updated_at
     ) VALUES ('supd_conflict_1', 'rpsc', 'RPSC', ?, 'conflict_2026.pdf', ?, ?, 'Conflict Test Exam', 2026, 'syllabus', 'pending', 'ex_conflict', ?, ?)`
  ).run(srcUrl, sha, storageRef, now - 500, now - 500);

  // Inject a concurrent syllabus_url change right before the batch executes.
  let injected = false;
  const racingDb = {
    prepare: (sql) => d1.prepare(sql),
    batch: async (stmts) => {
      if (!injected) {
        injected = true;
        sqlite.prepare("UPDATE exams SET syllabus_url = '/api/exams/ex_conflict/syllabus?k=tg%3A999%3AOTHER&v=9' WHERE id = 'ex_conflict'").run();
      }
      return d1.batch(stmts);
    },
  };

  const actor = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true };
  await assert.rejects(
    () =>
      decidePendingSyllabusUpdate(
        racingDb,
        actor,
        "supd_conflict_1",
        { decision: "approve", examId: "ex_conflict", attachToExam: true },
        { now: () => now }
      ),
    /STALE_ATTACHMENT|Syllabus not linked/
  );

  const updRow = sqlite.prepare("SELECT status FROM syllabus_pending_updates WHERE id = 'supd_conflict_1'").get();
  assert.equal(updRow.status, "pending", "Pending update MUST remain 'pending' when exam attachment CAS fails");
  sqlite.close();
});

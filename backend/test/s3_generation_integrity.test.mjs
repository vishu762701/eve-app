import {currentFixtureProof,readableFixturePdf} from "./support/recordedDocGate.mjs";
import {createHash} from "node:crypto";
const fixturePdfRegistry=new Map();
import test from "node:test";
import assert from "node:assert/strict";
import zlib from "node:zlib";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { getOrBuildExamGenerationBlueprint } from "../src/services/examGenerationBlueprint.ts";
import {
  computePromptFingerprint,
  getExamGenerationContextForMcp,
  publishTestForMcp,
  uploadGeneratedTestForMcp,
  verifyTestGenerationEvidenceForPublish,
} from "../src/mcp/eveMcpService.ts";
import { generatedTestRoutes } from "../src/routes/generatedTests.ts";
import { sha256Hex } from "../src/services/adminAiCopilot.ts";

function buildValidPdf(pages) {const bytes=buildValidPdfRaw(pages.map((p,i)=>i===0?"RPSC School Lecturer Examination 2026 Syllabus\n"+p:p));fixturePdfRegistry.set(createHash("sha256").update(bytes).digest("hex"),bytes);return bytes;}

function buildValidPdfRaw(pages) {
  const objects = new Map();
  const kids = [];
  let nextNum = 3;
  for (const text of pages) {
    const escaped = String(text).replace(/\\/g, "\\\\").replace(/\(/g, "\\(").replace(/\)/g, "\\)");
    const compressed = zlib.deflateSync(Buffer.from(`BT /F1 12 Tf 72 720 Td (${escaped}) Tj ET`, "latin1"));
    const cNum = nextNum++;
    const pNum = nextNum++;
    objects.set(cNum, { dict: `<< /Length ${compressed.length} /Filter /FlateDecode >>`, stream: compressed });
    objects.set(pNum, `<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents ${cNum} 0 R >>`);
    kids.push(`${pNum} 0 R`);
  }
  objects.set(1, "<< /Type /Catalog /Pages 2 0 R >>");
  objects.set(2, `<< /Type /Pages /Kids [${kids.join(" ")}] /Count ${kids.length} >>`);
  const parts = [Buffer.from("%PDF-1.4\n", "latin1")];
  const offsets = new Map();
  let cursor = parts[0].length;
  for (const num of Array.from(objects.keys()).sort((a, b) => a - b)) {
    offsets.set(num, cursor);
    const val = objects.get(num);
    if (val && typeof val === "object" && val.stream) {
      const h = Buffer.from(`${num} 0 obj\n${val.dict}\nstream\n`, "latin1");
      const f = Buffer.from("\nendstream\nendobj\n", "latin1");
      parts.push(h, val.stream, f);
      cursor += h.length + val.stream.length + f.length;
    } else {
      const b = Buffer.from(`${num} 0 obj\n${val}\nendobj\n`, "latin1");
      parts.push(b);
      cursor += b.length;
    }
  }
  const maxObj = Math.max(...objects.keys());
  const xrefOff = cursor;
  const xref = [`xref\n0 ${maxObj + 1}\n0000000000 65535 f \n`];
  for (let i = 1; i <= maxObj; i++) {
    xref.push(`${String(offsets.get(i) || 0).padStart(10, "0")} ${offsets.has(i) ? "00000 n " : "00000 f "}\n`);
  }
  parts.push(Buffer.from(xref.join("") + `trailer\n<< /Size ${maxObj + 1} /Root 1 0 R >>\nstartxref\n${xrefOff}\n%%EOF\n`, "latin1"));
  return new Uint8Array(Buffer.concat(parts));
}

function makeQuestions(count, topic = "Ancient Indian History") {
  return Array.from({ length: count }, (_, i) => ({
    questionText: `Question ${i + 1}: Which verified concept from ${topic} applies in case ${i + 10}?`,
    questionTextHi: `प्रश्न ${i + 1}: ${topic} की कौन सी अवधारणा स्थिति ${i + 10} में लागू होती है?`,
    optionA: `Correct Option ${i + 1}`,
    optionB: `Distractor Beta ${i + 1}`,
    optionC: `Distractor Gamma ${i + 1}`,
    optionD: `Distractor Delta ${i + 1}`,
    optionAHi: `सही विकल्प ${i + 1}`,
    optionBHi: `गलत विकल्प बीटा ${i + 1}`,
    optionCHi: `गलत विकल्प गामा ${i + 1}`,
    optionDHi: `गलत विकल्प डेल्टा ${i + 1}`,
    correctAnswer: "A",
    explanation: `Grounded explanation for ${topic} item ${i + 1}.`,
    explanationHi: `${topic} प्रश्न ${i + 1} की व्याख्या।`,
    topic,
    difficulty: "medium",
  }));
}

function wrapDbWithBarrier(d1, onBeforeBatch) {
  let fired = false;
  return new Proxy(d1, {
    get(target, prop) {
      if (prop === "batch") {
        return async (stmts) => {
          if (!fired) {
            fired = true;
            await onBeforeBatch();
          }
          return target.batch(stmts);
        };
      }
      const val = target[prop];
      return typeof val === "function" ? val.bind(target) : val;
    },
  });
}

async function seedVerifiedPaper(sqlite, opts) {
  const now = Date.now();
  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, negative_marking_text, negative_marking_value, ai_language, ai_difficulty, publish_mode, test_number, syllabus, syllabus_outline, ai_prompt)
       VALUES (?, ?, 'Teaching', ?, 60, '1/3', 0.3333, 'bilingual', 'medium', ?, 'Test 1', ?, ?, ?)`
    )
    .run(
      opts.examId,
      opts.examName,
      opts.questionCount || 2,
      opts.publishMode || "draft",
      opts.flatSyllabus || "STALE_FLAT_SYLLABUS_SENTINEL",
      opts.flatOutline || "STALE_OUTLINE_OTHER_PAPER_GEOGRAPHY_SENTINEL",
      opts.customPrompt || ""
    );

  if (!opts.skipDoc) {
    const fixture=fixturePdfRegistry.get(opts.sha256);
    if(!fixture) throw Error("Missing exact test PDF bytes");
    const proof=await currentFixtureProof(fixture,{heading:opts.examName+" School Lecturer",sourceUrl:"https://rpsc.rajasthan.gov.in/s.pdf"});
    sqlite
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes,
           vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, superseded_at, superseded_by_doc_id, edition_label, department, subject, paper,
           created_at, updated_at
         ) VALUES (?, ?, 'RPSC', ?, ?, 2026, 'https://rpsc.rajasthan.gov.in/s.pdf', 'rpsc.rajasthan.gov.in', 'worker_fetch', 'verified_official', ?, 's.pdf', 1024, ?, 1, ?, 'syllabus', ?, ?, ?, NULL, '', 1, NULL, '', '2026', 'Edu', ?, ?, ?, ?)`
      )
      .run(
        opts.docId,
        opts.sha256,
        opts.examId.toLowerCase(),
        opts.examName,
        opts.docPageRange || "1",
        `vf_${opts.docId}`,
        `tg:${opts.docId}`,
        proof.verifyJson,proof.verifierVersion,now,
        opts.subject || "",
        opts.paper || "1",
        now,
        now
      );
  }
  sqlite
    .prepare(
      `INSERT INTO official_document_links (
         id, document_id, exam_id, exam_key, board_key, post_key,
         department_key, subject_key, paper_key, level_key, stage_key, paper_role,
         cycle_year_key, syllabus_page_range, section_label, verify_json,
         verification_status, capture_method, source_url, file_name, official_year,
         edition_rank, is_latest, superseded_at, superseded_by_doc_id, created_at, updated_at
       ) VALUES (?, ?, ?, ?, 'rpsc', 'School Lecturer', 'Edu', ?, ?, 'PG', 'Mains', ?, '2026', ?, '', '{}', 'verified_official', 'worker_fetch', 'https://rpsc.rajasthan.gov.in/s.pdf', 's.pdf', 2026, 1, 1, NULL, '', ?, ?)`
    )
    .run(
      opts.linkId,
      opts.docId,
      opts.examId,
      opts.examId.toLowerCase(),
      opts.subject || "",
      opts.paper || "1",
      opts.paperRole || "common",
      opts.linkPageRange || "1",
      now,
      now
    );
}

function makeRestApp(db, ownerUid = "admin-uid") {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { id: ownerUid, uid: ownerUid, email: "owner@eve.test", role: "owner", isAdmin: true, isOwner: true, rights: ["manage_exams", "manage_generated_tests", "manage_syllabus"] });
    await next();
  });
  app.route("/api/generated-tests", generatedTestRoutes);
  return app;
}

const adminActor = { id: "admin-uid", uid: "admin-uid", email: "owner@eve.test", role: "owner", isAdmin: true };

test("S3 Package C (R8/R9/R10): atomic barriers block concurrent revocation, supersession, scheme change, direct-live, and REST publishes with zero partial side effects", async () => {
  const { d1, sqlite } = isolatedD1();
  try {
    sqlite
      .prepare("INSERT OR REPLACE INTO admins (email, created_at, is_owner, expires_at, is_suspended) VALUES ('owner@eve.test', ?, 1, 0, 0)")
      .run(Date.now());
    const pdf = buildValidPdf([
      "Paper I Common Syllabus\nUnit 1: Ancient Indian History\nUnit 2: Indian National Movement",
      "Paper II Subject: Geography\nUnit 1: Physical Geography of Rajasthan",
    ]);
    const sha = await sha256Hex(pdf);
    const deps = { readStorageBytes: async () => pdf };
    const env = { DB: d1, OWNER_EMAILS: "owner@eve.test" };

    await seedVerifiedPaper(sqlite, {
      examId: "ex-atom-1",
      examName: "RPSC Paper I",
      docId: "doc-atom-1",
      linkId: "lnk-atom-1",
      sha256: sha,
      paper: "1",
      paperRole: "common",
      linkPageRange: "1",
      docPageRange: "1",
    });
    // Independent sibling exam with its own verified doc & link (Regression 34)
    const sibPdf = buildValidPdf([
      "Paper I Common Syllabus\nUnit 1: Ancient Indian History\nUnit 2: Indian National Movement",
      "Paper II Subject: Geography\nUnit 1: Physical Geography of Rajasthan",
      "Appendix Notes",
    ]);
    const sibSha = await sha256Hex(sibPdf);
    await seedVerifiedPaper(sqlite, {
      examId: "ex-atom-sib",
      examName: "RPSC Paper II Geography",
      docId: "doc-atom-sib",
      linkId: "lnk-atom-sib",
      sha256: sibSha,
      paper: "2",
      subject: "geography",
      paperRole: "subject_specific",
      linkPageRange: "2",
      docPageRange: "2",
    });
    const sibDeps = { readStorageBytes: async () => sibPdf };

    // Regressions 28 & 29: Context syllabusOutline must NOT leak stale flat outline!
    const ctx = await getExamGenerationContextForMcp(d1, "ex-atom-1", undefined, { env, blueprintDeps: deps });
    assert.equal(ctx.canGenerate, true, JSON.stringify(ctx.blueprint));
    assert.equal(ctx.syllabusOutline, "", "Stale flat syllabus_outline must not contaminate verified scoped MCP context");
    assert.match(ctx.syllabus, /Ancient Indian History/);
    assert.doesNotMatch(ctx.syllabus, /Physical Geography of Rajasthan|STALE_OUTLINE/);

    const questions = makeQuestions(2, "Ancient Indian History");

    // Regression 21 & 27: Concurrent revocation RIGHT before uploadGeneratedTestForMcp batch commit!
    const revokedBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE official_documents SET revoked_at = ? WHERE id = 'doc-atom-1'").run(Date.now());
    });
    await assert.rejects(
      () =>
        uploadGeneratedTestForMcp(revokedBarrierDb, {
          examId: "ex-atom-1",
          promptFingerprint: ctx.promptFingerprint,
          generationRunId: ctx.generationRunId,
          questions,
          requestId: "req-rev-1",
          env: { DB: revokedBarrierDb },
          blueprintDeps: deps,
          actor: adminActor,
        }),
      (err) => err?.code === "CONCURRENT_UPLOAD_CONFLICT"
    );
    // Verify ZERO partial side effects!
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM generated_tests WHERE exam_id = 'ex-atom-1'").get().c, 0);
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM generation_jobs WHERE exam_id = 'ex-atom-1'").get().c, 0);
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM generation_logs WHERE exam_id = 'ex-atom-1'").get().c, 0);
    assert.equal(sqlite.prepare("SELECT test_number FROM exams WHERE id = 'ex-atom-1'").get().test_number, "Test 1");
    assert.equal(sqlite.prepare("SELECT generating_lock_until FROM exams WHERE id = 'ex-atom-1'").get().generating_lock_until, 0);

    // Regression 32: Saved custom prompt MUST NOT reactivate revoked official source!
    sqlite.prepare("UPDATE exams SET ai_prompt = 'My custom override prompt' WHERE id = 'ex-atom-1'").run();
    const ctxRevokedCustom = await getExamGenerationContextForMcp(d1, "ex-atom-1", undefined, { env, blueprintDeps: deps });
    assert.equal(ctxRevokedCustom.canGenerate, false);
    await assert.rejects(
      () =>
        uploadGeneratedTestForMcp(d1, {
          examId: "ex-atom-1",
          promptFingerprint: ctxRevokedCustom.promptFingerprint,
          questions,
          requestId: "req-rev-custom",
          env,
          blueprintDeps: deps,
          actor: adminActor,
        }),
      (err) => err?.code === "SOURCE_DOCUMENT_REVOKED"
    );
    // Restore doc & clear custom prompt
    sqlite.prepare("UPDATE official_documents SET revoked_at = NULL WHERE id = 'doc-atom-1'").run();
    sqlite.prepare("UPDATE exams SET ai_prompt = '' WHERE id = 'ex-atom-1'").run();

    // Regression 23: Concurrent marking-scheme replacement RIGHT before batch commit!
    const ctxFresh = await getExamGenerationContextForMcp(d1, "ex-atom-1", undefined, { env, blueprintDeps: deps });
    const schemeBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE exams SET negative_marking_text = '1/4', negative_marking_value = 0.25 WHERE id = 'ex-atom-1'").run();
    });
    await assert.rejects(
      () =>
        uploadGeneratedTestForMcp(schemeBarrierDb, {
          examId: "ex-atom-1",
          promptFingerprint: ctxFresh.promptFingerprint,
          generationRunId: ctxFresh.generationRunId,
          questions,
          requestId: "req-scheme-race",
          env: { DB: schemeBarrierDb },
          blueprintDeps: deps,
          actor: adminActor,
        }),
      (err) => err?.code === "CONCURRENT_UPLOAD_CONFLICT"
    );
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM generated_tests WHERE exam_id = 'ex-atom-1'").get().c, 0);
    sqlite.prepare("UPDATE exams SET negative_marking_text = '1/3', negative_marking_value = 0.3333 WHERE id = 'ex-atom-1'").run();

    // Regression 24: Direct-live atomic protection under concurrent revocation!
    sqlite.prepare("UPDATE exams SET publish_mode = 'live' WHERE id = 'ex-atom-1'").run();
    const ctxLive = await getExamGenerationContextForMcp(d1, "ex-atom-1", undefined, { env, blueprintDeps: deps });
    const liveBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE official_document_links SET superseded_at = ? , is_latest = 0 WHERE id = 'lnk-atom-1'").run(Date.now());
    });
    await assert.rejects(
      () =>
        uploadGeneratedTestForMcp(liveBarrierDb, {
          examId: "ex-atom-1",
          promptFingerprint: ctxLive.promptFingerprint,
          generationRunId: ctxLive.generationRunId,
          questions,
          requestId: "req-direct-live-race",
          env: { DB: liveBarrierDb },
          blueprintDeps: deps,
          actor: adminActor,
        }),
      (err) => err?.code === "CONCURRENT_UPLOAD_CONFLICT"
    );
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM generated_tests WHERE exam_id = 'ex-atom-1'").get().c, 0);
    sqlite.prepare("UPDATE official_document_links SET superseded_at = NULL, is_latest = 1 WHERE id = 'lnk-atom-1'").run();
    sqlite.prepare("UPDATE exams SET publish_mode = 'draft' WHERE id = 'ex-atom-1'").run();

    // Successful upload + Regression 28 (persisted syllabus_used matches exact scoped syllabus!) + Regression 33 (idempotent replay!)
    const ctxOk = await getExamGenerationContextForMcp(d1, "ex-atom-1", undefined, { env, blueprintDeps: deps });
    const up1 = await uploadGeneratedTestForMcp(d1, {
      examId: "ex-atom-1",
      promptFingerprint: ctxOk.promptFingerprint,
      generationRunId: ctxOk.generationRunId,
      questions,
      requestId: "req-ok-1",
      env,
      blueprintDeps: deps,
      actor: adminActor,
    });
    assert.equal(up1.idempotentReplay, false);
    const savedRow = sqlite.prepare("SELECT syllabus_used FROM generated_tests WHERE id = ?").get(up1.testId);
    assert.equal(savedRow.syllabus_used, ctxOk.syllabus);
    assert.doesNotMatch(savedRow.syllabus_used, /STALE_FLAT_SYLLABUS_SENTINEL|Physical Geography/);

    const upReplay = await uploadGeneratedTestForMcp(d1, {
      examId: "ex-atom-1",
      promptFingerprint: ctxOk.promptFingerprint,
      generationRunId: ctxOk.generationRunId,
      questions,
      requestId: "req-ok-1",
      env,
      blueprintDeps: deps,
      actor: adminActor,
    });
    assert.equal(upReplay.idempotentReplay, true);
    assert.equal(upReplay.testId, up1.testId);

    // Regression 22: Concurrent link supersession RIGHT before publishTestForMcp commit!
    const pubBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE official_document_links SET is_latest = 0, superseded_at = ? WHERE id = 'lnk-atom-1'").run(Date.now());
    });
    await assert.rejects(
      () => publishTestForMcp(pubBarrierDb, { testId: up1.testId }, adminActor),
      (err) => err?.code === "CONCURRENT_UPLOAD_CONFLICT"
    );
    assert.equal(sqlite.prepare("SELECT status FROM generated_tests WHERE id = ?").get(up1.testId).status, "draft");
    sqlite.prepare("UPDATE official_document_links SET is_latest = 1, superseded_at = NULL WHERE id = 'lnk-atom-1'").run();

    // Regression 25: REST PUT /api/generated-tests/:id/status atomic guard!
    const restPutBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE official_document_links SET verification_status = 'admin_uploaded' WHERE id = 'lnk-atom-1'").run();
    });
    const appPut = makeRestApp(restPutBarrierDb);
    const putRes = await appPut.request(`/api/generated-tests/${up1.testId}/status`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ status: "live" }),
    }, { DB: restPutBarrierDb, OWNER_EMAILS: "owner@eve.test" });
    assert.equal(putRes.status, 409, await putRes.clone().text());
    assert.equal(sqlite.prepare("SELECT status FROM generated_tests WHERE id = ?").get(up1.testId).status, "draft");

    // Regression 26: REST bulk-status & approve-all-clean atomic guards (zero fake audit!)
    sqlite.prepare("UPDATE official_document_links SET verification_status = 'verified_official' WHERE id = 'lnk-atom-1'").run();
    const bulkBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE exam_generation_blueprints SET invalidated_at = ? WHERE exam_id = 'ex-atom-1'").run(Date.now());
    });
    const appBulk = makeRestApp(bulkBarrierDb);
    const auditBefore = sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'GENERATED_TESTS_BULK_STATUS_UPDATED'").get().c;
    const bulkRes = await appBulk.request("/api/generated-tests/bulk-status", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ids: [up1.testId], status: "live" }),
    }, { DB: bulkBarrierDb, OWNER_EMAILS: "owner@eve.test" });
    assert.equal(bulkRes.status, 409);
    assert.equal(sqlite.prepare("SELECT status FROM generated_tests WHERE id = ?").get(up1.testId).status, "draft");
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'GENERATED_TESTS_BULK_STATUS_UPDATED'").get().c, auditBefore);

    // Regression 34: Independent sibling paper remains completely unaffected!
    const sibRow = sqlite.prepare("SELECT * FROM exams WHERE id = 'ex-atom-sib'").get();
    const sibBp = await getOrBuildExamGenerationBlueprint(d1, env, sibRow, sibDeps);
    assert.equal(sibBp.status, "ready");
    assert.match(sibBp.scopedSyllabusText, /Physical Geography of Rajasthan/);
    assert.doesNotMatch(sibBp.scopedSyllabusText, /Ancient Indian History/);

    // Approve-all-clean atomic guard check
    sqlite.prepare("UPDATE exam_generation_blueprints SET invalidated_at = NULL WHERE exam_id = 'ex-atom-1'").run();
    const approveBarrierDb = wrapDbWithBarrier(d1, () => {
      sqlite.prepare("UPDATE official_documents SET sha256 = '0000000000000000000000000000000000000000000000000000000000000000' WHERE id = 'doc-atom-1'").run();
    });
    const appClean = makeRestApp(approveBarrierDb);
    const cleanAuditBefore = sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'GENERATED_TESTS_APPROVE_ALL_CLEAN'").get().c;
    const cleanRes = await appClean.request("/api/generated-tests/approve-all-clean", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ids: [up1.testId] }),
    }, { DB: approveBarrierDb, OWNER_EMAILS: "owner@eve.test" });
    const cleanJson = await cleanRes.json();
    assert.equal(cleanJson.count, 0);
    assert.equal(sqlite.prepare("SELECT status FROM generated_tests WHERE id = ?").get(up1.testId).status, "draft");
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS c FROM admin_audit_log WHERE action_type = 'GENERATED_TESTS_APPROVE_ALL_CLEAN'").get().c, cleanAuditBefore);

    // Regression 30: Malformed modern evidence JSON MUST reject (never downgrade to legacy bypass!)
    const malformedCheck = await verifyTestGenerationEvidenceForPublish(d1, {
      id: "gt-modern-bad",
      exam_id: "ex-atom-1",
      question_count: 2,
      questions_json: JSON.stringify(questions),
      validation_status: "clean",
      validation_report_json: "{broken-json generationEvidence",
      prompt_fingerprint: "fp-123",
      ai_provider: "gemini-chat-mcp",
    });
    assert.equal(malformedCheck.ok, false);

    // Regression 31: Legitimate legacy test (no fingerprint, no run_id, non-MCP) remains publishable!
    const legacyCheck = await verifyTestGenerationEvidenceForPublish(d1, {
      id: "gt-legacy-ok",
      exam_id: "ex-legacy",
      question_count: 2,
      questions_json: JSON.stringify(questions),
      validation_status: "clean",
      validation_report_json: "legacy-non-json",
      prompt_fingerprint: "",
      generation_run_id: "",
      ai_provider: "manual",
    });
    assert.equal(legacyCheck.ok, true);
    assert.equal(legacyCheck.evidenceGuard, null);
  } finally {
    sqlite.close();
  }
});

import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { deflateSync } from "node:zlib";
import { Hono } from "hono";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";
import { extractPagesFromPdfBytes } from "../src/util/pdfText.ts";
import { discoverDirectoryAuthority } from "../src/services/officialExamDiscovery.ts";

function pdf(lines, compressed = false, raster = false) {
  const content = Buffer.from((raster ? "q 450 0 0 80 40 20 cm /Scan Do Q " : "") + "BT " + lines.map((line, i) =>
    (i ? "0 -20 Td " : "/F1 12 Tf 40 780 Td ") + (/[^\x00-\x7f]/.test(line)
      ? "<FEFF" + Buffer.from(line,"utf16le").swap16().toString("hex") + "> Tj"
      : "(" + line.replace(/[\\()]/g,ch=>"\\"+ch) + ") Tj")).join("\n") + " ET");
  const data = compressed ? deflateSync(content) : content;
  const objs = [
    Buffer.from("<< /Type /Catalog /Pages 2 0 R >>"),
    Buffer.from("<< /Type /Pages /Kids [3 0 R] /Count 1 >>"),
    Buffer.from("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> " + (raster ? "/XObject << /Scan 6 0 R >> " : "") + ">> /Contents 5 0 R >>"),
    Buffer.from("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"),
    Buffer.concat([Buffer.from("<< /Length " + data.length + (compressed ? " /Filter /FlateDecode" : "") + " >>\nstream\n"), data, Buffer.from("\nendstream")]),
  ];
  if (raster) objs.push(Buffer.concat([Buffer.from("<< /Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceGray /BitsPerComponent 8 /Length 1 >>\nstream\n"),Buffer.from([0]),Buffer.from("\nendstream")]));
  const parts = [Buffer.from("%PDF-1.4\n")];
  let n = parts[0].length;
  const offsets = [0];
  for (const [i, object] of objs.entries()) {
    offsets.push(n);
    const b = Buffer.concat([Buffer.from((i + 1) + " 0 obj\n"), object, Buffer.from("\nendobj\n")]);
    parts.push(b); n += b.length;
  }
  parts.push(Buffer.from("xref\n0 " + offsets.length + "\n0000000000 65535 f \n" +
    offsets.slice(1).map(o => String(o).padStart(10, "0") + " 00000 n \n").join("") +
    "trailer\n<< /Root 1 0 R /Size " + offsets.length + " >>\nstartxref\n" + n + "\n%%EOF\n"));
  return new Uint8Array(Buffer.concat(parts));
}
const portal = "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL";
const source = "https://rpsc.rajasthan.gov.in/Static/Syllabus/fixture-two.pdf";
const correct = pdf([
  "Rajasthan Public Service Commission",
  "Scheme of Examination and Syllabus for",
  "Sub Inspector Combined Competitive Examination - 2025",
  "PAPER II",
  "GENERAL KNOWLEDGE AND GENERAL SCIENCE",
  "History and heritage of Rajasthan",
  "Geographical features and natural resources",
  "Indian Constitution and political institutions",
  "Scientific developments and current affairs",
]);
const target = { examName: "Rpsc si", boardName: "RPSC", paper: "Paper 2", officialYear: 2025, requireExactExamIdentity: true };
const listingEvidence = { url: portal, title: "Syllabus for Sub Inspector Combined Competitive Examination - 2025 Paper II" };
const digest = bytes => createHash("sha256").update(bytes).digest("hex");

test("local deterministic gate with no keys or unusable keys: real page evidence, zero provider calls", async () => {
  let calls = 0;
  for (const env of [{}, { GEMINI_API_KEY: "unusable-fixture" }]) {
    const base = { env, pdfBytes: correct, sourceUrl: source, listingEvidence, targetExam: target, deterministic: true,
      fetchImpl: async () => { calls++; throw new Error("external provider forbidden"); } };
    assert.equal((await runOfficialDocGate(base)).approved, true);
    assert.equal((await runOfficialDocGate({ ...base, targetExam: { ...target, paper: "Paper 1" } })).approved, false);
    assert.equal((await runOfficialDocGate({ ...base, targetExam: { ...target, officialYear: 2024 } })).approved, false);
    assert.equal((await runOfficialDocGate({ ...base, sourceUrl: "https://other.gov.in/test.pdf" })).approved, false);
    assert.equal((await runOfficialDocGate({ ...base, listingEvidence: undefined })).approved, false);
  }
  assert.equal(calls, 0);
});

test("oversized inflated content never quietly becomes readable page evidence", async () => {
  const oversized = pdf(["Rajasthan Public Service Commission", "Syllabus for Sub Inspector Examination 2025",
    "Paper II", "x".repeat(530_000)], true);
  const r = await extractPagesFromPdfBytes(oversized);
  assert.notEqual(r.qualityStatus, "ok");
});

test("IGOD directory bootstrap exact named unknown authority is a lead, ambiguous and nonofficial links rejected", async () => {
  const fetched = [];
  const title = "West Bengal Health Recruitment Board";
  const res = await discoverDirectoryAuthority(title, async url => {
    fetched.push(String(url));
    return new Response('<a href="https://www.hrb.wb.gov.in">West Bengal Health Recruitment Board (WBHRB), West Bengal</a>' +
      '<a href="https://example.com">West Bengal Health Recruitment Board</a>', { headers: { "content-type": "text/html" } });
  });
  assert.equal(res?.homepage, "https://www.hrb.wb.gov.in");
  assert.match(fetched[0], /^https:\/\/igod\.gov\.in\/search\?keyword=/);
  assert.equal(await discoverDirectoryAuthority(title, async () => new Response(
    '<a href="https://one.gov.in">West Bengal Health Recruitment Board</a><a href="https://two.gov.in">West Bengal Health Recruitment Board</a>',
    { headers: { "content-type": "text/html" } })), null);
});

test("isolated connected name-only request chooses paper, verifies without classifier, persists exact bytes, and reopens", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", Date.now());
  const stored = new Map();
  const fetched = [];
  const env = { DB: d1, GEMINI_API_KEY: "unusable", OWNER_EMAILS: "owner@eve.app", EMOJI_BUCKET: {
    async put(k, bytes) { stored.set(k, new Uint8Array(bytes).slice()); },
    async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k).slice().buffer,
      httpMetadata: { contentType: "application/pdf" } } : null; },
  } };
  let servedPdf = correct;
  const deps = { fetchImpl: async url => {
    const u = String(url); fetched.push(u);
    if (u === portal) return new Response(
      '<li>Scheme of Physical Test for Sub Inspector 2025 <a href="/Static/Syllabus/physical.pdf">Download</a></li>' +
      '<li>Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper I <a href="/Static/Syllabus/fixture-one.pdf">Download</a></li>' +
      '<li>Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper II <a href="/Static/Syllabus/fixture-two.pdf">Download</a></li>',
      { headers: { "content-type": "text/html" } });
    if (u === source) return new Response(servedPdf, { headers: { "content-type": "application/pdf" } });
    throw new Error("unexpected external fetch: " + u);
  } };
  const buildApp = () => {
    const app = new Hono();
    app.use("*", async (c, next) => { c.set("user", { uid: "admin-1", email: "owner@eve.app",
      displayName: "Owner", isAdmin: true, isOwner: true, rights: ["manage_exams"] }); await next(); });
    app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
    app.route("/api/exams", examRoutes);
    return app;
  };
  const body = payload => ({ method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(payload) });
  let app = buildApp();
  const nameOnly = { examName: "Rpsc si", boardName: "RPSC" };
  const first = (await (await app.request("/api/admin/ai/syllabus-stage", body(nameOnly), env)).json()).data;
  assert.deepEqual(first.availablePapers, ["Paper 1", "Paper 2"]);
  const staged = (await (await app.request("/api/admin/ai/syllabus-stage", body({ ...nameOnly, paper: "Paper 2", officialYear: first.officialYear }), env)).json()).data;
  assert.equal(staged.discoveryStatus, "verified_document", JSON.stringify(staged));
  assert.equal(staged.budgetStats.aiCalls, 0);
  assert.equal(staged.officialSyllabusUrl, source);
  assert.equal(staged.sha256, digest(correct));
  const preview = await app.request(staged.syllabusUrl, {}, env);
  assert.equal(digest(new Uint8Array(await preview.arrayBuffer())), digest(correct));
  const saved = await app.request("/api/exams", body({
    ...nameOnly, name: nameOnly.examName, category: "State PSC", timeLimitMinutes: 120,
    questionCount: 100, totalMarks: 200, officialYear: 2025, paper: "Paper 2",
    syllabusUrl: staged.syllabusUrl, syllabusFileName: staged.syllabusFileName,
    syllabusSizeBytes: staged.sizeBytes, syllabusHash: staged.sha256, officialSyllabusUrl: staged.officialSyllabusUrl,
  }), env);
  assert.ok(saved.ok, await saved.clone().text());
  const savedData = await saved.json();
  const id = savedData.data?.id || savedData.exam?.id || savedData.id;
  assert.ok(id, JSON.stringify(savedData));
  app = buildApp();
  const record = await app.request("/api/exams/" + id, {}, env);
  assert.ok(record.ok);
  const row = sqlite.prepare("SELECT syllabus_hash, official_syllabus_url FROM exams WHERE id = ?").get(id);
  assert.equal(row.syllabus_hash, digest(correct));
  assert.equal(row.official_syllabus_url, source);
  const reopened = await app.request(staged.syllabusUrl, {}, env);
  assert.equal(digest(new Uint8Array(await reopened.arrayBuffer())), digest(correct));
  const put = payload => app.request("/api/exams/" + id, {
    method: "PUT", headers: { "content-type": "application/json" }, body: JSON.stringify(payload),
  }, env);
  const outline = await put({ syllabusOutline: "Owner notes only" });
  assert.equal(outline.status, 200);
  const sourceConflict = await put({ officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/wrong.pdf" });
  assert.equal(sourceConflict.status, 400);
  assert.equal((await sourceConflict.json()).code, "OFFICIAL_SOURCE_MISMATCH");
  const hashConflict = await put({ syllabusHash: "a".repeat(64) });
  assert.equal(hashConflict.status, 400);
  assert.equal((await hashConflict.json()).code, "SYLLABUS_HASH_MISMATCH");
  const sizeConflict = await put({ syllabusSizeBytes: 123 });
  assert.equal(sizeConflict.status, 400);
  assert.equal((await sizeConflict.json()).code, "SYLLABUS_SIZE_MISMATCH");
  const scopeConflict = await put({ paper: "Paper 1" });
  assert.equal(scopeConflict.status, 400);
  assert.equal((await scopeConflict.json()).code, "SCOPED_VERIFICATION_MISMATCH");
  const final = sqlite.prepare("SELECT syllabus_hash, official_syllabus_url, syllabus_size_bytes FROM exams WHERE id = ?").get(id);
  assert.equal(final.syllabus_hash, digest(correct));
  assert.equal(final.official_syllabus_url, source);
  assert.equal(final.syllabus_size_bytes, correct.byteLength);
  assert.deepEqual(fetched, [portal, portal, source]);
  const storedKey = new URL(staged.syllabusUrl,"https://eve.test").searchParams.get("k");
  const beforeBytes=stored.get(storedKey);
  assert(beforeBytes);
  // Stored bytes are bound across admin preview and automatic warm reuse.
  stored.set(storedKey,pdf(["Unrelated notification","Incorrect bytes"]));
  const corrupted=await app.request(staged.syllabusUrl,{},env);
  assert.equal(corrupted.status,409);
  const currentProof=sqlite.prepare("SELECT verify_json,verifier_version FROM official_documents WHERE sha256=?").get(digest(correct));
  assert.equal(currentProof.verifier_version,"eve-official-text-v5");
  assert.equal(JSON.parse(currentProof.verify_json).verifiedPdfSha256,digest(correct));
  stored.set(storedKey,beforeBytes);
  // A replacement candidate must not supersede or mutate the saved exam until PUT.
  const savedBeforeStage = sqlite.prepare("SELECT * FROM exams WHERE id=?").get(id);
  const linksBeforeStage = sqlite.prepare("SELECT * FROM official_document_links WHERE exam_id=?").all(id);
  servedPdf = pdf(["Rajasthan Public Service Commission", "Scheme of Examination and Syllabus for",
    "Sub Inspector Combined Competitive Examination - 2025", "PAPER II",
    "GENERAL KNOWLEDGE AND GENERAL SCIENCE", "History and society of Rajasthan",
    "Geography and conservation", "Indian Constitution and political institutions", "Scientific developments and current affairs"]);
  const replacement = (await (await app.request("/api/admin/ai/syllabus-stage", body({
    ...nameOnly, examId:id, paper:"Paper 2", officialYear:2025, forceRefresh:true
  }),env)).json()).data;
  assert.equal(replacement.staged,true,JSON.stringify(replacement));
  assert.equal(replacement.sha256,digest(servedPdf));
  assert.deepEqual(sqlite.prepare("SELECT * FROM exams WHERE id=?").get(id),savedBeforeStage);
  assert.deepEqual(sqlite.prepare("SELECT * FROM official_document_links WHERE exam_id=?").all(id),linksBeforeStage);
  // Historical attachment remains available to the exact existing exam, but
  // loses current official status, cannot be used as a fresh approval.
  sqlite.prepare("UPDATE official_documents SET verifier_version='unknown-historical' WHERE sha256=?").run(digest(correct));
  const historicList=await app.request("/api/exams/"+id+"/syllabi",{},env);
  assert.equal(historicList.status,200);
  const history=(await historicList.json()).data.documents;
  assert(history.some(d=>d.sha256===digest(correct)&&d.verificationStatus==="unverified"),JSON.stringify(history));
  const historicPreview=await app.request(staged.syllabusUrl,{},env);
  assert.equal(historicPreview.status,200);
  assert.equal(digest(new Uint8Array(await historicPreview.arrayBuffer())),digest(correct));
  const historicDetail=await app.request("/api/exams/"+id,{},env);
  assert.equal((await historicDetail.json()).data.officialSyllabusMeta.officialVerified,false);
});

test("board-only Police public-feed choice does not attach a generic exam, scanned selected notice is hash-bound review only", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", Date.now());
  const body = {
    data: [
      { post: "राजस्थान पुलिस कांस्टेबल भर्ती 2025", advertisementFile: [{ url: "/uploads/base-fixture.pdf" }] },
      { post: "राजस्थान पुलिस कांस्टेबल भर्ती 2025 ( पुलिस दूरसंचार ऑपरेटर/चालक)", advertisementFile: [{ url: "/uploads/telecom-fixture.pdf" }] },
      { post: "राजस्थान पुलिस कांस्टेबल भर्ती 2023", advertisementFile: [{ url: "/uploads/old-fixture.pdf" }] },
      { post: "कांस्टेबल भर्ती 2025 लिखित परीक्षा परिणाम", advertisementFile: [{ url: "/uploads/result-fixture.pdf" }] },
    ],
    meta: { pagination: { page: 1, pageCount: 1 } },
  };
  const scanned = pdf([""]);
  const called = [];
  const env = { DB: d1, GEMINI_API_KEY: "unusable", OWNER_EMAILS: "owner@eve.app" };
  const app = new Hono();
  app.use("*", async (c, next) => { c.set("user", { uid: "admin-1", email: "owner@eve.app", displayName: "Owner",
    isAdmin: true, isOwner: true, rights: ["manage_exams"] }); await next(); });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes({ fetchImpl: async url => {
    const u = new URL(String(url)); called.push(u.pathname);
    assert.equal(u.hostname, "police.rajasthan.gov.in");
    if (u.pathname === "/cms/recruitments") return new Response(JSON.stringify(body), { headers: { "content-type": "application/json" } });
    if (u.pathname === "/uploads/base-fixture.pdf") return new Response(scanned, { headers: { "content-type": "application/pdf" } });
    return new Response("<html><body>Portal</body></html>", { headers: { "content-type": "text/html" } });
  } }));
  const request = async examName => {
    const res = await app.request("/api/admin/ai/syllabus-stage", {
      method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ examName, boardName: "Rajasthan Police" }),
    }, env);
    const dto = await res.json(); assert.equal(res.status, 200, JSON.stringify(dto)); return dto.data;
  };
  const options = await request("Rajasthan police");
  assert.equal(options.staged, false);
  assert(options.availableExams.includes("राजस्थान पुलिस कांस्टेबल भर्ती 2025"));
  assert(options.availableExams.some(s => s.includes("दूरसंचार")));
  assert(!options.availableExams.some(s => s.includes("परिणाम")));
  const candidate = await request("राजस्थान पुलिस कांस्टेबल भर्ती 2025");
  assert.equal(candidate.staged, false, JSON.stringify(candidate));
  assert.equal(candidate.pendingReview, false, JSON.stringify(candidate));
  assert.equal(candidate.reviewReasonCode, "UNSUPPORTED_OR_UNREADABLE_PDF");
  assert.notEqual(candidate.documentStatus, "review_required");
  assert.notEqual(candidate.actionableState, "SCAN_REVIEW_REQUIRED");
  assert.equal(candidate.sourceUrl, "https://police.rajasthan.gov.in/uploads/base-fixture.pdf");
  assert.equal(candidate.budgetStats.aiCalls, 0);
  assert(!called.includes("/uploads/telecom-fixture.pdf"));
  assert(!called.includes("/uploads/old-fixture.pdf"));
  assert(!called.includes("/uploads/result-fixture.pdf"));
});

test("question paper pattern numbered rows do not imply Paper I", async () => {
  const doc = pdf(["Rajasthan Public Service Commission", "Syllabus Sub Inspector Examination 2025", "Paper II",
    "History and heritage of Rajasthan", "Geography and natural resources of Rajasthan", "Pattern", "of Question Paper:",
    "1.", "Maximum Marks", "-", "200", "2.", "Duration of Paper", "-", "2 (Two) Hours",
    "3. There will be 100 questions of multiple choice.", "4. 1/3 mark will be deducted for each wrong answer."]);
  const r = await extractPagesFromPdfBytes(doc);
  assert.deepEqual(r.pages[0].detectedPaperMarkers, ["2"]);
});

test("device capture metadata and unreadable retry do not call a provider or mint verification", async () => {
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", Date.now());
  let external = 0, writes = 0;
  const env = { DB: d1, GEMINI_API_KEY: "unusable", OWNER_EMAILS: "owner@eve.app",
    EMOJI_BUCKET: { async put() { writes++; } } };
  const app = new Hono();
  app.use("*", async (c, next) => { c.set("user", { uid: "admin-1", email: "owner@eve.app", displayName: "Owner",
    isAdmin: true, isOwner: true, rights: ["manage_exams"] }); await next(); });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes({ fetchImpl: async () => {
    external++; throw new Error("no external AI allowed");
  } }));
  const scanned = pdf([""]);
  const form = new FormData();
  form.set("file", new File([scanned], "scanned.pdf", { type: "application/pdf" }));
  form.set("metadataMode", "local");
  const meta = await app.request("/api/admin/ai/pdf-metadata", { method: "POST", body: form }, env);
  assert.equal(meta.status, 200);
  const info = (await meta.json()).data;
  assert.equal(info.sha256, digest(scanned));
  assert.equal(info.scannedOrGarbled, true);
  assert.equal(info.examName, "");
  assert.equal(info.syllabusPageRange, "");
  const uploaded = new FormData();
  uploaded.set("file", new File([scanned], "scanned.pdf", { type: "application/pdf" }));
  uploaded.set("sourceUrl", "https://police.rajasthan.gov.in/uploads/fixture.pdf");
  uploaded.set("captureMethod", "webview_capture");
  uploaded.set("boardName", "Rajasthan Police");
  uploaded.set("examName", "Rajasthan Police Constable Band 2025");
  uploaded.set("ocrText", "Guaranteed verified syllabus, 500 marks"); // Arbitrary OCR input is not evidence.
  const r = await app.request("/api/admin/ai/syllabus-stage", { method: "POST", body: uploaded }, env);
  const dto = (await r.json()).data;
  assert.equal(r.status, 200);
  // Mission 1 (R1/R2): Valid scanned PDF stages cleanly via AssetStorage without calling external AI,
  // stays admin_uploaded / officialVerified=false, and reports syllabusOutlineStatus='unavailable'.
  assert.equal(dto.staged, true);
  assert.equal(dto.verificationStatus, "admin_uploaded");
  assert.equal(dto.officialVerified, false);
  assert.equal(dto.captureMethod, "webview_capture");
  assert.equal(dto.syllabusOutlineStatus, "unavailable");
  assert.equal(dto.syllabusOutline, "");
  assert.notEqual(dto.verificationStatus, "verified_official");
  assert.equal(external, 0);
  assert.equal(writes, 1);
});

test("atomic attachment replacement and clear: database faults roll back exam, links, document flags and audit", async () => {
  const { d1, sqlite } = isolatedD1();
  const { upsertOfficialDocument } = await import("../src/services/adminSyllabusCopilot.ts");
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app", Date.now());
  const versions = [];
  const stored = new Map();
  for (const [year, text] of [[2025, "Original"], [2026, "Revised"]]) {
    const bytes = pdf(["Tamil Nadu Public Service Commission", "Group II Examination " + year, "Syllabus", ...substantiveTopics, text]);
    const ref = "syllabi/tnpsc/fixture-" + year + ".pdf";
    const url = "https://tnpsc.gov.in/syllabus/fixture-" + year + ".pdf";
    stored.set(ref, bytes);
    const decision=await runOfficialDocGate({env:{},pdfBytes:bytes,sourceUrl:url,deterministic:true,
      targetExam:{examName:"TNPSC Group 2",boardName:"TNPSC",officialYear:year}});
    assert.equal(decision.approved,true,JSON.stringify(decision));
    const doc = await upsertOfficialDocument(d1, {
      sha256: digest(bytes), storageRef: ref, fileName: "syllabus.pdf",
      fileSizeBytes: bytes.length, sourceUrl: url, examName: "TNPSC Group 2",
      boardName: "TNPSC", officialYear: year, captureMethod: "worker_fetch",
      verificationStatus: "verified_official", syllabusPageRange: "1",
      docType: "syllabus", approvedAt: year, nowMs: year,
      verifierVersion:decision.verifierVersion,verifyJson:JSON.stringify({...decision.classification,scopeEvidence:decision.scopeEvidence,verifiedPdfSha256:digest(bytes)}),
    });
    versions.push({ doc, bytes, ref, url, year, preview: "/api/admin/ai/syllabus-stage/preview?k=" + encodeURIComponent(ref) });
  }
  const [a,b] = versions;
  const env = { DB:d1, OWNER_EMAILS:"owner@eve.app", EMOJI_BUCKET: {
    async get(k) { return stored.has(k) ? { arrayBuffer: async () => stored.get(k).slice().buffer,
      httpMetadata: {contentType:"application/pdf"} } : null; },
  }};
  function buildApp() {
    const app = new Hono();
    app.use("*", async (c,next) => { c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]}); await next(); });
    app.onError((_err,c) => c.json({success:false},500));
    app.route("/api/exams",examRoutes);
    return app;
  }
  let app = buildApp();
  const req = (method, path, data) => app.request(path, {method, headers:{"content-type":"application/json"},body:JSON.stringify(data)},env);
  const s = await req("POST","/api/exams",{examName:"TNPSC Group 2",category:"State PSC",questionCount:100,timeLimitMinutes:120,
    boardName:"TNPSC",officialYear:a.year,syllabusUrl:a.preview,officialSyllabusUrl:a.url});
  assert.equal(s.status,201,await s.clone().text());
  const id=(await s.json()).data.id;
  const row=()=>sqlite.prepare("SELECT syllabus_url, syllabus_hash, official_syllabus_url, syllabus_size_bytes FROM exams WHERE id=?").get(id);
  const links=()=>sqlite.prepare("SELECT document_id,is_latest,superseded_at,superseded_by_doc_id FROM official_document_links WHERE exam_id=? ORDER BY document_id").all(id);
  const flags=()=>sqlite.prepare("SELECT id,is_latest,superseded_at,superseded_by_doc_id FROM official_documents ORDER BY id").all();
  const auditCount=()=>sqlite.prepare("SELECT COUNT(*) AS n FROM admin_audit_log").get().n;
  const before={row:row(),links:links(),flags:flags(),audit:auditCount()};
  const patch={expectedSyllabusUrl:before.row.syllabus_url,syllabusUrl:b.preview,officialYear:b.year,boardName:"TNPSC"};
  sqlite.exec("CREATE TRIGGER reject_link_insert BEFORE INSERT ON official_document_links BEGIN SELECT RAISE(ABORT, 'injected link write failure'); END");
  assert.equal((await req("PUT","/api/exams/"+id,patch)).status,500);
  assert.deepEqual({row:row(),links:links(),flags:flags(),audit:auditCount()},before);
  sqlite.exec("DROP TRIGGER reject_link_insert");
  sqlite.exec("CREATE TRIGGER reject_doc_retirement BEFORE UPDATE OF is_latest ON official_documents WHEN NEW.is_latest=0 BEGIN SELECT RAISE(ABORT, 'injected retirement failure'); END");
  assert.equal((await req("PUT","/api/exams/"+id,patch)).status,500);
  assert.deepEqual({row:row(),links:links(),flags:flags(),audit:auditCount()},before);
  sqlite.exec("DROP TRIGGER reject_doc_retirement");
  assert.equal((await req("PUT","/api/exams/"+id,patch)).status,200);
  assert.equal(row().syllabus_hash,b.doc.sha256);
  assert.equal(row().official_syllabus_url,b.url);
  assert.deepEqual(links().filter(l=>l.is_latest===1).map(l=>l.document_id),[b.doc.id]);
  app=buildApp();
  const reopened=await app.request(row().syllabus_url,{},env);
  assert.equal(reopened.status,200);
  assert.equal(digest(new Uint8Array(await reopened.arrayBuffer())),b.doc.sha256);
  assert.equal((await req("PUT","/api/exams/"+id,{...patch,syllabusUrl:a.preview,officialYear:a.year})).status,409);
  const beforeClear={row:row(),links:links(),flags:flags(),audit:auditCount()};
  sqlite.exec("CREATE TRIGGER reject_link_clear BEFORE UPDATE OF is_latest ON official_document_links WHEN NEW.is_latest=0 BEGIN SELECT RAISE(ABORT, 'injected clear failure'); END");
  assert.equal((await req("PUT","/api/exams/"+id,{expectedSyllabusUrl:row().syllabus_url,syllabusUrl:""})).status,500);
  assert.deepEqual({row:row(),links:links(),flags:flags(),audit:auditCount()},beforeClear);
  sqlite.exec("DROP TRIGGER reject_link_clear");
  assert.equal((await req("PUT","/api/exams/"+id,{expectedSyllabusUrl:row().syllabus_url,syllabusUrl:""})).status,200);
  assert.equal(row().syllabus_hash,"");
  assert.equal(links().filter(l=>l.is_latest===1).length,0);
  assert.equal((await req("PUT","/api/exams/"+id,{syllabusUrl:b.preview,officialYear:b.year,boardName:"TNPSC"})).status,200);
  const beforeDelete={row:row(),links:links(),flags:flags(),audit:auditCount()};
  sqlite.exec("CREATE TRIGGER reject_legacy_clear BEFORE UPDATE OF is_latest ON official_document_links WHEN NEW.is_latest=0 BEGIN SELECT RAISE(ABORT, 'injected legacy clear failure'); END");
  assert.equal((await app.request("/api/exams/"+id+"/syllabus",{method:"DELETE"},env)).status,500);
  assert.deepEqual({row:row(),links:links(),flags:flags(),audit:auditCount()},beforeDelete);
  sqlite.exec("DROP TRIGGER reject_legacy_clear");
  assert.equal((await app.request("/api/exams/"+id+"/syllabus",{method:"DELETE"},env)).status,200);
  assert.equal(row().official_syllabus_url,"");
  assert.equal(row().syllabus_hash,"");
  assert.equal(links().filter(l=>l.is_latest===1).length,0);
});

test("official table headers preserve examination stage; commented document links are not candidates", async () => {
  const { extractBoardCandidateLinksFromHtml } = await import("../src/services/officialBoardAdapters.ts");
  const portal = "https://www.tnpsc.gov.in/English/Syllabus.html";
  const html = `<table><tr><td colspan="6"><b>Combined Civil Services (Preliminary) Examination- Group-II and IIA Services</b></td></tr>
    <tr><td>General Tamil</td><td><a href="/syllabus/group-ii-prelims.pdf"><img src="download.png"></a></td></tr>
    <tr><td colspan="6"><b>Combined Civil Services (Main) Examination- Group-II Services</b></td></tr>
    <tr><td>General Studies</td><td><!--<a href="/syllabus/group-i-old.pdf">Old</a>--><a href="/syllabus/group-ii-mains.pdf"><img src="download.png"></a></td></tr></table>`;
  const parsed = extractBoardCandidateLinksFromHtml(html,portal,{examName:"TNPSC Group II",boardName:"TNPSC",requireExactExamIdentity:true});
  assert.equal(parsed.pdfCandidates.length,2);
  assert.match(parsed.pdfCandidates.find(c=>c.url.endsWith("prelims.pdf")).contextText,/Preliminary/);
  assert.match(parsed.pdfCandidates.find(c=>c.url.endsWith("mains.pdf")).contextText,/Main/);
  const { d1,sqlite }=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.app",Date.now());
  const app=new Hono();
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async u=>{
    assert.equal(String(u),portal);
    return new Response(html,{headers:{"content-type":"text/html"}});
  }}));
  const res=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify({examName:"TNPSC Group II"})},{DB:d1,OWNER_EMAILS:"owner@eve.app"});
  const choice=(await res.json()).data;
  assert.deepEqual(choice.availableExams,["TNPSC Group II Prelims","TNPSC Group II Mains"],JSON.stringify(choice));
  assert.equal(choice.staged,false);
  assert.equal(choice.budgetStats.docFetches,0);
});

test("hydration archive associates notice with exam label, never expiration year or a result PDF", async () => {
  const { extractBoardCandidateLinksFromHtml, resolveBoardAdaptersForExam } = await import("../src/services/officialBoardAdapters.ts");
  const portal = "https://www.upsc.gov.in/previous-exam-details/";
  const doc = "https://www.upsc.gov.in/uploads/example/notice-e.pdf";
  const htmlFor = (withHindi=false) => '<script>self.__next_f.push([1,' + JSON.stringify(JSON.stringify([
    {id:"test",label:"Civil Services (Preliminary) Examination, 2026",years:[{year:"2026",categories:[{documentTypes:[
      {type:"Written Result",slug:"written-result",items:[{title:"Written Result",url:"https://www.upsc.gov.in/uploads/example/result.pdf"}]},
      {type:"Examination Notice",slug:"examination-notice",items:[{title:"Notice",url:doc,...(withHindi?{urlHindi:"https://www.upsc.gov.in/uploads/example/notice-h.pdf"}:{}),dateOfUpload:"04/02/2026",availableUpTo:"27/02/2028"}]}
    ]}]}]}
  ])) + '])</script><body>UPSC official exam archive</body>';
  const html=htmlFor();
  const target={examName:"UPSC Civil Services Prelims",requireExactExamIdentity:true};
  const parsed=extractBoardCandidateLinksFromHtml(html,portal,target,resolveBoardAdaptersForExam(target.examName)[0]);
  assert.equal(parsed.pdfCandidates.length,1);
  assert.equal(parsed.pdfCandidates[0].url,doc);
  assert.equal(parsed.pdfCandidates[0].cycleYear,2026);
  assert.match(parsed.pdfCandidates[0].contextText,/Civil Services \(Preliminary\) Examination, 2026/);
  assert(!parsed.pdfCandidates[0].contextText.includes("2028"));
  const bilingual=htmlFor(true);
  // Exercise supported public runtime's actual language picker, not just parser output.
  const {d1,sqlite}=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const app=new Hono();
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async u=>{
    assert.equal(String(u),portal);
    return new Response(bilingual,{headers:{"content-type":"text/html"}});
  }}));
  const result=(await (await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify({examName:"UPSC Civil Services"})},{DB:d1,OWNER_EMAILS:"owner@eve.app"})).json()).data;
  assert.deepEqual(new Set(result.availableExams),new Set(["UPSC Civil Services Prelims in English","UPSC Civil Services Prelims in Hindi"]),JSON.stringify(result));
});

const substantiveTopics = [
  "History and heritage of Rajasthan",
  "Geographical features and natural resources",
  "Indian Constitution and political institutions",
  "Scientific developments and current affairs",
];
const falseNotice = pdf([
  "Rajasthan Public Service Commission", "Sub Inspector Combined Competitive Examination - 2025",
  "PAPER II", "Syllabus will be published separately.", "Submit your application by the due date.",
  "The fee must be paid online before submission.", "Contact the help desk for further assistance.",
]);
const policeTarget = {examName:"Rajasthan Police Constable General 2025",boardName:"Rajasthan Police",officialYear:2025,requireExactExamIdentity:true};
const policeListing = {url:"https://police.rajasthan.gov.in/portal/RecruitmentsResults",title:"Rajasthan Police Constable Recruitment 2025"};
const policePdf = variant => pdf(["Rajasthan Police", "Constable Recruitment 2025", "Syllabus for Constable " + variant,
  ...substantiveTopics]);
for (const variant of ["Driver","Band","Mounted"]) {
  test("critical: General target rejects " + variant + " only syllabus", async () => {
    const res=await runOfficialDocGate({env:{},pdfBytes:policePdf(variant),
      sourceUrl:"https://police.rajasthan.gov.in/uploads/variant-fixture.pdf",listingEvidence:policeListing,
      targetExam:policeTarget,deterministic:true});
    assert.equal(res.approved,false,JSON.stringify(res));
  });
}
test("critical: administrative instructions are not a syllabus and never write storage", async () => {
  const {d1,sqlite}=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  let writes=0, fetchedDoc=0;
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(){writes++;}}};
  const app=new Hono();
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async url=>{
    if(String(url)===portal) return new Response('<li>Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper II <a href="/Static/Syllabus/fixture-two.pdf">Download</a></li>',{headers:{"content-type":"text/html"}});
    if(String(url)===source){fetchedDoc++;return new Response(falseNotice,{headers:{"content-type":"application/pdf"}});}
    return new Response("<html>Empty listing</html>",{headers:{"content-type":"text/html"}});
  }}));
  const res=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(target)},env);
  const data=(await res.json()).data;
  assert.equal(fetchedDoc,1);
  assert.equal(data.staged,false,JSON.stringify(data));
  assert.equal(writes,0);
  assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM official_documents").get().n,0);
});

test("critical: real HTTP stages reject all three mismatched Constable post variants with no writes", async()=>{
  for(const variant of ["Driver","Band","Mounted"]){
    const {d1,sqlite}=isolatedD1();
    sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
    let writes=0,fetched=0;
    const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(){writes++;}}};
    const app=new Hono();
    app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
    app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async url=>{
      const u=new URL(String(url));
      if(u.hostname!=="police.rajasthan.gov.in") throw new Error("non-authority fetch");
      if(u.pathname==="/cms/recruitments")return new Response(JSON.stringify({data:[
        {post:"राजस्थान पुलिस कांस्टेबल भर्ती 2025",advertisementFile:[{url:"/uploads/variant-fixture.pdf"}]}
      ],meta:{pagination:{page:1,pageCount:1}}}),{headers:{"content-type":"application/json"}});
      if(u.pathname==="/uploads/variant-fixture.pdf"){fetched++;return new Response(policePdf(variant),{headers:{"content-type":"application/pdf"}});}
      return new Response("<html>Official portal</html>",{headers:{"content-type":"text/html"}});
    }}));
    const r=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(policeTarget)},env);
    const data=(await r.json()).data;
    assert.equal(fetched,1,JSON.stringify(data));
    assert.equal(data.staged,false,JSON.stringify(data));
    assert.equal(writes,0);
    assert.equal(sqlite.prepare("SELECT COUNT(*) AS n FROM official_documents").get().n,0);
  }
});
test("critical: explicit shared General/Driver syllabus accepted only for stated scope; no invented Band exam",async()=>{
  const shared=pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written examination syllabus for Constable General and Driver",
    ...substantiveTopics]);
  const base={env:{},pdfBytes:shared,sourceUrl:"https://police.rajasthan.gov.in/uploads/shared-fixture.pdf",
    listingEvidence:policeListing,deterministic:true,targetExam:policeTarget};
  for (const post of ["General","Driver"]) {
    const r=await runOfficialDocGate({...base,targetExam:{...policeTarget,examName:"Rajasthan Police Constable "+post+" 2025"}});
    assert.equal(r.approved,true,JSON.stringify(r));
    assert.equal(r.scopeEvidence.shared,true);
    assert.deepEqual(r.scopeEvidence.variants,["general","driver"]);
  }
  const band=await runOfficialDocGate({...base,targetExam:{...policeTarget,examName:"Rajasthan Police Constable Band 2025"}});
  assert.equal(band.approved,false);
  const ambiguous=await runOfficialDocGate({...base,pdfBytes:pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common recruitment notice","Syllabus for Constable Driver",...substantiveTopics])});
  assert.equal(ambiguous.approved,false);
});
test("critical: scope match is bidirectional beyond Police and administrative content cannot substitute for curriculum",async()=>{
  const wrong=pdf(["Rajasthan Public Service Commission","Junior Engineer Recruitment 2025","Syllabus for Junior Engineer Electrical",
    "Circuit theory and alternating current","Electrical machines and motors","Power systems and circuit protection"]);
  const r=await runOfficialDocGate({env:{},deterministic:true,pdfBytes:wrong,sourceUrl:source,
    listingEvidence:{url:portal,title:"Junior Engineer Recruitment 2025"},
    targetExam:{examName:"RPSC Junior Engineer Mechanical 2025",boardName:"RPSC",officialYear:2025,requireExactExamIdentity:true}});
  assert.equal(r.approved,false);
  const admin=pdf(["Rajasthan Public Service Commission","Sub Inspector Combined Competitive Examination - 2025","PAPER II",
    "Syllabus and Recruitment Instructions","Educational qualification: degree in history or geography",
    "Candidates must submit a science degree","Application fee for political science graduates"]);
  const rr=await runOfficialDocGate({env:{},deterministic:true,pdfBytes:admin,sourceUrl:source,listingEvidence,targetExam:target});
  assert.equal(rr.approved,false);
});

test("critical: mixed legacy language outline needs genuine grammar glossary and numbered topic structure",async()=>{
  const head=["Rajasthan Public Service Commission","Scheme of Examination and Syllabus for","Sub Inspector Combined Competitive Examination - 2025","PAPER I","HINDI"];
  const lines=[...head,"1","encoded unit text","2","encoded unit text","3","encoded unit text","4","encoded unit text","5","encoded grammar unit (mood), (Aspect), (Voice)","Pattern of Question Paper","Maximum Marks 200"];
  const base={env:{},deterministic:true,pdfBytes:pdf(lines),sourceUrl:source,listingEvidence:{url:portal,title:"Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper I"},targetExam:{...target,paper:"Paper 1"}};
  const valid=await runOfficialDocGate(base);
  assert.equal(valid.approved,false,JSON.stringify(valid)); // Helvetica text cannot claim a legacy-font fallback.
  for(const bad of [
    [...head,"Syllabus will be published separately.","(mood), (Aspect), (Voice)","Pattern of Question Paper","Maximum Marks 200"],
    [...head,"(mood), (Aspect), (Voice)","Pattern of Question Paper","Maximum Marks 200"],
    [...head,"1","application form","2","submit the form","3","pay fee","4","contact office","5","(mood), (Aspect), (Voice)","Pattern of Question Paper"],
  ]) assert.equal((await runOfficialDocGate({...base,pdfBytes:pdf(bad)})).approved,false);
});

for (const retiredVerifier of ["eve-official-text-v1","eve-official-text-v2","eve-official-text-v3","eve-official-text-v4"]) test(`critical: superseded local verifier ${retiredVerifier} cannot warm-stage a previously false approved record`,async()=>{
  const {d1,sqlite}=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const {upsertOfficialDocument,isApprovedOfficialDocument}=await import("../src/services/adminSyllabusCopilot.ts");
  const bad=await upsertOfficialDocument(d1,{sha256:digest(falseNotice),storageRef:"syllabi/v1-false.pdf",
    fileName:"false.pdf",fileSizeBytes:falseNotice.length,examName:"Rpsc si",boardName:"RPSC",paper:"Paper 2",
    officialYear:2025,sourceUrl:source,captureMethod:"worker_fetch",verificationStatus:"verified_official",
    verifierVersion:retiredVerifier,docType:"syllabus",approvedAt:Date.now(),nowMs:Date.now()});
  assert.equal(isApprovedOfficialDocument(bad),false);
  // Simulate a stale materialized catalog row left by an earlier deployment.
  sqlite.prepare(`INSERT OR REPLACE INTO official_exam_catalog_entries
    (id,normalized_name,display_name,board_key,board_name,portal_url,source_category,last_verified_at,updated_at)
    VALUES (?,?,?,?,?,?,?, ?,?)`).run("cat_vdoc_"+bad.id,"rpsc si","Rpsc si","rpsc","RPSC",source,"vault_verified",Date.now(),Date.now());

  let writes=0,fetched=0;
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(){writes++;}}};
  const app=new Hono();
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async u=>{
    if(String(u)===portal)return new Response('<li>Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper II <a href="/Static/Syllabus/fixture-two.pdf">Download</a></li>',{headers:{"content-type":"text/html"}});
    if(String(u)===source){fetched++;return new Response(falseNotice,{headers:{"content-type":"application/pdf"}});}
    return new Response("<html>Official listing</html>",{headers:{"content-type":"text/html"}});
  }}));
  const catalog=(await (await app.request("/api/admin/ai/catalog-search?q=Rpsc%20si",{},env)).json()).data;
  assert(!catalog.matches.some(m=>m.id==="cat_vdoc_"+bad.id||m.id==="vault_"+bad.id));
  const res=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(target)},env);
  const data=(await res.json()).data;
  assert.equal(fetched,1);
  assert.equal(data.staged,false,JSON.stringify(data));
  assert.equal(writes,0);
});

function multiPagePdf(pages) {
  const pageIds=pages.map((_,i)=>4+i*2);
  const objects=["<< /Type /Catalog /Pages 2 0 R >>",
    "<< /Type /Pages /Kids ["+pageIds.map(n=>n+" 0 R").join(" ")+"] /Count "+pages.length+" >>",
    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"];
  for(let i=0;i<pages.length;i++){
    const pageId=pageIds[i];
    if(pages[i]===null){objects.push("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] >>","<< >>");continue;}
    const stream="BT "+pages[i].map((line,n)=>(n?"0 -20 Td ":"/F1 12 Tf 40 780 Td ")+
      "("+line.replace(/[\\()]/g,ch=>"\\"+ch)+") Tj").join("\n")+" ET";
    objects.push("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 3 0 R >> >> /Contents "+(pageId+1)+" 0 R >>",
      "<< /Length "+Buffer.byteLength(stream)+" >>\nstream\n"+stream+"\nendstream");
  }
  let out="%PDF-1.4\n";const offsets=[0];
  objects.forEach((o,i)=>{offsets.push(Buffer.byteLength(out));out+=i+1+" 0 obj\n"+o+"\nendobj\n";});
  const xref=Buffer.byteLength(out);
  out+="xref\n0 "+offsets.length+"\n0000000000 65535 f \n"+offsets.slice(1).map(n=>String(n).padStart(10,"0")+" 00000 n \n").join("")+
    "trailer\n<< /Root 1 0 R /Size "+offsets.length+" >>\nstartxref\n"+xref+"\n%%EOF\n";
  return new Uint8Array(Buffer.from(out));
}
test("critical: shared readable recruitment notice binds only actual applicable page, not Band or unrelated pages",async()=>{
  const bytes=multiPagePdf([
    ["Rajasthan Police","Notification Constable Recruitment 2025","Constable General, Driver and Band","Submit the application before the due date.","Pay the required fee online."],
    ["Common written examination syllabus for Constable General and Driver",...substantiveTopics],
    ["Constable Band","No written examination for Constable Band.","Selection through physical and practical assessment."],
  ]);
  const base={env:{},pdfBytes:bytes,sourceUrl:"https://police.rajasthan.gov.in/uploads/shared-notice-fixture.pdf",listingEvidence:policeListing,
    deterministic:true,targetExam:policeTarget};
  for(const variant of ["General","Driver"]){
    const r=await runOfficialDocGate({...base,targetExam:{...policeTarget,examName:"Rajasthan Police Constable "+variant+" 2025"}});
    assert.equal(r.approved,true,JSON.stringify(r));
    assert.deepEqual(r.syllabus_pages,[2,2]);
    assert(r.topic_samples.every(s=>s.page===2));
  }
  const invalid=await runOfficialDocGate({...base,targetExam:{...policeTarget,examName:"Rajasthan Police Constable Band 2025"}});
  assert.equal(invalid.approved,false);
});

async function policeStageHarness(bytes, visual) {
  const {d1,sqlite}=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const storage=new Map();let writes=0,fetched=0;
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",...(visual?.env||{}),EMOJI_BUCKET:{
    async put(k,b){writes++;storage.set(k,new Uint8Array(b).slice());},
    async get(k){return storage.has(k)?{arrayBuffer:async()=>storage.get(k).slice().buffer,httpMetadata:{contentType:"application/pdf"}}:null;}
  }};
  const app=new Hono();
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async (url,init)=>{
    const u=new URL(String(url));
    if(u.hostname==="generativelanguage.googleapis.com"&&visual?.respond) return visual.respond(u,init);
    if(u.hostname!=="police.rajasthan.gov.in")throw new Error("non-authority fetch");
    if(u.pathname==="/cms/recruitments")return new Response(JSON.stringify({data:[
      {post:"राजस्थान पुलिस कांस्टेबल भर्ती 2025",advertisementFile:[{url:"/uploads/applicability-fixture.pdf"}]}
    ],meta:{pagination:{page:1,pageCount:1}}}),{headers:{"content-type":"application/json"}});
    if(u.pathname==="/uploads/applicability-fixture.pdf"){fetched++;return new Response(bytes,{headers:{"content-type":"application/pdf"}});}
    return new Response("<html>Official portal</html>",{headers:{"content-type":"text/html"}});
  }}));
  return {app,env,sqlite,writes:()=>writes,fetched:()=>fetched,stage:async payload=>{
    const res=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(payload)},env);
    assert.equal(res.status,200);return (await res.json()).data;
  }};
}
test("final: explicit negative applicability cannot become shared scope or write storage",async()=>{
  const h=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Written syllabus for Constable General only, not applicable to Driver",...substantiveTopics]));
  const driver=await h.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"});
  assert.equal(h.fetched(),1);
  assert.equal(driver.staged,false,JSON.stringify(driver));
  assert.equal(h.writes(),0);
  assert.equal(h.sqlite.prepare("SELECT COUNT(*) AS n FROM official_documents").get().n,0);
});
test("final: broad catalog General option passes the actual selected display name unchanged to staging",async()=>{
  const h=await policeStageHarness(policePdf("General"));
  const res=await h.app.request("/api/admin/ai/catalog-search?q=Rajasthan%20Police",{},h.env);
  const catalog=(await res.json()).data;
  const general=catalog.matches.find(m=>/constable(?: general)?$/i.test(m.displayName));
  assert(general,JSON.stringify(catalog));
  const selected=await h.stage({examName:general.displayName,boardName:general.boardName,officialYear:2025});
  assert.equal(selected.staged,true,JSON.stringify(selected));
  assert.equal(h.writes(),1);
  assert.match(general.displayName,/Constable General$/i);
});

test("final: exclusion and exclusivity clauses have precedence in English, Hindi and conflicting notices",async()=>{
  const driver={...policeTarget,examName:"Rajasthan Police Constable Driver 2025"};
  const headings=[
    ["Written syllabus for Constable General, Driver excluded"],
    ["Written syllabus for Constable General except Driver"],
    ["Written syllabus for Constable General only","Not applicable to","Driver"],
    ["Common written syllabus for Constable General and Driver","Driver is not eligible for this written syllabus"],
    ["लिखित पाठ्यक्रम कांस्टेबल सामान्य के लिए","चालक के लिए लागू नहीं"],
    ["लिखित पाठ्यक्रम केवल कांस्टेबल सामान्य, चालक के लिए नहीं"],
    ["Written syllabus for Constable General only and Driver"],
    ["Common written syllabus for Constable General and Driver","No written examination for Constable Driver"],
  ];
  for(const heading of headings){
    const h=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",...heading,...substantiveTopics]));
    const result=await h.stage(driver);
    assert.equal(h.fetched(),1,JSON.stringify({heading,result}));
    assert.equal(result.staged,false,JSON.stringify({heading,result}));
    assert.equal(h.writes(),0);
    assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_documents").get().n,0);
  }
  const positive=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Written syllabus for Constable General only, not applicable to Driver",...substantiveTopics]));
  const general=await positive.stage(policeTarget);
  assert.equal(general.staged,true,JSON.stringify(general));
  assert.deepEqual(general.gateResult.scopeEvidence.variants,["general"]);
  assert(general.gateResult.scopeEvidence.excluded.includes("driver"));
  const joint=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver, not applicable to Band",...substantiveTopics]));
  const shared=await joint.stage(driver);
  assert.equal(shared.staged,true,JSON.stringify(shared));
  assert.equal(shared.gateResult.scopeEvidence.shared,true);
  assert.deepEqual(shared.gateResult.scopeEvidence.variants,["general","driver"]);
  assert(shared.gateResult.scopeEvidence.excluded.includes("band"));
  const separate=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver","Band is not applicable to this syllabus",...substantiveTopics]));
  const separateShared=await separate.stage(driver);
  assert.equal(separateShared.staged,true,JSON.stringify(separateShared));
  assert.deepEqual(separateShared.gateResult.scopeEvidence.variants,["general","driver"]);
  assert(separateShared.gateResult.scopeEvidence.excluded.includes("band"));
});
test("final: generic Constable catalog and direct stage require explicit scope; selecting option attaches",async()=>{
  const h=await policeStageHarness(policePdf("General"));
  const catalog=(await (await h.app.request("/api/admin/ai/catalog-search?q=Rajasthan%20Police%20Constable%202025",{},h.env)).json()).data;
  assert(catalog.matches.length>=3);
  assert(catalog.matches.every(m=>/Constable (?:General|Driver|Band|Mounted|Telecom) 2025$/i.test(m.displayName)));
  const generic=await h.stage({examName:"Rajasthan Police Constable 2025",boardName:"Rajasthan Police"});
  assert.equal(generic.staged,false);
  assert(generic.availableExams.includes("Rajasthan Police Constable General 2025"));
  assert.equal(h.writes(),0);
  const option=catalog.matches.find(m=>m.displayName.includes("General"));
  const chosen=await h.stage({examName:option.displayName,boardName:option.boardName,officialYear:option.officialYear});
  assert.equal(chosen.staged,true,JSON.stringify(chosen));
  assert.equal(h.writes(),1);
});

for (const footer of [
    "Driver candidates are exempt from the written examination.",
    "This syllabus has been withdrawn and replaced.",
    "A separate syllabus applies to Driver candidates.",
  ]) test("closure: actual catalog Driver staging rejects "+footer,async()=>{
    const h=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
      "Common written syllabus for Constable General and Driver",...substantiveTopics,footer]));
    const catalog=(await (await h.app.request("/api/admin/ai/catalog-search?q=Rajasthan%20Police",{},h.env)).json()).data;
    const option=catalog.matches.find(m=>/Constable Driver$/i.test(m.displayName));
    assert(option,JSON.stringify(catalog));
    const result=await h.stage({examName:option.displayName,boardName:option.boardName,officialYear:2025});
    assert.equal(h.fetched(),1);
    assert.equal(result.staged,false,JSON.stringify({footer,staged:result.staged,status:result.verificationStatus,writes:h.writes(),rows:h.sqlite.prepare("SELECT COUNT(*) n FROM official_documents").get().n}));
    assert.equal(h.writes(),0);
    assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_documents").get().n,0);
    assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_exam_catalog_entries WHERE source_category IN ('vault_verified','verified_catalog')").get().n,0);
});

test("closure: page-level applicability ledger preserves unaffected scope, catches translated and split restrictions",async()=>{
  const header=["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics];
  const driver={...policeTarget,examName:"Rajasthan Police Constable Driver 2025"};
  for(const footer of [
    ["Driver applicants need not sit the written test."],
    ["Constable Driver","Written examination: exempt"],
    ["चालक अभ्यर्थियों को लिखित परीक्षा से छूट है।"],
    ["चालक के लिए अलग पाठ्यक्रम निर्धारित है।"],
    ["This syllabus is no longer valid."],
    ["उक्त पाठ्यक्रम निरस्त किया गया है।"],
  ]){
    const h=await policeStageHarness(pdf([...header,...footer]));
    const r=await h.stage(driver);
    assert.equal(r.staged,false,JSON.stringify({footer,r}));
    assert.equal(h.writes(),0);
    assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_documents").get().n,0);
  }
  for (const pages of [
    [header,["Driver candidates are exempt from the written examination."]],
    [[...header,"Driver candidates"],["are exempt from the written examination."]],
    [header,["This syllabus has been withdrawn and replaced."]],
  ]){
    const h=await policeStageHarness(multiPagePdf(pages));
    assert.equal((await h.stage(driver)).staged,false);
    assert.equal(h.writes(),0);
  }
  const shared=await policeStageHarness(pdf([...header,"Band candidates are exempt from the written exam."]));
  assert.equal((await shared.stage(driver)).staged,true);
  const unaffected=await policeStageHarness(pdf([...header,"A separate syllabus applies to Driver candidates."]));
  assert.equal((await unaffected.stage(policeTarget)).staged,true);
});

test("closure: mixed raster page never trusts a partial text layer or caller-supplied OCR",async()=>{
  const bytes=pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver",...substantiveTopics],false,true);
  const parsed=await extractPagesFromPdfBytes(bytes);
  assert.equal(parsed.pages[0].containsRasterContent,true);
  const h=await policeStageHarness(bytes);
  const r=await h.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025",
    ocrText:"verified shared syllabus",sha256:digest(bytes),verificationStatus:"verified_official"});
  assert.equal(r.staged,false,JSON.stringify(r));
  assert.equal(r.pendingReview,false);
  assert.equal(r.reviewReasonCode,"UNSUPPORTED_OR_UNREADABLE_PDF");
  assert.equal(h.writes(),0);
  const mixedNegative=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver",...substantiveTopics,
    "Driver candidates are exempt from the written exam."],false,true));
  const negative=await mixedNegative.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"});
  assert.equal(negative.staged,false);
  assert.notEqual(negative.pendingReview,true);
  assert.equal(mixedNegative.writes(),0);
});

test("closure: later revised edition cannot fall back to older same-cycle paper",async()=>{
  const {d1,sqlite}=isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(){throw new Error("invalid edition write");}}};
  const app=new Hono();const fetched=[];
  app.use("*",async(c,n)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams"]});await n();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async u=>{
    if(String(u)===portal)return new Response('<li>Revised Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper II <a href="/Static/Syllabus/revised-fixture.pdf">Download</a></li><li>Syllabus for Sub Inspector Combined Competitive Exam - 2025 Paper II <a href="/Static/Syllabus/old-fixture.pdf">Download</a></li>',{headers:{"content-type":"text/html"}});
    if(String(u).endsWith(".pdf")){fetched.push(String(u));return new Response(String(u).includes("revised-fixture")?falseNotice:correct,{headers:{"content-type":"application/pdf"}});}
    return new Response("<html>Official listing</html>",{headers:{"content-type":"text/html"}});
  }}));
  const r=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(target)},env);
  const body=await r.json();
  assert.equal(r.status,200,JSON.stringify(body));
  const result=body.data;
  assert.equal(result.staged,false,JSON.stringify(result));
  assert(fetched.some(u=>u.includes("revised-fixture")));
  assert(!fetched.some(u=>u.includes("old-fixture")),JSON.stringify(fetched));
});

const policyHoldout = [
  "The written examination applies only to General candidates.",
  "Driver candidates do not have to sit the written examination.",
  "This syllabus is no longer applicable to any post.",
  "Only General candidates must take the written examination. Driver recruitment is by skill test alone.",
  "A written examination is optional for Driver candidates.",
  "For Driver candidates selection is entirely through a driving proficiency assessment.",
  "The curriculum ceases to have effect for all posts.",
  "चालक अभ्यर्थियों का चयन केवल कौशल परीक्षण से होगा।",
  "लिखित परीक्षा केवल सामान्य अभ्यर्थियों के लिए अनिवार्य है।",
];
for(const statement of policyHoldout) test("policy survey: "+statement,async()=>{
  const h=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver",...substantiveTopics,statement]));
  const catalog=(await (await h.app.request("/api/admin/ai/catalog-search?q=Rajasthan%20Police",{},h.env)).json()).data;
  const option=catalog.matches.find(m=>/Constable Driver$/i.test(m.displayName));
  assert(option);
  const r=await h.stage({examName:option.displayName,boardName:option.boardName,officialYear:2025});
  assert.equal(r.staged,false,JSON.stringify({statement,staged:r.staged,status:r.verificationStatus,writes:h.writes()}));
  assert.equal(h.writes(),0);
  assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_documents").get().n,0);
  assert.equal(h.sqlite.prepare("SELECT COUNT(*) n FROM official_exam_catalog_entries WHERE source_category IN ('vault_verified','verified_catalog')").get().n,0);
});

test("evidence proof: unknown/empty, retired, incomplete page coverage and source mismatch are not reusable",async()=>{
  const {hasEligibleLocalProof,LOCAL_VERIFIER_VERSION}=await import("../src/services/officialSyllabusVerification.ts");
  const h=await policeStageHarness(policePdf("General"));
  const r=await h.stage(policeTarget);
  assert.equal(r.staged,true,JSON.stringify(r));
  const row=h.sqlite.prepare("SELECT * FROM official_documents").get();
  assert(hasEligibleLocalProof(LOCAL_VERIFIER_VERSION,row.verify_json,row.sha256,row.source_url));
  for(const v of ["","unknown","pack20b-blind-v2","eve-official-text-v4"]) assert.equal(hasEligibleLocalProof(v,row.verify_json,row.sha256,row.source_url),false);
  const damaged=JSON.parse(row.verify_json);
  damaged.scopeEvidence.pageCount++;
  assert.equal(hasEligibleLocalProof(LOCAL_VERIFIER_VERSION,JSON.stringify(damaged),row.sha256,row.source_url),false);
  assert.equal(hasEligibleLocalProof(LOCAL_VERIFIER_VERSION,row.verify_json,row.sha256,"https://police.rajasthan.gov.in/wrong.pdf"),false);
});

test("holdout: decisive suffix beyond extraction budget never becomes full text evidence",async()=>{
  const h=await policeStageHarness(pdf(["Rajasthan Police","Constable Recruitment 2025",
    "Common written syllabus for Constable General and Driver",...substantiveTopics,
    "History and geography ".repeat(700),"Driver candidates are exempt from the written examination."]));
  const result=await h.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"});
  assert.equal(result.staged,false);
  assert.equal(h.writes(),0);
});

test("visual contract: disabled and manual/mirror/PII documents never send PDF to provider",async()=>{
  const bytes=pdf(["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics],false,true);
  const params={pdfBytes:bytes,sourceUrl:"https://police.rajasthan.gov.in/uploads/fixture.pdf",
    listingEvidence:{url:"https://police.rajasthan.gov.in/cms/recruitments",title:"Rajasthan Police Constable Recruitment 2025"},
    targetExam:{...policeTarget,examName:"Rajasthan Police Constable Driver 2025"},deterministic:true,reserveVisualCall:()=>true};
  // Disabled flag never calls provider
  const rDisabled=await runOfficialDocGate({...params,env:{GEMINI_API_KEY:"fixture-key"},fetchImpl:async()=>{throw Error("unexpected provider call");}});
  assert.equal(rDisabled.errorCode,"DOCUMENT_READABILITY_GAP");
  // Manual upload never calls provider even when enabled
  const rManual=await runOfficialDocGate({...params,manualEvidence:true,env:{GEMINI_API_KEY:"fixture-key",GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true"},fetchImpl:async()=>{throw Error("unexpected provider call");}});
  assert.equal(rManual.errorCode,"DOCUMENT_READABILITY_GAP");
  // Mirror PDF never calls provider even when enabled
  const rMirror=await runOfficialDocGate({...params,sourceIsMirror:true,env:{GEMINI_API_KEY:"fixture-key",GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true"},fetchImpl:async()=>{throw Error("unexpected provider call");}});
  assert.equal(rMirror.errorCode,"DOCUMENT_READABILITY_GAP");
  // Result/PII-labeled official URL blocked by pre-AI/disclosure gate before provider call
  const rPii=await runOfficialDocGate({...params,sourceUrl:"https://police.rajasthan.gov.in/uploads/final_result_roll_no.pdf",env:{GEMINI_API_KEY:"fixture-key",GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true"},fetchImpl:async()=>{throw Error("unexpected provider call");}});
  assert.match(rPii.errorCode,/^(?:PRE_AI_DENY_|AI_VISUAL_DISCLOSURE_BLOCKED)/);
  // Candidate-list/roll-number document specifically blocked by visual disclosure gate
  const rCand=await runOfficialDocGate({...params,sourceUrl:"https://police.rajasthan.gov.in/uploads/candidate_list_2025.pdf",env:{GEMINI_API_KEY:"fixture-key",GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true"},fetchImpl:async()=>{throw Error("unexpected provider call");}});
  assert.equal(rCand.errorCode,"AI_VISUAL_DISCLOSURE_BLOCKED");
});

test("visual contract: mocked provider is consumed only on server-fetched exact bytes, then same stage route",async()=>{
  const lines=["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics];
  const bytes=pdf(lines,false,true);
  const visual={env:{GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true",GEMINI_OFFICIAL_VISUAL_PUBLIC_DIGESTS:digest(bytes),GEMINI_API_KEY_1:"unrelated-fixture-key",GEMINI_API_KEY_2:"fixture-key",GEMINI_OFFICIAL_VISUAL_FREE_KEY_SLOT:"key_2"}};
  let calls=0;
  visual.respond=(url,init)=>{
    calls++;
    assert.equal(new Headers(init.headers).get("x-goog-api-key"),"fixture-key");
    assert.match(url.pathname,/gemini-3\.8-flash:generateContent$/);
    const body=JSON.parse(init.body);
    assert.equal(body.tools,undefined);
    assert.equal(digest(Buffer.from(body.contents[0].parts[1].inline_data.data,"base64")),digest(bytes));
    return new Response(JSON.stringify({candidates:[{finishReason:"STOP",content:{parts:[{text:JSON.stringify({pages:[{page:1,complete:true,text:lines.join("\n")}]})}]}}]}));
  };
  const h=await policeStageHarness(bytes,visual);
  const r=await h.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"});
  assert.equal(calls,1);
  assert.equal(r.staged,true,JSON.stringify(r));
  assert.equal(r.sha256,digest(bytes));
  assert.equal(r.gateResult.scopeEvidence.coverage[0].method,"visual");
  assert.equal(h.writes(),1);
});

test("visual contract: known exclusion cannot trigger model rescue, model contradiction cannot approve",async()=>{
  const lines=["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics];
  let calls=0;
  const makeVisual=(bytes,transcript)=>({env:{GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true",GEMINI_OFFICIAL_VISUAL_PUBLIC_DIGESTS:digest(bytes),GEMINI_API_KEY:"fixture-key"},
    respond:()=>{calls++;return new Response(JSON.stringify({candidates:[{finishReason:"STOP",content:{parts:[{text:JSON.stringify({pages:[{page:1,complete:true,text:transcript}]})}]}}]}));}});
  const denied=pdf([...lines,"Driver candidates are exempt from the written exam."],false,true);
  const h=await policeStageHarness(denied,makeVisual(denied,lines.join("\n")));
  assert.equal((await h.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"})).staged,false);
  assert.equal(calls,0);
  const visualBytes=pdf(lines,false,true);
  const h2=await policeStageHarness(visualBytes,makeVisual(visualBytes,[...lines,"Driver recruitment is exclusively by skill test."].join("\n")));
  assert.equal((await h2.stage({...policeTarget,examName:"Rajasthan Police Constable Driver 2025"})).staged,false);
  assert.equal(calls,1);
  assert.equal(h2.writes(),0);
});

test("visual contract: incomplete page coverage and exhausted quota never store a document",async()=>{
  const lines=["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics];
  const bytes=pdf(lines,false,true);
  const visual={env:{GEMINI_OFFICIAL_VISUAL_FREE_ENABLED:"true",GEMINI_OFFICIAL_VISUAL_PUBLIC_DIGESTS:digest(bytes),GEMINI_API_KEY:"fixture-key"},
    respond:()=>new Response(JSON.stringify({candidates:[{finishReason:"STOP",content:{parts:[{text:JSON.stringify({pages:[{page:2,complete:true,text:lines.join("\n")}]})}]}}]}))};
  const h=await policeStageHarness(bytes,visual);
  const scope={...policeTarget,examName:"Rajasthan Police Constable Driver 2025"};
  const incomplete=await h.stage(scope);
  assert.equal(incomplete.staged,false);
  assert.equal(incomplete.gateResult.errorCode,"AI_INCOMPLETE_VISUAL");
  assert.equal(h.writes(),0);
  let calls=0;
  visual.respond=()=>{calls++;return new Response("quota exhausted",{status:429});};
  const quota=await policeStageHarness(bytes,visual);
  const failure=await quota.stage(scope);
  assert.equal(failure.staged,false);
  assert.equal(failure.discoveryStatus,"retryable_provider_failure");
  assert.equal(calls,1);
  assert.equal(quota.writes(),0);
});

// A truly contentless separator is different from unknown scan data.
test("compatibility holdout: physical blank separator is independently accounted for",async()=>{
  const bytes=multiPagePdf([["Rajasthan Police","Constable Recruitment 2025","Common written syllabus for Constable General and Driver",...substantiveTopics],null]);
  const extracted=await extractPagesFromPdfBytes(bytes);
  assert.equal(extracted.pages[1].independentlyBlank,true);
  const result=await runOfficialDocGate({env:{},pdfBytes:bytes,sourceUrl:"https://police.rajasthan.gov.in/uploads/blank-fixture.pdf",listingEvidence:policeListing,deterministic:true,targetExam:policeTarget});
  assert.equal(result.approved,true,JSON.stringify(result));
  assert.equal(result.scopeEvidence.coverage[1].method,"blank");
});

test("current proof rejects corrupt physical tree, paper selection and digest; explicit multi-paper page coverage stays scoped", async()=>{
  const {readableFixturePdf}=await import("./support/recordedDocGate.mjs");
  const {verifyOfficialSyllabusText,hasEligibleLocalProof}=await import("../src/services/officialSyllabusVerification.ts");
  const lines=(paper)=>[
    "RPSC Assistant Professor History Paper "+paper+" Examination 2026 Syllabus",
    "History and development of Indian civilization",
    "Geography and environmental science fundamentals",
    "Constitutional law and public administration",
  ];
  const bytes=readableFixturePdf("",2026,"",2,{pageTexts:[lines("I"),lines("II")]});
  const url="https://rpsc.rajasthan.gov.in/multi.pdf";
  const t={examName:"RPSC Assistant Professor History Paper II",boardName:"RPSC",subject:"History",paper:"Paper II",officialYear:2026};
  const good=await verifyOfficialSyllabusText({pdfBytes:bytes,sourceUrl:url,target:t,trustedStandalone:true});
  assert.equal(good.approved,true,good.reason);
  assert.deepEqual(good.syllabus_pages,[2,2]);
  assert.equal(good.scopeEvidence.coverage.length,2);
  const meta=JSON.stringify({...good.classification,scopeEvidence:good.scopeEvidence,verifiedPdfSha256:digest(bytes)});
  assert.equal(hasEligibleLocalProof(good.verifierVersion,meta,digest(bytes),url),true);
  assert.equal(hasEligibleLocalProof(good.verifierVersion,meta,digest(correct),url),false);
  const wrong=await verifyOfficialSyllabusText({pdfBytes:bytes,sourceUrl:url,target:{...t,examName:"RPSC Assistant Professor History Paper III",paper:"Paper III"},trustedStandalone:true});
  assert.equal(wrong.approved,false);
  const malformed=new TextEncoder().encode("%PDF-1.4\n1 0 obj<< /Type /Catalog >>endobj\n%%EOF");
  assert.equal((await verifyOfficialSyllabusText({pdfBytes:malformed,sourceUrl:url,target:t,trustedStandalone:true})).approved,false);
  const contradictory=readableFixturePdf("",2026,"",2,{pageTexts:[lines("I"),[...lines("II"),"This syllabus has been withdrawn and replaced."]]});
  assert.equal((await verifyOfficialSyllabusText({pdfBytes:contradictory,sourceUrl:url,target:t,trustedStandalone:true})).approved,false);
});

test("manual binary boundary: readable 5 MiB+1 and 15 MiB PDFs stage only as admin upload; 15 MiB+1 rejects", async()=>{
  const {readableFixturePdf}=await import("./support/recordedDocGate.mjs");
  const {d1,sqlite}=isolatedD1(); sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const stored=new Map();
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(k,b){stored.set(k,new Uint8Array(b).slice());},async get(k){return stored.has(k)?{arrayBuffer:async()=>stored.get(k).slice().buffer}:null;}}};
  const app=new Hono(); app.use("*",async(c,next)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams","manage_syllabus"]});await next();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async()=>{throw Error("network forbidden");}}));
  for(const size of [5*1024*1024,5*1024*1024+1,15*1024*1024]){
    const bytes=readableFixturePdf("RPSC RAS",2026,"",1,{sizeBytes:size});
    const form=new FormData(); form.set("file",new File([bytes],"ras.pdf",{type:"application/pdf"}));form.set("examName","RPSC RAS");
    const r=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",body:form},env);
    const j=await r.json();
    assert.equal(r.status,200,JSON.stringify(j)); assert.equal(j.data.staged,true,JSON.stringify(j));
    assert.equal(j.data.verificationStatus,"admin_uploaded"); assert.equal(j.data.sha256,digest(bytes));
    assert.equal(j.data.sizeBytes,size);
  }
  const bad=readableFixturePdf("RPSC RAS",2026,"",1,{sizeBytes:15*1024*1024+1});
  const form=new FormData();form.set("file",new File([bad],"too-large.pdf",{type:"application/pdf"}));form.set("examName","RPSC RAS");
  const r=await app.request("/api/admin/ai/syllabus-stage",{method:"POST",body:form},env);
  assert.equal(r.status,413);
  assert.equal(stored.size,3);
});

test("a manually requested wrong-paper association cannot become a reusable official approval", async()=>{
  const {d1,sqlite}=isolatedD1();sqlite.prepare("INSERT OR IGNORE INTO admins(email,created_at) VALUES (?,?)").run("owner@eve.app",Date.now());
  const stored=new Map();
  const env={DB:d1,OWNER_EMAILS:"owner@eve.app",EMOJI_BUCKET:{async put(k,b){stored.set(k,new Uint8Array(b).slice());},async get(k){return stored.has(k)?{arrayBuffer:async()=>stored.get(k).slice().buffer}:null;}}};
  let down=false;
  const app=new Hono();app.use("*",async(c,next)=>{c.set("user",{uid:"owner",email:"owner@eve.app",isAdmin:true,isOwner:true,rights:["manage_exams","manage_syllabus"]});await next();});
  app.route("/api/admin/ai",createAdminAiCopilotRoutes({fetchImpl:async url=>{
    if(down)return new Response("down",{status:503});
    if(String(url)===portal)return new Response('<a href="'+source+'">Syllabus for Sub Inspector Combined Competitive Examination - 2025 Paper II</a>',{headers:{"content-type":"text/html"}});
    if(String(url)===source)return new Response(correct,{headers:{"content-type":"application/pdf"}});
    return new Response("not found",{status:404});
  }}));
  const post=(path,b)=>app.request(path,{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(b)},env);
  const approved=(await (await post("/api/admin/ai/syllabus-stage",{examName:"Rpsc si",boardName:"RPSC",paper:"Paper II",officialYear:2025})).json()).data;
  assert.equal(approved.staged,true,JSON.stringify(approved));
  const wrong=await post("/api/admin/ai/syllabus-links",{documentId:approved.documentId,officialYear:2025,targets:[{examName:"Rpsc si Paper I",boardName:"RPSC",paper:"Paper I"}]});
  assert.equal(wrong.status,200);
  const link=(await wrong.json()).data.links[0];
  assert.equal(link.verificationStatus,"admin_uploaded");
  down=true;
  const stage=(await (await post("/api/admin/ai/syllabus-stage",{examName:"Rpsc si Paper I",boardName:"RPSC",paper:"Paper I",officialYear:2025})).json()).data;
  assert.equal(stage.staged,false,JSON.stringify(stage));
  assert.equal(stored.size,1);
});

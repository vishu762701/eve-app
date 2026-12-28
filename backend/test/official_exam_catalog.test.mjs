import {readableFixturePdf,currentFixtureProof} from "./support/recordedDocGate.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import {
  buildSafeDiscoveryTrace,
  classifyCandidateRole,
  classifyDistinctDiscoveryFailure,
  isVaultDocEligibleForVerifiedCatalog,
  normalizeCatalogQuery,
  resolveMatchingAuthorities,
  searchOfficialExamCatalogLocal,
  syncCatalogEligibilityForDocument,
} from "../src/services/officialExamCatalog.ts";
import { OFFICIAL_BOARD_ADAPTERS } from "../src/services/officialBoardAdapters.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

test("R2/R9: covers all 11 named adapters plus 3 unrelated non-adapter authorities (UPPSC, MPSC, TNPSC)", () => {
  const namedIds = OFFICIAL_BOARD_ADAPTERS.filter((a) => a.id !== "generic_official").map((a) => a.id);
  assert.equal(namedIds.length, 11);
  for (const probe of [
    "RPSC RAS",
    "RSSB Patwari",
    "Rajasthan Police Constable",
    "UPSC CSE",
    "SSC CGL",
    "NTA NEET",
    "NMC UG",
    "RRB NTPC",
    "IBPS PO",
    "SBI Clerk",
    "REET RBSE",
  ]) {
    assert.ok(resolveMatchingAuthorities(probe).length >= 1, `Expected match for ${probe}`);
  }
  // 3 unrelated non-adapter authorities:
  for (const [q, expectedKey] of [
    ["UPPSC PCS 2026", "uppsc"],
    ["MPSC Rajyaseva", "mpsc"],
    ["TNPSC Group 2", "tnpsc"],
  ]) {
    const hits = resolveMatchingAuthorities(q);
    assert.ok(hits.some((h) => h.boardKey === expectedKey), `Expected non-adapter authority ${expectedKey} for ${q}`);
  }
  // Hindi & Devanagari digits normalization
  assert.equal(normalizeCatalogQuery("राजस्थान २०२५ (पेपर-१)"), "राजस्थान 2025 पेपर 1");
});

test("R6: classifies homepages/listings as discovery seeds and rejects /static/result/ before fetch budget", () => {
  assert.equal(classifyCandidateRole("https://rpsc.rajasthan.gov.in/"), "discovery_seed_homepage");
  assert.equal(classifyCandidateRole("https://rpsc.rajasthan.gov.in/syllabus"), "discovery_seed_listing");
  assert.equal(
    classifyCandidateRole("https://rpsc.rajasthan.gov.in/Static/Result/12345.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://ssc.gov.in/api/answer-key/2025.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2025.pdf"),
    "direct_pdf"
  );
  assert.equal(
    classifyCandidateRole("https://upsc.gov.in/download?doc=syllabus_2025"),
    "extensionless_pdf_candidate"
  );
  assert.equal(classifyCandidateRole("https://evil.example.com/syllabus.pdf"), "rejected_untrusted_host");
});

test("R1/R6: safe discovery trace redacts secrets/raw queries/PII and distinguishes failure categories", () => {
  const trace = buildSafeDiscoveryTrace({
    stage: "official_discovery",
    elapsedMs: 142.8,
    candidateCount: 4,
    rejectedCount: 2,
    sourceCategory: "adapter_listing",
    outcome: "needs_scope",
    workerVersion: "cd1da0c",
  });
  assert.deepEqual(Object.keys(trace).sort(), [
    "candidateCount",
    "elapsedMs",
    "outcome",
    "rejectedCount",
    "sourceCategory",
    "stage",
    "workerVersion",
  ]);
  assert.equal(classifyDistinctDiscoveryFailure({ httpStatus: 403 }), "auth_denied");
  assert.equal(classifyDistinctDiscoveryFailure({ httpStatus: 429 }), "quota_exceeded");
  assert.equal(classifyDistinctDiscoveryFailure({ errorCode: "STORAGE_UNAVAILABLE" }), "storage_error");
  assert.equal(classifyDistinctDiscoveryFailure({ errorCode: "VERIFIER_OUTAGE" }), "verifier_outage");
  assert.equal(classifyDistinctDiscoveryFailure({ errorCode: "AI_NOT_CONFIGURED" }), "ai_unavailable");
  assert.equal(classifyDistinctDiscoveryFailure({ httpStatus: 503 }), "portal_unavailable");
  assert.equal(classifyDistinctDiscoveryFailure({}), "no_syllabus_published");
});

test("R2/R3: local nationwide catalog search resolves dynamic offerings without AI or D1 writes", async () => {
  const { d1 } = isolatedD1();
  await d1
    .prepare(
      `INSERT INTO official_exam_catalog_entries (
         id, normalized_name, display_name, aliases_json, board_key, board_name,
         state_code, category, portal_url, listing_url, official_year, source_category, last_verified_at, updated_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'admin_curated', ?, ?)`
    )
    .bind(
      "cat_tnpsc_g2",
      "tnpsc group 2",
      "TNPSC Group 2 & 2A Combined Civil Services",
      JSON.stringify(["tnpsc ccse ii", "group ii"]),
      "tnpsc",
      "TNPSC",
      "TN",
      "State PSC",
      "https://tnpsc.gov.in/",
      "https://tnpsc.gov.in/",
      2026,
      Date.now(),
      Date.now()
    )
    .run();

  const res = await searchOfficialExamCatalogLocal(d1, "TNPSC Group 2", 10);
  assert.ok(res.elapsedMs < 1000, `Catalog search took ${res.elapsedMs}ms (>1s target)`);
  assert.ok(res.matches.some((m) => m.id === "cat_tnpsc_g2"));
  assert.ok(res.matches.some((m) => m.boardKey === "tnpsc"));
});

test("EVE-P3-4A R1/R3: HSSC and JSSC never collide with SSC; Hindi/regional/encoded deny-list enforced", () => {
  const hssc = resolveMatchingAuthorities("HSSC Group C");
  const jssc = resolveMatchingAuthorities("JSSC CGL");
  assert.ok(hssc.some((h) => h.boardKey === "hssc"));
  assert.ok(!hssc.some((h) => h.boardKey === "ssc"), "HSSC must never match SSC");
  assert.ok(jssc.some((h) => h.boardKey === "jssc"));
  assert.ok(!jssc.some((h) => h.boardKey === "ssc"), "JSSC must never match SSC");
  const hsscHi = resolveMatchingAuthorities("हरियाणा कर्मचारी चयन आयोग");
  const jsscHi = resolveMatchingAuthorities("झारखंड कर्मचारी चयन आयोग");
  assert.ok(hsscHi.some((h) => h.boardKey === "hssc"));
  assert.ok(!hsscHi.some((h) => h.boardKey === "ssc"), "Hindi HSSC must never match SSC");
  assert.ok(jsscHi.some((h) => h.boardKey === "jssc"));
  assert.ok(!jsscHi.some((h) => h.boardKey === "ssc"), "Hindi JSSC must never match SSC");
  assert.ok(resolveMatchingAuthorities("தமிழ்நாடு அரசுப் பணியாளர் தேர்வாணையம்").some((h) => h.boardKey === "tnpsc"));
  assert.ok(resolveMatchingAuthorities("ಕರ್ನಾಟಕ ಲೋಕಸೇವಾ ಆಯೋಗ").some((h) => h.boardKey === "kpsc"));
  assert.ok(resolveMatchingAuthorities("ગુજરાત જાહેર સેવા આયોગ").some((h) => h.boardKey === "gpsc"));
  assert.equal(
    classifyCandidateRole("https://rpsc.rajasthan.gov.in/Static/PressNotes/notice_2026.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://rpsc.rajasthan.gov.in/Static/PressNotes_2026.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://tnpsc.gov.in/press%20release/exam_notice.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://ssc.gov.in/result_2026.pdf"),
    "rejected_non_syllabus"
  );
  assert.equal(
    classifyCandidateRole("https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf"),
    "direct_pdf"
  );
});

test("EVE-P3-4A R1: syncCatalogEligibilityForDocument enforces strict provenance, refresh, and loss of eligibility", async () => {
  const { d1 } = isolatedD1();
  const now = Date.now();
  const insertDoc = async (doc) => {
    const proof=await currentFixtureProof(readableFixturePdf(doc.examName,doc.year,doc.id,2),{heading:doc.examName,sourceUrl:doc.sourceUrl,year:doc.year});
    await d1
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes,
           vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, department, subject, paper, created_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'worker_fetch', ?, '1-2', 'syl.pdf', 1024, '', '', ?, ?, ?, ?, ?, ?, '', ?, '', '', '', ?, ?)`
      )
      .bind(
        doc.id,
        proof.sha256,
        doc.boardName,
        doc.examKey,
        doc.examName,
        doc.year,
        doc.sourceUrl,
        "tnpsc.gov.in",
        doc.verStatus,
        `tg:${doc.id}`,
        doc.docType,
        proof.verifyJson,proof.verifierVersion,
        doc.approvedAt,
        doc.revokedAt,
        doc.isLatest,
        now,
        now
      )
      .run();
    return await syncCatalogEligibilityForDocument(d1, doc.id, now);
  };

  // 1) Verified, approved, latest, allowlisted syllabus -> eligible vault_verified
  const s1 = await insertDoc({
    id: "odoc_hssc_1",
    sha: "a".repeat(64),
    boardName: "HSSC",
    examKey: "hssc group c",
    examName: "HSSC Group C CET 2026",
    year: 2026,
    sourceUrl: "https://hssc.gov.in/syllabus/group_c_2026.pdf",
    verStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now,
    revokedAt: null,
    isLatest: 1,
  });
  assert.equal(s1.eligible, true);

  // 2) Admin-uploaded doc -> MUST NOT enter vault_verified
  const s2 = await insertDoc({
    id: "odoc_upload_1",
    sha: "b".repeat(64),
    boardName: "HSSC",
    examKey: "hssc group d",
    examName: "HSSC Group D Upload",
    year: 2026,
    sourceUrl: "https://hssc.gov.in/syllabus/group_d.pdf",
    verStatus: "admin_uploaded",
    docType: "syllabus",
    approvedAt: now,
    revokedAt: null,
    isLatest: 1,
  });
  assert.equal(s2.eligible, false);

  // 3) Unverified mirror / non-allowlisted host -> MUST NOT enter vault_verified
  assert.equal(
    isVaultDocEligibleForVerifiedCatalog({
      verification_status: "verified_official",
      approved_at: now,
      revoked_at: null,
      is_latest: 1,
      doc_type: "syllabus",
      source_url: "https://doc.sarkariresults.org.in/syllabus.pdf",
    }),
    false
  );

  // Search HSSC Group C (with Devanagari digit २०२६) -> finds odoc_hssc_1, NEVER upload, NEVER SSC
  const hit = await searchOfficialExamCatalogLocal(d1, "HSSC Group C २०२६", 10);
  assert.ok(hit.matches.some((m) => m.id === "cat_vdoc_odoc_hssc_1" && m.sourceCategory === "vault_verified"));
  assert.ok(!hit.matches.some((m) => m.displayName.includes("Upload")));
  assert.ok(!hit.authorities.some((a) => a.boardKey === "ssc"));

  // Verify zero writes during search read by counting rows before/after
  const beforeCnt = await d1.prepare("SELECT COUNT(*) AS c FROM official_exam_catalog_entries").first();
  await searchOfficialExamCatalogLocal(d1, "HSSC Group C", 10);
  const afterCnt = await d1.prepare("SELECT COUNT(*) AS c FROM official_exam_catalog_entries").first();
  assert.equal(afterCnt.c, beforeCnt.c);

  // Loss of eligibility: revoke odoc_hssc_1 -> immediately removed from catalog & token index!
  await d1
    .prepare("UPDATE official_documents SET revoked_at = ?, is_latest = 0 WHERE id = 'odoc_hssc_1'")
    .bind(now + 1000)
    .run();
  const sRev = await syncCatalogEligibilityForDocument(d1, "odoc_hssc_1", now + 1000);
  assert.equal(sRev.eligible, false);
  const afterRev = await searchOfficialExamCatalogLocal(d1, "HSSC Group C", 10);
  assert.ok(!afterRev.matches.some((m) => m.id === "cat_vdoc_odoc_hssc_1"));
});

test("EVE-P3-4A R1: separates Group C/D, Group 2/2A/20, Paper I/II, tokens >4, older row after 75 newer rows, aliases & middle word", async () => {
  const { d1 } = isolatedD1();
  const now = 1_760_000_000_000;
  const insertCat = async (id, name, boardKey, boardName, stateCode, aliases, year, ts, portalUrl = "") => {
    await d1
      .prepare(
        `INSERT INTO official_exam_catalog_entries (
           id, normalized_name, display_name, aliases_json, board_key, board_name,
           state_code, category, portal_url, listing_url, official_year,
           source_category, last_verified_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, 'admin_curated', ?, ?)`
      )
      .bind(id, normalizeCatalogQuery(name), name, JSON.stringify(aliases), boardKey, boardName, stateCode, portalUrl, portalUrl, year, ts, ts)
      .run();
  };

  await insertCat("c_hssc_c", "HSSC Group C Exam 2026", "hssc", "HSSC", "HR", ["हरियाणा ग्रुप सी"], 2026, now);
  await insertCat("c_hssc_d", "HSSC Group D Exam 2026", "hssc", "HSSC", "HR", ["हरियाणा ग्रुप डी"], 2026, now);
  await insertCat("c_tn_2", "TNPSC Combined Civil Services Group 2 Paper 2 2026", "tnpsc", "TNPSC", "TN", ["tnpsc group ii"], 2026, now);
  await insertCat("c_tn_2_p1", "TNPSC Combined Civil Services Group 2 Paper 1 2026", "tnpsc", "TNPSC", "TN", ["tnpsc group ii paper i"], 2026, now);
  await insertCat("c_tn_2a", "TNPSC Combined Civil Services Group 2A 2026", "tnpsc", "TNPSC", "TN", ["tnpsc group iia"], 2026, now);
  await insertCat("c_tn_20", "TNPSC Group 20 Special Test 2026", "tnpsc", "TNPSC", "TN", [], 2026, now);

  // Add 75 newer unrelated RPSC rows above an older unique target row
  await insertCat("c_rpsc_old_target", "RPSC Unique Archaeology Officer 2021", "rpsc", "RPSC", "RJ", ["पुरातत्व अधिकारी"], 2021, now - 100_000);
  for (let i = 0; i < 75; i++) {
    await insertCat(`c_rpsc_noise_${i}`, `RPSC Unrelated Clerk Post ${i}`, "rpsc", "RPSC", "RJ", [], 2026, now + 1000 + i);
  }

  // 1) Group C vs D separation (single-letter identity preserved!)
  const grpC = await searchOfficialExamCatalogLocal(d1, "HSSC Group C", 10);
  assert.equal(grpC.matches[0].id, "c_hssc_c");
  assert.ok(!grpC.matches.some((m) => m.id === "c_hssc_d"));
  const grpD = await searchOfficialExamCatalogLocal(d1, "HSSC Group D", 10);
  assert.equal(grpD.matches[0].id, "c_hssc_d");
  assert.ok(!grpD.matches.some((m) => m.id === "c_hssc_c"));

  // 2) Numeric prefix collision prevention: Group 2 MUST NOT match Group 2A or Group 20
  const grp2 = await searchOfficialExamCatalogLocal(d1, "TNPSC Group 2", 10);
  assert.ok(grp2.matches.some((m) => m.id === "c_tn_2"));
  assert.ok(grp2.matches.some((m) => m.id === "c_tn_2_p1"));
  assert.ok(!grp2.matches.some((m) => m.id === "c_tn_2a"));
  assert.ok(!grp2.matches.some((m) => m.id === "c_tn_20"));

  // 3) Decisive tokens beyond 4 longest words (Paper 2 vs Paper 1)
  const p2 = await searchOfficialExamCatalogLocal(d1, "TNPSC Combined Civil Services Group 2 Paper 2 2026", 10);
  assert.equal(p2.matches[0].id, "c_tn_2");
  assert.ok(!p2.matches.some((m) => m.id === "c_tn_2_p1"));

  // 4) Recall unique older row after 75 newer unrelated rows from same board
  const older = await searchOfficialExamCatalogLocal(d1, "RPSC Archaeology Officer 2021", 10);
  assert.equal(older.matches[0].id, "c_rpsc_old_target");

  // 5) Middle-word search & Hindi alias search (no board token in query)
  const midWord = await searchOfficialExamCatalogLocal(d1, "Archaeology Officer", 10);
  assert.ok(midWord.matches.some((m) => m.id === "c_rpsc_old_target"));
  const hindiAlias = await searchOfficialExamCatalogLocal(d1, "पुरातत्व अधिकारी", 10);
  assert.ok(hindiAlias.matches.some((m) => m.id === "c_rpsc_old_target"));
});

test("EVE-P3-4A R4: revalidates cat_vdoc_* against live official_documents even after failed catalog sync, zero read writes, and throws real D1 errors", async () => {
  const { d1 } = isolatedD1();
  const now = 1_760_000_100_000;

  const proof=await currentFixtureProof(readableFixturePdf('TNPSC Group 2',2026,'stale sync',5),{heading:'TNPSC Group 2',sourceUrl:'https://www.tnpsc.gov.in/static_pdf/syllabus/g2.pdf'});
  await d1
    .prepare(
      `INSERT INTO official_documents (
         id, sha256, board_name, exam_key, exam_name, official_year,
         source_url, source_host, capture_method, verification_status,
         syllabus_page_range, file_name, file_size_bytes,
         vault_file_id, vault_message_id, storage_ref,
         doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
         is_latest, edition_label, department, subject, paper, created_at, updated_at
       ) VALUES ('odoc_stale_sync', ?, 'TNPSC', 'tnpsc_group_2', 'TNPSC Group 2', 2026,
                 'https://www.tnpsc.gov.in/static_pdf/syllabus/g2.pdf', 'www.tnpsc.gov.in',
                 'worker_fetch', 'verified_official', '1-5', 'g2.pdf', 1000, '', '', 'tg:s:1',
                 'syllabus', ?, ?, ?, NULL, '', 1, '2026', '', '', '', ?, ?)`
    )
    .bind(proof.sha256,proof.verifyJson,proof.verifierVersion,now, now, now)
    .run();
  await syncCatalogEligibilityForDocument(d1, "odoc_stale_sync", now);

  // Confirm visible when valid
  let writeCount = 0;
  const origPrepare = d1.prepare.bind(d1);
  const countingDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    prepare(sql) {
      if (/^\s*(INSERT|UPDATE|DELETE|REPLACE)\b/i.test(sql)) writeCount++;
      return origPrepare(sql);
    },
  });
  const liveHit = await searchOfficialExamCatalogLocal(countingDb, "TNPSC Group 2", 10);
  assert.ok(liveHit.matches.some((m) => m.id === "cat_vdoc_odoc_stale_sync" && m.sourceCategory === "vault_verified"));
  assert.equal(writeCount, 0, "searchOfficialExamCatalogLocal MUST execute 0 D1 writes!");

  // Simulate revoked doc where catalog sync FAILED (stale cat_vdoc_* row still exists in catalog table!)
  await d1
    .prepare("UPDATE official_documents SET revoked_at = ?, verification_status = 'admin_uploaded' WHERE id = 'odoc_stale_sync'")
    .bind(now + 500)
    .run();
  const afterRevokeWithoutSync = await searchOfficialExamCatalogLocal(countingDb, "TNPSC Group 2", 10);
  assert.ok(!afterRevokeWithoutSync.matches.some((m) => m.id === "cat_vdoc_odoc_stale_sync"));
  assert.ok(!afterRevokeWithoutSync.matches.some((m) => m.id === "vault_odoc_stale_sync"));
  assert.equal(writeCount, 0, "Revalidation on read MUST NOT trigger D1 writes!");

  // Real D1 error (not 'no such table') MUST propagate instead of silently returning empty!
  const brokenDb = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    prepare() {
      return {
        bind() { return this; },
        async all() { throw new Error("SQLITE_IOERR: disk I/O error"); },
        async first() { throw new Error("SQLITE_IOERR: disk I/O error"); },
      };
    },
  });
  await assert.rejects(
    () => searchOfficialExamCatalogLocal(brokenDb, "TNPSC Group 2", 10),
    /SQLITE_IOERR/
  );
});

test("EVE-P3-4A R1 audit: avoids D1 100-bind limit on >100 cat_vdoc_* rows & recalls exact older match behind 260 newer matching rows", async () => {
  const { d1 } = isolatedD1();
  const now = 1_760_000_200_000;

  for (let i = 0; i < 110; i++) {
    const docId = `odoc_100b_${i}`;
    const proof=await currentFixtureProof(readableFixturePdf(`RPSC Lecturer Post ${i}`,2026,docId,2),{heading:`RPSC Lecturer Post ${i}`,sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/x.pdf"});
    await d1
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes,
           vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, edition_label, department, subject, paper, created_at, updated_at
         ) VALUES (?, ?, 'RPSC', 'rpsc_lec', ?, 2026,
                   'https://rpsc.rajasthan.gov.in/Static/Syllabus/x.pdf', 'rpsc.rajasthan.gov.in',
                   'worker_fetch', 'verified_official', '1-2', 'x.pdf', 1000, '', '', ?,
                   'syllabus', ?, ?, ?, NULL, '', 1, '2026', '', '', '', ?, ?)`
      )
      .bind(docId, proof.sha256, `RPSC Lecturer Post ${i}`, `tg:${docId}`, proof.verifyJson,proof.verifierVersion,now + i, now + i, now + i)
      .run();
    await syncCatalogEligibilityForDocument(d1, docId, now + i);
  }

  // Enforce Cloudflare D1's strict <=100 bound variable limit per query
  const origPrepare = d1.prepare.bind(d1);
  const d1Strict = Object.assign(Object.create(Object.getPrototypeOf(d1)), d1, {
    prepare(sql) {
      const st = origPrepare(sql);
      const origBind = st.bind.bind(st);
      st.bind = (...args) => {
        if (args.length > 100) {
          throw new Error(`D1_ERROR: too many SQL variables (${args.length} > 100)`);
        }
        return origBind(...args);
      };
      return st;
    },
  });
  const manyVdoc = await searchOfficialExamCatalogLocal(d1Strict, "RPSC Lecturer", 10);
  assert.ok(manyVdoc.matches.some((m) => m.id.startsWith("cat_vdoc_odoc_100b_")));

  // Exact older match behind 260 newer matching rows MUST still be recalled at #1
  await d1
    .prepare(
      `INSERT INTO official_exam_catalog_entries (
         id, normalized_name, display_name, aliases_json, board_key, board_name,
         state_code, category, portal_url, listing_url, official_year, source_category, last_verified_at, updated_at
       ) VALUES ('exact_old_260', ?, 'RPSC History Officer', '[]', 'rpsc', 'RPSC', 'RJ', '', '', '', 2021, 'admin_curated', ?, ?)`
    )
    .bind(normalizeCatalogQuery("RPSC History Officer"), now - 500_000, now - 500_000)
    .run();
  for (let i = 0; i < 260; i++) {
    await d1
      .prepare(
        `INSERT INTO official_exam_catalog_entries (
           id, normalized_name, display_name, aliases_json, board_key, board_name,
           state_code, category, portal_url, listing_url, official_year, source_category, last_verified_at, updated_at
         ) VALUES (?, ?, ?, '[]', 'rpsc', 'RPSC', 'RJ', '', '', '', 2026, 'admin_curated', ?, ?)`
      )
      .bind(`noise_260_${i}`, normalizeCatalogQuery(`RPSC History Officer Noise ${i}`), `RPSC History Officer Noise ${i}`, now + 10_000 + i, now + 10_000 + i)
      .run();
  }
  const exactHit = await searchOfficialExamCatalogLocal(d1Strict, "RPSC History Officer", 10);
  assert.equal(exactHit.matches[0]?.id, "exact_old_260");
});

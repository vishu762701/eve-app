import test from "node:test";
import assert from "node:assert/strict";
import {
  buildSafeDiscoveryTrace,
  classifyCandidateRole,
  classifyDistinctDiscoveryFailure,
  normalizeCatalogQuery,
  resolveMatchingAuthorities,
  searchOfficialExamCatalogLocal,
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

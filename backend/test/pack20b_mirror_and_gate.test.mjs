import test from "node:test";
import assert from "node:assert/strict";
import { stageOfficialSyllabusPdf } from "../src/services/adminSyllabusCopilot.ts";
import {
  evaluateOfficialDocGate,
  OFFICIAL_DOC_VERIFIER_VERSION,
  runOfficialDocGate,
} from "../src/services/officialDocGate.ts";
import {
  discoverSyllabusFromTrustedMirror,
  extractCycleYearFromTextOrSlug,
  extractMirrorDetailPageCandidates,
  extractMirrorPdfCandidates,
  MIRROR_INDEX_RPSC,
  selectMirrorIndexPages,
} from "../src/services/officialMirrorDiscovery.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const SAMPLE_PDF_BYTES = new TextEncoder().encode(
  "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n"
);

const VALID_RAJ_POLICE_SYLLABUS = {
  doc_type: "syllabus",
  is_original_govt_document: true,
  has_third_party_branding: false,
  page1_heading: "Office of the Director General of Police, Rajasthan - Constable Recruitment 2025 Syllabus",
  board: "Rajasthan Police",
  post: "Constable",
  level: "",
  subject: "",
  paper: "",
  advt_no: "01/2025",
  issue_date: "2025-04-09",
  cycle_year: 2025,
  syllabus_pages: [1, 4],
  topic_samples: [
    { page: 1, text: "Vivechna evam Tarkik Yogyata (Reasoning) and Computer Basic Knowledge" },
    { page: 2, text: "Samanya Gyan, Samanya Vigyan, Samajik Vigyan aur Samasamayik Vishay" },
    { page: 3, text: "Rajasthan ka Itihas, Sanskriti, Kala, Bhugol, Rajneeti evam Arthik Sthiti" },
  ],
};

function makeEnv(db) {
  return {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY_1: "test-pack20b-key",
    TELEGRAM_BOT_TOKEN: "123:TOK",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
  };
}

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

test("Pack20B_R2a_rajPoliceGov403FallsBackToSarkariResultRpscAndStagesVerifiedMirrorPdf", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_774_000_000_000;
  seedOwner(sqlite, now);
  const env = makeEnv(d1);

  const rpscIndexHtml = `
    <html><body>
      <ul>
        <li><a href="https://www.sarkariresult.com/rpsc/rajasthan-police-constable-2023/">Rajasthan Police Constable 2023</a></li>
        <li><a href="https://www.sarkariresult.com/rpsc/rajasthan-police-constable-admit-card-2025/">Rajasthan Police Constable Admit Card 2025</a></li>
        <li><a href="https://www.sarkariresult.com/rpsc/rajasthan-police-si-2025/">Rajasthan Police SI Recruitment 2025</a></li>
        <li><a href="https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/">Rajasthan Police Constable Recruitment 2025</a></li>
      </ul>
    </body></html>
  `;
  const detailPageHtml = `
    <html><body>
      <table>
        <tr><td>Download Correction Notice</td><td><a href="https://doc.sarkariresults.org.in/Rajasthan_Police_Correction_Notice_2025.pdf">Click Here</a></td></tr>
        <tr><td>Download Date Extended Notice</td><td><a href="https://doc.sarkariresults.org.in/Rajasthan_Police_Date_Extended_2025.pdf">Click Here</a></td></tr>
        <tr><td>Download Syllabus</td><td><a href="https://doc.sarkariresults.org.in/Rajasthan_Police_Constable_Syllabus%20(1).pdf">Click Here</a></td></tr>
        <tr><td>Download Notification</td><td><a href="https://doc.sarkariresults.org.in/Rajasthan_Police_Constable_Notification_2025_1.pdf">Click Here</a></td></tr>
      </table>
    </body></html>
  `;

  const origFetch = globalThis.fetch;
  let tgUploads = 0;
  globalThis.fetch = async (url) => {
    const s = String(url);
    if (s.includes("api.telegram.org") && s.includes("/sendDocument")) {
      tgUploads++;
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 700 + tgUploads, document: { file_id: `TG_M_${tgUploads}` } } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return origFetch(url);
  };

  const fetchedUrls = [];
  const fetchImpl = async (url) => {
    const s = String(url);
    fetchedUrls.push(s);
    if (s.includes("police.rajasthan.gov.in")) {
      return new Response("Forbidden WAF", { status: 403 });
    }
    if (s === MIRROR_INDEX_RPSC) {
      return new Response(rpscIndexHtml, { status: 200, headers: { "Content-Type": "text/html" } });
    }
    if (s === "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/") {
      return new Response(detailPageHtml, { status: 200, headers: { "Content-Type": "text/html" } });
    }
    if (s === "https://doc.sarkariresults.org.in/Rajasthan_Police_Constable_Syllabus%20(1).pdf") {
      return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
    }
    return new Response("Not Found", { status: 404 });
  };

  try {
    const res = await stageOfficialSyllabusPdf(
      env,
      { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true },
      {
        examName: "Rajasthan Police Constable",
        boardName: "Rajasthan Police",
        officialSyllabusUrl: "https://police.rajasthan.gov.in/uploads/Constable_Syllabus.pdf",
      },
      {
        now: () => now,
        fetchImpl,
        classifyOfficialPdf: async () => ({
          classification: VALID_RAJ_POLICE_SYLLABUS,
          modelUsed: "recorded-pack20b",
        }),
      }
    );

    assert.equal(res.staged, true);
    assert.equal(res.verificationStatus, "admin_uploaded");
    assert.equal(res.reusedFromVault, false);
    assert.equal(res.sourceUrl, "https://doc.sarkariresults.org.in/Rajasthan_Police_Constable_Syllabus%20(1).pdf");
    assert.equal(res.mirrorSourceUrl, "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/");
    assert.equal(res.sourceMirrorHost, "doc.sarkariresults.org.in");
    assert.equal(res.page1Heading, VALID_RAJ_POLICE_SYLLABUS.page1_heading);
    assert.equal(res.docType, "syllabus");
    assert.equal(res.syllabusPageRange, "Pages 1-4");
    assert.equal(tgUploads, 1);

    // Ensure direct .gov.in was attempted BEFORE mirror fallback
    assert.ok(fetchedUrls[0].includes("police.rajasthan.gov.in"));
    assert.ok(fetchedUrls.includes(MIRROR_INDEX_RPSC));
    // Ensure Correction and Date Extended PDFs were never fetched
    assert.equal(fetchedUrls.some((u) => u.includes("Correction_Notice")), false);
    assert.equal(fetchedUrls.some((u) => u.includes("Date_Extended")), false);

    // Check D1 official_documents provenance stays admin_uploaded with mirror metadata in verify_json
    const docRow = sqlite.prepare("SELECT verification_status, doc_type, verify_json, verifier_version FROM official_documents LIMIT 1").get();
    assert.equal(docRow.verification_status, "admin_uploaded");
    assert.equal(docRow.doc_type, "syllabus");
    assert.equal(docRow.verifier_version, OFFICIAL_DOC_VERIFIER_VERSION);
    const vj = JSON.parse(docRow.verify_json);
    assert.equal(vj.sourceIsMirror, true);
    assert.equal(vj.sourceMirrorHost, "doc.sarkariresults.org.in");
    assert.equal(vj.mirrorSourceUrl, "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("Pack20B_R2b_correctionDateExtendedAndWrongPostSkippedAndDirectGovRankedFirst", () => {
  assert.deepEqual(selectMirrorIndexPages("Rajasthan Police Constable", "Rajasthan Police")[0], MIRROR_INDEX_RPSC);
  assert.equal(extractCycleYearFromTextOrSlug("Rajasthan Police Constable", "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/"), 2025);
  assert.equal(extractCycleYearFromTextOrSlug("SSC CGL 2026 Online Form", "https://www.sarkariresult.com/ssc/ssc-cgl-2026/"), 2026);

  const indexHtml = `
    <a href="/rpsc/rajasthan-police-constable-2023/">Rajasthan Police Constable 2023</a>
    <a href="/rpsc/rajasthan-police-constable-correction-2025/">Rajasthan Police Constable Correction 2025</a>
    <a href="/rpsc/rajasthan-police-constable-date-extended-2025/">Rajasthan Police Constable Date Extended 2025</a>
    <a href="/rpsc/rajasthan-police-constable-result-2025/">Rajasthan Police Constable Result 2025</a>
    <a href="/rpsc/rajasthan-police-si-2025/">Rajasthan Police SI 2025</a>
    <a href="/rpsc/rajasthan-police-constable-apr25/">Rajasthan Police Constable Recruitment</a>
  `;
  const detailMatches = extractMirrorDetailPageCandidates(indexHtml, MIRROR_INDEX_RPSC, "Rajasthan Police Constable", "Rajasthan Police");
  assert.equal(detailMatches.length, 2);
  assert.equal(detailMatches[0].url, "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/");
  assert.equal(detailMatches[0].year, 2025);
  assert.equal(detailMatches[1].url, "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-2023/");

  const detailHtml = `
    <table>
      <tr><td>Correction Notice</td><td><a href="https://doc.sarkariresults.org.in/Correction_Notice.pdf">Download</a></td></tr>
      <tr><td>Date Extended</td><td><a href="https://doc.sarkariresults.org.in/Date_Extended.pdf">Download</a></td></tr>
      <tr><td>Press Note</td><td><a href="https://doc.sarkariresults.org.in/Press_Note.pdf">Download</a></td></tr>
      <tr><td>Admit Card Notice</td><td><a href="https://doc.sarkariresults.org.in/Admit_Card.pdf">Download</a></td></tr>
      <tr><td>Answer Key</td><td><a href="https://doc.sarkariresults.org.in/Answer_Key.pdf">Download</a></td></tr>
      <tr><td>Download Notification</td><td><a href="https://doc.sarkariresults.org.in/Constable_Notification_2025.pdf">Download</a></td></tr>
      <tr><td>Download Syllabus (Mirror)</td><td><a href="https://doc.sarkariresults.org.in/Constable_Syllabus.pdf">Download</a></td></tr>
      <tr><td>Official Syllabus PDF</td><td><a href="https://rpsc.rajasthan.gov.in/Static/Syllabus/Constable_2025.pdf">Download</a></td></tr>
    </table>
  `;
  const pdfLinks = extractMirrorPdfCandidates(detailHtml, "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/");
  assert.equal(pdfLinks.length, 3);
  assert.equal(pdfLinks[0].url, "https://rpsc.rajasthan.gov.in/Static/Syllabus/Constable_2025.pdf");
  assert.equal(pdfLinks[0].sourceIsMirror, false);
  assert.equal(pdfLinks[1].url, "https://doc.sarkariresults.org.in/Constable_Syllabus.pdf");
  assert.equal(pdfLinks[1].sourceIsMirror, true);
  assert.equal(pdfLinks[2].url, "https://doc.sarkariresults.org.in/Constable_Notification_2025.pdf");
});

test("Pack20B_R1c_trainingCourseSyllabusRejectedWithClearReason", () => {
  const trainingDoc = {
    ...VALID_RAJ_POLICE_SYLLABUS,
    doc_type: "training_course",
    page1_heading: "Rajasthan Police Academy - Basic Course Training Syllabus for Recruits",
  };
  const res = evaluateOfficialDocGate(trainingDoc, {
    examName: "Rajasthan Police Constable",
    boardName: "Rajasthan Police",
  });
  assert.equal(res.decision, "REJECT");
  assert.equal(res.approved, false);
  assert.equal(res.errorCode, "DOC_TYPE_TRAINING_COURSE");
  assert.match(res.reason, /training\/basic course syllabus, not a recruitment exam syllabus/i);
});

test("Pack20B_R1d_thirdPartyBrandedOrNonOriginalMirrorPdfRejected", async () => {
  // 1. Coaching-branded mirror PDF (has_third_party_branding: true)
  const brandedRes = evaluateOfficialDocGate(
    {
      ...VALID_RAJ_POLICE_SYLLABUS,
      is_original_govt_document: true,
      has_third_party_branding: true,
    },
    { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
    { sourceUrl: "https://doc.sarkariresults.org.in/Adda247_Constable_Syllabus.pdf", sourceIsMirror: true, sourceMirrorHost: "doc.sarkariresults.org.in" }
  );
  assert.equal(brandedRes.decision, "REJECT");
  assert.equal(brandedRes.approved, false);
  assert.equal(brandedRes.errorCode, "THIRD_PARTY_OR_NOT_ORIGINAL");
  assert.match(brandedRes.reason, /third-party or coaching-branded PDF, not an original government document/i);

  // 2. Non-original retyped mirror PDF (is_original_govt_document: false)
  const nonOrigRes = evaluateOfficialDocGate(
    {
      ...VALID_RAJ_POLICE_SYLLABUS,
      is_original_govt_document: false,
      has_third_party_branding: false,
    },
    { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
    { sourceUrl: "https://doc.sarkariresults.org.in/Retyped_Syllabus.pdf", sourceIsMirror: true, sourceMirrorHost: "doc.sarkariresults.org.in" }
  );
  assert.equal(nonOrigRes.decision, "REJECT");
  assert.equal(nonOrigRes.errorCode, "THIRD_PARTY_OR_NOT_ORIGINAL");

  // 3. Mirror PDF missing provenance booleans -> default REJECT
  const missingFlagsRes = evaluateOfficialDocGate(
    {
      doc_type: "syllabus",
      page1_heading: VALID_RAJ_POLICE_SYLLABUS.page1_heading,
      board: "Rajasthan Police",
      post: "Constable",
      level: "",
      subject: "",
      paper: "",
      advt_no: "",
      issue_date: "",
      cycle_year: 2025,
      syllabus_pages: [1, 4],
      topic_samples: VALID_RAJ_POLICE_SYLLABUS.topic_samples,
    },
    { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
    { sourceUrl: "https://doc.sarkariresults.org.in/Unknown_Syllabus.pdf", sourceIsMirror: true, sourceMirrorHost: "doc.sarkariresults.org.in" }
  );
  assert.equal(missingFlagsRes.decision, "REJECT");
  assert.equal(missingFlagsRes.errorCode, "THIRD_PARTY_OR_NOT_ORIGINAL");

  // 4. End-to-end mirror discovery rejects branded mirror PDF
  const { d1 } = isolatedD1();
  const env = makeEnv(d1);
  const mirrorRes = await discoverSyllabusFromTrustedMirror({
    env,
    examName: "Rajasthan Police Constable",
    boardName: "Rajasthan Police",
    fetchImpl: async (url) => {
      const s = String(url);
      if (s === MIRROR_INDEX_RPSC) {
        return new Response('<a href="/rpsc/rajasthan-police-constable-apr25/">Rajasthan Police Constable 2025</a>', { status: 200 });
      }
      if (s === "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/") {
        return new Response(
          '<tr><td>Syllabus</td><td><a href="https://doc.sarkariresults.org.in/Testbook_Constable_Syllabus.pdf">Download</a></td></tr>',
          { status: 200 }
        );
      }
      if (s === "https://doc.sarkariresults.org.in/Testbook_Constable_Syllabus.pdf") {
        return new Response(SAMPLE_PDF_BYTES, { status: 200 });
      }
      return new Response("Not Found", { status: 404 });
    },
    classifier: async () => ({
      classification: {
        ...VALID_RAJ_POLICE_SYLLABUS,
        is_original_govt_document: false,
        has_third_party_branding: true,
      },
      modelUsed: "recorded-branded",
    }),
  });
  assert.equal(mirrorRes.found, false);
  assert.match(mirrorRes.lastRejectReason || "", /third-party or coaching-branded PDF/i);

  // 5. Direct runOfficialDocGate forwards sourceIsMirror=true
  const gateDirect = await runOfficialDocGate({
    env,
    pdfBytes: SAMPLE_PDF_BYTES,
    targetExam: { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
    sourceUrl: "https://doc.sarkariresults.org.in/Coaching_Syllabus.pdf",
    sourceIsMirror: true,
    sourceMirrorHost: "doc.sarkariresults.org.in",
    classifier: async () => ({
      classification: {
        ...VALID_RAJ_POLICE_SYLLABUS,
        has_third_party_branding: true,
      },
    }),
  });
  assert.equal(gateDirect.decision, "REJECT");
  assert.equal(gateDirect.sourceIsMirror, true);
});

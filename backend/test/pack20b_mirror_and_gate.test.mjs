import test from "node:test";
import assert from "node:assert/strict";
import {
  evaluateOfficialDocGate,
  runOfficialDocGate,
} from "../src/services/officialDocGate.ts";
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

test("Pack20B_R2a_retiredMirrorDiscovery: officialMirrorDiscovery module is retired", async () => {
  await assert.rejects(() => import("../src/services/officialMirrorDiscovery.ts"));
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

  // 4. Direct runOfficialDocGate forwards sourceIsMirror=true
  const { d1 } = isolatedD1();
  const env = makeEnv(d1);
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

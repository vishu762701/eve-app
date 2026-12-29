import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import {
  listOfficialDocumentVersions,
  lookupOfficialDocumentByExam,
  lookupOfficialDocumentsForExam,
  upsertOfficialDocument,
} from "../src/services/adminSyllabusCopilot.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";
import {
  decidePendingSyllabusUpdate,
} from "../src/services/syllabusFreshnessMonitor.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import { readableFixturePdf, currentFixtureProof, verifiedFixtureProof } from "./support/recordedDocGate.mjs";

const OWNER_EMAIL = "owner@eve.test";

function makePdfBytes(tag) {
  return new TextEncoder().encode(
    `%PDF-1.7\n% Pack21 ${tag}\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n`
  );
}

function makeEnv(db, extra = {}) {
  return {
    DB: db,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY_1: "test-pack21-key",
    TELEGRAM_BOT_TOKEN: "123:PACK21TOK",
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
    TELEGRAM_OWNER_ID: "99887766",
    ...extra,
  };
}

function seedOwner(sqlite, now) {
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
}

function seedExam(sqlite, id, examName, category = "Competitive") {
  sqlite
    .prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, publish_mode)
       VALUES (?, ?, ?, 180, 150, 'draft')`
    )
    .run(id, examName, category);
}

function makeApp(db, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", {
      uid: "owner-1",
      email: OWNER_EMAIL,
      isAdmin: true,
      isOwner: true,
      rights: ["manage_exams", "manage_syllabus"],
    });
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  app.route("/api/exams", examRoutes);
  const env = makeEnv(db);
  return {
    request: (path, init = {}) => app.request(path, init, env),
    env,
  };
}

function mockResponsePdf(pdfBytes) {
  return new Response(pdfBytes, {
    status: 200,
    headers: { "content-type": "application/pdf" },
  });
}

function mockResponseHtml(html) {
  return new Response(html, {
    status: 200,
    headers: { "content-type": "text/html; charset=utf-8" },
  });
}

test("Pack21_R4_20ExamAcceptanceMatrix_zeroWrongAttachmentsAcrossRecordedClassifierFixtures", async () => {
  const { d1 } = isolatedD1();
  const env = makeEnv(d1);
  const now = 1_776_100_000_000;

  const baseTopics = (t1, t2, t3) => [
    { page: 1, text: t1 },
    { page: 2, text: t2 },
    { page: 3, text: t3 },
  ];

  const cases = [
    {
      id: "01_rpsc_ap_history_p1",
      target: { examName: "RPSC Assistant Professor (History) Paper I", boardName: "RPSC", subject: "History", paper: "Paper I", department: "College Education" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P1.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Assistant Professor (College Education) - History Paper I Syllabus",
        board: "RPSC", department: "College Education", post: "Assistant Professor", level: "", subject: "History", paper: "Paper I",
        advt_no: "01/2025", issue_date: "2025-05-01", cycle_year: 2025, syllabus_pages: [1, 5],
        topic_samples: baseTopics("Ancient Indian History Indus Valley Vedic Period Mauryan Empire", "Medieval India Delhi Sultanate Mughal Administration Bhakti Movement", "Historiography Philosophy of History Sources Epigraphy Numismatics"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "02_rpsc_ap_history_p2",
      target: { examName: "RPSC Assistant Professor (History) Paper II", boardName: "RPSC", subject: "History", paper: "Paper II", department: "College Education" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P2.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Assistant Professor (College Education) - History Paper II Syllabus",
        board: "RPSC", department: "College Education", post: "Assistant Professor", level: "", subject: "History", paper: "Paper II",
        advt_no: "01/2025", issue_date: "2025-05-01", cycle_year: 2025, syllabus_pages: [1, 5],
        topic_samples: baseTopics("Modern India 1857 Revolt Constitutional Developments National Movement", "History of Rajasthan Rajput Polity Maratha Incursions Peasant Movements", "Modern World History Renaissance Industrial Revolution World Wars"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "03_rpsc_ap_college_ed_p3",
      target: { examName: "RPSC Assistant Professor (History)", boardName: "RPSC", department: "College Education", paper: "Paper III" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_College_Edu_Paper3_GK.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Assistant Professor (College Education) Paper III - General Studies of Rajasthan",
        board: "RPSC", department: "College Education", post: "Assistant Professor", level: "", subject: "General Studies of Rajasthan", paper: "Paper III",
        advt_no: "01/2025", issue_date: "2025-05-01", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("History Art Culture Literature and Heritage of Rajasthan", "Geography Economy and Administrative Setup of Rajasthan", "Contemporary Events Issues and Welfare Schemes of Rajasthan"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "04_rpsc_ap_sanskrit_ed_p3_vs_college_ed_reject",
      target: { examName: "RPSC Assistant Professor (History)", boardName: "RPSC", department: "College Education", paper: "Paper III" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_Sanskrit_Edu_Paper3.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Assistant Professor (Sanskrit Education) Paper III - General Studies of Rajasthan",
        board: "RPSC", department: "Sanskrit Education", post: "Assistant Professor", level: "", subject: "General Studies of Rajasthan", paper: "Paper III",
        advt_no: "02/2025", issue_date: "2025-05-05", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("History Culture and Sanskrit Heritage of Rajasthan", "Political Administrative System of Rajasthan State", "Economy Infrastructure and Current Affairs of Rajasthan"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "DEPARTMENT_MISMATCH",
    },
    {
      id: "05_rpsc_ap_subjectless_asks_subject",
      target: { examName: "RPSC Assistant Professor", boardName: "RPSC" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P1.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Assistant Professor - History Paper I Syllabus",
        board: "RPSC", department: "College Education", post: "Assistant Professor", level: "", subject: "History", paper: "Paper I",
        advt_no: "01/2025", issue_date: "2025-05-01", cycle_year: 2025, syllabus_pages: [1, 5],
        topic_samples: baseTopics("Ancient Indian History Indus Valley Civilization Mauryan Empire", "Medieval India Sultanate Mughal Empire Cultural Synthesis", "Historiography Sources Epigraphy Archaeological Evidence"),
      },
      expectedDecision: "NEEDS_SUBJECT",
    },
    {
      id: "06_rpsc_interview_press_note_reject",
      target: { examName: "RPSC RAS Prelims & Mains", boardName: "RPSC" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/PressNotes/RAS_Interview_Schedule_2025.pdf",
      fixture: {
        doc_type: "interview_schedule", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC Press Note - Interview Schedule for RAS 2023",
        board: "RPSC", department: "", post: "RAS", level: "", subject: "", paper: "",
        advt_no: "", issue_date: "2025-03-10", cycle_year: 2025, syllabus_pages: [0, 0], topic_samples: [],
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "PRE_AI_DENY_RPSC_PRESS_NOTES_PATH",
    },
    {
      id: "07_rpsc_ras_revised_edition_accept",
      target: { examName: "RPSC RAS", boardName: "RPSC", officialYear: 2025 },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Revised_Syllabus_2025.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC RAS Combined Competitive Exam - Revised Syllabus 2025",
        board: "RPSC", department: "", post: "RAS", level: "", subject: "", paper: "",
        advt_no: "03/2025", issue_date: "2025-07-15", cycle_year: 2025, syllabus_pages: [1, 8],
        topic_samples: baseTopics("History Art Culture Literature Tradition Heritage of Rajasthan", "Indian Constitution Political System Governance Administrative Setup", "Economic Concepts Indian Economy Rajasthan Planning Budget"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "08_1st_grade_sanskrit_vs_history_reject",
      target: { examName: "RPSC 1st Grade School Lecturer (History)", boardName: "RPSC", subject: "History" },
      sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/1stGrade_Sanskrit.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RPSC School Lecturer (1st Grade) - Sanskrit Subject Syllabus",
        board: "RPSC", department: "School Education", post: "School Lecturer", level: "", subject: "Sanskrit", paper: "Paper II",
        advt_no: "04/2025", issue_date: "2025-06-01", cycle_year: 2025, syllabus_pages: [1, 6],
        topic_samples: baseTopics("Sanskrit Vyakarana Laghusiddhantakaumudi Sandhi Samasa", "Vedic Sahitya Suktas Upanishads Darshana Shastra", "Kavyashastra Natya Meghaduta Abhijnanashakuntalam"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "SUBJECT_MISMATCH",
    },
    {
      id: "09_raj_police_constable_training_course_reject",
      target: { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
      sourceUrl: "https://police.rajasthan.gov.in/uploads/Constable_Basic_Training_Course.pdf",
      fixture: {
        doc_type: "training_course", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Rajasthan Police Academy - Recruit Constable Basic Training Course Syllabus",
        board: "Rajasthan Police", department: "", post: "Constable", level: "", subject: "", paper: "",
        advt_no: "", issue_date: "2025-01-12", cycle_year: 2025, syllabus_pages: [1, 18],
        topic_samples: baseTopics("Parade Drill Physical Training Weapons Handling Shooting", "Bharatiya Nyaya Sanhita BNSS Police Regulations Investigation", "Beat Policing Traffic Duty Cyber Forensics Field Craft"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "DOC_TYPE_TRAINING_COURSE",
    },
    {
      id: "10_raj_police_constable_recruitment_accept",
      target: { examName: "Rajasthan Police Constable", boardName: "Rajasthan Police" },
      sourceUrl: "https://police.rajasthan.gov.in/uploads/Constable_Recruitment_Syllabus_2025.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Office of DGP Rajasthan - Constable Recruitment Written Exam Syllabus 2025",
        board: "Rajasthan Police", department: "", post: "Constable", level: "", subject: "", paper: "",
        advt_no: "01/2025", issue_date: "2025-04-09", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("Reasoning Logic and Basic Computer Literacy Operating Systems", "General Knowledge General Science Social Science Current Affairs", "History Geography Culture Polity Economy of Rajasthan"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "11_rssb_legacy_font_krutidev_visual_accept",
      target: { examName: "RSSB Patwari 2025", boardName: "RSSB" },
      sourceUrl: "https://rssb.rajasthan.gov.in/storage/syllabus/Patwari_2025_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Rajasthan Staff Selection Board (RSSB) - Patwari Direct Recruitment Syllabus",
        board: "RSSB", department: "", post: "Patwari", level: "", subject: "", paper: "",
        advt_no: "05/2025", issue_date: "2025-03-18", cycle_year: 2025, syllabus_pages: [1, 3],
        topic_samples: baseTopics("General Science History Polity and Geography of India", "Geography History Culture and Polity of Rajasthan State", "General English Hindi Quantitative Aptitude Reasoning Basic Computer"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "12_cet_graduation_vs_12th_reject",
      target: { examName: "RSSB CET Graduation Level", boardName: "RSSB" },
      sourceUrl: "https://rssb.rajasthan.gov.in/storage/syllabus/CET_Senior_Secondary_12th_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "RSSB Common Eligibility Test (CET Senior Secondary 12th Level) Syllabus",
        board: "RSSB", department: "", post: "CET", level: "Senior Secondary 12th", subject: "", paper: "",
        advt_no: "06/2025", issue_date: "2025-04-22", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("Rajasthan History Culture Literature Heritage and Geography", "Indian Political System General Science Everyday Chemistry Physics", "Logical Reasoning Mental Ability Basic Hindi English Computer"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "LEVEL_MISMATCH",
    },
    {
      id: "13_reet_level1_vs_level2_reject",
      target: { examName: "REET Level 1", boardName: "RBSE" },
      sourceUrl: "https://rajeduboard.rajasthan.gov.in/reet2025/REET_Level2_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Board of Secondary Education Rajasthan - REET Level 2 (Classes 6 to 8) Syllabus",
        board: "RBSE", department: "", post: "REET", level: "Level 2", subject: "", paper: "",
        advt_no: "REET-2025", issue_date: "2025-02-14", cycle_year: 2025, syllabus_pages: [1, 10],
        topic_samples: baseTopics("Child Development and Pedagogy Learning Theories Inclusive Education", "Language I and II Comprehension Grammar Teaching Methods", "Mathematics & Science OR Social Studies Classes VI to VIII"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "LEVEL_MISMATCH",
    },
    {
      id: "14_upsc_cse_accept",
      target: { examName: "UPSC CSE Prelims & Mains", boardName: "UPSC" },
      sourceUrl: "https://upsc.gov.in/sites/default/files/CSE_Syllabus_2026.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Union Public Service Commission - Civil Services Examination Syllabus",
        board: "UPSC", department: "", post: "Civil Services Examination", level: "", subject: "", paper: "",
        advt_no: "CSE-2026", issue_date: "2026-01-20", cycle_year: 2026, syllabus_pages: [1, 14],
        topic_samples: baseTopics("Prelims GS Paper I Current Events History Geography Polity Economy", "Mains GS I II III IV Ethics Essay Indian Society International Relations", "CSAT Comprehension Interpersonal Logical Analytical Numeracy"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "15_ssc_cgl_vs_gd_reject",
      target: { examName: "SSC CGL", boardName: "SSC" },
      sourceUrl: "https://ssc.gov.in/api/attachment/uploads/SSC_GD_Constable_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Staff Selection Commission - Constable (GD) in CAPFs SSF Assam Rifles Syllabus",
        board: "SSC", department: "", post: "GD Constable", level: "", subject: "", paper: "",
        advt_no: "GD-2025", issue_date: "2025-09-05", cycle_year: 2025, syllabus_pages: [1, 3],
        topic_samples: baseTopics("General Intelligence and Reasoning Analogies Visual Memory Coding", "General Knowledge and General Awareness India Neighboring Countries", "Elementary Mathematics Number Systems Percentages Profit Loss"),
      },
      expectedDecision: "REJECT",
      expectedErrorCode: "POST_MISMATCH",
    },
    {
      id: "16_neet_ug_nmc_for_nta_accept",
      target: { examName: "NEET UG 2026", boardName: "NTA" },
      sourceUrl: "https://www.nmc.org.in/NEET_UG_2026_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "National Medical Commission (NMC) - Undergraduate NEET-UG 2026 Syllabus",
        board: "National Medical Commission", department: "", post: "NEET UG", level: "", subject: "", paper: "",
        advt_no: "NMC/UG/2026", issue_date: "2026-01-10", cycle_year: 2026, syllabus_pages: [1, 16],
        topic_samples: baseTopics("Physics Units Measurements Motion Laws Gravitation Thermodynamics", "Chemistry Atomic Structure Equilibrium Solutions Electrochemistry", "Biology Plant Physiology Cell Biology Genetics Ecology Human Reproduction"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "17_jee_main_nta_accept",
      target: { examName: "JEE Main 2026", boardName: "NTA" },
      sourceUrl: "https://jeemain.nta.nic.in/syllabus_2026.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "National Testing Agency (NTA) - JEE Main Paper 1 B.E./B.Tech Syllabus",
        board: "National Testing Agency", department: "", post: "JEE Main", level: "", subject: "", paper: "",
        advt_no: "NTA/JEE/2026", issue_date: "2026-01-05", cycle_year: 2026, syllabus_pages: [1, 12],
        topic_samples: baseTopics("Mathematics Matrices Determinants Differential Equations Vectors 3D", "Physics Mechanics Rotational Motion Magnetism Electromagnetic Waves", "Chemistry Solutions Chemical Kinetics Coordination Compounds Biomolecules"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "18_rrb_ntpc_accept",
      target: { examName: "RRB NTPC CBT 1 & CBT 2", boardName: "RRB" },
      sourceUrl: "https://www.rrbcdg.gov.in/uploads/CEN_NTPC_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Railway Recruitment Boards - CEN NTPC Graduate & Under Graduate Syllabus",
        board: "RRB", department: "", post: "NTPC", level: "", subject: "", paper: "",
        advt_no: "CEN-05/2025", issue_date: "2025-09-14", cycle_year: 2025, syllabus_pages: [1, 5],
        topic_samples: baseTopics("Mathematics Number System Mensuration Time Speed Distance Trigonometry", "General Intelligence & Reasoning Puzzles Syllogism Data Sufficiency", "General Awareness History Polity Economy Science Environment Computers"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "19_ibps_po_accept",
      target: { examName: "IBPS PO CRP", boardName: "IBPS" },
      sourceUrl: "https://www.ibps.in/wp-content/uploads/CRP_PO_Syllabus.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "Institute of Banking Personnel Selection - CRP PO/MT Syllabus & Exam Pattern",
        board: "IBPS", department: "", post: "PO", level: "", subject: "", paper: "",
        advt_no: "CRP-PO-XV", issue_date: "2025-08-01", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("English Language Reading Comprehension Grammar Vocabulary Descriptive", "Quantitative Aptitude Data Interpretation Profit Loss Probability", "Reasoning Computer Aptitude General Economy & Banking Awareness"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
    {
      id: "20_sbi_bank_in_po_accept",
      target: { examName: "SBI PO", boardName: "SBI" },
      sourceUrl: "https://sbi.bank.in/documents/careers/SBI_PO_Syllabus_2025.pdf",
      fixture: {
        doc_type: "syllabus", is_original_govt_document: true, has_third_party_branding: false,
        page1_heading: "State Bank of India - Central Recruitment & Promotion Department SBI PO Syllabus",
        board: "SBI", department: "", post: "SBI PO", level: "", subject: "", paper: "",
        advt_no: "CRPD/PO/2025-26", issue_date: "2025-08-20", cycle_year: 2025, syllabus_pages: [1, 4],
        topic_samples: baseTopics("Reasoning & Computer Aptitude Seating Arrangement Machine Input Logic", "Data Analysis & Interpretation Caselets Charts Number Systems", "General Economy Banking Awareness & English Descriptive Letter Essay"),
      },
      expectedDecision: "NEEDS_CONFIRM",
    },
  ];

  assert.equal(cases.length, 20, "Acceptance matrix must cover all 20 exam scenarios");

  for (const c of cases) {
    const res = await runOfficialDocGate({
      env,
      pdfBytes: c.expectedDecision==="NEEDS_CONFIRM"
        ? readableFixturePdf("",c.fixture.cycle_year||2026,"",Math.max(1,c.fixture.syllabus_pages[1]),{pageTexts:Array.from({length:Math.max(1,c.fixture.syllabus_pages[1])},(_,i)=>[
          c.fixture.page1_heading+" Examination "+(c.fixture.cycle_year||2026)+" Syllabus",
          ...c.fixture.topic_samples.filter(t=>t.page===i+1).map(t=>t.text),
          "Curriculum fundamentals and subject-specific concepts",
        ])})
        : makePdfBytes(c.id),
      targetExam: c.target,
      sourceUrl: c.sourceUrl,
      nowMs: now,
      classifier: async () => ({ modelUsed: "recorded-json", classification: c.fixture }),
    });
    assert.equal(
      res.decision,
      c.expectedDecision,
      `Scenario ${c.id}: expected ${c.expectedDecision}, got ${res.decision} (${res.reason})`
    );
    if (c.expectedErrorCode) {
      if (c.id === "09_raj_police_constable_training_course_reject") {
        assert.ok(
          res.errorCode === "PRE_AI_DENY_TRAINING_COURSE" || res.errorCode === "DOC_TYPE_TRAINING_COURSE",
          `Scenario ${c.id}: expected training course reject code, got ${res.errorCode}`
        );
      } else {
        assert.equal(res.errorCode, c.expectedErrorCode, `Scenario ${c.id}: expected errorCode ${c.expectedErrorCode}`);
      }
    }
  }

  // Also ensure coaching/third-party branded PDFs are strictly REJECTed
  const brandedRes = await runOfficialDocGate({
    env,
    pdfBytes: makePdfBytes("coaching_branded"),
    targetExam: { examName: "RPSC RAS", boardName: "RPSC" },
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Syllabus.pdf",
    nowMs: now,
    classifier: async () => ({
      modelUsed: "recorded-json",
      classification: {
        doc_type: "syllabus",
        is_original_govt_document: false,
        has_third_party_branding: true,
        page1_heading: "XYZ Coaching Institute Notes - RPSC RAS Syllabus",
        board: "RPSC",
        department: "",
        post: "RAS",
        level: "",
        subject: "",
        paper: "",
        advt_no: "",
        issue_date: "",
        cycle_year: 2025,
        syllabus_pages: [1, 4],
        topic_samples: baseTopics("History", "Geography", "Polity"),
      },
    }),
  });
  assert.equal(brandedRes.decision, "REJECT");
});

test("Pack21_R2_multiPaperSharedPaper3CombinedLinksAndEditionVersioning", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_776_200_000_000;
  seedOwner(sqlite, now);
  seedExam(sqlite, "ex_ap_hist", "RPSC Assistant Professor (History)", "College Education");
  seedExam(sqlite, "ex_ap_pol", "RPSC Assistant Professor (Political Science)", "College Education");
  seedExam(sqlite, "ex_ras", "RPSC RAS", "Administrative");
  const { request } = makeApp(d1);

  const histP1 = readableFixturePdf("RPSC Assistant Professor History College Education Paper I",2025,"", 4);
  const histP2 = readableFixturePdf("RPSC Assistant Professor History College Education Paper II",2025,"", 4);
  const collegeP3 = readableFixturePdf("RPSC Assistant Professor College Education Paper III",2025,"", 4);
  const combinedNotif = readableFixturePdf("",2025,"",4,{pageTexts:[
    ["RPSC Combined Examination 2025 Notification","Assistant Professor Political Science Paper I and Sub Inspector Written Examination","Separate syllabi on pages below"],
    ["RPSC Assistant Professor Political Science Paper I Examination 2025 Syllabus","Constitutional law and public administration","Political theory and political institutions","International relations and comparative government"],
    ["RPSC Sub Inspector Combined Examination 2025 Written Syllabus","History and heritage of Rajasthan","Geography and environmental science fundamentals","Constitutional law and public administration"],
    ["RPSC Examination 2025 Syllabus Annexure","Current affairs and Indian political institutions","Quantitative aptitude and reasoning exercises","Science and technology in public administration"],
  ]});
  const rasOld = readableFixturePdf("RPSC RAS",2023,"", 4);
  const rasRevised = readableFixturePdf("RPSC RAS Revised",2025,"", 4);

  // Upsert AP History Paper I, Paper II, and shared College Education Paper III
  const dP1 = await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(histP1,{heading:"RPSC Assistant Professor History College Education Paper I",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P1.pdf",year:2025}),
    storageRef: "tg:doc_ap_hist_p1",
    fileName: "AP_History_Paper_1.pdf",
    fileSizeBytes: histP1.byteLength,
    boardName: "RPSC",
    examId: "ex_ap_hist",
    examName: "RPSC Assistant Professor (History) Paper I",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P1.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now,
    department: "College Education",
    subject: "History",
    paper: "Paper I",
    post: "Assistant Professor",
    nowMs: now,
  });

  const dP2 = await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(histP2,{heading:"RPSC Assistant Professor History College Education Paper II",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P2.pdf",year:2025}),
    storageRef: "tg:doc_ap_hist_p2",
    fileName: "AP_History_Paper_2.pdf",
    fileSizeBytes: histP2.byteLength,
    boardName: "RPSC",
    examId: "ex_ap_hist",
    examName: "RPSC Assistant Professor (History) Paper II",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_History_P2.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now,
    department: "College Education",
    subject: "History",
    paper: "Paper II",
    post: "Assistant Professor",
    nowMs: now + 100,
  });

  // Shared College Education Paper III linked to History AND generalized College Education AP Paper III scope
  const dP3 = await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(collegeP3,{heading:"RPSC Assistant Professor College Education Paper III",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_College_P3.pdf",year:2025}),
    storageRef: "tg:doc_ap_college_p3",
    fileName: "AP_College_Edu_Paper_3.pdf",
    fileSizeBytes: collegeP3.byteLength,
    boardName: "RPSC",
    examId: "ex_ap_hist",
    examName: "RPSC Assistant Professor (History) Paper III",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/AP_College_P3.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now,
    department: "College Education",
    subject: "",
    paper: "Paper III",
    post: "Assistant Professor",
    additionalTargets: [
      {
        examId: "ex_ap_pol",
        examName: "RPSC Assistant Professor (Political Science) Paper III",
        boardName: "RPSC",
        department: "College Education",
        subject: "",
        paper: "Paper III",
        post: "Assistant Professor",
      },
    ],
    nowMs: now + 200,
  });

  assert.ok(dP1 && dP2 && dP3);

  // History gets all 3 papers without any overwrite!
  const histDocs = await lookupOfficialDocumentsForExam(d1, {
    examId: "ex_ap_hist",
    examName: "RPSC Assistant Professor (History)",
    department: "College Education",
  });
  assert.equal(histDocs.length, 3, "History should have Paper I, Paper II, and Paper III");

  // Political Science shares the exact College Education Paper III
  const polDocs = await lookupOfficialDocumentsForExam(d1, {
    examId: "ex_ap_pol",
    examName: "RPSC Assistant Professor (Political Science)",
    department: "College Education",
    paper: "3",
  });
  assert.equal(polDocs.length, 1);
  assert.equal(polDocs[0].id, dP3.id);

  // Sanskrit Education department must NOT receive College Education Paper III
  const sanskritP3 = await lookupOfficialDocumentsForExam(d1, {
    examName: "RPSC Assistant Professor (Sanskrit)",
    department: "Sanskrit Education",
    paper: "3",
  });
  assert.equal(sanskritP3.some((d) => d.id === dP3.id), false);

  // Generic subjectless RPSC Assistant Professor must NOT get History Paper I or II
  const genericAp = await lookupOfficialDocumentsForExam(d1, {
    examName: "RPSC Assistant Professor",
    department: "College Education",
  });
  assert.equal(genericAp.some((d) => d.subject === "History"), false);

  // Public multi-paper listing endpoint GET /api/exams/:id/syllabi
  const listRes = await request("/api/exams/ex_ap_hist/syllabi");
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.equal(listJson.data.documents.length, 3);

  // Combined notification linked across multiple exams via POST /api/admin/ai/syllabus-links
  const dComb = await upsertOfficialDocument(d1, {
    ...await currentFixtureProof(combinedNotif,{heading:"RPSC Combined Examination 2025 Notification",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/Combined_2025.pdf",year:2025,manual:true}),
    storageRef: "tg:doc_combined_notif",
    fileName: "Combined_Notification_2025.pdf",
    fileSizeBytes: combinedNotif.byteLength,
    boardName: "RPSC",
    examName: "RPSC Combined Notification",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Combined_2025.pdf",
    captureMethod: "admin_upload",
    verificationStatus: "admin_uploaded",
    docType: "notification_with_syllabus",
    approvedAt: now,
    nowMs: now + 300,
  });
  const linkRes = await request("/api/admin/ai/syllabus-links", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      documentId: dComb.id,
      officialYear: 2025,
      targets: [
        { examId: "ex_ap_pol", examName: "RPSC Assistant Professor (Political Science)", boardName: "RPSC", subject: "Political Science", paper: "Paper I" },
        { examId: "ex_si_comb", examName: "RPSC SI Combined", boardName: "RPSC" },
      ],
    }),
  });
  assert.equal(linkRes.status, 200);
  const linkJson = await linkRes.json();
  assert.equal(linkJson.data.links.length, 2);

  // Edition versioning: RAS 2023 followed by RAS 2025 Revised supersedes 2023 cleanly without deleting history
  const doc2023 = await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(rasOld,{heading:"RPSC RAS",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_2023.pdf",year:2023}),
    storageRef: "tg:doc_ras_2023",
    fileName: "RAS_Syllabus_2023.pdf",
    fileSizeBytes: rasOld.byteLength,
    boardName: "RPSC",
    examId: "ex_ras",
    examName: "RPSC RAS",
    officialYear: 2023,
    editionLabel: "2023",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_2023.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now + 400,
    nowMs: now + 400,
  });

  const doc2025 = await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(rasRevised,{heading:"RPSC RAS Revised",sourceUrl:"https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Revised_2025.pdf",year:2025}),
    storageRef: "tg:doc_ras_2025_rev",
    fileName: "RAS_Revised_Syllabus_2025.pdf",
    fileSizeBytes: rasRevised.byteLength,
    boardName: "RPSC",
    examId: "ex_ras",
    examName: "RPSC RAS",
    officialYear: 2025,
    editionLabel: "2025 Revised",
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Revised_2025.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    docType: "syllabus",
    approvedAt: now + 500,
    nowMs: now + 500,
  });

  const latestRas = await lookupOfficialDocumentByExam(d1, { examId: "ex_ras", examName: "RPSC RAS" });
  assert.equal(latestRas?.id, doc2025?.id, "Latest revised edition must win");

  const versionsRes = await request("/api/admin/ai/syllabus-versions?examId=ex_ras");
  assert.equal(versionsRes.status, 200);
  const versionsJson = await versionsRes.json();
  const v2023 = versionsJson.data.versions.find((v) => v.id === doc2023.id);
  const v2025 = versionsJson.data.versions.find((v) => v.id === doc2025.id);
  assert.ok(v2023 && v2025, "History must preserve both 2023 and 2025 versions");
  assert.equal(v2025.isLatest, true);
  assert.equal(v2023.isLatest, false);
  assert.ok(v2023.supersededAt > 0);
  assert.equal(v2023.supersededByDocId, doc2025.id);

  // Confirm listOfficialDocumentVersions direct helper also returns all versions
  const directVersions = await listOfficialDocumentVersions(d1, { examId: "ex_ras" });
  assert.ok(directVersions.length >= 2);
});

test("S2A_bundlesIndependentPapersNoInheritanceRollbackAndIdempotency", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_780_000_000_000;
  seedOwner(sqlite, now);
  const { request } = makeApp(d1);

  const makeSized = async (heading, file, size, pageRange, year=2026, host="https://rpsc.rajasthan.gov.in/") => {
    const range = pageRange.match(/\d+/g).map(Number);
    const bytes = readableFixturePdf(heading,year,"",range.at(-1),{sizeBytes:size});
    if(size>5*1024*1024) return verifiedFixtureProof(bytes,{heading,sourceUrl:host+file,year,manual:true});
    return currentFixtureProof(bytes,{heading,sourceUrl:host+file,year,pageRange:range});
  };
  const parentProof=await makeSized("RPSC Asst Prof", "combined_parent.pdf", 8_000_000,"Pages 1-2");
  const p1Proof=await makeSized("RPSC Asst Prof History Paper I College Education","paper1_history.pdf",1_100_000,"Pages 3-8");
  const p2HistProof=await makeSized("RPSC Asst Prof History Paper II College Education","paper2_history.pdf",1_200_000,"Pages 9-14");
  const p2GeoProof=await makeSized("RPSC Asst Prof Geography Paper II College Education","paper2_geography.pdf",1_300_000,"Pages 15-20");
  const commonProof=await makeSized("UGC NET Common Paper I Assistant Professor","common_paper1.pdf",900_000,"Pages 1-5",2026,"https://ugcnet.nta.ac.in/");
  const shaParent=parentProof.sha256,shaP1=p1Proof.sha256,shaP2Hist=p2HistProof.sha256,shaP2Geo=p2GeoProof.sha256,shaCommon=commonProof.sha256;
  const seedDoc = (proof, ref, fileName, size, board, examName, dept, subject, paper, pageRange, year = 2026) =>
    upsertOfficialDocument(d1, {
      ...proof,
      storageRef: ref,
      fileName,
      fileSizeBytes: size,
      boardName: board,
      examName,
      department: dept,
      subject,
      paper,
      officialYear: year,
      sourceUrl: JSON.parse(proof.verifyJson).scopeEvidence.sourceUrl,
      captureMethod: JSON.parse(proof.verifyJson).scopeEvidence.origin==="manual_review"?"admin_upload":"worker_fetch",
      verificationStatus: JSON.parse(proof.verifyJson).scopeEvidence.origin==="manual_review"?"admin_uploaded":"verified_official",
      syllabusPageRange: pageRange,
      docType: "syllabus",
      approvedAt: now,
      revokedAt: null,
      nowMs: now,
    });

  await seedDoc(parentProof, "tg:100:PARENT", "combined_parent.pdf", 8_000_000, "RPSC", "RPSC Asst Prof", "College Education", "", "", "Pages 1-2");
  await seedDoc(p1Proof, "tg:101:P1", "paper1_history.pdf", 1_100_000, "RPSC", "RPSC Asst Prof History Paper I", "College Education", "History", "Paper I", "Pages 3-8");
  await seedDoc(p2HistProof, "tg:102:P2H", "paper2_history.pdf", 1_200_000, "RPSC", "RPSC Asst Prof History Paper II", "College Education", "History", "Paper II", "Pages 9-14");
  await seedDoc(p2GeoProof, "tg:103:P2G", "paper2_geography.pdf", 1_300_000, "RPSC", "RPSC Asst Prof Geography Paper II", "College Education", "Geography", "Paper II", "Pages 15-20");
  await seedDoc(commonProof, "tg:104:COMMON", "common_paper1.pdf", 900_000, "UGC", "UGC NET Common Paper I", "", "", "Paper I", "Pages 1-5");

  // 1. Standalone exam with verified staged PDF (6-15 MB preserved!)
  const standRes = await request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "RPSC Asst Prof Standalone Verified Exam",
      category: "State PSC",
      timeLimitMinutes: 120,
      questionCount: 100,
      syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=tg%3A100%3APARENT&name=combined_parent.pdf",
      syllabusFileName: "combined_parent.pdf",
      syllabusSizeBytes: 8_000_000,
    }),
  });
  assert.equal(standRes.status, 201);
  const standJson = await standRes.json();
  assert.equal(standJson.data.syllabusSizeBytes, 8_000_000);
  assert.equal(standJson.data.syllabusHash, shaParent);

  // 2, 3, 4, 5, 29. Bundle with parent PDF + child with Paper I + child with Paper II History + child with NO PDF
  const bundleRes = await request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "RPSC Asst Prof Bundle",
      category: "Teaching",
      timeLimitMinutes: 180,
      questionCount: 150,
      syllabus: "Parent syllabus text ONLY",
      syllabusOutline: "Parent outline ONLY",
      syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=tg%3A100%3APARENT&name=combined_parent.pdf",
      syllabusFileName: "combined_parent.pdf",
      syllabusSizeBytes: 8_000_000,
      boardName: "RPSC",
      post: "Assistant Professor",
      subExams: [
        {
          examName: "History Paper I",
          questionCount: 150,
          timeLimitMinutes: 180,
          subject: "History",
          paper: "Paper I",
          paperRole: "subject_specific",
          syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=tg%3A101%3AP1&name=paper1_history.pdf",
          syllabusPageRange: "Pages 3-8",
        },
        {
          examName: "History Paper II",
          questionCount: 150,
          timeLimitMinutes: 180,
          subject: "History",
          paper: "Paper II",
          paperRole: "subject_specific",
          syllabusUrl: "/api/admin/ai/syllabus-stage/preview?k=tg%3A102%3AP2H&name=paper2_history.pdf",
          syllabusPageRange: "Pages 9-14",
        },
        {
          examName: "Assistant Professor Unattached Child Paper",
          questionCount: 100,
          timeLimitMinutes: 120,
          subject: "Economics",
          paper: "Paper II",
        },
      ],
    }),
  });
  assert.equal(bundleRes.status, 201, await bundleRes.clone().text());
  const bJson = await bundleRes.json();
  const parentId = bJson.data.id;
  const p1 = bJson.data.subExams.find((s) => s.examName === "History Paper I");
  const p2h = bJson.data.subExams.find((s) => s.examName === "History Paper II");
  const unatt = bJson.data.subExams.find((s) => s.examName === "Assistant Professor Unattached Child Paper");
  assert.equal(p1.syllabusHash, shaP1);
  assert.equal(p1.syllabusSizeBytes, 1_100_000);
  assert.equal(p2h.syllabusHash, shaP2Hist);
  assert.equal(p2h.syllabusSizeBytes, 1_200_000);
  // Child without PDF MUST NOT inherit parent PDF, hash, size, text, or outline!
  assert.equal(unatt.syllabusUrl, "");
  assert.equal(unatt.syllabusFileName, "");
  assert.equal(unatt.syllabusSizeBytes, 0);
  assert.equal(unatt.syllabusUploadedAt, 0);
  assert.notEqual(unatt.syllabusHash, shaParent);
  const unattRow = sqlite.prepare("SELECT syllabus, syllabus_outline FROM exams WHERE id = ?").get(unatt.id);
  assert.equal(unattRow.syllabus, "");
  assert.equal(unattRow.syllabus_outline, "");

  // 18 & 19. share-sub-exams preserves independent child PDFs & only updates unattached child
  const shareRes = await request(`/api/exams/${parentId}/syllabus/share-sub-exams`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({}),
  });
  assert.equal(shareRes.status, 200);
  const shareJson = await shareRes.json();
  assert.equal(shareJson.data.sharedCount, 1);
  assert.equal(shareJson.data.skippedCount, 2);
  const p1After = sqlite.prepare("SELECT syllabus_hash FROM exams WHERE id = ?").get(p1.id);
  const unattAfter = sqlite.prepare("SELECT syllabus_hash, syllabus_size_bytes FROM exams WHERE id = ?").get(unatt.id);
  assert.equal(p1After.syllabus_hash, shaP1);
  assert.equal(unattAfter.syllabus_hash, shaParent);
  assert.equal(unattAfter.syllabus_size_bytes, 8_000_000);

  // 23. Injected D1 failure rolls back the complete bundle (zero partial parent or children)
  const failingD1 = {
    prepare: (sql) => d1.prepare(sql),
    batch: async () => {
      throw new Error("INJECTED_D1_BATCH_FAILURE");
    },
  };
  const failApp = makeApp(failingD1);
  const failRes = await failApp.request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      examName: "Rollback Bundle Exam",
      category: "Teaching",
      timeLimitMinutes: 120,
      questionCount: 100,
      subExams: [{ examName: "Child A", questionCount: 100, timeLimitMinutes: 120 }],
    }),
  });
  assert.ok(failRes.status >= 500);
  const ghostParent = sqlite.prepare("SELECT COUNT(*) AS c FROM exams WHERE exam_name = 'Rollback Bundle Exam'").get();
  const ghostChild = sqlite.prepare("SELECT COUNT(*) AS c FROM exams WHERE exam_name = 'Child A'").get();
  assert.equal(ghostParent.c, 0);
  assert.equal(ghostChild.c, 0);

  // 6, 7. Universal Common Paper I independent of subject + legacy Paper III compatibility
  await upsertOfficialDocument(d1, {
    ...commonProof,
    storageRef: "tg:104:COMMON",
    fileName: "common_paper1.pdf",
    fileSizeBytes: 900_000,
    boardName: "UGC",
    examName: "UGC NET Common Paper I",
    post: "Assistant Professor",
    paper: "Paper I",
    paperRole: "common",
    officialYear: 2026,
    sourceUrl: "https://ugcnet.nta.ac.in/common_paper1.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "Pages 1-5",
    docType: "syllabus",
    approvedAt: now + 100,
    revokedAt: null,
    nowMs: now + 100,
  });
  const commonLookup = await lookupOfficialDocumentByExam(d1, {
    examName: "UGC NET Common Paper I",
    boardName: "UGC",
    paper: "Paper I",
    paperRole: "common",
  });
  assert.ok(commonLookup);
  assert.equal(commonLookup.sha256, shaCommon);

  // Subject-specific query MUST NOT receive common Paper I
  const subjMiss = await lookupOfficialDocumentByExam(d1, {
    examName: "UGC NET History Paper I",
    boardName: "UGC",
    subject: "History",
    paper: "Paper I",
    paperRole: "subject_specific",
  });
  assert.equal(subjMiss, null);

  // 26. Non-admin student request cannot POST /api/exams or share-sub-exams (403)
  const studentApp = new Hono();
  studentApp.use("*", async (c, next) => {
    c.set("user", { uid: "stu-1", email: "stu@eve.test", isAdmin: false, isOwner: false, rights: [] });
    await next();
  });
  studentApp.route("/api/exams", examRoutes);
  const stuPost = await studentApp.request("/api/exams", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examName: "Hack", timeLimitMinutes: 60, questionCount: 50 }),
  }, makeEnv(d1));
  assert.equal(stuPost.status, 403);
});

test("S2A_sharedPdfPerLinkEvidenceRetrievalBytesSupersessionAndQueryPlans", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_781_000_000_000;
  seedOwner(sqlite, now);
  seedExam(sqlite, "ex_combo", "RPSC Assistant Professor History (Sanskrit Education)");
  seedExam(sqlite, "ex_other_a", "State PSC Exam");
  seedExam(sqlite, "ex_other_b", "State PSC Exam");
  seedExam(sqlite, "ex_foreign", "Foreign Unrelated Exam");

  const combinedPdfBytes = readableFixturePdf("",2026,"",9,{pageTexts:Array.from({length:9},(_,i)=>[
    "RPSC Assistant Professor History Sanskrit Education Mains Paper "+(i<4?"I":"II")+" Examination 2026 Syllabus",
    i<4?"Ancient India history and archaeological sources":"Modern India history and freedom movement",
    "Geography and environmental science fundamentals",
    "Constitutional law and public administration",
  ])});
  const p1OnlyBytes = readableFixturePdf("RPSC Assistant Professor History Sanskrit Education Paper I",2026,"", 4);
  const combinedSha = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", combinedPdfBytes)))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
  const p1Sha = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", p1OnlyBytes)))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  // 8, 9. Same SHA-256 PDF attached to Paper I (Pages 1-4) and Paper II (Pages 5-9) with independent evidence!
  await upsertOfficialDocument(d1, {
    sha256: combinedSha,
    storageRef: "tg:200:COMBO",
    fileName: "history_combined.pdf",
    fileSizeBytes: combinedPdfBytes.byteLength,
    boardName: "RPSC",
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    department: "Sanskrit Education",
    subject: "History",
    paper: "Paper I",
    paperRole: "subject_specific",
    stage: "Mains",
    officialYear: 2026,
    sourceUrl: "https://rpsc.rajasthan.gov.in/history_combined.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
    syllabusPageRange: "Pages 1-4",
    sectionLabel: "Ancient India",
    ...await verifiedFixtureProof(combinedPdfBytes,{heading:"RPSC Assistant Professor History Sanskrit Education Mains Paper I",sourceUrl:"https://rpsc.rajasthan.gov.in/history_combined.pdf",year:2026,target:{paper:"Paper I",subject:"History"}}),
    docType: "syllabus",
    approvedAt: now,
    revokedAt: null,
    nowMs: now,
  });
  await upsertOfficialDocument(d1, {
    sha256: combinedSha,
    storageRef: "tg:200:COMBO",
    fileName: "history_paper2_view.pdf",
    fileSizeBytes: combinedPdfBytes.byteLength,
    boardName: "RPSC",
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    department: "Sanskrit Education",
    subject: "History",
    paper: "Paper II",
    paperRole: "subject_specific",
    stage: "Mains",
    officialYear: 2026,
    sourceUrl: "https://rpsc.rajasthan.gov.in/history_combined.pdf",
    captureMethod: "admin_upload",
    verificationStatus: "admin_uploaded",
    syllabusPageRange: "Pages 5-9",
    sectionLabel: "Modern India",
    ...await verifiedFixtureProof(combinedPdfBytes,{heading:"RPSC Assistant Professor History Sanskrit Education Mains Paper II",sourceUrl:"https://rpsc.rajasthan.gov.in/history_combined.pdf",year:2026,manual:true,target:{paper:"Paper II",subject:"History"}}),
    docType: "syllabus",
    approvedAt: now + 10,
    revokedAt: null,
    nowMs: now + 10,
  });

  // Verify Paper I kept its own page range & section label AND was NOT overwritten by Paper II!
  const p1Doc = await lookupOfficialDocumentByExam(d1, {
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    department: "Sanskrit Education",
    subject: "History",
    paper: "Paper I",
    stage: "Mains",
  });
  const p2Doc = await lookupOfficialDocumentByExam(d1, {
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    department: "Sanskrit Education",
    subject: "History",
    paper: "Paper II",
    stage: "Mains",
  });
  assert.ok(p1Doc && p2Doc);
  assert.equal(p1Doc.syllabusPageRange, "Pages 1-4");
  assert.equal(p1Doc.sectionLabel, "Ancient India");
  assert.equal(p1Doc.verificationStatus, "verified_official");
  assert.equal(p2Doc.syllabusPageRange, "Pages 5-9");
  assert.equal(p2Doc.sectionLabel, "Modern India");
  assert.equal(p2Doc.verificationStatus, "admin_uploaded");

  // 24. Duplicate attach/link remains idempotent (no duplicate rows)
  await upsertOfficialDocument(d1, {
    sha256: combinedSha,
    storageRef: "tg:200:COMBO",
    fileName: "history_combined.pdf",
    fileSizeBytes: combinedPdfBytes.byteLength,
    boardName: "RPSC",
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    department: "Sanskrit Education",
    subject: "History",
    paper: "Paper I",
    paperRole: "subject_specific",
    stage: "Mains",
    officialYear: 2026,
    syllabusPageRange: "Pages 1-4",
    docType: "syllabus",
    approvedAt: now + 20,
    revokedAt: null,
    nowMs: now + 20,
  });
  const p1LinkCnt = sqlite.prepare("SELECT COUNT(*) AS c FROM official_document_links WHERE exam_id = 'ex_combo' AND paper_key = '1'").get();
  assert.equal(p1LinkCnt.c, 1);

  // 13. Independent exam_id rows sharing equivalent logical metadata DO NOT supersede each other
  const edA=await currentFixtureProof(readableFixturePdf("State PSC Exam",2025),{heading:"State PSC Exam",sourceUrl:"",year:2025,manual:true});
  const edB=await currentFixtureProof(readableFixturePdf("State PSC Exam",2026),{heading:"State PSC Exam",sourceUrl:"",year:2026,manual:true});
  const shaEdA=edA.sha256, shaEdB=edB.sha256;
  await upsertOfficialDocument(d1, {
    ...edA,
    storageRef: "tg:301:EXA",
    fileName: "exa.pdf",
    fileSizeBytes: 5000,
    boardName: "State PSC",
    examId: "ex_other_a",
    examName: "State PSC Exam",
    officialYear: 2025,
    docType: "syllabus",
    approvedAt: now,
    revokedAt: null,
    nowMs: now,
  });
  await upsertOfficialDocument(d1, {
    ...edB,
    storageRef: "tg:302:EXB",
    fileName: "exb.pdf",
    fileSizeBytes: 5000,
    boardName: "State PSC",
    examId: "ex_other_b",
    examName: "State PSC Exam",
    officialYear: 2026,
    docType: "syllabus",
    approvedAt: now + 100,
    revokedAt: null,
    nowMs: now + 100,
  });
  const linkA = sqlite.prepare("SELECT is_latest FROM official_document_links WHERE exam_id = 'ex_other_a'").get();
  const linkB = sqlite.prepare("SELECT is_latest FROM official_document_links WHERE exam_id = 'ex_other_b'").get();
  assert.equal(linkA.is_latest, 1);
  assert.equal(linkB.is_latest, 1);

  // 16 & 17. GET /api/exams/:id/syllabus serves exact linked PDF bytes + rejects foreign ref
  sqlite.prepare("UPDATE exams SET syllabus_url = ?, syllabus_file_name = 'default_p1.pdf' WHERE id = 'ex_combo'")
    .run("/api/exams/ex_combo/syllabus?k=tg%3A201%3AP1ONLY&v=1");
  await upsertOfficialDocument(d1, {
    ...await verifiedFixtureProof(p1OnlyBytes,{heading:"RPSC Assistant Professor History Sanskrit Education Paper I",sourceUrl:"",manual:true,year:2026}),
    storageRef: "tg:201:P1ONLY",
    fileName: "default_p1.pdf",
    fileSizeBytes: p1OnlyBytes.byteLength,
    boardName: "RPSC",
    examId: "ex_combo",
    examName: "RPSC Assistant Professor History (Sanskrit Education)",
    paper: "Paper I",
    subject: "History",
    docType: "syllabus",
    approvedAt: now,
    revokedAt: null,
    nowMs: now,
  });

  const { request } = makeApp(d1);
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    const s = String(url);
    if (s.includes("getFile")) {
      const fileId = new URL(s).searchParams.get("file_id") || "";
      return new Response(JSON.stringify({ ok: true, result: { file_path: `${fileId}.pdf` } }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    if (s.includes("P1ONLY")) return mockResponsePdf(p1OnlyBytes);
    if (s.includes("COMBO")) return mockResponsePdf(combinedPdfBytes);
    return new Response("Not Found", { status: 404 });
  };
  try {
    // Requesting explicitly linked combo ref MUST return combo bytes (NOT default P1ONLY!)
    const comboDl = await request("/api/exams/ex_combo/syllabus?k=tg%3A200%3ACOMBO");
    assert.equal(comboDl.status, 200);
    const dlBytes = new Uint8Array(await comboDl.arrayBuffer());
    const dlSha = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", dlBytes)))
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
    assert.equal(dlSha, combinedSha);

    // Foreign ref MUST be rejected (404) even if it exists in Vault under another exam!
    const foreignDl = await request("/api/exams/ex_foreign/syllabus?k=tg%3A200%3ACOMBO");
    assert.equal(foreignDl.status, 404);
  } finally {
    globalThis.fetch = origFetch;
  }

  // Verify EXPLAIN QUERY PLAN uses indexes for link lookup
  const qp = sqlite
    .prepare(
      `EXPLAIN QUERY PLAN
       SELECT d.storage_ref FROM official_document_links l
       JOIN official_documents d ON d.id = l.document_id
       WHERE l.exam_id = ? AND d.storage_ref = ?`
    )
    .all("ex_combo", "tg:200:COMBO");
  const qpText = qp.map((r) => r.detail || "").join(" | ");
  assert.match(qpText, /SEARCH/i);
});

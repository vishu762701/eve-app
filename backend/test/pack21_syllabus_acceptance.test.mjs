import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { examRoutes } from "../src/routes/exams.ts";
import {
  listOfficialDocumentVersions,
  lookupOfficialDocumentByExam,
  lookupOfficialDocumentsForExam,
  stageOfficialSyllabusPdf,
  upsertOfficialDocument,
} from "../src/services/adminSyllabusCopilot.ts";
import {
  OFFICIAL_BOARD_ADAPTERS,
  resolveBoardAdaptersForExam,
} from "../src/services/officialBoardAdapters.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";
import {
  decidePendingSyllabusUpdate,
  runDailySyllabusFreshnessCheck,
  selectBoardsForFreshnessRun,
} from "../src/services/syllabusFreshnessMonitor.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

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

test("Pack21_R1_boardAdaptersCoverAll11BoardsAndDiscoverOfficialSyllabiFirst", async () => {
  const expectedBoards = [
    ["RPSC Assistant Professor History", "rpsc"],
    ["RSSB CET Graduation Level", "rssb"],
    ["Rajasthan Police Constable", "raj_police"],
    ["UPSC Civil Services Examination", "upsc"],
    ["SSC CGL Tier I", "ssc"],
    ["JEE Main 2026", "nta"],
    ["NEET UG Syllabus NMC", "nmc"],
    ["RRB NTPC CBT", "rrb"],
    ["IBPS PO CRP", "ibps"],
    ["SBI PO Prelims", "sbi"],
    ["RBSE REET Level 1", "rbse_reet"],
  ];

  assert.equal(OFFICIAL_BOARD_ADAPTERS.length >= 11, true);
  for (const [examName, expectedId] of expectedBoards) {
    const resolved = resolveBoardAdaptersForExam(examName);
    assert.ok(resolved.length >= 1, `Expected adapter for ${examName}`);
    assert.equal(resolved[0].id, expectedId, `Expected primary adapter ${expectedId} for ${examName}`);
  }

  // Also test dedicated board listing discovery for UPSC, RRB, IBPS, SBI sbi.bank.in, JEE Main, NEET/NMC
  const boardChecks = [
    {
      examName: "UPSC CSE Prelims & Mains",
      boardName: "UPSC",
      listingHost: "upsc.gov.in",
      pdfUrl: "https://upsc.gov.in/sites/default/files/CSM-2025-Syllabus.pdf",
      expectedAdapter: "upsc",
      docBoard: "UPSC",
      post: "Civil Services Examination",
      samples: [
        { page: 1, text: "General Studies Paper I Indian Heritage Culture History Geography" },
        { page: 2, text: "General Studies Paper II Governance Constitution Polity Social Justice" },
        { page: 3, text: "CSAT Comprehension Logical Reasoning Analytical Ability Data Interpretation" },
      ],
    },
    {
      examName: "JEE Main 2026",
      boardName: "NTA",
      listingHost: "jeemain.nta.nic.in",
      pdfUrl: "https://jeemain.nta.nic.in/document/jee-main-2026-syllabus.pdf",
      expectedAdapter: "nta",
      docBoard: "National Testing Agency",
      post: "JEE Main",
      samples: [
        { page: 1, text: "Mathematics Sets Relations Complex Numbers Matrices Determinants Calculus" },
        { page: 2, text: "Physics Kinematics Laws of Motion Electrostatics Current Electricity Optics" },
        { page: 3, text: "Chemistry Atomic Structure Chemical Bonding Thermodynamics Organic Compounds" },
      ],
    },
    {
      examName: "NEET UG 2026",
      boardName: "NTA",
      listingHost: "nmc.org.in",
      pdfUrl: "https://www.nmc.org.in/MCIRest/open/getDocument?path=/Documents/Public/Portal/LatestNews/NEET-UG-2026-Syllabus.pdf",
      expectedAdapter: "nmc",
      docBoard: "National Medical Commission",
      post: "NEET UG",
      samples: [
        { page: 1, text: "Physics Physical World Measurement Kinematics Work Energy Power Optics" },
        { page: 2, text: "Chemistry Basic Concepts Chemical Bonding Equilibrium Hydrocarbons" },
        { page: 3, text: "Biology Diversity in Living World Genetics Biotechnology Human Physiology" },
      ],
    },
    {
      examName: "RRB NTPC 2026",
      boardName: "RRB",
      listingHost: "rrbcdg.gov.in",
      pdfUrl: "https://www.rrbcdg.gov.in/uploads/2026/CEN-NTPC-Syllabus.pdf",
      expectedAdapter: "rrb",
      docBoard: "Railway Recruitment Board",
      post: "NTPC",
      samples: [
        { page: 1, text: "Mathematics Number System Decimals Fractions LCM HCF Ratio Percentage" },
        { page: 2, text: "General Intelligence Reasoning Analogies Coding Decoding Puzzles Venn Diagrams" },
        { page: 3, text: "General Awareness Current Events Indian Railways History Geography Polity" },
      ],
    },
    {
      examName: "IBPS PO 2026",
      boardName: "IBPS",
      listingHost: "ibps.in",
      pdfUrl: "https://www.ibps.in/wp-content/uploads/CRP-PO-MT-Syllabus-2026.pdf",
      expectedAdapter: "ibps",
      docBoard: "IBPS",
      post: "Probationary Officer",
      samples: [
        { page: 1, text: "Reasoning & Computer Aptitude Seating Arrangement Syllogism Input Output" },
        { page: 2, text: "Data Analysis & Interpretation Bar Graphs Pie Charts Probability Quantitative" },
        { page: 3, text: "General Economy & Banking Awareness RBI Monetary Policy Financial Markets" },
      ],
    },
    {
      examName: "SBI PO 2026",
      boardName: "SBI",
      listingHost: "sbi.bank.in",
      pdfUrl: "https://sbi.bank.in/documents/careers/SBI-PO-2026-Notification-Syllabus.pdf",
      expectedAdapter: "sbi",
      docBoard: "State Bank of India",
      post: "SBI PO",
      samples: [
        { page: 1, text: "English Language Reading Comprehension Cloze Test Para Jumbles Error Spotting" },
        { page: 2, text: "Quantitative Aptitude Number Series Data Sufficiency Simplification Arithmetic" },
        { page: 3, text: "Reasoning Ability Coding Decoding Blood Relations Seating Arrangements" },
      ],
    },
  ];

  const { d1, sqlite } = isolatedD1();
  const now = 1_776_000_000_000;
  seedOwner(sqlite, now);
  const env = makeEnv(d1);

  for (const check of boardChecks) {
    const pdfBytes = makePdfBytes(check.expectedAdapter + "-" + check.post);
    const origFetch = globalThis.fetch;
    const requestedUrls = [];
    globalThis.fetch = async (url) => {
      const s = String(url);
      if (s.includes("api.telegram.org") && s.includes("/sendDocument")) {
        return new Response(
          JSON.stringify({ ok: true, result: { message_id: 901, document: { file_id: `BQ_${check.expectedAdapter}` } } }),
          { status: 200, headers: { "content-type": "application/json" } }
        );
      }
      requestedUrls.push(s);
      if (s === check.pdfUrl) {
        return mockResponsePdf(pdfBytes);
      }
      if (s.includes(check.listingHost)) {
        return mockResponseHtml(
          `<html><body><a href="${check.pdfUrl}">${check.examName} Official Syllabus PDF 2026</a></body></html>`
        );
      }
      return new Response("Not Found", { status: 404 });
    };

    try {
      const res = await stageOfficialSyllabusPdf(
        env,
        { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] },
        { examName: check.examName, boardName: check.boardName, officialYear: 2026 },
        {
          now: () => now,
          classifyOfficialPdf: async () => ({
            modelUsed: "recorded-json",
            classification: {
              doc_type: "syllabus",
              is_original_govt_document: true,
              has_third_party_branding: false,
              page1_heading: `${check.docBoard} - ${check.examName} Syllabus 2026`,
              board: check.docBoard,
              department: "",
              post: check.post,
              level: "",
              subject: "",
              paper: "",
              advt_no: "01/2026",
              issue_date: "2026-02-01",
              cycle_year: 2026,
              syllabus_pages: [1, 4],
              topic_samples: check.samples,
            },
          }),
        }
      );

      assert.equal(res.staged, true, `Expected staged=true for ${check.examName}, got ${res.reason}`);
      assert.equal(res.verificationStatus, "verified_official", `Expected verified_official for ${check.examName}`);
      assert.equal(res.adapterId, check.expectedAdapter, `Expected adapterId=${check.expectedAdapter} for ${check.examName}`);
      assert.ok(
        requestedUrls.some((u) => u.includes(check.listingHost)),
        `Expected board adapter listing URL on ${check.listingHost} to be checked first`
      );
    } finally {
      globalThis.fetch = origFetch;
    }
  }
});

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
      pdfBytes: makePdfBytes(c.id),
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
      assert.equal(res.errorCode, c.expectedErrorCode, `Scenario ${c.id}: expected errorCode ${c.expectedErrorCode}`);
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

  const histP1 = makePdfBytes("ap_history_p1");
  const histP2 = makePdfBytes("ap_history_p2");
  const collegeP3 = makePdfBytes("ap_college_p3");
  const combinedNotif = makePdfBytes("combined_notif_ras_si");
  const rasOld = makePdfBytes("ras_2023");
  const rasRevised = makePdfBytes("ras_2025_revised");

  const sha = async (bytes) => {
    const digest = await crypto.subtle.digest("SHA-256", bytes);
    return Array.from(new Uint8Array(digest))
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  };

  // Upsert AP History Paper I, Paper II, and shared College Education Paper III
  const dP1 = await upsertOfficialDocument(d1, {
    sha256: await sha(histP1),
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
    sha256: await sha(histP2),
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
    sha256: await sha(collegeP3),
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
    sha256: await sha(combinedNotif),
    storageRef: "tg:doc_combined_notif",
    fileName: "Combined_Notification_2025.pdf",
    fileSizeBytes: combinedNotif.byteLength,
    boardName: "RPSC",
    examName: "RPSC Combined Notification",
    officialYear: 2025,
    sourceUrl: "https://rpsc.rajasthan.gov.in/Static/Syllabus/Combined_2025.pdf",
    captureMethod: "worker_fetch",
    verificationStatus: "verified_official",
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
    sha256: await sha(rasOld),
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
    sha256: await sha(rasRevised),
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

test("Pack21_R3_dailyRoundRobinFreshnessCronAlertsOwnerWithoutSilentOverwriteUntilApproved", async () => {
  const { d1, sqlite } = isolatedD1();
  const now = 1_776_300_000_000;
  seedOwner(sqlite, now);
  seedExam(sqlite, "ex_ras_live", "RPSC RAS", "Administrative");
  // Attach existing live syllabus to ex_ras_live
  sqlite
    .prepare(
      `UPDATE exams
       SET syllabus_url = '/api/exams/ex_ras_live/syllabus?k=tg:live_old_ras&v=1',
           syllabus_file_name = 'RAS_2024_Old.pdf',
           syllabus_hash = 'oldlivehash2024'
       WHERE id = 'ex_ras_live'`
    )
    .run();

  const { request, env } = makeApp(d1);

  // Day 1 selection picks first 2 boards (rpsc, rssb)
  const day1Boards = await selectBoardsForFreshnessRun(d1, { boardsPerRun: 2 });
  assert.equal(day1Boards.length, 2);
  assert.deepEqual(
    day1Boards.map((b) => b.id),
    ["rpsc", "rssb"]
  );

  const newRasPdf = makePdfBytes("ras_2026_new_edition");
  const rpscHtml = `
    <html><body>
      <a href="https://rpsc.rajasthan.gov.in/Static/PressNotes/RAS_Interview_Schedule.pdf">RAS Interview Press Note 2026</a>
      <a href="https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Revised_2026_Syllabus.pdf">RPSC RAS Revised Syllabus 2026</a>
    </body></html>
  `;
  const rssbHtml = `<html><body><p>No syllabus updates today</p></body></html>`;

  const telegramAlerts = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const s = String(url);
    if (s.includes("api.telegram.org") && s.includes("/sendDocument")) {
      return new Response(
        JSON.stringify({ ok: true, result: { message_id: 777, document: { file_id: "BQ_PENDING_RAS_2026" } } }),
        { status: 200, headers: { "content-type": "application/json" } }
      );
    }
    if (s.includes("api.telegram.org") && s.includes("/sendMessage")) {
      const payload = JSON.parse(String(init?.body || "{}"));
      telegramAlerts.push(payload);
      return new Response(JSON.stringify({ ok: true, result: { message_id: 778 } }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    if (s === "https://rpsc.rajasthan.gov.in/Static/Syllabus/RAS_Revised_2026_Syllabus.pdf") {
      return mockResponsePdf(newRasPdf);
    }
    if (s.startsWith("https://rpsc.rajasthan.gov.in/")) {
      return mockResponseHtml(rpscHtml);
    }
    if (s.startsWith("https://rssb.rajasthan.gov.in/")) {
      return mockResponseHtml(rssbHtml);
    }
    return new Response("Not Found", { status: 404 });
  };

  let cronRes;
  try {
    cronRes = await runDailySyllabusFreshnessCheck(env, now, {
      boardsPerRun: 2,
      classifier: async () => ({
        modelUsed: "recorded-json",
        classification: {
          doc_type: "syllabus",
          is_original_govt_document: true,
          has_third_party_branding: false,
          page1_heading: "Rajasthan Public Service Commission - RAS Revised Syllabus 2026",
          board: "RPSC",
          department: "",
          post: "RAS",
          level: "",
          subject: "",
          paper: "",
          advt_no: "01/2026",
          issue_date: "2026-08-01",
          cycle_year: 2026,
          syllabus_pages: [1, 8],
          topic_samples: [
            { page: 1, text: "History Art Culture Heritage of Rajasthan & India" },
            { page: 2, text: "Indian Constitution Political System Public Administration" },
            { page: 3, text: "Economic Concepts Budget Banking Science and Technology" },
          ],
        },
      }),
    });
  } finally {
    globalThis.fetch = origFetch;
  }

  assert.equal(cronRes.checkedBoards.length, 2);
  assert.equal(cronRes.pendingCreated.length, 1, "Only valid new syllabus should queue; press note must be ignored");
  assert.equal(cronRes.alertsSent, 1);
  assert.equal(telegramAlerts.length, 1);
  assert.match(telegramAlerts[0].text, /New Official Syllabus Update Pending Approval/);
  assert.match(telegramAlerts[0].text, /NOT modified/);

  // CRITICAL INVARIANT: Live exam MUST NOT be silently overwritten!
  const liveExamBefore = sqlite.prepare("SELECT syllabus_hash, syllabus_file_name FROM exams WHERE id = 'ex_ras_live'").get();
  assert.equal(liveExamBefore.syllabus_hash, "oldlivehash2024");
  assert.equal(liveExamBefore.syllabus_file_name, "RAS_2024_Old.pdf");

  // Pending document must NOT leak into approved lookupOfficialDocumentByExam before admin approval
  const unapprovedLookup = await lookupOfficialDocumentByExam(d1, { examId: "ex_ras_live", examName: "RPSC RAS" });
  assert.equal(unapprovedLookup, null);

  // Day 2 selection rotates to next 2 boards (raj_police, rbse_reet)
  const day2Boards = await selectBoardsForFreshnessRun(d1, { boardsPerRun: 2 });
  assert.deepEqual(
    day2Boards.map((b) => b.id),
    ["raj_police", "rbse_reet"]
  );

  // Admin lists pending updates via HTTP
  const pendingListRes = await request("/api/admin/ai/syllabus-updates?status=pending");
  assert.equal(pendingListRes.status, 200);
  const pendingListJson = await pendingListRes.json();
  assert.equal(pendingListJson.data.updates.length, 1);
  const pendingId = pendingListJson.data.updates[0].id;

  // Admin explicitly approves the pending update -> attaches & promotes to verified_official
  const approveRes = await request(`/api/admin/ai/syllabus-updates/${encodeURIComponent(pendingId)}/decision`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ decision: "approve", examId: "ex_ras_live", attachToExam: true }),
  });
  assert.equal(approveRes.status, 200);
  const approveJson = await approveRes.json();
  assert.equal(approveJson.data.update.status, "approved");
  assert.equal(approveJson.data.attachedExamId, "ex_ras_live");

  const liveExamAfter = sqlite.prepare("SELECT syllabus_hash, syllabus_file_name FROM exams WHERE id = 'ex_ras_live'").get();
  assert.notEqual(liveExamAfter.syllabus_hash, "oldlivehash2024");
  assert.equal(liveExamAfter.syllabus_file_name, "RAS_Revised_2026_Syllabus.pdf");

  // Approved lookup now resolves verified_official
  const approvedLookup = await lookupOfficialDocumentByExam(d1, { examId: "ex_ras_live", examName: "RPSC RAS" });
  assert.ok(approvedLookup);
  assert.equal(approvedLookup.verificationStatus, "verified_official");

  // Also test dismiss path leaves exams completely unchanged
  sqlite
    .prepare(
      `INSERT INTO syllabus_pending_updates (
         id, board_id, board_name, source_url, file_name, sha256, storage_ref,
         detected_exam_name, status, created_at, updated_at
       ) VALUES ('supd_dismiss_test', 'ssc', 'SSC', 'https://ssc.gov.in/old.pdf', 'old.pdf', 'abc123', 'tg:x', 'SSC CGL', 'pending', ?, ?)`
    )
    .run(now, now);
  const dismissRes = await decidePendingSyllabusUpdate(
    d1,
    { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true, isOwner: true, rights: ["manage_exams"] },
    "supd_dismiss_test",
    { decision: "dismiss" },
    { now: () => now + 1000 }
  );
  assert.equal(dismissRes.update.status, "dismissed");
  assert.equal(dismissRes.attachedExamId, null);
});

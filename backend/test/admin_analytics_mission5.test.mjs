import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function createTestHarness() {
  const { d1 } = isolatedD1();
  const activeUser = {
    uid: "owner-1",
    email: OWNER_EMAIL,
    displayName: "EVE Owner",
    isAdmin: true,
    emailVerified: true,
  };

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", activeUser);
    await next();
  });
  app.route("/api/admin", adminRoutes);

  const env = { DB: d1, OWNER_EMAILS: OWNER_EMAIL };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  const setUser = (uid, email, isAdmin = false) => {
    activeUser.uid = uid;
    activeUser.email = email;
    activeUser.isAdmin = isAdmin;
  };

  return { d1, env, req, setUser };
}

test("Mission 5 Analytics Routes: Empty DB returns 200 with zeroed metrics (no NaN/500)", async () => {
  const { d1, req } = createTestHarness();
  await d1
    .prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)")
    .bind(OWNER_EMAIL, Date.now())
    .run();

  const endpoints = [
    "/api/admin/analytics/weak-topics",
    "/api/admin/analytics/weak-topics?examId=missing_exam",
    "/api/admin/analytics/funnel",
    "/api/admin/analytics/question-quality",
    "/api/admin/analytics/content-gaps",
    "/api/admin/analytics/revenue",
  ];

  for (const path of endpoints) {
    const res = await req(path);
    assert.equal(res.status, 200, `${path} should return 200 on empty DB`);
    const body = await res.json();
    assert.equal(body.success, true);
    assert.ok(body.data && typeof body.data === "object");
  }

  const funnel = (await (await req("/api/admin/analytics/funnel")).json()).data;
  assert.equal(funnel.totalStudents, 0);
  assert.equal(funnel.activationRatePct, 0);
  assert.equal(funnel.sessionCompletionRatePct, 0);

  const revenue = (await (await req("/api/admin/analytics/revenue")).json()).data;
  assert.equal(revenue.grossRevenueInr, 0);
  assert.equal(revenue.orderSuccessRatePct, 0);
  assert.equal(revenue.currency, "INR");
});

test("Mission 5 Analytics Routes: RBAC enforces view_analytics_logs and manage_premium strictly", async () => {
  const { d1, req, setUser } = createTestHarness();
  const now = Date.now();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind("analyst@eve.test", now).run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .bind("analyst@eve.test", JSON.stringify(["view_analytics_logs"]), "Analyst", now)
    .run();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind("limited@eve.test", now).run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .bind("limited@eve.test", JSON.stringify(["manage_banners"]), "Content Mod", now)
    .run();
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind("billing@eve.test", now).run();
  await d1
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .bind("billing@eve.test", JSON.stringify(["manage_premium"]), "Billing Admin", now)
    .run();

  // Student blocked everywhere
  setUser("stu-1", "student@eve.test", false);
  for (const path of [
    "/api/admin/analytics/weak-topics",
    "/api/admin/analytics/funnel",
    "/api/admin/analytics/question-quality",
    "/api/admin/analytics/content-gaps",
    "/api/admin/analytics/revenue",
  ]) {
    const res = await req(path);
    assert.equal(res.status, 403, `Student must get 403 on ${path}`);
  }

  // Admin without view_analytics_logs blocked
  setUser("lim-1", "limited@eve.test", true);
  assert.equal((await req("/api/admin/analytics/weak-topics")).status, 403);
  assert.equal((await req("/api/admin/analytics/funnel")).status, 403);
  assert.equal((await req("/api/admin/analytics/question-quality")).status, 403);
  assert.equal((await req("/api/admin/analytics/content-gaps")).status, 403);
  assert.equal((await req("/api/admin/analytics/revenue")).status, 403);

  // Analyst gets analytics but is blocked on revenue
  setUser("ana-1", "analyst@eve.test", true);
  assert.equal((await req("/api/admin/analytics/weak-topics")).status, 200);
  assert.equal((await req("/api/admin/analytics/funnel")).status, 200);
  assert.equal((await req("/api/admin/analytics/question-quality")).status, 200);
  assert.equal((await req("/api/admin/analytics/content-gaps")).status, 200);
  assert.equal((await req("/api/admin/analytics/revenue")).status, 403);

  // Billing admin gets revenue only
  setUser("bil-1", "billing@eve.test", true);
  assert.equal((await req("/api/admin/analytics/revenue")).status, 200);
  assert.equal((await req("/api/admin/analytics/funnel")).status, 403);
});

test("Mission 5 Analytics Routes: Weak topics, Funnel, Question Quality, Content Gaps, Revenue exact math", async () => {
  const { d1, req } = createTestHarness();
  const now = Date.now();
  const day = 24 * 60 * 60 * 1000;
  await d1.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").bind(OWNER_EMAIL, now).run();

  // Seed users: 3 active (2 active in 7d, 1 stale 20d, 1 stale 45d => 4 active total? Let's do 3 active + 1 disabled)
  await d1
    .prepare("INSERT INTO users (id, email, display_name, category, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .bind("u1", "u1@eve.test", "U1", "SSC", now - 60 * day, now - 1 * day, 0)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, category, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .bind("u2", "u2@eve.test", "U2", "SSC", now - 60 * day, now - 15 * day, 0)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, category, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .bind("u3", "u3@eve.test", "U3", "SSC", now - 60 * day, now - 40 * day, 0)
    .run();
  await d1
    .prepare("INSERT INTO users (id, email, display_name, category, created_at, last_active, disabled) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .bind("u4", "u4@eve.test", "Disabled", "SSC", now - 60 * day, now - 1 * day, 1)
    .run();

  // Seed exams:
  // exam_a: has syllabus + question + attempt
  // exam_b: no syllabus, 0 questions/tests, last_generation_status='failed', 0 attempts
  // exam_c: paused, has generated test pending, 0 attempts
  // exam_arch: archived (must be excluded from content gaps)
  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, syllabus_file_name, publish_mode, last_generation_status, last_generation_error)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("exam_a", "SSC CGL", "SSC", "cgl.pdf", "live", "success", "")
    .run();
  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, syllabus_file_name, publish_mode, last_generation_status, last_generation_error)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("exam_b", "UPSC Pre", "UPSC", "", "live", "failed", "Rate limit exceeded")
    .run();
  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, syllabus_file_name, publish_mode, last_generation_status, last_generation_error)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("exam_c", "Banking Clerk", "Banking", "", "paused", "idle", "")
    .run();
  await d1
    .prepare(
      `INSERT INTO exams (id, exam_name, category, syllabus_file_name, publish_mode, last_generation_status, last_generation_error)
       VALUES (?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("exam_arch", "Old Exam", "Other", "", "archived", "failed", "Old")
    .run();

  await d1
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("q1", "exam_a", "Trigonometry Q1", "1", "2", "3", "4", "A", "Trigonometry")
    .run();
  await d1
    .prepare(
      `INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer, topic)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("q2", "exam_a", "Polity Q2", "X", "Y", "Z", "W", "B", "Polity")
    .run();

  await d1
    .prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("gt1", "exam_c", "Banking Clerk", "Test 1", "Draft Test", now, "paused", 20)
    .run();

  // Seed attempt sessions: 3 sessions (u1 completed x2 -> repeat, u2 abandoned)
  await d1
    .prepare("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds) VALUES (?, ?, ?, ?, ?)")
    .bind("s1", "u1", "exam_a", now - 200_000, 1800)
    .run();
  await d1
    .prepare("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds) VALUES (?, ?, ?, ?, ?)")
    .bind("s2", "u1", "exam_a__t1", now - 100_000, 1800)
    .run();
  await d1
    .prepare("INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds) VALUES (?, ?, ?, ?, ?)")
    .bind("s3", "u2", "exam_a", now - 150_000, 1800)
    .run();

  // Attempts for u1 only (one on exam_a, one on exam_a__t1)
  await d1
    .prepare(
      `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, counted)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("att1", "u1", "U1", "exam_a", "SSC CGL", "SSC", 1, 2, 1, 1, 0, now - 180_000, 1)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, counted)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("att2", "u1", "U1", "exam_a__t1", "SSC CGL Test 1", "SSC", 1, 2, 1, 1, 0, now - 80_000, 1)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, counted)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("att3", "u3", "U3", "exam_a", "SSC CGL", "SSC", 0, 2, 0, 2, 0, now - 50_000, 1)
    .run();

  // Answers:
  // q1 (Trigonometry): 3 attempts -> 0 correct, 3 wrong, time=3s each (high_error_rate + anomaly_too_fast + student_flagged)
  // q2 (Polity): 3 attempts -> 2 correct, 1 unattempted, time=20s each
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa1", "att1", "q1", 1, "Trigonometry Q1", "B", "2", "A", "1", "Trigonometry", 3)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa2", "att2", "q1", 1, "Trigonometry Q1", "C", "3", "A", "1", "Trigonometry", 3)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa3", "att3", "q1", 1, "Trigonometry Q1", "D", "4", "A", "1", "Trigonometry", 3)
    .run();

  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa4", "att1", "q2", 2, "Polity Q2", "B", "Y", "B", "Y", "Polity", 20)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa5", "att2", "q2", 2, "Polity Q2", "B", "Y", "B", "Y", "Polity", 20)
    .run();
  await d1
    .prepare(
      `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic, time_taken_seconds)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("aa6", "att3", "q2", 2, "Polity Q2", "", "", "B", "Y", "Polity", 20)
    .run();

  await d1
    .prepare(
      `INSERT INTO question_reports (id, question_id, exam_id, exam_name, question_text, reason, comment, student_id, student_email, timestamp, status, report_type)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind("rep1", "q1", "exam_a", "SSC CGL", "Trigonometry Q1", "Wrong options", "", "u1", "u1@eve.test", now, "pending", "question")
    .run();

  // Seed orders & entitlements
  await d1
    .prepare(
      `INSERT INTO premium_orders (id, user_id, plan_name, amount, currency, payment_method, status, created_at, expires_at, paid_at)
       VALUES (?, ?, ?, ?, 'INR', 'upi', ?, ?, ?, ?)`
    )
    .bind("ord1", "u1", "Pro", 199, "SUCCESS", now - 2 * day, now + day, now - 2 * day)
    .run();
  await d1
    .prepare(
      `INSERT INTO premium_orders (id, user_id, plan_name, amount, currency, payment_method, status, created_at, expires_at, paid_at)
       VALUES (?, ?, ?, ?, 'INR', 'upi', ?, ?, ?, ?)`
    )
    .bind("ord2", "u2", "Pro", 99, "SUCCESS", now - 20 * day, now - day, now - 20 * day)
    .run();
  await d1
    .prepare(
      `INSERT INTO premium_orders (id, user_id, plan_name, amount, currency, payment_method, status, created_at, expires_at, paid_at)
       VALUES (?, ?, ?, ?, 'INR', 'upi', ?, ?, ?, ?)`
    )
    .bind("ord3", "u3", "Pro", 99, "FAILED", now - 1 * day, now, 0)
    .run();
  await d1
    .prepare(
      `INSERT INTO premium_entitlements (user_id, activated_at, expires_at, is_lifetime, status, created_at, updated_at)
       VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)`
    )
    .bind("u1", now - 2 * day, now + 3 * day, 0, now, now)
    .run();
  await d1
    .prepare(
      `INSERT INTO premium_entitlements (user_id, activated_at, expires_at, is_lifetime, status, created_at, updated_at)
       VALUES (?, ?, NULL, ?, 'ACTIVE', ?, ?)`
    )
    .bind("u2", now - 20 * day, 1, now, now)
    .run();

  // 1. Weak topics assertion
  const weakBody = await (await req("/api/admin/analytics/weak-topics?examId=exam_a")).json();
  assert.equal(weakBody.data.totalTopics, 2);
  assert.equal(weakBody.data.topics[0].topic, "Trigonometry");
  assert.equal(weakBody.data.topics[0].accuracyPct, 0);
  assert.equal(weakBody.data.topics[0].wrongCount, 3);
  assert.equal(weakBody.data.topics[0].avgTimeSeconds, 3);
  assert.equal(weakBody.data.topics[1].topic, "Polity");
  assert.equal(weakBody.data.topics[1].accuracyPct, 66.7);

  // 2. Funnel assertion
  const funnel = (await (await req("/api/admin/analytics/funnel")).json()).data;
  assert.equal(funnel.totalStudents, 3);
  assert.equal(funnel.studentsStarted, 2);
  assert.equal(funnel.studentsCompleted, 2);
  assert.equal(funnel.repeatStudents, 1);
  assert.equal(funnel.abandonedSessions, 1);
  assert.equal(funnel.activeStudents7d, 1);
  assert.equal(funnel.activeStudents30d, 2);
  assert.equal(funnel.retention7dPct, 33.3);
  assert.equal(funnel.retention30dPct, 66.7);
  assert.ok(Array.isArray(funnel.perExamFunnel));
  assert.equal(funnel.perExamFunnel[0].examId, "exam_a");
  assert.equal(funnel.perExamFunnel[0].sessionsStarted, 3);
  assert.equal(funnel.perExamFunnel[0].completedAttempts, 3);
  assert.equal(funnel.perExamFunnel[0].completionRatePct, 100);

  // 3. Question quality assertion
  const qual = (await (await req("/api/admin/analytics/question-quality?limit=10")).json()).data;
  assert.equal(qual.totalTracked, 2);
  assert.equal(qual.questions[0].questionId, "q1");
  assert.equal(qual.questions[0].errorRatePct, 100);
  assert.equal(qual.questions[0].openReportCount, 1);
  assert.ok(qual.questions[0].flags.includes("student_flagged"));
  assert.ok(qual.questions[0].flags.includes("high_error_rate"));
  assert.ok(qual.questions[0].flags.includes("anomaly_too_fast"));

  // 4. Content gaps assertion (excludes archived)
  const gaps = (await (await req("/api/admin/analytics/content-gaps")).json()).data;
  assert.equal(gaps.totalActiveExams, 3);
  assert.equal(gaps.missingSyllabusCount, 2); // exam_b + exam_c
  assert.equal(gaps.zeroQuestionBankCount, 1); // exam_b (exam_c has gt1)
  assert.equal(gaps.failedGenerationCount, 1); // exam_b
  assert.equal(gaps.zeroAttemptsCount, 2); // exam_b + exam_c
  assert.equal(gaps.pendingReviewTestsCount, 1); // gt1

  // 5. Revenue assertion
  const rev = (await (await req("/api/admin/analytics/revenue")).json()).data;
  assert.equal(rev.grossRevenueInr, 298);
  assert.equal(rev.last7dRevenueInr, 199);
  assert.equal(rev.last14dRevenueInr, 199);
  assert.equal(rev.last30dRevenueInr, 298);
  assert.equal(rev.paidOrdersCount, 2);
  assert.equal(rev.failedOrdersCount, 1);
  assert.equal(rev.orderSuccessRatePct, 66.7);
  assert.equal(rev.activeSubscribers, 2);
  assert.equal(rev.lifetimeSubscribers, 1);
  assert.equal(rev.expiringSoon7d, 1);
  assert.equal(rev.daily14dBreakdown.length, 14);
});

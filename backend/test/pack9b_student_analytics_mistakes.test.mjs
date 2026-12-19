import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { attemptRoutes } from "../src/routes/attempts.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function createApp(db, actorRef) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorRef.user) {
      c.set("user", { ...actorRef.user });
    }
    await next();
  });
  app.route("/api/attempts", attemptRoutes);
  const env = { DB: db };
  const req = (path, init = {}) =>
    app.fetch(new Request(`https://example.test${path}`, init), env, {});
  return { app, req };
}

function seedExamAndQuestions(sqlite, examId = "exam-9b", examName = "RPSC RAS Pre") {
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode) VALUES (?, ?, ?, ?, ?, 'live')"
    )
    .run(examId, examName, "RAS / State PCS", 2, 30);

  const insertQ = sqlite.prepare(
    `INSERT INTO questions (
       id, exam_id, question_text, option_a, option_b, option_c, option_d,
       correct_answer, explanation, topic
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
  );
  insertQ.run("q-9b-1", examId, "Capital of Rajasthan?", "Jaipur", "Jodhpur", "Udaipur", "Kota", "A", "Jaipur is the capital.", "Geography");
  insertQ.run("q-9b-2", examId, "Constitution Day?", "Nov 26", "Jan 26", "Aug 15", "Oct 2", "A", "Adopted Nov 26, 1949.", "Polity");
}

test("Pack 9B: idempotent submit via sessionInstanceId returns 200 with zero duplicate attempts", async () => {
  const { d1, sqlite } = isolatedD1();
  seedExamAndQuestions(sqlite);
  const actor = { user: { uid: "stu-idem", email: "idem@eve.test", displayName: "Aarav", isAdmin: false } };
  const { req } = createApp(d1, actor);

  const startRes = await req("/api/attempts/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ examId: "exam-9b" }),
  });
  assert.equal(startRes.status, 200);
  const startJson = await startRes.json();
  const sessionInstanceId = startJson.data.clientAttemptId;
  assert.ok(sessionInstanceId);

  const payload = {
    examId: "exam-9b",
    examName: "RPSC RAS Pre",
    category: "RAS / State PCS",
    sessionInstanceId,
    answers: [
      { questionId: "q-9b-1", selected: "A", timeTakenSeconds: 12 },
      { questionId: "q-9b-2", selected: "B", timeTakenSeconds: 8 },
    ],
  };

  const r1 = await req("/api/attempts/submit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  assert.equal(r1.status, 200);
  const j1 = await r1.json();
  assert.equal(j1.data.correct, 1);
  assert.equal(j1.data.wrong, 1);
  assert.equal(j1.data.percentile, null);
  assert.equal(j1.data.percentileReady, false);
  assert.equal(j1.data.peerCount, 1);

  // Retry using same sessionInstanceId (simulates offline timeout retry)
  const r2 = await req("/api/attempts/submit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  assert.equal(r2.status, 200);
  const j2 = await r2.json();
  assert.equal(j2.data.attemptId, j1.data.attemptId);
  assert.equal(j2.data.score, j1.data.score);

  const rowCount = sqlite
    .prepare("SELECT COUNT(*) AS cnt FROM attempts WHERE user_id = ? AND exam_id = ?")
    .get("stu-idem", "exam-9b").cnt;
  assert.equal(rowCount, 1, "Idempotent retry must NEVER duplicate attempt rows");
});

test("Pack 9B: honest live percentile unlocks at >=10 counted peer attempts and stays null below 10", async () => {
  const { d1, sqlite } = isolatedD1();
  seedExamAndQuestions(sqlite);
  const now = Date.now();
  const ins = sqlite.prepare(
    `INSERT INTO attempts (
       id, user_id, display_name, exam_id, exam_name, category, score, total,
       correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)`
  );
  // Seed 9 peers with scores 1..9
  for (let i = 1; i <= 9; i++) {
    ins.run(`a-${i}`, `u-${i}`, `User ${i}`, "exam-9b", "RPSC RAS Pre", "RAS / State PCS", i, 10, i, 10 - i, 0, now - i * 1000, 120, `cid-${i}`);
  }

  const actor = { user: { uid: "u-5", email: "u5@eve.test", isAdmin: false } };
  const { req } = createApp(d1, actor);

  // With only 9 peers -> percentile MUST be null & percentileReady false
  const list9 = await (await req("/api/attempts")).json();
  assert.equal(list9.data[0].peerCount, 9);
  assert.equal(list9.data[0].percentileReady, false);
  assert.equal(list9.data[0].percentile, null);

  // Add 10th peer with score 10 -> percentile unlocks!
  ins.run("a-10", "u-10", "User 10", "exam-9b", "RPSC RAS Pre", "RAS / State PCS", 10, 10, 10, 0, 0, now, 100, "cid-10");
  const list10 = await (await req("/api/attempts")).json();
  assert.equal(list10.data[0].peerCount, 10);
  assert.equal(list10.data[0].percentileReady, true);
  // Score 5 among 1..10 => strictlyBelow=4, equal=1 => (4 + 0.5)/10 * 100 = 45.0
  assert.equal(list10.data[0].percentile, 45);
});

test("Pack 9B: mistakes endpoint filters by exam/topic, returns options & facets, honors Pack 6B explanation gate, and mastery endpoint toggles cleanly", async () => {
  const { d1, sqlite } = isolatedD1();
  seedExamAndQuestions(sqlite, "exam-9b", "RPSC RAS Pre");
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes, publish_mode) VALUES ('exam-9b-2', 'SSC CGL', 'SSC', 1, 15, 'live')"
    )
    .run();
  sqlite
    .prepare(
      `INSERT INTO questions (
         id, exam_id, question_text, option_a, option_b, option_c, option_d,
         correct_answer, explanation, topic
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .run("q-ssc-1", "exam-9b-2", "SI unit of force?", "Newton", "Joule", "Watt", "Pascal", "A", "1 N = 1 kg·m/s².", "Physics");

  const now = Date.now();
  const insA = sqlite.prepare(
    `INSERT INTO attempts (
       id, user_id, display_name, exam_id, exam_name, category, score, total,
       correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)`
  );
  const insAns = sqlite.prepare(
    `INSERT INTO attempt_answers (
       id, attempt_id, question_id, question_number, question_text, selected, selected_text,
       correct, correct_text, explanation, is_bookmarked, topic, time_taken_seconds
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)`
  );

  // Student missed q-9b-2 twice (Polity) and skipped q-ssc-1 (Physics)
  insA.run("att-m1", "stu-m", "Stu", "exam-9b", "RPSC RAS Pre", "RAS / State PCS", 1, 2, 1, 1, 0, now - 5000, 30, "m1");
  insAns.run("ans-m1", "att-m1", "q-9b-1", 1, "Capital?", "A", "Jaipur", "A", "Jaipur", "Exp1", "Geography", 10);
  insAns.run("ans-m2", "att-m1", "q-9b-2", 2, "Constitution Day?", "B", "Jan 26", "A", "Nov 26", "Secret exp Polity", "Polity", 8);

  insA.run("att-m2", "stu-m", "Stu", "exam-9b", "RPSC RAS Pre", "RAS / State PCS", 0, 1, 0, 1, 0, now - 2000, 10, "m2");
  insAns.run("ans-m3", "att-m2", "q-9b-2", 1, "Constitution Day?", "C", "Aug 15", "A", "Nov 26", "Secret exp Polity", "Polity", 6);

  insA.run("att-m3", "stu-m", "Stu", "exam-9b-2", "SSC CGL", "SSC", 0, 1, 0, 0, 1, now - 1000, 5, "m3");
  insAns.run("ans-m4", "att-m3", "q-ssc-1", 1, "SI unit of force?", "", "", "A", "Newton", "Secret exp Physics", "Physics", 5);

  // Enable Pack 6B explanation lock gate
  sqlite
    .prepare("UPDATE premium_gates SET lock_explanations = 1, updated_at = ? WHERE id = 'default'")
    .run(now);

  const actor = { user: { uid: "stu-m", email: "m@eve.test", isAdmin: false } };
  const { req } = createApp(d1, actor);

  const allRes = await (await req("/api/attempts/mistakes")).json();
  assert.equal(allRes.success, true);
  assert.equal(allRes.totalMistakes, 2);
  assert.equal(allRes.masteredCount, 0);
  assert.equal(allRes.data.length, 2);
  assert.equal(allRes.exams.length, 2);
  assert.equal(allRes.topics.length, 2);
  const polityRow = allRes.data.find((x) => x.questionId === "q-9b-2");
  assert.equal(polityRow.timesMissed, 2);
  assert.equal(polityRow.optionA, "Nov 26");
  assert.equal(polityRow.mastered, false);
  assert.equal(polityRow.explanation, "", "Pack 6B gate MUST redact explanation for unentitled free user");
  assert.equal(polityRow.explanationsLocked, true);

  // Filter by examId & topic
  const filteredRes = await (await req("/api/attempts/mistakes?examId=exam-9b&topic=Polity")).json();
  assert.equal(filteredRes.data.length, 1);
  assert.equal(filteredRes.data[0].questionId, "q-9b-2");

  // Validation on POST /mistakes/master
  const badRes = await req("/api/attempts/mistakes/master", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionIds: [], mastered: true }),
  });
  assert.equal(badRes.status, 400);

  // Mark q-9b-2 mastered via drill
  const masterRes = await req("/api/attempts/mistakes/master", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionIds: ["q-9b-2"], mastered: true, source: "drill" }),
  });
  assert.equal(masterRes.status, 200);
  const afterMaster = await (await req("/api/attempts/mistakes")).json();
  assert.equal(afterMaster.totalMistakes, 1);
  assert.equal(afterMaster.masteredCount, 1);
  assert.equal(afterMaster.data.length, 1);
  assert.equal(afterMaster.data[0].questionId, "q-ssc-1");

  // includeMastered=1 brings it back
  const withMastered = await (await req("/api/attempts/mistakes?includeMastered=1")).json();
  assert.equal(withMastered.data.length, 2);
  assert.equal(withMastered.data.find((x) => x.questionId === "q-9b-2").mastered, true);

  // Manual unmaster
  const unmasterRes = await req("/api/attempts/mistakes/master", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionIds: ["q-9b-2"], mastered: false, source: "manual" }),
  });
  assert.equal(unmasterRes.status, 200);
  const afterUnmaster = await (await req("/api/attempts/mistakes")).json();
  assert.equal(afterUnmaster.totalMistakes, 2);
  assert.equal(afterUnmaster.masteredCount, 0);
});

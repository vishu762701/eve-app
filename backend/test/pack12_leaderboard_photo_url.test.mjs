import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

test("Pack 12 R5.D1: GET /api/leaderboard includes users.photo_url across exam, overall, and weekly periods", async () => {
  const now = Date.now();
  const { d1, sqlite } = isolatedD1();

  sqlite.prepare("INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, ?, ?, ?)")
    .run("ex_lb", "NEET UG", "Medical & Engineering", 180, 180);

  sqlite.prepare("INSERT INTO users (id, email, display_name, photo_url, created_at, last_active, last_updated) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .run("u1", "u1@eve.test", "Aarav", "https://cdn.example.com/u1.jpg", now, now, now);
  sqlite.prepare("INSERT INTO users (id, email, display_name, photo_url, created_at, last_active, last_updated) VALUES (?, ?, ?, ?, ?, ?, ?)")
    .run("u2", "u2@eve.test", "Diya", "/api/users/u2/avatar?v=5", now, now, now);

  sqlite.prepare("INSERT INTO leaderboard (exam_id, user_id, exam_name, display_name, score, total, time_taken_seconds, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
    .run("ex_lb", "u1", "NEET UG", "Aarav", 690, 720, 5400, now - 1000);
  sqlite.prepare("INSERT INTO leaderboard (exam_id, user_id, exam_name, display_name, score, total, time_taken_seconds, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
    .run("ex_lb", "u2", "NEET UG", "Diya", 660, 720, 5500, now - 500);

  sqlite.prepare("INSERT INTO overall_leaderboard (user_id, display_name, score, total, accuracy, timestamp) VALUES (?, ?, ?, ?, ?, ?)")
    .run("u1", "Aarav", 690, 720, 96, now - 1000);
  sqlite.prepare("INSERT INTO overall_leaderboard (user_id, display_name, score, total, accuracy, timestamp) VALUES (?, ?, ?, ?, ?, ?)")
    .run("u2", "Diya", 660, 720, 92, now - 500);

  sqlite.prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, display_name, score, total, correct, wrong, unattempted, time_taken_seconds, timestamp, counted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
    .run("att_1", "u1", "ex_lb", "NEET UG", "Aarav", 690, 720, 175, 5, 0, 5400, now - 1000, 1);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "u2", email: "u2@eve.test", isAdmin: false, isOwner: false, rights: [] });
    await next();
  });
  app.route("/api/leaderboard", leaderboardRoutes);

  const env = { DB: d1 };

  const rExam = await app.fetch(new Request("https://example.test/api/leaderboard?examId=ex_lb&includeStats=1"), env, {});
  assert.equal(rExam.status, 200);
  const jExam = await rExam.json();
  assert.equal(jExam.data[0].photoUrl, "https://cdn.example.com/u1.jpg");
  assert.equal(jExam.data[1].photoUrl, "/api/users/u2/avatar?v=5");

  const rOverall = await app.fetch(new Request("https://example.test/api/leaderboard?examId=overall&includeStats=1"), env, {});
  assert.equal(rOverall.status, 200);
  const jOverall = await rOverall.json();
  assert.equal(jOverall.data[0].photoUrl, "https://cdn.example.com/u1.jpg");

  const rWeekly = await app.fetch(new Request("https://example.test/api/leaderboard?examId=ex_lb&period=weekly&includeStats=1"), env, {});
  assert.equal(rWeekly.status, 200);
  const jWeekly = await rWeekly.json();
  assert.equal(jWeekly.data[0].photoUrl, "https://cdn.example.com/u1.jpg");
});

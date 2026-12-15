import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import {
  getUtcYearMonth,
  getUtcMonthDetails,
  getMonthlyApiUsage,
} from "../src/util/usageTracker.ts";

function isolatedD1() {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec("PRAGMA foreign_keys = ON");
  const migrationsDir = new URL("../migrations/", import.meta.url);
  const files = readdirSync(migrationsDir).filter((x) => x.endsWith(".sql")).sort();
  for (const name of files) {
    sqlite.exec(readFileSync(new URL("../migrations/" + name, import.meta.url), "utf8"));
  }
  return {
    sqlite,
    d1: {
      prepare(query) {
        function makeStmt(boundValues = []) {
          return {
            bind(...values) {
              return makeStmt(values);
            },
            async run() {
              const info = sqlite.prepare(query).run(...boundValues);
              return { meta: { changes: info.changes } };
            },
            async first() {
              return sqlite.prepare(query).get(...boundValues) || null;
            },
            async all() {
              return { results: sqlite.prepare(query).all(...boundValues) };
            },
          };
        }
        return makeStmt();
      },
      async batch(statements) {
        sqlite.exec("BEGIN");
        try {
          const results = [];
          for (const statement of statements) {
            results.push(await statement.run());
          }
          sqlite.exec("COMMIT");
          return results;
        } catch (error) {
          sqlite.exec("ROLLBACK");
          throw error;
        }
      },
    },
  };
}

function createAdminApp(d1, user) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = {
      DB: d1,
      OWNER_EMAILS: "own.keni@gmail.com",
    };
    if (user) {
      c.set("user", user);
    }
    await next();
  });
  app.route("/api/admin", adminRoutes);
  return app;
}

test("API Usage: UTC month boundary calculation and validation", () => {
  const d1 = new Date(Date.UTC(2026, 9, 15, 12, 0, 0));
  assert.equal(getUtcYearMonth(d1), "2026-10");

  const dMonthEdge = new Date(Date.UTC(2026, 9, 31, 23, 59, 59, 999));
  assert.equal(getUtcYearMonth(dMonthEdge), "2026-10");

  const dNextMonth = new Date(Date.UTC(2026, 10, 1, 0, 0, 0, 0));
  assert.equal(getUtcYearMonth(dNextMonth), "2026-11");

  const octDetails = getUtcMonthDetails("2026-10");
  assert.equal(octDetails.displayName, "October 2026");
  assert.equal(octDetails.startMs, Date.UTC(2026, 9, 1, 0, 0, 0, 0));
  assert.equal(octDetails.endMs, Date.UTC(2026, 10, 1, 0, 0, 0, 0));

  assert.throws(() => getUtcMonthDetails("2026-13"), /Invalid yearMonth format/);
  assert.throws(() => getUtcMonthDetails("invalid"), /Invalid yearMonth format/);
  assert.throws(() => getUtcMonthDetails("2026/10"), /Invalid yearMonth format/);
});

test("API Usage: getMonthlyApiUsage counts real attempts and audit documents", async () => {
  const { d1, sqlite } = isolatedD1();
  const octMid = Date.UTC(2026, 9, 15, 12, 0, 0);
  const sepMid = Date.UTC(2026, 8, 15, 12, 0, 0);

  sqlite.prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
    .run("att-1", "user-1", "exam-1", "Math", 80, 100, 80, 20, 0, octMid);
  sqlite.prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
    .run("att-2", "user-2", "exam-1", "Math", 90, 100, 90, 10, 0, octMid + 1000);
  sqlite.prepare("INSERT INTO attempts (id, user_id, exam_id, exam_name, score, total, correct, wrong, unattempted, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
    .run("att-old", "user-1", "exam-1", "Math", 70, 100, 70, 30, 0, sepMid);

  sqlite.prepare("INSERT INTO admin_audit_log (id, timestamp, admin_email, action_type, description) VALUES (?, ?, ?, ?, ?)")
    .run("log-1", octMid, "admin@eve.local", "EXAM_CREATED", "Created exam");
  sqlite.prepare("INSERT INTO admin_audit_log (id, timestamp, admin_email, action_type, description) VALUES (?, ?, ?, ?, ?)")
    .run("log-2", octMid + 500, "admin@eve.local", "BROADCAST_SENT", "Sent notice");
  sqlite.prepare("INSERT INTO admin_audit_log (id, timestamp, admin_email, action_type, description) VALUES (?, ?, ?, ?, ?)")
    .run("log-3", octMid + 1000, "admin@eve.local", "CONFIG_UPDATED", "Updated config");
  sqlite.prepare("INSERT INTO admin_audit_log (id, timestamp, admin_email, action_type, description) VALUES (?, ?, ?, ?, ?)")
    .run("log-old", sepMid, "admin@eve.local", "EXAM_CREATED", "Old exam");

  sqlite.prepare("INSERT INTO feedback_posts (id, title, message, author_id, author_email, timestamp) VALUES (?, ?, ?, ?, ?, ?)")
    .run("fb-1", "Help", "Issue with test", "u1", "u1@test.com", octMid + 200);

  sqlite.prepare("INSERT INTO api_usage_monthly VALUES ('2026-10', 3, 2, 1, ?, ?)")
    .run(octMid, octMid + 200);

  const usage = await getMonthlyApiUsage(d1, "2026-10");
  assert.equal(usage.yearMonth, "2026-10");
  assert.equal(usage.monthDisplayName, "October 2026");
  assert.equal(usage.testSubmissions, 2);
  assert.equal(usage.documentsCreated, 3);
  assert.equal(usage.geminiCalls, 3);
  assert.equal(usage.geminiSuccessfulCalls, 2);
  assert.equal(usage.geminiFailedCalls, 1);
  assert.ok(usage.countedSince.startsWith("2026-10"));

  const historical = await getMonthlyApiUsage(d1, "2024-01");
  assert.equal(historical.testSubmissions, 0);
  assert.equal(historical.geminiCalls, 0);
  assert.ok(historical.countedSince.includes("Not tracked"));
});

test("Route GET /api/admin/api-usage: guards and response validation", async () => {
  const { d1 } = isolatedD1();
  const adminUser = { uid: "admin1", email: "own.keni@gmail.com", email_verified: true, role: "admin", isAdmin: true };
  const studentUser = { uid: "student1", email: "student@test.com", email_verified: true, role: "student", isAdmin: false };

  const appAdmin = createAdminApp(d1, adminUser);
  const appStudent = createAdminApp(d1, studentUser);
  const appAnon = createAdminApp(d1, null);

  const resAnon = await appAnon.request("/api/admin/api-usage");
  assert.equal(resAnon.status, 403);

  const resStudent = await appStudent.request("/api/admin/api-usage");
  assert.equal(resStudent.status, 403);

  const resBad = await appAdmin.request("/api/admin/api-usage?month=202610");
  assert.equal(resBad.status, 400);

  const resOk = await appAdmin.request("/api/admin/api-usage?month=2026-10");
  assert.equal(resOk.status, 200);
  const body = await resOk.json();
  assert.equal(body.success, true);
  assert.equal(body.data.yearMonth, "2026-10");
  assert.equal(typeof body.data.geminiCalls, "number");
  assert.equal(typeof body.data.documentsCreated, "number");
  assert.equal(typeof body.data.testSubmissions, "number");
});

test("API Usage: counter read failures surface as 500 instead of zero usage", async () => {
  const { d1, sqlite } = isolatedD1();
  const owner = { uid: "owner", email: "own.keni@gmail.com", email_verified: true, isAdmin: true };
  try {
    for (const fragment of ["FROM api_usage_monthly", "FROM attempts", "FROM admin_audit_log", "FROM feedback_posts"]) {
      const broken = {
        ...d1,
        prepare(query) {
          return query.includes(fragment)
            ? { bind() { return this; }, async first() { throw new Error("counter read failed"); } }
            : d1.prepare(query);
        },
      };
      await assert.rejects(getMonthlyApiUsage(broken, "2026-10"), /counter read failed/, fragment);
      const response = await createAdminApp(broken, owner).request("/api/admin/api-usage?month=2026-10");
      assert.equal(response.status, 500);
      assert.equal((await response.json()).success, false);
    }
  } finally { sqlite.close(); }
});

test("API Usage: malformed aggregates and contradictory recorded totals are rejected", async () => {
  const { d1, sqlite } = isolatedD1();
  try {
    for (const aggregate of [null, {}, { count: -1 }, { count: 1.5 }, { count: "2" }, { count: Number.MAX_SAFE_INTEGER + 1 }]) {
      const malformed = {
        ...d1,
        prepare(query) {
          return query.includes("FROM attempts")
            ? { bind() { return this; }, async first() { return aggregate; } }
            : d1.prepare(query);
        },
      };
      await assert.rejects(getMonthlyApiUsage(malformed, "2026-10"), /Invalid monthly usage counter/);
    }
    sqlite.prepare("INSERT INTO api_usage_monthly VALUES ('2026-10',7,2,1,?,?)").run(Date.UTC(2026, 9, 1), Date.UTC(2026, 9, 2));
    await assert.rejects(getMonthlyApiUsage(d1, "2026-10"), /Inconsistent monthly usage totals/);
    sqlite.exec("UPDATE api_usage_monthly SET gemini_calls=3,last_updated_at=0");
    await assert.rejects(getMonthlyApiUsage(d1, "2026-10"), /Invalid monthly usage update time/);
  } finally { sqlite.close(); }
});

test("API Usage: refreshed rights and membership are required for each read", async () => {
  const { d1, sqlite } = isolatedD1();
  const email = "usage-manager@example.test";
  try {
    sqlite.prepare("INSERT INTO admins(email,created_at) VALUES (?,1)").run(email);
    sqlite.prepare("INSERT INTO admin_rights(email,rights,updated_at) VALUES (?,?,1)").run(email, JSON.stringify(["view_analytics_logs"]));
    const app = createAdminApp(d1, { uid: "usage-manager", email, email_verified: true, isAdmin: true });
    assert.equal((await app.request("/api/admin/api-usage")).status, 200);
    sqlite.prepare("UPDATE admin_rights SET rights='[]' WHERE email=?").run(email);
    assert.equal((await app.request("/api/admin/api-usage")).status, 403);
    sqlite.prepare("UPDATE admin_rights SET rights=? WHERE email=?").run(JSON.stringify(["view_analytics_logs"]), email);
    sqlite.prepare("DELETE FROM admins WHERE email=?").run(email);
    assert.equal((await app.request("/api/admin/api-usage")).status, 403);
  } finally { sqlite.close(); }
});

test("Route POST /api/admin/questions/reformat-explanation returns 410 Gone", async () => {
  const { d1 } = isolatedD1();
  const adminUser = { uid: "admin1", email: "own.keni@gmail.com", email_verified: true, role: "admin", isAdmin: true };
  const appAdmin = createAdminApp(d1, adminUser);

  const res = await appAdmin.request("/api/admin/questions/reformat-explanation", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ questionText: "What is capital of India?", explanation: "New Delhi" }),
  });
  assert.equal(res.status, 410);
  const body = await res.json();
  assert.equal(body.success, false);
  assert.equal(body.code, "AI_GENERATION_RETIRED");
});

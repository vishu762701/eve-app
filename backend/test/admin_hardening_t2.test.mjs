import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { ALL_ADMIN_RIGHTS, getAdminPermissions, getOwnerEmails, isOwnerEmail } from "../src/auth.ts";
import { adminRoutes } from "../src/routes/admin.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

test("OWNER_EMAILS: fail-closed when configured, empty when unset, D1 admin_rights preserved", async () => {
  const { sqlite, d1 } = isolatedD1();
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("lead.owner@eve.test", 1000);
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run("helper@eve.test", 1000);
  sqlite
    .prepare("INSERT OR REPLACE INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run("helper@eve.test", JSON.stringify(["manage_exams"]), "Exam Lead", 1000);

  const configuredEnv = { OWNER_EMAILS: "lead.owner@eve.test, backup@eve.test" };
  assert.equal(getOwnerEmails(configuredEnv).size, 2);
  assert.equal(isOwnerEmail("lead.owner@eve.test", configuredEnv), true);
  assert.equal(isOwnerEmail("pronlike9@gmail.com", configuredEnv), false);
  assert.equal(isOwnerEmail("helper@eve.test", configuredEnv), false);

  const leadPerms = await getAdminPermissions(d1, "lead.owner@eve.test", configuredEnv);
  assert.equal(leadPerms?.isOwner, true);
  assert.equal(leadPerms?.customTitle, "Owner");
  assert.equal(leadPerms?.rights.length, ALL_ADMIN_RIGHTS.length);

  // Even D1 admins who are not in OWNER_EMAILS keep their D1 rights without Owner tier.
  const helperPerms = await getAdminPermissions(d1, "helper@eve.test", configuredEnv);
  assert.equal(helperPerms?.isOwner, false);
  assert.deepEqual(helperPerms?.rights, ["manage_exams"]);
  assert.equal(helperPerms?.customTitle, "Exam Lead");

  // When OWNER_EMAILS is unset/empty, no hardcoded fallback owners exist, and D1 admins still work.
  assert.equal(isOwnerEmail("lead.owner@eve.test", {}), false);
  assert.equal(isOwnerEmail("pronlike9@gmail.com", { OWNER_EMAILS: "   " }), false);
  const unsetPerms = await getAdminPermissions(d1, "helper@eve.test", {});
  assert.equal(unsetPerms?.isOwner, false);
  assert.deepEqual(unsetPerms?.rights, ["manage_exams"]);
});

test("GET /api/admin/dashboard paginates exams safely and returns error codes without raw SQL leaks", async () => {
  const { sqlite, d1 } = isolatedD1();
  const ownerEmail = "owner@eve.test";
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run(ownerEmail, 1000);

  for (let i = 1; i <= 5; i++) {
    sqlite
      .prepare("INSERT INTO exams (id, exam_name, category, publish_mode) VALUES (?, ?, 'SSC', 'live')")
      .run(`ex-${i}`, `Exam 0${i}`);
  }

  // Inject deterministic failure on users query to verify partialErrors redacts raw err.message
  const faultyDb = {
    ...d1,
    prepare(sql) {
      if (String(sql).includes("FROM users")) {
        return {
          bind() { return this; },
          async first() { throw new Error("SQLITE_SECRET_RAW_DETAIL: broken users column"); },
          async all() { throw new Error("SQLITE_SECRET_RAW_DETAIL: broken users column"); },
        };
      }
      return d1.prepare(sql);
    },
  };

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: faultyDb, OWNER_EMAILS: ownerEmail };
    c.set("user", { uid: "own-1", email: ownerEmail, isAdmin: true });
    await next();
  });
  app.route("/api/admin", adminRoutes);

  // Valid pagination slice
  const pageRes = await app.request("http://localhost/api/admin/dashboard?limit=2&offset=1");
  assert.equal(pageRes.status, 200);
  const pageJson = await pageRes.json();
  assert.equal(pageJson.success, true);
  assert.equal(pageJson.data.exams.length, 2);
  assert.equal(pageJson.data.exams[0].examName, "Exam 02");
  assert.equal(pageJson.data.metrics.totalExams, 5);
  assert.deepEqual(pageJson.data.examPagination, {
    limit: 2,
    offset: 1,
    total: 5,
    hasMore: true,
  });

  // partialErrors must use short stable code, never raw err.message
  assert.ok(pageJson.data.partialErrors.includes("USERS_QUERY_FAILED"));
  assert.ok(!JSON.stringify(pageJson.data.partialErrors).includes("SQLITE_SECRET_RAW_DETAIL"));

  // Invalid pagination returns unified { success: false, code, error }
  const badRes = await app.request("http://localhost/api/admin/dashboard?limit=abc");
  assert.equal(badRes.status, 400);
  const badJson = await badRes.json();
  assert.equal(badJson.success, false);
  assert.equal(badJson.code, "INVALID_PAGINATION");
  assert.equal(typeof badJson.error, "string");
});

test("Admin routes return unified { success: false, code, error } failure contract", async () => {
  const { sqlite, d1 } = isolatedD1();
  const ownerEmail = "owner@eve.test";
  sqlite.prepare("INSERT OR IGNORE INTO admins (email, created_at) VALUES (?, ?)").run(ownerEmail, 1000);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.env = { DB: d1, OWNER_EMAILS: ownerEmail };
    c.set("user", { uid: "own-1", email: ownerEmail, isAdmin: true });
    await next();
  });
  app.route("/api/admin", adminRoutes);

  const notFoundRes = await app.request("http://localhost/api/admin/users/missing-uid");
  assert.equal(notFoundRes.status, 404);
  const notFoundJson = await notFoundRes.json();
  assert.equal(notFoundJson.success, false);
  assert.equal(notFoundJson.code, "USER_NOT_FOUND");
  assert.ok(notFoundJson.error.length > 0);

  const badEmailRes = await app.request("http://localhost/api/admin/admins", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: "not-an-email" }),
  });
  assert.equal(badEmailRes.status, 400);
  const badEmailJson = await badEmailRes.json();
  assert.equal(badEmailJson.success, false);
  assert.equal(badEmailJson.code, "INVALID_EMAIL");
  assert.ok(badEmailJson.error.length > 0);
});

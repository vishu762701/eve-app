import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { classifyRetryableOutcome } from "../src/services/examDiscoveryBudget.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

test("examDiscoveryBudget retry classifier remains accurate", () => {
  assert.equal(classifyRetryableOutcome({ status: 429, code: "RATE_LIMIT_EXCEEDED" }).retryable, true);
  assert.equal(classifyRetryableOutcome({ status: 401, code: "AUTH_REQUIRED" }).retryable, false);
  assert.equal(classifyRetryableOutcome({ status: 403, code: "FORBIDDEN" }).retryable, false);
  assert.equal(classifyRetryableOutcome({ status: 503, code: "AI_NOT_CONFIGURED" }).retryable, false);
});

test("Mission 3 regression: retired board adapters and suggest route fail closed with zero outbound calls", async () => {
  await assert.rejects(() => import("../src/services/officialBoardAdapters.ts"));
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.test", Date.now());
  let calls = 0;
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "u1", email: "owner@eve.test", isAdmin: true, isOwner: true, rights: ["manage_exams"] });
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes({
    fetchImpl: async () => {
      calls++;
      return new Response("unexpected", { status: 500 });
    },
  }));
  const env = { DB: d1, OWNER_EMAILS: "owner@eve.test" };
  assert.equal((await app.request("/api/admin/ai/exam-suggest", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ query: "SSC CGL" }) }, env)).status, 404);
  assert.equal((await app.request("/api/admin/ai/syllabus-updates/check-now", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ boardId: "rpsc" }) }, env)).status, 404);
  assert.equal(calls, 0);
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import { resolveMatchingAuthorities } from "../src/services/officialExamCatalog.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

test("Mission 3 e2e regression: online discovery routes are retired and zero outbound calls occur", async () => {
  await assert.rejects(() => import("../src/services/officialExamDiscovery.ts"));
  const { d1, sqlite } = isolatedD1();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run("owner@eve.test", Date.now());
  let outboundCalls = 0;

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "u1", email: "owner@eve.test", isAdmin: true, isOwner: true, rights: ["manage_exams"] });
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes({
    fetchImpl: async () => {
      outboundCalls++;
      return new Response("unexpected", { status: 500 });
    },
  }));
  const env = { DB: d1, OWNER_EMAILS: "owner@eve.test" };

  assert.equal((await app.request("/api/admin/ai/catalog-search?q=Rajasthan+Police", {}, env)).status, 404);
  assert.equal((await app.request("/api/admin/ai/official-search", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ query: "Rajasthan Police Constable" }) }, env)).status, 404);
  assert.equal((await app.request("/api/admin/ai/exam-lookup", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ mode: "search", query: "RPSC SI" }) }, env)).status, 404);
  assert.equal((await app.request("/api/admin/ai/syllabus-stage", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ examName: "RPSC SI" }) }, env)).status, 415);
  assert.equal(outboundCalls, 0);

  // Local static authority lookup still resolves major issuers cleanly with zero network traffic
  assert.ok(resolveMatchingAuthorities("Rajasthan Police Constable").some((a) => a.boardKey === "raj_police"));
  assert.ok(resolveMatchingAuthorities("RPSC SI").some((a) => a.boardKey === "rpsc"));
});

import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { createAdminAiCopilotRoutes } from "../src/routes/admin/adminAiCopilot.ts";
import {
  extractCandidatePdfUrlsFromHtml,
  fetchOfficialUrlSafe,
  isAllowlistedOfficialHost,
  isBareHomepageUrl,
  validateOfficialUrl,
  resetGeminiFailoverStateForTests,
} from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";
const LIMITED_ADMIN_EMAIL = "mod@eve.test";

function createHarness(db, actorState, envOverrides = {}, deps = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    if (actorState.user) c.set("user", actorState.user);
    await next();
  });
  app.route("/api/admin/ai", createAdminAiCopilotRoutes(deps));
  const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL, ...envOverrides };
  return {
    req: (path, init = {}) => app.fetch(new Request(`https://example.test${path}`, init), env, {}),
  };
}

function seedAdmins(sqlite, now) {
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(LIMITED_ADMIN_EMAIL, now);
  sqlite
    .prepare("INSERT INTO admin_rights (email, rights, custom_title, updated_at) VALUES (?, ?, ?, ?)")
    .run(LIMITED_ADMIN_EMAIL, JSON.stringify(["view_analytics_logs"]), "Moderator", now);
}

test("SSRF domain allowlist accepts official Indian exam hosts and rejects spoofs, http, private IPs, and unsafe redirects", async () => {
  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in"), true);
  assert.equal(isAllowlistedOfficialHost("upsc.gov.in"), true);
  assert.equal(isAllowlistedOfficialHost("ssc.nic.in"), true);
  assert.equal(isAllowlistedOfficialHost("ibps.in"), true);
  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in.evil.com"), false);
  assert.equal(isAllowlistedOfficialHost("localhost"), false);
  assert.equal(isAllowlistedOfficialHost("127.0.0.1"), false);
  assert.equal(isAllowlistedOfficialHost("169.254.169.254"), false);

  assert.throws(() => validateOfficialUrl("http://upsc.gov.in/file.pdf"));
  assert.throws(() => validateOfficialUrl("https://10.0.0.1/file.pdf"));
  assert.throws(() => validateOfficialUrl("https://user:pass@upsc.gov.in/file.pdf"));

  await assert.rejects(() =>
    fetchOfficialUrlSafe("https://upsc.gov.in/redir", async () =>
      new Response(null, { status: 302, headers: { Location: "https://evil.example.com/payload.pdf" } })
    )
  );

  const okDoc = await fetchOfficialUrlSafe("https://upsc.gov.in/syllabus.html", async () =>
    new Response("<html><body>Official syllabus details</body></html>", {
      status: 200,
      headers: { "Content-Type": "text/html" },
    })
  );
  assert.equal(okDoc.kind, "html");
  assert.equal(isBareHomepageUrl("https://upsc.gov.in/"), true);
  assert.equal(isBareHomepageUrl("https://upsc.gov.in/syllabus.pdf"), false);
});

test("extractCandidatePdfUrlsFromHtml ranks syllabus PDFs on allowlisted hosts and ignores external links", () => {
  const html = `
    <a href="https://evil.com/syllabus.pdf">Evil</a>
    <a href="/Static/Syllabus/ras_2026.pdf">RAS Syllabus 2026</a>
    <a href="/notice.pdf">Press Note</a>
  `;
  const urls = extractCandidatePdfUrlsFromHtml(html, "https://rpsc.rajasthan.gov.in/syllabus");
  assert.equal(urls[0], "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf");
  assert.equal(urls.some((u) => u.includes("evil.com")), false);
});

test("Mission 3 regression: active routes enforce 401/403 RBAC; retired discovery routes return 404/415 with zero outbound traffic", async () => {
  resetGeminiFailoverStateForTests();
  const { d1, sqlite } = isolatedD1();
  seedAdmins(sqlite, Date.now());

  const unauth = createHarness(d1, { user: null });
  assert.equal((await unauth.req("/api/admin/ai/syllabus-stage", { method: "POST" })).status, 401);
  assert.equal((await unauth.req("/api/admin/ai/pdf-metadata", { method: "POST" })).status, 401);

  const mod = createHarness(d1, { user: { uid: "u2", email: LIMITED_ADMIN_EMAIL, isAdmin: true } });
  assert.equal((await mod.req("/api/admin/ai/syllabus-stage", { method: "POST" })).status, 403);
  assert.equal((await mod.req("/api/admin/ai/pdf-metadata", { method: "POST" })).status, 403);

  let outbound = 0;
  const owner = createHarness(
    d1,
    { user: { uid: "u1", email: OWNER_EMAIL, isAdmin: true } },
    {},
    {
      fetchImpl: async () => {
        outbound++;
        return new Response("unexpected", { status: 500 });
      },
    }
  );
  assert.equal((await owner.req("/api/admin/ai/exam-lookup", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/exam-suggest", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/official-search", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/catalog-search?q=RAS")).status, 404);
  assert.equal((await owner.req("/api/admin/ai/syllabus-fetch", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/syllabus-attach", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/syllabus-updates/check-now", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).status, 404);
  assert.equal((await owner.req("/api/admin/ai/syllabus-stage", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ officialSyllabusUrl: "https://rpsc.rajasthan.gov.in/s.pdf" }) })).status, 415);
  assert.equal(outbound, 0);
});

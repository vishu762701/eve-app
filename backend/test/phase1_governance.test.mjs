import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import {
  analyzeTsFile,
  countBindPlaceholders,
  FILE_MAX_BYTES,
  FILE_MAX_LINES,
  METHOD_MAX_LINES,
  scanBackendSources,
} from "./support/phase1SourceGates.mjs";
import {
  evaluateBindLimits,
  KNOWN_BIND_OVERFLOW_FAMILIES,
  measureCountedSubmitWriteBudget,
  replayMigrationsAndInspect,
  validateBindBudget,
  validateExpandedInListBindBudget,
  validateSqlAgainstSchema,
} from "./support/phase1D1Gate.mjs";

const REPO_ROOT = path.resolve(new URL("../..", import.meta.url).pathname);

test("Gate 2 TypeScript AST enforces exact file byte, file line, and callable length boundaries", () => {
  // Exact 80,000 bytes vs 80,001 bytes
  const prefix = "// ";
  const exactBytes = Buffer.from(prefix + "x".repeat(FILE_MAX_BYTES - prefix.length), "utf8");
  assert.equal(exactBytes.length, FILE_MAX_BYTES);
  const rExact = analyzeTsFile("compliant.ts", exactBytes);
  assert.equal(rExact.utf8_bytes, FILE_MAX_BYTES);
  assert.ok(rExact.utf8_bytes <= FILE_MAX_BYTES);

  const overBytes = Buffer.concat([exactBytes, Buffer.from("y")]);
  assert.equal(overBytes.length, FILE_MAX_BYTES + 1);
  assert.ok(analyzeTsFile("over.ts", overBytes).utf8_bytes > FILE_MAX_BYTES);

  // Exact 1,800 lines vs 1,801 lines
  const exactLines = Buffer.from("const a = 1;\n".repeat(FILE_MAX_LINES), "utf8");
  assert.equal(analyzeTsFile("l1800.ts", exactLines).physical_lines, FILE_MAX_LINES);
  const overLines = Buffer.from("const a = 1;\n".repeat(FILE_MAX_LINES + 1), "utf8");
  assert.equal(analyzeTsFile("l1801.ts", overLines).physical_lines, FILE_MAX_LINES + 1);

  // Method / arrow / route handler boundary: 150 lines vs 151 lines inside a compliant file
  const makeFn = (totalLines) => {
    const body = Array.from({ length: totalLines - 2 }, (_, i) => `  const v${i} = ${i};`).join("\n");
    return `export function sample() {\n${body}\n}\n`;
  };
  const fn150 = analyzeTsFile("fn150.ts", Buffer.from(makeFn(METHOD_MAX_LINES), "utf8"));
  assert.equal(fn150.callables[0].lines, METHOD_MAX_LINES);
  const fn151 = analyzeTsFile("fn151.ts", Buffer.from(makeFn(METHOD_MAX_LINES + 1), "utf8"));
  assert.equal(fn151.callables[0].lines, METHOD_MAX_LINES + 1);
  assert.ok(fn151.callables[0].lines > METHOD_MAX_LINES);

  // Anonymous default export function MUST still be measured
  const anonBody = Array.from({ length: METHOD_MAX_LINES }, (_, i) => `  const a${i} = ${i};`).join("\n");
  const anonRes = analyzeTsFile("anon.ts", Buffer.from(`export default function() {\n${anonBody}\n}\n`, "utf8"));
  assert.equal(anonRes.callables.length, 1);
  assert.ok(anonRes.callables[0].lines > METHOD_MAX_LINES);

  // Dynamic SQL expressions differing only past 240 characters MUST yield distinct expr_hash values
  const pad = " ".repeat(260);
  const d1 = analyzeTsFile("d1.ts", Buffer.from(`db.prepare(\`\${x}${pad}SELECT a FROM t1\`);`, "utf8"));
  const d2 = analyzeTsFile("d2.ts", Buffer.from(`db.prepare(\`\${x}${pad}SELECT b FROM t2\`);`, "utf8"));
  assert.notEqual(d1.prepare_sites[0].expr_hash, d2.prepare_sites[0].expr_hash);
});

test("Gate 4A replays migrations 0001-0081 cleanly and detects invalid SQL against migrated schema", () => {
  const { sqlite, schema } = replayMigrationsAndInspect(REPO_ROOT);
  try {
    assert.equal(schema.migration_count, 81);
    assert.equal(schema.first_migration, "0001_initial_schema.sql");
    assert.equal(schema.last_migration, "0081_question_import_receipts.sql");
    assert.deepEqual(schema.continuity_gaps, []);
    assert.equal(schema.tables_count, 110);
    assert.equal(schema.indexes_count, 199);
    assert.equal(schema.triggers_count, 2);
    assert.equal(schema.integrity_ok, true);
    assert.equal(schema.fk_violations, 0);

    // Real known failures vs valid query
    const check = validateSqlAgainstSchema(REPO_ROOT, sqlite, {
      sql_summary: { total_prepare_sites: 2, static_sites: 2, dynamic_sites: 0 },
      prepare_sites: [
        { file: "bad.ts", line: 1, symbol: "badFn", classification: "static", sql: "SELECT u.uid FROM users u" },
        { file: "good.ts", line: 1, symbol: "goodFn", classification: "static", sql: "SELECT u.id FROM users u" },
      ],
    });
    assert.equal(check.static_failures.length, 1);
    assert.equal(check.static_failures[0].category, "real_schema_error");
    assert.match(check.static_failures[0].error, /no such column: u\.uid/);
  } finally {
    sqlite.close();
  }
});

test("Gate 4B D1 bind limit enforces 0, 1, 99, 100 PASS and 101 FAIL plus fixed+dynamic boundaries", () => {
  for (const okCount of [0, 1, 99, 100]) {
    assert.equal(validateBindBudget(okCount).ok, true, `Expected ${okCount} binds to pass`);
  }
  const fail101 = validateBindBudget(101);
  assert.equal(fail101.ok, false);
  assert.equal(fail101.reason, "exceeds_d1_bind_limit");

  // Variable list after reserving 2 fixed parameters
  assert.equal(validateExpandedInListBindBudget("SELECT * FROM t WHERE a=? AND b=? AND id IN (/*list*/)", 2, 98).ok, true);
  assert.equal(validateExpandedInListBindBudget("SELECT * FROM t WHERE a=? AND b=? AND id IN (/*list*/)", 2, 99).ok, false);

  // Confirm structural bind scanner catches >100 static placeholders and >100 fixed bind args
  const bindCheck = evaluateBindLimits({
    prepare_sites: [
      { file: "bad_static.ts", line: 10, symbol: "f", classification: "static", placeholders: 101, has_bind: false, fixed_bind_args: 0, has_spread: false, spread_bind_args: 0 },
      { file: "bad_fixed.ts", line: 20, symbol: "g", classification: "dynamic", placeholders: null, has_bind: true, fixed_bind_args: 101, has_spread: false, spread_bind_args: 0 },
      { file: "ok_100.ts", line: 30, symbol: "h", classification: "static", placeholders: 100, has_bind: true, fixed_bind_args: 100, has_spread: false, spread_bind_args: 0 },
    ],
  }, []);
  assert.equal(bindCheck.static_over_limit.length, 1);
  assert.equal(bindCheck.static_over_limit[0].file, "bad_static.ts");
  assert.equal(bindCheck.fixed_over_limit.length, 1);
  assert.equal(bindCheck.fixed_over_limit[0].file, "bad_fixed.ts");

  // Confirm all 7 audited overflow families (5 original + 2 reconciled historical 101-bind sites) are frozen explicitly
  assert.equal(KNOWN_BIND_OVERFLOW_FAMILIES.length, 7);
  const byFamily = Object.fromEntries(KNOWN_BIND_OVERFLOW_FAMILIES.map((f) => [f.family, Math.max(...f.sites.map((s) => s.max_total_binds))]));
  assert.equal(byFamily.selected_exam_theme_updates, 201);
  assert.equal(byFamily.room_history_enrichment, 102);
  assert.equal(byFamily.room_events_hydration, 101);
  assert.equal(byFamily.room_viewed_message_update_and_readback, 101);
  assert.equal(byFamily.broadcast_delete_and_announcement_cleanup, 102);
  assert.equal(byFamily.broadcast_reactions_read, 101);
  assert.equal(byFamily.generated_tests_approve_all_clean, 101);
});

test("Gate 4C reproduces new-user counted-submit Q=100 base write budget (209 rows, RED scale readiness)", async () => {
  const budget = await measureCountedSubmitWriteBudget(100);
  assert.equal(budget.http_status, 200);
  assert.equal(budget.question_count, 100);
  assert.equal(budget.base_row_changes, 209);
  assert.equal(budget.projected_writes_1000_submits, 209_000);
  assert.equal(budget.exceeds_free_tier_at_1000, true);
  assert.equal(budget.scale_readiness, "RED");
  assert.equal(budget.secondary_index_writes, "UNKNOWN_PROVIDER_METRIC");
  assert.equal(budget.middleware_rate_limit_writes, "INCLUDED");
});

test("R3 Gate 4 exams.ts in-memory list bounds 200, 250, and 90 yield maxima 201, 251, and 91", () => {
  const examsRel = "backend/src/routes/exams.ts";
  const examsSrc = fs.readFileSync(path.join(REPO_ROOT, examsRel), "utf8");
  const anchor = "if (dedup.size >= 200) break;";
  assert.ok(examsSrc.includes(anchor), "Expected anchor bound in exams.ts");

  const getExamSite = (src) => {
    const res = analyzeTsFile(examsRel, Buffer.from(src, "utf8"));
    const check = evaluateBindLimits({ prepare_sites: res.prepare_sites });
    const fam = check.bind_overflow_families.find((f) => f.family === "selected_exam_theme_updates");
    assert.ok(fam, "Missing selected_exam_theme_updates family");
    const site = fam.sites.find((s) => s.file === examsRel);
    assert.ok(site, "Missing exams.ts site in selected_exam_theme_updates");
    return { site, check };
  };

  // Bounds 200 -> 201, 250 -> 251, 90 -> 91
  assert.equal(getExamSite(examsSrc).site.max_total_binds, 201);
  assert.equal(getExamSite(examsSrc.replace(anchor, "if (dedup.size >= 250) break;")).site.max_total_binds, 251);
  assert.equal(getExamSite(examsSrc.replace(anchor, "if (dedup.size >= 90) break;")).site.max_total_binds, 91);

  // Fixed-term increase: 1 -> 2 fixed binds yields 202
  const bindAnchor = ".bind(serialized, ...targetIds);";
  assert.ok(examsSrc.includes(bindAnchor));
  const fixedUp = examsSrc.replace(bindAnchor, ".bind(serialized, id, ...targetIds);");
  assert.equal(getExamSite(fixedUp).site.max_total_binds, 202);

  // Moved statement (inserting blank lines above) preserves matching and live bound 201
  const shifted = "\n\n\n\n\n\n\n\n\n\n" + examsSrc;
  const shiftedRes = getExamSite(shifted);
  assert.equal(shiftedRes.site.max_total_binds, 201);
  assert.equal(
    (shiftedRes.check.unresolved_bind_sites || []).filter(
      (u) => u.file === examsRel && u.family !== "unfrozen_spread_site"
    ).length,
    0
  );
  // The only unresolved hits on exams.ts are the 2 frozen historical PUT sites
  assert.deepEqual(
    (shiftedRes.check.unresolved_bind_sites || [])
      .filter((u) => u.file === examsRel && u.family === "unfrozen_spread_site")
      .map((u) => u.enclosing_callable)
      .sort(),
    ["route:PUT /:id", "route:PUT /:id/rename"]
  );

  // Unresolved dynamic bound must NOT silently fall back to 201
  const unresolvedSrc = examsSrc.replace(anchor, "if (dedup.size >= dynamicCap) break;");
  const unresolvedRes = getExamSite(unresolvedSrc);
  assert.ok(
    unresolvedRes.site.max_total_binds === null &&
      (unresolvedRes.check.unresolved_bind_sites || []).some(
        (u) => u.family === "selected_exam_theme_updates" && u.file === examsRel
      ),
    `Expected explicit unresolved bound instead of silent fallback: ${JSON.stringify(unresolvedRes.site)}`
  );
});

test("R3 Gate 4 SQLite numbered and unnumbered placeholder counting matches sqlite3 semantics", () => {
  const db = new DatabaseSync(":memory:");
  try {
    // Empirical proof: SELECT ?100, ? requires 101 slots (100 leaves column b NULL; 101 binds it).
    const r100 = db.prepare("SELECT ?100 AS a, ? AS b").get(...Array(100).fill(9));
    assert.equal(r100.a, 9);
    assert.equal(r100.b, null);
    const r101 = db.prepare("SELECT ?100 AS a, ? AS b").get(...Array(101).fill(9));
    assert.equal(r101.a, 9);
    assert.equal(r101.b, 9);
  } finally {
    db.close();
  }

  assert.equal(countBindPlaceholders("SELECT ?100, ?"), 101);
  assert.equal(countBindPlaceholders("SELECT ?, ?100, ?"), 101);
  assert.equal(countBindPlaceholders("SELECT ?100, ?5, ?"), 101);
  assert.equal(countBindPlaceholders("SELECT ?, ?5, ?"), 6);
  assert.equal(countBindPlaceholders("SELECT ?99"), 99);
  assert.equal(countBindPlaceholders("SELECT ?100"), 100);
  assert.equal(countBindPlaceholders("SELECT ?101"), 101);
  assert.equal(validateBindBudget(countBindPlaceholders("SELECT ?99")).ok, true);
  assert.equal(validateBindBudget(countBindPlaceholders("SELECT ?100")).ok, true);
  assert.equal(validateBindBudget(countBindPlaceholders("SELECT ?100, ?")).ok, false);
});

test("R3 Gate 4 lexical scope and shadowing retain separate const q SQL per function", () => {
  const sample = `
    export async function validFn(db: any) {
      const q = "SELECT 1";
      return db.prepare(q).all();
    }
    export async function badFn(db: any) {
      const q = "SELECT * FROM nonexistent_table_r3_check";
      return db.prepare(q).all();
    }
    export async function shadowedFn(db: any, q: string) {
      return db.prepare(q).all();
    }
    const q = "SELECT 1";
    export async function outerValidFn(db: any) {
      return db.prepare(q).all();
    }
    export async function innerLetShadowFn(db: any, cond: boolean) {
      let q = cond ? "SELECT 1" : "SELECT 2";
      return db.prepare(q).all();
    }
  `;
  const parsed = analyzeTsFile("backend/src/routes/r3_scope_fixture.ts", Buffer.from(sample, "utf8"));
  const { sqlite } = replayMigrationsAndInspect(REPO_ROOT);
  try {
    const check = validateSqlAgainstSchema(REPO_ROOT, sqlite, {
      sql_summary: { total_prepare_sites: parsed.prepare_sites.length, static_sites: 0, dynamic_sites: 0 },
      prepare_sites: parsed.prepare_sites,
    });
    // Both badFn's invalid SQL MUST be caught even though outerValidFn and validFn declare const q = "SELECT 1"
    const badSite = check.static_failures.find((f) => f.symbol === "badFn");
    assert.ok(badSite, `Expected static SQL failure for badFn; got failures=${JSON.stringify(check.static_failures)} sites=${JSON.stringify(parsed.prepare_sites.map((s) => ({ sym: s.symbol, cls: s.classification, sql: s.sql })))}`);
    assert.match(badSite.error, /nonexistent_table_r3_check/);
    // shadowedFn and innerLetShadowFn must stay dynamic (never silently resolved as outer "SELECT 1")
    const dynSyms = new Set(check.dynamic_sites.map((d) => d.symbol));
    assert.ok(dynSyms.has("shadowedFn"), `Expected shadowedFn dynamic; got ${[...dynSyms]}`);
    assert.ok(dynSyms.has("innerLetShadowFn"), `Expected innerLetShadowFn dynamic; got ${[...dynSyms]}`);
  } finally {
    sqlite.close();
  }
});

test("R3 Gate 4 all 7 frozen bind-overflow families (16 sites) resolve live bounds and unresolved sites match baseline exactly", async () => {
  const crypto = await import("node:crypto");
  const scan = scanBackendSources(REPO_ROOT);
  const check = evaluateBindLimits(scan);
  assert.equal(check.bind_overflow_families.length, 7);
  const totalSites = check.bind_overflow_families.reduce((sum, f) => sum + f.sites.length, 0);
  assert.equal(totalSites, 16);
  const nonUnfrozenUnresolved = (check.unresolved_bind_sites || []).filter((u) => u.family !== "unfrozen_spread_site");
  assert.equal(nonUnfrozenUnresolved.length, 0, JSON.stringify(nonUnfrozenUnresolved));
  assert.equal(check.spread_over_limit.length, 0, JSON.stringify(check.spread_over_limit));
  for (const fam of check.bind_overflow_families) {
    for (const s of fam.sites) {
      assert.equal(typeof s.live_fixed_binds, "number", `${fam.family} ${s.file}:${s.line} missing live_fixed_binds`);
      assert.equal(typeof s.live_max_dynamic_items, "number", `${fam.family} ${s.file}:${s.line} missing live_max_dynamic_items`);
      assert.equal(s.max_total_binds, s.live_fixed_binds + s.live_max_dynamic_items);
    }
  }
  const genFam = check.bind_overflow_families.find((f) => f.family === "generated_tests_approve_all_clean");
  assert.ok(genFam?.sites?.[0]?.deferred_phase3_debt, "Expected deferred_phase3_debt note on generatedTests.ts:474");

  const baseline = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, ".github/phase1_baseline.json"), "utf8"));
  const expectedUnres = baseline.gate4_sql_budget.unresolved_spread_sites;
  assert.equal(Object.keys(expectedUnres).length, 38);
  const actualUnres = {};
  for (const u of check.unresolved_bind_sites) {
    assert.match(u.logic_hash || "", /^[0-9a-f]{32}$/, `${u.file}:${u.line} missing valid logic_hash`);
    assert.match(u.deps_hash || "", /^[0-9a-f]{32}$/, `${u.file}:${u.line} missing valid deps_hash`);
    assert.ok(
      (u.fixed_bind_args ?? 0) + (u.live_min_dynamic_items ?? 0) <= 100,
      `${u.file}:${u.line} unexpected proven lower bound > 100`
    );
    const bh = crypto.createHash("sha256").update(String(u.raw_bind_text || "")).digest("hex").slice(0, 12);
    const scope = u.enclosing_callable || u.symbol || "<unknown>";
    const k = `${u.file}|${scope}|fixed=${u.fixed_bind_args ?? 0}|spread=${u.spread_bind_args ?? 0}|expr=${u.expr_hash || ""}|bind=${bh}|logic=${u.logic_hash || ""}|deps=${u.deps_hash || ""}|reason=${u.reason || "unknown"}`;
    actualUnres[k] = (actualUnres[k] || 0) + 1;
  }
  assert.deepEqual(actualUnres, expectedUnres);
});

test("R6 Gate 2 blank-line removal preserves POST /oauth/token identity while catching growth and duplicates", () => {
  const oauthRel = "backend/src/mcp/mcpOAuth.ts";
  const oauthSrc = fs.readFileSync(path.join(REPO_ROOT, oauthRel), "utf8");
  const targetHeader = 'mcpOAuthRoutes.post("/oauth/token", async (c) => {';
  assert.ok(oauthSrc.includes(targetHeader));

  // Remove one blank line immediately before the comment above POST /oauth/token (1136 -> 1135)
  const shiftedSrc = oauthSrc.replace(
    "\n\n// 6. Token Endpoint",
    "\n// 6. Token Endpoint",
  );
  assert.notEqual(shiftedSrc, oauthSrc, "Expected blank line before Token Endpoint");

  const origRes = analyzeTsFile(oauthRel, Buffer.from(oauthSrc, "utf8"));
  const shiftRes = analyzeTsFile(oauthRel, Buffer.from(shiftedSrc, "utf8"));

  const origRoute = origRes.callables.find((c) => c.symbol.includes("POST /oauth/token"));
  const shiftRoute = shiftRes.callables.find((c) => c.symbol.includes("POST /oauth/token"));
  assert.ok(origRoute && shiftRoute);
  assert.equal(origRoute.lines, 256);
  assert.equal(shiftRoute.lines, 256);
  assert.equal(shiftRoute.start_line, origRoute.start_line - 1);
  // Identity MUST NOT embed the line number!
  assert.equal(shiftRoute.symbol, origRoute.symbol, `Symbol changed on line shift: ${origRoute.symbol} -> ${shiftRoute.symbol}`);
  assert.ok(!/@\d+/.test(origRoute.symbol), `Symbol embeds line number: ${origRoute.symbol}`);

  // Duplicating the route must yield two distinct callable symbols (never collapsed)
  const routeText = oauthSrc.slice(oauthSrc.indexOf(targetHeader), oauthSrc.indexOf("\n// 7.", oauthSrc.indexOf(targetHeader)));
  assert.ok(routeText.length > 100, "Could not locate end of POST /oauth/token route");
  const dupSrc = oauthSrc + "\n" + routeText + "\n";
  const dupRes = analyzeTsFile(oauthRel, Buffer.from(dupSrc, "utf8"));
  const dupRoutes = dupRes.callables.filter((c) => c.symbol.includes("POST /oauth/token"));
  assert.equal(dupRoutes.length, 2);
  assert.notEqual(dupRoutes[0].symbol, dupRoutes[1].symbol);
});

test("R3 Gate 4 var hoisting and multi-push/reassignment bounds remain sound", () => {
  // var hoisting inside an if-block must shadow outer const q (both legal cross-scope and same-function TS)
  const varLegal = `
    const q = "SELECT 1";
    export function f() {
      if (true) {
        var q = getDynamic();
      }
      return db.prepare(q).all();
    }
  `;
  const rLegal = analyzeTsFile("backend/src/routes/var_legal_fixture.ts", Buffer.from(varLegal, "utf8"));
  assert.equal(rLegal.prepare_sites[0].classification, "dynamic");

  const varSameFn = `
    export function f() {
      const q = "SELECT 1";
      if (true) {
        var q = getDynamic();
      }
      return db.prepare(q).all();
    }
  `;
  const rSame = analyzeTsFile("backend/src/routes/var_same_fixture.ts", Buffer.from(varSameFn, "utf8"));
  assert.equal(rSame.prepare_sites[0].classification, "dynamic");

  // Outer var must NOT suppress inner function's own const q
  const innerConst = `
    var q = getDynamic();
    export function g() {
      const q = "SELECT 1";
      return db.prepare(q).all();
    }
  `;
  const rInner = analyzeTsFile("backend/src/routes/inner_const_fixture.ts", Buffer.from(innerConst, "utf8"));
  assert.equal(rInner.prepare_sites[0].classification, "static");
  assert.equal(rInner.prepare_sites[0].sql, "SELECT 1");

  // Multi-push sum, unbounded push invalidation, and slice reassignment widening (no min-collapse!)
  const aliasSrc = `
    function multiPush(db: any, idsA: string[], idsB: string[]) {
      const a = idsA.slice(0, 5);
      const b = idsB.slice(0, 200);
      const out: string[] = [];
      for (const x of a) out.push(x);
      for (const y of b) out.push(y);
      const ph = out.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...out).all();
    }
    function unboundedPush(db: any, idsA: string[], rawB: string[]) {
      const a = idsA.slice(0, 5);
      const out: string[] = [];
      for (const x of a) out.push(x);
      for (const y of rawB) out.push(y);
      const ph = out.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...out).all();
    }
    function reassignWiden(db: any, ids: string[]) {
      let out = ids.slice(0, 5);
      out = ids.slice(0, 200);
      const ph = out.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...out).all();
    }
  `;
  const rAlias = analyzeTsFile("backend/src/routes/alias_soundness_fixture.ts", Buffer.from(aliasSrc, "utf8"));
  const bySym = Object.fromEntries(rAlias.prepare_sites.map((s) => [s.symbol, s]));
  assert.equal(bySym.multiPush.live_max_dynamic_items, 205);
  assert.equal(bySym.unboundedPush.live_max_dynamic_items, null);
  assert.equal(bySym.reassignWiden.live_max_dynamic_items, 200);

  const check = evaluateBindLimits({ prepare_sites: rAlias.prepare_sites }, []);
  const overSyms = new Set(check.spread_over_limit.map((x) => x.symbol));
  assert.ok(overSyms.has("multiPush"), `Expected multiPush in spread_over_limit: ${[...overSyms]}`);
  assert.ok(overSyms.has("reassignWiden"), `Expected reassignWiden in spread_over_limit: ${[...overSyms]}`);
});

test("R3 Gate 4 flow-sensitive bind bounds catch push-after-slice, bind-before-guard, alias/cond mutations, and exams.ts +1 target", () => {
  const fixture = `
    function slice100Push1(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      ids.push("extra");
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function bindBeforeGuard(db: any, raw: string[]) {
      const ids = raw.slice(0, 120);
      const ph = ids.map(() => "?").join(",");
      const res = db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
      if (ids.length > 100) return [];
      return res;
    }
    function guardBeforeBind(db: any, raw: string[]) {
      const ids = raw.slice(0, 120);
      if (ids.length > 100) return [];
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function exact100(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function spreadAppendBounded(db: any, raw: string[], extra: string[]) {
      const ids = raw.slice(0, 90);
      const add = extra.slice(0, 15);
      ids.push(...add);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function spreadAppendUnbounded(db: any, raw: string[], extra: string[]) {
      const ids = raw.slice(0, 90);
      ids.push(...extra);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function conditionalMutation(db: any, raw: string[], cond: boolean) {
      const ids = raw.slice(0, 100);
      if (cond) ids.push("x");
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function conditionalGuardNonLeak(db: any, raw: string[], cond: boolean) {
      const ids = raw.slice(0, 120);
      if (cond) {
        if (ids.length > 100) return [];
      }
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function aliasMutation(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      const alias = ids;
      alias.push("x");
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
    function conditionalAliasMutation(db: any, rawA: string[], rawB: string[], cond: boolean) {
      const a = rawA.slice(0, 100);
      const b = rawB.slice(0, 100);
      let alias = a;
      if (cond) alias = b;
      alias.push("x");
      const ph = a.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...a).all();
    }
    function aliasGuardThenMutate(db: any, rawA: string[], rawB: string[], cond: boolean) {
      const a = rawA.slice(0, 120);
      const b = rawB.slice(0, 120);
      let alias = a;
      if (cond) alias = b;
      if (alias.length > 100) return [];
      a.push("x");
      const ph = alias.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...alias).all();
    }
    function multipleBindSites(db: any, raw: string[]) {
      const ids = raw.slice(0, 120);
      db.prepare(\`SELECT * FROM t1 WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
      if (ids.length > 100) return [];
      db.prepare(\`SELECT * FROM t2 WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
      ids.push("extra");
      return db.prepare(\`SELECT * FROM t3 WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
    function andGuardNotSound(db: any, raw: string[], flag: boolean) {
      const ids = raw.slice(0, 120);
      if (ids.length > 100 && flag) return [];
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
    function orGuardInsideThenNotSound(db: any, raw: string[], flag: boolean) {
      const ids = raw.slice(0, 120);
      if (ids.length <= 100 || flag) {
        return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
      }
      return [];
    }
    function forEachMutation(db: any, raw: string[], extra: string[]) {
      const ids = raw.slice(0, 100);
      const more = extra.slice(0, 2);
      more.forEach((m) => ids.push(m));
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
    function spliceInsert(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      ids.splice(0, 1, "a", "b");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
    function tryThrowAfterMut(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      try {
        ids.push("x");
        throw new Error("boom");
      } catch {}
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
    function dynamicIndexAssign(db: any, raw: string[], idx: number) {
      const ids = raw.slice(0, 100);
      ids[idx] = "x";
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ids.map(() => "?").join(",")})\`).bind(...ids).all();
    }
  `;
  const parsed = analyzeTsFile("backend/src/routes/r3_flow_fixture.ts", Buffer.from(fixture, "utf8"));
  const bySym = {};
  for (const s of parsed.prepare_sites) {
    (bySym[s.symbol] ||= []).push(s.live_max_dynamic_items);
  }
  assert.deepEqual(bySym.slice100Push1, [101]);
  assert.deepEqual(bySym.bindBeforeGuard, [120]);
  assert.deepEqual(bySym.guardBeforeBind, [100]);
  assert.deepEqual(bySym.exact100, [100]);
  assert.deepEqual(bySym.spreadAppendBounded, [105]);
  assert.deepEqual(bySym.spreadAppendUnbounded, [null]);
  assert.deepEqual(bySym.conditionalMutation, [101]);
  assert.deepEqual(bySym.conditionalGuardNonLeak, [120]);
  assert.deepEqual(bySym.aliasMutation, [101]);
  assert.deepEqual(bySym.conditionalAliasMutation, [101]);
  assert.deepEqual(bySym.aliasGuardThenMutate, [101]);
  assert.deepEqual(bySym.multipleBindSites, [120, 100, 101]);
  assert.deepEqual(bySym.andGuardNotSound, [120]);
  assert.deepEqual(bySym.orGuardInsideThenNotSound, [120]);
  assert.deepEqual(bySym.forEachMutation, [102]);
  assert.deepEqual(bySym.spliceInsert, [102]);
  assert.deepEqual(bySym.tryThrowAfterMut, [null]);
  assert.deepEqual(bySym.dynamicIndexAssign, [null]);

  const check = evaluateBindLimits({ prepare_sites: parsed.prepare_sites }, []);
  const over = check.spread_over_limit.map((s) => `${s.symbol}:${s.max_total_binds}`);
  for (const expected of [
    "slice100Push1:101",
    "bindBeforeGuard:120",
    "spreadAppendBounded:105",
    "conditionalMutation:101",
    "conditionalGuardNonLeak:120",
    "aliasMutation:101",
    "conditionalAliasMutation:101",
    "aliasGuardThenMutate:101",
    "multipleBindSites:120",
    "multipleBindSites:101",
    "andGuardNotSound:120",
    "orGuardInsideThenNotSound:120",
    "forEachMutation:102",
    "spliceInsert:102",
  ]) {
    assert.ok(over.includes(expected), `Missing ${expected} in ${JSON.stringify(over)}`);
  }
  assert.ok(!over.some((x) => x.startsWith("guardBeforeBind:") || x.startsWith("exact100:") || x === "multipleBindSites:100"));

  // Existing exams.ts theme-update route with +1 target after deduplication -> 201 grows to 202
  const examsRel = "backend/src/routes/exams.ts";
  const examsSrc = fs.readFileSync(path.join(REPO_ROOT, examsRel), "utf8");
  const getExamTotal = (src) => {
    const res = analyzeTsFile(examsRel, Buffer.from(src, "utf8"));
    const c = evaluateBindLimits({ prepare_sites: res.prepare_sites });
    return c.bind_overflow_families
      .find((f) => f.family === "selected_exam_theme_updates")
      .sites.find((s) => s.file === examsRel).max_total_binds;
  };
  assert.equal(getExamTotal(examsSrc.replace("targetIds = Array.from(dedup);", "targetIds = Array.from(dedup);\n    targetIds.push(id);")), 202);
  assert.equal(getExamTotal(examsSrc.replace("const resetToGlobal =", "targetIds.push(id);\n  const resetToGlobal =")), 202);
  assert.equal(getExamTotal(examsSrc.replace("targetIds = Array.from(dedup);", "targetIds = Array.from(dedup);\n    const alias = targetIds;\n    alias.push(id);")), 202);
  assert.equal(getExamTotal(examsSrc.replace("dedup.add(rawId.trim());", 'dedup.add(rawId.trim());\n        dedup.add(rawId.trim() + "_2");')), 202);

  // Confirm live backend scan reconciles pre-existing 101-bind bugs at broadcasts.ts:65 and generatedTests.ts:474
  // AND still detects them immediately when evaluated without baseline families (zero silent exemptions)
  const fullScan = scanBackendSources(REPO_ROOT);
  const rawCheck = evaluateBindLimits(fullScan, []);
  const realOver = new Set(rawCheck.spread_over_limit.map((s) => `${s.file}:${s.line}=${s.max_total_binds}`));
  assert.ok(realOver.has("backend/src/routes/broadcasts.ts:65=101"), JSON.stringify([...realOver]));
  assert.ok(realOver.has("backend/src/routes/generatedTests.ts:474=101"), JSON.stringify([...realOver]));
  const reconciledCheck = evaluateBindLimits(fullScan);
  assert.equal(reconciledCheck.spread_over_limit.length, 0, JSON.stringify(reconciledCheck.spread_over_limit));
  const famSiteMap = new Map();
  for (const f of reconciledCheck.bind_overflow_families) {
    for (const s of f.sites) famSiteMap.set(`${s.file}:${s.line}`, s.max_total_binds);
  }
  assert.equal(famSiteMap.get("backend/src/routes/broadcasts.ts:65"), 101);
  assert.equal(famSiteMap.get("backend/src/routes/generatedTests.ts:474"), 101);
});

test("R4 Gate 4 fails closed on bounded->unknown transitions, new unbounded spreads, invalid bounds, and 101->102/100 changes", () => {
  // 1. Proven maximum 100 becoming unknown (both push(...extra) and extra spread arg) MUST enter unresolved_bind_sites
  const safe100Src = `
    export function q(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
  `;
  const unknownPushSrc = `
    export function q(db: any, raw: string[], extra: string[]) {
      const ids = raw.slice(0, 100);
      ids.push(...extra);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids).all();
    }
  `;
  const unknownArgSrc = `
    export function q(db: any, raw: string[], extra: string[]) {
      const ids = raw.slice(0, 100);
      const ph = ids.map(() => "?").join(",");
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${ph})\`).bind(...ids, ...extra).all();
    }
  `;
  const rSafe = evaluateBindLimits({ prepare_sites: analyzeTsFile("backend/src/routes/r4_b.ts", Buffer.from(safe100Src, "utf8")).prepare_sites }, []);
  assert.equal(rSafe.spread_over_limit.length, 0);
  assert.equal(rSafe.unresolved_bind_sites.length, 0);
  assert.equal(rSafe.spread_bind_sites[0].live_max_dynamic_items, 100);

  for (const [label, src] of [["push(...extra)", unknownPushSrc], ["...ids, ...extra", unknownArgSrc]]) {
    const parsed = analyzeTsFile("backend/src/routes/r4_b.ts", Buffer.from(src, "utf8"));
    const check = evaluateBindLimits({ prepare_sites: parsed.prepare_sites }, []);
    assert.equal(check.spread_over_limit.length, 0, label);
    assert.equal(check.unresolved_bind_sites.length, 1, `Expected unresolved finding for ${label}`);
    assert.equal(check.unresolved_bind_sites[0].family, "unfrozen_spread_site", label);
    assert.ok(check.unresolved_bind_sites[0].reason, `Expected reason for ${label}`);
    assert.ok(check.unresolved_bind_sites[0].expr_hash, `Expected expr_hash for ${label}`);
    assert.ok(check.unresolved_bind_sites[0].raw_bind_text, `Expected raw_bind_text for ${label}`);
  }

  // 2. Non-integer / NaN / Infinity / negative dynamic bounds must fail closed as unresolved
  for (const badVal of [null, undefined, Number.NaN, Number.POSITIVE_INFINITY, -1, 1.5, "100"]) {
    const check = evaluateBindLimits({
      prepare_sites: [
        {
          file: "backend/src/routes/r4_bad.ts",
          line: 10,
          symbol: "f",
          enclosing_callable: "f",
          classification: "dynamic",
          has_bind: true,
          has_spread: true,
          fixed_bind_args: 0,
          spread_bind_args: 1,
          live_max_dynamic_items: badVal,
          bound_evidence: "bad_bound",
          expr_hash: "0123456789abcdef",
          raw_bind_text: "...ids",
        },
      ],
    }, []);
    assert.equal(check.unresolved_bind_sites.length, 1, `Expected fail-closed for bound=${String(badVal)}`);
    assert.equal(check.spread_bind_sites[0].live_max_dynamic_items, null);
  }

  // 2b. Invalid fixed_bind_args (negative, NaN, Infinity, non-integer, string, null, boolean) must fail closed
  for (const badFixed of [null, Number.NaN, Number.POSITIVE_INFINITY, -50, -1, 1.5, "10", "bad", true]) {
    const spreadCheck = evaluateBindLimits({
      prepare_sites: [
        {
          file: "backend/src/routes/r4_bad_fixed.ts",
          line: 10,
          symbol: "f",
          enclosing_callable: "f",
          classification: "dynamic",
          has_bind: true,
          has_spread: true,
          fixed_bind_args: badFixed,
          spread_bind_args: 1,
          live_max_dynamic_items: 102,
          bound_evidence: "lit<=102",
          expr_hash: "0123456789abcdef",
          raw_bind_text: "...ids",
        },
      ],
    }, []);
    assert.equal(spreadCheck.spread_over_limit.length, 0, `fixed=${String(badFixed)}`);
    assert.equal(spreadCheck.unresolved_bind_sites.length, 1, `Expected spread fail-closed for fixed=${String(badFixed)}`);
    assert.equal(spreadCheck.unresolved_bind_sites[0].reason, "invalid_fixed_bind_args");
    assert.equal(spreadCheck.unresolved_bind_sites[0].fixed_bind_args, null);

    const fixedOnlyCheck = evaluateBindLimits({
      prepare_sites: [
        {
          file: "backend/src/routes/r4_bad_fixed_only.ts",
          line: 11,
          symbol: "g",
          enclosing_callable: "g",
          classification: "static",
          sql: "SELECT 1 WHERE id = ?",
          placeholders: 1,
          has_bind: true,
          has_spread: false,
          fixed_bind_args: badFixed,
          spread_bind_args: 0,
          raw_bind_text: "id",
        },
      ],
    }, []);
    assert.equal(fixedOnlyCheck.unresolved_bind_sites.length, 1, `Expected non-spread fail-closed for fixed=${String(badFixed)}`);
    assert.equal(fixedOnlyCheck.unresolved_bind_sites[0].family, "unfrozen_fixed_bind_site");
    assert.equal(fixedOnlyCheck.unresolved_bind_sites[0].reason, "invalid_fixed_bind_args");
  }

  // 2c. Static SQL spread sites with unresolved dynamic bound must hash sql text so SQL edits change expr_hash
  const staticSpreadA = `export function f(db: any, ids: string[]) { return db.prepare("SELECT a FROM t WHERE id = ?").bind(...ids).all(); }`;
  const staticSpreadB = `export function f(db: any, ids: string[]) { return db.prepare("SELECT b, c FROM secret WHERE x = ?").bind(...ids).all(); }`;
  const resStaticA = evaluateBindLimits({ prepare_sites: analyzeTsFile("backend/src/routes/r4_static.ts", Buffer.from(staticSpreadA, "utf8")).prepare_sites }, []);
  const resStaticB = evaluateBindLimits({ prepare_sites: analyzeTsFile("backend/src/routes/r4_static.ts", Buffer.from(staticSpreadB, "utf8")).prepare_sites }, []);
  assert.ok(resStaticA.unresolved_bind_sites[0].expr_hash, "Expected hashed static SQL expr_hash");
  assert.notEqual(resStaticA.unresolved_bind_sites[0].expr_hash, resStaticB.unresolved_bind_sites[0].expr_hash);

  // 3. Reconciled 101-bind sites: broadcasts.ts:65 growing 101->102 and shrinking 101->100
  const bcRel = "backend/src/routes/broadcasts.ts";
  const bcSrc = fs.readFileSync(path.join(REPO_ROOT, bcRel), "utf8");
  const getBcTotal = (src) => {
    const check = evaluateBindLimits({ prepare_sites: analyzeTsFile(bcRel, Buffer.from(src, "utf8")).prepare_sites });
    return check.bind_overflow_families
      .find((f) => f.family === "broadcast_reactions_read")
      .sites.find((s) => s.site_id === "broadcasts_load_reactions_my_select").max_total_binds;
  };
  assert.equal(getBcTotal(bcSrc), 101);
  assert.equal(getBcTotal(bcSrc.replace("Math.min(100, Math.max(1, options?.limit ?? 100))", "Math.min(101, Math.max(1, options?.limit ?? 101))")), 102);
  assert.equal(getBcTotal(bcSrc.replace("Math.min(100, Math.max(1, options?.limit ?? 100))", "Math.min(99, Math.max(1, options?.limit ?? 99))")), 100);

  // 4. Reconciled generatedTests.ts:474 growing 101->102, shrinking 101->100, and enclosing_callable scoping
  const gtRel = "backend/src/routes/generatedTests.ts";
  const gtSrc = fs.readFileSync(path.join(REPO_ROOT, gtRel), "utf8");
  const getGtCheck = (src) => evaluateBindLimits({ prepare_sites: analyzeTsFile(gtRel, Buffer.from(src, "utf8")).prepare_sites });
  const getGtTotal = (src) => getGtCheck(src).bind_overflow_families
    .find((f) => f.family === "generated_tests_approve_all_clean")
    .sites.find((s) => s.site_id === "generated_tests_approve_all_clean_select").max_total_binds;
  assert.equal(getGtTotal(gtSrc), 101);
  assert.equal(getGtTotal(gtSrc.replace("binds.push(...requestedIds.slice(0, 100));", "binds.push(...requestedIds.slice(0, 101));")), 102);
  assert.equal(getGtTotal(gtSrc.replace("binds.push(...requestedIds.slice(0, 100));", "binds.push(...requestedIds.slice(0, 99));")), 100);

  // Adding a second `db.prepare(query).bind(...other)` in a DIFFERENT function must NOT be matched as approve-all-clean
  const gtExtra = gtSrc + `\nexport async function sneaky(db: any, query: string, other: string[]) { return db.prepare(query).bind(...other).all(); }\n`;
  const sneakyCheck = getGtCheck(gtExtra);
  assert.ok(
    sneakyCheck.unresolved_bind_sites.some((u) => u.enclosing_callable === "sneaky"),
    `Expected sneaky() to be flagged as unresolved: ${JSON.stringify(sneakyCheck.unresolved_bind_sites)}`
  );
  // Adding a second `db.prepare(query).bind(...extra)` BEFORE approve-all-clean in a different function also must NOT steal match
  const gtExtraBefore = `export async function sneakyBefore(db: any, query: string, other: string[]) { return db.prepare(query).bind(...other).all(); }\n` + gtSrc;
  const sneakyBeforeCheck = getGtCheck(gtExtraBefore);
  assert.ok(
    sneakyBeforeCheck.unresolved_bind_sites.some((u) => u.enclosing_callable === "sneakyBefore"),
    `Expected sneakyBefore() to be flagged as unresolved: ${JSON.stringify(sneakyBeforeCheck.unresolved_bind_sites)}`
  );
  assert.equal(
    sneakyBeforeCheck.bind_overflow_families
      .find((f) => f.family === "generated_tests_approve_all_clean")
      .sites[0].max_total_binds,
    101
  );
});

test("R3 Gate 4 closes adversarial soundness gaps: loop aliases, cond/logical aliases, length growth, loop reassignment, block shadowing, try/finally, condition side effects, indirect mutators", () => {
  const fixture = `
    function loopAliasPush(db: any, items: string[], raw: string[]) {
      const a = raw.slice(0, 100);
      for (const x of items) {
        const b = a;
        b.push(x);
      }
      return db.prepare(\`SELECT * FROM t WHERE id IN (\${a.map(() => "?").join(",")})\`).bind(...a).all();
    }
    function condAliasPush(db: any, cond: boolean, raw: string[]) {
      const a = raw.slice(0, 100);
      const b = raw.slice(0, 50);
      const alias = cond ? a : b;
      alias.push("extra");
      return db.prepare("SELECT 1").bind(...a).all();
    }
    function orAliasPush(db: any, raw: string[]) {
      const a = raw.slice(0, 100);
      const b = raw.slice(0, 50);
      const alias = a || b;
      alias.push("extra");
      return db.prepare("SELECT 1").bind(...a).all();
    }
    function lengthGrow(db: any, raw: string[]) {
      const a = raw.slice(0, 100);
      a.length = 120;
      return db.prepare("SELECT 1").bind(...a).all();
    }
    function loopSpreadReassignUnbounded(db: any, items: string[], raw: string[]) {
      let arr = raw.slice(0, 99);
      for (const x of items) {
        arr = [...arr, x];
      }
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function loopSpreadReassignBounded(db: any, items: string[], raw: string[]) {
      let arr = raw.slice(0, 99);
      const capped = items.slice(0, 5);
      for (const x of capped) {
        arr = [...arr, x];
      }
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function loopDoubleReassignBounded(db: any, items: string[], raw: string[]) {
      let arr = raw.slice(0, 10);
      const capped = items.slice(0, 5);
      for (const _x of capped) {
        arr = [...arr, ...arr];
      }
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function loopSelfDepCondReassign(db: any, items: string[], raw: string[]) {
      let arr = raw.slice(0, 99);
      for (const x of items) {
        arr = arr.length > 50 ? [...arr, x] : raw.slice(0, 50);
      }
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function loopConcatInForIn(db: any, obj: any, raw: string[]) {
      let arr = raw.slice(0, 99);
      for (const k in obj) {
        arr = arr.concat([k]);
      }
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function blockShadowArray(db: any, raw: string[]) {
      const ids = raw.slice(0, 120);
      {
        const ids = raw.slice(0, 50);
        void ids;
      }
      return db.prepare("SELECT 1").bind(...ids).all();
    }
    function blockShadowNumConst(db: any, raw: string[]) {
      const MAX = 120;
      {
        const MAX = 50;
        void MAX;
      }
      const arr = raw.slice(0, MAX);
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function tryReturnFinally(db: any, raw: string[]) {
      const arr = raw.slice(0, 100);
      try {
        arr.push("x");
        return;
      } finally {
        db.prepare("SELECT 1").bind(...arr).all();
      }
    }
    function tryNestedReturnFinally(db: any, raw: string[]) {
      const ids = raw.slice(0, 100);
      try {
        if (Math.random() > 0.5) {
          ids.push("x");
          return;
        }
      } finally {
        db.prepare("SELECT 1").bind(...ids).all();
      }
    }
    function tryReassignCatch(db: any, raw: string[]) {
      let arr = raw.slice(0, 100);
      try {
        arr = raw.slice(0, 120);
        throw new Error("boom");
      } catch {
        return db.prepare("SELECT 1").bind(...arr).all();
      }
    }
    function guardSideEffectAnd(db: any, raw: string[]) {
      const arr = raw.slice(0, 100);
      if (arr.length <= 100 && arr.push("x") > 0) {
        return db.prepare("SELECT 1").bind(...arr).all();
      }
      return null;
    }
    function guardSideEffectOrReturn(db: any, raw: string[]) {
      const arr = raw.slice(0, 100);
      if (arr.length > 100 || arr.push("x") < 0) return null;
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function pushApply(db: any, raw: string[], extra: string[]) {
      const arr = raw.slice(0, 100);
      arr.push.apply(arr, extra);
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function objectAssign(db: any, raw: string[], extra: string[]) {
      const arr = raw.slice(0, 100);
      Object.assign(arr, extra);
      return db.prepare("SELECT 1").bind(...arr).all();
    }
    function reflectApply(db: any, raw: string[], extra: string[]) {
      const arr = raw.slice(0, 100);
      Reflect.apply(Array.prototype.push, arr, extra);
      return db.prepare("SELECT 1").bind(...arr).all();
    }
  `;
  const parsed = analyzeTsFile("backend/src/routes/r3_adversarial_fixture.ts", Buffer.from(fixture, "utf8"));
  const bySym = Object.fromEntries(parsed.prepare_sites.map((s) => [s.symbol, s.live_max_dynamic_items]));
  assert.equal(bySym.loopAliasPush, null);
  assert.equal(bySym.condAliasPush, 101);
  assert.equal(bySym.orAliasPush, 101);
  assert.equal(bySym.lengthGrow, 120);
  assert.equal(bySym.loopSpreadReassignUnbounded, null);
  assert.equal(bySym.loopSpreadReassignBounded, 104);
  assert.equal(bySym.loopDoubleReassignBounded, null);
  assert.equal(bySym.loopSelfDepCondReassign, null);
  assert.equal(bySym.loopConcatInForIn, null);
  assert.equal(bySym.blockShadowArray, 120);
  assert.equal(bySym.blockShadowNumConst, 120);
  assert.equal(bySym.tryReturnFinally, 101);
  assert.equal(bySym.tryNestedReturnFinally, 101);
  assert.equal(bySym.tryReassignCatch, 120);
  assert.equal(bySym.guardSideEffectAnd, 101);
  assert.equal(bySym.guardSideEffectOrReturn, 101);
  assert.equal(bySym.pushApply, null);
  assert.equal(bySym.objectAssign, null);
  assert.equal(bySym.reflectApply, null);
});

test("R5 Gate 4 unresolved-site logic/deps fingerprints and proven lower-bound overflow catch INIT_103, APPEND_103, helpers, and preserve whitespace stability", () => {
  const mcpRel = "backend/src/mcp/eveMcpService.ts";
  const mcpSrc = fs.readFileSync(path.join(REPO_ROOT, mcpRel), "utf8");
  const getTarget = (src) => {
    const parsed = analyzeTsFile(mcpRel, Buffer.from(src, "utf8"));
    const check = evaluateBindLimits({ prepare_sites: parsed.prepare_sites }, []);
    const target = check.unresolved_bind_sites.find(
      (u) => u.enclosing_callable === "resolveReportForMcp#buildReportStatusUpdate"
    );
    assert.ok(target, "Expected buildReportStatusUpdate unresolved entry");
    return { target, check };
  };

  const base = getTarget(mcpSrc);
  assert.match(base.target.logic_hash || "", /^[0-9a-f]{32}$/);
  assert.equal(base.target.live_min_dynamic_items, 1);
  assert.equal(base.check.spread_over_limit.length, 0);

  // INIT_103: status + 101 extra columns at initialization + 1 WHERE value = 103
  const extraSets = Array.from({ length: 101 }, (_, i) => `"col_${i + 1} = ?"`).join(", ");
  const extraVals = Array.from({ length: 101 }, (_, i) => `"v_${i + 1}"`).join(", ");
  const init103Src = mcpSrc.replace(
    '    const sets = ["status = ?"];\n    const binds: Array<string | number> = [targetStatus];',
    `    const sets = ["status = ?", ${extraSets}];\n    const binds: Array<string | number> = [targetStatus, ${extraVals}];`
  );
  assert.notEqual(init103Src, mcpSrc);
  const init103 = getTarget(init103Src);
  assert.notEqual(init103.target.logic_hash, base.target.logic_hash);
  assert.equal(init103.target.live_min_dynamic_items, 102);
  assert.ok(
    init103.check.spread_over_limit.some((s) => s.lower_bound_overflow === true && s.min_total_binds === 102),
    `Expected lower_bound_overflow=true for INIT_103: ${JSON.stringify(init103.check.spread_over_limit)}`
  );

  // APPEND_103: status + 101 extra columns pushed before binds.push(...whereBinds)
  const appendLines = Array.from({ length: 101 }, (_, i) => `    sets.push("col_${i + 1} = ?");\n    binds.push("v_${i + 1}");`).join("\n");
  const append103Src = mcpSrc.replace(
    "    binds.push(...whereBinds);",
    `${appendLines}\n    binds.push(...whereBinds);`
  );
  assert.notEqual(append103Src, mcpSrc);
  const append103 = getTarget(append103Src);
  assert.notEqual(append103.target.logic_hash, base.target.logic_hash);
  assert.equal(append103.target.live_min_dynamic_items, 102);
  assert.ok(
    append103.check.spread_over_limit.some((s) => s.lower_bound_overflow === true && s.min_total_binds === 102),
    `Expected lower_bound_overflow=true for APPEND_103: ${JSON.stringify(append103.check.spread_over_limit)}`
  );

  // Alias and branch edits invalidate logic_hash without false-positive lower-bound overflow
  const aliasSrc = mcpSrc.replace(
    "    binds.push(...whereBinds);",
    "    const alias = binds;\n    alias.push(...whereBinds);"
  );
  assert.notEqual(getTarget(aliasSrc).target.logic_hash, base.target.logic_hash);

  const branchSrc = mcpSrc.replace(
    '    const binds: Array<string | number> = [targetStatus];',
    '    const binds: Array<string | number> = [targetStatus];\n    if (shouldNotifyStudent) { binds.push("opt"); }'
  );
  const branchRes = getTarget(branchSrc);
  assert.notEqual(branchRes.target.logic_hash, base.target.logic_hash);
  assert.equal(branchRes.target.live_min_dynamic_items, 1);

  // Whitespace, comment, and line-shift stability
  const wsSrc = mcpSrc.replace(
    "  const buildReportStatusUpdate = (",
    "\n\n  // Formatting and line-shift control\n  const buildReportStatusUpdate = ("
  );
  const wsRes = getTarget(wsSrc);
  assert.equal(wsRes.target.logic_hash, base.target.logic_hash);

  // Synthetic proven lower-bound sound checks (no false positives on shrink/filter/Set/may-alias)
  const arr101 = Array.from({ length: 101 }, (_, i) => `"v${i}"`).join(",");
  const arr99 = Array.from({ length: 99 }, (_, i) => `"v${i}"`).join(",");
  const synSrc = `
    export function lbLiteralSpread(db: any, unknown: string[]) {
      const b = [${arr101}];
      b.push(...unknown);
      return db.prepare("SELECT 1").bind(...b).all();
    }
    export function lbFixedPlusSpread(db: any, unknown: string[]) {
      const b = [${arr99}];
      b.push(...unknown);
      return db.prepare("SELECT 1").bind("f1", "f2", ...b).all();
    }
    export function lbFilterSafe(db: any, unknown: string[]) {
      const b = [${arr101}].filter(Boolean);
      b.push(...unknown);
      return db.prepare("SELECT 1").bind(...b).all();
    }
    export function lbPopSafe(db: any, unknown: string[]) {
      const b = [${arr101}];
      b.pop();
      b.push(...unknown);
      return db.prepare("SELECT 1").bind(...b).all();
    }
    export function lbSetSafe(db: any, unknown: string[]) {
      const b = new Set([${arr101}]);
      b.add("x");
      return db.prepare("SELECT 1").bind(...b, ...unknown).all();
    }
    export function lbMayAliasSafe(db: any, cond: boolean, unknown: string[]) {
      const a = [${arr99}];
      const b = [];
      const m = cond ? a : b;
      m.push("x", "y");
      a.push(...unknown);
      return db.prepare("SELECT 1").bind(...a).all();
    }
  `;
  const synCheck = evaluateBindLimits(
    { prepare_sites: analyzeTsFile("backend/src/routes/r5_lb.ts", Buffer.from(synSrc, "utf8")).prepare_sites },
    []
  );
  const lbSyms = new Set(synCheck.spread_over_limit.filter((s) => s.lower_bound_overflow).map((s) => s.symbol));
  assert.deepEqual([...lbSyms].sort(), ["lbFixedPlusSpread", "lbLiteralSpread"]);

  // Adversarial minBound soundness controls (must NEVER emit false-positive lower_bound_overflow)
  const advSrc = `
    declare function maybeShrink(x: any[]): void;
    export function lbLenPostDec(db: any, u: string[]) { const b = [${arr101}]; b.length--; b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbLenPreDec(db: any, u: string[]) { const b = [${arr101}]; --b.length; b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbLenMinusEq(db: any, u: string[]) { const b = [${arr101}]; b.length -= 100; b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbLenBracket(db: any, u: string[]) { const b = [${arr101}]; b["length"] = 0; b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbBracketPop(db: any, u: string[]) { const b = [${arr101}]; b["pop"](); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbExternalShrink(db: any, u: string[]) { const b = [${arr101}]; maybeShrink(b); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbForEachPop(db: any, u: string[]) { const b = [${arr101}]; [1].forEach(() => { b.pop(); }); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbIifePop(db: any, u: string[]) { const b = [${arr101}]; (() => { b.pop(); })(); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbMapMutateSelf(db: any, u: string[]) { const b = [${arr101}]; const c = b.map((x) => { b.pop(); return x; }); c.push(...u); return db.prepare("SELECT 1").bind(...c).all(); }
    export function lbFilterVarSafe(db: any, u: string[]) { const b = [${arr101}]; const c = b.filter(Boolean); c.push(...u); return db.prepare("SELECT 1").bind(...c).all(); }
    export function lbSetVarSafe(db: any, u: string[]) { const b = [${arr101}]; const c = new Set(b); return db.prepare("SELECT 1").bind(...c, ...u).all(); }
    export function lbSliceOneArg(db: any, u: string[]) { const b = [${arr101}]; const c = b.slice(1); c.push(...u); return db.prepare("SELECT 1").bind(...c).all(); }
    export function lbSliceNeg(db: any, u: string[]) { const b = [${arr101}]; const c = b.slice(0, -1); c.push(...u); return db.prepare("SELECT 1").bind(...c).all(); }
    export function lbLoopPop(db: any, u: string[]) { const b = [${arr101}]; for (let i = 0; i < 1; i++) { b.pop(); } b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbReflectPop(db: any, u: string[]) { const b = [${arr101}]; Reflect.apply(Array.prototype.pop, b, []); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbProtoPopCall(db: any, u: string[]) { const b = [${arr101}]; Array.prototype.pop.call(b); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbBoundPop(db: any, u: string[]) { const b = [${arr101}]; const p = b.pop.bind(b); p(); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbDestructPop(db: any, u: string[]) { const b = [${arr101}]; const { pop } = b; pop.call(b); b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
    export function lbDeleteSparseTrue(db: any, u: string[]) { const b = [${arr101}]; delete b[0]; b.push(...u); return db.prepare("SELECT 1").bind(...b).all(); }
  `;
  const advCheck = evaluateBindLimits(
    { prepare_sites: analyzeTsFile("backend/src/routes/r5_adv_lb.ts", Buffer.from(advSrc, "utf8")).prepare_sites },
    []
  );
  const advSyms = new Set(advCheck.spread_over_limit.filter((s) => s.lower_bound_overflow).map((s) => s.symbol));
  assert.deepEqual([...advSyms].sort(), ["lbDeleteSparseTrue"]);

  // Verify aliasGroupIds fix cleanly proves generatedTests POST /bulk-status <= 100
  const gtRel = "backend/src/routes/generatedTests.ts";
  const gtRes = analyzeTsFile(gtRel, fs.readFileSync(path.join(REPO_ROOT, gtRel)));
  const bulkSite = gtRes.prepare_sites.find((s) => s.raw_bind_text === "...ids" && s.line < 400);
  assert.ok(bulkSite, "Expected POST /bulk-status site");
  assert.equal(bulkSite.live_max_dynamic_items, 100);
  assert.equal(bulkSite.bound_evidence, "length_gt:rawIds<=100");
});

test("R5 Gate 4 deps_hash & logic_hash catch barrel re-exports, aliased/default exports, namespace bracket/destructure, and transitive callers", () => {
  const getHash = (files) => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "eve-r5-deps-"));
    try {
      for (const [rel, content] of Object.entries(files)) {
        const full = path.join(dir, rel);
        fs.mkdirSync(path.dirname(full), { recursive: true });
        fs.writeFileSync(full, content, "utf8");
      }
      const scan = scanBackendSources(dir);
      const s = scan.prepare_sites.find((x) => x.file === "backend/src/target.ts" && x.has_spread && x.live_max_dynamic_items === null);
      assert.ok(s, "Expected unresolved site in backend/src/target.ts");
      return { logic: s.logic_hash, deps: s.deps_hash };
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  };
  const cases = [
    {
      name: "barrel_reexport",
      base: {
        "backend/src/target.ts": `export function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }`,
        "backend/src/barrel.ts": `export { run } from "./target";`,
        "backend/src/caller.ts": `import { run } from "./barrel"; export function go(db: any) { return run(db, ["a"]); }`,
      },
      mut: { "backend/src/caller.ts": `import { run } from "./barrel"; export function go(db: any) { return run(db, ["a", "b"]); }` },
    },
    {
      name: "star_reexport",
      base: {
        "backend/src/target.ts": `export function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }`,
        "backend/src/barrel.ts": `export * from "./target";`,
        "backend/src/caller.ts": `import { run } from "./barrel"; export function go(db: any) { return run(db, ["a"]); }`,
      },
      mut: { "backend/src/caller.ts": `import { run } from "./barrel"; export function go(db: any) { return run(db, ["a", "b"]); }` },
    },
    {
      name: "aliased_local_export",
      base: {
        "backend/src/target.ts": `function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }\nexport { run as pub };`,
        "backend/src/caller.ts": `import { pub } from "./target"; export function go(db: any) { return pub(db, ["a"]); }`,
      },
      mut: { "backend/src/caller.ts": `import { pub } from "./target"; export function go(db: any) { return pub(db, ["a", "b"]); }` },
    },
    {
      name: "default_export_fn",
      base: {
        "backend/src/target.ts": `export default function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }`,
        "backend/src/caller.ts": `import run from "./target"; export function go(db: any) { return run(db, ["a"]); }`,
      },
      mut: { "backend/src/caller.ts": `import run from "./target"; export function go(db: any) { return run(db, ["a", "b"]); }` },
    },
    {
      name: "ns_bracket_and_destructure",
      base: {
        "backend/src/target.ts": `export function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }`,
        "backend/src/caller.ts": `import * as T from "./target"; export function go(db: any) { return T["run"](db, ["a"]); }`,
      },
      mut: { "backend/src/caller.ts": `import * as T from "./target"; export function go(db: any) { const { run } = T; return run(db, ["a", "b"]); }` },
    },
    {
      name: "alias_export_helper_const",
      base: {
        "backend/src/helpers.ts": `const EXTRA = ["x"]; function getExtra() { return EXTRA; } export { getExtra };`,
        "backend/src/target.ts": `import { getExtra } from "./helpers"; export function run(db: any, items: any[]) { const b = [...getExtra(), ...items]; return db.prepare("SELECT 1").bind(...b).all(); }`,
      },
      mut: { "backend/src/helpers.ts": `const EXTRA = ["x", "y"]; function getExtra() { return EXTRA; } export { getExtra };` },
    },
    {
      name: "same_file_transitive_and_nested",
      base: {
        "backend/src/target.ts": `function inner(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); } function mid(db: any, items: any[]) { return inner(db, items); } export function outer(db: any) { const x = ["a"]; return (() => mid(db, x))(); }`,
      },
      mut: { "backend/src/target.ts": `function inner(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); } function mid(db: any, items: any[]) { return inner(db, items); } export function outer(db: any) { const x = ["a", "b"]; return (() => mid(db, x))(); }` },
    },
    {
      name: "cross_file_transitive_caller",
      base: {
        "backend/src/target.ts": `export function run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }`,
        "backend/src/mid.ts": `import { run } from "./target"; export function mid(db: any, items: any[]) { return run(db, items); }`,
        "backend/src/top.ts": `import { mid } from "./mid"; export function top(db: any) { return mid(db, ["a"]); }`,
      },
      mut: { "backend/src/top.ts": `import { mid } from "./mid"; export function top(db: any) { return mid(db, ["a", "b"]); }` },
    },
  ];
  for (const c of cases) {
    const b = getHash(c.base);
    const m = getHash({ ...c.base, ...c.mut });
    assert.ok(b.logic !== m.logic || b.deps !== m.deps, `${c.name}: hash failed to change!`);
  }
});

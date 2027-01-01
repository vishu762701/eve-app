import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { pathToFileURL } from "node:url";
import { Hono } from "hono";
import { countBindPlaceholders, D1_MAX_BINDS, scanBackendSources } from "./phase1SourceGates.mjs";
import { isolatedD1 } from "./sqliteD1.mjs";

export const FREE_TIER_CEILINGS = {
  d1_writes_per_day: 100_000,
  d1_reads_per_day: 5_000_000,
  worker_requests_per_day: 100_000,
  d1_db_storage_bytes: 500 * 1024 * 1024,
  d1_account_storage_bytes: 5 * 1024 * 1024 * 1024,
};

export const KNOWN_BIND_OVERFLOW_FAMILIES = [
  {
    family: "selected_exam_theme_updates",
    sites: [
      {
        site_id: "exams_leaderboard_theme_update",
        file: "backend/src/routes/exams.ts",
        line: 3449,
        sql_shape: "UPDATE exams SET leaderboard_theme = ? WHERE id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 200,
        max_total_binds: 201,
      },
      {
        site_id: "admin_config_leaderboard_theme_update",
        file: "backend/src/routes/admin/adminConfig.ts",
        line: 916,
        sql_shape: "UPDATE exams SET leaderboard_theme = ? WHERE id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 200,
        max_total_binds: 201,
      },
    ],
  },
  {
    family: "room_history_enrichment",
    sites: [
      {
        site_id: "rooms_hydrate_comment_counts",
        file: "backend/src/routes/rooms.ts",
        line: 587,
        sql_shape: "SELECT thread_top_msg_id, COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND thread_top_msg_id IN (${...}) AND status = 'sent' GROUP BY thread_top_msg_id",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
      {
        site_id: "rooms_hydrate_reaction_counts",
        file: "backend/src/routes/rooms.ts",
        line: 597,
        sql_shape: "SELECT msg_id, emoji, COUNT(*) as cnt FROM eve_room_reactions WHERE room_id = ? AND msg_id IN (${...}) GROUP BY msg_id, emoji",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
      {
        site_id: "rooms_hydrate_my_reactions",
        file: "backend/src/routes/rooms.ts",
        line: 608,
        sql_shape: "SELECT msg_id, emoji FROM eve_room_reactions WHERE room_id = ? AND msg_id IN (${...}) AND user_id = ? ORDER BY created_at ASC",
        fixed_binds: 2,
        max_dynamic_items: 100,
        max_total_binds: 102,
      },
      {
        site_id: "rooms_hydrate_poll_counts",
        file: "backend/src/routes/rooms.ts",
        line: 621,
        sql_shape: "SELECT msg_id, option_index, COUNT(*) as cnt FROM eve_room_poll_votes WHERE room_id = ? AND msg_id IN (${...}) GROUP BY msg_id, option_index",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
      {
        site_id: "rooms_hydrate_my_votes",
        file: "backend/src/routes/rooms.ts",
        line: 634,
        sql_shape: "SELECT msg_id, option_index FROM eve_room_poll_votes WHERE room_id = ? AND msg_id IN (${...}) AND user_id = ?",
        fixed_binds: 2,
        max_dynamic_items: 100,
        max_total_binds: 102,
      },
      {
        site_id: "rooms_hydrate_replies",
        file: "backend/src/routes/rooms.ts",
        line: 646,
        sql_shape: "SELECT id, sender_name, text, media_type, status FROM eve_room_messages WHERE room_id = ? AND id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
    ],
  },
  {
    family: "room_events_hydration",
    sites: [
      {
        site_id: "rooms_events_messages_select",
        file: "backend/src/routes/rooms.ts",
        line: 1571,
        sql_shape: "SELECT * FROM eve_room_messages WHERE room_id = ? AND id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
    ],
  },
  {
    family: "room_viewed_message_update_and_readback",
    sites: [
      {
        site_id: "rooms_read_views_update",
        file: "backend/src/routes/rooms.ts",
        line: 3143,
        sql_shape: "UPDATE eve_room_messages SET views_count = views_count + 1 WHERE room_id = ? AND status = 'sent' AND id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
      {
        site_id: "rooms_read_views_select",
        file: "backend/src/routes/rooms.ts",
        line: 3166,
        sql_shape: "SELECT id, views_count FROM eve_room_messages WHERE room_id = ? AND id IN (${...})",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
    ],
  },
  {
    family: "broadcast_delete_and_announcement_cleanup",
    sites: [
      {
        site_id: "broadcasts_bulk_unpin",
        file: "backend/src/routes/broadcasts.ts",
        line: 1081,
        sql_shape: "UPDATE eve_rooms SET pinned_msg_id = 0, pinned_until = 0, updated_at = ? WHERE id = 'announcements' AND pinned_msg_id IN ( SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${...}) )",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
      {
        site_id: "broadcasts_bulk_insert_deleted_event",
        file: "backend/src/routes/broadcasts.ts",
        line: 1090,
        sql_shape: "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_deleted', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${...}) AND status = 'sent'",
        fixed_binds: 2,
        max_dynamic_items: 100,
        max_total_binds: 102,
      },
      {
        site_id: "broadcasts_bulk_mark_deleted",
        file: "backend/src/routes/broadcasts.ts",
        line: 1096,
        sql_shape: "UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${...}) AND status != 'deleted'",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
      },
    ],
  },
  {
    family: "broadcast_reactions_read",
    sites: [
      {
        site_id: "broadcasts_load_reactions_my_select",
        file: "backend/src/routes/broadcasts.ts",
        line: 65,
        sql_shape: "SELECT broadcast_id, emoji FROM broadcast_reactions WHERE broadcast_id IN (${...}) AND user_id = ?",
        fixed_binds: 1,
        max_dynamic_items: 100,
        max_total_binds: 101,
        deferred_note: "catch {} at line 78 silently swallows D1 bind overflow errors when broadcastIds.length === 100 and userId is set",
      },
    ],
  },
  {
    family: "generated_tests_approve_all_clean",
    sites: [
      {
        site_id: "generated_tests_approve_all_clean_select",
        file: "backend/src/routes/generatedTests.ts",
        line: 474,
        enclosing_callable: "route:POST /approve-all-clean",
        sql_shape: "query",
        fixed_binds: 0,
        max_dynamic_items: 101,
        max_total_binds: 101,
        deferred_phase3_debt: "Placeholder/bind mismatch when requestedIds.length > 100: placeholders uses full requestedIds while binds uses requestedIds.slice(0, 100)",
      },
    ],
  },
];

export function validateBindBudget(totalBinds, maxBinds = D1_MAX_BINDS) {
  if (!Number.isInteger(totalBinds) || totalBinds < 0) {
    return { ok: false, reason: "invalid_bind_count", totalBinds, maxBinds };
  }
  if (totalBinds > maxBinds) {
    return { ok: false, reason: "exceeds_d1_bind_limit", totalBinds, maxBinds };
  }
  return { ok: true, totalBinds, maxBinds };
}

export function validateExpandedInListBindBudget(sql, fixedBinds, listLength, maxBinds = D1_MAX_BINDS) {
  const staticCount = typeof sql === "string" ? countBindPlaceholders(sql) : 0;
  const total = Math.max(fixedBinds, staticCount) + listLength;
  return validateBindBudget(total, maxBinds);
}

export function classifySqlFailure(site, message) {
  const sql = String(site.sql || "");
  if (/\bd1_migrations\b/i.test(sql)) {
    return "wrangler_bookkeeping";
  }
  if (
    site.file === "backend/src/services/adminSyllabusCopilot.ts" &&
    /ON CONFLICT clause does not match/i.test(message) &&
    /official_document_links/i.test(sql)
  ) {
    return "historical_compat_branch";
  }
  return "real_schema_error";
}

export function replayMigrationsAndInspect(repoRoot) {
  const migDir = path.join(repoRoot, "backend", "migrations");
  if (!fs.existsSync(migDir)) {
    throw new Error(`Missing migrations directory: ${migDir}`);
  }
  const files = fs
    .readdirSync(migDir)
    .filter((f) => f.endsWith(".sql"))
    .sort();
  if (files.length === 0) {
    throw new Error("No migration files found");
  }

  const hashes = {};
  const gaps = [];
  let expected = 1;
  for (const file of files) {
    const m = /^(\d{4})_/.exec(file);
    if (!m) {
      throw new Error(`Invalid migration filename prefix: ${file}`);
    }
    const num = Number(m[1]);
    if (num !== expected) {
      gaps.push({ expected, actual: num, file });
    }
    expected = num + 1;
    const raw = fs.readFileSync(path.join(migDir, file));
    hashes[file] = crypto.createHash("sha256").update(raw).digest("hex");
  }

  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec("PRAGMA foreign_keys = ON;");
  for (const file of files) {
    const sql = fs.readFileSync(path.join(migDir, file), "utf8");
    sqlite.exec(sql);
  }

  const tables = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
    .all()
    .map((r) => r.name);
  const indexes = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type='index' AND sql IS NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY name")
    .all()
    .map((r) => r.name);
  const triggers = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type='trigger' ORDER BY name")
    .all()
    .map((r) => r.name);
  const integrityRows = sqlite.prepare("PRAGMA integrity_check").all();
  const integrityOk = integrityRows.length === 1 && integrityRows[0].integrity_check === "ok";
  const fkViolations = sqlite.prepare("PRAGMA foreign_key_check").all();

  return {
    sqlite,
    schema: {
      migration_count: files.length,
      first_migration: files[0],
      last_migration: files[files.length - 1],
      continuity_gaps: gaps,
      tables_count: tables.length,
      indexes_count: indexes.length,
      triggers_count: triggers.length,
      triggers,
      integrity_ok: integrityOk,
      fk_violations: fkViolations.length,
      migration_hashes: hashes,
    },
  };
}

export function evaluateBindLimits(sourceScan, baseFamilies = KNOWN_BIND_OVERFLOW_FAMILIES) {
  const staticOverLimit = [];
  const fixedOverLimit = [];
  const spreadBindSites = [];
  const spreadOverLimit = [];
  const placeholderErrors = [];
  const unresolvedBindSites = [];

  const normalizeDynamicBound = (val) => (Number.isSafeInteger(val) && val >= 0 ? val : null);
  const normalizeFixedBound = (val) =>
    val === undefined ? 0 : Number.isSafeInteger(val) && val >= 0 ? val : null;
  const resolveExprHash = (site) => {
    if (typeof site.expr_hash === "string" && site.expr_hash.length > 0) return site.expr_hash;
    if (typeof site.sql === "string" && site.sql.length > 0) {
      return crypto.createHash("sha256").update(site.sql).digest("hex").slice(0, 16);
    }
    return null;
  };

  for (const site of sourceScan.prepare_sites) {
    if (site.placeholder_error) {
      placeholderErrors.push({
        file: site.file,
        line: site.line,
        symbol: site.symbol,
        error: site.placeholder_error,
      });
    }
    if (site.classification === "static" && Number(site.placeholders || 0) > D1_MAX_BINDS) {
      staticOverLimit.push({
        file: site.file,
        line: site.line,
        symbol: site.symbol,
        placeholders: site.placeholders,
        max_binds: D1_MAX_BINDS,
      });
    }
    if (site.has_bind) {
      const fixedCount = normalizeFixedBound(site.fixed_bind_args);
      if (fixedCount === null) {
        if (!site.has_spread) {
          unresolvedBindSites.push({
            family: "unfrozen_fixed_bind_site",
            site_id: `${site.file}:${site.line}`,
            file: site.file,
            line: site.line,
            prepare_line: site.line,
            symbol: site.symbol,
            enclosing_callable: site.enclosing_callable || null,
            fixed_bind_args: null,
            spread_bind_args: normalizeFixedBound(site.spread_bind_args) ?? 0,
            expr_hash: resolveExprHash(site),
            raw_bind_text: site.raw_bind_text || "",
            reason: "invalid_fixed_bind_args",
          });
        }
      } else if (fixedCount > D1_MAX_BINDS) {
        fixedOverLimit.push({
          file: site.file,
          line: site.line,
          symbol: site.symbol,
          fixed_bind_args: fixedCount,
          max_binds: D1_MAX_BINDS,
        });
      }
    }
    if (site.has_spread) {
      spreadBindSites.push({
        file: site.file,
        line: site.line,
        symbol: site.symbol,
        enclosing_callable: site.enclosing_callable || null,
        fixed_bind_args: normalizeFixedBound(site.fixed_bind_args),
        spread_bind_args: normalizeFixedBound(site.spread_bind_args),
        live_max_dynamic_items: normalizeDynamicBound(site.live_max_dynamic_items),
        bound_evidence: site.bound_evidence || null,
        expr_hash: resolveExprHash(site),
        raw_bind_text: site.raw_bind_text || "",
      });
    }
  }

  // Match the individually frozen overflow families strictly by (file, normalized sql_shape, optional enclosing_callable)
  // with NO silent fallback to historical fixed_binds or max_dynamic_items when matching or bound resolution fails.
  const prepareSitesByFile = new Map();
  for (const site of sourceScan.prepare_sites) {
    if (!prepareSitesByFile.has(site.file)) prepareSitesByFile.set(site.file, []);
    prepareSitesByFile.get(site.file).push(site);
  }
  const matchedPrepareSites = new Set();
  const families = baseFamilies.map((fam) => ({
    family: fam.family,
    sites: fam.sites.map((s) => {
      const candidates = prepareSitesByFile.get(s.file) || [];
      const targetShape = (s.sql_shape || "").replace(/\s+/g, " ").trim();
      let matched = null;
      if (targetShape) {
        matched = candidates.find(
          (c) =>
            c.has_spread &&
            !matchedPrepareSites.has(c) &&
            (c.sql_shape || "").replace(/\s+/g, " ").trim() === targetShape &&
            (!s.enclosing_callable || c.enclosing_callable === s.enclosing_callable)
        );
      }
      if (!matched && !targetShape) {
        // Fallback only for synthetic callers that omit sql_shape
        matched = candidates
          .filter((c) => c.has_spread && !matchedPrepareSites.has(c) && c.line <= s.line && s.line - c.line <= 6)
          .sort((a, b) => (s.line - a.line) - (s.line - b.line))[0];
      }
      if (!matched) {
        unresolvedBindSites.push({
          family: fam.family,
          site_id: s.site_id || `${s.file}:${s.line}`,
          file: s.file,
          line: s.line,
          reason: "site_not_matched_in_ast",
        });
        return {
          ...(s.site_id ? { site_id: s.site_id } : {}),
          file: s.file,
          line: s.line,
          ...(s.enclosing_callable ? { enclosing_callable: s.enclosing_callable } : {}),
          fixed_binds: s.fixed_binds,
          max_dynamic_items: s.max_dynamic_items,
          prepare_line: null,
          live_fixed_binds: null,
          live_max_dynamic_items: null,
          bound_evidence: "unmatched",
          max_total_binds: null,
          unresolved: true,
        };
      }
      matchedPrepareSites.add(matched);
      const liveFixed = normalizeFixedBound(matched.fixed_bind_args);
      const liveDynamic = normalizeDynamicBound(matched.live_max_dynamic_items);
      if (liveFixed === null || liveDynamic === null) {
        unresolvedBindSites.push({
          family: fam.family,
          site_id: s.site_id || `${s.file}:${s.line}`,
          file: s.file,
          line: s.line,
          prepare_line: matched.line,
          reason: liveFixed === null ? "invalid_fixed_bind_args" : matched.bound_evidence || "unresolved_dynamic_bound",
        });
        return {
          ...(s.site_id ? { site_id: s.site_id } : {}),
          file: s.file,
          line: s.line,
          ...(s.enclosing_callable ? { enclosing_callable: s.enclosing_callable } : {}),
          fixed_binds: s.fixed_binds,
          max_dynamic_items: s.max_dynamic_items,
          prepare_line: matched.line,
          live_fixed_binds: liveFixed,
          live_max_dynamic_items: liveDynamic,
          bound_evidence: liveFixed === null ? "invalid_fixed_bind_args" : matched.bound_evidence || "unresolved",
          max_total_binds: null,
          unresolved: true,
        };
      }
      return {
        ...(s.site_id ? { site_id: s.site_id } : {}),
        file: s.file,
        line: s.line,
        ...(s.enclosing_callable ? { enclosing_callable: s.enclosing_callable } : {}),
        fixed_binds: liveFixed,
        max_dynamic_items: liveDynamic,
        prepare_line: matched.line,
        live_fixed_binds: liveFixed,
        live_max_dynamic_items: liveDynamic,
        bound_evidence: matched.bound_evidence || "resolved",
        max_total_binds: liveFixed + liveDynamic,
        ...(s.deferred_note ? { deferred_note: s.deferred_note } : {}),
        ...(s.deferred_phase3_debt ? { deferred_phase3_debt: s.deferred_phase3_debt } : {}),
      };
    }),
  }));

  // Any non-frozen spread site whose proven fixed + dynamic bound exceeds D1_MAX_BINDS
  // OR whose proven lower bound (fixed + min dynamic) exceeds D1_MAX_BINDS even with an unknown term
  // OR whose dynamic bound cannot be proven (null/unknown) must fail closed.
  for (const site of sourceScan.prepare_sites) {
    if (!site.has_spread || matchedPrepareSites.has(site)) continue;
    const liveFixed = normalizeFixedBound(site.fixed_bind_args);
    const liveSpread = normalizeFixedBound(site.spread_bind_args);
    const liveDynamic = normalizeDynamicBound(site.live_max_dynamic_items);
    const liveMinDynamic =
      site.live_min_dynamic_items === undefined ? 0 : normalizeDynamicBound(site.live_min_dynamic_items);
    if (liveFixed !== null && liveDynamic !== null) {
      const total = liveFixed + liveDynamic;
      if (total > D1_MAX_BINDS) {
        spreadOverLimit.push({
          file: site.file,
          line: site.line,
          symbol: site.symbol,
          fixed_bind_args: liveFixed,
          live_max_dynamic_items: liveDynamic,
          max_total_binds: total,
          bound_evidence: site.bound_evidence || "resolved",
        });
      }
    } else {
      if (liveFixed !== null && liveMinDynamic !== null && liveFixed + liveMinDynamic > D1_MAX_BINDS) {
        spreadOverLimit.push({
          file: site.file,
          line: site.line,
          symbol: site.symbol,
          fixed_bind_args: liveFixed,
          live_min_dynamic_items: liveMinDynamic,
          live_max_dynamic_items: null,
          min_total_binds: liveFixed + liveMinDynamic,
          max_total_binds: null,
          lower_bound_overflow: true,
          bound_evidence: site.bound_evidence || "unresolved_dynamic_bound",
        });
      }
      unresolvedBindSites.push({
        family: "unfrozen_spread_site",
        site_id: `${site.file}:${site.line}`,
        file: site.file,
        line: site.line,
        prepare_line: site.line,
        symbol: site.symbol,
        enclosing_callable: site.enclosing_callable || null,
        fixed_bind_args: liveFixed,
        spread_bind_args: liveSpread,
        live_min_dynamic_items: liveMinDynamic,
        expr_hash: resolveExprHash(site),
        raw_bind_text: site.raw_bind_text || "",
        logic_hash: typeof site.logic_hash === "string" ? site.logic_hash : null,
        deps_hash: typeof site.deps_hash === "string" ? site.deps_hash : null,
        reason: liveFixed === null ? "invalid_fixed_bind_args" : site.bound_evidence || "unresolved_dynamic_bound",
      });
    }
  }

  return {
    static_over_limit: staticOverLimit,
    fixed_over_limit: fixedOverLimit,
    spread_over_limit: spreadOverLimit,
    placeholder_errors: placeholderErrors,
    unresolved_bind_sites: unresolvedBindSites,
    spread_bind_sites: spreadBindSites,
    bind_overflow_families: families,
  };
}

export function validateSqlAgainstSchema(repoRoot, sqlite, scan = null) {
  const sourceScan = scan || scanBackendSources(repoRoot);
  const staticFailures = [];
  const dynamicSites = [];

  for (const site of sourceScan.prepare_sites) {
    if (site.classification === "static") {
      try {
        sqlite.prepare(site.sql);
        sqlite.prepare(`EXPLAIN ${site.sql}`);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        staticFailures.push({
          file: site.file,
          line: site.line,
          symbol: site.symbol,
          category: classifySqlFailure(site, msg),
          error: msg.slice(0, 200),
          sql_preview: String(site.sql || "").replace(/\s+/g, " ").trim().slice(0, 140),
        });
      }
    } else {
      dynamicSites.push({
        file: site.file,
        line: site.line,
        symbol: site.symbol,
        has_spread_bind: site.has_spread,
        fixed_bind_args: site.fixed_bind_args,
        expr_hash: site.expr_hash || crypto.createHash("sha256").update(String(site.raw_expr || "")).digest("hex").slice(0, 16),
      });
    }
  }

  return {
    summary: sourceScan.sql_summary,
    static_failures: staticFailures,
    dynamic_sites: dynamicSites,
  };
}

export async function measureCountedSubmitWriteBudget(questionCount = 100, repoRoot = null) {
  const attemptsUrl = repoRoot
    ? pathToFileURL(path.join(repoRoot, "backend", "src", "routes", "attempts.ts")).href
    : "../../src/routes/attempts.ts";
  const rateLimiterUrl = repoRoot
    ? pathToFileURL(path.join(repoRoot, "backend", "src", "middleware", "rateLimiter.ts")).href
    : "../../src/middleware/rateLimiter.ts";
  const { attemptRoutes } = await import(attemptsUrl);
  const { ipRateLimit, userRateLimit } = await import(rateLimiterUrl);
  const { sqlite, d1: baseD1, meter } = isolatedD1({ meter: true });
  // Support D1-style batch RETURNING results for rateLimiter.checkRateLimitsBatch without altering sqliteD1 defaults.
  const d1 = {
    prepare(sql) {
      const make = (values = []) => {
        const inner = baseD1.prepare(sql).bind(...values);
        return {
          ...inner,
          bind(...args) { return make(args); },
          async first() {
            if (/\bRETURNING\b/i.test(sql)) {
              const row = sqlite.prepare(sql).get(...values) || null;
              meter.statements++;
              if (values.length > meter.maxBinds) meter.maxBinds = values.length;
              const ch = row ? 1 : 0;
              meter.rowChanges += ch;
              meter.events.push({
                sql: String(sql).replace(/\s+/g, " ").trim().slice(0, 120),
                binds: values.length,
                changes: ch,
                inBatch: false,
              });
              return row;
            }
            return inner.first();
          },
          execute(inBatch = false) {
            if (/\bRETURNING\b/i.test(sql)) {
              const rows = sqlite.prepare(sql).all(...values);
              meter.statements++;
              if (values.length > meter.maxBinds) meter.maxBinds = values.length;
              meter.rowChanges += rows.length;
              if (inBatch) meter.batchMembers++;
              meter.events.push({
                sql: String(sql).replace(/\s+/g, " ").trim().slice(0, 120),
                binds: values.length,
                changes: rows.length,
                inBatch: Boolean(inBatch),
              });
              return { results: rows, meta: { changes: rows.length } };
            }
            return inner.execute(inBatch);
          },
        };
      };
      return make();
    },
    async batch(statements) {
      meter.batches++;
      sqlite.exec("BEGIN");
      try {
        const result = statements.map((s) => s.execute(true));
        sqlite.exec("COMMIT");
        return result;
      } catch (err) {
        sqlite.exec("ROLLBACK");
        throw err;
      }
    },
  };
  try {
    const uid = "budget-student-1";
    const examId = "budget-exam-1";
    const testId = "budget-test-1";
    const sessionId = "budget-session-1";
    const now = Date.now();

    sqlite.prepare(
      `INSERT INTO users (id, email, display_name, category, created_at, last_active) VALUES (?, ?, ?, 'General', ?, ?)`
    ).run(uid, "budget@eve.test", "Budget Student", now - 60_000, now - 60_000);
    sqlite.prepare(
      `INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, negative_marking_value, publish_mode)
       VALUES (?, 'Budget Exam', 'General', 60, ?, 0.25, 'live')`
    ).run(examId, questionCount);

    const questions = Array.from({ length: questionCount }, (_, idx) => ({
      id: `${testId}_${idx}`,
      question_text: `Question ${idx + 1}?`,
      option_a: "A",
      option_b: "B",
      option_c: "C",
      option_d: "D",
      correct_answer: "A",
      subject: `Subj ${(idx % 4) + 1}`,
      topic: `Topic ${(idx % 5) + 1}`,
      difficulty: "medium",
    }));

    sqlite.prepare(
      `INSERT INTO generated_tests (id, exam_id, exam_name, test_number, title, generated_at, status, question_count, time_limit_minutes, questions_json)
       VALUES (?, ?, 'Budget Exam', 1, 'Budget Paper', ?, 'live', ?, 60, ?)`
    ).run(testId, examId, now - 60_000, questionCount, JSON.stringify(questions));

    const attemptKey = `${examId}__${testId}`;
    const app = new Hono();
    app.use("/api/*", ipRateLimit());
    app.use("/api/*", async (c, next) => {
      c.set("user", { uid, email: "budget@eve.test", displayName: "Budget Student", isAdmin: false, isOwner: false, adminPermissions: [] });
      await next();
    });
    app.use("/api/*", userRateLimit());
    app.route("/api/attempts", attemptRoutes);

    const startRes = await app.request(
      "http://localhost/api/attempts/start",
      {
        method: "POST",
        headers: {
          "content-type": "application/json",
          "X-Eve-Client": "android/2",
          "cf-connecting-ip": "203.0.113.10",
        },
        body: JSON.stringify({
          examId: attemptKey,
        }),
      },
      { DB: d1 }
    );
    const startJson = await startRes.json().catch(() => ({}));
    if (startRes.status !== 200 || !startJson?.data?.clientAttemptId) {
      throw new Error(`Counted-submit start fixture failed with HTTP ${startRes.status}: ${JSON.stringify(startJson).slice(0, 300)}`);
    }
    const sessionInstId = String(startJson.data.clientAttemptId);

    const answers = Array.from({ length: questionCount }, (_, idx) => ({
      questionId: `${testId}_${idx}`,
      selected: idx % 2 === 0 ? "A" : "B",
      timeTakenSeconds: 5,
    }));

    meter.reset();
    const res = await app.request(
      "http://localhost/api/attempts/submit",
      {
        method: "POST",
        headers: {
          "content-type": "application/json",
          "X-Eve-Client": "android/2",
          "X-Eve-Session-Instance": sessionInstId,
          "cf-connecting-ip": "203.0.113.10",
        },
        body: JSON.stringify({
          examId: attemptKey,
          examName: "Budget Exam",
          category: "General",
          clientAttemptId: "budget-client-attempt-1",
          sessionInstanceId: sessionInstId,
          answers,
          timeTakenSeconds: questionCount * 5,
        }),
      },
      { DB: d1 }
    );
    const status = res.status;
    if (status !== 200 && status !== 201) {
      const errBody = await res.text().catch(() => "");
      throw new Error(`Counted-submit write-budget fixture failed with HTTP ${status}: ${errBody.slice(0, 300)}`);
    }
    const baseRowChanges = meter.rowChanges;
    const statements = meter.statements;
    const batches = meter.batches;
    const batchMembers = meter.batchMembers;
    const maxBinds = meter.maxBinds;
    const projectedDaily1000 = baseRowChanges * 1000;
    const rateLimitRowOverheadNote = "Includes real ipRateLimit + userRateLimit middleware D1 writes. Excludes secondary index writes (provider metric not exposed by SQLite changes()).";

    return {
      scenario: "new_user_counted_submit_q100",
      question_count: questionCount,
      http_status: status,
      base_row_changes: baseRowChanges,
      statements_executed: statements,
      batches_executed: batches,
      batch_member_statements: batchMembers,
      max_binds_observed: maxBinds,
      projected_writes_1000_submits: projectedDaily1000,
      free_tier_daily_writes_ceiling: FREE_TIER_CEILINGS.d1_writes_per_day,
      exceeds_free_tier_at_1000: projectedDaily1000 > FREE_TIER_CEILINGS.d1_writes_per_day,
      secondary_index_writes: "UNKNOWN_PROVIDER_METRIC",
      middleware_rate_limit_writes: "INCLUDED",
      note: rateLimitRowOverheadNote,
      scale_readiness: projectedDaily1000 > FREE_TIER_CEILINGS.d1_writes_per_day ? "RED" : "UNKNOWN",
      events_by_write_count: meter.events.filter((e) => e.changes > 0),
    };
  } finally {
    sqlite.close();
  }
}

export async function runD1GateReport(repoRoot) {
  const { sqlite, schema } = replayMigrationsAndInspect(repoRoot);
  try {
    const sourceScan = scanBackendSources(repoRoot);
    const sqlValidation = validateSqlAgainstSchema(repoRoot, sqlite, sourceScan);
    const bindAnalysis = evaluateBindLimits(sourceScan);
    const defaultRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..", "..", "..");
    const useCustomRoot = path.resolve(repoRoot) !== defaultRoot;
    const budget = await measureCountedSubmitWriteBudget(100, useCustomRoot ? repoRoot : null);
    return {
      schema,
      sql_validation: sqlValidation,
      bind_analysis: {
        static_over_limit: bindAnalysis.static_over_limit,
        fixed_over_limit: bindAnalysis.fixed_over_limit,
        spread_over_limit: bindAnalysis.spread_over_limit,
        placeholder_errors: bindAnalysis.placeholder_errors,
        unresolved_bind_sites: bindAnalysis.unresolved_bind_sites,
        spread_bind_sites: bindAnalysis.spread_bind_sites,
      },
      bind_overflow_families: bindAnalysis.bind_overflow_families,
      free_tier_ceilings: FREE_TIER_CEILINGS,
      write_budget: {
        scenarios: [budget],
        scale_readiness: budget.scale_readiness,
      },
    };
  } finally {
    sqlite.close();
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  const args = process.argv.slice(2);
  const mode = args[0] || "report";
  const repoRoot = path.resolve(args[1] || path.join(path.dirname(new URL(import.meta.url).pathname), "..", "..", ".."));
  if (mode === "report") {
    const report = await runD1GateReport(repoRoot);
    process.stdout.write(JSON.stringify(report));
  } else if (mode === "schema-only") {
    const { sqlite, schema } = replayMigrationsAndInspect(repoRoot);
    try {
      const sqlValidation = validateSqlAgainstSchema(repoRoot, sqlite);
      process.stdout.write(JSON.stringify({ schema, sql_validation: sqlValidation }));
    } finally {
      sqlite.close();
    }
  } else if (mode === "budget") {
    const q = Number(args[2] || 100);
    const budget = await measureCountedSubmitWriteBudget(q);
    process.stdout.write(JSON.stringify(budget));
  } else {
    process.stderr.write(`Unknown mode: ${mode}\n`);
    process.exit(2);
  }
}

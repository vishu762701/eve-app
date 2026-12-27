// EVE Phase 3 Part 3 (R24): Bounded Local SQLite D1 Workload Measurement Script
// NOT a production 100K-200K certification — measures local query plans & p50/p95/p99
// on disclosed hardware with synthetic populated data.

import os from "node:os";
import { performance } from "node:perf_hooks";
import { isolatedD1 } from "./support/sqliteD1.mjs";

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return Math.round(sorted[idx] * 1000) / 1000;
}

const { sqlite } = isolatedD1();
const now = Date.now();
sqlite.exec("BEGIN");
for (let i = 0; i < 500; i++) {
  sqlite.prepare(
    `INSERT OR IGNORE INTO official_exam_catalog_entries
     (id, normalized_name, display_name, aliases_json, board_key, board_name, state_code, category, portal_url, listing_url, official_year, source_category, last_verified_at, updated_at)
     VALUES (?, ?, ?, '[]', ?, ?, 'IN', 'PSC', 'https://upsc.gov.in/', 'https://upsc.gov.in/', 2026, 'directory_seed', ?, ?)`
  ).run(`cat_${i}`, `exam sample ${i}`, `Exam Sample ${i}`, i % 2 === 0 ? "upsc" : "ssc", i % 2 === 0 ? "UPSC" : "SSC", now, now);
}
for (let i = 0; i < 200; i++) {
  sqlite.prepare(
    `INSERT OR IGNORE INTO exams (id, exam_name, category, time_limit_minutes, question_count, negative_marking_text, negative_marking_value)
     VALUES (?, ?, 'General', 90, 100, '1/4', 0.25)`
  ).run(`ex_${i}`, `Bench Exam ${i}`);
}
sqlite.exec("COMMIT");

const sampleQueries = [
  ["catalog_search_name", "SELECT id, display_name FROM official_exam_catalog_entries WHERE normalized_name LIKE ? LIMIT 12", ["%exam sample 4%"]],
  ["catalog_search_board", "SELECT id, display_name FROM official_exam_catalog_entries WHERE board_key = ? LIMIT 20", ["upsc"]],
  ["exam_lookup_by_id", "SELECT id, exam_name, question_count, time_limit_minutes FROM exams WHERE id = ? LIMIT 1", ["ex_42"]],
  ["pyq_summary_scope", "SELECT id, origin_type FROM previous_paper_records WHERE exam_id = ? AND review_status = 'approved' LIMIT 20", ["ex_42"]],
];

console.log("=== EVE Local Workload Benchmark (NOT production capacity certification) ===");
console.log(`Host: ${os.platform()} ${os.arch()}, CPUs: ${os.cpus().length}, RAM: ${Math.round(os.totalmem() / (1024 * 1024))} MB, Node: ${process.version}`);
for (const [label, sql, params] of sampleQueries) {
  const plan = sqlite.prepare(`EXPLAIN QUERY PLAN ${sql}`).all(...params);
  const times = [];
  const stmt = sqlite.prepare(sql);
  for (let i = 0; i < 200; i++) {
    const t0 = performance.now();
    stmt.all(...params);
    times.push(performance.now() - t0);
  }
  times.sort((a, b) => a - b);
  console.log(`${label}: p50=${percentile(times, 50)}ms p95=${percentile(times, 95)}ms p99=${percentile(times, 99)}ms | plan=${JSON.stringify(plan.map((p) => p.detail))}`);
}

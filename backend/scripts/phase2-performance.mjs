#!/usr/bin/env node
// ============================================================================
// EVE Phase 2 Local-Only Deterministic Performance & Query-Plan Harness
// Zero external services. Zero production endpoints. Disposable SQLite only.
// Compares BEFORE (0001..0073) vs AFTER (0001..0074) query plans and latency
// across realistic synthetic exam/leaderboard/history datasets, and emits
// explicit mathematical load projections for 100k & 200k active students.
// ============================================================================

import { DatabaseSync } from 'node:sqlite';
import { readdirSync, readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const __dirname = dirname(fileURLToPath(import.meta.url));
const migrationsDir = join(__dirname, '..', 'migrations');
const allMigrations = readdirSync(migrationsDir).filter((n) => n.endsWith('.sql')).sort();

function buildDb(includePhase2) {
  const db = new DatabaseSync(':memory:');
  for (const name of allMigrations) {
    if (!includePhase2 && name.startsWith('0074_')) continue;
    db.exec(readFileSync(join(migrationsDir, name), 'utf8'));
  }
  return db;
}

function seedSyntheticData(db, { students = 500, exams = 5, attemptsPerExam = 500, rateLimitRows = 2000 } = {}) {
  const now = 1_766_000_000_000;
  const nowSec = Math.floor(now / 1000);
  db.exec('BEGIN');
  const insUser = db.prepare(
    "INSERT INTO users (id, email, display_name, dob, category, created_at, last_active, last_updated, disabled) VALUES (?, ?, ?, '', 'UR', ?, ?, ?, 0)"
  );
  for (let i = 1; i <= students; i++) {
    insUser.run(`u${i}`, `s${i}@example.invalid`, `Student ${i}`, now - 86_400_000, now - 60_000, now);
  }
  const insExam = db.prepare(
    "INSERT INTO exams (id, exam_name, category, question_count, time_limit_minutes) VALUES (?, ?, 'SSC', 100, 60)"
  );
  for (let e = 1; e <= exams; e++) {
    insExam.run(`e${e}`, `Synthetic Exam ${e}`);
  }
  const insAttempt = db.prepare(
    `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, counted)
     VALUES (?, ?, ?, ?, 'Synthetic Exam', 'UR', ?, 100, ?, ?, 0, ?, ?, 1)`
  );
  const insLb = db.prepare(
    `INSERT INTO leaderboard (id, user_id, exam_id, exam_name, category, display_name, score, total, timestamp, time_taken_seconds)
     VALUES (?, ?, ?, 'Synthetic Exam', 'UR', ?, ?, 100, ?, ?)`
  );
  const insOverall = db.prepare(
    `INSERT INTO overall_leaderboard (user_id, display_name, score, total_score, total, tests_taken, total_correct, accuracy, timestamp)
     VALUES (?, ?, ?, ?, 500, 5, ?, ?, ?)`
  );
  for (let e = 1; e <= exams; e++) {
    for (let i = 1; i <= attemptsPerExam; i++) {
      const uid = `u${((i - 1) % students) + 1}`;
      const score = ((i * 37 + e * 13) % 101);
      const timeSec = 900 + ((i * 17) % 2400);
      const ts = now - (i * 60_000);
      insAttempt.run(`att_${e}_${i}`, uid, `Student ${uid}`, `e${e}`, score, score, 100 - score, ts, timeSec);
      if (e === 1 || i <= students) {
        insLb.run(`e${e}_${uid}_${i}`, uid, `e${e}`, `Student ${uid}`, score, ts, timeSec);
      }
    }
  }
  for (let i = 1; i <= students; i++) {
    const score = (i * 29) % 101;
    const acc = (i * 41) % 101;
    insOverall.run(`u${i}`, `Student ${i}`, score, score * 5, score * 4, acc, now - i * 10_000);
  }
  const insSession = db.prepare(
    `INSERT INTO attempt_sessions (id, user_id, exam_key, started_at, time_limit_seconds, status, last_resumed_at)
     VALUES (?, ?, 'e1', ?, 3600, 'RUNNING', ?)`
  );
  for (let i = 1; i <= Math.min(students, 300); i++) {
    insSession.run(`u${i}_e1`, `u${i}`, now - 600_000, now - 60_000);
  }
  const insRl = db.prepare('INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 5, ?)');
  for (let i = 1; i <= rateLimitRows; i++) {
    insRl.run(`ip:10.0.${Math.floor(i / 256)}.${i % 256}`, nowSec - 120 + (i % 240));
  }
  const insGen = db.prepare(
    `INSERT INTO generated_tests (id, exam_id, exam_name, title, generated_at, status, question_count, questions_json)
     VALUES (?, 'e1', 'Synthetic Exam 1', ?, ?, 'live', 100, ?)`
  );
  const samplePayload = JSON.stringify(
    Array.from({ length: 100 }, (_, idx) => ({ id: `q${idx}`, q: 'Sample question text for size modeling '.repeat(3) }))
  );
  for (let t = 1; t <= 40; t++) {
    insGen.run(`gt_${t}`, `Test ${t}`, now - t * 3_600_000, samplePayload);
  }
  const insAns = db.prepare(
    `INSERT INTO attempt_answers (id, attempt_id, question_id, question_number, question_text, selected, selected_text, correct, correct_text, topic)
     VALUES (?, ?, ?, ?, 'Sample Q', 'A', 'Opt A', 'A', 'Opt A', 'Quant')`
  );
  for (let q = 1; q <= 100; q++) {
    insAns.run(`ans_1_${q}`, 'att_1_1', `q${q}`, q);
  }
  db.exec('COMMIT');
  return { now, nowSec };
}

function stats(samples) {
  const sorted = [...samples].sort((a, b) => a - b);
  const pick = (p) => Number(sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))].toFixed(3));
  return { p50Ms: pick(0.5), p95Ms: pick(0.95), p99Ms: pick(0.99) };
}

function benchQueries(db, nowSec, iterations = 60) {
  const queries = [
    {
      name: 'active_sessions',
      sql: "SELECT exam_key, started_at, status FROM attempt_sessions WHERE user_id = 'u1' AND status IN ('RUNNING','ACTIVE','PAUSED')",
    },
    {
      name: 'user_attempts_page',
      sql: "SELECT id, exam_id, score, timestamp FROM attempts WHERE user_id = 'u1' ORDER BY timestamp DESC, id DESC LIMIT 25",
    },
    {
      name: 'attempt_answers_ordered',
      sql: "SELECT id, question_number, selected, correct FROM attempt_answers WHERE attempt_id = 'att_1_1' ORDER BY question_number ASC",
    },
    {
      name: 'exam_leaderboard_top50',
      sql: "SELECT user_id, score, time_taken_seconds, timestamp FROM leaderboard WHERE exam_id = 'e1' ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT 50",
    },
    {
      name: 'overall_leaderboard_top50',
      sql: 'SELECT user_id, score, accuracy, timestamp FROM overall_leaderboard ORDER BY score DESC, accuracy DESC, timestamp ASC LIMIT 50',
    },
    {
      name: 'exam_next_rank_keyset',
      sql: "SELECT score FROM leaderboard WHERE exam_id = 'e1' AND (score > 50 OR (score = 50 AND time_taken_seconds < 1500) OR (score = 50 AND time_taken_seconds = 1500 AND timestamp < 1765990000000)) ORDER BY score ASC, time_taken_seconds DESC, timestamp DESC LIMIT 1",
    },
    {
      name: 'exam_next_rank_offset_legacy',
      sql: "SELECT score FROM leaderboard WHERE exam_id = 'e1' ORDER BY score DESC, time_taken_seconds ASC, timestamp ASC LIMIT 1 OFFSET 250",
    },
    {
      name: 'peer_percentile_covering',
      sql: "SELECT (SELECT COUNT(*) FROM attempts WHERE exam_id = 'e1' AND counted = 1) AS peer_count, (SELECT COUNT(*) FROM attempts WHERE exam_id = 'e1' AND counted = 1 AND score < 50) AS below, (SELECT COUNT(*) FROM attempts WHERE exam_id = 'e1' AND counted = 1 AND score = 50) AS eq",
    },
    {
      name: 'peer_percentile_legacy',
      sql: "SELECT COUNT(*) AS peer_count, SUM(CASE WHEN score < 50 THEN 1 ELSE 0 END) AS below, SUM(CASE WHEN score = 50 THEN 1 ELSE 0 END) AS eq FROM attempts WHERE exam_id = 'e1' AND counted = 1",
    },
    {
      name: 'weekly_exam_attempts',
      sql: "SELECT user_id, score, timestamp FROM attempts WHERE exam_id = 'e1' AND counted = 1 AND timestamp >= 1765900000000",
    },
    {
      name: 'rate_limit_cleanup_plan',
      sql: `DELETE FROM rate_limits WHERE key IN (SELECT key FROM rate_limits WHERE reset_at <= ${nowSec} LIMIT 500)`,
    },
    {
      name: 'gen_tests_metadata_only',
      sql: "SELECT id, exam_id, title, generated_at, status, question_count FROM generated_tests WHERE status IN ('live','published') ORDER BY generated_at ASC",
    },
    {
      name: 'gen_tests_select_star_legacy',
      sql: "SELECT * FROM generated_tests WHERE status IN ('live','published') ORDER BY generated_at ASC",
    },
  ];

  const out = {};
  for (const q of queries) {
    const plan = db.prepare('EXPLAIN QUERY PLAN ' + q.sql).all().map((r) => r.detail).join(' | ');
    let payloadBytes = 0;
    const samples = [];
    if (!q.sql.startsWith('DELETE')) {
      const stmt = db.prepare(q.sql);
      // Warmup
      const warm = stmt.all();
      payloadBytes = Buffer.byteLength(JSON.stringify(warm), 'utf8');
      for (let i = 0; i < iterations; i++) {
        const t0 = performance.now();
        stmt.all();
        samples.push(performance.now() - t0);
      }
    }
    out[q.name] = {
      plan,
      payloadBytes,
      latency: samples.length ? stats(samples) : null,
    };
  }
  return out;
}

export function runPhase2Benchmark() {
  const beforeDb = buildDb(false);
  const afterDb = buildDb(true);
  try {
    const seed = seedSyntheticData(beforeDb);
    seedSyntheticData(afterDb);
    const before = benchQueries(beforeDb, seed.nowSec);
    const after = benchQueries(afterDb, seed.nowSec);

    const projections = [];
    for (const activeStudents of [100_000, 200_000]) {
      for (const windowSec of [60, 300, 600]) {
        const baseRps = Math.round((activeStudents / windowSec) * 10) / 10;
        projections.push({
          activeStudents,
          windowSec,
          oneOpPerStudentRps: baseRps,
          // Submit burst includes IP limit (1) + batched user limit (1) + atomic attempt/answer batch (~1) + optional percentile read
          estimatedD1WriteStatementsPerSec: Math.round(baseRps * 3),
          estimatedWithSyncAndRankRps: Math.round(baseRps * 2.5),
          note: 'Mathematical workload projection only; NOT measured production capacity (single-DB D1 write serialization applies).',
        });
      }
    }

    return {
      fixture: {
        students: 500,
        exams: 5,
        attemptsPerExam: 500,
        rateLimitRows: 2000,
        generatedTests: 40,
        note: 'Bounded local in-memory SQLite benchmark (Node v22). Production Cloudflare D1 network latency and single-primary write throughput are NOT measured here.',
      },
      before,
      after,
      projections,
    };
  } finally {
    beforeDb.close();
    afterDb.close();
  }
}

if (process.argv[1] && process.argv[1].endsWith('phase2-performance.mjs')) {
  const report = runPhase2Benchmark();
  console.log(JSON.stringify(report, null, 2));
}

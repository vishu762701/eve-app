# EVE Phase 2 Capacity, Performance & Rollout Report

**Baseline SHA:** `b279dbcf8feb1e663669db94fe12201ec4ff5c0b`
**Scope:** R0–R13 (Phase 2 Deployment Recovery, Scale Engineering & Native Android Performance)
**Status:** Local SQLite benchmarks verified; **production capacity UNKNOWN** until authorized staging/load verification under MODE 4.

## 1. Local Benchmark Summary (Disposable In-Memory SQLite, Node v22)

Fixture: 500 students, 5 exams, 500 attempts/exam, 2,000 `rate_limits` rows, 40 `generated_tests` (100 Q each), 100 `attempt_answers`, 60 iterations/query via `backend/scripts/phase2-performance.mjs`.

| Query / Operation | BEFORE Plan (`0001`–`0073`) | AFTER Plan (`0001`–`0074`) | Measured Local p50 / Payload |
| :--- | :--- | :--- | :--- |
| `active_sessions` | `SCAN attempt_sessions` | `SEARCH ... idx_attempt_sessions_user_status` | 0.021 ms -> **0.006 ms** (3.5x faster) |
| `user_attempts_page` | `idx_attempts_user_time` + `TEMP B-TREE` | `idx_attempts_user_time_id` (no sort) | 0.019 ms -> **0.013 ms**, p95 0.104 -> **0.031 ms** |
| `attempt_answers_ordered` | `idx_attempt_answers_attempt` + `TEMP B-TREE` | `idx_attempt_answers_attempt_qnum` (no sort) | 0.173 ms -> **0.120 ms**, p95 0.581 -> **0.416 ms** |
| `exam_leaderboard_top50` | `idx_leaderboard_exam_score` + `TEMP B-TREE` | `idx_leaderboard_exam_rank` (no sort) | 0.088 ms -> **0.085 ms**, p95 0.233 -> **0.192 ms** |
| `overall_leaderboard_top50` | `SCAN overall_leaderboard` + `TEMP B-TREE` | `COVERING INDEX idx_overall_lb_rank` (no sort) | Eliminates full sort in memory |
| `rate_limit_cleanup_plan` | `SCAN rate_limits` | `SEARCH ... idx_rate_limits_reset_at` (`LIMIT 500`) | Bounded delete, zero full scan |
| `weekly_exam_attempts` | `idx_attempts_exam` | `idx_attempts_exam_counted_ts` | 0.709 ms -> **0.679 ms**, p95 1.502 -> **1.097 ms** |
| `peer_percentile` | `idx_attempts_exam` (table lookups) | `COVERING INDEX idx_attempts_exam_counted_score` | Zero table lookups per peer row |
| `gen_tests` student list | `SELECT *` (603,463 bytes) | Explicit metadata columns (4,543 bytes) | **132.8x smaller**, p50 0.856 -> **0.080 ms** (10.7x) |

> **Important:** These numbers are **local in-memory SQLite measurements**, NOT Cloudflare D1 production latencies. Real D1 network latency, cold-start behavior, and single-primary write serialization remain unmeasured until authorized staging tests.

## 2. Mathematical Workload Projections (100k & 200k Active Students)

Assuming **1 primary operation/student** spread over the burst window (real total traffic is higher once auth/sync/ranking/retries are included):

| Active Students | Window (s) | Base Ops/sec (1 op/student) | Est. D1 Write Stmts/sec (submit burst) | Est. Total RPS incl. sync/rank |
| ---: | ---: | ---: | ---: | ---: |
| 100,000 | 60 | 1,666.7 | ~5,000 | ~4,167 |
| 100,000 | 300 | 333.3 | ~1,000 | ~833 |
| 100,000 | 600 | 166.7 | ~500 | ~417 |
| 200,000 | 60 | 3,333.3 | ~10,000 | ~8,333 |
| 200,000 | 300 | 666.7 | ~2,000 | ~1,667 |
| 200,000 | 600 | 333.3 | ~1,000 | ~833 |

## 3. Single-Database Architecture Assessment (No Silent Provisioning)

- **Limiting mechanism:** Cloudflare D1 routes writes through a **single primary SQLite coordinator** per database. Even with Phase 2 batching (`userRateLimit` 2->1 batch, `sync.ts` 20->2 batches, throttled `last_active` and leaderboard snapshot writes, bounded cleanup), a **60-second synchronized submit burst of 100k–200k students** (~5,000–10,000 D1 write statements/sec) will saturate a single D1 primary.
- **What Phase 2 solves now (zero new paid bindings):**
  - Eliminates `SCAN` + `TEMP B-TREE` sorts on hot paths via append-only migration `0074`.
  - Cuts `generated_tests` student catalog payload by **132.8x**.
  - Batches `userRateLimit` checks and `sync.ts` version reads into single D1 round trips.
  - Throttles read-path leaderboard snapshot/public-ID writes, `last_active` updates, and 429/5xx `operation_events` floods.
  - Replaces `ORDER BY RANDOM()` full-row sort on exam start with ID-only CSPRNG Fisher-Yates sampling.
  - Replaces deep `OFFSET` rank-ahead queries with indexed keyset lookups.
  - Adds bounded cursor pagination + `summaryOnly=1` + single-attempt `/api/attempts/detail/:attemptId`.
  - Scopes leaderboard cache purges to the submitted `examId` + `overall` instead of global invalidation.
  - Moves Android `getCachedAttemptHistory()` off the main Looper, caches offline test keys, deduplicates concurrent `flushPendingSubmits`, bounds diagram decoding (`1280px`, `RGB_565`, 4 MB `LruCache`, bounded executor queue), and debounces non-sync draft saves while keeping `onPause`/`onFragmentDestroy`/`commitSync` durable.
- **Recommended phased scale roadmap (requires explicit owner approval & cost review before provisioning):**
  1. **Enable D1 Read Replication** (already compatible with `getReadDb()` in `backend/src/util/d1Session.ts`) to offload read-only catalog/sync/leaderboard traffic from the primary.
  2. **Immutable shared paper storage (R2 or Workers KV)** for published `generated_tests` papers so 100k exam starts do not repeatedly read large `questions_json` blobs from D1.
  3. **Durable asynchronous derived processing (Cloudflare Queues)** for percentile/cutoff/analytics/leaderboard fan-out *after* the authoritative attempt row is durably committed in D1.
  4. **Offload high-frequency rate limiting** from D1 `rate_limits` to Cloudflare Rate Limiting rules or sharded Durable Objects (preserving Indian CGNAT fairness).
  5. **Partitioned/sharded D1 databases** if sustained write throughput exceeds single-primary limits during peak SSC/UPSC exam windows.

## 4. Storage Growth Estimate (Order-of-Magnitude)

- One 100-question bilingual attempt + answers payload: ~35–70 KB compressed/text in `attempt_answers`.
- At 10M students × 10 attempts = 100M attempts -> **~3.5–7 TB** (far beyond a single 10 GB D1 database limit). Archival of aged `attempt_answers` to R2 cold storage or database sharding by cohort/year is required well before 10M active students.

## 5. Mandatory Correctness Invariants

All verified in local automated suites (`attempt_reliability_r1_r2.test.ts`, `phase1_security_integrity.test.ts`, `phase2_performance.test.ts`, `phase2_deployment.test.mjs`):
- Zero lost accepted submissions
- Zero duplicate scoring or allowance consumption
- Zero cross-owner result/detail exposure
- Zero unauthorized answer-key exposure in student/public payloads
- Zero silent draft overwrite (synchronous flush on pause/destroy/finalization)
- Zero insecure `STUDENT_JWT_SECRET` fallback

## 6. Owner-Side Configuration & MODE 4 Rollout / Rollback Sequence

**Missing owner-side configuration (never paste secrets in chat):**
- GitHub `production` environment **Secrets**: `STUDENT_JWT_SECRET` (dedicated >=32 random chars, distinct from all other secrets), plus confirm `CLOUDFLARE_API_TOKEN`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_WEBHOOK_SECRET`, `TELEGRAM_OWNER_ID`, `OWNER_EMAILS`.
- GitHub `production` environment (or repo) **Variables** (public, NOT secrets): `TELEGRAM_AUTH_BOT_USERNAME` and `TELEGRAM_AUTH_WEBAPP_URL` (`https://...`).

**MODE 4 Rollout (requires separate explicit owner authorization):**
1. Populate required GitHub `production` Secrets and public Variables.
2. Run `Deploy Eve Worker & Apply D1 Migrations` with `operation = 'Read-only preflight'` on `main` and confirm pending migration `0074_phase2_performance_indexes.sql` + Time Travel recovery bookmark.
3. Run with `operation = 'Deploy production'` against a GREEN exact-SHA `Build Eve APK` commit.
   - Config validation executes *before* D1 migrations.
   - Migration `0074` is append-only (additive indexes only).
   - Wrangler `4.83.0` deploys code + public vars + `secret_text` bindings atomically in one Worker version via `--secrets-file`.
   - Smoke test verifies `/api/health`, `/api/app-config` public Telegram auth config, missing/forged JWT `401` (failing explicitly on `503 SESSION_SIGNING_UNAVAILABLE`), anonymous diag `401`, and read-only D1 check.

**Rollback Plan:**
- **Worker rollback:** `wrangler rollback` (or `wrangler versions deploy <previous-version-id>@100`) to restore prior Worker code without touching D1.
- **Note on already-deployed version `ea581d29-1070-4025-b490-3756986cf110`:** Migration `0073` is already applied and additive; do NOT drop `0073` tables. Production auth remains broken/503 until `STUDENT_JWT_SECRET` and public Telegram auth vars are deployed under MODE 4.
- **D1 migration rollback:** `0074` adds non-destructive indexes only; if ever needed, restore from the pre-migration Time Travel bookmark only after evaluating writes since that timestamp.

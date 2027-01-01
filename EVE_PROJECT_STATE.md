# EVE Project State

Verified snapshot anchored to base SHA `9f08c2a936dac3b0275cafdc8beb029156a172ff` (`main`, `vishu762701/eve-app`, ID `1466608878`).
Always verify live `HEAD`, `origin/main`, and workflow runs via Git/GitHub CLI rather than assuming documentation is current.
Full historical notes live in Git history (`git show 9f08c2a936dac3b0275cafdc8beb029156a172ff:EVE_PROJECT_STATE.md`).

## Authoritative Identity & Stack
- **Repository:** `https://github.com/vishu762701/eve-app.git` (`main`, ID `1466608878`).
- **Upstream reference:** `DrKLO/Telegram@21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- **Android (`android/`):** `com.eve.app`, `assembleAfatDebug`, ARM ABIs (`armeabi-v7a`, `arm64-v8a`), Java 8, AGP `8.13.2`, Gradle `8.13`, SDK `36`/`23`, NDK `27.2.12479018`, `EveStorage` (never `MessagesStorage.java` / `cache4.db`).
- **Backend (`backend/`):** Cloudflare Worker (`eve-backend`), D1 (`eve-database`), TypeScript, Hono, `npm ci` reproducible dependencies.
- **Migrations (repository):** `0001_initial_schema.sql` through `0081_question_import_receipts.sql` (81 files, 110 non-internal tables, 199 explicitly named non-internal indexes, 2 triggers, `PRAGMA integrity_check=ok`, `0` FK violations).
- **Worker crons (`backend/wrangler.toml` & `backend/src/index.ts`):**
  - Triggers: `30 3 * * *` and `*/5 * * * *`.
  - Every scheduled run executes: `promoteDueScheduledRoomMessages`, `pruneExpiredRateLimits`, `pruneExpiredTelegramProofReplays`, `pruneExpiredWebhookUpdates`, `pruneExpiredPresenceSessions`, and `drainNotificationOutbox`.
  - Daily cron (`30 3 * * *`, or unset `event.cron`) additionally executes `runPremiumExpiryReminders`. (Freshness monitor is NOT wired in `scheduled()` in `backend/src/index.ts`.)
- **Live Worker URL:** `https://eve-backend.anyqueairdrop.workers.dev`.

## Baseline CI Evidence (`9f08c2a936dac3b0275cafdc8beb029156a172ff`)
- **Build Eve APK:** Run `52928202701` (`push`) — `SUCCESS`.
  - `Telegram Port Integrity`: `success` (governance: 58 unit tests).
  - `backend`: `success` (772 passed, 0 failed, 0 skipped).
  - `Build New Android App (android/)`: `success` (483 `PASSED` records).
  - Artifact `Eve-debug-apk`: ID `18315490579`, `58,410,504` bytes, non-expired.
- **Deploy Eve Worker:** Run `52932256785` (`workflow_dispatch`) — `success` on the same SHA.
- **Production D1 migration status:** `UNKNOWN` (not queried remotely during Phase 1).

## Phase 1 Governance & Four Permanent CI Ratchets
Authoritative rulebook: [AGENTS.md](AGENTS.md) (`EVE-01`–`EVE-09`). Security model: [THREAT-MODEL.md](THREAT-MODEL.md).
New Phase 1 baseline: `.github/phase1_baseline.json` (`.github/rules_baseline.json` untouched).

- **Gate 1 — Telegram-Native & Thread Ownership** (`EveJavaGate.java` + `verify_rules.py`):
  - Zero `.kt`/`.kts` app sources across both Android modules/variants (`android/buildSrc` allowed).
  - `125` EVE Java production files scanned (`122` in `ui/eve/` + `3` in `messenger/Eve*.java`).
  - `382` existing cross-class UI-thread findings frozen individually (`197` prior + `44` typed `java.io.File`/method-ref findings + `141` newly surfaced UI-callback-lambda helper calls); `0` duplicate primitive findings.
- **Gate 2 — God-File & Method Size Ratchet** (`EveJavaGate.java` + `backend/test/support/phase1SourceGates.mjs`):
  - Ceilings: `80,000` UTF-8 bytes, `1,800` physical lines, `150` physical lines per callable.
  - Inventory: `125` EVE Java + `106` backend TypeScript (includes `backend/src/miniapp/*`).
  - Frozen debt: `32` oversized files (`18` Java, `14` TS) and `191` oversized callables (`56` Java, `135` TS) with line-free stable identities (`start_line`/`end_line` retained for diagnostics only).
- **Gate 3 — Lightweight Break-It-First** (`verify_phase1.py` / `phase1/gates.py`):
  - Single implementation enforcing `Base-SHA` match, `Affected-Suites` coverage against the complete diff (including untracked files, renames, deletions, and build inputs named `.txt` such as `android/TMessagesProj/jni/CMakeLists.txt`), existing `Sources:` references per affected suite, five specific Break-It-First observations, 10–15 distinct exact `PASS` test IDs total with both `unit` and `integration` per affected suite, mandatory fresh verbose log cross-checking for every affected suite in local `--allow-dirty-head-base` mode (and per-suite `--check-suite-log` in CI), and zero newly introduced skips/focus/`continue-on-error`.
  - Limitation: Tooling validates structural evidence, base SHA, source existence, suite coverage, exact log PASS counts, and best-effort log mtime freshness only; it cannot prove test relevance, human reasoning, or pre-change failure/recovery chronology.
- **Gate 4 — Migrated SQL, D1 Bind & ₹0 Write Budget** (`backend/test/support/phase1D1Gate.mjs`):
  - `1,604` `.prepare(...)` sites (`1,382` static with lexically scoped constant-folding, `222` dynamic; reconciled from `1,384`/`220` after fixing global scope leakage on `backend/src/routes/emoji.ts:260,1072`).
  - `6` static SQL failures frozen across `3` keys: `2x` `leaderboard.ts:630,642` (`real_schema_error: u.uid`), `2x` `monitoring.ts:121,122` (`wrangler_bookkeeping: d1_migrations`), `2x` `adminSyllabusCopilot.ts:2426,2486` (`historical_compat_branch`).
  - `7` D1 bind-overflow families (`16` sites) resolved live from AST bounds without historical fallback: the original `5` families / `14` sites (`selected_exam_theme_updates` `201`, `room_history_enrichment` `101`/`102`, `room_events_hydration` `101`, `room_viewed_message_update_and_readback` `101`, `broadcast_delete_and_announcement_cleanup` `101`/`102`) plus `2` reconciled pre-existing `101`-bind sites verified against unchanged base `9f08c2a9` (`broadcast_reactions_read` at `backend/src/routes/broadcasts.ts:65` — `1+100=101`, silent `catch {}` at line 78; `generated_tests_approve_all_clean` at `backend/src/routes/generatedTests.ts:474` — `0+101=101`, deferred Phase 3 placeholder/bind mismatch when `requestedIds.length > 100`). SQLite parameter counting follows exact `sqlite3` slot semantics (`SELECT ?100, ?` = `101`).
  - `38` pre-existing genuinely unresolved historical spread sites (`unresolved_spread_sites` in `.github/phase1_baseline.json`, reconciled from `39` after fixing an `aliasGroupIds` leak on `map`/`filter`/`slice`/`Array.from`/`new Set` that legitimately proved `backend/src/routes/generatedTests.ts` `route:POST /bulk-status` `<= 100` via `rawIds.length > 100`) are frozen individually by line-free, logic- and dependency-sensitive keys (`file`, scope, fixed/spread counts, `expr_hash`, bind-args hash, canonical token-normalized intra-file `logic_hash` covering the outermost enclosing callable + enclosing object-literal statement where applicable + reachable same-file declarations + direct/aliased/callback/nested/transitive same-file callers, cross-file `deps_hash` covering transitively imported `backend/src/` helper declarations including alias/star re-exports + direct and transitive cross-file callers across barrel/star/aliased/default exports and namespace dot/bracket/destructure accesses, and bound-evidence reason). Proven lower bounds `fixed + min_dynamic > 100` fail closed even when another term is unknown (`lower_bound_overflow: true`), while shrinking/unknown mutators (`pop`/`shift`/`delete`/`clear`/`length--`/`length -=`/`b["pop"]()`/callbacks/IIFEs/loops/external calls/property extraction/destructuring) conservatively reset `minBound`. Any previously proven bound becoming unknown, any new unbounded spread, any SQL/bind-producing logic or dependency change on a frozen unresolved site, missing `logic_hash`/`deps_hash`, or any `fixed_binds`/`max_dynamic_items` composition increase fails closed. Whitespace, comments, and line shifts preserve identity. Limitations: conservative enclosing-callable and transitive-caller hashing can fail closed on unrelated edits inside the same outer callable or inside callers of exported unresolved sites (notably `prepareAdminAuditLog`); dynamic reflection/`eval`/non-relative imports/computed bracket access/runtime DB schema conditions remain outside static token analysis.
  - Offline backend test suite protected by `backend/test/support/offlineNetworkGuard.mjs` (loaded before `tsx`).
- **₹0 Scale Readiness (separate from maintenance CI):** **`RED`** — real `POST /api/attempts/submit` `Q=100` new-user counted-submit scenario writes **`209` base rows** (`2Q + 9`, including `rate_limits` middleware), projecting **`209,000` writes / 1,000 submits** (`> 100,000/day` Free tier ceiling). Secondary index write counts are `UNKNOWN_PROVIDER_METRIC`.

## Unresolved & Unverified Boundaries
- Existing product debt (god-files, 382 cross-class UI-thread chains including 44 typed `File`/method-ref findings and 141 UI-callback-lambda helper calls, `leaderboard.ts` `u.uid`, 7 bind-overflow families / 16 sites including `broadcasts.ts:65` and `generatedTests.ts:474` with its deferred Phase 3 placeholder mismatch above 100 IDs, 38 retained frozen historical unresolved spread sites, counted-submit write amplification) is **frozen only** — NOT repaired in Phase 1.
- Physical-device Android behavior (Keystore hardware backing, API 23 runtime, UI parity on device) remains `UNKNOWN`.
- Production D1 migration state, live PQ TLS negotiation rates, and Cloudflare provider index-write billing remain `UNKNOWN`.
- Local Termux arm64 environment lacks Android SDK/NDK/CMake, native submodules, Telegram API credentials, and a pinned `DrKLO/Telegram` checkout; Android Gradle tasks and `verify_telegram_port.py` require exact-SHA GitHub Actions CI.

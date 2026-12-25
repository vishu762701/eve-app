# EVE Project State

## Governance Consolidation Notes
- Consolidated the single canonical engineering rulebook in [AGENTS.md](AGENTS.md) (`EVE-01`–`EVE-09`), aligned minimal adapters (`CLAUDE.md` using `@AGENTS.md`, `GEMINI.md`, and `backend/AGENTS.md`), and removed active references to the deleted `BUILD_FAILURE_RULES.md` from `THIRD_PARTY_NOTICES.md` and `android/README.md`.
- Always verify current `HEAD`, `origin/main`, and workflow status dynamically with Git rather than assuming documentation notes reflect the latest commit.

## Historical `RESET-01` Snapshot
- Historical base-SHA: `ef7e207fbbf0d633a8a8cee3cce9090868064d58` (`main`, last Build CI green before `RESET-01`).
- Recent `main` work at that snapshot included Packs 18–22 (permanent `official_documents` D1 vault, in-app WebView PDF capture, blind `officialDocGate`, board adapters/versioning/freshness monitor, post-audit hardening, ARM-only APK) plus `PagerTabs` scroll-under-glass and Robolectric test fixes at `ef7e207f`.
- Rules & CI reset (`RESET-01`): replaced `AGENTS.md` with the minimal rulebook, pointed `GEMINI.md`, `CLAUDE.md`, and `backend/AGENTS.md` to it, replaced governance checks with `.github/scripts/verify_rules.py` (`ui_bans` + `secrets` at that time), kept `verify_telegram_port.py`, and cleaned docs (`docs/BACKLOG.md` renamed from `docs/OBSERVATIONS.md`).
- Full git history preserves earlier archived notes and pack details.

## Historical `RESET-01` Next Steps (Context)
- Verify CI stays green after `RESET-01`.
- Confirm ARM-only APK size and smoke-test Packs 18–22 and `PagerTabs` on a physical phone.
- Optionally update stale `BUILD_FAILURE_RULES.md` references in `THIRD_PARTY_NOTICES.md` and `android/README.md` (originally excluded from `RESET-01` scope; now addressed in the local governance update above).

## Identity & Toolchain
- Repo: `https://github.com/vishu762701/eve-app` (`main`).
- Upstream pin: `DrKLO/Telegram @ 21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `assembleAfatDebug`, ARM ABIs (`armeabi-v7a`, `arm64-v8a`), Java 8, AGP `8.13.2`, Gradle `8.13`, SDK `36`/`23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`), D1 (`eve-database`, migrations `0001`–`0072`), `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Worker crons (`backend/wrangler.toml`): `30 3 * * *` (daily expiry + freshness monitor) and `*/5 * * * *` (room scheduler + expired `rate_limits` cleanup).
- Live Worker: `https://eve-backend.anyqueairdrop.workers.dev`.

## CI & Verification
- `.github/workflows/build.yml` runs verifier unit tests (`test_*.py`), `verify_telegram_port.py`, `verify_rules.py` (`ui_bans`, `secrets`, `telegram_ui_parity`), backend `npm run build && npm test`, Android JVM unit tests (`:TMessagesProj:testDebugUnitTest`), and `:TMessagesProj_App:assembleAfatDebug`.
- `.github/workflows/deploy-worker.yml` deploys the Worker and applies remote D1 migrations only on explicit manual dispatch.
- Unresolved out-of-scope observations live in [docs/BACKLOG.md](docs/BACKLOG.md).

## Worker Secrets (`deploy-worker.yml`)
- Core: `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY`, `GEMINI_API_KEY` (`_1`–`_4`).
- Billing/auth: `PREMIUM_WEBHOOK_SECRET`, optional Play/Firebase/JWT/OAuth secrets.

## Engineering Team V2 Setup (2026-12-25, Local MODE 2)
- **Verified base state:** `vishu762701/eve-app` (`1466608878`), branch `main`, local `HEAD` = remote `origin/main` = `7ae0471ebe5af200e8847b7c1bc92a0eb03d9074`. Latest push CI: Build `#535` (`https://github.com/vishu762701/eve-app/actions/runs/51766455716`, `success`). Latest manual deploy: Worker `#124` (`https://github.com/vishu762701/eve-app/actions/runs/51768282683`, `success`). Authenticated diagnostic write/storage tests and physical-device testing remain unverified.
- **Chosen capability path:** **Path B — Repository skill only** (`.agents/skills/eve-team/SKILL.md`), status **`FILES PREPARED / RUNTIME UNVERIFIED`** + **`SELF-REVIEW ONLY`**. Do **not** declare Team V2 operational before runtime evidence in a fresh attached remote session.
- **Capability audit & why Path A was rejected:** On Antigravity Remote Agents (`devbox` cloud VM), live tool schema maps file reading to `view_file` (not `read_file`); official `subagents` docs warn unmapped tool names may hang. `define_subagent` exposes only boolean flags (`enable_write_tools`, `enable_mcp_tools`, `enable_subagent_tools`) without `tools:` allowlist, `excludeDefaultComponents`, or `commandExecutionPolicy: "off"`, which alone does **not** prove shell/tool/path denial. `invoke_subagent` does not expose per-call tool restrictions. Official `remote-agents` docs document `.agents/skills` loading after publication into a fresh attached conversation, not `.agents/agents/*.md` auto-discovery. No `.agents/agents/*.md` profiles created; no `swarm`/`teamwork`/`boost`/worktrees used; no insufficiently restricted transient agent invoked.
- **Roles (7 total, 1 writer):** Dot (external EM; **independent reviewer for high-risk changes**), primary Antigravity session (sole writer), plus 5 **sequential same-context self-review lenses** (`eve-architect`, `eve-critic`, `eve-security`, `eve-qa`, `eve-research`). Isolation is **instruction-only**, not technically enforced.
- **Corrected R1 acceptance observations (records only, NO fixes applied):**
  - *Question-count mismatch:* `questionValidation.ts:491-508` (`clampQuestions`) clamps blueprint imports to `1..250` (fallback `100`); `exams.ts:1028,1485` allows `1..500`; legacy 7-arg editor validator (`docs/BACKLOG.md:9`) caps at `<= 200`; `attempts.ts:963` caps `rawAnswers.length <= 300`. An actually loaded 500-question paper serializes all 500 `allQuestions` entries in `EveTestPlayerFragment.java:2196-2212` even if only 200 answers are selected, triggering HTTP `400`.
  - *Pending-before-result persistence ordering (real R1 risk):* `EveExamRepository.java:1132-1158` (direct submit) and `3700-3710` (offline flush) call `storage().clearPendingSubmit(...)` **before** `parseAttemptResult(...)` and `storage().upsertAttempt(...)`. Clearing UI draft before screen navigation (`EveTestPlayerFragment.java:2253`) is not by itself proof of lost data.
  - *Conditional wrong-account HTTP `409`:* Without caller-supplied `expectedUid`, User B replaying User A's `clientAttemptId` hits `WHERE user_id = uidB` (no cross-account leak). HTTP `409` (`attempts.ts:1395`) occurs **only** when User B has no eligible own session **and** `isPractice` is `false` (and not admin); an active same-exam session or caller-supplied practice flags (`attempts.ts:1050`) take different paths.
- **Researcher Fixture E (Dot-verified official sources, 2026-12-25):** Bluebook recovery principle (`https://bluebook.collegeboard.org/help-center/what-if-students-answers-arent-submitted`: device-saved answers, distinct pending state, reopen/restart + `Submit Answers`) adapted as UX recovery principle only. Official Indian exam rules govern behavior (`https://ssc.gov.in/api/attachment/uploads/masterData/NoticeBoards/Notice_of_adv_cgl_2026.pdf#page=25`, §13.8 Tier I: 4×25 Q, 200 marks, 60 min with separate 15-min subject timers / 20-min accommodated, −0.50 wrong; verify latest instructions/corrigenda before implementation). Proposed experiment (not executed, no compliance claimed): distinct `pending` recovery state until local result row is durably persisted.
- **Limitations & next action:** Local uncommitted skill is not auto-discovered by `list_skills`. Stop in MODE 2 (no stage/commit/push). Dot reviews corrected evidence; recommend MODE 3 publish only if ready, then verify exact-SHA CI and fresh attached remote skill discovery separately.

# EVE Project State

## Current Work Position
**PACK 5B COMPLETE: EXAM DETAIL DE-BLOAT, RESOLVED DIFFICULTY ENGINE, AUTO-INHERITED EXAM DP, SCOPED EXAM INSIGHTS & CLEAN 3-TAB REVIEW QUEUE.**
`0059_pack5b_difficulty_dp_validation_runs.sql` adds test difficulty/run/validation metadata + `generation_run_tokens`; canonical `Extreme`/`Random`/`Performance-Guided` engine (`generationRunId` locking + `< 5` attempt sample guard); `Test -> Leaf -> Parent -> Default` DP inheritance; parent/leaf scoped analytics via `exams.parent_exam_id` with raw attempt averaging; 3 extracted `EveAdminExamDetail*TabHelper` classes + `Setup Checklist`; Prompt Studio `Custom Prompt Notes`; and 3-tab Review Queue (`Pending | Approved | Rejected`) with overflow `Generation History` + server-verified `Approve All Clean`.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Pinned Telegram upstream: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`), AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Firebase Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev.

## B. Recent Phases
- **Pack 5B: Exam Detail De-Bloat, Resolved Difficulty Engine, Auto-Inherited Exam DP, Scoped Insights & Clean Review Queue** (current `main` batch):
  - Backend (`0059`, `difficultyEngine.ts`, `avatarInheritance.ts`, `analyticsScope.ts`, `eveMcpService.ts`, `mcpHandler.ts`, `generatedTests.ts`, `exams.ts`, `sync.ts`, `adminDashboard.ts`, `adminAnalytics.ts`, `adminExamsOverhaul.ts`, `questionBank.ts`, `telegramMiniApp.ts`, `script.ts`):
    - Additive `0059_pack5b_difficulty_dp_validation_runs.sql` adding `difficulty`, `difficulty_mode`, `generation_run_id`, `prompt_fingerprint`, `validation_status`, `validation_report_json` + `generation_run_tokens`; canonical labels (`extra_hard -> Extreme`, `random -> Random`, `adaptive -> Performance-Guided`).
    - `eve_get_exam_generation_context` issues deterministic `generationRunId` (`random` locked per run, `adaptive` `< 5` sample `"medium"` fallback) + returns `sections`, `markingRules`, `uncoveredTopics`, `weakTopics`, `hardestQuestions`, `difficultyPerformance`; `eve_upload_generated_test` rejects `"random"`/`"adaptive"`, validates section counts, persists validation reports.
    - Admin & student `GET /api/generated-tests`, `/:id`, `/api/exams/:id/tests`, `/api/sync`, `DELETE /:id/avatar` resolve `Test -> Leaf -> Parent -> Default` (`hasCustomAvatar`, `avatarSource`).
    - Analytics routes support `examId`, `includeChildren=1` (`exams.parent_exam_id` with escaped `LIKE`), `days` (`7`/`30`/`0`), raw parent attempt averaging, and `POST /api/generated-tests/approve-all-clean`.
  - Android Admin & Student (`EveAdminModels`, `EveAdminExamDetail*TabHelper`, `EveAdminExamDetailFragment`, `EveAdminExamPromptFragment`, `EveAdminGeneratedTestsFragment`, `EveAdminExamAnalyticsFragment`, `EveAdminGeneratedTestsReviewFragment`, `EvePack5BTest`):
    - Extracted 3 structural tab helpers (`Tests`, `Syllabus`, `Settings`), removed `ID_CHANGE_AVATAR` and `"Apply DP to All Mock Tests"`, moved `ID_ANIMATE_DP`/`ID_PLAYBACK_MODE` inside DP picker, enriched Health Card, renamed `"Setup Checklist"`.
    - Prompt Studio added `Random`/`Performance-Guided`/`Extreme` + `Custom Prompt Notes` + read-only syllabus jump; Mock Tests added 1-word difficulty inline chips + `Override Test DP`/`Reset to Exam DP`; Insights replaced `UItem.asSlideView` with ActionBar time filter + `Parent • Sub-Exam` labels; Review Queue moved to 3 tabs + overflow `Generation History` + `Clean`/`Duplicates`/`Needs Review` chips + `Approve All Clean`.
- **Pack 5A: Exams Directory, Full-Parity Exam Editor, Central Scoring & OMR 5th-Option** (prior `main` batch):
  - Backend (`0058`, `examScoring.ts`, `examPresets.ts`, `adminExamPresets.ts`, `exams.ts`, `attempts.ts`, `generatedTests.ts`, `leaderboard.ts`, `deletion.ts`, `sync.ts`):
    - SQL grouped counts (`liveTestCount`, `totalTestCount`, `subExamCount`, bank/topic counts) w/ tree rollup, `Cache-Control: no-store` on admin, `30s`+SWR student cache.
    - 29 seeded Rajasthan+India presets/bundles (`exam_presets`), atomic `subExams[] <= 10` (`db.batch()`), soft-delete/archive/restore, `409` block deleting attempted exams.
    - BigInt rational scoring + frozen `marking_rules_snapshot_json`, `omr_fifth_option_*` (Option `E`, blank penalty, `>10%` blank disqualification, extra mins), access & module enforcement.
    - Extensible keyed cutoffs (`General`, `EWS`, `OBC (NCL)`, `MBC (NCL)`, `SC`, `ST`, `PwD` + custom) + Official PY Cutoffs + honest Smart Auto (`estimated: true`, `minSample = 30`).
  - Android Admin & Student (`EveAdminExamsFragment`, `Editor`, `Helper`, `Detail`, `EveExam*`, `Player`, `Result`, `ResultDetail`, `Leaderboard`):
    - SQL counts (removed `countTestsForExamTree`), clean sort (removed `!autoGenerationEnabled` penalty), compact `ItemOptions` + Undo bulletin.
    - Full 4-mode Editor w/ presets (`Stale` badge), bundles, DP/Emoji picker, Simulator, Sections, Syllabus/Date, Access/Toggles, Cutoffs & Drafts.
- **Pack 4: Students Directory, Live Presence, Bulk Engine & Student 360** (prior `main` batch):
  - Backend (`0057`, `adminUsers.ts`, `adminUsersBulk.ts`, `auth.ts`, `attempts.ts`): `180s` presence lease, Rajasthan+India categories w/ separate nullable `pwd`, masked phone + audit-logged reveal.
  - Keyset pagination (`last_active`, `online_first`, `newest`, `name`), indexed prefix search, 5 Smart Segments, `<= 1MB` DP proxy (no bot tokens), `student_notifications` & ledger.
  - Bulk Engine (`<= 100`): Dry-Run preview (`previewId`), atomic `db.batch()` (`<= 100` params/stmt) + guaranteed notifications, `<= 40`/chunk FCM push w/ diagnostics, 10m safe Ledger Undo.
  - Android (`EvePresenceManager`, `EveAdminStudentsFragment`, `Detail`, `AuditLog`): 2m heartbeat, 15s poll, PinnedTabs, Filter sheet, Detail 360 & tests.
- **Pack 3: Banners, Promotions & Festival Wishes Engine** (prior `main` batch):
  - Backend (`0056`, `banners.ts`, `sync.ts`): 3 placements, 3 kinds, magic bytes, soft-delete/restore, no-store kill switches, IST stats.
  - Admin UI (`EveAdminBannersFragment`, `Editor`, `Crop`): `"Banners & Promotions"`, 5 tabs, kill switches, drag-reorder, locked crop/GIF bypass.
  - Student UI (`EveBannerCardRenderer`, `Carousel`, `PopupController`, `ExamTests`/`SubExams`): dynamic sizes, GIF/video fallback, popup guardrails.
  - Cleanup & Tests: removed `Edit Link & Caption`, `Move Up/Down`, `HomeMockBannerPreview`; added Pack 3 backend & Android tests.
- **Pack 2: Announcements/Quizzes, Leaderboard & Admin Roles** (`main` prior batch):
  - Announcements: unified Channel header, 3 tabs (`Posts`/`Quizzes`/`Scheduled`), canonical room polls (`db.batch()`), targeting, pin expiry, Push/Silent, 500-char solutions.
  - Leaderboard: direct-tap preview + `Show Rank Delta` + synthetic `Live Preview`; student list from `#1` w/ Top-3 overlays, period tabs, sticky bar & opaque `pub_...` IDs.
  - Admin Roles: 2-line rows w/ custom badges, DB `is_owner` + last-owner lock, Snapshot Presets (`Full Admin` Owner-only), `expires_at` & 1-tap `is_suspended`.
- **Pack 2.1: Announcements Rename & Link Consolidation**:
  - Android: `EveAdminBroadcastsFragment`, `EveAdminControlCenterActivity`, & `EveAdminRoleEditFragment` labeled `"Announcements"`; external channel preserved in Telegram Links.
  - Backend: Mini App & monitoring labels updated to `"Announcements"`; external Telegram channel (`#cfgTgCh`) preserved under Config.
- **Pack 1: Admin Entry, Dashboard & Global Maintenance Hardening** (`352ccd55`..`586e543e`, CI `50122222384`):
  - Entry & Dashboard: `EveHiddenAdminPortalFragment` opens `EveAdminControlCenterActivity` directly with `/api/auth/me` re-verify; `ItemOptions` `"Admin"` popup, Smart Action Strip, search fix.
  - Config & Maintenance UI: 4-row Hub + quiet `Advanced` (`App Updates`), removed `Change History`/`Notice Tone`/`+2h`/`Static Photo`, added bilingual reason chips and `"Auto-ends at <time>"`.
  - Backend Maintenance: `/api/app-config` bypasses caches (`Cache-Control: no-store`); policy allowlist in `authMiddleware.ts` protects in-flight `attempt_sessions` & payment webhooks; strict 503.
  - Android Resilience & Dashboard API: `adminDashboard.ts` adds `openReportsCount` + `appStatus`; active `EveTestPlayerFragment` never covered by maintenance; 0-10s expiry jitter & 503 sync.
- **Admin Dashboard & Exam Detail Cleanup** (prior `main` batch):
  - Backend (`adminDashboard.ts`): removed retired autopilot/cron fields from dashboard & export, added `officialSyllabusUrl`/`syllabusHash`/`syllabusCheckedAt`, `pendingReviewTests`, and `appStatus`.
  - Control Center: dropped 2x2 KPI grid (`1010`), dead IDs, and redundant `loadLiveAppConfig()`; wired `pendingReviewTests`, `appStatus`, and direct search test routing.
  - Exam Detail: removed autopilot remnants, collapsed 4-row Readiness to `ID_SETUP_READINESS`, trimmed `TAB_SYLLABUS` & PDF sheet, and enforced per-tab lazy loading.
- **Mission 2: Admin Exam Detail Reorganisation** (`b607ec08`..`b8ccd6ec`, fixed forward on `main`):
  - `EveAdminGeneratedTestsReviewFragment`: added `scopedExamId`/`scopedExamName` filtering (`filterTestsForExamScope`, `filterFailuresForExamScope`).
  - `EveAdminExamDetailFragment`: 3 leaf tabs (`Tests` | `Syllabus` | `Settings`), top header + Status row with hide confirmation, Draft sub-exam badge, Telegram Readiness/Health cells, RBAC gating.
  - Tests: updated `EveAdminPart2OverhaulTest`, `EveAdminChromeT7Test`, `EveAdminRbacHardeningTest`, `EveAdminLeaderboardThemeTest` (Settings tab + permissions + scope).
  - Fixes: `ff106c46` (`49978619866`) `EveAdminExamDetailFragment.java:1694` (dupe switch); `b8ccd6ec` (`49979402821`) `EveAdminLeaderboardThemeTest.java:381`.
- **Mission 1: Exam Visibility & Admin Exams Overhaul** (`e1234496`..`ec11312f`, CI [49970702774](https://github.com/vishu762701/eve-app/actions/runs/49970702774)):
  - Backend: enforce non-staff visibility across exam/test/sync/attempts routes, fix `resolvePublishStatus("archived")`, fix `purgeEdgeCache` prefixes, add `exam_visibility.test.mjs`.
  - Android Student & Admin: hide hidden/archived/draft & hidden-parent exams in catalog; 3 tabs (Live/Hidden/Archived), sub-exam parent labels, typed-name delete, bulk status report.
  - Build Fix: SHA `4c2025c5` (CI `49964651287`) failed at `EveAdminChromeT7Test.java:632` (`moreMenuItem` null without `simpleActionBar`); fixed via `sabField.set(dirFrag, ...)` (`ec11312f`).
- **Phase 3: Repo, Mini App & Deploy Workflow Cleanup** (current `main` commit):
  - Cleaned `.github/workflows/deploy-worker.yml` (removed retired external LLM secret syncs while keeping active Telegram/Webhook/Auth/MCP/D1 secrets).
  - Cleaned `backend/src/miniapp/script.ts` (removed retired AI generate button, Gemini config selectors, and Gemini usage counters; kept Maintenance, Exam Prompt Studio, Bank Assemble, Review).
  - Removed retired `generate-now` / `jobs/*/retry` rate-limiter branch in `backend/src/middleware/rateLimiter.ts` + updated `backend/test/part1_part2.test.mjs`; pruned stale `docs/` clutter.
- **Phase 2: Android Admin AI/Autopilot/Usage Cleanup** (`90923d16`..`1e284a69`, CI [49567400492](https://github.com/vishu762701/eve-app/actions/runs/49567400492)):
  - Deleted `EveAdminApiUsageFragment.java` and `EveAdminExamDiscoverFragment.java`; synced `PORT_MANIFEST.json`.
  - Removed `TAB_AUTOPILOT`, auto-gen schedules, `AiFactorySubFragment`, AI probe/reformat/regenerate/topic auto-gen callers across Android Admin fragments, repos, and unit tests.
- **Phase 1: Backend Server-Side AI & Cron Retirement** (`9d902ac7`, CI [49548584448](https://github.com/vishu762701/eve-app/actions/runs/49548584448)):
  - Removed `*/5 * * * *` cron trigger, external LLM HTTP clients, and AI env keys; preserved validation/dedupe helpers, D1 schema, `/mcp` + `/oauth/*`, and `410 Gone` stubs for legacy AI endpoints.

## C. Deployment Secrets (`deploy-worker.yml`)
- Active Worker secrets: `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`,
  `PREMIUM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY` (plus Firebase/JWT/OAuth secrets).

# EVE Project State Archive

Archived older mission summaries from `EVE_PROJECT_STATE.md` (preserving all SHAs and CI URLs).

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
- **Phase 3: Repo, Mini App & Deploy Workflow Cleanup** (prior `main` commit):
  - Cleaned `.github/workflows/deploy-worker.yml` (removed retired external LLM secret syncs while keeping active Telegram/Webhook/Auth/MCP/D1 secrets).
  - Cleaned `backend/src/miniapp/script.ts` (removed retired AI generate button, Gemini config selectors, and Gemini usage counters; kept Maintenance, Exam Prompt Studio, Bank Assemble, Review).
  - Removed retired `generate-now` / `jobs/*/retry` rate-limiter branch in `backend/src/middleware/rateLimiter.ts` + updated `backend/test/part1_part2.test.mjs`; pruned stale `docs/` clutter.
- **Phase 2: Android Admin AI/Autopilot/Usage Cleanup** (`90923d16`..`1e284a69`, CI [49567400492](https://github.com/vishu762701/eve-app/actions/runs/49567400492)):
  - Deleted `EveAdminApiUsageFragment.java` and `EveAdminExamDiscoverFragment.java`; synced `PORT_MANIFEST.json`.
  - Removed `TAB_AUTOPILOT`, auto-gen schedules, `AiFactorySubFragment`, AI probe/reformat/regenerate/topic auto-gen callers across Android Admin fragments, repos, and unit tests.
- **Phase 1: Backend Server-Side AI & Cron Retirement** (`9d902ac7`, CI [49548584448](https://github.com/vishu762701/eve-app/actions/runs/49548584448)):
  - Removed `*/5 * * * *` cron trigger, external LLM HTTP clients, and AI env keys; preserved validation/dedupe helpers, D1 schema, `/mcp` + `/oauth/*`, and `410 Gone` stubs for legacy AI endpoints.

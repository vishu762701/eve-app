# EVE Project State

## Current Work Position
**MISSION 2 COMPLETE ON `main`: ADMIN EXAM DETAIL REORGANISED (`Tests` | `Syllabus` | `Settings`) + EXAM-SCOPED REVIEW QUEUE.**
Mission 1 (`ec11312f`, CI `49970702774`) passed all jobs; Mission 2 reorganises `EveAdminExamDetailFragment`, adds status controls, Telegram cards, Draft badges, and RBAC.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Pinned Telegram upstream: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`), AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Firebase Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev.

## B. Recent Phases
- **Mission 2: Admin Exam Detail Reorganisation** (`b607ec08`..`ff106c46`, fixed forward on `main`):
  - `EveAdminGeneratedTestsReviewFragment`: added `scopedExamId`/`scopedExamName` filtering (`filterTestsForExamScope`, `filterFailuresForExamScope`).
  - `EveAdminExamDetailFragment`: 3 leaf tabs (`Tests` | `Syllabus` | `Settings`), top header + Status row with hide confirmation, Draft sub-exam badge, Telegram Readiness/Health cells, RBAC gating.
  - Tests: updated `EveAdminPart2OverhaulTest`, `EveAdminChromeT7Test`, `EveAdminRbacHardeningTest` (permission visibility, parent vs leaf, pending-review scope).
  - Build Fix: SHA `ff106c46` (CI `49978619866`) failed at `EveAdminExamDetailFragment.java:1694,1697` (duplicate switch cases); removed duplicate `ID_GENERATE_TEST`/`ID_CREATE_WITH_GEMINI` cases.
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

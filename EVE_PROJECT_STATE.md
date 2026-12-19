# EVE Project State

## Current Work Position
**PACK 7A COMPLETE: 7-CHECK HEALTH, ANALYTICS HUB CLEANUP, APPEND-ONLY RECENT ACTIONS & CSV HARDENING.**
Migration `0064` adds `(timestamp DESC, id DESC)` index + `BEFORE UPDATE`/`BEFORE DELETE` append-only triggers on `admin_audit_log`.
`monitoring.ts` replaces retired checks with 7 parallel checks (`5s` timeout, `45s` TTL cache); `reports.ts` removes `DELETE`, locks `POST` (`403`), adds composite cursor + phone masking.
`adminDashboard.ts` locks `type=students` CSV to Owner-only w/ masked phone; Android rebuilds Health, Hub (`Export Data` overflow, permanent Review Queue) & Recent Actions feed.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Pinned Telegram upstream: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`), AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Firebase Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev.

## B. Recent Phases
- **Pack 7A: Health, Hub Cleanup, Append-Only Recent Actions & CSV Hardening** (current `main` batch):
  - Migration `0064`: composite `(timestamp DESC, id DESC)` index + append-only `BEFORE UPDATE`/`DELETE` triggers on `admin_audit_log`.
  - `monitoring.ts` + `fcmPush.ts`: 7 parallel checks (`worker`, `database`, `firebase_auth`, `media_vault`, `mcp`, `fcm`, `billing_cron`), `5s` timeout, `45s` cache.
  - `reports.ts` + `telegramMiniApp.ts` + `miniapp/script.ts`: removed `DELETE` audit routes, locked `POST` (`403`), composite cursor, category filter, inline phone masking.
  - `adminDashboard.ts`: Owner-only `type=students` CSV, `Masked Phone`, leading-whitespace formula neutralization.
  - Android: `EveAdminSystemHealthFragment`, `EveAdminInsightsAndSystemFragment` (permanent Review Queue/Diagnostics/Crashes, Export menu), `EveAdminAuditLogFragment` (Recent Actions).
- **Pack 6C: Admin Premium UI, Play Billing 8.0.0, My Premium & Expiry Cron** (`881d4234`..`b534fd9d`, CI `50439749379`):
  - Backend cron: `premiumExpiryCron.ts` (`7D`/`1D`/`EXPIRED`, `INSERT OR IGNORE` dedup, push+in-app), `index.ts` `scheduled()`, `wrangler.toml` `"30 3 * * *"`, `pack6c_expiry_cron.test.mjs`.
  - Admin UI: Hub (single `/summary`, inline IST chart reusing `EveAdminAttemptsBarChartView`, overflow menu), Plans, Gates, Coupons, Config (Owner-only VPA UX + `checkoutMode`).
  - Admin Lists: cursor-paginated Users & Payments (masked CSV, `OrderDetailFragment` events/refund/Student 360).
  - Student Play Billing: `EvePlayBillingClient` (`billing:8.0.0`), `EvePremiumRepository`, `EveMyPremiumFragment`, entry points.
  - `EveBackendClient.java`: preserves `rawErrorBody` on `403`/`4xx` for structured `PREMIUM_REQUIRED` paywall parsing.
- **Pack 6B: Premium Commercial Engine (Backend)** (`821d3fce`, CI `50435003145`):
  - Migrations `0062` & `0063`: `premium_coupons`, `premium_coupon_redemptions`, `premium_gates` (`'default'`), `premium_expiry_notifications`, plus query indexes.
  - `premiumCoupons.ts` + `premiumSettlement.ts`: 15/10m rate-limited validate, single-statement atomic reserve, batch `RESERVED->REDEEMED` + `used_count++`, release on expiry/cancel.
  - `premiumGates.ts` + `attempts.ts` + `generatedTests.ts` + `leaderboard.ts`: gate precedence, active-session bypass, `isLockedByPremium`, explanation/rank/cutoff gates.
  - `adminPremiumCatalog.ts` + `adminPremium.ts` + `premium.ts`: CRUD, `PLAN_INACTIVE` guard, IST 14d `/summary`, cursor pagination, refund, Owner-only VPA.
  - Tests (`pack6b_commercial_engine.test.mjs`): `tsc --noEmit` clean, `545/545` backend tests passing locally.
- **Pack 6A: Premium Security & Money Core (Backend)** (`f2e923a4`):
  - Migrations `0060` & `0061`: `premium_plans` (backfilled from `premium_config`), `premium_entitlement_grants` (`GLOBAL`/`EXAM`), `premium_settlements`, `premium_payment_events`.
  - `premiumAccess.ts`: `getPremiumAccess(db, userId, examId, feature)` (`GLOBAL`/`EXAM` + parent exam), `isUserPremium` (`GLOBAL` only), `prepareDerivedGlobalCacheStatement`.
  - `premiumSettlement.ts`: `settlePremiumOrder` (Statement #1 `INSERT INTO premium_settlements`), scope-aware queuing, isolated `revokeOrderGrant`.
  - `playBillingProvider.ts` + `premium.ts` + `adminPremium.ts` + `attempts.ts`: Web Crypto RS256 Play verify/ack, `/api/premium/play/rtdn`, `checkoutMode='play_billing'`, `clear-test`.
  - Tests (`pack6a_premium_core.test.mjs`): multi-grant, exam-only isolation, atomic settlement/rollback, isolated refund, Play verify + RTDN lifecycle, and admin grant/clear-test.
- **Pack 5B: Exam Detail De-Bloat, Resolved Difficulty, Inherited DP, Scoped Insights & Clean Review Queue** (`80d961c7`..`5db6d5b9`):
  - Backend (`0059`, `difficultyEngine.ts`, `avatarInheritance.ts`, `analyticsScope.ts`, `eveMcpService.ts`, `generatedTests.ts`): `generation_run_tokens`, DP inheritance, scoped analytics.
  - Android Admin (`EveAdminExamDetail*TabHelper`, `Prompt`, `GeneratedTests`, `Analytics`, `Review`, `EvePack5BTest`): 3 tab helpers, `Setup Checklist`, difficulty chips, 3-tab Review Queue.
- **Pack 5A: Exams Directory, Full-Parity Exam Editor, Central Scoring & OMR 5th-Option** (prior `main` batch):
  - Backend (`0058`, `examScoring.ts`, `examPresets.ts`, `adminExamPresets.ts`): SQL grouped counts, 29 presets/bundles, BigInt rational scoring + OMR 5th-Option, flexible cutoffs.
  - Android (`EveAdminExamsFragment`, `Editor`, `Helper`, `Player`, `Result`, `Leaderboard`): SQL counts, 4-mode Editor w/ presets/Simulator/Sections/Cutoffs.
- **Pack 4: Students Directory, Live Presence, Bulk Engine & Student 360** (prior `main` batch):
  - Backend (`0057`, `adminUsers.ts`, `adminUsersBulk.ts`, `auth.ts`, `attempts.ts`): `180s` presence lease, Rajasthan+India categories, masked phone reveal, `<= 100` bulk dry-run/Undo.
  - Android (`EvePresenceManager`, `EveAdminStudentsFragment`, `Detail`, `AuditLog`): 2m heartbeat, 15s poll, PinnedTabs, Filter sheet, Detail 360 & tests.
- **Pack 3: Banners, Promotions & Festival Wishes Engine** (prior `main` batch):
  - Backend (`0056`, `banners.ts`, `sync.ts`): 3 placements, 3 kinds, magic bytes, soft-delete/restore, no-store kill switches, IST stats.
  - Android (`EveAdminBannersFragment`, `Editor`, `Crop`, `EveBannerCardRenderer`, `Carousel`, `PopupController`): 5 tabs, kill switches, drag-reorder, dynamic sizes.
- **Pack 2 & 2.1: Announcements/Quizzes, Leaderboard & Admin Roles** (prior `main` batch):
  - Announcements (`Posts`/`Quizzes`/`Scheduled`, room polls, 500-char solutions), Leaderboard (Top-3 overlays, `pub_...` IDs), Admin Roles (`is_owner`, presets, `expires_at`).
- **Pack 1: Admin Entry, Dashboard & Global Maintenance Hardening** (`352ccd55`..`586e543e`, CI `50122222384`):
  - `EveHiddenAdminPortalFragment`, 4-row Config Hub, `/api/app-config` `no-store`, maintenance route allowlist, active test protection.
- Older phases (`Phase 1`..`Mission 2`) archived in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`.

## C. Deployment Secrets (`deploy-worker.yml`)
- Active Worker secrets: `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`, `PREMIUM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY`
- Optional Play secrets: `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON`, `GOOGLE_PLAY_PACKAGE_NAME`, `GOOGLE_PLAY_RTDN_TOKEN` (plus Firebase/JWT/OAuth secrets).

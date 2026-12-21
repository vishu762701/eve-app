# EVE Project State

Verified-at: 5e3a56e5

## Current Work Position
**PACK-14 COMPLETE (`d1cad94b`..`5e3a56e5`) ON TOP OF `PACK-13` (`e8465de3`) & `PACK-12` (`e9c05678`).**
- `PACK-14` (`d1cad94b`..`5e3a56e5`): Tab-bar overlap/divider fix, Approved badge, PagerTabs reports, Broadcasts cache, 16dp scrim, Home hydration, Leaderboard replay, `.gov.in` deep-PDF.
- `PACK-13` (`660f13d9`..`450a11e1`): Home Exams parity (DP/search/refresh/`type=0`), floating tab fade & no flash, clean `asCheck` switches, rounded `ItemOptions`, English presets.
- `PACK-12` (`5539fc49`..`e9c05678`, CI `50721939108` GREEN): Prompt Template v2, `.gov.in` verify + India-IP fallback + vault dedup, Exam Name + syllabus UX fixes, Leaderboard dividers & DPs.
- `GOV-1` (`c6fb1152`..`6a638644`, CI `50637313091` GREEN): Canonical `AGENTS.md` v3, retired `HANDOFF.md`, `verify_agent_governance.py` + `build.yml` gate.
- `MISSION 12` (`f5f7650d`..`329e6b3e`): Contract-First + `[CI:gate_integrity]` + base-commit gate check; Android/Backend dead-code cleanup; UI debt `-> 0`.
- Next planned step: Dispatch `deploy-worker.yml` (`workflow_dispatch`) for Pack 14 R5 backend cache/deep-PDF + Pack 12 Worker changes, and smoke-test Packs 13–14 on device.

## A. Project Identity
- Repo: `https://github.com/vishu762701/eve-app` (`main`). Pinned Telegram upstream: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`), AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Firebase Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`, migrations up to `0068`) + `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Live Worker: `https://eve-backend.anyqueairdrop.workers.dev`.

## B. Recent Phases (Packs 8–14; Packs 1–7B archived in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`)
- **Pack 14: UI Parity, Tab Margins, Popup Scrim, Leaderboard & `.gov.in` Deep-PDF Copilot** (`d1cad94b`..`5e3a56e5`):
  - Tab-bar overlap & divider fix across `EveAdminUiChrome`/tests/detail, Approved review badge, `Reported Questions` `attachViewPagerTabs`, instant `Announcements` cache.
  - 16dp rounded scrim, cold-start Home avatar hydration, Leaderboard padding/hero replay, `.gov.in` unverified cache bypass, 2nd deep-PDF search & `syllabusOutline`.
- **Pack 13: Home Exams Parity, Floating Tabbed Fade, Clean Switch Rows, Rounded ItemOptions & English Presets** (`660f13d9`..`450a11e1`):
  - Home Exams `type=0`, sync hydration/`pendingForceRefresh`, native search (`<= 3`-line `DialogsActivity` shim); floating tab fade, `asCheck` toggles, rounded scrims, English presets.
- **Pack 12: Prompt Template v2, Official `.gov.in` Verify + India-IP Fallback & UX Polish** (`5539fc49`..`e9c05678`):
  - Added `docs/MISSION_PROMPT_TEMPLATE.md`, vault dedup + exam filenames, `.pdf` discovery + India-IP fallback, `"View Syllabus"` + Share/Header fixes, Leaderboard dividers/DPs.
- **Pack 11: Syllabus PDF Root Fix, Whole-App `ViewPagerFixed` Tabs & Clean Leaderboard** (`f552c317`, `7017bdcc`, `9e851a3e`, CI `50626612922` GREEN, Worker `50628270255` GREEN):
  - Fixed syllabus PDF vault ref handling & glass PDF header, migrated remaining screens to `ViewPagerFixed` tabs, cleaned leaderboard UI, updated vault syllabus fixtures & Lottie shadows.
- **Pack 10D: `EditTextEmoji` `EmojiView` Fix Across 5 Admin Screens** (`916704a2`, `344a99fc`, `0eff868a`):
  - Resolved stuck `EmojiView` keyboard/emoji toggle across 5 admin screens; added `EvePack10DEmojiHostTest` host relayout regression coverage.
- **Pack 10A: Official Verify, Short Name Lock, Option E Time & Syllabus Auto-Stage** (`10855d32`, `9afab1e8`, `b20b8059`, `f3e9a487`):
  - Live official verify flow, short name lock, Option E time handling, bundle totals, and syllabus auto-stage in `EveAdminExamEditorFragment`.
- **Pack 10C: In-App PDF Viewer, `ViewPagerFixed` Tabs & Save/ANR Fixes** (`799801a3`, `ed5a5abc`, `6a420681`):
  - Added `EveInAppPdfViewerFragment` (`PORT_MANIFEST.json` registered), `ViewPagerFixed` tabs, shimmer/404/save-ANR fixes, updated `EveAdminChromeT7Test`.
- **Pack 10B: Tutor Mode, Option Eliminator, Answer-Change Tracker, PhotoViewer Zoom & Offline Download** (`4c357591`..`fa5d55a2`):
  - Backend `POST /api/attempts/tutor-check` (`4c357591`), sanitized offline `EveStorage` mock test download (answer keys stripped), `PhotoViewer` diagram zoom, Hide Answers toggle.
- **Pack 9C: Dead Preset Prune, Notifications Screen, UPI Cleanup & Catch Hardening** (`4372b413`..`0e3ea918`):
  - Pruned 440 lines of dead preset bloat, added Telegram-native `EveStudentNotificationsFragment` (`/api/student/notifications`), removed dormant UPI/QR checkout, `%.1f%%ile` format.
- **Pack 9A–9B: Gemini Grounding Ladder & Mistake Notebook Drill** (`df9e6c8b`, `d3372e5d`, `924c894e`, `dde37e01`):
  - Gemini 429/404 grounding fix + ladder, migration `0068_pack9b_mistake_mastery.sql`, post-test analytics, honest percentile, Mistake Notebook drill & offline-safe submit.
- **Pack 8A–8C: Admin AI Copilot, Official Syllabus Clusters & 4-Key Failover** (`9b1473e1`, `5db46c20`, `4670f5ec`, `b05b3861`):
  - Migrations `0066` & `0067`, `/api/admin` exam-lookup & exam-suggest autocomplete, official syllabus auto-fetch/attach & weighted topic clusters, 4-key Gemini failover.

## C. Pack 12 Verification Notes
1. `EveLeaderboardFragment` dividers (`boolean divider` + `Theme.key_divider`), real Telegram/profile DPs (`photoUrl` + `UserConfig`/`MessagesController`), and `#` removal completed (`4042a639`).
2. `EveAdminExamsFragment` now validates syllabus refs via `EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl)` (`6357c077`).
3. `backend/src/services/adminAiCopilot.ts`, `adminSyllabusCopilot.ts`, `routes/exams.ts`, and `routes/leaderboard.ts` updated — run `deploy-worker.yml` to publish Worker changes.

## D. Deployment Secrets & Next for Owner
- Active Worker secrets (`deploy-worker.yml`): `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY`.
- Play & billing secrets: `PREMIUM_WEBHOOK_SECRET`, optional `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON`, `GOOGLE_PLAY_PACKAGE_NAME`, `GOOGLE_PLAY_RTDN_TOKEN`, plus Firebase/JWT/OAuth secrets.
- **Next for Owner**: Dispatch `deploy-worker.yml` for Pack 14 R5 backend cache-bypass + deep-PDF fixes (plus Pack 12 Worker), verify D1 `0056`–`0068`, and smoke-test Pack 14 on device.

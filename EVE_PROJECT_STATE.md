# EVE Project State

## Current Work Position
**NEXT ACTION:** Complete Admin Mastery sequential roadmap **T2 -> T3 -> T4 -> T5 -> T6 -> T7** (currently executing **T1b** -> **T2 Backend Hardening**), verifying green GitHub Actions CI (`Build Eve APK`) on each commit pushed directly to `main`.

## A. Project Identity
- Repository: https://github.com/vishu762701/eve-app ; branch: `main`.
- Upstream Telegram Android reference: https://github.com/DrKLO/Telegram at `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Authoritative Android app: `android/` (`android/TMessagesProj_App`, applicationId `com.eve.app`, variant `:TMessagesProj_App:assembleAfatDebug`, AGP `8.13.2`, Gradle `8.13`, compileSdk/targetSdk `36`, NDK `27.2.12479018`, CMake `3.22.1`, debug keystore `android/TMessagesProj/config/eve-debug.keystore`).
- Authoritative Backend: `backend/` (Cloudflare Worker + D1 + Telegram Bot API Media Vault + Cloudflare Edge Cache). Legacy `app/`, unused `functions/`, `firestore.rules`, `firestore.indexes.json`, and `firebase-tests/` have been removed (archived history in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`).

## B. Current Verified Baseline
- Latest completed baseline before Admin Mastery: `a6446777` ([Build Eve APK run 46243510061](https://github.com/vishu762701/eve-app/actions/runs/46243510061), Worker deploy `46245575736`).
- **T0 (End-to-End Animated Emoji & Sticker DPs + Blank White Avatar Fallback + Robolectric CI 429 Fix)**: commits `46673748` + `fb4fc641`, CI GREEN on [run 46251955354](https://github.com/vishu762701/eve-app/actions/runs/46251955354) (`Eve-debug-apk` verified & uploaded; backend `422/422`; port integrity `29/29`). On-device visual animation confirmation: `UNVERIFIED (needs owner phone test)`.
- **T1a (Debug Keystore Move)**: commit `184d9db8` moved `eve-debug.keystore` -> `android/TMessagesProj/config/eve-debug.keystore`, CI GREEN on [run 46253240113](https://github.com/vishu762701/eve-app/actions/runs/46253240113) (cert SHA-1 verified & `Eve-debug-apk` uploaded).
- **T1b (Repo Cleanup — In Progress)**: removed legacy `app/`, unused `functions/` & `firestore.*`, `firebase-functions` CI job, and unused `EveDebugDiagnosticsFragment.java`; archived prior mission logs into `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`.

## C. Active Roadmap (Sequential One-Commit Tasks)
- `T0` DONE (CI GREEN `46251955354`) — End-to-end animated emoji/sticker DPs, blank white avatar fallback, Robolectric Google Maven mirror cache.
- `T1a` DONE (CI GREEN `46253240113`) — Keystore moved to `android/TMessagesProj/config/eve-debug.keystore`.
- `T1b` IN PROGRESS — Legacy `app/`, unused `functions/`/`firestore.*`, `EveDebugDiagnosticsFragment.java`, and history archive cleanup.
- `T2` PENDING — Backend hardening (`env.OWNER_EMAILS` secret/var, `/api/admin/dashboard` limit & error codes, split `admin.ts`, unified `{ success: false, code, error }`).
- `T3` PENDING — Android `EveErrorReporter`, empty catch cleanup, and `StickerEmptyView`/Retry error states across all admin screens.
- `T4` PENDING — Admin Dashboard restructure into 5 clean cards, single Maintenance Mode editor, searchable Exam Picker for AI Studio, domain-split Admin repositories/models/dialogs/chrome.
- `T5` PENDING — Pure Telegram UI audit & polish across every screen in `org/telegram/ui/eve/admin/`.
- `T6` PENDING — 10 new Telegram-native Admin features (Global Search, Multi-Select Bulk, Student Attempt Lock Reset, Review Queue, Scheduled Broadcasts, Moderation Inbox, Health & Incidents Board, Per-Admin Audit Filter/Export, Config Confirm, CSV Export).
- `T7` PENDING — Full backend & Android JVM test sweep, `.github/scripts/verify_telegram_port.py` admin UI CI guard, final manifest & state docs.

## D. Permanent Handoff & Archive Policy
- Full historical log prior to `T0` is preserved verbatim in [docs/archive/EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).
- Keep this file under 300 lines by rolling completed older missions into `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`, and keep `HANDOFF.md` at most 30 lines.

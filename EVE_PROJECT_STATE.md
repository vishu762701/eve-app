# EVE Project State

## Current Work Position
**EXAMS & TOPIC-WISE AUTOPILOT OVERHAUL PART 2 (FINAL) READY (PUSHING FOR CI).**
D1 `0052` counters/markers, Weighted Topic Autopilot, Adaptive/progressive difficulty, PDF ingest,
exact-count top-up, 3-fail backoff+alert, Exam Health, Admin 3-tab polish, & Student pill tabs.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Upstream Telegram: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`),
  AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage`.
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev (D1 `0001`–`0050`; needs Deploy Eve Worker run for new JWT endpoint).

## B. Recent Missions (max 6 lines each; older in docs/archive/EVE_PROJECT_STATE_ARCHIVE.md)
- **`EXAMS & TOPIC-WISE AUTOPILOT OVERHAUL PART 2 (FINAL)`**:
  - D1 `0052` + Engine: separate Full/Topic/Manual counters & markers, `ORDER BY rowid DESC LIMIT 1000` dedupe + 2x top-up/`needs_review`, `adaptive` & progressive difficulty, PDF text ingest.
  - Cron & Health: Weighted Round-Robin Topic Autopilot (`fill-missing`), 3-fail backoff (15m/60m/pause + Telegram alert), `/health` & `topicCount` in `/api/exams` & `/dashboard`.
  - Admin UI: Exam Health Card, auto-pause banner, Topic Autopilot sheet, Edit/Ingest Syllabus Outline, Per-Topic Difficulty sheet, & `EveAdminGeneratedTestsFragment` `setDrawLine(false)`.
  - Student UI: removed corner folder icon; added `Full Mocks | Topic-Wise` pill tabs, clean `<N> tests` subtitle, topic-named grouped rows/Parts sheet, & `Practice Weak Topic` CTA.
- **`EXAMS ARCHITECTURE SIMPLIFICATION & 3-TAB WORKSPACE PART 1` COMMITTED**:
  - Control Center (`EveAdminControlCenterActivity`): merged 4 exam entries into `Exams` + conditional `Pending Review`; updated `getOrderedModuleTitles()` (11 items).
  - Exams Directory (`EveAdminExamsFragment`): 5 tabs -> 2 `PinnedTabs` (`Active` | `Drafts & Archived`); scannable 1-line subtitles + `topics_<id>` SWR cache.
  - Exam Detail (`EveAdminExamDetailFragment`): clean folder view for parents (no tabs); 3-tab `Tests` | `Topics` | `Autopilot` workspace for leaf/sub-exams + kind-filtered `GeneratedTests`.
  - Crash Fix (`6f9ee57f26d15ccd177b3cd12ee4ea52`): `EveErrorReporter` suppresses 502/503/504 locally; `EveAdminRepoCore.postError` passes endpoint/code context.
  - Tests & Purity: updated `EveErrorReporterTest`, `EveAdminControlCenterTest`, `SmokeTest`, `T7Test`, `LeaderboardThemeTest`, `Part2OverhaulTest`; `35/35` Py OK (`PURITY_ERRORS: []`).
- **`ADMIN EXAMS & SYLLABUS PART 2 (FINAL) OVERHAUL` COMMITTED**:
  - D1 `0051` + Cycle: `exam_topics`, `easy_every_n_tests` + `resolveEffectiveDifficulty` in `generatedTests.ts` & `scheduledTestGeneration.ts`, non-blocking `POST /api/exams` topic `waitUntil`.
  - AI Discovery & Topics: `ai-discover`/`ai-import` (`aiLanguage="bilingual"`, `customPrompt=""`), `topics` CRUD/auto-gen/reorder, topic-focused `generate-now`, student `GET /api/exams/:id/tests`.
  - Freshness & Dedupe: `dedupe.ts` Jaccard/fingerprint/concept engine, `generator.ts` anti-repetition directive, `/freshness` scan/resolve (`delete_duplicate` / `keep_twisted`).
  - Android UI: `EveAdminExamDiscoverFragment`, `EveAdminExamTopicsFragment`, `EveAdminQuestionFreshnessFragment`, Easy Booster controls, & `EveExamTestsFragment` corner switcher.
  - Tests & Purity: `backend` `479/479` pass, `verify_telegram_port.py` `35/35` Py OK (`PURITY_ERRORS: []`);
    CI [48725782948](https://github.com/vishu762701/eve-app/actions/runs/48725782948) (`fb428c50`) fixed `EveAdminModels:2166`, `ExamTopics:278`, `ExamDiscover:271`.
- **`ADMIN EXAMS & SYLLABUS PART 1 OVERHAUL` COMMITTED**:
  - Purity & Chrome: `PinnedTabs` 0 divider, `UniversalAdapter`/`EveAdminDialogUi` clean switches/radios, `SimpleActionBar` emoji color, `"Tests"` title, jargon-free Prompt.
  - Parent vs Leaf: `EveAdminExamDetailFragment` hides direct Tests/QBank/AutoGen/Prompt on containers (keeps `Legacy Direct Tests` guard); adds Readiness, Drag-Reorder & Insights.
  - Bilingual & Student Hindi: `generator.ts`, `exams.ts`, Editor & Prompt default `"bilingual"`; `EveExamRepository`/`EveTestPlayerFragment` default bilingual attempts to `"hindi"`.
  - Directory & Editor: 0ms SWR, health badges, Smart Sort, Bulk ActionMode, `forCloneExam`, single-line `Custom` chip, Indian presets (`""` prompt), cutoff hints, `<=18MB` PDF sheet.
  - Tests & CI: `backend` `473/473` pass, `verify_telegram_port.py` `35/35` Py OK (`PURITY_ERRORS: []`); updated `EveAdminChromeT7Test` & `EveStudentExamExecutionTest` (CI pending).
- **`EVE ADMIN DASHBOARD PAGE 1 OVERHAUL` COMMITTED**:
  - Dividers & Crashes: `UniversalAdapter`/`EveAdminUiChrome` hide Admin dividers (Mock Tests intact); `AndroidManifest.xml` adds `FileProvider`; `EveErrorReporter` skips 503 maintenance.
  - Maint Hub & Sub-Screens: `EveAdminMaintenanceConfigFragment` 0ms SWR + `isMaintenanceEffectivelyActive` + `Exam Publishing` sheet; `MaintenanceSubFragment` templates, sheets, `forAdminPreview`.
  - Updates/AI/Links/About/History: `AppUpdatesSubFragment` release status + `Test Link`; `AiFactorySubFragment` 8 rows + `Test All`; `TelegramLinks` verify; `History` `<N> edits` + Diff sheet.
  - Verifier & Tests: `verify_telegram_port.py` `0` purity errors, `35/35` Py OK; updated `EveErrorReporterTest` & `EveAdminChromeT7Test` (pending GitHub CI JVM/APK build).
- **`7 RUNTIME, UX & POLISH FIXES` COMMITTED**:
  - Admin & Exams: `EveAdminRepoCore` token/stale cache + `EveExamRepository`/`DialogsActivity` eliminate shimmer & cold-open flicker.
  - Announcements & Maint: `EveVirtualUiHelper`/`ChatActivity` selective fwd + `BUTTON_GIFT`; `EveMaintenanceFragment` 5s poll, Admin switch gate, tap preload.
  - Tests & Py: `EveVirtualRoomsPhaseATest`, `EveAuthSuiteTest`, `EveAdminChromeT7Test`, `EveStartupOptimizationTest`, `35/35` Py OK.
  - CI [48570317024](https://github.com/vishu762701/eve-app/actions/runs/48570317024) (`e8ed0f61`): fixed `EveHiddenAdminPortalFragment:163`, `EveVirtualChatTransport:1658`, `EveAdminSystemModels:174`
  - CI [48572317463](https://github.com/vishu762701/eve-app/actions/runs/48572317463)/48578754062 (`0789d292`/`56e709fa`): `EveAdminChromeT7Test` & `EveVirtualRoomsPhaseATest` fixed.
- **`STUDENT JWT, ACCOUNT ISOLATION & SWIPE FIX` COMMITTED**:
  - Backend: `POST /api/auth/telegram-student-session` & HS256 `verifyStudentSessionToken` (`403` on `/api/admin/*`).
  - Android Auth: `EveAuthManager` + `EveBackendClient` use per-account student JWTs (`tg:<id>`); Admin Google persists.
  - Caches & Exams: `clearUserScopedCache()` + `onAccountChanged()` keep `app_config`/Announcements DP & stop flicker.
  - Admin UI: `EveAdminUiChrome` + `EveAdminRoleEditFragment` enforce opaque bg, child clipping, & slide-back sync.
  - Verification: added `student_session_auth.test.mjs`, `EveAuthSuiteTest`, & `EveAdminMission5FragmentsSmokeTest` checks.
- **`ADMIN NATIVE PARITY & SMOOTHNESS PASS` DONE** (CI [48530138134](https://github.com/vishu762701/eve-app/actions/runs/48530138134)):
  - Chrome & States: `EveAdminUiChrome` (`configureSmoothItemAnimator`, animated `StickerEmptyView`, `DoneButtonHandle`) + shimmer/empty states.
  - Full-Screen Editors: `EveAdminExamEditorFragment` & `EveAdminExamPromptFragment` (`OutlineTextContainerView`, `EditTextEmoji`, inline validation).
  - Retired Dead Dialogs: deleted `EveAdminOperationsDialogs` & `EveAdminExamDialogs`; moved `showGenerationJobsSheet` to `EveAdminDialogUi`.
  - Control Center & Tests: fixed Frame-1 shimmer, dedup config fetch, search; updated `EveAdminChromeT7Test` & `EveAdminMission5FragmentsSmokeTest`.
  - CI fixes: runs 48528065308 (`e3314ac5`) & 48528940205 (`6bf2f57e`) fixed; green on `31da2016`.
- **`UNIFIED TELEGRAM-NATIVE AUTH & ADMIN ISOLATION` COMMITTED**:
  - Onboarding: `IntroActivity` -> `LoginActivity`; deleted `EveSignInFragment` & `EveTelegramChatOnboardingFragment`; `PORT_MANIFEST` `0,7,12`, `0` PB.
  - Silent Student Auth: `EveAuthManager` syncs anonymous token + Telegram ID post-Frame-1 (`EveExamRepository`, `EvePremiumRepository`, `EveNotificationHelper`, `EveVirtualChatTransport`).
  - Identity & Admin: retired `ensureLocalUiUser`, unified `LogoutActivity` (`performLogout(1)`), cut student Google prompts, isolated Admin Portal + Lock.
  - CI fixes: [48520351838](https://github.com/vishu762701/eve-app/actions/runs/48520351838) (`1196e671`) `EveVirtualChatTransport:186` fixed.
  - CI fixes: [48521556598](https://github.com/vishu762701/eve-app/actions/runs/48521556598) (`6ab07a33`) `EveSettingsAndPremiumTest:96` fixed; `35/35` Py, `467/467` BE.
- **`STARTUP THREADING, CACHE COALESCING & UI DEDUP` COMMITTED**:
  - Pre-Frame-1 (`EveAuthManager`, `LaunchActivity`): removed ctor `ensureInitialized()`, fast-pathed cached profile checks, deferred sync post-Frame-1.
  - Pool & Cache (`EveExamRepository`, `EveAdminRepoCore`): pure in-memory `getCachedAnnouncementChannelSummary`, disk hydration in `hydrateFromDiskCache`, `fanoutExecutor`.
  - Coalescing & UI (`EveExamRepository`, `DialogsActivity`): single-flight 25s TTL (`fetchAppConfig`/`loadActiveBanners`/`loadAnnouncementChannelSummary`), `[EVE_STARTUP]` logs.
  - Tests: `EveStartupOptimizationTest` + Python UI purity (`0` errors, debt `3, 7, 12`); awaiting CI & physical device check (`UNVERIFIED`).
- **`MAINTENANCE & PICKER POLISH + VISUAL POOL` DONE**:
  - Backend (`c9ffa1c1`): added `maintenanceAvatarPool` (`appConfig.ts`, `adminConfig.ts`, no D1 SQL migration needed); `467/467` backend tests pass.
  - Picker (`2713ba46`): hid `chooseBackgroundHint`, `backgroundSelectView`, & circle gradient for Maintenance & Leaderboard (`AvatarConstructorFragment`, `ImageUpdater`, `EveTelegramAvatarPicker`).
  - Maintenance (`f4a868ea`): `172dp`/`132dp` native `BackupImageView` stickers, 0 DP flash, centered `premiumEffectOverlay`, smart tap, `clockOffsetMs` cold-reopen continuity.
  - Admin & Tests (`29f3ffa9`): multi-visual pool UI (`MaintenanceSubFragment`), `EveMaintenancePoolAndClockTest`, `35/35` Python verifier (`PURITY_ERRORS: []`).
- **`ANNOUNCEMENTS NATIVE POLISH` COMMITTED** (`38bf12e9`..`d95a6066`):
  - `38bf12e9`: SWR fast-path now paints cached empty (`0`-msg) & in-memory snapshots immediately; reopens run silent `/events?after=` delta + `persistSwrState`.
  - `955928de`: `ChatActivity` settles `endReached` on virtual `isEnd`, renames `Theme`/`Stamps`, shows native `Clear history` + `AlertsCreator`, adds student `dp(18)` bottom pad & hides `✓✓`.
  - `f82622f1`+`d95a6066`: Added Robolectric & backend (`461/461`) tests; CI [47850822833](https://github.com/vishu762701/eve-app/actions/runs/47850822833) failed `JAVA_EVE`
    (`EveVirtualRoomsPhaseATest.java:767` `sun.misc` absent); fixed via `createStatusDrawableParams(MessageObject)`.
## C. Deployment & Archive Policy
- Secrets required in Cloudflare/Actions: `OWNER_EMAILS`, AI keys, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, webhook secrets, `DIAGNOSTIC_KEY`.
- Full history before Mission R1: [EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).

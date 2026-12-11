# EVE Project State

## Current Work Position
**PAGE 1 OF EVE ADMIN DASHBOARD MASTERPIECE OVERHAUL COMMITTED (PUSHING SINGLE BATCH FOR CI).**
Global Admin zero-divider policy (preserving Mock Tests lists), `503 MAINTENANCE_MODE` & CSV `FileProvider`
crash fixes, 0ms Maintenance Hub + unified state + student preview, compact 8-row AI Factory, & Audit Diff sheet.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Upstream Telegram: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`),
  AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage`.
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev (D1 `0001`–`0050`; needs Deploy Eve Worker run for new JWT endpoint).

## B. Recent Missions (max 6 lines each; older in docs/archive/EVE_PROJECT_STATE_ARCHIVE.md)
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
- **`ANNOUNCEMENTS CHANNEL NATIVE PARITY` COMMITTED** (`f4411394`..`f810a78c`):
  - `f4411394`: Restored student `bottomChannelButtonsLayout` (`Search` + `Mute/Unmute`, no Gift/Direct) + channel bottom padding; guarded virtual `NotificationsController` sync.
  - `9c37d63f`: Hid side share arrow (`MessageObject.needDrawShareButton` / `ChatMessageCell`), disabled MTProto forward, and guarded `didPressSideButton` / `ShareAlert`.
  - `ea5d0a3d`: Wired `wasJustSent` + `SendAnimationData` on optimistic send, added `EveVirtualUiHelper.animateClearHistory` (`ThanosEffect` vanish), and in-place ack update.
  - `f810a78c`+`66815440`: Fixed multi-user reaction diff (`haveReactionsChanged` + `reactionsChanged`/`forceUpdate`), serialized `add`/`remove` with `401` retry, updated docs/tests.
  - CI [47969086354](https://github.com/vishu762701/eve-app/actions/runs/47969086354) (`66815440`) failed `JAVA_EVE`: `EveVirtualRoomsPhaseATest.java:544`
    (`channel.creator` stale cache via `putChat(ch, true)`); fixed in `16527faa` (`EveVirtualPeerRegistry.java:688`),
    green CI [47970215651](https://github.com/vishu762701/eve-app/actions/runs/47970215651).
- **`ADMIN CONTROL CENTER & CONFIG SUITE POLISH`**:
  - `EveAdminUiChrome`: replaced opaque header backdrop with `simpleGlass.createActionBarFadeDrawable` so Admin screens scroll cleanly under frosted glass.
  - Decluttered `EveAdminControlCenterActivity` (`Maintenance`, `Premium`, `Reported Questions`, removed duplicate `App & AI Settings` & verbose footers/shadows) & sub-screens.
  - Live ETA: `backend/src/util/appConfig.ts` (`now >= maintenanceEndAt`, `serverTime`) + Date/Time/preset ETA picker & `AnimatedTextView` `HH:MM:SS`/`MM:SS` countdown auto-reopen.
  - Fixed `TelegramLinksSubFragment` dual-case save + removed `Channel Username` & `External Link Test`; renamed `About` & removed `Floating Community Link`; upgraded `App Updates`.
  - CI [47976181929](https://github.com/vishu762701/eve-app/actions/runs/47976181929) (`9069c227`) failed `JAVA_EVE`
    (`EveAdminControlCenterTest.java:796` missing `org.telegram.ui.eve.admin.` prefix); fixed in `04d42e4c`.
  - CI [47976951074](https://github.com/vishu762701/eve-app/actions/runs/47976951074) (`04d42e4c`) failed `JAVA_EVE`
    (`EveAdminMission5FragmentsSmokeTest.java:267` expected 14->13 rows; `EveAuthSuiteTest.java:503` `lottie_meta.bin` absent in Robolectric); fixed cleanly.

## C. Deployment & Archive Policy
- Secrets required in Cloudflare/Actions: `OWNER_EMAILS`, AI keys, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, webhook secrets, `DIAGNOSTIC_KEY`.
- Full history before Mission R1: [EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).

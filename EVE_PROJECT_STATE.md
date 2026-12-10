# EVE Project State

## Current Work Position
**STUDENT JWT, MULTI-ACCOUNT ISOLATION & ROLE-EDIT SWIPE FIX COMMITTED (AWAITING CI).**
Replaced Firebase Anonymous auth with Worker-signed HS256 student JWTs (`/api/auth/telegram-student-session`),
decoupled per-account student sessions from Admin Google/Portal state, preserved public `app_config`/Announcements
caches & Exams list continuity on account switch, and enforced opaque clipped transitions in `EveAdminRoleEditFragment`.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Upstream Telegram: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`),
  AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage`.
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev (D1 `0001`–`0050`; needs Deploy Eve Worker run for new JWT endpoint).

## B. Recent Missions (max 6 lines each; older in docs/archive/EVE_PROJECT_STATE_ARCHIVE.md)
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
  - CI fixes: [48528065308](https://github.com/vishu762701/eve-app/actions/runs/48528065308) (`e3314ac5`) & [48528940205](https://github.com/vishu762701/eve-app/actions/runs/48528940205) (`6bf2f57e`) fixed; green on `31da2016`.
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
- **`ADMIN SUITE POLISH`** (`45dbdff9`, CI [48005536980](https://github.com/vishu762701/eve-app/actions/runs/48005536980)):
  - Control Center & Chrome: `/api/auth/me` `isOwner`, updated icons/subtitles, solid-top fade scrim (`EveAdminUiChrome`), `AvatarRowCell` inline `[tg_emoji:...]` rendering.
  - Exams & Exam Detail: `"Exams"` header, pinned `ViewPagerFixed.TabsView`, upgraded long-press `ItemOptions`, 5-icon `Publish Mode`; compact `Exam Detail` with top `Sub-Exams`, switch-only `Auto-Generation`, `Question Bank` count badge, top-right `⋮` overflow.
  - Leaderboard & Stickers: Fixed subtitle/preview overlap, HD `256_256`/`CACHE_TYPE_AVATAR_CONSTRUCTOR_PREVIEW2` icons, `tg_anim_st:` crash guards (`ChatAttachAlertPhotoLayout`, `VectorAvatarThumbDrawable`, `ImageUpdater`, `EveTelegramAvatarPicker`), 3 apply scopes + `CheckBoxCell` multi-select + backend `examIds`.
- **`DYNAMIC AUTO-CUTOFF, BILINGUAL TESTS & BULK STICKER FIX`**:
  - Dynamic Auto-Cutoff (`leaderboard.ts`, `EveAdminExamDialogs`, `EveTestResultFragment`, `EveLeaderboardFragment`): auto-computes `General/OBC/EWS/SC/ST` cutoffs from live `leaderboard` + `users.category`; replaces inline manual cutoff inputs with optional override toggle.
  - Bilingual Exam Experience (`exams.ts`, `telegramMiniApp.ts`, `EveExamTestsFragment`, `EveTestPlayerFragment`, `EveTestResultFragment`): defaults new exams to `"bilingual"`, adds pre-test language selector + persisted pref & instant `EN ↔ HI` pills in Player & Solutions.
  - Bulk Animated Sticker Fix (`EveAdminExamDetailFragment`, `EveAdminGeneratedTestsFragment`, `EveAdminDialogUi`): handles empty PNG fallback bytes via `bulkSetExamTestsAvatarEmoji` / `setGeneratedTestAvatarEmoji`.
- **`4-WORKSTREAM UI & MAINTENANCE POLISH PASS`**:
  - WS1 (`EveTestPlayerFragment`): `key_color_green` selection, `dp(22)` pill footer (`Save & Next`/`Submit`), yellow `Marked` (no purple), clean ActionBar & progressive strip.
  - WS2 (`EveLeaderboardFragment`, `EveAdminLeaderboardThemeFragment`, `VectorAvatarThumbDrawable`): `128dp` Hero & `56dp`/`46dp` Top-3 transparent icons; 0 student avatars & ripples.
  - WS3 (`EveMaintenanceFragment`, `EveAdminConfigSubScreens`, `adminConfig.ts`, `appConfig.ts`): `144dp` borderless visual, bold black `tnum` timer, 5 `maintenanceTimerStyle` presets.
  - WS4 (Audit): `0` files safely deletable (`OBS-25` logs `media/EvePack*.java` covered only by `EveEmojiStickerPackLibraryTest`).
  - CI [48218983408](https://github.com/vishu762701/eve-app/actions/runs/48218983408) (`b288164a`) & [48219849908](https://github.com/vishu762701/eve-app/actions/runs/48219849908) (`806c965c`)
    failed `JAVA_EVE` compile; [48220666147](https://github.com/vishu762701/eve-app/actions/runs/48220666147) (`92202f65`) failed
    `EveStudentExamExecutionTest:809` (149/150); fixed locally.

## C. Deployment & Archive Policy
- Secrets required in Cloudflare/Actions: `OWNER_EMAILS`, AI keys, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, webhook secrets, `DIAGNOSTIC_KEY`.
- Full history before Mission R1: [EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).

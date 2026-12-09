# EVE Project State

## Current Work Position
**4-WORKSTREAM UI & MAINTENANCE POLISH PASS READY FOR CI.**
Polished `EveTestPlayerFragment` (green selection, pill `Save & Next`/`Submit`, yellow `Marked`, progressive strip),
Leaderboard (128dp transparent Hero/Podium, 0 student avatars/ripples), Maintenance (144dp visual, 5 timer styles) & Dead-File Audit.

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Upstream Telegram: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`),
  AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage`.
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev (D1 `0001`–`0050`; deployed `47801340712` on `e0d7fe9a`).

## B. Recent Missions (max 6 lines each; older in docs/archive/EVE_PROJECT_STATE_ARCHIVE.md)
- **`MISSION R3: LEFTOVER & STALE DOCS CLEANUP` DONE** (`bfd77527`..`ace2f188`):
  - R3a (`bfd77527`, CI [47770766388](https://github.com/vishu762701/eve-app/actions/runs/47770766388), `72,920,480` B, 16m56s): removed dead `buildSrc` TL codegen & unused deps.
  - R3b (`136af4fd`, CI [47773267247](https://github.com/vishu762701/eve-app/actions/runs/47773267247), `72,920,480` B, 18m46s):
    removed `HA_*`/`standalone` branches, `AndroidManifest_standalone.xml`, `proguard-rules.pro:15`.
  - R3c (`ace2f188`, CI [47776055914](https://github.com/vishu762701/eve-app/actions/runs/47776055914), `72,920,480` B, 20m01s): updated `android/README.md`, `THIRD_PARTY_NOTICES.md` & archive header.
- **`MISSION C1` DONE** (`b8ec9b8b`..`e0d7fe9a`, docs CI [47798585248](https://github.com/vishu762701/eve-app/actions/runs/47798585248)):
  - Pre-C1 (`b8ec9b8b`, CI [47785216790](https://github.com/vishu762701/eve-app/actions/runs/47785216790), `72,921,760` B): cleaned `EveTelegramSessionManager` & `EveVirtualPeerRegistry`.
  - C1a (`b0bf540a`, CI [47787495845](https://github.com/vishu762701/eve-app/actions/runs/47787495845), `72,921,760` B): cut `rooms.ts` mute `CREATE TABLE`; added no-DDL mute/unmute test.
  - C1b (`4b9a650f`, CI [47791263461](https://github.com/vishu762701/eve-app/actions/runs/47791263461), `72,921,095` B): removed dead `storyHint` fields/branches in `DialogsActivity`.
  - C1c (`df64e567`, CI [47794315245](https://github.com/vishu762701/eve-app/actions/runs/47794315245), `72,921,095` B): fixed 2 `ChatActivity` indents.
  - C1d audit: 16 runtime `ALTER TABLE`/`CREATE UNIQUE INDEX` left in `auth.ts`/`exams.ts`/`adminConfig.ts` (all covered by `0007`–`0046`).
- **`MISSION C2: MIGRATION-ONLY BACKEND, TEST FIX & RULES` DONE** (`dd1cc200`..`1d7b2cbd`, CI [47802930047](https://github.com/vishu762701/eve-app/actions/runs/47802930047) `72,922,368` B):
  - C2a (`dd1cc200`): removed all 16 redundant runtime DDLs in `auth.ts`, `exams.ts`, `adminConfig.ts` (`461/461` backend tests pass).
  - C2b (`6da91977`): drained `ioExecutor` + `CountDownLatch` on `MODE_DEFAULT` in `EveVirtualRoomsPhaseATest` before `MODE_SCHEDULED`.
  - C2c (`d8f4a97e`): cut unused `List`, `SparseArray` imports & 2-arg `mapStickerMedia` (`0` callers).
  - C2d audit: `EveVirtualPeerRegistry` before vs after `b8ec9b8b` has identical admin & student flags (`creator`, rights, bans).
  - C2e (`9bced62e`) + docs `1d7b2cbd`: added `END OF PROMPT`, no-unrequested-refactor & batch-push rules (`AGENTS.md`, `GEMINI.md`).
- **`MISSION C3` DONE** (`1c4ee2a2`..`24feb5d1`, CI [47809452565](https://github.com/vishu762701/eve-app/actions/runs/47809452565) `72,922,368` B):
  - C3a (`1c4ee2a2`): cut 14 migration-covered probes (`exams`, `generatedTests`, `broadcasts`, `reports`, `telegramMiniApp`, `generation`); kept 7 (`adminUsers`/`legacy` tests).
  - C3b (`2d01926e`): added `drainVirtualTransportIoExecutor()` in `EveVirtualRoomsPhaseATest` `@After tearDown()`.
  - C3c (`78346999`) + `24feb5d1`: seeded `docs/OBSERVATIONS.md`; added 1–3 line upstream hook & observation rules in `AGENTS.md`.
  - C3d/C3e audits: `46` `ui/eve/*` zero-ref items, `0` unmatched Android HTTP calls; `setup-gradle@v4` heap log & absent `release.keystore`.
- **`MISSION C4: EVE DEAD CODE CLEANUP & OBSERVATIONS` COMMITTED** (`a87e162d`..`2b80027b`):
  - C4a (`a87e162d`): cut 34 dead items + `ALL_SECTIONS`/`walkDir`/`deleteChildren` + 7 cascade imports (`384` lines); kept 3 live types (`StringConsumer`, `AssetFetcher`, `ProgressListener`).
  - C4b confirm: kept all 9 owner-decision symbols untouched (`EveAuthManager`, `EveExamRepository`, `EveVirtualPeerRegistry`).
  - C4c (`2b80027b`): closed `OBS-10`, added `OBS-12`..`OBS-20` (`open - owner decision`) & `OBS-21` in `docs/OBSERVATIONS.md`; synced state.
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

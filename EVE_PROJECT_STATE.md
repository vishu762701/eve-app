# EVE Project State

## Current Work Position
**MISSION R3 (LEFTOVER & STALE DOCS CLEANUP) COMPLETE.** Cleaned `buildSrc` dead TL codegen,
unused HockeyApp/standalone Gradle branches, `AndroidManifest_standalone.xml`, `proguard-rules.pro:15`,
`android/README.md`, `THIRD_PARTY_NOTICES.md` dead refs, and archive header (0 app behavior change).

## A. Project Identity
- Repo: https://github.com/vishu762701/eve-app (`main`). Upstream Telegram: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `:TMessagesProj_App:assembleAfatDebug`, Java 8 (no `.kt`),
  AGP `8.13.2`, Gradle `8.13`, `compileSdk`/`targetSdk` `36`, `minSdk` `23`, NDK `27.2.12479018`.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`) + `AssetStorage`.
- Live Worker: https://eve-backend.anyqueairdrop.workers.dev (D1 `0001`–`0050` deployed via `47755432425`).

## B. Recent Missions (max 6 lines each; older in docs/archive/EVE_PROJECT_STATE_ARCHIVE.md)
- **`5-PHASE ANNOUNCEMENTS POLISH & 0ms ENGINE` DONE** (`e30ba2f6`..`8360297b`):
  - CI [47751891357](https://github.com/vishu762701/eve-app/actions/runs/47751891357) (`72,920,480` B);
    Worker [47755432425](https://github.com/vishu762701/eve-app/actions/runs/47755432425).
  - Disabled `DialogsActivity` `storyHint`; deleted 2 dead media fragments; removed views/author header.
  - Hid student bottom pill; added student `⋮` `Mute`/`Search` (`0050`, `/mute`, `fcmPush.ts`); cut Boost.
  - Fixed `(created_at, id)` order, sticker `TL_document`, L/R alignment, `Hide Date Stamps`, Theme/Wallpaper.
  - Added `Clear Chat` (`DELETE /messages`), `id==1` delete/edit fix, `0ms` optimistic send/delete & token cache.
- **`MISSION R1: RULEBOOK & DEAD-FILE CLEANUP` DONE** (`4f1e50eb`..`c012ce35`):
  - CI [47756274344](https://github.com/vishu762701/eve-app/actions/runs/47756274344) (`72,920,480` B).
  - Synced `AGENTS.md`, `BUILD_FAILURE_RULES.md`, `backend/AGENTS.md`, `GEMINI.md`, `EVE_PROJECT_STATE.md`.
  - Archived pre-R1 ledger in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`; deleted 13 dead pre-`T0` files.
- **`MISSION R2: DEAD ANDROID MODULES & TOOLING CLEANUP` DONE** (`9fae80b9`..`da3f093f`):
  - R2a (`9fae80b9`, CI [47759510798](https://github.com/vishu762701/eve-app/actions/runs/47759510798), `72,920,480` B):
    deleted `TMessagesProj_AppHuawei`, `TMessagesProj_AppHockeyApp`, `TMessagesProj_AppStandalone`.
  - R2b (`fec11454`, CI [47761668898](https://github.com/vishu762701/eve-app/actions/runs/47761668898), `72,920,480` B):
    deleted `android/Tools/`, `android/Dockerfile`, `android/apkdiff.py`, `android/apkfrombundle.py`.
  - R2c (`da3f093f`, CI [47764317210](https://github.com/vishu762701/eve-app/actions/runs/47764317210), `72,920,480` B):
    deleted `TMessagesProj_AppTests/` (`tlscheme/` + `TlGen_*`) & unhooked `android/settings.gradle` (~62.89 MB).
- **`MISSION R3: LEFTOVER & STALE DOCS CLEANUP` DONE** (`bfd77527`..`ace2f188`):
  - R3a (`bfd77527`, CI [47770766388](https://github.com/vishu762701/eve-app/actions/runs/47770766388), `72,920,480` B, 16m56s): removed dead `buildSrc` TL codegen & unused deps.
  - R3b (`136af4fd`, CI [47773267247](https://github.com/vishu762701/eve-app/actions/runs/47773267247), `72,920,480` B, 18m46s):
    removed `HA_*`/`standalone` branches, `AndroidManifest_standalone.xml`, `proguard-rules.pro:15`.
  - R3c (`ace2f188`, CI [47776055914](https://github.com/vishu762701/eve-app/actions/runs/47776055914), `72,920,480` B, 20m01s): updated `android/README.md`, `THIRD_PARTY_NOTICES.md` & archive header.

## C. Deployment & Archive Policy
- Secrets required in Cloudflare/Actions: `OWNER_EMAILS`, AI keys, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, webhook secrets, `DIAGNOSTIC_KEY`.
- Full history before Mission R1: [EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).

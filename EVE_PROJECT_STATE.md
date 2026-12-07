# EVE Project State

## Current Work Position
**MISSION R1 (RULEBOOK & DEAD-FILE CLEANUP) COMPLETE.** Synced `AGENTS.md`, `BUILD_FAILURE_RULES.md`,
`backend/AGENTS.md`, `GEMINI.md`, `HANDOFF.md`, and this state file to repo truth (`android/` Java 8 +
`backend/` Worker/D1), compressed history to `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`, and deleted
13 unreferenced pre-`T0` root/script/workflow files without touching `android/` or `backend/src/`.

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
- **`MISSION R1: RULEBOOK & DEAD-FILE CLEANUP` CURRENT**:
  - Rewrote `AGENTS.md` (`<=60` lines), `BUILD_FAILURE_RULES.md`, `backend/AGENTS.md` (1 line), `GEMINI.md`.
  - Compressed `EVE_PROJECT_STATE.md` (`<=12KB`, lines `<=200` chars) & `HANDOFF.md` (`<=30` lines).
  - Archived pre-R1 mission ledger with SHAs & CI URLs in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`.
  - Deleted 13 unreferenced pre-`T0` root/script/workflow files & cleaned `.gitignore` (0 code edits).

## C. Deployment & Archive Policy
- Secrets required in Cloudflare/Actions: `OWNER_EMAILS`, AI keys, `TELEGRAM_BOT_TOKEN`,
  `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, webhook secrets, `DIAGNOSTIC_KEY`.
- Full history before Mission R1: [EVE_PROJECT_STATE_ARCHIVE.md](docs/archive/EVE_PROJECT_STATE_ARCHIVE.md).

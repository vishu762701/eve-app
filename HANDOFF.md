# EVE App Handoff (Authoritative Android Base = `android/`)
- Branch: `main` (sequential one-commit-per-task workflow `T0 -> T7`, green CI verified after each commit).
- Authoritative paths: `android/` (`:TMessagesProj_App:assembleAfatDebug`, `android/TMessagesProj/config/eve-debug.keystore`) and `backend/` (Cloudflare Worker + D1). Legacy `app/` and unused `functions/`/`firestore.*` removed.
- Completed in current Admin Mastery series:
  - `T0` (`46673748`, `fb4fc641`, CI [run 46251955354](https://github.com/vishu762701/eve-app/actions/runs/46251955354)): end-to-end animated emoji/sticker DPs (`tg_anim:`, `tg_anim_st:`), blank white avatar fallback, Robolectric Google Maven mirror offline cache.
  - `T1a` (`184d9db8`, CI [run 46253240113](https://github.com/vishu762701/eve-app/actions/runs/46253240113)): moved `eve-debug.keystore` to `android/TMessagesProj/config/eve-debug.keystore`.
  - `T1b` (current commit): removed legacy `app/`, unused `functions/` & `firestore.*`, `firebase-functions` CI job, unused `EveDebugDiagnosticsFragment.java`; archived pre-T0 history into `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`.
- Next: Confirm T1b CI green -> execute `T2` (backend `OWNER_EMAILS`, dashboard pagination/codes, split `admin.ts`, unified admin error contract).

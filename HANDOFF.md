# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Workflow**: `main`, Admin Mastery series `T0 -> T7` implemented with one-commit-per-task + green CI verification.
- **Completed (`T0 -> T6`)**:
  - `T0` (`46673748`, `fb4fc641`, CI `46251955354`): End-to-end animated emoji/sticker DPs (`tg_anim:`, `tg_anim_st:`), blank white fallback guard, Robolectric Google Maven cache.
  - `T1a`–`T1b` (`184d9db8`, `2ce9dc94`, CI `46253240113` / `46254687989`): Keystore moved to `android/TMessagesProj/config/`; legacy `app/`, `functions/`, `firestore.*`, `EveDebugDiagnosticsFragment` deleted.
  - `T2`–`T3` (`12ed39e9`, `2d91eb40`, `883b561f`, CI `46258092565` / `46263588641`, Worker `46266847016`): `OWNER_EMAILS` auth, split `routes/admin/*`, unified error envelope, `EveErrorReporter`, empty-catch cleanup, `StickerEmptyView` error states.
  - `T4`–`T5` (`79532d33`, `354048e9`, `168d0e2c`, CI `46269910852` / `46272737717`): 5-card Admin Dashboard, single Maintenance Mode editor, Exam Picker, domain-split Admin repos/models/dialogs/chrome, Telegram UI polish.
  - `T6` (`5ecfaf43`, `be6e650d`, CI `46276462269`): 10 Telegram-native Admin features + D1 migration `0039_admin_mastery_t6.sql` + Worker routes.
- **`T7` (current commit)**: Backend tests (`npm run build && npm test`), Android JVM tests (`EveAdminMasteryT7Test`, `EveAdminChromeT7Test`), `verify_admin_ui_purity` CI guard in `.github/scripts/verify_telegram_port.py`, updated state docs.
- **Next for Owner**:
  1. Confirm T7 CI green & download `Eve-debug-apk` artifact.
  2. Apply D1 migrations (`0039_admin_mastery_t6.sql`) and verify Cloudflare Worker secrets (`OWNER_EMAILS`, `GEMINI_API_KEY`, `TELEGRAM_BOT_TOKEN`, etc.), then deploy Worker.
  3. Install `Eve-debug-apk` on phone and check animated emoji/sticker DPs + new T6 Admin screens (`UNVERIFIED` on device).

# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, Mission 1 of 6 (Leaderboard Appearance Crash Fix + Full Admin Audit + 6-Package UI Verifier Hardening), building on `ef048f28` (4-Phase Telegram Announcements, Icon Popups, Fancy Leaderboard; Worker/D1 `0001`–`0046` deployed via run `46797544968`).
- **Mission 1 — Leaderboard Crash Fix (`EveAdminLeaderboardThemeFragment` + `EveAdminUiChrome`)**:
  - Fixed missing `BaseFragment` SimpleActionBar/Glass/Admin-gate contract (`onFragmentCreate`, `useSimpleActionBar`, `useFadeDrawableForActionBar`, `getListViewForSimpleGlass`, `isSupportEdgeToEdge`, `drawEdgeNavigationBar`), missing `addTopSpace`, duplicate `UItem.asCustom` IDs (`id=0`), per-exam inheritance fallback bug (was copying global cache when `exam.leaderboardTheme == null`), and `EveAdminUiChrome.setup` null `fragment.getContext()` NPE when `getParentActivity() == null`.
  - Added Robolectric regression test `EveAdminLeaderboardThemeTest` (global & per-exam lifecycle + chrome contract + inheritance).
- **Mission 1 — Full Admin Audit Fixes**:
  - Added `onBackPressed` unsaved-changes discard guards to `EveAdminRoleEditFragment`, `EveAdminFlaggedQuestionFixFragment`, `EveAdminPollCreateFragment`.
  - Switched raw `presentFragment` calls to `EveAdminUiChrome.safePresentFragment` in `EveAdminExamDetailFragment`, `EveAdminControlCenterActivity`, `EveAdminInsightsAndSystemFragment`, `EveAdminContentAndCommsFragment`.
  - Cleaned `EveAdminControlCenterActivity` (`Health & Incidents Board` moved from `Quality` to `System`, removed duplicate `pendingReports` badge on `Moderation Inbox`, RBAC-filtered global module search, consistent `"Exams"` title) + added `FlickerLoadingView`/`showErrorState` retry to `EveAdminInsightsAndSystemFragment`.
- **Mission 1 — Verifier Hardening (`verify_telegram_port.py` + `PORT_MANIFEST.json`)**:
  - Extended UI purity scanner to all 6 `org/telegram/ui/eve/` packages (`admin`, `exams`, `auth`, `polls`, `media`, `premium`) + recorded exact debt-ratchet baseline (`GradientDrawable`: `82`, `0xFF...`: `66`, custom `View`/`LinearLayout`/`FrameLayout`: `51`, legacy `ProgressBar` files: `2`). Added 3 verifier unit tests (`35/35 OK`).
- **Next for Owner**:
  1. Confirm Mission 1 single GitHub Actions `Build Eve APK` CI run green & install `Eve-debug-apk`.
  2. Verify `"Leaderboard Appearance"` (Global & Per-Exam), Admin editors/search, and zero crash in logcat on physical device (`UNVERIFIED` on device).

# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, consolidated 5-Phase Deep-Fix push (`Dump Canvas` removal, per-account Gmail isolation, DP animation loop/switch fixes, Telegram-exact Announcements + clipping + ghost stack fix, bulk mock-test DP apply).
- **Phase 1 — Dump Canvas Removal**:
  - Removed user-visible `"Dump Canvas"` items from `MainTabsActivity` account switcher popup and `ChatActivity` header submenu (`id == 888`).
- **Phase 2 — Official `Add Account` + Strict Per-Account Gmail Isolation**:
  - Added per-Telegram-UID Gmail binding (`tg_uid_<tgUserId>_bound_email`) in `EveTelegramSessionManager`; stopped auto-binding Admin Gmail on 2nd Telegram phone login or account switch (`EveAuthManager.onActiveTelegramAccountChanged`).
  - Added stuck Test DC recovery in `LoginActivity`, guarded `switchToAccount` on slot 0, forced Google account chooser on sign-in (`GoogleSignInClient.signOut()`), fixed `SettingsActivity` account info & logout binding cleanup, and bound `GlassTabView` avatar `ImageReceiver` to `currentAccount`.
- **Phase 3 — DP Animation Loop & Split-Row `Animate DP` Toggle**:
  - Preserved `-1` infinite repeat count (`PLAYBACK_LOOP`) across `AnimatedEmojiDrawable`, `VectorAvatarThumbDrawable`, `DialogCell`, and `EveAdminAvatarChrome`; prevented `update()`/`bindExamAvatar()` from recreating/restarting already-running loops.
  - Converted all `Animate DP` rows in `EveAdminExamDetailFragment`, `EveAdminGeneratedTestsFragment`, and `EveAdminBroadcastsFragment` to Telegram `NotificationsCheckCell` split rows (`dp(76)` right switch vs left playback picker).
- **Phase 4 — Built-in Announcements Channel, Giant DP Clip (`703.jpg`), Stacked Ghost Screens (`611.jpg`)**:
  - `EveAnnouncementsFragment`: removed `EditTextBoldCursor` grey underline (`setHideLine(true)`), added `R.raw.utyan_empty` duck empty state card, added admin composer Photo attachment (`0042_broadcast_media.sql` + `POST /api/broadcasts` & `GET /api/broadcasts/:id/media` + `ChannelPostBubbleView` image render), enforced student read-only lock.
  - Clipped `VectorAvatarThumbDrawable`, `EveAdminAvatarChrome`, `EveAdminUiChrome.attachAvatarActionBarHeader`, `ChatAvatarContainer`, and `ChatActivity` announcements header (`setClipToOutline(true)`, circular `ViewOutlineProvider`, canvas round clip path, student header click lock + `forceNoBottom`).
  - Fixed `611.jpg` stacked ghost screens: removed per-frame `glassEngine.invalidate()` from `EveAdminUiChrome.dispatchDraw`, added `safePresentFragment` debounce, `BaseFragment.finishFragment` re-entry guard, parent-hosted `safeFinishWithBulletin`, and `skipNextResumeReload`.
- **Phase 5 — Bulk "Apply DP to All Mock Tests"**:
  - Added `GET`/`POST /api/exams/:id/tests/avatar` (`manage_exams`) + `EXAM_TESTS_BULK_AVATAR_UPDATED` audit log + UI actions in `EveAdminExamDetailFragment` & single-exam `EveAdminGeneratedTestsFragment`.
- **Next for Owner**:
  1. Confirm single GitHub Actions CI run green & download `Eve-debug-apk`.
  2. Deploy updated `backend/` Worker & apply `0042_broadcast_media.sql` (`npx wrangler d1 migrations apply eve-database --remote`).
  3. Run on-device Phone Test Checklist (`UNVERIFIED` on physical device).

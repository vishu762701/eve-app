# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, consolidated 5-Phase Push (Bulk Mock Test DP Playback, Telegram-exact Announcements + Sticker Fix, Scheduled `auto_gen_count`, Remove `Test Backend` & `Announcements & Polls` Exam Overflow Item).
- **Phase 1 — Bulk Mock Tests DP Animation Playback Control**:
  - Backend: `POST /api/exams/:id/tests/avatar` supports standalone `playbackMode` (`loop | 1x | 2x | 3x | off`) updating `tg_anim:`/`tg_anim_st:` descriptors on `generated_tests WHERE exam_id = ?`, writes audit log, purges `/api/exams` & `/api/generated-tests`.
  - Android: `EveAdminExamsRepository`, `EveAdminDialogUi` (`"Set DP Animation Playback (All Tests)"`), and single-exam `EveAdminGeneratedTestsFragment` menu (`"DP Animation for All Tests"`).
- **Phase 2 — Built-in Announcements = Native Telegram Channel UX + Sticker Fix**:
  - Fixed invisible stickers (`ChannelPostBubbleView` + `sendStickerPost` + `0043_broadcast_sticker_metadata.sql` + `broadcasts.ts`): persists `stickerSetId`/`stickerSetAccessHash`/`stickerMimeType`, uses `EveAnimatedEmojiHelper.resolveActiveMtprotoAccount()`, `setAllowLoadingOnAttachedOnly(false)`, `MediaDataController.getStickerSet` + `DocumentFetcher` fallback, and emoji fallback view.
  - Added `TAG_NOT_SECTION` on `ChannelPostBubbleView` & `EveTelegramPollCardView` (no divider lines), big floating emoji mode (`1-3` standalone emojis via `countStandaloneEmojis`), crisp incoming bubbles, `setStackFromEnd(true)` bottom-stacked list, and soft-elevated glass composer pill.
- **Phase 3 — Back-to-Back Test Count per Scheduled Run (`auto_gen_count`)**:
  - Migration `0044_exam_auto_gen_count.sql` + `exams.ts` (`1..10` validation) + `scheduledTestGeneration.ts` sequential loop with unique `scheduled:<id>:<date>:<i>` keys and isolated per-run `try/catch`.
  - Android: `EveAdminExamDetailFragment` `"Tests per Run"` `TextSettingsCell` + `AlertDialog` picker (`1..5`, `Custom 1-10`).
- **Phase 4 — Remove `Test Backend` & Exam 3-Dot `Announcements & Polls`**:
  - Removed `testBackendCheckBox` UI from `LoginActivity` and `SUB_ANNOUNCEMENTS` from `EveSubExamsFragment` & `EveExamTestsFragment`.
- **Phase 5 — Verification & Single Push**:
  - Local `backend` (`npm run build && npm test`: 441/441 pass), Python CI suite (32/32 OK), `verify_admin_ui_purity('.')` (0 errors). Android `:TMessagesProj:testDebugUnitTest` + `:TMessagesProj_App:assembleAfatDebug` run on GitHub Actions CI.
- **Next for Owner**:
  1. Confirm single GitHub Actions CI run green & download `Eve-debug-apk`.
  2. Apply D1 migrations `0043_broadcast_sticker_metadata.sql` & `0044_exam_auto_gen_count.sql` (`npx wrangler d1 migrations apply eve-database --remote`) and deploy `backend/` Worker.
  3. Run on-device Phone Test Checklist (`UNVERIFIED` on physical device).

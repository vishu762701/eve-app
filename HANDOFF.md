# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Workflow**: `main`, consolidated single-push release covering Phases 1–7 (`Android` UI/MTProto/Playback polish + `backend/` Bot fallback & `preserveAvatarUrl`).
- **Completed (`T0 -> T7` + Phases 1–7)**:
  - `T0`–`T6`: Animated emoji/sticker DPs, keystore migration, hardened Worker auth/routes, 5-card Admin Center, Telegram UI polish, Review Queue, Scheduled Broadcasts, Moderation Inbox, Incidents Board.
  - **Phases 1–4**: Removed blue unread counters on Exams tab (`EveExamDialogsMapper`, `EveSubExamsFragment`); native Telegram `AlertDialog.Builder` on `EveExamTestsFragment` + unified 48dp sheet CTAs in `EveAdminDialogUi`; fixed `SheetHost` & sticker picker `setAllowNestedScroll` NPE + empty-title animated-emoji broadcast payload defaults; suppressed `0`/`4xx` remote `NonFatalError` noise in `EveErrorReporter`.
  - **Phases 5–7**: Auto-routed immediate Admin broadcasts to linked Telegram channel via `SendMessagesHelper` (`dispatchedToTelegram` + Bot API fallback); `eve_announcements_override` pill header in `ChatActivity` & `SimpleActionBar` floating glass pill in `EveAnnouncementsFragment`; per-item `Animate DP` & `Animation Playback` (`loop`/`off`/`1x`/`2x`/`3x`) in descriptor, `VectorAvatarThumbDrawable`, `AnimatedEmojiDrawable`, `DialogCell`, & Admin UI; exam-first Mock Tests directory in `EveAdminGeneratedTestsFragment`.
- **Next for Owner**:
  1. Confirm single GitHub Actions CI run green (`Telegram Port Integrity`, `backend`, `Build New Android App`) & download `Eve-debug-apk`.
  2. Deploy updated `backend/` Cloudflare Worker (`dispatchedToTelegram` + Bot API fallback & `preserveAvatarUrl` avatar endpoints).
  3. Install `Eve-debug-apk` on phone and verify all 8 UI/MTProto/DP playback checks (`UNVERIFIED` on device).

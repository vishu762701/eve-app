# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, Consolidated 4-Phase Upgrade (Telegram Announcements + Reactions/Pin/`ThanosEffect`, Icon Popups & Launch Order, Customizable Fancy Leaderboard + Edge Cache).
- **Phase 1 — Built-in Announcements = Telegram Channel UX + Reactions/Pin/`ThanosEffect`**:
  - Backend: `0045_broadcast_reactions_and_pin.sql` (`notifications.is_pinned`, `broadcast_reactions` table), `GET/PUT /:id` (admin sent text edit), `POST /:id/pin`, `POST /:id/react`, plus `broadcast_reactions_pin_edit.test.mjs`.
  - Android: `EveAnnouncementsFragment` + `EveTelegramPollCardView` + `EveExamModels` + `EveExamRepository` + `EveAdminContentRepository` — hides timestamps & `authorView`, outgoing right (Admin) vs incoming left (Student) Telegram bubbles/`160dp` stickers/`96dp`/`64dp` emojis, single-tap blurred `ItemOptions` with 7 quick reactions + reaction pills + Copy/Share/Edit/Pin+PinnedBanner/Delete (`ThanosEffect` particle vanish), polished glass bottom pill.
- **Phase 2 — Telegram-Exact Icon Popups & Launch Order**:
  - `EveExamTestsFragment.openTestLaunchDialog` upgraded to native `BottomSheet` with concise metadata (`"N Questions • M Min • -X Negative"` / `"No Negative"` + bold green `"✓ Best Score"`) and exact order (`Start Test`/`Retake Test` blue -> `Leaderboard` -> `Cancel` red).
  - Converted `EveAdminGeneratedTestsFragment` and ALL `.setItems(...)` menus in `org/telegram/ui/eve/` to icon-based `BottomSheet` via `EveAdminDialogUi.showIconActionSheet`.
- **Phase 3 — Admin-Customizable Fancy Leaderboard + Caching**:
  - Backend: `0046_leaderboard_theme.sql`, `appConfig.ts`, `adminConfig.ts` (`PUT /config`, `PUT /app-config`, `POST /leaderboard-theme` with `applyToAllExams`), `exams.ts` (`PUT /:id`, `PUT /:id/leaderboard-theme` with `resetToGlobal`), `leaderboard.ts` (per-exam vs global theme resolution + Edge Cache purge), `leaderboard_theme.test.mjs`.
  - Android: `EveAdminLeaderboardThemeFragment` (live preview + 4 animated slots via Avatar Constructor / `EditTextEmoji`, Global from `EveAdminControlCenterActivity` + Per-Exam from `EveAdminExamDetailFragment`), `EveLeaderboardFragment` (`88dp` Hero + Gold/Silver/Bronze Top-3 Podium + #4+ rows + 0ms SWR cache).
- **Phase 4 — Verification**:
  - Local `backend` (`npm run build && npm test`): **443/443 pass**; Python `.github/scripts` tests: **32/32 OK**; `verify_admin_ui_purity('.')`: **0 errors**; Android JVM tests & APK build run on single GitHub Actions CI run.
- **Next for Owner**:
  1. Confirm GitHub Actions CI run green & install `Eve-debug-apk`.
  2. Apply D1 migrations (`0045_broadcast_reactions_and_pin.sql`, `0046_leaderboard_theme.sql`) remotely (`npx wrangler d1 migrations apply eve-database --remote`) & deploy `backend/` Worker.
  3. Verify Announcements, Popups, and Leaderboard Customization on physical device (`UNVERIFIED` locally).

# EVE Engineering Observations (Out-of-Scope Issues Noticed)

- `backend/src/routes/telegramMiniApp.ts:300` and `backend/src/routes/banners.ts:1380`: Banner creation & ordering also exist inside Telegram Mini App endpoints; Pack 3 filtered `deleted_at IS NULL` and used soft-delete there, while full Mini App UI editors for `sticker_wish` / `countdown` fields remain out-of-scope unless requested later.
- `android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveTestPlayerFragment.java`: Pre-existing timed exam player state uses static `hasActiveAttemptInProgress()`; process-death mid-test is restored from `EveStorage`, which could be checked similarly if startup popups ever trigger after process recreation.
- `backend/test/support/sqliteD1.mjs`: Pre-existing `admin_guards.test.mjs` prints expected `Error: no such table: admin_audit_log` during its negative missing-table atomic-rollback test (passes cleanly, noisy stderr).

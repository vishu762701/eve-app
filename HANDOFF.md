# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, Mission 3 of 6 — Requirement 1 (Phase A): Announcements = Original Telegram `ChatActivity` on EVE Virtual Peers (100% EVE Backend), following Mission 2 `7abf382e`.
- **Phase 1 — Backend EVE Rooms Engine (`backend/`)**:
  - Added `0047_eve_rooms_phase_a.sql` (`eve_rooms`, `eve_room_messages`, `eve_room_reactions`, `eve_room_poll_votes`, `eve_room_read_state`, `eve_room_events`, seeded `'announcements'` room).
  - Created `backend/src/routes/rooms.ts` (`/api/rooms`, `/messages`, `/events?after=...`, `/media` upload + public `Range` 206 proxy, `PUT`/`DELETE`, `/pin`, `/react`, `/vote`, `/read`), `backend/src/util/fcmPush.ts` (non-blocking FCM HTTP v1 hook), cron promotion in `scheduledTestGeneration.ts`, and removed `dispatchedToTelegram` + Bot API channel forwarding from `broadcasts.ts`.
  - Backend build (`tsc --noEmit`) & `448/448` unit tests (including `rooms_phase_a.test.mjs`) pass.
- **Phase 2 & 3 — Android Virtual Peer Layer (`org.telegram.ui.eve.rooms.*`)**:
  - Created `EveVirtualPeerRegistry` (`900_000_000_001L` read-only for students, post/edit/delete/pin `TL_channel` rights for admins), `EveVirtualMessageMapper`, and `EveVirtualChatTransport` (SWR + 4s lifecycle-bound delta poller).
  - Guarded virtual-peer hooks in `MessagesController`, `MediaDataController`, `SendMessagesHelper`, and `ChatActivity` (`Chats` tab untouched).
  - Routed `EveTelegramSessionManager.openAnnouncementsDestination` & `EveAdminBroadcastsFragment` to virtual `ChatActivity`; migrated `EveAdminPollsFragment` off `EveTelegramPollCardView`; deleted `EveAnnouncementsFragment.java`, `EveTelegramPollCardView.java`, `EveExamChannelUi.java` (`PORT_MANIFEST.json` debt burned down `65->47` `GradientDrawable`, `61->50` hex, `51->45` custom subclasses).
- **Next for Owner**:
  1. Run `deploy-worker.yml` (`confirm_production = true`, `preflight_only = false`) to apply D1 `0047_eve_rooms_phase_a.sql` & deploy Worker.
  2. Install `Eve-debug-apk` from the Mission 3 CI run and verify `ChatActivity` Announcements (student read-only vs admin compose, reactions, polls, pin, search, real Telegram `Chats` tab) on phone + logcat (`UNVERIFIED` on device).

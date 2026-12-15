# Observations Backlog (format: ID | file:line | one-line problem | status open/closed | mission)
OBS-01 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/rooms/EveVirtualChatTransport.java:394 | 6 repeated messagesDidLoad dispatch blocks (also 444,499,595,643,678) | open | C2
OBS-02 | android/TMessagesProj/proguard-rules.pro:68-70 | Stale com.huawei.* keep rules after TMessagesProj_AppHuawei removal | open | C1
OBS-03 | android/TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java:6323,6352 | Stale Tools/theme_*.sh comments after Tools/ deletion | open | R3
OBS-04 | docs/privacy-policy.html:37,40 | Still says Firestore & "do not run our own servers" despite Cloudflare Worker + D1 | open | R1
OBS-05 | .github/scripts/verify_telegram_port.py:311-326 | verify_repo_coverage() still scans deleted app/ paths (no-op on android/) | open | R1
OBS-06 | THIRD_PARTY_NOTICES.md:99-191 | Citations to retired docs/ provenance files absent from docs/ | open | R3
OBS-07 | .github/workflows/build.yml:29-252 | Node 20 deprecation notices on v4/v5 actions and Gradle max-heap-size daemon message | open | C2
OBS-08 | backend/src/routes/admin/adminUsers.ts:53,263 | Probes users.photo_url/avatar_url not in any migration + legacy user mocks | open | C3
OBS-09 | backend/src/routes/auth.ts:20,banners.ts:48,polls.ts:15,exams.ts:580,1031 | 5 schema probes retained only for legacy-schema backend tests | open | C3
OBS-10 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/* | C3d dead-code items (34+3 cascade cut in C4a, 3 live kept, 9 -> OBS-12..20) | closed | C4
OBS-11 | android/TMessagesProj_App/build.gradle:72-77 | release signingConfig points to absent android/TMessagesProj/config/release.keystore | open | C3
OBS-12 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/auth/EveAuthManager.java:327 | Unused signInWithEmail (legacy email auth) | open - owner decision | C4
OBS-13 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/auth/EveAuthManager.java:365 | Unused registerWithEmail (legacy email auth) | open - owner decision | C4
OBS-14 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/auth/EveAuthManager.java:418 | Unused sendPasswordReset (legacy email auth) | open - owner decision | C4
OBS-15 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamRepository.java:1038 | Unused reactToBroadcast client wrapper | open - owner decision | C4
OBS-16 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamRepository.java:1220 | Unused loadActivePolls client wrapper | open - owner decision | C4
OBS-17 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamRepository.java:1418 | Unused fetchMyPollVote client wrapper | open - owner decision | C4
OBS-18 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamRepository.java:1445 | Unused submitPollVote client wrapper | open - owner decision | C4
OBS-19 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamRepository.java:54 | Unused ExamTestsCallback interface (referenced at L523) | open - owner decision | C4
OBS-20 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/rooms/EveVirtualPeerRegistry.java:49 | Unused VIRTUAL_USER_ID_MAX range constant | open - owner decision | C4
OBS-21 | EveAdminConfig.java:185,198;EveAdminExamAnalytics:3;EmojiHelper:13;PackCache:7 | CacheStats class, 4 pre-existing unused imports, setSectionVisible unused | open | C4
OBS-22 | android/TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java:1885-1887 | Date-header tap dialog still uses "Hide Date Stamps" text outside 3-dot menu | open | Announcements Polish
OBS-23 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/rooms/EveVirtualChatTransport.java:1910,1934 | upsertSwrMessage and removeSwrMessages duplicate SWR JSON rewrite logic alongside persistSwrState | open | Announcements Polish
OBS-24 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/rooms/EveVirtualPeerRegistry.java:732 | registerVirtualAnnouncementsChannel passes mutedUntil=0L instead of reading cached notification mute state | open | Announcements Parity
OBS-25 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/media/EvePack*.java | 5 media pack classes have 0 callers in src/main outside media/, retained because EveEmojiStickerPackLibraryTest tests them | open - owner decision | Polish Pass 4WS
OBS-26 | backend/src/util/appConfig.ts:468 | announcementChannelAvatarEmoji still capped at 128 chars while maintenanceAvatarEmoji/Pool allow 512 chars | open | Maintenance & Picker Polish
OBS-27 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminBroadcastsFragment.java:1030 | showBroadcastComposer still uses multi-field SheetHost bottom-sheet form instead of full-screen editor | open | Admin Native Parity
OBS-28 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminFeedbackFragment.java:383,448 | showMessageDetailDialog and showCreatePostDialog still use SheetHost bottom-sheet forms | open | Admin Native Parity
OBS-29 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminControlCenterActivity.java:283 | loadLiveAppConfig(true) fires /api/admin/app-config independently alongside refreshDashboard() on every open | open | 7-Fix Polish
OBS-30 | android/TMessagesProj/src/main/java/org/telegram/ui/Adapters/DialogsAdapter.java:168 | setHasStableIds(true) remains commented out while ItemInternal computes stableId | open | 7-Fix Polish
OBS-31 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminConfigSubScreens.java:44 | Unused Switch import remains in EveAdminConfigSubScreens | open | Admin Page 1 Overhaul
OBS-32 | android/TMessagesProj/src/main/AndroidManifest.xml:412 | NotificationImageProvider exists in messenger/ but has no <provider> manifest entry | open | Admin Page 1 Overhaul
OBS-33 | backend/src/mcp/mcpHandler.ts:51 | Legacy verifyMcpSecret export has 0 callers after verifyMcpAuth replaced it | open | Gemini MCP OAuth Fix
OBS-34 | backend/src/mcp/mcpOAuth.ts:1049-1079 | Browser consent POST failures (wrong Google account/unverified email) return JSON 401/403 instead of re-rendering HTML consent error | open | Gemini MCP OAuth Fix

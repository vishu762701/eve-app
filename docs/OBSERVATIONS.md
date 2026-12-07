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
OBS-10 | android/TMessagesProj/src/main/java/org/telegram/ui/eve/* | 46 zero-ref Java methods/consts/fields/helper interfaces found by C3d(1) audit | open | C3
OBS-11 | android/TMessagesProj_App/build.gradle:72-77 | release signingConfig points to absent android/TMessagesProj/config/release.keystore | open | C3

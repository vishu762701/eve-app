# EVE Project State

Verified-at: 79423ed

## Current Work Position
**PACK-22 COMPLETE (`b48bf6e`..`79423ed`) ON TOP OF PACK-21 (`1a8ef9c4`), PACK-20 (`3684c72`), PACK-19 (`2b6ce41`), & PACK-18 (`10c8098`).**
- `PACK-22` (`b48bf6e`..`79423ed`): Post-audit hardening (Files API, 4 gate bypasses, zero-`atob()`, room/rate cron, read-only diag, timing-safe key, allowlist, ARM-only APK, dead code).
- `PACK-21` (`3ed2527`..`1a8ef9c4`): Board syllabus adapters, multi-paper versioning (`0071`), daily round-robin freshness monitor & approval queue (`0072`), 20-exam suite.
- `PACK-20` (`f51695a`..`3684c72`): Blind `officialDocGate`, pre-AI deny-list, quarantine & recheck (`0070`), Tier-3 mirror fallback, coaching-PDF rejection, Android UI sync.
- `PACK-19` (`b8ce2e5`..`2b6ce41`): Official board registry, in-app WebView PDF catcher, 15 MB binary upload, Confirm Official PDF sheet, Robolectric capture tests.
- `PACK-18` (`95bc941`..`10c8098`): Permanent `official_documents` D1 vault (`0069`), 15 MB PDF limit, strict `verified_official`, Devanagari vault lookup.
- Next step: Verify `Build Eve APK` CI & Worker deploy for Pack 22, confirm ARM-only APK size drop, and smoke-test Packs 18–22 on device.

## A. Project Identity
- Repo: `https://github.com/vishu762701/eve-app` (`main`). Pinned Telegram upstream: `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `assembleAfatDebug`, ARM ABIs (`armeabi-v7a`, `arm64-v8a`), Java 8, AGP `8.13.2`, Gradle `8.13`, SDK `36`/`23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Firebase Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`) + D1 (`eve-database`, migrations `0001`–`0072`) + `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Worker Crons (`backend/wrangler.toml`): `30 3 * * *` (daily expiry + freshness monitor) and `*/5 * * * *` (room scheduler + expired `rate_limits` cleanup).
- Live Worker: `https://eve-backend.anyqueairdrop.workers.dev`.

## B. Recent Phases (Packs 15–22; earlier packs in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`)
- **Pack 22: Post-Audit Hardening, Gatekeeper Bypass Closure & APK Cleanup** (`b48bf6e`..`79423ed`):
  - R1 (`b48bf6e`): `officialDocGate.ts` uses `x-goog-api-key` header, single `uploadType=media`, bounded `ACTIVE` polling, `FAILED`/expired handling, and upload/poll cooldowns.
  - R2 (`da322fb`): Closed 4 bypasses (`telegramMiniApp.ts`, `telegramWebhook.ts`, `share-sub-exams`, `reassign`); replaced 20 MB `atob()` with `decodeBase64Bounded` + binary upload.
  - R3 (`5dcb2cf`): Wired `promoteDueScheduledRoomMessages` & `pruneExpiredRateLimits` in `index.ts` `scheduled()`; added `*/5 * * * *` cron in `wrangler.toml`.
  - R4 (`a416c40`): Made `/api/diag/d1` read-only, switched `DIAGNOSTIC_KEY` to `timingSafeEqualStrings`, restricted `.ac.in`/`.edu.in` hosts, replaced `gemini-2.5-pro` with `gemini-3.8-flash`.
  - R5 (`79423ed`): Dropped `x86`/`x86_64` ABIs; deleted `EveAdminPollsFragment.java`, `EvePackDetailBottomSheet.java`, `retiredAi.ts`, and 9 retired `410` AI routes.
- **Pack 21: Board Adapters, Versioning & Freshness Monitor** (`3ed2527`..`1a8ef9c4`):
  - Dedicated adapters (`officialBoardAdapters.ts`), migrations `0071` & `0072`, round-robin freshness monitor, admin approval queue, 20-exam acceptance suite.
- **Pack 20: Blind Official Document Gatekeeper & Mirror Fallback** (`f51695a`..`6b9be98`):
  - `officialDocGate.ts`, migration `0070`, pre-AI deny-list, Tier-3 mirror discovery (`officialMirrorDiscovery.ts`), `sbi.bank.in`/`nmc.org.in` allowlist, Android re-check UI.
- **Pack 19: In-App WebView Official Capture** (`b8ce2e5`..`2b6ce41`):
  - Official board registry, `EveOfficialPortalWebViewSheet`, 15 MB binary multipart upload, Confirm Official PDF sheet, `EvePack19OfficialCaptureTest`.
- **Pack 18: Permanent Official Documents Vault** (`95bc941`..`10c8098`):
  - Migration `0069_pack18_official_documents_vault.sql`, removed 30-day dedup TTL, 15 MB PDF limit, locked `verified_official` to `worker_fetch`, Devanagari lookup.
- **Packs 15–17: UI Flicker Fixes, Dedup & Geo-Block Discovery** (`27f7153`..`69b509c`):
  - Home DP disk cache, tab stacking & popup scrim polish, template v3/v4, single-flight SHA-256 vault dedup, deep `.gov.in` HTML-to-PDF discovery.
- **Packs 8–14 (prior baseline `8425d57e`)**:
  - Admin AI Copilot (`0066`/`0067`), Mistake Mastery (`0068`), Tutor Mode & offline tests, `EditTextEmoji` fixes, `ViewPagerFixed` tabs, `GOV-1` governance (`AGENTS.md` v3).

## C. Current Verification & Health Snapshot
- Backend `npm run build` (`tsc --noEmit`): PASS at `79423ed`.
- Backend `npm test`: **618/618 PASS** at `79423ed` (`pack22_hardening.test.mjs` + updated `pack20_official_doc_gate.test.mjs`).
- Governance (`verify_agent_governance.py`): 11/11 checks PASS; `.github/scripts` unittest: 58/58 PASS.
- `PORT_MANIFEST.json`: 1,850 tracked entries (removed `EveAdminPollsFragment.java` and `EvePackDetailBottomSheet.java`).
- Removed dead AI routes now return `404` (`retired_routes.test.cjs`, `system_repair.test.ts`, `speed_ai_telegram_control.test.mjs`).

## D. Deployment Secrets & Next for Owner
- Active Worker secrets (`deploy-worker.yml`): `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY`.
- Billing secrets: `PREMIUM_WEBHOOK_SECRET`, optional `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON`, `GOOGLE_PLAY_PACKAGE_NAME`, `GOOGLE_PLAY_RTDN_TOKEN`, Firebase/JWT/OAuth.
- **Next for Owner**: Verify `Build Eve APK` & `Deploy Eve Worker & Apply D1 Migrations` succeed for Pack 22, confirm APK size drop, and smoke-test Packs 18–22 on a real ARM device.

# EVE Project State

## Governance Consolidation Notes
- Consolidated the single canonical engineering rulebook in [AGENTS.md](AGENTS.md) (`EVE-01`–`EVE-09`), aligned minimal adapters (`CLAUDE.md` using `@AGENTS.md`, `GEMINI.md`, and `backend/AGENTS.md`), and removed active references to the deleted `BUILD_FAILURE_RULES.md` from `THIRD_PARTY_NOTICES.md` and `android/README.md`.
- Always verify current `HEAD`, `origin/main`, and workflow status dynamically with Git rather than assuming documentation notes reflect the latest commit.

## Historical `RESET-01` Snapshot
- Historical base-SHA: `ef7e207fbbf0d633a8a8cee3cce9090868064d58` (`main`, last Build CI green before `RESET-01`).
- Recent `main` work at that snapshot included Packs 18–22 (permanent `official_documents` D1 vault, in-app WebView PDF capture, blind `officialDocGate`, board adapters/versioning/freshness monitor, post-audit hardening, ARM-only APK) plus `PagerTabs` scroll-under-glass and Robolectric test fixes at `ef7e207f`.
- Rules & CI reset (`RESET-01`): replaced `AGENTS.md` with the minimal rulebook, pointed `GEMINI.md`, `CLAUDE.md`, and `backend/AGENTS.md` to it, replaced governance checks with `.github/scripts/verify_rules.py` (`ui_bans` + `secrets` at that time), kept `verify_telegram_port.py`, and cleaned docs (`docs/BACKLOG.md` renamed from `docs/OBSERVATIONS.md`).
- Full git history preserves earlier archived notes and pack details.

## Historical `RESET-01` Next Steps (Context)
- Verify CI stays green after `RESET-01`.
- Confirm ARM-only APK size and smoke-test Packs 18–22 and `PagerTabs` on a physical phone.
- Optionally update stale `BUILD_FAILURE_RULES.md` references in `THIRD_PARTY_NOTICES.md` and `android/README.md` (originally excluded from `RESET-01` scope; now addressed in the local governance update above).

## Identity & Toolchain
- Repo: `https://github.com/vishu762701/eve-app` (`main`).
- Upstream pin: `DrKLO/Telegram @ 21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- Android (`android/`): `com.eve.app`, `assembleAfatDebug`, ARM ABIs (`armeabi-v7a`, `arm64-v8a`), Java 8, AGP `8.13.2`, Gradle `8.13`, SDK `36`/`23`, NDK `27.2.12479018`.
- Firebase (`eve-mock-test`): Auth (Google Admin + Anonymous Student sync) and FCM push messaging.
- Backend (`backend/`): Cloudflare Worker (`eve-backend`), D1 (`eve-database`, migrations `0001`–`0072`), `AssetStorage` (`/mcp`, `/oauth/*`, REST APIs, Telegram Webhook & Mini App).
- Worker crons (`backend/wrangler.toml`): `30 3 * * *` (daily expiry + freshness monitor) and `*/5 * * * *` (room scheduler + expired `rate_limits` cleanup).
- Live Worker: `https://eve-backend.anyqueairdrop.workers.dev`.

## CI & Verification
- `.github/workflows/build.yml` runs verifier unit tests (`test_*.py`), `verify_telegram_port.py`, `verify_rules.py` (`ui_bans`, `secrets`, `telegram_ui_parity`), backend `npm run build && npm test`, Android JVM unit tests (`:TMessagesProj:testDebugUnitTest`), and `:TMessagesProj_App:assembleAfatDebug`.
- `.github/workflows/deploy-worker.yml` deploys the Worker and applies remote D1 migrations only on explicit manual dispatch.
- Unresolved out-of-scope observations live in [docs/BACKLOG.md](docs/BACKLOG.md).

## Worker Secrets (`deploy-worker.yml`)
- Core: `OWNER_EMAILS`, `EVE_MCP_SECRET`, `TELEGRAM_BOT_TOKEN`, `TELEGRAM_MEDIA_CHANNEL_ID`, `TELEGRAM_OWNER_ID`, `TELEGRAM_WEBHOOK_SECRET`, `DIAGNOSTIC_KEY`, `GEMINI_API_KEY` (`_1`–`_4`).
- Billing/auth: `PREMIUM_WEBHOOK_SECRET`, optional Play/Firebase/JWT/OAuth secrets.

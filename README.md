# Eve

Eve is a free mock test and exam prep Android app for Indian government and entrance exams.

## Architecture
- **android/**: Authoritative Android application (`android/TMessagesProj` + `android/TMessagesProj_App`, `com.eve.app`, official Telegram Java UI components + EVE modules) using Firebase project `eve-mock-test` (Auth & FCM) and Student/Admin Worker APIs.
- **backend/**: Cloudflare Worker API (`eve-backend`), D1 database (`eve-database`), and `AssetStorage` media storage.
- **EVE Remote MCP (`/mcp` + `/oauth/*`)**: Sole mock-test generation and upload pipeline (`eve_list_exams`, `eve_get_exam_generation_context`, `eve_upload_generated_test`) feeding the Admin Draft Review Queue, alongside manual Question Bank test assembly and Telegram Owner Mini App / Bot administration.

## CI Builds & Deploy
- GitHub Actions (`build.yml`) validates backend types & unit tests (`backend/`), Telegram port integrity (`.github/scripts/verify_telegram_port.py`), UI bans & secret scanning (`.github/scripts/verify_rules.py`), Android JVM unit tests (`:TMessagesProj:testDebugUnitTest`), and debug APK builds (`:TMessagesProj_App:assembleAfatDebug`), publishing the `Eve-debug-apk` artifact.
- Production Worker deployment & remote D1 migrations run only on explicit manual dispatch via `.github/workflows/deploy-worker.yml`.

## Rules & Guidelines
See [AGENTS.md](AGENTS.md) for project rules, [EVE_PROJECT_STATE.md](EVE_PROJECT_STATE.md) for current state, and [docs/BACKLOG.md](docs/BACKLOG.md) for out-of-scope engineering notes.

## License
Eve is licensed under the GNU General Public License (GPL). Telegram-derived files keep their original authorship and upstream headers. Eve is not affiliated with Telegram and does not use Telegram logos or branding. See [LICENSE](LICENSE), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), [privacy-policy.html](docs/privacy-policy.html), and [terms.html](docs/terms.html).

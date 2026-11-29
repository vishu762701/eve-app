# Eve

Eve is a free mock test and exam prep Android app for Indian government and entrance exams.

## Repository Layout
- **android/**: Authoritative Android application (`android/TMessagesProj` + `android/TMessagesProj_App`, official Telegram Java UI components + EVE modules).
- **backend/**: Cloudflare Worker API and D1 database service.

## CI Build
GitHub Actions validates backend tests (`backend/`), Telegram port integrity (`.github/scripts/verify_telegram_port.py`), Android JVM unit tests (`:TMessagesProj:testDebugUnitTest`), and compiles the debug APK (`:TMessagesProj_App:assembleAfatDebug` under `android/`), publishing the verified `Eve-debug-apk` artifact.

## Rules & Guidelines
See [AGENTS.md](AGENTS.md) first. It is the only rulebook for Eve development.

## License
Eve is licensed under the GNU General Public License (GPL). Telegram-derived files keep their original authorship and upstream headers. Eve is not affiliated with Telegram and does not use Telegram logos or branding.

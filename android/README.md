# Eve Android (`android/`)

Eve Android client (`com.eve.app`), built on `android/TMessagesProj` and `android/TMessagesProj_App` using pinned DrKLO/Telegram UI components (`21f7d109da6ab3506c9e9577f98c6a38771ab335`), Java 8 application sources (no `.kt` app sources; existing `buildSrc` Kotlin is build infrastructure), and Firebase Auth/FCM.

## Toolchain Pins
- AGP `8.13.2`, Gradle `8.13`
- `compileSdkVersion 36`, `targetSdkVersion 36`, `minSdkVersion 23`
- NDK `27.2.12479018`, CMake `3.22.1`

## Build & Test
Initialize pinned native/media submodules before building locally:

```bash
git submodule sync --recursive
git submodule update --init --recursive
```

Run from `android/`:

- JVM unit tests: `./gradlew :TMessagesProj:testDebugUnitTest`
- Authoritative debug APK: `./gradlew :TMessagesProj_App:assembleAfatDebug`
  - Requires `EVE_TELEGRAM_APP_ID` and `EVE_TELEGRAM_APP_HASH` (env vars, Gradle properties, or `android/local.properties`), plus `TMessagesProj/google-services.json` and `TMessagesProj_App/google-services.json`.

## Security & Post-Quantum Readiness
- Persisted student session tokens use Android Keystore-backed AES-256-GCM via `EveSecureSessionStore` (`minSdkVersion 23`, AAD bound to `scope|uid`, per-scope monotonic versioning and commit locking, strict positive future expiry validation, safe migration from legacy `v2` keys, no silent new plaintext fallback, and no destructive alias deletion on ambiguous Keystore errors).
- UI-thread authentication reads in `EveAuthManager` are memory-only; cold storage hydration and migration execute off-thread on the bounded `ioExecutor` without blocking the main looper.
- Network calls preserve Android's platform `HttpURLConnection` TLS and certificate validation (`EveBackendClient`) so hybrid post-quantum TLS (`X25519MLKEM768`) works opportunistically without breaking older devices.
- Future hybrid APK signing (Android 17 APK Signature Scheme v3.2 / ML-DSA) is documented in [`../THREAT-MODEL.md`](../THREAT-MODEL.md); existing signing identity and pinned SDK 36 remain unchanged.

## Rules & Attribution
- Read [`../AGENTS.md`](../AGENTS.md) — the canonical engineering rulebook for EVE.
- Preserve upstream GPLv2/copyright headers on Telegram files; never include Telegram names, logos, or branding in Eve app UI.

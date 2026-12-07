# BUILD_FAILURE_RULES.md

Binding CI failure procedure on top of `AGENTS.md`. A mission may make these stricter, never looser.

## Rule 1 — Classify the root error first
Read from the FIRST `error`, `FAILED`, `E0xxx`, or `fatal` line. Quote `file:line` and assign one category before editing:
- `NATIVE_TELEGRAM`: `android/TMessagesProj/jni/` C/C++ code.
- `JAVA_TELEGRAM`: failing file in `android/TMessagesProj/src/.../org/telegram/` outside `eve/`.
- `JAVA_EVE`: failing file in `android/TMessagesProj/src/.../org/telegram/ui/eve/`.
- `RESOURCE`: `aapt`, missing drawable, string, dimen, style, or color.
- `DEPENDENCY`: Gradle/Maven resolution or version conflict.
- `CI_CONFIG`: `.github/` workflow, script, or missing runner tool.
- `INFRA`: network timeout, runner failure, HTTP 5xx.

## Rule 2 — INFRA failures
Re-run once with no code change. Never alter code for an `INFRA` flake.

## Rule 3 — Fixing `JAVA_TELEGRAM` & `JAVA_EVE` compile failures
1. Resolve missing UI symbols by porting verbatim from pinned Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`), cutting unused calls inside `// EVE-CUT`, or adding a minimal `// EVE-SHIM`.
2. Restore pinned upstream code for unintended drift outside `// EVE-CUT` / `// EVE-SHIM`.
3. Never alter Telegram layout, measure, draw, color, or core logic just to compile.

## Rule 4 — Authoritative `android/` toolchain pins
- `compileSdkVersion 36`, `targetSdkVersion 36`, `minSdkVersion 23` (`android/TMessagesProj/build.gradle`, `android/TMessagesProj_App/build.gradle`).
- AGP `8.13.2` (`android/build.gradle`), Gradle `8.13` (`android/gradle/wrapper/gradle-wrapper.properties`), NDK `27.2.12479018`, CMake `3.22.1`.
- Never bump SDK, NDK, AGP, or Gradle pins without owner approval.

## Rule 5 — CI & verifier integrity
- `Telegram Port Integrity` runs `.github/scripts/test_*.py` and `verify_telegram_port.py` (`ui_purity_baseline` debt ratchet in `PORT_MANIFEST.json` may only stay equal or decrease).
- Never delete/weaken tests, CI steps, or verifier rules, and never suppress warnings/errors (`@SuppressWarnings`, lint baselines) on Telegram files.
- Record every failing SHA, root `file:line` error, fix, and resulting CI run URL in `EVE_PROJECT_STATE.md`.

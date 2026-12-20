# BUILD_FAILURE_RULES.md

Binding CI failure classification and recovery procedure under `AGENTS.md`.

## Rule 1 — Classify the root error first
Read from the FIRST `error`, `FAILED`, `E0xxx`, or `fatal` line. Quote `file:line` and assign one category before editing:
- `NATIVE_TELEGRAM`: `android/TMessagesProj/jni/` C/C++ code.
- `JAVA_TELEGRAM`: failing file in `android/TMessagesProj/src/.../org/telegram/` outside `eve/`.
- `JAVA_EVE`: failing file in `android/TMessagesProj/src/.../org/telegram/ui/eve/`.
- `RESOURCE`: `aapt`, missing drawable, string, dimen, style, or color.
- `DEPENDENCY`: Gradle/Maven resolution or version conflict.
- `CI_CONFIG`: `.github/` workflow, script, governance gate, or missing runner tool.
- `INFRA`: network timeout, runner failure, HTTP 5xx.

## Rule 2 — `INFRA` failures
Re-run the failed workflow once with no code change. Never alter code for an `INFRA` flake.

## Rule 3 — Fixing `JAVA_TELEGRAM` & `JAVA_EVE` compile failures
1. Resolve missing UI symbols by porting verbatim from pinned Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`), cutting unused calls inside `// EVE-CUT`, or adding a minimal 1–3 line `// EVE-SHIM`.
2. Restore pinned upstream code for any unintended drift outside `// EVE-CUT` / `// EVE-SHIM`.
3. Never alter Telegram layout, measure, draw, color, or core logic just to compile.

## Rule 4 — Recovery loop & CI log recording
1. Fix at most one root cause per commit, re-run local checks, push once, and watch all triggered workflows to completion (max 3 fix pushes; if still red, push `git revert` and report `REVERTED`).
2. Record every failing SHA, root `file:line` error, fix, and resulting CI run URL in `EVE_PROJECT_STATE.md`.

# BUILD_FAILURE_RULES.md

Binding rules for any agent when a CI build fails. They apply on top of `AGENTS.md`.

## Rule 0 — Precedence
A mission file may make these rules stricter (for example fewer fix cycles). It may never loosen them or widen its own scope to get a build green.

## Rule 0.5 — Source integrity verifier is mandatory first gate
Before Android compilation, the `Telegram Port Integrity` CI job runs `.github/scripts/verify_telegram_port.py`. A failure of the verifier is a `PORT_INTEGRITY` failure, not an `INFRA` failure unless network/runner evidence proves that classification. Fixes must restore manifest and UI purity integrity; weakening the verifier is forbidden.

## Rule 1 — Find the root error, then classify
Read the log from the FIRST `error`, `FAILED`, `E0xxx` or `fatal` line. The Gradle stack trace at the end is usually only a symptom. Quote the root error with file and line, then put the failure in exactly one category. No fix starts before this is written down.
- `NATIVE_TELEGRAM`: Telegram's `android/TMessagesProj/jni/` C/C++ code.
- `JAVA_TELEGRAM`: failing file is under `android/TMessagesProj/src/.../org/telegram/` outside `eve/`.
- `JAVA_EVE`: failing file is under `android/TMessagesProj/src/.../org/telegram/ui/eve/`.
- `RESOURCE`: aapt, missing drawable, string, dimen, style or color.
- `DEPENDENCY`: Gradle or Maven resolution, version conflict.
- `CI_CONFIG`: `.github/`, a missing path, or a missing tool.
- `INFRA`: network error, runner problem, timeout, HTTP 5xx.

## Rule 2 — INFRA failures
Re-run once with no code change. If it passes, report it as flaky. Never change code because of an INFRA failure.

## Rule 3 — A Telegram-derived file fails
Look the file up in `PORT_MANIFEST.json`.
- `VERBATIM`: its sha256 must equal `upstream_sha256`. If not, restore the verbatim file from the pinned source and rebuild. If equal and it still fails, go to Rule 4.
- `CUT` or `SHIM`: its sha256 must equal the recorded `eve_sha256`. If not, someone edited it without recording; report the drift. Compare with upstream: every difference must sit inside an `EVE-CUT` or `EVE-SHIM` block. Restore upstream for any difference outside those blocks, then go to Rule 4.
- Not in the manifest: it is Eve-owned or documented inline with `// EVE-CUT` / `// EVE-SHIM` guards.

## Rule 4 — The file matches its record and still fails
This is usually a missing dependency or resource, not an upstream bug. Try in this order and stop at the first that works:
1. The missing class, resource or string exists upstream at the pinned revision: add it verbatim, record it as `VERBATIM`, only if it is UI-only and within the mission's stop limits.
2. The missing symbol is used only by a feature the mission cuts: remove the usage inside an `EVE-CUT` block.
3. A minimal `EVE-SHIM` with only the members actually used, only if 1 and 2 are impossible.
4. If none work: stop and report file, line, exact error, and what upstream has at that line.
Never change Telegram layout, measure, draw, dimension, color or logic to make a build pass.

## Rule 5 — Build config pins (authoritative `android/` build)
- Match Telegram / CI build config: `compileSdkVersion 36`, `targetSdkVersion 36`, `minSdkVersion 23`, AGP `8.13.2`, Gradle `8.13`, NDK `27.2.12479018`, CMake `3.22.1`.
- Do NOT bump SDK, NDK, AGP, or Gradle pins without an explicit owner decision.
- If a failure traces to toolchain pins, stop and report the evidence rather than guessing version bumps.

## Rule 6 — Every fix is recorded
- Modified Telegram-derived files keep `// EVE-CUT` or `// EVE-SHIM` markers cleanly scoped.
- Any `PORT_MANIFEST.json` entries stay strictly accurate with `mode` and sha256; UI debt in `ui_purity_baseline` may only stay equal or decrease.
- The report lists every changed file and line.

## Rule 7 — Continue on evidence, not on a retry count
Record the failing run and SHA, first causal error or frame, attempted fix and verification result in `EVE_PROJECT_STATE.md`. Do not retry the same hypothesis blindly. If a change causes a new regression, isolate it and revert only that change with a new commit; never reset or rewrite `main`. When evidence, access or production authorization is missing, record that blocker and continue independent eligible work. Keep all existing tests, integrity gates, toolchain pins and production safeguards.

## Rule 8 — Report format
Category, root error (file:line), fix applied or none, files changed, CI run URL and status for every cycle, and everything `UNVERIFIED`. "Fixed" means a green CI run URL is in the report. Without it write `NOT FIXED`.

## Never allowed
- Deleting or weakening tests, lint, or CI steps to get green.
- Suppressing warnings or errors (`@SuppressWarnings`, lint baselines, `-w`, disabling checks) on Telegram files.
- Writing "verified" or "fixed" without a green CI run URL.

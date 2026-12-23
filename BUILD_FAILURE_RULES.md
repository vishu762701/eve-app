# BUILD_FAILURE_RULES.md

CI failure classification and root-cause recovery guide under `AGENTS.md`.

## 1. Classify the root error first
Read from the FIRST `error`, `FAILED`, `E0xxx`, or `fatal` line (and the failure-only `ci_failure_report.py` summary in CI logs when present). Quote `file:line` and classify the cause before editing:
- `INFRA`: runner crash, network timeout, transient GitHub/Maven/npm outage, HTTP 5xx.
- `CI_CONFIG`: `.github/` workflow, script, governance gate, lockfile mismatch, or missing runner tool.
- `DEPENDENCY`: Gradle/Maven/npm resolution or version conflict.
- `NATIVE_TELEGRAM`: `android/TMessagesProj/jni/` C/C++ build error.
- `JAVA_TELEGRAM`: failing file in `android/TMessagesProj/src/.../org/telegram/` outside `eve/`.
- `JAVA_EVE`: failing file in `android/TMessagesProj/src/.../org/telegram/ui/eve/`.
- `RESOURCE`: `aapt`, missing drawable, string, dimen, style, or color.
- `BACKEND`: TypeScript type check or Node test failure in `backend/`.

## 2. Handling `INFRA` failures
Re-run the failed workflow/job with no code change once confirmed transient. Never alter valid product or governance code to mask an `INFRA` outage. If an `INFRA` failure persists, report `BLOCKED` with the run ID, URL, and raw error.

## 3. Fixing code & Telegram compile failures
1. Resolve missing UI symbols by checking and reusing pinned DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`) verbatim, cutting unused calls inside `// EVE-CUT`, or adding a minimal 1–3 line `// EVE-SHIM`.
2. Restore pinned upstream code for unintended drift outside `// EVE-CUT` / `// EVE-SHIM`.
3. Never alter Telegram layout, measure, draw, color, or core logic just to compile, and never weaken tests or suppress errors to force green CI.
4. For `BACKEND` failures, reproduce locally (`npm ci && npm run build && npm test`) before pushing.

## 4. Recovery loop (no arbitrary retry cap)
1. Fix the proven root cause (add regression coverage where feasible), run relevant local checks, push, and run `python3 .github/scripts/ci_watch.py --sha <new-sha>`.
2. Repeat as long as progress is evidence-based and safe. There is **no arbitrary three-push limit** and no automatic revert of valid work solely because a retry count was reached.
3. Stop and report `BLOCKED` only when the issue cannot safely be resolved (e.g., missing secrets, external outage, contradictory requirement, or owner decision required).
4. Record significant failing SHAs, root `file:line` errors, fixes, and CI run URLs in `EVE_PROJECT_STATE.md` when updating project state.

# Antigravity Customizations (`.agents/`)

This directory holds EVE's Antigravity-native skills and lifecycle hook safety net.

## Contents
- `hooks.json` — Registers the `Stop` lifecycle hook (`eve-ci-stop-guard`).
- `hooks/stop_ci_guard.py` — Short-timeout safety net that returns `{"decision": "continue", "reason": "..."}` when a session executes `git push` and required CI (`Build Eve APK`) for the current `HEAD` SHA is missing, pending, failing, or unverifiable.
- `hooks/test_stop_ci_guard.py` — Unit tests covering continuation, anti-loop, malformed input, missing `gh`, auth failure, pending/failed/green runs, and non-push sessions.
- `skills/eve-engineering/SKILL.md` — Engineering investigation, implementation, regression testing, and CI verification workflow.
- `skills/eve-review/SKILL.md` — Independent read-only diff and governance review workflow.
- `skills/eve-release/SKILL.md` — Owner-authorized Worker deployment, D1 migration preflight, smoke test, and rollback workflow.

## Antigravity CLI Compatibility & Limitations
- **Minimum supported CLI version**: `1.5.6` introduced `Stop` hook continuation tracking (`continuation_active`); `1.5.22+` is recommended for full `hooks.json` metadata (`rootConversationId`). Current live docs specify camelCase protojson (`continuationActive`, `executionNum`, `terminationReason`, `fullyIdle`).
- **Verified locally**: Antigravity CLI `1.6.2`.
- **Fail-open caveat**: Antigravity `Stop` hooks run with a short timeout (`15s` here) and fail open if a hook crashes, times out, or emits invalid JSON. Therefore this hook is a **safety net only**—`.github/scripts/ci_watch.py`, GitHub Actions, and branch rulesets are the authoritative enforcement layers.
- **Anti-loop guard**: If `continuationActive` / `continuation_active` is `true` or `executionNum > 0`, the hook allows the stop so it cannot loop indefinitely. It also allows stops when `terminationReason != "NO_TOOL_CALL"` or `fullyIdle` is `false`.

## Verification
```bash
python3 -m unittest discover -s .agents/hooks -p "test_*.py"
```
Inside Antigravity CLI, run `/hooks` to confirm `eve-ci-stop-guard` is loaded and enabled.

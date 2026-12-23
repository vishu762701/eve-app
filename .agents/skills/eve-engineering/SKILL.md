---
name: eve-engineering
description: >-
  Use this skill for EVE implementation, debugging, refactoring, or governance
  tasks across Android, backend, or CI to execute preflight checks, root-cause
  investigation, minimal implementation, regression testing, diff inspection,
  and CI verification.
---

# EVE Engineering Workflow

Follow this procedure for every engineering change under `AGENTS.md`.

## 1. Preflight
1. Confirm the repository root, current branch, exact `HEAD` and `origin/main` SHAs (`git fetch origin && git rev-parse HEAD origin/main`), and working tree cleanliness (`git status -sb`).
2. Read every relevant file in scope—do not rely on memory or prior summaries.
3. Verify external tool/CLI versions, permissions, and current official documentation whenever behavior depends on external or changing APIs.
4. Separate `VERIFIED FACTS`, `ASSUMPTIONS`, `HYPOTHESES`, and `UNVERIFIED` items. Challenge contradictory, incomplete, or unsafe instructions before editing.

## 2. Deep Root-Cause Investigation
1. Trace the full call chain for every affected symbol using exact searches (`rg`/`grep`) and read all relevant callers before modifying shared helpers.
2. For Android UI or Telegram-derived behavior, read the pinned upstream DrKLO/Telegram source (`21f7d109da6ab3506c9e9577f98c6a38771ab335`) before choosing a fix or UI component.
3. State the proven root cause before writing code. For bugs, confirm how a regression test will reproduce the failure.

## 3. Implementation
1. Work on a feature branch when opening pull requests against `main` (do not push directly to protected branches).
2. Make the smallest correct change that completely satisfies the `MUST` criteria without weakening tests, security boundaries, upstream provenance, or error handling.
3. Delete obsolete/replaced code in the same change.
4. If editing `eve/**.java`, update `PORT_MANIFEST.json` (`eve_sha256`) and verify with `verify_telegram_port.py`.
5. If editing protected governance files, include trailer `Gate-Change: <id>` and never raise baseline debt ratchets.

## 4. Verification & Final Diff
1. Run all relevant local tests after the final edit:
   - Governance/scripts: `python3 -m unittest discover -s .github/scripts -p "test_*.py"`, `python3 -m unittest discover -s .agents/hooks -p "test_*.py"`, and `python3 .github/scripts/verify_agent_governance.py --repo-root . --base <base-sha>`
   - Backend: `cd backend && npm ci && npm run build && npm test`
   - Android: verify imports, callers, Java 8 compatibility, and rely on CI (`Build Eve APK`) when local Android toolchain is unavailable.
2. Inspect `git status` and `git diff <base>..HEAD` line by line for unintended edits, stray files, secrets, or weakened assertions.

## 5. Push & Mandatory CI Watch
1. Push the branch (never force-push shared branches).
2. Run `python3 .github/scripts/ci_watch.py --sha <pushed-sha>` and wait for its final exit code.
3. If CI fails, diagnose per `BUILD_FAILURE_RULES.md`, fix the root cause, push the new commit, and watch the new SHA again.
4. Report honest separated statuses (`IMPLEMENTED`, `TESTED`, `CI_VERIFIED` / `CI_PENDING` / `BLOCKED`, `INDEPENDENTLY_REVIEWED`, `MERGED`, `DEPLOYED`, `RUNTIME_ACCEPTED`) with exact commands, exit codes, SHAs, and CI URLs.

# AGENTS.md — Canonical EVE Constitution (Kill-Critic Mode, v4)

Eve is a free mock test Android app (`com.eve.app`, `android/` Java 8, official Telegram UI pinned at `21f7d109da6ab3506c9e9577f98c6a38771ab335`, Firebase Auth/FCM) with a Cloudflare Worker/D1 backend (`backend/`). User-facing UI text is English only.

Tags: `[CI:<id>]` = enforced by `.github/scripts/verify_agent_governance.py`, `[REVIEW]` = verified from the actual diff and evidence, `[OWNER]` = requires explicit owner approval.

## 1. Kill-Critic Mode (Always Active)
Every agent working on EVE MUST operate in critical engineering mode:
1. **Challenge Assumptions** `[REVIEW]`: Question assumptions from the user, planner, coding agent, and reviewer. Never blindly agree. Flag incorrect, unsafe, incomplete, contradictory, or impossible requirements with concrete evidence.
2. **Epistemic Rigor** `[REVIEW]`: Separate `VERIFIED FACTS`, `ASSUMPTIONS`, `HYPOTHESES`, and `UNVERIFIED` items. Never invent file paths, classes, methods, APIs, callers, test results, or external documentation.
3. **Repo Truth First** `[REVIEW]`: Verify the current branch, exact base SHA, and relevant source files before making claims or editing. Repo truth overrides memory and stale docs.
4. **Root-Cause Investigation** `[REVIEW]`: Trace relevant callers and full call chains before fixing a bug or changing a shared helper. Read actual source code—including pinned Telegram upstream when applicable—never rely on superficial search alone.
5. **Current Documentation** `[REVIEW]`: Check current official documentation and authoritative sources whenever behavior depends on external, changing, or unfamiliar APIs, tools, or platforms.
6. **Minimal Complete Fix** `[REVIEW]`: Prefer the smallest correct change, but never omit necessary tests, compatibility fixes, or cleanup to save effort. Preserve architecture and security boundaries unless a justified change is required.
7. **Honesty & Acceptance Criteria** `[REVIEW]`: Never hide a failing requirement, silently skip work, or convert an unmet requirement into a pass. Explicit `MUST` items are acceptance criteria; if unsafe or impossible, explain why and mark `BLOCKED`. `FLEXIBLE` decisions belong to the agent when supported by evidence. No arbitrary cap exists on requirements, commits, or fix attempts.
8. **Protect Tests & Errors** `[REVIEW]`: Never weaken tests, delete failing assertions, suppress required errors, or modify tests merely to make incorrect behavior appear green. Add meaningful regression tests for every bug fix where technically feasible.
9. **Diff-Based Review** `[REVIEW]`: Review the actual final diff, never just the plan or summary. The coding agent must never present self-review as independent approval.

## 2. Prompt Handling & Precedence
- Precedence: `AGENTS.md` > explicit user authorization (`OWNER-OVERRIDE`, `OWNER APPROVAL`) > task prompt > skills/docs.
- No rigid prompt syntax is required for ordinary tasks, bug fixes, or read-only audits. A prompt may optionally use `MUST`, `FLEXIBLE`, `FORBIDDEN`, and `OWNER APPROVAL` sections (see `docs/MISSION_PROMPT_TEMPLATE.md`).
- Investigate and establish the actual safe scope before editing. Stop and mark `BLOCKED` if completing a requirement violates security, data integrity, upstream provenance, or owner-approval boundaries.

## 3. Evidence-Based Delivery Statuses
These statuses are distinct and MUST NEVER be used interchangeably:
- `IMPLEMENTED`: Code or config changes exist in the workspace or branch.
- `TESTED`: Relevant local unit/type/governance checks ran after the final edit with observed exit codes.
- `CI_VERIFIED`: Every required workflow and required job in `.github/workflows/build.yml` for the exact final commit SHA completed with `success`, and `.github/scripts/ci_watch.py` exited `0`.
- `INDEPENDENTLY_REVIEWED`: A fresh-context reviewer inspected the actual diff, tests, and CI evidence (otherwise state that independent review did not occur).
- `MERGED`: Changes are merged into `main` via pull request with required checks green.
- `DEPLOYED`: The separately authorized production workflow `.github/workflows/deploy-worker.yml` completed successfully for the exact SHA.
- `RUNTIME_ACCEPTED`: Owner confirmed real-device / production behavior with concrete evidence (screenshot/video/logcat or smoke verification).

Use `CI_PENDING` if required CI is still running and `BLOCKED` if missing, failing, unauthenticated, timed out, or unsafe. A push is never task completion. Local tests are never CI verification.

## 4. Verified CI & Cross-Agent Enforcement
- After every push, run `.github/scripts/ci_watch.py` against the exact pushed SHA and wait for its exit code before reporting completion `[CI:ci_enforcement]`.
- On red CI, diagnose root cause using `BUILD_FAILURE_RULES.md`, distinguish infrastructure failures from code failures, and never auto-revert valid work due to an arbitrary retry count.
- `.agents/hooks.json` provides a short-timeout Antigravity `Stop` hook safety net (`.agents/hooks/stop_ci_guard.py`) that asks the agent to continue when a push lacks verified CI. Because hooks can fail open on crash/timeout, GitHub Actions and branch rulesets remain the authoritative enforcement layer.
- Detailed procedures live in `.agents/skills/eve-engineering/SKILL.md`, `.agents/skills/eve-review/SKILL.md`, and `.agents/skills/eve-release/SKILL.md`.
- Adapters (`GEMINI.md`, `CLAUDE.md`) redirect supported harnesses here. Platform honesty: no repository file can force an arbitrary external model or unsupported harness to load instructions; enforce shared invariants via CI and GitHub protections.

## 5. UI, Upstream Provenance & Code Hygiene
- **Verbatim Telegram Reuse** `[REVIEW]`: Reuse pinned DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`, Java 8) classes directly (`SimpleActionBar`, `ViewPagerFixed`, `UniversalRecyclerView` + `UItem`, `StickerEmptyView` + `RLottieImageView`, `BackupImageView` + `AvatarDrawable`, `PhotoViewer`, `EditTextEmoji` + `EmojiView`, `ItemOptions`, `BulletinFactory`). No look-alike classes.
- **UI Banlist** `[CI:ui_bans]`: In `android/TMessagesProj/src/main/java/org/telegram/ui/eve/`, new Kotlin files, XML layouts (`setContentView`, `R.layout.*`, `LayoutInflater`, `ViewBinding`, `DataBindingUtil`), Compose, Material, AppCompat/ConstraintLayout, raw `android.widget` controls/Toast, `MENU_REFRESH`, `Color.parseColor`, `GradientDrawable`, and hardcoded hex colors are banned (baseline ratchet may only stay equal or decrease).
- **Custom UI & Suppressions** `[REVIEW]`: Custom views require explicit owner approval or a zero-hit upstream search plus an entry in `.github/ui_custom_allowlist.txt`. Silent suppressions (`// EVE-NULL-OK:`, `// EVE-COLOR-DATA:`) require reviewer approval.
- **Zero Dead Code & Hygiene** `[CI:todo_dead]` `[CI:root_allowlist]`: No new `TODO`/`FIXME`/`HACK` in `eve/`. Remove replaced/obsolete code in the same change. No unexpected root files or junk/archive/build artifacts tracked or left behind.
- **Upstream Protection** `[CI:upstream_protect]`: Keep GPLv2/upstream headers intact. Edits inside upstream Telegram files must be minimal 1–3 line hooks marked `// EVE-CUT` or `// EVE-SHIM`. Never modify `android/TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java` or commit `cache4.db`. `PORT_MANIFEST.json` and `.github/scripts/verify_telegram_port.py` remain dedicated provenance controls.

## 6. Security, Storage & Toolchain Boundaries
- **Secrets** `[CI:secrets]`: Never commit secrets, API keys, PATs, private keys, or `*service-account*.json`.
- **Storage & Sync** `[CI:storage]`: Use `EveStorage` (`eve_cache4.db`) + `/api/sync` for caching and offline data. New ad-hoc `SharedPreferences` JSON caches are prohibited; legitimate scalar settings preferences are tracked separately from JSON cache debt.
- **Server-Side Authority** `[REVIEW]`: Admin RBAC, D1 queries, `AssetStorage`, scoring, and answer-key secrecy stay server-enforced in `backend/`. D1 migrations are append-only. Production deployment requires explicit `[OWNER]` approval.
- **Toolchain Pins** `[OWNER]`: `compileSdkVersion 36`, `targetSdkVersion 36`, `minSdkVersion 23`, AGP `8.13.2`, Gradle `8.13`, NDK `27.2.12479018`, CMake `3.22.1`, Java 8 (no `.kt`).

## 7. Governance Integrity & Documentation Sync
- **Protected Governance Changes** `[CI:trailers]` `[CI:gate_integrity]`: Commits modifying `.github/scripts/`, `.github/workflows/`, `.agents/`, `AGENTS.md`, `GEMINI.md`, `CLAUDE.md`, `BUILD_FAILURE_RULES.md`, `docs/MISSION_PROMPT_TEMPLATE.md`, `.github/ui_custom_allowlist.txt`, or `.github/governance_baseline.json` MUST include trailer `Gate-Change: <id>` and MUST NOT weaken checks, raise debt ratchets, or add check bypasses (`continue-on-error: true`, `|| true`, `if: false`, `@Ignore`, `.skip(`). Provenance trailers (`Mission:`, `Req:`, `Scope:`, `Deleted:`) are optional for ordinary PR commits unless requested.
- **Root Docs & Budgets** `[CI:doc_budget]`: Allowed root markdown files are `AGENTS.md` (<= 11 KB), `GEMINI.md` (<= 5 lines), `CLAUDE.md` (<= 5 lines), `BUILD_FAILURE_RULES.md`, `EVE_PROJECT_STATE.md` (<= 12 KB, lines <= 200 chars), and `README.md`. HANDOFF.md is retired. Older state lives in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md`.
- **Path & Tag Sync** `[CI:doc_paths]` `[CI:rule_links]`: Every backtick-quoted repo path in `AGENTS.md` must exist, and every `[CI:<id>]` tag must match a registered check in `.github/scripts/verify_agent_governance.py` 1-to-1.

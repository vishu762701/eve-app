# AGENTS.md — Canonical EVE Constitution (v3)

Eve: free mock test Android app (`com.eve.app`, `android/` Java 8, official Telegram UI pinned at `21f7d109da6ab3506c9e9577f98c6a38771ab335`, Firebase Auth/FCM) + Cloudflare Worker/D1 (`backend/`). UI text: English only.

Rule tags: `[CI:<id>]` = machine-enforced by `.github/scripts/verify_agent_governance.py`, `[REVIEW]` = verified from pushed GitHub diff, `[OWNER]` = owner-only authorization required.

## 1. Precedence, STOP & Prompt Gate
1. **Precedence** `[REVIEW]`: `AGENTS.md` > current mission prompt > all other docs. AI memory never overrides repo truth; if a prompt conflicts with repo truth, repo truth wins.
2. **Owner Override** `[OWNER]`: Any rule waiver requires an explicit `OWNER-OVERRIDE: <rule id> — <reason>` line in the prompt. Never self-waive.
3. **Hard STOP (`BLOCKED: <why>`)** `[REVIEW]`: Stop immediately without editing if requirements are ambiguous or unnumbered, repo truth contradicts a blocking invariant, a required upstream symbol is missing at pin `21f7d109da6ab3506c9e9577f98c6a38771ab335`, or completing the task requires edits outside `ALLOWED PATHS`.
4. **Prompt Gate** `[REVIEW]`: Act ONLY on prompts starting with `MISSION <ID>`, listing numbered requirements `R1..Rn` (max 10) and `ALLOWED PATHS`, and ending with the exact final line `END OF PROMPT`. Otherwise ask for the complete prompt and change nothing. Canonical template & checklist: `docs/MISSION_PROMPT_TEMPLATE.md`.

## 2. Roles & Zero-Trust Reviewer Audit
5. **Separation of Duties** `[REVIEW]`: The Coding Agent never audits or signs off on its own work.
6. **Reviewer Audit Receipt** `[REVIEW]`: Reviewer AI MUST inspect the actual pushed GitHub diff lines (never trust agent claims alone) and output an Audit Receipt containing:
   - Exact SHA range (`<base>..HEAD`) and changed files checked against `ALLOWED PATHS`.
   - Quoted diff lines per `R#` proving implementation.
   - Negative greps proving obsolete code/symbols were deleted.
   - Triggered GitHub Actions workflow run IDs and final conclusions.
   - Final verdict: `CLEAN` or `BLOCKED(<list>)`.

## 3. 100% Original Telegram UI & Style Law
7. **Verbatim Upstream Reuse** `[REVIEW]`: Reuse pinned DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`, pure Java 8) classes by instantiating, subclassing, or calling them directly. No look-alike classes mimicking upstream names.
8. **Mandatory UI Primitives** `[REVIEW]`: Screens in `android/TMessagesProj/src/main/java/org/telegram/ui/eve/` MUST use:
   - `SimpleActionBar`, `ViewPagerFixed` + `ViewPagerFixed.TabsView`
   - `UniversalRecyclerView` + `UItem` (honoring `boolean divider` in `bindView` and `Theme.key_divider`)
   - `StickerEmptyView` + `RLottieImageView`, `BackupImageView` + `AvatarDrawable`, `PhotoViewer`
   - `EditTextEmoji` + `EmojiView`, `ItemOptions`, `BulletinFactory`
9. **Strict UI Banlist** `[CI:ui_bans]`: In `android/TMessagesProj/src/main/java/org/telegram/ui/eve/`, NEW occurrences of the following are strictly banned (baseline ratchet may only stay equal or decrease):
   - Kotlin files (`.kt`), XML layouts / `setContentView` / `R.layout.*` / `LayoutInflater` / `DataBindingUtil` / `ViewBinding`
   - Jetpack Compose (`@Composable`, `ComposeView`, `androidx.compose.*`), Material (`com.google.android.material.*`), `androidx.appcompat.*`, `androidx.constraintlayout.*`
   - Raw `android.widget` `CheckBox`, `Switch`, `RadioButton`, `Button`, `Spinner`, `SeekBar`, `ProgressBar`, `ListView`, `Toast` (`Toast.makeText`)
   - `MENU_REFRESH`, `Color.parseColor`, `GradientDrawable`, hardcoded hex/RGB colors (`0xFF......`) outside admin theme data
   - Non-English UI text, Telegram logos/branding in user-facing UI, and unrequested rainbow tints or rank pills (`[REVIEW]`)
10. **Custom UI & Suppression Gate** `[REVIEW]`: Custom views/UI are allowed ONLY with `OWNER-CUSTOM-UI: <screen> — <reason>` in the prompt OR a proven zero-hit search over `org/telegram/ui/` plus an explicit entry in `.github/ui_custom_allowlist.txt`. Any new `// EVE-NULL-OK:` or `// EVE-COLOR-DATA:` comment requires explicit reviewer approval in the Audit Receipt (no silent self-suppression).

## 4. Zero Dead Code, Hygiene & Same-Commit Cleanup
11. **Same-Commit Deletion** `[REVIEW]`: Replacing, migrating, or retiring code, helpers, imports, resources, routes, flags, or docs MUST delete the obsolete version in the SAME commit (never defer to "later"). Record every removed item with 0-caller grep proof in the commit `Deleted:` trailer (or `Deleted: none`).
12. **Zero Dead Markers** `[CI:todo_dead]`: No new `TODO`, `FIXME`, or `HACK` comments in `eve/`. No commented-out code in new diffs (`[REVIEW]`).
13. **Root & Artifact Hygiene** `[CI:root_allowlist]`: No unexpected files in repo root and no junk/backup/scratch/log/archive/package files (`*.bak`, `*.orig`, `*.log`, `*~`, `*.apk`, `*.zip`) tracked or left in the tree.

## 5. Sequential Delivery, Trailers & CI Recovery
14. **1-Req-at-a-Time Loop** `[REVIEW]`: Execute requirements strictly sequentially (`R1` → `R2` → ...): implement `R#` → run local gates → same-commit cleanup → create 1 local commit. Push ONCE to `main` (no branches, PRs, force-push, or history rewrite) unless the prompt specifies `STEP-WISE`.
15. **Mandatory Commit Trailers** `[CI:trailers]`: Every commit on `main` MUST end with trailers:
    - `Mission: <ID>`
    - `Req: R<n>`
    - `Scope: <comma-separated paths/areas>`
    - `Deleted: <removed items with 0-caller proof, or none>`
    - Optional when applicable: `Gate-Change: <mission id>` (required when modifying `.github/scripts/**`, `.github/workflows/**`, `AGENTS.md`, `.github/ui_custom_allowlist.txt`, or `.github/governance_baseline.json`), `Dep-Approved: <reason>`.
16. **CI Watch & Recovery** `[REVIEW]`: After pushing, watch ALL triggered workflows in `.github/workflows/build.yml` (and any other triggered workflow) until 100% GREEN. On red, classify and fix root cause per `BUILD_FAILURE_RULES.md` (max 3 fix pushes). If still red after 3 fix pushes, push `git revert` and report `REVERTED`.

## 6. Anti-Lying Reporting & Runtime Truth
17. **Mission Report Format** `[REVIEW]`: Every final report MUST include:
    - Header: `MISSION <ID> @ <final SHA>`
    - Requirement-to-Code Proof Matrix: `R# | Status (DONE/PARTIAL/NOT DONE) | path@shortsha:line | command + exit code + raw output | Deleted/Cleaned | negative grep`
    - `Deviations`, `UNVERIFIED`, `Workflow runs` (run IDs + final conclusions), `Observations` (max 5 out-of-scope `file:line` items, not fixed, appended to `docs/OBSERVATIONS.md`).
18. **Verification Honesty** `[REVIEW]`: Never write "verified", "passed", or "fixed" without running the command after the final edit and observing the output. Phone runtime checks stay `UNVERIFIED` until the owner provides screenshot/video + logcat (`OWNER ACCEPTED`). Crash fixes require causal frame + failing regression test before minimal fix + rerun.

## 7. CI Integrity & Immutable Boundaries
19. **CI Gate Integrity** `[REVIEW]`: Never weaken, skip, or delete tests or CI gates (`continue-on-error`, `|| true`, `if: false`, `@Ignore`). Base-commit gate checks protect `.github/scripts/` (`verify_telegram_port.py`, `verify_agent_governance.py`), `AGENTS.md`, `.github/ui_custom_allowlist.txt`, and `.github/governance_baseline.json` (any change requires `Gate-Change: <mission id>`).
20. **Immutable Toolchain Pins** `[OWNER]`: `compileSdkVersion 36`, `targetSdkVersion 36`, `minSdkVersion 23`, AGP `8.13.2`, Gradle `8.13`, NDK `27.2.12479018`, CMake `3.22.1`, Java 8 (no `.kt`).
21. **Local Storage & Sync** `[CI:storage]`: All EVE local caching and offline-first features MUST use `EveStorage` (`eve_cache4.db` on Telegram `SQLiteDatabase`) + `/api/sync`. New ad-hoc `SharedPreferences` JSON caches and blocking shimmer loaders on cached data are prohibited.
22. **Server Secrecy & Media Rules** `[REVIEW]`: Admin RBAC, D1 queries, `AssetStorage`, scoring, and answer-key secrecy stay server-enforced in `backend/` (no answer keys in offline downloads). Exam `syllabus_url` MUST strictly validate `%PDF-` vault refs separately from `official_syllabus_url`. D1 migrations are append-only.
23. **Zero Secrets** `[CI:secrets]`: Never commit secrets, API keys, PATs, private keys, or `*service-account*.json`.
24. **Upstream Protection** `[CI:upstream_protect]`: Keep GPLv2/upstream headers intact on Telegram files. Hooks inside upstream files MUST be 1–3 lines calling `org.telegram.ui.eve` marked `// EVE-CUT` or `// EVE-SHIM`. Never modify `android/TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java` or `cache4.db`.

## 8. Documentation Governance
25. **Allowed Root Docs & Budgets** `[CI:doc_budget]`: Allowed repo-root markdown docs are strictly `AGENTS.md` (<= 11 KB), `GEMINI.md` (<= 5 lines), `CLAUDE.md` (<= 5 lines), `BUILD_FAILURE_RULES.md`, `EVE_PROJECT_STATE.md` (<= 12 KB, every line <= 200 chars, current state + `Verified-at:`), and `README.md`. HANDOFF.md is retired and MUST NOT exist. Older state lives in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md` with all SHAs and CI URLs preserved.
26. **Doc Path & Rule Sync** `[CI:doc_paths]` `[CI:rule_links]`: Every backtick-quoted repo path in `AGENTS.md` MUST exist on disk, and every `[CI:<id>]` tag in `AGENTS.md` MUST match a registered check in `.github/scripts/verify_agent_governance.py` 1-to-1.

## 9. Contract-First, End-to-End & Base-Commit Gate Integrity
27. **Contract-First Missions (`requires` / `ensures`)** `[REVIEW]`: Every requirement `R#` in future missions MUST specify verifiable preconditions (`requires`) and executable postconditions (`ensures` — unit test or verifier check). Unproven contracts block `CLEAN`.
28. **End-to-End Output Verification** `[REVIEW]`: Code edits are never `CLEAN` until compiled APK CI (`Build Eve APK`) + deployed Worker (when `backend/` changes) + Reviewer GitHub diff Audit Receipt all pass.
29. **Base-Commit Gate Protection** `[CI:gate_integrity]`: Any commit modifying `.github/scripts/**`, `.github/workflows/**`, `AGENTS.md`, `.github/governance_baseline.json`, or `.github/ui_custom_allowlist.txt` MUST include trailer `Gate-Change: <mission id>` and MUST NEVER weaken, skip, or delete checks (`continue-on-error`, `|| true`, `if: false`, `@Ignore`) or raise baseline debt ratchets.

# AGENTS.md — the only rulebook for Eve

Eve: free mock test Android app (`android/` Java 8, `com.eve.app`, official Telegram UI at `21f7d109da6ab3506c9e9577f98c6a38771ab335`, Firebase Auth/FCM) + Cloudflare Worker/D1 (`backend/`). UI text: English only.

## Scope & Workflow
0. Never start work until the prompt's last line is `END OF PROMPT`; if it is missing, reply asking for the rest and change nothing.
1. Work only on the owner's latest mission. Cleanup of what that mission made obsolete is part of the mission.
2. One mission = max 5-6 related changes; split larger work before starting.
3. Before editing, list up to 5 doubts about unclear or unrealistic instructions.
4. If a prompt contradicts the repo, repo truth wins; stop or proceed safely and report the deviation.
5. No unrequested refactors: cleanup is limited to code the current mission made obsolete (replaced code, unused imports/methods/fields/strings/resources/flags, stale comments), proven by 0-caller grep and listed in the commit message; other hygiene goes into `Observations`. Never mass-clean untouched Telegram upstream files.

## Telegram Source & UI Purity
6. Inspect pinned DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`) before porting UI. Screens launch original Telegram Java classes (`org/telegram/ui/`). No XML layouts, Compose, Material, Kotlin UI, `android.widget.CheckBox`, `MENU_REFRESH`, or substitute UIs.
7. EVE code under `android/TMessagesProj/src/main/java/org/telegram/ui/eve/` is Java 8 only (no `.kt` files exist in `android/`). Where Telegram shows chats, Eve shows exams (`title` = exam, `subtitle` = next test, badge = pending tests).
8. Keep GPLv2/upstream headers intact on Telegram files; mark EVE edits with `// EVE-CUT` or `// EVE-SHIM`. New Eve hooks inside Telegram upstream files must be 1 to 3 lines calling into `org/telegram/ui/eve/*`, with all logic living in the `eve` package. Never include Telegram name, logos, or branding in app UI.
9. Verifier facts (`.github/scripts/verify_telegram_port.py`): today `PORT_MANIFEST.json` `files`/`blocks` are empty and `verify_repo_coverage()` still scans retired `app/` (no-op on `android/`). The active automated gate is `verify_admin_ui_purity()` (UI-debt ratchet across `org/telegram/ui/eve/{admin,exams,auth,polls,media,premium}`) plus pinned revision/schema checks.

## Evidence, Git & Docs
10. Work on `main` only (no branches, PRs, force-push, or history rewrite). Delivery: make one local commit per sub-step, then one push and one CI run per mission for low-risk independent sub-steps (use step-wise pushes only when the mission says it is risky or ordered). Verify pushed SHA and Actions run result.
11. Never write "verified", "passed", or "fixed" without running the check and seeing output. Unrun items stay `UNVERIFIED`.
12. Phone runtime checks stay `UNVERIFIED` until the owner provides screenshot/video and logcat; only the owner marks `OWNER ACCEPTED`.
13. Crash fixes require causal frame + failing regression test before minimal fix + rerun.
14. Report format: per-item `DONE`/`PARTIAL`/`NOT DONE` with proof, `UNVERIFIED` list, `Deviations`, and `Observations` (max 5 out-of-scope `file:line` issues, not fixed). Add every mission report's Observations to `docs/OBSERVATIONS.md` and mark any item the mission fixed as `closed`.
15. `EVE_PROJECT_STATE.md`: max 12 KB, every line max 200 chars, max 6 lines per mission, with `## Current Work Position` near top; archive older entries in `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md` without losing SHAs or CI URLs.
16. Keep `HANDOFF.md` <= 30 lines and synced after meaningful milestones.

## Security & Pointers
17. Never commit secrets (`*service-account*.json`, keystores, tokens). Admin RBAC, D1, `AssetStorage`, scoring, and answer secrecy stay server-enforced in `backend/`.
18. CI failure rules live only in `BUILD_FAILURE_RULES.md`. Prompt-writing contract lives only in `GEMINI.md`.
19. Local storage & sync: all EVE local caching and offline-first student features MUST use `EveStorage` (`eve_cache4.db` on official Telegram `org.telegram.SQLite.SQLiteDatabase`) + `/api/sync`. New ad-hoc `SharedPreferences` JSON caches and blocking shimmer loaders on cached data are prohibited.

# AGENTS.md — the only rulebook for Eve

Eve: free mock test / exam prep Android app (Indian govt & entrance exams). Authoritative Android client under `android/` (`android/TMessagesProj` + `android/TMessagesProj_App`, Java 8, official Telegram Android GPLv2 Java UI components), Firebase Auth/FCM, Cloudflare Worker + D1 backend (`backend/`). App UI language is English only.

## Scope
1. The owner's latest message defines the task. Do exactly that and nothing else: no extra redesign, refactor or cleanup.
2. One screen or feature per mission. Continue to the next eligible mission only after applicable engineering gates pass. Record phone-only acceptance separately; it does not block unrelated work.
3. If an instruction is unclear, wrong or would not work in a real app, say so and propose the fix. Do not follow it blindly.

## Telegram source (the only truth for Telegram-style screens)
4. Inspect the official https://github.com/DrKLO/Telegram source at `21f7d109da6ab3506c9e9577f98c6a38771ab335`. Resolve the full dependency closure before importing. No alternate UI implementations.
5. A Telegram-style screen must run the original Telegram Java classes (Fragment/Cells/Components) and their original custom views, physics and animations. EVE modules under `android/TMessagesProj/src/main/java/org/telegram/ui/eve/` are Java 8 only (auth, data, repositories, navigation, UI built strictly with Telegram Java components).
6. Never recreate a Telegram-looking screen with XML, Compose or Material. No Kotlin UI, `android.widget.CheckBox`, `MENU_REFRESH`, or new UI libraries. A copied class that is never launched is not a port.
7. Mapping rule: wherever Telegram shows chats, Eve shows exams (title = exam name, subtitle = next test info, badge = pending tests). Each mission states the exact mapping for its screen.

## Evidence and honesty
8. A screen is ACCEPTED only with all three: (a) a green GitHub Actions run URL, (b) the owner's phone screenshot/video compared to Telegram, (c) no crash in the owner's logcat. Anything else stays OPEN.
9. Never write "verified", "passed" or "fixed" for something you did not actually run. Write `UNVERIFIED` and say why. Every claim about code quotes a file path and line number.
10. Reproduce the crash, retain the first causal application frame, demonstrate a failing regression, then apply the smallest justified fix and rerun. Missing evidence is a blocker for that fix, not a basis for a guess.

## Repo hygiene
11. Delete only files proven obsolete for the screen/task you just finished (grep shows 0 callers). List them in the commit message.
12. `EVE_PROJECT_STATE.md` stays concise (< 300 lines) with `## Current Work Position` near the top. Archive completed history older than the latest completed missions into `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md` without erasing or relabeling historical results.
13. Synchronize `HANDOFF.md` (at most 30 lines) with the state file after meaningful milestones. Before editing, read both, `docs/archive/EVE_PROJECT_STATE_ARCHIVE.md` when historical context is needed, this file, `BUILD_FAILURE_RULES.md`, and `PORT_MANIFEST.json`.
14. Work directly on `main` only. No alternate branch or PR, no force push, no history rewrite. Respect branch protection. Test writes for byte integrity before changing code; read back remote bytes by immutable SHA. Verify the pushed SHA and its Actions result.

## Security (never weaken)
15. No secrets in the repo (service-account JSON, release keystore, tokens). Admin authority is enforced on the Cloudflare Worker backend only (`requirePermission` / `admins` / `OWNER_EMAILS`), never trusted from the client. Do not weaken auth, D1/AssetStorage access controls, scoring, or answer integrity to make a build pass.

## Licensing
16. Eve is open source (GPLv2). Telegram-derived files keep their original authorship and license headers. Do not use the Telegram name, logo, or branding in the app.
17. On any CI failure follow `BUILD_FAILURE_RULES.md`. A mission may make it stricter, never looser.

## Telegram fidelity and port verification
18. Telegram UI fidelity and zero-debt ratchet (`PORT_MANIFEST.json`) are enforced by `.github/scripts/verify_telegram_port.py`, not by comments or agent claims.
19. `VERBATIM`, `CUT`, `SHIM`, `COMPOSED`, `TRANSPLANT`, and `NEW` have precise meanings. Only byte-identical blocks may be called `TRANSPLANT`/`EVE-COPY`; adapted code is `COMPOSED`/`EVE-REF` and must be separately reviewed.
20. Only original pinned Telegram code implements Telegram rendering, sizing, gestures, navigation and animations. A COMPOSED adapter may bind EVE data and events. `EVE-CUT` is deletion-only; `EVE-SHIM` is not an alternate UI. A matching manifest hash alone does not establish provenance or runtime use.
21. A copied class that is not actually reached/launched is not a port. Every screen mission must identify its runtime entry point and verify the original Telegram component classes are used cleanly.
22. Green compilation means only build success, not Telegram fidelity or phone runtime acceptance. Only the owner may mark `OWNER ACCEPTED`.

# AGENTS.md — EVE Rules
Eve: mock-test Android app (com.eve.app), fork of official Telegram Android (DrKLO/Telegram @ 21f7d109da6ab3506c9e9577f98c6a38771ab335, Java 8) + Cloudflare Worker/D1 backend. App UI text is English. Reply to the owner in simple Hinglish.

## 1. Telegram-only law
1. UI, components, animations, themes, dialogs, sheets and lists come ONLY from official Telegram code at the pin.
2. Order: (a) call or subclass the existing Telegram class; (b) if impossible, copy the exact upstream code with its header and record it in PORT_MANIFEST.json; (c) if Telegram has nothing suitable, stop that item, show the search you ran and ask the owner. Hooks inside Telegram files are marked // EVE-CUT or // EVE-SHIM.
3. No look-alike or redesigned components. No new library, SDK, service, icon, animation or asset without OWNER-OK.
4. Eve-only logic with no Telegram equivalent (exams, scoring, API calls, backend) may be written: keep it minimal and use Telegram utilities where they exist.
5. OWNER-OK counts only when the owner writes it, for the named item only.
6. Every UI screen/helper edit in `org/telegram/ui/eve/` MUST match its pinned DrKLO/Telegram reference screen (`SettingsActivity.java` for plain lists, `StatisticActivity.java` for ViewPager/tabbed screens, `AlertDialog.java` for dialogs) on 6 checkpoints: (1) view hierarchy & Z-order, (2) `clipChildren`/`clipToPadding`, (3) `setListViewParams` margin preservation (never overwritten by `addView`), (4) transparent list background (background on root view only), (5) `WindowInsets` handling, and (6) `simpleGlass` + `getListViewForSimpleGlass()` wiring.

## 2. Critic mode (always on)
7. No flattery and no blind agreement. If a request is wrong, risky, unclear or weaker than what real apps do, say so with evidence and offer a better option. Then follow the owner's decision.
8. Cover loading, empty, error, offline, back press, rotation and dark mode.
9. After each task give up to 3 suggestions (benefit, effort, risk). Never build them without approval.

## 3. Work
10. A plain Hinglish request is enough. Ask only when a wrong guess would cause damage; otherwise state the assumption and continue.
11. Read the real code and pinned Telegram source before editing. Fix root causes, no guesses.
12. Finish the whole request including what it needs to compile and work. Delete replaced code. No TODOs or dead code.

## 4. Delivery
13. Only main. No branches, pull requests, merge requests, force-push or history rewrite.
14. Before pushing run `python3 .github/scripts/verify_rules.py --repo-root .` (and `npm run build && npm test` only if `backend/` changed); CI enforces `verify_telegram_port.py`.
15. Commit, push to origin/main, then run `gh run watch <run_id> --exit-status` and wait for CI to finish. Never report done until CI for the pushed SHA is GREEN; if red, read the real error, fix it, re-verify, and push again.
16. At the start of the next task check the last main CI once. If red, read the first real error and fix it first; rerun once for infrastructure failures.
17. Report: changes, files, commit SHA, checks run with results, what is NOT verified, suggestions. Never claim anything works unless you ran it. Phone behaviour is unverified until the owner confirms.
18. If a push is rejected or something needs the owner, report BLOCKED with the exact error.

## 5. Safety
19. No secrets in the repo. Answer keys, admin rights and scoring stay server-side. D1 migrations are append-only.
20. Never weaken tests, checks or baselines to get green.
21. Deploy only when the owner asks and CI for that SHA is green.
22. Never modify MessagesStorage.java or cache4.db. Offline data uses EveStorage. Keep GPL headers. No Telegram logo or branding.
23. Keep pinned toolchain versions unless OWNER-OK.

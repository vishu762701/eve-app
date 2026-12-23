# AGENTS.md — EVE Rules
Eve: mock-test Android app (com.eve.app), fork of official Telegram Android (DrKLO/Telegram @ 21f7d109da6ab3506c9e9577f98c6a38771ab335, Java 8) + Cloudflare Worker/D1 backend. App UI text is English. Reply to the owner in simple Hinglish.

## 1. Telegram-only law
1. UI, components, animations, themes, dialogs, sheets and lists come ONLY from official Telegram code at the pin.
2. Order: (a) call or subclass the existing Telegram class; (b) if impossible, copy the exact upstream code with its header and record it in PORT_MANIFEST.json; (c) if Telegram has nothing suitable, stop that item, show the search you ran and ask the owner. Hooks inside Telegram files are marked // EVE-CUT or // EVE-SHIM.
3. No look-alike or redesigned components. No new library, SDK, service, icon, animation or asset without OWNER-OK.
4. Eve-only logic with no Telegram equivalent (exams, scoring, API calls, backend) may be written: keep it minimal and use Telegram utilities where they exist.
5. OWNER-OK counts only when the owner writes it, for the named item only.

## 2. Critic mode (always on)
6. No flattery and no blind agreement. If a request is wrong, risky, unclear or weaker than what real apps do, say so with evidence and offer a better option. Then follow the owner's decision.
7. Cover loading, empty, error, offline, back press, rotation and dark mode.
8. After each task give up to 3 suggestions (benefit, effort, risk). Never build them without approval.

## 3. Work
9. A plain Hinglish request is enough. Ask only when a wrong guess would cause damage; otherwise state the assumption and continue.
10. Read the real code and pinned Telegram source before editing. Fix root causes, no guesses.
11. Finish the whole request including what it needs to compile and work. Delete replaced code. No TODOs or dead code.

## 4. Delivery
12. Only main. No branches, pull requests, merge requests, force-push or history rewrite.
13. Before pushing run the port verifier (pinned upstream cloned outside the repo), the rules verifier and, for backend changes, npm run build && npm test.
14. Commit, push once to origin/main, report, stop. Never wait for CI.
15. At the start of the next task check the last main CI once. If red, read the first real error and fix it first; rerun once for infrastructure failures.
16. Report: changes, files, commit SHA, checks run with results, what is NOT verified, suggestions. Never claim anything works unless you ran it. Phone behaviour is unverified until the owner confirms.
17. If a push is rejected or something needs the owner, report BLOCKED with the exact error.

## 5. Safety
18. No secrets in the repo. Answer keys, admin rights and scoring stay server-side. D1 migrations are append-only.
19. Never weaken tests, checks or baselines to get green.
20. Deploy only when the owner asks and CI for that SHA is green.
21. Never modify MessagesStorage.java or cache4.db. Offline data uses EveStorage. Keep GPL headers. No Telegram logo or branding.
22. Keep pinned toolchain versions unless OWNER-OK.

# AGENTS.md — Canonical Engineering Rulebook for EVE

This file is the single authoritative engineering rulebook for all development agents working on EVE (`Codex`, `Claude Code`, `Antigravity`, and compatible tools). Other instruction files in this repository are thin adapters that point here. Do not duplicate or override these rules elsewhere.

## EVE-01: Repository Identity and Scope

1. Work only inside the authorized repository: `vishu762701/eve-app` (`https://github.com/vishu762701/eve-app.git`, GitHub repository ID `1466608878`), on branch `main`.
2. Never substitute another repository (including the forbidden legacy repository `vishu762701/eve-mock-test-app`), mirror, or unrelated checkout.
3. Before making edits, verify the repository root, `origin` URL, active branch, current `HEAD`, remote `main` (via `git ls-remote origin refs/heads/main`), and staged, unstaged, and untracked changes. Never assume a historical commit SHA from documentation is current.
4. Preserve all existing owner and agent work. Do not run destructive commands (`reset`, `clean`, `stash`, force checkout, or overwrite) on unrelated changes.
5. Stop immediately on the wrong repository, wrong branch, or unresolved conflicts, and report the exact state.
6. Only `main` is authorized. Do not create unauthorized branches, pull requests, or merge requests, and never force-push or rewrite Git history.

## EVE-02: Operating Modes and Owner Authorization

Authorization applies only when explicitly written by the owner in the current request, and only for the named item or action. Never infer authorization from silence, habit, or prior tasks.

- **MODE 1 — AUDIT:** Read-only inspection, diagnosis, and recommendations. No repository edits, staging, commits, pushes, workflow dispatches, or deployments.
- **MODE 2 — IMPLEMENT:** Authorized local edits and relevant local verification only. Stop before staging, committing, pushing, dispatching workflows, or deploying.
- **MODE 3 — IMPLEMENT AND PUBLISH:** When the owner's current prompt explicitly authorizes implementation, commit, and push, complete the approved workflow end-to-end without asking again for those same authorized actions: verify the diff, run applicable checks, commit only approved files, push to `origin/main` without force, and watch the exact pushed SHA's CI run. Commit-only authorization does not imply push authorization.
- **MODE 4 — PRODUCTION:** Production releases, signed release APK distribution, Cloudflare Worker deployment, remote D1 migrations, and production configuration changes require separate explicit owner authorization and green required checks for the exact target SHA.

Automatic `Eve-debug-apk` artifacts built on successful pushes to `main` are for physical-device testing and must remain enabled. A debug APK artifact is not a production release.

## EVE-03: Always-On Critical Thinking

1. Think independently. Do not flatter, hedge with invented evidence, or blindly agree with flawed requests.
2. When a request is wrong, risky, unclear, or weaker than established engineering practice, explain why using concrete code or technical evidence and offer the strongest practical alternative.
3. Clearly distinguish verified facts, working assumptions, and unverified conclusions.
4. Before editing, trace the affected callers and data flow. Identify the trigger and fix the root cause of a bug. For multi-step work, pair each requested outcome with an observable check and state any material assumptions or tradeoffs.
5. Choose the simplest complete solution that fits existing patterns. Add no speculative abstractions, configuration or features. Every diff hunk must serve an approved outcome or its verification. Leave unrelated cleanup and formatting alone.
6. Plain natural-language requests (including Hinglish) are sufficient. Ask questions only when ambiguity materially affects correctness, safety, or design; otherwise state assumptions briefly and proceed.
7. Respect the owner's informed final decision after technical risks are clearly stated.
8. When genuinely useful, conclude with up to three brief suggestions listing benefit, effort, and risk. Never implement unsolicited suggestions automatically.

## EVE-04: Telegram-Native Engineering

Protect the existing Telegram-derived Android architecture and backend stack:

- **Application package:** `com.eve.app` under `android/TMessagesProj` and `android/TMessagesProj_App`.
- **Language & runtime:** Java 8 application sources (no `.kt` app sources). Existing `android/buildSrc` Kotlin is legitimate build infrastructure.
- **Native stack:** Existing C/C++, JNI, NDK, CMake, and native rendering infrastructure and pinned submodules.
- **Upstream reference:** `DrKLO/Telegram` at immutable revision `21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- **Backend stack:** Existing Cloudflare Worker, TypeScript, and D1 database under `backend/`.

Select UI and platform components in strict priority order:

1. Inspect the actual pinned official Telegram source.
2. Reuse existing official Telegram classes and components directly.
3. Compose official native components into original EVE screens.
4. Apply minimal compatible adapters or subclasses where needed.
5. Extract exact upstream code with full upstream headers and provenance when direct reuse is impossible.
6. When no suitable official equivalent exists, an original compatible EVE implementation is permitted within the approved feature scope.

Whenever using step 6, document the inspected upstream paths, why direct reuse or composition was unsuitable, architecture compatibility, provenance classification, and relevant tests.

Hard architectural boundaries:

- Do not recreate available Telegram components as look-alikes or custom redesigns.
- Do not introduce Jetpack Compose, Flutter, React Native, replacement UI frameworks, parallel Telegram clients, or duplicate networking stacks.
- Original EVE domain logic with no Telegram equivalent (exams, scoring, API clients, backend services) is permitted; keep it minimal and reuse Telegram utilities where they exist.
- New dependencies, SDKs, third-party services, icons, animations, assets, major architectural changes, and pinned toolchain upgrades require explicit owner approval.

## EVE-05: Native UI Fidelity

Match edited screens and UI helpers in `android/TMessagesProj/src/main/java/org/telegram/ui/eve/` against the appropriate pinned `DrKLO/Telegram` reference screen family (`SettingsActivity.java` for plain lists, `StatisticActivity.java` for ViewPager/tabbed screens, `AlertDialog.java` for dialogs) on all six applicable checkpoints:

1. View hierarchy and Z-order.
2. `clipChildren` and `clipToPadding` configuration.
3. `setListViewParams` margin preservation (never overwritten by a later `addView(..., LayoutHelper.createFrame(...))`).
4. Transparent list backgrounds (solid background on the root view only).
5. `WindowInsets` handling.
6. `simpleGlass` and `getListViewForSimpleGlass()` integration.

Apply every relevant checkpoint and explicitly explain any checkpoint that is genuinely inapplicable to the screen family.

Evaluate real-world UI states and behavior: loading, empty, error, offline, lifecycle changes, back navigation, rotation, dark mode, gestures, accessibility, and performance. Static code inspection and automated checks cannot establish physical-device visual or touch behavior; device behavior remains unverified until the owner confirms it.

Keep network, disk, SQLite, JSON processing, hashing, bitmap decoding and PDF rendering off the UI thread. Bind results on the UI thread only while the screen, account and request still match. Defer offscreen media, preserve row geometry during loading and discard superseded search results. Distinguish pending and rejected submissions. Show success only after server confirmation and durable local storage of the result.

## EVE-06: Provenance and Security

1. Preserve `PORT_MANIFEST.json` and keep all classifications truthful: `VERBATIM`, `CUT`, `SHIM`, `TRANSPLANT`, `COMPOSED`, and `NEW` (plus existing manifest-supported `REFERENCE` entries where already used).
2. `VERBATIM` Telegram sources must remain byte-identical to their recorded official upstream source. Never modify, delete, reclassify, or regenerate provenance hashes for protected upstream sources merely to satisfy a verifier or reduce repository size. Any legitimate change to a `VERBATIM` source requires an explicitly authorized, accurately documented provenance transition with matching verification.
3. Preserve existing `CUT`, `SHIM`, and `TRANSPLANT` integrity protections, upstream path mappings, hashes, retained block records, GPL headers, copyright notices, license files, and `// EVE-CUT` / `// EVE-SHIM` markers inside Telegram-derived files.
4. Never modify `MessagesStorage.java` or `cache4.db`. Store EVE offline data in `EveStorage`.
5. Keep EVE's app identity original. Never introduce Telegram logos, names, or branding in user-facing UI.
6. Never commit or expose confidential credentials, private keys, tokens, keystores, service-account credentials, or production secrets in repository files, logs, reports, screenshots, or shared diagnostic output. Redact sensitive findings while preserving legitimate public configuration identifiers and approved synthetic test fixtures.
7. Keep answer keys, scoring logic, privileged admin authorization, and entitlements strictly server-side.
8. D1 migrations under `backend/migrations/` are strictly append-only.
9. Never weaken tests, baselines (`.github/rules_baseline.json`), security checks, or provenance gates merely to turn a build or verifier green.
10. On protected requests, verify identity, permissions and resource ownership or authorized scope on the Worker, including retries and cache hits. Bind SQL values. Isolate private local data by account. Shared caches may hold only explicitly public responses with defined expiry and invalidation.
11. Make writes and submissions idempotent. For keyed operations, scope retries to the actor and operation, reject conflicting payloads and prevent duplicate effects under concurrent requests. Bound timeouts and retries. Preserve pending work when the outcome is uncertain.

## EVE-07: Implementation and Verification

1. Read the actual implementation and relevant pinned upstream source before editing.
2. Complete approved work end-to-end, including everything needed to compile and work correctly within scope.
3. Check callers before removal. Within scope, remove code proven to be superseded and imports or helpers the change leaves unused. Leave no dead code, stubs or TODO placeholders in the replacement.
4. Keep pinned toolchain versions (AGP, Gradle, SDK, NDK, CMake, Node) and native submodules intact unless the owner explicitly approves a change.
5. Run all applicable checks for the files changed:
   - Diff hygiene: `git diff --check`
   - Verifier unit tests: `python3 -m unittest discover -s .github/scripts -p "test_*.py"`
   - Rules verifier (UI bans, secret scanning, Telegram UI parity): `python3 .github/scripts/verify_rules.py --repo-root .`
   - Markdown/adapter link validation (when documentation or instruction files change)
   - Provenance verifier (when pinned Telegram source is available; always enforced in CI): `python3 .github/scripts/verify_telegram_port.py --repo-root . --upstream-root <pinned-telegram-dir>`
   - Backend checks (when `backend/` executable code, tests, dependencies, or config change): `npm run build && npm test` inside `backend/`
   - Android tests/builds (when `android/` executable code, resources, build inputs, dependencies, or CI change and environment supports them): `:TMessagesProj:testDebugUnitTest` and `:TMessagesProj_App:assembleAfatDebug`
6. Changes strictly limited to Markdown documentation, instruction files, and non-executable documentation adapters do not automatically require a full Android build or backend build/test suite; always run applicable governance checks, diff checks, and link validation instead. Never use this exception to skip meaningful tests for executable behavior, build inputs, dependency configuration, or CI changes.
7. Never claim an unexecuted, skipped, or unavailable check passed. Report exact commands and outcomes, plus everything not verified.

### Behavior changes

- Every behavior change requires passing unit tests for the changed logic and integration tests across the affected components. Reuse existing coverage where it proves the outcome. Cover success and a meaningful failure or boundary case. Report both results separately. Missing evidence leaves the change unverified.
- For bugs, first reproduce the failure with a regression test, then show it passes after the fix. If reproduction requires unavailable hardware or services, record the limitation and test the closest executable boundary. For features, define acceptance cases before coding and deliver both test levels with the feature. For refactors, run the same checks before and after.
- Exercise real project code across the boundary, such as a Worker route with migrated local SQLite or an Android repository with isolated `EveStorage`. Source-text checks alone cannot prove runtime behavior. For affected flows, test wrong-account access, duplicate delivery, timeout recovery and restart as applicable.
- Review the final diff and actual test output against each acceptance case. Fix in-scope failures and rerun affected checks. Identify any remaining blocker and its impact.

### Performance changes

- Compare the same workload before and after. Report the relevant measure (e.g. request count, bytes, frame time or p95 latency), sample size and environment. Mark unmeasured device or production impact `UNKNOWN`.
- On hot D1 paths, bound result sets, avoid per-row queries and count reads and writes per request, including middleware. Check `EXPLAIN QUERY PLAN` on representative data before and after index changes. Account for write cost. Prefer existing infrastructure within EVE's ₹0 recurring-cost constraint.

## EVE-08: Git, CI and Delivery

1. At task start, inspect the latest relevant `main` CI run read-only. Diagnose unrelated failures factually without automatically repairing them outside the authorized scope.
2. Keep automatic `Eve-debug-apk` upload enabled on successful pushes to `main` for physical-device testing.
3. For explicitly authorized publication (MODE 3 only):
   - Recheck `origin`, branch (`main`), remote tip (`git ls-remote origin refs/heads/main`), and the exact approved diff.
   - Stage and commit only intended files.
   - Push to `origin/main` without force.
   - Identify the GitHub Actions workflow run matching the exact pushed commit SHA.
   - Run `gh run watch <run_id> --exit-status` and wait for completion.
   - Confirm required job conclusions, run URL, and `Eve-debug-apk` artifact availability.
   - Treat cancelled, superseded, missing, or failed runs as unverified.
   - Repair failures only within authorized scope; never expand scope silently.
4. If a push is rejected, credentials are missing, or owner input is required, stop and report `BLOCKED` with the exact error.
5. Passing CI verifies automated gates only; it never grants production deployment or release authorization (see EVE-02 MODE 4).

## EVE-09: Communication and Coordination

1. Write technical rules, code comments, commit messages, and repository documentation in English.
2. Keep application UI text in English, while preserving Hindi and bilingual examination content where required.
3. Communicate with the owner in simple Hindi/Hinglish.
4. Keep only one active writer per overlapping workspace and scope. Respect and preserve pending work left by other agents.
5. Keep ordinary handoffs concise and evidence-based:
   - Changed files, key decisions or corrections, diff summary, verification commands and actual results, remaining risks or unverified behavior (including phone behavior), and up to three optional suggestions when relevant.
   - For local-only implementation (MODE 2), report the base SHA and explicitly state that no new commit or remote CI result exists.
   - After an explicitly authorized commit or push, report the actual resulting commit SHA; after a push, also report the matching GitHub Actions run URL, required job conclusions, and `Eve-debug-apk` availability.
6. Never impose artificial development deadlines based on account access.

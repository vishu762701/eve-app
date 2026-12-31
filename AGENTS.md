# AGENTS.md — Canonical Engineering Rulebook for EVE

This file is the single authoritative engineering rulebook for all development agents working on EVE (`Codex`, `Claude Code`, `Antigravity`, and compatible tools). Other instruction files in this repository are thin adapters that point here. Do not duplicate or override these rules elsewhere. Security architecture, trust boundaries, the `S1`–`S35` control matrix, and post-quantum readiness live in [THREAT-MODEL.md](THREAT-MODEL.md).

## EVE-01: Repository Identity and Scope

1. Work only inside the authorized repository: `vishu762701/eve-app` (`https://github.com/vishu762701/eve-app.git`, GitHub repository ID `1466608878`), on branch `main`.
2. Never substitute another repository (including the forbidden legacy repository `vishu762701/eve-mock-test-app`), mirror, or unrelated checkout.
3. Before making edits, verify the repository root, `origin` URL, active branch, current `HEAD`, remote `main` (via `git ls-remote origin refs/heads/main`), and staged, unstaged, and untracked changes. Never assume a historical commit SHA from documentation is current.
4. Preserve all existing owner and agent work. Do not run destructive commands (`reset`, `clean`, `stash`, force checkout, or overwrite) on unrelated changes.
5. Stop immediately on the wrong repository, wrong branch, or unresolved conflicts, and report the exact state.
6. Only `main` is authorized. Do not create unauthorized branches, pull requests, or merge requests, and never force-push or rewrite Git history.

## EVE-02: Operating Modes and Owner Authorization

Authorization applies only when explicitly written by the owner in the current request, and only for the named item or action. Never infer authorization from silence, habit, or prior tasks. Once authorized, execute the approved scope end-to-end without repeating approval prompts for those same actions.

- **MODE 1 — AUDIT:** Read-only inspection, diagnosis, and recommendations. No repository edits, staging, commits, pushes, workflow dispatches, or deployments.
- **MODE 2 — IMPLEMENT:** Authorized local edits and relevant local verification only. Stop before staging, committing, pushing, dispatching workflows, or deploying.
- **MODE 3 — IMPLEMENT AND PUBLISH:** When the owner's current prompt explicitly authorizes implementation, commit, and push, verify the diff, run applicable checks, commit only approved files, push to `origin/main` without force, and watch the exact pushed SHA's CI run. Commit-only authorization does not imply push authorization.
- **MODE 4 — PRODUCTION:** Production releases, signed release APK distribution, signing-key changes, credential rotation, Cloudflare Worker deployment, remote D1 migrations, and production configuration changes require separate explicit owner authorization and green required checks for the exact target SHA.

Automatic `Eve-debug-apk` artifacts built on successful pushes to `main` are for physical-device testing and must remain enabled. A debug APK artifact is not a production release.

## EVE-03: Always-On Critical Thinking & Evidence-Based Review

1. Think independently. Challenge unnecessary complexity, duplicated mechanisms, conflicting instructions, and unsupported assumptions using concrete code or technical evidence.
2. Separate **confirmed implementation** (observed code/test output), **expected requirements**, and **unknown behavior** (unexecuted, hardware-dependent, or production-only).
3. Before editing, trace affected callers, data flow, and trust boundaries (`TB-1`–`TB-7` in [THREAT-MODEL.md](THREAT-MODEL.md)). Fix root causes, not symptoms. Consolidate related findings that share a root cause. For multi-step work, pair each requested outcome with an observable check and state material assumptions or tradeoffs.
4. Choose the simplest complete solution that fits existing patterns. Add no speculative abstractions, redundant frameworks, or unrelated refactors. Every diff hunk must serve an approved outcome or its verification; leave unrelated cleanup and formatting alone.
5. Plain natural-language requests (including Hinglish) are sufficient. Ask questions only when ambiguity materially affects correctness, safety, or design; otherwise state assumptions briefly and proceed.
6. Keep one implementation writer per overlapping workspace. Never represent sequential same-context self-review as independent agent verification; obtain independent evidence review when genuinely available.
7. Respect the owner's informed final decision after technical risks are clearly stated. Conclude with up to three optional suggestions (benefit, effort, risk) only when genuinely useful; never implement unsolicited suggestions automatically.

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
6. When no suitable official equivalent exists, an original compatible EVE implementation is permitted within the approved feature scope (document inspected upstream paths, rationale, architecture compatibility, provenance classification, and tests).

Hard boundaries: no Jetpack Compose, Flutter, React Native, custom look-alike Telegram widgets, parallel networking/TLS stacks, or unapproved dependencies/SDK/toolchain upgrades. Keep the architecture compatible with 10M+ students, 100K–200K simultaneous users as a design objective (never claimed as measured capacity without evidence), 3–4 GB RAM Android phones, API 23+, unstable 3G/4G/CGNAT networks, Indian and international exams, and strict ₹0 additional recurring cost.

## EVE-05: Native UI Fidelity

Match edited screens and UI helpers in `android/TMessagesProj/src/main/java/org/telegram/ui/eve/` against the appropriate pinned `DrKLO/Telegram` reference family (`SettingsActivity.java`, `StatisticActivity.java`, or `AlertDialog.java`) on all six applicable checkpoints:

1. View hierarchy and Z-order.
2. `clipChildren` and `clipToPadding` configuration.
3. `setListViewParams` margin preservation (never overwritten by a later `addView(..., LayoutHelper.createFrame(...))`).
4. Transparent list backgrounds (solid background on the root view only).
5. `WindowInsets` handling.
6. `simpleGlass` and `getListViewForSimpleGlass()` integration.

Explicitly note any checkpoint genuinely inapplicable to the screen family. Evaluate loading, empty, error, offline, lifecycle, back navigation, rotation, dark mode, gestures, accessibility, and performance. Static checks never replace physical-device confirmation.

Keep network, disk, SQLite, Keystore, cryptographic, JSON, hashing, bitmap, and PDF work off the UI thread. Bind results only while screen, account, and request generation still match. Defer offscreen media, preserve row geometry during loading, and discard superseded search results. Distinguish pending vs rejected submissions; report success only after server confirmation and durable local storage.

## EVE-06: Provenance, Security and Crypto-Agility

1. Preserve `PORT_MANIFEST.json` with truthful classifications (`VERBATIM`, `CUT`, `SHIM`, `TRANSPLANT`, `COMPOSED`, `NEW`, and existing `REFERENCE` entries). `VERBATIM` files stay byte-identical to upstream — never modify, delete, reclassify, or regenerate provenance hashes for protected upstream sources merely to satisfy a verifier or reduce repository size. Preserve GPL headers, copyright notices, license files, `// EVE-CUT` / `// EVE-SHIM` markers, and retained block records.
2. Never modify `MessagesStorage.java` or `cache4.db`. Store EVE offline data in `EveStorage`. Keep EVE branding original (no Telegram names or logos in user-facing UI).
3. Never commit, log, prompt, or expose secrets, private keys, tokens, keystores, service-account credentials, or student data (`S1`–`S4`, `S29`, `S35`). Keep `.env*`, `*.jks`, and `*service-account*.json` ignored; distinguish public identifiers from secrets (`S2`). Document credential exposure response inside [THREAT-MODEL.md](THREAT-MODEL.md).
4. Enforce server-authoritative auth, RBAC, ownership, answer keys, scoring, pricing, and entitlements (`S5`–`S15`, `S25`). On protected requests, verify RS256 Firebase tokens, v2 Student JWTs, D1 `admins`/`admin_rights`, `disabled` flags, and resource ownership/scope, including retries and cache hits. Bind all SQL values (`S16`), validate server-side inputs/uploads/paths (`S17`–`S21`), and keep D1 migrations under `backend/migrations/` strictly append-only. **Isolate private local data by account; shared caches may hold only explicitly public responses with defined expiry and invalidation.**
5. **Make writes, submissions, and webhooks authentic and idempotent (`S26`).** For keyed operations, scope retries to the actor and operation, reject conflicting retry payloads, and prevent duplicate concurrent effects. **Enforce bounded network timeouts and retries, and preserve pending work when outcomes are uncertain.** Reuse existing `rateLimiter.ts` with CGNAT fairness (`S23`), bound AI/document/external resources (`S24`), and treat retrieved pages, PDFs, OCR, user content, and AI outputs strictly as untrusted data (`S27`–`S28`).
6. Protect persisted native student session material with platform Keystore authenticated encryption (API 23+ compatible, no keys stored alongside ciphertext, no silent fallback to new plaintext persistence, no destructive alias deletion on ambiguous Keystore errors). Keep private responses (including protected diagnostics) `Cache-Control: no-store`, production errors safe (`S30`), CORS aligned with actual auth transport (`S31`), browser OAuth CSRF intact (`S22`), and headers compatible with embedded WebViews (`S32`).
7. **Post-quantum readiness & crypto-agility:** Use maintained platform and provider cryptography exclusively — never custom primitives. Recognize NIST FIPS 203 (ML-KEM), FIPS 204 (ML-DSA), hybrid TLS `X25519MLKEM768` (opportunistic only; never force PQC-only or break API 23+ devices), and established symmetric encryption (AES-256-GCM) for local storage. Never claim TLS 1.3 alone proves hybrid negotiation. Do not create/rotate signing keys without explicit owner authorization.
8. Never weaken tests, `.github/rules_baseline.json`, security checks, or provenance gates to turn a build green.

## EVE-07: Implementation and Verification

1. Read the actual implementation and relevant pinned upstream source before editing. Complete approved work end-to-end. Check callers before removal; within scope, remove proven superseded code, redundant paths, and unused imports (`S34`). Leave no dead code, stubs, or TODO placeholders in the replacement.
2. Keep pinned toolchain versions (AGP, Gradle, SDK, NDK, CMake, Node) and native submodules intact unless the owner explicitly approves a change. Use reproducible backend dependency installation via `backend/package-lock.json` (`npm ci`) in CI (`S33`).
3. Apply **risk-proportionate verification** across the actual diff (inspecting full diffs including untracked files):
   - **Routine docs/wording:** `git diff --check`, governance checks, and Markdown/adapter link validation. Never use this exception to skip tests for executable code, build inputs, dependencies, or CI changes.
   - **Executable code/tests/deps/CI:**
     - `git diff --check`
     - `python3 -m unittest discover -s .github/scripts -p "test_*.py"`
     - `python3 .github/scripts/verify_rules.py --repo-root .` (pass `--base-sha <sha>` when verifying baseline ratchet)
     - `python3 .github/scripts/verify_telegram_port.py --repo-root . --upstream-root <pinned-telegram-dir>` (when upstream is available; always enforced in CI)
     - Backend: `npm run build && npm test` inside `backend/` (plus `npm ci` when dependency policy changes)
     - Android: `:TMessagesProj:testDebugUnitTest` and `:TMessagesProj_App:assembleAfatDebug` (when environment supports them)
   - **Cross-layer / high-risk changes** (auth, storage, ownership, entitlements, security, deploy): require integration evidence across real boundaries plus independent final evidence review when genuinely available (never same-context self-review presented as independent).
4. **Behavior changes:** Every behavior change requires passing unit tests for the changed logic and integration tests across real component boundaries (such as a Worker route with migrated local SQLite or an Android repository with isolated `EveStorage`), reported separately. Source-text checks alone cannot prove runtime behavior. Cover success and failure/boundary cases, and for affected flows test **wrong-account access, account switching, duplicate delivery, timeout recovery, cold restart, and crash recovery**. For confirmed bugs, reproduce the failure before repair where executable (if unavailable, record the limitation and test the closest executable boundary). Never claim an unexecuted, skipped, or unavailable check passed.
5. **Performance changes:** Compare matching workloads before and after, report sample size and environment, and mark unmeasured device/production impacts `UNKNOWN`. **On hot D1 paths, bound result sets, avoid per-row query patterns, count reads and writes per request including middleware, and capture representative `EXPLAIN QUERY PLAN` evidence before and after index changes.** Account for write cost within EVE's ₹0 recurring-cost constraint.

## EVE-08: Git, CI and Delivery

1. At task start, inspect the latest relevant `main` CI run read-only. Diagnose unrelated failures factually without repairing them outside scope.
2. Keep automatic `Eve-debug-apk` upload enabled on successful pushes to `main`.
3. For explicitly authorized publication (MODE 3 only): recheck `origin`, branch (`main`), remote tip (`git ls-remote origin refs/heads/main`), and exact approved diff; commit only intended files; push to `origin/main` without force; watch the exact pushed SHA's workflow run (`gh run watch <run_id> --exit-status`); confirm required job conclusions, run URL, and `Eve-debug-apk` availability. Treat cancelled, superseded, missing, or failed runs as unverified. Repair failures only within authorized scope; never expand scope silently.
4. If push is rejected, credentials are missing, or owner input is needed, stop and report `BLOCKED` with the exact error. Passing CI never grants MODE 4 production deployment authorization.

## EVE-09: Communication and Coordination

1. Write technical rules, code comments, commit messages, and repository documentation in English.
2. Keep application UI text in English, preserving Hindi and bilingual examination content where required.
3. Communicate with the owner in simple Hindi/Hinglish.
4. Respect pending work left by other agents. Keep handoffs concise and evidence-based: changed files, key decisions, diff summary, exact verification commands/outcomes, remaining unknowns (including device/production), and up to three optional suggestions when relevant.
5. For MODE 2 local-only work, report the base SHA and explicitly state that no new commit or remote CI result exists. For MODE 3, report the resulting commit SHA, CI run URL, job conclusions, and `Eve-debug-apk` availability.

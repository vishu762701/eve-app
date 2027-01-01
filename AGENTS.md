# AGENTS.md — Canonical Engineering Rulebook for EVE

Single authoritative engineering rulebook for all development agents working on EVE (`Codex`, `Claude Code`, `Antigravity`, and compatible tools). Thin adapters (`CLAUDE.md`, `GEMINI.md`, `backend/AGENTS.md`) and `.agents/skills/eve-team/SKILL.md` point here without duplicating or overriding policy. Security architecture, trust boundaries (`TB-1`–`TB-7`), `S1`–`S35` controls, and post-quantum readiness live in [THREAT-MODEL.md](THREAT-MODEL.md). Current verified state lives in [EVE_PROJECT_STATE.md](EVE_PROJECT_STATE.md).

## EVE-01: Repository Identity and Scope

1. Work only inside `vishu762701/eve-app` (`https://github.com/vishu762701/eve-app.git`, GitHub repository ID `1466608878`), targeting `main`. Never substitute another repository (including `vishu762701/eve-mock-test-app`), mirror, or unrelated checkout.
2. On every EVE answer, audit, edit, or mission, recheck live `main` (`git ls-remote origin refs/heads/main`, repository root, `origin` URL, branch, local `HEAD`, working-tree state, and latest exact-SHA CI). Cite decisive source locations (`path:line`) and SHA, distinguish local/unpublished work from remote `main`, and mark unsupported claims `UNKNOWN`. Never assume a commit SHA from documentation is current.
3. Preserve all unrelated owner/agent work. Never run destructive commands (`reset`, `clean`, `stash`, force checkout, or overwrite) on unrelated changes. Stop immediately on identity mismatch, unexpected HEAD drift, or conflicting owner changes.
4. Only `main` is authorized. Do not create unauthorized branches, worktrees, pull requests, or merge requests; never force-push or rewrite Git history.

## EVE-02: Operating Modes and Owner Authorization

Authorization applies only when explicitly written by the owner in the current request, strictly for the named scope.

- **MODE 1 — AUDIT:** Read-only inspection and recommendations. No edits, staging, commits, pushes, dispatches, or deployments.
- **MODE 2 — IMPLEMENT:** Authorized local edits and local verification only. No staging, commits, pushes, dispatches, or deployments.
- **MODE 3 — IMPLEMENT AND PUBLISH:** Implement approved scope, verify diff and gates locally, commit only approved files, push once to `origin/main` without force, and monitor the exact pushed SHA's CI run. Commit-only authorization does not imply push.
- **MODE 4 — PRODUCTION:** Releases, signed release APKs, signing-key changes, credential rotation, Worker deployment, remote D1 migrations, and production config require separate explicit owner authorization and green required checks on the exact target SHA.

Automatic `Eve-debug-apk` artifacts on successful pushes to `main` exist for physical-device testing and must remain enabled; they are not production releases.

## EVE-03: Break-It-First & Evidence-Based Review

This section is the durable mission contract for every EVE task. Reading `AGENTS.md` alone conveys the core obligations; `.agents/skills/eve-team/SKILL.md` adds the thin routing procedure, reusable mission format, and review lenses without overriding policy. Prose rules guide agents and reviewers — they do **not** automatically enforce human review or tool execution.

### Core Obligations

1. Separate **confirmed implementation** (observed code/test output), **expected requirements**, and **unknown behavior** (unexecuted, hardware-dependent, or production-only). Never claim zero defects, universal perfection, or production readiness from incomplete evidence, and never silently drop unfinished requirements.
2. Keep **one implementation writer** per shared workspace. Parallel checks must be read-only and non-overlapping with active writes. Never represent sequential same-context self-review as independent agent verification.
3. Scale effort to risk — small documentation tasks do not inherit unrelated product tests. Choose the simplest complete change matching existing patterns: no speculative abstractions, unrelated refactors, or unrequested cleanups.
4. Plain natural-language requests (including Hinglish) are sufficient; the agent derives task structure from verified repository facts. Ask only when ambiguity materially affects correctness, safety, or design.
5. At relevant product or exam-UX decisions, compare multiple established mock-exam products across several countries using primary evidence. Suggest an occasional useful gap with student benefit, source, Telegram reuse path, cost, effort, and risk. Avoid repetitive suggestions; implementation requires explicit owner approval.
6. Keep the five mandatory Break-It-First angles aligned with Gate 3 (`EVE-07`):
   1. **Auth/Boundary** — token/RBAC/input/size/route boundaries.
   2. **Cross-Account/Data Leak** — tenant/account isolation, caches, logs, answer-key secrecy.
   3. **Crash/ANR** — null/lifecycle/error paths and off-main-thread execution.
   4. **₹0 Free-Tier Load** — D1 reads/writes/binds, retries, middleware, batch expansion, Worker requests.
   5. **Telegram-Native Reuse** — pinned upstream primitive reuse vs justified gap.
   *(Justified N/A is allowed only for genuinely unaffected angles.)*
7. **Non-compensating quality:** No improvement (cost, latency, UX, or convenience) may compensate for broken authorization, incorrect scoring, lost student work, cross-account contamination, false official content, broken native compatibility, or violation of the ₹0 constraint. Evaluate each applicable requirement independently (`PASS`, `FAIL`, `UNKNOWN`, or justified `N/A` — distinct from Pass 3 closure verdicts); a `FAIL` on a required invariant blocks acceptance of that outcome, and `UNKNOWN` never counts as `PASS`. Keep account switching, logout, revocation, confirmed deletion, and authorized pending-work recovery distinct (`EVE-04`; confirmed deletion or applicable erasure takes precedence over retry).

### Engineering Decision Contract (Before Substantive Changes)

Evaluate only the dimensions relevant to the task (scaled to risk — trivial docs edits do not require artificial alternatives or product checklists):

1. **Student outcomes, usability & accessibility** (task completion, recovery, English UI, Hindi/bilingual exam content, directionality where relevant).
2. **Domain correctness & content integrity** (scoring rules, answer keys, official revisions, historical replay).
3. **Architecture, simplicity & ownership** (single owner, minimal diff, upstream/helper reuse).
4. **Native Android performance & lifecycle** (specify device, input, timed start/end points, load, sample count, and adverse cases for performance claims; separate first frame, usable screen/exit, and completed cleanup).
5. **Durability, recovery & asynchronous correctness** (durable write-before-clear, retries, ordering, process death, offline replay).
6. **Security, privacy, provenance & compliance** (`THREAT-MODEL.md` `TB-1`–`TB-7`, `S1`–`S35`, licenses, secret/PII hygiene).
7. **Cloud economics & realistic capacity** (`EVE-06` full-journey ₹0 accounting, disjoint limits, measured vs estimated vs unknown).
8. **AI factual accuracy & intelligent automation** (`EVE-06` independent verification, abstention, review gating).
9. **Test quality, reproducibility & verification** (`EVE-07` deterministic tests, real boundaries, independent references).
10. **Operational reliability & continuous improvement** (release-stop triggers, backwards compatibility, learning from confirmed defects).

For substantive changes, compare **existing behavior**, **direct reuse**, and the **smallest complete feasible alternative**, and record the **decisive trade-off**. Before editing, define the applicable **invariants**, **baseline** (or its absence), **target**, **measurement conditions**, **independent correctness reference**, **failure trigger**, **recovery**, and **acceptance evidence** under the existing `R-ID` (no separate form).

### Pass 1 — Original Problem & Independent Expectations

1. Confirm authorized mode (`EVE-02`), verified live base, exact allowed paths, protected data, explicit exclusions, and one writer. Assign one stable `R-ID` per user-visible outcome with trigger, expected change, forbidden side effects, recovery, and decisive check. Link prior findings instead of renumbering, group symptoms by shared cause, and reopen closed findings only on new evidence or a changed dependency.
2. Trace callers, owners, storage, queues, lifecycle, retries, downstream consumers, affected siblings, error handlers, and older data or client shapes. For Android, follow `EVE-04` and `EVE-05` using the pinned Telegram source and actual port. Check trust boundaries (`TB-1`–`TB-7`), server authority, answer isolation, idempotency, and ₹0 budgets where relevant.
3. Derive expected outcomes independently of the implementation and inspect what existing tests actually initialize and assert. Before editing executable code, evaluate the five angles and run **10–15 selected defensive cases** on the base (using disposable fixtures for missing coverage), establishing the failing trigger, a valid control, and recovery. Treat 10–15 as distinct selected cases total (with unit and integration for every affected suite) — neither a cap on full coverage nor a quota to fabricate failures. Preserve passing behavior; distinguish unproven risk from reproduced defect.
4. Before fixing, have an available independent reviewer seek counterexamples from the requirements and base before seeing the proposed solution; otherwise disclose self-review. Preserve mandatory independent review for high-risk changes (auth, crypto, session storage, ownership, entitlements, security, CI/deploy).

### Pass 2 — Repair & Test the Tests

5. Fix shared causes and authorized companion paths together. Add permanent unit and integration tests for executable changes. For recurring confirmed mistakes, add the smallest reliable regression test, enforceable guard, or precise review check within authorized scope. Remove replaced code only after verifying all consumers and compatibility paths. Compare observable results and durable contents on both sides, including what must remain unchanged — count equality alone cannot establish ownership or data integrity.
6. Use deterministic state sequences for lifecycle, persistence, and async changes. Control clocks, callback order, and retries; retain failing seeds or the shortest reproducible sequence; check invariants after transitions and exercise a real boundary. Use test doubles for timing and faults; never let the same mock both produce and judge a result; never substitute simulation for device or production evidence.
7. For material changed behavior, challenge each critical invariant with a targeted wrong variant in an isolated copy, fixture, or replay of the original defect. A meaningful wrong variant must fail the intended assertion while the unmodified control passes (syntax, unrelated, or unexecuted failures are inconclusive). Investigate surviving variants, justify equivalent cases, and strengthen missing assertions. Keep deliberate faults out of the candidate; no mutation quotas or whole-repo mutation runs.

### Pass 3 — Final Diff, Evidence & Closure

8. Inspect all additions, modifications, deletions, renames, generated artifacts, and untracked files. Check decisive behavior from a second direction (e.g., schema replay, row snapshots, independent model, or downstream reader). Confirm invalid input is rejected while a nearby valid case still works. Watch for stale logs, test filtering, retries hiding flakiness, and weakened controls.
9. Resolve in-scope failures in the same session, classifying product, test, environment, and unrelated base failures. When a failure repeats, shrink the reproduction and investigate the first divergence; stop identical retries without new evidence. Continue independent unblocked work. Do not expand scope for optional improvements; escalate only exact missing authority, inaccessible evidence, or real product decisions.
10. Freeze the candidate by base SHA and changed content (including paths and file modes). Run `EVE-07` on the final tree with fresh evidence using Gate 3's exact machine-parsed format (`Base-SHA`, `Affected-Suites`, `Sources`, five angles, 10–15 unique exact `PASS` test IDs with `unit` and `integration` per affected suite). Invalidate affected results after edits; preserve reliable prior observations without recycling stale `PASS` logs. Follow `EVE-08` only within authorized mode. Keep distinct states separate: local pass, published commit, remote GREEN, verified APK, and production rollout.
11. Return one consolidated result with per-ID evidence and verdict (`FIXED`, `ALREADY CORRECT`, `BLOCKED`, or `UNKNOWN`), tests run and limitations, unresolved risks, and candidate identity. Avoid routine requests for the same ZIP or unchanged report. Use direct GitHub inspection after publication. For requested local exports, verify actual Android shared Downloads, integrity, and native handoff; report UI visibility separately.

### Routine Checks (Select by Relevance)

- **Inputs & limits:** normal use, empty, missing, malformed, duplicate, stale, oversized values; just below, at, and above limits.
- **State, auth & resilience:** user vs admin, wrong owner, expired state, account switch and slot reuse, late or reordered replies, lost success, reconnect, retry, partial write, rollback, cold restart, upgrades, cancellation, and resource release.
- **UI:** first frame, loading, empty, failure, back, rotation, background, low memory, touch, text layout, accessibility, and lifecycle.
- **Interactions:** affected combinations, especially order-dependent three-way interactions.

## EVE-04: Telegram-Native-First Engineering

Protect the Telegram-derived Android architecture and Cloudflare Worker backend:

- **Package & modules:** `com.eve.app` under `android/TMessagesProj` and `android/TMessagesProj_App`.
- **Language & runtime:** Java 8 application sources (no `.kt`/`.kts` app sources across either module or any source variant). Existing `android/buildSrc` Kotlin is legitimate build tooling.
- **Native stack & upstream pin:** Existing C/C++, JNI, NDK, CMake, native rendering, and pinned submodules; upstream reference `DrKLO/Telegram@21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- **Backend stack:** Cloudflare Worker, TypeScript, and D1 database under `backend/`.
- **Storage ownership:** Keep EVE offline data in `EveStorage`. Never modify `MessagesStorage.java` or `cache4.db`.
- **Compatibility:** API 23+, budget 3–4 GB RAM Android devices, unreliable 3G/4G/CGNAT networks, India + international exams.

**Trace the complete Telegram behavior before changing it.** For Android work, read the nearest flow in the pinned official source and compare the actual EVE port, including callers and existing tests. Trace input → owner → queue → storage or transport → event → render → teardown and recovery. Identify which layers apply. Match the module, class responsibilities, naming and call direction. Keep methods small. Adapt exam data and actions at the existing extension point. Keep scoring, authorization and other domain rules with their established owners.

- **Repository roots.** For build, native or dependency changes, compare the pinned root `README.md`, `settings.gradle`, Gradle wrapper, `buildSrc` and Git submodule commits with EVE’s `android/` tree and root `.gitmodules`. Follow the actual dependency path. Preserve the approved module subset and reproducible build inputs. Never restore omitted modules or copy upstream build settings just to match the tree.
- **Startup and ownership.** For startup, process recovery or service changes, trace the app and library manifests through `ApplicationLoaderImpl`, `ApplicationLoader` and the relevant service owner. Reuse the existing initialization path. Verify cold start and process recreation without duplicate observers, jobs or blocking work. Follow `BaseController` and `AccountInstance` for per-account services. Distinguish the selected slot from the authenticated identity and the lifetime of an operation. Capture the originating account, owner and relevant generation before dispatch. Validate ownership at the actual write, cache update and UI delivery. Never infer a delayed operation’s destination from the current selection. Scope private files, drafts, attempts, pending writes, subscriptions and cache keys accordingly.
- **Switching.** Follow `LaunchActivity.switchToAccount` and its observer changes. A → B changes the active UI and subscriptions. It must preserve both accounts’ durable data. Retire stale callbacks across A → B → A, logout and same-slot reuse. Distinguish switch, logout, revocation and deletion. Require the correct event and verified owner for destructive cleanup. Allow authorized background work to finish for its original owner without updating another screen.
- **Shared infrastructure.** Telegram has account-specific and global services. Reuse a shared service only with verified isolation. Route private events to the correct account. A global selection event is not authority to access private data. Reuse existing queues, media loaders, transport and build infrastructure. Do not duplicate a controller, cache, event bus, executor or renderer. Preserve EVE’s Worker/D1 contracts, privacy, idempotency and ₹0 constraints.
- **Lifecycle and recovery.** Match registration with removal, binding with cancellation, and resource acquisition with release. Trace request, task, observer, timer, media and recycled-view lifetimes. Cancel obsolete screen work and guard late results even after cancellation. Verify the actual EVE transport’s cancellation behavior. Preserve durable work until confirmed completion and test offline restart and replay.
- **Interaction and motion.** Follow native navigation, back and swipe handling, focus, insets, recycling, partial updates, theme, text direction and accessibility. Preserve the reference gesture thresholds, velocity, fling, interruption, timing and interpolation. Reuse native defaults where applicable. For exam rows trace `DialogsActivity` → `DialogsAdapter` → `DialogCell` and the port’s `EveExamDialogsMapper.toCustomDialog`. Never create fake Telegram messages to display exam data. Apply EVE-05.
- **Distribution.** Before release, check the pinned README and applicable project licenses. Verify EVE’s own app identity, Telegram API credentials, Firebase configuration, signing inputs, notices and corresponding source availability. Never ship Telegram’s branding, sample credentials or signing material. Preserve EVE-02 release approval and EVE-06 secret handling.

**One mission, one acceptance review.** Use the existing EVE-03 evidence. Record each outcome once with a stable ID, official path and symbol, EVE owner, smallest justified difference and observable acceptance test. Compare previous findings with the current tree. Verify already-correct behavior and group shared causes before editing. Respect EVE-02 and use one writer. Run the applicable negative and recovery cases first. Fix in-scope failures and rerun affected checks within the same mission. After the last edit, verify the complete candidate under EVE-07, including new files. Reopen a finding only on new evidence or a relevant change. Report one consolidated result with remaining blockers and UNKNOWN checks. Reuse available logs and artifacts. Request only missing evidence or decisions that materially block progress. Static checks cannot establish runtime parity.

Apply this reuse order to the entire flow. If the upstream reference or ownership is unclear, resolve it before implementing that part. Continue independent authorized work.
1. Direct official component reuse.
2. Composition of official native components.
3. Minimal compatible adapter or subclass.
4. Provenance-preserving upstream extraction (full upstream headers and source-block records).
5. Original EVE implementation only for a demonstrated capability gap with explicit owner approval (record inspected upstream symbols, reuse rationale, provenance classification, and tests).

Hard boundaries: no Jetpack Compose, Flutter, React Native, outside UI libraries, custom look-alike widgets, parallel networking/TLS stacks, or unapproved dependency/SDK/toolchain upgrades.

## EVE-05: Six-Point Telegram UI Parity & Thread Safety

Apply relevant checkpoints to EVE screens, helpers, and changed EVE integration blocks across both application modules (explicitly documenting rationale for any genuinely inapplicable checkpoint):

1. View hierarchy and Z-order.
2. `clipChildren` and `clipToPadding` configuration.
3. `setListViewParams` margin preservation (never overwritten by a later `addView(..., LayoutHelper.createFrame(...))`).
4. Transparent list backgrounds with solid root backgrounds only.
5. `WindowInsets` handling.
6. `simpleGlass` and `getListViewForSimpleGlass()` integration.

Keep all expensive SQLite, disk, network, JSON, Keystore, cryptographic, hashing, bitmap, PDF, and blocking operations off Android's main thread — including work reached via helpers, constructors, callbacks, cached getters, and cross-class calls. Evaluate work before async dispatch separately from work inside worker bodies. Bind UI results only while screen, account, and request generation match. Static checks never replace physical-device testing.

## EVE-06: Security, Provenance, ₹0 Engineering & Reliability

1. **Strict ₹0 & Resource-Aware Engineering:** Zero additional recurring cost, no paid providers or infrastructure dependencies. Cloudflare Free ceilings govern design: D1 writes `100,000`/day, D1 reads `5,000,000`/day, Worker requests `100,000`/day, D1 DB storage `500 MB`, account storage `5 GB`. Treat 10M+ students and 100K–200K concurrent users strictly as design objectives — never claimed capacity without measured evidence. For resource-sensitive changes:
   - Measure complete journeys — including failed attempts, retries, concurrency, authentication, middleware, background work, cache behavior, and provider costs — counting each cost once and accounting for D1 index writes.
   - Distinguish daily quotas, per-operation limits (CPU, SQL binds, payload), peak memory, storage growth, contention, and concurrent capacity; never treat batching alone as proof of reduced billed rows.
   - Separate **measured**, **estimated**, and **unknown** values. For additive daily quotas with known positive marginal cost, bound headroom as `floor(max(0, quota * (1 - reserve) - other_use) / marginal_cost)` using disjoint terms (zero marginal cost sets no bound; unknown cost leaves capacity unproven).
   - Never sacrifice correctness, authorization, or durable evidence to lower cost; preserve necessary local saves while eliminating redundant remote work, and degrade safely under exhaustion.
   - Require measured baselines, explicit populations, and approved workloads before adopting performance percentages, timing targets, or reserves — never hardcode speculative targets as universal permanent limits.
2. **Provenance:** Preserve `PORT_MANIFEST.json`, GPL/copyright notices, `// EVE-CUT` / `// EVE-SHIM` markers, and retained block records. `VERBATIM` files stay byte-identical to upstream; never modify, delete, reclassify, or regenerate hashes for protected upstream files. Keep EVE branding original.
3. **Secrets & Privacy (`S1`–`S4`, `S29`, `S35`):** Never commit, log, prompt, or expose secrets, tokens, keys, keystores, service-account credentials, or student data. Keep `.env*`, `*.jks`, and `*service-account*.json` ignored.
4. **Server Authority (`S5`–`S28`, `S30`–`S32`):** Enforce server-authoritative auth (RS256 Firebase tokens, v2 Student JWTs), RBAC, resource ownership, answer-key isolation, scoring, pricing, and entitlements. Bind all SQL values (max 100 binds per new/edited D1 statement). Keep `backend/migrations/` strictly append-only. Isolate local private data by account.
5. **Idempotency & Resilience:** Make writes, submissions, and webhooks authentic and idempotent; enforce bounded timeouts/retries; preserve pending work on uncertain outcomes; reuse `rateLimiter.ts` with CGNAT fairness; treat external pages, PDFs, OCR, user inputs, and AI output as untrusted data.
6. **Platform Crypto & PQC Readiness:** Protect persisted native session material with Android Keystore authenticated encryption (API 23+, no silent new plaintext fallback, no destructive alias deletion on ambiguous errors). Use maintained platform/provider cryptography exclusively; opportunistic hybrid TLS (`X25519MLKEM768`) only (never claim TLS 1.3 alone proves hybrid negotiation).
7. **Ratchet Integrity:** Never weaken tests, `.github/rules_baseline.json`, `.github/phase1_baseline.json`, security checks, or provenance gates to turn a build green.
8. **Content Truth & Review (`S27`):** Bind acceptance of scoring rules, answer keys, official documents, source revisions, and generated content to independent factual verification for the exact item, source, and revision (replaying historical attempts when scoring or keys change, with explicit regrade policy). AI confidence, OCR output, and schema validity alone never establish factual correctness. For automated, OCR, or AI-assisted approval/generation flows, evaluate representative held-out cases (valid items, plausible wrong keys, ambiguous/multiple-correct items, and superseded official revisions) and measure valid acceptance, false approval, unnecessary rejection, and abstention separately. Keep incorrect or unresolved content in review rather than publishing (including during provider outages).

## EVE-07: Verification

1. Read the actual implementation and relevant upstream source before editing. Use reproducible backend dependencies (`npm ci` with `backend/package-lock.json`).
2. Every executable behavior change requires **both unit tests and integration tests** across real component boundaries (with negative, boundary, and adversarial cases), reported separately. Reproduce confirmed bugs before repair where executable. No executable, test, CI, or dependency change may use a documentation-only exemption.
3. **Single local pre-push verification path (complete unstaged candidate at base `HEAD`):**
   - `git diff --check`
   - `python3 -m unittest discover -s .github/scripts -p "test_*.py" -v 2>&1 | tee /tmp/eve-governance.log`
   - Backend (`backend/`): `npm ci && npm run build && npm test 2>&1 | tee /tmp/eve-backend.tap` (offline fail-closed network guard enabled by default) + `python3 ../.github/scripts/verify_test_results.py backend /tmp/eve-backend.tap`
   - Android (`android/`, when affected and prerequisites exist): `./gradlew :TMessagesProj:testDebugUnitTest --stacktrace --console=plain 2>&1 | tee /tmp/eve-android-unit.log` + `python3 ../.github/scripts/verify_test_results.py android /tmp/eve-android-unit.log` + `:TMessagesProj_App:assembleAfatDebug` (always enforced in CI)
   - `python3 .github/scripts/verify_rules.py --repo-root . --base-sha <base-sha> --allow-dirty-head-base` (refuses clean self-comparison and omitted `--base-sha`)
   - `python3 .github/scripts/verify_phase1.py --repo-root . --base-sha <base-sha> --allow-dirty-head-base --commit-msg-file <proposed-msg-file> --governance-log /tmp/eve-governance.log --backend-log /tmp/eve-backend.tap [--android-log /tmp/eve-android-unit.log]` (requires the exact proposed message and fresh verbose non-empty logs for every affected suite; rejects missing/stale logs, invented IDs, duplicate outcomes, skips, focus, and failures; CI uses `--skip-working-tree` and per-suite `--check-suite-log` with no local-only relaxation)
   - `python3 .github/scripts/verify_telegram_port.py --repo-root . --upstream-root <pinned-telegram-dir>` (when upstream available; always enforced in CI)
4. **Honest evidence limit & operational readiness:** Distinguish five evidence grades: **source inspection**, **unit tests**, **integration tests**, **physical-device evidence**, and **authorized production evidence**. Missing required evidence blocks the corresponding claim — never substitute a lower grade or simulation for device or production evidence. Post-exposure production observations validate an authorized rollout after exposure; they must not become circular prerequisites for an initial deployment or substitute for missing deterministic pre-release controls. For risky changes, define release-stop conditions and backwards-compatible recovery (protecting older clients, persisted state, and append-only migrations) while preserving separate `MODE 4` authority (`EVE-02`). Logs and Gate 3 verify structural format, base SHA, source existence, suite coverage, exact log `PASS` counts, and best-effort log mtime freshness only; they **cannot** prove test relevance, pre-change failure/recovery chronology, or human review quality. Report unavailable, skipped, or unexecuted checks honestly — never claim them as passed. Separate maintenance CI pass/fail from ₹0 `scale_readiness` (`RED` / `UNKNOWN`).

## EVE-08: Git, CI and Delivery

1. Inspect latest relevant `main` CI read-only at task start.
2. Keep mandatory CI job identities (`Telegram Port Integrity`, `backend`, `Build New Android App (android/)`), automatic `Eve-debug-apk` upload on push to `main`, and separate manual `deploy-worker.yml`. Never use `github.sha` as its own comparison base.
3. Direct-main push CI runs *after* push; run all four Phase 1 gates locally against the final candidate *before* pushing.
4. For MODE 3: reconfirm origin/branch/remote tip, stage only authorized paths, run `git diff --cached --check`, commit once with the five-angle Break-It-First checklist, push once without force, watch the exact pushed SHA's run (`gh run watch <run_id> --exit-status`), and confirm mandatory jobs, required tests, package `com.eve.app`, and `Eve-debug-apk` artifact metadata. Missing, cancelled, superseded, or failed runs are NOT green.

## EVE-09: Communication

1. Write rules, comments, commit messages, and repository documentation in English.
2. Keep app UI text in English, preserving Hindi/bilingual exam content where required.
3. Communicate with the owner in simple Hindi/Hinglish.
4. Keep handoffs concise and evidence-based: changed files, exact verification results, remaining unknowns (device/production/scale), and stop conditions.

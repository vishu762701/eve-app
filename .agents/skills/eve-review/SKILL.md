---
name: eve-review
description: >-
  Use this skill to perform an independent, read-only code and governance review
  of an EVE pull request, branch diff, or commit range. Inspects actual diff
  lines, requirements, security, compatibility, test quality, hidden regressions,
  and CI evidence.
---

# EVE Independent Read-Only Review

The reviewer MUST operate read-only and critically. The coding agent must never present its own self-review as `INDEPENDENTLY_REVIEWED`.

## 1. Establish Ground Truth
1. Confirm exact commit range (`<base>..<head>`), branch, PR status, and changed file list (`git diff --name-status <base>..<head>`).
2. Check every changed file against allowed scope and protected governance boundaries.
3. Verify CI status directly from GitHub Actions (`gh run list`, `gh run view`, or `ci_watch.py` output) for the exact `<head>` SHA—never trust text summaries alone.

## 2. Inspect Actual Diff Lines
Review the full diff (`git diff <base>..<head>`) across these dimensions:
- **Requirements**: Verify every `MUST` criterion with quoted diff evidence; flag any silently skipped or partially satisfied item.
- **Root Cause & Correctness**: Check whether the change fixes the true root cause across all callers and edge cases rather than patching symptoms.
- **Security & Data Integrity**: Check server-side authorization, secret exposure, D1 migration safety (append-only), answer-key secrecy, and workflow least-privilege/action pinning.
- **Compatibility & Provenance**: Check pinned Telegram upstream headers (`// EVE-CUT` / `// EVE-SHIM`), `PORT_MANIFEST.json`, `MessagesStorage.java`, Java 8 compatibility, and lockfile determinism.
- **Test Quality**: Verify regression tests actually test the bug/tamper path and cannot pass vacuously. Flag deleted assertions, `@Ignore`, `.skip(`, `continue-on-error: true`, `|| true`, or `if: false`.
- **Governance & Cleanliness**: Check no dead code, junk files, stray docs, or unauthorized baseline ratchet increases.

## 3. Verdict & Evidence Report
Produce a concise, evidence-backed receipt:
- **Reviewed range**: `<base>..<head>` and file list.
- **Findings**: severity (`BLOCKER` / `HIGH` / `MEDIUM` / `LOW`), `file:line`, quoted evidence, and concrete fix needed.
- **Requirement status**: per `MUST` item (`PASS` / `FAIL` / `BLOCKED` / `UNVERIFIED`).
- **CI evidence**: exact run IDs, URLs, jobs, and conclusions for `<head>`.
- **Verdict**: `APPROVED` (no blockers/highs and required checks green) or `CHANGES_REQUESTED` / `BLOCKED`.

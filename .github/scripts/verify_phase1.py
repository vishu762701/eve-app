#!/usr/bin/env python3
"""
EVE Phase 1 Unified Verifier: Gates 1–4 + shared ratchet integrity.
Runs locally and in .github/workflows/build.yml.
"""

import argparse
import json
import os
import sys
from pathlib import Path

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from phase1.common import (
    AUDITED_BASE_SHA,
    PHASE1_BASELINE_REL,
    get_changed_files_and_renames,
    load_json_file,
    run_git,
    validate_comparison_base,
)
from phase1.gates import (
    build_baseline_snapshot,
    collect_measurements,
    collect_measurements_for_git_ref,
    compare_baselines,
    detect_affected_suites,
    evaluate_gate1,
    evaluate_gate2,
    evaluate_gate3_break_it_first,
    evaluate_gate4,
    load_baseline_from_git,
    validate_baseline_schema,
    verify_baseline_matches_measurements,
    verify_suite_log_against_evidence,
)


def _read_evidence_text(repo_root, commit_msg_file=None, evidence_file=None, use_head_commit=False):
    if evidence_file:
        return Path(evidence_file).read_text(encoding="utf-8", errors="replace")
    if commit_msg_file:
        return Path(commit_msg_file).read_text(encoding="utf-8", errors="replace")
    if os.environ.get("EVE_BREAK_IT_FIRST_TEXT"):
        return os.environ["EVE_BREAK_IT_FIRST_TEXT"]
    if use_head_commit:
        res = run_git(repo_root, ["log", "-1", "--format=%B", "HEAD"])
        if res.returncode == 0:
            return res.stdout
    return ""


def main():
    parser = argparse.ArgumentParser(description="Verify EVE Phase 1 Gates 1–4.")
    parser.add_argument("--repo-root", default=".", help="Path to repository root")
    parser.add_argument("--base-sha", help="Trusted ancestor commit SHA for diff & ratchet comparison")
    parser.add_argument("--write-baseline", action="store_true", help="Bootstrap .github/phase1_baseline.json from audited base")
    parser.add_argument("--commit-msg-file", help="Path to commit message containing Break-It-First checklist")
    parser.add_argument("--evidence-file", help="Path to text file containing Break-It-First checklist")
    parser.add_argument("--governance-log", help="Optional path to verbose unittest log for exact Gate 3 PASS cross-check")
    parser.add_argument("--backend-log", help="Optional path to backend TAP log for exact Gate 3 PASS cross-check")
    parser.add_argument("--android-log", help="Optional path to Android unit test log for exact Gate 3 PASS cross-check")
    parser.add_argument("--check-suite-log", help="Lightweight CI mode: verify claimed Selected Cases for <suite>:<log_path> against commit evidence only")
    parser.add_argument("--skip-working-tree", action="store_true", help="Compare base_sha..HEAD only (ignore untracked/dirty)")
    parser.add_argument("--allow-dirty-head-base", action="store_true", help="MODE 2 local-only: allow base_sha == HEAD strictly when working tree has uncommitted or untracked changes")
    parser.add_argument("--allow-bootstrap-equal-head", action="store_true", help="Allow base_sha==HEAD ONLY with --write-baseline")
    parser.add_argument("--json-out", help="Optional path to write structured JSON report")
    args = parser.parse_args()

    repo_root = os.path.abspath(args.repo_root)
    base_sha = args.base_sha or ""

    if args.check_suite_log:
        if ":" not in args.check_suite_log:
            print("FAIL [check_suite_log]: expected '<suite>:<log_path>'")
            return 1
        suite_name, log_path = args.check_suite_log.split(":", 1)
        suite_name = suite_name.strip().lower()
        if not os.path.isfile(log_path):
            print(f"FAIL [check_suite_log]: log file not found '{log_path}'")
            return 1
        evidence_text = _read_evidence_text(
            repo_root,
            commit_msg_file=args.commit_msg_file,
            evidence_file=args.evidence_file,
            use_head_commit=True,
        )
        log_text = Path(log_path).read_text(encoding="utf-8", errors="replace")
        errs = verify_suite_log_against_evidence(suite_name, evidence_text, log_text)
        if errs:
            print(f"FAIL [gate3_suite_log:{suite_name}]: {len(errs)} error(s)")
            for e in errs:
                print(f"  - {e}")
            return 1
        print(f"PASS [gate3_suite_log:{suite_name}]")
        return 0

    if args.write_baseline:
        ok, err = validate_comparison_base(repo_root, base_sha, allow_equal_to_head=args.allow_bootstrap_equal_head)
        if not ok:
            print(f"FAIL [baseline_bootstrap]: {err}")
            return 1
        measurements, meas_errs = collect_measurements(repo_root)
        if meas_errs:
            for e in meas_errs:
                print(f"FAIL [measurement]: {e}")
            return 1
        snapshot = build_baseline_snapshot(measurements, base_sha)
        out_path = os.path.join(repo_root, PHASE1_BASELINE_REL)
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as f:
            json.dump(snapshot, f, indent=2, sort_keys=False)
            f.write("\n")
        print(f"Wrote {PHASE1_BASELINE_REL} from audited base {base_sha}")
        print(
            f"  Java={snapshot['gate2_size_ratchet']['inventory']['eve_java_files']} "
            f"TS={snapshot['gate2_size_ratchet']['inventory']['backend_ts_files']} "
            f"OversizedFiles={snapshot['gate2_size_ratchet']['inventory']['oversized_files_count']} "
            f"OversizedMethods={snapshot['gate2_size_ratchet']['inventory']['oversized_methods_count']} "
            f"ThreadFindings={len(snapshot['gate1_native_thread']['thread_findings'])} "
            f"SqlSites={snapshot['gate4_sql_budget']['sql_summary']['total_prepare_sites']} "
            f"StaticFailures={len(snapshot['gate4_sql_budget']['static_failures'])} "
            f"DynamicSites={len(snapshot['gate4_sql_budget']['dynamic_sites'])} "
            f"ScaleReadiness={snapshot['gate4_sql_budget']['scale_readiness']}"
        )
        return 0

    print("=== EVE Phase 1 Ratchet & Governance Verifier ===")
    print(f"Repo root: {repo_root}")
    print(f"Base SHA:  {base_sha or '<missing>'}")

    allow_dirty_head = False
    if args.allow_dirty_head_base:
        if args.skip_working_tree:
            print("FAIL [comparison_base]: --allow-dirty-head-base cannot be combined with --skip-working-tree")
            return 1
        wt_status = run_git(repo_root, ["status", "--porcelain", "-u"])
        if wt_status.returncode == 0 and wt_status.stdout.strip():
            allow_dirty_head = True
        else:
            print("FAIL [comparison_base]: --allow-dirty-head-base refused because working tree is clean (self-comparison)")
            return 1

    ok, err = validate_comparison_base(repo_root, base_sha, allow_equal_to_head=allow_dirty_head)
    if not ok:
        print(f"FAIL [comparison_base]: {err}")
        return 1

    baseline_path = os.path.join(repo_root, PHASE1_BASELINE_REL)
    if not os.path.isfile(baseline_path):
        print(f"FAIL [baseline_missing]: Missing '{PHASE1_BASELINE_REL}'")
        return 1
    try:
        candidate_baseline = load_json_file(baseline_path)
    except Exception as exc:
        print(f"FAIL [baseline_parse]: Failed to parse '{PHASE1_BASELINE_REL}': {exc}")
        return 1

    # Check trusted previous baseline if it already existed at base_sha; otherwise verify bootstrap provenance
    # AND independently measure audited base_sha so a matching SHA label alone cannot authorize larger debt.
    ratchet_errors = validate_baseline_schema(candidate_baseline, label="candidate_baseline")
    try:
        prev_baseline = load_baseline_from_git(repo_root, base_sha)
    except Exception as exc:
        print(f"FAIL [baseline_parse]: Failed to parse trusted baseline at '{base_sha}': {exc}")
        return 1

    include_wt = not args.skip_working_tree
    changed_paths, renames, deleted_paths, diff_text = get_changed_files_and_renames(
        repo_root, base_sha, include_working_tree=include_wt
    )

    measurements, meas_errs = collect_measurements(
        repo_root, changed_paths=changed_paths, diff_text=diff_text
    )
    if meas_errs:
        for e in meas_errs:
            print(f"FAIL [measurement]: {e}")
        return 1

    if prev_baseline is not None:
        ratchet_errors.extend(compare_baselines(prev_baseline, candidate_baseline))
        ratchet_errors.extend(
            verify_baseline_matches_measurements(candidate_baseline, measurements, label="candidate_baseline")
        )
    else:
        boot_sha = candidate_baseline.get("bootstrapped_from_sha") if isinstance(candidate_baseline, dict) else None
        if boot_sha != AUDITED_BASE_SHA:
            ratchet_errors.append(
                f"Bootstrap provenance mismatch: expected '{AUDITED_BASE_SHA}', got '{boot_sha}'"
            )
        base_measurements, base_meas_errs = collect_measurements_for_git_ref(repo_root, base_sha)
        if base_meas_errs:
            ratchet_errors.append(
                f"Bootstrap verification failed: unable to independently measure base '{base_sha}': {'; '.join(base_meas_errs)}"
            )
        else:
            expected_base_snap = build_baseline_snapshot(base_measurements, base_sha)
            ratchet_errors.extend(compare_baselines(expected_base_snap, candidate_baseline))
        ratchet_errors.extend(
            verify_baseline_matches_measurements(candidate_baseline, measurements, label="candidate_baseline")
        )

    # Evaluate Gates 1, 2, 4 against candidate_baseline ONLY after ratchet_errors verifies candidate <= prev;
    # if candidate_baseline is malformed, fall back to prev_baseline solely to emit clean gate diagnostics.
    active_baseline = candidate_baseline if not validate_baseline_schema(candidate_baseline) else (prev_baseline or candidate_baseline)
    g1_errs = evaluate_gate1(measurements, active_baseline)
    g2_errs = evaluate_gate2(measurements, active_baseline, renames=renames)
    if prev_baseline is not None and active_baseline is not prev_baseline and renames:
        # Also verify rename/copy inheritance against trusted previous baseline
        for e in evaluate_gate2(measurements, prev_baseline, renames=renames):
            if ("rename_violation_reset" in e or "renamed_method_reset" in e) and e not in g2_errs:
                g2_errs.append(e)

    all_gate3_paths = changed_paths | deleted_paths | set(renames.values())
    if args.allow_dirty_head_base and not args.commit_msg_file and not args.evidence_file:
        g3_errs = [
            "Gate 3 [missing_proposed_message]: local --allow-dirty-head-base requires explicit --commit-msg-file or --evidence-file (will not reuse base HEAD commit message)"
        ]
    else:
        evidence_text = _read_evidence_text(
            repo_root,
            commit_msg_file=args.commit_msg_file,
            evidence_file=args.evidence_file,
            use_head_commit=not args.allow_dirty_head_base,
        )
        test_logs = {}
        stale_log_errs = []
        log_paths_map = {
            "governance": args.governance_log,
            "backend": args.backend_log,
            "android": args.android_log,
        }
        # In local --allow-dirty-head-base mode, check log mtime against newest modified file in each suite
        suite_newest_mtime_ns = {}
        if args.allow_dirty_head_base:
            for rel in changed_paths:
                suites_for_rel = detect_affected_suites({rel})
                full = Path(repo_root) / rel
                if not full.is_file():
                    continue
                try:
                    mt = full.stat().st_mtime_ns
                except OSError:
                    continue
                for sn in suites_for_rel:
                    if mt > suite_newest_mtime_ns.get(sn, 0):
                        suite_newest_mtime_ns[sn] = mt
        for suite_name, log_path in log_paths_map.items():
            if not log_path:
                continue
            lp = Path(log_path)
            if not lp.is_file():
                stale_log_errs.append(f"Gate 3 [missing_suite_log]: log file not found for suite '{suite_name}': '{log_path}'")
                continue
            if args.allow_dirty_head_base and suite_name in suite_newest_mtime_ns:
                try:
                    if lp.stat().st_mtime_ns < suite_newest_mtime_ns[suite_name]:
                        stale_log_errs.append(
                            f"Gate 3 [stale_suite_log]: suite '{suite_name}' log '{log_path}' is older than modified source file(s)"
                        )
                except OSError:
                    pass
            test_logs[suite_name] = lp.read_text(encoding="utf-8", errors="replace")

        g3_errs = stale_log_errs + evaluate_gate3_break_it_first(
            repo_root,
            all_gate3_paths,
            diff_text,
            evidence_text,
            base_sha=base_sha,
            test_logs=test_logs or None,
            require_logs_for_suites=bool(args.allow_dirty_head_base),
        )
    g4_errs = evaluate_gate4(measurements, active_baseline)

    results = [
        ("baseline_ratchet", ratchet_errors),
        ("gate1_native_thread", g1_errs),
        ("gate2_size_ratchet", g2_errs),
        ("gate3_break_it_first", g3_errs),
        ("gate4_sql_budget", g4_errs),
    ]

    failed = False
    for name, errs in results:
        if errs:
            failed = True
            print(f"FAIL [{name}]: {len(errs)} error(s)")
            for e in errs:
                print(f"  - {e}")
        else:
            print(f"PASS [{name}]")

    scale_status = measurements["gate4"]["write_budget"].get("scale_readiness", "UNKNOWN")
    print(f"INFO [scale_readiness]: {scale_status} (legacy debt frozen separately; see write_budgets)")
    print("INFO [gate3_limitation]: Tooling checks structural format, base SHA, source existence, suite coverage, and exact log PASS counts only; it cannot prove test relevance, human reasoning, or pre-change chronology.")

    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "base_sha": base_sha,
                    "changed_files_count": len(changed_paths),
                    "scale_readiness": scale_status,
                    "results": {name: errs for name, errs in results},
                },
                f,
                indent=2,
            )

    if failed:
        print("\nPHASE 1 VERIFICATION FAILED.")
        return 1
    print("\nALL PHASE 1 MAINTENANCE GATES PASSED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

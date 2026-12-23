#!/usr/bin/env python3
"""
Authoritative GitHub Actions CI watcher for EVE.
Pure Python 3 stdlib (zero external pip dependencies).

Watches every required CI workflow run and required job for the exact target
commit SHA until terminal completion. Excludes optional owner-approved
deployment workflows from ordinary CI verification. Never converts missing,
pending, cancelled, skipped, neutral, timed-out, unknown, or unavailable
checks into success.
"""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time

DEFAULT_REQUIRED_WORKFLOWS = ("Build Eve APK",)
DEFAULT_REQUIRED_JOBS = (
    "Telegram Port Integrity",
    "backend",
    "Build New Android App (android/)",
)
DEFAULT_OPTIONAL_WORKFLOWS = ("Deploy Eve Worker & Apply D1 Migrations",)
DEFAULT_EVENTS = ("push", "pull_request")

SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")
RUN_FIELDS = "databaseId,workflowName,event,headSha,headBranch,status,conclusion,url"
JOB_FIELDS = "jobs,status,conclusion,url,workflowName,headSha,event,databaseId"


def _err(msg):
    sys.stderr.write(msg + "\n")
    sys.stderr.flush()


def _log(msg, quiet=False):
    if not quiet:
        print(msg, flush=True)


def _normalize_sha(sha):
    val = (sha or "").strip().lower()
    if not SHA_RE.match(val):
        raise ValueError(f"Expected full 40-char hex commit SHA, got {sha!r}")
    return val


def get_head_sha(repo_root, runner=subprocess.run):
    res = runner(
        ["git", "-C", repo_root, "rev-parse", "HEAD"],
        capture_output=True,
        text=True,
        timeout=15,
    )
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
        raise RuntimeError(f"Failed to resolve git HEAD SHA: {detail}")
    return _normalize_sha(res.stdout)


def detect_github_repo(repo_root, runner=subprocess.run):
    res = runner(
        ["git", "-C", repo_root, "remote", "get-url", "origin"],
        capture_output=True,
        text=True,
        timeout=15,
    )
    if res.returncode != 0:
        return None
    url = (res.stdout or "").strip()
    m = re.search(r"github\.com[:/]([^/\s]+/[^/\s]+?)(?:\.git)?$", url)
    return m.group(1) if m else None


def check_gh_ready(which_fn=shutil.which, runner=subprocess.run):
    if not which_fn("gh"):
        return False, "GitHub CLI (`gh`) is missing from PATH."
    try:
        res = runner(
            ["gh", "auth", "status"],
            capture_output=True,
            text=True,
            timeout=15,
        )
    except subprocess.TimeoutExpired:
        return False, "`gh auth status` timed out."
    except Exception as exc:
        return False, f"Failed to execute `gh auth status`: {exc}"
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
        return False, f"GitHub CLI authentication failed: {detail}"
    return True, None


def list_runs_for_sha(sha, repo=None, repo_root=".", runner=subprocess.run):
    cmd = ["gh", "run", "list", "--commit", sha, "--limit", "50", "--json", RUN_FIELDS]
    if repo:
        cmd.extend(["-R", repo])
    try:
        res = runner(cmd, cwd=repo_root, capture_output=True, text=True, timeout=30)
    except subprocess.TimeoutExpired:
        raise RuntimeError("`gh run list` timed out")
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
        raise RuntimeError(f"`gh run list` failed: {detail}")
    try:
        data = json.loads(res.stdout or "[]")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Malformed JSON from `gh run list`: {exc}")
    if not isinstance(data, list):
        raise RuntimeError("Unexpected non-list JSON from `gh run list`")
    return data


def view_run_details(run_id, repo=None, repo_root=".", runner=subprocess.run):
    cmd = ["gh", "run", "view", str(run_id), "--json", JOB_FIELDS]
    if repo:
        cmd.extend(["-R", repo])
    try:
        res = runner(cmd, cwd=repo_root, capture_output=True, text=True, timeout=30)
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"`gh run view {run_id}` timed out")
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
        raise RuntimeError(f"`gh run view {run_id}` failed: {detail}")
    try:
        data = json.loads(res.stdout or "{}")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Malformed JSON from `gh run view {run_id}`: {exc}")
    if not isinstance(data, dict):
        raise RuntimeError(f"Unexpected non-object JSON from `gh run view {run_id}`")
    return data


def fetch_failed_log_excerpt(run_id, repo=None, repo_root=".", runner=subprocess.run, max_lines=60):
    """Best-effort diagnostic excerpt of failed run logs; never alters exit code."""
    cmd = ["gh", "run", "view", str(run_id), "--log-failed"]
    if repo:
        cmd.extend(["-R", repo])
    try:
        res = runner(cmd, cwd=repo_root, capture_output=True, text=True, timeout=30)
    except Exception as exc:
        return f"(failed log unavailable: {exc})"
    if res.returncode != 0:
        return f"(failed log unavailable: exit {res.returncode})"
    lines = [ln for ln in (res.stdout or "").splitlines() if ln.strip()]
    if not lines:
        return "(no failed log lines returned)"
    if len(lines) > max_lines:
        return "\n".join(lines[-max_lines:])
    return "\n".join(lines)


def filter_required_runs(runs, target_sha, required_workflows, optional_workflows, allowed_events):
    """Return dict mapping (workflowName, event) -> latest run for exact target SHA."""
    req_set = set(required_workflows)
    opt_set = set(optional_workflows)
    ev_set = set(allowed_events)
    selected = {}
    for run in runs:
        if not isinstance(run, dict):
            continue
        rsha = str(run.get("headSha") or "").strip().lower()
        if rsha != target_sha.lower():
            continue
        wname = str(run.get("workflowName") or "")
        if wname in opt_set or wname not in req_set:
            continue
        ev = str(run.get("event") or "")
        if ev not in ev_set:
            continue
        key = (wname, ev)
        rid = int(run.get("databaseId") or 0)
        prev = selected.get(key)
        if prev is None or rid > int(prev.get("databaseId") or 0):
            selected[key] = run
    return selected


def missing_required_workflows(selected_runs, required_workflows):
    present = {wname for (wname, _ev) in selected_runs}
    return [w for w in required_workflows if w not in present]


def evaluate_run_and_jobs(run_detail, required_jobs, expected_sha=None):
    """Return (is_success, errors, job_summary_list)."""
    errors = []
    status = str(run_detail.get("status") or "unknown")
    conclusion = str(run_detail.get("conclusion") or "unknown")
    wname = run_detail.get("workflowName") or "(unknown workflow)"
    rid = run_detail.get("databaseId")
    detail_sha = str(run_detail.get("headSha") or "").strip().lower()
    if expected_sha and detail_sha and detail_sha != expected_sha.lower():
        errors.append(
            f"Workflow '{wname}' run {rid} SHA mismatch: expected {expected_sha}, got {detail_sha}"
        )
    if status != "completed":
        errors.append(f"Workflow '{wname}' run {rid} is not completed (status={status}, conclusion={conclusion})")
    elif conclusion != "success":
        errors.append(f"Workflow '{wname}' run {rid} did not succeed (conclusion={conclusion})")

    jobs = run_detail.get("jobs")
    if not isinstance(jobs, list):
        jobs = []
    job_map = {}
    job_summaries = []
    for job in jobs:
        if not isinstance(job, dict):
            continue
        jname = str(job.get("name") or "")
        jstatus = str(job.get("status") or "unknown")
        jconc = str(job.get("conclusion") or "unknown")
        job_summaries.append({
            "name": jname,
            "status": jstatus,
            "conclusion": jconc,
            "url": job.get("url") or "",
        })
        if jname:
            # Never let a later passing duplicate mask an earlier non-success entry.
            prev = job_map.get(jname)
            if prev is None or (prev == ("completed", "success") and (jstatus, jconc) != ("completed", "success")):
                job_map[jname] = (jstatus, jconc)

    for req_job in required_jobs:
        if req_job not in job_map:
            errors.append(f"Required job '{req_job}' missing from run {rid} ({wname})")
            continue
        jstatus, jconc = job_map[req_job]
        if jstatus != "completed" or jconc != "success":
            errors.append(
                f"Required job '{req_job}' in run {rid} ({wname}) did not succeed "
                f"(status={jstatus}, conclusion={jconc})"
            )

    return len(errors) == 0, errors, job_summaries


def watch_run_until_terminal(run_id, timeout_sec, repo=None, repo_root=".", runner=subprocess.run):
    """Run `gh run watch <run_id> --exit-status` bounded by timeout_sec."""
    cmd = ["gh", "run", "watch", str(run_id), "--exit-status"]
    if repo:
        cmd.extend(["-R", repo])
    try:
        res = runner(cmd, cwd=repo_root, capture_output=True, text=True, timeout=max(1, int(timeout_sec)))
    except subprocess.TimeoutExpired:
        return False, "timeout", f"`gh run watch {run_id}` timed out after {int(timeout_sec)}s"
    except Exception as exc:
        return False, "error", f"`gh run watch {run_id}` error: {exc}"
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip()
        if len(detail) > 400:
            detail = detail[-400:]
        return False, "nonzero", f"`gh run watch {run_id}` exited {res.returncode}: {detail or 'non-success'}"
    return True, "ok", None


def watch_ci(
    repo_root=".",
    sha=None,
    repo=None,
    required_workflows=DEFAULT_REQUIRED_WORKFLOWS,
    required_jobs=DEFAULT_REQUIRED_JOBS,
    optional_workflows=DEFAULT_OPTIONAL_WORKFLOWS,
    allowed_events=DEFAULT_EVENTS,
    appear_timeout=180,
    watch_timeout=3600,
    poll_interval=10,
    track_head=True,
    max_restarts=10,
    which_fn=shutil.which,
    runner=subprocess.run,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
    head_sha_fn=None,
    quiet=False,
):
    """Watch required CI for target SHA. Returns (exit_code, report_dict)."""
    report = {
        "status": "BLOCKED",
        "sha": None,
        "repo": repo,
        "restarts": 0,
        "runs": [],
        "errors": [],
    }

    ok, gh_err = check_gh_ready(which_fn=which_fn, runner=runner)
    if not ok:
        report["errors"].append(gh_err)
        return 1, report

    if head_sha_fn is None:
        def head_sha_fn():
            return get_head_sha(repo_root, runner=runner)

    try:
        target_sha = _normalize_sha(sha) if sha else head_sha_fn()
    except Exception as exc:
        report["errors"].append(str(exc))
        return 1, report

    if repo is None:
        repo = detect_github_repo(repo_root, runner=runner)
    report["repo"] = repo

    restarts = 0
    while True:
        report["sha"] = target_sha
        report["runs"] = []
        report["errors"] = []
        _log(f"Watching required CI for exact SHA {target_sha} (workflows: {', '.join(required_workflows)})", quiet)

        # Phase 1: wait for all required workflows to appear for target_sha.
        appear_deadline = clock_fn() + max(0, appear_timeout)
        selected = {}
        restarted = False
        while True:
            if track_head:
                try:
                    cur_head = head_sha_fn()
                except Exception as exc:
                    report["errors"].append(f"Failed checking HEAD during CI wait: {exc}")
                    return 1, report
                if cur_head != target_sha:
                    restarts += 1
                    report["restarts"] = restarts
                    if restarts > max_restarts:
                        report["errors"].append(
                            f"HEAD changed too many times ({restarts} > max_restarts={max_restarts}); aborting."
                        )
                        return 1, report
                    _log(f"HEAD changed ({target_sha[:8]} -> {cur_head[:8]}); restarting CI watch.", quiet)
                    target_sha = cur_head
                    restarted = True
                    break

            try:
                all_runs = list_runs_for_sha(target_sha, repo=repo, repo_root=repo_root, runner=runner)
            except RuntimeError as exc:
                report["errors"].append(str(exc))
                return 1, report

            selected = filter_required_runs(
                all_runs, target_sha, required_workflows, optional_workflows, allowed_events
            )
            missing = missing_required_workflows(selected, required_workflows)
            if not missing:
                break
            if clock_fn() >= appear_deadline:
                report["status"] = "BLOCKED"
                report["errors"].append(
                    f"Timed out after {appear_timeout}s waiting for required workflow(s) on {target_sha}: "
                    f"{', '.join(missing)}"
                )
                return 1, report
            sleep_fn(poll_interval)

        if restarted:
            continue

        # Phase 2: watch each required run to terminal state.
        watch_deadline = clock_fn() + max(0, watch_timeout)
        all_ok = True
        for (wname, ev), run in sorted(selected.items()):
            if track_head:
                try:
                    cur_head = head_sha_fn()
                except Exception as exc:
                    report["errors"].append(f"Failed checking HEAD before watching run: {exc}")
                    return 1, report
                if cur_head != target_sha:
                    restarts += 1
                    report["restarts"] = restarts
                    if restarts > max_restarts:
                        report["errors"].append(
                            f"HEAD changed too many times ({restarts} > max_restarts={max_restarts}); aborting."
                        )
                        return 1, report
                    _log(f"HEAD changed ({target_sha[:8]} -> {cur_head[:8]}); restarting CI watch.", quiet)
                    target_sha = cur_head
                    restarted = True
                    break

            run_id = run.get("databaseId")
            if not isinstance(run_id, int) or isinstance(run_id, bool) or run_id <= 0:
                all_ok = False
                report["errors"].append(
                    f"Required workflow '{wname}' ({ev}) returned invalid databaseId: {run_id!r}"
                )
                continue
            run_url = run.get("url") or ""
            status = str(run.get("status") or "unknown")
            watch_note = None

            if status != "completed":
                remaining = watch_deadline - clock_fn()
                if remaining <= 0:
                    report["status"] = "CI_PENDING"
                    report["errors"].append(
                        f"Watch timeout ({watch_timeout}s) expired before '{wname}' run {run_id} completed."
                    )
                    return 1, report
                _log(f"Watching {wname} ({ev}) run {run_id}: {run_url}", quiet)
                w_ok, w_kind, w_err = watch_run_until_terminal(
                    run_id, remaining, repo=repo, repo_root=repo_root, runner=runner
                )
                if not w_ok:
                    watch_note = w_err
                    if w_kind == "timeout":
                        report["status"] = "CI_PENDING"
                        report["errors"].append(w_err)
                        report["runs"].append({
                            "workflowName": wname,
                            "event": ev,
                            "runId": run_id,
                            "sha": target_sha,
                            "url": run_url,
                            "status": status,
                            "conclusion": "timeout",
                            "jobs": [],
                        })
                        return 1, report

            try:
                detail = view_run_details(run_id, repo=repo, repo_root=repo_root, runner=runner)
            except RuntimeError as exc:
                report["errors"].append(str(exc))
                return 1, report

            run_ok, run_errors, job_summaries = evaluate_run_and_jobs(
                detail, required_jobs, expected_sha=target_sha
            )
            rec = {
                "workflowName": detail.get("workflowName") or wname,
                "event": detail.get("event") or ev,
                "runId": detail.get("databaseId") or run_id,
                "sha": target_sha,
                "url": detail.get("url") or run_url,
                "status": detail.get("status") or "unknown",
                "conclusion": detail.get("conclusion") or "unknown",
                "jobs": job_summaries,
            }
            if not run_ok:
                all_ok = False
                if watch_note:
                    report["errors"].append(watch_note)
                report["errors"].extend(run_errors)
                rec["failedLogHint"] = f"gh run view {run_id} --log-failed"
                rec["failedLogExcerpt"] = fetch_failed_log_excerpt(
                    run_id, repo=repo, repo_root=repo_root, runner=runner
                )
            elif watch_note:
                # Never ignore a nonzero watch exit even if subsequent view looked green.
                all_ok = False
                report["errors"].append(watch_note)

            report["runs"].append(rec)

        if restarted:
            continue

        # Final HEAD stability check before declaring CI_VERIFIED.
        if track_head:
            try:
                final_head = head_sha_fn()
            except Exception as exc:
                report["errors"].append(f"Failed final HEAD check: {exc}")
                return 1, report
            if final_head != target_sha:
                restarts += 1
                report["restarts"] = restarts
                if restarts > max_restarts:
                    report["errors"].append(
                        f"HEAD changed too many times ({restarts} > max_restarts={max_restarts}); aborting."
                    )
                    return 1, report
                _log(f"HEAD changed after watch ({target_sha[:8]} -> {final_head[:8]}); restarting CI watch.", quiet)
                target_sha = final_head
                continue

        if all_ok and report["runs"]:
            report["status"] = "CI_VERIFIED"
            return 0, report

        report["status"] = "BLOCKED"
        if not report["errors"]:
            report["errors"].append(f"No verified passing runs recorded for {target_sha}")
        return 1, report


def _format_report(report):
    lines = [f"=== EVE CI Watch: {report['status']} @ {report.get('sha') or 'unknown'} ==="]
    for run in report.get("runs", []):
        lines.append(
            f"- {run['workflowName']} ({run['event']}) run #{run['runId']}: "
            f"status={run['status']}, conclusion={run['conclusion']} | {run['url']}"
        )
        for job in run.get("jobs", []):
            lines.append(f"    * {job['name']}: status={job['status']}, conclusion={job['conclusion']}")
        if run.get("failedLogHint"):
            lines.append(f"    ! Failure log command: {run['failedLogHint']}")
        if run.get("failedLogExcerpt"):
            lines.append("    ! Failure log excerpt:")
            for ln in run["failedLogExcerpt"].splitlines()[-20:]:
                lines.append(f"      {ln}")
    if report.get("errors"):
        lines.append("Errors:")
        for err in report["errors"]:
            lines.append(f"  - {err}")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description="Watch required EVE GitHub Actions CI for an exact commit SHA.")
    parser.add_argument("--repo-root", default=".", help="Path to EVE git repository root")
    parser.add_argument("--sha", default=None, help="Exact 40-char commit SHA (default: git HEAD)")
    parser.add_argument("--repo", default=None, help="GitHub repository owner/name (auto-detected if omitted)")
    parser.add_argument("--workflow", action="append", dest="workflows", help="Required workflow name (repeatable)")
    parser.add_argument("--required-job", action="append", dest="required_jobs", help="Required job name (repeatable)")
    parser.add_argument(
        "--optional-workflow", action="append", dest="optional_workflows",
        help="Optional workflow name excluded from ordinary CI (repeatable)",
    )
    parser.add_argument("--event", action="append", dest="events", help="Allowed event type (repeatable)")
    parser.add_argument("--appear-timeout", type=int, default=180, help="Seconds to wait for runs to appear")
    parser.add_argument("--watch-timeout", type=int, default=3600, help="Seconds to wait for runs to finish")
    parser.add_argument("--poll-interval", type=int, default=10, help="Seconds between discovery polls")
    parser.add_argument("--no-track-head", action="store_true", help="Do not restart if local HEAD changes")
    parser.add_argument("--json", action="store_true", help="Emit JSON report")
    args = parser.parse_args(argv)

    # Track HEAD by default when watching HEAD, or unless explicitly disabled.
    track_head = (args.sha is None) and (not args.no_track_head)
    code, report = watch_ci(
        repo_root=os.path.abspath(args.repo_root),
        sha=args.sha,
        repo=args.repo,
        required_workflows=tuple(args.workflows) if args.workflows else DEFAULT_REQUIRED_WORKFLOWS,
        required_jobs=tuple(args.required_jobs) if args.required_jobs else DEFAULT_REQUIRED_JOBS,
        optional_workflows=(
            tuple(args.optional_workflows) if args.optional_workflows else DEFAULT_OPTIONAL_WORKFLOWS
        ),
        allowed_events=tuple(args.events) if args.events else DEFAULT_EVENTS,
        appear_timeout=args.appear_timeout,
        watch_timeout=args.watch_timeout,
        poll_interval=args.poll_interval,
        track_head=track_head,
        quiet=args.json,
    )
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(_format_report(report))
    sys.exit(code)


if __name__ == "__main__":
    main()

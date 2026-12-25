#!/usr/bin/env python3
"""
Read-only production deployment guard for EVE Worker/D1 releases.
Validates repository identity, immutable owner identity (repo owner, actor,
and triggering_actor), single-action manual operation authorization,
non-rerun attempt=1 dispatch identity, refs/heads/main, automatic binding to
immutable dispatched github.sha (with optional matching expected_sha override),
checked-out HEAD, live remote main tip, and a completed successful trusted push
build of .github/workflows/build.yml covering every mandatory job with strict
pagination, duplicate detection, run/job/attempt binding, and post-jobs run
revalidation.

Pure Python 3 stdlib (zero external dependencies). Never logs tokens.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

EXPECTED_REPO_FULL_NAME = "vishu762701/eve-app"
EXPECTED_REPO_ID = 1466608878
EXPECTED_OWNER_LOGIN = "vishu762701"
EXPECTED_OWNER_ID = 331275448
EXPECTED_BRANCH = "main"
EXPECTED_REF = "refs/heads/main"
EXPECTED_EVENT = "workflow_dispatch"
DEPLOY_WORKFLOW_PATH = ".github/workflows/deploy-worker.yml"
OPERATION_PREFLIGHT = "Read-only preflight"
OPERATION_DEPLOY = "Deploy production"
TRUSTED_BUILD_WORKFLOW_FILE = "build.yml"
TRUSTED_BUILD_WORKFLOW_PATH = ".github/workflows/build.yml"
MANDATORY_BUILD_JOBS = (
    "Telegram Port Integrity",
    "backend",
    "Build New Android App (android/)",
)
_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
_POS_INT_RE = re.compile(r"^[1-9][0-9]*$")
_MAX_PAGES = 20


def _is_non_negative_int(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def _is_positive_int(value):
    return isinstance(value, int) and not isinstance(value, bool) and value > 0


def _github_get_json(url, token, timeout=15):
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {token}",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "eve-production-deploy-guard",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                raise RuntimeError(f"GitHub API returned unexpected HTTP {resp.status} for {url}")
            raw = resp.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        raise RuntimeError(f"GitHub API HTTP {exc.code} for {url}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"GitHub API request failed for {url}: {exc.reason}") from None
    except TimeoutError:
        raise RuntimeError(f"GitHub API request timed out for {url}") from None
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        raise RuntimeError(f"GitHub API returned invalid JSON for {url}") from None
    if not isinstance(data, dict):
        raise RuntimeError(f"GitHub API returned non-object JSON for {url}")
    return data


def _fetch_paginated_list(base_url, list_key, token, fetch_fn, timeout=15):
    items = []
    seen_ids = set()
    expected_total = None
    sep = "&" if "?" in base_url else "?"
    for page in range(1, _MAX_PAGES + 1):
        url = f"{base_url}{sep}per_page=100&page={page}"
        data = fetch_fn(url, token, timeout)
        if not isinstance(data, dict):
            raise RuntimeError(f"Malformed paginated API response for {url}")
        page_items = data.get(list_key)
        total = data.get("total_count")
        if not isinstance(page_items, list) or not _is_non_negative_int(total):
            raise RuntimeError(f"Missing '{list_key}' or valid 'total_count' in response for {url}")
        if expected_total is None:
            expected_total = total
        elif total != expected_total:
            raise RuntimeError(
                f"Inconsistent total_count across pages for {base_url}: "
                f"page 1 declared {expected_total}, page {page} declared {total}"
            )
        for idx, item in enumerate(page_items):
            if not isinstance(item, dict):
                raise RuntimeError(f"Malformed item at {url} index {idx}: expected object")
            item_id = item.get("id")
            if not _is_positive_int(item_id):
                raise RuntimeError(f"Missing or invalid numeric 'id' in '{list_key}' item at {url} index {idx}")
            if item_id in seen_ids:
                raise RuntimeError(f"Duplicate '{list_key}' item id {item_id} returned by {url}")
            seen_ids.add(item_id)
            items.append(item)
        if len(items) > expected_total:
            raise RuntimeError(
                f"Paginated response for {base_url} exceeded declared total_count: "
                f"got {len(items)} > {expected_total}"
            )
        if len(items) == expected_total:
            return items
        if not page_items:
            raise RuntimeError(
                f"Incomplete paginated response for {url}: got {len(items)} of {expected_total}"
            )
    raise RuntimeError(f"Pagination cap ({_MAX_PAGES} pages) exceeded for {base_url}")


def _get_local_head(repo_root):
    try:
        res = subprocess.run(
            ["git", "-C", repo_root, "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            check=True,
        )
        return res.stdout.strip().lower()
    except Exception as exc:
        raise RuntimeError(f"Unable to read local git HEAD: {exc}") from None


def _run_matches_identity(run, target_sha):
    if not isinstance(run, dict):
        return False
    run_repo = run.get("repository")
    if isinstance(run_repo, dict):
        if run_repo.get("id") is not None and run_repo.get("id") != EXPECTED_REPO_ID:
            return False
        if (
            run_repo.get("full_name") is not None
            and run_repo.get("full_name") != EXPECTED_REPO_FULL_NAME
        ):
            return False
    if run.get("path") != TRUSTED_BUILD_WORKFLOW_PATH:
        return False
    if run.get("event") != "push":
        return False
    if run.get("head_branch") != EXPECTED_BRANCH:
        return False
    if not isinstance(run.get("head_sha"), str) or run["head_sha"].lower() != target_sha:
        return False
    return True


def validate_context_env(env, mode):
    errors = []
    if mode not in ("preflight", "deploy"):
        return [f"Unsupported guard mode '{mode}'"]

    repo = (env.get("GITHUB_REPOSITORY") or "").strip()
    if repo != EXPECTED_REPO_FULL_NAME:
        errors.append(
            f"Unauthorized repository '{repo}' (expected '{EXPECTED_REPO_FULL_NAME}')"
        )

    repo_id = (env.get("GITHUB_REPOSITORY_ID") or "").strip()
    if repo_id != str(EXPECTED_REPO_ID):
        errors.append(
            f"Unauthorized or missing repository ID '{repo_id}' (expected '{EXPECTED_REPO_ID}')"
        )

    event_name = (env.get("GITHUB_EVENT_NAME") or "").strip()
    if event_name != EXPECTED_EVENT:
        errors.append(
            f"Unauthorized trigger event '{event_name}' (expected '{EXPECTED_EVENT}')"
        )

    ref = (env.get("GITHUB_REF") or "").strip()
    if ref != EXPECTED_REF:
        errors.append(f"Unauthorized ref '{ref}' (expected '{EXPECTED_REF}')")

    sha = (env.get("GITHUB_SHA") or "").strip().lower()
    if not _SHA_RE.fullmatch(sha):
        errors.append(f"Invalid or missing 40-char commit SHA '{sha}'")

    # Automatic SHA binding: blank/missing EXPECTED_SHA binds to immutable GITHUB_SHA.
    # If an explicit EXPECTED_SHA override is supplied, it must be valid and strictly match GITHUB_SHA.
    expected_sha = (env.get("EXPECTED_SHA") or "").strip().lower()
    if expected_sha:
        if not _SHA_RE.fullmatch(expected_sha):
            errors.append(
                f"Invalid expected_sha format '{expected_sha}' (must be 40 hex chars)"
            )
        elif sha and expected_sha != sha:
            errors.append(
                f"Reviewed commit SHA mismatch: expected_sha={expected_sha} != workflow SHA={sha}"
            )

    operation = (env.get("DEPLOY_OPERATION") or "").strip()
    if mode == "deploy":
        if operation != OPERATION_DEPLOY:
            errors.append(
                f"Missing explicit production authorization (DEPLOY_OPERATION must be '{OPERATION_DEPLOY}', got '{operation}')"
            )
        actor = (env.get("GITHUB_ACTOR") or "").strip()
        if actor != EXPECTED_OWNER_LOGIN:
            errors.append(
                f"Unauthorized actor '{actor}' (expected owner '{EXPECTED_OWNER_LOGIN}')"
            )
        actor_id = (env.get("GITHUB_ACTOR_ID") or "").strip()
        if actor_id != str(EXPECTED_OWNER_ID):
            errors.append(
                f"Unauthorized or missing actor ID '{actor_id}' (expected '{EXPECTED_OWNER_ID}')"
            )
        triggering_actor = (env.get("GITHUB_TRIGGERING_ACTOR") or "").strip()
        if triggering_actor != EXPECTED_OWNER_LOGIN:
            errors.append(
                f"Unauthorized triggering_actor '{triggering_actor}' (expected owner '{EXPECTED_OWNER_LOGIN}')"
            )
        run_attempt = (env.get("GITHUB_RUN_ATTEMPT") or "").strip()
        if run_attempt != "1":
            errors.append(
                f"Reruns are forbidden for live production deployment (GITHUB_RUN_ATTEMPT='{run_attempt}', expected '1')"
            )
        run_id = (env.get("GITHUB_RUN_ID") or "").strip()
        if not _POS_INT_RE.fullmatch(run_id):
            errors.append(
                f"Invalid or missing GITHUB_RUN_ID '{run_id}' (expected positive integer)"
            )
    elif operation and operation not in (OPERATION_PREFLIGHT, OPERATION_DEPLOY):
        errors.append(
            f"Unsupported DEPLOY_OPERATION '{operation}' (expected '{OPERATION_PREFLIGHT}' or '{OPERATION_DEPLOY}')"
        )

    return errors


def validate_build_run_and_jobs(runs, target_sha, fetch_jobs_fn, fetch_run_fn=None):
    errors = []
    matching = [run for run in runs if _run_matches_identity(run, target_sha)]
    if not matching:
        return [
            f"No trusted '{TRUSTED_BUILD_WORKFLOW_PATH}' push run on '{EXPECTED_BRANCH}' "
            f"found for exact SHA {target_sha}"
        ]

    # Pick the newest matching run by (run_id, run_attempt) so a newer failed/cancelled rerun fails closed.
    def _sort_key(r):
        rid = r.get("id")
        att = r.get("run_attempt", 1)
        return (rid if _is_positive_int(rid) else -1, att if _is_positive_int(att) else -1)

    latest = max(matching, key=_sort_key)
    run_id = latest.get("id")
    if not _is_positive_int(run_id):
        return ["Matched build workflow run is missing a valid positive numeric 'id'"]

    run_attempt = latest.get("run_attempt", 1)
    if not _is_positive_int(run_attempt):
        return [f"Matched build workflow run {run_id} has invalid 'run_attempt': {run_attempt!r}"]

    if latest.get("status") != "completed" or latest.get("conclusion") != "success":
        return [
            f"Latest trusted build run {run_id} (attempt {run_attempt}) for SHA {target_sha} is not green "
            f"(status={latest.get('status')}, conclusion={latest.get('conclusion')})"
        ]

    jobs = fetch_jobs_fn(run_id)
    if not isinstance(jobs, list):
        return [f"Malformed jobs list for build run {run_id}"]

    by_name = {}
    for job in jobs:
        if not isinstance(job, dict):
            return [f"Malformed non-object job entry in build run {run_id}"]
        job_run_id = job.get("run_id")
        if job_run_id is not None and (not _is_positive_int(job_run_id) or job_run_id != run_id):
            errors.append(
                f"Job '{job.get('name')}' run_id mismatch: got {job_run_id!r}, expected {run_id}"
            )
            continue
        job_sha = job.get("head_sha")
        if job_sha is not None and (not isinstance(job_sha, str) or job_sha.lower() != target_sha):
            errors.append(
                f"Job '{job.get('name')}' head_sha mismatch: got {job_sha!r}, expected '{target_sha}'"
            )
            continue
        job_attempt = job.get("run_attempt")
        if job_attempt is not None:
            if not _is_positive_int(job_attempt):
                errors.append(
                    f"Job '{job.get('name')}' has invalid run_attempt: {job_attempt!r}"
                )
                continue
            # Partial reruns may legitimately retain earlier successful prerequisite jobs (<= run_attempt),
            # while a job from a newer attempt (> run_attempt) indicates a rerun started after run selection.
            if job_attempt > run_attempt:
                errors.append(
                    f"Job '{job.get('name')}' belongs to newer run_attempt {job_attempt} "
                    f"> selected run {run_id} attempt {run_attempt}"
                )
                continue
        jname = job.get("name")
        if isinstance(jname, str) and jname:
            by_name.setdefault(jname, []).append(job)

    for required in MANDATORY_BUILD_JOBS:
        entries = by_name.get(required, [])
        if not entries:
            errors.append(
                f"Mandatory job '{required}' is missing from build run {run_id} (SHA {target_sha})"
            )
            continue
        if len(entries) > 1:
            errors.append(
                f"Duplicate mandatory job '{required}' entries found in build run {run_id} "
                f"(expected exactly 1 effective result, got {len(entries)})"
            )
            continue
        entry = entries[0]
        if entry.get("status") != "completed" or entry.get("conclusion") != "success":
            errors.append(
                f"Mandatory job '{required}' in build run {run_id} is not successful "
                f"(status={entry.get('status')}, conclusion={entry.get('conclusion')})"
            )

    if errors:
        return errors

    if fetch_run_fn is not None:
        refreshed = fetch_run_fn(run_id)
        if not _run_matches_identity(refreshed, target_sha):
            return [
                f"Revalidated build run {run_id} failed identity verification after fetching jobs"
            ]
        refreshed_id = refreshed.get("id")
        refreshed_attempt = refreshed.get("run_attempt", 1)
        if refreshed_id != run_id or not _is_positive_int(refreshed_attempt):
            return [
                f"Revalidated build run mismatch: id={refreshed_id!r}, run_attempt={refreshed_attempt!r}"
            ]
        if refreshed_attempt != run_attempt:
            return [
                f"Build run {run_id} changed attempt during verification "
                f"(selected attempt {run_attempt}, revalidated attempt {refreshed_attempt})"
            ]
        if refreshed.get("status") != "completed" or refreshed.get("conclusion") != "success":
            return [
                f"Revalidated build run {run_id} (attempt {refreshed_attempt}) is no longer green "
                f"(status={refreshed.get('status')}, conclusion={refreshed.get('conclusion')})"
            ]

    return []


def verify_production_deploy(
    env,
    mode="deploy",
    repo_root=".",
    check_local_head=False,
    api_base="https://api.github.com",
    fetch_fn=_github_get_json,
    local_head_fn=_get_local_head,
):
    errors = validate_context_env(env, mode)
    if errors:
        return errors

    if mode == "preflight":
        return []

    target_sha = env["GITHUB_SHA"].strip().lower()
    if check_local_head:
        try:
            local_head = local_head_fn(repo_root)
        except RuntimeError as exc:
            return [str(exc)]
        if local_head != target_sha:
            return [
                f"Checked-out HEAD ({local_head}) does not match workflow SHA ({target_sha})"
            ]

    token = (env.get("GITHUB_TOKEN") or "").strip()
    if not token:
        return ["Missing GITHUB_TOKEN required for read-only GitHub API verification"]

    repo_url = f"{api_base.rstrip('/')}/repos/{EXPECTED_REPO_FULL_NAME}"
    try:
        repo_meta = fetch_fn(repo_url, token, 15)
    except RuntimeError as exc:
        return [f"Repository verification failed: {exc}"]

    if (
        repo_meta.get("id") != EXPECTED_REPO_ID
        or repo_meta.get("full_name") != EXPECTED_REPO_FULL_NAME
        or repo_meta.get("default_branch") != EXPECTED_BRANCH
    ):
        return [
            f"GitHub API repository identity mismatch: id={repo_meta.get('id')}, "
            f"full_name={repo_meta.get('full_name')}, default_branch={repo_meta.get('default_branch')}"
        ]

    repo_owner = repo_meta.get("owner")
    if (
        not isinstance(repo_owner, dict)
        or not _is_positive_int(repo_owner.get("id"))
        or repo_owner.get("id") != EXPECTED_OWNER_ID
        or repo_owner.get("login") != EXPECTED_OWNER_LOGIN
        or repo_owner.get("type") != "User"
    ):
        return [
            f"GitHub API repository owner mismatch: expected {EXPECTED_OWNER_LOGIN} ({EXPECTED_OWNER_ID}, type=User)"
        ]

    dispatch_run_id = int(env["GITHUB_RUN_ID"].strip())
    dispatch_run_url = f"{repo_url}/actions/runs/{dispatch_run_id}"
    try:
        dispatch_run = fetch_fn(dispatch_run_url, token, 15)
    except RuntimeError as exc:
        return [f"Dispatch run owner verification failed: {exc}"]

    if not isinstance(dispatch_run, dict):
        return [f"Malformed dispatch run response for run {dispatch_run_id}"]
    dispatch_repo = dispatch_run.get("repository")
    dispatch_actor = dispatch_run.get("actor")
    dispatch_trigger = dispatch_run.get("triggering_actor")
    dispatch_attempt = dispatch_run.get("run_attempt")
    dispatch_errors = []
    if not _is_positive_int(dispatch_run.get("id")) or dispatch_run.get("id") != dispatch_run_id:
        dispatch_errors.append(
            f"Dispatch run ID mismatch: got {dispatch_run.get('id')!r}, expected {dispatch_run_id}"
        )
    if dispatch_run.get("path") != DEPLOY_WORKFLOW_PATH:
        dispatch_errors.append(
            f"Dispatch run workflow path mismatch: got {dispatch_run.get('path')!r}, expected '{DEPLOY_WORKFLOW_PATH}'"
        )
    if dispatch_run.get("event") != EXPECTED_EVENT:
        dispatch_errors.append(
            f"Dispatch run event mismatch: got {dispatch_run.get('event')!r}, expected '{EXPECTED_EVENT}'"
        )
    if dispatch_run.get("head_branch") != EXPECTED_BRANCH:
        dispatch_errors.append(
            f"Dispatch run branch mismatch: got {dispatch_run.get('head_branch')!r}, expected '{EXPECTED_BRANCH}'"
        )
    if not isinstance(dispatch_run.get("head_sha"), str) or dispatch_run["head_sha"].lower() != target_sha:
        dispatch_errors.append(
            f"Dispatch run SHA mismatch: got {dispatch_run.get('head_sha')!r}, expected '{target_sha}'"
        )
    if not _is_positive_int(dispatch_attempt) or dispatch_attempt != 1:
        dispatch_errors.append(
            f"Reruns are forbidden for live production deployment (API run_attempt={dispatch_attempt!r}, expected 1)"
        )
    if (
        not isinstance(dispatch_repo, dict)
        or not _is_positive_int(dispatch_repo.get("id"))
        or dispatch_repo.get("id") != EXPECTED_REPO_ID
        or dispatch_repo.get("full_name") != EXPECTED_REPO_FULL_NAME
    ):
        dispatch_errors.append("Dispatch run repository identity mismatch")
    if (
        not isinstance(dispatch_actor, dict)
        or not _is_positive_int(dispatch_actor.get("id"))
        or dispatch_actor.get("id") != EXPECTED_OWNER_ID
        or dispatch_actor.get("login") != EXPECTED_OWNER_LOGIN
    ):
        dispatch_errors.append(
            f"Unauthorized dispatch run actor (expected owner {EXPECTED_OWNER_LOGIN} / ID {EXPECTED_OWNER_ID})"
        )
    if (
        not isinstance(dispatch_trigger, dict)
        or not _is_positive_int(dispatch_trigger.get("id"))
        or dispatch_trigger.get("id") != EXPECTED_OWNER_ID
        or dispatch_trigger.get("login") != EXPECTED_OWNER_LOGIN
    ):
        dispatch_errors.append(
            f"Unauthorized dispatch run triggering_actor (expected owner {EXPECTED_OWNER_LOGIN} / ID {EXPECTED_OWNER_ID})"
        )
    if dispatch_errors:
        return dispatch_errors

    ref_url = f"{repo_url}/git/ref/heads/{EXPECTED_BRANCH}"
    try:
        ref_meta = fetch_fn(ref_url, token, 15)
    except RuntimeError as exc:
        return [f"Remote main tip verification failed: {exc}"]

    obj = ref_meta.get("object") if isinstance(ref_meta, dict) else None
    remote_tip = obj.get("sha") if isinstance(obj, dict) else None
    if not isinstance(remote_tip, str) or remote_tip.lower() != target_sha:
        return [
            f"Remote origin/main tip ({remote_tip}) does not match reviewed workflow SHA ({target_sha})"
        ]

    query = urllib.parse.urlencode(
        {"event": "push", "branch": EXPECTED_BRANCH, "head_sha": target_sha}
    )
    runs_url = f"{repo_url}/actions/workflows/{TRUSTED_BUILD_WORKFLOW_FILE}/runs?{query}"
    try:
        runs = _fetch_paginated_list(runs_url, "workflow_runs", token, fetch_fn)
    except RuntimeError as exc:
        return [f"Build workflow lookup failed: {exc}"]

    def _fetch_jobs(run_id):
        jobs_url = f"{repo_url}/actions/runs/{run_id}/jobs?filter=latest"
        return _fetch_paginated_list(jobs_url, "jobs", token, fetch_fn)

    def _fetch_run(run_id):
        run_url = f"{repo_url}/actions/runs/{run_id}"
        return fetch_fn(run_url, token, 15)

    try:
        return validate_build_run_and_jobs(runs, target_sha, _fetch_jobs, fetch_run_fn=_fetch_run)
    except RuntimeError as exc:
        return [f"Build job verification failed: {exc}"]


def main():
    parser = argparse.ArgumentParser(
        description="Verify EVE production deployment authorization and exact-SHA CI evidence."
    )
    parser.add_argument("--mode", choices=("preflight", "deploy"), required=True)
    parser.add_argument("--repo-root", default=".")
    parser.add_argument("--check-local-head", action="store_true")
    args = parser.parse_args()

    errors = verify_production_deploy(
        os.environ,
        mode=args.mode,
        repo_root=os.path.abspath(args.repo_root),
        check_local_head=args.check_local_head,
    )
    if errors:
        for err in errors:
            print(f"::error::{err}", file=sys.stderr)
        sys.exit(1)
    print(f"PASS: Production deploy guard ({args.mode}) verified for {EXPECTED_REPO_FULL_NAME}.")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Focused unit tests for verify_production_deploy.py using realistic synthetic GitHub API fixtures."""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_production_deploy as vpd

GOOD_SHA = "a" * 40
STALE_SHA = "b" * 40
RUN_ID = 51608549867
DISPATCH_RUN_ID = 51762143612


def _base_env(**overrides):
    env = {
        "GITHUB_REPOSITORY": vpd.EXPECTED_REPO_FULL_NAME,
        "GITHUB_REPOSITORY_ID": str(vpd.EXPECTED_REPO_ID),
        "GITHUB_EVENT_NAME": "workflow_dispatch",
        "GITHUB_REF": "refs/heads/main",
        "GITHUB_SHA": GOOD_SHA,
        "GITHUB_RUN_ID": str(DISPATCH_RUN_ID),
        "GITHUB_RUN_ATTEMPT": "1",
        "GITHUB_ACTOR": vpd.EXPECTED_OWNER_LOGIN,
        "GITHUB_ACTOR_ID": str(vpd.EXPECTED_OWNER_ID),
        "GITHUB_TRIGGERING_ACTOR": vpd.EXPECTED_OWNER_LOGIN,
        "DEPLOY_OPERATION": vpd.OPERATION_DEPLOY,
        "GITHUB_TOKEN": "synthetic-test-token",
    }
    env.update(overrides)
    return env


def _make_dispatch_run(
    run_id=DISPATCH_RUN_ID,
    run_attempt=1,
    sha=GOOD_SHA,
    event="workflow_dispatch",
    branch="main",
    path=vpd.DEPLOY_WORKFLOW_PATH,
    actor_login=vpd.EXPECTED_OWNER_LOGIN,
    actor_id=vpd.EXPECTED_OWNER_ID,
    trigger_login=vpd.EXPECTED_OWNER_LOGIN,
    trigger_id=vpd.EXPECTED_OWNER_ID,
    repo_id=vpd.EXPECTED_REPO_ID,
    repo_full_name=vpd.EXPECTED_REPO_FULL_NAME,
):
    return {
        "id": run_id,
        "path": path,
        "event": event,
        "head_branch": branch,
        "head_sha": sha,
        "run_attempt": run_attempt,
        "repository": {"id": repo_id, "full_name": repo_full_name},
        "actor": {"id": actor_id, "login": actor_login},
        "triggering_actor": {"id": trigger_id, "login": trigger_login},
    }


def _make_run(run_id=RUN_ID, run_attempt=1, status="completed", conclusion="success", sha=GOOD_SHA):
    return {
        "id": run_id,
        "run_attempt": run_attempt,
        "path": ".github/workflows/build.yml",
        "event": "push",
        "head_branch": "main",
        "head_sha": sha,
        "status": status,
        "conclusion": conclusion,
        "repository": {"id": vpd.EXPECTED_REPO_ID, "full_name": vpd.EXPECTED_REPO_FULL_NAME},
    }


def _make_job(job_id, name, status="completed", conclusion="success", run_id=RUN_ID, run_attempt=1, sha=GOOD_SHA):
    return {
        "id": job_id,
        "run_id": run_id,
        "run_attempt": run_attempt,
        "head_sha": sha,
        "name": name,
        "status": status,
        "conclusion": conclusion,
    }


def _good_jobs(run_id=RUN_ID, run_attempt=1, sha=GOOD_SHA):
    return [
        _make_job(101, "Telegram Port Integrity", run_id=run_id, run_attempt=run_attempt, sha=sha),
        _make_job(102, "backend", run_id=run_id, run_attempt=run_attempt, sha=sha),
        _make_job(103, "Build New Android App (android/)", run_id=run_id, run_attempt=run_attempt, sha=sha),
        _make_job(104, "Publish verified debug APK", status="completed", conclusion="skipped", run_id=run_id, run_attempt=run_attempt, sha=sha),
    ]


def _make_fetcher(
    remote_sha=GOOD_SHA,
    runs=None,
    job_pages=None,
    page_totals=None,
    run_detail_sequence=None,
    repo_override=None,
    dispatch_run_override=None,
    fail_url_part=None,
):
    if runs is None:
        runs = [_make_run()]
    if job_pages is None:
        job_pages = [_good_jobs()]
    default_total = sum(len(p) for p in job_pages)
    detail_calls = {"n": 0}

    def fetch(url, _token, _timeout):
        if fail_url_part and fail_url_part in url:
            raise RuntimeError("synthetic API failure")
        if url.endswith(f"/repos/{vpd.EXPECTED_REPO_FULL_NAME}"):
            return repo_override or {
                "id": vpd.EXPECTED_REPO_ID,
                "full_name": vpd.EXPECTED_REPO_FULL_NAME,
                "default_branch": "main",
                "owner": {
                    "id": vpd.EXPECTED_OWNER_ID,
                    "login": vpd.EXPECTED_OWNER_LOGIN,
                    "type": "User",
                },
            }
        if f"/actions/runs/{DISPATCH_RUN_ID}" in url and "/jobs" not in url:
            return dispatch_run_override if dispatch_run_override is not None else _make_dispatch_run()
        if "/git/ref/heads/main" in url:
            return {"object": {"sha": remote_sha}}
        if "/actions/workflows/build.yml/runs?" in url:
            return {"total_count": len(runs), "workflow_runs": runs}
        if "/jobs?" in url:
            page = 1
            for part in url.split("&"):
                if part.startswith("page="):
                    page = int(part.split("=", 1)[1])
            items = job_pages[page - 1] if 1 <= page <= len(job_pages) else []
            if page_totals is not None:
                total = page_totals[page - 1] if 1 <= page <= len(page_totals) else page_totals[-1]
            else:
                total = default_total
            return {"total_count": total, "jobs": items}
        if f"/actions/runs/{RUN_ID}" in url and "/jobs" not in url:
            if run_detail_sequence:
                idx = min(detail_calls["n"], len(run_detail_sequence) - 1)
                detail_calls["n"] += 1
                return run_detail_sequence[idx]
            return runs[-1]
        raise AssertionError(f"Unexpected URL: {url}")

    return fetch


class VerifyProductionDeployTest(unittest.TestCase):
    def test_automatic_dispatched_sha_binding_passes_without_manual_expected_sha(self):
        # No EXPECTED_SHA key at all
        errs_absent = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            check_local_head=True,
            fetch_fn=_make_fetcher(),
            local_head_fn=lambda _r: GOOD_SHA,
        )
        self.assertEqual(errs_absent, [])

        # Blank/whitespace EXPECTED_SHA auto-binds to GITHUB_SHA
        for blank in ("", "   "):
            errs_blank = vpd.verify_production_deploy(
                _base_env(EXPECTED_SHA=blank),
                mode="deploy",
                check_local_head=True,
                fetch_fn=_make_fetcher(),
                local_head_fn=lambda _r: GOOD_SHA,
            )
            self.assertEqual(errs_blank, [], f"Expected auto-bind for EXPECTED_SHA={blank!r}, got {errs_blank}")

        # Explicit matching override (including uppercase) passes
        errs_match = vpd.verify_production_deploy(
            _base_env(EXPECTED_SHA=GOOD_SHA.upper()),
            mode="deploy",
            check_local_head=True,
            fetch_fn=_make_fetcher(),
            local_head_fn=lambda _r: GOOD_SHA,
        )
        self.assertEqual(errs_match, [])

    def test_malformed_or_mismatching_expected_sha_rejected_in_deploy_and_preflight(self):
        for bad_sha in ("not-a-sha", "a" * 39, STALE_SHA):
            env_deploy = _base_env(EXPECTED_SHA=bad_sha)
            errs_deploy = vpd.verify_production_deploy(env_deploy, mode="deploy", fetch_fn=_make_fetcher())
            self.assertTrue(
                any("expected_sha" in e.lower() for e in errs_deploy),
                f"Expected deploy rejection for EXPECTED_SHA={bad_sha!r}, got: {errs_deploy}",
            )

            env_pf = _base_env(DEPLOY_OPERATION=vpd.OPERATION_PREFLIGHT, EXPECTED_SHA=bad_sha)
            errs_pf = vpd.verify_production_deploy(env_pf, mode="preflight")
            self.assertTrue(
                any("expected_sha" in e.lower() for e in errs_pf),
                f"Expected preflight rejection for EXPECTED_SHA={bad_sha!r}, got: {errs_pf}",
            )

        # Blank expected_sha remains permitted in read-only preflight mode
        errs_pf_ok = vpd.verify_production_deploy(
            _base_env(DEPLOY_OPERATION=vpd.OPERATION_PREFLIGHT, EXPECTED_SHA=""),
            mode="preflight",
        )
        self.assertEqual(errs_pf_ok, [])

    def test_duplicate_successful_mandatory_jobs_rejected(self):
        dup_jobs = _good_jobs() + [
            _make_job(999, "backend", status="completed", conclusion="success"),
        ]
        errs = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[dup_jobs]),
        )
        self.assertTrue(
            any("duplicate" in e.lower() and "backend" in e for e in errs),
            f"Expected duplicate mandatory job error, got: {errs}",
        )

    def test_strict_pagination_rejects_excess_changing_and_duplicate_items(self):
        # total_count=0 with 4 returned jobs MUST fail
        errs_excess = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[_good_jobs()], page_totals=[0]),
        )
        self.assertTrue(errs_excess, f"Expected failure for total_count=0 with 4 jobs, got: {errs_excess}")

        # Changing total_count across pages MUST fail
        page1 = [_make_job(101, "Telegram Port Integrity")]
        page2 = [
            _make_job(102, "backend"),
            _make_job(103, "Build New Android App (android/)"),
        ]
        errs_changed = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[page1, page2], page_totals=[3, 4]),
        )
        self.assertTrue(
            any("total_count" in e for e in errs_changed),
            f"Expected inconsistent total_count error, got: {errs_changed}",
        )

        # Duplicate item ID across pages MUST fail
        dup_page2 = [
            _make_job(101, "Telegram Port Integrity"),
            _make_job(102, "backend"),
        ]
        errs_dup_id = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[page1, dup_page2], page_totals=[3, 3]),
        )
        self.assertTrue(
            any("duplicate" in e.lower() for e in errs_dup_id),
            f"Expected duplicate item id error, got: {errs_dup_id}",
        )

        # Valid multi-page response succeeds
        errs_ok = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[page1, page2], page_totals=[3, 3]),
        )
        self.assertEqual(errs_ok, [])

    def test_inconsistent_run_job_identity_and_newer_job_attempt_rejected(self):
        # Wrong run_id on a mandatory job
        bad_run_jobs = _good_jobs()
        bad_run_jobs[1]["run_id"] = 999999
        errs_rid = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[bad_run_jobs]),
        )
        self.assertTrue(any("run_id" in e for e in errs_rid), errs_rid)

        # Wrong head_sha on a mandatory job
        bad_sha_jobs = _good_jobs()
        bad_sha_jobs[2]["head_sha"] = STALE_SHA
        errs_sha = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(job_pages=[bad_sha_jobs]),
        )
        self.assertTrue(any("head_sha" in e for e in errs_sha), errs_sha)

        # Job belonging to newer run_attempt than selected run (attempt 2 > run attempt 1)
        future_attempt_jobs = _good_jobs(run_attempt=1)
        future_attempt_jobs[1]["run_attempt"] = 2
        errs_att = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(runs=[_make_run(run_attempt=1)], job_pages=[future_attempt_jobs]),
        )
        self.assertTrue(any("attempt" in e.lower() for e in errs_att), errs_att)

    def test_legitimate_partial_rerun_reusing_earlier_successful_job_passes(self):
        # Run is at attempt 2 (succeeded); prerequisite job remained at attempt 1 (succeeded)
        partial_jobs = [
            _make_job(101, "Telegram Port Integrity", run_attempt=1),
            _make_job(102, "backend", run_attempt=2),
            _make_job(103, "Build New Android App (android/)", run_attempt=2),
        ]
        run_att2 = _make_run(run_attempt=2, status="completed", conclusion="success")
        errs = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(
                runs=[run_att2],
                job_pages=[partial_jobs],
                run_detail_sequence=[run_att2],
            ),
        )
        self.assertEqual(errs, [])

    def test_newer_rerun_starting_during_validation_fails_closed(self):
        # Initial runs lookup sees attempt 1 green; post-jobs revalidation sees attempt 2 in_progress
        run_att1 = _make_run(run_attempt=1, status="completed", conclusion="success")
        run_att2_running = _make_run(run_attempt=2, status="in_progress", conclusion=None)
        errs = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(
                runs=[run_att1],
                job_pages=[_good_jobs(run_attempt=1)],
                run_detail_sequence=[run_att2_running],
            ),
        )
        self.assertTrue(
            any("changed" in e.lower() or "attempt" in e.lower() or "not green" in e.lower() for e in errs),
            f"Expected rerun-during-validation failure, got: {errs}",
        )

    def test_stale_sha_wrong_branch_wrong_repo_and_latest_failed_attempt_fail(self):
        errs = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(remote_sha=STALE_SHA),
        )
        self.assertTrue(any("origin/main tip" in e for e in errs), errs)

        errs_branch = vpd.verify_production_deploy(
            _base_env(GITHUB_REF="refs/heads/feature"),
            mode="deploy",
            fetch_fn=_make_fetcher(),
        )
        self.assertTrue(any("Unauthorized ref" in e for e in errs_branch), errs_branch)

        errs_expected = vpd.verify_production_deploy(
            _base_env(EXPECTED_SHA=STALE_SHA),
            mode="deploy",
            fetch_fn=_make_fetcher(),
        )
        self.assertTrue(any("Reviewed commit SHA mismatch" in e for e in errs_expected), errs_expected)

        errs_repo = vpd.verify_production_deploy(
            _base_env(GITHUB_REPOSITORY="vishu762701/eve-mock-test-app"),
            mode="deploy",
            fetch_fn=_make_fetcher(),
        )
        self.assertTrue(any("Unauthorized repository" in e for e in errs_repo), errs_repo)

        # Realistic GitHub /runs response: single run object at latest attempt=2 with conclusion=failure
        errs_att2_fail = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(runs=[_make_run(run_attempt=2, status="completed", conclusion="failure")]),
        )
        self.assertTrue(any("not green" in e for e in errs_att2_fail), errs_att2_fail)

        # Two distinct push runs for same SHA: newer run_id failure overrides older green run_id
        runs = [
            _make_run(run_id=RUN_ID, run_attempt=1, status="completed", conclusion="success"),
            _make_run(run_id=RUN_ID + 1, run_attempt=1, status="completed", conclusion="failure"),
        ]
        errs_newer_run = vpd.verify_production_deploy(_base_env(), mode="deploy", fetch_fn=_make_fetcher(runs=runs))
        self.assertTrue(any("not green" in e for e in errs_newer_run), errs_newer_run)

    def test_missing_failed_cancelled_skipped_job_and_api_failure_fail_closed(self):
        missing = [j for j in _good_jobs() if j["name"] != "backend"]
        errs = vpd.verify_production_deploy(_base_env(), mode="deploy", fetch_fn=_make_fetcher(job_pages=[missing]))
        self.assertTrue(any("missing" in e and "backend" in e for e in errs), errs)

        for bad_conclusion in ("failure", "cancelled", "skipped"):
            jobs = _good_jobs()
            jobs[1] = _make_job(102, "backend", status="completed", conclusion=bad_conclusion)
            errs = vpd.verify_production_deploy(_base_env(), mode="deploy", fetch_fn=_make_fetcher(job_pages=[jobs]))
            self.assertTrue(any(bad_conclusion in e and "backend" in e for e in errs), errs)

        errs_tok = vpd.verify_production_deploy(_base_env(GITHUB_TOKEN=""), mode="deploy", fetch_fn=_make_fetcher())
        self.assertTrue(any("GITHUB_TOKEN" in e for e in errs_tok), errs_tok)

        for part in ("/git/ref/heads/main", "/actions/workflows/build.yml/runs?", "/jobs?", f"/actions/runs/{RUN_ID}"):
            if part == f"/actions/runs/{RUN_ID}":
                # Only fail the run-detail revalidation endpoint, not /jobs?
                base_f = _make_fetcher()

                def fail_detail(url, token, timeout):
                    if f"/actions/runs/{RUN_ID}" in url and "/jobs" not in url:
                        raise RuntimeError("synthetic API failure")
                    return base_f(url, token, timeout)

                errs_api = vpd.verify_production_deploy(_base_env(), mode="deploy", fetch_fn=fail_detail)
            else:
                errs_api = vpd.verify_production_deploy(
                    _base_env(),
                    mode="deploy",
                    fetch_fn=_make_fetcher(fail_url_part=part),
                )
            self.assertTrue(errs_api, f"Expected API failure for {part}")

    def test_preflight_and_missing_operation_cannot_reach_deploy(self):
        for bad_op in ("", vpd.OPERATION_PREFLIGHT, "true", "other"):
            errs = vpd.verify_production_deploy(
                _base_env(DEPLOY_OPERATION=bad_op),
                mode="deploy",
                fetch_fn=_make_fetcher(),
            )
            self.assertTrue(
                any("DEPLOY_OPERATION" in e for e in errs),
                f"Expected deploy rejection for DEPLOY_OPERATION={bad_op!r}, got {errs}",
            )

        errs_pf_unknown = vpd.verify_production_deploy(
            _base_env(DEPLOY_OPERATION="delete-prod"),
            mode="preflight",
        )
        self.assertTrue(any("DEPLOY_OPERATION" in e for e in errs_pf_unknown), errs_pf_unknown)

    def test_unauthorized_actor_triggering_actor_event_repo_id_and_rerun_rejected(self):
        cases = [
            ({"GITHUB_ACTOR": "someone-else"}, "actor"),
            ({"GITHUB_ACTOR_ID": "999999"}, "actor ID"),
            ({"GITHUB_ACTOR_ID": ""}, "actor ID"),
            ({"GITHUB_TRIGGERING_ACTOR": "someone-else"}, "triggering_actor"),
            ({"GITHUB_EVENT_NAME": "push"}, "event"),
            ({"GITHUB_REPOSITORY_ID": "999999"}, "repository ID"),
            ({"GITHUB_RUN_ATTEMPT": "2"}, "Reruns"),
            ({"GITHUB_RUN_ATTEMPT": ""}, "Reruns"),
            ({"GITHUB_RUN_ID": "0"}, "GITHUB_RUN_ID"),
            ({"GITHUB_RUN_ID": "0123"}, "GITHUB_RUN_ID"),
            ({"GITHUB_RUN_ID": ""}, "GITHUB_RUN_ID"),
        ]
        for overrides, expected_substr in cases:
            errs = vpd.verify_production_deploy(
                _base_env(**overrides),
                mode="deploy",
                fetch_fn=_make_fetcher(),
            )
            self.assertTrue(
                any(expected_substr in e for e in errs),
                f"Expected '{expected_substr}' error for {overrides}, got {errs}",
            )

        # Local HEAD mismatch rejected
        errs_head = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            check_local_head=True,
            fetch_fn=_make_fetcher(),
            local_head_fn=lambda _r: STALE_SHA,
        )
        self.assertTrue(any("HEAD" in e for e in errs_head), errs_head)

    def test_api_repo_owner_and_dispatch_run_identity_and_rerun_rejected(self):
        bad_owners = [
            None,
            {"id": 999999, "login": vpd.EXPECTED_OWNER_LOGIN, "type": "User"},
            {"id": vpd.EXPECTED_OWNER_ID, "login": "renamed-login", "type": "User"},
            {"id": vpd.EXPECTED_OWNER_ID, "login": vpd.EXPECTED_OWNER_LOGIN, "type": "Organization"},
        ]
        for bad_owner in bad_owners:
            repo_meta = {
                "id": vpd.EXPECTED_REPO_ID,
                "full_name": vpd.EXPECTED_REPO_FULL_NAME,
                "default_branch": "main",
            }
            if bad_owner is not None:
                repo_meta["owner"] = bad_owner
            errs = vpd.verify_production_deploy(
                _base_env(),
                mode="deploy",
                fetch_fn=_make_fetcher(repo_override=repo_meta),
            )
            self.assertTrue(any("owner" in e.lower() for e in errs), errs)

        bad_dispatch_runs = [
            (_make_dispatch_run(actor_login="other"), "actor"),
            (_make_dispatch_run(actor_id=999999), "actor"),
            (_make_dispatch_run(trigger_login="other"), "triggering_actor"),
            (_make_dispatch_run(trigger_id=999999), "triggering_actor"),
            (_make_dispatch_run(run_attempt=2), "Reruns"),
            (_make_dispatch_run(run_attempt=True), "Reruns"),
            (_make_dispatch_run(event="push"), "event"),
            (_make_dispatch_run(branch="feature"), "branch"),
            (_make_dispatch_run(sha=STALE_SHA), "SHA"),
            (_make_dispatch_run(path=".github/workflows/other.yml"), "workflow path"),
            (_make_dispatch_run(repo_id=999999), "repository"),
            (_make_dispatch_run(run_id=DISPATCH_RUN_ID + 1), "ID mismatch"),
        ]
        for bad_run, expected_substr in bad_dispatch_runs:
            errs = vpd.verify_production_deploy(
                _base_env(),
                mode="deploy",
                fetch_fn=_make_fetcher(dispatch_run_override=bad_run),
            )
            self.assertTrue(
                any(expected_substr.lower() in e.lower() for e in errs),
                f"Expected '{expected_substr}' for dispatch run {bad_run}, got {errs}",
            )

        # API error fetching dispatch run fails closed
        errs_api = vpd.verify_production_deploy(
            _base_env(),
            mode="deploy",
            fetch_fn=_make_fetcher(fail_url_part=f"/actions/runs/{DISPATCH_RUN_ID}"),
        )
        self.assertTrue(any("Dispatch run owner verification failed" in e for e in errs_api), errs_api)


if __name__ == "__main__":
    unittest.main()

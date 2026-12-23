#!/usr/bin/env python3
"""Unit tests for .github/scripts/ci_watch.py."""

import json
import os
import subprocess
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ci_watch as cw

SHA1 = "1" * 40
SHA2 = "2" * 40
WRONG_SHA = "9" * 40


def _cp(rc=0, stdout="", stderr=""):
    return subprocess.CompletedProcess(args=[], returncode=rc, stdout=stdout, stderr=stderr)


def _jobs(overrides=None):
    base = {
        "Telegram Port Integrity": ("completed", "success"),
        "backend": ("completed", "success"),
        "Build New Android App (android/)": ("completed", "success"),
    }
    if overrides:
        base.update(overrides)
    return [
        {"name": name, "status": st, "conclusion": conc, "url": f"https://github.com/job/{i}"}
        for i, (name, (st, conc)) in enumerate(base.items(), 1)
    ]


class CiWatchTest(unittest.TestCase):
    def _clock(self, step=5):
        state = {"t": 0}

        def tick():
            val = state["t"]
            state["t"] += step
            return val

        return tick

    def test_all_required_runs_successful(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([{
                    "databaseId": 1001,
                    "workflowName": "Build Eve APK",
                    "event": "pull_request",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "success",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/1001",
                }]))
            if cmd[:3] == ["gh", "run", "view"]:
                return _cp(0, json.dumps({
                    "databaseId": 1001,
                    "workflowName": "Build Eve APK",
                    "event": "pull_request",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "success",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/1001",
                    "jobs": _jobs(),
                }))
            return _cp(1, "", f"unexpected cmd: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(),
            quiet=True,
        )
        self.assertEqual(code, 0)
        self.assertEqual(report["status"], "CI_VERIFIED")
        self.assertEqual(report["sha"], SHA1)
        self.assertEqual(report["runs"][0]["runId"], 1001)

    def test_one_workflow_failing_preserves_metadata_and_logs(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([{
                    "databaseId": 2002,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "failure",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/2002",
                }]))
            if "--log-failed" in cmd:
                return _cp(0, "Error: unit test failed in FooTest.java:42\n")
            if cmd[:3] == ["gh", "run", "view"]:
                return _cp(0, json.dumps({
                    "databaseId": 2002,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "failure",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/2002",
                    "jobs": _jobs({"Build New Android App (android/)": ("completed", "failure")}),
                }))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertEqual(report["runs"][0]["runId"], 2002)
        self.assertIn("FooTest.java:42", report["runs"][0]["failedLogExcerpt"])
        self.assertEqual(report["runs"][0]["failedLogHint"], "gh run view 2002 --log-failed")

    def test_one_workflow_pending_times_out(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([{
                    "databaseId": 3003,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "in_progress",
                    "conclusion": "",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/3003",
                }]))
            if cmd[:3] == ["gh", "run", "watch"]:
                raise subprocess.TimeoutExpired(cmd, 10)
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            watch_timeout=10,
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(step=1),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertEqual(report["status"], "CI_PENDING")
        self.assertTrue(any("timed out" in e for e in report["errors"]))

    def test_one_workflow_cancelled_is_not_success(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([{
                    "databaseId": 4004,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "cancelled",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/4004",
                }]))
            if "--log-failed" in cmd:
                return _cp(0, "")
            if cmd[:3] == ["gh", "run", "view"]:
                return _cp(0, json.dumps({
                    "databaseId": 4004,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "cancelled",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/4004",
                    "jobs": _jobs({"Build New Android App (android/)": ("completed", "cancelled")}),
                }))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(any("cancelled" in e for e in report["errors"]))

    def test_missing_expected_workflow_times_out(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, "[]")
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            appear_timeout=10,
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(step=6),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(any("Build Eve APK" in e for e in report["errors"]))

    def test_missing_gh_cli_fails(self):
        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: None,
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(any("missing" in e for e in report["errors"]))

    def test_auth_failure_fails(self):
        def runner(cmd, **_kw):
            return _cp(1, "", "You are not logged into any GitHub hosts.")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(any("authentication failed" in e for e in report["errors"]))

    def test_watch_timeout_expires_before_watch(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([{
                    "databaseId": 5005,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "queued",
                    "conclusion": "",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/5005",
                }]))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            watch_timeout=0,
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(step=1),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertEqual(report["status"], "CI_PENDING")

    def test_new_commit_during_wait_restarts_for_new_sha(self):
        heads = [SHA1, SHA1, SHA2, SHA2, SHA2, SHA2]
        idx = {"i": 0}

        def head_fn():
            val = heads[min(idx["i"], len(heads) - 1)]
            idx["i"] += 1
            return val

        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                commit = cmd[cmd.index("--commit") + 1]
                if commit == SHA1:
                    return _cp(0, "[]")
                return _cp(0, json.dumps([{
                    "databaseId": 6006,
                    "workflowName": "Build Eve APK",
                    "event": "pull_request",
                    "headSha": SHA2,
                    "status": "completed",
                    "conclusion": "success",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/6006",
                }]))
            if cmd[:3] == ["gh", "run", "view"]:
                return _cp(0, json.dumps({
                    "databaseId": 6006,
                    "workflowName": "Build Eve APK",
                    "event": "pull_request",
                    "headSha": SHA2,
                    "status": "completed",
                    "conclusion": "success",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/6006",
                    "jobs": _jobs(),
                }))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            repo="vishu762701/eve-app",
            track_head=True,
            head_sha_fn=head_fn,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(step=1),
            quiet=True,
        )
        self.assertEqual(code, 0)
        self.assertEqual(report["status"], "CI_VERIFIED")
        self.assertEqual(report["sha"], SHA2)
        self.assertGreaterEqual(report["restarts"], 1)

    def test_wrong_sha_and_unrelated_workflow_ignored(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([
                    {
                        "databaseId": 7001,
                        "workflowName": "Build Eve APK",
                        "event": "push",
                        "headSha": WRONG_SHA,
                        "status": "completed",
                        "conclusion": "success",
                        "url": "https://github.com/vishu762701/eve-app/actions/runs/7001",
                    },
                    {
                        "databaseId": 7002,
                        "workflowName": "Unrelated Workflow",
                        "event": "push",
                        "headSha": SHA1,
                        "status": "completed",
                        "conclusion": "success",
                        "url": "https://github.com/vishu762701/eve-app/actions/runs/7002",
                    },
                ]))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            appear_timeout=5,
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(step=6),
            quiet=True,
        )
        self.assertNotEqual(code, 0)
        self.assertTrue(any("Build Eve APK" in e for e in report["errors"]))

    def test_optional_deployment_workflow_excluded(self):
        def runner(cmd, **_kw):
            if cmd[:3] == ["gh", "auth", "status"]:
                return _cp(0, "ok")
            if cmd[:3] == ["gh", "run", "list"]:
                return _cp(0, json.dumps([
                    {
                        "databaseId": 8001,
                        "workflowName": "Build Eve APK",
                        "event": "push",
                        "headSha": SHA1,
                        "status": "completed",
                        "conclusion": "success",
                        "url": "https://github.com/vishu762701/eve-app/actions/runs/8001",
                    },
                    {
                        "databaseId": 8002,
                        "workflowName": "Deploy Eve Worker & Apply D1 Migrations",
                        "event": "workflow_dispatch",
                        "headSha": SHA1,
                        "status": "completed",
                        "conclusion": "failure",
                        "url": "https://github.com/vishu762701/eve-app/actions/runs/8002",
                    },
                ]))
            if cmd[:3] == ["gh", "run", "view"]:
                return _cp(0, json.dumps({
                    "databaseId": 8001,
                    "workflowName": "Build Eve APK",
                    "event": "push",
                    "headSha": SHA1,
                    "status": "completed",
                    "conclusion": "success",
                    "url": "https://github.com/vishu762701/eve-app/actions/runs/8001",
                    "jobs": _jobs(),
                }))
            return _cp(1, "", f"unexpected: {cmd}")

        code, report = cw.watch_ci(
            sha=SHA1,
            repo="vishu762701/eve-app",
            track_head=False,
            which_fn=lambda _: "/usr/bin/gh",
            runner=runner,
            sleep_fn=lambda _: None,
            clock_fn=self._clock(),
            quiet=True,
        )
        self.assertEqual(code, 0)
        self.assertEqual(report["status"], "CI_VERIFIED")
        self.assertEqual(len(report["runs"]), 1)
        self.assertEqual(report["runs"][0]["workflowName"], "Build Eve APK")

    def test_skipped_neutral_timed_out_unknown_jobs_fail(self):
        for bad_conc in ("skipped", "neutral", "timed_out", "stale", "unknown"):
            detail = {
                "databaseId": 9001,
                "workflowName": "Build Eve APK",
                "event": "push",
                "headSha": SHA1,
                "status": "completed",
                "conclusion": "success",
                "url": "https://github.com/vishu762701/eve-app/actions/runs/9001",
                "jobs": _jobs({"backend": ("completed", bad_conc)}),
            }
            ok, errs, _ = cw.evaluate_run_and_jobs(detail, cw.DEFAULT_REQUIRED_JOBS)
            self.assertFalse(ok, msg=f"expected failure for conclusion={bad_conc}")
            self.assertTrue(any("backend" in e for e in errs))


if __name__ == "__main__":
    unittest.main(verbosity=2)

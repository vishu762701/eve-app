#!/usr/bin/env python3
"""Unit tests for .agents/hooks/stop_ci_guard.py."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stop_ci_guard as guard

SHA_A = "a" * 40


def _cp(returncode=0, stdout="", stderr=""):
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)


class StopCiGuardTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="eve_stop_hook_")
        os.makedirs(os.path.join(self.tmp, ".git"), exist_ok=True)
        self.transcript = os.path.join(self.tmp, "transcript.jsonl")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _write_transcript(self, records):
        with open(self.transcript, "w", encoding="utf-8") as f:
            for rec in records:
                f.write(json.dumps(rec) + "\n")

    def _base_payload(self, **overrides):
        data = {
            "executionNum": 0,
            "terminationReason": "NO_TOOL_CALL",
            "fullyIdle": True,
            "continuationActive": False,
            "cwd": self.tmp,
            "workspacePaths": [self.tmp],
            "transcriptPath": self.transcript,
            "hookEventName": "Stop",
        }
        data.update(overrides)
        return data

    def test_no_push_allows_stop(self):
        self._write_transcript([
            {"toolCall": {"name": "read_file", "args": {"Path": "AGENTS.md"}}}
        ])
        res = guard.evaluate_stop_hook(self._base_payload(), env={})
        self.assertEqual(res, {"decision": "allow"})

    def test_dry_run_push_does_not_trigger(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push --dry-run origin main"}}}
        ])
        res = guard.evaluate_stop_hook(self._base_payload(), env={})
        self.assertEqual(res, {"decision": "allow"})

    def test_push_with_pending_ci_returns_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push -u origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, json.dumps([{
                "databaseId": 101,
                "workflowName": "Build Eve APK",
                "event": "pull_request",
                "headSha": SHA_A,
                "status": "in_progress",
                "conclusion": "",
                "url": "https://github.com/example/runs/101",
            }]))

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")
        self.assertIn("ci_watch.py", res["reason"])
        self.assertIn(SHA_A, res["reason"])

    def test_push_with_green_ci_allows_stop(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, json.dumps([{
                "databaseId": 102,
                "workflowName": "Build Eve APK",
                "event": "pull_request",
                "headSha": SHA_A,
                "status": "completed",
                "conclusion": "success",
                "url": "https://github.com/example/runs/102",
            }]))

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res, {"decision": "allow"})

    def test_push_with_missing_run_never_treated_as_success(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, "[]")

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")
        self.assertIn("no required", res["reason"])

    def test_push_with_missing_gh_returns_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            return _cp(0, SHA_A + "\n")

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: None, runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")
        self.assertIn("gh", res["reason"])

    def test_push_with_gh_auth_error_returns_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(4, "", "not logged in")

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")
        self.assertIn("failed", res["reason"])

    def test_push_with_timeout_returns_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            raise subprocess.TimeoutExpired(cmd, 6)

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")
        self.assertIn("timed out", res["reason"])

    def test_continuation_active_prevents_infinite_loop(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])
        self.assertEqual(
            guard.evaluate_stop_hook(self._base_payload(continuationActive=True), env={}),
            {"decision": "allow"},
        )
        self.assertEqual(
            guard.evaluate_stop_hook(self._base_payload(continuation_active=True), env={}),
            {"decision": "allow"},
        )
        self.assertEqual(
            guard.evaluate_stop_hook(self._base_payload(executionNum=1), env={}),
            {"decision": "allow"},
        )

    def test_non_normal_termination_and_busy_allow_stop(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])
        for reason in ("USER_CANCELED", "ERROR", "MAX_INVOCATIONS"):
            self.assertEqual(
                guard.evaluate_stop_hook(self._base_payload(terminationReason=reason), env={}),
                {"decision": "allow"},
            )
        self.assertEqual(
            guard.evaluate_stop_hook(self._base_payload(fullyIdle=False), env={}),
            {"decision": "allow"},
        )

    def test_malformed_stdin_handled_safely(self):
        script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "stop_ci_guard.py")
        proc = subprocess.run(
            [sys.executable, script],
            input="{not-valid-json",
            text=True,
            capture_output=True,
            check=True,
        )
        self.assertEqual(json.loads(proc.stdout), {"decision": "allow"})

    def test_wrong_sha_run_ignored(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, json.dumps([{
                "databaseId": 999,
                "workflowName": "Build Eve APK",
                "event": "push",
                "headSha": "b" * 40,
                "status": "completed",
                "conclusion": "success",
                "url": "https://github.com/example/runs/999",
            }]))

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")

    def test_push_with_git_c_flag_detected(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git -c credential.helper='!gh auth git-credential' push -u origin gov/branch"}}}
        ])

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, "[]")

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
        )
        self.assertEqual(res["decision"], "continue")

    def test_failure_cancelled_skipped_runs_return_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])
        for conc in ("failure", "cancelled", "skipped"):
            def fake_runner(cmd, _c=conc, **_kwargs):
                if cmd[0] == "git":
                    return _cp(0, SHA_A + "\n")
                return _cp(0, json.dumps([{
                    "databaseId": 500,
                    "workflowName": "Build Eve APK",
                    "event": "pull_request",
                    "headSha": SHA_A,
                    "status": "completed",
                    "conclusion": _c,
                    "url": "https://github.com/example/runs/500",
                }]))

            res = guard.evaluate_stop_hook(
                self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=fake_runner
            )
            self.assertEqual(res["decision"], "continue", msg=f"expected continue for {conc}")
            self.assertIn(conc, res["reason"])

    def test_missing_workflow_name_and_malformed_run_id_return_continue(self):
        self._write_transcript([
            {"toolCall": {"name": "run_command", "args": {"CommandLine": "git push origin gov/branch"}}}
        ])

        def missing_name_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, json.dumps([{
                "databaseId": 501,
                "workflowName": "",
                "event": "push",
                "headSha": SHA_A,
                "status": "completed",
                "conclusion": "success",
            }]))

        res = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=missing_name_runner
        )
        self.assertEqual(res["decision"], "continue")

        def bad_id_runner(cmd, **_kwargs):
            if cmd[0] == "git":
                return _cp(0, SHA_A + "\n")
            return _cp(0, json.dumps([{
                "databaseId": "not-an-int",
                "workflowName": "Build Eve APK",
                "event": "push",
                "headSha": SHA_A,
                "status": "completed",
                "conclusion": "success",
            }]))

        res2 = guard.evaluate_stop_hook(
            self._base_payload(), env={}, which_fn=lambda _: "/usr/bin/gh", runner=bad_id_runner
        )
        self.assertEqual(res2["decision"], "continue")
        self.assertIn("databaseId", res2["reason"])


if __name__ == "__main__":
    unittest.main(verbosity=2)

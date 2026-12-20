#!/usr/bin/env python3
"""Unit tests for verify_agent_governance.py covering PASS and FAIL for every check."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_agent_governance as vag


def _make_minimal_repo(root):
    os.makedirs(os.path.join(root, ".github", "scripts"), exist_ok=True)
    os.makedirs(os.path.join(root, ".github", "workflows"), exist_ok=True)
    os.makedirs(os.path.join(root, "docs", "archive"), exist_ok=True)
    os.makedirs(os.path.join(root, "backend"), exist_ok=True)
    eve_dir = os.path.join(root, vag.EVE_UI_REL, "exams")
    os.makedirs(eve_dir, exist_ok=True)
    ms_dir = os.path.dirname(os.path.join(root, vag.MESSAGES_STORAGE_REL))
    os.makedirs(ms_dir, exist_ok=True)

    ms_path = os.path.join(root, vag.MESSAGES_STORAGE_REL)
    with open(ms_path, "w", encoding="utf-8") as f:
        f.write("// upstream MessagesStorage\nclass MessagesStorage {}\n")
    ms_sha = vag._sha256_file(ms_path)

    tags_line = " ".join(f"[CI:{k}]" for k in vag.CHECKS)
    with open(os.path.join(root, "AGENTS.md"), "w", encoding="utf-8") as f:
        f.write(
            "# AGENTS.md\n"
            f"Tags: {tags_line}\n"
            "Files: `.github/scripts/verify_agent_governance.py` `.github/ui_custom_allowlist.txt`\n"
        )
    with open(os.path.join(root, "GEMINI.md"), "w", encoding="utf-8") as f:
        f.write("# GEMINI.md\nRead AGENTS.md.\n")
    with open(os.path.join(root, "CLAUDE.md"), "w", encoding="utf-8") as f:
        f.write("# CLAUDE.md\nRead AGENTS.md.\n")
    with open(os.path.join(root, "BUILD_FAILURE_RULES.md"), "w", encoding="utf-8") as f:
        f.write("# BUILD_FAILURE_RULES.md\n")
    with open(os.path.join(root, "EVE_PROJECT_STATE.md"), "w", encoding="utf-8") as f:
        f.write("# EVE Project State\nVerified-at: 0000000\n")
    with open(os.path.join(root, "README.md"), "w", encoding="utf-8") as f:
        f.write("# Eve\n")
    for fname in ("LICENSE", "THIRD_PARTY_NOTICES.md", "PORT_MANIFEST.json", ".gitignore", ".gitmodules"):
        with open(os.path.join(root, fname), "w", encoding="utf-8") as f:
            f.write("{}\n" if fname.endswith(".json") else "ok\n")
    with open(os.path.join(root, ".github", "ui_custom_allowlist.txt"), "w", encoding="utf-8") as f:
        f.write("# allowlist\n")
    with open(os.path.join(root, ".github", "scripts", "verify_agent_governance.py"), "w", encoding="utf-8") as f:
        f.write("# placeholder\n")

    baseline = {
        "schema_version": 1,
        "ui_bans": {k: 0 for k in ("kotlin_files",) + tuple(vag.UI_BAN_PATTERNS.keys())},
        "todo_dead": 0,
        "storage": {"shared_preferences_count": 0},
        "upstream_protect": {"messages_storage_sha256": ms_sha},
        "secrets": {"allowlisted_counts": {}},
    }
    with open(os.path.join(root, vag.BASELINE_REL), "w", encoding="utf-8") as f:
        json.dump(baseline, f, indent=2)
    return baseline


def _init_git(root):
    subprocess.run(["git", "-C", root, "init", "-q"], check=True)
    subprocess.run(["git", "-C", root, "config", "user.email", "test@eve.local"], check=True)
    subprocess.run(["git", "-C", root, "config", "user.name", "Eve Test"], check=True)
    subprocess.run(["git", "-C", root, "add", "."], check=True)
    subprocess.run(
        [
            "git", "-C", root, "commit", "-q",
            "-m", "init",
            "-m", "Mission: INIT",
            "-m", "Req: R1",
            "-m", "Scope: all",
            "-m", "Deleted: none",
            "-m", "Gate-Change: INIT",
        ],
        check=True,
    )
    return subprocess.run(
        ["git", "-C", root, "rev-parse", "HEAD"], capture_output=True, text=True, check=True
    ).stdout.strip()


class VerifyAgentGovernanceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="eve_gov_test_")
        self.baseline = _make_minimal_repo(self.tmp)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_full_run_passes_on_clean_repo(self):
        self.assertEqual(vag.run_verification(self.tmp), 0)

    def test_root_allowlist_pass_and_fail(self):
        self.assertEqual(vag.check_root_allowlist(self.tmp), [])
        with open(os.path.join(self.tmp, "stray_notes.txt"), "w", encoding="utf-8") as f:
            f.write("junk")
        errs = vag.check_root_allowlist(self.tmp)
        self.assertTrue(any("stray_notes.txt" in e for e in errs))

        os.remove(os.path.join(self.tmp, "stray_notes.txt"))
        with open(os.path.join(self.tmp, "docs", "leak.apk"), "w", encoding="utf-8") as f:
            f.write("apk")
        errs = vag.check_root_allowlist(self.tmp)
        self.assertTrue(any("leak.apk" in e for e in errs))

    def test_doc_budget_pass_and_fail(self):
        self.assertEqual(vag.check_doc_budget(self.tmp), [])
        with open(os.path.join(self.tmp, "GEMINI.md"), "w", encoding="utf-8") as f:
            f.write("1\n2\n3\n4\n5\n6\n")
        errs = vag.check_doc_budget(self.tmp)
        self.assertTrue(any("GEMINI.md" in e for e in errs))

        with open(os.path.join(self.tmp, "GEMINI.md"), "w", encoding="utf-8") as f:
            f.write("ok\n")
        with open(os.path.join(self.tmp, "HANDOFF.md"), "w", encoding="utf-8") as f:
            f.write("stale\n")
        errs = vag.check_doc_budget(self.tmp)
        self.assertTrue(any("HANDOFF.md" in e for e in errs))

        os.remove(os.path.join(self.tmp, "HANDOFF.md"))
        with open(os.path.join(self.tmp, "EVE_PROJECT_STATE.md"), "w", encoding="utf-8") as f:
            f.write("x" * 201 + "\n")
        errs = vag.check_doc_budget(self.tmp)
        self.assertTrue(any("exceeds 200 chars" in e for e in errs))

    def test_rule_links_pass_and_fail(self):
        self.assertEqual(vag.check_rule_links(self.tmp), [])
        with open(os.path.join(self.tmp, "AGENTS.md"), "w", encoding="utf-8") as f:
            f.write("# AGENTS.md\n[CI:root_allowlist] [CI:fake_unknown]\n")
        errs = vag.check_rule_links(self.tmp)
        self.assertTrue(any("fake_unknown" in e for e in errs))
        self.assertTrue(any("not tagged" in e for e in errs))

    def test_ui_bans_pass_and_fail(self):
        self.assertEqual(vag.check_ui_bans(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "TestFragment.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write("class TestFragment { void x() { android.graphics.Color.parseColor(\"#fff\"); } }\n")
        errs = vag.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("color_parse_color" in e for e in errs))

        os.remove(java_file)
        kt_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "Bad.kt")
        with open(kt_file, "w", encoding="utf-8") as f:
            f.write("class Bad\n")
        errs = vag.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("kotlin_files" in e for e in errs))

    def test_todo_dead_pass_and_fail(self):
        self.assertEqual(vag.check_todo_dead(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "TodoFrag.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write("// TODO: clean me later\nclass TodoFrag {}\n")
        errs = vag.check_todo_dead(self.tmp, self.baseline)
        self.assertTrue(any("TODO/FIXME/HACK" in e for e in errs))

    def test_secrets_pass_and_fail(self):
        self.assertEqual(vag.check_secrets(self.tmp, self.baseline), [])
        fake_pat = "ghp_" + ("AbCdEf123456" * 3)
        leak_path = os.path.join(self.tmp, "backend", "leak.ts")
        with open(leak_path, "w", encoding="utf-8") as f:
            f.write(f"const tok = '{fake_pat}';\n")
        errs = vag.check_secrets(self.tmp, self.baseline)
        self.assertTrue(any("github_pat" in e for e in errs))

    def test_storage_pass_and_fail(self):
        self.assertEqual(vag.check_storage(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "Prefs.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write("class Prefs { SharedPreferences p; }\n")
        errs = vag.check_storage(self.tmp, self.baseline)
        self.assertTrue(any("SharedPreferences" in e for e in errs))

    def test_upstream_protect_pass_and_fail(self):
        base = _init_git(self.tmp)
        self.assertEqual(vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base), [])

        ms_path = os.path.join(self.tmp, vag.MESSAGES_STORAGE_REL)
        with open(ms_path, "a", encoding="utf-8") as f:
            f.write("// tampered\n")
        errs = vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base)
        self.assertTrue(any("MessagesStorage.java" in e for e in errs))

    def test_upstream_hook_requires_marker(self):
        tg_file = os.path.join(self.tmp, vag.TELEGRAM_JAVA_REL, "ui", "LaunchActivity.java")
        os.makedirs(os.path.dirname(tg_file), exist_ok=True)
        with open(tg_file, "w", encoding="utf-8") as f:
            f.write("class LaunchActivity { void onResume() {} }\n")
        base = _init_git(self.tmp)

        with open(tg_file, "w", encoding="utf-8") as f:
            f.write("class LaunchActivity { void onResume() { int bad = 1; } }\n")
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q",
                "-m", "unmarked hook",
                "-m", "Mission: T1",
                "-m", "Req: R1",
                "-m", "Scope: tg",
                "-m", "Deleted: none",
            ],
            check=True,
        )
        errs = vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base)
        self.assertTrue(any("EVE-CUT" in e or "EVE-SHIM" in e for e in errs))

        with open(tg_file, "w", encoding="utf-8") as f:
            f.write("class LaunchActivity { void onResume() { /* EVE-SHIM */ int ok = 1; } }\n")
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q", "--amend",
                "-m", "marked hook",
                "-m", "Mission: T1",
                "-m", "Req: R1",
                "-m", "Scope: tg",
                "-m", "Deleted: none",
            ],
            check=True,
        )
        self.assertEqual(vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base), [])

    def test_trailers_pass_and_fail(self):
        base = _init_git(self.tmp)
        with open(os.path.join(self.tmp, "README.md"), "a", encoding="utf-8") as f:
            f.write("update\n")
        subprocess.run(["git", "-C", self.tmp, "add", "README.md"], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "bad commit"], check=True)
        errs = vag.check_trailers(self.tmp, base_ref=base)
        self.assertTrue(any("Mission:" in e for e in errs))

        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q", "--amend",
                "-m", "good commit",
                "-m", "Mission: T2",
                "-m", "Req: R1",
                "-m", "Scope: README.md",
                "-m", "Deleted: none",
            ],
            check=True,
        )
        self.assertEqual(vag.check_trailers(self.tmp, base_ref=base), [])

    def test_trailers_require_gate_change_for_protected_files(self):
        base = _init_git(self.tmp)
        with open(os.path.join(self.tmp, "AGENTS.md"), "a", encoding="utf-8") as f:
            f.write("\n")
        subprocess.run(["git", "-C", self.tmp, "add", "AGENTS.md"], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q",
                "-m", "missing gate change",
                "-m", "Mission: T3",
                "-m", "Req: R1",
                "-m", "Scope: AGENTS.md",
                "-m", "Deleted: none",
            ],
            check=True,
        )
        errs = vag.check_trailers(self.tmp, base_ref=base)
        self.assertTrue(any("Gate-Change:" in e for e in errs))

        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q", "--amend",
                "-m", "with gate change",
                "-m", "Mission: T3",
                "-m", "Req: R1",
                "-m", "Scope: AGENTS.md",
                "-m", "Deleted: none",
                "-m", "Gate-Change: T3",
            ],
            check=True,
        )
        self.assertEqual(vag.check_trailers(self.tmp, base_ref=base), [])

    def test_doc_paths_pass_and_fail(self):
        self.assertEqual(vag.check_doc_paths(self.tmp), [])
        with open(os.path.join(self.tmp, "AGENTS.md"), "a", encoding="utf-8") as f:
            f.write("Broken: `docs/does_not_exist.md`\n")
        errs = vag.check_doc_paths(self.tmp)
        self.assertTrue(any("docs/does_not_exist.md" in e for e in errs))

    def test_gate_integrity_requires_gate_change_for_workflows(self):
        wf = os.path.join(self.tmp, ".github", "workflows", "build.yml")
        with open(wf, "w", encoding="utf-8") as f:
            f.write("jobs:\n  telegram-port-integrity:\n    steps:\n      - run: echo ok\n")
        base = _init_git(self.tmp)
        with open(wf, "a", encoding="utf-8") as f:
            f.write("      - run: echo ok2\n")
        subprocess.run(["git", "-C", self.tmp, "add", wf], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q",
                "-m", "wf change without trailer",
                "-m", "Mission: T4",
                "-m", "Req: R1",
                "-m", "Scope: build.yml",
                "-m", "Deleted: none",
            ],
            check=True,
        )
        errs = vag.check_gate_integrity(self.tmp, self.baseline, base_ref=base)
        self.assertTrue(any("Gate-Change:" in e for e in errs))

        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q", "--amend",
                "-m", "wf change with trailer",
                "-m", "Mission: T4",
                "-m", "Req: R1",
                "-m", "Scope: build.yml",
                "-m", "Deleted: none",
                "-m", "Gate-Change: T4",
            ],
            check=True,
        )
        self.assertEqual(vag.check_gate_integrity(self.tmp, self.baseline, base_ref=base), [])

    def test_gate_integrity_blocks_baseline_ratchet_and_weakening(self):
        wf = os.path.join(self.tmp, ".github", "workflows", "build.yml")
        with open(wf, "w", encoding="utf-8") as f:
            f.write("jobs:\n  telegram-port-integrity:\n    steps:\n      - run: echo ok\n")
        base = _init_git(self.tmp)

        bad_bl = json.loads(json.dumps(self.baseline))
        bad_bl["ui_bans"]["widget_toast"] = 1
        with open(os.path.join(self.tmp, vag.BASELINE_REL), "w", encoding="utf-8") as f:
            json.dump(bad_bl, f, indent=2)
        with open(wf, "a", encoding="utf-8") as f:
            f.write("      - run: echo bad || true\n")
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q",
                "-m", "ratchet bump and weaken",
                "-m", "Mission: T5",
                "-m", "Req: R1",
                "-m", "Scope: gate",
                "-m", "Deleted: none",
                "-m", "Gate-Change: T5",
            ],
            check=True,
        )
        errs = vag.check_gate_integrity(self.tmp, bad_bl, base_ref=base)
        self.assertTrue(any("Baseline ratchet regression" in e for e in errs))
        self.assertTrue(any("Weakened" in e for e in errs))

    def test_gate_integrity_blocks_dropped_base_check(self):
        script_path = os.path.join(self.tmp, ".github", "scripts", "verify_agent_governance.py")
        with open(script_path, "w", encoding="utf-8") as f:
            f.write("CHECKS = {'root_allowlist': None, 'gate_integrity': None}\n")
        base = _init_git(self.tmp)
        errs = vag.check_gate_integrity(self.tmp, self.baseline, base_ref=base)
        self.assertEqual(errs, [])

        # Simulate deleting a check from HEAD's script by testing against base script containing extra key
        with open(script_path, "w", encoding="utf-8") as f:
            f.write("CHECKS = {'root_allowlist': None, 'extra_base_check': None}\n")
        subprocess.run(["git", "-C", self.tmp, "add", script_path], check=True)
        subprocess.run(
            [
                "git", "-C", self.tmp, "commit", "-q",
                "-m", "add extra check",
                "-m", "Mission: T6",
                "-m", "Req: R1",
                "-m", "Scope: script",
                "-m", "Deleted: none",
                "-m", "Gate-Change: T6",
            ],
            check=True,
        )
        new_base = subprocess.run(
            ["git", "-C", self.tmp, "rev-parse", "HEAD"], capture_output=True, text=True, check=True
        ).stdout.strip()
        # Since vag.CHECKS does not have 'extra_base_check', checking against new_base must report it dropped
        errs2 = vag.check_gate_integrity(self.tmp, self.baseline, base_ref=new_base)
        self.assertTrue(any("extra_base_check" in e for e in errs2))


if __name__ == "__main__":
    unittest.main(verbosity=2)

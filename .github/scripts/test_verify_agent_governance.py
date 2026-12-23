#!/usr/bin/env python3
"""Unit and tamper tests for verify_agent_governance.py covering PASS and FAIL for every check."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_agent_governance as vag


def _write(path, content):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)


def _valid_build_yml():
    return (
        "name: Build Eve APK\n"
        "permissions:\n"
        "  contents: read\n"
        "jobs:\n"
        "  telegram-port-integrity:\n"
        "    steps:\n"
        "      - run: python3 -m unittest discover -s eve-repo/.github/scripts -p \"test_*.py\"\n"
        "      - run: python3 eve-repo/.github/scripts/verify_telegram_port.py\n"
        "      - run: python3 eve-repo/.github/scripts/test_verify_agent_governance.py\n"
        "      - run: python3 eve-repo/.github/scripts/verify_agent_governance.py\n"
        "  backend:\n"
        "    steps:\n"
        "      - run: npm ci\n"
        "      - run: npm run build\n"
        "      - run: npm test\n"
        "  build:\n"
        "    needs: [telegram-port-integrity]\n"
        "    steps:\n"
        "      - run: ./gradlew :TMessagesProj:testDebugUnitTest\n"
        "      - run: ./gradlew :TMessagesProj_App:assembleAfatDebug\n"
    )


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
    _write(ms_path, "// upstream MessagesStorage\nclass MessagesStorage {}\n")
    ms_sha = vag._sha256_file(ms_path)

    tags_line = " ".join(f"[CI:{k}]" for k in vag.CHECKS)
    _write(
        os.path.join(root, "AGENTS.md"),
        "# AGENTS.md\n"
        f"Tags: {tags_line}\n"
        "Files: `.github/scripts/verify_agent_governance.py` `.github/ui_custom_allowlist.txt`\n",
    )
    _write(os.path.join(root, "GEMINI.md"), "# GEMINI.md\nRead AGENTS.md.\n")
    _write(os.path.join(root, "CLAUDE.md"), "# CLAUDE.md\nRead AGENTS.md.\n")
    _write(os.path.join(root, "BUILD_FAILURE_RULES.md"), "# BUILD_FAILURE_RULES.md\n")
    _write(os.path.join(root, "EVE_PROJECT_STATE.md"), "# EVE Project State\nVerified-at: 0000000\n")
    _write(os.path.join(root, "README.md"), "# Eve\n")
    for fname in ("LICENSE", "THIRD_PARTY_NOTICES.md", "PORT_MANIFEST.json", ".gitignore", ".gitmodules"):
        _write(os.path.join(root, fname), "{}\n" if fname.endswith(".json") else "ok\n")
    _write(os.path.join(root, ".github", "ui_custom_allowlist.txt"), "# allowlist\n")
    _write(os.path.join(root, vag.BUILD_WORKFLOW_REL), _valid_build_yml())

    for rel in vag.REQUIRED_ENFORCEMENT_FILES:
        target = os.path.join(root, rel)
        if not os.path.exists(target):
            _write(target, "# enforcement file\n")
    _write(
        os.path.join(root, ".agents", "hooks.json"),
        json.dumps({
            "eve-ci-stop-guard": {
                "Stop": [{"type": "command", "command": "python3 ./hooks/stop_ci_guard.py", "timeout": 15}]
            }
        }),
    )

    baseline = {
        "schema_version": 1,
        "ui_bans": {k: 0 for k in ("kotlin_files",) + tuple(vag.UI_BAN_PATTERNS.keys())},
        "todo_dead": 0,
        "storage": {"shared_preferences_count": 0, "shared_preferences_json_cache_count": 0},
        "upstream_protect": {"messages_storage_sha256": ms_sha},
        "secrets": {"allowlisted_counts": {}},
    }
    _write(os.path.join(root, vag.BASELINE_REL), json.dumps(baseline, indent=2))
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
        _write(os.path.join(self.tmp, "stray_notes.txt"), "junk")
        self.assertTrue(any("stray_notes.txt" in e for e in vag.check_root_allowlist(self.tmp)))

        os.remove(os.path.join(self.tmp, "stray_notes.txt"))
        _write(os.path.join(self.tmp, "docs", "leak.apk"), "apk")
        self.assertTrue(any("leak.apk" in e for e in vag.check_root_allowlist(self.tmp)))

    def test_doc_budget_pass_and_fail(self):
        self.assertEqual(vag.check_doc_budget(self.tmp), [])
        _write(os.path.join(self.tmp, "GEMINI.md"), "1\n2\n3\n4\n5\n6\n")
        self.assertTrue(any("GEMINI.md" in e for e in vag.check_doc_budget(self.tmp)))

        _write(os.path.join(self.tmp, "GEMINI.md"), "ok\n")
        _write(os.path.join(self.tmp, "HANDOFF.md"), "stale\n")
        self.assertTrue(any("HANDOFF.md" in e for e in vag.check_doc_budget(self.tmp)))

        os.remove(os.path.join(self.tmp, "HANDOFF.md"))
        _write(os.path.join(self.tmp, "EVE_PROJECT_STATE.md"), "x" * 201 + "\n")
        self.assertTrue(any("exceeds 200 chars" in e for e in vag.check_doc_budget(self.tmp)))

    def test_rule_links_pass_and_fail(self):
        self.assertEqual(vag.check_rule_links(self.tmp), [])
        _write(os.path.join(self.tmp, "AGENTS.md"), "# AGENTS.md\n[CI:root_allowlist] [CI:fake_unknown]\n")
        errs = vag.check_rule_links(self.tmp)
        self.assertTrue(any("fake_unknown" in e for e in errs))
        self.assertTrue(any("not tagged" in e for e in errs))

    def test_ui_bans_pass_and_fail(self):
        self.assertEqual(vag.check_ui_bans(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "TestFragment.java")
        _write(java_file, 'class TestFragment { void x() { android.graphics.Color.parseColor("#fff"); } }\n')
        self.assertTrue(any("color_parse_color" in e for e in vag.check_ui_bans(self.tmp, self.baseline)))

        os.remove(java_file)
        _write(os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "Bad.kt"), "class Bad\n")
        self.assertTrue(any("kotlin_files" in e for e in vag.check_ui_bans(self.tmp, self.baseline)))

    def test_todo_dead_pass_and_fail(self):
        self.assertEqual(vag.check_todo_dead(self.tmp, self.baseline), [])
        _write(
            os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "TodoFrag.java"),
            "// TODO: clean me later\nclass TodoFrag {}\n",
        )
        self.assertTrue(any("TODO/FIXME/HACK" in e for e in vag.check_todo_dead(self.tmp, self.baseline)))

    def test_secrets_pass_and_fail(self):
        self.assertEqual(vag.check_secrets(self.tmp, self.baseline), [])
        fake_pat = "ghp_" + ("AbCdEf123456" * 3)
        _write(os.path.join(self.tmp, "backend", "leak.ts"), f"const tok = '{fake_pat}';\n")
        self.assertTrue(any("github_pat" in e for e in vag.check_secrets(self.tmp, self.baseline)))

    def test_storage_distinguishes_settings_from_json_cache(self):
        # Legitimate scalar boolean/string setting in SharedPreferences must PASS.
        settings_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "Settings.java")
        _write(
            settings_file,
            "class Settings {\n"
            "  boolean isEnabled(Context ctx) {\n"
            "    SharedPreferences p = ctx.getSharedPreferences(\"prefs\", 0);\n"
            "    return p.getBoolean(\"enabled\", true);\n"
            "  }\n"
            "}\n",
        )
        self.assertEqual(vag.check_storage(self.tmp, self.baseline), [])

        # Ad-hoc JSON blob stored in SharedPreferences must FAIL.
        json_file = os.path.join(self.tmp, vag.EVE_UI_REL, "exams", "JsonCache.java")
        _write(
            json_file,
            "class JsonCache {\n"
            "  void save(SharedPreferences p, org.json.JSONObject obj) {\n"
            "    p.edit().putString(\"cache\", obj.toString()).apply();\n"
            "  }\n"
            "}\n",
        )
        errs = vag.check_storage(self.tmp, self.baseline)
        self.assertTrue(any("JSON cache regression" in e for e in errs))

    def test_ci_enforcement_detects_missing_files_hook_and_workflow_tamper(self):
        self.assertEqual(vag.check_ci_enforcement(self.tmp), [])

        # Remove ci_watch.py
        os.remove(os.path.join(self.tmp, ".github", "scripts", "ci_watch.py"))
        self.assertTrue(any("ci_watch.py" in e for e in vag.check_ci_enforcement(self.tmp)))
        _write(os.path.join(self.tmp, ".github", "scripts", "ci_watch.py"), "# restored\n")

        # Remove governance test
        os.remove(os.path.join(self.tmp, ".github", "scripts", "test_verify_agent_governance.py"))
        self.assertTrue(any("test_verify_agent_governance.py" in e for e in vag.check_ci_enforcement(self.tmp)))
        _write(os.path.join(self.tmp, ".github", "scripts", "test_verify_agent_governance.py"), "# restored\n")

        # Remove adapter
        os.remove(os.path.join(self.tmp, "CLAUDE.md"))
        self.assertTrue(any("CLAUDE.md" in e for e in vag.check_ci_enforcement(self.tmp)))
        _write(os.path.join(self.tmp, "CLAUDE.md"), "# CLAUDE.md\n")

        # Disable Stop hook
        _write(os.path.join(self.tmp, ".agents", "hooks.json"), json.dumps({"eve-ci-stop-guard": {"enabled": False}}))
        self.assertTrue(any("Stop hook" in e for e in vag.check_ci_enforcement(self.tmp)))
        _write(
            os.path.join(self.tmp, ".agents", "hooks.json"),
            json.dumps({
                "eve-ci-stop-guard": {
                    "Stop": [{"type": "command", "command": "python3 ./hooks/stop_ci_guard.py"}]
                }
            }),
        )

        # Remove required CI job
        _write(os.path.join(self.tmp, vag.BUILD_WORKFLOW_REL), "jobs:\n  backend:\n    steps: []\n")
        errs = vag.check_ci_enforcement(self.tmp)
        self.assertTrue(any("telegram-port-integrity" in e for e in errs))
        self.assertTrue(any("build" in e for e in errs))

        # Remove verifier call and add npm install --no-package-lock
        wf = _valid_build_yml().replace("verify_agent_governance.py", "echo skip").replace("npm ci", "npm install --no-package-lock")
        _write(os.path.join(self.tmp, vag.BUILD_WORKFLOW_REL), wf)
        errs = vag.check_ci_enforcement(self.tmp)
        self.assertTrue(any("verify_agent_governance.py" in e for e in errs))
        self.assertTrue(any("npm install --no-package-lock" in e for e in errs))

    def test_upstream_protect_pass_and_fail(self):
        base = _init_git(self.tmp)
        self.assertEqual(vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base), [])
        with open(os.path.join(self.tmp, vag.MESSAGES_STORAGE_REL), "a", encoding="utf-8") as f:
            f.write("// tampered\n")
        self.assertTrue(any("MessagesStorage.java" in e for e in vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base)))

    def test_upstream_hook_requires_marker(self):
        tg_file = os.path.join(self.tmp, vag.TELEGRAM_JAVA_REL, "ui", "LaunchActivity.java")
        _write(tg_file, "class LaunchActivity { void onResume() {} }\n")
        base = _init_git(self.tmp)

        _write(tg_file, "class LaunchActivity { void onResume() { int bad = 1; } }\n")
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "unmarked hook"], check=True)
        errs = vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base)
        self.assertTrue(any("EVE-CUT" in e or "EVE-SHIM" in e for e in errs))

        _write(tg_file, "class LaunchActivity { void onResume() { /* EVE-SHIM */ int ok = 1; } }\n")
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "--amend", "-m", "marked hook"], check=True)
        self.assertEqual(vag.check_upstream_protect(self.tmp, self.baseline, base_ref=base), [])

    def test_trailers_require_gate_change_for_protected_files_only(self):
        base = _init_git(self.tmp)
        # Ordinary commit without Mission:/Req: passes.
        with open(os.path.join(self.tmp, "README.md"), "a", encoding="utf-8") as f:
            f.write("ordinary update\n")
        subprocess.run(["git", "-C", self.tmp, "add", "README.md"], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "docs: update README"], check=True)
        self.assertEqual(vag.check_trailers(self.tmp, base_ref=base), [])

        # Protected .agents/ commit without Gate-Change fails.
        _write(os.path.join(self.tmp, ".agents", "hooks.json"), "{}\n")
        subprocess.run(["git", "-C", self.tmp, "add", ".agents/hooks.json"], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "tamper hook"], check=True)
        self.assertTrue(any("Gate-Change:" in e for e in vag.check_trailers(self.tmp, base_ref=base)))

        subprocess.run(
            ["git", "-C", self.tmp, "commit", "-q", "--amend", "-m", "update hook", "-m", "Gate-Change: GOV-02"],
            check=True,
        )
        self.assertEqual(vag.check_trailers(self.tmp, base_ref=base), [])

    def test_doc_paths_pass_and_fail(self):
        self.assertEqual(vag.check_doc_paths(self.tmp), [])
        with open(os.path.join(self.tmp, "AGENTS.md"), "a", encoding="utf-8") as f:
            f.write("Broken: `docs/does_not_exist.md`\n")
        self.assertTrue(any("docs/does_not_exist.md" in e for e in vag.check_doc_paths(self.tmp)))

    def test_gate_integrity_blocks_baseline_ratchet_weakening_and_suppressions(self):
        base = _init_git(self.tmp)
        bad_bl = json.loads(json.dumps(self.baseline))
        bad_bl["ui_bans"]["widget_toast"] = 1
        bad_bl["storage"]["shared_preferences_json_cache_count"] = 2
        _write(os.path.join(self.tmp, vag.BASELINE_REL), json.dumps(bad_bl, indent=2))
        with open(os.path.join(self.tmp, vag.BUILD_WORKFLOW_REL), "a", encoding="utf-8") as f:
            f.write("      - run: echo bad || true\n")
        _write(
            os.path.join(self.tmp, ".github", "scripts", "test_dummy.py"),
            "import unittest\n@unittest." + "skip('bypass')\ndef test_x(): pass\n",
        )
        _write(
            os.path.join(self.tmp, "backend", "src", "foo.ts"),
            "// @SuppressWarnings('all')\nexport const x = 1;\n",
        )
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(
            ["git", "-C", self.tmp, "commit", "-q", "-m", "tamper", "-m", "Gate-Change: T5"],
            check=True,
        )
        errs = vag.check_gate_integrity(self.tmp, bad_bl, base_ref=base)
        self.assertTrue(any("Baseline ratchet regression ui_bans.widget_toast" in e for e in errs))
        self.assertTrue(any("shared_preferences_json_cache_count" in e for e in errs))
        self.assertTrue(any("Weakened" in e for e in errs))
        self.assertTrue(any("Suppression marker" in e for e in errs))

    def test_gate_integrity_blocks_dropped_base_check_and_protected_path(self):
        script_path = os.path.join(self.tmp, ".github", "scripts", "verify_agent_governance.py")
        _write(
            script_path,
            "CHECKS = {'root_allowlist': None, 'extra_base_check': None}\n"
            "GOVERNANCE_PROTECTED_PATHS = ('.agents/', 'dropped_protected/')\n",
        )
        new_base = _init_git(self.tmp)
        errs = vag.check_gate_integrity(self.tmp, self.baseline, base_ref=new_base)
        self.assertTrue(any("extra_base_check" in e for e in errs))
        self.assertTrue(any("dropped_protected/" in e for e in errs))

    def test_gate_integrity_blocks_deleted_storage_ratchet_key(self):
        base = _init_git(self.tmp)
        tampered_bl = json.loads(json.dumps(self.baseline))
        del tampered_bl["storage"]["shared_preferences_json_cache_count"]
        _write(os.path.join(self.tmp, vag.BASELINE_REL), json.dumps(tampered_bl, indent=2))
        subprocess.run(["git", "-C", self.tmp, "add", vag.BASELINE_REL], check=True)
        subprocess.run(
            ["git", "-C", self.tmp, "commit", "-q", "-m", "drop key", "-m", "Gate-Change: T7"],
            check=True,
        )
        storage_errs = vag.check_storage(self.tmp, tampered_bl)
        self.assertTrue(any("Missing baseline storage.shared_preferences_json_cache_count" in e for e in storage_errs))
        gate_errs = vag.check_gate_integrity(self.tmp, tampered_bl, base_ref=base)
        self.assertTrue(any("shared_preferences_json_cache_count" in e and "deleted" in e for e in gate_errs))

    def test_gate_integrity_blocks_test_skip_in_workflow_or_script_tests(self):
        base = _init_git(self.tmp)
        _write(
            os.path.join(self.tmp, "backend", "test", "skip.test.mjs"),
            "test." + "skip('hidden', () => {});\n",
        )
        subprocess.run(["git", "-C", self.tmp, "add", "."], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "skip test"], check=True)
        errs = vag.check_gate_integrity(self.tmp, self.baseline, base_ref=base)
        self.assertTrue(any("Test skip" in e for e in errs))


if __name__ == "__main__":
    unittest.main(verbosity=2)

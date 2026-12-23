#!/usr/bin/env python3
"""Unit tests for verify_rules.py covering PASS and FAIL for ui_bans and secrets."""

import json
import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_rules as vr


def _make_minimal_repo(root):
    os.makedirs(os.path.join(root, ".github"), exist_ok=True)
    os.makedirs(os.path.join(root, "backend"), exist_ok=True)
    os.makedirs(os.path.join(root, vr.EVE_UI_REL, "exams"), exist_ok=True)

    baseline = {
        "ui_bans": {k: 0 for k in ("kotlin_files",) + tuple(vr.UI_BAN_PATTERNS.keys())},
        "secrets": {"allowlisted_counts": {}},
    }
    with open(os.path.join(root, vr.BASELINE_REL), "w", encoding="utf-8") as f:
        json.dump(baseline, f, indent=2)
    return baseline


class VerifyRulesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="eve_rules_test_")
        self.baseline = _make_minimal_repo(self.tmp)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_full_run_passes_on_clean_repo(self):
        self.assertEqual(vr.run_verification(self.tmp), 0)

    def test_ui_bans_pass_and_fail(self):
        self.assertEqual(vr.check_ui_bans(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "TestFragment.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write('class TestFragment { void x() { android.graphics.Color.parseColor("#fff"); } }\n')
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("color_parse_color" in e for e in errs))

        os.remove(java_file)
        kt_file = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "Bad.kt")
        with open(kt_file, "w", encoding="utf-8") as f:
            f.write("class Bad\n")
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("kotlin_files" in e for e in errs))

    def test_secrets_pass_and_fail(self):
        self.assertEqual(vr.check_secrets(self.tmp, self.baseline), [])
        fake_pat = "ghp_" + ("AbCdEf123456" * 3)
        leak_path = os.path.join(self.tmp, "backend", "leak.ts")
        with open(leak_path, "w", encoding="utf-8") as f:
            f.write(f"const tok = '{fake_pat}';\n")
        errs = vr.check_secrets(self.tmp, self.baseline)
        self.assertTrue(any("github_pat" in e for e in errs))


if __name__ == "__main__":
    unittest.main(verbosity=2)

#!/usr/bin/env python3
"""
Unit tests for verify_telegram_port.py.
Exercises every failure mode using temporary file fixtures without network access.
"""

import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import unittest

from verify_telegram_port import (
    PINNED_UPSTREAM_REVISION,
    EVE_UI_PACKAGES,
    validate_manifest_structure,
    verify_manifest_files,
    verify_blocks,
    verify_repo_coverage,
    verify_admin_ui_purity,
    measure_eve_ui_debt,
    run_verification,
)


def sha256_text(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class TestTelegramPortVerifier(unittest.TestCase):

    def setUp(self):
        self.test_dir = tempfile.mkdtemp()
        self.repo_root = os.path.join(self.test_dir, "repo")
        self.upstream_root = os.path.join(self.test_dir, "upstream")
        os.makedirs(self.repo_root)
        os.makedirs(self.upstream_root)

        # Initialize mock upstream git head
        git_dir = os.path.join(self.upstream_root, ".git")
        os.makedirs(git_dir)
        with open(os.path.join(git_dir, "HEAD"), "w") as f:
            f.write(PINNED_UPSTREAM_REVISION + "\n")

        # Standard file fixtures
        self.up_file_rel = "TMessagesProj/src/main/java/org/telegram/Sample.java"
        self.repo_file_rel = "app/src/main/java/org/telegram/Sample.java"

        up_file_abs = os.path.join(self.upstream_root, self.up_file_rel)
        os.makedirs(os.path.dirname(up_file_abs), exist_ok=True)
        self.sample_content = (
            "package org.telegram;\n"
            "public class Sample {\n"
            "    public static final int CONSTANT = 42;\n"
            "}\n"
        )
        with open(up_file_abs, "w") as f:
            f.write(self.sample_content)

        repo_file_abs = os.path.join(self.repo_root, self.repo_file_rel)
        os.makedirs(os.path.dirname(repo_file_abs), exist_ok=True)
        with open(repo_file_abs, "w") as f:
            f.write(self.sample_content)

        self.sample_hash = sha256_text(self.sample_content)

        # Standard block fixture
        block_bytes = "    public static final int CONSTANT = 42;\n".encode("utf-8")
        self.block_hash = hashlib.sha256(block_bytes).hexdigest()

        self.valid_manifest = {
            "pinned_revision": PINNED_UPSTREAM_REVISION,
            "schema_version": 2,
            "files": [
                {
                    "path": self.repo_file_rel,
                    "upstream_path": self.up_file_rel,
                    "upstream_sha256": self.sample_hash,
                    "mode": "VERBATIM",
                    "eve_sha256": self.sample_hash,
                }
            ],
            "blocks": [
                {
                    "target_path": self.repo_file_rel,
                    "upstream_path": self.up_file_rel,
                    "upstream_lines": "3-3",
                    "sha256": self.block_hash,
                }
            ],
        }

        with open(os.path.join(self.repo_root, "PORT_MANIFEST.json"), "w") as f:
            json.dump(self.valid_manifest, f)

    def tearDown(self):
        shutil.rmtree(self.test_dir)

    def test_valid_manifest_and_files_pass(self):
        code = run_verification(self.repo_root, self.upstream_root)
        self.assertEqual(code, 0)

    def test_wrong_upstream_revision_fails(self):
        with open(os.path.join(self.upstream_root, ".git", "HEAD"), "w") as f:
            f.write("0000000000000000000000000000000000000000\n")
        code = run_verification(self.repo_root, self.upstream_root)
        self.assertNotEqual(code, 0)

    def test_missing_upstream_file_fails(self):
        os.remove(os.path.join(self.upstream_root, self.up_file_rel))
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("Upstream file does not exist" in e for e in errors))

    def test_missing_target_file_fails(self):
        os.remove(os.path.join(self.repo_root, self.repo_file_rel))
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("Target file does not exist" in e for e in errors))

    def test_modified_verbatim_file_fails(self):
        with open(os.path.join(self.repo_root, self.repo_file_rel), "a") as f:
            f.write("// modified\n")
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("hash mismatch" in e for e in errors))

    def test_stale_eve_or_upstream_sha_fails(self):
        bad_manifest = dict(self.valid_manifest)
        bad_manifest["files"][0]["eve_sha256"] = "a" * 64
        errors = verify_manifest_files(self.repo_root, self.upstream_root, bad_manifest)
        self.assertTrue(any("Target file hash mismatch" in e for e in errors))

    def test_wrong_source_line_range_or_hash_fails(self):
        bad_manifest = dict(self.valid_manifest)
        bad_manifest["blocks"][0]["upstream_lines"] = "99-100"
        errors = verify_blocks(self.repo_root, self.upstream_root, bad_manifest)
        self.assertTrue(any("out of bounds" in e for e in errors))

    def test_transplant_target_bytes_differ_fails(self):
        # Change target file so block is no longer present
        with open(os.path.join(self.repo_root, self.repo_file_rel), "w") as f:
            f.write("class CompletelyDifferent {}\n")
        errors = verify_blocks(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("not found verbatim" in e for e in errors))

    def test_untracked_telegram_file_fails_coverage(self):
        extra_file = os.path.join(self.repo_root, "app/src/main/java/org/telegram/Extra.java")
        with open(extra_file, "w") as f:
            f.write("package org.telegram;\n")
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Untracked Telegram source file" in e for e in errors))

    def test_untracked_eve_importing_telegram_fails_coverage(self):
        extra_eve = os.path.join(self.repo_root, "app/src/main/java/com/eve/MyActivity.kt")
        os.makedirs(os.path.dirname(extra_eve), exist_ok=True)
        with open(extra_eve, "w") as f:
            f.write("package com.eve\nimport org.telegram.Sample\n")
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Untracked EVE file importing org.telegram" in e for e in errors))

    def test_path_traversal_fails(self):
        bad_manifest = dict(self.valid_manifest)
        bad_manifest["files"][0]["path"] = "app/../../secret"
        errors = validate_manifest_structure(bad_manifest)
        self.assertTrue(any("illegal path traversal" in e for e in errors))

    def test_duplicate_paths_fail(self):
        bad_manifest = dict(self.valid_manifest)
        bad_manifest["files"].append(dict(bad_manifest["files"][0]))
        errors = validate_manifest_structure(bad_manifest)
        self.assertTrue(any("Duplicate path" in e for e in errors))

    def _write_admin_ui_file(self, rel_name, content):
        return self._write_eve_ui_file("admin", rel_name, content)

    def _write_eve_ui_file(self, pkg, rel_name, content):
        target = os.path.join(
            self.repo_root,
            "android/TMessagesProj/src/main/java/org/telegram/ui/eve",
            pkg,
            rel_name,
        )
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as f:
            f.write(content)
        return target

    def test_admin_ui_guard_passes_pure_telegram_fragment(self):
        self._write_admin_ui_file(
            "PureTelegramSampleFragment.java",
            "package org.telegram.ui.eve.admin;\n"
            "public class PureTelegramSampleFragment extends BaseFragment {\n"
            "  // Mentioning R.layout or Material in comments is ignored.\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        self.assertEqual(errors, [])

    def test_admin_ui_guard_rejects_non_telegram_base_view(self):
        self._write_admin_ui_file(
            "BadActivity.java",
            "package org.telegram.ui.eve.admin;\n"
            "public class BadActivity extends AppCompatActivity {}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        self.assertTrue(any("Disallowed base class 'AppCompatActivity'" in e for e in errors))

    def test_admin_ui_guard_rejects_xml_compose_material_and_checkbox(self):
        self._write_admin_ui_file(
            "BadUiFragment.java",
            "package org.telegram.ui.eve.admin;\n"
            "import com.google.android.material.card.MaterialCardView;\n"
            "import android.widget.CheckBox;\n"
            "import androidx.compose.runtime.Composable;\n"
            "public class BadUiFragment extends BaseFragment {\n"
            "  void init() { setContentView(R.layout.bad_screen); }\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        joined = "\n".join(errors)
        self.assertIn("Material Components", joined)
        self.assertIn("android.widget.CheckBox", joined)
        self.assertIn("Jetpack Compose", joined)
        self.assertIn("XML setContentView", joined)
        self.assertIn("XML R.layout reference", joined)

    def test_eve_ui_guard_scans_all_six_packages_for_forbidden_ui_and_base_classes(self):
        self.assertEqual(set(EVE_UI_PACKAGES), {"admin", "exams", "auth", "polls", "media", "premium"})
        for pkg in EVE_UI_PACKAGES:
            self._write_eve_ui_file(
                pkg,
                f"Bad_{pkg}_Fragment.java",
                f"package org.telegram.ui.eve.{pkg};\n"
                "import android.widget.ProgressBar;\n"
                "import android.widget.CheckBox;\n"
                "import com.google.android.material.button.MaterialButton;\n"
                f"public class Bad_{pkg}_Fragment extends AppCompatActivity {{\n"
                "  void x() { LayoutInflater.from(null); setContentView(R.layout.x); }\n"
                "}\n",
            )
        errors = verify_admin_ui_purity(self.repo_root)
        joined = "\n".join(errors)
        for pkg in EVE_UI_PACKAGES:
            self.assertIn(f"eve/{pkg}/Bad_{pkg}_Fragment.java", joined)
        self.assertIn("android.widget.ProgressBar", joined)
        self.assertIn("android.widget.CheckBox", joined)
        self.assertIn("Material Components", joined)
        self.assertIn("XML LayoutInflater", joined)
        self.assertIn("XML setContentView", joined)
        self.assertIn("XML R.layout reference", joined)

    def test_eve_ui_guard_allows_android_framework_r_layout_only(self):
        self._write_eve_ui_file(
            "media",
            "LegacySpinnerFragment.java",
            "package org.telegram.ui.eve.media;\n"
            "public class LegacySpinnerFragment extends BaseFragment {\n"
            "  int id = android.R.layout.simple_spinner_dropdown_item;\n"
            "}\n",
        )
        self.assertEqual(verify_admin_ui_purity(self.repo_root), [])

    def test_eve_ui_debt_ratchet_rejects_any_increase_above_baseline_and_allows_burndown(self):
        self._write_eve_ui_file(
            "exams",
            "DebtSampleView.java",
            "package org.telegram.ui.eve.exams;\n"
            "public class DebtSampleView extends LinearLayout {\n"
            "  void paint() { new GradientDrawable(); int c = 0xFF123456; }\n"
            "}\n",
        )
        self._write_eve_ui_file(
            "auth",
            "LegacyAuthFragment.java",
            "package org.telegram.ui.eve.auth;\n"
            "import android.widget.ProgressBar;\n"
            "public class LegacyAuthFragment extends BaseFragment {}\n",
        )
        debt, pb_files = measure_eve_ui_debt(self.repo_root)
        self.assertEqual(debt["gradient_drawable_count"], 1)
        self.assertEqual(debt["hardcoded_hex_color_count"], 1)
        self.assertEqual(debt["custom_view_subclass_count"], 1)
        self.assertEqual(
            pb_files,
            ["android/TMessagesProj/src/main/java/org/telegram/ui/eve/auth/LegacyAuthFragment.java"],
        )

        baseline_manifest = dict(self.valid_manifest)
        baseline_manifest["ui_purity_baseline"] = {
            "gradient_drawable_count": 1,
            "hardcoded_hex_color_count": 1,
            "custom_view_subclass_count": 1,
            "legacy_progress_bar_files": pb_files,
        }
        self.assertEqual(verify_admin_ui_purity(self.repo_root, baseline_manifest), [])

        # Burning debt down passes
        higher_cap_manifest = dict(self.valid_manifest)
        higher_cap_manifest["ui_purity_baseline"] = {
            "gradient_drawable_count": 2,
            "hardcoded_hex_color_count": 2,
            "custom_view_subclass_count": 2,
            "legacy_progress_bar_files": pb_files,
        }
        self.assertEqual(verify_admin_ui_purity(self.repo_root, higher_cap_manifest), [])

        # Adding one more GradientDrawable, hex color, custom View, and ProgressBar fails
        self._write_eve_ui_file(
            "polls",
            "ExtraDebtView.java",
            "package org.telegram.ui.eve.polls;\n"
            "import android.widget.ProgressBar;\n"
            "public class ExtraDebtView extends FrameLayout {\n"
            "  void paint() { new GradientDrawable(); int c = 0xFFABCDEF; }\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root, baseline_manifest)
        joined = "\n".join(errors)
        self.assertIn("UI debt regression for 'gradient_drawable_count'", joined)
        self.assertIn("UI debt regression for 'hardcoded_hex_color_count'", joined)
        self.assertIn("UI debt regression for 'custom_view_subclass_count'", joined)
        self.assertIn("android.widget.ProgressBar", joined)
        self.assertIn("UI debt regression for 'legacy_progress_bar_files'", joined)


if __name__ == "__main__":
    unittest.main()

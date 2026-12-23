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

    def test_telegram_ui_parity_pass_and_fail(self):
        chrome_path = os.path.join(self.tmp, vr.CHROME_REL)
        os.makedirs(os.path.dirname(chrome_path), exist_ok=True)
        with open(chrome_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminUiChrome {\n"
                "  static void setup() {\n"
                "    contentView.addView(listView, LayoutHelper.createFrame(-1, -1));\n"
                "    BaseFragmentSimpleGlass.setListViewParams(listView, 0, 0, 0, 0);\n"
                "  }\n"
                "  public static PagerTabs attachViewPagerTabs() {\n"
                "    page.addView(pageList, LayoutHelper.createFrame(-1, -1));\n"
                "    BaseFragmentSimpleGlass.setListViewParams(pageList, 0, 0, 0, 0);\n"
                "  }\n"
                "}\n"
            )
        tabbed_path = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "GoodTabbed.java")
        with open(tabbed_path, "w", encoding="utf-8") as f:
            f.write(
                "class GoodTabbed {\n"
                "  protected RecyclerListView getListViewForSimpleGlass() { return null; }\n"
                "  void build() { EveAdminUiChrome.attachViewPagerTabs(); }\n"
                "}\n"
            )
        self.assertEqual(vr.check_telegram_ui_parity(self.tmp), [])

        bad_fallback = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "BadFallback.java")
        with open(bad_fallback, "w", encoding="utf-8") as f:
            f.write("class BadFallback { void x() { createSoftTopFadeFallbackDrawable(); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("createSoftTopFadeFallbackDrawable" in e for e in errs))
        os.remove(bad_fallback)

        with open(tabbed_path, "w", encoding="utf-8") as f:
            f.write(
                "class GoodTabbed {\n"
                "  protected RecyclerListView getListViewForSimpleGlass() { return listView; }\n"
                "  void build() { EveAdminUiChrome.attachViewPagerTabs(); }\n"
                "}\n"
            )
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("must return null" in e for e in errs))
        os.remove(tabbed_path)

        with open(chrome_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminUiChrome {\n"
                "  static void setup() {\n"
                "    LinearGradient g = null;\n"
                "    BaseFragmentSimpleGlass.setListViewParams(listView, 0, 0, 0, 0);\n"
                "    contentView.addView(listView, LayoutHelper.createFrame(-1, -1));\n"
                "  }\n"
                "  public static PagerTabs attachViewPagerTabs() {\n"
                "    pageList.setBackgroundColor(pageBg);\n"
                "  }\n"
                "}\n"
            )
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("LinearGradient" in e for e in errs))
        self.assertTrue(any("overwritten by a later addView" in e for e in errs))
        self.assertTrue(any("pageList.setBackgroundColor" in e for e in errs))

    def test_strip_comments_preserves_string_literals(self):
        src = 'String u = "https://a.test/x"; // real comment\nString b = "/* keep */"; /* drop */'
        out = vr._strip_comments(src)
        self.assertIn('"https://a.test/x"', out)
        self.assertIn('"/* keep */"', out)
        self.assertNotIn("real comment", out)
        self.assertNotIn("drop", out)

    def test_view_pager_and_clip_children_ratchets_pass_and_fail(self):
        detail_rel = "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java"
        detail_path = os.path.join(self.tmp, detail_rel)
        os.makedirs(os.path.dirname(detail_path), exist_ok=True)
        with open(detail_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminExamDetailFragment {\n"
                "  void init() {\n"
                "    p = new ViewPagerFixed(ctx, rp) {};\n"
                "    p.setAdapter(new ViewPagerFixed.Adapter() {});\n"
                "    tabsStack.setClipChildren(true);\n"
                "  }\n"
                "}\n"
            )
        pdf_rel = "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveInAppPdfViewerFragment.java"
        pdf_path = os.path.join(self.tmp, pdf_rel)
        os.makedirs(os.path.dirname(pdf_path), exist_ok=True)
        with open(pdf_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveInAppPdfViewerFragment {\n"
                "  void init() { root.setClipChildren(true); zoom.setClipChildren(true); }\n"
                "}\n"
            )
        self.assertEqual(vr.check_telegram_ui_parity(self.tmp), [])

        new_vp = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "RoguePager.java")
        with open(new_vp, "w", encoding="utf-8") as f:
            f.write("class RoguePager { void init() { new ViewPagerFixed(ctx); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("Raw ViewPagerFixed ratchet exceeded" in e and "RoguePager.java" in e for e in errs))
        os.remove(new_vp)

        new_cc = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "RogueClip.java")
        with open(new_cc, "w", encoding="utf-8") as f:
            f.write("class RogueClip { void init() { root.setClipChildren(true); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("setClipChildren(true) ratchet exceeded" in e and "RogueClip.java" in e for e in errs))
        os.remove(new_cc)

        with open(pdf_path, "a", encoding="utf-8") as f:
            f.write("class Extra { void f() { v.setClipChildren(true); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("setClipChildren(true) ratchet exceeded" in e and "EveInAppPdfViewerFragment.java" in e for e in errs))


if __name__ == "__main__":
    unittest.main(verbosity=2)

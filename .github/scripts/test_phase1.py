#!/usr/bin/env python3
"""Positive, negative, boundary, and bypass-resistance tests for EVE Phase 1 Gates 1–4."""

import copy
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS_DIR))

from phase1.common import (
    AUDITED_BASE_SHA,
    FILE_MAX_BYTES,
    FILE_MAX_LINES,
    METHOD_MAX_LINES,
    ZERO_SHA,
    validate_comparison_base,
)
from phase1.gates import (
    _parse_log_outcomes,
    _run_java_gate,
    compare_baselines,
    evaluate_gate1,
    evaluate_gate2,
    evaluate_gate3_break_it_first,
    evaluate_gate4,
    verify_suite_log_against_evidence,
)
import verify_rules as vr


class Phase1GatesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="eve_phase1_test_")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def _write(self, rel, content):
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        return p

    def _run_java(self, rels):
        data, err = _run_java_gate(self.root, rels)
        self.assertIsNone(err, err)
        return data

    # ---- Gate 1: Kotlin app sources vs buildSrc ----
    def test_gate1_kotlin_app_sources_rejected_buildsrc_allowed(self):
        baseline = {"ui_bans": {k: 0 for k in ("kotlin_files",) + tuple(vr.UI_BAN_PATTERNS.keys())}, "secrets": {"allowlisted_counts": {}}}
        self._write(f"{vr.EVE_UI_REL}/exams/Clean.java", "class Clean {}\n")
        self._write("android/buildSrc/src/main/kotlin/BuildHelper.kt", "object BuildHelper\n")
        self.assertEqual(vr.check_ui_bans(str(self.root), baseline), [])

        for bad_rel in (
            "android/TMessagesProj/src/main/java/org/telegram/messenger/Bad.kt",
            "android/TMessagesProj/src/test/java/org/telegram/BadTest.kt",
            "android/TMessagesProj_App/src/debug/kotlin/AppHelper.kts",
        ):
            p = self._write(bad_rel, "class Bad\n")
            errs = vr.check_ui_bans(str(self.root), baseline)
            self.assertTrue(any("kotlin_files" in e for e in errs), f"Expected Kotlin ban for {bad_rel}: {errs}")
            p.unlink()

    # ---- Gate 1: Direct, indirect, cross-class, cached getter, blocking wait, pre-dispatch vs async ----
    def test_gate1_java_thread_and_dispatch_fixtures(self):
        screen = f"{vr.EVE_UI_REL}/exams/FixtureScreen.java"
        repo = f"{vr.EVE_UI_REL}/exams/FixtureRepo.java"
        helper = f"{vr.EVE_UI_REL}/exams/FixtureHelper.java"

        self._write(repo, """
        package org.telegram.ui.eve.exams;
        class FixtureRepo {
            private String cached;
            private EveStorage storage;
            String getCachedValue() {
                if (cached != null) return cached;
                return storage.loadKvCache("k");
            }
            void hydrateSync() {
                storage.loadAttempts(10);
            }
        }
        """)
        self._write(helper, """
        package org.telegram.ui.eve.exams;
        import java.util.concurrent.CountDownLatch;
        class FixtureHelper {
            static void waitHidden(CountDownLatch latch) throws Exception {
                latch.await();
            }
            static String loadForTask() {
                return EveStorage.getInstance(0).loadKvCache("pre");
            }
        }
        """)
        self._write(screen, """
        package org.telegram.ui.eve.exams;
        import java.util.concurrent.CountDownLatch;
        import java.util.concurrent.ExecutorService;
        class FixtureScreen {
            private FixtureRepo repo;
            private ExecutorService ioExecutor;
            private CountDownLatch latch;
            void createView() {
                repo.getCachedValue();
                repo.hydrateSync();
                try { FixtureHelper.waitHidden(latch); } catch (Exception e) {}
                ioExecutor.execute(new RunnableTask(FixtureHelper.loadForTask()));
                ioExecutor.execute(() -> {
                    EveStorage.getInstance(0).saveKvCache("bg", "ok");
                });
                new Thread(() -> {
                    EveStorage.getInstance(0).loadAttempts(5);
                }).start();
            }
        }
        """)
        data = self._run_java([screen, repo, helper])
        ops = {(f["owner"], f["op"], f["kind"]) for f in data["thread_findings"]}
        # Cached getter falling back to SQLite (cross-class)
        self.assertTrue(any(op == "loadKvCache" and "FixtureRepo" in owner for owner, op, _ in ops), ops)
        # Cross-class synchronous hydration
        self.assertTrue(any(op == "loadAttempts" and "FixtureRepo" in owner for owner, op, _ in ops), ops)
        # Blocking wait hidden behind helper
        self.assertTrue(any(op == "await" and kind == "blocking_wait" for _, op, kind in ops), ops)
        # Pre-dispatch argument work caught on UI thread!
        self.assertTrue(any(op == "loadKvCache" and "FixtureHelper" in owner for owner, op, _ in ops), ops)
        # Properly dispatched background lambda/Thread work NOT flagged
        self.assertFalse(any(op == "saveKvCache" for _, op, _ in ops), ops)
        self.assertFalse(any(op == "loadAttempts" and "FixtureScreen" in owner for owner, op, _ in ops), ops)

    def test_gate1_anon_runnable_nested_ui_dispatch_and_field_init_primitive(self):
        screen = f"{vr.EVE_UI_REL}/exams/AnonDispatchScreen.java"
        self._write(screen, """
        package org.telegram.ui.eve.exams;
        import java.util.concurrent.ExecutorService;
        class AnonDispatchScreen {
            private final android.view.View sneakyField = new android.widget.Button(null);
            void triggerAnonRunnable() {
                AndroidUtilities.runOnUIThread(new Runnable() {
                    @Override public void run() {
                        EveStorage.getInstance(0).loadAttempts(1);
                    }
                });
            }
            void dispatchThenBackToUi(ExecutorService ex) {
                ex.execute(() -> {
                    EveStorage.getInstance(0).saveKvCache("bg_only", "ok");
                    AndroidUtilities.runOnUIThread(() -> {
                        EveStorage.getInstance(0).loadKvCache("back_to_ui");
                    });
                });
            }
        }
        """)
        data = self._run_java([screen])
        ops = {(f["op"], f["kind"]) for f in data["thread_findings"]}
        # Anonymous Runnable inside runOnUIThread MUST be caught
        self.assertTrue(any(op == "loadAttempts" for op, _ in ops), data["thread_findings"])
        # Nested runOnUIThread inside worker execute(...) MUST be caught
        self.assertTrue(any(op == "loadKvCache" for op, _ in ops), data["thread_findings"])
        # Direct worker-thread work inside execute(...) MUST NOT be flagged
        self.assertFalse(any(op == "saveKvCache" for op, _ in ops), data["thread_findings"])
        # Field initializer wrapping a banned primitive MUST be caught
        self.assertTrue(
            any("Button" in f["detail"] and f["rule"] == "banned_primitive_new" for f in data["primitive_findings"]),
            data["primitive_findings"],
        )

    def test_gate1_integration_file_reports_entry_call_line(self):
        from phase1.gates import collect_measurements
        repo = f"{vr.EVE_UI_REL}/exams/HelperRepo.java"
        integ = "android/TMessagesProj/src/main/java/org/telegram/ui/FakeLaunchActivity.java"
        self._write(repo, """
        package org.telegram.ui.eve.exams;
        class HelperRepo {
            void hydrateFromDb() {
                EveStorage.getInstance(0).loadAttempts(1);
            }
        }
        """)
        self._write(integ, """
        package org.telegram.ui;
        import org.telegram.ui.eve.exams.HelperRepo;
        class FakeLaunchActivity {
            private HelperRepo repo;
            void createView() {
                int x = 1;
                repo.hydrateFromDb();
            }
        }
        """)
        # Verify collect_measurements catches line 7 (call line), even when line 5 (method signature) is NOT in diff
        data = self._run_java([repo, integ])
        cross = [f for f in data["thread_findings"] if f["file"] == integ and f["cross_class"]]
        self.assertTrue(cross, data["thread_findings"])
        self.assertEqual(cross[0]["entry_call_line"], 8, cross[0])
        self.assertNotEqual(cross[0]["line"], cross[0]["entry_call_line"], cross[0])

    # ---- Gate 1: Qualified & wrapped duplicate primitives vs legitimate Telegram composition ----
    def test_gate1_duplicate_primitives_vs_telegram_composition(self):
        bad = f"{vr.EVE_UI_REL}/exams/BadPrimitive.java"
        good = f"{vr.EVE_UI_REL}/exams/GoodPrimitive.java"
        self._write(bad, """
        package org.telegram.ui.eve.exams;
        class BadPrimitive {
            private final android.widget.Button wrapped;
            BadPrimitive(android.content.Context ctx) {
                this.wrapped = new android.widget.Button(ctx);
                android.widget.Toast.makeText(ctx, "hi", 0);
            }
        }
        """)
        self._write(good, """
        package org.telegram.ui.eve.exams;
        import org.telegram.ui.ActionBar.BaseFragment;
        import org.telegram.ui.Components.Switch;
        import org.telegram.ui.Components.RecyclerListView;
        class GoodPrimitive extends BaseFragment {
            private Switch toggle;
            private RecyclerListView list;
        }
        """)
        data = self._run_java([bad, good])
        bad_hits = [f for f in data["primitive_findings"] if f["file"] == bad]
        good_hits = [f for f in data["primitive_findings"] if f["file"] == good]
        self.assertGreaterEqual(len(bad_hits), 3, bad_hits)
        self.assertEqual(good_hits, [], good_hits)

    # ---- Gate 2: Size boundaries, dimension independence, rename reset, baseline inflation ----
    def test_gate2_boundaries_and_rename_and_ratchet(self):
        base = {
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
                "oversized_files": {
                    "old.java": {"utf8_bytes": 90000, "physical_lines": 1900},
                },
                "oversized_methods": {
                    "small.java|Foo#big/0|method": 180,
                },
            }
        }
        # Exact compliant control (80000B / 1800L / 150L) -> PASS
        meas_ok = {
            "gate2": {
                "oversized_files": {"old.java": {"utf8_bytes": 89000, "physical_lines": 1900}},
                "oversized_methods": {"small.java|Foo#big/0|method": 180},
            }
        }
        self.assertEqual(evaluate_gate2(meas_ok, base), [])

        # Shrinking bytes CANNOT purchase extra lines
        meas_lines_grew = {
            "gate2": {
                "oversized_files": {"old.java": {"utf8_bytes": 85000, "physical_lines": 1901}},
                "oversized_methods": {"small.java|Foo#big/0|method": 180},
            }
        }
        errs = evaluate_gate2(meas_lines_grew, base)
        self.assertTrue(any("file_lines_growth" in e for e in errs), errs)

        # Method growth inside compliant file -> FAIL
        meas_method_grew = {
            "gate2": {
                "oversized_files": {"old.java": {"utf8_bytes": 90000, "physical_lines": 1900}},
                "oversized_methods": {"small.java|Foo#big/0|method": 181},
            }
        }
        self.assertTrue(any("method_lines_growth" in e for e in evaluate_gate2(meas_method_grew, base)))

        # Renaming oversized file cannot reset history
        meas_renamed = {
            "gate2": {
                "oversized_files": {"moved.java": {"utf8_bytes": 88000, "physical_lines": 1850}},
                "oversized_methods": {},
            }
        }
        errs = evaluate_gate2(meas_renamed, base, renames={"moved.java": "old.java"})
        self.assertTrue(any("rename_violation_reset" in e for e in errs), errs)

    def test_baseline_inflation_and_replacement_rejected(self):
        prev = {
            "gate1_native_thread": {"kotlin_app_files": [], "thread_findings": {"a|b|c|d|e": 1}, "primitive_findings": {}},
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": 80000, "file_max_lines": 1800, "method_max_lines": 150},
                "oversized_files": {"f.java": {"utf8_bytes": 90000, "physical_lines": 1900}},
                "oversized_methods": {"f.java|m|method": 160},
            },
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "migration_hashes": {"0001.sql": "abc"},
                "static_failures": {"q1": 1},
                "dynamic_sites": {"d1": 1},
                "write_budgets": {"s1": {"base_row_changes": 209}},
            },
        }
        # Same-count replacement in gate1 fails
        repl = copy.deepcopy(prev)
        repl["gate1_native_thread"]["thread_findings"] = {"x|y|z|w|q": 1}
        self.assertTrue(compare_baselines(prev, repl))

        # Inflated ceiling fails
        infl = copy.deepcopy(prev)
        infl["gate2_size_ratchet"]["ceilings"]["file_max_bytes"] = 80001
        self.assertTrue(compare_baselines(prev, infl))

        # Mutated historical migration hash fails
        mut_mig = copy.deepcopy(prev)
        mut_mig["gate4_sql_budget"]["migration_hashes"]["0001.sql"] = "def"
        self.assertTrue(compare_baselines(prev, mut_mig))

        # Write budget inflation fails
        wb = copy.deepcopy(prev)
        wb["gate4_sql_budget"]["write_budgets"]["s1"]["base_row_changes"] = 210
        self.assertTrue(compare_baselines(prev, wb))

        # Inflating free_tier_ceilings, bind_overflow_families, or d1_max_binds type fails
        prev_full = copy.deepcopy(prev)
        prev_full["gate4_sql_budget"]["free_tier_ceilings"] = {"d1_writes_per_day": 100000}
        prev_full["gate4_sql_budget"]["bind_overflow_families"] = [
            {"family": "f1", "sites": [{"file": "a.ts", "line": 1, "max_total_binds": 101}]}
        ]
        prev_full["gate4_sql_budget"]["spread_bind_sites"] = {"a.ts|fn|fixed=1|spread=1": 1}

        ft = copy.deepcopy(prev_full)
        ft["gate4_sql_budget"]["free_tier_ceilings"]["d1_writes_per_day"] = 200000
        self.assertTrue(compare_baselines(prev_full, ft))

        bo = copy.deepcopy(prev_full)
        bo["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["max_total_binds"] = 200
        self.assertTrue(compare_baselines(prev_full, bo))

        bo_new = copy.deepcopy(prev_full)
        bo_new["gate4_sql_budget"]["bind_overflow_families"].append(
            {"family": "new_fam", "sites": [{"file": "b.ts", "line": 2, "max_total_binds": 101}]}
        )
        self.assertTrue(compare_baselines(prev_full, bo_new))

        sp_new = copy.deepcopy(prev_full)
        sp_new["gate4_sql_budget"]["spread_bind_sites"]["b.ts|fn|fixed=2|spread=1"] = 1
        self.assertTrue(compare_baselines(prev_full, sp_new))

        bad_type = copy.deepcopy(prev_full)
        bad_type["gate4_sql_budget"]["d1_max_binds"] = True
        self.assertTrue(compare_baselines(prev_full, bad_type))

        # Type confusion in oversized_files, bool in oversized_methods, missing kotlin_app_files, bad write_budget
        bad_str_bytes = copy.deepcopy(prev_full)
        bad_str_bytes["gate2_size_ratchet"]["oversized_files"]["f.java"]["utf8_bytes"] = "999999"
        self.assertTrue(compare_baselines(prev_full, bad_str_bytes))

        bad_bool_method = copy.deepcopy(prev_full)
        bad_bool_method["gate2_size_ratchet"]["oversized_methods"]["f.java|m|method"] = True
        self.assertTrue(compare_baselines(prev_full, bad_bool_method))

        missing_kotlin = copy.deepcopy(prev_full)
        del missing_kotlin["gate1_native_thread"]["kotlin_app_files"]
        self.assertTrue(compare_baselines(prev_full, missing_kotlin))

        bad_wb = copy.deepcopy(prev_full)
        bad_wb["gate4_sql_budget"]["write_budgets"]["s1"]["base_row_changes"] = "100"
        self.assertTrue(compare_baselines(prev_full, bad_wb))

    # ---- Gate 3: Break-It-First ----
    def _make_combined_fixture_repo(self):
        for rel in (
            ".github/scripts/verify_phase1.py",
            ".github/scripts/phase1/gates.py",
            "backend/package.json",
            "backend/test/support/offlineNetworkGuard.mjs",
        ):
            self._write(rel, "line1\nline2\nline3\nline4\nline5\n")

    def _valid_combined_evidence(self, base_sha=AUDITED_BASE_SHA):
        return (
            f"Base-SHA: {base_sha}\n"
            "Affected-Suites: governance, backend\n"
            "Sources:\n"
            "- governance: .github/scripts/verify_phase1.py:1, .github/scripts/phase1/gates.py:1-3\n"
            "- backend: backend/package.json:1, backend/test/support/offlineNetworkGuard.mjs:1-4\n"
            "Break-It-First Assessment:\n"
            "- Auth/Boundary: No auth routes modified; Gate 3 verifies exact Base-SHA and suite coverage.\n"
            "- Cross-Account/Data Leak: N/A — isolated synthetic fixtures only with zero student records.\n"
            "- Crash/ANR: Gate 1 AST checks cross-class main-thread SQLite and blocking waits.\n"
            "- ₹0 Free-Tier Load: Gate 4 replays migrations and reproduces 209 base rows for Q=100 submit.\n"
            "- Telegram-Native Reuse: No new UI widgets added; preserves Telegram primitives.\n"
            "Selected Cases (10-15 total, unit + integration per affected suite):\n"
            "- [governance|unit] PASS test_phase1.Phase1GatesTest.test_gate2_boundaries_and_rename_and_ratchet\n"
            "- [governance|unit] PASS test_phase1.Phase1GatesTest.test_baseline_inflation_and_replacement_rejected\n"
            "- [governance|unit] PASS test_phase1.Phase1GatesTest.test_gate4_ratchet_and_mutation_detection\n"
            "- [governance|integration] PASS test_phase1.Phase1GatesTest.test_comparison_base_rejects_invalid_and_self_referencing\n"
            "- [governance|integration] PASS test_phase1.Phase1GatesTest.test_gate1_java_thread_and_dispatch_fixtures\n"
            "- [backend|unit] PASS Gate 2 TypeScript AST enforces exact file byte, file line, and callable length boundaries\n"
            "- [backend|unit] PASS Gate 4B D1 bind limit enforces 0, 1, 99, 100 PASS and 101 FAIL plus fixed+dynamic boundaries\n"
            "- [backend|integration] PASS Gate 4A replays migrations 0001-0081 cleanly and detects invalid SQL against migrated schema\n"
            "- [backend|integration] PASS Gate 4C reproduces new-user counted-submit Q=100 base write budget (209 rows, RED scale readiness)\n"
            "- [backend|integration] PASS Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard\n"
        )

    def test_gate3_break_it_first_positive_and_negative(self):
        self._make_combined_fixture_repo()
        combined_paths = {".github/scripts/verify_phase1.py", "backend/package.json"}
        good_evidence = self._valid_combined_evidence()
        self.assertEqual(
            evaluate_gate3_break_it_first(self.root, combined_paths, "", good_evidence, base_sha=AUDITED_BASE_SHA),
            [],
        )

        # Pure docs change passes without checklist
        self.assertEqual(evaluate_gate3_break_it_first(self.root, {"AGENTS.md", "EVE_PROJECT_STATE.md"}, "", ""), [])

        # Missing evidence on executable change fails
        self.assertTrue(evaluate_gate3_break_it_first(self.root, {"backend/src/x.ts"}, "", "", base_sha=AUDITED_BASE_SHA))

        # Governance-only evidence on a combined governance+backend diff MUST FAIL
        gov_only = (
            f"Base-SHA: {AUDITED_BASE_SHA}\n"
            "Affected-Suites: governance\n"
            "Sources:\n"
            "- governance: .github/scripts/verify_phase1.py:1\n"
            "Break-It-First Assessment:\n"
            "- Auth/Boundary: Only governance checked; no auth routes modified here.\n"
            "- Cross-Account/Data Leak: N/A — isolated synthetic fixtures only with zero user data.\n"
            "- Crash/ANR: Gate 1 AST checks cross-class main-thread SQLite and blocking waits.\n"
            "- ₹0 Free-Tier Load: Gate 4 replays migrations and checks write budgets.\n"
            "- Telegram-Native Reuse: No new UI widgets added; preserves Telegram primitives.\n"
            "Selected Cases (10-15 total, unit + integration per affected suite):\n"
            + "\n".join(
                f"- [governance|{'unit' if i < 5 else 'integration'}] PASS test_phase1.Phase1GatesTest.test_case_{i}"
                for i in range(10)
            )
            + "\n"
        )
        errs = evaluate_gate3_break_it_first(self.root, combined_paths, "", gov_only, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("missing_affected_suite" in e and "backend" in e for e in errs), errs)
        self.assertTrue(any("missing_suite_source" in e and "backend" in e for e in errs), errs)
        self.assertTrue(any("insufficient_suite_coverage" in e and "backend" in e for e in errs), errs)

        # Stale / malformed Base-SHA fails
        stale = good_evidence.replace(AUDITED_BASE_SHA, "1" * 40)
        self.assertTrue(any("stale_base_sha" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", stale, base_sha=AUDITED_BASE_SHA)))
        malformed_sha = good_evidence.replace(AUDITED_BASE_SHA, "not-a-sha")
        self.assertTrue(any("malformed_base_sha" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", malformed_sha, base_sha=AUDITED_BASE_SHA)))

        # Nonexistent, out-of-range, traversal, and wrong-suite Sources fail
        for bad_src, expected_tag in (
            (".github/scripts/does_not_exist.py:1", "stale_source"),
            (".github/scripts/verify_phase1.py:999", "stale_source"),
            ("../outside.py:1", "malformed_source"),
            ("backend/package.json:1", "wrong_suite_source"),
        ):
            ev = good_evidence.replace(".github/scripts/verify_phase1.py:1", bad_src)
            e_list = evaluate_gate3_break_it_first(self.root, combined_paths, "", ev, base_sha=AUDITED_BASE_SHA)
            self.assertTrue(any(expected_tag in e for e in e_list), f"Expected {expected_tag} for {bad_src}: {e_list}")

        # Case count < 10 and > 15 fail
        too_few = good_evidence.replace(
            "- [backend|integration] PASS Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard\n",
            "",
        )
        self.assertTrue(any("case_count_out_of_range" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", too_few, base_sha=AUDITED_BASE_SHA)))
        extra_cases = "".join(f"- [backend|unit] PASS extra backend test case number {i}\n" for i in range(6))
        self.assertTrue(any("case_count_out_of_range" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", good_evidence + extra_cases, base_sha=AUDITED_BASE_SHA)))

        # Duplicate selected ID and non-PASS statuses fail
        dup = good_evidence.replace(
            "test_gate4_ratchet_and_mutation_detection",
            "test_gate2_boundaries_and_rename_and_ratchet",
        )
        self.assertTrue(any("duplicate_case" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", dup, base_sha=AUDITED_BASE_SHA)))
        for bad_status in ("SKIP", "ONLY", "FAIL", "TODO", "FOCUS"):
            ev_bad = good_evidence.replace("] PASS Gate 2", f"] {bad_status} Gate 2")
            self.assertTrue(any("non_pass_case" in e for e in evaluate_gate3_break_it_first(self.root, combined_paths, "", ev_bad, base_sha=AUDITED_BASE_SHA)), bad_status)

        # Log cross-check: exact 1 clean PASS succeeds; missing, duplicate, skipped, failed fail
        gov_log = "\n".join([
            "test_gate2_boundaries_and_rename_and_ratchet (test_phase1.Phase1GatesTest.test_gate2_boundaries_and_rename_and_ratchet) ... ok",
            "test_baseline_inflation_and_replacement_rejected (test_phase1.Phase1GatesTest.test_baseline_inflation_and_replacement_rejected) ... ok",
            "test_gate4_ratchet_and_mutation_detection (test_phase1.Phase1GatesTest.test_gate4_ratchet_and_mutation_detection) ... ok",
            "test_comparison_base_rejects_invalid_and_self_referencing (test_phase1.Phase1GatesTest.test_comparison_base_rejects_invalid_and_self_referencing) ... ok",
            "test_gate1_java_thread_and_dispatch_fixtures (test_phase1.Phase1GatesTest.test_gate1_java_thread_and_dispatch_fixtures) ... ok",
        ])
        be_log = "\n".join([
            "ok 1 - Gate 2 TypeScript AST enforces exact file byte, file line, and callable length boundaries",
            "ok 2 - Gate 4B D1 bind limit enforces 0, 1, 99, 100 PASS and 101 FAIL plus fixed+dynamic boundaries",
            "ok 3 - Gate 4A replays migrations 0001-0081 cleanly and detects invalid SQL against migrated schema",
            "ok 4 - Gate 4C reproduces new-user counted-submit Q=100 base write budget (209 rows, RED scale readiness)",
            "ok 5 - Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard",
        ])
        self.assertEqual(
            evaluate_gate3_break_it_first(
                self.root, combined_paths, "", good_evidence,
                base_sha=AUDITED_BASE_SHA,
                test_logs={"governance": gov_log, "backend": be_log},
            ),
            [],
        )
        # Missing pass in log
        missing_be = "\n".join(be_log.splitlines()[:-1])
        self.assertTrue(any("log_missing_pass" in e for e in evaluate_gate3_break_it_first(
            self.root, combined_paths, "", good_evidence, base_sha=AUDITED_BASE_SHA,
            test_logs={"governance": gov_log, "backend": missing_be},
        )))
        # Duplicate pass in log
        dup_be = be_log + "\nok 6 - Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard"
        self.assertTrue(any("log_duplicate_pass" in e for e in evaluate_gate3_break_it_first(
            self.root, combined_paths, "", good_evidence, base_sha=AUDITED_BASE_SHA,
            test_logs={"governance": gov_log, "backend": dup_be},
        )))
        # Skipped outcome in log
        skip_be = be_log.replace(
            "ok 5 - Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard",
            "ok 5 - Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard # SKIP offline",
        )
        self.assertTrue(any("log_non_pass" in e for e in evaluate_gate3_break_it_first(
            self.root, combined_paths, "", good_evidence, base_sha=AUDITED_BASE_SHA,
            test_logs={"governance": gov_log, "backend": skip_be},
        )))

        # Placeholder & unjustified N/A fail
        bad_placeholder = (
            f"Base-SHA: {AUDITED_BASE_SHA}\n"
            "Affected-Suites: backend\n"
            "Sources:\n- backend: backend/package.json:1\n"
            "Auth/Boundary: TBD\n"
            "Cross-Account/Data Leak: N/A\n"
            "Crash/ANR: checked ok\n"
            "₹0 Free-Tier Load: none\n"
            "Telegram-Native Reuse: pass\n"
        )
        errs = evaluate_gate3_break_it_first(self.root, {"backend/src/x.ts"}, "", bad_placeholder, base_sha=AUDITED_BASE_SHA)
        self.assertGreaterEqual(len(errs), 5, errs)

        # Copied boilerplate across angles fails
        copied = good_evidence.replace(
            "N/A — isolated synthetic fixtures only with zero student records.",
            "No auth routes modified; Gate 3 verifies exact Base-SHA and suite coverage.",
        )
        errs = evaluate_gate3_break_it_first(self.root, combined_paths, "", copied, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("copied_evidence" in e for e in errs), errs)

        # Newly introduced skip in diff fails
        bad_diff = "+++ b/backend/test/sample.test.mjs\n+test.skip('hidden', () => {});\n"
        errs = evaluate_gate3_break_it_first(self.root, {"backend/test/sample.test.mjs"}, bad_diff, good_evidence, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("weakened_verification" in e for e in errs), errs)

        # Suffix-spoofed filename (backend/src/gates.py) cannot bypass weakened_verification
        spoof_diff = "+++ b/backend/src/gates.py\n+test.skip('hidden', () => {});\n"
        errs = evaluate_gate3_break_it_first(self.root, {"backend/src/gates.py"}, spoof_diff, good_evidence, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("weakened_verification" in e for e in errs), errs)

        # t.skip, test.only, and @Disabled are rejected
        for pat_line in ("+t.skip('sneaky');", "+test.only('focus', () => {});", "+@Disabled"):
            d = f"+++ b/backend/test/sample2.test.mjs\n{pat_line}\n"
            errs = evaluate_gate3_break_it_first(self.root, {"backend/test/sample2.test.mjs"}, d, good_evidence, base_sha=AUDITED_BASE_SHA)
            self.assertTrue(any("weakened_verification" in e for e in errs), f"Expected failure for {pat_line}: {errs}")

        # Untracked file absent from diff_text is still scanned for weakened patterns
        untracked = self._write("backend/test/untracked_bad.test.mjs", "test.skip('untracked', () => {});\n")
        errs = evaluate_gate3_break_it_first(self.root, {"backend/test/untracked_bad.test.mjs"}, "", good_evidence, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("weakened_verification" in e for e in errs), errs)
        untracked.unlink()

        # phase1_governance.test.mjs is NOT exempt from weakened_verification
        gov_be_skip = "+++ b/backend/test/phase1_governance.test.mjs\n+test.skip('Gate 4A disabled', () => {});\n"
        errs = evaluate_gate3_break_it_first(self.root, {"backend/test/phase1_governance.test.mjs"}, gov_be_skip, good_evidence, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("weakened_verification" in e for e in errs), errs)

        # Node option-object skips/focus/todo & Python unittest/pytest skips are rejected (including inside test_phase1.py code!)
        for bad_f, bad_line in (
            ("backend/test/opts.test.mjs", "+test('hidden', { skip: true }, () => {});"),
            ("backend/test/opts.test.mjs", "+test('focus', { only: true }, () => {});"),
            ("backend/test/opts.test.mjs", "+test.todo('later');"),
            (".github/scripts/test_other.py", "+@unittest.skip('bye')"),
            (".github/scripts/test_other.py", "+    self.skipTest('nope')"),
            (".github/scripts/test_phase1.py", "+@unittest.skip('disabled real test')"),
        ):
            d = f"+++ b/{bad_f}\n{bad_line}\n"
            errs = evaluate_gate3_break_it_first(self.root, {bad_f}, d, good_evidence, base_sha=AUDITED_BASE_SHA)
            self.assertTrue(any("weakened_verification" in e for e in errs), f"Expected failure for {bad_f} {bad_line}: {errs}")

        # Explicit { skip: false } is allowed (not a skip)
        ok_opts = "+++ b/backend/test/opts_ok.test.mjs\n+test('enabled', { skip: false }, () => {});\n"
        errs = evaluate_gate3_break_it_first(self.root, combined_paths, ok_opts, good_evidence, base_sha=AUDITED_BASE_SHA)
        self.assertFalse(any("weakened_verification" in e for e in errs), errs)

        # Padding with undeclared suite (android not in Affected-Suites) is rejected
        pad_ev = (
            f"Base-SHA: {AUDITED_BASE_SHA}\n"
            "Affected-Suites: governance\n"
            "Sources:\n"
            "- governance: .github/scripts/verify_phase1.py:1\n"
            "Break-It-First Assessment:\n"
            "- Auth/Boundary: No auth routes modified; Gate 3 verifies exact Base-SHA and suite coverage.\n"
            "- Cross-Account/Data Leak: N/A — isolated synthetic fixtures only with zero student records.\n"
            "- Crash/ANR: Gate 1 AST checks cross-class main-thread SQLite and blocking waits.\n"
            "- ₹0 Free-Tier Load: Gate 4 replays migrations and reproduces 209 base rows for Q=100 submit.\n"
            "- Telegram-Native Reuse: No new UI widgets added; preserves Telegram primitives.\n"
            "Selected Cases (10-15 total, unit + integration per affected suite):\n"
            "- [governance|unit] PASS test_phase1.Phase1GatesTest.test_a\n"
            "- [governance|integration] PASS test_phase1.Phase1GatesTest.test_b\n"
            + "".join(f"- [android|unit] PASS FakeClass > fakePad{i}\n" for i in range(8))
        )
        pad_errs = evaluate_gate3_break_it_first(self.root, {".github/scripts/verify_phase1.py"}, "", pad_ev, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("undeclared_case_suite" in e for e in pad_errs), pad_errs)

        # Declaring an extra suite requires its Sources and unit+integration coverage
        extra_ev = pad_ev.replace("Affected-Suites: governance", "Affected-Suites: governance, android")
        extra_errs = evaluate_gate3_break_it_first(self.root, {".github/scripts/verify_phase1.py"}, "", extra_ev, base_sha=AUDITED_BASE_SHA)
        self.assertTrue(any("missing_suite_source" in e and "android" in e for e in extra_errs), extra_errs)
        self.assertTrue(any("insufficient_suite_coverage" in e and "android" in e for e in extra_errs), extra_errs)

        # Multiline unittest docstring and Android util/inner-class logs parse accurately
        doc_log = (
            "test_doc_ok (test_phase1.Phase1GatesTest.test_doc_ok)\n"
            "Ensures multiline docstring is parsed ... ok\n"
            "test_doc_fail (test_phase1.Phase1GatesTest.test_doc_fail)\n"
            "Detects failure on second line ... FAIL\n"
        )
        gov_p, gov_np = _parse_log_outcomes("governance", doc_log)
        self.assertEqual(gov_p.get("test_phase1.Phase1GatesTest.test_doc_ok"), 1)
        self.assertEqual(gov_np.get("test_phase1.Phase1GatesTest.test_doc_fail"), 1)

        and_log = (
            "org.telegram.ui.eve.util.EveUtilTest > testSomething PASSED\n"
            "org.telegram.ui.eve.exams.Outer$Inner > testNested PASSED\n"
            "org.telegram.ui.eve.admin.EveAdminTest > testSkip SKIPPED\n"
        )
        and_p, and_np = _parse_log_outcomes("android", and_log)
        self.assertEqual(and_p.get("EveUtilTest > testSomething"), 1)
        self.assertEqual(and_p.get("Outer$Inner > testNested"), 1)
        self.assertEqual(and_np.get("EveAdminTest > testSkip"), 1)

        # Single-suite CI log cross-check passes exact 1 PASS and fails missing/duplicate/skip
        self.assertEqual(verify_suite_log_against_evidence("backend", good_evidence, be_log), [])
        self.assertTrue(any("log_missing_pass" in e for e in verify_suite_log_against_evidence("backend", good_evidence, missing_be)))
        self.assertTrue(any("log_duplicate_pass" in e for e in verify_suite_log_against_evidence("backend", good_evidence, dup_be)))
        self.assertTrue(any("log_non_pass" in e for e in verify_suite_log_against_evidence("backend", good_evidence, skip_be)))

    def test_reduced_baseline_debt_then_attempted_regrowth_fails(self):
        prev = {
            "gate1_native_thread": {"kotlin_app_files": [], "thread_findings": {"a|b|c|d|e": 2}, "primitive_findings": {}},
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": 80000, "file_max_lines": 1800, "method_max_lines": 150},
                "oversized_files": {"f.java": {"utf8_bytes": 90000, "physical_lines": 1900}},
                "oversized_methods": {"f.java|m|method": 180},
            },
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "migration_hashes": {"0001.sql": "abc"},
                "static_failures": {"q1": 2},
                "dynamic_sites": {"d1": 1},
                "write_budgets": {"s1": {"base_row_changes": 209, "projected_writes_1000_submits": 209000, "free_tier_daily_writes_ceiling": 100000}},
            },
        }
        reduced = copy.deepcopy(prev)
        reduced["gate1_native_thread"]["thread_findings"]["a|b|c|d|e"] = 1
        reduced["gate2_size_ratchet"]["oversized_files"]["f.java"] = {"utf8_bytes": 85000, "physical_lines": 1850}
        reduced["gate2_size_ratchet"]["oversized_methods"]["f.java|m|method"] = 165
        reduced["gate4_sql_budget"]["static_failures"]["q1"] = 1
        reduced["gate4_sql_budget"]["write_budgets"]["s1"]["base_row_changes"] = 190
        reduced["gate4_sql_budget"]["write_budgets"]["s1"]["projected_writes_1000_submits"] = 190000
        self.assertEqual(compare_baselines(prev, reduced), [])

        # Regrowth below old prev (still above reduced!) MUST FAIL on every dimension
        for mutate_label, mutator in (
            ("thread", lambda b: b["gate1_native_thread"]["thread_findings"].__setitem__("a|b|c|d|e", 2)),
            ("bytes", lambda b: b["gate2_size_ratchet"]["oversized_files"]["f.java"].__setitem__("utf8_bytes", 85001)),
            ("lines", lambda b: b["gate2_size_ratchet"]["oversized_files"]["f.java"].__setitem__("physical_lines", 1851)),
            ("method", lambda b: b["gate2_size_ratchet"]["oversized_methods"].__setitem__("f.java|m|method", 166)),
            ("static_sql", lambda b: b["gate4_sql_budget"]["static_failures"].__setitem__("q1", 2)),
            ("writes", lambda b: b["gate4_sql_budget"]["write_budgets"]["s1"].__setitem__("base_row_changes", 191)),
        ):
            regrown = copy.deepcopy(reduced)
            mutator(regrown)
            errs = compare_baselines(reduced, regrown)
            self.assertTrue(errs, f"Expected regrowth failure for {mutate_label}")

    # ---- Gate 4: SQL, migration immutability, write-budget amplification ----
    def test_gate4_ratchet_and_mutation_detection(self):
        base = {
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "migration_hashes": {"0001_init.sql": "aaa"},
                "static_failures": {},
                "dynamic_sites": {},
                "bind_overflow_families": [],
                "write_budgets": {"new_user_counted_submit_q100": {"base_row_changes": 209}},
            }
        }
        meas_ok = {
            "gate4": {
                "schema": {"continuity_gaps": [], "integrity_ok": True, "fk_violations": 0, "migration_hashes": {"0001_init.sql": "aaa"}},
                "static_failures": {},
                "dynamic_sites": {},
                "bind_overflow_families": [],
                "write_budget": {"scenarios": [{"scenario": "new_user_counted_submit_q100", "base_row_changes": 209, "projected_writes_1000_submits": 209000}]},
            }
        }
        self.assertEqual(evaluate_gate4(meas_ok, base), [])

        meas_bad = copy.deepcopy(meas_ok)
        meas_bad["gate4"]["schema"]["migration_hashes"]["0001_init.sql"] = "bbb"
        meas_bad["gate4"]["static_failures"]["bad.ts|fn|real_schema_error|no such column: x"] = 1
        meas_bad["gate4"]["write_budget"]["scenarios"][0]["base_row_changes"] = 211
        meas_bad["gate4"]["static_over_limit"] = [{"file": "x.ts", "line": 10, "symbol": "f", "placeholders": 101}]
        meas_bad["gate4"]["fixed_over_limit"] = [{"file": "y.ts", "line": 20, "symbol": "g", "fixed_bind_args": 101}]
        errs = evaluate_gate4(meas_bad, base)
        self.assertTrue(any("migration_mutated" in e for e in errs), errs)
        self.assertTrue(any("sql_static_failure" in e for e in errs), errs)
        self.assertTrue(any("write_budget_amplification" in e for e in errs), errs)
        self.assertTrue(any("d1_static_bind_limit" in e for e in errs), errs)
        self.assertTrue(any("d1_fixed_bind_limit" in e for e in errs), errs)

    # ---- Comparison base validation (reject missing, zero, self-referencing) ----
    def test_comparison_base_rejects_invalid_and_self_referencing(self):
        def git(*args):
            return subprocess.check_output(["git", "-C", str(self.root), *args], text=True).strip()

        git("init", "-q", "-b", "main")
        git("config", "user.email", "t@eve.test")
        git("config", "user.name", "Test")
        self._write("a.txt", "1\n")
        git("add", "a.txt")
        git("commit", "-q", "-m", "c1")
        c1 = git("rev-parse", "HEAD")
        self._write("a.txt", "2\n")
        git("add", "a.txt")
        git("commit", "-q", "-m", "c2")
        c2 = git("rev-parse", "HEAD")

        self.assertFalse(validate_comparison_base(str(self.root), "")[0])
        self.assertFalse(validate_comparison_base(str(self.root), ZERO_SHA)[0])
        self.assertFalse(validate_comparison_base(str(self.root), c2)[0])
        self.assertTrue(validate_comparison_base(str(self.root), c1)[0])
        self.assertTrue(validate_comparison_base(str(self.root), c2, allow_equal_to_head=True)[0])

    # ---- Real repo baseline & known read-only hydration chains ----
    def test_real_repo_gate1_baseline_contains_cross_class_hydration(self):
        repo_root = SCRIPTS_DIR.parent.parent
        baseline = json.loads((repo_root / ".github" / "phase1_baseline.json").read_text(encoding="utf-8"))
        self.assertEqual(baseline["bootstrapped_from_sha"], AUDITED_BASE_SHA)
        self.assertEqual(baseline["gate2_size_ratchet"]["inventory"]["eve_java_files"], 125)
        self.assertEqual(baseline["gate2_size_ratchet"]["inventory"]["backend_ts_files"], 106)
        self.assertEqual(baseline["gate2_size_ratchet"]["inventory"]["oversized_files_count"], 32)
        self.assertEqual(baseline["gate4_sql_budget"]["schema_summary"]["tables_count"], 110)
        self.assertEqual(baseline["gate4_sql_budget"]["schema_summary"]["indexes_count"], 199)
        self.assertEqual(baseline["gate4_sql_budget"]["schema_summary"]["triggers_count"], 2)
        self.assertEqual(baseline["gate4_sql_budget"]["sql_summary"]["total_prepare_sites"], 1604)
        self.assertEqual(baseline["gate4_sql_budget"]["write_budgets"]["new_user_counted_submit_q100"]["base_row_changes"], 209)
        self.assertEqual(baseline["gate4_sql_budget"]["scale_readiness"], "RED")
        self.assertTrue(any("loadKvCache" in k for k in baseline["gate1_native_thread"]["thread_findings"]))

    # ---- R2: Malformed nested collections, types, booleans, negative counts ----
    def test_r2_ratchet_malformed_nested_collections_and_types(self):
        valid = {
            "schema_version": 1,
            "bootstrapped_from_sha": AUDITED_BASE_SHA,
            "gate1_native_thread": {"kotlin_app_files": [], "thread_findings": {"a|b|c|d|e": 1}, "primitive_findings": {}},
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": 80000, "file_max_lines": 1800, "method_max_lines": 150},
                "oversized_files": {"f.java": {"utf8_bytes": 90000, "physical_lines": 1900}},
                "oversized_methods": {"f.java|m|method": 160},
            },
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "free_tier_ceilings": {"d1_writes_per_day": 100000},
                "migration_hashes": {"0001.sql": "a" * 64},
                "static_failures": {"q1": 1},
                "dynamic_sites": {"d1": 1},
                "spread_bind_sites": {"a.ts|f|fixed=1|spread=1": 1},
                "bind_overflow_families": [{"family": "fam1", "sites": [{"file": "a.ts", "line": 10, "max_total_binds": 101}]}],
                "write_budgets": {"s1": {"question_count": 100, "base_row_changes": 209, "projected_writes_1000_submits": 209000, "free_tier_daily_writes_ceiling": 100000}},
            },
        }
        # Valid control passes
        self.assertEqual(compare_baselines(valid, copy.deepcopy(valid)), [])

        # Empty list in place of oversized_methods previously passed; nonempty list for oversized_files raised AttributeError
        empty_methods_list = copy.deepcopy(valid)
        empty_methods_list["gate2_size_ratchet"]["oversized_methods"] = []
        self.assertTrue(compare_baselines(valid, empty_methods_list), "Expected empty list for oversized_methods to fail")

        nonempty_files_list = copy.deepcopy(valid)
        nonempty_files_list["gate2_size_ratchet"]["oversized_files"] = ["f.java"]
        self.assertTrue(compare_baselines(valid, nonempty_files_list), "Expected nonempty list for oversized_files to fail cleanly")

        # Additional malformed nested collections, booleans, negative counts, invalid types
        mutations = [
            ("thread_list", lambda b: b["gate1_native_thread"].__setitem__("thread_findings", [])),
            ("prim_list", lambda b: b["gate1_native_thread"].__setitem__("primitive_findings", [])),
            ("thread_bool", lambda b: b["gate1_native_thread"]["thread_findings"].__setitem__("a|b|c|d|e", True)),
            ("thread_neg", lambda b: b["gate1_native_thread"]["thread_findings"].__setitem__("a|b|c|d|e", -1)),
            ("file_missing_lines", lambda b: b["gate2_size_ratchet"]["oversized_files"].__setitem__("f.java", {"utf8_bytes": 90000})),
            ("file_bool_bytes", lambda b: b["gate2_size_ratchet"]["oversized_files"]["f.java"].__setitem__("utf8_bytes", True)),
            ("file_neg_lines", lambda b: b["gate2_size_ratchet"]["oversized_files"]["f.java"].__setitem__("physical_lines", -5)),
            ("method_neg", lambda b: b["gate2_size_ratchet"]["oversized_methods"].__setitem__("f.java|m|method", -10)),
            ("static_list", lambda b: b["gate4_sql_budget"].__setitem__("static_failures", [])),
            ("dyn_list", lambda b: b["gate4_sql_budget"].__setitem__("dynamic_sites", [])),
            ("spread_list", lambda b: b["gate4_sql_budget"].__setitem__("spread_bind_sites", [])),
            ("wb_list", lambda b: b["gate4_sql_budget"].__setitem__("write_budgets", [])),
            ("fam_dict", lambda b: b["gate4_sql_budget"].__setitem__("bind_overflow_families", {})),
            ("fam_sites_dict", lambda b: b["gate4_sql_budget"]["bind_overflow_families"][0].__setitem__("sites", {})),
            ("mig_list", lambda b: b["gate4_sql_budget"].__setitem__("migration_hashes", [])),
        ]
        for label, mutate in mutations:
            cand = copy.deepcopy(valid)
            mutate(cand)
            errs = compare_baselines(valid, cand)
            self.assertTrue(errs, f"Expected clear diagnostic failure for malformed baseline '{label}'")

    # ---- R2: Full 433338 -> 432338 -> 432838 reduction & regrowth + snapshot consistency ----
    def test_r2_ratchet_433338_to_432338_to_432838_and_snapshot_consistency(self):
        from phase1.gates import build_baseline_snapshot, collect_measurements

        def git(*args):
            return subprocess.check_output(["git", "-C", str(self.root), *args], text=True).strip()

        def make_java_bytes(target_bytes):
            prefix = "package org.telegram.ui.eve.admin;\nclass EveAdminModels {\n/* "
            suffix = " */\n}\n"
            pad = target_bytes - len(prefix.encode("utf-8")) - len(suffix.encode("utf-8"))
            self.assertGreater(pad, 0)
            return prefix + ("a" * pad) + suffix

        # Minimal valid repo with 1 oversized Java file (433338 bytes), 1 compliant TS file, 1 migration
        eve_java_rel = f"{vr.EVE_UI_REL}/admin/EveAdminModels.java"
        self._write(eve_java_rel, make_java_bytes(433338))
        self.assertEqual((self.root / eve_java_rel).stat().st_size, 433338)
        self._write("backend/src/ok.ts", "export const x = 1;\n")
        self._write("backend/migrations/0001_init.sql", "CREATE TABLE users (id TEXT PRIMARY KEY);\n")
        # Copy backend/test/support helpers or reuse repo's scripts via symlinked node_modules
        repo_root = SCRIPTS_DIR.parent.parent
        os.symlink(repo_root / "backend" / "node_modules", self.root / "backend" / "node_modules")

        # Initial measurement snapshot (synthetic, not invoking Q100 submit)
        meas_433338 = {
            "gate1": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}, "limitations": [], "eve_java_count": 1},
            "gate2": {
                "java_file_count": 1,
                "ts_file_count": 1,
                "oversized_files": {eve_java_rel: {"utf8_bytes": 433338, "physical_lines": 5}},
                "oversized_methods": {},
                "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
            },
            "gate4": {
                "schema": {
                    "migration_count": 1, "first_migration": "0001_init.sql", "last_migration": "0001_init.sql",
                    "continuity_gaps": [], "tables_count": 1, "indexes_count": 0, "triggers_count": 0,
                    "integrity_ok": True, "fk_violations": 0, "migration_hashes": {"0001_init.sql": "a" * 64},
                },
                "sql_summary": {"total_prepare_sites": 0, "static_sites": 0, "dynamic_sites": 0},
                "static_failures": {}, "dynamic_sites": {}, "static_over_limit": [], "fixed_over_limit": [],
                "spread_bind_sites": {}, "bind_overflow_families": [],
                "free_tier_ceilings": {"d1_writes_per_day": 100000},
                "write_budget": {"scenarios": [], "scale_readiness": "UNKNOWN"},
            },
        }
        snap_433338 = build_baseline_snapshot(meas_433338, AUDITED_BASE_SHA)
        meas_432338 = copy.deepcopy(meas_433338)
        meas_432338["gate2"]["oversized_files"][eve_java_rel]["utf8_bytes"] = 432338
        snap_432338 = build_baseline_snapshot(meas_432338, AUDITED_BASE_SHA)
        meas_432838 = copy.deepcopy(meas_433338)
        meas_432838["gate2"]["oversized_files"][eve_java_rel]["utf8_bytes"] = 432838
        snap_432838 = build_baseline_snapshot(meas_432838, AUDITED_BASE_SHA)

        # Verify snapshot consistency checks exist and reject stale/phantom/missing allowances
        from phase1 import gates as gates_mod
        self.assertTrue(
            hasattr(gates_mod, "verify_baseline_matches_measurements"),
            "Missing verify_baseline_matches_measurements snapshot consistency check",
        )
        # Step 1a: file shrunk to 432338 while baseline stays at 433338 -> stale reduction rejected
        self.assertTrue(gates_mod.verify_baseline_matches_measurements(snap_433338, meas_432338))
        # Step 1b: baseline lowered to 432338 -> compare_baselines + gate2 + consistency all PASS
        self.assertEqual(compare_baselines(snap_433338, snap_432338), [])
        self.assertEqual(evaluate_gate2(meas_432338, snap_432338), [])
        self.assertEqual(gates_mod.verify_baseline_matches_measurements(snap_432338, meas_432338), [])
        # Step 2a: regrow 500 bytes to 432838 (still below 433338!) -> FAIL
        self.assertTrue(evaluate_gate2(meas_432838, snap_432338))
        self.assertTrue(compare_baselines(snap_432338, snap_432838))
        # Step 2b: phantom allowance rejected
        meas_shrunk_clean = copy.deepcopy(meas_433338)
        meas_shrunk_clean["gate2"]["oversized_files"] = {}
        self.assertTrue(gates_mod.verify_baseline_matches_measurements(snap_432338, meas_shrunk_clean))
        # Step 2c: missing allowance for debt still present rejected
        snap_missing = copy.deepcopy(snap_432338)
        snap_missing["gate2_size_ratchet"]["oversized_files"] = {}
        self.assertTrue(gates_mod.verify_baseline_matches_measurements(snap_missing, meas_432338))
        # Step 3: unrelated change after reduction passes
        self.assertEqual(compare_baselines(snap_432338, copy.deepcopy(snap_432338)), [])
        self.assertEqual(evaluate_gate2(meas_432338, snap_432338), [])

        # Also prove real CLI verify_phase1.py rejects 432838 regrowth when candidate baseline is lowered to 432338
        # using a real copy of the audited measurable subtrees (zero mocks, zero bypass flags).
        import shutil
        real_root = SCRIPTS_DIR.parent.parent
        cli_tmp = Path(tempfile.mkdtemp(prefix="eve_r2_cli_"))
        self.addCleanup(shutil.rmtree, cli_tmp, True)
        for rel_dir in (
            vr.EVE_UI_REL,
            "backend/src",
            "backend/migrations",
        ):
            shutil.copytree(real_root / rel_dir, cli_tmp / rel_dir)
        msg_dir_src = real_root / "android/TMessagesProj/src/main/java/org/telegram/messenger"
        msg_dir_dst = cli_tmp / "android/TMessagesProj/src/main/java/org/telegram/messenger"
        msg_dir_dst.mkdir(parents=True, exist_ok=True)
        for f in msg_dir_src.glob("Eve*.java"):
            shutil.copy2(f, msg_dir_dst / f.name)
        shutil.copy2(real_root / "backend/package.json", cli_tmp / "backend/package.json")
        os.symlink(real_root / "backend/node_modules", cli_tmp / "backend/node_modules")
        base_bl = json.loads((real_root / ".github/phase1_baseline.json").read_text(encoding="utf-8"))
        (cli_tmp / ".github").mkdir(parents=True, exist_ok=True)
        (cli_tmp / ".github/phase1_baseline.json").write_text(json.dumps(base_bl, indent=2) + "\n", encoding="utf-8")

        def cgit(*args):
            return subprocess.check_output(["git", "-C", str(cli_tmp), *args], text=True).strip()

        cgit("init", "-q", "-b", "main")
        cgit("config", "user.email", "t@eve.test")
        cgit("config", "user.name", "Test")
        cgit("add", "-A")
        cgit("commit", "-q", "-m", "base 433338")
        c0_sha = cgit("rev-parse", "HEAD")

        # Step 1: reduce real EveAdminModels.java by 1000 UTF-8 bytes (433338 -> 432338)
        models_p = cli_tmp / f"{vr.EVE_UI_REL}/admin/EveAdminModels.java"
        orig_bytes = models_p.read_bytes()
        self.assertEqual(len(orig_bytes), 433338)
        # Replace 1000 bytes of ASCII comment padding/whitespace safely without breaking Java syntax
        reduced_bytes = orig_bytes + b""
        # Trim 1000 bytes by shortening a block comment or replacing spaces — append/find trailing spaces safely:
        text_orig = orig_bytes.decode("utf-8")
        import re as _re
        # Replace exact 1000 bytes inside harmless indentation/whitespace isn't always contiguous;
        # use the real comment/padding approach: remove 1000 bytes of leading whitespace from indented lines.
        removed = 0
        new_lines = []
        for ln in text_orig.splitlines(keepends=True):
            if removed < 1000 and ln.startswith("    "):
                take = min(1000 - removed, len(ln) - len(ln.lstrip(" ")))
                new_lines.append(ln[take:])
                removed += take
            else:
                new_lines.append(ln)
        self.assertEqual(removed, 1000)
        reduced_text = "".join(new_lines)
        models_p.write_text(reduced_text, encoding="utf-8")
        self.assertEqual(models_p.stat().st_size, 432338)

        # Lower candidate baseline to 432338 (and update line/bytes if unchanged lines)
        c1_bl = copy.deepcopy(base_bl)
        c1_bl["gate2_size_ratchet"]["oversized_files"][f"{vr.EVE_UI_REL}/admin/EveAdminModels.java"]["utf8_bytes"] = 432338
        (cli_tmp / ".github/phase1_baseline.json").write_text(json.dumps(c1_bl, indent=2) + "\n", encoding="utf-8")

        # Step 1 verify: reduction retained -> baseline_ratchet & gate2 PASS!
        p_c1 = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", c0_sha,
                "--allow-dirty-head-base",
            ],
            capture_output=True, text=True,
        )
        out_c1 = p_c1.stdout + p_c1.stderr
        self.assertIn("PASS [baseline_ratchet]", out_c1, out_c1)
        self.assertIn("PASS [gate2_size_ratchet]", out_c1, out_c1)

        # Commit C1 so 432338 becomes the new trusted base
        cgit("add", "-A")
        cgit("commit", "-q", "-m", "reduce to 432338")
        c1_sha = cgit("rev-parse", "HEAD")

        # Step 2: regrow 500 bytes (432338 -> 432838, still below original 433338!)
        regrown_text = reduced_text + (" " * 500)
        models_p.write_text(regrown_text, encoding="utf-8")
        self.assertEqual(models_p.stat().st_size, 432838)
        p_c2 = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", c1_sha,
                "--allow-dirty-head-base",
            ],
            capture_output=True, text=True,
        )
        out_c2 = p_c2.stdout + p_c2.stderr
        self.assertNotEqual(p_c2.returncode, 0, out_c2)
        self.assertIn("file_bytes_growth", out_c2, out_c2)
        self.assertIn("432338", out_c2, out_c2)
        self.assertIn("432838", out_c2, out_c2)

        # Step 3: restore 432338 and make an unrelated docs change -> PASS!
        models_p.write_text(reduced_text, encoding="utf-8")
        (cli_tmp / "docs").mkdir(exist_ok=True)
        (cli_tmp / "docs/unrelated.md").write_text("unrelated\n", encoding="utf-8")
        p_c3 = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", c1_sha,
                "--allow-dirty-head-base",
            ],
            capture_output=True, text=True,
        )
        out_c3 = p_c3.stdout + p_c3.stderr
        self.assertIn("PASS [baseline_ratchet]", out_c3, out_c3)
        self.assertIn("PASS [gate2_size_ratchet]", out_c3, out_c3)

    # ---- R4: Gate 1 callbacks, method references, typed File disk & typed SQLite transactions ----
    def test_r4_gate1_callbacks_method_refs_and_typed_io_sqlite(self):
        screen = f"{vr.EVE_UI_REL}/exams/CallbackScreen.java"
        self._write(screen, """
        package org.telegram.ui.eve.exams;
        import android.database.sqlite.SQLiteDatabase;
        import java.io.File;
        import java.util.concurrent.ExecutorService;
        class FakeNonDisk {
            void listFiles() {}
            void beginTransaction() {}
            void delete() {}
        }
        class CallbackScreen {
            private SQLiteDatabase db;
            private File cacheDir;
            private FakeNonDisk fake;
            private ExecutorService ioExecutor;
            void onClick() {
                db.rawQuery("SELECT 1", null);
            }
            void onResume() {
                AndroidUtilities.runOnUIThread(this::loadLater);
            }
            void loadLater() {
                db.rawQuery("SELECT 2", null);
            }
            void onStart() {
                cacheDir.listFiles();
            }
            void onStop() {
                db.beginTransaction();
                db.endTransaction();
            }
            void onPause() {
                fake.listFiles();
                fake.beginTransaction();
                fake.delete();
                ioExecutor.execute(() -> {
                    cacheDir.listFiles();
                    db.beginTransaction();
                });
                ioExecutor.execute(this::bgWork);
                ioExecutor.execute(() -> {
                    AndroidUtilities.runOnUIThread(this::nestedLater);
                });
                ioExecutor.execute(wrapTask(cacheDir.listFiles()));
            }
            Object wrapTask(File[] files) { return null; }
            void bgWork() {
                cacheDir.listFiles();
                db.rawQuery("SELECT 3", null);
            }
            void nestedLater() {
                cacheDir.exists();
            }
        }
        """)
        data = self._run_java([screen])
        findings = data["thread_findings"]
        pairs = {(f["entry"].split("#")[1].split("/")[0], f["op"]) for f in findings}
        # Direct rawQuery in onClick
        self.assertIn(("onClick", "rawQuery"), pairs, findings)
        # Second rawQuery reached via AndroidUtilities.runOnUIThread(this::loadLater) from onResume
        self.assertTrue(
            any(f["op"] == "rawQuery" and ("loadLater" in f["owner"] or "loadLater" in f["chain"]) for f in findings),
            findings,
        )
        # Typed File.listFiles() in onStart
        self.assertIn(("onStart", "listFiles"), pairs, findings)
        # Typed SQLite transaction work in onStop
        self.assertIn(("onStop", "beginTransaction"), pairs, findings)
        self.assertIn(("onStop", "endTransaction"), pairs, findings)
        # Pre-dispatch File.listFiles() evaluated before execute(...)
        self.assertIn(("onPause", "listFiles"), pairs, findings)
        # Nested runOnUIThread(this::nestedLater) inside worker lambda
        self.assertTrue(
            any(f["op"] == "exists" and ("nestedLater" in f["owner"] or "nestedLater" in f["chain"]) for f in findings),
            findings,
        )
        # Unrelated same-name methods on FakeNonDisk MUST NOT be flagged
        self.assertFalse(any("FakeNonDisk" in f["owner"] or (f["entry"].endswith("#onPause/0") and f["op"] in ("beginTransaction", "delete")) for f in findings), findings)
        # Legitimate worker bgWork MUST NOT be flagged
        self.assertFalse(any("bgWork" in f["owner"] or "bgWork" in f["entry"] for f in findings), findings)

    # ---- R4: Cross-class method reference through UI callback vs worker dispatch ----
    def test_r4_gate1_cross_class_method_ref_and_callback_propagation(self):
        helper = f"{vr.EVE_UI_REL}/exams/RefHelper.java"
        frag = f"{vr.EVE_UI_REL}/exams/RefFragment.java"
        self._write(helper, """
        package org.telegram.ui.eve.exams;
        import android.database.sqlite.SQLiteDatabase;
        class RefHelper {
            private SQLiteDatabase db;
            void loadOnUiLater() {
                db.rawQuery("SELECT 1", null);
            }
            void loadOnWorker() {
                db.rawQuery("SELECT 2", null);
            }
        }
        """)
        self._write(frag, """
        package org.telegram.ui.eve.exams;
        import java.util.concurrent.ExecutorService;
        class RefFragment {
            private RefHelper helper;
            private ExecutorService ioExecutor;
            void onResume() {
                AndroidUtilities.runOnUIThread(helper::loadOnUiLater);
            }
            void onStart() {
                ioExecutor.execute(helper::loadOnWorker);
            }
        }
        """)
        data = self._run_java([frag, helper])
        findings = data["thread_findings"]
        self.assertTrue(
            any("loadOnUiLater" in f["owner"] and f["op"] == "rawQuery" and f["cross_class"] for f in findings),
            findings,
        )
        self.assertFalse(
            any("loadOnWorker" in f["owner"] for f in findings),
            findings,
        )

    # ---- R5: CMakeLists.txt triggers Android evidence; real docs stay lightweight ----
    def test_r5_gate3_cmakelists_txt_and_docs_classification(self):
        from phase1.gates import detect_affected_suites
        cmake = "android/TMessagesProj/jni/CMakeLists.txt"
        self._write(cmake, "cmake_minimum_required(VERSION 3.22.1)\n")
        self._write("AGENTS.md", "# rules\n")
        self._write("docs/notes.md", "notes\n")

        # Real documentation stays lightweight (passes without checklist)
        self.assertEqual(evaluate_gate3_break_it_first(self.root, {"AGENTS.md", "docs/notes.md"}, "", ""), [])

        # CMakeLists.txt alone MUST trigger Android evidence!
        self.assertEqual(detect_affected_suites({cmake}), ["android"])
        errs = evaluate_gate3_break_it_first(self.root, {cmake}, "", "", base_sha=AUDITED_BASE_SHA)
        self.assertTrue(errs, "Expected CMakeLists.txt alone to require Break-It-First Android evidence")

        # Mixed diff (docs + CMakeLists.txt) triggers android
        mixed_errs = evaluate_gate3_break_it_first(self.root, {"AGENTS.md", cmake}, "", "", base_sha=AUDITED_BASE_SHA)
        self.assertTrue(mixed_errs, "Expected mixed diff with CMakeLists.txt to require evidence")

        # Other build inputs named .txt must NOT be treated as docs
        for build_txt in ("requirements.txt", "backend/proguard-rules.txt", "android/TMessagesProj/consumer-rules.txt"):
            b_errs = evaluate_gate3_break_it_first(self.root, {build_txt}, "", "", base_sha=AUDITED_BASE_SHA)
            self.assertTrue(b_errs, f"Expected {build_txt} to require Break-It-First evidence")

    # ---- R5: Local CLI path rejects invented IDs when logs are absent and requires fresh matching logs ----
    def test_r5_gate3_local_cli_requires_real_logs_and_rejects_invented_ids(self):
        import shutil
        real_root = SCRIPTS_DIR.parent.parent
        cli_tmp = Path(tempfile.mkdtemp(prefix="eve_r5_cli_"))
        self.addCleanup(shutil.rmtree, cli_tmp, True)
        for rel_dir in (vr.EVE_UI_REL, "backend/src", "backend/migrations"):
            shutil.copytree(real_root / rel_dir, cli_tmp / rel_dir)
        msg_dir_src = real_root / "android/TMessagesProj/src/main/java/org/telegram/messenger"
        msg_dir_dst = cli_tmp / "android/TMessagesProj/src/main/java/org/telegram/messenger"
        msg_dir_dst.mkdir(parents=True, exist_ok=True)
        for f in msg_dir_src.glob("Eve*.java"):
            shutil.copy2(f, msg_dir_dst / f.name)
        shutil.copy2(real_root / "backend/package.json", cli_tmp / "backend/package.json")
        os.symlink(real_root / "backend/node_modules", cli_tmp / "backend/node_modules")
        (cli_tmp / ".github/scripts").mkdir(parents=True, exist_ok=True)
        (cli_tmp / ".github/scripts/sample.py").write_text("print(1)\n", encoding="utf-8")
        shutil.copy2(real_root / ".github/phase1_baseline.json", cli_tmp / ".github/phase1_baseline.json")

        def git(*args):
            return subprocess.check_output(["git", "-C", str(cli_tmp), *args], text=True).strip()

        git("init", "-q", "-b", "main")
        git("config", "user.email", "t@eve.test")
        git("config", "user.name", "Test")
        git("add", "-A")
        git("commit", "-q", "-m", "base")
        base_sha = git("rev-parse", "HEAD")

        # Modify tracked file (unstaged dirty working tree at base HEAD)
        (cli_tmp / ".github/scripts/sample.py").write_text("print(2)\n", encoding="utf-8")
        invented_msg = (
            f"Base-SHA: {base_sha}\n"
            "Affected-Suites: governance\n"
            "Sources:\n"
            "- governance: .github/scripts/sample.py:1\n"
            "Break-It-First Assessment:\n"
            "- Auth/Boundary: No auth routes modified; Gate 3 verifies exact Base-SHA and logs.\n"
            "- Cross-Account/Data Leak: N/A — isolated synthetic fixture with zero student data.\n"
            "- Crash/ANR: Pure CLI script test with explicit error handling.\n"
            "- ₹0 Free-Tier Load: Zero D1/Worker calls in local governance test fixture.\n"
            "- Telegram-Native Reuse: N/A — no Android UI or upstream files touched.\n"
            "Selected Cases (10-15 total, unit + integration per affected suite):\n"
            + "\n".join(
                f"- [governance|{'unit' if i < 6 else 'integration'}] PASS test_fake.Fake.test_invented_{i}"
                for i in range(12)
            )
            + "\n"
        )
        msg_path = self._write("proposed-msg.txt", invented_msg)

        # Without --governance-log, local --allow-dirty-head-base MUST FAIL (previously accepted 12 invented IDs!)
        proc_no_log = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", base_sha,
                "--allow-dirty-head-base",
                "--commit-msg-file", str(msg_path),
            ],
            capture_output=True, text=True,
        )
        out = proc_no_log.stdout + proc_no_log.stderr
        self.assertNotEqual(proc_no_log.returncode, 0, out)
        self.assertIn("missing_suite_log", out, f"Expected missing_suite_log rejection when logs omitted; got:\n{out}")

        # With a real governance log missing the invented IDs, MUST FAIL with log_missing_pass
        real_log = self._write("gov_real.log", "\n".join(
            f"test_other_{i} (test_real.Real.test_other_{i}) ... ok" for i in range(12)
        ) + "\n")
        proc_invented = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", base_sha,
                "--allow-dirty-head-base",
                "--commit-msg-file", str(msg_path),
                "--governance-log", str(real_log),
            ],
            capture_output=True, text=True,
        )
        out_inv = proc_invented.stdout + proc_invented.stderr
        self.assertNotEqual(proc_invented.returncode, 0, out_inv)
        self.assertIn("log_missing_pass", out_inv, f"Expected log_missing_pass; got:\n{out_inv}")

        # Missing --commit-msg-file in local --allow-dirty-head-base mode MUST FAIL
        proc_no_msg = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", base_sha,
                "--allow-dirty-head-base",
                "--governance-log", str(real_log),
            ],
            capture_output=True, text=True,
        )
        self.assertNotEqual(proc_no_msg.returncode, 0)
        self.assertIn("missing_proposed_message", proc_no_msg.stdout + proc_no_msg.stderr)

        # --check-suite-log with empty evidence message MUST FAIL
        log_path = self._write("gov.log", "test_invented_0 (test_fake.Fake.test_invented_0) ... ok\n")
        empty_msg = self._write("empty-msg.txt", "\n")
        proc_empty = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--commit-msg-file", str(empty_msg),
                "--check-suite-log", f"governance:{log_path}",
            ],
            capture_output=True, text=True,
        )
        self.assertNotEqual(proc_empty.returncode, 0, proc_empty.stdout + proc_empty.stderr)
        self.assertIn("missing_evidence", proc_empty.stdout + proc_empty.stderr)

        # Valid control: real CLI passes when exact 12 matching PASS IDs are in fresh log
        matching_log = self._write("gov_match.log", "\n".join(
            f"test_invented_{i} (test_fake.Fake.test_invented_{i}) ... ok" for i in range(12)
        ) + "\n")
        proc_ok = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(cli_tmp),
                "--base-sha", base_sha,
                "--allow-dirty-head-base",
                "--commit-msg-file", str(msg_path),
                "--governance-log", str(matching_log),
            ],
            capture_output=True, text=True,
        )
        self.assertEqual(proc_ok.returncode, 0, proc_ok.stdout + proc_ok.stderr)

    # ---- R6: Java lambda identity survives line movement and detects growth/duplicates ----
    def test_r6_gate2_line_movement_and_java_lambda_identity(self):
        java_rel = f"{vr.EVE_UI_REL}/exams/LambdaShift.java"
        body_lines = "\n".join(f"                int v{i} = {i};" for i in range(155))
        code = (
            "package org.telegram.ui.eve.exams;\n"
            "class LambdaShift {\n"
            "    void runTask() {\n"
            "        Runnable r = () -> {\n"
            f"{body_lines}\n"
            "        };\n"
            "    }\n"
            "}\n"
        )
        self._write(java_rel, code)
        d1 = self._run_java([java_rel])
        lam1 = [c for c in d1["files"][0]["callables"] if c["kind"] == "lambda"][0]

        # Insert 3 blank lines above class -> start_line shifts by +3, symbol MUST remain identical (no @line)!
        self._write(java_rel, "\n\n\n" + code)
        d2 = self._run_java([java_rel])
        lam2 = [c for c in d2["files"][0]["callables"] if c["kind"] == "lambda"][0]
        self.assertEqual(lam2["start_line"], lam1["start_line"] + 3)
        self.assertEqual(lam2["lines"], lam1["lines"])
        self.assertEqual(lam2["symbol"], lam1["symbol"], f"Lambda symbol shifted on blank line: {lam1['symbol']} -> {lam2['symbol']}")
        self.assertNotIn("@", lam2["symbol"], f"Lambda symbol still embeds line number: {lam2['symbol']}")

        # Growing lambda body increases line count and fails Gate 2
        grown_code = code.replace("int v0 = 0;", "int v0 = 0;\n                int extra = 99;")
        self._write(java_rel, grown_code)
        d3 = self._run_java([java_rel])
        lam3 = [c for c in d3["files"][0]["callables"] if c["kind"] == "lambda"][0]
        self.assertEqual(lam3["lines"], lam1["lines"] + 1)

        # Two identical-length lambdas inside same method must produce distinct keys (not collapsed!)
        dup_code = (
            "package org.telegram.ui.eve.exams;\n"
            "class LambdaShift {\n"
            "    void runTask() {\n"
            "        Runnable r1 = () -> {\n"
            f"{body_lines}\n"
            "        };\n"
            "        Runnable r2 = () -> {\n"
            f"{body_lines}\n"
            "        };\n"
            "    }\n"
            "}\n"
        )
        self._write(java_rel, dup_code)
        d4 = self._run_java([java_rel])
        lams4 = [c for c in d4["files"][0]["callables"] if c["kind"] == "lambda"]
        self.assertEqual(len(lams4), 2)
        self.assertNotEqual(lams4[0]["symbol"], lams4[1]["symbol"])

    # ---- Regression tests for second-pass review findings (R2, R4, R5, R6) ----
    def test_r2_compare_baselines_rejects_dropped_overflow_and_fixed_term_shift(self):
        from phase1.gates import verify_baseline_matches_measurements

        base = {
            "schema_version": 1,
            "bootstrapped_from_sha": AUDITED_BASE_SHA,
            "gate1_native_thread": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}},
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
                "oversized_files": {},
                "oversized_methods": {},
            },
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "free_tier_ceilings": {"d1_writes_per_day": 100000},
                "migration_hashes": {"0001.sql": "a" * 64},
                "static_failures": {},
                "dynamic_sites": {},
                "spread_bind_sites": {},
                "bind_overflow_families": [
                    {
                        "family": "selected_exam_theme_updates",
                        "sites": [
                            {
                                "site_id": "exams_leaderboard_theme_update",
                                "file": "backend/src/routes/exams.ts",
                                "line": 3449,
                                "fixed_binds": 1,
                                "max_dynamic_items": 200,
                                "max_total_binds": 201,
                            }
                        ],
                    }
                ],
                "write_budgets": {},
            },
        }
        # Dropping bind_overflow_families key must fail compare_baselines
        dropped = copy.deepcopy(base)
        del dropped["gate4_sql_budget"]["bind_overflow_families"]
        self.assertTrue(
            any("bind_overflow_families" in e for e in compare_baselines(base, dropped)),
            "Expected dropping bind_overflow_families to fail compare_baselines",
        )
        # Shifting fixed_binds 1->2 while keeping max_total_binds=201 must fail compare_baselines
        shifted = copy.deepcopy(base)
        s0 = shifted["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]
        s0["fixed_binds"] = 2
        s0["max_dynamic_items"] = 199
        self.assertTrue(
            any("fixed_binds" in e for e in compare_baselines(base, shifted)),
            "Expected fixed_binds increase (1->2, total 201) to fail compare_baselines",
        )
        # Snapshot consistency must also catch fixed_binds / max_dynamic_items drift
        meas = {
            "gate1": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}},
            "gate2": {
                "java_file_count": 0, "ts_file_count": 0,
                "oversized_files": {}, "oversized_methods": {},
                "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
            },
            "gate4": {
                "schema": {"migration_count": 1, "first_migration": "0001.sql", "last_migration": "0001.sql", "tables_count": 0, "indexes_count": 0, "triggers_count": 0, "migration_hashes": {"0001.sql": "a" * 64}},
                "sql_summary": {},
                "static_failures": {},
                "dynamic_sites": {},
                "spread_bind_sites": {},
                "bind_overflow_families": shifted["gate4_sql_budget"]["bind_overflow_families"],
                "free_tier_ceilings": {"d1_writes_per_day": 100000},
                "write_budget": {"scenarios": []},
            },
        }
        m_errs = verify_baseline_matches_measurements(base, meas)
        self.assertTrue(any("fixed_binds" in e for e in m_errs), m_errs)
        self.assertTrue(any("max_dynamic_items" in e for e in m_errs), m_errs)

    def test_r4_r6_java_this_helper_stored_lambda_cast_nio_bg_callback_and_overload_lambdas(self):
        java_rel = f"{vr.EVE_UI_REL}/test/ReviewEdgeCases.java"
        self._write(
            java_rel,
            "package org.telegram.ui.eve.test;\n"
            "import java.io.File;\n"
            "import java.nio.file.Files;\n"
            "import java.nio.file.Path;\n"
            "import android.database.sqlite.SQLiteDatabase;\n"
            "public class ReviewEdgeCases {\n"
            "    private Helper helper;\n"
            "    private SQLiteDatabase db;\n"
            "    public void onResume() {\n"
            "        AndroidUtilities.runOnUIThread(this.helper::loadLater);\n"
            "    }\n"
            "    public void onStart() {\n"
            "        Runnable r = () -> {\n"
            "            AndroidUtilities.runOnUIThread(() -> db.rawQuery(\"SELECT 1\", null));\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(r);\n"
            "    }\n"
            "    public void onClick(Object obj, Path p) throws Exception {\n"
            "        ((File) obj).listFiles();\n"
            "        Files.delete(p);\n"
            "        Files.exists(p);\n"
            "    }\n"
            "    public void bgMethod() {\n"
            "        executor.execute(() -> {\n"
            "            AndroidUtilities.runOnUIThread(() -> queryHelper());\n"
            "        });\n"
            "    }\n"
            "    private void queryHelper() {\n"
            "        db.rawQuery(\"SELECT 2\", null);\n"
            "    }\n"
            "    public void workerOnly() {\n"
            "        Runnable w = () -> db.rawQuery(\"SELECT 3\", null);\n"
            "        executor.execute(w);\n"
            "    }\n"
            "    public void dup(int x) {\n"
            "        Runnable r = () -> {\n"
            "            int a = x + 1;\n"
            "            int b = a + 1;\n"
            "        };\n"
            "    }\n"
            "    public void dup(String s) {\n"
            "        Runnable r = () -> {\n"
            "            int a = s.length();\n"
            "            int b = a + 1;\n"
            "        };\n"
            "    }\n"
            "}\n"
            "class Helper {\n"
            "    private SQLiteDatabase db;\n"
            "    public void loadLater() {\n"
            "        db.rawQuery(\"SELECT 4\", null);\n"
            "    }\n"
            "}\n"
            "class AndroidUtilities { static void runOnUIThread(Runnable r) {} }\n",
        )
        data = self._run_java([java_rel])
        tf = data["thread_findings"]
        self.assertTrue(any("onResume" in f["entry"] and f["op"] == "rawQuery" for f in tf), tf)
        self.assertTrue(any("onStart" in f["entry"] and f["op"] == "rawQuery" for f in tf), tf)
        self.assertTrue(any("onClick" in f["entry"] and f["op"] == "listFiles" for f in tf), tf)
        self.assertTrue(any("onClick" in f["entry"] and f["op"] == "delete" for f in tf), tf)
        self.assertTrue(any("onClick" in f["entry"] and f["op"] == "exists" for f in tf), tf)
        self.assertTrue(any("queryHelper" in f["entry"] and f["op"] == "rawQuery" for f in tf), tf)
        # Worker-only stored runnable must NOT be flagged
        self.assertFalse(any("workerOnly" in f["entry"] for f in tf), tf)
        # Overloaded methods dup(int) and dup(String) must produce distinct lambda keys
        dup_lams = [c["symbol"] for c in data["files"][0]["callables"] if "dup" in c["symbol"] and c["kind"] == "lambda"]
        self.assertEqual(len(dup_lams), 2, dup_lams)
        self.assertNotEqual(dup_lams[0], dup_lams[1], dup_lams)

    def test_r5_verify_suite_log_rejects_failed_undeclared_suite_log(self):
        ev = f"Base-SHA: {'a' * 40}\nAffected-Suites: governance\nSelected Cases:\n- [governance|unit] PASS test_a.T.t\n"
        failed_android = "FooTest > testBar FAILED\n"
        errs = verify_suite_log_against_evidence("android", ev, failed_android)
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

    def test_r2_gate3_android_gradle_tasks_vs_test_outcomes_unit(self):
        ev = (
            f"Base-SHA: {'a' * 40}\n"
            "Affected-Suites: android\n"
            "Sources:\n"
            "- android: android/TMessagesProj/build.gradle:1\n"
            "Selected Cases:\n"
            "- [android|unit] PASS EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles\n"
            "- [android|integration] PASS EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay\n"
        )
        base_pass_tests = (
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles PASSED\n"
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay PASSED\n"
        )
        raw_ok = (
            "> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :media-lib-exoplayer:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :TMessagesProj:preBuild UP-TO-DATE\n"
            "> Task :TMessagesProj:compileDebugUnitTestKotlin NO-SOURCE\n"
            "> Task :TMessagesProj:processDebugResources FROM-CACHE\n"
            "> Task :TMessagesProj:testDebugUnitTest\n"
            f"{base_pass_tests}"
            "BUILD SUCCESSFUL in 42s\n"
            "14 actionable tasks: 10 executed, 2 up-to-date, 2 skipped\n"
        )
        # 1. Legitimate skipped configuration tasks + all passing tests + BUILD SUCCESSFUL -> PASS
        self.assertEqual(verify_suite_log_against_evidence("android", ev, raw_ok), [])

        # 2. Combined skipped configuration tasks + one actual SKIPPED test -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace(base_pass_tests, base_pass_tests + "SomeTest > skippedCase SKIPPED\n")
        )
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

        # 3. Actual FAILED test -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace(base_pass_tests, base_pass_tests + "SomeTest > failedCase FAILED\n")
        )
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

        # 4. Actual IGNORED test -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace(base_pass_tests, base_pass_tests + "SomeTest > ignoredCase IGNORED\n")
        )
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

        # 5. Parameterized test SKIPPED -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace(base_pass_tests, base_pass_tests + "SomeTest > paramCase(String)[0] SKIPPED\n")
        )
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

        # 6. BUILD FAILED even with passing test lines -> REJECT
        errs = verify_suite_log_against_evidence("android", ev, raw_ok.replace("BUILD SUCCESSFUL in 42s", "BUILD FAILED in 42s"))
        self.assertTrue(any("suite_log_build_failed" in e for e in errs), errs)

        # 7. Failed Gradle task -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace("> Task :TMessagesProj:testDebugUnitTest\n", "> Task :TMessagesProj:testDebugUnitTest FAILED\n")
        )
        self.assertTrue(any("suite_log_task_failed" in e for e in errs), errs)

        # 8. Skipped/NO-SOURCE test execution task -> REJECT
        for st in ("SKIPPED", "NO-SOURCE"):
            errs = verify_suite_log_against_evidence(
                "android", ev, raw_ok.replace("> Task :TMessagesProj:testDebugUnitTest\n", f"> Task :TMessagesProj:testDebugUnitTest {st}\n")
            )
            self.assertTrue(any("suite_log_test_task_skipped" in e for e in errs), (st, errs))
        for task_leaf in ("test-debug", "unitTestAll", "androidTestDebug"):
            errs = verify_suite_log_against_evidence(
                "android",
                ev,
                raw_ok.replace(
                    "> Task :TMessagesProj:preBuild UP-TO-DATE\n",
                    f"> Task :TMessagesProj:{task_leaf} SKIPPED\n",
                ),
            )
            self.assertTrue(any("suite_log_test_task_skipped" in e for e in errs), (task_leaf, errs))

        # 8b. Legitimate config task containing 'UnitTest' + zero-failure summary -> PASS
        raw_zero_summary = raw_ok.replace(
            "> Task :TMessagesProj:preBuild UP-TO-DATE\n",
            "> Task :TMessagesProj:generateDebugUnitTestConfig SKIPPED\n",
        ) + "483 tests completed, 0 failed, 0 skipped\n"
        self.assertEqual(verify_suite_log_against_evidence("android", ev, raw_zero_summary), [])

        # 9. Non-pass test summary line -> REJECT (failed, skipped, error, leading-zero)
        for bad_summary in (
            "483 tests completed, 1 skipped\n",
            "483 tests completed, 1 error\n",
            "483 tests completed, 01 failed\n",
        ):
            errs = verify_suite_log_against_evidence("android", ev, raw_ok + bad_summary)
            self.assertTrue(any("suite_log_summary_non_pass" in e for e in errs), (bad_summary, errs))

        # 10. Truncated Gradle log missing BUILD SUCCESSFUL -> REJECT
        errs = verify_suite_log_against_evidence("android", ev, raw_ok.replace("BUILD SUCCESSFUL in 42s\n", ""))
        self.assertTrue(any("suite_log_incomplete_build" in e for e in errs), errs)

        # 11. Indented spoofed '> Task :... SKIPPED' line must NOT be excused as a Gradle task -> REJECT
        errs = verify_suite_log_against_evidence(
            "android", ev, raw_ok.replace(base_pass_tests, base_pass_tests + "    > Task :fake:checkErrors SKIPPED\n")
        )
        self.assertTrue(any("suite_log_non_pass" in e for e in errs), errs)

        # 12. Only skipped config tasks with zero parsed tests -> REJECT
        no_tests_log = (
            "> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :media-lib-exoplayer:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "BUILD SUCCESSFUL in 3s\n"
        )
        errs = verify_suite_log_against_evidence("android", ev, no_tests_log)
        self.assertTrue(any("unparseable_suite_log" in e for e in errs), errs)

        # 13. Empty log -> REJECT
        errs = verify_suite_log_against_evidence("android", ev, "   \n")
        self.assertTrue(any("empty_suite_log" in e for e in errs), errs)

    def test_r2_gate3_android_check_suite_log_cli_integration(self):
        ev = (
            f"Base-SHA: {'a' * 40}\n"
            "Affected-Suites: android\n"
            "Sources:\n"
            "- android: android/TMessagesProj/build.gradle:1\n"
            "Selected Cases:\n"
            "- [android|unit] PASS EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles\n"
            "- [android|integration] PASS EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay\n"
        )
        msg_path = self._write("android-msg.txt", ev)
        good_log = self._write(
            "android-good.log",
            "> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :media-lib-exoplayer:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :TMessagesProj:testDebugUnitTest\n"
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles PASSED\n"
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay PASSED\n"
            "BUILD SUCCESSFUL in 42s\n",
        )
        bad_log = self._write(
            "android-bad.log",
            "> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED\n"
            "> Task :TMessagesProj:testDebugUnitTest\n"
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles PASSED\n"
            "org.telegram.ui.eve.exams.EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay SKIPPED\n"
            "BUILD SUCCESSFUL in 42s\n",
        )
        proc_ok = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(self.root),
                "--commit-msg-file", str(msg_path),
                "--check-suite-log", f"android:{good_log}",
            ],
            capture_output=True, text=True,
        )
        self.assertEqual(proc_ok.returncode, 0, proc_ok.stdout + proc_ok.stderr)

        proc_bad = subprocess.run(
            [
                sys.executable, str(SCRIPTS_DIR / "verify_phase1.py"),
                "--repo-root", str(self.root),
                "--commit-msg-file", str(msg_path),
                "--check-suite-log", f"android:{bad_log}",
            ],
            capture_output=True, text=True,
        )
        self.assertNotEqual(proc_bad.returncode, 0, proc_bad.stdout + proc_bad.stderr)
        self.assertIn("suite_log_non_pass", proc_bad.stdout + proc_bad.stderr)

    # ---- R4: Unresolved-bound fail-closed, composition shifts, debt reintroduction & malformed baselines ----
    def test_r4_unresolved_bound_composition_and_reintroduction_regressions(self):
        from phase1.gates import (
            _unresolved_site_key,
            evaluate_gate4,
            validate_baseline_schema,
            verify_baseline_matches_measurements,
        )

        frozen_unres_hit = {
            "family": "unfrozen_spread_site",
            "site_id": "backend/src/routes/legacy.ts:10",
            "file": "backend/src/routes/legacy.ts",
            "line": 10,
            "symbol": "legacyFn",
            "enclosing_callable": "legacyFn",
            "fixed_bind_args": 0,
            "spread_bind_args": 1,
            "live_min_dynamic_items": 1,
            "expr_hash": "1111111111111111",
            "raw_bind_text": "...legacyIds",
            "logic_hash": "a" * 32,
            "deps_hash": "b" * 32,
            "reason": "param:legacyIds",
        }
        frozen_unres_key = _unresolved_site_key(frozen_unres_hit)

        base = {
            "schema_version": 1,
            "bootstrapped_from_sha": AUDITED_BASE_SHA,
            "gate1_native_thread": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}},
            "gate2_size_ratchet": {
                "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
                "oversized_files": {},
                "oversized_methods": {},
            },
            "gate4_sql_budget": {
                "d1_max_binds": 100,
                "free_tier_ceilings": {"d1_writes_per_day": 100000},
                "migration_hashes": {"0001.sql": "a" * 64},
                "static_failures": {},
                "dynamic_sites": {},
                "spread_bind_sites": {"backend/src/routes/legacy.ts|legacyFn|fixed=0|spread=1": 1},
                "unresolved_spread_sites": {frozen_unres_key: 1},
                "bind_overflow_families": [
                    {
                        "family": "broadcast_reactions_read",
                        "sites": [
                            {
                                "site_id": "broadcasts_load_reactions_my_select",
                                "file": "backend/src/routes/broadcasts.ts",
                                "line": 65,
                                "fixed_binds": 1,
                                "max_dynamic_items": 100,
                                "max_total_binds": 101,
                            }
                        ],
                    }
                ],
                "write_budgets": {},
            },
        }

        def make_meas(unresolved_hits=None, fam_sites=None, spread_over=None):
            return {
                "gate1": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}},
                "gate2": {
                    "java_file_count": 0, "ts_file_count": 0,
                    "oversized_files": {}, "oversized_methods": {},
                    "ceilings": {"file_max_bytes": FILE_MAX_BYTES, "file_max_lines": FILE_MAX_LINES, "method_max_lines": METHOD_MAX_LINES},
                },
                "gate4": {
                    "schema": {
                        "continuity_gaps": [], "integrity_ok": True, "fk_violations": 0,
                        "migration_count": 1, "first_migration": "0001.sql", "last_migration": "0001.sql",
                        "tables_count": 0, "indexes_count": 0, "triggers_count": 0,
                        "migration_hashes": {"0001.sql": "a" * 64},
                    },
                    "sql_summary": {},
                    "static_failures": {},
                    "dynamic_sites": {},
                    "static_over_limit": [],
                    "fixed_over_limit": [],
                    "spread_over_limit": spread_over or [],
                    "placeholder_errors": [],
                    "unresolved_bind_sites": list(unresolved_hits if unresolved_hits is not None else [frozen_unres_hit]),
                    "spread_bind_sites": {"backend/src/routes/legacy.ts|legacyFn|fixed=0|spread=1": 1},
                    "bind_overflow_families": [
                        {
                            "family": "broadcast_reactions_read",
                            "sites": list(fam_sites if fam_sites is not None else [
                                {
                                    "site_id": "broadcasts_load_reactions_my_select",
                                    "file": "backend/src/routes/broadcasts.ts",
                                    "line": 65,
                                    "fixed_binds": 1,
                                    "max_dynamic_items": 100,
                                    "live_fixed_binds": 1,
                                    "live_max_dynamic_items": 100,
                                    "max_total_binds": 101,
                                }
                            ]),
                        }
                    ],
                    "free_tier_ceilings": {"d1_writes_per_day": 100000},
                    "write_budget": {"scenarios": []},
                },
            }

        # Exact match passes
        self.assertEqual(evaluate_gate4(make_meas(), base), [])
        self.assertEqual(verify_baseline_matches_measurements(base, make_meas()), [])

        # 1. Proven maximum 100 becoming unknown -> MUST FAIL
        new_unres = dict(frozen_unres_hit, site_id="backend/src/routes/bounded.ts:20", file="backend/src/routes/bounded.ts", enclosing_callable="boundedFn", expr_hash="2222222222222222", raw_bind_text="...ids", reason="unresolved_push(param:extra)")
        errs_unknown = evaluate_gate4(make_meas(unresolved_hits=[frozen_unres_hit, new_unres]), base)
        self.assertTrue(any("d1_unresolved_bind_limit" in e for e in errs_unknown), errs_unknown)

        # 2. Existing unresolved site changing its expression or logic/deps hash -> MUST FAIL
        for field, val in [
            ("raw_bind_text", "...legacyIds, ...extra"),
            ("expr_hash", "9999999999999999"),
            ("logic_hash", "c" * 32),
            ("deps_hash", "d" * 32),
            ("reason", "unresolved_loop_mutation"),
        ]:
            changed = dict(frozen_unres_hit, **{field: val})
            errs_chg = evaluate_gate4(make_meas(unresolved_hits=[changed]), base)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in errs_chg), f"{field}: {errs_chg}")

        # 2b. Missing logic_hash or deps_hash MUST fail closed unconditionally
        for field in ("logic_hash", "deps_hash"):
            missing = dict(frozen_unres_hit)
            del missing[field]
            errs_miss = evaluate_gate4(make_meas(unresolved_hits=[missing]), base)
            self.assertTrue(any(f"missing {field}" in e for e in errs_miss), f"missing {field}: {errs_miss}")

        # 2c. Proven lower bound > 100 even when another term is unknown -> MUST FAIL even if key matches!
        lb_unres = dict(frozen_unres_hit, fixed_bind_args=0, live_min_dynamic_items=102)
        lb_base = copy.deepcopy(base)
        lb_base["gate4_sql_budget"]["unresolved_spread_sites"] = {_unresolved_site_key(lb_unres): 1}
        errs_lb_unres = evaluate_gate4(make_meas(unresolved_hits=[lb_unres]), lb_base)
        self.assertTrue(any("proven lower bound" in e and "102 > 100" in e for e in errs_lb_unres), errs_lb_unres)

        errs_lb_spread = evaluate_gate4(
            make_meas(
                spread_over=[{
                    "file": "backend/src/routes/legacy.ts",
                    "line": 10,
                    "symbol": "legacyFn",
                    "fixed_bind_args": 2,
                    "live_min_dynamic_items": 99,
                    "live_max_dynamic_items": None,
                    "min_total_binds": 101,
                    "max_total_binds": None,
                    "lower_bound_overflow": True,
                    "bound_evidence": "unresolved_push(param:extra)",
                }]
            ),
            base,
        )
        self.assertTrue(any("proven lower bound" in e and "101 > 100" in e for e in errs_lb_spread), errs_lb_spread)

        # 2d. Tampering with baseline key by dropping logic=/deps= fails compare_baselines
        tampered_unres = copy.deepcopy(base)
        old_style_key = frozen_unres_key.replace(f"|logic={'a' * 32}|deps={'b' * 32}", "")
        tampered_unres["gate4_sql_budget"]["unresolved_spread_sites"] = {old_style_key: 1}
        self.assertTrue(any("unresolved_spread_sites" in e for e in compare_baselines(base, tampered_unres)))

        # 3. Duplicating an existing unresolved site (count 1 -> 2) -> MUST FAIL
        dup_hit = dict(frozen_unres_hit, line=55)
        errs_dup = evaluate_gate4(make_meas(unresolved_hits=[frozen_unres_hit, dup_hit]), base)
        self.assertTrue(any("d1_unresolved_bind_limit" in e for e in errs_dup), errs_dup)

        # 4. Safe resolution of an unresolved site (1 -> 0) passes evaluate_gate4, but phantom allowance fails snapshot check
        self.assertEqual(evaluate_gate4(make_meas(unresolved_hits=[]), base), [])
        self.assertTrue(any("phantom allowance" in e for e in verify_baseline_matches_measurements(base, make_meas(unresolved_hits=[]))))

        # 5. Frozen overflow site becoming unresolved even with unresolved_spread_sites present -> MUST FAIL unconditionally
        fam_unres_hit = {
            "family": "broadcast_reactions_read",
            "site_id": "broadcasts_load_reactions_my_select",
            "file": "backend/src/routes/broadcasts.ts",
            "line": 65,
            "reason": "unresolved_dynamic_bound",
        }
        errs_fam_unres = evaluate_gate4(make_meas(unresolved_hits=[frozen_unres_hit, fam_unres_hit]), base)
        self.assertTrue(any("broadcast_reactions_read" in e for e in errs_fam_unres), errs_fam_unres)

        # 6. Existing 101-bind site growing to 102 -> MUST FAIL
        errs_102 = evaluate_gate4(make_meas(fam_sites=[{
            "site_id": "broadcasts_load_reactions_my_select",
            "file": "backend/src/routes/broadcasts.ts",
            "line": 65, "fixed_binds": 1, "max_dynamic_items": 101,
            "live_fixed_binds": 1, "live_max_dynamic_items": 101, "max_total_binds": 102,
        }]), base)
        self.assertTrue(any("bind_overflow_growth" in e for e in errs_102), errs_102)

        # 7. Existing 101-bind site shrinking to 100 -> MUST PASS (safe reduction)
        self.assertEqual(evaluate_gate4(make_meas(fam_sites=[{
            "site_id": "broadcasts_load_reactions_my_select",
            "file": "backend/src/routes/broadcasts.ts",
            "line": 65, "fixed_binds": 1, "max_dynamic_items": 99,
            "live_fixed_binds": 1, "live_max_dynamic_items": 99, "max_total_binds": 100,
        }]), base), [])

        # 8. Fixed/dynamic composition shift keeping total=101 -> MUST FAIL
        errs_shift_up_fixed = evaluate_gate4(make_meas(fam_sites=[{
            "site_id": "broadcasts_load_reactions_my_select",
            "file": "backend/src/routes/broadcasts.ts",
            "line": 65, "fixed_binds": 2, "max_dynamic_items": 99,
            "live_fixed_binds": 2, "live_max_dynamic_items": 99, "max_total_binds": 101,
        }]), base)
        self.assertTrue(any("bind_overflow_composition_shift" in e and "fixed_binds" in e for e in errs_shift_up_fixed), errs_shift_up_fixed)

        errs_shift_up_dyn = evaluate_gate4(make_meas(fam_sites=[{
            "site_id": "broadcasts_load_reactions_my_select",
            "file": "backend/src/routes/broadcasts.ts",
            "line": 65, "fixed_binds": 0, "max_dynamic_items": 101,
            "live_fixed_binds": 0, "live_max_dynamic_items": 101, "max_total_binds": 101,
        }]), base)
        self.assertTrue(any("bind_overflow_composition_shift" in e and "max_dynamic_items" in e for e in errs_shift_up_dyn), errs_shift_up_dyn)

        # 9. Removal followed by reintroduction of resolved debt -> MUST FAIL
        resolved_base = copy.deepcopy(base)
        resolved_base["gate4_sql_budget"]["bind_overflow_families"] = []
        errs_reintro_fam = evaluate_gate4(make_meas(), resolved_base)
        self.assertTrue(any("new_bind_overflow_family" in e for e in errs_reintro_fam), errs_reintro_fam)
        errs_reintro_spread = evaluate_gate4(
            make_meas(spread_over=[{
                "file": "backend/src/routes/broadcasts.ts", "line": 65, "symbol": "loadBroadcastReactionsMap",
                "fixed_bind_args": 1, "live_max_dynamic_items": 100, "max_total_binds": 101, "bound_evidence": "reintroduced",
            }]),
            resolved_base,
        )
        self.assertTrue(any("d1_spread_bind_limit" in e for e in errs_reintro_spread), errs_reintro_spread)

        # 10. Baseline inflation and malformed baseline data for unresolved_spread_sites & bind_overflow_families
        rm_unres = copy.deepcopy(base)
        del rm_unres["gate4_sql_budget"]["unresolved_spread_sites"]
        self.assertTrue(any("unresolved_spread_sites" in e for e in compare_baselines(base, rm_unres)))

        inf_unres = copy.deepcopy(base)
        inf_unres["gate4_sql_budget"]["unresolved_spread_sites"][frozen_unres_key] = 2
        self.assertTrue(any("unresolved_spread_sites" in e for e in compare_baselines(base, inf_unres)))

        add_unres = copy.deepcopy(base)
        add_unres["gate4_sql_budget"]["unresolved_spread_sites"]["new.ts|fn|fixed=0|spread=1|expr=x|bind=y|reason=z"] = 1
        self.assertTrue(any("unresolved_spread_sites" in e for e in compare_baselines(base, add_unres)))

        # Adding unresolved_spread_sites where none existed previously
        no_unres_prev = copy.deepcopy(base)
        del no_unres_prev["gate4_sql_budget"]["unresolved_spread_sites"]
        self.assertTrue(any("unresolved_spread_sites" in e for e in compare_baselines(no_unres_prev, base)))
        # And evaluate_gate4 without unresolved_spread_sites in baseline fails closed on any unresolved hit
        self.assertTrue(any("d1_unresolved_bind_limit" in e for e in evaluate_gate4(make_meas(), no_unres_prev)))

        # Flipping max_dynamic_items from int to None or deleting it must fail compare_baselines
        null_dyn = copy.deepcopy(base)
        null_dyn["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["max_dynamic_items"] = None
        self.assertTrue(any("max_dynamic_items" in e for e in compare_baselines(base, null_dyn)))
        del_fixed = copy.deepcopy(base)
        del del_fixed["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["fixed_binds"]
        self.assertTrue(any("fixed_binds" in e for e in compare_baselines(base, del_fixed)))

        # Malformed schemas rejected safely without exceptions
        for mutate_name, mutate_fn in [
            ("unres_list", lambda b: b["gate4_sql_budget"].__setitem__("unresolved_spread_sites", [])),
            ("unres_bool", lambda b: b["gate4_sql_budget"]["unresolved_spread_sites"].__setitem__(frozen_unres_key, True)),
            ("unres_neg", lambda b: b["gate4_sql_budget"]["unresolved_spread_sites"].__setitem__(frozen_unres_key, -1)),
            ("unres_empty_key", lambda b: b["gate4_sql_budget"]["unresolved_spread_sites"].__setitem__("", 1)),
            ("unres_float", lambda b: b["gate4_sql_budget"]["unresolved_spread_sites"].__setitem__(frozen_unres_key, 1.5)),
            ("bad_enclosing", lambda b: b["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0].__setitem__("enclosing_callable", "")),
            ("bad_bind_sum", lambda b: b["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0].__setitem__("fixed_binds", 50)),
        ]:
            bad_b = copy.deepcopy(base)
            mutate_fn(bad_b)
            self.assertTrue(len(validate_baseline_schema(bad_b)) > 0, f"Expected schema error for {mutate_name}")

        # 11. verify_baseline_matches_measurements fails when unresolved_spread_sites omitted while unresolved hits exist
        self.assertTrue(
            any("unresolved_spread_sites" in e for e in verify_baseline_matches_measurements(no_unres_prev, make_meas())),
            "Expected snapshot mismatch when unresolved_spread_sites omitted with active unresolved sites",
        )
        # And when a non-unfrozen_spread_site unresolved hit exists
        self.assertTrue(
            any("non-historical unresolved" in e for e in verify_baseline_matches_measurements(base, make_meas(unresolved_hits=[frozen_unres_hit, fam_unres_hit]))),
            "Expected snapshot error for non-historical unresolved site",
        )

        # 12. compare_baselines rejects dropping or changing enclosing_callable on a frozen overflow site
        ec_base = copy.deepcopy(base)
        ec_base["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["enclosing_callable"] = "loadBroadcastReactionsMap"
        ec_dropped = copy.deepcopy(ec_base)
        del ec_dropped["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["enclosing_callable"]
        self.assertTrue(any("enclosing_callable" in e for e in compare_baselines(ec_base, ec_dropped)))
        ec_changed = copy.deepcopy(ec_base)
        ec_changed["gate4_sql_budget"]["bind_overflow_families"][0]["sites"][0]["enclosing_callable"] = "otherFn"
        self.assertTrue(any("enclosing_callable" in e for e in compare_baselines(ec_base, ec_changed)))

        # 13. evaluate_gate4 fails closed when candidate overflow site supplies invalid/null/negative fixed_binds or max_dynamic_items
        for bad_k, bad_v in [("live_fixed_binds", None), ("live_fixed_binds", -1), ("live_max_dynamic_items", None), ("live_max_dynamic_items", -5)]:
            site = {
                "site_id": "broadcasts_load_reactions_my_select",
                "file": "backend/src/routes/broadcasts.ts",
                "line": 65, "fixed_binds": 1, "max_dynamic_items": 100,
                "live_fixed_binds": 1, "live_max_dynamic_items": 100, "max_total_binds": 101,
            }
            site[bad_k] = bad_v
            errs_bad_comp = evaluate_gate4(make_meas(fam_sites=[site]), base)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in errs_bad_comp), f"{bad_k}={bad_v}: {errs_bad_comp}")


    def test_r5_unresolved_site_logic_deps_and_103_bind_regressions(self):
        """End-to-end Gate 4 regression for buildReportStatusUpdate INIT_103, APPEND_103, helpers, callers & whitespace."""
        from phase1.gates import _unresolved_site_key, evaluate_gate4

        repo_root = Path(__file__).resolve().parents[2]
        backend_dir = repo_root / "backend"
        if not (backend_dir / "node_modules").exists():
            self.fail("backend/node_modules missing; cannot run end-to-end Gate 4 regression")

        baseline = json.loads((repo_root / ".github" / "phase1_baseline.json").read_text(encoding="utf-8"))
        b4 = baseline["gate4_sql_budget"]

        def build_isolated_repo(tmp_dir: Path, overrides: dict):
            dst_src = tmp_dir / "backend" / "src"
            for src_file in (repo_root / "backend" / "src").rglob("*"):
                rel = src_file.relative_to(repo_root)
                dst = tmp_dir / rel
                if src_file.is_dir():
                    dst.mkdir(parents=True, exist_ok=True)
                else:
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    rel_posix = rel.as_posix()
                    if rel_posix in overrides:
                        dst.write_text(overrides[rel_posix], encoding="utf-8")
                    else:
                        os.symlink(src_file, dst)
            return tmp_dir

        def run_gate4_on_repo(target_root: Path):
            node_code = f"""
import {{ scanBackendSources }} from {json.dumps(str(backend_dir / "test" / "support" / "phase1SourceGates.mjs"))};
import {{ evaluateBindLimits }} from {json.dumps(str(backend_dir / "test" / "support" / "phase1D1Gate.mjs"))};
const scan = scanBackendSources({json.dumps(str(target_root))});
const bind = evaluateBindLimits(scan);
console.log(JSON.stringify({{
  static_over_limit: bind.static_over_limit,
  fixed_over_limit: bind.fixed_over_limit,
  spread_over_limit: bind.spread_over_limit,
  placeholder_errors: bind.placeholder_errors,
  unresolved_bind_sites: bind.unresolved_bind_sites,
  spread_bind_sites: bind.spread_bind_sites,
  bind_overflow_families: bind.bind_overflow_families,
}}));
"""
            proc = subprocess.run(
                ["node", "--import", "tsx", "--input-type=module", "-e", node_code],
                cwd=str(backend_dir),
                capture_output=True,
                text=True,
                timeout=120,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            bind = json.loads(proc.stdout)
            from phase1.common import build_counter_map
            spread_key = lambda s: f"{s['file']}|{s['symbol']}|fixed={s['fixed_bind_args']}|spread={s['spread_bind_args']}"
            meas = {
                "gate1": {"kotlin_app_files": [], "thread_findings": {}, "primitive_findings": {}},
                "gate2": {
                    "java_file_count": 0, "ts_file_count": 0,
                    "oversized_files": {}, "oversized_methods": {},
                    "ceilings": baseline["gate2_size_ratchet"]["ceilings"],
                },
                "gate4": {
                    "schema": {"continuity_gaps": [], "integrity_ok": True, "fk_violations": 0, "migration_hashes": b4["migration_hashes"]},
                    "sql_summary": b4["sql_summary"],
                    "static_failures": b4["static_failures"],
                    "dynamic_sites": b4["dynamic_sites"],
                    "static_over_limit": bind["static_over_limit"],
                    "fixed_over_limit": bind["fixed_over_limit"],
                    "spread_over_limit": bind["spread_over_limit"],
                    "placeholder_errors": bind["placeholder_errors"],
                    "unresolved_bind_sites": bind["unresolved_bind_sites"],
                    "spread_bind_sites": build_counter_map(bind["spread_bind_sites"], spread_key),
                    "bind_overflow_families": bind["bind_overflow_families"],
                    "free_tier_ceilings": b4["free_tier_ceilings"],
                    "write_budget": {"scenarios": [dict(v, scenario=k) for k, v in b4["write_budgets"].items()]},
                },
            }
            return bind, evaluate_gate4(meas, baseline)

        mcp_rel = "backend/src/mcp/eveMcpService.ts"
        mcp_src = (repo_root / mcp_rel).read_text(encoding="utf-8")
        bp_rel = "backend/src/services/examGenerationBlueprint.ts"
        bp_src = (repo_root / bp_rel).read_text(encoding="utf-8")
        handler_rel = "backend/src/mcp/mcpHandler.ts"
        handler_src = (repo_root / handler_rel).read_text(encoding="utf-8")

        extra_sets = ", ".join(f'"col_{i} = ?"' for i in range(1, 102))
        extra_vals = ", ".join(f'"v_{i}"' for i in range(1, 102))
        init_103 = mcp_src.replace(
            '    const sets = ["status = ?"];\n    const binds: Array<string | number> = [targetStatus];',
            f'    const sets = ["status = ?", {extra_sets}];\n    const binds: Array<string | number> = [targetStatus, {extra_vals}];',
            1,
        )
        self.assertNotEqual(init_103, mcp_src)

        append_lines = "\n".join(f'    sets.push("col_{i} = ?");\n    binds.push("v_{i}");' for i in range(1, 102))
        append_103 = mcp_src.replace(
            "    binds.push(...whereBinds);",
            append_lines + "\n    binds.push(...whereBinds);",
            1,
        )
        self.assertNotEqual(append_103, mcp_src)

        small_mut = mcp_src.replace(
            '    const sets = ["status = ?"];\n    const binds: Array<string | number> = [targetStatus];',
            '    const sets = ["status = ?", "extra_a = ?", "extra_b = ?"];\n    const binds: Array<string | number> = [targetStatus, "a", "b"];',
            1,
        )
        self.assertNotEqual(small_mut, mcp_src)

        caller_mut = mcp_src.replace(
            'reportCols.has("report_cycle_id") ? [questionId, reportType, reportCycleId] : [questionId];',
            'reportCols.has("report_cycle_id") ? [questionId, reportType, reportCycleId, "extra"] : [questionId, "extra"];',
            1,
        )
        self.assertNotEqual(caller_mut, mcp_src)

        ws_shift = mcp_src.replace(
            "  const buildReportStatusUpdate = (",
            "\n\n  // Whitespace & line-shift stability control\n  const buildReportStatusUpdate = (",
            1,
        )
        self.assertNotEqual(ws_shift, mcp_src)

        helper_mut = bp_src.replace(
            "  const clauses: string[] = [];\n  const bindings: Array<string | number> = [];",
            '  const clauses: string[] = ["1 = 1"];\n  const bindings: Array<string | number> = ["changed"];',
            1,
        )
        self.assertNotEqual(helper_mut, bp_src)

        cross_caller_semantic = handler_src.replace(
            "await resolveReportForMcp(",
            "await (true ? resolveReportForMcp : resolveReportForMcp)(",
            1,
        )
        self.assertNotEqual(cross_caller_semantic, handler_src)

        # 0. Control: unchanged base passes all 38 retained unresolved entries (POST /bulk-status legitimately resolved <= 100)
        base_bind, base_errs = run_gate4_on_repo(repo_root)
        self.assertEqual(base_errs, [])
        self.assertEqual(len(base_bind["unresolved_bind_sites"]), 38)
        base_target = next(
            u for u in base_bind["unresolved_bind_sites"]
            if u.get("enclosing_callable") == "resolveReportForMcp#buildReportStatusUpdate"
        )

        with tempfile.TemporaryDirectory(prefix="eve_r5_gate4_") as td:
            td_path = Path(td)
            # 1. INIT_103 -> rejected by BOTH proven lower bound AND logic_hash mismatch
            r_init = build_isolated_repo(td_path / "init_103", {mcp_rel: init_103})
            b_init, e_init = run_gate4_on_repo(r_init)
            self.assertTrue(any("d1_spread_bind_limit" in e and "proven lower bound" in e and "102 > 100" in e for e in e_init), e_init)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_init), e_init)
            t_init = next(u for u in b_init["unresolved_bind_sites"] if u.get("enclosing_callable") == "resolveReportForMcp#buildReportStatusUpdate")
            self.assertNotEqual(t_init["logic_hash"], base_target["logic_hash"])
            self.assertEqual(t_init["live_min_dynamic_items"], 102)

            # 2. APPEND_103 -> rejected by BOTH proven lower bound AND logic_hash mismatch
            r_app = build_isolated_repo(td_path / "append_103", {mcp_rel: append_103})
            b_app, e_app = run_gate4_on_repo(r_app)
            self.assertTrue(any("d1_spread_bind_limit" in e and "proven lower bound" in e and "102 > 100" in e for e in e_app), e_app)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_app), e_app)
            t_app = next(u for u in b_app["unresolved_bind_sites"] if u.get("enclosing_callable") == "resolveReportForMcp#buildReportStatusUpdate")
            self.assertNotEqual(t_app["logic_hash"], base_target["logic_hash"])
            self.assertEqual(t_app["live_min_dynamic_items"], 102)

            # 3. Small mutation (+2 cols, total 4 binds) -> still rejected by logic_hash mismatch
            r_small = build_isolated_repo(td_path / "small", {mcp_rel: small_mut})
            _, e_small = run_gate4_on_repo(r_small)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_small), e_small)

            # 4. Same-file caller mutation (groupWhereBinds) -> rejected by logic_hash mismatch
            r_caller = build_isolated_repo(td_path / "caller", {mcp_rel: caller_mut})
            _, e_caller = run_gate4_on_repo(r_caller)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_caller), e_caller)

            # 5. Cross-file imported helper mutation (buildAtomicEvidenceGuardSql) -> rejected by deps_hash mismatch
            r_helper = build_isolated_repo(td_path / "helper", {bp_rel: helper_mut})
            _, e_helper = run_gate4_on_repo(r_helper)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_helper), e_helper)

            # 6. Cross-file caller mutation (mcpHandler.ts calling resolveReportForMcp) -> rejected by deps_hash mismatch
            r_xcaller = build_isolated_repo(td_path / "xcaller", {handler_rel: cross_caller_semantic})
            _, e_xcaller = run_gate4_on_repo(r_xcaller)
            self.assertTrue(any("d1_unresolved_bind_limit" in e for e in e_xcaller), e_xcaller)

            # 7. Whitespace/comment/line-shift control -> PASSES with identical logic_hash & deps_hash
            r_ws = build_isolated_repo(td_path / "ws_shift", {mcp_rel: ws_shift})
            b_ws, e_ws = run_gate4_on_repo(r_ws)
            self.assertEqual(e_ws, [])
            t_ws = next(u for u in b_ws["unresolved_bind_sites"] if u.get("enclosing_callable") == "resolveReportForMcp#buildReportStatusUpdate")
            self.assertEqual(t_ws["logic_hash"], base_target["logic_hash"])
            self.assertEqual(t_ws["deps_hash"], base_target["deps_hash"])
            self.assertEqual(_unresolved_site_key(t_ws), _unresolved_site_key(base_target))

            # 8. Barrel re-export caller mutation on an isolated synthetic repo -> deps_hash MUST change
            def run_synth(tag: str, overrides: dict):
                s_root = build_isolated_repo(td_path / tag, {})
                for rel_posix, content in overrides.items():
                    dst = s_root / rel_posix
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_text(content, encoding="utf-8")
                node_s = f"""
import {{ scanBackendSources }} from {json.dumps(str(backend_dir / "test" / "support" / "phase1SourceGates.mjs"))};
const scan = scanBackendSources({json.dumps(str(s_root))});
const hit = scan.prepare_sites.find((x) => x.file === "backend/src/__r5_target.ts" && x.has_spread && x.live_max_dynamic_items === null);
console.log(JSON.stringify(hit ? {{ logic: hit.logic_hash, deps: hit.deps_hash }} : null));
"""
                p = subprocess.run(
                    ["node", "--import", "tsx", "--input-type=module", "-e", node_s],
                    cwd=str(backend_dir), capture_output=True, text=True, timeout=120,
                )
                self.assertEqual(p.returncode, 0, p.stderr)
                return json.loads(p.stdout)

            syn_base = run_synth("syn_base", {
                "backend/src/__r5_target.ts": 'export function r5Run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }',
                "backend/src/__r5_barrel.ts": 'export { r5Run } from "./__r5_target";',
                "backend/src/__r5_caller.ts": 'import { r5Run } from "./__r5_barrel"; export function r5Go(db: any) { return r5Run(db, ["a"]); }',
            })
            syn_mut = run_synth("syn_mut", {
                "backend/src/__r5_target.ts": 'export function r5Run(db: any, items: any[]) { return db.prepare("SELECT 1").bind(...items).all(); }',
                "backend/src/__r5_barrel.ts": 'export { r5Run } from "./__r5_target";',
                "backend/src/__r5_caller.ts": 'import { r5Run } from "./__r5_barrel"; export function r5Go(db: any) { return r5Run(db, ["a", "b"]); }',
            })
            self.assertIsNotNone(syn_base)
            self.assertIsNotNone(syn_mut)
            self.assertNotEqual(syn_base["deps"], syn_mut["deps"])


if __name__ == "__main__":
    unittest.main(verbosity=2)

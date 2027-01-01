#!/usr/bin/env python3
# Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.

"""Tests for the untimed verification plan."""

import json
from pathlib import Path
import tempfile
import unittest

from verification import prepare, validate_expected


class VerificationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.checks = {}
        self.row = dict(workloadId="Test", id="Test@jdk", engineId="jdk", status="runnable",
                        resultConsumption="boolean", operation="find", inputs=["sample"])
        self.plan = dict(engines=[dict(id="jdk", runner="java")], entries=[self.row])
        self.manifest = dict(inputs={}, executionPlan=self.plan,
                             benchmarkData=dict(verification=self.checks))

    def test_missing_is_only_allowed_during_generation(self):
        with self.assertRaisesRegex(ValueError, "Missing expectations"):
            prepare(self.root, self.manifest)
        self.assertEqual(prepare(self.root, self.manifest, generate=True), {"Test"})

    def test_cannot_override_inline_or_leave_stale_expectations(self):
        self.checks["Test"] = self.row["expected"] = dict(type="boolean", value=True)
        with self.assertRaisesRegex(ValueError, "Stale or duplicate"):
            prepare(self.root, self.manifest, generate=True)

    def test_excluded_entries_do_not_need_an_answer(self):
        self.row["status"] = "excluded"
        self.assertFalse(prepare(self.root, self.manifest))

    def test_invalid_expectation_rejected_before_runner(self):
        for value in [0, "false", None]:
            with self.assertRaises(ValueError):
                validate_expected(self.row, dict(type="boolean", value=value))
        with self.assertRaises(ValueError):
            validate_expected(self.row, dict(type="integer", value=1))

    def test_sampled_searches_require_a_complete_cycle(self):
        self.row.update(operation="findSampledGroup", arguments={"count": 4})
        for expected in [dict(type="boolean", value=True), dict(type="string", value="011"),
                         dict(type="string", value="01110"), dict(type="string", value="011x")]:
            with self.assertRaises(ValueError):
                validate_expected(self.row, expected)
        validate_expected(self.row, dict(type="string", value="0111"))
        self.row["arguments"]["count"] = 1
        validate_expected(self.row, dict(type="boolean", value=False))

    def test_compile_requires_both_probes(self):
        self.row["operation"] = "compile"
        self.checks["Test"] = {"hit": "a"}
        with self.assertRaisesRegex(ValueError, "hit and miss"):
            prepare(self.root, self.manifest, generate=True)

    def test_compile_verifies_both_results_with_same_flags(self):
        self.row.update(operation="compile", options=["caseInsensitive"])
        self.plan["entries"].append(dict(self.row, id="Test@native", engineId="native"))
        self.checks["Test"] = {"hit": "😀", "miss": ""}
        prepare(self.root, self.manifest)
        manifest = json.loads((self.root / "validation.json").read_bytes())
        rows = manifest["executionPlan"]["entries"]
        self.assertEqual(len(rows), 4)
        for row in rows:
            self.assertEqual(row["options"], ["caseInsensitive"])
            self.assertEqual(row["operation"], "compile" if row["engineId"] == "jdk" else "find")
            key = row["inputs"][0]
            data = (self.root / manifest["inputs"][key]["file"]).read_bytes()
            self.assertEqual(row["expected"]["value"], data.decode() == "😀")

    def test_absent_capture_checks_the_measured_operation(self):
        self.row.update(operation="findGroup", resultConsumption="string", engineId="go_regexp")
        self.checks["Test"] = dict(type="absent", value=False)
        prepare(self.root, self.manifest)
        self.assertEqual(self.row["operation"], "findGroup")
        self.assertEqual(self.row["resultConsumption"], "string")
        self.assertEqual(self.row["expected"], dict(type="absent", value=False))

    def test_generated_absence_round_trips_for_compile_and_find_group(self):
        self.row.update(operation="compileAndFindGroup", resultConsumption="string",
                        patterns=["(x)?a"], arguments={"group": 1})
        self.assertEqual(prepare(self.root, self.manifest, generate=True), {"Test"})
        self.checks["Test"] = dict(type="absent", value=False)
        self.assertFalse(prepare(self.root, self.manifest))
        manifest = json.loads((self.root / "validation.json").read_bytes())
        row = manifest["executionPlan"]["entries"][0]
        self.assertEqual(row["operation"], "compileAndFindGroup")
        self.assertEqual(row["expected"], self.checks["Test"])

    def test_integer_results_and_pattern_ids_must_fit_java_int(self):
        for kind, operation in (("integer", "cachedAnalysis"), ("matchingIds", "patternSetMatches")):
            self.row.update(operation=operation, resultConsumption="blackholeObject")
            for n in (-2147483648, 2147483647, -2147483649, 2147483648, 4294967298, True):
                with self.subTest(kind=kind, n=n):
                    value = n if kind == "integer" else [0, n]
                    expected = dict(type=kind, value=value)
                    if n in (-2147483648, 2147483647):
                        validate_expected(self.row, expected)
                    else:
                        with self.assertRaisesRegex(ValueError, "Invalid .* expectation for Test"):
                            validate_expected(self.row, expected)

    def test_duplicate_trial_id_rejected(self):
        self.plan["entries"].append(self.row.copy())
        with self.assertRaisesRegex(ValueError, "Duplicate verification trial"):
            prepare(self.root, self.manifest, generate=True)

    def test_rotating_inputs_require_a_digest_of_the_whole_sequence(self):
        self.row.update(operation="findRotatingUtf16")
        with self.assertRaises(ValueError):
            validate_expected(self.row, dict(type="boolean", value=True))
        validate_expected(self.row, dict(type="sha256", value="a" * 64))

    def test_inline_boolean_cannot_bypass_rotation_checks(self):
        for op in ("findRotatingUtf16", "compileAndFindRotatingUtf16"):
            self.row.update(operation=op, expected=dict(type="boolean", value=True))
            for generate in (False, True):
                with self.subTest(op=op, generate=generate), self.assertRaisesRegex(
                        ValueError, "Invalid boolean expectation for Test"):
                    prepare(self.root, self.manifest, generate=generate)

    def test_memory_check_uses_the_working_input_without_sampling(self):
        self.row.update(operation="workingMemory", measurement=dict(mode="memory"))
        self.checks["Test"] = dict(type="boolean", value=False)
        prepare(self.root, self.manifest)
        self.assertEqual(self.row["operation"], "find")
        self.assertEqual(self.row["inputs"], ["sample"])
        self.assertEqual(self.row["measurement"]["mode"], "averageTime")
        self.assertEqual(self.row["expected"], self.checks["Test"])

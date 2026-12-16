#!/usr/bin/env python3
# Copyright (c) 2026 Eddie Aftandilian.
# Licensed under the BSD 3-Clause License (see LICENSE file).

"""Check the benchmark collector's output paths without running benchmarks."""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class BenchmarkCollectionTest(unittest.TestCase):
    def collect(self, root, *args):
        scripts = root / "safere-benchmarks/scripts"
        scripts.mkdir(parents=True)
        shutil.copytree(ROOT / "tools", root / "tools")
        collector = "collect-benchmark-results.sh"
        shutil.copyfile(ROOT / collector, root / collector)

        # Exercise the real collector with stand-ins for the expensive steps.
        for name in ("java", "mvn", "run-java-benchmarks.sh", "run-java-memory-benchmarks.sh"):
            command = root / name
            command.write_text("#!/bin/sh\nexit 0\n")
            command.chmod(0o755)
        (scripts / "compare-benchmarks.py").write_text('print("report")\n')
        env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ["PATH"],
                   SAFERE_MACHINE_LOCK_FILE=str(root / "machine.lock"))
        subprocess.run([os.environ.get("SAFERE_BENCHMARK_TEST_BASH", "/bin/bash"),
                        collector, "--smoke", "--skip-openjdk-regex", *args],
                       cwd=root, env=env, check=True, stdout=subprocess.DEVNULL)

    def test_latest_follows_results_when_checkout_moves(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "workspace"
            self.collect(root)

            moved = root.rename(Path(directory) / "host checkout")
            report = moved / "benchmark-results/latest/merged-tables.md"
            self.assertEqual(report.read_text(), "report\n")

    def test_latest_keeps_external_output_absolute_when_checkout_moves(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "workspace"
            output = Path(directory) / "workspace results"
            self.collect(root, "--output-dir", str(output))

            moved = Path(directory) / "host" / "checkout"
            moved.parent.mkdir()
            root.rename(moved)
            latest = moved / "benchmark-results/latest"
            self.assertTrue(latest.readlink().is_absolute())
            self.assertEqual((latest / "merged-tables.md").read_text(), "report\n")

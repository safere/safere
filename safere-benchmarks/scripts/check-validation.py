#!/usr/bin/env python3
# Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.

"""Check a native runner's validation mode against a deliberately wrong result."""

import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def check(engine, command):
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        (root / "input").write_bytes(b"abc")
        inputs = {"text": {"file": "input", "utf8Bytes": 3,
                           "sha256": hashlib.sha256(b"abc").hexdigest()}}
        trial = {
            "engineId": engine, "status": "runnable", "operation": "find",
            "patterns": ["b"], "inputs": ["text"], "options": [], "arguments": {},
            "measurement": {"mode": "averageTime", "timingUnit": "nanoseconds"},
            "lifecycle": {"matcher": "none", "steps": []}, "resultConsumption": "boolean",
        }
        entries = [
            dict(trial, workloadId="Wrong", expected={"type": "boolean", "value": False}),
            dict(trial, workloadId="InvalidPattern", patterns=["("]),
            dict(trial, workloadId="Compile", operation="compile", inputs=[],
                 measurement={"mode": "compileOnly", "timingUnit": "nanoseconds"}),
            dict(trial, workloadId="Checked", expected={"type": "boolean", "value": True}),
            dict(trial, workloadId="Unchecked"),
            dict(trial, workloadId="Excluded", status="excluded", exclusion={"reason": "test"}),
        ]
        for mode in ("singleShotColdStart", "retainedMemory", "subprocessMemory"):
            entries.append(dict(trial, workloadId=mode, measurement={"mode": mode}))
        manifest = root / "manifest.json"
        manifest.write_text(json.dumps({"version": 1, "inputs": inputs,
                                        "executionPlan": {"version": 1, "entries": entries}}))
        result = subprocess.run([*command, "--manifest", str(manifest), "--validate"],
                                capture_output=True, text=True, check=False)
        if (result.returncode == 0 or f"Wrong@{engine}" not in result.stderr
                or f"InvalidPattern@{engine}" not in result.stderr
                or result.stdout.strip() != f"{engine} checked=1 executed=2 failed=2"):
            raise SystemExit(f"Unexpected validation result for {engine}\n"
                             f"{result.stdout}{result.stderr}")


if __name__ == "__main__":
    check(sys.argv[1], sys.argv[2:])

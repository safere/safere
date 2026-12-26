#!/usr/bin/env python3
# Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.

"""Build an untimed verification plan, optionally filling missing golden results."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess


MODULE = Path(__file__).resolve().parents[1]


def probe_entry(entry, case, key, java):
    """The native find adapters compile with the trial's options before searching."""
    row = entry.copy()
    row["workloadId"] += "." + case
    row["id"] = row["workloadId"] + "@" + row["engineId"]
    if row["status"] == "runnable":
        if row["engineId"] not in java:
            row["operation"] = "find"
        row.update(inputs=[key], resultConsumption="boolean",
                   expected={"type": "boolean", "value": case == "hit"})
    return row


def add_input(root, manifest, text):
    data = text.encode()
    digest = hashlib.sha256(data).hexdigest()
    key = "verification." + digest
    path = root / "verification" / (digest + ".txt")
    if key not in manifest["inputs"]:
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(data)
        manifest["inputs"][key] = dict(file=str(path.relative_to(root)), utf8Bytes=len(data),
                                       sha256=digest, shared=True, unicodeScalars=len(text),
                                       utf16CodeUnits=len(text.encode("utf-16-le")) // 2)
    return key


def fits_java_int(value):
    return type(value) is int and -(2**31) <= value < 2**31


def validate_expected(row, expected):
    """A shared result must agree with the operation and its declared consumption."""
    key = row["workloadId"]
    if not isinstance(expected, dict) or set(expected) != {"type", "value"}:
        raise ValueError(f"Malformed expectation for {key}")
    kind, value = expected["type"], expected["value"]
    allowed = {
        "boolean": {"boolean"}, "integer": {"integer"}, "string": {"string", "sha256"},
        "stringList": {"stringList"},
    }.get(row["resultConsumption"], set())
    if row["operation"] == "findSampledGroup" and row["arguments"]["count"] > 1:
        count = row["arguments"]["count"]
        allowed = {"string", "sha256"}
        if kind == "string" and (not isinstance(value, str) or len(value) != count
                                 or not re.fullmatch("[01]+", value)):
            raise ValueError(f"Expected {count} sampled results for {key}")
    if row["operation"].endswith("RotatingUtf16"):
        allowed = {"sha256"}
    if row["operation"] in ("findGroup", "compileAndFindGroup"):
        allowed = allowed | {"absent"}
    if row["resultConsumption"] == "blackholeObject":
        if row["operation"] == "patternSetMatches":
            allowed = {"matchingIds"}
        elif row["operation"] == "diagnosticsFind":
            replace = row["arguments"].get("action") == "replaceAll"
            allowed = {"string", "sha256"} if replace else {"boolean"}
        elif row["operation"] in ("matcherConstruction", "analyzePattern",
                                  "cachedAnalysis", "compileAndAnalyze"):
            allowed = {"integer"}
    valid = {
        "boolean": lambda: type(value) is bool,
        "integer": lambda: fits_java_int(value),
        "string": lambda: isinstance(value, str),
        "stringList": lambda: isinstance(value, list) and all(isinstance(v, str) for v in value),
        "matchingIds": lambda: isinstance(value, list) and all(fits_java_int(v) for v in value),
        "sha256": lambda: isinstance(value, str) and re.fullmatch("[a-f0-9]{64}", value),
        "absent": lambda: value is False,
    }
    if kind not in allowed or not valid[kind]():
        raise ValueError(f"Invalid {kind} expectation for {key}")


def prepare(root, manifest, generate=False):
    plan = manifest["executionPlan"]
    java = {e["id"] for e in plan["engines"] if e["runner"] == "java"}
    checks = manifest["benchmarkData"].get("verification", {})
    unused = set(checks)
    rows = []
    missing = set()
    for row in plan["entries"]:
        key = row["workloadId"]
        op = row["operation"]
        # Exercise cold and memory workloads in a separate process without sampling.
        row["measurement"] = dict(mode="averageTime", timingUnit="nanoseconds", constraints=[])
        if op == "compile":
            probes = checks.get(key, {})
            if set(probes) != {"hit", "miss"} or not all(isinstance(s, str) for s in probes.values()):
                raise ValueError(f"{key} needs hit and miss verification inputs")
            unused.discard(key)
            for case, text in probes.items():
                rows.append(probe_entry(row, case, add_input(root, manifest, text), java))
            continue
        rows.append(row)
        if row["status"] != "runnable":
            continue
        if op in ("workingMemory", "dfaCacheGrowth"):
            row.update(operation="find", resultConsumption="boolean")
        if "expected" in row:
            validate_expected(row, row["expected"])
            continue
        if op == "utf8CaptureBounds":
            continue
        if key not in checks:
            missing.add(key)
            continue
        unused.discard(key)
        expected = checks[key]
        validate_expected(row, expected)
        row["expected"] = expected
    if unused:
        raise ValueError(f"Stale or duplicate expectations: {sorted(unused)}")
    if missing and not generate:
        raise ValueError(f"Missing expectations: {sorted(missing)}")
    if len({row["id"] for row in rows}) != len(rows):
        raise ValueError("Duplicate verification trial ID")
    plan["entries"] = rows
    plan["workloadCount"] = len({row["workloadId"] for row in rows})
    (root / "validation.json").write_text(json.dumps(manifest), encoding="utf-8")
    return missing


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--generate", action="store_true")
    args = parser.parse_args()
    manifest = json.loads((args.root / "manifest.json").read_bytes())
    missing = prepare(args.root, manifest, args.generate)
    if not missing:
        return
    result = args.root / "generated.json"
    subprocess.run(["java", f"-Dsafere.benchmark.corpus={args.root}",
                    "-Dsafere.benchmark.manifest=validation.json", "-cp",
                    str(MODULE / "target/benchmarks.jar"),
                    "org.safere.benchmark.BenchmarkExpectations", str(result)], check=True)
    generated = json.loads(result.read_bytes())
    if set(generated) != missing:
        raise ValueError(f"Unexpected generation coverage: {sorted(set(generated) ^ missing)}")
    source = MODULE / "benchmark-data.json"
    data = source.read_bytes()
    if hashlib.sha256(data).hexdigest() != manifest["benchmarkDataSha256"]:
        raise ValueError("benchmark-data.json changed, rematerialize before generation")
    checks = json.loads(data)["verification"]
    checks.update(generated)
    prefix, sep, _ = data.decode().rpartition('\n  "verification": {')
    if not sep or list(json.loads(data))[-1] != "verification":
        raise ValueError("Keep verification as the final top-level field")
    lines = [f"    {json.dumps(k)}: {json.dumps(v, ensure_ascii=False)}"
             for k, v in sorted(checks.items())]
    updated = prefix + sep + "\n" + ",\n".join(lines) + "\n  }\n}\n"
    if json.loads(updated) != dict(json.loads(data), verification=checks):
        raise ValueError("Unexpected change outside verification")
    source.write_text(updated, encoding="utf-8")
    print(f"Added {len(generated)} expectations")


if __name__ == "__main__":
    main()

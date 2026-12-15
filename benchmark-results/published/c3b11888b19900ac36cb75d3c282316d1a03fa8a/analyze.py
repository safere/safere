"""Rebuild the SafeRE 1.2.0 curated Rebar comparisons with Python 3.10+."""

import csv
import re
from pathlib import Path
from statistics import geometric_mean

ROOT = Path(__file__).resolve().parent
RAW = ROOT / "raw"
MODES = ["safere/string", "safere/utf8", "safere/utf8-vector"]


def nanoseconds(duration):
    value, unit = re.fullmatch(r"([0-9.]+)(ns|us|ms|s)", duration).groups()
    return round(float(value) * {"ns": 1, "us": 1000, "ms": 10**6, "s": 10**9}[unit])


def save(name, header, rows):
    with (ROOT / name).open("w", newline="") as output:
        writer = csv.writer(output, lineterminator="\n")
        writer.writerow(header.split())
        writer.writerows(rows)


def release_comparison():
    old = RAW / "1.0.0"
    assert (old / "exit-status.txt").read_text().strip() == "0"
    with (old / "plan.csv").open() as source:
        plan = sorted(csv.reader(source))
    with (old / "preflight.csv").open() as source:
        assert sorted(csv.reader(source)) == [row + ["OK"] for row in plan]

    releases = []
    for directory, version in [(old, "1.0.0"), (RAW, "1.2.0")]:
        rows = {}
        with (directory / "measurements.csv").open() as source:
            for row in csv.DictReader(source):
                mode = row["engine"]
                if directory == RAW and mode not in MODES:
                    continue
                key = row["name"], row["model"], mode
                assert key not in rows and not row["err"] and int(row["iters"]) > 1
                assert row["engine_version"].startswith(version + " ")
                rows[key] = row
        assert len(rows) == 135
        releases.append(rows)
    before, after = releases
    assert before.keys() == after.keys()
    assert sorted([*key, r["engine_version"]] for key, r in before.items()) == plan

    detail, summary = [], []
    for mode in MODES:
        for operation, count in [("search", 34), ("compile", 11)]:
            ratios = []
            without_bounded = []
            for key, a in before.items():
                name, model, engine = key
                if engine != mode or (model == "compile") != (operation == "compile"):
                    continue
                b = after[key]
                assert a["engine_version"].replace("1.0.0", "1.2.0", 1) == b["engine_version"]
                assert a["rebar_version"] == b["rebar_version"]
                assert a["haystack_len"] == b["haystack_len"]
                ratio = nanoseconds(b["median"]) / nanoseconds(a["median"])
                ratios.append(ratio)
                if "/10-bounded-repeat/" not in name:
                    without_bounded.append(ratio)
                detail.append((operation, *key, a["median"], b["median"],
                               a["iters"], b["iters"], ratio))
            assert len(ratios) == count
            for subset, values in [
                ("all", ratios),
                ("trim-extremes", sorted(ratios)[1:-1]),
                ("no-bounded-repeat", without_bounded),
            ]:
                summary.append((operation, mode, subset, len(values), sum(x < 1 for x in values),
                                values.count(1), sum(x > 1 for x in values), geometric_mean(values)))
    save("release-pairs.csv", "operation name model mode median_1.0.0 median_1.2.0 "
         "samples_1.0.0 samples_1.2.0 ratio_1.2.0_over_1.0.0", detail)
    save("release-summary.csv", "operation mode subset shared faster tied slower "
         "geomean_1.2.0_over_1.0.0", summary)


def main():
    with (RAW / "plan.csv").open() as source:
        plan = list(csv.reader(source))
    pending = set(map(tuple, plan))
    assert len(pending) == len(plan) == 401
    times = {}
    samples = {}
    with (RAW / "measurements.csv").open() as source:
        for row in csv.DictReader(source):
            name, model, engine = row["name"], row["model"], row["engine"]
            pending.remove((name, model, engine, row["engine_version"]))
            assert not row["err"] and int(row["iters"]) > 0
            key = (name, model)
            assert engine not in times.setdefault(key, {})
            times[key][engine] = nanoseconds(row["median"])
            samples[key, engine] = int(row["iters"])
    assert not pending
    release_comparison()
    engines = sorted({e for group in times.values() for e in group})
    assert len(engines) == 9
    save("medians.csv", "name model " + " ".join(engines),
         [(*k, *(values.get(e, "") for e in engines)) for k, values in times.items()])
    relative = []
    for key, values in times.items():
        reference = min((e for e in values if e not in MODES), key=values.get)
        for mode in MODES:
            if mode in values:
                relative.append((*key, mode, reference, values[mode], values[reference],
                                 values[mode] / values[reference]))
    save("relative.csv", "name model mode fastest_external mode_ns external_ns ratio", relative)
    detail, summary = [], []
    for operation, size in [("search", 299), ("compile", 102)]:
        groups = {k: v for k, v in times.items() if (k[1] == "compile") == (operation == "compile")}
        assert sum(map(len, groups.values())) == size
        ranking = (RAW / f"{operation}-ranking.txt").read_text().splitlines()[2:]
        assert {line.split()[0] for line in ranking} == set(engines)
        for line in ranking:
            engine, *_, score, count = line.split()
            ratios = [v[engine] / min(v.values()) for v in groups.values() if engine in v]
            assert len(ratios) == int(count) and f"{geometric_mean(ratios):.2f}" == score
        for mode in MODES:
            for other in engines:
                if other == mode:
                    continue
                paired = {k: v[mode] / v[other] for k, v in groups.items()
                          if mode in v and other in v}
                for k, ratio in paired.items():
                    detail.append((operation, *k, mode, other, groups[k][mode], groups[k][other],
                                   samples[k, mode], samples[k, other], ratio))
                low, high = min(paired, key=paired.get), max(paired, key=paired.get)
                for subset, keys in [
                    ("all", list(paired)),
                    ("trim-extremes", [k for k in paired if k not in (low, high)]),
                    ("multiple-samples", [k for k in paired if min(samples[k, mode],
                                                                  samples[k, other]) > 1]),
                    ("no-dictionary", [k for k in paired if "/12-dictionary/" not in k[0]]),
                    ("no-two-english", [k for k in paired if k[0] not in {
                        "curated/01-literal/sherlock-casei-en",
                        "curated/02-literal-alternate/sherlock-en",
                    }]),
                    ("no-quadratic", [k for k in paired if "/14-quadratic/" not in k[0]]),
                ]:
                    values = [paired[k] for k in keys]
                    summary.append((operation, mode, other, subset, len(keys),
                                    sum(x < 1 for x in values), values.count(1),
                                    geometric_mean(values)))
    save("pairs.csv", "operation name model mode other mode_ns other_ns mode_samples other_samples ratio",
         detail)
    save("summary.csv", "operation mode other subset shared faster tied geomean", summary)


if __name__ == "__main__":
    main()

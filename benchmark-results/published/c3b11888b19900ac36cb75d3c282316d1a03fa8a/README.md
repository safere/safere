# SafeRE 1.2.0 curated Rebar evidence

[Read the report](../../../BENCHMARKS.md). This archive covers the complete
curated selection for nine runners. It excludes other Rebar groups, SafeRE's
suite and the external OpenJDK-derived suite.

The SafeRE runner uses the 1.2.0 release artifact. The release tag
`v1.2.0` resolves to `c3b11888b19900ac36cb75d3c282316d1a03fa8a`
(2026-12-12T00:29:23Z). The CSV records the version and scanner.
The commit comes from the release tag.

## Recalculate without running benchmarks

From this directory, run the following commands with Python 3.10 or later.
The analysis uses only the standard library. Keep Python assertions enabled.

```sh
sha256sum --check SHA256SUMS
python3 analyze.py
sha256sum --check SHA256SUMS
```

The seven original 1.2.0 files in [raw](raw/) are authoritative. The
[measurements](raw/measurements.csv) contain summary statistics, not individual
samples. The headerless [plan](raw/plan.csv) lists name, model, engine and
version. The script checks exact membership, uniqueness, errors, positive
sample counts and operation totals. It reproduces both ranking files' scores
and coverage using median time divided by the fastest median on each workload.
The [validation summary](raw/validation.txt) and empty [log](raw/measure.log)
record the run outcome. Rebar checked expected counts during collection.
The timing CSV alone cannot repeat those checks.

The script regenerates four nine-engine CSVs from the recorded medians. Time columns
use nanoseconds. The conversion preserves the precision of the source CSV.

- [medians.csv](medians.csv) has one row per name and model. Blank cells
  mean the plan omitted that engine.
- [pairs.csv](pairs.csv) gives both times and sample counts for every shared
  SafeRE comparison. The ratio divides mode time by other time.
- [relative.csv](relative.csv) uses the fastest available non-SafeRE engine
  as the denominator. Sort ratios within each mode and operation to find
  the extremes. Search includes all models except compile.
- [summary.csv](summary.csv) gives the equal-weight geometric mean, shared
  count, strict wins and ties. Use `all` for the main tables. Each diagnostic
  starts from the full pair. `trim-extremes` drops one minimum and maximum,
  `multiple-samples` requires at least two samples on both sides,
  `no-dictionary` and `no-quadratic` omit families 12 and 14 respectively,
  and `no-two-english` omits the case-insensitive English literal and
  case-sensitive English alternation. These checks describe sensitivity
  to workload selection. They do not estimate statistical uncertainty.

## Repeat the nine-engine collection

Use [Rebar fork revision c04b3d1c45efdf9127262d3553846ed2757343c8](https://github.com/safere/rebar/tree/c04b3d1c45efdf9127262d3553846ed2757343c8).
See its [workloads and expected counts](https://github.com/safere/rebar/tree/c04b3d1c45efdf9127262d3553846ed2757343c8/benchmarks/definitions/curated),
[runner commands](https://github.com/safere/rebar/blob/c04b3d1c45efdf9127262d3553846ed2757343c8/benchmarks/engines.toml)
and [SafeRE harness](https://github.com/safere/rebar/blob/c04b3d1c45efdf9127262d3553846ed2757343c8/engines/safere/README.md).
Match [the recorded environment](raw/environment.txt) and plan versions.
Hyperscan 5.4.2.1 reports 5.4.2. Its source commit was
`809f09b611e8da52b377481c14db575bf2625fad`. Check the loaded library's
SHA-256 against the last line of the environment file.

The Vector runner adds `--add-modules=jdk.incubator.vector` and
`-Dorg.safere.experimental.vectorScanProvider=vector`. The .NET runner sets
`REGEX_NONBACKTRACKING_MAX_AUTOMATA_SIZE` to 50,000 through AppContext.
The report describes Rebar's default timing budgets and JMH sampling.

The original command ran from the Rebar checkout and exited with status 0.
Use a fresh output directory for a repeat to preserve the original files.

```bash
export LD_LIBRARY_PATH="$PWD/tmp/hyperscan-5.4.2.1/build/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

./target/release/rebar measure \
  -f '^curated/' \
  -e '^(safere/(string|utf8|utf8-vector)|re2|rust/regex|dotnet/nobacktrack|java/hotspot|re2j|hyperscan)$' \
  --timeout 300s \
  > tmp/safere-1.2.0-full-20261213/measurements.csv \
  2> tmp/safere-1.2.0-full-20261213/measure.log
```

## Controlled 1.0.0 rerun

The [original rerun files](raw/1.0.0/) supplement the nine-engine collection.
Release tag `v1.0.0` points to `09c4812d41221294f3dc4958ca41c7490b27bc06`
(2026-09-30T05:37:45Z). The runner loaded the Maven Central release JAR
with SHA-256 `388c5a91ad8648f96d55a6b0e7068d40b38c4fb9e19139026fc2c0168f54dd95`.

To repeat the comparison, use a separate checkout of the same Rebar commit.
Apply [dependency.patch](raw/1.0.0/dependency.patch) to change only the
SafeRE dependency. Rebuild the SafeRE runner with a clean dependency
directory. Check the [build log](raw/1.0.0/build.log), [scanner probe](raw/1.0.0/ScannerProbe.java)
and [environment](raw/1.0.0/environment.txt) for the expected setup.
The [measurement script](raw/1.0.0/measure.sh) records the exact invocation.
Adapt its machine-specific paths and use a fresh output directory. It sets
explicitly the same timing limits that the 1.2.0 command took from defaults.

The [plan](raw/1.0.0/plan.csv), [preflight results](raw/1.0.0/preflight.csv)
and [preflight log](raw/1.0.0/preflight.log) document correctness checks.
The [exit status](raw/1.0.0/exit-status.txt) was zero. The
[validation summary](raw/1.0.0/validation.txt) records at least 17 samples
per measurement and an empty [runner log](raw/1.0.0/measure.log).

The same analysis command also regenerates two release CSVs.

- [release-pairs.csv](release-pairs.csv) joins the [1.0.0 measurements](raw/1.0.0/measurements.csv)
  to the SafeRE rows in the 1.2.0 CSV by full name, model and mode.
  The script checks coverage, runtime and scanner strings, Rebar version
  and input length. It retains both median durations and sample counts.
  Ratios divide 1.2.0 time by 1.0.0 time after conversion to nanoseconds.
- [release-summary.csv](release-summary.csv) groups pairs by operation
  and mode. Each ratio has equal weight in the geometric mean. A ratio
  below one counts as faster for 1.2.0. The percentage reduction in time
  is 100 × (1 − geometric mean). The sensitivity checks drop each group's
  lowest and highest ratios or omit the entire bounded-repeat family.
  The rerun contributes no rows to the nine-engine rankings.

# Performance Work

Read this guide when running benchmarks, changing benchmark workloads, profiling,
optimizing, or publishing performance claims. Commands run from the repository root.
For report collection and publication, also use the
[write-benchmark-report skill](../.agents/skills/write-benchmark-report/SKILL.md).

## Benchmarking

### Comparing engines across runtimes

Start with the question a reader wants to answer. For a Java application
switching libraries, keep the application's input and required output fixed.
For a cross-runtime comparison, measure how each engine performs the same
task in its native environment. Use the same logical input and require the
same observable behavior. Let each runtime use its usual API and data types.

Distinguish the result an application needs from the value the harness uses
to consume it. For example, if the task is to retrieve captured text, both
engines must capture the same text. A length sum used to consume that text
can count UTF-8 bytes in one runner and UTF-16 code units in another.
The capture `éαβ` contributes six bytes or three UTF-16 code units.
Neither runner should scan or transcode the text just to make the sums equal.

Validate outside the timed loop. Compare the logical results directly or
derive the expected value independently in each runner's units. Document
those units and the work inside the timed loop. If the application requires
a specific representation, such as UTF-16 offsets, include any conversion
it needs in the measurement. Give materially different tasks distinct
[workload IDs](CROSS_ENGINE_EXECUTION.md).

### Running Benchmarks

**Use `./run-java-benchmarks.sh` for SafeRE's Java benchmark suite.** Use the
collection wrappers below for additional suites. The Java runner uses `mvn install` to build a shaded (fat) JAR, then runs it with
`java -jar`. This is required for JMH fork mode — forked JVMs need a
self-contained classpath. Do NOT use `mvn exec:java`, which breaks fork
mode because the forked child cannot find JMH classes.

The script is the **single source of truth** for benchmark settings.
Benchmark classes have no `@Fork`, `@Warmup`, or `@Measurement` annotations
— all statistical rigor settings are controlled by the script.

```bash
# BENCHMARKS.md updates and routine benchmark evidence
./run-java-benchmarks.sh '^org\.safere\.benchmark\.CrossEngineBenchmark\.'

# Longer confirmation run for close, surprising, or important comparisons
./run-java-benchmarks.sh --long '^org\.safere\.benchmark\.CrossEngineBenchmark\.'

# Separately licensed OpenJDK-derived suite (requires an external checkout)
./run-openjdk-regex-benchmarks.sh

# Full collection; includes the external OpenJDK-derived suite by default
./collect-benchmark-results.sh

# Longer confirmation collection
./collect-benchmark-results.sh --long

# Add cross-runtime engines (see the Linux x86-64 prerequisites below)
./collect-benchmark-results.sh --cross-language
```

On Linux x86-64, install the [Hyperscan build dependencies](CROSS_RUNTIME_ENGINES.md#hyperscan)
before running the full C++ suite or a cross-language collection.

Arguments after the mode flag are passed directly to JMH as benchmark regex
filters.

**Reserve the machine for measurement.** Benchmark runners and collection tools
automatically acquire a shared machine lock before builds and measurements.
Tests, builds, profiling, fuzzing, and other heavy commands must use
`./tools/machine-run --label "description" -- COMMAND ...` so they cannot overlap
benchmarks across sessions or worktrees. Run `./tools/machine-run --status` to
inspect the owner. See [exclusive machine access](../docs/DEVELOPMENT.md#exclusive-machine-access)
for cancellation and keeping baseline/candidate measurements in one reservation.
The lock is cooperative; unrelated commands can still disturb measurements.

Concurrent workloads compete for CPU, cache, and memory bandwidth, invalidating
comparisons. Use the declarative collection plan to select generic runners and trials:

```bash
./run-java-benchmarks.sh --declared
./run-java-benchmarks.sh --smoke --declared
```

The memory runner selects the declared allocation set when no workload selection
is supplied, including when extra JMH output options follow `--`. Explicit filters
and prefix selections also use Java argument files for generated trial lists.

Native C++ runs reuse fetched dependencies without checking remote servers. After
changing a dependency tag to a revision that has not been fetched, run once with
`SAFERE_CPP_UPDATES_DISCONNECTED=OFF ./run-cpp-benchmarks.sh` to update the existing
build directory. Subsequent runs can use the default disconnected setting.

**Extract summary tables from JMH output** using grep:

```bash
./run-java-benchmarks.sh '^org\.safere\.benchmark\.CrossEngineBenchmark\.' 2>&1 \
  | grep -E '^(Benchmark|[A-Z][a-zA-Z]+Benchmark\.)'
```

### Key Rules

- **Rebar is a holdout set.** Run it for reporting, without tuning SafeRE against
  its workloads. Keep Rebar workloads and inputs out of SafeRE's own benchmark
  suite so routine optimization uses an independent development corpus.
- **Use standard mode for routine evidence and `BENCHMARKS.md` updates.**
  Use `--long` for close, surprising, or especially important comparisons.
  Read the runner for current fork, warmup, and measurement settings; do not
  duplicate those settings in benchmark classes or assume old values.
- **Declared `noFork` workloads always use `-f 0`.** The generic collection
  runner derives this setting from the measurement profile.
- **Default benchmark collection includes both Java suites.**
  `./collect-benchmark-results.sh` collects SafeRE String, UTF-8, UTF-8 Vector,
  JDK, RE2/J, and RE2-FFM
  results from SafeRE's suite, then SafeRE/JDK results from the external
  OpenJDK-derived suite. Use `./collect-benchmark-results.sh --cross-language`
  only when broader C++ RE2, PCRE2 JIT, Hyperscan on Linux x86-64, Go `regexp`, Rust `regex`, and .NET
  non-backtracking context is explicitly needed.
- **OpenJDK-derived benchmarks stay external.** Their GPL-2.0-only repository
  must be checked out separately and must not be vendored or added to SafeRE's
  Maven modules. The collection script runs them as a separate result set
  against the current SafeRE snapshot. A request to run "our benchmarks" or the
  "full benchmarks" includes this external suite unless the user explicitly
  narrows the requested scope. Use it when broad matching, search, compilation,
  or rejection changes could affect its workloads.
- **A collection does not require continuous monitoring.** Launch long
  collections in a durable session with captured output. Verify that
  prerequisites and builds succeed and that the first actual benchmark starts,
  then stop polling unless the user explicitly asks for continuous oversight.
  Before analyzing the results, verify the final exit status and the expected
  artifacts for every selected suite. Do not describe a successfully started
  collection as completed.
- **Do not commit optimizations that do not improve benchmark results.**
  Every optimization must be validated with before/after benchmarks.
- **`safere-benchmarks/benchmark-data.json` defines the durable reporting corpus.**
  Preserved diagnostic experiments belong under
  [`investigations/`](investigations/README.md), each with its own
  `benchmark-data.json` using the same materialization schema. Their sources and
  data require explicit selection with `--investigation NAME`; they are excluded
  from regular collections and reports. A useful investigation does not by itself
  establish a recurring reporting workload.
- **Keep workload definitions in their corpus’s `benchmark-data.json`.** Large
  UTF-8 input files may be checked in under `safere-benchmarks/data/`
  and referenced by a `file` recipe with a pinned SHA-256 in the JSON. Keep
  source and license attribution with data copied from other projects.
  Benchmark scripts materialize the definitions and data into a resolved
  manifest and exact UTF-8 input files before execution. Java, C++, Go, Rust,
  and other harnesses read only those generated artifacts. Edit the JSON file
  to change workload definitions; never hardcode values or generation logic in
  a harness.
- **Zero implicit benchmark syntax conversion.** Regex patterns and
  replacement templates remain Java-canonical workload data. When an engine
  needs different syntax, declare the engine's exact alternate beside the
  canonical value in `benchmark-data.json`, with a reason, and have the adapter
  select that profile or use the canonical value unchanged. Runners and
  adapters must not parse, rewrite, translate, escape, or otherwise infer
  engine-specific pattern or replacement syntax, including numbered or named
  group references and quoting rules. If the schema cannot yet express the
  required alternate, extend and validate the schema first; do not add a
  conversion helper in a harness.

### Compilation and first-use measurements

Changes to initialization follow the
[architecture policy](../docs/ARCHITECTURE.md#compilation-and-initialization-policy).
Classify each artifact by the APIs, representations, flags, and engine paths that can reach it.
Check both callers that avoid construction and callers that need the deferred artifact, including
mixed-feature patterns and fallback after unsuccessful construction.

Keep these measurements separate:

- **Cold initialization:** use fresh JVM forks and state whether timing covers compilation, first
  execution after untimed compilation, or both. The `--first-compile` mode uses ten single-shot
  forks and excludes process launch. Report the median and retain per-fork samples alongside the
  JMH summary. Interleave A/B runs or repeat them in both orders to check drift.
- **Feature initialization after library loading:** include an ASCII control. To reduce the effect of
  shared library loading, use a separate fresh-process comparison that first compiles an unrelated
  ASCII pattern outside timing. Verify that setup leaves the target feature uninitialized. Clearly
  identify this setup when reporting results because it measures a different first-use boundary.
- **Warm compilation plus first use of a fresh pattern:** compile inside each timed invocation,
  then perform the affected operation. Existing `compileAndFind` and `compileAndMatches`
  declarations cover common cases. Use `compileAndFindGroupPresent` to check capture participation
  in the same timed invocation. Include any capture or bounds access that triggers additional
  preparation. A pattern compiled and validated during JMH setup has already lost these first-use
  costs.
- **Steady-state execution:** prepare the pattern and exercise the affected path during setup,
  then measure repeated execution with the same pattern and the same Matcher lifecycle in both
  revisions. Include both successful and unsuccessful cached construction when applicable.

Use the project runners and their measurement settings. A compile-only improvement or a warmed
matching result does not establish compile-plus-first-use or first-request latency. Report
first-use and tail-latency tradeoffs explicitly; do not infer them from mean throughput or hide
them in an aggregate. Verify safe publication and shared construction under concurrent first use
with focused tests. For shared static tables, test the affected paths in fresh processes and
check class-initialization logs for when the tables initialize. Exercise concurrent first use to
check initialization ordering. For an example, see
[`CompileInitializationTest` in #1203](https://github.com/safere/safere/pull/1203).

The review and follow-up measurements in
[#982](https://github.com/safere/safere/pull/982) and
[#1011](https://github.com/safere/safere/pull/1011) provide concrete precedents.

### Short-input and cross-plan measurements

On short inputs (64–512 B), dispatch and prefilter setup can outweigh per-byte
scanning, and plan thresholds change which components run. When evaluating
changes to `find`, `lookingAt`, `matches`, prefilter ordering, or capture
dispatch, check all four quadrants (hit vs. miss across `String` and
`Utf8Input`) alongside long-input controls:

- **`StartPlan + RejectPlan` ordering (`ShortInputBenchmark.startRejectFind.*`):**
  inputs shorter than 512 units run a competitive literal start scan before the
  reject prefilter and only reject the remaining tail when at least 64 units
  remain, whereas inputs of 512 units or more run the whole-input reject
  prefilter first. Measuring 64, 256, and 512 B covers all three branches on
  both `safere-string` and `safere-utf8`.
- **Short unanchored `BitState` (`ShortInputBenchmark.bitStateFind.*`):**
  non-one-pass unanchored patterns that read captures exercise `BitState`
  capture extraction on hits and DFA rejection on misses across 64–512 B.
- **Anchored prefix and full-match checks (`ShortInputBenchmark.lookingAt.*`,
  `ShortInputBenchmark.matches.*`):** verify hit and miss latency at 64 and
  512 B so matcher setup and boundary-checking overhead do not regress on small
  subjects.
- **Sparse-match `StartRegisterSearch` guards (`ReverseDfaFindBenchmark.sparse*`):**
  pair dense prose workloads with sparse 32 KiB workloads whose matches sit
  beyond the start-register handoff distance (ASCII class ranges, ASCII and
  Unicode `\b\w{12,}\b`, and `(?i)` alternations) to catch regressions in
  register-event backoff or handoff behavior.

### Summary Statistics

When updating `BENCHMARKS.md`, include the full benchmarked Git SHA and that
commit's date/time in UTC using `Z` notation. Do not add a separate benchmark
results timestamp unless explicitly requested.

The structure and workload groupings in `BENCHMARKS.md` must reflect the
current benchmark suite and the questions the report is intended to answer.
Do not preserve a fixed list of summary categories, benchmark methods, or
competitors after the suite or reporting goals have changed.

When reporting an aggregate comparison:

- Define its workload membership, parameter coverage, and weighting clearly.
- Include the benchmark families that materially affect the report's
  conclusions; do not silently omit important or inconvenient results.
- Keep semantically different groups separate when combining them would hide
  useful behavior. Label cross-runtime comparisons as context rather than
  controlled same-runtime comparisons.
- Compute the **geometric mean of speed ratios** rather than an arithmetic mean
  of ratios. Use `SafeRE time / competitor time`, so values below 1.0 mean
  SafeRE is faster.
- Compute each competitor aggregate over its actual pairwise shared membership
  when engine coverage differs. Report the row count and material exclusions;
  do not present a partial-coverage aggregate as an overall engine comparison.
- Report the raw geomean and a readable interpretation. For ratios below 1.0,
  use "N× faster." For ratios above 1.0, use a percentage such as "13% slower"
  or the unambiguous "takes 2.03× as long," not "1.13× slower." Explain when a
  small number of extreme cases materially influences the aggregate.

**Why geometric mean:** It is consistent under inversion
(geomean(A/B) = 1/geomean(B/A)) and treats multiplicative improvements
symmetrically. An arithmetic mean of ratios does not preserve that symmetry.

Focused optimization PRs should summarize before/after measurements, relevant
control workloads, measurement settings, and material tradeoffs in the PR
description. Keep their raw data and investigation artifacts local. Do not add
standalone Markdown evidence reports or raw-data archives to individual PRs
unless explicitly requested. Checked-in `benchmark-results/` is reserved for
holistic benchmark reports over a corpus, rather than individual PR comparisons.

`BENCHMARKS.md` must be self-contained for checked-in corpus-wide benchmark claims.
For a published corpus-wide benchmark report, check in the reviewed collection under
`benchmark-results/published/<full-SafeRE-commit>/`, including complete raw
outputs, normalized results, the resolved plan, a publication README, and
SHA-256 checksums. Keep ordinary timestamped runs ignored. The report must link
prominently to the published artifacts, and its claims must be reproducible
from them; neither the report nor an ignored or machine-local artifact may be
the sole inspectable evidence.

When updating `BENCHMARKS.md`, update the external OpenJDK-derived benchmark
section from the same collection. Keep its results and aggregates separate from
SafeRE's native suite, and record the SafeRE commit, external benchmark
repository commit, pinned OpenJDK source commit, SafeRE version, and JDK
version. If the user explicitly narrows the collection to skip that suite,
identify the report as incomplete and remove stale external results rather than
retaining results from a different collection. Do not leave the previous
external results in place after publishing a new full collection.

### Writing About Benchmark Results

- **Use professional, neutral language.** Do not use terms like "crushes",
  "destroys", "demolishes", or other language that puts down other
  implementations. Every engine makes deliberate design tradeoffs.
- **State facts and ratios.** Write "SafeRE is 50× faster than RE2/J"
  rather than "SafeRE crushes RE2/J."
- **Explain supported causes.** Attribute performance gaps to specific design
  decisions only when workload inspection, implementation tracing, or profiling
  supports the explanation. Label inferences as such, and profile before
  proposing an optimization. Do not present speculation as a measured cause or
  imply that another implementation is poorly written.
- **Acknowledge tradeoffs.** Report slower workloads as well as faster ones.
  Discuss guarantees or design tradeoffs when evidence connects them to the
  result; do not assume that a performance gap follows from a particular guarantee.

## Profiling

Use profiling to identify actual bottlenecks before implementing optimizations.
**Do not guess** — profile first, optimize second.

### Development image tools

The [development image](../docs/DEVELOPMENT.md) includes Linux profiling and
debugging tools. On amd64 and arm64 it also includes async-profiler and a
Capstone-based HotSpot disassembler (hsdis). Run diagnostics under the
[machine reservation](../docs/DEVELOPMENT.md#exclusive-machine-access).
To repeat the image smoke check from the repository root, run
`./tools/machine-run -- docker run --rm -i --entrypoint bash safere-dev < .github/scripts/check-dev-profiling.sh`.

**Check hardware counters** from the same container and account as the workload.

```bash
perf --version
perf stat -e cycles:u,instructions:u -- java -version
```

A missing command indicates a tool or PATH problem. Numeric counts show that
user-space events work. A permission error means the host kernel policy
(`/proc/sys/kernel/perf_event_paranoid`), capabilities or container seccomp
filter may block `perf_event_open`. A VM may also report unsupported events
when it exposes no performance monitoring unit. Installing perf cannot grant
access. When available, add `branch-misses:u,cache-misses:u` to the event list
and replace `java -version` with the workload.

When counters are blocked, sample CPU time with the process timer. Attach as
the same user to a running JVM in the container, replacing `$pid` with its PID.

```bash
asprof collect -e itimer -d 30 -o flamegraph -f /tmp/timer.html "$pid"
```

This gives sampled stacks without hardware event counts. If attach is
disabled, start [JFR](#java-flight-recorder-jfr) with the JVM instead.

**Inspect compiled code** by adding a print directive for the hot method
to the target JVM, for example `-XX:CompileCommand=print,org.safere.Matcher::find`.
Warm up the method and look for instruction mnemonics under its compiled
method heading. If only raw bytes appear, binutils remains available, e.g.
`objdump -D -b binary -m i386:x86-64 loop.bin` for extracted x86-64 bytes.
Copy just the loop instructions, without addresses or HotSpot annotations,
into `loop.s` and compare model estimates with measurements.

```bash
# x86-64 examples using AT&T syntax
llvm-mca -mcpu=skylake loop.s
llvm-mca -mcpu=znver3 loop.s
```

**Debug native failures and placement** with the following commands.

```bash
gdb /path/to/executable /path/to/core
strace -f -o /tmp/syscalls.log java -version
numactl --hardware
numactl --cpunodebind=0 --membind=0 java -version
```

Live debugging and tracing depend on ptrace permissions. Choose nodes from
the container's allowed CPU and memory sets. Container policy may deny NUMA
memory binding even when topology is visible.

### async-profiler

Use `asprof` when async-profiler is available on PATH. Check availability in the
current environment; do not assume a particular installation path or version.
If it is missing, use built-in JFR or ask the project owner to install it.

**CPU flame graph** — identifies where CPU time is spent:

```bash
# Attach to a running JVM by PID
asprof collect -d 30 -e cpu -o flamegraph -f /tmp/cpu-flame.html <pid>
```

**Allocation profiling** — identifies where objects are allocated:

```bash
asprof collect -d 30 -e alloc -o flamegraph -f /tmp/alloc-flame.html <pid>
```

**Flat output** — top methods by sample count (quick text summary):

```bash
asprof collect -d 30 -e cpu -o flat -f /tmp/cpu-flat.txt <pid>
```

**Filtering to SafeRE code** — use `-I` to include only relevant frames:

```bash
asprof collect -d 30 -e cpu -o flat -I 'org.safere.*' -f /tmp/safere-cpu.txt <pid>
```

**Tips:**

- Always pass `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints` to the
  JVM for accurate line-level profiling. Without these flags, samples are biased
  toward safepoints.
- For profiling JMH benchmarks, use `-f 0` (no-fork mode) so async-profiler can
  attach to the same JVM. Fork mode spawns child JVMs that need separate
  attachment.
- Profile for at least 10–30 seconds to get statistically meaningful samples.
- Use `-t` (threads) to see per-thread breakdown.

### Java Flight Recorder (JFR)

JFR is built into the supported JDKs and can record allocation and execution
samples. The direct JAR commands below are diagnostic profiling runs, not
publishable benchmark comparisons. Build the benchmark JAR with the project
runner first, and use the runner's standard modes for before/after evidence.

**Record to file:**

```bash
java -XX:StartFlightRecording=duration=30s,filename=/tmp/recording.jfr \
  -Dsafere.benchmark.corpus=safere-benchmarks/target/benchmark-corpus \
  -jar safere-benchmarks/target/benchmarks.jar CrossEngineBenchmark.run \
  -p crossEngineTrial=RegexBenchmark.emailFind@safere-string \
  -f 0 -wi 1 -i 3 -w 1 -r 10
```

**Attach to running JVM:**

```bash
jcmd <pid> JFR.start name=profile duration=30s filename=/tmp/recording.jfr
```

**Analyze JFR files** — use `jfr` CLI tool for text summaries:

```bash
jfr summary /tmp/recording.jfr
jfr print --events jdk.ObjectAllocationInNewTLAB /tmp/recording.jfr | head -100
jfr print --events jdk.ExecutionSample /tmp/recording.jfr | head -100
```

**Tips:**

- async-profiler is preferred for CPU profiling (no safepoint bias).
- JFR `.jfr` files can also be opened in JDK Mission Control for visual
  analysis when that tool is available.

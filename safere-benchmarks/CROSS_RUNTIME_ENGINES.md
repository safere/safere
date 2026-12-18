# Cross-runtime benchmark engines

The cross-runtime matrix contains native C++ RE2, PCRE2 JIT, Hyperscan on Linux x86-64, Go `regexp`, Rust
`regex`, and .NET non-backtracking. All runners read materialized inputs,
engine-selected patterns and replacement templates, and stable workload
identities derived from Java-canonical declarations in `benchmark-data.json`. Every runner consumes its rows
from the same versioned materialized execution plan.

## Versions for comparison with SafeRE 1.2.0

The [Rebar report](../BENCHMARKS.md#environment-and-timing) used OpenJDK
26.0.2, RE2/J 1.9, Rust `regex` 1.13.2, native RE2 2026-12-08, Hyperscan
5.4.2.1, and .NET 11.0.1. The development image uses Temurin 26.0.2+10.
Java benchmark CI follows [`.sdkmanrc`](../.sdkmanrc) and can use a newer
Temurin 26 patch. Check the JMH VM header and the .NET runtime
output for the patch versions used by each run. Go and PCRE2 were outside
the report's scope.

Record compiler versions separately. The report used GCC 13.3.0 and
rustc 1.97.1. CI and the development image use Rust 1.85 to test the
minimum supported toolchain. The Rust runner prints the compiler version
and builds the crate versions in `Cargo.lock`. The C++ runner prints the
C and C++ compiler versions that CMake detected.

## Workload coverage

RE2, PCRE2 JIT, and Hyperscan compile the same C++ harness. Unless filters are
supplied, each executable runs every native workload it can support. PCRE2
does not run `PathologicalBenchmark` workloads because their declarations
require `linearTime`, which a backtracking engine cannot provide. It also
omits timed replacement workloads under the existing adapter registry policy.
PCRE2's substitution API can dispatch through JIT matching; the restriction is
not a lack of replacement support. Enabling that coverage across the replacement
corpus requires a JIT-dispatch and substitution-semantics audit, tracked in
[#1207](https://github.com/safere/safere/issues/1207). Filters are forwarded
unchanged to the selected engines.

The C++ harness selects the search operation before timing `find`, `matches`,
and `matchesCorpus` for all three engines. Earlier runs included JSON plan
lookups per invocation. Remeasure the baseline before comparing short searches
across this change.

Go `regexp`, Rust `regex`, and .NET non-backtracking run every entry declared
runnable for that engine. Every harness can list the plan's explicit
exclusions with `--list-exclusions`. Engine-specific syntax and compatibility
are resolved during materialization; unsupported syntax is never inferred or
rewritten by a runner.

These measurements are cross-runtime context rather than controlled same-JVM
comparisons. C++, Go, and Rust consume the materialized UTF-8 bytes directly;
.NET decodes them to strings before measurement.

The six `Utf8MatchingBenchmark` repeated-find and capture-bound rows measure
pre-existing UTF-8 input on SafeRE UTF-8, C++ RE2, PCRE2 JIT, Go `regexp`, and
Rust `regex`. Their capture coordinates are byte offsets. Each runner checks
the complete sequence of selected group starts and ends, including absent
groups and empty matches across multibyte characters, before measuring the
integer sum of the requested bounds. These rows are a direct byte-coordinate
category; Java String capture-text workloads answer a different question.
The .NET runner remains excluded because its matching input is UTF-16.

## Shared prerequisites

Every native runner first invokes the Java benchmark-input materializer.
Install the following:

| Tool | Requirement | Installation |
|---|---|---|
| JDK | JDK 26, matching `.sdkmanrc` | [Eclipse Temurin installation guide](https://adoptium.net/installation/) |
| Maven | 3.9 or newer, available as `mvn` | [Apache Maven installation guide](https://maven.apache.org/install.html) |
| Bash | Required by the repository runner scripts | Install [GNU Bash](https://www.gnu.org/software/bash/) from the operating system's package source |
| Python | 3.9 or newer for the [machine runner](../docs/DEVELOPMENT.md#exclusive-machine-access) | Install `python3` from the operating system's package source |

The first build requires network access because CMake, Go, and Cargo download
pinned source or module dependencies. No runner installs system packages.

## C++ RE2

The C++ executables and Java FFM shim use
[RE2 2026-12-08](https://github.com/google/re2/tree/2026-12-08) and Abseil 20250814.2. CMake fetches and
builds both, so a separate RE2 installation is neither required nor used.
For an existing C++ build, set `SAFERE_CPP_UPDATES_DISCONNECTED=OFF` on
the first run after a pin changes.

Additional requirements:

| Tool | Requirement | Installation |
|---|---|---|
| CMake | 3.22 or newer | [CMake installation guide](https://cmake.org/install/) |
| C++ compiler | C++17 support | [GCC binary installation options](https://gcc.gnu.org/install/binaries.html) or [Apple Xcode and command-line tools](https://developer.apple.com/xcode/resources/) |

Run every native workload supported by the RE2 harness:

```bash
./run-cpp-benchmarks.sh --engine re2
```

## PCRE2 JIT

The PCRE2 executable uses pinned
[PCRE2 10.47](https://github.com/PCRE2Project/pcre2/releases/tag/pcre2-10.47)
in 8-bit UTF mode. CMake fetches and builds PCRE2 with JIT enabled, so a
separate PCRE2 installation is neither required nor used. The CMake and C++17
requirements are the same as for C++ RE2.

The host must permit allocation of executable memory for JIT code. The runner
rejects any selected pattern that does not produce JIT code; see the
[PCRE2 JIT documentation](https://pcre2project.github.io/pcre2/doc/pcre2jit/)
for platform constraints and behavior. Each thread reuses a JIT stack that
starts at 32 KiB and can grow to 32 MiB for long runs of nullable captures.
Stack exhaustion fails the run.

Run every native workload supported by the PCRE2 adapter:

```bash
./run-cpp-benchmarks.sh --engine pcre2-jit
```

The `linearTime` pathological workload family is intentionally absent from
PCRE2 output. Those patterns can exhaust PCRE2's match limit and do not measure
the declared linear-time behavior. The runner also excludes
`NfaEpsilonBenchmark.optionalEmptyBranches.24` because it exceeds the match
limit even with the larger stack. Replacement workloads are also absent
because PCRE2 does not expose a JIT substitution operation. The engine
self-test still checks substitution correctness outside benchmark measurement.

The wrapper builds a separate `re2_memory_benchmark` for retained bytes. Only
that executable replaces C++ allocation functions. Run both binaries when
invoking RE2 directly. PCRE2 still excludes retained-memory rows.
See [memory measurements](SPECIALIZED_MEASUREMENT_MODES.md#memory-measurements)
for the measurement boundary of each engine.

## Hyperscan

The full C++ runner and cross-language collection require Hyperscan on
Linux x86-64. The CPU must support SSSE3. On other platforms, the runner
reports the exclusion and an explicit `--engine hyperscan` request fails.
Focused RE2 and PCRE2 runs skip the Hyperscan build on every platform.

CMake fetches [Intel Hyperscan 5.4.2.1](https://github.com/intel/hyperscan/tree/809f09b611e8da52b377481c14db575bf2625fad)
and builds a static release library in an isolated project. You don't need
to install `libhyperscan-dev`.

If you already run the C++ benchmarks on Ubuntu, add the Boost and OpenSSL headers and
the Ragel state machine compiler.

```bash
sudo apt update
sudo apt install libboost-dev libssl-dev ragel
```

For a fresh Ubuntu 24.04 setup, first install the [shared prerequisites](#shared-prerequisites).
Then install the full native toolchain. Git fetches the pinned sources.
The fat runtime build uses `nm` and `objcopy` from Binutils and `rev` from
`util-linux`.

```bash
sudo apt update
sudo apt install build-essential cmake git binutils util-linux libboost-dev libssl-dev ragel
```

Run the smoke test from the repository root to verify the build. The first
run needs network access.

```bash
./run-cpp-benchmarks.sh --engine hyperscan --smoke RegexBenchmark.emailFind
```

The [fat runtime](https://intel.github.io/hyperscan/dev-reference/getting_started.html#fat-runtime)
includes AVX2 and enables AVX-512 and AVX-512 VBMI when the compiler supports
them. The CPU selects a compatible implementation at runtime. The runner logs
the linked version, source revision, and compiled variants. Cross-language
collections save this information in `hyperscan-build.json` alongside the results.
Both 5.4.2 and 5.4.2.1 report `5.4.2`. Use the source revision
`809f09b611e8da52b377481c14db575bf2625fad` to identify 5.4.2.1.

List exclusions or run all supported workloads with these commands.

```bash
./run-cpp-benchmarks.sh --engine hyperscan --list-exclusions
./run-cpp-benchmarks.sh --engine hyperscan
```

Hyperscan scans pre-existing UTF-8 bytes in block mode. The adapter stops
at the first match for `find` and `exists`. It groups the expression and adds
`\A` for `lookingAt` or both `\A` and `\z` for `matches` and `matchesCorpus`.
Corpus trials count matching inputs. Window searches use the declared byte
range without copying the input.

Setup compiles the database for matching trials. The adapter reuses scratch
space for `findInWindow` because SafeRE calls `Pattern.find` on a pre-sliced
`Utf8Input` without creating a matcher. For other searches, each timed scan
allocates and frees scratch only when the workload requests a fresh matcher
per invocation.

Steady-state and cold compile-only trials compile the database without
scratch allocation.
`compileAndFind` and `compileAndMatches` time compilation, scratch allocation,
and the first scan together.

`PatternSetBenchmark` uses `hs_compile_multi` with a distinct ID per pattern
and `HS_FLAG_SINGLEMATCH`. Anchored sets require matches at the start of the
input. Boolean trials stop at the first match. For ID trials, setup reserves
a reusable buffer for the entire set. Each timed scan clears the buffer,
collects and sorts all matching IDs (including separate IDs for duplicate
expressions), and consumes the result by reference.

Hyperscan can report overlapping matches and multiple end positions. Counting
those events would change the meaning of repeated `find`. The planner excludes
repeated searches, captures, split, replacement, unsupported syntax, and
Java-specific compile flags.

## Go `regexp`

The Go runner uses the standard-library
[`regexp`](https://pkg.go.dev/regexp) engine.

Additional requirement:

| Tool | Requirement | Installation |
|---|---|---|
| Go | 1.21 or newer | [Go installation guide](https://go.dev/doc/install) |

Run every workload supported by the Go harness:

```bash
./run-go-benchmarks.sh
```

## Rust `regex`

The Rust runner uses the [`regex`](https://crates.io/crates/regex) crate and
the exact dependency versions pinned in `safere-benchmarks/rust/Cargo.lock`.

Additional requirement:

| Tool | Requirement | Installation |
|---|---|---|
| Rust | Rust 1.85 or newer with Cargo | [Rust installation guide](https://www.rust-lang.org/tools/install) |

Run every workload supported by the Rust harness:

```bash
./run-rust-benchmarks.sh
```

## .NET non-backtracking

The .NET runner uses
[`RegexOptions.NonBacktracking`](https://learn.microsoft.com/dotnet/api/system.text.regularexpressions.regexoptions)
with `RegexOptions.CultureInvariant`.

Additional requirement:

| Tool | Requirement | Installation |
|---|---|---|
| .NET SDK | .NET 11 SDK and runtime | [.NET installation guide](https://learn.microsoft.com/dotnet/core/install/) |

The wrapper builds the harness for `net11.0` and prints the SDK version.
The benchmark process reports its actual runtime version, including the patch.
Cross-language collections save this line in `dotnet-runtime.txt`.

Run every workload supported by the .NET adapter, or inspect its exclusions:

```bash
./run-dotnet-benchmarks.sh
./run-dotnet-benchmarks.sh --list-exclusions
```

## Smoke tests

CI runs smoke workloads for the required engines. Fast local engine self-tests verify compilation, captures, replacement,
and PCRE2 JIT generation:

```bash
./materialize-benchmark-inputs.sh
cmake -S safere-benchmarks/cpp -B safere-benchmarks/cpp/build \
  -DCMAKE_BUILD_TYPE=Release -DSAFERE_BUILD_HYPERSCAN=ON -Wno-dev
cmake --build safere-benchmarks/cpp/build --parallel
ctest --test-dir safere-benchmarks/cpp/build --output-on-failure

cd safere-benchmarks/go
go test ./...

cd ../rust
cargo test --locked --all-features

cd ../..
```

To smoke-test the actual timed workload path for one engine, supply a narrow
filter:

```bash
./run-cpp-benchmarks.sh --engine re2 RegexBenchmark.literalMatch
./run-cpp-benchmarks.sh --engine pcre2-jit RegexBenchmark.literalMatch
./run-go-benchmarks.sh RegexBenchmark.literalMatch
./run-rust-benchmarks.sh RegexBenchmark.literalMatch
./run-dotnet-benchmarks.sh --smoke
```

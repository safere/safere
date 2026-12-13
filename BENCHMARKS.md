# SafeRE 1.2.0 on curated Rebar workloads

**SafeRE String searched 1.36× faster than native C++ RE2 across 31 shared
workloads.** SafeRE began as a Java port of [RE2](https://github.com/google/re2)
and incorporates code from [RE2/J](https://github.com/google/re2j).

String had the lower median on 17 of those 31 searches. A large advantage
on the dictionary search lifted the aggregate. Without it, String was still
**1.17× faster than RE2** across the remaining 30 searches. RE2 had the edge
on compilation. String took 11% longer across 10 shared patterns.

On their respective shared searches, SafeRE String took 11% longer than
.NET's non-backtracking engine, 2.53× as long as Rust regex and 4.11× as
long as Hyperscan. String and UTF-8 Vector were close overall, but each
had large advantages on specific inputs.

Compared with a controlled rerun of 1.0.0, **1.2.0 took 11% to 15% less
time to search and about 66% less time to compile** across the three modes.
The [release comparison](#safere-120-compared-with-100) also shows where
searches slowed down.

## All 52 curated workloads at a glance

**Lower scores are better.** For each workload, Rebar divides each engine's
median time by the fastest median recorded for that workload. Each score is
the geometric mean of those ratios over the workloads the engine ran.
A score of 1.00 means the engine matched the fastest time throughout its set.

| Engine | [Search score](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/search-ranking.txt) | Searches (of 38) | [Compilation score](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/compile-ranking.txt) | Compilations (of 14) |
|---|---:|---:|---:|---:|
| Hyperscan | 1.88 | 28 | 2,632.07 | 12 |
| Rust regex | 2.49 | 38 | 40.01 | 14 |
| .NET non-backtracking | 4.90 | 34 | 469.59 | 11 |
| **SafeRE String** | 5.06 | 34 | 55.56 | 11 |
| **SafeRE UTF-8 Vector** | 5.18 | 34 | 55.10 | 11 |
| **SafeRE UTF-8** | 5.97 | 34 | 54.94 | 11 |
| C++ RE2 | 7.95 | 31 | 49.69 | 10 |
| Java HotSpot | 36.99 | 35 | 1.00 | 12 |
| RE2/J | 93.36 | 31 | 12.42 | 10 |

The table includes all 401 measurements from the nine-engine run, ordered
by search score. **Coverage varies by engine.** For example, SafeRE String
ran 34 searches and RE2 ran 31. Dividing their scores would give a different
answer from comparing their 31 shared searches. Use the [search](#search)
and [compilation](#compilation) tables for direct comparisons.

This report covers curated Rebar workloads only. We use Rebar as a holdout
for reporting. SafeRE's own suite and the external OpenJDK-derived suite
are outside the scope of this report.

[Run archive and reproduction steps](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/README.md) ·
[Original measurements](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/measurements.csv) ·
[Median times by workload](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/medians.csv) ·
[All pairwise comparisons](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/pairs.csv) ·
[Aggregates and sensitivity checks](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/summary.csv)

## How to read the pairwise comparisons

Each cell gives the **geometric mean of SafeRE time / comparison engine time**
and, in parentheses, the number of workloads where SafeRE had a lower median.
Below 1 favors SafeRE. Each shared workload name and model gets equal weight,
regardless of input size, time or sample count. We use the rounded medians
in Rebar's CSV. Ties count for neither side. All three modes have identical
coverage, so each row has one shared count.

HotSpot and RE2/J share SafeRE's
JVM and JMH settings. The remaining engines give cross-runtime context.

## Search

Rebar recorded 299 measurements on 38 searches. Each SafeRE mode ran 18
match counts, nine sums of match lengths, one capture count, one line search
and five line searches with captures. Inputs ranged from 100 to 32,514,634
bytes. Each time covers the search workload with a compiled pattern.

| Comparison engine | Shared | String | UTF-8 | UTF-8 Vector |
|---|---:|---:|---:|---:|
| Java HotSpot | 34 | 0.158 (29) | 0.186 (27) | 0.161 (27) |
| RE2/J | 31 | 0.0625 (31) | 0.0711 (29) | 0.0608 (29) |
| RE2 | 31 | 0.734 (17) | 0.835 (16) | 0.714 (17) |
| Rust regex | 34 | 2.529 (5) | 2.984 (5) | 2.588 (5) |
| .NET non-backtracking | 33 | 1.106 (15) | 1.309 (12) | 1.131 (14) |
| Hyperscan | 24 | 4.114 (5) | 4.725 (4) | 3.867 (4) |

Against Java HotSpot, String searched 6.34× faster across 34 workloads.
The single-pattern dictionary search took 91.52 µs with String, 12.93 ms
with RE2 and 838.86 ms with HotSpot. Without that search, the ratios to RE2
rise to 0.857, 0.979 and 0.833 in table order across 30 workloads. The
UTF-8 result in particular is close to parity. Removing both the lowest and
highest String/HotSpot ratios instead gives 0.181 across 32 searches.

### Choosing a SafeRE input mode

String and UTF-8 use the SWAR scanner. Vector uses the vector scanner on
UTF-8. The runner decodes String input or validates UTF-8 bytes before
timing. UTF-8 uses borrowed byte views. Include conversion costs separately
if the application needs them.

| Numerator / denominator | Shared | Ratio | Lower / tied / higher |
|---|---:|---:|---:|
| String / UTF-8 | 34 | 0.847 | 22 / 0 / 12 |
| String / UTF-8 Vector | 34 | 0.977 | 21 / 0 / 13 |
| UTF-8 Vector / UTF-8 | 34 | 0.867 | 16 / 2 / 16 |

Two English searches explain most of Vector's aggregate gain over UTF-8.
Without the first two rows below, Vector / UTF-8 is **0.994 across 32 searches**.
The Russian alternation favors String. Even on the same Python source file,
the tweaked Ruff search favors String and the quick AWS key search favors Vector.

| Search | Input bytes | String (µs) | UTF-8 (µs) | Vector (µs) |
|---|---:|---:|---:|---:|
| English literal, ignore case | 899,232 | 370.18 | 558.08 | 82.56 |
| English alternation, case sensitive | 899,232 | 2,320 | 2,650 | 172.29 |
| Russian alternation, case sensitive | 1,570,556 | 3,060 | 8,500 | 8,570 |
| Ruff, tweaked | 32,514,634 | 54,760 | 109,710 | 107,020 |
| AWS keys, quick | 32,514,634 | 55,710 | 43,020 | 41,940 |

### Strongest and weakest searches

For each mode, we divide its median by the lowest median among the
non-SafeRE engines present on that workload. The smallest and largest ratios
identify the [relative strengths and weaknesses](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/relative.csv).
The reference engine and eligible field can change from row to row.

| Mode | Strongest search | Ratio to reference | Weakest search | Ratio to reference |
|---|---|---:|---|---:|
| String | Long Russian words | 0.490 (.NET) | Cloudflare, simplified long | 76.93 (Rust) |
| UTF-8 | Cloudflare, original | 0.890 (RE2) | Chinese alternation | 100.31 (.NET) |
| UTF-8 Vector | Unstructured text to JSON | 0.939 (HotSpot) | Chinese alternation | 101.89 (.NET) |

On the 107-byte Cloudflare original, UTF-8 took 315 ns and RE2 took 354 ns.
On the 10,001-byte simplified case, String took 20.77 µs, Rust took 270 ns
and HotSpot took 157.29 ms. For the Chinese alternation, all modes counted
207 matches. .NET took 31.8 µs and SafeRE took 2.39 to 3.24 ms.

## Compilation

Rebar recorded 102 measurements on 14 compilation workloads. Each SafeRE
mode compiled 11 single patterns. The timed Java method returns a fresh
compiled pattern. Verification runs outside it. These warmed compilation
times exclude JVM startup and the first search.

| Comparison engine | Shared | String | UTF-8 | UTF-8 Vector |
|---|---:|---:|---:|---:|
| Java HotSpot | 11 | 55.557 (0) | 54.937 (0) | 55.096 (0) |
| RE2/J | 10 | 4.456 (1) | 4.423 (1) | 4.437 (1) |
| RE2 | 10 | 1.114 (3) | 1.105 (4) | 1.109 (4) |
| Rust regex | 11 | 0.729 (9) | 0.721 (9) | 0.723 (9) |
| .NET non-backtracking | 10 | 0.144 (9) | 0.143 (9) | 0.143 (9) |
| Hyperscan | 9 | 0.00751 (9) | 0.00740 (9) | 0.00746 (9) |

All modes call the same SafeRE compiler. Across 11 patterns, String / UTF-8
was 1.011, String / Vector was 1.008 and Vector / UTF-8 was 1.003.
This run gives little reason to choose a scanner based on compilation time.

String took 55.56× as long as HotSpot across 11 patterns. HotSpot had the
lowest median on every shared compilation. Using the same
relative measure as for search, all modes were strongest on the Veryl lexer
and weakest on the capitals bounded repeat.

| Pattern | HotSpot (µs) | String (µs) | UTF-8 (µs) | Vector (µs) | Ratios to HotSpot in mode order |
|---|---:|---:|---:|---:|---|
| Veryl lexer | 11.17 | 201.47 | 197.38 | 197.63 | 18.04, 17.67, 17.69 |
| Bounded repeat, capitals | 0.122 | 128.38 | 126.98 | 128.51 | 1,052, 1,041, 1,053 |

The capitals ratio reflects a very small HotSpot time. The dictionary had
the highest absolute SafeRE cost at 5.61 to 5.83 ms. It was the only pattern
all three modes compiled faster than RE2/J (14.02 ms). Removing the lowest
and highest String/HotSpot ratios leaves 45.40 across nine patterns.

## SafeRE 1.2.0 compared with 1.0.0

We reran the released 1.0.0 JAR with the same Rebar revision, workload
definitions, Java runner, OpenJDK build, JMH settings and scanners as 1.2.0.
Only the Maven dependency version changed in the isolated checkout.
All 135 preflight checks passed. All 135 timed results paired by workload
name, model and SafeRE mode. These results are separate from the nine-engine
rankings.

Each ratio is **1.2.0 median time / 1.0.0 median time**. Below 1 means
1.2.0 took less time. Each workload has equal weight in the geometric mean.
Faster, tied and slower counts compare the recorded medians. We ran each
release once, at different times on the same host. Samples within a run
cannot establish whether the differences will repeat across runs.

[1.0.0 measurements](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/1.0.0/measurements.csv) ·
[All 135 pairs](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/release-pairs.csv) ·
[Release aggregates](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/release-summary.csv) ·
[Rerun evidence](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/README.md#controlled-100-rerun)

### Search changes

| Mode | Searches | Time ratio | Less time | Faster / tied / slower |
|---|---:|---:|---:|---:|
| String | 34 | 0.850 | 15.0% | 23 / 0 / 11 |
| UTF-8 | 34 | 0.891 | 10.9% | 22 / 1 / 11 |
| UTF-8 Vector | 34 | 0.858 | 14.2% | 22 / 1 / 11 |

The table shows the largest relative improvement and regression in each
mode. All three modes took longer to count matches of `[A-Za-z]{8,13}`
in the English text.

| Mode | Search workload | 1.0.0 | 1.2.0 | Time ratio |
|---|---|---:|---:|---:|
| String | `11-unstructured-to-json/extract` | 416.26 µs | 125.95 µs | 0.303 |
| UTF-8 | `14-quadratic/10x` | 898.05 µs | 205.82 µs | 0.229 |
| UTF-8 Vector | `14-quadratic/10x` | 896.00 µs | 214.27 µs | 0.239 |
| String | `10-bounded-repeat/letters-en` | 366.08 µs | 1.13 ms | 3.087 |
| UTF-8 | `10-bounded-repeat/letters-en` | 399.87 µs | 1.12 ms | 2.801 |
| UTF-8 Vector | `10-bounded-repeat/letters-en` | 398.85 µs | 1.01 ms | 2.532 |

Input size mattered on the quadratic iteration workload. String improved
from 658.43 to 209.15 µs on 1,000 characters, but took 44.42 µs on 200
characters, up from 32.03 µs. Removing each mode's largest improvement
and regression leaves ratios of 0.843, 0.897 and 0.863 in table order
across 32 searches.

### Compilation changes

**Every compilation median fell.** The two bounded-repeat patterns had
the largest relative improvements in all three modes. Without those two,
1.2.0 still took about 47% less time across the other nine patterns.

| Mode | Patterns | Time ratio | Less time | Ratio without bounded repeats |
|---|---:|---:|---:|---:|
| String | 11 | 0.339 | 66.1% | 0.537 |
| UTF-8 | 11 | 0.335 | 66.5% | 0.530 |
| UTF-8 Vector | 11 | 0.337 | 66.3% | 0.533 |

| Mode | Compilation workload | 1.0.0 | 1.2.0 | Time ratio |
|---|---|---:|---:|---:|
| String | `10-bounded-repeat/compile-context` | 2.89 ms | 114.43 µs | 0.0396 |
| UTF-8 | `10-bounded-repeat/compile-context` | 2.89 ms | 113.28 µs | 0.0392 |
| UTF-8 Vector | `10-bounded-repeat/compile-context` | 2.88 ms | 113.54 µs | 0.0394 |
| String | `10-bounded-repeat/compile-capitals` | 2.79 ms | 128.38 µs | 0.0460 |
| UTF-8 | `10-bounded-repeat/compile-capitals` | 2.80 ms | 126.98 µs | 0.0454 |
| UTF-8 Vector | `10-bounded-repeat/compile-capitals` | 2.79 ms | 128.51 µs | 0.0461 |

The largest absolute saving came from `12-dictionary/compile-single`.
String went from 14.56 to 5.72 ms, UTF-8 from 14.43 to 5.83 ms and
Vector from 14.35 to 5.61 ms.

## Nine-engine coverage and limits

- All 401 planned combinations completed without errors or count mismatches.
  The [plan](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/plan.csv) records each selection. SafeRE omits the
  multi-pattern Veryl, dictionary and Nosey Parker searches and the two
  multi-pattern compilations. Its pattern set returns matching IDs without
  the occurrence counts or offsets these searches need. Nosey Parker's
  single pattern exceeds SafeRE's repetition limit.
- Rebar checks engine-specific expected results. Hyperscan can report
  overlapping match ends. On ASCII dates its expected span sum is 547,662
  versus 111,817 for SafeRE. Reporting ends also differs from repeating
  leftmost searches. Removing the three quadratic iteration searches
  changes String / Hyperscan from 4.114 to 3.185 across 21 searches.
- Unicode versions, word classes and case folding can change which text
  matches. Span units can change totals even for identical matches. On all
  Russian words, String sums 53,960 UTF-16 units and UTF-8 sums 107,391 bytes.
  Even on English words, .NET expects 56,601 and SafeRE expects 56,691.
  Shared names alone do not guarantee identical work.
- The .NET runner raised the automaton limit from 10,000 to 50,000 nodes
  to accommodate Nosey Parker. Results reflect that configuration.
- HotSpot's Nosey Parker search (42.41 s) and Hyperscan's Unicode date
  compilation (3.01 s) each yielded one sample. Neither establishes
  variability. Only the latter enters a SafeRE pair. Without it, the three
  Hyperscan compilation ratios are 0.00961, 0.00950 and 0.00959 across eight
  patterns. No confidence intervals across runs or JVM forks are available.
  Treat close results as provisional.

## Environment and timing

Both runs used an Intel Core i7-11700K under WSL2 with 15 GiB visible RAM.
All Java runners used OpenJDK 26.0.2 and JMH 1.37 SampleTime with one fork
and one thread per workload. Rebar ran one benchmark at a time with 1.5 s
warmup, 3 s measurement, limits of 1,000,000 iterations per phase and a
300 s timeout per invocation. JMH uses one timed iteration per phase.
Its measurement limit caps exported samples.

SafeRE 1.2.0 corresponds to release commit
`c3b11888b19900ac36cb75d3c282316d1a03fa8a` (2026-12-12T00:29:23Z).
Both runs used the safere/rebar fork at commit
[`c04b3d1c45efdf9127262d3553846ed2757343c8`](https://github.com/safere/rebar/commit/c04b3d1c45efdf9127262d3553846ed2757343c8).
The other engines were RE2/J 1.9, RE2 2026-12-08, Rust regex 1.13.2,
.NET 11.0.1 non-backtracking and Hyperscan 5.4.2.1 (reports 5.4.2).
The [environment record](benchmark-results/published/c3b11888b19900ac36cb75d3c282316d1a03fa8a/raw/environment.txt) includes rustc 1.97.1,
GCC 13.3.0 and the loaded Hyperscan library hash.

## Why we use Rebar

[Rebar](https://github.com/BurntSushi/rebar) is an open-source benchmark
suite for comparing regex engines across languages. BurntSushi, the author
of Rust's [regex crate](https://github.com/rust-lang/regex), created Rebar
to track that engine's performance and compare it with other engines.
Other researchers have used it too. The [RE# evaluation at POPL 2025](https://www.microsoft.com/en-us/research/wp-content/uploads/2025/01/popl25-p2-final.pdf#page=19)
used Rebar's curated suite to compare RE# with existing engines.

We chose Rebar because it is a high-quality suite developed independently
of SafeRE. By using the full set of workloads that upstream selected for
its own report, we avoid choosing benchmarks that favor SafeRE.

Rebar's
[methodology](https://github.com/BurntSushi/rebar/blob/463d00f31887e84c38467805b9e3122c314b9521/METHODOLOGY.md)
explains how it measures each task. The public workload definitions specify
the pattern, input, operation and expected result. Rebar checks the result
before accepting a timing. For example, readers can see exactly where a
workload expects different span totals for UTF-8 and UTF-16.

**We treat Rebar as a holdout set.** Under our [optimization policy](safere-benchmarks/PERFORMANCE_GUIDE.md#key-rules),
we optimize SafeRE only against workloads in SafeRE's own benchmark suite.
We keep Rebar workloads and inputs out of that suite and do not use Rebar
results to guide optimization. This lets us check whether improvements
carry over to workloads chosen by another project.

“Curated” means the [subset upstream chose for its own report](https://github.com/BurntSushi/rebar/tree/463d00f31887e84c38467805b9e3122c314b9521/benchmarks/definitions/curated).
We included all 52 workloads across 14 families, from literal searches and
log extraction to Unicode word matching and repeated searches on adversarial
inputs. Rebar's author [documents the risk of selection bias](https://github.com/BurntSushi/rebar/blob/463d00f31887e84c38467805b9e3122c314b9521/BIAS.md).
For example, familiar workloads may favor Rust regex if its author has
already optimized for them. The mix also gives no indication of how often
each task occurs in a particular application.

### What changed in our fork

We [forked Rebar](https://github.com/safere/rebar/tree/c04b3d1c45efdf9127262d3553846ed2757343c8)
to add SafeRE and improve how Rebar measures Java regex engines.
We kept the patterns, inputs and operations from
[upstream's curated suite](https://github.com/BurntSushi/rebar/tree/463d00f31887e84c38467805b9e3122c314b9521/benchmarks/definitions/curated)
unchanged.

- **Java timing.** We added SafeRE and RE2/J runners and moved HotSpot
  from a manual timing loop to the same [JMH harness](https://github.com/safere/rebar/blob/c04b3d1c45efdf9127262d3553846ed2757343c8/engines/java-common/README.md).
  The runners share String workload code and warmup settings. JMH consumes
  each compiled pattern, which reduces the risk that the JVM discards unused
  work. Verification searches run outside the timed compilation.
- **Result checks.** We added expected counts for differences in Unicode
  semantics and span units. We also fixed .NET's Unicode flag parsing and
  line splitting. The RE2 runner now rejects failed compilations, and the
  Hyperscan runner reports unexpected scan errors during grep. These checks
  help prevent invalid work from appearing as a fast result.
- **Coverage.** We enabled more compatible engine and workload combinations.
  The longer timeout and higher .NET automaton limit described above let
  more engines run Nosey Parker. These changes affect which results we can
  report. They do not increase the precision of individual timings.

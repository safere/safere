# Specialized benchmark measurement modes

Specialized workloads use the same declarations, capability join, stable trial IDs, and
materialized inputs as ordinary cross-engine workloads. Separate runners exist only where the
measurement boundary requires different JMH or process machinery.

| Declared mode or constraint | Generic runner | Boundary |
| --- | --- | --- |
| `averageTime` or `compileOnly` | `CrossEngineBenchmark`, `CrossEngineScalingBenchmark` | Normal forked JMH execution |
| `noFork` | `CrossEngineNoForkBenchmark` | In-process JMH execution (`-f 0`) |
| `singleShotColdStart` | `CrossEngineColdStartBenchmark`; native C++, Go, and Rust runners | One invocation in each fresh process |
| SafeRE-specific `averageTime` operation | `SpecializedBenchmark` | One operation adapter selected from the plan |
| `retainedMemory` | `MemoryBenchmark` and native runners | Live bytes or, for Go, cumulative bytes allocated |

`run-java-benchmarks.sh` obtains each runner's trial parameter values from the plan. No-fork
scheduling therefore depends on the `noFork` constraint, not on a benchmark family or class-name
substring. Cold-start setup resolves the declaration and prepares any inputs. It compiles
untimed for a first-use-only operation. In a compile-only or compile-plus-first-use operation,
the target pattern compiles in the single timed invocation. The optional `precompileAscii`
constraint adds one untimed compilation of an unrelated ASCII literal to the setup.

The C++, Go, and Rust runners execute native `singleShotColdStart` rows in a fresh child for
each sample (one for smoke, five for a normal trial). The parent selects the exact pattern from
the materialized plan, requires an empty option list, and passes the pattern to the child. The
child starts its timer immediately before compilation and sends the elapsed time back after
compilation. Process launch, executable loading, manifest parsing, corpus materialization, and
result transport are outside the timed interval. PCRE2 JIT's interval includes both
`pcre2_compile` and `pcre2_jit_compile` with `PCRE2_JIT_COMPLETE`; the child checks that JIT code
was generated.
Unsupported flag sets and properties remain durable plan exclusions. These cold measurements
are cross-runtime startup context and must stay separate from steady-state compile and match
aggregates.

The schema also validates `subprocessMemory`. The current suite has no RSS or other
subprocess-memory workload, so there is no active runner invocation for that mode. Process launch,
output capture, and OS-specific resident-set observation are measurement infrastructure rather
than a hidden workload; a future declaration using this mode must add its generic process observer
before it can be included in the implemented-operation set.

## Specialized operations

The generic SafeRE-specific runner implements PatternSet matching, direct UTF-8 capture bounds,
decode-inclusive UTF-8 matching, byte-native replacement, borrowed UTF-8 windows, UTF-8 view
construction, static pattern analysis, and diagnostics listener modes. Retained-memory execution
covers compiled patterns, working memory and DFA cache growth. Cases, patterns, parameters, inputs,
listener choices, anchors, and timing boundaries are all declared in `benchmark-data.json`.

`CrosscheckOverheadBenchmark` is the only remaining non-generic JMH class. It measures optional
crosscheck instrumentation rather than a regex workload and remains excluded from normal benchmark
collection. Allocation profiling is applied to declared generic trials by
`run-java-memory-benchmarks.sh --declared`; cold-start trials use
`CrossEngineColdStartBenchmark`.

## Memory measurements

The Java allocation runner measures bytes allocated per operation with JMH's
GC profiler. The default uses the standard timing schedule. Use `--publish` for
the previous longer allocation schedule. Trials marked `noFork` run in the
launcher JVM. The collector runs the default and Vector providers separately.

The `compile` rows measure live bytes before any search, except for Go,
which reports cumulative allocations during compilation.
`workingMemory` starts with a fresh compiled pattern and prepared input.
It measures additional live state after `count` unanchored searches from
the start of the same input.

Java reuses a matcher and resets it between calls to `Matcher.find()`. A
successful call makes the whole match's start and end (group 0) available.
SafeRE can retain extra DFA state to locate those bounds. C++ RE2 requests
no match slots, Rust and .NET use `is_match` and `IsMatch`, respectively,
and Hyperscan stops at the first callback. These searches only test whether
a match exists.

Compare the one-search and eight-search rows for the same engine and pattern
to see how much more state remains after reuse. These are independent samples. The
eight-search value includes the initial working state. A repeated search can
reuse the same cache entries. This workload does not estimate peak memory
or the maximum size of a cache.

| Engine | `compile` measurement | Additional working memory |
|---|---|---|
| SafeRE, JDK, RE2/J | Median heap delta per compiled pattern after GC | Retained matcher, cursor adapter and changes to per-pattern caches after resetting and reusing the matcher |
| .NET NonBacktracking | Median managed heap delta per Regex after GC | State kept by each Regex after IsMatch |
| Rust regex | Live bytes requested from the global allocator | Net change after is_match, including search caches |
| C++ RE2 | Live C++ new requests including the RE2 object | Net change after Match, including lazy DFA state |
| Go `regexp` | Change in `runtime.MemStats.TotalAlloc` across compilation, including temporary allocations freed before sampling | No `workingMemory` rows |
| Hyperscan | Database size from hs_database_size | One reusable scratch block from hs_scratch_size |

The Java compile rows use a single SafeRE representation because compilation
has no input. The Java working rows also exercise both UTF-8 providers.
The original SafeRE DFA cache growth workload still scans all matches separately.
Heap deltas include runtime object layout and can be noisy. Allocator counts
exclude allocator overhead and stack storage. The Hyperscan API reports engine
structures directly. Compare the values as estimates with different boundaries.

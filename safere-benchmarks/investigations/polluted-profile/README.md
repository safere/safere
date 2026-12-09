# Polluted-profile dispatch overhead

[Issue #1354](https://github.com/safere/safere/issues/1354) investigates
megamorphic interface dispatch in SafeRE when applications use `String`,
bounded region, and `Utf8Input` inputs across multiple pattern families in one
JVM.

## Mechanism

HotSpot records at most two receiver types per call site (`TypeProfileWidth=2`),
keyed by callee bytecode index. In a single-workload JMH fork, only one
`InputScanner` or start-accelerator implementation reaches a loop, so C2
inlines the call monomorphically. When `StringInputScanner`,
`StringRegionInputScanner`, and `Utf8InputScanner` all execute in the same JVM,
shared `invokeinterface` sites in `Dfa` drop to megamorphic itable calls on
every character, and polymorphic `policy()` calls on start accelerators become
virtual calls on every `find()`.

## Protocol

`PollutedProfileBenchmark` compares two forked JVM conditions per trial:

- `clean`: no pollution; the JVM sees only the timed workload. A same-JVM guard
  in `ProfilePolluter` fails setup if a `clean` trial runs after `pollute()` in
  the same JVM (catching `-f 0` mistakes).
- `polluted`: `@Setup(Level.Trial)` runs `ProfilePolluter.pollute(Mode.FULL, ...)`
  through SafeRE's public API before touching the timed pattern, exercising all
  three input substrates (`String`, `Matcher.region`, and `Utf8Input`), all five
  public operations (`find`, `matches`, `lookingAt`, `replaceAll`, `split`), all
  runner families, start accelerators, reject prefilters, and both Latin-1 and
  UTF-16 strings.

Two optional ablation values, `pollutedAscii` (Latin-1 SafeRE pollution only)
and `pollutedUtf16` (JDK `String` Latin-1/UTF-16 coder pollution with zero
SafeRE calls), separate SafeRE interface dispatch from JDK Compact Strings
effects.

Setup validates every workload against `java.util.regex` using a separately
compiled SafeRE pattern before compiling the timed pattern. All inputs are
synthetic recipes declared in `benchmark-data.json`.

## Invocation

Run the protocol test:

```bash
mvn -pl safere-benchmarks -am -Dbenchmark.investigation=polluted-profile \
  -Dexec.skip=true -Dtest=PollutedProfileProtocolTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Run a subset of trials with the shared Java benchmark wrapper:

```bash
./run-java-benchmarks.sh --long --fastbuild \
  --investigation polluted-profile \
  '^org\.safere\.benchmark\.PollutedProfileBenchmark\.run$' -- \
  -p 'pollutedTrial=PollutedProfile.dfa.pure@safere-string,PollutedProfile.dfa.pure@safere-utf8' \
  -p 'profile=clean,polluted'
```

To inspect C2 inlining decisions on a single diagnostic fork without
interleaved `PrintInlining` output:

```bash
./run-java-benchmarks.sh --fastbuild \
  --investigation polluted-profile \
  '^org\.safere\.benchmark\.PollutedProfileBenchmark\.run$' -- \
  -f 1 -wi 2 -i 2 -w 500ms -r 500ms \
  -jvmArgsAppend '-XX:+UnlockDiagnosticVMOptions -XX:+LogCompilation -XX:LogFile=benchmark-results/polluted-compile.log -XX:+PrintCompilation' \
  -p 'pollutedTrial=PollutedProfile.dfa.pure@safere-string' \
  -p 'profile=polluted'
```

## Limitations

- `ProfilePolluter` uses only SafeRE's public API, so the protocol test
  verifies strategy coverage via `SafeReMatchDiagnostics` rather than internal
  runner or scanner class names.
- Diagnostics are enabled only in `PollutedProfileProtocolTest`, never in timed
  trials.
- `ProfilePolluter.CORPUS` overlaps the timed regex `(?m)[a-z]+[0-9]{3}$` used
  by `dfa.pure` and `dfa.region`, which measures a worst-case mixed-substrate
  profile rather than a single-substrate workload.
- Results are written under ignored `benchmark-results/`.

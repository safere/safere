<img src="assets/safere-logo-compact.png" alt="SafeRE logo" width="400">

**Safe, correct, and fast regular expressions for Java.**

- **Safe:** Guaranteed linear-time matching for a fixed compiled pattern.
  SafeRE's finite automata prevent catastrophic backtracking by construction,
  blocking [regular expression denial-of-service (ReDoS) attacks](https://en.wikipedia.org/wiki/ReDoS)
  that exploit it.
- **Correct:** Built for production use, targeting `java.util.regex` compatibility
  within that guarantee. Extensive [validation](docs/TESTING.md) includes JDK
  differential testing, exhaustive sweeps, continuous fuzzing through OSS-Fuzz,
  and regression coverage.
- **Fast:** SafeRE is competitive with leading native regex engines such as
  C++ RE2. On [Rebar](https://github.com/BurntSushi/rebar)'s curated searches,
  the SafeRE 1.2.0 String API was 1.36× faster than RE2 across 31 shared
  workloads and 6.34× faster than the JDK regex engine across 34. See the
  [performance results](#performance) for comparisons and tradeoffs.

Features include:

- Java-style `Pattern` and `Matcher` APIs, including named captures and replacement.
- Unicode properties, case folding, and grapheme matching.
- [Direct UTF-8 input](docs/UTF8.md) for applications that already own text as bytes.
- [Multi-pattern matching](docs/PATTERN_SET.md) for checking a set of rules.
- [Diagnostics](docs/DIAGNOSTICS.md) for inspecting patterns and observing execution.

SafeRE supports a subset of Java regex syntax. Backreferences, lookaround,
atomic groups, `\G`, `\C`, and possessive quantifiers over consuming operands
are rejected. Counted repetitions are limited to 1000, and nested repetitions
have an expansion limit. `CANON_EQ`, `Matcher.hitEnd()`, and `Matcher.requireEnd()`
are unsupported. See [syntax and compatibility](docs/SYNTAX.md) before
migrating an application.

## Installation

Requires **Java 21 or later**. Releases are available on
[Maven Central](https://central.sonatype.com/artifact/org.safere/safere).

Maven:

```xml
<dependency>
  <groupId>org.safere</groupId>
  <artifactId>safere</artifactId>
  <version>1.2.0</version>
</dependency>
```

Gradle (Kotlin DSL):

```kotlin
implementation("org.safere:safere:1.2.0")
```

Gradle (Groovy DSL):

```groovy
implementation 'org.safere:safere:1.2.0'
```

See the [installation guide](docs/INSTALLATION.md) for development snapshots
and building from source, and [releases](https://github.com/safere/safere/releases)
for release notes.

## Usage

```java
import org.safere.Matcher;
import org.safere.Pattern;

Pattern pattern = Pattern.compile("(?<user>\\w+)@(?<domain>\\w+\\.\\w+)");
Matcher matcher = pattern.matcher("contact user@example.com for info");

if (matcher.find()) {
  System.out.println(matcher.group());         // user@example.com
  System.out.println(matcher.group("user"));   // user
  System.out.println(matcher.group("domain")); // example.com
}
```

Use `find()` to search, `matches()` to match the whole input, and `lookingAt()`
to match from the beginning. Compiled patterns are reusable and thread-safe;
matchers hold mutable state and must not be shared between threads.
`Pattern.compile` does more work than in `java.util.regex`, so compile each
pattern once and reuse it; see [Using SafeRE efficiently](docs/EFFICIENT_USE.md).

For supported uses of `java.util.regex`, migration starts with changing the
`Pattern` and `Matcher` imports. The [migration guide](docs/MIGRATION.md)
explains compatibility checks and the crosscheck tool for comparing both engines
in your application's tests.

## Documentation

- [Syntax, flags, and Unicode behavior](docs/SYNTAX.md)
- [Migration from java.util.regex](docs/MIGRATION.md)
- [Intentional compatibility differences](INTENTIONAL_DIVERGENCES.md)
- [Direct UTF-8 matching](docs/UTF8.md)
- [Multi-pattern matching](docs/PATTERN_SET.md)
- [Pattern analysis and runtime diagnostics](docs/DIAGNOSTICS.md)
- [Using SafeRE efficiently: compiling, caching, and writing efficient patterns](docs/EFFICIENT_USE.md)
- [All guides](docs/README.md), including architecture and contributor workflows

## Performance

We compared the **String API** in SafeRE 1.2.0 with six other engines on
[Rebar's curated searches](BENCHMARKS.md#search). Each ratio is the geometric
mean of SafeRE's median search time divided by the other engine's median,
with equal weight for each shared workload. Search times exclude input
preparation and pattern compilation.

| Compared with | Shared searches | SafeRE / competitor time | SafeRE search performance |
|---|---:|---:|---|
| JDK `java.util.regex` | 34 | 0.158 | 6.34× faster |
| RE2/J | 31 | 0.0625 | 16.0× faster |
| C++ RE2 | 31 | 0.734 | 1.36× faster |
| Rust `regex` | 34 | 2.529 | Takes 2.53× as long |
| .NET non-backtracking | 33 | 1.106 | Takes 11% longer |
| Hyperscan | 24 | 4.114 | Takes 4.11× as long |

SafeRE had the lower median on **17 of 31** searches shared with C++ RE2.
Without the dictionary search, SafeRE was still 1.17× faster across the
other 30 searches. SafeRE took 11% longer than RE2 to
[compile](BENCHMARKS.md#compilation) the 10 shared patterns.

The Java engines used the same JVM build and JMH settings. Comparisons across
runtimes provide context. Engines can report different matches, particularly
Hyperscan, which can report overlapping match ends. These results come from
one run. The [benchmark report](BENCHMARKS.md) covers workload differences,
timing methods and raw measurements.

See [running benchmarks](safere-benchmarks/README.md) to measure your workloads.
For guidance on compiling, caching, and using patterns efficiently, see
[Using SafeRE efficiently](docs/EFFICIENT_USE.md).

## Support and contributing

Use [GitHub issues](https://github.com/safere/safere/issues) for questions,
bug reports, and feature requests. For a matching bug, include the pattern,
input, flags, operation sequence, expected result, and SafeRE/JDK versions.
A minimal reproducer or crosscheck trace is especially helpful.

Contributions are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) for build
requirements, tests, formatting, and pull request guidance. Discuss substantial
API or design changes in an issue before implementing them.

## License and acknowledgments

SafeRE began as a Java port of [RE2](https://github.com/google/re2) and
incorporates code from [RE2/J](https://github.com/google/re2j). It has since
evolved independently, with a focus on Java compatibility, JVM performance,
and direct UTF-8 matching.

SafeRE is licensed under the **BSD 3-Clause License**. It contains code derived
from RE2 and RE2/J, including parser, API, and test code. See [LICENSE](LICENSE)
for the complete terms and attribution, and the
[testing guide](docs/TESTING.md#tests-ported-from-re2-and-re2j) for test provenance.

RE2 is Copyright (c) 2009 The RE2 Authors. All rights reserved.
RE2/J is Copyright (c) 2009 The Go Authors. All rights reserved.
Modifications and Java port: Copyright (c) 2026 Eddie Aftandilian.

The [RE2](https://github.com/google/re2),
[Go regexp](https://pkg.go.dev/regexp), and
[RE2/J](https://github.com/google/re2j) projects provide the foundation for
this work. Russ Cox's [regular expression matching articles](https://swtch.com/~rsc/regexp/regexp1.html)
explain the algorithms behind RE2's approach.

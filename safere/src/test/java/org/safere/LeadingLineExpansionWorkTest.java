// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Work bounds for leading expansions over a class that excludes only a few code points. */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class LeadingLineExpansionWorkTest {

  @ParameterizedTest
  @ValueSource(strings = {".*X![0-9]", ".*?X![0-9]", "[^;]*X![0-9]", "(.*)X![0-9]"})
  void tinyUtf8ExistenceDoesNotAddScanningToNativeVerification(String regex) {
    Pattern pattern = Pattern.compile(regex);
    for (boolean expected : new boolean[] {false, true}) {
      byte[] bytes = (expected ? "X!7" : "X!-7").getBytes(UTF_8);
      long nativeWork =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            Dfa.SearchResult result =
                pattern
                    .forwardFirstMatchDfa()
                    .doSearch(new Utf8InputScanner(bytes), 0, false, false, true);
            assertThat(result).isNotNull();
            assertThat(result.matched()).isEqualTo(expected);
          });
      for (boolean diagnostics : new boolean[] {false, true}) {
        long work =
            WorkCounter.countWithForwardDfaStepsForTesting(() -> {
              boolean found =
                  diagnostics
                      ? pattern.findWithDiagnostics(new Utf8InputScanner(bytes))
                      : pattern.find(Utf8Input.trusted(bytes));
              assertThat(found).isEqualTo(expected);
            });
        assertThat(work)
            .as("%s expected=%s diagnostics=%s", regex, expected, diagnostics)
            .isLessThanOrEqualTo(nativeWork);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".*error: \\w+",
        ".*?error: \\w+",
        "[^;]*error: \\w+",
        "(.*)error: \\w+",
        "(.*error): \\w+",
        ".*(?:error|fatal|panic):? \\w+"
      })
  void utf8ExistenceDoesNotTraverseTheLeadingRunInTheDfa(String regex) {
    Pattern pattern = Pattern.compile(regex);
    String suffix = " error: disk";
    for (int repetitions : new int[] {64, 512}) {
      byte[] bytes = ("abcdefghijklmnopqrstuvwxyz".repeat(repetitions) + suffix).getBytes(UTF_8);
      for (boolean diagnostics : new boolean[] {false, true}) {
        long steps =
            WorkCounter.countForwardDfaStepsForTesting(() -> {
              boolean found =
                  diagnostics
                      ? pattern.findWithDiagnostics(new Utf8InputScanner(bytes))
                      : pattern.find(Utf8Input.trusted(bytes));
              assertThat(found).isTrue();
            });
        // Only the literal and its tail need DFA verification for an existence-only search.
        assertThat(steps)
            .as("%s diagnostics=%s", regex, diagnostics)
            .isLessThan(4L * suffix.length());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".*error: \\w+",
        ".*?error: \\w+",
        "[^;]*error: \\w+",
        "(.*)error: \\w+",
        "(.*error): \\w+",
        ".*(?:error|fatal|panic):? \\w+"
      })
  void stringPredicateDoesNotTraverseTheLeadingRunInTheDfa(String regex) {
    Pattern pattern = Pattern.compile(regex);
    String suffix = " error: disk";
    for (int repetitions : new int[] {64, 512}) {
      String input = "abcdefghijklmnopqrstuvwxyz".repeat(repetitions) + suffix;
      long steps =
          WorkCounter.countForwardDfaStepsForTesting(
              () -> assertThat(pattern.asPredicate().test(input)).isTrue());
      // Only the literal and its tail need DFA verification for an existence-only search.
      assertThat(steps).as(regex).isLessThan(4L * suffix.length());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {".*X![0-9]", ".*?X![0-9]", "[^;]*X![0-9]", "(.*)X![0-9]"})
  void tinyStringPredicateDoesNotAddScanningToNativeVerification(String regex) {
    Pattern pattern = Pattern.compile(regex);
    for (boolean expected : new boolean[] {false, true}) {
      String input = expected ? "X!7" : "X!-7";
      long nativeWork =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            Dfa.SearchResult result =
                pattern
                    .forwardFirstMatchDfa()
                    .doSearch(new StringInputScanner(input), 0, false, false, true);
            assertThat(result).isNotNull();
            assertThat(result.matched()).isEqualTo(expected);
          });
      long work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.asPredicate().test(input)).isEqualTo(expected));
      assertThat(work).as("%s expected=%s", regex, expected).isLessThanOrEqualTo(nativeWork);
    }
  }

  /**
   * A narrow leading class used to verify at the inner candidate and, when that succeeded, walk
   * back and search again over the leading run. Existence searches now search once from there.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\s*# noqa[0-9]", "\\s*?# noqa[0-9]", "( *)# noqa[0-9]"})
  void narrowExistenceSearchesDoNotRescanTheLeadingRun(String regex) {
    Pattern pattern = Pattern.compile(regex);
    String suffix = "# noqa1";
    String input = "x" + " ".repeat(20_000) + suffix;
    byte[] bytes = input.getBytes(UTF_8);
    long predicate =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(pattern.asPredicate().test(input)).isTrue());
    long utf8 =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(pattern.find(Utf8Input.trusted(bytes))).isTrue());
    long utf8Diagnostics =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(pattern.findWithDiagnostics(new Utf8InputScanner(bytes))).isTrue());
    assertThat(List.of(predicate, utf8, utf8Diagnostics))
        .as(regex)
        .allSatisfy(steps -> assertThat(steps).isLessThan(4L * suffix.length()));
  }

  @ParameterizedTest
  @ValueSource(strings = {".*error: \\w+", "(.*error): (\\w+)"})
  void matchOnEveryLineKeepsDfaStartStateFastForward(String regex) {
    // With a hit on every line, the expansion keeps returning the search start. That must not
    // quarantine the matcher's start backoff, which also gates the forward DFA's fast-forward
    // through its start state: without it the DFA steps through every byte of every line.
    String line =
        "request handled in 23 ms path=/api/v1/items/12345" + " ".repeat(60) + "error: disk\n";
    int lines = 2_000;
    String text = line.repeat(lines);
    Pattern pattern = Pattern.compile(regex);
    long stringSteps =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(count(pattern.matcher(text))).isEqualTo(lines));
    long utf8Steps =
        WorkCounter.countForwardDfaStepsForTesting(() ->
            assertThat(count(pattern.matcher(Utf8Input.trusted(text.getBytes(UTF_8)))))
                .isEqualTo(lines));
    assertThat(stringSteps).isLessThan(text.length() / 2);
    assertThat(utf8Steps).isLessThan(text.length() / 2);
  }

  /**
   * A line-anchored expansion walks back no further than the search start, so many hits on one long
   * line don't make later finds rescan the line: a lazy {@code ^.*?ERROR} matches once at the line
   * start, and each later find walks back only to the previous match end. Hits are further apart
   * than {@link MultiAnchorCompiler#MIN_WIDE_LEADING_SKIP}, so every find runs the walk.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?m)^.*ERROR.*$",
        "(?m)^.*ERROR",
        "(?m)^.*?ERROR",
        "(?dm)^.*?ERROR",
        "(?m)^.+?ERROR"
      })
  void manyHitsOnOneLongLineStayLinear(String regex) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    String gap = "x".repeat(MultiAnchorCompiler.MIN_WIDE_LEADING_SKIP + 44);
    for (int hits : new int[] {100, 1_000}) {
      String text =
          gap
              + "\n"
              + (gap + "ERROR").repeat(hits)
              + "\r\n"
              + gap
              + "ERROR\u2028"
              + gap
              + "ERROR\n";
      int expected = (int) jdk.matcher(text).results().count();
      byte[] bytes = text.getBytes(UTF_8);
      long stringWork =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(count(pattern.matcher(text))).isEqualTo(expected));
      long utf8Work =
          WorkCounter.countWithForwardDfaStepsForTesting(() ->
              assertThat(count(pattern.matcher(Utf8Input.trusted(bytes)))).isEqualTo(expected));
      assertThat(stringWork).as("%s String hits=%d", regex, hits).isLessThan(10L * text.length());
      assertThat(utf8Work).as("%s UTF-8 hits=%d", regex, hits).isLessThan(10L * text.length());
      // The expansion ran and skipped ahead of the DFA.
      WorkCounter.StartAccelerationWork start =
          WorkCounter.countStartAccelerationForTesting(() -> count(pattern.matcher(text)));
      assertThat(start.calls()).as("%s", start).isPositive();
      assertThat(start.skippedUnits()).as("%s", start).isPositive();
    }
  }

  @ParameterizedTest
  @MethodSource("excludedSeparatorCases")
  void rejectedInnerHitsDoNotRescanThePrefix(String regex, String separator, boolean utf8) {
    Pattern pattern = Pattern.compile(regex);
    String rejected = "p".repeat(256) + separator + ("error" + separator).repeat(1024);
    for (String tail : new String[] {"", "perror"}) {
      String input = rejected + tail;
      int expected = tail.isEmpty() ? 0 : 1;
      long work =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            int matches =
                utf8
                    ? count(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))))
                    : count(pattern.matcher(input));
            assertThat(matches).isEqualTo(expected);
          });
      assertThat(work).isLessThan(10L * input.length());
    }
  }

  static Stream<Arguments> excludedSeparatorCases() {
    return Stream.of(
        Arguments.of(".+error", "\r", false),
        Arguments.of(".+error", "\r", true),
        Arguments.of("\\S+error", " ", false),
        Arguments.of("\\S+error", " ", true),
        Arguments.of(".+(?:error|fatal)", "\r", false),
        Arguments.of(".+(?:error|fatal)", "\r", true),
        Arguments.of("(\\S+error)", " ", false),
        Arguments.of("(\\S+error)", " ", true));
  }

  /**
   * With a literal on every line, a literal-set expansion skips nothing, and its per-literal scans
   * would cost more than the forward search. After a few such searches the matcher stops calling it
   * for a while, so the work stays close to the forward search alone.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void literalOnEveryLineStopsTheLiteralSetScans(boolean utf8) {
    Pattern pattern = Pattern.compile(".*(?:error|fatal|panic):? \\w+");
    String line =
        "request handled in 23 ms path=/api/v1/items/12345" + " ".repeat(60) + "error: disk\n";
    int lines = 2_000;
    String input = line.repeat(lines);
    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(() -> {
          int matches =
              utf8
                  ? count(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))))
                  : count(pattern.matcher(input));
          assertThat(matches).isEqualTo(lines);
        });
    assertThat(work).isLessThan(3L * input.length() / 2);
  }

  /**
   * A literal set searches for each literal separately, but a later literal only searches up to the
   * best hit so far, so literals that never occur cost about as much as the one that does.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void absentLiteralsInASetDoNotRescanTheInput(boolean utf8) {
    Pattern pattern = Pattern.compile(".*(?:apple|banana|cherry|damson):? \\w+");
    String line = "x".repeat(90) + " apple: pie\n";
    int lines = 2_000;
    String input = "p".repeat(300) + "\n" + line.repeat(lines);
    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(() -> {
          int matches =
              utf8
                  ? count(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))))
                  : count(pattern.matcher(input));
          assertThat(matches).isEqualTo(lines);
        });
    assertThat(work).isLessThan(10L * input.length());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {".*(?:apple|banana|cherry)\\b{g}", "(?m)^.*(?:apple|banana|cherry)\\b{g}"})
  void pausedLiteralSetStillRejectsANonmatchingUtf8Tail(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.findPlan().startSubsumesReject()).isTrue();
    String tail = "x".repeat(32_768);
    String input = "apple\n".repeat(4) + tail;
    Utf8Matcher matcher = pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8)));
    for (int match = 0; match < 4; match++) {
      assertThat(matcher.find()).isTrue();
    }
    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(() -> assertThat(matcher.find()).isFalse());
    assertThat(work).isLessThanOrEqualTo(4L * tail.length());
  }

  private static int count(Matcher matcher) {
    int n = 0;
    while (matcher.find()) {
      n++;
    }
    return n;
  }

  private static int count(Utf8Matcher matcher) {
    int n = 0;
    while (matcher.find()) {
      n++;
    }
    return n;
  }
}

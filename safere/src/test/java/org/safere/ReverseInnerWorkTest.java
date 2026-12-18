// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.function.IntToLongFunction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.safere.WorkCounter.ReverseInnerWork;

/**
 * Linear-work bounds of the reverse-inner search: each row would turn quadratic, or do work the
 * ordinary path doesn't, without one of the search's guards. Rows run a DFA-mode prefix ({@code
 * \w+\s*}) and a WALK-mode prefix ({@code \w{1,64}}).
 */
@DisabledForCrosscheck("WorkCounter and reverse-inner internals are SafeRE-specific")
@Tag("work-counter")
// Installs a global diagnostics listener, which keeps the search from running.
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class ReverseInnerWorkTest {
  private static final int N = 4_000;
  private static final String PROSE =
      "The quick brown fox jumps over the lazy dog, and a stitch in time saves nine. ";

  /**
   * Every hit's forward scan runs to the end of the input. Without the forward watermark each later
   * hit would rescan it (about n²/4).
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\w+\\s*=[\\w=]*;", "\\w{1,64}=[\\w=]*;"})
  void hitsInsideAFailedForwardScanHandOver(String regex) {
    Pattern pattern = planned(regex);
    // Offset 0 exercises matchAtStart; offset >= 16 exercises the main loop's minPivot = stop.
    for (String pad : List.of("", " ".repeat(20))) {
      IntFunction<String> input = n -> pad + "a=".repeat(n / 2);
      ReverseInnerWork small =
          measure(() -> assertThat(pattern.matcher(input.apply(N)).find()).isFalse());
      ReverseInnerWork large =
          measure(() -> assertThat(pattern.matcher(input.apply(5 * N)).find()).isFalse());
      assertThat(large.hits()).as("%s pad=%d", regex, pad.length()).isPositive();
      assertThat(large.resumes()).as("%s pad=%d", regex, pad.length()).isEqualTo(1);
      assertLinear(small.totalWork(), large.totalWork(), regex + " pad=" + pad.length());
      assertThat(large.totalWork()).isLessThan(6L * (5 * N + pad.length()) + 1024);
    }
  }

  /**
   * On one long line, a refuted hit's forward scan runs to the end of the line and the ordinary
   * path then finds a match a few units on. Without the pause after a hand-over, every later find()
   * would rerun the search over the rest of the line.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\w+\\s*=(?:[^\\n]*;|\\d)", "\\w{1,64}=(?:[^\\n]*;|\\d)"})
  void handOverPausesTheSearchUntilItsFurthestRead(String regex) {
    Pattern pattern = planned(regex);
    // Offset 0 exercises matchAtStart; offset >= 16 exercises the main loop's minPivot = stop.
    for (String pad : List.of("", " ".repeat(20))) {
      IntFunction<String> input = n -> pad + "a=b c=1 ".repeat(n / 8);
      ReverseInnerWork small = measure(() -> findAll(pattern, input.apply(N)));
      ReverseInnerWork large = measure(() -> findAll(pattern, input.apply(5 * N)));
      assertThat(large.resumes()).as("%s pad=%d", regex, pad.length()).isEqualTo(1);
      // The ordinary path's own forward scans overshoot to the end of the line (#1237), so only the
      // search's own work is linear here.
      assertLinear(small.units(), large.units(), regex + " pad=" + pad.length());
      assertThat(large.units()).isLessThan(2L * (5 * N + pad.length()));
    }
  }

  /**
   * Every match's forward scan reads to the end of the line, looking for a longer match. The pause
   * after a match with that much overshoot keeps the search from rereading the line.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\w+\\s*=(?:[^\\n]*;|\\w)", "\\w{1,64}=(?:[^\\n]*;|\\w)"})
  void matchOvershootPausesTheSearch(String regex) {
    Pattern pattern = planned(regex);
    // Offset 0 exercises matchAtStart's overshoot pause; offset >= 16 exercises the main loop's.
    for (String pad : List.of("", " ".repeat(20))) {
      IntFunction<String> input = n -> pad + "a=b ".repeat(n / 4);
      ReverseInnerWork small = measure(() -> findAll(pattern, input.apply(N)));
      ReverseInnerWork large = measure(() -> findAll(pattern, input.apply(5 * N)));
      assertThat(large.hits()).as("%s pad=%d", regex, pad.length()).isEqualTo(1);
      assertLinear(small.units(), large.units(), regex + " pad=" + pad.length());
      assertThat(large.units()).isLessThan(2L * (5 * N + pad.length()));
    }
  }

  /** The prefix never matches, so every hit is refuted; selection hands over. */
  @ParameterizedTest
  @ValueSource(strings = {"\\d+\\s*=\\w", "\\d{1,64}=\\w"})
  void refutedHitsStayLinear(String regex) {
    Pattern pattern = planned(regex);
    IntFunction<String> input = n -> "a=".repeat(n / 2);
    ReverseInnerWork small = measure(() -> findAll(pattern, input.apply(N)));
    ReverseInnerWork large = measure(() -> findAll(pattern, input.apply(5 * N)));
    assertLinear(small.totalWork(), large.totalWork(), regex);
    assertThat(large.units()).isLessThan(2L * 5 * N);
  }

  /**
   * After a refuted hit, the next hit's prefix scan stops at the refuted hit: in "ab=cd=1" the scan
   * from the second '=' reads "cd" and dies on the first '=', which the prefix can't consume. It
   * never hands over, even with a prefix assertion, which needs that one unit to decide. Spans
   * match the ordinary path.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\w+\\s*=[0-9]", "\\w{1,64}=[0-9]", "\\b\\w+\\s*=[0-9]"})
  void reverseScanAfterARefutedHitStaysRightOfIt(String regex) {
    Pattern pattern = planned(regex);
    Pattern reference = Pattern.compileWithReverseInnerMinInput(regex, 0, Integer.MAX_VALUE);
    int blocks = 60;
    String input = ("ab=cd=1" + " ".repeat(60)).repeat(blocks);
    List<Integer> expected = spans(reference.matcher(input));
    List<List<Integer>> actual = new ArrayList<>();
    ReverseInnerWork work = measure(() -> actual.add(spans(pattern.matcher(input))));
    assertThat(actual.get(0)).isEqualTo(expected).hasSize(2 * blocks);
    // Each find() refutes "ab=" before it matches "cd=1".
    assertThat(work.hits()).isGreaterThan(blocks + 1L);
    assertThat(work.resumes()).isZero();
  }

  /** Without a literal hit, the search reads the input once and runs no DFA. */
  @Test
  void noLiteralHitReadsTheInputOnce() {
    Pattern pattern = Pattern.compile("[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+");
    String input = PROSE.repeat(840);
    ReverseInnerWork work = measure(() -> assertThat(pattern.matcher(input).find()).isFalse());
    assertThat(work.hits()).isZero();
    assertThat(work.units()).isEqualTo(input.length());
    assertThat(work.totalWork()).isLessThanOrEqualTo(input.length() + 64);
    assertThat(WorkCounter.countForwardDfaStepsForTesting(() -> pattern.matcher(input).find()))
        .isZero();
  }

  /**
   * An astral literal whose refuted hit hands over resumes after the whole code point, so the
   * ordinary path doesn't start a match at the lone low surrogate.
   */
  @Test
  void astralHandOverResumesAfterTheCodePoint() {
    Pattern pattern =
        Pattern.compileWithReverseInnerMinInput(
            "[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)", 0, 0);
    String input = " ".repeat(300) + "a\uD83D\uDE00\uD83D\uDE00b";
    ReverseInnerWork work = measure(() -> assertThat(pattern.matcher(input).find()).isFalse());
    assertThat(work.resumes()).isEqualTo(1);
    Matcher interior = pattern.matcher(input);
    assertThat(interior.find(302)).isTrue();
    assertThat(interior.start()).isEqualTo(302);
  }

  /**
   * Sparse matches, then dense refuted hits that quarantine the search, then sparse matches again
   * once the quarantine window ends, all in one find() loop.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+\\s*=[\\w=]*;",
        "\\w{1,64}=[\\w=]*;",
        "\\w+\\s*=(?:[^\\n]*;|\\w)",
        "\\w{1,64}=(?:[^\\n]*;|\\w)"
      })
  void sparseMatchesAroundDenseRefutesStayLinear(String regex) {
    Pattern pattern = planned(regex);
    IntFunction<String> sparse = n -> (" ".repeat(300) + "a=b;\n").repeat(n / 610);
    IntFunction<String> input = n -> sparse.apply(n) + "a=\n".repeat(n / 6) + sparse.apply(n);
    int[] matches = new int[1];
    ReverseInnerWork small = measure(() -> findAll(pattern, input.apply(N)));
    ReverseInnerWork large = measure(() -> matches[0] = count(pattern.matcher(input.apply(5 * N))));
    assertThat(matches[0]).isEqualTo(2 * (5 * N / 610));
    assertThat(large.hits()).isGreaterThan(matches[0]);
    assertThat(large.resumes()).isPositive();
    assertLinear(small.units(), large.units(), regex);
    assertThat(large.units()).isLessThan(3L * 5 * N);
  }

  /**
   * Dense hits whose prefix never matches quarantine the search, and each block's match then reads
   * to the end of the line. Selection hand-overs pause the search like any other hand-over, so its
   * work stays linear while the policy switches back and forth across the find() loop.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\d+\\s*=(?:[^\\n]*;|\\w)", "\\d{1,64}=(?:[^\\n]*;|\\w)"})
  void selectionHandOversPauseTheSearch(String regex) {
    Pattern pattern = planned(regex);
    ReverseInnerSearch search = pattern.reverseInnerSearch();
    String block = "a=".repeat(16) + "1=x " + " ".repeat(2_100);
    IntFunction<String> input = n -> block.repeat(n / block.length());
    long[] quarantinedUntil = new long[1];
    int[] matches = new int[1];
    Runnable large =
        () -> {
          Matcher matcher = pattern.matcher(input.apply(25 * N));
          while (matcher.find()) {
            matches[0]++;
            quarantinedUntil[0] =
                Math.max(
                    quarantinedUntil[0],
                    AdaptiveBackoff.resumePos(
                        matcher.reverseInnerSelection ^ search.initialSelection()));
          }
        };
    ReverseInnerWork smallWork = measure(() -> findAll(pattern, input.apply(5 * N)));
    ReverseInnerWork largeWork = measure(large);
    assertThat(matches[0]).isEqualTo(25 * N / block.length());
    assertThat(largeWork.resumes()).isGreaterThan(1);
    assertThat(quarantinedUntil[0]).isPositive();
    assertLinear(smallWork.units(), largeWork.units(), regex);
    assertThat(largeWork.units()).isLessThan(25L * N);
  }

  @ParameterizedTest
  @ValueSource(strings = {"==", "@foo"})
  void firstSplitTokenDoesNotScanUnreadTailForAbsentClassMember(String pivot) {
    Pattern pattern = Pattern.compile("\\w+\\s*" + pivot + "[\\x01\\x03]");
    assertThat(pattern.reverseInnerSearch()).isNotNull();
    // The delimiter uses the second member beyond the small-set prefilter's near window.
    String token = ".".repeat(200);
    String prefix = token + "abc" + pivot + "\003";
    IntToLongFunction work =
        size -> {
          String input = prefix + ".".repeat(size);
          return WorkCounter.countForTesting(
              () -> assertThat(pattern.splitAsStream(input).findFirst()).contains(token));
        };
    long small = work.applyAsLong(4096);
    assertThat(work.applyAsLong(131072)).isLessThanOrEqualTo(2 * small);
  }

  @Test
  void runtimeGateSkipsTheSearch() {
    Pattern pattern = Pattern.compile("\\w+\\s*=");
    String input = PROSE.repeat(8) + "key = value";
    assertThat(hits(() -> assertThat(pattern.matcher(input).find()).isTrue())).isEqualTo(1);
    assertThat(hits(() -> assertThat(pattern.matcher(input.substring(500)).find()).isTrue()))
        .isZero();
    assertThat(
            hits(
                () -> assertThat(pattern.matcher(input).region(1, input.length()).find()).isTrue()))
        .isZero();
    assertThat(
            hits(() ->
                assertThat(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))).find())
                    .isTrue()))
        .isZero();
    SafeReMatchDiagnostics previous = Pattern.diagnostics();
    Pattern.setDiagnostics(new SafeReMatchDiagnostics() {});
    try {
      assertThat(hits(() -> assertThat(pattern.matcher(input).find()).isTrue())).isZero();
    } finally {
      Pattern.setDiagnostics(previous);
    }
    // replaceAll(String) on a pattern the DFA replace loop handles runs the search for each match
    // as find() does; existence searches keep the ordinary path.
    assertThat(hits(() -> assertThat(pattern.matcher(input).replaceAll("")).doesNotContain("=")))
        .isEqualTo(1);
    assertThat(hits(() -> assertThat(pattern.split(input)).hasSize(2))).isEqualTo(1);
    assertThat(hits(() -> assertThat(pattern.asPredicate().test(input)).isTrue())).isZero();
    // replaceAll with a function, or on a pattern the DFA replace loop doesn't handle, goes
    // through find(), which runs the search.
    assertThat(
            hits(() ->
                assertThat(pattern.matcher(input).replaceAll(result -> "<" + result.group() + ">"))
                    .endsWith("<key => value")))
        .isEqualTo(1);
    Pattern nullableAlternative = Pattern.compile("(?:foo|)\\w+\\s*=");
    assertThat(
            hits(() ->
                assertThat(nullableAlternative.matcher(input).replaceAll("[$0]"))
                    .endsWith("[key =] value")))
        .isEqualTo(1);
  }

  private static long hits(Runnable task) {
    return measure(task).hits();
  }

  /**
   * The search itself confirms matches that end at an end assertion or start at a line anchor, for
   * every line terminator, instead of handing them to the ordinary path.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\r\n", "\r", "\n", "\u0085", "\u2028", "\u2029"})
  void endAssertionAndLineAnchorMatchesAreConfirmedBySearch(String terminator) {
    String filler = PROSE.repeat(4);
    for (String regex : List.of("(?m)\\w+\\s*@$", "\\w+\\s*@(?:x|$)", "(?m)^\\s*\\w+=>\\w*$")) {
      Pattern pattern = planned(regex);
      String line = regex.contains("=>") ? " k=>v" : "k @";
      String input = filler + terminator + line + terminator + filler + terminator + line;
      java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(input);
      ReverseInnerWork work =
          measure(() -> {
            Matcher matcher = pattern.matcher(input);
            assertThat(matcher.find()).isTrue();
            assertThat(expected.find()).isTrue();
            assertThat(matcher.start()).isEqualTo(expected.start());
            assertThat(matcher.end()).isEqualTo(expected.end());
          });
      assertThat(work.hits()).as(regex).isPositive();
      assertThat(work.resumes()).as(regex).isZero();
    }
  }

  @Test
  void searchDoesNotRunBeforeItsPausePosition() {
    // One long line: the first find() hands over and pauses the search to the end of the line.
    Pattern pattern = Pattern.compile("\\w+\\s*=(?:[^\\n]*;|\\d)");
    String input = "a=b c=1 ".repeat(100);
    Matcher matcher = pattern.matcher(input);
    ReverseInnerWork first = measure(() -> assertThat(matcher.find()).isTrue());
    assertThat(first.resumes()).isEqualTo(1);
    assertThat(matcher.reverseInnerResume).isEqualTo(input.length());
    ReverseInnerWork rest = measure(() -> findAll(matcher));
    assertThat(rest.hits()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+",
        "foo\\w+",
        "[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
        "\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}",
        "\\w+\\s*=$"
      })
  void patternsWithoutAPlanNeverRunTheSearch(String regex) {
    Pattern pattern = Pattern.compile(regex);
    String input = (PROSE + "foo1 a.b@c.de 1.2.3.4 k = v\n").repeat(40);
    ReverseInnerWork work = measure(() -> findAll(pattern.matcher(input)));
    assertThat(work.hits()).isZero();
    assertThat(work.units()).isZero();
  }

  /**
   * A first hit next to the start of the input whose prefix starts there reuses the forward scan of
   * the try at the start as its refuting scan, so that scan isn't run twice.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\w+\\s*=[\\w=]*;", "\\w{1,64}=[\\w=]*;"})
  void tryAtTheStartIsTheFirstHitsRefutingScan(String regex) {
    Pattern pattern = planned(regex);
    String input = "a=" + "b".repeat(N);
    ReverseInnerWork work = measure(() -> assertThat(pattern.matcher(input).find()).isFalse());
    assertThat(work.hits()).isEqualTo(1);
    // One forward scan to the end, and the literal scan after the hit; not a second forward scan.
    assertThat(work.units()).isLessThan(2L * input.length() + 64);
  }

  /**
   * When the try at the start bails out on its forward DFA budget, the search hands over
   * immediately without building the prefix DFA or running a second forward scan, and pauses up to
   * the bailout stop position.
   */
  @Test
  void startTryBailoutHandsOverOnceAndPreservesPause() {
    Pattern pattern = Pattern.compile("\\w+\\s*=[ab]*a[ab]{16}z");
    String input = "k=" + randomChars(new Random(1), 50_000, 'a', 'b');
    Matcher matcher = pattern.matcher(input);
    ReverseInnerWork work = measure(() -> assertThat(matcher.find()).isFalse());
    assertThat(work.hits()).isEqualTo(1);
    assertThat(work.resumes()).isEqualTo(1);
    assertThat(pattern.cachedReverseInnerDfa()).isNull();
    assertThat(matcher.reverseInnerResume).isGreaterThan(1_000);
    // Literal scan to "k=" (2 units) plus the single forward DFA scan up to reverseInnerResume.
    assertThat(work.units()).isEqualTo(matcher.reverseInnerResume + 2L);
  }

  /**
   * A mid-scan cache reset followed by bailout inside the try at the start preserves its full stop
   * position so subsequent finds inside that prefix don't re-enter the search.
   */
  @Test
  void startTryCacheResetBailoutPreservesPauseAcrossFinds() {
    Random random = new Random(7);
    Pattern pattern = Pattern.compile("\\w+\\s*=(?:[ab]*a[ab]{12}[c=x]+[de]*d[de]{16}z|x)");
    String input =
        "k="
            + randomChars(random, 15_000, 'a', 'b')
            + "a".repeat(13)
            + ("c".repeat(97) + "c=x").repeat(1_500)
            + randomChars(random, 60_000, 'd', 'e');
    Matcher matcher = pattern.matcher(input);
    ReverseInnerWork first = measure(() -> assertThat(matcher.find()).isTrue());
    assertThat(matcher.group()).endsWith("c=x");
    assertThat(first.hits()).isEqualTo(1);
    assertThat(first.resumes()).isEqualTo(1);
    assertThat(pattern.cachedReverseInnerDfa()).isNull();
    assertThat(matcher.reverseInnerResume).isGreaterThan(150_000);
    assertThat(first.units()).isEqualTo(matcher.reverseInnerResume + 2L);

    int[] remaining = new int[1];
    ReverseInnerWork rest = measure(() -> remaining[0] = count(matcher));
    assertThat(remaining[0]).isEqualTo(1_499);
    assertThat(rest.hits()).isZero();
    assertThat(rest.resumes()).isZero();
    assertThat(rest.units()).isZero();
  }

  /**
   * When the try at the start fails and the reverse prefix DFA then hands over because the start is
   * ambiguous, the search's pause position still includes where the try at the start stopped.
   */
  @Test
  void startTryWithAmbiguousPrefixPreservesPause() {
    Pattern pattern = Pattern.compile("(?:\\B|a)b+\\s*=(?:[^\\n]*;|\\d)");
    String input = "ab=c ab=1 " + "c".repeat(20_000);
    Matcher matcher = pattern.matcher(input);
    ReverseInnerWork first = measure(() -> assertThat(matcher.find()).isTrue());
    assertThat(matcher.group()).isEqualTo("ab=1");
    assertThat(first.hits()).isEqualTo(1);
    assertThat(first.resumes()).isEqualTo(1);
    assertThat(matcher.reverseInnerResume).isEqualTo(input.length());

    ReverseInnerWork rest = measure(() -> assertThat(matcher.find()).isFalse());
    assertThat(rest.hits()).isZero();
    assertThat(rest.units()).isZero();
  }

  /**
   * The literal occurs throughout but a character class the reject also requires never does: the
   * search stops at its first hit, as the ordinary path's reject would.
   */
  @Test
  void compositeRejectsOtherFiltersStopTheSearchAtItsFirstHit() {
    Pattern pattern = planned("\\w+\\s*->\\s*\\w+;");
    String input = "then a -> b and c -> d, ".repeat(N / 24);
    ReverseInnerWork work = measure(() -> assertThat(pattern.matcher(input).find()).isFalse());
    assertThat(work.hits()).isEqualTo(1);
    assertThat(work.resumes()).isZero();
    assertThat(work.totalWork()).isLessThan(3L * input.length());
  }

  private static Pattern planned(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.reverseInnerSearch()).as(regex).isNotNull();
    return pattern;
  }

  private static ReverseInnerWork measure(Runnable task) {
    return WorkCounter.countReverseInnerForTesting(task);
  }

  private static void findAll(Pattern pattern, String input) {
    findAll(pattern.matcher(input));
  }

  private static void findAll(Matcher matcher) {
    while (matcher.find()) {
      // Consume every match so repeated find() work is included.
    }
  }

  private static int count(Matcher matcher) {
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }

  private static List<Integer> spans(Matcher matcher) {
    List<Integer> spans = new ArrayList<>();
    while (matcher.find()) {
      spans.add(matcher.start());
      spans.add(matcher.end());
    }
    return spans;
  }

  private static String randomChars(Random random, int length, char zero, char one) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(random.nextBoolean() ? zero : one);
    }
    return sb.toString();
  }

  private static void assertLinear(long small, long large, String regex) {
    assertThat(small).as("%s work must be observed", regex).isPositive();
    assertThat(large).as("%s work at 5x the input", regex).isLessThan(small * 6);
  }
}

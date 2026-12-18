// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Run-time behavior of {@link ReverseInnerSearch} behind {@link Matcher}'s String find(). */
@DisabledForCrosscheck("reverse-inner runners and matcher state are internal SafeRE APIs")
// Installs a global diagnostics listener, which keeps the search from running.
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class ReverseInnerRuntimeTest {
  private static final String EMOJI = "\uD83D\uDE00";
  private static final String PROSE =
      "The quick brown fox jumps over the lazy dog, and a stitch in time saves nine. ";

  /** DFA and WALK prefixes over sparse, dense and refuted literal hits. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+\\s*=",
        "\\w{1,64}=",
        "\\b\\w+\\s*=",
        "\\w+\\s*=\\s*\\d+",
        "[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+",
        "\\w+(?:\\.\\w+)*@\\w+",
        "(?:\\d{1,3}\\.){3}\\d{1,3}",
        "\\w+\\s*://\\w+",
        "([\\w.+-]{1,64})@([\\w-]+)\\.[\\w.-]+",
        "[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)",
      })
  void findAllMatchesJavaUtilRegex(String regex) {
    Pattern pattern = Pattern.compileWithReverseInnerMinInput(regex, 0, 0);
    assertThat(pattern.reverseInnerSearch()).isNotNull();
    for (String input : inputs()) {
      assertThat(findAll(pattern, input))
          .as("%s on %s...", regex, input.substring(0, Math.min(40, input.length())))
          .isEqualTo(jdkFindAll(regex, input));
    }
  }

  @Test
  void astralLiteralResumesAfterTheWholeCodePoint() {
    // A refuted hit at 301 hands over at 303, after the pair: resuming at 302 would start a match
    // at the lone low surrogate.
    Pattern pattern =
        Pattern.compileWithReverseInnerMinInput(
            "[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)", 0, 0);
    String input = " ".repeat(300) + "a" + EMOJI + EMOJI + "b";
    assertThat(pattern.matcher(input).find()).isFalse();
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find(302)).isTrue();
    assertThat(matcher.start()).isEqualTo(302);
    assertThat(matcher.end()).isEqualTo(306);
    assertThat(pattern.matcher(input).find(303)).isFalse();
  }

  /**
   * {@code replaceAll}, {@code replaceFirst}, {@code split} and {@code splitAsStream} run the
   * search for every match and produce what the ordinary path and {@code java.util.regex} produce.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+\\s*=",
        "\\w{1,64}=",
        "\\b\\w+\\s*=",
        "\\w+\\s*=\\s*\\d+",
        "[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+",
        "\\w+(?:\\.\\w+)*@\\w+",
        "(?:\\d{1,3}\\.){3}\\d{1,3}",
        "\\w+\\s*://\\w+",
        "([\\w.+-]{1,64})@([\\w-]+)\\.[\\w.-]+",
        "[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)",
        "(?i)(?s)\\s*\\n*(?:<block>|\\[block\\])\\s*\\n?renderElement\\(.*?\\)\\s*\\n?"
            + "(?:</block>|\\[/block\\])",
      })
  void replaceAllAndSplitMatchJavaUtilRegex(String regex) {
    Pattern pattern = Pattern.compileWithReverseInnerMinInput(regex, 0, 0);
    assertThat(pattern.reverseInnerSearch()).isNotNull();
    Pattern reference = Pattern.compileWithReverseInnerMinInput(regex, 0, Integer.MAX_VALUE);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    List<String> inputs = new ArrayList<>(inputs());
    inputs.add(PROSE.repeat(4) + "\n<block>\nrenderElement(id=1)\n</block>\n" + PROSE.repeat(4));
    for (String input : inputs) {
      String what = regex + " on " + input.substring(0, Math.min(40, input.length()));
      String replacement = jdk.matcher("").groupCount() > 0 ? "<$1|$0>" : "<$0>";
      String expected = jdk.matcher(input).replaceAll(replacement);
      assertThat(pattern.matcher(input).replaceAll(replacement)).as(what).isEqualTo(expected);
      assertThat(reference.matcher(input).replaceAll(replacement)).as(what).isEqualTo(expected);
      assertThat(pattern.matcher(input).replaceAll("X"))
          .as(what)
          .isEqualTo(jdk.matcher(input).replaceAll("X"));
      assertThat(pattern.matcher(input).replaceAll(m -> m.start() + "-" + m.end()))
          .as(what)
          .isEqualTo(jdk.matcher(input).replaceAll(m -> m.start() + "-" + m.end()));
      assertThat(pattern.matcher(input).replaceFirst("X"))
          .as(what)
          .isEqualTo(jdk.matcher(input).replaceFirst("X"));
      for (int limit : new int[] {0, -1, 1, 3}) {
        assertThat(pattern.split(input, limit)).as(what).containsExactly(jdk.split(input, limit));
      }
      assertThat(pattern.splitAsStream(input).toList())
          .as(what)
          .isEqualTo(jdk.splitAsStream(input).toList());
    }
  }

  /**
   * {@code replaceAll} and {@code split} reach the search, which builds its per-thread prefix DFA.
   * A diagnosed {@code replaceAll} leaves it alone, as a diagnosed {@code find()} does.
   */
  @Test
  void replaceAllAndSplitRunTheSearch() {
    String regex = "\\w+\\s*=";
    String input = PROSE.repeat(8) + "key = value " + PROSE.repeat(8) + "k2 = v";

    Pattern replaced = Pattern.compile(regex);
    assertThat(replaced.matcher(input).replaceAll("X")).contains("X value").endsWith("X v");
    assertThat(replaced.cachedReverseInnerDfa()).isNotNull();

    Pattern split = Pattern.compile(regex);
    assertThat(split.split(input)).hasSize(3);
    assertThat(split.cachedReverseInnerDfa()).isNotNull();

    Pattern streamed = Pattern.compile(regex);
    assertThat(streamed.splitAsStream(input).count()).isEqualTo(3);
    assertThat(streamed.cachedReverseInnerDfa()).isNotNull();

    Pattern diagnosed = Pattern.compile(regex);
    SafeReMatchDiagnostics previous = Pattern.diagnostics();
    Pattern.setDiagnostics(new SafeReMatchDiagnostics() {});
    try {
      assertThat(diagnosed.matcher(input).replaceAll("X")).contains("X value");
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(diagnosed.cachedReverseInnerDfa()).isNull();
  }

  @Test
  void handOverContinuesTheOrdinarySearchAndRestoresSearchFrom() throws Exception {
    // Every '=' is refuted (no digit before it), so the selection policy quarantines the search
    // and the ordinary path finds the match at the end.
    Pattern pattern = Pattern.compileWithReverseInnerMinInput("\\d+\\s*=\\w", 0, 0);
    String input = "a=".repeat(400) + " 12=x";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("12=x");
    assertThat(searchFrom(matcher)).isZero();
    assertThat(matcher.reverseInnerResume).isPositive();
    assertThat(matcher.find()).isFalse();
  }

  @Test
  void capturesAfterAReverseInnerMatchAreResolvedLazily() {
    Pattern pattern =
        Pattern.compileWithReverseInnerMinInput("([\\w.+-]{1,64})@([\\w-]+)\\.([\\w.-]+)", 0, 0);
    String input = PROSE.repeat(20) + "mail john.doe@example.com now " + PROSE;
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(1)).isEqualTo("john.doe");
    assertThat(matcher.group(2)).isEqualTo("example");
    assertThat(matcher.group(3)).isEqualTo("com");
    assertThat(matcher.find()).isFalse();
  }

  @Test
  void selectionStartsFromThePatternsInitialStateAndResets() {
    ReverseInnerSearch dense = Pattern.compile("\\w+\\s*=").reverseInnerSearch();
    ReverseInnerSearch rare = Pattern.compile("[\\w.+-]{1,64}@[\\w-]+").reverseInnerSearch();
    assertThat(dense.initialState()).isEqualTo(ReverseInnerSearch.InitialState.NEUTRAL);
    assertThat(dense.initialSelection()).isEqualTo(AdaptiveBackoff.pack(208, 0, 0));
    assertThat(rare.initialState()).isEqualTo(ReverseInnerSearch.InitialState.PREFER_RI);
    assertThat(rare.initialSelection()).isEqualTo(AdaptiveBackoff.NEUTRAL);

    Pattern pattern = Pattern.compileWithReverseInnerMinInput("\\d+\\s*=\\w", 0, 0);
    ReverseInnerSearch search = pattern.reverseInnerSearch();
    String input = "a=".repeat(400) + " 12=x";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.reverseInnerSelection).isZero();
    assertThat(search.selected(matcher.reverseInnerSelection, 0)).isTrue();
    assertThat(matcher.find()).isTrue();
    // Quarantined: the next searches before the window's end keep the ordinary path.
    int quarantinedUntil =
        AdaptiveBackoff.resumePos(matcher.reverseInnerSelection ^ search.initialSelection());
    assertThat(quarantinedUntil).isGreaterThan(2);
    assertThat(search.selected(matcher.reverseInnerSelection, quarantinedUntil - 1)).isFalse();
    assertThat(search.selected(matcher.reverseInnerSelection, quarantinedUntil)).isTrue();

    matcher.reset();
    assertThat(matcher.reverseInnerSelection).isZero();
    assertThat(matcher.reverseInnerResume).isZero();
    assertThat(matcher.find()).isTrue();
    matcher.region(0, input.length());
    assertThat(matcher.reverseInnerSelection).isZero();
    assertThat(matcher.reverseInnerResume).isZero();
    assertThat(matcher.find()).isTrue();
    matcher.usePattern(Pattern.compile("\\w+\\s*="));
    assertThat(matcher.reverseInnerSelection).isZero();
    assertThat(matcher.reverseInnerResume).isZero();
  }

  @Test
  void refutedHitsAndLongSkipsMoveTheSelectionState() {
    AcceleratorPolicy policy = AcceleratorPolicy.REVERSE_INNER;
    assertThat(policy.minProfitableSkip()).isEqualTo(16);
    assertThat(policy.strikeBudget()).isEqualTo(16);
    assertThat(policy.initialQuarantineWindow()).isEqualTo(2048);
    assertThat(policy.maxQuarantineWindow()).isEqualTo(65536);

    // A refute costs a full minimum skip; a long skip repays it.
    long state = AdaptiveBackoff.recordSkip(AdaptiveBackoff.NEUTRAL, 100, 100, 1 << 20, policy);
    assertThat(AdaptiveBackoff.deficit(state)).isEqualTo(16);
    assertThat(AdaptiveBackoff.recordSkip(state, 101, 200, 1 << 20, policy))
        .isEqualTo(AdaptiveBackoff.NEUTRAL);
    // PREFER_RI quarantines after 16 refutes in a row, a NEUTRAL start after three.
    assertThat(refutesUntilQuarantine(AdaptiveBackoff.NEUTRAL, policy)).isEqualTo(16);
    assertThat(
            refutesUntilQuarantine(
                Pattern.compile("\\w+\\s*=").reverseInnerSearch().initialSelection(), policy))
        .isEqualTo(3);
  }

  private static int refutesUntilQuarantine(long state, AcceleratorPolicy policy) {
    for (int i = 1; ; i++) {
      state = AdaptiveBackoff.recordSkip(state, 1000 + i, 1000 + i, 1 << 20, policy);
      if (AdaptiveBackoff.resumePos(state) > 0) {
        return i;
      }
    }
  }

  @Test
  void runtimeGateKeepsTheOrdinaryPath() {
    // DFA mode builds its per-thread prefix DFA on first use, which shows whether the search ran.
    String regex = "\\w+\\s*=";
    String longInput = PROSE.repeat(8) + "key = value";
    String shortInput = PROSE + "key = value";
    assertThat(shortInput.length()).isLessThan(ReverseInnerSearch.RI_MIN_INPUT);

    Pattern shortOnly = Pattern.compile(regex);
    assertThat(shortOnly.reverseInnerSearch().minInputUnits())
        .isEqualTo(ReverseInnerSearch.RI_MIN_INPUT);
    assertThat(shortOnly.matcher(shortInput).find()).isTrue();
    assertThat(shortOnly.cachedReverseInnerDfa()).isNull();
    Matcher tail = shortOnly.matcher(longInput);
    assertThat(tail.find(longInput.length() - 20)).isTrue();
    assertThat(shortOnly.cachedReverseInnerDfa()).isNull();

    Pattern region = Pattern.compile(regex);
    Matcher regionMatcher = region.matcher(longInput).region(1, longInput.length());
    assertThat(regionMatcher.find()).isTrue();
    assertThat(region.cachedReverseInnerDfa()).isNull();

    Pattern utf8 = Pattern.compile(regex);
    assertThat(utf8.matcher(Utf8Input.trusted(longInput.getBytes(UTF_8))).find()).isTrue();
    assertThat(utf8.cachedReverseInnerDfa()).isNull();

    Pattern diagnosed = Pattern.compile(regex);
    SafeReMatchDiagnostics previous = Pattern.diagnostics();
    Pattern.setDiagnostics(new SafeReMatchDiagnostics() {});
    try {
      assertThat(diagnosed.matcher(longInput).find()).isTrue();
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(diagnosed.cachedReverseInnerDfa()).isNull();

    Pattern eligible = Pattern.compile(regex);
    assertThat(eligible.matcher(longInput).find()).isTrue();
    assertThat(eligible.cachedReverseInnerDfa()).isNotNull();
  }

  @Test
  void onlyTheDefaultRunnerIsWrapped() {
    Pattern pattern = Pattern.compile("\\w+\\s*=");
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.ReverseInnerPreparedRunner.class);
    assertThat(pattern.preparedMatchRunner(true))
        .isNotInstanceOf(Matcher.ReverseInnerPreparedRunner.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+",
        "foo\\w+",
        "[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
        "\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}",
        "(?:xaab|a)+ab",
        "\\w+\\s*=$",
      })
  void patternsWithoutAPlanAreNotWrapped(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.reverseInnerSearch()).isNull();
    assertThat(pattern.preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.ReverseInnerPreparedRunner.class);
    assertThat(pattern.preparedMatchRunner(true))
        .isNotInstanceOf(Matcher.ReverseInnerPreparedRunner.class);
  }

  @Test
  void matchesReachesTheResolvedShiftDfaRunner() {
    Pattern pattern = Pattern.compile("\\w+\\s*=\\s*\\d+");
    Matcher.ReverseInnerPreparedRunner before =
        (Matcher.ReverseInnerPreparedRunner) pattern.preparedMatchRunner(false);
    assertThat(before.fallback()).isInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);

    assertThat(pattern.matcher("key = 12").matches()).isTrue();
    assertThat(pattern.matcher("key = 12;").matches()).isFalse();

    Matcher.ReverseInnerPreparedRunner after =
        (Matcher.ReverseInnerPreparedRunner) pattern.preparedMatchRunner(false);
    assertThat(after.fallback()).isInstanceOf(Matcher.ShiftDfaPreparedRunner.class);
    assertThat(pattern.matcher("key = 12").matches()).isTrue();
    assertThat(pattern.matcher("x key = 12").lookingAt()).isFalse();
    String input = PROSE.repeat(8) + "key = 12";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("key = 12");
  }

  @Test
  void matchesReachesTheResolvedRunnerWithoutAShiftDfa() {
    Pattern pattern = Pattern.compile("\\w+\\s*=.{0,40}z");
    assertThat(pattern.shiftDfa()).isNull();
    Matcher.ReverseInnerPreparedRunner before =
        (Matcher.ReverseInnerPreparedRunner) pattern.preparedMatchRunner(false);
    assertThat(before.fallback()).isInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);

    assertThat(pattern.matcher("ab = cz").matches()).isTrue();

    // Without a ShiftDfa the lazy runner resolves to its own fallback, and the wrapper stays.
    Matcher.ReverseInnerPreparedRunner after =
        (Matcher.ReverseInnerPreparedRunner) pattern.preparedMatchRunner(false);
    assertThat(after.fallback())
        .isNotInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class)
        .isNotInstanceOf(Matcher.ShiftDfaPreparedRunner.class)
        .isNotInstanceOf(Matcher.ReverseInnerPreparedRunner.class);
    assertThat(pattern.matcher("ab = cz").matches()).isTrue();
    assertThat(pattern.matcher("ab = c").matches()).isFalse();
    String input = PROSE.repeat(8) + "key = valuez";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("key = valuez");
  }

  @Test
  void handOffUsesTheExecutingThreadsPrefixDfa() throws Exception {
    Pattern pattern = Pattern.compile("\\w+\\s*=");
    String input = (PROSE.repeat(8) + "a = b ").repeat(4);
    Matcher transferred = pattern.matcher(input);
    assertThat(transferred.find()).isTrue();
    Dfa original = pattern.cachedReverseInnerDfa();
    assertThat(original).isNotNull();

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Callable<Dfa> onWorker =
          () -> {
            assertThat(transferred.find()).isTrue();
            assertThat(transferred.group()).isEqualTo("a =");
            return pattern.cachedReverseInnerDfa();
          };
      Dfa worker = executor.submit(onWorker).get(30, TimeUnit.SECONDS);
      assertThat(worker).isNotNull().isNotSameAs(original);
    } finally {
      executor.shutdownNow();
    }
    assertThat(transferred.find()).isTrue();
    assertThat(pattern.cachedReverseInnerDfa()).isSameAs(original);
  }

  @Test
  void multiUnitLiteralRunsTheRejectFirstOnlyWhenItScansForSomethingElse() throws Exception {
    // The reject starts with a scan for "://" itself: the search's own scan is the same kernel.
    assertThat(reject(Pattern.compile("\\w+\\s*://\\w+"))).isNull();
    // Single-unit literals never need it.
    assertThat(reject(Pattern.compile("\\w+\\s*=\\s*\\d+"))).isNull();
    // An astral literal's reject is a code point class scan, not a scan for the pair.
    Pattern astral = Pattern.compile("\\w+\\s*\\x{10400}");
    assertThat(astral.reverseInnerSearch().literalUnits()).isEqualTo(2);
    assertThat(reject(astral)).isNotNull();
    String input = PROSE.repeat(8);
    assertThat(
            Pattern.compileWithReverseInnerMinInput(astral.pattern(), 0, 0).matcher(input).find())
        .isFalse();
    assertThat(astral.matcher(input + "ab\uD801\uDC00").find()).isTrue();

    // A reject that scans for a different literal also runs first.
    String regex = "[0-9]+\\s*==[a-z]*qq";
    Pattern different = Pattern.compileWithReverseInnerMinInput(regex, 0, 0);
    assertThat(different.reverseInnerSearch().literal()).isEqualTo("==");
    assertThat(reject(different)).isNotNull();
    for (String text :
        List.of("1==ab 2==cd ".repeat(40), "1==ab 2==cd ".repeat(40) + "3 == xyqq 4==qq")) {
      assertThat(findAll(different, text)).as(text).isEqualTo(jdkFindAll(regex, text));
    }
  }

  @Test
  void searchWithoutAHitLooksUpNoDfa() throws Exception {
    Pattern pattern = Pattern.compile("\\w+\\s*=");
    String input = PROSE.repeat(8);
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isFalse();
    assertThat(pattern.cachedReverseInnerDfa()).isNull();
    assertThat(field(Matcher.class, "cachedForwardFirstMatchDfa").get(matcher)).isNull();

    Matcher hit = pattern.matcher(input + "key = value");
    assertThat(hit.find()).isTrue();
    assertThat(hit.group()).isEqualTo("key =");
    assertThat(pattern.cachedReverseInnerDfa()).isNotNull();
    assertThat(field(Matcher.class, "cachedForwardFirstMatchDfa").get(hit)).isNotNull();
  }

  /** {@code (?m)^} in a DFA-mode prefix, at every kind of line terminator, from every position. */
  @ParameterizedTest
  @ValueSource(strings = {"(?m)(?:^|;)\\w+\\s*=[0-9]", "(?m)[ \\t]*(?:^|;)\\w+=\\d"})
  void lineStartInThePrefix(String regex) {
    for (int flags : new int[] {0, Pattern.UNIX_LINES}) {
      Pattern pattern = Pattern.compileWithReverseInnerMinInput(regex, flags, 0);
      assertThat(pattern.reverseInnerSearch().mode()).isEqualTo(ReverseInnerSearch.Mode.DFA);
      Pattern reference = Pattern.compileWithReverseInnerMinInput(regex, flags, Integer.MAX_VALUE);
      java.util.regex.Pattern jdk =
          java.util.regex.Pattern.compile(
              regex, flags == 0 ? 0 : java.util.regex.Pattern.UNIX_LINES);
      for (String line :
          List.of(
              "x=1\r\nab=2\r\n;cd=3",
              "x=1\rab=2\r;cd=3",
              "x=1\u2028ab=2\u0085cd=3\u2029ef=4",
              "x=1\nab=2\n\n;cd=3\r\n\r\nzz=9")) {
        String input = line.repeat(20);
        for (int from = 0; from <= input.length(); from++) {
          Matcher matcher = pattern.matcher(input);
          Matcher expected = reference.matcher(input);
          java.util.regex.Matcher jdkMatcher = jdk.matcher(input);
          boolean found = matcher.find(from);
          assertThat(found)
              .as("%s flags %d from %d", regex, flags, from)
              .isEqualTo(expected.find(from));
          assertThat(found).isEqualTo(jdkMatcher.find(from));
          if (found) {
            assertThat(matcher.start()).isEqualTo(expected.start()).isEqualTo(jdkMatcher.start());
            assertThat(matcher.end()).isEqualTo(expected.end()).isEqualTo(jdkMatcher.end());
          }
        }
      }
    }
  }

  /**
   * End assertions after the literal and line-anchored prefixes: every {@code find(from)}, find-all
   * with groups, and region search agrees with the ordinary path and {@code java.util.regex} across
   * every line terminator, with and without {@code UNIX_LINES}.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?m)(\\w+)\\s*=\\s*(\\w*)$",
        "(?m)[a-z]+\\s*@(\\w+)$",
        "(?m)\\w+\\s*@$",
        "(\\w+)\\s*:(?:(\\d+)|$)",
        "\\w+\\s*:(?:\\d+|\\z)",
        "\\w+\\s*:(?:\\d+|\\Z)",
        "(?m)^\\s*(\\w+)=>\\s*(\\w*)$",
        "(?m)^[a-z]+@x\\w*",
        "(?m)^[a-z]*@x(?:\\w+|$)",
        "(?m)\\w+\\s*\\x{1F600}(\\w*)$",
        "(?m)^\\w*\\x{1F600}@\\w*$",
        // The prefix can consume line terminators, so its line anchor falls inside the prefix scan.
        "(?m)^\\W*@x",
      })
  void endAssertionsAndLineAnchorsMatchJavaUtilRegex(String regex) {
    for (int flags : new int[] {0, Pattern.UNIX_LINES}) {
      Pattern pattern = Pattern.compileWithReverseInnerMinInput(regex, flags, 0);
      assertThat(pattern.reverseInnerSearch()).as(regex).isNotNull();
      assertThat(pattern.prog().anchorEnd()).isFalse();
      Pattern reference = Pattern.compileWithReverseInnerMinInput(regex, flags, Integer.MAX_VALUE);
      java.util.regex.Pattern jdk =
          java.util.regex.Pattern.compile(
              regex, flags == 0 ? 0 : java.util.regex.Pattern.UNIX_LINES);
      for (String input : lineInputs()) {
        String what = regex + " flags " + flags + " on " + input.substring(0, 30);
        for (int from = 0; from <= input.length(); from++) {
          Matcher matcher = pattern.matcher(input);
          Matcher expected = reference.matcher(input);
          java.util.regex.Matcher jdkMatcher = jdk.matcher(input);
          boolean found = matcher.find(from);
          assertThat(found).as("%s from %d", what, from).isEqualTo(expected.find(from));
          assertThat(found).as("%s from %d", what, from).isEqualTo(jdkMatcher.find(from));
          if (found) {
            assertThat(matcher.start()).isEqualTo(expected.start()).isEqualTo(jdkMatcher.start());
            assertThat(matcher.end()).isEqualTo(expected.end()).isEqualTo(jdkMatcher.end());
          }
        }
        List<Integer> all = findAll(pattern, input);
        assertThat(all).as(what).isEqualTo(findAll(reference, input));
        assertThat(all).as(what).isEqualTo(jdkFindAll(jdk, input));
      }
      // The searches above ran the reverse prefix DFA, so the plan wasn't just handed over.
      assertThat(pattern.cachedReverseInnerDfa()).as(regex).isNotNull();

      // Regions keep the ordinary path, which treats the region end as the text end under
      // anchoring bounds.
      Pattern regionOnly = Pattern.compileWithReverseInnerMinInput(regex, flags, 0);
      for (String input : lineInputs()) {
        for (boolean anchoring : new boolean[] {true, false}) {
          for (boolean transparent : new boolean[] {true, false}) {
            int start = 3;
            int end = input.length() - 5;
            Matcher matcher = regionOnly.matcher(input).region(start, end);
            matcher.useAnchoringBounds(anchoring).useTransparentBounds(transparent);
            java.util.regex.Matcher jdkMatcher = jdk.matcher(input).region(start, end);
            jdkMatcher.useAnchoringBounds(anchoring).useTransparentBounds(transparent);
            while (true) {
              boolean found = matcher.find();
              assertThat(found)
                  .as("%s region anchoring %s transparent %s", regex, anchoring, transparent)
                  .isEqualTo(jdkMatcher.find());
              if (!found) {
                break;
              }
              assertThat(matcher.start()).isEqualTo(jdkMatcher.start());
              assertThat(matcher.end()).isEqualTo(jdkMatcher.end());
            }
          }
        }
      }
      assertThat(regionOnly.cachedReverseInnerDfa()).as(regex).isNull();
    }
  }

  /** Lines that end with each terminator, with the literals at line starts, ends and mid-line. */
  private static List<String> lineInputs() {
    List<String> lines =
        List.of(
            "ab = cd",
            "k@x1",
            "@xq",
            "x:12",
            "x:",
            "zz@",
            "  q=>r",
            "=>s",
            "ab" + EMOJI + "cd",
            EMOJI + "@w",
            "word word",
            "say k@x2 q=>t ab" + EMOJI + "c x:3",
            "ef=",
            "a" + EMOJI);
    List<String> inputs = new ArrayList<>();
    for (String terminator : List.of("\r\n", "\r", "\n", "\u0085", "\u2028", "\u2029")) {
      String text = String.join(terminator, lines);
      inputs.add(text + terminator + text);
      inputs.add(text + terminator + text + terminator);
    }
    // Mixed terminators, blank lines, a CR at the very end, and lone surrogates near the literals.
    inputs.add(String.join("\r\n\n", lines) + "\r" + String.join("\n\r", lines) + "\u2028\r\n\r");
    inputs.add(
        String.join("\n", lines).replace("@", "\uD83D@").replace("=", "=\uDE00") + "\n\uDE00x:");
    // Line starts between a CR and an LF, and after a lone CR, right before the literal.
    inputs.add(String.join("a\r\n@x \r\n\r@x\r @x\n\r\n@x", lines));
    return inputs;
  }

  /**
   * A forward DFA that gives up on its budget, a prefix DFA that does, and a prefix DFA that can't
   * tell where the match starts all hand the search over; the ordinary path finds the same match.
   */
  @Test
  void undecidedDfasHandOver() {
    Random random = new Random(1);
    StringBuilder ab = new StringBuilder();
    for (int i = 0; i < 50_000; i++) {
      ab.append(random.nextBoolean() ? 'a' : 'b');
    }
    String pad = " ".repeat(300);
    List<List<String>> rows =
        List.of(
            List.of("\\w+\\s*=[ab]*a[ab]{16}z", pad + "k=" + ab),
            List.of("[ab]{14}a[ab]*=", pad + ab + "="),
            List.of("(?:\\B|a)b+\\s*=", "xx ab= ".repeat(60)));
    for (List<String> row : rows) {
      String regex = row.get(0);
      String input = row.get(1);
      Pattern pattern = Pattern.compileWithReverseInnerMinInput(regex, 0, 0);
      assertThat(pattern.reverseInnerSearch()).as(regex).isNotNull();
      Matcher matcher = pattern.matcher(input);
      Matcher expected =
          Pattern.compileWithReverseInnerMinInput(regex, 0, Integer.MAX_VALUE).matcher(input);
      boolean found = matcher.find();
      assertThat(found).as(regex).isEqualTo(expected.find());
      if (found) {
        assertThat(matcher.start()).isEqualTo(expected.start());
        assertThat(matcher.end()).isEqualTo(expected.end());
      }
      // A hand-over pauses the search up to what it read.
      assertThat(matcher.reverseInnerResume).as(regex).isPositive();
    }
    String ambiguous = "(?:\\B|a)b+\\s*=";
    String input = "xx ab= ".repeat(60);
    assertThat(findAll(Pattern.compile(ambiguous), input)).isEqualTo(jdkFindAll(ambiguous, input));
  }

  @Test
  void matchAtTheStartSkipsTheReverseScan() {
    // DFA mode: the prefix DFA is only built when a hit needs the reverse scan.
    String regex = "\\w+\\s*=";
    Pattern atStart = Pattern.compile(regex);
    Matcher matcher = atStart.matcher("key = value " + PROSE.repeat(8));
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("key =");
    assertThat(atStart.cachedReverseInnerDfa()).isNull();

    // No match at the start: the first hit's own prefix start is found as usual.
    for (String input :
        List.of(
            "  key = value " + PROSE.repeat(8),
            "= key = value " + PROSE.repeat(8),
            "a.b = value " + PROSE.repeat(8),
            "a=" + "b".repeat(300) + " c = d")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(findAll(pattern, input)).as(input).isEqualTo(jdkFindAll(regex, input));
    }
    Pattern later = Pattern.compile(regex);
    assertThat(later.matcher("  key = value " + PROSE.repeat(8)).find()).isTrue();
    assertThat(later.cachedReverseInnerDfa()).isNotNull();
  }

  @Test
  void startTryBailoutAndAmbiguousPrefixPreservePausePosition() {
    // Forward DFA bailout inside matchAtStart hands over immediately without building the prefix
    // DFA and preserves the scan's stop position in reverseInnerResume.
    String bailRegex = "\\w+\\s*=[ab]*a[ab]{16}z";
    String bailInput = "k=" + randomChars(new Random(1), 50_000, 'a', 'b');
    Pattern bailPattern = Pattern.compile(bailRegex);
    Matcher bailMatcher = bailPattern.matcher(bailInput);
    assertThat(bailMatcher.find()).isFalse();
    assertThat(bailPattern.cachedReverseInnerDfa()).isNull();
    assertThat(bailMatcher.reverseInnerResume).isGreaterThan(1_000);

    // Mid-scan cache reset followed by bailout inside matchAtStart preserves the full stop
    // position so later finds inside that prefix don't re-enter the search.
    Random cacheResetRandom = new Random(7);
    String cacheResetRegex = "\\w+\\s*=(?:[ab]*a[ab]{12}[c=x]+[de]*d[de]{16}z|x)";
    String cacheResetInput =
        "k="
            + randomChars(cacheResetRandom, 15_000, 'a', 'b')
            + "a".repeat(13)
            + ("c".repeat(97) + "c=x").repeat(1_500)
            + randomChars(cacheResetRandom, 60_000, 'd', 'e');
    Pattern cacheResetPattern = Pattern.compile(cacheResetRegex);
    Matcher cacheResetMatcher = cacheResetPattern.matcher(cacheResetInput);
    assertThat(cacheResetMatcher.find()).isTrue();
    assertThat(cacheResetMatcher.group()).endsWith("c=x");
    assertThat(cacheResetPattern.cachedReverseInnerDfa()).isNull();
    assertThat(cacheResetMatcher.reverseInnerResume).isGreaterThan(150_000);
    int matches = 1;
    while (cacheResetMatcher.find()) {
      matches++;
    }
    assertThat(matches).isEqualTo(1_500);
    assertThat(cacheResetPattern.cachedReverseInnerDfa()).isNull();

    // Ambiguous prefixStart hand-over after matchAtStart preserves matchAtStart's stop position.
    String ambiguousRegex = "(?:\\B|a)b+\\s*=(?:[^\\n]*;|\\d)";
    String ambiguousInput = "ab=c ab=1 " + "c".repeat(20_000);
    Pattern ambiguousPattern = Pattern.compile(ambiguousRegex);
    Matcher ambiguousMatcher = ambiguousPattern.matcher(ambiguousInput);
    assertThat(ambiguousMatcher.find()).isTrue();
    assertThat(ambiguousMatcher.start()).isEqualTo(5);
    assertThat(ambiguousMatcher.end()).isEqualTo(9);
    assertThat(ambiguousMatcher.reverseInnerResume).isEqualTo(ambiguousInput.length());
    assertThat(ambiguousMatcher.find()).isFalse();
  }

  private static String randomChars(Random random, int length, char zero, char one) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(random.nextBoolean() ? zero : one);
    }
    return sb.toString();
  }

  @Test
  void tailRejectKeepsTheCompositeRejectsOtherFilters() throws Exception {
    // The reject's character class is ';', which "->" doesn't contain.
    Pattern arrow = Pattern.compile("\\w+\\s*->\\s*\\w+;");
    assertThat(arrow.reverseInnerSearch().literal()).isEqualTo("->");
    assertThat(tailReject(arrow)).isInstanceOf(RejectPrefilter.CharClass.class);
    String arrows = "then a -> b and c -> d, ".repeat(20);
    assertThat(arrow.matcher(arrows).find()).isFalse();
    assertThat(arrow.matcher(arrows + "x -> y;").find()).isTrue();
    // Any occurrence of "=foo" satisfies the reject's other filter, so there is no tail.
    assertThat(tailReject(Pattern.compile("\\w+\\s*=foo\\d"))).isNull();
    assertThat(tailReject(Pattern.compile("\\w+\\s*="))).isNull();

    // The tail's '=' comes before the literal ".json": the tail runs from the search start, not
    // from the hit.
    String regex = "\\w+\\s*=\\s*\\w+\\.json";
    Pattern json = Pattern.compileWithReverseInnerMinInput(regex, 0, 0);
    assertThat(json.reverseInnerSearch().literal()).isEqualTo(".json");
    assertThat(tailReject(json)).isNotNull();
    for (String input :
        List.of(
            "see config.json and data.json ".repeat(12),
            "see config.json and data.json ".repeat(12) + "a = b.json",
            "x".repeat(300) + " a = b.json",
            "k = v; see config.json ".repeat(12))) {
      assertThat(findAll(json, input)).as(input).isEqualTo(jdkFindAll(regex, input));
    }
  }

  private static Object reject(Pattern pattern) throws ReflectiveOperationException {
    return field(Matcher.ReverseInnerPreparedRunner.class, "reject")
        .get(pattern.preparedMatchRunner(false));
  }

  private static Object tailReject(Pattern pattern) throws ReflectiveOperationException {
    return field(Matcher.ReverseInnerPreparedRunner.class, "tailReject")
        .get(pattern.preparedMatchRunner(false));
  }

  private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static int searchFrom(Matcher matcher) throws ReflectiveOperationException {
    Field field = Matcher.class.getDeclaredField("searchFrom");
    field.setAccessible(true);
    return field.getInt(matcher);
  }

  private static List<String> inputs() {
    StringBuilder mixed = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      mixed.append(i % 7 == 0 ? "key=value " : "word ");
      mixed.append(i % 11 == 0 ? "a.b@example.com " : "");
      mixed.append(i % 13 == 0 ? "10.0.0." + i + " " : "");
      mixed.append(i % 17 == 0 ? "http://x.y/z " : "");
      mixed.append(i % 19 == 0 ? "=" + EMOJI + "=k " : "");
      mixed.append(i % 23 == 0 ? "a" + EMOJI + "b;" : "");
    }
    return List.of(
        PROSE.repeat(10),
        mixed.toString(),
        "a=".repeat(500) + ";",
        "a=b ".repeat(300),
        "x@y ".repeat(300) + "ab@cd.ef",
        "1.2.3.".repeat(200) + "4",
        " ".repeat(300) + "a" + EMOJI + EMOJI + "b");
  }

  private static List<Integer> findAll(Pattern pattern, String input) {
    List<Integer> result = new ArrayList<>();
    Matcher matcher = pattern.matcher(input);
    while (matcher.find()) {
      for (int g = 0; g <= matcher.groupCount(); g++) {
        result.add(matcher.start(g));
        result.add(matcher.end(g));
      }
    }
    return result;
  }

  private static List<Integer> jdkFindAll(String regex, String input) {
    return jdkFindAll(java.util.regex.Pattern.compile(regex), input);
  }

  private static List<Integer> jdkFindAll(java.util.regex.Pattern pattern, String input) {
    List<Integer> result = new ArrayList<>();
    java.util.regex.Matcher matcher = pattern.matcher(input);
    while (matcher.find()) {
      for (int g = 0; g <= matcher.groupCount(); g++) {
        result.add(matcher.start(g));
        result.add(matcher.end(g));
      }
    }
    return result;
  }
}

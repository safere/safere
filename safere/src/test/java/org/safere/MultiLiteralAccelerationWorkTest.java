// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisabledForCrosscheck("SafeRE work-counter scaling checks for multi-literal accelerators")
@Tag("work-counter")
class MultiLiteralAccelerationWorkTest {

  private static final EnginePathOptions ACCELERATOR_ONLY =
      EnginePathOptions.builder().literalFastPaths(false).build();

  /** The alternatives share no common prefix, which would be factored out of the alternation. */
  private static final String LONG_NEAR_MISS_ALTERNATION =
      IntStream.range(10, 41)
          .mapToObj(suffix -> "a".repeat(200) + suffix)
          .collect(Collectors.joining("|", "(?i)", "|" + "b".repeat(202)));

  @Test
  void stringWindowedMultiLiteralNearMissScalesLinearly() {
    Pattern pattern =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig", 0, ACCELERATOR_ONLY);
    String small = "a".repeat(4_096);
    String large = "a".repeat(16_384);

    long smallWork =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(small).find()).isFalse());
    long largeWork =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(large).find()).isFalse());

    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 8L);
  }

  @ParameterizedTest
  @MethodSource
  void multiLiteralNearMissScalesLinearly(String regex, String unit) {
    assertMissScalesLinearly(() -> Pattern.compile(regex, 0, ACCELERATOR_ONLY), unit, 2_048);
  }

  static Stream<Arguments> multiLiteralNearMissScalesLinearly() {
    String latin = "a".repeat(64) + "z|silva|kelvin|irene|martin|oscar";
    String cyrillic = "а".repeat(32) + "я|Москва|Казань|Самара|Тверь";
    return Stream.of(
        Arguments.of("(?i)" + latin, "a"),
        Arguments.of("(?iu)" + latin, "a"),
        Arguments.of(cyrillic, "а"),
        Arguments.of("(?iu)" + cyrillic, "а"),
        Arguments.of("北".repeat(32) + "京|上海|广州|深圳|杭州", "北"));
  }

  @ParameterizedTest
  @CsvSource({
    "[0-9]+(?:kg|lb|oz), 'kg lb oz 123 '",
    "(?iu)[0-9]+(?:москва|казань), 'москва казань 12 '",
    "(?i)[0-9]+(?:alpha|bravo|charlie|delta|echo), 'alpha bravo charlie delta echo 12 '",
    "(?:alpha|bravo|charlie|delta|echo)\\d, 'alphaX bravoX charlieX deltaX echoX '",
    "(?iu)(?:москва|казань)\\d, 'москваX казаньX '",
  })
  void literalsWithoutTheirContextScaleLinearly(String regex, String unit) {
    assertMissScalesLinearly(() -> Pattern.compile(regex), unit, 200);
  }

  /**
   * Checks both kinds of input at {@code repeats} and at four times as many units. Each search gets
   * a new pattern, because a DFA that already has its states calls the scan less often.
   */
  private static void assertMissScalesLinearly(
      Supplier<Pattern> patterns, String unit, int repeats) {
    String small = unit.repeat(repeats);
    String large = unit.repeat(4 * repeats);
    Utf8Input smallUtf8 = Utf8Input.validated(small.getBytes(UTF_8));
    Utf8Input largeUtf8 = Utf8Input.validated(large.getBytes(UTF_8));

    SoftAssertions.assertSoftly(softly -> {
      softly
          .assertThat(workOfMiss(patterns.get(), large))
          .as("String work")
          .isPositive()
          .isLessThanOrEqualTo(5 * workOfMiss(patterns.get(), small))
          .isLessThanOrEqualTo(large.length() * 12L);
      softly
          .assertThat(workOfMiss(patterns.get(), largeUtf8))
          .as("UTF-8 work")
          .isPositive()
          .isLessThanOrEqualTo(5 * workOfMiss(patterns.get(), smallUtf8))
          .isLessThanOrEqualTo(largeUtf8.length() * 12L);
    });
  }

  /**
   * On these inputs the 2-gram shifts are one position and no candidate reaches verification, so
   * only the skipped distance tells the scan apart from a profitable one. Where no input character
   * starts a match, the DFA stays in its start state and may call the scan again.
   */
  @ParameterizedTest
  @CsvSource({
    "(?i)aaaaab|cccccd, a",
    "(?i)xaaaab|yccccd, a",
    "(?iu)ааааая|ввввво, а",
    "(?iu)жааааб|звввво, а",
  })
  void stringHashChainBacksOffWhenShiftsStaySmall(String regex, String unit) {
    Pattern pattern = Pattern.compile(regex);
    String text = unit.repeat(8_192);
    assertBacksOff(text.length(), () -> assertThat(pattern.matcher(text).find()).isFalse());

    Matcher region = pattern.matcher("z" + text + "z").region(1, text.length() + 1);
    assertBacksOff(text.length(), () -> assertThat(region.find()).isFalse());
  }

  /** The UTF-8 counterpart; a run of a two-byte character shifts by two bytes per probe. */
  @ParameterizedTest
  @ValueSource(strings = {"(?i)aaaaab|cccccd", "(?i)xaaaab|yccccd"})
  void utf8HashChainBacksOffWhenShiftsStaySmall(String regex) {
    Pattern pattern = Pattern.compile(regex);
    Utf8Input input = Utf8Input.validated("a".repeat(8_192).getBytes(UTF_8));

    assertBacksOff(input.length(), () -> assertThat(pattern.matcher(input).find()).isFalse());
  }

  /** Checks that the scan stops early and that the DFA does not repeat what it covered. */
  private static void assertBacksOff(int length, Runnable search) {
    WorkCounter.Breakdown work = WorkCounter.countAllForTesting(search);

    assertThat(work.units()).as("scan work in %s", work).isLessThanOrEqualTo(length / 4);
    assertThat(work.units() + work.forwardDfaSteps())
        .as("scan and DFA work in %s", work)
        .isLessThanOrEqualTo(length + length / 4);
  }

  /**
   * A separator returns the DFA to its start state, where it calls the scan again. Each call may
   * therefore do only as much verification as the input it covers justifies.
   */
  @ParameterizedTest
  @MethodSource
  void separatedLongNearMissesScaleLinearly(String unit) {
    assertMissScalesLinearly(
        () -> Pattern.compile(LONG_NEAR_MISS_ALTERNATION), unit, 20_000 / unit.length());
  }

  static Stream<Named<String>> separatedLongNearMissesScaleLinearly() {
    return Stream.of(
        Named.of("adjacent near misses", "a".repeat(200) + "!"),
        Named.of("one short near miss per 64 units", "aaa!" + "x".repeat(60)));
  }

  private static long workOfMiss(Pattern pattern, String text) {
    return WorkCounter.countWithForwardDfaStepsForTesting(
        () -> assertThat(pattern.matcher(text).find()).isFalse());
  }

  private static long workOfMiss(Pattern pattern, Utf8Input input) {
    return WorkCounter.countWithForwardDfaStepsForTesting(
        () -> assertThat(pattern.find(input)).isFalse());
  }

  /** The last alternative matches, so every other one is searched for first. */
  @ParameterizedTest
  @ValueSource(ints = {25, 60, 300})
  void nearbyMatchesOfTheLastAlternativeCostABoundedWindow(int gap) {
    Pattern pattern = Pattern.compile("Москва|Казань|Самара|Тверь|Пермь|Вологда|Рязань|Тула");
    String text = ("x".repeat(gap) + "Тула").repeat(400);

    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(text).results()).hasSize(400));

    assertThat(work).isLessThanOrEqualTo(text.length() * 20L);
  }

  /** Long literals share the run before each match, so every position in it starts a near miss. */
  @ParameterizedTest
  @CsvSource({
    "Казань, а, 20",
    "Казань, а, 49",
    "Казань, а, 300",
    "Bravo, a, 20",
    "Bravo, a, 49",
    "Bravo, a, 300",
  })
  void longNearMissesBeforeEachMatchCostABoundedWindow(String hit, String unit, int run) {
    String prefix = unit.repeat(40);
    Pattern pattern =
        Pattern.compile(
            String.join("|", hit, prefix + "1", prefix + "2", prefix + "3", prefix + "4"));
    String text = (unit.repeat(run) + hit + " ").repeat(400);

    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(text).results()).hasSize(400));

    assertThat(work).isLessThanOrEqualTo(text.length() * 20L);
  }

  /** Short near misses cost less than one search of a window for each literal. */
  @ParameterizedTest
  @ValueSource(strings = {"Казань", "tiger"})
  void shortNearMissesDoNotStartTheWindowSearch(String hit) {
    Pattern pattern = Pattern.compile("Zaaa1|Zaaa2|Zaaa3|Zaaa4|" + hit);
    String text = ("Zaaa".repeat(12) + hit).repeat(400);

    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(text).results()).hasSize(400));

    assertThat(work).isLessThanOrEqualTo(text.length() * 8L);
  }

  /** The digit anchors the literals as their rarest character, but only it occurs in the text. */
  @Test
  void commonAnchorsFallBackToTheFirstCharacter() {
    String prefix = "ж" + "о".repeat(30);
    Pattern pattern =
        Pattern.compile(
            String.join("|", "Казань", prefix + "1", prefix + "2", prefix + "3"),
            0,
            ACCELERATOR_ONLY);
    String text = "1yyyyy2yyyy3yyyyyyy".repeat(400);

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(text).find()).isFalse());

    // A scan that gives up at the digits starts again about every 65 characters.
    assertThat(work.startScanCalls()).as("start scans in %s", work).isLessThanOrEqualTo(1);
  }

  /** The other case of the anchor never occurs, so each search for it covers a whole window. */
  @ParameterizedTest
  @CsvSource({"(?i)key, Kxx", "(?i)keyword_to_find, Kexx"})
  void denseAnchorsOfOneCaseDoNotRescanForTheOther(String regex, String unit) {
    Pattern pattern = Pattern.compile(regex);
    String text = unit.repeat(4_096);

    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(text).find()).isFalse());

    assertThat(work).isLessThanOrEqualTo(text.length() * 16L);
  }

  /**
   * These windows are too short for Teddy, so nothing but the DFA may look at the near misses: a
   * hash chain would start again from every position that has no digit before it.
   */
  @ParameterizedTest
  @MethodSource
  void shortWindowNearMissAfterLeadingClassIsReadOnce(String regex, String unit) {
    Pattern pattern = Pattern.compile(regex);
    Utf8Input input =
        Utf8Input.validated(unit.repeat(1_000 / unit.getBytes(UTF_8).length).getBytes(UTF_8));

    assertThat(workOfMiss(pattern, input)).isPositive().isLessThanOrEqualTo(input.length() * 4L);
  }

  static Stream<Arguments> shortWindowNearMissAfterLeadingClassIsReadOnce() {
    return Stream.of(
        Arguments.of("(?i)[0-9]+(?:banana|" + nearMisses("a", 200) + ")", "a"),
        Arguments.of("[0-9]+(?:" + "а".repeat(400) + "я|Москва|Казань|Самара|Тверь)", "а"),
        Arguments.of("(?i)[0-9]+(?:afoo|bfoo|cfoo|dfoo|efoo)", "x"));
  }

  /** Each match follows a run of near misses, so few of the 500 searches may start with a scan. */
  @ParameterizedTest
  @MethodSource
  void repeatedFindStopsSearchingAmongNearMisses(String regex, String unit, String hit) {
    Pattern pattern = Pattern.compile(regex);
    Utf8Input input =
        Utf8Input.validated((unit.repeat(50) + hit + " ").repeat(500).getBytes(UTF_8));

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(findCount(pattern, input)).isEqualTo(500));

    assertThat(work.startScanCalls()).as("start scans in %s", work).isLessThanOrEqualTo(125);
  }

  static Stream<Arguments> repeatedFindStopsSearchingAmongNearMisses() {
    return Stream.of(
        Arguments.of("(?iu)казань|" + nearMisses("а", 40), "а", "Казань"),
        Arguments.of("Казань|" + nearMisses("а", 40), "а", "Казань"),
        Arguments.of("Казань|" + "а".repeat(40) + "б|" + "а".repeat(41) + "в", "а", "Казань"),
        Arguments.of("(?i)bravo|" + nearMisses("a", 40), "a", "Bravo"));
  }

  @Test
  void prefixOnlySearchIsQuarantinedWhereTheSuffixKeepsFailing() {
    Pattern pattern = Pattern.compile("(?:alpha|bravo|charlie)\\d");
    Utf8Input input = Utf8Input.validated("alphaX bravoX ".repeat(500).getBytes(UTF_8));

    WorkCounter.StartAccelerationWork work =
        WorkCounter.countStartAccelerationForTesting(
            () -> assertThat(pattern.find(input)).isFalse());

    assertThat(work.quarantines()).isPositive();
  }

  /** Returns eight alternatives that differ from a run of {@code unit} in their last character. */
  private static String nearMisses(String unit, int length) {
    return IntStream.range(0, 8)
        .mapToObj(i -> unit.repeat(length) + (char) (unit.charAt(0) + 1 + i))
        .collect(Collectors.joining("|"));
  }

  private static int findCount(Pattern pattern, Utf8Input input) {
    Utf8Matcher matcher = pattern.matcher(input);
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }
}

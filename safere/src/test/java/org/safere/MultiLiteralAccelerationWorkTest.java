// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

  @Test
  void caseInsensitiveAndNonAsciiMultiLiteralNearMissScalesLinearly() {
    for (String regex :
        new String[] {
          "(?i)" + "a".repeat(64) + "z|silva|kelvin|irene|martin|oscar",
          "(?iu)" + "a".repeat(64) + "z|silva|kelvin|irene|martin|oscar",
          "а".repeat(32) + "я|Москва|Казань|Самара|Тверь",
          "(?iu)" + "а".repeat(32) + "я|Москва|Казань|Самара|Тверь",
          "北".repeat(32) + "京|上海|广州|深圳|杭州"
        }) {
      Pattern pattern = Pattern.compile(regex, 0, ACCELERATOR_ONLY);
      String unit =
          regex.startsWith("а") || regex.contains("а".repeat(4))
              ? "а"
              : regex.contains("北") ? "北" : "a";
      String smallStr = unit.repeat(2_048);
      String largeStr = unit.repeat(8_192);

      long smallStringWork =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.matcher(smallStr).find()).isFalse());
      long largeStringWork =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.matcher(largeStr).find()).isFalse());
      assertThat(largeStringWork)
          .as("String work scaling for %s", regex)
          .isLessThanOrEqualTo(Math.max(smallStringWork * 5, largeStr.length() * 12L));

      Utf8Input smallUtf8 = Utf8Input.validated(smallStr.getBytes(UTF_8));
      Utf8Input largeUtf8 = Utf8Input.validated(largeStr.getBytes(UTF_8));
      long smallUtf8Work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(smallUtf8)).isFalse());
      long largeUtf8Work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(largeUtf8)).isFalse());
      assertThat(largeUtf8Work)
          .as("UTF-8 work scaling for %s", regex)
          .isLessThanOrEqualTo(Math.max(smallUtf8Work * 5, largeUtf8.length() * 12L));
    }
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
    Pattern pattern = Pattern.compile(LONG_NEAR_MISS_ALTERNATION);
    String small = unit.repeat(10_000 / unit.length());
    String large = unit.repeat(80_000 / unit.length());

    SoftAssertions.assertSoftly(softly -> {
      softly
          .assertThat(workOfMiss(() -> pattern.matcher(large).find()))
          .as("String work")
          .isLessThanOrEqualTo(12 * workOfMiss(() -> pattern.matcher(small).find()))
          .isLessThanOrEqualTo(large.length() * 12L);
      Utf8Input smallUtf8 = Utf8Input.validated(small.getBytes(UTF_8));
      Utf8Input largeUtf8 = Utf8Input.validated(large.getBytes(UTF_8));
      softly
          .assertThat(workOfMiss(() -> pattern.find(largeUtf8)))
          .as("UTF-8 work")
          .isLessThanOrEqualTo(12 * workOfMiss(() -> pattern.find(smallUtf8)))
          .isLessThanOrEqualTo(large.length() * 12L);
    });
  }

  static Stream<Named<String>> separatedLongNearMissesScaleLinearly() {
    return Stream.of(
        Named.of("adjacent near misses", "a".repeat(200) + "!"),
        Named.of("one short near miss per 64 units", "aaa!" + "x".repeat(60)));
  }

  private static long workOfMiss(BooleanSupplier search) {
    return WorkCounter.countWithForwardDfaStepsForTesting(
        () -> assertThat(search.getAsBoolean()).isFalse());
  }

  /** The last alternative matches, so every other one is searched for first. */
  @ParameterizedTest
  @ValueSource(ints = {25, 60, 300})
  void nearbyMatchesOfTheLastAlternativeCostABoundedWindow(int gap) {
    Pattern pattern = Pattern.compile("alpha|bravo|charlie|delta|echo|foxtrot|golf|hotel");
    String text = ("x".repeat(gap) + "hotel").repeat(400);

    long work =
        WorkCounter.countWithForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(text).results()).hasSize(400));

    assertThat(work).isLessThanOrEqualTo(text.length() * 20L);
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

  @Test
  void leadingExpansionAndPrefixOnlyMultiLiteralNearMissScaleLinearly() {
    record Case(String regex, String unit) {}
    Case[] cases = {
      new Case("[0-9]+(?:kg|lb|oz)", "kg lb oz 123 "),
      new Case("(?iu)[0-9]+(?:москва|казань)", "москва казань 12 "),
      new Case("(?:alpha|bravo|charlie|delta|echo)\\d", "alphaX bravoX charlieX deltaX echoX ")
    };
    for (Case c : cases) {
      Pattern pattern = Pattern.compile(c.regex());
      String smallStr = c.unit().repeat(200);
      String largeStr = c.unit().repeat(800);

      long smallStringWork =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.matcher(smallStr).find()).isFalse());
      long largeStringWork =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.matcher(largeStr).find()).isFalse());
      assertThat(largeStringWork)
          .as("String work scaling for %s", c.regex())
          .isLessThanOrEqualTo(Math.max(smallStringWork * 5, largeStr.length() * 12L));

      Utf8Input smallUtf8 = Utf8Input.validated(smallStr.getBytes(UTF_8));
      Utf8Input largeUtf8 = Utf8Input.validated(largeStr.getBytes(UTF_8));
      long smallUtf8Work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(smallUtf8)).isFalse());
      long largeUtf8Work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(largeUtf8)).isFalse());
      assertThat(largeUtf8Work)
          .as("UTF-8 work scaling for %s", c.regex())
          .isLessThanOrEqualTo(Math.max(smallUtf8Work * 5, largeUtf8.length() * 12L));
    }
  }
}

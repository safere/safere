// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("SafeRE work counters and execution paths")
@Tag("work-counter")
class LiteralAlternationWorkTest {
  @Test
  void earlyMatchesDoNotScanTheUnrelatedTail() {
    Pattern pattern = Pattern.compile("apple|banana|cherry");
    for (String literal : new String[] {"apple", "banana", "cherry"}) {
      for (int offset : new int[] {0, 1_023, 1_024, 2_048, 3_072, 8_192, 16_384, 65_536}) {
        String prefix = "x".repeat(offset) + literal;
        long shorter = work(pattern, prefix + "x".repeat(Math.max(32_768, offset * 2)));
        long longer = work(pattern, prefix + "x".repeat(1_048_576));
        assertThat(shorter).isPositive();
        assertThat(longer).as("%s at %s", literal, offset).isLessThanOrEqualTo(shorter * 2);
      }
    }
  }

  @Test
  void failedSearchesKeepLinearWorkAcrossGrowingWindows() {
    for (String regex :
        new String[] {"apple|banana|cherry", "apple|banana|cherry|durian|elderberry|fig"}) {
      Pattern pattern = Pattern.compile(regex);
      long shorter =
          WorkCounter.countForTesting(
              () -> assertThat(pattern.matcher("x".repeat(32_768)).find()).isFalse());
      long longer =
          WorkCounter.countForTesting(
              () -> assertThat(pattern.matcher("x".repeat(131_072)).find()).isFalse());
      assertThat(shorter).isPositive();
      assertThat(longer).as(regex).isLessThanOrEqualTo(shorter * 6);
    }
  }

  @Test
  void earlyShortMatchSkipsUnrelatedLongAlternatives() {
    String text = "hit" + "x".repeat(65_536);
    for (int length : new int[] {64, 1_024, 8_192}) {
      Pattern pattern = Pattern.compile("a".repeat(length) + "|be|cat|dog|egg|hit");
      assertThat(work(pattern, text)).isPositive().isLessThan(32);
      assertThat(utf8Work(pattern, text, true)).isPositive().isLessThan(32);
    }
  }

  @Test
  void longLiteralVerificationStaysBoundedAsNeedlesAndInputGrow() {
    for (int length : new int[] {64, 512, 2_048, 16_384}) {
      String literal = "a".repeat(length - 2) + "ba";
      Pattern pattern = Pattern.compile(literal + "|middle|end");
      // At twice the literal length, later windows cannot dilute the cost of repeated
      // lookahead if the search starts with a window smaller than the longest literal.
      for (int inputLength : new int[] {2 * length, 16 * length}) {
        String text = "a".repeat(inputLength);
        long stringWork =
            WorkCounter.countForTesting(() -> assertThat(pattern.matcher(text).find()).isFalse());
        assertThat(stringWork)
            .as("String with literal length %d and input length %d", length, inputLength)
            .isPositive()
            .isLessThan(16L * inputLength);
        assertThat(utf8Work(pattern, text, false))
            .as("UTF-8 with literal length %d and input length %d", length, inputLength)
            .isPositive()
            .isLessThan(16L * inputLength);
      }
    }
  }

  @Test
  void predicateKeepsDenseLongLiteralMissesAndLateHitsBounded() {
    Pattern pattern = Pattern.compile("a".repeat(4_096) + "z|banana|cherry|durian|elderberry|fig");
    assertThat(pattern.rejectPrefilter()).isNull();
    Predicate<String> predicate = pattern.asPredicate();
    String gap = "a".repeat(16_384);
    assertThat(
            WorkCounter.countWithForwardDfaStepsForTesting(
                () -> assertThat(predicate.test(gap)).isFalse()))
        .isPositive()
        .isLessThan(32L * gap.length());
    assertThat(
            WorkCounter.countWithForwardDfaStepsForTesting(
                () -> assertThat(predicate.test(gap + "cherry")).isTrue()))
        .isPositive()
        .isLessThan(32L * gap.length());
  }

  @Test
  void continuationThroughDenseLongLiteralMissesKeepsWorkBounded() {
    Pattern pattern =
        Pattern.compile(
            "banana|" + "a".repeat(4_096) + "z|cherry",
            0,
            EnginePathOptions.builder().startAcceleration(false).build());
    for (int length : new int[] {16_384, 65_536}) {
      String text = "banana" + "a".repeat(length) + "cherry";
      Matcher string = pattern.matcher(text);
      Utf8Matcher utf8 = pattern.matcher(Utf8Input.validated(text.getBytes(UTF_8)));
      assertThat(continuationWork(string::find, string::start, length + 6))
          .isPositive()
          .isLessThan(16L * length);
      assertThat(continuationWork(utf8::find, utf8::start, length + 6))
          .isPositive()
          .isLessThan(16L * length);
    }
  }

  @Test
  void denseTailHandoffKeepsDfaWorkIndependentOfSkippedPadding() {
    Pattern pattern =
        Pattern.compile(
            "ababbbaaabbbbabb|baaaabbbabaabbaa",
            0,
            EnginePathOptions.builder().startAcceleration(false).build());
    String tail = "aabb".repeat(1_024);
    long shortPaddingSteps = paddedMissDfaSteps(pattern, tail, 4_096);
    assertThat(shortPaddingSteps).isPositive();
    assertThat(paddedMissDfaSteps(pattern, tail, 262_144)).isEqualTo(shortPaddingSteps);
  }

  @Test
  void repeatedSparseMatchesDoNotRescanTheRemainingTail() {
    Pattern pattern = Pattern.compile("apple|banana|cherry");
    for (int gap : new int[] {1, 1_024, 4_096}) {
      String segment = "x".repeat(gap) + "cherry";
      long shorter = allWork(pattern, segment.repeat(16));
      long longer = allWork(pattern, segment.repeat(64));
      assertThat(longer).as("gap %s", gap).isLessThanOrEqualTo(shorter * 6);
    }
  }

  @Test
  void alternativesWithoutAWholeInputFilterDoNotScanBeyondALateMatch() {
    for (String regex :
        new String[] {"apple|banana|cherry|durian|elderberry|fig", "foo|barfoo", "a|ab"}) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.preparedMatchRunner(false))
          .as(regex)
          .isInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
      assertThat(pattern.rejectPrefilter()).as(regex).isNull();
      String literal = regex.substring(regex.lastIndexOf('|') + 1);
      String prefix = "x".repeat(8_192) + literal;
      long shorter = work(pattern, prefix + "x".repeat(8_192));
      long longer = work(pattern, prefix + "x".repeat(65_536));
      assertThat(shorter).isPositive();
      assertThat(longer).as(regex).isLessThanOrEqualTo(shorter * 2);
    }
  }

  @Test
  void utf8SearchesOnDenseFirstBytesStayLinearAndLocal() {
    assumeFalse(
        VectorScanProviders.vectorProviderAvailable(),
        "The UTF-8 literal search is off when the vector Teddy scan is available");
    // "ab " starts two of the literals often enough for the UTF-8 literal search to run.
    for (String regex :
        new String[] {
          "apple|banana|cherry",
          "blossom|sparkling|gardens",
          "ab|cherry|abc",
          "north|south|east|west|upper|lower"
        }) {
      Pattern pattern = Pattern.compile(regex);
      String filler = regex.startsWith("ab|") ? "aa bb " : "ab bc ";
      long shorter = utf8Work(pattern, filler.repeat(5_000), false);
      long longer = utf8Work(pattern, filler.repeat(20_000), false);
      assertThat(shorter).isPositive();
      assertThat(longer).as(regex).isLessThanOrEqualTo(shorter * 6);
      String literal = regex.substring(regex.lastIndexOf('|') + 1);
      for (int offset : new int[] {0, 1_000, 4_000}) {
        String prefix = filler.repeat(offset) + literal;
        long early = utf8Work(pattern, prefix + filler.repeat(Math.max(8_000, offset * 2)), true);
        long late = utf8Work(pattern, prefix + filler.repeat(200_000), true);
        assertThat(late).as("%s at %s", regex, offset).isLessThanOrEqualTo(early * 2);
      }
    }
  }

  @Test
  void manyInitialsKeepSparseAndDenseSearchesLinearAndLocal() {
    Pattern pattern = Pattern.compile("north|south|east|west|upper|lower|front|back");
    // Prepare the lazy reverse DFA program once so its one-time re-parse is not charged solely
    // to the first (100k-tail) matching UTF-8 call below.
    pattern.flatReverseDfaProg();
    for (String filler : new String[] {"x", "n s e w u l f b ", "日本語😀"}) {
      String shorter = filler.repeat(2_000);
      String longer = filler.repeat(8_000);
      long shortMiss =
          WorkCounter.countForTesting(() -> assertThat(pattern.matcher(shorter).find()).isFalse());
      long longMiss =
          WorkCounter.countForTesting(() -> assertThat(pattern.matcher(longer).find()).isFalse());
      assertThat(shortMiss).isPositive();
      assertThat(longMiss).as(filler).isLessThanOrEqualTo(shortMiss * 6);
      assertThat(utf8Work(pattern, longer, false))
          .as(filler)
          .isLessThanOrEqualTo(utf8Work(pattern, shorter, false) * 6);
      for (int offset : new int[] {255, 256, 1_024, 4_096}) {
        String prefix = filler.repeat(offset) + "back";
        assertThat(work(pattern, prefix + filler.repeat(100_000)))
            .as("%s at %s", filler, offset)
            .isLessThanOrEqualTo(work(pattern, prefix + filler.repeat(8_000)) * 2);
        assertThat(utf8Work(pattern, prefix + filler.repeat(100_000), true))
            .as("%s at %s", filler, offset)
            .isLessThanOrEqualTo(utf8Work(pattern, prefix + filler.repeat(8_000), true) * 2);
      }
    }
  }

  @Test
  void denseStringMissesWithFrequentFinalCharactersKeepLinearWork() {
    Pattern pattern = Pattern.compile("north|south|east|west|upper|lower|front|back");
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
    // Every literal's initial and final characters recur close together, with no full matches.
    // The dense search finds each final character near the start of every window and still
    // searches for the full literal.
    String segment = "nh sh et wt ur lr ft bk ";
    String shorter = segment.repeat(2_000);
    String longer = shorter.repeat(4);
    long shortWork =
        WorkCounter.countForTesting(() -> assertThat(pattern.matcher(shorter).find()).isFalse());
    long longWork =
        WorkCounter.countForTesting(() -> assertThat(pattern.matcher(longer).find()).isFalse());
    assertThat(shortWork).isPositive();
    assertThat(longWork).isLessThanOrEqualTo(shortWork * 5);
  }

  @Test
  void anImmediateHitAfterTheFirstWindowDoesNotScanTheShortTail() {
    Pattern pattern = Pattern.compile("red|green|blue|yellow|orange|purple");
    for (String hit : new String[] {"purple", "ppurple", "ppppurple"}) {
      String prefix = "x".repeat(256) + hit;
      long shortWork = work(pattern, prefix + "x".repeat(16));
      assertThat(shortWork).isPositive();
      for (int length : new int[] {256, 512, 1_018, 1_024, 2_048}) {
        assertThat(work(pattern, prefix + "x".repeat(length)))
            .as("%s with tail length %s", hit, length)
            .isLessThanOrEqualTo(shortWork * 2);
      }
    }
  }

  @Test
  void nearbyHitAfterAFalseInitialOnlyScansTheFirstShortTailWindow() {
    Pattern pattern = Pattern.compile("red|green|blue|yellow|orange|purple");
    String prefix = "x".repeat(256) + "p";
    String hit = "purple";
    // Both tails following the false initial cover the first 64-position window and its overlap.
    String shorter = prefix + hit + "x".repeat(96 - hit.length());
    String longer = prefix + hit + "x".repeat(128 - hit.length());
    long shortWork = work(pattern, shorter);
    assertThat(shortWork).isPositive();
    assertThat(work(pattern, longer)).isEqualTo(shortWork);
  }

  @Test
  void regionSearchWorkIsIndependentOfTheBackingStringTail() {
    Pattern pattern = Pattern.compile("north|south|east|west|upper|lower|front|back");
    for (String filler : new String[] {"x", "n"}) {
      String text = "north " + filler.repeat(4_096) + "back";
      int regionEnd = text.length() - 1;
      Matcher small = pattern.matcher(text).region(6, regionEnd);
      Matcher large = pattern.matcher(text + "x".repeat(1_048_576)).region(6, regionEnd);
      long smallWork = WorkCounter.countForTesting(() -> assertThat(small.find()).isFalse());
      long largeWork = WorkCounter.countForTesting(() -> assertThat(large.find()).isFalse());
      assertThat(smallWork).isPositive();
      assertThat(largeWork).as(filler).isEqualTo(smallWork);
    }
  }

  @Test
  void regionSearchAmortizesTheCostOfModeratelySpacedFalseCandidates() {
    Pattern pattern = Pattern.compile("north|south|east|west|upper|lower|front|back");
    String region = "x".repeat(288) + ("b" + "x".repeat(32)).repeat(1_000);
    String text = "north!" + region + "back";
    Matcher matcher = pattern.matcher(text).region(6, 6 + region.length());
    long work = WorkCounter.countForTesting(() -> assertThat(matcher.find()).isFalse());
    // Eight per-literal passes plus window overlap and occasional initial scans fit this budget.
    // Restarting the small-set search and verification at every false start exceeds it.
    assertThat(work).isPositive().isLessThanOrEqualTo(10L * region.length());
  }

  @Test
  void regionSearchKeepsLinearWorkWhenNearbyAndDistantCandidatesAlternate() {
    Pattern pattern = Pattern.compile("north|south|east|west|upper|lower|front|back");
    // The first candidate in each pair is distant. The second is in the next position.
    // This alternates the two skip decisions without triggering fixed-window fallback.
    String segment = "x".repeat(512) + "bb";
    long shorter = regionMissWork(pattern, segment.repeat(100));
    long longer = regionMissWork(pattern, segment.repeat(400));
    assertThat(shorter).isPositive();
    assertThat(longer).isLessThanOrEqualTo(shorter * 5);
  }

  private static long regionMissWork(Pattern pattern, String region) {
    Matcher matcher = pattern.matcher("north!" + region + "back").region(6, 6 + region.length());
    return WorkCounter.countForTesting(() -> assertThat(matcher.find()).isFalse());
  }

  private static long continuationWork(BooleanSupplier find, IntSupplier start, int secondStart) {
    assertThat(find.getAsBoolean()).isTrue();
    return WorkCounter.countWithForwardDfaStepsForTesting(() -> {
      assertThat(find.getAsBoolean()).isTrue();
      assertThat(start.getAsInt()).isEqualTo(secondStart);
    });
  }

  private static long paddedMissDfaSteps(Pattern pattern, String tail, int paddingLength) {
    Matcher matcher = pattern.matcher("x".repeat(paddingLength) + tail);
    return WorkCounter.countForwardDfaStepsForTesting(() -> assertThat(matcher.find()).isFalse());
  }

  private static long work(Pattern pattern, String text) {
    return WorkCounter.countForTesting(() -> assertThat(pattern.matcher(text).find()).isTrue());
  }

  private static long utf8Work(Pattern pattern, String text, boolean expected) {
    Utf8Input input = Utf8Input.validated(text.getBytes(UTF_8));
    return WorkCounter.countForTesting(
        () -> assertThat(pattern.matcher(input).find()).isEqualTo(expected));
  }

  private static long allWork(Pattern pattern, String text) {
    return WorkCounter.countForTesting(() -> {
      Matcher matcher = pattern.matcher(text);
      while (matcher.find()) {
        assertThat(matcher.group()).isEqualTo("cherry");
      }
    });
  }
}

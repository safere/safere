// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("Deterministic work checks SafeRE region search kernels")
@Tag("work-counter")
class StringRegionWorkTest {
  @Test
  void unusedRegionCapturesSkipExtractionWork() {
    for (int size : List.of(256, 4096)) {
      Pattern pattern = Pattern.compile("([a-z]+?)b+");
      String body = "a".repeat(size) + "b";
      Matcher matcher = pattern.matcher("x" + body + "x").region(1, body.length() + 1);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.capturesResolved()).isFalse();
      long boundsWork =
          WorkCounter.countForTesting(() -> {
            assertThat(matcher.start()).isEqualTo(1);
            assertThat(matcher.end()).isEqualTo(body.length() + 1);
          });
      assertThat(boundsWork).isZero();
      long captureWork =
          WorkCounter.countForTesting(() -> assertThat(matcher.group(1)).hasSize(size));
      assertThat(captureWork).isPositive();
      assertThat(WorkCounter.countForTesting(() -> matcher.group(1))).isZero();

      // OnePass-eligible lazy patterns also defer captures until read (OnePass does not emit
      // WorkCounter units, so verify deferral state, zero bounds work, and exact capture result).
      // Disable fixed-offset derivation so this exercises the OnePass path rather than derivation.
      Pattern onePassLazy =
          Pattern.compile(
              "(a+?)b", 0, EnginePathOptions.builder().fixedOffsetCaptures(false).build());
      assertThat(onePassLazy.canOnePassSubmatch()).isTrue();
      Matcher onePassMatcher = onePassLazy.matcher("x" + body + "x").region(1, body.length() + 1);
      assertThat(onePassMatcher.find()).isTrue();
      assertThat(onePassMatcher.capturesResolved()).isFalse();
      long onePassBoundsWork =
          WorkCounter.countForTesting(() -> {
            assertThat(onePassMatcher.start()).isEqualTo(1);
            assertThat(onePassMatcher.end()).isEqualTo(body.length() + 1);
          });
      assertThat(onePassBoundsWork).isZero();
      assertThat(onePassMatcher.group(1)).hasSize(size);
      assertThat(onePassMatcher.capturesResolved()).isTrue();
    }
  }

  @Test
  void derivableRegionCapturesResolveWithZeroWork() {
    for (int size : List.of(256, 4096)) {
      Pattern pattern = Pattern.compile("(a+?)b");
      String body = "a".repeat(size) + "b";
      Matcher matcher = pattern.matcher("x" + body + "x").region(1, body.length() + 1);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.capturesResolved()).isFalse();
      long captureWork =
          WorkCounter.countForTesting(() -> {
            assertThat(matcher.start(1)).isEqualTo(1);
            assertThat(matcher.end(1)).isEqualTo(1 + size);
            assertThat(matcher.group(1)).hasSize(size);
          });
      assertThat(captureWork).isZero();
      assertThat(matcher.capturesResolved()).isTrue();
    }
  }

  @Test
  void regionFindDoesComparableWorkToIndependentText() {
    for (String regex : List.of("q[a-z]+k\\s+b", "[a-z]*q[a-z]+k\\s+b")) {
      Pattern pattern = Pattern.compile(regex);
      for (int size : List.of(256, 4096)) {
        for (boolean matches : List.of(false, true)) {
          String visible = "x ".repeat(size / 2) + (matches ? "qabck b" : "");
          String input = "q!" + visible + "!qabck b";
          pattern.matcher(visible).find();
          pattern.matcher(input).region(2, 2 + visible.length()).find();
          long independent =
              WorkCounter.countWithForwardDfaStepsForTesting(
                  () -> assertThat(pattern.matcher(visible).find()).isEqualTo(matches));
          long region =
              WorkCounter.countWithForwardDfaStepsForTesting(() ->
                  assertThat(pattern.matcher(input).region(2, 2 + visible.length()).find())
                      .isEqualTo(matches));
          assertThat(region)
              .as(
                  "/%s/ size=%s matches=%s against %s independent units",
                  regex, size, matches, independent)
              .isLessThanOrEqualTo(2 * independent + 100);
        }
      }
    }
  }

  @Test
  void terminalMismatchRejectsWithoutScanningTheRegion() {
    String input = "!" + "a".repeat(8192) + "!";
    for (String regex : new String[] {"^a+b$", "^a+[0-9]$"}) {
      Matcher matcher = Pattern.compile(regex).matcher(input).region(1, input.length() - 1);
      long work =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(matcher.matches()).isFalse());
      assertThat(work).as(regex).isLessThan(32);
    }
  }

  @Test
  void foldedNearMissVerificationIsBoundedByRegionSize() {
    String literal = "a".repeat(512) + "b";
    String input = "!" + "a".repeat(8192) + "!";
    Matcher matcher = Pattern.compile("(?i:" + literal + ")").matcher(input);
    matcher.region(1, input.length() - 1);
    long work = WorkCounter.countForTesting(() -> assertThat(matcher.find()).isFalse());
    assertThat(work).isLessThan(10L * (input.length() + literal.length()));
  }

  @Test
  void repeatedCharacterClassRegionsKeepTheirDirectScan() {
    for (String regex : new String[] {"[a-z]+", "[a-z]*"}) {
      String input = "!" + "a".repeat(8192) + "!";
      Matcher matcher = Pattern.compile(regex).matcher(input).region(1, input.length() - 1);
      long steps =
          WorkCounter.countForwardDfaStepsForTesting(() -> assertThat(matcher.matches()).isTrue());
      assertThat(steps).isZero();
    }
  }
}

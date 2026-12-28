// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("SafeRE work-counter scaling checks for multi-literal accelerators")
@Tag("work-counter")
class MultiLiteralAccelerationWorkTest {

  private static final EnginePathOptions ACCELERATOR_ONLY =
      EnginePathOptions.builder().literalFastPaths(false).build();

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

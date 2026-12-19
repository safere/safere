// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.fuzz;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class OracleDefectsTest {
  @Test
  void usePatternCanaryRequiresRemovalWhenJdkIsFixed() {
    var jdk = java.util.regex.Pattern.compile("a").matcher("a");
    assertThat(jdk.find()).isTrue();
    assertThat(OracleDefects.clearedGroupsWithLiveMatch(jdk)).isFalse();
    jdk.usePattern(java.util.regex.Pattern.compile("b"));
    assertThat(OracleDefects.clearedGroupsWithLiveMatch(jdk))
        .as("JDK-8390449 changed: review/remove observed-state exception")
        .isTrue();
  }

  @Test
  void exhaustedFindCanaryRequiresReviewWhenJdkIsFixed() {
    var jdk = java.util.regex.Pattern.compile("a*").matcher("ba");
    jdk.replaceAll("-");
    assertThat(OracleDefects.exhaustedEmptyMatch(jdk))
        .as("SafeRE #931/#933 changed: review exhausted-state exception")
        .isTrue();
    jdk.reset();
    assertThat(OracleDefects.exhaustedEmptyMatch(jdk)).isFalse();
  }

  @Test
  void failedInitialOperationsRemainInTheStrictResetDomain() {
    for (String regex :
        new String[] {
          "a", "(?:)a", "(?:)?a", "x*a", "(?:)*a", "(?:){0,2}a", "(?:(?:){0,2})(?:a)"
        }) {
      assertThat(StrictStateChecks.check(regex, "ab", 1, 2, true, false)).isTrue();
    }
    assertThat(
            StrictStateChecks.check(
                "(?:[a-c]|(?:(?:.)+)(?:(?:b|\\.)))", "\udc00a", 0, 2, true, false))
        .isTrue();
  }

  @Test
  void initialFailureCanaryShowsWhyStrictContinuationResets() {
    var jdk = java.util.regex.Pattern.compile("(?:){0,2}a").matcher("ab");
    assertThat(jdk.find(1)).isFalse();
    assertThat(jdk.find())
        .as("SafeRE #818 changed: review strict reset-domain restriction")
        .isFalse();
    assertThat(jdk.reset().find()).isTrue();
    assertThat(jdk.start()).isZero();
  }

  @Test
  void failedOptionalPrefixCanaryRequiresReviewWhenJdkIsFixed() {
    var jdk = java.util.regex.Pattern.compile("[+-]?[0-9]+").matcher("1+");
    assertThat(jdk.find()).isTrue();
    assertThat(jdk.end()).isEqualTo(1);
    assertThat(jdk.find()).isFalse();
    jdk.usePattern(java.util.regex.Pattern.compile("\\G"));
    assertThat(jdk.find()).isTrue();
    assertThat(jdk.start())
        .as("SafeRE #1164 changed: review the failed-search oracle-domain restriction")
        .isEqualTo(2);
  }

  @Test
  void failedMatchesContinuationCanaryRequiresReviewWhenJdkIsFixed() {
    // SafeRE #1165: failed matches() after a successful find() can overwrite the JDK's saved
    // continuation position, causing an overlapping match or rediscovery after exhaustion.
    var overlap = java.util.regex.Pattern.compile("a?a").matcher("aaa!");
    assertThat(overlap.find()).isTrue();
    assertThat(overlap.start()).isZero();
    assertThat(overlap.end()).isEqualTo(2);
    assertThat(overlap.matches()).isFalse();
    assertThat(overlap.find()).isTrue();
    assertThat(overlap.start())
        .as("SafeRE #1165 overlap case changed: review failed-matches continuation divergence")
        .isEqualTo(1);
    assertThat(overlap.end()).isEqualTo(3);

    var exhausted = java.util.regex.Pattern.compile("S(a?)*E").matcher("SaExSaE");
    assertThat(exhausted.find()).isTrue();
    assertThat(exhausted.find()).isTrue();
    assertThat(exhausted.find()).isFalse();
    assertThat(exhausted.matches()).isFalse();
    assertThat(exhausted.find())
        .as("SafeRE #1165 exhaustion case changed: review failed-matches continuation divergence")
        .isTrue();
    assertThat(exhausted.start()).isEqualTo(4);
    assertThat(exhausted.end()).isEqualTo(7);
  }

  @Test
  void countedGraphemeBoundaryCanaryRequiresReviewWhenJdkIsFixed() {
    // OpenJDK fails to match a grapheme boundary immediately after a counted literal repetition
    // (i{2}\b{g} on "ii_"), even though there is a grapheme cluster boundary between 'i' and '_'.
    var jdk = java.util.regex.Pattern.compile("i{2}\\b{g}").matcher("ii_");
    assertThat(jdk.find())
        .as("OpenJDK counted-repetition \\b{g} defect changed: review grapheme oracle expectations")
        .isFalse();
    var safe = org.safere.Pattern.compile("i{2}\\b{g}").matcher("ii_");
    assertThat(safe.find()).isTrue();
    assertThat(safe.start()).isZero();
    assertThat(safe.end()).isEqualTo(2);
  }

  @Test
  void stateSequencesCoverSurrogatesRegionsAndReplacement() {
    for (String regex : new String[] {".|", "a*", "(?:a|b)+", ".", "[^a]"}) {
      for (String input : new String[] {"", "a", "é中", "\udb7d\udf02A", "\ud800x\udc00"}) {
        for (int start = 0; start <= input.length(); start++) {
          assertThat(StrictStateChecks.check(regex, input, start, input.length(), true, false))
              .isTrue();
        }
      }
    }
  }
}

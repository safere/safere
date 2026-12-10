// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Guards that warmed steady-state searches over large shared-prefix case-insensitive keyword
 * alternations run on the general DFA or character-class rejection engines (rather than a dedicated
 * keyword engine or NFA/BitState fallback) and keep search work linear in the input across the
 * tested keyword counts ({@code K = 2} vs {@code K = 1000}). Cold DFA state construction and
 * budget-exceeded fallback can still depend on pattern size.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("WorkCounter and match diagnostics are SafeRE-specific APIs")
@Tag("work-counter")
class LargeKeywordAlternationWorkTest {

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  private static String suffix(int index) {
    return ""
        + (char) ('a' + (index / 676) % 26)
        + (char) ('a' + (index / 26) % 26)
        + (char) ('a' + index % 26);
  }

  private static Pattern keywords(int count) {
    String alternatives =
        IntStream.range(0, count)
            .mapToObj(i -> "a".repeat(32) + suffix(i))
            .collect(Collectors.joining("|"));
    return Pattern.compile("(?i)\\b(?:" + alternatives + ")\\b");
  }

  private static long missWork(Pattern pattern, String input, boolean utf8) {
    return WorkCounter.countWithForwardDfaStepsForTesting(() -> {
      if (utf8) {
        assertThat(pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8))).find()).isFalse();
      } else {
        assertThat(pattern.matcher(input).find()).isFalse();
      }
    });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void sharedPrefixKeywordMissesStayLinearInTheInput(boolean utf8) {
    // Every word passes the boundary and first-character checks and shares a 32-character prefix
    // (and length) with all keywords, verifying that the warmed search stays linear in the input
    // without scaling with the keyword count for K = 2 vs K = 1000.
    String small = ("a".repeat(32) + "zzz ").repeat(256);
    String large = ("a".repeat(32) + "zzz ").repeat(1_024);
    Pattern few = keywords(2);
    Pattern many = keywords(1_000);
    // Warm the DFA caches so the counts compare steady-state searches.
    missWork(many, small, utf8);
    missWork(few, small, utf8);
    long fewWork = missWork(few, large, utf8);
    long manyWork = missWork(many, large, utf8);
    long manySmall = missWork(many, small, utf8);
    assertThat(manyWork)
        .as("warmed steady-state work must not scale with the tested keyword counts")
        .isLessThan(3 * fewWork + 4_096);
    assertThat(manyWork)
        .as("work must not grow faster than the input")
        .isLessThan(5 * manySmall + 4_096);
    assertThat(manyWork).isLessThan(4L * large.length() + 4_096);

    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    try {
      if (utf8) {
        assertThat(many.matcher(Utf8Input.validated(large.getBytes(UTF_8))).find()).isFalse();
      } else {
        assertThat(many.matcher(large).find()).isFalse();
      }
    } finally {
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }
    assertThat(events)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
          assertThat(event.boundaryStrategy())
              .isIn(MatchStrategy.DFA, MatchStrategy.CHARACTER_CLASS);
          if (event.boundaryStrategy() == MatchStrategy.DFA) {
            assertThat(event.forwardDfaSearchCount()).isPositive();
          }
        });
  }
}

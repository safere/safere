// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Diagnostics tests verifying {@link StartRegisterSearch} adaptive backoff behavior. */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("tests SafeRE match diagnostics and start-register backoff internals")
class StartRegisterBackoffDiagnosticsTest {

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void repeatedHandoffsBackOffToSingleForwardDfaSearch(boolean utf8) {
    String input = ("bxyz cdef gijk ".repeat(100) + "Bravo ").repeat(20);
    // Not a literal alternation: a vector literal-set scan would find each match without a handoff.
    Pattern pattern = Pattern.compile("(?i)[a-e][a-z]{4}");
    List<OperationDiagnostics> events = recordDiagnostics();

    assertThat(countFinds(pattern, input, utf8)).isEqualTo(20);
    int initialHandoffs = StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.HANDOFF_COST;
    assertThat(events).hasSize(21);
    assertThat(events.subList(0, initialHandoffs))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(2);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
    assertThat(events.subList(initialHandoffs, 20))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void eventHeavyBoundedRepeatBacksOffToReverseDfa(boolean utf8) {
    String input = ("ab cd ef gh ij kl ".repeat(4) + "abcdefghijkl ").repeat(20);
    Pattern pattern = Pattern.compile("\\b[A-Za-z]{12,}\\b");
    List<OperationDiagnostics> events = recordDiagnostics();

    assertThat(countFinds(pattern, input, utf8)).isEqualTo(20);
    assertThat(events).hasSize(21);
    // Initial matches resolve directly without a reverse pass before backoff pauses the search.
    assertThat(events.getFirst().reverseDfaSearchCount()).isZero();
    assertThat(events.subList(10, 20))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void longMatchesStillSaveTheReverseScanAfterSeveralFailedStarts(boolean utf8) {
    String regex = "\\b[A-Za-z]{12,}\\b";
    String misses = "ab ".repeat(7);
    for (int length : new int[] {256, 512}) {
      assertNoReversePass(regex, (misses + "a".repeat(length) + " ").repeat(24), utf8, 24);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void eventHeavyUnicodeCyrillicWordRepeatBacksOffToReverseDfa(boolean utf8) {
    String input = ("аб вг де жз ий кл ".repeat(4) + "абвгдежзийкл ").repeat(20);
    Pattern pattern = Pattern.compile("(?U)\\b\\w{12,}\\b");
    List<OperationDiagnostics> events = recordDiagnostics();

    assertThat(countFinds(pattern, input, utf8)).isEqualTo(20);
    assertThat(events).hasSize(21);
    assertThat(events.getFirst().reverseDfaSearchCount()).isZero();
    assertThat(events.subList(10, 20))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void uninterruptedAsciiRangeStartsBackOffToReverseDfa(boolean utf8) {
    String input = ("A".repeat(256) + "aaaa ").repeat(20);
    Pattern pattern = Pattern.compile("[A-Z][a-z]{4,}");
    List<OperationDiagnostics> events = recordDiagnostics();

    assertThat(countFinds(pattern, input, utf8)).isEqualTo(20);
    assertThat(events).hasSize(21);
    assertThat(events.getFirst().reverseDfaSearchCount()).isZero();
    assertThat(events.subList(10, 20))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @Test
  void denseWordSearchesStayOnStartRegister() {
    String ascii = "The quick brown fox jumps over the lazy dog ".repeat(10);
    String cyrillic = "Утром шёл дождь и улицы были пустыми и тихими ".repeat(10);
    for (boolean utf8 : new boolean[] {false, true}) {
      assertNoReversePass("\\b\\w+\\b", ascii, utf8, 90);
      assertNoReversePass("(?U)\\b\\w+\\b", cyrillic, utf8, 90);
    }
  }

  private static void assertNoReversePass(
      String regex, String input, boolean utf8, int expectedMatches) {
    Pattern pattern = Pattern.compile(regex);
    List<OperationDiagnostics> events = recordDiagnostics();
    assertThat(countFinds(pattern, input, utf8)).isEqualTo(expectedMatches);
    assertThat(events).hasSize(expectedMatches + 1);
    assertThat(events.subList(0, expectedMatches))
        .allSatisfy(event -> {
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isZero();
        });
  }

  private static int countFinds(Pattern pattern, String input, boolean utf8) {
    int count = 0;
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      while (matcher.find()) {
        count++;
      }
    } else {
      Matcher matcher = pattern.matcher(input);
      while (matcher.find()) {
        count++;
      }
    }
    return count;
  }

  private static List<OperationDiagnostics> recordDiagnostics() {
    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    return events;
  }
}

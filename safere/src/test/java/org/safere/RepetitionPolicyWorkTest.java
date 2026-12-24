// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Progress checks must not turn bounded-repeat fallback into input partition enumeration. */
@DisabledForCrosscheck("deterministic work accounting and package-private engine controls")
@Tag("work-counter")
class RepetitionPolicyWorkTest {
  private static final EnginePathOptions DIRECT =
      EnginePathOptions.builder()
          .onePass(false)
          .bitState(false)
          .dfa(false)
          .startAcceleration(false)
          .literalFastPaths(false)
          .shiftDfa(false)
          .startRegister(false)
          .reverseDfa(false)
          .lazyCaptureExtraction(false)
          .build();

  @ParameterizedTest
  @ValueSource(strings = {"(", "((?:^|)"})
  void nestedNullableLoopsBoundLiveNfaFramesDuringSearchAndCaptureExtraction(String prefix) {
    String input = "a" + "z".repeat(30_000);
    for (int depth : List.of(250, 300, 400)) {
      String regex = prefix.repeat(depth) + "a?" + ")*".repeat(depth);
      for (boolean deferred : List.of(false, true)) {
        Pattern pattern = deferred ? Pattern.compile(regex) : Pattern.compile(regex, 0, DIRECT);
        Matcher matcher = pattern.matcher(input);
        int search = WorkCounter.peakNfaFramesForTesting(() -> assertThat(matcher.find()).isTrue());
        int extraction =
            WorkCounter.peakNfaFramesForTesting(() -> assertThat(matcher.group(1)).isEmpty());
        assertThat(deferred ? search : extraction).isZero();
        assertThat(deferred ? extraction : search)
            .as("depth=%s deferred=%s", depth, deferred)
            .isBetween(1, 4 * pattern.prog().size() + 1);
        assertThat(matcher.group()).isEqualTo("a");
        for (int group = 1; group <= depth; group++) {
          assertThat(matcher.start(group)).isEqualTo(1);
          assertThat(matcher.end(group)).isEqualTo(1);
        }
      }
    }
  }

  @Test
  void reenteringLiveEmptyPathsAvoidsReplayingEveryNestedBody() {
    long previous = 0;
    for (int depth : List.of(64, 128, 256)) {
      String regex = "(".repeat(depth) + "a?" + ")*".repeat(depth);
      Matcher matcher = Pattern.compile(regex, 0, DIRECT).matcher("a");
      long work = WorkCounter.countForTesting(() -> assertThat(matcher.matches()).isTrue());
      assertThat(work).isPositive();
      if (previous > 0) {
        assertThat(work).as("depth=%s", depth).isLessThan(previous * 3);
      }
      previous = work;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"aa", "ax"})
  void compactionSharesOverlappingForcedExits(String input) {
    long previous = 0;
    for (int depth : List.of(64, 128, 256)) {
      // Capture before the nested loop to prevent simplification without breaking the
      // adjacent progress checks on exit. At offset one the assertion fails.
      String regex = "(?:(?:^|)()".repeat(depth) + "a?" + ")*".repeat(depth);
      Pattern pattern = Pattern.compile(regex, 0, DIRECT);
      Matcher matcher = pattern.matcher(input);
      long steps =
          WorkCounter.nfaCompactionStepsForTesting(
              () -> assertThat(matcher.matches()).isEqualTo(input.equals("aa")));
      assertThat(steps).isPositive();
      if (previous > 0) {
        // Doubling depth roughly quadruples total frames scanned. Walking every exit
        // chain independently would add another factor of two.
        assertThat(steps).as("depth=%s", depth).isLessThan(previous * 6);
      }
      previous = steps;
    }
  }

  @Test
  void nestedFiniteInvocationsKeepLinearWorkAcrossInputLengths() {
    for (boolean bitState : List.of(false, true)) {
      EnginePathOptions options =
          EnginePathOptions.builder()
              .literalFastPaths(false)
              .charClassMatchFastPaths(false)
              .startAcceleration(false)
              .shiftDfa(false)
              .onePass(false)
              .dfa(false)
              .reverseDfa(false)
              .bitState(bitState)
              .lazyCaptureExtraction(false)
              .build();
      for (String regex : List.of("^(?:(?:()|a){0,3})*b$", "^(?:(a?){1,3})+b$")) {
        Pattern pattern = Pattern.compile(regex, 0, options);
        for (boolean rejects : List.of(false, true)) {
          for (boolean utf8 : List.of(false, true)) {
            long previous = 0;
            for (int length : List.of(32, 256, 2048)) {
              String input = "a".repeat(length) + (rejects ? "!b" : "b");
              Utf8Input bytes = Utf8Input.trusted(input.getBytes(UTF_8));
              long work =
                  WorkCounter.countForTesting(() -> {
                    if (utf8) {
                      assertThat(pattern.matcher(bytes).matches()).isEqualTo(!rejects);
                    } else {
                      assertThat(pattern.matcher(input).matches()).isEqualTo(!rejects);
                    }
                  });
              assertThat(work).isPositive();
              if (previous > 0) {
                assertThat(work)
                    .as("/%s/ bitState=%s utf8=%s rejects=%s", regex, bitState, utf8, rejects)
                    .isLessThanOrEqualTo(previous * 8 * 3);
              }
              previous = work;
            }
          }
        }
      }
    }
  }
}

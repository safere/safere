// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Multi-literal searches whose positions come close to {@link Integer#MAX_VALUE}, where adding a
 * shift or a literal length to a position overflows.
 *
 * <p>Each nested class holds one input of about 2 GiB and releases it before the next one runs.
 */
@DisabledForCrosscheck("allocates inputs of about 2 GiB and calls SafeRE's internal scanners")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class LargeInputMultiLiteralTest {
  /** The longest array that HotSpot allocates. */
  private static final int LENGTH = Integer.MAX_VALUE - 2;

  /** Longer than every Vector admission threshold, so that a Vector provider scans the tail. */
  private static final int TAIL = 4096;

  /** Shorter than every Vector admission threshold, so that scalar code scans the tail. */
  private static final int SHORT_TAIL = 40;

  private static void assumeLargeHeap() {
    assumeTrue(Runtime.getRuntime().maxMemory() >= 3L << 30, "needs a heap of at least 3 GiB");
  }

  @Nested
  class Utf8 {
    private static byte[] bytes;

    @BeforeAll
    static void allocateInput() {
      assumeLargeHeap();
      bytes = new byte[LENGTH];
    }

    @AfterAll
    static void releaseInput() {
      bytes = null;
    }

    @ParameterizedTest
    @CsvSource({
      // A shift of up to 27 from the last probed position passes the end of the input.
      "(?i), 28, 28, x, 0",
      "'',   28, 28, x, 0",
      // The short alternative fits at the candidate and the long one does not.
      "(?i), 100, 5, a, 10",
      "'',   100, 5, a, 10",
      "(?i), 100, 5, a, 40",
      "'',   100, 5, a, 40",
    })
    void missNearMaximumLengthHasNoCandidate(
        String flags, int firstLength, int secondLength, String tail, int tailLength) {
      Pattern pattern =
          Pattern.compile(flags + "a".repeat(firstLength) + "|" + "b".repeat(secondLength));
      withTail(
          tail.repeat(tailLength),
          () -> {
            // A scanner may hand a position back to the caller instead of finishing the scan.
            assertThat(nextCandidate(pattern, LENGTH - TAIL))
                .satisfiesAnyOf(
                    candidate -> assertThat(candidate).isEqualTo(-1),
                    candidate -> assertThat(candidate).isBetween(LENGTH - TAIL, LENGTH));
            assertThat(nextCandidate(pattern, LENGTH - SHORT_TAIL))
                .satisfiesAnyOf(
                    candidate -> assertThat(candidate).isEqualTo(-1),
                    candidate -> assertThat(candidate).isBetween(LENGTH - SHORT_TAIL, LENGTH));
          });
    }

    @ParameterizedTest
    @CsvSource({"(?i), BBBBB", "'', bbbbb"})
    void matchAtMaximumLengthIsFound(String flags, String tail) {
      Pattern pattern = Pattern.compile(flags + "a".repeat(100) + "|" + "b".repeat(5));
      withTail(
          tail,
          () -> {
            // A scanner that declines hands back the position it was given.
            assertThat(nextCandidate(pattern, LENGTH - TAIL)).isIn(LENGTH - TAIL, LENGTH - 5);
            assertThat(nextCandidate(pattern, LENGTH - SHORT_TAIL))
                .isIn(LENGTH - SHORT_TAIL, LENGTH - 5);
          });
    }

    @Test
    void wholeInputSearchReturnsFalse() {
      Pattern longShifts = Pattern.compile("(?i)" + "a".repeat(28) + "|" + "b".repeat(28));
      assertThat(longShifts.matcher(Utf8Input.trusted(bytes)).find()).isFalse();
      assertThat(longShifts.find(Utf8Input.trusted(bytes))).isFalse();

      Pattern mixedLengths = Pattern.compile("(?i)" + "a".repeat(100) + "|" + "b".repeat(5));
      withTail(
          "a".repeat(10),
          () -> assertThat(mixedLengths.matcher(Utf8Input.trusted(bytes)).find()).isFalse());
    }

    @Test
    void leadingExpansionFindsLastAlternativeAtMaximumLength() {
      Pattern pattern = Pattern.compile("(?i)[0-9]+(?:aaaaaaaaab|cccccccccc)");
      // The dense prefix makes the Vector scan decline to its exact case-insensitive search.
      Arrays.fill(bytes, 0, 100, (byte) 'a');
      try {
        withTail(
            "1" + "c".repeat(10),
            () -> {
              Utf8Matcher matcher = pattern.matcher(Utf8Input.trusted(bytes));
              assertThat(matcher.find()).isTrue();
              assertThat(matcher.start()).isEqualTo(LENGTH - 11);
              assertThat(matcher.end()).isEqualTo(LENGTH);
            });
      } finally {
        Arrays.fill(bytes, 0, 100, (byte) 0);
      }
    }

    private static int nextCandidate(Pattern pattern, int from) {
      return Utf8StartAccelerator.findNextCandidate(
          pattern.utf8StartAccelerator(), new Utf8InputScanner(bytes), from);
    }

    /** Runs {@code assertion} while the input ends in {@code tail} and is zero elsewhere. */
    private static void withTail(String tail, Runnable assertion) {
      byte[] suffix = tail.getBytes(US_ASCII);
      System.arraycopy(suffix, 0, bytes, LENGTH - suffix.length, suffix.length);
      try {
        assertion.run();
      } finally {
        Arrays.fill(bytes, LENGTH - suffix.length, LENGTH, (byte) 0);
      }
    }
  }

  @Nested
  class Utf16 {
    private static String text;

    @BeforeAll
    static void allocateInput() {
      assumeLargeHeap();
      text = "a".repeat(LENGTH);
    }

    @AfterAll
    static void releaseInput() {
      text = null;
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          // A shift of up to 27 from the last probed position passes the end of the input.
          "(?i)b{28}|c{28}",
          // The short alternative fits at the candidate and the long one does not.
          "(?i)a{99}b|c{5}",
          "a{99}b|c{5}",
          "a{99}b|c{5}|d{5}|e{5}|f{5}|g{5}|h{5}|i{5}|j{5}",
          "(?iu)a{4}д|a{5}y{27}",
        })
    void missNearMaximumLengthReturnsFalse(String regex) {
      Matcher matcher = Pattern.compile(expandRepeats(regex)).matcher(text);

      assertThat(matcher.find(LENGTH - TAIL)).isFalse();
      assertThat(matcher.find(LENGTH - SHORT_TAIL)).isFalse();
      assertThat(matcher.find(LENGTH - 5)).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"(?i)b{100}|a{5}, 5", "b{100}|a{5}, 5", "b{100}|a{2}, 2"})
    void matchAtMaximumLengthIsFound(String regex, int matchLength) {
      Matcher matcher = Pattern.compile(expandRepeats(regex)).matcher(text);

      assertThat(matcher.find(LENGTH - matchLength)).isTrue();
      assertThat(matcher.start()).isEqualTo(LENGTH - matchLength);
      assertThat(matcher.end()).isEqualTo(LENGTH);
    }

    /** Writes each {@code x{n}} out as a literal, which the literal-alternation plans need. */
    private static String expandRepeats(String regex) {
      return java.util.regex.Pattern.compile("(\\w)\\{(\\d+)\\}")
          .matcher(regex)
          .replaceAll(repeat -> repeat.group(1).repeat(Integer.parseInt(repeat.group(2))));
    }
  }
}

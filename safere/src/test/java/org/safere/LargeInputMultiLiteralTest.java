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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Multi-literal searches whose positions come close to {@link Integer#MAX_VALUE}, where adding the
 * length of a literal to a position overflows. Only the Vector scanners search for the literals;
 * without them the same inputs are searched for the first characters.
 */
@DisabledForCrosscheck("allocates an input of about 2 GiB")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class LargeInputMultiLiteralTest {
  /** The longest array that HotSpot allocates. */
  private static final int LENGTH = Integer.MAX_VALUE - 2;

  private static final String ANCHOR_SCAN_LITERALS = "bravo|alphabetical";

  /** Two literals with the same first character make the set ineligible for the anchor scan. */
  private static final String TEDDY_LITERALS = "bravo|alphabetical|alpine";

  private static byte[] bytes;

  @BeforeAll
  static void allocateInput() {
    assumeTrue(Runtime.getRuntime().maxMemory() >= 3L << 30, "needs a heap of at least 3 GiB");
    bytes = new byte[LENGTH];
  }

  @AfterAll
  static void releaseInput() {
    bytes = null;
  }

  /**
   * The input ends in the first characters of the longer literal. The distances from the end are a
   * multiple of every vector length, one that leaves the end to the scalar loop after the vectors,
   * and one too short for the anchor scan to use vectors.
   */
  @ParameterizedTest
  @CsvSource({
    ANCHOR_SCAN_LITERALS + ", 4096",
    ANCHOR_SCAN_LITERALS + ", 4116",
    ANCHOR_SCAN_LITERALS + ", 40",
    TEDDY_LITERALS + ", 4096",
    TEDDY_LITERALS + ", 4116",
  })
  void truncatedLiteralAtMaximumLengthDoesNotFail(String regex, int distance) {
    writeEnd("alphabet");

    assertSearchStopsBy(LENGTH, regex, LENGTH - distance);
  }

  /** As above, but after a false candidate, which makes Teddy switch to its second loop. */
  @Test
  void truncatedLiteralAfterFalseCandidateDoesNotFail() {
    writeEnd("alphabet");
    System.arraycopy("alpx".getBytes(US_ASCII), 0, bytes, LENGTH - 3096, 4);

    assertSearchStopsBy(LENGTH, TEDDY_LITERALS, LENGTH - 4096);
  }

  @ParameterizedTest
  @CsvSource({
    ANCHOR_SCAN_LITERALS + ", 4096",
    ANCHOR_SCAN_LITERALS + ", 4116",
    ANCHOR_SCAN_LITERALS + ", 40",
    TEDDY_LITERALS + ", 4096",
    TEDDY_LITERALS + ", 4116",
  })
  void literalAtMaximumLengthIsNotPassedOver(String regex, int distance) {
    writeEnd("bravo");

    assertSearchStopsBy(LENGTH - 5, regex, LENGTH - distance);
  }

  @Test
  void findReportsNoMatchForTruncatedLiteralAtMaximumLength() {
    writeEnd("alphabet");

    assertThat(Pattern.compile(ANCHOR_SCAN_LITERALS).matcher(Utf8Input.trusted(bytes)).find())
        .isFalse();
  }

  /**
   * Checks that a search from {@code from} neither fails nor passes over {@code match}, which is
   * the end of the input if there is none. A scanner that does not verify literals, or that
   * declines the input, returns an earlier position, and the DFA goes on from there.
   */
  private static void assertSearchStopsBy(int match, String regex, int from) {
    Utf8StartAccelerator accelerator = Pattern.compile(regex).utf8StartAccelerator();
    assertThat(accelerator).as("start accelerator of %s", regex).isNotNull();

    int candidate =
        Utf8StartAccelerator.findNextCandidate(accelerator, new Utf8InputScanner(bytes), from);

    if (match < LENGTH || candidate != -1) {
      assertThat(candidate).as("candidate for %s from %s", regex, from).isBetween(from, match);
    }
  }

  /** Makes the input, which is zero elsewhere, end in {@code tail}. */
  private static void writeEnd(String tail) {
    Arrays.fill(bytes, LENGTH - 4200, LENGTH, (byte) 0);
    byte[] suffix = tail.getBytes(US_ASCII);
    System.arraycopy(suffix, 0, bytes, LENGTH - suffix.length, suffix.length);
  }
}

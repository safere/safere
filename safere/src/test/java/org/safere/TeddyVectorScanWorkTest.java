// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("SafeRE work counters and experimental vector Teddy fallback")
@Tag("work-counter")
class TeddyVectorScanWorkTest {

  @Test
  void hostileNearMissScalesLinearlyInInputAndLiteralLength() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern nearMiss65 = Pattern.compile("a".repeat(64) + "z|banana|cherry|durian|elderberry|fig");
    Pattern nearMiss512 =
        Pattern.compile("a".repeat(511) + "z|banana|cherry|durian|elderberry|fig");

    Utf8Input small = Utf8Input.validated("a".repeat(4_096).getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated("a".repeat(16_384).getBytes(US_ASCII));

    long small65 = utf8FindWork(nearMiss65, small, false);
    long large65 = utf8FindWork(nearMiss65, large, false);
    assertThat(small65).isPositive();
    assertThat(large65).isLessThanOrEqualTo(small65 * 5);
    assertThat(large65).isLessThanOrEqualTo(large.length() * 2L);

    long small512 = utf8FindWork(nearMiss512, small, false);
    long large512 = utf8FindWork(nearMiss512, large, false);
    assertThat(small512).isPositive();
    // Strike budget caps false-positive verification to a constant number of checks before DFA
    // fallback, keeping total work O(N + M) rather than O(N * M).
    assertThat(large512).isLessThanOrEqualTo(small512 * 5);
    assertThat(large512).isLessThanOrEqualTo(large.length() * 2L);
  }

  @Test
  void interleavedNearMissRunsQuarantineAndStayLinear() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern = Pattern.compile("a".repeat(64) + "z|banana|cherry|durian|elderberry|fig");
    Utf8Input small = Utf8Input.validated(("aaa" + "x").repeat(1_024).getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("aaa" + "x").repeat(4_096).getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, false);
    long largeWork = utf8FindWork(pattern, large, false);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    // Without strike-budget fallback and AdaptiveBackoff quarantine, 65-byte verification on
    // every 'aaa' run would exceed 16x input length.
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 4L);
  }

  @Test
  void lateNearMissAfterCleanPrefixDoesNotRescanPrefix() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern = Pattern.compile("a".repeat(64) + "z|banana|cherry|durian|elderberry|fig");
    Utf8Input small = Utf8Input.validated(("x".repeat(8_192) + "a".repeat(64)).getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("x".repeat(32_768) + "a".repeat(64)).getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, false);
    long largeWork = utf8FindWork(pattern, large, false);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 2L);
  }

  @Test
  void multiLiteralHandoffToTeddyNearMissStaysLinear() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern = Pattern.compile("banana|" + "a".repeat(64) + "z|cherry");
    Utf8Input small = Utf8Input.validated(("a".repeat(4_096) + "banana").getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("a".repeat(16_384) + "banana").getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, true);
    long largeWork = utf8FindWork(pattern, large, true);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 2L);
  }

  private static long utf8FindWork(Pattern pattern, Utf8Input input, boolean expected) {
    return WorkCounter.countForTesting(() -> assertThat(pattern.find(input)).isEqualTo(expected));
  }
}

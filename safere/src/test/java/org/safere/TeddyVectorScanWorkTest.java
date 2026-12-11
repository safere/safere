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
  // Keep the work counters on the Teddy and MultiLiteral accelerator paths.
  private static final EnginePathOptions TEDDY_SEARCH_OPTIONS =
      EnginePathOptions.builder().literalFastPaths(false).build();

  @Test
  void hostileNearMissScalesLinearlyInInputAndLiteralLength() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern nearMiss65 =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig", 0, TEDDY_SEARCH_OPTIONS);
    Pattern nearMiss512 =
        Pattern.compile(
            "a".repeat(511) + "z|banana|cherry|durian|elderberry|fig", 0, TEDDY_SEARCH_OPTIONS);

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
    if (TeddyVectorScan.isSupported()) {
      long large512Verify = utf8VerifyWork(nearMiss512, large, false);
      assertThat(large512Verify).isGreaterThanOrEqualTo(512L * 4).isLessThanOrEqualTo(512L * 8);
    }
  }

  @Test
  void interleavedNearMissRunsQuarantineAndStayLinear() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig", 0, TEDDY_SEARCH_OPTIONS);
    // Two 'x' bytes let the DFA self-loop on its start state and re-invoke Teddy until
    // AdaptiveBackoff quarantines it.
    Utf8Input small = Utf8Input.validated(("aaa" + "xx").repeat(1_024).getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("aaa" + "xx").repeat(4_096).getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, false);
    long largeWork = utf8FindWork(pattern, large, false);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    // Without strike-budget fallback and AdaptiveBackoff quarantine, 65-byte verification on
    // every 'aaa' run would exceed 16x input length.
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 4L);

    WorkCounter.StartAccelerationWork acceleration =
        WorkCounter.countStartAccelerationForTesting(
            () -> assertThat(pattern.find(large)).isFalse());
    assertThat(acceleration.quarantines()).isPositive();
  }

  @Test
  void lateNearMissAfterCleanPrefixDoesNotRescanPrefix() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig", 0, TEDDY_SEARCH_OPTIONS);
    // Trailing near-miss exceeds both the 65-byte literal length and the 64-byte maximum vector
    // width plus strike budget, so every supported SIMD width (128/256/512-bit) verifies five
    // candidates and falls back at prefixLen + 5 without rescanning the clean prefix.
    Utf8Input small = Utf8Input.validated(("x".repeat(8_192) + "a".repeat(256)).getBytes(US_ASCII));
    Utf8Input large =
        Utf8Input.validated(("x".repeat(32_768) + "a".repeat(256)).getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, false);
    long largeWork = utf8FindWork(pattern, large, false);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 2L);
    if (TeddyVectorScan.isSupported()) {
      long smallVerify = utf8VerifyWork(pattern, small, false);
      long largeDfaSteps =
          WorkCounter.countForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(large)).isFalse());
      assertThat(smallVerify).isGreaterThanOrEqualTo(65L * 5);
      assertThat(largeDfaSteps).isPositive().isLessThanOrEqualTo(512L);
      assertThat(largeWork).isLessThanOrEqualTo(smallWork * 2);
    }
  }

  @Test
  void subLiteralLengthTrailingNearMissDoesNotRescanPrefix() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig", 0, TEDDY_SEARCH_OPTIONS);
    // Only 64 trailing 'a' bytes follow the clean prefix, so the 65-byte literal never fits.
    // On 512-bit vectors (64-byte lanes), the scalar tail proves absence directly with 0 DFA
    // steps; on 128/256-bit vectors, backoff hands only the ~59-byte tail to the DFA.
    Utf8Input small = Utf8Input.validated(("x".repeat(8_192) + "a".repeat(64)).getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("x".repeat(32_768) + "a".repeat(64)).getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, false);
    long largeWork = utf8FindWork(pattern, large, false);
    assertThat(smallWork).isNotNegative();
    assertThat(largeWork).isNotNegative().isLessThanOrEqualTo(large.length() * 2L);
    if (TeddyVectorScan.isSupported()) {
      long largeDfaSteps =
          WorkCounter.countForwardDfaStepsForTesting(
              () -> assertThat(pattern.find(large)).isFalse());
      assertThat(largeDfaSteps).isLessThanOrEqualTo(64L);
      assertThat(largeWork).isLessThanOrEqualTo(128L);
    }
  }

  @Test
  void multiLiteralHandoffToTeddyNearMissStaysLinear() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern =
        Pattern.compile("banana|" + "a".repeat(64) + "z|cherry", 0, TEDDY_SEARCH_OPTIONS);
    Utf8Input small = Utf8Input.validated(("a".repeat(4_096) + "banana").getBytes(US_ASCII));
    Utf8Input large = Utf8Input.validated(("a".repeat(16_384) + "banana").getBytes(US_ASCII));

    long smallWork = utf8FindWork(pattern, small, true);
    long largeWork = utf8FindWork(pattern, large, true);
    assertThat(smallWork).isPositive();
    assertThat(largeWork).isLessThanOrEqualTo(smallWork * 5);
    // On 64-bit vectors Teddy is unsupported, so MultiLiteral enforces WorkLimit (2*N + M) before
    // falling back to the DFA (~N steps), staying well within 4*N.
    assertThat(largeWork).isLessThanOrEqualTo(large.length() * 4L);
    if (TeddyVectorScan.isSupported()) {
      long largeVerify = utf8VerifyWork(pattern, large, true);
      assertThat(largeVerify).isPositive().isLessThanOrEqualTo(65L * 8);
      assertThat(largeWork).isLessThanOrEqualTo(large.length() * 2L);
    }
  }

  @Test
  void longOverlappingLiteralNearMissKeepsWorkBounded() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");
    String longLiteral = "a".repeat(4_096) + "z";
    String[] alternations = {
      longLiteral + "|banana|cherry|durian|elderberry|fig", longLiteral + "|banana|cherry"
    };
    String nearMisses = "a".repeat(32_768);
    Utf8Input miss = Utf8Input.validated(nearMisses.getBytes(US_ASCII));
    Utf8Input lateHit = Utf8Input.validated((nearMisses + "banana").getBytes(US_ASCII));
    for (String alternation : alternations) {
      Pattern pattern = Pattern.compile(alternation, 0, TEDDY_SEARCH_OPTIONS);
      assertThat(utf8FindWork(pattern, miss, false)).isLessThanOrEqualTo(miss.length() * 8L);
      assertThat(utf8FindWork(pattern, lateHit, true)).isLessThanOrEqualTo(lateHit.length() * 8L);
      Utf8Matcher matcher = pattern.matcher(lateHit);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.start()).isEqualTo(nearMisses.length());
      assertThat(matcher.end()).isEqualTo(lateHit.length());
    }
  }

  private static long utf8FindWork(Pattern pattern, Utf8Input input, boolean expected) {
    return WorkCounter.countWithForwardDfaStepsForTesting(
        () -> assertThat(pattern.find(input)).isEqualTo(expected));
  }

  private static long utf8VerifyWork(Pattern pattern, Utf8Input input, boolean expected) {
    return WorkCounter.countForTesting(() -> assertThat(pattern.find(input)).isEqualTo(expected));
  }
}

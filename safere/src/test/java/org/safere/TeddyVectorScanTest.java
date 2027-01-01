// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisabledForCrosscheck("implementation test invokes the experimental Teddy vector kernel directly")
class TeddyVectorScanTest {
  private static final String[][] LITERALS = {
    {"a", "pqr"},
    {"ab", "pqr"},
    {"abc", "pqr"},
    {"cherry", "delta"}
  };

  @Test
  void alternatingStageCountsPreserveEarliestMatch() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    TeddyModel[] models = models();
    for (int round = 0; round < 8; round++) {
      for (int stage : new int[] {2, 1, 0, 3, 1, 2, 0}) {
        for (String text :
            new String[] {
              "x".repeat(4096),
              "a b c ".repeat(512) + "abc pqr cherry delta",
              "x".repeat(2048) + "pqr" + "x".repeat(2048) + "abc",
              "z".repeat(2048) + "cherry" + "z".repeat(2048) + "delta"
            }) {
          byte[] bytes = text.getBytes(US_ASCII);
          for (int start : new int[] {0, 1, 31, 64, 2049, bytes.length}) {
            int expected =
                TeddyVectorScan.isSupported()
                    ? expected(text, LITERALS[stage], start)
                    : VectorScanProvider.UNSUPPORTED;
            assertThat(
                    TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, models[stage], start))
                .as("stage %s, round %s, start %s", stage + 1, round, start)
                .isEqualTo(expected);
          }
        }
      }
    }
  }

  @Test
  void stageCountsRespectWindowAndVectorTailBoundaries() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    TeddyModel[] models = models();
    for (int length : new int[] {15, 16, 17, 31, 32, 33, 63, 64, 65, 1024, 4096}) {
      for (int stage : new int[] {2, 0, 1}) {
        for (int position : new int[] {0, 1, 14, 15, 16, 30, 31, 32, 62, 63, 64, length - 3}) {
          if (position < 0 || position + 3 > length) {
            continue;
          }
          byte[] bytes = new byte[length + 14];
          Arrays.fill(bytes, (byte) 'x');
          byte[] literal = "abc".getBytes(US_ASCII);
          System.arraycopy(literal, 0, bytes, 0, literal.length);
          System.arraycopy(literal, 0, bytes, 7 + position, literal.length);
          System.arraycopy(literal, 0, bytes, 7 + length, literal.length);
          String window = new String(bytes, 7, length, US_ASCII);
          for (int start : new int[] {-1, 0, position, position + 1, length}) {
            int expected =
                TeddyVectorScan.isSupported()
                    ? expected(window, LITERALS[stage], start)
                    : VectorScanProvider.UNSUPPORTED;
            assertThat(TeddyVectorScan.indexOfTeddyUtf8(bytes, 7, length, models[stage], start))
                .as(
                    "stage %s, length %s, position %s, start %s",
                    stage + 1, length, position, start)
                .isEqualTo(expected);
          }
        }
      }
    }
  }

  @Test
  void patternSearchPreservesMatchesWithHighLowNibblesAcrossAllWidths() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    // Ensure a 6-literal Teddy plan and a 4-literal adaptive multi-literal plan stay exact even
    // when literals contain bytes with low nibble >= 8 ('h'=0x68, 'l'=0x6c, 'z'=0x7a).
    String pad = "m ".repeat(600);
    String hay = pad + "cherry " + pad + "delta " + pad + "zebra";
    byte[] bytes = hay.getBytes(US_ASCII);
    Pattern teddyPattern = Pattern.compile("alpha|beta|cherry|delta|echo|zebra");
    Utf8Matcher m = teddyPattern.matcher(Utf8Input.validated(bytes));
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo(pad.length());
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo(pad.length() + "cherry ".length() + pad.length());
    assertThat(m.find()).isTrue();
    assertThat(m.start())
        .isEqualTo(
            pad.length() + "cherry ".length() + pad.length() + "delta ".length() + pad.length());
    assertThat(m.find()).isFalse();
  }

  @Test
  void encodeFallbackRoundTripsBoundaryPositions() {
    for (int pos : new int[] {0, 1, 4, 42, 65_536, Integer.MAX_VALUE - 2}) {
      int encoded = VectorScanProvider.encodeFallback(pos);
      assertThat(VectorScanProvider.isFallback(encoded)).as("pos %s", pos).isTrue();
      assertThat(encoded).isLessThan(VectorScanProvider.UNSUPPORTED);
      assertThat(VectorScanProvider.fallbackPosition(encoded)).as("pos %s", pos).isEqualTo(pos);
    }
    assertThat(VectorScanProvider.isFallback(0)).isFalse();
    assertThat(VectorScanProvider.isFallback(-1)).isFalse();
    assertThat(VectorScanProvider.isFallback(VectorScanProvider.UNSUPPORTED)).isFalse();
    assertThat(VectorScanProvider.encodeFallback(-1)).isEqualTo(VectorScanProvider.UNSUPPORTED);
    assertThat(VectorScanProvider.encodeFallback(Integer.MAX_VALUE - 1))
        .isEqualTo(VectorScanProvider.UNSUPPORTED);
    assertThat(VectorScanProvider.encodeFallback(Integer.MAX_VALUE))
        .isEqualTo(VectorScanProvider.UNSUPPORTED);
  }

  @Test
  void denseFalsePositivesTriggerFallbackWithProvenResumePosition() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");
    String[] literals = {"a".repeat(64) + "z", "banana", "cherry", "durian", "elderberry", "fig"};
    TeddyModel model = TeddyModel.compile(literals, 64);
    assertThat(model).isNotNull();

    // Dense false positives starting at 0 concede after 4 strikes and report resumePos = 4.
    byte[] allA = "a".repeat(4096).getBytes(US_ASCII);
    int res = TeddyVectorScan.indexOfTeddyUtf8(allA, 0, allA.length, model, 0);
    assertThat(VectorScanProvider.isFallback(res)).isTrue();
    assertThat(VectorScanProvider.fallbackPosition(res)).isEqualTo(4);

    // A clean prefix before dense false positives is preserved in the resume position. The first
    // hit at 2048 has stride 2048 >= 64 (0 strikes); the next four at 2049..2052 spend the budget.
    byte[] prefixed = ("x".repeat(2048) + "a".repeat(2048)).getBytes(US_ASCII);
    int prefixedRes = TeddyVectorScan.indexOfTeddyUtf8(prefixed, 0, prefixed.length, model, 0);
    assertThat(VectorScanProvider.isFallback(prefixedRes)).isTrue();
    assertThat(VectorScanProvider.fallbackPosition(prefixedRes)).isEqualTo(2053);

    // Non-zero slice offset and start return a slice-relative resume position >= start.
    int sliceOffset = 17;
    int sliceLen = 2048;
    int start = 100;
    int slicedRes = TeddyVectorScan.indexOfTeddyUtf8(allA, sliceOffset, sliceLen, model, start);
    assertThat(VectorScanProvider.isFallback(slicedRes)).isTrue();
    assertThat(VectorScanProvider.fallbackPosition(slicedRes)).isEqualTo(start + 4);
  }

  @Test
  void nearMissTailBoundariesRespectLiteralLengthAndVectorWidths() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    String longLit = "a".repeat(64) + "z";
    String[] literals = {longLit, "banana", "cherry", "durian", "elderberry", "fig"};
    TeddyModel model = TeddyModel.compile(literals, 64);
    assertThat(model).isNotNull();
    Pattern pattern = Pattern.compile(String.join("|", literals));

    String cleanPrefix = "x".repeat(2048);
    int prefixLen = cleanPrefix.length();
    for (int tailLen : new int[] {63, 64, 65, 68, 69, 128, 256}) {
      byte[] absentBytes = (cleanPrefix + "a".repeat(tailLen)).getBytes(US_ASCII);
      if (TeddyVectorScan.isSupported()) {
        int res = TeddyVectorScan.indexOfTeddyUtf8(absentBytes, 0, absentBytes.length, model, 0);
        if (tailLen >= 128) {
          // Exceeds both literal length (65) and maximum supported vector width (64) plus 5
          // strikes, so every supported SIMD width (128/256/512-bit) concedes at prefixLen + 5.
          assertThat(VectorScanProvider.isFallback(res)).as("tailLen %s", tailLen).isTrue();
          assertThat(VectorScanProvider.fallbackPosition(res))
              .as("tailLen %s", tailLen)
              .isEqualTo(prefixLen + 5);
        } else if (VectorScanProvider.isFallback(res)) {
          assertThat(VectorScanProvider.fallbackPosition(res))
              .as("tailLen %s", tailLen)
              .isBetween(prefixLen, absentBytes.length - model.minLength());
        } else {
          assertThat(res).as("tailLen %s", tailLen).isEqualTo(-1);
        }
      }
      assertThat(pattern.find(Utf8Input.validated(absentBytes)))
          .as("absent tailLen %s", tailLen)
          .isFalse();

      byte[] bananaBytes = (cleanPrefix + "a".repeat(tailLen) + "banana").getBytes(US_ASCII);
      Utf8Matcher bananaMatcher = pattern.matcher(Utf8Input.validated(bananaBytes));
      assertThat(bananaMatcher.find()).as("banana tailLen %s", tailLen).isTrue();
      assertThat(bananaMatcher.start()).isEqualTo(prefixLen + tailLen);
      assertThat(bananaMatcher.end()).isEqualTo(prefixLen + tailLen + "banana".length());

      if (tailLen >= 64) {
        byte[] longMatchBytes = (cleanPrefix + "a".repeat(tailLen) + "z").getBytes(US_ASCII);
        Utf8Matcher longMatcher = pattern.matcher(Utf8Input.validated(longMatchBytes));
        assertThat(longMatcher.find()).as("long match tailLen %s", tailLen).isTrue();
        assertThat(longMatcher.start()).isEqualTo(prefixLen + tailLen - 64);
        assertThat(longMatcher.end()).isEqualTo(longMatchBytes.length);
      }
    }

    // A single false positive at length - 64 followed by a match inside the final 64 bytes
    // exercises the hot-loop -> backoff -> scalar-tail handoff on both 256-bit and 512-bit
    // vectors, while matching inside the backoff vector loop on 128-bit vectors.
    String[] tailLiterals = {
      "a".repeat(12) + "z", "a".repeat(12) + "MATCH", "banana", "cherry", "durian", "elderberry"
    };
    TeddyModel tailModel = TeddyModel.compile(tailLiterals, 64);
    assertThat(tailModel).isNotNull();
    byte[] tailMatchBytes =
        ("x".repeat(1024) + "aaax" + "x".repeat(43) + "a".repeat(12) + "MATCH").getBytes(US_ASCII);
    int expectedTailStart = 1024 + 4 + 43;
    if (TeddyVectorScan.isSupported()) {
      int tailRes =
          TeddyVectorScan.indexOfTeddyUtf8(tailMatchBytes, 0, tailMatchBytes.length, tailModel, 0);
      assertThat(tailRes).isEqualTo(expectedTailStart);
    }
    Utf8Matcher tailMatcher =
        Pattern.compile(String.join("|", tailLiterals))
            .matcher(Utf8Input.validated(tailMatchBytes));
    assertThat(tailMatcher.find()).isTrue();
    assertThat(tailMatcher.start()).isEqualTo(expectedTailStart);
    assertThat(tailMatcher.end()).isEqualTo(tailMatchBytes.length);
  }

  @Test
  void sparseFalsePositivesRepayStrikesAndStillFindLateMatch() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");
    String[] literals = {"a".repeat(16) + "z", "banana", "cherry", "durian", "elderberry", "fig"};
    TeddyModel model = TeddyModel.compile(literals, 64);
    assertThat(model).isNotNull();

    // An initial clump of 3 dense false positives ('aaaaa' -> 3 hits at 0, 1, 2 -> 12 strikes)
    // followed by 12 sparse false positives (> 64 bytes apart) repays the strikes to 0, so a
    // second clump still stays below the 16-strike budget and Teddy finds the late match.
    String sparseSegment = "x".repeat(128) + "aaa";
    String prefix =
        "aaaaa" + sparseSegment.repeat(12) + "x".repeat(128) + "aaaaa" + "x".repeat(128);
    String hay = prefix + "banana";
    byte[] bytes = hay.getBytes(US_ASCII);
    int found = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
    assertThat(found).isEqualTo(prefix.length());
  }

  /** Up to eight literals have a bucket each and are verified by a loop of their own. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void periodicLongNearMissTriggersWorkLimitWithoutSkippingSibling(boolean sharedBucket) {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");
    // The 3-byte prefix of the long literal (length 1089) recurs every 68 bytes, which is above
    // the 64-byte density stride, so the strike counter does not trip. The candidate at 0 misses
    // both the long literal and its sibling (length 73) and charges 1162 units. At 68, the
    // long literal alone brings the work far beyond what the 68 bytes covered allow, so the scan
    // stops before it checks the sibling, which matches there. A fallback to the next position
    // would lose that match.
    String unit = "abc" + "x".repeat(65);
    String longLit = unit.repeat(16) + "z";
    String sibling = unit + "MATCH";
    String[] literals =
        sharedBucket
            ? new String[] {
              longLit,
              "banana",
              "cherry",
              "durian",
              "elderberry",
              "fig",
              "grape",
              "honeydew",
              sibling
            }
            : new String[] {longLit, "banana", "cherry", "durian", sibling};
    TeddyModel model = TeddyModel.compile(literals, 64);
    assertThat(model).isNotNull();
    int[] buckets = model.literalBuckets();
    assertThat(buckets[0] == buckets[buckets.length - 1]).isEqualTo(sharedBucket);

    String prefix = unit.repeat(2) + "MATCH";
    String hay = prefix + "y".repeat(3000 - prefix.length());
    byte[] bytes = hay.getBytes(US_ASCII);
    int expectedMatch = unit.length();
    int res = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
    assertThat(VectorScanProvider.isFallback(res)).isTrue();
    assertThat(VectorScanProvider.fallbackPosition(res)).isEqualTo(expectedMatch);

    // End-to-end Pattern search must still find the exact sibling match at expectedMatch.
    Pattern pattern = Pattern.compile(String.join("|", literals));
    Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(bytes));
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(expectedMatch);
    assertThat(matcher.end()).isEqualTo(expectedMatch + sibling.length());
  }

  @Test
  void multibyteUtf8PrefixBeforeNearMissPreservesCodePointBoundaryAndMatch() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    Pattern pattern = Pattern.compile("a".repeat(64) + "z|banana|cherry|durian|elderberry|fig");
    String multibytePrefix = "日本語😀".repeat(256);
    String nearMiss = "a".repeat(2048);
    String hay = multibytePrefix + nearMiss + "banana";
    byte[] bytes = hay.getBytes(UTF_8);
    Utf8Input utf8 = Utf8Input.validated(bytes);

    assertThat(pattern.find(utf8)).isTrue();
    Utf8Matcher matcher = pattern.matcher(utf8);
    assertThat(matcher.find()).isTrue();
    int expectedByteStart = (multibytePrefix + nearMiss).getBytes(UTF_8).length;
    assertThat(matcher.start()).isEqualTo(expectedByteStart);
    assertThat(matcher.end()).isEqualTo(expectedByteStart + "banana".length());
    assertThat(matcher.find()).isFalse();
  }

  @Test
  void hostileNearMissPatternsMatchJdkAndAuditDeclinedFallback() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    String[] patterns = {
      "a".repeat(8) + "z|banana|cherry|durian|elderberry|fig",
      "a".repeat(11) + "z|banana|cherry|durian|elderberry|fig",
      "a".repeat(12) + "z|banana|cherry|durian|elderberry|fig",
      "a".repeat(15) + "z|banana|cherry|durian|elderberry|fig",
      "a".repeat(16) + "z|banana|cherry|durian|elderberry|fig",
      "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig",
      "banana|" + "a".repeat(12) + "z|cherry"
    };
    String[] inputs = {
      "a".repeat(4096),
      "a".repeat(4096) + "banana",
      "x".repeat(2048) + "a".repeat(2048) + "cherry",
      ("aaa" + "x").repeat(1024) + "banana",
      ("banana" + "a".repeat(128)).repeat(24)
    };
    for (String regex : patterns) {
      Pattern safeRe = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String text : inputs) {
        byte[] bytes = text.getBytes(US_ASCII);
        Utf8Input utf8 = Utf8Input.validated(bytes);
        java.util.regex.Matcher jdkMatcher = jdk.matcher(text);
        boolean expectedFound = jdkMatcher.find();
        assertThat(safeRe.find(utf8))
            .as("%s on len %s", regex, text.length())
            .isEqualTo(expectedFound);

        Utf8Matcher utf8Matcher = safeRe.matcher(utf8);
        jdkMatcher.reset();
        List<Integer> actualStarts = new ArrayList<>();
        List<Integer> expectedStarts = new ArrayList<>();
        while (utf8Matcher.find()) {
          actualStarts.add(utf8Matcher.start());
        }
        while (jdkMatcher.find()) {
          expectedStarts.add(jdkMatcher.start());
        }
        assertThat(actualStarts).as("%s", regex).isEqualTo(expectedStarts);
      }
    }

    // Verify ScanAudit records DECLINED on hostile near-miss and VECTOR on clean sparse miss.
    if (TeddyVectorScan.isSupported()) {
      Pattern nearMiss65 =
          Pattern.compile(
              "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig",
              0,
              EnginePathOptions.builder().literalFastPaths(false).build());
      Utf8Input hostile = Utf8Input.validated("a".repeat(4096).getBytes(US_ASCII));
      Utf8Input clean = Utf8Input.validated("x".repeat(4096).getBytes(US_ASCII));
      List<ScanEvent> hostileEvents =
          ScanAudit.captureForTesting(() -> assertThat(nearMiss65.find(hostile)).isFalse());
      assertThat(hostileEvents)
          .anyMatch(e -> e.kind() == ScanKind.TEDDY && e.path() == ScanPath.DECLINED);
      List<ScanEvent> cleanEvents =
          ScanAudit.captureForTesting(() -> assertThat(nearMiss65.find(clean)).isFalse());
      assertThat(cleanEvents)
          .anyMatch(e -> e.kind() == ScanKind.TEDDY && e.path() == ScanPath.VECTOR);
    }
  }

  @Test
  void leadingExpansionDoesNotRestartTeddyAfterDecline() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    String nearMissLiteral = "a".repeat(64) + "z";
    String[] alternations = {
      nearMissLiteral + "|banana|cherry|durian|elderberry|fig", nearMissLiteral + "|banana|cherry"
    };
    String prefix = "Qx" + "a".repeat(4_096);
    Utf8Input input = Utf8Input.validated((prefix + "QQbanana").getBytes(US_ASCII));
    for (int i = 0; i < alternations.length; i++) {
      Pattern pattern = Pattern.compile("[QW]+(?:" + alternations[i] + ")");
      assertThat(pattern.utf8StartAccelerator())
          .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);
      ScanKind kind = i == 0 ? ScanKind.TEDDY : ScanKind.MULTI_LITERAL;
      List<ScanEvent> events =
          ScanAudit.captureForTesting(() -> assertThat(pattern.find(input)).isTrue());
      assertThat(events)
          .filteredOn(event -> event.kind() == kind && event.path() == ScanPath.DECLINED)
          .hasSize(1);
      Utf8Matcher matcher = pattern.matcher(input);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.start()).isEqualTo(prefix.length());
      assertThat(matcher.end()).isEqualTo(input.length());
    }
  }

  private static TeddyModel[] models() {
    TeddyModel[] models = new TeddyModel[LITERALS.length];
    for (int i = 0; i < models.length; i++) {
      models[i] = TeddyModel.compile(LITERALS[i], 64);
      assertThat(models[i]).isNotNull();
      assertThat(models[i].is2Byte()).isEqualTo(i >= 1);
      assertThat(models[i].is3Byte()).isEqualTo(i >= 2);
    }
    return models;
  }

  private static int expected(String text, String[] literals, int start) {
    int first = -1;
    for (String literal : literals) {
      int found = text.indexOf(literal, Math.max(0, start));
      if (found >= 0 && (first < 0 || found < first)) {
        first = found;
      }
    }
    return first;
  }
}

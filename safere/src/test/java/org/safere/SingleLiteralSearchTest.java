// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisabledForCrosscheck("calls SafeRE's internal scanners and compares with the JDK itself")
class SingleLiteralSearchTest {

  @Test
  void byteSwarAndVectorIgnoreCaseAgreeWithScalarOracle() {
    Random rnd = new Random(20261228L);
    // Include ASCII letters, non-letter chars differing by 0x20 ('@'/'`', '['/'{'), and non-ASCII.
    String[] prefixes = {
      "a",
      "Z",
      "@",
      "`",
      "[",
      "{",
      "_",
      "elephant",
      "keyword_to_find",
      "AbC_09@",
      "x@y[z",
      "aaaaaaaaaaaaaz"
    };

    Map<String, Integer> decided = new TreeMap<>();
    for (String prefix : prefixes) {
      int prefixLen = prefix.length();
      int anchorOffset = RarityOracle.rarestAsciiOffset(prefix, prefixLen, true);
      char anchor = prefix.charAt(anchorOffset);
      byte low = (byte) Ascii.toLowerCase(anchor);
      byte high = (byte) Ascii.toUpperCase(anchor);
      RarityOracle.AsciiPair pair =
          prefixLen >= 2 ? RarityOracle.rarestAsciiPairIgnoreCase(prefix, prefixLen) : null;

      for (int trial = 0; trial < 80; trial++) {
        int offset = rnd.nextInt(16);
        int length = rnd.nextInt(180);
        byte[] storage = new byte[offset + length + 16];
        for (int i = 0; i < storage.length; i++) {
          int kind = rnd.nextInt(6);
          if (kind == 0) {
            // Non-ASCII bytes (0x80..0xFF) must never match (word | 0x20) against ASCII targets.
            storage[i] = (byte) (0x80 + rnd.nextInt(128));
          } else if (kind == 1) {
            // Near-miss / borrow-propagation stress bytes around anchor values.
            byte[] special = {
              '@', '`', '[', '{', '_', 'a', 'A', 'z', 'Z', (byte) (low + 1), (byte) (low ^ 1)
            };
            storage[i] = special[rnd.nextInt(special.length)];
          } else {
            storage[i] = (byte) (' ' + rnd.nextInt(95));
          }
        }
        // Optionally inject a mixed-case match inside the slice.
        if (length >= prefixLen && rnd.nextBoolean()) {
          int insert = rnd.nextInt(length - prefixLen + 1);
          for (int i = 0; i < prefixLen; i++) {
            char c = prefix.charAt(i);
            if (Ascii.isAlpha(c)) {
              c = rnd.nextBoolean() ? Ascii.toUpperCase(c) : Ascii.toLowerCase(c);
            }
            storage[offset + insert + i] = (byte) c;
          }
        }
        int start = rnd.nextInt(length + 1);
        int expected = scalarIndexOfIgnoreCase(storage, offset, length, prefix, start);

        int swarSingle =
            ByteSwarScan.indexOfIgnoreCase(
                storage, offset, length, prefix, prefixLen, anchorOffset, low, high, start);
        if (swarSingle != VectorScanProvider.UNSUPPORTED) {
          decided.merge("swarSingle", 1, Integer::sum);
          assertThat(swarSingle)
              .as("swarSingle prefix=%s len=%s start=%s", prefix, length, start)
              .isEqualTo(expected);
        }

        if (pair != null) {
          int swarPair =
              ByteSwarScan.indexOfPairIgnoreCase(
                  storage,
                  offset,
                  length,
                  prefix,
                  prefixLen,
                  pair.offset1(),
                  pair.low1(),
                  pair.high1(),
                  pair.offset2(),
                  pair.low2(),
                  pair.high2(),
                  start);
          if (swarPair != VectorScanProvider.UNSUPPORTED) {
            decided.merge("swarPair", 1, Integer::sum);
            assertThat(swarPair)
                .as("swarPair prefix=%s len=%s start=%s", prefix, length, start)
                .isEqualTo(expected);
          }
        }

        if (VectorScanProviders.vectorProviderAvailable()) {
          int vecSingle =
              ByteVectorScan.indexOfIgnoreCase(
                  storage, offset, length, prefix, prefixLen, anchorOffset, low, high, start);
          if (vecSingle != VectorScanProvider.UNSUPPORTED) {
            decided.merge("vecSingle", 1, Integer::sum);
            assertThat(vecSingle)
                .as("vecSingle prefix=%s len=%s start=%s", prefix, length, start)
                .isEqualTo(expected);
          }
          if (pair != null) {
            int vecPair =
                ByteVectorScan.indexOfPairIgnoreCase(
                    storage,
                    offset,
                    length,
                    prefix,
                    prefixLen,
                    pair.offset1(),
                    pair.low1(),
                    pair.high1(),
                    pair.offset2(),
                    pair.low2(),
                    pair.high2(),
                    start);
            if (vecPair != VectorScanProvider.UNSUPPORTED) {
              decided.merge("vecPair", 1, Integer::sum);
              assertThat(vecPair)
                  .as("vecPair prefix=%s len=%s start=%s", prefix, length, start)
                  .isEqualTo(expected);
            }
          }
        }
      }
    }

    assertThat(decided.keySet())
        .as("scans that decided at least one input")
        .containsExactlyInAnyOrderElementsOf(
            VectorScanProviders.vectorProviderAvailable()
                ? List.of("swarPair", "swarSingle", "vecPair", "vecSingle")
                : List.of("swarPair", "swarSingle"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"(?i)elephant", "(?i)keyword_to_find", "(?i)@test[0]", "(?i)a"})
  void caseInsensitiveLiteralMatchesJdk(String regex) {
    String text =
        "The quick brown fox jumps over an Elephant and ELEPHANT. "
            + "keyword_to_find KEYWORD_TO_FIND @TEST[0] `test{0} a A \u00E1 \u017F. "
            + "jumps ".repeat(200)
            + "eLePhAnT";

    assertStringFindsMatchJdk(regex, text);
    assertUtf8FindsMatchJdk(regex, text);
  }

  @Test
  void caseInsensitiveLiteralSearchesUtf8Region() {
    Utf8Input input = Utf8Input.validated("ELEPHANT Elephant elephant".getBytes(UTF_8));
    Utf8Matcher matcher = Pattern.compile("(?i)elephant").matcher(input).region(1, 25);

    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(9);
    assertThat(matcher.find()).as("literal that the region cuts off").isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"北京花园", "Москва", "Αθήνα", "日本語", "\uD83D\uDE00\uD83C\uDF89", "\uD83D\uDE00"})
  void anchoredSearchForNonAsciiLiteralMatchesIndexOf(String literal) {
    int offset = StringLiteralSearch.anchorOffset(literal);
    assertThat(offset).isNotEqualTo(StringLiteralSearch.NO_ANCHOR);
    char anchor = StringLiteralSearch.anchorAt(literal, offset);
    String filler = "山".repeat(StringLiteralSearch.MIN_ANCHORED_WINDOW);
    String anchors = String.valueOf(anchor).repeat(StringLiteralSearch.MIN_ANCHORED_WINDOW + 200);

    for (String text :
        List.of(
            "the quick brown fox ".repeat(100),
            anchors,
            anchors + literal + filler,
            filler + literal + filler)) {
      for (int from : new int[] {0, 1, filler.length(), filler.length() + 1}) {
        assertThat(StringLiteralSearch.indexOf(text, literal, offset, anchor, from))
            .as("search from %s", from)
            .isEqualTo(text.indexOf(literal, from));
      }
    }
  }

  private static int scalarIndexOfIgnoreCase(
      byte[] bytes, int offset, int length, String prefix, int start) {
    int prefixLen = prefix.length();
    int last = length - prefixLen;
    for (int p = Math.max(0, start); p <= last; p++) {
      if (Ascii.regionMatchesIgnoreCase(bytes, offset + p, prefix, prefixLen)) {
        return p;
      }
    }
    return -1;
  }

  private static void assertStringFindsMatchJdk(String regex, String text) {
    assertSameFinds(
        Pattern.compile(regex).matcher(text),
        java.util.regex.Pattern.compile(regex).matcher(text),
        "String");
  }

  private static void assertUtf8FindsMatchJdk(String regex, String text) {
    byte[] utf8 = text.getBytes(UTF_8);
    List<String> expected = new ArrayList<>();
    java.util.regex.Matcher jdk = java.util.regex.Pattern.compile(regex).matcher(text);
    while (jdk.find()) {
      int start = text.substring(0, jdk.start()).getBytes(UTF_8).length;
      expected.add(start + ":" + jdk.group());
    }
    Pattern safe = Pattern.compile(regex);
    List<String> actual = new ArrayList<>();
    Utf8Matcher matcher = safe.matcher(Utf8Input.validated(utf8));
    while (matcher.find()) {
      int length = matcher.end() - matcher.start();
      actual.add(matcher.start() + ":" + new String(utf8, matcher.start(), length, UTF_8));
    }

    assertThat(actual).as("UTF-8 finds").isEqualTo(expected);
    assertThat(safe.find(Utf8Input.validated(utf8)))
        .as("UTF-8 existence search")
        .isEqualTo(!expected.isEmpty());
  }

  private static void assertSameFinds(
      Matcher actual, java.util.regex.Matcher expected, String input) {
    List<String> actualFinds = new ArrayList<>();
    while (actual.find()) {
      actualFinds.add(actual.start() + "-" + actual.end() + ":" + actual.group());
    }
    List<String> expectedFinds = new ArrayList<>();
    while (expected.find()) {
      expectedFinds.add(expected.start() + "-" + expected.end() + ":" + expected.group());
    }
    assertThat(actualFinds).as("%s finds", input).isEqualTo(expectedFinds);
  }
}

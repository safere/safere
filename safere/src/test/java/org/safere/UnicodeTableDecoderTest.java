// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for {@link UnicodeTableDecoder} and generated table integrity. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class UnicodeTableDecoderTest {

  private static final List<String> LEAF_CATEGORIES =
      List.of(
          "Cn", "Lu", "Ll", "Lt", "Lm", "Lo", "Mn", "Me", "Mc", "Nd", "Nl", "No", "Zs", "Zl", "Zp",
          "Cc", "Cf", "Co", "Cs", "Pd", "Ps", "Pe", "Pc", "Po", "Sm", "Sc", "Sk", "So", "Pi", "Pf");

  @Test
  void allGeneratedMapsAreValidAndUnmodifiable() {
    List<Map<String, int[][]>> maps =
        List.of(
            UnicodeGeneratedTables.CATEGORIES,
            UnicodeGeneratedTables.SCRIPTS,
            UnicodeGeneratedTables.BLOCKS,
            UnicodeGeneratedTables.BINARY_PROPERTIES,
            UnicodeGeneratedTables.GRAPHEME_PROPERTIES,
            UnicodeGeneratedTables.JAVA_CHARACTER_CLASSES);
    for (Map<String, int[][]> map : maps) {
      assertThat(map).isNotEmpty();
      assertThatThrownBy(() -> map.put("__test__", new int[0][]))
          .isInstanceOf(UnsupportedOperationException.class);
      map.forEach((name, ranges) -> assertValidNormalizedRanges(name, ranges));
    }
  }

  @Test
  void leafCategoriesPartitionAllUnicodeCodePoints() {
    int[] counts = new int[Character.MAX_CODE_POINT + 1];
    for (String leaf : LEAF_CATEGORIES) {
      int[][] ranges = UnicodeGeneratedTables.CATEGORIES.get(leaf);
      assertThat(ranges).as("leaf category %s", leaf).isNotNull();
      for (int[] range : ranges) {
        for (int cp = range[0]; cp <= range[1]; cp++) {
          counts[cp]++;
        }
      }
    }
    for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
      assertThat(counts[cp]).as("leaf category count for U+%04X", cp).isEqualTo(1);
    }
  }

  @Test
  void scriptsPartitionAllUnicodeCodePoints() {
    int[] counts = new int[Character.MAX_CODE_POINT + 1];
    for (Map.Entry<String, int[][]> entry : UnicodeGeneratedTables.SCRIPTS.entrySet()) {
      for (int[] range : entry.getValue()) {
        for (int cp = range[0]; cp <= range[1]; cp++) {
          counts[cp]++;
        }
      }
    }
    for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
      assertThat(counts[cp]).as("script count for U+%04X", cp).isEqualTo(1);
    }
  }

  @Test
  void derivedCategoriesAndBinaryPropertiesMatchUnionsAndAliases() {
    Map<String, int[][]> categories = UnicodeGeneratedTables.CATEGORIES;
    Map<String, int[][]> binary = UnicodeGeneratedTables.BINARY_PROPERTIES;

    assertThat(categories.get("L"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Lu"),
                categories.get("Ll"),
                categories.get("Lt"),
                categories.get("Lm"),
                categories.get("Lo")));
    assertThat(categories.get("M"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Mn"), categories.get("Me"), categories.get("Mc")));
    assertThat(categories.get("N"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Nd"), categories.get("Nl"), categories.get("No")));
    assertThat(categories.get("P"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Pc"),
                categories.get("Pd"),
                categories.get("Ps"),
                categories.get("Pe"),
                categories.get("Po"),
                categories.get("Pi"),
                categories.get("Pf")));
    assertThat(categories.get("S"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Sm"),
                categories.get("Sc"),
                categories.get("Sk"),
                categories.get("So")));
    assertThat(categories.get("Z"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Zs"), categories.get("Zl"), categories.get("Zp")));
    assertThat(categories.get("C"))
        .isDeepEqualTo(
            UnicodeTableDecoder.mergeRanges(
                categories.get("Cn"),
                categories.get("Cc"),
                categories.get("Cf"),
                categories.get("Co"),
                categories.get("Cs")));

    assertThat(binary.get("Letter")).isDeepEqualTo(categories.get("L"));
    assertThat(binary.get("Titlecase")).isDeepEqualTo(categories.get("Lt"));
    assertThat(binary.get("Punctuation")).isDeepEqualTo(categories.get("P"));
    assertThat(binary.get("Control")).isDeepEqualTo(categories.get("Cc"));
    assertThat(binary.get("Digit")).isDeepEqualTo(categories.get("Nd"));
    assertThat(binary.get("Assigned"))
        .isDeepEqualTo(UnicodeTableDecoder.complement(categories.get("Cn")));
  }

  @Test
  void blocksAreSingleNonOverlappingRanges() {
    int[][] allBlocks =
        UnicodeGeneratedTables.BLOCKS.values().stream()
            .peek(ranges -> assertThat(ranges).hasDimensions(1, 2))
            .map(ranges -> ranges[0])
            .sorted((a, b) -> Integer.compare(a[0], b[0]))
            .toArray(int[][]::new);
    for (int i = 1; i < allBlocks.length; i++) {
      assertThat(allBlocks[i][0]).isGreaterThan(allBlocks[i - 1][1]);
    }
  }

  @Test
  void decodeRangeTableRoundTripsEdgeCases() {
    int[][][] cases = {
      {},
      {{0, 0}},
      {{0, Character.MAX_CODE_POINT}},
      {{Character.MAX_CODE_POINT, Character.MAX_CODE_POINT}},
      {{0x0000, 0x002C}, {0x002E, 0x005B}, {0x005D, 0x005D}, {0x10FFFF, 0x10FFFF}},
      // Alternating singletons (stride 2) exercising repeat sentinel with len == 0.
      {{0x0100, 0x0100}, {0x0102, 0x0102}, {0x0104, 0x0104}, {0x0106, 0x0106}, {0x0108, 0x0108}},
      // Repeating multi-code-point ranges (Hangul LVT-style stride) with len > 0.
      {{0xAC01, 0xAC1B}, {0xAC1D, 0xAC37}, {0xAC39, 0xAC53}, {0xAC55, 0xAC6F}},
      // Large gaps crossing multi-digit base-45 varint boundaries.
      {{0x0041, 0x005A}, {0x0800, 0x0800}, {0x10000, 0x1002D}, {0x10FFFD, 0x10FFFF}},
    };
    for (int[][] expected : cases) {
      String encoded = encodeRangeTableForTest(expected);
      assertThat(UnicodeTableDecoder.decodeRangeTable(encoded)).isDeepEqualTo(expected);
    }
  }

  @Test
  void decodeCaseFoldTableRoundTripsNegativePositiveAndAdjacentDeltas() {
    int[][] expected = {
      {0x0041, 0x005A, 32},
      {0x005B, 0x005B, -32},
      {0x0061, 0x006A, UnicodeGeneratedTables.CaseFold.ODD_EVEN},
      {0x006B, 0x006B, 8383},
      {0x0100, 0x012F, UnicodeGeneratedTables.CaseFold.EVEN_ODD},
      {0x10400, 0x10427, 40},
      {0x10428, 0x1044F, -40},
    };
    String encoded = encodeCaseFoldTableForTest(expected);
    assertThat(UnicodeTableDecoder.decodeCaseFoldTable(encoded)).isDeepEqualTo(expected);
  }

  @Test
  void decodeBlockMapRoundTripsContiguousAndGappedBlocks() {
    String names = "First,Second,Third";
    StringBuilder data = new StringBuilder();
    writeVarInt(data, 0x0000);
    writeVarInt(data, 0x007F);
    writeVarInt(data, 0);
    writeVarInt(data, 0x007F);
    writeVarInt(data, 0x1000);
    writeVarInt(data, 0x00FF);

    Map<String, int[][]> decoded = UnicodeTableDecoder.decodeBlockMap(names, data.toString());
    assertThat(decoded.get("First")).isDeepEqualTo(new int[][] {{0x0000, 0x007F}});
    assertThat(decoded.get("Second")).isDeepEqualTo(new int[][] {{0x0080, 0x00FF}});
    assertThat(decoded.get("Third")).isDeepEqualTo(new int[][] {{0x1100, 0x11FF}});
  }

  @Test
  void mergeRangesAndComplementHandleBoundaryCases() {
    assertThat(UnicodeTableDecoder.mergeRanges()).isEmpty();
    assertThat(
            UnicodeTableDecoder.mergeRanges(
                new int[][] {{10, 20}, {30, 40}}, new int[][] {{0, 5}, {6, 12}, {21, 29}}))
        .isDeepEqualTo(new int[][] {{0, 40}});

    assertThat(UnicodeTableDecoder.complement(new int[0][]))
        .isDeepEqualTo(new int[][] {{0, Character.MAX_CODE_POINT}});
    assertThat(UnicodeTableDecoder.complement(new int[][] {{0, Character.MAX_CODE_POINT}}))
        .isEmpty();
    assertThat(UnicodeTableDecoder.complement(new int[][] {{0, 10}, {20, 30}}))
        .isDeepEqualTo(new int[][] {{11, 19}, {31, Character.MAX_CODE_POINT}});
    assertThat(UnicodeTableDecoder.complement(new int[][] {{0, Character.MAX_CODE_POINT - 1}}))
        .isDeepEqualTo(new int[][] {{Character.MAX_CODE_POINT, Character.MAX_CODE_POINT}});
    assertThat(UnicodeTableDecoder.complement(new int[][] {{1, Character.MAX_CODE_POINT}}))
        .isDeepEqualTo(new int[][] {{0, 0}});
  }

  @Test
  void decoderRejectsMalformedInputs() {
    assertThatIllegalArgumentException().isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable(""));
    // Invalid digit characters (below '#', skipped '\\', above '}').
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable(" "));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable("\\"));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable("~"));
    // Trailing data after empty table (count = 0 encoded as '#').
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable("##"));
    // Unterminated continuation varint ('P' = digit 45).
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable("P"));
    // Varint overflow (7 continuation digits of value 44).
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable("}}}}}}}#"));
    // Repeat sentinel immediately after first range (before any delta range).
    StringBuilder repeatTooEarly = new StringBuilder();
    writeVarInt(repeatTooEarly, 2);
    writeVarInt(repeatTooEarly, 0);
    writeVarInt(repeatTooEarly, 0);
    writeVarInt(repeatTooEarly, 1);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableDecoder.decodeRangeTable(repeatTooEarly.toString()));
  }

  private static void assertValidNormalizedRanges(String name, int[][] ranges) {
    assertThat(ranges).as(name).isNotEmpty();
    for (int i = 0; i < ranges.length; i++) {
      assertThat(ranges[i]).as("%s[%d]", name, i).hasSize(2);
      assertThat(ranges[i][0]).as("%s[%d][0]", name, i).isBetween(0, ranges[i][1]);
      assertThat(ranges[i][1])
          .as("%s[%d][1]", name, i)
          .isLessThanOrEqualTo(Character.MAX_CODE_POINT);
      if (i > 0) {
        assertThat(ranges[i][0])
            .as("%s[%d] separated from previous", name, i)
            .isGreaterThan(ranges[i - 1][1] + 1);
      }
    }
  }

  private static String encodeRangeTableForTest(int[][] ranges) {
    StringBuilder out = new StringBuilder();
    writeVarInt(out, ranges.length);
    if (ranges.length == 0) {
      return out.toString();
    }
    int i = 0;
    int prevHi = -1;
    while (i < ranges.length) {
      int lo = ranges[i][0];
      int hi = ranges[i][1];
      int len = hi - lo;
      if (i == 0) {
        writeVarInt(out, (lo << 1) | (len == 0 ? 0 : 1));
        if (len > 0) {
          writeVarInt(out, len - 1);
        }
        prevHi = hi;
        i++;
      } else {
        int gap = lo - prevHi - 1;
        writeVarInt(out, ((gap - 1) << 1) + 1 + (len == 0 ? 0 : 1));
        if (len > 0) {
          writeVarInt(out, len - 1);
        }
        prevHi = hi;
        i++;
        int repeat = 0;
        while (i < ranges.length
            && ranges[i][0] - prevHi - 1 == gap
            && ranges[i][1] - ranges[i][0] == len) {
          prevHi = ranges[i][1];
          i++;
          repeat++;
        }
        if (repeat > 0) {
          if (len == 0 && repeat == 1) {
            writeVarInt(out, ((gap - 1) << 1) + 1);
          } else {
            writeVarInt(out, 0);
            writeVarInt(out, repeat);
          }
        }
      }
    }
    return out.toString();
  }

  private static String encodeCaseFoldTableForTest(int[][] table) {
    StringBuilder out = new StringBuilder();
    writeVarInt(out, table.length);
    int prevHi = -1;
    for (int[] entry : table) {
      int gap = prevHi < 0 ? entry[0] : entry[0] - prevHi - 1;
      int len = entry[1] - entry[0];
      writeVarInt(out, (gap << 1) | (len == 0 ? 0 : 1));
      if (len > 0) {
        writeVarInt(out, len - 1);
      }
      int zigzag = (entry[2] << 1) ^ (entry[2] >> 31);
      writeVarInt(out, zigzag);
      prevHi = entry[1];
    }
    return out.toString();
  }

  private static void writeVarInt(StringBuilder out, int value) {
    int[] digits = new int[6];
    int count = 0;
    int remaining = value;
    do {
      digits[count++] = remaining % UnicodeTableDecoder.VARINT_BASE;
      remaining /= UnicodeTableDecoder.VARINT_BASE;
    } while (remaining > 0);
    for (int i = count - 1; i > 0; i--) {
      out.append(encodeDigit(UnicodeTableDecoder.VARINT_BASE + digits[i]));
    }
    out.append(encodeDigit(digits[0]));
  }

  private static char encodeDigit(int digit) {
    char c = (char) (UnicodeTableDecoder.FIRST_CHAR + digit);
    return c >= UnicodeTableDecoder.SKIPPED_CHAR ? (char) (c + 1) : c;
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.tools.unicode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.ibm.icu.lang.UCharacter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UnicodeTableGeneratorOptionsTest {
  @Test
  void defaultsToCheckedInLicense() {
    UnicodeTableGenerator.Options options = UnicodeTableGenerator.Options.parse();
    assertThat(options.output())
        .isEqualTo(Path.of("safere/src/main/java/org/safere/UnicodeGeneratedTables.java"));
    assertThat(options.unicodeLicense())
        .isEqualTo(Path.of("safere/src/main/resources/META-INF/LICENSE-Unicode.txt"));
  }

  @Test
  void outputOnlyKeepsDefaultLicense() {
    UnicodeTableGenerator.Options options = UnicodeTableGenerator.Options.parse("out/Tables.java");
    assertThat(options.output()).isEqualTo(Path.of("out/Tables.java"));
    assertThat(options.unicodeLicense())
        .isEqualTo(Path.of("safere/src/main/resources/META-INF/LICENSE-Unicode.txt"));
  }

  @Test
  void licenseAndOutputOverrides() {
    UnicodeTableGenerator.Options options =
        UnicodeTableGenerator.Options.parse("--unicode-license=LICENSE", "out/Tables.java");
    assertThat(options.output()).isEqualTo(Path.of("out/Tables.java"));
    assertThat(options.unicodeLicense()).isEqualTo(Path.of("LICENSE"));
  }

  @Test
  void rejectsUnknownOptionsMissingValuesAndExtraOutputs() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableGenerator.Options.parse("--unicode-data=ucd"))
        .withMessageContaining("Usage:");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableGenerator.Options.parse("--unicode-license="))
        .withMessageContaining("Usage:");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> UnicodeTableGenerator.Options.parse("a.java", "b.java"))
        .withMessageContaining("Usage:");
  }

  @Test
  void regenerationIncludesUnicodeIdentifierExceptionsAndCaseFold(@TempDir Path directory)
      throws Exception {
    Path output = directory.resolve("UnicodeGeneratedTables.java");
    Path license = directory.resolve("LICENSE");
    Files.writeString(license, "Generator regression fixture");
    UnicodeTableGenerator.main(new String[] {"--unicode-license=" + license, output.toString()});
    String generated = Files.readString(output);
    assertThat(generated).contains("static final String GENERATOR_ICU_VERSION =");
    assertThat(generated).contains("static final class CaseFold");
    assertThat(generated).contains("static final int[][] EXTRA_LINKS");
    assertThat(generated).contains("UnicodeTableDecoder.decodeCaseFoldTable");
    assertThat(generated).contains("UnicodeTableDecoder.decodeBlockMap");
    assertThat(generated).contains("Cyrillic_Supplementary");
    for (String name :
        new String[] {"javaUnicodeIdentifierStartExtra", "javaUnicodeIdentifierPartExtra"}) {
      assertThat(generated).as("regenerated internal table %s", name).contains(name);
    }
  }

  @Test
  void encodedTablesUsePrintableAsciiWithoutEscapesAndCompressStrides() {
    Map<String, int[][]> graphemeTables = UnicodeTableGenerator.buildGraphemeTables();
    String encodedLvt = UnicodeTableGenerator.encodeRangeTable(graphemeTables.get("LVT"));
    // Hangul LVT has 399 ranges of identical (gap=1, len=26) stride; RLE compresses it to a handful
    // of bytes.
    assertThat(graphemeTables.get("LVT").length).isEqualTo(399);
    assertThat(encodedLvt.length()).isLessThan(20);
    assertPrintableAsciiEncoding(encodedLvt);

    String encodedCaseFold =
        UnicodeTableGenerator.encodeCaseFoldTable(
            List.of(UnicodeTableGenerator.buildCaseFoldTable()));
    assertThat(encodedCaseFold).isNotEmpty();
    assertPrintableAsciiEncoding(encodedCaseFold);
  }

  private static void assertPrintableAsciiEncoding(String encoded) {
    for (int i = 0; i < encoded.length(); i++) {
      char c = encoded.charAt(i);
      assertThat(c).as("encoded char at %d", i).isBetween('#', '}').isNotEqualTo('\\');
    }
  }

  @Test
  void buildsCaseFoldTableMatchingIcu4jOrbits() {
    int[][] table = UnicodeTableGenerator.buildCaseFoldTable();
    assertThat(table).isNotEmpty();
    for (int i = 0; i < table.length; i++) {
      assertThat(table[i]).hasSize(3);
      assertThat(table[i][0]).isBetween(0, table[i][1]);
      assertThat(table[i][1]).isLessThanOrEqualTo(Character.MAX_CODE_POINT);
      if (i > 0) {
        assertThat(table[i][0]).isGreaterThan(table[i - 1][1]);
      }
    }

    Map<Integer, List<Integer>> orbits = new LinkedHashMap<>();
    for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
      int folded = UCharacter.foldCase(cp, true);
      orbits.computeIfAbsent(folded, unused -> new ArrayList<>()).add(cp);
    }

    for (List<Integer> orbit : orbits.values()) {
      for (int i = 0; i < orbit.size(); i++) {
        int cp = orbit.get(i);
        int expected = orbit.get((i + 1) % orbit.size());
        assertThat(lookupCaseFold(table, cp)).as("simpleFold(U+%04X)", cp).isEqualTo(expected);
      }
    }
  }

  @Test
  void buildsExtraCaseLinksForDottedAndDotlessI() {
    int[][] links = UnicodeTableGenerator.buildExtraCaseLinks();
    assertThat(links).isDeepEqualTo(new int[][] {{'I', 0x0131}, {'i', 0x0130}});
  }

  @Test
  void buildsGraphemeTablesFromIcu4j() {
    Map<String, int[][]> tables = UnicodeTableGenerator.buildGraphemeTables();
    assertThat(tables)
        .containsOnlyKeys(
            "Control",
            "Extend",
            "Prepend",
            "SpacingMark",
            "L",
            "V",
            "T",
            "LV",
            "LVT",
            "InCB_Linker",
            "InCB_Consonant",
            "InCB_Extend");
    tables.forEach((name, ranges) -> {
      assertThat(ranges).as(name).isNotEmpty();
      for (int i = 0; i < ranges.length; i++) {
        assertThat(ranges[i]).hasSize(2);
        assertThat(ranges[i][0]).isBetween(0, ranges[i][1]);
        assertThat(ranges[i][1]).isLessThanOrEqualTo(Character.MAX_CODE_POINT);
        if (i > 0) {
          assertThat(ranges[i][0]).isGreaterThan(ranges[i - 1][1] + 1);
        }
      }
    });
  }

  private static int lookupCaseFold(int[][] table, int cp) {
    int lo = 0;
    int hi = table.length - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int[] entry = table[mid];
      if (cp < entry[0]) {
        hi = mid - 1;
      } else if (cp > entry[1]) {
        lo = mid + 1;
      } else {
        int delta = entry[2];
        if (delta == UnicodeTableGenerator.EVEN_ODD) {
          return (cp % 2 == 0) ? cp + 1 : cp - 1;
        }
        if (delta == UnicodeTableGenerator.ODD_EVEN) {
          return (cp % 2 == 1) ? cp + 1 : cp - 1;
        }
        return cp + delta;
      }
    }
    return cp;
  }
}

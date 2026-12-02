// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for {@link UnicodeTables}. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class UnicodeTablesTest {

  @Test
  void generatedTables_haveExpectedMetadata() {
    assertThat(UnicodeGeneratedTables.GENERATOR_ICU_VERSION).matches("\\d+\\.\\d+(\\.\\d+)?");
    assertThat(UnicodeGeneratedTables.UNICODE_DATA_VERSION).matches("\\d+\\.\\d+\\.\\d+");
  }

  @Test
  void generatedCategories_includeUnassignedCategory() {
    assertThat(UnicodeGeneratedTables.CATEGORIES).containsKey("Cn");
    assertThat(UnicodeTables.unicodeGroups()).containsKey("Cn");
  }

  @Test
  void generatedAssignedIsComplementOfUnassignedCategory() {
    int[][] assigned = UnicodeGeneratedTables.BINARY_PROPERTIES.get("Assigned");
    int[][] unassigned = UnicodeGeneratedTables.CATEGORIES.get("Cn");
    assertThat(assigned).isNotNull();
    assertThat(unassigned).isNotNull();
    List<String> differences = new ArrayList<>();
    int assignedIndex = 0;
    int unassignedIndex = 0;
    for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
      while (assignedIndex < assigned.length && assigned[assignedIndex][1] < cp) {
        assignedIndex++;
      }
      while (unassignedIndex < unassigned.length && unassigned[unassignedIndex][1] < cp) {
        unassignedIndex++;
      }
      boolean inAssigned = assignedIndex < assigned.length && assigned[assignedIndex][0] <= cp;
      boolean inUnassigned =
          unassignedIndex < unassigned.length && unassigned[unassignedIndex][0] <= cp;
      if (inAssigned == inUnassigned && differences.size() < 10) {
        differences.add(String.format("U+%04X", cp));
      }
    }
    // This invariant is independent of runtime Unicode data, so a broken Assigned table cannot
    // silently disable all JDK-derived canaries through their repertoire assumption.
    assertThat(differences).as("Assigned must be the complement of generated Cn").isEmpty();
  }

  @Test
  void generatedOtherCategoryIncludesUnassignedCategory() {
    int[][] cn = UnicodeGeneratedTables.CATEGORIES.get("Cn");
    int[][] c = UnicodeGeneratedTables.CATEGORIES.get("C");

    assertThat(cn).isNotNull();
    assertThat(c).isNotNull();
    for (int[] range : cn) {
      assertThat(rangeContainedIn(c, range))
          .as("Cn range U+%04X..U+%04X should be included in C", range[0], range[1])
          .isTrue();
    }
  }

  @Test
  void generatedUnassignedCategoryDoesNotOverlapAssignedLeafCategories() {
    int[][] cn = UnicodeGeneratedTables.CATEGORIES.get("Cn");

    assertThat(cn).isNotNull();
    for (Map.Entry<String, int[][]> entry : UnicodeGeneratedTables.CATEGORIES.entrySet()) {
      String name = entry.getKey();
      if (name.length() != 2 || name.equals("Cn")) {
        continue;
      }
      assertThat(overlaps(cn, entry.getValue()))
          .as("Cn should not overlap generated category %s", name)
          .isFalse();
    }
  }

  // --- Perl groups ---

  @Test
  void perlGroups_hasFiveEntries() {
    assertThat(UnicodeTables.PERL_GROUPS.size()).isEqualTo(5);
  }

  @Test
  void perlDigit_matchesZeroToNine() {
    int[][] ranges = UnicodeTables.PERL_GROUPS.get("\\d");
    assertThat(ranges).isNotNull();
    assertThat(ranges.length).isEqualTo(1);
    assertThat(ranges[0]).isEqualTo(new int[] {0x30, 0x39});
  }

  @Test
  void perlSpace_matchesWhitespace() {
    int[][] ranges = UnicodeTables.PERL_GROUPS.get("\\s");
    assertThat(ranges).isNotNull();
    assertThat(ranges.length >= 2).isTrue();
    // Should include tab (0x09), vertical tab (0x0B), and space (0x20).
    assertThat(containsCodePoint(ranges, 0x09)).isTrue();
    assertThat(containsCodePoint(ranges, 0x0B)).isTrue();
    assertThat(containsCodePoint(ranges, 0x20)).isTrue();
  }

  @Test
  void perlWord_matchesWordChars() {
    int[][] ranges = UnicodeTables.PERL_GROUPS.get("\\w");
    assertThat(ranges).isNotNull();
    assertThat(containsCodePoint(ranges, '0')).isTrue();
    assertThat(containsCodePoint(ranges, '9')).isTrue();
    assertThat(containsCodePoint(ranges, 'A')).isTrue();
    assertThat(containsCodePoint(ranges, 'Z')).isTrue();
    assertThat(containsCodePoint(ranges, '_')).isTrue();
    assertThat(containsCodePoint(ranges, 'a')).isTrue();
    assertThat(containsCodePoint(ranges, 'z')).isTrue();
  }

  // --- POSIX property groups ---

  @Test
  void posixPropertyGroups_hasThirteenEntries() {
    assertThat(UnicodeTables.POSIX_PROPERTY_GROUPS.size()).isEqualTo(13);
  }

  @Test
  void posixPropertyDigit_matchesZeroToNine() {
    int[][] ranges = UnicodeTables.POSIX_PROPERTY_GROUPS.get("Digit");
    assertThat(ranges).isNotNull();
    assertThat(ranges.length).isEqualTo(1);
    assertThat(ranges[0]).isEqualTo(new int[] {0x30, 0x39});
  }

  @Test
  void posixPropertyAscii_matchesFullRange() {
    int[][] ranges = UnicodeTables.POSIX_PROPERTY_GROUPS.get("ASCII");
    assertThat(ranges).isNotNull();
    assertThat(ranges.length).isEqualTo(1);
    assertThat(ranges[0]).isEqualTo(new int[] {0x00, 0x7F});
  }

  @Test
  void posixPropertyUpper_matchesUppercase() {
    int[][] ranges = UnicodeTables.POSIX_PROPERTY_GROUPS.get("Upper");
    assertThat(ranges).isNotNull();
    assertThat(ranges.length).isEqualTo(1);
    assertThat(ranges[0]).isEqualTo(new int[] {0x41, 0x5A});
  }

  // --- Case folding ---

  @Test
  void caseFold_isNonEmpty() {
    assertThat(UnicodeGeneratedTables.CaseFold.TABLE.length).isGreaterThan(300);
  }

  @Test
  void caseFold_firstEntryIsUppercaseAscii() {
    // A-Z folds to a-z by adding 32
    assertThat(UnicodeGeneratedTables.CaseFold.TABLE[0]).isEqualTo(new int[] {65, 90, 32});
  }

  @Test
  void caseFold_entriesHaveThreeElements() {
    for (int[] entry : UnicodeGeneratedTables.CaseFold.TABLE) {
      assertThat(entry.length).as("CaseFold entry should have {lo, hi, delta}").isEqualTo(3);
      assertThat(entry[0]).isBetween(0, entry[1]);
      assertThat(entry[1]).isLessThanOrEqualTo(Character.MAX_CODE_POINT);
    }
  }

  @Test
  void caseFold_rangesAreOrdered() {
    int[][] table = UnicodeGeneratedTables.CaseFold.TABLE;
    for (int i = 1; i < table.length; i++) {
      assertThat(table[i][0] > table[i - 1][1])
          .withFailMessage(
              "CaseFold ranges should be non-overlapping and ordered: entry "
                  + i
                  + " lo="
                  + table[i][0]
                  + " <= prev hi="
                  + table[i - 1][1])
          .isTrue();
    }
  }

  @Test
  void caseFold_extraLinksAreValidPairs() {
    assertThat(UnicodeGeneratedTables.CaseFold.EXTRA_LINKS).isNotEmpty();
    for (int[] link : UnicodeGeneratedTables.CaseFold.EXTRA_LINKS) {
      assertThat(link).hasSize(2);
      assertThat(link[0]).isBetween(0, Character.MAX_CODE_POINT);
      assertThat(link[1]).isBetween(0, Character.MAX_CODE_POINT);
      assertThat(link[0]).isLessThan(link[1]);
    }
  }

  // --- Unicode groups ---

  @Test
  void unicodeGroups_hasAllExpectedEntries() {
    // 7 major categories + subcategories + all JDK scripts (minus UNKNOWN).
    // The exact count depends on the JDK's Unicode version, so we check minimum bounds.
    assertThat(UnicodeTables.unicodeGroups().size())
        .as("UNICODE_GROUPS should have categories + scripts")
        .isGreaterThanOrEqualTo(199); // RE2's original count; JDK 25 has more
  }

  @Test
  void unicodeGroups_containsMajorScripts() {
    assertThat(UnicodeTables.unicodeGroups().get("Arabic")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Latin")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Greek")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Han")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Cyrillic")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Hiragana")).isNotNull();
    assertThat(UnicodeTables.unicodeGroups().get("Katakana")).isNotNull();
  }

  @Test
  void unicodeGroups_containsGeneralCategories() {
    // Major categories
    assertThat(UnicodeTables.unicodeGroups().get("L")).isNotNull(); // Letter
    assertThat(UnicodeTables.unicodeGroups().get("N")).isNotNull(); // Number
    assertThat(UnicodeTables.unicodeGroups().get("P")).isNotNull(); // Punctuation
    assertThat(UnicodeTables.unicodeGroups().get("S")).isNotNull(); // Symbol
    assertThat(UnicodeTables.unicodeGroups().get("Z")).isNotNull(); // Separator
    assertThat(UnicodeTables.unicodeGroups().get("C")).isNotNull(); // Other

    // Subcategories
    assertThat(UnicodeTables.unicodeGroups().get("Lu")).isNotNull(); // Uppercase Letter
    assertThat(UnicodeTables.unicodeGroups().get("Ll")).isNotNull(); // Lowercase Letter
    assertThat(UnicodeTables.unicodeGroups().get("Nd")).isNotNull(); // Decimal Digit
  }

  @Test
  void unicodeGroups_latinContainsAsciiLetters() {
    int[][] latin = UnicodeTables.unicodeGroups().get("Latin");
    assertThat(latin).isNotNull();
    assertThat(containsCodePoint(latin, 'A')).isTrue();
    assertThat(containsCodePoint(latin, 'Z')).isTrue();
    assertThat(containsCodePoint(latin, 'a')).isTrue();
    assertThat(containsCodePoint(latin, 'z')).isTrue();
  }

  @Test
  void unicodeGroups_rangesAreValid() {
    for (var entry : UnicodeTables.unicodeGroups().entrySet()) {
      for (int[] range : entry.getValue()) {
        assertThat(range.length)
            .withFailMessage("Range in " + entry.getKey() + " should have {lo, hi}")
            .isEqualTo(2);
        assertThat(range[0] <= range[1])
            .withFailMessage(
                "Range in " + entry.getKey() + ": lo=" + range[0] + " > hi=" + range[1])
            .isTrue();
        assertThat(range[0] >= 0)
            .withFailMessage("Range in " + entry.getKey() + ": lo=" + range[0] + " is negative")
            .isTrue();
        assertThat(range[1] <= 0x10FFFF)
            .withFailMessage(
                "Range in " + entry.getKey() + ": hi=" + range[1] + " exceeds max code point")
            .isTrue();
      }
    }
  }

  // --- Sentinel constants ---

  @Test
  void sentinelValues() {
    assertThat(UnicodeGeneratedTables.CaseFold.EVEN_ODD).isEqualTo(1);
    assertThat(UnicodeGeneratedTables.CaseFold.ODD_EVEN).isEqualTo(-1);
  }

  @Test
  void simpleFold_threeMemberOrbitWithUnitDeltas() {
    // U+01C4 (DZ) -> U+01C5 (Dz) -> U+01C6 (dz) -> U+01C4 exercises unit deltas encoded via
    // EVEN_ODD / ODD_EVEN sentinels on both even and odd code points.
    assertThat(Inst.simpleFold(0x01C4)).isEqualTo(0x01C5);
    assertThat(Inst.simpleFold(0x01C5)).isEqualTo(0x01C6);
    assertThat(Inst.simpleFold(0x01C6)).isEqualTo(0x01C4);
  }

  @Test
  void simpleFold_unicode18Additions() {
    // Unicode 18.0 adds U+1DF95 to the sharp-s orbit and new symmetric case pairs.
    assertThat(Inst.simpleFold(0x00DF)).isEqualTo(0x1E9E);
    assertThat(Inst.simpleFold(0x1E9E)).isEqualTo(0x1DF95);
    assertThat(Inst.simpleFold(0x1DF95)).isEqualTo(0x00DF);
    assertThat(Inst.simpleFold(0x0277)).isEqualTo(0xA7DD);
    assertThat(Inst.simpleFold(0xA7DD)).isEqualTo(0x0277);
    assertThat(Inst.simpleFold(0x1DF40)).isEqualTo(0x1DF41);
    assertThat(Inst.simpleFold(0x1DF41)).isEqualTo(0x1DF40);
  }

  @Test
  void hasUnicodeCaseVariant_coversSimpleFoldAndExtraLinks() {
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant('I')).isTrue();
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant('i')).isTrue();
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant(0x0130)).isTrue();
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant(0x0131)).isTrue();
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant(0x01C5)).isTrue();
    assertThat(UnicodeCaseFolding.hasUnicodeCaseVariant('0')).isFalse();
  }

  // --- simpleFold (ported from RE2/J UnicodeTest) ---

  @Test
  void simpleFold_asciiLettersCaseFold() {
    // Every lowercase ASCII letter should be in a fold orbit with its uppercase equivalent.
    for (int r = 'a'; r <= 'z'; r++) {
      int upper = r - ('a' - 'A');
      // Follow the fold orbit from lowercase to find uppercase.
      boolean found = false;
      int f = r;
      for (int i = 0; i < 5; i++) {
        f = Inst.simpleFold(f);
        if (f == upper) {
          found = true;
          break;
        }
      }
      assertThat(found)
          .as("simpleFold orbit of '%c' should include '%c'", (char) r, (char) upper)
          .isTrue();
    }
  }

  @Test
  void simpleFold_nonLetterIsIdentity() {
    // Non-letter code points should fold to themselves.
    assertThat(Inst.simpleFold('{')).isEqualTo('{');
    assertThat(Inst.simpleFold('/')).isEqualTo('/');
    assertThat(Inst.simpleFold('0')).isEqualTo('0');
  }

  @Test
  void simpleFold_unicodePairs() {
    // é (U+00E9) should fold to É (U+00C9) or vice versa.
    int e_acute_lower = 0x00E9; // é
    int e_acute_upper = 0x00C9; // É
    assertThat(Inst.simpleFold(e_acute_lower)).isEqualTo(e_acute_upper);
    assertThat(Inst.simpleFold(e_acute_upper)).isEqualTo(e_acute_lower);
  }

  @Test
  void simpleFold_kelvinSign() {
    // Kelvin sign (U+212A) is in the fold orbit with 'K' (U+004B) and 'k' (U+006B).
    int kelvin = 0x212A;
    int upper_k = 'K';
    int lower_k = 'k';
    // Follow the orbit starting from kelvin.
    int r = kelvin;
    boolean foundUpperK = false;
    boolean foundLowerK = false;
    for (int i = 0; i < 4; i++) {
      r = Inst.simpleFold(r);
      if (r == upper_k) {
        foundUpperK = true;
      }
      if (r == lower_k) {
        foundLowerK = true;
      }
    }
    assertThat(foundUpperK).as("Kelvin sign orbit should include 'K'").isTrue();
    assertThat(foundLowerK).as("Kelvin sign orbit should include 'k'").isTrue();
  }

  @Test
  void caseInsensitiveMatching_unicodePairs() {
    // Verify case-insensitive matching works for some interesting Unicode pairs.
    int flags = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    assertThat(Pattern.compile("é", flags).matcher("É").matches()).isTrue();
    assertThat(Pattern.compile("Ú", flags).matcher("ú").matches()).isTrue();
    assertThat(Pattern.compile("k", flags).matcher("\u212A").matches()).isTrue();
    assertThat(Pattern.compile("K", flags).matcher("\u212A").matches()).isTrue();
  }

  // --- Helper ---

  private static boolean containsCodePoint(int[][] ranges, int cp) {
    for (int[] range : ranges) {
      if (cp >= range[0] && cp <= range[1]) {
        return true;
      }
    }
    return false;
  }

  private static boolean rangeContainedIn(int[][] ranges, int[] target) {
    for (int[] range : ranges) {
      if (target[0] >= range[0] && target[1] <= range[1]) {
        return true;
      }
    }
    return false;
  }

  private static boolean overlaps(int[][] left, int[][] right) {
    int i = 0;
    int j = 0;
    while (i < left.length && j < right.length) {
      int[] a = left[i];
      int[] b = right[j];
      if (a[1] < b[0]) {
        i++;
      } else if (b[1] < a[0]) {
        j++;
      } else {
        return true;
      }
    }
    return false;
  }
}

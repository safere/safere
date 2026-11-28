// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;
import java.util.Map;

/**
 * Unicode character data tables for the SafeRE regular expression library.
 *
 * <p>This class contains Perl character classes, POSIX character classes, and provides access to
 * generated Unicode script, category, binary-property, and case-folding tables. Unicode tables are
 * generated from pinned ICU4J data and checked into the repository. ASCII Perl/POSIX classes are
 * static tables ported from RE2's {@code perl_groups.cc}.
 *
 * <p>Each character class is represented as an {@code int[][]} where each element is a {@code {lo,
 * hi}} pair representing an inclusive range of Unicode code points.
 */
// This class is package-private and all arrays are generated Unicode data tables used for
// performance-critical character class lookups. They are not exposed to external callers.
@SuppressWarnings("MutablePublicArray")
final class UnicodeTables {
  private UnicodeTables() {}

  // Perl character classes

  public static final int[][] PERL_DIGIT = {{0x30, 0x39}};

  public static final int[][] PERL_SPACE = {
    {0x09, 0x0D}, {0x20, 0x20},
  };

  public static final int[][] PERL_WORD = {
    {0x30, 0x39}, {0x41, 0x5A}, {0x5F, 0x5F}, {0x61, 0x7A},
  };

  // JDK horizontal whitespace (\h): [ \t\xA0\u1680\u180E\u2000-\u200A\u202F\u205F\u3000]
  public static final int[][] HORIZ_SPACE = {
    {0x09, 0x09},
    {0x20, 0x20},
    {0xA0, 0xA0},
    {0x1680, 0x1680},
    {0x180E, 0x180E},
    {0x2000, 0x200A},
    {0x202F, 0x202F},
    {0x205F, 0x205F},
    {0x3000, 0x3000},
  };

  // JDK vertical whitespace (\v): [\n\x0B\f\r\x85\u2028\u2029]
  public static final int[][] VERT_SPACE = {
    {0x0A, 0x0D}, {0x85, 0x85}, {0x2028, 0x2029},
  };

  public static final Map<String, int[][]> PERL_GROUPS =
      Map.of(
          "\\d", PERL_DIGIT,
          "\\s", PERL_SPACE,
          "\\w", PERL_WORD,
          "\\h", HORIZ_SPACE,
          "\\v", VERT_SPACE);

  // POSIX character classes

  public static final int[][] POSIX_ALNUM = {{0x30, 0x39}, {0x41, 0x5A}, {0x61, 0x7A}};
  public static final int[][] POSIX_ALPHA = {{0x41, 0x5A}, {0x61, 0x7A}};
  public static final int[][] POSIX_ASCII = {{0x00, 0x7F}};
  public static final int[][] POSIX_BLANK = {{0x09, 0x09}, {0x20, 0x20}};
  public static final int[][] POSIX_CNTRL = {{0x00, 0x1F}, {0x7F, 0x7F}};
  public static final int[][] POSIX_DIGIT = {{0x30, 0x39}};
  public static final int[][] POSIX_GRAPH = {{0x21, 0x7E}};
  public static final int[][] POSIX_LOWER = {{0x61, 0x7A}};
  public static final int[][] POSIX_PRINT = {{0x20, 0x7E}};
  public static final int[][] POSIX_PUNCT = {
    {0x21, 0x2F}, {0x3A, 0x40}, {0x5B, 0x60}, {0x7B, 0x7E}
  };
  public static final int[][] POSIX_SPACE = {{0x09, 0x0D}, {0x20, 0x20}};
  public static final int[][] POSIX_UPPER = {{0x41, 0x5A}};
  public static final int[][] POSIX_XDIGIT = {{0x30, 0x39}, {0x41, 0x46}, {0x61, 0x66}};

  /**
   * POSIX character class names for use with the {@code \p{...}} property syntax (e.g., {@code
   * \p{Lower}}). These are the 13 POSIX classes defined in the JDK's {@code
   * java.util.regex.Pattern} documentation. In the default (non-UNICODE_CHARACTER_CLASS) mode, they
   * match ASCII-only ranges.
   */
  public static final Map<String, int[][]> POSIX_PROPERTY_GROUPS =
      Map.ofEntries(
          Map.entry("Lower", POSIX_LOWER),
          Map.entry("Upper", POSIX_UPPER),
          Map.entry("ASCII", POSIX_ASCII),
          Map.entry("Alpha", POSIX_ALPHA),
          Map.entry("Digit", POSIX_DIGIT),
          Map.entry("Alnum", POSIX_ALNUM),
          Map.entry("Punct", POSIX_PUNCT),
          Map.entry("Graph", POSIX_GRAPH),
          Map.entry("Print", POSIX_PRINT),
          Map.entry("Blank", POSIX_BLANK),
          Map.entry("Cntrl", POSIX_CNTRL),
          Map.entry("XDigit", POSIX_XDIGIT),
          Map.entry("Space", POSIX_SPACE));

  private static final class UnicodePosixHolder {
    static final int[][] UNICODE_ALPHA = UnicodeProperties.lookupBinaryProperty("Alphabetic");
    static final int[][] UNICODE_DIGIT = UnicodeProperties.lookupBinaryProperty("Digit");
    static final int[][] UNICODE_ALNUM = mergeRangeTables(UNICODE_ALPHA, UNICODE_DIGIT);
    static final int[][] UNICODE_PUNCT = UnicodeProperties.lookupBinaryProperty("Punctuation");
    static final int[][] UNICODE_CNTRL = UnicodeProperties.lookupBinaryProperty("Control");
    // Blank: tab plus space separators.
    static final int[][] UNICODE_BLANK =
        mergeRangeTables(new int[][] {{'\t', '\t'}}, UnicodeProperties.lookupCategory("Zs"));
    static final int[][] UNICODE_XDIGIT =
        mergeRangeTables(UNICODE_DIGIT, UnicodeProperties.lookupBinaryProperty("Hex_Digit"));
    // Graph: assigned code points other than controls, surrogates, and white space, i.e. every
    // general category except Cc, Cs, Cn, Zs, Zl, and Zp.
    static final int[][] UNICODE_GRAPH =
        mergeRangeTables(
            UnicodeProperties.lookupCategory("L"),
            UnicodeProperties.lookupCategory("M"),
            UnicodeProperties.lookupCategory("N"),
            UnicodeProperties.lookupCategory("P"),
            UnicodeProperties.lookupCategory("S"),
            UnicodeProperties.lookupCategory("Cf"),
            UnicodeProperties.lookupCategory("Co"));
    // Print: Graph plus the blanks that aren't controls, which are the space separators.
    static final int[][] UNICODE_PRINT =
        mergeRangeTables(UNICODE_GRAPH, UnicodeProperties.lookupCategory("Zs"));

    static final Map<String, int[][]> UNICODE_POSIX_PROPERTY_GROUPS =
        Map.ofEntries(
            Map.entry("Lower", UnicodeProperties.lookupBinaryProperty("Lowercase")),
            Map.entry("Upper", UnicodeProperties.lookupBinaryProperty("Uppercase")),
            Map.entry("ASCII", POSIX_ASCII),
            Map.entry("Alpha", UNICODE_ALPHA),
            Map.entry("Digit", UNICODE_DIGIT),
            Map.entry("Alnum", UNICODE_ALNUM),
            Map.entry("Punct", UNICODE_PUNCT),
            Map.entry("Graph", UNICODE_GRAPH),
            Map.entry("Print", UNICODE_PRINT),
            Map.entry("Blank", UNICODE_BLANK),
            Map.entry("Cntrl", UNICODE_CNTRL),
            Map.entry("XDigit", UNICODE_XDIGIT),
            Map.entry("Space", unicodeSpace()));
  }

  static Map<String, int[][]> unicodePosixPropertyGroups() {
    return UnicodePosixHolder.UNICODE_POSIX_PROPERTY_GROUPS;
  }

  // Case folding sentinel values and generated simple case-fold table.
  // Referencing UnicodeGeneratedTables.CaseFold does not initialize UnicodeGeneratedTables.
  public static final int EVEN_ODD = UnicodeGeneratedTables.CaseFold.EVEN_ODD;
  public static final int ODD_EVEN = UnicodeGeneratedTables.CaseFold.ODD_EVEN;
  public static final int[][] CASE_FOLD = UnicodeGeneratedTables.CaseFold.TABLE;

  // Unicode script and category groups generated from pinned ICU4J data. See UnicodeGroups for
  // details.

  private static final class UnicodeGroupsHolder {
    static final Map<String, int[][]> GROUPS = UnicodeGroups.groups();
  }

  /** Returns the shared Unicode groups, loading them on first use. */
  public static Map<String, int[][]> unicodeGroups() {
    return UnicodeGroupsHolder.GROUPS;
  }

  // ---------------------------------------------------------------------------
  // Unicode Perl character classes (for UNICODE_CHARACTER_CLASS flag)
  // ---------------------------------------------------------------------------
  //
  // These define Unicode-aware \d, \s, \w for use when the UNICODE_CHARACTER_CLASS
  // flag is enabled. \h and \v are fixed JDK-defined sets, so they remain the same
  // as in PERL_GROUPS.

  /**
   * Unicode {@code \d}: Unicode category Nd (Number, Decimal Digit). JDK maps {@code \d} under
   * UNICODE_CHARACTER_CLASS to {@code \p{IsDigit}} which is the Nd general category.
   */
  public static int[][] unicodeDigit() {
    return unicodeGroups().get("Nd");
  }

  /**
   * Unicode {@code \s}: Unicode White_Space property. This includes ASCII whitespace plus Unicode
   * space separators (Zs), line/paragraph separators (Zl, Zp), and certain control characters.
   * Matches JDK's {@code \s} under UNICODE_CHARACTER_CLASS.
   *
   * <p>The generated binary property table is shared with {@code \p{IsWhite_Space}}. Its control
   * characters are HT, LF, VT, FF, CR, and NEL; FS, GS, RS, and US are excluded. A canary test
   * verifies consistency with the JDK.
   */
  public static int[][] unicodeSpace() {
    return UnicodeProperties.lookupBinaryProperty("White_Space");
  }

  /**
   * Unicode {@code \w}: Alphabetic + Mark + Digit + Letter_Number + Connector_Punctuation (Pc) +
   * Join_Control. JDK defines {@code \w} under UNICODE_CHARACTER_CLASS as {@code
   * [\p{Alpha}\p{gc=Mn}\p{gc=Me}\p{gc=Mc}\p{Digit}\p{gc=Pc}\p{IsJoin_Control}]}.
   *
   * <p>Built by merging the generated Alphabetic binary property, M (Mark), Nd (Decimal Number), Nl
   * (Letter Number), Pc (Connector Punctuation) tables, plus the two Join_Control characters
   * (U+200C, U+200D).
   */
  public static int[][] unicodeWord() {
    return UnicodePerlHolder.UNICODE_WORD;
  }

  /** The two Join_Control characters: U+200C (ZWNJ) and U+200D (ZWJ). */
  private static final int[][] JOIN_CONTROL = {{0x200C, 0x200D}};

  // Lazy holder for unicode Perl groups — merging range tables is non-trivial, so cache the result.
  private static final class UnicodePerlHolder {
    static final int[][] UNICODE_WORD =
        mergeRangeTables(
            UnicodeProperties.lookupBinaryProperty("Alphabetic"),
            unicodeGroups().get("M"),
            unicodeGroups().get("Nd"),
            unicodeGroups().get("Nl"),
            unicodeGroups().get("Pc"),
            JOIN_CONTROL);

    static final Map<String, int[][]> UNICODE_PERL_GROUPS =
        Map.of(
            "\\d", unicodeDigit(),
            "\\s", unicodeSpace(),
            "\\w", UNICODE_WORD,
            "\\h", HORIZ_SPACE,
            "\\v", VERT_SPACE);
  }

  /**
   * Map of Unicode-aware Perl shorthand classes, paralleling {@link #PERL_GROUPS}. Used when {@link
   * ParseFlags#UNICODE_CHAR_CLASS} is active.
   */
  public static Map<String, int[][]> unicodePerlGroups() {
    return UnicodePerlHolder.UNICODE_PERL_GROUPS;
  }

  /**
   * Merges multiple sorted range tables into a single sorted, non-overlapping range table. Each
   * input table is an array of {@code {lo, hi}} pairs sorted by lo. The output merges adjacent and
   * overlapping ranges.
   */
  static int[][] mergeRangeTables(int[][]... tables) {
    // Count total ranges.
    int total = 0;
    for (int[][] t : tables) {
      total += t.length;
    }
    // Collect all ranges.
    int[][] all = new int[total][];
    int idx = 0;
    for (int[][] t : tables) {
      System.arraycopy(t, 0, all, idx, t.length);
      idx += t.length;
    }
    // Sort by lo, then by hi.
    Arrays.sort(all, (a, b) -> a[0] != b[0] ? a[0] - b[0] : a[1] - b[1]);
    // Merge overlapping/adjacent ranges.
    int[][] merged = new int[total][];
    int count = 0;
    for (int[] range : all) {
      if (count > 0 && range[0] <= merged[count - 1][1] + 1) {
        // Extend existing range.
        merged[count - 1][1] = Math.max(merged[count - 1][1], range[1]);
      } else {
        merged[count++] = new int[] {range[0], range[1]};
      }
    }
    return Arrays.copyOf(merged, count);
  }
}

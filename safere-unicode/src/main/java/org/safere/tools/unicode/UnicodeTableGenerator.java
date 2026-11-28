// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.tools.unicode;

import com.ibm.icu.lang.CharacterProperties;
import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UCharacter.GraphemeClusterBreak;
import com.ibm.icu.lang.UCharacter.IndicConjunctBreak;
import com.ibm.icu.lang.UCharacter.UnicodeBlock;
import com.ibm.icu.lang.UCharacterCategory;
import com.ibm.icu.lang.UProperty;
import com.ibm.icu.lang.UScript;
import com.ibm.icu.text.UnicodeSet;
import com.ibm.icu.util.VersionInfo;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntPredicate;

/** Generates checked-in Unicode tables from ICU4J Unicode data. */
public final class UnicodeTableGenerator {
  private static final int MAX_CODE_POINT = Character.MAX_CODE_POINT;
  static final int EVEN_ODD = 1;
  static final int ODD_EVEN = -1;
  private static final String DEFAULT_OUTPUT =
      "safere/src/main/java/org/safere/UnicodeGeneratedTables.java";
  private static final Path DEFAULT_UNICODE_LICENSE =
      Path.of("safere/src/main/resources/META-INF/LICENSE-Unicode.txt");
  private static final String USAGE =
      """
      Usage: UnicodeTableGenerator [options] [output-file]

      Options:
        --unicode-license=FILE             Unicode license text (default: %s)
      """
          .formatted(DEFAULT_UNICODE_LICENSE);

  private record CategorySpec(String abbrev, int icuType) {}

  private record MajorCategorySpec(String name, List<Byte> icuTypes) {}

  private static final List<CategorySpec> LEAF_CATEGORIES =
      List.of(
          new CategorySpec("Cn", UCharacterCategory.UNASSIGNED),
          new CategorySpec("Lu", UCharacterCategory.UPPERCASE_LETTER),
          new CategorySpec("Ll", UCharacterCategory.LOWERCASE_LETTER),
          new CategorySpec("Lt", UCharacterCategory.TITLECASE_LETTER),
          new CategorySpec("Lm", UCharacterCategory.MODIFIER_LETTER),
          new CategorySpec("Lo", UCharacterCategory.OTHER_LETTER),
          new CategorySpec("Mn", UCharacterCategory.NON_SPACING_MARK),
          new CategorySpec("Me", UCharacterCategory.ENCLOSING_MARK),
          new CategorySpec("Mc", UCharacterCategory.COMBINING_SPACING_MARK),
          new CategorySpec("Nd", UCharacterCategory.DECIMAL_DIGIT_NUMBER),
          new CategorySpec("Nl", UCharacterCategory.LETTER_NUMBER),
          new CategorySpec("No", UCharacterCategory.OTHER_NUMBER),
          new CategorySpec("Zs", UCharacterCategory.SPACE_SEPARATOR),
          new CategorySpec("Zl", UCharacterCategory.LINE_SEPARATOR),
          new CategorySpec("Zp", UCharacterCategory.PARAGRAPH_SEPARATOR),
          new CategorySpec("Cc", UCharacterCategory.CONTROL),
          new CategorySpec("Cf", UCharacterCategory.FORMAT),
          new CategorySpec("Co", UCharacterCategory.PRIVATE_USE),
          new CategorySpec("Cs", UCharacterCategory.SURROGATE),
          new CategorySpec("Pd", UCharacterCategory.DASH_PUNCTUATION),
          new CategorySpec("Ps", UCharacterCategory.START_PUNCTUATION),
          new CategorySpec("Pe", UCharacterCategory.END_PUNCTUATION),
          new CategorySpec("Pc", UCharacterCategory.CONNECTOR_PUNCTUATION),
          new CategorySpec("Po", UCharacterCategory.OTHER_PUNCTUATION),
          new CategorySpec("Sm", UCharacterCategory.MATH_SYMBOL),
          new CategorySpec("Sc", UCharacterCategory.CURRENCY_SYMBOL),
          new CategorySpec("Sk", UCharacterCategory.MODIFIER_SYMBOL),
          new CategorySpec("So", UCharacterCategory.OTHER_SYMBOL),
          new CategorySpec("Pi", UCharacterCategory.INITIAL_PUNCTUATION),
          new CategorySpec("Pf", UCharacterCategory.FINAL_PUNCTUATION));

  private static final List<MajorCategorySpec> MAJOR_CATEGORIES =
      List.of(
          new MajorCategorySpec(
              "L",
              List.of(
                  UCharacterCategory.UPPERCASE_LETTER,
                  UCharacterCategory.LOWERCASE_LETTER,
                  UCharacterCategory.TITLECASE_LETTER,
                  UCharacterCategory.MODIFIER_LETTER,
                  UCharacterCategory.OTHER_LETTER)),
          new MajorCategorySpec(
              "M",
              List.of(
                  UCharacterCategory.NON_SPACING_MARK,
                  UCharacterCategory.ENCLOSING_MARK,
                  UCharacterCategory.COMBINING_SPACING_MARK)),
          new MajorCategorySpec(
              "N",
              List.of(
                  UCharacterCategory.DECIMAL_DIGIT_NUMBER,
                  UCharacterCategory.LETTER_NUMBER,
                  UCharacterCategory.OTHER_NUMBER)),
          new MajorCategorySpec(
              "P",
              List.of(
                  UCharacterCategory.CONNECTOR_PUNCTUATION,
                  UCharacterCategory.DASH_PUNCTUATION,
                  UCharacterCategory.START_PUNCTUATION,
                  UCharacterCategory.END_PUNCTUATION,
                  UCharacterCategory.OTHER_PUNCTUATION,
                  UCharacterCategory.INITIAL_PUNCTUATION,
                  UCharacterCategory.FINAL_PUNCTUATION)),
          new MajorCategorySpec(
              "S",
              List.of(
                  UCharacterCategory.MATH_SYMBOL,
                  UCharacterCategory.CURRENCY_SYMBOL,
                  UCharacterCategory.MODIFIER_SYMBOL,
                  UCharacterCategory.OTHER_SYMBOL)),
          new MajorCategorySpec(
              "Z",
              List.of(
                  UCharacterCategory.SPACE_SEPARATOR,
                  UCharacterCategory.LINE_SEPARATOR,
                  UCharacterCategory.PARAGRAPH_SEPARATOR)),
          new MajorCategorySpec(
              "C",
              List.of(
                  UCharacterCategory.UNASSIGNED,
                  UCharacterCategory.CONTROL,
                  UCharacterCategory.FORMAT,
                  UCharacterCategory.PRIVATE_USE,
                  UCharacterCategory.SURROGATE)));

  private UnicodeTableGenerator() {}

  public static void main(String[] args) throws IOException {
    Options options = Options.parse(args);
    GeneratedTables tables = buildTables(options);
    Path output = options.output().toAbsolutePath();
    Files.createDirectories(output.getParent());
    try (PrintWriter out =
        new PrintWriter(Files.newBufferedWriter(output, StandardCharsets.UTF_8))) {
      writeJava(out, tables);
    }
  }

  /** Command-line options for table generation. */
  record Options(Path output, Path unicodeLicense) {
    static Options parse(String... args) {
      Path output = null;
      Path unicodeLicense = null;
      for (String arg : args) {
        if (!arg.startsWith("--")) {
          if (output != null) {
            throw new IllegalArgumentException(USAGE);
          }
          output = Path.of(arg);
          continue;
        }
        int equals = arg.indexOf('=');
        if (equals < 0 || equals == arg.length() - 1) {
          throw new IllegalArgumentException(USAGE);
        }
        String value = arg.substring(equals + 1);
        unicodeLicense =
            switch (arg.substring(0, equals)) {
              case "--unicode-license" -> Path.of(value);
              default -> throw new IllegalArgumentException(USAGE);
            };
      }
      return new Options(
          output != null ? output : Path.of(DEFAULT_OUTPUT),
          unicodeLicense != null ? unicodeLicense : DEFAULT_UNICODE_LICENSE);
    }
  }

  private static GeneratedTables buildTables(Options options) throws IOException {
    int[][][] categoryTables = buildCategoryTables();
    Map<String, int[][]> categories = new LinkedHashMap<>();
    for (CategorySpec spec : LEAF_CATEGORIES) {
      if (categoryTables[spec.icuType()].length > 0) {
        categories.put(spec.abbrev(), categoryTables[spec.icuType()]);
      }
    }
    for (MajorCategorySpec spec : MAJOR_CATEGORIES) {
      categories.put(spec.name(), mergeSubcategories(categoryTables, spec.icuTypes()));
    }

    return new GeneratedTables(
        icuVersion(),
        unicodeDataVersion(),
        Files.readAllLines(options.unicodeLicense(), StandardCharsets.UTF_8),
        categories,
        buildScriptTables(),
        buildBlockTables(),
        buildBinaryPropertyTables(),
        buildGraphemeTables(),
        buildJavaClassTables(),
        List.of(buildCaseFoldTable()),
        List.of(buildExtraCaseLinks()));
  }

  private static String icuVersion() {
    VersionInfo version = VersionInfo.ICU_VERSION;
    if (version.getMilli() == 0) {
      return String.format(Locale.ROOT, "%d.%d", version.getMajor(), version.getMinor());
    }
    return String.format(
        Locale.ROOT, "%d.%d.%d", version.getMajor(), version.getMinor(), version.getMilli());
  }

  private static String unicodeDataVersion() {
    VersionInfo version = UCharacter.getUnicodeVersion();
    return String.format(
        Locale.ROOT, "%d.%d.%d", version.getMajor(), version.getMinor(), version.getMilli());
  }

  private static int[][][] buildCategoryTables() {
    RangeBuilder[] builders = new RangeBuilder[UCharacterCategory.CHAR_CATEGORY_COUNT];
    for (int i = 0; i < builders.length; i++) {
      builders[i] = new RangeBuilder();
    }

    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      int type = UCharacter.getType(cp);
      if (type >= 0 && type < builders.length) {
        builders[type].add(cp);
      }
    }

    int[][][] tables = new int[builders.length][][];
    for (int i = 0; i < builders.length; i++) {
      tables[i] = builders[i].build();
    }
    return tables;
  }

  private static Map<String, int[][]> buildScriptTables() {
    Map<String, RangeBuilder> builders = new TreeMap<>();
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      String name = UScript.getName(UScript.getScript(cp));
      builders.computeIfAbsent(name, unused -> new RangeBuilder()).add(cp);
    }

    Map<String, int[][]> tables = new LinkedHashMap<>();
    for (Map.Entry<String, RangeBuilder> entry : builders.entrySet()) {
      tables.put(entry.getKey(), entry.getValue().build());
    }
    return tables;
  }

  private static Map<String, int[][]> buildBlockTables() {
    Map<UnicodeBlock, RangeBuilder> builders = new LinkedHashMap<>();
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      UnicodeBlock block = UnicodeBlock.of(cp);
      if (block != null && !block.equals(UnicodeBlock.NO_BLOCK)) {
        builders.computeIfAbsent(block, unused -> new RangeBuilder()).add(cp);
      }
    }

    Map<String, int[][]> tables = new LinkedHashMap<>();
    List<UnicodeBlock> blocks = new ArrayList<>(builders.keySet());
    blocks.sort(Comparator.comparing(UnicodeTableGenerator::blockName));
    for (UnicodeBlock block : blocks) {
      tables.put(blockName(block), builders.get(block).build());
    }
    return tables;
  }

  private static Map<String, int[][]> buildBinaryPropertyTables() {
    Map<String, int[][]> tables = new LinkedHashMap<>();
    tables.put(
        "Alphabetic", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.ALPHABETIC)));
    tables.put(
        "Ideographic", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.IDEOGRAPHIC)));
    tables.put("Letter", buildRanges(UCharacter::isLetter));
    tables.put(
        "Lowercase", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.LOWERCASE)));
    tables.put(
        "Uppercase", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.UPPERCASE)));
    tables.put(
        "Titlecase",
        buildRanges(cp -> UCharacter.getType(cp) == UCharacterCategory.TITLECASE_LETTER));
    tables.put("Punctuation", buildRanges(UnicodeTableGenerator::isPunctuation));
    tables.put("Control", buildRanges(cp -> UCharacter.getType(cp) == UCharacterCategory.CONTROL));
    // Use Unicode data rather than Java's differing whitespace definition.
    tables.put(
        "White_Space", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.WHITE_SPACE)));
    tables.put(
        "Digit",
        buildRanges(cp -> UCharacter.getType(cp) == UCharacterCategory.DECIMAL_DIGIT_NUMBER));
    // JDK regex also accepts other decimal digits; preserve Unicode Hex_Digit.
    tables.put(
        "Hex_Digit", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.HEX_DIGIT)));
    tables.put("Join_Control", buildRanges(cp -> cp == 0x200C || cp == 0x200D));
    tables.put(
        "Noncharacter_Code_Point", buildRanges(UnicodeTableGenerator::isNoncharacterCodePoint));
    tables.put("Assigned", buildRanges(UCharacter::isDefined));
    tables.put("Emoji", toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EMOJI)));
    tables.put(
        "Emoji_Presentation",
        toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EMOJI_PRESENTATION)));
    tables.put(
        "Emoji_Modifier",
        toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EMOJI_MODIFIER)));
    tables.put(
        "Emoji_Modifier_Base",
        toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EMOJI_MODIFIER_BASE)));
    tables.put(
        "Emoji_Component",
        toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EMOJI_COMPONENT)));
    tables.put(
        "Extended_Pictographic",
        toRanges(CharacterProperties.getBinaryPropertySet(UProperty.EXTENDED_PICTOGRAPHIC)));
    return tables;
  }

  /**
   * Builds the {@code \p{java...}} classes that can't be composed from the general categories and
   * binary properties. The rest are composed at runtime in {@code JavaCharacterClasses}.
   */
  private static Map<String, int[][]> buildJavaClassTables() {
    Map<String, int[][]> tables = new LinkedHashMap<>();
    // Bidi_Mirrored isn't exposed as a binary property, since java.util.regex doesn't support it.
    tables.put("javaMirrored", buildRanges(UCharacter::isMirrored));
    // Keep identifier exceptions in the generated data too: their membership can change when
    // Unicode changes categories. Subtract the categories already included by the Java rules.
    UnicodeSet idStart = CharacterProperties.getBinaryPropertySet(UProperty.ID_START);
    UnicodeSet idContinue = CharacterProperties.getBinaryPropertySet(UProperty.ID_CONTINUE);
    tables.put(
        "javaUnicodeIdentifierStartExtra",
        buildRanges(cp ->
            idStart.contains(cp)
                && !UCharacter.isLetter(cp)
                && UCharacter.getType(cp) != UCharacterCategory.LETTER_NUMBER));
    tables.put(
        "javaUnicodeIdentifierPartExtra",
        buildRanges(cp ->
            idContinue.contains(cp)
                && !UCharacter.isLetterOrDigit(cp)
                && UCharacter.getType(cp) != UCharacterCategory.LETTER_NUMBER
                && UCharacter.getType(cp) != UCharacterCategory.CONNECTOR_PUNCTUATION
                && UCharacter.getType(cp) != UCharacterCategory.COMBINING_SPACING_MARK
                && UCharacter.getType(cp) != UCharacterCategory.NON_SPACING_MARK
                && !UCharacter.isIdentifierIgnorable(cp)));

    return tables;
  }

  static Map<String, int[][]> buildGraphemeTables() {
    Map<String, int[][]> tables = new LinkedHashMap<>();
    UnicodeSet control =
        new UnicodeSet()
            .applyIntPropertyValue(UProperty.GRAPHEME_CLUSTER_BREAK, GraphemeClusterBreak.CONTROL)
            .addAll(
                new UnicodeSet()
                    .applyIntPropertyValue(
                        UProperty.GRAPHEME_CLUSTER_BREAK, GraphemeClusterBreak.CR))
            .addAll(
                new UnicodeSet()
                    .applyIntPropertyValue(
                        UProperty.GRAPHEME_CLUSTER_BREAK, GraphemeClusterBreak.LF));
    tables.put("Control", toRanges(control));
    tables.put("Extend", graphemeBreakRanges(GraphemeClusterBreak.EXTEND));
    tables.put("Prepend", graphemeBreakRanges(GraphemeClusterBreak.PREPEND));
    tables.put("SpacingMark", graphemeBreakRanges(GraphemeClusterBreak.SPACING_MARK));
    tables.put("L", graphemeBreakRanges(GraphemeClusterBreak.L));
    tables.put("V", graphemeBreakRanges(GraphemeClusterBreak.V));
    tables.put("T", graphemeBreakRanges(GraphemeClusterBreak.T));
    tables.put("LV", graphemeBreakRanges(GraphemeClusterBreak.LV));
    tables.put("LVT", graphemeBreakRanges(GraphemeClusterBreak.LVT));
    tables.put("InCB_Linker", indicConjunctBreakRanges(IndicConjunctBreak.LINKER));
    tables.put("InCB_Consonant", indicConjunctBreakRanges(IndicConjunctBreak.CONSONANT));
    tables.put("InCB_Extend", indicConjunctBreakRanges(IndicConjunctBreak.EXTEND));
    return tables;
  }

  /**
   * Builds the RE2-style compressed Unicode default simple case-fold table ({@code {lo, hi,
   * delta}}) from ICU4J's default {@link UCharacter#foldCase(int, boolean)} equivalence orbits.
   */
  static int[][] buildCaseFoldTable() {
    int[] next = new int[MAX_CODE_POINT + 1];
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      next[cp] = cp;
    }
    for (List<Integer> orbit : buildSimpleFoldOrbits().values()) {
      if (orbit.size() < 2) {
        continue;
      }
      for (int i = 0; i < orbit.size(); i++) {
        next[orbit.get(i)] = orbit.get((i + 1) % orbit.size());
      }
    }

    List<int[]> entries = new ArrayList<>();
    int cp = 0;
    while (cp <= MAX_CODE_POINT) {
      if (next[cp] == cp) {
        cp++;
        continue;
      }
      int delta = next[cp] - cp;
      if (delta == 1 && cp + 1 <= MAX_CODE_POINT && next[cp + 1] == cp) {
        // Coalesce adjacent alternating 2-cycles into an EVEN_ODD or ODD_EVEN range.
        int sentinel = (cp % 2 == 0) ? EVEN_ODD : ODD_EVEN;
        int end = cp + 1;
        while (end + 2 <= MAX_CODE_POINT && next[end + 1] == end + 2 && next[end + 2] == end + 1) {
          end += 2;
        }
        entries.add(new int[] {cp, end, sentinel});
        cp = end + 1;
        continue;
      }
      if (delta == 1 || delta == -1) {
        // EVEN_ODD (+1) and ODD_EVEN (-1) occupy the +-1 delta slots, so encode isolated +-1 steps
        // with the sentinel whose parity rule produces the desired direction at this code point.
        int sentinel = ((delta == 1) == (cp % 2 == 0)) ? EVEN_ODD : ODD_EVEN;
        entries.add(new int[] {cp, cp, sentinel});
        cp++;
        continue;
      }
      int end = cp;
      while (end + 1 <= MAX_CODE_POINT
          && next[end + 1] != end + 1
          && next[end + 1] - (end + 1) == delta) {
        end++;
      }
      entries.add(new int[] {cp, end, delta});
      cp = end + 1;
    }

    int[][] table = entries.toArray(int[][]::new);
    verifyCaseFoldRoundTrip(table, next);
    return table;
  }

  /**
   * Builds the single-code-point upper/lower/title casing links that connect code points outside
   * the same Unicode default simple case-fold orbit (e.g., {@code I/i} with {@code U+0130} and
   * {@code U+0131}).
   */
  static int[][] buildExtraCaseLinks() {
    int[] orbitRoot = new int[MAX_CODE_POINT + 1];
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      orbitRoot[cp] = cp;
    }
    for (List<Integer> orbit : buildSimpleFoldOrbits().values()) {
      int rep = orbit.get(0);
      for (int cp : orbit) {
        orbitRoot[cp] = rep;
      }
    }

    Set<Long> seen = new TreeSet<>();
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      addExtraCaseLink(seen, orbitRoot, cp, UCharacter.toUpperCase(cp));
      addExtraCaseLink(seen, orbitRoot, cp, UCharacter.toLowerCase(cp));
      addExtraCaseLink(seen, orbitRoot, cp, UCharacter.toTitleCase(cp));
    }

    int[][] links = new int[seen.size()][];
    int i = 0;
    for (long packed : seen) {
      links[i++] = new int[] {(int) (packed >>> Integer.SIZE), (int) packed};
    }
    return links;
  }

  private static void addExtraCaseLink(Set<Long> seen, int[] orbitRoot, int cp, int target) {
    if (target != cp && orbitRoot[cp] != orbitRoot[target]) {
      int lo = Math.min(cp, target);
      int hi = Math.max(cp, target);
      seen.add(((long) lo << Integer.SIZE) | Integer.toUnsignedLong(hi));
    }
  }

  private static Map<Integer, List<Integer>> buildSimpleFoldOrbits() {
    Map<Integer, List<Integer>> orbits = new LinkedHashMap<>();
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      int folded = UCharacter.foldCase(cp, true);
      orbits.computeIfAbsent(folded, unused -> new ArrayList<>()).add(cp);
    }
    return orbits;
  }

  private static void verifyCaseFoldRoundTrip(int[][] table, int[] expectedNext) {
    int entryIndex = 0;
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      while (entryIndex < table.length && table[entryIndex][1] < cp) {
        entryIndex++;
      }
      int actual;
      if (entryIndex < table.length && table[entryIndex][0] <= cp) {
        int delta = table[entryIndex][2];
        if (delta == EVEN_ODD) {
          actual = (cp % 2 == 0) ? cp + 1 : cp - 1;
        } else if (delta == ODD_EVEN) {
          actual = (cp % 2 == 1) ? cp + 1 : cp - 1;
        } else {
          actual = cp + delta;
        }
      } else {
        actual = cp;
      }
      if (actual != expectedNext[cp]) {
        throw new IllegalStateException(
            String.format(
                Locale.ROOT,
                "Case-fold compression mismatch at U+%04X: expected U+%04X, got U+%04X",
                cp,
                expectedNext[cp],
                actual));
      }
    }
  }

  private static int[][] graphemeBreakRanges(int value) {
    return toRanges(
        new UnicodeSet().applyIntPropertyValue(UProperty.GRAPHEME_CLUSTER_BREAK, value));
  }

  // ICU's IndicConjunctBreak constants are declared in property-value order, and ICU's
  // PropNumbersTest checks that each ordinal equals the corresponding UProperty value.
  @SuppressWarnings("EnumOrdinal")
  private static int[][] indicConjunctBreakRanges(IndicConjunctBreak value) {
    return toRanges(
        new UnicodeSet().applyIntPropertyValue(UProperty.INDIC_CONJUNCT_BREAK, value.ordinal()));
  }

  private static int[][] toRanges(UnicodeSet set) {
    if (set.isEmpty()) {
      throw new IllegalStateException("Empty UnicodeSet for property");
    }
    List<int[]> ranges = new ArrayList<>();
    for (UnicodeSet.EntryRange range : set.ranges()) {
      ranges.add(new int[] {range.codepoint, range.codepointEnd});
    }
    return ranges.toArray(int[][]::new);
  }

  private static void writeJava(PrintWriter out, GeneratedTables tables) {
    String header =
        """
        // This file is part of a Java port of RE2 (https://github.com/google/re2).
        // Original RE2 code is Copyright (c) 2009 The RE2 Authors.
        // Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
        // Licensed under the BSD 3-Clause License (see LICENSE file).
        """;
    String declaration =
        String.format(
            Locale.ROOT,
            """

            // WARNING: This file is automatically generated. Do not edit by hand.
            // To regenerate, run:
            //   ./safere-unicode/generate-unicode-tables.sh

            package org.safere;

            import java.util.Collections;
            import java.util.LinkedHashMap;
            import java.util.Map;

            /** Checked-in Unicode tables generated from pinned ICU4J Unicode data. */
            final class UnicodeGeneratedTables {
              static final String GENERATOR_ICU_VERSION = "%s";
              static final String UNICODE_DATA_VERSION = "%s";
            """,
            tables.generatorIcuVersion(),
            tables.unicodeDataVersion());
    out.print(header);
    out.println("// Unicode data copyright and permission notice:");
    for (String line : tables.unicodeLicense()) {
      out.println(line.isEmpty() ? "//" : "// " + line);
    }
    out.println();
    out.println(declaration);
    out.println();

    writeCaseFoldHolder(out, tables.caseFold(), tables.extraCaseLinks());

    writeInlineMap(out, "CATEGORIES", tables.categories(), "category");
    writeInlineMap(out, "SCRIPTS", tables.scripts(), "script");
    writeInlineMap(out, "BLOCKS", tables.blocks(), "block");
    writeInlineMap(out, "BINARY_PROPERTIES", tables.binaryProperties(), "property");
    out.println(
        "  // Grapheme segmentation classes; internal only, not exposed as \\p{...} names.");
    writeInlineMap(out, "GRAPHEME_PROPERTIES", tables.graphemeProperties(), "grapheme");
    out.println(
        "  // java* classes that can't be composed from the tables above; internal only, looked up"
            + " by JavaCharacterClasses.");
    writeInlineMap(out, "JAVA_CHARACTER_CLASSES", tables.javaClasses(), "javaClass");

    String middle =
        """
          private UnicodeGeneratedTables() {}

          static Map<String, int[][]> unicodeGroups() {
            Map<String, int[][]> groups = new LinkedHashMap<>();
            groups.putAll(CATEGORIES);
            groups.putAll(SCRIPTS);
            return Collections.unmodifiableMap(groups);
          }
        """;
    out.println(middle);
    out.println();

    writeTableMethods(out, "category", tables.categories());
    writeTableMethods(out, "script", tables.scripts());
    writeTableMethods(out, "property", tables.binaryProperties());
    writeTableMethods(out, "grapheme", tables.graphemeProperties());
    writeTableMethods(out, "javaClass", tables.javaClasses());

    out.println("}");
  }

  private static void writeCaseFoldHolder(
      PrintWriter out, List<int[]> caseFold, List<int[]> extraCaseLinks) {
    out.println("  /**");
    out.println(
        "   * Case-folding tables in a separate holder class so case-insensitive patterns that do");
    out.println(
        "   * not use Unicode property escapes do not initialize {@link UnicodeGeneratedTables}.");
    out.println("   */");
    out.println("  static final class CaseFold {");
    out.println("    static final int EVEN_ODD = 1;");
    out.println("    static final int ODD_EVEN = -1;");
    out.println();
    out.println("    static final int[][] TABLE = initTable();");
    out.println();
    out.println(
        "    // Single-code-point upper/lower/title casing links outside default simple-fold"
            + " orbits.");
    out.println("    static final int[][] EXTRA_LINKS = {");
    for (int[] link : extraCaseLinks) {
      out.println(String.format(Locale.ROOT, "      {0x%x, 0x%x},", link[0], link[1]));
    }
    out.println("    };");
    out.println();
    out.println("    private CaseFold() {}");
    out.println();
    out.println("    private static int[][] initTable() {");
    out.println("      return new int[][] {");
    for (int[] entry : caseFold) {
      String delta =
          switch (entry[2]) {
            case EVEN_ODD -> "EVEN_ODD";
            case ODD_EVEN -> "ODD_EVEN";
            default -> Integer.toString(entry[2]);
          };
      out.println(
          String.format(Locale.ROOT, "        {0x%x, 0x%x, %s},", entry[0], entry[1], delta));
    }
    out.println("      };");
    out.println("    }");
    out.println("  }");
    out.println();
  }

  private static void writeInlineMap(
      PrintWriter out, String name, Map<String, int[][]> tables, String prefix) {
    out.println("  // Include explicit type arguments to ofEntries to avoid JDK-8221301");
    out.println(
        "  static final Map<String, int[][]> " + name + " = Map.<String, int[][]>ofEntries(");
    int count = 0;
    for (Map.Entry<String, int[][]> entry : tables.entrySet()) {
      String key = entry.getKey();
      String entryStr;
      if (prefix.equals("block")) {
        int[][] ranges = entry.getValue();
        entryStr =
            String.format(
                Locale.ROOT,
                "    Map.entry(\"%s\", new int[][] {{0x%x, 0x%x}})",
                key,
                ranges[0][0],
                ranges[0][1]);
      } else {
        entryStr = "    Map.entry(\"%s\", %s_%s())".formatted(key, prefix, safeIdentifier(key));
      }
      out.print(entryStr);
      if (++count < tables.size()) {
        out.println(",");
      } else {
        out.println();
      }
    }
    out.println("  );");
    out.println();
  }

  private static void writeTableMethods(
      PrintWriter out, String prefix, Map<String, int[][]> tables) {
    for (Map.Entry<String, int[][]> entry : tables.entrySet()) {
      String name = entry.getKey();
      int[][] ranges = entry.getValue();
      out.println("  private static int[][] %s_%s() {".formatted(prefix, safeIdentifier(name)));
      out.println("    return new int[][] {");
      for (int[] range : ranges) {
        out.println(String.format(Locale.ROOT, "      {0x%x, 0x%x},", range[0], range[1]));
      }
      out.println("    };");
      out.println("  }");
      out.println();
    }
  }

  private static String safeIdentifier(String name) {
    return name.replaceAll("[^a-zA-Z0-9_]", "_");
  }

  private static int[][] buildRanges(IntPredicate predicate) {
    RangeBuilder builder = new RangeBuilder();
    for (int cp = 0; cp <= MAX_CODE_POINT; cp++) {
      if (predicate.test(cp)) {
        builder.add(cp);
      }
    }
    return builder.build();
  }

  private static int[][] mergeSubcategories(int[][][] allTables, List<Byte> types) {
    List<int[]> ranges = new ArrayList<>();
    for (int type : types) {
      Collections.addAll(ranges, allTables[type]);
    }
    ranges.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
    RangeBuilder builder = new RangeBuilder();
    for (int[] range : ranges) {
      builder.addRange(range[0], range[1]);
    }
    return builder.build();
  }

  private static boolean isPunctuation(int cp) {
    int type = UCharacter.getType(cp);
    return type == UCharacterCategory.CONNECTOR_PUNCTUATION
        || type == UCharacterCategory.DASH_PUNCTUATION
        || type == UCharacterCategory.START_PUNCTUATION
        || type == UCharacterCategory.END_PUNCTUATION
        || type == UCharacterCategory.OTHER_PUNCTUATION
        || type == UCharacterCategory.INITIAL_PUNCTUATION
        || type == UCharacterCategory.FINAL_PUNCTUATION;
  }

  private static boolean isNoncharacterCodePoint(int cp) {
    return (cp >= 0xFDD0 && cp <= 0xFDEF)
        || ((cp & 0xFFFE) == 0xFFFE && cp <= Character.MAX_CODE_POINT);
  }

  private static String blockName(UnicodeBlock block) {
    if (block.equals(UnicodeBlock.CYRILLIC_SUPPLEMENT)) {
      // JDK's Character.UnicodeBlock retains the legacy Unicode 3.2 name CYRILLIC_SUPPLEMENTARY,
      // and UnicodeProperties.lookupBlock falls back to Character.UnicodeBlock.forName(name).
      return "Cyrillic_Supplementary";
    }
    return toTitleSnake(block.toString());
  }

  private static String toTitleSnake(String upperSnake) {
    StringBuilder result = new StringBuilder(upperSnake.length());
    for (String part : upperSnake.split("_", -1)) {
      if (!result.isEmpty()) {
        result.append('_');
      }
      result.append(Character.toUpperCase(part.charAt(0)));
      if (part.length() > 1) {
        result.append(part.substring(1).toLowerCase(Locale.ROOT));
      }
    }
    return result.toString();
  }

  private record GeneratedTables(
      String generatorIcuVersion,
      String unicodeDataVersion,
      List<String> unicodeLicense,
      Map<String, int[][]> categories,
      Map<String, int[][]> scripts,
      Map<String, int[][]> blocks,
      Map<String, int[][]> binaryProperties,
      Map<String, int[][]> graphemeProperties,
      Map<String, int[][]> javaClasses,
      List<int[]> caseFold,
      List<int[]> extraCaseLinks) {}

  private static final class RangeBuilder {
    private final List<int[]> ranges = new ArrayList<>();

    void add(int cp) {
      addRange(cp, cp);
    }

    void addRange(int lo, int hi) {
      if (!ranges.isEmpty()) {
        int[] last = ranges.get(ranges.size() - 1);
        if (lo <= last[1] + 1) {
          last[1] = Math.max(last[1], hi);
          return;
        }
      }
      ranges.add(new int[] {lo, hi});
    }

    int[][] build() {
      return ranges.toArray(new int[0][]);
    }
  }
}

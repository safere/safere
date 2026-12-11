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
import java.util.Arrays;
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
  private static final int VARINT_BASE = 45;
  private static final char FIRST_CHAR = '#';
  private static final char SKIPPED_CHAR = '\\';
  private static final int MAX_CLASSFILE_UTF8_BYTES = 65_535;
  private static final int STRING_CHUNK_LENGTH = 80;
  private static final Set<String> DERIVED_CATEGORIES =
      Set.of("L", "M", "N", "P", "S", "Z", "C", "Cn");
  private static final Set<String> DERIVED_BINARY_PROPERTIES =
      Set.of("Letter", "Titlecase", "Punctuation", "Control", "Digit", "Assigned");
  private static final String DERIVED_SCRIPT = "Unknown";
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
    verifyDerivedTables(tables);

    Map<String, int[][]> leafCategories = filterOut(tables.categories(), DERIVED_CATEGORIES);
    Map<String, int[][]> nonUnknownScripts = filterOut(tables.scripts(), Set.of(DERIVED_SCRIPT));
    Map<String, int[][]> storedBinaryProperties =
        filterOut(tables.binaryProperties(), DERIVED_BINARY_PROPERTIES);

    EncodedSection categorySection = encodeTableSection(leafCategories);
    EncodedSection scriptSection = encodeTableSection(nonUnknownScripts);
    EncodedSection blockSection = encodeBlockSection(tables.blocks());
    EncodedSection binarySection = encodeTableSection(storedBinaryProperties);
    EncodedSection graphemeSection = encodeTableSection(tables.graphemeProperties());
    EncodedSection javaClassSection = encodeTableSection(tables.javaClasses());
    String caseFoldData = encodeCaseFoldTable(tables.caseFold());

    verifyTableSectionRoundTrip("categories", leafCategories, categorySection);
    verifyTableSectionRoundTrip("scripts", nonUnknownScripts, scriptSection);
    verifyBlockSectionRoundTrip(tables.blocks(), blockSection);
    verifyTableSectionRoundTrip("binaryProperties", storedBinaryProperties, binarySection);
    verifyTableSectionRoundTrip("graphemeProperties", tables.graphemeProperties(), graphemeSection);
    verifyTableSectionRoundTrip("javaClasses", tables.javaClasses(), javaClassSection);
    verifyCaseFoldEncodingRoundTrip(tables.caseFold(), caseFoldData);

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

    writeCaseFoldHolder(out, caseFoldData, tables.extraCaseLinks());

    writeNamesConstant(out, "  ", "LEAF_CATEGORY_NAMES", categorySection.names());
    writeStringConstant(out, "  ", "LEAF_CATEGORY_DATA", categorySection.data());
    writeNamesConstant(out, "  ", "SCRIPT_NAMES", scriptSection.names());
    writeStringConstant(out, "  ", "SCRIPT_DATA", scriptSection.data());
    writeNamesConstant(out, "  ", "BLOCK_NAMES", blockSection.names());
    writeStringConstant(out, "  ", "BLOCK_DATA", blockSection.data());
    writeNamesConstant(out, "  ", "BINARY_PROPERTY_NAMES", binarySection.names());
    writeStringConstant(out, "  ", "BINARY_PROPERTY_DATA", binarySection.data());
    writeNamesConstant(out, "  ", "GRAPHEME_NAMES", graphemeSection.names());
    writeStringConstant(out, "  ", "GRAPHEME_DATA", graphemeSection.data());
    writeNamesConstant(out, "  ", "JAVA_CLASS_NAMES", javaClassSection.names());
    writeStringConstant(out, "  ", "JAVA_CLASS_DATA", javaClassSection.data());

    String body =
        """
          static final Map<String, int[][]> CATEGORIES;
          static final Map<String, int[][]> SCRIPTS = initScripts();
          static final Map<String, int[][]> BLOCKS =
              UnicodeTableDecoder.decodeBlockMap(BLOCK_NAMES, BLOCK_DATA);
          static final Map<String, int[][]> BINARY_PROPERTIES;
          // Grapheme segmentation classes; internal only, not exposed as \\p{...} names.
          static final Map<String, int[][]> GRAPHEME_PROPERTIES =
              Map.copyOf(UnicodeTableDecoder.decodeTableMap(GRAPHEME_NAMES, GRAPHEME_DATA));
          // java* classes that can't be composed from the tables above; internal only, looked up
          // by JavaCharacterClasses.
          static final Map<String, int[][]> JAVA_CHARACTER_CLASSES =
              Map.copyOf(UnicodeTableDecoder.decodeTableMap(JAVA_CLASS_NAMES, JAVA_CLASS_DATA));

          static {
            Map<String, int[][]> categories =
                UnicodeTableDecoder.decodeTableMap(LEAF_CATEGORY_NAMES, LEAF_CATEGORY_DATA);
            int[][] letter =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Lu"),
                    categories.get("Ll"),
                    categories.get("Lt"),
                    categories.get("Lm"),
                    categories.get("Lo"));
            int[][] mark =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Mn"), categories.get("Me"), categories.get("Mc"));
            int[][] number =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Nd"), categories.get("Nl"), categories.get("No"));
            int[][] punctuation =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Pc"),
                    categories.get("Pd"),
                    categories.get("Ps"),
                    categories.get("Pe"),
                    categories.get("Po"),
                    categories.get("Pi"),
                    categories.get("Pf"));
            int[][] symbol =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Sm"),
                    categories.get("Sc"),
                    categories.get("Sk"),
                    categories.get("So"));
            int[][] separator =
                UnicodeTableDecoder.mergeRanges(
                    categories.get("Zs"), categories.get("Zl"), categories.get("Zp"));
            int[][] cc = categories.get("Cc");
            int[][] cf = categories.get("Cf");
            int[][] co = categories.get("Co");
            int[][] cs = categories.get("Cs");
            int[][] assigned =
                UnicodeTableDecoder.mergeRanges(
                    letter, mark, number, punctuation, symbol, separator, cc, cf, co, cs);
            int[][] unassigned = UnicodeTableDecoder.complement(assigned);
            int[][] other = UnicodeTableDecoder.mergeRanges(unassigned, cc, cf, co, cs);
            categories.put("L", letter);
            categories.put("M", mark);
            categories.put("N", number);
            categories.put("P", punctuation);
            categories.put("S", symbol);
            categories.put("Z", separator);
            categories.put("Cn", unassigned);
            categories.put("C", other);
            CATEGORIES = Map.copyOf(categories);

            Map<String, int[][]> binaryProperties =
                UnicodeTableDecoder.decodeTableMap(BINARY_PROPERTY_NAMES, BINARY_PROPERTY_DATA);
            binaryProperties.put("Letter", letter);
            binaryProperties.put("Titlecase", categories.get("Lt"));
            binaryProperties.put("Punctuation", punctuation);
            binaryProperties.put("Control", cc);
            binaryProperties.put("Digit", categories.get("Nd"));
            binaryProperties.put("Assigned", assigned);
            BINARY_PROPERTIES = Map.copyOf(binaryProperties);
          }

          private UnicodeGeneratedTables() {}

          private static Map<String, int[][]> initScripts() {
            Map<String, int[][]> scripts =
                UnicodeTableDecoder.decodeTableMap(SCRIPT_NAMES, SCRIPT_DATA);
            int[][] known = UnicodeTableDecoder.mergeRanges(scripts.values().toArray(new int[0][][]));
            scripts.put("Unknown", UnicodeTableDecoder.complement(known));
            return Map.copyOf(scripts);
          }

          static Map<String, int[][]> unicodeGroups() {
            Map<String, int[][]> groups = new LinkedHashMap<>();
            groups.putAll(CATEGORIES);
            groups.putAll(SCRIPTS);
            return Collections.unmodifiableMap(groups);
          }
        """;
    out.println(body);
    out.println("}");
  }

  private static void writeCaseFoldHolder(
      PrintWriter out, String caseFoldData, List<int[]> extraCaseLinks) {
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
    writeStringConstant(out, "    ", "TABLE_DATA", caseFoldData);
    out.println(
        "    static final int[][] TABLE = UnicodeTableDecoder.decodeCaseFoldTable(TABLE_DATA);");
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
    out.println("  }");
    out.println();
  }

  private static void verifyDerivedTables(GeneratedTables tables) {
    Map<String, int[][]> categories = tables.categories();
    for (CategorySpec spec : LEAF_CATEGORIES) {
      if (!categories.containsKey(spec.abbrev())) {
        throw new IllegalStateException("Missing leaf category: " + spec.abbrev());
      }
    }
    int[][] letter =
        mergeTables(
            categories.get("Lu"),
            categories.get("Ll"),
            categories.get("Lt"),
            categories.get("Lm"),
            categories.get("Lo"));
    int[][] mark = mergeTables(categories.get("Mn"), categories.get("Me"), categories.get("Mc"));
    int[][] number = mergeTables(categories.get("Nd"), categories.get("Nl"), categories.get("No"));
    int[][] punctuation =
        mergeTables(
            categories.get("Pc"),
            categories.get("Pd"),
            categories.get("Ps"),
            categories.get("Pe"),
            categories.get("Po"),
            categories.get("Pi"),
            categories.get("Pf"));
    int[][] symbol =
        mergeTables(
            categories.get("Sm"), categories.get("Sc"), categories.get("Sk"), categories.get("So"));
    int[][] separator =
        mergeTables(categories.get("Zs"), categories.get("Zl"), categories.get("Zp"));
    assertRangesEqual("CATEGORIES.L", categories.get("L"), letter);
    assertRangesEqual("CATEGORIES.M", categories.get("M"), mark);
    assertRangesEqual("CATEGORIES.N", categories.get("N"), number);
    assertRangesEqual("CATEGORIES.P", categories.get("P"), punctuation);
    assertRangesEqual("CATEGORIES.S", categories.get("S"), symbol);
    assertRangesEqual("CATEGORIES.Z", categories.get("Z"), separator);

    int[][] assigned =
        mergeTables(
            letter,
            mark,
            number,
            punctuation,
            symbol,
            separator,
            categories.get("Cc"),
            categories.get("Cf"),
            categories.get("Co"),
            categories.get("Cs"));
    int[][] unassigned = complementRanges(assigned);
    assertRangesEqual("CATEGORIES.Cn", categories.get("Cn"), unassigned);
    assertRangesEqual(
        "CATEGORIES.C",
        categories.get("C"),
        mergeTables(
            unassigned,
            categories.get("Cc"),
            categories.get("Cf"),
            categories.get("Co"),
            categories.get("Cs")));
    assertRangesEqual(
        "BINARY_PROPERTIES.Assigned", tables.binaryProperties().get("Assigned"), assigned);
    assertRangesEqual("BINARY_PROPERTIES.Letter", tables.binaryProperties().get("Letter"), letter);
    assertRangesEqual(
        "BINARY_PROPERTIES.Titlecase",
        tables.binaryProperties().get("Titlecase"),
        categories.get("Lt"));
    assertRangesEqual(
        "BINARY_PROPERTIES.Punctuation", tables.binaryProperties().get("Punctuation"), punctuation);
    assertRangesEqual(
        "BINARY_PROPERTIES.Control",
        tables.binaryProperties().get("Control"),
        categories.get("Cc"));
    assertRangesEqual(
        "BINARY_PROPERTIES.Digit", tables.binaryProperties().get("Digit"), categories.get("Nd"));

    Map<String, int[][]> nonUnknownScripts = filterOut(tables.scripts(), Set.of(DERIVED_SCRIPT));
    int[][] knownScripts = mergeTables(nonUnknownScripts.values().toArray(new int[0][][]));
    assertRangesEqual(
        "SCRIPTS.Unknown", tables.scripts().get(DERIVED_SCRIPT), complementRanges(knownScripts));
  }

  private static Map<String, int[][]> filterOut(Map<String, int[][]> source, Set<String> excluded) {
    Map<String, int[][]> filtered = new LinkedHashMap<>();
    for (Map.Entry<String, int[][]> entry : source.entrySet()) {
      if (!excluded.contains(entry.getKey())) {
        filtered.put(entry.getKey(), entry.getValue());
      }
    }
    return filtered;
  }

  private record EncodedSection(String names, String data) {}

  private static EncodedSection encodeTableSection(Map<String, int[][]> tables) {
    StringBuilder names = new StringBuilder();
    StringBuilder data = new StringBuilder();
    boolean first = true;
    for (Map.Entry<String, int[][]> entry : tables.entrySet()) {
      if (!first) {
        names.append(',');
      }
      first = false;
      String name = entry.getKey();
      if (name.indexOf(',') >= 0) {
        throw new IllegalStateException("Table name contains comma: " + name);
      }
      names.append(name);
      encodeRangeTable(data, entry.getValue());
    }
    checkClassfileUtf8Limit("names", names.toString());
    checkClassfileUtf8Limit("data", data.toString());
    return new EncodedSection(names.toString(), data.toString());
  }

  private static EncodedSection encodeBlockSection(Map<String, int[][]> blocks) {
    List<Map.Entry<String, int[][]>> sorted = new ArrayList<>(blocks.entrySet());
    sorted.sort(Comparator.comparingInt(entry -> entry.getValue()[0][0]));
    StringBuilder names = new StringBuilder();
    StringBuilder data = new StringBuilder();
    int prevHi = -1;
    for (int i = 0; i < sorted.size(); i++) {
      Map.Entry<String, int[][]> entry = sorted.get(i);
      int[][] ranges = entry.getValue();
      if (ranges.length != 1) {
        throw new IllegalStateException("Expected single range for block " + entry.getKey());
      }
      if (i > 0) {
        names.append(',');
      }
      if (entry.getKey().indexOf(',') >= 0) {
        throw new IllegalStateException("Block name contains comma: " + entry.getKey());
      }
      names.append(entry.getKey());
      int lo = ranges[0][0];
      int hi = ranges[0][1];
      int gap = prevHi < 0 ? lo : lo - prevHi - 1;
      if (gap < 0) {
        throw new IllegalStateException("Overlapping blocks at " + entry.getKey());
      }
      writeVarInt(data, gap);
      writeVarInt(data, hi - lo);
      prevHi = hi;
    }
    checkClassfileUtf8Limit("block names", names.toString());
    checkClassfileUtf8Limit("block data", data.toString());
    return new EncodedSection(names.toString(), data.toString());
  }

  static String encodeRangeTable(int[][] ranges) {
    StringBuilder sb = new StringBuilder();
    encodeRangeTable(sb, ranges);
    return sb.toString();
  }

  private static void encodeRangeTable(StringBuilder out, int[][] ranges) {
    writeVarInt(out, ranges.length);
    if (ranges.length == 0) {
      return;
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
        if (gap <= 0) {
          throw new IllegalStateException(
              String.format(Locale.ROOT, "Non-separated ranges at U+%04X..U+%04X", lo, hi));
        }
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
  }

  static String encodeCaseFoldTable(List<int[]> caseFold) {
    StringBuilder out = new StringBuilder();
    writeVarInt(out, caseFold.size());
    int prevHi = -1;
    for (int[] entry : caseFold) {
      int lo = entry[0];
      int hi = entry[1];
      int delta = entry[2];
      int gap = prevHi < 0 ? lo : lo - prevHi - 1;
      int len = hi - lo;
      if (gap < 0 || len < 0) {
        throw new IllegalStateException(
            String.format(Locale.ROOT, "Invalid CaseFold range U+%04X..U+%04X", lo, hi));
      }
      writeVarInt(out, (gap << 1) | (len == 0 ? 0 : 1));
      if (len > 0) {
        writeVarInt(out, len - 1);
      }
      int zigzag = (delta << 1) ^ (delta >> 31);
      writeVarInt(out, zigzag);
      prevHi = hi;
    }
    String encoded = out.toString();
    checkClassfileUtf8Limit("CaseFold data", encoded);
    return encoded;
  }

  private static void writeVarInt(StringBuilder out, int value) {
    if (value < 0) {
      throw new IllegalArgumentException("Negative varint value: " + value);
    }
    int[] digits = new int[6];
    int count = 0;
    int remaining = value;
    do {
      digits[count++] = remaining % VARINT_BASE;
      remaining /= VARINT_BASE;
    } while (remaining > 0);
    for (int i = count - 1; i > 0; i--) {
      out.append(encodeDigit(VARINT_BASE + digits[i]));
    }
    out.append(encodeDigit(digits[0]));
  }

  private static char encodeDigit(int digit) {
    char c = (char) (FIRST_CHAR + digit);
    return c >= SKIPPED_CHAR ? (char) (c + 1) : c;
  }

  private static void writeNamesConstant(
      PrintWriter out, String indent, String name, String value) {
    out.println(indent + "private static final String " + name + " =");
    if (value.isEmpty()) {
      out.println(indent + "    \"\";");
      out.println();
      return;
    }
    int pos = 0;
    while (pos < value.length()) {
      int targetEnd = Math.min(pos + STRING_CHUNK_LENGTH, value.length());
      int end;
      if (targetEnd == value.length()) {
        end = targetEnd;
      } else {
        int lastComma = value.lastIndexOf(',', targetEnd - 1);
        if (lastComma >= pos) {
          end = lastComma + 1;
        } else {
          int nextComma = value.indexOf(',', targetEnd);
          end = nextComma < 0 ? value.length() : nextComma + 1;
        }
      }
      String chunk = value.substring(pos, end);
      boolean last = end == value.length();
      out.println(indent + "    \"" + escapeJavaString(chunk) + "\"" + (last ? ";" : " +"));
      pos = end;
    }
    out.println();
  }

  private static void writeStringConstant(
      PrintWriter out, String indent, String name, String value) {
    out.println(indent + "private static final String " + name + " =");
    int pos = 0;
    while (pos < value.length()) {
      int end = Math.min(pos + STRING_CHUNK_LENGTH, value.length());
      String chunk = value.substring(pos, end);
      String escaped = escapeJavaString(chunk);
      boolean last = end == value.length();
      out.println(indent + "    \"" + escaped + "\"" + (last ? ";" : " +"));
      pos = end;
    }
    if (value.isEmpty()) {
      out.println(indent + "    \"\";");
    }
    out.println();
  }

  private static String escapeJavaString(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '\n' -> sb.append("\\n");
        case '\\' -> sb.append("\\\\");
        case '"' -> sb.append("\\\"");
        default -> sb.append(c);
      }
    }
    return sb.toString();
  }

  private static void checkClassfileUtf8Limit(String label, String value) {
    // Names and encoded data are strictly printable ASCII (no NUL or non-ASCII), so standard UTF-8
    // byte length equals JVM Modified UTF-8 byte length.
    int utf8Bytes = value.getBytes(StandardCharsets.UTF_8).length;
    if (utf8Bytes > MAX_CLASSFILE_UTF8_BYTES) {
      throw new IllegalStateException(
          String.format(
              Locale.ROOT,
              "Encoded %s exceeds JVM CONSTANT_Utf8 limit: %d > %d bytes",
              label,
              utf8Bytes,
              MAX_CLASSFILE_UTF8_BYTES));
    }
  }

  private static void verifyTableSectionRoundTrip(
      String sectionName, Map<String, int[][]> expected, EncodedSection section) {
    String[] names = section.names().isEmpty() ? new String[0] : section.names().split(",", -1);
    if (names.length != expected.size()) {
      throw new IllegalStateException(
          String.format(
              Locale.ROOT,
              "Encoded section %s name count mismatch: expected %d, got %d",
              sectionName,
              expected.size(),
              names.length));
    }
    int[] pos = {0};
    for (String name : names) {
      int[][] actual = decodeRangeTableForVerification(section.data(), pos);
      assertRangesEqual(sectionName + "." + name, expected.get(name), actual);
    }
    if (pos[0] != section.data().length()) {
      throw new IllegalStateException(
          String.format(
              Locale.ROOT,
              "Trailing data in encoded section %s: pos=%d, len=%d",
              sectionName,
              pos[0],
              section.data().length()));
    }
  }

  private static void verifyBlockSectionRoundTrip(
      Map<String, int[][]> expected, EncodedSection section) {
    String[] names = section.names().isEmpty() ? new String[0] : section.names().split(",", -1);
    if (names.length != expected.size()) {
      throw new IllegalStateException(
          String.format(
              Locale.ROOT,
              "Encoded block count mismatch: expected %d, got %d",
              expected.size(),
              names.length));
    }
    int[] pos = {0};
    int prevHi = -1;
    for (String name : names) {
      int gap = readVarIntForVerification(section.data(), pos);
      int len = readVarIntForVerification(section.data(), pos);
      int lo = prevHi < 0 ? gap : prevHi + 1 + gap;
      int hi = lo + len;
      assertRangesEqual("BLOCKS." + name, expected.get(name), new int[][] {{lo, hi}});
      prevHi = hi;
    }
    if (pos[0] != section.data().length()) {
      throw new IllegalStateException("Trailing data in encoded block section");
    }
  }

  private static void verifyCaseFoldEncodingRoundTrip(List<int[]> expected, String encoded) {
    int[] pos = {0};
    int count = readVarIntForVerification(encoded, pos);
    int[][] actual = new int[count][];
    int prevHi = -1;
    for (int i = 0; i < count; i++) {
      int code = readVarIntForVerification(encoded, pos);
      int gap = code >>> 1;
      int len = (code & 1) == 0 ? 0 : readVarIntForVerification(encoded, pos) + 1;
      int zigzag = readVarIntForVerification(encoded, pos);
      int delta = (zigzag >>> 1) ^ -(zigzag & 1);
      int lo = prevHi < 0 ? gap : prevHi + 1 + gap;
      int hi = lo + len;
      actual[i] = new int[] {lo, hi, delta};
      prevHi = hi;
    }
    if (pos[0] != encoded.length()) {
      throw new IllegalStateException("Trailing data in encoded CaseFold table");
    }
    assertRangesEqual("CaseFold.TABLE", expected.toArray(new int[0][]), actual);
  }

  private static int[][] decodeRangeTableForVerification(String data, int[] pos) {
    int count = readVarIntForVerification(data, pos);
    if (count == 0) {
      return new int[0][];
    }
    int[][] ranges = new int[count][];
    int firstCode = readVarIntForVerification(data, pos);
    int firstLo = firstCode >>> 1;
    int firstLen = (firstCode & 1) == 0 ? 0 : readVarIntForVerification(data, pos) + 1;
    int prevHi = firstLo + firstLen;
    ranges[0] = new int[] {firstLo, prevHi};
    int prevGap = 0;
    int prevLen = firstLen;
    int index = 1;
    while (index < count) {
      int code = readVarIntForVerification(data, pos);
      if (code == 0) {
        int repeat = readVarIntForVerification(data, pos);
        for (int r = 0; r < repeat; r++) {
          int lo = prevHi + 1 + prevGap;
          int hi = lo + prevLen;
          ranges[index++] = new int[] {lo, hi};
          prevHi = hi;
        }
      } else {
        int adjusted = code - 1;
        int gap = (adjusted >>> 1) + 1;
        int len = (adjusted & 1) == 0 ? 0 : readVarIntForVerification(data, pos) + 1;
        int lo = prevHi + 1 + gap;
        int hi = lo + len;
        ranges[index++] = new int[] {lo, hi};
        prevHi = hi;
        prevGap = gap;
        prevLen = len;
      }
    }
    return ranges;
  }

  private static int readVarIntForVerification(String data, int[] pos) {
    int value = 0;
    while (true) {
      char c = data.charAt(pos[0]++);
      int digit = c - FIRST_CHAR - (c > SKIPPED_CHAR ? 1 : 0);
      if (digit < VARINT_BASE) {
        return value * VARINT_BASE + digit;
      }
      value = value * VARINT_BASE + (digit - VARINT_BASE);
    }
  }

  private static int[][] mergeTables(int[][]... tables) {
    List<int[]> ranges = new ArrayList<>();
    for (int[][] table : tables) {
      Collections.addAll(ranges, table);
    }
    ranges.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
    RangeBuilder builder = new RangeBuilder();
    for (int[] range : ranges) {
      builder.addRange(range[0], range[1]);
    }
    return builder.build();
  }

  private static int[][] complementRanges(int[][] ranges) {
    RangeBuilder builder = new RangeBuilder();
    int current = 0;
    for (int[] range : ranges) {
      if (current < range[0]) {
        builder.addRange(current, range[0] - 1);
      }
      current = range[1] + 1;
    }
    if (current <= MAX_CODE_POINT) {
      builder.addRange(current, MAX_CODE_POINT);
    }
    return builder.build();
  }

  private static void assertRangesEqual(String name, int[][] expected, int[][] actual) {
    if (!Arrays.deepEquals(expected, actual)) {
      int minLen = Math.min(expected.length, actual.length);
      int firstDiff = minLen;
      for (int i = 0; i < minLen; i++) {
        if (!Arrays.equals(expected[i], actual[i])) {
          firstDiff = i;
          break;
        }
      }
      throw new IllegalStateException(
          String.format(
              Locale.ROOT,
              "Table %s mismatch at index %d: expected %d ranges, got %d",
              name,
              firstDiff,
              expected.length,
              actual.length));
    }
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

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Expands parsed character-class atoms according to SafeRE's regex flags and Unicode property
 * semantics.
 */
final class CharClassExpander {
  private CharClassExpander() {}

  enum CaseFoldPolicy {
    NONE,
    ASCII_POSIX,
    UNICODE_CASED_LETTER_CATEGORY,
    JAVA_CASED_PROPERTY
  }

  private static final Group LATIN1 = new Group(new int[][] {{0, 0xff}}, CaseFoldPolicy.NONE);
  private static final Group ALL =
      new Group(new int[][] {{0, Utils.MAX_RUNE}}, CaseFoldPolicy.NONE);

  static final class Group {
    private final int[][] table;
    private final CaseFoldPolicy caseFoldPolicy;

    Group(int[][] table, CaseFoldPolicy caseFoldPolicy) {
      this.table = table;
      this.caseFoldPolicy = caseFoldPolicy;
    }

    // The JDK uses BMP predicates for ASCII POSIX classes and Latin-1, even under (?U).
    boolean usesBmpPropertyPredicate() {
      return this == LATIN1 || caseFoldPolicy == CaseFoldPolicy.ASCII_POSIX;
    }

    int[][] table() {
      return table;
    }

    CaseFoldPolicy caseFoldPolicy() {
      return caseFoldPolicy;
    }
  }

  static Group lookupPerlGroup(String name, boolean unicodeCharacterClass) {
    int[][] table =
        unicodeCharacterClass
            ? UnicodeTables.unicodePerlGroups().get(name)
            : UnicodeTables.PERL_GROUPS.get(name);
    return table == null ? null : new Group(table, CaseFoldPolicy.NONE);
  }

  static Group lookupUnicodeGroup(String name, boolean unicodeCharacterClass) {
    int eq = name.indexOf('=');
    if (eq >= 0) {
      return lookupKeywordProperty(name.substring(0, eq), name.substring(eq + 1));
    }

    if (name.startsWith("Is") && name.length() > 2) {
      String stripped = name.substring(2);
      // OpenJDK accepts the Word property only with Is and always uses Unicode \w.
      if (stripped.equalsIgnoreCase("Word")) {
        return new Group(UnicodeTables.unicodeWord(), CaseFoldPolicy.NONE);
      }
      // Resolve binary names before building the much larger script and category index.
      Group binary = BinaryProperties.BY_UPPERCASE.get(stripped.toUpperCase(Locale.ROOT));
      if (binary != null) {
        return binary;
      }
      int[][] table = UnicodeProperties.lookupScriptOrCategory(stripped);
      if (table != null) {
        return new Group(table, scriptOrCategoryCaseFoldPolicy(stripped));
      }
      Group property = lookupProperty(stripped, true);
      if (property != null) {
        return property;
      }
      table = UnicodeProperties.lookupScript(stripped);
      return table == null ? null : new Group(table, CaseFoldPolicy.NONE);
    }

    if (name.startsWith("In") && name.length() > 2) {
      int[][] table = UnicodeProperties.lookupBlock(name.substring(2));
      return table == null ? null : new Group(table, CaseFoldPolicy.NONE);
    }

    return lookupProperty(name, unicodeCharacterClass);
  }

  // Is always enables Unicode POSIX names. Category keywords always use ASCII POSIX
  // names. Only bare names depend on UNICODE_CHARACTER_CLASS.
  private static Group lookupProperty(String name, boolean unicodePosix) {
    if (unicodePosix) {
      String canonical = UnicodePosixNames.BY_UPPERCASE.get(name.toUpperCase(Locale.ROOT));
      if (canonical != null) {
        return new Group(
            UnicodeTables.unicodePosixPropertyGroups().get(canonical),
            switch (canonical) {
              case "Lower", "Upper" -> CaseFoldPolicy.JAVA_CASED_PROPERTY;
              default -> CaseFoldPolicy.NONE;
            });
      }
    }
    int[][] table = UnicodeTables.POSIX_PROPERTY_GROUPS.get(name);
    if (table != null) {
      return new Group(table, CaseFoldPolicy.ASCII_POSIX);
    }
    switch (name) {
      case "L1" -> {
        return LATIN1;
      }
      case "all" -> {
        return ALL;
      }
      case "LD" -> name = "javaLetterOrDigit";
    }
    table = JavaCharacterClasses.lookup(name);
    if (table != null) {
      return new Group(table, javaClassCaseFoldPolicy(name));
    }
    table = UnicodeProperties.lookupCategory(name);
    return table == null ? null : new Group(table, categoryCaseFoldPolicy(name));
  }

  static void addPositiveGroup(CharClassBuilder ccb, Group group, int parseFlags) {
    if ((parseFlags & ParseFlags.FOLD_CASE) == 0) {
      addPropertyTableWithoutCaseFolding(ccb, group.table(), parseFlags);
      return;
    }
    switch (group.caseFoldPolicy()) {
      case ASCII_POSIX -> addAsciiFoldedPropertyTable(ccb, group.table(), parseFlags);
      case UNICODE_CASED_LETTER_CATEGORY -> addCasedLetterCategoryClosure(ccb);
      case JAVA_CASED_PROPERTY -> ccb.addTable(JavaCasedPropertyClosureHolder.TABLE);
      case NONE -> addPropertyTableWithoutCaseFolding(ccb, group.table(), parseFlags);
    }
  }

  static void addNegatedGroup(CharClassBuilder ccb, Group group, int parseFlags) {
    if ((parseFlags & ParseFlags.FOLD_CASE) != 0) {
      CharClassBuilder positive = new CharClassBuilder();
      addPositiveGroup(positive, group, parseFlags);
      boolean cutnl =
          (parseFlags & ParseFlags.CLASS_NL) == 0 || (parseFlags & ParseFlags.NEVER_NL) != 0;
      if (cutnl) {
        positive.addRune('\n');
      }
      positive.negate();
      ccb.addCharClass(positive);
      return;
    }
    int next = 0;
    for (int[] row : group.table()) {
      if (next < row[0]) {
        addRange(ccb, next, row[0] - 1, parseFlags);
      }
      next = row[1] + 1;
    }
    if (next <= Utils.MAX_RUNE) {
      addRange(ccb, next, Utils.MAX_RUNE, parseFlags);
    }
  }

  static void addRange(CharClassBuilder ccb, int lo, int hi, int parseFlags) {
    boolean cutnl =
        (parseFlags & ParseFlags.CLASS_NL) == 0 || (parseFlags & ParseFlags.NEVER_NL) != 0;
    if (cutnl && lo <= '\n' && hi >= '\n') {
      if (lo < '\n') {
        addRange(ccb, lo, '\n' - 1, parseFlags);
      }
      if (hi > '\n') {
        addRange(ccb, '\n' + 1, hi, parseFlags);
      }
      return;
    }

    if ((parseFlags & ParseFlags.FOLD_CASE) != 0) {
      if ((parseFlags & ParseFlags.UNICODE_CASE) == 0) {
        UnicodeCaseFolding.addAsciiFoldedRange(ccb, lo, hi);
        return;
      }
      UnicodeCaseFolding.addUnicodeFoldedRange(ccb, lo, hi);
    } else {
      ccb.addRange(lo, hi);
    }
  }

  private static Group lookupKeywordProperty(String key, String value) {
    String normalizedKey = key.toLowerCase(Locale.ROOT);
    return switch (normalizedKey) {
      case "script", "sc" -> {
        int[][] table = UnicodeProperties.lookupScript(value);
        yield table == null ? null : new Group(table, CaseFoldPolicy.NONE);
      }
      case "block", "blk" -> {
        int[][] table = UnicodeProperties.lookupBlock(value);
        yield table == null ? null : new Group(table, CaseFoldPolicy.NONE);
      }
      case "general_category", "gc" -> lookupProperty(value, false);
      default -> null;
    };
  }

  private static void addPropertyTableWithoutCaseFolding(
      CharClassBuilder ccb, int[][] table, int parseFlags) {
    int noFoldFlags = parseFlags & ~ParseFlags.FOLD_CASE;
    if ((noFoldFlags & ParseFlags.CLASS_NL) != 0 && (noFoldFlags & ParseFlags.NEVER_NL) == 0) {
      ccb.addTable(table);
      return;
    }
    for (int[] row : table) {
      addRange(ccb, row[0], row[1], noFoldFlags);
    }
  }

  private static void addAsciiFoldedPropertyTable(
      CharClassBuilder ccb, int[][] table, int parseFlags) {
    int asciiFoldFlags = parseFlags & ~ParseFlags.UNICODE_CASE;
    for (int[] row : table) {
      addRange(ccb, row[0], row[1], asciiFoldFlags);
    }
  }

  private static void addCasedLetterCategoryClosure(CharClassBuilder ccb) {
    ccb.addTable(UnicodeTables.unicodeGroups().get("Lu"));
    ccb.addTable(UnicodeTables.unicodeGroups().get("Ll"));
    ccb.addTable(UnicodeTables.unicodeGroups().get("Lt"));
  }

  private static final class UnicodePosixNames {
    static final Map<String, String> BY_UPPERCASE = buildIndex();

    private static Map<String, String> buildIndex() {
      Map<String, String> names = new HashMap<>();
      for (String key : UnicodeTables.POSIX_PROPERTY_GROUPS.keySet()) {
        // ASCII only participates in the case-sensitive fallback.
        if (!key.equals("ASCII")) {
          names.put(key.toUpperCase(Locale.ROOT), key);
        }
      }
      return Map.copyOf(names);
    }
  }

  private static CaseFoldPolicy javaClassCaseFoldPolicy(String name) {
    return switch (name) {
      case "javaUpperCase", "javaLowerCase", "javaTitleCase" -> CaseFoldPolicy.JAVA_CASED_PROPERTY;
      default -> CaseFoldPolicy.NONE;
    };
  }

  private static CaseFoldPolicy scriptOrCategoryCaseFoldPolicy(String name) {
    return isCasedLetterCategoryName(name)
        ? CaseFoldPolicy.UNICODE_CASED_LETTER_CATEGORY
        : CaseFoldPolicy.NONE;
  }

  private static CaseFoldPolicy categoryCaseFoldPolicy(String name) {
    return switch (name) {
      case "Lu", "Ll", "Lt", "LC" -> CaseFoldPolicy.UNICODE_CASED_LETTER_CATEGORY;
      default -> CaseFoldPolicy.NONE;
    };
  }

  private static final class BinaryProperties {
    static final Map<String, Group> BY_UPPERCASE = buildIndex();

    private static Map<String, Group> buildIndex() {
      Map<String, Group> groups = new HashMap<>();
      for (var entry : UnicodeGeneratedTables.BINARY_PROPERTIES.entrySet()) {
        String name = entry.getKey();
        CaseFoldPolicy policy =
            switch (name) {
              case "Uppercase", "Lowercase", "Titlecase" -> CaseFoldPolicy.JAVA_CASED_PROPERTY;
              default -> CaseFoldPolicy.NONE;
            };
        groups.put(name.toUpperCase(Locale.ROOT), new Group(entry.getValue(), policy));
      }
      // OpenJDK accepts these four compact aliases. All other separators are significant.
      groups.put("WHITESPACE", groups.get("WHITE_SPACE"));
      groups.put("HEXDIGIT", groups.get("HEX_DIGIT"));
      groups.put("JOINCONTROL", groups.get("JOIN_CONTROL"));
      groups.put("NONCHARACTERCODEPOINT", groups.get("NONCHARACTER_CODE_POINT"));
      return Map.copyOf(groups);
    }
  }

  private static boolean isCasedLetterCategoryName(String name) {
    return switch (normalizePropertyName(name)) {
      case "LU", "LL", "LT" -> true;
      default -> false;
    };
  }

  private static String normalizePropertyName(String name) {
    return name.toUpperCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
  }

  /**
   * The case-insensitive closure of the cased binary properties: every code point that is
   * uppercase, lowercase, or titlecase, matching {@code Character.isUpperCase}, {@code
   * isLowerCase}, and {@code isTitleCase} in the pinned Unicode data.
   */
  private static final class JavaCasedPropertyClosureHolder {
    static final int[][] TABLE =
        UnicodeTables.mergeRangeTables(
            UnicodeProperties.lookupBinaryProperty("Uppercase"),
            UnicodeProperties.lookupBinaryProperty("Lowercase"),
            UnicodeProperties.lookupBinaryProperty("Titlecase"));
  }
}

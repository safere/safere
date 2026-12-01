# SafeRE Unicode Table Generator

This module generates SafeRE's checked-in Unicode tables from ICU4J
(`com.ibm.icu.lang.UCharacter`, `UCharacterCategory`, `UScript`, `UProperty`,
`CharacterProperties`, `UnicodeSet`):

- General categories, scripts, blocks, and binary properties (`Alphabetic`,
  `White_Space`, `Hex_Digit`, `Extended_Pictographic`, etc.).
- Internal `java*` character-class tables (`javaMirrored`, plus Unicode
  identifier exception tables derived from `ID_Start` and `ID_Continue` after
  subtracting the categories already included by the Java identifier rules).
- Grapheme segmentation tables (`Grapheme_Cluster_Break` and
  `Indic_Conjunct_Break`).
- Default simple case-folding orbits (`UnicodeGeneratedTables.CaseFold.TABLE`)
  and extra single-code-point upper/lower/title casing links
  (`UnicodeGeneratedTables.CaseFold.EXTRA_LINKS`).

No runtime `java.lang.Character` Unicode data, private JDK APIs, reflection,
module-opening flags, or checked-in UCD text files are used during table
generation.

The generated source is checked in at:

```text
safere/src/main/java/org/safere/UnicodeGeneratedTables.java
```

Regeneration is separate from the default Maven build. Normal library builds
use the checked-in Java source; `safere` has no runtime dependency on ICU4J.
Run from the repository root:

```bash
./safere-unicode/generate-unicode-tables.sh
mvn -pl safere-unicode test
mvn -pl safere -Dtest=GraphemeBreakConformanceTest,UnassignedGraphemeTest test
```

## Generator options

By default the generator writes `UnicodeGeneratedTables.java` and reads the
checked-in Unicode license notice, so the script and Maven need no arguments:

```text
UnicodeTableGenerator [options] [output-file]

--unicode-license=FILE            Unicode License V3 text
                                  (default: safere/src/main/resources/META-INF/LICENSE-Unicode.txt)
```

The generator records `VersionInfo.ICU_VERSION` as
`UnicodeGeneratedTables.GENERATOR_ICU_VERSION` and
`UCharacter.getUnicodeVersion()` as
`UnicodeGeneratedTables.UNICODE_DATA_VERSION`. The generated source carries the
Unicode license notice, also included in the library JAR as
`META-INF/LICENSE-Unicode.txt`.

To upgrade Unicode, update `icu4j.version` in the parent `pom.xml` and
`GraphemeBreakTest.txt`, regenerate, and review and commit the output together.
Table generation depends only on the pinned ICU4J version, not on the Unicode
version of the JDK running the generator. Run the generator and conformance
tests; JDK crosschecks supplement the Unicode fixture where versions agree.

The grapheme conformance tests in `safere-fuzz` use that same ICU version for
property checks and character segmentation via `BreakIterator`. After regeneration,
run:

```bash
mvn -pl safere-fuzz -am -Dtest=GraphemeConformanceTest,EmojiZwjGraphemeFuzzer \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

See [graphemes and regions](../docs/GRAPHEME_REGIONS.md#verification) for coverage and limits.

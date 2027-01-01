// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisabledForCrosscheck("tests internal multi-literal, Teddy, SWAR, and StringLiteralSearch paths")
class MultiLiteralAccelerationTest {

  /**
   * Trailing bytes that keep a literal in front of them inside the Teddy vector loop. The loop
   * needs a whole vector, of up to 64 bytes, at every filter offset; the scalar tail takes the
   * rest.
   */
  private static final int VECTOR_LOOP_PADDING = 96;

  private static final String[] CYRILLIC = {"москва", "казань", "самара", "тверь"};

  @Test
  void teddyPrefersContinuationBytesForCyrillicLiterals() {
    TeddyModel model = TeddyModel.compile(CYRILLIC, 64, false, false);

    assertThat(model.mode()).isEqualTo(TeddyModel.MODE_EXACT);
    // Cyrillic lead bytes 0xD0 and 0xD1 are at even offsets.
    assertThat(List.of(model.off0(), model.off1(), model.off2()))
        .as("filter offsets")
        .allMatch(offset -> offset % 2 == 1);
  }

  @Test
  void teddyPrefersContinuationBytesForCjkLiterals() {
    TeddyModel model =
        TeddyModel.compile(new String[] {"北京", "上海", "广州", "深圳", "杭州"}, 64, false, false);

    assertThat(List.of(model.off0(), model.off1(), model.off2()))
        .as("filter offsets")
        .allMatch(offset -> offset % 3 != 0);
  }

  @Test
  void teddyUnicodeFoldKeepsArchaicWidthsApartFromCyrillicLeadBytes() {
    TeddyModel model = TeddyModel.compile(CYRILLIC, 64, true, true);

    assertThat(model.mode()).isEqualTo(TeddyModel.MODE_UNICODE_IGNORE_CASE);
    assertThat(List.of(model.off0(), model.off1()))
        .as("first two filter offsets")
        .allMatch(offset -> offset % 2 == 1);
    // The three-byte variants U+1C80..U+1C86 have their last byte at offset 2.
    assertThat(model.off2()).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 15, 16, 31, 32, 63, 64, 1024})
  void teddyCaseInsensitiveAsciiFindsEachMatch(int padding) {
    assumeTeddySupported();
    TeddyModel model = asciiFoldModel();
    String text = "x".repeat(padding) + "SiLvA " + "y".repeat(40) + "KELVIN";
    String padded = text + "y".repeat(VECTOR_LOOP_PADDING);

    assertThat(teddyFindAll(model, text)).containsExactly(padding, padding + 46);
    assertThat(teddyFindAll(model, padded)).containsExactly(padding, padding + 46);
  }

  @Test
  void teddyCaseInsensitiveAsciiRejectsUnicodeOnlyFolds() {
    assumeTeddySupported();

    assertThat(
            teddyFindAll(
                asciiFoldModel(), "x".repeat(128) + "\u017Filva \u212Aelvin" + "x".repeat(128)))
        .isEmpty();
  }

  private static TeddyModel asciiFoldModel() {
    String[] literals = {
      "alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "silva", "kelvin"
    };
    TeddyModel model = TeddyModel.compile(literals, 64, true, false);
    assertThat(model.mode()).isEqualTo(TeddyModel.MODE_ASCII_IGNORE_CASE);
    return model;
  }

  @ParameterizedTest
  @ValueSource(strings = {"SILVA", "\u017Filva", "\u212Aelvin", "\u0130rene", "\u0131rene"})
  void teddyUnicodeFoldFindsVariantsOfAnotherWidthInAscii(String hit) {
    assumeTeddySupported();
    TeddyModel model =
        TeddyModel.compile(
            new String[] {"silva", "kelvin", "irene", "martin", "oscar", "victor", "walter"},
            64,
            true,
            true);

    // The padding decides how much of the rest of the text the scalar tail takes.
    for (int padding = 0; padding <= 2 * VECTOR_LOOP_PADDING; padding++) {
      assertThat(teddyFindAll(model, "z".repeat(1200) + hit + "z".repeat(padding)))
          .as("with %s characters after the literal", padding)
          .containsExactly(1200);
    }
  }

  /** The filler shares no two-character prefix with a literal, so no candidate precedes the hit. */
  @ParameterizedTest
  @ValueSource(strings = {"МОСКВА", "мОсКвА", "м\u1C82сква", "т\u1C80ерь", "КАЗАНЬ"})
  void teddyUnicodeFoldFindsCyrillicVariants(String hit) {
    assumeTeddySupported();
    TeddyModel model = TeddyModel.compile(CYRILLIC, 64, true, true);
    String filler = "шёл дождь и ветер ".repeat(50);

    assertThat(teddyFindAll(model, filler + hit + " " + filler))
        .containsExactly(filler.getBytes(UTF_8).length);
  }

  @ParameterizedTest
  @CsvSource({
    "silva|kelvin|irene|martin|oscar|victor|walter|alpha|bravo|charlie|delta|foxtrot, SILVA",
    "silva|kelvin|irene|martin|oscar|victor|walter|alpha|bravo|charlie|delta|foxtrot, \u017Filva",
    "silva|kelvin|irene|martin|oscar|victor|walter|alpha|bravo|charlie|delta|foxtrot, \u0130rene",
    "silva|kelvin|irene|martin|oscar|victor|walter|alpha|bravo|charlie|delta|foxtrot, FOXTROT",
    "москва|казань|самара|тверь|пермь|омск|томск|минск|курск|тула|орёл|псков, МОСКВА",
    "москва|казань|самара|тверь|пермь|омск|томск|минск|курск|тула|орёл|псков, т\u1C80ерь",
    "москва|казань|самара|тверь|пермь|омск|томск|минск|курск|тула|орёл|псков, п\u1C83ков",
    "москва|казань|самара|тверь|пермь|омск|томск|минск|курск|тула|орёл|псков, ПСКОВ",
  })
  void teddyUnicodeFoldFindsLiteralsThatShareABucket(String alternation, String hit) {
    assumeTeddySupported();
    TeddyModel model = TeddyModel.compile(alternation.split("\\|"), 64, true, true);
    String filler = "шёл дождь и ветер ".repeat(60);
    String text = filler + hit + " " + filler;

    assertThat(teddyFindAll(model, text)).containsExactly(filler.getBytes(UTF_8).length);
    assertUtf8FindsMatchJdk("(?iu)" + alternation, text);
  }

  /** The filler's {@code ом} starts a near miss of {@code омск} in every repetition. */
  @ParameterizedTest
  @ValueSource(strings = {"МОСКВА", "м\u1C82сква", "ОМСК"})
  void unicodeFoldFindsMatchAfterManyNearMisses(String hit) {
    String text = "утром дождь ".repeat(80) + hit + " конец";

    assertUtf8FindsMatchJdk("(?iu)москва|казань|самара|тверь|пермь|омск|томск|минск|курск", text);
  }

  @Test
  void teddyNonAsciiDenseFalsePositiveFallbackStaysOnCodePointBoundary() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    String longCyr = "а".repeat(32) + "я";
    String[] lits = {longCyr, "Москва", "Казань", "Самара", "Тверь"};
    TeddyModel model = TeddyModel.compile(lits, 64, false, false);
    assertThat(model).isNotNull();

    String text = "а".repeat(2048) + "Казань";
    byte[] bytes = text.getBytes(UTF_8);
    int res = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
    assertThat(VectorScanProvider.isFallback(res)).isTrue();
    int resumePos = VectorScanProvider.fallbackPosition(res);
    assertThat(new Utf8InputScanner(bytes).isCodePointBoundary(resumePos)).isTrue();
    assertThat(resumePos).isLessThanOrEqualTo("а".repeat(2048).getBytes(UTF_8).length);

    Pattern p = Pattern.compile(String.join("|", lits));
    Utf8Matcher m = p.matcher(Utf8Input.validated(bytes));
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo("а".repeat(2048).getBytes(UTF_8).length);
    assertThat(m.end()).isEqualTo(bytes.length);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "alpha|bravo|charlie|delta|echo|foxtrot|golf",
        "(?i)alpha|bravo|charlie|delta|echo|foxtrot|golf",
        "(?i)silva|kelvin|irene|martin|oscar|victor|walter",
        "(?iu)silva|kelvin|irene|martin|oscar|victor|walter",
        "(?i)\\b(error|warning|timeout|failed)\\b",
        "(?iu)\\b(silva|kelvin|irene)\\b",
        "Москва|Казань|Самара|Тверь",
        "(?i)Москва|Казань|Самара|Тверь",
        "(?iu)Москва|Казань|Самара|Тверь",
        "北京|上海|广州|深圳|杭州",
        "图书馆|博物馆|天文台|植物园|音乐厅",
        "(?i)brown北|quick京",
        "[sS]ilva|[wW]alter",
        "Москва|Казань|Самара|Тверь|Αθήνα|Πάτρα|Λάρισα|Βόλος",
        "ab|abc|abcd",
        "abcd|abc|ab",
        "😀🎉|🎉😀|hello|мир|世界",
        "(?i)foo|(?-i)BAR"
      })
  void multiLiteralSearchMatchesJdk(String regex) {
    String corpus =
        "The quick brown fox jumps over the lazy dog. "
            + "ERROR warning_x timeout failed! "
            + "SILVA \u017Filva \u212Aelvin \u0130rene \u0131rene Walter. "
            + "Утром шёл дождь, Москва, мОсКвА, м\u1C82сква, Казань, т\u1C80ерь, Αθήνα, Πάτρα. "
            + "春风吹过山谷，北京上海图书馆天文台世界。 "
            + "abcd abc ab 😀🎉 hello мир foo bar BAR. Brown北 QUICK京 ";
    String text = corpus.repeat(12);
    Pattern safe = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

    assertStringFindsMatchJdk(regex, text);
    assertUtf8FindsMatchJdk(regex, text);
    int start = text.length() / 5;
    int end = text.length() * 4 / 5;
    assertSameFinds(
        safe.matcher(text).region(start, end), jdk.matcher(text).region(start, end), "region");
    assertThat(safe.matcher(text).replaceAll("[$0]"))
        .isEqualTo(jdk.matcher(text).replaceAll("[$0]"));
  }

  @Test
  void charHashChainSkipsMidSurrogateOnWorkLimitExhaustion() {
    // Repeat a 32-char prefix ending in "aa" so every candidate hits shift==0 and charges 34 units
    // of verification work, exhausting WorkLimit on an all-miss haystack of surrogate pairs + 'a'.
    String longLit = "\uD83D\uDE00" + "a".repeat(30) + "z";
    String[] lits = {longLit, "\uD83D\uDE01" + "a".repeat(30) + "y"};
    MultiLiteralHashChain.CharHashChain chain =
        MultiLiteralHashChain.CharHashChain.compile(lits, false, false);
    assertThat(chain).isNotNull();

    // No match exists in text, so a non-negative return proves WorkLimit was exhausted.
    String text = "\uD83D\uDE02" + "a".repeat(256) + "\uD83D\uDE02".repeat(40) + "a".repeat(512);
    int idx = chain.search(text, 0);
    assertThat(idx).isBetween(0, text.length() - 1);
    assertThat(
            idx > 0
                && Character.isLowSurrogate(text.charAt(idx))
                && Character.isHighSurrogate(text.charAt(idx - 1)))
        .isFalse();

    // Also stress exhaustion when text is packed with adjacent surrogate pairs + matching 2-gram.
    String pairUnit = "\uD83D\uDE02a";
    String[] pairLits = {pairUnit.repeat(12) + "z", pairUnit.repeat(12) + "y"};
    MultiLiteralHashChain.CharHashChain pairChain =
        MultiLiteralHashChain.CharHashChain.compile(pairLits, false, false);
    assertThat(pairChain).isNotNull();
    String pairText = pairUnit.repeat(400);
    for (int start : new int[] {0, 1, 2, 3}) {
      int res = pairChain.search(pairText, start);
      assertThat(res).as("start=%s", start).isBetween(start, pairText.length() - 1);
      if (res > start) {
        assertThat(
                Character.isLowSurrogate(pairText.charAt(res))
                    && Character.isHighSurrogate(pairText.charAt(res - 1)))
            .as("start=%s res=%s", start, res)
            .isFalse();
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "(?iu)abck, zzabc",
    "(?iu)abck, zzabc abc\u212A ABCK zzabc",
    "(?iu)abci, zzabc",
    "(?iu)abci, zzabc abc\u0130 abc\u0131 ABCI zzabc",
    "(?iu)errors, an error",
    "(?iu)errors, an error: x",
    "(?iu)errors, error \u017F errors error\u017F ERRORS",
    "(?iu)books, the book is",
    "(?iu)books, book books book\u017F BOOKS",
    "(?iu)silva, silv",
    "(?iu)silva, ilva silva \u017Filva SILVA \u017F\u0131lva",
    "(?iu)kelvin, kelv",
    "(?iu)kelvin, elvin kelvin \u212Aelvin \u212Aelv\u0130n",
    "(?iu)marker, mar",
    "(?iu)marker, mark mar\u212Aer MARKER mark",
    "(?iu)irene, iren",
    "(?iu)irene, rene irene \u0130rene \u0131rene IRENE",
    "(?iu)bismarck, bismarc bismarck b\u0131smarc\u212A bi\u017Fmarck",
  })
  void unicodeFoldSingleLiteralRejectsTruncatedLiteral(String regex, String text) {
    assertStringFindsMatchJdk(regex, text);
    assertUtf8FindsMatchJdk(regex, text);
  }

  @ParameterizedTest
  @CsvSource({
    "[0-9]+(?:kg|lb|oz), 42kg and 15lb and 8oz",
    "[0-9]+(?:%|@), 99% at 10@",
    "[a-z]+(?:QX|ZX), fooQX barZX",
  })
  void requiredLeadingClassExpandsFromTheTailLiterals(String regex, String hits) {
    Pattern pattern = Pattern.compile(regex);

    assertThat(pattern.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
    assertThat(pattern.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);
    String text = hits + " plain text".repeat(100);
    assertStringFindsMatchJdk(regex, text);
    assertUtf8FindsMatchJdk(regex, text);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?iu)[0-9]+(?:москва|казань)",
        "(?i)[0-9]+(?:alpha|bravo|charlie|delta|echo)",
        "[0-9]+(?:alpha|bravo|charlie|delta|echo)",
        "[0-9]{2}(?:Москва|Казань|Самара|Тверь|Пермь)",
      })
  void requiredLeadingClassMatchesJdkOnShortAndLongInputs(String regex) {
    String hits = "1 12Москва 34м\u1C82сква 56КАЗАНЬ 7bravo 89DELTA x echo 10Пермь ";

    for (String text : List.of(hits, hits + "дождь rain ".repeat(200) + hits)) {
      assertStringFindsMatchJdk(regex, text);
      assertUtf8FindsMatchJdk(regex, text);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "\\b(?:error|warning|timeout)\\b",
    "(?i)\\b(?:error|warning)",
    "(?:alpha|bravo)\\b",
    "(?iu)(?:москва|казань)[0-9]",
  })
  void alternationWithContextPlansAPrefixSearch(String regex) {
    assertThat(Pattern.compile(regex).startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.MultiLiteral.class,
            plan -> assertThat(plan.prefixOnly()).isTrue());
  }

  @ParameterizedTest
  @ValueSource(strings = {"^(?:alpha|bravo)", "\\A(?:alpha|bravo)", "(?m)^(?:alpha|bravo)"})
  void alternationAfterTextOrLineStartDoesNotPlanALiteralSearch(String regex) {
    assertThat(Pattern.compile(regex).startPlan())
        .isNotInstanceOf(MultiAnchorDescriptor.StartPlan.MultiLiteral.class);
  }

  /** Every character of these sets folds within ASCII, so the cheaper ASCII fold is enough. */
  @ParameterizedTest
  @CsvSource({
    "(?iu)alpha|bravo, false",
    "[aA]1234|[bB]5678, false",
    "(?iu)alpha|bark, true",
    "(?iu)alpha|sand, true",
    "(?iu)alpha|bingo, true",
    "(?iu)alpha|café, true",
  })
  void foldedAlternationPlansAUnicodeFoldOnlyWhereNeeded(String regex, boolean unicodeFold) {
    assertThat(Pattern.compile(regex).startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.MultiLiteral.class,
            plan -> {
              assertThat(plan.foldCase()).isTrue();
              assertThat(plan.unicodeFold()).isEqualTo(unicodeFold);
            });
  }

  @ParameterizedTest
  @CsvSource({
    "alpha|bravo|charlie, CharClass",
    "alpha|bravo|charlie|delta, ByteMultiLiteral",
    "Москва|Казань, ByteMultiLiteral",
  })
  void scalarUtf8ScansForInitialsOfUpToThreeAsciiLiterals(String regex, String accelerator) {
    assumeTrue(!VectorScanProviders.vectorProviderAvailable(), "Vector provider is enabled");

    assertThat(Pattern.compile(regex).utf8StartAccelerator().getClass().getSimpleName())
        .isEqualTo(accelerator);
  }

  /** U+0800 is the first character outside the low table of the String class scan. */
  @ParameterizedTest
  @CsvSource({
    "Москва|Казань|Самара|Тверь|Пермь|Омск, MultiLiteral",
    "Москва|Казань|Самара|Тверь|Пермь|Омск|Тула, CharClass",
    "Москва|Казань|Самара|Тверь|Пермь|Омск|\u0800Тула, MultiLiteral",
  })
  void stringScansForInitialsOfSevenOrMoreLiteralsInTheLowTable(String regex, String accelerator) {
    assertThat(Pattern.compile(regex).stringStartAccelerator().getClass().getSimpleName())
        .isEqualTo(accelerator);
  }

  @ParameterizedTest
  @CsvSource({
    "alpha|bravo|charlie, true",
    "alpha|bravo|charlie|delta|echo, true",
    "(?i)alpha|bravo|charlie|delta|echo, false",
    "Москва|Казань, false",
    "Москва|Казань|Самара|Тверь|Пермь, false",
    "(?iu)Москва|Казань|Самара|Тверь|Пермь, false",
  })
  void onlyExactAsciiVectorSearchIsExemptFromBackoff(String regex, boolean exempt) {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");

    assertThat(Pattern.compile(regex).utf8StartPolicy())
        .isEqualTo(
            exempt ? AcceleratorPolicy.VECTOR_MULTI_LITERAL : AcceleratorPolicy.MULTI_LITERAL);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?:alpha|bravo|charlie)\\d",
        "(?:alpha|bravo|charlie|delta|echo)\\d",
        "(?i)(?:alpha|bravo)\\d",
      })
  void prefixOnlyVectorSearchBacksOff(String regex) {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");

    assertThat(Pattern.compile(regex).utf8StartPolicy())
        .isEqualTo(AcceleratorPolicy.VECTOR_MULTI_LITERAL_PREFIX);
  }

  /** Teddy needs 1024 bytes, whatever the provider. */
  @Test
  void teddySearchesShortWindowWithHashChain() {
    String[] literals = {"alpha", "bravo", "charlie"};
    Utf8InputScanner scanner = new Utf8InputScanner("xxxxx BRAVO".getBytes(UTF_8));
    TeddyModel model = TeddyModel.compile(literals, 64, true, false);
    MultiLiteralHashChain.ByteHashChain hashChain =
        MultiLiteralHashChain.ByteHashChain.compile(literals, true, false);
    AcceleratorPolicy policy = AcceleratorPolicy.MULTI_LITERAL;

    assertThat(new Utf8StartAccelerator.Teddy(model, hashChain, policy).findCandidate(scanner, 1))
        .isEqualTo(6);
    assertThat(new Utf8StartAccelerator.Teddy(model, null, policy).findCandidate(scanner, 1))
        .as("resume position without a hash chain")
        .isEqualTo(1);
  }

  @Test
  void requiredLeadingClassLeavesShortWindowToDfa() {
    TeddyModel model =
        TeddyModel.compile(new String[] {"alpha", "bravo", "charlie"}, 64, true, false);
    Utf8StartAccelerator.LeadingExpansion expansion =
        new Utf8StartAccelerator.LeadingExpansion(
            CharClassScanInfo.fromCharClass(new CharClassBuilder().addRange('0', '9').build()),
            1,
            Integer.MAX_VALUE,
            false,
            false,
            null,
            new Utf8StartAccelerator.Teddy(model),
            null);

    assertThat(expansion.findCandidate(new Utf8InputScanner("xx 12bravo".getBytes(UTF_8)), 1))
        .isEqualTo(1);
  }

  /** The second window of the search starts at byte 256, in the middle of the literal. */
  @ParameterizedTest
  @CsvSource({
    "alpha|bravo|charlie, true, BrAvO",
    "alpha|bravo|charlie, false, bravo",
    "Москва|Казань|Самара, false, Казань",
  })
  void declinedTeddySearchesOnForAnExactLiteral(String literals, boolean foldCase, String hit) {
    TeddyModel model = TeddyModel.compile(literals.split("\\|"), 64, foldCase, false);
    byte[] bytes = ("xxx" + "z".repeat(254) + hit + "z".repeat(32)).getBytes(UTF_8);
    Utf8InputScanner slice = new Utf8InputScanner(bytes, 3, bytes.length - 3);

    assertThat(model.findAfterDecline(slice, 0, VectorScanProvider.UNSUPPORTED, true))
        .isEqualTo(254);
    assertThat(model.findAfterDecline(slice, 255, VectorScanProvider.UNSUPPORTED, true))
        .isEqualTo(-1);
  }

  @Test
  void declinedUnicodeFoldTeddyReturnsTheResumePosition() {
    TeddyModel model = TeddyModel.compile(CYRILLIC, 64, true, true);
    Utf8InputScanner scanner = new Utf8InputScanner("дождь Москва".getBytes(UTF_8));

    assertThat(model.findAfterDecline(scanner, 2, VectorScanProvider.UNSUPPORTED, true))
        .isEqualTo(2);
  }

  @ParameterizedTest
  @CsvSource({
    "one|two|three|four|five, true",
    "one|two|three|four|five|six, false",
    "one|two|three|four|five|шесть, true",
    "раз|два|три|четыре|пять|шесть|семь|восемь, true",
    "раз|два|три|четыре|пять|шесть|семь|восемь|девять, false",
  })
  void stringWindowedLimitsTheNumberOfLiterals(String literals, boolean compiles) {
    assertThat(MultiLiteralHashChain.StringWindowed.compile(literals.split("\\|")) != null)
        .isEqualTo(compiles);
  }

  /**
   * No String scanner takes these sets. Their initials drive the search only where they are rare
   * and either the pattern goes on after the literals or the set is not an exact ASCII one.
   */
  @ParameterizedTest
  @CsvSource({
    "(?:ALFA|BETA|CITY|DOVE|ECHO|FISH)[a-z]*, true",
    "[0-9]+(?:ALFA|BETA|CITY|DOVE|ECHO|FISH)[a-z]*, true",
    "[0-9]*(?:ALFA|BETA|CITY|DOVE|ECHO|FISH)[a-z]*, true",
    "(?:ALFA|BETA|CITY|DOVE|ECHO|FISH), false",
    "[0-9]+(?:ALFA|BETA|CITY|DOVE|ECHO|FISH), false",
    "[0-9]*(?:ALFA|BETA|CITY|DOVE|ECHO|FISH), false",
    "(?:alfa|beta|city|dove|echo|fish)[a-z]*, false",
    "\\b(?:ALFA|BETA|CITY|DOVE|ECHO|FISH)[a-z]*, false",
    "(?i)(?:1st|2nd|3rd|4th), true",
    "(?iu)(?:1й|2й|3й|4й), true",
    "1й|2й|3й|4й|5й|6й|7й|8й|9й, true",
    "(?i)[0-9]*(?:1st|2nd|3rd|4th), true",
  })
  void largeSetOfShortLiteralsScansForInitialsInARareRange(String regex, boolean accelerated) {
    Pattern pattern = Pattern.compile(regex);
    StringStartAccelerator accelerator = pattern.stringStartAccelerator();
    if (accelerator instanceof StringStartAccelerator.LeadingExpansion expansion) {
      accelerator = expansion.inner();
    }

    if (accelerated) {
      assertThat(accelerator).isInstanceOf(StringStartAccelerator.CharClass.class);
      assertThat(accelerator.policy()).isEqualTo(AcceleratorPolicy.ASCII_RANGE);
    } else {
      assertThat(accelerator).isNull();
    }
    String[] texts = {
      "x".repeat(300) + "12FISH", "FISHER".repeat(60), "FIS", "x".repeat(300) + "14TH 3й"
    };
    for (String text : texts) {
      assertThat(pattern.matcher(text).results().map(MatchResult::start).toList())
          .as("%s in %s", regex, text)
          .isEqualTo(
              java.util.regex.Pattern.compile(regex)
                  .matcher(text)
                  .results()
                  .map(MatchResult::start)
                  .toList());
    }
  }

  /** After a few long near misses the String scan stops comparing literals at each position. */
  @ParameterizedTest
  @CsvSource({"Bravo, a", "Казань, а", "\uD83D\uDE00ab, a", "ab, \uD83D\uDE00"})
  void stringScanFindsMatchesAfterLongNearMisses(String hit, String unit) {
    String prefix = unit.repeat(40);
    String regex = String.join("|", hit, prefix + "1", prefix + "2", prefix + "3", prefix + "4");
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (int run = 0; run <= 130; run++) {
      for (String end : new String[] {hit, "3", "x" + hit, ""}) {
        String text = unit.repeat(run) + end;
        assertThat(pattern.matcher(text).results().map(MatchResult::start).toList())
            .as("%s repeated %d times before %s", unit, run, end)
            .isEqualTo(jdk.matcher(text).results().map(MatchResult::start).toList());
      }
    }
  }

  /** The gaps cross the ends of the stages and the first windows of each String scan. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "delta|bravo|charlie",
        "Тверь|Казань|Самара",
        "(?i)keyword",
        "(?i)99",
      })
  void stringScansFindMatchesAtEveryDistance(String regex) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    // The last filler has anchors of one case that are too far apart to be read one by one.
    String[] fillers = {"x", "K", "k", "delt", "Твер", "kKx", "x".repeat(40) + "K"};
    for (String filler : fillers) {
      for (int gap = 0; gap <= 700; gap++) {
        String text = filler.repeat(gap / filler.length() + 1).substring(0, gap);
        for (String hit : new String[] {"charlie", "Самара", "kEYWORD", "KEYWORD", "99"}) {
          String input = text + hit + text + hit;
          assertThat(pattern.matcher(input).results().map(MatchResult::start).toList())
              .as("%s on %d of %s before %s", regex, gap, filler, hit)
              .isEqualTo(jdk.matcher(input).results().map(MatchResult::start).toList());
        }
      }
    }
  }

  /** {@code StringWindowed} does not take a set this large. */
  @Test
  void charHashChainFindsExactLiteralsOfALargeSet() {
    String[] literals = {
      "alpha", "bravo", "charlie", "delta", "echoes", "foxtrot", "golfer", "hotel", "india"
    };
    MultiLiteralHashChain.CharHashChain chain =
        MultiLiteralHashChain.CharHashChain.compile(literals, false, false);
    String text = "xx INDIA indigo india hotel";

    assertThat(chain.search(text, 0)).isEqualTo(16);
    assertThat(chain.search(text, 17)).isEqualTo(22);
    assertThat(chain.search(text, 23)).isEqualTo(-1);
    assertThat(chain.search(new StringRegionInputScanner(text, 3, 21), 0)).isEqualTo(13);
    assertThat(chain.search(new StringRegionInputScanner(text, 3, 20), 0))
        .as("region that ends inside the literal")
        .isEqualTo(-1);
  }

  @ParameterizedTest
  @CsvSource({"яб|юв, true", "日|京, false", "é1|ü2, false", "aбв|ююю, true", "abcd|efgh, false"})
  void byteHashChainNeedsFourBytesOutsideAscii(String literals, boolean compiles) {
    assertThat(
            MultiLiteralHashChain.ByteHashChain.compile(literals.split("\\|"), false, false)
                != null)
        .isEqualTo(compiles);
  }

  @Test
  void byteHashChainSearchesASlice() {
    MultiLiteralHashChain.ByteHashChain chain =
        MultiLiteralHashChain.ByteHashChain.compile(new String[] {"москва", "казань"}, true, true);
    byte[] bytes = "КАЗАНЬ дождь Казань".getBytes(UTF_8);
    int second = "КАЗАНЬ дождь ".getBytes(UTF_8).length;

    assertThat(chain.search(new Utf8InputScanner(bytes, 2, bytes.length - 2), 0))
        .isEqualTo(second - 2);
    assertThat(chain.search(new Utf8InputScanner(bytes, 2, bytes.length - 4), 0))
        .as("slice that ends inside the literal")
        .isEqualTo(-1);
  }

  @ParameterizedTest
  @CsvSource({"true, true", "false, false"})
  void unpairedSurrogateHasNoUtf8Scanner(boolean foldCase, boolean unicodeFold) {
    String[] literals = {"\uD83Dabcdef", "ghijklm"};

    assertThat(TeddyModel.compile(literals, 64, foldCase, unicodeFold)).isNull();
    assertThat(MultiLiteralHashChain.ByteHashChain.compile(literals, foldCase, unicodeFold))
        .isNull();
  }

  @Test
  void charHashChainRejectsFoldedSupplementaryCharacters() {
    String[] literals = {"\uD801\uDC00abcdef", "ghijklm"};

    assertThat(MultiLiteralHashChain.CharHashChain.compile(literals, true, true)).isNull();
  }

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
  void singleCaseInsensitiveLiteralMatchesJdk(String regex) {
    String text =
        "The quick brown fox jumps over an Elephant and ELEPHANT. "
            + "keyword_to_find KEYWORD_TO_FIND @TEST[0] `test{0} a A \u00E1 \u017F. "
            + "jumps ".repeat(200)
            + "eLePhAnT";

    assertStringFindsMatchJdk(regex, text);
    assertUtf8FindsMatchJdk(regex, text);
  }

  @Test
  void singleCaseInsensitiveLiteralSearchesUtf8Region() {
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

  private static void assumeTeddySupported() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");
  }

  private static List<Integer> teddyFindAll(TeddyModel model, String text) {
    byte[] bytes = text.getBytes(UTF_8);
    List<Integer> starts = new ArrayList<>();
    int start = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
    while (start >= 0) {
      starts.add(start);
      start = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, start + 1);
    }
    if (start != -1) {
      // The scalar tail, which is longer for wider vectors, may hand a position back to the caller
      // instead of finishing the scan.
      assertThat(VectorScanProvider.isFallback(start)).as("fallback in result %s", start).isTrue();
      assertThat(VectorScanProvider.fallbackPosition(start))
          .as("fallback position, which must be in the scalar tail")
          .isGreaterThan(bytes.length - VECTOR_LOOP_PADDING);
    }
    return starts;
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

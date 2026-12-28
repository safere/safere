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
import java.util.Random;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("tests internal multi-literal, Teddy, SWAR, and StringLiteralSearch paths")
class MultiLiteralAccelerationTest {

  @Test
  void teddyNonAsciiSelectsDistinctiveContinuationOffsetsAndPreservesBoundaries() {
    String[] cyrillic = {"Москва", "Казань", "Самара", "Тверь"};
    TeddyModel cyrModel = TeddyModel.compile(cyrillic, 64, false, false);
    assertThat(cyrModel).isNotNull();
    assertThat(cyrModel.mode()).isEqualTo(TeddyModel.MODE_EXACT);
    // All 3 chosen offsets must avoid dense Cyrillic UTF-8 lead bytes (0xD0/0xD1 at even offsets).
    assertThat(cyrModel.off0() % 2).isEqualTo(1);
    assertThat(cyrModel.off1() % 2).isEqualTo(1);
    assertThat(cyrModel.off2() % 2).isEqualTo(1);

    String[] cjk = {"北京", "上海", "广州", "深圳", "杭州"};
    TeddyModel cjkModel = TeddyModel.compile(cjk, 64, false, false);
    assertThat(cjkModel).isNotNull();
    // Chosen offsets must avoid CJK UTF-8 lead bytes (0xE4..0xE9 at offsets 0, 3).
    assertThat(cjkModel.off0() % 3).isNotEqualTo(0);
    assertThat(cjkModel.off1() % 3).isNotEqualTo(0);
    assertThat(cjkModel.off2() % 3).isNotEqualTo(0);

    // Unicode case-insensitive Cyrillic keeps Stage 1 (off0, off1) on continuation offsets (1, 3)
    // and selects Stage 2 off2=2 so 3-byte archaic folds (U+1C80..U+1C86) never collide with
    // canonical Cyrillic lead bytes.
    TeddyModel cyrFoldModel = TeddyModel.compile(cyrillic, 64, true, true);
    assertThat(cyrFoldModel).isNotNull();
    assertThat(cyrFoldModel.mode()).isEqualTo(TeddyModel.MODE_UNICODE_IGNORE_CASE);
    assertThat(cyrFoldModel.off0() % 2).isEqualTo(1);
    assertThat(cyrFoldModel.off1() % 2).isEqualTo(1);
    assertThat(cyrFoldModel.off2()).isEqualTo(2);
  }

  @Test
  void teddyCaseInsensitiveAsciiMatchesAcrossOffsetsAndRejectsUnicodeOnlyFolds() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    String[] lits = {"alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "silva", "kelvin"};
    TeddyModel model = TeddyModel.compile(lits, 64, true, false);
    assertThat(model).isNotNull();
    assertThat(model.mode()).isEqualTo(TeddyModel.MODE_ASCII_IGNORE_CASE);

    for (int padLen : new int[] {0, 1, 15, 16, 31, 32, 63, 64, 1024}) {
      String text = "x".repeat(padLen) + "SiLvA " + "y".repeat(40) + "KELVIN";
      byte[] bytes = text.getBytes(UTF_8);
      int first = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
      assertThat(first).as("padLen=%s", padLen).isEqualTo(padLen);
      int second = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, first + 1);
      assertThat(second).isEqualTo(padLen + 6 + 40);
      assertThat(TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, second + 1))
          .isEqualTo(-1);
    }

    // ASCII (?i) must NOT match Unicode-only fold characters (ſ U+017F, K U+212A).
    byte[] unicodeOnly =
        ("x".repeat(128) + "\u017Filva \u212Aelvin" + "x".repeat(128)).getBytes(UTF_8);
    assertThat(TeddyVectorScan.indexOfTeddyUtf8(unicodeOnly, 0, unicodeOnly.length, model, 0))
        .isEqualTo(-1);
  }

  @Test
  void teddyUnicodeCaseInsensitiveMatchesWidthShiftedFolds() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    String[] lits = {"silva", "kelvin", "irene", "martin", "oscar", "victor", "walter"};
    TeddyModel model = TeddyModel.compile(lits, 64, true, true);
    assertThat(model).isNotNull();
    assertThat(model.mode()).isEqualTo(TeddyModel.MODE_UNICODE_IGNORE_CASE);

    for (String hit : List.of("SILVA", "\u017Filva", "\u212Aelvin", "\u0130rene", "\u0131rene")) {
      String text = "z".repeat(1200) + hit + "z".repeat(100);
      byte[] bytes = text.getBytes(UTF_8);
      int found = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, model, 0);
      assertThat(found).as("hit=%s", hit).isEqualTo(1200);
    }

    // Cyrillic (?iu) including archaic U+1C80 (ᲀ -> в) and U+1C82 (ᲂ -> о).
    String[] cyr = {"москва", "казань", "самара", "тверь"};
    TeddyModel cyrModel = TeddyModel.compile(cyr, 64, true, true);
    assertThat(cyrModel).isNotNull();
    for (String hit : List.of("МОСКВА", "мОсКвА", "м\u1C82сква", "т\u1C80ерь", "КАЗАНЬ")) {
      String pad = "утром дождь ".repeat(80);
      String text = pad + hit + " конец";
      byte[] bytes = text.getBytes(UTF_8);
      int expectedByteOffset = pad.getBytes(UTF_8).length;
      int found = TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, cyrModel, 0);
      assertThat(found).as("hit=%s", hit).isEqualTo(expectedByteOffset);
    }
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

  @Test
  void multiLiteralParityWithJdkAcrossScriptsFlagsRegionsAndBoundaries() {
    List<String> patterns =
        List.of(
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
            "Москва|Казань|Самара|Тверь|Αθήνα|Πάτρα|Λάρισα|Βόλος",
            "ab|abc|abcd",
            "abcd|abc|ab",
            "😀🎉|🎉😀|hello|мир|世界",
            "(?i)foo|(?-i)BAR");

    String corpus =
        "The quick brown fox jumps over the lazy dog. "
            + "ERROR warning_x timeout failed! "
            + "SILVA \u017Filva \u212Aelvin \u0130rene \u0131rene Walter. "
            + "Утром шёл дождь, Москва, мОсКвА, м\u1C82сква, Казань, т\u1C80ерь, Αθήνα, Πάτρα. "
            + "春风吹过山谷，北京上海图书馆天文台世界。 "
            + "abcd abc ab 😀🎉 hello мир foo bar BAR. ";
    String text = corpus.repeat(12);
    byte[] utf8 = text.getBytes(UTF_8);

    for (String regex : patterns) {
      Pattern safe = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

      // Whole-String findAll, replaceAll, and region parity
      compareStringFinds(safe.matcher(text), jdk.matcher(text), regex);
      assertThat(safe.matcher(text).replaceAll("[$0]"))
          .as("replaceAll %s", regex)
          .isEqualTo(jdk.matcher(text).replaceAll("[$0]"));

      int regStart = text.length() / 5;
      int regEnd = text.length() * 4 / 5;
      compareStringFinds(
          safe.matcher(text).region(regStart, regEnd),
          jdk.matcher(text).region(regStart, regEnd),
          regex + " region");

      // UTF-8 findAll parity (comparing matched substrings and counts)
      List<String> expectedMatches = new ArrayList<>();
      java.util.regex.Matcher jm = jdk.matcher(text);
      while (jm.find()) {
        expectedMatches.add(jm.group());
      }
      List<String> actualUtf8Matches = new ArrayList<>();
      Utf8Matcher um = safe.matcher(Utf8Input.validated(utf8));
      while (um.find()) {
        actualUtf8Matches.add(new String(utf8, um.start(), um.end() - um.start(), UTF_8));
      }
      assertThat(actualUtf8Matches).as("utf8 %s", regex).isEqualTo(expectedMatches);
    }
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

  @Test
  void unicodeFoldSingleLiteralUtf8DoesNotFalseMatchTruncatedPrefix() {
    record Case(String regex, String text) {}
    List<Case> cases =
        List.of(
            new Case("(?iu)abck", "zzabc"),
            new Case("(?iu)abck", "zzabc abc\u212A ABCK zzabc"),
            new Case("(?iu)abci", "zzabc"),
            new Case("(?iu)abci", "zzabc abc\u0130 abc\u0131 ABCI zzabc"),
            new Case("(?iu)errors", "an error"),
            new Case("(?iu)errors", "an error: x"),
            new Case("(?iu)errors", "error \u017F errors error\u017F ERRORS"),
            new Case("(?iu)books", "the book"),
            new Case("(?iu)books", "the book is"),
            new Case("(?iu)books", "book books book\u017F BOOKS"),
            new Case("(?iu)silva", "silv"),
            new Case("(?iu)silva", "ilva silva \u017Filva SILVA \u017F\u0131lva"),
            new Case("(?iu)kelvin", "kelv"),
            new Case("(?iu)kelvin", "elvin kelvin \u212Aelvin \u212Aelv\u0130n"),
            new Case("(?iu)marker", "mar"),
            new Case("(?iu)marker", "mark mar\u212Aer MARKER mark"),
            new Case("(?iu)irene", "iren"),
            new Case("(?iu)irene", "rene irene \u0130rene \u0131rene IRENE"),
            new Case("(?iu)bismarck", "bismarc bismarck b\u0131smarc\u212A bi\u017Fmarck"));

    for (Case c : cases) {
      Pattern safe = Pattern.compile(c.regex());
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(c.regex());

      compareStringFinds(
          safe.matcher(c.text()), jdk.matcher(c.text()), c.regex() + " / " + c.text());

      byte[] utf8 = c.text().getBytes(UTF_8);
      List<String> expected = new ArrayList<>();
      java.util.regex.Matcher jm = jdk.matcher(c.text());
      while (jm.find()) {
        expected.add(jm.group());
      }
      List<String> actual = new ArrayList<>();
      Utf8Matcher um = safe.matcher(Utf8Input.validated(utf8));
      while (um.find()) {
        assertThat(um.start()).isBetween(0, utf8.length);
        assertThat(um.end()).isBetween(um.start(), utf8.length);
        actual.add(new String(utf8, um.start(), um.end() - um.start(), UTF_8));
      }
      assertThat(actual).as("utf8 %s on %s", c.regex(), c.text()).isEqualTo(expected);
      assertThat(safe.find(Utf8Input.validated(utf8)))
          .as("find(utf8) %s on %s", c.regex(), c.text())
          .isEqualTo(!expected.isEmpty());
    }
  }

  @Test
  void leadingExpansionWithMinRepetitionRetainsSelectiveCharClassForMultiLiteralTail() {
    for (String regex : List.of("[0-9]+(?:kg|lb|oz)", "[0-9]+(?:%|@)", "[a-z]+(?:QX|ZX)")) {
      Pattern safe = Pattern.compile(regex);
      assertThat(safe.stringStartAccelerator())
          .as("stringStartAccelerator for %s", regex)
          .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
      assertThat(safe.utf8StartAccelerator())
          .as("utf8StartAccelerator for %s", regex)
          .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);

      String text =
          "weight 42kg and 15lb and 8oz, 99% at 10@ fooQX barZX " + "plain text ".repeat(100);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      compareStringFinds(safe.matcher(text), jdk.matcher(text), regex);

      byte[] utf8 = text.getBytes(UTF_8);
      List<String> expected = new ArrayList<>();
      java.util.regex.Matcher jm = jdk.matcher(text);
      while (jm.find()) {
        expected.add(jm.group());
      }
      List<String> actual = new ArrayList<>();
      Utf8Matcher um = safe.matcher(Utf8Input.validated(utf8));
      while (um.find()) {
        actual.add(new String(utf8, um.start(), um.end() - um.start(), UTF_8));
      }
      assertThat(actual).as("utf8 %s", regex).isEqualTo(expected);
    }

    // Unicode (?iu) multi-literal tail after minRepetition > 0 leading expansion also preserves
    // LeadingExpansion over the selective CharClass on String and stays JDK-exact on UTF-8.
    String cyrRegex = "(?iu)[0-9]+(?:москва|казань)";
    Pattern cyrSafe = Pattern.compile(cyrRegex);
    assertThat(cyrSafe.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
    String cyrText = "поезд 12Москва 34м\u1C82сква 56КАЗАНЬ " + "дождь ".repeat(80);
    java.util.regex.Pattern cyrJdk = java.util.regex.Pattern.compile(cyrRegex);
    compareStringFinds(cyrSafe.matcher(cyrText), cyrJdk.matcher(cyrText), cyrRegex);
    byte[] cyrUtf8 = cyrText.getBytes(UTF_8);
    List<String> cyrExpected = new ArrayList<>();
    java.util.regex.Matcher cjm = cyrJdk.matcher(cyrText);
    while (cjm.find()) {
      cyrExpected.add(cjm.group());
    }
    List<String> cyrActual = new ArrayList<>();
    Utf8Matcher cum = cyrSafe.matcher(Utf8Input.validated(cyrUtf8));
    while (cum.find()) {
      cyrActual.add(new String(cyrUtf8, cum.start(), cum.end() - cum.start(), UTF_8));
    }
    assertThat(cyrActual).isEqualTo(cyrExpected);
  }

  @Test
  void prefixOnlyMultiLiteralUsesSkipChargingPolicy() {
    Pattern prefixPat = Pattern.compile("(?:alpha|bravo|charlie|delta|echo)\\d");
    assertThat(prefixPat.startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.MultiLiteral.class,
            ml -> assertThat(ml.prefixOnly()).isTrue());

    Pattern wholePat = Pattern.compile("alpha|bravo|charlie|delta|echo");
    assertThat(wholePat.startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.MultiLiteral.class,
            ml -> assertThat(ml.prefixOnly()).isFalse());

    if (VectorScanProviders.vectorProviderAvailable()) {
      assertThat(prefixPat.utf8StartPolicy())
          .isEqualTo(AcceleratorPolicy.VECTOR_MULTI_LITERAL_PREFIX);
      assertThat(wholePat.utf8StartPolicy()).isEqualTo(AcceleratorPolicy.VECTOR_MULTI_LITERAL);
    }
  }

  @Test
  void teddyUnicodeCaseInsensitiveHandlesMoreThanEightLiterals() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    String[] ascii12 = {
      "silva", "kelvin", "irene", "martin", "oscar", "victor",
      "walter", "alpha", "bravo", "charlie", "delta", "foxtrot"
    };
    TeddyModel asciiModel = TeddyModel.compile(ascii12, 64, true, true);
    assertThat(asciiModel).isNotNull();
    String asciiRegex = "(?iu)" + String.join("|", ascii12);
    Pattern asciiPat = Pattern.compile(asciiRegex);
    for (String hit :
        List.of("SILVA", "\u017Filva", "\u212Aelvin", "\u0130rene", "FOXTROT", "ChArLiE")) {
      String text = "z".repeat(1200) + hit + "z".repeat(100);
      byte[] bytes = text.getBytes(UTF_8);
      assertThat(TeddyVectorScan.indexOfTeddyUtf8(bytes, 0, bytes.length, asciiModel, 0))
          .as("ascii12 hit=%s", hit)
          .isEqualTo(1200);
      Utf8Matcher m = asciiPat.matcher(Utf8Input.validated(bytes));
      assertThat(m.find()).isTrue();
      assertThat(m.start()).isEqualTo(1200);
      assertThat(new String(bytes, m.start(), m.end() - m.start(), UTF_8)).isEqualTo(hit);
    }

    String[] cyr12 = {
      "москва", "казань", "самара", "тверь", "пермь", "омск",
      "томск", "минск", "курск", "тула", "орёл", "псков"
    };
    TeddyModel cyrModel = TeddyModel.compile(cyr12, 64, true, true);
    assertThat(cyrModel).isNotNull();
    String cyrRegex = "(?iu)" + String.join("|", cyr12);
    Pattern cyrPat = Pattern.compile(cyrRegex);
    // Clean Cyrillic filler with no 2-char prefix collisions verifies direct SIMD hits across >8
    // literals; dense prefix-colliding filler ("утром" collides with "омск") verifies fallback
    // handoff through Utf8Matcher.
    String cleanPad = "шёл дождь и ветер ".repeat(60);
    int cleanExpected = cleanPad.getBytes(UTF_8).length;
    String collidingPad = "утром дождь ".repeat(80);
    int collidingExpected = collidingPad.getBytes(UTF_8).length;
    for (String hit :
        List.of("МОСКВА", "м\u1C82сква", "т\u1C80ерь", "ПСКОВ", "п\u1C83ков", "ОМСК")) {
      byte[] cleanBytes = (cleanPad + hit + " конец").getBytes(UTF_8);
      assertThat(TeddyVectorScan.indexOfTeddyUtf8(cleanBytes, 0, cleanBytes.length, cyrModel, 0))
          .as("cyr12 clean hit=%s", hit)
          .isEqualTo(cleanExpected);
      Utf8Matcher m = cyrPat.matcher(Utf8Input.validated(cleanBytes));
      assertThat(m.find()).isTrue();
      assertThat(m.start()).isEqualTo(cleanExpected);
      assertThat(new String(cleanBytes, m.start(), m.end() - m.start(), UTF_8)).isEqualTo(hit);

      byte[] collidingBytes = (collidingPad + hit + " конец").getBytes(UTF_8);
      Utf8Matcher cm = cyrPat.matcher(Utf8Input.validated(collidingBytes));
      assertThat(cm.find()).isTrue();
      assertThat(cm.start()).isEqualTo(collidingExpected);
      assertThat(new String(collidingBytes, cm.start(), cm.end() - cm.start(), UTF_8))
          .isEqualTo(hit);
    }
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
              assertThat(vecPair)
                  .as("vecPair prefix=%s len=%s start=%s", prefix, length, start)
                  .isEqualTo(expected);
            }
          }
        }
      }
    }
  }

  @Test
  void singleCaseInsensitiveLiteralUtf8AndStringParityWithJdk() {
    for (String regex : List.of("(?i)elephant", "(?i)keyword_to_find", "(?i)@test[0]", "(?i)a")) {
      Pattern safe = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      String text =
          "The quick brown fox jumps over an Elephant and ELEPHANT. "
              + "keyword_to_find KEYWORD_TO_FIND @TEST[0] `test{0} a A \u00E1 \u017F. "
              + "jumps ".repeat(200)
              + "eLePhAnT";
      compareStringFinds(safe.matcher(text), jdk.matcher(text), regex);
      byte[] utf8 = text.getBytes(UTF_8);
      List<String> expected = new ArrayList<>();
      java.util.regex.Matcher jm = jdk.matcher(text);
      while (jm.find()) {
        expected.add(jm.group());
      }
      List<String> actual = new ArrayList<>();
      Utf8Matcher um = safe.matcher(Utf8Input.validated(utf8));
      while (um.find()) {
        actual.add(new String(utf8, um.start(), um.end() - um.start(), UTF_8));
      }
      assertThat(actual).as("utf8 %s", regex).isEqualTo(expected);
    }
  }

  @Test
  void stringLiteralSearchNonAsciiAnchoringAgreesWithJdk() {
    String filler = "山".repeat(StringLiteralSearch.MIN_ANCHORED_WINDOW);
    for (String literal :
        List.of("北京花园", "Москва", "Αθήνα", "日本語", "\uD83D\uDE00\uD83C\uDF89", "\uD83D\uDE00")) {
      int offset = StringLiteralSearch.anchorOffset(literal);
      assertThat(offset).as("literal=%s", literal).isNotEqualTo(StringLiteralSearch.NO_ANCHOR);
      char anchor = StringLiteralSearch.anchorAt(literal, offset);

      // Absent on Latin-1 haystack (O(1) rejection for BMP > 0xFF)
      String latin1 = "the quick brown fox ".repeat(100);
      assertThat(StringLiteralSearch.indexOf(latin1, literal, offset, anchor, 0)).isEqualTo(-1);

      // Present and dense false-anchor on UTF-16 haystack
      String denseFalse =
          String.valueOf(anchor).repeat(StringLiteralSearch.MIN_ANCHORED_WINDOW + 200);
      assertThat(StringLiteralSearch.indexOf(denseFalse, literal, offset, anchor, 0))
          .isEqualTo(denseFalse.indexOf(literal));
      String withMatch = denseFalse + literal + filler;
      assertThat(StringLiteralSearch.indexOf(withMatch, literal, offset, anchor, 0))
          .isEqualTo(withMatch.indexOf(literal));
      String sparseMatch = filler + literal + filler;
      for (int from : new int[] {0, 1, filler.length(), filler.length() + 1}) {
        assertThat(StringLiteralSearch.indexOf(sparseMatch, literal, offset, anchor, from))
            .isEqualTo(sparseMatch.indexOf(literal, from));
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

  private static void compareStringFinds(
      Matcher actual, java.util.regex.Matcher expected, String label) {
    while (true) {
      boolean a = actual.find();
      boolean e = expected.find();
      assertThat(a).as(label).isEqualTo(e);
      if (!a) {
        break;
      }
      assertThat(actual.start()).as(label).isEqualTo(expected.start());
      assertThat(actual.end()).as(label).isEqualTo(expected.end());
      assertThat(actual.group()).as(label).isEqualTo(expected.group());
    }
  }
}

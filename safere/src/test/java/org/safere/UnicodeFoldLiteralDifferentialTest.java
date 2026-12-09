// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.CharBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Public-API tests for {@code (?iu)} Unicode-folded literal and prefix matching across characters
 * whose fold partners have equal UTF-16 width (including {@code s}/{@code S}/{@code U+017F} and
 * {@code k}/{@code K}/{@code U+212A}).
 */
class UnicodeFoldLiteralDifferentialTest {

  private static final List<String> PATTERNS =
      List.of(
          "(?iu)sherlock",
          "(?iu)kelvin",
          "(?iu)https://",
          "(?iu)https://\\S+",
          "(?iu)sherlock\\s+\\w+",
          "(?iu)kelvin\\d+",
          "(?iu)^sherlock",
          "(?iu)^kelvin",
          "(?iu)sk",
          "(?iu)key",
          "(?iu)s",
          "(?iu)k",
          "(?iu)hello",
          "(?iu)hello world",
          "(?iu)caf\u00e9s",
          "(?iu)\u00e5land",
          "(?iu)item",
          "(?iu)item\\d+",
          "(?iu)\uD801\uDC00\uD801\uDC01",
          "(?iu)\uD801\uDC00\uD801\uDC01\\w+",
          "(?iu)test(?-u)s",
          "(?iu)test(?-u)k",
          "(?i)sherlock",
          "(?i)https://\\S+");

  private static final List<String> INPUTS =
      List.of(
          "",
          "sherlock",
          "\u017fherlock",
          "SHERLOC\u212a",
          "\u017fHERLOC\u212a",
          "prefix \u017fherloc\u212a holmes and SHERLOCK HOLMES",
          "\u212aelvin42 and KELVIN99 and kelvin",
          "visit http\u017f://example.com and HTTPS://example.org",
          "key \u212aey KEY sk \u017f\u212a s \u017f k \u212a",
          "HELLO WORLD hello world",
          "CAF\u00c9\u017f caf\u00e9S \u212bLAND \u00e5land",
          "item1 \u0130tem2 \u0131tem3 ITEM4",
          "pre \uD801\uDC28\uD801\uDC29abc \uD801\uDC00\uD801\uDC29def",
          "te\u017fts te\u017ft\u017f te\u017ftk te\u017ft\u212a",
          "sherloc".repeat(80) + "\u017fherloc\u212a" + "sherloc".repeat(40));

  @Test
  void findMatchesLookingAtReplaceAndSplitAgreeAcrossFoldVariants() {
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      for (String input : INPUTS) {
        // Full find() sequence
        Matcher m = pattern.matcher(input);
        List<int[]> matches = new ArrayList<>();
        while (m.find()) {
          matches.add(new int[] {m.start(), m.end()});
        }
        // find(int) from every start offset near boundaries
        int step = Math.max(1, input.length() / 16);
        for (int from = 0; from <= input.length(); from += step) {
          Matcher mFrom = pattern.matcher(input);
          boolean found = mFrom.find(from);
          int[] expected = firstMatchAtOrAfter(matches, from);
          if (expected == null) {
            assertThat(found).as("find(%d) for %s on %s", from, regex, input).isFalse();
          } else {
            assertThat(found).as("find(%d) for %s on %s", from, regex, input).isTrue();
            assertThat(mFrom.start()).isEqualTo(expected[0]);
            assertThat(mFrom.end()).isEqualTo(expected[1]);
          }
        }
        // matches() and lookingAt()
        boolean fullMatch = pattern.matcher(input).matches();
        boolean prefixMatch = pattern.matcher(input).lookingAt();
        if (fullMatch) {
          assertThat(prefixMatch).isTrue();
        }
        // results() agrees with find() loop
        List<int[]> streamMatches =
            pattern.matcher(input).results().map(r -> new int[] {r.start(), r.end()}).toList();
        assertThat(streamMatches).hasSameSizeAs(matches);
        for (int i = 0; i < matches.size(); i++) {
          assertThat(streamMatches.get(i)).containsExactly(matches.get(i));
        }
        // replaceFirst / replaceAll / split produce consistent results
        String replacedAll = pattern.matcher(input).replaceAll("X");
        String replacedFirst = pattern.matcher(input).replaceFirst("X");
        if (matches.isEmpty()) {
          assertThat(replacedAll).isEqualTo(input);
          assertThat(replacedFirst).isEqualTo(input);
        } else {
          assertThat(replacedFirst).isNotEqualTo(input);
        }
        assertThat(pattern.split(input, -1)).hasSize(matches.size() + 1);
      }
    }
  }

  @Test
  void regionBoundariesRespectFoldedMatches() {
    String input = "xx\u017fherloc\u212ayySHERLOCKzz";
    Pattern literal = Pattern.compile("(?iu)sherlock");
    Pattern anchored = Pattern.compile("(?iu)^sherlock");
    Pattern prefix = Pattern.compile("(?iu)sherlock\\w*");

    // Exact region around first match [2, 10)
    Matcher m = literal.matcher(input).region(2, 10);
    assertThat(m.matches()).isTrue();
    assertThat(m.start()).isEqualTo(2);
    assertThat(m.end()).isEqualTo(10);

    // Clipped at start [3, 10) misses first match
    Matcher clippedStart = literal.matcher(input).region(3, 10);
    assertThat(clippedStart.find()).isFalse();

    // Clipped at end [2, 9) misses first match
    Matcher clippedEnd = literal.matcher(input).region(2, 9);
    assertThat(clippedEnd.find()).isFalse();

    // Region spanning both matches [2, 20)
    Matcher both = literal.matcher(input).region(2, 20);
    assertThat(both.find()).isTrue();
    assertThat(both.start()).isEqualTo(2);
    assertThat(both.end()).isEqualTo(10);
    assertThat(both.find()).isTrue();
    assertThat(both.start()).isEqualTo(12);
    assertThat(both.end()).isEqualTo(20);
    assertThat(both.find()).isFalse();

    // Start-anchored in region
    Matcher anc = anchored.matcher(input).region(2, 20);
    assertThat(anc.lookingAt()).isTrue();
    assertThat(anc.start()).isEqualTo(2);
    assertThat(anc.end()).isEqualTo(10);
    assertThat(anc.find(3)).isFalse();

    // Prefix pattern in region
    Matcher pref = prefix.matcher(input).region(1, 11);
    assertThat(pref.find()).isTrue();
    assertThat(pref.start()).isEqualTo(2);
    assertThat(pref.end()).isEqualTo(11);
  }

  @Test
  void asciiCaseInsensitiveDoesNotFoldLongSOrKelvinSign() {
    Pattern asciiLiteral = Pattern.compile("(?i)sherlock");
    assertThat(asciiLiteral.matcher("\u017fherlock").find()).isFalse();
    assertThat(asciiLiteral.matcher("sherloc\u212a").find()).isFalse();
    assertThat(asciiLiteral.matcher("\u017fherlock").matches()).isFalse();
    assertThat(asciiLiteral.matcher("sherloc\u212a").lookingAt()).isFalse();
    assertThat(asciiLiteral.matcher("a\u017fherlockb").replaceAll("X"))
        .isEqualTo("a\u017fherlockb");

    Pattern asciiPrefix = Pattern.compile("(?i)sherlock\\s+\\w+");
    assertThat(asciiPrefix.matcher("\u017fherlock holmes").find()).isFalse();
    assertThat(asciiPrefix.matcher("sherloc\u212a holmes").find()).isFalse();
  }

  @Test
  void explicitExpectedSpansCoverUnicodeFoldVariantsAndCharSequences() {
    // Whole-pattern (?iu) literal across s/S/U+017F and k/K/U+212A (String and CharSequence).
    Pattern sherlock = Pattern.compile("(?iu)sherlock");
    String text = "prefix \u017fherloc\u212a and SHERLOCK";
    for (CharSequence seq : List.of(text, CharBuffer.wrap(text))) {
      Matcher m = sherlock.matcher(seq);
      assertThat(m.find()).isTrue();
      assertThat(m.start()).isEqualTo(7);
      assertThat(m.end()).isEqualTo(15);
      assertThat(m.group()).isEqualTo("\u017fherloc\u212a");
      assertThat(m.find()).isTrue();
      assertThat(m.start()).isEqualTo(20);
      assertThat(m.end()).isEqualTo(28);
      assertThat(m.find()).isFalse();
    }

    // Leading-expansion (?iu).*sherlock matches through the U+017F/U+212A variant.
    Pattern dotStarPattern = Pattern.compile("(?iu).*sherlock");
    Matcher dotStar = dotStarPattern.matcher("xx \u017fherloc\u212a yy");
    assertThat(dotStar.find()).isTrue();
    assertThat(dotStar.start()).isEqualTo(0);
    assertThat(dotStar.end()).isEqualTo(11);
    assertThat(dotStar.find(2)).isTrue();
    assertThat(dotStar.start()).isEqualTo(2);
    assertThat(dotStar.end()).isEqualTo(11);
    assertThat(dotStarPattern.matcher("xx \u017fherloc\u212a yy").replaceAll("X"))
        .isEqualTo("X yy");

    // (?iu) prefixes across s and k.
    Matcher https = Pattern.compile("(?iu)https://\\S+").matcher("visit http\u017f://example.com!");
    assertThat(https.find()).isTrue();
    assertThat(https.start()).isEqualTo(6);
    assertThat(https.end()).isEqualTo(26);

    Matcher kernel = Pattern.compile("(?iu)kernel\\d+").matcher("x \u212aernel42 y");
    assertThat(kernel.find()).isTrue();
    assertThat(kernel.start()).isEqualTo(2);
    assertThat(kernel.end()).isEqualTo(10);

    // Non-BMP simple-fold pair (Deseret U+10400/U+10401 <-> U+10428/U+10429).
    Matcher deseret =
        Pattern.compile("(?iu)\uD801\uDC00\uD801\uDC01").matcher("a\uD801\uDC28\uD801\uDC29b");
    assertThat(deseret.find()).isTrue();
    assertThat(deseret.start()).isEqualTo(1);
    assertThat(deseret.end()).isEqualTo(5);
  }

  @Test
  void asciiCaseInsensitivePreservesNonAsciiSpecialCasingLiterals() {
    // Under ASCII-only (?i), U+0130 must match U+0130 literally and never expand via Locale.ROOT
    // lowercasing to "i\u0307".
    Pattern dottedI = Pattern.compile("(?i)\u0130tem");
    assertThat(dottedI.matcher("\u0130tem").matches()).isTrue();
    assertThat(dottedI.matcher("\u0130TEM").find()).isTrue();
    assertThat(dottedI.matcher("i\u0307tem").find()).isFalse();

    Pattern wrapped = Pattern.compile("(?i)x\u0130:");
    assertThat(wrapped.matcher("x\u0130:").matches()).isTrue();
    assertThat(wrapped.matcher("X\u0130:").matches()).isTrue();
    assertThat(wrapped.matcher("xi\u0307:").matches()).isFalse();
    assertThat(wrapped.matcher("xi\u0307:").find()).isFalse();

    // ASCII-only (?i) with non-ASCII chars or work-budget exhaustion must never fold s/k to ſ/K.
    Pattern dottedIS = Pattern.compile("(?i)\u0130s");
    assertThat(dottedIS.matcher("\u0130S").find()).isTrue();
    assertThat(dottedIS.matcher("\u0130\u017f").find()).isFalse();
    assertThat(dottedIS.matcher("\u0130\u017f").matches()).isFalse();

    Pattern cjkSherlock = Pattern.compile("(?i)\u4e2dsherlock");
    assertThat(cjkSherlock.matcher("\u4e2dSHERLOCK").find()).isTrue();
    assertThat(cjkSherlock.matcher("\u4e2d\u017fherloc\u212a").find()).isFalse();

    Pattern mixedAscii = Pattern.compile("(?i)\u4e2d" + "k".repeat(12));
    String denseFalseAnchors = "k".repeat(8192) + "\u4e2d\u212a" + "k".repeat(11);
    assertThat(mixedAscii.matcher(denseFalseAnchors).find()).isFalse();
    Matcher afterFalseAnchors = mixedAscii.matcher(denseFalseAnchors + "\u4e2d" + "K".repeat(12));
    assertThat(afterFalseAnchors.find()).isTrue();
    assertThat(afterFalseAnchors.start()).isEqualTo(denseFalseAnchors.length());

    Pattern asciiSherlock = Pattern.compile("(?i)sherlock");
    assertThat(asciiSherlock.matcher("ck".repeat(20) + "\u017fherloc\u212a").find()).isFalse();
    assertThat(asciiSherlock.matcher("ck".repeat(20) + "SHERLOCK").find()).isTrue();
  }

  @Test
  void mixedUnicodeAndAsciiCaseFlagsPreserveExactSemantics() {
    Pattern mixedS = Pattern.compile("(?iu)test(?-u)s");
    assertThat(mixedS.matcher("te\u017fts").matches()).isTrue();
    assertThat(mixedS.matcher("te\u017ftS").matches()).isTrue();
    assertThat(mixedS.matcher("te\u017ft\u017f").matches()).isFalse();

    Pattern mixedK = Pattern.compile("(?iu)test(?-u)k");
    assertThat(mixedK.matcher("te\u017ftk").matches()).isTrue();
    assertThat(mixedK.matcher("te\u017ftK").matches()).isTrue();
    assertThat(mixedK.matcher("te\u017ft\u212a").matches()).isFalse();
  }

  @Test
  void longFoldedLiteralsAndMultilineAnchorsMatchAcrossVariants() {
    // 32 copies of "sherlock" (256 UTF-16 units) against 32 copies of "ſherlocK".
    Pattern longSherlock = Pattern.compile("(?iu)" + "sherlock".repeat(32));
    String foldedSherlock = "\u017fherloc\u212a".repeat(32);
    assertThat(longSherlock.matcher(foldedSherlock).matches()).isTrue();
    assertThat(longSherlock.matcher(foldedSherlock + "x").matches()).isFalse();
    assertThat(longSherlock.matcher(foldedSherlock + "x").lookingAt()).isTrue();
    assertThat(longSherlock.matcher(foldedSherlock.substring(0, 255) + "x").matches()).isFalse();
    assertThat(longSherlock.matcher("x" + foldedSherlock + "y").region(1, 257).matches()).isTrue();

    // 64 copies (512 UTF-16 units, past the OnePass limit).
    Pattern veryLongSherlock = Pattern.compile("(?iu)" + "sherlock".repeat(64));
    assertThat(veryLongSherlock.matcher("\u017fherloc\u212a".repeat(64)).matches()).isTrue();

    // Long non-ASCII folded literals (Cyrillic, Latin-1, and supplementary Deseret).
    String cyrLower = "\u0448\u0435\u0440\u043b\u043e\u043a";
    String cyrUpper = "\u0428\u0415\u0420\u041b\u041e\u041a";
    Pattern longCyrillic = Pattern.compile("(?iu)" + cyrLower.repeat(32));
    assertThat(longCyrillic.matcher(cyrUpper.repeat(32)).matches()).isTrue();
    assertThat(longCyrillic.matcher(cyrUpper.repeat(32) + "!").lookingAt()).isTrue();
    assertThat(longCyrillic.matcher(cyrUpper.repeat(32) + "x".repeat(300)).lookingAt()).isTrue();
    assertThat(longCyrillic.matcher(cyrUpper.repeat(31) + cyrLower + "!").matches()).isFalse();
    assertThat(longCyrillic.matcher("x" + cyrUpper.repeat(32) + "y").region(1, 193).matches())
        .isTrue();

    // Past the 256-char OnePass limit (64 * 6 = 384 chars -> DFA) and start-anchored find().
    Pattern veryLongCyrillic = Pattern.compile("(?iu)" + cyrLower.repeat(64));
    assertThat(veryLongCyrillic.matcher(cyrUpper.repeat(64)).matches()).isTrue();
    assertThat(veryLongCyrillic.matcher(cyrUpper.repeat(63) + "xxxxxx").matches()).isFalse();

    Pattern anchoredLongCyrillic = Pattern.compile("(?iu)^" + cyrLower.repeat(32));
    Matcher alc = anchoredLongCyrillic.matcher(cyrUpper.repeat(32) + " tail");
    assertThat(alc.find()).isTrue();
    assertThat(alc.start()).isEqualTo(0);
    assertThat(alc.end()).isEqualTo(192);
    assertThat(alc.find()).isFalse();
    assertThat(anchoredLongCyrillic.matcher("x" + cyrUpper.repeat(32)).find()).isFalse();

    Pattern longDeseret = Pattern.compile("(?iu)" + "\uD801\uDC00\uD801\uDC01".repeat(32));
    assertThat(longDeseret.matcher("\uD801\uDC28\uD801\uDC29".repeat(32)).matches()).isTrue();
    assertThat(
            longDeseret
                .matcher("\uD801\uDC28\uD801\uDC29".repeat(31) + "\uD801\uDC28\uD801x")
                .matches())
        .isFalse();

    // Multiline line-anchored (?imu)^ patterns must match Unicode fold partners after newlines,
    // including after dense non-line-start hits that trigger LineAnchor's line-stepping fallback.
    Pattern multilineSherlock = Pattern.compile("(?imu)^sherlock");
    Matcher ms = multilineSherlock.matcher("abc\n\u017fherloc\u212a\r\nSHERLOCK");
    assertThat(ms.find()).isTrue();
    assertThat(ms.start()).isEqualTo(4);
    assertThat(ms.end()).isEqualTo(12);
    assertThat(ms.find()).isTrue();
    assertThat(ms.start()).isEqualTo(14);
    assertThat(ms.end()).isEqualTo(22);
    assertThat(ms.find()).isFalse();

    Pattern multilineHttps = Pattern.compile("(?imu)^https://\\S+");
    Matcher mh = multilineHttps.matcher("http\u017f ".repeat(10) + "\nhttp\u017f://example.com\ny");
    assertThat(mh.find()).isTrue();
    assertThat(mh.group()).isEqualTo("http\u017f://example.com");

    // Fixed-offset exact suffix after folded s/k prefix.
    Pattern skAb = Pattern.compile("[sS\u017f][kK\u212a]ab");
    assertThat(skAb.matcher("sKxy ".repeat(100) + "ab").find()).isFalse();
    Matcher skHit = skAb.matcher("sKxy \u017f\u212aab end");
    assertThat(skHit.find()).isTrue();
    assertThat(skHit.start()).isEqualTo(5);
    assertThat(skHit.end()).isEqualTo(9);
  }

  private static int[] firstMatchAtOrAfter(List<int[]> matches, int from) {
    for (int[] match : matches) {
      if (match[0] >= from) {
        return match;
      }
    }
    return null;
  }
}

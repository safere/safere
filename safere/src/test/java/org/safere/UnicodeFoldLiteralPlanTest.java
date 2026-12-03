// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.CharBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.safere.MultiAnchorDescriptor.StartPlan;

/**
 * Internal plan, accelerator, and differential-vs-unaccelerated tests for UTF-16-width-preserving
 * {@code (?iu)} folded literals and prefixes.
 */
@DisabledForCrosscheck("inspects internal literal, start-plan, and engine-path APIs")
class UnicodeFoldLiteralPlanTest {

  private static final EnginePathOptions UNACCELERATED =
      EnginePathOptions.builder().literalFastPaths(false).startAcceleration(false).build();

  @Test
  void wholePatternUnicodeFoldLiteralsUseLiteralPreparedRunnerForString() {
    Pattern sherlock = Pattern.compile("(?iu)sherlock");
    assertThat(sherlock.literalMatch()).isEqualTo("sherlock");
    assertThat(sherlock.literalFoldCase()).isTrue();
    assertThat(sherlock.literalUnicodeFold()).isTrue();
    assertThat(sherlock.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(sherlock.preparedMatchRunner(true))
        .isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(sherlock.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    StringStartAccelerator.UnicodeCaseInsensitiveLiteral start =
        (StringStartAccelerator.UnicodeCaseInsensitiveLiteral) sherlock.stringStartAccelerator();
    assertThat(start.classHashChain()).isSameAs(sherlock.matchDescriptor().classHashChain());
    assertThat(sherlock.literalMatchUtf8()).isNull();
    // UTF-8 delegates folded literals to the fallback engine, so reverse DFA stays enabled.
    assertThat(sherlock.canUseReverseDfa()).isTrue();
    // UTF-8 stays gated on utf8Width equality and falls back to CharClass.
    assertThat(sherlock.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.CharClass.class);
    // ASCII-only-fold anchor skips s/k and selects an ASCII character without non-ASCII partners.
    assertThat(RarityOracle.rarestAsciiOnlyFoldOffset("https://", 8)).isEqualTo(6); // '/'
    assertThat(RarityOracle.rarestAsciiOnlyFoldOffset("sk", 2)).isEqualTo(-1);
    assertThat(RarityOracle.rarestAsciiOnlyFoldOffset("Шерлок", 6)).isEqualTo(-1);

    Pattern hello = Pattern.compile("(?iu)hello");
    assertThat(hello.literalMatch()).isEqualTo("hello");
    assertThat(hello.literalFoldCase()).isTrue();
    assertThat(hello.literalUnicodeFold()).isFalse();
    assertThat(hello.preparedMatchRunner(false)).isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(hello.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.CaseInsensitiveLiteral.class);
    assertThat(hello.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.CaseInsensitiveLiteral.class);

    Pattern nonBmp = Pattern.compile("(?iu)\uD801\uDC00\uD801\uDC01");
    assertThat(nonBmp.literalMatch()).isEqualTo("\uD801\uDC28\uD801\uDC29");
    assertThat(nonBmp.literalFoldCase()).isTrue();
    assertThat(nonBmp.literalUnicodeFold()).isTrue();
    assertThat(nonBmp.preparedMatchRunner(false)).isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(nonBmp.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(nonBmp.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.UnicodeCaseInsensitiveLiteral.class);
  }

  @Test
  void unicodeFoldPrefixesAccelerateStringAcrossSkWhileGatingUtf8OnWidth() {
    Pattern https = Pattern.compile("(?iu)https://\\S+");
    assertThat(https.startPlan()).isInstanceOf(StartPlan.Literal.class);
    StartPlan.Literal httpsPlan = (StartPlan.Literal) https.startPlan();
    assertThat(httpsPlan.prefix()).isEqualTo("https://");
    assertThat(httpsPlan.foldCase()).isTrue();
    assertThat(httpsPlan.unicodeFold()).isTrue();
    assertThat(httpsPlan.utf8Compatible()).isFalse();
    assertThat(https.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(https.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.CaseInsensitiveLiteral.class);
    assertThat(
            ((Utf8StartAccelerator.CaseInsensitiveLiteral) https.utf8StartAccelerator()).prefix())
        .isEqualTo("http");

    Pattern kernel = Pattern.compile("(?iu)kernel\\d+");
    assertThat(kernel.startPlan()).isInstanceOf(StartPlan.Literal.class);
    StartPlan.Literal kernelPlan = (StartPlan.Literal) kernel.startPlan();
    assertThat(kernelPlan.prefix()).isEqualTo("kernel");
    assertThat(kernelPlan.unicodeFold()).isTrue();
    assertThat(kernelPlan.utf8Compatible()).isFalse();
    assertThat(kernel.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(kernel.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.CharClass.class);

    // 'i' has Unicode closure {I, i, U+0130, U+0131}, so the prefix stops before 'i'.
    Pattern kelvin = Pattern.compile("(?iu)kelvin\\d+");
    assertThat(kelvin.startPlan()).isInstanceOf(StartPlan.Literal.class);
    assertThat(((StartPlan.Literal) kelvin.startPlan()).prefix()).isEqualTo("kelv");

    Pattern angstrom = Pattern.compile("(?iu)\u00e5land\\d+");
    assertThat(angstrom.startPlan()).isInstanceOf(StartPlan.Literal.class);
    assertThat(angstrom.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(angstrom.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.CharClass.class);
  }

  @Test
  void wideLeadingExpansionDoesNotSearchForAFoldedCharacterClassInUtf8() {
    Pattern pattern = Pattern.compile("(?iu).*sherlock");
    assertThat(pattern.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
    assertThat(pattern.utf8StartAccelerator()).isNull();
  }

  @Test
  void utf8KeepsFixedOffsetFilterWhenFoldedStringPrefixShrinks() {
    // [sSſ][kKK]ab: String uses folded prefix "sk", while UTF-8 shrinks "sk" to a single class
    // and must keep FixedOffset("ab") without a duplicate whole-input "ab" reject scan.
    Pattern skAb = Pattern.compile("[sS\u017f][kK\u212a]ab");
    assertThat(skAb.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(skAb.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.FixedOffset.class);
    Utf8StartAccelerator.FixedOffset skAbUtf8 =
        (Utf8StartAccelerator.FixedOffset) skAb.utf8StartAccelerator();
    assertThat(skAbUtf8.fixedOffset().literal()).isEqualTo("ab");
    assertThat(skAbUtf8.fixedOffset().minOffset()).isEqualTo(2);
    assertThat(skAbUtf8.fixedOffset().maxOffset()).isEqualTo(2);
    assertThat(skAb.findPlan().utf8Reject()).isNull();
    assertThat(skAb.findPlan().stringReject()).isInstanceOf(RejectPrefilter.Literal.class);

    // [aA][sSſ][kKK]ab: UTF-8 uniform prefix "a" is poisonous, so UTF-8 keeps FixedOffset("ab").
    Pattern askAb = Pattern.compile("[aA][sS\u017f][kK\u212a]ab");
    assertThat(askAb.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(askAb.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.FixedOffset.class);
    assertThat(
            ((Utf8StartAccelerator.FixedOffset) askAb.utf8StartAccelerator())
                .fixedOffset()
                .literal())
        .isEqualTo("ab");
    assertThat(askAb.findPlan().utf8Reject()).isNull();

    // [aA][bB][sSſ][kKK][qQ]xy: UTF-8 trimmed prefix "ab" loses selectivity to FixedOffset("xy").
    Pattern abskqXy = Pattern.compile("[aA][bB][sS\u017f][kK\u212a][qQ]xy");
    assertThat(abskqXy.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(abskqXy.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.FixedOffset.class);
    assertThat(
            ((Utf8StartAccelerator.FixedOffset) abskqXy.utf8StartAccelerator())
                .fixedOffset()
                .literal())
        .isEqualTo("xy");

    // [qQ][zZ][sSſ][kKK]ab: UTF-8 trimmed prefix "qz" still beats FixedOffset("ab").
    Pattern qzskAb = Pattern.compile("[qQ][zZ][sS\u017f][kK\u212a]ab");
    assertThat(qzskAb.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.CaseInsensitiveLiteral.class);
    assertThat(
            ((Utf8StartAccelerator.CaseInsensitiveLiteral) qzskAb.utf8StartAccelerator()).prefix())
        .isEqualTo("qz");

    // End-anchored suffix is preserved in UTF-8 reject while dropping the covered literal reject.
    Pattern skAbEnd = Pattern.compile("[sS\u017f][kK\u212a]ab.*cd$");
    assertThat(skAbEnd.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.FixedOffset.class);
    assertThat(skAbEnd.findPlan().utf8Reject())
        .isInstanceOf(RejectPrefilter.EndAnchoredSuffix.class);

    // With startAcceleration disabled, UTF-8 retains its literal reject prefilter.
    Pattern skAbNoStart =
        Pattern.compile(
            "[sS\u017f][kK\u212a]ab",
            0,
            EnginePathOptions.builder().startAcceleration(false).build());
    assertThat(skAbNoStart.findPlan().utf8Reject()).isInstanceOf(RejectPrefilter.Literal.class);

    // Poisonous trimmed UTF-8 prefix without a fixed-offset literal stays unaccelerated on UTF-8.
    Pattern askWord = Pattern.compile("(?iu)as\\w+");
    assertThat(askWord.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.UnicodeCaseInsensitiveLiteral.class);
    assertThat(askWord.utf8StartAccelerator()).isNull();

    // Fixed-offset UTF-8 fallback works with word boundaries and under wide leading expansions.
    Pattern wbSkAb = Pattern.compile("\\b[sS\u017f][kK\u212a]ab");
    assertThat(wbSkAb.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.FixedOffset.class);
    Pattern dotStarSkAb = Pattern.compile(".*[sS\u017f][kK\u212a]ab");
    assertThat(dotStarSkAb.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);

    // Verify exact UTF-8 and String matching on decoy and multibyte hits.
    String decoy = "sKxy ".repeat(200) + "ab";
    assertThat(skAb.matcher(decoy).find()).isFalse();
    assertThat(skAb.matcher(Utf8Input.validated(decoy.getBytes(UTF_8))).find()).isFalse();
    assertThat(skAb.find(Utf8Input.validated(decoy.getBytes(UTF_8)))).isFalse();
    for (String hit : List.of("skab", "SKab", "\u017f\u212aab", "s\u212aab", "\u017fKab")) {
      String full = "sKxy " + hit + " tail";
      Matcher sm = skAb.matcher(full);
      assertThat(sm.find()).as("String %s", hit).isTrue();
      assertThat(sm.group()).isEqualTo(hit);
      byte[] bytes = full.getBytes(UTF_8);
      Utf8Matcher um = skAb.matcher(Utf8Input.validated(bytes));
      assertThat(um.find()).as("UTF-8 %s", hit).isTrue();
      assertThat(new String(bytes, um.start(), um.end() - um.start(), UTF_8)).isEqualTo(hit);
    }
  }

  @Test
  void multilineLineAnchorDoesNotDropUnicodeFoldPartners() {
    Pattern pattern = Pattern.compile("(?imu)^sherlock");
    assertThat(pattern.startPlan()).isInstanceOf(StartPlan.LineAnchor.class);
    assertThat(((StartPlan.LineAnchor) pattern.startPlan()).innerPlan())
        .isInstanceOf(StartPlan.CharClass.class);

    Pattern https = Pattern.compile("(?imu)^https://\\S+");
    assertThat(https.startPlan()).isInstanceOf(StartPlan.LineAnchor.class);
    assertThat(((StartPlan.LineAnchor) https.startPlan()).innerPlan())
        .isEqualTo(new StartPlan.Literal("http", true));
    String denseHttps = "http\u017f ".repeat(10) + "\nhttp\u017f://example.com\n";
    assertThat(https.matcher(denseHttps).find()).isTrue();
    assertThat(https.matcher(Utf8Input.validated(denseHttps.getBytes(UTF_8))).find()).isTrue();
    String input = "intro\n\u017fherloc\u212a\nother\nSHERLOCK";
    Matcher m = pattern.matcher(input);
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo(6);
    assertThat(m.end()).isEqualTo(14);
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo(21);
    assertThat(m.end()).isEqualTo(29);
    assertThat(m.find()).isFalse();

    byte[] utf8Bytes = input.getBytes(UTF_8);
    Utf8Matcher um = pattern.matcher(Utf8Input.validated(utf8Bytes));
    assertThat(um.find()).isTrue();
    assertThat(new String(utf8Bytes, um.start(), um.end() - um.start(), UTF_8))
        .isEqualTo("\u017fherloc\u212a");
    assertThat(um.find()).isTrue();
    assertThat(new String(utf8Bytes, um.start(), um.end() - um.start(), UTF_8))
        .isEqualTo("SHERLOCK");
    assertThat(um.find()).isFalse();
  }

  @Test
  void longNonAsciiFoldedLiteralUsesCompiledWholeMatchEngineWhileKeepingLazyFind() {
    String unit = "\u0448\u0435\u0440\u043b\u043e\u043a"; // "шерлок"
    String upper = "\u0428\u0415\u0420\u041b\u041e\u041a"; // "ШЕРЛОК"
    Pattern longNonAscii = Pattern.compile("(?iu)" + unit.repeat(32));
    assertThat(longNonAscii.literalUnicodeFold()).isTrue();
    assertThat(longNonAscii.onePassAnalyzed()).isFalse();
    // find() does not eagerly build OnePass.
    assertThat(longNonAscii.matcher("prefix " + upper.repeat(32)).find()).isTrue();
    assertThat(longNonAscii.onePassAnalyzed()).isFalse();
    // Wrong-length matches() rejects in O(1) without building OnePass.
    assertThat(longNonAscii.matcher(upper.repeat(31)).matches()).isFalse();
    assertThat(longNonAscii.onePassAnalyzed()).isFalse();
    // Same-length matches() delegates to the compiled whole-match engine (OnePass).
    assertThat(longNonAscii.matcher(upper.repeat(32)).matches()).isTrue();
    assertThat(longNonAscii.onePassAnalyzed()).isTrue();
    assertThat(longNonAscii.matcher(upper.repeat(31) + "x".repeat(6)).matches()).isFalse();

    // Short literals with <= 3 non-ASCII code points stay direct without building OnePass;
    // >= 4 non-ASCII code points delegate to OnePass.
    Pattern threeNonAscii = Pattern.compile("(?iu)\u0448\u0435\u0440");
    assertThat(threeNonAscii.matcher("\u0428\u0415\u0420").matches()).isTrue();
    assertThat(threeNonAscii.onePassAnalyzed()).isFalse();

    Pattern fourNonAscii = Pattern.compile("(?iu)\u0448\u0435\u0440\u043b");
    assertThat(fourNonAscii.matcher("\u0428\u0415\u0420\u041b").matches()).isTrue();
    assertThat(fourNonAscii.onePassAnalyzed()).isTrue();

    Pattern cafes = Pattern.compile("(?iu)caf\u00e9s");
    assertThat(cafes.matcher("CAF\u00c9\u017f").matches()).isTrue();
    assertThat(cafes.onePassAnalyzed()).isFalse();

    // Long non-ASCII literals on UTF-8 must bypass the UTF-16 char-length pre-check.
    Utf8Input longNonAsciiUtf8 = Utf8Input.validated(upper.repeat(32).getBytes(UTF_8));
    assertThat(longNonAscii.matcher(longNonAsciiUtf8).matches()).isTrue();
    assertThat(longNonAscii.matcher(longNonAsciiUtf8).lookingAt()).isTrue();
    Pattern longDeseret = Pattern.compile("(?iu)" + "\uD801\uDC00\uD801\uDC01".repeat(32));
    Utf8Input longDeseretUtf8 =
        Utf8Input.validated("\uD801\uDC28\uD801\uDC29".repeat(32).getBytes(UTF_8));
    assertThat(longDeseret.matcher(longDeseretUtf8).matches()).isTrue();

    // Long ASCII+s/k literals also stay direct in Utf16 without building OnePass.
    Pattern longSherlock = Pattern.compile("(?iu)" + "sherlock".repeat(32));
    assertThat(longSherlock.matcher("\u017fherloc\u212a".repeat(32)).matches()).isTrue();
    assertThat(longSherlock.onePassAnalyzed()).isFalse();
  }

  @Test
  void simpleFoldAsciiBoundaryAndUtf16RegionMatchesInvariantsHold() {
    // Verify Utf16's ASCII<->non-ASCII simple-fold fast path matches Inst.simpleFold exhaustively.
    for (int cp = 0; cp < 128; cp++) {
      int folded = Inst.simpleFold(cp);
      while (folded != cp) {
        if (folded >= 128) {
          boolean expectedSk =
              ((cp | 0x20) == 's' && folded == 0x017F) || ((cp | 0x20) == 'k' && folded == 0x212A);
          assertThat(expectedSk)
              .as("Unexpected non-ASCII simpleFold partner U+%04X for ASCII U+%04X", folded, cp)
              .isTrue();
        }
        folded = Inst.simpleFold(folded);
      }
    }

    // Opaque region boundary ending on a high surrogate must not read past the region end,
    // and starting on a low surrogate must not read before the region start.
    String surrogateText = "a\uD801\uDC00b";
    StringRegionInputScanner splitRegion = new StringRegionInputScanner(surrogateText, 0, 2);
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(splitRegion, 0, "a\uD801")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(splitRegion, 0, "a\uD801\uDC00")).isFalse();
    StringRegionInputScanner lowSurrogateStart = new StringRegionInputScanner(surrogateText, 2, 4);
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(lowSurrogateStart, 0, "\uDC00b")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(surrogateText, 0, "a\uD801")).isFalse();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(surrogateText, 0, "a\uD801\uDC28")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("a\uD801x", 0, "a\uD801")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("\u017fherloc\u212a", 0, "sherlock")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("sherlock", 0, "\u017fherloc\u212a")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("\u0130tem", 0, "item")).isFalse();
    // Cross-UTF-16-width simple-fold pair (U+1E9E <-> U+1DF95) must not match.
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("\uD837\uDF95", 0, "\u1E9E")).isFalse();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase("\u1E9E", 0, "\uD837\uDF95")).isFalse();
    // Generic CharSequence overload agrees on out-of-bounds empty pattern and valid matches.
    CharBuffer buf = CharBuffer.wrap("\u017fherloc\u212a");
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(buf, 0, "sherlock")).isTrue();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(buf, -1, "")).isFalse();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(buf, 99, "")).isFalse();
    assertThat(Utf16.regionMatchesUnicodeIgnoreCase(buf, 0, "")).isTrue();
  }

  @Test
  void nonSimpleFoldClosuresAndMixedFlagsAreRejected() {
    // 'i' has Unicode closure {I, i, U+0130, U+0131} which is not an Inst.simpleFold cycle.
    Pattern item = Pattern.compile("(?iu)item");
    assertThat(item.literalMatch()).isNull();
    Pattern itemPrefix = Pattern.compile("(?iu)item.*");
    assertThat(itemPrefix.startPlan()).isNotInstanceOf(StartPlan.Literal.class);

    // Mixed (?iu) + ASCII-only (?-u) on s/k must not be treated as Unicode-folded.
    assertThat(Pattern.compile("(?iu)test(?-u)s").literalMatch()).isNull();
    assertThat(Pattern.compile("(?iu)test(?-u)k").literalMatch()).isNull();

    // ASCII-only (?i) keeps unicodeFold=false.
    Pattern ascii = Pattern.compile("(?i)sherlock");
    assertThat(ascii.literalFoldCase()).isTrue();
    assertThat(ascii.literalUnicodeFold()).isFalse();
    assertThat(ascii.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.CaseInsensitiveLiteral.class);
  }

  @Test
  void acceleratedPathsAgreeWithUnacceleratedBaselineOnStringAndUtf8() {
    List<String> patterns =
        List.of(
            "(?iu)sherlock",
            "(?iu)kelvin",
            "(?iu)https://\\S+",
            "(?iu)sherlock\\s+\\w+",
            "(?iu)^sherlock",
            "(?iu)sk",
            "(?iu)key",
            "(?iu)caf\u00e9s",
            "(?iu)\u00e5land",
            "(?iu)\uD801\uDC00\uD801\uDC01",
            "(?iu)\uD801\uDC00s",
            "(?iu)test(?-u)s",
            "(?i)sherlock");
    List<String> inputs =
        List.of(
            "prefix \u017fherloc\u212a holmes and SHERLOCK HOLMES",
            "visit http\u017f://example.com and HTTPS://example.org",
            "\u212aelvin42 KELVIN99 sk \u017f\u212a \u212aey CAF\u00c9\u017f \u212bLAND",
            "\uD801\uDC28\uD801\uDC29 \uD801\uDC00\uD801\uDC29 te\u017fts te\u017ft\u017f",
            "x\uD801\uDC28\u017f x\uD801\uDC00S",
            // Dense false-prefix input to exercise ClassHashChain work-budget KMP fallback.
            "sherloc".repeat(200) + "\u017fherloc\u212a" + "sherloc".repeat(50));

    for (String regex : patterns) {
      Pattern fast = Pattern.compile(regex);
      Pattern base = Pattern.compile(regex, 0, UNACCELERATED);
      for (String input : inputs) {
        // String find sequence
        Matcher fm = fast.matcher(input);
        Matcher bm = base.matcher(input);
        while (true) {
          boolean expected = bm.find();
          assertThat(fm.find()).as("String find %s", regex).isEqualTo(expected);
          if (!expected) {
            break;
          }
          assertThat(fm.start()).isEqualTo(bm.start());
          assertThat(fm.end()).isEqualTo(bm.end());
        }
        assertThat(fast.matcher(input).matches()).isEqualTo(base.matcher(input).matches());
        assertThat(fast.matcher(input).lookingAt()).isEqualTo(base.matcher(input).lookingAt());
        assertThat(fast.matcher(input).replaceAll("R"))
            .isEqualTo(base.matcher(input).replaceAll("R"));

        // UTF-8 find sequence and matcher-free find
        Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
        assertThat(fast.find(utf8))
            .as("UTF-8 find(Utf8Input) %s", regex)
            .isEqualTo(base.find(utf8));
        Utf8Matcher ufm = fast.matcher(utf8);
        Utf8Matcher ubm = base.matcher(utf8);
        while (true) {
          boolean expected = ubm.find();
          assertThat(ufm.find()).as("UTF-8 find %s", regex).isEqualTo(expected);
          if (!expected) {
            break;
          }
          assertThat(ufm.start()).isEqualTo(ubm.start());
          assertThat(ufm.end()).isEqualTo(ubm.end());
        }
      }
    }
  }
}

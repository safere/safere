// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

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

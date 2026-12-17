// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Candidate-start policy for scalar programs containing grapheme-boundary assertions. */
class GraphemeBoundarySearchTest {
  @ParameterizedTest
  @ValueSource(strings = {"*", "*?", "+", "+?"})
  void leadingRepetitionPreservesExplicitLowSurrogateCursor(String quantifier) {
    String regex = "(\\uDC4D" + quantifier + ")([ab])(\\b{g})";
    Matcher matcher = Pattern.compile(regex).matcher("\uD83D\uDC4Da\uD83D\uDC4Db");
    assertThat(matcher.find(1)).isTrue();
    assertThat(matcher.start()).isEqualTo(1);
    assertThat(matcher.end()).isEqualTo(3);
    assertThat(matcher.group(1)).isEqualTo("\uDC4D");
    assertThat(matcher.start(1)).isEqualTo(1);
    assertThat(matcher.end(1)).isEqualTo(2);
    assertThat(matcher.group(2)).isEqualTo("a");
    assertThat(matcher.group(3)).isEmpty();

    // Later candidates must still advance by code point past the intact second pair.
    boolean nullable = quantifier.startsWith("*");
    assertThat(matcher.find()).isEqualTo(nullable);
    if (nullable) {
      assertThat(matcher.start()).isEqualTo(5);
      assertThat(matcher.end()).isEqualTo(6);
      assertThat(matcher.group(1)).isEmpty();
      assertThat(matcher.group(2)).isEqualTo("b");
      assertThat(matcher.find()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"*", "*?", "+", "+?"})
  void leadingRepetitionPreservesLowSurrogateRegionStarts(String quantifier) {
    String regex = "(\\uDC4D" + quantifier + ")([ab])(\\b{g})";
    for (boolean transparent : new boolean[] {false, true}) {
      for (boolean anchoring : new boolean[] {false, true}) {
        Matcher matcher =
            Pattern.compile(regex)
                .matcher("\uD83D\uDC4Da\uD83D\uDC4Db")
                .region(1, 5)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isEqualTo(1);
        assertThat(matcher.end()).isEqualTo(3);
        assertThat(matcher.group(1)).isEqualTo("\uDC4D");
        assertThat(matcher.group(2)).isEqualTo("a");
        assertThat(matcher.group(3)).isEmpty();
        assertThat(matcher.find()).isFalse();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\p{Cs}", "[\\uDC00-\\uDFFF]", "\\uDC4D"})
  void trailingBoundaryDoesNotIntroduceStartsInsideSurrogatePairs(String scalar) {
    String input = "\uD83D\uDC4D\uD83D\uDC4D";
    Matcher matcher = Pattern.compile("(" + scalar + ")(\\b{g})").matcher(input);
    assertThat(matcher.find()).isFalse();

    // An explicitly requested UTF-16 search position can still begin at a low surrogate.
    assertThat(matcher.find(1)).isTrue();
    assertThat(matcher.start(1)).isEqualTo(1);
    assertThat(matcher.end(1)).isEqualTo(2);
    assertThat(matcher.start(2)).isEqualTo(2);
    assertThat(matcher.end(2)).isEqualTo(2);
    assertThat(matcher.find()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\p{Cs}", "[\\uDC00-\\uDFFF]", "\\uDC4D"})
  void trailingBoundaryPreservesStandaloneSurrogatesAndRegionStarts(String scalar) {
    String regex = "(" + scalar + ")(\\b{g})";
    Matcher matcher = Pattern.compile(regex).matcher("\uD83D\uDC4D\uDC4D");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(2);
    assertThat(matcher.end()).isEqualTo(3);
    assertThat(matcher.group(1)).isEqualTo("\uDC4D");
    assertThat(matcher.group(2)).isEmpty();
    assertThat(matcher.find()).isFalse();

    for (boolean transparent : new boolean[] {false, true}) {
      matcher =
          Pattern.compile(regex)
              .matcher("\uD83D\uDC4D\uD83D\uDC4D")
              .region(1, 4)
              .useTransparentBounds(transparent);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.start()).isEqualTo(1);
      assertThat(matcher.end()).isEqualTo(2);
      assertThat(matcher.group(1)).isEqualTo("\uDC4D");
      assertThat(matcher.group(2)).isEmpty();
      assertThat(matcher.find()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\X?[\\uDC00]",
        "\\X?[\\uDC00]|foo",
        "foo|\\X?[\\uDC00]",
        "[\\uDC00]\\X?",
        "\\X?\\p{Cs}",
        "(?:\\Xz)|(?:\\p{Cs})"
      })
  void graphemeClusterDoesNotStartCandidatesInsideSurrogatePairs(String regex) {
    String input = "\uD800\uDC00";
    Pattern pattern = Pattern.compile(regex);
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isFalse();
    assertThat(pattern.split(input)).containsExactly(input);
    assertThat(pattern.splitAsStream(input).toList()).containsExactly(input);

    // An explicitly requested UTF-16 search position can still begin at a low surrogate.
    assertThat(matcher.find(1)).isTrue();
    assertThat(matcher.start()).isEqualTo(1);
    assertThat(matcher.end()).isEqualTo(2);
    assertThat(matcher.find()).isFalse();

    // A standalone trailing low surrogate after an intact pair is still matched.
    String withStandalone = "\uD800\uDC00\uDC00";
    Matcher trailing = pattern.matcher(withStandalone);
    assertThat(trailing.find()).isTrue();
    assertThat(trailing.end()).isEqualTo(3);
  }

  @Test
  void sourcePatternDeterminesGraphemeCandidateStartPolicy() {
    String flag = "\uD83C\uDDFA\uD83C\uDDF8";

    // Dot does not trigger supplementary stepping, so .z|\X\X finds the low-half start at [1, 4).
    for (String regex :
        new String[] {
          ".z|\\X\\X",
          "\\X\\X|\\uDC00z",
          "\\X\\X|(?iu)ab",
          "\\X\\X|(?iu)[ab]",
          "\\X\\X|\\p{ASCII}",
          "\\X\\X|(?U)\\p{ASCII}",
          "\\X\\X|\\p{IsASCII}",
          "\\X\\X|\\p{L1}",
          "\\X\\X|(?U)\\p{gc=Digit}",
          "\\X\\X|\\d",
        }) {
      Matcher matcher = Pattern.compile(regex).matcher(flag);
      assertThat(matcher.find()).as(regex).isTrue();
      assertThat(matcher.start()).as(regex).isEqualTo(1);
      assertThat(matcher.end()).as(regex).isEqualTo(4);
    }

    // Class intersections, zero-count repeats, negated classes, Unicode properties, and standalone
    // surrogate/supplementary atoms trigger supplementary stepping from the source pattern.
    for (String regex :
        new String[] {
          "\\X\\X|[\\D&&a]",
          "\\X\\X|[\\uDC00]{0}z",
          "\\X\\X|\\uDC00{0}z",
          "\\X\\X|\\uDC00z{0}",
          "\\X\\X|[\\uDC00]z",
          "\\X\\X|(?iu)a",
          "\\X\\X|(?iu)[k]",
          "\\X\\X|(?iu)[[s]&&[a]]",
          "\\X\\X|(?iu)[\\u00FF]{0}z",
          "\\X\\X|(?i)[a-z]",
          "\\X\\X|\\p{L}",
          "\\X\\X|\\p{IsDigit}",
          "\\X\\X|\\p{LD}",
          "\\X\\X|(?U)\\d",
        }) {
      Matcher matcher = Pattern.compile(regex).matcher(flag);
      assertThat(matcher.find()).as(regex).isFalse();
    }
  }

  @Test
  void supplementaryGraphemePolicyAppliesAtRegionEnd() {
    String flag = "\uD83C\uDDFA\uD83C\uDDF8";
    Pattern pattern = Pattern.compile("\\X\\X|[\\uDC00]z|$");

    Matcher regionZeroToOne = pattern.matcher(flag).region(0, 1);
    assertThat(regionZeroToOne.find()).isFalse();

    // The initial search position remains eligible, including an explicit find(1) or region(1, 1).
    Matcher explicitFind = pattern.matcher(flag);
    assertThat(explicitFind.find(1)).isTrue();
    assertThat(explicitFind.start()).isEqualTo(1);
    assertThat(explicitFind.end()).isEqualTo(4);

    Matcher regionOneToOne = pattern.matcher(flag).region(1, 1);
    assertThat(regionOneToOne.find()).isTrue();
    assertThat(regionOneToOne.start()).isEqualTo(1);
    assertThat(regionOneToOne.end()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\X?\\uDC00z", "\\uDC00z\\X?", "\\X?(\\uDC00z|a)", "(\\uDC00z|a)\\X?"})
  void stringShortcutsMatchEscapedLowSurrogateSlicesConsistently(String regex) {
    String input = "\uD800\uDC00z";
    Pattern pattern = Pattern.compile(regex);

    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(1);
    assertThat(matcher.end()).isEqualTo(3);
    assertThat(matcher.find()).isFalse();

    Matcher opaqueRegion = pattern.matcher(input + "!").region(0, 3);
    assertThat(opaqueRegion.find()).isTrue();
    assertThat(opaqueRegion.start()).isEqualTo(1);
    assertThat(opaqueRegion.end()).isEqualTo(3);

    assertThat(pattern.matcher("bbbbbbbb").find()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\X?\\uDC00z", "\\X?(\\uDC00z|b)"})
  void opaqueClassScanRechecksSurrogatePairsAtMovingEdges(String regex) {
    Matcher matcher = Pattern.compile(regex).matcher("x😀\uD800\uDC00z😀\uD800\uDC00z!");
    assertThat(matcher.region(1, 4).find()).isFalse();
    assertThat(matcher.region(1, 6).find()).isTrue();
    assertThat(matcher.start()).isEqualTo(4);
    assertThat(matcher.end()).isEqualTo(6);
    assertThat(matcher.region(6, 11).find()).isTrue();
    assertThat(matcher.start()).isEqualTo(9);
    assertThat(matcher.end()).isEqualTo(11);
    assertThat(matcher.region(1, 11).find()).isTrue();
    assertThat(matcher.start()).isEqualTo(4);
  }
}

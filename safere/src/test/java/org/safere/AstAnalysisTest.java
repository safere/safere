// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class AstAnalysisTest {

  @Test
  void nullRegexpYieldsSafeDefaults() {
    AstAnalysis analysis = AstAnalysis.analyze(null);
    assertThat(analysis.hasLazy()).isFalse();
    assertThat(analysis.hasAlt()).isFalse();
    assertThat(analysis.hasNullableAlt()).isFalse();
    assertThat(analysis.canMatchEmpty()).isTrue();
    assertThat(analysis.hasUserCaptures()).isFalse();
    assertThat(analysis.minMatchLength()).isEqualTo(0);
    assertThat(analysis.namedGroups()).isEmpty();
    EnumSet<PatternFeature> features = EnumSet.noneOf(PatternFeature.class);
    analysis.addFeaturesTo(features);
    assertThat(features).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "'a+b', false, false, false, false, 2",
    "'a+?b', true, false, false, false, 2",
    "'a|b', false, true, false, false, 1",
    "'a|', false, true, true, true, 0",
    "'(a|b)?', false, true, false, true, 0",
    "'(?:get|post)', false, true, false, false, 3",
    "'(?:get|post|)', false, true, true, true, 0",
    "'a{3,5}', false, false, false, false, 3",
    "'a{3,5}?', true, false, false, false, 3",
    "'.*', false, false, false, true, 0",
    "'.+', false, false, false, false, 1",
    "'^$', false, false, false, true, 0",
    "'\\b', false, false, false, true, 0",
  })
  void structuralAnalysisFlags(
      String regex,
      boolean hasLazy,
      boolean hasAlt,
      boolean hasNullableAlt,
      boolean canMatchEmpty,
      int minMatchLength) {
    Regexp re = Parser.parse(regex, Pattern.toParseFlags(0));
    AstAnalysis analysis = AstAnalysis.analyze(re);

    assertThat(analysis.hasLazy()).isEqualTo(hasLazy);
    assertThat(analysis.hasAlt()).isEqualTo(hasAlt);
    assertThat(analysis.hasNullableAlt()).isEqualTo(hasNullableAlt);
    assertThat(analysis.canMatchEmpty()).isEqualTo(canMatchEmpty);
    assertThat(analysis.minMatchLength()).isEqualTo(minMatchLength);
  }

  @Test
  void namedGroupsAndUserCaptures() {
    Regexp re =
        Parser.parse("(?<year>\\d{4})-(?<month>\\d{2})-(?:\\d{2})", Pattern.toParseFlags(0));
    AstAnalysis analysis = AstAnalysis.analyze(re);

    assertThat(analysis.hasUserCaptures()).isTrue();
    assertThat(analysis.namedGroups()).isEqualTo(Map.of("year", 1, "month", 2));
  }

  @Test
  void nulLiteralConsumesOneCodePoint() {
    Regexp re = Parser.parse("\\x00", Pattern.toParseFlags(0));

    AstAnalysis analysis = AstAnalysis.analyze(re);

    assertThat(analysis.canMatchEmpty()).isFalse();
    assertThat(analysis.minMatchLength()).isEqualTo(1);

    PatternAnalysis publicAnalysis = Pattern.compile("\\x00|a").analysis();
    assertThat(publicAnalysis.features())
        .doesNotContain(PatternFeature.NULLABLE, PatternFeature.NULLABLE_ALTERNATION);
    assertThat(publicAnalysis.capabilities()).contains(PatternCapability.ONE_PASS_PRIMARY);
  }

  @ParameterizedTest
  @ValueSource(strings = {"abc", "(?:abc)", "a[0-9]c", "^abc$"})
  void patternsWithoutUserCaptures(String regex) {
    Regexp re = Parser.parse(regex, Pattern.toParseFlags(0));
    AstAnalysis analysis = AstAnalysis.analyze(re);

    assertThat(analysis.hasUserCaptures()).isFalse();
    assertThat(analysis.namedGroups()).isEmpty();
  }

  @Test
  void featureMaskCapturesAllAstFeaturesIncludingQuantifiedCaptures() {
    assertThat(featuresOf("abc")).containsExactly(PatternFeature.LITERAL);
    assertThat(featuresOf("^"))
        .containsExactlyInAnyOrder(PatternFeature.ANCHOR, PatternFeature.START_ANCHOR);
    assertThat(featuresOf("$"))
        .containsExactlyInAnyOrder(PatternFeature.ANCHOR, PatternFeature.END_ANCHOR);
    assertThat(featuresOf("(?m)^"))
        .containsExactlyInAnyOrder(PatternFeature.ANCHOR, PatternFeature.START_ANCHOR);
    assertThat(featuresOf("(?m)$"))
        .containsExactlyInAnyOrder(PatternFeature.ANCHOR, PatternFeature.END_ANCHOR);
    assertThat(featuresOf("\\b")).containsExactly(PatternFeature.WORD_BOUNDARY);
    assertThat(featuresOf("\\B")).containsExactly(PatternFeature.WORD_BOUNDARY);
    assertThat(featuresOf("\\X")).containsExactly(PatternFeature.GRAPHEME);
    assertThat(featuresOf("\\b{g}")).containsExactly(PatternFeature.GRAPHEME);
    assertThat(featuresOf("")).isEmpty();
    assertThat(featuresOf("[a-z]")).isEmpty();
    assertThat(featuresOf("\\G")).isEmpty();
    assertThat(featuresOf("(a+)")).containsExactly(PatternFeature.LITERAL);
    assertThat(featuresOf("a+(b)")).containsExactly(PatternFeature.LITERAL);
    assertThat(featuresOf("(a)b+")).containsExactly(PatternFeature.LITERAL);
    assertThat(featuresOf("(?:a)+")).containsExactly(PatternFeature.LITERAL);
    assertThat(featuresOf("()+")).containsExactly(PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("(a)+"))
        .containsExactlyInAnyOrder(PatternFeature.LITERAL, PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("(?:(a))?"))
        .containsExactlyInAnyOrder(PatternFeature.LITERAL, PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("(a)*"))
        .containsExactlyInAnyOrder(PatternFeature.LITERAL, PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("(a){1,2}"))
        .containsExactlyInAnyOrder(
            PatternFeature.LITERAL,
            PatternFeature.BOUNDED_REPEAT,
            PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("(a){0}"))
        .containsExactlyInAnyOrder(
            PatternFeature.LITERAL,
            PatternFeature.BOUNDED_REPEAT,
            PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(featuresOf("a{2,}"))
        .containsExactlyInAnyOrder(PatternFeature.LITERAL, PatternFeature.BOUNDED_REPEAT);

    // Implicit group 0 (cap == 0) inside a quantifier does not count as a user capture.
    Regexp implicitCap = new Regexp(RegexpOp.CAPTURE, 0);
    implicitCap.cap = 0;
    implicitCap.subs = List.of(Regexp.literal('a', 0));
    EnumSet<PatternFeature> implicitFeatures = EnumSet.noneOf(PatternFeature.class);
    AstAnalysis.analyze(Regexp.repeat(implicitCap, 0, 1, 2)).addFeaturesTo(implicitFeatures);
    assertThat(implicitFeatures)
        .containsExactlyInAnyOrder(PatternFeature.LITERAL, PatternFeature.BOUNDED_REPEAT);
  }

  private static EnumSet<PatternFeature> featuresOf(String regex) {
    EnumSet<PatternFeature> features = EnumSet.noneOf(PatternFeature.class);
    AstAnalysis.analyze(Parser.parse(regex, Pattern.toParseFlags(0))).addFeaturesTo(features);
    return features;
  }
}

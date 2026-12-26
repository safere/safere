// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Verifies that grouping depth around a leading text anchor and a literal is transparent. */
class NestedTextAnchorLiteralTest {
  private static final int MAX_DEPTH = 6;

  private static final List<String> INPUTS =
      List.of("", "foo", "FOO", "B foo", "foo foo", "foofoo", "\nfoo", "😀foo", "é foo tail");

  static Stream<Arguments> nestedAnchors() {
    List<Arguments> cases = new ArrayList<>();
    for (String flags : List.of("", "(?i)", "(?iu)")) {
      for (String anchor : List.of("^", "\\A")) {
        for (String literal : List.of("foo", "f", "")) {
          for (String open : List.of("(", "(?:")) {
            for (int depth = 0; depth <= MAX_DEPTH; depth++) {
              String close = ")".repeat(depth);
              // Nest the whole expression, only the anchor, and the anchor within the expression.
              cases.add(Arguments.of(flags + open.repeat(depth) + anchor + literal + close));
              cases.add(Arguments.of(flags + open.repeat(depth) + anchor + close + literal));
              cases.add(
                  Arguments.of(flags + open.repeat(depth) + open + anchor + ")" + literal + close));
            }
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("nestedAnchors")
  void matchesOnlyAtInputStart(String regex) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (String input : INPUTS) {
      Matcher matcher = pattern.matcher(input);
      java.util.regex.Matcher expected = jdk.matcher(input);
      boolean found;
      do {
        found = expected.find();
        assertThat(matcher.find()).as("find /%s/ on %s", regex, input).isEqualTo(found);
        if (found) {
          for (int group = 0; group <= expected.groupCount(); group++) {
            assertThat(matcher.start(group)).isEqualTo(expected.start(group));
            assertThat(matcher.end(group)).isEqualTo(expected.end(group));
          }
        }
      } while (found);

      assertThat(pattern.matcher(input).matches()).isEqualTo(jdk.matcher(input).matches());
      assertThat(pattern.matcher(input).lookingAt()).isEqualTo(jdk.matcher(input).lookingAt());
      assertThat(pattern.asPredicate().test(input)).isEqualTo(jdk.asPredicate().test(input));
    }
  }

  @ParameterizedTest
  @MethodSource("nestedAnchors")
  void replacementAndSplitUseOnlyInputStart(String regex) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (String input : INPUTS) {
      for (String replacement : List.of("_", "<$0>")) {
        assertThat(pattern.matcher(input).replaceAll(replacement))
            .as("replaceAll /%s/ on %s", regex, input)
            .isEqualTo(jdk.matcher(input).replaceAll(replacement));
        assertThat(pattern.matcher(input).replaceFirst(replacement))
            .as("replaceFirst /%s/ on %s", regex, input)
            .isEqualTo(jdk.matcher(input).replaceFirst(replacement));
      }
      assertThat(pattern.split(input)).containsExactly(jdk.split(input));
    }
  }

  @ParameterizedTest
  @MethodSource("nestedAnchors")
  void regionsRespectAnchoringBounds(String regex) {
    String input = "xxfoo foo";
    for (boolean anchoring : List.of(false, true)) {
      for (int start : List.of(0, 1, 2)) {
        Matcher matcher = Pattern.compile(regex).matcher(input);
        java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(input);
        matcher.region(start, input.length()).useAnchoringBounds(anchoring);
        expected.region(start, input.length()).useAnchoringBounds(anchoring);
        boolean found = expected.find();
        assertThat(matcher.find())
            .as("/%s/ from %s, anchoring=%s", regex, start, anchoring)
            .isEqualTo(found);
        if (found) {
          assertThat(matcher.start()).isEqualTo(expected.start());
          assertThat(matcher.end()).isEqualTo(expected.end());
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("nestedAnchors")
  @DisabledForCrosscheck("java.util.regex has no direct UTF-8 input API")
  void utf8SearchMatchesOnlyAtInputStart(String regex) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (String input : INPUTS) {
      Utf8Input utf8 = Utf8Input.validated(input.getBytes(StandardCharsets.UTF_8));
      boolean found = jdk.matcher(input).find();
      assertThat(pattern.find(utf8)).as("/%s/ on %s", regex, input).isEqualTo(found);
      Utf8Matcher matcher = pattern.matcher(utf8);
      assertThat(matcher.find()).as("/%s/ on %s", regex, input).isEqualTo(found);
      if (found) {
        assertThat(matcher.start()).isZero();
        assertThat(matcher.find()).isFalse();
      }
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The search after a nonempty match continues at that match's end, as the JDK 26 {@code
 * Matcher.find()} specification requires, even when the match ends after CRLF and the pattern
 * contains a {@code \b{g}} assertion between consuming atoms.
 */
class InternalGraphemeBoundaryContinuationTest {

  static final List<String> PATTERNS =
      List.of(
          "\\R||x\\b{g}y",
          "\\R|x\\b{g}y|",
          "\\n||x\\b{g}y",
          "\\r\\n||x\\b{g}y",
          "\\s+||x\\b{g}y",
          "[\\r\\n]+|a\\b{g}b|",
          "(\\R)|(x\\b{g}y)|()",
          "\\R|\\X\\b{g}\\X|",
          "(?:\\R|x\\b{g}y)?",
          "\\R|x\\b{g}y|\\d");

  // Supplementary inputs are covered by the UTF-8 test: on them, empty matches can fall between
  // the halves of a surrogate pair, which the crosscheck facade cannot shadow in UTF-8.
  static final List<String> INPUTS =
      List.of(
          "\r\nab",
          "a\r\nb",
          "\r\n\r\n",
          "\r\n",
          "x\r\n1",
          "\r\n中",
          "\r\néa",
          "ab\r\né",
          "\r\né\r\nab");

  static Stream<Arguments> cases() {
    return cases(INPUTS);
  }

  static Stream<Arguments> cases(List<String> inputs) {
    List<Arguments> cases = new ArrayList<>();
    for (String regex : PATTERNS) {
      for (String input : inputs) {
        cases.add(Arguments.of(regex, input));
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "/{0}/ on {1}")
  @MethodSource("cases")
  void findSequenceContinuesAtThePreviousMatchEnd(String regex, String input) {
    java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(input);
    Matcher actual = Pattern.compile(regex).matcher(input);
    while (expected.find()) {
      assertThat(actual.find()).as("find() for /%s/", regex).isTrue();
      for (int group = 0; group <= expected.groupCount(); group++) {
        assertThat(actual.start(group)).as("start(%s)", group).isEqualTo(expected.start(group));
        assertThat(actual.end(group)).as("end(%s)", group).isEqualTo(expected.end(group));
      }
    }
    assertThat(actual.find()).as("final find() for /%s/", regex).isFalse();
  }

  @ParameterizedTest(name = "/{0}/ on {1}")
  @MethodSource("cases")
  void replacementAndSplitContinueAtThePreviousMatchEnd(String regex, String input) {
    java.util.regex.Pattern expected = java.util.regex.Pattern.compile(regex);
    Pattern actual = Pattern.compile(regex);
    assertThat(actual.matcher(input).replaceAll("<$0>"))
        .isEqualTo(expected.matcher(input).replaceAll("<$0>"));
    assertThat(actual.matcher(input).replaceAll(match -> "<" + match.group() + ">"))
        .isEqualTo(expected.matcher(input).replaceAll(match -> "<" + match.group() + ">"));
    assertThat(actual.matcher(input).results().map(r -> r.start() + "," + r.end()).toList())
        .isEqualTo(expected.matcher(input).results().map(r -> r.start() + "," + r.end()).toList());
    assertThat(actual.split(input, -1)).containsExactly(expected.split(input, -1));
    assertThat(actual.split(input)).containsExactly(expected.split(input));
    assertThat(actual.splitAsStream(input).toList())
        .isEqualTo(expected.splitAsStream(input).toList());
    assertThat(actual.splitWithDelimiters(input, -1))
        .containsExactly(expected.splitWithDelimiters(input, -1));
    assertThat(Arrays.asList(actual.split(input, 2)))
        .isEqualTo(Arrays.asList(expected.split(input, 2)));
  }

  @ParameterizedTest(name = "/{0}/ on {1}")
  @MethodSource("cases")
  void regionFindContinuesAtThePreviousMatchEnd(String regex, String input) {
    for (int start = 0; start <= input.length(); start++) {
      for (int end = start; end <= input.length(); end++) {
        if (splitsPair(input, start) || splitsPair(input, end)) {
          continue;
        }
        java.util.regex.Matcher expected =
            java.util.regex.Pattern.compile(regex).matcher(input).region(start, end);
        Matcher actual = Pattern.compile(regex).matcher(input).region(start, end);
        List<String> expectedBounds = new ArrayList<>();
        while (expected.find()) {
          expectedBounds.add(expected.start() + "," + expected.end());
        }
        List<String> actualBounds = new ArrayList<>();
        while (actual.find()) {
          actualBounds.add(actual.start() + "," + actual.end());
        }
        assertThat(actualBounds)
            .as("/%s/ region [%s, %s)", regex, start, end)
            .isEqualTo(expectedBounds);
      }
    }
  }

  private static boolean splitsPair(String input, int index) {
    return index > 0
        && index < input.length()
        && ((Character.isHighSurrogate(input.charAt(index - 1))
                && Character.isLowSurrogate(input.charAt(index)))
            || (input.charAt(index - 1) == '\r' && input.charAt(index) == '\n'));
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * UTF-8 counterpart of {@link InternalGraphemeBoundaryContinuationTest}. Every reported bound must
 * be a code point boundary and correspond to the String bound, so replacement output stays valid
 * UTF-8. String matches between the halves of a surrogate pair have no UTF-8 counterpart and are
 * skipped.
 */
@DisabledForCrosscheck("UTF-8 input API is SafeRE-specific")
class InternalGraphemeBoundaryUtf8ContinuationTest {

  static Stream<Arguments> cases() {
    List<String> inputs = new ArrayList<>(InternalGraphemeBoundaryContinuationTest.INPUTS);
    inputs.add("ab\r\n😀");
    inputs.add("\r\n😀\r\n😀");
    return InternalGraphemeBoundaryContinuationTest.cases(inputs);
  }

  @ParameterizedTest(name = "/{0}/ on {1}")
  @MethodSource("cases")
  void utf8FindMatchesStringFind(String regex, String input) {
    Pattern pattern = Pattern.compile(regex);
    byte[] bytes = input.getBytes(UTF_8);
    List<String> expected = new ArrayList<>();
    Matcher stringMatcher = pattern.matcher(input);
    while (stringMatcher.find()) {
      if (splitsPair(input, stringMatcher.start()) || splitsPair(input, stringMatcher.end())) {
        continue;
      }
      expected.add(
          utf8Offset(input, stringMatcher.start()) + "," + utf8Offset(input, stringMatcher.end()));
    }
    List<String> actual = new ArrayList<>();
    Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(bytes));
    while (utf8Matcher.find()) {
      actual.add(utf8Matcher.start() + "," + utf8Matcher.end());
    }
    assertThat(actual).as("/%s/", regex).isEqualTo(expected);
  }

  @ParameterizedTest(name = "/{0}/ on {1}")
  @MethodSource("cases")
  void utf8ReplacementMatchesStringReplacement(String regex, String input) {
    Pattern pattern = Pattern.compile(regex);
    assumeFalse(
        pattern
            .matcher(input)
            .results()
            .anyMatch(r -> splitsPair(input, r.start()) || splitsPair(input, r.end())),
        "String matches split a surrogate pair");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    pattern
        .matcher(Utf8Input.validated(input.getBytes(UTF_8)))
        .replaceAll(out::write, Utf8Input.validated("<$0>".getBytes(UTF_8)));
    assertThat(out.toString(UTF_8))
        .as("/%s/", regex)
        .isEqualTo(pattern.matcher(input).replaceAll("<$0>"));
  }

  private static boolean splitsPair(String input, int index) {
    return index > 0
        && index < input.length()
        && Character.isHighSurrogate(input.charAt(index - 1))
        && Character.isLowSurrogate(input.charAt(index));
  }

  private static int utf8Offset(String input, int index) {
    return input.substring(0, index).getBytes(UTF_8).length;
  }
}

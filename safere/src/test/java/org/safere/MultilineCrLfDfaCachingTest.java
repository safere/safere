// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Compatibility coverage for CRLF-sensitive multiline anchors in cached DFA transitions. */
class MultilineCrLfDfaCachingTest {
  private static final String LONG_PREFIX = "a".repeat(500);

  @Test
  void reusedDollarStopsBeforeWholeCrLfTerminator() {
    // JDK 26 Pattern defines CRLF as one line terminator. Refs #713.
    Pattern pattern = Pattern.compile("\\W*(?m:$)");
    pattern.matcher(" \na").find();
    Matcher matcher = pattern.matcher("xb\r\n" + "a".repeat(30));
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(2);
    assertThat(matcher.end()).isEqualTo(2);
  }

  @ParameterizedTest
  @MethodSource("reusedDollarCases")
  void reusedDollarPreservesLineTerminatorBounds(
      String regex, String warmTerminator, String targetTerminator, int suffixLength) {
    Pattern pattern = Pattern.compile(regex);
    pattern.matcher(" " + warmTerminator + "a").find();
    String input = "xb" + targetTerminator + "a".repeat(suffixLength);
    assertFindSequence(pattern.matcher(input), regex, input);
  }

  @ParameterizedTest
  @MethodSource("reusedDollarCases")
  @DisabledForCrosscheck("UTF-8 input API is SafeRE-specific")
  void reusedUtf8DollarPreservesLineTerminatorBounds(
      String regex, String warmTerminator, String targetTerminator, int suffixLength) {
    Pattern pattern = Pattern.compile(regex);
    pattern.matcher(Utf8Input.validated((" " + warmTerminator + "a").getBytes(UTF_8))).find();
    String input = "xb" + targetTerminator + "a".repeat(suffixLength);
    Utf8Matcher actual = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(input);
    while (expected.find()) {
      assertThat(actual.find()).isTrue();
      assertThat(actual.start())
          .isEqualTo(input.substring(0, expected.start()).getBytes(UTF_8).length);
      assertThat(actual.end()).isEqualTo(input.substring(0, expected.end()).getBytes(UTF_8).length);
      for (int group = 0; group <= expected.groupCount(); group++) {
        assertThat(actual.start(group))
            .isEqualTo(input.substring(0, expected.start(group)).getBytes(UTF_8).length);
        assertThat(actual.end(group))
            .isEqualTo(input.substring(0, expected.end(group)).getBytes(UTF_8).length);
      }
    }
    assertThat(actual.find()).isFalse();
  }

  private static void assertFindSequence(Matcher actual, String regex, String input) {
    java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(input);
    while (expected.find()) {
      assertThat(actual.find()).isTrue();
      assertThat(actual.start()).isEqualTo(expected.start());
      assertThat(actual.end()).isEqualTo(expected.end());
      for (int group = 0; group <= expected.groupCount(); group++) {
        assertThat(actual.group(group)).isEqualTo(expected.group(group));
      }
    }
    assertThat(actual.find()).isFalse();
  }

  private static Stream<Arguments> reusedDollarCases() {
    return Stream.of("\\W*(?m:$)", "\\s*(?m:$)", "(\\W*)(?m:$)", "\\W*?(?m:$)")
        .flatMap(regex ->
            Stream.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029")
                .flatMap(warm ->
                    Stream.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029")
                        .flatMap(target ->
                            Stream.of(30, 500)
                                .map(length -> Arguments.of(regex, warm, target, length)))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("mixedCarriageReturnCases")
  @DisplayName("multiline ^ distinguishes CRLF from standalone carriage returns")
  void multilineBeginningAnchorDistinguishesCrLfFromStandaloneCarriageReturns(
      String description, String regex, String input, boolean expected) {
    boolean jdkResult = java.util.regex.Pattern.compile(regex).matcher(input).find();
    assertThat(jdkResult).as("JDK result for %s", description).isEqualTo(expected);

    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.matcher(input).find())
        .as("String result for %s", description)
        .isEqualTo(jdkResult);
    assertThat(pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8))).find())
        .as("UTF-8 result for %s", description)
        .isEqualTo(jdkResult);
  }

  private static Stream<Arguments> mixedCarriageReturnCases() {
    return Stream.of(
        Arguments.of(
            "CRLF before standalone CR must not suppress a line start",
            "(?m)^.X",
            LONG_PREFIX + "\r\nqq\rqX",
            true),
        Arguments.of(
            "standalone CR before CRLF must not create a line start inside CRLF",
            "(?m)^\\nX",
            LONG_PREFIX + "\rqY\r\nX",
            false),
        Arguments.of(
            "repeated CRLF before standalone CR must preserve the standalone line start",
            "(?m)^qX",
            LONG_PREFIX + "\r\nqY\r\nqY\rqX",
            true),
        Arguments.of(
            "repeated standalone CR before CRLF must not split the CRLF pair",
            "(?m)^\\nX",
            LONG_PREFIX + "\rqY\rqY\r\nX",
            false));
  }

  @ParameterizedTest
  @MethodSource("crLfPoisoningMatrix")
  void crLfPoisoningMatrixMatchesJdkAcrossOperationsAndRegions(
      String regex, String warmTerminator, String targetTerminator, int suffixLength) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
    // Warm the cached DFA transitions on warmTerminator first.
    pattern.matcher("xb" + warmTerminator + "y12" + warmTerminator + "foo34").find();

    String input =
        "xb" + targetTerminator + "y12" + targetTerminator + "foo34" + "a".repeat(suffixLength);
    assertAllOperationsMatchJdk(pattern, jdkPattern, input, regex);

    // Also test trailing terminators for DOLLAR_END / \Z / multiline $.
    for (String trailing : List.of("", "\n", "\r\n", "\r", "\u0085", "\u2028", "\u2029")) {
      String withTrailing = "xb" + targetTerminator + "y12" + "foo34" + trailing;
      assertAllOperationsMatchJdk(pattern, jdkPattern, withTrailing, regex);
    }

    // Transparent and opaque regions, including region ends that split \r|\n.
    String regionInput = "prefix\r\n" + input + "\r\nsuffix";
    int splitStartCrLf = regionInput.indexOf("\r\n") + 1; // index 7, between \r and \n
    int splitEndCrLf = regionInput.lastIndexOf("\r\n") + 1; // trailing \r|\n split
    int[][] opaqueAndTransparentBounds = {
      {8, regionInput.length() - 8},
      {8, splitEndCrLf},
      {0, splitStartCrLf}
    };
    for (int[] b : opaqueAndTransparentBounds) {
      for (boolean transparent : new boolean[] {false, true}) {
        assertRegionFindMatchesJdk(
            pattern, jdkPattern, regionInput, b[0], b[1], transparent, regex);
      }
    }
    // Transparent bounds starting between \r and \n expose the preceding \r consistently with JDK.
    assertRegionFindMatchesJdk(
        pattern, jdkPattern, regionInput, splitStartCrLf, regionInput.length(), true, regex);
    assertRegionFindMatchesJdk(
        pattern, jdkPattern, regionInput, splitStartCrLf, splitEndCrLf, true, regex);
  }

  private static void assertRegionFindMatchesJdk(
      Pattern pattern,
      java.util.regex.Pattern jdkPattern,
      String regionInput,
      int start,
      int end,
      boolean transparent,
      String regex) {
    Matcher actual =
        pattern.matcher(regionInput).region(start, end).useTransparentBounds(transparent);
    java.util.regex.Matcher expected =
        jdkPattern.matcher(regionInput).region(start, end).useTransparentBounds(transparent);
    while (expected.find()) {
      assertThat(actual.find())
          .as("%s region [%s,%s] transparent=%s", regex, start, end, transparent)
          .isTrue();
      assertThat(actual.start()).isEqualTo(expected.start());
      assertThat(actual.end()).isEqualTo(expected.end());
    }
    assertThat(actual.find()).isFalse();
  }

  @ParameterizedTest
  @MethodSource("crLfPoisoningMatrix")
  @DisabledForCrosscheck("UTF-8 input API is SafeRE-specific")
  void crLfPoisoningMatrixMatchesJdkOnUtf8(
      String regex, String warmTerminator, String targetTerminator, int suffixLength) {
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
    pattern
        .matcher(
            Utf8Input.validated(
                ("xb" + warmTerminator + "y12" + warmTerminator + "foo34").getBytes(UTF_8)))
        .find();

    String input =
        "xb" + targetTerminator + "y12" + targetTerminator + "foo34" + "a".repeat(suffixLength);
    assertUtf8FindSequence(pattern, jdkPattern, input, regex);

    for (String trailing : List.of("", "\n", "\r\n", "\r", "\u0085")) {
      String withTrailing = "xb" + targetTerminator + "y12foo34" + trailing;
      assertUtf8FindSequence(pattern, jdkPattern, withTrailing, regex);
    }
  }

  @Test
  void reverseLfLookaheadRejectsMidCrLfDollarAfterLfWarmup() {
    String regex = "(?m)(?:\\r$\\n|\\n)x";
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);

    // Warm the reverse DFA on LF-LF so the transition consuming LF observes BEGIN_LINE=true.
    assertAllOperationsMatchJdk(pattern, jdkPattern, "a\n\nx", regex);
    // On CRLF, the reversed BEGIN_LINE (original (?m)$) must be false between CR and LF, so the
    // match must start at LF ([2, 4)) rather than CR ([1, 4)).
    assertAllOperationsMatchJdk(pattern, jdkPattern, "b\r\nx", regex);
    assertAllOperationsMatchJdk(pattern, jdkPattern, "a\n\nxb\r\nx", regex);

    String regionInput = "zzb\r\nxzz";
    assertRegionFindMatchesJdk(pattern, jdkPattern, regionInput, 2, 6, false, regex);
    assertRegionFindMatchesJdk(pattern, jdkPattern, regionInput, 2, 6, true, regex);
  }

  @Test
  @DisabledForCrosscheck("UTF-8 input API is SafeRE-specific")
  void reverseLfLookaheadRejectsMidCrLfDollarAfterLfWarmupOnUtf8() {
    String regex = "(?m)(?:\\r$\\n|\\n)x";
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);

    assertUtf8FindSequence(pattern, jdkPattern, "a\n\nx", regex);
    assertUtf8FindSequence(pattern, jdkPattern, "b\r\nx", regex);
    assertUtf8FindSequence(pattern, jdkPattern, "a\n\nxb\r\nx", regex);
  }

  private static void assertAllOperationsMatchJdk(
      Pattern pattern, java.util.regex.Pattern jdkPattern, String input, String regex) {
    assertFindSequence(pattern.matcher(input), regex, input);
    assertThat(pattern.matcher(input).matches())
        .as("matches /%s/ on %s", regex, input)
        .isEqualTo(jdkPattern.matcher(input).matches());
    assertThat(pattern.matcher(input).lookingAt())
        .as("lookingAt /%s/ on %s", regex, input)
        .isEqualTo(jdkPattern.matcher(input).lookingAt());
    assertThat(pattern.matcher(input).replaceAll("#"))
        .as("replaceAll /%s/", regex)
        .isEqualTo(jdkPattern.matcher(input).replaceAll("#"));
    assertThat(pattern.split(input, -1))
        .as("split /%s/", regex)
        .containsExactly(jdkPattern.split(input, -1));
  }

  private static void assertUtf8FindSequence(
      Pattern pattern, java.util.regex.Pattern jdkPattern, String input, String regex) {
    Utf8Matcher actual = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    java.util.regex.Matcher expected = jdkPattern.matcher(input);
    while (expected.find()) {
      assertThat(actual.find()).as("UTF-8 /%s/", regex).isTrue();
      assertThat(actual.start())
          .isEqualTo(input.substring(0, expected.start()).getBytes(UTF_8).length);
      assertThat(actual.end()).isEqualTo(input.substring(0, expected.end()).getBytes(UTF_8).length);
    }
    assertThat(actual.find()).isFalse();
  }

  private static Stream<Arguments> crLfPoisoningMatrix() {
    List<String> patterns =
        List.of(
            "\\W*(?m:$)",
            "y\\d+$",
            "foo\\d+$",
            "(?:\\Ax|y)\\d",
            "(?m)y$",
            "(?d)(?m)^y",
            "(?d)y$",
            "y\\Z",
            "(?m)^y",
            "(?m)^$",
            "(?m)^\\s*$",
            "\\r(?m:^)y",
            "(?m)(?:^|\\r)y",
            "(?m:^)y$");
    List<String> terminators =
        List.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029", "\r\r\n", "\r\n\r");
    return patterns.stream()
        .flatMap(regex ->
            terminators.stream()
                .flatMap(warm ->
                    terminators.stream()
                        .flatMap(target ->
                            Stream.of(30, 500)
                                .map(len -> Arguments.of(regex, warm, target, len)))));
  }
}

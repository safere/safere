// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * UTF-8 counterpart to {@link ReplaceLiteralBoundsTest}, covering {@link Utf8Matcher} and {@link
 * Pattern#find(Utf8Input)} across empty, shorter-than-literal, exact-length, and longer inputs,
 * including sliced inputs and regions.
 */
@DisabledForCrosscheck("UTF-8 input and matcher APIs are SafeRE-specific")
class Utf8LiteralBoundsTest {

  private static final List<String> REPLACEMENTS = List.of("x", "", "<$0>");

  @Test
  void utf8RegionsShorterThanLiteralMatchJdk() {
    String haystack = "zzabABcäbc\u212aBC\u017fBC\uD801\uDC28Azz";
    byte[] utf8Bytes = haystack.getBytes(UTF_8);
    // Test with a non-zero slice offset in the backing byte array.
    byte[] padded = ("PAD" + haystack + "PAD").getBytes(UTF_8);
    Utf8Input sliced = Utf8Input.validated(padded, 3, utf8Bytes.length);

    int[][] charRegions = {
      {2, 2}, // empty region
      {2, 3}, // "a"
      {2, 4}, // "ab"
      {4, 7}, // "ABc"
      {7, 9}, // "äb"
      {7, 10}, // "äbc"
      {10, 12}, // "\u212aB"
      {10, 13}, // "\u212aBC"
      {13, 15}, // "\u017fB"
      {13, 16}, // "\u017fBC"
      {16, 18}, // "\uD801\uDC28"
      {16, 19}, // "\uD801\uDC28A"
    };

    for (String regex :
        List.of(
            "abc",
            "^abc",
            "\\Aabc",
            "(?i)abc",
            "(?i)^abc",
            "(?i)\\Aabc",
            "(?iu)^äbc",
            "(?iu)^kbc",
            "(?iu)^sbc",
            "^[aA][bB][cC]",
            "^[\uD801\uDC00\uD801\uDC28][aA]")) {
      Pattern pattern = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (int[] bounds : charRegions) {
        int charStart = bounds[0];
        int charEnd = bounds[1];
        int byteStart = utf8ByteOffset(haystack, charStart);
        int byteEnd = utf8ByteOffset(haystack, charEnd);

        Utf8Matcher m = pattern.matcher(sliced).region(byteStart, byteEnd);
        java.util.regex.Matcher j = jdk.matcher(haystack).region(charStart, charEnd);
        assertThat(m.matches())
            .as("utf8 matches /%s/ region(%s,%s)", regex, charStart, charEnd)
            .isEqualTo(j.matches());

        m.region(byteStart, byteEnd);
        j.region(charStart, charEnd);
        assertThat(m.lookingAt())
            .as("utf8 lookingAt /%s/ region(%s,%s)", regex, charStart, charEnd)
            .isEqualTo(j.lookingAt());

        m.region(byteStart, byteEnd);
        j.region(charStart, charEnd);
        boolean matched = m.find();
        assertThat(matched)
            .as("utf8 find /%s/ region(%s,%s)", regex, charStart, charEnd)
            .isEqualTo(j.find());
        if (matched) {
          assertThat(m.start()).isEqualTo(utf8ByteOffset(haystack, j.start()));
          assertThat(m.end()).isEqualTo(utf8ByteOffset(haystack, j.end()));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("literalMatrixCases")
  void utf8OperationsMatchJdkAcrossAnchorCaseAndLengthMatrix(
      String regex, int flags, List<String> inputs) {
    Pattern pattern = Pattern.compile(regex, flags);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex, flags);
    for (String input : inputs) {
      assertAllUtf8OperationsMatchJdk(pattern, jdk, input);
    }
  }

  private static void assertAllUtf8OperationsMatchJdk(
      Pattern pattern, java.util.regex.Pattern jdk, String input) {
    String label = "/" + pattern.pattern() + "/ flags=" + pattern.flags() + " input=" + input;
    byte[] raw = input.getBytes(UTF_8);
    byte[] padded = ("ZZ" + input + "ZZ").getBytes(UTF_8);
    Utf8Input utf8 = Utf8Input.validated(padded, 2, raw.length);

    assertThat(pattern.find(utf8))
        .as("Pattern.find(Utf8Input) %s", label)
        .isEqualTo(jdk.matcher(input).find());
    assertThat(pattern.matcher(utf8).matches())
        .as("utf8 matches %s", label)
        .isEqualTo(jdk.matcher(input).matches());
    assertThat(pattern.matcher(utf8).lookingAt())
        .as("utf8 lookingAt %s", label)
        .isEqualTo(jdk.matcher(input).lookingAt());

    Utf8Matcher m = pattern.matcher(utf8);
    java.util.regex.Matcher j = jdk.matcher(input);
    while (j.find()) {
      assertThat(m.find()).as("utf8 find %s", label).isTrue();
      assertThat(m.start()).as("utf8 start %s", label).isEqualTo(utf8ByteOffset(input, j.start()));
      assertThat(m.end()).as("utf8 end %s", label).isEqualTo(utf8ByteOffset(input, j.end()));
    }
    assertThat(m.find()).as("utf8 find exhausted %s", label).isFalse();

    for (String replacement : REPLACEMENTS) {
      Utf8Input repUtf8 = Utf8Input.validated(replacement.getBytes(UTF_8));
      assertThat(replaceAll(pattern, utf8, repUtf8))
          .as("utf8 replaceAll(%s) %s", replacement, label)
          .isEqualTo(jdk.matcher(input).replaceAll(replacement));
      assertThat(replaceFirst(pattern, utf8, repUtf8))
          .as("utf8 replaceFirst(%s) %s", replacement, label)
          .isEqualTo(jdk.matcher(input).replaceFirst(replacement));
    }
  }

  private static String replaceAll(Pattern pattern, Utf8Input input, Utf8Input replacement) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    pattern.matcher(input).replaceAll(out::write, replacement);
    return out.toString(UTF_8);
  }

  private static String replaceFirst(Pattern pattern, Utf8Input input, Utf8Input replacement) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    pattern.matcher(input).replaceFirst(out::write, replacement);
    return out.toString(UTF_8);
  }

  private static int utf8ByteOffset(String text, int charOffset) {
    return text.substring(0, charOffset).getBytes(UTF_8).length;
  }

  private static Stream<Arguments> literalMatrixCases() {
    List<String> asciiInputs =
        List.of(
            "", "x", "a", "A", "ab", "Ab", "ab\n", "abc", "ABc", "abd", "ABctail", "xABc", "ABc\n",
            "ABc\r\n", "x\nABc");
    List<String> unicodeInputs =
        List.of(
            "",
            "ä",
            "Ä",
            "äb",
            "Äb",
            "äbc",
            "Äbc",
            "ÄBCtail",
            "xÄbc",
            "äbc\n",
            "é",
            "éb",
            "ébc",
            "éBC",
            "Ébc",
            "k",
            "kb",
            "\u212ab",
            "\u212aBC",
            "s",
            "sb",
            "\u017fb",
            "\u017fBC",
            "a😀",
            "a😀b",
            "A😀B",
            "A😀Btail",
            "\uD801\uDC00",
            "\uD801\uDC28",
            "\uD801\uDC00a",
            "\uD801\uDC28A");

    List<String> anchors = List.of("", "^", "\\A", "$", "\\z", "^$", "\\A\\z", "(?m)^");
    List<Integer> flagSets =
        List.of(0, Pattern.CASE_INSENSITIVE, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    Stream<Arguments> asciiCases =
        Stream.of("a", "abc", "(abc)", "[aA][bB][cC]")
            .flatMap(body ->
                anchors.stream()
                    .flatMap(anchor ->
                        flagSets.stream()
                            .map(flags ->
                                Arguments.of(applyAnchor(anchor, body), flags, asciiInputs))));

    Stream<Arguments> unicodeCases =
        Stream.of("äbc", "ébc", "kbc", "sbc", "a😀b", "[\uD801\uDC00\uD801\uDC28][aA]")
            .flatMap(body ->
                Stream.of("", "^", "\\A", "$", "\\z", "^$", "\\A\\z")
                    .flatMap(anchor ->
                        flagSets.stream()
                            .map(flags ->
                                Arguments.of(applyAnchor(anchor, body), flags, unicodeInputs))));

    return Stream.concat(asciiCases, unicodeCases);
  }

  private static String applyAnchor(String anchor, String body) {
    return switch (anchor) {
      case "^$" -> "^" + body + "$";
      case "\\A\\z" -> "\\A" + body + "\\z";
      case "$", "\\z" -> body + anchor;
      default -> anchor + body;
    };
  }
}

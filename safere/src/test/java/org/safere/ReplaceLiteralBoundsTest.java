// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Regression coverage for literal and prefix bounds checks across {@link Matcher} and {@link
 * Pattern} operations on empty, shorter-than-literal, exact-length, and longer inputs.
 */
class ReplaceLiteralBoundsTest {

  private static final List<String> REPLACEMENTS = List.of("x", "", "<$0>");

  @Test
  void anchoredCaseInsensitiveLiteralShorterThanLiteralDoesNotThrow() {
    Pattern pattern = Pattern.compile("(?i)^abc");
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile("(?i)^abc");

    for (String input : List.of("", "a", "A", "ab", "Ab", "x", "abc", "ABc", "ABctail")) {
      for (String replacement : REPLACEMENTS) {
        assertThat(pattern.matcher(input).replaceAll(replacement))
            .as("replaceAll on %s with %s", input, replacement)
            .isEqualTo(jdk.matcher(input).replaceAll(replacement));
        assertThat(pattern.matcher(input).replaceFirst(replacement))
            .as("replaceFirst on %s with %s", input, replacement)
            .isEqualTo(jdk.matcher(input).replaceFirst(replacement));
      }
      assertThat(pattern.matcher(input).replaceAll(r -> "<" + r.group() + ">"))
          .isEqualTo(jdk.matcher(input).replaceAll(r -> "<" + r.group() + ">"));
      assertThat(pattern.matcher(input).replaceFirst(r -> "<" + r.group() + ">"))
          .isEqualTo(jdk.matcher(input).replaceFirst(r -> "<" + r.group() + ">"));
      assertThat(pattern.split(input)).containsExactly(jdk.split(input));
      assertThat(pattern.splitWithDelimiters(input, 0))
          .containsExactly(jdk.splitWithDelimiters(input, 0));
      assertThat(pattern.splitAsStream(input).toList())
          .containsExactlyElementsOf(jdk.splitAsStream(input).toList());
    }
  }

  @Test
  void shorterThanLiteralRejectionPreservesMatcherStateAndValidationOrder() {
    for (String regex :
        List.of("(?i)^abc", "(?i)\\Aabc", "^abc", "abc", "^[aA][bB][cC]", "(?iu)^äbc")) {
      Matcher matcher = Pattern.compile(regex).matcher("ab");
      assertThatNullPointerException().isThrownBy(() -> matcher.replaceAll((String) null));
      assertThatNullPointerException().isThrownBy(() -> matcher.replaceFirst((String) null));

      // Malformed replacements are not parsed when no match is found.
      assertThat(matcher.replaceAll("$99")).isEqualTo("ab");
      assertThat(matcher.replaceFirst("\\")).isEqualTo("ab");
      assertThatIllegalStateException().isThrownBy(matcher::group);
      assertThatIllegalStateException().isThrownBy(matcher::start);
      assertThatIllegalStateException().isThrownBy(matcher::end);

      // The matcher remains reusable after a length-rejected replace.
      assertThat(matcher.find()).isFalse();
      matcher.reset(regex.contains("ä") ? "Äbc" : "abc");
      assertThat(matcher.find()).isTrue();
    }
  }

  @Test
  void astralFoldCharClassLiteralWithMinLengthBelowUtf16Length() {
    // Each CHAR_CLASS contributes minMatchLength 1, while the extracted folded literal is 3 chars
    // ("\uD801\uDC00a"), so a 2-char input passes minMatchLength and exercises literal bounds
    // checks directly.
    String regex = "^[\uD801\uDC00\uD801\uDC28][aA]";
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

    for (String input :
        List.of(
            "",
            "\uD801",
            "\uD801\uDC00",
            "\uD801\uDC28",
            "\uD801\uDC00a",
            "\uD801\uDC28A",
            "\uD801\uDC28Atail",
            "x\uD801\uDC00a")) {
      assertAllStringOperationsMatchJdk(pattern, jdk, input);
    }
  }

  @Test
  void regionsShorterThanLiteralMatchJdk() {
    String haystack = "zzabABcäbc\u212aBC\u017fBC\uD801\uDC28Azz";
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
      int[][] regions = {
        {2, 2}, // empty region
        {2, 3}, // "a" (1 char)
        {2, 4}, // "ab" (2 chars, matches prefix)
        {4, 7}, // "ABc" (exact match)
        {7, 9}, // "äb" (2 chars)
        {7, 10}, // "äbc" (exact match)
        {10, 12}, // "\u212aB"
        {10, 13}, // "\u212aBC"
        {13, 15}, // "\u017fB"
        {13, 16}, // "\u017fBC"
        {16, 18}, // "\uD801\uDC28" (2 chars, minMatchLength == 2 < literal length 3)
        {16, 19}, // "\uD801\uDC28A" (exact match)
      };
      for (int[] bounds : regions) {
        int start = bounds[0];
        int end = bounds[1];
        Matcher m = pattern.matcher(haystack).region(start, end);
        java.util.regex.Matcher j = jdk.matcher(haystack).region(start, end);
        assertThat(m.matches())
            .as("matches /%s/ region(%s,%s)", regex, start, end)
            .isEqualTo(j.matches());

        m.region(start, end);
        j.region(start, end);
        assertThat(m.lookingAt())
            .as("lookingAt /%s/ region(%s,%s)", regex, start, end)
            .isEqualTo(j.lookingAt());

        m.region(start, end);
        j.region(start, end);
        boolean matched = m.find();
        assertThat(matched).as("find /%s/ region(%s,%s)", regex, start, end).isEqualTo(j.find());
        if (matched) {
          assertThat(m.start()).isEqualTo(j.start());
          assertThat(m.end()).isEqualTo(j.end());
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("literalMatrixCases")
  void allOperationsMatchJdkAcrossAnchorCaseAndLengthMatrix(
      String regex, int flags, List<String> inputs) {
    Pattern pattern = Pattern.compile(regex, flags);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex, flags);
    for (String input : inputs) {
      assertAllStringOperationsMatchJdk(pattern, jdk, input);
    }
  }

  private static void assertAllStringOperationsMatchJdk(
      Pattern pattern, java.util.regex.Pattern jdk, String input) {
    String label = "/" + pattern.pattern() + "/ flags=" + pattern.flags() + " input=" + input;

    for (String replacement : REPLACEMENTS) {
      assertThat(pattern.matcher(input).replaceAll(replacement))
          .as("replaceAll(%s) %s", replacement, label)
          .isEqualTo(jdk.matcher(input).replaceAll(replacement));
      assertThat(pattern.matcher(input).replaceFirst(replacement))
          .as("replaceFirst(%s) %s", replacement, label)
          .isEqualTo(jdk.matcher(input).replaceFirst(replacement));
    }

    assertThat(pattern.matcher(input).replaceAll(r -> "[" + r.group() + "]"))
        .as("replaceAll(Function) %s", label)
        .isEqualTo(jdk.matcher(input).replaceAll(r -> "[" + r.group() + "]"));
    assertThat(pattern.matcher(input).replaceFirst(r -> "[" + r.group() + "]"))
        .as("replaceFirst(Function) %s", label)
        .isEqualTo(jdk.matcher(input).replaceFirst(r -> "[" + r.group() + "]"));

    assertThat(pattern.matcher(input).matches())
        .as("matches %s", label)
        .isEqualTo(jdk.matcher(input).matches());
    assertThat(pattern.matcher(input).lookingAt())
        .as("lookingAt %s", label)
        .isEqualTo(jdk.matcher(input).lookingAt());
    assertThat(pattern.asPredicate().test(input))
        .as("asPredicate %s", label)
        .isEqualTo(jdk.asPredicate().test(input));

    Matcher m = pattern.matcher(input);
    java.util.regex.Matcher j = jdk.matcher(input);
    while (j.find()) {
      assertThat(m.find()).as("find %s", label).isTrue();
      assertThat(m.start()).as("start %s", label).isEqualTo(j.start());
      assertThat(m.end()).as("end %s", label).isEqualTo(j.end());
    }
    assertThat(m.find()).as("find exhausted %s", label).isFalse();

    for (int start = 0; start <= input.length(); start++) {
      Matcher mf = pattern.matcher(input);
      java.util.regex.Matcher jf = jdk.matcher(input);
      boolean found = jf.find(start);
      assertThat(mf.find(start)).as("find(%s) %s", start, label).isEqualTo(found);
      if (found) {
        assertThat(mf.start()).isEqualTo(jf.start());
        assertThat(mf.end()).isEqualTo(jf.end());
      }
    }

    for (int limit : new int[] {-1, 0, 1, 2}) {
      assertThat(pattern.split(input, limit))
          .as("split(%s) %s", limit, label)
          .containsExactly(jdk.split(input, limit));
      assertThat(pattern.splitWithDelimiters(input, limit))
          .as("splitWithDelimiters(%s) %s", limit, label)
          .containsExactly(jdk.splitWithDelimiters(input, limit));
    }
    assertThat(pattern.splitAsStream(input).toList())
        .as("splitAsStream %s", label)
        .containsExactlyElementsOf(jdk.splitAsStream(input).toList());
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
            "A😀Btail");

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
        Stream.of("äbc", "ébc", "kbc", "sbc", "a😀b")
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

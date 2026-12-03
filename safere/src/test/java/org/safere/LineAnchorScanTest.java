// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Test;

/**
 * Public-API semantic tests for multiline {@code ^} start-anchor scanning across exact literals,
 * case-insensitive literals, character classes, {@code UNIX_LINES}, inline flag scopes, all five
 * Java line terminators, regions, and dense interior false hits.
 */
class LineAnchorScanTest {

  private record MatchSpan(int start, int end, String text) {}

  private static final List<String> REGEXES =
      List.of(
          "(?m)^ERROR:.*$",
          "(?m)^\\[.*\\].*$",
          "(?m)^From:.*",
          "(?m)^é.*",
          "(?m)^😀.*",
          "(?m)^ERROR\\b.*",
          "(?im)^ERROR:.*$",
          "(?im)^From:.*",
          "(?m)^[#;].*$",
          "(?m)^(?:ERROR|WARN):.*$",
          "(?m)^[\\[\\uFF3B].*$",
          "(?m)^\\[+.*",
          "(?m)^a.*",
          "(?m)^\\d{4}-.*$",
          "(?m)^\\s+at\\s+\\w+",
          "(?m)^.+$",
          "(?m)^$",
          "(?m)^",
          "(?dm)^ERROR:.*$",
          "(?dm)^\\[.*\\].*$",
          "(?dm)^\\d{4}-.*$",
          "(?dm)^",
          "(?d)(?m)^(?-d:ERROR):.*",
          "(?m)(?:(?d:^ERROR)|(?-d:^WARN))");

  private static final List<String> INPUTS =
      List.of(
          "",
          "\n",
          "\r",
          "\r\n",
          "\u0085",
          "\u2028",
          "\u2029",
          "ERROR: first",
          "ERROR: first\n",
          "no match\n"
              + "ERROR: second\r\n"
              + "[tag] third\r"
              + "From: fourth\u0085# fifth\u2028; sixth\u2029WARN: seventh\n",
          "a\r\n\r\n\r\r\n\n\rERROR: after mixed\n",
          "prefix \r\n[bracket]\r[after-cr]\u0085\uFF3Bfullwidth\u2028éline\u2029😀emoji\n",
          "x" + "ERROR:".repeat(12) + "\nERROR: real\r\n" + "[".repeat(40) + "\n[real] ok\n",
          "x" + "#;".repeat(20) + "\n#comment\n;semi\n",
          "2026-01-01 ok\nplain\r2026-01-02 cr\r\n2026-01-03 crlf\u00852026-01-04 nel\n",
          "  at Foo\n\tat Bar\r\nnot at Baz\n",
          "error: lower\nErRoR: mixed\r\nFROM: upper\n",
          "a\n".repeat(40),
          "a".repeat(80),
          "ERRORx\nERROR: ok\nERROR\n");

  @Test
  void findPredicateReplaceAndSplitAgreeWithJdk() {
    for (int flags : new int[] {0, Pattern.UNIX_LINES}) {
      for (String regex : REGEXES) {
        Pattern pattern = Pattern.compile(regex, flags);
        java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex, flags);
        for (String input : INPUTS) {
          String label = "%s (flags=%d) on %s".formatted(regex, flags, escape(input));
          List<MatchSpan> expected = findAll(jdk.matcher(input));
          assertThat(findAll(pattern.matcher(input))).as(label).isEqualTo(expected);
          assertThat(pattern.asPredicate().test(input))
              .as("predicate " + label)
              .isEqualTo(!expected.isEmpty());
          assertThat(pattern.matcher(input).replaceAll("<>"))
              .as("replaceAll " + label)
              .isEqualTo(jdk.matcher(input).replaceAll("<>"));
          assertThat(pattern.split(input, -1)).as("split " + label).isEqualTo(jdk.split(input, -1));

          Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
          assertThat(pattern.find(utf8)).as("utf8 find " + label).isEqualTo(!expected.isEmpty());
          assertThat(findAllUtf8(pattern, input))
              .as("utf8 matcher " + label)
              .isEqualTo(toUtf8Spans(input, expected));
        }
      }
    }
  }

  @Test
  void denseOverlappingAndMultiLineLiteralFalseHitsAgreeWithJdk() {
    String longRepeat = "a".repeat(40);
    String multiLine = "a\nx".repeat(8);
    List<String> regexes =
        List.of(
            "(?m)^" + longRepeat + "Z",
            "(?dm)^" + longRepeat + "Z",
            "(?m)^" + multiLine + "Z",
            "(?dm)^" + multiLine + "Z");
    List<String> inputs =
        List.of(
            "x" + "a".repeat(200) + "\n" + longRepeat + "Z\n",
            "x" + "a".repeat(200),
            "xa\n".repeat(40) + multiLine + "Z\n",
            "xa\n".repeat(40));

    for (String regex : regexes) {
      Pattern pattern = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : inputs) {
        List<MatchSpan> expected = findAll(jdk.matcher(input));
        assertThat(findAll(pattern.matcher(input))).as(regex).isEqualTo(expected);
        assertThat(findAllUtf8(pattern, input))
            .as("UTF-8 " + regex)
            .isEqualTo(toUtf8Spans(input, expected));
      }
    }
  }

  @Test
  void findFromEveryOffsetMatchesJdkIncludingMidCrLfAndSurrogates() {
    List<String> regexes =
        List.of(
            "(?m)^ERROR:.*$",
            "(?dm)^ERROR:.*$",
            "(?im)^ERROR:.*$",
            "(?m)^[#;].*$",
            "(?m)^\\d{4}-.*$",
            "(?dm)^\\d{4}-.*$",
            "(?m)^😀.*",
            "(?m)^");
    List<String> inputs =
        List.of(
            "😀\r\nERROR: x\r#y\u00852026-01\u2028😀ok\u2029\n",
            "\r\nERROR: a\r\n",
            "xERROR: b\nERROR: c");

    for (String regex : regexes) {
      Pattern pattern = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : inputs) {
        Matcher matcher = pattern.matcher(input);
        java.util.regex.Matcher jdkMatcher = jdk.matcher(input);
        for (int offset = 0; offset <= input.length(); offset++) {
          boolean jdkFound = jdkMatcher.find(offset);
          boolean actualFound = matcher.find(offset);
          String label = "%s offset=%d on %s".formatted(regex, offset, escape(input));
          assertThat(actualFound).as(label).isEqualTo(jdkFound);
          if (jdkFound) {
            assertThat(matcher.start()).as("start " + label).isEqualTo(jdkMatcher.start());
            assertThat(matcher.end()).as("end " + label).isEqualTo(jdkMatcher.end());
          }
        }

        byte[] utf8Bytes = input.getBytes(UTF_8);
        Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(utf8Bytes));
        for (int charOffset = 0; charOffset <= input.length(); charOffset++) {
          if (charOffset < input.length()
              && charOffset > 0
              && Character.isLowSurrogate(input.charAt(charOffset))
              && Character.isHighSurrogate(input.charAt(charOffset - 1))) {
            continue;
          }
          // Opaque anchoring region starting between \r and \n is an approved SafeRE divergence.
          if (charOffset > 0
              && charOffset < input.length()
              && input.charAt(charOffset - 1) == '\r'
              && input.charAt(charOffset) == '\n') {
            continue;
          }
          int byteOffset = byteOffset(input, charOffset);
          java.util.regex.Matcher jdkRegion = jdk.matcher(input).region(charOffset, input.length());
          boolean jdkFound = jdkRegion.find();
          boolean actualFound = utf8Matcher.region(byteOffset, utf8Bytes.length).find();
          String label =
              "UTF-8 region %s charOffset=%d on %s".formatted(regex, charOffset, escape(input));
          assertThat(actualFound).as(label).isEqualTo(jdkFound);
          if (jdkFound) {
            assertThat(utf8Matcher.start())
                .as("start " + label)
                .isEqualTo(byteOffset(input, jdkRegion.start()));
            assertThat(utf8Matcher.end())
                .as("end " + label)
                .isEqualTo(byteOffset(input, jdkRegion.end()));
          }
        }
      }
    }
  }

  @Test
  void regionsAndSlicedUtf8RespectOpaqueAndTransparentBounds() {
    List<String> regexes =
        List.of(
            "(?m)^ERROR:.*$",
            "(?dm)^ERROR:.*$",
            "(?m)^\\[.*\\]",
            "(?m)^[#;].*",
            "(?dm)^\\d{4}-.*",
            "(?m)^");
    record RegionCase(String text, int start, int end) {}
    List<RegionCase> cases =
        List.of(
            new RegionCase("\nERROR: mid\n", 1, 11),
            new RegionCase("xxERROR: mid\nERROR: next\n", 2, 24),
            new RegionCase("a\r\nERROR: crlf\r\n", 2, 14),
            new RegionCase("a\r\n[tag]\r\n", 1, 9),
            new RegionCase("a\r\n#c\r\n", 2, 6),
            new RegionCase("x\n2026-01\r\n2026-02\n", 2, 18),
            new RegionCase("prefix\r\n", 7, 8),
            new RegionCase("prefix\r\n", 6, 7),
            new RegionCase("a\nb", 1, 1));

    for (String regex : regexes) {
      Pattern pattern = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (RegionCase rc : cases) {
        for (boolean anchoring : new boolean[] {false, true}) {
          for (boolean transparent : new boolean[] {false, true}) {
            // Opaque anchoring contexts starting between \r and \n are an approved SafeRE
            // divergence from JDK (see LineAnchorRegionTest).
            if (anchoring
                && !transparent
                && rc.start() > 0
                && rc.start() < rc.text().length()
                && rc.text().charAt(rc.start() - 1) == '\r'
                && rc.text().charAt(rc.start()) == '\n') {
              continue;
            }
            String label =
                "%s [%d,%d) anchoring=%s transparent=%s on %s"
                    .formatted(
                        regex, rc.start(), rc.end(), anchoring, transparent, escape(rc.text()));
            Matcher actual =
                pattern
                    .matcher(rc.text())
                    .region(rc.start(), rc.end())
                    .useAnchoringBounds(anchoring)
                    .useTransparentBounds(transparent);
            java.util.regex.Matcher expected =
                jdk.matcher(rc.text())
                    .region(rc.start(), rc.end())
                    .useAnchoringBounds(anchoring)
                    .useTransparentBounds(transparent);
            List<MatchSpan> expectedSpans = findAll(expected);
            assertThat(findAll(actual)).as(label).isEqualTo(expectedSpans);

            if (anchoring && !transparent) {
              byte[] bytes = rc.text().getBytes(UTF_8);
              Utf8Matcher utf8Actual =
                  pattern
                      .matcher(Utf8Input.validated(bytes))
                      .region(byteOffset(rc.text(), rc.start()), byteOffset(rc.text(), rc.end()));
              assertThat(findAllUtf8(utf8Actual, bytes))
                  .as("UTF-8 " + label)
                  .isEqualTo(toUtf8Spans(rc.text(), expectedSpans));
            }
          }
        }

        // Sliced Utf8Input with surrounding terminators must act as an isolated logical input.
        String logical = rc.text().substring(rc.start(), rc.end());
        byte[] logicalBytes = logical.getBytes(UTF_8);
        byte[] padded = ("\n\r" + logical + "\n\r").getBytes(UTF_8);
        int sliceOffset = "\n\r".getBytes(UTF_8).length;
        Utf8Input sliced = Utf8Input.validated(padded, sliceOffset, logicalBytes.length);
        List<MatchSpan> expectedLogical = findAll(jdk.matcher(logical));
        assertThat(pattern.find(sliced))
            .as("sliced find %s on %s", regex, escape(logical))
            .isEqualTo(!expectedLogical.isEmpty());
        assertThat(findAllUtf8(pattern.matcher(sliced), logicalBytes))
            .as("sliced matcher %s on %s", regex, escape(logical))
            .isEqualTo(toUtf8Spans(logical, expectedLogical));
      }
    }
  }

  private static List<MatchSpan> findAll(Matcher matcher) {
    List<MatchSpan> spans = new ArrayList<>();
    while (matcher.find()) {
      MatchResult mr = matcher.toMatchResult();
      spans.add(new MatchSpan(mr.start(), mr.end(), mr.group()));
    }
    return spans;
  }

  private static List<MatchSpan> findAll(java.util.regex.Matcher matcher) {
    List<MatchSpan> spans = new ArrayList<>();
    while (matcher.find()) {
      MatchResult mr = matcher.toMatchResult();
      spans.add(new MatchSpan(mr.start(), mr.end(), mr.group()));
    }
    return spans;
  }

  private static List<MatchSpan> findAllUtf8(Pattern pattern, String input) {
    byte[] bytes = input.getBytes(UTF_8);
    return findAllUtf8(pattern.matcher(Utf8Input.validated(bytes)), bytes);
  }

  private static List<MatchSpan> findAllUtf8(Utf8Matcher matcher, byte[] bytes) {
    List<MatchSpan> spans = new ArrayList<>();
    while (matcher.find()) {
      spans.add(
          new MatchSpan(
              matcher.start(),
              matcher.end(),
              new String(bytes, matcher.start(), matcher.end() - matcher.start(), UTF_8)));
    }
    return spans;
  }

  private static List<MatchSpan> toUtf8Spans(String input, List<MatchSpan> spans) {
    return spans.stream()
        .map(s -> new MatchSpan(byteOffset(input, s.start()), byteOffset(input, s.end()), s.text()))
        .toList();
  }

  private static int byteOffset(String input, int offset) {
    return input.substring(0, offset).getBytes(UTF_8).length;
  }

  private static String escape(String text) {
    return text.replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\u0085", "\\u0085")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029");
  }
}

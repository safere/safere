// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Patterns whose default {@code find()} runner never runs the forward DFA build its program and
 * setup on first use. Each test compiles a fresh pattern and starts with an operation other than
 * String {@code find()}, so that operation is the one that builds the DFA.
 */
@DisabledForCrosscheck("inspects deferred engine preparation and compares with the JDK")
class DeferredForwardDfaTest {
  private static final List<String> KEYWORD_PATTERNS =
      List.of("(?i)\\b(error|warning|timeout)\\b", "(?i)\\b(?:red|green|blue)\\b");

  private static final List<String> SINGLE_CLASS_PATTERNS = List.of("[a-z]", "\\p{L}", "[^,]");

  private static final List<String> ONE_PASS_PATTERNS =
      List.of("^(\\d{4})-(\\d{2})-(\\d{2})", "^([a-z]+)=([0-9]+)$", "\\A(\\w+)@(\\w+)\\.com");

  private static final List<String> PATTERNS = concat(SINGLE_CLASS_PATTERNS, ONE_PASS_PATTERNS);

  private static final List<String> PARITY_PATTERNS =
      concat(SINGLE_CLASS_PATTERNS, ONE_PASS_PATTERNS, KEYWORD_PATTERNS);

  private static final List<String> TEXTS =
      List.of(
          "",
          "a",
          ",",
          "\u00e9",
          "2026-12-03",
          "2026-12-03T00:00",
          "key=42",
          "key=42\n",
          "key=x",
          "user@example.com",
          "an ERROR here",
          "red",
          "reddish blue",
          "Timeout",
          ",,,x",
          "x".repeat(70_000) + " warning",
          "2026-12-03" + "x".repeat(70_000),
          "abc=" + "1".repeat(70_000));

  @SafeVarargs
  private static List<String> concat(List<String>... groups) {
    List<String> all = new ArrayList<>();
    for (List<String> group : groups) {
      all.addAll(group);
    }
    return all;
  }

  /** Single-class patterns match most characters of the long texts; keep those tests short. */
  private static List<String> texts(String regex) {
    if (!SINGLE_CLASS_PATTERNS.contains(regex)) {
      return TEXTS;
    }
    return TEXTS.stream().filter(t -> t.length() < 1_000).toList();
  }

  private static Object field(Pattern pattern, String name) throws ReflectiveOperationException {
    // Inspect fields directly: accessors would build deferred artifacts.
    Field field = Pattern.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(pattern);
  }

  @Test
  void runnersDeferTheForwardDfa() throws ReflectiveOperationException {
    for (String regex : SINGLE_CLASS_PATTERNS) {
      assertThat(Pattern.compile(regex).preparedMatchRunner(false))
          .as(regex)
          .isInstanceOf(Matcher.SingleCharClassPreparedRunner.class);
    }
    for (String regex : ONE_PASS_PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.preparedMatchRunner(false))
          .as(regex)
          .isInstanceOf(Matcher.OnePassAnchoredPreparedRunner.class);
      assertThat(pattern.canOnePassFind()).as(regex).isTrue();
    }
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.forwardDfaSupported()).as(regex).isTrue();
      assertThat(field(pattern, "forwardDfaSetup")).as(regex).isNull();
      assertThat(field(pattern, "flatProg")).as(regex).isNull();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // The OnePass runner's text limit without groups is short, so find() usually needs the DFA.
        "^\\d{4}-\\d{2}-\\d{2}",
        // A repeated class takes the forward DFA in String find().
        "\\p{IsGreek}+",
        "[a-z]+",
        // OnePass cannot answer find() for a nullable pattern.
        "^(a*)",
        // Keyword alternations search with the forward DFA like other alternations.
        "(?i)\\b(error|warning|timeout)\\b",
        "(?i)\\b(?:red|green|blue)\\b"
      })
  void runnersWhoseFindUsesTheForwardDfaPrepareItEagerly(String regex)
      throws ReflectiveOperationException {
    assertThat(field(Pattern.compile(regex), "forwardDfaSetup")).as(regex).isNotNull();
  }

  @Test
  void firstOperationFind() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        assertFindAll(regex, Pattern.compile(regex).matcher(text), text);
      }
    }
  }

  @Test
  void firstOperationMatches() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        Matcher actual = Pattern.compile(regex).matcher(text);
        java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(text);
        boolean matched = expected.matches();
        assertThat(actual.matches())
            .as("%s matches %s", regex, abbreviate(text))
            .isEqualTo(matched);
        if (matched) {
          assertGroups(regex, text, actual, expected);
        }
      }
    }
  }

  @Test
  void firstOperationLookingAt() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        Matcher actual = Pattern.compile(regex).matcher(text);
        java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(text);
        boolean matched = expected.lookingAt();
        assertThat(actual.lookingAt())
            .as("%s lookingAt %s", regex, abbreviate(text))
            .isEqualTo(matched);
        if (matched) {
          assertGroups(regex, text, actual, expected);
        }
      }
    }
  }

  @Test
  void firstOperationRegionFind() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        if (text.length() < 2) {
          continue;
        }
        int start = 1;
        int end = text.length() - 1;
        Matcher actual = Pattern.compile(regex).matcher(text).region(start, end);
        java.util.regex.Matcher expected =
            java.util.regex.Pattern.compile(regex).matcher(text).region(start, end);
        while (expected.find()) {
          assertThat(actual.find()).as("%s region find %s", regex, abbreviate(text)).isTrue();
          assertGroups(regex, text, actual, expected);
        }
        assertThat(actual.find()).as("%s region find %s", regex, abbreviate(text)).isFalse();
      }
    }
  }

  @Test
  void firstOperationUtf8() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        if (!text.chars().allMatch(c -> c < 0x80)) {
          continue; // Byte offsets equal char offsets only for ASCII text.
        }
        byte[] bytes = text.getBytes(UTF_8);
        java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
        assertThat(Pattern.compile(regex).matcher(Utf8Input.trusted(bytes)).matches())
            .as("%s UTF-8 matches %s", regex, abbreviate(text))
            .isEqualTo(jdk.matcher(text).matches());

        Utf8Matcher actual = Pattern.compile(regex).matcher(Utf8Input.trusted(bytes));
        java.util.regex.Matcher expected = jdk.matcher(text);
        while (expected.find()) {
          assertThat(actual.find()).as("%s UTF-8 find %s", regex, abbreviate(text)).isTrue();
          assertThat(actual.start()).isEqualTo(expected.start());
          assertThat(actual.end()).isEqualTo(expected.end());
        }
        assertThat(actual.find()).as("%s UTF-8 find %s", regex, abbreviate(text)).isFalse();
      }
    }
  }

  @Test
  void firstOperationReplaceAndSplit() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
        assertThat(Pattern.compile(regex).matcher(text).replaceAll("<$0>"))
            .as("%s replaceAll %s", regex, abbreviate(text))
            .isEqualTo(jdk.matcher(text).replaceAll("<$0>"));
        assertThat(Pattern.compile(regex).matcher(text).replaceFirst("<$0>"))
            .as("%s replaceFirst %s", regex, abbreviate(text))
            .isEqualTo(jdk.matcher(text).replaceFirst("<$0>"));
        assertThat(Pattern.compile(regex).split(text, -1))
            .as("%s split %s", regex, abbreviate(text))
            .containsExactly(jdk.split(text, -1));
      }
    }
  }

  @Test
  void firstOperationPredicates() {
    for (String regex : PARITY_PATTERNS) {
      for (String text : texts(regex)) {
        boolean expected = java.util.regex.Pattern.compile(regex).matcher(text).find();
        assertThat(Pattern.compile(regex).asPredicate().test(text))
            .as("%s asPredicate %s", regex, abbreviate(text))
            .isEqualTo(expected);
        if (text.chars().allMatch(c -> c < 0x80)) {
          assertThat(Pattern.compile(regex).find(Utf8Input.trusted(text.getBytes(UTF_8))))
              .as("%s find(Utf8Input) %s", regex, abbreviate(text))
              .isEqualTo(expected);
        }
      }
    }
  }

  @Test
  void concurrentFirstUse() throws Exception {
    String longLine = "2026-12-03" + "x".repeat(70_000);
    int threads = 8;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 20; round++) {
        Pattern date = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})");
        Pattern keyword = Pattern.compile("(?i)\\b(error|warning|timeout)\\b");
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          results.add(
              executor.submit(() -> {
                start.await();
                Matcher longMatch = date.matcher(longLine);
                return longMatch.find()
                    && longMatch.group(3).equals("03")
                    && !date.matcher(longLine).matches()
                    && date.matcher("2026-12-03").matches()
                    && keyword.matcher("Timeout").matches()
                    && !keyword.matcher("timeouts").matches()
                    && keyword.matcher("a timeout").region(1, 9).find();
              }));
        }
        start.countDown();
        for (Future<Boolean> result : results) {
          assertThat(result.get()).isTrue();
        }
      }
    } finally {
      executor.shutdownNow();
    }
  }

  private static void assertFindAll(String regex, Matcher actual, String text) {
    java.util.regex.Matcher expected = java.util.regex.Pattern.compile(regex).matcher(text);
    while (expected.find()) {
      assertThat(actual.find()).as("%s find %s", regex, abbreviate(text)).isTrue();
      assertGroups(regex, text, actual, expected);
    }
    assertThat(actual.find()).as("%s find %s", regex, abbreviate(text)).isFalse();
  }

  private static void assertGroups(
      String regex, String text, Matcher actual, java.util.regex.Matcher expected) {
    assertThat(actual.groupCount()).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g))
          .as("%s start(%d) in %s", regex, g, abbreviate(text))
          .isEqualTo(expected.start(g));
      assertThat(actual.end(g))
          .as("%s end(%d) in %s", regex, g, abbreviate(text))
          .isEqualTo(expected.end(g));
    }
  }

  private static String abbreviate(String text) {
    return text.length() <= 40 ? text : text.substring(0, 40) + "...(" + text.length() + ")";
  }
}

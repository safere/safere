// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * OnePass extracts captures for lazy one-pass programs only between bounds a DFA has fixed. Every
 * observable result must match both the JDK and SafeRE with OnePass disabled, and diagnostics must
 * confirm OnePass actually extracts captures without ever running as primary matcher.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("compares forced SafeRE engine paths and diagnostics with the JDK")
class LazyOnePassSubmatchTest {
  // Disable fixed-offset derivation so derivable lazy patterns still exercise OnePass submatch
  // extraction rather than deriving inner captures arithmetically from group-zero bounds.
  private static final EnginePathOptions WITHOUT_FIXED_OFFSET =
      EnginePathOptions.builder().fixedOffsetCaptures(false).build();
  private static final EnginePathOptions WITHOUT_ONE_PASS =
      EnginePathOptions.builder().onePass(false).fixedOffsetCaptures(false).build();

  // Includes inputs longer than Matcher's capture-preference threshold (512) so anchored, matches,
  // and lookingAt paths exercise DFA + OnePass submatch even after inner captures are observed.
  private static final List<String> INPUTS =
      List.of(
          "",
          "aab",
          "xaab xab xb",
          "<tag> <x> <>",
          "k=123; k=4; k=;",
          "bbbxabbby",
          "bbbxabbby\n",
          "\"q\" \"\" \"r\"",
          "foo bar\nbaz",
          "abc\n",
          "abc\r\n",
          "ab12 abcd3",
          "AbC9  x ",
          "kK=",
          "éé😀 é😀",
          "a\n",
          "b".repeat(550) + "xaby",
          "a".repeat(550));

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<([^>]*?)>",
        "k=(\\d+?);",
        "^b*x(?:(?<retained>a)?b)*?y",
        "^b*x(?:(a)?b)*?y$",
        "\"([^\"]*?)\"",
        "x(a)??b",
        "(\\w+?)\\b",
        "(\\w+?)\\s",
        "(?m)^(\\w+?)$",
        "^([a-z]+?)$",
        "(?d)^([^\\n]+?)$",
        "([a-z]+?)\\Z",
        "([a-z]{2,4}?)(\\d)",
        "([A-Za-z0-9]+?) +",
        "(?i)(k+?)=",
        "(é+?)(😀)",
        "(?s)(.+?)$",
        "(a{1,3}?)(b)",
        "(a)(?:b)??(c)?",
        "\\b(\\w+?)\\b",
        "(a*?)",
        "x(\\d*?)",
        "(b??)c?"
      })
  void lazyOnePassCapturesMatchJdkAndExactEngines(String regex) {
    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });

    Pattern probe = Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET);
    assertThat(probe.canOnePassSubmatch()).as(regex).isTrue();
    assertThat(probe.canOnePassPrimary()).as(regex).isFalse();
    assertThat(probe.canOnePassFind()).as(regex).isFalse();
    boolean expectsReplaceDfaOptimized =
        !(probe.prog().anchorEnd() && !probe.prog().anchorStart())
            && !probe.matchDescriptor().hasFindFastPath();

    Pattern exact = Pattern.compile(regex, 0, WITHOUT_ONE_PASS);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    int groupCount = jdk.matcher("").groupCount();
    int numCaptures = probe.prog().numCaptures();
    String template = template(groupCount);

    boolean sawTemplateOnePass = false;
    boolean sawResolveCapturesOnePass = false;

    for (String input : INPUTS) {
      for (int[] region : regions(input)) {
        // Compile a fresh Pattern per operation so capture-demand history never shortcuts to
        // BitState before OnePass capture resolution is exercised.
        Pattern freshFind = Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET);
        assertThat(finds(freshFind.matcher(input).region(region[0], region[1])))
            .as("/%s/ on len=%d %s", regex, input.length(), Arrays.toString(region))
            .isEqualTo(finds(jdk.matcher(input).region(region[0], region[1])))
            .isEqualTo(finds(exact.matcher(input).region(region[0], region[1])));
      }
      assertThat(utf8Finds(Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET), input))
          .isEqualTo(utf8Finds(exact, input));

      int beforeTemplateReplace = events.size();
      assertThat(
              Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET).matcher(input).replaceAll(template))
          .isEqualTo(jdk.matcher(input).replaceAll(template));
      sawTemplateOnePass |= usedOnePassForReplacement(events, beforeTemplateReplace);

      // Functional replacement calls find() and snapshots each match while diagnostics are active.
      // This forces deferred captures to resolve without going through replaceDfaOptimized.
      int beforeFunctionalReplace = events.size();
      assertThat(
              Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET)
                  .matcher(input)
                  .replaceAll(result -> template))
          .isEqualTo(jdk.matcher(input).replaceAll(result -> template));
      sawResolveCapturesOnePass |= usedOnePassForReplacement(events, beforeFunctionalReplace);

      assertThat(
              Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET).matcher(input).replaceFirst(template))
          .isEqualTo(jdk.matcher(input).replaceFirst(template));
      assertThat(Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET).split(input, -1))
          .containsExactly(jdk.split(input, -1));
      assertThat(anchored(Pattern.compile(regex, 0, WITHOUT_FIXED_OFFSET).matcher(input)))
          .isEqualTo(anchored(jdk.matcher(input)));

      // Direct endMatch=true OnePass canary at exact DFA bounds below Matcher routing.
      Matcher exactMatcher = exact.matcher(input);
      while (exactMatcher.find()) {
        int[] expectedGroups = new int[2 * numCaptures];
        for (int g = 0; g < numCaptures; g++) {
          expectedGroups[2 * g] = exactMatcher.start(g);
          expectedGroups[2 * g + 1] = exactMatcher.end(g);
        }
        int[] onePassGroups =
            probe
                .onePass()
                .search(input, exactMatcher.start(), exactMatcher.end(), true, numCaptures);
        assertThat(onePassGroups)
            .as("/%s/ direct OnePass [%d,%d]", regex, exactMatcher.start(), exactMatcher.end())
            .containsExactly(expectedGroups);
      }
    }

    assertThat(events)
        .as("/%s/ must never run OnePass as primary matcher", regex)
        .noneMatch(event -> event.boundaryStrategy() == MatchStrategy.ONE_PASS);
    assertThat(events)
        .as("/%s/ must defer captures on DFA find()", regex)
        .anyMatch(event ->
            event.operation() == MatchOperation.FIND
                && event.captureMode() == CaptureMode.DEFERRED);
    assertThat(sawResolveCapturesOnePass)
        .as("/%s/ must run OnePass via resolveCapturesOnInput", regex)
        .isTrue();
    if (expectsReplaceDfaOptimized) {
      assertThat(sawTemplateOnePass)
          .as("/%s/ must run OnePass via replaceDfaOptimized", regex)
          .isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"(a+?)(a+)", "(a+?)(?:a+)?", "^(.*?)x(.*)$", "((?:a|ab)+?)c", "(a*?)*b"})
  void ambiguousLazyProgramsKeepTheExactEngines(String regex) {
    assertThat(Pattern.compile(regex).canOnePassSubmatch()).isFalse();
  }

  private static boolean usedOnePassForReplacement(List<OperationDiagnostics> events, int start) {
    for (int i = start; i < events.size(); i++) {
      OperationDiagnostics event = events.get(i);
      if (event.operation() == MatchOperation.REPLACE_ALL
          && event.captureStrategy() == MatchStrategy.ONE_PASS) {
        return true;
      }
    }
    return false;
  }

  private static List<int[]> regions(String input) {
    List<int[]> regions = new ArrayList<>();
    regions.add(new int[] {0, input.length()});
    if (input.length() > 2 && !Character.isLowSurrogate(input.charAt(1))) {
      int end = input.length() - 1;
      if (Character.isLowSurrogate(input.charAt(end))) {
        end--;
      }
      regions.add(new int[] {1, end});
    }
    return regions;
  }

  private static String template(int groups) {
    StringBuilder sb = new StringBuilder("<");
    for (int group = 1; group <= groups; group++) {
      sb.append("[$").append(group).append(']');
    }
    return sb.append('>').toString();
  }

  private static List<String> finds(Matcher matcher) {
    List<String> out = new ArrayList<>();
    while (matcher.find()) {
      StringBuilder sb = new StringBuilder();
      for (int group = 0; group <= matcher.groupCount(); group++) {
        sb.append(matcher.start(group)).append(',').append(matcher.end(group)).append(' ');
      }
      out.add(sb.toString());
    }
    return out;
  }

  private static List<String> finds(java.util.regex.Matcher matcher) {
    List<String> out = new ArrayList<>();
    while (matcher.find()) {
      StringBuilder sb = new StringBuilder();
      for (int group = 0; group <= matcher.groupCount(); group++) {
        sb.append(matcher.start(group)).append(',').append(matcher.end(group)).append(' ');
      }
      out.add(sb.toString());
    }
    return out;
  }

  private static List<String> utf8Finds(Pattern pattern, String input) {
    int groups = pattern.matcher("").groupCount();
    Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    List<String> out = new ArrayList<>();
    while (matcher.find()) {
      StringBuilder sb = new StringBuilder();
      for (int group = 0; group <= groups; group++) {
        sb.append(matcher.start(group)).append(',').append(matcher.end(group)).append(' ');
      }
      out.add(sb.toString());
    }
    return out;
  }

  private static String anchored(Matcher matcher) {
    StringBuilder sb = new StringBuilder();
    if (matcher.matches()) {
      sb.append(matcher.start(0)).append(matcher.end(0));
      for (int group = 1; group <= matcher.groupCount(); group++) {
        sb.append(',').append(matcher.start(group)).append(matcher.end(group));
      }
    }
    sb.append('|');
    matcher.reset();
    if (matcher.lookingAt()) {
      for (int group = 0; group <= matcher.groupCount(); group++) {
        sb.append(',').append(matcher.start(group)).append(matcher.end(group));
      }
    }
    return sb.toString();
  }

  private static String anchored(java.util.regex.Matcher matcher) {
    StringBuilder sb = new StringBuilder();
    if (matcher.matches()) {
      sb.append(matcher.start(0)).append(matcher.end(0));
      for (int group = 1; group <= matcher.groupCount(); group++) {
        sb.append(',').append(matcher.start(group)).append(matcher.end(group));
      }
    }
    sb.append('|');
    matcher.reset();
    if (matcher.lookingAt()) {
      for (int group = 0; group <= matcher.groupCount(); group++) {
        sb.append(',').append(matcher.start(group)).append(matcher.end(group));
      }
    }
    return sb.toString();
  }
}

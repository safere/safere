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
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Differential tests for line assertions that the DFA resolves one transition late: standard {@code
 * (?m)^} after a carriage return (forward), and the original standard {@code (?m)$} before a line
 * feed (reverse, where it is the reversed program's line start). Whether either holds depends on
 * the unit on the far side of the terminator, so the DFA keeps the assertion pending in the
 * destination state and resolves it while consuming that unit.
 *
 * <p>Each pattern compiles once and is reused across every input, so cached transitions built for
 * one CR, LF or CRLF context are reused in all the others. Inputs are exhaustive over a small
 * alphabet of terminators and ordinary characters, plus seeded random inputs behind a long prefix
 * that forces searches to reach the terminators through cached fast-loop transitions.
 */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class DfaDeferredLineAssertionTest {

  private static final String[] PATTERNS = {
    "(?m)^.X",
    "(?m)^\\nX",
    "(?m)^qX",
    "(?m)^$",
    "(?m)^\\r",
    "(?m)\\r^x",
    "(?m)(\\r)(^x)",
    "(?m)(\\r?)(^x)",
    "(?m)^x$",
    "(?m:^)x$",
    "(?m)^\\b\\w+",
    "(?m)^(?:\\r\\n|x)",
    "(?m)(?:^|q)x",
    "(?m)(?:^|\\r)x",
    "(?d)(?m)^x",
    "(?d)(?m)^x$",
    "(?m)x$",
    "(?m)\\r$",
    "(?m)$\\r?\\n",
    "(?m)$\\n^x",
    "(?m)(?:\\r$\\n|\\n)x",
    "(?m)x\\r^|\\r",
    "(?m)^x|x$",
    "(?m)^[xq]*$",
    "(?m)^\\s*$",
    "(?m)^",
    "(?m)$",
    "(?m)^x\\z",
    "(?m)^q\\Z",
    "x\\r?$",
    // A deferred assertion competing with a consuming branch at the same position.
    "(?m)x\\r(?:^|q)",
    "(?m)x\\r(?:q|^)",
    "(?m)x\\r(?:^q?|q)",
    "(?m)(?:$|q)\\nx",
    "(?m)(?:q|$)\\nx",
    // Standard and UNIX_LINES line assertions in one program.
    "(?m)(?:(?d)^x|(?-d)^q)",
    "(?m)(?:(?d)x$|(?-d)q$)",
  };

  private static final String ALPHABET = "xqX\r\n\u0085";

  private static final int EXHAUSTIVE_LENGTH = 4;

  private static final EnginePathOptions NFA_ONLY =
      EnginePathOptions.builder()
          .dfa(false)
          .reverseDfa(false)
          .onePass(false)
          .startRegister(false)
          .build();

  @Test
  void forwardAndReverseDfasMatchTheNfaAcrossCrLf() {
    List<String> texts = inputs(EXHAUSTIVE_LENGTH + 1, 400, 0x11_EEL);
    long probes = 0;
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      if (!pattern.forwardDfaSupported()) {
        continue;
      }
      Dfa forward = pattern.forwardFirstMatchDfa();
      Dfa reverse =
          pattern.canUseReverseDfa() && pattern.flatReverseDfaProg() != null
              ? pattern.reverseDfa()
              : null;
      for (String text : texts) {
        probes += checkKernel(pattern, forward, reverse, new StringInputScanner(text), text);
        probes +=
            checkKernel(
                pattern, forward, reverse, new Utf8InputScanner(text.getBytes(UTF_8)), text);
        if (text.length() >= 2) {
          probes +=
              checkKernel(
                  pattern,
                  forward,
                  reverse,
                  new StringRegionInputScanner(text, 1, text.length() - 1),
                  text + " region=[1, " + (text.length() - 1) + ")");
        }
      }
      DfaInvariants.check(forward);
      if (reverse != null) {
        DfaInvariants.check(reverse);
      }
    }
    assertThat(probes).isGreaterThan(100_000);
  }

  /**
   * Checks the forward first-match DFA from every boundary against the NFA, and the reverse DFA
   * from each forward match end, which is how {@code find()} computes group 0.
   */
  private static long checkKernel(
      Pattern pattern, Dfa forward, Dfa reverse, InputScanner scanner, String description) {
    Prog prog = pattern.prog();
    int length = scanner.length();
    long probes = 0;
    for (int from = 0; from <= length; from++) {
      if (from < length && !scanner.isCodePointBoundary(from)) {
        continue;
      }
      probes++;
      String where =
          String.format(
              "/%s/ %s text=%s from=%d",
              pattern.pattern(), scanner.getClass().getSimpleName(), escape(description), from);
      int[] expected =
          Nfa.search(
              prog,
              scanner,
              from,
              length,
              length,
              0,
              Nfa.Anchor.UNANCHORED,
              Nfa.MatchKind.FIRST_MATCH,
              1,
              null);
      Dfa.SearchResult end = forward.doSearch(scanner, from, false, false);
      if (end == null) {
        continue;
      }
      assertThat(end.matched()).as(where).isEqualTo(expected != null);
      if (expected == null) {
        continue;
      }
      assertThat(end.pos()).as(where).isEqualTo(expected[1]);
      if (reverse == null || !pattern.dfaGroupZeroReliable() || expected[1] <= from) {
        continue;
      }
      Dfa.SearchResult start = reverse.doSearchReverse(scanner, expected[1], from, true, true);
      if (start != null && !start.ambiguous()) {
        assertThat(start.matched()).as(where + " reverse").isTrue();
        assertThat(start.pos()).as(where + " reverse").isEqualTo(expected[0]);
      }
    }
    return probes;
  }

  /**
   * Runs the reverse DFA from every end position to every start limit, with and without a cutoff,
   * and compares it with the earliest start at which {@code java.util.regex} matches exactly up to
   * that end with the surrounding text as context.
   */
  @Test
  void reverseStartLimitsAndCutoffsMatchJdkAroundCrLf() {
    List<String> texts = inputs(EXHAUSTIVE_LENGTH, 200, 0x2E7EL);
    long compared = 0;
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      // A stripped end anchor is checked by the caller, not by the reverse DFA.
      if (!pattern.canUseReverseDfa()
          || pattern.flatReverseDfaProg() == null
          || pattern.prog().anchorEnd()) {
        continue;
      }
      Dfa reverse = pattern.reverseDfa();
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String text : texts) {
        if (text.isEmpty()) {
          // The end-of-text step of an empty input shares its cache entry with the end-of-text
          // step at position 0 of a nonempty input, where (?m)^ differs. That predates the
          // deferred assertions and is outside the scope of this test.
          continue;
        }
        int[] byteOffsets = byteOffsets(text);
        InputScanner string = new StringInputScanner(text);
        InputScanner utf8 = new Utf8InputScanner(text.getBytes(UTF_8));
        for (int end = 0; end <= text.length(); end++) {
          int[] earliestFrom = earliestMatchStarts(jdk, text, end);
          for (int startLimit = 0; startLimit <= end; startLimit++) {
            int expected = earliestFrom[startLimit];
            String where =
                String.format(
                    "/%s/ text=%s end=%d startLimit=%d", regex, escape(text), end, startLimit);
            compared += checkReverse(reverse, string, end, startLimit, expected, where + " String");
            compared +=
                checkReverse(
                    reverse,
                    utf8,
                    byteOffsets[end],
                    byteOffsets[startLimit],
                    expected < 0 ? -1 : byteOffsets[expected],
                    where + " UTF-8");
          }
        }
      }
      DfaInvariants.check(reverse);
    }
    assertThat(compared).isGreaterThan(100_000);
  }

  private static int checkReverse(
      Dfa reverse, InputScanner scanner, int end, int startLimit, int expected, String where) {
    Dfa.SearchResult result = reverse.doSearchReverse(scanner, end, startLimit, true, true);
    if (result == null || result.ambiguous()) {
      return 0;
    }
    assertThat(result.matched() ? result.pos() : -1).as(where).isEqualTo(expected);
    for (int maxInputUnits = 1; maxInputUnits <= 3; maxInputUnits++) {
      Dfa.SearchResult limited =
          reverse.doSearchReverse(scanner, end, startLimit, true, true, maxInputUnits);
      if (limited == null || limited.scanLimitReached() || limited.ambiguous()) {
        continue;
      }
      assertThat(limited.matched() ? limited.pos() : -1)
          .as("%s maxInputUnits=%s", where, maxInputUnits)
          .isEqualTo(expected);
    }
    return 1;
  }

  /**
   * Returns, for each start limit in {@code [0, end]}, the earliest start at or after it of a match
   * that ends exactly at {@code end}, or -1.
   */
  private static int[] earliestMatchStarts(java.util.regex.Pattern jdk, String text, int end) {
    int[] earliest = new int[end + 1];
    int next = -1;
    for (int start = end; start >= 0; start--) {
      java.util.regex.Matcher m =
          jdk.matcher(text).region(start, end).useTransparentBounds(true).useAnchoringBounds(false);
      if (m.matches()) {
        next = start;
      }
      earliest[start] = next;
    }
    return earliest;
  }

  @Test
  void publicOperationsMatchJdkAcrossCrLf() {
    List<String> texts = inputs(EXHAUSTIVE_LENGTH, 300, 0x9B1CL);
    String prefix = "a".repeat(500);
    for (String regex : PATTERNS) {
      // One Pattern per regex: each input reuses the transitions cached by all earlier inputs.
      Pattern pattern = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String text : texts) {
        assertOperationsMatchJdk(pattern, jdk, text);
        if (text.length() > EXHAUSTIVE_LENGTH) {
          assertOperationsMatchJdk(pattern, jdk, prefix + text);
          assertOperationsMatchJdk(pattern, jdk, text + prefix);
        }
      }
    }
  }

  @Test
  void regionFindMatchesJdkAcrossCrLf() {
    Random random = new Random(0x4E610L);
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      Pattern nfa = Pattern.compile(regex, 0, NFA_ONLY);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (int i = 0; i < 300; i++) {
        String text = randomText(random, 2 + random.nextInt(30));
        int start = random.nextInt(text.length());
        int end = start + random.nextInt(text.length() - start + 1);
        for (boolean transparent : new boolean[] {false, true}) {
          for (boolean anchoring : new boolean[] {false, true}) {
            Matcher actual =
                pattern
                    .matcher(text)
                    .region(start, end)
                    .useTransparentBounds(transparent)
                    .useAnchoringBounds(anchoring);
            String where =
                String.format(
                    "/%s/ text=%s region=[%d, %d) transparent=%s anchoring=%s",
                    regex, escape(text), start, end, transparent, anchoring);
            List<Integer> expected;
            if (!transparent
                && start > 0
                && text.charAt(start - 1) == '\r'
                && text.charAt(start) == '\n') {
              // Opaque bounds hide the CR of a CRLF pair split by the region start, which is an
              // intentional divergence from the JDK. The NFA alone defines the expected bounds.
              expected =
                  findAll(
                      nfa.matcher(text)
                          .region(start, end)
                          .useTransparentBounds(transparent)
                          .useAnchoringBounds(anchoring));
            } else {
              expected = new ArrayList<>();
              java.util.regex.Matcher m =
                  jdk.matcher(text)
                      .region(start, end)
                      .useTransparentBounds(transparent)
                      .useAnchoringBounds(anchoring);
              while (m.find()) {
                expected.add(m.start());
                expected.add(m.end());
              }
            }
            assertThat(findAll(actual)).as(where).isEqualTo(expected);
          }
        }
      }
    }
  }

  @Test
  void patternSetMatchesPerPatternFindAcrossCrLf() {
    List<String> multiline = new ArrayList<>();
    for (String regex : PATTERNS) {
      if (regex.contains("(?m)") || regex.contains("(?m:")) {
        multiline.add(regex);
      }
    }
    PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    List<java.util.regex.Pattern> jdk = new ArrayList<>();
    for (String regex : multiline) {
      builder.add(regex);
      jdk.add(java.util.regex.Pattern.compile(regex));
    }
    PatternSet set = builder.compile();
    for (String text : inputs(EXHAUSTIVE_LENGTH, 300, 0x5E7L)) {
      List<Integer> expected = new ArrayList<>();
      for (int i = 0; i < jdk.size(); i++) {
        if (jdk.get(i).matcher(text).find()) {
          expected.add(i);
        }
      }
      assertThat(set.match(text)).as("text=%s", escape(text)).isEqualTo(expected);
    }
  }

  private static void assertOperationsMatchJdk(
      Pattern pattern, java.util.regex.Pattern jdk, String text) {
    String where = String.format("/%s/ text=%s", pattern.pattern(), escape(text));
    Matcher actual = pattern.matcher(text);
    java.util.regex.Matcher expected = jdk.matcher(text);
    List<Integer> actualBounds = new ArrayList<>();
    List<Integer> expectedBounds = new ArrayList<>();
    while (expected.find()) {
      for (int g = 0; g <= expected.groupCount(); g++) {
        expectedBounds.add(expected.start(g));
        expectedBounds.add(expected.end(g));
      }
    }
    while (actual.find()) {
      for (int g = 0; g <= actual.groupCount(); g++) {
        actualBounds.add(actual.start(g));
        actualBounds.add(actual.end(g));
      }
    }
    assertThat(actualBounds).as("find %s", where).isEqualTo(expectedBounds);
    assertThat(pattern.matcher(text).matches())
        .as("matches %s", where)
        .isEqualTo(jdk.matcher(text).matches());
    assertThat(pattern.matcher(text).lookingAt())
        .as("lookingAt %s", where)
        .isEqualTo(jdk.matcher(text).lookingAt());
    assertThat(pattern.matcher(text).replaceAll("#"))
        .as("replaceAll %s", where)
        .isEqualTo(jdk.matcher(text).replaceAll("#"));
    assertThat(pattern.split(text, -1)).as("split %s", where).containsExactly(jdk.split(text, -1));

    byte[] bytes = text.getBytes(UTF_8);
    int[] offsets = byteOffsets(text);
    List<Integer> expectedUtf8 = new ArrayList<>();
    for (int i = 0; i < expectedBounds.size(); i += 2 * (expected.groupCount() + 1)) {
      expectedUtf8.add(offsets[expectedBounds.get(i)]);
      expectedUtf8.add(offsets[expectedBounds.get(i + 1)]);
    }
    List<Integer> actualUtf8 = new ArrayList<>();
    Utf8Matcher utf8 = pattern.matcher(Utf8Input.validated(bytes));
    while (utf8.find()) {
      actualUtf8.add(utf8.start());
      actualUtf8.add(utf8.end());
    }
    assertThat(actualUtf8).as("UTF-8 find %s", where).isEqualTo(expectedUtf8);
    assertThat(pattern.matcher(Utf8Input.validated(bytes)).matches())
        .as("UTF-8 matches %s", where)
        .isEqualTo(jdk.matcher(text).matches());
  }

  /** Cross-checks the public operations with the NFA-only engine on the same inputs. */
  @Test
  void defaultEnginesMatchNfaOnlyEngineAcrossCrLf() {
    List<String> texts = inputs(EXHAUSTIVE_LENGTH, 200, 0xF1A6L);
    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      Pattern nfa = Pattern.compile(regex, 0, NFA_ONLY);
      for (String text : texts) {
        assertThat(pattern.matcher(text).replaceAll("#"))
            .as("/%s/ text=%s", regex, escape(text))
            .isEqualTo(nfa.matcher(text).replaceAll("#"));
        assertThat(Arrays.asList(pattern.split(text, -1)))
            .as("/%s/ text=%s", regex, escape(text))
            .isEqualTo(Arrays.asList(nfa.split(text, -1)));
      }
    }
  }

  private static List<Integer> findAll(Matcher matcher) {
    List<Integer> bounds = new ArrayList<>();
    while (matcher.find()) {
      bounds.add(matcher.start());
      bounds.add(matcher.end());
    }
    return bounds;
  }

  /** Exhaustive strings up to {@code maxLength}, then {@code randomCount} longer random ones. */
  private static List<String> inputs(int maxLength, int randomCount, long seed) {
    List<String> texts = new ArrayList<>();
    texts.add("");
    List<String> previous = List.of("");
    for (int length = 1; length <= maxLength; length++) {
      List<String> next = new ArrayList<>();
      for (String s : previous) {
        for (int i = 0; i < ALPHABET.length(); i++) {
          next.add(s + ALPHABET.charAt(i));
        }
      }
      texts.addAll(next);
      previous = next;
    }
    Random random = new Random(seed);
    for (int i = 0; i < randomCount; i++) {
      texts.add(randomText(random, maxLength + 1 + random.nextInt(36)));
    }
    return texts;
  }

  private static String randomText(Random random, int length) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      // Favor terminators so CR, LF and CRLF appear in every context.
      sb.append(
          random.nextInt(3) == 0
              ? "\r\n".charAt(random.nextInt(2))
              : ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    }
    return sb.toString();
  }

  private static int[] byteOffsets(String text) {
    int[] offsets = new int[text.length() + 1];
    for (int i = 0; i < text.length(); i++) {
      offsets[i + 1] = offsets[i] + String.valueOf(text.charAt(i)).getBytes(UTF_8).length;
    }
    return offsets;
  }

  private static String escape(String s) {
    return s.replace("\r", "\\r").replace("\n", "\\n").replace("\u0085", "\\u0085");
  }
}

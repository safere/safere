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
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Differential tests for the DFA sandwich that {@code find()}, {@code split} and {@code replaceAll}
 * use to compute group-0 bounds.
 *
 * <p>All three run an unanchored forward DFA to the leftmost-first match end {@code E}, then a
 * reverse DFA anchored at {@code E} to the match start {@code S}. They differ in whether they then
 * run a third, anchored forward DFA pass from {@code S}: {@code find()} runs it for programs with
 * text anchors, {@code split} always runs it, and {@code replaceAll} never does. The reverse DFA's
 * start state at {@code E} reads its assertion context from the real text, so the third pass should
 * always end at {@code E}. These tests check that claim directly on the DFAs, and check that the
 * public operations agree with the NFA and with {@code java.util.regex}.
 *
 * <p>The random grammar mixes line and text anchors, word boundaries, {@code MULTILINE}, {@code
 * UNIX_LINES}, {@code DOTALL}, CRLF and the Unicode line terminators. Inputs often end in line
 * terminators, so matches straddle the DFA's position-dependent threshold before the trailing
 * terminators. Set {@code -Dsafere.sandwich.patterns=N} for a longer run.
 */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class DfaSandwichDifferentialTest {

  private static final int PATTERNS = Integer.getInteger("safere.sandwich.patterns", 200);
  private static final long SEED = Long.getLong("safere.sandwich.seed", 0x5A4D_1C4EL);
  private static final boolean VERBOSE = Boolean.getBoolean("safere.sandwich.verbose");
  private static final int TEXTS_PER_PATTERN = 24;
  private static final int MAX_FAILURES = Integer.getInteger("safere.sandwich.maxFailures", 20);

  private static final EnginePathOptions NFA_ONLY =
      EnginePathOptions.builder()
          .dfa(false)
          .reverseDfa(false)
          .onePass(false)
          .startRegister(false)
          .build();

  private static final String[] ATOMS = {
    "a", "b", "ab", "x", "\\w", "\\W", "\\s", "\\S", ".", "[ab]", "[^a]", "[a\\n]", "\\n", "\\r",
    "\\r\\n", "\\u0085", "\\u2028", "\\u2029", "\u00e9", " ", "\\d", "_",
  };

  private static final String[] ASSERTIONS = {"^", "$", "\\A", "\\z", "\\Z", "\\b", "\\B"};

  private static final String[] QUANTIFIERS = {"*", "+", "?", "{1,2}", "*?", "+?", "??"};

  private static final String[] SCOPED = {"(?m:", "(?-m:", "(?d:", "(?s:", "("};

  private static final String[] FLAG_PREFIXES = {"", "", "(?m)", "(?d)", "(?md)", "(?s)", "(?ms)"};

  private static final String[] TEXT_PIECES = {
    "a",
    "b",
    "x",
    "ab",
    "_",
    " ",
    "1",
    "\n",
    "\r",
    "\r\n",
    "\u0085",
    "\u2028",
    "\u2029",
    "\u00e9",
    "\ud83d\ude00",
  };

  private static final String[] TERMINATORS = {"\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029"};

  /** Hand-picked text-anchor programs that motivated the third pass. */
  private static final String[] FIXED_PATTERNS = {
    "(?m)^\\w+$",
    "\\w+\\b$|x",
    "(?m)(?:a$|ab)",
    "(?m)$\\s*",
    "(?m)^$",
    "\\w+\\Z",
    "(?d)(?m)^.+$",
    "(?m)\\b\\w+\\b$",
    "(?m)^(?:a|ab)\\b",
    "a+$|b",
    "\\B.\\b",
    "(?m)\\r?$",
    "\\s+\\z|a",
    "(?m:^a)|b$",
    "ba\\B|a",
    "(?m)a\\r^|\\r",
    "(?m)a\\n^|\\n",
    "(?m)a\\u0085^|\\u0085",
  };

  private static final String[] FIXED_TEXTS = {
    "ab\r\ncd\r\n",
    "ab\n",
    "ab\r",
    "a\u0085b\u2028ab\u2029",
    "ab ab\r\n\r\n",
    "\r\n\r\n",
    "x\nab\n\n",
    "\u00e9a\u00e9\n",
    "\ud83d\ude00ab\r\n",
    "ba ",
    "a\r\nx",
    "a\n",
    "a\u0085",
    "a\r\n",
  };

  /** Counts and the first few failures for one run. */
  static final class Stats {
    final List<String> failures = new ArrayList<>();
    long failureCount;
    long kernelProbes;
    long kernelSandwiches;
    long kernelTextAnchorSandwiches;
    long kernelBails;
    long kernelAmbiguous;
    long apiCases;
    long apiReplaceDfaEligible;
    long jdkCompared;
    final long[] probesByInput = new long[3];

    final Map<String, Long> failuresByKind = new TreeMap<>();

    void fail(String kind, String message) {
      failuresByKind.merge(kind, 1L, Long::sum);
      failureCount++;
      if (failures.size() < MAX_FAILURES) {
        failures.add(message);
      }
    }

    @Override
    public String toString() {
      return String.format(
              "kernel probes=%d (String=%d, StringRegion=%d, UTF-8=%d) sandwiches=%d"
                  + " (text-anchor=%d) bails=%d ambiguous=%d; api cases=%d"
                  + " (replaceAll-DFA eligible=%d, JDK compared=%d); failures=%d",
              kernelProbes,
              probesByInput[0],
              probesByInput[1],
              probesByInput[2],
              kernelSandwiches,
              kernelTextAnchorSandwiches,
              kernelBails,
              kernelAmbiguous,
              apiCases,
              apiReplaceDfaEligible,
              jdkCompared,
              failureCount)
          + " "
          + failuresByKind;
    }
  }

  @Test
  void fixedTextAnchorCases() {
    Stats stats = new Stats();
    for (String regex : FIXED_PATTERNS) {
      for (int flags : new int[] {0, Pattern.MULTILINE, Pattern.UNIX_LINES}) {
        for (String text : FIXED_TEXTS) {
          checkCase(regex, flags, text, new Random(text.hashCode()), stats);
        }
      }
    }
    assertThat(stats.failures).as(stats.toString()).isEmpty();
    assertThat(stats.kernelTextAnchorSandwiches).isPositive();
  }

  /**
   * Text anchors that the reverse DFA must not accept at the wrong position.
   *
   * <p>In {@code MULTILINE} mode, {@code ^} does not match at the end of the input after a final
   * line terminator, and {@code \A} matches only at position 0, even after an earlier reverse scan
   * reached position 0. If the reverse DFA accepted either, the start of the longer branch would be
   * reported. {@code find()} would reject it with its anchored forward pass, but {@code replaceAll}
   * has no such pass.
   */
  @Test
  void replaceAllTextAnchorBranches() {
    String[][] cases = {
      {"(?m)a\n^|\n", "a\n", "a#"},
      {"(?m)a\u0085^|\u0085", "a\u0085", "a#"},
      {"(?m)a\r\n^|\n", "a\r\n", "a\r#"},
      {"(?m)b\n^|\n", "xb\n", "xb#"},
      {"ab|x\\Aab", "abxab", "#x#"},
      {"ab|\u00e9\\Aab", "ab\u00e9ab", "#\u00e9#"},
    };
    for (String[] c : cases) {
      assertThat(java.util.regex.Pattern.compile(c[0]).matcher(c[1]).replaceAll("#"))
          .isEqualTo(c[2]);
      assertThat(replaceWithFindLoop(Pattern.compile(c[0]), c[1])).as(c[0]).isEqualTo(c[2]);
      assertThat(Pattern.compile(c[0]).matcher(c[1]).replaceAll("#")).as(c[0]).isEqualTo(c[2]);
    }
  }

  /**
   * Reverse DFA transitions whose destination depends on more than the consumed code point: a line
   * feed has no {@code $} before it after a carriage return, and the code point before the start
   * limit only supplies context. If either were cached and reused, a later search would get a start
   * that is too late, which no anchored forward pass detects because the match end still agrees.
   */
  @Test
  void findAfterContextDependentReverseTransitions() {
    String[][] cases = {
      {"(?m)(?:.[^a]$^[^a]^)*", "\u2028a\r\u0085\u2029_\n\u2029b\r\u0085\u2029"},
      {"(?s)\\b\u2028$\\s$|(?m:^)", "\r\n\rb\u2028\n\r\r"},
    };
    for (String[] c : cases) {
      List<Integer> expected = new ArrayList<>();
      java.util.regex.Matcher jdk =
          java.util.regex.Pattern.compile(c[0], Pattern.MULTILINE).matcher(c[1]);
      while (jdk.find()) {
        expected.add(jdk.start());
        expected.add(jdk.end());
      }
      int[] all = {0, c[1].length()};
      assertThat(findAll(Pattern.compile(c[0], Pattern.MULTILINE).matcher(c[1]), all))
          .as(c[0])
          .isEqualTo(expected);
    }
  }

  @Test
  void randomGrammar() {
    Stats stats = runRandom(SEED, PATTERNS);
    if (VERBOSE) {
      System.out.println("DfaSandwichDifferentialTest: " + stats);
    }
    assertThat(stats.failures).as(stats.toString()).isEmpty();
    assertThat(stats.kernelTextAnchorSandwiches).isPositive();
    assertThat(stats.apiReplaceDfaEligible).isPositive();
  }

  static Stats runRandom(long seed, int patterns) {
    Random random = new Random(seed);
    Stats stats = new Stats();
    int generated = 0;
    while (generated < patterns) {
      String regex =
          FLAG_PREFIXES[random.nextInt(FLAG_PREFIXES.length)]
              + (random.nextBoolean() ? randomRegex(random, 3) : tailAssertionRegex(random));
      int flags = random.nextInt(4) == 0 ? Pattern.MULTILINE : 0;
      if (random.nextInt(6) == 0) {
        flags |= Pattern.UNIX_LINES;
      }
      if (!compiles(regex, flags)) {
        continue;
      }
      generated++;
      for (int t = 0; t < TEXTS_PER_PATTERN; t++) {
        checkCase(regex, flags, randomText(random), random, stats);
      }
    }
    return stats;
  }

  private static boolean compiles(String regex, int flags) {
    try {
      Pattern.compile(regex, flags);
      java.util.regex.Pattern.compile(regex, flags);
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static void checkCase(String regex, int flags, String text, Random random, Stats stats) {
    Pattern pattern = Pattern.compile(regex, flags);
    checkKernel(pattern, regex, flags, new StringInputScanner(text), 0, text, stats);
    checkKernel(pattern, regex, flags, new Utf8InputScanner(text.getBytes(UTF_8)), 2, text, stats);
    int[] region = randomRegion(text, random);
    checkKernel(
        pattern,
        regex,
        flags,
        new StringRegionInputScanner(text, region[0], region[1]),
        1,
        text + " region=" + Arrays.toString(region),
        stats);
    checkApi(regex, flags, text, region, stats);
  }

  /**
   * Runs the DFA sandwich from every code point boundary of {@code scanner} and compares it with an
   * unanchored leftmost-first NFA search from the same position.
   */
  private static void checkKernel(
      Pattern pattern,
      String regex,
      int flags,
      InputScanner scanner,
      int inputKind,
      String description,
      Stats stats) {
    Prog prog = pattern.prog();
    if (!pattern.forwardDfaSupported()
        || !pattern.canUseReverseDfa()
        || !pattern.dfaGroupZeroReliable()
        || pattern.flatReverseDfaProg() == null) {
      return;
    }
    Dfa forward = pattern.forwardFirstMatchDfa();
    Dfa reverse = pattern.reverseDfa();
    if (forward == null || reverse == null) {
      return;
    }
    int length = scanner.length();
    for (int from = 0; from <= length; from++) {
      if (from < length && !scanner.isCodePointBoundary(from)) {
        continue;
      }
      stats.kernelProbes++;
      stats.probesByInput[inputKind]++;
      String where =
          String.format(
              "regex=%s flags=%d input=%s text=%s from=%d",
              escape(regex), flags, INPUT_KINDS[inputKind], escape(description), from);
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
        stats.kernelBails++;
        continue;
      }
      if (end.matched() != (expected != null)) {
        stats.fail(
            "kernel-forward",
            where + ": forward DFA matched=" + end.matched() + " NFA=" + str(expected));
        continue;
      }
      if (expected == null) {
        continue;
      }
      int e = end.pos();
      if (e != expected[1]) {
        stats.fail("kernel-forward", where + ": forward DFA end=" + e + " NFA=" + str(expected));
        continue;
      }
      if (e <= from) {
        // The sandwich is skipped: an earliest end at the search start is an empty match there.
        if (expected[0] != from) {
          stats.fail("kernel-empty", where + ": empty early end but NFA=" + str(expected));
        }
        continue;
      }
      Dfa.SearchResult start = reverse.doSearchReverse(scanner, e, from, true, true);
      if (start == null) {
        stats.kernelBails++;
        continue;
      }
      if (!start.matched()) {
        stats.fail(
            "kernel-reverse",
            where + ": reverse DFA from " + e + " found no start; NFA=" + str(expected));
        continue;
      }
      if (start.ambiguous()) {
        stats.kernelAmbiguous++;
        continue;
      }
      stats.kernelSandwiches++;
      if (prog.hasTextAnchor()) {
        stats.kernelTextAnchorSandwiches++;
      }
      int s = start.pos();
      if (s != expected[0]) {
        stats.fail(
            "kernel-start",
            where + ": reverse DFA start=" + s + " end=" + e + " NFA=" + str(expected));
        continue;
      }
      Dfa.SearchResult exact = forward.doSearch(scanner, s, true, false);
      if (exact == null) {
        stats.kernelBails++;
        continue;
      }
      if (!exact.matched() || exact.pos() != e) {
        stats.fail(
            "kernel-third-pass",
            where
                + ": third pass from "
                + s
                + " gave "
                + (exact.matched() ? exact.pos() : "no match")
                + ", unanchored end="
                + e);
      }
    }
  }

  private static final String[] INPUT_KINDS = {"String", "StringRegion", "UTF-8"};

  /**
   * Compares {@code replaceAll}, {@code split} and {@code find()} on the default engines with the
   * NFA, a {@code find()} loop and {@code java.util.regex}.
   */
  private static void checkApi(String regex, int flags, String text, int[] region, Stats stats) {
    stats.apiCases++;
    String where = String.format("regex=%s flags=%d text=%s", escape(regex), flags, escape(text));
    // Separate patterns keep each operation's routing independent of the others.
    Pattern replacePattern = Pattern.compile(regex, flags);
    if (replaceDfaEligible(replacePattern)) {
      stats.apiReplaceDfaEligible++;
    }
    String replaced = replacePattern.matcher(text).replaceAll("#");
    String nfaReplaced = Pattern.compile(regex, flags, NFA_ONLY).matcher(text).replaceAll("#");
    String findLoopReplaced = replaceWithFindLoop(Pattern.compile(regex, flags), text);
    if (!replaced.equals(nfaReplaced) || !replaced.equals(findLoopReplaced)) {
      stats.fail(
          !replaced.equals(nfaReplaced) && findLoopReplaced.equals(nfaReplaced)
              ? "replaceAll-only"
              : "replaceAll",
          where
              + ": replaceAll="
              + escape(replaced)
              + " nfa="
              + escape(nfaReplaced)
              + " findLoop="
              + escape(findLoopReplaced));
    }

    List<String> split = Arrays.asList(Pattern.compile(regex, flags).split(text, -1));
    List<String> nfaSplit = Arrays.asList(Pattern.compile(regex, flags, NFA_ONLY).split(text, -1));
    if (!split.equals(nfaSplit)) {
      stats.fail(
          "split", where + ": split=" + escape(split.toString()) + " nfa=" + escape(nfaSplit + ""));
    }

    List<Integer> found = findAll(Pattern.compile(regex, flags).matcher(text), region);
    List<Integer> nfaFound = findAll(Pattern.compile(regex, flags, NFA_ONLY).matcher(text), region);
    if (!found.equals(nfaFound)) {
      stats.fail(
          "find-region",
          where + " region=" + Arrays.toString(region) + ": find=" + found + " nfa=" + nfaFound);
    }

    byte[] bytes = text.getBytes(UTF_8);
    List<Integer> utf8Found =
        findAllUtf8(Pattern.compile(regex, flags).matcher(Utf8Input.validated(bytes)));
    List<Integer> utf8NfaFound =
        findAllUtf8(Pattern.compile(regex, flags, NFA_ONLY).matcher(Utf8Input.validated(bytes)));
    if (!utf8Found.equals(utf8NfaFound)) {
      stats.fail("find-utf8", where + ": utf8 find=" + utf8Found + " nfa=" + utf8NfaFound);
    }

    if (text.codePointCount(0, text.length()) != text.length()) {
      // The JDK can report empty matches between the two halves of a surrogate pair.
      return;
    }
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex, flags);
    String jdkReplaced;
    List<String> jdkSplit;
    try {
      jdkReplaced = jdk.matcher(text).replaceAll("#");
      jdkSplit = Arrays.asList(jdk.split(text, -1));
    } catch (StackOverflowError e) {
      return;
    }
    stats.jdkCompared++;
    if (!replaced.equals(jdkReplaced)) {
      stats.fail(
          "jdk-replaceAll",
          where + ": replaceAll=" + escape(replaced) + " jdk=" + escape(jdkReplaced));
    }
    if (!split.equals(jdkSplit)) {
      stats.fail(
          "jdk-split",
          where + ": split=" + escape(split.toString()) + " jdk=" + escape(jdkSplit + ""));
    }
  }

  /** Mirrors the static gates in {@code Matcher.replaceDfaOptimized}. */
  private static boolean replaceDfaEligible(Pattern pattern) {
    Prog prog = pattern.prog();
    return pattern.forwardDfaSupported()
        && !(prog.anchorEnd() && !prog.anchorStart())
        && !pattern.matchDescriptor().hasFindFastPath()
        && !pattern.astAnalysis().hasNullableAlt()
        && pattern.dfaGroupZeroReliable()
        && pattern.literalMatch() == null
        && prog.hasTextAnchor();
  }

  private static String replaceWithFindLoop(Pattern pattern, String text) {
    Matcher matcher = pattern.matcher(text);
    StringBuilder sb = new StringBuilder();
    int last = 0;
    while (matcher.find()) {
      sb.append(text, last, matcher.start()).append('#');
      last = matcher.end();
    }
    return sb.append(text, last, text.length()).toString();
  }

  private static List<Integer> findAll(Matcher matcher, int[] region) {
    matcher.region(region[0], region[1]);
    List<Integer> bounds = new ArrayList<>();
    while (matcher.find()) {
      bounds.add(matcher.start());
      bounds.add(matcher.end());
    }
    return bounds;
  }

  private static List<Integer> findAllUtf8(Utf8Matcher matcher) {
    List<Integer> bounds = new ArrayList<>();
    while (matcher.find()) {
      bounds.add(matcher.start());
      bounds.add(matcher.end());
    }
    return bounds;
  }

  private static String randomRegex(Random random, int depth) {
    int choice = random.nextInt(depth <= 0 ? 3 : 10);
    return switch (choice) {
      case 0, 1 -> ATOMS[random.nextInt(ATOMS.length)];
      case 2 -> ASSERTIONS[random.nextInt(ASSERTIONS.length)];
      case 3, 4, 5 -> {
        int n = 2 + random.nextInt(3);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
          sb.append(randomRegex(random, depth - 1));
        }
        yield sb.toString();
      }
      case 6 -> "(?:" + randomRegex(random, depth - 1) + "|" + randomRegex(random, depth - 1) + ")";
      case 7 ->
          "(?:"
              + randomRegex(random, depth - 1)
              + ")"
              + QUANTIFIERS[random.nextInt(QUANTIFIERS.length)];
      case 8 -> SCOPED[random.nextInt(SCOPED.length)] + randomRegex(random, depth - 1) + ")";
      default ->
          randomRegex(random, depth - 1)
              + ASSERTIONS[random.nextInt(ASSERTIONS.length)]
              + randomRegex(random, depth - 1);
    };
  }

  /**
   * Returns an alternation whose first branch ends in an assertion. The reverse DFA evaluates that
   * assertion at the match end from its start context, so a wrong context lets the branch extend
   * the match start past the leftmost-first match.
   */
  private static String tailAssertionRegex(Random random) {
    String branch =
        randomRegex(random, 1)
            + ATOMS[random.nextInt(ATOMS.length)]
            + ASSERTIONS[random.nextInt(ASSERTIONS.length)];
    if (random.nextBoolean()) {
      branch += ASSERTIONS[random.nextInt(ASSERTIONS.length)];
    }
    return branch + "|" + randomRegex(random, 1);
  }

  private static String randomText(Random random) {
    StringBuilder sb = new StringBuilder();
    int pieces = random.nextInt(10) == 0 ? 40 + random.nextInt(100) : random.nextInt(12);
    for (int i = 0; i < pieces; i++) {
      sb.append(TEXT_PIECES[random.nextInt(TEXT_PIECES.length)]);
    }
    // Trailing terminators move the DFA's position-dependent threshold before the text end.
    int trailing = random.nextInt(3);
    for (int i = 0; i < trailing; i++) {
      sb.append(TERMINATORS[random.nextInt(TERMINATORS.length)]);
    }
    return sb.toString();
  }

  private static int[] randomRegion(String text, Random random) {
    int start = random.nextInt(text.length() + 1);
    int end = start + random.nextInt(text.length() - start + 1);
    if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))) {
      start--;
    }
    if (end > 0 && end < text.length() && Character.isLowSurrogate(text.charAt(end))) {
      end++;
    }
    return new int[] {start, end};
  }

  private static String str(int[] bounds) {
    return bounds == null ? "no match" : "[" + bounds[0] + ", " + bounds[1] + ")";
  }

  private static String escape(String s) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c >= 0x20 && c < 0x7f) {
        sb.append(c);
      } else {
        sb.append(String.format("\\u%04x", (int) c));
      }
    }
    return sb.toString();
  }
}

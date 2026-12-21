// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link OnePass}.
 *
 * <p>Tests verify: (1) correct one-pass detection, (2) match results agree with the NFA, and (3)
 * capture groups are correctly extracted.
 */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class OnePassTest {

  private static final int FLAGS =
      ParseFlags.PERL_X | ParseFlags.PERL_CLASSES | ParseFlags.PERL_B | ParseFlags.UNICODE_GROUPS;

  /** Helper: build a OnePass automaton, or null if not one-pass. */
  private static OnePass build(String pattern) {
    Regexp re = Parser.parse(pattern, FLAGS);
    Prog prog = Compiler.compile(re);
    return OnePass.build(prog);
  }

  private static String distinctLiteralRun(int count) {
    StringBuilder pattern = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      pattern.appendCodePoint(0x1000 + i * 2);
    }
    return pattern.toString();
  }

  /** Helper: run one-pass search (anchored, endMatch=false). */
  private static int[] search(String pattern, String text) {
    Regexp re = Parser.parse(pattern, FLAGS);
    Prog prog = Compiler.compile(re);
    OnePass op = OnePass.build(prog);
    assertThat(op).as("Pattern '%s' should be one-pass", pattern).isNotNull();
    return op.search(text, false, prog.numCaptures());
  }

  /** Helper: run one-pass search (anchored, endMatch=true, full match). */
  private static int[] fullMatch(String pattern, String text) {
    Regexp re = Parser.parse(pattern, FLAGS);
    Prog prog = Compiler.compile(re);
    OnePass op = OnePass.build(prog);
    assertThat(op).as("Pattern '%s' should be one-pass", pattern).isNotNull();
    return op.search(text, true, prog.numCaptures());
  }

  /** Asserts that OnePass and NFA agree on an anchored search. */
  private static void assertConsistentWithNfa(String pattern, String text, boolean endMatch) {
    Regexp re = Parser.parse(pattern, FLAGS);
    Prog prog = Compiler.compile(re);
    OnePass op = OnePass.build(prog);
    if (op == null) {
      return; // not one-pass; skip
    }
    int[] opResult = op.search(text, endMatch, prog.numCaptures());
    Nfa.MatchKind kind = endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH;
    int[] nfaResult = Nfa.search(prog, text, Nfa.Anchor.ANCHORED, kind, prog.numCaptures());

    if (nfaResult == null) {
      assertThat(opResult)
          .as("/%s/ on \"%s\": NFA=null, OnePass should too", pattern, text)
          .isNull();
    } else {
      assertThat(opResult)
          .as("/%s/ on \"%s\": NFA matched, OnePass should too", pattern, text)
          .isNotNull();
      // Compare capture groups.
      int len = Math.min(opResult.length, nfaResult.length);
      for (int i = 0; i < len; i++) {
        assertThat(opResult[i])
            .as("/%s/ on \"%s\": cap[%d]", pattern, text, i)
            .isEqualTo(nfaResult[i]);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // One-pass detection
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("One-pass detection")
  class Detection {
    @Test
    void simpleOnePassPatterns() {
      // These should all be one-pass.
      assertThat(build("abc")).isNotNull();
      assertThat(build("a")).isNotNull();
      assertThat(build("[a-z]")).isNotNull();
      assertThat(build("a.c")).isNotNull();
      assertThat(build("x(y|z)")).isNotNull();
      assertThat(build("\\d+-\\d+")).isNotNull();
      assertThat(build("[^ ]+ .*")).isNotNull();
      assertThat(build("(?i)abc")).isNotNull();
      assertThat(build("(?i)[a-z]+")).isNotNull();
      assertThat(build("(?i)id:([0-9]+)")).isNotNull();
    }

    @Test
    void caseInsensitiveOnePass() {
      assertThat(build("(?i)apple")).isNotNull();
      assertThat(build("(?i)key:([a-z]+)")).isNotNull();
      int[] r = search("(?i)abc", "ABCdef");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(3);
    }

    @Test
    void unicodeClassLookupIsSafeAcrossConcurrentMatchers() throws InterruptedException {
      OnePass onePass = build("(?iu)\u0100");
      assertThat(onePass).isNotNull();

      int threadCount = 8;
      CountDownLatch start = new CountDownLatch(1);
      AtomicReference<String> failure = new AtomicReference<>();
      List<Thread> threads = new ArrayList<>();
      for (int threadIndex = 0; threadIndex < threadCount; threadIndex++) {
        boolean expected = (threadIndex & 1) == 0;
        String input = expected ? "\u0100" : "\u0200";
        Thread thread =
            Thread.ofPlatform()
                .start(() -> {
                  try {
                    start.await();
                    InputScanner scanner = new StringInputScanner(input);
                    int[] result = new int[2];
                    int[] scratch = new int[2];
                    for (int iteration = 0;
                        iteration < 100_000 && failure.get() == null;
                        iteration++) {
                      boolean matched =
                          onePass.search(scanner, 0, scanner.length(), true, 1, result, scratch)
                              != null;
                      if (matched != expected) {
                        failure.compareAndSet(
                            null,
                            "expected "
                                + expected
                                + " for U+"
                                + Integer.toHexString(input.charAt(0)));
                      }
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failure.compareAndSet(null, "worker interrupted");
                  }
                });
        threads.add(thread);
      }

      start.countDown();
      for (Thread thread : threads) {
        thread.join();
      }
      assertThat(failure.get()).isNull();
    }

    @Test
    void notOnePassPatterns() {
      // These should NOT be one-pass.
      assertThat(build("(xy|xz)")).isNull(); // both start with x
      assertThat(build("(.*)(.*)")).isNull(); // two greedy .* compete
    }

    @Test
    void tooManyCaptures() {
      // More than 16 capture groups (including group 0) -> not one-pass.
      // 16 user groups = 17 total -> exceeds MAX_CAPTURE_GROUPS.
      assertThat(build("(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)(l)(m)(n)(o)(p)")).isNull();
    }

    @Test
    void maxCaptures() {
      // Exactly 16 total captures (15 user groups + group 0) -> still one-pass.
      assertThat(build("(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)(l)(m)(n)(o)")).isNotNull();
    }

    @Test
    void emptyPattern() {
      assertThat(build("")).isNotNull();
    }

    @Test
    @DisplayName("oversized transition tables are rejected before allocation")
    void oversizedTransitionTablesAreRejectedBeforeAllocation() {
      int literalCount = (int) Math.ceil(Math.sqrt(OnePass.MAX_ACTION_CELLS / 2.0)) + 64;

      assertThat(build(distinctLiteralRun(literalCount))).isNull();
    }

    @Test
    @DisplayName("action offsets must fit alongside assertion and capture bits")
    void oversizedActionOffsetsUseFallback() {
      // These tables fit the memory budget, but their offsets exceed the packed action field.
      assertThat(build("(" + distinctLiteralRun(300) + ")")).isNull();
    }

    @Test
    @DisplayName("the offset of the last row must fit in the packed offset field")
    void actionBudgetBoundsTheLastRowOffset() {
      // With 255 classes a row has 256 cells, so 512 rows end exactly at the 2^17-cell offset
      // limit: the last row starts at offset 511 * 256 = 130816, and a 513th row would start at
      // 131072, which no longer fits.
      assertThat(OnePass.exceedsActionBudget(512, 255)).isFalse();
      assertThat(OnePass.exceedsActionBudget(513, 255)).isTrue();
      // With 256 classes a row has 257 cells: the 512th row would start at 511 * 257 = 131327.
      assertThat(OnePass.exceedsActionBudget(511, 256)).isFalse();
      assertThat(OnePass.exceedsActionBudget(512, 256)).isTrue();
    }

    @Test
    @DisplayName("the largest accepted table still reaches its last state")
    void largestAcceptedTableReachesItsLastState() {
      // A run of 20 distinct literals has about 40 equivalence classes, and each repeated
      // character adds one state, so a table near the offset limit has thousands of short rows.
      // Search for the longest accepted run: the offset of its last row must still decode, so
      // the whole text matches.
      String run = distinctLiteralRun(20);
      int lo = 0; // accepted
      int hi = 8192; // rejected
      assertThat(build(run + "x".repeat(hi))).isNull();
      while (hi - lo > 1) {
        int mid = (lo + hi) >>> 1;
        if (build(run + "x".repeat(mid)) != null) {
          lo = mid;
        } else {
          hi = mid;
        }
      }
      assertThat(lo).isGreaterThan(1000);
      String longest = run + "x".repeat(lo);
      int[] r = fullMatch(longest, longest);
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(longest.length());
      assertThat(fullMatch(longest, longest.substring(0, longest.length() - 1))).isNull();
    }
  }

  // ---------------------------------------------------------------------------
  // Basic matching
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Basic matching")
  class BasicMatching {
    @Test
    void literalMatch() {
      int[] r = search("abc", "abcdef");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(3);
    }

    @Test
    void literalNoMatch() {
      int[] r = search("abc", "xyzdef");
      assertThat(r).isNull();
    }

    @Test
    void fullMatchSuccess() {
      int[] r = fullMatch("abc", "abc");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(3);
    }

    @Test
    void fullMatchFailure() {
      int[] r = fullMatch("abc", "abcd");
      assertThat(r).isNull();
    }

    @Test
    void emptyMatch() {
      int[] r = search("", "anything");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(0);
    }

    @Test
    void dotMatch() {
      int[] r = search("a.c", "abc");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(3);
    }

    @Test
    void charClassMatch() {
      int[] r = search("[a-z]+", "hello123");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(5);
    }
  }

  // ---------------------------------------------------------------------------
  // Capture groups
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Capture groups")
  class CaptureGroups {
    @Test
    void singleGroup() {
      int[] r = search("(abc)", "abcdef");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0); // group 0 start
      assertThat(r[1]).isEqualTo(3); // group 0 end
      assertThat(r[2]).isEqualTo(0); // group 1 start
      assertThat(r[3]).isEqualTo(3); // group 1 end
    }

    @Test
    void twoGroups() {
      int[] r = search("(\\d+)-(\\d+)", "123-456rest");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(7);
      assertThat(r[2]).isEqualTo(0); // group 1: "123"
      assertThat(r[3]).isEqualTo(3);
      assertThat(r[4]).isEqualTo(4); // group 2: "456"
      assertThat(r[5]).isEqualTo(7);
    }

    @Test
    void alternationGroup() {
      int[] r = search("x(y|z)", "xz");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(2);
      assertThat(r[2]).isEqualTo(1); // group 1: "z"
      assertThat(r[3]).isEqualTo(2);
    }

    @Test
    void nestedGroup() {
      int[] r = search("(a(b)c)", "abc");
      assertThat(r).isNotNull();
      assertThat(r[0]).isEqualTo(0);
      assertThat(r[1]).isEqualTo(3);
      assertThat(r[2]).isEqualTo(0); // group 1: "abc"
      assertThat(r[3]).isEqualTo(3);
      assertThat(r[4]).isEqualTo(1); // group 2: "b"
      assertThat(r[5]).isEqualTo(2);
    }

    @Test
    void fiveGroups() {
      int[] r = search("(a)(b)(c)(d)(e)", "abcde");
      assertThat(r).isNotNull();
      assertThat(r[2]).isEqualTo(0);
      assertThat(r[3]).isEqualTo(1);
      assertThat(r[4]).isEqualTo(1);
      assertThat(r[5]).isEqualTo(2);
      assertThat(r[6]).isEqualTo(2);
      assertThat(r[7]).isEqualTo(3);
      assertThat(r[8]).isEqualTo(3);
      assertThat(r[9]).isEqualTo(4);
      assertThat(r[10]).isEqualTo(4);
      assertThat(r[11]).isEqualTo(5);
    }
  }

  // ---------------------------------------------------------------------------
  // Quantifiers
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Quantifiers")
  class Quantifiers {
    @Test
    void starGreedy() {
      int[] r = search("[a-z]*", "hello123");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(5); // greedy: consume all letters
    }

    @Test
    void starEmpty() {
      int[] r = search("[a-z]*", "123");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(0); // zero-length match
    }

    @Test
    void plusGreedy() {
      int[] r = search("[a-z]+", "hello123");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(5);
    }

    @Test
    void plusNoMatch() {
      int[] r = search("[a-z]+", "123");
      assertThat(r).isNull();
    }

    @Test
    void questionPresent() {
      int[] r = search("ab?c", "abc");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(3);
    }

    @Test
    void questionAbsent() {
      int[] r = search("ab?c", "ac");
      assertThat(r).isNotNull();
      assertThat(r[1]).isEqualTo(2);
    }
  }

  // ---------------------------------------------------------------------------
  // Consistency with NFA
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("OnePass vs NFA consistency")
  class Consistency {
    @Test
    void characterClassTransitionsPreserveRangeEndpointsAndGaps() {
      String[][] cases = {
        {
          "^([\\x{0}-\\x{2}\\x{7F}-\\x{81}\\x{D7FF}-\\x{D801}"
              + "\\x{FFFE}-\\x{10001}\\x{10FFFD}-\\x{10FFFF}])"
              + "([\\x{1}-\\x{80}\\x{D800}\\x{FFFF}-\\x{10000}\\x{10FFFF}])!$",
          "\u0001",
          "\u0001"
        },
        {"^(\\p{L})([\\p{Lu}\\p{Nd}_])!$", "a", "A"},
        {"^([\\p{L}&&[^\\p{Lu}]])([\\p{Nd}\\p{Lu}_])!$", "a", "A"}
      };
      for (String[] testCase : cases) {
        Prog prog = Compiler.compile(Parser.parse(testCase[0], FLAGS));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", testCase[0]).isNotNull();

        // Probe both sides of every endpoint, including boundaries introduced by other
        // instructions that split a character-class range into finer equivalence classes.
        Set<Integer> probes = new TreeSet<>();
        probes.add(0);
        probes.add(Character.MAX_CODE_POINT);
        for (int id = 0; id < prog.size(); id++) {
          int op = prog.opCode(id);
          if (op == InstOp.OP_CHAR_CLASS) {
            for (int endpoint : prog.charClassRanges(id)) {
              addEndpointProbes(probes, endpoint);
            }
          } else if (op == InstOp.OP_CHAR_RANGE) {
            addEndpointProbes(probes, prog.charRangeLo(id));
            addEndpointProbes(probes, prog.charRangeHi(id));
          }
        }
        for (int cp : probes) {
          String codePoint = new String(Character.toChars(cp));
          for (String text :
              List.of(codePoint + testCase[2] + "!", testCase[1] + codePoint + "!")) {
            for (InputScanner scanner :
                List.of(new StringInputScanner(text), new Utf8InputScanner(text.getBytes(UTF_8)))) {
              for (boolean endMatch : new boolean[] {false, true}) {
                int[] expected =
                    Nfa.search(
                        prog,
                        scanner,
                        0,
                        scanner.length(),
                        scanner.length(),
                        0,
                        Nfa.Anchor.ANCHORED,
                        endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                        prog.numCaptures(),
                        null);
                assertThat(onePass.search(scanner, endMatch, prog.numCaptures()))
                    .as(
                        "/%s/ at U+%X (%s, endMatch=%s)",
                        testCase[0], cp, scanner.getClass().getSimpleName(), endMatch)
                    .isEqualTo(expected);
              }
            }
          }
        }
      }
    }

    private static void addEndpointProbes(Set<Integer> probes, int endpoint) {
      for (int cp = Math.max(0, endpoint - 1);
          cp <= Math.min(Character.MAX_CODE_POINT, endpoint + 1);
          cp++) {
        probes.add(cp);
      }
    }

    @Test
    void disjointCharacterClassAlternativesPreserveCaptures() {
      String pattern = "([a-cx-z])|([d-fu-w])";
      assertThat(build(pattern)).isNotNull();
      for (char ch = 'a'; ch <= 'z'; ch++) {
        assertConsistentWithNfa(pattern, String.valueOf(ch), true);
      }
    }

    @Test
    void overlappingCharacterClassesWithDifferentActionsAreNotOnePass() {
      assertThat(build("([a-fx-z])|([d-mz])")).isNull();
      assertThat(build("()[a-fx-z]|[d-mz]")).isNull();
      assertThat(build("\\b[a-fx-z]|[d-mz]")).isNull();
    }

    @Test
    void literals() {
      assertConsistentWithNfa("abc", "abc", false);
      assertConsistentWithNfa("abc", "abcdef", false);
      assertConsistentWithNfa("abc", "xyz", false);
      assertConsistentWithNfa("abc", "abc", true);
      assertConsistentWithNfa("abc", "abcd", true);
    }

    @Test
    void captureGroups() {
      assertConsistentWithNfa("(abc)", "abc", false);
      assertConsistentWithNfa("(a)(b)", "ab", false);
      assertConsistentWithNfa("(a)(b)(c)", "abc", true);
      assertConsistentWithNfa("(\\d+)-(\\d+)", "12-34", true);
    }

    @Test
    void quantifiers() {
      assertConsistentWithNfa("[a-z]+", "hello", false);
      assertConsistentWithNfa("[a-z]*", "hello", false);
      assertConsistentWithNfa("[a-z]*", "", false);
      assertConsistentWithNfa("a?b", "ab", false);
      assertConsistentWithNfa("a?b", "b", false);
    }

    @Test
    void alternation() {
      assertConsistentWithNfa("x(y|z)", "xy", false);
      assertConsistentWithNfa("x(y|z)", "xz", false);
      assertConsistentWithNfa("x(y|z)", "xa", false);
    }

    @Test
    void anchorsAndAssertions() {
      assertConsistentWithNfa("^abc", "abc", false);
      assertConsistentWithNfa("abc$", "abc", true);
      assertConsistentWithNfa("\\bfoo", "foo bar", false);
    }

    @Test
    void strippedDollarMatchesBeforeTrailingCrlf() {
      List<String> patterns =
          List.of(
              "^[^\\n]+$",
              "^[^\\n]*$",
              "^a\\r?$",
              "^a\\s?$",
              "\\A[^\\n]+\\Z",
              "^([^\\r\\n]+)(\\r)?$",
              "^[^\\n]+\\B$",
              "(?s)^.+$",
              "(?d)^[^\\n]+$");
      List<String> inputs =
          List.of(
              "",
              "\r\n",
              "a\r\n",
              "abc\r\n",
              "abc \r\n",
              "é\r\n",
              "abc\n",
              "abc\r",
              "abc\u0085",
              "abc\u2028",
              "abc\r\nx",
              "abc\r\n\r\n");

      for (String pattern : patterns) {
        Regexp re = Parser.parse(pattern, ParseFlags.LIKE_PERL);
        Prog prog = Compiler.compile(re);
        assertThat(prog.anchorEnd() && prog.dollarAnchorEnd())
            .as("/%s/ should have a stripped $ end anchor", pattern)
            .isTrue();
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", pattern).isNotNull();

        for (String text : inputs) {
          for (InputScanner scanner :
              List.of(
                  new StringInputScanner(text),
                  new StringRegionInputScanner("\r" + text + "\n", 1, 1 + text.length()),
                  new Utf8InputScanner(text.getBytes(UTF_8)))) {
            for (boolean endMatch : new boolean[] {false, true}) {
              int[] expected =
                  Nfa.search(
                      prog,
                      scanner,
                      0,
                      scanner.length(),
                      scanner.length(),
                      0,
                      Nfa.Anchor.ANCHORED,
                      endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                      prog.numCaptures(),
                      null);
              assertThat(onePass.search(scanner, endMatch, prog.numCaptures()))
                  .as(
                      "/%s/ on \"%s\" (%s, endMatch=%s)",
                      pattern, text, scanner.getClass().getSimpleName(), endMatch)
                  .isEqualTo(expected);
            }
          }
        }
      }

      // Bounded endPos < text.length(): $ is checked against text.length(), not endPos.
      Prog prog = Compiler.compile(Parser.parse("^a$", ParseFlags.LIKE_PERL));
      OnePass onePass = OnePass.build(prog);
      assertThat(onePass).isNotNull();
      assertThat(onePass.search("a\n\r\n", 0, 2, false, prog.numCaptures())).isNull();
      assertThat(onePass.search("a\r\n", 0, 1, false, prog.numCaptures())).containsExactly(0, 1);
      assertThat(onePass.search("a\r\n", 0, 2, false, prog.numCaptures())).containsExactly(0, 1);
    }

    @Test
    void complex() {
      assertConsistentWithNfa("(\\w+)@(\\w+)", "user@host", false);
      assertConsistentWithNfa("[a-z]+-[0-9]+", "abc-123", false);
      assertConsistentWithNfa("(a(b(c)))", "abc", false);
    }

    @Test
    void unicode() {
      assertConsistentWithNfa("caf\u00e9", "caf\u00e9", false);
      assertConsistentWithNfa(".", "\uD83D\uDE00", false);
    }

    @Test
    void emptyPattern() {
      assertConsistentWithNfa("", "", false);
      assertConsistentWithNfa("", "abc", false);
    }

    @Test
    void emptyFlagMaskReflectsOnlyActionTestedGroups() {
      assertEmptyFlagMask("^(\\w+)$", false, false, true);
      assertEmptyFlagMask("^([A-Z]+):(\\d+)$", false, false, true);
      assertEmptyFlagMask("\\b(\\w+)=(\\w+)\\b", true, false, false);
      assertEmptyFlagMask("\\B(\\w+)\\B", true, false, false);
      assertEmptyFlagMask("(?m)^(\\w+)=(\\w*)$", false, true, true);
      assertEmptyFlagMask("(?d)(?m)^(\\w+)=(\\w*)$", false, true, true);
      assertEmptyFlagMask("(?:(a)$|b)", false, true, true);
      assertEmptyFlagMask("(?:\\A(a)|b)", false, true, true);
      assertEmptyFlagMask("(?:(a)\\z|b)", false, true, true);
      assertEmptyFlagMask("(?m)\\b(\\w+)$", true, true, true);
      assertEmptyFlagMask("(?U)\\b(\\w+)", true, false, false);

      Prog prevMatchProg = Compiler.compile(Parser.parse("\\G(\\w+)", ParseFlags.LIKE_PERL));
      assertThat(OnePass.build(prevMatchProg)).isNull();
    }

    private static void assertEmptyFlagMask(
        String regex,
        boolean expectedWordFlags,
        boolean expectedTextFlags,
        boolean expectedProgHasTextAnchor) {
      Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
      assertThat(prog.hasTextAnchor())
          .as("/%s/ prog.hasTextAnchor()", regex)
          .isEqualTo(expectedProgHasTextAnchor);
      OnePass onePass = OnePass.build(prog);
      assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();
      assertThat(onePass.testsWordFlags())
          .as("/%s/ testsWordFlags", regex)
          .isEqualTo(expectedWordFlags);
      assertThat(onePass.testsTextFlags())
          .as("/%s/ testsTextFlags", regex)
          .isEqualTo(expectedTextFlags);
    }

    @Test
    void emptyFlagMaskAgreesWithBitStateNfaAndJdkAcrossAssertions() {
      List<String> patterns =
          List.of(
              "(?m)^(a+)$",
              "(?m)^(a+)$(\\n)",
              "(?m)^(\\w+)=(\\w*)$",
              "(?d)(?m)^(a)",
              "(?d)(?m)^(a+)$",
              "(?:(a)$|b)",
              "(?d)(?:(a)$|b)",
              "(?:\\A(a)|b)",
              "(?:(a)\\z|b)",
              "(\\w+)\\b(\\W*)",
              "\\B(\\w+)\\B",
              "(?U)(\\w+)\\b(\\W*)",
              "(?U)\\B(\\w+)\\B",
              "\\b(\\w+)=(\\w+)\\b",
              "(?U)\\b(\\w+)=(\\w+)\\b",
              "(?m)\\b(\\w+)$",
              "^([A-Z]+):(\\d+)$");
      List<String> inputs =
          List.of(
              "",
              "\r\n",
              "\r",
              "\n",
              "\u0085",
              "\u2028",
              "\u2029",
              "a",
              "b",
              "ab",
              "a\r\n",
              "a\n",
              "a\r",
              "a\u0085",
              "a\u2028",
              "a\u2029",
              "a\r\na\n",
              "a\ra",
              "foo=bar",
              "foo=bar\r\n",
              "foo=bar\nbaz=qux",
              "foo=",
              "é",
              "ß",
              "é=ß",
              "привет",
              "中文",
              "😀",
              "\uD800",
              "a\uD800b",
              "ABC:123",
              "ABC:123\r\n",
              "ABC:123\n");

      for (String regex : patterns) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();

        Pattern saferePattern = Pattern.compile(regex);
        java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);

        for (String text : inputs) {
          List<InputScanner> scanners = new ArrayList<>();
          scanners.add(new StringInputScanner(text));
          scanners.add(new StringRegionInputScanner("z\r" + text + "\nz", 2, 2 + text.length()));
          if (!text.contains("\uD800")) {
            scanners.add(new Utf8InputScanner(text.getBytes(UTF_8)));
          }

          for (InputScanner scanner : scanners) {
            int len = scanner.length();
            List<Integer> startPositions = new ArrayList<>();
            startPositions.add(0);
            if (len > 0) {
              int firstNext = InputScanner.position(scanner.decodeForward(0));
              if (firstNext < len) {
                startPositions.add(firstNext);
              }
              startPositions.add(len);
            }
            for (int startPos : startPositions) {
              for (boolean endMatch : new boolean[] {false, true}) {
                int[] actual = onePass.search(scanner, startPos, len, endMatch, prog.numCaptures());
                int[] expectedNfa =
                    Nfa.search(
                        prog,
                        scanner,
                        startPos,
                        len,
                        len,
                        0,
                        Nfa.Anchor.ANCHORED,
                        endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                        prog.numCaptures(),
                        null);
                assertThat(actual)
                    .as(
                        "OnePass vs NFA /%s/ on \"%s\" (%s, start=%d, endMatch=%s)",
                        regex, text, scanner.getClass().getSimpleName(), startPos, endMatch)
                    .isEqualTo(expectedNfa);

                if (startPos == 0 && !prog.dollarAnchorEnd()) {
                  int[] expectedBitState =
                      BitState.search(
                          null,
                          prog,
                          scanner,
                          0,
                          len,
                          true,
                          false,
                          endMatch,
                          prog.numCaptures(),
                          null);
                  assertThat(actual)
                      .as(
                          "OnePass vs BitState /%s/ on \"%s\" (%s, endMatch=%s)",
                          regex, text, scanner.getClass().getSimpleName(), endMatch)
                      .isEqualTo(expectedBitState);
                }
              }
            }
          }

          // Compare public Pattern matching (matches, lookingAt, find loop) against JDK.
          assertMatcherAgreesWithJdk(
              saferePattern.matcher(text), jdkPattern.matcher(text), regex, text);
        }
      }
    }

    private static void assertMatcherAgreesWithJdk(
        Matcher actual, java.util.regex.Matcher expected, String regex, String text) {
      assertThat(actual.matches())
          .as("matches /%s/ on \"%s\"", regex, text)
          .isEqualTo(expected.matches());
      if (expected.matches()) {
        assertSameGroups(actual, expected, "matches", regex, text);
      }
      actual.reset();
      expected.reset();
      assertThat(actual.lookingAt())
          .as("lookingAt /%s/ on \"%s\"", regex, text)
          .isEqualTo(expected.lookingAt());
      if (expected.lookingAt()) {
        assertSameGroups(actual, expected, "lookingAt", regex, text);
      }
      actual.reset();
      expected.reset();
      while (true) {
        boolean found = actual.find();
        boolean jdkFound = expected.find();
        assertThat(found).as("find /%s/ on \"%s\"", regex, text).isEqualTo(jdkFound);
        if (!found) {
          break;
        }
        assertSameGroups(actual, expected, "find", regex, text);
      }
    }

    private static void assertSameGroups(
        Matcher actual, java.util.regex.Matcher expected, String op, String regex, String text) {
      for (int g = 0; g <= expected.groupCount(); g++) {
        assertThat(actual.start(g))
            .as("%s start(%d) /%s/ on \"%s\"", op, g, regex, text)
            .isEqualTo(expected.start(g));
        assertThat(actual.end(g))
            .as("%s end(%d) /%s/ on \"%s\"", op, g, regex, text)
            .isEqualTo(expected.end(g));
        assertThat(actual.group(g))
            .as("%s group(%d) /%s/ on \"%s\"", op, g, regex, text)
            .isEqualTo(expected.group(g));
      }
    }

    @Test
    void terminalMatchEarlyExitsAndStrippedDollarAgreeWithNfa() {
      // Terminal patterns (no match state has an outgoing transition) take the terminal fast path
      // regardless of endMatch; non-terminal patterns take it for endMatch=true or stripped $
      // without a trailing line terminator, and fall back to generic search otherwise.
      List<String> terminalPatterns =
          List.of("", "(a)bc", "^b*x(?:(?<retained>a)?b)*y", "(a)\\bb", "(a)\\b", "(a)b$");
      List<String> nonTerminalPatterns =
          List.of(
              "^[a-zA-Z0-9_.-]+$", "^([a-zA-Z]+)://([^:/]+):([0-9]+)$", "^a+$", "^a+\\z", "^a+");

      for (String regex : terminalPatterns) {
        OnePass onePass = build(regex);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();
        assertThat(onePass.hasNonTerminalMatch())
            .as("/%s/ should have only terminal matches", regex)
            .isFalse();
      }
      for (String regex : nonTerminalPatterns) {
        OnePass onePass = build(regex);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();
        assertThat(onePass.hasNonTerminalMatch())
            .as("/%s/ should have a non-terminal match", regex)
            .isTrue();
      }

      List<String> allPatterns = new ArrayList<>(terminalPatterns);
      allPatterns.addAll(nonTerminalPatterns);
      List<String> inputs =
          List.of(
              "",
              "a",
              "aa",
              "aa\n",
              "aa\r\n",
              "ab",
              "ab!",
              "ab\n",
              "ab\r\n",
              "abc",
              "abcd",
              "ax",
              "bx",
              "bbbbxabbby",
              "bbbbxabbbyZZ",
              "bbbbxabbbz",
              "https://example.com:8080",
              "https://example.com:8080\n",
              "https://example.com:8080\r\n",
              "https://example.com:8080/extra",
              "abc_123-456.789",
              "abc_123-456.789\n",
              "abc_123-456.789\r\n",
              "abc_123!789");

      for (String regex : allPatterns) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();

        for (String text : inputs) {
          byte[] rawUtf8 = text.getBytes(UTF_8);
          byte[] paddedUtf8 = new byte[rawUtf8.length + 6];
          paddedUtf8[0] = 'P';
          paddedUtf8[1] = 'Q';
          paddedUtf8[2] = '\n';
          System.arraycopy(rawUtf8, 0, paddedUtf8, 3, rawUtf8.length);
          paddedUtf8[3 + rawUtf8.length] = '\r';
          paddedUtf8[4 + rawUtf8.length] = '\n';
          paddedUtf8[5 + rawUtf8.length] = 'Z';

          List<InputScanner> scanners =
              List.of(
                  new StringInputScanner(text),
                  new Utf8InputScanner(rawUtf8),
                  new Utf8InputScanner(paddedUtf8, 3, rawUtf8.length),
                  new StringRegionInputScanner("P\n" + text + "\r\nZ", 2, 2 + text.length()));

          for (InputScanner scanner : scanners) {
            int len = scanner.length();
            for (boolean endMatch : new boolean[] {false, true}) {
              for (int nsub : new int[] {1, prog.numCaptures()}) {
                int[] reuse = new int[2 * Math.max(nsub, 1)];
                int[] scratch = new int[2 * Math.max(nsub, 1)];
                int[] actual = onePass.search(scanner, 0, len, endMatch, nsub, reuse, scratch);
                int[] expected =
                    Nfa.search(
                        prog,
                        scanner,
                        0,
                        len,
                        len,
                        0,
                        Nfa.Anchor.ANCHORED,
                        endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                        nsub,
                        null);
                assertThat(actual)
                    .as(
                        "/%s/ on \"%s\" (%s, endMatch=%s, nsub=%d)",
                        regex, text, scanner.getClass().getSimpleName(), endMatch, nsub)
                    .isEqualTo(expected);
              }
            }
          }
        }
      }

      // Bounded endPos < length on a stripped-$ non-terminal pattern with and without trailing \n.
      Prog urlProg =
          Compiler.compile(Parser.parse("^([a-zA-Z]+)://([^:/]+):([0-9]+)$", ParseFlags.LIKE_PERL));
      OnePass urlOnePass = OnePass.build(urlProg);
      assertThat(urlOnePass).isNotNull();
      assertThat(urlOnePass.hasNonTerminalMatch()).isTrue();
      int[] expectedUrl = new int[] {0, 11, 0, 5, 8, 9, 10, 11};
      for (String text : List.of("https://a:1\n", "https://a:1\r\n")) {
        byte[] raw = text.getBytes(UTF_8);
        for (InputScanner scanner :
            List.of(new StringInputScanner(text), new Utf8InputScanner(raw))) {
          assertThat(urlOnePass.search(scanner, 0, 11, false, urlProg.numCaptures()))
              .isEqualTo(expectedUrl);
          assertThat(urlOnePass.search(scanner, 0, 11, true, urlProg.numCaptures()))
              .isEqualTo(expectedUrl);
          assertThat(urlOnePass.search(scanner, 0, scanner.length(), false, urlProg.numCaptures()))
              .isEqualTo(expectedUrl);
          assertThat(urlOnePass.search(scanner, 0, scanner.length(), true, urlProg.numCaptures()))
              .isNull();
        }
      }
      for (InputScanner scanner :
          List.of(
              new StringInputScanner("https://a:1\n\r\n"),
              new Utf8InputScanner("https://a:1\n\r\n".getBytes(UTF_8)))) {
        assertThat(urlOnePass.search(scanner, 0, 12, false, urlProg.numCaptures())).isNull();
      }
      for (InputScanner scanner :
          List.of(
              new StringInputScanner("https://a:1\r\n"),
              new Utf8InputScanner("https://a:1\r\n".getBytes(UTF_8)))) {
        assertThat(urlOnePass.search(scanner, 0, 12, false, urlProg.numCaptures()))
            .isEqualTo(expectedUrl);
      }

      // Lazy one-pass full-match capture extraction (endMatch=true) on String and sliced UTF-8.
      String lazyRegex = "^b*x(?:(?<retained>a)?b)*?y";
      Prog lazyProg = Compiler.compile(Parser.parse(lazyRegex, ParseFlags.LIKE_PERL));
      OnePass lazyOnePass = OnePass.build(lazyProg);
      assertThat(lazyOnePass).isNotNull();
      assertThat(lazyOnePass.hasNonTerminalMatch()).isFalse();
      for (String text : List.of("xabbby", "bbbbxabbby", "bbbbxbbby", "bbbbxabbbz")) {
        byte[] raw = text.getBytes(UTF_8);
        byte[] padded = new byte[raw.length + 4];
        System.arraycopy(raw, 0, padded, 2, raw.length);
        for (InputScanner scanner :
            List.of(new StringInputScanner(text), new Utf8InputScanner(padded, 2, raw.length))) {
          int[] actual = lazyOnePass.search(scanner, true, lazyProg.numCaptures());
          int[] expected =
              Nfa.search(
                  lazyProg,
                  scanner,
                  0,
                  scanner.length(),
                  scanner.length(),
                  0,
                  Nfa.Anchor.ANCHORED,
                  Nfa.MatchKind.FULL_MATCH,
                  lazyProg.numCaptures(),
                  null);
          assertThat(actual)
              .as("lazy /%s/ on \"%s\" (%s)", lazyRegex, text, scanner.getClass().getSimpleName())
              .isEqualTo(expected);
        }
      }
    }

    @Test
    void latin1BoundariesAndSlowTransitionsAgreeWithNfa() {
      List<String> patterns =
          List.of(
              "^([\\x80-\\xff]+):([\\x00-\\x7f]+)$",
              "^(\\u00e9+)\\u00ff([\\u0080-\\u00ff]*)\\u0100$",
              "^(?i)caf\\u00e9(\\u00ff+)$",
              "^[^\\u00ff]+\\u00ff$",
              "^\\x7f(\\x80+)\\xff$");
      List<String> inputs =
          List.of(
              "\u0080\u00e9\u00ff:abc\u007f",
              "\u0080\u00ff:abc\u0080",
              "\u00e9\u00e9\u00ff\u0080\u00fe\u0100",
              "\u00e9\u00ff\u0100",
              "\u00e9\u00ff\u0101",
              "CAF\u00c9\u00ff\u00ff",
              "caf\u00e9\u00ff",
              "abc\u0080\u00fe\u00ff",
              "abc\u00ffdef",
              "\u007f\u0080\u0080\u00ff",
              "\u007f\u007f\u00ff");

      for (String regex : patterns) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();

        for (String text : inputs) {
          byte[] utf8 = text.getBytes(UTF_8);
          byte[] padded = new byte[utf8.length + 4];
          padded[0] = (byte) 0xC3;
          padded[1] = (byte) 0xA9;
          System.arraycopy(utf8, 0, padded, 2, utf8.length);
          for (InputScanner scanner :
              List.of(
                  new StringInputScanner(text),
                  new Utf8InputScanner(utf8),
                  new Utf8InputScanner(padded, 2, utf8.length))) {
            for (boolean endMatch : new boolean[] {false, true}) {
              int[] actual = onePass.search(scanner, endMatch, prog.numCaptures());
              int[] expected =
                  Nfa.search(
                      prog,
                      scanner,
                      0,
                      scanner.length(),
                      scanner.length(),
                      0,
                      Nfa.Anchor.ANCHORED,
                      endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                      prog.numCaptures(),
                      null);
              assertThat(actual)
                  .as(
                      "Latin-1 /%s/ on \"%s\" (%s, endMatch=%s)",
                      regex, text, scanner.getClass().getSimpleName(), endMatch)
                  .isEqualTo(expected);
            }
          }
        }
      }
    }

    @Test
    void surrogateAndNonAsciiTransitionsAcrossSlowActionsAgreeWithNfa() {
      List<String> patterns =
          List.of(
              "^([a-z]*)(\uD83D\uDE00+)([a-z]*)$",
              "^a*(\u4E2D+)b*$",
              "^(\\p{L}+):([^:]+)$",
              "(?U)\\b([\\p{L}]+)\\b",
              "^([a-z]+)\\uD83D\\uDE00([0-9]+)",
              "^a(.)b$");
      List<String> inputs =
          List.of(
              "ab\uD83D\uDE00\uD83D\uDE00cd",
              "\uD83D\uDE00",
              "ab\uD83D\uDE00!",
              "aaa\u4E2D\u4E2Dbbb",
              "\u4E2D",
              "caf\u00e9:\uD83D\uDE00\u4E2D!",
              "\u4E2D\u6587:\u00e9",
              "привет",
              "привет!",
              "abc\uD83D\uDE00123",
              "abc\uD83D\uDE00123\u4E2D",
              "a\uD83D\uDE00b",
              "a\u4E2Db",
              "a\u00e9b",
              "a\uD800b",
              "a\uDC00b",
              "a\uD83Db");

      for (String regex : patterns) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).as("/%s/ should be one-pass", regex).isNotNull();

        for (String text : inputs) {
          boolean hasLoneSurrogate =
              text.indexOf('\uD800') >= 0 || text.indexOf('\uDC00') >= 0 || text.equals("a\uD83Db");
          List<InputScanner> scanners = new ArrayList<>();
          scanners.add(new StringInputScanner(text));
          scanners.add(new StringRegionInputScanner("X" + text + "Y", 1, 1 + text.length()));
          if (!hasLoneSurrogate) {
            byte[] utf8 = text.getBytes(UTF_8);
            byte[] padded = new byte[utf8.length + 4];
            System.arraycopy(utf8, 0, padded, 2, utf8.length);
            scanners.add(new Utf8InputScanner(utf8));
            scanners.add(new Utf8InputScanner(padded, 2, utf8.length));
          }

          for (InputScanner scanner : scanners) {
            for (boolean endMatch : new boolean[] {false, true}) {
              int[] actual = onePass.search(scanner, endMatch, prog.numCaptures());
              int[] expected =
                  Nfa.search(
                      prog,
                      scanner,
                      0,
                      scanner.length(),
                      scanner.length(),
                      0,
                      Nfa.Anchor.ANCHORED,
                      endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                      prog.numCaptures(),
                      null);
              assertThat(actual)
                  .as(
                      "non-ASCII /%s/ on \"%s\" (%s, endMatch=%s)",
                      regex, text, scanner.getClass().getSimpleName(), endMatch)
                  .isEqualTo(expected);
            }
          }
        }
      }

      // Bounded endPos splitting a surrogate pair (String) or multi-byte sequence (UTF-8).
      Prog dotProg = Compiler.compile(Parser.parse(".", ParseFlags.LIKE_PERL));
      OnePass dotOnePass = OnePass.build(dotProg);
      assertThat(dotOnePass).isNotNull();
      assertThat(dotOnePass.hasNonTerminalMatch()).isFalse();
      assertThat(dotOnePass.search("\uD83D\uDE00", 0, 1, false, 1)).containsExactly(0, 1);
      assertThat(dotOnePass.search("\uD83D\uDE00", 0, 1, true, 1)).containsExactly(0, 1);
      Utf8InputScanner splitUtf8 = new Utf8InputScanner("\u00e9".getBytes(UTF_8));
      assertThat(dotOnePass.search(splitUtf8, 0, 1, false, 1)).isNull();
      assertThat(dotOnePass.search(splitUtf8, 0, 1, true, 1)).isNull();
    }

    @Test
    void maxCaptureGroupRegister31SignBitWorksInTerminalLoops() {
      // 15 user groups + group 0 = 16 groups (registers 0..31); trailing literal places reg 31
      // (bit 31, making int capMask negative) on the 'z' slow transition inside the terminal loops.
      String regex = "(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)(l)(m)(n)(o)z";
      String text = "abcdefghijklmnoz";
      Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
      OnePass onePass = OnePass.build(prog);
      assertThat(onePass).isNotNull();
      assertThat(onePass.hasNonTerminalMatch()).isFalse();
      for (InputScanner scanner :
          List.of(new StringInputScanner(text), new Utf8InputScanner(text.getBytes(UTF_8)))) {
        for (boolean endMatch : new boolean[] {false, true}) {
          int[] actual = onePass.search(scanner, endMatch, prog.numCaptures());
          int[] expected =
              Nfa.search(
                  prog,
                  scanner,
                  0,
                  scanner.length(),
                  scanner.length(),
                  0,
                  Nfa.Anchor.ANCHORED,
                  endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                  prog.numCaptures(),
                  null);
          assertThat(actual)
              .as("reg 31 (%s, endMatch=%s)", scanner.getClass().getSimpleName(), endMatch)
              .isEqualTo(expected);
          assertThat(actual[30]).isEqualTo(14);
          assertThat(actual[31]).isEqualTo(15);
        }
      }
    }

    @Test
    void terminalStrippedDollarLineTerminatorsAndUnixLinesAgreeWithNfa() {
      List<String> patterns = List.of("^(a)$", "(?d)^(a)$", "(?d)^a\\r$", "^(a)b$");
      List<String> inputs =
          List.of(
              "a",
              "a\n",
              "a\r",
              "a\r\n",
              "a\u0085",
              "a\u2028",
              "a\u2029",
              "ab",
              "ab\n",
              "ab\r",
              "ab\r\n",
              "ab\u0085",
              "ab\u2028",
              "ab\u2029");
      for (String regex : patterns) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).isNotNull();
        assertThat(onePass.hasNonTerminalMatch()).isFalse();
        for (String text : inputs) {
          byte[] raw = text.getBytes(UTF_8);
          byte[] padded = new byte[raw.length + 4];
          System.arraycopy(raw, 0, padded, 2, raw.length);
          for (InputScanner scanner :
              List.of(
                  new StringInputScanner(text),
                  new Utf8InputScanner(raw),
                  new Utf8InputScanner(padded, 2, raw.length))) {
            for (boolean endMatch : new boolean[] {false, true}) {
              int[] actual = onePass.search(scanner, endMatch, prog.numCaptures());
              int[] expected =
                  Nfa.search(
                      prog,
                      scanner,
                      0,
                      scanner.length(),
                      scanner.length(),
                      0,
                      Nfa.Anchor.ANCHORED,
                      endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                      prog.numCaptures(),
                      null);
              assertThat(actual)
                  .as(
                      "terminal $ /%s/ on \"%s\" (%s, endMatch=%s)",
                      regex, text, scanner.getClass().getSimpleName(), endMatch)
                  .isEqualTo(expected);
            }
          }
        }
      }
    }

    @Test
    void malformedUtf8AndSlicedSubrangesRespectSliceBounds() {
      // Malformed UTF-8 bytes hit b < 0 -> stepNonAsciiUtf8 -> U+FFFD and agree with NFA.
      byte[] malformed = new byte[] {'a', (byte) 0xFF, (byte) 0xC3, (byte) 0x80, 'b'};
      byte[] paddedMalformed = new byte[malformed.length + 4];
      paddedMalformed[0] = 'X';
      paddedMalformed[1] = (byte) 0xFF;
      System.arraycopy(malformed, 0, paddedMalformed, 2, malformed.length);
      paddedMalformed[2 + malformed.length] = (byte) 0xC3;
      paddedMalformed[3 + malformed.length] = (byte) 0xA9;

      for (String regex : List.of("^a(\uFFFD+)b$", "^a([^b]+)b$", "^a(.)")) {
        Prog prog = Compiler.compile(Parser.parse(regex, ParseFlags.LIKE_PERL));
        OnePass onePass = OnePass.build(prog);
        assertThat(onePass).isNotNull();
        for (InputScanner scanner :
            List.of(
                new Utf8InputScanner(malformed),
                new Utf8InputScanner(paddedMalformed, 2, malformed.length))) {
          for (boolean endMatch : new boolean[] {false, true}) {
            int[] actual = onePass.search(scanner, endMatch, prog.numCaptures());
            int[] expected =
                Nfa.search(
                    prog,
                    scanner,
                    0,
                    scanner.length(),
                    scanner.length(),
                    0,
                    Nfa.Anchor.ANCHORED,
                    endMatch ? Nfa.MatchKind.FULL_MATCH : Nfa.MatchKind.FIRST_MATCH,
                    prog.numCaptures(),
                    null);
            assertThat(actual)
                .as(
                    "malformed UTF-8 /%s/ (%s, endMatch=%s)",
                    regex, scanner.getClass().getSimpleName(), endMatch)
                .isEqualTo(expected);
          }
        }
      }

      // Non-zero startPos and bounded endPos < length on sliced UTF-8 (Matcher.resolveCaptures).
      String full = "ZZZbbbbxabbbyQQQ";
      byte[] raw = full.getBytes(UTF_8);
      byte[] padded = new byte[raw.length + 6];
      System.arraycopy(raw, 0, padded, 3, raw.length);
      Utf8InputScanner sliced = new Utf8InputScanner(padded, 3, raw.length);
      Prog lazyProg =
          Compiler.compile(Parser.parse("b*x(?:(?<retained>a)?b)*?y", ParseFlags.LIKE_PERL));
      OnePass lazyOnePass = OnePass.build(lazyProg);
      assertThat(lazyOnePass).isNotNull();
      assertThat(lazyOnePass.search(sliced, 3, 13, true, lazyProg.numCaptures()))
          .containsExactly(3, 13, 8, 9);

      // Out-of-slice endPos and negative startPos must not read past [offset, offset + length).
      byte[] asciiBuf = "abCD".getBytes(UTF_8);
      Utf8InputScanner asciiSlice = new Utf8InputScanner(asciiBuf, 0, 2);
      OnePass abcd = build("abCD");
      assertThat(abcd).isNotNull();
      assertThat(abcd.search(asciiSlice, 0, 4, true, 1)).isNull();

      byte[] trailingNonAscii = new byte[] {'a', 'b', (byte) 0xC3, (byte) 0xA9};
      Utf8InputScanner nonAsciiSlice = new Utf8InputScanner(trailingNonAscii, 0, 2);
      OnePass abDot = build("ab.");
      assertThat(abDot).isNotNull();
      assertThat(abDot.search(nonAsciiSlice, 0, 3, true, 1)).isNull();

      byte[] offsetBuf = "ZZab".getBytes(UTF_8);
      Utf8InputScanner offsetSlice = new Utf8InputScanner(offsetBuf, 2, 2);
      OnePass zab = build("Zab");
      assertThat(zab).isNotNull();
      assertThat(zab.search(offsetSlice, -1, 2, true, 1)).isNull();
    }

    @Test
    void aliasedReuseGroupsAndScratchCapDoNotCorruptCaptures() {
      Prog prog = Compiler.compile(Parser.parse("a+(?:(b)c)?", ParseFlags.LIKE_PERL));
      OnePass onePass = OnePass.build(prog);
      assertThat(onePass).isNotNull();
      assertThat(onePass.hasNonTerminalMatch()).isTrue();
      int[] aliased = new int[4];
      int[] result =
          onePass.search(new StringInputScanner("aab"), 0, 3, false, 2, aliased, aliased);
      assertThat(result).containsExactly(0, 2, -1, -1);

      // Miss on terminal path must not corrupt caller's reuseGroups buffer when aliased.
      Prog termProg = Compiler.compile(Parser.parse("(a)bc", ParseFlags.LIKE_PERL));
      OnePass termOnePass = OnePass.build(termProg);
      assertThat(termOnePass).isNotNull();
      int[] sentinel = new int[] {7, 8, 9, 10};
      assertThat(
              termOnePass.search(new StringInputScanner("abX"), 0, 3, false, 2, sentinel, sentinel))
          .isNull();
      assertThat(sentinel).containsExactly(7, 8, 9, 10);
    }
  }
}

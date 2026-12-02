// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Tests for {@link Compiler}. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class CompilerTest {

  private static final int DEFAULT_FLAGS =
      ParseFlags.PERL_X | ParseFlags.PERL_CLASSES | ParseFlags.PERL_B | ParseFlags.UNICODE_GROUPS;

  private static Prog compile(String pattern) {
    return compile(pattern, DEFAULT_FLAGS);
  }

  private static Prog compile(String pattern, int flags) {
    Regexp re = Parser.parse(pattern, flags);
    return Compiler.compile(re);
  }

  private static boolean fullMatch(Prog prog, String text) {
    int[] result =
        Nfa.search(prog, text, Nfa.Anchor.UNANCHORED, Nfa.MatchKind.FULL_MATCH, prog.numCaptures());
    return result != null;
  }

  // ---------------------------------------------------------------------------
  // Literals
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Literals")
  class Literals {

    @Test
    void compileSingleLiteral() {
      Prog prog = compile("a");
      assertThat(prog).isNotNull();
      assertThat(prog.size()).isGreaterThan(1);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileTwoLiterals() {
      Prog prog = compile("ab");
      assertThat(prog).isNotNull();
      int charRangeCount = countInstOp(prog, InstOp.CHAR_RANGE);
      assertThat(charRangeCount).isGreaterThanOrEqualTo(2);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileThreeLiterals() {
      Prog prog = compile("abc");
      assertThat(prog).isNotNull();
      int charRangeCount = countInstOp(prog, InstOp.CHAR_RANGE);
      assertThat(charRangeCount).isGreaterThanOrEqualTo(3);
    }

    @Test
    void compileEmptyPattern() {
      Prog prog = compile("");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.MATCH);
    }
  }

  // ---------------------------------------------------------------------------
  // Alternation
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Alternation")
  class Alternation {

    @Test
    void compileAlternation() {
      Prog prog = compile("a|b");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileMultiAlternation() {
      Prog prog = compile("a|b|c");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
    }
  }

  // ---------------------------------------------------------------------------
  // Quantifiers
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Quantifiers")
  class Quantifiers {

    @Test
    void compileStar() {
      Prog prog = compile("a*");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileStarNonGreedy() {
      Prog prog = compile("a*?");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compilePlus() {
      Prog prog = compile("a+");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compilePlusNonGreedy() {
      Prog prog = compile("a+?");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileQuest() {
      Prog prog = compile("a?");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileQuestNonGreedy() {
      Prog prog = compile("a??");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileFixedRepeat() {
      Prog prog = compile("a{3}");
      assertThat(prog).isNotNull();
      int charRangeCount = countInstOp(prog, InstOp.CHAR_RANGE);
      assertThat(charRangeCount).isGreaterThanOrEqualTo(3);
    }

    @Test
    void compileBoundedRepeat() {
      Prog prog = compile("a{2,4}");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertHasInstOp(prog, InstOp.MATCH);
    }
  }

  // ---------------------------------------------------------------------------
  // Character classes
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Character classes")
  class CharClasses {

    @Test
    void compileCharClassRange() {
      Prog prog = compile("[a-z]");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertHasCharRange(prog, 'a', 'z');
    }

    @Test
    void compileCharClassEnumeration() {
      Prog prog = compile("[abc]");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileNegatedCharClass() {
      Prog prog = compile("[^a]");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      int count = countInstOp(prog, InstOp.CHAR_RANGE);
      assertThat(count).isGreaterThanOrEqualTo(1);
    }

    @Test
    void compileAnyChar() {
      Prog prog = compile(".");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }

    @Test
    void compileAnyCharWithDotNl() {
      Prog prog = compile(".", DEFAULT_FLAGS | ParseFlags.DOT_NL);
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
    }
  }

  // ---------------------------------------------------------------------------
  // Captures
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Captures")
  class Captures {

    @Test
    void compileSingleCapture() {
      Prog prog = compile("(a)");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CAPTURE);
      int captureCount = countInstOp(prog, InstOp.CAPTURE);
      assertThat(captureCount).isEqualTo(2);
      assertThat(prog.numCaptures()).isEqualTo(2);
    }

    @Test
    void compileMultiCapture() {
      Prog prog = compile("(a)(b)");
      assertThat(prog).isNotNull();
      int captureCount = countInstOp(prog, InstOp.CAPTURE);
      assertThat(captureCount).isEqualTo(4);
      assertThat(prog.numCaptures()).isEqualTo(3);
    }

    @Test
    void compileNonCapturingGroup() {
      Prog prog = compile("(?:a)");
      assertThat(prog).isNotNull();
      int captureCount = countInstOp(prog, InstOp.CAPTURE);
      assertThat(captureCount).isEqualTo(0);
    }

    @Test
    void compileNestedGroups() {
      Prog prog = compile("((a)(b))");
      assertThat(prog).isNotNull();
      assertThat(prog.numCaptures()).isEqualTo(4);
    }
  }

  // ---------------------------------------------------------------------------
  // Anchors and empty-width assertions
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Anchors and assertions")
  class Anchors {

    @Test
    void compileBeginLine() {
      Prog prog = compile("^a");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.EMPTY_WIDTH);
    }

    @Test
    void compileEndLine() {
      Prog prog = compile("a$");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.EMPTY_WIDTH);
    }

    @Test
    void compileWordBoundary() {
      Prog prog = compile("\\ba\\b");
      assertThat(prog).isNotNull();
      int emptyCount = countInstOp(prog, InstOp.EMPTY_WIDTH);
      assertThat(emptyCount).isGreaterThanOrEqualTo(2);
    }

    @Test
    void anchorFreeProgramsDoNotRequireTextAnchorContext() {
      assertThat(compile("abc").hasTextAnchor()).isFalse();
      assertThat(compile("[a-z]+").hasTextAnchor()).isFalse();
      assertThat(compile("\\ba\\b").hasTextAnchor()).isFalse();
    }

    @Test
    void textAnchorProgramsRequireTextAnchorContext() {
      assertThat(compile("^abc").hasTextAnchor()).isTrue();
      assertThat(compile("abc$").hasTextAnchor()).isTrue();
      assertThat(compile("\\Aabc").hasTextAnchor()).isTrue();
      assertThat(compile("abc\\z").hasTextAnchor()).isTrue();
      assertThat(compile("^abc", DEFAULT_FLAGS & ~ParseFlags.ONE_LINE).hasTextAnchor()).isTrue();
      assertThat(compile("abc$", DEFAULT_FLAGS & ~ParseFlags.ONE_LINE).hasTextAnchor()).isTrue();
    }

    @Test
    void anchoredStartPattern() {
      Prog prog = compile("\\Aabc");
      assertThat(prog).isNotNull();
      assertThat(prog.anchorStart()).isTrue();
      assertThat(prog.start()).isEqualTo(prog.startUnanchored());
    }

    @Test
    void anchoredEndPattern() {
      Prog prog = compile("abc\\z");
      assertThat(prog).isNotNull();
      assertThat(prog.anchorEnd()).isTrue();
    }

    @Test
    void fullyAnchoredPattern() {
      Prog prog = compile("\\Aabc\\z");
      assertThat(prog).isNotNull();
      assertThat(prog.anchorStart()).isTrue();
      assertThat(prog.anchorEnd()).isTrue();
    }

    @Test
    void unanchoredPatternHasDotStar() {
      Prog prog = compile("abc");
      assertThat(prog).isNotNull();
      assertThat(prog.anchorStart()).isFalse();
      assertThat(prog.startUnanchored()).isNotEqualTo(prog.start());
    }
  }

  // ---------------------------------------------------------------------------
  // Complex patterns, flags, and output
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Complex patterns and flags")
  class Complex {

    @Test
    void compileComplexPattern() {
      Prog prog = compile("a(b|c)*d");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.ALT);
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertHasInstOp(prog, InstOp.CAPTURE);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileDigitsAndDot() {
      Prog prog = compile("(\\d+\\.\\d+)");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CAPTURE);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileCaseInsensitive() {
      Prog prog = compile("(?i)abc");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertThat(fullMatch(prog, "ABC")).isTrue();
      assertThat(fullMatch(prog, "ABD")).isFalse();
    }

    @Test
    void compileUnicodeCharacter() {
      Prog prog = compile("\\x{1F600}");
      assertThat(prog).isNotNull();
      assertHasInstOp(prog, InstOp.CHAR_RANGE);
      assertHasInstOp(prog, InstOp.MATCH);
    }

    @Test
    void compileReversed() {
      Regexp re = Parser.parse("ab", DEFAULT_FLAGS);
      Prog prog = Compiler.compile(re, true);
      assertThat(prog).isNotNull();
      assertThat(prog.reversed()).isTrue();
    }

    @Test
    void reasonableInstructionCount() {
      Prog prog = compile("a");
      assertThat(prog).isNotNull();
      assertThat(prog.size()).isLessThan(20);
    }

    @Test
    void largerPatternReasonableSize() {
      Prog prog = compile("[a-zA-Z_][a-zA-Z0-9_]*");
      assertThat(prog).isNotNull();
      assertThat(prog.size()).isLessThan(100);
    }

    @Test
    void dumpContainsMeaningfulOutput() {
      Prog prog = compile("a");
      assertThat(prog).isNotNull();
      String dump = prog.dump();
      assertThat(dump).isNotEmpty();
      assertThat(dump).contains("match");
    }

    @Test
    void progToStringNotNull() {
      Prog prog = compile("a+");
      assertThat(prog).isNotNull();
      assertThat(prog.toString()).isNotNull();
    }
  }

  // ---------------------------------------------------------------------------
  // Instruction limits
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Instruction limits")
  class InstructionLimits {

    @Test
    void unanchoredDotStarExceedingMaxInstReturnsNull() {
      Compiler.Prepared prepared = Compiler.prepare(Parser.parse("[ab]c", DEFAULT_FLAGS));
      int fullSize = Compiler.compile(prepared, false).size();

      for (boolean reversed : new boolean[] {false, true}) {
        for (boolean forDfa : new boolean[] {false, true}) {
          // Body + MATCH(0) fit, but dotStar() fails on ANY (fullSize - 2) or ALT (fullSize - 1).
          assertThat(Compiler.compile(prepared, reversed, forDfa, fullSize - 2)).isNull();
          assertThat(Compiler.compile(prepared, reversed, forDfa, fullSize - 1)).isNull();

          Prog ok = Compiler.compile(prepared, reversed, forDfa, fullSize);
          assertThat(ok).isNotNull();
          assertThat(ok.size()).isEqualTo(fullSize);
          assertThat(ok.start()).isPositive();
          assertThat(ok.startUnanchored()).isPositive();
          Prog flat = ok.flattenedCopy();
          if (!reversed) {
            Dfa dfa = new Dfa(flat, 10_000, Dfa.buildSetup(flat), false);
            assertThat(dfa.doSearch("ac", true, false).matched()).isTrue();
            assertThat(dfa.doSearch("ac", false, false).matched()).isTrue();
            assertThat(dfa.doSearch("zac", false, false).matched()).isTrue();
          }
        }
      }
    }

    @Test
    void anchoredPatternAtExactPostMatchLimitSucceedsWithoutDotStar() {
      Compiler.Prepared prepared = Compiler.prepare(Parser.parse("\\A[ab]c", DEFAULT_FLAGS));
      int exactSize = Compiler.compile(prepared, false).size();

      assertThat(Compiler.compile(prepared, false, false, exactSize - 1)).isNull();

      Prog ok = Compiler.compile(prepared, false, false, exactSize);
      assertThat(ok).isNotNull();
      assertThat(ok.anchorStart()).isTrue();
      assertThat(ok.start()).isPositive();
      assertThat(ok.startUnanchored()).isEqualTo(ok.start());
    }

    @Test
    void defaultLimitRejectsPatternWhoseUnanchoredPrefixExceedsLimit() {
      // "[ab]" + "c".repeat(n) compiles to n + 3 instructions through MATCH(0) (FAIL, [a-b],
      // n literals, MATCH) and n + 5 instructions once .*? (ANY + ALT) is prepended.
      Prog small = compile("[ab]c");
      assertThat(small).isNotNull();
      int overheadWithDotStar = small.size() - 1;
      int maxNWithDotStar = Compiler.DEFAULT_MAX_INST - overheadWithDotStar;

      // One and two instructions over the limit: the pattern + MATCH(0) fit, but prepending .*?
      // overflows the instruction limit.
      for (int n : new int[] {maxNWithDotStar + 1, maxNWithDotStar + 2}) {
        String regex = "[ab]" + "c".repeat(n);
        assertThatThrownBy(() -> Pattern.compile(regex))
            .isInstanceOf(PatternSyntaxException.class)
            .extracting(e -> ((PatternSyntaxException) e).getDescription())
            .isEqualTo("compiled program too large");
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Helper methods
  // ---------------------------------------------------------------------------

  private static void assertHasInstOp(Prog prog, InstOp op) {
    boolean found = false;
    for (int i = 0; i < prog.size(); i++) {
      if (prog.inst(i).op == op) {
        found = true;
        break;
      }
    }
    assertThat(found)
        .withFailMessage("Expected instruction op %s not found in prog:\n%s", op, prog.dump())
        .isTrue();
  }

  private static int countInstOp(Prog prog, InstOp op) {
    int count = 0;
    for (int i = 0; i < prog.size(); i++) {
      if (prog.inst(i).op == op) {
        count++;
      }
    }
    return count;
  }

  private static void assertHasCharRange(Prog prog, int lo, int hi) {
    boolean found = false;
    for (int i = 0; i < prog.size(); i++) {
      Inst inst = prog.inst(i);
      if (inst.op == InstOp.CHAR_RANGE && inst.lo == lo && inst.hi == hi) {
        found = true;
        break;
      }
    }
    assertThat(found)
        .withFailMessage(
            "Expected CHAR_RANGE [0x%X-0x%X] not found in prog:\n%s", lo, hi, prog.dump())
        .isTrue();
  }
}

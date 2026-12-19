// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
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

    @Test
    void compileCharClassSharesCharClassFlatRangesAndBuilderRemainsIsolated() {
      CharClassBuilder builder = new CharClassBuilder().addRange('0', '9').addRange('a', 'f');
      CharClass cc = builder.build();
      int[] expected = cc.flatRanges().clone();
      Prog prog = Compiler.compile(Regexp.charClass(cc, 0));

      assertThat(prog).isNotNull();
      Set<int[]> distinct = distinctCharClassRanges(prog);
      assertThat(distinct).hasSize(1);
      int[] compiled = distinct.iterator().next();
      assertThat(compiled).isSameAs(cc.flatRanges());

      // Mutating the builder after build() must not affect the compiled program's range array.
      builder.addRange('g', 'z');
      CharClass extended = builder.build();
      assertThat(extended.flatRanges()).isNotSameAs(compiled);
      assertThat(compiled).containsExactly(expected);
      assertThat(fullMatch(prog, "a")).isTrue();
      assertThat(fullMatch(prog, "z")).isFalse();
    }

    @Test
    void repeatedAndDuplicateCharClassesDeduplicateAndShareAcrossPrograms() {
      Pattern repeated = Pattern.compile("(?U)\\b\\w{12,}\\b");
      Prog prog = repeated.prog();
      Prog flat = repeated.flatProg();
      assertThat(countInstOp(prog, InstOp.CHAR_CLASS)).isEqualTo(12);
      Set<int[]> repeatedRanges = distinctCharClassRanges(prog, flat);
      assertThat(repeatedRanges).hasSize(1);
      int[] single = repeatedRanges.iterator().next();
      assertThat(totalRangeInts(repeatedRanges)).isEqualTo(single.length);
      assertThat(distinctCharClassRanges(repeated.flatReverseDfaProg())).hasSize(1);

      // Two separate equal classes (including repetition of the second) avoid duplicate arrays.
      assertThat(distinctCharClassRanges(Pattern.compile("(?U)\\w+-\\w+").prog())).hasSize(1);
      assertThat(distinctCharClassRanges(Pattern.compile("(?U)\\w-(?:\\w){4}").prog())).hasSize(1);

      // Three or more separate equal classes and mixed repeated classes promote to map dedup.
      Prog three = Pattern.compile("(?U)\\w+-\\w+-\\w+").prog();
      assertThat(countInstOp(three, InstOp.CHAR_CLASS)).isEqualTo(3);
      assertThat(distinctCharClassRanges(three)).hasSize(1);

      Prog dots = Pattern.compile("a.b.c.d").prog();
      assertThat(countInstOp(dots, InstOp.CHAR_CLASS)).isEqualTo(3);
      assertThat(distinctCharClassRanges(dots)).hasSize(1);

      Pattern mixed = Pattern.compile("(?U)(?:\\w|\\p{L}|\\w|\\p{L}){3}");
      assertThat(countInstOp(mixed.prog(), InstOp.CHAR_CLASS)).isEqualTo(12);
      assertThat(distinctCharClassRanges(mixed.prog(), mixed.flatProg())).hasSize(2);
      assertThat(mixed.matcher("1aé").matches()).isTrue();
      assertThat(mixed.matcher("1a_").matches()).isTrue();
      assertThat(mixed.matcher("1a_é").matches()).isFalse();
      assertThat(mixed.matcher("---").matches()).isFalse();

      // Promoting after caching a single equal duplicate keeps the duplicate mapped properly.
      Pattern dupThenDistinct = Pattern.compile("(?U)\\w-\\w-\\p{L}-\\w");
      assertThat(countInstOp(dupThenDistinct.prog(), InstOp.CHAR_CLASS)).isEqualTo(4);
      assertThat(distinctCharClassRanges(dupThenDistinct.prog())).hasSize(2);
      assertThat(dupThenDistinct.matcher("1-2-a-3").matches()).isTrue();
      assertThat(dupThenDistinct.matcher("1-2-9-3").matches()).isFalse();

      // Loop-register compilation compiles prog and flatDfaProg from one Prepared AST.
      Pattern nullable = Pattern.compile("(?U)(?:\\w?a?\\w?)+");
      assertThat(nullable.prog().numLoopRegs()).isPositive();
      assertThat(nullable.flatDfaProg()).isNotNull();
      assertThat(distinctCharClassRanges(nullable.prog(), nullable.flatDfaProg())).hasSize(1);

      // Distinct classes (same length or prefix) stay distinct.
      Prog sameLen = Pattern.compile("[a-cm-o][a-cm-p]").prog();
      assertThat(distinctCharClassRanges(sameLen)).hasSize(2);
      assertThat(Pattern.compile("[a-cm-o][a-cm-p]").matcher("ap").matches()).isTrue();
      assertThat(Pattern.compile("[a-cm-o][a-cm-p]").matcher("pa").matches()).isFalse();

      Prog prefix = Pattern.compile("[a-cm-o][a-cm-ox-z]").prog();
      assertThat(distinctCharClassRanges(prefix)).hasSize(2);
      assertThat(Pattern.compile("[a-cm-o][a-cm-ox-z]").matcher("ax").matches()).isTrue();
      assertThat(Pattern.compile("[a-cm-o][a-cm-ox-z]").matcher("xa").matches()).isFalse();
    }

    @Test
    void asciiFoldedRangesShareStaticTablesWithoutConflatingNeighbors() {
      for (char lower = 'a'; lower <= 'z'; lower++) {
        char upper = (char) (lower - ('a' - 'A'));
        Pattern pLower = Pattern.compile(String.valueOf(lower), Pattern.CASE_INSENSITIVE);
        Pattern pUpper = Pattern.compile(String.valueOf(upper), Pattern.CASE_INSENSITIVE);
        Pattern pBracket = Pattern.compile("[" + upper + lower + "]");
        Set<int[]> shared =
            distinctCharClassRanges(
                pLower.prog(),
                pLower.flatProg(),
                pUpper.prog(),
                pBracket.prog(),
                Pattern.compile(lower + "[" + lower + upper + "]", Pattern.CASE_INSENSITIVE)
                    .prog());
        assertThat(shared).as("letter %s", lower).hasSize(1);
        int[] table = shared.iterator().next();
        assertThat(table).containsExactly(upper, upper, lower, lower);

        Pattern pUnicode =
            Pattern.compile(String.valueOf(lower), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Set<int[]> unicodeRanges = distinctCharClassRanges(pUnicode.prog());
        if (lower == 'i' || lower == 'k' || lower == 's') {
          assertThat(unicodeRanges).hasSize(1);
          assertThat(unicodeRanges.iterator().next()).isNotSameAs(table).hasSize(6);
        } else {
          assertThat(unicodeRanges).hasSize(1);
          assertThat(unicodeRanges.iterator().next()).isSameAs(table);
        }
      }

      // Unicode-folded 'i', 'k', and 's' still deduplicate within a program and match full orbits.
      Pattern iks = Pattern.compile("iikkss", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
      assertThat(distinctCharClassRanges(iks.prog(), iks.flatProg())).hasSize(3);
      assertThat(iks.matcher("\u0130\u0131k\u212As\u017F").matches()).isTrue();

      // Adjacent non-letter pairs and mismatched shapes must not reuse ASCII letter fold tables.
      int[] tableA =
          distinctCharClassRanges(Pattern.compile("a", Pattern.CASE_INSENSITIVE).prog())
              .iterator()
              .next();
      for (String regex : List.of("[@`]", "[\\[{]", "[A-Ba-a]", "[Ab]", "[Aa-b]")) {
        Set<int[]> ranges = distinctCharClassRanges(Pattern.compile(regex).prog());
        assertThat(ranges).as(regex).hasSize(1);
        assertThat(ranges.iterator().next()).isNotSameAs(tableA);
      }
      assertThat(Pattern.compile("[@`]").matcher("@").matches()).isTrue();
      assertThat(Pattern.compile("[@`]").matcher("A").matches()).isFalse();
      assertThat(Pattern.compile("[\\[{]").matcher("{").matches()).isTrue();
      assertThat(Pattern.compile("[\\[{]").matcher("z").matches()).isFalse();
      assertThat(Pattern.compile("[A-Ba-a]").matcher("b").matches()).isFalse();
      assertThat(Pattern.compile("[Ab]").matcher("a").matches()).isFalse();
      assertThat(Pattern.compile("[Aa-b]").matcher("B").matches()).isFalse();

      // Independent case-insensitive alternations share every ASCII-folded range array.
      StringBuilder alt = new StringBuilder();
      String[] stems = {"alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel"};
      for (int i = 0; i < 50; i++) {
        if (i > 0) {
          alt.append('|');
        }
        alt.append((char) ('a' + (i % 26))).append(stems[i % stems.length]).append(i);
      }
      Pattern altA = Pattern.compile(alt.toString(), Pattern.CASE_INSENSITIVE);
      Pattern altB = Pattern.compile(alt.toString(), Pattern.CASE_INSENSITIVE);
      Set<int[]> rangesA = distinctCharClassRanges(altA.prog(), altA.flatProg());
      Set<int[]> rangesB =
          distinctCharClassRanges(altB.prog(), altB.flatProg(), altB.flatReverseDfaProg());
      assertThat(countInstOp(altA.prog(), InstOp.CHAR_CLASS)).isGreaterThan(100);
      assertThat(rangesA).hasSizeBetween(1, 26);
      assertThat(rangesB).hasSameSizeAs(rangesA).allMatch(rangesA::contains);
    }

    @Test
    void enginesDoNotMutateSharedCharClassRanges() {
      Pattern pattern = Pattern.compile("(?U)\\b\\w{3,}\\b");
      int[] shared = distinctCharClassRanges(pattern.prog()).iterator().next();
      int[] snapshot = Arrays.copyOf(shared, shared.length);

      assertThat(pattern.matcher("abc_é").matches()).isTrue();
      assertThat(pattern.matcher("--- αβγ ---").find()).isTrue();
      assertThat(pattern.matcher("a").matches()).isFalse();
      assertThat(fullMatch(pattern.prog(), "abc_é")).isTrue();
      assertThat(
              BitState.search(
                  pattern.prog(), "abc_é", true, false, true, pattern.prog().numCaptures()))
          .isNotNull();
      assertThat(pattern.flatReverseDfaProg()).isNotNull();
      assertThat(pattern.descriptor()).isNotNull();
      assertThat(shared).containsExactly(snapshot);

      Pattern asciiCi = Pattern.compile("abc", Pattern.CASE_INSENSITIVE);
      List<int[]> refs = List.copyOf(distinctCharClassRanges(asciiCi.prog()));
      List<int[]> snapshots = refs.stream().map(int[]::clone).toList();
      assertThat(asciiCi.matcher("AbC").matches()).isTrue();
      assertThat(asciiCi.matcher("xxABCyy").find()).isTrue();
      assertThat(fullMatch(asciiCi.prog(), "AbC")).isTrue();
      assertThat(
              BitState.search(
                  asciiCi.prog(), "AbC", true, false, true, asciiCi.prog().numCaptures()))
          .isNotNull();
      assertThat(asciiCi.flatReverseDfaProg()).isNotNull();
      for (int i = 0; i < refs.size(); i++) {
        assertThat(refs.get(i)).containsExactly(snapshots.get(i));
      }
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

  private static Set<int[]> distinctCharClassRanges(Prog... progs) {
    Set<int[]> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Prog prog : progs) {
      if (prog == null) {
        continue;
      }
      for (int i = 0; i < prog.size(); i++) {
        Inst inst = prog.inst(i);
        if (inst.op == InstOp.CHAR_CLASS) {
          distinct.add(inst.ranges);
        }
      }
    }
    return distinct;
  }

  private static int totalRangeInts(Set<int[]> arrays) {
    int total = 0;
    for (int[] array : arrays) {
      total += array.length;
    }
    return total;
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

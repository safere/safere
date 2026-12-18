// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.IntConsumer;
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Tests for {@link PatternSet}. */
@DisabledForCrosscheck("PatternSet is a SafeRE-only API with no java.util.regex equivalent")
class PatternSetTest {
  // ---------------------------------------------------------------------------
  // Builder
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Builder")
  class BuilderTests {
    @Test
    void addReturnsSequentialIndices() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThat(b.add("foo")).isEqualTo(0);
      assertThat(b.add("bar")).isEqualTo(1);
      assertThat(b.add("baz")).isEqualTo(2);
    }

    @Test
    void addRejectsInvalidPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(() -> b.add("[invalid")).isInstanceOf(PatternSyntaxException.class);
    }

    @Test
    void addAfterCompileThrows() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.compile();
      assertThatThrownBy(() -> b.add("bar"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Cannot add");
    }

    @Test
    void addNullAfterCompileThrowsIllegalState() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.compile();
      assertThatThrownBy(() -> b.add(null)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> b.add(null, Pattern.CASE_INSENSITIVE))
          .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void compileWithNoPatternsThrows() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(b::compile)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("No patterns");
    }

    @Test
    void doubleCompileThrows() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.compile();
      assertThatThrownBy(b::compile)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("already been called");
    }

    @Test
    void compileRejectsCombinedProgramExceedingMaxInst() {
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder baselineBuilder = new PatternSet.Builder(anchor);
        baselineBuilder.add("abcd");
        baselineBuilder.add("efgh");
        int exactSize = baselineBuilder.compile().prog().size();

        PatternSet.Builder exactBuilder = new PatternSet.Builder(anchor);
        exactBuilder.add("abcd");
        exactBuilder.add("efgh");
        PatternSet exact = exactBuilder.compile(PatternSet.DEFAULT_MAX_DFA_STATES, exactSize);
        assertThat(exact.match("abcd")).containsExactly(0);
        assertThat(exact.match("efgh")).containsExactly(1);

        // Hit the limit in dotStar() (ALT / ANY) and inside the alternation body.
        for (int maxInst : new int[] {exactSize - 1, exactSize - 2, exactSize / 2}) {
          PatternSet.Builder overLimit = new PatternSet.Builder(anchor);
          overLimit.add("abcd");
          overLimit.add("efgh");
          assertThatThrownBy(() -> overLimit.compile(PatternSet.DEFAULT_MAX_DFA_STATES, maxInst))
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("compiled pattern set too large");
        }
      }
    }

    @Test
    void compileRejectsCombinedProgramExceedingDefaultInstructionLimit() {
      String p0 = "[ab]" + "c".repeat(550_000);
      String p1 = "[de]" + "f".repeat(550_000);
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder b = new PatternSet.Builder(anchor);
        b.add(p0);
        b.add(p1);
        assertThatThrownBy(b::compile)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");
      }
    }

    @Test
    void compileRejectsExactAndMixedProgramsExceedingInstructionLimit() {
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder exactOnlyTiny = new PatternSet.Builder(anchor);
        exactOnlyTiny.add("\\X");
        exactOnlyTiny.add("\\Ga");
        assertThatThrownBy(() -> exactOnlyTiny.compile(PatternSet.DEFAULT_MAX_DFA_STATES, 3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");

        PatternSet.Builder mixedTiny = new PatternSet.Builder(anchor);
        mixedTiny.add("abcd");
        mixedTiny.add("\\X");
        assertThatThrownBy(() -> mixedTiny.compile(PatternSet.DEFAULT_MAX_DFA_STATES, 3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");

        // Exact boundary: DFA part consumes the whole budget, leaving zero for the exact member;
        // dfaSize + exactSize passes while dfaSize + exactSize - 1 fails.
        PatternSet.Builder dfaOnly = new PatternSet.Builder(anchor);
        dfaOnly.add("abcd");
        int dfaSize = dfaOnly.compile().prog().size();
        int exactSize = Pattern.compile("\\X").prog().size();
        PatternSet.Builder exactFit = new PatternSet.Builder(anchor);
        exactFit.add("abcd");
        exactFit.add("\\X");
        List<Integer> expectedFit =
            anchor == PatternSet.Anchor.ANCHOR_BOTH ? List.of(0) : List.of(0, 1);
        assertThat(
                exactFit
                    .compile(PatternSet.DEFAULT_MAX_DFA_STATES, dfaSize + exactSize)
                    .match("abcd"))
            .isEqualTo(expectedFit);

        PatternSet.Builder oneShort = new PatternSet.Builder(anchor);
        oneShort.add("abcd");
        oneShort.add("\\X");
        assertThatThrownBy(
                () -> oneShort.compile(PatternSet.DEFAULT_MAX_DFA_STATES, dfaSize + exactSize - 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");

        PatternSet.Builder exactZeroRemaining = new PatternSet.Builder(anchor);
        exactZeroRemaining.add("abcd");
        exactZeroRemaining.add("\\X");
        assertThatThrownBy(
                () -> exactZeroRemaining.compile(PatternSet.DEFAULT_MAX_DFA_STATES, dfaSize))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");

        // Second exact member hitting remainingInst == 0 after the first consumes the budget.
        PatternSet.Builder secondExactZero = new PatternSet.Builder(anchor);
        secondExactZero.add("\\X");
        secondExactZero.add("\\Ga");
        assertThatThrownBy(
                () -> secondExactZero.compile(PatternSet.DEFAULT_MAX_DFA_STATES, exactSize))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");

        // Negative and zero budgets fail closed for exact-only sets.
        for (int badBudget : new int[] {0, -1}) {
          PatternSet.Builder invalidBudget = new PatternSet.Builder(anchor);
          invalidBudget.add("\\X");
          assertThatThrownBy(
                  () -> invalidBudget.compile(PatternSet.DEFAULT_MAX_DFA_STATES, badBudget))
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("compiled pattern set too large");
        }
      }

      String exactLarge = "\\X[ab]" + "c".repeat(550_000);
      String dfaLarge = "[de]" + "f".repeat(550_000);
      String prevMatchLarge = "\\G[de]" + "f".repeat(550_000);
      PatternSet.Builder mixedOverDefault = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      mixedOverDefault.add(exactLarge);
      mixedOverDefault.add(dfaLarge);
      assertThatThrownBy(mixedOverDefault::compile)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("compiled pattern set too large");

      PatternSet.Builder exactOverDefault = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      exactOverDefault.add(exactLarge);
      exactOverDefault.add(prevMatchLarge);
      assertThatThrownBy(exactOverDefault::compile)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("compiled pattern set too large");
    }

    @Test
    void largeMaxInstDoesNotOverflowFallbackWalkBudget() {
      for (int maxInst : new int[] {536_870_908, 600_000_000}) {
        PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
        b.add("\\X");
        b.add("a");
        PatternSet set = b.compile(1, maxInst);
        assertThat(set.match("a")).containsExactly(0, 1);
      }
    }

    @Test
    void eliminatedExactOperatorDoesNotDoubleSimplify() {
      // Single-pass Simplifier expands (?:a*){1000} after stripping NON_CAPTURE without coalescing
      // the 1,000 copies, exceeding DEFAULT_MAX_INST. Double-simplifying would collapse it during
      // compile() and then fail during lazy fallback compilation on match().
      for (String eliminated : List.of("\\X{0}", "\\G{0}")) {
        String regex = "(?:a*){1000}".repeat(1_100) + eliminated;
        PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
        b.add(regex);
        b.add("b");
        assertThatThrownBy(() -> b.compile(1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("compiled pattern set too large");
      }

      // Conversely, a valid repeat-of-unsatisfiable pattern with \X{0} must not hit Walker's
      // 1,000,000-visit cap via a second Simplifier pass on the expanded QUEST/CONCAT DAG.
      String validDag = "(?:" + "[a&&b]".repeat(1_200) + "){0,1000}\\X{0}";
      assertThat(Pattern.compile(validDag).matcher("abc").find()).isTrue();
      PatternSet.Builder validBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      validBuilder.add(validDag);
      validBuilder.add("b");
      PatternSet validSet = validBuilder.compile();
      assertThat(validSet.match("abc")).containsExactly(0, 1);
      assertThat(validSet.cachedFallbackPattern(0)).isNull();
    }

    @Test
    void compilePartitionIsStackSafeForDeeplyNestedPatterns() {
      String deep = "(".repeat(2_000) + "abc" + ")".repeat(2_000);
      String deepEliminated = "(".repeat(2_000) + "\\X{0}" + ")".repeat(2_000);
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add(deep);
      b.add(deepEliminated);
      b.add("\\Xz");
      PatternSet set = b.compile();

      assertThat(set.prog()).isNotNull();
      assertThat(set.cachedFallbackPattern(0)).isNull();
      assertThat(set.cachedFallbackPattern(1)).isNull();
      assertThat(set.cachedFallbackPattern(2)).isNull();
      assertThat(set.match("abc")).containsExactly(0, 1);
      assertThat(set.cachedFallbackPattern(0)).isNull();
      assertThat(set.cachedFallbackPattern(1)).isNull();
      assertThat(set.cachedFallbackPattern(2)).isNotNull();
    }
  }

  // ---------------------------------------------------------------------------
  // Unanchored matching
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Unanchored")
  class UnanchoredTests {
    @Test
    void singlePatternMatches() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("hello foo world")).containsExactly(0);
      assertThat(set.match("bar")).isEmpty();
    }

    @Test
    void multiplePatterns() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("bar");
      b.add("baz");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("bar")).containsExactly(1);
      assertThat(set.match("baz")).containsExactly(2);
      assertThat(set.match("nothing")).isEmpty();
    }

    @Test
    void multipleMatchesInSameText() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("bar");
      b.add("baz");
      PatternSet set = b.compile();

      assertThat(set.match("foobar")).containsExactly(0, 1);
      assertThat(set.match("foobarbaz")).containsExactly(0, 1, 2);
    }

    @Test
    void overlappingPatterns() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("abc");
      b.add("bcd");
      PatternSet set = b.compile();

      assertThat(set.match("abcd")).containsExactly(0, 1);
    }

    @Test
    void patternWithQuantifiers() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("[0-9]+");
      b.add("[a-z]+");
      PatternSet set = b.compile();

      assertThat(set.match("abc123")).containsExactly(0, 1);
      assertThat(set.match("!!!")).isEmpty();
    }

    @Test
    void matchesConvenience() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      PatternSet set = b.compile();

      assertThat(set.matches("foo bar")).isTrue();
      assertThat(set.matches("nothing")).isFalse();
    }

    @Test
    @Tag("work-counter")
    void regionalIndicatorGraphemeBoundaryMissesStayNearLinear() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\b{g}z");
      PatternSet set = b.compile();

      assertFourXInputStaysNearLinear(
          "PatternSet regional-indicator boundary miss",
          length -> assertThat(set.match("\uD83C\uDDE6".repeat(length))).isEmpty());
    }

    @Test
    void graphemeClusterPatternMatches() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\X");
      b.add("z");
      PatternSet set = b.compile();

      assertThat(set.match("a")).containsExactly(0);
      assertThat(set.match("e\u0301")).containsExactly(0);
      assertThat(set.match("z")).containsExactly(0, 1);
    }

    @Test
    void graphemeFallbackDoesNotRecompileMembersPerMatch() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      List<String> patterns = new ArrayList<>();
      patterns.add("\\X");
      b.add(patterns.getFirst());
      for (int i = 0; i < 64; i++) {
        String pattern = "literal" + i;
        patterns.add(pattern);
        b.add(pattern);
      }
      PatternSet set = b.compile();
      AllocationTracker allocationTracker = allocationTracker();
      long threadId = Thread.currentThread().threadId();

      set.match("a");
      compileAndMatchEachPattern(patterns, "a");
      long compileEachTimeAllocated =
          allocatedFor(
              allocationTracker,
              threadId,
              () -> {
                for (int i = 0; i < 50; i++) {
                  compileAndMatchEachPattern(patterns, "a");
                }
              });
      long cachedSetAllocated =
          allocatedFor(
              allocationTracker,
              threadId,
              () -> {
                for (int i = 0; i < 50; i++) {
                  assertThat(set.match("a")).containsExactly(0);
                }
              });

      assertThat(cachedSetAllocated)
          .as("grapheme PatternSet fallback should reuse compile-time member patterns")
          .isLessThan(compileEachTimeAllocated / 2);
    }
  }

  // ---------------------------------------------------------------------------
  // Anchor start
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Anchor start")
  class AnchorStartTests {
    @Test
    void matchesAtStart() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
      b.add("foo");
      b.add("bar");
      PatternSet set = b.compile();

      assertThat(set.match("foobar")).containsExactly(0);
      assertThat(set.match("barfoo")).containsExactly(1);
      assertThat(set.match("xfoo")).isEmpty();
    }

    @Test
    void prefixMatch() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
      b.add("[0-9]+");
      b.add("[a-z]+");
      PatternSet set = b.compile();

      assertThat(set.match("123abc")).containsExactly(0);
      assertThat(set.match("abc123")).containsExactly(1);
      assertThat(set.match("!!!")).isEmpty();
    }
  }

  // ---------------------------------------------------------------------------
  // Anchor both
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Anchor both")
  class AnchorBothTests {
    @Test
    void fullMatchOnly() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("foo");
      b.add("bar");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("bar")).containsExactly(1);
      assertThat(set.match("foobar")).isEmpty();
      assertThat(set.match("fo")).isEmpty();
    }

    @Test
    void multipleFullMatches() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("abc");
      b.add("[a-z]+");
      b.add("...");
      PatternSet set = b.compile();

      assertThat(set.match("abc")).containsExactly(0, 1, 2);
      assertThat(set.match("xyz")).containsExactly(1, 2);
      assertThat(set.match("abcd")).containsExactly(1);
    }

    @Test
    void graphemeClusterPatternMatchesWholeText() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("\\X");
      b.add("\\X+");
      PatternSet set = b.compile();

      assertThat(set.match("a")).containsExactly(0, 1);
      assertThat(set.match("e\u0301")).containsExactly(0, 1);
      assertThat(set.match("ab")).containsExactly(1);
    }
  }

  // ---------------------------------------------------------------------------
  // Metadata
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Metadata")
  class MetadataTests {
    @Test
    void sizeReturnsCount() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("a");
      b.add("b");
      b.add("c");
      PatternSet set = b.compile();

      assertThat(set.size()).isEqualTo(3);
    }

    @Test
    void patternReturnsOriginal() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("hello");
      b.add("[0-9]+");
      PatternSet set = b.compile();

      assertThat(set.pattern(0)).isEqualTo("hello");
      assertThat(set.pattern(1)).isEqualTo("[0-9]+");
    }
  }

  // ---------------------------------------------------------------------------
  // Per-pattern flags
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Per-pattern flags")
  class PerPatternFlagsTests {
    @Test
    void caseInsensitiveAppliesOnlyToItsPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("error", Pattern.CASE_INSENSITIVE);
      b.add("warning");
      PatternSet set = b.compile();

      assertThat(set.match("ERROR")).containsExactly(0);
      assertThat(set.match("WARNING")).isEmpty();
      assertThat(set.match("Error and warning")).containsExactly(0, 1);
    }

    @Test
    void inlineFlagsOverrideAddedFlags() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("a(?-i)b", Pattern.CASE_INSENSITIVE);
      PatternSet set = b.compile();

      assertThat(set.match("Ab")).containsExactly(0);
      assertThat(set.match("AB")).isEmpty();
    }

    @Test
    void multilineAndDotallApplyPerPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("^two$", Pattern.MULTILINE);
      b.add("^two$");
      b.add("one.two", Pattern.DOTALL);
      b.add("one.two");
      PatternSet set = b.compile();

      assertThat(set.match("one\ntwo")).containsExactly(0, 2);
    }

    @Test
    void literalFlagTreatsPatternAsLiteralText() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("a.b[", Pattern.LITERAL);
      b.add("a.b");
      PatternSet set = b.compile();

      assertThat(set.match("a.b[")).containsExactly(0, 1);
      assertThat(set.match("axb")).containsExactly(1);
    }

    @Test
    void commentsFlagIgnoresWhitespaceAndComments() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("a b  # trailing comment", Pattern.COMMENTS);
      b.add("a b");
      PatternSet set = b.compile();

      assertThat(set.match("ab")).containsExactly(0);
      assertThat(set.match("a b")).containsExactly(1);
    }

    @Test
    void unixLinesAppliesPerPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("a.", Pattern.UNIX_LINES);
      b.add("a.");
      PatternSet set = b.compile();

      assertThat(set.match("a\r")).containsExactly(0);
      assertThat(set.match("a\n")).isEmpty();
    }

    @Test
    void unicodeCaseAndCharacterClassApplyPerPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("\u00e9", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
      b.add("\u00e9", Pattern.CASE_INSENSITIVE);
      b.add("\\w", Pattern.UNICODE_CHARACTER_CLASS);
      b.add("\\w");
      PatternSet set = b.compile();

      assertThat(set.match("\u00c9")).containsExactly(0, 2);
    }

    @Test
    void flagsReportsEffectiveFlags() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("a");
      b.add("b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
      b.add("c", Pattern.UNICODE_CHARACTER_CLASS);
      PatternSet set = b.compile();

      assertThat(set.flags(0)).isZero();
      assertThat(set.flags(1)).isEqualTo(Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
      assertThat(set.flags(2)).isEqualTo(Pattern.UNICODE_CHARACTER_CLASS | Pattern.UNICODE_CASE);
      assertThatThrownBy(() -> set.flags(3)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void flagsExcludeInlineModifiers() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("(?i)error");
      PatternSet set = b.compile();

      assertThat(set.flags(0)).isZero();
      assertThat(set.match("ERROR")).containsExactly(0);
    }

    @Test
    void addRejectsUnsupportedFlags() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(() -> b.add("a", java.util.regex.Pattern.CANON_EQ))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("CANON_EQ");
      assertThatThrownBy(() -> b.add("a", 0x200))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unsupported");
      assertThat(b.add("a")).isZero();
    }

    @Test
    void addValidatesPatternWithItsFlags() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThat(b.add("[", Pattern.LITERAL)).isZero();
      assertThatThrownBy(() -> b.add("[")).isInstanceOf(PatternSyntaxException.class);
      assertThatThrownBy(() -> b.add(null, 0)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void matchesIndividuallyCompiledPatternsInEveryAnchorMode() {
      String[] patterns = {
        "abc", "^b", "c$", "a.c", "(?-i)Abc", "\\w+", "[a-c]+", "a b # x", "\u00e9+", "x?$"
      };
      int[] flagChoices = {
        0,
        Pattern.CASE_INSENSITIVE,
        Pattern.MULTILINE,
        Pattern.DOTALL,
        Pattern.COMMENTS,
        Pattern.LITERAL,
        Pattern.UNIX_LINES | Pattern.MULTILINE,
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE,
        Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE
      };
      String[] inputs = {
        "", "abc", "ABC", "a\nc", "x\nb\r\nc\r\n", "ab", "\u00c9\u00e9", "a b # x", "Abc\n"
      };
      Random random = new Random(42);
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        for (int trial = 0; trial < 40; trial++) {
          PatternSet.Builder builder = new PatternSet.Builder(anchor);
          List<Pattern> expected = new ArrayList<>();
          int count = 1 + random.nextInt(4);
          for (int i = 0; i < count; i++) {
            String pattern = patterns[random.nextInt(patterns.length)];
            int flags = flagChoices[random.nextInt(flagChoices.length)];
            builder.add(pattern, flags);
            expected.add(Pattern.compile(pattern, flags));
          }
          // Build each set twice: once normally and once with the NFA fallback forced.
          PatternSet.Builder fallbackBuilder = new PatternSet.Builder(anchor);
          for (Pattern p : expected) {
            fallbackBuilder.add(p.pattern(), p.flags());
          }
          PatternSet set = builder.compile();
          PatternSet fallbackSet = fallbackBuilder.compile(1);
          for (String input : inputs) {
            List<Integer> want = new ArrayList<>();
            for (int i = 0; i < expected.size(); i++) {
              Matcher m = expected.get(i).matcher(input);
              boolean matched =
                  switch (anchor) {
                    case UNANCHORED -> m.find();
                    case ANCHOR_START -> m.lookingAt();
                    case ANCHOR_BOTH -> m.matches();
                  };
              if (matched) {
                want.add(i);
              }
            }
            String description = anchor + " " + expected + " on " + input;
            assertThat(set.match(input)).as(description).isEqualTo(want);
            assertThat(fallbackSet.match(input)).as("fallback " + description).isEqualTo(want);
          }
        }
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Edge cases
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Edge cases")
  class EdgeCases {
    @Test
    void emptyPattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("");
      PatternSet set = b.compile();

      assertThat(set.match("anything")).containsExactly(0);
      assertThat(set.match("")).containsExactly(0);
    }

    @Test
    void emptyText() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("");
      PatternSet set = b.compile();

      assertThat(set.match("")).containsExactly(1);
    }

    @Test
    void duplicatePatterns() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("foo");
      PatternSet set = b.compile();

      List<Integer> result = set.match("foo");
      assertThat(result).containsExactly(0, 1);
    }

    @Test
    void unicodePatterns() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("caf\u00e9");
      b.add("\\p{IsGreek}+");
      PatternSet set = b.compile();

      assertThat(set.match("caf\u00e9")).containsExactly(0);
      assertThat(set.match("\u03b1\u03b2\u03b3")).containsExactly(1);
    }

    @Test
    void manyPatterns() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      for (int i = 0; i < 100; i++) {
        b.add("pattern" + i);
      }
      PatternSet set = b.compile();

      assertThat(set.match("pattern42")).containsExactly(42);
      assertThat(set.match("pattern99")).containsExactly(99);
      assertThat(set.match("pattern100")).isEmpty();
    }

    @Test
    void singlePattern() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("hello");
      PatternSet set = b.compile();

      assertThat(set.match("hello")).containsExactly(0);
      assertThat(set.match("world")).isEmpty();
    }
  }

  // ---------------------------------------------------------------------------
  // Builder edge cases
  // ---------------------------------------------------------------------------

  @Test
  void compileEmptyBuilderThrows() {
    PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    assertThatThrownBy(b::compile).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void compileAlreadyCompiledThrows() {
    PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    b.add("abc");
    b.compile();
    assertThatThrownBy(b::compile).isInstanceOf(IllegalStateException.class);
  }

  // ---------------------------------------------------------------------------
  // Anchor-mode coverage (non-fallback paths)
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("Anchor mode coverage")
  class AnchorModeCoverage {

    @Test
    void unanchoredMultipleOverlapping() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("[a-z]+");
      b.add("abc");
      b.add("xyz");
      PatternSet set = b.compile();

      assertThat(set.match("abc")).containsExactly(0, 1);
      assertThat(set.match("xyz")).containsExactly(0, 2);
      assertThat(set.match("abcxyz")).containsExactly(0, 1, 2);
      assertThat(set.match("123")).isEmpty();
    }

    @Test
    void anchorStartPartialMatch() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
      b.add("foo");
      b.add("bar");
      PatternSet set = b.compile();

      assertThat(set.match("foobar")).containsExactly(0);
      assertThat(set.match("barfoo")).containsExactly(1);
      assertThat(set.match("xfoo")).isEmpty();
    }

    @Test
    void anchorBothNoPartial() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("foo");
      b.add("foobar");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("foobar")).containsExactly(1);
      assertThat(set.match("foob")).isEmpty();
    }

    @Test
    void matchesConvenience() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("hello");
      PatternSet set = b.compile();

      assertThat(set.matches("say hello")).isTrue();
      assertThat(set.matches("goodbye")).isFalse();
    }

    @Test
    void sizeAndPatternAccessors() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("alpha");
      b.add("beta");
      PatternSet set = b.compile();

      assertThat(set.size()).isEqualTo(2);
      assertThat(set.pattern(0)).isEqualTo("alpha");
      assertThat(set.pattern(1)).isEqualTo("beta");
    }

    @Test
    void addAfterCompileThrows() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("x");
      b.compile();
      assertThatThrownBy(() -> b.add("y")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidPatternThrows() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(() -> b.add("[invalid")).isInstanceOf(PatternSyntaxException.class);
    }
  }

  // ---------------------------------------------------------------------------
  // DFA fallback (matchFallback)
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("DFA fallback")
  class FallbackTests {

    @Test
    void fallbackUnanchored() {
      // Use maxDfaStates=1 to force immediate DFA bailout → NFA fallback
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("bar");
      b.add("[0-9]+");
      PatternSet set = b.compile(1);
      List<Integer> matches = set.match("foobar123");
      assertThat(matches).containsExactly(0, 1, 2);
    }

    @Test
    void fallbackAnchorStart() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
      b.add("foo");
      b.add("bar");
      PatternSet set = b.compile(1);
      List<Integer> matches = set.match("foobar");
      assertThat(matches).containsExactly(0);
    }

    @Test
    void fallbackAnchorBoth() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("hello");
      b.add("world");
      PatternSet set = b.compile(1);
      assertThat(set.match("hello")).containsExactly(0);
      assertThat(set.match("world")).containsExactly(1);
      assertThat(set.match("other")).isEmpty();
    }

    @Test
    void fallbackNoMatch() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("xyz");
      PatternSet set = b.compile(1);
      assertThat(set.match("abc")).isEmpty();
    }

    @Test
    void fallbackAgreesWithDfaOnStrippedDollarTrailingCrlf() {
      PatternSet.Builder dfaBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      dfaBuilder.add("^[^\\n]+$");
      PatternSet dfaSet = dfaBuilder.compile();

      PatternSet.Builder graphemeBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      graphemeBuilder.add("^[^\\n]+$");
      graphemeBuilder.add("\\X");
      PatternSet graphemeFallbackSet = graphemeBuilder.compile();

      PatternSet.Builder fullBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      PatternSet.Builder tinyBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      for (String regex : List.of("^[^\\n]+$", "^a\\r?$", "^a\\s?$", "\\A[^\\n]+\\Z")) {
        fullBuilder.add(regex);
        tinyBuilder.add(regex);
      }
      PatternSet fullBudgetSet = fullBuilder.compile();
      PatternSet tinyBudgetFallbackSet = tinyBuilder.compile(1);

      assertThat(dfaSet.match("abc\r\n")).containsExactly(0);
      assertThat(graphemeFallbackSet.match("abc\r\n")).containsExactly(0, 1);

      for (String input :
          List.of("abc\r\n", "a\r\n", "x\r\n", "abc\n", "\r\n", "abc\r\nx", "abc\r\n\r\n")) {
        assertThat(tinyBudgetFallbackSet.match(input))
            .as("tiny-budget fallback vs DFA on %s", input)
            .isEqualTo(fullBudgetSet.match(input));
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Tests ported from RE2 C++ set_test.cc (P3)
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("RE2 C++ set_test.cc ports")
  class RE2SetTests {

    @Test
    @DisplayName("Unanchored with overlapping factored patterns")
    void unanchoredFactored() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("foobar");
      PatternSet set = b.compile();

      assertThat(set.match("foobar")).containsExactly(0, 1);
      assertThat(set.match("obarfoobaroo")).containsExactly(0, 1);
      assertThat(set.match("fooba")).containsExactly(0);
      assertThat(set.match("oobar")).isEmpty();
    }

    @Test
    @DisplayName("Unanchored with $ (end-of-string) anchor")
    void unanchoredDollar() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo$");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("foobar")).isEmpty();
    }

    @Test
    @DisplayName("Unanchored with \\b (word boundary)")
    void unanchoredWordBoundary() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo\\b");
      PatternSet set = b.compile();

      assertThat(set.match("foo")).containsExactly(0);
      assertThat(set.match("foobar")).isEmpty();
      assertThat(set.match("foo bar")).containsExactly(0);
    }

    @Test
    @DisplayName("Anchored with prefix and digit quantifier")
    void anchoredPrefix() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      b.add("/prefix/\\d*");
      PatternSet set = b.compile();

      assertThat(set.match("/prefix")).isEmpty();
      assertThat(set.match("/prefix/")).containsExactly(0);
      assertThat(set.match("/prefix/42")).containsExactly(0);
    }

    @Test
    @DisplayName("Empty set unanchored rejects compile")
    void emptySetUnanchored() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(b::compile).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Empty set anchored rejects compile")
    void emptySetAnchored() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      assertThatThrownBy(b::compile).isInstanceOf(IllegalStateException.class);
    }
  }

  // ---------------------------------------------------------------------------
  // DFA setup and instance caching
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("DFA caching")
  class DfaCachingTests {

    @Test
    void reusesCachedDfaAndSetupAcrossCalls() throws ReflectiveOperationException {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      b.add("bar\\d+");
      b.add("baz");
      PatternSet set = b.compile();

      assertThat(set.cachedDfa()).isNull();
      assertThat(set.match("foo bar42")).containsExactly(0, 1);
      Dfa firstDfa = set.cachedDfa();
      Dfa.Setup firstSetup = set.dfaSetup();
      assertThat(firstDfa).isNotNull();
      assertThat(firstSetup).isNotNull();
      assertThat(ownerThreadId(set)).isEqualTo(Thread.currentThread().threadId());
      assertThat(otherThreadDfas(set)).isNull();

      assertThat(set.match("nothing here")).isEmpty();
      assertThat(set.matches("only baz")).isTrue();
      assertThat(set.matches("miss")).isFalse();
      assertThat(set.match("baz foo bar9")).containsExactly(0, 1, 2);

      assertThat(set.cachedDfa()).isSameAs(firstDfa);
      assertThat(set.dfaSetup()).isSameAs(firstSetup);
      assertThat(otherThreadDfas(set)).isNull();
    }

    @Test
    void nullTextThrowsWithoutInitializingCache() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("foo");
      PatternSet set = b.compile();

      assertThatThrownBy(() -> set.match(null)).isInstanceOf(NullPointerException.class);
      assertThat(set.cachedDfa()).isNull();
    }

    @Test
    void fallbackOnlyPatternSetDoesNotCreateDfaCache() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\X");
      b.add("\\Ga");
      PatternSet set = b.compile();

      assertThat(set.prog()).isNull();
      assertThat(set.dfaSetup()).isNull();
      assertThat(set.cachedDfa()).isNull();
      assertThat(set.cachedFallbackPattern(0)).isNull();
      assertThat(set.cachedFallbackPattern(1)).isNull();

      assertThat(set.match("ab")).containsExactly(0, 1);
      assertThat(set.cachedDfa()).isNull();
      assertThat(set.cachedFallbackPattern(0)).isNotNull();
      assertThat(set.cachedFallbackPattern(1)).isNotNull();
      assertThat(set.match("ba")).containsExactly(0);
      assertThat(set.match("")).isEmpty();
    }

    @Test
    void nullTextThrowsWithoutInitializingFallbackCache() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\X");
      b.add("\\Ga");
      PatternSet set = b.compile();

      assertThatThrownBy(() -> set.match(null)).isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> set.matches(null)).isInstanceOf(NullPointerException.class);
      assertThat(set.cachedFallbackPattern(0)).isNull();
      assertThat(set.cachedFallbackPattern(1)).isNull();
    }

    @Test
    void mixedExactAndOrdinaryMembersKeepOrdinaryMembersOnDfa() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\X"); // 0: exact
      b.add("foo"); // 1: DFA
      b.add("\\Ga"); // 2: exact
      b.add("bar\\d+"); // 3: DFA
      b.add("\\b{g}z"); // 4: DFA (boundary-only grapheme assertion)
      PatternSet set = b.compile();

      assertThat(set.prog()).isNotNull();
      assertThat(set.prog().hasGraphemeClusterInstruction()).isFalse();
      assertThat(set.prog().hasPreviousMatchEnd()).isFalse();
      assertThat(set.prog().hasGraphemeSemantics()).isTrue();
      for (int i = 0; i < set.size(); i++) {
        assertThat(set.cachedFallbackPattern(i)).isNull();
      }

      // matches() returns early when the DFA matches, without compiling exact members.
      assertThat(set.matches("foo")).isTrue();
      assertThat(set.cachedDfa()).isNotNull();
      for (int i = 0; i < set.size(); i++) {
        assertThat(set.cachedFallbackPattern(i)).isNull();
      }

      // match() runs exact members alongside the DFA and leaves ordinary members uncompiled.
      List<Integer> merged = set.match("a foo bar7 z");
      assertThat(merged).containsExactly(0, 1, 2, 3, 4);
      assertThatThrownBy(() -> merged.add(99)).isInstanceOf(UnsupportedOperationException.class);
      Pattern firstGrapheme = set.cachedFallbackPattern(0);
      Pattern firstPrevMatch = set.cachedFallbackPattern(2);
      assertThat(firstGrapheme).isNotNull();
      assertThat(firstPrevMatch).isNotNull();
      assertThat(set.cachedFallbackPattern(1)).isNull();
      assertThat(set.cachedFallbackPattern(3)).isNull();
      assertThat(set.cachedFallbackPattern(4)).isNull();

      // Repeated calls reuse the cached exact fallback patterns.
      assertThat(set.match("e\u0301")).containsExactly(0);
      assertThat(set.match("")).isEmpty();
      assertThat(set.cachedFallbackPattern(0)).isSameAs(firstGrapheme);
      assertThat(set.cachedFallbackPattern(2)).isSameAs(firstPrevMatch);
      assertThat(set.cachedFallbackPattern(1)).isNull();
    }

    @Test
    void matchesShortCircuitsFallbackCompilationOnFirstHit() {
      PatternSet.Builder exactBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      exactBuilder.add("\\X");
      exactBuilder.add("\\Ga");
      PatternSet exactSet = exactBuilder.compile();

      assertThat(exactSet.matches("abc")).isTrue();
      assertThat(exactSet.cachedFallbackPattern(0)).isNotNull();
      assertThat(exactSet.cachedFallbackPattern(1)).isNull();

      PatternSet.Builder bailoutBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      bailoutBuilder.add("alpha");
      bailoutBuilder.add("beta");
      PatternSet bailoutSet = bailoutBuilder.compile(1);

      assertThat(bailoutSet.matches("alpha beta")).isTrue();
      assertThat(bailoutSet.cachedFallbackPattern(0)).isNotNull();
      assertThat(bailoutSet.cachedFallbackPattern(1)).isNull();

      // When the DFA succeeds with no match on a mixed set, matches() stops at the first matching
      // exact member without compiling later exact members.
      PatternSet.Builder mixedMissBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      mixedMissBuilder.add("foo");
      mixedMissBuilder.add("\\X");
      mixedMissBuilder.add("\\Ga");
      PatternSet mixedMissSet = mixedMissBuilder.compile();

      assertThat(mixedMissSet.matches("z")).isTrue();
      assertThat(mixedMissSet.cachedFallbackPattern(0)).isNull();
      assertThat(mixedMissSet.cachedFallbackPattern(1)).isNotNull();
      assertThat(mixedMissSet.cachedFallbackPattern(2)).isNull();
    }

    @Test
    void eliminatedAndLiteralExactOperatorsStayOnDfa() {
      List<String> regexes =
          List.of(
              "\\X{0}",
              "\\G{0}",
              "(?:a\\X){0}",
              "(?:a\\G){0}",
              "\\X",
              "\\G",
              "\\Q\\X\\E",
              "\\Q\\G\\E",
              "\\b{g}z");
      int[] memberFlags = {0, 0, 0, 0, Pattern.LITERAL, Pattern.LITERAL, 0, 0, 0};
      List<String> inputs = List.of("", "a", "\\X", "\\G", "\\X\\G", "z", "e\u0301z");

      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder b = new PatternSet.Builder(anchor);
        List<Pattern> standalone = new ArrayList<>(regexes.size());
        for (int i = 0; i < regexes.size(); i++) {
          b.add(regexes.get(i), memberFlags[i]);
          standalone.add(Pattern.compile(regexes.get(i), memberFlags[i]));
        }
        PatternSet set = b.compile();
        assertThat(set.prog()).isNotNull();
        assertThat(set.prog().hasGraphemeClusterInstruction()).isFalse();
        assertThat(set.prog().hasPreviousMatchEnd()).isFalse();
        for (String input : inputs) {
          assertThat(set.match(input))
              .as("anchor=%s input=%s", anchor, input)
              .isEqualTo(expectedMatches(standalone, anchor, input));
        }
        for (int i = 0; i < set.size(); i++) {
          assertThat(set.cachedFallbackPattern(i)).as("member %s", i).isNull();
        }
      }

      // Unsatisfiable concatenations that Simplifier keeps with \X or \G stay off the DFA and
      // still agree with standalone Pattern.compile().
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder b = new PatternSet.Builder(anchor);
        b.add("[a&&b]\\X");
        b.add("[a&&b]\\G");
        b.add("z");
        PatternSet set = b.compile();
        assertThat(set.match("z")).containsExactly(2);
        assertThat(set.match("")).isEmpty();
        assertThat(set.cachedFallbackPattern(2)).isNull();
      }
    }

    @Test
    void fallbackCompilationDefersUntilBailoutAndPreservesNeverCapture() {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("(foo)(bar)");
      b.add("((a|b)+)");
      b.add("(){0,2}+");
      b.add("(\\b){0,2}+");
      b.add("(\\X)(z)");
      PatternSet set = b.compile(1);

      for (int i = 0; i < set.size(); i++) {
        assertThat(set.cachedFallbackPattern(i)).isNull();
      }

      assertThat(set.match("foobar")).containsExactly(0, 1, 2, 3);
      for (int i = 0; i < set.size(); i++) {
        Pattern cached = set.cachedFallbackPattern(i);
        assertThat(cached).isNotNull();
        assertThat(cached.numGroups()).as("member %s", i).isZero();
        assertThat(cached.prog().numCaptures()).as("member %s", i).isEqualTo(1);
        assertThat(containsCaptureNode(cached.ast())).as("reparsed AST for member %s", i).isFalse();
      }

      // Trigger lazy reverse-DFA AST reparse and confirm the cached pattern keeps matching.
      assertThat(set.cachedFallbackPattern(0).flatReverseDfaProg()).isNotNull();
      assertThat(set.match("az")).containsExactly(1, 2, 3, 4);

      // Numeric backreferences are rejected unconditionally at add(), matching Pattern.compile().
      PatternSet.Builder backrefBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(() -> backrefBuilder.add("(a)\\1"))
          .isInstanceOf(PatternSyntaxException.class)
          .hasMessageContaining("backreferences are not supported");
      assertThatThrownBy(() -> Pattern.compile("(a)\\1"))
          .isInstanceOf(PatternSyntaxException.class)
          .hasMessageContaining("backreferences are not supported");

      // Duplicate named groups remain rejected within one member, while distinct members may reuse
      // the same group name.
      PatternSet.Builder duplicateName = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      assertThatThrownBy(() -> duplicateName.add("(?<g>a)(?<g>b)"))
          .isInstanceOf(PatternSyntaxException.class)
          .hasMessageContaining("already defined");
      PatternSet.Builder separateNames = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      separateNames.add("(?<g>a)");
      separateNames.add("(?<g>\\X)");
      PatternSet separateSet = separateNames.compile();
      assertThat(separateSet.match("a")).containsExactly(0, 1);

      // Mixing unnamed and named groups strips the unnamed capture in both compiled and reparsed
      // ASTs while preserving Parser's existing handling of named groups under NEVER_CAPTURE.
      PatternSet.Builder mixedGroups = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      mixedGroups.add("(a)(?<g>b)");
      PatternSet mixedGroupSet = mixedGroups.compile(1);
      assertThat(mixedGroupSet.match("ab")).containsExactly(0);
      Pattern mixedCached = mixedGroupSet.cachedFallbackPattern(0);
      assertThat(mixedCached.numGroups()).isEqualTo(1);
      assertThat(mixedCached.namedGroups()).containsEntry("g", 1);
      assertThat(countCaptureNodes(mixedCached.ast())).isEqualTo(1);
    }

    @Test
    void neverCaptureAndGuardedNfaHeadroomAllowLargeFallbackMembers() {
      // With captures enabled, 350 * 1000 copies of (a) emit > 1,000,000 instructions (char + 2
      // CAPTURE each) and fail public Pattern.compile(); under NEVER_CAPTURE they emit ~350,000
      // instructions and succeed in both PatternSet compile and lazy fallback.
      String manyCapturedCopies = "(a){1000}".repeat(350);
      assertThatThrownBy(() -> Pattern.compile(manyCapturedCopies))
          .isInstanceOf(PatternSyntaxException.class)
          .hasMessageContaining("compiled program too large");

      PatternSet.Builder groupBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      groupBuilder.add(manyCapturedCopies);
      groupBuilder.add("needle");
      PatternSet groupSet = groupBuilder.compile(1);
      assertThat(groupSet.cachedFallbackPattern(0)).isNull();
      assertThat(groupSet.match("needle")).containsExactly(1);
      assertThat(groupSet.cachedFallbackPattern(0).numGroups()).isZero();

      // Nullable repetitions compile smaller with compileForDfa (ALT) than with guarded NFA
      // compilation (LOOP_ENTER + PROGRESS_CHECK). Lazy fallback must still succeed without
      // throwing during match() when the combined DFA program fit in DEFAULT_MAX_INST.
      String manyNullableRepeats = "(?:\\z+b){1000}".repeat(280);
      assertThatThrownBy(() -> Pattern.compile(manyNullableRepeats))
          .isInstanceOf(PatternSyntaxException.class)
          .hasMessageContaining("compiled program too large");

      PatternSet.Builder repeatBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      repeatBuilder.add(manyNullableRepeats);
      repeatBuilder.add("a");
      PatternSet repeatSet = repeatBuilder.compile(1);
      assertThat(repeatSet.match("a")).containsExactly(1);
      assertThat(repeatSet.cachedFallbackPattern(0)).isNotNull();
    }

    @Test
    void mixedSetHandlesDfaBailoutAndPreservesSupplementarySearchPolicy() {
      List<String> patterns = List.of("\\X", "foo", "\\Ga", "bar", "\\p{Cs}", "\\p{Cs}|\\Xz");
      List<Pattern> standalone = patterns.stream().map(Pattern::compile).toList();
      List<String> inputs =
          List.of(
              "",
              "a",
              "ab",
              "ba",
              "foo",
              "bar",
              "foobar",
              "a foo bar",
              "e\u0301",
              "\uD83D\uDE00",
              "\uD83D\uDE00z",
              "\uD83D");

      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder normalBuilder = new PatternSet.Builder(anchor);
        PatternSet.Builder bailoutBuilder = new PatternSet.Builder(anchor);
        for (String p : patterns) {
          normalBuilder.add(p);
          bailoutBuilder.add(p);
        }
        PatternSet normal = normalBuilder.compile();
        PatternSet bailout = bailoutBuilder.compile(1);
        for (String input : inputs) {
          List<Integer> expected = expectedMatches(standalone, anchor, input);
          assertThat(normal.match(input))
              .as("normal anchor=%s input=%s", anchor, input)
              .isEqualTo(expected);
          assertThat(normal.matches(input))
              .as("normal matches anchor=%s input=%s", anchor, input)
              .isEqualTo(!expected.isEmpty());
          assertThat(bailout.match(input))
              .as("bailout anchor=%s input=%s", anchor, input)
              .isEqualTo(expected);
          assertThat(bailout.matches(input))
              .as("bailout matches anchor=%s input=%s", anchor, input)
              .isEqualTo(!expected.isEmpty());
        }
        assertThat(normal.cachedFallbackPattern(1)).isNull();
        assertThat(normal.cachedFallbackPattern(3)).isNull();
        assertThat(normal.cachedFallbackPattern(4)).isNull();
      }

      // Single DFA member placed after an exact member exercises sparse matchId (1) without ALT.
      PatternSet.Builder sparse = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      sparse.add("\\Ga");
      sparse.add("^foo$");
      PatternSet sparseSet = sparse.compile();
      assertThat(sparseSet.match("foo\n")).containsExactly(1);
      assertThat(sparseSet.match("a")).containsExactly(0);
      assertThat(sparseSet.cachedFallbackPattern(1)).isNull();
    }

    @Test
    void mixedAndExactSetsMatchStandaloneAcrossAnchorsAndFlags() {
      String[] patterns = {
        "abc",
        "(foo|bar)+",
        "^b",
        "c$",
        "a.c",
        "(?-i)Abc",
        "\\b{g}z",
        "a\\b{g}",
        "\\X",
        "\\X+",
        "\\Xz",
        "\\X$",
        "(\\X)(a)",
        "\\X|\uD83D\uDE00",
        "\\X{0}",
        "[a&&b]\\X",
        "\\G",
        "\\Ga",
        "\\Ga|b",
        "a*\\G",
        "a+\\G",
        "(?:\\G|a)+",
        "\\G{0}",
        "(){0,2}+",
        "a b # x"
      };
      int[] flagChoices = {
        0,
        Pattern.CASE_INSENSITIVE,
        Pattern.MULTILINE,
        Pattern.DOTALL,
        Pattern.COMMENTS,
        Pattern.LITERAL,
        Pattern.UNIX_LINES | Pattern.MULTILINE,
        Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE
      };
      String[] inputs = {
        "",
        "a",
        "ab",
        "ba",
        "abc",
        "ABC",
        "a\nc",
        "x\nb\r\nc\r\n",
        "e\u0301",
        "e\u0301z",
        "e\u0301a",
        "\uD83C\uDDE6\uD83C\uDDE6z",
        "\uD83D\uDC69\u200D\uD83D\uDE80",
        "\u0915\u094D\u0937z",
        "\uD83D\uDE00",
        "foobar",
        "a b # x"
      };
      Random random = new Random(20261217L);
      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        for (int trial = 0; trial < 80; trial++) {
          PatternSet.Builder normalBuilder = new PatternSet.Builder(anchor);
          PatternSet.Builder bailoutBuilder = new PatternSet.Builder(anchor);
          List<Pattern> standalone = new ArrayList<>();
          List<java.util.regex.Pattern> jdk = new ArrayList<>();
          int count = 1 + random.nextInt(5);
          for (int i = 0; i < count; i++) {
            String pattern = patterns[random.nextInt(patterns.length)];
            int flags = flagChoices[random.nextInt(flagChoices.length)];
            normalBuilder.add(pattern, flags);
            bailoutBuilder.add(pattern, flags);
            standalone.add(Pattern.compile(pattern, flags));
            jdk.add(java.util.regex.Pattern.compile(pattern, flags));
          }
          PatternSet normal = normalBuilder.compile();
          PatternSet bailout = bailoutBuilder.compile(1);
          // Scan forward and backward to cover both cold and warm caches.
          for (int step = 0; step < inputs.length * 2; step++) {
            String input = inputs[step < inputs.length ? step : inputs.length * 2 - 1 - step];
            List<Integer> want = expectedMatches(standalone, anchor, input);
            String desc = anchor + " " + standalone + " on " + input;
            assertThat(normal.match(input)).as("normal " + desc).isEqualTo(want);
            assertThat(normal.matches(input))
                .as("normal matches " + desc)
                .isEqualTo(!want.isEmpty());
            assertThat(bailout.match(input)).as("bailout " + desc).isEqualTo(want);
            assertThat(bailout.matches(input))
                .as("bailout matches " + desc)
                .isEqualTo(!want.isEmpty());
            // Skip JDK comparison on Indic conjunct \u0915\u094D\u0937, whose grapheme rules differ
            // on older JDK Unicode versions (e.g. JDK 21's Unicode 15.0).
            if (!input.contains("\u0915")) {
              assertThat(normal.match(input))
                  .as("jdk " + desc)
                  .isEqualTo(expectedJdkMatches(jdk, anchor, input));
            }
          }
        }
      }
    }

    @Test
    @Timeout(10)
    void concurrentFallbackInitializationSharesSinglePatternPerMember() throws Exception {
      int threads = 8;
      for (boolean forceBailout : List.of(false, true)) {
        for (int round = 0; round < 10; round++) {
          PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
          b.add("(alpha)");
          b.add("\\X");
          b.add("\\Ga");
          b.add("(beta)");
          PatternSet set = forceBailout ? b.compile(1) : b.compile();

          CyclicBarrier barrier = new CyclicBarrier(threads);
          var executor = Executors.newFixedThreadPool(threads);
          try {
            List<Future<List<Pattern>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
              futures.add(
                  executor.submit(() -> {
                    barrier.await();
                    for (int iter = 0; iter < 40; iter++) {
                      assertThat(set.match("alpha beta")).containsExactly(0, 1, 2, 3);
                      assertThat(set.match("beta")).containsExactly(1, 3);
                    }
                    List<Pattern> snapshot = new ArrayList<>(set.size());
                    for (int i = 0; i < set.size(); i++) {
                      snapshot.add(set.cachedFallbackPattern(i));
                    }
                    return snapshot;
                  }));
            }
            List<Pattern> first = futures.getFirst().get();
            for (Future<List<Pattern>> future : futures) {
              List<Pattern> current = future.get();
              for (int i = 0; i < set.size(); i++) {
                assertThat(current.get(i)).isSameAs(first.get(i));
              }
            }
            assertThat(first.get(1)).isNotNull();
            assertThat(first.get(2)).isNotNull();
            if (forceBailout) {
              assertThat(first.get(0)).isNotNull();
              assertThat(first.get(3)).isNotNull();
              assertThat(first.get(0).numGroups()).isZero();
              assertThat(first.get(3).numGroups()).isZero();
            } else {
              assertThat(first.get(0)).isNull();
              assertThat(first.get(3)).isNull();
            }
          } finally {
            executor.shutdownNow();
          }
        }
      }
    }

    @Test
    @Tag("work-counter")
    void mixedExactAndFallbackMissesStayNearLinear() {
      PatternSet.Builder mixedGrapheme = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      mixedGrapheme.add("\\Xz");
      mixedGrapheme.add("alpha");
      mixedGrapheme.add("beta");
      mixedGrapheme.add("\\b{g}z");
      PatternSet mixedGraphemeSet = mixedGrapheme.compile();

      assertFourXInputStaysNearLinear(
          "PatternSet mixed grapheme regional-indicator miss",
          length -> assertThat(mixedGraphemeSet.match("\uD83C\uDDE6".repeat(length))).isEmpty());
      assertFourXInputStaysNearLinear(
          "PatternSet mixed grapheme combining-mark miss",
          length -> assertThat(mixedGraphemeSet.match("e" + "\u0301".repeat(length))).isEmpty());

      PatternSet.Builder mixedPrevMatch = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      mixedPrevMatch.add("(?:a|aa)*\\G$");
      mixedPrevMatch.add("\\Ga+z");
      mixedPrevMatch.add("alpha");
      PatternSet mixedPrevMatchSet = mixedPrevMatch.compile();

      assertFourXInputStaysNearLinear(
          "PatternSet mixed previous-match miss",
          length -> assertThat(mixedPrevMatchSet.match("a".repeat(length))).isEmpty());

      PatternSet.Builder exactOnly = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      exactOnly.add("\\Xz");
      exactOnly.add("\\Ga+z");
      PatternSet exactOnlySet = exactOnly.compile();

      assertFourXInputStaysNearLinear(
          "PatternSet exact-only miss",
          length -> assertThat(exactOnlySet.match("\uD83C\uDDE6".repeat(length))).isEmpty());

      PatternSet.Builder forcedFallback = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      forcedFallback.add("(foo)");
      forcedFallback.add("(bar)");
      forcedFallback.add("[a-z]+z");
      PatternSet forcedFallbackSet = forcedFallback.compile(1);

      assertFourXInputStaysNearLinear(
          "PatternSet forced fallback miss",
          length -> assertThat(forcedFallbackSet.match("a".repeat(length))).isEmpty());
    }

    @Test
    @Tag("work-counter")
    void exactOperatorPartitionWalkDeduplicatesSharedRepeatDags() {
      // Without an identity visited set, walking the simplified DAG of ([ab]^N){1000}\X visits
      // ~1000 * N nodes before the instruction limit rejects the pattern. Use a small maxInst so
      // Compiler stops promptly and the bound isolates the partition walk (and Simplifier).
      for (String repeated :
          List.of(
              "(?:" + "[ab]".repeat(10_000) + "){1000}\\X",
              "(?:" + "[ab]".repeat(10_000) + "){0,1000}\\X{0}")) {
        PatternSet.Builder warmup = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
        warmup.add(repeated);
        assertThatThrownBy(() -> warmup.compile(PatternSet.DEFAULT_MAX_DFA_STATES, 1_000))
            .isInstanceOf(IllegalArgumentException.class);

        long work =
            WorkCounter.countForTesting(() -> {
              PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
              b.add(repeated);
              assertThatThrownBy(() -> b.compile(PatternSet.DEFAULT_MAX_DFA_STATES, 1_000))
                  .isInstanceOf(IllegalArgumentException.class);
            });
        assertThat(work)
            .as("partition walk should deduplicate shared simplified repeat nodes")
            .isPositive()
            .isLessThan(1_000_000);
      }
    }

    @Test
    void deferredBoundaryMatchesDoNotCollideInCachedDfa() {
      for (PatternSet.Anchor anchor :
          List.of(PatternSet.Anchor.ANCHOR_START, PatternSet.Anchor.UNANCHORED)) {
        PatternSet.Builder wordBuilder = new PatternSet.Builder(anchor);
        wordBuilder.add("foo\\b");
        wordBuilder.add("bar\\b");
        wordBuilder.add(".*baz");
        PatternSet wordSet = wordBuilder.compile();

        assertThat(wordSet.match("foo!")).containsExactly(0);
        assertThat(wordSet.match("bar!")).containsExactly(1);
        assertThat(wordSet.match("foo!baz")).containsExactly(0, 2);
        assertThat(wordSet.match("bar!baz")).containsExactly(1, 2);
        if (anchor == PatternSet.Anchor.ANCHOR_START) {
          assertThat(wordSet.match("foobar!")).isEmpty();
        } else {
          assertThat(wordSet.match("foobar!")).containsExactly(1);
        }
        assertThat(wordSet.match("fooxxx!")).isEmpty();
        assertThat(wordSet.match("foo!")).containsExactly(0);

        PatternSet.Builder lineBuilder = new PatternSet.Builder(anchor);
        lineBuilder.add("(?m)foo$");
        lineBuilder.add("(?m)bar$");
        PatternSet lineSet = lineBuilder.compile();

        assertThat(lineSet.match("foo\n")).containsExactly(0);
        assertThat(lineSet.match("bar\n")).containsExactly(1);
        assertThat(lineSet.match("foo\nx")).containsExactly(0);
        assertThat(lineSet.match("bar\nx")).containsExactly(1);
        assertThat(lineSet.match("baz\n")).isEmpty();
      }
    }

    @Test
    void deferredMatchesDoNotStopUnanchoredSearchAfterCacheRecovery() {
      for (List<String> patterns : List.of(List.of("foo\\b", "bar"), List.of("(?m)foo$", "bar"))) {
        PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
        patterns.forEach(builder::add);
        PatternSet set = builder.compile(4);

        for (int attempt = 0; attempt < 8; attempt++) {
          String text = "foo\nbar";
          assertThat(set.match(text))
              .as("patterns %s, search %s", patterns, attempt)
              .containsExactly(0, 1);
        }
      }
    }

    @Test
    void allDeferredMatchesAreReportedAndSearchContinues() {
      List<String> patterns = List.of("foo\\b", "(?m)foo$", "\\bbar", "baz");
      PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      patterns.forEach(builder::add);
      PatternSet set = builder.compile();

      for (String input : List.of("foo\nbar baz", "foo!bar baz", "foo!", "baz", "foo\nbar baz")) {
        List<Integer> expected = new ArrayList<>();
        for (int id = 0; id < patterns.size(); id++) {
          if (java.util.regex.Pattern.compile(patterns.get(id)).matcher(input).find()) {
            expected.add(id);
          }
        }
        assertThat(set.match(input)).as("input %s", input).isEqualTo(expected);
      }
    }

    @Test
    void fullMatchDoesNotReportDeferredMatchesBeforeTheEnd() {
      PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_BOTH);
      builder.add("foo\\b");
      builder.add("(?m)foo$");
      builder.add("foo[!\\n]");
      PatternSet set = builder.compile();

      for (int attempt = 0; attempt < 3; attempt++) {
        assertThat(set.match("foo")).containsExactly(0, 1);
        assertThat(set.match("foo!")).containsExactly(2);
        assertThat(set.match("foo\n")).containsExactly(2);
      }
    }

    @Test
    void cachedDeadStateTransitionsMatchFreshDfa() {
      for (PatternSet.Anchor anchor :
          List.of(PatternSet.Anchor.ANCHOR_START, PatternSet.Anchor.ANCHOR_BOTH)) {
        PatternSet.Builder b = new PatternSet.Builder(anchor);
        b.add("ERROR");
        b.add("WARNING");
        b.add("INFO:\\d+");
        b.add("caf\u00e9");
        PatternSet set = b.compile();

        List<String> inputs =
            List.of(
                "The quick brown fox",
                "The quick brown fox",
                "ERRO",
                "ERROR",
                "ERROR: extra",
                "WARNING",
                "WARN",
                "INFO:123",
                "INFO:abc",
                "",
                "caf\u00e9",
                "caf\u00e9!",
                "zzz");
        boolean anchored = (anchor != PatternSet.Anchor.UNANCHORED);
        for (String input : inputs) {
          assertThat(set.match(input))
              .as("anchor=%s input=%s", anchor, input)
              .isEqualTo(freshDfaMatch(set, input, anchored));
        }
      }
    }

    @Test
    void cachedDfaMatchesAfterExpansionGenerationWraps() throws ReflectiveOperationException {
      PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
      builder.add("x");
      builder.add("\\b{g}z");
      PatternSet set = builder.compile();

      assertThat(set.match("y")).isEmpty();
      Dfa dfa = set.cachedDfa();
      assertThat(dfa).isNotNull();
      Field generation = Dfa.class.getDeclaredField("expandGeneration");
      generation.setAccessible(true);

      // A position-dependent transition expands the state without caching the transition.
      // Move the long-lived DFA near the wrap without running billions of searches.
      generation.setInt(dfa, -2);
      assertThat(set.match("x")).containsExactly(0);
      assertThat(set.match("z")).containsExactly(1);
      assertThat(set.cachedDfa()).isSameAs(dfa);
    }

    @Test
    void graphemeBoundarySearchReleasesInputContext() throws ReflectiveOperationException {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("\\b{g}z");
      b.add("a\\b{g}");
      PatternSet set = b.compile();

      List<String> inputs =
          List.of("", "z", "a", "az", "e\u0301z", "a\u0301", "\uD83C\uDDE6\uD83C\uDDE6z");
      for (String input : inputs) {
        assertThat(set.match(input)).isEqualTo(freshDfaMatch(set, input, false));
        Dfa dfa = set.cachedDfa();
        assertThat(dfa).isNotNull();
        Field graphemeContextField = Dfa.class.getDeclaredField("graphemeContext");
        graphemeContextField.setAccessible(true);
        assertThat(graphemeContextField.get(dfa)).isNull();
      }
    }

    @Test
    void ownerDfaRebuildsAfterSoftReferenceIsCleared() throws ReflectiveOperationException {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("alpha");
      b.add("[0-9]+");
      PatternSet set = b.compile();

      assertThat(set.match("alpha 123")).containsExactly(0, 1);
      Dfa firstDfa = set.cachedDfa();
      Dfa.Setup setup = set.dfaSetup();
      assertThat(firstDfa).isNotNull();

      SoftReference<?> ref = cachedDfaReference(set);
      assertThat(ref).isNotNull();
      ref.clear();

      assertThat(set.cachedDfa()).isNull();
      assertThat(set.match("999")).containsExactly(1);
      assertThat(set.cachedDfa()).isNotNull().isNotSameAs(firstDfa);
      assertThat(set.dfaSetup()).isSameAs(setup);
    }

    @Test
    void otherThreadDfaRebuildsAfterSoftReferenceIsCleared() throws Exception {
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("alpha");
      b.add("beta");
      PatternSet set = b.compile();

      onNewThread(() -> set.match("alpha"));
      assertThat(ownerThreadId(set)).isNotEqualTo(Thread.currentThread().threadId());

      assertThat(set.match("beta")).containsExactly(1);
      Dfa firstDfa = set.cachedDfa();
      Dfa.Setup setup = set.dfaSetup();
      assertThat(firstDfa).isNotNull();

      SoftReference<?> ref = cachedDfaReference(set);
      assertThat(ref).isNotNull();
      ref.clear();

      assertThat(set.cachedDfa()).isNull();
      assertThat(set.match("alpha beta")).containsExactly(0, 1);
      assertThat(set.cachedDfa()).isNotNull().isNotSameAs(firstDfa);
      assertThat(set.dfaSetup()).isSameAs(setup);
    }

    @Test
    void repeatedCallsAfterBudgetExhaustionAndRecovery() {
      // Immediate bailout (maxDfaStates = 1) repeatedly falls back cleanly.
      PatternSet.Builder tinyBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      tinyBuilder.add("foo");
      tinyBuilder.add("bar");
      tinyBuilder.add("[0-9]+");
      PatternSet tiny = tinyBuilder.compile(1);

      for (int i = 0; i < 10; i++) {
        assertThat(tiny.match("foo123")).containsExactly(0, 2);
        assertThat(tiny.matches("foo123")).isTrue();
        assertThat(tiny.match("bar")).containsExactly(1);
        assertThat(tiny.match("nothing")).isEmpty();
        assertThat(tiny.matches("nothing")).isFalse();
      }

      // Moderate budget: exhaust unproductively on an adversarial input, fall back cleanly,
      // and verify recovery on later productive inputs.
      PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      b.add("[A-Za-z]{10}\\s+[\\s\\S]{0,100}Result[\\s\\S]{0,100}\\s+[A-Za-z]{10}");
      b.add("alpha");
      b.add("beta");
      PatternSet set = b.compile(500);

      assertThat(set.match("alpha only")).containsExactly(1);
      Dfa cachedDfa = set.cachedDfa();
      assertThat(cachedDfa).isNotNull();
      assertThat(cachedDfa.lastSearchBailed()).isFalse();

      Random rng = new Random(1);
      StringBuilder denseBuilder = new StringBuilder();
      while (denseBuilder.length() < 3_000) {
        denseBuilder.append("abcdefghijklmno", 0, 10 + rng.nextInt(5)).append(' ');
      }
      String dense = denseBuilder.toString();
      assertThat(set.match(dense)).isEmpty();
      assertThat(cachedDfa.lastSearchBailed()).isTrue();
      assertThat(set.match(dense + " beta")).containsExactly(2);

      String productive = "x ".repeat(500) + "alpha beta";
      boolean recovered = false;
      for (int attempt = 0; attempt < 1_000; attempt++) {
        assertThat(set.match(productive)).containsExactly(1, 2);
        assertThat(set.matches(productive)).isTrue();
        if (!cachedDfa.lastSearchBailed()) {
          recovered = true;
          break;
        }
      }
      assertThat(recovered).as("cached PatternSet DFA should recover after bailout").isTrue();
    }

    @Test
    void cachedResultsMatchFreshDfaAcrossAnchorsAndVariedInputs() {
      List<String> patterns =
          List.of(
              "foo",
              "bar\\d+",
              "foo\\b",
              "\\bword\\b",
              "(?U)\\b\\p{IsGreek}+\\b",
              "(?i)hello",
              "^start",
              "end$",
              "(?m)^line\\d+$",
              "caf\u00e9",
              "\uD83D\uDE00+",
              "\\b{g}z",
              "",
              "foo");
      List<String> inputs =
          List.of(
              "",
              "foo",
              "foobar",
              "foo bar123",
              "start middle end",
              "start middle end\n",
              "start\nline42\nend",
              "start\r\nline7\r\n",
              "HELLO world",
              "a word here",
              "password",
              "\u03b1\u03b2\u03b3",
              "x\u03b1\u03b2\u03b3y",
              "caf\u00e9 \uD83D\uDE00\uD83D\uDE00",
              "e\u0301z",
              "\uD83C\uDDE6\uD83C\uDDE6z",
              "no matches except empty",
              "bar999",
              "foo!");

      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        PatternSet.Builder b = new PatternSet.Builder(anchor);
        for (String pattern : patterns) {
          b.add(pattern);
        }
        PatternSet set = b.compile();
        boolean anchored = (anchor != PatternSet.Anchor.UNANCHORED);

        // Pass forward and backward over all inputs on the same cached PatternSet.
        for (String input : inputs) {
          List<Integer> expected = freshDfaMatch(set, input, anchored);
          assertThat(set.match(input))
              .as("forward anchor=%s input=%s", anchor, input)
              .isEqualTo(expected);
          assertThat(set.matches(input))
              .as("matches forward anchor=%s input=%s", anchor, input)
              .isEqualTo(!expected.isEmpty());
        }
        for (int i = inputs.size() - 1; i >= 0; i--) {
          String input = inputs.get(i);
          List<Integer> expected = freshDfaMatch(set, input, anchored);
          assertThat(set.match(input))
              .as("reverse anchor=%s input=%s", anchor, input)
              .isEqualTo(expected);
        }
      }
    }

    @Test
    @Timeout(10)
    void concurrentCallsShareSetupAndIsolatePerThreadDfas() throws Exception {
      int threads = 8;
      List<String> inputs =
          List.of(
              "ERROR: connection timeout after 30s to host db-primary.internal:5432",
              "The quick brown fox jumps over the lazy dog",
              "WARNING host cache-1.internal port:8080",
              "foo! bar!",
              "INFO: 10.0.0.1",
              "");
      for (int round = 0; round < 10; round++) {
        PatternSet.Builder b = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
        b.add("ERROR");
        b.add("WARNING");
        b.add("connection\\s+timeout");
        b.add("\\d+\\.\\d+\\.\\d+\\.\\d+");
        b.add("host\\s+\\S+");
        b.add("foo\\b");
        b.add("bar\\b");
        PatternSet set = b.compile();

        List<List<Integer>> expected =
            inputs.stream().map(input -> freshDfaMatch(set, input, false)).toList();

        CyclicBarrier barrier = new CyclicBarrier(threads);
        var executor = Executors.newFixedThreadPool(threads);
        try {
          List<Future<ThreadResult>> futures = new ArrayList<>();
          for (int t = 0; t < threads; t++) {
            int offset = t;
            futures.add(
                executor.submit(() -> {
                  barrier.await();
                  Dfa firstDfa = null;
                  Dfa.Setup setup = null;
                  for (int iter = 0; iter < 50; iter++) {
                    int idx = (iter + offset) % inputs.size();
                    String input = inputs.get(idx);
                    assertThat(set.match(input)).isEqualTo(expected.get(idx));
                    assertThat(set.matches(input)).isEqualTo(!expected.get(idx).isEmpty());
                    Dfa current = set.cachedDfa();
                    assertThat(current).isNotNull();
                    if (firstDfa == null) {
                      firstDfa = current;
                      setup = set.dfaSetup();
                    } else {
                      assertThat(current).isSameAs(firstDfa);
                    }
                  }
                  return new ThreadResult(Thread.currentThread().threadId(), firstDfa, setup);
                }));
          }
          List<Dfa> dfas = new ArrayList<>();
          List<Long> threadIds = new ArrayList<>();
          Dfa.Setup sharedSetup = null;
          for (Future<ThreadResult> future : futures) {
            ThreadResult r = future.get();
            dfas.add(r.dfa());
            threadIds.add(r.threadId());
            if (sharedSetup == null) {
              sharedSetup = r.setup();
            } else {
              assertThat(r.setup()).isSameAs(sharedSetup);
            }
          }
          assertThat(dfas).doesNotHaveDuplicates();
          assertThat(threadIds).containsOnlyOnce(ownerThreadId(set));
          assertThat(otherThreadDfas(set)).isNotNull();
        } finally {
          executor.shutdownNow();
        }
      }
    }

    private record ThreadResult(long threadId, Dfa dfa, Dfa.Setup setup) {}
  }

  @Nested
  @DisplayName("Quantified zero-width assertions")
  class QuantifiedZeroWidthAssertionTests {
    @Test
    void quantifiedAssertionsDoNotSkipMandatoryIterations() {
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "\\z+a").match("a")).isEmpty();
      assertThat(compileSingle(PatternSet.Anchor.ANCHOR_START, "\\z+a").match("a")).isEmpty();
      assertThat(compileSingle(PatternSet.Anchor.ANCHOR_START, "\\b+").match("\r\n")).isEmpty();
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, ".{2}\\z+").match("_Ka\n")).isEmpty();
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "(?x)\\z +a").match("a")).isEmpty();
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "(?x)\\b +").match("\r\n")).isEmpty();

      // Positive cases still match when the assertion actually holds.
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "\\z+").match("abc"))
          .containsExactly(0);
      assertThat(compileSingle(PatternSet.Anchor.ANCHOR_BOTH, "a\\z+").match("a"))
          .containsExactly(0);
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, ".{2}\\z+").match("ab"))
          .containsExactly(0);
      assertThat(compileSingle(PatternSet.Anchor.ANCHOR_START, "\\b+").match("a"))
          .containsExactly(0);
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "(?m)^+a").match("b\na"))
          .containsExactly(0);
      assertThat(compileSingle(PatternSet.Anchor.UNANCHORED, "(?m)^+a").match("ba")).isEmpty();
    }

    @Test
    void quantifiedZeroWidthPatternsMatchStandalonePatternAndFallbackAcrossAnchors() {
      List<String> patterns =
          List.of(
              "\\z+a",
              "\\z+?a",
              "\\z++a",
              "\\z{1,3}a",
              "\\z{1,3}?a",
              "\\z{2,3}a",
              "\\z{2}a",
              "\\z{0,3}a",
              "\\z*a",
              "(?:\\z+)+a",
              "\\Z+a",
              "\\A+a",
              "^+a",
              "$+a",
              "(?m)^+a",
              "(?m)$+a",
              "(?d)$+a",
              "\\b+",
              "\\b++",
              "\\b{1,3}",
              "\\b{1,3}?",
              "\\b{2,3}",
              "\\b{2}",
              "(?:\\b{1,2}){2,3}",
              "\\B+",
              "(?U)\\b+",
              "(?<g>\\z)+a",
              ".{2}\\z+",
              "(?x)\\z +a",
              "(?x)\\b +",
              "(?:\\z|x)+",
              "(?:\\z|x){2,3}",
              "(?:\\z|x){0,2}y",
              "(?:\\b|x)+",
              "(?:\\b|x)*",
              "(?:\\b|x){1,3}",
              "(?:\\b|x){0,2}y",
              "(?:\\A|x){2,3}",
              "(?:^|x)+y",
              "(?:\\z|x){2,3}y",
              "(?:\\z|x){2,3}?y",
              "(?:(?:\\z|x){1,2})+y");
      List<String> graphemePatterns = List.of("\\b{g}+", "\\b{g}+a", "\\b{g}+\\u0301");
      List<String> inputs =
          List.of(
              "", "a", "ba", "x", "xa", "xy", "xxy", "y", "\n", "\r\n", "a\n", "b\na", "_Ka\n",
              "ab", "a b", "---", "\u00e9", "\u03b1", "e\u0301");

      for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
        assertParityWithStandaloneAndFallback(anchor, patterns, inputs, false);
        assertParityWithStandaloneAndFallback(anchor, graphemePatterns, inputs, true);
      }
    }

    private static void assertParityWithStandaloneAndFallback(
        PatternSet.Anchor anchor,
        List<String> patterns,
        List<String> inputs,
        boolean expectGraphemeSemantics) {
      PatternSet.Builder multiBuilder = new PatternSet.Builder(anchor);
      PatternSet.Builder fallbackBuilder = new PatternSet.Builder(anchor);
      List<Pattern> standalone = new ArrayList<>(patterns.size());
      for (String p : patterns) {
        multiBuilder.add(p);
        fallbackBuilder.add(p);
        standalone.add(Pattern.compile(p));
      }
      PatternSet multi = multiBuilder.compile();
      PatternSet fallback = fallbackBuilder.compile(1);
      assertThat(multi.prog().numLoopRegs()).as("anchor=%s", anchor).isZero();
      assertThat(multi.prog().hasPreviousMatchEnd()).isFalse();
      assertThat(multi.prog().hasGraphemeClusterInstruction()).isFalse();
      assertThat(multi.prog().hasGraphemeSemantics())
          .as("anchor=%s", anchor)
          .isEqualTo(expectGraphemeSemantics);

      for (String input : inputs) {
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < standalone.size(); i++) {
          Matcher m = standalone.get(i).matcher(input);
          boolean matched =
              switch (anchor) {
                case UNANCHORED -> m.find();
                case ANCHOR_START -> m.lookingAt();
                case ANCHOR_BOTH -> m.matches();
              };
          if (matched) {
            expected.add(i);
          }
        }
        assertThat(multi.match(input))
            .as("multi PatternSet anchor=%s input=%s", anchor, input)
            .isEqualTo(expected);
        assertThat(multi.cachedDfa()).isNotNull();
        assertThat(multi.cachedDfa().lastSearchBailed())
            .as("multi PatternSet DFA bailed anchor=%s input=%s", anchor, input)
            .isFalse();
        assertThat(fallback.match(input))
            .as("fallback PatternSet anchor=%s input=%s", anchor, input)
            .isEqualTo(expected);
      }

      // Also check single-pattern sets (different AST shape without top-level ALTERNATE).
      for (int i = 0; i < patterns.size(); i++) {
        String p = patterns.get(i);
        PatternSet single = compileSingle(anchor, p);
        assertThat(single.prog().numLoopRegs()).as("single /%s/ anchor=%s", p, anchor).isZero();
        for (String input : inputs) {
          Matcher m = standalone.get(i).matcher(input);
          boolean matched =
              switch (anchor) {
                case UNANCHORED -> m.find();
                case ANCHOR_START -> m.lookingAt();
                case ANCHOR_BOTH -> m.matches();
              };
          assertThat(single.matches(input))
              .as("single /%s/ anchor=%s input=%s", p, anchor, input)
              .isEqualTo(matched);
          assertThat(single.cachedDfa()).isNotNull();
          assertThat(single.cachedDfa().lastSearchBailed())
              .as("single /%s/ DFA bailed anchor=%s input=%s", p, anchor, input)
              .isFalse();
        }
      }
    }

    @Test
    void forPatternSetRejectsProgramWithLoopRegisters() {
      Prog prog = Compiler.compile(Parser.parse("\\z+a", ParseFlags.LIKE_PERL));
      assertThat(prog.numLoopRegs()).isPositive();
      Dfa.Setup setup = Dfa.buildSetup(prog);
      assertThatThrownBy(() -> Dfa.forPatternSet(prog, PatternSet.DEFAULT_MAX_DFA_STATES, setup))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("loop registers");
    }

    @Test
    void forPatternSetRejectsGraphemeClusterAndPreviousMatchPrograms() {
      Prog graphemeProg = Compiler.compileForDfa(Parser.parse("\\X", ParseFlags.LIKE_PERL));
      Dfa.Setup graphemeSetup = Dfa.buildSetup(graphemeProg);
      assertThatThrownBy(() ->
              Dfa.forPatternSet(graphemeProg, PatternSet.DEFAULT_MAX_DFA_STATES, graphemeSetup))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("grapheme cluster");

      Prog prevMatchProg = Compiler.compileForDfa(Parser.parse("\\Ga", ParseFlags.LIKE_PERL));
      Dfa.Setup prevMatchSetup = Dfa.buildSetup(prevMatchProg);
      assertThatThrownBy(() ->
              Dfa.forPatternSet(prevMatchProg, PatternSet.DEFAULT_MAX_DFA_STATES, prevMatchSetup))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("previous-match");
    }

    private static PatternSet compileSingle(PatternSet.Anchor anchor, String pattern) {
      PatternSet.Builder builder = new PatternSet.Builder(anchor);
      builder.add(pattern);
      return builder.compile();
    }
  }

  private static List<Integer> expectedMatches(
      List<Pattern> patterns, PatternSet.Anchor anchor, String input) {
    List<Integer> want = new ArrayList<>();
    for (int i = 0; i < patterns.size(); i++) {
      Matcher m = patterns.get(i).matcher(input);
      boolean matched =
          switch (anchor) {
            case UNANCHORED -> m.find();
            case ANCHOR_START -> m.lookingAt();
            case ANCHOR_BOTH -> m.matches();
          };
      if (matched) {
        want.add(i);
      }
    }
    return want;
  }

  private static List<Integer> expectedJdkMatches(
      List<java.util.regex.Pattern> patterns, PatternSet.Anchor anchor, String input) {
    List<Integer> want = new ArrayList<>();
    for (int i = 0; i < patterns.size(); i++) {
      java.util.regex.Matcher m = patterns.get(i).matcher(input);
      boolean matched =
          switch (anchor) {
            case UNANCHORED -> m.find();
            case ANCHOR_START -> m.lookingAt();
            case ANCHOR_BOTH -> m.matches();
          };
      if (matched) {
        want.add(i);
      }
    }
    return want;
  }

  private static boolean containsCaptureNode(Regexp root) {
    return countCaptureNodes(root) > 0;
  }

  private static int countCaptureNodes(Regexp root) {
    int count = 0;
    ArrayDeque<Regexp> stack = new ArrayDeque<>();
    stack.push(root);
    while (!stack.isEmpty()) {
      Regexp node = stack.pop();
      if (node.op == RegexpOp.CAPTURE) {
        count++;
      }
      if (node.subs != null) {
        stack.addAll(node.subs);
      }
    }
    return count;
  }

  private static List<Integer> freshDfaMatch(PatternSet set, String text, boolean anchored) {
    Prog prog = set.prog();
    Dfa fresh = Dfa.forPatternSet(prog, PatternSet.DEFAULT_MAX_DFA_STATES, Dfa.buildSetup(prog));
    Dfa.ManyMatchResult result = fresh.doSearchMany(text, anchored);
    assertThat(result).isNotNull();
    if (!result.matched()) {
      return List.of();
    }
    List<Integer> ids = new ArrayList<>(result.matchIds().length);
    for (int id : result.matchIds()) {
      ids.add(id);
    }
    return List.copyOf(ids);
  }

  private static long ownerThreadId(PatternSet set) throws ReflectiveOperationException {
    return (long) patternSetField("ownerThreadId").get(set);
  }

  private static Object otherThreadDfas(PatternSet set) throws ReflectiveOperationException {
    return patternSetField("otherThreadDfas").get(set);
  }

  private static SoftReference<?> cachedDfaReference(PatternSet set)
      throws ReflectiveOperationException {
    if (ownerThreadId(set) == Thread.currentThread().threadId()) {
      return (SoftReference<?>) patternSetField("ownerDfa").get(set);
    }
    ThreadLocal<?> dfas = (ThreadLocal<?>) patternSetField("otherThreadDfas").get(set);
    return dfas != null ? (SoftReference<?>) dfas.get() : null;
  }

  private static Field patternSetField(String name) throws ReflectiveOperationException {
    Field field = PatternSet.class.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static <T> T onNewThread(Callable<T> task) throws Exception {
    FutureTask<T> future = new FutureTask<>(task);
    Thread thread = new Thread(future);
    thread.start();
    thread.join();
    return future.get();
  }

  private static void assertFourXInputStaysNearLinear(String scenario, IntConsumer task) {
    task.accept(1_000);
    long smallerWork = WorkCounter.countForTesting(() -> task.accept(5_000));
    long largerWork = WorkCounter.countForTesting(() -> task.accept(20_000));

    assertThat(smallerWork).as("%s: smaller input should use matcher work", scenario).isPositive();
    assertThat(largerWork)
        .as(
            "%s: 4x input should stay near-linear, smallerWork=%d largerWork=%d",
            scenario, smallerWork, largerWork)
        .isLessThan(smallerWork * 5);
  }

  private static long allocatedFor(
      AllocationTracker allocationTracker, long threadId, Runnable task) {
    long before = allocationTracker.allocatedBytes(threadId);
    task.run();
    return allocationTracker.allocatedBytes(threadId) - before;
  }

  private static void compileAndMatchEachPattern(List<String> patterns, String text) {
    for (String pattern : patterns) {
      Pattern.compile(pattern).matcher(text).find();
    }
  }

  private static AllocationTracker allocationTracker() {
    try {
      Class<?> managementFactoryClass = Class.forName("java.lang.management.ManagementFactory");
      Object threadBean = managementFactoryClass.getMethod("getThreadMXBean").invoke(null);
      Class<?> allocationBeanClass = Class.forName("com.sun.management.ThreadMXBean");
      Assumptions.assumeTrue(allocationBeanClass.isInstance(threadBean));

      Method supportedMethod = allocationBeanClass.getMethod("isThreadAllocatedMemorySupported");
      Method enabledMethod = allocationBeanClass.getMethod("isThreadAllocatedMemoryEnabled");
      Method setEnabledMethod =
          allocationBeanClass.getMethod("setThreadAllocatedMemoryEnabled", boolean.class);
      Method allocatedBytesMethod =
          allocationBeanClass.getMethod("getThreadAllocatedBytes", long.class);

      Assumptions.assumeTrue((Boolean) supportedMethod.invoke(threadBean));
      if (!(Boolean) enabledMethod.invoke(threadBean)) {
        setEnabledMethod.invoke(threadBean, true);
      }
      return new AllocationTracker(threadBean, allocatedBytesMethod);
    } catch (ReflectiveOperationException e) {
      Assumptions.abort("thread allocation tracking is unavailable: " + e);
      throw new AssertionError("unreachable");
    }
  }

  private record AllocationTracker(Object threadBean, Method allocatedBytesMethod) {
    long allocatedBytes(long threadId) {
      try {
        return (Long) allocatedBytesMethod.invoke(threadBean, threadId);
      } catch (IllegalAccessException e) {
        throw new AssertionError(e);
      } catch (InvocationTargetException e) {
        throw new AssertionError(e.getCause());
      }
    }
  }
}

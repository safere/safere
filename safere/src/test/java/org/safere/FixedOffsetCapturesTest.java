// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link FixedOffsetCaptures} tables, rejection steps, and span guards. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class FixedOffsetCapturesTest {

  private static Prog compileProg(String regex) {
    return Pattern.compile(regex).prog();
  }

  @Test
  @Tag("work-counter")
  void mustPassWorkScalesLinearlyWithPathsJoiningAtACapture() {
    long small = captureMaskWork(200);
    long large = captureMaskWork(800);
    assertThat(small).isPositive();
    assertThat(large).as("edge visits at 200 repetitions: %s", small).isLessThan(5 * small);
  }

  private static long captureMaskWork(int limit) {
    // Each optional repetition can jump directly to the opening capture.
    Prog prog = compileProg("a{0," + limit + "}(b)");
    return WorkCounter.countCaptureMaskEdgesForTesting(
        () -> assertThat(FixedOffsetCaptures.analyze(prog).derivableInBoth()).isTrue());
  }

  private static void assertTable(
      String regex,
      int[] expectedUtf16,
      int expectedUtf16MinSpan,
      int[] expectedUtf8,
      int expectedUtf8MinSpan) {
    Prog prog = compileProg(regex);
    FixedOffsetCaptures table = FixedOffsetCaptures.analyze(prog);
    if (expectedUtf16 == null) {
      assertThat(table.derivable(false)).as("/%s/ UTF-16 derivable", regex).isFalse();
      assertThat(table.offsetsForTest(false)).as("/%s/ UTF-16 offsets", regex).isNull();
    } else {
      assertThat(table.derivable(false)).as("/%s/ UTF-16 derivable", regex).isTrue();
      assertThat(table.offsetsForTest(false))
          .as("/%s/ UTF-16 offsets", regex)
          .containsExactly(expectedUtf16);
      assertThat(table.minSpanForTest(false))
          .as("/%s/ UTF-16 minSpan", regex)
          .isEqualTo(expectedUtf16MinSpan);
    }
    if (expectedUtf8 == null) {
      assertThat(table.derivable(true)).as("/%s/ UTF-8 derivable", regex).isFalse();
      assertThat(table.offsetsForTest(true)).as("/%s/ UTF-8 offsets", regex).isNull();
    } else {
      assertThat(table.derivable(true)).as("/%s/ UTF-8 derivable", regex).isTrue();
      assertThat(table.offsetsForTest(true))
          .as("/%s/ UTF-8 offsets", regex)
          .containsExactly(expectedUtf8);
      assertThat(table.minSpanForTest(true))
          .as("/%s/ UTF-8 minSpan", regex)
          .isEqualTo(expectedUtf8MinSpan);
    }
  }

  @Test
  void workedOffsetTablesMatchSpecification() {
    assertTable("\\b(\\w+)\\b", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("\"([^\"]*)\"", new int[] {0, ~0, 1, ~1}, 2, new int[] {0, ~0, 1, ~1}, 2);
    assertTable("prefix([a-z]+)suffix", new int[] {0, ~0, 6, ~6}, 12, new int[] {0, ~0, 6, ~6}, 12);
    assertTable(
        "(\\d{4})-(\\d{2})-(\\d{2})",
        new int[] {0, ~0, 0, 4, 5, 7, 8, 10}, 10, new int[] {0, ~0, 0, 4, 5, 7, 8, 10}, 10);
    assertTable(
        "(error:\\[)[A-Z](\\] code:500)",
        new int[] {0, ~0, 0, 7, 8, 18},
        18,
        new int[] {0, ~0, 0, 7, 8, 18},
        18);
    assertTable(
        "(^|[^#])(#!customTag)",
        new int[] {0, ~0, 0, ~11, ~11, ~0},
        11,
        new int[] {0, ~0, 0, ~11, ~11, ~0},
        11);
    assertTable("foo(bar|baz)", new int[] {0, ~0, 3, 6}, 6, new int[] {0, ~0, 3, 6}, 6);
    assertTable("foo(bar|quux)", new int[] {0, ~0, 3, ~0}, 3, new int[] {0, ~0, 3, ~0}, 3);
    assertTable("(a+?)b", new int[] {0, ~0, 0, ~1}, 1, new int[] {0, ~0, 0, ~1}, 1);
    assertTable("x(a+)y", new int[] {0, ~0, 1, ~1}, 2, new int[] {0, ~0, 1, ~1}, 2);
    assertTable("(a+)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("(a|)b", new int[] {0, ~0, 0, ~1}, 1, new int[] {0, ~0, 0, ~1}, 1);
    assertTable(
        "((a)(b))", new int[] {0, ~0, 0, 2, 0, 1, 1, 2}, 2, new int[] {0, ~0, 0, 2, 0, 1, 1, 2}, 2);
    assertTable("()", new int[] {0, ~0, 0, 0}, 0, new int[] {0, ~0, 0, 0}, 0);
    assertTable("(\\b)", new int[] {0, ~0, 0, 0}, 0, new int[] {0, ~0, 0, 0}, 0);
    assertTable("(a*)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("((?:a?)*b)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    // Priority- and laziness-dependent group-zero ends: derivation depends on exact deferred
    // bounds.
    assertTable("(fo|foo)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("(a|ab)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("(a+?)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("(a*?)", new int[] {0, ~0, 0, ~0}, 0, new int[] {0, ~0, 0, ~0}, 0);
    assertTable("(?:a|ab)()", new int[] {0, ~0, ~0, ~0}, 0, new int[] {0, ~0, ~0, ~0}, 0);
    assertTable("(?:a|ab)(c?)", null, 0, null, 0);
  }

  @Test
  void representationSpecificWidthsForNonAsciiAstralSurrogatesFffdAndCaseFolding() {
    // T-rep: non-ASCII BMP and astral code points have distinct UTF-16 vs UTF-8 widths.
    assertTable("(é)x", new int[] {0, ~0, 0, 1}, 1, new int[] {0, ~0, 0, 2}, 2);
    assertTable("(\uD83D\uDE00)x", new int[] {0, ~0, 0, 2}, 2, new int[] {0, ~0, 0, 4}, 4);
    assertTable("(?U)\\d(a)\\d", null, 0, null, 0);

    // T-sur: lone surrogate class has width 1 in UTF-16 and never decodes in UTF-8 (fails closed
    // on the surrogate side, though still derivable from a fixed opposite side).
    assertTable("[\\uD800-\\uDFFF](a)x", new int[] {0, ~0, 1, 2}, 2, new int[] {0, ~0, ~2, ~1}, 2);
    assertTable("[\\uD800-\\uDFFF](a)[\\uD800-\\uDFFF]", new int[] {0, ~0, 1, 2}, 2, null, 0);

    // T-fffd: U+FFFD has UTF-8 width {1, 3} (invalid byte vs valid 3-byte encoding), so UTF-8
    // rejects while UTF-16 stays width 1.
    assertTable("\\uFFFD(a)\\uFFFD", new int[] {0, ~0, 1, 2}, 2, null, 0);
    assertTable("[^x](a)[^x]", null, 0, null, 0);

    // T-fold: ASCII-only (?i) stays fixed in both representations; (?iu) folds with cross-width
    // UTF-8 orbits (k <-> U+212A, s <-> U+017F) fail UTF-8 while staying UTF-16. In Unicode 18,
    // ß (U+00DF) also folds with astral U+1DF95 (UTF-16 width 2), so (?iu)ß(a)ß fails both.
    assertTable("(?i)k(a)k", new int[] {0, ~0, 1, 2}, 2, new int[] {0, ~0, 1, 2}, 2);
    assertTable("(?iu)k(a)k", new int[] {0, ~0, 1, 2}, 2, null, 0);
    assertTable("(?iu)s(a)s", new int[] {0, ~0, 1, 2}, 2, null, 0);
    assertTable("(?iu)\u00DF(a)\u00DF", null, 0, null, 0);
    // Still derivable in both representations when anchored on the opposite fixed-width side.
    assertTable("(?iu)\u00DF(a)x", new int[] {0, ~0, ~2, ~1}, 2, new int[] {0, ~0, ~2, ~1}, 2);
  }

  @Test
  void rejectionStepsMatchAnalysisPhases() {
    // D0 preconditions: no user captures, >31 user captures, grapheme semantics.
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("abc"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D0_PRECONDITION);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(\\X)a"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D0_PRECONDITION);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("\\b{g}(a)"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D0_PRECONDITION);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a)".repeat(32)), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D0_PRECONDITION);

    // Exact boundary: 31 user groups (32 total captures == 64 registers) succeeds.
    Prog maxCapturesProg = compileProg("(a)".repeat(31));
    assertThat(maxCapturesProg.numCaptures()).isEqualTo(32);
    FixedOffsetCaptures maxTable = FixedOffsetCaptures.analyze(maxCapturesProg);
    assertThat(maxTable.derivableInBoth()).isTrue();
    int[] groups = new int[64];
    assertThat(maxTable.derive(false, 10, 41, groups)).isTrue();
    for (int g = 1; g <= 31; g++) {
      assertThat(groups[2 * g]).isEqualTo(10 + g - 1);
      assertThat(groups[2 * g + 1]).isEqualTo(10 + g);
    }

    // D2: capture inside a cycle.
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a)+"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D2_CAPTURE_IN_CYCLE);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?:(a)b)*"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D2_CAPTURE_IN_CYCLE);

    // D3: repeated expanded copies or omitted zero-count captures (not unique live CAPTURE).
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a){3}"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D3_NON_UNIQUE_CAPTURE);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a){2,3}"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D3_NON_UNIQUE_CAPTURE);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a){0}b"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D3_NON_UNIQUE_CAPTURE);

    // D4: optional or branch-only captures may not participate.
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a)?b"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D4_OPTIONAL_CAPTURE);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(a)|b"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D4_OPTIONAL_CAPTURE);

    // D5+D6: variable width on both sides of a capture register.
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(\\w+)@(\\w+)"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?U)\\d(a)\\d"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?iu)k(a)k"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.NONE);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?iu)k(a)k"), true))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(
            FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?iu)\u00DF(a)\u00DF"), false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(
            FixedOffsetCaptures.rejectionReasonForTest(compileProg("(?iu)\u00DF(a)\u00DF"), true))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(compileProg("\\uFFFD(a)\\uFFFD"), true))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
  }

  @Test
  void spanCheckFailsClosedAndLeavesGroupsUntouched() {
    FixedOffsetCaptures table = FixedOffsetCaptures.analyze(compileProg("prefix([a-z]+)suffix"));
    assertThat(table.minSpanForTest(false)).isEqualTo(12);

    int[] sentinel = new int[] {-99, -99, -99, -99};
    assertThat(table.derive(false, 5, 5 + 11, sentinel)).isFalse();
    assertThat(sentinel).containsExactly(-99, -99, -99, -99);

    assertThat(table.derive(false, -1, 20, sentinel)).isFalse();
    assertThat(sentinel).containsExactly(-99, -99, -99, -99);

    assertThat(table.derive(false, 10, 9, sentinel)).isFalse();
    assertThat(sentinel).containsExactly(-99, -99, -99, -99);

    int[] tooSmall = new int[] {-7, -7};
    assertThat(table.derive(false, 5, 25, tooSmall)).isFalse();
    assertThat(tooSmall).containsExactly(-7, -7);

    // Exact minimum span succeeds.
    assertThat(table.derive(false, 5, 5 + 12, sentinel)).isTrue();
    assertThat(sentinel).containsExactly(5, 17, 11, 11);
  }

  @Test
  void patternComputesFixedOffsetCapturesLazilyAndAvoidsBuildingOnePass() {
    Pattern word = Pattern.compile("\\b(\\w+)\\b");
    assertThat(word.fixedOffsetCapturesAnalyzed()).isFalse();

    Matcher wordMatcher = word.matcher("hello world");
    assertThat(wordMatcher.find()).isTrue();
    assertThat(wordMatcher.group()).isEqualTo("hello");
    assertThat(word.fixedOffsetCapturesAnalyzed()).isFalse();

    assertThat(wordMatcher.group(1)).isEqualTo("hello");
    assertThat(word.fixedOffsetCapturesAnalyzed()).isTrue();

    // When OnePass is not built eagerly at compile time, resolving derivable captures avoids
    // triggering OnePass construction altogether. A captured literal is analyzed at compile time
    // because derivable captures let it keep the literal runner.
    Pattern literal = Pattern.compile("(hello)");
    assertThat(literal.fixedOffsetCapturesAnalyzed()).isTrue();
    assertThat(literal.onePassAnalyzed()).isFalse();

    Matcher literalMatcher = literal.matcher("xx hello yy");
    assertThat(literalMatcher.find()).isTrue();
    assertThat(literalMatcher.group()).isEqualTo("hello");
    assertThat(literal.onePassAnalyzed()).isFalse();

    assertThat(literalMatcher.group(1)).isEqualTo("hello");
    assertThat(literal.onePassAnalyzed()).isFalse();

    // Patterns that no group-zero runner can take (not a literal, and too long for ShiftDfa) stay
    // lazy.
    Pattern infix = Pattern.compile("prefix([a-z]+)suffix");
    assertThat(infix.fixedOffsetCapturesAnalyzed()).isFalse();
    Matcher infixMatcher = infix.matcher("xx prefixabcsuffix");
    assertThat(infixMatcher.find()).isTrue();
    assertThat(infix.fixedOffsetCapturesAnalyzed()).isFalse();
    assertThat(infixMatcher.group(1)).isEqualTo("abc");
    assertThat(infix.fixedOffsetCapturesAnalyzed()).isTrue();
  }

  @Test
  void charRangeFoldEnumerationCapEnforcesExactBoundary() {
    // CJK Extension A [0x3400, 0x3501] is all 1-unit UTF-16, 3-byte UTF-8, with no case folds.
    Prog atCap = syntheticFoldedCharRangeProg(0x3400, 0x3400 + 256);
    FixedOffsetCaptures atCapTable = FixedOffsetCaptures.analyze(atCap);
    assertThat(atCapTable.derivableInBoth()).isTrue();
    assertThat(atCapTable.offsetsForTest(false)).containsExactly(0, ~0, 1, 2);
    assertThat(atCapTable.offsetsForTest(true)).containsExactly(0, ~0, 3, 4);

    Prog overCap = syntheticFoldedCharRangeProg(0x3400, 0x3400 + 257);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(overCap, false))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
    assertThat(FixedOffsetCaptures.rejectionReasonForTest(overCap, true))
        .isEqualTo(FixedOffsetCaptures.RejectionReason.D5_D6_NON_FIXED_OFFSET);
  }

  @Test
  void deferredNullableFindResolvesGroupZeroBeforeDerivation() throws Exception {
    Field deferredFindField = Matcher.class.getDeclaredField("deferredFind");
    deferredFindField.setAccessible(true);
    Field groupZeroResolvedField = Matcher.class.getDeclaredField("groupZeroResolved");
    groupZeroResolvedField.setAccessible(true);

    String input = "zz aaX yy aX";
    String regex = "((?:a?\\b?)*X)";
    Pattern derived = Pattern.compile(regex);
    Pattern oracle =
        Pattern.compile(regex, 0, EnginePathOptions.builder().fixedOffsetCaptures(false).build());
    assertThat(derived.fixedOffsetCaptures().derivableInBoth()).isTrue();

    Matcher dm = derived.matcher(input);
    Matcher om = oracle.matcher(input);

    assertThat(dm.find()).isEqualTo(om.find()).isTrue();
    assertThat(deferredFindField.getBoolean(dm)).isTrue();
    assertThat(groupZeroResolvedField.getBoolean(dm)).isFalse();
    assertThat(dm.capturesResolved()).isFalse();

    // Reading group(1) directly must resolve deferredFind first, then derive from exact bounds.
    assertThat(dm.group(1)).isEqualTo(om.group(1)).isEqualTo("aaX");
    assertThat(dm.start(1)).isEqualTo(om.start(1)).isEqualTo(3);
    assertThat(dm.end(1)).isEqualTo(om.end(1)).isEqualTo(6);
    assertThat(dm.start()).isEqualTo(om.start()).isEqualTo(3);
    assertThat(dm.end()).isEqualTo(om.end()).isEqualTo(6);
    assertThat(deferredFindField.getBoolean(dm)).isFalse();
    assertThat(groupZeroResolvedField.getBoolean(dm)).isTrue();
    assertThat(dm.capturesResolved()).isTrue();
    assertThat(derived.innerCapturesObserved()).isFalse();
  }

  private static Prog syntheticFoldedCharRangeProg(int lo, int hi) {
    Prog prog = new Prog();
    int fail = prog.allocInst();
    prog.mutableInst(fail).initFail();
    int prefix = prog.allocInst();
    int capStart = prog.allocInst();
    int inner = prog.allocInst();
    int capEnd = prog.allocInst();
    int suffix = prog.allocInst();
    int match = prog.allocInst();
    prog.mutableInst(prefix).initCharRange(lo, hi, true, capStart);
    prog.mutableInst(capStart).initCapture(2, inner);
    prog.mutableInst(inner).initCharRange('a', 'a', false, capEnd);
    prog.mutableInst(capEnd).initCapture(3, suffix);
    prog.mutableInst(suffix).initCharRange(lo, hi, true, match);
    prog.mutableInst(match).initMatch(0);
    prog.setStart(prefix);
    prog.setStartUnanchored(prefix);
    prog.setNumCaptures(2);
    prog.freeze();
    return prog;
  }
}

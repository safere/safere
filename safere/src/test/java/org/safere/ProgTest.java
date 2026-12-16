// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests for {@link Prog}. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class ProgTest {

  @Tag("work-counter")
  @ParameterizedTest
  @ValueSource(strings = {"a{0,1000}", "a{0,1000}?", "[ab]{0,1000}"})
  void flatteningBoundedRepeatsScalesWithProgramSize(String repeat) {
    // Adjacent repeats coalesce. All optional branches can skip to the same exit.
    for (int copies : List.of(1, 4, 12)) {
      Regexp source = Parser.parse(repeat.repeat(copies), ParseFlags.LIKE_PERL);
      Prog prog = new Prog(Compiler.compile(source));
      int size = prog.size();
      long work = WorkCounter.countProgramPreparationForTesting(prog::flatten);
      assertThat(work).as("copies=%d", copies).isBetween(1L, 8L * size);
    }
  }

  @Tag("work-counter")
  @ParameterizedTest
  @ValueSource(strings = {"a{0,1000}", "(?:a?){1000}", "(?:a??){1000}", "a?b?"})
  void epsilonCycleAnalysisScalesWithProgramSize(String repeat) {
    Prog prog = Compiler.compile(Parser.parse(repeat.repeat(12), ParseFlags.LIKE_PERL));
    long work = WorkCounter.countProgramPreparationForTesting(prog::epsilonCycleAlts);
    assertThat(work).isBetween(1L, 8L * prog.size());
  }

  @Test
  void greedyAndLazyLoopMetadataCoexistRegardlessOfFirstAccess() {
    for (boolean greedyFirst : List.of(false, true)) {
      Prog prog = Pattern.compile("([a-z]*)(.*?)(z)").prog();
      if (greedyFirst) {
        assertThat(prog.greedyRunes()).isNotEmpty();
      } else {
        assertThat(prog.lazyRuneLoops()).isNotEmpty();
      }
      int[] greedy = prog.greedyRunes();
      LazyRuneLoop[] lazy = prog.lazyRuneLoops();
      assertThat(greedy).isNotEmpty();
      assertThat(lazy).isNotEmpty();
      for (int id = 0; id < prog.size(); id++) {
        if (greedy[id] >= 0) {
          assertThat(lazy[id]).isNull();
        }
      }
      assertThat(prog.greedyRunes()).isSameAs(greedy);
      assertThat(prog.lazyRuneLoops()).isSameAs(lazy);
      Prog copy = new Prog(prog);
      copy.freeze();
      assertThat(copy.greedyRunes()).isNotSameAs(greedy).isNotEmpty();
      assertThat(copy.lazyRuneLoops()).isNotSameAs(lazy).isNotEmpty();
    }
  }

  @Test
  void greedyRuneMetadataRequiresAnImmediatePreferredConsumingCycle() {
    for (String regex : List.of("a+", "[a-z]*b", "[é😀]+")) {
      Prog prog = Pattern.compile(regex).prog();
      int[] runes = prog.greedyRunes();
      assertThat(runes).as(regex).isNotNull();
      assertThat(prog.greedyRunes()).isSameAs(runes);
    }
    for (String regex : List.of("a+?", "(a)+", "(a?)*", "abc")) {
      assertThat(Pattern.compile(regex).prog().greedyRunes()).as(regex).isNull();
    }
  }

  @Test
  void bitStateAnalysisIsSharedRegardlessOfFirstRequestedMetadata() {
    for (boolean fusionFirst : new boolean[] {false, true}) {
      Prog prog = Pattern.compile("(a)b(c)").prog();
      CaptureRune[] captures;
      boolean[] cycleAlts;
      if (fusionFirst) {
        captures = prog.captureRunes();
        cycleAlts = prog.epsilonCycleAlts();
      } else {
        cycleAlts = prog.epsilonCycleAlts();
        captures = prog.captureRunes();
      }

      assertThat(captures).isNotEmpty();
      assertThat(prog.captureRunes()).isSameAs(captures);
      assertThat(prog.epsilonCycleAlts()).isSameAs(cycleAlts);
    }
  }

  @Test
  void bitStateAnalysisCachesTheAbsenceOfFusion() {
    Prog prog = Pattern.compile("a+").prog();
    boolean[] cycleAlts = prog.epsilonCycleAlts();

    assertThat(prog.captureRunes()).isNull();
    assertThat(prog.captureRunes()).isNull();
    assertThat(prog.epsilonCycleAlts()).isSameAs(cycleAlts);
  }

  @Test
  void copiedProgramsComputeTheirOwnBitStateAnalysis() {
    Prog original = Pattern.compile("(a)b(c)").prog();
    CaptureRune[] originalCaptures = original.captureRunes();
    boolean[] originalCycleAlts = original.epsilonCycleAlts();
    Prog copy = new Prog(original);
    copy.freeze();

    assertThat(copy.captureRunes()).isNotNull().isNotSameAs(originalCaptures);
    assertThat(copy.epsilonCycleAlts()).isNotSameAs(originalCycleAlts);
  }

  @Test
  void concurrentFirstUsePublishesCompleteBitStateAnalysis() throws Exception {
    try (var executor = Executors.newFixedThreadPool(2)) {
      for (int iteration = 0; iteration < 8; iteration++) {
        Prog prog = Pattern.compile("(a)b(c)").prog();
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<int[]> search =
            () -> {
              start.await();
              return BitState.search(prog, "abc", true, false, true, prog.numCaptures());
            };
        List<Future<int[]>> results = executor.invokeAll(List.of(search, search));
        for (Future<int[]> result : results) {
          assertThat(result.get()).containsExactly(0, 3, 0, 1, 2, 3);
        }
      }
    }
  }

  @Test
  void epsilonSelfLoopDoesNotMarkItsExit() {
    Prog prog = new Prog();
    for (int i = 0; i < 5; i++) {
      prog.allocInst();
    }
    prog.mutableInst(0).initFail();
    prog.mutableInst(1).initAlt(1, 2);
    prog.mutableInst(2).initAlt(3, 4);
    prog.mutableInst(3).initMatch(0);
    prog.mutableInst(4).initMatch(1);
    prog.setStart(1);
    prog.setStartUnanchored(1);
    prog.freeze();

    assertThat(prog.epsilonCycleAlts()).containsExactly(false, true, false, false, false);
  }

  @Test
  void epsilonCyclesMarkOnlyAlternativesWithinEachComponent() {
    Prog prog = new Prog();
    for (int i = 0; i < 9; i++) {
      prog.allocInst();
    }
    prog.mutableInst(0).initFail();
    prog.mutableInst(1).initAlt(2, 3);
    prog.mutableInst(2).initCapture(0, 1);
    prog.mutableInst(3).initAlt(2, 4);
    prog.mutableInst(4).initAlt(5, 6);
    prog.mutableInst(5).initNop(6);
    prog.mutableInst(6).initAlt(7, 8);
    prog.mutableInst(7).initNop(6);
    prog.mutableInst(8).initMatch(0);
    prog.setStart(1);
    prog.setStartUnanchored(1);
    prog.freeze();

    // 1 and 3 share a cycle via 2. Both branches of 4 lead to a separate cycle at 6.
    assertThat(prog.epsilonCycleAlts())
        .containsExactly(false, true, false, true, false, false, true, false, false);
  }

  @Test
  void epsilonCyclesAfterGraphemeConsumptionAreReachable() {
    Prog prog = new Prog();
    for (int i = 0; i < 5; i++) {
      prog.allocInst();
    }
    prog.mutableInst(0).initFail();
    prog.mutableInst(1).initGraphemeCluster(2);
    prog.mutableInst(2).initAlt(3, 4);
    prog.mutableInst(3).initNop(2);
    prog.mutableInst(4).initMatch(0);
    prog.setStart(1);
    prog.setStartUnanchored(1);
    prog.freeze();

    assertThat(prog.epsilonCycleAlts()).containsExactly(false, false, true, false, false);
  }

  @Test
  void graphemeConsumptionBreaksEpsilonCycles() {
    Prog prog = new Prog();
    for (int i = 0; i < 4; i++) {
      prog.allocInst();
    }
    prog.mutableInst(0).initFail();
    prog.mutableInst(1).initAlt(2, 3);
    prog.mutableInst(2).initGraphemeCluster(1);
    prog.mutableInst(3).initMatch(0);
    prog.setStart(1);
    prog.setStartUnanchored(1);
    prog.freeze();

    assertThat(prog.epsilonCycleAlts()).containsExactly(false, false, false, false);
  }

  @Test
  void emptyProgram() {
    Prog prog = new Prog();
    assertThat(prog.size()).isEqualTo(0);
  }

  @Test
  void allocInst_growsAndReturnsIndex() {
    Prog prog = new Prog();
    int i0 = prog.allocInst();
    int i1 = prog.allocInst();
    int i2 = prog.allocInst();
    assertThat(i0).isEqualTo(0);
    assertThat(i1).isEqualTo(1);
    assertThat(i2).isEqualTo(2);
    assertThat(prog.size()).isEqualTo(3);
  }

  @Test
  void instReturnsCorrectInstruction() {
    Prog prog = new Prog();
    int idx = prog.allocInst();
    prog.mutableInst(idx).initMatch(42);
    prog.freeze();
    assertThat(prog.op(idx)).isEqualTo(InstOp.MATCH);
    assertThat(prog.arg(idx)).isEqualTo(42);
  }

  @Test
  void startAndStartUnanchored() {
    Prog prog = new Prog();
    prog.allocInst();
    prog.allocInst();
    prog.setStart(0);
    prog.setStartUnanchored(1);
    assertThat(prog.start()).isEqualTo(0);
    assertThat(prog.startUnanchored()).isEqualTo(1);
  }

  @Test
  void numCaptures() {
    Prog prog = new Prog();
    prog.setNumCaptures(3);
    assertThat(prog.numCaptures()).isEqualTo(3);
  }

  @Test
  void anchorFlags() {
    Prog prog = new Prog();
    prog.setAnchorStart(true);
    prog.setAnchorEnd(true);
    assertThat(prog.anchorStart()).isTrue();
    assertThat(prog.anchorEnd()).isTrue();
  }

  @Test
  void dump_formatsInstructions() {
    Prog prog = new Prog();
    prog.setStart(0);
    int i0 = prog.allocInst();
    int i1 = prog.allocInst();
    prog.mutableInst(i0).initCharRange('a', 'a', false, 1);
    prog.mutableInst(i1).initMatch(0);
    prog.freeze();

    String dump = prog.dump();
    assertThat(dump).contains("char");
    assertThat(dump).contains("match");
  }

  @Test
  void toStringShowsSummary() {
    Prog prog = new Prog();
    prog.allocInst();
    prog.allocInst();
    prog.setStart(0);
    prog.setNumCaptures(1);
    String s = prog.toString();
    assertThat(s).contains("size=2");
    assertThat(s).contains("captures=1");
  }

  @Test
  void freezeReleasesMutableInstructionsAndRejectsRefreeze() {
    Prog prog = new Prog();
    int i0 = prog.allocInst();
    int i1 = prog.allocInst();
    prog.mutableInst(i0).initCharRange('a', 'z', false, i1);
    prog.mutableInst(i1).initMatch(0);
    prog.setStart(i0);
    prog.setStartUnanchored(i0);
    assertThat(prog.instructions).isNotNull();

    prog.freeze();

    assertThat(prog.instructions).isNull();
    assertThat(prog.size()).isEqualTo(2);
    assertThat(prog.op(i0)).isEqualTo(InstOp.CHAR_RANGE);
    assertThat(prog.dump()).contains("char").contains("match");
    assertThat(prog.toString()).contains("size=2");
    assertThatThrownBy(prog::freeze).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(prog::flatten).isInstanceOf(IllegalStateException.class);

    Prog empty = new Prog();
    empty.setAnchorStart(true);
    empty.freeze();
    assertThat(empty.instructions).isNull();
    assertThat(empty.size()).isZero();
    assertThat(empty.hasTextAnchor()).isTrue();
    assertThat(empty.hasEmptyWidth()).isFalse();
    assertThat(empty.supportsScalarTailMemo()).isTrue();
    assertThat(empty.lineStartUnixLines()).isTrue();
  }

  @Test
  void flattenedCopyAndCopyConstructorWorkOnFrozenAndUnfrozenPrograms() {
    Prog original = Pattern.compile("(?:ab|cd)+e").prog();
    String originalDump = original.dump();
    assertThat(original.instructions).isNull();
    assertThat(original.didFlatten()).isFalse();

    Prog flat = original.flattenedCopy();
    assertThat(flat.instructions).isNull();
    assertThat(flat.didFlatten()).isTrue();
    assertThat(original.instructions).isNull();
    assertThat(original.didFlatten()).isFalse();
    assertThat(original.dump()).isEqualTo(originalDump);

    Prog copied = new Prog(original);
    assertThat(copied.instructions).isNotNull();
    copied.mutableInst(0).initMatch(99);
    assertThat(original.op(0)).isEqualTo(InstOp.FAIL);

    Prog manualFlat = new Prog(original);
    manualFlat.flatten();
    manualFlat.freeze();
    assertThat(flat.dump()).isEqualTo(manualFlat.dump());
    assertThat(manualFlat.instructions).isNull();

    Prog flatAgain = flat.flattenedCopy();
    assertThat(flatAgain.instructions).isNull();
    assertThat(flatAgain.didFlatten()).isTrue();
    assertThat(flatAgain.dump()).isEqualTo(flat.dump());

    Prog unfrozen = new Prog();
    int u0 = unfrozen.allocInst();
    int u1 = unfrozen.allocInst();
    int u2 = unfrozen.allocInst();
    unfrozen.mutableInst(u0).initFail();
    unfrozen.mutableInst(u1).initCharRange('x', 'x', false, u2);
    unfrozen.mutableInst(u2).initMatch(0);
    unfrozen.setStart(u1);
    unfrozen.setStartUnanchored(u1);
    Prog unfrozenCopy = new Prog(unfrozen);
    unfrozenCopy.mutableInst(u1).initCharRange('y', 'y', false, u2);
    assertThat(unfrozen.mutableInst(u1).lo).isEqualTo('x');
    Prog unfrozenFlat = unfrozen.flattenedCopy();
    assertThat(unfrozenFlat.instructions).isNull();
    assertThat(unfrozenFlat.didFlatten()).isTrue();
  }

  @Test
  void copyConstructorAndFlattenedCopyShareCharClassRangeArrays() {
    Prog original = Pattern.compile("[a-cm-o]+-[a-cm-o]+").prog();
    int[] expected = null;
    for (int i = 0; i < original.size(); i++) {
      if (original.op(i) == InstOp.CHAR_CLASS) {
        int[] ranges = original.charClassRanges(i);
        if (expected == null) {
          expected = ranges;
        } else {
          assertThat(ranges).isSameAs(expected);
        }
      }
    }
    assertThat(expected).isNotNull();

    Prog flat = original.flattenedCopy();
    Prog copied = new Prog(original);
    copied.freeze();
    for (Prog derived : List.of(flat, copied)) {
      int seen = 0;
      for (int i = 0; i < derived.size(); i++) {
        if (derived.op(i) == InstOp.CHAR_CLASS) {
          assertThat(derived.charClassRanges(i)).isSameAs(expected);
          seen++;
        }
      }
      assertThat(seen).isEqualTo(2);
    }
  }

  @Test
  void frozenRepresentationRetainsNoInstArrayOrAnalysisInstFields() throws Exception {
    for (Class<?> type :
        List.of(
            Prog.class,
            Class.forName("org.safere.Prog$BitStateAnalysis"),
            CaptureRune.class,
            LazyRuneLoop.class,
            BitState.class)) {
      for (Field field : type.getDeclaredFields()) {
        assertThat(field.getType())
            .as("%s.%s", type.getSimpleName(), field.getName())
            .isNotEqualTo(Inst.class)
            .isNotEqualTo(Inst[].class);
      }
    }
  }

  @Test
  void freezePacksAndUnpacksAllOpcodesAndBoundaryValues() throws Exception {
    Prog prog = new Prog();
    int maxOut = Prog.MAX_SIZE - 1;
    int[] ranges0 = {0, 0, 63, 64, 127, 127, 0x03B1, 0x03B3, 0x10FFFF, 0x10FFFF};
    int[] ranges1 = {'a', 'z'};
    int[] ranges2 = {'0', '9', 0x2000, 0x2001};

    int fail = prog.allocInst();
    prog.mutableInst(fail).initFail();
    prog.mutableInst(fail).last = true;

    int alt = prog.allocInst();
    prog.mutableInst(alt).initAlt(maxOut, Integer.MIN_VALUE);

    int altMatch = prog.allocInst();
    prog.mutableInst(altMatch).op = InstOp.ALT_MATCH;
    prog.mutableInst(altMatch).opCode = InstOp.OP_ALT_MATCH;
    prog.mutableInst(altMatch).out = 5;
    prog.mutableInst(altMatch).out1 = Integer.MAX_VALUE;
    prog.mutableInst(altMatch).last = true;

    int singleChar = prog.allocInst();
    prog.mutableInst(singleChar).initCharRange('a', 'a', true, 123);

    int singleSupp = prog.allocInst();
    prog.mutableInst(singleSupp).initCharRange(0x10FFFF, 0x10FFFF, false, 0);

    int multiRange = prog.allocInst();
    prog.mutableInst(multiRange).initCharRange('A', 'C', true, 77);

    int multiRange2 = prog.allocInst();
    prog.mutableInst(multiRange2).initCharRange(0, 0x10FFFF, false, 88);

    int capture = prog.allocInst();
    prog.mutableInst(capture).initCapture(9, 10);

    int empty = prog.allocInst();
    prog.mutableInst(empty)
        .initEmptyWidth(
            EmptyOp.WORD_BOUNDARY | EmptyOp.BEGIN_LINE | EmptyOp.GRAPHEME_CLUSTER_BOUNDARY, 11);

    int prevEnd = prog.allocInst();
    prog.mutableInst(prevEnd).initPreviousMatchEnd(12);

    int match = prog.allocInst();
    prog.mutableInst(match).initMatch(0x76543210);

    int nop = prog.allocInst();
    prog.mutableInst(nop).initNop(13);

    int loopEnter = prog.allocInst();
    prog.mutableInst(loopEnter).initLoopEnter(4, 14);

    int progressGreedy = prog.allocInst();
    prog.mutableInst(progressGreedy).initProgressCheck(4, 15, 0x123456, false);

    int progressLazy = prog.allocInst();
    prog.mutableInst(progressLazy).initProgressCheck(7, 16, 17, true);
    prog.mutableInst(progressLazy).last = true;

    int grapheme = prog.allocInst();
    prog.mutableInst(grapheme).initGraphemeCluster(18);

    int cc0 = prog.allocInst();
    prog.mutableInst(cc0).initCharClass(19, ranges0);
    int cc1 = prog.allocInst();
    prog.mutableInst(cc1).initCharClass(20, ranges1);
    int cc2 = prog.allocInst();
    prog.mutableInst(cc2).initCharClass(21, ranges2);

    prog.setStart(singleChar);
    prog.setStartUnanchored(alt);
    String beforeDump = prog.dump();
    prog.freeze();

    assertThat(prog.dump()).isEqualTo(beforeDump);
    assertThat(prog.op(fail)).isEqualTo(InstOp.FAIL);
    assertThat(prog.isLast(fail)).isTrue();
    assertThat(prog.out(alt)).isEqualTo(maxOut);
    assertThat(prog.out1(alt)).isEqualTo(Integer.MIN_VALUE);
    assertThat(prog.isLast(alt)).isFalse();
    assertThat(prog.op(altMatch)).isEqualTo(InstOp.ALT_MATCH);
    assertThat(prog.out(altMatch)).isEqualTo(5);
    assertThat(prog.out1(altMatch)).isEqualTo(Integer.MAX_VALUE);
    assertThat(prog.isLast(altMatch)).isTrue();

    assertThat(prog.charRangeLo(singleChar)).isEqualTo('a');
    assertThat(prog.charRangeHi(singleChar)).isEqualTo('a');
    assertThat(prog.foldCase(singleChar)).isTrue();
    assertThat(prog.matchesChar(singleChar, 'a')).isTrue();
    assertThat(prog.matchesChar(singleChar, 'A')).isTrue();
    assertThat(prog.matchesChar(singleChar, 'b')).isFalse();
    assertThat(prog.matchesConsumer(singleChar, 'A')).isTrue();

    assertThat(prog.charRangeLo(singleSupp)).isEqualTo(0x10FFFF);
    assertThat(prog.charRangeHi(singleSupp)).isEqualTo(0x10FFFF);
    assertThat(prog.matchesChar(singleSupp, 0x10FFFF)).isTrue();
    assertThat(prog.matchesChar(singleSupp, 0x10FFFE)).isFalse();

    assertThat(prog.charRangeLo(multiRange)).isEqualTo('A');
    assertThat(prog.charRangeHi(multiRange)).isEqualTo('C');
    assertThat(prog.matchesChar(multiRange, 'b')).isTrue();
    assertThat(prog.matchesChar(multiRange, 'd')).isFalse();
    assertThat(prog.charRangeLo(multiRange2)).isZero();
    assertThat(prog.charRangeHi(multiRange2)).isEqualTo(0x10FFFF);
    assertThat(prog.matchesChar(multiRange2, 0x1F600)).isTrue();

    assertThat(prog.arg(capture)).isEqualTo(9);
    assertThat(prog.out(capture)).isEqualTo(10);
    assertThat(prog.arg(match)).isEqualTo(0x76543210);
    assertThat(prog.out(nop)).isEqualTo(13);
    assertThat(prog.out(prevEnd)).isEqualTo(12);
    assertThat(prog.arg(loopEnter)).isEqualTo(4);
    assertThat(prog.out(loopEnter)).isEqualTo(14);
    assertThat(prog.op(grapheme)).isEqualTo(InstOp.GRAPHEME_CLUSTER);

    assertThat(prog.arg(progressGreedy)).isEqualTo(4);
    assertThat(prog.out(progressGreedy)).isEqualTo(15);
    assertThat(prog.out1(progressGreedy)).isEqualTo(0x123456);
    assertThat(prog.foldCase(progressGreedy)).isFalse();
    assertThat(prog.arg(progressLazy)).isEqualTo(7);
    assertThat(prog.out(progressLazy)).isEqualTo(16);
    assertThat(prog.out1(progressLazy)).isEqualTo(17);
    assertThat(prog.foldCase(progressLazy)).isTrue();
    assertThat(prog.isLast(progressLazy)).isTrue();

    assertThat(prog.charClassRanges(cc0)).isSameAs(ranges0);
    assertThat(prog.charClassRanges(cc1)).isSameAs(ranges1);
    assertThat(prog.charClassRanges(cc2)).isSameAs(ranges2);
    assertThat(prog.matchesCharClass(cc0, -1)).isFalse();
    assertThat(prog.matchesCharClass(cc0, 0)).isTrue();
    assertThat(prog.matchesCharClass(cc0, 1)).isFalse();
    assertThat(prog.matchesCharClass(cc0, 63)).isTrue();
    assertThat(prog.matchesCharClass(cc0, 64)).isTrue();
    assertThat(prog.matchesCharClass(cc0, 65)).isFalse();
    assertThat(prog.matchesCharClass(cc0, 127)).isTrue();
    assertThat(prog.matchesCharClass(cc0, 128)).isFalse();
    assertThat(prog.matchesCharClass(cc0, 0x03B2)).isTrue();
    assertThat(prog.matchesCharClass(cc0, 0x10FFFF)).isTrue();
    assertThat(prog.matchesConsumer(cc1, 'm')).isTrue();
    assertThat(prog.matchesConsumer(cc2, 0x2000)).isTrue();

    assertThat(prog.hasWordBoundary()).isTrue();
    assertThat(prog.hasTextAnchor()).isTrue();
    assertThat(prog.hasEmptyWidth()).isTrue();
    assertThat(prog.hasPreviousMatchEnd()).isTrue();
    assertThat(prog.hasGraphemeSemantics()).isTrue();
    assertThat(prog.hasGraphemeClusterInstruction()).isTrue();
    assertThat(prog.lineStartUnixLines()).isFalse();
    assertThat(prog.supportsScalarTailMemo()).isFalse();

    // Round-trip through the copy constructor preserves all packed fields and side tables.
    Prog roundTripped = new Prog(prog);
    roundTripped.freeze();
    assertThat(roundTripped.dump()).isEqualTo(beforeDump);
    assertThat(roundTripped.arg(progressLazy)).isEqualTo(7);
    assertThat(roundTripped.out1(progressLazy)).isEqualTo(17);
    assertThat(roundTripped.matchesCharClass(cc0, 64)).isTrue();

    // Side tables are omitted when no instruction requires them.
    Prog minimal = new Prog();
    int m0 = minimal.allocInst();
    int m1 = minimal.allocInst();
    minimal.mutableInst(m0).initCharRange('x', 'x', false, m1);
    minimal.mutableInst(m1).initMatch(0);
    minimal.freeze();
    for (String fieldName : List.of("extra", "classRanges", "classBitmaps")) {
      Field field = Prog.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      assertThat(field.get(minimal)).as(fieldName).isNull();
    }
    assertThat(minimal.lineStartUnixLines()).isTrue();
    assertThat(minimal.supportsScalarTailMemo()).isTrue();
  }

  @Test
  void freezeRejectsProgramsExceedingSizeOrOutLimit() {
    Prog tooBig = new Prog();
    tooBig.instructions = Collections.nCopies(Prog.MAX_SIZE + 1, new Inst());
    assertThatThrownBy(tooBig::freeze).isInstanceOf(IllegalStateException.class);

    Prog outTooLarge = new Prog();
    outTooLarge.mutableInst(outTooLarge.allocInst()).initNop(Prog.MAX_SIZE);
    assertThatThrownBy(outTooLarge::freeze).isInstanceOf(IllegalStateException.class);
    assertThat(outTooLarge.instructions).isNotNull();

    Prog negativeOut = new Prog();
    negativeOut.mutableInst(negativeOut.allocInst()).initNop(-1);
    assertThatThrownBy(negativeOut::freeze).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void freezeFusedMetadataFlagsAndSentinelsMatchIndividualInstructions() {
    Prog prevEnd = new Prog();
    prevEnd.mutableInst(prevEnd.allocInst()).initPreviousMatchEnd(0);
    prevEnd.freeze();
    assertThat(prevEnd.hasPreviousMatchEnd()).isTrue();
    assertThat(prevEnd.hasEmptyWidth()).isTrue();
    assertThat(prevEnd.hasTextAnchor()).isFalse();
    assertThat(prevEnd.supportsScalarTailMemo()).isTrue();
    assertThat(prevEnd.supportsFlatNfa()).isFalse();

    Prog unixBegin = new Prog();
    unixBegin.mutableInst(unixBegin.allocInst()).initEmptyWidth(EmptyOp.UNIX_BEGIN_LINE, 0);
    unixBegin.freeze();
    assertThat(unixBegin.hasTextAnchor()).isTrue();
    assertThat(unixBegin.hasWordBoundary()).isFalse();
    assertThat(unixBegin.lineStartUnixLines()).isTrue();
    assertThat(unixBegin.supportsScalarTailMemo()).isTrue();

    Prog explicitGrapheme = new Prog();
    explicitGrapheme
        .mutableInst(explicitGrapheme.allocInst())
        .initEmptyWidth(EmptyOp.EXPLICIT_GRAPHEME_CLUSTER_BOUNDARY, 0);
    explicitGrapheme.freeze();
    assertThat(explicitGrapheme.hasGraphemeSemantics()).isTrue();
    assertThat(explicitGrapheme.hasGraphemeClusterInstruction()).isFalse();
    assertThat(explicitGrapheme.supportsScalarTailMemo()).isFalse();

    Prog altMatch = new Prog();
    Inst am = altMatch.mutableInst(altMatch.allocInst());
    am.op = InstOp.ALT_MATCH;
    am.opCode = InstOp.OP_ALT_MATCH;
    altMatch.freeze();
    assertThat(altMatch.supportsScalarTailMemo()).isFalse();

    Prog loopEnter = new Prog();
    loopEnter.mutableInst(loopEnter.allocInst()).initLoopEnter(0, 0);
    loopEnter.freeze();
    assertThat(loopEnter.supportsScalarTailMemo()).isFalse();

    Prog progress = new Prog();
    progress.mutableInst(progress.allocInst()).initProgressCheck(0, 0, 0, false);
    progress.freeze();
    assertThat(progress.supportsScalarTailMemo()).isFalse();

    Prog emptyEnd = new Prog();
    emptyEnd.setAnchorEnd(true);
    emptyEnd.freeze();
    assertThat(emptyEnd.hasTextAnchor()).isTrue();

    Prog nullable = Pattern.compile("(a?)+").prog();
    int[] checks = nullable.captureProgressChecks();
    assertThat(checks).isNotNull().contains(-1);
    boolean hasProgressCheck =
        Arrays.stream(checks).anyMatch(id -> id >= 0 && nullable.op(id) == InstOp.PROGRESS_CHECK);
    assertThat(hasProgressCheck).isTrue();

    Prog greedy = Pattern.compile("a+").prog();
    int[] runes = greedy.greedyRunes();
    assertThat(runes).isNotNull().contains(-1);
    boolean hasGreedyRange =
        Arrays.stream(runes).anyMatch(id -> id >= 0 && greedy.op(id) == InstOp.CHAR_RANGE);
    assertThat(hasGreedyRange).isTrue();
  }
}

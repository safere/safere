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
      Prog compiled = Compiler.compile(source);
      int size = compiled.size();
      long frozenWork = WorkCounter.countProgramPreparationForTesting(compiled::flattenedCopy);
      assertThat(frozenWork).as("frozen copies=%d", copies).isBetween(1L, 8L * size);
      Prog mutable = new Prog(compiled);
      long mutableWork = WorkCounter.countProgramPreparationForTesting(mutable::flatten);
      assertThat(mutableWork).as("mutable copies=%d", copies).isBetween(1L, 8L * size);
    }
  }

  @Tag("work-counter")
  @Test
  void flatteningMultiPredDominatorChainScalesWithProgramSize() {
    // Chain of N diamonds where each diamond's shared tail is a non-root CHAR_CLASS reached from
    // two distinct ALT roots, forcing Pass 2 (markDominator) to run and promote every tail.
    for (int diamonds : List.of(50, 200, 500)) {
      Prog prog = new Prog();
      prog.mutableInst(prog.allocInst()).initFail();
      int[] entryIds = new int[diamonds + 1];
      for (int d = 0; d < diamonds; d++) {
        entryIds[d] = prog.allocInst(); // root: ALT(charA, altLeft)
        prog.allocInst(); // charA: CHAR_RANGE -> rootB
        prog.allocInst(); // altLeft: ALT(tail, nextEntry)
        prog.allocInst(); // rootB: ALT(tail, charX)
        prog.allocInst(); // tail (non-root): CHAR_CLASS -> nextEntry
        prog.allocInst(); // charX: CHAR_RANGE -> nextEntry
      }
      entryIds[diamonds] = prog.allocInst();
      prog.mutableInst(entryIds[diamonds]).initMatch(0);

      int[] ranges = {'0', '9', 'A', 'F'};
      for (int d = 0; d < diamonds; d++) {
        int base = entryIds[d];
        int next = entryIds[d + 1];
        prog.mutableInst(base).initAlt(base + 1, base + 2);
        prog.mutableInst(base + 1).initCharRange('a', 'a', false, base + 3);
        prog.mutableInst(base + 2).initAlt(base + 4, next);
        prog.mutableInst(base + 3).initAlt(base + 4, base + 5);
        prog.mutableInst(base + 4).initCharClass(next, ranges);
        prog.mutableInst(base + 5).initCharRange('x', 'x', false, next);
      }
      prog.setStart(entryIds[0]);
      prog.setStartUnanchored(entryIds[0]);
      prog.freeze();

      Prog[] flatHolder = new Prog[1];
      long work =
          WorkCounter.countProgramPreparationForTesting(() -> flatHolder[0] = prog.flattenedCopy());
      assertThat(countOp(flatHolder[0], InstOp.CHAR_CLASS)).isEqualTo(diamonds);
      assertThat(work).as("diamonds=%d", diamonds).isBetween(1L, 8L * prog.size());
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

  @Test
  void flattenedCopySharesImmutableSideTablesWhenAllEntriesSurvive() throws Exception {
    Prog original = Pattern.compile("([a-z]+)-([a-cm-o]+)-([a-cm-o]+)").prog();
    Prog flat = original.flattenedCopy();

    assertThat(progField(flat, "extra")).isNotNull().isSameAs(progField(original, "extra"));
    assertThat(progField(flat, "classRanges"))
        .isNotNull()
        .isSameAs(progField(original, "classRanges"));
    assertThat(progField(flat, "classBitmaps"))
        .isNotNull()
        .isSameAs(progField(original, "classBitmaps"));
    assertThat(flat.didFlatten()).isTrue();
    assertThat(original.didFlatten()).isFalse();
  }

  @Test
  void flattenedCopyCompactsAndOmitsDeadSideTables() throws Exception {
    int[] liveRanges = {'0', '9', 'a', 'f'};
    int[] deadRanges = {'g', 'z'};

    // Allocate dead multi-rune range and dead char class BEFORE the live ones so compaction must
    // rewrite non-zero source indices (extra 2 -> 0, class 1 -> 0).
    Prog partialBoth = new Prog();
    for (int i = 0; i < 6; i++) {
      partialBoth.allocInst();
    }
    partialBoth.mutableInst(0).initFail();
    partialBoth.mutableInst(1).initCharRange('A', 'Z', false, 5); // dead extra index 0
    partialBoth.mutableInst(2).initCharClass(5, deadRanges); // dead class index 0
    partialBoth.mutableInst(3).initCharRange('a', 'z', true, 4); // live extra index 2
    partialBoth.mutableInst(4).initCharClass(5, liveRanges); // live class index 1
    partialBoth.mutableInst(5).initMatch(0);
    partialBoth.setStart(3);
    partialBoth.setStartUnanchored(3);
    partialBoth.freeze();

    Prog flatBoth = partialBoth.flattenedCopy();
    int[] flatExtra = (int[]) progField(flatBoth, "extra");
    int[][] flatClassRanges = (int[][]) progField(flatBoth, "classRanges");
    long[] flatClassBitmaps = (long[]) progField(flatBoth, "classBitmaps");
    assertThat(flatExtra).hasSize(2).containsExactly('a', 'z');
    assertThat(flatClassRanges).hasDimensions(1, 4);
    assertThat(flatClassRanges[0]).isSameAs(liveRanges);
    assertThat(flatClassBitmaps).hasSize(2);
    assertThat(flatBoth.matchesChar(flatBoth.start(), 'M')).isTrue();
    assertThat(flatBoth.matchesChar(flatBoth.start(), '0')).isFalse();
    int classId = flatBoth.out(flatBoth.start());
    assertThat(flatBoth.matchesCharClass(classId, 'f')).isTrue();
    assertThat(flatBoth.matchesCharClass(classId, 'g')).isFalse();

    // Dead multi-rune range before live range: compacts extra (2 -> 0) while sharing class tables.
    Prog deadExtraOnly = new Prog();
    for (int i = 0; i < 5; i++) {
      deadExtraOnly.allocInst();
    }
    deadExtraOnly.mutableInst(0).initFail();
    deadExtraOnly.mutableInst(1).initCharRange('0', '9', false, 4); // dead extra index 0
    deadExtraOnly.mutableInst(2).initCharRange('a', 'z', false, 3); // live extra index 2
    deadExtraOnly.mutableInst(3).initCharClass(4, liveRanges); // live class index 0
    deadExtraOnly.mutableInst(4).initMatch(0);
    deadExtraOnly.setStart(2);
    deadExtraOnly.setStartUnanchored(2);
    deadExtraOnly.freeze();

    Prog flatDeadExtra = deadExtraOnly.flattenedCopy();
    assertThat((int[]) progField(flatDeadExtra, "extra")).hasSize(2).containsExactly('a', 'z');
    assertThat(progField(flatDeadExtra, "classRanges"))
        .isSameAs(progField(deadExtraOnly, "classRanges"));
    assertThat(progField(flatDeadExtra, "classBitmaps"))
        .isSameAs(progField(deadExtraOnly, "classBitmaps"));
    assertThat(flatDeadExtra.matchesChar(flatDeadExtra.start(), 'm')).isTrue();
    assertThat(flatDeadExtra.matchesChar(flatDeadExtra.start(), '5')).isFalse();
    assertThat(flatDeadExtra.matchesCharClass(flatDeadExtra.out(flatDeadExtra.start()), 'a'))
        .isTrue();

    // Dead char class before live class: shares extra while compacting class tables (1 -> 0).
    Prog deadClassOnly = new Prog();
    for (int i = 0; i < 5; i++) {
      deadClassOnly.allocInst();
    }
    deadClassOnly.mutableInst(0).initFail();
    deadClassOnly.mutableInst(1).initCharClass(4, deadRanges); // dead class index 0
    deadClassOnly.mutableInst(2).initCharRange('a', 'z', false, 3); // live extra index 0
    deadClassOnly.mutableInst(3).initCharClass(4, liveRanges); // live class index 1
    deadClassOnly.mutableInst(4).initMatch(0);
    deadClassOnly.setStart(2);
    deadClassOnly.setStartUnanchored(2);
    deadClassOnly.freeze();

    Prog flatDeadClass = deadClassOnly.flattenedCopy();
    assertThat(progField(flatDeadClass, "extra")).isSameAs(progField(deadClassOnly, "extra"));
    assertThat((int[][]) progField(flatDeadClass, "classRanges")).hasDimensions(1, 4);
    assertThat(((int[][]) progField(flatDeadClass, "classRanges"))[0]).isSameAs(liveRanges);
    assertThat(flatDeadClass.matchesChar(flatDeadClass.start(), 'm')).isTrue();
    assertThat(flatDeadClass.matchesCharClass(flatDeadClass.out(flatDeadClass.start()), '9'))
        .isTrue();
    assertThat(flatDeadClass.matchesCharClass(flatDeadClass.out(flatDeadClass.start()), 'g'))
        .isFalse();

    // All side-table entries dead: side tables become null.
    Prog allDead = new Prog();
    for (int i = 0; i < 5; i++) {
      allDead.allocInst();
    }
    allDead.mutableInst(0).initFail();
    allDead.mutableInst(1).initCharRange('x', 'x', false, 2);
    allDead.mutableInst(2).initMatch(0);
    allDead.mutableInst(3).initCharRange('A', 'Z', false, 2);
    allDead.mutableInst(4).initCharClass(2, deadRanges);
    allDead.setStart(1);
    allDead.setStartUnanchored(1);
    allDead.freeze();

    Prog flatAllDead = allDead.flattenedCopy();
    assertThat(progField(flatAllDead, "extra")).isNull();
    assertThat(progField(flatAllDead, "classRanges")).isNull();
    assertThat(progField(flatAllDead, "classBitmaps")).isNull();
    assertThat(flatAllDead.matchesChar(flatAllDead.start(), 'x')).isTrue();
  }

  @Test
  void flattenedCopyRemapsProgressCheckWithoutMutatingSourceExtra() throws Exception {
    // Non-greedy PROGRESS_CHECK with a dead multi-rune range before it (srcIdx != dstExtra) plus
    // a live multi-rune range, asserting exact remapped targets, register, and greediness flag.
    Prog synthetic = new Prog();
    for (int i = 0; i < 6; i++) {
      synthetic.allocInst();
    }
    synthetic.mutableInst(0).initFail();
    synthetic.mutableInst(1).initCharRange('A', 'Z', false, 5); // dead extra index 0
    synthetic.mutableInst(2).initProgressCheck(3, 3, 4, /* nonGreedy= */ true); // extra index 2
    synthetic.mutableInst(3).initCharRange('a', 'z', false, 2); // body, extra index 4
    synthetic.mutableInst(4).initCharRange('0', '0', false, 5); // exit
    synthetic.mutableInst(5).initMatch(9);
    synthetic.setStart(2);
    synthetic.setStartUnanchored(2);
    synthetic.setNumLoopRegs(4);
    synthetic.freeze();

    int[] origExtra = ((int[]) progField(synthetic, "extra")).clone();
    Prog flat = synthetic.flattenedCopy();
    assertThat(progField(flat, "extra")).isNotNull().isNotSameAs(progField(synthetic, "extra"));
    assertThat((int[]) progField(synthetic, "extra")).containsExactly(origExtra);
    assertThat((int[]) progField(flat, "extra")).hasSize(4);
    assertThat(flat.supportsScalarTailMemo()).isFalse();
    assertThat(flat.numLoopRegs()).isEqualTo(4);

    int pc = flat.start();
    assertThat(flat.op(pc)).isEqualTo(InstOp.PROGRESS_CHECK);
    assertThat(flat.arg(pc)).isEqualTo(3);
    assertThat(flat.foldCase(pc)).isTrue();
    int body = flat.out(pc);
    int exit = flat.out1(pc);
    assertThat(flat.op(body)).isEqualTo(InstOp.CHAR_RANGE);
    assertThat(flat.charRangeLo(body)).isEqualTo('a');
    assertThat(flat.charRangeHi(body)).isEqualTo('z');
    assertThat(flat.out(body)).isEqualTo(pc);
    assertThat(flat.op(exit)).isEqualTo(InstOp.CHAR_RANGE);
    assertThat(flat.charRangeLo(exit)).isEqualTo('0');
    assertThat(flat.charRangeHi(exit)).isEqualTo('0');
    assertThat(flat.op(flat.out(exit))).isEqualTo(InstOp.MATCH);
    assertThat(flat.arg(flat.out(exit))).isEqualTo(9);

    // Dead PROGRESS_CHECK alongside a live multi-rune range compacts extra and restores tail memo.
    Prog deadPc = new Prog();
    for (int i = 0; i < 4; i++) {
      deadPc.allocInst();
    }
    deadPc.mutableInst(0).initFail();
    deadPc.mutableInst(1).initProgressCheck(0, 2, 3, false); // dead extra index 0
    deadPc.mutableInst(2).initCharRange('a', 'z', false, 3); // live extra index 2
    deadPc.mutableInst(3).initMatch(0);
    deadPc.setStart(2);
    deadPc.setStartUnanchored(2);
    deadPc.freeze();

    assertThat(deadPc.supportsScalarTailMemo()).isFalse();
    Prog flatDeadPc = deadPc.flattenedCopy();
    assertThat((int[]) progField(flatDeadPc, "extra")).hasSize(2).containsExactly('a', 'z');
    assertThat(flatDeadPc.supportsScalarTailMemo()).isTrue();
    assertThat(flatDeadPc.matchesChar(flatDeadPc.start(), 'm')).isTrue();
  }

  @Test
  void flattenedCopyHandlesDominatorPromotionAcrossAltNopAndDisconnectedStart() {
    int[] classRanges = {'0', '9', 'A', 'F'};

    // 1. Two ALTs reaching a shared non-root ALT tail from distinct roots.
    Prog altMerge = new Prog();
    for (int i = 0; i < 9; i++) {
      altMerge.allocInst();
    }
    altMerge.mutableInst(0).initFail();
    altMerge.mutableInst(1).initAlt(2, 3);
    altMerge.mutableInst(2).initCharRange('a', 'a', false, 4); // marks 4 as a root
    altMerge.mutableInst(3).initAlt(5, 8);
    altMerge.mutableInst(4).initAlt(5, 6);
    altMerge.mutableInst(5).initAlt(6, 7); // shared non-root tail: must be promoted once
    altMerge.mutableInst(6).initCharRange('x', 'z', false, 8);
    altMerge.mutableInst(7).initCharClass(8, classRanges);
    altMerge.mutableInst(8).initMatch(0);
    altMerge.setStart(1);
    altMerge.setStartUnanchored(1);
    altMerge.freeze();

    Prog flatAltMerge = altMerge.flattenedCopy();
    assertThat(countOp(flatAltMerge, InstOp.CHAR_CLASS)).isEqualTo(1);
    assertThat(countOp(flatAltMerge, InstOp.NOP)).isGreaterThanOrEqualTo(2);
    assertThat(flatAltMerge.isLast(flatAltMerge.size() - 1)).isTrue();

    // 2. NOP + ALT merging on a shared non-root CHAR_CLASS (only multi-pred node), tested in both
    // DFS visit orders: NOP-before-ALT and ALT-before-NOP (exercising both recordNopPred branches).
    for (boolean altFirst : List.of(false, true)) {
      Prog nopAlt = new Prog();
      for (int i = 0; i < 7; i++) {
        nopAlt.allocInst();
      }
      nopAlt.mutableInst(0).initFail();
      if (altFirst) {
        nopAlt.mutableInst(1).initAlt(3, 2); // visits ALT 3 -> 5 before 2 -> 4 (NOP) -> 5
      } else {
        nopAlt.mutableInst(1).initAlt(2, 3); // visits 2 -> 4 (NOP) -> 5 before ALT 3 -> 5
      }
      nopAlt.mutableInst(2).initCharRange('a', 'a', false, 4); // marks 4 as a root
      nopAlt.mutableInst(3).initAlt(5, 6); // ALT pred on 5
      nopAlt.mutableInst(4).initNop(5); // NOP pred on 5
      nopAlt.mutableInst(5).initCharClass(6, classRanges); // sole multi-pred node
      nopAlt.mutableInst(6).initMatch(0);
      nopAlt.setStart(1);
      nopAlt.setStartUnanchored(1);
      nopAlt.freeze();

      Prog flatNopAlt = nopAlt.flattenedCopy();
      // If recordNopPred failed to promote 5, the CHAR_CLASS would be emitted twice.
      // Expected NOPs: root 1 -> root(5), root 1 -> root(6), and root 4 -> root(5).
      assertThat(countOp(flatNopAlt, InstOp.CHAR_CLASS)).as("altFirst=%s", altFirst).isEqualTo(1);
      assertThat(countOp(flatNopAlt, InstOp.NOP)).as("altFirst=%s", altFirst).isEqualTo(3);
    }

    // 3. Disconnected start reaching a node with a single ALT predecessor from startUnanchored.
    Prog disconnected = new Prog();
    for (int i = 0; i < 6; i++) {
      disconnected.allocInst();
    }
    disconnected.mutableInst(0).initFail();
    disconnected.mutableInst(1).initAlt(2, 3);
    disconnected.mutableInst(2).initCharRange('a', 'z', false, 5);
    disconnected.mutableInst(3).initCharClass(5, classRanges);
    disconnected.mutableInst(4).initNop(3);
    disconnected.mutableInst(5).initMatch(0);
    disconnected.setStartUnanchored(1);
    disconnected.setStart(4);
    disconnected.freeze();

    Prog flatDisconnected = disconnected.flattenedCopy();
    assertThat(countOp(flatDisconnected, InstOp.CHAR_CLASS)).isEqualTo(1);
    assertThat(countOp(flatDisconnected, InstOp.NOP)).isEqualTo(2);
    assertThat(flatDisconnected.op(flatDisconnected.start())).isEqualTo(InstOp.NOP);

    // 4. Non-FAIL at index 0 (unreachable NOP reaching a single-ALT-pred node, and reachable ALT).
    Prog nonFailZeroUnreachable = new Prog();
    for (int i = 0; i < 5; i++) {
      nonFailZeroUnreachable.allocInst();
    }
    nonFailZeroUnreachable.mutableInst(0).initNop(3); // root 0 unreachable from startUnanchored
    nonFailZeroUnreachable.mutableInst(1).initAlt(2, 3);
    nonFailZeroUnreachable.mutableInst(2).initCharRange('a', 'a', false, 4);
    nonFailZeroUnreachable.mutableInst(3).initCharClass(4, classRanges);
    nonFailZeroUnreachable.mutableInst(4).initMatch(0);
    nonFailZeroUnreachable.setStart(1);
    nonFailZeroUnreachable.setStartUnanchored(1);
    nonFailZeroUnreachable.freeze();

    Prog flatNonFailUnreach = nonFailZeroUnreachable.flattenedCopy();
    assertThat(countOp(flatNonFailUnreach, InstOp.CHAR_CLASS)).isEqualTo(1);
    assertThat(countOp(flatNonFailUnreach, InstOp.NOP)).isEqualTo(2);

    Prog nonFailZeroReachable = new Prog();
    for (int i = 0; i < 4; i++) {
      nonFailZeroReachable.allocInst();
    }
    nonFailZeroReachable.mutableInst(0).initAlt(1, 2); // from == 0 in firstPred
    nonFailZeroReachable.mutableInst(1).initCharRange('a', 'a', false, 3);
    nonFailZeroReachable.mutableInst(2).initCharRange('b', 'b', false, 3);
    nonFailZeroReachable.mutableInst(3).initMatch(0);
    nonFailZeroReachable.setStart(0);
    nonFailZeroReachable.setStartUnanchored(0);
    nonFailZeroReachable.freeze();

    Prog flatNonFailReach = nonFailZeroReachable.flattenedCopy();
    assertThat(countOp(flatNonFailReach, InstOp.CHAR_RANGE)).isEqualTo(2);

    // 5. Duplicate ALT edges (out == out1) and duplicated emission across NOP chains (shared and
    // compacted side tables).
    Prog dupAlt = new Prog();
    for (int i = 0; i < 4; i++) {
      dupAlt.allocInst();
    }
    dupAlt.mutableInst(0).initFail();
    dupAlt.mutableInst(1).initAlt(2, 2); // duplicate edge to same target
    dupAlt.mutableInst(2).initCharRange('a', 'a', false, 3);
    dupAlt.mutableInst(3).initMatch(0);
    dupAlt.setStart(1);
    dupAlt.setStartUnanchored(1);
    dupAlt.freeze();
    assertThat(countOp(dupAlt.flattenedCopy(), InstOp.CHAR_RANGE)).isEqualTo(1);

    for (boolean withDeadEntries : List.of(false, true)) {
      Prog dupNop = new Prog();
      for (int i = 0; i < (withDeadEntries ? 8 : 6); i++) {
        dupNop.allocInst();
      }
      dupNop.mutableInst(0).initFail();
      int offset = withDeadEntries ? 2 : 0;
      if (withDeadEntries) {
        dupNop.mutableInst(1).initCharRange('A', 'Z', false, offset + 5);
        dupNop.mutableInst(2).initCharClass(offset + 5, new int[] {'g', 'z'});
      }
      // Two distinct roots reach node (offset + 4) solely via NOPs (no ALT pred), so it is emitted
      // in both lists.
      dupNop.mutableInst(offset + 1).initCharRange('a', 'z', false, offset + 2);
      dupNop.mutableInst(offset + 2).initNop(offset + 4);
      dupNop.mutableInst(offset + 3).initNop(offset + 4); // start (separate root)
      dupNop.mutableInst(offset + 4).initCharClass(offset + 5, classRanges);
      dupNop.mutableInst(offset + 5).initMatch(0);
      dupNop.setStartUnanchored(offset + 1);
      dupNop.setStart(offset + 3);
      dupNop.freeze();

      Prog flatDup = dupNop.flattenedCopy();
      assertThat(countOp(flatDup, InstOp.CHAR_CLASS))
          .as("withDeadEntries=%s", withDeadEntries)
          .isEqualTo(2);
      for (int i = 0; i < flatDup.size(); i++) {
        if (flatDup.op(i) == InstOp.CHAR_CLASS) {
          assertThat(flatDup.matchesCharClass(i, 'F')).isTrue();
          assertThat(flatDup.matchesCharClass(i, 'g')).isFalse();
        }
      }
    }
  }

  @Test
  void flattenedCopyRecomputesMetadataFlagsAndHandlesEdgePrograms() {
    // Dead grapheme branch is dropped on flatten, clearing grapheme flags.
    Prog deadGrapheme = Pattern.compile("(?:[a&&b]\\X)|[a-z]").prog();
    assertThat(deadGrapheme.hasGraphemeSemantics()).isTrue();
    assertThat(deadGrapheme.hasGraphemeClusterInstruction()).isTrue();
    assertThat(deadGrapheme.supportsScalarTailMemo()).isFalse();
    Prog flatGrapheme = deadGrapheme.flattenedCopy();
    assertThat(flatGrapheme.hasGraphemeSemantics()).isFalse();
    assertThat(flatGrapheme.hasGraphemeClusterInstruction()).isFalse();
    assertThat(flatGrapheme.supportsScalarTailMemo()).isTrue();

    // Live metadata flags are preserved across direct frozen flattening.
    Prog liveEmptyAndPrev = new Prog();
    for (int i = 0; i < 6; i++) {
      liveEmptyAndPrev.allocInst();
    }
    liveEmptyAndPrev.mutableInst(0).initFail();
    liveEmptyAndPrev
        .mutableInst(1)
        .initEmptyWidth(
            EmptyOp.WORD_BOUNDARY
                | EmptyOp.BEGIN_LINE
                | EmptyOp.BEGIN_TEXT
                | EmptyOp.GRAPHEME_CLUSTER_BOUNDARY,
            2);
    liveEmptyAndPrev.mutableInst(2).initPreviousMatchEnd(3);
    liveEmptyAndPrev.mutableInst(3).initGraphemeCluster(4);
    liveEmptyAndPrev.mutableInst(4).initLoopEnter(0, 5);
    liveEmptyAndPrev.mutableInst(5).initMatch(0);
    liveEmptyAndPrev.setStart(1);
    liveEmptyAndPrev.setStartUnanchored(1);
    liveEmptyAndPrev.freeze();

    Prog flatLive = liveEmptyAndPrev.flattenedCopy();
    assertThat(flatLive.hasWordBoundary()).isTrue();
    assertThat(flatLive.hasTextAnchor()).isTrue();
    assertThat(flatLive.hasEmptyWidth()).isTrue();
    assertThat(flatLive.hasPreviousMatchEnd()).isTrue();
    assertThat(flatLive.hasGraphemeSemantics()).isTrue();
    assertThat(flatLive.hasGraphemeClusterInstruction()).isTrue();
    assertThat(flatLive.lineStartUnixLines()).isFalse();
    assertThat(flatLive.supportsScalarTailMemo()).isFalse();

    // Live LOOP_ENTER alone (numLoopRegs == 0) still clears scalarTailMemoSupported on flatten.
    Prog liveLoopEnterOnly = new Prog();
    for (int i = 0; i < 3; i++) {
      liveLoopEnterOnly.allocInst();
    }
    liveLoopEnterOnly.mutableInst(0).initFail();
    liveLoopEnterOnly.mutableInst(1).initLoopEnter(0, 2);
    liveLoopEnterOnly.mutableInst(2).initMatch(0);
    liveLoopEnterOnly.setStart(1);
    liveLoopEnterOnly.setStartUnanchored(1);
    liveLoopEnterOnly.freeze();
    assertThat(liveLoopEnterOnly.flattenedCopy().supportsScalarTailMemo()).isFalse();

    // Dead multiline BEGIN_LINE / WORD_BOUNDARY / PREVIOUS_MATCH_END instructions dropped.
    Prog deadFlags = new Prog();
    for (int i = 0; i < 6; i++) {
      deadFlags.allocInst();
    }
    deadFlags.mutableInst(0).initFail();
    deadFlags.mutableInst(1).initCharRange('a', 'a', false, 2);
    deadFlags.mutableInst(2).initMatch(0);
    deadFlags
        .mutableInst(3)
        .initEmptyWidth(EmptyOp.BEGIN_LINE | EmptyOp.WORD_BOUNDARY | EmptyOp.BEGIN_TEXT, 2);
    deadFlags.mutableInst(4).initPreviousMatchEnd(2);
    deadFlags.mutableInst(5).initLoopEnter(0, 2);
    deadFlags.setStart(1);
    deadFlags.setStartUnanchored(1);
    deadFlags.freeze();

    assertThat(deadFlags.hasWordBoundary()).isTrue();
    assertThat(deadFlags.hasTextAnchor()).isTrue();
    assertThat(deadFlags.hasEmptyWidth()).isTrue();
    assertThat(deadFlags.hasPreviousMatchEnd()).isTrue();
    assertThat(deadFlags.lineStartUnixLines()).isFalse();
    assertThat(deadFlags.supportsScalarTailMemo()).isFalse();

    Prog flatDeadFlags = deadFlags.flattenedCopy();
    assertThat(flatDeadFlags.hasWordBoundary()).isFalse();
    assertThat(flatDeadFlags.hasTextAnchor()).isFalse();
    assertThat(flatDeadFlags.hasEmptyWidth()).isFalse();
    assertThat(flatDeadFlags.hasPreviousMatchEnd()).isFalse();
    assertThat(flatDeadFlags.lineStartUnixLines()).isTrue();
    assertThat(flatDeadFlags.supportsScalarTailMemo()).isTrue();

    // ALT_MATCH preserves flat-offset out/out1, clears scalarTailMemo, and resets stray last bits.
    Prog altMatch = new Prog();
    for (int i = 0; i < 4; i++) {
      altMatch.allocInst();
    }
    altMatch.mutableInst(0).initFail();
    altMatch.mutableInst(1).op = InstOp.ALT_MATCH;
    altMatch.mutableInst(1).opCode = InstOp.OP_ALT_MATCH;
    altMatch.mutableInst(1).out = 2;
    altMatch.mutableInst(1).out1 = 3;
    altMatch.mutableInst(2).initCharRange('a', 'a', false, 1);
    altMatch.mutableInst(2).last = true;
    altMatch.mutableInst(3).initMatch(5);
    altMatch.setStart(1);
    altMatch.setStartUnanchored(1);
    altMatch.freeze();

    Prog flatAltMatch = altMatch.flattenedCopy();
    assertThat(flatAltMatch.supportsScalarTailMemo()).isFalse();
    int amIdx = flatAltMatch.start();
    assertThat(flatAltMatch.op(amIdx)).isEqualTo(InstOp.ALT_MATCH);
    assertThat(flatAltMatch.out(amIdx)).isEqualTo(amIdx);
    assertThat(flatAltMatch.out1(amIdx)).isEqualTo(amIdx + 1);
    assertThat(flatAltMatch.isLast(amIdx + 1)).isFalse();
    assertThat(flatAltMatch.op(amIdx + 2)).isEqualTo(InstOp.MATCH);
    assertThat(flatAltMatch.arg(amIdx + 2)).isEqualTo(5);
    assertThat(flatAltMatch.isLast(amIdx + 2)).isTrue();

    // FAIL-only anchored program (start == startUnanchored == 0), plus asymmetric zero starts.
    Prog failOnly = new Prog();
    failOnly.mutableInst(failOnly.allocInst()).initFail();
    failOnly.setAnchorStart(true);
    failOnly.setStart(0);
    failOnly.setStartUnanchored(0);
    failOnly.freeze();

    Prog flatFail = failOnly.flattenedCopy();
    assertThat(flatFail.size()).isEqualTo(1);
    assertThat(flatFail.start()).isZero();
    assertThat(flatFail.startUnanchored()).isZero();
    assertThat(flatFail.op(0)).isEqualTo(InstOp.FAIL);
    assertThat(flatFail.isLast(0)).isTrue();
    assertThat(flatFail.hasTextAnchor()).isTrue();

    // startUnanchored == 0 && start != 0: start must still remap to the flat index.
    Prog zeroUnanchored = new Prog();
    for (int i = 0; i < 3; i++) {
      zeroUnanchored.allocInst();
    }
    zeroUnanchored.mutableInst(0).initFail();
    zeroUnanchored.mutableInst(1).initCharRange('a', 'a', false, 0); // dead
    zeroUnanchored.mutableInst(2).initMatch(7);
    zeroUnanchored.setStartUnanchored(0);
    zeroUnanchored.setStart(2);
    zeroUnanchored.freeze();

    Prog flatZeroUnanchored = zeroUnanchored.flattenedCopy();
    assertThat(flatZeroUnanchored.size()).isEqualTo(2);
    assertThat(flatZeroUnanchored.startUnanchored()).isZero();
    assertThat(flatZeroUnanchored.start()).isEqualTo(1);
    assertThat(flatZeroUnanchored.op(flatZeroUnanchored.start())).isEqualTo(InstOp.MATCH);
    assertThat(flatZeroUnanchored.arg(flatZeroUnanchored.start())).isEqualTo(7);

    // startUnanchored != 0 && start == 0: start stays 0 while startUnanchored remaps.
    Prog zeroStart = new Prog();
    for (int i = 0; i < 3; i++) {
      zeroStart.allocInst();
    }
    zeroStart.mutableInst(0).initFail();
    zeroStart.mutableInst(1).initCharRange('a', 'a', false, 2);
    zeroStart.mutableInst(2).initMatch(3);
    zeroStart.setStartUnanchored(1);
    zeroStart.setStart(0);
    zeroStart.freeze();

    Prog flatZeroStart = zeroStart.flattenedCopy();
    assertThat(flatZeroStart.start()).isZero();
    assertThat(flatZeroStart.op(flatZeroStart.startUnanchored())).isEqualTo(InstOp.CHAR_RANGE);

    // Unfrozen already-flattened Prog: flattenedCopy freezes without re-flattening, and flatten()
    // is idempotent on both unfrozen and frozen already-flattened programs.
    Prog unfrozenPreFlat = new Prog(Pattern.compile("ab|cd").prog());
    unfrozenPreFlat.flatten();
    String preFlatDump = unfrozenPreFlat.dump();
    unfrozenPreFlat.flatten();
    assertThat(unfrozenPreFlat.dump()).isEqualTo(preFlatDump);
    Prog frozenFromUnfrozenFlat = unfrozenPreFlat.flattenedCopy();
    assertThat(frozenFromUnfrozenFlat.didFlatten()).isTrue();
    assertThat(frozenFromUnfrozenFlat.instructions).isNull();
    assertThat(frozenFromUnfrozenFlat.dump()).isEqualTo(preFlatDump);
    frozenFromUnfrozenFlat.flatten(); // idempotent on frozen already-flattened Prog

    // Exception safety on mutable flatten() when out exceeds 24 bits: leaves source untouched.
    Prog invalidOut = new Prog();
    invalidOut.mutableInst(invalidOut.allocInst()).initFail();
    invalidOut.mutableInst(invalidOut.allocInst()).initNop(Prog.MAX_SIZE);
    invalidOut.setStart(1);
    invalidOut.setStartUnanchored(1);
    assertThatThrownBy(invalidOut::flatten).isInstanceOf(IllegalStateException.class);
    assertThat(invalidOut.didFlatten()).isFalse();
    assertThat(invalidOut.instructions).isNotNull();
    assertThat(invalidOut.size()).isEqualTo(2);
  }

  private static Object progField(Prog prog, String name) throws Exception {
    Field field = Prog.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(prog);
  }

  private static int countOp(Prog prog, InstOp op) {
    int count = 0;
    for (int i = 0; i < prog.size(); i++) {
      if (prog.op(i) == op) {
        count++;
      }
    }
    return count;
  }
}

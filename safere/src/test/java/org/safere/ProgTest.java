// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
      Inst[] greedy = prog.greedyRunes();
      LazyRuneLoop[] lazy = prog.lazyRuneLoops();
      assertThat(greedy).isNotEmpty();
      assertThat(lazy).isNotEmpty();
      for (int id = 0; id < prog.size(); id++) {
        if (greedy[id] != null) {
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
      Inst[] runes = prog.greedyRunes();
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
    assertThat(prog.inst(idx).op).isEqualTo(InstOp.MATCH);
    assertThat(prog.inst(idx).arg).isEqualTo(42);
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
    assertThat(prog.inst(i0).op).isEqualTo(InstOp.CHAR_RANGE);
    assertThat(prog.frozenInstructions()).hasSize(2);
    assertThat(prog.dump()).contains("char").contains("match");
    assertThat(prog.toString()).contains("size=2");
    assertThatThrownBy(prog::freeze).isInstanceOf(IllegalStateException.class);

    Prog empty = new Prog();
    empty.freeze();
    assertThat(empty.instructions).isNull();
    assertThat(empty.size()).isZero();
    assertThat(empty.frozenInstructions()).isEmpty();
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
    assertThat(original.inst(0).op).isEqualTo(InstOp.FAIL);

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
      Inst inst = original.inst(i);
      if (inst.op == InstOp.CHAR_CLASS) {
        if (expected == null) {
          expected = inst.ranges;
        } else {
          assertThat(inst.ranges).isSameAs(expected);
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
        Inst inst = derived.inst(i);
        if (inst.op == InstOp.CHAR_CLASS) {
          assertThat(inst.ranges).isSameAs(expected);
          seen++;
        }
      }
      assertThat(seen).isEqualTo(2);
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/** Package-private deterministic work accounting for performance regression tests. */
final class WorkCounter {
  private static final ThreadLocal<Counter> COUNTER = new ThreadLocal<>();

  private WorkCounter() {}

  private static final class Counter {
    private long units;
    private int peakNfaFrames;
    private long nfaCompactionSteps;
    private long programPreparationUnits;
    private long captureMaskEdges;
    private long forwardDfaSteps;
    private long generalForwardDfaSteps;
    private long reverseDfaSteps;
    private long innerLiteralProbes;
    private long startScanCalls;
    private long startSkippedUnits;
    private long quarantineCount;
    private int largestQuarantine;
    private long startRegisterRankLookups;
    private long startRegisterStackSlots;
    private long reverseInnerHits;
    private long reverseInnerResumes;
    private long reverseInnerUnits;
    private long dfaStateBuilds;
    private long dfaBuildUnits;
    private long dfaResets;
    private long dfaForcedResets;
    private long dfaRelaxedResets;
    private long dfaClearCells;

    /** Position-dependent uncached transitions routed through {@code Dfa.computeNextOrReset}. */
    private long dfaUncachedSteps;
  }

  /**
   * Deterministic DFA construction, cache-reset, and uncached-transition work in a task. {@code
   * dfaUncachedSteps} counts position-dependent transitions routed through {@code
   * Dfa.computeNextOrReset} (not cache misses that populate the transition table). {@code
   * totalWork()} sums general work units, forward DFA steps, unbounded reverse DFA steps, state
   * build units, and cleared flat-table cells (excluding {@code analyzeStateAcceleration} probe
   * passes).
   */
  record DfaWork(
      long units,
      long forwardDfaSteps,
      long reverseDfaSteps,
      long dfaStateBuilds,
      long dfaBuildUnits,
      long dfaResets,
      long dfaForcedResets,
      long dfaRelaxedResets,
      long dfaClearCells,
      long dfaUncachedSteps) {
    long totalWork() {
      return units + forwardDfaSteps + reverseDfaSteps + dfaBuildUnits + dfaClearCells;
    }
  }

  /**
   * Work of the reverse-inner searches in a task: literal hits processed, searches that handed over
   * to the ordinary path, and the input units the searches themselves read (literal scan, prefix
   * walk or reverse DFA, forward confirmation). {@code totalWork} is the task's whole work, units
   * plus forward DFA steps, as {@link #countWithForwardDfaStepsForTesting} reports it.
   */
  record ReverseInnerWork(long hits, long resumes, long units, long totalWork) {}

  record StartAccelerationWork(
      long calls, long skippedUnits, long quarantines, int largestQuarantine) {}

  /**
   * Deterministic counter snapshot for a single task, used for bound and charge checks. On
   * multibyte UTF-8 inputs, {@code Utf8InputScanner.decodeForward} and {@code decodeBackward} also
   * record into {@code units}, so {@link #total()} includes scanner decode work alongside DFA
   * steps.
   */
  record Breakdown(
      long units,
      long forwardDfaSteps,
      long reverseDfaSteps,
      long innerLiteralProbes,
      long startScanCalls,
      long startSkippedUnits,
      long reverseInnerUnits) {
    /** Returns the combined per-step work metric across general units and DFA steps. */
    long total() {
      return units + forwardDfaSteps + reverseDfaSteps;
    }
  }

  static long nfaCompactionStepsForTesting(Runnable task) {
    return count(task).nfaCompactionSteps;
  }

  // Charge both walking the forced exits and compressing the path.
  static void recordNfaCompactionStep() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.nfaCompactionSteps++;
      counter.units++;
    }
  }

  static int peakNfaFramesForTesting(Runnable task) {
    return count(task).peakNfaFrames;
  }

  static void recordNfaFrames(int frames) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.peakNfaFrames = Math.max(counter.peakNfaFrames, frames);
    }
  }

  static long countCaptureMaskEdgesForTesting(Runnable task) {
    return count(task).captureMaskEdges;
  }

  static void recordCaptureMaskEdge() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.captureMaskEdges++;
    }
  }

  static long countForTesting(Runnable task) {
    return count(task).units;
  }

  // Lazy program preparation can run during the first match. Keep it separate from engine work.
  static long countProgramPreparationForTesting(Runnable task) {
    return count(task).programPreparationUnits;
  }

  static void recordProgramPreparation(long units) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.programPreparationUnits += units;
    }
  }

  static long countWithForwardDfaStepsForTesting(Runnable task) {
    Counter counter = count(task);
    return counter.units + counter.forwardDfaSteps;
  }

  static Breakdown countAllForTesting(Runnable task) {
    Counter counter = count(task);
    return new Breakdown(
        counter.units,
        counter.forwardDfaSteps,
        counter.reverseDfaSteps,
        counter.innerLiteralProbes,
        counter.startScanCalls,
        counter.startSkippedUnits,
        counter.reverseInnerUnits);
  }

  static long countForwardDfaStepsForTesting(Runnable task) {
    return count(task).forwardDfaSteps;
  }

  static void recordForwardDfaStep() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.forwardDfaSteps++;
    }
  }

  static long countGeneralForwardDfaStepsForTesting(Runnable task) {
    return count(task).generalForwardDfaSteps;
  }

  static void recordGeneralForwardDfaStep() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.forwardDfaSteps++;
      counter.generalForwardDfaSteps++;
    }
  }

  static long countReverseDfaStepsForTesting(Runnable task) {
    return count(task).reverseDfaSteps;
  }

  static void recordReverseDfaStep() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.reverseDfaSteps++;
    }
  }

  static long countInnerLiteralProbesForTesting(Runnable task) {
    return count(task).innerLiteralProbes;
  }

  static void recordInnerLiteralProbe() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.innerLiteralProbes++;
    }
  }

  static StartAccelerationWork countStartAccelerationForTesting(Runnable task) {
    Counter counter = count(task);
    return new StartAccelerationWork(
        counter.startScanCalls,
        counter.startSkippedUnits,
        counter.quarantineCount,
        counter.largestQuarantine);
  }

  static long countStartRegisterRankLookupsForTesting(Runnable task) {
    return count(task).startRegisterRankLookups;
  }

  static void recordStartRegisterRankLookups(long lookups) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.startRegisterRankLookups += lookups;
    }
  }

  static long countStartRegisterStackSlotsForTesting(Runnable task) {
    return count(task).startRegisterStackSlots;
  }

  static void recordStartRegisterStackSlots(long slots) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.startRegisterStackSlots += slots;
    }
  }

  static ReverseInnerWork countReverseInnerForTesting(Runnable task) {
    Counter counter = count(task);
    return new ReverseInnerWork(
        counter.reverseInnerHits,
        counter.reverseInnerResumes,
        counter.reverseInnerUnits,
        counter.units + counter.forwardDfaSteps);
  }

  static void recordReverseInnerHit() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.reverseInnerHits++;
    }
  }

  static void recordReverseInnerResume() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.reverseInnerResumes++;
    }
  }

  static void recordReverseInnerUnits(long units) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.reverseInnerUnits += units;
    }
  }

  static DfaWork countDfaWorkForTesting(Runnable task) {
    Counter counter = count(task);
    return new DfaWork(
        counter.units,
        counter.forwardDfaSteps,
        counter.reverseDfaSteps,
        counter.dfaStateBuilds,
        counter.dfaBuildUnits,
        counter.dfaResets,
        counter.dfaForcedResets,
        counter.dfaRelaxedResets,
        counter.dfaClearCells,
        counter.dfaUncachedSteps);
  }

  static void recordDfaStateBuild(int frontierInsts) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.dfaStateBuilds++;
      counter.dfaBuildUnits += 64L + frontierInsts;
    }
  }

  static void recordDfaReset(long clearedCells) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.dfaResets++;
      counter.dfaClearCells += clearedCells;
    }
  }

  static void recordDfaForcedReset() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.dfaForcedResets++;
    }
  }

  static void recordDfaRelaxedReset() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.dfaRelaxedResets++;
    }
  }

  static void recordDfaUncachedStep() {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.dfaUncachedSteps++;
    }
  }

  private static Counter count(Runnable task) {
    if (!WorkCounterConfig.ENABLED) {
      throw new IllegalStateException("WorkCounter is disabled; run tests with -Pwork-counters");
    }
    Counter previous = COUNTER.get();
    Counter current = new Counter();
    COUNTER.set(current);
    try {
      task.run();
      return current;
    } finally {
      if (previous == null) {
        COUNTER.remove();
      } else {
        COUNTER.set(previous);
      }
    }
  }

  static void record() {
    record(1);
  }

  static void record(long units) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.units += units;
    }
  }

  static void recordStartScan(int skippedUnits) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.startScanCalls++;
      counter.startSkippedUnits += skippedUnits;
    }
  }

  static void recordStartQuarantine(int window) {
    Counter counter = COUNTER.get();
    if (counter != null) {
      counter.quarantineCount++;
      counter.largestQuarantine = Math.max(counter.largestQuarantine, window);
    }
  }
}

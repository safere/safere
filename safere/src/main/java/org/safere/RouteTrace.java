// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;

/**
 * Package-private deterministic routing-stage trace for parity tests under {@code -Pwork-counters}.
 *
 * <p>All call sites are guarded by {@code if (WorkCounterConfig.ENABLED)}, so javac strips every
 * hook from standard production builds without altering bytecode or constant pools.
 */
final class RouteTrace {
  private static final ThreadLocal<Trace> ACTIVE = new ThreadLocal<>();

  private RouteTrace() {}

  private static final class Trace {
    private int firedMask;
    private final byte[] firstOrder = new byte[RouteStage.COUNT];
    private int firstCount;
    private int subRejectDepth;

    private void record(int stageBit) {
      if ((firedMask & stageBit) == 0) {
        firedMask |= stageBit;
        firstOrder[firstCount++] = (byte) Integer.numberOfTrailingZeros(stageBit);
      }
    }

    private Snapshot snapshot() {
      return new Snapshot(firedMask, Arrays.copyOf(firstOrder, firstCount));
    }
  }

  /** Immutable snapshot of the stages entered during one traced task, in first-entry order. */
  static final class Snapshot {
    private final int firedMask;
    private final byte[] firstOrder;

    private Snapshot(int firedMask, byte[] firstOrder) {
      this.firedMask = firedMask;
      this.firstOrder = firstOrder;
    }

    int firedMask() {
      return firedMask;
    }

    boolean fired(int stageBit) {
      return (firedMask & stageBit) != 0;
    }

    /**
     * Returns whether every stage shared by this trace and {@code reference} was first entered in
     * the same relative order.
     */
    boolean orderConsistentWith(Snapshot reference) {
      int common = firedMask & reference.firedMask;
      if (Integer.bitCount(common) < 2) {
        return true;
      }
      int refIndex = 0;
      for (byte id : firstOrder) {
        int bit = 1 << id;
        if ((common & bit) == 0) {
          continue;
        }
        while (refIndex < reference.firstOrder.length
            && (common & (1 << reference.firstOrder[refIndex])) == 0) {
          refIndex++;
        }
        if (refIndex >= reference.firstOrder.length || reference.firstOrder[refIndex] != id) {
          return false;
        }
        refIndex++;
      }
      return true;
    }

    String formatOrder() {
      StringBuilder sb = new StringBuilder("[");
      for (int i = 0; i < firstOrder.length; i++) {
        if (i > 0) {
          sb.append(", ");
        }
        sb.append(RouteStage.name(1 << firstOrder[i]));
      }
      return sb.append(']').toString();
    }

    @Override
    public String toString() {
      return formatOrder();
    }
  }

  static void enter(int stageBit) {
    Trace trace = ACTIVE.get();
    if (trace != null) {
      trace.record(stageBit);
    }
  }

  static void enterRejectFirst() {
    Trace trace = ACTIVE.get();
    if (trace != null && trace.subRejectDepth == 0) {
      trace.record(RouteStage.REJECT_FIRST);
    }
  }

  static void beginSubReject(int stageBit) {
    Trace trace = ACTIVE.get();
    if (trace != null) {
      if (stageBit != 0) {
        trace.record(stageBit);
      }
      trace.subRejectDepth++;
    }
  }

  static void endSubReject() {
    Trace trace = ACTIVE.get();
    if (trace != null && trace.subRejectDepth > 0) {
      trace.subRejectDepth--;
    }
  }

  static Snapshot captureForTesting(Runnable task) {
    if (!WorkCounterConfig.ENABLED) {
      throw new IllegalStateException("RouteTrace is disabled; run tests with -Pwork-counters");
    }
    Trace previous = ACTIVE.get();
    Trace current = new Trace();
    ACTIVE.set(current);
    try {
      task.run();
      return current.snapshot();
    } finally {
      if (previous == null) {
        ACTIVE.remove();
      } else {
        ACTIVE.set(previous);
      }
    }
  }
}

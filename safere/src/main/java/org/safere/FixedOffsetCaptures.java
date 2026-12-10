// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;

/**
 * Prog-level dataflow analysis that identifies inner capture bounds expressible as fixed offsets
 * from exact group-zero bounds.
 *
 * <p>When every accepting execution of a program must visit a unique, acyclic {@link
 * InstOp#CAPTURE} instruction for each user register at a fixed code-unit/byte distance from either
 * match start or match end, all capture registers can be derived arithmetically from exact
 * group-zero bounds without re-running a capture engine or reading the input.
 *
 * <p>Offsets are computed separately for UTF-16 code units and UTF-8 bytes because non-ASCII code
 * points, case folding, surrogates, and UTF-8 replacement decoding ({@code U+FFFD}) have different
 * widths across the two representations. Instances are immutable.
 */
final class FixedOffsetCaptures {

  static final FixedOffsetCaptures NONE = new FixedOffsetCaptures(null, 0, null, 0);

  /** Bounds graph-analysis memory and work on huge compiled programs. */
  private static final int MAX_INSTS = 1 << 14;

  /** Must-pass register bitmasks fit in a single {@code long} ({@code 2 * 32 == 64} bits). */
  private static final int MAX_CAPTURES = 32;

  /** Caps case-fold orbit enumeration for folded {@link InstOp#CHAR_RANGE} instructions. */
  private static final int FOLD_ENUM_LIMIT = 256;

  private static final int BOTTOM = -1;
  private static final int TOP = -2;

  private static final int REPLACEMENT_CHAR = 0xFFFD;

  /**
   * Package-private diagnostic reason for tests verifying which analysis step rejects a program.
   */
  enum RejectionReason {
    NONE,
    D0_PRECONDITION,
    D1_NO_MATCH,
    D2_CAPTURE_IN_CYCLE,
    D3_NON_UNIQUE_CAPTURE,
    D4_OPTIONAL_CAPTURE,
    D5_D6_NON_FIXED_OFFSET
  }

  // Per representation: null when not derivable; else length 2 * numCaptures.
  // Entry o for register r: o >= 0 means start + o; o < 0 means end - ~o.
  private final int[] utf16Offsets;
  private final int utf16MinSpan;
  private final int[] utf8Offsets;
  private final int utf8MinSpan;

  private FixedOffsetCaptures(
      int[] utf16Offsets, int utf16MinSpan, int[] utf8Offsets, int utf8MinSpan) {
    this.utf16Offsets = utf16Offsets;
    this.utf16MinSpan = utf16MinSpan;
    this.utf8Offsets = utf8Offsets;
    this.utf8MinSpan = utf8MinSpan;
  }

  /**
   * Derives every capture register from exact group-zero bounds {@code [start, end)} in the
   * selected representation's coordinates.
   *
   * @return {@code true} if all registers were written; {@code false} if this representation is not
   *     derivable or the span check fails (leaving {@code groups} unmodified)
   */
  boolean derive(boolean utf8, int start, int end, int[] groups) {
    int[] offsets = utf8 ? utf8Offsets : utf16Offsets;
    int minSpan = utf8 ? utf8MinSpan : utf16MinSpan;
    if (offsets == null
        || start < 0
        || end < start
        || end - start < minSpan
        || groups.length < offsets.length) {
      return false;
    }
    for (int r = 0; r < offsets.length; r++) {
      int o = offsets[r];
      groups[r] = o >= 0 ? start + o : end - ~o;
    }
    return true;
  }

  boolean derivable(boolean utf8) {
    return (utf8 ? utf8Offsets : utf16Offsets) != null;
  }

  boolean derivableInBoth() {
    return utf16Offsets != null && utf8Offsets != null;
  }

  boolean derivableInAny() {
    return utf16Offsets != null || utf8Offsets != null;
  }

  int[] offsetsForTest(boolean utf8) {
    int[] offsets = utf8 ? utf8Offsets : utf16Offsets;
    return offsets == null ? null : offsets.clone();
  }

  int minSpanForTest(boolean utf8) {
    return utf8 ? utf8MinSpan : utf16MinSpan;
  }

  static FixedOffsetCaptures analyze(Prog prog) {
    AnalysisResult result = analyzeInternal(prog);
    return result.captures;
  }

  /**
   * Computes the analysis step that rejects {@code prog} for the requested representation. Re-runs
   * the full analysis; intended for tests only.
   */
  static RejectionReason rejectionReasonForTest(Prog prog, boolean utf8) {
    AnalysisResult result = analyzeInternal(prog);
    return utf8 ? result.utf8Rejection : result.utf16Rejection;
  }

  private record AnalysisResult(
      FixedOffsetCaptures captures, RejectionReason utf16Rejection, RejectionReason utf8Rejection) {
    static AnalysisResult rejected(RejectionReason reason) {
      return new AnalysisResult(NONE, reason, reason);
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  private record Table(int[] offsets, int minSpan) {}

  private static AnalysisResult analyzeInternal(Prog prog) {
    // D0: preconditions.
    int numCaptures = prog.numCaptures();
    int n = prog.size();
    int start = prog.start();
    if (numCaptures <= 1
        || numCaptures > MAX_CAPTURES
        || n > MAX_INSTS
        || start <= 0
        || start >= n
        || prog.hasGraphemeSemantics()) {
      return AnalysisResult.rejected(RejectionReason.D0_PRECONDITION);
    }

    // D1: live set V = reachable from start intersected with co-reachable to MATCH.
    boolean[] reachable = new boolean[n];
    int[] queue = new int[n];
    int qHead = 0;
    int qTail = 0;
    reachable[start] = true;
    queue[qTail++] = start;
    int[] predCount = new int[n];
    while (qHead < qTail) {
      int u = queue[qHead++];
      Inst inst = prog.inst(u);
      int s0 = succ0(inst, n);
      int s1 = succ1(inst, n);
      if (s0 > 0) {
        predCount[s0]++;
        if (!reachable[s0]) {
          reachable[s0] = true;
          queue[qTail++] = s0;
        }
      }
      if (s1 > 0 && s1 != s0) {
        predCount[s1]++;
        if (!reachable[s1]) {
          reachable[s1] = true;
          queue[qTail++] = s1;
        }
      }
    }

    int[] predStart = new int[n + 1];
    for (int i = 0; i < n; i++) {
      predStart[i + 1] = predStart[i] + predCount[i];
    }
    int[] predEdges = new int[predStart[n]];
    int[] predCursor = Arrays.copyOf(predStart, n);
    for (int i = 1; i < n; i++) {
      if (!reachable[i]) {
        continue;
      }
      Inst inst = prog.inst(i);
      int s0 = succ0(inst, n);
      int s1 = succ1(inst, n);
      if (s0 > 0) {
        predEdges[predCursor[s0]++] = i;
      }
      if (s1 > 0 && s1 != s0) {
        predEdges[predCursor[s1]++] = i;
      }
    }

    boolean[] live = new boolean[n];
    qHead = 0;
    qTail = 0;
    for (int i = 1; i < n; i++) {
      if (reachable[i] && prog.inst(i).op == InstOp.MATCH) {
        live[i] = true;
        queue[qTail++] = i;
      }
    }
    if (qTail == 0) {
      return AnalysisResult.rejected(RejectionReason.D1_NO_MATCH);
    }
    while (qHead < qTail) {
      int v = queue[qHead++];
      for (int e = predStart[v]; e < predStart[v + 1]; e++) {
        int p = predEdges[e];
        if (!live[p]) {
          live[p] = true;
          queue[qTail++] = p;
        }
      }
    }
    if (!live[start]) {
      return AnalysisResult.rejected(RejectionReason.D1_NO_MATCH);
    }

    // D2: acyclic user captures (iterative Tarjan SCC over V).
    if (!hasOnlyAcyclicUserCaptures(prog, live, n)) {
      return AnalysisResult.rejected(RejectionReason.D2_CAPTURE_IN_CYCLE);
    }

    // D3: uniqueness — every user register r in [2, 2 * numCaptures) has exactly one live CAPTURE.
    int numRegs = 2 * numCaptures;
    int[] capInst = new int[numRegs];
    for (int i = 1; i < n; i++) {
      if (!live[i]) {
        continue;
      }
      Inst inst = prog.inst(i);
      if (inst.op == InstOp.CAPTURE && inst.arg >= 2) {
        int r = inst.arg;
        if (r >= numRegs || capInst[r] != 0) {
          return AnalysisResult.rejected(RejectionReason.D3_NON_UNIQUE_CAPTURE);
        }
        capInst[r] = i;
      }
    }
    for (int r = 2; r < numRegs; r++) {
      if (capInst[r] == 0) {
        return AnalysisResult.rejected(RejectionReason.D3_NON_UNIQUE_CAPTURE);
      }
    }

    // D4: participation (must-pass forward AND-dataflow over long masks).
    if (!allUserCapturesMustPass(prog, live, predStart, predEdges, start, n, numRegs)) {
      return AnalysisResult.rejected(RejectionReason.D4_OPTIONAL_CAPTURE);
    }

    // D5–D7: forward/backward fixed-offset tables per representation.
    Table utf16 =
        computeTable(prog, live, predStart, predEdges, start, n, numCaptures, capInst, false);
    Table utf8 =
        computeTable(prog, live, predStart, predEdges, start, n, numCaptures, capInst, true);
    if (utf16 == null && utf8 == null) {
      return AnalysisResult.rejected(RejectionReason.D5_D6_NON_FIXED_OFFSET);
    }
    FixedOffsetCaptures captures =
        new FixedOffsetCaptures(
            utf16 != null ? utf16.offsets : null,
            utf16 != null ? utf16.minSpan : 0,
            utf8 != null ? utf8.offsets : null,
            utf8 != null ? utf8.minSpan : 0);
    return new AnalysisResult(
        captures,
        utf16 != null ? RejectionReason.NONE : RejectionReason.D5_D6_NON_FIXED_OFFSET,
        utf8 != null ? RejectionReason.NONE : RejectionReason.D5_D6_NON_FIXED_OFFSET);
  }

  private static boolean hasOnlyAcyclicUserCaptures(Prog prog, boolean[] live, int n) {
    int[] index = new int[n];
    Arrays.fill(index, -1);
    int[] lowlink = new int[n];
    boolean[] onStack = new boolean[n];
    int[] tarjanStack = new int[n];
    int tarjanTop = 0;
    int[] dfsNode = new int[n];
    int[] dfsEdge = new int[n];
    int nextIndex = 0;

    for (int root = 1; root < n; root++) {
      if (!live[root] || index[root] != -1) {
        continue;
      }
      index[root] = nextIndex;
      lowlink[root] = nextIndex;
      nextIndex++;
      tarjanStack[tarjanTop++] = root;
      onStack[root] = true;
      dfsNode[0] = root;
      dfsEdge[0] = 0;
      int dfsTop = 1;

      while (dfsTop > 0) {
        int u = dfsNode[dfsTop - 1];
        int edgeIdx = dfsEdge[dfsTop - 1];
        if (edgeIdx < 2) {
          dfsEdge[dfsTop - 1] = edgeIdx + 1;
          Inst inst = prog.inst(u);
          int v = edgeIdx == 0 ? succ0(inst, n) : succ1(inst, n);
          if (v <= 0 || !live[v]) {
            continue;
          }
          if (v == u) {
            if (isUserCapture(inst)) {
              return false;
            }
            continue;
          }
          if (index[v] == -1) {
            index[v] = nextIndex;
            lowlink[v] = nextIndex;
            nextIndex++;
            tarjanStack[tarjanTop++] = v;
            onStack[v] = true;
            dfsNode[dfsTop] = v;
            dfsEdge[dfsTop] = 0;
            dfsTop++;
          } else if (onStack[v] && index[v] < lowlink[u]) {
            lowlink[u] = index[v];
          }
        } else {
          dfsTop--;
          if (dfsTop > 0) {
            int parent = dfsNode[dfsTop - 1];
            if (lowlink[u] < lowlink[parent]) {
              lowlink[parent] = lowlink[u];
            }
          }
          if (lowlink[u] == index[u]) {
            int sccSize = 0;
            boolean hasUserCapture = false;
            while (true) {
              int w = tarjanStack[--tarjanTop];
              onStack[w] = false;
              sccSize++;
              if (isUserCapture(prog.inst(w))) {
                hasUserCapture = true;
              }
              if (w == u) {
                break;
              }
            }
            if (sccSize > 1 && hasUserCapture) {
              return false;
            }
          }
        }
      }
    }
    return true;
  }

  private static boolean allUserCapturesMustPass(
      Prog prog, boolean[] live, int[] predStart, int[] predEdges, int start, int n, int numRegs) {
    long allUserRegs = (numRegs == 64 ? -1L : (1L << numRegs) - 1L) & ~3L;
    long[] inMask = new long[n];
    long[] outMask = new long[n];
    for (int i = 1; i < n; i++) {
      if (!live[i]) {
        continue;
      }
      if (i == start) {
        inMask[i] = 0L;
        outMask[i] = captureGenMask(prog.inst(i));
      } else {
        inMask[i] = allUserRegs;
        outMask[i] = allUserRegs;
      }
    }

    int[] queue = new int[n];
    boolean[] inQueue = new boolean[n];
    int qHead = 0;
    int qTail = 0;
    Inst startInst = prog.inst(start);
    int s0 = succ0(startInst, n);
    int s1 = succ1(startInst, n);
    if (s0 > 0 && live[s0] && s0 != start) {
      queue[qTail++] = s0;
      inQueue[s0] = true;
    }
    if (s1 > 0 && live[s1] && s1 != start && !inQueue[s1]) {
      queue[qTail++] = s1;
      inQueue[s1] = true;
    }

    while (qHead != qTail) {
      int u = queue[qHead++];
      if (qHead == n) {
        qHead = 0;
      }
      inQueue[u] = false;

      long nextIn = allUserRegs;
      for (int e = predStart[u]; e < predStart[u + 1]; e++) {
        int p = predEdges[e];
        if (live[p]) {
          nextIn &= outMask[p];
        }
      }
      if (nextIn != inMask[u]) {
        inMask[u] = nextIn;
        outMask[u] = nextIn | captureGenMask(prog.inst(u));
        Inst inst = prog.inst(u);
        int v0 = succ0(inst, n);
        int v1 = succ1(inst, n);
        if (v0 > 0 && live[v0] && v0 != start && !inQueue[v0]) {
          queue[qTail++] = v0;
          if (qTail == n) {
            qTail = 0;
          }
          inQueue[v0] = true;
        }
        if (v1 > 0 && live[v1] && v1 != start && !inQueue[v1]) {
          queue[qTail++] = v1;
          if (qTail == n) {
            qTail = 0;
          }
          inQueue[v1] = true;
        }
      }
    }

    for (int i = 1; i < n; i++) {
      if (live[i] && prog.inst(i).op == InstOp.MATCH) {
        if ((inMask[i] & allUserRegs) != allUserRegs) {
          return false;
        }
      }
    }
    return true;
  }

  private static Table computeTable(
      Prog prog,
      boolean[] live,
      int[] predStart,
      int[] predEdges,
      int start,
      int n,
      int numCaptures,
      int[] capInst,
      boolean utf8) {
    int[] widths = new int[n];
    for (int i = 1; i < n; i++) {
      if (live[i]) {
        widths[i] = instWidth(prog.inst(i), utf8);
      }
    }

    // D5: forward offset from match start.
    int[] off = new int[n];
    Arrays.fill(off, BOTTOM);
    int[] queue = new int[n];
    boolean[] inQueue = new boolean[n];
    int qHead = 0;
    int qTail = 0;
    off[start] = 0;
    queue[qTail++] = start;
    inQueue[start] = true;

    while (qHead != qTail) {
      int u = queue[qHead++];
      if (qHead == n) {
        qHead = 0;
      }
      inQueue[u] = false;
      int step = add(off[u], widths[u]);
      Inst inst = prog.inst(u);
      int v0 = succ0(inst, n);
      int v1 = succ1(inst, n);
      if (v0 > 0 && live[v0]) {
        int joined = join(off[v0], step);
        if (joined != off[v0]) {
          off[v0] = joined;
          if (!inQueue[v0]) {
            queue[qTail++] = v0;
            if (qTail == n) {
              qTail = 0;
            }
            inQueue[v0] = true;
          }
        }
      }
      if (v1 > 0 && v1 != v0 && live[v1]) {
        int joined = join(off[v1], step);
        if (joined != off[v1]) {
          off[v1] = joined;
          if (!inQueue[v1]) {
            queue[qTail++] = v1;
            if (qTail == n) {
              qTail = 0;
            }
            inQueue[v1] = true;
          }
        }
      }
    }

    // D6: backward width to MATCH.
    int[] toEnd = new int[n];
    Arrays.fill(toEnd, BOTTOM);
    Arrays.fill(inQueue, false);
    qHead = 0;
    qTail = 0;
    for (int i = 1; i < n; i++) {
      if (live[i] && prog.inst(i).op == InstOp.MATCH) {
        toEnd[i] = 0;
        queue[qTail++] = i;
        inQueue[i] = true;
      }
    }

    while (qHead != qTail) {
      int v = queue[qHead++];
      if (qHead == n) {
        qHead = 0;
      }
      inQueue[v] = false;
      for (int e = predStart[v]; e < predStart[v + 1]; e++) {
        int u = predEdges[e];
        if (!live[u]) {
          continue;
        }
        int step = add(toEnd[v], widths[u]);
        int joined = join(toEnd[u], step);
        if (joined != toEnd[u]) {
          toEnd[u] = joined;
          if (!inQueue[u]) {
            queue[qTail++] = u;
            if (qTail == n) {
              qTail = 0;
            }
            inQueue[u] = true;
          }
        }
      }
    }

    // D7: assemble offset table and minimum span.
    int numRegs = 2 * numCaptures;
    int[] offsets = new int[numRegs];
    offsets[0] = 0;
    offsets[1] = ~0;
    for (int r = 2; r < numRegs; r++) {
      int c = capInst[r];
      if (off[c] >= 0) {
        offsets[r] = off[c];
      } else if (toEnd[c] >= 0) {
        offsets[r] = ~toEnd[c];
      } else {
        return null;
      }
    }

    int minSpan = 0;
    for (int g = 1; g < numCaptures; g++) {
      int oStart = offsets[2 * g];
      int oEnd = offsets[2 * g + 1];
      if (oStart >= 0 && oEnd >= 0) {
        if (oStart > oEnd) {
          return null;
        }
        minSpan = Math.max(minSpan, oEnd);
      } else if (oStart < 0 && oEnd < 0) {
        int dStart = ~oStart;
        int dEnd = ~oEnd;
        if (dStart < dEnd) {
          return null;
        }
        minSpan = Math.max(minSpan, dStart);
      } else if (oStart >= 0) {
        long span = (long) oStart + ~oEnd;
        if (span > Integer.MAX_VALUE) {
          return null;
        }
        minSpan = Math.max(minSpan, (int) span);
      } else {
        // Start right-anchored with end left-anchored should not occur; fail closed.
        return null;
      }
    }
    return new Table(offsets, minSpan);
  }

  private static int instWidth(Inst inst, boolean utf8) {
    return switch (inst.op) {
      case CHAR_CLASS -> {
        int mask = 0;
        int[] ranges = inst.ranges;
        for (int i = 0; i < ranges.length; i += 2) {
          mask |= rangeWidthMask(ranges[i], ranges[i + 1], utf8);
          if ((mask & (mask - 1)) != 0) {
            yield TOP;
          }
        }
        yield singleWidthFromMask(mask);
      }
      case CHAR_RANGE -> {
        if (inst.foldCase && inst.hi - inst.lo > FOLD_ENUM_LIMIT) {
          yield TOP;
        }
        int mask = rangeWidthMask(inst.lo, inst.hi, utf8);
        if ((mask & (mask - 1)) != 0) {
          yield TOP;
        }
        if (inst.foldCase) {
          for (int r = inst.lo; r <= inst.hi; r++) {
            int folded = Inst.simpleFold(r);
            while (folded != r) {
              mask |= codePointWidthMask(folded, utf8);
              if ((mask & (mask - 1)) != 0) {
                yield TOP;
              }
              folded = Inst.simpleFold(folded);
            }
          }
        }
        yield singleWidthFromMask(mask);
      }
      case GRAPHEME_CLUSTER -> TOP;
      case ALT,
          ALT_MATCH,
          CAPTURE,
          EMPTY_WIDTH,
          MATCH,
          NOP,
          FAIL,
          PROGRESS_CHECK,
          LOOP_ENTER,
          PREVIOUS_MATCH_END ->
          0;
    };
  }

  /**
   * Returns a bitmask of possible encoded widths (bit {@code w} set for width {@code w}) for all
   * code points in {@code [lo, hi]} in the selected representation.
   */
  private static int rangeWidthMask(int lo, int hi, boolean utf8) {
    int clampedLo = Math.max(lo, 0);
    int clampedHi = Math.min(hi, Utils.MAX_RUNE);
    if (clampedLo > clampedHi) {
      return 0;
    }
    int mask = 0;
    if (!utf8) {
      if (clampedLo <= 0xFFFF) {
        mask |= 1 << 1;
      }
      if (clampedHi >= 0x10000) {
        mask |= 1 << 2;
      }
      return mask;
    }
    if (clampedLo <= 0x7F) {
      mask |= 1 << 1;
    }
    if (clampedLo <= 0x7FF && clampedHi >= 0x80) {
      mask |= 1 << 2;
    }
    // Surrogates [0xD800, 0xDFFF] never decode in UTF-8 and contribute no width.
    if ((clampedLo <= 0xD7FF && clampedHi >= 0x800)
        || (clampedLo <= 0xFFFF && clampedHi >= 0xE000)) {
      mask |= 1 << 3;
    }
    // Invalid or truncated UTF-8 bytes decode as U+FFFD with width 1, while valid U+FFFD is 3.
    if (clampedLo <= REPLACEMENT_CHAR && clampedHi >= REPLACEMENT_CHAR) {
      mask |= 1 << 1;
    }
    if (clampedHi >= 0x10000) {
      mask |= 1 << 4;
    }
    return mask;
  }

  private static int codePointWidthMask(int cp, boolean utf8) {
    return rangeWidthMask(cp, cp, utf8);
  }

  private static int singleWidthFromMask(int mask) {
    if (mask == 0 || (mask & (mask - 1)) != 0) {
      return TOP;
    }
    return Integer.numberOfTrailingZeros(mask);
  }

  private static int add(int acc, int delta) {
    if (acc == BOTTOM) {
      return BOTTOM;
    }
    if (acc == TOP || delta == TOP) {
      return TOP;
    }
    long sum = (long) acc + delta;
    return sum > Integer.MAX_VALUE ? TOP : (int) sum;
  }

  private static int join(int current, int incoming) {
    if (incoming == BOTTOM || current == incoming) {
      return current;
    }
    if (current == BOTTOM) {
      return incoming;
    }
    return TOP;
  }

  private static boolean isUserCapture(Inst inst) {
    return inst.op == InstOp.CAPTURE && inst.arg >= 2;
  }

  private static long captureGenMask(Inst inst) {
    return isUserCapture(inst) ? (1L << inst.arg) : 0L;
  }

  private static int succ0(Inst inst, int size) {
    return switch (inst.op) {
      case MATCH, FAIL -> 0;
      case ALT,
          ALT_MATCH,
          CHAR_RANGE,
          CAPTURE,
          EMPTY_WIDTH,
          NOP,
          CHAR_CLASS,
          GRAPHEME_CLUSTER,
          PROGRESS_CHECK,
          LOOP_ENTER,
          PREVIOUS_MATCH_END ->
          validTarget(inst.out, size);
    };
  }

  private static int succ1(Inst inst, int size) {
    return switch (inst.op) {
      case ALT, ALT_MATCH, PROGRESS_CHECK -> validTarget(inst.out1, size);
      case CHAR_RANGE,
          CAPTURE,
          EMPTY_WIDTH,
          MATCH,
          NOP,
          FAIL,
          CHAR_CLASS,
          GRAPHEME_CLUSTER,
          LOOP_ENTER,
          PREVIOUS_MATCH_END ->
          0;
    };
  }

  private static int validTarget(int id, int size) {
    return id > 0 && id < size ? id : 0;
  }
}

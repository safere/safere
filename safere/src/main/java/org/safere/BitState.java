// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;

/**
 * Bit-state backtracking execution engine. Uses explicit stack-based backtracking with a visited
 * bitmap to guarantee O(|prog| &times; |text|) time complexity, preventing exponential blowup.
 *
 * <p>The visited bitmap tracks which (instruction, position) pairs have been explored. If a pair
 * has already been visited, it is skipped — this ensures each pair is processed at most once.
 *
 * <p>BitState is faster than the general NFA (Pike VM) for small-to-medium texts because it avoids
 * per-step thread queue management. It is used when:
 *
 * <ul>
 *   <li>The pattern is not one-pass (or requires unanchored matching).
 *   <li>The text is small enough that the visited bitmap fits in memory.
 *   <li>Submatch (capture group) information is needed.
 * </ul>
 *
 * <p>This is a port of RE2's {@code bitstate.cc}, adapted for Java's Unicode code point model.
 */
final class BitState {

  /** Default speculative consumption window when no later DFA end hint is available. */
  static final int SPECULATIVE_WINDOW_SIZE = 256;

  /** Maximum consumption window for a speculative search sized by a forward DFA hint. */
  static final int MAX_HINTED_WINDOW_SIZE = 2_048;

  /** Maximum bitmap size in bits. Limits the product of prog size × text length. */
  private static final int MAX_BITMAP_BITS = 256 * 1024;

  /** Maximum BitState jobs to run per instruction/position slot before falling back to NFA. */
  private static final int MAX_WORK_PER_SLOT = 8;

  /**
   * Step count at which multi-start searches begin recording non-cycle ALTs for cross-start
   * pruning. Short searches that finish before this bound skip bitmap maintenance entirely, while
   * long failing runs activate pruning within the first start and stay linear overall.
   */
  private static final long PRUNE_ACTIVATION_STEPS = 64L;

  /**
   * Returns the maximum text length (in chars) for which BitState can be used with the given
   * program, or -1 if the program is too large for BitState.
   */
  static int maxTextSize(Prog prog) {
    int instCount = prog.size();
    if (instCount == 0) {
      return -1;
    }
    return MAX_BITMAP_BITS / instCount - 1;
  }

  /**
   * Searches for a match using bit-state backtracking, starting from position 0.
   *
   * @param prog the compiled program
   * @param text the input text
   * @param anchored if true, match must start at position 0
   * @param longest if true, find the longest match; otherwise find the first (greedy) match
   * @param endMatch if true, match must extend to end of text
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match
   */
  static int[] search(
      Prog prog, String text, boolean anchored, boolean longest, boolean endMatch, int nsubmatch) {
    return search(prog, text, 0, text.length(), anchored, longest, endMatch, nsubmatch);
  }

  /**
   * Searches for a match using bit-state backtracking, starting from the specified position.
   *
   * @param prog the compiled program
   * @param text the full input text
   * @param startPos the char index in {@code text} at which to begin searching
   * @param anchored if true, match must start at {@code startPos}
   * @param longest if true, find the longest match; otherwise find the first (greedy) match
   * @param endMatch if true, match must extend to end of text
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match. Positions are char
   *     indices into the full text.
   */
  static int[] search(
      Prog prog,
      String text,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch) {
    return search(prog, text, startPos, text.length(), anchored, longest, endMatch, nsubmatch);
  }

  /**
   * Searches for a match using bit-state backtracking, with bounded search range.
   *
   * @param prog the compiled program
   * @param text the full input text
   * @param startPos the char index in {@code text} at which to begin searching
   * @param searchLimit upper bound on where to try start positions; only positions up to this index
   *     are tried. The inner search may still match characters beyond this position. Use {@code
   *     text.length()} for unbounded search.
   * @param anchored if true, match must start at {@code startPos}
   * @param longest if true, find the longest match; otherwise find the first (greedy) match
   * @param endMatch if true, match must extend to end of text
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match. Positions are char
   *     indices into the full text.
   */
  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch) {
    return search(null, prog, text, startPos, searchLimit, anchored, longest, endMatch, nsubmatch);
  }

  /**
   * Searches using bit-state backtracking, optionally reusing a cached instance to avoid
   * allocations. If {@code cached} is non-null and its arrays are large enough for the current
   * text, it is reset and reused; otherwise a new instance is created.
   *
   * @param cached a previously created BitState to reuse, or null
   * @param prog the compiled program
   * @param text the full input text
   * @param startPos the char index at which to begin searching
   * @param searchLimit upper bound on start positions to try
   * @param anchored if true, match must start at {@code startPos}
   * @param longest if true, find the longest match
   * @param endMatch if true, match must extend to end of text
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match
   */
  static int[] search(
      BitState cached,
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch) {
    return search(
        cached, prog, text, startPos, searchLimit, anchored, longest, endMatch, nsubmatch, null);
  }

  /**
   * Searches using bit-state backtracking, writing successful captures into {@code resultBuffer}
   * when it is large enough. This keeps the mutable backtracking capture registers separate from
   * the returned result while allowing tight find loops to avoid one result-array allocation per
   * match.
   */
  static int[] search(
      BitState cached,
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch,
      int[] resultBuffer) {
    return search(
        cached,
        prog,
        new StringInputScanner(text),
        startPos,
        searchLimit,
        anchored,
        longest,
        endMatch,
        nsubmatch,
        resultBuffer);
  }

  static int[] search(
      BitState cached,
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch,
      int[] resultBuffer) {
    int textLen = text.length();
    int maxLen = maxTextSize(prog);
    if (maxLen < 0 || textLen > maxLen) {
      return null; // text too large for BitState
    }

    if (prog.anchorStart()) {
      anchored = true;
    }
    if (prog.anchorEnd()) {
      endMatch = true;
    }

    int ncap = 2 * Math.max(nsubmatch, 1);
    BitState bs = getOrCreate(cached, prog, text, startPos, textLen, ncap, longest, endMatch);

    return bs.doSearch(startPos, searchLimit, anchored, resultBuffer);
  }

  /**
   * Returns a BitState instance suitable for the given parameters, either by resetting {@code
   * cached} (if compatible) or by creating a new one.
   */
  static BitState getOrCreate(
      BitState cached,
      Prog prog,
      String text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch) {
    return getOrCreate(
        cached, prog, new StringInputScanner(text), startPos, endPos, ncap, longest, endMatch);
  }

  /**
   * Returns a BitState instance suitable for the given parameters, either by resetting {@code
   * cached} (if compatible) or by creating a new one.
   */
  static BitState getOrCreate(
      BitState cached,
      Prog prog,
      InputScanner text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch) {
    return getOrCreate(
        cached,
        prog,
        text,
        startPos,
        endPos,
        ncap,
        longest,
        endMatch,
        defaultPreviousMatchEnd(prog));
  }

  static BitState getOrCreate(
      BitState cached,
      Prog prog,
      InputScanner text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch,
      int previousMatchEnd) {
    if (cached != null && cached.canReuse(prog, text, startPos, endPos)) {
      cached.reset(text, startPos, endPos, ncap, longest, endMatch, previousMatchEnd);
      return cached;
    }
    return new BitState(
        prog,
        text,
        startPos,
        endPos,
        ncap,
        longest,
        endMatch,
        prog.greedyRunes(),
        previousMatchEnd);
  }

  private static int defaultPreviousMatchEnd(Prog prog) {
    if (prog.hasPreviousMatchEnd()) {
      throw new IllegalArgumentException("Previous-match assertions require an explicit boundary");
    }
    return 0;
  }

  /**
   * Runs the bit-state search from the given start position.
   *
   * @param startPos the char index at which to begin searching
   * @param searchLimit upper bound on start positions to try
   * @param anchored if true, match must start at {@code startPos}
   * @return submatch positions, or null if no match
   */
  int[] doSearch(int startPos, int searchLimit, boolean anchored) {
    return doSearch(startPos, searchLimit, anchored, null);
  }

  /**
   * Runs the bit-state search from the given start position, writing successful captures into
   * {@code resultBuffer} when it is large enough.
   */
  int[] doSearch(int startPos, int searchLimit, boolean anchored, int[] resultBuffer) {
    return doSearch(startPos, searchLimit, anchored, resultBuffer, false);
  }

  /**
   * Speculates within the allocated window while assertions still see the full input. A match is
   * authoritative only if no higher-priority path needs to consume beyond the window. An unresolved
   * path aborts the whole attempt before a lower-priority match can be returned.
   */
  int[] doSearchWindow(int startPos, int searchLimit, boolean anchored, int[] resultBuffer) {
    if (longest || endMatch || prog.hasGraphemeSemantics()) {
      throw new IllegalStateException("Search windows require unconstrained first-match semantics");
    }
    return doSearch(startPos, searchLimit, anchored, resultBuffer, true);
  }

  private int[] doSearch(
      int startPos, int searchLimit, boolean anchored, int[] resultBuffer, boolean speculative) {
    this.speculative = speculative;
    windowExceeded = false;
    budgetExceeded = false;
    stepCount = 0;
    stepBudget = Math.max(4096L, (long) MAX_WORK_PER_SLOT * prog.size() * textSlots);
    bestMatch = null;
    matchResult =
        resultBuffer != null && resultBuffer.length >= ncap ? resultBuffer : new int[ncap];
    int limit = anchored ? startPos + 1 : Math.min(searchLimit + 1, textLen + 1);
    pruneAcrossStarts = false;
    unvisitedKindLimit = ALT;
    nextStepThreshold =
        limit - startPos > 1 ? Math.min(stepBudget, PRUNE_ACTIVATION_STEPS) : stepBudget;
    for (int searchStart = startPos; searchStart < limit; searchStart++) {
      if (speculative && searchStart > endPos) {
        windowExceeded = true;
        return null;
      }
      if (trySearch(prog.start(), searchStart)) {
        return bestMatch;
      }
      if (budgetExceeded || windowExceeded) {
        return null;
      }
      if (pruneAcrossStarts) {
        foldVisitedIntoDead();
      }
      if (searchStart < textLen) {
        searchStart = InputScanner.position(text.decodeForward(searchStart)) - 1;
      }
    }
    return null;
  }

  // -------------------------------------------------------------------------
  // Instance fields
  // -------------------------------------------------------------------------

  private final Prog prog;
  private InputScanner text;
  private int textLen;
  private int endPos;
  private boolean longest;
  private boolean endMatch;
  private int ncap;
  private GraphemeSupport.Context graphemeContext;

  /**
   * Per-start visited bitmap: bit {@code ((pos - basePos) * progSize + instId)} tracks which (ALT,
   * position) pairs the current start position's search has reached. Position-major layout keeps
   * one start's marks contiguous, so folding them into {@link #dead} costs no more than the search
   * that produced them. Sized for the full text so the instance can be reused across searches with
   * different start/end bounds.
   */
  private final long[] visited;

  /**
   * Cross-start pruning bitmap, same layout as {@link #visited}: set for every ALT reached by an
   * earlier start position whose search failed. Whether a match is reachable from an (ALT,
   * position) pair does not depend on capture values, so a pair that led nowhere from one start
   * leads nowhere from any later start either. Checking it makes unanchored search linear (RE2 gets
   * the same effect by never clearing its visited bitmap between starts) while still letting
   * non-cycle ALTs be revisited within a single start, which capture priority requires.
   *
   * <p>PROGRESS_CHECK loop registers do not break this. They only guard nullable loop bodies, so a
   * first visit's body-only branch still reaches the exit through a zero-width iteration, and a
   * path that arrives with the register equal to the current position (exit-only) exists only
   * because the same start already took the body from that position. Either way the failed start
   * explored every future a later start could have through the pruned pair.
   *
   * <p>Allocated unconditionally alongside {@link #visited}, even though anchored-only instances
   * never use it: lazily allocating it on first unanchored use was tried and measured 40-60% slower
   * on unanchored searches (the case that actually prunes), for a memory saving that only applies
   * to anchored-only instances. Not a good trade.
   */
  private final long[] dead;

  /** Dirty word ranges of {@link #visited} and {@link #dead}; clears touch only these words. */
  private int visitedLo;

  private int visitedHi;
  private int previousMatchEnd;

  private int deadLo;
  private int deadHi;

  private int textSlots;
  private final int progSize;

  /** Whether the current {@link #doSearch} prunes later starts with {@link #dead}. */
  private boolean pruneAcrossStarts;

  /**
   * Highest {@link #altKind} value that {@link #shouldVisit} accepts without touching the bitmaps:
   * {@link #ALT} while cross-start pruning is inactive, {@link #NOT_ALT} once active.
   */
  private byte unvisitedKindLimit;

  /**
   * Step count at which {@link #trySearch} either activates cross-start pruning or trips {@link
   * #stepBudget}. Merging both checks keeps a single branch on the hot instruction loop.
   */
  private long nextStepThreshold;

  /**
   * Per-instruction kind for {@link #shouldVisit}: 0 = not an ALT, 1 = ALT, 2 = epsilon-cycle ALT.
   */
  private final byte[] altKind;

  /** Straight-line capture/consumer/capture sequences, or null when none exist. */
  private final CaptureRune[] captureRunes;

  /** Loop entry/check continuations, optionally including one adjacent capture write. */
  private final LoopEntry[] loopEntries;

  private final LazyRuneLoop[] lazyRuneLoops;

  /**
   * Progress check IDs immediately following captures (-1 when absent), or null when none exist.
   */
  private final int[] captureProgressChecks;

  /** Consuming body IDs of simple greedy loops (-1 when absent), or null when none exist. */
  private final int[] greedyRunes;

  private static final byte NOT_ALT = 0;
  private static final byte ALT = 1;
  private static final byte CYCLE_ALT = 2;

  /** Current capture registers. */
  private int[] cap;

  /** Current loop progress-check registers. */
  private final int[] loopRegs;

  /** Best match found so far. */
  private int[] bestMatch;

  /** Caller-owned or BitState-owned array that receives successful capture results. */
  private int[] matchResult;

  /** Work-budget accounting for falling back when BitState backtracking is too expensive. */
  private long stepBudget;

  private long stepCount;
  private boolean budgetExceeded;
  private boolean speculative;
  private boolean windowExceeded;

  /** Explicit job stack for backtracking. */
  private int[] jobInstId;

  private int[] jobPos;
  private int jobCount;
  private int basePos;

  /** Creates a fresh workspace. Passing null greedy-loop metadata uses ordinary ALT dispatch. */
  BitState(
      Prog prog,
      InputScanner text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch,
      int[] greedyRunes) {
    this(
        prog,
        text,
        startPos,
        endPos,
        ncap,
        longest,
        endMatch,
        greedyRunes,
        defaultPreviousMatchEnd(prog));
  }

  private BitState(
      Prog prog,
      InputScanner text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch,
      int[] greedyRunes,
      int previousMatchEnd) {
    this.prog = prog;
    this.text = text;
    this.previousMatchEnd = previousMatchEnd;
    this.textLen = text.length();
    this.basePos = startPos;
    this.endPos = endPos;
    this.longest = longest;
    this.endMatch = endMatch || prog.anchorEnd();
    this.ncap = ncap;
    this.textSlots = (endPos - basePos) + 2;
    this.progSize = prog.size();
    this.graphemeContext = GraphemeSupport.Context.create(text, prog.hasGraphemeSemantics());

    boolean[] cycleAlts = prog.epsilonCycleAlts();
    this.altKind = new byte[progSize];
    for (int i = 0; i < progSize; i++) {
      if (cycleAlts[i]) {
        altKind[i] = CYCLE_ALT;
      } else {
        int op = prog.opCode(i);
        if (op == InstOp.OP_ALT || op == InstOp.OP_ALT_MATCH) {
          altKind[i] = ALT;
        }
      }
    }
    this.captureRunes = prog.captureRunes();
    this.loopEntries = prog.loopEntries();
    this.lazyRuneLoops = prog.lazyRuneLoops();
    this.captureProgressChecks = prog.captureProgressChecks();
    this.greedyRunes = greedyRunes;

    int totalBits = progSize * textSlots;
    int visitedLen = (totalBits + 63) / 64;
    this.visited = new long[visitedLen];
    this.dead = new long[visitedLen];
    this.visitedLo = Integer.MAX_VALUE;
    this.visitedHi = -1;
    this.deadLo = Integer.MAX_VALUE;
    this.deadHi = -1;

    this.cap = new int[ncap];
    Arrays.fill(cap, -1);
    int nlr = prog.numLoopRegs();
    this.loopRegs = new int[nlr];
    if (nlr > 0) {
      Arrays.fill(loopRegs, -1);
    }

    int maxJobs = Math.min(totalBits, 4096);
    this.jobInstId = new int[maxJobs];
    this.jobPos = new int[maxJobs];
    this.jobCount = 0;
    this.stepBudget = Math.max(4096L, (long) MAX_WORK_PER_SLOT * prog.size() * textSlots);
    this.nextStepThreshold = this.stepBudget;
    this.unvisitedKindLimit = ALT;
    this.stepCount = 0;
    this.budgetExceeded = false;
  }

  /**
   * Returns true if (instId, pos) should be explored. Records every ALT reached once cross-start
   * pruning is active so a failed start can prune later ones via {@link #dead}; within one start,
   * only epsilon-cycle ALTs are blocked.
   *
   * <p>Only ALT/ALT_MATCH instructions that participate in epsilon cycles are blocked on revisit.
   * An epsilon cycle is a path from an ALT back to itself through only epsilon transitions (ALT,
   * NOP, CAPTURE, EMPTY_WIDTH) — without any CHAR_RANGE to consume input. Only these can cause
   * infinite loops.
   *
   * <p>Non-cycle ALTs can be safely revisited. This is critical for nested quantifiers where an
   * inner repetition (e.g., {@code .+?}) and an outer repetition (e.g., {@code *}) share the same
   * ALT entry instruction. If the visited bitmap blocked the shared ALT, the outer repetition could
   * not re-enter its body, causing a premature match.
   *
   * <p>All other instruction types are always revisitable:
   *
   * <ul>
   *   <li>MATCH — terminal, no outgoing edges
   *   <li>FAIL — terminal, no outgoing edges
   *   <li>CAPTURE, NOP, EMPTY_WIDTH — epsilon with a single outgoing edge, cannot form cycles alone
   *   <li>CHAR_RANGE — consumes input (advances position), cannot form cycles
   * </ul>
   *
   * <p>Kept tiny so C2 inlines the array-indexed fast exit across all call sites in {@link
   * #trySearch}.
   */
  @MaxBytecodeSize(
      value = 35,
      reason =
          "C2 always inlines methods of at most MaxInlineSize (35) bytes. trySearch calls this from"
              + " many sites. At 149 bytes it inflated the hot loop, one of the causes of the 36%"
              + " short-search regression in #1116. Move new work into shouldVisitTracked.")
  private boolean shouldVisit(int instId, int pos) {
    int kind = altKind[instId];
    return kind <= unvisitedKindLimit || shouldVisitTracked(kind, instId, pos);
  }

  private boolean shouldVisitTracked(int kind, int instId, int pos) {
    int bit = (pos - basePos) * progSize + instId;
    int word = bit >>> 6;
    long mask = 1L << (bit & 63);
    if (pruneAcrossStarts && (dead[word] & mask) != 0) {
      return false; // an earlier start already exhausted this pair without matching
    }
    long w = visited[word];
    if ((w & mask) != 0) {
      // Cycle ALT: block the epsilon loop. Non-cycle ALT: revisitable, and already recorded.
      return kind == ALT;
    }
    visited[word] = w | mask;
    if (word < visitedLo) {
      visitedLo = word;
    }
    if (word > visitedHi) {
      visitedHi = word;
    }
    return true;
  }

  /** Moves the failed start's marks into {@link #dead} and clears them for the next start. */
  private void foldVisitedIntoDead() {
    if (visitedHi < visitedLo) {
      return;
    }
    for (int w = visitedLo; w <= visitedHi; w++) {
      dead[w] |= visited[w];
      visited[w] = 0L;
    }
    if (visitedLo < deadLo) {
      deadLo = visitedLo;
    }
    if (visitedHi > deadHi) {
      deadHi = visitedHi;
    }
    visitedLo = Integer.MAX_VALUE;
    visitedHi = -1;
  }

  /** Pushes a job onto the stack, growing if needed. */
  private void push(int instId, int pos) {
    if (jobCount >= jobInstId.length) {
      int newLen = jobInstId.length * 2;
      jobInstId = Arrays.copyOf(jobInstId, newLen);
      jobPos = Arrays.copyOf(jobPos, newLen);
    }
    jobInstId[jobCount] = instId;
    jobPos[jobCount] = pos;
    jobCount++;
  }

  /** Charges every logical instruction, including instructions executed without a stack job. */
  private boolean stepWithinBudget() {
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record();
    }
    return ++stepCount <= nextStepThreshold || onStepThresholdExceeded();
  }

  private boolean onStepThresholdExceeded() {
    if (stepCount > stepBudget) {
      budgetExceeded = true;
      return false;
    }
    pruneAcrossStarts = true;
    unvisitedKindLimit = NOT_ALT;
    nextStepThreshold = stepBudget;
    return true;
  }

  /**
   * Attempts a search starting from the given instruction and position. Returns true if a match is
   * found (stored in {@link #bestMatch}).
   */
  private boolean trySearch(int startInst, int startPos) {
    boolean matched = false;

    // Initialize captures and loop registers.
    Arrays.fill(cap, -1);
    if (ncap > 0) {
      cap[0] = startPos;
    }
    if (loopRegs.length > 0) {
      Arrays.fill(loopRegs, -1);
    }

    // Seed the search.
    jobCount = 0;
    if (shouldVisit(startInst, startPos)) {
      push(startInst, startPos);
    }

    while (jobCount > 0) {
      jobCount--;
      int id = jobInstId[jobCount];
      int pos = jobPos[jobCount];
      // Keep immediate continuations local. The stack contains deferred alternatives and
      // register restores; every instruction still consumes the same logical work budget.
      while (true) {
        if (!stepWithinBudget()) {
          return false;
        }

        // Negative IDs are restore sentinels: cap or loopReg restore on backtrack.
        // Capture sentinels use -(reg+1) where reg < ncap.
        // Loop-reg sentinels use -(ncap+reg+1) where reg is the loop register index.
        if (id < 0) {
          int idx = -id - 1;
          if (idx < ncap) {
            cap[idx] = pos;
          } else {
            loopRegs[idx - ncap] = pos;
          }
          break;
        }

        switch (prog.opCode(id)) {
          case InstOp.OP_FAIL -> {}

          case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> {
            int out = prog.out(id);
            int out1 = prog.out1(id);
            int runeId = greedyRunes == null ? -1 : greedyRunes[id];
            if (runeId >= 0) {
              runGreedyLoop(id, out, out1, runeId, pos);
              if (budgetExceeded || windowExceeded) {
                return false;
              }
              break;
            }
            LazyRuneLoop loop = lazyRuneLoops == null ? null : lazyRuneLoops[id];
            if (loop != null) {
              pos = skipFailedLazyExits(loop, id, pos);
              if (pos < 0) {
                if (budgetExceeded) {
                  return false;
                }
                break;
              }
            }
            // Push second alternative first (it will be tried if first fails).
            if (shouldVisit(out1, pos)) {
              push(out1, pos);
            }
            // Follow the first alternative immediately at higher priority.
            if (shouldVisit(out, pos)) {
              id = out;
              continue;
            }
          }

          case InstOp.OP_NOP -> {
            int out = prog.out(id);
            if (shouldVisit(out, pos)) {
              id = out;
              continue;
            }
          }

          case InstOp.OP_CAPTURE -> {
            int reg = prog.arg(id);
            int out = prog.out(id);
            if (reg < ncap) {
              // Push restore sentinel: if we backtrack past this, undo the capture.
              push(-(reg + 1), cap[reg]);
              cap[reg] = pos;
            }
            CaptureRune fused = captureRunes == null ? null : captureRunes[id];
            if (fused != null) {
              // These two successors are not alternatives, assertions, or loop instructions.
              // Execute the same writes/restores and budget charges without redispatching them.
              // Charge each logical successor before continuation pruning, including revisits,
              // so the budget conservatively accounts for all fused work.
              if (!stepWithinBudget()) {
                return false;
              }
              if (pos < endPos) {
                int cp = WorkCounterConfig.ENABLED ? -1 : text.asciiAt(pos);
                int nextPos = pos + 1;
                if (cp < 0) {
                  long decoded = text.decodeForward(pos);
                  cp = InputScanner.codePoint(decoded);
                  nextPos = InputScanner.position(decoded);
                  if (speculative && nextPos > endPos) {
                    windowExceeded = true;
                    return false;
                  }
                }
                if (prog.matchesConsumer(fused.runeId(), cp)) {
                  if (!stepWithinBudget()) {
                    return false;
                  }
                  int endRegister = fused.endRegister();
                  if (endRegister < ncap) {
                    push(-(endRegister + 1), cap[endRegister]);
                    cap[endRegister] = nextPos;
                  }
                  if (shouldVisit(fused.out(), nextPos)) {
                    id = fused.out();
                    pos = nextPos;
                    continue;
                  }
                }
              } else if (speculative && endPos < textLen) {
                windowExceeded = true;
                return false;
              }
            } else {
              int checkId = captureProgressChecks == null ? -1 : captureProgressChecks[id];
              if (checkId >= 0) {
                // CAPTURE has already installed its undo. The adjacent check cannot be pruned,
                // so execute it with the same work charge and register/alternative ordering.
                if (!stepWithinBudget()) {
                  return false;
                }
                int next = progressContinuation(checkId, pos);
                if (next >= 0) {
                  id = next;
                  continue;
                }
              } else if (shouldVisit(out, pos)) {
                id = out;
                continue;
              }
            }
          }

          case InstOp.OP_PREVIOUS_MATCH_END -> {
            int out = prog.out(id);
            if (pos == previousMatchEnd && shouldVisit(out, pos)) {
              id = out;
              continue;
            }
          }

          case InstOp.OP_EMPTY_WIDTH -> {
            int requiredFlags = prog.arg(id);
            int out = prog.out(id);
            int curFlags = Nfa.emptyFlags(text, pos, prog.hasGraphemeSemantics(), graphemeContext);
            if ((requiredFlags & ~curFlags) == 0 && shouldVisit(out, pos)) {
              id = out;
              continue;
            }
          }

          case InstOp.OP_LOOP_ENTER -> {
            int reg = prog.arg(id);
            int out = prog.out(id);
            push(-(ncap + reg + 1), loopRegs[reg]);
            loopRegs[reg] = -1;
            LoopEntry entry = loopEntries == null ? null : loopEntries[id];
            if (entry != null) {
              // The adjacent check observes the register just reset by this entry, so it must
              // enter the body. Keep one restore of the original value: the intermediate -1
              // cannot be observed by an alternative. Still charge both logical instructions.
              if (!stepWithinBudget()) {
                return false;
              }
              loopRegs[reg] = pos;
              int capture = entry.captureRegister();
              if (capture >= 0) {
                if (!stepWithinBudget()) {
                  return false;
                }
                if (capture < ncap) {
                  push(-(capture + 1), cap[capture]);
                  cap[capture] = pos;
                }
              }
              if (shouldVisit(entry.out(), pos)) {
                id = entry.out();
                continue;
              }
              break;
            }
            if (shouldVisit(out, pos)) {
              id = out;
              continue;
            }
          }

          case InstOp.OP_PROGRESS_CHECK -> {
            int next = progressContinuation(id, pos);
            if (next >= 0) {
              id = next;
              continue;
            }
          }

          case InstOp.OP_CHAR_RANGE -> {
            if (pos < endPos) {
              int cp = WorkCounterConfig.ENABLED ? -1 : text.asciiAt(pos);
              int nextPos = pos + 1;
              if (cp < 0) {
                long decoded = text.decodeForward(pos);
                cp = InputScanner.codePoint(decoded);
                nextPos = InputScanner.position(decoded);
                if (speculative && nextPos > endPos) {
                  windowExceeded = true;
                  return false;
                }
              }
              if (prog.matchesChar(id, cp)) {
                int out = prog.out(id);
                if (shouldVisit(out, nextPos)) {
                  id = out;
                  pos = nextPos;
                  continue;
                }
              }
            } else if (speculative && endPos < textLen) {
              windowExceeded = true;
              return false;
            }
          }

          case InstOp.OP_CHAR_CLASS -> {
            if (pos < endPos) {
              int cp = WorkCounterConfig.ENABLED ? -1 : text.asciiAt(pos);
              int nextPos = pos + 1;
              if (cp < 0) {
                long decoded = text.decodeForward(pos);
                cp = InputScanner.codePoint(decoded);
                nextPos = InputScanner.position(decoded);
                if (speculative && nextPos > endPos) {
                  windowExceeded = true;
                  return false;
                }
              }
              if (prog.matchesCharClass(id, cp)) {
                int out = prog.out(id);
                if (shouldVisit(out, nextPos)) {
                  id = out;
                  pos = nextPos;
                  continue;
                }
              }
            } else if (speculative && endPos < textLen) {
              windowExceeded = true;
              return false;
            }
          }

          case InstOp.OP_MATCH -> {
            if (endMatch && pos != endPos) {
              // $ (dollarAnchorEnd) allows ending before a trailing line terminator at the actual
              // text end. Use text.length() (not endPos) because dollarAnchorEnd is a property of
              // the text boundary, not the search range.
              if (!prog.dollarAnchorEnd()
                  || !Nfa.isAtTrailingLineTerminator(text, pos, prog.dollarAnchorUnixLines())) {
                break; // must match at the end boundary
              }
            }
            if (ncap > 1) {
              cap[1] = pos; // match end
            }

            if (!matched || (longest && pos > bestMatch[1])) {
              matched = true;
              System.arraycopy(cap, 0, matchResult, 0, ncap);
              bestMatch = matchResult;
            }

            if (!longest) {
              return true; // first match is sufficient
            }
          }

          default -> {}
        }
        break;
      }
    }

    return matched;
  }

  /**
   * Executes a greedy ALT/consumer cycle without redispatching each instruction. The entry ALT has
   * already been charged. Keep every deferred exit and visitation in the original order, and charge
   * each logical instruction so pruning activation and the work limit remain unchanged. Keep the
   * helper small because HotSpot can inline it into the main interpreter loop when it is hot.
   */
  private void runGreedyLoop(int id, int altOut, int altOut1, int runeId, int pos) {
    if (prog.opCode(runeId) == InstOp.OP_CHAR_CLASS) {
      runGreedyCharClassLoop(id, altOut, altOut1, runeId, pos);
    } else {
      runGreedyCharRangeLoop(id, altOut, altOut1, runeId, pos);
    }
  }

  private void runGreedyCharClassLoop(int id, int altOut, int altOut1, int runeId, int pos) {
    int classIdx = prog.charClassIndex(runeId);
    long bitmap0 = prog.charClassBitmap0(classIdx);
    long bitmap1 = prog.charClassBitmap1(classIdx);
    while (true) {
      if (shouldVisit(altOut1, pos)) {
        push(altOut1, pos);
      }
      if (!shouldVisit(altOut, pos) || !stepWithinBudget()) {
        return;
      }
      if (pos >= endPos) {
        if (speculative && endPos < textLen) {
          windowExceeded = true;
        }
        return;
      }
      int cp = WorkCounterConfig.ENABLED ? -1 : text.asciiAt(pos);
      int nextPos;
      if (cp >= 0) {
        if (((cp < 64 ? bitmap0 : bitmap1) & (1L << cp)) == 0) {
          return;
        }
        nextPos = pos + 1;
      } else {
        nextPos = stepNonAsciiCharClass(classIdx, pos);
        if (nextPos < 0) {
          return;
        }
      }
      if (!shouldVisit(id, nextPos) || !stepWithinBudget()) {
        return;
      }
      pos = nextPos;
    }
  }

  private int stepNonAsciiCharClass(int classIdx, int pos) {
    long decoded = text.decodeForward(pos);
    int cp = InputScanner.codePoint(decoded);
    int nextPos = InputScanner.position(decoded);
    if (speculative && nextPos > endPos) {
      windowExceeded = true;
      return -1;
    }
    boolean matches =
        (cp & ~127) == 0
            ? (((cp < 64 ? prog.charClassBitmap0(classIdx) : prog.charClassBitmap1(classIdx))
                    & (1L << cp))
                != 0)
            : Inst.matchesCharClassRanges(prog.charClassRangesByIndex(classIdx), cp);
    return matches ? nextPos : -1;
  }

  private void runGreedyCharRangeLoop(int id, int altOut, int altOut1, int runeId, int pos) {
    int lo = prog.charRangeLo(runeId);
    int hi = prog.charRangeHi(runeId);
    boolean foldCase = prog.foldCase(runeId);
    while (true) {
      if (shouldVisit(altOut1, pos)) {
        push(altOut1, pos);
      }
      if (!shouldVisit(altOut, pos) || !stepWithinBudget()) {
        return;
      }
      if (pos >= endPos) {
        if (speculative && endPos < textLen) {
          windowExceeded = true;
        }
        return;
      }
      int cp = WorkCounterConfig.ENABLED ? -1 : text.asciiAt(pos);
      int nextPos;
      if (cp >= 0) {
        if (!((cp >= lo && cp <= hi) || (foldCase && Inst.matchesCharFolded(lo, hi, cp)))) {
          return;
        }
        nextPos = pos + 1;
      } else {
        nextPos = stepNonAsciiCharRange(lo, hi, foldCase, pos);
        if (nextPos < 0) {
          return;
        }
      }
      if (!shouldVisit(id, nextPos) || !stepWithinBudget()) {
        return;
      }
      pos = nextPos;
    }
  }

  private int stepNonAsciiCharRange(int lo, int hi, boolean foldCase, int pos) {
    long decoded = text.decodeForward(pos);
    int cp = InputScanner.codePoint(decoded);
    int nextPos = InputScanner.position(decoded);
    if (speculative && nextPos > endPos) {
      windowExceeded = true;
      return -1;
    }
    boolean matches = (cp >= lo && cp <= hi) || (foldCase && Inst.matchesCharFolded(lo, hi, cp));
    return matches ? nextPos : -1;
  }

  /** Skips only exits that necessarily fail before any assertion or branch can be reached. */
  private int skipFailedLazyExits(LazyRuneLoop loop, int id, int pos) {
    int runeId = loop.runeId();
    // The body is fixed for this ASCII scan. Decode its bounds or bitmaps once per entry.
    boolean range = prog.opCode(runeId) == InstOp.OP_CHAR_RANGE;
    int lo = range ? prog.charRangeLo(runeId) : 0;
    int hi = range ? prog.charRangeHi(runeId) : 0;
    boolean foldCase = range && prog.foldCase(runeId);
    int classIdx = range ? 0 : prog.charClassIndex(runeId);
    long bitmap0 = range ? 0 : prog.charClassBitmap0(classIdx);
    long bitmap1 = range ? 0 : prog.charClassBitmap1(classIdx);
    int steps = 0;
    while (pos < endPos) {
      int cp = text.asciiAt(pos);
      if (cp < 0 || cp == loop.exitChar()) {
        break;
      }
      boolean matches =
          range
              ? (cp >= lo && cp <= hi) || (foldCase && Inst.matchesCharFolded(lo, hi, cp))
              : ((cp < 64 ? bitmap0 : bitmap1) & (1L << cp)) != 0;
      if (!matches) {
        break;
      }
      if (steps == 0) {
        // The failed literal and the body each take one step. Walk the compiled exit once
        // to count its NOPs, captures, and restores of active capture registers.
        steps = 2;
        int exitId = loop.exitStart();
        int exitOp = prog.opCode(exitId);
        while (exitOp == InstOp.OP_CAPTURE || exitOp == InstOp.OP_NOP) {
          steps++;
          if (exitOp == InstOp.OP_CAPTURE && prog.arg(exitId) < ncap) {
            steps++;
          }
          exitId = prog.out(exitId);
          exitOp = prog.opCode(exitId);
        }
      }
      if (WorkCounterConfig.ENABLED) {
        // The interpreter decodes the byte once for the failed literal and once for the body.
        WorkCounter.record(steps + (text instanceof Utf8InputScanner ? 2 : 0));
      }
      // No tracked ALT intervenes between the two consumers. Check the budget before the
      // next ALT visit so that it observes the same pruning state as ordinary dispatch.
      stepCount += steps;
      if (stepCount > nextStepThreshold && !onStepThresholdExceeded()) {
        return -1;
      }
      pos++;
      // Keep cross-start pruning and logical ALT charges identical to the interpreter. At the
      // window edge resume ordinary dispatch, which retains speculative bailout semantics.
      if (!shouldVisit(id, pos) || !stepWithinBudget()) {
        return -1;
      }
    }
    return pos;
  }

  /** Executes one progress check, returning a continuation or -1 when none is eligible. */
  private int progressContinuation(int checkId, int pos) {
    int reg = prog.arg(checkId);
    int out = prog.out(checkId);
    int out1 = prog.out1(checkId);
    boolean nonGreedy = prog.foldCase(checkId);
    int saved = loopRegs[reg];
    if (saved == -1) {
      // First visit: must enter the body at least once.
      push(-(ncap + reg + 1), saved);
      loopRegs[reg] = pos;
      return shouldVisit(out, pos) ? out : -1;
    }
    if (saved == pos) {
      // Zero-width body match: only exit.
      return shouldVisit(out1, pos) ? out1 : -1;
    }
    push(-(ncap + reg + 1), saved);
    loopRegs[reg] = pos;
    int preferred = nonGreedy ? out1 : out;
    int deferred = nonGreedy ? out : out1;
    if (shouldVisit(deferred, pos)) {
      push(deferred, pos);
    }
    return shouldVisit(preferred, pos) ? preferred : -1;
  }

  /** Returns whether the previous search stopped because BitState exceeded its work budget. */
  boolean budgetExceeded() {
    return budgetExceeded;
  }

  /** Returns whether the last speculative search encountered an unresolved path. */
  boolean windowExceeded() {
    return windowExceeded;
  }

  /** Returns the current work budget. Package-private for testing. */
  long stepBudgetForTesting() {
    return stepBudget;
  }

  /** Returns the logical instruction charges from the last search. */
  long stepCount() {
    return stepCount;
  }

  /**
   * Returns whether this BitState can be reused for the given parameters. Reuse is possible when
   * the program is the same and the search buffers are large enough for the requested range.
   * Capture storage can grow separately when a group-zero search is followed by capture extraction.
   */
  boolean canReuse(Prog prog, InputScanner text, int startPos, int endPos) {
    if (this.prog != prog) {
      return false;
    }
    int newTextSlots = (endPos - startPos) + 2;
    int totalBits = prog.size() * newTextSlots;
    int requiredVisitedLen = (totalBits + 63) / 64;
    return visited.length >= requiredVisitedLen && jobInstId.length >= Math.min(totalBits, 4096);
  }

  /** Clears input-dependent references before this object enters the Pattern-level reuse cache. */
  void releaseInput() {
    text = null;
    graphemeContext = null;
  }

  /**
   * Resets this BitState for a new search, clearing the visited bitmap and capture arrays without
   * reallocating search buffers. Capture storage grows on demand. The caller must verify {@link
   * #canReuse} first.
   */
  private void reset(
      InputScanner text,
      int startPos,
      int endPos,
      int ncap,
      boolean longest,
      boolean endMatch,
      int previousMatchEnd) {
    this.text = text;
    this.previousMatchEnd = previousMatchEnd;
    this.textLen = text.length();
    this.basePos = startPos;
    this.endPos = endPos;
    this.longest = longest;
    this.endMatch = endMatch || prog.anchorEnd();
    this.ncap = ncap;
    this.textSlots = (endPos - basePos) + 2;
    this.graphemeContext = GraphemeSupport.Context.create(text, prog.hasGraphemeSemantics());
    this.bestMatch = null;
    this.jobCount = 0;
    if (visitedHi >= visitedLo) {
      Arrays.fill(visited, visitedLo, visitedHi + 1, 0L);
      visitedLo = Integer.MAX_VALUE;
      visitedHi = -1;
    }
    if (deadHi >= deadLo) {
      Arrays.fill(dead, deadLo, deadHi + 1, 0L);
      deadLo = Integer.MAX_VALUE;
      deadHi = -1;
    }
    if (cap.length < ncap) {
      cap = new int[ncap];
    }
    Arrays.fill(cap, 0, ncap, -1);
    if (loopRegs.length > 0) {
      Arrays.fill(loopRegs, -1);
    }
  }
}

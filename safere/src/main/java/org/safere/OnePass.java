// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;

/**
 * One-pass NFA execution engine. For patterns where the NFA is deterministic (at most one possible
 * path for any input), this engine extracts submatch boundaries in a single linear pass over the
 * input text — no backtracking, no thread management.
 *
 * <p>A pattern is "one-pass" if, after following all epsilon transitions from any state:
 *
 * <ol>
 *   <li>At most one CHAR_RANGE instruction matches any given input code point.
 *   <li>At most one MATCH instruction is reachable.
 *   <li>No instruction is reachable via two different epsilon paths.
 * </ol>
 *
 * <p>One-pass matching only works for <b>anchored</b> searches. For unanchored searches, use the
 * DFA to find the match region first, then run OnePass on that region.
 *
 * <p>This is a port of RE2's {@code onepass.cc}, adapted for Java's Unicode code point model.
 */
final class OnePass {

  /**
   * Maximum number of capture groups the one-pass engine supports (including group 0). This limit
   * exists because capture group tracking is encoded in a bitmask within each action integer.
   * Matches RE2's {@code kMaxCap}.
   */
  static final int MAX_CAPTURE_GROUPS = 16;

  private static final int MAX_CAP_REGS = 2 * MAX_CAPTURE_GROUPS;

  // OnePass is an optional accelerator. Keep its dense action table within a fixed raw payload
  // budget and fall back to the other engines when a pattern would exceed it. In practice the
  // packed row offset (see exceedsActionBudget) limits the table to well under this budget.
  private static final int MAX_STATES = 65_000;
  private static final long MAX_ACTION_BYTES = 16L * 1024L * 1024L;
  static final long MAX_ACTION_CELLS = MAX_ACTION_BYTES / Long.BYTES;

  // -------------------------------------------------------------------------
  // Action encoding: each action is packed into a single long.
  //
  //   bits  0-13: empty-width flags required for this transition
  //   bits 14-45: capture mask (which capture registers to set)
  //   bit     46: reserved
  //   bits 47-63: next state index
  //
  // Special value: NO_ACTION (-1L) means no valid transition.
  // -------------------------------------------------------------------------

  private static final int EMPTY_BITS = 14;
  private static final int CAP_SHIFT = EMPTY_BITS;
  private static final int INDEX_SHIFT = CAP_SHIFT + MAX_CAP_REGS + 1;
  private static final long EMPTY_MASK = (1L << EMPTY_BITS) - 1;
  private static final long CAP_REG_MASK = (1L << MAX_CAP_REGS) - 1;
  private static final long NO_ACTION = -1L;

  /** Sentinel in {@link #transitions} indicating no valid transition or no match action. */
  private static final int FAST_NO_ACTION = -1;

  private static final long[] EMPTY_SLOW_ACTIONS = new long[0];

  /**
   * Mask covering all "condition" bits in an action (empty-width flags + capture registers). When
   * {@code (action & CONDITION_MASK) == 0}, both the empty-flags check and the capture application
   * can be skipped entirely — a single branch instead of two.
   */
  private static final long CONDITION_MASK = (1L << (CAP_SHIFT + MAX_CAP_REGS)) - 1;

  private static long encodeAction(int nextState, int capMask, int emptyFlags) {
    return ((long) nextState << INDEX_SHIFT)
        | ((capMask & CAP_REG_MASK) << CAP_SHIFT)
        | (emptyFlags & EMPTY_MASK);
  }

  // -------------------------------------------------------------------------
  // Instance fields
  // -------------------------------------------------------------------------

  /**
   * Flattened transition table with one row of {@code boundaries.length + 1} cells per state.
   *
   * <p>For transition cells ({@code cls < boundaries.length}):
   *
   * <ul>
   *   <li>{@code >= 0}: unconditional transition directly to the next state's row offset.
   *   <li>{@link #FAST_NO_ACTION} ({@code -1}): no valid transition.
   *   <li>{@code <= -2}: index {@code -(entry + 2)} into {@link #slowActions} for a transition with
   *       empty-width checks or capture updates.
   * </ul>
   *
   * <p>For match cells ({@code cls == boundaries.length}): {@code 0} for an unconditional match,
   * {@link #FAST_NO_ACTION} for a non-match state, or {@code -(index + 2)} into {@link
   * #slowActions} for a match with empty-width checks or capture updates.
   */
  private final int[] transitions;

  /**
   * Compact table of full 64-bit actions referenced by negative entries in {@link #transitions}.
   */
  private final long[] slowActions;

  /** Whether any match state also has an outgoing transition. */
  private final boolean hasNonTerminalMatch;

  /** Sorted code point boundaries defining equivalence classes. */
  private final int[] boundaries;

  /** Direct lookup table mapping code points 0–255 (Latin-1) to equivalence class indices. */
  private final int[] lowClassMap;

  /** Whether the program requires end-of-text matching (stripped trailing {@code $} or \z). */
  private final boolean anchorEnd;

  /**
   * When true, the end anchor was {@code $} (not {@code \z}), meaning the match may end before a
   * trailing line terminator at end of text. Only meaningful when {@link #anchorEnd} is true.
   */
  private final boolean dollarAnchorEnd;

  private final boolean dollarAnchorUnixLines;

  /** Whether empty-width checks need the grapheme-cluster boundary flag. */
  private final boolean hasGraphemeSemantics;

  /** Whether any action tests a word-boundary flag. */
  private final boolean testsWordFlags;

  /** Whether any action tests a line or text-anchor flag. Stripped anchors never do. */
  private final boolean testsTextFlags;

  private OnePass(
      int[] transitions,
      long[] slowActions,
      boolean hasNonTerminalMatch,
      int[] boundaries,
      boolean anchorEnd,
      boolean dollarAnchorEnd,
      boolean dollarAnchorUnixLines,
      boolean hasGraphemeSemantics,
      int usedEmpty) {
    this.transitions = transitions;
    this.slowActions = slowActions;
    this.hasNonTerminalMatch = hasNonTerminalMatch;
    this.boundaries = boundaries;
    this.lowClassMap = buildLowClassMap(boundaries);
    this.anchorEnd = anchorEnd;
    this.dollarAnchorEnd = anchorEnd && dollarAnchorEnd;
    this.dollarAnchorUnixLines = dollarAnchorUnixLines;
    this.hasGraphemeSemantics = hasGraphemeSemantics;
    this.testsWordFlags = (usedEmpty & EmptyOp.WORD_BOUNDARIES) != 0;
    this.testsTextFlags = (usedEmpty & EmptyOp.TEXT_ANCHORS) != 0;
  }

  /** Test-only accessor for whether any action tests a word-boundary flag. */
  boolean testsWordFlags() {
    return testsWordFlags;
  }

  /** Test-only accessor for whether any action tests a line or text-anchor flag. */
  boolean testsTextFlags() {
    return testsTextFlags;
  }

  /** Test-only accessor for whether any match state also has an outgoing transition. */
  boolean hasNonTerminalMatch() {
    return hasNonTerminalMatch;
  }

  // -------------------------------------------------------------------------
  // Building the one-pass automaton
  // -------------------------------------------------------------------------

  /**
   * Attempts to build a one-pass automaton from the compiled program. Returns {@code null} if the
   * pattern is not one-pass, exceeds the capture group limit, or exceeds the transition-table
   * memory budget.
   */
  @ColdPath("Compile time.")
  static OnePass build(Prog prog) {
    // Packed actions carry text predicates only; matcher-history assertions use exact engines.
    if (prog.start() == 0 || prog.hasPreviousMatchEnd()) {
      return null;
    }
    if (prog.numCaptures() > MAX_CAPTURE_GROUPS) {
      return null;
    }
    // Case-folding CHAR_RANGE instructions are supported via case-fold boundary expansion.

    int[] boundaries = buildBoundaries(prog);
    int numClasses = boundaries.length;

    int maxStates = maxOnePassStates(prog);
    if (maxStates > MAX_STATES || exceedsActionBudget(maxStates, numClasses)) {
      return null;
    }

    // State table. States are identified by instruction IDs.
    // nodeMap: instruction ID -> state index (-1 if unallocated).
    int[] nodeMap = new int[prog.size()];
    Arrays.fill(nodeMap, -1);
    BuildTables tables = new BuildTables(numClasses, maxStates);

    // BFS worklist of instruction IDs.
    int[] worklist = new int[maxStates];
    int workHead = 0;
    int workTail = 0;

    int startInst = prog.start();
    nodeMap[startInst] = tables.addState();
    worklist[workTail++] = startInst;

    // Scratch buffers for BFS and epsilon closure traversal.
    int[] visitedEpoch = new int[prog.size()];
    int currentEpoch = 0;

    // Stack entries: triplets of (instId, capMask, emptyFlags).
    int[] stack = new int[prog.size() * 3];

    int[] nextStates = new int[numClasses];
    int[] capMasks = new int[numClasses];
    int[] emptyFlagsList = new int[numClasses];
    int usedEmpty = 0;

    while (workHead < workTail) {
      int instId = worklist[workHead++];
      int stateIndex = nodeMap[instId];

      currentEpoch++;
      int stackTop = 0;
      stack[stackTop++] = instId;
      stack[stackTop++] = 0; // capMask
      stack[stackTop++] = 0; // emptyFlags

      Arrays.fill(nextStates, -1);

      while (stackTop > 0) {
        int emptyFlags = stack[--stackTop];
        int capMask = stack[--stackTop];
        int id = stack[--stackTop];

        if (id == 0 || id >= prog.size()) {
          continue;
        }
        if (visitedEpoch[id] == currentEpoch) {
          // Same instruction reachable via two epsilon paths -> not one-pass.
          return null;
        }
        visitedEpoch[id] = currentEpoch;

        switch (prog.op(id)) {
          case FAIL -> {}
          case ALT, ALT_MATCH -> {
            if (stackTop + 6 > stack.length) {
              stack = Arrays.copyOf(stack, stack.length * 2);
            }
            stack[stackTop++] = prog.out(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = emptyFlags;
            stack[stackTop++] = prog.out1(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = emptyFlags;
          }
          case NOP, LOOP_ENTER -> {
            if (stackTop + 3 > stack.length) {
              stack = Arrays.copyOf(stack, stack.length * 2);
            }
            stack[stackTop++] = prog.out(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = emptyFlags;
          }
          case PROGRESS_CHECK -> {
            if (stackTop + 6 > stack.length) {
              stack = Arrays.copyOf(stack, stack.length * 2);
            }
            stack[stackTop++] = prog.out(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = emptyFlags;
            stack[stackTop++] = prog.out1(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = emptyFlags;
          }
          case CAPTURE -> {
            if (stackTop + 3 > stack.length) {
              stack = Arrays.copyOf(stack, stack.length * 2);
            }
            int reg = prog.arg(id);
            int newCapMask = (reg < MAX_CAP_REGS) ? (capMask | (1 << reg)) : capMask;
            stack[stackTop++] = prog.out(id);
            stack[stackTop++] = newCapMask;
            stack[stackTop++] = emptyFlags;
          }
          case EMPTY_WIDTH -> {
            if (stackTop + 3 > stack.length) {
              stack = Arrays.copyOf(stack, stack.length * 2);
            }
            int newEmpty = emptyFlags | prog.arg(id);
            stack[stackTop++] = prog.out(id);
            stack[stackTop++] = capMask;
            stack[stackTop++] = newEmpty;
          }
          case CHAR_RANGE -> {
            int out = prog.out(id);
            // For each equivalence class this CHAR_RANGE covers, set transition.
            for (int cls = 0; cls < numClasses; cls++) {
              int classLo = boundaries[cls];
              if (!prog.matchesChar(id, classLo)) {
                continue;
              }

              // Get or create state for out.
              int nextState = nodeMap[out];
              if (nextState == -1) {
                if (tables.stateCount() >= maxStates) {
                  return null; // too many states
                }
                nextState = tables.addState();
                nodeMap[out] = nextState;
                worklist[workTail++] = out;
              }

              if (nextStates[cls] != -1
                  && (nextStates[cls] != nextState
                      || capMasks[cls] != capMask
                      || emptyFlagsList[cls] != emptyFlags)) {
                // Two different transitions for the same equivalence class -> not one-pass.
                return null;
              }
              nextStates[cls] = nextState;
              capMasks[cls] = capMask;
              emptyFlagsList[cls] = emptyFlags;
            }
          }
          case CHAR_CLASS -> {
            int out = prog.out(id);
            int[] ranges = prog.charClassRanges(id);
            // Ranges are sorted and disjoint, and buildBoundaries includes every range start
            // and end + 1. Walk both ordered lists once: no equivalence class straddles a range
            // endpoint, so its lower bound determines membership.
            int cls = 0;
            for (int ri = 0; ri < ranges.length; ri += 2) {
              int rLo = ranges[ri];
              int rHi = ranges[ri + 1];
              while (cls < numClasses && boundaries[cls] < rLo) {
                cls++;
              }
              for (; cls < numClasses && boundaries[cls] <= rHi; cls++) {
                int nextState = nodeMap[out];
                if (nextState == -1) {
                  if (tables.stateCount() >= maxStates) {
                    return null;
                  }
                  nextState = tables.addState();
                  nodeMap[out] = nextState;
                  worklist[workTail++] = out;
                }

                if (nextStates[cls] != -1
                    && (nextStates[cls] != nextState
                        || capMasks[cls] != capMask
                        || emptyFlagsList[cls] != emptyFlags)) {
                  return null;
                }
                nextStates[cls] = nextState;
                capMasks[cls] = capMask;
                emptyFlagsList[cls] = emptyFlags;
              }
            }
          }
          case MATCH -> {
            usedEmpty |= emptyFlags;
            long action = encodeAction(0, capMask, emptyFlags);
            long existing = tables.matchAction(stateIndex);
            if (existing != NO_ACTION && existing != action) {
              // Two match paths with different conditions -> not one-pass.
              return null;
            }
            tables.setMatchAction(stateIndex, action);
          }
          default -> {}
        }
      }

      for (int cls = 0; cls < numClasses; cls++) {
        if (nextStates[cls] != -1) {
          usedEmpty |= emptyFlagsList[cls];
          long action =
              encodeAction(nextStates[cls] * tables.stride(), capMasks[cls], emptyFlagsList[cls]);
          long existing = tables.action(stateIndex, cls);
          if (existing != NO_ACTION && existing != action) {
            return null;
          }
          tables.setAction(stateIndex, cls, action);
        }
      }
    }

    return pack(tables, boundaries, prog, usedEmpty);
  }

  /**
   * Packs the build-time 64-bit action table into dense int transitions and compact slow actions.
   */
  @ColdPath("Compile time.")
  private static OnePass pack(BuildTables tables, int[] boundaries, Prog prog, int usedEmpty) {
    long[] rawActions = tables.actions();
    int numClasses = boundaries.length;
    int stride = tables.stride();
    int numStates = tables.stateCount();
    int[] transitions = new int[rawActions.length];
    long[] slowBuf = new long[16];
    int slowCount = 0;
    boolean hasNonTerminalMatch = false;

    for (int st = 0; st < numStates; st++) {
      int row = st * stride;
      boolean rowHasTransition = false;
      for (int cls = 0; cls < numClasses; cls++) {
        long action = rawActions[row + cls];
        if (action == NO_ACTION) {
          transitions[row + cls] = FAST_NO_ACTION;
        } else {
          rowHasTransition = true;
          if ((action & CONDITION_MASK) == 0) {
            transitions[row + cls] = (int) (action >>> INDEX_SHIFT);
          } else {
            if (slowCount == slowBuf.length) {
              slowBuf = Arrays.copyOf(slowBuf, slowBuf.length * 2);
            }
            slowBuf[slowCount] = action;
            transitions[row + cls] = -(slowCount + 2);
            slowCount++;
          }
        }
      }
      long matchAction = rawActions[row + numClasses];
      if (matchAction == NO_ACTION) {
        transitions[row + numClasses] = FAST_NO_ACTION;
      } else {
        if (rowHasTransition) {
          hasNonTerminalMatch = true;
        }
        if ((matchAction & CONDITION_MASK) == 0) {
          transitions[row + numClasses] = 0;
        } else {
          if (slowCount == slowBuf.length) {
            slowBuf = Arrays.copyOf(slowBuf, slowBuf.length * 2);
          }
          slowBuf[slowCount] = matchAction;
          transitions[row + numClasses] = -(slowCount + 2);
          slowCount++;
        }
      }
    }

    long[] slowActions = slowCount == 0 ? EMPTY_SLOW_ACTIONS : Arrays.copyOf(slowBuf, slowCount);
    return new OnePass(
        transitions,
        slowActions,
        hasNonTerminalMatch,
        boundaries,
        prog.anchorEnd(),
        prog.dollarAnchorEnd(),
        prog.dollarAnchorUnixLines(),
        prog.hasGraphemeSemantics(),
        usedEmpty);
  }

  /**
   * Returns whether a table for {@code maxStates} states would exceed the memory budget, or whether
   * the offset of its last row would not fit in the action word after the assertion flags, capture
   * mask, and reserved bit. Each state's row holds its match action and one transition per class.
   */
  static boolean exceedsActionBudget(int maxStates, int numClasses) {
    long stride = numClasses + 1L;
    return maxStates * stride > MAX_ACTION_CELLS
        || (maxStates - 1) * stride >= 1L << (Long.SIZE - INDEX_SHIFT);
  }

  private static int maxOnePassStates(Prog prog) {
    int maxStates = 1; // start state
    for (int i = 0; i < prog.size(); i++) {
      int op = prog.opCode(i);
      if (op == InstOp.OP_CHAR_RANGE || op == InstOp.OP_CHAR_CLASS) {
        maxStates++;
      }
    }
    return maxStates;
  }

  /**
   * Grows the action table while the automaton is built. Each state's row holds its match action in
   * the last cell, after one transition per equivalence class.
   */
  private static final class BuildTables {
    private final int stride;
    private final int maxStates;
    private long[] actions = new long[0];
    private int allocatedStates;
    private int stateCount;

    BuildTables(int numClasses, int maxStates) {
      this.stride = numClasses + 1;
      this.maxStates = maxStates;
    }

    int stride() {
      return stride;
    }

    int stateCount() {
      return stateCount;
    }

    int addState() {
      ensureStateCapacity(stateCount + 1);
      int state = stateCount++;
      int stateOffset = state * stride;
      Arrays.fill(actions, stateOffset, stateOffset + stride, NO_ACTION);
      return state;
    }

    long action(int state, int cls) {
      return actions[state * stride + cls];
    }

    void setAction(int state, int cls, long action) {
      actions[state * stride + cls] = action;
    }

    long matchAction(int state) {
      return actions[(state + 1) * stride - 1];
    }

    void setMatchAction(int state, long action) {
      actions[(state + 1) * stride - 1] = action;
    }

    /** Returns the table trimmed to the states that were allocated. */
    long[] actions() {
      int length = stateCount * stride;
      return actions.length == length ? actions : Arrays.copyOf(actions, length);
    }

    private void ensureStateCapacity(int minStates) {
      if (allocatedStates >= minStates) {
        return;
      }
      int newStates = Math.max(minStates, Math.max(4, allocatedStates * 2));
      newStates = Math.min(newStates, maxStates);
      actions = Arrays.copyOf(actions, Math.toIntExact((long) newStates * stride));
      allocatedStates = newStates;
    }
  }

  /**
   * Builds sorted code point boundaries from all CHAR_RANGE and CHAR_CLASS instructions. The last
   * class extends to {@link Utils#MAX_RUNE}: a class starting above it could never be matched, so
   * it would only widen every row.
   */
  private static int[] buildBoundaries(Prog prog) {
    IntArrayList bounds = new IntArrayList();
    bounds.add(0);
    for (int i = 0; i < prog.size(); i++) {
      int op = prog.opCode(i);
      if (op == InstOp.OP_CHAR_RANGE) {
        int lo = prog.charRangeLo(i);
        int hi = prog.charRangeHi(i);
        bounds.add(lo);
        if (hi < Utils.MAX_RUNE) {
          bounds.add(hi + 1);
        }
        if (prog.foldCase(i)) {
          for (int r = lo; r <= hi; r++) {
            int folded = Inst.simpleFold(r);
            while (folded != r) {
              bounds.add(folded);
              if (folded < Utils.MAX_RUNE) {
                bounds.add(folded + 1);
              }
              folded = Inst.simpleFold(folded);
            }
          }
        }
      } else if (op == InstOp.OP_CHAR_CLASS) {
        int[] ranges = prog.charClassRanges(i);
        for (int j = 0; j < ranges.length; j += 2) {
          bounds.add(ranges[j]);
          if (ranges[j + 1] < Utils.MAX_RUNE) {
            bounds.add(ranges[j + 1] + 1);
          }
        }
      }
    }
    return bounds.toSortedUniqueArray();
  }

  // -------------------------------------------------------------------------
  // Search
  // -------------------------------------------------------------------------

  /**
   * Searches for a match in the given text starting at position 0. Convenience overload that
   * delegates to {@link #search(String, int, int, boolean, int)}.
   *
   * @param text the input text
   * @param endMatch if true, the match must cover the entire text
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match
   */
  int[] search(String text, boolean endMatch, int nsubmatch) {
    return search(new StringInputScanner(text), 0, text.length(), endMatch, nsubmatch);
  }

  int[] search(InputScanner text, boolean endMatch, int nsubmatch) {
    return search(text, 0, text.length(), endMatch, nsubmatch);
  }

  int[] search(InputScanner text, boolean endMatch, int nsubmatch, int[] reuseGroups) {
    return search(text, 0, text.length(), endMatch, nsubmatch, reuseGroups);
  }

  int[] search(String text, boolean endMatch, int nsubmatch, int[] reuseGroups) {
    return search(new StringInputScanner(text), 0, text.length(), endMatch, nsubmatch, reuseGroups);
  }

  int[] search(String text, int startPos, int endPos, boolean endMatch, int nsubmatch) {
    return search(new StringInputScanner(text), startPos, endPos, endMatch, nsubmatch);
  }

  int[] search(InputScanner text, int startPos, int endPos, boolean endMatch, int nsubmatch) {
    return search(text, startPos, endPos, endMatch, nsubmatch, null);
  }

  int[] search(
      String text, int startPos, int endPos, boolean endMatch, int nsubmatch, int[] reuseGroups) {
    return search(new StringInputScanner(text), startPos, endPos, endMatch, nsubmatch, reuseGroups);
  }

  int[] search(
      InputScanner text,
      int startPos,
      int endPos,
      boolean endMatch,
      int nsubmatch,
      int[] reuseGroups) {
    return search(text, startPos, endPos, endMatch, nsubmatch, reuseGroups, null);
  }

  int[] search(
      InputScanner text,
      int startPos,
      int endPos,
      boolean endMatch,
      int nsubmatch,
      int[] reuseGroups,
      int[] scratchCap) {
    GraphemeSupport.Context graphemeContext =
        GraphemeSupport.Context.create(text, hasGraphemeSemantics);
    int dollarPos = dollarPos(text, endMatch);
    boolean terminalEndMatch = endMatch || (anchorEnd && dollarPos < 0);
    if (terminalEndMatch || !hasNonTerminalMatch) {
      if (text instanceof StringInputScanner scanner) {
        return searchTerminalString(
            scanner,
            startPos,
            endPos,
            terminalEndMatch,
            dollarPos,
            nsubmatch,
            reuseGroups,
            scratchCap,
            graphemeContext);
      }
      if (text instanceof Utf8InputScanner scanner) {
        return searchTerminalUtf8(
            scanner,
            startPos,
            endPos,
            terminalEndMatch,
            dollarPos,
            nsubmatch,
            reuseGroups,
            scratchCap,
            graphemeContext);
      }
    }
    return search(
        text,
        startPos,
        endPos,
        endMatch,
        dollarPos,
        nsubmatch,
        reuseGroups,
        scratchCap,
        graphemeContext);
  }

  @MaxBytecodeSize(
      value = 640,
      reason =
          "Loop root: the general one-pass search loop, compiled on its own. Leaves ~5% headroom"
              + " after compacting transitions and outlining terminal-match paths. A/B OnePass"
              + " matches() and capture rows before raising this.")
  private int[] search(
      InputScanner text,
      int startPos,
      int endPos,
      boolean endMatch,
      int dollarPos,
      int nsubmatch,
      int[] reuseGroups,
      int[] scratchCap,
      GraphemeSupport.Context graphemeContext) {
    int ncap = 2 * Math.max(nsubmatch, 1);
    int[] cap = scratchCapBuffer(scratchCap, reuseGroups, ncap, startPos);

    int stateOffset = 0;
    boolean matched = false;
    int[] bestCap = reuseGroups != null && reuseGroups.length >= ncap ? reuseGroups : new int[ncap];

    int[] trans = transitions;
    long[] slow = slowActions;
    int matchColumn = boundaries.length;
    int[] lowMap = lowClassMap;
    String stringText =
        text instanceof StringInputScanner stringScanner ? stringScanner.text() : null;

    int pos = startPos;
    // Main loop: process characters from startPos to endPos-1.  The match check at endPos is
    // handled after the loop to avoid a redundant pos >= endPos comparison on every iteration.
    while (pos < endPos) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      // Check match condition at current state BEFORE consuming next character.
      if (!endMatch && (!anchorEnd || pos == dollarPos)) {
        int matchEntry = trans[stateOffset + matchColumn];
        if (matchEntry != FAST_NO_ACTION
            && (matchEntry >= 0
                || applyTransitionConditions(
                    slow[-(matchEntry + 2)], text, pos, cap, graphemeContext))) {
          if (ncap > 1) {
            cap[1] = pos;
          }
          matched = true;
          System.arraycopy(cap, 0, bestCap, 0, ncap);
        }
      }

      // Read next character — ASCII fast path avoids codePointAt/charCount overhead.
      int nextPos;
      int cls;
      if (stringText != null) {
        char ch = stringText.charAt(pos);
        if (ch < 256) {
          nextPos = pos + 1;
          cls = lowMap[ch];
        } else if (Character.isHighSurrogate(ch)
            && pos + 1 < endPos
            && Character.isLowSurrogate(stringText.charAt(pos + 1))) {
          nextPos = pos + 2;
          cls = classOf(Character.toCodePoint(ch, stringText.charAt(pos + 1)));
        } else {
          nextPos = pos + 1;
          cls = classOf(ch);
        }
      } else {
        int c = text.asciiAt(pos);
        if (c >= 0) {
          nextPos = pos + 1;
          cls = lowMap[c];
        } else {
          long decoded = text.decodeForward(pos);
          int cp = InputScanner.codePoint(decoded);
          nextPos = InputScanner.position(decoded);
          cls = classOf(cp);
        }
      }

      // Class columns and state offsets are always valid for a well-formed OnePass automaton,
      // so no bounds check is needed on the transition array.
      int next = trans[stateOffset + cls];
      if (next == FAST_NO_ACTION) {
        break;
      }

      if (next >= 0) {
        stateOffset = next;
      } else {
        long slowAction = slow[-(next + 2)];
        if (!applyTransitionConditions(slowAction, text, pos, cap, graphemeContext)) {
          break;
        }
        stateOffset = (int) (slowAction >>> INDEX_SHIFT);
      }
      pos = nextPos;
    }

    // Final match check at endPos (the position after the last character).
    if (pos == endPos) {
      int matchEntry = trans[stateOffset + matchColumn];
      if (matchEntry != FAST_NO_ACTION
          && (matchEntry >= 0
              || applyTransitionConditions(
                  slow[-(matchEntry + 2)], text, pos, cap, graphemeContext))) {
        if (ncap > 1) {
          cap[1] = pos;
        }
        matched = true;
        System.arraycopy(cap, 0, bestCap, 0, ncap);
      }
    }

    if (!matched) {
      return null;
    }
    if (endMatch && bestCap[1] != endPos) {
      return null;
    }
    if (anchorEnd && bestCap[1] != endPos && bestCap[1] != dollarPos) {
      return null;
    }
    return bestCap;
  }

  /** Allocates or reuses a non-aliased capture scratch buffer initialized with {@code startPos}. */
  @SuppressWarnings("ReferenceEquality")
  private static int[] scratchCapBuffer(
      int[] scratchCap, int[] reuseGroups, int ncap, int startPos) {
    int[] cap =
        scratchCap != null && scratchCap != reuseGroups && scratchCap.length >= ncap
            ? scratchCap
            : new int[ncap];
    Arrays.fill(cap, 0, ncap, -1);
    cap[0] = startPos;
    return cap;
  }

  private int dollarPos(InputScanner text, boolean endMatch) {
    return !endMatch && dollarAnchorEnd
        ? text.trailingLineTerminatorStart(dollarAnchorUnixLines, text.length())
        : -1;
  }

  private int[] searchTerminalString(
      StringInputScanner scanner,
      int startPos,
      int endPos,
      boolean endMatch,
      int dollarPos,
      int nsubmatch,
      int[] reuseGroups,
      int[] scratchCap,
      GraphemeSupport.Context graphemeContext) {
    int ncap = 2 * Math.max(nsubmatch, 1);
    int[] cap = scratchCapBuffer(scratchCap, reuseGroups, ncap, startPos);

    int stateOffset =
        terminalStringEndState(scanner, scanner.text(), startPos, endPos, cap, graphemeContext);
    return finishTerminalSearch(
        scanner, stateOffset, endPos, endMatch, dollarPos, ncap, reuseGroups, cap, graphemeContext);
  }

  private int[] searchTerminalUtf8(
      Utf8InputScanner scanner,
      int startPos,
      int endPos,
      boolean endMatch,
      int dollarPos,
      int nsubmatch,
      int[] reuseGroups,
      int[] scratchCap,
      GraphemeSupport.Context graphemeContext) {
    int ncap = 2 * Math.max(nsubmatch, 1);
    int[] cap = scratchCapBuffer(scratchCap, reuseGroups, ncap, startPos);

    int clampedStart = Math.max(0, startPos);
    int clampedLimit = Math.min(endPos, scanner.length);
    int stateOffset =
        terminalUtf8EndState(scanner, clampedStart, clampedLimit, endPos, cap, graphemeContext);
    return finishTerminalSearch(
        scanner, stateOffset, endPos, endMatch, dollarPos, ncap, reuseGroups, cap, graphemeContext);
  }

  private int[] finishTerminalSearch(
      InputScanner scanner,
      int stateOffset,
      int endPos,
      boolean endMatch,
      int dollarPos,
      int ncap,
      int[] reuseGroups,
      int[] cap,
      GraphemeSupport.Context graphemeContext) {
    if (stateOffset < 0) {
      return null;
    }
    int matchPos = cap[1];
    if (endMatch) {
      if (matchPos != endPos) {
        return null;
      }
    } else if (anchorEnd && matchPos != endPos && matchPos != dollarPos) {
      return null;
    }
    int matchEntry = transitions[stateOffset + boundaries.length];
    if (matchEntry == FAST_NO_ACTION) {
      return null;
    }
    if (matchEntry < 0
        && !applyTransitionConditions(
            slowActions[-(matchEntry + 2)], scanner, matchPos, cap, graphemeContext)) {
      return null;
    }
    int[] result = reuseGroups != null && reuseGroups.length >= ncap ? reuseGroups : new int[ncap];
    System.arraycopy(cap, 0, result, 0, ncap);
    return result;
  }

  /**
   * Traverses a String match whose only eligible match check is at loop exit (either {@code
   * endMatch} is true, or no match state has outgoing transitions). Records the stop position in
   * {@code cap[1]} and returns the state offset, or {@code -1} if no match is possible.
   */
  private int terminalStringEndState(
      InputScanner scanner,
      String text,
      int startPos,
      int endPos,
      int[] cap,
      GraphemeSupport.Context graphemeContext) {
    int[] trans = transitions;
    int[] lowClasses = lowClassMap;
    int stateOffset = 0;
    int pos = Math.max(0, startPos);
    int limit = Math.min(endPos, text.length());
    while (pos < limit) {
      // Bottom-tested counted loop so C2 keeps ++pos < limit as the backedge, enabling loop
      // strip mining, charAt range-check elimination, and unrolling.
      int next = 0;
      do {
        char ch = text.charAt(pos);
        if (ch >= 256) {
          break;
        }
        next = trans[stateOffset + lowClasses[ch]];
        if (next < 0) {
          break;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        stateOffset = next;
      } while (++pos < limit);
      if (pos >= limit) {
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int nextPos = pos + 1;
      if (next >= 0) {
        long stepped = stepNonAsciiString(text, pos, limit, stateOffset);
        next = (int) (stepped >>> 32);
        nextPos = (int) stepped;
      }
      if (next < 0) {
        if (next == FAST_NO_ACTION) {
          cap[1] = pos;
          return stateOffset;
        }
        long action = slowActions[-(next + 2)];
        if ((action & EMPTY_MASK) != 0 && !checkEmptyFlags(action, scanner, pos, graphemeContext)) {
          return -1;
        }
        int capMask = (int) (action >>> CAP_SHIFT);
        while (capMask != 0) {
          int reg = Integer.numberOfTrailingZeros(capMask);
          if (reg >= cap.length) {
            break;
          }
          cap[reg] = pos;
          capMask &= capMask - 1;
        }
        next = (int) (action >>> INDEX_SHIFT);
      }
      stateOffset = next;
      pos = nextPos;
    }
    if (pos != endPos) {
      return -1;
    }
    cap[1] = endPos;
    return stateOffset;
  }

  /**
   * Traverses a UTF-8 match whose only eligible match check is at loop exit (either {@code
   * endMatch} is true, or no match state has outgoing transitions). Records the stop position in
   * {@code cap[1]} and returns the state offset, or {@code -1} if no match is possible.
   */
  private int terminalUtf8EndState(
      Utf8InputScanner scanner,
      int startPos,
      int limitPos,
      int endPos,
      int[] cap,
      GraphemeSupport.Context graphemeContext) {
    int[] trans = transitions;
    int[] lowClasses = lowClassMap;
    byte[] bytes = scanner.bytes;
    int base = scanner.offset;
    int stateOffset = 0;
    int i = Math.max(0, base + startPos);
    int limit = Math.min(base + limitPos, bytes.length);
    while (i < limit) {
      int next = 0;
      do {
        int b = bytes[i];
        if (b < 0) {
          break;
        }
        next = trans[stateOffset + lowClasses[b]];
        if (next < 0) {
          break;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        stateOffset = next;
      } while (++i < limit);
      if (i >= limit) {
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int nextI = i + 1;
      if (next >= 0) {
        long stepped = stepNonAsciiUtf8(scanner, i, base, stateOffset);
        next = (int) (stepped >>> 32);
        nextI = (int) stepped;
      }
      if (next < 0) {
        int pos = i - base;
        if (next == FAST_NO_ACTION) {
          cap[1] = pos;
          return stateOffset;
        }
        long action = slowActions[-(next + 2)];
        if ((action & EMPTY_MASK) != 0 && !checkEmptyFlags(action, scanner, pos, graphemeContext)) {
          return -1;
        }
        int capMask = (int) (action >>> CAP_SHIFT);
        while (capMask != 0) {
          int reg = Integer.numberOfTrailingZeros(capMask);
          if (reg >= cap.length) {
            break;
          }
          cap[reg] = pos;
          capMask &= capMask - 1;
        }
        next = (int) (action >>> INDEX_SHIFT);
      }
      stateOffset = next;
      i = nextI;
    }
    if (i != base + endPos) {
      return -1;
    }
    cap[1] = endPos;
    return stateOffset;
  }

  private long stepNonAsciiString(String text, int pos, int limit, int stateOffset) {
    char ch = text.charAt(pos);
    int nextPos = pos + 1;
    int cp = ch;
    if (Character.isHighSurrogate(ch)
        && nextPos < limit
        && Character.isLowSurrogate(text.charAt(nextPos))) {
      cp = Character.toCodePoint(ch, text.charAt(nextPos));
      nextPos++;
    }
    int next = transitions[stateOffset + classIndex(boundaries, cp)];
    return ((long) next << 32) | (nextPos & 0xFFFFFFFFL);
  }

  private long stepNonAsciiUtf8(Utf8InputScanner scanner, int i, int base, int stateOffset) {
    long decoded = scanner.decodeForward(i - base);
    int next = transitions[stateOffset + classOf(InputScanner.codePoint(decoded))];
    int nextI = base + InputScanner.position(decoded);
    return ((long) next << 32) | (nextI & 0xFFFFFFFFL);
  }

  private boolean checkEmptyFlags(
      long action, InputScanner text, int pos, GraphemeSupport.Context context) {
    int reqEmpty = (int) (action & EMPTY_MASK);
    return (reqEmpty & ~emptyFlags(text, pos, context)) == 0;
  }

  private boolean applyTransitionConditions(
      long action, InputScanner text, int pos, int[] cap, GraphemeSupport.Context graphemeContext) {
    int reqEmpty = (int) (action & EMPTY_MASK);
    if (reqEmpty != 0 && (reqEmpty & ~emptyFlags(text, pos, graphemeContext)) != 0) {
      return false;
    }
    int capMask = (int) ((action >>> CAP_SHIFT) & CAP_REG_MASK);
    if (capMask != 0) {
      applyCaptures(capMask, pos, cap);
    }
    return true;
  }

  /** Returns flags exact on every bit some action tests; see {@link #build(Prog)}. */
  private int emptyFlags(InputScanner text, int pos, GraphemeSupport.Context context) {
    return Nfa.emptyFlags(text, pos, hasGraphemeSemantics, context, testsWordFlags, testsTextFlags);
  }

  /** Maps a code point to its equivalence class index. */
  private int classOf(int cp) {
    if (cp < 256 && cp >= 0) {
      return lowClassMap[cp];
    }
    return classIndex(boundaries, cp);
  }

  private static int classIndex(int[] boundaries, int cp) {
    int idx = Arrays.binarySearch(boundaries, cp);
    return idx >= 0 ? idx : -idx - 2;
  }

  /**
   * Builds a 256-element lookup table mapping Latin-1 code points (0–255) to their equivalence
   * class indices, one fill per boundary interval.
   */
  private static int[] buildLowClassMap(int[] boundaries) {
    int[] map = new int[256];
    for (int i = 0; i < boundaries.length && boundaries[i] < 256; i++) {
      int end = i + 1 < boundaries.length ? Math.min(boundaries[i + 1], 256) : 256;
      Arrays.fill(map, boundaries[i], end, i);
    }
    return map;
  }

  /** Applies capture register updates from a pre-extracted capture mask at the given position. */
  private static void applyCaptures(int mask, int pos, int[] cap) {
    while (mask != 0) {
      int reg = Integer.numberOfTrailingZeros(mask);
      if (reg >= cap.length) {
        break;
      }
      cap[reg] = pos;
      mask &= mask - 1; // clear lowest set bit
    }
  }

  /** Prevents instantiation via no-arg constructor. */
  private OnePass() {
    throw new AssertionError("non-instantiable");
  }
}

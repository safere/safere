// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pike VM NFA execution engine. Simulates all possible NFA threads in lockstep, tracking submatch
 * boundaries. At most one thread exists per NFA state at any time, guaranteeing linear-time
 * matching.
 *
 * <p>This is a port of RE2's {@code nfa.cc}, adapted for Java's Unicode code point model.
 *
 * <p>Usage:
 *
 * <pre>
 *   Regexp re = Parser.parse("(\\w+)@(\\w+)", flags);
 *   Prog prog = Compiler.compile(re);
 *   int[] result = Nfa.search(prog, "user@host", Anchor.UNANCHORED,
 *                             MatchKind.FIRST_MATCH, prog.numCaptures());
 *   // result[0..1] = full match, result[2..3] = group 1, etc.
 * </pre>
 */
final class Nfa {
  /** Anchor mode for matching. */
  enum Anchor {
    /** Match anywhere in the text. */
    UNANCHORED,
    /** Match only at the start of the text. */
    ANCHORED
  }

  /** Match semantics. */
  enum MatchKind {
    /** Leftmost-biased match (Perl-like). Stops at the first match found. */
    FIRST_MATCH,
    /** Leftmost-longest match (POSIX-like). Keeps searching for longer matches. */
    LONGEST_MATCH,
    /** Match must cover the entire text. Implies anchored + longest. */
    FULL_MATCH
  }

  // TODO(#98): Replace int[] with Guava ImmutableIntArray to get proper value semantics.
  private static final class NfaThread {
    int id;
    final int[] capture;
    int graphemeStart;

    NfaThread(int threadArraySize) {
      this.capture = new int[threadArraySize];
    }
  }

  private enum QueueLayout {
    THREADS,
    INSTRUCTIONS,
    INSTRUCTIONS_AND_STARTS
  }

  private static final class QueueState {
    final NfaThread[] threads;
    // Flattened scalar programs need only an instruction and, for bounds, the candidate start.
    // The end is the input position at which MATCH wins.
    final int[] flatIds;
    int[] flatStarts;
    int size = 0;

    final int[] visitedInst;
    int visitedGeneration = 1;
    // Only a cluster instruction can have multiple visit variants at a position. Keep the
    // other marks in visitedInst, plus a sparse list for delayed-queue checkpoints.
    final Set<Long> visitedGrapheme;
    final IntArrayList visitedIds;
    final boolean hasGraphemeSemantics;

    QueueState(int progSize, boolean hasGraphemeSemantics, QueueLayout layout) {
      this.threads = layout == QueueLayout.THREADS ? new NfaThread[progSize + 1] : null;
      this.flatIds = layout != QueueLayout.THREADS ? new int[progSize + 1] : null;
      this.flatStarts =
          layout == QueueLayout.INSTRUCTIONS_AND_STARTS
              ? new int[Math.min(16, progSize + 1)]
              : null;
      this.visitedInst = new int[progSize + 1];
      this.visitedIds = hasGraphemeSemantics ? new IntArrayList() : null;
      this.visitedGrapheme = hasGraphemeSemantics ? new HashSet<>() : null;
      this.hasGraphemeSemantics = hasGraphemeSemantics;
    }

    boolean isEmpty() {
      return size == 0;
    }

    void markVisited(int id) {
      if (hasGraphemeSemantics && visitedInst[id] != visitedGeneration) {
        visitedIds.add(id);
      }
      visitedInst[id] = visitedGeneration;
    }

    void clear() {
      size = 0;
      if (hasGraphemeSemantics) {
        visitedGrapheme.clear();
        visitedIds.clear();
      }
      visitedGeneration++;
      if (visitedGeneration == 0) {
        Arrays.fill(visitedInst, 0);
        visitedGeneration = 1;
      }
    }
  }

  private static final class AddToThreadqStack {
    // High word: -1 for an instruction, a nonnegative restore slot, or an encoded completion.
    // Low word: instruction ID plus consumed-input bit, or the saved register value.
    private long[] frames = new long[32];
    private byte[] seen;
    private int[] forcedExits;
    private int[] entryEpoch;
    private int epoch = 1;
    private int size;

    void invalidateEntries() {
      if (entryEpoch != null && ++epoch == 0) {
        Arrays.fill(entryEpoch, 0);
        epoch = 1;
      }
    }

    // Return whether the previous entry is still live. A stamp survives only within
    // one expansion and until the first restore, completion or failed assertion.
    boolean recordLoopEntry(int reg, int loopCount) {
      if (loopCount == 1) {
        return false;
      }
      if (entryEpoch == null || entryEpoch.length < loopCount) {
        entryEpoch = new int[loopCount];
      }
      boolean live = entryEpoch[reg] == epoch;
      entryEpoch[reg] = epoch;
      return live;
    }

    void clear() {
      size = 0;
    }

    boolean isEmpty() {
      return size == 0;
    }

    void pushInstruction(int id, boolean consumedInput) {
      ensureCapacity(size + 1);
      frames[size++] = (-1L << 32) | ((long) id << 1) | (consumedInput ? 1 : 0);
    }

    void pushRestore(int restoreIndex, int restoreValue) {
      ensureCapacity(size + 1);
      frames[size++] = ((long) restoreIndex << 32) | Integer.toUnsignedLong(restoreValue);
    }

    void pushCompletion(int instructionId) {
      ensureCapacity(size + 1);
      frames[size++] = (long) (-2 - instructionId) << 32;
    }

    long pop() {
      return frames[--size];
    }

    // All checks for a loop register share its exit (including finite repetitions).
    // -1 means the loop has not written pos yet, 0 means follow the original exit.
    private int resolveExit(Prog prog, int start) {
      int id = start;
      while (id != 0 && prog.opCode(id) == InstOp.OP_PROGRESS_CHECK) {
        int link = forcedExits[prog.arg(id)];
        if (link < 0) {
          break;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordNfaCompactionStep();
        }
        id = link == 0 ? prog.out1(id) : link;
      }
      // Later writes can extend this path, but cannot invalidate any forced step.
      while (start != id) {
        int reg = prog.arg(start);
        int link = forcedExits[reg];
        forcedExits[reg] = id;
        start = link == 0 ? prog.out1(start) : link;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordNfaCompactionStep();
        }
      }
      return id;
    }

    private void resolveBranches(Prog prog, int ncapture, int limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(limit);
      }
      if (forcedExits == null || forcedExits.length < prog.numLoopRegs()) {
        forcedExits = new int[prog.numLoopRegs()];
      }
      Arrays.fill(forcedExits, 0, prog.numLoopRegs(), -1);

      // Expansion starts with fresh registers or after consuming input. A loop restore
      // therefore marks the first write of pos. Replay those writes in push order so
      // each branch sees exactly its own set of forced exits. Store the resolved target
      // in the frame itself, preserving the consumed-input bit.
      for (int i = 0; i < limit; i++) {
        long frame = frames[i];
        int tag = (int) (frame >> 32);
        if (tag >= ncapture) {
          forcedExits[tag - ncapture] = 0;
        } else if (tag == -1) {
          int id = resolveExit(prog, (int) frame >>> 1);
          frames[i] = (-1L << 32) | ((long) id << 1) | (frame & 1);
        }
      }
    }

    // Within one expansion each register changes only to pos, so there is at most one live
    // restore per written register. Keep at most one completion and one deferred branch per
    // instruction as well. Leave a program's worth of slack between compactions.
    void compact(Prog prog, int ncapture) {
      if (seen == null || seen.length < prog.size()) {
        seen = new byte[prog.size()];
      } else {
        Arrays.fill(seen, 0, prog.size(), (byte) 0);
      }
      // Scan in pop order. The first completion sets the visited mark permanently for this
      // queue. The first branch to a destination will likewise finish before any older copy
      // can run, with higher-priority captures. All frames share the same consumed-input bit.
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(size);
      }
      boolean resolved = false;
      int dst = size;
      for (int i = size - 1; i >= 0; i--) {
        long frame = frames[i];
        int tag = (int) (frame >> 32);
        if (tag < 0) {
          int id = tag == -1 ? (int) frame >>> 1 : -2 - tag;
          // Only a pending check needs loop state. Resolve the untouched prefix once,
          // before any of its frames move. Ordinary branches need no forward pass.
          if (!resolved && tag == -1 && prog.opCode(id) == InstOp.OP_PROGRESS_CHECK) {
            resolveBranches(prog, ncapture, i + 1);
            resolved = true;
            frame = frames[i];
            id = (int) frame >>> 1;
          }
          int flag = tag == -1 ? 1 : 2;
          if ((seen[id] & flag) != 0) {
            continue;
          }
          seen[id] = (byte) (seen[id] | flag);
        }
        frames[--dst] = frame;
      }
      size -= dst;
      System.arraycopy(frames, dst, frames, 0, size);
    }

    private void ensureCapacity(int minCapacity) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordNfaFrames(minCapacity);
      }
      if (minCapacity <= frames.length) {
        return;
      }
      int newCapacity = frames.length * 2;
      while (newCapacity < minCapacity) {
        newCapacity *= 2;
      }
      frames = Arrays.copyOf(frames, newCapacity);
    }
  }

  private Prog prog;
  private int ncapture;

  /** Total thread array size: ncapture slots for captures + numLoopRegs for progress checks. */
  private int threadArraySize;

  private boolean longest;
  private boolean endmatch;
  private EngineContext context;

  // One bounded decode per position, shared by queue admission and the scalar search loop.
  private int queueDecodePos;
  private long queueDecoded;

  private long decodeForQueue(InputScanner text, int pos) {
    if (queueDecodePos != pos) {
      queueDecoded = decodeAtConsumeBoundary(text, pos);
      queueDecodePos = pos;
    }
    return queueDecoded;
  }

  private QueueLayout queueLayout = QueueLayout.THREADS;
  private boolean matched;
  private int[] bestMatch;
  private int searchEnd;
  private final AddToThreadqStack addToThreadqStack = new AddToThreadqStack();

  // QueueState pool
  private final List<QueueState> queueStatePool = new ArrayList<>();

  private void addThread(QueueState q, int id, int[] captureSource, int graphemeStart) {
    // Each queue owns its inactive slots as well as its live threads. Refill slots in priority
    // order instead of returning every thread to a separate pool at every input position.
    NfaThread t = q.threads[q.size];
    if (t == null) {
      t = new NfaThread(threadArraySize);
      q.threads[q.size] = t;
    }
    t.id = id;
    if (captureSource != null) {
      System.arraycopy(captureSource, 0, t.capture, 0, threadArraySize);
    } else {
      Arrays.fill(t.capture, -1);
    }
    t.graphemeStart = graphemeStart;
    q.size++;
  }

  private QueueState allocQueueState() {
    if (!queueStatePool.isEmpty()) {
      return queueStatePool.remove(queueStatePool.size() - 1);
    }
    return new QueueState(prog.size(), prog.hasGraphemeSemantics(), queueLayout);
  }

  private void freeQueueState(QueueState q) {
    q.clear();
    queueStatePool.add(q);
  }

  private Nfa(Prog prog, EngineContext context, int ncapture, boolean longest, boolean endmatch) {
    this.prog = prog;
    this.ncapture = ncapture;
    this.threadArraySize = ncapture + prog.numLoopRegs();
    this.longest = longest;
    this.endmatch = endmatch;
    this.context = context;
    queueDecodePos = Integer.MIN_VALUE;
    this.bestMatch = new int[ncapture];
    Arrays.fill(bestMatch, -1);
  }

  static Nfa getOrCreate(
      Nfa cached,
      Prog prog,
      EngineContext context,
      int ncapture,
      boolean longest,
      boolean endmatch) {
    if (cached != null && cached.canReuse(prog, ncapture)) {
      cached.reset(prog, context, ncapture, longest, endmatch);
      return cached;
    }
    return new Nfa(prog, context, ncapture, longest, endmatch);
  }

  private boolean canReuse(Prog prog, int ncapture) {
    int requiredThreadArraySize = ncapture + prog.numLoopRegs();
    return this.threadArraySize >= requiredThreadArraySize
        && this.bestMatch.length >= ncapture
        && this.prog.size() >= prog.size()
        && this.prog.hasGraphemeSemantics() == prog.hasGraphemeSemantics();
  }

  private void reset(
      Prog prog, EngineContext context, int ncapture, boolean longest, boolean endmatch) {
    this.prog = prog;
    this.ncapture = ncapture;
    this.threadArraySize = ncapture + prog.numLoopRegs();
    this.longest = longest;
    this.endmatch = endmatch;
    this.context = context;
    queueDecodePos = Integer.MIN_VALUE;
    this.matched = false;
    if (this.bestMatch.length < ncapture) {
      this.bestMatch = new int[ncapture];
    }
    Arrays.fill(this.bestMatch, 0, ncapture, -1);
    this.addToThreadqStack.clear();
  }

  void releaseInputContext() {
    context = null;
  }

  int[] runSearch(boolean anchored, MatchKind kind, int nsubmatch, int endPos) {
    return runSearch(anchored, kind, nsubmatch, endPos, null);
  }

  int[] runSearch(boolean anchored, MatchKind kind, int nsubmatch, int endPos, int[] reuseGroups) {
    return runSearch(anchored, kind, nsubmatch, endPos, reuseGroups, null);
  }

  int[] runSearch(
      boolean anchored,
      MatchKind kind,
      int nsubmatch,
      int endPos,
      int[] reuseGroups,
      FindTailMemo tailMemo) {
    QueueLayout layout = QueueLayout.THREADS;
    // Keep warm capture queues when a caller reuses this NFA for a bounds-only search.
    boolean hasWarmThreadQueues = queueLayout == QueueLayout.THREADS && !queueStatePool.isEmpty();
    if (!hasWarmThreadQueues && prog.didFlatten() && ncapture == 2 && prog.supportsFlatNfa()) {
      layout =
          nsubmatch > 0 || longest || reuseGroups != null
              ? QueueLayout.INSTRUCTIONS_AND_STARTS
              : QueueLayout.INSTRUCTIONS;
    }
    if (queueLayout != layout) {
      queueStatePool.clear();
      queueLayout = layout;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.NFA);
    }
    // FindTailMemo is sound only for leftmost-first searches; longest-mode skips lower-priority
    // threads with later start positions, which would misclassify skipped threads as failed.
    assert tailMemo == null || !longest;
    FindTailMemo activeTailMemo = longest ? null : tailMemo;
    if (prog.hasGraphemeClusterInstruction()) {
      doSearchEveryCharPosition(anchored, activeTailMemo);
    } else {
      doSearch(anchored, activeTailMemo);
    }

    if (!matched) {
      return null;
    }
    if (activeTailMemo != null) {
      activeTailMemo.finishSearch(bestMatch[1]);
    }
    if (kind == MatchKind.FULL_MATCH && bestMatch[1] != endPos) {
      return null;
    }

    int nlen = 2 * nsubmatch;
    int[] result = reuseGroups != null && reuseGroups.length >= nlen ? reuseGroups : new int[nlen];
    int ncopy = Math.min(ncapture, result.length);
    System.arraycopy(bestMatch, 0, result, 0, ncopy);
    if (ncopy < result.length) {
      Arrays.fill(result, ncopy, result.length, -1);
    }
    return result;
  }

  int searchEnd() {
    return searchEnd;
  }

  /**
   * Searches for a match in the given text, starting from position 0.
   *
   * @param prog the compiled program
   * @param text the input text to search
   * @param anchor whether to anchor the match at the start
   * @param kind the match semantics (first, longest, or full)
   * @param nsubmatch number of submatch groups to track (including group 0 for the full match)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match. Positions are char
   *     indices into the text. {@code result[2*i]} is the start of group i, {@code result[2*i+1]}
   *     is the end. -1 means the group did not participate.
   */
  static int[] search(Prog prog, String text, Anchor anchor, MatchKind kind, int nsubmatch) {
    return search(prog, text, 0, text.length(), text.length(), anchor, kind, nsubmatch);
  }

  /**
   * Searches for a match in the given text, starting from the specified position.
   *
   * @param prog the compiled program
   * @param text the full input text to search
   * @param startPos the char index in {@code text} at which to begin searching
   * @param anchor whether to anchor the match at {@code startPos}
   * @param kind the match semantics (first, longest, or full)
   * @param nsubmatch number of submatch groups to track (including group 0 for the full match)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match. Positions are char
   *     indices into the full text.
   */
  static int[] search(
      Prog prog, String text, int startPos, Anchor anchor, MatchKind kind, int nsubmatch) {
    return search(prog, text, startPos, text.length(), text.length(), anchor, kind, nsubmatch);
  }

  /**
   * Searches for a match in the given text, with bounded search range.
   *
   * @param prog the compiled program
   * @param text the full input text to search
   * @param startPos the char index in {@code text} at which to begin searching
   * @param searchLimit upper bound on where to try new thread starts; only positions up to this
   *     index start new NFA threads. Active threads may still advance beyond this position. Use
   *     {@code text.length()} for unbounded search.
   * @param anchor whether to anchor the match at {@code startPos}
   * @param kind the match semantics (first, longest, or full)
   * @param nsubmatch number of submatch groups to track (including group 0 for the full match)
   * @return submatch positions as {@code int[2*nsubmatch]}, or null if no match. Positions are char
   *     indices into the full text.
   */
  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch) {
    return search(prog, text, startPos, searchLimit, text.length(), anchor, kind, nsubmatch);
  }

  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch) {
    return search(prog, text, startPos, searchLimit, endPos, 0, anchor, kind, nsubmatch);
  }

  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      int regionStart,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch) {
    return search(
        prog, text, startPos, searchLimit, endPos, regionStart, anchor, kind, nsubmatch, null);
  }

  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      int regionStart,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch,
      GraphemeSupport.Context graphemeContext) {
    return search(
        prog,
        text,
        startPos,
        searchLimit,
        endPos,
        regionStart,
        regionStart,
        endPos,
        endPos,
        0,
        endPos,
        anchor,
        kind,
        nsubmatch,
        graphemeContext);
  }

  static int[] search(
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      int endPos,
      int regionStart,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch,
      GraphemeSupport.Context graphemeContext) {
    return search(
        prog,
        text,
        startPos,
        searchLimit,
        endPos,
        regionStart,
        regionStart,
        endPos,
        endPos,
        0,
        endPos,
        anchor,
        kind,
        nsubmatch,
        graphemeContext);
  }

  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      int consumeRegionStart,
      int boundaryRegionStart,
      int boundaryEndPos,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch,
      GraphemeSupport.Context graphemeContext) {
    return search(
        prog,
        text,
        startPos,
        searchLimit,
        endPos,
        consumeRegionStart,
        boundaryRegionStart,
        boundaryEndPos,
        endPos,
        0,
        endPos,
        anchor,
        kind,
        nsubmatch,
        graphemeContext);
  }

  static int[] search(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      int consumeRegionStart,
      int boundaryRegionStart,
      int boundaryEndPos,
      int anchorEndPos,
      int emptyAnchorStartPos,
      int emptyAnchorEndPos,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch,
      GraphemeSupport.Context graphemeContext) {
    return search(
        prog,
        new StringInputScanner(text),
        startPos,
        searchLimit,
        endPos,
        consumeRegionStart,
        boundaryRegionStart,
        boundaryEndPos,
        anchorEndPos,
        emptyAnchorStartPos,
        emptyAnchorEndPos,
        anchor,
        kind,
        nsubmatch,
        graphemeContext);
  }

  static int[] search(
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      int endPos,
      int consumeRegionStart,
      int boundaryRegionStart,
      int boundaryEndPos,
      int anchorEndPos,
      int emptyAnchorStartPos,
      int emptyAnchorEndPos,
      Anchor anchor,
      MatchKind kind,
      int nsubmatch,
      GraphemeSupport.Context graphemeContext) {
    EngineContext context =
        EngineContext.create(
            prog,
            text,
            startPos,
            searchLimit,
            endPos,
            consumeRegionStart,
            boundaryRegionStart,
            boundaryEndPos,
            anchorEndPos,
            emptyAnchorStartPos,
            emptyAnchorEndPos,
            graphemeContext);
    return search(prog, context, anchor, kind, nsubmatch);
  }

  static int[] search(
      Prog prog, EngineContext context, Anchor anchor, MatchKind kind, int nsubmatch) {
    if (prog.start() == 0) {
      return null;
    }

    boolean anchored = (anchor == Anchor.ANCHORED) || prog.anchorStart();
    boolean longestMode = (kind != MatchKind.FIRST_MATCH);
    boolean endmatch = prog.anchorEnd();

    if (kind == MatchKind.FULL_MATCH) {
      anchored = true;
      endmatch = true;
      if (nsubmatch == 0) {
        nsubmatch = 1;
      }
    }

    // We always need at least capture[0..1] to track the match boundaries.
    int ncapture = 2 * Math.max(nsubmatch, 1);

    Nfa nfa = new Nfa(prog, context, ncapture, longestMode, endmatch);
    return nfa.runSearch(anchored, kind, nsubmatch, context.endPos());
  }

  /**
   * Main search loop. Iterates over each position in the text starting from {@code startPos} (plus
   * one past the end), stepping the NFA. At each position, starts a new thread if appropriate, then
   * advances all existing threads by one character.
   *
   * @param anchored whether to anchor the search at the context start
   */
  private void doSearch(boolean anchored, FindTailMemo tailMemo) {
    InputScanner text = context.text();
    int startPos = context.searchStart();
    int searchLimit = context.searchLimit();
    int endPos = context.endPos();
    QueueState runq = allocQueueState();
    QueueState nextq = allocQueueState();

    int[] initialCap = new int[threadArraySize];
    boolean flatProgram = prog.didFlatten();

    int pos = startPos;
    while (true) {
      long decoded = decodeForQueue(text, pos);
      int nextPos = InputScanner.position(decoded);

      // Start a new thread if there have not been any matches
      // (no point starting new threads to the right of an existing match).
      // Also don't start threads past searchLimit — the DFA has already determined
      // there's no match starting beyond that position.
      if (!matched && pos <= searchLimit && (!anchored || pos == startPos)) {
        Arrays.fill(initialCap, -1);
        initialCap[0] = pos;
        // Always use prog.start() (anchored start). Unanchored matching is achieved
        // by starting a new thread at each position. The startUnanchored() entry point
        // (which includes a .*? prefix) is only for the DFA engine.
        if (flatProgram) {
          addToFlatThreadq(runq, prog.start(), text, pos, initialCap, false);
        } else {
          addToThreadq(runq, prog.start(), text, pos, initialCap, false);
        }
      }

      // If all threads have died, stop if anchored or we already have a match.
      // For unanchored searches without a match, keep trying new positions.
      if (runq.isEmpty()) {
        if (anchored || matched) {
          break;
        }
        // In unanchored mode with no match yet, advance to the next position and try again.
        if (pos >= endPos) {
          break;
        }
        runq.clear();
        pos = nextPos;
        continue;
      }

      if (tailMemo != null && isPastMatch(pos) && repeatedTail(tailMemo, pos, runq, null)) {
        break;
      }
      boolean done =
          flatProgram
              ? stepFlatCodePoint(runq, nextq, text, pos, nextPos, initialCap)
              : stepCodePoint(runq, nextq, text, pos, nextPos);

      QueueState tmp = runq;
      runq = nextq;
      nextq = tmp;
      nextq.clear();

      if (done) {
        break;
      }

      if (pos >= endPos) {
        break;
      }

      pos = nextPos;
    }

    searchEnd = pos;
    freeQueueState(runq);
    freeQueueState(nextq);
  }

  /**
   * Search variant for programs consuming grapheme clusters.
   *
   * <p>Active threads consume Unicode code points. Unanchored String searches start candidates at
   * every Java character offset when {@link Prog#searchesEveryUtf16Unit()} is true (matching {@link
   * java.util.regex.Matcher}'s {@code Start} loop), and at code-point boundaries (plus the initial
   * {@code start} cursor) otherwise (matching {@link java.util.regex.Matcher}'s {@code StartS} loop
   * and SafeRE's code-point reject prefilters). A boundary assertion alone does not introduce new
   * candidate starts. Programs containing only scalar consumers and {@code \b{g}} use {@link
   * #doSearch}.
   */
  private void doSearchEveryCharPosition(boolean anchored, FindTailMemo tailMemo) {
    InputScanner text = context.text();
    int startPos = context.searchStart();
    int searchLimit = context.searchLimit();
    int lastStartPos = anchored ? Math.min(startPos, searchLimit) : searchLimit;
    int start = Math.max(0, startPos);
    QueueState runq = allocQueueState();

    QueueState[] delayedBuffer = null;
    Map<Integer, QueueState> delayedGrapheme = null;
    if (prog.hasGraphemeSemantics()) {
      delayedGrapheme = new HashMap<>();
    } else {
      delayedBuffer = new QueueState[4];
    }

    int[] initialCap = new int[threadArraySize];

    int endPos = context.endPos();
    boolean isUtf8 = text instanceof Utf8InputScanner;
    boolean skipMidSurrogateStarts = !isUtf8 && !prog.searchesEveryUtf16Unit();
    int pos = start;
    while (pos < endPos + 2) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (prog.hasGraphemeSemantics()) {
        mergeDelayedQueue(delayedGrapheme, pos, runq);
      } else {
        mergeDelayedQueue(delayedBuffer, pos, runq);
      }
      if (!matched
          && pos <= lastStartPos
          && (!skipMidSurrogateStarts || pos == start || text.isCodePointBoundary(pos))) {
        Arrays.fill(initialCap, -1);
        initialCap[0] = pos;
        addToThreadq(runq, prog.start(), text, pos, initialCap, false);
      }

      if (tailMemo != null
          && isPastMatch(pos)
          && (!runq.isEmpty() || !delayedGrapheme.isEmpty())
          && repeatedTail(tailMemo, pos, runq, delayedGrapheme)) {
        break;
      }
      int nextBoundaryPos;
      if (!runq.isEmpty()) {
        long stepResult = inputStep(text, pos);
        int cp = (int) (stepResult >>> 32);
        int nextPos = (int) stepResult;
        step(runq, delayedBuffer, delayedGrapheme, cp, text, pos, nextPos);
        nextBoundaryPos = nextPos;
      } else {
        runq.clear();
        if (isUtf8 && pos < endPos) {
          long decoded = text.decodeForward(pos);
          nextBoundaryPos = Math.max(pos + 1, InputScanner.position(decoded));
        } else {
          nextBoundaryPos = pos + 1;
        }
      }
      // This position has already had its chance to start a thread. Pending threads can still
      // complete past the last allowed start.
      if ((matched || pos >= lastStartPos)
          && runq.isEmpty()
          && (prog.hasGraphemeSemantics()
              ? delayedGrapheme.isEmpty()
              : isDelayedBufferEmpty(delayedBuffer))) {
        break;
      }
      if (isUtf8 && pos < endPos) {
        pos = nextBoundaryPos;
      } else {
        pos++;
      }
    }

    searchEnd = pos;
    freeQueueState(runq);
    if (prog.hasGraphemeSemantics()) {
      for (QueueState q : delayedGrapheme.values()) {
        freeQueueState(q);
      }
      delayedGrapheme.clear();
    } else {
      for (int i = 0; i < delayedBuffer.length; i++) {
        if (delayedBuffer[i] != null) {
          freeQueueState(delayedBuffer[i]);
          delayedBuffer[i] = null;
        }
      }
    }
  }

  private boolean isPastMatch(int pos) {
    // A search may change the previous match end. Past both boundaries, every future \G
    // assertion fails in both the search that learns a proof and the search that uses it.
    return matched && pos > bestMatch[1] && pos > context.previousMatchEnd();
  }

  private boolean repeatedTail(
      FindTailMemo memo, int pos, QueueState runq, Map<Integer, QueueState> delayed) {
    boolean instructionFailures = memo.usesInstructionFailures();
    if (instructionFailures) {
      // Mid-surrogate positions can have threads in delayed queues; wait for the next
      // code-point boundary (admitted within < 4 units by atCheckpoint with visitsEveryUnit=false).
      if (delayed != null && !delayed.isEmpty()) {
        return false;
      }
      // When \b{g} is present, threads starting at region offset 0 have different low-high
      // surrogate boundary rules than threads starting past offset 0. Only memoize searches whose
      // start already guarantees positive match start for every thread.
      if (memo.hasGraphemeBoundary()
          && !GraphemeSupport.hasPositiveMatchStart(
              context.graphemeContext(), context.searchStart())) {
        return false;
      }
    }
    if (!memo.atCheckpoint(
        pos,
        context.text(),
        !instructionFailures && delayed != null && !(context.text() instanceof Utf8InputScanner),
        runq.size)) {
      return false;
    }
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record();
    }
    IntArrayList key = memo.key();
    if (instructionFailures) {
      // Compact scalar queues store the same instruction IDs without allocating threads.
      int[] flatIds = runq.flatIds;
      if (flatIds != null) {
        for (int i = 0; i < runq.size; i++) {
          key.add(flatIds[i]);
        }
      } else if (prog.hasGraphemeClusterInstruction()) {
        for (int i = 0; i < runq.size; i++) {
          NfaThread thread = runq.threads[i];
          int id = thread.id;
          if (prog.opCode(id) == InstOp.OP_GRAPHEME_CLUSTER) {
            int variant =
                GraphemeSupport.visitVariant(
                    context.text(),
                    pos,
                    thread.graphemeStart,
                    context.consumeRegionStart(),
                    context.endPos(),
                    context.graphemeContext());
            key.add(memo.graphemeStateId(id, variant));
          } else {
            key.add(id);
          }
        }
      } else {
        for (int i = 0; i < runq.size; i++) {
          key.add(runq.threads[i].id);
        }
      }
      return memo.seen(pos);
    }
    appendTailQueue(key, runq, pos);
    if (delayed != null) {
      // A queue can already contain visited marks even if it has no live threads. Those marks
      // constrain expansions from earlier positions that have yet to reach this queue.
      delayed.forEach((position, queue) -> {
        key.add(position);
        appendTailQueue(key, queue, position);
        key.add(queue.visitedIds.size());
        for (int i = 0; i < queue.visitedIds.size(); i++) {
          key.add(queue.visitedIds.get(i));
        }
        key.add(queue.visitedGrapheme.size());
        for (long visit : queue.visitedGrapheme) {
          key.add((int) visit);
          key.add((int) (visit >>> 32));
        }
      });
    }
    return memo.seen(pos);
  }

  private void appendTailQueue(IntArrayList key, QueueState queue, int pos) {
    key.add(queue.size);
    for (int i = 0; i < queue.size; i++) {
      NfaThread thread = queue.threads[i];
      key.add(thread.id);
      if (prog.hasGraphemeSemantics()) {
        if (prog.opCode(thread.id) == InstOp.OP_GRAPHEME_CLUSTER) {
          key.add(
              GraphemeSupport.visitVariant(
                  context.text(),
                  pos,
                  thread.graphemeStart,
                  context.consumeRegionStart(),
                  context.endPos(),
                  context.graphemeContext()));
        }
        // The next epsilon expansion follows consumption and is more than one unit past the
        // match start. Even the String-specific boundary rules only distinguish start zero here.
        key.add(
            GraphemeSupport.hasPositiveMatchStart(context.graphemeContext(), thread.capture[0])
                ? 1
                : 0);
      }
      // Every enclosing loop register is already set before the thread consumes, and every
      // non-enclosing loop register is reset by LOOP_ENTER before any PROGRESS_CHECK reads it.
    }
  }

  private static boolean isDelayedBufferEmpty(QueueState[] delayedBuffer) {
    for (QueueState q : delayedBuffer) {
      if (q != null && !q.isEmpty()) {
        return false;
      }
    }
    return true;
  }

  private void mergeDelayedQueue(QueueState[] delayedBuffer, int pos, QueueState destination) {
    int idx = pos % delayedBuffer.length;
    QueueState source = delayedBuffer[idx];
    if (source == null) {
      return;
    }
    mergeQueues(source, destination, pos);
    delayedBuffer[idx] = null;
    freeQueueState(source);
  }

  private void mergeDelayedQueue(
      Map<Integer, QueueState> delayedGrapheme, int pos, QueueState destination) {
    QueueState source = delayedGrapheme.remove(pos);
    if (source == null) {
      return;
    }
    mergeQueues(source, destination, pos);
    freeQueueState(source);
  }

  private void mergeQueues(QueueState source, QueueState destination, int pos) {
    InputScanner text = context.text();
    for (int i = 0; i < source.size; i++) {
      NfaThread t = source.threads[i];
      boolean visited;
      if (prog.opCode(t.id) == InstOp.OP_GRAPHEME_CLUSTER) {
        long key = visitKey(t.id, text, pos, t.graphemeStart);
        visited = !destination.visitedGrapheme.add(key);
      } else {
        visited = destination.visitedInst[t.id] == destination.visitedGeneration;
        destination.markVisited(t.id);
      }
      if (!visited) {
        // Transfer the live thread without copying its registers. Exchange the inactive slot so
        // each record still belongs to exactly one queue, including after the source is cleared.
        source.threads[i] = destination.threads[destination.size];
        destination.threads[destination.size++] = t;
      }
    }
    source.size = 0;
  }

  private QueueState delayedQueueAt(QueueState[] delayedBuffer, int pos) {
    int idx = pos % delayedBuffer.length;
    QueueState q = delayedBuffer[idx];
    if (q == null) {
      q = allocQueueState();
      delayedBuffer[idx] = q;
    }
    return q;
  }

  private QueueState delayedQueueAt(Map<Integer, QueueState> delayedGrapheme, int pos) {
    int endPos = context.endPos();
    if (pos < 0 || pos > endPos + 1) {
      return null;
    }
    return delayedGrapheme.computeIfAbsent(pos, unused -> allocQueueState());
  }

  private long visitKey(int id, InputScanner text, int pos, int graphemeStart) {
    long instructionKey = ((long) id) << GraphemeSupport.visitKeyVariantBits();
    return instructionKey
        | GraphemeSupport.visitVariant(
            text,
            pos,
            graphemeStart,
            context.consumeRegionStart(),
            context.endPos(),
            context.graphemeContext());
  }

  private long inputStep(InputScanner text, int pos) {
    return decodeAtConsumeBoundary(text, pos, context.endPos());
  }

  private int graphemeNextPos(InputScanner text, int pos) {
    return GraphemeSupport.graphemeNextPos(text, pos, context.endPos());
  }

  private long decodeAtConsumeBoundary(InputScanner text, int pos) {
    return decodeAtConsumeBoundary(text, pos, context.endPos());
  }

  private static long decodeAtConsumeBoundary(InputScanner text, int pos, int limit) {
    if (pos < 0 || pos >= limit) {
      return InputScanner.decoded(-1, nextBoundaryPosition(pos, limit));
    }
    long decoded = text.decodeForward(pos);
    return InputScanner.position(decoded) <= limit ? decoded : text.decodeForward(pos, limit);
  }

  /**
   * Accepts a candidate under the end constraints and records it when it wins match selection.
   *
   * <p>The caller owns candidate priority, queue lifetime, and whether to stop after acceptance.
   *
   * @return whether the candidate satisfies the end constraints, even if an existing longest match
   *     remains better
   */
  private boolean acceptMatch(int[] capture, int pos) {
    if (endmatch
        && !(prog.anchorEnd()
            ? matchesEndPosition(context.text(), pos)
            : pos == context.endPos())) {
      return false;
    }
    if (!longest
        || !matched
        || capture[0] < bestMatch[0]
        || (capture[0] == bestMatch[0] && pos > bestMatch[1])) {
      System.arraycopy(capture, 0, bestMatch, 0, ncapture);
      bestMatch[1] = pos;
      matched = true;
    }
    return true;
  }

  private static int nextBoundaryPosition(int pos, int endPos) {
    return pos < endPos ? endPos : endPos + 1;
  }

  /**
   * Follows all empty transitions from {@code id0} and enqueues consuming/accepting instructions
   * (CHAR_RANGE and MATCH) into the thread queue.
   *
   * @param q the thread queue to add to
   * @param id starting instruction ID
   * @param text the input text
   * @param pos the current position in the text
   * @param t0 the current capture array (shared — will be cloned before mutation)
   */
  private void addToThreadq(
      QueueState q, int id, InputScanner text, int pos, int[] t0, boolean consumedInput) {
    AddToThreadqStack stack = addToThreadqStack;
    stack.clear();
    stack.invalidateEntries();

    int cachedFlags = -1;
    // The delayed grapheme path retains its original admission and consumption rules.
    int queueCp =
        prog.hasGraphemeClusterInstruction()
            ? Integer.MIN_VALUE
            : InputScanner.codePoint(decodeForQueue(text, pos));

    // Follow the next instruction directly. Only deferred alternatives and unwind actions need
    // stack frames; their LIFO order still determines branch priority and register restoration.
    while (id != 0 || !stack.isEmpty()) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (id == 0) {
        long frame = stack.pop();
        int restoreIndex = (int) (frame >> 32);
        if (restoreIndex != -1) {
          stack.invalidateEntries();
          if (restoreIndex >= 0) {
            t0[restoreIndex] = (int) frame;
          } else {
            // This epsilon expansion is complete; later entries at this position are skipped.
            q.markVisited(-2 - restoreIndex);
          }
          continue;
        }
        id = (int) frame >>> 1;
        consumedInput = (frame & 1) != 0;
        if (id == 0) {
          continue;
        }
      }

      if (stack.size >= 4 * prog.size()) {
        stack.compact(prog, ncapture);
      }
      int instructionId = id;
      id = 0;
      // PROGRESS_CHECK depends on the loop register and is never marked. Cluster visits
      // use their own keys because their continuation can depend on the cluster start.
      if (q.visitedInst[instructionId] == q.visitedGeneration) {
        continue;
      }
      int op = prog.opCode(instructionId);
      switch (op) {
        case InstOp.OP_FAIL -> {}

        case InstOp.OP_ALT -> {
          visitEpsilon(q, stack, instructionId);
          stack.pushInstruction(prog.out1(instructionId), consumedInput);
          id = prog.out(instructionId);
        }

        case InstOp.OP_ALT_MATCH -> {
          q.markVisited(instructionId);
          addThread(q, instructionId, t0, -1);
          stack.pushInstruction(prog.out(instructionId), consumedInput);
          id = prog.out1(instructionId);
        }

        case InstOp.OP_NOP -> {
          visitEpsilon(q, stack, instructionId);
          id = prog.out(instructionId);
        }

        case InstOp.OP_CAPTURE -> {
          visitEpsilon(q, stack, instructionId);
          int reg = prog.arg(instructionId);
          if (reg < ncapture) {
            int opos = t0[reg];
            if (opos != pos) {
              t0[reg] = pos;
              stack.pushRestore(reg, opos);
            }
          }
          id = prog.out(instructionId);
        }

        case InstOp.OP_PREVIOUS_MATCH_END -> {
          if (pos == context.previousMatchEnd()) {
            visitEpsilon(q, stack, instructionId);
            id = prog.out(instructionId);
          } else {
            stack.invalidateEntries();
            q.markVisited(instructionId);
          }
        }

        case InstOp.OP_EMPTY_WIDTH -> {
          if (cachedFlags == -1) {
            cachedFlags =
                emptyFlags(
                    text,
                    pos,
                    prog.hasGraphemeSemantics(),
                    context.graphemeContext(),
                    t0[0],
                    context.boundaryRegionStart(),
                    consumedInput,
                    context.emptyAnchorStartPos(),
                    context.emptyAnchorEndPos(),
                    context.boundaryEndPos(),
                    context.boundaryEndPos(),
                    prog.hasWordBoundary(),
                    prog.hasTextAnchor());
          }
          if ((prog.arg(instructionId) & ~cachedFlags) == 0) {
            visitEpsilon(q, stack, instructionId);
            id = prog.out(instructionId);
          } else {
            stack.invalidateEntries();
            q.markVisited(instructionId);
          }
        }

        case InstOp.OP_LOOP_ENTER -> {
          // A fresh entry whose earlier expansion at this position has completed can reach only
          // what that expansion reached, at lower priority: every enclosing loop register is
          // either an earlier position (the same behavior) or this position (the enclosing body
          // was already expanded here). An entry nested inside a still-running expansion of the
          // same loop takes priority over that expansion's remaining alternatives. Without
          // completed marks, alternating lazy/greedy nesting re-expands each inner loop
          // once per enclosing iteration, exponentially in the nesting depth.
          int loop = prog.arg(instructionId);
          int regIdx = ncapture + loop;
          int saved = t0[regIdx];
          stack.pushCompletion(instructionId);
          // LOOP_ENTER always leads to its first PROGRESS_CHECK. Fuse the reset and first
          // iteration so reentry at pos never saves a transient -1 or a redundant restore.
          if (saved != pos) {
            t0[regIdx] = pos;
            stack.pushRestore(regIdx, saved);
          }
          int check = prog.out(instructionId);
          id = prog.out(check);
          if (stack.recordLoopEntry(loop, prog.numLoopRegs()) && saved == pos) {
            // Reaching the same entry without consuming or unwinding means its earlier
            // invocation took an empty path to the exit. Any preferred consumers were
            // already queued, and replaying the path would write pos to the same slots.
            // Keep the body as fallback above the previous invocation's alternatives.
            stack.pushInstruction(id, consumedInput);
            id = prog.out1(check);
          }
        }

        case InstOp.OP_PROGRESS_CHECK -> {
          int regIdx = ncapture + prog.arg(instructionId);
          int saved = t0[regIdx];
          int out = prog.out(instructionId);
          int out1 = prog.out1(instructionId);
          if (saved == -1) {
            t0[regIdx] = pos;
            stack.pushRestore(regIdx, -1);
            id = out;
          } else if (saved == pos) {
            id = out1;
          } else {
            t0[regIdx] = pos;
            stack.pushRestore(regIdx, saved);
            if (prog.foldCase(instructionId)) {
              stack.pushInstruction(out, consumedInput);
              id = out1;
            } else {
              stack.pushInstruction(out1, consumedInput);
              id = out;
            }
          }
        }

        case InstOp.OP_CHAR_RANGE, InstOp.OP_CHAR_CLASS, InstOp.OP_MATCH -> {
          q.markVisited(instructionId);
          // A consumer that cannot match this scalar cannot contribute any accepting path.
          // Keep its visited mark, but avoid materializing capture state and a queue entry.
          if (queueCp != Integer.MIN_VALUE
              && ((op == InstOp.OP_CHAR_RANGE
                      && (queueCp < 0 || !prog.matchesChar(instructionId, queueCp)))
                  || (op == InstOp.OP_CHAR_CLASS
                      && (queueCp < 0 || !prog.matchesCharClass(instructionId, queueCp))))) {
            break;
          }
          addThread(q, instructionId, t0, -1);
        }
        case InstOp.OP_GRAPHEME_CLUSTER -> {
          if (q.visitedGrapheme.add(visitKey(instructionId, text, pos, pos))) {
            addThread(q, instructionId, t0, pos);
          }
        }
      }
    }
  }

  private void visitEpsilon(QueueState q, AddToThreadqStack stack, int id) {
    // The first path has priority. Captures affect the result but cannot select a successor.
    // A final empty iteration can revisit an active expansion with different loop progress.
    // In that case defer the mark until all branches finish, including any capture restores.
    if (prog.numLoopRegs() == 0) {
      q.markVisited(id);
    } else {
      stack.pushCompletion(id);
    }
  }

  /** Expands ordered instruction lists without interpreting explicit alternative nodes. */
  private void addToFlatThreadq(
      QueueState q, int id, InputScanner text, int pos, int[] captures, boolean consumedInput) {
    AddToThreadqStack stack = addToThreadqStack;
    stack.clear();
    int cp = InputScanner.codePoint(decodeForQueue(text, pos));
    int cachedFlags = -1;
    while (id != 0 || !stack.isEmpty()) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (id == 0) {
        long frame = stack.pop();
        int restoreIndex = (int) (frame >> 32);
        if (restoreIndex >= 0) {
          captures[restoreIndex] = (int) frame;
          continue;
        }
        id = (int) frame >>> 1;
        consumedInput = (frame & 1) != 0;
        if (id == 0) {
          continue;
        }
      }
      int instructionId = id;
      id = 0;
      // A previous expansion visited this instruction and the rest of its list with higher
      // priority. Captures do not affect recognition, and this program has no progress registers.
      if (q.visitedInst[instructionId] == q.visitedGeneration) {
        continue;
      }
      q.visitedInst[instructionId] = q.visitedGeneration;
      int next = prog.isLast(instructionId) ? 0 : instructionId + 1;
      switch (prog.opCode(instructionId)) {
        case InstOp.OP_NOP -> {
          if (next != 0) {
            stack.pushInstruction(next, consumedInput);
          }
          id = prog.out(instructionId);
        }
        case InstOp.OP_CAPTURE -> {
          // Explore the continuation before the next alternative. Restore the capture before
          // that alternative runs so losing paths cannot publish their register writes.
          if (next != 0) {
            stack.pushInstruction(next, consumedInput);
          }
          int reg = prog.arg(instructionId);
          if (reg < ncapture) {
            stack.pushRestore(reg, captures[reg]);
            captures[reg] = pos;
          }
          id = prog.out(instructionId);
        }
        case InstOp.OP_EMPTY_WIDTH -> {
          if (next != 0) {
            stack.pushInstruction(next, consumedInput);
          }
          if (cachedFlags == -1) {
            cachedFlags =
                emptyFlags(
                    text,
                    pos,
                    false,
                    context.graphemeContext(),
                    captures[0],
                    context.boundaryRegionStart(),
                    consumedInput,
                    context.emptyAnchorStartPos(),
                    context.emptyAnchorEndPos(),
                    context.boundaryEndPos(),
                    context.boundaryEndPos(),
                    prog.hasWordBoundary(),
                    prog.hasTextAnchor());
          }
          if ((prog.arg(instructionId) & ~cachedFlags) == 0) {
            id = prog.out(instructionId);
          }
        }
        case InstOp.OP_CHAR_RANGE -> {
          if (cp >= 0 && prog.matchesChar(instructionId, cp)) {
            addFlatThread(q, instructionId, captures);
          }
          id = next;
        }
        case InstOp.OP_CHAR_CLASS -> {
          if (cp >= 0 && prog.matchesCharClass(instructionId, cp)) {
            addFlatThread(q, instructionId, captures);
          }
          id = next;
        }
        case InstOp.OP_MATCH -> {
          addFlatThread(q, instructionId, captures);
          id = next;
        }
        case InstOp.OP_FAIL -> id = next;
        default ->
            throw new IllegalStateException(
                "Unsupported flattened NFA opcode: " + prog.op(instructionId));
      }
    }
  }

  private void addFlatThread(QueueState q, int id, int[] captures) {
    if (q.flatIds == null) {
      addThread(q, id, captures, -1);
      return;
    }
    q.flatIds[q.size] = id;
    if (q.flatStarts != null) {
      if (q.size == q.flatStarts.length) {
        int growth = Math.min(q.size, q.flatIds.length - q.size);
        q.flatStarts = Arrays.copyOf(q.flatStarts, q.size + growth);
      }
      q.flatStarts[q.size] = captures[0];
    }
    q.size++;
  }

  /**
   * Processes all threads in {@code rq} for the current input character. Threads at CHAR_RANGE
   * instructions that match the character are advanced to the delayed queues. Threads at MATCH
   * instructions record the match.
   *
   * @return true if the search should stop (first-match found and remaining threads cut off)
   */
  private boolean step(
      QueueState rq,
      QueueState[] delayedBuffer,
      Map<Integer, QueueState> delayedGrapheme,
      int cp,
      InputScanner text,
      int matchPos,
      int nextPos) {
    for (int threadIndex = 0; threadIndex < rq.size; threadIndex++) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      NfaThread t = rq.threads[threadIndex];
      int id = t.id;
      int[] capture = t.capture;

      if (longest
          && matched
          && bestMatch[0] != -1
          && capture[0] != -1
          && bestMatch[0] < capture[0]) {
        continue;
      }

      int op = prog.opCode(id);
      switch (op) {
        case InstOp.OP_CHAR_RANGE -> {
          if (cp >= 0 && prog.matchesChar(id, cp)) {
            QueueState destination =
                prog.hasGraphemeSemantics()
                    ? delayedQueueAt(delayedGrapheme, nextPos)
                    : delayedQueueAt(delayedBuffer, nextPos);
            if (destination != null) {
              addToThreadq(destination, prog.out(id), text, nextPos, capture, true);
            }
          }
        }

        case InstOp.OP_CHAR_CLASS -> {
          if (cp >= 0 && prog.matchesCharClass(id, cp)) {
            QueueState destination =
                prog.hasGraphemeSemantics()
                    ? delayedQueueAt(delayedGrapheme, nextPos)
                    : delayedQueueAt(delayedBuffer, nextPos);
            if (destination != null) {
              addToThreadq(destination, prog.out(id), text, nextPos, capture, true);
            }
          }
        }

        case InstOp.OP_GRAPHEME_CLUSTER -> {
          if (matchPos < context.endPos()) {
            int graphemeStart =
                Math.max(
                    context.consumeRegionStart(),
                    t.graphemeStart >= 0 ? t.graphemeStart : matchPos);
            int scalarEnd = graphemeNextPos(text, matchPos);
            QueueState destination =
                prog.hasGraphemeSemantics()
                    ? delayedQueueAt(delayedGrapheme, scalarEnd)
                    : delayedQueueAt(delayedBuffer, scalarEnd);
            if (destination != null) {
              if (scalarEnd == context.endPos()
                  || GraphemeSupport.isGraphemeClusterBoundary(
                      text, scalarEnd, graphemeStart, context.graphemeContext())) {
                addToThreadq(destination, prog.out(id), text, scalarEnd, capture, true);
              } else {
                if (destination.visitedGrapheme.add(visitKey(id, text, scalarEnd, graphemeStart))) {
                  addThread(destination, id, capture, graphemeStart);
                }
              }
            }
          }
        }

        case InstOp.OP_MATCH -> {
          if (acceptMatch(capture, matchPos) && !longest) {
            // Discard lower-priority threads here; previously queued successors still run.
            rq.clear();
            return false;
          }
        }

        case InstOp.OP_ALT_MATCH -> {
          // Optimization: if this is the first thread and we want the match, take it.
          if (longest || threadIndex == 0) {
            System.arraycopy(capture, 0, bestMatch, 0, ncapture);
            matched = true;
          }
        }

        default -> {}
      }
    }
    rq.clear();
    return false;
  }

  private boolean stepCodePoint(
      QueueState rq, QueueState nq, InputScanner text, int matchPos, int nextPos) {
    nq.clear();

    for (int threadIndex = 0; threadIndex < rq.size; threadIndex++) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      NfaThread t = rq.threads[threadIndex];
      int id = t.id;
      int[] capture = t.capture;

      if (longest
          && matched
          && bestMatch[0] != -1
          && capture[0] != -1
          && bestMatch[0] < capture[0]) {
        continue;
      }

      switch (prog.opCode(id)) {
        case InstOp.OP_CHAR_RANGE, InstOp.OP_CHAR_CLASS -> {
          // Ordinary scalar consumers were checked when admitted at this input position.
          addToThreadq(nq, prog.out(id), text, nextPos, capture, true);
        }

        case InstOp.OP_MATCH -> {
          if (acceptMatch(capture, matchPos) && !longest) {
            // Discard lower-priority threads here; previously queued successors still run.
            rq.clear();
            return false;
          }
        }

        case InstOp.OP_ALT_MATCH -> {
          // Optimization: if this is the first thread and we want the match, take it.
          if (longest || threadIndex == 0) {
            System.arraycopy(capture, 0, bestMatch, 0, ncapture);
            matched = true;
          }
        }

        default -> {}
      }
    }
    rq.clear();
    return false;
  }

  /** Steps a scalar list program; its queue contains only admitted consumers and MATCH. */
  private boolean stepFlatCodePoint(
      QueueState rq, QueueState nq, InputScanner text, int matchPos, int nextPos, int[] scratch) {
    nq.clear();
    for (int threadIndex = 0; threadIndex < rq.size; threadIndex++) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int id;
      int[] capture;
      if (rq.flatIds != null) {
        id = rq.flatIds[threadIndex];
        capture = scratch;
        if (rq.flatStarts != null) {
          capture[0] = rq.flatStarts[threadIndex];
        }
        // With instruction-only queues the scratch start can be stale. These searches only
        // return a Boolean result, and the flat program has no grapheme checks.
      } else {
        NfaThread t = rq.threads[threadIndex];
        id = t.id;
        capture = t.capture;
      }
      if (longest
          && matched
          && bestMatch[0] != -1
          && capture[0] != -1
          && bestMatch[0] < capture[0]) {
        continue;
      }
      int op = prog.opCode(id);
      if (op == InstOp.OP_MATCH) {
        if (acceptMatch(capture, matchPos) && !longest) {
          rq.clear();
          return false;
        }
      } else {
        // Admission has already checked the scalar. The eligibility gate excludes other
        // consumers and ALT_MATCH, so every remaining queued instruction advances one scalar.
        assert op == InstOp.OP_CHAR_RANGE || op == InstOp.OP_CHAR_CLASS;
        addToFlatThreadq(nq, prog.out(id), text, nextPos, capture, true);
      }
    }
    rq.clear();
    return false;
  }

  private boolean matchesEndPosition(InputScanner text, int matchPos) {
    if (matchPos == context.anchorEndPos()) {
      return true;
    }
    return prog.dollarAnchorEnd()
        && isAtTrailingLineTerminator(
            text,
            matchPos,
            prog.dollarAnchorUnixLines(),
            Math.min(context.emptyAnchorStartPos(), context.boundaryRegionStart()),
            context.anchorEndPos());
  }

  // ---------------------------------------------------------------------------
  // Empty-width flag computation
  // ---------------------------------------------------------------------------

  /**
   * Returns true if the code point is a JDK line terminator character: {@code '\n'}, {@code '\r'},
   * {@code '\u0085'} (NEXT LINE), {@code '\u2028'} (LINE SEPARATOR), or {@code '\u2029'} (PARAGRAPH
   * SEPARATOR).
   */
  static boolean isLineTerminator(int cp) {
    return cp == '\n' || cp == '\r' || cp == '\u0085' || cp == '\u2028' || cp == '\u2029';
  }

  /**
   * Returns true if {@code pos} is at the start of a trailing line terminator sequence that extends
   * to the end of the text. Used for non-multiline {@code $} (dollarAnchorEnd) matching.
   *
   * @param unixLines if true, only {@code '\n'} is recognized as a line terminator
   */
  static boolean isAtTrailingLineTerminator(InputScanner text, int pos, boolean unixLines) {
    return isAtTrailingLineTerminator(text, pos, unixLines, text.length());
  }

  static boolean isAtTrailingLineTerminator(
      InputScanner text, int pos, boolean unixLines, int logicalEndPos) {
    return isAtTrailingLineTerminator(text, pos, unixLines, 0, logicalEndPos);
  }

  private static boolean isAtTrailingLineTerminator(
      InputScanner text, int pos, boolean unixLines, int logicalStartPos, int logicalEndPos) {
    int terminatorStart = text.trailingLineTerminatorStart(unixLines, logicalEndPos);
    // A logical context starting at the LF half of CRLF contains a standalone LF.
    return terminatorStart >= 0
        && pos < logicalEndPos
        && pos == Math.max(terminatorStart, logicalStartPos);
  }

  /**
   * Computes which empty-width assertions hold at the given position in the text.
   *
   * @param text the input text
   * @param pos the position (char index) to check
   * @return a bitmask of {@link EmptyOp} flags
   */
  static int emptyFlags(String text, int pos) {
    return emptyFlags(new StringInputScanner(text), pos);
  }

  static int emptyFlags(InputScanner text, int pos) {
    return emptyFlags(text, pos, true);
  }

  static int emptyFlags(InputScanner text, int pos, boolean includeGraphemeClusterBoundary) {
    return emptyFlags(
        text, pos, includeGraphemeClusterBoundary, (GraphemeSupport.Context) null, -1, 0, false);
  }

  static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      GraphemeSupport.Context graphemeContext) {
    return emptyFlags(text, pos, includeGraphemeClusterBoundary, graphemeContext, true, true);
  }

  static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      GraphemeSupport.Context graphemeContext,
      boolean hasWordBoundary,
      boolean hasTextAnchor) {
    return emptyFlags(
        text,
        pos,
        includeGraphemeClusterBoundary,
        graphemeContext,
        -1,
        0,
        false,
        0,
        text.length(),
        text.length(),
        text.length(),
        hasWordBoundary,
        hasTextAnchor);
  }

  static int emptyFlags(
      InputScanner text, int pos, boolean includeGraphemeClusterBoundary, int matchStart) {
    return emptyFlags(
        text,
        pos,
        includeGraphemeClusterBoundary,
        (GraphemeSupport.Context) null,
        matchStart,
        0,
        false);
  }

  static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      int matchStart,
      int regionStart) {
    return emptyFlags(
        text, pos, includeGraphemeClusterBoundary, null, matchStart, regionStart, false);
  }

  private static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      GraphemeSupport.Context graphemeContext,
      int matchStart,
      int regionStart,
      boolean consumedInput) {
    return emptyFlags(
        text,
        pos,
        includeGraphemeClusterBoundary,
        graphemeContext,
        matchStart,
        regionStart,
        consumedInput,
        0,
        text.length(),
        text.length(),
        text.length(),
        true,
        true);
  }

  static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      int matchStart,
      int regionStart,
      boolean consumedInput,
      int anchorStartPos,
      int anchorEndPos,
      int boundaryEndPos,
      boolean hasWordBoundary,
      boolean hasTextAnchor) {
    return emptyFlags(
        text,
        pos,
        includeGraphemeClusterBoundary,
        (GraphemeSupport.Context) null,
        matchStart,
        regionStart,
        consumedInput,
        anchorStartPos,
        anchorEndPos,
        boundaryEndPos,
        boundaryEndPos,
        hasWordBoundary,
        hasTextAnchor);
  }

  static int emptyFlags(
      InputScanner text,
      int pos,
      boolean includeGraphemeClusterBoundary,
      GraphemeSupport.Context graphemeContext,
      int matchStart,
      int regionStart,
      boolean consumedInput,
      int anchorStartPos,
      int anchorEndPos,
      int boundaryEndPos,
      int wordBoundaryEndPos,
      boolean hasWordBoundary,
      boolean hasTextAnchor) {
    int flags = 0;

    if (hasTextAnchor) {
      flags |= anchorFlags(text, pos, anchorStartPos, anchorEndPos, regionStart);
    }

    // \b and \B
    if (hasWordBoundary) {
      int prevCp =
          pos > regionStart ? InputScanner.codePoint(text.decodeBackward(pos, regionStart)) : -1;
      boolean prevWord = prevCp >= 0 && isWordChar(prevCp);
      int nextCp =
          pos < wordBoundaryEndPos
              ? InputScanner.codePoint(text.decodeForward(pos, wordBoundaryEndPos))
              : -1;
      boolean nextWord = nextCp >= 0 && isWordChar(nextCp);
      if (prevWord != nextWord) {
        flags |= EmptyOp.WORD_BOUNDARY;
      } else {
        flags |= EmptyOp.NON_WORD_BOUNDARY;
      }

      // Unicode \b and \B
      boolean prevUnicodeWord =
          prevCp >= 0 && (prevCp < 128 ? prevWord : isUnicodeWordChar(prevCp));
      boolean nextUnicodeWord =
          nextCp >= 0 && (nextCp < 128 ? nextWord : isUnicodeWordChar(nextCp));
      if (prevUnicodeWord != nextUnicodeWord) {
        flags |= EmptyOp.UNICODE_WORD_BOUNDARY;
      } else {
        flags |= EmptyOp.UNICODE_NON_WORD_BOUNDARY;
      }
    }

    if (includeGraphemeClusterBoundary) {
      flags |=
          GraphemeSupport.boundaryFlags(
              text, pos, graphemeContext, matchStart, regionStart, consumedInput, boundaryEndPos);
    }

    return flags;
  }

  private static int anchorFlags(
      InputScanner text, int pos, int anchorStartPos, int anchorEndPos, int regionStart) {
    int flags = 0;
    // Anchoring bounds set logical line ends; transparent bounds still expose CRLF context.
    int lineContextStart = Math.min(anchorStartPos, regionStart);
    if (pos == anchorStartPos) {
      flags |= EmptyOp.BEGIN_TEXT;
      if (pos < anchorEndPos) {
        flags |= EmptyOp.BEGIN_LINE | EmptyOp.UNIX_BEGIN_LINE;
      }
    } else if (pos > anchorStartPos && pos < anchorEndPos) {
      int prev = text.codePointBefore(pos);
      if (prev == '\n') {
        flags |= EmptyOp.BEGIN_LINE | EmptyOp.UNIX_BEGIN_LINE;
      } else if (prev == '\u0085'
          || prev == '\u2028'
          || prev == '\u2029'
          || (prev == '\r' && text.asciiAt(pos) != '\n')) {
        flags |= EmptyOp.BEGIN_LINE;
      }
    }

    if (pos == anchorEndPos) {
      flags |=
          EmptyOp.END_TEXT
              | EmptyOp.END_LINE
              | EmptyOp.UNIX_END_LINE
              | EmptyOp.DOLLAR_END
              | EmptyOp.UNIX_DOLLAR_END;
    } else {
      if (pos >= anchorStartPos && pos < anchorEndPos) {
        int ch = text.codePointAt(pos);
        if (ch == '\n') {
          flags |= EmptyOp.UNIX_END_LINE;
        }
        // Standard line mode treats CRLF as one atomic terminator.
        if (isLineTerminator(ch)
            && !(ch == '\n' && pos > lineContextStart && text.asciiAt(pos - 1) == '\r')) {
          flags |= EmptyOp.END_LINE;
        }
      }
      if (isAtTrailingLineTerminator(text, pos, false, lineContextStart, anchorEndPos)) {
        flags |= EmptyOp.DOLLAR_END;
      }
      if (isAtTrailingLineTerminator(text, pos, true, lineContextStart, anchorEndPos)) {
        flags |= EmptyOp.UNIX_DOLLAR_END;
      }
    }
    return flags;
  }

  /**
   * Returns true if {@code pos} is a grapheme cluster boundary for SafeRE's supported approximation
   * of JDK {@code \X}.
   */
  static boolean isGraphemeClusterBoundary(String text, int pos) {
    return GraphemeSupport.isGraphemeClusterBoundary(text, pos);
  }

  static boolean isGraphemeClusterBoundary(
      String text, int pos, GraphemeSupport.Context graphemeContext) {
    return GraphemeSupport.isGraphemeClusterBoundary(text, pos, graphemeContext);
  }

  static boolean isGraphemeClusterBoundary(
      String text, int pos, int regionStart, GraphemeSupport.Context graphemeContext) {
    return GraphemeSupport.isGraphemeClusterBoundary(text, pos, regionStart, graphemeContext);
  }

  static boolean hasGraphemeExtendAt(String text, int pos) {
    return GraphemeSupport.hasGraphemeExtendAt(text, pos);
  }

  static boolean isExtendedPictographicAt(String text, int pos) {
    return GraphemeSupport.isExtendedPictographicAt(text, pos);
  }

  /** Returns true if the code point is a word character ({@code [A-Za-z0-9_]}). */
  static boolean isWordChar(int c) {
    return Ascii.isWordChar(c);
  }

  /** Returns true if the code point is a Unicode word character (matching {@code \w} under UCC). */
  static boolean isUnicodeWordChar(int c) {
    return Character.isAlphabetic(c)
        || Character.getType(c) == Character.NON_SPACING_MARK
        || Character.getType(c) == Character.ENCLOSING_MARK
        || Character.getType(c) == Character.COMBINING_SPACING_MARK
        || Character.isDigit(c)
        || Character.getType(c) == Character.CONNECTOR_PUNCTUATION
        || c == 0x200C // ZWNJ
        || c == 0x200D; // ZWJ
  }

  private Nfa() {
    throw new AssertionError("non-instantiable");
  }
}

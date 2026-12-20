// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;

/**
 * Matcher-owned cache of NFA continuations that cannot replace a match already found.
 *
 * <p>After a candidate is accepted the NFA stops starting threads. An observed continuation past
 * the final match cannot accept. Captures affect the reported result but not reachability. For all
 * compiler-emitted programs (which do not use {@code ALT_MATCH}), reachability past the final match
 * and previous-match boundary is union-closed over per-thread states: scalar instructions
 * (including loop-progress-guarded programs, since every enclosing loop register is already set
 * before the thread consumes and every non-enclosing loop register is reset on entry), plus the 16
 * visit variants of each {@code \X} grapheme-cluster instruction at code-point boundaries. Each
 * checkpoint remembers a set of failing states, and a later search stops when that set covers all
 * live states at the checkpoint.
 *
 * <p>Programs containing {@code ALT_MATCH} fall back to full ordered frontiers. Record observations
 * past the current candidate and retain those past the final result. Work before that endpoint is
 * charged to cursor advancement. Work beyond it learns a new key or reaches a known failed tail.
 * The program bounds the number of keys per position.
 *
 * <p>When single-level checkpoint storage would exceed the budget, the memo promotes a coarser
 * hierarchical level covering the remaining tail while restricting finer levels to a sliding window
 * ahead of the cursor. Each level spans a fixed factor of the previous level's stride, bounding
 * live checkpoints to O(L) windows while preserving linear total work O(L * N) across repeated
 * searches. If even those windows exceed the budget for a very wide program, preserve their proofs
 * because discarding them can force a full suffix scan on every match.
 */
final class FindTailMemo {
  /** Promotion threshold for indexed and staged checkpoints, excluding frontier scratch space. */
  static final long DEFAULT_MAX_BYTES = 1L * 1024 * 1024;

  private static final int PAGE_SHIFT = 6;
  private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
  private static final int LEVEL_SHIFT = 6;
  private static final int LEVEL_SLOTS = 1 << LEVEL_SHIFT;
  private static final int DENSE_CHECKPOINT_LIMIT = 8_192;
  private static final int SPARSE_CHECKPOINT_SHIFT = 4;
  private static final int MAX_LEVELS = 5;

  // Conservative retained-memory estimates matching DfaCacheBudget's 8-byte reference model.
  private static final int REFERENCE_BYTES = DfaCacheBudget.REFERENCE_BYTES;
  private static final int ARRAY_HEADER_BYTES = 16;
  // Checkpoint: 16B header + 3 ints (12B) + 2 refs (16B) = 44B -> 48B aligned.
  private static final int CHECKPOINT_OBJECT_BYTES = 48;
  private static final long PAGE_BYTES = ARRAY_HEADER_BYTES + (long) PAGE_SIZE * REFERENCE_BYTES;
  private static final long LEVEL_TABLE_BYTES =
      ARRAY_HEADER_BYTES + (long) LEVEL_SLOTS * REFERENCE_BYTES;
  private static final int INITIAL_PENDING_CAPACITY = 16;
  private static final int MAX_RETAINED_PENDING_CAPACITY = 64;
  private static final Checkpoint[] EMPTY_CHECKPOINTS = new Checkpoint[0];

  private final Prog program;
  private final long maxBytes;
  private final IntArrayList unproved;
  private final IntArrayList key = new IntArrayList();
  private final boolean hasGraphemeBoundary;
  private int[] graphemeIndex;
  private boolean denseGraphemeIndex;
  private final int stateCount;
  private final int denseMask;

  // Hierarchical levels: levels 0 .. numLevels - 2 cover a sliding LEVEL_SLOTS window ahead of
  // the cursor in ring arrays; level numLevels - 1 covers the remaining tail in pages.
  private int numLevels = 1;
  private final int[] levelShifts = new int[MAX_LEVELS];
  private final Checkpoint[][] boundedLevels = new Checkpoint[MAX_LEVELS - 1][];
  private final int[] boundedWindowStart = new int[MAX_LEVELS - 1];
  private final int[] blockEnds = new int[MAX_LEVELS];

  private Checkpoint[][] topPages;
  private int topPageBase = -1;
  private int topFirstPage;
  private int topLivePages;
  private int maxTopRelPos = -1;

  private Checkpoint[] pending = EMPTY_CHECKPOINTS;
  private int pendingSize;
  private int minPendingLevel = MAX_LEVELS;

  private long committedBytes;
  private long indexBytes;
  private long pendingBytes;
  private long peakBytes;

  private boolean hit;
  private int origin;
  private int searchStart;

  FindTailMemo(Prog program, int regionLength) {
    this(program, regionLength, DEFAULT_MAX_BYTES);
  }

  FindTailMemo(Prog program, int regionLength, long maxBytes) {
    this.program = program;
    this.maxBytes = Math.max(0L, maxBytes);
    boolean hasAltMatch = false;
    boolean graphemeBoundary = false;
    int graphemeCount = 0;
    int progSize = program.size();
    if (!program.supportsScalarTailMemo()) {
      for (int i = 0; i < progSize; i++) {
        int op = program.opCode(i);
        if (op == InstOp.OP_ALT_MATCH) {
          hasAltMatch = true;
          graphemeCount = 0;
          break;
        } else if (op == InstOp.OP_GRAPHEME_CLUSTER) {
          graphemeCount++;
        } else if (op == InstOp.OP_EMPTY_WIDTH
            && (program.arg(i) & EmptyOp.GRAPHEME_BOUNDARIES) != 0) {
          graphemeBoundary = true;
        }
      }
    }
    this.hasGraphemeBoundary = graphemeBoundary;
    stateCount = progSize + (graphemeCount << GraphemeSupport.visitKeyVariantBits());
    unproved = hasAltMatch ? null : new IntArrayList();
    int bitmapWords = (int) ((stateCount + 31L) / 32);
    int baseShift = regionLength <= DENSE_CHECKPOINT_LIMIT ? 0 : SPARSE_CHECKPOINT_SHIFT;
    denseMask = unproved == null ? 0 : Math.max(0, Integer.highestOneBit(bitmapWords / 2) - 1);
    levelShifts[0] = baseShift;
    blockEnds[0] = Integer.MAX_VALUE;
    Arrays.fill(boundedWindowStart, -1);
  }

  Prog program() {
    return program;
  }

  boolean usesInstructionFailures() {
    return unproved != null;
  }

  boolean hasGraphemeBoundary() {
    return hasGraphemeBoundary;
  }

  // A branch containing many grapheme instructions may never reach a checkpoint. Build this
  // matcher-owned index only when a queued grapheme first needs its state ID.
  private void buildGraphemeIndex() {
    int progSize = program.size();
    int graphemeCount = (stateCount - progSize) >>> GraphemeSupport.visitKeyVariantBits();
    int rankWords = 2 * ((progSize + 31) >>> 5);
    denseGraphemeIndex = graphemeCount > rankWords;
    graphemeIndex = new int[Math.min(graphemeCount, rankWords)];
    // Sparse programs store sorted instruction IDs. For dense programs store a bitmap
    // per 32 instructions and the number of grapheme instructions before that word.
    int ordinal = 0;
    for (int i = 0; i < progSize; i++) {
      if (program.opCode(i) == InstOp.OP_GRAPHEME_CLUSTER) {
        if (denseGraphemeIndex) {
          int base = 2 * (i >>> 5);
          if (graphemeIndex[base + 1] == 0) {
            graphemeIndex[base] = ordinal;
          }
          graphemeIndex[base + 1] |= 1 << i;
        } else {
          graphemeIndex[ordinal] = i;
        }
        ordinal++;
      }
    }
  }

  int graphemeStateId(int instId, int visitVariant) {
    if (graphemeIndex == null) {
      buildGraphemeIndex();
    }
    int ord;
    if (denseGraphemeIndex) {
      int base = 2 * (instId >>> 5);
      int earlierBits = (1 << instId) - 1;
      ord = graphemeIndex[base] + Integer.bitCount(graphemeIndex[base + 1] & earlierBits);
    } else {
      ord = graphemeIndex.length == 1 ? 0 : Arrays.binarySearch(graphemeIndex, instId);
    }
    return program.size() + (ord << GraphemeSupport.visitKeyVariantBits()) + visitVariant;
  }

  long estimatedBytes() {
    return committedBytes + indexBytes + pendingBytes + pendingArrayBytes();
  }

  long scratchBytesForTesting() {
    long bytes = intArrayBytes(key.capacity());
    if (unproved != null) {
      bytes += intArrayBytes(unproved.capacity());
    }
    if (graphemeIndex != null) {
      bytes += intArrayBytes(graphemeIndex.length);
    }
    return bytes;
  }

  long totalEstimatedBytesForTesting() {
    return estimatedBytes() + scratchBytesForTesting();
  }

  long peakEstimatedBytes() {
    return peakBytes;
  }

  long committedBytesForTesting() {
    return committedBytes;
  }

  int numLevelsForTesting() {
    return numLevels;
  }

  private long pendingArrayBytes() {
    return pending.length == 0 ? 0L : referenceArrayBytes(pending.length);
  }

  private static long referenceArrayBytes(int length) {
    return ARRAY_HEADER_BYTES + (long) length * REFERENCE_BYTES;
  }

  private static long intArrayBytes(int length) {
    return ARRAY_HEADER_BYTES + (((long) length * Integer.BYTES + 7L) & ~7L);
  }

  private static long checkpointBytes(Checkpoint checkpoint) {
    return CHECKPOINT_OBJECT_BYTES + intArrayBytes(checkpoint.key.length);
  }

  private void recordPeak() {
    long total = estimatedBytes();
    if (total > peakBytes) {
      peakBytes = total;
    }
  }

  void beginSearch(int origin, int start) {
    this.origin = origin;
    this.searchStart = start;
    hit = false;
    clearPending();

    int relStart = Math.max(0, start - origin);
    int topShift = levelShifts[numLevels - 1];
    int startPage = (relStart >>> topShift) >>> PAGE_SHIFT;

    // Index from the activation point so independent runs do not each allocate a region-sized
    // table. An intervening anchored operation can move the cursor back before this range.
    if (topPageBase < 0 || startPage < topPageBase) {
      resetAllLevels(startPage);
    } else {
      advanceTopLevel(startPage);
    }

    for (int l = 0; l < numLevels - 1; l++) {
      int shift = levelShifts[l];
      int newStart = relStart >>> shift;
      blockEnds[l] = windowEnd(newStart, shift);
      int oldStart = boundedWindowStart[l];
      if (oldStart < 0) {
        boundedWindowStart[l] = newStart;
      } else if (newStart != oldStart) {
        slideBoundedWindow(l, oldStart, newStart);
        boundedWindowStart[l] = newStart;
      }
    }
    blockEnds[numLevels - 1] = Integer.MAX_VALUE;
  }

  private void resetAllLevels(int startPage) {
    topPages = null;
    topPageBase = startPage;
    topFirstPage = 0;
    topLivePages = 0;
    maxTopRelPos = -1;
    for (int l = 0; l < numLevels - 1; l++) {
      boundedLevels[l] = null;
      boundedWindowStart[l] = -1;
    }
    committedBytes = 0;
    indexBytes = 0;
  }

  private void advanceTopLevel(int startPage) {
    if (topPages == null) {
      topPageBase = startPage;
      topFirstPage = 0;
      return;
    }
    int consumedPages = Math.min(topPages.length, startPage - topPageBase);
    if (consumedPages < topFirstPage) {
      // A backward search can repopulate pages we previously released.
      topFirstPage = consumedPages;
    } else if (consumedPages > topFirstPage) {
      int cleared = consumedPages - topFirstPage;
      for (int p = topFirstPage; p < consumedPages; p++) {
        Checkpoint[] page = topPages[p];
        if (page != null) {
          freeSlotArray(page);
          topPages[p] = null;
          topLivePages--;
          indexBytes -= PAGE_BYTES;
        }
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(cleared);
      }
      topFirstPage = consumedPages;
    }
    if (topFirstPage >= topPages.length || topLivePages == 0) {
      indexBytes -= referenceArrayBytes(topPages.length);
      topPages = null;
      topPageBase = startPage;
      topFirstPage = 0;
      topLivePages = 0;
      maxTopRelPos = -1;
    } else if (topFirstPage > 0 && topFirstPage >= topPages.length / 2) {
      int liveSpan = topPages.length - topFirstPage;
      int newLength = Math.max(1, Integer.highestOneBit(liveSpan) << 1);
      if (newLength > topPages.length) {
        newLength = topPages.length;
      }
      Checkpoint[][] compacted = new Checkpoint[newLength][];
      System.arraycopy(topPages, topFirstPage, compacted, 0, liveSpan);
      indexBytes += referenceArrayBytes(newLength) - referenceArrayBytes(topPages.length);
      topPages = compacted;
      topPageBase += topFirstPage;
      topFirstPage = 0;
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(liveSpan);
      }
    }
  }

  private void clearBoundedLevel(int level) {
    Checkpoint[] slots = boundedLevels[level];
    if (slots == null) {
      return;
    }
    for (int s = 0; s < LEVEL_SLOTS; s++) {
      Checkpoint c = slots[s];
      if (c != null) {
        freeChain(c);
        slots[s] = null;
      }
    }
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(LEVEL_SLOTS);
    }
  }

  private void slideBoundedWindow(int level, int oldStart, int newStart) {
    Checkpoint[] slots = boundedLevels[level];
    if (slots == null) {
      return;
    }
    int mask = LEVEL_SLOTS - 1;
    if (newStart > oldStart) {
      int delta = newStart - oldStart;
      if (delta >= LEVEL_SLOTS) {
        clearBoundedLevel(level);
        return;
      }
      for (int i = 0; i < delta; i++) {
        int slot = (oldStart + i) & mask;
        Checkpoint c = slots[slot];
        if (c != null) {
          freeChain(c);
          slots[slot] = null;
        }
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(delta);
      }
    } else {
      int delta = oldStart - newStart;
      if (delta >= LEVEL_SLOTS) {
        clearBoundedLevel(level);
        return;
      }
      for (int i = 0; i < delta; i++) {
        int slot = (newStart + LEVEL_SLOTS + i) & mask;
        Checkpoint c = slots[slot];
        if (c != null) {
          freeChain(c);
          slots[slot] = null;
        }
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(delta);
      }
    }
  }

  private void freeSlotArray(Checkpoint[] slots) {
    for (int i = 0; i < slots.length; i++) {
      Checkpoint c = slots[i];
      if (c != null) {
        freeChain(c);
      }
    }
  }

  private void freeChain(Checkpoint head) {
    for (Checkpoint c = head; c != null; c = c.next) {
      committedBytes -= checkpointBytes(c);
    }
  }

  private void clearPending() {
    for (int i = 0; i < pendingSize; i++) {
      pending[i] = null;
    }
    pendingSize = 0;
    pendingBytes = 0;
    minPendingLevel = MAX_LEVELS;
    if (pending.length > MAX_RETAINED_PENDING_CAPACITY) {
      pending = new Checkpoint[MAX_RETAINED_PENDING_CAPACITY];
    }
  }

  private static int windowEnd(int windowStart, int shift) {
    long end = ((long) windowStart + LEVEL_SLOTS) << shift;
    return end >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) end;
  }

  boolean stoppedEarly() {
    return hit;
  }

  boolean atCheckpoint(int pos, InputScanner text, boolean visitsEveryUnit, int live) {
    int relPos = pos - origin;
    int level = 0;
    while (level < numLevels - 1 && relPos >= blockEnds[level]) {
      level++;
    }
    int mask = (1 << levelShifts[level]) - 1;
    if (denseMask > mask && live >= 16) {
      // Every spacing divides the largest one. Even changing frontiers encounter a common
      // checkpoint at least once per maximum stride (allowing a code-point boundary adjustment).
      mask = Math.max(mask, Math.min(denseMask, Integer.highestOneBit(live / 8) - 1));
    }
    int offset = relPos & mask;
    // Scalar loops can step over a checkpoint inside a code point. Admit the next scalar
    // boundary in that window as well. The gap between checkpoints stays bounded.
    return offset == 0
        || (!visitsEveryUnit && offset < 4 && !text.isCodePointBoundary(pos - offset));
  }

  private int canonicalLevel(int relPos) {
    if (relPos < 0) {
      return 0;
    }
    for (int l = numLevels - 1; l > 0; l--) {
      int mask = (1 << levelShifts[l]) - 1;
      if ((relPos & mask) < 4) {
        return l;
      }
    }
    return 0;
  }

  private boolean isInActiveWindow(int relPos) {
    if (relPos < 0) {
      return false;
    }
    int level = canonicalLevel(relPos);
    if (level == numLevels - 1) {
      return true;
    }
    int slotIdx = relPos >>> levelShifts[level];
    int winStart = boundedWindowStart[level];
    return winStart >= 0 && slotIdx >= winStart && slotIdx - winStart < LEVEL_SLOTS;
  }

  private Checkpoint lookup(int pos) {
    int relPos = pos - origin;
    if (relPos < 0) {
      return null;
    }
    int level = canonicalLevel(relPos);
    if (level < numLevels - 1) {
      int slotIdx = relPos >>> levelShifts[level];
      int winStart = boundedWindowStart[level];
      if (winStart < 0 || slotIdx < winStart || slotIdx - winStart >= LEVEL_SLOTS) {
        return null;
      }
      Checkpoint[] slots = boundedLevels[level];
      if (slots == null) {
        return null;
      }
      return slots[slotIdx & (LEVEL_SLOTS - 1)];
    }
    if (topPages == null) {
      return null;
    }
    int index = relPos >>> levelShifts[level];
    int pageIndex = (index >>> PAGE_SHIFT) - topPageBase;
    if (pageIndex < topFirstPage || pageIndex >= topPages.length) {
      return null;
    }
    Checkpoint[] page = topPages[pageIndex];
    return page == null ? null : page[index & (PAGE_SIZE - 1)];
  }

  IntArrayList key() {
    key.clear();
    return key;
  }

  boolean seen(int pos) {
    Checkpoint prior = lookup(pos);
    if (usesInstructionFailures()) {
      hit = seenInstructions(pos, atPosition(prior, pos));
      return hit;
    }
    for (Checkpoint checkpoint = prior; checkpoint != null; checkpoint = checkpoint.next) {
      if (checkpoint.pos == pos && matches(checkpoint.key)) {
        hit = true;
        return true;
      }
    }
    stage(new Checkpoint(pos, key.toArray()));
    return false;
  }

  private static Checkpoint atPosition(Checkpoint checkpoint, int pos) {
    while (checkpoint != null && checkpoint.pos != pos) {
      checkpoint = checkpoint.next;
    }
    return checkpoint;
  }

  private long pendingGrowthBytes() {
    if (pendingSize < pending.length) {
      return 0L;
    }
    int newCap = pending.length == 0 ? INITIAL_PENDING_CAPACITY : pending.length * 2;
    return referenceArrayBytes(newCap) - pendingArrayBytes();
  }

  private void stage(Checkpoint checkpoint) {
    int relPos = checkpoint.pos - origin;
    if (!isInActiveWindow(relPos)) {
      return;
    }
    if (pendingSize > 0) {
      Checkpoint previous = pending[pendingSize - 1];
      if (WorkCounterConfig.ENABLED && previous.key.length == checkpoint.key.length) {
        WorkCounter.record(checkpoint.key.length);
      }
      if (Arrays.equals(previous.key, checkpoint.key)) {
        checkpoint.key = previous.key;
        previous.markShared();
        checkpoint.markShared();
      }
    }
    long cpBytes = checkpointBytes(checkpoint);
    long added = cpBytes + pendingGrowthBytes();
    int level = canonicalLevel(relPos);
    while (estimatedBytes() + added > maxBytes) {
      if (tryPromote(relPos)) {
        if (!isInActiveWindow(relPos)) {
          return;
        }
        level = canonicalLevel(relPos);
        added = cpBytes + pendingGrowthBytes();
        continue;
      }
      if (preserveProofs()) {
        break;
      }
      if (level > 0 && evictFinerThan(level, added)) {
        added = cpBytes + pendingGrowthBytes();
        continue;
      }
      return;
    }
    if (pendingSize == pending.length) {
      int newCap = pending.length == 0 ? INITIAL_PENDING_CAPACITY : pending.length * 2;
      pending = Arrays.copyOf(pending, newCap);
    }
    pending[pendingSize++] = checkpoint;
    pendingBytes += cpBytes;
    if (level < minPendingLevel) {
      minPendingLevel = level;
    }
    recordPeak();
  }

  private boolean preserveProofs() {
    // Full frontiers can have arbitrarily many distinct keys at a position. Even a per-state
    // bitmap can exceed the space available per slot for very wide programs. Reserve room for both
    // the old and incoming sets, including spare sparse capacity and code-point boundary
    // adjustments. Normal-sized programs fit in the default budget even with every window
    // populated.
    long words = (stateCount + 31L) / 32;
    long slotBytes = 4 * (2 * CHECKPOINT_OBJECT_BYTES + 2 * (ARRAY_HEADER_BYTES + 8 * words));
    return !usesInstructionFailures()
        || MAX_LEVELS * LEVEL_SLOTS * (slotBytes + 2 * REFERENCE_BYTES) > DEFAULT_MAX_BYTES;
  }

  private boolean canPromote() {
    if (numLevels >= MAX_LEVELS) {
      return false;
    }
    return levelShifts[numLevels - 1] + LEVEL_SHIFT < 30;
  }

  private boolean hasEntriesBeyond(int newBlockEnd, int incomingRelPos) {
    return incomingRelPos >= newBlockEnd
        || (pendingSize > 0 && pending[pendingSize - 1].pos - origin >= newBlockEnd)
        || maxTopRelPos >= newBlockEnd;
  }

  /**
   * Evicts fine-level checkpoints and staged observations strictly below {@code targetLevel} so
   * coarser tail checkpoints can always be retained within {@link #maxBytes}.
   */
  private boolean evictFinerThan(int targetLevel, long bytesNeeded) {
    boolean evicted = false;
    for (int l = 0; l < targetLevel; l++) {
      if (boundedLevels[l] != null) {
        clearBoundedLevel(l);
        boundedLevels[l] = null;
        indexBytes -= LEVEL_TABLE_BYTES;
        evicted = true;
        if (estimatedBytes() + bytesNeeded <= maxBytes) {
          return true;
        }
      }
    }
    if (pendingSize > 0 && minPendingLevel < targetLevel) {
      int kept = 0;
      int oldPendingSize = pendingSize;
      int newMinLevel = MAX_LEVELS;
      boolean droppedPending = false;
      for (int i = 0; i < oldPendingSize; i++) {
        Checkpoint c = pending[i];
        pending[i] = null;
        int lvl = canonicalLevel(c.pos - origin);
        if (lvl >= targetLevel) {
          pending[kept++] = c;
          if (lvl < newMinLevel) {
            newMinLevel = lvl;
          }
        } else {
          pendingBytes -= checkpointBytes(c);
          droppedPending = true;
        }
      }
      pendingSize = kept;
      minPendingLevel = newMinLevel;
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(oldPendingSize);
      }
      if (droppedPending) {
        evicted = true;
        if (pendingSize == 0) {
          pending = EMPTY_CHECKPOINTS;
        } else if (pending.length > INITIAL_PENDING_CAPACITY && pendingSize <= pending.length / 4) {
          int shrunk =
              Math.max(
                  INITIAL_PENDING_CAPACITY,
                  Integer.highestOneBit(Math.max(INITIAL_PENDING_CAPACITY, pendingSize)) << 1);
          if (shrunk < pending.length) {
            pending = Arrays.copyOf(pending, shrunk);
          }
        }
      }
    }
    return evicted;
  }

  /**
   * Promotes a coarser top level so checkpoints beyond the next coarser block boundary are thinned
   * by 1/LEVEL_SLOTS, freeing retained and staged memory while preserving linear total work.
   */
  private boolean tryPromote(int incomingRelPos) {
    if (!canPromote()) {
      return false;
    }
    int oldTop = numLevels - 1;
    int oldShift = levelShifts[oldTop];
    int newShift = oldShift + LEVEL_SHIFT;
    int relStart = Math.max(0, searchStart - origin);
    int winStart = relStart >>> oldShift;
    int newWindowEnd = windowEnd(winStart, oldShift);
    if (!hasEntriesBeyond(newWindowEnd, incomingRelPos)) {
      return false;
    }

    int newTop = numLevels;
    numLevels++;
    levelShifts[newTop] = newShift;
    blockEnds[oldTop] = newWindowEnd;
    blockEnds[newTop] = Integer.MAX_VALUE;
    boundedLevels[oldTop] = null;
    boundedWindowStart[oldTop] = winStart;

    Checkpoint[][] oldPages = topPages;
    int oldFirstPage = topFirstPage;
    if (oldPages != null) {
      indexBytes -= referenceArrayBytes(oldPages.length);
      indexBytes -= topLivePages * PAGE_BYTES;
    }

    topPages = null;
    topPageBase = (relStart >>> newShift) >>> PAGE_SHIFT;
    topFirstPage = 0;
    topLivePages = 0;
    maxTopRelPos = -1;

    // Compact pending observations first so doomed pending entries do not inflate estimatedBytes()
    // when deciding whether surviving committed checkpoints fit during migration below.
    int kept = 0;
    int oldPendingSize = pendingSize;
    int newMinLevel = MAX_LEVELS;
    for (int i = 0; i < oldPendingSize; i++) {
      Checkpoint c = pending[i];
      pending[i] = null;
      int relPos = c.pos - origin;
      if (isInActiveWindow(relPos)) {
        pending[kept++] = c;
        int lvl = canonicalLevel(relPos);
        if (lvl < newMinLevel) {
          newMinLevel = lvl;
        }
      } else {
        pendingBytes -= checkpointBytes(c);
      }
    }
    pendingSize = kept;
    minPendingLevel = newMinLevel;
    if (pending.length > MAX_RETAINED_PENDING_CAPACITY && pendingSize <= pending.length / 4) {
      int shrunk =
          Math.max(
              MAX_RETAINED_PENDING_CAPACITY,
              Integer.highestOneBit(Math.max(MAX_RETAINED_PENDING_CAPACITY, pendingSize)) << 1);
      if (shrunk < pending.length) {
        pending = Arrays.copyOf(pending, shrunk);
      }
    }
    if (WorkCounterConfig.ENABLED && oldPendingSize > 0) {
      WorkCounter.record(oldPendingSize);
    }

    // Partition oldPages into surviving top-level and bounded-window lists while subtracting all
    // doomed checkpoints from committedBytes first, so surviving entries are never falsely dropped
    // by doomed entries on later pages.
    int newMask = (1 << newShift) - 1;
    Checkpoint keptTop = null;
    Checkpoint keptBounded = null;
    if (oldPages != null) {
      for (int p = oldFirstPage; p < oldPages.length; p++) {
        Checkpoint[] page = oldPages[p];
        if (page == null) {
          continue;
        }
        for (int s = 0; s < PAGE_SIZE; s++) {
          Checkpoint c = page[s];
          while (c != null) {
            Checkpoint next = c.next;
            int relPos = c.pos - origin;
            if (relPos >= relStart && (relPos & newMask) < 4) {
              c.next = keptTop;
              keptTop = c;
            } else if (relPos >= relStart && relPos < newWindowEnd) {
              c.next = keptBounded;
              keptBounded = c;
            } else {
              c.next = null;
              committedBytes -= checkpointBytes(c);
            }
            c = next;
          }
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(PAGE_SIZE);
        }
      }
    }
    while (keptTop != null) {
      Checkpoint next = keptTop.next;
      keptTop.next = null;
      insertTopIfFits(keptTop, keptTop.pos - origin);
      keptTop = next;
    }
    while (keptBounded != null) {
      Checkpoint next = keptBounded.next;
      keptBounded.next = null;
      insertBoundedIfFits(oldTop, keptBounded, keptBounded.pos - origin);
      keptBounded = next;
    }
    recordPeak();
    return true;
  }

  private void insertBoundedIfFits(int level, Checkpoint checkpoint, int relPos) {
    Checkpoint[] slots = boundedLevels[level];
    if (slots == null) {
      if (estimatedBytes() + LEVEL_TABLE_BYTES > maxBytes && !preserveProofs()) {
        committedBytes -= checkpointBytes(checkpoint);
        return;
      }
      slots = new Checkpoint[LEVEL_SLOTS];
      boundedLevels[level] = slots;
      indexBytes += LEVEL_TABLE_BYTES;
    }
    int slot = (relPos >>> levelShifts[level]) & (LEVEL_SLOTS - 1);
    checkpoint.next = slots[slot];
    slots[slot] = checkpoint;
  }

  private void insertTopIfFits(Checkpoint checkpoint, int relPos) {
    int topShift = levelShifts[numLevels - 1];
    int index = relPos >>> topShift;
    int pageIndex = (index >>> PAGE_SHIFT) - topPageBase;
    if (pageIndex < 0) {
      committedBytes -= checkpointBytes(checkpoint);
      return;
    }
    long extraIndex = 0L;
    int newLen = topPages == null ? 0 : topPages.length;
    if (topPages == null) {
      newLen = Math.max(1, pageIndex + 1);
      extraIndex += referenceArrayBytes(newLen);
    } else if (pageIndex >= topPages.length) {
      newLen = Math.max(pageIndex + 1, topPages.length * 2);
      extraIndex += referenceArrayBytes(newLen) - referenceArrayBytes(topPages.length);
    }
    boolean needPage =
        topPages == null || pageIndex >= topPages.length || topPages[pageIndex] == null;
    if (needPage) {
      extraIndex += PAGE_BYTES;
    }
    if (estimatedBytes() + extraIndex > maxBytes && !preserveProofs()) {
      committedBytes -= checkpointBytes(checkpoint);
      return;
    }
    if (topPages == null) {
      topPages = new Checkpoint[newLen][];
      indexBytes += referenceArrayBytes(newLen);
    } else if (pageIndex >= topPages.length) {
      indexBytes += referenceArrayBytes(newLen) - referenceArrayBytes(topPages.length);
      topPages = Arrays.copyOf(topPages, newLen);
    }
    Checkpoint[] page = topPages[pageIndex];
    if (page == null) {
      page = new Checkpoint[PAGE_SIZE];
      topPages[pageIndex] = page;
      topLivePages++;
      indexBytes += PAGE_BYTES;
    }
    int slot = index & (PAGE_SIZE - 1);
    checkpoint.next = page[slot];
    page[slot] = checkpoint;
    if (relPos > maxTopRelPos) {
      maxTopRelPos = relPos;
    }
  }

  private boolean seenInstructions(int pos, Checkpoint prior) {
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(key.size());
    }
    if (prior == null) {
      stage(instructionSet(pos, key));
      return false;
    }
    unproved.clear();
    for (int i = 0; i < key.size(); i++) {
      int instruction = key.get(i);
      if (!prior.contains(instruction)) {
        unproved.add(instruction);
      }
    }
    if (unproved.isEmpty()) {
      return true;
    }
    stage(instructionSet(pos, unproved));
    return false;
  }

  private static Checkpoint instructionSet(int pos, IntArrayList ids) {
    if (ids.size() <= 1) {
      return new Checkpoint(pos, ids.toArray());
    }
    int firstWord = Integer.MAX_VALUE;
    int lastWord = -1;
    for (int i = 0; i < ids.size(); i++) {
      int word = ids.get(i) >>> 5;
      firstWord = Math.min(firstWord, word);
      lastWord = Math.max(lastWord, word);
    }
    if (lastWord - firstWord + 1 >= ids.size()) {
      return new Checkpoint(pos, ids.toSortedUniqueArray());
    }
    int[] words = new int[lastWord - firstWord + 1];
    int uniqueCount = 0;
    for (int i = 0; i < ids.size(); i++) {
      int id = ids.get(i);
      int w = (id >>> 5) - firstWord;
      int bit = 1 << id;
      if ((words[w] & bit) == 0) {
        words[w] |= bit;
        uniqueCount++;
      }
    }
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(2L * ids.size());
    }
    Checkpoint checkpoint = new Checkpoint(pos, words);
    checkpoint.bitmapStart = firstWord;
    // Count distinct bits in case a direct caller supplies duplicate IDs.
    checkpoint.keySize = uniqueCount;
    return checkpoint;
  }

  private boolean matches(int[] candidate) {
    if (candidate.length != key.size()) {
      return false;
    }
    for (int i = 0; i < candidate.length; i++) {
      if (candidate[i] != key.get(i)) {
        return false;
      }
    }
    return true;
  }

  void finishSearch(int matchEnd) {
    // Pop from the end so any promotion during commit can compact remaining
    // pending[0..pendingSize).
    while (pendingSize > 0) {
      Checkpoint checkpoint = pending[--pendingSize];
      pending[pendingSize] = null;
      pendingBytes -= checkpointBytes(checkpoint);
      if (checkpoint.pos > matchEnd) {
        commit(checkpoint);
      }
    }
    pendingBytes = 0;
    minPendingLevel = MAX_LEVELS;
    if (pending.length > MAX_RETAINED_PENDING_CAPACITY) {
      pending = new Checkpoint[MAX_RETAINED_PENDING_CAPACITY];
    }
  }

  private void commit(Checkpoint checkpoint) {
    int relPos = checkpoint.pos - origin;
    if (!isInActiveWindow(relPos)) {
      return;
    }
    int level = canonicalLevel(relPos);
    if (level < numLevels - 1) {
      commitBounded(level, relPos, checkpoint);
    } else {
      commitTop(relPos, checkpoint);
    }
  }

  private void commitBounded(int level, int relPos, Checkpoint checkpoint) {
    Checkpoint[] slots = boundedLevels[level];
    int slot = (relPos >>> levelShifts[level]) & (LEVEL_SLOTS - 1);
    if (slots != null && usesInstructionFailures()) {
      Checkpoint known = atPosition(slots[slot], checkpoint.pos);
      if (known != null) {
        mergeInto(known, checkpoint);
        return;
      }
    }
    long needed = checkpointBytes(checkpoint) + (slots == null ? LEVEL_TABLE_BYTES : 0L);
    while (estimatedBytes() + needed > maxBytes) {
      if (tryPromote(relPos)) {
        commit(checkpoint);
        return;
      }
      if (preserveProofs()) {
        break;
      }
      if (level > 0 && evictFinerThan(level, needed)) {
        continue;
      }
      return;
    }
    if (slots == null) {
      slots = new Checkpoint[LEVEL_SLOTS];
      boundedLevels[level] = slots;
      indexBytes += LEVEL_TABLE_BYTES;
    }
    checkpoint.next = slots[slot];
    slots[slot] = checkpoint;
    committedBytes += checkpointBytes(checkpoint);
    recordPeak();
  }

  private void commitTop(int relPos, Checkpoint checkpoint) {
    int topShift = levelShifts[numLevels - 1];
    int index = relPos >>> topShift;
    int pageIndex = (index >>> PAGE_SHIFT) - topPageBase;
    if (pageIndex < topFirstPage) {
      return;
    }
    if (topPages != null && pageIndex < topPages.length && topPages[pageIndex] != null) {
      if (usesInstructionFailures()) {
        Checkpoint existing = topPages[pageIndex][index & (PAGE_SIZE - 1)];
        Checkpoint known = atPosition(existing, checkpoint.pos);
        if (known != null) {
          mergeInto(known, checkpoint);
          return;
        }
      }
    }

    long extraIndex = 0L;
    int newLen = topPages == null ? 0 : topPages.length;
    if (topPages == null) {
      newLen = Math.max(1, pageIndex + 1);
      extraIndex += referenceArrayBytes(newLen);
    } else if (pageIndex >= topPages.length) {
      newLen = Math.max(pageIndex + 1, topPages.length * 2);
      extraIndex += referenceArrayBytes(newLen) - referenceArrayBytes(topPages.length);
    }
    boolean needPage =
        topPages == null || pageIndex >= topPages.length || topPages[pageIndex] == null;
    if (needPage) {
      extraIndex += PAGE_BYTES;
    }

    long cpBytes = checkpointBytes(checkpoint);
    int topLevel = numLevels - 1;
    while (estimatedBytes() + cpBytes + extraIndex > maxBytes) {
      if (tryPromote(relPos)) {
        commit(checkpoint);
        return;
      }
      if (preserveProofs()) {
        break;
      }
      if (topLevel > 0 && evictFinerThan(topLevel, cpBytes + extraIndex)) {
        continue;
      }
      return;
    }

    if (topPages == null) {
      topPages = new Checkpoint[newLen][];
      indexBytes += referenceArrayBytes(newLen);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(newLen);
      }
    } else if (pageIndex >= topPages.length) {
      indexBytes += referenceArrayBytes(newLen) - referenceArrayBytes(topPages.length);
      topPages = Arrays.copyOf(topPages, newLen);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(newLen);
      }
    }
    Checkpoint[] page = topPages[pageIndex];
    if (page == null) {
      page = new Checkpoint[PAGE_SIZE];
      topPages[pageIndex] = page;
      topLivePages++;
      indexBytes += PAGE_BYTES;
    }
    int slot = index & (PAGE_SIZE - 1);
    checkpoint.next = page[slot];
    page[slot] = checkpoint;
    committedBytes += cpBytes;
    if (relPos > maxTopRelPos) {
      maxTopRelPos = relPos;
    }
    recordPeak();
  }

  private void mergeInto(Checkpoint known, Checkpoint observed) {
    int previousSize = known.size();
    int addedSize = observed.size();
    int size = previousSize + addedSize;
    int firstWord = Math.min(known.firstWord(), observed.firstWord());
    int lastWord = Math.max(known.lastWord(), observed.lastWord());
    int wordCount = lastWord - firstWord + 1;
    int newKeyLen;
    if (wordCount < size) {
      newKeyLen = wordCount;
    } else if (known.bitmapStart >= 0) {
      newKeyLen = size;
    } else if (size > known.key.length || known.isShared()) {
      int doubled = Math.max(size, known.key.length * 2);
      long doubledDelta = intArrayBytes(doubled) - intArrayBytes(known.key.length);
      newKeyLen = estimatedBytes() + doubledDelta <= maxBytes ? doubled : size;
    } else {
      newKeyLen = known.key.length;
    }
    long oldKeyBytes = intArrayBytes(known.key.length);
    long deltaBytes = intArrayBytes(newKeyLen) - oldKeyBytes;
    if (deltaBytes > 0) {
      int relPos = observed.pos - origin;
      int level = canonicalLevel(relPos);
      while (estimatedBytes() + deltaBytes > maxBytes) {
        if (tryPromote(relPos)) {
          Checkpoint relocated = atPosition(lookup(observed.pos), observed.pos);
          if (relocated == null) {
            commit(observed);
            return;
          }
          known = relocated;
          level = canonicalLevel(relPos);
          oldKeyBytes = intArrayBytes(known.key.length);
          deltaBytes = intArrayBytes(newKeyLen) - oldKeyBytes;
          continue;
        }
        if (preserveProofs()) {
          break;
        }
        if (level > 0 && evictFinerThan(level, deltaBytes)) {
          continue;
        }
        return;
      }
    }
    mergeInstructions(known, observed, newKeyLen);
    committedBytes += intArrayBytes(known.key.length) - oldKeyBytes;
    recordPeak();
  }

  /** Merges disjoint failure sets, keeping whichever representation uses fewer words. */
  private static void mergeInstructions(Checkpoint known, Checkpoint observed, int targetCapacity) {
    // Each search visits a checkpoint once and stages only instructions it has not yet proved.
    int previousSize = known.size();
    int addedSize = observed.size();
    int size = previousSize + addedSize;
    int firstWord = Math.min(known.firstWord(), observed.firstWord());
    int lastWord = Math.max(known.lastWord(), observed.lastWord());
    int wordCount = lastWord - firstWord + 1;
    if (wordCount < size) {
      if (known.bitmapStart != firstWord || known.key.length != wordCount || known.isShared()) {
        int[] words = new int[wordCount];
        known.addToBitmap(words, firstWord);
        known.key = words;
      }
      known.bitmapStart = firstWord;
      known.keySize = size;
      observed.addToBitmap(known.key, firstWord);
      return;
    }
    if (known.bitmapStart >= 0) {
      known.key = known.sortedInstructions(size);
      known.bitmapStart = -1;
    } else if (size > known.key.length || known.isShared()) {
      known.key = Arrays.copyOf(known.key, targetCapacity);
    }
    int[] added = observed.sortedInstructions(addedSize);
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(size);
    }
    int oldIndex = previousSize - 1;
    int newIndex = addedSize - 1;
    int out = size - 1;
    while (oldIndex >= 0 && newIndex >= 0) {
      if (known.key[oldIndex] > added[newIndex]) {
        known.key[out--] = known.key[oldIndex--];
      } else {
        known.key[out--] = added[newIndex--];
      }
    }
    if (newIndex >= 0) {
      System.arraycopy(added, 0, known.key, 0, newIndex + 1);
    }
    known.keySize = size;
  }

  private static final class Checkpoint {
    private final int pos;
    private int[] key;
    // The sign bit marks a shared payload. Keeping it in this field avoids padding every
    // checkpoint for a boolean. Assigning a new size also clears the flag after a merge.
    private int keySize;
    // The bitmap covers only the words between the lowest and highest failed instruction.
    private int bitmapStart = -1;
    private Checkpoint next;

    int size() {
      return keySize & Integer.MAX_VALUE;
    }

    boolean isShared() {
      return keySize < 0;
    }

    void markShared() {
      keySize |= Integer.MIN_VALUE;
    }

    boolean contains(int id) {
      if (bitmapStart < 0) {
        return Arrays.binarySearch(key, 0, size(), id) >= 0;
      }
      int word = (id >>> 5) - bitmapStart;
      return word >= 0 && word < key.length && (key[word] & (1 << id)) != 0;
    }

    int firstWord() {
      return bitmapStart >= 0 ? bitmapStart : key[0] >>> 5;
    }

    int lastWord() {
      return bitmapStart >= 0 ? bitmapStart + key.length - 1 : key[size() - 1] >>> 5;
    }

    void addToBitmap(int[] words, int firstWord) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(bitmapStart >= 0 ? key.length : size());
      }
      if (bitmapStart >= 0) {
        int offset = bitmapStart - firstWord;
        for (int i = 0; i < key.length; i++) {
          words[offset + i] |= key[i];
        }
      } else {
        for (int i = 0; i < size(); i++) {
          int id = key[i];
          words[(id >>> 5) - firstWord] |= 1 << id;
        }
      }
    }

    int[] sortedInstructions(int capacity) {
      if (bitmapStart < 0) {
        return key;
      }
      int[] instructions = new int[capacity];
      int index = 0;
      for (int i = 0; i < key.length; i++) {
        int word = key[i];
        while (word != 0) {
          instructions[index++] = (bitmapStart + i) * 32 + Integer.numberOfTrailingZeros(word);
          word &= word - 1;
        }
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(size() + key.length);
      }
      return instructions;
    }

    Checkpoint(int pos, int[] key) {
      this.pos = pos;
      this.key = key;
      keySize = key.length;
    }
  }
}

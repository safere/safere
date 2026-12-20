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
 * the final match cannot accept. In a scalar program with no progress registers or queue-dependent
 * instructions, reachability from a queued instruction depends only on its position in the fixed
 * input and bounds. Captures affect the reported result but not reachability. Each checkpoint
 * remembers a set of failing instructions. A search can stop when that set covers all live
 * instructions at the checkpoint.
 *
 * <p>Programs that require extra state use a normalized frontier instead. Record observations past
 * the current candidate and retain those past the final result. Work before that endpoint is
 * charged to cursor advancement. Work beyond it learns a new key or reaches a known failed tail.
 * The program bounds the number of keys per position.
 *
 * <p>When single-level checkpoint storage would
 * exceed the ceiling, the memo promotes a coarser hierarchical level covering the remaining tail
 * while restricting finer levels to the current block ahead of the cursor. Each level spans a fixed
 * factor of the previous level's stride, bounding live checkpoints to O(L) blocks while preserving
 * linear total work O(L * N) across repeated searches. If even those blocks exceed the budget,
 * preserve their proofs. Discarding them can force a full suffix scan on every match.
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
  private final int denseMask;

  // Hierarchical levels: levels 0 .. numLevels - 2 cover the current block of the next coarser
  // level in flat LEVEL_SLOTS tables; level numLevels - 1 covers the remaining tail in pages.
  private int numLevels = 1;
  private final int[] levelShifts = new int[MAX_LEVELS];
  private final Checkpoint[][] boundedLevels = new Checkpoint[MAX_LEVELS - 1][];
  private final int[] boundedBlockIndex = new int[MAX_LEVELS - 1];
  private final int[] boundedFirstSlot = new int[MAX_LEVELS - 1];
  private final int[] blockEnds = new int[MAX_LEVELS];

  private Checkpoint[][] topPages;
  private int topPageBase = -1;
  private int topFirstPage;
  private int topLivePages;
  private int maxTopRelPos = -1;

  private Checkpoint[] pending = EMPTY_CHECKPOINTS;
  private int pendingSize;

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
    unproved = program.supportsScalarTailMemo() ? new IntArrayList() : null;
    int bitmapWords = (int) ((program.size() + 31L) / 32);
    int baseShift = regionLength <= DENSE_CHECKPOINT_LIMIT ? 0 : SPARSE_CHECKPOINT_SHIFT;
    denseMask = unproved == null ? 0 : Math.max(0, Integer.highestOneBit(bitmapWords / 2) - 1);
    levelShifts[0] = baseShift;
    blockEnds[0] = Integer.MAX_VALUE;
  }

  Prog program() {
    return program;
  }

  boolean usesInstructionFailures() {
    return unproved != null;
  }

  long estimatedBytes() {
    return committedBytes + indexBytes + pendingBytes + pendingArrayBytes();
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
      int nextShift = levelShifts[l + 1];
      int blockIdx = relStart >>> nextShift;
      blockEnds[l] = blockEnd(blockIdx, nextShift);
      if (blockIdx != boundedBlockIndex[l]) {
        clearBoundedLevel(l);
        boundedBlockIndex[l] = blockIdx;
        boundedFirstSlot[l] = 0;
      } else {
        int currentSlot = (relStart >>> levelShifts[l]) & (LEVEL_SLOTS - 1);
        clearBoundedSlotsBefore(l, currentSlot);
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
      boundedBlockIndex[l] = -1;
      boundedFirstSlot[l] = 0;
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
    if (topFirstPage >= topPages.length) {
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
    int first = boundedFirstSlot[level];
    for (int s = first; s < LEVEL_SLOTS; s++) {
      Checkpoint c = slots[s];
      if (c != null) {
        freeChain(c);
        slots[s] = null;
      }
    }
    if (WorkCounterConfig.ENABLED && first < LEVEL_SLOTS) {
      WorkCounter.record(LEVEL_SLOTS - first);
    }
  }

  private void clearBoundedSlotsBefore(int level, int currentSlot) {
    Checkpoint[] slots = boundedLevels[level];
    int first = boundedFirstSlot[level];
    if (currentSlot < first) {
      boundedFirstSlot[level] = currentSlot;
      return;
    }
    if (currentSlot == first) {
      return;
    }
    if (slots != null) {
      for (int s = first; s < currentSlot; s++) {
        Checkpoint c = slots[s];
        if (c != null) {
          freeChain(c);
          slots[s] = null;
        }
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(currentSlot - first);
      }
    }
    boundedFirstSlot[level] = currentSlot;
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
    if (pending.length > MAX_RETAINED_PENDING_CAPACITY) {
      pending = new Checkpoint[MAX_RETAINED_PENDING_CAPACITY];
    }
  }

  private static int blockEnd(int blockIdx, int nextShift) {
    long end = (blockIdx + 1L) << nextShift;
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
    return relPos < blockEnds[level]
        && (relPos >>> levelShifts[level + 1]) == boundedBlockIndex[level];
  }

  private Checkpoint lookup(int pos) {
    int relPos = pos - origin;
    if (relPos < 0) {
      return null;
    }
    int level = canonicalLevel(relPos);
    if (level < numLevels - 1) {
      if (relPos >= blockEnds[level]
          || (relPos >>> levelShifts[level + 1]) != boundedBlockIndex[level]) {
        return null;
      }
      Checkpoint[] slots = boundedLevels[level];
      if (slots == null) {
        return null;
      }
      int slot = (relPos >>> levelShifts[level]) & (LEVEL_SLOTS - 1);
      return slots[slot];
    }
    if (topPages == null) {
      return null;
    }
    int index = relPos >>> levelShifts[level];
    int pageIndex = (index >>> PAGE_SHIFT) - topPageBase;
    if (pageIndex < 0 || pageIndex >= topPages.length) {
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
    recordPeak();
  }

  private boolean preserveProofs() {
    // Full frontiers can have arbitrarily many distinct keys at a position. Even a scalar
    // bitmap can exceed the space available per slot. Reserve room for both the old and
    // incoming sets, including spare sparse capacity and code-point boundary adjustments.
    // Small scalar programs fit in the default budget even with every block populated.
    long words = (program.size() + 31L) / 32;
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
        boundedFirstSlot[l] = 0;
        indexBytes -= LEVEL_TABLE_BYTES;
        evicted = true;
        if (estimatedBytes() + bytesNeeded <= maxBytes) {
          return true;
        }
      }
    }
    if (pendingSize > 0) {
      int kept = 0;
      int oldPendingSize = pendingSize;
      boolean droppedPending = false;
      for (int i = 0; i < oldPendingSize; i++) {
        Checkpoint c = pending[i];
        pending[i] = null;
        if (canonicalLevel(c.pos - origin) >= targetLevel) {
          pending[kept++] = c;
        } else {
          pendingBytes -= checkpointBytes(c);
          droppedPending = true;
        }
      }
      pendingSize = kept;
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
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(oldPendingSize);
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
    int newBlockIdx = relStart >>> newShift;
    int newBlockEnd = blockEnd(newBlockIdx, newShift);
    if (!hasEntriesBeyond(newBlockEnd, incomingRelPos)) {
      return false;
    }

    int newTop = numLevels;
    numLevels++;
    levelShifts[newTop] = newShift;
    blockEnds[oldTop] = newBlockEnd;
    blockEnds[newTop] = Integer.MAX_VALUE;
    boundedLevels[oldTop] = null;
    boundedBlockIndex[oldTop] = newBlockIdx;
    boundedFirstSlot[oldTop] = (relStart >>> oldShift) & (LEVEL_SLOTS - 1);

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

    int newMask = (1 << newShift) - 1;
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
            c.next = null;
            int relPos = c.pos - origin;
            if (relPos >= 0 && (relPos & newMask) < 4) {
              insertTopIfFits(c, relPos);
            } else if (relPos >= relStart
                && relPos < newBlockEnd
                && (relPos >>> newShift) == newBlockIdx) {
              insertBoundedIfFits(oldTop, c, relPos);
            } else {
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

    // Compact pending observations against the new active windows.
    int kept = 0;
    int oldPendingSize = pendingSize;
    for (int i = 0; i < oldPendingSize; i++) {
      Checkpoint c = pending[i];
      pending[i] = null;
      int relPos = c.pos - origin;
      if (isInActiveWindow(relPos)) {
        pending[kept++] = c;
      } else {
        pendingBytes -= checkpointBytes(c);
      }
    }
    pendingSize = kept;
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
    if (slot < boundedFirstSlot[level]) {
      boundedFirstSlot[level] = slot;
    }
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
    for (int i = 0; i < ids.size(); i++) {
      int id = ids.get(i);
      words[(id >>> 5) - firstWord] |= 1 << id;
    }
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(2L * ids.size());
    }
    Checkpoint checkpoint = new Checkpoint(pos, words);
    checkpoint.bitmapStart = firstWord;
    // The scalar NFA queues each instruction at most once at a given position.
    checkpoint.keySize = ids.size();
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
    if (slot < boundedFirstSlot[level]) {
      boundedFirstSlot[level] = slot;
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
    if (pageIndex < 0) {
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

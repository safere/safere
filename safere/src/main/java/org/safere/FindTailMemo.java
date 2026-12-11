// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
 */
final class FindTailMemo {
  private static final int PAGE_SHIFT = 8;
  private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
  private static final int DENSE_CHECKPOINT_LIMIT = 8_192;
  private static final int SPARSE_CHECKPOINT_SHIFT = 4;

  private final Prog program;
  private final IntArrayList unproved;
  private Checkpoint[][] failed;
  private final List<Checkpoint> pending = new ArrayList<>();
  private final IntArrayList key = new IntArrayList();
  private boolean hit;
  private final int checkpointShift;
  private final int checkpointMask;
  private final int denseMask;
  private int origin;
  private int pageBase = -1;
  private int firstPage;

  FindTailMemo(Prog program, int regionLength) {
    this.program = program;
    unproved = program.supportsScalarTailMemo() ? new IntArrayList() : null;
    int bitmapWords = (int) ((program.size() + 31L) / 32);
    checkpointShift = regionLength <= DENSE_CHECKPOINT_LIMIT ? 0 : SPARSE_CHECKPOINT_SHIFT;
    checkpointMask = (1 << checkpointShift) - 1;
    denseMask = unproved == null ? 0 : Math.max(0, Integer.highestOneBit(bitmapWords / 2) - 1);
  }

  Prog program() {
    return program;
  }

  boolean usesInstructionFailures() {
    return unproved != null;
  }

  void beginSearch(int origin, int start) {
    this.origin = origin;
    hit = false;
    int startPage = index(start) >>> PAGE_SHIFT;
    // Index from the activation point so independent runs do not each allocate a region-sized
    // table. An intervening anchored operation can move the cursor back before this range.
    if (pageBase < 0 || startPage < pageBase) {
      pageBase = startPage;
      failed = new Checkpoint[1][];
      firstPage = 0;
    }
    int consumedPages = Math.min(failed.length, startPage - pageBase);
    if (consumedPages > firstPage) {
      Arrays.fill(failed, firstPage, consumedPages, null);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(consumedPages - firstPage);
      }
    }
    firstPage = consumedPages;
    pending.clear();
  }

  boolean stoppedEarly() {
    return hit;
  }

  boolean atCheckpoint(int pos, InputScanner text, boolean visitsEveryUnit, int live) {
    int mask = checkpointMask;
    if (denseMask > mask && live >= 16) {
      // Every spacing divides the largest one. Even changing frontiers encounter a common
      // checkpoint at least once per maximum stride (allowing a code-point boundary adjustment).
      mask = Math.max(mask, Math.min(denseMask, Integer.highestOneBit(live / 8) - 1));
    }
    int offset = (pos - origin) & mask;
    // Scalar loops can step over a checkpoint inside a code point. Admit the next scalar
    // boundary in that window as well. The gap between checkpoints stays bounded.
    return offset == 0
        || (!visitsEveryUnit && offset < 4 && !text.isCodePointBoundary(pos - offset));
  }

  private int index(int pos) {
    return (pos - origin) >>> checkpointShift;
  }

  IntArrayList key() {
    key.clear();
    return key;
  }

  boolean seen(int pos) {
    int index = index(pos);
    int pageIndex = (index >>> PAGE_SHIFT) - pageBase;
    Checkpoint[] page = pageIndex < failed.length ? failed[pageIndex] : null;
    Checkpoint prior = page == null ? null : page[index & (PAGE_SIZE - 1)];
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

  private void stage(Checkpoint checkpoint) {
    if (!pending.isEmpty()) {
      Checkpoint previous = pending.getLast();
      if (WorkCounterConfig.ENABLED && previous.key.length == checkpoint.key.length) {
        WorkCounter.record(checkpoint.key.length);
      }
      if (Arrays.equals(previous.key, checkpoint.key)) {
        checkpoint.key = previous.key;
        previous.markShared();
        checkpoint.markShared();
      }
    }
    pending.add(checkpoint);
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
    for (Checkpoint checkpoint : pending) {
      if (checkpoint.pos > matchEnd) {
        int index = index(checkpoint.pos);
        int pageIndex = (index >>> PAGE_SHIFT) - pageBase;
        if (pageIndex >= failed.length) {
          int length = Math.max(pageIndex + 1, failed.length * 2);
          failed = Arrays.copyOf(failed, length);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(length);
          }
        }
        Checkpoint[] page = failed[pageIndex];
        if (page == null) {
          page = new Checkpoint[PAGE_SIZE];
          failed[pageIndex] = page;
        }
        int slot = index & (PAGE_SIZE - 1);
        if (usesInstructionFailures()) {
          Checkpoint known = atPosition(page[slot], checkpoint.pos);
          if (known != null) {
            mergeInstructions(known, checkpoint);
            continue;
          }
        }
        checkpoint.next = page[slot];
        page[slot] = checkpoint;
      }
    }
    pending.clear();
  }

  /** Merges disjoint failure sets, keeping whichever representation uses fewer words. */
  private static void mergeInstructions(Checkpoint known, Checkpoint observed) {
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
      known.key = Arrays.copyOf(known.key, Math.max(size, known.key.length * 2));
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

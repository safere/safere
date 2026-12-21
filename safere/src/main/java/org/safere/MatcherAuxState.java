// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/**
 * Lazily allocated cold state for {@link Matcher}.
 *
 * <p>Holds state that is only written by region searches, replacement operations, and repeated-find
 * tail memoization. Ordinary {@code matches()}, {@code lookingAt()}, and {@code find()} sequences
 * leave {@code Matcher.aux} null, shrinking non-escape-analyzed {@code Matcher} allocations and
 * reducing the field count on scalar-replaced paths.
 *
 * <p>Thread-confined to its owning {@link Matcher} instance; once allocated, fields are reset in
 * place across {@code reset()}, {@code region()}, and {@code usePattern()}.
 */
final class MatcherAuxState {
  // Reuse the independent region input across successive searches and repeated region resets.
  InputScanner regionScanner;
  int regionScannerStart;
  int regionScannerEnd;
  RegionClassSearch regionClassSearch;

  // Opaque input view for a deferred region match; valid iff Matcher.deferredInRegion is true.
  // clearDeferredCaptureState() clears deferredInRegion without touching aux; this reference is
  // cleared on capture resolution, overwritten on the next deferred region match, or nulled by
  // invalidateInputViews().
  InputScanner deferredRegionScanner;
  int deferredRegionOffset;

  // Replacement state: appendReplacement/appendTail position, DFA replacement group-zero scratch,
  // and whether the active replaceFallback invocation requires inner captures.
  int appendPos;
  int[] matchOffsets;
  boolean replacementNeedsCaptures;

  // Repeated-find tail memo state for avoiding quadratic rescanning on overlapping tails.
  FindTailMemo findTailMemo;
  long findTailMemoMaxBytes = FindTailMemo.DEFAULT_MAX_BYTES;
  int findTailEnd;
  long findTailDebt;
  byte shortMemoSearches;
  boolean findTailRetryUsed;

  void discardFindTailMemo() {
    findTailMemo = null;
    findTailEnd = 0;
    findTailDebt = 0;
    shortMemoSearches = 0;
  }

  void clearFindTail() {
    if (findTailEnd != 0 || findTailRetryUsed) {
      findTailRetryUsed = false;
      discardFindTailMemo();
    }
  }

  void invalidateInputViews() {
    regionScanner = null;
    regionClassSearch = null;
    deferredRegionScanner = null;
  }
}

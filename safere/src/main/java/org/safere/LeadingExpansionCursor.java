// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/**
 * Per-search watermark for {@code LeadingExpansion} start accelerators.
 *
 * <p>A narrow leading expansion such as {@code [a-z]*@example\.com} can match a long run of its
 * leading class before the next inner candidate, causing the forward DFA or start-register search
 * to re-enter its start state at every step inside that run and repeatedly scan forward to the same
 * inner candidate and walk backward to the current position. Under bounded quarantine windows, that
 * turns a single search quadratic ({@code O(n^2)}).
 *
 * <p>Caching the earliest valid inner candidate {@code hit} found from {@code floor}, its expanded
 * run start {@code runStart}, and the latest start {@code latestStart} in {@code [runStart, hit]}
 * that still satisfies {@code minRepetition} answers repeated queries in {@code [floor,
 * latestStart]} in O(1) and resumes inner scanning past {@code hit} once the search passes {@code
 * latestStart}. Each search must call {@link #reset()} before querying a new input or search start.
 */
final class LeadingExpansionCursor {
  static final int CACHE_MISS = -2;

  private int floor;
  private int runStart;
  private int latestStart = CACHE_MISS;
  private int hit;

  /** Clears any cached watermark before starting a new search. */
  void reset() {
    latestStart = CACHE_MISS;
  }

  /**
   * Returns the cached start candidate for {@code fromIndex}, {@code -1} if the remainder of the
   * input was already proven to have no valid candidate, or {@link #CACHE_MISS} on a miss.
   */
  int cachedCandidate(int fromIndex) {
    if (latestStart == CACHE_MISS || fromIndex < floor) {
      return CACHE_MISS;
    }
    if (latestStart < 0) {
      return -1;
    }
    return fromIndex <= latestStart ? Math.max(fromIndex, runStart) : CACHE_MISS;
  }

  /**
   * Returns the earliest position at which a subsequent inner candidate can satisfy {@code
   * minRepetition} for {@code fromIndex}.
   */
  int nextInnerSearchPos(int fromIndex) {
    if (latestStart >= 0 && fromIndex >= floor && fromIndex <= hit) {
      return hit + 1;
    }
    return fromIndex;
  }

  /** Records a valid expansion {@code [runStart, hit)} found from {@code floor}. */
  void record(int floor, int runStart, int latestStart, int hit) {
    this.floor = floor;
    this.runStart = runStart;
    this.latestStart = latestStart;
    this.hit = hit;
  }

  /** Records that no valid candidate exists at or after {@code floor}. */
  void recordExhausted(int floor) {
    this.floor = floor;
    this.runStart = -1;
    this.latestStart = -1;
    this.hit = -1;
  }
}

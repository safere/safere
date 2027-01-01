// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/**
 * Bounds checking and work-budget accounting for candidate-filtering string search kernels.
 *
 * <p>Enforces SafeRE's linear-time guarantee by bounding candidate verification work. A search that
 * finishes on its own, with linear Knuth-Morris-Pratt, may spend {@code 2 * remaining} units. A
 * scan that its caller resumes may spend only in proportion to the input it has covered; see {@link
 * #outgrowsProgress}.
 */
final class WorkLimit {
  /**
   * Candidate work, in units, that a scan may do before it has covered any input. A caller that
   * resumes the scan can grant it once per call, so it stays small.
   */
  private static final int PROGRESS_ALLOWANCE = 128;

  /** Computes the maximum verification work allowed for a search over {@code remaining} bytes. */
  static long forRemaining(int remaining) {
    return Math.max(1L, (long) remaining * 2);
  }

  /** Divides the verification budget among independent passes over the same input. */
  static long shareOfRemaining(int remaining, int shares) {
    return Math.max(1L, forRemaining(remaining) / shares);
  }

  /** Checks whether candidate work has exhausted the budget. */
  static boolean isExhausted(long work, long workLimit) {
    return work >= workLimit;
  }

  /**
   * Checks whether candidate work outgrew the {@code progress} units that the scan has covered.
   *
   * <p>A budget for the whole remaining input lets a scan spend it on a few adjacent candidates. If
   * the caller then resumes from the last one, the next call gets a new budget, and the total is no
   * longer linear. A scan that stops here has spent at most {@code 2 * progress} units, plus a
   * constant and its last candidate.
   */
  static boolean outgrowsProgress(long work, int progress) {
    return work >= 2L * progress + PROGRESS_ALLOWANCE;
  }

  /** Accumulates verification work and returns the updated total. */
  static long addCandidateWork(long currentWork, int candidateCount, int matchLength) {
    return currentWork + (long) candidateCount * matchLength + Long.BYTES;
  }

  /**
   * Checks whether a candidate match starting at {@code candidate} is within search bounds.
   * Overflow-safe for inputs approaching {@link Integer#MAX_VALUE}.
   */
  static boolean candidateInBounds(int candidate, int start, int length, int matchLength) {
    return candidate >= start && candidate <= length - matchLength;
  }

  private WorkLimit() {}
}

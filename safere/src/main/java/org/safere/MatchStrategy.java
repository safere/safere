// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/** Stable strategy-level description of matching work. */
public enum MatchStrategy {
  NONE,
  LITERAL,
  CHARACTER_CLASS,
  /**
   * No longer reported: SafeRE has no dedicated keyword-alternation engine, and alternations of
   * keywords run on the general engines; inspect the reported boundary strategy instead (typically
   * {@link #DFA} or {@link #CHARACTER_CLASS}).
   *
   * @deprecated retained for source and binary compatibility; no operation reports it
   */
  @Deprecated
  KEYWORD,
  SHIFT_DFA,
  ONE_PASS,
  DFA,
  BIT_STATE,
  NFA,
  /** Exact search over ordered literal alternatives. */
  LITERAL_ALTERNATION,
  /** Boundary-only rejection of input shorter than the pattern's minimum match length. */
  LENGTH,
  /** Inner captures derived arithmetically from exact group-zero bounds. */
  FIXED_OFFSET
}

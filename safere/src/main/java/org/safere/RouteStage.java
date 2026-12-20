// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/**
 * Bit positions identifying execution routing stages observed by {@link RouteTrace} under {@code
 * -Pwork-counters}.
 */
final class RouteStage {
  /** Minimum-length rejection before engine dispatch. */
  static final int MINLEN = 1 << 0;

  /** Start-anchored literal prefix rejection. */
  static final int ANCH_LITERAL = 1 << 1;

  /** Start-anchored character-class prefix rejection. */
  static final int ANCH_CLASS = 1 << 2;

  /** Reverse-inner literal search ({@link ReverseInnerSearch}). */
  static final int RI = 1 << 3;

  /** Up-front {@link LiteralAlternation} search before ordinary engine dispatch. */
  static final int LA = 1 << 4;

  /** Direct literal runner or literal replacement/split/existence fast path. */
  static final int LIT = 1 << 5;

  /** Direct single-character-class runner or replacement/split fast path. */
  static final int SINGLE_CLASS = 1 << 6;

  /** Direct quantified-character-class runner or replacement fast path. */
  static final int CLASS_RUN = 1 << 7;

  /** Anchored {@link OnePass} primary runner or replacement fast path. */
  static final int ONEPASS = 1 << 8;

  /** Whole-input {@link ShiftDfa} runner for {@code matches()}. */
  static final int SHIFT_DFA = 1 << 9;

  /** End-anchored reverse-first search probe ({@link Pattern#endAnchoredSearchStart}). */
  static final int ENDREV = 1 << 10;

  /** Whole-input {@code (?s).*R.*} existence/tail-probe path. */
  static final int WHOLE = 1 << 11;

  /** Whole-input reject prefilter before start acceleration. */
  static final int REJECT_FIRST = 1 << 12;

  /** Start acceleration ({@link StringStartAccelerator} / {@link Utf8StartAccelerator}). */
  static final int START = 1 << 13;

  /** Tail reject prefilter after a short input's first start candidate. */
  static final int REJECT_TAIL = 1 << 14;

  /** Single-pass {@link StartRegisterSearch}. */
  static final int SRS = 1 << 15;

  /** Forward DFA search (first-match, longest-match, or existence). */
  static final int FWD = 1 << 16;

  /** Deferred nullable-loop {@code find()} bounds deferral. */
  static final int DEFER = 1 << 17;

  /** DFA sandwich group-zero start recovery ({@code Matcher.groupZeroFromEnd}). */
  static final int SANDWICH = 1 << 18;

  /** {@link LiteralAlternation} fallback after the DFA cannot decide. */
  static final int LA_AFTER = 1 << 19;

  /** Lazy fallback capture deferral after an exact-engine {@code find()}. */
  static final int LAZYCAP = 1 << 20;

  /** Bounded {@link BitState} exact search. */
  static final int BITSTATE = 1 << 21;

  /** General Pike VM {@link Nfa} exact search. */
  static final int NFA = 1 << 22;

  static final int COUNT = 23;
  static final int ALL_MASK = (1 << COUNT) - 1;

  private RouteStage() {}

  static String name(int stageBit) {
    return switch (stageBit) {
      case MINLEN -> "MINLEN";
      case ANCH_LITERAL -> "ANCH_LITERAL";
      case ANCH_CLASS -> "ANCH_CLASS";
      case RI -> "RI";
      case LA -> "LA";
      case LIT -> "LIT";
      case SINGLE_CLASS -> "SINGLE_CLASS";
      case CLASS_RUN -> "CLASS_RUN";
      case ONEPASS -> "ONEPASS";
      case SHIFT_DFA -> "SHIFT_DFA";
      case ENDREV -> "ENDREV";
      case WHOLE -> "WHOLE";
      case REJECT_FIRST -> "REJECT_FIRST";
      case START -> "START";
      case REJECT_TAIL -> "REJECT_TAIL";
      case SRS -> "SRS";
      case FWD -> "FWD";
      case DEFER -> "DEFER";
      case SANDWICH -> "SANDWICH";
      case LA_AFTER -> "LA_AFTER";
      case LAZYCAP -> "LAZYCAP";
      case BITSTATE -> "BITSTATE";
      case NFA -> "NFA";
      default -> "UNKNOWN(0x" + Integer.toHexString(stageBit) + ")";
    };
  }
}

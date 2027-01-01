// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

/**
 * Immutable tuning policy and diagnostic metadata for start-position and DFA accelerators.
 *
 * <p>Callers compare the work an accelerator saves with the cost of the path it replaces. DFA start
 * acceleration uses {@code minProfitableSkip} to credit only positions bypassed by each scan,
 * excluding positions already consumed by the DFA. Literal-search anchor verification instead uses
 * {@code minDensityStride} to compare candidate density with a direct substring search. Repeated
 * unprofitable calls consume the strike budget and trigger bounded quarantine windows.
 *
 * @param minProfitableSkip Minimum skip distance (in chars or bytes) required for this accelerator
 *     to be profitable over direct scalar DFA execution.
 * @param strikeBudget Unsuccessful-call allowance before declaring adaptive defeat. DFA callers
 *     scale this by {@code minProfitableSkip} and account for partial losses in input units.
 * @param minDensityStride Minimum candidate stride (in chars or bytes) for literal-search anchor
 *     verification to be profitable over direct substring search.
 * @param initialQuarantineWindow Span of input to skip acceleration over on the first defeat.
 * @param maxQuarantineWindow Ceiling on the quarantine window under exponential backoff.
 * @param isExactMatchCandidate Whether this accelerator identifies an exact candidate match start
 *     that can be validated directly.
 * @param chargesSkips Whether matcher-level calls are charged to the start backoff. Exact-match
 *     accelerators are not (see {@code Matcher.startAccelerationAllowed}), nor are leading
 *     expansions over a wide class (see {@link #WIDE_LEADING_EXPANSION}).
 * @param strategy The diagnostic strategy associated with this accelerator, or {@code null} if
 *     none.
 */
record AcceleratorPolicy(
    int minProfitableSkip,
    int strikeBudget,
    int minDensityStride,
    int initialQuarantineWindow,
    int maxQuarantineWindow,
    boolean isExactMatchCandidate,
    boolean chargesSkips,
    MatchStrategy strategy) {

  // TODO: Conduct systematic empirical micro-benchmarking across diverse CPU architectures (x86
  // AVX-512/AVX2, ARM Neon) to precisely tune minimum profitable skip thresholds.

  AcceleratorPolicy {
    // DFA start acceleration keeps its deficit, which stays below the loss limit plus one call's
    // shortfall, in the packed AdaptiveBackoff state.
    if (minProfitableSkip < 0
        || strikeBudget < 0
        || (long) strikeBudget * minProfitableSkip + minProfitableSkip > AdaptiveBackoff.MAX_DEFICIT
        || initialQuarantineWindow <= 0
        || maxQuarantineWindow < initialQuarantineWindow) {
      throw new IllegalArgumentException("invalid accelerator policy");
    }
  }

  /**
   * Candidate strikes tolerated before quarantining an accelerator.
   *
   * <p>Allow a short run of unprofitable calls before falling back to scalar DFA execution or
   * direct substring search. Profitable calls can repay strikes, so brief changes in input density
   * do not immediately disable an otherwise useful accelerator.
   */
  private static final int DEFAULT_STRIKE_BUDGET = 16;

  /**
   * Cheap interior-hit rejections before switching to alternating class scans.
   *
   * <p>A small bounded allowance avoids a second scanner on short runs of nearby candidates. Longer
   * runs use the leading class to skip dense interior hits in bulk.
   */
  static final int FIXED_OFFSET_CLASS_CHEAP_REJECTIONS = 4;

  /** Rejected multi-offset literal hits before consulting a small ASCII leading class. */
  static final int FIXED_OFFSET_LITERAL_CHEAP_REJECTIONS = 4;

  /** Consecutive fresh leading probes with short skips before abandoning the filter. */
  static final int FIXED_OFFSET_SHORT_PROBE_LIMIT = 4;

  /** Skip required to repay restarting the literal scan after a fresh leading probe. */
  static final int FIXED_OFFSET_LITERAL_MIN_LEADING_SKIP = 32;

  /** Minimum remaining window over which an alternate multi-offset filter can repay setup. */
  static final int FIXED_OFFSET_LITERAL_MIN_REMAINING = 256;

  /**
   * Consecutive dense non-line-start hits before a line-anchor scan switches from searching for its
   * inner literal or class to stepping between line starts.
   */
  static final int LINE_ANCHOR_FALSE_HIT_LIMIT = 4;

  /**
   * Minimum stride between non-line-start hits for a line-anchor inner scan to remain profitable
   * over stepping between line starts.
   */
  static final int LINE_ANCHOR_MIN_FALSE_HIT_STRIDE = 32;

  /**
   * Candidate stride below which a candidate counts as a strike.
   *
   * <p>Break-even for a literal scan: anchoring on a single character saves roughly 0.1 ns/byte
   * over {@link String#indexOf(String, int)} and spends one verification per anchor occurrence, so
   * it stops paying at roughly one candidate per 64-90 bytes.
   */
  private static final int DEFAULT_MIN_DENSITY_STRIDE = 64;

  /** Initial quarantine window (in bytes/chars) after repeated unprofitable calls. */
  private static final int DEFAULT_INITIAL_QUARANTINE_WINDOW = 2048;

  /** Maximum quarantine window (in bytes/chars) under exponential backoff. */
  private static final int DEFAULT_MAX_QUARANTINE_WINDOW = 65536;

  private static AcceleratorPolicy of(
      int minProfitableSkip, boolean isExactMatchCandidate, MatchStrategy strategy) {
    return new AcceleratorPolicy(
        minProfitableSkip,
        DEFAULT_STRIKE_BUDGET,
        DEFAULT_MIN_DENSITY_STRIDE,
        DEFAULT_INITIAL_QUARANTINE_WINDOW,
        DEFAULT_MAX_QUARANTINE_WINDOW,
        isExactMatchCandidate,
        !isExactMatchCandidate,
        strategy);
  }

  /** Policy for vectorized literal and fixed-offset substring searches (AVX2 / SWAR). */
  static final AcceleratorPolicy LITERAL = of(16, true, MatchStrategy.LITERAL);

  /** Policy for Vector scanners of a whole alternation of ASCII literals. */
  static final AcceleratorPolicy VECTOR_MULTI_LITERAL = of(64, true, MatchStrategy.LITERAL);

  /**
   * Policy for vectorized multi-literal and Teddy SIMD filters when the alternation is only a
   * leading prefix of a larger pattern (for example {@code (?:foo|bar)\d}). Charges skips so
   * adaptive backoff hands dense matches or suffix rejections back to the DFA while keeping sparse
   * scans vectorized.
   */
  static final AcceleratorPolicy VECTOR_MULTI_LITERAL_PREFIX = of(64, false, MatchStrategy.LITERAL);

  /**
   * Policy for String and scalar UTF-8 multi-literal start accelerators, and for the Vector
   * scanners of a case-insensitive or non-ASCII alternation. Charges skips so adaptive backoff
   * hands dense match streams back to the DFA while keeping sparse searches accelerated.
   *
   * <p>A scanner that meets a run of near misses returns a resume position, not a match start, and
   * in {@code (?iu)} sets a near miss is expensive to refute. Without the charge every {@code
   * find()} of a sequence would repeat the attempt.
   */
  static final AcceleratorPolicy MULTI_LITERAL = of(24, false, MatchStrategy.LITERAL);

  /**
   * Policy for the String search that looks for each literal in turn. A call costs one substring
   * search per literal, so it needs a longer skip than {@link #MULTI_LITERAL}.
   */
  static final AcceleratorPolicy WINDOWED_MULTI_LITERAL = of(64, false, MatchStrategy.LITERAL);

  /** Policy for character class bitmap and range table scanning. */
  static final AcceleratorPolicy CHAR_CLASS = of(24, false, MatchStrategy.CHARACTER_CLASS);

  /**
   * Policy for selective single-range ASCII start accelerators (e.g. {@code [A-Z]}, {@code [0-9]}).
   * Uses a smaller strike budget than {@link #CHAR_CLASS} so dense matching inputs (such as
   * ALL-CAPS or numeric text) quarantine quickly and hand off to scalar DFA execution.
   */
  static final AcceleratorPolicy ASCII_RANGE =
      new AcceleratorPolicy(
          24,
          8,
          DEFAULT_MIN_DENSITY_STRIDE,
          DEFAULT_INITIAL_QUARANTINE_WINDOW,
          DEFAULT_MAX_QUARANTINE_WINDOW,
          false,
          true,
          MatchStrategy.CHARACTER_CLASS);

  /** Policy for line anchor ('^', '$') boundary acceleration. */
  static final AcceleratorPolicy LINE_ANCHOR = of(16, false, null);

  /** Policy for line-anchor acceleration driven by a leading literal scan. */
  static final AcceleratorPolicy LINE_ANCHOR_LITERAL =
      LINE_ANCHOR.withStrategy(MatchStrategy.LITERAL);

  /** Policy for line-anchor acceleration driven by a selective leading character class scan. */
  static final AcceleratorPolicy LINE_ANCHOR_CHAR_CLASS =
      LINE_ANCHOR.withStrategy(MatchStrategy.CHARACTER_CLASS);

  /**
   * Policy for leading-expansion wrappers, which delegate the actual scan to an inner accelerator
   * and carry that accelerator's diagnostic strategy.
   *
   * <p>A call costs more than its inner scan: the wrapper expands the optional leading class
   * backward from each inner candidate, and the DFA restarts there. On dense citations such as
   * {@code citationScrubberFullWidth} ({@code ?[\[\uFF3B]...} over text where every {@code \uFF3B}
   * starts a match), skips alternate between about 4 and 29 characters. At a break-even of 16 the
   * long skips repay the short ones, so the accelerator never quarantined there, and on aarch64 it
   * cost {@code FullWidth.2048} 1.26x and {@code FullWidth.65536} 1.15x of {@code main} (String).
   * At 32 those read 1.09x and 1.01x, x86 is neutral, and sparse citations and short inputs still
   * accelerate. The cost is {@code citationScrubberFullWidthNoMatch.2048} about 7% slower on both
   * ISAs, still faster than {@code main}.
   */
  static final AcceleratorPolicy LEADING_EXPANSION = of(32, false, null);

  /**
   * Policy for leading expansions over a wide class such as non-DOTALL {@code .}. Their calls are
   * not charged to the start backoff: such an expansion often returns the search start itself (for
   * a short skip, or a hit on the first line), and charging that as a failed skip would quarantine
   * the backoff, which also stops the forward DFA from fast-forwarding through its start state.
   * Each call already costs at most one scan to the next inner hit plus one walk back over the line
   * holding it, and later calls resume after the previous match, which lies past that hit.
   */
  static final AcceleratorPolicy WIDE_LEADING_EXPANSION = LEADING_EXPANSION.withoutSkipCharges();

  /** Default fallback policy for generic or composite accelerators. */
  static final AcceleratorPolicy DEFAULT = of(32, false, null);

  /**
   * Policy for choosing between a reverse-inner search and the pattern's ordinary find path. A
   * literal skip shorter than {@code minProfitableSkip} adds the shortfall to the deficit, and so
   * does a hit the forward search refutes. Of the break-even skips 16, 32 and 64 (and strike
   * budgets 8 and 16), 16 gave the largest speedup on sparse literal hits while still handing
   * dense-literal inputs back to the ordinary path.
   */
  static final AcceleratorPolicy REVERSE_INNER = of(16, false, null);

  /** Returns this policy carrying {@code strategy} for diagnostic attribution. */
  AcceleratorPolicy withStrategy(MatchStrategy strategy) {
    return new AcceleratorPolicy(
        minProfitableSkip,
        strikeBudget,
        minDensityStride,
        initialQuarantineWindow,
        maxQuarantineWindow,
        isExactMatchCandidate,
        chargesSkips,
        strategy);
  }

  private AcceleratorPolicy withoutSkipCharges() {
    return new AcceleratorPolicy(
        minProfitableSkip,
        strikeBudget,
        minDensityStride,
        initialQuarantineWindow,
        maxQuarantineWindow,
        isExactMatchCandidate,
        false,
        strategy);
  }
}

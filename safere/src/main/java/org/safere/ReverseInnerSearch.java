// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Compile-time plan for a reverse-inner literal search: scan for a required inner literal {@code
 * L}, find the leftmost start of the prefix {@code P} that ends at the hit, then confirm with the
 * anchored forward DFA from that start.
 *
 * <p>The plan exists only when the leftmost-first condition holds: some code point of {@code L}
 * (the witness) cannot be consumed anywhere in {@code P}. Then no match of {@code P} crosses an
 * occurrence of {@code L}, so the leftmost start found from the first hit is the leftmost start of
 * the whole pattern, or no earlier start exists. This is the condition regex-automata uses for its
 * reverse-inner strategy ({@code has_no_earlier_match}, rust-lang/regex PR #1364), made exact on
 * code points.
 *
 * <p>The prefix start is found either by walking backward over a single repeated class or literal
 * ({@link Mode#WALK}) or by a small reverse DFA over {@code P} ({@link Mode#DFA}). The DFA setup is
 * built on first use.
 *
 * <p>Only patterns whose start plan has no inner-literal acceleration ({@code None} and {@code
 * CharClass}) get a plan. So do {@code LineAnchor} patterns without a literal right after the
 * anchor when the prefix has a consuming leaf and the literal is not one dense unit. Patterns
 * already served by {@code LeadingExpansion} or {@code FixedOffset} are analyzed the same way but
 * rejected with {@link Rejection#INNER_LITERAL_PLAN}.
 *
 * <p>End assertions ({@code $}, {@code \z}, {@code \Z}, multiline {@code $}) may follow the
 * literal: the anchored forward DFA evaluates them in context, and the leftmost-first condition
 * doesn't depend on the suffix. A program whose outer end anchor was stripped ({@code
 * prog.anchorEnd()}) gets no plan, since the end-anchored search from the end of the input serves
 * it better (see {@link Rejection#END_ANCHORED_PLAN}).
 *
 * <p>At run time {@link #find} answers a String {@code find()} or hands it to the pattern's
 * ordinary path at a position before which no match can start. Its work stays linear: a hit that
 * lies inside an earlier failed forward scan, or a prefix scan that would cross the previous hit,
 * hands over instead of rescanning, and across the {@code find()} calls of one matcher the search
 * doesn't run again over input it has already read. An adaptive policy hands dense or mostly
 * refuted hits back to the ordinary path; that choice only affects speed.
 */
final class ReverseInnerSearch {
  /**
   * Remaining input, in UTF-16 units, below which a {@code find()} keeps the existing path. Short
   * inputs don't amortize the extra scan and reverse pass.
   */
  static final int RI_MIN_INPUT = 256;

  /** Largest reversed prefix program, in instructions, that gets a DFA-mode plan. */
  static final int MAX_PREFIX_PROGRAM_SIZE = 512;

  /**
   * One-unit literals with a {@link RarityOracle#exactByteRarity} rank below this are dense in
   * typical text, so adaptive selection starts them in {@link InitialState#NEUTRAL}.
   */
  static final int DENSE_PIVOT_RARITY = 100;

  private static final int MAX_RARITY = 255;

  /** {@link #find} result: no match starts at or after the search start. */
  static final long NO_MATCH = -1L;

  /**
   * {@link #find} results below {@link #NO_MATCH} hand the search over: the low 32 bits are the
   * position where the ordinary path continues. A match is returned as {@code start << 32 | end}.
   */
  private static final long RESUME = Long.MIN_VALUE;

  /**
   * Flag in {@link #matchAtStart}'s {@link #RESUME} return indicating that the forward DFA gave up
   * on its state budget; the low 32 bits still carry the scan's stop position for the pause bound.
   */
  private static final long START_TRY_BAIL_BIT = 1L << 32;

  /**
   * A successful forward scan that read more than this many units past the match end pauses the
   * search until the next {@code find()} starts past the scan, so repeated overshoot stays linear.
   */
  static final int OVERSHOOT_SLACK = 64;

  /**
   * When the first hit of a search from the start of the input lies within this many units of it,
   * the search first tries a match at the start itself (see {@link #matchAtStart}).
   */
  static final int START_MATCH_WINDOW = 16;

  /** {@link #walkStart} and {@link #prefixStart} result when no prefix ends at the hit. */
  private static final int NO_START = -1;

  /**
   * {@link #walkStart} and {@link #prefixStart} result when the scan would cross the last refuted
   * hit, or the reverse DFA can't decide (out of states, or an ambiguous start).
   */
  private static final int HAND_OVER = -2;

  /** How the prefix start is found from a literal hit. */
  enum Mode {
    /** Walk backward over {@code walkMin..walkMax} code points of {@link #walkClass()}. */
    WALK,
    /** Run the reversed prefix program backward from the hit. */
    DFA
  }

  /** The adaptive selection state a fresh Matcher starts in. */
  enum InitialState {
    /** No history: use reverse-inner until the selection policy refutes it. */
    PREFER_RI,
    /**
     * Dense one-unit pivot: start with all but three minimum skips of the strike budget spent, so
     * three refuted hits in a row hand a fresh matcher to the ordinary path. Long skips repay the
     * deficit as usual, and after a quarantine the budget restarts at half, as for any start.
     */
    NEUTRAL
  }

  /** Why a pattern has no reverse-inner plan, in the order the gates are checked. */
  enum Rejection {
    /** The start plan already starts at a literal, or has no literal pivot to use. */
    START_PLAN,
    /** A required engine path (DFA, reverse DFA, start acceleration, literal paths) is disabled. */
    ENGINE_OPTIONS,
    /** Forward or reverse DFA results are not authoritative for group zero. */
    DFA_TRUST,
    /**
     * The program is anchored at the end of the text ({@code prog.anchorEnd()}). The end-anchored
     * search from the end of the input costs time proportional to the match rather than the input,
     * and a reverse-inner search would run before it.
     */
    END_ANCHORED_PLAN,
    /** Text-start or {@code \G} anchors, or grapheme nodes, anywhere in the pattern. */
    PROGRAM_ASSERTION,
    /**
     * No exact literal after a non-literal top-level element and before the first top-level element
     * that contains an end assertion.
     */
    NO_PIVOT,
    /** Every literal candidate's prefix can consume every code point of the literal. */
    C1,
    /** The prefix contains a node the reverse search doesn't support. */
    PREFIX_OPS,
    /** {@code LeadingExpansion} or {@code FixedOffset}: not yet a candidate. */
    INNER_LITERAL_PLAN,
    /**
     * {@code LineAnchor}: the prefix has no consuming leaf, or the literal is one dense unit, so
     * the line-anchor scan keeps the pattern.
     */
    LINE_ANCHOR_PLAN,
    /** The reversed prefix program exceeds {@link #MAX_PREFIX_PROGRAM_SIZE}. */
    PREFIX_SIZE
  }

  /** Whether a start plan already accelerates from an inner literal. */
  enum StartPlanKind {
    /**
     * {@code None}, {@code CharClass}, or a {@code MultiLiteral} that covers only the prefix: no
     * inner-literal accelerator, so a plan applies.
     */
    UNACCELERATED,
    /** {@code LeadingExpansion} or {@code FixedOffset}: analyzed, but not yet a candidate. */
    INNER_LITERAL,
    /**
     * {@code LineAnchor} without a literal after the anchor: a plan applies when the prefix has a
     * consuming leaf and the literal is not one dense unit.
     */
    LINE_ANCHOR
  }

  /**
   * The result of analyzing a pattern. The pivot and mode fields are set whenever a pivot was
   * chosen, including for some rejected patterns; {@code search} is set only when every gate
   * passes.
   */
  record Analysis(
      Rejection rejection,
      StartPlanKind startPlanKind,
      String literal,
      Mode mode,
      int walkMin,
      int walkMax,
      boolean prefixAssertion,
      ReverseInnerSearch search) {
    static Analysis rejected(Rejection rejection, StartPlanKind startPlanKind) {
      return new Analysis(rejection, startPlanKind, null, null, 0, 0, false, null);
    }
  }

  private final String literal;
  private final StringStartAccelerator.Literal literalScan;
  private final int firstUnits;
  private final int witness;
  private final Mode mode;
  private final CharClassScanInfo walkClass;
  private final int walkMin;
  private final int walkMax;
  private final Prog reversePrefixProg;
  private final InitialState initialState;
  private final long initialSelection;
  private final int minInputUnits;
  private volatile Dfa.Setup reversePrefixSetup;

  private ReverseInnerSearch(
      String literal,
      int witness,
      Mode mode,
      CharClassScanInfo walkClass,
      int walkMin,
      int walkMax,
      Prog reversePrefixProg,
      InitialState initialState,
      int minInputUnits) {
    this.literal = literal;
    this.literalScan = StringStartAccelerator.Literal.create(literal);
    this.firstUnits = Character.charCount(literal.codePointAt(0));
    this.witness = witness;
    this.mode = mode;
    this.walkClass = walkClass;
    this.walkMin = walkMin;
    this.walkMax = walkMax;
    this.reversePrefixProg = reversePrefixProg;
    this.initialState = initialState;
    AcceleratorPolicy policy = AcceleratorPolicy.REVERSE_INNER;
    this.initialSelection =
        initialState == InitialState.NEUTRAL
            ? AdaptiveBackoff.pack((policy.strikeBudget() - 3) * policy.minProfitableSkip(), 0, 0)
            : AdaptiveBackoff.NEUTRAL;
    this.minInputUnits = minInputUnits;
  }

  /**
   * Returns the plan for a pattern, or null.
   *
   * @param simplified the pattern's {@code prepared.simplifiedSource()}
   * @param startPlan the pattern's start plan
   * @param patternRejection the first failing pattern-level gate, or null when all pass
   * @param minInputUnits the plan's {@link #minInputUnits()}
   */
  static ReverseInnerSearch compile(
      Regexp simplified,
      MultiAnchorDescriptor.StartPlan startPlan,
      Rejection patternRejection,
      int minInputUnits) {
    // Inner-literal start plans are rejected after analysis; skip that work when compiling.
    StartPlanKind startPlanKind = startPlanKind(startPlan);
    if (startPlanKind == null || startPlanKind == StartPlanKind.INNER_LITERAL) {
      return null;
    }
    ReverseInnerSearch search = analyze(simplified, startPlan, patternRejection).search();
    return search == null || minInputUnits == search.minInputUnits
        ? search
        : search.withMinInputUnits(minInputUnits);
  }

  /**
   * Analyzes a pattern under every gate, reporting the first failing one.
   *
   * @param simplified the pattern's {@code prepared.simplifiedSource()}
   * @param startPlan the pattern's start plan
   * @param patternRejection the first failing pattern-level gate, or null when all pass
   */
  @ColdPath("Compile time.")
  static Analysis analyze(
      Regexp simplified, MultiAnchorDescriptor.StartPlan startPlan, Rejection patternRejection) {
    StartPlanKind startPlanKind = startPlanKind(startPlan);
    if (startPlanKind == null) {
      return Analysis.rejected(Rejection.START_PLAN, null);
    }
    if (patternRejection != null) {
      return Analysis.rejected(patternRejection, startPlanKind);
    }
    if (hasUnsupportedAssertion(simplified)) {
      return Analysis.rejected(Rejection.PROGRAM_ASSERTION, startPlanKind);
    }
    List<Regexp> elements = flatten(simplified);
    boolean[] sawCandidate = {false};
    // An end assertion may follow the literal but not precede it: the reverse prefix search can't
    // evaluate one at the hit.
    Pivot pivot =
        choosePivot(
            elements.subList(0, firstEndAssertion(elements)), planLiteral(startPlan), sawCandidate);
    if (pivot == null) {
      return Analysis.rejected(sawCandidate[0] ? Rejection.C1 : Rejection.NO_PIVOT, startPlanKind);
    }
    if (!supportedPrefix(pivot.prefix)) {
      return pivot.analysis(Rejection.PREFIX_OPS, startPlanKind, null);
    }
    if (startPlanKind == StartPlanKind.INNER_LITERAL) {
      return pivot.analysis(Rejection.INNER_LITERAL_PLAN, startPlanKind, null);
    }
    boolean densePivot = pivot.literal.length() == 1 && rarity(pivot.literal) < DENSE_PIVOT_RARITY;
    if (startPlanKind == StartPlanKind.LINE_ANCHOR && (densePivot || !pivot.prefixConsumes)) {
      return pivot.analysis(Rejection.LINE_ANCHOR_PLAN, startPlanKind, null);
    }
    InitialState initialState = densePivot ? InitialState.NEUTRAL : InitialState.PREFER_RI;
    if (pivot.walk) {
      Regexp leaf = walkLeaf(pivot.prefix);
      CharClass walkClass =
          leaf.op == RegexpOp.LITERAL
              ? MultiAnchorCompiler.literalCharClass(leaf.rune, leaf.flags)
              : leaf.charClass;
      return pivot.analysis(
          null,
          startPlanKind,
          new ReverseInnerSearch(
              pivot.literal,
              pivot.witness,
              Mode.WALK,
              CharClassScanInfo.fromCharClass(walkClass),
              pivot.walkMin,
              pivot.walkMax,
              null,
              initialState,
              RI_MIN_INPUT));
    }
    Prog reversePrefix = compileReversePrefix(pivot.prefix);
    if (reversePrefix == null || reversePrefix.size() > MAX_PREFIX_PROGRAM_SIZE) {
      return pivot.analysis(Rejection.PREFIX_SIZE, startPlanKind, null);
    }
    return pivot.analysis(
        null,
        startPlanKind,
        new ReverseInnerSearch(
            pivot.literal,
            pivot.witness,
            Mode.DFA,
            null,
            0,
            0,
            reversePrefix,
            initialState,
            RI_MIN_INPUT));
  }

  /** Returns the kind of a start plan, or null when reverse-inner doesn't apply to it. */
  static StartPlanKind startPlanKind(MultiAnchorDescriptor.StartPlan startPlan) {
    return switch (startPlan) {
      case MultiAnchorDescriptor.StartPlan.None unusedNone -> StartPlanKind.UNACCELERATED;
      case MultiAnchorDescriptor.StartPlan.CharClass unusedCc -> StartPlanKind.UNACCELERATED;
      case MultiAnchorDescriptor.StartPlan.LeadingExpansion unusedLe -> StartPlanKind.INNER_LITERAL;
      case MultiAnchorDescriptor.StartPlan.FixedOffset unusedFo -> StartPlanKind.INNER_LITERAL;
      // A line anchor followed by a literal already starts at that literal, like Literal below.
      case MultiAnchorDescriptor.StartPlan.LineAnchor la ->
          la.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.Literal
              ? null
              : StartPlanKind.LINE_ANCHOR;
      // A literal after the alternation can be rarer than all of its alternatives together.
      case MultiAnchorDescriptor.StartPlan.MultiLiteral ml ->
          ml.prefixOnly() ? StartPlanKind.UNACCELERATED : null;
      // These already start at a literal, have no literal pivot, or keep their own accelerator.
      case MultiAnchorDescriptor.StartPlan.Literal unusedLit -> null;
      case MultiAnchorDescriptor.StartPlan.FixedOffsetClass unusedFc -> null;
    };
  }

  /** The literal the existing start plan scans for, which pivot choice prefers. */
  private static String planLiteral(MultiAnchorDescriptor.StartPlan startPlan) {
    return switch (startPlan) {
      case MultiAnchorDescriptor.StartPlan.LeadingExpansion le
          when le.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.Literal lit
              && !lit.foldCase() ->
          lit.prefix();
      case MultiAnchorDescriptor.StartPlan.FixedOffset fo -> fo.fol().literal();
      default -> null;
    };
  }

  /** Returns a copy with a different {@link #minInputUnits()}, for tests and benchmarks. */
  ReverseInnerSearch withMinInputUnits(int minInputUnits) {
    return new ReverseInnerSearch(
        literal,
        witness,
        mode,
        walkClass,
        walkMin,
        walkMax,
        reversePrefixProg,
        initialState,
        minInputUnits);
  }

  String literal() {
    return literal;
  }

  StringStartAccelerator.Literal literalScan() {
    return literalScan;
  }

  int literalUnits() {
    return literal.length();
  }

  /** UTF-16 units of the literal's first code point; resuming after a hit skips this many. */
  int firstUnits() {
    return firstUnits;
  }

  /** A code point of the literal that the prefix cannot consume. */
  int witness() {
    return witness;
  }

  Mode mode() {
    return mode;
  }

  /** The class WALK mode steps over, or null in DFA mode. */
  CharClassScanInfo walkClass() {
    return walkClass;
  }

  int walkMin() {
    return walkMin;
  }

  /** The most code points WALK mode steps over; {@link Integer#MAX_VALUE} when unbounded. */
  int walkMax() {
    return walkMax;
  }

  /** The flattened reversed prefix program, or null in WALK mode. */
  Prog reversePrefixProg() {
    return reversePrefixProg;
  }

  /** The DFA setup for {@link #reversePrefixProg()}, built on first use; null in WALK mode. */
  Dfa.Setup reversePrefixSetup() {
    if (reversePrefixProg == null) {
      return null;
    }
    Dfa.Setup setup = reversePrefixSetup;
    if (setup == null) {
      synchronized (this) {
        setup = reversePrefixSetup;
        if (setup == null) {
          setup = Dfa.buildSetup(reversePrefixProg);
          reversePrefixSetup = setup;
        }
      }
    }
    return setup;
  }

  /** Whether {@link #reversePrefixSetup()} has been built, for tests. */
  boolean reversePrefixSetupBuilt() {
    return reversePrefixSetup != null;
  }

  InitialState initialState() {
    return initialState;
  }

  /** Remaining input, in UTF-16 units, below which a find keeps the existing path. */
  int minInputUnits() {
    return minInputUnits;
  }

  /** The selection state a fresh matcher starts in, as packed {@link AdaptiveBackoff} state. */
  long initialSelection() {
    return initialSelection;
  }

  /**
   * Whether the selection policy lets a search start at {@code from}. Matchers store the selection
   * state XORed with {@link #initialSelection()}, so that the zero they reset it to stands for the
   * pattern's initial state.
   */
  boolean selected(long storedSelection, int from) {
    return from >= AdaptiveBackoff.resumePos(storedSelection ^ initialSelection);
  }

  /** Whether {@link #find} needs a reverse prefix DFA. */
  boolean usesPrefixDfa() {
    return reversePrefixProg != null;
  }

  /** Returns whether a {@link #find} result hands the search over to the ordinary path. */
  static boolean isResume(long result) {
    return result < NO_MATCH;
  }

  /** Returns a {@link #find}-style result that hands the search over at {@code pos}. */
  static long handOver(int pos) {
    return RESUME | pos;
  }

  private static boolean isStartTryBail(long result) {
    return (result & START_TRY_BAIL_BIT) != 0;
  }

  /**
   * Finds the leftmost-first match starting at or after {@code from}.
   *
   * <p>For each literal hit in order, the prefix start is the leftmost position at or after {@code
   * from} where the prefix matches up to the hit, and the anchored forward DFA from there either
   * returns the match or refutes the hit. The leftmost-first condition means no match spans a hit,
   * so a refuted hit rules out every start up to it, and the first match found is the leftmost one.
   *
   * <p>The search hands over (see {@link #isResume}) at the first unrefuted position: after the
   * last refuted hit's first code point, or {@code from}. It does so when a hit lies before the
   * stop of an earlier failed forward scan, when a prefix scan would cross the last refuted hit,
   * when a DFA runs out of states or finds an ambiguous prefix start, or when the selection policy
   * quarantines the search. After a hand-over, the search doesn't run again before the furthest
   * position it read; after a match whose forward scan read more than {@link #OVERSHOOT_SLACK}
   * units past its end, not before the scan's stop.
   *
   * <p>The DFAs come from {@code matcher} on the first hit that needs them, so a search without a
   * hit doesn't look them up.
   *
   * <p>At the first hit, {@code tailReject} (when not null) gets a chance to prove that no match
   * starts at or after {@code from}, and a search from the start of the input whose first hit is
   * within {@link #START_MATCH_WINDOW} units tries a match at the start first.
   *
   * @param matcher holds the per-matcher selection state and pause position, which this updates
   * @param tailReject a reject prefilter to run from {@code from} at the first hit, or null
   * @return {@code start << 32 | end} for a match, {@link #NO_MATCH}, or a hand-over position
   */
  @MaxBytecodeSize(
      value = 460,
      reason =
          "The reverse-inner search loop, run once per find() of a pattern with a plan. It is"
              + " compiled as its own root (callers don't inline it), so the budget keeps the loop"
              + " compact. Keep event handling, the first-hit checks and both prefix modes in"
              + " helpers. A/B single find() and find-all at 1 KiB and 64 KiB before raising"
              + " this.")
  long find(
      Matcher matcher, String text, InputScanner scanner, int from, RejectPrefilter tailReject) {
    int len = text.length();
    long selection = matcher.reverseInnerSelection ^ initialSelection;
    int cursor = from;
    // Where the last failed forward scan stopped, and the last refuted hit.
    int minPivot = from;
    int lastHit = from;
    int resume = from;
    int maxTouched = from;
    Dfa forward = null;
    // Stays null in WALK mode.
    Dfa prefix = null;
    // Where the try at the start of the input stopped, when it found no match there; else 0.
    int startTryStop = 0;
    // A break that leaves this unchanged hands over at resume.
    long result = RESUME;
    while (true) {
      int hit = literalScan.findCandidate(text, cursor, false);
      if (hit < 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordReverseInnerUnits(len - cursor);
        }
        result = NO_MATCH;
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordReverseInnerHit();
        WorkCounter.recordReverseInnerUnits(hit + literal.length() - cursor);
      }
      maxTouched = Math.max(maxTouched, hit + literal.length());
      selection =
          AdaptiveBackoff.recordSkip(selection, cursor, hit, len, AcceleratorPolicy.REVERSE_INNER);
      if (AdaptiveBackoff.resumePos(selection) > hit || hit < minPivot) {
        break;
      }
      if (cursor == from) {
        long first = firstHit(matcher, scanner, from, hit, tailReject);
        if (!isResume(first)) {
          result = first;
          break;
        }
        startTryStop = (int) first;
        maxTouched = Math.max(maxTouched, startTryStop);
        if (isStartTryBail(first)) {
          break;
        }
      }
      if (prefix == null && reversePrefixProg != null) {
        prefix = matcher.reverseInnerDfa();
      }
      int start =
          prefix == null
              ? walkStart(text, hit, from, lastHit)
              : prefixStart(prefix, scanner, hit, from, lastHit);
      if (start == HAND_OVER) {
        break;
      }
      if (start == 0 && startTryStop > 0) {
        // The try at the start already ran this start's forward scan and refuted it.
        minPivot = startTryStop;
      } else if (start >= 0) {
        if (forward == null) {
          forward = matcher.reverseInnerForwardDfa();
        }
        Dfa.SearchResult confirmed = forward.doSearch(scanner, start, true, false, false);
        int stop = forward.lastSearchStop();
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordReverseInnerUnits(stop - start);
        }
        maxTouched = Math.max(maxTouched, stop);
        if (confirmed == null) {
          break;
        }
        if (confirmed.matched()) {
          int end = confirmed.pos();
          if (stop - end > OVERSHOOT_SLACK) {
            matcher.reverseInnerResume = stop;
          }
          result = ((long) start << 32) | end;
          break;
        }
        minPivot = stop;
      }
      lastHit = hit;
      resume = hit + firstUnits;
      // The literal's first unit is not a low surrogate, so the scan may restart inside a pair.
      cursor = hit + 1;
      selection =
          AdaptiveBackoff.recordSkip(selection, hit, hit, len, AcceleratorPolicy.REVERSE_INNER);
      if (AdaptiveBackoff.resumePos(selection) > hit) {
        break;
      }
    }
    matcher.reverseInnerSelection = selection ^ initialSelection;
    if (result == RESUME) {
      result |= resume;
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordReverseInnerResume();
      }
      matcher.reverseInnerResume = maxTouched;
    }
    return result;
  }

  /**
   * Checks that need a search's first hit: returns {@link #NO_MATCH} when {@code tailReject}
   * rejects the input from {@code from}, a match when one starts at the start of the input (see
   * {@link #matchAtStart}), or {@link #RESUME} combined with where a failed try at the start
   * stopped (and {@link #START_TRY_BAIL_BIT} if its forward DFA gave up on its state budget).
   */
  private static long firstHit(
      Matcher matcher, InputScanner scanner, int from, int hit, RejectPrefilter tailReject) {
    if (tailReject != null && matcher.rejectsFrom(tailReject, from)) {
      return NO_MATCH;
    }
    return from == 0 && hit < START_MATCH_WINDOW ? matchAtStart(matcher, scanner) : RESUME;
  }

  /**
   * Returns the match that starts at the start of the input, {@code RESUME | stop} when none does
   * and the forward scan stopped at {@code stop}, or {@code RESUME | START_TRY_BAIL_BIT | stop}
   * when the forward DFA gave up on its state budget at {@code stop}.
   *
   * <p>A match at the start is the leftmost one, so a search from the start whose first hit is
   * close to it, as with a match at the very start, can skip the reverse scan. When there is no
   * match there, the search goes on with the hit, and a hit whose prefix starts at the start reuses
   * this scan as its refuting forward scan, so no input is scanned twice. When the forward DFA
   * bails out, {@link #find} hands over immediately while keeping {@code stop} in its pause bound.
   */
  private static long matchAtStart(Matcher matcher, InputScanner scanner) {
    Dfa forward = matcher.reverseInnerForwardDfa();
    Dfa.SearchResult result = forward.doSearch(scanner, 0, true, false, false);
    int stop = forward.lastSearchStop();
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordReverseInnerUnits(stop);
    }
    if (result == null) {
      return RESUME | START_TRY_BAIL_BIT | stop;
    }
    if (!result.matched()) {
      return RESUME | stop;
    }
    int end = result.pos();
    if (stop - end > OVERSHOOT_SLACK) {
      matcher.reverseInnerResume = stop;
    }
    return end;
  }

  /**
   * WALK mode: returns the least code point boundary {@code s} in {@code [from, hit]} such that
   * {@code walkMin..walkMax} code points of {@link #walkClass()} span {@code [s, hit)}, {@link
   * #NO_START}, or {@link #HAND_OVER} when the walk would step left of {@code lastHit} (only
   * possible when {@code lastHit > from}).
   */
  private int walkStart(String text, int hit, int from, int lastHit) {
    int start = hit;
    int count = 0;
    while (start > from && count < walkMax) {
      char c = text.charAt(start - 1);
      int cp = c;
      int cpStart = start - 1;
      // A low surrogate at from has no visible high half, as in LeadingExpansion's walk.
      if (Character.isLowSurrogate(c)
          && cpStart > from
          && Character.isHighSurrogate(text.charAt(cpStart - 1))) {
        cpStart--;
        cp = Character.toCodePoint(text.charAt(cpStart), c);
      }
      if (!walkClass.contains(cp)) {
        break;
      }
      if (cpStart < lastHit) {
        return HAND_OVER;
      }
      count++;
      start = cpStart;
    }
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(hit - start + 1);
      WorkCounter.recordReverseInnerUnits(hit - start + 1);
    }
    return count >= walkMin ? start : NO_START;
  }

  /**
   * DFA mode: like {@link #walkStart}, with the reverse prefix DFA. The DFA reads at most to {@code
   * lastHit} when {@code lastHit > from}, plus one unit: a prefix assertion can mark a match while
   * reading the unit just after {@code lastHit}, which leaves a live state at the cutoff unless the
   * DFA reads one unit further and dies on the literal's witness.
   */
  private static int prefixStart(Dfa prefix, InputScanner scanner, int hit, int from, int lastHit) {
    int maxInputUnits = lastHit > from ? hit - lastHit + 1 : Math.max(1, hit - from);
    Dfa.SearchResult result = prefix.doSearchReverse(scanner, hit, from, true, true, maxInputUnits);
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordReverseInnerUnits(hit - Math.max(from, prefix.lastSearchStop()));
    }
    if (result == null || result.scanLimitReached() || result.ambiguous()) {
      return HAND_OVER;
    }
    return result.matched() ? result.pos() : NO_START;
  }

  @Override
  public String toString() {
    String modeText =
        mode == Mode.WALK
            ? "WALK{" + walkMin + "," + (walkMax == Integer.MAX_VALUE ? "inf" : walkMax) + "}"
            : "DFA";
    return "ReverseInnerSearch{literal="
        + literal
        + ", mode="
        + modeText
        + ", initial="
        + initialState
        + "}";
  }

  // --------------------------------------------------------------------------------------------
  // Pivot choice

  private record Pivot(
      int index,
      String literal,
      List<Regexp> prefix,
      int witness,
      boolean prefixAssertion,
      boolean prefixConsumes,
      boolean walk,
      int walkMin,
      int walkMax,
      int rarity) {
    Analysis analysis(Rejection rejection, StartPlanKind startPlanKind, ReverseInnerSearch search) {
      return new Analysis(
          rejection,
          startPlanKind,
          literal,
          walk ? Mode.WALK : Mode.DFA,
          walkMin,
          walkMax,
          prefixAssertion,
          search);
    }

    /**
     * Preference order: the start plan's literal, then a rarer literal, then WALK mode, then a
     * longer literal, then a shorter prefix.
     */
    boolean betterThan(Pivot other, String planLiteral) {
      boolean plan = literal.equals(planLiteral);
      if (plan != other.literal.equals(planLiteral)) {
        return plan;
      }
      if (rarity != other.rarity) {
        return rarity > other.rarity;
      }
      if (walk != other.walk) {
        return walk;
      }
      if (literal.length() != other.literal.length()) {
        return literal.length() > other.literal.length();
      }
      return index < other.index;
    }
  }

  /**
   * Picks the pivot among maximal exact literal runs that start after a non-literal element and
   * whose prefix satisfies the leftmost-first condition. Sets {@code sawCandidate[0]} when some run
   * was considered.
   */
  @ColdPath("Compile time.")
  private static Pivot choosePivot(
      List<Regexp> elements, String planLiteral, boolean[] sawCandidate) {
    if (elements.size() < 2) {
      return null;
    }
    Pivot best = null;
    // Each candidate extends the previous prefix. Carry its consuming union and assertion
    // status forward instead of copying and walking every prefix separately.
    int analyzed = 0;
    CharClassBuilder consumed = new CharClassBuilder();
    ArrayDeque<Regexp> pending = new ArrayDeque<>();
    boolean prefixAssertion = false;
    for (int i = 1; i < elements.size(); ) {
      if (!exactLiteral(elements.get(i)) || exactLiteral(elements.get(i - 1))) {
        i++;
        continue;
      }
      StringBuilder run = new StringBuilder();
      boolean scalar = true;
      int end = i;
      while (end < elements.size() && exactLiteral(elements.get(end))) {
        scalar &= appendLiteral(run, elements.get(end++));
      }
      int pivotIndex = i;
      i = end;
      // Checked on the runes: adjacent surrogate runes would pair up in the string.
      if (!scalar || run.isEmpty()) {
        continue;
      }
      String candidate = run.toString();
      sawCandidate[0] = true;
      while (analyzed < pivotIndex) {
        prefixAssertion |= addConsumed(elements.get(analyzed++), consumed, pending);
      }
      int witness = witness(candidate, consumed);
      if (witness < 0) {
        continue;
      }
      List<Regexp> prefix = elements.subList(0, pivotIndex);
      int[] walk = prefixAssertion ? null : walkBounds(prefix);
      Pivot pivot =
          new Pivot(
              pivotIndex,
              candidate,
              prefix,
              witness,
              prefixAssertion,
              !consumed.isEmpty(),
              walk != null,
              walk != null ? walk[0] : 0,
              walk != null ? walk[1] : 0,
              rarity(candidate));
      if (best == null || pivot.betterThan(best, planLiteral)) {
        best = pivot;
      }
    }
    return best;
  }

  /**
   * Returns a code point of {@code literal} that no consuming leaf of {@code prefix} can match, or
   * -1 when the prefix can consume every code point of the literal.
   */
  private static int witness(String literal, CharClassBuilder consumed) {
    for (int i = 0; i < literal.length(); ) {
      int cp = literal.codePointAt(i);
      if (!consumed.contains(cp)) {
        return cp;
      }
      i += Character.charCount(cp);
    }
    return -1;
  }

  /**
   * Adds the code points any consuming leaf of {@code re} can match. Zero-width nodes add nothing;
   * a repetition counts its operand even when it can repeat zero times. Returns whether the subtree
   * contains a supported prefix assertion.
   */
  private static boolean addConsumed(
      Regexp root, CharClassBuilder consumed, ArrayDeque<Regexp> pending) {
    boolean assertion = false;
    pending.push(root);
    while (!pending.isEmpty()) {
      Regexp re = pending.pop();
      switch (re.op) {
        case LITERAL ->
            consumed.addCharClass(MultiAnchorCompiler.literalCharClass(re.rune, re.flags));
        case LITERAL_STRING -> {
          for (int rune : re.runes) {
            consumed.addCharClass(MultiAnchorCompiler.literalCharClass(rune, re.flags));
          }
        }
        case CHAR_CLASS -> consumed.addCharClass(re.charClass);
        case ANY_CHAR, ANY_BYTE -> consumed.addRange(0, Character.MAX_CODE_POINT);
        case WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_LINE -> assertion = true;
        default -> {
          if (re.subs != null) {
            pushChildren(re, pending);
          }
        }
      }
    }
    return assertion;
  }

  /**
   * The highest rarity rank of the literal's units: {@link RarityOracle#exactByteRarity} for ASCII,
   * and the maximum rank for anything else, as {@code RarityOracle} ranks characters.
   */
  private static int rarity(String literal) {
    int best = 0;
    for (int i = 0; i < literal.length(); i++) {
      char c = literal.charAt(i);
      best = Math.max(best, c < 128 ? RarityOracle.exactByteRarity(c) : MAX_RARITY);
    }
    return best;
  }

  // --------------------------------------------------------------------------------------------
  // AST structure

  /**
   * Flattens the top-level concatenation: unwraps groups at the root, and flattens children that
   * are concatenations, with or without a group around them.
   */
  static List<Regexp> flatten(Regexp re) {
    List<Regexp> out = new ArrayList<>();
    Regexp node = unwrap(re);
    if (node.op != RegexpOp.CONCAT) {
      out.add(re);
      return out;
    }
    ArrayDeque<Regexp> pending = new ArrayDeque<>();
    pushChildren(node, pending);
    while (!pending.isEmpty()) {
      Regexp child = pending.pop();
      node = unwrap(child);
      if (node.op == RegexpOp.CONCAT) {
        pushChildren(node, pending);
      } else {
        out.add(child);
      }
    }
    return out;
  }

  private static void pushChildren(Regexp node, ArrayDeque<Regexp> pending) {
    for (int i = node.subs.size() - 1; i >= 0; i--) {
      pending.push(node.subs.get(i));
    }
  }

  private static Regexp unwrap(Regexp re) {
    Regexp node = re;
    while (node.op == RegexpOp.CAPTURE || node.op == RegexpOp.NON_CAPTURE) {
      node = node.subs.getFirst();
    }
    return node;
  }

  /**
   * Whether {@code re} is a literal that matches only its own code points: case-sensitive, or
   * case-insensitive where the compiler's fold expansion of every rune is the rune alone.
   */
  private static boolean exactLiteral(Regexp re) {
    if (re.op != RegexpOp.LITERAL && re.op != RegexpOp.LITERAL_STRING) {
      return false;
    }
    if ((re.flags & ParseFlags.FOLD_CASE) == 0) {
      return true;
    }
    if (re.op == RegexpOp.LITERAL) {
      return foldsToItself(re.rune, re.flags);
    }
    for (int rune : re.runes) {
      if (!foldsToItself(rune, re.flags)) {
        return false;
      }
    }
    return true;
  }

  private static boolean foldsToItself(int rune, int flags) {
    CharClass cc = MultiAnchorCompiler.literalCharClass(rune, flags);
    return cc.numRanges() == 1 && cc.lo(0) == rune && cc.hi(0) == rune;
  }

  /** Appends the literal's runes, and returns whether none of them is a surrogate code point. */
  private static boolean appendLiteral(StringBuilder sb, Regexp re) {
    if (re.op == RegexpOp.LITERAL) {
      sb.appendCodePoint(re.rune);
      return !isSurrogate(re.rune);
    }
    boolean scalar = true;
    for (int rune : re.runes) {
      sb.appendCodePoint(rune);
      scalar &= !isSurrogate(rune);
    }
    return scalar;
  }

  private static boolean isSurrogate(int rune) {
    return rune >= Character.MIN_SURROGATE && rune <= Character.MAX_SURROGATE;
  }

  /**
   * Returns the index of the first element that contains an end assertion ({@code END_TEXT} or
   * {@code END_LINE}), or the number of elements.
   */
  private static int firstEndAssertion(List<Regexp> elements) {
    ArrayDeque<Regexp> pending = new ArrayDeque<>();
    for (int i = 0; i < elements.size(); i++) {
      pending.push(elements.get(i));
      while (!pending.isEmpty()) {
        Regexp re = pending.pop();
        if (re.op == RegexpOp.END_TEXT || re.op == RegexpOp.END_LINE) {
          return i;
        }
        if (re.subs != null) {
          pushChildren(re, pending);
        }
      }
    }
    return elements.size();
  }

  /**
   * Whether the pattern contains an assertion the search never supports. End assertions are checked
   * per element by {@link #firstEndAssertion}.
   */
  private static boolean hasUnsupportedAssertion(Regexp root) {
    ArrayDeque<Regexp> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      Regexp re = pending.pop();
      switch (re.op) {
        case BEGIN_TEXT, PREVIOUS_MATCH_END, GRAPHEME_CLUSTER, GRAPHEME_CLUSTER_BOUNDARY -> {
          return true;
        }
        default -> {}
      }
      if (re.subs != null) {
        pushChildren(re, pending);
      }
    }
    return false;
  }

  private static boolean supportedPrefix(List<Regexp> prefix) {
    ArrayDeque<Regexp> pending = new ArrayDeque<>(prefix);
    while (!pending.isEmpty()) {
      Regexp re = pending.pop();
      boolean supported =
          switch (re.op) {
            case LITERAL,
                LITERAL_STRING,
                CHAR_CLASS,
                ANY_CHAR,
                STAR,
                PLUS,
                QUEST,
                REPEAT,
                CONCAT,
                ALTERNATE,
                CAPTURE,
                NON_CAPTURE,
                EMPTY_MATCH,
                WORD_BOUNDARY,
                NO_WORD_BOUNDARY,
                BEGIN_LINE ->
                true;
            default -> false;
          };
      if (!supported) {
        return false;
      }
      if (re.subs != null) {
        pushChildren(re, pending);
      }
    }
    return true;
  }

  /**
   * Compiles the flattened reversed program for the prefix, or returns null when compilation
   * exceeds {@link #MAX_PREFIX_PROGRAM_SIZE}.
   */
  private static Prog compileReversePrefix(List<Regexp> prefix) {
    Regexp prefixAst =
        prefix.size() == 1 ? prefix.getFirst() : Regexp.concat(prefix, prefix.getFirst().flags);
    // pivot.prefix is sliced from prepared.simplifiedSource() and already checked for unsupported
    // assertions and ops, so skip re-running Simplifier.simplify. Reverse prefix matching is
    // existence-only (longest match), so compile without loop registers. Apply the prefix budget
    // before flattening. The caller also checks the flattened size because flattening can expand
    // the instruction count.
    Prog graph = Compiler.compileSimplifiedReversePrefix(prefixAst, MAX_PREFIX_PROGRAM_SIZE);
    return graph == null ? null : graph.flattenedCopy();
  }

  // --------------------------------------------------------------------------------------------
  // WALK recognizer. The simplified AST has already lowered counted repetitions: {k} unrolls into
  // k copies, {k,} into k copies and a STAR, and {k,k+d} into k copies and a nested QUEST chain.

  private static boolean isLeaf(Regexp re) {
    return re.op == RegexpOp.CHAR_CLASS || re.op == RegexpOp.LITERAL;
  }

  private static boolean sameLeaf(Regexp a, Regexp b) {
    if (a.op != b.op) {
      return false;
    }
    if (a.op == RegexpOp.LITERAL) {
      return a.rune == b.rune && a.flags == b.flags;
    }
    CharClass x = a.charClass;
    CharClass y = b.charClass;
    if (x.numRanges() != y.numRanges()) {
      return false;
    }
    for (int i = 0; i < x.numRanges(); i++) {
      if (x.lo(i) != y.lo(i) || x.hi(i) != y.hi(i)) {
        return false;
      }
    }
    return true;
  }

  private static Regexp onlySub(Regexp re) {
    return re.subs != null && re.subs.size() == 1 ? unwrap(re.subs.getFirst()) : null;
  }

  /**
   * Returns {@code {min, max}} ({@code max} is {@link Integer#MAX_VALUE} when unbounded) when the
   * prefix is a repetition of one leaf, or null.
   */
  @ColdPath("Compile time.")
  private static int[] walkBounds(List<Regexp> prefix) {
    if (prefix.size() == 1) {
      Regexp e = unwrap(prefix.getFirst());
      Regexp sub = onlySub(e);
      return switch (e.op) {
        case STAR -> sub != null && isLeaf(sub) ? new int[] {0, Integer.MAX_VALUE} : null;
        case PLUS -> sub != null && isLeaf(sub) ? new int[] {1, Integer.MAX_VALUE} : null;
        case QUEST -> {
          int depth = questChainDepth(e, null);
          yield depth > 0 ? new int[] {0, depth} : null;
        }
        case REPEAT ->
            sub != null && isLeaf(sub)
                ? new int[] {e.min, e.max < 0 ? Integer.MAX_VALUE : e.max}
                : null;
        case CHAR_CLASS, LITERAL -> new int[] {1, 1};
        default -> null;
      };
    }
    Regexp leaf = unwrap(prefix.getFirst());
    if (!isLeaf(leaf)) {
      return null;
    }
    int copies = 0;
    while (copies < prefix.size()
        && isLeaf(unwrap(prefix.get(copies)))
        && sameLeaf(unwrap(prefix.get(copies)), leaf)) {
      copies++;
    }
    if (copies == prefix.size()) {
      return new int[] {copies, copies};
    }
    if (copies != prefix.size() - 1) {
      return null;
    }
    Regexp tail = unwrap(prefix.get(copies));
    Regexp tailSub = onlySub(tail);
    if ((tail.op == RegexpOp.PLUS || tail.op == RegexpOp.STAR)
        && tailSub != null
        && isLeaf(tailSub)
        && sameLeaf(tailSub, leaf)) {
      return new int[] {copies + (tail.op == RegexpOp.PLUS ? 1 : 0), Integer.MAX_VALUE};
    }
    if (tail.op == RegexpOp.QUEST) {
      int depth = questChainDepth(tail, leaf);
      if (depth > 0) {
        return new int[] {copies, copies + depth};
      }
    }
    return null;
  }

  /** The leaf of a prefix that {@link #walkBounds} accepted. */
  private static Regexp walkLeaf(List<Regexp> prefix) {
    Regexp e = unwrap(prefix.getFirst());
    if (isLeaf(e)) {
      return e;
    }
    Regexp sub = onlySub(e);
    while (sub != null && !isLeaf(sub)) {
      sub = sub.op == RegexpOp.CONCAT ? unwrap(sub.subs.getFirst()) : onlySub(sub);
    }
    return sub;
  }

  /**
   * Returns the depth {@code d} of {@code QUEST[X]} or {@code QUEST[CONCAT[X, chain]]} over one
   * leaf {@code X} ({@code leaf}, or the chain's first leaf when null), or 0.
   */
  private static int questChainDepth(Regexp quest, Regexp leaf) {
    int depth = 0;
    while (true) {
      Regexp sub = onlySub(quest);
      if (sub == null) {
        return 0;
      }
      if (isLeaf(sub)) {
        return leaf == null || sameLeaf(sub, leaf) ? depth + 1 : 0;
      }
      if (sub.op != RegexpOp.CONCAT || sub.subs.size() != 2) {
        return 0;
      }
      Regexp head = unwrap(sub.subs.get(0));
      Regexp tail = unwrap(sub.subs.get(1));
      if (!isLeaf(head) || (leaf != null && !sameLeaf(head, leaf)) || tail.op != RegexpOp.QUEST) {
        return 0;
      }
      leaf = head;
      quest = tail;
      depth++;
    }
  }
}

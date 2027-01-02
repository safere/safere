// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.safere.DfaCacheBudget.CACHE_BYTE_BUDGET;
import static org.safere.DfaCacheBudget.REFERENCE_BYTES;
import static org.safere.DfaCacheBudget.STATE_OVERHEAD_BYTES;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Lazy DFA execution engine. Builds DFA states on demand from the compiled NFA program using the
 * subset construction. Each DFA state represents a set of simultaneously active NFA states.
 *
 * <p>The DFA provides fast boolean matching and match-end detection. It cannot track submatch
 * (capture group) boundaries — that requires the NFA. The typical usage pattern is:
 *
 * <ol>
 *   <li>Use the forward DFA to quickly determine if a match exists and where it ends.
 *   <li>Use the NFA on the narrowed range to extract capture groups.
 * </ol>
 *
 * <p>This is a port of RE2's {@code dfa.cc}, adapted for Java's Unicode code point model:
 *
 * <ul>
 *   <li>Operates on Unicode code points (0–0x10FFFF), not bytes (0–255).
 *   <li>Uses code point equivalence classes (derived from CHAR_RANGE instructions) instead of a
 *       byte-level bytemap.
 *   <li>Single-threaded (no lock-free atomic transitions).
 * </ul>
 */
final class Dfa {

  /** Result of a DFA search. */
  record SearchResult(boolean matched, int pos, boolean ambiguous, boolean scanLimitReached) {
    SearchResult(boolean matched, int pos) {
      this(matched, pos, false, false);
    }

    SearchResult(boolean matched, int pos, boolean ambiguous) {
      this(matched, pos, ambiguous, false);
    }
  }

  /** Cursor and accumulated match information from a cached reverse scan. */
  private record CachedReverseScan(
      int pos, int stateOffset, int matchStart, boolean ambiguous, boolean prefixProved) {}

  /** Result of a multi-match DFA search. */
  // TODO(#98): Replace int[] with Guava ImmutableIntArray to get proper value semantics.
  @SuppressWarnings("ArrayRecordComponent")
  record ManyMatchResult(boolean matched, int[] matchIds) {
    static final ManyMatchResult NO_MATCH = new ManyMatchResult(false, new int[0]);
  }

  /** Flag bit: this state contains a MATCH instruction. */
  private static final int FLAG_MATCH = 1 << 14;

  /** Flag bit: last consumed character was a word character (for {@code \b}/\B}). */
  private static final int FLAG_LAST_WORD = 1 << 15;

  /**
   * Flag bit: match was triggered by a word-boundary assertion BEFORE consuming the transition
   * character. The match position should be recorded at the current position, not after the
   * character.
   */
  private static final int FLAG_MATCH_BEFORE = 1 << 16;

  /**
   * Flag bit: when {@link #FLAG_MATCH_BEFORE} is set, indicates that an after-consume match ALSO
   * exists (from character transitions reaching MATCH). The search loop should try the
   * before-consume match first (earlier position) and fall back to the after-consume match if the
   * before-consume match is rejected (e.g., by {@code needEndMatch} requiring end-of-text).
   */
  private static final int FLAG_MATCH_AFTER_DEFERRED = 1 << 17;

  /**
   * Flag bit: last consumed character was a Unicode word character (for Unicode {@code \b}/\B}).
   */
  private static final int FLAG_LAST_UNICODE_WORD = 1 << 18;

  /** Previous scan character was CR forward or LF backward, for atomic CRLF assertions. */
  private static final int FLAG_CRLF_CONTEXT = 1 << 19;

  /**
   * Flag bit, reversed programs only: a deferred assertion also reached MATCH before the transition
   * character, but a higher-priority branch consuming that character reaches MATCH too, so {@link
   * #FLAG_MATCH_BEFORE} is not set. A longest reverse search prefers the after-consume match (an
   * earlier start). In the final iteration at {@code startLimit}, though, the consumed character
   * lies left of {@code startLimit} and only supplies assertion context, so the search must record
   * the before-consume match at {@code startLimit} instead.
   */
  private static final int FLAG_MATCH_BEFORE_SHADOWED = 1 << 20;

  /** Derived proof metadata; excluded from semantic state-cache keys. */
  private static final int FLAG_UNIVERSAL_PREFIX = 1 << 21;

  /**
   * Flat transition entry for a cached transition to the dead state. It is negative, so the hot
   * loops test for it only on the branch that already handles accepting and attention entries, and
   * it is never the negation of a real row offset, all of which are positive {@code int}s.
   */
  private static final int DEAD_TAG = Integer.MIN_VALUE;

  /** Maximum number of DFA states before bailing out to NFA. */
  private static final int DEFAULT_MAX_STATES = 10_000;

  private static final int INITIAL_TRANSITION_CELLS = 1024;

  /**
   * Input positions of progress per cached state that this DFA must have covered before the state
   * cache may be discarded again.
   *
   * <p>RE2 has the same guard and supplies the cost model: recomputing a DFA state on every input
   * byte runs at roughly 0.2 MB/s where the NFA runs at roughly 2 MB/s, so ten input positions per
   * state computation is where a DFA that is rebuilding its cache stops accelerating anything.
   *
   * <p>Measurement on {@code [A-Za-z]{10}\s+[\s\S]{0,100}Result[\s\S]{0,100}\s+[A-Za-z]{10}} puts
   * SafeRE's break-even in the same place. Over 7.4 MB of source text the DFA sustains 22 to 64
   * positions per state computation and beats the NFA by 3.0x, and over a 1 MB haystack that holds
   * it to one position per state, discarding and rebuilding is 2.0x slower than the NFA.
   */
  private static final int MIN_PROGRESS_PER_CACHED_STATE = 10;

  /** Frontier size below which a state's build cost is dominated by fixed per-state overhead. */
  private static final int SMALL_STATE_INSTS = 16;

  /** Fixed per-state build overhead, in frontier-instruction equivalents (RE2-style cost model). */
  private static final int STATE_OVERHEAD_INSTS = 64;

  /**
   * Consecutive resets this DFA may take under the size-weighted threshold without a strictly
   * productive generation between them. Each one bets that a growing chain of large states will
   * converge, and each bet risks at most one budget of rebuild work.
   */
  private static final int MAX_CONSECUTIVE_RELAXED_RESETS = 3;

  // ---------------------------------------------------------------------------
  // State representation
  // ---------------------------------------------------------------------------

  /**
   * A DFA state: a set of NFA instruction IDs (the "frontier" of consuming/accepting instructions)
   * plus position-dependent flags. States are cached and shared across transitions to avoid
   * recomputation.
   */
  static final class State {
    final int id;
    final int[] insts; // sorted NFA instruction IDs (CHAR_RANGE, EMPTY_WIDTH, and MATCH only)
    final int flags;
    final boolean isHighestPriorityMatch;
    final StateAccelerator accelerator;
    // Only forward unanchored starts may use start-position acceleration.
    boolean isStartState;

    /**
     * Match IDs from word-boundary expansion (for PatternSet multi-match). Null if not applicable.
     */
    final int[] wordBoundaryMatchIds;

    /** Transitions indexed by equivalence class; null entry = not yet computed. */
    final State[] next;

    State(
        int id,
        int[] insts,
        int flags,
        int[] wordBoundaryMatchIds,
        int numClasses,
        boolean isHighestPriorityMatch,
        StateAccelerator accelerator) {
      this.id = id;
      this.insts = insts;
      this.flags = flags;
      this.wordBoundaryMatchIds = wordBoundaryMatchIds;
      this.isHighestPriorityMatch = isHighestPriorityMatch;
      this.accelerator = accelerator;
      this.next = new State[numClasses];
    }

    boolean isMatch() {
      return (flags & FLAG_MATCH) != 0;
    }
  }

  /** Cache key for state deduplication. */
  private static final class StateKey {
    private int[] insts;
    private int flags;
    private int[] wordBoundaryMatchIds;

    StateKey() {}

    StateKey(int[] insts, int flags, int[] wordBoundaryMatchIds) {
      this.insts = insts;
      this.flags = flags;
      this.wordBoundaryMatchIds = wordBoundaryMatchIds;
    }

    void reset(int[] insts, int flags, int[] wordBoundaryMatchIds) {
      this.insts = insts;
      this.flags = flags;
      this.wordBoundaryMatchIds = wordBoundaryMatchIds;
    }

    @Override
    public int hashCode() {
      return (Arrays.hashCode(insts) * 31 + flags) * 31 + Arrays.hashCode(wordBoundaryMatchIds);
    }

    @Override
    public boolean equals(Object o) {
      return (o instanceof StateKey other)
          && flags == other.flags
          && Arrays.equals(insts, other.insts)
          && Arrays.equals(wordBoundaryMatchIds, other.wordBoundaryMatchIds);
    }
  }

  // ---------------------------------------------------------------------------
  // Instance fields
  // ---------------------------------------------------------------------------

  private final Prog prog;
  private final int maxStates;
  private final boolean longest;
  private final boolean anyMatch;
  private final boolean collectAllMatches;
  private final boolean hasGraphemeSemantics;

  /** Whether consuming transitions can depend on the absolute input position. */
  private final boolean hasPositionDependentTransitions;

  // A stripped dollar anchor guards MATCH in a forward first-match DFA. Other search modes
  // retain their endpoint checks.
  private final int matchEndAssertion;
  private final boolean checkMatchEndAfterExpansion;

  private final int stateEmptyFlagsMask;
  private final int startCacheEmptyFlagsMask;
  private final int anchoredCacheBit;
  private final int reverseCacheBit;
  private final int crLfCacheBit;
  private final boolean hasCrLfContext;

  /**
   * Code unit after which {@link EmptyOp#BEGIN_LINE} is resolved one transition later, or {@code
   * -1} when no instruction reads it. In a forward program this is {@code '\r'}: a standard line
   * starts after a carriage return unless a line feed follows. In a reversed program it is {@code
   * '\n'}: there {@code BEGIN_LINE} is the original standard {@code (?m)$}, which holds before a
   * line feed unless a carriage return precedes it. Either way, the unit that decides the assertion
   * is the next one the scan consumes, so {@link #computeNext} leaves the assertion unresolved in
   * the destination (marked by {@link #FLAG_CRLF_CONTEXT}) and fires it in the next transition
   * unless that transition consumes the second half of a CRLF pair. Transitions stay cacheable by
   * {@code (state, class)}.
   */
  private final int deferredLineStartUnit;

  /** Sorted code point boundaries defining equivalence classes. */
  private final int[] boundaries;

  /**
   * Total transition classes, including any Unicode word split and a separate end-of-text class.
   */
  private final int numClasses;

  private final long stateIdMultiplier;

  /** Whether each interval is split by Unicode word-character membership. */
  private final boolean splitUnicodeWordClasses;

  /**
   * Class lookup table for code points below {@link #LOW_LIMIT}: {@code lowClassMap[cp]} is the
   * equivalence class of {@code cp}, including the Unicode word split. Stored as {@code int[]}
   * rather than {@code char[]} to avoid a narrowing load penalty in the hot DFA transition loops.
   */
  private final int[] lowClassMap;

  /** Cache for mapping code points >= {@link #LOW_LIMIT} to their equivalence class. */
  private final int[] cacheCps = new int[256];

  private final int[] cacheClasses = new int[256];

  /** State cache: maps instruction-set + flags to canonical State instance. */
  private final Map<StateKey, State> cache = new HashMap<>();

  /** Pre-allocated mutable key to perform allocation-free cache lookups. */
  private final StateKey lookupKey = new StateKey();

  /** Sentinel dead state: no instructions, no transitions possible. */
  private final State deadState;

  /** Pre-allocated visited generation array for {@link #expand}, reused across calls. */
  private final int[] expandVisitedGen;

  private int expandGeneration;

  /**
   * Pre-allocated stack array for {@link #expand}. Sized to the program length (worst case: every
   * instruction pushed once).
   */
  private final int[] expandStack;

  /**
   * Pre-allocated frontier array for {@link #expand}. Sized to the program length (worst case:
   * every instruction is a frontier instruction).
   */
  private final int[] expandFrontier;

  /** Pre-allocated workspace for seed/successor collection in computeNext(). */
  private final int[] computeBuf;

  /**
   * Bounded direct-mapped start cache. Every hit checks the complete context key; collisions only
   * evict an optimization and never merge semantic contexts. Its allocation is independent of the
   * number or bit positions of assertion flags.
   */
  private final State[] startStateByContext = new State[256];

  private final int[] startStateContextKeys = new int[256];

  /**
   * Start states for programs whose start context is fully described by direction, anchoring and
   * the word-character class of the adjacent characters: no text anchors, no CRLF context and no
   * grapheme semantics. Indexed by {@link #fastStartIndex}; cleared with the other start caches.
   */
  private final State[] fastStartStates;

  /** Shared empty instruction array to avoid repeated zero-length allocations. */
  private static final int[] EMPTY_INSTS = new int[0];

  /** Per-search grapheme context. Set only while a search method is active. */
  private GraphemeSupport.Context graphemeContext;

  /**
   * Input positions this DFA has covered since the state cache was last emptied.
   *
   * <p>A cache generation that covers at least {@link #MIN_PROGRESS_PER_CACHED_STATE} positions per
   * state before filling the budget has paid for the cost of building those states, and may discard
   * the cache immediately when it fills. Spans covered by the caller's NFA fallback after a DFA
   * bailout and input before a search's starting position are excluded so NFA or unvisited input is
   * never mistaken for DFA cache productivity. Each search records the position it actually reached
   * on exit, including no-match, reverse, and multi-pattern searches.
   */
  private long dfaStepsSinceReset;

  /**
   * Input positions this DFA covered, plus a bounded credit for each NFA fallback, since the state
   * cache was last emptied. This waits out the exponential backoff after an unproductive generation
   * without counting unscanned gaps between searches.
   */
  private long backoffProgress;

  /** Position from which the active search (or post-bailout span) is measured. */
  private int progressAnchor;

  private int nativeScanUnits;

  /** Whether a search has established {@link #progressAnchor}. */
  private boolean hasProgressAnchor;

  /**
   * Whether the most recent search on this DFA returned null because the state budget was
   * exhausted. Every null search result sets this; see {@link #lastSearchBailed()}.
   */
  private boolean lastSearchBailed;

  /**
   * Start-acceleration backoff state (see {@link AdaptiveBackoff}) at the end of the most recent
   * forward search. Written once per search, never read inside a search; see {@link
   * #startBackoff()}.
   */
  private long lastStartBackoff;

  // Per-search narrowing state. Kept out of the scalar loop's live local variables; this DFA
  // is thread-confined and no search calls another search before it returns.
  private static final int INNER_PROBE_DISABLED = 0;
  private static final int INNER_PROBE_WAITING = 1;
  private static final int INNER_PROBE_READY = 2;
  private static final int INNER_PROBE_USED = 3;

  private int innerProbeState;
  private long innerProbeResumePos;

  // Notifications removed after a probe are rearmed at the next unanchored search. A slot is
  // queued only when its negative notification is visited, so maintenance is charged to DFA work.
  private int[] pausedFailureTransitions = EMPTY_INSTS;
  private int pausedFailureTransitionCount;
  private int pendingFailureTransitionIndex = -1;

  /**
   * Whether the current cache generation has already been penalized for exhausting its state budget
   * before covering its required reset threshold, so repeated hits on the same full cache do not
   * increment {@link #unproductiveResets} more than once per generation.
   */
  private boolean currentGenerationPenalized;

  /**
   * Consecutive cache generations that filled the state budget without covering their required
   * reset threshold. Each such generation doubles the backoff window ({@code threshold << shifts},
   * where {@code threshold} may be size-weighted while relaxed resets remain, scaling the window
   * proportionally while preserving geometric backoff), bounding total rebuild work on adversarial
   * inputs to a geometric series while allowing long-lived {@code ThreadLocal<Dfa>} instances to
   * recover on later inputs.
   */
  private int unproductiveResets;

  /**
   * Consecutive resets granted under the size-weighted threshold rather than the strict {@code
   * MIN_PROGRESS_PER_CACHED_STATE * states} bar. Refreshed to zero only by a strictly productive
   * generation, left unchanged by forced and backoff-elapsed resets, and capped at {@link
   * #MAX_CONSECUTIVE_RELAXED_RESETS}.
   */
  private int consecutiveRelaxedResets;

  /**
   * Whether {@link #searchStartState} has already performed a forced entry reset since the last
   * policy-accepted reset. Limits forced resets to at most one per accepted reset so alternating
   * start contexts on a non-convergent pattern still follow exponential backoff.
   */
  private boolean forcedResetSinceAcceptedReset;

  private static final int MAX_RESET_BACKOFF_SHIFT = 20;

  private final long flatRowBytes;
  private final long stateRowBytes;
  private long cachedStateBytes;
  private int[] transitions;
  private State[] statesById;
  private boolean[] isAcceleratedState;
  private boolean hasStateAccelerators;

  /** Whether this cache generation contains any universal-prefix proof. */
  private boolean hasUniversalPrefixStates;

  private int nextStateId;

  private final Utf8StartAccelerator utf8StartAccelerator;
  private final AcceleratorPolicy utf8StartPolicy;
  private final StringStartAccelerator stringStartAccelerator;
  private final AcceleratorPolicy stringStartPolicy;
  private final LeadingExpansionCursor leadingExpansionCursor;
  private final InnerLiteralSearch innerLiteralSearch;
  private final boolean hasStartAcceleration;

  // ---------------------------------------------------------------------------
  // Construction
  // ---------------------------------------------------------------------------

  /**
   * Pre-computed immutable DFA setup: equivalence class boundaries and low lookup table. These are
   * derived solely from the compiled {@link Prog} and can be shared across all DFA instances for
   * the same program (e.g., across multiple {@link org.safere.Matcher} instances).
   */
  // TODO(#98): Replace int[] with Guava ImmutableIntArray to get proper value semantics.
  @SuppressWarnings("ArrayRecordComponent")
  record Setup(
      int[] boundaries, int numClasses, int[] lowClassMap, boolean splitUnicodeWordClasses) {}

  /**
   * Builds a reusable {@link Setup} from a compiled program. The result is immutable and can be
   * stored on a {@link org.safere.Pattern} for sharing across matchers.
   */
  static Setup buildSetup(Prog prog) {
    return buildSetup(prog, null);
  }

  /**
   * Builds a reusable {@link Setup}, returning {@code shared} instead when it describes the same
   * classes, so that the forward and reverse programs of a pattern can share one lookup table.
   */
  static Setup buildSetup(Prog prog, Setup shared) {
    int[] boundaries = buildBoundaries(prog);
    boolean splitUnicodeWordClasses = false;
    for (int i = 0; i < prog.size(); i++) {
      if (prog.opCode(i) == InstOp.OP_EMPTY_WIDTH
          && (prog.arg(i) & (EmptyOp.UNICODE_WORD_BOUNDARY | EmptyOp.UNICODE_NON_WORD_BOUNDARY))
              != 0) {
        splitUnicodeWordClasses = true;
        break;
      }
    }
    // Unicode word membership is a separate discriminator, avoiding a transition column for
    // every Unicode word range. Each original interval needs at most two columns, and EOF
    // retains its own column. Classification must agree with computeNext's word predicate.
    if (shared != null
        && shared.splitUnicodeWordClasses == splitUnicodeWordClasses
        && Arrays.equals(shared.boundaries, boundaries)) {
      return shared;
    }
    int numClasses = (boundaries.length + 1) * (splitUnicodeWordClasses ? 2 : 1) + 1;
    int[] lowClassMap = buildLowClassMap(boundaries, splitUnicodeWordClasses);
    return new Setup(boundaries, numClasses, lowClassMap, splitUnicodeWordClasses);
  }

  Dfa(Prog prog, int maxStates, Setup setup, boolean longest) {
    this(prog, maxStates, setup, longest, null, null);
  }

  Dfa(
      Prog prog,
      int maxStates,
      Setup setup,
      boolean longest,
      Utf8StartAccelerator utf8StartAccelerator,
      StringStartAccelerator stringStartAccelerator) {
    this(prog, maxStates, setup, longest, utf8StartAccelerator, stringStartAccelerator, null);
  }

  Dfa(
      Prog prog,
      int maxStates,
      Setup setup,
      boolean longest,
      Utf8StartAccelerator utf8StartAccelerator,
      StringStartAccelerator stringStartAccelerator,
      InnerLiteralSearch innerLiteralSearch) {
    this(
        prog,
        maxStates,
        setup,
        longest,
        utf8StartAccelerator,
        stringStartAccelerator,
        innerLiteralSearch,
        false);
  }

  Dfa(
      Prog prog,
      int maxStates,
      Setup setup,
      boolean longest,
      Utf8StartAccelerator utf8StartAccelerator,
      StringStartAccelerator stringStartAccelerator,
      InnerLiteralSearch innerLiteralSearch,
      boolean anyMatch) {
    this(
        prog,
        maxStates,
        setup,
        longest,
        utf8StartAccelerator,
        stringStartAccelerator,
        innerLiteralSearch,
        anyMatch,
        false);
  }

  static Dfa forPatternSet(Prog prog, int maxStates, Setup setup) {
    if (prog.numLoopRegs() != 0) {
      throw new IllegalArgumentException(
          "PatternSet DFA requires a program compiled without loop registers");
    }
    if (prog.hasGraphemeClusterInstruction()) {
      throw new IllegalArgumentException(
          "PatternSet DFA does not support consuming grapheme cluster instructions");
    }
    if (prog.hasPreviousMatchEnd()) {
      throw new IllegalArgumentException(
          "PatternSet DFA does not support previous-match boundary assertions");
    }
    return new Dfa(prog, maxStates, setup, true, null, null, null, false, true);
  }

  @ColdPath("Setup.")
  private Dfa(
      Prog prog,
      int maxStates,
      Setup setup,
      boolean longest,
      Utf8StartAccelerator utf8StartAccelerator,
      StringStartAccelerator stringStartAccelerator,
      InnerLiteralSearch innerLiteralSearch,
      boolean anyMatch,
      boolean collectAllMatches) {
    this.anyMatch = anyMatch;
    this.collectAllMatches = collectAllMatches;
    this.matchEndAssertion =
        prog.dollarAnchorEnd() && !prog.reversed() && !longest && !anyMatch
            ? (prog.dollarAnchorUnixLines() ? EmptyOp.UNIX_DOLLAR_END : EmptyOp.DOLLAR_END)
            : 0;
    this.checkMatchEndAfterExpansion = prog.anchorEnd() && matchEndAssertion == 0;
    this.prog = prog;
    this.maxStates = maxStates;
    this.longest = longest;
    this.utf8StartAccelerator = utf8StartAccelerator;
    this.utf8StartPolicy = utf8StartAccelerator != null ? utf8StartAccelerator.policy() : null;
    this.stringStartAccelerator = stringStartAccelerator;
    this.stringStartPolicy =
        stringStartAccelerator != null ? stringStartAccelerator.policy() : null;
    this.leadingExpansionCursor =
        utf8StartAccelerator instanceof Utf8StartAccelerator.LeadingExpansion
                || stringStartAccelerator instanceof StringStartAccelerator.LeadingExpansion
            ? new LeadingExpansionCursor()
            : null;
    this.innerLiteralSearch = innerLiteralSearch;
    this.hasStartAcceleration = utf8StartAccelerator != null || stringStartAccelerator != null;
    this.hasGraphemeSemantics = prog.hasGraphemeSemantics();
    // matchEndAssertion is included conservatively even though OP_MATCH resolves it directly.
    int usedEmptyFlags = matchEndAssertion;
    for (int i = 0; i < prog.size(); i++) {
      if (prog.opCode(i) == InstOp.OP_EMPTY_WIDTH) {
        usedEmptyFlags |= prog.arg(i);
      }
    }
    this.hasCrLfContext = (usedEmptyFlags & (EmptyOp.BEGIN_LINE | EmptyOp.END_LINE)) != 0;
    boolean readsBeginLine = (usedEmptyFlags & EmptyOp.BEGIN_LINE) != 0;
    this.deferredLineStartUnit = !readsBeginLine ? -1 : prog.reversed() ? '\n' : '\r';
    this.fastStartStates =
        !hasGraphemeSemantics && !prog.hasTextAnchor() && !hasCrLfContext
            ? new State[prog.hasWordBoundary() ? 64 : 4]
            : null;
    this.hasPositionDependentTransitions = hasGraphemeSemantics || prog.hasTextAnchor();
    this.stateEmptyFlagsMask =
        hasGraphemeSemantics
            ? EmptyOp.ALL_FLAGS
            : usedEmptyFlags & EmptyOp.ALL_FLAGS & ~EmptyOp.GRAPHEME_CLUSTER_BOUNDARY;
    this.startCacheEmptyFlagsMask =
        hasGraphemeSemantics
            ? EmptyOp.ALL_FLAGS
            : EmptyOp.ALL_FLAGS
                & ~(EmptyOp.GRAPHEME_CLUSTER_BOUNDARY | EmptyOp.EXPLICIT_GRAPHEME_CLUSTER_BOUNDARY);
    this.reverseCacheBit = (startCacheEmptyFlagsMask + 1) << 2;
    this.anchoredCacheBit = reverseCacheBit << 1;
    this.crLfCacheBit = hasCrLfContext ? anchoredCacheBit << 1 : 0;
    this.boundaries = setup.boundaries;
    this.numClasses = setup.numClasses;
    this.stateIdMultiplier = Math.ceilDiv(1L << Integer.SIZE, numClasses);
    this.splitUnicodeWordClasses = setup.splitUnicodeWordClasses;
    this.lowClassMap = setup.lowClassMap;
    Arrays.fill(this.cacheCps, -1);
    this.expandVisitedGen = new int[prog.size()];
    this.expandStack = new int[prog.size()];
    this.expandFrontier = new int[prog.size()];
    this.computeBuf = new int[prog.size()];
    // Flat capacity survives a reset. Successor rows and frontier data are charged only for
    // live states. The failure-transition queue can hold at most one index per flat entry.
    // Scratch buffers sized to the program are outside this cache budget.
    this.flatRowBytes =
        (Integer.BYTES + (innerLiteralSearch == null ? 0 : Integer.BYTES)) * (long) numClasses
            + REFERENCE_BYTES
            + Byte.BYTES;
    this.stateRowBytes = REFERENCE_BYTES * (long) numClasses + STATE_OVERHEAD_BYTES;
    int maxRows = cacheRowLimit(0);
    int rows =
        maxRows < 2 ? 0 : Math.min(maxRows, Math.max(2, INITIAL_TRANSITION_CELLS / numClasses));
    this.deadState = new State(0, EMPTY_INSTS, 0, null, rows == 0 ? 0 : numClasses, false, null);
    this.nextStateId = 1;
    this.transitions = new int[rows * numClasses];
    this.statesById = new State[rows];
    this.isAcceleratedState = new boolean[rows];
    if (rows != 0) {
      statesById[0] = deadState;
      cachedStateBytes = stateRowBytes;
    }
  }

  private int cacheRowLimit(long frontierBytes) {
    // Row zero is the dead state. A byte-limited row count also bounds every signed transition
    // offset and array length before either is computed with int arithmetic.
    return (int)
        Math.min(
            maxStates + 1L, (CACHE_BYTE_BUDGET - frontierBytes) / (flatRowBytes + stateRowBytes));
  }

  private void growCache(int maxRows) {
    int rows = (int) Math.min(maxRows, statesById.length * 2L);
    transitions = Arrays.copyOf(transitions, rows * numClasses);
    statesById = Arrays.copyOf(statesById, rows);
    isAcceleratedState = Arrays.copyOf(isAcceleratedState, rows);
  }

  private void addStateToFlatArrays(State s) {
    statesById[s.id] = s;
    isAcceleratedState[s.id] = s.isStartState || s.accelerator != null;
    if (s.accelerator != null) {
      hasStateAccelerators = true;
    }
  }

  private int stateId(int offset) {
    // All nonnegative row offsets are exact multiples of numClasses. Rounding the scaled
    // reciprocal up adds less than one to offset / numClasses, so the shift gives the exact ID.
    return (int) ((offset * stateIdMultiplier) >>> Integer.SIZE);
  }

  private void pauseFailureTransition(int index, int offset) {
    if (pausedFailureTransitionCount == pausedFailureTransitions.length) {
      pausedFailureTransitions =
          Arrays.copyOf(
              pausedFailureTransitions,
              Math.min(transitions.length, Math.max(8, pausedFailureTransitionCount * 2)));
    }
    pausedFailureTransitions[pausedFailureTransitionCount++] = index;
    // This positive entry cannot be queued again before it is restored.
    transitions[index] = offset;
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record();
    }
  }

  private void restoreFailureTransitions() {
    for (int i = 0; i < pausedFailureTransitionCount; i++) {
      int index = pausedFailureTransitions[i];
      transitions[index] = -transitions[index];
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
    }
    pausedFailureTransitionCount = 0;
  }

  private void addTransition(State from, int cls, State to) {
    from.next[cls] = to;
    int entry;
    // Test the dead state first: an empty unanchored start expansion can mark it as a start state.
    if (to == deadState) {
      entry = DEAD_TAG;
    } else {
      // Negative entries already leave the hot loop for match handling. On DFAs with inner
      // narrowing, also flag failure frontiers so observing failure adds no per-character test.
      boolean needsAttention = to.isMatch() || (innerLiteralSearch != null && to.isStartState);
      int offset = to.id * numClasses;
      entry = needsAttention ? -offset : offset;
    }
    transitions[from.id * numClasses + cls] = entry;
  }

  /**
   * Collects all code point range boundaries from the program's CHAR_RANGE instructions. The
   * boundaries define equivalence classes: code points within the same interval between consecutive
   * boundaries have identical consuming-instruction behavior. Unicode word-boundary programs
   * additionally split these intervals by word membership in {@link #buildSetup}.
   *
   * <p>When the program contains word-boundary assertions ({@code \b} or {@code \B}), additional
   * boundaries are added at the edges of the word-character ranges ({@code [A-Za-z0-9_]}) so that
   * no equivalence class straddles the ASCII word/non-word boundary. This is necessary because the
   * DFA caches transitions per (state, class) and the word-boundary computation depends on whether
   * the current character is a word character.
   */
  @ColdPath("Runs once per program.")
  static int[] buildBoundaries(Prog prog) {
    IntArrayList bounds = new IntArrayList();
    bounds.add(0);
    bounds.add(Utils.MAX_RUNE + 1);
    boolean hasWordBoundary = false;
    boolean hasLineBoundary = false;
    for (int i = 0; i < prog.size(); i++) {
      switch (prog.opCode(i)) {
        case InstOp.OP_CHAR_RANGE -> {
          int lo = prog.charRangeLo(i);
          int hi = prog.charRangeHi(i);
          addRangeBoundaries(bounds, lo, hi);
          if (prog.foldCase(i)) {
            addCaseFoldBoundaries(bounds, lo, hi);
          }
        }
        case InstOp.OP_CHAR_CLASS -> {
          int[] ranges = prog.charClassRanges(i);
          for (int j = 0; j < ranges.length; j += 2) {
            bounds.add(ranges[j]);
            if (ranges[j + 1] < Utils.MAX_RUNE) {
              bounds.add(ranges[j + 1] + 1);
            }
          }
        }
        case InstOp.OP_EMPTY_WIDTH -> {
          int arg = prog.arg(i);
          if ((arg & (EmptyOp.WORD_BOUNDARY | EmptyOp.NON_WORD_BOUNDARY)) != 0) {
            hasWordBoundary = true;
          }
          if ((arg & (EmptyOp.UNICODE_WORD_BOUNDARY | EmptyOp.UNICODE_NON_WORD_BOUNDARY)) != 0) {
            hasWordBoundary = true;
          }
          if ((arg
                  & (EmptyOp.BEGIN_LINE
                      | EmptyOp.END_LINE
                      | EmptyOp.UNIX_BEGIN_LINE
                      | EmptyOp.UNIX_END_LINE))
              != 0) {
            hasLineBoundary = true;
          }
        }
        default -> {}
      }
    }
    if (hasLineBoundary) {
      // Line terminator characters trigger BEGIN_LINE (at the position after them) and
      // END_LINE (at their position). Give each its own equivalence class so the DFA can
      // cache different transitions for line terminators vs other characters.
      bounds.add(0x0A); // '\n'
      bounds.add(0x0B); // '\n' + 1
      bounds.add(0x0D); // '\r'
      bounds.add(0x0E); // '\r' + 1
      // Additional JDK line terminators: \u0085, \u2028, \u2029
      bounds.add(0x0085); // NEXT LINE
      bounds.add(0x0086); // NEXT LINE + 1
      bounds.add(0x2028); // LINE SEPARATOR
      bounds.add(0x202A); // PARAGRAPH SEPARATOR + 1 (covers both \u2028 and \u2029)
    }
    if (hasWordBoundary) {
      // Add boundaries at the edges of word-character ranges [0-9A-Za-z_].
      bounds.add(0x30); // '0'
      bounds.add(0x3A); // '9' + 1
      bounds.add(0x41); // 'A'
      bounds.add(0x5B); // 'Z' + 1
      bounds.add(0x5F); // '_'
      bounds.add(0x60); // '_' + 1
      bounds.add(0x61); // 'a'
      bounds.add(0x7B); // 'z' + 1
    }
    return bounds.toSortedUniqueArray();
  }

  /** Adds boundaries for a [lo, hi] code point range. */
  private static void addRangeBoundaries(IntArrayList bounds, int lo, int hi) {
    bounds.add(lo);
    if (hi < Utils.MAX_RUNE) {
      bounds.add(hi + 1);
    }
  }

  /**
   * Adds boundaries for all case-fold equivalents of each code point in [lo, hi]. When a CHAR_RANGE
   * instruction has the fold-case flag, characters outside [lo, hi] that fold into the range must
   * have their own equivalence classes so the DFA doesn't conflate them with non-matching
   * characters in the same class.
   */
  private static void addCaseFoldBoundaries(IntArrayList bounds, int lo, int hi) {
    for (int cp = lo; cp <= hi; cp++) {
      int folded = Inst.simpleFold(cp);
      while (folded != cp) {
        addRangeBoundaries(bounds, folded, folded);
        folded = Inst.simpleFold(folded);
      }
    }
  }

  /**
   * Exclusive upper bound of the code points that {@link #lowClassMap} maps directly. Every code
   * point below it is a single UTF-16 unit, so the String fast loops can step through it like
   * ASCII.
   */
  static final int LOW_LIMIT = 0x800;

  /** Initializes word membership only when a lookup table needs the Unicode word split. */
  private static final class LowUnicodeWordChars {
    private static final long[] BITS = buildLowUnicodeWordChars();
  }

  private static long[] buildLowUnicodeWordChars() {
    long[] bits = new long[LOW_LIMIT / Long.SIZE];
    for (int cp = 0; cp < LOW_LIMIT; cp++) {
      if (Nfa.isUnicodeWordChar(cp)) {
        bits[cp >>> 6] |= 1L << cp;
      }
    }
    return bits;
  }

  /** Returns {@link Nfa#isUnicodeWordChar} for a code point below {@link #LOW_LIMIT}. */
  static boolean isLowUnicodeWordChar(int cp) {
    return (LowUnicodeWordChars.BITS[cp >>> 6] & (1L << cp)) != 0;
  }

  /**
   * Builds the table mapping each code point below {@link #LOW_LIMIT} to its equivalence class, one
   * fill per interval. This avoids binary search for the most common characters.
   */
  private static int[] buildLowClassMap(int[] boundaries, boolean splitUnicodeWordClasses) {
    int[] map = new int[LOW_LIMIT];
    // boundaries[0] is 0, and each interval [boundaries[i], boundaries[i + 1]) is class i.
    for (int i = 0; i < boundaries.length && boundaries[i] < LOW_LIMIT; i++) {
      int end = i + 1 < boundaries.length ? Math.min(boundaries[i + 1], LOW_LIMIT) : LOW_LIMIT;
      Arrays.fill(map, boundaries[i], end, i);
    }
    if (splitUnicodeWordClasses) {
      // Like classOf, which splits code points above ASCII by Unicode word membership.
      for (int cp = 0; cp < LOW_LIMIT; cp++) {
        boolean word = cp < 128 ? Nfa.isWordChar(cp) : isLowUnicodeWordChar(cp);
        map[cp] = map[cp] * 2 + (word ? 1 : 0);
      }
    }
    return map;
  }

  /** Maps a code point (or -1 for end-of-text) to its equivalence class index. */
  private int classOf(int cp) {
    if (cp < 0) {
      return numClasses - 1;
    }
    if (cp < LOW_LIMIT) {
      return lowClassMap[cp];
    }
    int cacheIdx = cp & 255;
    if (cacheCps[cacheIdx] == cp) {
      return cacheClasses[cacheIdx];
    }
    int idx = Arrays.binarySearch(boundaries, cp);
    int cls = (idx >= 0) ? idx : (-idx - 1) - 1;
    if (splitUnicodeWordClasses) {
      cls = cls * 2 + (Nfa.isUnicodeWordChar(cp) ? 1 : 0);
    }
    cacheCps[cacheIdx] = cp;
    cacheClasses[cacheIdx] = cls;
    return cls;
  }

  // ---------------------------------------------------------------------------
  // Subset construction
  // ---------------------------------------------------------------------------

  /**
   * Starting from a set of instruction IDs, follows all empty transitions (ALT, NOP, CAPTURE,
   * EMPTY_WIDTH) and returns the sorted frontier of CHAR_RANGE, MATCH, and unsatisfied EMPTY_WIDTH
   * instruction IDs.
   *
   * <p>Unsatisfied EMPTY_WIDTH instructions are retained in the frontier so they can be re-checked
   * when context changes (e.g., at end-of-text, the EndText flag becomes true and {@code $} can
   * fire).
   */
  @ColdPath("Runs only while computing a new state.")
  private int[] expand(int[] seeds, int seedCount, int emptyFlags) {
    int gen = nextExpandGeneration();
    int[] visitedGen = expandVisitedGen;
    int[] stack = expandStack;
    int[] frontier = expandFrontier;
    int stackTop = 0;
    int frontierSize = 0;

    // Push seeds onto stack in reverse priority order.
    for (int i = seedCount - 1; i >= 0; i--) {
      stack[stackTop++] = seeds[i];
    }

    boolean flat = prog.didFlatten();

    while (stackTop > 0) {
      int id = stack[--stackTop];
      if (id == 0 || id >= prog.size() || visitedGen[id] == gen) {
        continue;
      }
      visitedGen[id] = gen;

      int op = prog.opCode(id);

      if (flat) {
        // Flat program list iteration
        if (!prog.isLast(id)) {
          stack[stackTop++] = id + 1;
        }

        switch (op) {
          case InstOp.OP_FAIL -> {}
          case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> {
            // AltMatch and ALT only transition to id + 1 (already pushed above)
          }
          case InstOp.OP_NOP, InstOp.OP_CAPTURE, InstOp.OP_LOOP_ENTER -> {
            stack[stackTop++] = prog.out(id);
          }
          case InstOp.OP_PROGRESS_CHECK -> {
            stack[stackTop++] = prog.out1(id);
            stack[stackTop++] = prog.out(id);
          }
          case InstOp.OP_EMPTY_WIDTH -> {
            if ((prog.arg(id) & ~emptyFlags) == 0) {
              stack[stackTop++] = prog.out(id);
            } else {
              frontier[frontierSize++] = id;
            }
          }
          case InstOp.OP_CHAR_RANGE, InstOp.OP_CHAR_CLASS -> frontier[frontierSize++] = id;
          case InstOp.OP_MATCH -> {
            if ((matchEndAssertion & ~emptyFlags) == 0) {
              frontier[frontierSize++] = id;
              if (!longest && !checkMatchEndAfterExpansion) {
                stackTop = 0;
              }
            }
          }
          default -> {}
        }
      } else {
        // Standard unflattened program traversal
        switch (op) {
          case InstOp.OP_FAIL -> {}
          case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> {
            stack[stackTop++] = prog.out1(id);
            stack[stackTop++] = prog.out(id);
          }
          case InstOp.OP_NOP, InstOp.OP_CAPTURE, InstOp.OP_LOOP_ENTER -> {
            stack[stackTop++] = prog.out(id);
          }
          case InstOp.OP_PROGRESS_CHECK -> {
            stack[stackTop++] = prog.out1(id);
            stack[stackTop++] = prog.out(id);
          }
          case InstOp.OP_EMPTY_WIDTH -> {
            if ((prog.arg(id) & ~emptyFlags) == 0) {
              stack[stackTop++] = prog.out(id);
            } else {
              frontier[frontierSize++] = id;
            }
          }
          case InstOp.OP_CHAR_RANGE, InstOp.OP_CHAR_CLASS -> frontier[frontierSize++] = id;
          case InstOp.OP_MATCH -> {
            if ((matchEndAssertion & ~emptyFlags) == 0) {
              frontier[frontierSize++] = id;
              if (!longest && !checkMatchEndAfterExpansion) {
                stackTop = 0;
              }
            }
          }
          default -> {}
        }
      }
    }

    if (longest) {
      sortSmall(frontier, frontierSize);
    }
    return Arrays.copyOf(frontier, frontierSize);
  }

  /** Sorts DFA frontiers, keeping insertion sort only for genuinely small arrays. */
  private static void sortSmall(int[] a, int len) {
    if (len > 32) {
      Arrays.sort(a, 0, len);
      return;
    }
    for (int i = 1; i < len; i++) {
      int key = a[i];
      int j = i - 1;
      while (j >= 0 && a[j] > key) {
        a[j + 1] = a[j];
        j--;
      }
      a[j + 1] = key;
    }
  }

  /** Returns true if any instruction ID in the sorted array is a MATCH instruction. */
  private boolean hasMatch(int[] insts) {
    for (int id : insts) {
      if (prog.opCode(id) == InstOp.OP_MATCH) {
        return true;
      }
    }
    return false;
  }

  /** Returns a new array with all MATCH instructions removed from the input array. */
  private int[] stripMatch(int[] insts) {
    int count = 0;
    for (int id : insts) {
      if (prog.opCode(id) != InstOp.OP_MATCH) {
        count++;
      }
    }
    if (count == insts.length) {
      return insts;
    }
    int[] result = new int[count];
    int idx = 0;
    for (int id : insts) {
      if (prog.opCode(id) != InstOp.OP_MATCH) {
        result[idx++] = id;
      }
    }
    return result;
  }

  private int nextExpandGeneration() {
    if (++expandGeneration == 0) {
      // Zero marks unused entries. Clear obsolete stamps before reusing any generation.
      Arrays.fill(expandVisitedGen, 0);
      expandGeneration = 1;
    }
    return expandGeneration;
  }

  /** Performs a stable deduplication of the input array, preserving insertion order. */
  private int[] stableDedup(int[] insts, int count) {
    int uniqueCount = 0;
    int gen = nextExpandGeneration();
    int[] visitedGen = expandVisitedGen;
    for (int i = 0; i < count; i++) {
      int id = insts[i];
      if (visitedGen[id] != gen) {
        visitedGen[id] = gen;
        uniqueCount++;
      }
    }
    if (uniqueCount == count) {
      int[] result = new int[count];
      System.arraycopy(insts, 0, result, 0, count);
      return result;
    }
    int[] result = new int[uniqueCount];
    gen = nextExpandGeneration();
    int idx = 0;
    for (int i = 0; i < count; i++) {
      int id = insts[i];
      if (visitedGen[id] != gen) {
        visitedGen[id] = gen;
        result[idx++] = id;
      }
    }
    return result;
  }

  /** Collects all match IDs (MATCH instruction arg values) from a DFA state's NFA instructions. */
  private int[] collectMatchIds(int[] insts) {
    int count = 0;
    for (int id : insts) {
      if (prog.opCode(id) == InstOp.OP_MATCH) {
        count++;
      }
    }
    if (count == 0) {
      return new int[0];
    }
    int[] ids = new int[count];
    int idx = 0;
    for (int id : insts) {
      if (prog.opCode(id) == InstOp.OP_MATCH) {
        ids[idx++] = prog.arg(id);
      }
    }
    return ids;
  }

  /** Records all match IDs (MATCH instruction arg values) from a DFA state's NFA instructions. */
  private BitSet collectMatchIds(int[] insts, BitSet seen) {
    for (int id : insts) {
      if (prog.opCode(id) == InstOp.OP_MATCH) {
        if (seen == null) {
          seen = new BitSet();
        }
        seen.set(prog.arg(id));
      }
    }
    return seen;
  }

  private static BitSet recordMatchIds(int[] ids, BitSet seen) {
    if (ids.length == 0) {
      return seen;
    }
    if (seen == null) {
      seen = new BitSet();
    }
    for (int id : ids) {
      seen.set(id);
    }
    return seen;
  }

  /** Gets or creates a cached state. Returns null if the state budget is exceeded. */
  private State getOrCreate(int[] insts, int flags) {
    return getOrCreate(insts, flags, null);
  }

  /**
   * Gets or creates a cached state with optional word-boundary match IDs. Returns null if the state
   * budget is exceeded.
   */
  @ColdPath("Runs on a state cache miss.")
  private State getOrCreate(int[] insts, int flags, int[] wordBoundaryMatchIds) {
    // Recreated states may carry derived metadata from a previous cache generation.
    flags &= ~FLAG_UNIVERSAL_PREFIX;
    if (insts.length == 0 && (flags & FLAG_MATCH) == 0) {
      return deadState;
    }
    lookupKey.reset(insts, flags, wordBoundaryMatchIds);
    State s = cache.get(lookupKey);
    lookupKey.reset(EMPTY_INSTS, 0, null);
    if (s != null) {
      return s;
    }
    int matchIdCount = wordBoundaryMatchIds == null ? 0 : wordBoundaryMatchIds.length;
    long stateBytes =
        cachedStateBytes + stateRowBytes + Integer.BYTES * ((long) insts.length + matchIdCount);
    int requiredRows = nextStateId + 1;
    if (nextStateId > maxStates
        || stateBytes + flatRowBytes * Math.max(requiredRows, statesById.length)
            > CACHE_BYTE_BUDGET) {
      return null;
    }
    if (nextStateId == statesById.length) {
      // Limit geometric growth as if the new slots were all in use. The check above guarantees
      // that this leaves room for at least the new state and its transition row.
      growCache(cacheRowLimit(stateBytes - stateRowBytes * requiredRows));
    }
    StateKey key = new StateKey(insts, flags, wordBoundaryMatchIds);
    boolean isHighestPriorityMatch =
        (anyMatch && (flags & FLAG_MATCH) != 0)
            || (insts.length > 0 && prog.opCode(insts[0]) == InstOp.OP_MATCH);
    StateAccelerator accelerator = analyzeStateAcceleration(insts, flags, isHighestPriorityMatch);
    if (acceptsAnyRemainingPrefix(insts, flags)) {
      flags |= FLAG_UNIVERSAL_PREFIX;
      hasUniversalPrefixStates = true;
    }
    s =
        new State(
            nextStateId++,
            insts,
            flags,
            wordBoundaryMatchIds,
            numClasses,
            isHighestPriorityMatch,
            accelerator);
    addStateToFlatArrays(s);
    cache.put(key, s);
    cachedStateBytes = stateBytes;
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordDfaStateBuild(insts.length);
    }
    return s;
  }

  /** Anchors the next scan without crediting input that the DFA has not actually visited. */
  private void beginSearch(int anchorPos) {
    if (hasProgressAnchor && lastSearchBailed) {
      // The caller may have used the NFA after a bailout, but its exact work is unknown here.
      // Give each fallback one bounded retry credit, never the possibly unscanned gap to the
      // next search position (which may even belong to a different input).
      backoffProgress += 64;
      lastSearchBailed = false;
    }
    progressAnchor = anchorPos;
    hasProgressAnchor = true;
    if (leadingExpansionCursor != null) {
      leadingExpansionCursor.reset();
    }
  }

  /** Credits only the span reached while the current DFA search was active. */
  private void recordSearchProgress(int pos) {
    long span = Math.abs((long) pos - progressAnchor);
    dfaStepsSinceReset += span;
    backoffProgress += span;
    progressAnchor = pos;
  }

  /** Records the visited span and releases per-search input state before returning. */
  private <T> T completeSearch(T result, int pos) {
    if (hasGraphemeSemantics) {
      graphemeContext = null;
    }
    recordSearchProgress(pos);
    return result;
  }

  /**
   * Builds a missing cached forward transition and, when no acceleration is active, consumes the
   * cached nonmatching run that follows it. Keeps the miss-and-resume path out of {@link
   * #doSearchInternal} so its bytecode size and register allocation stay unaffected. Returns {@code
   * -1L} if the state budget is exhausted, or the resulting position in the high word and state ID
   * in the low word.
   */
  private long transitionOrScanForward(
      State s,
      int cls,
      int cp,
      InputScanner text,
      String stringText,
      int pos,
      int nextPos,
      int posDepThreshold,
      boolean canAccelerate) {
    int textLen = text.length();
    State ns = transitionOrReset(s, cls, cp, text, Math.min(nextPos, textLen), pos);
    if (ns == null) {
      return -1L;
    }
    if (!canAccelerate && !hasStateAccelerators && ns != deadState && !ns.isMatch()) {
      int limit = hasPositionDependentTransitions ? posDepThreshold - 1 : textLen;
      return scanCachedForwardLow(text, stringText, nextPos, limit, ns);
    }
    return ((long) nextPos << 32) | ns.id;
  }

  /**
   * After building a missing transition, consume the cached nonmatching run that follows it. Keep
   * this scan in the general loop so the fast loop never cycles across cache construction. Returns
   * the position in the high word and the state ID in the low word.
   */
  private long scanCachedForwardLow(
      InputScanner text, String stringText, int pos, int limit, State state) {
    int offset = state.id * numClasses;
    int[] transitions = this.transitions;
    int[] lowClassMap = this.lowClassMap;
    while (pos < limit) {
      int ch = lowAt(stringText, text, pos);
      if (ch < 0) {
        break;
      }
      int next = transitions[offset + lowClassMap[ch]];
      if (next <= 0) {
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordForwardDfaStep();
      }
      offset = next;
      pos++;
    }
    return ((long) pos << 32) | stateId(offset);
  }

  /** Returns the cursor position in the high word and cached state offset in the low word. */
  private long scanCachedReverseLow(
      InputScanner text,
      String stringText,
      int pos,
      int limit,
      int stateOffset,
      int maxInputUnits) {
    int[] transitions = this.transitions;
    int[] lowClassMap = this.lowClassMap;
    while (pos > limit) {
      int ch = lowAt(stringText, text, pos - 1);
      // Callers start at or below the position-dependent threshold, so every destination here
      // is cacheable.
      if (ch < 0) {
        break;
      }
      int next = transitions[stateOffset + lowClassMap[ch]];
      // Unknown, dead (DEAD_TAG), and accepting transitions go through ordinary state handling.
      if (next <= 0) {
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        if (maxInputUnits != Integer.MAX_VALUE) {
          WorkCounter.record();
        } else {
          WorkCounter.recordReverseDfaStep();
        }
      }
      stateOffset = next;
      pos--;
    }
    return ((long) pos << 32) | (stateOffset & 0xffffffffL);
  }

  /**
   * Continues a cached scan that needs the earliest or anchored start. The limit is at least
   * startLimit, so every consumed cached transition stays inside the search bounds.
   */
  @MaxBytecodeSize(
      value = 325,
      reason =
          "hot reverse cached-match loop; must stay within -XX:FreqInlineSize so clean profiles"
              + " keep inlining it into doSearchReverse")
  private CachedReverseScan scanCachedReverseMatches(
      InputScanner text,
      String stringText,
      int pos,
      int limit,
      int stateOffset,
      int maxInputUnits,
      int startLimit,
      boolean longest,
      int matchStart,
      boolean ambiguous) {
    int[] transitions = this.transitions;
    State[] statesById = this.statesById;
    int[] lowClassMap = this.lowClassMap;
    boolean needEndMatch = prog.anchorEnd();
    // No states can be created inside this cached loop. A cache with no proofs needs no
    // per-transition proof check, even when it contains many accepting states.
    boolean prefixProofs =
        longest && hasUniversalPrefixStates && text.isCodePointBoundary(startLimit);
    while (pos > limit) {
      int ch = lowAt(stringText, text, pos - 1);
      if (ch < 0) {
        break;
      }
      int next = transitions[stateOffset + lowClassMap[ch]];
      if (next == 0) {
        break;
      }
      if (WorkCounterConfig.ENABLED) {
        if (maxInputUnits != Integer.MAX_VALUE) {
          WorkCounter.record();
        } else {
          WorkCounter.recordReverseDfaStep();
        }
      }
      if (next < 0) {
        if (next == DEAD_TAG) {
          break;
        }
        next = -next;
        State state = statesById[stateId(next)];
        if (state.isMatch()) {
          int flags = state.flags;
          // A self-transition cannot acquire a proof that was false when this state was entered.
          if (prefixProofs && next != stateOffset && (flags & FLAG_UNIVERSAL_PREFIX) != 0) {
            return new CachedReverseScan(pos - 1, next, startLimit, ambiguous, true);
          }
          boolean beforeOnly =
              (flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE;
          // In longest mode the after-consume position wins when both positions accept. In
          // anchored mode only startLimit is eligible, so the same choice preserves its bounds.
          int candidate = beforeOnly ? pos : pos - 1;
          if (!needEndMatch || candidate == startLimit) {
            matchStart = matchStart >= 0 ? Math.min(matchStart, candidate) : candidate;
            ambiguous |= (flags & FLAG_MATCH_AFTER_DEFERRED) != 0;
          }
        }
      }
      stateOffset = next;
      pos--;
    }
    return new CachedReverseScan(pos, stateOffset, matchStart, ambiguous, false);
  }

  private static boolean canSkipRemainingPrefix(
      State state, InputScanner text, int startLimit, boolean longest) {
    return longest
        && (state.flags & FLAG_UNIVERSAL_PREFIX) != 0
        && text.isCodePointBoundary(startLimit);
  }

  /** Completes a forward search, publishing its final start-acceleration backoff state. */
  private SearchResult completeForwardSearch(SearchResult result, int pos, long startBackoff) {
    lastStartBackoff = startBackoff;
    return completeSearch(result, pos);
  }

  /**
   * Creates a search entry state, retrying after a permitted cache reset when the budget is full.
   */
  private State startStateOrReset(InputScanner text, int pos, boolean anchored, boolean reverse) {
    State s = startState(text, pos, anchored, reverse);
    if (s != null) {
      return s;
    }
    if (statesById.length == 0) {
      return budgetExhausted();
    }
    if (!resetCache(pos)) {
      return null;
    }
    s = startState(text, pos, anchored, reverse);
    return s == null ? budgetExhausted() : s;
  }

  /**
   * Creates the entry state of a new search. A generation begun in the middle of an earlier search
   * holds no start state. Refusing the reset here would bail before the DFA covers any input, so
   * the only credit is {@link #beginSearch}'s flat retry allowance. Admit at most one forced entry
   * reset per policy-accepted reset instead, so alternating start contexts on a non-convergent
   * pattern still follow exponential backoff. The policy's accounting and backoff penalty still
   * apply: a refused generation keeps its {@link #unproductiveResets} shift.
   */
  private State searchStartState(InputScanner text, int pos, boolean anchored, boolean reverse) {
    State s = startState(text, pos, anchored, reverse);
    if (s == null && statesById.length != 0 && nextStateId > 1) {
      if (!resetCache(pos)) {
        if (forcedResetSinceAcceptedReset) {
          return budgetExhausted();
        }
        clearCache();
        forcedResetSinceAcceptedReset = true;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordDfaForcedReset();
        }
      }
      s = startState(text, pos, anchored, reverse);
    }
    return s == null ? budgetExhausted() : s;
  }

  /**
   * Positions a full generation must have covered before its reset counts as productive. Identical
   * to {@code MIN_PROGRESS_PER_CACHED_STATE * states} when the states average at most {@link
   * #SMALL_STATE_INSTS} instructions. Larger states lower it in proportion to their extra build
   * cost, but never below one position per state built after the generation's entry state.
   */
  static long sizeWeightedResetThreshold(long states, long instUnits) {
    long strict = MIN_PROGRESS_PER_CACHED_STATE * states;
    long excess = Math.max(0L, instUnits - SMALL_STATE_INSTS * states);
    long overhead = STATE_OVERHEAD_INSTS * states;
    long weighted =
        overhead + excess == 0 ? strict : Math.ceilDiv(strict * overhead, overhead + excess);
    return Math.max(states - 1, weighted);
  }

  /**
   * Discards every cached state, freeing the whole state budget for the rest of the search.
   *
   * <p>Returns false if the current cache generation did not cover its required DFA positions
   * before filling the budget and the exponential backoff window ({@code threshold <<
   * unproductiveResets}) has not yet elapsed. The caller must then abandon the DFA for the active
   * search and let the NFA finish it.
   *
   * <p>A reset invalidates every {@link State} the caller holds. State ids restart from zero and
   * the transition rows and state metadata are rebuilt from scratch, so any {@code State}
   * reference, state offset, or local copy of the flat arrays held across the call is stale.
   */
  private boolean resetCache(int pos) {
    if (!mayResetCache(pos)) {
      return false;
    }
    forcedResetSinceAcceptedReset = false;
    clearCache();
    return true;
  }

  private boolean mayResetCache(int pos) {
    long delta = Math.abs((long) pos - progressAnchor);
    dfaStepsSinceReset += delta;
    backoffProgress += delta;
    progressAnchor = pos;

    long states = nextStateId - 1L;
    if (states == 0) {
      lastSearchBailed = true;
      return false;
    }
    long strict = MIN_PROGRESS_PER_CACHED_STATE * states;
    long threshold = strict;
    if (consecutiveRelaxedResets < MAX_CONSECUTIVE_RELAXED_RESETS) {
      // cachedStateBytes = stateRowBytes (dead row) + sum(stateRowBytes + 4 * (insts + matchIds)).
      long instUnits = (cachedStateBytes - stateRowBytes * (states + 1)) / Integer.BYTES;
      threshold = sizeWeightedResetThreshold(states, instUnits);
    }
    if (dfaStepsSinceReset >= threshold) {
      unproductiveResets = 0;
      if (dfaStepsSinceReset >= strict) {
        consecutiveRelaxedResets = 0;
      } else {
        consecutiveRelaxedResets++;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordDfaRelaxedReset();
        }
      }
      return true;
    }
    int shifts =
        currentGenerationPenalized
            ? unproductiveResets
            : Math.min(unproductiveResets + 1, MAX_RESET_BACKOFF_SHIFT);
    unproductiveResets = shifts;
    if (backoffProgress < (threshold << shifts)) {
      currentGenerationPenalized = true;
      lastSearchBailed = true;
      return false;
    }
    return true;
  }

  private void clearCache() {
    dfaStepsSinceReset = 0;
    backoffProgress = 0;
    lastSearchBailed = false;
    currentGenerationPenalized = false;
    Arrays.fill(transitions, 0, nextStateId * numClasses, 0);
    pausedFailureTransitionCount = 0;
    pendingFailureTransitionIndex = -1;
    Arrays.fill(statesById, 0, nextStateId, null);
    Arrays.fill(isAcceleratedState, 0, nextStateId, false);
    // The dead state outlives the reset, so clear the transitions recorded on it by hand.
    Arrays.fill(deadState.next, null);
    // A surviving start-cache entry would hand back a state the flat arrays no longer describe.
    Arrays.fill(startStateByContext, null);
    if (fastStartStates != null) {
      Arrays.fill(fastStartStates, null);
    }
    cache.clear();
    cachedStateBytes = stateRowBytes;
    hasUniversalPrefixStates = false;
    hasStateAccelerators = false;
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordDfaReset((long) nextStateId * numClasses);
    }
    nextStateId = 1;
    addStateToFlatArrays(deadState);
  }

  /** Returns null and signals fallback when the cache cannot hold the states the search needs. */
  private State budgetExhausted() {
    lastSearchBailed = true;
    return null;
  }

  /**
   * Returns whether the most recent search on this DFA returned null because the state budget was
   * exhausted: the cache was full and {@link #resetCache} refused to clear it, or the freshly
   * cleared cache still could not hold the states the search needed.
   *
   * <p>Every null result from {@link #doSearch}, {@link #doSearchReverse}, and {@link
   * #doSearchMany} sets this, which is what lets callers report a null result as {@link
   * StrategyReason#DFA_BUDGET_EXCEEDED}. A new way for a search to return null for any other reason
   * must not set it, and needs its own {@link StrategyReason}.
   */
  boolean lastSearchBailed() {
    return lastSearchBailed;
  }

  /**
   * Returns the input position at which the most recent search stopped: how far right a forward
   * search read, or how far left a reverse search read.
   */
  int lastSearchStop() {
    return progressAnchor;
  }

  /**
   * Re-creates {@code s} in a freshly reset cache. The result is a distinct object with a different
   * id, so callers must adopt it in place of {@code s}.
   */
  private State recreateAfterReset(State s) {
    State recreated = getOrCreate(s.insts, s.flags, s.wordBoundaryMatchIds);
    if (recreated != null && s.isStartState) {
      recreated.isStartState = true;
      isAcceleratedState[recreated.id] = true;
    }
    return recreated;
  }

  /**
   * Computes the transition out of {@code s} on {@code cp}, resetting the state cache and retrying
   * once if the state budget is exhausted. The transition is not recorded on {@code s}, for callers
   * whose destination position makes it unsafe to cache.
   *
   * <p>Returns null if the DFA must give up and let the NFA finish the search. Otherwise callers
   * must replace {@code s} with the returned state and must not reuse anything else derived from
   * it; see {@link #resetCache}.
   */
  private State computeNextOrReset(State s, int cp, InputScanner text, int nextPos, int pos) {
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordDfaUncachedStep();
    }
    State ns = computeNext(s, cp, text, nextPos, pos);
    if (ns != null) {
      return ns;
    }
    if (!resetCache(pos)) {
      return null;
    }
    State recreated = recreateAfterReset(s);
    State next = recreated == null ? null : computeNext(recreated, cp, text, nextPos, pos);
    return next == null ? budgetExhausted() : next;
  }

  /**
   * As {@link #computeNextOrReset}, additionally recording the transition under {@code cls} so
   * later visits take it straight from the cache. The transition is recorded on whichever state is
   * live after a reset, not on the now-discarded {@code s}.
   */
  private State transitionOrReset(
      State s, int cls, int cp, InputScanner text, int nextPos, int pos) {
    State ns = computeNext(s, cp, text, nextPos, pos);
    if (ns == null) {
      if (!resetCache(pos)) {
        return null;
      }
      s = recreateAfterReset(s);
      if (s == null) {
        return budgetExhausted();
      }
      ns = computeNext(s, cp, text, nextPos, pos);
      if (ns == null) {
        return budgetExhausted();
      }
    }
    addTransition(s, cls, ns);
    return ns;
  }

  /**
   * Proves an accepting reverse frontier loops to itself for every code-point class. Assertions,
   * graphemes, and progress registers exclude the proof. It establishes language recognition,
   * independently of capture selection or priority between terminal endpoints.
   */
  private boolean acceptsAnyRemainingPrefix(int[] insts, int flags) {
    if (!prog.reversed()
        || !longest
        || (flags & FLAG_MATCH) == 0
        || prog.hasEmptyWidth()
        || prog.hasGraphemeSemantics()
        || prog.numLoopRegs() != 0) {
      return false;
    }
    int[] seeds = new int[insts.length];
    for (int index = 0; index + 1 < boundaries.length; index++) {
      int codePoint = boundaries[index];
      int count = 0;
      for (int id : insts) {
        if (instMatches(id, codePoint)) {
          seeds[count++] = prog.out(id);
        }
      }
      if (count == 0 || !Arrays.equals(insts, expand(seeds, count, 0))) {
        return false;
      }
    }
    return true;
  }

  @ColdPath("Runs once per new state.")
  private StateAccelerator analyzeStateAcceleration(
      int[] insts, int flags, boolean isHighestPriorityMatch) {
    if (isHighestPriorityMatch || insts.length == 0 || (flags & FLAG_MATCH) != 0) {
      return null;
    }
    for (int id : insts) {
      int op = prog.opCode(id);
      if (op == InstOp.OP_EMPTY_WIDTH || op == InstOp.OP_MATCH) {
        return null;
      }
    }

    int escapeCount = 0;
    int[] escapes = new int[3];
    int[] seeds = new int[insts.length];

    for (int ch = 0; ch < 128; ch++) {
      int seedCount = 0;
      for (int id : insts) {
        if (instMatches(id, ch)) {
          seeds[seedCount++] = prog.out(id);
        }
      }
      if (seedCount == 0 || !Arrays.equals(expand(seeds, seedCount, 0), insts)) {
        if (escapeCount < 3) {
          escapes[escapeCount] = ch;
        }
        escapeCount++;
        if (escapeCount > 3) {
          return null;
        }
      }
    }

    // The scanner skips directly to an ASCII escape and therefore also skips over non-ASCII code
    // points. Prove that every non-ASCII equivalence class remains in this state before enabling
    // the accelerator. The DFA boundaries make one representative per interval sufficient.
    for (int i = 0; i + 1 < boundaries.length; i++) {
      int ch = Math.max(128, boundaries[i]);
      if (ch >= boundaries[i + 1]) {
        continue;
      }
      int seedCount = 0;
      for (int id : insts) {
        if (instMatches(id, ch)) {
          seeds[seedCount++] = prog.out(id);
        }
      }
      if (seedCount == 0 || !Arrays.equals(expand(seeds, seedCount, 0), insts)) {
        return null;
      }
    }

    return switch (escapeCount) {
      case 1 -> new StateAccelerator.SingleAsciiEscape(escapes[0]);
      case 2 -> new StateAccelerator.AsciiPairEscape(escapes[0], escapes[1]);
      case 3 -> new StateAccelerator.AsciiTripleEscape(escapes[0], escapes[1], escapes[2]);
      default -> null;
    };
  }

  /** Returns whether this DFA was constructed with start-position acceleration enabled. */
  boolean hasStartAcceleration() {
    return hasStartAcceleration;
  }

  /** Returns whether this DFA can accelerate start positions for the supplied input substrate. */
  boolean hasStartAcceleration(InputScanner text) {
    return startAccelerationPolicy(text, null) != null;
  }

  /** Visible for testing. */
  AcceleratorPolicy utf8StartPolicy() {
    return utf8StartPolicy;
  }

  /** Visible for testing. */
  AcceleratorPolicy stringStartPolicy() {
    return stringStartPolicy;
  }

  private AcceleratorPolicy startAccelerationPolicy(InputScanner text, State startState) {
    AcceleratorPolicy policy =
        text instanceof Utf8InputScanner ? utf8StartPolicy : stringStartPolicy;
    if (policy != null) {
      return policy;
    }
    if (startState != null && startState.accelerator != null) {
      return startState.accelerator.policy();
    }
    return null;
  }

  private boolean instMatches(int id, int ch) {
    int op = prog.opCode(id);
    if (op == InstOp.OP_CHAR_RANGE) {
      return prog.matchesChar(id, ch);
    }
    if (op == InstOp.OP_CHAR_CLASS) {
      return prog.matchesCharClass(id, ch);
    }
    return false;
  }

  /**
   * Computes the start state for the given position context.
   *
   * <p>For unanchored searches, uses {@code prog.startUnanchored()} which enters the {@code .*?}
   * prefix loop that the compiler generates. This keeps all start positions alive within the DFA
   * state without needing to restart at each position (unlike the NFA).
   */
  State startState(InputScanner text, int pos, boolean anchored) {
    return startState(text, pos, anchored, false);
  }

  private int emptyFlags(InputScanner text, int pos) {
    if (!hasGraphemeSemantics && !prog.hasWordBoundary() && !prog.hasTextAnchor()) {
      return 0;
    }
    int flags =
        Nfa.emptyFlags(
            text,
            pos,
            hasGraphemeSemantics,
            graphemeContext,
            prog.hasWordBoundary(),
            prog.hasTextAnchor());
    if (prog.reversed()) {
      int rev =
          flags
              & ~(EmptyOp.BEGIN_TEXT
                  | EmptyOp.END_TEXT
                  | EmptyOp.BEGIN_LINE
                  | EmptyOp.END_LINE
                  | EmptyOp.UNIX_BEGIN_LINE
                  | EmptyOp.UNIX_END_LINE);
      if ((flags & EmptyOp.BEGIN_TEXT) != 0) {
        rev |= EmptyOp.END_TEXT;
      }
      if ((flags & EmptyOp.END_TEXT) != 0) {
        rev |= EmptyOp.BEGIN_TEXT;
      }
      if ((flags & EmptyOp.BEGIN_LINE) != 0) {
        rev |= EmptyOp.END_LINE;
      }
      if ((flags & EmptyOp.END_LINE) != 0) {
        rev |= EmptyOp.BEGIN_LINE;
      }
      if ((flags & EmptyOp.UNIX_BEGIN_LINE) != 0) {
        rev |= EmptyOp.UNIX_END_LINE;
      }
      if ((flags & EmptyOp.UNIX_END_LINE) != 0) {
        rev |= EmptyOp.UNIX_BEGIN_LINE;
      }
      flags = rev;
    }
    return flags;
  }

  /**
   * Computes the start state with an explicit "last word" override for reverse searches.
   *
   * @param reverseContext if true, FLAG_LAST_WORD is set based on the character AT pos (the char to
   *     the right of where a reverse scan begins), rather than the character BEFORE pos
   */
  State startState(InputScanner text, int pos, boolean anchored, boolean reverseContext) {
    if (statesById.length == 0) {
      return null;
    }
    if (fastStartStates == null) {
      return computeStartState(text, pos, anchored, reverseContext);
    }
    int index = fastStartIndex(text, pos, anchored, reverseContext);
    State s = fastStartStates[index];
    if (s == null) {
      s = computeStartState(text, pos, anchored, reverseContext);
      fastStartStates[index] = s;
    }
    return s;
  }

  /**
   * Without text anchors, CRLF context or grapheme semantics, a start state depends only on its
   * direction and anchoring and, for {@code \b} programs, on whether the characters on either side
   * of {@code pos} are ASCII and Unicode word characters (see {@link Nfa#emptyFlags}).
   */
  private int fastStartIndex(InputScanner text, int pos, boolean anchored, boolean reverseContext) {
    int index = (anchored ? 1 : 0) | (reverseContext ? 2 : 0);
    if (fastStartStates.length == 4) {
      return index;
    }
    if (pos > 0) {
      int cp = text.codePointBefore(pos);
      boolean word = Nfa.isWordChar(cp);
      index |= (word ? 4 : 0) | ((cp < 128 ? word : Nfa.isUnicodeWordChar(cp)) ? 8 : 0);
    }
    if (pos < text.length()) {
      int cp = text.codePointAt(pos);
      boolean word = Nfa.isWordChar(cp);
      index |= (word ? 16 : 0) | ((cp < 128 ? word : Nfa.isUnicodeWordChar(cp)) ? 32 : 0);
    }
    return index;
  }

  @ColdPath("Start states are memoized per context.")
  private State computeStartState(
      InputScanner text, int pos, boolean anchored, boolean reverseContext) {
    int startInst = anchored ? prog.start() : prog.startUnanchored();
    if (startInst == 0) {
      return deadState;
    }
    int emptyFlags = emptyFlags(text, pos);

    // Determine word-character context for \b/\B support.
    boolean lastWord = false;
    boolean lastUnicodeWord = false;
    if (prog.hasWordBoundary()) {
      if (reverseContext) {
        if (pos < text.length()) {
          int cp = text.codePointAt(pos);
          lastWord = Nfa.isWordChar(cp);
          lastUnicodeWord = cp < 128 ? lastWord : Nfa.isUnicodeWordChar(cp);
        }
      } else {
        if (pos > 0) {
          int cp = text.codePointBefore(pos);
          lastWord = Nfa.isWordChar(cp);
          lastUnicodeWord = cp < 128 ? lastWord : Nfa.isUnicodeWordChar(cp);
        }
      }
    }

    boolean crLfContext =
        hasCrLfContext
            && (prog.reversed()
                ? pos < text.length() && text.asciiAt(pos) == '\n'
                : pos > 0 && text.asciiAt(pos - 1) == '\r');

    // Include the adjacent scan character: deferred line assertions distinguish CRLF from
    // standalone CR/LF even when the frontier and all empty-width flags are identical.
    int cacheKey =
        (anchored ? anchoredCacheBit : 0)
            | (reverseContext ? reverseCacheBit : 0)
            | (crLfContext ? crLfCacheBit : 0)
            | ((emptyFlags & startCacheEmptyFlagsMask) << 2)
            | (lastWord ? 2 : 0)
            | (lastUnicodeWord ? 1 : 0);
    // Mix high assertion/context bits into the index instead of indexing the full key space.
    int cacheIndex = (cacheKey * 0x9E3779B9) >>> 24;
    State cached = startStateByContext[cacheIndex];
    if (cached != null && startStateContextKeys[cacheIndex] == cacheKey) {
      return cached;
    }

    computeBuf[0] = startInst;
    int[] insts = expand(computeBuf, 1, emptyFlags);
    int flags = emptyFlags & stateEmptyFlagsMask;
    if (hasMatch(insts)) {
      flags |= FLAG_MATCH;
    }
    if (lastWord) {
      flags |= FLAG_LAST_WORD;
    }
    if (lastUnicodeWord) {
      flags |= FLAG_LAST_UNICODE_WORD;
    }
    if (crLfContext) {
      flags |= FLAG_CRLF_CONTEXT;
    }
    State s = getOrCreate(insts, flags);
    if (s != null) {
      // An anchored start can also be an in-progress unanchored frontier. Marking it as
      // idle would allow start acceleration to skip characters belonging to that match.
      if (!anchored && !reverseContext) {
        s.isStartState = true;
        isAcceleratedState[s.id] = true;
      }
      startStateContextKeys[cacheIndex] = cacheKey;
      startStateByContext[cacheIndex] = s;
    }
    return s;
  }

  /**
   * Returns the lowest position at which text-length-dependent emptyFlags (END_TEXT or DOLLAR_END)
   * are active. Transitions whose destination is at or beyond this threshold must bypass the {@code
   * State.next[]} cache, because the cache is keyed by (state, character-class) which is
   * position-independent, but END_TEXT/DOLLAR_END depend on the absolute position relative to
   * {@code text.length()}.
   *
   * <ul>
   *   <li>END_TEXT is set at {@code pos == text.length()}.
   *   <li>DOLLAR_END is set at {@code pos == text.length()} and also before the trailing line
   *       terminator at end of text. For {@code \r\n} this can be up to 2 characters back.
   * </ul>
   *
   * <p>For most of the text, transitions are cached normally. Only the last 1–3 character
   * transitions (near end-of-text) bypass the cache. The end-of-text sentinel ({@code cp < 0}) is
   * safe to cache in forward search and on non-empty reverse inputs; on empty input in reverse
   * search, position 0 is also end-of-text so {@code BEGIN_LINE}/{@code UNIX_BEGIN_LINE} (reversed
   * {@code END_LINE}/{@code UNIX_END_LINE}) are absent and the sentinel must bypass the cache.
   */
  private int positionDependentThreshold(InputScanner text) {
    if (!hasPositionDependentTransitions) {
      // Without position-dependent assertions, trailing line endings cannot affect cached steps.
      // The reverse fast path can also include those trailing line endings.
      return text.length();
    }
    if (hasGraphemeSemantics) {
      return 0;
    }
    // BEGIN_TEXT is represented by the start state, and BEGIN_LINE is normally derived from the
    // consumed character. The only position-dependent transitions are therefore near text end:
    // END_TEXT/DOLLAR_END, plus the exception that a final line terminator must not create a
    // BEGIN_LINE assertion past the end of the input.
    // Either scoped mode may occur in an instruction, even if the stripped anchor uses LF only.
    int trailing = text.trailingLineTerminatorStart(false, text.length());
    return trailing >= 0 ? trailing : text.length();
  }

  private int trailingLineStart(InputScanner text) {
    int len = text.length();
    if (len == 0) {
      return len;
    }
    int trailing = text.trailingLineTerminatorStart(prog.dollarAnchorUnixLines(), len);
    return trailing >= 0 ? trailing : len;
  }

  @MaxBytecodeSize(
      value = 35,
      reason =
          "C2 always inlines methods of at most MaxInlineSize (35) bytes. Called per character in"
              + " the three general Dfa loops; keep it at or below 35 bytes.")
  private boolean transitionDependsOnPosition(int cp, int position, int threshold) {
    // Line assertions that depend on the unit after a CR (or, in reverse, before an LF) are
    // deferred to the next transition (see deferredLineStartUnit), so only the end of the input
    // makes a destination position dependent.
    return hasPositionDependentTransitions && cp >= 0 && position >= threshold;
  }

  private boolean hasSurrogateWordContext(int cp) {
    return cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE && prog.hasWordBoundary();
  }

  /**
   * Computes the next DFA state from the current state for a given code point.
   *
   * <p>For each CHAR_RANGE instruction in the current state, checks if it matches the code point.
   * Collects the successor instructions, expands them through empty transitions, and returns the
   * resulting state.
   *
   * @param nextPos the position after consuming {@code cp}: its end in a forward search and its
   *     start in a reverse search
   * @param scanPos the position before consuming {@code cp}; in a reverse search, the end of {@code
   *     cp}, or the start limit when {@code cp} only supplies context before it
   */
  @ColdPath("Runs on a transition cache miss.")
  private State computeNext(State s, int cp, InputScanner text, int nextPos, int scanPos) {
    // At end of text, re-expand the current instruction set with end-of-text empty flags.
    // This allows empty-width assertions like $ and \b to fire.
    if (cp < 0) {
      // Compute empty flags for end-of-text, but override word boundary using state context.
      int emptyFlags = emptyFlags(text, nextPos);
      // At end-of-text the "current" character is not a word char.
      boolean wasWord = (s.flags & FLAG_LAST_WORD) != 0;
      if (wasWord) {
        emptyFlags = (emptyFlags | EmptyOp.WORD_BOUNDARY) & ~EmptyOp.NON_WORD_BOUNDARY;
      } else {
        emptyFlags = (emptyFlags | EmptyOp.NON_WORD_BOUNDARY) & ~EmptyOp.WORD_BOUNDARY;
      }
      boolean wasUnicodeWord = (s.flags & FLAG_LAST_UNICODE_WORD) != 0;
      if (wasUnicodeWord) {
        emptyFlags =
            (emptyFlags | EmptyOp.UNICODE_WORD_BOUNDARY) & ~EmptyOp.UNICODE_NON_WORD_BOUNDARY;
      } else {
        emptyFlags =
            (emptyFlags | EmptyOp.UNICODE_NON_WORD_BOUNDARY) & ~EmptyOp.UNICODE_WORD_BOUNDARY;
      }
      // Re-expand from the successors of EMPTY_WIDTH instructions that now pass.
      int seedCount = 0;
      for (int id : s.insts) {
        if (prog.opCode(id) == InstOp.OP_EMPTY_WIDTH && (prog.arg(id) & ~emptyFlags) == 0) {
          computeBuf[seedCount++] = prog.out(id);
        }
      }
      if (seedCount == 0) {
        return deadState;
      }
      int[] nextInsts = expand(computeBuf, seedCount, emptyFlags);
      if (nextInsts.length == 0) {
        return deadState;
      }
      int flags = emptyFlags & stateEmptyFlagsMask;
      if (hasMatch(nextInsts)) {
        flags |= FLAG_MATCH | FLAG_MATCH_BEFORE;
      }
      // End-of-text is not a word char, so FLAG_LAST_WORD is not set.
      return getOrCreate(nextInsts, flags);
    }

    int pos = cp >= 0 ? nextPos - Character.charCount(cp) : text.length();
    // Step 1: Re-evaluate unsatisfied EMPTY_WIDTH instructions that are now satisfiable.
    // Three kinds of assertions fire BEFORE consuming cp and depend on context that can't
    // be predicted when the state was built:
    //
    //   (a) Word boundary (\b, \B): depends on whether cp is a word character, combined
    //       with the previous character (FLAG_LAST_WORD in the state).
    //   (b) END_LINE ($): fires when cp is a line terminator. The DFA caches transitions
    //       per (state, char-class). END_LINE at position P depends on whether text[P] is
    //       a line terminator, but two positions with the same (state, char-class) may have
    //       different characters at P. So END_LINE is deferred and re-expanded here when
    //       the current character is a line terminator.
    //   (c) BEGIN_LINE after a CR (forward) or, in reverse, before an LF: whether it holds
    //       depends on whether cp completes a CRLF pair (see deferredLineStartUnit).
    //
    // All are re-expanded before consuming the character so that MATCH instructions
    // reached through these assertions are detected at the correct position.
    boolean isWord = false;
    boolean isUnicodeWord = false;
    int wordBeforeFlags = 0;
    int unicodeWordBeforeFlags = 0;
    if (prog.hasWordBoundary()) {
      isWord = Nfa.isWordChar(cp);
      boolean wasWord = (s.flags & FLAG_LAST_WORD) != 0;
      wordBeforeFlags = (isWord != wasWord) ? EmptyOp.WORD_BOUNDARY : EmptyOp.NON_WORD_BOUNDARY;
      isUnicodeWord = cp < 128 ? isWord : Nfa.isUnicodeWordChar(cp);
      boolean wasUnicodeWord = (s.flags & FLAG_LAST_UNICODE_WORD) != 0;
      unicodeWordBeforeFlags =
          (isUnicodeWord != wasUnicodeWord)
              ? EmptyOp.UNICODE_WORD_BOUNDARY
              : EmptyOp.UNICODE_NON_WORD_BOUNDARY;
      if (hasSurrogateWordContext(cp)) {
        // A cursor can start inside a pair. Consumption then sees an unpaired half, but the
        // assertions on either side of it still classify their adjacent character in the input
        // context. The following assertion is recorded in the next state. Reverse search that
        // resumes inside a pair also consumes the low half; the assertion at its right edge must
        // see the whole pair, not the half.
        // Only split-pair cursors bypass the cache; truly unpaired halves remain cacheable.
        if (prog.reversed()
            && Character.isLowSurrogate((char) cp)
            && !text.isCodePointBoundary(nextPos)) {
          boolean pairIsUnicodeWord = Nfa.isUnicodeWordChar(text.codePointBefore(nextPos + 1));
          unicodeWordBeforeFlags =
              (pairIsUnicodeWord != wasUnicodeWord)
                  ? EmptyOp.UNICODE_WORD_BOUNDARY
                  : EmptyOp.UNICODE_NON_WORD_BOUNDARY;
        }
        int adjacent = prog.reversed() ? text.codePointAt(nextPos) : text.codePointBefore(nextPos);
        isUnicodeWord = Nfa.isUnicodeWordChar(adjacent);
      }
    }
    // FLAG_CRLF_CONTEXT: the previous scanned unit was CR (forward) or LF (reverse). Neither line
    // assertion holds between the two halves of a CRLF pair.
    boolean afterCrLfLead = (s.flags & FLAG_CRLF_CONTEXT) != 0;
    boolean crLfPair = afterCrLfLead && cp == (prog.reversed() ? '\r' : '\n');
    boolean endLineHere = Nfa.isLineTerminator(cp) && !crLfPair;
    // In reverse, END_LINE and UNIX_END_LINE represent the original line starts after cp, and a
    // final line terminator starts no line (see Nfa.emptyFlags). The transition that consumes it
    // starts at or after the position-dependent threshold, so it is not cached.
    boolean reverseLineStartAllowed = !prog.reversed() || scanPos < text.length();
    endLineHere &= reverseLineStartAllowed;

    // In reverse, END_LINE represents an original BEGIN_LINE assertion: after a CR is a
    // line start only when the character to its right (already scanned) is not LF.
    int nextCrLfFlags =
        hasCrLfContext && cp == (prog.reversed() ? '\n' : '\r') ? FLAG_CRLF_CONTEXT : 0;
    int reExpandEmptyFlags =
        (s.flags & stateEmptyFlagsMask) | wordBeforeFlags | unicodeWordBeforeFlags;
    if (endLineHere) {
      reExpandEmptyFlags |= EmptyOp.END_LINE;
    }
    if (cp == '\n' && reverseLineStartAllowed) {
      reExpandEmptyFlags |= EmptyOp.UNIX_END_LINE;
    }
    if (afterCrLfLead && !crLfPair && deferredLineStartUnit >= 0) {
      // The line start (forward) or original line end (reverse) left unresolved when the previous
      // transition consumed the CR or LF holds here, because cp does not complete a CRLF pair.
      reExpandEmptyFlags |= EmptyOp.BEGIN_LINE;
    }
    int[] instsWithoutMatch = stripMatch(s.insts);

    // Collect expanded instructions and detect deferred matches in priority order.
    int[] tempExpanded = new int[prog.size()];
    int tempCount = 0;
    boolean hasMatchFromDeferred = false;
    boolean deferredMatchIsPrimary = false;
    int[] deferredMatchIds = null;
    BitSet allDeferredMatches = null;
    boolean isMatchValid = false;

    for (int id : instsWithoutMatch) {
      if (prog.opCode(id) == InstOp.OP_EMPTY_WIDTH && (prog.arg(id) & ~reExpandEmptyFlags) == 0) {
        int[] expanded = expand(new int[] {prog.out(id)}, 1, reExpandEmptyFlags);
        if (hasMatch(expanded)) {
          hasMatchFromDeferred = true;
          if (collectAllMatches) {
            allDeferredMatches = collectMatchIds(expanded, allDeferredMatches);
          } else {
            deferredMatchIds = collectMatchIds(expanded);
            deferredMatchIsPrimary = isMatchPrimary(expanded);
          }
          // Add non-MATCH instructions from this expansion.
          for (int x : expanded) {
            if (prog.opCode(x) != InstOp.OP_MATCH) {
              if (tempCount == tempExpanded.length) {
                tempExpanded = Arrays.copyOf(tempExpanded, tempExpanded.length * 2);
              }
              tempExpanded[tempCount++] = x;
            }
          }
          // A multi-pattern search retains every branch and the unanchored restart frontier
          // after a match. A single-pattern search can prune once it has a valid match.
          if (!collectAllMatches) {
            if (!checkMatchEndAfterExpansion) {
              isMatchValid = true;
            } else {
              int textLen = text.length();
              int trailingTermStart = prog.dollarAnchorEnd() ? trailingLineStart(text) : textLen;
              if (pos == textLen || (trailingTermStart < textLen && pos == trailingTermStart)) {
                isMatchValid = true;
              }
            }
            if (!longest && isMatchValid && !prog.reversed()) {
              // Only first-match search can discard lower-priority consuming branches.
              // Longest-match search must retain them because they may extend this match.
              break;
            }
          }
        } else {
          for (int x : expanded) {
            if (tempCount == tempExpanded.length) {
              tempExpanded = Arrays.copyOf(tempExpanded, tempExpanded.length * 2);
            }
            tempExpanded[tempCount++] = x;
          }
        }
      } else {
        if (tempCount == tempExpanded.length) {
          tempExpanded = Arrays.copyOf(tempExpanded, tempExpanded.length * 2);
        }
        tempExpanded[tempCount++] = id;
      }
    }
    if (allDeferredMatches != null) {
      deferredMatchIds = matchIds(allDeferredMatches);
    }
    int[] expandedInsts = stableDedup(tempExpanded, tempCount);

    // Step 2: Process CHAR_RANGE/CHAR_CLASS transitions against cp.
    int successorCount = 0;
    boolean hasUnanchoredLoopTransition = false;
    int unanchoredStart = prog.anchorStart() ? 0 : prog.startUnanchored();
    for (int id : expandedInsts) {
      int op = prog.opCode(id);
      if ((op == InstOp.OP_CHAR_RANGE && prog.matchesChar(id, cp))
          || (op == InstOp.OP_CHAR_CLASS && prog.matchesCharClass(id, cp))) {
        int out = prog.out(id);
        if (unanchoredStart != 0 && out == unanchoredStart) {
          hasUnanchoredLoopTransition = true;
        } else {
          computeBuf[successorCount++] = out;
        }
      }
    }
    if (hasUnanchoredLoopTransition && !isMatchValid) {
      computeBuf[successorCount++] = unanchoredStart;
    }

    if (successorCount == 0) {
      // No character transition matched, but if deferred assertion expansion revealed a MATCH,
      // return a match state. FLAG_MATCH_BEFORE indicates the match position should be
      // recorded at the current position (before consuming cp), not after.
      if (hasMatchFromDeferred) {
        return getOrCreate(
            EMPTY_INSTS,
            FLAG_MATCH
                | FLAG_MATCH_BEFORE
                | nextCrLfFlags
                | (isWord ? FLAG_LAST_WORD : 0)
                | (isUnicodeWord ? FLAG_LAST_UNICODE_WORD : 0),
            deferredMatchIds);
      }
      return deadState;
    }

    // Compute empty flags at nextPos (after consuming cp). Omit deferred flags:
    // word boundary (depends on the next character), END_LINE (depends on what's at
    // nextPos, not deterministic for cache), and BEGIN_LINE after deferredLineStartUnit
    // (depends on the unit at nextPos in the scan direction). Unsatisfied EMPTY_WIDTH
    // instructions remain in the frontier for re-evaluation when the next character arrives.
    int emptyFlags = emptyFlags(text, nextPos);
    // At an eligible end, resolve all assertions before pruning the ordered frontier.
    // These transitions bypass the cache because their destination is position dependent.
    if (matchEndAssertion == 0 || (emptyFlags & matchEndAssertion) == 0) {
      emptyFlags &= ~(EmptyOp.WORD_BOUNDARIES | EmptyOp.END_LINE | EmptyOp.UNIX_END_LINE);
      if (cp == deferredLineStartUnit) {
        emptyFlags &= ~EmptyOp.BEGIN_LINE;
      }
    }
    if (prog.reversed()) {
      // In reverse, END_TEXT represents the original BEGIN_TEXT at position 0. Transitions are
      // cached by (state, class), so a destination at position 0 must not resolve it: the cached
      // state would accept an interior \A. The end-of-text step at position 0 resolves it.
      emptyFlags &= ~EmptyOp.END_TEXT;
    }

    int[] nextInsts = expand(computeBuf, successorCount, emptyFlags);

    if (nextInsts.length == 0) {
      if (hasMatchFromDeferred) {
        return getOrCreate(
            EMPTY_INSTS,
            FLAG_MATCH
                | FLAG_MATCH_BEFORE
                | nextCrLfFlags
                | (isWord ? FLAG_LAST_WORD : 0)
                | (isUnicodeWord ? FLAG_LAST_UNICODE_WORD : 0),
            deferredMatchIds);
      }
      return deadState;
    }

    int flags = (emptyFlags & stateEmptyFlagsMask) | nextCrLfFlags;
    if (hasMatchFromDeferred && !collectAllMatches) {
      // A deferred assertion (\b, \B, or multiline $) fired before consuming the current
      // character and reached a MATCH instruction.
      if (deferredMatchIsPrimary) {
        flags |= FLAG_MATCH | FLAG_MATCH_BEFORE;
        if (hasMatch(nextInsts)) {
          flags |= FLAG_MATCH_AFTER_DEFERRED;
        }
      } else {
        if (hasMatch(nextInsts)) {
          flags |= FLAG_MATCH | (prog.reversed() ? FLAG_MATCH_BEFORE_SHADOWED : 0);
        } else {
          flags |= FLAG_MATCH | FLAG_MATCH_BEFORE;
        }
      }
    } else if (hasMatchFromDeferred || hasMatch(nextInsts)) {
      flags |= FLAG_MATCH;
    }
    if (isWord) {
      flags |= FLAG_LAST_WORD;
    }
    if (isUnicodeWord) {
      flags |= FLAG_LAST_UNICODE_WORD;
    }
    return getOrCreate(nextInsts, flags, deferredMatchIds);
  }

  // ---------------------------------------------------------------------------
  // Search
  // ---------------------------------------------------------------------------

  /**
   * Searches for a match using the DFA, starting from position 0.
   *
   * @param prog the compiled program
   * @param text the input text
   * @param anchored whether to anchor the search at the start
   * @param longest whether to find the longest match (vs. earliest/first match)
   * @return search result, or {@code null} if the DFA exceeded its state budget (caller should fall
   *     back to NFA)
   */
  static SearchResult search(Prog prog, String text, boolean anchored, boolean longest) {
    return search(prog, new StringInputScanner(text), 0, anchored, longest, DEFAULT_MAX_STATES);
  }

  /** Search with explicit state budget, starting from position 0. */
  static SearchResult search(
      Prog prog, String text, boolean anchored, boolean longest, int maxStates) {
    return search(prog, new StringInputScanner(text), 0, anchored, longest, maxStates);
  }

  /**
   * Search with explicit start position and state budget.
   *
   * @param prog the compiled program
   * @param text the input text
   * @param startPos the char index in {@code text} at which to begin searching
   * @param anchored whether to anchor the search at {@code startPos}
   * @param longest whether to find the longest match (vs. earliest/first match)
   * @param maxStates maximum DFA state budget
   * @return search result, or {@code null} if the DFA exceeded its state budget
   */
  static SearchResult search(
      Prog prog, String text, int startPos, boolean anchored, boolean longest, int maxStates) {
    return search(prog, new StringInputScanner(text), startPos, anchored, longest, maxStates);
  }

  static SearchResult search(Prog prog, InputScanner text, boolean anchored, boolean longest) {
    return search(prog, text, 0, anchored, longest, DEFAULT_MAX_STATES);
  }

  static SearchResult search(
      Prog prog, InputScanner text, boolean anchored, boolean longest, int maxStates) {
    return search(prog, text, 0, anchored, longest, maxStates);
  }

  static SearchResult search(
      Prog prog,
      InputScanner text,
      int startPos,
      boolean anchored,
      boolean longest,
      int maxStates) {
    Dfa dfa = new Dfa(prog, maxStates, buildSetup(prog), longest);
    return dfa.doSearch(text, startPos, anchored, longest);
  }

  /**
   * Main DFA search loop, starting from position 0.
   *
   * @see #doSearch(String, int, boolean, boolean)
   */
  SearchResult doSearch(String text, boolean anchored, boolean longest) {
    return doSearch(new StringInputScanner(text), 0, anchored, longest);
  }

  SearchResult doSearch(String text, int startPos, boolean anchored, boolean longest) {
    return doSearch(new StringInputScanner(text), startPos, anchored, longest);
  }

  SearchResult doSearch(InputScanner text, boolean anchored, boolean longest) {
    return doSearch(text, 0, anchored, longest);
  }

  /**
   * Searches from a position that the caller may already have selected with this DFA's start
   * accelerator.
   *
   * <p>A preselected position must still be matched normally because it is only a candidate. The
   * flag suppresses the redundant accelerator call at exactly {@code startPos}; acceleration
   * remains available after the DFA consumes input and returns to its start state.
   */
  SearchResult doSearch(
      InputScanner text,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean startPositionPreselected) {
    return doSearchInternal(
        text, startPos, anchored, longest, startPositionPreselected, AdaptiveBackoff.NEUTRAL);
  }

  /**
   * Like {@link #doSearch(InputScanner, int, boolean, boolean, boolean)}, but starts from the
   * start-acceleration backoff state {@code startBackoff} left by an earlier search of the same
   * input. The updated state is available from {@link #startBackoff()} when this returns.
   */
  SearchResult doSearch(
      InputScanner text,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean startPositionPreselected,
      long startBackoff) {
    return doSearchInternal(
        text, startPos, anchored, longest, startPositionPreselected, startBackoff);
  }

  /**
   * Returns the start-acceleration backoff state at the end of the most recent forward search.
   *
   * <p>Searches that cannot use start acceleration return their initial state unchanged.
   */
  long startBackoff() {
    return lastStartBackoff;
  }

  int nativeScanUnits() {
    return nativeScanUnits;
  }

  private int findStateEscape(StateAccelerator accelerator, InputScanner text, int pos, int end) {
    int escape = StateAccelerator.findNextEscape(accelerator, text, pos, end);
    nativeScanUnits +=
        StateAccelerator.cheapScanUnits(accelerator, text, (escape < 0 ? end : escape) - pos, true);
    return escape;
  }

  /**
   * Fast-forwards the start position of unanchored search matching when returning to the start
   * state.
   */
  private int fastForward(
      InputScanner text,
      int pos,
      int startSkipLimit,
      State startState,
      Utf8StartAccelerator.SearchCursor utf8Cursor,
      boolean allowInnerProbe) {
    int candidate = findStartCandidate(text, pos, startSkipLimit, startState, utf8Cursor);
    if (candidate < 0 || !allowInnerProbe) {
      return candidate;
    }
    if (innerProbeState == INNER_PROBE_WAITING) {
      innerProbeResumePos += Math.max(0, candidate - pos);
      return candidate;
    }
    if (innerProbeState != INNER_PROBE_READY) {
      return candidate;
    }
    innerProbeState = INNER_PROBE_USED;
    int narrowed = innerLiteralSearch.searchStart(text, candidate);
    if (narrowed <= candidate) {
      return narrowed;
    }
    // Preserve the ordinary accelerator's terminal context boundary. The DFA evaluates
    // position-dependent transitions from there rather than skipping over that boundary.
    if (hasPositionDependentTransitions && narrowed >= startSkipLimit) {
      return Math.max(candidate, startSkipLimit);
    }
    return findStartCandidate(text, narrowed, startSkipLimit, startState, utf8Cursor);
  }

  private void updateInnerProbeState(int pos) {
    if (innerProbeState == INNER_PROBE_WAITING && pos >= innerProbeResumePos) {
      innerProbeState = INNER_PROBE_READY;
      innerProbeResumePos = 0;
    }
  }

  private int findStartCandidate(
      InputScanner text,
      int pos,
      int startSkipLimit,
      State startState,
      Utf8StartAccelerator.SearchCursor utf8Cursor) {
    if (text instanceof Utf8InputScanner utf8Scanner && utf8StartAccelerator != null) {
      int idx =
          utf8Cursor != null
              ? utf8Cursor.findCandidate(utf8Scanner, pos)
              : utf8StartAccelerator instanceof Utf8StartAccelerator.LeadingExpansion le
                  ? le.findCandidate(utf8Scanner, pos, leadingExpansionCursor)
                  : Utf8StartAccelerator.findNextCandidate(utf8StartAccelerator, utf8Scanner, pos);
      return idx >= 0 ? Math.min(idx, startSkipLimit) : -1;
    }
    if (text instanceof StringInputScanner stringScanner && stringStartAccelerator != null) {
      return stringStartAccelerator instanceof StringStartAccelerator.LeadingExpansion le
          ? le.findCandidate(
              stringScanner.text(), pos, prog.lineStartUnixLines(), leadingExpansionCursor)
          : StringStartAccelerator.findNextCandidate(
              stringStartAccelerator, stringScanner.text(), pos, prog.lineStartUnixLines());
    }
    if (text instanceof StringRegionInputScanner region && stringStartAccelerator != null) {
      return stringStartAccelerator instanceof StringStartAccelerator.LeadingExpansion le
          ? le.findCandidate(region, pos, prog.lineStartUnixLines(), leadingExpansionCursor)
          : StringStartAccelerator.findNextCandidate(
              stringStartAccelerator, region, pos, prog.lineStartUnixLines());
    }
    return fastForwardStartState(text, pos, startSkipLimit, startState);
  }

  private int fastForwardStartState(
      InputScanner text, int pos, int startSkipLimit, State startState) {
    if (startState != null && startState.accelerator != null) {
      int limit = hasPositionDependentTransitions ? startSkipLimit : text.length();
      int idx = StateAccelerator.findNextEscape(startState.accelerator, text, pos, limit);
      if (idx >= 0) {
        return idx;
      }
      if (hasPositionDependentTransitions && limit < text.length()) {
        return limit;
      }
      return -1;
    }
    return pos;
  }

  /**
   * Main DFA search loop.
   *
   * <p>Iterates over each code point in the text starting from {@code startPos}, following
   * transitions. When a match state is reached, records the position. In earliest-match mode,
   * returns immediately. In longest-match mode, continues to find the longest match.
   *
   * @param text the full input text
   * @param startPos the char index in {@code text} at which to begin searching
   * @param anchored whether to anchor the search at {@code startPos}
   * @param longest whether to find the longest match
   * @return search result with positions relative to {@code text}, or {@code null} if the DFA
   *     exceeded its state budget
   */
  SearchResult doSearch(InputScanner text, int startPos, boolean anchored, boolean longest) {
    return doSearchInternal(text, startPos, anchored, longest, false, AdaptiveBackoff.NEUTRAL);
  }

  /** Returns an accepting witness, without selecting prioritized match bounds. */
  SearchResult searchExists(
      InputScanner text, int startPos, boolean anchored, boolean preselected, long backoff) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.FWD);
    }
    if (!anyMatch) {
      throw new IllegalStateException("existence search requires an existence DFA");
    }
    return doSearchInternal(text, startPos, anchored, false, preselected, backoff);
  }

  @MaxBytecodeSize(
      value = 2500,
      reason =
          "Loop root: the forward DFA search loop, compiled on its own. Its compiled layout is"
              + " tuned, so this cap leaves little headroom. A/B DFA find rows, with clean and"
              + " polluted profiles, before raising this.")
  private SearchResult doSearchInternal(
      InputScanner text,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean startPositionPreselected,
      long startBackoff) {
    if (hasGraphemeSemantics) {
      graphemeContext = GraphemeSupport.Context.create(text, true);
    }
    beginSearch(startPos);
    nativeScanUnits = 0;
    int pos = startPos;
    int textLen = text.length();
    String stringText =
        text instanceof StringInputScanner stringScanner ? stringScanner.text() : null;
    // If the compiled program requires end-of-text matching (stripped $ or \z), enforce it.
    boolean needEndMatch = checkMatchEndAfterExpansion;
    boolean dollarEnd = needEndMatch && prog.dollarAnchorEnd();
    // $ allows matching before a trailing line terminator at end of text (JDK default $
    // behavior).
    // Compute the start position of the trailing line terminator for dollarAnchorEnd matching.
    int trailingTermStart = dollarEnd ? trailingLineStart(text) : textLen;

    // Position-dependent flag threshold: emptyFlags at positions >= this threshold contain
    // text-length-dependent flags (END_TEXT at textLen, DOLLAR_END near the end when text ends
    // with a line terminator). Transitions computed at such positions must NOT be cached
    // because the same (state, character-class) pair at a different position (in the same or
    // a different text) would produce a different result. See the class-level comment on
    // DFA caching invariants.
    int posDepThreshold = positionDependentThreshold(text);
    // The cache threshold is at or before every eligible end, including in UNIX_LINES mode.
    // Stop before a transition into that range so the uncached ordered closure can evaluate MATCH.
    int startSkipLimit =
        matchEndAssertion != 0 ? text.retreatByCodePoints(posDepThreshold, 1) : posDepThreshold - 1;
    int stateSkipLimit = matchEndAssertion != 0 ? startSkipLimit : textLen;

    State s = searchStartState(text, startPos, anchored, false);
    if (s == null) {
      return completeForwardSearch(null, pos, startBackoff);
    }

    boolean matched = false;
    int matchEnd = -1;
    // Check if start state is already a match (e.g., empty pattern or .*? prefix).
    if (s.isMatch()) {
      if (isRequiredEndMatch(startPos, needEndMatch, textLen, trailingTermStart)) {
        matched = true;
        matchEnd = startPos;
        if (!longest && canStopAtFirstMatch(s, text, startPos, needEndMatch)) {
          return completeForwardSearch(new SearchResult(true, startPos), pos, startBackoff);
        }
      }
    }

    if (s == deadState) {
      return completeForwardSearch(new SearchResult(matched, matchEnd), pos, startBackoff);
    }

    AcceleratorPolicy activePolicy = startAccelerationPolicy(text, s);
    boolean canAccelerate = activePolicy != null && !anchored;
    Utf8StartAccelerator.SearchCursor utf8Cursor =
        canAccelerate && text instanceof Utf8InputScanner
            ? Utf8StartAccelerator.searchCursor(utf8StartAccelerator)
            : null;
    // Select a non-null policy without involving anchored. In affected JDK 25/26 builds, C2 can
    // move a field load on a CMoveP above the null guard (JDK-8385420 / JDK-8387395).
    // Anchored searches never use these tuning values, so their policy choice is immaterial.
    AcceleratorPolicy tuning = activePolicy != null ? activePolicy : AcceleratorPolicy.DEFAULT;
    int minSkip = tuning.minProfitableSkip();
    int lossLimit = tuning.strikeBudget() * minSkip;
    int initialQuarantineWindow = tuning.initialQuarantineWindow();
    int maxQuarantineWindow = tuning.maxQuarantineWindow();

    // Compare each scan's saved DFA work with that accelerator's minimum profitable skip.
    // Candidate spacing includes work already done by the DFA, especially during quarantine;
    // crediting that work would restore an accelerator that is still unprofitable. Only actual
    // skips in excess of the estimated call cost can repay the deficit and reset quarantine.
    // One strike's allowance is one call's cost: a break-even call cannot erase another call's
    // loss. The deficit stays bounded by the allowance, regardless of the size of the input.
    // The caller may carry the backoff state across searches of the same input (see
    // AdaptiveBackoff), so a sequence of find() calls pays the loss limit once rather than once per
    // search. It is read here once and written back once when the search completes.
    long backoff = startBackoff;
    // The first position at which the loops below may call the accelerator, or MAX_VALUE when
    // they never may. Folding canAccelerate in keeps the per-step test to one comparison.
    int accelerationResumePos =
        canAccelerate ? AdaptiveBackoff.resumePos(backoff) : Integer.MAX_VALUE;
    // A preselected start position is never re-scanned; -1 when there is none.
    int preselectedPos = startPositionPreselected ? startPos : -1;
    // A successful first candidate pays no suffix scan or backward probe. Returning to the
    // unanchored start state after consuming input proves that every earlier candidate failed.
    // A small native-work budget avoids probing for isolated short failures. Only ordinary
    // prefix-scan skips move its threshold; input consumed by native matching pays the budget.
    // Probe at most once per search, independently of ordinary prefix-scan quarantine. A failed
    // bounded backward probe falls back to this same DFA pass; it is never retried at each start.
    innerProbeState =
        canAccelerate && innerLiteralSearch != null && !longest
            ? INNER_PROBE_WAITING
            : INNER_PROBE_DISABLED;
    innerProbeResumePos = (long) startPos + InnerLiteralSearch.MIN_FAILED_INPUT_UNITS;
    pendingFailureTransitionIndex = -1;
    if (innerProbeState == INNER_PROBE_WAITING && pausedFailureTransitionCount != 0) {
      restoreFailureTransitions();
    }

    int[] transitions = this.transitions;
    State[] statesById = this.statesById;
    boolean[] isAcceleratedState = this.isAcceleratedState;
    int[] lowClassMap = this.lowClassMap;
    // Fast path: loop through code points below LOW_LIMIT, which are single UTF-16 units
    while (pos < textLen) {
      updateInnerProbeState(pos);
      if (s.isStartState
          && ((pos >= accelerationResumePos && pos != preselectedPos && textLen - pos >= minSkip)
              || (!matched && innerProbeState == INNER_PROBE_READY))) {
        int nextPos = fastForward(text, pos, startSkipLimit, s, utf8Cursor, !matched);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordStartScan(nextPos < 0 ? textLen - pos : nextPos - pos);
        }
        if (nextPos == -1) {
          pos = textLen;
          return completeForwardSearch(new SearchResult(matched, matchEnd), pos, backoff);
        }
        backoff =
            AdaptiveBackoff.recordSkip(
                backoff,
                nextPos - pos,
                nextPos,
                textLen,
                minSkip,
                lossLimit,
                initialQuarantineWindow,
                maxQuarantineWindow);
        accelerationResumePos = AdaptiveBackoff.resumePos(backoff);
        if (nextPos > pos) {
          pos = nextPos;
          if (pos >= textLen && matchEndAssertion == 0) {
            break;
          }
          s = startStateOrReset(text, pos, anchored, false);
          if (s == null) {
            return completeForwardSearch(null, pos, backoff);
          }
          // Creating a start state, or resetting the cache, can grow or replace the contents of
          // the flat arrays, just like computeNext below.
          transitions = this.transitions;
          statesById = this.statesById;
          isAcceleratedState = this.isAcceleratedState;
          if (s.isMatch()) {
            if (isRequiredEndMatch(pos, needEndMatch, textLen, trailingTermStart)) {
              matched = true;
              matchEnd = pos;
              if (!longest && canStopAtFirstMatch(s, text, pos, needEndMatch)) {
                return completeForwardSearch(new SearchResult(true, pos), pos, backoff);
              }
            }
          }
          if (s == deadState) {
            return completeForwardSearch(new SearchResult(matched, matchEnd), pos, backoff);
          }
        }
      }
      if (s.accelerator != null && (!s.isStartState || anchored) && (stateSkipLimit - pos >= 16)) {
        int nextPos = findStateEscape(s.accelerator, text, pos, stateSkipLimit);
        if (nextPos == -1) {
          pos = stateSkipLimit;
          break;
        }
        if (nextPos > pos) {
          pos = nextPos;
          if (pos >= textLen) {
            break;
          }
        }
      }
      boolean breakOnAcceleratedState =
          innerProbeState == INNER_PROBE_READY
              || pos >= accelerationResumePos
              || hasStateAccelerators;
      boolean hitAcceleratedState = false;
      int limit =
          hasPositionDependentTransitions ? Math.min(textLen, posDepThreshold - 1) : textLen;
      if (innerProbeState == INNER_PROBE_WAITING) {
        // Reuse the scan limit to pay the budget without polling a long threshold in the loop.
        limit = (int) Math.min(limit, innerProbeResumePos);
      }
      int sId = s.id * numClasses;
      if (breakOnAcceleratedState) {
        int nonAccelSelfLoopRow = -1;
        accelLoop:
        while (true) {
          int cls;
          int nsId;
          while (true) {
            if (pos >= limit) {
              break accelLoop;
            }
            int ch = lowAt(stringText, text, pos);
            if (ch < 0) {
              break accelLoop;
            }
            cls = lowClassMap[ch];
            nsId = transitions[sId + cls];
            if (nsId == 0) {
              break accelLoop;
            }
            if (nsId < 0 || (nsId == sId && sId != nonAccelSelfLoopRow)) {
              break;
            }
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.recordForwardDfaStep();
            }
            sId = nsId;
            pos++;
          }
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordForwardDfaStep();
          }
          if (nsId < 0) {
            if (nsId == DEAD_TAG) {
              sId = 0;
              break;
            }
            nsId = -nsId;
            State ns = statesById[stateId(nsId)];
            if (ns.isMatch() && !needEndMatch) {
              boolean useBefore =
                  (ns.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE;
              int endPos = useBefore ? pos : pos + 1;
              if (!longest && ns.isHighestPriorityMatch) {
                return completeForwardSearch(new SearchResult(true, endPos), pos, backoff);
              }
              matched = true;
              matchEnd = endPos;
            }
            if (ns.isStartState
                && (innerProbeState == INNER_PROBE_READY || innerProbeState == INNER_PROBE_USED)) {
              if (innerProbeState == INNER_PROBE_USED) {
                pendingFailureTransitionIndex = sId + cls;
              }
              sId = nsId;
              pos++;
              hitAcceleratedState = true;
              break;
            }
          }
          if (nsId == sId) {
            if (isAcceleratedState[stateId(sId)]) {
              pos++;
              hitAcceleratedState = true;
              break;
            }
            nonAccelSelfLoopRow = sId;
          }
          sId = nsId;
          pos++;
        }
      } else {
        // Nest a tight positive-transition loop so C2 can unroll it without spilling pos or the
        // lookup tables. Keep nsId == 0 separate from nsId < 0 (breaking plainLoop directly) so a
        // cache miss does not make the match/dead path reachable on no-match profiles.
        plainLoop:
        while (true) {
          int nsId;
          while (true) {
            if (pos >= limit) {
              break plainLoop;
            }
            int ch = lowAt(stringText, text, pos);
            if (ch < 0) {
              break plainLoop;
            }
            nsId = transitions[sId + lowClassMap[ch]];
            if (nsId == 0) {
              break plainLoop;
            }
            if (nsId < 0) {
              break;
            }
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.recordForwardDfaStep();
            }
            sId = nsId;
            pos++;
          }
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordForwardDfaStep();
          }
          if (nsId == DEAD_TAG) {
            sId = 0;
            break;
          }
          nsId = -nsId;
          State ns = statesById[stateId(nsId)];
          if (ns.isMatch() && !needEndMatch) {
            boolean useBefore =
                (ns.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE;
            int endPos = useBefore ? pos : pos + 1;
            if (!longest && ns.isHighestPriorityMatch) {
              return completeForwardSearch(new SearchResult(true, endPos), pos, backoff);
            }
            matched = true;
            matchEnd = endPos;
          }
          sId = nsId;
          pos++;
        }
      }
      s = statesById[stateId(sId)];
      if (pendingFailureTransitionIndex >= 0) {
        // Keep all transition-table writes outside the cached scalar loop.
        pauseFailureTransition(pendingFailureTransitionIndex, sId);
        pendingFailureTransitionIndex = -1;
      }

      if (pos >= textLen || sId == 0) {
        break;
      }
      if (hitAcceleratedState) {
        continue;
      }
      if (hasPositionDependentTransitions && pos + 1 >= posDepThreshold) {
        break;
      }
      if (innerProbeState == INNER_PROBE_WAITING && pos >= innerProbeResumePos) {
        continue;
      }
      // Leave the fast loop for the general loop on non-ASCII or uncached transitions (nsId == 0).
      // Avoiding a transitionOrReset call on the outer fast-loop backedge keeps C2 from spilling
      // inner-loop state once any transition is built under Tier-3 profiling.
      break;
    }

    // General loop handles other code points, position-dependent checks, and trailing end-of-text
    // sentinel
    generalLoop:
    while (s != deadState && pos <= textLen) {
      updateInnerProbeState(pos);
      if (s.isStartState
          && ((pos >= accelerationResumePos && pos != preselectedPos && textLen - pos >= minSkip)
              || (!matched && innerProbeState == INNER_PROBE_READY))) {
        int nextPos = fastForward(text, pos, startSkipLimit, s, utf8Cursor, !matched);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordStartScan(nextPos < 0 ? textLen - pos : nextPos - pos);
        }
        if (nextPos == -1) {
          pos = textLen;
          return completeForwardSearch(new SearchResult(matched, matchEnd), pos, backoff);
        }
        backoff =
            AdaptiveBackoff.recordSkip(
                backoff,
                nextPos - pos,
                nextPos,
                textLen,
                minSkip,
                lossLimit,
                initialQuarantineWindow,
                maxQuarantineWindow);
        accelerationResumePos = AdaptiveBackoff.resumePos(backoff);
        if (nextPos > pos) {
          pos = nextPos;
          if (pos > textLen) {
            break generalLoop;
          }
          s = startStateOrReset(text, pos, anchored, false);
          if (s == null) {
            return completeForwardSearch(null, pos, backoff);
          }
          if (s.isMatch()) {
            if (isRequiredEndMatch(pos, needEndMatch, textLen, trailingTermStart)) {
              matched = true;
              matchEnd = pos;
              if (!longest && canStopAtFirstMatch(s, text, pos, needEndMatch)) {
                return completeForwardSearch(new SearchResult(true, pos), pos, backoff);
              }
            }
          }
          if (s == deadState) {
            return completeForwardSearch(new SearchResult(matched, matchEnd), pos, backoff);
          }
        }
      }
      // Step the DFA until it may call the start accelerator again. Making that test the exit of
      // this inner loop keeps the accelerator path out of the hot per-character loop.
      int stepLimit =
          innerProbeState == INNER_PROBE_WAITING
              ? (int) Math.min(Integer.MAX_VALUE, innerProbeResumePos)
              : Integer.MAX_VALUE;
      do {
        if (s.accelerator != null
            && (stateSkipLimit - pos >= 16)
            && (!s.isStartState || anchored)) {
          int nextPos = findStateEscape(s.accelerator, text, pos, stateSkipLimit);
          if (nextPos == -1) {
            pos = stateSkipLimit;
          } else if (nextPos > pos) {
            pos = nextPos;
            if (pos > textLen) {
              break generalLoop;
            }
          }
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordGeneralForwardDfaStep();
        }
        int cp;
        int nextPos;
        int cls;
        if (pos < textLen) {
          int singleUnitCodePoint = singleUnitCodePointAt(stringText, text, pos);
          if (singleUnitCodePoint >= 0) {
            cp = singleUnitCodePoint;
            nextPos = pos + 1;
            cls =
                singleUnitCodePoint < lowClassMap.length
                    ? lowClassMap[singleUnitCodePoint]
                    : classOf(singleUnitCodePoint);
          } else {
            long decoded = decodeForward(stringText, text, pos);
            cp = InputScanner.codePoint(decoded);
            nextPos = InputScanner.position(decoded);
            cls = classOf(cp);
          }
        } else {
          cp = -1;
          nextPos = textLen + 1;
          cls = numClasses - 1;
        }

        // Compute the next state, using the transition cache when safe.
        // Transitions where the destination position has text-length-dependent emptyFlags
        // (END_TEXT, DOLLAR_END) must bypass the cache to preserve the invariant that
        // cached transitions are position-independent. The end-of-text sentinel (cp < 0)
        // is always safe to cache because it always means "at text end".
        int effectiveNextPos = Math.min(nextPos, textLen);
        State ns;
        if ((hasSurrogateWordContext(cp) && !text.isCodePointBoundary(pos))
            || transitionDependsOnPosition(cp, effectiveNextPos, posDepThreshold)) {
          ns = computeNextOrReset(s, cp, text, effectiveNextPos, pos);
          if (ns == null) {
            return completeForwardSearch(null, pos, backoff); // budget exceeded
          }
        } else {
          ns = s.next[cls];
          if (ns == null) {
            long step =
                transitionOrScanForward(
                    s, cls, cp, text, stringText, pos, nextPos, posDepThreshold, canAccelerate);
            if (step < 0) {
              return completeForwardSearch(null, pos, backoff); // budget exceeded
            }
            nextPos = (int) (step >>> 32);
            ns = this.statesById[(int) step];
          }
        }

        s = ns;

        if (s == deadState) {
          break generalLoop;
        }

        if (s.isMatch()) {
          // FLAG_MATCH_BEFORE indicates a deferred assertion (\b, multiline $) fired before
          // consuming the current character and reached MATCH. Try the before-consume position
          // first (it's at an earlier position, preserving leftmost-first semantics).
          if ((s.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE) {
            int endPos = pos;
            if (isRequiredEndMatch(endPos, needEndMatch, textLen, trailingTermStart)) {
              matched = true;
              matchEnd = endPos;
              if (!longest && canStopAtFirstMatch(s, text, endPos, needEndMatch)) {
                return completeForwardSearch(new SearchResult(true, matchEnd), pos, backoff);
              }
            }
          }
          // Try the after-consume position: either no before-consume match exists, or it was
          // rejected (e.g., needEndMatch but pos != textLen) and an after-consume match also
          // exists (FLAG_MATCH_AFTER_DEFERRED).
          if ((s.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) != FLAG_MATCH_BEFORE) {
            int endPos = Math.min(nextPos, textLen);
            if (isRequiredEndMatch(endPos, needEndMatch, textLen, trailingTermStart)) {
              matched = true;
              matchEnd = endPos;
              if (!longest && canStopAtFirstMatch(s, text, endPos, needEndMatch)) {
                return completeForwardSearch(new SearchResult(true, matchEnd), pos, backoff);
              }
            }
          }
        }

        if (pos >= textLen) {
          break generalLoop;
        }
        pos = nextPos;
      } while (pos < stepLimit
          && (!s.isStartState
              || (pos < accelerationResumePos && innerProbeState != INNER_PROBE_READY)));
    }

    return completeForwardSearch(new SearchResult(matched, matchEnd), pos, backoff);
  }

  // ---------------------------------------------------------------------------
  // Reverse search
  // ---------------------------------------------------------------------------

  /**
   * Reverse DFA search: scans backward through text from {@code endPos} to find match start. Used
   * with a reversed program to find where the leftmost match begins after the forward DFA has
   * determined where it ends.
   *
   * <p>This enables a critical optimization: instead of running the expensive NFA/BitState engine
   * on the entire remaining text, we can narrow the search to just {@code [matchStart, matchEnd]}.
   *
   * @param text the full input text
   * @param endPos the position to start scanning backward from (exclusive upper bound of the match)
   * @param startLimit the earliest position to scan back to (inclusive), typically 0 or the
   *     prefix-acceleration start
   * @param anchored if true, the reverse match must start at {@code endPos} (meaning the forward
   *     match ends exactly there)
   * @param longest if true, find the longest reverse match (earliest start position)
   * @return search result where {@code pos} is the match start position, or {@code null} if the DFA
   *     exceeded its state budget
   */
  SearchResult doSearchReverse(
      String text, int endPos, int startLimit, boolean anchored, boolean longest) {
    return doSearchReverse(new StringInputScanner(text), endPos, startLimit, anchored, longest);
  }

  SearchResult doSearchReverse(
      InputScanner text, int endPos, int startLimit, boolean anchored, boolean longest) {
    return doSearchReverse(text, endPos, startLimit, anchored, longest, Integer.MAX_VALUE);
  }

  /**
   * Reverse search with a speculative input-unit limit. A live frontier at the cutoff is
   * inconclusive, even if it contains a match: an earlier start may exist outside the window. The
   * cutoff never substitutes for {@code startLimit} in assertion context. Decoding may finish one
   * code point across the cutoff, and assertions retain their normal adjacent context.
   */
  @MaxBytecodeSize(
      value = 1710,
      reason =
          "Loop root: the reverse DFA search loop, compiled on its own. Its compiled layout is"
              + " tuned, so this cap leaves about 3% of headroom. A/B reverse and end-anchored find"
              + " rows, with clean and polluted profiles, before raising this.")
  SearchResult doSearchReverse(
      InputScanner text,
      int endPos,
      int startLimit,
      boolean anchored,
      boolean longest,
      int maxInputUnits) {
    int scanLimit = Math.max(startLimit, endPos - maxInputUnits);
    if (hasGraphemeSemantics) {
      graphemeContext = GraphemeSupport.Context.create(text, true);
    }
    beginSearch(endPos);
    int pos = endPos;
    String stringText =
        text instanceof StringInputScanner stringScanner ? stringScanner.text() : null;
    // The reversed program's "start of text" corresponds to endPos (the right edge of the match
    // region), and its "end of text" corresponds to startLimit (the left edge). We scan from
    // endPos backward to startLimit, feeding characters in reverse order.
    boolean needEndMatch = prog.anchorEnd();

    // Position-dependent threshold: same invariant as doSearch — bypass the transition cache
    // for positions where text-length-dependent emptyFlags (END_TEXT, DOLLAR_END) are active.
    int posDepThreshold = positionDependentThreshold(text);

    // Compute empty flags at the reverse start position (= endPos in the original text).
    State s = searchStartState(text, endPos, anchored, true);
    if (s == null) {
      return completeSearch(null, pos);
    }

    boolean matched = false;
    int matchStart = -1;
    boolean ambiguous = false;

    // Check if start state is already a match (e.g., empty pattern).
    if (s.isMatch()) {
      if (canSkipRemainingPrefix(s, text, startLimit, longest)) {
        return completeSearch(new SearchResult(true, startLimit, ambiguous), pos);
      }
      if (!needEndMatch || endPos == startLimit) {
        matched = true;
        matchStart = endPos;
        if (!longest && !needEndMatch) {
          return completeSearch(new SearchResult(true, matchStart), pos);
        }
      }
    }

    if (s == deadState) {
      return completeSearch(new SearchResult(matched, matchStart), pos);
    }

    State[] statesById = this.statesById;
    int[] lowClassMap = this.lowClassMap;
    // Fast path: scan backward through code points below LOW_LIMIT
    while (pos > scanLimit) {
      if (pos <= posDepThreshold) {
        if ((longest || needEndMatch) && s.isMatch()) {
          CachedReverseScan cursor =
              scanCachedReverseMatches(
                  text,
                  stringText,
                  pos,
                  scanLimit,
                  s.id * numClasses,
                  maxInputUnits,
                  startLimit,
                  longest,
                  matchStart,
                  ambiguous);
          pos = cursor.pos();
          matchStart = cursor.matchStart();
          matched = matchStart >= 0;
          ambiguous = cursor.ambiguous();
          if (cursor.prefixProved()) {
            return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
          }
          s = statesById[stateId(cursor.stateOffset())];
        } else {
          long cursor =
              scanCachedReverseLow(
                  text, stringText, pos, scanLimit, s.id * numClasses, maxInputUnits);
          pos = (int) (cursor >>> 32);
          s = statesById[stateId((int) cursor)];
        }
      }

      if (pos <= scanLimit) {
        break;
      }
      if (hasPositionDependentTransitions && pos - 1 >= posDepThreshold) {
        break; // fall back to general loop for position-dependent context
      }

      int ch = lowAt(stringText, text, pos - 1);
      if (ch < 0) {
        break; // fall back
      }
      if (WorkCounterConfig.ENABLED) {
        if (maxInputUnits != Integer.MAX_VALUE) {
          WorkCounter.record();
        } else {
          WorkCounter.recordReverseDfaStep();
        }
      }
      int cls = lowClassMap[ch];
      State ns = s.next[cls];
      if (ns == null) {
        int effectivePrevPos = pos - 1;
        ns = transitionOrReset(s, cls, ch, text, effectivePrevPos, pos);
        if (ns == null) {
          return completeSearch(null, pos); // budget exceeded
        }
        statesById = this.statesById;
      }
      s = ns;
      if (s == deadState) {
        break;
      }
      if (s.isMatch()) {
        if ((s.flags & FLAG_MATCH_BEFORE) != 0) {
          if (pos >= startLimit && (!needEndMatch || pos == startLimit)) {
            boolean alreadyMatched = matched;
            matched = true;
            matchStart = longest && alreadyMatched ? Math.min(matchStart, pos) : pos;
            ambiguous |= (s.flags & FLAG_MATCH_AFTER_DEFERRED) != 0;
            if (!longest && !needEndMatch) {
              return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
            }
          }
        }
        boolean hasOnlyBeforeMatch =
            (s.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE;
        int prevPos = pos - 1;
        if (!hasOnlyBeforeMatch) {
          if (prevPos >= startLimit && (!needEndMatch || prevPos == startLimit)) {
            boolean alreadyMatched = matched;
            matched = true;
            matchStart = longest && alreadyMatched ? Math.min(matchStart, prevPos) : prevPos;
            ambiguous |= (s.flags & FLAG_MATCH_AFTER_DEFERRED) != 0;
            if (!longest && !needEndMatch) {
              return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
            }
          }
        }
        if (canSkipRemainingPrefix(s, text, startLimit, longest)) {
          return completeSearch(new SearchResult(true, startLimit, ambiguous), pos - 1);
        }
      }
      pos--;
    }

    if (s == deadState) {
      return completeSearch(new SearchResult(matched, matchStart, ambiguous), pos);
    }

    // General reverse loop
    while (pos >= startLimit) {
      if (pos <= scanLimit && pos > startLimit) {
        return completeSearch(new SearchResult(matched, matchStart, ambiguous, true), pos);
      }
      if (WorkCounterConfig.ENABLED) {
        if (maxInputUnits != Integer.MAX_VALUE) {
          WorkCounter.record();
        } else {
          WorkCounter.recordReverseDfaStep();
        }
      }
      int cp;
      int prevPos;
      int cls;
      if (pos > 0) {
        // Read the code point just before pos (scanning backward).
        int singleUnitCodePoint = singleUnitCodePointBefore(stringText, text, pos);
        if (singleUnitCodePoint >= 0) {
          cp = singleUnitCodePoint;
          prevPos = pos - 1;
          cls =
              singleUnitCodePoint < lowClassMap.length
                  ? lowClassMap[singleUnitCodePoint]
                  : classOf(singleUnitCodePoint);
        } else {
          long decoded = decodeBackward(stringText, text, pos);
          cp = InputScanner.codePoint(decoded);
          prevPos = InputScanner.position(decoded);
          if (pos > startLimit && prevPos < startLimit) {
            // Starting inside an encoded character leaves a lone UTF-16 low surrogate or UTF-8
            // continuation bytes. Forward decoding consumes each remaining unit separately, so
            // reverse decoding must do the same. At pos == startLimit, preserve the preceding
            // code point instead: it supplies context for leading assertions.
            prevPos = pos - 1;
            cp = text.codePointAt(prevPos);
          }
          cls = classOf(cp);
        }
      } else {
        // Reached the start limit — present end-of-text to the reversed DFA.
        cp = -1;
        prevPos = startLimit - 1;
        cls = numClasses - 1;
      }

      // Bypass cache for position-dependent transitions (same invariant as doSearch). A code point
      // that only supplies context before startLimit still ends its transition at its own start:
      // the transition is cached, so its destination must not depend on startLimit. On empty
      // input, the cp < 0 sentinel at pos == 0 omits BEGIN_LINE (reversed END_LINE), so bypass the
      // cache to avoid poisoning the shared sentinel slot.
      int effectivePrevPos = cp < 0 ? startLimit : prevPos;
      State ns;
      if ((hasSurrogateWordContext(cp)
              && !(text.isCodePointBoundary(pos) && text.isCodePointBoundary(effectivePrevPos)))
          || transitionDependsOnPosition(cp, effectivePrevPos, posDepThreshold)
          || (cp < 0 && hasPositionDependentTransitions && text.length() == 0)) {
        ns = computeNextOrReset(s, cp, text, effectivePrevPos, pos);
        if (ns == null) {
          return completeSearch(null, pos); // budget exceeded
        }
      } else {
        ns = s.next[cls];
        if (ns == null) {
          ns = transitionOrReset(s, cls, cp, text, effectivePrevPos, pos);
          if (ns == null) {
            return completeSearch(null, pos); // budget exceeded
          }
        }
      }
      s = ns;

      if (s == deadState) {
        break;
      }

      if (s.isMatch()) {
        if ((s.flags & FLAG_MATCH_BEFORE) != 0) {
          if (pos >= startLimit && (!needEndMatch || pos == startLimit)) {
            boolean alreadyMatched = matched;
            matched = true;
            matchStart = longest && alreadyMatched ? Math.min(matchStart, pos) : pos;
            ambiguous |= (s.flags & FLAG_MATCH_AFTER_DEFERRED) != 0;
            if (!longest && !needEndMatch) {
              return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
            }
          }
        }
        boolean hasOnlyBeforeMatch =
            (s.flags & (FLAG_MATCH_BEFORE | FLAG_MATCH_AFTER_DEFERRED)) == FLAG_MATCH_BEFORE;
        if (!hasOnlyBeforeMatch) {
          if (prevPos >= startLimit && (!needEndMatch || prevPos == startLimit)) {
            boolean alreadyMatched = matched;
            matched = true;
            matchStart = longest && alreadyMatched ? Math.min(matchStart, prevPos) : prevPos;
            ambiguous |= (s.flags & FLAG_MATCH_AFTER_DEFERRED) != 0;
            if (!longest && !needEndMatch) {
              return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
            }
          } else if (pos == startLimit && (s.flags & FLAG_MATCH_BEFORE_SHADOWED) != 0) {
            // The after-consume match starts left of startLimit, but the deferred match still
            // starts at startLimit, with the preceding character as its assertion context.
            boolean alreadyMatched = matched;
            matched = true;
            matchStart = longest && alreadyMatched ? Math.min(matchStart, pos) : pos;
            if (!longest && !needEndMatch) {
              return completeSearch(new SearchResult(true, matchStart, ambiguous), pos);
            }
          }
        }
        // A character before the search floor can supply assertion context, but a frontier
        // that consumed it cannot prove a match at the floor.
        if (prevPos >= startLimit && canSkipRemainingPrefix(s, text, startLimit, longest)) {
          return completeSearch(new SearchResult(true, startLimit, ambiguous), prevPos);
        }
      }

      if (pos <= startLimit) {
        break;
      }
      pos = prevPos;
    }
    return completeSearch(new SearchResult(matched, matchStart, ambiguous), pos);
  }

  // ---------------------------------------------------------------------------
  // Multi-match search (for PatternSet)
  // ---------------------------------------------------------------------------

  /**
   * Multi-match DFA search loop. Processes the entire text and collects all match IDs (from {@link
   * Inst#arg}) of MATCH instructions reached along the way, sorted in ascending order.
   *
   * <p>Unlike {@link #doSearch}, this method does not stop at the first match. This is used by
   * {@link PatternSet} to determine which patterns matched.
   *
   * @param text the input text
   * @param anchored whether to anchor the search at the start
   * @return multi-match result with sorted unique match IDs, or {@code null} if the DFA exceeded
   *     its state budget
   */
  ManyMatchResult doSearchMany(String text, boolean anchored) {
    return doSearchMany(new StringInputScanner(text), anchored);
  }

  @MaxBytecodeSize(
      value = 950,
      reason = "Loop root: the PatternSet DFA search loop, compiled on its own.")
  ManyMatchResult doSearchMany(InputScanner text, boolean anchored) {
    if (hasGraphemeSemantics) {
      graphemeContext = GraphemeSupport.Context.create(text, true);
    }
    beginSearch(0);
    int pos = 0;
    int textLen = text.length();
    boolean needEndMatch = prog.anchorEnd();
    boolean dollarEnd = prog.dollarAnchorEnd();
    int trailingTermStart = dollarEnd ? trailingLineStart(text) : textLen;

    // Position-dependent threshold: same invariant as doSearch.
    int posDepThreshold = positionDependentThreshold(text);

    State s = searchStartState(text, 0, anchored, false);
    if (s == null) {
      return completeSearch(null, pos);
    }

    // Lazily allocate a bitset to track which match IDs have been seen.
    BitSet seen = null;

    // Check if start state is already a match.
    if (s.isMatch()) {
      if (!needEndMatch
          || textLen == 0
          || (trailingTermStart < textLen && trailingTermStart == 0)) {
        seen = collectMatchIds(s.insts, seen);
      }
    }

    if (s != deadState) {
      int[] transitions = this.transitions;
      State[] statesById = this.statesById;
      int[] lowClassMap = this.lowClassMap;
      // Fast path: scan forward through code points below LOW_LIMIT
      int sId = s.id * numClasses;
      while (pos < textLen) {
        if (hasPositionDependentTransitions && pos + 1 >= posDepThreshold) {
          break; // fall back to general loop for position-dependent context
        }
        int ch = text.lowAt(pos);
        if (ch < 0) {
          break; // fall back
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordForwardDfaStep();
        }
        int cls = lowClassMap[ch];
        int nsId = transitions[sId + cls];
        if (nsId == 0) {
          s = statesById[stateId(sId)];
          State ns = s.next[cls];
          if (ns == null) {
            int effectiveNextPos = pos + 1;
            ns = computeNext(s, ch, text, effectiveNextPos, pos);
            if (ns == null) {
              // This loop is the only one that carries a state offset across iterations, and a
              // reset renumbers every state, so re-derive sId from the re-created state.
              if (!resetCache(pos)) {
                return completeSearch(null, pos); // budget exceeded
              }
              s = recreateAfterReset(s);
              if (s == null) {
                budgetExhausted();
                return completeSearch(null, pos); // budget exceeded
              }
              sId = s.id * numClasses;
              ns = computeNext(s, ch, text, effectiveNextPos, pos);
              if (ns == null) {
                budgetExhausted();
                return completeSearch(null, pos); // budget exceeded
              }
            }
            addTransition(s, cls, ns);
            transitions = this.transitions;
            statesById = this.statesById;
            nsId = transitions[sId + cls];
          }
        }
        int realNsId;
        if (nsId < 0) {
          if (nsId == DEAD_TAG) {
            sId = 0;
            break;
          }
          realNsId = -nsId;
          State ns = statesById[stateId(realNsId)];
          seen =
              collectManyStateMatches(
                  ns, seen, pos, pos + 1, needEndMatch, textLen, trailingTermStart);
        } else {
          realNsId = nsId;
        }
        sId = realNsId;
        pos++;
      }
      s = statesById[stateId(sId)];

      // General loop
      while (s != deadState && pos <= textLen) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.recordForwardDfaStep();
        }
        int cp;
        int nextPos;
        int cls;
        if (pos < textLen) {
          int singleUnitCodePoint = text.singleUnitCodePointAt(pos);
          if (singleUnitCodePoint >= 0) {
            cp = singleUnitCodePoint;
            nextPos = pos + 1;
            cls =
                singleUnitCodePoint < lowClassMap.length
                    ? lowClassMap[singleUnitCodePoint]
                    : classOf(singleUnitCodePoint);
          } else {
            long decoded = text.decodeForward(pos);
            cp = InputScanner.codePoint(decoded);
            nextPos = InputScanner.position(decoded);
            cls = classOf(cp);
          }
        } else {
          cp = -1;
          nextPos = textLen + 1;
          cls = numClasses - 1;
        }

        // Bypass cache for position-dependent transitions (same invariant as doSearch).
        int effectiveNextPos = Math.min(nextPos, textLen);
        State ns;
        if ((hasSurrogateWordContext(cp) && !text.isCodePointBoundary(pos))
            || transitionDependsOnPosition(cp, effectiveNextPos, posDepThreshold)) {
          ns = computeNextOrReset(s, cp, text, effectiveNextPos, pos);
          if (ns == null) {
            return completeSearch(null, pos); // budget exceeded
          }
        } else {
          ns = s.next[cls];
          if (ns == null) {
            ns = transitionOrReset(s, cls, cp, text, effectiveNextPos, pos);
            if (ns == null) {
              return completeSearch(null, pos); // budget exceeded
            }
          }
        }
        s = ns;

        if (s == deadState) {
          break;
        }

        if (s.isMatch()) {
          seen =
              collectManyStateMatches(
                  s, seen, pos, effectiveNextPos, needEndMatch, textLen, trailingTermStart);
        }

        if (pos >= textLen) {
          break;
        }
        pos = nextPos;
      }
    }

    if (seen == null || seen.isEmpty()) {
      return completeSearch(ManyMatchResult.NO_MATCH, pos);
    }
    return completeSearch(new ManyMatchResult(true, matchIds(seen)), pos);
  }

  private BitSet collectManyStateMatches(
      State state,
      BitSet seen,
      int before,
      int after,
      boolean needEndMatch,
      int textLen,
      int trailingTermStart) {
    // The instruction frontier refers to the destination position. Matches from deferred
    // assertions refer to the position before this transition.
    if (!needEndMatch || after == textLen || after == trailingTermStart) {
      seen = collectMatchIds(state.insts, seen);
    }
    if (state.wordBoundaryMatchIds != null
        && (!needEndMatch || before == textLen || before == trailingTermStart)) {
      seen = recordMatchIds(state.wordBoundaryMatchIds, seen);
    }
    return seen;
  }

  private static int[] matchIds(BitSet seen) {
    int[] ids = new int[seen.cardinality()];
    int idx = 0;
    for (int id = seen.nextSetBit(0); id >= 0; id = seen.nextSetBit(id + 1)) {
      ids[idx++] = id;
    }
    return ids;
  }

  private boolean isMatchPrimary(int[] expanded) {
    int firstMatch = -1;
    int firstActive = -1;
    for (int i = 0; i < expanded.length; i++) {
      int op = prog.opCode(expanded[i]);
      if (op == InstOp.OP_MATCH) {
        if (firstMatch == -1) {
          firstMatch = i;
        }
      } else if (op == InstOp.OP_CHAR_RANGE || op == InstOp.OP_CHAR_CLASS) {
        if (firstActive == -1) {
          firstActive = i;
        }
      }
    }
    if (firstMatch == -1) {
      return false;
    }
    if (firstActive == -1) {
      return true;
    }
    return firstMatch < firstActive;
  }

  private boolean canStopAtFirstMatch(State s, InputScanner text, int pos, boolean needEndMatch) {
    if (!needEndMatch) {
      return s.isHighestPriorityMatch;
    }
    if (anyMatch) {
      return true;
    }
    int cp = codePointAt(text, pos);
    for (int id : s.insts) {
      switch (prog.opCode(id)) {
        case InstOp.OP_MATCH -> {
          return true;
        }
        case InstOp.OP_CHAR_RANGE -> {
          if (cp >= 0 && prog.matchesChar(id, cp)) {
            return false;
          }
        }
        case InstOp.OP_CHAR_CLASS -> {
          if (cp >= 0 && prog.matchesCharClass(id, cp)) {
            return false;
          }
        }
        default -> {}
      }
    }
    return false;
  }

  // Reads one input position. A StringInputScanner's text is read directly; other scanners go
  // through the interface. Callers pass stringText == ((StringInputScanner) text).text() when
  // text is a StringInputScanner, and null otherwise. The interface call below then never sees
  // StringInputScanner and stays inlineable even after all three scanners have run (see
  // OnePass.search). Watch C2's DesiredMethodLimit (8000 B) in doSearchInternal when editing
  // these helpers or their callees: under UTF-8 pollution, bimorphic inlining of
  // Utf8InputScanner.decodeForward brings doSearchInternal to ~5.8 KB of inlined bytecode.
  @MaxBytecodeSize(
      value = 35,
      reason =
          "per-character Dfa read; must stay within -XX:MaxInlineSize so C2 inlines it at hot and"
              + " cold sites without exposing StringInputScanner to invokeinterface")
  private static int lowAt(String stringText, InputScanner text, int pos) {
    return stringText != null ? StringInputScanner.lowAt(stringText, pos) : text.lowAt(pos);
  }

  @MaxBytecodeSize(
      value = 35,
      reason =
          "per-character Dfa read; must stay within -XX:MaxInlineSize so C2 inlines it at hot and"
              + " cold sites without exposing StringInputScanner to invokeinterface")
  private static int singleUnitCodePointAt(String stringText, InputScanner text, int pos) {
    return stringText != null
        ? StringInputScanner.singleUnitCodePointAt(stringText, pos)
        : text.singleUnitCodePointAt(pos);
  }

  @MaxBytecodeSize(
      value = 35,
      reason =
          "per-character Dfa read; must stay within -XX:MaxInlineSize so C2 inlines it at hot and"
              + " cold sites without exposing StringInputScanner to invokeinterface")
  private static int singleUnitCodePointBefore(String stringText, InputScanner text, int pos) {
    return stringText != null
        ? StringInputScanner.singleUnitCodePointBefore(stringText, pos)
        : text.singleUnitCodePointBefore(pos);
  }

  @MaxBytecodeSize(
      value = 35,
      reason =
          "per-character Dfa read; must stay within -XX:MaxInlineSize without pushing"
              + " doSearchInternal past -XX:DesiredMethodLimit (8000 B; ~5.8 KB inlined under"
              + " UTF-8 pollution)")
  private static long decodeForward(String stringText, InputScanner text, int pos) {
    return stringText != null
        ? StringInputScanner.decodeForward(stringText, pos)
        : text.decodeForward(pos);
  }

  @MaxBytecodeSize(
      value = 35,
      reason =
          "per-character Dfa read; must stay within -XX:MaxInlineSize so C2 inlines it at hot and"
              + " cold sites without exposing StringInputScanner to invokeinterface")
  private static long decodeBackward(String stringText, InputScanner text, int pos) {
    return stringText != null
        ? StringInputScanner.decodeBackward(stringText, pos)
        : text.decodeBackward(pos);
  }

  private static int codePointAt(InputScanner text, int pos) {
    if (pos >= text.length()) {
      return -1;
    }
    return text.codePointAt(pos);
  }

  private static boolean isRequiredEndMatch(
      int pos, boolean needEndMatch, int textLen, int trailingTermStart) {
    return !needEndMatch
        || pos == textLen
        || (trailingTermStart < textLen && pos == trailingTermStart);
  }

  private Dfa() {
    throw new AssertionError("non-instantiable");
  }
}

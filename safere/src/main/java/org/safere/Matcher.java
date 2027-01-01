// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.util.Objects.requireNonNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * An engine that performs match operations on a {@linkplain CharSequence character sequence} by
 * interpreting a {@link Pattern}. This class is a drop-in replacement for {@link
 * java.util.regex.Matcher} backed by a linear-time matching engine.
 *
 * <p>Matching uses a two-phase engine cascade: the DFA quickly determines whether a match exists
 * (and where it ends), then the NFA extracts capture group positions. If the DFA exceeds its state
 * budget, the NFA handles the entire search.
 *
 * <p>A matcher is created from a pattern by invoking the pattern's {@link Pattern#matcher matcher}
 * method. Once created, a matcher can be used to perform three different kinds of match operations:
 *
 * <ul>
 *   <li>The {@link #matches matches} method attempts to match the entire input sequence against the
 *       pattern.
 *   <li>The {@link #lookingAt lookingAt} method attempts to match the input sequence, starting at
 *       the beginning, against the pattern.
 *   <li>The {@link #find find} method scans the input sequence looking for the next subsequence
 *       that matches the pattern.
 * </ul>
 */
public final class Matcher implements MatchResult {

  private enum ResultStatus {
    RESET_NO_ATTEMPT,
    MATCHED,
    FAILED
  }

  /** Maximum text length for anchored OnePass when inner captures are not required. */
  static final int ONEPASS_TEXT_LIMIT_NO_CAPTURES = 256;

  /** Maximum text length for anchored OnePass when inner captures are required. */
  static final int ONEPASS_TEXT_LIMIT_WITH_CAPTURES = 65536;

  /**
   * Returns the maximum input text length eligible for anchored OnePass execution based on whether
   * inner capture extraction is required.
   *
   * <ul>
   *   <li><b>No inner captures (&lt;= 256 bytes)</b>: For short strings, OnePass avoids the lazy
   *       DFA initialization overhead (~50-80 ns). For larger texts without captures (including
   *       literal/group-0 replacements or boolean-only matching on patterns without groups),
   *       Forward DFA's direct transition table loop and SIMD vector acceleration are 3x-10x+
   *       faster.
   *   <li><b>With inner captures (&lt;= 65536 bytes)</b>: OnePass extracts capture group boundaries
   *       in a single linear pass, outperforming the multi-pass DFA + BitState/NFA submatch
   *       extraction sandwich (2x-28x speedup) and avoiding the Java NFA heap allocation cliff at
   *       &gt;= 16 KB.
   * </ul>
   *
   * <p><b>Tradeoff Note (pattern.matcher(input).matches() -&gt; group()):</b> In Java's stateful
   * Matcher API, matches() is called before the engine knows whether the caller will subsequently
   * call group(i). If a pattern contains capturing groups (prog.numCaptures() &gt; 0), defaulting
   * to the 64 KB limit ensures one-shot matchers (e.g. pattern.matcher(input).matches() -&gt;
   * group(1)) record captures in a single pass without paying the severe (2.6x) multi-pass fallback
   * submatch penalty on 256 B - 64 KB inputs.
   */
  static int onePassTextLimit(boolean requiresInnerCaptures) {
    return requiresInnerCaptures
        ? ONEPASS_TEXT_LIMIT_WITH_CAPTURES
        : ONEPASS_TEXT_LIMIT_NO_CAPTURES;
  }

  /**
   * Returns the OnePass text limit for standard Matcher operations based on whether the pattern
   * declares capturing groups.
   */
  int onePassTextLimit() {
    return onePassTextLimit(parentPattern.numGroups() > 0);
  }

  /**
   * Maximum number of submatches (including group 0) for lazy fallback capture extraction.
   * Deferring captures saves work for find-all loops that only need group 0, but the first inner
   * group access has to rerun the submatch engine. Keep the optimization to small-capture patterns
   * so capture-heavy parsers do not pay that startup penalty.
   */
  private static final int MAX_LAZY_FALLBACK_SUBMATCHES = 3;

  /**
   * Maximum input length for adapting match operations to observed inner-capture demand. On small
   * inputs BitState can produce the boolean result and all capture bounds in one bounded pass;
   * larger inputs retain the DFA's scanning advantage.
   */
  private static final int CAPTURE_DEMAND_TEXT_LIMIT = 512;

  private Pattern parentPattern;
  private CharSequence inputSequence;
  private String text;
  private InputScanner textScanner;
  // Lazily allocated cold state for region views, replacement, and repeated-find tail memoization.
  private MatcherAuxState aux;
  private int[] groups;
  private boolean hasMatch;
  private ResultStatus resultStatus = ResultStatus.RESET_NO_ATTEMPT;
  private int searchFrom;
  // Retained across failed attempts; unlike searchFrom, excludes empty-match advancement.
  private int previousMatchEnd;
  // Fixed for the whole attempt, including narrowed searches and capture extraction.
  private int operationPreviousMatchEnd;
  private boolean transparentBounds;
  private boolean anchoringBounds = true;
  private int regionStart;
  private int regionEnd;
  private boolean fullTextRegionContext;
  private boolean findExhaustedAfterTerminalEmptyMatch;
  private int modCount;
  private DiagnosticOperation diagnosticOperation;
  private boolean diagnosticCaptureSearch;

  private record DiagnosticOperation(
      SafeReMatchDiagnostics listener,
      MatchOperation operation,
      DiagnosticAccumulator accumulator) {}

  private DiagnosticOperation beginDiagnostics(MatchOperation operation) {
    if (diagnosticOperation != null) {
      return null;
    }
    SafeReMatchDiagnostics listener = Pattern.diagnostics();
    if (!SafeReMatchDiagnostics.isEnabled(listener)) {
      return null;
    }
    DiagnosticOperation started =
        new DiagnosticOperation(listener, operation, new DiagnosticAccumulator());
    diagnosticOperation = started;
    return started;
  }

  private void abortDiagnostics(DiagnosticOperation operation) {
    if (operation != null) {
      diagnosticOperation = null;
    }
  }

  private void completeDiagnostics(DiagnosticOperation operation, int matchCount) {
    if (operation == null) {
      return;
    }
    DiagnosticAccumulator accumulator = operation.accumulator();
    accumulator.matchCount(matchCount);
    MatchOutcome outcome = matchCount == 0 ? MatchOutcome.NO_MATCH : MatchOutcome.MATCH;
    CaptureMode captureMode;
    if (matchCount == 0 || parentPattern.numGroups() == 0) {
      captureMode = CaptureMode.NONE;
    } else {
      captureMode = accumulator.captured() ? CaptureMode.EAGER : CaptureMode.DEFERRED;
    }
    OperationDiagnostics event =
        accumulator.toEvent(
            parentPattern.descriptor(),
            operation.operation(),
            outcome,
            captureMode,
            getTextLength());
    diagnosticOperation = null;
    accumulator.reportIntentionalDivergences(operation.listener());
    operation.listener().onOperationCompleted(event);
  }

  /**
   * Returns the active diagnostic accumulator, or {@code null} when diagnostics are disabled. Hot
   * inlinable {@code diagnostic*} helpers check {@link #diagnosticOperation} directly instead of
   * calling this method so that an unloaded {@link DiagnosticAccumulator} return type cannot block
   * C2 from inlining them when diagnostics are disabled.
   */
  private DiagnosticAccumulator diagnosticsAccumulator() {
    return diagnosticOperation == null ? null : diagnosticOperation.accumulator();
  }

  private void diagnosticIntentionalDivergence(IntentionalDivergence divergence) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().intentionalDivergence(divergence);
    }
  }

  private void diagnosticBoundary(MatchStrategy strategy) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().boundary(strategy);
    }
  }

  private void diagnosticExact(MatchStrategy strategy, boolean resolvedCaptures) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      DiagnosticAccumulator accumulator = activeDiagnostics.accumulator();
      if (diagnosticCaptureSearch) {
        accumulator.capture(strategy);
      } else {
        accumulator.boundary(strategy);
        if (resolvedCaptures) {
          accumulator.capture(strategy);
        }
      }
    }
  }

  private void diagnosticCapture(MatchStrategy strategy) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().capture(strategy);
    }
  }

  private void diagnosticParticipation(MatchStrategy strategy, StrategyRole role) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().participate(strategy, role);
    }
  }

  private void diagnosticDecision(
      MatchStrategy strategy, StrategyDisposition disposition, StrategyReason reason) {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().decision(strategy, disposition, reason);
    }
  }

  private boolean rejectWithDiagnostics(
      RejectPrefilter rejectPrefilter,
      String text,
      InputScanner scanner,
      int searchFrom,
      EnginePathOptions options) {
    return reportRejection(rejectPrefilter.rejectionStrategy(text, scanner, searchFrom, options));
  }

  private boolean reportRejection(MatchStrategy rejectionStrategy) {
    if (rejectionStrategy == null) {
      return false;
    }
    diagnosticParticipation(rejectionStrategy, StrategyRole.REJECT_PREFILTER);
    diagnosticBoundary(rejectionStrategy);
    return true;
  }

  private Dfa.SearchResult searchForwardDfa(
      Dfa dfa, InputScanner scanner, boolean anchored, boolean longest) {
    return searchForwardDfa(dfa, scanner, 0, anchored, longest);
  }

  private Dfa.SearchResult searchForwardDfa(
      Dfa dfa, InputScanner scanner, int startPos, boolean anchored, boolean longest) {
    return searchForwardDfa(dfa, scanner, startPos, anchored, longest, false);
  }

  private Dfa.SearchResult searchForwardDfa(
      Dfa dfa,
      InputScanner scanner,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean startPositionPreselected) {
    Dfa.SearchResult result =
        forwardDfaSearch(dfa, scanner, startPos, anchored, longest, startPositionPreselected);
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().incrementForwardDfaSearchCount();
      diagnosticDfaBudget(result);
    }
    return result;
  }

  /** Runs a forward DFA search that continues from, and updates, {@link #startBackoff}. */
  private Dfa.SearchResult forwardDfaSearch(
      Dfa dfa,
      InputScanner scanner,
      int startPos,
      boolean anchored,
      boolean longest,
      boolean startPositionPreselected) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.FWD);
    }
    Dfa.SearchResult result =
        dfa.doSearch(scanner, startPos, anchored, longest, startPositionPreselected, startBackoff);
    startBackoff = dfa.startBackoff();
    recordDfaFindScan(scanner, startPos, dfa.lastSearchStop(), dfa.nativeScanUnits());
    return result;
  }

  /**
   * Returns whether {@link #startBackoff} allows a matcher-level start-accelerator call at {@code
   * pos}.
   *
   * <p>An accelerator whose candidates are exact match starts is always allowed: even when it skips
   * nothing, its candidate spares the reverse DFA pass that would otherwise find the match start,
   * and the skip distance does not measure that saving.
   */
  private boolean startAccelerationAllowed(int pos, AcceleratorPolicy policy) {
    return policy.isExactMatchCandidate() || pos >= AdaptiveBackoff.resumePos(startBackoff);
  }

  /** Returns whether {@link #doFindCore} runs the start accelerator for {@code scanner}. */
  private boolean startSearchRuns(InputScanner scanner) {
    return !literalSetExpansionSkipped(searchFrom)
        && (text != null
            || scanner instanceof Utf8InputScanner
            || scanner instanceof StringRegionInputScanner);
  }

  /**
   * Like {@link #rejectFindFrom}, for the tail after a short input's first start candidate (see
   * {@link RejectPrefilter#canRejectTail}).
   */
  private boolean rejectTailFrom(
      RejectPrefilter rejectPrefilter,
      InputScanner scanner,
      int fromIndex,
      EnginePathOptions options) {
    return diagnosticsAccumulator() == null
        ? rejectPrefilter.canRejectTail(text, scanner, fromIndex, options)
        : reportRejection(rejectPrefilter.tailRejectionStrategy(text, scanner, fromIndex, options));
  }

  private boolean rejectFindFrom(
      RejectPrefilter rejectPrefilter,
      InputScanner scanner,
      int fromIndex,
      EnginePathOptions options) {
    return diagnosticsAccumulator() == null
        ? rejectPrefilter.canReject(text, scanner, fromIndex, options)
        : rejectWithDiagnostics(rejectPrefilter, text, scanner, fromIndex, options);
  }

  /** Consecutive no-skip literal-set searches that start a quarantine. */
  private static final int LITERAL_SET_DENSE_MISSES = 4;

  private static final int LITERAL_SET_INITIAL_WINDOW = 4096;
  private static final int LITERAL_SET_MAX_WINDOW = 1 << 16;

  private void resetLiteralSetFallback() {
    literalSetMisses = 0;
    literalSetResume = 0;
    literalSetWindow = LITERAL_SET_INITIAL_WINDOW;
  }

  /**
   * Returns whether a search from {@code pos} with a literal-set leading expansion skips the
   * expansion and starts at {@code pos}, because recent searches found their literal too close to
   * skip anything.
   */
  private boolean literalSetExpansionSkipped(int pos) {
    return pos < literalSetResume;
  }

  /** Records a literal-set expansion candidate for {@link #literalSetExpansionSkipped}. */
  private void noteLiteralSetCandidate(int pos, int candidate) {
    if (candidate != pos) {
      literalSetMisses = 0;
      literalSetWindow = LITERAL_SET_INITIAL_WINDOW;
    } else if (++literalSetMisses >= LITERAL_SET_DENSE_MISSES) {
      literalSetMisses = 0;
      literalSetResume = (int) Math.min(Integer.MAX_VALUE, (long) pos + literalSetWindow);
      literalSetWindow = Math.min(2 * literalSetWindow, LITERAL_SET_MAX_WINDOW);
    }
  }

  /**
   * Charges a matcher-level start-accelerator call from {@code pos} to {@link #startBackoff} when
   * its policy {@linkplain AcceleratorPolicy#chargesSkips charges skips}.
   */
  private void chargeStartAcceleration(
      int pos, int candidate, int textLen, AcceleratorPolicy policy) {
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordStartScan(candidate - pos);
    }
    if (policy.chargesSkips()) {
      startBackoff = AdaptiveBackoff.recordSkip(startBackoff, pos, candidate, textLen, policy);
    }
  }

  private Dfa.SearchResult searchReverseDfa(
      Dfa dfa,
      InputScanner scanner,
      int endPos,
      int startLimit,
      boolean anchored,
      boolean longest) {
    Dfa.SearchResult result = dfa.doSearchReverse(scanner, endPos, startLimit, anchored, longest);
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().incrementReverseDfaSearchCount();
      diagnosticDfaBudget(result);
    }
    return result;
  }

  private void diagnosticDfaBudget(Dfa.SearchResult result) {
    if (result == null) {
      diagnosticDecision(
          MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
    }
  }

  private void diagnosticIncrementMatchCount() {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    if (activeDiagnostics != null) {
      activeDiagnostics.accumulator().incrementMatchCount();
    }
  }

  private int diagnosticMatchCount() {
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    return activeDiagnostics == null ? 0 : activeDiagnostics.accumulator().matchCount();
  }

  /**
   * Cached BitState instance borrowed from the parent Pattern's thread-local cache, reused across
   * {@code find()} calls. Borrowed on first use, returned on final use within the Matcher's
   * lifetime.
   */
  private BitState cachedBitState;

  private boolean bitStateBorrowed;
  private int[] bitStateResult;

  // Retry after increasingly many eligible searches when bounded windows keep failing. The capped
  // delay allows recovery after a long-match prefix without paying for a window on every match.
  private static final int MAX_CONSECUTIVE_WINDOW_FAILURES = 2;
  private static final int INITIAL_WINDOW_RETRY_DELAY = 8;
  private static final int MAX_WINDOW_RETRY_DELAY = 256;
  private int consecutiveWindowFailures;
  private int windowRetryDelay;
  private int windowSearchesUntilRetry;
  private int[] onePassScratchCap;

  /** Cached Nfa instance borrowed from the parent Pattern's thread-local cache. */
  private Nfa cachedNfa;

  private boolean nfaBorrowed;

  /**
   * Whether all capture groups have been resolved. When the DFA sandwich determines match
   * boundaries (group 0), inner captures (groups 1+) are deferred until explicitly requested. This
   * avoids the expensive BitState/NFA submatch extraction in find-all loops that only check match
   * existence or read group 0.
   */
  private boolean capturesResolved = true;

  /** Returns whether inner captures are currently resolved without triggering lazy extraction. */
  boolean capturesResolved() {
    return capturesResolved;
  }

  private boolean groupZeroResolved = true;

  // Match bounds for deferred capture resolution. For a deferred find, these instead hold
  // the original search lower bound and an end hint for exact selection.
  private int deferredMatchStart;
  private int deferredMatchEnd;
  private boolean deferredEndMatch;

  // A flattened DFA proved existence for a nullable loop.
  private boolean deferredFind;

  // Reused matchers retain this signal across reset() and usePattern().
  private boolean findBoundsObserved;

  /**
   * Whether the current match has deferred captures inside an independent region view stored in
   * {@link MatcherAuxState#deferredRegionScanner}. Kept inline so {@link
   * #clearDeferredCaptureState()} touches no cold-state fields on zero-allocation paths.
   */
  private boolean deferredInRegion;

  /**
   * Cached DFA references to avoid repeated per-thread cache lookups in find-all loops. Populated
   * on first use and reused for subsequent calls within this Matcher's lifetime.
   */
  private Dfa cachedForwardFirstMatchDfa;

  /**
   * The parent pattern's per-thread cache, fetched on first use so later lookups by this Matcher
   * skip the owner check, {@link ThreadLocal} and {@link java.lang.ref.SoftReference} dereferences.
   */
  private Pattern.ThreadCache threadCache;

  private Dfa cachedForwardLongestMatchDfa;

  private Dfa cachedReverseDfa;
  private boolean reverseDfaLookedUp;
  private StartRegisterSearch cachedStartRegister;
  private boolean startRegisterLookedUp;

  /**
   * Start-acceleration backoff state carried across the searches of one sequence of {@code find()}
   * calls; see {@link AdaptiveBackoff}. Each forward DFA search reads it once on entry and writes
   * it once on exit, and the matcher-level accelerator calls in {@code doFindCore} and {@code
   * findNextMatchPacked} are charged to it too, so a sequence of {@code find()} calls over input
   * that defeats the accelerator pays the loss limit once rather than once per call. Cleared on
   * reset, region and pattern changes. The state only decides whether to call the accelerator, so a
   * stale value can cost time but never changes a result.
   */
  private long startBackoff;

  /**
   * Whether the preceding whole-pattern literal search in this matcher's sequence found a match
   * within {@link StringLiteralSearch#DENSE_GAP_THRESHOLD} characters. Cleared on reset, region,
   * and pattern changes. Only selects between direct-probe and anchored entry points, so a stale
   * value can affect throughput but never changes a match result.
   */
  private boolean literalDenseHint;

  /**
   * Dense-hit fallback for a wide leading expansion with a literal-set inner plan (see {@link
   * #literalSetExpansionSkipped}). When a few searches in a row find a literal so close that they
   * skip nothing, as on input with a hit on every line, the per-literal scans cost more than the
   * forward search they precede, so searches before {@link #literalSetResume} start at their search
   * start without them. Each quarantine doubles {@link #literalSetWindow}, and a search that skips
   * ahead resets it. Like {@link #startBackoff}, this only decides whether to call the accelerator
   * and is cleared with it, so it can cost time but never changes a result. It is kept apart from
   * {@link #startBackoff}, whose quarantine also stops the forward DFA's start-state fast-forward.
   */
  private int literalSetMisses;

  private int literalSetResume;
  private int literalSetWindow = LITERAL_SET_INITIAL_WINDOW;

  /**
   * Reverse-inner search state carried across one sequence of {@code find()} calls (see {@link
   * ReverseInnerSearch#find}): the position before which the search doesn't run, and its selection
   * state XORed with the pattern's initial state, so that zero stands for a fresh matcher. Cleared
   * where {@link #startBackoff} is. Like that state, these only decide whether the search runs.
   */
  int reverseInnerResume;

  long reverseInnerSelection;

  // Pattern.splitAsStream creates a dedicated matcher owned by the spliterator.
  private boolean splitStream;

  private InputScanner graphemeContextInput;
  private int graphemeContextStart;
  private int graphemeContextEnd;
  private GraphemeSupport.Context graphemeContext;

  /**
   * Creates a new matcher that will match the given input against the given pattern.
   *
   * @param pattern the pattern to use
   * @param input the input character sequence
   */
  Matcher(Pattern pattern, CharSequence input) {
    this.parentPattern = pattern;
    this.inputSequence = input;
    this.text = charSequenceToString(input);
    this.textScanner = null;
    this.regionEnd = text.length();
    int ncap = pattern.prog().numCaptures();
    this.groups = ncap == 1 ? new int[2] : new int[2 * ncap];
  }

  Matcher(Pattern pattern, Utf8InputScanner input) {
    this.parentPattern = pattern;
    this.textScanner = input;
    this.regionEnd = input.length();
    int ncap = pattern.prog().numCaptures();
    this.groups = ncap == 1 ? new int[2] : new int[2 * ncap];
  }

  /**
   * Materializes a CharSequence into a String by reading through {@code charAt()}, so that custom
   * CharSequence implementations that don't override {@code toString()} work correctly.
   */
  private static String charSequenceToString(CharSequence cs) {
    if (cs instanceof String s) {
      return s;
    }
    int len = cs.length();
    char[] chars = new char[len];
    for (int i = 0; i < len; i++) {
      chars[i] = cs.charAt(i);
    }
    return new String(chars);
  }

  private boolean applyFailedMatchResult() {
    hasMatch = false;
    resultStatus = ResultStatus.FAILED;
    clearDeferredCaptureState();
    return false;
  }

  @SuppressWarnings("ReferenceEquality")
  private boolean applyFullMatchResult(int[] resultGroups) {
    findExhaustedAfterTerminalEmptyMatch = false;
    hasMatch = resultGroups != null;
    if (hasMatch && resultGroups != this.groups) {
      System.arraycopy(resultGroups, 0, this.groups, 0, resultGroups.length);
    }
    resultStatus = hasMatch ? ResultStatus.MATCHED : ResultStatus.FAILED;
    clearDeferredCaptureState();
    return hasMatch;
  }

  @MaxBytecodeSize(
      value = 84,
      reason =
          "Inlined into every literal, literal-alternation, char-class and ShiftDfa group-zero"
              + " publication. Keep the capture branch off the no-capture path and the groups"
              + " array from escaping, so matches() keeps scalar-replacing Matcher.")
  private boolean applyGroupZeroMatchResult(int start, int end) {
    findExhaustedAfterTerminalEmptyMatch = false;
    int[] g = groups;
    g[0] = start;
    g[1] = end;
    boolean innerResolved = g.length == 2;
    if (!innerResolved) {
      // Runners admit user groups only when they are fixed offsets, so they resolve on demand.
      // Replacement fast paths that publish here overwrite the result before reading groups.
      Arrays.fill(g, 2, g.length, -1);
    }
    deferredMatchStart = start;
    deferredMatchEnd = end;
    deferredEndMatch = false;
    capturesResolved = innerResolved;
    groupZeroResolved = true;
    hasMatch = true;
    resultStatus = ResultStatus.MATCHED;
    return true;
  }

  private boolean applyDeferredMatchResult(
      int start, int end, int ncap, boolean groupZeroResolved, boolean endMatch) {
    findExhaustedAfterTerminalEmptyMatch = false;
    Arrays.fill(groups, -1);
    groups[0] = start;
    groups[1] = end;
    deferredMatchStart = start;
    deferredMatchEnd = end;
    deferredEndMatch = endMatch;
    capturesResolved = ncap <= 1;
    this.groupZeroResolved = groupZeroResolved;
    hasMatch = true;
    resultStatus = ResultStatus.MATCHED;
    return true;
  }

  private void clearCurrentResult() {
    findExhaustedAfterTerminalEmptyMatch = false;
    hasMatch = false;
    resultStatus = ResultStatus.RESET_NO_ATTEMPT;
    clearDeferredCaptureState();
  }

  private MatcherAuxState aux() {
    MatcherAuxState state = aux;
    if (state == null) {
      state = new MatcherAuxState();
      aux = state;
    }
    return state;
  }

  /** Returns the lazily allocated cold-state holder without allocating it, for tests. */
  MatcherAuxState auxState() {
    return aux;
  }

  private int appendPos() {
    MatcherAuxState state = aux;
    return state != null ? state.appendPos : 0;
  }

  private boolean replacementNeedsCaptures() {
    MatcherAuxState state = aux;
    return state != null && state.replacementNeedsCaptures;
  }

  private void clearDeferredCaptureState() {
    capturesResolved = true;
    groupZeroResolved = true;
    deferredMatchStart = 0;
    deferredMatchEnd = 0;
    deferredEndMatch = false;
    deferredFind = false;
    deferredInRegion = false;
  }

  private void resetReplacementState() {
    MatcherAuxState state = aux;
    if (state != null) {
      state.appendPos = 0;
    }
  }

  private void resetWindowBackoff() {
    consecutiveWindowFailures = 0;
    windowRetryDelay = 0;
    windowSearchesUntilRetry = 0;
  }

  private void resetSearchStateForInputStart() {
    clearFindTail();
    resetWindowBackoff();
    searchFrom = 0;
    previousMatchEnd = 0;
    operationPreviousMatchEnd = 0;
    startBackoff = AdaptiveBackoff.NEUTRAL;
    literalDenseHint = false;
    resetLiteralSetFallback();
    reverseInnerResume = 0;
    reverseInnerSelection = 0;
  }

  private void resetSearchStateForRegionStart() {
    clearFindTail();
    resetWindowBackoff();
    searchFrom = regionStart;
    previousMatchEnd = regionStart;
    operationPreviousMatchEnd = regionStart;
    startBackoff = AdaptiveBackoff.NEUTRAL;
    literalDenseHint = false;
    resetLiteralSetFallback();
    reverseInnerResume = 0;
    reverseInnerSelection = 0;
  }

  private void rememberPreviousMatchEnd() {
    if (hasMatch) {
      if (!groupZeroResolved) {
        resolveMatchBounds();
      }
      previousMatchEnd = groups[1];
    }
  }

  private void prepareAnchoredAttempt() {
    rememberPreviousMatchEnd();
    operationPreviousMatchEnd = previousMatchEnd;
    clearDeferredCaptureState();
    findExhaustedAfterTerminalEmptyMatch = false;
    // An anchored failure invalidates the result, but does not reset find's continuation.
    searchFrom = previousMatchEnd;
  }

  private void resetStateForCurrentInput() {
    if (inputSequence != null) {
      if (!(inputSequence instanceof String)) {
        textScanner = null;
        if (aux != null) {
          aux.invalidateInputViews();
        }
        graphemeContextInput = null;
        graphemeContext = null;
      }
      text = charSequenceToString(inputSequence);
    }
    regionStart = 0;
    regionEnd = getTextLength();
    resetSearchStateForInputStart();
    resetReplacementState();
    clearCurrentResult();
  }

  private void resetStateForRegion(int start, int end) {
    regionStart = start;
    regionEnd = end;
    resetSearchStateForRegionStart();
    resetReplacementState();
    clearCurrentResult();
  }

  private void invalidatePatternCaches() {
    MatcherAuxState state = aux;
    if (state != null) {
      state.clearFindTail();
      state.regionClassSearch = null;
    }
    resetWindowBackoff();
    threadCache = null;
    cachedForwardFirstMatchDfa = null;
    cachedForwardLongestMatchDfa = null;
    cachedReverseDfa = null;
    reverseDfaLookedUp = false;
    cachedStartRegister = null;
    startRegisterLookedUp = false;
    startBackoff = AdaptiveBackoff.NEUTRAL;
    literalDenseHint = false;
    resetLiteralSetFallback();
    reverseInnerResume = 0;
    reverseInnerSelection = 0;
    if (bitStateBorrowed && cachedBitState != null) {
      bitStateBorrowed = false;
      cachedBitState = null;
    }
    if (nfaBorrowed && cachedNfa != null) {
      nfaBorrowed = false;
      cachedNfa = null;
    }
    bitStateResult = null;
    graphemeContextInput = null;
    graphemeContext = null;
  }

  private void invalidateInputDependentCaches() {
    textScanner = null;
    if (aux != null) {
      aux.invalidateInputViews();
    }
    bitStateBorrowed = false;
    cachedBitState = null;
    bitStateResult = null;
    nfaBorrowed = false;
    cachedNfa = null;
    graphemeContextInput = null;
    graphemeContext = null;
  }

  private void preserveResultAcrossBoundsChange() {
    if (hasMatch && !capturesResolved) {
      resolveCaptures();
    }
    clearDeferredCaptureState();
  }

  private boolean cannotMatchLength(int availableLength) {
    int min = parentPattern.matchDescriptor().minMatchLength();
    if (min > 0 && availableLength < min) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.MINLEN);
      }
      diagnosticBoundary(MatchStrategy.LENGTH);
      return true;
    }
    return false;
  }

  private EnginePathOptions enginePathOptions() {
    return parentPattern.enginePathOptions();
  }

  private void recordInnerCaptureDemand() {
    if (!parentPattern.innerCapturesObserved()) {
      recordInnerCaptureDemandSlow();
    }
  }

  private void recordInnerCaptureDemandSlow() {
    // Derivation makes captures free, so do not steer later searches to capture engines.
    if (!parentPattern.fixedOffsetCaptures().derivable(textScanner instanceof Utf8InputScanner)) {
      parentPattern.recordInnerCaptureAccess();
    }
  }

  private boolean shouldPreferCaptureEngine(Prog prog, InputScanner scanner) {
    return parentPattern.innerCapturesObserved()
        && scanner.length() <= CAPTURE_DEMAND_TEXT_LIMIT
        && enginePathOptions().bitState()
        && !fullTextRegionContext
        && !prog.hasGraphemeSemantics()
        && BitState.maxTextSize(prog) >= scanner.length();
  }

  private Pattern.ThreadCache threadCache() {
    releaseEnginesOwnedByOtherThread();
    Pattern.ThreadCache cache = threadCache;
    if (cache == null) {
      cache = parentPattern.getOrCreateThreadCache();
      threadCache = cache;
    }
    return cache;
  }

  /**
   * Drops engine references that came from another thread's cache.
   *
   * <p>Every engine this Matcher holds came from {@link #threadCache}. After a sequential handoff,
   * the previous thread may still use those engines through the same Pattern, so the Matcher must
   * switch to the executing thread's cache before its next search.
   */
  private void releaseEnginesOwnedByOtherThread() {
    Pattern.ThreadCache cache = threadCache;
    if (cache != null && cache.ownerThreadId != Thread.currentThread().threadId()) {
      threadCache = null;
      cachedForwardFirstMatchDfa = null;
      cachedForwardLongestMatchDfa = null;
      cachedReverseDfa = null;
      reverseDfaLookedUp = false;
      cachedStartRegister = null;
      startRegisterLookedUp = false;
      cachedBitState = null;
      bitStateBorrowed = false;
      cachedNfa = null;
      nfaBorrowed = false;
    }
  }

  /** Returns the Pattern's thread-local cached forward DFA, caching it for reuse. */
  private Dfa dfa(boolean longest) {
    releaseEnginesOwnedByOtherThread();
    if (longest) {
      Dfa d = cachedForwardLongestMatchDfa;
      if (d == null) {
        d = parentPattern.forwardLongestMatchDfa(threadCache());
        cachedForwardLongestMatchDfa = d;
      }
      return d;
    } else {
      Dfa d = cachedForwardFirstMatchDfa;
      if (d == null) {
        d = parentPattern.forwardFirstMatchDfa(threadCache());
        cachedForwardFirstMatchDfa = d;
      }
      return d;
    }
  }

  private static final int REGISTER_MATCH = -1;
  private static final int REGISTER_NO_MATCH = -2;

  /**
   * Finds the next match and its start in one forward pass with the start-register search, for an
   * unanchored find without a region. Returns {@link #REGISTER_MATCH} or {@link #REGISTER_NO_MATCH}
   * when the search answered. Otherwise returns the position from which the caller runs the
   * ordinary DFA search: {@code effectiveStart} when the pattern is not eligible, the search backed
   * off or it fell back, or a later position when it handed the search over.
   *
   * <p>The search only recovers group zero. As after the forward and reverse DFA, capture groups
   * stay deferred until a caller reads them, and are then resolved by an exact engine anchored at
   * the match start and bounded by the match end.
   */
  private int findWithStartRegister(InputScanner scanner, int effectiveStart, Prog prog) {
    if (shouldDeferNullableFind(false, prog, enginePathOptions())) {
      return effectiveStart;
    }
    long result = searchWithStartRegister(scanner, effectiveStart);
    if (result == StartRegisterSearch.SKIPPED || result == StartRegisterSearch.FALLBACK) {
      return effectiveStart;
    }
    if (result <= StartRegisterSearch.HANDOFF) {
      return StartRegisterSearch.handoffPosition(result);
    }
    diagnosticBoundary(MatchStrategy.DFA);
    if (result == StartRegisterSearch.NO_MATCH) {
      applyFailedMatchResult();
      return REGISTER_NO_MATCH;
    }
    applyDeferredMatchResult(
        unpackStart(result), unpackEnd(result), prog.numCaptures(), true, false);
    return REGISTER_MATCH;
  }

  private long searchWithStartRegister(InputScanner scanner, int effectiveStart) {
    StartRegisterSearch search = preparedStartRegister();
    if (search == null) {
      return StartRegisterSearch.SKIPPED;
    }
    long result = search.find(scanner, effectiveStart, startBackoff);
    if (result != StartRegisterSearch.SKIPPED) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.SRS);
      }
      recordDfaFindScan(scanner, effectiveStart, search.searchEnd(), search.nativeScanUnits());
      startBackoff = search.startBackoff();
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      DiagnosticOperation activeDiagnostics = diagnosticOperation;
      if (activeDiagnostics != null) {
        activeDiagnostics.accumulator().incrementForwardDfaSearchCount();
      }
    }
    return result;
  }

  private StartRegisterSearch preparedStartRegister() {
    releaseEnginesOwnedByOtherThread();
    if (!startRegisterLookedUp) {
      startRegisterLookedUp = true;
      cachedStartRegister = parentPattern.startRegisterSearch(threadCache());
    }
    return cachedStartRegister;
  }

  /**
   * Runs the pattern's reverse-inner search, when it has one, for the {@code split} or {@code
   * replaceAll} search from {@code start}. Callers run it before start acceleration, as {@link
   * ReverseInnerPreparedRunner} runs it before {@link #doFindCore}, and no region is active.
   *
   * @return packed group-zero bounds, {@link #DFA_BOUNDS_NO_MATCH}, or a hand-over ({@link
   *     ReverseInnerSearch#isResume}) whose low 32 bits are where the search continues; no match
   *     starts before that position
   */
  private long reverseInnerGroupZeroBounds(int start) {
    // ReverseInnerSearch packs a match like packPositions, and its NO_MATCH is DFA_BOUNDS_NO_MATCH.
    ReverseInnerPreparedRunner reverseInner = reverseInnerRunner();
    return reverseInner != null
        ? reverseInner.groupZeroBounds(this, start)
        : ReverseInnerSearch.handOver(start);
  }

  /**
   * Whether a {@code split} or {@code replaceAll} search from {@code start} runs the pattern's
   * reverse-inner search. That search applies the pattern's reject prefilter as it does for {@link
   * #find()}, so these operations skip their own whole-input reject before it.
   */
  private boolean reverseInnerSearchRunsFrom(int start) {
    ReverseInnerPreparedRunner reverseInner = reverseInnerRunner();
    return reverseInner != null && reverseInner.runsFrom(this, start);
  }

  private ReverseInnerPreparedRunner reverseInnerRunner() {
    return parentPattern.reverseInnerSearch() != null
            && parentPattern.preparedMatchRunner(false)
                instanceof ReverseInnerPreparedRunner reverseInner
        ? reverseInner
        : null;
  }

  /** {@link #dfaGroupZeroBounds} found that no match starts at or after the search start. */
  private static final long DFA_BOUNDS_NO_MATCH = -1L;

  /** The DFA engines cannot decide the group-zero bounds; an exact engine must. */
  private static final long DFA_BOUNDS_UNDECIDED = -2L;

  /**
   * Returns the packed group-zero bounds of the leftmost-first match at or after {@code start} for
   * the {@code split} and {@code replaceAll} loops, {@link #DFA_BOUNDS_NO_MATCH}, or {@link
   * #DFA_BOUNDS_UNDECIDED}. Callers have already applied start acceleration, and no region is
   * active.
   *
   * <p>This runs the engines in the order {@link #doFindCore} runs them after start acceleration:
   * the repeated-search failure memo, the start-register search, then the forward DFA, whose end
   * {@link #groupZeroFromEnd} turns into bounds. So a loop over every match does the same work per
   * match as a loop over {@link #find()}.
   *
   * @param startPositionPreselected whether a start accelerator chose {@code start}
   * @param exactCandidate whether that accelerator nominates exact match starts
   * @param emptyMatchDecides whether an empty forward match at {@code start} is returned as bounds
   *     rather than as {@link #DFA_BOUNDS_UNDECIDED}
   */
  private long dfaGroupZeroBounds(
      InputScanner scanner,
      int start,
      boolean startPositionPreselected,
      boolean exactCandidate,
      boolean emptyMatchDecides) {
    if (keepFindTailMemoFor(scanner, start)) {
      int[] result = findWithTailMemo(scanner, start, scanner.length(), 1);
      return result == null ? DFA_BOUNDS_NO_MATCH : packPositions(result[0], result[1]);
    }
    // Skip the lookup once the pattern is known to have no start-register search, since dense
    // replacement loops call this once per match.
    long register =
        startRegisterLookedUp && cachedStartRegister == null
            ? StartRegisterSearch.SKIPPED
            : searchWithStartRegister(scanner, start);
    if (register >= 0) {
      diagnosticBoundary(MatchStrategy.DFA);
      return register;
    }
    if (register == StartRegisterSearch.NO_MATCH) {
      diagnosticBoundary(MatchStrategy.DFA);
      return DFA_BOUNDS_NO_MATCH;
    }
    if (register <= StartRegisterSearch.HANDOFF) {
      // No match starts before the handoff position.
      start = StartRegisterSearch.handoffPosition(register);
      startPositionPreselected = false;
      exactCandidate = false;
    }
    if (!canUseForwardDfa()) {
      return DFA_BOUNDS_UNDECIDED;
    }
    Prog prog = parentPattern.prog();
    diagnosticParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
    Dfa.SearchResult forward =
        searchForwardDfa(
            dfa(false), scanner, start, prog.anchorStart(), false, startPositionPreselected);
    if (forward == null) {
      return DFA_BOUNDS_UNDECIDED;
    }
    if (!forward.matched()) {
      diagnosticBoundary(MatchStrategy.DFA);
      return DFA_BOUNDS_NO_MATCH;
    }
    int end = forward.pos();
    if (end <= start) {
      // The leftmost-first match ends at start, so it is empty and starts there too.
      return emptyMatchDecides ? packPositions(start, start) : DFA_BOUNDS_UNDECIDED;
    }
    if (!parentPattern.dfaGroupZeroReliable()) {
      return DFA_BOUNDS_UNDECIDED;
    }
    return groupZeroFromEnd(scanner, start, end, exactCandidate);
  }

  /**
   * Returns the packed group-zero bounds of the leftmost-first match that a forward first-match DFA
   * search from {@code startLimit} reported to end at {@code end}, or {@link #DFA_BOUNDS_UNDECIDED}
   * when an exact engine must decide them. {@code end} is greater than {@code startLimit}.
   *
   * <p>Eager {@link #find()} and the {@code split} and replacement loops use this method when
   * deriving group zero from a forward end, so they share one rule for it:
   *
   * <ul>
   *   <li>A start-anchored program starts at {@code startLimit}.
   *   <li>When a start accelerator nominates exact match starts, an anchored forward search checks
   *       {@code startLimit}. A match starting there is the leftmost one, so its end is the result.
   *   <li>Otherwise a reverse longest-match search anchored at {@code end} and limited at {@code
   *       startLimit} returns the start. No third, anchored forward pass follows it.
   * </ul>
   *
   * <p>Nullable-loop deferred bounds use a separate path: {@link #resolveDeferredFindWithDfa} runs
   * its own reverse search and may run an anchored forward pass when the program has a text anchor.
   *
   * <p>Why the reverse result is exact. Callers have checked {@link
   * Pattern#dfaGroupZeroReliable()}, so {@code end} is the end of the leftmost-first match; let
   * {@code [S, end)} be that match. The reverse search returns the smallest {@code S' >=
   * startLimit} for which {@code [S', end)} matches. Since {@code [S, end)} matches, {@code S' <=
   * S}. If {@code S' < S}, a match would start at {@code S'}, before the leftmost match start. So
   * {@code S' == S}. Alternation priority, lazy quantifiers and empty alternatives only choose
   * among the matches that start at {@code S}, which fixed {@code end}, so they cannot move {@code
   * S}, and an anchored forward search from {@code S'} could only report {@code end} again. This
   * needs the reverse DFA to evaluate every assertion in the context of the real text: its start
   * state at {@code end} reads the text after {@code end}, and its last step reads the text before
   * {@code startLimit} (see {@link Dfa#doSearchReverse}). {@code DfaSandwichDifferentialTest}
   * checks that rule, including for line, text and word-boundary assertions next to both limits.
   * When the reverse DFA cannot prove a single start (an ambiguous result) or exceeds its budget,
   * this returns undecided.
   */
  private long groupZeroFromEnd(
      InputScanner scanner, int startLimit, int end, boolean exactCandidate) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.SANDWICH);
    }
    if (parentPattern.prog().anchorStart()) {
      return packPositions(startLimit, end);
    }
    if (exactCandidate) {
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
      Dfa.SearchResult anchored = searchForwardDfa(dfa(false), scanner, startLimit, true, false);
      if (anchored != null && anchored.matched()) {
        return packPositions(startLimit, anchored.pos());
      }
    }
    Dfa reverse = canUseReverseDfa() ? reverseDfa() : null;
    if (reverse == null) {
      return DFA_BOUNDS_UNDECIDED;
    }
    diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
    Dfa.SearchResult result = searchReverseDfa(reverse, scanner, end, startLimit, true, true);
    if (result == null || !result.matched()) {
      return DFA_BOUNDS_UNDECIDED;
    }
    if (result.ambiguous()) {
      diagnosticDecision(
          MatchStrategy.DFA,
          StrategyDisposition.BYPASSED,
          StrategyReason.AUTHORITATIVE_BOUNDS_REQUIRED);
      return DFA_BOUNDS_UNDECIDED;
    }
    return packPositions(result.pos(), end);
  }

  /**
   * Returns this thread's reverse prefix DFA for the pattern's reverse-inner search. It comes from
   * {@link #threadCache()} on every call, so a matcher handed to another thread uses that thread's
   * DFA.
   */
  Dfa reverseInnerDfa() {
    return parentPattern.reverseInnerDfa(threadCache());
  }

  /** Returns whether {@code reject} rejects the current String input from {@code from}. */
  boolean rejectsFrom(RejectPrefilter reject, int from) {
    // As in probeFirstSplitDelimiter, bound searches for absent alternatives on a stream.
    // This applies both before the literal scan and at its first hit.
    if (splitStream && from == 0) {
      return reject.canRejectBeforeSplitStream(text, enginePathOptions());
    }
    return reject.canReject(text, activeScanner(), from, enginePathOptions());
  }

  /** Returns the forward first-match DFA for the pattern's reverse-inner search. */
  Dfa reverseInnerForwardDfa() {
    return dfa(false);
  }

  /** Returns the Pattern's thread-local cached reverse DFA (or null), caching it for reuse. */
  private Dfa reverseDfa() {
    releaseEnginesOwnedByOtherThread();
    if (!reverseDfaLookedUp) {
      cachedReverseDfa = parentPattern.reverseDfa(threadCache());
      reverseDfaLookedUp = true;
    }
    return cachedReverseDfa;
  }

  // ---------------------------------------------------------------------------
  // Core matching methods
  // ---------------------------------------------------------------------------

  /**
   * Fast path for {@code matches()} when the pattern is a single character class under a quantifier
   * (e.g., {@code [a-zA-Z]+}, {@code \d*}). Uses precomputed ASCII bitmaps for O(1) per-character
   * checks and falls back to binary search for non-ASCII code points.
   */
  @MaxBytecodeSize(
      value = 220,
      reason =
          "Hot quantified-class matches() loop inlined into Matcher.matches() for Escape Analysis"
              + " and kept compact under polluted profiles. A/B clean and polluted"
              + " quantified-class matches() (including -prof gc) before raising this.")
  private boolean charClassMatchFastPath(Pattern.CharClassMatchInfo matchInfo) {
    long b0 = matchInfo.bitmap0();
    long b1 = matchInfo.bitmap1();
    boolean allowEmpty = matchInfo.allowEmpty();

    int len = text.length();
    if (len == 0) {
      if (allowEmpty) {
        return applyGroupZeroMatchResult(0, 0);
      }
      return applyFailedMatchResult();
    }

    int[] ranges = matchInfo.ranges();
    // Scan every code point.
    int i = 0;
    while (i < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      char ch = text.charAt(i);
      if (ch < 64) {
        if ((b0 & (1L << ch)) == 0) {
          return applyFailedMatchResult();
        }
        i++;
      } else if (ch < 128) {
        if ((b1 & (1L << (ch - 64))) == 0) {
          return applyFailedMatchResult();
        }
        i++;
      } else {
        int cp = text.codePointAt(i);
        if (!binarySearchRanges(ranges, cp)) {
          return applyFailedMatchResult();
        }
        i += Character.charCount(cp);
      }
    }

    return applyGroupZeroMatchResult(0, len);
  }

  /**
   * UTF-8 counterpart to {@link #charClassMatchFastPath}: checks ASCII bytes against precomputed
   * bitmaps and falls back to scalar decoding and range search only on non-ASCII bytes.
   */
  private boolean charClassMatchUtf8FastPath(
      Utf8InputScanner utf8, Pattern.CharClassMatchInfo matchInfo) {
    int len = utf8.length();
    if (len == 0) {
      return matchInfo.allowEmpty() ? applyGroupZeroMatchResult(0, 0) : applyFailedMatchResult();
    }

    long b0 = matchInfo.bitmap0();
    long b1 = matchInfo.bitmap1();
    int[] ranges = matchInfo.ranges();
    boolean asciiOnly = ranges[ranges.length - 1] < 0x80;
    int i = 0;
    while (i < len) {
      int ascii = utf8.asciiAt(i);
      if (ascii >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (ascii < 64) {
          if ((b0 & (1L << ascii)) == 0) {
            return applyFailedMatchResult();
          }
        } else {
          if ((b1 & (1L << (ascii - 64))) == 0) {
            return applyFailedMatchResult();
          }
        }
        i++;
      } else if (asciiOnly) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        return applyFailedMatchResult();
      } else {
        long decoded = utf8.decodeForward(i);
        if (!binarySearchRanges(ranges, InputScanner.codePoint(decoded))) {
          return applyFailedMatchResult();
        }
        i = InputScanner.position(decoded);
      }
    }

    return applyGroupZeroMatchResult(0, len);
  }

  /**
   * Fast path for {@code find()} when the pattern is exactly one character class. Scans code points
   * directly and returns the first matching code point as group 0.
   */
  private boolean singleCharClassFindFastPath(CharClassScanInfo scanInfo, int fromIndex) {
    if (scanInfo.isAscii()) {
      int idx = activeScanner().indexOfCharClass(scanInfo, fromIndex);
      if (idx >= 0) {
        return applyFullMatchResult(new int[] {idx, idx + 1});
      }
      return applyFailedMatchResult();
    }
    int idx =
        activeScanner()
            .indexOfCodePointClass(
                scanInfo.ranges(),
                scanInfo.bitmap0(),
                scanInfo.bitmap1(),
                fromIndex,
                activeScanner().length());
    if (idx >= 0) {
      int end =
          text != null
              ? idx + Character.charCount(text.codePointAt(idx))
              : InputScanner.position(activeScanner().decodeForward(idx));
      return applyFullMatchResult(new int[] {idx, end});
    }
    return applyFailedMatchResult();
  }

  /** Finds a greedy, capture-free repeated class over the whole logical UTF-8 input. */
  private boolean repeatedCharClassFindUtf8FastPath(
      Utf8InputScanner scanner, Pattern.CharClassMatchInfo matchInfo, int fromIndex) {
    int length = scanner.length();
    if (fromIndex > length) {
      return applyFailedMatchResult();
    }
    int start = fromIndex;
    if (!matchInfo.allowEmpty()) {
      start =
          scanner.indexOfCodePointClass(
              matchInfo.ranges(), matchInfo.bitmap0(), matchInfo.bitmap1(), fromIndex, length);
      if (start < 0) {
        return applyFailedMatchResult();
      }
    }
    int end = start;
    while (end < length) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int ascii = scanner.asciiAt(end);
      long decoded = ascii < 0 ? scanner.decodeForward(end) : 0;
      int cp = ascii < 0 ? InputScanner.codePoint(decoded) : ascii;
      if (!charClassContains(matchInfo.ranges(), matchInfo.bitmap0(), matchInfo.bitmap1(), cp)) {
        break;
      }
      end = ascii < 0 ? InputScanner.position(decoded) : end + 1;
    }
    return applyGroupZeroMatchResult(start, end);
  }

  private boolean literalRegionMatches(String literal, int offset, int length) {
    if (offset < 0 || offset > text.length() - length) {
      return false;
    }
    if (parentPattern.literalUnicodeFold()) {
      return Utf16.regionMatchesUnicodeIgnoreCase(text, offset, literal);
    }
    if (parentPattern.literalFoldCase() || parentPattern.prefixFoldCase()) {
      return Ascii.regionMatchesIgnoreCase(text, offset, literal, length);
    }
    return text.regionMatches(false, offset, literal, 0, length);
  }

  private static boolean charClassContains(int[] ranges, long b0, long b1, int cp) {
    if (cp < 64) {
      return (b0 & (1L << cp)) != 0;
    }
    if (cp < 128) {
      return (b1 & (1L << (cp - 64))) != 0;
    }
    return binarySearchRanges(ranges, cp);
  }

  /** Binary search through sorted [lo, hi] ranges to check if {@code cp} is in any range. */
  static boolean binarySearchRanges(int[] ranges, int cp) {
    int lo = 0;
    int hi = ranges.length / 2 - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int rangeLo = ranges[mid * 2];
      int rangeHi = ranges[mid * 2 + 1];
      if (cp < rangeLo) {
        hi = mid - 1;
      } else if (cp > rangeHi) {
        lo = mid + 1;
      } else {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns {@code true} if the replacement string contains no group references ({@code $}) or
   * escape sequences ({@code \}). When true, {@code replaceAll} can use a fast path that appends
   * the replacement string directly without per-character scanning.
   */
  private static boolean isSimpleReplacement(String replacement) {
    for (int i = 0; i < replacement.length(); i++) {
      char c = replacement.charAt(i);
      if (c == '$' || c == '\\') {
        return false;
      }
    }
    return true;
  }

  // ---------------------------------------------------------------------------
  // Compiled replacement template
  // ---------------------------------------------------------------------------

  /**
   * A pre-parsed segment of a replacement string. Segments are either literal text or group
   * references. Named references are resolved to group numbers while parsing. Pre-parsing avoids
   * per-match scanning, {@code parseInt}, name lookups, and {@code substring} allocation.
   */
  sealed interface ReplacementSegment {
    /** A literal text segment to be appended verbatim. */
    record Literal(String text) implements ReplacementSegment {}

    /** A group reference ({@code $0}, {@code $1}, or a resolved {@code ${name}}). */
    record GroupRef(int groupNum) implements ReplacementSegment {}
  }

  private record NumericGroupReference(int groupNum, int end) {}

  /**
   * Pre-parses a replacement string into a compiled template of segments. The template can be
   * applied repeatedly without re-scanning the replacement string.
   *
   * @param replacement the replacement string (may contain {@code $1}, {@code ${name}}, {@code \\},
   *     {@code \$})
   * @param maxGroup the highest legal capturing-group number, excluding group 0
   * @param namedGroups the pattern's named groups, used to validate {@code ${name}} references
   * @return an array of segments representing the compiled template
   * @throws IllegalArgumentException if the replacement string is malformed or names a group that
   *     does not exist
   * @throws IndexOutOfBoundsException if the replacement string refers to a numbered group that
   *     does not exist
   */
  @ColdPath("Replacement templates are compiled once and cached.")
  static ReplacementSegment[] compileReplacementTemplate(
      String replacement, int maxGroup, Map<String, Integer> namedGroups) {
    // Errors are reported in left-to-right order, as the JDK and appendReplacement do: a reference
    // to a missing group must win over a syntax error later in the string.
    // Fast path: no special characters → single literal segment.
    if (isSimpleReplacement(replacement)) {
      return new ReplacementSegment[] {new ReplacementSegment.Literal(replacement)};
    }

    List<ReplacementSegment> segments = new ArrayList<>();
    StringBuilder literal = new StringBuilder();
    int i = 0;

    while (i < replacement.length()) {
      char c = replacement.charAt(i);
      if (c == '\\') {
        i++;
        if (i >= replacement.length()) {
          throw new IllegalArgumentException("Trailing backslash in replacement string");
        }
        literal.append(replacement.charAt(i));
        i++;
      } else if (c == '$') {
        // Flush accumulated literal text.
        if (!literal.isEmpty()) {
          segments.add(new ReplacementSegment.Literal(literal.toString()));
          literal.setLength(0);
        }
        i++;
        if (i >= replacement.length()) {
          throw new IllegalArgumentException("Trailing dollar sign in replacement string");
        }
        if (replacement.charAt(i) == '{') {
          // Named group reference: ${name}
          i++;
          int nameStart = i;
          while (i < replacement.length() && replacement.charAt(i) != '}') {
            i++;
          }
          if (i >= replacement.length()) {
            throw new IllegalArgumentException("Missing closing '}' in replacement string");
          }
          String name = replacement.substring(nameStart, i);
          Integer groupNum = namedGroups.get(name);
          if (groupNum == null) {
            throw new IllegalArgumentException("No group with name <" + name + ">");
          }
          segments.add(new ReplacementSegment.GroupRef(groupNum));
          i++; // skip '}'
        } else if (isAsciiDigit(replacement.charAt(i))) {
          // Numeric group reference: $0, $1, $12, etc.
          NumericGroupReference groupRef = parseNumericGroupReference(replacement, i, maxGroup);
          if (groupRef.groupNum() > maxGroup) {
            throw new IndexOutOfBoundsException(
                "No group " + groupRef.groupNum() + " (groupCount=" + maxGroup + ")");
          }
          segments.add(new ReplacementSegment.GroupRef(groupRef.groupNum()));
          i = groupRef.end();
        } else {
          throw new IllegalArgumentException("Invalid group reference in replacement string");
        }
      } else {
        literal.append(c);
        i++;
      }
    }
    // Flush any trailing literal.
    if (!literal.isEmpty()) {
      segments.add(new ReplacementSegment.Literal(literal.toString()));
    }
    return segments.toArray(new ReplacementSegment[0]);
  }

  /**
   * Returns whether {@code c} is an ASCII digit. Replacement-string group references accept only
   * {@code '0'} through {@code '9'}, so this deliberately does not use {@link
   * Character#isDigit(char)}, which also accepts other Unicode decimal digits whose {@code c - '0'}
   * value is not a digit value.
   */
  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static NumericGroupReference parseNumericGroupReference(
      String replacement, int digitStart, int maxGroup) {
    int groupNum = replacement.charAt(digitStart) - '0';
    int i = digitStart + 1;
    while (i < replacement.length() && isAsciiDigit(replacement.charAt(i))) {
      int nextGroupNum = groupNum * 10 + (replacement.charAt(i) - '0');
      if (nextGroupNum > maxGroup) {
        break;
      }
      groupNum = nextGroupNum;
      i++;
    }
    return new NumericGroupReference(groupNum, i);
  }

  private static boolean templateNeedsCaptures(ReplacementSegment[] template) {
    for (ReplacementSegment seg : template) {
      if (seg instanceof ReplacementSegment.GroupRef gRef && gRef.groupNum() > 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * Applies a compiled replacement template to the current match, appending the result to {@code
   * sb}. Uses {@code sb.append(text, start, end)} for group values to avoid substring allocation.
   *
   * <p>Captures must already be resolved before calling this method.
   */
  private void applyReplacementTemplate(StringBuilder sb, ReplacementSegment[] template) {
    if (templateNeedsCaptures(template)) {
      recordInnerCaptureDemand();
      resolveCaptures();
    }
    for (ReplacementSegment seg : template) {
      switch (seg) {
        case ReplacementSegment.Literal(var t) -> sb.append(t);
        case ReplacementSegment.GroupRef(var g) -> {
          checkGroup(g);
          int start = groups[2 * g];
          int end = groups[2 * g + 1];
          if (start >= 0 && end >= 0) {
            sb.append(text, start, end);
          }
        }
      }
    }
  }

  /**
   * Attempts to match the entire input sequence against the pattern.
   *
   * @return {@code true} if the entire input sequence matches this matcher's pattern
   */
  public boolean matches() {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.MATCHES);
    if (operation == null) {
      return matchesImpl();
    }
    try {
      boolean matched = matchesImpl();
      completeDiagnostics(operation, matched ? 1 : 0);
      return matched;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  @MaxBytecodeSize(
      value = 90,
      reason =
          "Every matches() call passes through here. Keeping the non-region fast path well below"
              + " C2's FreqInlineSize lets HotSpot inline matchesImpl and scalar-replace Matcher;"
              + " keep region handling outlined in matchesRegion(). A/B fresh and reused matches()"
              + " (including -prof gc) before raising this.")
  private boolean matchesImpl() {
    modCount++;
    prepareAnchoredAttempt();

    if (cannotMatchLength(regionEnd - regionStart)) {
      return applyFailedMatchResult();
    }

    if (regionStart != 0 || regionEnd != getTextLength()) {
      return matchesRegion();
    }
    return parentPattern.preparedMatchRunner(false).matches(this);
  }

  @MaxBytecodeSize(
      value = 420,
      reason =
          "Entry: matches() with a region, once per call. Kept out of matchesImpl so that stays"
              + " small enough to inline.")
  private boolean matchesRegion() {
    String savedText = text;
    InputScanner savedTextScanner = textScanner;
    boolean regionSubstituted = false;

    try {
      if (!anchoringBounds && regionTextAnchorCannotMatch()) {
        return applyFailedMatchResult();
      }
      if (needsFullTextRegionContext(true)) {
        return matchesFullTextRegion();
      }
      useRegionInput(savedTextScanner);
      regionSubstituted = true;
      return parentPattern.preparedMatchRunner(true).matches(this);
    } finally {
      if (regionSubstituted) {
        resolveCapturesBeforeRestoringRegion();
        text = savedText;
        textScanner = savedTextScanner;
        if (hasMatch) {
          for (int i = 0; i < groups.length; i++) {
            if (groups[i] >= 0) {
              groups[i] += regionStart;
            }
          }
        }
      }
      fullTextRegionContext = false;
    }
  }

  private boolean prefixOrCharClassCannotMatch(int searchFrom) {
    if (parentPattern.prefix() != null && !parentPattern.prefixFoldCase()) {
      if (text != null) {
        if (!text.startsWith(parentPattern.prefix(), searchFrom)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(parentPattern.prefix().length());
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      } else if (textScanner instanceof StringRegionInputScanner regionScanner) {
        if (!regionScanner.startsWith(parentPattern.prefix(), searchFrom, false)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      } else if (textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (!utf8Scanner.startsWith(parentPattern.prefixUtf8(), searchFrom)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      }
    } else if (parentPattern.charClassPrefix() != null) {
      CharClassScanInfo cc = parentPattern.charClassPrefix();
      if (text != null) {
        if (searchFrom >= text.length()) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
        int cp = text.codePointAt(searchFrom);
        if (!cc.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(1);
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
      } else if (textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (searchFrom >= utf8Scanner.length()) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
        int cp = utf8Scanner.codePointAt(searchFrom);
        if (!cc.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
      }
    }
    return false;
  }

  private boolean anchoredPrefixOrCharClassCannotMatch(int searchFrom) {
    if (parentPattern.anchoredPrefix() != null) {
      if (text != null) {
        if (!text.startsWith(parentPattern.anchoredPrefix(), searchFrom)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(parentPattern.anchoredPrefix().length());
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      } else if (textScanner instanceof StringRegionInputScanner regionScanner) {
        if (!regionScanner.startsWith(parentPattern.anchoredPrefix(), searchFrom, false)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      } else if (textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (!utf8Scanner.startsWith(parentPattern.anchoredPrefixUtf8(), searchFrom)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return true;
        }
      }
    } else if (parentPattern.anchoredCharClassPrefix() != null) {
      CharClassScanInfo cc = parentPattern.anchoredCharClassPrefix();
      if (text != null) {
        if (searchFrom >= text.length()) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
        int cp = text.codePointAt(searchFrom);
        if (!cc.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(1);
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
      } else if (textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (searchFrom >= utf8Scanner.length()) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
        int cp = utf8Scanner.codePointAt(searchFrom);
        if (!cc.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return true;
        }
      }
    }
    return false;
  }

  private boolean terminalPrefilterRejects(int fromIndex) {
    Prog prog = parentPattern.prog();
    if ((!prog.anchorEnd() && !prog.dollarAnchorEnd()) || parentPattern.rejectPrefilter() == null) {
      return false;
    }
    return parentPattern.terminalPrefilterRejects(
        activeScanner(), fromIndex, diagnosticsAccumulator());
  }

  /** Core matches fallback logic, operates on the (possibly substituted) {@code text} field. */
  @MaxBytecodeSize(
      value = 400,
      min = 326,
      reason =
          "Must stay above FreqInlineSize so C2 keeps it out of line. At 325 bytes or less, C2"
              + " inlines it through the prepared runners into matchesImpl, whose compiled code"
              + " then exceeds InlineSmallCode, so matchesImpl no longer inlines into matches() and"
              + " the Matcher escapes. A/B matches() with -prof gc before changing either bound.")
  private boolean matchesCore() {
    capturesResolved = true;

    if (prefixOrCharClassCannotMatch(0) || anchoredPrefixOrCharClassCannotMatch(0)) {
      MatchStrategy strat =
          parentPattern.prefix() != null || parentPattern.anchoredPrefix() != null
              ? MatchStrategy.LITERAL
              : MatchStrategy.CHARACTER_CLASS;
      diagnosticParticipation(strat, StrategyRole.REJECT_PREFILTER);
      diagnosticBoundary(strat);
      return applyFailedMatchResult();
    }

    RejectPrefilter rejectPrefilter = parentPattern.rejectPrefilter();
    if (rejectPrefilter != null
        && (diagnosticsAccumulator() == null
            ? rejectPrefilter.canReject(text, textScanner, 0, enginePathOptions())
            : rejectWithDiagnostics(rejectPrefilter, text, textScanner, 0, enginePathOptions()))) {
      return applyFailedMatchResult();
    }

    Prog prog = parentPattern.prog();
    InputScanner scanner = activeScanner();
    boolean preferCaptureEngine = shouldPreferCaptureEngine(prog, scanner);
    // Medium path: use DFA to check if a full match exists.
    if (!preferCaptureEngine && enginePathOptions().dfa() && parentPattern.forwardDfaSupported()) {
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      Dfa.SearchResult dfaResult = searchForwardDfa(dfa(true), scanner, true, true);
      if (dfaResult != null && !dfaResult.matched()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyFailedMatchResult();
      }
      if (dfaResult != null && dfaResult.pos() != scanner.length()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyFailedMatchResult();
      }
      if (dfaResult != null) {
        // Empty-stop changes ordered paths and captures, not full-match existence: remove empty
        // iterations before later iterations while retaining the minimum. Input positions and
        // assertion context are unchanged, and captures cannot affect recognition in our dialect.
        // Here the whole region fixes group zero; the guarded program resolves captures on demand.
        // Prefix/search matching still needs exact progress semantics to choose its match bounds.
        diagnosticBoundary(MatchStrategy.DFA);
        return applyDeferredMatchResult(0, scanner.length(), prog.numCaptures(), true, true);
      }
      if (dfaResult == null) {
        diagnosticDecision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      }
    }

    // Slow path: try BitState (faster than NFA for small texts), then NFA.
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            scanner,
            0,
            scanner.length(),
            scanner.length(),
            true,
            false,
            true,
            prog.numCaptures(),
            false,
            this.groups);
    return applyFullMatchResult(result);
  }

  /**
   * Attempts to match the input sequence, starting at the beginning, against the pattern.
   *
   * <p>Like {@link #matches()}, this method always starts at the beginning of the input; unlike
   * that method, it does not require that the entire input sequence be matched.
   *
   * @return {@code true} if a prefix of the input sequence matches this matcher's pattern
   */
  public boolean lookingAt() {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.LOOKING_AT);
    if (operation == null) {
      return lookingAtImpl();
    }
    try {
      boolean matched = lookingAtImpl();
      completeDiagnostics(operation, matched ? 1 : 0);
      return matched;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  @MaxBytecodeSize(
      value = 90,
      reason =
          "Every lookingAt() call passes through here. Keeping the non-region fast path well below"
              + " C2's FreqInlineSize lets HotSpot inline lookingAtImpl and scalar-replace"
              + " Matcher; keep region handling outlined in lookingAtRegion(). A/B fresh and"
              + " reused lookingAt() (including -prof gc) before raising this.")
  private boolean lookingAtImpl() {
    modCount++;
    prepareAnchoredAttempt();

    if (cannotMatchLength(regionEnd - regionStart)) {
      return applyFailedMatchResult();
    }

    if (regionStart != 0 || regionEnd != getTextLength()) {
      return lookingAtRegion();
    }
    return parentPattern.preparedMatchRunner(false).lookingAt(this);
  }

  @MaxBytecodeSize(
      value = 420,
      reason =
          "Entry: lookingAt() with a region, once per call. Kept out of lookingAtImpl so that stays"
              + " small enough to inline.")
  private boolean lookingAtRegion() {
    String savedText = text;
    InputScanner savedTextScanner = textScanner;
    boolean regionSubstituted = false;

    try {
      if (!anchoringBounds && regionTextAnchorCannotMatch()) {
        return applyFailedMatchResult();
      }
      if (needsFullTextRegionContext(true)) {
        return lookingAtFullTextRegion();
      }
      useRegionInput(savedTextScanner);
      regionSubstituted = true;
      return parentPattern.preparedMatchRunner(true).lookingAt(this);
    } finally {
      if (regionSubstituted) {
        resolveCapturesBeforeRestoringRegion();
        text = savedText;
        textScanner = savedTextScanner;
        if (hasMatch) {
          for (int i = 0; i < groups.length; i++) {
            if (groups[i] >= 0) {
              groups[i] += regionStart;
            }
          }
        }
      }
      fullTextRegionContext = false;
    }
  }

  /** Core lookingAt fallback logic, operates on the (possibly substituted) {@code text} field. */
  private boolean lookingAtCore() {
    capturesResolved = true;

    if (prefixOrCharClassCannotMatch(0) || anchoredPrefixOrCharClassCannotMatch(0)) {
      MatchStrategy strat =
          parentPattern.prefix() != null || parentPattern.anchoredPrefix() != null
              ? MatchStrategy.LITERAL
              : MatchStrategy.CHARACTER_CLASS;
      diagnosticParticipation(strat, StrategyRole.REJECT_PREFILTER);
      diagnosticBoundary(strat);
      return applyFailedMatchResult();
    }

    Prog prog = parentPattern.prog();
    InputScanner scanner = activeScanner();
    boolean preferCaptureEngine = shouldPreferCaptureEngine(prog, scanner);
    // Medium path: use DFA to check if an anchored match exists.
    if (!preferCaptureEngine && enginePathOptions().dfa() && parentPattern.forwardDfaSupported()) {
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      Dfa.SearchResult dfaResult = searchForwardDfa(dfa(false), scanner, true, false);
      if (dfaResult != null && !dfaResult.matched()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyFailedMatchResult();
      }
      if (dfaResult != null && parentPattern.dfaGroupZeroReliable()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyDeferredMatchResult(0, dfaResult.pos(), prog.numCaptures(), true, false);
      }
      if (dfaResult == null) {
        diagnosticDecision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      }
      if (dfaResult != null && dfaResult.matched() && !parentPattern.dfaGroupZeroReliable()) {
        diagnosticDecision(
            MatchStrategy.DFA,
            StrategyDisposition.BYPASSED,
            StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED);
      }
    }

    // Slow path: try BitState (faster than NFA for small texts), then NFA.
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            scanner,
            0,
            scanner.length(),
            scanner.length(),
            true,
            false,
            false,
            prog.numCaptures(),
            false,
            this.groups);
    return applyFullMatchResult(result);
  }

  /**
   * Attempts to find the next subsequence of the input sequence that matches the pattern.
   *
   * <p>This method starts at the beginning of the input on the first invocation, or at the
   * character after the end of the previous match on subsequent invocations. Empty matches cause
   * the search to advance by one character to avoid infinite loops.
   *
   * @return {@code true} if a subsequence of the input sequence matches this matcher's pattern
   */
  public boolean find() {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.FIND);
    try {
      boolean matched = findImpl();
      completeDiagnostics(operation, matched ? 1 : 0);
      return matched;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private boolean findImpl() {
    modCount++;
    rememberPreviousMatchEnd();
    operationPreviousMatchEnd = previousMatchEnd;
    if (findExhaustedAfterTerminalEmptyMatch) {
      applyFailedMatchResult();
      return false;
    }
    int continuationAfterFailure = hasMatch ? previousMatchEnd : searchFrom;
    if (hasMatch && !advanceSearchPositionAfterPreviousMatch()) {
      return false;
    }
    return findWithContinuation(continuationAfterFailure);
  }

  private boolean advanceSearchPositionAfterPreviousMatch() {
    if (!groupZeroResolved) {
      resolveMatchBounds();
    }
    searchFrom = groups[1];
    if (groups[0] == groups[1]) {
      if (searchFrom >= regionEnd) {
        clearFindTail();
        applyFailedMatchResult();
        findExhaustedAfterTerminalEmptyMatch = true;
        diagnosticIntentionalDivergence(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
        searchFrom = regionEnd + 1;
        return false;
      }
      if (text == null) {
        searchFrom = InputScanner.position(activeScanner().decodeForward(searchFrom));
      } else {
        searchFrom++;
      }
    }
    return true;
  }

  private GraphemeSupport.Context graphemeContext(InputScanner scanner) {
    boolean bounded = fullTextRegionContext && !transparentBounds;
    int start = bounded ? regionStart : 0;
    int end = bounded ? regionEnd : scanner.length();
    if (graphemeContext == null
        || graphemeContextInput != scanner
        || graphemeContextStart != start
        || graphemeContextEnd != end) {
      graphemeContextInput = scanner;
      graphemeContextStart = start;
      graphemeContextEnd = end;
      graphemeContext =
          bounded
              ? GraphemeSupport.Context.createRegion(scanner, start, end)
              : GraphemeSupport.Context.create(
                  scanner, parentPattern.prog().hasGraphemeSemantics());
    }
    return graphemeContext;
  }

  private GraphemeSupport.Context graphemeContextFor(Prog prog, InputScanner scanner) {
    return prog.hasGraphemeSemantics() ? graphemeContext(scanner) : null;
  }

  private int getTextLength() {
    return text != null ? text.length() : textScanner.length();
  }

  /**
   * Returns whether DFA paths implement every instruction and boundary predicate in {@code prog}.
   */
  private static boolean dfaSupportsProgram(Prog prog) {
    return prog != null
        && !prog.hasGraphemeSemantics()
        && !prog.hasPreviousMatchEnd()
        && prog.numLoopRegs() == 0;
  }

  private boolean canUseForwardDfa() {
    return enginePathOptions().dfa() && parentPattern.forwardDfaSupported();
  }

  private boolean canUseReverseDfa() {
    return enginePathOptions().dfa()
        && enginePathOptions().reverseDfa()
        && parentPattern.canUseReverseDfa()
        && dfaSupportsProgram(parentPattern.flatReverseDfaProg());
  }

  /**
   * Resets this matcher and then attempts to find the next subsequence of the input that matches
   * the pattern, starting at the specified index.
   *
   * @param start the index at which to start the search
   * @return {@code true} if a subsequence of the input starting at the given index matches this
   *     matcher's pattern
   * @throws IndexOutOfBoundsException if start is negative or greater than the length of the input
   */
  public boolean find(int start) {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.FIND);
    try {
      boolean matched = findFromImpl(start);
      completeDiagnostics(operation, matched ? 1 : 0);
      return matched;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private boolean findFromImpl(int start) {
    int len = getTextLength();
    if (start < 0 || start > len) {
      throw new IndexOutOfBoundsException("start=" + start + ", length=" + len);
    }
    modCount++;
    reset();
    searchFrom = start;
    operationPreviousMatchEnd = start;
    return findWithContinuation(previousMatchEnd);
  }

  /**
   * Returns a stream of match results for each subsequence of the input sequence that matches the
   * pattern. The match results occur in the same order as the matching subsequences in the input.
   *
   * <p>Each match result is produced as if by {@link #toMatchResult()}.
   *
   * <p>Matching starts when the stream first advances and continues from this matcher's current
   * position. The stream detects changes to this matcher during traversal on a best-effort basis
   * and throws {@link ConcurrentModificationException} when it detects a change.
   *
   * @return a sequential stream of match results
   */
  public Stream<MatchResult> results() {
    Spliterator<MatchResult> spliterator =
        new Spliterators.AbstractSpliterator<>(
            Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL) {
          private boolean started;
          private boolean exhausted;
          private int expectedModCount;

          @Override
          public boolean tryAdvance(Consumer<? super MatchResult> action) {
            Objects.requireNonNull(action);
            if (exhausted) {
              return false;
            }
            if (started) {
              checkConcurrentModification(expectedModCount);
            }
            boolean found = find();
            int modCountAfterFind = modCount;
            expectedModCount = modCountAfterFind;
            started = true;
            if (!found) {
              exhausted = true;
              return false;
            }
            action.accept(toMatchResult());
            // The callback can advance this spliterator and change its expected count.
            checkConcurrentModification(modCountAfterFind);
            return true;
          }
        };
    return StreamSupport.stream(spliterator, false);
  }

  // Short lookahead is charged to each advancing match. Repeated longer scans can trigger the
  // input-specific exact tail cache; ordinary find sequences stay on their prepared path.
  private static final int FIND_LOOKAHEAD_LIMIT = 64;
  // The DFA processes input more cheaply than the NFA. Allow more lookahead when advancing
  // between matches already pays for it, and let short sequences finish without checkpoints.
  private static final int DFA_MIN_TAIL_LOOKAHEAD = 256;
  private static final int DFA_LOOKAHEAD_PER_ADVANCE = 64;
  private static final int DFA_TAIL_OVERLAPS = 8;
  // Charge scalar DFA overlaps more heavily than native self-loop scans.
  private static final int DFA_SCALAR_OVERLAP_WEIGHT = 32;
  // The NFA pays for queues and checkpoint lookup on each search, even for a one-unit match.
  // Charge this separately for accelerated scans, where it can outweigh scanning the whole tail.
  private static final int DFA_STRING_NATIVE_TAIL_FIXED_COST = 320 * DFA_SCALAR_OVERLAP_WEIGHT;
  private int findScanStart;
  private int findScanEnd;
  private int findBitStateEndBound;
  private long findBitStateWork;
  private int findNativeScanUnits;

  void setFindTailMemoMaxBytesForTesting(long maxBytes) {
    aux().findTailMemoMaxBytes = maxBytes;
  }

  FindTailMemo findTailMemoForTesting() {
    MatcherAuxState state = aux;
    return state == null ? null : state.findTailMemo;
  }

  private void clearFindTail() {
    MatcherAuxState state = aux;
    if (state != null) {
      state.clearFindTail();
    }
  }

  private boolean hasFindTailMemo() {
    MatcherAuxState state = aux;
    return state != null && state.findTailMemo != null;
  }

  private void startFindWork(int start) {
    findScanStart = start;
    findScanEnd = -1;
    findBitStateEndBound = -1;
    findBitStateWork = 0;
    findNativeScanUnits = 0;
  }

  private int findInputOffset(InputScanner scanner) {
    MatcherAuxState state = aux;
    return state != null && scanner == state.regionScanner ? regionStart : 0;
  }

  private void recordFindScanEnd(InputScanner scanner, int end) {
    int absoluteEnd = end + findInputOffset(scanner);
    if (absoluteEnd >= findScanEnd) {
      findScanEnd = absoluteEnd;
      findNativeScanUnits = 0;
    }
  }

  private void recordDfaFindScan(InputScanner scanner, int start, int end, int nativeUnits) {
    int span = end - start;
    if (span > FIND_LOOKAHEAD_LIMIT && end + findInputOffset(scanner) >= findScanEnd) {
      // Word-at-a-time byte scans and String intrinsics are much cheaper than scalar NFA steps.
      recordFindScanEnd(scanner, end);
      findNativeScanUnits = nativeUnits;
    }
  }

  @MaxBytecodeSize(
      value = 35,
      reason = "The no-overlap guard runs after each resolved match and should inline.")
  private void prepareFindTailMemo(int end) {
    if (findScanEnd - end > FIND_LOOKAHEAD_LIMIT || findBitStateWork != 0) {
      prepareFindTailMemoSlow(end);
    }
  }

  @ColdPath(
      "Runs only after a scan reached more than FIND_LOOKAHEAD_LIMIT units past the match end or"
          + " BitState did work, so the call is amortized over that scan.")
  private void prepareFindTailMemoSlow(int end) {
    Prog prog = parentPattern.prog();
    if (prog.anchorStart()) {
      return;
    }
    int scanEnd = findScanEnd;
    if (findBitStateWork != 0) {
      long advancingWork = 8L * prog.size() * (end - findScanStart + 1L);
      if (findBitStateWork > advancingWork + 4L * FIND_LOOKAHEAD_LIMIT) {
        scanEnd = Math.max(scanEnd, findBitStateEndBound);
      }
    }
    boolean dfaEligible = canUseForwardDfa();
    long lookahead =
        dfaEligible
            ? Math.max(
                DFA_MIN_TAIL_LOOKAHEAD, DFA_LOOKAHEAD_PER_ADVANCE * (end - findScanStart + 1L))
            : FIND_LOOKAHEAD_LIMIT;
    int tail = scanEnd - end;
    if (tail <= lookahead) {
      return;
    }
    int weight = dfaEligible ? DFA_SCALAR_OVERLAP_WEIGHT : 1;
    int nativeUnits =
        dfaEligible && scanEnd == findScanEnd ? Math.min(tail, findNativeScanUnits) : 0;
    // UTF-8 scans process a word at a time but can test several escapes per word. String's
    // single-byte indexOf intrinsic amortizes more input per iteration on long runs.
    boolean utf8 = textScanner instanceof Utf8InputScanner;
    int nativeWeight = utf8 ? DFA_SCALAR_OVERLAP_WEIGHT / 4 : 1;
    long cost = (long) weight * (tail - nativeUnits) + (long) nativeWeight * nativeUnits;
    long fixedCost = !utf8 && nativeUnits > tail / 2 ? DFA_STRING_NATIVE_TAIL_FIXED_COST : 0;
    long excess = cost - weight * lookahead - fixedCost;
    if (excess <= 0) {
      return;
    }
    MatcherAuxState state = aux();
    if (state.findTailMemo == null) {
      if (state.findTailEnd - end <= FIND_LOOKAHEAD_LIMIT) {
        state.findTailDebt = 0;
      }
      state.findTailDebt += excess;
      long budget =
          (long) weight
              * (dfaEligible ? DFA_TAIL_OVERLAPS : 1)
              * Math.max(tail, state.findTailEnd - end);
      if (state.findTailDebt >= budget) {
        state.findTailMemo =
            new FindTailMemo(
                parentPattern.nfaProg(prog), regionEnd - regionStart, state.findTailMemoMaxBytes);
      }
    }
    state.findTailEnd = Math.max(state.findTailEnd, scanEnd);
  }

  /** Keeps the memo only while the next candidate is inside the failed tail. */
  private boolean keepFindTailMemoFor(InputScanner scanner, int start) {
    MatcherAuxState state = aux;
    if (state == null || state.findTailMemo == null) {
      return false;
    }
    if (start + findInputOffset(scanner) >= state.findTailEnd) {
      state.discardFindTailMemo();
      return false;
    }
    if (!state.findTailRetryUsed && state.shortMemoSearches >= 2) {
      // Let the usual engines resume. This can restart a long scan, so spend at most
      // one retry across the entire sequence, even if a later tail activates the memo.
      state.findTailRetryUsed = true;
      state.discardFindTailMemo();
      return false;
    }
    return true;
  }

  /** Restores the next search position when an engine search fails. */
  private boolean findWithContinuation(int continuationAfterFailure) {
    startFindWork(searchFrom);
    boolean matched = doFind();
    if (matched) {
      if (groupZeroResolved) {
        prepareFindTailMemo(groups[1]);
      }
    } else {
      clearFindTail();
      // Advancement past an empty match belongs only to the immediately following attempt.
      // After failure, restore the continuation before that advancement or explicit find(int)
      // start. Keep positions established by bulk operations such as replaceAll intact.
      searchFrom = continuationAfterFailure;
    }
    return matched;
  }

  /** Runs the engine search from {@link #searchFrom} and stores the result. */
  private boolean doFind() {
    if (cannotMatchLength(getTextLength() - searchFrom)) {
      return applyFailedMatchResult();
    }
    boolean regionActive = (regionStart != 0 || regionEnd != getTextLength());
    if (regionActive) {
      return doFindRegion(regionActive);
    }
    if (parentPattern.prog().anchorStart()) {
      if (searchFrom > 0) {
        return applyFailedMatchResult();
      }
      if (anchoredPrefixOrCharClassCannotMatch(0)) {
        MatchStrategy strategy =
            parentPattern.anchoredPrefix() != null
                ? MatchStrategy.LITERAL
                : MatchStrategy.CHARACTER_CLASS;
        diagnosticParticipation(strategy, StrategyRole.REJECT_PREFILTER);
        diagnosticBoundary(strategy);
        return applyFailedMatchResult();
      }
    }
    return parentPattern.preparedMatchRunner(false).find(this, false);
  }

  @MaxBytecodeSize(value = 620, reason = "Entry: find() dispatch within a region, once per find().")
  private boolean doFindRegion(boolean regionActive) {
    if (cannotMatchLength(regionEnd - searchFrom)) {
      return applyFailedMatchResult();
    }
    // --- Region setup: temporarily substitute a bounded region view ---
    String savedText = text;
    InputScanner savedTextScanner = textScanner;
    int savedSearchFrom = searchFrom;
    boolean regionSubstituted = false;

    try {
      if (regionActive && !anchoringBounds && regionTextAnchorCannotMatch()) {
        return applyFailedMatchResult();
      }
      if (needsFullTextRegionContext(regionActive)) {
        return doFindFullTextRegion();
      }
      if (regionActive) {
        useRegionInput(savedTextScanner);
        searchFrom = Math.max(0, savedSearchFrom - regionStart);
        regionSubstituted = true;
      }
      return parentPattern.preparedMatchRunner(regionActive).find(this, regionActive);
    } finally {
      if (regionSubstituted) {
        if (hasMatch && !capturesResolved) {
          deferRegionCaptures();
        }
        text = savedText;
        textScanner = savedTextScanner;
        searchFrom = savedSearchFrom;
        if (hasMatch) {
          for (int i = 0; i < groups.length; i++) {
            if (groups[i] >= 0) {
              groups[i] += regionStart;
            }
          }
        }
      }
      fullTextRegionContext = false;
    }
  }

  private void deferRegionCaptures() {
    MatcherAuxState state = aux();
    state.deferredRegionScanner = activeScanner();
    state.deferredRegionOffset = regionStart;
    deferredInRegion = true;
  }

  private boolean needsFullTextRegionContext(boolean regionActive) {
    Prog prog = parentPattern.prog();
    return regionActive
        && ((!anchoringBounds && prog.hasTextAnchor())
            || transparentBounds
            || (text != null && (regionEndsInsideSurrogatePair() || prog.hasGraphemeSemantics())));
  }

  private boolean regionEndsInsideSurrogatePair() {
    return regionEnd > 0
        && regionEnd < getTextLength()
        && !activeScanner().isCodePointBoundary(regionEnd);
  }

  /** Installs one independent input view for every opaque region operation. */
  private void useRegionInput(InputScanner savedScanner) {
    MatcherAuxState state = aux();
    if (state.regionScanner == null
        || state.regionScannerStart != regionStart
        || state.regionScannerEnd != regionEnd) {
      state.regionScanner =
          text != null
              ? new StringRegionInputScanner(text, regionStart, regionEnd)
              : ((Utf8InputScanner) savedScanner).slice(regionStart, regionEnd);
      state.regionScannerStart = regionStart;
      state.regionScannerEnd = regionEnd;
    }
    if (text != null) {
      // Raw String fast paths require zero-based storage; bounded paths use the scanner.
      text = null;
    }
    textScanner = state.regionScanner;
  }

  /**
   * Returns true when a stripped text anchor ({@code ^}, {@code \A}, {@code $}, {@code \Z}, or
   * {@code \z}) cannot be satisfied at this region boundary because anchoring bounds are disabled.
   */
  private boolean regionTextAnchorCannotMatch() {
    Prog prog = parentPattern.prog();
    if (prog.anchorStart() && regionStart != 0) {
      return true;
    }
    return prog.anchorEnd() && !regionEndCanSatisfyTextEnd(prog);
  }

  private boolean regionEndCanSatisfyTextEnd(Prog prog) {
    int textLength = getTextLength();
    if (regionEnd == textLength) {
      return true;
    }
    if (!prog.dollarAnchorEnd()) {
      return false;
    }
    int dollarEndPos =
        activeScanner().trailingLineTerminatorStart(prog.dollarAnchorUnixLines(), textLength);
    return dollarEndPos >= regionStart && dollarEndPos <= regionEnd;
  }

  private boolean matchesFullTextRegion() {
    capturesResolved = true;
    fullTextRegionContext = true;
    Prog prog = parentPattern.prog();
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            activeScanner(),
            regionStart,
            regionStart,
            regionEnd,
            true,
            false,
            true,
            prog.numCaptures(),
            false,
            this.groups);
    return applyFullMatchResult(result);
  }

  private boolean lookingAtFullTextRegion() {
    capturesResolved = true;
    fullTextRegionContext = true;
    Prog prog = parentPattern.prog();
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            activeScanner(),
            regionStart,
            regionStart,
            regionEnd,
            true,
            false,
            false,
            prog.numCaptures(),
            false,
            this.groups);
    return applyFullMatchResult(result);
  }

  @MaxBytecodeSize(
      value = 450,
      reason = "Entry: find() dispatch for a region over the full text, once per find().")
  private boolean doFindFullTextRegion() {
    if (searchFrom > regionEnd) {
      return applyFailedMatchResult();
    }
    capturesResolved = true;
    fullTextRegionContext = true;
    Prog prog = parentPattern.prog();
    if (prog.anchorStart() && searchFrom > regionStart) {
      return applyFailedMatchResult();
    }
    InputScanner scanner = activeScanner();
    int effectiveStart = searchFrom;
    if (!transparentBounds && text != null && prog.hasGraphemeClusterInstruction()) {
      EnginePathOptions options = enginePathOptions();
      RejectPrefilter rejection = parentPattern.findPlan().stringReject();
      if (options.charClassMatchFastPaths() && rejection != null) {
        MatcherAuxState state = aux();
        if (state.regionClassSearch == null) {
          state.regionClassSearch = new RegionClassSearch();
        }
        MatchStrategy strategy =
            rejection.regionCharClassRejectionStrategy(
                scanner, searchFrom, regionEnd, state.regionClassSearch);
        if (strategy != null) {
          diagnosticParticipation(strategy, StrategyRole.REJECT_PREFILTER);
          diagnosticBoundary(strategy);
          return applyFailedMatchResult();
        }
      }
      StringStartAccelerator accelerator = parentPattern.stringStartAccelerator();
      if (options.startAcceleration()
          && !prog.anchorStart()
          && usesScalarClassStartScan(accelerator)
          && startAccelerationAllowed(
              searchFrom - regionStart, parentPattern.stringStartPolicy())) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.START);
        }
        diagnosticParticipation(MatchStrategy.CHARACTER_CLASS, StrategyRole.START_ACCELERATION);
        StringRegionInputScanner region =
            new StringRegionInputScanner(text, regionStart, regionEnd);
        int candidate =
            StringStartAccelerator.findNextCandidate(
                accelerator, region, searchFrom - regionStart, prog.lineStartUnixLines());
        if (candidate < 0) {
          diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
          return applyFailedMatchResult();
        }
        chargeStartAcceleration(
            searchFrom - regionStart,
            candidate,
            region.length(),
            parentPattern.stringStartPolicy());
        effectiveStart = regionStart + candidate;
      }
    }
    if (keepFindTailMemoFor(scanner, effectiveStart)) {
      return applyFullMatchResult(
          findWithTailMemo(scanner, effectiveStart, regionEnd, prog.numCaptures()));
    }
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            scanner,
            effectiveStart,
            regionEnd,
            regionEnd,
            false,
            false,
            false,
            prog.numCaptures(),
            false,
            this.groups);
    return applyFullMatchResult(result);
  }

  // Scalar class scans skip paired low-surrogate starts allowed by the grapheme NFA. Literal
  // scans already nominate UTF-16 positions and do not need the region-local scalar scanner.
  private static boolean usesScalarClassStartScan(StringStartAccelerator accelerator) {
    while (accelerator instanceof StringStartAccelerator.LeadingExpansion expansion) {
      accelerator = expansion.inner();
    }
    return accelerator instanceof StringStartAccelerator.CharClass
        || accelerator instanceof StringStartAccelerator.FixedOffsetClass;
  }

  private boolean verifyEndAnchoredStart(InputScanner scanner, int start) {
    Prog prog = parentPattern.prog();
    // A proved fixed end needs no verification scan, regardless of candidate length. Inner
    // captures remain deferred to the exact engine.
    if (parentPattern.endAnchoredStartHasExactEnd(scanner)) {
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
      diagnosticBoundary(MatchStrategy.DFA);
      return applyDeferredMatchResult(start, scanner.length(), prog.numCaptures(), true, false);
    }
    Dfa.SearchResult result = searchForwardEndAnchoredCandidate(scanner, start);
    if (result != null) {
      if (!result.matched()) {
        return false;
      }
      diagnosticBoundary(MatchStrategy.DFA);
      return applyDeferredMatchResult(start, result.pos(), prog.numCaptures(), true, false);
    }
    int[] exact =
        searchWithBitStateOrNfa(
            prog, scanner, start, start, scanner.length(), true, false, false, 1);
    return exact != null
        && applyDeferredMatchResult(start, exact[1], prog.numCaptures(), true, false);
  }

  private boolean shouldDeferNullableFind(
      boolean regionActive, Prog prog, EnginePathOptions options) {
    return prog.numLoopRegs() > 0
        && !regionActive
        && diagnosticOperation == null
        && !findBoundsObserved
        && !replacementNeedsCaptures()
        && !parentPattern.innerCapturesObserved()
        && options.lazyCaptureExtraction();
  }

  private boolean deferNullableFind(int effectiveStart, int matchEnd) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.DEFER);
    }
    deferredFind = true;
    deferredMatchStart = effectiveStart;
    deferredMatchEnd = matchEnd;
    groupZeroResolved = false;
    capturesResolved = false;
    hasMatch = true;
    resultStatus = ResultStatus.MATCHED;
    findExhaustedAfterTerminalEmptyMatch = false;
    return true;
  }

  private Dfa.SearchResult searchForwardEndAnchoredCandidate(InputScanner scanner, int start) {
    if (!parentPattern.shouldUseDfaEndVerification(scanner.length() - start)
        || !canUseForwardDfa()
        || !parentPattern.dfaGroupZeroReliable()) {
      return null;
    }
    diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
    return searchForwardDfa(dfa(false), scanner, start, true, false);
  }

  /**
   * Resolves {@code find()} for a {@code (?s).*R.*} pattern on an unanchored, independent input
   * view by probing the tail with the bounded reverse DFA and otherwise checking existence with the
   * forward existence DFA, reporting {@code [searchFrom, scanner.length())} on match. Returns
   * {@code 1} on match, {@code -1} on definite miss, or {@code 0} to fall through to {@link
   * #doFindCore}.
   */
  @MaxBytecodeSize(
      value = 470,
      reason = "Entry: find() dispatch for whole-input (?s).*R.* patterns, once per find().")
  private int findWholeInput(
      InputScanner scanner, RejectPrefilter rejectPrefilter, EnginePathOptions options) {
    if (!options.dfa() || !scanner.isCodePointBoundary(searchFrom)) {
      return 0;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.WHOLE);
    }
    int length = scanner.length();
    DiagnosticAccumulator diagnostics = diagnosticsAccumulator();
    if (parentPattern.probeWholeInputTail(
        scanner, text, searchFrom, rejectPrefilter, diagnostics)) {
      diagnosticBoundary(MatchStrategy.DFA);
      applyDeferredMatchResult(searchFrom, length, parentPattern.prog().numCaptures(), true, false);
      return 1;
    }
    boolean utf8 = scanner instanceof Utf8InputScanner;
    boolean useUtf8Accel =
        utf8 && options.startAcceleration() && parentPattern.existenceUtf8Accelerator() != null;
    boolean useStringAccel =
        !utf8
            && options.startAcceleration()
            && parentPattern.existenceStringAccelerator() != null
            && (text != null || scanner instanceof StringRegionInputScanner);
    RejectPrefilter activeReject =
        useUtf8Accel || useStringAccel ? parentPattern.existenceReject(utf8) : rejectPrefilter;
    if (activeReject != null && rejectFindFrom(activeReject, scanner, searchFrom, options)) {
      applyFailedMatchResult();
      return -1;
    }
    int start = searchFrom;
    boolean preselected = false;
    if (useUtf8Accel) {
      start =
          parentPattern.findExistenceUtf8Candidate(
              (Utf8InputScanner) scanner, searchFrom, diagnostics);
      if (start < 0) {
        applyFailedMatchResult();
        return -1;
      }
      preselected = true;
    } else if (useStringAccel) {
      CharSequence startText = text != null ? text : (StringRegionInputScanner) scanner;
      start =
          parentPattern.findExistenceStringCandidate(scanner, startText, searchFrom, diagnostics);
      if (start < 0) {
        applyFailedMatchResult();
        return -1;
      }
      preselected = true;
    }
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      diagnostics.incrementForwardDfaSearchCount();
    }
    Dfa.SearchResult result =
        parentPattern
            .forwardExistenceDfa()
            .searchExists(scanner, start, false, preselected, AdaptiveBackoff.NEUTRAL);
    if (result == null) {
      diagnosticDfaBudget(null);
      return 0;
    }
    diagnosticBoundary(MatchStrategy.DFA);
    if (!result.matched()) {
      applyFailedMatchResult();
      return -1;
    }
    applyDeferredMatchResult(searchFrom, length, parentPattern.prog().numCaptures(), true, false);
    return 1;
  }

  /**
   * Core find logic. Independent region views retain their scanner for deferred capture extraction
   * so assertions are replayed against the same bounded input.
   */
  @MaxBytecodeSize(
      value = 1035,
      reason =
          "The shared find() core for every pattern. Small changes here moved unrelated find()"
              + " benchmarks (dfaLongFind, wordProse); new strategies go in prepared runners."
              + " A/B the find() benchmarks before changing its size.")
  private boolean doFindCore(boolean regionActive) {
    InputScanner scanner = activeScanner();
    boolean independentRegion = regionActive && scanner instanceof StringRegionInputScanner;
    if (searchFrom > scanner.length()) {
      return applyFailedMatchResult();
    }

    // Reset deferred-capture state; DFA sandwich path may set it to false.
    clearDeferredCaptureState();

    Prog prog = parentPattern.prog();
    EnginePathOptions options = enginePathOptions();
    // Anchored start: if the pattern requires a match at the beginning of the text (e.g., ^
    // without MULTILINE, or \A), there can be no match starting after position 0 (or regionStart
    // when a region is active). Return false immediately to avoid the DFA matching at every
    // position because the compiler strips the anchor into prog.anchorStart().
    if (prog.anchorStart()) {
      if (searchFrom > 0) {
        return applyFailedMatchResult();
      }
      if (anchoredPrefixOrCharClassCannotMatch(searchFrom)) {
        MatchStrategy strat =
            parentPattern.anchoredPrefix() != null
                ? MatchStrategy.LITERAL
                : MatchStrategy.CHARACTER_CLASS;
        diagnosticParticipation(strat, StrategyRole.REJECT_PREFILTER);
        diagnosticBoundary(strat);
        return applyFailedMatchResult();
      }
    }
    boolean endAnchoredDeferred = false;
    // End-anchored searches can identify candidate starts from the terminal endpoints. Do this
    // before prefix acceleration, which would otherwise scan an unrelated prefix on success.
    if (!regionActive || independentRegion) {
      int endAnchoredStart =
          parentPattern.endAnchoredSearchStart(scanner, searchFrom, true, diagnosticsAccumulator());
      endAnchoredDeferred = endAnchoredStart == Pattern.END_ANCHORED_SEARCH_DEFERRED;
      if (endAnchoredStart == -1) {
        return applyFailedMatchResult();
      }
      if (endAnchoredStart >= 0 && verifyEndAnchoredStart(scanner, endAnchoredStart)) {
        return true;
      }
    }

    FindPlan findPlan = parentPattern.findPlan();
    RejectPrefilter rejectPrefilter = findPlan.reject(scanner instanceof Utf8InputScanner);
    if (parentPattern.wholeInputOnMatch() && (!regionActive || independentRegion)) {
      int wholeInput = findWholeInput(scanner, rejectPrefilter, options);
      if (wholeInput != 0) {
        return wholeInput > 0;
      }
    }
    int rejectMode =
        findPlan.rejectMode(
            rejectPrefilter, scanner.length() - searchFrom, startSearchRuns(scanner));
    if (rejectMode == FindPlan.REJECT_FIRST
        && rejectFindFrom(rejectPrefilter, scanner, searchFrom, options)) {
      return applyFailedMatchResult();
    }

    // Prefix acceleration: if the pattern has a start accelerator (literal, fixed-offset,
    // character-class, or line-anchor), skip ahead to candidate match positions. Literal-driven
    // accelerators run before findRejectPrefilter so a missing prefix rejects in one pass without
    // paying a separate infix prefilter scan, and a matching prefix narrows any remaining prefilter
    // check to [effectiveStart, length].
    int effectiveStart = searchFrom;
    boolean literalPrefixCandidateStart = false;
    boolean startPositionPreselected = false;
    if (options.startAcceleration() && !prog.anchorStart()) {
      if (scanner instanceof Utf8InputScanner utf8Scanner) {
        Utf8StartAccelerator accelerator = parentPattern.utf8StartAccelerator();
        if (accelerator != null
            && startAccelerationAllowed(searchFrom, parentPattern.utf8StartPolicy())) {
          AcceleratorPolicy policy = parentPattern.utf8StartPolicy();
          int idx = findNextUtf8StartCandidate(accelerator, utf8Scanner, searchFrom);
          if (idx < 0) {
            return applyFailedMatchResult();
          }
          effectiveStart = idx;
          literalPrefixCandidateStart = policy.isExactMatchCandidate();
          startPositionPreselected = true;
        }
      } else if (text != null || scanner instanceof StringRegionInputScanner) {
        StringStartAccelerator accelerator = parentPattern.stringStartAccelerator();
        if (accelerator != null
            && startAccelerationAllowed(searchFrom, parentPattern.stringStartPolicy())) {
          AcceleratorPolicy policy = parentPattern.stringStartPolicy();
          int idx = findNextStringStartCandidate(accelerator, searchFrom);
          if (idx < 0) {
            return applyFailedMatchResult();
          }
          effectiveStart = idx;
          literalPrefixCandidateStart = policy.isExactMatchCandidate();
          startPositionPreselected = true;
        }
      }
    }
    if (startPositionPreselected
        && FindPlan.rejectsTail(rejectMode, scanner.length() - effectiveStart)
        && rejectTailFrom(rejectPrefilter, scanner, effectiveStart, options)) {
      return applyFailedMatchResult();
    }

    if (endAnchoredDeferred || hasFindTailMemo()) {
      Boolean result = findAfterStartAcceleration(scanner, effectiveStart, endAnchoredDeferred);
      if (result != null) {
        return result;
      }
    }

    // Do not use OnePass as an unanchored find() producer. Even when a pattern is OnePass-eligible
    // for anchored matching, trying deterministic anchored matches at successive positions can
    // miss the leftmost start when a greedy leading repetition overlaps a later required literal.
    // The DFA/BitState/NFA pipeline below preserves leftmost find() semantics and remains linear.

    // Preserve capture preference for start-anchored patterns. Unanchored find() keeps DFA
    // rejection ahead of capture work, even after callers have consumed inner captures.
    // On the DFA path, successful small String searches reading captures pay for a reverse DFA pass
    // plus capture replay; see https://github.com/safere/safere/pull/1150 for the tradeoff.
    if (prog.anchorStart() && shouldPreferCaptureEngine(prog, scanner)) {
      int[] result =
          searchWithBitStateOrNfa(
              prog,
              scanner,
              effectiveStart,
              scanner.length(),
              scanner.length(),
              false,
              false,
              false,
              prog.numCaptures(),
              false,
              this.groups);
      return applyFullMatchResult(result);
    }

    if (!regionActive) {
      int resume = findWithStartRegister(scanner, effectiveStart, prog);
      if (resume < 0) {
        return resume == REGISTER_MATCH;
      }
      if (resume != effectiveStart) {
        // No match starts before resume; the forward and reverse DFA take over from there.
        effectiveStart = resume;
        startPositionPreselected = false;
        literalPrefixCandidateStart = false;
      }
    }

    // Use the first-match DFA to check if a match exists in the remaining text.
    Dfa.SearchResult fwdResult;
    if (!options.dfa() || !parentPattern.forwardDfaSupported()) {
      fwdResult = null;
    } else {
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      fwdResult =
          searchForwardDfa(
              dfa(false),
              scanner,
              effectiveStart,
              prog.anchorStart(),
              false,
              startPositionPreselected);
      if (fwdResult != null && !fwdResult.matched()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyFailedMatchResult();
      }
      if (fwdResult == null) {
        diagnosticDecision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      }
    }

    if (fwdResult != null
        && fwdResult.matched()
        && shouldDeferNullableFind(regionActive, prog, options)) {
      return deferNullableFind(effectiveStart, fwdResult.pos());
    }

    // The DFA sandwich starts with a reliable nonempty match end, from which groupZeroFromEnd
    // derives the start. Undecided bounds fall through to BitState/NFA. Bounded String views use
    // the same DFA result path as independent text. Deferred captures are resolved against that
    // view before restoring the original input and capture offsets.
    if (options.dfa()
        && (!regionActive || independentRegion)
        && fwdResult != null
        && fwdResult.pos() > effectiveStart
        && parentPattern.dfaGroupZeroReliable()) {
      long bounds =
          groupZeroFromEnd(scanner, effectiveStart, fwdResult.pos(), literalPrefixCandidateStart);
      if (bounds >= 0) {
        diagnosticBoundary(MatchStrategy.DFA);
        return applyDeferredMatchResult(
            unpackStart(bounds), unpackEnd(bounds), prog.numCaptures(), true, false);
      }
    }

    if (fwdResult != null && fwdResult.matched() && !parentPattern.dfaGroupZeroReliable()) {
      diagnosticDecision(
          MatchStrategy.DFA,
          StrategyDisposition.BYPASSED,
          StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED);
    }

    return selectFindWithExactEngine(
        scanner,
        effectiveStart,
        !regionActive || independentRegion,
        fwdResult != null && fwdResult.matched() ? fwdResult.pos() : -1);
  }

  /** Returns null when neither the deferred reverse probe nor the memo finishes the search. */
  private Boolean findAfterStartAcceleration(
      InputScanner scanner, int start, boolean endAnchoredDeferred) {
    // Retry the reverse probe now that rejection and start acceleration have narrowed its work.
    if (endAnchoredDeferred) {
      int endAnchoredStart =
          parentPattern.endAnchoredSearchStart(
              scanner, start, true, diagnosticsAccumulator(), false);
      if (endAnchoredStart == -1) {
        return applyFailedMatchResult();
      }
      if (endAnchoredStart >= 0 && verifyEndAnchoredStart(scanner, endAnchoredStart)) {
        return true;
      }
    }
    if (keepFindTailMemoFor(scanner, start)) {
      return applyFullMatchResult(
          findWithTailMemo(scanner, start, scanner.length(), parentPattern.prog().numCaptures()));
    }
    return null;
  }

  private boolean selectFindWithExactEngine(
      InputScanner scanner, int effectiveStart, boolean independentInput, int matchEndHint) {
    if (independentInput) {
      long literalMatch = parentPattern.findLiteralAlternationAfterDfa(scanner, effectiveStart);
      if (literalMatch != LiteralAlternation.FALLBACK) {
        diagnosticBoundary(MatchStrategy.LITERAL_ALTERNATION);
        return literalMatch == LiteralAlternation.NO_MATCH
            ? applyFailedMatchResult()
            : applyGroupZeroMatchResult((int) (literalMatch >>> 32), (int) literalMatch);
      }
    }
    Prog prog = parentPattern.prog();
    // Fallback: an exact search is already necessary. If an operation requires inner captures or
    // callers have consumed them before, collect them in this pass rather than replaying it on
    // group access. Otherwise group-zero-only loops can still defer capture tracking.
    //
    // Independent region views retain the same scanner for replay; full-context regions still
    // use eager extraction.
    boolean lazyFallbackCaptures =
        independentInput
            && !replacementNeedsCaptures()
            && !parentPattern.innerCapturesObserved()
            && !prog.hasGraphemeSemantics()
            && !prog.hasPreviousMatchEnd()
            && enginePathOptions().lazyCaptureExtraction()
            && prog.numCaptures() <= MAX_LAZY_FALLBACK_SUBMATCHES;
    if (WorkCounterConfig.ENABLED) {
      if (lazyFallbackCaptures && prog.numCaptures() > 1) {
        RouteTrace.enter(RouteStage.LAZYCAP);
      }
    }
    int nsubmatch = lazyFallbackCaptures ? 1 : prog.numCaptures();
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            scanner,
            effectiveStart,
            scanner.length(),
            scanner.length(),
            false,
            false,
            false,
            nsubmatch,
            false,
            this.groups,
            matchEndHint);
    if (result == null) {
      return applyFailedMatchResult();
    }
    if (!lazyFallbackCaptures || prog.numCaptures() <= 1) {
      return applyFullMatchResult(result);
    } else {
      return applyDeferredMatchResult(result[0], result[1], prog.numCaptures(), true, false);
    }
  }

  /**
   * The UTF-8 counterpart of {@link #findNextStringStartCandidate}.
   *
   * <p>Precondition: {@code accelerator == parentPattern.utf8StartAccelerator()}.
   */
  private int findNextUtf8StartCandidate(
      Utf8StartAccelerator accelerator, Utf8InputScanner scanner, int fromIndex) {
    AcceleratorPolicy policy = parentPattern.utf8StartPolicy();
    MatchStrategy strategy = policy.strategy();
    if (strategy != null) {
      diagnosticParticipation(strategy, StrategyRole.START_ACCELERATION);
    }
    if (accelerator instanceof Utf8StartAccelerator.LeadingExpansion le
        && le.canVerifyAtInner()
        && !keepFindTailMemoFor(scanner, fromIndex)
        && canUseForwardDfa()) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.START);
      }
      // UTF-8 inner candidates are already code point boundaries.
      int innerMatch = le.findInnerCandidate(scanner, fromIndex);
      if (innerMatch < 0) {
        if (strategy != null) {
          diagnosticBoundary(strategy);
        }
        return -1;
      }
      chargeStartAcceleration(fromIndex, innerMatch, scanner.length(), policy);
      // As in findNextStringStartCandidate, an unanchored rejection at the inner candidate rules
      // out every expanded start.
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
      Dfa.SearchResult result =
          searchForwardDfa(dfa(false), scanner, innerMatch, false, false, true);
      if (result != null && !result.matched()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return -1;
      }
      return le.expandBackward(scanner, innerMatch, fromIndex);
    }
    boolean literalSet =
        accelerator instanceof Utf8StartAccelerator.LeadingExpansion le
            && le.innerLiterals() != null;
    if (literalSet && literalSetExpansionSkipped(fromIndex)) {
      return fromIndex;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    int candidate = Utf8StartAccelerator.findNextCandidate(accelerator, scanner, fromIndex);
    if (candidate < 0) {
      if (strategy != null) {
        diagnosticBoundary(strategy);
      }
    } else {
      chargeStartAcceleration(fromIndex, candidate, scanner.length(), policy);
      if (literalSet) {
        noteLiteralSetCandidate(fromIndex, candidate);
      }
    }
    return candidate;
  }

  /**
   * Selects a start, rejecting nullable leading expansions at the inner candidate first.
   *
   * <p>Precondition: {@code accelerator == parentPattern.stringStartAccelerator()}.
   */
  @MaxBytecodeSize(
      value = 402,
      reason =
          "Known FreqInlineSize cliff (#1355): doFindCore, findNextDfaMatch and findNextMatchPacked"
              + " call this out of line. Outlining the LeadingExpansion branch measured only a"
              + " small gain so far. Lower this as the method shrinks; do not raise it.")
  private int findNextStringStartCandidate(StringStartAccelerator accelerator, int fromIndex) {
    Prog prog = parentPattern.prog();
    InputScanner scanner = activeScanner();
    CharSequence startText = text != null ? text : (StringRegionInputScanner) scanner;
    AcceleratorPolicy policy = parentPattern.stringStartPolicy();
    MatchStrategy strategy = policy.strategy();
    if (strategy != null) {
      diagnosticParticipation(strategy, StrategyRole.START_ACCELERATION);
    }
    if (accelerator instanceof StringStartAccelerator.LeadingExpansion le
        && le.canVerifyAtInner()
        && !keepFindTailMemoFor(scanner, fromIndex)
        && canUseForwardDfa()) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.START);
      }
      int innerMatch = le.findInnerCandidate(startText, fromIndex, prog.lineStartUnixLines());
      // Literal scans use UTF-16 indices, but newly discovered scalar starts must be code point
      // boundaries. Filter before verification so rejected starts never replay a DFA suffix scan.
      while (innerMatch > fromIndex && !scanner.isCodePointBoundary(innerMatch)) {
        innerMatch = le.findInnerCandidate(startText, innerMatch + 1, prog.lineStartUnixLines());
      }
      if (innerMatch < 0) {
        if (strategy != null) {
          diagnosticBoundary(strategy);
        }
        return -1;
      }
      chargeStartAcceleration(fromIndex, innerMatch, scanner.length(), policy);
      // Zero repetitions are legal and there are no leading assertions. Every match from an
      // expanded start therefore has a suffix matching from an inner candidate. An unanchored
      // rejection here rules out all later starts without traversing the leading run backward.
      diagnosticParticipation(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
      Dfa.SearchResult result =
          searchForwardDfa(dfa(false), scanner, innerMatch, false, false, true);
      if (result != null && !result.matched()) {
        diagnosticBoundary(MatchStrategy.DFA);
        return -1;
      }
      // A successful probe only proves existence; callers still need authoritative bounds and
      // captures. A DFA budget bailout also resumes from the conservatively expanded start.
      return le.expandBackward(startText, innerMatch, fromIndex);
    }
    boolean literalSet =
        accelerator instanceof StringStartAccelerator.LeadingExpansion le
            && le.innerLiterals() != null;
    if (literalSet && literalSetExpansionSkipped(fromIndex)) {
      return fromIndex;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    int candidate =
        StringStartAccelerator.findNextCandidate(
            accelerator, startText, fromIndex, prog.lineStartUnixLines());
    if (!prog.searchesEveryUtf16Unit()) {
      // Literal scans can nominate a low surrogate inside a pair. Scalar searches (and grapheme
      // programs using supplementary code-point stepping) may start there only when the caller
      // explicitly supplies that initial cursor.
      // Each rejected candidate advances the scan, so filtering remains linear in input length.
      while (candidate > fromIndex && !activeScanner().isCodePointBoundary(candidate)) {
        candidate =
            StringStartAccelerator.findNextCandidate(
                accelerator, startText, candidate + 1, prog.lineStartUnixLines());
      }
    }
    if (candidate < 0) {
      if (strategy != null) {
        diagnosticBoundary(strategy);
      }
    } else {
      chargeStartAcceleration(fromIndex, candidate, scanner.length(), policy);
      if (literalSet) {
        noteLiteralSetCandidate(fromIndex, candidate);
      }
    }
    return candidate;
  }

  /** Searches for a Unicode simple-folded literal using ClassHashChain with linear KMP fallback. */
  static int indexOfUnicodeIgnoreCase(
      CharSequence text, String literal, ClassHashChain classHashChain, int fromIndex) {
    int pos = Math.max(0, fromIndex);
    if (literal.isEmpty()) {
      return Math.min(pos, text.length());
    }
    if (classHashChain != null) {
      long limit = WorkLimit.forRemaining(text.length() - pos);
      int result = classHashChain.search(text, pos, limit);
      return result == -2 ? Utf16.indexOfUnicodeIgnoreCase(text, literal, pos) : result;
    }
    return Utf16.indexOfUnicodeIgnoreCase(text, literal, pos);
  }

  /**
   * Searches for a Unicode simple-folded literal in a {@link String}. When {@code anchorOffset >=
   * 0}, {@code (anchorLow, anchorHigh)} is an ASCII-only-fold-cycle character at {@code
   * anchorOffset}, enabling vectorized {@link String#indexOf(int, int)} scanning with {@link
   * ClassHashChain} filtering and {@link Utf16#regionMatchesUnicodeIgnoreCase} verification.
   */
  @MaxBytecodeSize(
      value = 490,
      reason =
          "Loop root: Unicode case-insensitive literal scan over a String, compiled on its own.")
  static int indexOfUnicodeIgnoreCase(
      String text,
      String literal,
      int anchorOffset,
      char low,
      char high,
      ClassHashChain classHashChain,
      int fromIndex) {
    int literalLen = literal.length();
    if (literalLen == 0) {
      return Math.min(Math.max(0, fromIndex), text.length());
    }
    // The 2-gram table searches both anchor cases in one pass. Keep the intrinsic for a
    // single-case anchor, such as punctuation.
    if (anchorOffset < 0 || (low != high && classHashChain != null)) {
      return indexOfUnicodeIgnoreCase((CharSequence) text, literal, classHashChain, fromIndex);
    }
    int length = text.length();
    int pos = Math.max(0, fromIndex);
    long verificationWork = 0;
    long workLimit = -1;
    boolean twoCases = low != high;
    int lastStart = length - literalLen;
    int anchorEnd = lastStart + anchorOffset + 1;

    while (pos <= lastStart) {
      int scalarLimit = pos + Math.min(32, lastStart - pos + 1);
      for (; pos < scalarLimit; pos++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char c = text.charAt(pos + anchorOffset);
        if (twoCases ? (c | 0x20) == low : c == low) {
          if (classHashChain != null) {
            int shift = classHashChain.shiftAt(text, pos);
            if (shift == 0) {
              if (Utf16.regionMatchesUnicodeIgnoreCase(text, pos, literal)) {
                return pos;
              }
            } else {
              pos += shift - 1;
              continue;
            }
          } else if (Utf16.regionMatchesUnicodeIgnoreCase(text, pos, literal)) {
            return pos;
          }
          verificationWork += literalLen;
          if (workLimit < 0) {
            workLimit = WorkLimit.forRemaining(length - pos);
          }
          if (WorkLimit.isExhausted(verificationWork, workLimit)) {
            return indexOfUnicodeIgnoreCase((CharSequence) text, literal, classHashChain, pos + 1);
          }
        }
      }

      if (pos > lastStart) {
        return -1;
      }

      if (workLimit < 0) {
        workLimit = WorkLimit.forRemaining(length - pos);
      }

      int nextAnchor = indexOfFoldAnchor(text, low, high, pos + anchorOffset, anchorEnd);
      if (nextAnchor < 0) {
        return -1;
      }
      int candidatePos = nextAnchor - anchorOffset;
      if (classHashChain != null) {
        int shift = classHashChain.shiftAt(text, candidatePos);
        if (shift == 0) {
          if (Utf16.regionMatchesUnicodeIgnoreCase(text, candidatePos, literal)) {
            return candidatePos;
          }
          pos = candidatePos + 1;
        } else {
          pos = candidatePos + shift;
          continue;
        }
      } else {
        if (Utf16.regionMatchesUnicodeIgnoreCase(text, candidatePos, literal)) {
          return candidatePos;
        }
        pos = candidatePos + 1;
      }
      verificationWork += literalLen;
      if (WorkLimit.isExhausted(verificationWork, workLimit)) {
        return indexOfUnicodeIgnoreCase((CharSequence) text, literal, classHashChain, pos);
      }
    }
    return -1;
  }

  /**
   * Finds either case of an ASCII anchor without scanning the whole remaining input for an absent
   * case on every find. Geometric windows bound the work for a hit by its distance from the search
   * start plus one initial window.
   */
  private static int indexOfFoldAnchor(String text, char low, char high, int from, int end) {
    if (low == high) {
      return indexOfAnchorInRange(text, low, from, end);
    }
    int window = 256;
    while (from < end) {
      int to = from + Math.min(window, end - from);
      int nextLow = indexOfAnchorInRange(text, low, from, to);
      int nextHigh = indexOfAnchorInRange(text, high, from, nextLow >= 0 ? nextLow : to);
      if (nextHigh >= 0) {
        return nextHigh;
      }
      if (nextLow >= 0) {
        return nextLow;
      }
      from = to;
      window = (int) Math.min((long) window * 2, end - from);
    }
    return -1;
  }

  private static int indexOfAnchorInRange(String text, char anchor, int from, int to) {
    int hit = text.indexOf(anchor, from, to);
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(hit < 0 ? to - from : hit - from + 1);
    }
    return hit;
  }

  /**
   * Positions that {@link #indexOfIgnoreCase} reads one at a time at the start of a call and after
   * an anchor closer than this. Doubles up to {@link #MAX_SCALAR_ANCHOR_WINDOW} while anchors stay
   * that close.
   */
  private static final int SCALAR_ANCHOR_WINDOW = 32;

  private static final int MAX_SCALAR_ANCHOR_WINDOW = 1024;

  /** Positions that {@link #indexOfIgnoreCase} first searches for each case of its anchor. */
  private static final int FOLD_ANCHOR_WINDOW = 256;

  /**
   * ASCII case-insensitive indexOf for Java's default CASE_INSENSITIVE semantics, with precomputed
   * anchor and optional 2-gram filter.
   */
  @MaxBytecodeSize(
      value = 520,
      reason = "Loop root: case-insensitive literal scan over a String, compiled on its own.")
  static int indexOfIgnoreCase(
      String text,
      String prefix,
      int anchorOffset,
      char low,
      char high,
      ClassHashChain classHashChain,
      int fromIndex) {
    int prefixLen = prefix.length();
    switch (prefixLen) {
      case 0 -> {
        return Math.min(Math.max(0, fromIndex), text.length());
      }
      case 1 -> {
        return Ascii.indexOfIgnoreCase(text, low, high, fromIndex);
      }
      default -> {}
    }
    int length = text.length();
    int pos = Math.max(0, fromIndex);
    int lastStart = length - prefixLen;
    if (pos > lastStart) {
      return -1;
    }
    // The 2-gram table includes Unicode fold variants, so it is a conservative skip filter.
    // Verify every candidate with ASCII folding and use ASCII KMP when the budget is exhausted.
    long verificationWork = 0;
    long workLimit = -1;
    boolean twoCases = low != high;
    int anchorEnd = lastStart + anchorOffset + 1;

    // Read the first positions one at a time: a nearby match then needs no indexOf setup.
    int scalarWindow = SCALAR_ANCHOR_WINDOW;
    int scalarEnd = pos + Math.min(scalarWindow, lastStart - pos + 1);
    // The next occurrence of each case at or after the search position, or windowEnd. Keeping both
    // means that a run of one case does not search for the other again at every candidate.
    int nextLow = -1;
    int nextHigh = -1;
    int windowEnd = -1;
    int window = FOLD_ANCHOR_WINDOW;
    while (pos <= lastStart) {
      if (pos < scalarEnd) {
        pos = nextFoldAnchor(text, low, twoCases, anchorOffset, classHashChain, pos, scalarEnd);
        if (pos >= scalarEnd) {
          continue;
        }
      } else {
        int from = pos + anchorOffset;
        if (from >= windowEnd) {
          windowEnd = from + Math.min(window, anchorEnd - from);
          window = (int) Math.min((long) window * 2, anchorEnd - from);
          nextLow = anchorOrEnd(text, low, from, windowEnd);
          nextHigh = twoCases ? anchorOrEnd(text, high, from, windowEnd) : windowEnd;
        } else {
          if (nextLow < from) {
            nextLow = anchorOrEnd(text, low, from, windowEnd);
          }
          if (nextHigh < from) {
            nextHigh = anchorOrEnd(text, high, from, windowEnd);
          }
        }
        int nextAnchor = Math.min(nextLow, nextHigh);
        if (nextAnchor >= windowEnd) {
          pos = windowEnd - anchorOffset;
          continue;
        }
        pos = nextAnchor - anchorOffset;
        if (nextAnchor - from < SCALAR_ANCHOR_WINDOW) {
          scalarEnd = pos + Math.min(scalarWindow, lastStart - pos + 1);
          scalarWindow = Math.min(scalarWindow * 2, MAX_SCALAR_ANCHOR_WINDOW);
        } else {
          scalarWindow = SCALAR_ANCHOR_WINDOW;
        }
        int shift = classHashChain != null ? classHashChain.shiftAt(text, pos) : 0;
        if (shift != 0) {
          pos += shift;
          continue;
        }
      }
      if (Ascii.regionMatchesIgnoreCase(text, pos, prefix, prefixLen)) {
        return pos;
      }
      pos++;
      verificationWork += prefixLen;
      if (workLimit < 0) {
        workLimit = WorkLimit.forRemaining(length - pos);
      }
      if (WorkLimit.isExhausted(verificationWork, workLimit)) {
        return Ascii.indexOfLinearIgnoreCase(text, prefix, pos);
      }
    }
    return -1;
  }

  /** Returns the first {@code anchor} in {@code [from, to)}, or {@code to} if there is none. */
  private static int anchorOrEnd(String text, char anchor, int from, int to) {
    int hit = indexOfAnchorInRange(text, anchor, from, to);
    return hit < 0 ? to : hit;
  }

  /**
   * Returns the first position in {@code [pos, end)} whose anchor matches and which {@code
   * classHashChain} does not rule out, or a position at or after {@code end} if there is none.
   */
  private static int nextFoldAnchor(
      String text,
      char low,
      boolean twoCases,
      int anchorOffset,
      ClassHashChain classHashChain,
      int pos,
      int end) {
    while (pos < end) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      char c = text.charAt(pos + anchorOffset);
      if (twoCases ? (c | 0x20) == low : c == low) {
        int shift = classHashChain != null ? classHashChain.shiftAt(text, pos) : 0;
        if (shift == 0) {
          return pos;
        }
        pos += shift;
      } else {
        pos++;
      }
    }
    return pos;
  }

  /**
   * Tries BitState first (for small texts), falls back to NFA. This is the final capture-extraction
   * step after DFA/OnePass have been tried or are not applicable.
   *
   * @param prog the compiled program
   * @param text the full input scanner
   * @param startPos the input index at which to begin searching
   * @param searchLimit upper bound on positions where new candidate starts are tried. Use {@code
   *     text.length()} for unbounded search.
   * @param endPos logical match end and ordinary-atom consumption limit. Use {@code text.length()}
   *     for unbounded search.
   * @param anchored whether the search is anchored at {@code startPos}
   * @param longest whether to find the longest match
   * @param endMatch whether the match must extend to {@code endPos}
   * @param nsubmatch number of submatch groups to track (including group 0)
   * @return submatch positions relative to {@code text}, or null if no match
   */
  private int[] searchWithBitStateOrNfa(
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      int endPos,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch) {
    return searchWithBitStateOrNfa(
        prog,
        text,
        startPos,
        searchLimit,
        endPos,
        anchored,
        longest,
        endMatch,
        nsubmatch,
        false,
        null);
  }

  private int[] searchWithBitStateOrNfa(
      Prog prog,
      String text,
      int startPos,
      int searchLimit,
      int endPos,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch,
      boolean preserveOuterEmptyContext,
      int[] reuseGroups) {
    return searchWithBitStateOrNfa(
        prog,
        new StringInputScanner(text),
        startPos,
        searchLimit,
        endPos,
        anchored,
        longest,
        endMatch,
        nsubmatch,
        preserveOuterEmptyContext,
        reuseGroups);
  }

  private int[] searchWithBitStateOrNfa(
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      int endPos,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch,
      boolean preserveOuterEmptyContext,
      int[] reuseGroups) {
    return searchWithBitStateOrNfa(
        prog,
        text,
        startPos,
        searchLimit,
        endPos,
        anchored,
        longest,
        endMatch,
        nsubmatch,
        preserveOuterEmptyContext,
        reuseGroups,
        -1);
  }

  /**
   * Runs the exact search, with a bounded BitState attempt when eligible.
   *
   * @param matchEndHint the forward DFA end from the exact fallback in {@code doFindCore}, used to
   *     size speculative windows for nullable loops. The DFA search must use the same input, start
   *     position, and region bounds. Pass {@code -1} when there is no hint.
   */
  @SuppressWarnings("ReferenceEquality")
  @MaxBytecodeSize(value = 890, reason = "Entry: capture-engine dispatch, once per search.")
  private int[] searchWithBitStateOrNfa(
      Prog prog,
      InputScanner text,
      int startPos,
      int searchLimit,
      int endPos,
      boolean anchored,
      boolean longest,
      boolean endMatch,
      int nsubmatch,
      boolean preserveOuterEmptyContext,
      int[] reuseGroups,
      int matchEndHint) {
    // Use BitState on a bounded search range. Nullable-loop patterns on long inputs can try one
    // bounded window before the NFA: their progress checks prevent authoritative DFA bounds even
    // when the selected match is short. If any preferred path reaches the window edge, or the work
    // budget is exceeded, restart once with the NFA and the original bounds. Both the hint
    // limit and the bitmap limit apply to the window, in UTF-16 code units or UTF-8 bytes. Each
    // BMP CJK ideograph takes one UTF-16 code unit and three UTF-8 bytes, so the same label can
    // fit the String window and exceed the UTF-8 window. There is no sequence of growing-window
    // retries.
    // Two consecutive failures start an exponentially increasing, capped retry delay. Count only
    // eligible searches; a successful window or a reset/pattern/region change clears the delay.
    int maxBitStateLen = BitState.maxTextSize(prog);
    boolean canUseBitState =
        enginePathOptions().bitState() && !fullTextRegionContext && !prog.hasGraphemeSemantics();
    int searchRange = endPos - startPos;
    boolean windowEligible =
        canUseBitState
            && maxBitStateLen >= BitState.SPECULATIVE_WINDOW_SIZE
            && searchRange > maxBitStateLen
            && prog.numLoopRegs() > 0
            && !longest
            && !endMatch
            && !prog.anchorEnd()
            && !preserveOuterEmptyContext
            // Keep interior region ends on the established bounded-range engine path.
            && endPos == text.length();
    boolean speculate = false;
    if (windowEligible) {
      if (windowSearchesUntilRetry == 0) {
        speculate = true;
      } else {
        windowSearchesUntilRetry--;
      }
    }
    if (canUseBitState && maxBitStateLen >= 0 && (searchRange <= maxBitStateLen || speculate)) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.BITSTATE);
      }
      boolean anchoredEffective = anchored || prog.anchorStart();
      boolean endMatchEffective = endMatch || prog.anchorEnd();
      int ncap = 2 * Math.max(nsubmatch, 1);
      // Borrow from Pattern's thread-local cache on first use.
      releaseEnginesOwnedByOtherThread();
      if (cachedBitState == null && !bitStateBorrowed) {
        cachedBitState = Pattern.borrowBitState(threadCache());
        bitStateBorrowed = true;
      }
      // One bounded attempt per search. Never retry with successively larger windows.
      int windowSize = BitState.SPECULATIVE_WINDOW_SIZE;
      int hintedLength = matchEndHint > startPos ? matchEndHint - startPos : 0;
      if (speculate && hintedLength <= Math.min(maxBitStateLen, BitState.MAX_HINTED_WINDOW_SIZE)) {
        // A DFA end is only a sizing hint: nullable progress can change the preferred match.
        // Keep a fresh matcher's worst-case speculative work bounded even when the bitmap
        // would allow a much larger window. Oversized hints keep the default window.
        windowSize = Math.max(windowSize, hintedLength);
      }
      int bitStateEnd = speculate ? startPos + windowSize : endPos;
      BitState bs =
          BitState.getOrCreate(
              cachedBitState,
              prog,
              text,
              startPos,
              bitStateEnd,
              ncap,
              longest,
              endMatchEffective,
              previousMatchEndOnInput(text));
      int[] destBuf =
          reuseGroups != null && reuseGroups.length >= ncap ? reuseGroups : bitStateResult;
      if (destBuf == null || destBuf.length < ncap) {
        destBuf = new int[ncap];
      }
      if (destBuf != reuseGroups) {
        bitStateResult = destBuf;
      }
      int[] result =
          speculate
              ? bs.doSearchWindow(startPos, searchLimit, anchoredEffective, destBuf)
              : bs.doSearch(startPos, searchLimit, anchoredEffective, destBuf);
      long steps = bs.stepCount();
      findBitStateWork += steps;
      // Every consuming step advances at most four units, including UTF-8. Operand work can
      // therefore bound the scan extent without adding a position check to the BitState loop.
      int endBound = (int) Math.min(endPos, startPos + 4L * steps);
      findBitStateEndBound = Math.max(findBitStateEndBound, endBound + findInputOffset(text));
      cachedBitState = bs;
      // Return to Pattern's cache for reuse by future Matchers.
      Pattern.returnBitState(threadCache(), bs);
      if (!bs.budgetExceeded() && (!speculate || result != null)) {
        if (speculate) {
          // Reset fully so a run of short matches can use every window immediately. Alternating
          // long and short matches may pay for two failed windows again after each success;
          // this trades that bounded cost for faster recovery rather than decaying the delay.
          resetWindowBackoff();
        }
        // A source $ permits BitState to stop before a trailing line terminator. An explicit
        // full-match request, including deferred capture extraction, must consume the whole range.
        // Let NFA FULL_MATCH choose the full-length path if BitState accepted a shorter one.
        if (!endMatch || result == null || result[1] == endPos) {
          diagnosticExact(MatchStrategy.BIT_STATE, nsubmatch > 1 && result != null);
          // BitState is complete: if it found no match, NFA won't either.
          return result;
        }
      } else {
        if (speculate) {
          consecutiveWindowFailures =
              Math.min(consecutiveWindowFailures + 1, MAX_CONSECUTIVE_WINDOW_FAILURES);
          if (consecutiveWindowFailures == MAX_CONSECUTIVE_WINDOW_FAILURES) {
            // Both factors are capped before doubling, so this arithmetic cannot overflow.
            windowRetryDelay =
                Math.min(
                    MAX_WINDOW_RETRY_DELAY,
                    Math.max(INITIAL_WINDOW_RETRY_DELAY, windowRetryDelay * 2));
            windowSearchesUntilRetry = windowRetryDelay;
          }
        }
        diagnosticDecision(
            MatchStrategy.BIT_STATE,
            StrategyDisposition.FALLBACK,
            bs.budgetExceeded()
                ? StrategyReason.WORK_BUDGET_EXCEEDED
                : bs.windowExceeded()
                    ? StrategyReason.SPECULATIVE_WINDOW_EXCEEDED
                    : StrategyReason.INPUT_TOO_LARGE);
      }
    } else if (canUseBitState && maxBitStateLen >= 0 && searchRange > maxBitStateLen) {
      diagnosticDecision(
          MatchStrategy.BIT_STATE,
          StrategyDisposition.BYPASSED,
          windowEligible ? StrategyReason.SPECULATIVE_BACKOFF : StrategyReason.INPUT_TOO_LARGE);
    }

    // Fall back to the general NFA when BitState cannot be used or when capture semantics need
    // Pike NFA's priority model.
    Nfa.Anchor nfaAnchor = anchored ? Nfa.Anchor.ANCHORED : Nfa.Anchor.UNANCHORED;
    Nfa.MatchKind nfaKind;
    if (endMatch) {
      nfaKind = Nfa.MatchKind.FULL_MATCH;
    } else if (longest) {
      nfaKind = Nfa.MatchKind.LONGEST_MATCH;
    } else {
      nfaKind = Nfa.MatchKind.FIRST_MATCH;
    }
    int[] result =
        searchNfa(
            prog,
            text,
            startPos,
            searchLimit,
            endPos,
            nsubmatch,
            nfaAnchor,
            nfaKind,
            preserveOuterEmptyContext,
            reuseGroups);
    diagnosticExact(MatchStrategy.NFA, nsubmatch > 1 && result != null);
    return result;
  }

  private int previousMatchEndOnInput(InputScanner scanner) {
    // Region views use local coordinates; full-context engines retain input coordinates.
    return operationPreviousMatchEnd - findInputOffset(scanner);
  }

  private int[] searchNfa(
      Prog prog,
      InputScanner scanner,
      int startPos,
      int searchLimit,
      int endPos,
      int nsubmatch,
      Nfa.Anchor nfaAnchor,
      Nfa.MatchKind nfaKind,
      boolean preserveOuterEmptyContext,
      int[] reuseGroups) {
    return searchNfa(
        prog,
        scanner,
        startPos,
        searchLimit,
        endPos,
        nsubmatch,
        nfaAnchor,
        nfaKind,
        preserveOuterEmptyContext,
        reuseGroups,
        null);
  }

  private int[] findWithTailMemo(InputScanner scanner, int start, int end, int nsubmatch) {
    MatcherAuxState state = aux;
    FindTailMemo memo = state.findTailMemo;
    memo.beginSearch(regionStart - findInputOffset(scanner), start);
    int[] result =
        searchNfa(
            parentPattern.prog(),
            scanner,
            start,
            end,
            end,
            nsubmatch,
            Nfa.Anchor.UNANCHORED,
            Nfa.MatchKind.FIRST_MATCH,
            false,
            groups,
            memo);
    if (result != null
        && !memo.stoppedEarly()
        && findScanEnd - findInputOffset(scanner) - result[1] <= FIND_LOOKAHEAD_LIMIT) {
      state.shortMemoSearches = (byte) Math.min(2, state.shortMemoSearches + 1);
    } else {
      state.shortMemoSearches = 0;
    }
    diagnosticExact(MatchStrategy.NFA, nsubmatch > 1 && result != null);
    return result;
  }

  @MaxBytecodeSize(value = 530, reason = "Entry: NFA search setup, once per search.")
  private int[] searchNfa(
      Prog prog,
      InputScanner scanner,
      int startPos,
      int searchLimit,
      int endPos,
      int nsubmatch,
      Nfa.Anchor nfaAnchor,
      Nfa.MatchKind nfaKind,
      boolean preserveOuterEmptyContext,
      int[] reuseGroups,
      FindTailMemo tailMemo) {
    if (prog.start() == 0) {
      return null;
    }
    boolean anchored = (nfaAnchor == Nfa.Anchor.ANCHORED) || prog.anchorStart();
    boolean longestMode = (nfaKind != Nfa.MatchKind.FIRST_MATCH);
    boolean endmatch = prog.anchorEnd();

    if (nfaKind == Nfa.MatchKind.FULL_MATCH) {
      anchored = true;
      endmatch = true;
      if (nsubmatch == 0) {
        nsubmatch = 1;
      }
    }

    // We always need at least capture[0..1] to track the match boundaries.
    int ncapture = 2 * Math.max(nsubmatch, 1);

    boolean graphemeRegionContext = fullTextRegionContext && prog.hasGraphemeSemantics();
    int consumeRegionStart = graphemeRegionContext && !transparentBounds ? regionStart : 0;

    // Independent input views carry their complete assertion context in scanner coordinates.
    // Only full-text region operations use the matcher's original region bounds.
    int assertionRegionStart = fullTextRegionContext ? regionStart : 0;
    int assertionRegionEnd = fullTextRegionContext ? regionEnd : scanner.length();
    boolean useOuterEmptyContext = fullTextRegionContext || preserveOuterEmptyContext;
    int emptyContextEnd = preserveOuterEmptyContext ? assertionRegionEnd : endPos;
    int boundaryRegionStart = useOuterEmptyContext && !transparentBounds ? assertionRegionStart : 0;
    int boundaryEndPos =
        useOuterEmptyContext && !transparentBounds ? emptyContextEnd : scanner.length();
    int anchorEndPos =
        useOuterEmptyContext && !anchoringBounds && prog.anchorEnd()
            ? scanner.length()
            : emptyContextEnd;
    int emptyAnchorStartPos = useOuterEmptyContext && anchoringBounds ? assertionRegionStart : 0;
    int emptyAnchorEndPos =
        useOuterEmptyContext && !anchoringBounds ? scanner.length() : emptyContextEnd;

    EngineContext context =
        EngineContext.create(
            prog,
            scanner,
            startPos,
            searchLimit,
            endPos,
            consumeRegionStart,
            boundaryRegionStart,
            boundaryEndPos,
            anchorEndPos,
            emptyAnchorStartPos,
            emptyAnchorEndPos,
            graphemeContextFor(prog, scanner),
            previousMatchEndOnInput(scanner));

    releaseEnginesOwnedByOtherThread();
    if (cachedNfa == null && !nfaBorrowed) {
      cachedNfa = Pattern.borrowNfa(threadCache());
      nfaBorrowed = true;
    }

    Prog executionProg = tailMemo == null ? parentPattern.nfaProg(prog) : tailMemo.program();
    Nfa nfa = Nfa.getOrCreate(cachedNfa, executionProg, context, ncapture, longestMode, endmatch);
    int[] result = nfa.runSearch(anchored, nfaKind, nsubmatch, endPos, reuseGroups, tailMemo);
    recordFindScanEnd(scanner, nfa.searchEnd());
    cachedNfa = nfa;
    Pattern.returnNfa(threadCache(), nfa);

    return result;
  }

  // ---------------------------------------------------------------------------
  // Group access (MatchResult implementation)
  // ---------------------------------------------------------------------------

  /**
   * Returns the number of capturing groups in this matcher's pattern, not counting the implicit
   * group 0 for the full match.
   *
   * @return the number of capturing groups
   */
  @Override
  public int groupCount() {
    return parentPattern.numGroups();
  }

  /**
   * Returns the input subsequence matched by the previous match (equivalent to {@code group(0)}).
   *
   * @return the matched subsequence
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   */
  @Override
  public String group() {
    return group(0);
  }

  /**
   * Returns the input subsequence captured by the given group during the previous match operation.
   *
   * @param group the index of a capturing group in this matcher's pattern
   * @return the subsequence captured by the group, or {@code null} if the group did not participate
   *     in the match
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IndexOutOfBoundsException if there is no capturing group with the given index
   */
  @Override
  public String group(int group) {
    int s = start(group);
    int e = end(group);
    if (s == -1) {
      return null;
    }
    return text.substring(s, e);
  }

  /**
   * Returns the input subsequence captured by the given named group during the previous match.
   *
   * @param name the name of a named-capturing group in this matcher's pattern
   * @return the subsequence captured by the named group, or {@code null} if the group did not
   *     participate in the match
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IllegalArgumentException if there is no capturing group with the given name
   */
  @Override
  public String group(String name) {
    return group(matchedGroupIndex(name));
  }

  /**
   * Returns the start index of the previous match (equivalent to {@code start(0)}).
   *
   * @return the index of the first character matched
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   */
  @Override
  public int start() {
    return start(0);
  }

  /**
   * Returns the start index of the subsequence captured by the given group.
   *
   * @param group the index of a capturing group
   * @return the start index, or {@code -1} if the group did not participate in the match
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IndexOutOfBoundsException if there is no capturing group with the given index
   */
  @Override
  public int start(int group) {
    checkMatch();
    checkGroup(group);
    if (group != 0) {
      recordInnerCaptureDemand();
      if (!capturesResolved) {
        resolveCaptures();
      }
    } else if (!groupZeroResolved) {
      resolveMatchBounds();
    }
    return groups[2 * group];
  }

  /**
   * Returns the offset after the last character of the previous match (equivalent to {@code
   * end(0)}).
   *
   * @return the offset after the last character matched
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   */
  @Override
  public int end() {
    return end(0);
  }

  /**
   * Returns the offset after the last character of the subsequence captured by the given group.
   *
   * @param group the index of a capturing group
   * @return the offset after the last character, or {@code -1} if the group did not participate
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IndexOutOfBoundsException if there is no capturing group with the given index
   */
  @Override
  public int end(int group) {
    checkMatch();
    checkGroup(group);
    if (group != 0) {
      recordInnerCaptureDemand();
      if (!capturesResolved) {
        resolveCaptures();
      }
    } else if (!groupZeroResolved) {
      resolveMatchBounds();
    }
    return groups[2 * group + 1];
  }

  /**
   * Returns the start index of the subsequence captured by the given named group.
   *
   * @param name the name of a named-capturing group in this matcher's pattern
   * @return the start index, or {@code -1} if the group did not participate in the match
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IllegalArgumentException if there is no capturing group with the given name
   */
  @Override
  public int start(String name) {
    return start(matchedGroupIndex(name));
  }

  /**
   * Returns {@code true} if this matcher has a match.
   *
   * @return {@code true} if this matcher has a match, {@code false} otherwise
   * @since 20
   */
  @Override
  public boolean hasMatch() {
    return hasMatch;
  }

  /**
   * Returns the offset after the last character of the subsequence captured by the given named
   * group.
   *
   * @param name the name of a named-capturing group in this matcher's pattern
   * @return the offset after the last character, or {@code -1} if the group did not participate
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IllegalArgumentException if there is no capturing group with the given name
   */
  @Override
  public int end(String name) {
    return end(matchedGroupIndex(name));
  }

  // ---------------------------------------------------------------------------
  // Replacement methods
  // ---------------------------------------------------------------------------

  /**
   * Returns a literal replacement {@code String} for the specified {@code String}. This method
   * produces a {@code String} that will work as a literal replacement {@code s} in the {@code
   * appendReplacement} method of the {@link Matcher} class. The {@code String} produced will match
   * the sequence of characters in {@code s} treated as a literal sequence. Slashes ({@code '\'})
   * and dollar signs ({@code '$'}) will be given no special meaning.
   *
   * @param s the string to be literalized
   * @return a literal string replacement
   */
  public static String quoteReplacement(String s) {
    return java.util.regex.Matcher.quoteReplacement(s);
  }

  /**
   * Replaces the first subsequence of the input that matches the pattern with the given replacement
   * string.
   *
   * @param replacement the replacement string
   * @return the string with the first match replaced
   */
  public String replaceFirst(String replacement) {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.REPLACE_FIRST);
    try {
      String result = replaceFirstImpl(replacement);
      completeDiagnostics(operation, diagnosticMatchCount());
      return result;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private String replaceFirstImpl(String replacement) {
    return replaceImpl(replacement, 1);
  }

  @MaxBytecodeSize(
      value = 480,
      reason = "Entry: replaceAll() and replaceFirst() dispatch, once per call.")
  private String replaceImpl(String replacement, int limit) {
    Objects.requireNonNull(replacement, "replacement");
    reset();
    if (cannotMatchLength(text.length())) {
      return text;
    }
    if (!parentPattern.prog().anchorStart()) {
      // As in doFindCore, the end-anchored search runs before the whole-input reject prefilter: it
      // can reject from the end of the input, and when it proposes a start a match is likely, so
      // scanning the whole input for required literals would be wasted.
      boolean hasEndAnchoredCandidate = false;
      // Keep non-end-anchored literal replacements on their scanner-free path.
      if (parentPattern.prog().anchorEnd()) {
        int endAnchoredStart =
            parentPattern.endAnchoredSearchStart(
                activeScanner(), searchFrom, true, diagnosticsAccumulator());
        if (endAnchoredStart == -1) {
          return text;
        }
        hasEndAnchoredCandidate = endAnchoredStart >= 0;
      }
      RejectPrefilter rejectPrefilter = parentPattern.findPlan().stringReject();
      if (!hasEndAnchoredCandidate
          && rejectPrefilter != null
          && text != null
          && !reverseInnerSearchRunsFrom(searchFrom)
          && (diagnosticsAccumulator() == null
              ? rejectPrefilter.canReject(text, null, searchFrom, enginePathOptions())
              : rejectWithDiagnostics(
                  rejectPrefilter, text, null, searchFrom, enginePathOptions()))) {
        return text;
      }
    } else if (anchoredPrefixOrCharClassCannotMatch(searchFrom)) {
      // A start-anchored pattern can only match at searchFrom, so a failed anchored prefix or
      // character-class check decides the whole call. Without this arm such patterns get no
      // whole-input rejection at all: the unanchored branch above is skipped for them, and they
      // reach the replacement machinery only to allocate a template and a cursor and step the DFA
      // once before failing. Mirrors the equivalent checks in matchesCore and doFindCore.
      MatchStrategy strategy =
          parentPattern.anchoredPrefix() != null
              ? MatchStrategy.LITERAL
              : MatchStrategy.CHARACTER_CLASS;
      diagnosticParticipation(strategy, StrategyRole.REJECT_PREFILTER);
      diagnosticBoundary(strategy);
      return text;
    }
    if (parentPattern.literalMatch() != null) {
      String literalResult = literalReplaceFastPath(replacement, limit);
      if (literalResult != null) {
        return literalResult;
      }
    }

    if (parentPattern.matchDescriptor().charClassMatch() != null
        || parentPattern.matchDescriptor().singleCharClass() != null
        || parentPattern.matchDescriptor().charClassRepeat() != null) {
      String fastResult = charClassReplaceFastPath(replacement, limit);
      if (fastResult != null) {
        return fastResult;
      }
    }

    OnePass anchoredOnePass = fullyAnchoredOnePass();
    if (anchoredOnePass != null) {
      String anchoredOnePassResult =
          replaceAnchoredOnePass(anchoredOnePass, replacement, limit > 1);
      if (anchoredOnePassResult != null) {
        return anchoredOnePassResult;
      }
    }

    String result = replaceDfaOptimized(replacement, limit);
    if (result != null) {
      return result;
    }

    // An optimized attempt may have published earlier matches before a later DFA bailout.
    // Restart once so the authoritative fallback also replaces those earlier matches.
    reset();
    LazyTemplate template = replacementTemplate(replacement);
    MatcherAuxState state = aux();
    boolean savedRequirement = state.replacementNeedsCaptures;
    state.replacementNeedsCaptures = template.needsCaptures();
    try {
      return replaceFallback(replacement, limit, template);
    } finally {
      state.replacementNeedsCaptures = savedRequirement;
    }
  }

  private String replaceFallback(String replacement, int limit, LazyTemplate template) {
    if (!find()) {
      return text;
    }
    diagnosticIncrementMatchCount();
    StringBuilder sb = new StringBuilder(text.length());
    if (limit == 1) {
      appendReplacement(sb, replacement);
      appendTail(sb);
      return sb.toString();
    }
    ReplacementSegment[] compiledTemplate = template.get();
    boolean needsCaptures = template.needsCaptures();
    MatcherAuxState state = aux();
    do {
      if (deferredFind || (needsCaptures && !groupZeroResolved)) {
        resolveMatchBounds();
      }
      int matchStart = groupZeroResolved ? groups[0] : deferredMatchStart;
      int matchEnd = groupZeroResolved ? groups[1] : deferredMatchEnd;
      sb.append(text, state.appendPos, matchStart);
      if (needsCaptures) {
        applyReplacementTemplate(sb, compiledTemplate);
      } else {
        groups[0] = matchStart;
        groups[1] = matchEnd;
        applyReplacementTemplate(sb, compiledTemplate);
      }
      state.appendPos = matchEnd;
    } while (findAndRecordReplacementMatch());
    appendTail(sb);
    return sb.toString();
  }

  /**
   * Returns a strong reference to the OnePass automaton when the pattern admits {@link
   * #replaceAnchoredOnePass}: anchored at both ends and OnePass-eligible. Checks anchoring first so
   * partially anchored patterns do not build OnePass here.
   */
  private OnePass fullyAnchoredOnePass() {
    Prog prog = parentPattern.prog();
    if (!prog.anchorStart() || (!prog.anchorEnd() && !prog.dollarAnchorEnd())) {
      return null;
    }
    return parentPattern.onePassForFind();
  }

  /** Callers must pass the non-null automaton returned by {@link #fullyAnchoredOnePass()}. */
  @MaxBytecodeSize(
      value = 460,
      reason = "Loop root: replacement over anchored one-pass matches, compiled on its own.")
  private String replaceAnchoredOnePass(OnePass onePass, String replacement, boolean replaceAll) {
    boolean regionActive = (regionStart != 0 || regionEnd != text.length());
    if (regionActive || searchFrom != 0) {
      return null;
    }
    if (terminalPrefilterRejects(0)) {
      applyFailedMatchResult();
      return text;
    }
    LazyTemplate template = replacementTemplate(replacement);
    boolean requiresCaptures = template.needsCaptures();
    if (text.length() > onePassTextLimit(requiresCaptures)) {
      return null;
    }

    int numCaptures = parentPattern.prog().numCaptures();
    if (groups == null || groups.length < 2 * numCaptures) {
      groups = new int[2 * numCaptures];
    }
    Arrays.fill(groups, -1);

    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.ONEPASS);
    }
    diagnosticParticipation(MatchStrategy.ONE_PASS, StrategyRole.CANDIDATE_VERIFICATION);

    InputScanner scanner = activeScanner();
    int[] result = onePass.search(scanner, 0, text.length(), false, numCaptures, groups);

    if (result == null) {
      diagnosticBoundary(MatchStrategy.ONE_PASS);
      applyFailedMatchResult();
      return text;
    }
    diagnosticBoundary(MatchStrategy.ONE_PASS);
    if (parentPattern.numGroups() > 0) {
      diagnosticCapture(MatchStrategy.ONE_PASS);
    }
    diagnosticIncrementMatchCount();

    int matchStart = result[0];
    int matchEnd = result[1];
    applyFullMatchResult(result);

    StringBuilder sb = new StringBuilder(text.length());
    sb.append(text, 0, matchStart);
    applyReplacementTemplate(sb, template.get());
    sb.append(text, matchEnd, text.length());
    aux().appendPos = matchEnd;
    if (replaceAll) {
      previousMatchEnd = matchEnd;
      applyFailedMatchResult();
      if (matchStart == matchEnd) {
        searchFrom = matchEnd < regionEnd ? matchEnd + 1 : regionEnd + 1;
        findExhaustedAfterTerminalEmptyMatch = matchEnd >= regionEnd;
        if (findExhaustedAfterTerminalEmptyMatch) {
          diagnosticIntentionalDivergence(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
        }
      } else {
        searchFrom = matchEnd;
      }
    }
    return sb.toString();
  }

  @MaxBytecodeSize(
      value = 850,
      reason = "Loop root: replaceAll() over DFA matches, compiled on its own.")
  private String replaceDfaOptimized(String replacement, int limit) {
    boolean regionActive = (regionStart != 0 || regionEnd != text.length());
    if (!canUseForwardDfa()
        // End-anchored patterns that are not start-anchored match at most once and benefit from
        // find()'s reverse-first DFA rejection.
        || (parentPattern.prog().anchorEnd() && !parentPattern.prog().anchorStart())
        || parentPattern.matchDescriptor().hasFindFastPath()
        || parentPattern.astAnalysis().hasNullableAlt()
        || regionActive
        || !parentPattern.dfaGroupZeroReliable()) {
      return null;
    }

    boolean isStartAnchored = parentPattern.prog().anchorStart();

    if (dfa(false) == null) {
      return null;
    }

    DfaMatchCursor cursor = new DfaMatchCursor(searchFrom, limit > 1);
    int matchResult = findNextDfaMatch(isStartAnchored, cursor);

    if (matchResult < 0) {
      return null;
    }
    if (matchResult == 0) {
      return text;
    }
    diagnosticBoundary(MatchStrategy.DFA);

    Prog prog = parentPattern.prog();
    int numCaptures = prog.numCaptures();
    if (groups == null || groups.length < 2 * numCaptures) {
      groups = new int[2 * numCaptures];
    }
    MatcherAuxState auxState = aux;
    int[] matchOffsets = auxState.matchOffsets;
    applyDeferredMatchResult(matchOffsets[0], matchOffsets[1], numCaptures, true, false);

    LazyTemplate template = replacementTemplate(replacement);
    ReplacementSegment[] compiledTemplate = template.get();

    boolean needsCaptures = template.needsCaptures();
    if (needsCaptures) {
      recordInnerCaptureDemand();
    }
    FixedOffsetCaptures fixed =
        needsCaptures ? parentPattern.fixedOffsetCaptures() : FixedOffsetCaptures.NONE;
    OnePass onePass =
        needsCaptures && !fixed.derivable(false) ? parentPattern.onePassForSubmatch() : null;

    int textLen = text.length();
    StringBuilder sb = new StringBuilder(textLen);
    int builderAppendPos = searchFrom;
    int firstMatchStart = -1;
    int firstMatchEnd = -1;
    int matchesFound = 0;

    while (matchResult == 1 && matchesFound < limit) {
      int matchStart = matchOffsets[0];
      int matchEnd = matchOffsets[1];
      if (matchesFound == 0) {
        firstMatchStart = matchStart;
        firstMatchEnd = matchEnd;
      }

      groups[0] = matchStart;
      groups[1] = matchEnd;
      if (needsCaptures) {
        if (fixed != FixedOffsetCaptures.NONE
            && fixed.derive(false, matchStart, matchEnd, groups)) {
          diagnosticCapture(MatchStrategy.FIXED_OFFSET);
        } else {
          Arrays.fill(groups, 2, groups.length, -1);
          int[] resultGroups = null;
          if (onePass != null) {
            // The DFA fixed this match's bounds; requiring the match to end there matches the exact
            // submatch contract and skips per-position match checks.
            resultGroups = onePass.search(text, matchStart, matchEnd, true, numCaptures, groups);
            if (resultGroups != null) {
              diagnosticCapture(MatchStrategy.ONE_PASS);
            }
          }
          if (resultGroups == null) {
            boolean savedCaptureSearch = diagnosticCaptureSearch;
            diagnosticCaptureSearch = true;
            try {
              resultGroups =
                  searchWithBitStateOrNfa(
                      prog,
                      text,
                      matchStart,
                      matchEnd,
                      matchEnd,
                      true,
                      false,
                      false,
                      numCaptures,
                      true,
                      groups);
            } finally {
              diagnosticCaptureSearch = savedCaptureSearch;
            }
          }
          if (resultGroups != null) {
            System.arraycopy(resultGroups, 0, groups, 0, groups.length);
          }
        }
        capturesResolved = true;
        groupZeroResolved = true;
      }

      sb.append(text, builderAppendPos, matchStart);
      this.resultStatus = ResultStatus.MATCHED;
      applyReplacementTemplate(sb, compiledTemplate);
      builderAppendPos = matchEnd;

      cursor.pos = matchEnd;
      matchesFound++;
      if (matchStart == matchEnd) {
        if (cursor.pos >= regionEnd) {
          findExhaustedAfterTerminalEmptyMatch = true;
          diagnosticIntentionalDivergence(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
          break;
        }
        cursor.pos++;
      }
      if (matchesFound < limit) {
        matchResult = findNextDfaMatch(isStartAnchored, cursor);
        if (matchResult < 0) {
          return null;
        }
      }
    }
    sb.append(text, builderAppendPos, textLen);

    if (limit == 1) {
      applyDeferredMatchResult(
          firstMatchStart, firstMatchEnd, parentPattern.prog().numCaptures(), true, false);
      auxState.appendPos = firstMatchEnd;
    } else {
      applyFailedMatchResult();
      clearFindTail();
      previousMatchEnd = builderAppendPos;
      auxState.appendPos = textLen;
      this.searchFrom = builderAppendPos;
    }
    diagnosticBoundary(MatchStrategy.DFA);
    DiagnosticAccumulator accumulator = diagnosticsAccumulator();
    if (accumulator != null) {
      accumulator.matchCount(matchesFound);
    }
    return sb.toString();
  }

  /**
   * Returns the next occurrence of a case-sensitive or ASCII case-insensitive literal prefix at or
   * after {@code fromIndex}, or -1, for {@link #findNextDfaMatch}. This is what {@link
   * #findNextStringStartCandidate} returns for these accelerators, without the bookkeeping that a
   * replacement loop over dense matches pays once per match. Their policy always allows the scan,
   * so it needs no backoff charge, and a literal prefix starts with a whole code point (prefixes
   * are built from valid runes only), so every occurrence is a code point boundary.
   */
  private int nextLiteralPrefixCandidate(StringStartAccelerator accelerator, int fromIndex) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    diagnosticParticipation(MatchStrategy.LITERAL, StrategyRole.START_ACCELERATION);
    int candidate = StringStartAccelerator.findNextCandidate(accelerator, text, fromIndex, false);
    if (candidate < 0) {
      diagnosticBoundary(MatchStrategy.LITERAL);
    } else if (WorkCounterConfig.ENABLED) {
      WorkCounter.recordStartScan(candidate - fromIndex);
    }
    return candidate;
  }

  /**
   * Finds the next replacement match from {@code cursor.pos} into {@link
   * MatcherAuxState#matchOffsets}. Returns 1 for a match, 0 when there are no more matches, and -1
   * when the DFA engines cannot decide and the caller must restart on the exact path.
   *
   * <p>Start acceleration matches {@link #doFindCore}: every replacement search runs the same start
   * accelerator and candidate verification as {@link #find()}, keeping one backoff budget across
   * the sequence. Literal prefixes take {@link #nextLiteralPrefixCandidate}, which finds the same
   * candidates with less per-call bookkeeping.
   */
  private int findNextDfaMatch(boolean isStartAnchored, DfaMatchCursor cursor) {
    startFindWork(cursor.pos);
    InputScanner scanner = activeScanner();
    int pos = cursor.pos;
    if (pos > scanner.length() || (isStartAnchored && pos > 0)) {
      return 0;
    }
    // As find() runs the reverse-inner search before doFindCore, run it before start acceleration.
    long bounds = reverseInnerGroupZeroBounds(pos);
    if (ReverseInnerSearch.isResume(bounds)) {
      pos = (int) bounds;
      boolean startPositionPreselected = false;
      boolean exactCandidate = false;
      if (enginePathOptions().startAcceleration() && !isStartAnchored) {
        StringStartAccelerator accelerator = parentPattern.stringStartAccelerator();
        if (accelerator != null
            && startAccelerationAllowed(pos, parentPattern.stringStartPolicy())) {
          int candidate =
              accelerator instanceof StringStartAccelerator.Literal
                      || accelerator instanceof StringStartAccelerator.CaseInsensitiveLiteral
                  ? nextLiteralPrefixCandidate(accelerator, pos)
                  : findNextStringStartCandidate(accelerator, pos);
          if (candidate < 0) {
            return 0;
          }
          pos = candidate;
          startPositionPreselected = true;
          exactCandidate = parentPattern.stringStartPolicy().isExactMatchCandidate();
        }
      }
      bounds = dfaGroupZeroBounds(scanner, pos, startPositionPreselected, exactCandidate, true);
    }
    if (bounds == DFA_BOUNDS_NO_MATCH) {
      return 0;
    }
    if (bounds == DFA_BOUNDS_UNDECIDED) {
      return -1;
    }
    int matchEnd = unpackEnd(bounds);
    if (cursor.repeated) {
      prepareFindTailMemo(matchEnd);
    }
    MatcherAuxState state = aux();
    int[] offsets = state.matchOffsets;
    if (offsets == null) {
      offsets = new int[2];
      state.matchOffsets = offsets;
    }
    offsets[0] = unpackStart(bounds);
    offsets[1] = matchEnd;
    return 1;
  }

  /**
   * Replaces the first subsequence of the input that matches the pattern with the result of
   * applying the given replacer function to the match result. The replacer function is called with
   * the match result of the first match.
   *
   * @param replacer a function that produces a replacement string from a match result
   * @return the string with the first match replaced
   * @throws NullPointerException if the replacer function is null
   */
  public String replaceFirst(Function<MatchResult, String> replacer) {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.REPLACE_FIRST);
    try {
      String result = replaceFirstFunctionImpl(replacer);
      completeDiagnostics(operation, diagnosticMatchCount());
      return result;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private String replaceFirstFunctionImpl(Function<MatchResult, String> replacer) {
    requireNonNull(replacer, "replacer");
    reset();
    if (!find()) {
      return text;
    }
    diagnosticIncrementMatchCount();
    StringBuilder sb = new StringBuilder(text.length());
    int expectedModCount = modCount;
    String replacement = Objects.requireNonNull(replacer.apply(toMatchResult()));
    checkConcurrentModification(expectedModCount);
    appendReplacement(sb, replacement);
    appendTail(sb);
    return sb.toString();
  }

  /**
   * Replaces every subsequence of the input that matches the pattern with the given replacement
   * string.
   *
   * @param replacement the replacement string
   * @return the string with all matches replaced
   */
  public String replaceAll(String replacement) {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.REPLACE_ALL);
    if (operation == null) {
      return replaceAllImpl(replacement);
    }
    try {
      String result = replaceAllImpl(replacement);
      completeDiagnostics(operation, diagnosticMatchCount());
      return result;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private String replaceAllImpl(String replacement) {
    return replaceImpl(replacement, Integer.MAX_VALUE);
  }

  private boolean findAndRecordReplacementMatch() {
    boolean found = find();
    if (found) {
      diagnosticIncrementMatchCount();
    }
    return found;
  }

  /**
   * Replaces every subsequence of the input that matches the pattern with the result of applying
   * the given replacer function to the match result. The replacer function is called for each
   * match, and the result is used as the replacement string.
   *
   * @param replacer a function that produces a replacement string from a match result
   * @return the string with all matches replaced
   * @throws NullPointerException if the replacer function is null
   */
  public String replaceAll(Function<MatchResult, String> replacer) {
    DiagnosticOperation operation = beginDiagnostics(MatchOperation.REPLACE_ALL);
    try {
      String result = replaceAllFunctionImpl(replacer);
      completeDiagnostics(operation, diagnosticMatchCount());
      return result;
    } catch (RuntimeException | Error e) {
      abortDiagnostics(operation);
      throw e;
    }
  }

  private String replaceAllFunctionImpl(Function<MatchResult, String> replacer) {
    requireNonNull(replacer, "replacer");
    reset();
    if (!find()) {
      return text;
    }
    diagnosticIncrementMatchCount();
    StringBuilder sb = new StringBuilder(text.length());
    do {
      int expectedModCount = modCount;
      String replacement = Objects.requireNonNull(replacer.apply(toMatchResult()));
      checkConcurrentModification(expectedModCount);
      appendReplacement(sb, replacement);
    } while (findAndRecordReplacementMatch());
    appendTail(sb);
    return sb.toString();
  }

  @MaxBytecodeSize(
      value = 1310,
      reason = "Loop root: replaceAll() of a literal pattern, compiled on its own.")
  private String literalReplaceFastPath(String replacement, int limit) {
    if (!enginePathOptions().literalFastPaths()) {
      return null;
    }

    String literal = parentPattern.literalMatch();
    if (literal == null || literal.isEmpty() || text == null) {
      return null;
    }

    boolean simpleReplacement = isSimpleReplacement(replacement);
    LazyTemplate template = null;
    if (!simpleReplacement) {
      template = replacementTemplate(replacement);
      if (template.needsCaptures()) {
        return null; // Cannot handle replacements that reference inner captures yet
      }
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LIT);
    }

    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    DiagnosticAccumulator accumulator =
        activeDiagnostics == null ? null : activeDiagnostics.accumulator();
    if (accumulator != null) {
      accumulator.participate(MatchStrategy.LITERAL, StrategyRole.CANDIDATE_VERIFICATION);
    }

    boolean isStartAnchored = parentPattern.prog().anchorStart();
    if (isStartAnchored) {
      if (searchFrom > 0
          || literal.length() > text.length()
          || !literalRegionMatches(literal, 0, literal.length())) {
        if (accumulator != null) {
          accumulator.boundary(MatchStrategy.LITERAL);
        }
        applyFailedMatchResult();
        return text;
      }
      int matchStart = 0;
      int matchEnd = literal.length();
      StringBuilder sb = new StringBuilder(text.length());
      if (!simpleReplacement) {
        applyGroupZeroMatchResult(matchStart, matchEnd);
        ReplacementSegment[] compiledTemplate = template.get();
        groups[0] = matchStart;
        groups[1] = matchEnd;
        applyReplacementTemplate(sb, compiledTemplate);
      } else {
        sb.append(replacement);
      }
      int appendPosition = matchEnd;
      aux().appendPos = appendPosition;
      sb.append(text, appendPosition, text.length());
      if (limit == 1) {
        if (groupCount() == 0) {
          applyGroupZeroMatchResult(matchStart, matchEnd);
        } else {
          applyDeferredMatchResult(
              matchStart, matchEnd, parentPattern.prog().numCaptures(), true, false);
          resolveCaptures();
        }
      } else {
        previousMatchEnd = matchEnd;
        this.searchFrom = matchEnd;
        applyFailedMatchResult();
      }
      if (accumulator != null) {
        accumulator.boundary(MatchStrategy.LITERAL);
        accumulator.matchCount(1);
      }
      return sb.toString();
    }

    boolean foldCase = parentPattern.literalFoldCase();
    boolean unicodeFold = parentPattern.literalUnicodeFold();
    StringLiteralSearch.Plan literalSearchPlan =
        foldCase ? null : parentPattern.literalSearchPlan();
    int anchorOffset = 0;
    char anchorLow = 0;
    char anchorHigh = 0;
    ClassHashChain classHashChain = null;
    if (foldCase) {
      PreparedMatchRunner runner = parentPattern.preparedMatchRunner(false);
      if (runner instanceof LiteralPreparedRunner literalRunner) {
        anchorOffset = literalRunner.anchorOffset();
        anchorLow = literalRunner.anchorLow();
        anchorHigh = literalRunner.anchorHigh();
        classHashChain = literalRunner.classHashChain();
      } else {
        if (unicodeFold) {
          anchorOffset = RarityOracle.rarestAsciiOnlyFoldOffset(literal, literal.length());
          if (anchorOffset >= 0) {
            char anchor = literal.charAt(anchorOffset);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          }
        } else {
          int literalLen = literal.length();
          if (literalLen == 1) {
            char anchor = literal.charAt(0);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          } else if (literalLen > 1) {
            anchorOffset = RarityOracle.rarestAsciiOffset(literal, literalLen, true);
            char anchor = literal.charAt(anchorOffset);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          }
        }
        MatchDescriptor descriptor = parentPattern.matchDescriptor();
        classHashChain = descriptor != null ? descriptor.classHashChain() : null;
      }
    }

    StringBuilder sb = null;
    int appendPosition = 0;
    int searchFrom = 0;
    int matchStart =
        unicodeFold
            ? indexOfUnicodeIgnoreCase(
                text, literal, anchorOffset, anchorLow, anchorHigh, classHashChain, searchFrom)
            : (foldCase
                ? indexOfIgnoreCase(
                    text, literal, anchorOffset, anchorLow, anchorHigh, classHashChain, searchFrom)
                : literalSearchPlan.indexOf(text, searchFrom));
    if (matchStart == -1) {
      if (accumulator != null) {
        accumulator.boundary(MatchStrategy.LITERAL);
      }
      applyFailedMatchResult();
      return text;
    }
    int matchesFound = 0;

    int firstMatchStart = -1;
    int firstMatchEnd = -1;

    ReplacementSegment[] compiledTemplate = null;
    boolean shortGap = !foldCase && matchStart < StringLiteralSearch.DENSE_GAP_THRESHOLD;

    do {
      if (sb == null) {
        sb = new StringBuilder(text.length());
      }
      sb.append(text, appendPosition, matchStart);

      if (matchesFound == 0) {
        firstMatchStart = matchStart;
        firstMatchEnd = matchStart + literal.length();
        if (!simpleReplacement) {
          applyDeferredMatchResult(
              firstMatchStart, firstMatchEnd, parentPattern.prog().numCaptures(), true, false);
          if (template == null) {
            template = replacementTemplate(replacement);
          }
          compiledTemplate = template.get();
        }
      }

      if (simpleReplacement) {
        sb.append(replacement);
      } else {
        groups[0] = matchStart;
        groups[1] = matchStart + literal.length();
        applyReplacementTemplate(sb, compiledTemplate);
      }

      appendPosition = matchStart + literal.length();
      searchFrom = appendPosition;
      matchesFound++;
      if (matchesFound >= limit) {
        break;
      }
      matchStart =
          unicodeFold
              ? indexOfUnicodeIgnoreCase(
                  text, literal, anchorOffset, anchorLow, anchorHigh, classHashChain, searchFrom)
              : (foldCase
                  ? indexOfIgnoreCase(
                      text,
                      literal,
                      anchorOffset,
                      anchorLow,
                      anchorHigh,
                      classHashChain,
                      searchFrom)
                  : (shortGap
                      ? literalSearchPlan.indexOfAfterShortGap(text, searchFrom)
                      : literalSearchPlan.indexOf(text, searchFrom)));
      if (!foldCase && matchStart >= 0) {
        shortGap = matchStart - searchFrom < StringLiteralSearch.DENSE_GAP_THRESHOLD;
      }
    } while (matchStart != -1);

    if (sb == null) {
      if (accumulator != null) {
        accumulator.boundary(MatchStrategy.LITERAL);
      }
      applyFailedMatchResult();
      return text;
    }

    aux().appendPos = appendPosition;
    sb.append(text, appendPosition, text.length());

    if (limit == 1) {
      if (groupCount() == 0) {
        applyGroupZeroMatchResult(firstMatchStart, firstMatchEnd);
      } else {
        applyDeferredMatchResult(
            firstMatchStart, firstMatchEnd, parentPattern.prog().numCaptures(), true, false);
      }
    } else {
      previousMatchEnd = appendPosition;
      this.searchFrom = appendPosition;
      applyFailedMatchResult();
    }

    if (accumulator != null) {
      accumulator.boundary(MatchStrategy.LITERAL);
      accumulator.matchCount(matchesFound);
    }

    return sb.toString();
  }

  @MaxBytecodeSize(
      value = 800,
      reason = "Loop root: replaceAll() of a single character class, compiled on its own.")
  private String charClassReplaceFastPath(String replacement, int limit) {
    CharClassRepeat ccRepeat = parentPattern.matchDescriptor().charClassRepeat();
    if (ccRepeat != null) {
      return charClassRepeatReplaceFastPath(replacement, limit, ccRepeat);
    }
    Pattern.CharClassMatchInfo ccMatch = parentPattern.matchDescriptor().charClassMatch();
    // A pattern that is exactly one character class matches one code point at a time.
    CharClassScanInfo single =
        ccMatch == null && !parentPattern.prog().anchorStart()
            ? parentPattern.matchDescriptor().singleCharClass()
            : null;
    if (!enginePathOptions().charClassReplacementFastPath()
        || (ccMatch == null && single == null)
        || parentPattern.astAnalysis().hasLazy()) {
      return null;
    }
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    DiagnosticAccumulator accumulator =
        activeDiagnostics == null ? null : activeDiagnostics.accumulator();
    if (accumulator != null) {
      accumulator.participate(MatchStrategy.CHARACTER_CLASS, StrategyRole.CANDIDATE_VERIFICATION);
    }
    if (ccMatch != null && ccMatch.allowEmpty()) {
      return nullableCharClassReplaceFastPath(replacementTemplate(replacement), limit, ccMatch);
    }
    String repText = null;

    int textLen = text.length();
    int pos = searchFrom;
    int appendPos = searchFrom;
    int matchesFound = 0;
    StringBuilder sb = null;

    int[] ranges = ccMatch != null ? ccMatch.ranges() : single.ranges();
    long b0 = ccMatch != null ? ccMatch.bitmap0() : single.bitmap0();
    long b1 = ccMatch != null ? ccMatch.bitmap1() : single.bitmap1();
    InputScanner asciiScanner = single != null && single.isAscii() ? activeScanner() : null;

    int firstMatchStart = -1;
    int firstMatchEnd = -1;

    while (pos < textLen && matchesFound < limit) {
      int matchStart = -1;
      if (asciiScanner != null) {
        matchStart = asciiScanner.indexOfCharClass(single, pos);
        pos = matchStart < 0 ? textLen : matchStart;
      } else {
        while (pos < textLen) {
          int cp = text.codePointAt(pos);
          if (charClassContains(ranges, b0, b1, cp)) {
            matchStart = pos;
            break;
          }
          pos += Character.charCount(cp);
        }
      }

      if (matchStart == -1) {
        break;
      }

      pos += Character.charCount(text.codePointAt(pos));
      while (single == null && pos < textLen) {
        int cp = text.codePointAt(pos);
        if (!charClassContains(ranges, b0, b1, cp)) {
          break;
        }
        pos += Character.charCount(cp);
      }
      int matchEnd = pos;

      if (matchesFound == 0) {
        firstMatchStart = matchStart;
        firstMatchEnd = matchEnd;
        ReplacementSegment[] compiledTemplate;
        LazyTemplate template = replacementTemplate(replacement);
        try {
          compiledTemplate = template.get();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
          applyFullMatchResult(new int[] {firstMatchStart, firstMatchEnd});
          throw e;
        }
        if (compiledTemplate.length != 1
            || !(compiledTemplate[0] instanceof ReplacementSegment.Literal literalSeg)) {
          clearCurrentResult();
          return null;
        }
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(ccMatch != null ? RouteStage.CLASS_RUN : RouteStage.SINGLE_CLASS);
        }
        applyFullMatchResult(new int[] {firstMatchStart, firstMatchEnd});
        repText = literalSeg.text();
      }

      if (sb == null) {
        sb = new StringBuilder(textLen);
      }
      sb.append(text, appendPos, matchStart);
      sb.append(repText);
      appendPos = matchEnd;
      matchesFound++;
    }

    if (sb == null) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(ccMatch != null ? RouteStage.CLASS_RUN : RouteStage.SINGLE_CLASS);
      }
      if (accumulator != null) {
        accumulator.boundary(MatchStrategy.CHARACTER_CLASS);
      }
      applyFailedMatchResult();
      return text;
    }

    aux().appendPos = appendPos;
    sb.append(text, appendPos, textLen);

    if (limit == 1) {
      applyFullMatchResult(new int[] {firstMatchStart, firstMatchEnd});
    } else {
      previousMatchEnd = appendPos;
      searchFrom = appendPos;
      applyFailedMatchResult();
    }

    if (accumulator != null) {
      accumulator.boundary(MatchStrategy.CHARACTER_CLASS);
      accumulator.matchCount(matchesFound);
    }

    return sb.toString();
  }

  @MaxBytecodeSize(
      value = 420,
      reason = "Loop root: replaceAll() of a nullable character class, compiled on its own.")
  private String nullableCharClassReplaceFastPath(
      LazyTemplate template, int limit, Pattern.CharClassMatchInfo ccMatch) {
    int[] ranges = ccMatch.ranges();
    long b0 = ccMatch.bitmap0();
    long b1 = ccMatch.bitmap1();
    int textLen = text.length();
    int firstMatchEnd = 0;
    while (firstMatchEnd < textLen) {
      int cp = text.codePointAt(firstMatchEnd);
      if (!charClassContains(ranges, b0, b1, cp)) {
        break;
      }
      firstMatchEnd += Character.charCount(cp);
    }

    applyFullMatchResult(new int[] {0, firstMatchEnd});
    ReplacementSegment[] compiledTemplate = template.get();
    if (compiledTemplate.length != 1
        || !(compiledTemplate[0] instanceof ReplacementSegment.Literal literalSeg)) {
      clearCurrentResult();
      return null;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.CLASS_RUN);
    }
    String replacement = literalSeg.text();
    if (limit == 1) {
      StringBuilder result = new StringBuilder(textLen + replacement.length());
      result.append(replacement);
      result.append(text, firstMatchEnd, textLen);
      aux().appendPos = firstMatchEnd;
      return result.toString();
    }

    StringBuilder result = new StringBuilder(textLen + replacement.length());
    int pos = 0;
    while (pos < textLen) {
      int runEnd = pos;
      while (runEnd < textLen) {
        int cp = text.codePointAt(runEnd);
        if (!charClassContains(ranges, b0, b1, cp)) {
          break;
        }
        runEnd += Character.charCount(cp);
      }
      result.append(replacement);
      if (runEnd > pos) {
        pos = runEnd;
      } else {
        // Matcher.find() advances a terminal empty match by one UTF-16 position, matching the JDK
        // Matcher contract even when that position lies between surrogate halves.
        result.append(text.charAt(pos));
        pos++;
      }
    }
    result.append(replacement);

    aux().appendPos = textLen;
    previousMatchEnd = textLen;
    searchFrom = regionEnd + 1;
    applyFailedMatchResult();
    findExhaustedAfterTerminalEmptyMatch = true;
    diagnosticIntentionalDivergence(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
    return result.toString();
  }

  @MaxBytecodeSize(
      value = 500,
      reason = "Loop root: replaceAll() of a bounded character-class repeat, compiled on its own.")
  private String charClassRepeatReplaceFastPath(
      String replacement, int limit, CharClassRepeat repeat) {
    if (!enginePathOptions().charClassReplacementFastPath()
        || !parentPattern.capturesAdmitFastPaths()
        || repeat.min() == 0) {
      return null;
    }
    DiagnosticOperation activeDiagnostics = diagnosticOperation;
    DiagnosticAccumulator accumulator =
        activeDiagnostics == null ? null : activeDiagnostics.accumulator();
    if (accumulator != null) {
      accumulator.participate(MatchStrategy.CHARACTER_CLASS, StrategyRole.CANDIDATE_VERIFICATION);
    }
    int textLen = text.length();
    int pos = searchFrom;
    int appendPos = searchFrom;
    int matchesFound = 0;
    String repText = null;
    StringBuilder sb = null;
    int firstMatchStart = -1;
    int firstMatchEnd = -1;

    while (pos < textLen && matchesFound < limit) {
      long found = repeat.find(text, pos);
      if (found == CharClassRepeat.NO_MATCH) {
        break;
      }
      int matchStart = CharClassRepeat.unpackStart(found);
      int matchEnd = CharClassRepeat.unpackEnd(found);
      if (matchesFound == 0) {
        firstMatchStart = matchStart;
        firstMatchEnd = matchEnd;
        ReplacementSegment[] compiledTemplate;
        LazyTemplate template = replacementTemplate(replacement);
        try {
          compiledTemplate = template.get();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
          applyGroupZeroMatchResult(firstMatchStart, firstMatchEnd);
          throw e;
        }
        if (compiledTemplate.length != 1
            || !(compiledTemplate[0] instanceof ReplacementSegment.Literal literalSeg)) {
          clearCurrentResult();
          return null;
        }
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.CLASS_RUN);
        }
        applyGroupZeroMatchResult(firstMatchStart, firstMatchEnd);
        repText = literalSeg.text();
      }
      if (sb == null) {
        sb = new StringBuilder(textLen);
      }
      sb.append(text, appendPos, matchStart);
      sb.append(repText);
      appendPos = matchEnd;
      pos = matchEnd;
      matchesFound++;
    }

    if (sb == null) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.CLASS_RUN);
      }
      if (accumulator != null) {
        accumulator.boundary(MatchStrategy.CHARACTER_CLASS);
      }
      applyFailedMatchResult();
      return text;
    }

    aux().appendPos = appendPos;
    sb.append(text, appendPos, textLen);
    if (limit == 1) {
      applyGroupZeroMatchResult(firstMatchStart, firstMatchEnd);
    } else {
      previousMatchEnd = appendPos;
      searchFrom = appendPos;
      applyFailedMatchResult();
    }
    if (accumulator != null) {
      accumulator.boundary(MatchStrategy.CHARACTER_CLASS);
      accumulator.matchCount(matchesFound);
    }
    return sb.toString();
  }

  /**
   * Implements a non-terminal append-and-replace step. Appends the text between the previous append
   * position and the current match, followed by the processed replacement string.
   *
   * <p>The replacement string may contain references to captured groups: {@code $0}, {@code $1},
   * etc. for numbered groups, and {@code ${name}} for named groups. Use {@code \\} for a literal
   * backslash and {@code \$} for a literal dollar sign.
   *
   * <p>If the replacement string is malformed or names a group that does not exist, an {@link
   * IllegalArgumentException} is thrown and {@code sb} is left unchanged. If it refers to a group
   * number that does not exist, an {@link IndexOutOfBoundsException} is thrown, and {@code sb} may
   * already contain the text preceding the match and the replacement expanded up to the invalid
   * reference.
   *
   * @param sb the target string builder
   * @param replacement the replacement string
   * @return this matcher
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   * @throws IllegalArgumentException if the replacement string is malformed or refers to a named
   *     group that does not exist
   * @throws IndexOutOfBoundsException if the replacement string refers to a group number that does
   *     not exist
   */
  public Matcher appendReplacement(StringBuilder sb, String replacement) {
    modCount++;
    checkMatch();
    // The replacement is validated while it is expanded. As in the JDK, only an
    // IllegalArgumentException rolls back the partial output; other exceptions leave it in place.
    int restoreLength = sb.length();
    try {
      sb.append(text, appendPos(), start());
      appendReplacementBody(sb, replacement);
    } catch (IllegalArgumentException e) {
      sb.setLength(restoreLength);
      throw e;
    }
    aux().appendPos = end();
    return this;
  }

  /**
   * Implements a terminal append-and-replace step. Appends the remaining input text after the last
   * match to the string builder.
   *
   * @param sb the target string builder
   * @return the string builder
   */
  public StringBuilder appendTail(StringBuilder sb) {
    sb.append(text, appendPos(), text.length());
    return sb;
  }

  /**
   * Implements a non-terminal append-and-replace step using the legacy {@link StringBuffer} class.
   * This method behaves identically to {@link #appendReplacement(StringBuilder, String)}.
   *
   * @param sb the target string buffer
   * @param replacement the replacement string
   * @return this matcher
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   */
  public Matcher appendReplacement(StringBuffer sb, String replacement) {
    modCount++;
    checkMatch();
    // Build into a temporary StringBuilder, then transfer to the StringBuffer.
    StringBuilder tmp = new StringBuilder();
    tmp.append(text, appendPos(), start());
    appendReplacementBody(tmp, replacement);
    sb.append(tmp);
    aux().appendPos = end();
    return this;
  }

  /**
   * Implements a terminal append-and-replace step using the legacy {@link StringBuffer} class.
   * Appends the remaining input text after the last match to the string buffer.
   *
   * @param sb the target string buffer
   * @return the string buffer
   */
  public StringBuffer appendTail(StringBuffer sb) {
    sb.append(text, appendPos(), text.length());
    return sb;
  }

  // ---------------------------------------------------------------------------
  // State management
  // ---------------------------------------------------------------------------

  /**
   * Resets this matcher, discarding all match information and setting the search position to the
   * beginning of the input.
   *
   * @return this matcher
   */
  public Matcher reset() {
    modCount++;
    resetStateForCurrentInput();
    return this;
  }

  /**
   * Resets this matcher with a new input sequence.
   *
   * @param input the new input character sequence
   * @return this matcher
   */
  public Matcher reset(CharSequence input) {
    this.inputSequence = input;
    invalidateInputDependentCaches();
    return reset();
  }

  /**
   * Sets the limits of this matcher's region. The region is the part of the input sequence that
   * will be searched to find a match. Invoking this method resets the matcher and sets the region
   * to start at the character specified by the {@code start} parameter and end at the character
   * specified by the {@code end} parameter.
   *
   * @param start the index to start searching at (inclusive)
   * @param end the index to end searching at (exclusive)
   * @return this matcher
   * @throws IndexOutOfBoundsException if start or end is less than zero, if end is greater than the
   *     length of the input sequence, or if start is greater than end
   */
  public Matcher region(int start, int end) {
    int len = getTextLength();
    if (start < 0 || start > len) {
      throw new IndexOutOfBoundsException("start=" + start + ", length=" + len);
    }
    if (end < 0 || end > len) {
      throw new IndexOutOfBoundsException("end=" + end + ", length=" + len);
    }
    if (start > end) {
      throw new IndexOutOfBoundsException("start=" + start + " > end=" + end);
    }
    modCount++;
    resetStateForRegion(start, end);
    return this;
  }

  /**
   * Reports the start index of this matcher's region. Searches by this matcher are limited to
   * finding matches within {@link #regionStart()} (inclusive) and {@link #regionEnd()} (exclusive).
   *
   * @return the starting point of this matcher's region
   */
  public int regionStart() {
    return regionStart;
  }

  /**
   * Reports the end index (exclusive) of this matcher's region. Searches by this matcher are
   * limited to finding matches within {@link #regionStart()} (inclusive) and {@link #regionEnd()}
   * (exclusive).
   *
   * @return the ending point of this matcher's region
   */
  public int regionEnd() {
    return regionEnd;
  }

  /**
   * Returns an unmodifiable map of named capturing groups to their 1-based group indices. This
   * method overrides the default {@link java.util.regex.MatchResult#namedGroups()} method which
   * throws {@link UnsupportedOperationException}.
   *
   * @return an unmodifiable map from group names to group numbers
   */
  @Override
  public Map<String, Integer> namedGroups() {
    return parentPattern.namedGroups();
  }

  /**
   * Returns the pattern that is interpreted by this matcher.
   *
   * @return the pattern for which this matcher was created
   */
  public Pattern pattern() {
    return parentPattern;
  }

  @Override
  public String toString() {
    String lastMatch = "";
    if (deferredFind) {
      resolveDeferredFind(false);
    }
    if (hasMatch && groups[0] >= 0 && groups[1] >= groups[0]) {
      lastMatch = text.substring(groups[0], groups[1]);
    }
    return "org.safere.Matcher[pattern="
        + parentPattern.pattern()
        + " region="
        + regionStart
        + ","
        + regionEnd
        + " lastmatch="
        + lastMatch
        + "]";
  }

  /**
   * Changes the {@link Pattern} that this {@code Matcher} uses to find matches. This method causes
   * this matcher to lose information about the groups of the last match. The matcher's position in
   * the input is maintained.
   *
   * @param newPattern the new pattern used by this matcher
   * @return this matcher
   * @throws IllegalArgumentException if newPattern is null
   */
  public Matcher usePattern(Pattern newPattern) {
    if (newPattern == null) {
      throw new IllegalArgumentException("Pattern cannot be null");
    }
    modCount++;
    boolean preservedGroupZero = hasMatch;
    if (hasMatch) {
      if (!groupZeroResolved) {
        resolveMatchBounds();
      }
      int prevStart = groups[0];
      int prevEnd = groups[1];
      searchFrom = prevEnd;
      if (prevStart == prevEnd && searchFrom < regionEnd) {
        searchFrom++;
      }
      this.parentPattern = newPattern;
      this.groups = new int[2 * newPattern.prog().numCaptures()];
      Arrays.fill(this.groups, -1);
      this.groups[0] = prevStart;
      this.groups[1] = prevEnd;
      clearDeferredCaptureState();
    } else {
      this.parentPattern = newPattern;
      this.groups = new int[2 * newPattern.prog().numCaptures()];
      clearCurrentResult();
    }
    invalidatePatternCaches();
    if (aux != null) {
      aux.replacementNeedsCaptures = false;
    }
    if (preservedGroupZero) {
      Pattern.diagnostics().onIntentionalDivergence(IntentionalDivergence.USE_PATTERN_GROUP_ZERO);
    }
    return this;
  }

  /**
   * Sets the transparency of region bounds for this matcher. Transparent bounds allow lookaround
   * assertions to see beyond the region boundaries. Since SafeRE does not support lookaround
   * assertions, this method stores the flag but it has no effect on matching behavior.
   *
   * @param b a boolean indicating whether to use transparent bounds
   * @return this matcher
   */
  public Matcher useTransparentBounds(boolean b) {
    preserveResultAcrossBoundsChange();
    if (transparentBounds != b) {
      clearFindTail();
    }
    transparentBounds = b;
    return this;
  }

  /**
   * Returns whether this matcher is using transparent bounds.
   *
   * @return {@code true} if this matcher is using transparent bounds, {@code false} otherwise
   */
  public boolean hasTransparentBounds() {
    return transparentBounds;
  }

  /**
   * Sets the anchoring of region bounds for this matcher. Anchoring bounds cause {@code ^} and
   * {@code $} to match at the region boundaries rather than at the start and end of the entire
   * input. This is the default behavior.
   *
   * @param b a boolean indicating whether to use anchoring bounds
   * @return this matcher
   */
  public Matcher useAnchoringBounds(boolean b) {
    preserveResultAcrossBoundsChange();
    if (anchoringBounds != b) {
      clearFindTail();
    }
    anchoringBounds = b;
    return this;
  }

  /**
   * Returns whether this matcher is using anchoring bounds.
   *
   * @return {@code true} if this matcher is using anchoring bounds, {@code false} otherwise
   */
  public boolean hasAnchoringBounds() {
    return anchoringBounds;
  }

  /**
   * Returns the match state of this matcher as a {@link MatchResult}. The result is independent of
   * this matcher; subsequent operations on this matcher will not affect the returned result.
   *
   * @return a {@link MatchResult} with the state of this matcher
   * @throws IllegalStateException if no match has yet been attempted, or if the previous match
   *     operation failed
   */
  public MatchResult toMatchResult() {
    if (hasMatch) {
      if (parentPattern.numGroups() > 0) {
        recordInnerCaptureDemand();
      }
      resolveCaptures();
    }
    return new SnapshotMatchResult(
        hasMatch ? groups.clone() : null,
        text,
        groupCount(),
        parentPattern.namedGroups(),
        hasMatch);
  }

  // ---------------------------------------------------------------------------
  // Internals
  // ---------------------------------------------------------------------------

  private void resolveMatchBounds() {
    if (deferredFind) {
      resolveDeferredFind(true);
    } else if (!groupZeroResolved) {
      resolveCaptures();
    }
  }

  private void resolveDeferredFind(boolean recordBoundsDemand) {
    // The exact engine sees the same full input, search lower bound, and sizing hint as an eager
    // find. Continuing the search comes through here too. A diagnostic rendering resolves the
    // current match without changing the search policy for subsequent finds.
    findBoundsObserved |= recordBoundsDemand;
    // This match was produced without diagnostics. A later operation may already have started
    // recording its own diagnostics by the time it needs the previous match's bounds.
    DiagnosticOperation nextOperation = diagnosticOperation;
    diagnosticOperation = null;
    try {
      InputScanner scanner = activeScanner();
      Prog prog = parentPattern.prog();
      boolean matched =
          resolveDeferredFindWithDfa(scanner, prog)
              || selectFindWithExactEngine(scanner, deferredMatchStart, true, deferredMatchEnd);
      deferredFind = false;
      if (matched) {
        prepareFindTailMemo(groups[1]);
      }
    } finally {
      diagnosticOperation = nextOperation;
    }
  }

  private boolean resolveDeferredFindWithDfa(InputScanner scanner, Prog prog) {
    if (!enginePathOptions().dfa()
        || !parentPattern.dfaGroupZeroReliable()
        || deferredMatchEnd <= deferredMatchStart) {
      return false;
    }
    if (prog.anchorStart()) {
      return applyDeferredMatchResult(
          deferredMatchStart, deferredMatchEnd, prog.numCaptures(), true, false);
    }
    if (!canUseReverseDfa()) {
      return false;
    }
    Dfa revDfa = reverseDfa();
    if (revDfa == null) {
      return false;
    }
    Dfa.SearchResult revResult =
        searchReverseDfa(revDfa, scanner, deferredMatchEnd, deferredMatchStart, true, true);
    if (revResult == null || !revResult.matched() || revResult.ambiguous()) {
      return false;
    }
    int matchStart = revResult.pos();
    if (prog.hasTextAnchor()) {
      Dfa.SearchResult exactEnd = searchForwardDfa(dfa(false), scanner, matchStart, true, false);
      if (exactEnd == null || !exactEnd.matched()) {
        return false;
      }
      return applyDeferredMatchResult(matchStart, exactEnd.pos(), prog.numCaptures(), true, false);
    }
    return applyDeferredMatchResult(matchStart, deferredMatchEnd, prog.numCaptures(), true, false);
  }

  /**
   * Resolves deferred capture groups. Called lazily when the user accesses any inner group (e.g.,
   * {@code group(1)}, {@code start(1)}), needs a full snapshot ({@code toMatchResult()}), or
   * applies a replacement template referencing inner groups.
   *
   * <p>Both fixed-offset derivation and the engine fallback rely on exact deferred group-zero
   * bounds (the same leftmost-first bounds {@code start(0)} and {@code end(0)} already report).
   * When {@link FixedOffsetCaptures} applies for the active representation, all registers are
   * derived arithmetically from those bounds without reading the input or running a capture engine
   * (charging zero work). Otherwise, runs the submatch engine (OnePass or BitState/NFA) anchored at
   * the DFA-determined match start and bounded by the DFA's exact leftmost-first match end. OnePass
   * is required to end at that bound ({@code endMatch=true}); BitState and NFA may run with {@code
   * deferredEndMatch=false} for {@code find()} and still finish at the same leftmost-first end
   * (e.g., {@code (fo|foo)} matching {@code "fo"}), while {@code matches()} requires the search to
   * cover the whole input.
   */
  private void resolveCaptures() {
    if (capturesResolved) {
      return;
    }
    if (deferredFind) {
      resolveDeferredFind(true);
      if (capturesResolved) {
        return;
      }
    }
    if (!deferredInRegion) {
      resolveCapturesOnActiveInput();
    } else {
      resolveRegionCaptures();
    }
  }

  private void resolveCapturesOnActiveInput() {
    if (!tryDeriveFixedOffsetCaptures(textScanner instanceof Utf8InputScanner)) {
      resolveCapturesOnInput(activeScanner());
    }
  }

  private void resolveRegionCaptures() {
    MatcherAuxState state = aux;
    InputScanner regionScanner = state.deferredRegionScanner;
    int offset = state.deferredRegionOffset;
    if (!tryDeriveFixedOffsetCaptures(regionScanner instanceof Utf8InputScanner)) {
      resolveCapturesOnInput(regionScanner);
    }
    for (int i = 0; i < groups.length; i++) {
      if (groups[i] >= 0) {
        groups[i] += offset;
      }
    }
    deferredInRegion = false;
    state.deferredRegionScanner = null;
    state.deferredRegionOffset = 0;
  }

  private boolean tryDeriveFixedOffsetCaptures(boolean utf8) {
    // Fixed-offset captures follow from exact group-zero bounds; no engine pass or input reads.
    FixedOffsetCaptures fixed = parentPattern.fixedOffsetCaptures();
    if (fixed != FixedOffsetCaptures.NONE
        && groupZeroResolved
        && fixed.derive(utf8, deferredMatchStart, deferredMatchEnd, groups)) {
      diagnosticCapture(MatchStrategy.FIXED_OFFSET);
      capturesResolved = true;
      return true;
    }
    return false;
  }

  @SuppressWarnings("ReferenceEquality")
  private void resolveCapturesOnInput(InputScanner scanner) {
    if (capturesResolved) {
      return;
    }
    Prog prog = parentPattern.prog();
    // Search anchored at matchStart, bounded by matchEnd, to extract inner capture groups.
    // The DFA sandwich has already determined group(0) bounds; this pass fills in the inner
    // captures within that range.
    //
    // Prefer OnePass when available — it's a single deterministic pass with no bitmap or job
    // stack overhead. Pattern.canOnePassSubmatch() already excludes nullable alternations,
    // grapheme programs, and disabled OnePass options. Lazy quantifiers are allowed: OnePass must
    // end at deferredMatchEnd, and a one-pass program has at most one path to it.
    int[] result = null;
    OnePass onePass = parentPattern.onePassForSubmatch();
    if (onePass != null) {
      int ncap = 2 * Math.max(prog.numCaptures(), 1);
      if (onePassScratchCap == null || onePassScratchCap.length < ncap) {
        onePassScratchCap = new int[ncap];
      }
      result =
          onePass.search(
              scanner,
              deferredMatchStart,
              deferredMatchEnd,
              true,
              prog.numCaptures(),
              groups,
              onePassScratchCap);
      if (result != null) {
        diagnosticCapture(MatchStrategy.ONE_PASS);
      }
    }
    if (result == null) {
      if (parentPattern.wholeInputGreedyLeading()) {
        result = searchWholeInputCaptures(prog, scanner);
      } else {
        boolean savedCaptureSearch = diagnosticCaptureSearch;
        diagnosticCaptureSearch = true;
        try {
          result =
              searchWithBitStateOrNfa(
                  prog,
                  scanner,
                  deferredMatchStart,
                  deferredMatchEnd,
                  deferredMatchEnd,
                  true,
                  false,
                  deferredEndMatch,
                  prog.numCaptures(),
                  true,
                  groups);
        } finally {
          diagnosticCaptureSearch = savedCaptureSearch;
        }
      }
    }
    if (result != null && result != groups) {
      groups = result;
    }
    capturesResolved = true;
    groupZeroResolved = true;
  }

  private int[] searchWholeInputCaptures(Prog prog, InputScanner scanner) {
    int captureStart = narrowWholeInputCaptureStart(scanner);
    int[] result;
    boolean savedCaptureSearch = diagnosticCaptureSearch;
    diagnosticCaptureSearch = true;
    try {
      result =
          searchWithBitStateOrNfa(
              prog,
              scanner,
              captureStart,
              deferredMatchEnd,
              deferredMatchEnd,
              true,
              false,
              deferredEndMatch,
              prog.numCaptures(),
              true,
              groups);
      if (result == null && captureStart != deferredMatchStart) {
        captureStart = deferredMatchStart;
        result =
            searchWithBitStateOrNfa(
                prog,
                scanner,
                deferredMatchStart,
                deferredMatchEnd,
                deferredMatchEnd,
                true,
                false,
                deferredEndMatch,
                prog.numCaptures(),
                true,
                groups);
      }
    } finally {
      diagnosticCaptureSearch = savedCaptureSearch;
    }
    if (result != null && captureStart != deferredMatchStart) {
      result[0] = deferredMatchStart;
      result[1] = deferredMatchEnd;
    }
    return result;
  }

  private int narrowWholeInputCaptureStart(InputScanner scanner) {
    if (deferredEndMatch
        || deferredMatchEnd != scanner.length()
        || deferredMatchEnd - deferredMatchStart < 64
        || (!deferredInRegion && (transparentBounds || !anchoringBounds))
        || !enginePathOptions().reverseDfa()
        || !canUseReverseDfa()) {
      return deferredMatchStart;
    }
    Dfa revDfa = reverseDfa();
    if (revDfa == null) {
      return deferredMatchStart;
    }
    DiagnosticAccumulator diagnostics = diagnosticsAccumulator();
    if (diagnostics != null) {
      diagnostics.incrementReverseDfaSearchCount();
    }
    Dfa.SearchResult rev =
        revDfa.doSearchReverse(scanner, deferredMatchEnd, deferredMatchStart, true, false);
    if (rev != null
        && rev.matched()
        && !rev.ambiguous()
        && rev.pos() > deferredMatchStart
        && scanner.isCodePointBoundary(rev.pos())) {
      return rev.pos();
    }
    return deferredMatchStart;
  }

  private void resolveCapturesBeforeRestoringRegion() {
    // Deferred captures must be replayed against the same opaque region view that produced the
    // match. Restoring the full input first would change empty-width assertion semantics at the
    // region boundaries. The replay also reads regionStart/regionEnd when building its assertion
    // context, so those bounds must use the substituted input's coordinates until replay finishes.
    if (hasMatch && !capturesResolved) {
      int savedRegionStart = regionStart;
      int savedRegionEnd = regionEnd;
      regionStart = 0;
      regionEnd = activeScanner().length();
      try {
        resolveCaptures();
      } finally {
        regionStart = savedRegionStart;
        regionEnd = savedRegionEnd;
      }
    }
  }

  private InputScanner activeScanner() {
    if (textScanner == null) {
      textScanner = new StringInputScanner(text);
    }
    return textScanner;
  }

  private void checkMatch() {
    if (resultStatus != ResultStatus.MATCHED) {
      throw new IllegalStateException("No match found");
    }
  }

  /**
   * Resolves a group name for the named-group accessors. As in the JDK, a missing match is reported
   * before an unknown name.
   */
  private int matchedGroupIndex(String name) {
    Objects.requireNonNull(name, "Group name");
    checkMatch();
    Integer idx = parentPattern.namedGroups().get(name);
    if (idx == null) {
      throw new IllegalArgumentException("No group with name <" + name + ">");
    }
    return idx;
  }

  private void checkGroup(int group) {
    if (group < 0 || group > groupCount()) {
      throw new IndexOutOfBoundsException(
          "No group " + group + " (groupCount=" + groupCount() + ")");
    }
  }

  private void checkConcurrentModification(int expectedModCount) {
    if (modCount != expectedModCount) {
      throw new ConcurrentModificationException();
    }
  }

  /**
   * Processes a replacement string and appends the result to {@code sb}. Handles {@code $0}, {@code
   * $1}, {@code ${name}}, {@code \\} (literal backslash), and {@code \$} (literal dollar).
   */
  @MaxBytecodeSize(value = 410, reason = "Entry: appendReplacement(), once per call.")
  private void appendReplacementBody(StringBuilder sb, String replacement) {
    if (isSimpleReplacement(replacement)) {
      sb.append(replacement);
      return;
    }
    int i = 0;
    while (i < replacement.length()) {
      char c = replacement.charAt(i);
      if (c == '\\') {
        i++;
        if (i >= replacement.length()) {
          throw new IllegalArgumentException("Trailing backslash in replacement string");
        }
        sb.append(replacement.charAt(i));
        i++;
      } else if (c == '$') {
        i++;
        if (i >= replacement.length()) {
          throw new IllegalArgumentException("Trailing dollar sign in replacement string");
        }
        if (replacement.charAt(i) == '{') {
          // Named group reference: ${name}
          i++;
          int nameStart = i;
          while (i < replacement.length() && replacement.charAt(i) != '}') {
            i++;
          }
          if (i >= replacement.length()) {
            throw new IllegalArgumentException("Missing closing '}' in replacement string");
          }
          String name = replacement.substring(nameStart, i);
          i++; // skip '}'
          Integer idx = parentPattern.namedGroups().get(name);
          if (idx == null) {
            throw new IllegalArgumentException("No group with name <" + name + ">");
          }
          int g = idx;
          int start = start(g);
          int end = end(g);
          if (start >= 0 && end >= 0) {
            sb.append(text, start, end);
          }
        } else if (isAsciiDigit(replacement.charAt(i))) {
          // Numeric group reference: $0, $1, $12, etc.
          NumericGroupReference groupRef = parseNumericGroupReference(replacement, i, groupCount());
          int groupIdx = groupRef.groupNum();
          i = groupRef.end();
          int start = start(groupIdx);
          int end = end(groupIdx);
          if (start >= 0 && end >= 0) {
            sb.append(text, start, end);
          }
        } else {
          throw new IllegalArgumentException("Invalid group reference in replacement string");
        }
      } else {
        sb.append(c);
        i++;
      }
    }
  }

  /** A snapshot of a match result, independent of the matcher that created it. */
  private static final class SnapshotMatchResult implements MatchResult {

    private final int[] groups;
    private final String text;
    private final int groupCount;
    private final Map<String, Integer> namedGroups;
    private final boolean hasMatch;

    SnapshotMatchResult(
        int[] groups,
        String text,
        int groupCount,
        Map<String, Integer> namedGroups,
        boolean hasMatch) {
      this.groups = groups;
      this.text = text;
      this.groupCount = groupCount;
      this.namedGroups = Collections.unmodifiableMap(namedGroups);
      this.hasMatch = hasMatch;
    }

    @Override
    public boolean hasMatch() {
      return hasMatch;
    }

    @Override
    public int start() {
      return start(0);
    }

    @Override
    public int start(int group) {
      checkMatch();
      validateGroup(group);
      return groups[2 * group];
    }

    @Override
    public int start(String name) {
      return start(groupIndex(name));
    }

    @Override
    public int end() {
      return end(0);
    }

    @Override
    public int end(int group) {
      checkMatch();
      validateGroup(group);
      return groups[2 * group + 1];
    }

    @Override
    public int end(String name) {
      return end(groupIndex(name));
    }

    @Override
    public String group() {
      return group(0);
    }

    @Override
    public String group(int group) {
      checkMatch();
      int s = start(group);
      int e = end(group);
      if (s == -1) {
        return null;
      }
      return text.substring(s, e);
    }

    @Override
    public String group(String name) {
      return group(groupIndex(name));
    }

    @Override
    public int groupCount() {
      return groupCount;
    }

    @Override
    public Map<String, Integer> namedGroups() {
      return namedGroups;
    }

    private int groupIndex(String name) {
      Objects.requireNonNull(name, "Group name");
      Integer idx = namedGroups.get(name);
      if (idx == null) {
        throw new IllegalArgumentException("No group with name <" + name + ">");
      }
      return idx;
    }

    private void validateGroup(int group) {
      if (group < 0 || group > groupCount) {
        throw new IndexOutOfBoundsException(
            "No group " + group + " (groupCount=" + groupCount + ")");
      }
    }

    private void checkMatch() {
      if (!hasMatch) {
        throw new IllegalStateException("No match found");
      }
    }
  }

  /** Returns a lazily compiled template for {@code replacement} against this matcher's pattern. */
  private LazyTemplate replacementTemplate(String replacement) {
    return new LazyTemplate(replacement, groupCount(), parentPattern.namedGroups());
  }

  private static final class LazyTemplate {
    private final String replacement;
    private final int maxGroup;
    private final Map<String, Integer> namedGroups;
    private ReplacementSegment[] value;
    private Boolean needsCaptures;

    LazyTemplate(String replacement, int maxGroup, Map<String, Integer> namedGroups) {
      this.replacement = replacement;
      this.maxGroup = maxGroup;
      this.namedGroups = namedGroups;
    }

    boolean needsCaptures() {
      if (needsCaptures == null) {
        needsCaptures = computeNeedsCaptures();
      }
      return needsCaptures;
    }

    private boolean computeNeedsCaptures() {
      if (replacement == null) {
        return false;
      }
      int len = replacement.length();
      int i = 0;
      while (i < len) {
        char c = replacement.charAt(i);
        if (c == '\\') {
          i += 2;
        } else if (c == '$') {
          i++;
          if (i >= len) {
            continue;
          }
          char next = replacement.charAt(i);
          if (next == '{') {
            return true;
          } else if (isAsciiDigit(next)) {
            NumericGroupReference groupRef = parseNumericGroupReference(replacement, i, maxGroup);
            if (groupRef.groupNum() > 0) {
              return true;
            }
            i = groupRef.end();
          } else {
            i++;
          }
        } else {
          i++;
        }
      }
      return false;
    }

    ReplacementSegment[] get() {
      if (value == null) {
        value = compileReplacementTemplate(replacement, maxGroup, namedGroups);
      }
      return value;
    }
  }

  private static final class DfaMatchCursor {
    private int pos;
    private final boolean repeated;

    DfaMatchCursor(int pos, boolean repeated) {
      this.pos = pos;
      this.repeated = repeated;
    }
  }

  static final class SplitBuffer {
    /** Alternating (start, end) match positions. */
    int[] array = new int[32];

    int size = 0;

    void add(int start, int end) {
      if (size + 2 > array.length) {
        array = Arrays.copyOf(array, array.length * 2);
      }
      array[size++] = start;
      array[size++] = end;
    }
  }

  @MaxBytecodeSize(
      value = 325,
      reason = "Inlining into Pattern.split lets a rejected input avoid allocating match state.")
  int findSplitPositions(int limit, SplitBuffer buffer) {
    if (cannotMatchLength(text.length())) {
      return 0;
    }
    if (parentPattern.prog().hasPreviousMatchEnd()) {
      // Splitting must retain the previous match boundary between delimiter searches.
      while (find()) {
        if (limit > 0 && buffer.size / 2 >= limit - 1) {
          break;
        }
        if (!groupZeroResolved) {
          resolveMatchBounds();
        }
        if (buffer.size == 0 && groups[0] == 0 && groups[1] == 0) {
          continue;
        }
        buffer.add(groups[0], groups[1]);
      }
      return buffer.size / 2;
    }
    StringLiteralSearch.Plan literalSearchPlan = parentPattern.literalSearchPlan();
    if (literalSearchPlan != null
        && !literalSearchPlan.literal().isEmpty()
        && !parentPattern.prog().anchorStart()) {
      return findLiteralSplitPositions(literalSearchPlan, limit, buffer);
    }
    int firstEndAnchoredStart = probeFirstSplitDelimiter(false);
    if (firstEndAnchoredStart == -1) {
      return 0;
    }
    return collectSplitPositions(limit, buffer, firstEndAnchoredStart);
  }

  private int collectSplitPositions(int limit, SplitBuffer buffer, int firstEndAnchoredStart) {
    int last = 0;
    int searchFrom = 0;
    int textLen = text.length();
    // This loop has its own search position, so it starts and leaves the backoff state neutral.
    startBackoff = AdaptiveBackoff.NEUTRAL;
    literalDenseHint = false;
    resetLiteralSetFallback();

    while (searchFrom <= textLen) {
      long packed = findNextMatchPacked(searchFrom, firstEndAnchoredStart);
      firstEndAnchoredStart = END_ANCHORED_START_UNKNOWN;
      if (packed == -1L) {
        break;
      }
      int start = unpackStart(packed);
      int end = unpackEnd(packed);

      if (limit > 0 && (buffer.size / 2) >= limit - 1) {
        break;
      }

      if (last == 0 && start == 0 && end == 0) {
        searchFrom = 1;
        continue;
      }

      buffer.add(start, end);
      last = end;
      searchFrom = nextSplitSearchPosition(start, end);
    }
    startBackoff = AdaptiveBackoff.NEUTRAL;
    literalDenseHint = false;
    resetLiteralSetFallback();
    return buffer.size / 2;
  }

  private int findLiteralSplitPositions(
      StringLiteralSearch.Plan plan, int limit, SplitBuffer buffer) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LIT);
    }
    int literalLength = plan.literal().length();
    int maxMatches = limit > 0 ? limit - 1 : Integer.MAX_VALUE;
    int searchFrom = 0;
    boolean shortGap = false;
    while (buffer.size / 2 < maxMatches) {
      int start =
          shortGap ? plan.indexOfAfterShortGap(text, searchFrom) : plan.indexOf(text, searchFrom);
      if (start < 0) {
        break;
      }
      shortGap = start - searchFrom < StringLiteralSearch.DENSE_GAP_THRESHOLD;
      int end = start + literalLength;
      buffer.add(start, end);
      searchFrom = end;
    }
    return buffer.size / 2;
  }

  private int probeFirstSplitDelimiter(boolean incremental) {
    if (cannotMatchLength(text.length())) {
      return -1;
    }
    if (parentPattern.prog().anchorStart()) {
      return END_ANCHORED_START_UNKNOWN;
    }
    // As in replaceImpl, try the end-anchored search before the reject prefilter.
    int start = parentPattern.endAnchoredSearchStart(activeScanner(), 0, true, null);
    RejectPrefilter filter = parentPattern.findPlan().stringReject();
    if (start < -1 && filter != null && text != null && !reverseInnerSearchRunsFrom(0)) {
      boolean rejected =
          incremental
              ? filter.canRejectBeforeSplitStream(text, enginePathOptions())
              : filter.canReject(text, null, 0, enginePathOptions());
      if (rejected) {
        return -1;
      }
    }
    return start;
  }

  private static int nextSplitSearchPosition(int start, int end) {
    return start == end ? end + 1 : end;
  }

  static final int SPLIT_STREAM_CHARACTERISTICS = Spliterator.ORDERED | Spliterator.NONNULL;

  Spliterator<String> splitSpliterator() {
    splitStream = true;
    return new SplitSpliterator();
  }

  private final class SplitSpliterator implements Spliterator<String> {
    private final boolean usesPreviousMatch = parentPattern.prog().hasPreviousMatchEnd();
    private int searchPosition;
    private int previousDelimiterEnd;
    private int emptyTokens;
    private int nextTokenStart;
    private int nextTokenEnd = -1;
    private boolean exhausted;

    @Override
    public boolean tryAdvance(Consumer<? super String> action) {
      requireNonNull(action);
      if (nextTokenEnd < 0 && (exhausted || !prepareNextToken())) {
        return false;
      }
      if (emptyTokens > 0) {
        emptyTokens--;
        action.accept("");
      } else {
        String token = text.substring(nextTokenStart, nextTokenEnd);
        nextTokenEnd = -1;
        action.accept(token);
      }
      return true;
    }

    private boolean prepareNextToken() {
      while (true) {
        long delimiter = nextDelimiter();
        if (delimiter == -1L) {
          exhausted = true;
          // With no delimiter, the input is one token, even if it is empty.
          if (previousDelimiterEnd == 0 || previousDelimiterEnd < text.length()) {
            nextTokenStart = previousDelimiterEnd;
            nextTokenEnd = text.length();
            return true;
          }
          return false;
        }
        int start = unpackStart(delimiter);
        int end = unpackEnd(delimiter);
        if (!usesPreviousMatch) {
          searchPosition = nextSplitSearchPosition(start, end);
        }
        if (end == 0) {
          // A zero-width delimiter at the start advances the search without emitting a token.
          continue;
        }
        int tokenStart = previousDelimiterEnd;
        previousDelimiterEnd = end;
        if (start > tokenStart) {
          nextTokenStart = tokenStart;
          nextTokenEnd = start;
          return true;
        }
        // Emit this run only if a later nonempty token proves it is not trailing.
        emptyTokens++;
      }
    }

    private long nextDelimiter() {
      if (usesPreviousMatch) {
        return find() ? packPositions(groups[0], groups[1]) : -1L;
      }
      int probe = searchPosition == 0 ? probeFirstSplitDelimiter(true) : END_ANCHORED_START_UNKNOWN;
      long packed = probe == -1 ? -1L : findNextMatchPacked(searchPosition, probe);
      if (packed == -1L) {
        clearFindTail();
      }
      return packed;
    }

    @Override
    public Spliterator<String> trySplit() {
      // Splitting this cursor would require reading tokens ahead of demand.
      return null;
    }

    @Override
    public long estimateSize() {
      return Long.MAX_VALUE;
    }

    @Override
    public int characteristics() {
      return SPLIT_STREAM_CHARACTERISTICS;
    }
  }

  /** Marks that {@link #findNextMatchPacked} has not yet probed from the input end. */
  private static final int END_ANCHORED_START_UNKNOWN = Integer.MIN_VALUE;

  /** {@link #endAnchoredSplitMatch} found no match from the end; continue the ordinary search. */
  private static final long END_ANCHORED_UNRESOLVED = Long.MIN_VALUE;

  /**
   * Returns the next match at or after {@code fromIndex} as packed positions, or -1.
   *
   * @param endAnchoredStart the result of {@link Pattern#endAnchoredSearchStart} from {@code
   *     fromIndex}, or {@link #END_ANCHORED_START_UNKNOWN} to probe here
   */
  @MaxBytecodeSize(
      value = 980,
      reason =
          "Loop root: split()'s search for the next delimiter, compiled on its own. Its compiled"
              + " layout is tuned, so this cap leaves about 3% of headroom. A/B split rows before"
              + " raising this.")
  private long findNextMatchPacked(int fromIndex, int endAnchoredStart) {
    InputScanner scanner = activeScanner();
    if (fromIndex > scanner.length()) {
      return -1L;
    }
    Prog prog = parentPattern.prog();
    if (prog.anchorStart() && fromIndex > 0) {
      return -1L;
    }
    EnginePathOptions options = enginePathOptions();

    // Literal fast path
    String literal = parentPattern.literalMatch();
    if (options.literalFastPaths() && literal != null) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      int idx;
      if (prog.anchorStart()) {
        // The unchecked folded comparison requires the entire literal to fit in the input.
        if (literal.length() > text.length()) {
          return -1L;
        }
        if (parentPattern.literalUnicodeFold()) {
          idx = Utf16.regionMatchesUnicodeIgnoreCase(text, 0, literal) ? 0 : -1;
        } else if (parentPattern.literalFoldCase()) {
          idx = Ascii.regionMatchesIgnoreCase(text, 0, literal, literal.length()) ? 0 : -1;
        } else {
          idx = text.startsWith(literal) ? 0 : -1;
        }
      } else if (parentPattern.literalUnicodeFold()) {
        int anchorOffset;
        char anchorLow = 0;
        char anchorHigh = 0;
        ClassHashChain classHashChain;
        PreparedMatchRunner runner = parentPattern.preparedMatchRunner(false);
        if (runner instanceof LiteralPreparedRunner literalRunner) {
          anchorOffset = literalRunner.anchorOffset();
          anchorLow = literalRunner.anchorLow();
          anchorHigh = literalRunner.anchorHigh();
          classHashChain = literalRunner.classHashChain();
        } else {
          anchorOffset = RarityOracle.rarestAsciiOnlyFoldOffset(literal, literal.length());
          if (anchorOffset >= 0) {
            char anchor = literal.charAt(anchorOffset);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          }
          MatchDescriptor descriptor = parentPattern.matchDescriptor();
          classHashChain = descriptor != null ? descriptor.classHashChain() : null;
        }
        idx =
            indexOfUnicodeIgnoreCase(
                text, literal, anchorOffset, anchorLow, anchorHigh, classHashChain, fromIndex);
      } else if (parentPattern.literalFoldCase()) {
        int anchorOffset = 0;
        char anchorLow = 0;
        char anchorHigh = 0;
        ClassHashChain classHashChain;
        PreparedMatchRunner runner = parentPattern.preparedMatchRunner(false);
        if (runner instanceof LiteralPreparedRunner literalRunner) {
          anchorOffset = literalRunner.anchorOffset();
          anchorLow = literalRunner.anchorLow();
          anchorHigh = literalRunner.anchorHigh();
          classHashChain = literalRunner.classHashChain();
        } else {
          int literalLen = literal.length();
          if (literalLen == 1) {
            char anchor = literal.charAt(0);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          } else if (literalLen > 1) {
            anchorOffset = RarityOracle.rarestAsciiOffset(literal, literalLen, true);
            char anchor = literal.charAt(anchorOffset);
            anchorLow = Ascii.toLowerCase(anchor);
            anchorHigh = Ascii.toUpperCase(anchor);
          }
          MatchDescriptor descriptor = parentPattern.matchDescriptor();
          classHashChain = descriptor != null ? descriptor.classHashChain() : null;
        }
        idx =
            indexOfIgnoreCase(
                text, literal, anchorOffset, anchorLow, anchorHigh, classHashChain, fromIndex);
      } else {
        StringLiteralSearch.Plan plan = parentPattern.literalSearchPlan();
        idx =
            literalDenseHint
                ? plan.indexOfAfterShortGap(text, fromIndex)
                : plan.indexOf(text, fromIndex);
        literalDenseHint = idx >= 0 && idx - fromIndex < StringLiteralSearch.DENSE_GAP_THRESHOLD;
      }
      if (idx < 0) {
        return -1L;
      }
      return packPositions(idx, idx + literal.length());
    }

    // Char class fast path
    CharClassScanInfo singleCharClass = parentPattern.matchDescriptor().singleCharClass();
    if (options.charClassMatchFastPaths() && singleCharClass != null) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.SINGLE_CLASS);
      }
      if (prog.anchorStart() && fromIndex > 0) {
        return -1L;
      }
      if (prog.anchorStart()) {
        if (scanner.length() == 0) {
          return -1L;
        }
        int cp = scanner.codePointAt(0);
        if (singleCharClass.contains(cp)) {
          return packPositions(0, Character.charCount(cp));
        }
        return -1L;
      }
      if (singleCharClass.isAscii()) {
        int idx = scanner.indexOfCharClass(singleCharClass, fromIndex);
        if (idx < 0) {
          return -1L;
        }
        return packPositions(idx, idx + 1);
      }
      int idx =
          scanner.indexOfCodePointClass(
              singleCharClass.ranges(),
              singleCharClass.bitmap0(),
              singleCharClass.bitmap1(),
              fromIndex,
              scanner.length());
      if (idx < 0) {
        return -1L;
      }
      int cp = text.codePointAt(idx);
      return packPositions(idx, idx + Character.charCount(cp));
    }

    // Direct delimiter scans consume their scanned prefix. Only engine searches can rescan a tail.
    startFindWork(fromIndex);
    long packed = searchSplitDelimiter(scanner, prog, options, fromIndex, endAnchoredStart);
    if (packed != -1L) {
      prepareFindTailMemo(unpackEnd(packed));
    }
    return packed;
  }

  private long searchSplitDelimiter(
      InputScanner scanner,
      Prog prog,
      EnginePathOptions options,
      int fromIndex,
      int endAnchoredStart) {
    // As in doFindCore, an end-anchored pattern can locate its next match from the input end
    // instead of scanning forward from fromIndex. Do this before start acceleration.
    boolean endAnchoredDeferred = false;
    if (!prog.anchorStart()) {
      if (endAnchoredStart == END_ANCHORED_START_UNKNOWN) {
        endAnchoredStart = parentPattern.endAnchoredSearchStart(scanner, fromIndex, true, null);
      }
      endAnchoredDeferred = endAnchoredStart == Pattern.END_ANCHORED_SEARCH_DEFERRED;
      long endAnchoredMatch = endAnchoredSplitMatch(scanner, endAnchoredStart);
      if (endAnchoredMatch != END_ANCHORED_UNRESOLVED) {
        return endAnchoredMatch;
      }
    }

    // As find() runs the reverse-inner search before doFindCore, run it before start acceleration.
    long reverseInner = reverseInnerGroupZeroBounds(fromIndex);
    if (!ReverseInnerSearch.isResume(reverseInner)) {
      return reverseInner;
    }
    int effectiveStart = (int) reverseInner;
    boolean startPositionPreselected = false;
    boolean exactCandidate = false;
    if (options.startAcceleration() && text != null && !prog.anchorStart()) {
      StringStartAccelerator accelerator = parentPattern.stringStartAccelerator();
      if (accelerator != null
          && startAccelerationAllowed(effectiveStart, parentPattern.stringStartPolicy())) {
        int idx = findNextStringStartCandidate(accelerator, effectiveStart);
        if (idx < 0) {
          return -1L;
        }
        effectiveStart = idx;
        startPositionPreselected = true;
        exactCandidate = parentPattern.stringStartPolicy().isExactMatchCandidate();
      }
    }

    // Retry a deferred reverse probe only after start acceleration narrows its work.
    if (endAnchoredDeferred) {
      long endAnchoredMatch =
          endAnchoredSplitMatch(
              scanner,
              parentPattern.endAnchoredSearchStart(scanner, effectiveStart, true, null, false));
      if (endAnchoredMatch != END_ANCHORED_UNRESOLVED) {
        return endAnchoredMatch;
      }
    }

    long bounds =
        dfaGroupZeroBounds(
            scanner, effectiveStart, startPositionPreselected, exactCandidate, false);
    if (bounds != DFA_BOUNDS_UNDECIDED) {
      return bounds;
    }

    long literalMatch = parentPattern.findLiteralAlternationAfterDfa(scanner, effectiveStart);
    if (literalMatch != LiteralAlternation.FALLBACK) {
      return literalMatch;
    }

    int nsubmatch = 1;
    int[] result =
        searchWithBitStateOrNfa(
            prog,
            scanner,
            effectiveStart,
            scanner.length(),
            scanner.length(),
            false,
            false,
            false,
            nsubmatch);
    if (result == null) {
      return -1L;
    }
    return packPositions(result[0], result[1]);
  }

  /**
   * Resolves an end-anchored probe result for {@link #findNextMatchPacked}: -1 when the probe rules
   * out any further match, the match from a candidate start, or {@link #END_ANCHORED_UNRESOLVED}
   * when the ordinary search must decide.
   */
  private long endAnchoredSplitMatch(InputScanner scanner, int endAnchoredStart) {
    if (endAnchoredStart == -1) {
      return -1L;
    }
    if (endAnchoredStart >= 0) {
      if (parentPattern.endAnchoredStartHasExactEnd(scanner)) {
        return packPositions(endAnchoredStart, scanner.length());
      }
      Dfa.SearchResult dfaResult = searchForwardEndAnchoredCandidate(scanner, endAnchoredStart);
      if (dfaResult != null) {
        return dfaResult.matched()
            ? packPositions(endAnchoredStart, dfaResult.pos())
            : END_ANCHORED_UNRESOLVED;
      }
      int[] exact =
          searchWithBitStateOrNfa(
              parentPattern.prog(),
              scanner,
              endAnchoredStart,
              endAnchoredStart,
              scanner.length(),
              true,
              false,
              false,
              1);
      if (exact != null) {
        return packPositions(endAnchoredStart, exact[1]);
      }
    }
    return END_ANCHORED_UNRESOLVED;
  }

  private static long packPositions(int start, int end) {
    return ((long) start << 32) | (end & 0xFFFFFFFFL);
  }

  private static int unpackStart(long packed) {
    return (int) (packed >>> 32);
  }

  private static int unpackEnd(long packed) {
    return (int) packed;
  }

  // ---------------------------------------------------------------------------
  // Prepared Match Runner (Fast Path Dispatch & Setup Elimination)
  // ---------------------------------------------------------------------------

  sealed interface PreparedMatchRunner
      permits LiteralPreparedRunner,
          LiteralAlternationPreparedRunner,
          SingleCharClassPreparedRunner,
          CharClassRepeatPreparedRunner,
          LazyShiftDfaPreparedRunner,
          ShiftDfaPreparedRunner,
          OnePassAnchoredPreparedRunner,
          ReverseInnerPreparedRunner,
          FallbackPreparedRunner {
    boolean find(Matcher matcher, boolean regionActive);

    boolean matches(Matcher matcher);

    boolean lookingAt(Matcher matcher);
  }

  static final class LiteralAlternationPreparedRunner implements PreparedMatchRunner {
    private final LiteralAlternation alternation;
    private final PreparedMatchRunner fallback;

    LiteralAlternationPreparedRunner(LiteralAlternation alternation, PreparedMatchRunner fallback) {
      this.alternation = alternation;
      this.fallback = fallback;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      long result;
      if (matcher.text != null) {
        result = alternation.find(matcher.text, matcher.searchFrom);
      } else if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        result = alternation.find(regionScanner, matcher.searchFrom);
      } else if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        result = alternation.find(utf8Scanner, matcher.searchFrom);
      } else {
        return fallback.find(matcher, regionActive);
      }
      if (result == LiteralAlternation.FALLBACK) {
        return fallback.find(matcher, regionActive);
      }
      if (result < LiteralAlternation.FALLBACK) {
        int from = matcher.searchFrom;
        matcher.searchFrom = LiteralAlternation.fallbackStart(result);
        try {
          return fallback.find(matcher, regionActive);
        } finally {
          matcher.searchFrom = from;
        }
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL_ALTERNATION);
      return result == LiteralAlternation.NO_MATCH
          ? matcher.applyFailedMatchResult()
          : matcher.applyGroupZeroMatchResult((int) (result >>> 32), (int) result);
    }

    @Override
    public boolean matches(Matcher matcher) {
      return fallback.matches(matcher);
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return fallback.lookingAt(matcher);
    }
  }

  static final class LiteralPreparedRunner implements PreparedMatchRunner {
    // Unicode-folded literals with more than this many non-ASCII code points delegate whole-input
    // matches()/lookingAt() to the compiled fallback engine (OnePass/DFA) so repeated non-ASCII
    // simple-fold comparisons do not binary-search the global Unicode fold table per character.
    // ASCII literals (including s/S/U+017F and k/K/U+212A) never touch the fold table in Utf16.
    private static final int MAX_DIRECT_NON_ASCII_FOLD_CODE_POINTS = 3;

    private final String literal;
    private final boolean foldCase;
    private final boolean unicodeFold;
    private final boolean delegateUnicodeMatches;
    private final StringLiteralSearch.Plan literalSearchPlan;
    private final byte[] literalUtf8;
    private final int[] failure;
    private final int[] shifts;
    private final int rareByteOffset;
    private final ClassHashChain classHashChain;
    private final int anchorOffset;
    private final char anchorLow;
    private final char anchorHigh;
    private final int matchLengthChars;
    private final int matchLengthBytes;
    private final boolean isStartAnchored;
    private final PreparedMatchRunner fallback;
    private final Utf8StartAccelerator.CaseInsensitiveLiteral utf8IgnoreCase;

    @ColdPath("Compile time.")
    LiteralPreparedRunner(
        String literal,
        boolean foldCase,
        boolean unicodeFold,
        StringLiteralSearch.Plan literalSearchPlan,
        byte[] literalUtf8,
        int[] failure,
        int[] shifts,
        int rareByteOffset,
        boolean isStartAnchored,
        PreparedMatchRunner fallback,
        ClassHashChain classHashChain,
        Utf8StartAccelerator.CaseInsensitiveLiteral utf8IgnoreCase) {
      this.literal = literal;
      this.foldCase = foldCase;
      this.unicodeFold = unicodeFold;
      this.literalSearchPlan = literalSearchPlan;
      this.literalUtf8 = literalUtf8;
      this.failure = failure;
      this.shifts = shifts;
      this.rareByteOffset = rareByteOffset;
      this.classHashChain =
          classHashChain != null
              ? classHashChain
              : (foldCase && literal != null
                  ? ClassHashChain.compileCaseInsensitive(literal)
                  : null);
      int literalLen = literal != null ? literal.length() : 0;
      this.delegateUnicodeMatches =
          unicodeFold && exceedsDirectNonAsciiFoldLimit(literal, literalLen);
      if (foldCase && literalLen > 0) {
        if (unicodeFold) {
          this.anchorOffset = RarityOracle.rarestAsciiOnlyFoldOffset(literal, literalLen);
          if (this.anchorOffset >= 0) {
            char c = literal.charAt(this.anchorOffset);
            this.anchorLow = Ascii.toLowerCase(c);
            this.anchorHigh = Ascii.toUpperCase(c);
          } else {
            this.anchorLow = 0;
            this.anchorHigh = 0;
          }
        } else if (literalLen == 1) {
          this.anchorOffset = 0;
          char c = literal.charAt(0);
          this.anchorLow = Ascii.toLowerCase(c);
          this.anchorHigh = Ascii.toUpperCase(c);
        } else {
          this.anchorOffset = RarityOracle.rarestAsciiOffset(literal, literalLen, true);
          char c = literal.charAt(this.anchorOffset);
          this.anchorLow = Ascii.toLowerCase(c);
          this.anchorHigh = Ascii.toUpperCase(c);
        }
      } else {
        this.anchorOffset = -1;
        this.anchorLow = 0;
        this.anchorHigh = 0;
      }
      this.matchLengthChars = literalLen;
      this.matchLengthBytes = literalUtf8 != null ? literalUtf8.length : 0;
      this.isStartAnchored = isStartAnchored;
      this.fallback = fallback;
      this.utf8IgnoreCase = utf8IgnoreCase;
    }

    int anchorOffset() {
      return anchorOffset;
    }

    char anchorLow() {
      return anchorLow;
    }

    char anchorHigh() {
      return anchorHigh;
    }

    ClassHashChain classHashChain() {
      return classHashChain;
    }

    private static boolean exceedsDirectNonAsciiFoldLimit(String literal, int length) {
      int nonAscii = 0;
      for (int i = 0; i < length; ) {
        int cp = literal.codePointAt(i);
        if (cp >= 128 && ++nonAscii > MAX_DIRECT_NON_ASCII_FOLD_CODE_POINTS) {
          return true;
        }
        i += Character.charCount(cp);
      }
      return false;
    }

    @Override
    @WatchBytecodeSize(
        value = WatchBytecodeSize.Cliff.FREQ_INLINE,
        reason =
            "Every find() of a literal pattern dispatches here through PreparedMatchRunner, and C2"
                + " can inline it into Matcher.doFind when that call site is monomorphic. Keep the"
                + " anchored, folded, region and UTF-8 searches in their helpers.")
    public boolean find(Matcher matcher, boolean regionActive) {
      if (isStartAnchored) {
        return findStartAnchored(matcher);
      }
      if (foldCase || unicodeFold || matcher.textScanner instanceof StringRegionInputScanner) {
        return findFoldedOrInRegion(matcher, regionActive);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      if (matcher.activeScanner() instanceof Utf8InputScanner utf8Scanner) {
        return findUtf8(matcher, utf8Scanner);
      }
      String text = matcher.text;
      if (text == null) {
        return matcher.doFindCore(regionActive);
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      int from = matcher.searchFrom;
      int idx =
          matcher.literalDenseHint
              ? literalSearchPlan.indexOfAfterShortGap(text, from)
              : literalSearchPlan.indexOf(text, from);
      matcher.literalDenseHint = idx >= 0 && idx - from < StringLiteralSearch.DENSE_GAP_THRESHOLD;
      return finishFind(matcher, idx, matchLengthChars);
    }

    private boolean findStartAnchored(Matcher matcher) {
      if (matcher.searchFrom > 0) {
        return matcher.applyFailedMatchResult();
      }
      // Preserves the clearing formerly done by applyFullMatchResult; deferred state is not
      // expected here.
      matcher.clearDeferredCaptureState();
      return matchLiteral(matcher, false);
    }

    private boolean findUtf8(Matcher matcher, Utf8InputScanner utf8Scanner) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      int idx =
          rareByteOffset >= 0
              ? utf8Scanner.indexOf(
                  literalUtf8, failure, shifts, matcher.searchFrom, rareByteOffset)
              : utf8Scanner.indexOf(literalUtf8, failure, shifts, matcher.searchFrom);
      return finishFind(matcher, idx, matchLengthBytes);
    }

    /** Finds a case-insensitive literal, or any literal within a region. */
    private boolean findFoldedOrInRegion(Matcher matcher, boolean regionActive) {
      if (foldCase
          && matcher.text == null
          && !(matcher.textScanner instanceof StringRegionInputScanner)) {
        if (utf8IgnoreCase != null && matcher.activeScanner() instanceof Utf8InputScanner utf8) {
          return findUtf8IgnoreCase(matcher, utf8);
        }
        return fallback.find(matcher, regionActive);
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      int idx;
      if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        if (unicodeFold) {
          idx =
              indexOfUnicodeIgnoreCase(regionScanner, literal, classHashChain, matcher.searchFrom);
        } else if (foldCase) {
          idx =
              regionScanner.indexOfIgnoreCase(
                  literal, anchorOffset, anchorLow, anchorHigh, matcher.searchFrom);
        } else {
          idx = regionScanner.indexOf(literal, matcher.searchFrom, regionScanner.length());
        }
      } else if (unicodeFold) {
        idx =
            indexOfUnicodeIgnoreCase(
                matcher.text,
                literal,
                anchorOffset,
                anchorLow,
                anchorHigh,
                classHashChain,
                matcher.searchFrom);
      } else {
        // Not in a region and not Unicode-folded, so this find() reached here for foldCase, and
        // the fallback check above guarantees String input.
        idx =
            indexOfIgnoreCase(
                matcher.text,
                literal,
                anchorOffset,
                anchorLow,
                anchorHigh,
                classHashChain,
                matcher.searchFrom);
      }
      return finishFind(matcher, idx, matchLengthChars);
    }

    private boolean findUtf8IgnoreCase(Matcher matcher, Utf8InputScanner utf8Scanner) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      int idx = utf8IgnoreCase.findCandidate(utf8Scanner, matcher.searchFrom);
      return finishFind(matcher, idx, matchLengthChars);
    }

    private static boolean finishFind(Matcher matcher, int idx, int matchLength) {
      if (idx < 0) {
        matcher.diagnosticBoundary(MatchStrategy.LITERAL);
        return matcher.applyFailedMatchResult();
      }
      return matcher.applyGroupZeroMatchResult(idx, idx + matchLength);
    }

    @Override
    public boolean matches(Matcher matcher) {
      return matchLiteral(matcher, true);
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return matchLiteral(matcher, false);
    }

    @MaxBytecodeSize(
        value = 70,
        reason =
            "Hot matches()/lookingAt() dispatcher for literal patterns. Staying well below C2's"
                + " FreqInlineSize lets HotSpot inline into Matcher.matches()/lookingAt() for"
                + " Escape Analysis; keep per-input-kind paths in separate helpers. A/B literal"
                + " matches()/lookingAt() (including -prof gc) before raising this.")
    private boolean matchLiteral(Matcher matcher, boolean fullMatch) {
      if (matcher.text != null) {
        if (delegateUnicodeMatches) {
          return matchLiteralUnicodeFallback(matcher, fullMatch);
        }
        matcher.capturesResolved = true;
        return matchLiteralString(matcher, fullMatch);
      }
      return matchLiteralScanner(matcher, fullMatch);
    }

    private boolean matchLiteralScanner(Matcher matcher, boolean fullMatch) {
      if (foldCase && !(matcher.textScanner instanceof StringRegionInputScanner)) {
        return fullMatch ? fallback.matches(matcher) : fallback.lookingAt(matcher);
      }
      if (delegateUnicodeMatches) {
        return matchLiteralUnicodeFallback(matcher, fullMatch);
      }
      matcher.capturesResolved = true;
      if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        return matchLiteralRegion(matcher, regionScanner, fullMatch);
      }
      if (matcher.activeScanner() instanceof Utf8InputScanner utf8Scanner) {
        return matchLiteralUtf8(matcher, utf8Scanner, fullMatch);
      }
      return fullMatch ? matcher.matchesCore() : matcher.lookingAtCore();
    }

    private boolean matchLiteralUnicodeFallback(Matcher matcher, boolean fullMatch) {
      int inputLength = matcher.text != null ? matcher.text.length() : matcher.textScanner.length();
      boolean lengthOk =
          fullMatch ? inputLength == matchLengthChars : inputLength >= matchLengthChars;
      if (!lengthOk) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.LIT);
        }
        matcher.diagnosticBoundary(MatchStrategy.LITERAL);
        return matcher.applyFailedMatchResult();
      }
      return fullMatch ? fallback.matches(matcher) : fallback.lookingAt(matcher);
    }

    private boolean matchLiteralString(Matcher matcher, boolean fullMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      boolean matched =
          !foldCase
              ? (fullMatch ? matcher.text.equals(literal) : matcher.text.startsWith(literal))
              : matchLiteralStringFoldCase(matcher, fullMatch);
      return matched
          ? matcher.applyGroupZeroMatchResult(0, matchLengthChars)
          : matcher.applyFailedMatchResult();
    }

    private boolean matchLiteralStringFoldCase(Matcher matcher, boolean fullMatch) {
      boolean lengthOk =
          fullMatch
              ? matcher.text.length() == matchLengthChars
              : matcher.text.length() >= matchLengthChars;
      if (!lengthOk) {
        return false;
      }
      return unicodeFold
          ? Utf16.regionMatchesUnicodeIgnoreCase(matcher.text, 0, literal)
          : matcher.literalRegionMatches(literal, 0, matchLengthChars);
    }

    private boolean matchLiteralRegion(
        Matcher matcher, StringRegionInputScanner regionScanner, boolean fullMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      boolean lengthOk =
          fullMatch
              ? regionScanner.length() == matchLengthChars
              : regionScanner.length() >= matchLengthChars;
      boolean matched =
          lengthOk
              && (unicodeFold
                  ? Utf16.regionMatchesUnicodeIgnoreCase(regionScanner, 0, literal)
                  : regionScanner.startsWith(literal, 0, foldCase));
      return matched
          ? matcher.applyGroupZeroMatchResult(0, matchLengthChars)
          : matcher.applyFailedMatchResult();
    }

    private boolean matchLiteralUtf8(
        Matcher matcher, Utf8InputScanner utf8Scanner, boolean fullMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      matcher.diagnosticBoundary(MatchStrategy.LITERAL);
      boolean matched;
      if (literalUtf8 != null) {
        matched =
            (fullMatch
                    ? utf8Scanner.length() == matchLengthBytes
                    : utf8Scanner.length() >= matchLengthBytes)
                && utf8Scanner.startsWith(literalUtf8, 0);
      } else {
        matched = literal.isEmpty() && (!fullMatch || utf8Scanner.length() == 0);
      }
      return matched
          ? matcher.applyGroupZeroMatchResult(0, matchLengthBytes)
          : matcher.applyFailedMatchResult();
    }
  }

  static final class SingleCharClassPreparedRunner implements PreparedMatchRunner {
    private final CharClassScanInfo singleCharClass;
    private final Pattern.CharClassMatchInfo charClassMatch;
    private final boolean isStartAnchored;
    private final boolean greedy;

    SingleCharClassPreparedRunner(
        CharClassScanInfo singleCharClass,
        Pattern.CharClassMatchInfo charClassMatch,
        boolean isStartAnchored,
        boolean greedy) {
      this.singleCharClass = singleCharClass;
      this.charClassMatch = charClassMatch;
      this.isStartAnchored = isStartAnchored;
      this.greedy = greedy;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      if (isStartAnchored && matcher.searchFrom > 0) {
        return matcher.applyFailedMatchResult();
      }
      if (singleCharClass == null) {
        if (charClassMatch != null
            && greedy
            && !regionActive
            && matcher.activeScanner() instanceof Utf8InputScanner scanner) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.CLASS_RUN);
          }
          matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
          return matcher.repeatedCharClassFindUtf8FastPath(
              scanner, charClassMatch, matcher.searchFrom);
        }
        return matcher.doFindCore(regionActive);
      }
      if (isStartAnchored) {
        // Preserves the clearing formerly done by applyFullMatchResult; deferred state is not
        // expected here.
        matcher.clearDeferredCaptureState();
        return matchSingleCharClass(matcher, false);
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.SINGLE_CLASS);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      return matcher.singleCharClassFindFastPath(singleCharClass, matcher.searchFrom);
    }

    @Override
    @MaxBytecodeSize(
        value = 40,
        reason =
            "Hot matches() entry for SingleCharClassPreparedRunner. Keeping quantified and"
                + " single-char dispatch small lets HotSpot inline into Matcher.matches() for"
                + " Escape Analysis and isolates quantified loops from single-char scanner paths"
                + " under polluted profiles.")
    public boolean matches(Matcher matcher) {
      if (charClassMatch != null) {
        matcher.capturesResolved = true;
        return matchCharClassQuantified(matcher);
      }
      return matchSingleCharClass(matcher, true);
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return matchSingleCharClass(matcher, false);
    }

    @MaxBytecodeSize(
        value = 70,
        reason =
            "Hot dispatcher for single-class matches() and all SingleCharClassPreparedRunner"
                + " lookingAt() calls. Staying well below C2's FreqInlineSize lets HotSpot inline"
                + " into Matcher.matches()/lookingAt() for Escape Analysis and keeps String and"
                + " scanner paths separate under polluted profiles. A/B clean and polluted"
                + " SingleCharClass matches()/lookingAt() before raising this.")
    private boolean matchSingleCharClass(Matcher matcher, boolean fullMatch) {
      matcher.capturesResolved = true;
      if (singleCharClass != null) {
        return matcher.text != null
            ? matchSingleCharClassString(matcher, fullMatch)
            : matchSingleCharClassScanner(matcher, fullMatch);
      }
      return fullMatch ? matcher.matchesCore() : matcher.lookingAtCore();
    }

    private boolean matchCharClassQuantified(Matcher matcher) {
      if (matcher.text != null) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.CLASS_RUN);
        }
        matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
        return matcher.charClassMatchFastPath(charClassMatch);
      }
      return matchCharClassQuantifiedScanner(matcher);
    }

    private boolean matchCharClassQuantifiedScanner(Matcher matcher) {
      if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.CLASS_RUN);
        }
        matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
        return regionScanner.matchesCharClass(charClassMatch)
            ? matcher.applyGroupZeroMatchResult(0, regionScanner.length())
            : matcher.applyFailedMatchResult();
      }
      if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.CLASS_RUN);
        }
        matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
        return matcher.charClassMatchUtf8FastPath(utf8Scanner, charClassMatch);
      }
      return matcher.matchesCore();
    }

    private boolean matchSingleCharClassString(Matcher matcher, boolean fullMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.SINGLE_CLASS);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      int len = matcher.text.length();
      if (len >= 1) {
        char c0 = matcher.text.charAt(0);
        if (len >= 2 && Character.isSurrogatePair(c0, matcher.text.charAt(1))) {
          int cp = matcher.text.codePointAt(0);
          if ((!fullMatch || len == 2) && singleCharClass.contains(cp)) {
            return matcher.applyGroupZeroMatchResult(0, 2);
          }
        } else {
          int cp = c0;
          if ((!fullMatch || len == 1) && singleCharClass.contains(cp)) {
            return matcher.applyGroupZeroMatchResult(0, 1);
          }
        }
      }
      return matcher.applyFailedMatchResult();
    }

    private boolean matchSingleCharClassScanner(Matcher matcher, boolean fullMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.SINGLE_CLASS);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      InputScanner scanner = matcher.activeScanner();
      int len = scanner.length();
      if (len > 0) {
        long decoded = scanner.decodeForward(0);
        int cp = InputScanner.codePoint(decoded);
        int nextPos = InputScanner.position(decoded);
        if ((!fullMatch || len == nextPos) && singleCharClass.contains(cp)) {
          return matcher.applyGroupZeroMatchResult(0, nextPos);
        }
      }
      return matcher.applyFailedMatchResult();
    }
  }

  static final class CharClassRepeatPreparedRunner implements PreparedMatchRunner {
    private final CharClassRepeat repeat;

    CharClassRepeatPreparedRunner(CharClassRepeat repeat) {
      this.repeat = repeat;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.CLASS_RUN);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      long result;
      if (matcher.text != null) {
        result = repeat.find(matcher.text, matcher.searchFrom);
      } else if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        result = repeat.find(regionScanner, matcher.searchFrom);
      } else if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        result = repeat.find(utf8Scanner, matcher.searchFrom);
      } else {
        return matcher.doFindCore(regionActive);
      }
      return result != CharClassRepeat.NO_MATCH
          ? matcher.applyGroupZeroMatchResult(
              CharClassRepeat.unpackStart(result), CharClassRepeat.unpackEnd(result))
          : matcher.applyFailedMatchResult();
    }

    @Override
    public boolean matches(Matcher matcher) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.CLASS_RUN);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      boolean matched;
      int len;
      if (matcher.text != null) {
        len = matcher.text.length();
        matched = repeat.matches(matcher.text);
      } else if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        len = regionScanner.length();
        matched = repeat.matches(regionScanner);
      } else if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        len = utf8Scanner.length();
        matched = repeat.matches(utf8Scanner);
      } else {
        return matcher.matchesCore();
      }
      return matched ? matcher.applyGroupZeroMatchResult(0, len) : matcher.applyFailedMatchResult();
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.CLASS_RUN);
      }
      matcher.diagnosticBoundary(MatchStrategy.CHARACTER_CLASS);
      int end;
      if (matcher.text != null) {
        end = repeat.lookingAt(matcher.text);
      } else if (matcher.textScanner instanceof StringRegionInputScanner regionScanner) {
        end = repeat.lookingAt(regionScanner);
      } else if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        end = repeat.lookingAt(utf8Scanner);
      } else {
        return matcher.lookingAtCore();
      }
      return end >= 0
          ? matcher.applyGroupZeroMatchResult(0, end)
          : matcher.applyFailedMatchResult();
    }
  }

  /**
   * Defers ShiftDfa construction until the first whole-input {@code matches()}, then hands off to
   * the resolved runner: {@link ShiftDfaPreparedRunner} if construction succeeded, otherwise the
   * prepared fallback.
   */
  static final class LazyShiftDfaPreparedRunner implements PreparedMatchRunner {
    private final Pattern pattern;
    private final PreparedMatchRunner fallback;
    // Racy single-check caching: every candidate value is immutable with final fields, and a
    // duplicate resolution is harmless. Volatile makes the cross-thread publication explicit.
    private volatile PreparedMatchRunner resolved;

    LazyShiftDfaPreparedRunner(Pattern pattern, PreparedMatchRunner fallback) {
      this.pattern = pattern;
      this.fallback = fallback;
    }

    PreparedMatchRunner fallback() {
      return fallback;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      return fallback.find(matcher, regionActive);
    }

    @Override
    public boolean matches(Matcher matcher) {
      if (matcher.regionStart != 0
          || matcher.regionEnd != matcher.getTextLength()
          || matcher.transparentBounds
          || !matcher.anchoringBounds) {
        return matcher.matchesCore();
      }
      PreparedMatchRunner runner = resolved;
      if (runner == null) {
        ShiftDfa shiftDfa = pattern.shiftDfa();
        runner = shiftDfa != null ? new ShiftDfaPreparedRunner(shiftDfa, fallback) : fallback;
        resolved = runner;
        pattern.replacePreparedMatchRunner(this, runner);
      }
      return runner.matches(matcher);
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return fallback.lookingAt(matcher);
    }
  }

  static final class ShiftDfaPreparedRunner implements PreparedMatchRunner {
    private final ShiftDfa shiftDfa;
    private final PreparedMatchRunner fallback;

    ShiftDfaPreparedRunner(ShiftDfa shiftDfa, PreparedMatchRunner fallback) {
      this.shiftDfa = shiftDfa;
      this.fallback = fallback;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      return fallback.find(matcher, regionActive);
    }

    @Override
    @MaxBytecodeSize(
        value = 160,
        reason =
            "Hot ShiftDfa matches() entry inlined into Matcher.matches() for Escape Analysis;"
                + " avoid activeScanner() or deferred-result array fills here. A/B ShiftDfa"
                + " matches() (including -prof gc) before raising this.")
    public boolean matches(Matcher matcher) {
      int len = matcher.getTextLength();
      if (matcher.regionStart != 0
          || matcher.regionEnd != len
          || matcher.transparentBounds
          || !matcher.anchoringBounds) {
        return matcher.matchesCore();
      }
      matcher.capturesResolved = true;
      boolean matched;
      if (matcher.text != null) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.SHIFT_DFA);
        }
        matched = shiftDfa.matches(matcher.text, 0, len);
      } else if (matcher.textScanner instanceof Utf8InputScanner utf8Scanner) {
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.SHIFT_DFA);
        }
        matched = shiftDfa.matches(utf8Scanner, 0, len);
      } else {
        return matcher.matchesCore();
      }
      matcher.diagnosticBoundary(MatchStrategy.SHIFT_DFA);
      if (matched) {
        return matcher.applyGroupZeroMatchResult(0, len);
      }
      return matcher.applyFailedMatchResult();
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return fallback.lookingAt(matcher);
    }
  }

  static final class OnePassAnchoredPreparedRunner implements PreparedMatchRunner {
    private final int numCaptures;

    OnePassAnchoredPreparedRunner(int numCaptures) {
      this.numCaptures = numCaptures;
    }

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      Pattern pattern = matcher.parentPattern;
      if (!pattern.prog().anchorStart()
          || matcher.activeScanner().length() > matcher.onePassTextLimit()) {
        return matcher.doFindCore(regionActive);
      }
      OnePass onePass = pattern.onePassForFind();
      if (onePass == null) {
        return matcher.doFindCore(regionActive);
      }
      if (matcher.searchFrom > 0
          || matcher.anchoredPrefixOrCharClassCannotMatch(0)
          || matcher.terminalPrefilterRejects(0)) {
        return matcher.applyFailedMatchResult();
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.ONEPASS);
      }
      matcher.diagnosticBoundary(MatchStrategy.ONE_PASS);
      int[] result =
          onePass.search(
              matcher.activeScanner(),
              0,
              matcher.activeScanner().length(),
              false,
              numCaptures,
              matcher.groups);
      if (result != null && pattern.numGroups() > 0) {
        matcher.diagnosticCapture(MatchStrategy.ONE_PASS);
      }
      return matcher.applyFullMatchResult(result);
    }

    @Override
    public boolean matches(Matcher matcher) {
      if (matcher.activeScanner().length() > matcher.onePassTextLimit()) {
        return matcher.matchesCore();
      }
      matcher.capturesResolved = true;
      Pattern pattern = matcher.parentPattern;
      OnePass onePass = pattern.onePassForPrimary();
      if (onePass != null) {
        if (matcher.terminalPrefilterRejects(0)) {
          return matcher.applyFailedMatchResult();
        }
        if (WorkCounterConfig.ENABLED) {
          RouteTrace.enter(RouteStage.ONEPASS);
        }
        matcher.diagnosticBoundary(MatchStrategy.ONE_PASS);
        int[] result =
            matcher.text != null
                ? onePass.search(matcher.text, true, numCaptures, matcher.groups)
                : onePass.search(matcher.activeScanner(), true, numCaptures, matcher.groups);
        if (result != null && pattern.numGroups() > 0) {
          matcher.diagnosticCapture(MatchStrategy.ONE_PASS);
        }
        return matcher.applyFullMatchResult(result);
      }
      return matcher.matchesCore();
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      if (matcher.activeScanner().length() > matcher.onePassTextLimit()) {
        return matcher.lookingAtCore();
      }
      matcher.capturesResolved = true;
      Pattern pattern = matcher.parentPattern;
      Prog prog = pattern.prog();
      if (!prog.hasGraphemeSemantics() && !prog.anchorEnd() && !prog.dollarAnchorEnd()) {
        OnePass onePass = pattern.onePassForPrimary();
        if (onePass != null) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ONEPASS);
          }
          matcher.diagnosticBoundary(MatchStrategy.ONE_PASS);
          int[] result =
              matcher.text != null
                  ? onePass.search(matcher.text, false, numCaptures, matcher.groups)
                  : onePass.search(matcher.activeScanner(), false, numCaptures, matcher.groups);
          if (result != null && pattern.numGroups() > 0) {
            matcher.diagnosticCapture(MatchStrategy.ONE_PASS);
          }
          return matcher.applyFullMatchResult(result);
        }
      }
      return matcher.lookingAtCore();
    }
  }

  /**
   * Runs a pattern's {@link ReverseInnerSearch} for String {@code find()} without a region, and
   * {@code fallback} for everything else: regions, UTF-8 input, diagnostics, short remaining input,
   * and searches the reverse-inner state pauses or quarantines. When the search hands over, {@code
   * fallback} continues on the same matcher from the hand-over position; no match starts before it,
   * so the fallback's result is the result of the whole search.
   */
  static final class ReverseInnerPreparedRunner implements PreparedMatchRunner {
    private final ReverseInnerSearch search;
    private final PreparedMatchRunner fallback;
    private final RejectPrefilter reject;
    private final RejectPrefilter tailReject;
    private final int numCaptures;

    /**
     * @param reject a reject prefilter to run before each search, or null; see {@code
     *     Pattern.reverseInnerReject}
     * @param tailReject a reject prefilter the search runs from the search start at its first hit,
     *     or null; see {@code Pattern.reverseInnerTailReject}
     */
    ReverseInnerPreparedRunner(
        ReverseInnerSearch search,
        PreparedMatchRunner fallback,
        RejectPrefilter reject,
        RejectPrefilter tailReject,
        int numCaptures) {
      this.search = search;
      this.fallback = fallback;
      this.reject = reject;
      this.tailReject = tailReject;
      this.numCaptures = numCaptures;
    }

    PreparedMatchRunner fallback() {
      return fallback;
    }

    ReverseInnerPreparedRunner withFallback(PreparedMatchRunner fallback) {
      return new ReverseInnerPreparedRunner(search, fallback, reject, tailReject, numCaptures);
    }

    @Override
    @MaxBytecodeSize(
        value = 120,
        reason =
            "Every String find() of a pattern with a reverse-inner plan dispatches here, including"
                + " the ones that keep the ordinary path. Keep the search in search() and"
                + " ReverseInnerSearch.find. A/B single find() at 128 B and 1 KiB before raising"
                + " this.")
    public boolean find(Matcher matcher, boolean regionActive) {
      String text = matcher.text;
      int from = matcher.searchFrom;
      if (regionActive
          || text == null
          || matcher.diagnosticOperation != null
          || text.length() - from < search.minInputUnits()
          || from < matcher.reverseInnerResume
          || !search.selected(matcher.reverseInnerSelection, from)) {
        return fallback.find(matcher, regionActive);
      }
      return search(matcher, text, from);
    }

    @MaxBytecodeSize(
        value = 200,
        reason =
            "Runs once per find() that the reverse-inner search answers or hands over. Keep the"
                + " search loop in ReverseInnerSearch.find.")
    private boolean search(Matcher matcher, String text, int from) {
      if (matcher.shouldDeferNullableFind(
              false, matcher.parentPattern.prog(), matcher.enginePathOptions())
          || !(matcher.activeScanner() instanceof StringInputScanner scanner)) {
        return fallback.find(matcher, false);
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.RI);
      }
      if (reject != null && reject.canReject(text, scanner, from, matcher.enginePathOptions())) {
        return matcher.applyFailedMatchResult();
      }
      long result = search.find(matcher, text, scanner, from, tailReject);
      if (result >= 0) {
        matcher.clearDeferredCaptureState();
        return matcher.applyDeferredMatchResult(
            (int) (result >>> 32), (int) result, numCaptures, true, false);
      }
      if (result == ReverseInnerSearch.NO_MATCH) {
        return matcher.applyFailedMatchResult();
      }
      // No match starts before the hand-over position: continue the ordinary search from there.
      matcher.searchFrom = (int) result;
      try {
        return fallback.find(matcher, false);
      } finally {
        matcher.searchFrom = from;
      }
    }

    /**
     * Whether {@link #groupZeroBounds} runs the search from {@code from} instead of handing over at
     * once: the gates of {@link #find} for String input without a region. Unlike {@code find()},
     * which leaves nullable-loop patterns to its deferred path when a caller may never read the
     * match start, these loops need every match's bounds, so that case runs the search too.
     */
    boolean runsFrom(Matcher matcher, int from) {
      String text = matcher.text;
      return text != null
          && matcher.diagnosticOperation == null
          && text.length() - from >= search.minInputUnits()
          && from >= matcher.reverseInnerResume
          && search.selected(matcher.reverseInnerSelection, from)
          && matcher.activeScanner() instanceof StringInputScanner;
    }

    /**
     * Runs the search for one match of a {@code split} or {@code replaceAll} loop over String input
     * without a region as {@link #find} runs it for a {@code find()}: with the same gates (see
     * {@link #runsFrom}), reject prefilters, and per-matcher selection and pause state, so a loop
     * over every match does the same work as a loop over {@code find()}. Like {@code find()}, these
     * operations don't run the pattern's own reject prefilter before a search that this runs (see
     * {@link #runsFrom}).
     *
     * @return {@code start << 32 | end} for a match, {@link ReverseInnerSearch#NO_MATCH}, or a
     *     hand-over ({@link ReverseInnerSearch#isResume}) whose low 32 bits are where the ordinary
     *     search continues; that is {@code from} itself when the search doesn't run
     */
    long groupZeroBounds(Matcher matcher, int from) {
      if (!runsFrom(matcher, from)) {
        return ReverseInnerSearch.handOver(from);
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.RI);
      }
      String text = matcher.text;
      InputScanner scanner = matcher.activeScanner();
      if (reject != null && matcher.rejectsFrom(reject, from)) {
        return ReverseInnerSearch.NO_MATCH;
      }
      return search.find(matcher, text, scanner, from, tailReject);
    }

    @Override
    public boolean matches(Matcher matcher) {
      return fallback.matches(matcher);
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return fallback.lookingAt(matcher);
    }
  }

  static final class FallbackPreparedRunner implements PreparedMatchRunner {
    static final FallbackPreparedRunner INSTANCE = new FallbackPreparedRunner();

    @Override
    public boolean find(Matcher matcher, boolean regionActive) {
      return matcher.doFindCore(regionActive);
    }

    @Override
    public boolean matches(Matcher matcher) {
      return matcher.matchesCore();
    }

    @Override
    public boolean lookingAt(Matcher matcher) {
      return matcher.lookingAtCore();
    }
  }
}

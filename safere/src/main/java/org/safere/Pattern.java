// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.io.Serializable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * A compiled regular expression backed by a linear-time NFA engine. This class provides a drop-in
 * replacement for {@link java.util.regex.Pattern}.
 *
 * <p>Unlike {@code java.util.regex.Pattern}, this implementation guarantees linear-time matching
 * regardless of the pattern or input. Features that require exponential time (backreferences,
 * lookahead, lookbehind) are not supported and will be rejected at compile time.
 *
 * <p>Usage:
 *
 * <pre>
 *   Pattern p = Pattern.compile("(\\w+)@(\\w+)");
 *   Matcher m = p.matcher("user@host");
 *   if (m.matches()) {
 *     String user = m.group(1);
 *   }
 * </pre>
 */
public final class Pattern implements Serializable {

  private static final long serialVersionUID = 1L;
  private static final int END_ANCHORED_SEARCH_FALLBACK = -2;
  static final int END_ANCHORED_SEARCH_DEFERRED = -3;
  private static final int MIN_END_ANCHORED_PROBE_UNITS = 64;
  // Cap reverse tail probes for (?s).*R.* so large patterns stay bounded on non-tail matches.
  private static final int MAX_WHOLE_INPUT_PROBE_UNITS = 256;
  // Short inputs retain the forward path to avoid reverse-search setup overhead.
  private static final int MIN_REVERSE_FIRST_LEN = 1024;

  // Avoid another DFA setup for tiny unproved candidates; longer ones benefit from its scan.
  private static final int MIN_DFA_END_VERIFICATION_UNITS = 64;
  private static final AtomicLong NEXT_PATTERN_ID = new AtomicLong(1);
  // Start with the actual target: a type-only site builds a throwing method-handle adapter
  // during cold initialization, even though the target is replaced before it can be invoked.
  private static final MutableCallSite DIAGNOSTICS_SITE =
      new MutableCallSite(
          MethodHandles.constant(SafeReMatchDiagnostics.class, SafeReMatchDiagnostics.NONE));
  private static final MethodHandle DIAGNOSTICS_INVOKER = DIAGNOSTICS_SITE.dynamicInvoker();

  /**
   * Enables Unix lines mode. In this mode, only {@code '\n'} is recognized as a line terminator.
   */
  public static final int UNIX_LINES = java.util.regex.Pattern.UNIX_LINES; // 1

  /**
   * Enables case-insensitive matching. By default, case-insensitive matching assumes only US-ASCII
   * characters. Unicode-aware case folding can be enabled with {@link #UNICODE_CASE}.
   */
  public static final int CASE_INSENSITIVE = java.util.regex.Pattern.CASE_INSENSITIVE; // 2

  /**
   * Permits whitespace and comments in the pattern. Whitespace is ignored, and comments starting
   * with {@code #} run to end-of-line.
   */
  public static final int COMMENTS = java.util.regex.Pattern.COMMENTS; // 4

  /**
   * Enables multiline mode. In multiline mode, {@code ^} and {@code $} match at the start and end
   * of each line, not just the start and end of the entire input.
   */
  public static final int MULTILINE = java.util.regex.Pattern.MULTILINE; // 8

  /**
   * Enables literal parsing of the pattern. Metacharacters and escape sequences have no special
   * meaning.
   */
  public static final int LITERAL = java.util.regex.Pattern.LITERAL; // 16

  /**
   * Enables dotall mode. In dotall mode, {@code .} matches any character including line
   * terminators.
   */
  public static final int DOTALL = java.util.regex.Pattern.DOTALL; // 32

  /**
   * Enables Unicode-aware case folding. When used with {@link #CASE_INSENSITIVE}, matching is done
   * in a manner consistent with the Unicode Standard.
   */
  public static final int UNICODE_CASE = java.util.regex.Pattern.UNICODE_CASE; // 64

  /**
   * Enables Unicode-aware character classes. When enabled, predefined character classes such as
   * {@code \w}, {@code \d}, and {@code \s} match Unicode characters instead of only ASCII.
   */
  public static final int UNICODE_CHARACTER_CLASS =
      java.util.regex.Pattern.UNICODE_CHARACTER_CLASS; // 256

  private final String pattern;
  private final int flags;
  private final transient int parseFlags;
  private final transient Prog prog;

  /**
   * Flattened copy of {@link #prog}. Used by the forward DFA when no separate program is needed,
   * and shared with the NFA when eligible. For loop-register patterns it is built only on request.
   */
  private transient volatile Prog flatProg;

  /** Flattened forward DFA program, compiled separately for supported loop-register patterns. */
  private transient volatile Prog flatDfaProg;

  /** Whether the forward DFA can run a flattened program for this pattern. */
  private final transient boolean forwardDfaSupported;

  /**
   * Relative instruction budget for empty-stop forward DFA compilation so deeply nested nullable
   * loops fail closed to the unguarded existence DFA instead of growing quadratically.
   */
  static final int EMPTY_STOP_DFA_MAX_INST_FACTOR = 4;

  static final int EMPTY_STOP_DFA_MAX_INST_SLACK = 256;

  /**
   * Whether the forward DFA program faithfully models nullable-loop empty-stop semantics for
   * group-zero bounds.
   */
  private final transient boolean dfaGroupZeroReliable;

  private final transient AstAnalysis astAnalysis;
  private final transient String prefix;
  private final transient boolean prefixFoldCase;
  private final transient boolean prefixUnicodeFold;
  private final transient MatchDescriptor matchDescriptor;
  private final transient byte[] literalMatchUtf8;
  private final transient int[] literalMatchFailure;
  private final transient int[] literalMatchShifts;
  private final transient int literalMatchRareByteOffset;
  private final transient StringLiteralSearch.Plan literalSearchPlan;
  private final transient byte[] prefixUtf8;
  private final transient String anchoredPrefix;
  private final transient byte[] anchoredPrefixUtf8;
  private final transient boolean startsWithGraphemeClusterBoundary;
  private final transient CharClassScanInfo charClassPrefix;
  private final transient CharClassScanInfo anchoredCharClassPrefix;
  private final transient Utf8StartAccelerator utf8StartAccelerator;
  private final transient boolean multiLiteralHasSelectiveClass;
  private final transient AcceleratorPolicy utf8StartPolicy;
  private final transient StringStartAccelerator stringStartAccelerator;
  private final transient AcceleratorPolicy stringStartPolicy;
  private final transient EnginePathOptions enginePathOptions;
  private final transient LiteralAlternation literalAlternation;
  private final transient InnerLiteralSearch innerLiteralSearch;

  /**
   * Whether the literal, literal-alternation, and ShiftDfa runners may run for this pattern. They
   * publish only group zero, so this holds when the pattern has no user groups, or when every group
   * is a fixed offset from group zero in both representations ({@link FixedOffsetCaptures}) and the
   * captures resolve lazily from those bounds.
   */
  private final transient boolean capturesAdmitFastPaths;

  /**
   * Reverse-inner literal search plan, or null. Built after the find plan, from the same simplified
   * AST the start plan comes from. It leaves the start plan and the find plan unchanged; when set,
   * the default prepared runner is wrapped in a {@link Matcher.ReverseInnerPreparedRunner}.
   */
  private final transient ReverseInnerSearch reverseInnerSearch;

  // Not final: a lazy ShiftDfa runner replaces itself once its analysis resolves. Volatile because
  // that replacement happens on whichever thread first calls matches(). Every runner has only final
  // fields, so a racy read was already safe, but volatile makes the publication explicit.
  private transient volatile Matcher.PreparedMatchRunner defaultPreparedMatchRunner;
  private final transient Matcher.PreparedMatchRunner regionPreparedMatchRunner;
  private final long patternId;
  private transient volatile PatternAnalysis patternAnalysis;
  private transient volatile PatternDescriptor patternDescriptor;

  /**
   * Whole-input rejection filter for Tier 0 acceleration. Non-null when matching can quickly reject
   * by verifying that mandatory literal content or character classes appear anywhere in the input
   * before running automata.
   */
  private final transient RejectPrefilter rejectPrefilter;

  /** Find decisions shared by the matcher and the matcher-free existence searches. */
  private final transient FindPlan findPlan;

  /**
   * True when the pattern has top-level shape {@code (?s).*R.*} (greedy or lazy leading {@code .*},
   * greedy trailing {@code .*}) and supports the forward DFA, so any unanchored match from {@code
   * searchFrom} spans {@code [searchFrom, length)} and only existence needs to be decided.
   */
  private final transient boolean wholeInputOnMatch;

  /**
   * True when {@link #wholeInputOnMatch} is set and the leading {@code (?s).*} is greedy and
   * uncaptured, so inner captures can be resolved from the rightmost start of {@code R.*}.
   */
  private final transient boolean wholeInputGreedyLeading;

  /** Start accelerator derived from the inner {@code R} of a {@code (?s).*R.*} existence search. */
  private final transient StringStartAccelerator existenceStringAccelerator;

  /** UTF-8 counterpart of {@link #existenceStringAccelerator}. */
  private final transient Utf8StartAccelerator existenceUtf8Accelerator;

  /**
   * {@code findPlan.stringReject()} with filters already covered by {@link
   * #existenceStringAccelerator} removed, used when that accelerator runs.
   */
  private final transient RejectPrefilter existenceStringReject;

  /** UTF-8 counterpart of {@link #existenceStringReject}. */
  private final transient RejectPrefilter existenceUtf8Reject;

  private static final byte ONE_PASS_ANALYZED = 1;
  private static final byte ONE_PASS_AVAILABLE = 1 << 1;
  private static final byte ONE_PASS_CAN_PRIMARY = 1 << 2;
  private static final byte ONE_PASS_CAN_FIND = 1 << 3;
  private static final byte ONE_PASS_CAN_SUBMATCH = 1 << 4;

  /**
   * Memoized OnePass eligibility flags (0 before first analysis). Kept strongly so ineligible
   * patterns never allocate a {@link SoftReference} or re-run {@link OnePass#build(Prog)}, and so
   * boolean capability checks do not rebuild a reclaimed automaton. Written after {@link
   * #onePassRef} on initial analysis.
   */
  private transient volatile byte onePassFlags;

  /** Softly held OnePass automaton, built on first relevant use when eligible. */
  private transient volatile SoftReference<OnePass> onePassRef;

  /**
   * Whether a matcher has consumed inner captures, including already resolved captures and
   * successful snapshots. Shared for this Pattern's lifetime across matchers, inputs and threads;
   * independent of any matcher's current result. Exact fallback searches can reuse this hint to
   * collect captures in a required pass; small-input heuristics may also avoid a redundant DFA
   * pass. Internal resolution and group-zero-only access must not set it.
   */
  private transient volatile boolean innerCapturesObserved;

  /**
   * DFA equivalence-class setup for the forward DFA program ({@link #flatDfaProg()}), shared across
   * all Matcher instances. Built only for supported programs, either during construction or on
   * first use when the default {@code find()} runner usually bypasses it.
   */
  private transient volatile Dfa.Setup forwardDfaSetup;

  private static final byte REVERSE_DFA_UNPREPARED = 0;
  private static final byte REVERSE_DFA_UNSUPPORTED = 1;
  private static final byte REVERSE_DFA_SUPPORTED = 2;
  private static final byte REVERSE_DFA_CONTEXT_FREE = 3;

  /**
   * Memoized reverse DFA preparation outcome. Written after {@link #reverseDfaRef} on initial
   * preparation so a live bundle and the context-free language proof are published together, and
   * failed compilations are not retried.
   */
  private transient volatile byte reverseDfaState;

  /**
   * Flattened backward DFA program and its matching setup, published as one softly held bundle so
   * GC cannot reclaim one without the other. Computed on first use and rebuilt together if cleared.
   */
  private transient volatile SoftReference<ReverseDfa> reverseDfaRef;

  /** Paired reverse DFA program and the setup built from it. */
  private record ReverseDfa(Prog prog, Dfa.Setup setup) {}

  /**
   * Per-thread cached execution state. Shared across all Matchers created from this Pattern within
   * the same thread, so warm DFA state caches and BitState/Nfa scratch buffers persist across the
   * common {@code pattern.matcher(t).find()} idiom.
   *
   * <p>The first thread to use a pattern keeps its cache in {@code ownerCache}, a field on the
   * pattern, so a pattern used by one thread never adds an entry to a {@code ThreadLocalMap}. Other
   * threads keep theirs in {@code otherThreadCaches}. Either way the cache is held via a {@link
   * SoftReference} (a bootstrap-loaded JDK class), so that when SafeRE is loaded in a child {@link
   * ClassLoader} and patterns are held in {@code static final} fields, a {@link ThreadLocal} entry
   * value in a long-lived thread does not strongly reference SafeRE classes and pin the child
   * {@code ClassLoader}, and memory pressure can still reclaim the cache of a long-lived pattern.
   */
  static final class ThreadCache {
    // Use the ID rather than retaining the Thread and its other thread-local values.
    final long ownerThreadId = Thread.currentThread().threadId();
    BitState bitState;
    Nfa nfa;
    Dfa forwardFirstMatchDfa;
    Dfa forwardExistenceDfa;
    Dfa forwardLongestMatchDfa;
    Dfa reverseDfa;
    Dfa reverseInnerDfa;
    StartRegisterSearch startRegister;
    boolean startRegisterLookedUp;
  }

  /**
   * Returns this thread's start-register search, or null when the pattern is not eligible. The
   * search stands in for the reverse DFA of the DFA sandwich, so it is only built where that
   * sandwich would give authoritative group-zero bounds. Like the sandwich, it only finds group
   * zero: capture groups are resolved later by an exact engine anchored to those bounds.
   */
  StartRegisterSearch startRegisterSearch(ThreadCache cache) {
    if (!cache.startRegisterLookedUp) {
      cache.startRegisterLookedUp = true;
      if (enginePathOptions.startRegister()
          && enginePathOptions.dfa()
          && enginePathOptions.reverseDfa()
          && dfaGroupZeroReliable()
          && forwardDfaSupported()
          && canUseReverseDfa()
          && (innerLiteralSearch == null || innerLiteralSearch.prefersStartRegister())) {
        cache.startRegister =
            StartRegisterSearch.create(
                flatDfaProg(),
                dfaStartAcceleration() ? stringStartAccelerator : null,
                dfaStartAcceleration() ? utf8StartAccelerator : null,
                innerLiteralSearch != null,
                multiLiteralHasSelectiveClass);
      }
    }
    return cache.startRegister;
  }

  // Each Pattern caches its own DFA/BitState/Nfa state per thread, so warm state caches persist
  // across the common pattern.matcher(t).find() idiom. The first thread to use the pattern keeps
  // its cache in ownerCache, so a pattern that is only used by one thread (including one compiled
  // and discarded per operation) never adds an entry to a ThreadLocalMap. Other threads use
  // otherThreadCaches, which is created when a second thread first needs a cache. The owner never
  // changes: if the owner thread exits, its cache stays with the pattern (softly reachable) and
  // every other thread keeps using otherThreadCaches.

  /** The {@link Thread#threadId} of the thread that owns {@link #ownerCache}, or 0 if unclaimed. */
  private transient volatile long ownerThreadId;

  /** Only accessed by the thread whose ID is {@link #ownerThreadId}. */
  private transient SoftReference<ThreadCache> ownerCache;

  // Per-Pattern ThreadLocal is intentional, see above.
  @SuppressWarnings("ThreadLocalUsage")
  private transient volatile ThreadLocal<SoftReference<ThreadCache>> otherThreadCaches;

  // Cache initialization must not compete with callers holding the Pattern monitor.
  private final transient Object threadCacheLock = new Object();

  /**
   * ShiftDfa analysis result, computed on first {@code matches()} request for eligible group-0
   * patterns.
   */
  private transient volatile ShiftDfaAnalysis shiftDfaAnalysis;

  /**
   * Fixed-offset capture analysis result, computed lazily on first inner-capture access or
   * resolution.
   */
  private transient volatile FixedOffsetCaptures fixedOffsetCaptures;

  /** Holder for ShiftDfa analysis results. */
  private record ShiftDfaAnalysis(ShiftDfa shiftDfa) {
    static final ShiftDfaAnalysis DISABLED = new ShiftDfaAnalysis(null);
  }

  @ColdPath("Compile time.")
  private Pattern(
      String pattern,
      int flags,
      int parseFlags,
      Prog prog,
      Compiler.Prepared prepared,
      Regexp ast,
      AstAnalysis astAnalysis,
      MatchDescriptor matchDescriptor,
      boolean startsWithGraphemeClusterBoundary,
      MultiAnchorDescriptor multiAnchor,
      EnginePathOptions enginePathOptions,
      int reverseInnerMinInputUnits) {
    this.patternId = nextPatternId();
    this.pattern = pattern;
    this.flags = flags;
    this.parseFlags = parseFlags;
    this.prog = prog;
    if (enginePathOptions.dfa() && !prog.hasPreviousMatchEnd() && prog.numLoopRegs() > 0) {
      int emptyStopBudget =
          (int)
              Math.min(
                  Compiler.DEFAULT_MAX_INST,
                  (long) prog.size() * EMPTY_STOP_DFA_MAX_INST_FACTOR
                      + EMPTY_STOP_DFA_MAX_INST_SLACK);
      Prog dfaProg = Compiler.compileForDfa(prepared, false, true, emptyStopBudget);
      this.dfaGroupZeroReliable = dfaProg != null;
      if (dfaProg == null) {
        dfaProg = Compiler.compileForDfa(prepared, false, false);
      }
      if (dfaProg != null) {
        Prog flattened = dfaProg.flattenedCopy();
        if (supportsDfa(flattened)) {
          this.flatDfaProg = flattened;
        }
      }
    } else {
      this.dfaGroupZeroReliable = prog.numLoopRegs() == 0;
    }

    this.astAnalysis = astAnalysis;
    MultiAnchorDescriptor resolvedMultiAnchor =
        multiAnchor != null ? multiAnchor : MultiAnchorDescriptor.NONE;
    this.prefix = resolvedMultiAnchor.prefix();
    this.prefixFoldCase = resolvedMultiAnchor.prefixFoldCase();
    this.prefixUnicodeFold = resolvedMultiAnchor.prefixUnicodeFold();
    this.prefixUtf8 =
        this.prefix == null || this.prefix.isEmpty()
            ? null
            : this.prefix.getBytes(StandardCharsets.UTF_8);
    this.anchoredPrefix = resolvedMultiAnchor.anchoredPrefix();
    this.anchoredPrefixUtf8 =
        this.anchoredPrefix == null || this.anchoredPrefix.isEmpty()
            ? null
            : this.anchoredPrefix.getBytes(StandardCharsets.UTF_8);
    this.matchDescriptor = matchDescriptor != null ? matchDescriptor : MatchDescriptor.NONE;
    this.utf8StartAccelerator =
        Utf8StartAccelerator.create(
            resolvedMultiAnchor, prog.hasWordBoundary(), prog.lineStartUnixLines());
    this.multiLiteralHasSelectiveClass =
        resolvedMultiAnchor.multiLiteralHasSelectiveClass(prog.hasWordBoundary());
    this.utf8StartPolicy =
        this.utf8StartAccelerator != null ? this.utf8StartAccelerator.policy() : null;
    // Fold the option into prepared literal data so the search methods need no extra guard.
    // An extra guard there can perturb C2 compilation of their inlined byte-scanning loops.
    String literalMatch =
        enginePathOptions.literalFastPaths() ? this.matchDescriptor.literalMatch() : null;
    // Folded literals use the UTF-8 engine, which cannot use the exact-literal byte tables.
    byte[] literalUtf8 =
        literalMatch == null || this.matchDescriptor.literalFoldCase()
            ? null
            : literalMatch.getBytes(StandardCharsets.UTF_8);
    if (literalUtf8 != null
        && this.utf8StartAccelerator instanceof Utf8StartAccelerator.Literal startLiteral
        && Arrays.equals(startLiteral.prefixUtf8(), literalUtf8)) {
      // The start accelerator of a literal pattern searches for the same bytes, so share its
      // tables rather than building a second copy.
      this.literalMatchUtf8 = startLiteral.prefixUtf8();
      this.literalMatchFailure = startLiteral.prefixUtf8Failure();
      this.literalMatchShifts = startLiteral.prefixUtf8Shifts();
      this.literalMatchRareByteOffset = startLiteral.rareByteOffset();
    } else {
      this.literalMatchUtf8 = literalUtf8;
      this.literalMatchFailure = literalUtf8 == null ? null : literalFailure(literalUtf8);
      this.literalMatchShifts = literalUtf8 == null ? null : literalShifts(literalUtf8);
      this.literalMatchRareByteOffset =
          literalUtf8 == null ? -1 : RarityOracle.rarestUtf8LiteralByteOffset(literalUtf8);
    }
    this.literalSearchPlan =
        literalMatch == null || this.matchDescriptor.literalFoldCase()
            ? null
            : StringLiteralSearch.Plan.compile(literalMatch);
    this.startsWithGraphemeClusterBoundary = startsWithGraphemeClusterBoundary;
    this.charClassPrefix = resolvedMultiAnchor.charClassPrefix();
    this.anchoredCharClassPrefix = resolvedMultiAnchor.anchoredCharClassPrefix();
    boolean wideLeadingExpansion =
        resolvedMultiAnchor.startPlan()
                instanceof MultiAnchorDescriptor.StartPlan.LeadingExpansion le
            && MultiAnchorCompiler.isWideLeadingClass(le.leadingClass());
    // A String program that searches every UTF-16 code unit may start at the low half of a
    // surrogate pair. A scalar backward walk can see the excluded pair and miss a valid start at
    // its low surrogate.
    this.stringStartAccelerator =
        wideLeadingExpansion && prog.searchesEveryUtf16Unit()
            ? null
            : StringStartAccelerator.create(
                resolvedMultiAnchor,
                prog.hasWordBoundary(),
                prog.searchesEveryUtf16Unit(),
                this.matchDescriptor);
    this.stringStartPolicy =
        this.stringStartAccelerator != null ? this.stringStartAccelerator.policy() : null;
    this.enginePathOptions = enginePathOptions;
    this.rejectPrefilter =
        RejectPrefilter.create(resolvedMultiAnchor, prog.searchesEveryUtf16Unit());
    this.innerLiteralSearch =
        enginePathOptions.startAcceleration()
                && enginePathOptions.literalFastPaths()
                && this.matchDescriptor.literalMatch() == null
                && !prog.anchorStart()
                && resolvedMultiAnchor.startPlan()
                    instanceof MultiAnchorDescriptor.StartPlan.Literal lit
                && !lit.foldCase()
            ? InnerLiteralSearch.compile(ast, rejectPrefilter)
            : null;
    // The start plan also covers non-ASCII, folded, and prefix-only alternations, which the
    // literal-alternation runner rejects, so ask the runner before analyzing captures for it.
    String[] exactAlternatives =
        this.matchDescriptor.literalMatch() == null
                && resolvedMultiAnchor.startPlan()
                    instanceof MultiAnchorDescriptor.StartPlan.MultiLiteral ml
                && !ml.foldCase()
                && !ml.prefixOnly()
                && (rejectPrefilter == null
                    || rejectPrefilter instanceof RejectPrefilter.DisjointLiterals)
            ? LiteralAlternation.exactAlternatives(ast)
            : null;
    // Analyze captures eagerly only for the small programs these runners accept.
    this.capturesAdmitFastPaths =
        numGroups() == 0
            || (((enginePathOptions.literalFastPaths()
                        && (this.matchDescriptor.literalMatch() != null
                            || exactAlternatives != null))
                    || (enginePathOptions.charClassMatchFastPaths()
                        && this.matchDescriptor.charClassRepeat() != null)
                    || shiftDfaShape())
                && fixedOffsetCaptures().derivableInBoth());
    // The literal-alternation runner skips canReject on its initial String find().
    // The filter's type still selects its window policy; fallback operations retain the filter.
    this.literalAlternation =
        capturesAdmitFastPaths
            ? LiteralAlternation.compile(
                exactAlternatives,
                rejectPrefilter instanceof RejectPrefilter.DisjointLiterals,
                enginePathOptions.dfa(),
                utf8StartAccelerator instanceof Utf8StartAccelerator.CharClass charClass
                    ? charClass
                    : null)
            : null;
    // OnePass and the reverse DFA bundle are built lazily on first relevant use and held via
    // SoftReference; forwardDfaSetup remains eager when the default find() runner usually uses it.
    this.defaultPreparedMatchRunner = createPreparedRunner(false);
    this.regionPreparedMatchRunner = createPreparedRunner(true);
    this.forwardDfaSupported = computeForwardDfaSupport();
    // Programs the forward DFA cannot run never need its setup.
    if (forwardDfaSupported && defaultFindUsuallyRunsForwardDfa()) {
      forwardDfaSetup();
    }
    RejectPrefilter baseFindReject =
        this.innerLiteralSearch == null || !this.forwardDfaSupported ? this.rejectPrefilter : null;
    RejectPrefilter utf8FindReject = baseFindReject;
    if (utf8FindReject != null
        && enginePathOptions.startAcceleration()
        && this.utf8StartAccelerator != null
        && !prog.anchorStart()
        // A wide expansion leaves short inputs to the forward search without scanning,
        // so it doesn't cover disjoint literals there.
        && !FindPlan.isWideLeadingExpansion(resolvedMultiAnchor.startPlan())) {
      utf8FindReject = RejectPrefilter.withoutDisjointLiterals(utf8FindReject);
      if (utf8FindReject != null
          && this.utf8StartAccelerator instanceof Utf8StartAccelerator.FixedOffset fo) {
        utf8FindReject = RejectPrefilter.withoutLiteral(utf8FindReject, fo.fixedOffset().literal());
      }
    }
    this.findPlan =
        FindPlan.create(
            resolvedMultiAnchor,
            baseFindReject,
            utf8FindReject,
            enginePathOptions.startAcceleration()
                && !prog.anchorStart()
                && stringStartAccelerator != null
                && utf8StartAccelerator != null);
    Regexp wholeInner = extractWholeInputInner(prepared.simplifiedSource());
    this.wholeInputOnMatch =
        wholeInner != null
            && forwardDfaSupported
            && !prog.hasPreviousMatchEnd()
            && !prog.anchorStart()
            && !prog.anchorEnd()
            && !prog.hasGraphemeSemantics()
            && !prog.searchesEveryUtf16Unit()
            && prog.numLoopRegs() == 0;
    this.wholeInputGreedyLeading =
        this.wholeInputOnMatch && isWholeInputGreedyLeading(prepared.simplifiedSource());
    StringStartAccelerator existenceStrAcc = null;
    Utf8StartAccelerator existenceUtf8Acc = null;
    RejectPrefilter existenceStrRej = this.findPlan.stringReject();
    RejectPrefilter existenceUtf8Rej = this.findPlan.utf8Reject();
    if (this.wholeInputOnMatch
        && (this.stringStartAccelerator == null || this.utf8StartAccelerator == null)) {
      Regexp factoredInner = MultiAnchorCompiler.factorAlternationsForLanguage(wholeInner);
      MultiAnchorDescriptor innerDesc =
          MultiAnchorCompiler.compile(factoredInner, flags, prog.hasWordBoundary());
      if (innerDesc != null && !FindPlan.isWideLeadingExpansion(innerDesc.startPlan())) {
        if (this.stringStartAccelerator == null) {
          existenceStrAcc =
              StringStartAccelerator.create(
                  innerDesc, prog.hasWordBoundary(), false, MatchDescriptor.NONE);
          existenceStrRej = filterExistenceStringReject(existenceStrRej, existenceStrAcc);
        }
        if (this.utf8StartAccelerator == null) {
          existenceUtf8Acc =
              Utf8StartAccelerator.create(
                  innerDesc, prog.hasWordBoundary(), prog.lineStartUnixLines());
          existenceUtf8Rej =
              filterExistenceUtf8Reject(existenceUtf8Rej, existenceUtf8Acc, innerDesc);
        }
      }
    }
    this.existenceStringAccelerator = existenceStrAcc;
    this.existenceUtf8Accelerator = existenceUtf8Acc;
    this.existenceStringReject = existenceStrRej;
    this.existenceUtf8Reject = existenceUtf8Rej;
    this.reverseInnerSearch =
        ReverseInnerSearch.compile(
            prepared.simplifiedSource(),
            resolvedMultiAnchor.startPlan(),
            reverseInnerPatternRejection(),
            reverseInnerMinInputUnits);
    if (reverseInnerSearch != null) {
      // Only the default runner gets the search: regions keep the ordinary path.
      RejectPrefilter reject = findPlan.reject(false);
      this.defaultPreparedMatchRunner =
          new Matcher.ReverseInnerPreparedRunner(
              reverseInnerSearch,
              defaultPreparedMatchRunner,
              reverseInnerReject(reverseInnerSearch, reject),
              reverseInnerTailReject(reverseInnerSearch, reject),
              prog.numCaptures());
    }
  }

  /** Called after construction, and after cache publication for a PatternSet member. */
  void notifyCompiled() {
    SafeReMatchDiagnostics listener = diagnostics();
    if (SafeReMatchDiagnostics.isEnabled(listener)) {
      listener.onPatternCompiled(new PatternCompiledEvent(descriptor()));
    }
  }

  /**
   * Returns whether the forward DFA implements every instruction of the program it would run. When
   * the source program has instructions it does not implement, flattening may still remove them as
   * unreachable; the flattened copy made to check is kept only if it is supported.
   */
  private boolean computeForwardDfaSupport() {
    if (!enginePathOptions.dfa() || prog.hasPreviousMatchEnd()) {
      return false;
    }
    // A loop-register program needs a separate variant, prepared above if supported.
    if (prog.numLoopRegs() > 0) {
      return flatDfaProg != null;
    }
    // Flattening only removes unreachable instructions, so a supported program stays supported.
    if (supportsDfa(prog)) {
      return true;
    }
    Prog flattened = prog.flattenedCopy();
    if (!supportsDfa(flattened)) {
      return false;
    }
    flatProg = flattened;
    return true;
  }

  /**
   * Returns whether the default runner's String {@code find()} usually runs the forward DFA. When
   * it does not, the forward DFA program and setup are built on first use by an operation that
   * needs them.
   *
   * <ul>
   *   <li>Literal and literal-alternation runners can search without it. A dense literal
   *       alternation can build it on demand when the search hands off to the DFA.
   *   <li>The single-class runner searches without it when the pattern is a single character class.
   *   <li>The start-anchored OnePass runner runs OnePass on inputs up to {@link
   *       Matcher#ONEPASS_TEXT_LIMIT_WITH_CAPTURES} when the pattern has capturing groups. Without
   *       groups, its limit is short enough that the forward DFA is the usual engine.
   * </ul>
   *
   * <p>Operations that build the forward DFA on first use for these patterns include region
   * searches, {@code asPredicate()} and {@code find(Utf8Input)} on single-class and OnePass
   * patterns, {@code replaceAll()} and {@code split()} on OnePass patterns, and OnePass searches
   * over longer inputs.
   *
   * <p>This runs before the default runner is wrapped for the reverse-inner search, which uses the
   * forward DFA. That search never applies to these runners: it requires an unaccelerated start
   * plan and no leading text anchor.
   */
  private boolean defaultFindUsuallyRunsForwardDfa() {
    Matcher.PreparedMatchRunner runner = defaultPreparedMatchRunner;
    if (runner instanceof Matcher.LazyShiftDfaPreparedRunner lazyShiftDfa) {
      // ShiftDfa serves only matches(); find() runs the wrapped runner.
      runner = lazyShiftDfa.fallback();
    }
    if (runner instanceof Matcher.LiteralPreparedRunner
        || runner instanceof Matcher.LiteralAlternationPreparedRunner
        || runner instanceof Matcher.CharClassRepeatPreparedRunner) {
      return false;
    }
    if (runner instanceof Matcher.SingleCharClassPreparedRunner) {
      return matchDescriptor.singleCharClass() == null;
    }
    if (runner instanceof Matcher.OnePassAnchoredPreparedRunner) {
      // OnePass is built lazily, so use cheap static checks here to keep forwardDfaSetup eager
      // when find() will usually fall back to the forward DFA (no captures, unanchored, or
      // nullable). Start-anchored capturing patterns that pass these checks but turn out not to be
      // OnePass (e.g. ^(.*):(.*)$) defer flatProg/forwardDfaSetup until first find().
      return numGroups() == 0 || !prog.anchorStart() || matchDescriptor.minMatchLength() == 0;
    }
    return true;
  }

  private static boolean canUseLiteralPreparedRunner(
      String literal, boolean capturesAdmitFastPaths, EnginePathOptions enginePathOptions) {
    return enginePathOptions.literalFastPaths() && literal != null && capturesAdmitFastPaths;
  }

  /**
   * Extracts the fast-path descriptor. {@code leadingClass} is the pattern's leading character
   * class scan table, if any; a single-class fast path for the same class shares its tables. {@code
   * anchorStart} is the compiled program's {@link Prog#anchorStart()}.
   */
  private static MatchDescriptor extractMatchDescriptor(
      Regexp sourceAst,
      Regexp metadataAst,
      Prog compiled,
      AstAnalysis astAnalysis,
      CharClassScanInfo leadingClass) {
    LiteralResult literalMatchResult = extractLiteralMatch(metadataAst, compiled.anchorStart());
    String literalMatch = literalMatchResult.literal();
    boolean literalFoldCase = literalMatchResult.foldCase();
    boolean literalUnicodeFold = literalMatchResult.unicodeFold();
    boolean hasUserCaptures = astAnalysis.hasUserCaptures();
    CharClassScanInfo singleCharClass =
        extractSingleCharClass(metadataAst, hasUserCaptures, leadingClass);
    CharClassMatchInfo ccMatch = extractCharClassMatch(metadataAst, hasUserCaptures, leadingClass);
    CharClassRepeat ccRepeat =
        literalMatch == null && singleCharClass == null && ccMatch == null
            ? CharClassRepeat.extract(sourceAst, compiled, leadingClass)
            : null;
    int minMatchLength = astAnalysis.minMatchLength();
    if (literalMatch == null
        && singleCharClass == null
        && ccMatch == null
        && ccRepeat == null
        && minMatchLength <= 0) {
      return MatchDescriptor.NONE;
    }
    return new MatchDescriptor(
        literalMatch,
        literalFoldCase,
        literalUnicodeFold,
        singleCharClass,
        ccMatch,
        ccRepeat,
        minMatchLength);
  }

  private static long nextPatternId() {
    long id = NEXT_PATTERN_ID.getAndIncrement();
    if (id <= 0) {
      throw new IllegalStateException("pattern diagnostics identifier space exhausted");
    }
    return id;
  }

  /**
   * Installs the process-wide synchronous match diagnostics listener.
   *
   * <p>The listener is invoked on compiling and matching threads and remains installed until
   * replaced. Use {@link SafeReMatchDiagnostics#NONE} to disable diagnostics.
   *
   * @param listener the listener to install
   */
  public static void setDiagnostics(SafeReMatchDiagnostics listener) {
    setDiagnosticsTarget(Objects.requireNonNull(listener, "listener"));
    MutableCallSite.syncAll(new MutableCallSite[] {DIAGNOSTICS_SITE});
  }

  /**
   * Returns the currently installed process-wide match diagnostics listener.
   *
   * @return the installed listener
   */
  public static SafeReMatchDiagnostics diagnostics() {
    try {
      return (SafeReMatchDiagnostics) DIAGNOSTICS_INVOKER.invokeExact();
    } catch (Throwable impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static void setDiagnosticsTarget(SafeReMatchDiagnostics listener) {
    DIAGNOSTICS_SITE.setTarget(MethodHandles.constant(SafeReMatchDiagnostics.class, listener));
  }

  /**
   * Compiles the given regular expression into a pattern with default flags.
   *
   * @param regex the expression to be compiled
   * @return the compiled pattern
   * @throws PatternSyntaxException if the expression's syntax is invalid
   */
  public static Pattern compile(String regex) {
    return compile(regex, 0);
  }

  /**
   * Compiles the given regular expression into a pattern with the given flags.
   *
   * @param regex the expression to be compiled
   * @param flags match flags, a bit mask of {@link #CASE_INSENSITIVE}, {@link #MULTILINE}, {@link
   *     #DOTALL}, {@link #UNICODE_CHARACTER_CLASS}, {@link #LITERAL}, {@link #COMMENTS}, {@link
   *     #UNIX_LINES}, and {@link #UNICODE_CASE}
   * @return the compiled pattern
   * @throws PatternSyntaxException if the expression's syntax is invalid
   * @throws IllegalArgumentException if the flags contain unsupported bits (e.g., {@code CANON_EQ})
   */
  public static Pattern compile(String regex, int flags) {
    return compile(regex, flags, EnginePathOptions.allEnabled());
  }

  static Pattern compile(String regex, int flags, EnginePathOptions enginePathOptions) {
    return compile(regex, flags, enginePathOptions, ReverseInnerSearch.RI_MIN_INPUT);
  }

  /**
   * Compiles with a different minimum remaining input, in UTF-16 units, for the reverse-inner
   * search (see {@link ReverseInnerSearch#minInputUnits()}), for tests and benchmarks.
   */
  static Pattern compileWithReverseInnerMinInput(String regex, int flags, int minInputUnits) {
    return compile(regex, flags, EnginePathOptions.allEnabled(), minInputUnits);
  }

  /**
   * Compiles an already-validated {@link PatternSet} member using {@link ParseFlags#NEVER_CAPTURE},
   * suppressing duplicate parse-time diagnostics and honoring {@code maxInst}.
   */
  static Pattern compileForPatternSet(String regex, int effectiveFlags, int maxInst) {
    int parseFlags = toParseFlags(effectiveFlags) | ParseFlags.NEVER_CAPTURE;
    return compileInternal(
        regex,
        effectiveFlags,
        parseFlags,
        maxInst,
        false,
        EnginePathOptions.allEnabled(),
        ReverseInnerSearch.RI_MIN_INPUT);
  }

  private static Pattern compile(
      String regex, int flags, EnginePathOptions enginePathOptions, int reverseInnerMinInputUnits) {
    validateFlags(flags);
    Objects.requireNonNull(enginePathOptions, "enginePathOptions");
    int effectiveFlags = effectiveFlags(flags);
    int parseFlags = toParseFlags(effectiveFlags);
    Pattern result =
        compileInternal(
            regex,
            effectiveFlags,
            parseFlags,
            Compiler.DEFAULT_MAX_INST,
            true,
            enginePathOptions,
            reverseInnerMinInputUnits);
    result.notifyCompiled();
    return result;
  }

  private static Pattern compileInternal(
      String regex,
      int effectiveFlags,
      int parseFlags,
      int maxInst,
      boolean emitParseDiagnostics,
      EnginePathOptions enginePathOptions,
      int reverseInnerMinInputUnits) {
    Parser.ParseResult parsed =
        emitParseDiagnostics
            ? Parser.parsePattern(regex, parseFlags)
            : Parser.parsePatternWithoutDiagnostics(regex, parseFlags);
    Regexp re = parsed.regexp();
    Compiler.Prepared prepared = Compiler.prepare(re);
    Prog compiled = Compiler.compile(prepared, false, false, maxInst);
    if (compiled == null) {
      throw new PatternSyntaxException("compiled program too large", regex, -1);
    }
    compiled.setUnixLines((effectiveFlags & UNIX_LINES) != 0);
    compiled.setHasSupplementary(parsed.hasSupplementary());
    // Language-shape accelerators should see through source-only grouping. Correctness guards
    // below still inspect the source AST because source quantifiers carry matching semantics that
    // simplification deliberately lowers away.
    Regexp metadataAst = prepared.simplifiedSource();
    AstAnalysis astAnalysis = AstAnalysis.analyze(re);
    MultiAnchorDescriptor multiAnchor =
        MultiAnchorCompiler.compile(metadataAst, effectiveFlags, compiled.hasWordBoundary());
    MatchDescriptor matchDescriptor =
        extractMatchDescriptor(
            re,
            metadataAst,
            compiled,
            astAnalysis,
            multiAnchor != null ? multiAnchor.charClassPrefix() : null);
    boolean startsWithGcb =
        compiled.hasGraphemeSemantics() && startsWithGraphemeClusterBoundary(metadataAst);
    if (compiled.hasGraphemeSemantics()) {
      // Ordinary search and capture recovery reach these tables for grapheme programs in both
      // representations. Keep that initialization out of first execution, even when the other
      // character classes are ASCII-only. Eliminated grapheme operands need no preparation.
      GraphemeSupport.prepareTables();
    }
    // The constructor eagerly prepares the applicable engine analysis and setup.
    return new Pattern(
        regex,
        effectiveFlags,
        parseFlags,
        compiled,
        prepared,
        re,
        astAnalysis,
        matchDescriptor,
        startsWithGcb,
        multiAnchor,
        enginePathOptions,
        reverseInnerMinInputUnits);
  }

  /**
   * Compiles the given regular expression and attempts to match the given input against it. This is
   * equivalent to {@code Pattern.compile(regex).matcher(input).matches()}.
   *
   * @param regex the expression to be compiled
   * @param input the character sequence to be matched
   * @return {@code true} if the entire input matches the pattern
   * @throws PatternSyntaxException if the expression's syntax is invalid
   */
  public static boolean matches(String regex, CharSequence input) {
    return compile(regex).matcher(input).matches();
  }

  /**
   * Materializes a {@link CharSequence} by reading through {@code charAt()}, so custom
   * implementations that do not override {@code toString()} are handled correctly.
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

  /**
   * Returns a literal pattern string for the specified string. Metacharacters and escape sequences
   * in the returned string will have no special meaning.
   *
   * @param s the string to be literalized
   * @return a literal pattern string
   */
  public static String quote(String s) {
    // Use \Q...\E quoting. If the string contains \E, split around it.
    if (!s.contains("\\E")) {
      return "\\Q" + s + "\\E";
    }
    StringBuilder sb = new StringBuilder();
    sb.append("\\Q");
    int last = 0;
    int idx;
    while ((idx = s.indexOf("\\E", last)) != -1) {
      sb.append(s, last, idx);
      sb.append("\\E\\\\E\\Q");
      last = idx + 2;
    }
    sb.append(s, last, s.length());
    sb.append("\\E");
    return sb.toString();
  }

  /**
   * Creates a matcher that will match the given input against this pattern.
   *
   * @param input the character sequence to be matched
   * @return a new matcher for this pattern
   */
  public Matcher matcher(CharSequence input) {
    return new Matcher(this, input);
  }

  /**
   * Creates a matcher over UTF-8 input whose positions are relative byte offsets.
   *
   * @param input borrowed UTF-8 input retained for the lifetime of the matcher
   * @return a new, non-thread-safe UTF-8 matcher
   */
  public Utf8Matcher matcher(Utf8Input input) {
    return new Utf8Matcher(this, input);
  }

  /**
   * Returns whether this pattern occurs in the supplied UTF-8 input.
   *
   * @param input borrowed UTF-8 input retained only for this call
   * @return whether the pattern occurs
   */
  public boolean find(Utf8Input input) {
    ArrayUtf8Input arrayInput = (ArrayUtf8Input) Objects.requireNonNull(input, "input");
    if (!canFindWithoutMatcher()) {
      return new Utf8Matcher(this, arrayInput).find();
    }
    Utf8InputScanner scanner = arrayInput.scanner();
    SafeReMatchDiagnostics listener = diagnostics();
    if (SafeReMatchDiagnostics.isEnabled(listener)) {
      return findWithDiagnostics(scanner);
    }
    if (literalAlternation != null) {
      return findWithLiteralAlternation(scanner);
    }
    CharClassRepeat charClassRepeat = matchDescriptor.charClassRepeat();
    if (charClassRepeat != null
        && enginePathOptions.charClassMatchFastPaths()
        && capturesAdmitFastPaths) {
      return charClassRepeat.find(scanner, 0) != CharClassRepeat.NO_MATCH;
    }
    return findWithoutDiagnostics(scanner);
  }

  long findLiteralAlternationAfterDfa(InputScanner scanner, int from) {
    return literalAlternation != null && enginePathOptions.literalFastPaths()
        ? literalAlternation.findAfterDfa(scanner, from)
        : LiteralAlternation.FALLBACK;
  }

  /**
   * Answers {@link #find(Utf8Input)} with the literal-alternation search when it applies. Kept out
   * of {@link #findWithoutDiagnostics}, whose compiled code is sensitive to its bytecode size.
   */
  private boolean findWithLiteralAlternation(Utf8InputScanner scanner) {
    long match =
        enginePathOptions.literalFastPaths()
            ? literalAlternation.find(scanner, 0)
            : LiteralAlternation.FALLBACK;
    if (match < LiteralAlternation.FALLBACK) {
      return findAfterLiteralAlternation(scanner, LiteralAlternation.fallbackStart(match), null);
    }
    return match == LiteralAlternation.FALLBACK
        ? findWithoutDiagnostics(scanner)
        : match != LiteralAlternation.NO_MATCH;
  }

  /** Continues an existence search for complete literals from the first unresolved start. */
  private boolean findAfterLiteralAlternation(
      Utf8InputScanner scanner, int from, DiagnosticAccumulator diagnostics) {
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      diagnostics.incrementForwardDfaSearchCount();
    }
    Dfa.SearchResult result =
        forwardExistenceDfa().searchExists(scanner, from, false, false, AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      if (diagnostics != null) {
        diagnostics.boundary(MatchStrategy.DFA);
      }
      return result.matched();
    }
    if (diagnostics != null) {
      diagnostics.decision(
          MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      diagnostics.boundary(MatchStrategy.LITERAL_ALTERNATION);
    }
    return literalAlternation.findAfterDfa(scanner, from) != LiteralAlternation.NO_MATCH;
  }

  /**
   * Returns whether the matcher-free existence searches ({@link #find(Utf8Input)} and {@link
   * #asPredicate()}) can answer for this pattern.
   *
   * <p>Those paths use cheap checks followed by a forward existence DFA or an end-anchored reverse
   * search, with exact verification and fallback. The flattened forward DFA may prove existence
   * even when the original program has loop registers. Programs unsupported by the forward DFA
   * retain the matcher's strategy sequence.
   */
  private boolean canFindWithoutMatcher() {
    return forwardDfaSupported;
  }

  boolean findWithDiagnostics(Utf8InputScanner scanner) {
    SafeReMatchDiagnostics listener = diagnostics();
    DiagnosticAccumulator accumulator = new DiagnosticAccumulator();
    boolean matched = findWithDiagnostics(scanner, accumulator);
    accumulator.matchCount(matched ? 1 : 0);
    MatchOutcome outcome = matched ? MatchOutcome.MATCH : MatchOutcome.NO_MATCH;
    OperationDiagnostics event =
        accumulator.toEvent(
            descriptor(), MatchOperation.FIND, outcome, CaptureMode.NONE, scanner.length());
    listener.onOperationCompleted(event);
    return matched;
  }

  private boolean findLiteralMatch(Utf8InputScanner scanner) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LIT);
    }
    if (prog.anchorStart()) {
      return scanner.startsWith(literalMatchUtf8, 0);
    }
    return scanner.indexOf(
            literalMatchUtf8,
            literalMatchFailure,
            literalMatchShifts,
            0,
            literalMatchRareByteOffset)
        >= 0;
  }

  @MaxBytecodeSize(
      value = 424,
      reason =
          "Entry: find(Utf8Input) without diagnostics, once per call. Its compiled code is"
              + " sensitive to its bytecode size, so the cap is its current size. A/B UTF-8 find"
              + " rows before raising this.")
  boolean findWithoutDiagnostics(Utf8InputScanner scanner) {
    int length = scanner.length();
    if (matchDescriptor.minMatchLength() > 0 && length < matchDescriptor.minMatchLength()) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.MINLEN);
      }
      return false;
    }
    if (literalMatchUtf8 != null && !literalFoldCase()) {
      return findLiteralMatch(scanner);
    }
    if (prog.anchorStart()) {
      if (anchoredPrefixUtf8 != null) {
        if (!scanner.startsWith(anchoredPrefixUtf8, 0)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return false;
        }
      } else if (anchoredCharClassPrefix != null) {
        if (scanner.length() == 0) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return false;
        }
        int cp = scanner.codePointAt(0);
        if (!anchoredCharClassPrefix.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return false;
        }
      }
    }
    int endAnchoredStart = endAnchoredSearchStart(scanner, 0, false, null);
    if (endAnchoredStart == -1) {
      return false;
    }
    if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart)) {
      return true;
    }
    if (wholeInputOnMatch) {
      return findWholeInputWithoutDiagnostics(scanner, length);
    }
    RejectPrefilter findRejectPrefilter = findPlan.utf8Reject();
    int rejectMode = findPlan.rejectMode(findRejectPrefilter, length, true);
    if (rejectMode == FindPlan.REJECT_FIRST
        && findRejectPrefilter.canReject(null, scanner, 0, enginePathOptions)) {
      return false;
    }
    int searchStart = 0;
    boolean startPositionPreselected = false;
    if (enginePathOptions.startAcceleration()
        && utf8StartAccelerator != null
        && !prog.anchorStart()) {
      searchStart = findNextUtf8StartCandidate(scanner, null);
      if (searchStart < 0
          || (FindPlan.rejectsTail(rejectMode, length - searchStart)
              && findRejectPrefilter.canRejectTail(
                  null, scanner, searchStart, enginePathOptions))) {
        return false;
      }
      startPositionPreselected = true;
    }
    if (endAnchoredStart == END_ANCHORED_SEARCH_DEFERRED) {
      endAnchoredStart = endAnchoredSearchStart(scanner, searchStart, false, null, false);
      if (endAnchoredStart == -1) {
        return false;
      }
      if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart)) {
        return true;
      }
    }
    // The forward DFA checks a stripped end anchor itself, as the matcher's DFA pass relies on, so
    // end-anchored programs that the reverse probe could not settle avoid the NFA here too.
    Dfa.SearchResult result =
        forwardExistenceDfa()
            .searchExists(
                scanner,
                searchStart,
                prog.anchorStart(),
                startPositionPreselected,
                AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      return result.matched();
    }
    return Nfa.search(
            nfaProg(prog),
            scanner,
            searchStart,
            length,
            length,
            0,
            Nfa.Anchor.UNANCHORED,
            Nfa.MatchKind.FIRST_MATCH,
            0,
            null)
        != null;
  }

  private boolean findWholeInputWithoutDiagnostics(Utf8InputScanner scanner, int length) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.WHOLE);
    }
    RejectPrefilter findRejectPrefilter = findPlan.utf8Reject();
    if (probeWholeInputTail(scanner, null, 0, findRejectPrefilter, null)) {
      return true;
    }
    boolean useStartAcceleration = enginePathOptions.startAcceleration();
    if (useStartAcceleration && existenceUtf8Accelerator != null) {
      findRejectPrefilter = existenceUtf8Reject;
    }
    int rejectMode = findPlan.rejectMode(findRejectPrefilter, length, true);
    if (rejectMode == FindPlan.REJECT_FIRST
        && findRejectPrefilter.canReject(null, scanner, 0, enginePathOptions)) {
      return false;
    }
    int searchStart = 0;
    boolean startPositionPreselected = false;
    if (useStartAcceleration && utf8StartAccelerator != null) {
      searchStart = findNextUtf8StartCandidate(scanner, null);
      startPositionPreselected = true;
    } else if (useStartAcceleration && existenceUtf8Accelerator != null) {
      searchStart = findExistenceUtf8Candidate(scanner, 0, null);
      startPositionPreselected = true;
    }
    if (startPositionPreselected
        && (searchStart < 0
            || (FindPlan.rejectsTail(rejectMode, length - searchStart)
                && findRejectPrefilter.canRejectTail(
                    null, scanner, searchStart, enginePathOptions)))) {
      return false;
    }
    Dfa.SearchResult result =
        forwardExistenceDfa()
            .searchExists(
                scanner, searchStart, false, startPositionPreselected, AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      return result.matched();
    }
    return Nfa.search(
            nfaProg(prog),
            scanner,
            searchStart,
            length,
            length,
            0,
            Nfa.Anchor.UNANCHORED,
            Nfa.MatchKind.FIRST_MATCH,
            0,
            null)
        != null;
  }

  @ColdPath("Runs only with diagnostics enabled.")
  private boolean findWithDiagnostics(Utf8InputScanner scanner, DiagnosticAccumulator diagnostics) {
    int length = scanner.length();
    if (matchDescriptor.minMatchLength() > 0 && length < matchDescriptor.minMatchLength()) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.MINLEN);
      }
      diagnostics.boundary(MatchStrategy.LENGTH);
      return false;
    }
    if (literalMatchUtf8 != null && !literalFoldCase()) {
      boolean matched = findLiteralMatch(scanner);
      diagnostics.boundary(MatchStrategy.LITERAL);
      return matched;
    }
    if (literalAlternation != null && enginePathOptions.literalFastPaths()) {
      long match = literalAlternation.find(scanner, 0);
      if (match < LiteralAlternation.FALLBACK) {
        return findAfterLiteralAlternation(
            scanner, LiteralAlternation.fallbackStart(match), diagnostics);
      }
      if (match != LiteralAlternation.FALLBACK) {
        diagnostics.boundary(MatchStrategy.LITERAL_ALTERNATION);
        return match != LiteralAlternation.NO_MATCH;
      }
    }
    CharClassRepeat charClassRepeat = matchDescriptor.charClassRepeat();
    if (charClassRepeat != null
        && enginePathOptions.charClassMatchFastPaths()
        && capturesAdmitFastPaths) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.CLASS_RUN);
      }
      diagnostics.boundary(MatchStrategy.CHARACTER_CLASS);
      return charClassRepeat.find(scanner, 0) != CharClassRepeat.NO_MATCH;
    }
    if (prog.anchorStart()) {
      if (anchoredPrefixUtf8 != null) {
        if (!scanner.startsWith(anchoredPrefixUtf8, 0)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          diagnostics.participate(MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER);
          diagnostics.boundary(MatchStrategy.LITERAL);
          return false;
        }
      } else if (anchoredCharClassPrefix != null) {
        if (scanner.length() == 0) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          diagnostics.participate(MatchStrategy.CHARACTER_CLASS, StrategyRole.REJECT_PREFILTER);
          diagnostics.boundary(MatchStrategy.CHARACTER_CLASS);
          return false;
        }
        int cp = scanner.codePointAt(0);
        if (!anchoredCharClassPrefix.contains(cp)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          diagnostics.participate(MatchStrategy.CHARACTER_CLASS, StrategyRole.REJECT_PREFILTER);
          diagnostics.boundary(MatchStrategy.CHARACTER_CLASS);
          return false;
        }
      }
    }
    int endAnchoredStart = endAnchoredSearchStart(scanner, 0, false, diagnostics);
    if (endAnchoredStart == -1) {
      return false;
    }
    if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart, diagnostics)) {
      return true;
    }
    RejectPrefilter findRejectPrefilter = findPlan.utf8Reject();
    if (wholeInputOnMatch) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.WHOLE);
      }
      if (probeWholeInputTail(scanner, null, 0, findRejectPrefilter, diagnostics)) {
        diagnostics.boundary(MatchStrategy.DFA);
        return true;
      }
      if (enginePathOptions.startAcceleration() && existenceUtf8Accelerator != null) {
        findRejectPrefilter = existenceUtf8Reject;
      }
    }
    int rejectMode = findPlan.rejectMode(findRejectPrefilter, length, true);
    if (rejectMode == FindPlan.REJECT_FIRST
        && rejectsWithDiagnostics(findRejectPrefilter, scanner, 0, diagnostics)) {
      return false;
    }
    int searchStart = 0;
    boolean startPositionPreselected = false;
    if (enginePathOptions.startAcceleration()
        && utf8StartAccelerator != null
        && !prog.anchorStart()) {
      searchStart = findNextUtf8StartCandidate(scanner, diagnostics);
      if (searchStart < 0
          || (FindPlan.rejectsTail(rejectMode, length - searchStart)
              && rejectsTailWithDiagnostics(
                  findRejectPrefilter, scanner, searchStart, diagnostics))) {
        return false;
      }
      startPositionPreselected = true;
    } else if (wholeInputOnMatch
        && enginePathOptions.startAcceleration()
        && existenceUtf8Accelerator != null) {
      searchStart = findExistenceUtf8Candidate(scanner, 0, diagnostics);
      if (searchStart < 0
          || (FindPlan.rejectsTail(rejectMode, length - searchStart)
              && rejectsTailWithDiagnostics(
                  findRejectPrefilter, scanner, searchStart, diagnostics))) {
        return false;
      }
      startPositionPreselected = true;
    }
    if (endAnchoredStart == END_ANCHORED_SEARCH_DEFERRED) {
      endAnchoredStart = endAnchoredSearchStart(scanner, searchStart, false, diagnostics, false);
      if (endAnchoredStart == -1) {
        return false;
      }
      if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart, diagnostics)) {
        return true;
      }
    }
    diagnostics.participate(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
    diagnostics.incrementForwardDfaSearchCount();
    Dfa.SearchResult result =
        forwardExistenceDfa()
            .searchExists(
                scanner,
                searchStart,
                prog.anchorStart(),
                startPositionPreselected,
                AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      diagnostics.boundary(MatchStrategy.DFA);
      return result.matched();
    }
    diagnostics.decision(
        MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
    boolean matched =
        Nfa.search(
                nfaProg(prog),
                scanner,
                searchStart,
                length,
                length,
                0,
                Nfa.Anchor.UNANCHORED,
                Nfa.MatchKind.FIRST_MATCH,
                0,
                null)
            != null;
    diagnostics.boundary(MatchStrategy.NFA);
    return matched;
  }

  /** Shares candidate selection between the diagnostic and non-diagnostic matcher-free paths. */
  private int findNextUtf8StartCandidate(
      Utf8InputScanner scanner, DiagnosticAccumulator diagnostics) {
    MatchStrategy strategy = utf8StartPolicy.strategy();
    if (diagnostics != null && strategy != null) {
      diagnostics.participate(strategy, StrategyRole.START_ACCELERATION);
    }
    if (findPlan.existenceStartsAtInner()
        && utf8StartAccelerator instanceof Utf8StartAccelerator.LeadingExpansion le) {
      // Existence does not need the expanded match start (see FindPlan#existenceStartsAtInner).
      // One ordinary search from the inner candidate verifies the tail and handles later
      // candidates, so no probe, walk back or second search is needed.
      if (findPlan.skipsExistenceScan(scanner.length())) {
        return 0;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.START);
      }
      int candidate = le.findInnerCandidate(scanner, 0);
      if (candidate >= 0) {
        return findPlan.existenceStart(candidate);
      }
    } else {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.START);
      }
      int candidate = Utf8StartAccelerator.findNextCandidate(utf8StartAccelerator, scanner, 0);
      if (candidate >= 0) {
        return candidate;
      }
    }
    if (diagnostics != null && strategy != null) {
      diagnostics.boundary(strategy);
    }
    return -1;
  }

  /**
   * Proposes a start of an end-anchored search before any forward prefix scan. With {@code
   * leftmostStart}, scans for the leftmost start needed for spans; otherwise stops at the first
   * accepted candidate for existence-only matching. Returns {@code -1} for a proven rejection,
   * {@link #END_ANCHORED_SEARCH_DEFERRED} when the probe needs rejection and start acceleration
   * before one full retry, or {@link #END_ANCHORED_SEARCH_FALLBACK} when ordinary search is
   * required. A proposed start requires exact verification unless {@link
   * #endAnchoredStartHasExactEnd} proves its bounds; failed verification falls back to ordinary
   * search.
   */
  int endAnchoredSearchStart(
      InputScanner scanner,
      int searchFrom,
      boolean leftmostStart,
      DiagnosticAccumulator diagnostics) {
    return endAnchoredSearchStart(scanner, searchFrom, leftmostStart, diagnostics, true);
  }

  /** A deferred probe may retry once after ordinary rejection and start acceleration. */
  int endAnchoredSearchStart(
      InputScanner scanner,
      int searchFrom,
      boolean leftmostStart,
      DiagnosticAccumulator diagnostics,
      boolean speculative) {
    if (!prog.anchorEnd()
        || scanner.length() < MIN_REVERSE_FIRST_LEN
        || !enginePathOptions.dfa()
        || !enginePathOptions.reverseDfa()
        || !canUseReverseDfa()) {
      return END_ANCHORED_SEARCH_FALLBACK;
    }
    if (terminalPrefilterRejects(scanner, searchFrom, diagnostics)) {
      return -1;
    }
    Prog reverseProgram = flatReverseDfaProg();
    if (reverseProgram == null
        || reverseProgram.hasGraphemeSemantics()
        || reverseProgram.numLoopRegs() != 0) {
      return END_ANCHORED_SEARCH_FALLBACK;
    }
    Dfa reverse = reverseDfa();
    if (reverse == null) {
      return END_ANCHORED_SEARCH_FALLBACK;
    }
    // A literal run needs at most four UTF-8 units per consuming instruction. Leave a small
    // minimum for short loops; exceeding the probe defers to ordinary start acceleration.
    int probeUnits =
        (int)
            Math.min(
                Integer.MAX_VALUE,
                Math.max(MIN_END_ANCHORED_PROBE_UNITS, 4L * reverseProgram.size()));
    return searchEndAnchoredStart(
        reverse,
        scanner,
        searchFrom,
        leftmostStart,
        diagnostics,
        speculative ? probeUnits : Integer.MAX_VALUE);
  }

  @MaxBytecodeSize(value = 430, reason = "Entry: end-anchored start search, once per find().")
  private int searchEndAnchoredStart(
      Dfa reverse,
      InputScanner scanner,
      int searchFrom,
      boolean leftmostStart,
      DiagnosticAccumulator diagnostics,
      int maxInputUnits) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.ENDREV);
    }
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      diagnostics.incrementReverseDfaSearchCount();
    }
    int length = scanner.length();
    Dfa.SearchResult result =
        reverse.doSearchReverse(scanner, length, searchFrom, true, leftmostStart, maxInputUnits);
    int start = -1;
    boolean ambiguous = false;
    boolean budgetExceeded = result == null;
    boolean windowExceeded = result != null && result.scanLimitReached();
    if (result != null && result.matched() && result.pos() >= searchFrom) {
      start = result.pos();
      ambiguous = result.ambiguous();
    }
    // Non-multiline $ also accepts the position before a final line terminator. Span searches
    // compare both endpoints for the leftmost start; exact matching decides the prioritized end.
    if (!budgetExceeded && prog.dollarAnchorEnd()) {
      int trailingStart = scanner.trailingLineTerminatorStart(prog.dollarAnchorUnixLines(), length);
      if (trailingStart >= searchFrom) {
        if (diagnostics != null) {
          diagnostics.incrementReverseDfaSearchCount();
        }
        Dfa.SearchResult alternative =
            reverse.doSearchReverse(
                scanner, trailingStart, searchFrom, true, leftmostStart, maxInputUnits);
        budgetExceeded = alternative == null;
        windowExceeded |= alternative != null && alternative.scanLimitReached();
        if (alternative != null
            && alternative.matched()
            && alternative.pos() >= searchFrom
            && (start < 0 || alternative.pos() < start)) {
          start = alternative.pos();
          ambiguous = alternative.ambiguous();
        }
      }
    }
    if (budgetExceeded || (leftmostStart && ambiguous)) {
      if (diagnostics != null) {
        diagnostics.decision(
            MatchStrategy.DFA,
            budgetExceeded ? StrategyDisposition.FALLBACK : StrategyDisposition.BYPASSED,
            budgetExceeded
                ? StrategyReason.DFA_BUDGET_EXCEEDED
                : StrategyReason.AUTHORITATIVE_BOUNDS_REQUIRED);
      }
      return END_ANCHORED_SEARCH_FALLBACK;
    }
    if (windowExceeded && (leftmostStart || start < 0)) {
      if (diagnostics != null) {
        diagnostics.decision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.WORK_BUDGET_EXCEEDED);
      }
      return END_ANCHORED_SEARCH_DEFERRED;
    }
    if (start < 0 && diagnostics != null) {
      diagnostics.boundary(MatchStrategy.DFA);
    }
    return start;
  }

  /**
   * Verifies an accepted reverse candidate. A proved fixed end needs no new scan. Other candidates
   * use the same forward-DFA gate as {@code Matcher}, followed by BitState or NFA fallback.
   */
  private boolean findAt(InputScanner scanner, int start) {
    return findAt(scanner, start, null);
  }

  @MaxBytecodeSize(
      value = 390,
      reason = "Entry: find() dispatch from a start position, once per call.")
  private boolean findAt(InputScanner scanner, int start, DiagnosticAccumulator diagnostics) {
    int length = scanner.length();
    if (endAnchoredStartHasExactEnd(scanner)) {
      if (diagnostics != null) {
        diagnostics.participate(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
        diagnostics.boundary(MatchStrategy.DFA);
      }
      return true;
    }
    if (shouldUseDfaEndVerification(length - start) && forwardDfaSupported()) {
      if (diagnostics != null) {
        diagnostics.participate(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
        diagnostics.incrementForwardDfaSearchCount();
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.FWD);
      }
      Dfa.SearchResult result = forwardFirstMatchDfa().doSearch(scanner, start, true, false);
      if (result != null) {
        if (diagnostics != null) {
          diagnostics.boundary(MatchStrategy.DFA);
        }
        return result.matched();
      }
      if (diagnostics != null) {
        diagnostics.decision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      }
    }
    int maxBitStateLen = BitState.maxTextSize(prog);
    if (enginePathOptions.bitState() && maxBitStateLen >= 0 && length - start <= maxBitStateLen) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.BITSTATE);
      }
      if (diagnostics != null) {
        diagnostics.participate(MatchStrategy.BIT_STATE, StrategyRole.CANDIDATE_VERIFICATION);
      }
      ThreadCache cache = getOrCreateThreadCache();
      BitState bitState =
          BitState.getOrCreate(
              borrowBitState(cache), prog, scanner, start, length, 2, false, prog.anchorEnd());
      int[] result = bitState.doSearch(start, start, true);
      returnBitState(cache, bitState);
      if (!bitState.budgetExceeded()) {
        if (result != null && diagnostics != null) {
          diagnostics.boundary(MatchStrategy.BIT_STATE);
        }
        return result != null;
      }
      if (diagnostics != null) {
        diagnostics.decision(
            MatchStrategy.BIT_STATE,
            StrategyDisposition.FALLBACK,
            StrategyReason.WORK_BUDGET_EXCEEDED);
      }
    }
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.NFA, StrategyRole.CANDIDATE_VERIFICATION);
    }
    boolean matched =
        Nfa.search(
                nfaProg(prog),
                scanner,
                start,
                scanner.length(),
                scanner.length(),
                0,
                Nfa.Anchor.ANCHORED,
                Nfa.MatchKind.FIRST_MATCH,
                0,
                null)
            != null;
    if (matched && diagnostics != null) {
      diagnostics.boundary(MatchStrategy.NFA);
    }
    return matched;
  }

  /**
   * Whether an accepted reverse candidate proves exact bounds without a forward pass. The proof
   * applies independently of candidate length; inner captures still require the exact engine.
   *
   * <p>For programs containing only consumers and ordinary epsilon transitions, reversing a
   * successful path preserves recognition. Span callers have already requested the longest
   * unambiguous reverse result to establish the leftmost start; Boolean callers need only an
   * accepting path. With a single allowed end, every forward accepting path at that start has the
   * same group-zero bounds, regardless of greediness or alternation priority. Captures can
   * therefore be resolved later against the original program and these exact bounds. Internal
   * assertions, progress guards, graphemes and alternate dollar endpoints retain forward
   * verification. The reverse program's volatile publication makes its language proof visible.
   */
  boolean endAnchoredStartHasExactEnd(InputScanner scanner) {
    return reverseDfaState == REVERSE_DFA_CONTEXT_FREE && hasUniqueEndAnchoredEndpoint(scanner);
  }

  /** Returns whether the end anchor has only one eligible endpoint on this input. */
  private boolean hasUniqueEndAnchoredEndpoint(InputScanner scanner) {
    return !prog.dollarAnchorEnd()
        || scanner.trailingLineTerminatorStart(prog.dollarAnchorUnixLines(), scanner.length()) < 0;
  }

  /** Keeps short unproved candidates on BitState and avoids NFA work on longer ones. */
  boolean shouldUseDfaEndVerification(int inputUnits) {
    return inputUnits >= MIN_DFA_END_VERIFICATION_UNITS;
  }

  private static boolean hasContextFreeLanguage(Prog program) {
    for (int i = 0; i < program.size(); i++) {
      switch (program.opCode(i)) {
        case InstOp.OP_ALT,
            InstOp.OP_ALT_MATCH,
            InstOp.OP_CHAR_RANGE,
            InstOp.OP_CAPTURE,
            InstOp.OP_MATCH,
            InstOp.OP_NOP,
            InstOp.OP_FAIL,
            InstOp.OP_CHAR_CLASS -> {}
        default -> {
          return false;
        }
      }
    }
    return true;
  }

  static int[] literalFailure(byte[] literal) {
    int[] failure = new int[literal.length];
    int matched = 0;
    for (int index = 1; index < literal.length; index++) {
      while (matched > 0 && literal[index] != literal[matched]) {
        matched = failure[matched - 1];
      }
      if (literal[index] == literal[matched]) {
        matched++;
      }
      failure[index] = matched;
    }
    return failure;
  }

  static int[] literalShifts(byte[] literal) {
    if (literal.length < 2) {
      return null;
    }
    int[] shifts = new int[256];
    Arrays.fill(shifts, literal.length);
    for (int index = 0; index < literal.length - 1; index++) {
      shifts[literal[index] & 0xFF] = literal.length - index - 1;
    }
    return shifts;
  }

  /**
   * Returns the match flags specified when this pattern was compiled.
   *
   * @return the match flags
   */
  public int flags() {
    return flags;
  }

  /**
   * Returns the regular expression from which this pattern was compiled.
   *
   * @return the source of this pattern
   */
  public String pattern() {
    return pattern;
  }

  /**
   * Splits the given input around matches of this pattern. Trailing empty strings are discarded.
   *
   * @param input the character sequence to be split
   * @return the array of strings computed by splitting the input around matches of this pattern
   */
  public String[] split(CharSequence input) {
    return split(input, 0);
  }

  /**
   * Splits the given input around matches of this pattern.
   *
   * <p>The {@code limit} parameter controls the number of times the pattern is applied:
   *
   * <ul>
   *   <li>If {@code limit > 0}, the pattern is applied at most {@code limit - 1} times, and the
   *       resulting array will have at most {@code limit} entries.
   *   <li>If {@code limit == 0}, the pattern is applied as many times as possible, and trailing
   *       empty strings are discarded.
   *   <li>If {@code limit < 0}, the pattern is applied as many times as possible, and trailing
   *       empty strings are retained.
   * </ul>
   *
   * @param input the character sequence to be split
   * @param limit the result threshold
   * @return the array of strings computed by splitting the input around matches of this pattern
   */
  public String[] split(CharSequence input, int limit) {
    String text = charSequenceToString(input);
    Matcher m = matcher(text);
    Matcher.SplitBuffer buffer = new Matcher.SplitBuffer();
    int matchesCount = m.findSplitPositions(limit, buffer);
    if (matchesCount == 0) {
      return new String[] {text};
    }
    int partsCount = (limit > 0) ? Math.min(limit, matchesCount + 1) : matchesCount + 1;
    String[] parts = new String[partsCount];
    int last = 0;
    int i = 0;
    while (i < partsCount - 1) {
      int start = buffer.array[2 * i];
      int end = buffer.array[2 * i + 1];
      parts[i] = text.substring(last, start);
      last = end;
      i++;
    }
    parts[i] = text.substring(last);

    if (limit == 0) {
      int end = partsCount;
      while (end > 0 && parts[end - 1].isEmpty()) {
        end--;
      }
      if (end < partsCount) {
        parts = Arrays.copyOf(parts, end);
      }
    }
    return parts;
  }

  /**
   * Splits the given input around matches of this pattern, returning both the substrings between
   * matches and the matching delimiters, interleaved. The resulting array alternates between
   * substrings and delimiters: {@code [substring, delimiter, substring, delimiter, ...,
   * substring]}.
   *
   * <p>This is equivalent to {@code splitWithDelimiters(input, 0)}.
   *
   * @param input the character sequence to be split
   * @return the array of strings computed by splitting the input around matches of this pattern,
   *     with the matching delimiters interleaved
   * @since 21
   */
  public String[] splitWithDelimiters(CharSequence input) {
    return splitWithDelimiters(input, 0);
  }

  /**
   * Splits the given input around matches of this pattern, returning both the substrings between
   * matches and the matching delimiters, interleaved.
   *
   * <p>The {@code limit} parameter controls the number of times the pattern is applied:
   *
   * <ul>
   *   <li>If {@code limit > 0}, the pattern is applied at most {@code limit - 1} times, and the
   *       resulting array will have at most {@code 2 * limit - 1} entries.
   *   <li>If {@code limit == 0}, the pattern is applied as many times as possible, and trailing
   *       empty strings are discarded.
   *   <li>If {@code limit < 0}, the pattern is applied as many times as possible, and trailing
   *       empty strings are retained.
   * </ul>
   *
   * @param input the character sequence to be split
   * @param limit the result threshold
   * @return the array of strings computed by splitting the input around matches of this pattern,
   *     with the matching delimiters interleaved
   * @since 21
   */
  public String[] splitWithDelimiters(CharSequence input, int limit) {
    String text = charSequenceToString(input);
    Matcher m = matcher(text);
    Matcher.SplitBuffer buffer = new Matcher.SplitBuffer();
    int matchesCount = m.findSplitPositions(limit, buffer);
    if (matchesCount == 0) {
      return new String[] {text};
    }
    int partsCount = 2 * matchesCount + 1;
    if (limit > 0) {
      partsCount = (int) Math.min(2L * limit - 1, partsCount);
    }
    String[] parts = new String[partsCount];
    int last = 0;
    int i = 0;
    int matchIdx = 0;
    while (i < partsCount - 1) {
      int start = buffer.array[2 * matchIdx];
      int end = buffer.array[2 * matchIdx + 1];
      parts[i++] = text.substring(last, start);
      parts[i++] = text.substring(start, end);
      last = end;
      matchIdx++;
    }
    parts[i] = text.substring(last);

    if (limit == 0) {
      int end = partsCount;
      while (end > 0 && parts[end - 1].isEmpty()) {
        end--;
      }
      if (end < partsCount) {
        parts = Arrays.copyOf(parts, end);
      }
    }
    return parts;
  }

  /**
   * Creates a stream of strings split from the given input sequence around matches of this pattern.
   * The stream produces the same strings as {@link #split(CharSequence)} and searches for
   * delimiters as needed. It uses {@link String} inputs directly and copies other character
   * sequences when it first accesses the input.
   *
   * @param input the character sequence to be split
   * @return a sequential stream of strings computed by splitting the input around matches of this
   *     pattern
   */
  public Stream<String> splitAsStream(CharSequence input) {
    return StreamSupport.stream(
        () -> matcher(charSequenceToString(input)).splitSpliterator(),
        Matcher.SPLIT_STREAM_CHARACTERISTICS,
        false);
  }

  /**
   * Creates a predicate that tests if this pattern is found in a given input string. The predicate
   * behaves as if calling {@code matcher(input).find()}.
   *
   * @return a predicate for partial matching
   */
  public Predicate<String> asPredicate() {
    return this::findInString;
  }

  /**
   * Returns whether this pattern occurs in {@code input}, with the same result as {@code
   * matcher(input).find()} but without creating a matcher or computing match bounds. Uses the
   * String literal, prefix and start-accelerator data. With diagnostics enabled, delegates to a
   * matcher so the reported operation is unchanged.
   */
  @MaxBytecodeSize(
      value = 580,
      reason = "Entry: find() over a String without a Matcher, for asPredicate(), once per call.")
  private boolean findInString(String input) {
    if (!canFindWithoutMatcher() || SafeReMatchDiagnostics.isEnabled(diagnostics())) {
      return matcher(input).find();
    }
    int length = input.length();
    if (matchDescriptor.minMatchLength() > 0 && length < matchDescriptor.minMatchLength()) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.MINLEN);
      }
      return false;
    }
    // literalSearchPlan is non-null only for exact-case literals with literal fast paths enabled.
    if (literalSearchPlan != null) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.LIT);
      }
      return prog.anchorStart()
          ? input.startsWith(literalSearchPlan.literal())
          : literalSearchPlan.indexOf(input, 0) >= 0;
    }
    StringInputScanner scanner = new StringInputScanner(input);
    if (prog.anchorStart()) {
      if (anchoredPrefixUtf8 != null) {
        if (!input.startsWith(anchoredPrefix)) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_LITERAL);
          }
          return false;
        }
      } else if (anchoredCharClassPrefix != null) {
        if (length == 0 || !anchoredCharClassPrefix.contains(input.codePointAt(0))) {
          if (WorkCounterConfig.ENABLED) {
            RouteTrace.enter(RouteStage.ANCH_CLASS);
          }
          return false;
        }
      }
    }
    int endAnchoredStart = endAnchoredSearchStart(scanner, 0, false, null);
    if (endAnchoredStart == -1) {
      return false;
    }
    if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart)) {
      return true;
    }
    if (wholeInputOnMatch) {
      return findWholeInputInString(scanner, input, length);
    }
    RejectPrefilter findRejectPrefilter = findPlan.stringReject();
    int rejectMode = findPlan.rejectMode(findRejectPrefilter, length, true);
    if (rejectMode == FindPlan.REJECT_FIRST
        && findRejectPrefilter.canReject(input, null, 0, enginePathOptions)) {
      return false;
    }
    int searchStart = 0;
    boolean startPositionPreselected = false;
    if (enginePathOptions.startAcceleration()
        && stringStartAccelerator != null
        && !prog.anchorStart()) {
      searchStart = findNextStringStartCandidate(scanner, input);
      if (searchStart < 0
          || (FindPlan.rejectsTail(rejectMode, length - searchStart)
              && findRejectPrefilter.canRejectTail(input, null, searchStart, enginePathOptions))) {
        return false;
      }
      startPositionPreselected = true;
    }
    if (endAnchoredStart == END_ANCHORED_SEARCH_DEFERRED) {
      endAnchoredStart = endAnchoredSearchStart(scanner, searchStart, false, null, false);
      if (endAnchoredStart == -1) {
        return false;
      }
      if (endAnchoredStart >= 0 && findAt(scanner, endAnchoredStart)) {
        return true;
      }
    }
    // The forward DFA checks a stripped end anchor itself, as the matcher's DFA pass relies on, so
    // end-anchored programs that the reverse probe could not settle avoid the NFA here too.
    Dfa.SearchResult result =
        forwardExistenceDfa()
            .searchExists(
                scanner,
                searchStart,
                prog.anchorStart(),
                startPositionPreselected,
                AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      return result.matched();
    }
    long literalMatch = findLiteralAlternationAfterDfa(scanner, searchStart);
    if (literalMatch != LiteralAlternation.FALLBACK) {
      return literalMatch != LiteralAlternation.NO_MATCH;
    }
    return Nfa.search(
            nfaProg(prog),
            scanner,
            searchStart,
            length,
            length,
            0,
            Nfa.Anchor.UNANCHORED,
            Nfa.MatchKind.FIRST_MATCH,
            0,
            null)
        != null;
  }

  private boolean findWholeInputInString(StringInputScanner scanner, String input, int length) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.WHOLE);
    }
    RejectPrefilter findRejectPrefilter = findPlan.stringReject();
    if (probeWholeInputTail(scanner, input, 0, findRejectPrefilter, null)) {
      return true;
    }
    boolean useStartAcceleration = enginePathOptions.startAcceleration();
    if (useStartAcceleration && existenceStringAccelerator != null) {
      findRejectPrefilter = existenceStringReject;
    }
    int rejectMode = findPlan.rejectMode(findRejectPrefilter, length, true);
    if (rejectMode == FindPlan.REJECT_FIRST
        && findRejectPrefilter.canReject(input, null, 0, enginePathOptions)) {
      return false;
    }
    int searchStart = 0;
    boolean startPositionPreselected = false;
    if (useStartAcceleration && stringStartAccelerator != null) {
      searchStart = findNextStringStartCandidate(scanner, input);
      startPositionPreselected = true;
    } else if (useStartAcceleration && existenceStringAccelerator != null) {
      searchStart = findExistenceStringCandidate(scanner, input, 0, null);
      startPositionPreselected = true;
    }
    if (startPositionPreselected
        && (searchStart < 0
            || (FindPlan.rejectsTail(rejectMode, length - searchStart)
                && findRejectPrefilter.canRejectTail(
                    input, null, searchStart, enginePathOptions)))) {
      return false;
    }
    Dfa.SearchResult result =
        forwardExistenceDfa()
            .searchExists(
                scanner, searchStart, false, startPositionPreselected, AdaptiveBackoff.NEUTRAL);
    if (result != null) {
      return result.matched();
    }
    long literalMatch = findLiteralAlternationAfterDfa(scanner, searchStart);
    if (literalMatch != LiteralAlternation.FALLBACK) {
      return literalMatch != LiteralAlternation.NO_MATCH;
    }
    return Nfa.search(
            nfaProg(prog),
            scanner,
            searchStart,
            length,
            length,
            0,
            Nfa.Anchor.UNANCHORED,
            Nfa.MatchKind.FIRST_MATCH,
            0,
            null)
        != null;
  }

  /**
   * Selects the first String start candidate for {@link #findInString}. Literal scans use UTF-16
   * indices, so candidates inside a surrogate pair are skipped, as in the matcher. An eligible
   * leading expansion starts at its inner candidate, as in {@link #findNextUtf8StartCandidate}.
   */
  private int findNextStringStartCandidate(StringInputScanner scanner, String text) {
    boolean unixLines = prog.lineStartUnixLines();
    if (findPlan.existenceStartsAtInner()
        && stringStartAccelerator instanceof StringStartAccelerator.LeadingExpansion le) {
      if (findPlan.skipsExistenceScan(text.length())) {
        return 0;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enter(RouteStage.START);
      }
      int innerMatch = le.findInnerCandidate(text, 0, unixLines);
      while (innerMatch > 0 && !scanner.isCodePointBoundary(innerMatch)) {
        innerMatch = le.findInnerCandidate(text, innerMatch + 1, unixLines);
      }
      return innerMatch < 0 ? -1 : findPlan.existenceStart(innerMatch);
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    int candidate =
        StringStartAccelerator.findNextCandidate(stringStartAccelerator, text, 0, unixLines);
    if (!prog.searchesEveryUtf16Unit()) {
      while (candidate > 0 && !scanner.isCodePointBoundary(candidate)) {
        candidate =
            StringStartAccelerator.findNextCandidate(
                stringStartAccelerator, text, candidate + 1, unixLines);
      }
    }
    return candidate;
  }

  /**
   * Creates a predicate that tests if this pattern matches a given input string in its entirety.
   * The predicate behaves as if calling {@code matcher(input).matches()}.
   *
   * @return a predicate for full matching
   */
  public Predicate<String> asMatchPredicate() {
    return input -> matcher(input).matches();
  }

  @Override
  public String toString() {
    return pattern;
  }

  // ---------------------------------------------------------------------------
  // Package-private accessors for Matcher
  // ---------------------------------------------------------------------------

  /** Returns the compiled program. */
  Prog prog() {
    return prog;
  }

  EnginePathOptions enginePathOptions() {
    return enginePathOptions;
  }

  /**
   * Replaces the default prepared runner if it is still {@code lazy}, so later operations skip the
   * resolved lazy wrapper. Runners are immutable, so a racy publication is safe; a lazy runner
   * nested inside another runner keeps its own cached resolution instead.
   */
  void replacePreparedMatchRunner(
      Matcher.PreparedMatchRunner lazy, Matcher.PreparedMatchRunner resolved) {
    Matcher.PreparedMatchRunner current = defaultPreparedMatchRunner;
    if (current == lazy) {
      defaultPreparedMatchRunner = resolved;
    } else if (current instanceof Matcher.ReverseInnerPreparedRunner reverseInner
        && reverseInner.fallback() == lazy) {
      // Keep the reverse-inner wrapper, but let matches() reach the resolved runner directly.
      defaultPreparedMatchRunner = reverseInner.withFallback(resolved);
    }
  }

  Matcher.PreparedMatchRunner preparedMatchRunner(boolean regionActive) {
    return regionActive ? regionPreparedMatchRunner : defaultPreparedMatchRunner;
  }

  private Matcher.PreparedMatchRunner createPreparedRunner(boolean regionActive) {
    Matcher.PreparedMatchRunner fallback = createBasePreparedRunner(regionActive);
    if (literalAlternation != null && enginePathOptions.literalFastPaths()) {
      return new Matcher.LiteralAlternationPreparedRunner(literalAlternation, fallback);
    }
    return fallback;
  }

  /**
   * Returns the UTF-8 search for a whole-pattern ASCII case-insensitive literal, or null for other
   * literals. It is the start accelerator where that searches for the same literal.
   */
  private Utf8StartAccelerator.CaseInsensitiveLiteral utf8IgnoreCaseSearch(String literal) {
    if (!matchDescriptor.literalFoldCase()
        || matchDescriptor.literalUnicodeFold()
        || literal.isEmpty()
        || !Ascii.isAscii(literal)) {
      return null;
    }
    return utf8StartAccelerator instanceof Utf8StartAccelerator.CaseInsensitiveLiteral search
            && search.prefix().length() == literal.length()
            && Ascii.regionMatchesIgnoreCase(search.prefix(), 0, literal, literal.length())
        ? search
        : (Utf8StartAccelerator.CaseInsensitiveLiteral)
            Utf8StartAccelerator.CaseInsensitiveLiteral.create(literal);
  }

  private Matcher.PreparedMatchRunner createBasePreparedRunner(boolean regionActive) {
    String literal = matchDescriptor.literalMatch();
    if (canUseLiteralPreparedRunner(literal, capturesAdmitFastPaths, enginePathOptions)) {
      return new Matcher.LiteralPreparedRunner(
          literal,
          matchDescriptor.literalFoldCase(),
          matchDescriptor.literalUnicodeFold(),
          literalSearchPlan,
          literalMatchUtf8,
          literalMatchFailure,
          literalMatchShifts,
          literalMatchRareByteOffset,
          prog.anchorStart(),
          matchDescriptor.literalFoldCase()
              ? createLiteralFallbackRunner(regionActive)
              : Matcher.FallbackPreparedRunner.INSTANCE,
          matchDescriptor.classHashChain(),
          utf8IgnoreCaseSearch(literal));
    }

    return createLiteralFallbackRunner(regionActive);
  }

  private Matcher.PreparedMatchRunner createLiteralFallbackRunner(boolean regionActive) {
    CharClassScanInfo singleCharClass = matchDescriptor.singleCharClass();
    Pattern.CharClassMatchInfo charClassMatch = matchDescriptor.charClassMatch();
    if (enginePathOptions.charClassMatchFastPaths()
        && (singleCharClass != null || charClassMatch != null)) {
      return new Matcher.SingleCharClassPreparedRunner(
          singleCharClass, charClassMatch, prog.anchorStart(), !astAnalysis.hasLazy());
    }
    CharClassRepeat charClassRepeat = matchDescriptor.charClassRepeat();
    if (enginePathOptions.charClassMatchFastPaths()
        && charClassRepeat != null
        && capturesAdmitFastPaths) {
      return new Matcher.CharClassRepeatPreparedRunner(charClassRepeat);
    }

    if (regionActive) {
      return Matcher.FallbackPreparedRunner.INSTANCE;
    }

    Matcher.PreparedMatchRunner fallback =
        mayOnePassPrimary()
            ? new Matcher.OnePassAnchoredPreparedRunner(prog.numCaptures())
            : Matcher.FallbackPreparedRunner.INSTANCE;
    if (mayUseShiftDfa()) {
      return new Matcher.LazyShiftDfaPreparedRunner(this, fallback);
    }

    return fallback;
  }

  boolean innerCapturesObserved() {
    return innerCapturesObserved;
  }

  void recordInnerCaptureAccess() {
    if (!innerCapturesObserved) {
      innerCapturesObserved = true;
    }
  }

  private ThreadCache existingThreadCache() {
    SoftReference<ThreadCache> ref;
    if (ownerThreadId == Thread.currentThread().threadId()) {
      ref = ownerCache;
    } else {
      ThreadLocal<SoftReference<ThreadCache>> caches = otherThreadCaches;
      ref = caches != null ? caches.get() : null;
    }
    return ref != null ? ref.get() : null;
  }

  /**
   * Returns the current thread's cache, creating it if needed. A {@link Matcher} fetches this once
   * and passes it to the cache accessors, so each lookup does not repeat the thread check and
   * {@link SoftReference} dereference.
   */
  ThreadCache getOrCreateThreadCache() {
    long threadId = Thread.currentThread().threadId();
    long owner = ownerThreadId;
    if (owner == 0) {
      synchronized (threadCacheLock) {
        owner = ownerThreadId;
        if (owner == 0) {
          owner = threadId;
          ownerThreadId = owner;
        }
      }
    }
    if (owner == threadId) {
      SoftReference<ThreadCache> ref = ownerCache;
      ThreadCache cache = ref != null ? ref.get() : null;
      if (cache == null) {
        cache = new ThreadCache();
        ownerCache = new SoftReference<>(cache);
      }
      return cache;
    }
    ThreadLocal<SoftReference<ThreadCache>> caches = otherThreadCaches();
    SoftReference<ThreadCache> ref = caches.get();
    ThreadCache cache = ref != null ? ref.get() : null;
    if (cache == null) {
      cache = new ThreadCache();
      caches.set(new SoftReference<>(cache));
    }
    return cache;
  }

  private ThreadLocal<SoftReference<ThreadCache>> otherThreadCaches() {
    ThreadLocal<SoftReference<ThreadCache>> caches = otherThreadCaches;
    if (caches == null) {
      synchronized (threadCacheLock) {
        caches = otherThreadCaches;
        if (caches == null) {
          caches = new ThreadLocal<>();
          otherThreadCaches = caches;
        }
      }
    }
    return caches;
  }

  /** Returns the thread-local cached BitState, or null if none has been cached yet. */
  BitState borrowBitState() {
    ThreadCache cache = existingThreadCache();
    if (cache == null) {
      return null;
    }
    return borrowBitState(cache);
  }

  static BitState borrowBitState(ThreadCache cache) {
    BitState bs = cache.bitState;
    cache.bitState = null; // take ownership
    return bs;
  }

  /** Returns a BitState to the thread-local cache for reuse by future Matchers. */
  void returnBitState(BitState bs) {
    returnBitState(getOrCreateThreadCache(), bs);
  }

  static void returnBitState(ThreadCache cache, BitState bs) {
    bs.releaseInput();
    cache.bitState = bs;
  }

  Nfa borrowNfa() {
    ThreadCache cache = existingThreadCache();
    if (cache == null) {
      return null;
    }
    return borrowNfa(cache);
  }

  static Nfa borrowNfa(ThreadCache cache) {
    Nfa nfa = cache.nfa;
    cache.nfa = null;
    return nfa;
  }

  void returnNfa(Nfa nfa) {
    returnNfa(getOrCreateThreadCache(), nfa);
  }

  static void returnNfa(ThreadCache cache, Nfa nfa) {
    nfa.releaseInputContext();
    cache.nfa = nfa;
  }

  /** Maximum number of DFA states before the DFA bails out. */
  static final int MAX_DFA_STATES = 10_000;

  /**
   * Returns the flattened copy of {@link #prog}, building it lazily on first access when DFA
   * execution is enabled. Returns {@code null} when DFA execution is disabled.
   */
  Prog flatProg() {
    Prog p = flatProg;
    if (p == null && enginePathOptions.dfa()) {
      synchronized (this) {
        p = flatProg;
        if (p == null) {
          p = prog.flattenedCopy();
          flatProg = p;
        }
      }
    }
    return p;
  }

  /**
   * Reuses the shared flat program when already prepared and suitable for scalar NFA execution.
   * This accessor never prepares an artifact: paths that bypass DFA preparation keep the graph
   * interpreter, as do programs requiring progress or grapheme state.
   */
  Prog nfaProg(Prog source) {
    if (source != prog || !source.supportsFlatNfa()) {
      return source;
    }
    Prog prepared = flatProg;
    return prepared != null ? prepared : source;
  }

  /**
   * Returns the flattened program executed by forward DFAs and {@link StartRegisterSearch},
   * building it lazily when the pattern has no loop registers. Returns {@code null} when the
   * forward DFA is disabled or cannot run this pattern.
   */
  Prog flatDfaProg() {
    Prog p = flatDfaProg;
    if (p == null && forwardDfaSupported) {
      // Only reached without loop registers, where the DFA program is the flattened program.
      // Unsynchronized publication is benign because flatProg() returns one shared instance.
      p = flatProg();
      flatDfaProg = p;
    }
    return p;
  }

  private boolean dfaStartAcceleration() {
    return enginePathOptions.startAcceleration() && findPlan.dfaStartAcceleration();
  }

  /** Returns whether DFA paths implement every instruction in {@link #flatDfaProg()}. */
  boolean forwardDfaSupported() {
    return forwardDfaSupported;
  }

  private static boolean supportsDfa(Prog p) {
    return p != null
        && !p.hasGraphemeSemantics()
        && !p.hasPreviousMatchEnd()
        && p.numLoopRegs() == 0;
  }

  Dfa forwardExistenceDfa() {
    ThreadCache cache = getOrCreateThreadCache();
    Dfa dfa = cache.forwardExistenceDfa;
    if (dfa == null) {
      dfa =
          new Dfa(
              flatDfaProg(),
              MAX_DFA_STATES,
              forwardDfaSetup(),
              false,
              existenceUtf8Accelerator != null && enginePathOptions.startAcceleration()
                  ? existenceUtf8Accelerator
                  : (dfaStartAcceleration() ? utf8StartAccelerator : null),
              existenceStringAccelerator != null && enginePathOptions.startAcceleration()
                  ? existenceStringAccelerator
                  : (dfaStartAcceleration() ? stringStartAccelerator : null),
              innerLiteralSearch,
              true);
      cache.forwardExistenceDfa = dfa;
    }
    return dfa;
  }

  Dfa forwardFirstMatchDfa() {
    return forwardFirstMatchDfa(getOrCreateThreadCache());
  }

  Dfa forwardFirstMatchDfa(ThreadCache cache) {
    Dfa dfa = cache.forwardFirstMatchDfa;
    if (dfa == null) {
      dfa =
          new Dfa(
              flatDfaProg(),
              MAX_DFA_STATES,
              forwardDfaSetup(),
              false,
              dfaStartAcceleration() ? utf8StartAccelerator : null,
              dfaStartAcceleration() ? stringStartAccelerator : null,
              innerLiteralSearch);
      cache.forwardFirstMatchDfa = dfa;
    }
    return dfa;
  }

  Dfa forwardLongestMatchDfa() {
    return forwardLongestMatchDfa(getOrCreateThreadCache());
  }

  Dfa forwardLongestMatchDfa(ThreadCache cache) {
    Dfa dfa = cache.forwardLongestMatchDfa;
    if (dfa == null) {
      dfa =
          new Dfa(
              flatDfaProg(),
              MAX_DFA_STATES,
              forwardDfaSetup(),
              true,
              dfaStartAcceleration() ? utf8StartAccelerator : null,
              dfaStartAcceleration() ? stringStartAccelerator : null);
      cache.forwardLongestMatchDfa = dfa;
    }
    return dfa;
  }

  /**
   * Returns the thread-local cached reverse DFA, creating it on first access. Triggers lazy
   * compilation of the reverse program if needed.
   */
  Dfa reverseDfa() {
    return reverseDfa(getOrCreateThreadCache());
  }

  Dfa reverseDfa(ThreadCache cache) {
    Dfa dfa = cache.reverseDfa;
    if (dfa == null) {
      ReverseDfa reverse = reverseDfaBundle(null);
      if (reverse != null) {
        dfa = new Dfa(reverse.prog(), MAX_DFA_STATES, reverse.setup(), true);
        cache.reverseDfa = dfa;
      }
    }
    return dfa;
  }

  /** Returns the currently cached forward first-match DFA without creating it. For tests. */
  Dfa cachedForwardFirstMatchDfa() {
    ThreadCache cache = existingThreadCache();
    return cache != null ? cache.forwardFirstMatchDfa : null;
  }

  /**
   * Returns whether this pattern satisfies the static preconditions shared by all {@link OnePass}
   * execution paths without building the automaton.
   *
   * <p>Nullable alternations are excluded because {@link OnePass}'s longest-match semantics
   * disagree with leftmost-first branch priority, grapheme programs require the exact engine, and
   * capture tracking is bounded by {@link OnePass#MAX_CAPTURE_GROUPS}.
   *
   * <p>Lazy quantifiers are allowed here only when the pattern has capturing groups: they change
   * which match end leftmost-first semantics prefers, so lazy patterns are excluded from primary
   * matching ({@link #mayOnePassPrimary()}), and without capturing groups a OnePass table would
   * never be used. Between fixed match bounds, a one-pass program has at most one path.
   */
  private boolean mayBuildOnePass() {
    return enginePathOptions.onePass()
        && (!astAnalysis.hasLazy() || numGroups() > 0)
        && !astAnalysis.hasNullableAlt()
        && prog.numLoopRegs() == 0
        && !prog.hasGraphemeSemantics()
        && !prog.hasPreviousMatchEnd()
        && prog.numCaptures() <= OnePass.MAX_CAPTURE_GROUPS;
  }

  /**
   * Returns the OnePass automaton when it satisfies {@code required} (or {@code null} otherwise),
   * keeping the fast path small for inlining. If the {@link SoftReference} was reclaimed after an
   * eligible analysis, {@link #loadOnePass(int)} rebuilds and returns a strong local reference.
   */
  private OnePass onePassFor(int required) {
    int flags = onePassFlags;
    if (flags != 0) {
      if ((flags & required) == 0) {
        return null;
      }
      SoftReference<OnePass> ref = onePassRef;
      OnePass onePass = ref != null ? ref.get() : null;
      if (onePass != null) {
        return onePass;
      }
    }
    return loadOnePass(required);
  }

  private OnePass loadOnePass(int required) {
    synchronized (this) {
      int flags = onePassFlags;
      if (flags != 0) {
        if (required == 0 || (flags & required) == 0) {
          return null;
        }
        SoftReference<OnePass> ref = onePassRef;
        OnePass existing = ref != null ? ref.get() : null;
        if (existing != null) {
          return existing;
        }
        OnePass rebuilt = OnePass.build(prog);
        onePassRef = new SoftReference<>(rebuilt);
        return rebuilt;
      }
      if (!mayBuildOnePass()) {
        onePassFlags = ONE_PASS_ANALYZED;
        return null;
      }
      OnePass built = OnePass.build(prog);
      if (built == null) {
        onePassFlags = ONE_PASS_ANALYZED;
        return null;
      }
      // Primary matching requires the whole pattern to be non-nullable so unanchored / prefix
      // searches cannot prefer a consuming path over an empty match. It also requires greedy
      // quantifiers: OnePass keeps the longest match, while a lazy quantifier prefers the shortest.
      // Submatch extraction runs between bounds that are already fixed, so it needs neither
      // restriction.
      int computed = ONE_PASS_ANALYZED | ONE_PASS_AVAILABLE;
      if (!astAnalysis.hasLazy() && built.search("", false, 0) == null) {
        computed |= ONE_PASS_CAN_PRIMARY;
        if (prog.anchorStart()) {
          computed |= ONE_PASS_CAN_FIND;
        }
      }
      if (numGroups() > 0) {
        computed |= ONE_PASS_CAN_SUBMATCH;
      }
      onePassRef = new SoftReference<>(built);
      onePassFlags = (byte) computed;
      return (computed & required) != 0 ? built : null;
    }
  }

  private int onePassFlags() {
    int flags = onePassFlags;
    if (flags == 0) {
      loadOnePass(0);
      flags = onePassFlags;
    }
    return flags;
  }

  /** Returns the one-pass automaton, or {@code null} if the pattern is not one-pass. */
  OnePass onePass() {
    return onePassFor(ONE_PASS_AVAILABLE);
  }

  /**
   * Atomically checks {@link #canOnePassPrimary()} and returns a strong reference to the OnePass
   * automaton, or {@code null} when ineligible, avoiding a reclaim window between check and use.
   */
  OnePass onePassForPrimary() {
    return onePassFor(ONE_PASS_CAN_PRIMARY);
  }

  /**
   * Atomically checks {@link #canOnePassFind()} and returns a strong reference to the OnePass
   * automaton, or {@code null} when ineligible.
   */
  OnePass onePassForFind() {
    return prog.anchorStart() ? onePassFor(ONE_PASS_CAN_FIND) : null;
  }

  /**
   * Atomically checks {@link #canOnePassSubmatch()} and returns a strong reference to the OnePass
   * automaton, or {@code null} when ineligible.
   */
  OnePass onePassForSubmatch() {
    return onePassFor(ONE_PASS_CAN_SUBMATCH);
  }

  /**
   * Returns whether OnePass can be used as the primary matching engine, bypassing the DFA entirely.
   * This is true when the pattern is OnePass-eligible, non-nullable, and has no lazy quantifiers.
   * The non-nullable restriction prevents leftmost-first ambiguity bugs where a nullable
   * alternative (e.g., {@code a*} in {@code a*|c.}) would incorrectly lose to a longer alternative
   * under OnePass's longest-match semantics.
   */
  boolean canOnePassPrimary() {
    return (onePassFlags() & ONE_PASS_CAN_PRIMARY) != 0;
  }

  /**
   * Returns whether OnePass can be used directly in {@code find()} for anchored patterns. This is
   * {@link #canOnePassPrimary()} restricted to patterns anchored at the start.
   */
  boolean canOnePassFind() {
    return prog.anchorStart() && (onePassFlags() & ONE_PASS_CAN_FIND) != 0;
  }

  /**
   * Returns whether {@link #canOnePassPrimary()} might be true. If OnePass has not been built, this
   * uses only properties known without building it, so that choosing a prepared runner does not
   * build OnePass; the runner calls {@link #onePassForPrimary()} or {@link #onePassForFind()}
   * before using it.
   */
  private boolean mayOnePassPrimary() {
    int flags = onePassFlags;
    if (flags != 0) {
      return (flags & ONE_PASS_CAN_PRIMARY) != 0;
    }
    return !astAnalysis.hasLazy() && mayBuildOnePass();
  }

  /** Returns whether the OnePass analysis has been computed. For tests. */
  boolean onePassAnalyzed() {
    return onePassFlags != 0;
  }

  /**
   * Cheap conservative upper bound on {@code shiftDfa() != null}. Uses only properties known
   * without running {@link ShiftDfa#compile(Prog, boolean)} so that choosing a prepared runner does
   * not build {@link ShiftDfa}; {@link Matcher.LazyShiftDfaPreparedRunner} compiles {@link
   * ShiftDfa} lazily on the first {@code matches()} call.
   */
  private boolean mayUseShiftDfa() {
    ShiftDfaAnalysis analysis = shiftDfaAnalysis;
    if (analysis != null) {
      return analysis.shiftDfa() != null;
    }
    boolean literalSupersedesShiftDfa =
        canUseLiteralPreparedRunner(
                matchDescriptor.literalMatch(), capturesAdmitFastPaths, enginePathOptions)
            && !matchDescriptor.literalFoldCase();
    return !literalSupersedesShiftDfa && capturesAdmitFastPaths && shiftDfaShape();
  }

  /** Returns whether the program has a shape {@link ShiftDfa#compile} may accept. */
  private boolean shiftDfaShape() {
    return enginePathOptions.shiftDfa()
        && astAnalysis.minMatchLength() < ShiftDfa.MAX_STATES
        && !prog.hasGraphemeSemantics()
        && !prog.hasWordBoundary()
        && !prog.anchorEnd()
        && !prog.dollarAnchorEnd()
        && prog.start() != 0;
  }

  private ShiftDfaAnalysis shiftDfaAnalysis() {
    ShiftDfaAnalysis analysis = shiftDfaAnalysis;
    if (analysis == null) {
      synchronized (this) {
        analysis = shiftDfaAnalysis;
        if (analysis == null) {
          ShiftDfa compiled =
              mayUseShiftDfa() ? ShiftDfa.compile(prog, capturesAdmitFastPaths) : null;
          analysis = compiled != null ? new ShiftDfaAnalysis(compiled) : ShiftDfaAnalysis.DISABLED;
          shiftDfaAnalysis = analysis;
        }
      }
    }
    return analysis;
  }

  ShiftDfa shiftDfa() {
    return shiftDfaAnalysis().shiftDfa();
  }

  /** Returns whether the ShiftDfa analysis has been computed. For tests. */
  boolean shiftDfaAnalyzed() {
    return shiftDfaAnalysis != null;
  }

  boolean capturesAdmitFastPaths() {
    return capturesAdmitFastPaths;
  }

  /**
   * Returns the lazily computed fixed-offset capture analysis for this pattern, or {@link
   * FixedOffsetCaptures#NONE} if the pattern has no user groups or derivation is disabled.
   */
  FixedOffsetCaptures fixedOffsetCaptures() {
    FixedOffsetCaptures cached = fixedOffsetCaptures;
    return cached != null ? cached : computeFixedOffsetCaptures();
  }

  private synchronized FixedOffsetCaptures computeFixedOffsetCaptures() {
    FixedOffsetCaptures cached = fixedOffsetCaptures;
    if (cached == null) {
      cached =
          numGroups() > 0 && enginePathOptions.fixedOffsetCaptures()
              ? FixedOffsetCaptures.analyze(prog)
              : FixedOffsetCaptures.NONE;
      fixedOffsetCaptures = cached;
    }
    return cached;
  }

  /** Returns whether the fixed-offset capture analysis has been computed. For tests. */
  boolean fixedOffsetCapturesAnalyzed() {
    return fixedOffsetCaptures != null;
  }

  /**
   * Returns whether OnePass can be used for submatch extraction in the sandwich path. This is true
   * when the pattern has user capturing groups, satisfies {@link #mayBuildOnePass()}, and compiles
   * to a deterministic one-pass automaton. Whole-pattern nullability without nullable alternation
   * (e.g. {@code (a)*}) and lazy quantifiers (e.g. {@code <([^>]*?)>}) remain eligible because
   * match bounds are already determined by the DFA, and a one-pass program has at most one path
   * between them. Callers must require the match to end at those bounds ({@code endMatch}).
   */
  boolean canOnePassSubmatch() {
    return (onePassFlags() & ONE_PASS_CAN_SUBMATCH) != 0;
  }

  /** Returns whether the DFA can model the program's repetition semantics for group zero. */
  boolean dfaGroupZeroReliable() {
    return dfaGroupZeroReliable;
  }

  /**
   * Returns true if this pattern can participate in reverse DFA matching (e.g. unanchored find or
   * end-anchored reverse-first rejection).
   */
  boolean canUseReverseDfa() {
    return !prog.anchorStart()
        && !prog.hasPreviousMatchEnd()
        && !matchDescriptor.hasUtf8FindFastPath();
  }

  /**
   * Returns the literal prefix for this pattern, or {@code null} if the pattern has no fixed
   * literal prefix. Used for prefix acceleration in {@link Matcher#doFind()}.
   */
  String prefix() {
    return prefix;
  }

  /** Returns whether the prefix should be matched case-insensitively. */
  boolean prefixFoldCase() {
    return prefixFoldCase;
  }

  /** Returns whether the prefix requires Unicode simple-fold matching rather than ASCII folding. */
  boolean prefixUnicodeFold() {
    return prefixUnicodeFold;
  }

  /**
   * Returns a {@link CharClassScanInfo} of the character-class prefix, or {@code null} if the
   * pattern has no character-class prefix. Used for prefix acceleration in {@link Matcher#doFind()}
   * when no literal prefix exists.
   */
  CharClassScanInfo charClassPrefix() {
    return charClassPrefix;
  }

  String anchoredPrefix() {
    return anchoredPrefix;
  }

  byte[] anchoredPrefixUtf8() {
    return anchoredPrefixUtf8;
  }

  CharClassScanInfo anchoredCharClassPrefix() {
    return anchoredCharClassPrefix;
  }

  /** Returns the compiled UTF-8 start-position accelerator strategy, or {@code null}. */
  Utf8StartAccelerator utf8StartAccelerator() {
    return utf8StartAccelerator;
  }

  /** Returns the cached policy for {@link #utf8StartAccelerator()}, or {@code null}. */
  AcceleratorPolicy utf8StartPolicy() {
    return utf8StartPolicy;
  }

  /** Returns the compiled String start-position accelerator strategy, or {@code null}. */
  StringStartAccelerator stringStartAccelerator() {
    return stringStartAccelerator;
  }

  /** Returns the cached policy for {@link #stringStartAccelerator()}, or {@code null}. */
  AcceleratorPolicy stringStartPolicy() {
    return stringStartPolicy;
  }

  MatchDescriptor matchDescriptor() {
    return matchDescriptor;
  }

  /**
   * Recomputes and returns AST metadata for whole-input rejection (not retained after
   * construction), for tests.
   */
  MultiAnchorDescriptor.RejectPlan rejectPlan() {
    return recomputeMultiAnchor().rejectPlan();
  }

  /**
   * Recomputes and returns AST metadata for start-position acceleration (not retained after
   * construction), for tests.
   */
  MultiAnchorDescriptor.StartPlan startPlan() {
    return recomputeMultiAnchor().startPlan();
  }

  /** Returns the reverse-inner literal search plan, or {@code null}. */
  ReverseInnerSearch reverseInnerSearch() {
    return reverseInnerSearch;
  }

  /**
   * Returns this thread's reverse prefix DFA for the reverse-inner search, creating it on first
   * access; null in WALK mode or without a plan.
   */
  Dfa reverseInnerDfa(ThreadCache cache) {
    Dfa dfa = cache.reverseInnerDfa;
    if (dfa == null && reverseInnerSearch != null && reverseInnerSearch.usesPrefixDfa()) {
      dfa =
          new Dfa(
              reverseInnerSearch.reversePrefixProg(),
              MAX_DFA_STATES,
              reverseInnerSearch.reversePrefixSetup(),
              true);
      cache.reverseInnerDfa = dfa;
    }
    return dfa;
  }

  /** Returns the current thread's reverse prefix DFA without creating it, for tests. */
  Dfa cachedReverseInnerDfa() {
    ThreadCache cache = existingThreadCache();
    return cache != null ? cache.reverseInnerDfa : null;
  }

  /**
   * Returns the reject prefilter a reverse-inner search runs before scanning, or null.
   *
   * <p>A search that finds no literal hit has to be no slower than the ordinary path's reject. When
   * the reject starts with a scan for the same literal, the search's own literal scan uses the same
   * kernel ({@link StringLiteralSearch#indexOf} or a single-character scan), so it needs no reject.
   * A multi-unit literal that the reject doesn't scan for could be slower to scan for than what the
   * reject scans, for example a required character class, so the search runs the reject first.
   */
  private static RejectPrefilter reverseInnerReject(
      ReverseInnerSearch search, RejectPrefilter reject) {
    if (reject == null || search.literalUnits() == 1) {
      return null;
    }
    RejectPrefilter first =
        reject instanceof RejectPrefilter.Composite composite ? composite.filters()[0] : reject;
    return first instanceof RejectPrefilter.Literal literal
            && literal.literal().equals(search.literal())
        ? null
        : reject;
  }

  /**
   * Returns the filters of a composite reject prefilter that the search's literal scan doesn't
   * cover, or null.
   *
   * <p>When the reject isn't run first (see {@link #reverseInnerReject}), the literal scan stands
   * in for it. A composite reject can also require, say, a character class that the literal doesn't
   * contain, and reject an input where the literal occurs but the class doesn't, which the ordinary
   * path does in two scans while the search would process every literal hit until its selection
   * policy hands over. The search runs these filters at its first hit (see {@link
   * ReverseInnerSearch#find}). Filters that any occurrence of the literal satisfies are left out.
   */
  private static RejectPrefilter reverseInnerTailReject(
      ReverseInnerSearch search, RejectPrefilter reject) {
    if (!(reject instanceof RejectPrefilter.Composite composite)
        || reverseInnerReject(search, reject) != null) {
      return null;
    }
    List<RejectPrefilter> tail = new ArrayList<>();
    for (RejectPrefilter filter : composite.filters()) {
      if ((filter instanceof RejectPrefilter.Literal || filter instanceof RejectPrefilter.CharClass)
          && filter.canReject(search.literal(), null, 0, EnginePathOptions.allEnabled())) {
        tail.add(filter);
      }
    }
    return switch (tail.size()) {
      case 0 -> null;
      case 1 -> tail.get(0);
      default -> new RejectPrefilter.Composite(tail.toArray(new RejectPrefilter[0]));
    };
  }

  /** Returns the first pattern-level reverse-inner gate that fails, or {@code null}. */
  private ReverseInnerSearch.Rejection reverseInnerPatternRejection() {
    if (!enginePathOptions.dfa()
        || !enginePathOptions.reverseDfa()
        || !enginePathOptions.startAcceleration()
        || !enginePathOptions.literalFastPaths()) {
      return ReverseInnerSearch.Rejection.ENGINE_OPTIONS;
    }
    // The forward and reverse DFA bounds must be authoritative for group zero, as for the sandwich.
    if (!forwardDfaSupported || !dfaGroupZeroReliable() || !canUseReverseDfa()) {
      return ReverseInnerSearch.Rejection.DFA_TRUST;
    }
    // The end-anchored search from the end of the input serves these; don't run before it.
    if (prog.anchorEnd()) {
      return ReverseInnerSearch.Rejection.END_ANCHORED_PLAN;
    }
    return null;
  }

  /** Re-runs the reverse-inner analysis with every gate's outcome, for tests. */
  ReverseInnerSearch.Analysis reverseInnerAnalysis() {
    Regexp simplified = Compiler.prepare(reparseAst()).simplifiedSource();
    return ReverseInnerSearch.analyze(
        simplified, recomputeMultiAnchor(simplified).startPlan(), reverseInnerPatternRejection());
  }

  /** Returns whole-input rejection prefilter, or {@code null}. */
  RejectPrefilter rejectPrefilter() {
    return rejectPrefilter;
  }

  /** Applies bounded terminal rejection and records the rejecting diagnostic strategy. */
  boolean terminalPrefilterRejects(
      InputScanner scanner, int searchFrom, DiagnosticAccumulator diagnostics) {
    if (rejectPrefilter == null) {
      return false;
    }
    MatchStrategy rejection =
        rejectPrefilter.endAnchoredRejectionStrategy(scanner, searchFrom, enginePathOptions);
    if (rejection == null) {
      return false;
    }
    if (diagnostics != null) {
      diagnostics.participate(rejection, StrategyRole.REJECT_PREFILTER);
      diagnostics.boundary(rejection);
    }
    return true;
  }

  private boolean rejectsWithDiagnostics(
      RejectPrefilter filter,
      Utf8InputScanner scanner,
      int searchFrom,
      DiagnosticAccumulator diagnostics) {
    return reportRejection(
        filter.rejectionStrategy(null, scanner, searchFrom, enginePathOptions), diagnostics);
  }

  private boolean rejectsTailWithDiagnostics(
      RejectPrefilter filter,
      Utf8InputScanner scanner,
      int searchFrom,
      DiagnosticAccumulator diagnostics) {
    return reportRejection(
        filter.tailRejectionStrategy(null, scanner, searchFrom, enginePathOptions), diagnostics);
  }

  private static boolean reportRejection(
      MatchStrategy rejection, DiagnosticAccumulator diagnostics) {
    if (rejection == null) {
      return false;
    }
    diagnostics.participate(rejection, StrategyRole.REJECT_PREFILTER);
    diagnostics.boundary(rejection);
    return true;
  }

  /**
   * Returns the String find reject prefilter. Forward DFA narrowing checks the suffix after
   * failure, so patterns with an inner literal search have none, avoiding an eager duplicate scan.
   */
  RejectPrefilter findRejectPrefilter() {
    return findPlan.stringReject();
  }

  boolean wholeInputOnMatch() {
    return wholeInputOnMatch;
  }

  boolean wholeInputGreedyLeading() {
    return wholeInputGreedyLeading;
  }

  StringStartAccelerator existenceStringAccelerator() {
    return existenceStringAccelerator;
  }

  Utf8StartAccelerator existenceUtf8Accelerator() {
    return existenceUtf8Accelerator;
  }

  RejectPrefilter existenceReject(boolean utf8) {
    return utf8 ? existenceUtf8Reject : existenceStringReject;
  }

  private static RejectPrefilter filterExistenceStringReject(
      RejectPrefilter reject, StringStartAccelerator accelerator) {
    if (accelerator instanceof StringStartAccelerator.Literal literal) {
      return RejectPrefilter.withoutCoveredByLiteral(reject, literal.prefix(), false);
    }
    if (accelerator instanceof StringStartAccelerator.CaseInsensitiveLiteral literal) {
      return RejectPrefilter.withoutCoveredByLiteral(reject, literal.prefix(), true);
    }
    return reject;
  }

  private static RejectPrefilter filterExistenceUtf8Reject(
      RejectPrefilter reject,
      Utf8StartAccelerator accelerator,
      MultiAnchorDescriptor innerDescriptor) {
    if (accelerator instanceof Utf8StartAccelerator.Literal
        && innerDescriptor.startPlan() instanceof MultiAnchorDescriptor.StartPlan.Literal literal
        && !literal.foldCase()) {
      return RejectPrefilter.withoutCoveredByLiteral(reject, literal.prefix(), false);
    }
    if (accelerator instanceof Utf8StartAccelerator.CaseInsensitiveLiteral literal) {
      return RejectPrefilter.withoutCoveredByLiteral(reject, literal.prefix(), true);
    }
    return reject;
  }

  private static Regexp unwrapNonCap(Regexp re) {
    Regexp node = re;
    while (node != null
        && (node.op == RegexpOp.NON_CAPTURE || (node.op == RegexpOp.CAPTURE && node.cap == 0))) {
      node = node.sub();
    }
    return node;
  }

  private static boolean isAnyCharStar(Regexp re, boolean requireGreedy) {
    Regexp node = unwrapNonCap(re);
    if (node == null || node.op != RegexpOp.STAR || (requireGreedy && node.nonGreedy())) {
      return false;
    }
    Regexp sub = unwrapNonCap(node.sub());
    return sub != null && sub.op == RegexpOp.ANY_CHAR;
  }

  private static Regexp extractWholeInputInner(Regexp re) {
    Regexp node = unwrapNonCap(re);
    if (node == null || node.op != RegexpOp.CONCAT || node.nsub() < 2) {
      return null;
    }
    if (!isAnyCharStar(node.subs.getFirst(), false) || !isAnyCharStar(node.subs.getLast(), true)) {
      return null;
    }
    if (node.nsub() == 2) {
      return Regexp.emptyMatch(node.flags);
    }
    if (node.nsub() == 3) {
      return node.subs.get(1);
    }
    return Regexp.concat(node.subs.subList(1, node.nsub() - 1), node.flags);
  }

  private static boolean isWholeInputGreedyLeading(Regexp re) {
    Regexp node = unwrapNonCap(re);
    return node != null
        && node.op == RegexpOp.CONCAT
        && node.nsub() >= 2
        && isAnyCharStar(node.subs.getFirst(), true)
        && isAnyCharStar(node.subs.getLast(), true);
  }

  /**
   * Finds the next UTF-8 candidate for {@link #existenceUtf8Accelerator} starting at {@code
   * searchFrom}, skipping any non-boundary offset.
   */
  int findExistenceUtf8Candidate(
      Utf8InputScanner scanner, int searchFrom, DiagnosticAccumulator diagnostics) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    MatchStrategy strategy =
        diagnostics != null ? existenceUtf8Accelerator.policy().strategy() : null;
    if (strategy != null) {
      diagnostics.participate(strategy, StrategyRole.START_ACCELERATION);
    }
    int candidate =
        Utf8StartAccelerator.findNextCandidate(existenceUtf8Accelerator, scanner, searchFrom);
    while (candidate > searchFrom && !scanner.isCodePointBoundary(candidate)) {
      candidate =
          Utf8StartAccelerator.findNextCandidate(existenceUtf8Accelerator, scanner, candidate + 1);
    }
    if (candidate < 0 && strategy != null) {
      diagnostics.boundary(strategy);
    }
    return candidate;
  }

  /**
   * Finds the next UTF-16 candidate for {@link #existenceStringAccelerator} starting at {@code
   * searchFrom}, skipping any interior surrogate offset.
   */
  int findExistenceStringCandidate(
      InputScanner scanner, CharSequence text, int searchFrom, DiagnosticAccumulator diagnostics) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.START);
    }
    MatchStrategy strategy =
        diagnostics != null ? existenceStringAccelerator.policy().strategy() : null;
    if (strategy != null) {
      diagnostics.participate(strategy, StrategyRole.START_ACCELERATION);
    }
    boolean unixLines = prog.lineStartUnixLines();
    int candidate =
        StringStartAccelerator.findNextCandidate(
            existenceStringAccelerator, text, searchFrom, unixLines);
    while (candidate > searchFrom && !scanner.isCodePointBoundary(candidate)) {
      candidate =
          StringStartAccelerator.findNextCandidate(
              existenceStringAccelerator, text, candidate + 1, unixLines);
    }
    if (candidate < 0 && strategy != null) {
      diagnostics.boundary(strategy);
    }
    return candidate;
  }

  /**
   * Runs a bounded reverse-DFA probe from the end of {@code scanner} for a {@code (?s).*R.*}
   * pattern. Returns {@code true} only when a match starting at or after {@code searchFrom} is
   * confirmed (verifying with the anchored forward existence DFA when the reverse language is not
   * context-free); returns {@code false} to fall through to the full-input search.
   */
  @MaxBytecodeSize(
      value = 450,
      reason = "Entry: bounded reverse-DFA tail probe for (?s).*R.* patterns, once per find().")
  boolean probeWholeInputTail(
      InputScanner scanner,
      String text,
      int searchFrom,
      RejectPrefilter reject,
      DiagnosticAccumulator diagnostics) {
    int length = scanner.length();
    int remaining = length - searchFrom;
    if (!wholeInputOnMatch
        || remaining < MIN_REVERSE_FIRST_LEN
        || !enginePathOptions.dfa()
        || !enginePathOptions.reverseDfa()
        || !canUseReverseDfa()
        || !scanner.isCodePointBoundary(searchFrom)) {
      return false;
    }
    Prog reverseProgram = flatReverseDfaProg();
    if (reverseProgram == null
        || reverseProgram.hasGraphemeSemantics()
        || reverseProgram.numLoopRegs() != 0) {
      return false;
    }
    int probeUnits =
        (int)
            Math.min(
                remaining,
                Math.min(
                    MAX_WHOLE_INPUT_PROBE_UNITS,
                    Math.max(MIN_END_ANCHORED_PROBE_UNITS, 4L * reverseProgram.size())));
    if (reject != null) {
      int tailStart = length - probeUnits;
      while (tailStart > searchFrom && !scanner.isCodePointBoundary(tailStart)) {
        tailStart--;
      }
      if (tailStart > searchFrom
          && reject.canRejectBoundedSuffix(text, scanner, tailStart, enginePathOptions)) {
        return false;
      }
    }
    Dfa reverse = reverseDfa();
    if (reverse == null) {
      return false;
    }
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER);
      diagnostics.incrementReverseDfaSearchCount();
    }
    Dfa.SearchResult rev =
        reverse.doSearchReverse(scanner, length, searchFrom, true, false, probeUnits);
    if (rev == null) {
      if (diagnostics != null) {
        diagnostics.decision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.DFA_BUDGET_EXCEEDED);
      }
      return false;
    }
    if (!rev.matched()
        || rev.ambiguous()
        || rev.pos() < searchFrom
        || (rev.pos() > searchFrom && !scanner.isCodePointBoundary(rev.pos()))) {
      if (diagnostics != null && rev.scanLimitReached()) {
        diagnostics.decision(
            MatchStrategy.DFA, StrategyDisposition.FALLBACK, StrategyReason.WORK_BUDGET_EXCEEDED);
      }
      return false;
    }
    if (reverseDfaState == REVERSE_DFA_CONTEXT_FREE) {
      return true;
    }
    if (diagnostics != null) {
      diagnostics.participate(MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION);
      diagnostics.incrementForwardDfaSearchCount();
    }
    Dfa.SearchResult fwd =
        forwardExistenceDfa()
            .searchExists(scanner, rev.pos(), true, false, AdaptiveBackoff.NEUTRAL);
    return fwd != null && fwd.matched();
  }

  /** Returns the find decisions shared by every find entry point. */
  FindPlan findPlan() {
    return findPlan;
  }

  /**
   * Recomputes and returns the multi-anchor descriptor (not retained after construction), for
   * tests.
   */
  MultiAnchorDescriptor multiAnchor() {
    return recomputeMultiAnchor();
  }

  private MultiAnchorDescriptor recomputeMultiAnchor() {
    return recomputeMultiAnchor(Compiler.prepare(reparseAst()).simplifiedSource());
  }

  private MultiAnchorDescriptor recomputeMultiAnchor(Regexp simplified) {
    MultiAnchorDescriptor descriptor =
        MultiAnchorCompiler.compile(simplified, flags, prog.hasWordBoundary());
    return descriptor != null ? descriptor : MultiAnchorDescriptor.NONE;
  }

  Prog flatReverseDfaProg() {
    ReverseDfa reverse = reverseDfaBundle(null);
    return reverse != null ? reverse.prog() : null;
  }

  /** Runs {@link #flatReverseDfaProg()} using a test-supplied AST source when preparing. */
  Prog flatReverseDfaProgForTesting(Supplier<Regexp> astSupplier) {
    ReverseDfa reverse = reverseDfaBundle(astSupplier);
    return reverse != null ? reverse.prog() : null;
  }

  private ReverseDfa reverseDfaBundle(Supplier<Regexp> astSupplier) {
    byte state = reverseDfaState;
    if (state != REVERSE_DFA_UNPREPARED) {
      if (state == REVERSE_DFA_UNSUPPORTED) {
        return null;
      }
      SoftReference<ReverseDfa> ref = reverseDfaRef;
      ReverseDfa bundle = ref != null ? ref.get() : null;
      if (bundle != null) {
        return bundle;
      }
    }
    return prepareReverseDfaProg(astSupplier);
  }

  private ReverseDfa prepareReverseDfaProg(Supplier<Regexp> astSupplier) {
    // Build once while live so setup always describes prog and a failed reverse compile is not
    // retried on every call. If GC clears the SoftReference, rebuild both together as one bundle.
    synchronized (this) {
      byte state = reverseDfaState;
      if (state == REVERSE_DFA_UNSUPPORTED) {
        return null;
      }
      if (state != REVERSE_DFA_UNPREPARED) {
        SoftReference<ReverseDfa> ref = reverseDfaRef;
        ReverseDfa existing = ref != null ? ref.get() : null;
        if (existing != null) {
          return existing;
        }
      }
      Regexp sourceAst = astSupplier != null ? astSupplier.get() : reparseAst();
      Compiler.Prepared prepared = Compiler.prepare(sourceAst);
      Prog graph = Compiler.compile(prepared, true);
      ReverseDfa bundle = null;
      if (graph != null) {
        if (graph.numLoopRegs() > 0) {
          Prog dfaGraph = Compiler.compileForDfa(prepared, true);
          if (dfaGraph != null) {
            graph = dfaGraph;
          }
        }
        // The reverse DFA executes only the flattened program.
        Prog flattened = graph.flattenedCopy();
        if (supportsDfa(flattened)) {
          // Reuse the forward class table when already built, without forcing forwardDfaSetup on
          // reverse-only paths.
          Dfa.Setup setup = Dfa.buildSetup(flattened, forwardDfaSetup);
          bundle = new ReverseDfa(flattened, setup);
        }
      }
      if (bundle != null) {
        reverseDfaRef = new SoftReference<>(bundle);
        if (state == REVERSE_DFA_UNPREPARED) {
          reverseDfaState =
              hasContextFreeLanguage(prog) && hasContextFreeLanguage(bundle.prog())
                  ? REVERSE_DFA_CONTEXT_FREE
                  : REVERSE_DFA_SUPPORTED;
        }
      } else {
        reverseDfaState = REVERSE_DFA_UNSUPPORTED;
      }
      return bundle;
    }
  }

  Dfa.Setup forwardDfaSetup() {
    Dfa.Setup setup = forwardDfaSetup;
    if (setup == null && forwardDfaSupported) {
      synchronized (this) {
        setup = forwardDfaSetup;
        if (setup == null) {
          setup = Dfa.buildSetup(flatDfaProg(), peekReverseDfaSetup());
          forwardDfaSetup = setup;
        }
      }
    }
    return setup;
  }

  private Dfa.Setup peekReverseDfaSetup() {
    SoftReference<ReverseDfa> ref = reverseDfaRef;
    ReverseDfa reverse = ref != null ? ref.get() : null;
    return reverse != null ? reverse.setup() : null;
  }

  Dfa.Setup reverseDfaSetup() {
    ReverseDfa reverse = reverseDfaBundle(null);
    return reverse != null ? reverse.setup() : null;
  }

  /**
   * Returns the full literal string for patterns that are entirely literal (no metacharacters), or
   * {@code null} if the pattern is not fully literal. For case-insensitive patterns, returns the
   * lowercase version.
   */
  String literalMatch() {
    return matchDescriptor.literalMatch();
  }

  boolean literalFoldCase() {
    return matchDescriptor.literalFoldCase();
  }

  boolean literalUnicodeFold() {
    return matchDescriptor.literalUnicodeFold();
  }

  byte[] literalMatchUtf8() {
    return literalMatchUtf8;
  }

  int[] literalMatchFailure() {
    return literalMatchFailure;
  }

  int[] literalMatchShifts() {
    return literalMatchShifts;
  }

  StringLiteralSearch.Plan literalSearchPlan() {
    return literalSearchPlan;
  }

  byte[] prefixUtf8() {
    return prefixUtf8;
  }

  /** Returns {@code true} if this pattern is a simple literal with no metacharacters. */
  boolean isLiteral() {
    return literalMatch() != null;
  }

  boolean startsWithGraphemeClusterBoundary() {
    return startsWithGraphemeClusterBoundary;
  }

  private Regexp reparseAst() {
    return Parser.parseWithoutDiagnostics(pattern, parseFlags);
  }

  /** Reparses and returns the source AST (not retained after construction), for tests. */
  Regexp ast() {
    return reparseAst();
  }

  /**
   * Returns an unmodifiable map of named capturing groups to their 1-based group indices.
   *
   * <p>If the pattern has no named capturing groups, an empty map is returned.
   *
   * @return an unmodifiable map from group names to group numbers
   * @since 20
   */
  public Map<String, Integer> namedGroups() {
    return astAnalysis.namedGroups();
  }

  AstAnalysis astAnalysis() {
    return astAnalysis;
  }

  /**
   * Returns this compiled pattern's opaque, positive diagnostics identity.
   *
   * <p>This is the same value reported by {@link PatternDescriptor#patternId()} in diagnostics
   * events. It is assigned even when diagnostics are disabled and remains stable for this instance.
   * Reading it does not compute static analysis.
   *
   * <p>Identities are unique among patterns created by the same loaded {@code Pattern} class.
   * Separately compiling the same expression produces different identities. They are process-local,
   * not persistent identifiers; deserialization recompiles the pattern with a new identity.
   *
   * @return this pattern's diagnostics identity
   */
  public long patternId() {
    return patternId;
  }

  /**
   * Returns immutable static diagnostics for this pattern.
   *
   * <p>Capabilities describe strategies that can participate for at least one supported operation
   * and input; runtime input length, operation shape, and engine budgets can still affect
   * selection.
   */
  public PatternAnalysis analysis() {
    PatternAnalysis result = patternAnalysis;
    if (result == null) {
      synchronized (this) {
        result = patternAnalysis;
        if (result == null) {
          result = buildPatternAnalysis();
          patternAnalysis = result;
        }
      }
    }
    return result;
  }

  PatternDescriptor descriptor() {
    PatternDescriptor result = patternDescriptor;
    if (result == null) {
      synchronized (this) {
        result = patternDescriptor;
        if (result == null) {
          result = new PatternDescriptor(patternId, analysis());
          patternDescriptor = result;
        }
      }
    }
    return result;
  }

  @ColdPath("Compile time.")
  private PatternAnalysis buildPatternAnalysis() {
    EnumSet<PatternFeature> features = EnumSet.noneOf(PatternFeature.class);
    EnumSet<PatternCapability> capabilities = EnumSet.noneOf(PatternCapability.class);
    EnumSet<PatternLimitation> limitations = EnumSet.noneOf(PatternLimitation.class);

    if (literalMatch() != null) {
      features.add(PatternFeature.LITERAL);
      capabilities.add(PatternCapability.LITERAL_MATCH);
    }
    if (literalAlternation != null) {
      capabilities.add(PatternCapability.LITERAL_MATCH);
    }
    if (prog.numCaptures() > 1) {
      features.add(PatternFeature.CAPTURES);
    }
    if (astAnalysis.hasAlt()) {
      features.add(PatternFeature.ALTERNATION);
    }
    if (astAnalysis.hasLazy()) {
      features.add(PatternFeature.LAZY_QUANTIFIER);
      limitations.add(PatternLimitation.LAZY_SEMANTICS_LIMIT_ONE_PASS);
    }
    if (astAnalysis.canMatchEmpty()) {
      features.add(PatternFeature.NULLABLE);
    }
    if (astAnalysis.hasNullableAlt()) {
      features.add(PatternFeature.NULLABLE_ALTERNATION);
      limitations.add(PatternLimitation.NULLABLE_ALTERNATION_LIMITS_ONE_PASS);
    }
    if (prog.anchorStart()) {
      features.add(PatternFeature.ANCHOR);
      features.add(PatternFeature.START_ANCHOR);
    }
    if (prog.anchorEnd()) {
      features.add(PatternFeature.ANCHOR);
      features.add(PatternFeature.END_ANCHOR);
    }
    if (prog.hasWordBoundary()) {
      features.add(PatternFeature.WORD_BOUNDARY);
    }
    if (prog.hasGraphemeSemantics()) {
      features.add(PatternFeature.GRAPHEME);
      limitations.add(PatternLimitation.GRAPHEME_REQUIRES_EXACT_ENGINE);
    }
    if (prog.hasPreviousMatchEnd()) {
      features.add(PatternFeature.PREVIOUS_MATCH_BOUNDARY);
      limitations.add(PatternLimitation.PREVIOUS_MATCH_BOUNDARY_REQUIRES_EXACT_ENGINE);
    }
    if ((flags & CASE_INSENSITIVE) != 0) {
      features.add(PatternFeature.CASE_INSENSITIVE);
    }
    if ((flags & UNICODE_CHARACTER_CLASS) != 0) {
      features.add(PatternFeature.UNICODE_CHARACTER_CLASS);
    }
    astAnalysis.addFeaturesTo(features);

    if (matchDescriptor.charClassMatch() != null
        || matchDescriptor.singleCharClass() != null
        || matchDescriptor.charClassRepeat() != null) {
      capabilities.add(PatternCapability.CHARACTER_CLASS_MATCH);
    }
    if (canOnePassPrimary()) {
      capabilities.add(PatternCapability.ONE_PASS_PRIMARY);
    }
    if (canOnePassSubmatch()) {
      capabilities.add(PatternCapability.ONE_PASS_CAPTURE_EXTRACTION);
    }
    if (fixedOffsetCaptures().derivableInAny()) {
      capabilities.add(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);
    }
    if (enginePathOptions.dfa() && !prog.hasGraphemeSemantics() && !prog.hasPreviousMatchEnd()) {
      capabilities.add(PatternCapability.DFA_BOUNDARY_SEARCH);
      if (prog.numLoopRegs() > 0) {
        capabilities.add(PatternCapability.DFA_REJECT_PREFILTER);
      }
    }
    int maxBitStateText = BitState.maxTextSize(prog);
    if (maxBitStateText >= 0) {
      capabilities.add(PatternCapability.BIT_STATE);
    } else {
      limitations.add(PatternLimitation.PROGRAM_TOO_LARGE_FOR_BIT_STATE);
    }
    capabilities.add(PatternCapability.NFA);

    if (prog.numLoopRegs() > 0) {
      features.add(PatternFeature.NESTED_NULLABLE_QUANTIFIER);
      features.add(PatternFeature.PROGRESS_CHECK);
      limitations.add(PatternLimitation.NULLABLE_LOOP_REQUIRES_EXACT_ENGINE);
    }
    if (features.contains(PatternFeature.CAPTURES)
        && (astAnalysis.hasAlt() || astAnalysis.hasLazy() || prog.numLoopRegs() > 0)) {
      limitations.add(PatternLimitation.CAPTURE_PRIORITY_REQUIRES_EXACT_ENGINE);
    }

    return new PatternAnalysis(
        features, capabilities, limitations, prog.size(), prog.numCaptures() - 1);
  }

  /**
   * Returns the number of capturing groups in this pattern, not counting the implicit group 0 for
   * the full match.
   */
  int numGroups() {
    return prog.numCaptures() - 1;
  }

  // ---------------------------------------------------------------------------
  // Flag mapping
  // ---------------------------------------------------------------------------

  /** The set of all flag bits we support. */
  private static final int SUPPORTED_FLAGS =
      UNIX_LINES
          | CASE_INSENSITIVE
          | COMMENTS
          | MULTILINE
          | LITERAL
          | DOTALL
          | UNICODE_CASE
          | UNICODE_CHARACTER_CLASS;

  /** Validates that no unsupported flag bits are set. */
  static void validateFlags(int flags) {
    int unsupported = flags & ~SUPPORTED_FLAGS;
    if (unsupported != 0) {
      throw new IllegalArgumentException(
          "Unsupported flags: 0x"
              + Integer.toHexString(unsupported)
              + ". CANON_EQ is not supported by SafeRE.");
    }
  }

  /** Returns JDK-compatible effective flags after applying implied flags. */
  static int effectiveFlags(int flags) {
    if ((flags & UNICODE_CHARACTER_CLASS) != 0) {
      flags |= UNICODE_CASE;
    }
    return flags;
  }

  /**
   * Converts {@code java.util.regex.Pattern} flags to internal {@link ParseFlags}.
   *
   * <p>The baseline is {@link ParseFlags#LIKE_PERL}, which includes {@code ONE_LINE} (single-line
   * mode where {@code ^} and {@code $} match only at the start/end of the entire input).
   */
  static int toParseFlags(int flags) {
    // Start with LIKE_PERL as the baseline.
    int pf = ParseFlags.LIKE_PERL;

    if ((flags & CASE_INSENSITIVE) != 0) {
      pf |= ParseFlags.FOLD_CASE;
    }
    if ((flags & MULTILINE) != 0) {
      // Multiline mode: ^ and $ match at line boundaries.
      // Remove ONE_LINE so that ^ and $ are per-line.
      pf &= ~ParseFlags.ONE_LINE;
    }
    if ((flags & DOTALL) != 0) {
      pf |= ParseFlags.DOT_NL;
    }
    if ((flags & LITERAL) != 0) {
      pf |= ParseFlags.LITERAL;
    }
    if ((flags & COMMENTS) != 0) {
      pf |= ParseFlags.COMMENTS;
    }
    if ((flags & UNICODE_CASE) != 0) {
      pf |= ParseFlags.UNICODE_CASE;
    }
    if ((flags & UNICODE_CHARACTER_CLASS) != 0) {
      pf |= ParseFlags.UNICODE_GROUPS | ParseFlags.UNICODE_CHAR_CLASS;
    }
    if ((flags & UNIX_LINES) != 0) {
      pf |= ParseFlags.UNIX_LINES;
    }
    return pf;
  }

  // ---------------------------------------------------------------------------
  // Grapheme cluster boundary analysis
  // ---------------------------------------------------------------------------

  private static boolean startsWithGraphemeClusterBoundary(Regexp re) {
    Regexp first = firstMeaningfulNode(re);
    return first != null && first.op == RegexpOp.GRAPHEME_CLUSTER_BOUNDARY;
  }

  /**
   * Conservative start-position accelerator.
   *
   * <p>Every match must start at a multiline {@code ^} position, optionally with the first consumed
   * ASCII character in {@code asciiStart}. The accelerator only advances the initial search
   * position before handing off to the normal linear engine pipeline.
   */
  static final class StartAcceleration {
    final boolean requireLineStart;
    final boolean allowLineStart;
    final AsciiBitmap asciiStart;

    StartAcceleration(boolean requireLineStart, boolean allowLineStart, AsciiBitmap asciiStart) {
      this.requireLineStart = requireLineStart;
      this.allowLineStart = allowLineStart;
      this.asciiStart = asciiStart;
    }
  }

  static final class FixedOffsetLiteral {
    private final String literal;
    private final int minOffset;
    private final int maxOffset;
    private final int[] discreteOffsets;
    private final byte[] utf8;
    private final int[] failure;
    private final int[] shifts;

    FixedOffsetLiteral(String literal, int offset) {
      this(literal, offset, offset, new int[] {offset});
    }

    FixedOffsetLiteral(String literal, int minOffset, int maxOffset, int[] discreteOffsets) {
      this.literal = literal;
      this.minOffset = minOffset;
      this.maxOffset = maxOffset;
      this.discreteOffsets = discreteOffsets;
      this.utf8 = literal.getBytes(StandardCharsets.UTF_8);
      this.failure = literalFailure(utf8);
      this.shifts = literalShifts(utf8);
    }

    String literal() {
      return literal;
    }

    int offset() {
      return minOffset;
    }

    int minOffset() {
      return minOffset;
    }

    int maxOffset() {
      return maxOffset;
    }

    int[] discreteOffsets() {
      return discreteOffsets;
    }

    boolean isExactOffset() {
      return minOffset == maxOffset;
    }

    byte[] utf8() {
      return utf8;
    }

    int[] failure() {
      return failure;
    }

    int[] shifts() {
      return shifts;
    }
  }

  private static Regexp firstMeaningfulNode(Regexp re) {
    Regexp node = unwrapCaptures(re);
    if (node == null) {
      return null;
    }
    if (node.op == RegexpOp.CONCAT && node.nsub() > 0) {
      return unwrapCaptures(node.subs.get(0));
    }
    return node;
  }

  private static Regexp unwrapCaptures(Regexp re) {
    Regexp node = re;
    while (node != null && (node.op == RegexpOp.CAPTURE || node.op == RegexpOp.NON_CAPTURE)) {
      node = node.sub();
    }
    return node;
  }

  /**
   * Holds precomputed data for the character-class-match fast path. {@code ranges} is treated as
   * immutable and may be shared with the source {@link CharClass}, compiled {@link Prog}, or
   * leading {@link CharClassScanInfo}; callers must not modify it.
   */
  // TODO(#98): Replace int[] with Guava ImmutableIntArray to get proper value semantics.
  @SuppressWarnings("ArrayRecordComponent")
  record CharClassMatchInfo(int[] ranges, long bitmap0, long bitmap1, boolean allowEmpty) {}

  /**
   * Detects patterns that are structurally a single character class under a quantifier covering the
   * entire string — e.g., {@code [a-zA-Z]+}, {@code \d*}, {@code \w{1,}}, {@code [0-9]+}. When
   * detected, {@code matches()} can use a tight character-scanning loop with precomputed bitmaps
   * instead of the full engine cascade.
   *
   * <p>Sees through the implicit group-0 CAPTURE wrapper. Returns {@code null} if the pattern has
   * any user capture groups (the fast path only produces group 0).
   */
  @ColdPath("Compile time.")
  private static CharClassMatchInfo extractCharClassMatch(
      Regexp re, boolean hasUserCaptures, CharClassScanInfo leadingClass) {
    Regexp node = re;

    // Unwrap implicit group-0 capture.
    if (node.op == RegexpOp.CAPTURE && node.cap == 0) {
      node = node.sub();
    }

    // Must be a quantifier: PLUS (min=1), STAR (min=0), or REPEAT (min >= 0, max = -1).
    boolean allowEmpty;
    switch (node.op) {
      case PLUS -> allowEmpty = false;
      case STAR -> allowEmpty = true;
      case REPEAT -> {
        if (node.max != -1) {
          return null; // bounded repeat like {3,5} — not a "cover entire string" pattern
        }
        if (node.min > 1) {
          return null; // {2,} or higher — would need code point counting; not worth optimizing
        }
        allowEmpty = (node.min == 0);
      }
      default -> {
        return null;
      }
    }

    Regexp inner = node.sub();

    // Reject if the original pattern has user capture groups — the fast path only produces
    // group 0, so it can't provide group(1) etc.
    if (hasUserCaptures) {
      return null;
    }

    CharClass cc;
    if (inner.op == RegexpOp.CHAR_CLASS && inner.charClass != null) {
      cc = inner.charClass;
    } else if (inner.op == RegexpOp.LITERAL) {
      cc = literalCharClass(inner.rune, inner.flags);
    } else {
      return null;
    }
    if (cc.isEmpty()) {
      return null;
    }
    if (leadingClass != null && MultiAnchorCompiler.hasRanges(leadingClass, cc)) {
      return new CharClassMatchInfo(
          leadingClass.ranges(), leadingClass.bitmap0(), leadingClass.bitmap1(), allowEmpty);
    }

    // Reuse the immutable flat ranges array directly and precompute ASCII bitmaps.
    int[] ranges = cc.flatRanges();
    long b0 = 0;
    long b1 = 0;
    for (int i = 0; i < ranges.length; i += 2) {
      int lo = ranges[i];
      if (lo >= 128) {
        break;
      }
      int end = Math.min(ranges[i + 1], 127);
      for (int cp = Math.max(lo, 0); cp <= end; cp++) {
        if (cp < 64) {
          b0 |= 1L << cp;
        } else {
          b1 |= 1L << (cp - 64);
        }
      }
    }
    return new CharClassMatchInfo(ranges, b0, b1, allowEmpty);
  }

  /**
   * Detects patterns that are exactly one character class, such as {@code [a-z]} or {@code
   * \p{javaLetter}}. The fast path only produces group 0, so patterns with user capture groups are
   * excluded.
   */
  private static CharClassScanInfo extractSingleCharClass(
      Regexp re, boolean hasUserCaptures, CharClassScanInfo leadingClass) {
    Regexp node = re;
    if (node.op == RegexpOp.CAPTURE && node.cap == 0) {
      node = node.sub();
    }
    if (node.op != RegexpOp.CHAR_CLASS || node.charClass == null || hasUserCaptures) {
      return null;
    }
    CharClass cc = node.charClass;
    if (cc.isEmpty()) {
      return null;
    }
    if (leadingClass != null && MultiAnchorCompiler.hasRanges(leadingClass, cc)) {
      return leadingClass;
    }
    return CharClassScanInfo.fromCharClass(cc);
  }

  record SuffixInfo(String suffix, boolean wasDollar, boolean unixLines, boolean foldCase) {
    SuffixInfo(String suffix, boolean wasDollar) {
      this(suffix, wasDollar, false, false);
    }

    SuffixInfo(String suffix, boolean wasDollar, boolean unixLines) {
      this(suffix, wasDollar, unixLines, false);
    }
  }

  record EndAnchoredCharClassInfo(AsciiBitmap bitmap, boolean wasDollar, boolean unixLines) {
    EndAnchoredCharClassInfo(AsciiBitmap bitmap, boolean wasDollar) {
      this(bitmap, wasDollar, false);
    }
  }

  static CharClass literalCharClass(int cp, int flags) {
    CharClassBuilder ccb = new CharClassBuilder();
    if ((flags & ParseFlags.FOLD_CASE) == 0) {
      ccb.addRange(cp, cp);
    } else if ((flags & ParseFlags.UNICODE_CASE) == 0) {
      UnicodeCaseFolding.addAsciiFoldedRange(ccb, cp, cp);
    } else {
      UnicodeCaseFolding.addUnicodeFoldedRange(ccb, cp, cp);
    }
    return ccb.build();
  }

  private record LiteralResult(String literal, boolean foldCase, boolean unicodeFold) {
    static final LiteralResult NONE = new LiteralResult(null, false, false);
  }

  /**
   * Extracts the full literal string if this pattern is entirely literal (no metacharacters, no
   * quantifiers, no alternation). Transparent groups (e.g. non-capturing groups) are unwrapped.
   *
   * <p>Returns {@link LiteralResult#NONE} if the pattern is not fully literal. For case-insensitive
   * patterns, returns the normalized lowercase version with {@code foldCase=true}, and sets {@code
   * unicodeFold=true} when Unicode simple-fold matching is required.
   *
   * <p>The result does not record a leading text anchor, so callers rely on {@link
   * Prog#anchorStart()} to enforce it. The compiler detects anchors only to a bounded nesting depth
   * and otherwise leaves the assertion in the program. When {@code anchorStart} is false, a pattern
   * with a text anchor is therefore not treated as a literal.
   */
  @ColdPath("Compile time.")
  private static LiteralResult extractLiteralMatch(Regexp re, boolean anchorStart) {
    Regexp node = re;

    // Unwrap outer CAPTURE (group 0).
    while (node != null && node.op == RegexpOp.CAPTURE) {
      node = node.sub();
    }
    if (node == null) {
      return LiteralResult.NONE;
    }

    boolean foldCase = false;
    boolean foldCaseInitialized = false;
    boolean unicodeFold = false;
    boolean hasAsciiOnlyNonUniformFold = false;
    StringBuilder sb = new StringBuilder();

    switch (node.op) {
      case LITERAL -> {
        if (!Utils.isValidRune(node.rune)) {
          return LiteralResult.NONE;
        }
        foldCase = (node.flags & ParseFlags.FOLD_CASE) != 0;
        sb.appendCodePoint(foldCase ? Ascii.toLowerCase(node.rune) : node.rune);
      }
      case LITERAL_STRING -> {
        foldCase = (node.flags & ParseFlags.FOLD_CASE) != 0;
        if (node.runes != null) {
          for (int r : node.runes) {
            if (!Utils.isValidRune(r)) {
              return LiteralResult.NONE;
            }
            sb.appendCodePoint(foldCase ? Ascii.toLowerCase(r) : r);
          }
        }
      }
      case CONCAT -> {
        for (Regexp child : node.subs) {
          // Each child must be LITERAL, LITERAL_STRING, or a Unicode simple-fold CHAR_CLASS.
          Regexp c = child;
          while (c != null && (c.op == RegexpOp.CAPTURE || c.op == RegexpOp.NON_CAPTURE)) {
            c = c.sub();
          }
          if (c == null) {
            return LiteralResult.NONE;
          }
          if (c.op == RegexpOp.BEGIN_TEXT) {
            if (!anchorStart || sb.length() > 0) {
              return LiteralResult.NONE;
            }
            continue;
          }
          boolean childFoldCase = (c.flags & ParseFlags.FOLD_CASE) != 0;
          boolean childUnicodeCase = (c.flags & ParseFlags.UNICODE_CASE) != 0;
          switch (c.op) {
            case LITERAL -> {
              if (!Utils.isValidRune(c.rune)) {
                return LiteralResult.NONE;
              }
              if (Inst.simpleFold(c.rune) != c.rune) {
                if (!foldCaseInitialized) {
                  foldCase = childFoldCase;
                  foldCaseInitialized = true;
                } else if (childFoldCase != foldCase) {
                  return LiteralResult.NONE;
                }
                if (childFoldCase
                    && !childUnicodeCase
                    && !MultiAnchorCompiler.isAsciiOnlyFoldCycle(c.rune)) {
                  hasAsciiOnlyNonUniformFold = true;
                }
              }
              sb.appendCodePoint(childFoldCase ? Ascii.toLowerCase(c.rune) : c.rune);
            }
            case LITERAL_STRING -> {
              if (c.runes == null) {
                return LiteralResult.NONE;
              }
              for (int r : c.runes) {
                if (!Utils.isValidRune(r)) {
                  return LiteralResult.NONE;
                }
                if (Inst.simpleFold(r) != r) {
                  if (!foldCaseInitialized) {
                    foldCase = childFoldCase;
                    foldCaseInitialized = true;
                  } else if (childFoldCase != foldCase) {
                    return LiteralResult.NONE;
                  }
                  if (childFoldCase
                      && !childUnicodeCase
                      && !MultiAnchorCompiler.isAsciiOnlyFoldCycle(r)) {
                    hasAsciiOnlyNonUniformFold = true;
                  }
                }
                sb.appendCodePoint(childFoldCase ? Ascii.toLowerCase(r) : r);
              }
            }
            case CHAR_CLASS -> {
              int rep = MultiAnchorCompiler.simpleFoldClassRepresentative(c.charClass);
              if (rep < 0) {
                return LiteralResult.NONE;
              }
              if (!foldCaseInitialized) {
                foldCase = true;
                foldCaseInitialized = true;
              } else if (!foldCase) {
                return LiteralResult.NONE;
              }
              if (!MultiAnchorCompiler.isAsciiOnlyFoldCycle(rep)) {
                unicodeFold = true;
              }
              sb.appendCodePoint(
                  MultiAnchorCompiler.normalizeSimpleFoldRepresentative(rep, c.charClass));
            }
            default -> {
              return LiteralResult.NONE;
            }
          }
        }
      }
      case EMPTY_MATCH -> {
        // Empty pattern matches empty string.
        return new LiteralResult("", false, false);
      }
      default -> {
        return LiteralResult.NONE;
      }
    }

    if (unicodeFold && hasAsciiOnlyNonUniformFold) {
      return LiteralResult.NONE;
    }
    if (sb.isEmpty()) {
      return new LiteralResult("", false, false);
    }
    return new LiteralResult(sb.toString(), foldCase, unicodeFold);
  }

  /** Deserialization: recompile the pattern from the stored string and flags. */
  private Object readResolve() {
    return compile(pattern(), flags());
  }
}

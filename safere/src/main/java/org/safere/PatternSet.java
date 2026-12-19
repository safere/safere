// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.util.Objects.requireNonNull;

import java.lang.ref.SoftReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.PatternSyntaxException;

/**
 * A compiled set of regular expression patterns that can be matched against a text simultaneously.
 *
 * <p>{@code PatternSet} checks DFA-compatible patterns in one pass over the input when the DFA
 * stays within its state budget. This is useful for tasks such as URL routing, lexical analysis, or
 * content filtering where the input must be checked against many patterns.
 *
 * <p>Usage:
 *
 * <pre>{@code
 * PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
 * int id0 = builder.add("foo");
 * int id1 = builder.add("bar");
 * int id2 = builder.add("[0-9]+");
 * PatternSet set = builder.compile();
 *
 * List<Integer> matches = set.match("foobar123");
 * // matches contains id0, id1, id2
 * }</pre>
 *
 * <p>Each pattern can be added with its own {@link Pattern} flags, such as {@link
 * Pattern#CASE_INSENSITIVE}, through {@link Builder#add(String, int)}. A pattern's flags apply only
 * to that pattern.
 *
 * <p>This class is modeled on RE2's {@code RE2::Set}. DFA-compatible patterns are combined into a
 * single DFA automaton for fast matching. Members that require exact matching after simplification
 * (such as consuming grapheme clusters {@code \X} or the previous-match boundary {@code \G}) are
 * evaluated separately alongside the combined DFA, and their results are merged in ascending index
 * order. If the DFA exhausts its state budget, the match falls back to running each pattern
 * individually. Fallback {@link Pattern} instances are compiled lazily on first use with the same
 * non-capturing parse flags as the set and cached across calls.
 */
public final class PatternSet {

  /** Anchor mode for the pattern set. Determines how patterns are matched against the text. */
  public enum Anchor {
    /** Patterns can match anywhere in the text. */
    UNANCHORED,

    /** Patterns must match starting at the beginning of the text. */
    ANCHOR_START,

    /** Patterns must match the entire text from start to end. */
    ANCHOR_BOTH
  }

  private final Anchor anchor;

  /** Combined DFA program for DFA-compatible members, or {@code null} if every member is exact. */
  private final Prog prog;

  /** Sorted indices of members requiring exact matching, or {@code null} if none. */
  private final int[] exactIndices;

  private final int size;
  private final List<String> patterns;
  private final int[] flags;
  private final int maxDfaStates;
  private final int fallbackMaxInst;

  /** Lazily populated cache of per-member fallback patterns compiled with {@code NEVER_CAPTURE}. */
  private volatile AtomicReferenceArray<FallbackSlot> fallbackPatterns;

  private static final class FallbackSlot {
    volatile Pattern pattern;
  }

  private final Object fallbackCacheLock = new Object();

  /** Lazily built immutable DFA setup shared across per-thread DFA instances. */
  private volatile Dfa.Setup dfaSetup;

  // Each PatternSet caches its multi-match DFA per thread so warm DFA state tables persist across
  // repeated match() calls. The first thread to use the PatternSet keeps its DFA in ownerDfa, so a
  // PatternSet used by one thread never adds an entry to a ThreadLocalMap. Other threads use
  // otherThreadDfas, created when a second thread first needs a DFA. Holding each DFA behind a
  // SoftReference lets GC reclaim cached state tables under memory pressure and avoids strongly
  // pinning a child ClassLoader when PatternSet instances are stored in static final fields.

  /** The {@link Thread#threadId} of the thread that owns {@link #ownerDfa}, or 0 if unclaimed. */
  private volatile long ownerThreadId;

  /** Only accessed by the thread whose ID is {@link #ownerThreadId}. */
  private SoftReference<Dfa> ownerDfa;

  // Per-PatternSet ThreadLocal is intentional, see above.
  @SuppressWarnings("ThreadLocalUsage")
  private volatile ThreadLocal<SoftReference<Dfa>> otherThreadDfas;

  // Cache initialization must not compete with callers holding the PatternSet monitor.
  private final Object dfaCacheLock = new Object();

  /** Parse flags for pattern set patterns: Perl-compatible without captures. */
  private static final int SET_PARSE_FLAGS = ParseFlags.LIKE_PERL | ParseFlags.NEVER_CAPTURE;

  /** Default maximum number of DFA states before falling back to NFA. */
  static final int DEFAULT_MAX_DFA_STATES = 10_000;

  private PatternSet(
      Anchor anchor,
      Prog prog,
      int[] exactIndices,
      int size,
      List<String> patterns,
      int[] flags,
      int maxDfaStates,
      int fallbackMaxInst) {
    this.anchor = anchor;
    this.prog = prog;
    this.exactIndices = exactIndices;
    this.size = size;
    this.patterns = patterns;
    this.flags = flags;
    this.maxDfaStates = maxDfaStates;
    this.fallbackMaxInst = fallbackMaxInst;
  }

  /**
   * Returns the number of patterns in this set.
   *
   * @return the number of patterns
   */
  public int size() {
    return size;
  }

  /**
   * Returns the pattern at the given index.
   *
   * @param index the pattern index (as returned by {@link Builder#add})
   * @return the pattern string
   * @throws IndexOutOfBoundsException if index is out of range
   */
  public String pattern(int index) {
    return patterns.get(index);
  }

  /**
   * Returns the match flags of the pattern at the given index.
   *
   * <p>The result is the flags passed to {@link Builder#add(String, int)} (zero for {@link
   * Builder#add(String)}) plus any implied flags: like {@link Pattern#flags()}, {@link
   * Pattern#UNICODE_CHARACTER_CLASS} implies {@link Pattern#UNICODE_CASE}. Inline modifiers in the
   * pattern affect matching but do not change the returned mask. For example, a pattern added as
   * {@code add("(?i)error")} reports zero flags and still matches {@code "ERROR"}.
   *
   * @param index the pattern index (as returned by {@link Builder#add})
   * @return the flags the pattern was added with, plus implied flags
   * @throws IndexOutOfBoundsException if index is out of range
   */
  public int flags(int index) {
    return flags[index];
  }

  /**
   * Tests whether any pattern in this set matches the text.
   *
   * @param text the input text to match against
   * @return {@code true} if at least one pattern matches
   */
  public boolean matches(String text) {
    requireNonNull(text, "text");
    if (prog == null) {
      return anyFallbackMatches(text);
    }

    Dfa.ManyMatchResult dfaResult =
        getOrCreateDfa().doSearchMany(text, anchor != Anchor.UNANCHORED);
    if (dfaResult == null) {
      return anyFallbackMatches(text);
    }
    if (dfaResult.matched()) {
      return true;
    }
    if (exactIndices == null) {
      return false;
    }
    for (int index : exactIndices) {
      if (matchesFallbackMember(index, text)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Matches the text against all patterns and returns the indices of the patterns that matched.
   *
   * <p>The returned list contains the 0-based indices (as returned by {@link Builder#add}) of all
   * patterns that matched the text. The list is sorted in ascending order. If no pattern matched,
   * an empty list is returned.
   *
   * @param text the input text to match against
   * @return a sorted list of indices of matching patterns (may be empty)
   */
  public List<Integer> match(String text) {
    requireNonNull(text, "text");
    if (prog == null) {
      return matchFallback(text);
    }

    // Try DFA multi-match first for DFA-compatible members.
    Dfa.ManyMatchResult dfaResult =
        getOrCreateDfa().doSearchMany(text, anchor != Anchor.UNANCHORED);
    if (dfaResult != null) {
      if (exactIndices == null) {
        return toMatchList(dfaResult);
      }
      return mergeWithExactMatches(dfaResult, text);
    }

    // DFA bailed out; fall back to evaluating each member individually.
    return matchFallback(text);
  }

  Dfa.Setup dfaSetup() {
    if (prog == null) {
      return null;
    }
    Dfa.Setup setup = dfaSetup;
    if (setup == null) {
      synchronized (dfaCacheLock) {
        setup = dfaSetup;
        if (setup == null) {
          setup = Dfa.buildSetup(prog);
          dfaSetup = setup;
        }
      }
    }
    return setup;
  }

  private Dfa getOrCreateDfa() {
    long threadId = Thread.currentThread().threadId();
    long owner = ownerThreadId;
    if (owner == 0) {
      synchronized (dfaCacheLock) {
        owner = ownerThreadId;
        if (owner == 0) {
          owner = threadId;
          ownerThreadId = owner;
        }
      }
    }
    if (owner == threadId) {
      SoftReference<Dfa> ref = ownerDfa;
      Dfa dfa = ref != null ? ref.get() : null;
      if (dfa == null) {
        dfa = Dfa.forPatternSet(prog, maxDfaStates, dfaSetup());
        ownerDfa = new SoftReference<>(dfa);
      }
      return dfa;
    }
    ThreadLocal<SoftReference<Dfa>> dfas = otherThreadDfas();
    SoftReference<Dfa> ref = dfas.get();
    Dfa dfa = ref != null ? ref.get() : null;
    if (dfa == null) {
      dfa = Dfa.forPatternSet(prog, maxDfaStates, dfaSetup());
      dfas.set(new SoftReference<>(dfa));
    }
    return dfa;
  }

  private ThreadLocal<SoftReference<Dfa>> otherThreadDfas() {
    ThreadLocal<SoftReference<Dfa>> dfas = otherThreadDfas;
    if (dfas == null) {
      synchronized (dfaCacheLock) {
        dfas = otherThreadDfas;
        if (dfas == null) {
          dfas = new ThreadLocal<>();
          otherThreadDfas = dfas;
        }
      }
    }
    return dfas;
  }

  /**
   * Returns the combined DFA program, or {@code null} if every member requires exact matching.
   * Package-private for testing.
   */
  Prog prog() {
    return prog;
  }

  /**
   * Returns whether any member requires exact-only evaluation outside the shared DFA.
   * Package-private for testing.
   */
  boolean hasExactMembers() {
    return exactIndices != null;
  }

  /**
   * Returns the cached fallback pattern at {@code index} without compiling it. Package-private for
   * testing.
   */
  Pattern cachedFallbackPattern(int index) {
    AtomicReferenceArray<FallbackSlot> cache = fallbackPatterns;
    FallbackSlot slot = cache != null ? cache.get(index) : null;
    return slot != null ? slot.pattern : null;
  }

  /** Returns the current thread's cached DFA without creating it. Package-private for testing. */
  Dfa cachedDfa() {
    SoftReference<Dfa> ref;
    if (ownerThreadId == Thread.currentThread().threadId()) {
      ref = ownerDfa;
    } else {
      ThreadLocal<SoftReference<Dfa>> dfas = otherThreadDfas;
      ref = dfas != null ? dfas.get() : null;
    }
    return ref != null ? ref.get() : null;
  }

  private static List<Integer> toMatchList(Dfa.ManyMatchResult dfaResult) {
    if (!dfaResult.matched()) {
      return Collections.emptyList();
    }
    int[] matchIds = dfaResult.matchIds();
    List<Integer> result = new ArrayList<>(matchIds.length);
    for (int id : matchIds) {
      result.add(id);
    }
    return Collections.unmodifiableList(result);
  }

  private List<Integer> mergeWithExactMatches(Dfa.ManyMatchResult dfaResult, String text) {
    int[] dfaIds = dfaResult.matchIds();
    int dfaPos = 0;
    List<Integer> result = null;
    for (int exactId : exactIndices) {
      if (matchesFallbackMember(exactId, text)) {
        if (result == null) {
          result = new ArrayList<>(dfaIds.length + 1);
        }
        while (dfaPos < dfaIds.length && dfaIds[dfaPos] < exactId) {
          result.add(dfaIds[dfaPos++]);
        }
        result.add(exactId);
      }
    }
    if (result == null) {
      return toMatchList(dfaResult);
    }
    while (dfaPos < dfaIds.length) {
      result.add(dfaIds[dfaPos++]);
    }
    return Collections.unmodifiableList(result);
  }

  /**
   * Fallback matching that evaluates each member individually. Used when every member requires
   * exact matching or when the DFA exceeds its state budget.
   */
  private List<Integer> matchFallback(String text) {
    List<Integer> result = null;
    for (int i = 0; i < size; i++) {
      if (matchesFallbackMember(i, text)) {
        if (result == null) {
          result = new ArrayList<>();
        }
        result.add(i);
      }
    }
    return result == null ? Collections.emptyList() : Collections.unmodifiableList(result);
  }

  private boolean anyFallbackMatches(String text) {
    for (int i = 0; i < size; i++) {
      if (matchesFallbackMember(i, text)) {
        return true;
      }
    }
    return false;
  }

  private boolean matchesFallbackMember(int index, String text) {
    Matcher m = fallbackPattern(index).matcher(text);
    return switch (anchor) {
      case UNANCHORED -> m.find();
      case ANCHOR_START -> m.lookingAt();
      case ANCHOR_BOTH -> m.matches();
    };
  }

  private Pattern fallbackPattern(int index) {
    AtomicReferenceArray<FallbackSlot> cache = fallbackPatterns;
    if (cache == null) {
      synchronized (fallbackCacheLock) {
        cache = fallbackPatterns;
        if (cache == null) {
          cache = new AtomicReferenceArray<>(size);
          fallbackPatterns = cache;
        }
      }
    }
    FallbackSlot slot = cache.get(index);
    if (slot == null) {
      FallbackSlot fresh = new FallbackSlot();
      FallbackSlot existing = cache.compareAndExchange(index, null, fresh);
      slot = existing == null ? fresh : existing;
    }
    Pattern cached = slot.pattern;
    if (cached != null) {
      return cached;
    }
    // Only callers preparing the same member need to wait for each other.
    Pattern compiled;
    synchronized (slot) {
      cached = slot.pattern;
      if (cached != null) {
        return cached;
      }
      compiled = Pattern.compileForPatternSet(patterns.get(index), flags[index], fallbackMaxInst);
      slot.pattern = compiled;
    }
    // A synchronous listener may match this set again, even on another thread. Publish the
    // complete pattern first and release the lock before invoking user code.
    try {
      compiled.notifyCompiled();
    } catch (RuntimeException | Error failure) {
      slot.pattern = null;
      throw failure;
    }
    return compiled;
  }

  /**
   * Builder for constructing a {@link PatternSet}. Add patterns one at a time, then compile the
   * set.
   *
   * <p>Once {@link #compile()} is called, no more patterns can be added.
   */
  public static final class Builder {
    private final Anchor anchor;
    private final List<String> patterns = new ArrayList<>();
    private final IntArrayList flags = new IntArrayList();
    private final List<Regexp> parsed = new ArrayList<>();
    private boolean compiled;

    /**
     * Creates a new builder with the given anchor mode.
     *
     * @param anchor the anchor mode for matching
     */
    public Builder(Anchor anchor) {
      this.anchor = anchor;
    }

    /**
     * Adds a pattern to the set.
     *
     * @param pattern the regular expression pattern
     * @return the 0-based index assigned to this pattern
     * @throws PatternSyntaxException if the pattern is invalid
     * @throws IllegalStateException if {@link #compile()} has already been called
     */
    public int add(String pattern) {
      return add(pattern, 0);
    }

    /**
     * Adds a pattern to the set with the given match flags.
     *
     * <p>The flags have the same meaning as in {@link Pattern#compile(String, int)} and apply only
     * to this pattern. For example, a pattern added with {@link Pattern#CASE_INSENSITIVE} matches
     * case-insensitively while other patterns in the set remain case-sensitive. Inline flags in the
     * pattern, such as {@code (?-i)}, can still override them.
     *
     * @param pattern the regular expression pattern
     * @param flags match flags, a bit mask that may include {@link Pattern#CASE_INSENSITIVE},
     *     {@link Pattern#MULTILINE}, {@link Pattern#DOTALL}, {@link Pattern#UNICODE_CASE}, {@link
     *     Pattern#UNICODE_CHARACTER_CLASS}, {@link Pattern#LITERAL}, {@link Pattern#COMMENTS}, and
     *     {@link Pattern#UNIX_LINES}
     * @return the 0-based index assigned to this pattern
     * @throws PatternSyntaxException if the pattern is invalid
     * @throws IllegalArgumentException if the flags contain unsupported bits (e.g., {@code
     *     CANON_EQ})
     * @throws IllegalStateException if {@link #compile()} has already been called
     */
    public int add(String pattern, int flags) {
      if (compiled) {
        throw new IllegalStateException("Cannot add patterns after compile()");
      }
      requireNonNull(pattern, "pattern");
      Pattern.validateFlags(flags);
      int effectiveFlags = Pattern.effectiveFlags(flags);
      // Validate the pattern by parsing it and retain the AST for compile().
      Regexp ast = Parser.parse(pattern, setParseFlags(effectiveFlags));

      int index = patterns.size();
      patterns.add(pattern);
      this.flags.add(effectiveFlags);
      parsed.add(ast);
      return index;
    }

    /**
     * Compiles the set and partitions its members for shared DFA and individual matching.
     *
     * @return the compiled {@link PatternSet}
     * @throws IllegalStateException if no patterns have been added or if already compiled
     * @throws IllegalArgumentException if the compiled pattern set exceeds the compiler instruction
     *     limit
     */
    public PatternSet compile() {
      return compile(DEFAULT_MAX_DFA_STATES);
    }

    /**
     * Compiles all added patterns with a custom DFA state budget. Package-private for testing.
     *
     * @param maxDfaStates maximum number of DFA states before falling back to NFA
     * @return the compiled {@link PatternSet}
     */
    PatternSet compile(int maxDfaStates) {
      return compile(maxDfaStates, Compiler.DEFAULT_MAX_INST);
    }

    /**
     * Compiles all added patterns with custom DFA state and compiler instruction budgets.
     * Package-private for testing.
     *
     * @param maxDfaStates maximum number of DFA states before falling back to NFA
     * @param maxInst maximum number of compiled instructions allowed across the combined DFA
     *     automaton and any exact-only member programs
     * @return the compiled {@link PatternSet}
     */
    PatternSet compile(int maxDfaStates, int maxInst) {
      if (compiled) {
        throw new IllegalStateException("compile() has already been called");
      }
      if (patterns.isEmpty()) {
        throw new IllegalStateException("No patterns have been added");
      }
      compiled = true;

      int parseFlags = SET_PARSE_FLAGS;
      int size = patterns.size();
      int[] patternFlags = flags.toArray();
      Prog dfaProg = null;
      int[] exactIndices = null;
      boolean hasGraphemeSemantics = false;
      try {
        List<Regexp> dfaTagged = new ArrayList<>(size);
        IntArrayList exactIds = null;
        List<Regexp> exactSimplified = null;
        ArrayDeque<Regexp> stack = new ArrayDeque<>();
        for (int i = 0; i < size; i++) {
          // Each pattern's flags are recorded on its own AST nodes, so patterns with different
          // flags can share one combined program.
          Regexp re = parsed.get(i);
          if (containsExactOnlyOp(re, stack, false)) {
            Regexp simplified = Simplifier.simplify(re);
            if (simplified == null) {
              throw new IllegalArgumentException("compiled pattern set too large");
            }
            if (containsExactOnlyOp(simplified, stack, true)) {
              if (exactIds == null) {
                exactIds = new IntArrayList();
                exactSimplified = new ArrayList<>();
              }
              exactIds.add(i);
              exactSimplified.add(simplified);
              continue;
            }
            // Keep the unsimplified AST for dfaTagged so Compiler.prepare(combined) simplifies it
            // once, matching Pattern.compileForPatternSet and keeping maxCapture() on a tree.
          }
          Regexp haveMatch = Regexp.haveMatch(i, parseFlags);
          dfaTagged.add(Regexp.concat(List.of(re, haveMatch), parseFlags));
        }

        int remainingInst = maxInst;
        if (!dfaTagged.isEmpty()) {
          Regexp combined =
              dfaTagged.size() == 1
                  ? dfaTagged.getFirst()
                  : Regexp.alternate(dfaTagged, parseFlags);
          // Compile for DFA execution so nullable repetitions do not emit
          // LOOP_ENTER/PROGRESS_CHECK instructions, which the DFA cannot track and would treat as
          // skippable. PatternSet only reports match existence without captures, so empty-stop
          // splitting is unnecessary.
          dfaProg = Compiler.compileForDfa(Compiler.prepare(combined), false, false, remainingInst);
          if (dfaProg == null) {
            throw new IllegalArgumentException("compiled pattern set too large");
          }
          if (anchor == Anchor.ANCHOR_START || anchor == Anchor.ANCHOR_BOTH) {
            dfaProg.setAnchorStart(true);
          }
          if (anchor == Anchor.ANCHOR_BOTH) {
            dfaProg.setAnchorEnd(true);
          }
          hasGraphemeSemantics = dfaProg.hasGraphemeSemantics();
          remainingInst -= dfaProg.size();
        }

        if (exactIds != null) {
          exactIndices = exactIds.toArray();
          // Enforce the shared instruction budget upfront so lazy fallback compilation cannot
          // surprise callers with a size error during match(). Reuse the simplified AST from
          // partitioning rather than running Simplifier.simplify() a second time.
          for (int i = 0; i < exactIndices.length; i++) {
            if (remainingInst <= 0) {
              throw new IllegalArgumentException("compiled pattern set too large");
            }
            int index = exactIndices[i];
            Prog exactProg =
                Compiler.compile(
                    Compiler.prepareSimplified(parsed.get(index), exactSimplified.get(i)),
                    false,
                    false,
                    remainingInst);
            if (exactProg == null) {
              throw new IllegalArgumentException("compiled pattern set too large");
            }
            hasGraphemeSemantics |= exactProg.hasGraphemeSemantics();
            remainingInst -= exactProg.size();
          }
        }
      } finally {
        parsed.clear();
      }

      if (hasGraphemeSemantics) {
        // Keep static grapheme table initialization out of the first match() call.
        GraphemeSupport.prepareTables();
      }

      // Guarded NFA compilation adds at most LOOP_ENTER/PROGRESS_CHECK overhead per nullable
      // repeat (<= 2x the unguarded DFA-compiled size plus fixed start/match overhead), so allow
      // that headroom when lazily compiling a DFA member that already fit in maxInst. Clamp to
      // Integer.MAX_VALUE / 2 so Compiler's 2 * maxInst walk budget cannot overflow int.
      int fallbackMaxInst =
          (int)
              Math.min(
                  Integer.MAX_VALUE / 2,
                  Math.max(Compiler.DEFAULT_MAX_INST, 2L * Math.max(0, maxInst) + 8L));
      return new PatternSet(
          anchor,
          dfaProg,
          exactIndices,
          size,
          List.copyOf(patterns),
          patternFlags,
          maxDfaStates,
          fallbackMaxInst);
    }
  }

  /**
   * Returns whether {@code root} contains an operator that the {@link PatternSet} DFA does not
   * execute ({@code \X} or {@code \G}). Simplified trees may share subtrees across expanded
   * repeats, so visit each node only once.
   */
  private static boolean containsExactOnlyOp(
      Regexp root, ArrayDeque<Regexp> stack, boolean simplified) {
    stack.clear();
    // Clearing a reused identity map scans its entire capacity for every subsequent member.
    // Keep that work proportional to this tree, even after a much larger member.
    Set<Regexp> visited =
        simplified && root.subs != null ? Collections.newSetFromMap(new IdentityHashMap<>()) : null;
    stack.push(root);
    while (!stack.isEmpty()) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      Regexp node = stack.pop();
      if (node.op == RegexpOp.GRAPHEME_CLUSTER || node.op == RegexpOp.PREVIOUS_MATCH_END) {
        return true;
      }
      if (node.subs != null) {
        for (int i = node.subs.size() - 1; i >= 0; i--) {
          Regexp child = node.subs.get(i);
          if (visited == null || visited.add(child)) {
            stack.push(child);
          }
        }
      }
    }
    return false;
  }

  /** Returns the parse flags for a set member compiled with the given effective match flags. */
  private static int setParseFlags(int effectiveFlags) {
    return Pattern.toParseFlags(effectiveFlags) | ParseFlags.NEVER_CAPTURE;
  }
}

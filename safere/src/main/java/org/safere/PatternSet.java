// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.util.Objects.requireNonNull;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.PatternSyntaxException;

/**
 * A compiled set of regular expression patterns that can be matched against a text simultaneously.
 *
 * <p>Unlike {@link Pattern}, which compiles and matches one pattern at a time, {@code PatternSet}
 * compiles multiple patterns into a single automaton and tests all of them in a single pass over
 * the input text. This is useful for tasks such as URL routing, lexical analysis, or content
 * filtering where the input must be checked against many patterns.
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
 * <p>This class is modeled on RE2's {@code RE2::Set}. The compiled automaton uses the DFA engine
 * for fast matching. If the DFA exhausts its state budget, the match falls back to running each
 * pattern individually through the NFA.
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
  private final Prog prog;
  private final int size;
  private final List<String> patterns;
  private final int[] flags;
  private final List<Pattern> fallbackPatterns;
  private final int maxDfaStates;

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
      int size,
      List<String> patterns,
      int[] flags,
      List<Pattern> fallbackPatterns,
      int maxDfaStates) {
    this.anchor = anchor;
    this.prog = prog;
    this.size = size;
    this.patterns = patterns;
    this.flags = flags;
    this.fallbackPatterns = fallbackPatterns;
    this.maxDfaStates = maxDfaStates;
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
    return !match(text).isEmpty();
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
    boolean anchored = (anchor != Anchor.UNANCHORED);

    if (prog.hasGraphemeClusterInstruction() || prog.hasPreviousMatchEnd()) {
      return matchFallback(text);
    }

    // Try DFA multi-match first.
    Dfa.ManyMatchResult dfaResult = getOrCreateDfa().doSearchMany(text, anchored);
    if (dfaResult != null) {
      if (!dfaResult.matched()) {
        return Collections.emptyList();
      }
      List<Integer> result = new ArrayList<>(dfaResult.matchIds().length);
      for (int id : dfaResult.matchIds()) {
        result.add(id);
      }
      return Collections.unmodifiableList(result);
    }

    // DFA bailed out — fall back to running each pattern individually through NFA.
    return matchFallback(text);
  }

  Dfa.Setup dfaSetup() {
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

  /** Returns the compiled program. Package-private for testing. */
  Prog prog() {
    return prog;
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

  /**
   * Fallback matching that runs each pattern individually through the NFA. Used when the DFA
   * exceeds its state budget.
   */
  private List<Integer> matchFallback(String text) {
    List<Integer> result = new ArrayList<>();
    for (int i = 0; i < size; i++) {
      Pattern p = fallbackPatterns.get(i);
      Matcher m = p.matcher(text);
      boolean matched =
          switch (anchor) {
            case UNANCHORED -> m.find();
            case ANCHOR_START -> m.lookingAt();
            case ANCHOR_BOTH -> m.matches();
          };
      if (matched) {
        result.add(i);
      }
    }
    return Collections.unmodifiableList(result);
  }

  /**
   * Builder for constructing a {@link PatternSet}. Patterns are added one at a time, then the set
   * is compiled into a single automaton.
   *
   * <p>Once {@link #compile()} is called, no more patterns can be added.
   */
  public static final class Builder {
    private final Anchor anchor;
    private final List<String> patterns = new ArrayList<>();
    private final IntArrayList flags = new IntArrayList();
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
      // Validate the pattern by parsing it.
      Parser.parse(pattern, setParseFlags(effectiveFlags));

      int index = patterns.size();
      patterns.add(pattern);
      this.flags.add(effectiveFlags);
      return index;
    }

    /**
     * Compiles all added patterns into a single automaton.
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
     * @param maxInst maximum number of compiled instructions allowed for the combined automaton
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

      List<Regexp> tagged = new ArrayList<>(size);
      List<Pattern> fallbackPatterns = new ArrayList<>(size);
      for (int i = 0; i < size; i++) {
        String pattern = patterns.get(i);
        // Each pattern's flags are recorded on its own AST nodes, so patterns with different flags
        // can share one combined program.
        Regexp re = Parser.parse(pattern, setParseFlags(patternFlags[i]));
        fallbackPatterns.add(Pattern.compile(pattern, patternFlags[i]));
        Regexp haveMatch = Regexp.haveMatch(i, parseFlags);
        tagged.add(Regexp.concat(List.of(re, haveMatch), parseFlags));
      }

      Regexp combined;
      if (size == 1) {
        combined = tagged.getFirst();
      } else {
        combined = Regexp.alternate(tagged, parseFlags);
      }

      // Compile for DFA execution so nullable repetitions do not emit LOOP_ENTER/PROGRESS_CHECK
      // instructions, which the DFA cannot track and would treat as skippable. PatternSet only
      // reports match existence without captures, so empty-stop splitting is unnecessary.
      Prog prog = Compiler.compileForDfa(Compiler.prepare(combined), false, false, maxInst);
      if (prog == null) {
        throw new IllegalArgumentException("compiled pattern set too large");
      }

      if (anchor == Anchor.ANCHOR_START || anchor == Anchor.ANCHOR_BOTH) {
        prog.setAnchorStart(true);
      }
      if (anchor == Anchor.ANCHOR_BOTH) {
        prog.setAnchorEnd(true);
      }

      return new PatternSet(
          anchor,
          prog,
          size,
          List.copyOf(patterns),
          patternFlags,
          List.copyOf(fallbackPatterns),
          maxDfaStates);
    }
  }

  /** Returns the parse flags for a set member compiled with the given effective match flags. */
  private static int setParseFlags(int effectiveFlags) {
    return Pattern.toParseFlags(effectiveFlags) | ParseFlags.NEVER_CAPTURE;
  }
}

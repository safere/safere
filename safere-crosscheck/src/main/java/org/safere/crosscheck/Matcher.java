// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import java.util.Iterator;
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
 * A crosscheck wrapper that delegates every matcher operation to both SafeRE and {@code
 * java.util.regex}, comparing results and throwing {@link CrosscheckException} on divergence.
 *
 * <p>This class has the same API as {@link org.safere.Matcher} and {@link java.util.regex.Matcher},
 * so switching to crosscheck mode requires only changing the import. Every method call is recorded
 * by a {@link TraceRecorder}; the trace is included in any {@link CrosscheckException} and can be
 * retrieved via {@link #getTrace()}.
 *
 * <p>Like {@link java.util.regex.Matcher}, this class is not thread-safe.
 */
public final class Matcher implements MatchResult {

  private Pattern crosscheckPattern;
  private final org.safere.Matcher safereMatcher;
  private final OracleMatcher oracleMatcher;
  private final TraceRecorder trace = new TraceRecorder();
  private CharSequence utf8ShadowInput;
  private Utf8Shadow utf8Shadow;

  Matcher(Pattern pattern, CharSequence input) {
    this.crosscheckPattern = pattern;
    this.safereMatcher = pattern.saferePattern().matcher(input);
    this.oracleMatcher = pattern.oraclePattern().matcher(input);
    resetUtf8Shadow(input);
  }

  // ---------------------------------------------------------------------------
  // Matching
  // ---------------------------------------------------------------------------

  /** Attempts to match the entire input against the pattern. */
  public boolean matches() {
    disableUtf8Shadow();
    boolean sr = safereMatcher.matches();
    boolean jr = oracleMatcher.matches();
    checkBoolean("matches", "", sr, jr);
    return sr;
  }

  /** Attempts to match the input, starting at the beginning, against the pattern. */
  public boolean lookingAt() {
    disableUtf8Shadow();
    boolean sr = safereMatcher.lookingAt();
    boolean jr = oracleMatcher.lookingAt();
    checkBoolean("lookingAt", "", sr, jr);
    return sr;
  }

  /** Finds the next subsequence that matches the pattern. */
  public boolean find() {
    boolean sr = safereMatcher.find();
    boolean jr = oracleMatcher.find();
    Boolean ur = utf8Shadow == null ? null : utf8Shadow.find();
    checkBoolean("find", "", sr, jr);
    if (ur != null && sr && !utf8ShadowCanRepresentMatch()) {
      disableUtf8Shadow();
      ur = null;
    }
    if (ur != null) {
      checkUtf8Equal("find", "", sr, ur);
    }
    if (sr && jr) {
      checkMatchState("find");
      checkUtf8MatchState("find");
    }
    return sr;
  }

  /** Resets and finds starting at the given index. */
  public boolean find(int start) {
    disableUtf8Shadow();
    boolean sr = safereMatcher.find(start);
    boolean jr = oracleMatcher.find(start);
    checkBoolean("find", String.valueOf(start), sr, jr);
    if (sr && jr) {
      checkMatchState("find(" + start + ")");
    }
    return sr;
  }

  // ---------------------------------------------------------------------------
  // Groups
  // ---------------------------------------------------------------------------

  /** Returns the number of capturing groups. */
  @Override
  public int groupCount() {
    int sr = safereMatcher.groupCount();
    int jr = oracleMatcher.groupCount();
    checkEqual("groupCount", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("groupCount", "", sr, utf8Shadow.groupCount());
    }
    return sr;
  }

  /** Returns the input subsequence matched by the previous match (group 0). */
  @Override
  public String group() {
    String sr = safereMatcher.group();
    String jr = oracleMatcher.group();
    checkEqual("group", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("group", "", sr, utf8Shadow.group(0));
    }
    return sr;
  }

  /** Returns the input subsequence captured by the given group. */
  @Override
  public String group(int group) {
    String sr = safereMatcher.group(group);
    String jr = oracleMatcher.group(group);
    checkEqual("group", String.valueOf(group), sr, jr);
    if (utf8ShadowCovers(group)) {
      checkUtf8Equal("group", String.valueOf(group), sr, utf8Shadow.group(group));
    }
    return sr;
  }

  /** Returns the input subsequence captured by the given named group. */
  @Override
  public String group(String name) {
    String sr = safereMatcher.group(name);
    String jr = oracleMatcher.group(name);
    checkEqual("group", quote(name), sr, jr);
    if (utf8ShadowCovers(crosscheckPattern.namedGroups().get(name))) {
      checkUtf8Equal(
          "group", quote(name), sr, utf8Shadow.group(crosscheckPattern.namedGroups().get(name)));
    }
    return sr;
  }

  /** Returns the start index of the previous match (group 0). */
  @Override
  public int start() {
    int sr = safereMatcher.start();
    int jr = oracleMatcher.start();
    checkEqual("start", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("start", "", sr, utf8Shadow.start(0));
    }
    return sr;
  }

  /** Returns the start index of the given group. */
  @Override
  public int start(int group) {
    int sr = safereMatcher.start(group);
    int jr = oracleMatcher.start(group);
    checkEqual("start", String.valueOf(group), sr, jr);
    if (utf8ShadowCovers(group)) {
      checkUtf8Equal("start", String.valueOf(group), sr, utf8Shadow.start(group));
    }
    return sr;
  }

  /** Returns the start index of the given named group. */
  @Override
  public int start(String name) {
    int sr = safereMatcher.start(name);
    int jr = oracleMatcher.start(name);
    checkEqual("start", quote(name), sr, jr);
    if (utf8ShadowCovers(crosscheckPattern.namedGroups().get(name))) {
      checkUtf8Equal(
          "start", quote(name), sr, utf8Shadow.start(crosscheckPattern.namedGroups().get(name)));
    }
    return sr;
  }

  /** Returns the end index (exclusive) of the previous match (group 0). */
  @Override
  public int end() {
    int sr = safereMatcher.end();
    int jr = oracleMatcher.end();
    checkEqual("end", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("end", "", sr, utf8Shadow.end(0));
    }
    return sr;
  }

  /** Returns the end index (exclusive) of the given group. */
  @Override
  public int end(int group) {
    int sr = safereMatcher.end(group);
    int jr = oracleMatcher.end(group);
    checkEqual("end", String.valueOf(group), sr, jr);
    if (utf8ShadowCovers(group)) {
      checkUtf8Equal("end", String.valueOf(group), sr, utf8Shadow.end(group));
    }
    return sr;
  }

  /** Returns the end index (exclusive) of the given named group. */
  @Override
  public int end(String name) {
    int sr = safereMatcher.end(name);
    int jr = oracleMatcher.end(name);
    checkEqual("end", quote(name), sr, jr);
    if (utf8ShadowCovers(crosscheckPattern.namedGroups().get(name))) {
      checkUtf8Equal(
          "end", quote(name), sr, utf8Shadow.end(crosscheckPattern.namedGroups().get(name)));
    }
    return sr;
  }

  /** Returns whether this matcher has a match. */
  @Override
  public boolean hasMatch() {
    boolean sr = safereMatcher.hasMatch();
    boolean jr = oracleMatcher.hasMatch();
    checkBoolean("hasMatch", "", sr, jr);
    return sr;
  }

  // ---------------------------------------------------------------------------
  // Replacement
  // ---------------------------------------------------------------------------

  /** Replaces the first match with the given replacement string. */
  public String replaceFirst(String replacement) {
    String sr = safereMatcher.replaceFirst(replacement);
    String jr = oracleMatcher.replaceFirst(replacement);
    checkEqual("replaceFirst", quote(replacement), sr, jr);
    if (utf8Shadow != null) {
      if (utf8Shadow.canEncode(replacement)) {
        checkUtf8Equal(
            "replaceFirst", quote(replacement), sr, utf8Shadow.replaceFirst(replacement));
      }
      disableUtf8Shadow();
    }
    return sr;
  }

  /** Replaces all matches with the given replacement string. */
  public String replaceAll(String replacement) {
    String sr = safereMatcher.replaceAll(replacement);
    String jr = oracleMatcher.replaceAll(replacement);
    checkEqual("replaceAll", quote(replacement), sr, jr);
    if (utf8Shadow != null) {
      if (utf8Shadow.canEncode(replacement)) {
        checkUtf8Equal("replaceAll", quote(replacement), sr, utf8Shadow.replaceAll(replacement));
      }
      disableUtf8Shadow();
    }
    return sr;
  }

  /** Replaces the first match with a replacement computed from the match result. */
  public String replaceFirst(Function<MatchResult, String> replacer) {
    disableUtf8Shadow();
    String sr = safereMatcher.replaceFirst(replacer);
    String jr = oracleMatcher.replaceFirst(replacer);
    checkEqual("replaceFirst", "<function>", sr, jr);
    return sr;
  }

  /** Replaces all matches with replacements computed from match results. */
  public String replaceAll(Function<MatchResult, String> replacer) {
    disableUtf8Shadow();
    String sr = safereMatcher.replaceAll(replacer);
    String jr = oracleMatcher.replaceAll(replacer);
    checkEqual("replaceAll", "<function>", sr, jr);
    return sr;
  }

  /**
   * Implements a non-terminal append-and-replace step, applying to both engines and comparing the
   * appended fragment.
   *
   * <p>Note: the caller's {@code StringBuilder} receives SafeRE's output.
   */
  public Matcher appendReplacement(StringBuilder sb, String replacement) {
    StringBuilder safeSb = new StringBuilder();
    StringBuilder jdkSb = new StringBuilder();
    safereMatcher.appendReplacement(safeSb, replacement);
    oracleMatcher.appendReplacement(jdkSb, replacement);
    String sr = safeSb.toString();
    String jr = jdkSb.toString();
    checkEqual("appendReplacement", quote(replacement), sr, jr);
    if (utf8Shadow != null) {
      if (utf8Shadow.canEncode(replacement)) {
        checkUtf8Equal(
            "appendReplacement", quote(replacement), sr, utf8Shadow.appendReplacement(replacement));
      } else {
        disableUtf8Shadow();
      }
    }
    sb.append(sr);
    return this;
  }

  /**
   * Implements a terminal append step. Compares the tail fragment from both engines.
   *
   * @throws CrosscheckException if the appended tail fragments differ
   */
  public StringBuilder appendTail(StringBuilder sb) {
    StringBuilder safeSb = new StringBuilder();
    StringBuilder jdkSb = new StringBuilder();
    safereMatcher.appendTail(safeSb);
    oracleMatcher.appendTail(jdkSb);
    String sr = safeSb.toString();
    String jr = jdkSb.toString();
    checkEqual("appendTail", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("appendTail", "", sr, utf8Shadow.appendTail());
    }
    sb.append(sr);
    return sb;
  }

  /** Implements a non-terminal append-and-replace step using {@link StringBuffer}. */
  public Matcher appendReplacement(StringBuffer sb, String replacement) {
    StringBuffer safeSbuf = new StringBuffer();
    StringBuffer jdkSbuf = new StringBuffer();
    safereMatcher.appendReplacement(safeSbuf, replacement);
    oracleMatcher.appendReplacement(jdkSbuf, replacement);
    String sr = safeSbuf.toString();
    String jr = jdkSbuf.toString();
    checkEqual("appendReplacement", quote(replacement), sr, jr);
    if (utf8Shadow != null) {
      if (utf8Shadow.canEncode(replacement)) {
        checkUtf8Equal(
            "appendReplacement", quote(replacement), sr, utf8Shadow.appendReplacement(replacement));
      } else {
        disableUtf8Shadow();
      }
    }
    sb.append(sr);
    return this;
  }

  /** Implements a terminal append step using {@link StringBuffer}. */
  public StringBuffer appendTail(StringBuffer sb) {
    StringBuffer safeSbuf = new StringBuffer();
    StringBuffer jdkSbuf = new StringBuffer();
    safereMatcher.appendTail(safeSbuf);
    oracleMatcher.appendTail(jdkSbuf);
    String sr = safeSbuf.toString();
    String jr = jdkSbuf.toString();
    checkEqual("appendTail", "", sr, jr);
    if (utf8Shadow != null) {
      checkUtf8Equal("appendTail", "", sr, utf8Shadow.appendTail());
    }
    sb.append(sr);
    return sb;
  }

  /** Returns a literal replacement string. */
  public static String quoteReplacement(String s) {
    return java.util.regex.Matcher.quoteReplacement(s);
  }

  // ---------------------------------------------------------------------------
  // State management
  // ---------------------------------------------------------------------------

  /** Resets this matcher. */
  public Matcher reset() {
    safereMatcher.reset();
    oracleMatcher.reset();
    resetUtf8Shadow(utf8ShadowInput);
    trace.recordMatch("reset", "", "void");
    return this;
  }

  /** Resets this matcher with a new input. */
  public Matcher reset(CharSequence input) {
    safereMatcher.reset(input);
    oracleMatcher.reset(input);
    resetUtf8Shadow(input);
    trace.recordMatch("reset", quote(input), "void");
    return this;
  }

  /** Sets the region of the input for matching. */
  public Matcher region(int start, int end) {
    disableUtf8Shadow();
    safereMatcher.region(start, end);
    oracleMatcher.region(start, end);
    trace.recordMatch("region", start + ", " + end, "void");
    return this;
  }

  /** Returns the start of the matching region. */
  public int regionStart() {
    int sr = safereMatcher.regionStart();
    int jr = oracleMatcher.regionStart();
    checkEqual("regionStart", "", sr, jr);
    return sr;
  }

  /** Returns the end of the matching region. */
  public int regionEnd() {
    int sr = safereMatcher.regionEnd();
    int jr = oracleMatcher.regionEnd();
    checkEqual("regionEnd", "", sr, jr);
    return sr;
  }

  /** Returns whether this matcher uses transparent bounds. */
  public boolean hasTransparentBounds() {
    boolean sr = safereMatcher.hasTransparentBounds();
    boolean jr = oracleMatcher.hasTransparentBounds();
    checkBoolean("hasTransparentBounds", "", sr, jr);
    return sr;
  }

  /** Sets whether this matcher uses transparent bounds. */
  public Matcher useTransparentBounds(boolean b) {
    disableUtf8Shadow();
    safereMatcher.useTransparentBounds(b);
    oracleMatcher.useTransparentBounds(b);
    trace.recordMatch("useTransparentBounds", String.valueOf(b), "void");
    return this;
  }

  /** Returns whether this matcher uses anchoring bounds. */
  public boolean hasAnchoringBounds() {
    boolean sr = safereMatcher.hasAnchoringBounds();
    boolean jr = oracleMatcher.hasAnchoringBounds();
    checkBoolean("hasAnchoringBounds", "", sr, jr);
    return sr;
  }

  /** Sets whether this matcher uses anchoring bounds. */
  public Matcher useAnchoringBounds(boolean b) {
    disableUtf8Shadow();
    safereMatcher.useAnchoringBounds(b);
    oracleMatcher.useAnchoringBounds(b);
    trace.recordMatch("useAnchoringBounds", String.valueOf(b), "void");
    return this;
  }

  /** Returns the crosscheck pattern associated with this matcher. */
  public Pattern pattern() {
    return crosscheckPattern;
  }

  /** Changes the pattern used by this matcher. */
  public Matcher usePattern(Pattern newPattern) {
    if (newPattern == null) {
      throw new IllegalArgumentException("Pattern must not be null");
    }
    safereMatcher.usePattern(newPattern.saferePattern());
    oracleMatcher.usePattern(newPattern.oraclePattern());
    disableUtf8Shadow();
    crosscheckPattern = newPattern;
    trace.recordMatch("usePattern", newPattern.pattern(), "void");
    return this;
  }

  /** Returns the named groups from the pattern. */
  @Override
  public Map<String, Integer> namedGroups() {
    return crosscheckPattern.namedGroups();
  }

  /** Returns a snapshot of the current match result. */
  public MatchResult toMatchResult() {
    MatchResult snapshot = safereMatcher.toMatchResult();
    if (Oracle.selected() == Oracle.SAFERE_NFA) {
      MatchResult expected = oracleMatcher.toMatchResult();
      checkEqual("toMatchResult.hasMatch", "", snapshot.hasMatch(), expected.hasMatch());
      if (snapshot.hasMatch()) {
        checkMatchResult("toMatchResult", snapshot, expected);
      }
    }
    return snapshot;
  }

  /** Returns a stream of match-result snapshots. */
  public Stream<MatchResult> results() {
    disableUtf8Shadow();
    Stream<MatchResult> safereResults = safereMatcher.results();
    Stream<MatchResult> jdkResults = oracleMatcher.results();
    Iterator<MatchResult> safereIterator = safereResults.iterator();
    Iterator<MatchResult> jdkIterator = jdkResults.iterator();
    Spliterator<MatchResult> spliterator =
        new Spliterators.AbstractSpliterator<>(
            Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL) {
          @Override
          public boolean tryAdvance(Consumer<? super MatchResult> action) {
            boolean srHasNext = safereIterator.hasNext();
            boolean jrHasNext = jdkIterator.hasNext();
            checkBoolean("results.hasNext", "", srHasNext, jrHasNext);
            if (!srHasNext) {
              return false;
            }

            MatchResult sr = safereIterator.next();
            MatchResult jr = jdkIterator.next();
            checkMatchResult("results.next", sr, jr);
            action.accept(sr);
            return true;
          }
        };
    return StreamSupport.stream(spliterator, false)
        .onClose(safereResults::close)
        .onClose(jdkResults::close);
  }

  // ---------------------------------------------------------------------------
  // Trace access
  // ---------------------------------------------------------------------------

  /** Returns the trace recorder for this matcher. */
  public TraceRecorder getTrace() {
    return trace;
  }

  // ---------------------------------------------------------------------------
  // Internal helpers
  // ---------------------------------------------------------------------------

  /**
   * After a successful find/matches/lookingAt on both engines, verify that the match positions and
   * groups agree.
   */
  private void checkMatchState(String context) {
    int srStart = safereMatcher.start();
    int jrStart = oracleMatcher.start();
    if (srStart != jrStart) {
      trace.recordDivergence(context + ".start", "", srStart, jrStart);
      throwDivergence(context + " → start()", "", srStart, jrStart);
    }

    int srEnd = safereMatcher.end();
    int jrEnd = oracleMatcher.end();
    if (srEnd != jrEnd) {
      trace.recordDivergence(context + ".end", "", srEnd, jrEnd);
      throwDivergence(context + " → end()", "", srEnd, jrEnd);
    }

    int srGroupCount = safereMatcher.groupCount();
    int jrGroupCount = oracleMatcher.groupCount();
    if (srGroupCount != jrGroupCount) {
      trace.recordDivergence(context + ".groupCount", "", srGroupCount, jrGroupCount);
      throwDivergence(context + " → groupCount()", "", srGroupCount, jrGroupCount);
    }

    // The SafeRE NFA oracle leaves inner captures to the caller's own group accessors, so that
    // eager comparisons never mark captures as observed on the pattern under test. That keeps the
    // deferred-capture routing that SafeRE uses for unobserved patterns under test.
    int eagerGroups = Oracle.selected() == Oracle.JDK ? srGroupCount : 0;
    for (int i = 1; i <= eagerGroups; i++) {
      String srGroup = safereMatcher.group(i);
      String jrGroup = oracleMatcher.group(i);
      if (!Objects.equals(srGroup, jrGroup)) {
        trace.recordDivergence(context + ".group", String.valueOf(i), srGroup, jrGroup);
        throwDivergence(context + " → group(" + i + ")", "", srGroup, jrGroup);
      }
    }

    trace.recordMatch(context, "", "start=" + srStart + ", end=" + srEnd);
  }

  private void checkUtf8MatchState(String context) {
    if (utf8Shadow == null) {
      return;
    }
    int groupCount = safereMatcher.groupCount();
    checkUtf8Equal(context + " → groupCount()", "", groupCount, utf8Shadow.groupCount());
    // See checkMatchState.
    int eagerGroups = Oracle.selected() == Oracle.JDK ? groupCount : 0;
    for (int group = 0; group <= eagerGroups; group++) {
      checkUtf8Equal(
          context + " → start(" + group + ")",
          "",
          safereMatcher.start(group),
          utf8Shadow.start(group));
      checkUtf8Equal(
          context + " → end(" + group + ")", "", safereMatcher.end(group), utf8Shadow.end(group));
      checkUtf8Equal(
          context + " → group(" + group + ")",
          "",
          safereMatcher.group(group),
          utf8Shadow.group(group));
    }
  }

  private void checkUtf8Equal(String method, String args, Object stringResult, Object utf8Result) {
    if (!Objects.equals(stringResult, utf8Result)) {
      String traceMethod = method + " [SafeRE String vs SafeRE UTF-8]";
      trace.recordDivergence(traceMethod, args, stringResult, utf8Result);
      throw CrosscheckException.comparison(
          method,
          args,
          "SafeRE String",
          Objects.toString(stringResult),
          "SafeRE UTF-8",
          Objects.toString(utf8Result),
          trace.format());
    }
  }

  private void resetUtf8Shadow(CharSequence input) {
    utf8ShadowInput = input;
    utf8Shadow = Utf8Shadow.create(crosscheckPattern, input);
  }

  /**
   * Returns whether the UTF-8 shadow can represent the current match. The SafeRE NFA oracle only
   * checks group 0 here, so that inner captures stay unobserved; see {@link #utf8ShadowCovers}.
   */
  private boolean utf8ShadowCanRepresentMatch() {
    int groups = Oracle.selected() == Oracle.JDK ? safereMatcher.groupCount() : 0;
    for (int group = 0; group <= groups; group++) {
      if (!utf8Shadow.canRepresent(safereMatcher.start(group), safereMatcher.end(group))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns whether the UTF-8 shadow should compare the given group, disabling the shadow if it
   * can't represent the group's bounds (which the NFA oracle mode doesn't check eagerly).
   */
  private boolean utf8ShadowCovers(int group) {
    if (utf8Shadow == null) {
      return false;
    }
    if (!utf8Shadow.canRepresent(safereMatcher.start(group), safereMatcher.end(group))) {
      disableUtf8Shadow();
      return false;
    }
    return true;
  }

  private void disableUtf8Shadow() {
    utf8Shadow = null;
  }

  boolean utf8ShadowActive() {
    return utf8Shadow != null;
  }

  /** Returns a string representation of this matcher's state. */
  @Override
  public String toString() {
    return safereMatcher.toString();
  }

  private void checkBoolean(String method, String args, boolean sr, boolean jr) {
    if (sr != jr) {
      trace.recordDivergence(method, args, sr, jr);
      throwDivergence(method, args, sr, jr);
    }
    trace.recordMatch(method, args, sr);
  }

  private void checkEqual(String method, String args, Object sr, Object jr) {
    if (!Objects.equals(sr, jr)) {
      trace.recordDivergence(method, args, sr, jr);
      throwDivergence(method, args, sr, jr);
    }
    trace.recordMatch(method, args, sr);
  }

  private void checkMatchResult(String context, MatchResult sr, MatchResult jr) {
    checkEqual(context + ".start", "", sr.start(), jr.start());
    checkEqual(context + ".end", "", sr.end(), jr.end());
    int srGroupCount = sr.groupCount();
    int jrGroupCount = jr.groupCount();
    checkEqual(context + ".groupCount", "", srGroupCount, jrGroupCount);
    for (int i = 0; i <= srGroupCount; i++) {
      checkEqual(context + ".group", String.valueOf(i), sr.group(i), jr.group(i));
      checkEqual(context + ".start", String.valueOf(i), sr.start(i), jr.start(i));
      checkEqual(context + ".end", String.valueOf(i), sr.end(i), jr.end(i));
    }
    Map<String, Integer> srNamedGroups = sr.namedGroups();
    Map<String, Integer> jrNamedGroups = jr.namedGroups();
    checkEqual(context + ".namedGroups", "", srNamedGroups, jrNamedGroups);
    for (String name : srNamedGroups.keySet()) {
      checkEqual(context + ".group", quote(name), sr.group(name), jr.group(name));
      checkEqual(context + ".start", quote(name), sr.start(name), jr.start(name));
      checkEqual(context + ".end", quote(name), sr.end(name), jr.end(name));
    }
  }

  private void throwDivergence(String method, String args, Object sr, Object jr) {
    throw CrosscheckException.oracleDivergence(
        method, args, Objects.toString(sr), Objects.toString(jr), trace.format());
  }

  private static String quote(CharSequence s) {
    return "\"" + s + "\"";
  }
}

// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Objects;

/** Crosscheck matcher over UTF-8 input with relative byte coordinates. */
public final class Utf8Matcher {
  private static final String ORACLE = Oracle.selected().label();

  private final Pattern pattern;
  private final Utf8Input input;
  private final org.safere.Utf8Matcher delegate;
  private final TraceRecorder trace = new TraceRecorder();
  private Oracles oracles;
  private boolean tailAppended;

  Utf8Matcher(Pattern pattern, Utf8Input input) {
    this.pattern = requireNonNull(pattern, "pattern");
    this.input = requireNonNull(input, "input");
    delegate = pattern.saferePattern().matcher(input.delegate());
    if (input.validated()) {
      oracles = Oracles.create(pattern, input.decoded());
    }
  }

  /** Attempts to match the entire input. */
  public boolean matches() {
    boolean actual = delegate.matches();
    if (oracles == null) {
      return actual;
    }
    boolean stringResult = oracles.safereString().matches();
    boolean jdkResult = oracles.jdk().matches();
    compare("matches", "", "SafeRE UTF-8", actual, "SafeRE String", stringResult);
    compare("matches", "", "SafeRE String", stringResult, ORACLE, jdkResult);
    if (actual) {
      checkMatchState("matches");
    }
    trace.recordMatch("matches", "", actual);
    return actual;
  }

  /** Attempts to match a prefix of the input. */
  public boolean lookingAt() {
    boolean actual = delegate.lookingAt();
    if (oracles == null) {
      return actual;
    }
    boolean stringResult = oracles.safereString().lookingAt();
    boolean jdkResult = oracles.jdk().lookingAt();
    compare("lookingAt", "", "SafeRE UTF-8", actual, "SafeRE String", stringResult);
    compare("lookingAt", "", "SafeRE String", stringResult, ORACLE, jdkResult);
    if (actual) {
      checkMatchState("lookingAt");
    }
    trace.recordMatch("lookingAt", "", actual);
    return actual;
  }

  /** Attempts to find the next matching subsequence. */
  public boolean find() {
    boolean actual = delegate.find();
    if (oracles == null) {
      return actual;
    }
    boolean stringResult = oracles.safereString().find();
    boolean jdkResult = oracles.jdk().find();
    compare("find", "", "SafeRE UTF-8", actual, "SafeRE String", stringResult);
    compare("find", "", "SafeRE String", stringResult, ORACLE, jdkResult);
    if (actual) {
      checkMatchState("find");
    }
    trace.recordMatch("find", "", actual);
    return actual;
  }

  /** Resets this matcher to the whole retained input. */
  public Utf8Matcher reset() {
    delegate.reset();
    tailAppended = false;
    if (oracles != null) {
      oracles.safereString().reset();
      oracles.jdk().reset();
      trace.recordMatch("reset", "", "this");
    }
    return this;
  }

  /** Sets the byte-offset range searched by this matcher. */
  public Utf8Matcher region(int start, int end) {
    delegate.region(start, end);
    tailAppended = false;
    if (oracles != null) {
      int utf16Start = oracles.coordinates().toUtf16(start);
      int utf16End = oracles.coordinates().toUtf16(end);
      oracles.safereString().region(utf16Start, utf16End);
      oracles.jdk().region(utf16Start, utf16End);
      trace.recordMatch("region", start + ", " + end, "this");
    }
    return this;
  }

  /** Returns the current region's relative byte start. */
  public int regionStart() {
    return observeRegionBoundary("regionStart", true);
  }

  /** Returns the current region's relative byte end. */
  public int regionEnd() {
    return observeRegionBoundary("regionEnd", false);
  }

  /** Returns the previous full match's relative byte start. */
  public int start() {
    return observeBoundary("start", "", 0, true);
  }

  /** Returns a numbered group's relative byte start. */
  public int start(int group) {
    return observeBoundary("start", String.valueOf(group), group, true);
  }

  /** Returns the previous full match's relative byte end. */
  public int end() {
    return observeBoundary("end", "", 0, false);
  }

  /** Returns a numbered group's relative byte end. */
  public int end(int group) {
    return observeBoundary("end", String.valueOf(group), group, false);
  }

  /** Returns the pattern's capturing-group count. */
  public int groupCount() {
    int actual = delegate.groupCount();
    if (oracles != null) {
      int stringResult = oracles.safereString().groupCount();
      int jdkResult = oracles.jdk().groupCount();
      compare("groupCount", "", "SafeRE UTF-8", actual, "SafeRE String", stringResult);
      compare("groupCount", "", "SafeRE String", stringResult, ORACLE, jdkResult);
      trace.recordMatch("groupCount", "", actual);
    }
    return actual;
  }

  /** Appends the whole input with every matching subsequence replaced. */
  public void replaceAll(Utf8Sink sink, Utf8Input replacement) {
    replace(sink, replacement, true);
  }

  /** Appends the whole input with only the first matching subsequence replaced. */
  public void replaceFirst(Utf8Sink sink, Utf8Input replacement) {
    replace(sink, replacement, false);
  }

  private void replace(Utf8Sink sink, Utf8Input replacement, boolean all) {
    requireNonNull(sink, "sink");
    requireNonNull(replacement, "replacement");
    ByteArrayOutputStream actualOutput = new ByteArrayOutputStream();
    Utf8Sink recordingSink =
        (bytes, offset, length) -> {
          actualOutput.write(bytes, offset, length);
          sink.append(bytes, offset, length);
        };
    // Callbacks may observe the delegate's current match before the String oracles catch up.
    // Leave the oracles disabled on failure: they cannot reproduce a sink's partial output state.
    Oracles savedOracles = oracles;
    oracles = null;
    if (all) {
      delegate.replaceAll(recordingSink, replacement.delegate());
    } else {
      delegate.replaceFirst(recordingSink, replacement.delegate());
    }
    oracles = savedOracles;
    tailAppended = true;
    if (oracles == null) {
      return;
    }
    if (!replacement.validated()) {
      oracles = null;
      return;
    }

    String decodedReplacement = replacement.decoded();
    String stringResult = replaceScalarAligned(oracles.safereString(), decodedReplacement, all);
    String jdkResult = replaceScalarAligned(oracles.jdk(), decodedReplacement, all);
    String actual = actualOutput.toString(UTF_8);
    String method = all ? "replaceAll" : "replaceFirst";
    compare(
        method, quote(decodedReplacement), "SafeRE UTF-8", actual, "SafeRE String", stringResult);
    compare(method, quote(decodedReplacement), "SafeRE String", stringResult, ORACLE, jdkResult);
    trace.recordMatch(method, quote(decodedReplacement), actual);
  }

  private static String replaceScalarAligned(
      ScalarMatcher matcher, String replacement, boolean all) {
    matcher.reset();
    StringBuilder output = new StringBuilder();
    if (matcher.find()) {
      do {
        matcher.appendReplacement(output, replacement);
      } while (all && matcher.find());
    }
    matcher.appendTail(output);
    return output.toString();
  }

  /** Appends the unmatched prefix and expanded replacement for the current match. */
  public Utf8Matcher appendReplacement(Utf8Sink sink, Utf8Input replacement) {
    requireNonNull(sink, "sink");
    requireNonNull(replacement, "replacement");
    ByteArrayOutputStream actualOutput = new ByteArrayOutputStream();
    delegate.appendReplacement(
        (bytes, offset, length) -> {
          actualOutput.write(bytes, offset, length);
          sink.append(bytes, offset, length);
        },
        replacement.delegate());
    tailAppended = false;
    if (oracles == null) {
      return this;
    }
    if (!replacement.validated()) {
      oracles = null;
      return this;
    }

    StringBuilder stringOutput = new StringBuilder();
    StringBuilder jdkOutput = new StringBuilder();
    String decodedReplacement = replacement.decoded();
    oracles.safereString().appendReplacement(stringOutput, decodedReplacement);
    oracles.jdk().appendReplacement(jdkOutput, decodedReplacement);
    String actual = actualOutput.toString(UTF_8);
    compare(
        "appendReplacement",
        quote(decodedReplacement),
        "SafeRE UTF-8",
        actual,
        "SafeRE String",
        stringOutput);
    compare(
        "appendReplacement",
        quote(decodedReplacement),
        "SafeRE String",
        stringOutput,
        ORACLE,
        jdkOutput);
    trace.recordMatch("appendReplacement", quote(decodedReplacement), actual);
    return this;
  }

  /** Appends the subject tail following the last replacement. */
  public void appendTail(Utf8Sink sink) {
    requireNonNull(sink, "sink");
    ByteArrayOutputStream actualOutput = new ByteArrayOutputStream();
    delegate.appendTail((bytes, offset, length) -> {
      actualOutput.write(bytes, offset, length);
      sink.append(bytes, offset, length);
    });
    if (oracles == null) {
      return;
    }
    StringBuilder stringOutput = new StringBuilder();
    StringBuilder jdkOutput = new StringBuilder();
    // Unlike the String API, UTF-8 appendTail consumes the append position.
    if (!tailAppended) {
      oracles.safereString().appendTail(stringOutput);
      oracles.jdk().appendTail(jdkOutput);
    }
    tailAppended = true;
    String actual = actualOutput.toString(UTF_8);
    compare("appendTail", "", "SafeRE UTF-8", actual, "SafeRE String", stringOutput);
    compare("appendTail", "", "SafeRE String", stringOutput, ORACLE, jdkOutput);
    trace.recordMatch("appendTail", "", actual);
  }

  static void crosscheckFind(Pattern pattern, Utf8Input input, boolean actual) {
    if (!input.validated()) {
      return;
    }
    Oracles oracles = Oracles.create(pattern, input.decoded());
    Utf8Coordinates coordinates = oracles.coordinates();
    boolean stringResult = oracles.safereString().find();
    boolean jdkResult = oracles.jdk().find();
    if (actual != stringResult) {
      throw directDivergence(
          pattern,
          input,
          coordinates,
          "Pattern.find",
          "SafeRE UTF-8",
          actual,
          "SafeRE String",
          stringResult);
    }
    if (stringResult != jdkResult) {
      throw directDivergence(
          pattern,
          input,
          coordinates,
          "Pattern.find",
          "SafeRE String",
          stringResult,
          ORACLE,
          jdkResult);
    }
  }

  private int observeRegionBoundary(String method, boolean start) {
    int actual = start ? delegate.regionStart() : delegate.regionEnd();
    if (oracles == null) {
      return actual;
    }
    int stringResult =
        start ? oracles.safereString().regionStart() : oracles.safereString().regionEnd();
    int jdkResult = start ? oracles.jdk().regionStart() : oracles.jdk().regionEnd();
    compare(method, "", "SafeRE String", stringResult, ORACLE, jdkResult);
    compareOracleBoundary(method, "", actual, "SafeRE String", stringResult);
    compareOracleBoundary(method, "", actual, ORACLE, jdkResult);
    trace.recordMatch(method, "", actual);
    return actual;
  }

  private int observeBoundary(String method, String args, int group, boolean start) {
    if (oracles == null) {
      return start ? delegate.start(group) : delegate.end(group);
    }
    Observation actual = observe(() -> start ? delegate.start(group) : delegate.end(group));
    Observation stringResult =
        observe(
            () -> start ? oracles.safereString().start(group) : oracles.safereString().end(group));
    Observation jdkResult =
        observe(() -> start ? oracles.jdk().start(group) : oracles.jdk().end(group));
    compareObservations(method, args, "SafeRE UTF-8", actual, "SafeRE String", stringResult);
    compareObservations(method, args, "SafeRE String", stringResult, ORACLE, jdkResult);
    if (actual.failure() != null) {
      throw actual.failure();
    }

    int actualOffset = actual.value();
    if (actualOffset >= 0) {
      oracles.coordinates().toUtf16(actualOffset);
    }
    compareOracleBoundary(method, args, actualOffset, "SafeRE String", stringResult.value());
    compareOracleBoundary(method, args, actualOffset, ORACLE, jdkResult.value());
    trace.recordMatch(method, args, actualOffset);
    return actualOffset;
  }

  private void checkMatchState(String context) {
    int actualGroupCount = delegate.groupCount();
    compare(
        context + " -> groupCount",
        "",
        "SafeRE UTF-8",
        actualGroupCount,
        "SafeRE String",
        oracles.safereString().groupCount());
    compare(
        context + " -> groupCount",
        "",
        "SafeRE String",
        oracles.safereString().groupCount(),
        ORACLE,
        oracles.jdk().groupCount());
    // See Matcher.checkMatchState: the SafeRE NFA oracle leaves inner captures to the caller.
    int eagerGroups = Oracle.selected() == Oracle.JDK ? actualGroupCount : 0;
    for (int group = 0; group <= eagerGroups; group++) {
      compareCurrentBoundary(context, group, true);
      compareCurrentBoundary(context, group, false);
    }
  }

  private void compareCurrentBoundary(String context, int group, boolean start) {
    int actual = start ? delegate.start(group) : delegate.end(group);
    if (actual >= 0) {
      oracles.coordinates().toUtf16(actual);
    }
    int stringResult =
        start ? oracles.safereString().start(group) : oracles.safereString().end(group);
    int jdkResult = start ? oracles.jdk().start(group) : oracles.jdk().end(group);
    String method = context + " -> " + (start ? "start" : "end") + "(" + group + ")";
    compareOracleBoundary(method, "", actual, "SafeRE String", stringResult);
    compareOracleBoundary(method, "", actual, ORACLE, jdkResult);
  }

  private void compareOracleBoundary(
      String method, String args, int actual, String oracleLabel, int utf16Offset) {
    if (utf16Offset < 0) {
      compare(method, args, "SafeRE UTF-8", actual, oracleLabel, -1);
    } else if (oracles.coordinates().isUtf16Boundary(utf16Offset)) {
      compare(
          method,
          args,
          "SafeRE UTF-8",
          actual,
          oracleLabel,
          oracles.coordinates().toUtf8(utf16Offset));
    }
  }

  private void compareObservations(
      String method,
      String args,
      String firstLabel,
      Observation first,
      String secondLabel,
      Observation second) {
    if (first.failure() == null && second.failure() == null) {
      return;
    }
    Object firstResult =
        first.failure() == null ? first.value() : "throws " + first.failure().getClass().getName();
    Object secondResult =
        second.failure() == null
            ? second.value()
            : "throws " + second.failure().getClass().getName();
    compare(method, args, firstLabel, firstResult, secondLabel, secondResult);
  }

  private void compare(
      String method,
      String args,
      String firstLabel,
      Object first,
      String secondLabel,
      Object second) {
    if (Objects.equals(Objects.toString(first), Objects.toString(second))) {
      return;
    }
    trace.recordDivergence(method, args, first, second);
    throw CrosscheckException.comparison(
        method,
        args,
        firstLabel,
        Objects.toString(first),
        secondLabel,
        Objects.toString(second),
        trace.format() + "\n" + context());
  }

  private String context() {
    int shownLength = Math.min(input.length(), 256);
    byte[] shown = Arrays.copyOfRange(input.bytes(), input.offset(), input.offset() + shownLength);
    String suffix = shownLength == input.length() ? "" : " ...";
    return "pattern: /"
        + pattern.pattern()
        + "/\n"
        + "decoded input: "
        + quote(input.decoded())
        + "\n"
        + "logical byte window: offset="
        + input.offset()
        + ", length="
        + input.length()
        + "\n"
        + "logical bytes: "
        + Arrays.toString(shown)
        + suffix
        + "\n"
        + "UTF-16->UTF-8 boundaries: "
        + oracles.coordinates().describe();
  }

  private static CrosscheckException directDivergence(
      Pattern pattern,
      Utf8Input input,
      Utf8Coordinates coordinates,
      String method,
      String firstLabel,
      Object first,
      String secondLabel,
      Object second) {
    return CrosscheckException.comparison(
        method,
        "",
        firstLabel,
        Objects.toString(first),
        secondLabel,
        Objects.toString(second),
        "pattern: /"
            + pattern.pattern()
            + "/\n"
            + "decoded input: "
            + quote(input.decoded())
            + "\nlogical byte window: offset="
            + input.offset()
            + ", length="
            + input.length()
            + "\nUTF-16->UTF-8 boundaries: "
            + coordinates.describe());
  }

  /** Keeps the search and append positions of one String oracle in full-input coordinates. */
  private static final class ScalarMatcher {
    private final OraclePattern pattern;
    private final OracleMatcher matcher;
    private final String input;
    private final Utf8Coordinates coordinates;
    private int base;
    private int limit;
    private int appendPosition;
    private boolean appendReset;

    ScalarMatcher(OraclePattern pattern, String input, Utf8Coordinates coordinates) {
      this.pattern = pattern;
      this.matcher = pattern.matcher(input);
      this.input = input;
      this.coordinates = coordinates;
      limit = input.length();
    }

    boolean matches() {
      return matcher.matches();
    }

    boolean lookingAt() {
      return matcher.lookingAt();
    }

    int groupCount() {
      return matcher.groupCount();
    }

    boolean find() {
      int previousEnd = matcher.hasMatch() ? end(0) : -1;
      boolean skipped = false;
      while (matcher.find()) {
        if (coordinates.isUtf16Boundary(start(0)) && coordinates.isUtf16Boundary(end(0))) {
          return true;
        }
        skipped = true;
      }
      // A skipped match must not become the continuation after a failed search.
      if (skipped && previousEnd >= 0) {
        restoreFailedSearch(previousEnd);
      }
      return false;
    }

    private void restoreFailedSearch(int previousEnd) {
      // find(int) resets the region and append cursor. Make the opaque, anchoring region
      // the entire input once, retaining its origin for capture and replacement offsets.
      if (matcher.regionStart() != 0 || matcher.regionEnd() != limit - base) {
        limit = regionEnd();
        base = regionStart();
        matcher.reset(input.substring(base, limit));
      }
      appendReset = true;

      // Seed the last visible end (also used by \G) without replaying any earlier searches.
      // The empty pattern always matches there, then fails matches() because a region
      // containing a skipped surrogate position is necessarily nonempty.
      matcher.usePattern(pattern instanceof OraclePattern.Jdk ? Empty.JDK : Empty.SAFERE);
      matcher.find(previousEnd - base);
      matcher.matches();
      matcher.usePattern(pattern);
    }

    private static final class Empty {
      static final OraclePattern JDK = new OraclePattern.Jdk(java.util.regex.Pattern.compile(""));
      static final OraclePattern SAFERE = new OraclePattern.SafeRe(org.safere.Pattern.compile(""));
    }

    void reset() {
      matcher.reset(input);
      base = 0;
      limit = input.length();
      appendPosition = 0;
      appendReset = false;
    }

    void region(int start, int end) {
      reset();
      matcher.region(start, end);
    }

    int regionStart() {
      return base + matcher.regionStart();
    }

    int regionEnd() {
      return base + matcher.regionEnd();
    }

    int start(int group) {
      int offset = matcher.start(group);
      return offset < 0 ? offset : base + offset;
    }

    int end(int group) {
      int offset = matcher.end(group);
      return offset < 0 ? offset : base + offset;
    }

    void appendReplacement(StringBuilder output, String replacement) {
      int start = output.length();
      matcher.appendReplacement(output, replacement);
      restoreAppendPosition(output, start);
      appendPosition = end(0);
      appendReset = false;
    }

    void appendTail(StringBuilder output) {
      int start = output.length();
      matcher.appendTail(output);
      restoreAppendPosition(output, start);
      output.append(input, limit, input.length());
    }

    private void restoreAppendPosition(StringBuilder output, int start) {
      if (!appendReset) {
        return;
      }

      // find(int) made the oracle emit the unmatched prefix from base instead of appendPosition.
      if (appendPosition < base) {
        output.insert(start, input, appendPosition, base);
      } else {
        output.delete(start, start + appendPosition - base);
      }
    }
  }

  private static Observation observe(IntOperation operation) {
    try {
      return new Observation(operation.get(), null);
    } catch (RuntimeException failure) {
      return new Observation(0, failure);
    }
  }

  private static String quote(String text) {
    return "\"" + text + "\"";
  }

  private record Oracles(
      ScalarMatcher safereString, ScalarMatcher jdk, Utf8Coordinates coordinates) {
    static Oracles create(Pattern pattern, String decoded) {
      Utf8Coordinates coordinates = Utf8Coordinates.create(decoded);
      if (coordinates == null) {
        throw new IllegalStateException("validated UTF-8 decoded to malformed UTF-16");
      }
      return new Oracles(
          new ScalarMatcher(
              new OraclePattern.SafeRe(pattern.saferePattern()), decoded, coordinates),
          new ScalarMatcher(pattern.oraclePattern(), decoded, coordinates),
          coordinates);
    }
  }

  private record Observation(int value, RuntimeException failure) {}

  @FunctionalInterface
  private interface IntOperation {
    int get();
  }
}

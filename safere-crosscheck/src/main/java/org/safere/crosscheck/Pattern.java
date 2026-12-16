// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import java.io.ObjectStreamException;
import java.io.Serializable;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Spliterator;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * A crosscheck wrapper that compiles and executes regular expressions on SafeRE and the selected
 * oracle (by default, {@code java.util.regex}), comparing results and throwing {@link
 * CrosscheckException} on divergence.
 *
 * <p>This class has the same API as {@link org.safere.Pattern} and {@link java.util.regex.Pattern},
 * so switching to crosscheck mode requires only changing the import:
 *
 * <pre>
 *   // Before:
 *   import org.safere.Pattern;
 *   // After:
 *   import org.safere.crosscheck.Pattern;
 * </pre>
 *
 * <p>When both engines agree, SafeRE's result is returned. When they disagree, a {@link
 * CrosscheckException} is thrown with full details and an API call trace. When SafeRE rejects a
 * pattern that the JDK oracle accepts (e.g., backreferences), an {@link
 * UnsupportedPatternException} is thrown.
 */
public final class Pattern implements Serializable {

  private static final long serialVersionUID = 1L;
  private static final int SPLIT_STREAM_CHARACTERISTICS = Spliterator.ORDERED | Spliterator.NONNULL;

  // Flag constants — identical to java.util.regex.Pattern and org.safere.Pattern.
  public static final int UNIX_LINES = java.util.regex.Pattern.UNIX_LINES;
  public static final int CASE_INSENSITIVE = java.util.regex.Pattern.CASE_INSENSITIVE;
  public static final int COMMENTS = java.util.regex.Pattern.COMMENTS;
  public static final int MULTILINE = java.util.regex.Pattern.MULTILINE;
  public static final int LITERAL = java.util.regex.Pattern.LITERAL;
  public static final int DOTALL = java.util.regex.Pattern.DOTALL;
  public static final int UNICODE_CASE = java.util.regex.Pattern.UNICODE_CASE;
  public static final int UNICODE_CHARACTER_CLASS = java.util.regex.Pattern.UNICODE_CHARACTER_CLASS;

  private final org.safere.Pattern saferePattern;
  // Serialized through writeReplace, which recompiles every side.
  private final transient OraclePattern oraclePattern;

  private Pattern(org.safere.Pattern saferePattern, OraclePattern oraclePattern) {
    this.saferePattern = saferePattern;
    this.oraclePattern = oraclePattern;
  }

  /**
   * Compiles the given regular expression on both engines.
   *
   * @throws UnsupportedPatternException if SafeRE rejects the pattern but the JDK oracle accepts it
   * @throws CrosscheckException if the JDK oracle rejects the pattern but SafeRE accepts it
   * @throws PatternSyntaxException if SafeRE rejects the pattern in NFA mode or both engines reject
   *     it in JDK mode
   */
  public static Pattern compile(String regex) {
    return compile(regex, 0);
  }

  /**
   * Compiles the given regular expression with the given flags on both engines.
   *
   * @throws UnsupportedPatternException if SafeRE rejects the pattern but the JDK oracle accepts it
   * @throws CrosscheckException if the JDK oracle rejects the pattern but SafeRE accepts it
   * @throws PatternSyntaxException if SafeRE rejects the pattern in NFA mode or both engines reject
   *     it in JDK mode
   */
  public static Pattern compile(String regex, int flags) {
    if (Oracle.selected() == Oracle.SAFERE_NFA) {
      return new Pattern(org.safere.Pattern.compile(regex, flags), Oracle.compileNfa(regex, flags));
    }
    org.safere.Pattern sp = null;
    java.util.regex.Pattern jp = null;
    PatternSyntaxException safereEx = null;
    PatternSyntaxException jdkEx = null;

    try {
      sp = org.safere.Pattern.compile(regex, flags);
    } catch (PatternSyntaxException e) {
      safereEx = e;
    }
    try {
      jp = java.util.regex.Pattern.compile(regex, flags);
    } catch (PatternSyntaxException e) {
      jdkEx = e;
    }

    if (sp != null && jp != null) {
      // Both compiled successfully.
      return new Pattern(sp, new OraclePattern.Jdk(jp));
    } else if (safereEx != null && jdkEx != null) {
      // Both rejected — rethrow SafeRE's exception.
      throw safereEx;
    } else if (safereEx != null) {
      // SafeRE rejected, JDK accepted — unsupported feature.
      throw UnsupportedPatternException.fromCause(safereEx);
    } else {
      // JDK rejected, SafeRE accepted — unexpected divergence.
      throw new CrosscheckException(
          "Pattern.compile",
          quote(regex) + ", " + flags,
          "compiled successfully",
          "PatternSyntaxException: " + jdkEx.getMessage(),
          "(no trace — divergence during compilation)");
    }
  }

  /**
   * Convenience method that compiles the regex and tests if it matches the entire input, on both
   * engines.
   */
  public static boolean matches(String regex, CharSequence input) {
    boolean sr = org.safere.Pattern.matches(regex, input);
    boolean jr = Oracle.selected().matches(regex, input);
    if (sr != jr) {
      throw CrosscheckException.oracleDivergence(
          "Pattern.matches",
          quote(regex) + ", " + quote(input),
          String.valueOf(sr),
          String.valueOf(jr),
          "(no trace — static method)");
    }
    return sr;
  }

  /** Returns a literal pattern string for the given string. Delegates to SafeRE. */
  public static String quote(String s) {
    return org.safere.Pattern.quote(s);
  }

  /** Creates a crosscheck {@link Matcher} for the given input. */
  public Matcher matcher(CharSequence input) {
    return new Matcher(this, input);
  }

  /** Creates a UTF-8 matcher crosschecked against decoded SafeRE String and the selected oracle. */
  public Utf8Matcher matcher(Utf8Input input) {
    return new Utf8Matcher(this, input);
  }

  /** Runs capture-free UTF-8 search, comparing it with decoded String and the selected oracle. */
  public boolean find(Utf8Input input) {
    Objects.requireNonNull(input, "input");
    boolean result = saferePattern.find(input.delegate());
    Utf8Matcher.crosscheckFind(this, input, result);
    return result;
  }

  /** Returns the flags this pattern was compiled with. */
  public int flags() {
    return saferePattern.flags();
  }

  /** Returns the regular expression from which this pattern was compiled. */
  public String pattern() {
    return saferePattern.pattern();
  }

  /**
   * Splits the input around matches of this pattern, comparing results from both engines.
   *
   * @throws CrosscheckException if the engines produce different split results
   */
  public String[] split(CharSequence input) {
    return split(input, 0);
  }

  /**
   * Splits the input around matches of this pattern with the given limit, comparing results from
   * both engines.
   *
   * @throws CrosscheckException if the engines produce different split results
   */
  public String[] split(CharSequence input, int limit) {
    String[] sr = saferePattern.split(input, limit);
    String[] jr = oraclePattern.split(input, limit);
    if (!Arrays.equals(sr, jr)) {
      throw CrosscheckException.oracleDivergence(
          "Pattern.split",
          quote(input) + ", " + limit,
          Arrays.toString(sr),
          Arrays.toString(jr),
          "(no trace — Pattern method)");
    }
    return sr;
  }

  /**
   * Splits the input around matches of this pattern, including delimiters, comparing results from
   * both engines.
   *
   * @throws CrosscheckException if the engines produce different split results
   */
  public String[] splitWithDelimiters(CharSequence input) {
    return splitWithDelimiters(input, 0);
  }

  /**
   * Splits the input around matches of this pattern with the given limit, including delimiters,
   * comparing results from both engines.
   *
   * @throws CrosscheckException if the engines produce different split results
   */
  public String[] splitWithDelimiters(CharSequence input, int limit) {
    String[] sr = saferePattern.splitWithDelimiters(input, limit);
    String[] jr = oraclePattern.splitWithDelimiters(input, limit);
    if (!Arrays.equals(sr, jr)) {
      throw CrosscheckException.oracleDivergence(
          "Pattern.splitWithDelimiters",
          quote(input) + ", " + limit,
          Arrays.toString(sr),
          Arrays.toString(jr),
          "(no trace — Pattern method)");
    }
    return sr;
  }

  /**
   * Splits the input lazily around matches of this pattern, comparing elements from both engines as
   * the stream is consumed.
   *
   * @throws CrosscheckException if the engines produce different split elements or stream lengths
   */
  public Stream<String> splitAsStream(CharSequence input) {
    SplitAsStreamBridge bridge = new SplitAsStreamBridge(input);
    return StreamSupport.stream(bridge::createSpliterator, SPLIT_STREAM_CHARACTERISTICS, false)
        .onClose(bridge::close);
  }

  /** Creates a predicate that returns true when this pattern is found in the input. */
  public Predicate<String> asPredicate() {
    return input -> matcher(input).find();
  }

  /** Creates a predicate that returns true when this pattern matches the entire input. */
  public Predicate<String> asMatchPredicate() {
    return input -> matcher(input).matches();
  }

  /** Returns the named capturing groups in this pattern. */
  public Map<String, Integer> namedGroups() {
    Map<String, Integer> sr = saferePattern.namedGroups();
    Map<String, Integer> jr = oraclePattern.namedGroups();
    if (!Objects.equals(sr, jr)) {
      throw CrosscheckException.oracleDivergence(
          "Pattern.namedGroups",
          "",
          String.valueOf(sr),
          String.valueOf(jr),
          "(no trace — Pattern method)");
    }
    return sr;
  }

  /** Returns the number of capturing groups in this pattern. */
  public int numGroups() {
    return saferePattern.matcher("").groupCount();
  }

  /** Returns the pattern string. */
  @Override
  public String toString() {
    return saferePattern.toString();
  }

  private Object writeReplace() throws ObjectStreamException {
    return new SerializedForm(pattern(), flags());
  }

  /** Returns the underlying SafeRE pattern (package-private, used by Matcher). */
  org.safere.Pattern saferePattern() {
    return saferePattern;
  }

  /** Returns the pattern for the selected {@link Oracle} (package-private, used by Matcher). */
  OraclePattern oraclePattern() {
    return oraclePattern;
  }

  private static String quote(CharSequence s) {
    return "\"" + s + "\"";
  }

  private final class SplitAsStreamBridge {

    private final CharSequence input;
    private Stream<String> safereStream;
    private Stream<String> oracleStream;

    private SplitAsStreamBridge(CharSequence input) {
      this.input = input;
    }

    private Spliterator<String> createSpliterator() {
      safereStream = saferePattern.splitAsStream(input);
      oracleStream = oraclePattern.splitAsStream(input);
      Iterator<String> safereIterator = safereStream.iterator();
      Iterator<String> oracleIterator = oracleStream.iterator();
      return new Spliterator<>() {
        @Override
        public boolean tryAdvance(Consumer<? super String> action) {
          Objects.requireNonNull(action);
          boolean srHasNext = safereIterator.hasNext();
          boolean jrHasNext = oracleIterator.hasNext();
          if (srHasNext != jrHasNext) {
            throw CrosscheckException.oracleDivergence(
                "Pattern.splitAsStream.hasNext",
                quote(input),
                String.valueOf(srHasNext),
                String.valueOf(jrHasNext),
                "(no trace — Pattern method)");
          }
          if (!srHasNext) {
            return false;
          }
          String sr = safereIterator.next();
          String jr = oracleIterator.next();
          if (!Objects.equals(sr, jr)) {
            throw CrosscheckException.oracleDivergence(
                "Pattern.splitAsStream.next",
                quote(input),
                sr == null ? "null" : quote(sr),
                jr == null ? "null" : quote(jr),
                "(no trace — Pattern method)");
          }
          action.accept(sr);
          return true;
        }

        @Override
        public Spliterator<String> trySplit() {
          // Batching would compare tokens ahead of demand in parallel short-circuit operations.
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
      };
    }

    private void close() {
      RuntimeException failure = null;
      if (safereStream != null) {
        try {
          safereStream.close();
        } catch (RuntimeException e) {
          failure = e;
        }
      }
      if (oracleStream != null) {
        try {
          oracleStream.close();
        } catch (RuntimeException e) {
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  private record SerializedForm(String regex, int flags) implements Serializable {

    private static final long serialVersionUID = 1L;

    private Object readResolve() throws ObjectStreamException {
      return compile(regex, flags);
    }
  }
}

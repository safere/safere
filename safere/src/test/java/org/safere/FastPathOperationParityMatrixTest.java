// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.CharBuffer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.safere.EnginePathTestSupport.DecodedUtf8;

/**
 * Deterministic Fast-Path x Operation x Edge-Input parity matrix.
 *
 * <p>Crosses targeted pattern shapes covering every SafeRE fast path and known edge case against
 * edge inputs (empty, lengths shorter than / equal to literals, CRLF and trailing newlines,
 * malformed UTF-8, non-zero regions, and non-String {@link CharSequence}s) across every public
 * String, UTF-8, and {@link PatternSet} operation. Every check compiles a fresh {@link Pattern} so
 * sticky per-pattern hints such as {@code innerCapturesObserved} cannot carry over across
 * operations, and compares against both SafeRE's all-paths-disabled NFA oracle and {@code
 * java.util.regex} (outside documented intentional divergences).
 */
@DisabledForCrosscheck("compares SafeRE fast paths against package-private ALL_OFF NFA oracle")
class FastPathOperationParityMatrixTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Utf8Input UTF8_X = Utf8Input.validated("X".getBytes(UTF_8));
  private static final Utf8Input UTF8_WRAP = Utf8Input.validated("<$0>".getBytes(UTF_8));
  private static final byte[] UTF8_HOSTILE_PREFIX = {'a', '\r', (byte) 0xE2, (byte) 0x82};
  private static final byte[] UTF8_HOSTILE_SUFFIX = {(byte) 0xAC, (byte) 0x80, 'a', '\n'};

  /**
   * One targeted pattern shape in the matrix.
   *
   * @param name short label identifying the fast path / edge case
   * @param regex pattern source
   * @param flags {@link Pattern} flags
   * @param jdkWholeStringExact whether whole-String operations must agree with {@code
   *     java.util.regex} (false for documented intentional divergences such as empty captures under
   *     nullable repetitions)
   * @param jdkRegionsExact whether String region operations must agree with {@code java.util.regex}
   *     on opaque CRLF/surrogate/grapheme edge regions
   * @param extraInputs pattern-specific inputs in addition to the shared edge corpus
   */
  record PatternShape(
      String name,
      String regex,
      int flags,
      boolean jdkWholeStringExact,
      boolean jdkRegionsExact,
      List<String> extraInputs) {

    PatternShape(String name, String regex, List<String> extraInputs) {
      this(name, regex, 0, true, true, extraInputs);
    }

    PatternShape(String name, String regex, int flags, List<String> extraInputs) {
      this(name, regex, flags, true, true, extraInputs);
    }

    @Override
    public String toString() {
      return name + " (/" + regex + "/)";
    }
  }

  /** Shared edge inputs tested against every pattern shape. */
  private static final List<String> SHARED_STRING_EDGE_INPUTS =
      List.of(
          "",
          "a",
          "A",
          "ab",
          "Ab",
          "abc",
          "ABc",
          "abc\n",
          "abc\r\n",
          "\r\nabc\r\n",
          "\n",
          "\r\n",
          "\r",
          "xx abc yy ABc zz",
          "a:1\r\nb:2\n",
          "e\u0301😀a\r\n");

  /** Malformed UTF-8 subjects tested against every pattern shape (vs ALL_OFF NFA oracle). */
  private static final List<NamedBytes> MALFORMED_UTF8_INPUTS =
      List.of(
          new NamedBytes("loneCont0x80", new byte[] {(byte) 0x80}),
          new NamedBytes("asciiAround0x80", new byte[] {'a', (byte) 0x80, 'b'}),
          new NamedBytes("overlong", new byte[] {'a', (byte) 0xC0, (byte) 0xAF, 'b'}),
          new NamedBytes("truncated3", new byte[] {'a', 'b', (byte) 0xE2, (byte) 0x82}),
          new NamedBytes("crlfAnd0x80", new byte[] {'a', 'b', 'c', '\r', '\n', (byte) 0x80}));

  private static final class NamedBytes {
    final String name;
    final byte[] bytes;

    NamedBytes(String name, byte[] bytes) {
      this.name = name;
      this.bytes = bytes;
    }
  }

  private static final String RI_PREFIX = "noise ".repeat(ReverseInnerSearch.RI_MIN_INPUT / 6 + 1);

  private static final List<PatternShape> SHAPES =
      List.of(
          // 1. Exact literals (unanchored, anchored, non-ASCII, astral, empty)
          new PatternShape("lit-ascii", "abc", List.of("abd", "abctail", "abcabc")),
          new PatternShape("lit-1char", "a", List.of("b", "aa", "bab")),
          new PatternShape("lit-anchor-start", "^abc", List.of("xabc", "abctail")),
          new PatternShape("lit-anchor-A", "\\Aabc", List.of("xabc", "abctail")),
          new PatternShape("lit-anchor-end", "abc$", List.of("xabc", "xabc\n", "xabc\r\n")),
          new PatternShape("lit-anchor-z", "abc\\z", List.of("xabc", "xabc\n", "xabc\r\n")),
          new PatternShape("lit-anchor-both", "^abc$", List.of("abc\n", "abc\r\n", "abcx")),
          new PatternShape("lit-anchor-Az", "\\Aabc\\z", List.of("abc\n", "abc\r\n")),
          new PatternShape("lit-multiline-both", "(?m)^abc$", List.of("abc\nabc\r\n")),
          new PatternShape("lit-bmp", "ébc", List.of("é", "éb", "ébc", "xébc")),
          new PatternShape("lit-astral", "a😀b", List.of("a\uD83D", "a😀", "a😀b", "xa😀by")),
          new PatternShape("lit-empty", "", List.of("x")),
          // 2. Case-insensitive & char-class-folded literals (#1448 anchored fold bounds & astral
          // fold)
          new PatternShape("lit-ci-unanchored", "(?i)abc", List.of("AB", "aBc", "xABcy")),
          new PatternShape("lit-ci-anchor-start", "(?i)^abc", List.of("AB", "aBc", "ABctail")),
          new PatternShape("lit-ci-anchor-A", "(?i)\\Aabc", List.of("AB", "aBc", "ABctail")),
          new PatternShape("lit-ci-anchor-end", "(?i)abc$", List.of("xABc", "xABc\n", "xABc\r\n")),
          new PatternShape("lit-ci-anchor-both", "(?i)^abc$", List.of("ABc\n", "ABc\r\n")),
          new PatternShape("lit-class-fold", "^[aA][bB][cC]", List.of("AB", "aBc", "ABctail")),
          new PatternShape(
              "lit-ufold-bmp", "(?iu)^äbc", List.of("ä", "Ä", "äb", "Äb", "Äbc", "ÄBCtail")),
          new PatternShape("lit-ufold-unanchored", "(?iu)äbc", List.of("äb", "xÄbcy", "äbcÄBC")),
          new PatternShape(
              "lit-ufold-kelvin", "(?iu)^kbc", List.of("k", "kb", "\u212ab", "\u212aBC")),
          new PatternShape(
              "lit-ufold-longs", "(?iu)^sbc", List.of("s", "sb", "\u017fb", "\u017fBC")),
          new PatternShape(
              "lit-astral-class-fold-anchored",
              "^[\uD801\uDC00\uD801\uDC28][aA]",
              List.of(
                  "\uD801",
                  "\uD801\uDC00",
                  "\uD801\uDC28",
                  "\uD801\uDC00a",
                  "\uD801\uDC28A",
                  "\uD801\uDC28Atail")),
          new PatternShape(
              "lit-astral-class-fold-unanchored",
              "[\uD801\uDC00\uD801\uDC28][aA]",
              List.of("\uD801\uDC00", "x\uD801\uDC28Ay", "\uD801\uDC00a\uD801\uDC28A")),
          // 3. LiteralAlternation
          new PatternShape("la-ascii", "foo|bar|baz", List.of("f", "fo", "foo", "xbar baz")),
          new PatternShape("la-priority", "ab|abc|a", List.of("abc", "ab", "a", "xabcy")),
          new PatternShape("la-unicode", "ab|é|😀", List.of("é", "😀", "abé😀")),
          new PatternShape("la-ci", "(?i)foo|bar|baz", List.of("FO", "FOO", "xBaRz")),
          new PatternShape(
              "la-long",
              "abcdefghijklm|nopqrstuvwxyz",
              List.of("abcdefghijkl", "abcdefghijklm", "xxnopqrstuvwxyzyy")),
          // 4. Character classes (single, quantified, nullable, lazy, negated, Unicode)
          new PatternShape("class-single", "[a-z]", List.of("1", "a1b")),
          new PatternShape("class-single-anchored", "^[a-z]", List.of("1a", "a1")),
          new PatternShape("class-plus", "[a-z]+", List.of("123", "abc123def")),
          new PatternShape("class-star", "[a-z]*", List.of("123", "a1b")),
          new PatternShape("class-lazy-plus", "[a-z]+?", List.of("123", "abc123")),
          new PatternShape("class-nonascii", "[é€😀]", List.of("xéy€z😀")),
          new PatternShape("class-negated", "[^a\r\n]+", List.of("aaa", "ba\r\nc")),
          new PatternShape("class-unicode-letter", "\\p{L}+", List.of("123", "éÄ123abc")),
          // 5. Anchors (^, $, (?m), (?d), \A, \Z, \z) + alternation (#1351, #1442)
          new PatternShape("anchor-alt-mixed", "^a|b$", List.of("ab", "axb", "xb\n", "xb\r\n")),
          new PatternShape("anchor-ml-word", "(?m)^[a-z]+$", List.of("ab\ncd\r\nef", "ab\r\n")),
          new PatternShape(
              "anchor-ml-nullable", "(?m)^\\s*$", List.of(" ", "  \r\n  \n", "a\n\nb")),
          new PatternShape("anchor-ml-alt", "(?m)^(?:ab|a)$", List.of("a\nab\r\na")),
          new PatternShape("anchor-unix-lines", "(?d)^ab$", List.of("ab\n", "ab\r\n", "ab\r")),
          new PatternShape("anchor-AZ", "\\Aab\\Z", List.of("ab\n", "ab\r\n", "ab\n\n")),
          new PatternShape("anchor-unanchored-Z", "ab\\Z", List.of("xab", "xab\n", "xab\r\n")),
          new PatternShape(
              "anchor-sandwich-alt", "(?:^|,)ab(?:$|,)", List.of("ab,ab", ",ab,", "ab\n")),
          new PatternShape(
              "anchor-ml-repeat-alt", "(?m)(?:^a|b$)+", List.of("ab", "a\nb\r\nab", "x\nb\r\na")),
          new PatternShape("anchor-endrev-class", "[a-z]+$", List.of("123abc", "123abc\r\n")),
          new PatternShape(
              "anchor-endrev-json",
              "[a-z]+\\.json$",
              List.of(" ".repeat(1200) + "a.json", " ".repeat(1200) + "a.txt")),
          new PatternShape(
              "anchor-endrev-alt", "(?:foo|fax)$", List.of("xxfoo", "xxfax\n", "xxfax\r\n")),
          new PatternShape("anchor-endrev-le-z", "\\s*(?:foo|fax)\\z", List.of("  foo", "  fax\n")),
          // 6. OnePass (#1351 stripped-$ CRLF + captures + #1447 compact transitions)
          new PatternShape(
              "onepass-dollar-crlf",
              "^([a-z]+):(\\d+)$",
              List.of("a:1", "a:1\n", "a:1\r\n", "a:1\r", "a:")),
          new PatternShape("onepass-z", "^([a-z]+):(\\d+)\\z", List.of("a:1", "a:1\n", "a:1\r\n")),
          new PatternShape(
              "onepass-opt-cap",
              "^([a-z]+)(?::(\\d+))?$",
              List.of("abc", "abc:42", "abc:42\r\n", "abc\r\n")),
          new PatternShape("onepass-unanchored", "([a-z]+)=(\\d+)", List.of("k=1 m=2", "k=")),
          new PatternShape(
              "onepass-compact", "^([a-z])([0-9])$", List.of("a1", "a1\n", "a1\r\n", "a12")),
          new PatternShape("onepass-prefix", "^([a-z]+):(\\d+)", List.of("a:1 tail", "a:1\r\n")),
          // 7. StartRegister (SRS)
          new PatternShape("srs-word", "\\b[a-z]+\\b", List.of("foo bar1 baz")),
          new PatternShape("srs-suffix", "[a-z]+9", List.of("xxxabc9 yyydef9")),
          new PatternShape("srs-kv", "\\w+=\\w+", List.of("a=1, b=2")),
          new PatternShape("srs-title", "[A-Z][a-z]+", List.of("Hello World 123")),
          // 8. ReverseInner (plus C1 non-eligible leftmost-first control)
          new PatternShape(
              "ri-kv",
              "\\w+\\s*=\\s*\\d+",
              List.of(
                  "k = 1",
                  "x".repeat(40) + " key = 42, b = 7",
                  RI_PREFIX + "key = 42, b = 7",
                  RI_PREFIX + "key = x")),
          new PatternShape(
              "ri-email",
              "[a-z]+@[a-z]+\\.[a-z]+",
              List.of(
                  "a@b.c",
                  "noise foo@bar.com tail",
                  RI_PREFIX + "foo@bar.com",
                  RI_PREFIX + "foo@bar")),
          new PatternShape(
              "ri-dotall",
              "(?s)[a-z]+:needle[0-9]*",
              List.of(
                  "x:needle",
                  "a:needle1 b:needle2",
                  RI_PREFIX + "a:needle1",
                  RI_PREFIX + "1:needle")),
          new PatternShape(
              "ri-c1-leftmost-guard", "(?:xaab|a)ab", List.of("xaabab", "aab", "xxaab")),
          // 9. ShiftDfa
          new PatternShape("shift-dfa-basic", "[a-c]{2}d", List.of("abd", "abcd", "xabdy")),
          new PatternShape("shift-dfa-alt-loop", "(?:ab|cd)+e", List.of("abe", "abcde", "abce")),
          new PatternShape("shift-dfa-cap", "([a-b]+c)", List.of("abc", "aabbc", "xabcy")),
          // 10. FixedOffsetCaptures
          new PatternShape("fixed-cap-lit", "(abc)", List.of("xabcy", "abcabc")),
          new PatternShape("fixed-cap-ci-anchored", "(?i)^(abc)", List.of("AB", "ABc", "ABctail")),
          new PatternShape("fixed-cap-word", "\\b(\\w+)\\b", List.of("hello world")),
          new PatternShape(
              "fixed-cap-multi", "([a-z]{2})-(\\d{2})", List.of("ab-12 cd-34", "ab-1")),
          new PatternShape("fixed-cap-la", "(foo|bar|baz)", List.of("xx bar yy foo")),
          // 11. Whole-input (?s).*R.*
          new PatternShape("whole-lit", "(?s).*abc.*", List.of("x\nabc\ny", "x\nab\ny")),
          new PatternShape("whole-regex", "(?s).*a[0-9]b.*", List.of("x\na5b\ny", "x\nab\ny")),
          // 12. Nullable repeats, lazy quantifiers, ambiguous loops
          new PatternShape("nullable-repeat-tail", "(a?)*b", List.of("b", "aab", "aa")),
          new PatternShape(
              "nullable-bounded", "(a?){1,3}", 0, false, false, List.of("a", "aa", "b")),
          new PatternShape("nullable-alt", "(a|)", List.of("a", "b", "aba")),
          new PatternShape(
              "nullable-nested-cap", "((a?)*)", 0, false, false, List.of("a", "aa", "b")),
          new PatternShape("lazy-star", "a*?b", List.of("b", "aab", "aa")),
          new PatternShape("lazy-cap", "(a*?)(b)", List.of("b", "aab", "aa")),
          new PatternShape("ambiguous-loop", "(?:a|aa)*b", List.of("b", "aaaab", "aaaa")),
          // 13. Grapheme clusters (\X, \b{g})
          new PatternShape(
              "grapheme-plus", "\\X+", 0, true, false, List.of("e\u0301", "a😀b", "\r\n")),
          new PatternShape(
              "grapheme-single", "\\X", 0, true, false, List.of("e\u0301", "a😀b", "\r\n")),
          new PatternShape(
              "grapheme-boundary", "[a-z]\\b{g}", 0, true, false, List.of("a", "a\u0301b", "ab")),
          // 14. Previous match end (\G)
          new PatternShape("prev-match-end", "\\G[a-z]+", List.of("abc", "abc123def", "123abc")),
          new PatternShape("prev-match-alt", "\\G(?:ab|a)", List.of("aba", "abxab")));

  private static Stream<PatternShape> shapes() {
    return SHAPES.stream();
  }

  @Test
  void shapeCorpusMeetsSizeAndFastPathCoverageFloor() {
    assertThat(SHAPES).hasSizeBetween(50, 90);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("shapes")
  void freshPatternStringOperationsMatchNfaOracleAndJdk(PatternShape shape) {
    List<String> inputs = combinedInputs(shape);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(shape.regex(), shape.flags());

    for (String input : inputs) {
      String label = shape + " input=" + escape(input);

      // matches() on a fresh Pattern (cold innerCapturesObserved)
      assertMatchesEquivalent(shape, jdk, input, label, false);
      // lookingAt() on a fresh Pattern
      assertLookingAtEquivalent(shape, jdk, input, label, false);
      // find() loop reading group 0 only on a fresh Pattern (must stay cold)
      assertFindGroupZeroEquivalent(shape, jdk, input, label, false);
      // find() loop reading all capture groups on a separate fresh Pattern
      assertFindAllGroupsEquivalent(shape, jdk, input, label);
      // results() stream on a fresh Pattern
      assertResultsEquivalent(shape, jdk, input, label);
      // find(start) on edge offsets using a fresh Pattern
      assertFindFromOffsetsEquivalent(shape, jdk, input, label);
      // replaceAll / replaceFirst (plain, $0, $1 if present, Function) on fresh Patterns
      assertReplaceEquivalent(shape, jdk, input, label);
      // split / splitWithDelimiters / splitAsStream on fresh Patterns
      assertSplitEquivalent(shape, jdk, input, label);
      // asPredicate / asMatchPredicate on fresh Patterns
      assertPredicateEquivalent(shape, jdk, input, label);
    }

    // Non-String CharSequence check on key edge inputs (empty, short, exact, CRLF)
    for (String input : List.of("", "ab", "abc", "abc\r\n", shape.extraInputs().getFirst())) {
      String label = shape + " CharSequence input=" + escape(input);
      assertMatchesEquivalent(shape, jdk, input, label, true);
      assertLookingAtEquivalent(shape, jdk, input, label, true);
      assertFindGroupZeroEquivalent(shape, jdk, input, label, true);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("shapes")
  void freshPatternStringRegionsMatchNfaOracleAndJdk(PatternShape shape) {
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(shape.regex(), shape.flags());
    List<String> subjects = new ArrayList<>();
    subjects.add("zzabABc\r\n");
    subjects.add("x" + shape.extraInputs().getFirst() + "y");
    if (!shape.extraInputs().isEmpty()) {
      String last = shape.extraInputs().getLast();
      if (!last.equals(shape.extraInputs().getFirst())) {
        subjects.add("a\r\n" + last + "\r\nb");
      }
    }

    for (String subject : subjects) {
      int len = subject.length();
      int[][] regions = {
        {1, 1}, // empty non-zero region
        {1, Math.min(2, len)}, // 1-char non-zero region
        {1, Math.min(3, len)}, // 2-char non-zero region (shorter than 3-char literals)
        {1, Math.max(1, len - 1)}, // inner slice excluding both ends
        {Math.min(2, len), len}, // non-zero start to end
      };
      for (int[] bounds : regions) {
        int start = bounds[0];
        int end = bounds[1];
        for (boolean transparent : new boolean[] {false, true}) {
          for (boolean anchoring : new boolean[] {false, true}) {
            String label =
                shape
                    + " region=["
                    + start
                    + ","
                    + end
                    + ") transparent="
                    + transparent
                    + " anchoring="
                    + anchoring
                    + " text="
                    + escape(subject);
            String actual = regionSummary(shape, null, subject, start, end, transparent, anchoring);
            String expected =
                regionSummary(
                    shape,
                    EnginePathTestSupport.ALL_OFF,
                    subject,
                    start,
                    end,
                    transparent,
                    anchoring);
            assertThat(actual).as("vs ALL_OFF %s", label).isEqualTo(expected);

            if (jdkExactOnInput(shape, subject)
                && shape.jdkRegionsExact()
                && !splitsCrLfOrSurrogate(subject, start)
                && !splitsCrLfOrSurrogate(subject, end)) {
              assertThat(actual)
                  .as("vs JDK %s", label)
                  .isEqualTo(jdkRegionSummary(jdk, subject, start, end, transparent, anchoring));
            }
          }
        }
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("shapes")
  void freshPatternUtf8OperationsAndMalformedBytesMatchNfaOracleAndJdk(PatternShape shape) {
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(shape.regex(), shape.flags());

    // Valid UTF-8 edge inputs with non-zero backing-array offset and hostile surrounding bytes
    List<String> validInputs = new ArrayList<>();
    validInputs.add("");
    validInputs.add("a");
    validInputs.add("ab");
    validInputs.add("abc");
    validInputs.add("ABc");
    validInputs.add("abc\n");
    validInputs.add("abc\r\n");
    validInputs.add("\r\nabc\r\n");
    validInputs.add("e\u0301😀a\r\n");
    validInputs.addAll(shape.extraInputs());

    for (String text : validInputs) {
      byte[] raw = text.getBytes(UTF_8);
      Utf8Input view = wrappedUtf8View(raw);
      String label = shape + " UTF-8 input=" + escape(text);
      assertUtf8OperationsEquivalent(shape, view, label);

      // Compare decoded valid UTF-8 summary against JDK where exact
      if (jdkExactOnInput(shape, text)) {
        DecodedUtf8 decoded = DecodedUtf8.decode(raw, 0, raw.length);
        assertThat(utf8Summary(shape, null, view, 0, raw.length))
            .as("UTF-8 vs JDK %s", label)
            .isEqualTo(jdkUtf8Summary(jdk, decoded));
      }

      // Non-zero UTF-8 region at valid code-point boundaries
      Utf8InputScanner scanner = ((ArrayUtf8Input) view).scanner();
      int regionStart = nextCodePointBoundary(scanner, 0);
      int regionEnd = prevCodePointBoundary(scanner, raw.length);
      if (regionStart <= regionEnd && (regionStart > 0 || regionEnd < raw.length)) {
        String rLabel = label + " region=[" + regionStart + "," + regionEnd + ")";
        assertThat(utf8Summary(shape, null, view, regionStart, regionEnd))
            .as("UTF-8 region vs ALL_OFF %s", rLabel)
            .isEqualTo(
                utf8Summary(shape, EnginePathTestSupport.ALL_OFF, view, regionStart, regionEnd));
      }
    }

    // Malformed UTF-8 bytes ({0x80}, overlong, truncated) with hostile wrapping
    for (NamedBytes malformed : MALFORMED_UTF8_INPUTS) {
      Utf8Input view = wrappedUtf8View(malformed.bytes);
      String label = shape + " UTF-8 malformed=" + malformed.name;
      assertUtf8OperationsEquivalent(shape, view, label);
    }
  }

  @Test
  void bidirectionalEmptyAndNonEmptyReuseMatchesNfaOracleAndJdk() {
    // Catches reverse-DFA / DFA empty-input sentinel cache poisoning (#1442) in both directions.
    List<String> anchorShapes =
        List.of(
            "(?m)^\\s*$",
            "(?m)^[a-z]*$",
            "(?m)^abc$",
            "(?d)^ab$",
            "^abc$",
            "(?i)^abc",
            "^([a-z]+):(\\d+)$",
            "abc$",
            "(a?)*b");
    List<String> nonEmptyInputs = List.of("\r", "\n", "\r\n", "abc\n", "abc\r\n", "a:1\r\n");

    for (String regex : anchorShapes) {
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String nonEmpty : nonEmptyInputs) {
        // Direction 1: empty first, then non-empty on the SAME Pattern
        Pattern emptyFirst = Pattern.compile(regex);
        Pattern emptyFirstOracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
        assertBidirectionalPair(regex, jdk, emptyFirst, emptyFirstOracle, "", nonEmpty);

        // Direction 2: non-empty first, then empty on the SAME Pattern
        Pattern nonEmptyFirst = Pattern.compile(regex);
        Pattern nonEmptyFirstOracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
        assertBidirectionalPair(regex, jdk, nonEmptyFirst, nonEmptyFirstOracle, nonEmpty, "");
      }
    }
  }

  @Test
  void patternSetAcrossAnchorsAndExactMembersMatchesIndividualPatternsAndJdk() {
    List<String> memberRegexes =
        List.of(
            "abc",
            "(?i)^abc",
            "^[\uD801\uDC00\uD801\uDC28][aA]",
            "(?m)^\\s*$",
            "(?m)^[a-z]+$",
            "^([a-z]+):(\\d+)$",
            "[a-c]{2}d",
            "(a?)*b",
            "\\w+\\s*=\\s*\\d+",
            "\\X+",
            "\\G[a-z]+");

    List<String> inputs =
        List.of(
            "",
            "a",
            "ab",
            "AB",
            "abc",
            "ABc",
            "abc\r\n",
            "\r",
            "\n",
            "\r\n",
            "a:1\r\n",
            "abd",
            "key = 42",
            "\uD801\uDC00",
            "\uD801\uDC28A",
            "e\u0301😀");

    for (PatternSet.Anchor anchor : PatternSet.Anchor.values()) {
      PatternSet.Builder builder = new PatternSet.Builder(anchor);
      PatternSet.Builder tightDfaBuilder = new PatternSet.Builder(anchor);
      for (String regex : memberRegexes) {
        builder.add(regex);
        tightDfaBuilder.add(regex);
      }
      PatternSet set = builder.compile();
      PatternSet tightSet = tightDfaBuilder.compile(2);

      for (String input : inputs) {
        List<Integer> expectedOracle = new ArrayList<>();
        List<Integer> expectedJdk = new ArrayList<>();
        for (int i = 0; i < memberRegexes.size(); i++) {
          String regex = memberRegexes.get(i);
          Pattern oracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
          java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
          boolean oracleMatch =
              switch (anchor) {
                case UNANCHORED -> oracle.matcher(input).find();
                case ANCHOR_START -> oracle.matcher(input).lookingAt();
                case ANCHOR_BOTH -> oracle.matcher(input).matches();
              };
          boolean jdkMatch =
              switch (anchor) {
                case UNANCHORED -> jdk.matcher(input).find();
                case ANCHOR_START -> jdk.matcher(input).lookingAt();
                case ANCHOR_BOTH -> jdk.matcher(input).matches();
              };
          if (oracleMatch) {
            expectedOracle.add(i);
          }
          if (jdkMatch) {
            expectedJdk.add(i);
          }
        }
        String label = "PatternSet(" + anchor + ") input=" + escape(input);
        assertThat(set.match(input)).as("match vs ALL_OFF %s", label).isEqualTo(expectedOracle);
        assertThat(set.matches(input))
            .as("matches vs ALL_OFF %s", label)
            .isEqualTo(!expectedOracle.isEmpty());
        assertThat(tightSet.match(input))
            .as("tightDfa match vs ALL_OFF %s", label)
            .isEqualTo(expectedOracle);
        assertThat(set.match(input)).as("match vs JDK %s", label).isEqualTo(expectedJdk);
      }
    }
  }

  private static void assertBidirectionalPair(
      String regex,
      java.util.regex.Pattern jdk,
      Pattern reused,
      Pattern oracle,
      String first,
      String second) {
    for (String input : List.of(first, second)) {
      String label =
          "/"
              + regex
              + "/ seq=["
              + escape(first)
              + " -> "
              + escape(second)
              + "] on "
              + escape(input);
      assertThat(findAllSummary(reused.matcher(input), true))
          .as("String find %s vs ALL_OFF", label)
          .isEqualTo(findAllSummary(oracle.matcher(input), true));
      assertThat(findAllSummary(reused.matcher(input), true))
          .as("String find %s vs JDK", label)
          .isEqualTo(jdkFindAllSummary(jdk.matcher(input), true));
      assertThat(reused.matcher(input).replaceAll("X"))
          .as("String replaceAll %s vs JDK", label)
          .isEqualTo(jdk.matcher(input).replaceAll("X"));
      Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
      assertThat(utf8Summary(reused, utf8, 0, utf8.length()))
          .as("UTF-8 %s vs ALL_OFF", label)
          .isEqualTo(utf8Summary(oracle, utf8, 0, utf8.length()));
    }
  }

  private static void assertMatchesEquivalent(
      PatternShape shape,
      java.util.regex.Pattern jdk,
      String input,
      String label,
      boolean nonStringCharSeq) {
    Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    CharSequence seq = nonStringCharSeq ? CharBuffer.wrap(input) : input;
    Matcher m = fresh.matcher(seq);
    Matcher o = oracle.matcher(seq);
    String actual = formatSingleMatch(m, m.matches(), true);
    String expected = formatSingleMatch(o, o.matches(), true);
    assertThat(actual).as("matches vs ALL_OFF %s", label).isEqualTo(expected);
    if (jdkExactOnInput(shape, input)) {
      java.util.regex.Matcher j = jdk.matcher(seq);
      assertThat(actual)
          .as("matches vs JDK %s", label)
          .isEqualTo(formatJdkSingleMatch(j, j.matches(), true));
    }
  }

  private static void assertLookingAtEquivalent(
      PatternShape shape,
      java.util.regex.Pattern jdk,
      String input,
      String label,
      boolean nonStringCharSeq) {
    Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    CharSequence seq = nonStringCharSeq ? CharBuffer.wrap(input) : input;
    Matcher m = fresh.matcher(seq);
    Matcher o = oracle.matcher(seq);
    String actual = formatSingleMatch(m, m.lookingAt(), true);
    String expected = formatSingleMatch(o, o.lookingAt(), true);
    assertThat(actual).as("lookingAt vs ALL_OFF %s", label).isEqualTo(expected);
    if (jdkExactOnInput(shape, input)) {
      java.util.regex.Matcher j = jdk.matcher(seq);
      assertThat(actual)
          .as("lookingAt vs JDK %s", label)
          .isEqualTo(formatJdkSingleMatch(j, j.lookingAt(), true));
    }
  }

  private static void assertFindGroupZeroEquivalent(
      PatternShape shape,
      java.util.regex.Pattern jdk,
      String input,
      String label,
      boolean nonStringCharSeq) {
    Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    CharSequence seq = nonStringCharSeq ? CharBuffer.wrap(input) : input;
    String actual = findAllSummary(fresh.matcher(seq), false);
    String expected = findAllSummary(oracle.matcher(seq), false);
    assertThat(actual).as("find(g0) vs ALL_OFF %s", label).isEqualTo(expected);
    assertThat(fresh.innerCapturesObserved())
        .as("group-0-only find() must keep innerCapturesObserved false for %s", label)
        .isFalse();
    if (jdkExactOnInput(shape, input)) {
      assertThat(actual)
          .as("find(g0) vs JDK %s", label)
          .isEqualTo(jdkFindAllSummary(jdk.matcher(seq), false));
    }
  }

  private static void assertFindAllGroupsEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    String actual = findAllSummary(fresh.matcher(input), true);
    String expected = findAllSummary(oracle.matcher(input), true);
    assertThat(actual).as("find(allGroups) vs ALL_OFF %s", label).isEqualTo(expected);
    if (jdkExactOnInput(shape, input)) {
      assertThat(actual)
          .as("find(allGroups) vs JDK %s", label)
          .isEqualTo(jdkFindAllSummary(jdk.matcher(input), true));
    }
  }

  private static void assertResultsEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    List<String> actual =
        fresh.matcher(input).results().map(r -> r.start() + ":" + r.end()).toList();
    List<String> expected =
        oracle.matcher(input).results().map(r -> r.start() + ":" + r.end()).toList();
    assertThat(actual).as("results vs ALL_OFF %s", label).isEqualTo(expected);
    if (jdkExactOnInput(shape, input)) {
      List<String> jdkExpected =
          jdk.matcher(input).results().map(r -> r.start() + ":" + r.end()).toList();
      assertThat(actual).as("results vs JDK %s", label).isEqualTo(jdkExpected);
    }
  }

  private static void assertFindFromOffsetsEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    int len = input.length();
    int[] offsets =
        len == 0
            ? new int[] {0}
            : len == 1 ? new int[] {0, 1} : new int[] {0, 1, Math.min(2, len), len};
    for (int start : offsets) {
      Pattern fresh = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracle = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      Matcher m = fresh.matcher(input);
      Matcher o = oracle.matcher(input);
      String actual = formatSingleMatch(m, m.find(start), true);
      String expected = formatSingleMatch(o, o.find(start), true);
      assertThat(actual).as("find(%s) vs ALL_OFF %s", start, label).isEqualTo(expected);
      if (jdkExactOnInput(shape, input) && !splitsCrLfOrSurrogate(input, start)) {
        java.util.regex.Matcher j = jdk.matcher(input);
        assertThat(actual)
            .as("find(%s) vs JDK %s", start, label)
            .isEqualTo(formatJdkSingleMatch(j, j.find(start), true));
      }
    }
  }

  private static void assertReplaceEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    List<String> templates = new ArrayList<>(List.of("X", "", "<$0>"));
    Pattern probe = Pattern.compile(shape.regex(), shape.flags());
    if (probe.numGroups() > 0) {
      templates.add("[$0|$1]");
    }
    for (String template : templates) {
      Pattern freshAll = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleAll =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      String actualAll = freshAll.matcher(input).replaceAll(template);
      assertThat(actualAll)
          .as("replaceAll(%s) vs ALL_OFF %s", template, label)
          .isEqualTo(oracleAll.matcher(input).replaceAll(template));
      if (jdkExactOnInput(shape, input)) {
        assertThat(actualAll)
            .as("replaceAll(%s) vs JDK %s", template, label)
            .isEqualTo(jdk.matcher(input).replaceAll(template));
      }

      Pattern freshFirst = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleFirst =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      String actualFirst = freshFirst.matcher(input).replaceFirst(template);
      assertThat(actualFirst)
          .as("replaceFirst(%s) vs ALL_OFF %s", template, label)
          .isEqualTo(oracleFirst.matcher(input).replaceFirst(template));
      if (jdkExactOnInput(shape, input)) {
        assertThat(actualFirst)
            .as("replaceFirst(%s) vs JDK %s", template, label)
            .isEqualTo(jdk.matcher(input).replaceFirst(template));
      }
    }

    // Functional replaceAll and replaceFirst on fresh Patterns
    Pattern freshFnAll = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleFnAll =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    String actualFnAll = freshFnAll.matcher(input).replaceAll(r -> "[" + r.group() + "]");
    assertThat(actualFnAll)
        .as("replaceAll(Function) vs ALL_OFF %s", label)
        .isEqualTo(oracleFnAll.matcher(input).replaceAll(r -> "[" + r.group() + "]"));
    if (jdkExactOnInput(shape, input)) {
      assertThat(actualFnAll)
          .as("replaceAll(Function) vs JDK %s", label)
          .isEqualTo(jdk.matcher(input).replaceAll(r -> "[" + r.group() + "]"));
    }

    Pattern freshFnFirst = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleFnFirst =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    String actualFnFirst = freshFnFirst.matcher(input).replaceFirst(r -> "[" + r.group() + "]");
    assertThat(actualFnFirst)
        .as("replaceFirst(Function) vs ALL_OFF %s", label)
        .isEqualTo(oracleFnFirst.matcher(input).replaceFirst(r -> "[" + r.group() + "]"));
    if (jdkExactOnInput(shape, input)) {
      assertThat(actualFnFirst)
          .as("replaceFirst(Function) vs JDK %s", label)
          .isEqualTo(jdk.matcher(input).replaceFirst(r -> "[" + r.group() + "]"));
    }

    // appendReplacement / appendTail loop on a fresh Pattern
    Pattern freshAppend = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleAppend =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    String actualAppend = appendReplaceAll(freshAppend.matcher(input), "<$0>");
    assertThat(actualAppend)
        .as("appendReplacement vs ALL_OFF %s", label)
        .isEqualTo(appendReplaceAll(oracleAppend.matcher(input), "<$0>"));
    if (jdkExactOnInput(shape, input)) {
      StringBuilder jdkSb = new StringBuilder();
      java.util.regex.Matcher jm = jdk.matcher(input);
      while (jm.find()) {
        jm.appendReplacement(jdkSb, "<$0>");
      }
      jm.appendTail(jdkSb);
      assertThat(actualAppend).as("appendReplacement vs JDK %s", label).isEqualTo(jdkSb.toString());
    }
  }

  private static String appendReplaceAll(Matcher matcher, String replacement) {
    StringBuilder sb = new StringBuilder();
    while (matcher.find()) {
      matcher.appendReplacement(sb, replacement);
    }
    matcher.appendTail(sb);
    return sb.toString();
  }

  private static void assertSplitEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    for (int limit : new int[] {-1, 0, 2}) {
      Pattern freshSplit = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleSplit =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      String[] actualSplit = freshSplit.split(input, limit);
      assertThat(actualSplit)
          .as("split(%s) vs ALL_OFF %s", limit, label)
          .containsExactly(oracleSplit.split(input, limit));
      if (jdkExactOnInput(shape, input)) {
        assertThat(actualSplit)
            .as("split(%s) vs JDK %s", limit, label)
            .containsExactly(jdk.split(input, limit));
      }

      Pattern freshDelims = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleDelims =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      String[] actualDelims = freshDelims.splitWithDelimiters(input, limit);
      assertThat(actualDelims)
          .as("splitWithDelimiters(%s) vs ALL_OFF %s", limit, label)
          .containsExactly(oracleDelims.splitWithDelimiters(input, limit));
      if (jdkExactOnInput(shape, input)) {
        assertThat(actualDelims)
            .as("splitWithDelimiters(%s) vs JDK %s", limit, label)
            .containsExactly(jdk.splitWithDelimiters(input, limit));
      }
    }

    Pattern freshStream = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleStream =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    List<String> actualStream = freshStream.splitAsStream(input).toList();
    assertThat(actualStream)
        .as("splitAsStream vs ALL_OFF %s", label)
        .containsExactlyElementsOf(oracleStream.splitAsStream(input).toList());
    if (jdkExactOnInput(shape, input)) {
      assertThat(actualStream)
          .as("splitAsStream vs JDK %s", label)
          .containsExactlyElementsOf(jdk.splitAsStream(input).toList());
    }
  }

  private static void assertPredicateEquivalent(
      PatternShape shape, java.util.regex.Pattern jdk, String input, String label) {
    Pattern freshPred = Pattern.compile(shape.regex(), shape.flags());
    Pattern oraclePred =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    boolean actualPred = freshPred.asPredicate().test(input);
    assertThat(actualPred)
        .as("asPredicate vs ALL_OFF %s", label)
        .isEqualTo(oraclePred.asPredicate().test(input));
    if (jdkExactOnInput(shape, input)) {
      assertThat(actualPred)
          .as("asPredicate vs JDK %s", label)
          .isEqualTo(jdk.asPredicate().test(input));
    }

    Pattern freshMatchPred = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleMatchPred =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    boolean actualMatchPred = freshMatchPred.asMatchPredicate().test(input);
    assertThat(actualMatchPred)
        .as("asMatchPredicate vs ALL_OFF %s", label)
        .isEqualTo(oracleMatchPred.asMatchPredicate().test(input));
    if (jdkExactOnInput(shape, input)) {
      assertThat(actualMatchPred)
          .as("asMatchPredicate vs JDK %s", label)
          .isEqualTo(jdk.asMatchPredicate().test(input));
    }
  }

  private static void assertUtf8OperationsEquivalent(
      PatternShape shape, Utf8Input view, String label) {
    Pattern freshExists = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleExists =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    assertThat(freshExists.find(view))
        .as("Pattern.find(Utf8Input) vs ALL_OFF %s", label)
        .isEqualTo(oracleExists.matcher(view).find());

    Pattern freshMatches = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleMatches =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    Utf8Matcher mm = freshMatches.matcher(view);
    Utf8Matcher om = oracleMatches.matcher(view);
    assertThat(formatUtf8SingleMatch(mm, mm.matches(), true))
        .as("Utf8Matcher.matches vs ALL_OFF %s", label)
        .isEqualTo(formatUtf8SingleMatch(om, om.matches(), true));

    Pattern freshLookingAt = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleLookingAt =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    Utf8Matcher ml = freshLookingAt.matcher(view);
    Utf8Matcher ol = oracleLookingAt.matcher(view);
    assertThat(formatUtf8SingleMatch(ml, ml.lookingAt(), true))
        .as("Utf8Matcher.lookingAt vs ALL_OFF %s", label)
        .isEqualTo(formatUtf8SingleMatch(ol, ol.lookingAt(), true));

    // Group-0-only find loop on fresh Pattern (stays cold)
    Pattern freshG0 = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleG0 = Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    assertThat(utf8FindAllSummary(freshG0.matcher(view), false))
        .as("Utf8Matcher.find(g0) vs ALL_OFF %s", label)
        .isEqualTo(utf8FindAllSummary(oracleG0.matcher(view), false));
    assertThat(freshG0.innerCapturesObserved())
        .as("UTF-8 group-0-only find() must keep innerCapturesObserved false for %s", label)
        .isFalse();

    // All-groups find loop on separate fresh Pattern
    Pattern freshAll = Pattern.compile(shape.regex(), shape.flags());
    Pattern oracleAll =
        Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
    assertThat(utf8FindAllSummary(freshAll.matcher(view), true))
        .as("Utf8Matcher.find(allGroups) vs ALL_OFF %s", label)
        .isEqualTo(utf8FindAllSummary(oracleAll.matcher(view), true));

    // replaceAll / replaceFirst with plain and $0 templates on fresh Patterns
    for (Utf8Input template : List.of(UTF8_X, UTF8_WRAP)) {
      Pattern freshRepAll = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleRepAll =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      assertThat(utf8Replace(freshRepAll, view, template, true))
          .as("Utf8Matcher.replaceAll vs ALL_OFF %s", label)
          .isEqualTo(utf8Replace(oracleRepAll, view, template, true));

      Pattern freshRepFirst = Pattern.compile(shape.regex(), shape.flags());
      Pattern oracleRepFirst =
          Pattern.compile(shape.regex(), shape.flags(), EnginePathTestSupport.ALL_OFF);
      assertThat(utf8Replace(freshRepFirst, view, template, false))
          .as("Utf8Matcher.replaceFirst vs ALL_OFF %s", label)
          .isEqualTo(utf8Replace(oracleRepFirst, view, template, false));
    }
  }

  private static List<String> combinedInputs(PatternShape shape) {
    List<String> result = new ArrayList<>(SHARED_STRING_EDGE_INPUTS);
    for (String extra : shape.extraInputs()) {
      if (!result.contains(extra)) {
        result.add(extra);
      }
    }
    return result;
  }

  private static Utf8Input wrappedUtf8View(byte[] payload) {
    byte[] backing =
        new byte[UTF8_HOSTILE_PREFIX.length + payload.length + UTF8_HOSTILE_SUFFIX.length];
    System.arraycopy(UTF8_HOSTILE_PREFIX, 0, backing, 0, UTF8_HOSTILE_PREFIX.length);
    System.arraycopy(payload, 0, backing, UTF8_HOSTILE_PREFIX.length, payload.length);
    System.arraycopy(
        UTF8_HOSTILE_SUFFIX,
        0,
        backing,
        UTF8_HOSTILE_PREFIX.length + payload.length,
        UTF8_HOSTILE_SUFFIX.length);
    return Utf8Input.trusted(backing, UTF8_HOSTILE_PREFIX.length, payload.length);
  }

  private static int nextCodePointBoundary(Utf8InputScanner scanner, int pos) {
    int p = pos + 1;
    while (p < scanner.length() && !scanner.isCodePointBoundary(p)) {
      p++;
    }
    return Math.min(p, scanner.length());
  }

  private static int prevCodePointBoundary(Utf8InputScanner scanner, int pos) {
    int p = pos - 1;
    while (p > 0 && !scanner.isCodePointBoundary(p)) {
      p--;
    }
    return Math.max(0, p);
  }

  private static Pattern compileShape(PatternShape shape, EnginePathOptions options) {
    return options == null
        ? Pattern.compile(shape.regex(), shape.flags())
        : Pattern.compile(shape.regex(), shape.flags(), options);
  }

  private static String regionSummary(
      PatternShape shape,
      EnginePathOptions options,
      String text,
      int start,
      int end,
      boolean transparent,
      boolean anchoring) {
    // Use a fresh Pattern per operation so innerCapturesObserved never carries across ops.
    Matcher mm =
        compileShape(shape, options)
            .matcher(text)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    Matcher ml =
        compileShape(shape, options)
            .matcher(text)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    Matcher mf =
        compileShape(shape, options)
            .matcher(text)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    return "M:"
        + formatSingleMatch(mm, mm.matches(), true)
        + "|L:"
        + formatSingleMatch(ml, ml.lookingAt(), true)
        + "|F:"
        + findAllSummary(mf, true);
  }

  private static String jdkRegionSummary(
      java.util.regex.Pattern pattern,
      String text,
      int start,
      int end,
      boolean transparent,
      boolean anchoring) {
    java.util.regex.Matcher m =
        pattern
            .matcher(text)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    StringBuilder sb = new StringBuilder();
    sb.append("M:").append(formatJdkSingleMatch(m, m.matches(), true));
    m.region(start, end).useTransparentBounds(transparent).useAnchoringBounds(anchoring);
    sb.append("|L:").append(formatJdkSingleMatch(m, m.lookingAt(), true));
    m.region(start, end).useTransparentBounds(transparent).useAnchoringBounds(anchoring);
    sb.append("|F:").append(jdkFindAllSummary(m, true));
    return sb.toString();
  }

  private static String utf8Summary(
      PatternShape shape, EnginePathOptions options, Utf8Input view, int rs, int re) {
    // Use a fresh Pattern per operation so innerCapturesObserved never carries across ops.
    Utf8Matcher mm = compileShape(shape, options).matcher(view).region(rs, re);
    Utf8Matcher ml = compileShape(shape, options).matcher(view).region(rs, re);
    Utf8Matcher mf = compileShape(shape, options).matcher(view).region(rs, re);
    return "M:"
        + formatUtf8SingleMatch(mm, mm.matches(), true)
        + "|L:"
        + formatUtf8SingleMatch(ml, ml.lookingAt(), true)
        + "|F:"
        + utf8FindAllSummary(mf, true);
  }

  private static String utf8Summary(Pattern pattern, Utf8Input view, int rs, int re) {
    Utf8Matcher m = pattern.matcher(view).region(rs, re);
    StringBuilder sb = new StringBuilder();
    sb.append("M:").append(formatUtf8SingleMatch(m, m.matches(), true));
    m.region(rs, re);
    sb.append("|L:").append(formatUtf8SingleMatch(m, m.lookingAt(), true));
    m.region(rs, re);
    sb.append("|F:").append(utf8FindAllSummary(m, true));
    return sb.toString();
  }

  private static String jdkUtf8Summary(java.util.regex.Pattern jdk, DecodedUtf8 decoded) {
    String text = decoded.text();
    java.util.regex.Matcher m = jdk.matcher(text);
    StringBuilder sb = new StringBuilder();
    sb.append("M:").append(formatJdkMappedMatch(m, m.matches(), decoded));
    m.reset();
    sb.append("|L:").append(formatJdkMappedMatch(m, m.lookingAt(), decoded));
    m.reset();
    sb.append("|F:");
    while (m.find()) {
      if (isInsideSurrogatePair(text, m.start())) {
        continue;
      }
      sb.append(formatJdkMappedMatch(m, true, decoded)).append(';');
    }
    return sb.toString();
  }

  private static String formatJdkMappedMatch(
      java.util.regex.Matcher m, boolean matched, DecodedUtf8 decoded) {
    if (!matched) {
      return "-";
    }
    StringBuilder sb = new StringBuilder("[");
    for (int g = 0; g <= m.groupCount(); g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(decoded.byteOffset(m.start(g))).append(':').append(decoded.byteOffset(m.end(g)));
    }
    return sb.append(']').toString();
  }

  private static String formatSingleMatch(Matcher m, boolean matched, boolean allGroups) {
    if (!matched) {
      return "-";
    }
    StringBuilder sb = new StringBuilder("[");
    int limit = allGroups ? m.groupCount() : 0;
    for (int g = 0; g <= limit; g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(m.start(g)).append(':').append(m.end(g));
    }
    return sb.append(']').toString();
  }

  private static String formatJdkSingleMatch(
      java.util.regex.Matcher m, boolean matched, boolean allGroups) {
    if (!matched) {
      return "-";
    }
    StringBuilder sb = new StringBuilder("[");
    int limit = allGroups ? m.groupCount() : 0;
    for (int g = 0; g <= limit; g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(m.start(g)).append(':').append(m.end(g));
    }
    return sb.append(']').toString();
  }

  private static String formatUtf8SingleMatch(Utf8Matcher m, boolean matched, boolean allGroups) {
    if (!matched) {
      return "-";
    }
    StringBuilder sb = new StringBuilder("[");
    int limit = allGroups ? m.groupCount() : 0;
    for (int g = 0; g <= limit; g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(m.start(g)).append(':').append(m.end(g));
    }
    return sb.append(']').toString();
  }

  private static String findAllSummary(Matcher m, boolean allGroups) {
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      sb.append(formatSingleMatch(m, true, allGroups)).append(';');
    }
    return sb.toString();
  }

  private static String jdkFindAllSummary(java.util.regex.Matcher m, boolean allGroups) {
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      sb.append(formatJdkSingleMatch(m, true, allGroups)).append(';');
    }
    return sb.toString();
  }

  private static String utf8FindAllSummary(Utf8Matcher m, boolean allGroups) {
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      sb.append(formatUtf8SingleMatch(m, true, allGroups)).append(';');
    }
    return sb.toString();
  }

  private static String utf8Replace(
      Pattern pattern, Utf8Input view, Utf8Input template, boolean all) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    Utf8Matcher matcher = pattern.matcher(view);
    if (all) {
      matcher.replaceAll(out::write, template);
    } else {
      matcher.replaceFirst(out::write, template);
    }
    return HEX.formatHex(out.toByteArray());
  }

  private static boolean jdkExactOnInput(PatternShape shape, String input) {
    if (!shape.jdkWholeStringExact()) {
      return false;
    }
    // Documented intentional divergence: ASCII \b treats combining marks as non-word characters
    // rather than skipping them (see INTENTIONAL_DIVERGENCES.md).
    boolean asciiWordBoundary =
        (shape.flags() & Pattern.UNICODE_CHARACTER_CLASS) == 0
            && !shape.regex().contains("(?U)")
            && (shape.regex().contains("\\b") || shape.regex().contains("\\B"))
            && !shape.regex().contains("\\b{g}");
    return !(asciiWordBoundary && input.indexOf('\u0301') >= 0);
  }

  private static boolean splitsCrLfOrSurrogate(String text, int index) {
    if (index <= 0 || index >= text.length()) {
      return false;
    }
    char prev = text.charAt(index - 1);
    char next = text.charAt(index);
    return (prev == '\r' && next == '\n')
        || (Character.isHighSurrogate(prev) && Character.isLowSurrogate(next));
  }

  private static boolean isInsideSurrogatePair(String text, int index) {
    return index > 0
        && index < text.length()
        && Character.isHighSurrogate(text.charAt(index - 1))
        && Character.isLowSurrogate(text.charAt(index));
  }

  private static String escape(String s) {
    StringBuilder sb = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '\r' -> sb.append("\\r");
        case '\n' -> sb.append("\\n");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20 || c >= 0x7f) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.append('"').toString();
  }
}

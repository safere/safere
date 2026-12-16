// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests that patterns whose groups are all fixed offsets from group zero keep the literal,
 * literal-alternation, and ShiftDfa runners, and that their lazily derived captures agree with
 * capture engines and {@link java.util.regex.Pattern} across String, regions, and UTF-8.
 */
@DisabledForCrosscheck("uses package-private runners and engine-path options")
class DerivableCaptureFastPathTest {

  /** Disables the runners under test and derivation, so captures come from capture engines. */
  private static final EnginePathOptions ENGINE_ORACLE =
      EnginePathOptions.builder()
          .literalFastPaths(false)
          .shiftDfa(false)
          .fixedOffsetCaptures(false)
          .build();

  private static final List<String> LITERAL_PATTERNS =
      List.of(
          "(hello)",
          "he(ll)o",
          "(he)(llo)",
          "((hello))",
          "(?:(hel)lo)",
          "()",
          "(id:)",
          "^(id:)",
          "(?i)(hello)",
          "(?i)(k)x",
          "(?iu)x(k)",
          "(é)x",
          "(\uD83D\uDE00)x");

  private static final List<String> ALTERNATION_PATTERNS =
      List.of("(foo|bar)", "((foo|bar))", "(foo|bar|baz|qux)", "(?:(foo|barbaz))");

  private static final List<String> SHIFT_DFA_PATTERNS =
      List.of("([a-z]{3})-(\\d{2})", "x([0-9]+)y", "(ab|cd)e", "([a-c]+)", "(a)(b)c?");

  /** Patterns with a group that is not a fixed offset in some representation. */
  private static final List<String> NON_DERIVABLE_PATTERNS =
      List.of(
          "(f)oo|bar",
          "(foo)|(bar)",
          "(?iu)\u00DF(a)\u00DF",
          "(?iu)k(a)k",
          "\\uFFFD(a)\\uFFFD",
          "([a-z])?-\\d",
          "(a)+b",
          "([a-z]+)([0-9]+)");

  private static final List<String> STRING_INPUTS =
      List.of(
          "",
          "hello",
          "xhellox hello",
          "HeLLo hello",
          "id:x id:",
          "kx Kx \u212Ax",
          "éx \uD83D\uDE00x",
          "foo",
          "barbaz",
          "foo bar baz qux barbaz",
          "abc-12",
          "xyz-99 abc-12",
          "x123y",
          "xy x9y",
          "abe",
          "cde",
          "abcab",
          "ab",
          "abc",
          "ffoo fbar");

  private static List<String> allPatterns() {
    List<String> all = new ArrayList<>();
    all.addAll(LITERAL_PATTERNS);
    all.addAll(ALTERNATION_PATTERNS);
    all.addAll(SHIFT_DFA_PATTERNS);
    all.addAll(NON_DERIVABLE_PATTERNS);
    return all;
  }

  @ParameterizedTest
  @ValueSource(strings = {"(hello)", "he(ll)o", "(he)(llo)", "((hello))", "()", "^(id:)"})
  void capturedLiteralsUseLiteralRunner(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.fixedOffsetCaptures().derivableInBoth()).isTrue();
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(pattern.preparedMatchRunner(true)).isInstanceOf(Matcher.LiteralPreparedRunner.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"(foo|bar)", "((foo|bar))", "(foo|bar|baz|qux)", "(?:(foo|barbaz))"})
  void capturedLiteralAlternationsUseLiteralAlternationRunner(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.startPlan())
        .isInstanceOf(MultiAnchorDescriptor.StartPlan.MultiLiteral.class);
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
    assertThat(pattern.preparedMatchRunner(true))
        .isInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"([a-z]{3})-(\\d{2})", "x([0-9]+)y", "(ab|cd)e", "([a-c]+)", "(a)(b)c?"})
  void capturedShiftDfaPatternsUseShiftDfaRunner(String regex) {
    Pattern pattern = Pattern.compile(regex);
    Matcher.PreparedMatchRunner runner = pattern.preparedMatchRunner(false);
    if (runner instanceof Matcher.ReverseInnerPreparedRunner reverseInner) {
      // find() may use the reverse-inner search; matches() still reaches ShiftDfa.
      runner = reverseInner.fallback();
    }
    assertThat(runner).isInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);
    assertThat(pattern.shiftDfa()).isNotNull();
  }

  @Test
  void capturedLiteralWithoutLiteralFastPathsUsesShiftDfa() {
    Pattern pattern =
        Pattern.compile("(hello)", 0, EnginePathOptions.builder().literalFastPaths(false).build());
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);
    Matcher matcher = pattern.matcher("hello");
    assertThat(matcher.matches()).isTrue();
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.ShiftDfaPreparedRunner.class);
    assertThat(matcher.group(1)).isEqualTo("hello");
  }

  @Test
  void nonDerivableCapturesKeepCaptureEngines() {
    // A group inside one alternative does not participate in every match.
    Pattern alternativeGroup = Pattern.compile("(f)oo|bar");
    assertThat(alternativeGroup.preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
    Pattern groupPerAlternative = Pattern.compile("(foo)|(bar)");
    assertThat(groupPerAlternative.preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);

    // Derivable in UTF-16 only: k folds to the three-byte U+212A in UTF-8, and an invalid UTF-8
    // byte decodes to a one-byte U+FFFD. One runner serves both representations.
    for (String regex : List.of("(?iu)k(a)k", "\\uFFFD(a)\\uFFFD")) {
      Pattern utf16Only = Pattern.compile(regex);
      assertThat(utf16Only.fixedOffsetCaptures().derivable(false)).as("/%s/", regex).isTrue();
      assertThat(utf16Only.fixedOffsetCaptures().derivable(true)).as("/%s/", regex).isFalse();
      assertThat(utf16Only.preparedMatchRunner(false))
          .as("/%s/", regex)
          .isNotInstanceOf(Matcher.LiteralPreparedRunner.class);
      assertThat(utf16Only.preparedMatchRunner(true))
          .as("/%s/", regex)
          .isNotInstanceOf(Matcher.LiteralPreparedRunner.class);
      assertThat(utf16Only.shiftDfa()).as("/%s/", regex).isNull();
    }

    for (String regex : List.of("([a-z])?-\\d", "(a)+b", "([a-z]+)([0-9]+)")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.preparedMatchRunner(false))
          .as("/%s/", regex)
          .isNotInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);
      assertThat(pattern.shiftDfa()).as("/%s/", regex).isNull();
    }
  }

  @Test
  void startAnchoredShiftDfaCaptureKeepsForwardDfaLazy() throws ReflectiveOperationException {
    // find() runs OnePass for the wrapped runner, so compiling must not prepare the forward DFA.
    Pattern pattern = Pattern.compile("^([a-z]{3})-(\\d{2})");
    Matcher.PreparedMatchRunner runner = pattern.preparedMatchRunner(false);
    assertThat(runner).isInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);
    assertThat(((Matcher.LazyShiftDfaPreparedRunner) runner).fallback())
        .isInstanceOf(Matcher.OnePassAnchoredPreparedRunner.class);
    Field setup = Pattern.class.getDeclaredField("forwardDfaSetup");
    setup.setAccessible(true);
    assertThat(setup.get(pattern)).isNull();

    Matcher matcher = pattern.matcher("abc-12 tail");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(2)).isEqualTo("12");
    assertThat(pattern.matcher("xyz-99").matches()).isTrue();
  }

  @Test
  void mixedOperationsOnOneMatcherKeepCapturesConsistent() {
    String input = "xx hello yy hello zz";
    Pattern pattern = Pattern.compile("he(ll)o");
    java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile("he(ll)o");
    Matcher actual = pattern.matcher(input);
    java.util.regex.Matcher expected = jdkPattern.matcher(input);

    // An unread region find, then matches() and lookingAt() over different bounds.
    actual.region(2, 9);
    expected.region(2, 9);
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    actual.region(3, 8);
    expected.region(3, 8);
    assertThat(actual.matches()).isEqualTo(expected.matches()).isTrue();
    assertSameGroups(actual, expected, "region matches");
    actual.useTransparentBounds(true).region(3, 20);
    expected.useTransparentBounds(true).region(3, 20);
    assertThat(actual.lookingAt()).isEqualTo(expected.lookingAt()).isTrue();
    MatchResult snapshot = actual.toMatchResult();
    assertSameGroups(snapshot, expected, "transparent lookingAt snapshot");

    // Switch to another derivable pattern before reading the previous match's groups.
    actual.reset();
    expected.reset();
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    actual.usePattern(Pattern.compile("(h)(e)llo"));
    expected.usePattern(java.util.regex.Pattern.compile("(h)(e)llo"));
    assertThat(actual.group(2)).isEqualTo(expected.group(2)).isNull();
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    assertSameGroups(actual, expected, "after usePattern");
    assertThat(actual.find()).isEqualTo(expected.find()).isFalse();
  }

  @Test
  void disablingDerivationKeepsCapturedPatternsOffGroupZeroRunners() {
    EnginePathOptions noDerivation = EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    assertThat(Pattern.compile("(hello)", 0, noDerivation).preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(Pattern.compile("(foo|bar)", 0, noDerivation).preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
    Pattern shift = Pattern.compile("([a-z]{3})-(\\d{2})", 0, noDerivation);
    assertThat(shift.preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.LazyShiftDfaPreparedRunner.class);
    assertThat(shift.shiftDfa()).isNull();
  }

  @Test
  void groupZeroRunnersLeaveCapturesUnresolvedUntilRead() {
    Matcher literal = Pattern.compile("x(ll)").matcher("axllb");
    assertThat(literal.find()).isTrue();
    assertThat(literal.start()).isEqualTo(1);
    assertThat(literal.group(1)).isEqualTo("ll");
    assertThat(literal.start(1)).isEqualTo(2);

    Matcher alternation = Pattern.compile("(foo|bar)").matcher("xxbar");
    assertThat(alternation.find()).isTrue();
    assertThat(alternation.group(1)).isEqualTo("bar");
    assertThat(alternation.find()).isFalse();

    Matcher shift = Pattern.compile("([a-z]{3})-(\\d{2})").matcher("abc-12");
    assertThat(shift.matches()).isTrue();
    assertThat(shift.group(1)).isEqualTo("abc");
    assertThat(shift.group(2)).isEqualTo("12");
    assertThat(shift.toMatchResult().group(2)).isEqualTo("12");
    // A failed match clears the result; a repeated match publishes fresh bounds.
    assertThat(shift.reset("abc-1x").matches()).isFalse();
    assertThat(shift.reset("xyz-99").matches()).isTrue();
    assertThat(shift.group(1)).isEqualTo("xyz");
  }

  @Test
  void stringOperationsAgreeWithEngineOracleAndJdk() {
    for (String regex : allPatterns()) {
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (String input : STRING_INPUTS) {
        if (isKnownJdkCaseDivergence(regex)) {
          jdkPattern = null;
        }
        assertStringOperations(regex, jdkPattern, input);
      }
    }
  }

  @Test
  void regionsAgreeWithEngineOracleAndJdk() {
    List<String> inputs =
        List.of("xhellox", "hello", "zfoobarz", "-abc-12-", "abc-12", "xx123yy", "ab\uD83D\uDE00x");
    for (String regex : allPatterns()) {
      java.util.regex.Pattern jdkPattern =
          isKnownJdkCaseDivergence(regex) ? null : java.util.regex.Pattern.compile(regex);
      for (String input : inputs) {
        int len = input.length();
        for (int start = 0; start <= Math.min(2, len); start++) {
          for (int end = Math.max(start, len - 2); end <= len; end++) {
            for (boolean transparent : new boolean[] {false, true}) {
              for (boolean anchoring : new boolean[] {false, true}) {
                assertRegion(regex, jdkPattern, input, start, end, transparent, anchoring);
              }
            }
          }
        }
      }
    }
  }

  @Test
  void utf8OperationsAgreeWithEngineOracle() {
    for (String regex : allPatterns()) {
      for (String text : STRING_INPUTS) {
        byte[] bytes = text.getBytes(UTF_8);
        assertUtf8Operations(regex, bytes);
        if (bytes.length >= 2) {
          int regionStart = nextUtf8Boundary(bytes, 0);
          int regionEnd = prevUtf8Boundary(bytes, bytes.length);
          if (regionStart <= regionEnd) {
            assertUtf8Region(regex, bytes, regionStart, regionEnd);
          }
        }
      }
    }
  }

  @Test
  void utf8MalformedTrustedInputsAgreeWithEngineOracle() {
    List<byte[]> inputs =
        List.of(
            new byte[] {(byte) 0xFF, 'h', 'e', 'l', 'l', 'o', (byte) 0x80},
            new byte[] {'f', 'o', 'o', (byte) 0xC0, 'b', 'a', 'r'},
            new byte[] {'a', 'b', 'c', '-', '1', '2'},
            new byte[] {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD, 'x', '1', 'y', (byte) 0xFE});
    for (String regex : allPatterns()) {
      for (byte[] raw : inputs) {
        Utf8Matcher actual = Pattern.compile(regex).matcher(Utf8Input.trusted(raw));
        Utf8Matcher expected =
            Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(Utf8Input.trusted(raw));
        assertUtf8FindLoop(actual, expected, "trusted /" + regex + "/");
        for (boolean full : new boolean[] {true, false}) {
          Utf8Matcher actualAnchored = Pattern.compile(regex).matcher(Utf8Input.trusted(raw));
          Utf8Matcher expectedAnchored =
              Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(Utf8Input.trusted(raw));
          boolean matched = full ? actualAnchored.matches() : actualAnchored.lookingAt();
          assertThat(matched)
              .as("trusted /%s/ full=%s", regex, full)
              .isEqualTo(full ? expectedAnchored.matches() : expectedAnchored.lookingAt());
          if (matched) {
            assertSameUtf8Groups(actualAnchored, expectedAnchored, "trusted /" + regex + "/");
          }
        }
      }
    }
  }

  @Test
  @Tag("work-counter")
  void readingDerivedCapturesChargesNoWork() {
    String input = ("y".repeat(299) + ":").repeat(6) + "id:" + "y".repeat(200);
    Pattern plain = Pattern.compile("id:");
    Pattern captured = Pattern.compile("(id:)");
    long plainWork =
        WorkCounter.countForTesting(() -> assertThat(plain.matcher(input).find()).isTrue());
    long capturedWork =
        WorkCounter.countForTesting(() -> {
          Matcher matcher = captured.matcher(input);
          assertThat(matcher.find()).isTrue();
          assertThat(matcher.group(1)).isEqualTo("id:");
        });
    assertThat(capturedWork).isEqualTo(plainWork);
  }

  private static void assertStringOperations(
      String regex, java.util.regex.Pattern jdkPattern, String input) {
    String context = "/" + regex + "/ on \"" + input + "\"";
    // Fresh patterns per operation sequence, so sticky capture hints cannot mask cold behavior.
    Matcher actual = Pattern.compile(regex).matcher(input);
    Matcher expected = Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input);
    java.util.regex.Matcher jdk = jdkPattern == null ? null : jdkPattern.matcher(input);
    List<MatchResult> snapshots = new ArrayList<>();
    while (true) {
      boolean found = actual.find();
      assertThat(found).as("find %s", context).isEqualTo(expected.find());
      if (jdk != null) {
        assertThat(found).as("JDK find %s", context).isEqualTo(jdk.find());
      }
      if (!found) {
        break;
      }
      snapshots.add(actual.toMatchResult());
      assertSameGroups(actual, expected, "find " + context);
      if (jdk != null) {
        assertSameGroups(actual, jdk, "JDK find " + context);
      }
    }
    List<MatchResult> expectedSnapshots =
        Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input).results().toList();
    assertThat(snapshots).hasSameSizeAs(expectedSnapshots);
    for (int i = 0; i < snapshots.size(); i++) {
      assertSameGroups(snapshots.get(i), expectedSnapshots.get(i), "snapshot " + context);
    }

    for (boolean full : new boolean[] {true, false}) {
      Matcher actualAnchored = Pattern.compile(regex).matcher(input);
      Matcher expectedAnchored = Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input);
      boolean matched = full ? actualAnchored.matches() : actualAnchored.lookingAt();
      String op = (full ? "matches " : "lookingAt ") + context;
      assertThat(matched)
          .as(op)
          .isEqualTo(full ? expectedAnchored.matches() : expectedAnchored.lookingAt());
      if (jdkPattern != null) {
        java.util.regex.Matcher jdkAnchored = jdkPattern.matcher(input);
        assertThat(matched)
            .as("JDK " + op)
            .isEqualTo(full ? jdkAnchored.matches() : jdkAnchored.lookingAt());
        if (matched) {
          assertSameGroups(actualAnchored, jdkAnchored, "JDK " + op);
        }
      }
      if (matched) {
        assertSameGroups(actualAnchored, expectedAnchored, op);
      }
    }

    String replacement = groupReplacement(Pattern.compile(regex).numGroups());
    String replaced = Pattern.compile(regex).matcher(input).replaceAll(replacement);
    assertThat(replaced)
        .as("replaceAll %s", context)
        .isEqualTo(Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input).replaceAll(replacement));
    if (jdkPattern != null) {
      assertThat(replaced)
          .as("JDK replaceAll %s", context)
          .isEqualTo(jdkPattern.matcher(input).replaceAll(replacement));
    }
    assertThat(Pattern.compile(regex).matcher(input).replaceFirst(replacement))
        .as("replaceFirst %s", context)
        .isEqualTo(
            Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input).replaceFirst(replacement));
    // A group-zero template takes the literal replacement fast path for captured literals.
    for (int limit = 0; limit < 2; limit++) {
      Matcher groupZero = Pattern.compile(regex).matcher(input);
      Matcher groupZeroExpected = Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(input);
      String actualReplaced =
          limit == 0 ? groupZero.replaceAll("<$0>") : groupZero.replaceFirst("<$0>");
      String expectedReplaced =
          limit == 0
              ? groupZeroExpected.replaceAll("<$0>")
              : groupZeroExpected.replaceFirst("<$0>");
      assertThat(actualReplaced).as("group-zero replace %s", context).isEqualTo(expectedReplaced);
    }
    assertThat(
            Pattern.compile(regex)
                .matcher(input)
                .replaceAll(result -> result.group(result.groupCount()) + "|"))
        .as("replaceAll(Function) %s", context)
        .isEqualTo(
            Pattern.compile(regex, 0, ENGINE_ORACLE)
                .matcher(input)
                .replaceAll(result -> result.group(result.groupCount()) + "|"));
  }

  private static void assertRegion(
      String regex,
      java.util.regex.Pattern jdkPattern,
      String input,
      int start,
      int end,
      boolean transparent,
      boolean anchoring) {
    String context =
        String.format(
            "/%s/ on \"%s\" region [%d,%d) transparent=%s anchoring=%s",
            regex, input, start, end, transparent, anchoring);
    boolean splitSurrogate =
        isSplitSurrogateBoundary(input, start) || isSplitSurrogateBoundary(input, end);
    Matcher actual =
        regionMatcher(Pattern.compile(regex), input, start, end, transparent, anchoring);
    Matcher expected =
        regionMatcher(
            Pattern.compile(regex, 0, ENGINE_ORACLE), input, start, end, transparent, anchoring);
    java.util.regex.Matcher jdk =
        jdkPattern == null || splitSurrogate
            ? null
            : jdkPattern
                .matcher(input)
                .region(start, end)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
    while (true) {
      boolean found = actual.find();
      assertThat(found).as("find %s", context).isEqualTo(expected.find());
      if (jdk != null) {
        assertThat(found).as("JDK find %s", context).isEqualTo(jdk.find());
      }
      if (!found) {
        break;
      }
      assertSameGroups(actual, expected, "find " + context);
      if (jdk != null) {
        assertSameGroups(actual, jdk, "JDK find " + context);
      }
    }
    for (boolean full : new boolean[] {true, false}) {
      Matcher actualAnchored =
          regionMatcher(Pattern.compile(regex), input, start, end, transparent, anchoring);
      Matcher expectedAnchored =
          regionMatcher(
              Pattern.compile(regex, 0, ENGINE_ORACLE), input, start, end, transparent, anchoring);
      boolean matched = full ? actualAnchored.matches() : actualAnchored.lookingAt();
      String op = (full ? "matches " : "lookingAt ") + context;
      assertThat(matched)
          .as(op)
          .isEqualTo(full ? expectedAnchored.matches() : expectedAnchored.lookingAt());
      if (matched) {
        assertSameGroups(actualAnchored, expectedAnchored, op);
      }
    }
  }

  private static Matcher regionMatcher(
      Pattern pattern, String input, int start, int end, boolean transparent, boolean anchoring) {
    return pattern
        .matcher(input)
        .region(start, end)
        .useTransparentBounds(transparent)
        .useAnchoringBounds(anchoring);
  }

  private static void assertUtf8Operations(String regex, byte[] bytes) {
    String context = "UTF-8 /" + regex + "/ on " + bytes.length + " bytes";
    Utf8Matcher actual = Pattern.compile(regex).matcher(Utf8Input.validated(bytes));
    Utf8Matcher expected =
        Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(Utf8Input.validated(bytes));
    assertUtf8FindLoop(actual, expected, context);

    for (boolean full : new boolean[] {true, false}) {
      Utf8Matcher actualAnchored = Pattern.compile(regex).matcher(Utf8Input.validated(bytes));
      Utf8Matcher expectedAnchored =
          Pattern.compile(regex, 0, ENGINE_ORACLE).matcher(Utf8Input.validated(bytes));
      boolean matched = full ? actualAnchored.matches() : actualAnchored.lookingAt();
      String op = (full ? "matches " : "lookingAt ") + context;
      assertThat(matched)
          .as(op)
          .isEqualTo(full ? expectedAnchored.matches() : expectedAnchored.lookingAt());
      if (matched) {
        assertSameUtf8Groups(actualAnchored, expectedAnchored, op);
      }
    }

    Utf8Input replacement =
        Utf8Input.validated(groupReplacement(Pattern.compile(regex).numGroups()).getBytes(UTF_8));
    ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
    ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
    Pattern.compile(regex)
        .matcher(Utf8Input.validated(bytes))
        .replaceAll(actualOut::write, replacement);
    Pattern.compile(regex, 0, ENGINE_ORACLE)
        .matcher(Utf8Input.validated(bytes))
        .replaceAll(expectedOut::write, replacement);
    assertThat(actualOut.toByteArray())
        .as("replaceAll %s", context)
        .isEqualTo(expectedOut.toByteArray());
  }

  private static void assertUtf8Region(String regex, byte[] bytes, int start, int end) {
    String context = "UTF-8 region [" + start + "," + end + ") /" + regex + "/";
    Utf8Matcher actual =
        Pattern.compile(regex).matcher(Utf8Input.validated(bytes)).region(start, end);
    Utf8Matcher expected =
        Pattern.compile(regex, 0, ENGINE_ORACLE)
            .matcher(Utf8Input.validated(bytes))
            .region(start, end);
    assertUtf8FindLoop(actual, expected, context);
    for (boolean full : new boolean[] {true, false}) {
      Utf8Matcher actualAnchored =
          Pattern.compile(regex).matcher(Utf8Input.validated(bytes)).region(start, end);
      Utf8Matcher expectedAnchored =
          Pattern.compile(regex, 0, ENGINE_ORACLE)
              .matcher(Utf8Input.validated(bytes))
              .region(start, end);
      boolean matched = full ? actualAnchored.matches() : actualAnchored.lookingAt();
      String op = (full ? "matches " : "lookingAt ") + context;
      assertThat(matched)
          .as(op)
          .isEqualTo(full ? expectedAnchored.matches() : expectedAnchored.lookingAt());
      if (matched) {
        assertSameUtf8Groups(actualAnchored, expectedAnchored, op);
      }
    }
  }

  private static void assertUtf8FindLoop(Utf8Matcher actual, Utf8Matcher expected, String context) {
    while (true) {
      boolean found = actual.find();
      assertThat(found).as("find %s", context).isEqualTo(expected.find());
      if (!found) {
        return;
      }
      assertSameUtf8Groups(actual, expected, "find " + context);
    }
  }

  private static String groupReplacement(int groups) {
    StringBuilder sb = new StringBuilder("<");
    for (int g = 1; g <= groups; g++) {
      sb.append('$').append(g).append('|');
    }
    return sb.append('>').toString();
  }

  private static void assertSameGroups(MatchResult actual, MatchResult expected, String context) {
    assertThat(actual.groupCount()).as(context).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g)).as("%s start(%d)", context, g).isEqualTo(expected.start(g));
      assertThat(actual.end(g)).as("%s end(%d)", context, g).isEqualTo(expected.end(g));
      assertThat(actual.group(g)).as("%s group(%d)", context, g).isEqualTo(expected.group(g));
    }
  }

  private static void assertSameUtf8Groups(
      Utf8Matcher actual, Utf8Matcher expected, String context) {
    assertThat(actual.groupCount()).as(context).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g)).as("%s start(%d)", context, g).isEqualTo(expected.start(g));
      assertThat(actual.end(g)).as("%s end(%d)", context, g).isEqualTo(expected.end(g));
    }
  }

  private static boolean isKnownJdkCaseDivergence(String regex) {
    // JDK's UNICODE_CASE folds U+00DF differently from Unicode simple case folding.
    return regex.contains("\u00DF");
  }

  private static boolean isSplitSurrogateBoundary(String s, int index) {
    return index > 0
        && index < s.length()
        && Character.isHighSurrogate(s.charAt(index - 1))
        && Character.isLowSurrogate(s.charAt(index));
  }

  private static int nextUtf8Boundary(byte[] bytes, int pos) {
    int i = pos + 1;
    while (i < bytes.length && (bytes[i] & 0xC0) == 0x80) {
      i++;
    }
    return i;
  }

  private static int prevUtf8Boundary(byte[] bytes, int pos) {
    int i = pos - 1;
    while (i > 0 && (bytes[i] & 0xC0) == 0x80) {
      i--;
    }
    return i;
  }
}

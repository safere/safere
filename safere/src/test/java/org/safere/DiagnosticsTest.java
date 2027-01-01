// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("match diagnostics are a SafeRE-specific public API")
class DiagnosticsTest {
  private final RecordingDiagnostics diagnostics = new RecordingDiagnostics();

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void continuingAnUnreadFindAttributesOnlyTheNewSearchToDiagnostics() {
    Pattern pattern = Pattern.compile("((a?)*)y");
    Matcher matcher = pattern.matcher("aay");
    assertThat(matcher.find()).isTrue();

    Pattern.setDiagnostics(diagnostics);
    assertThat(matcher.find()).isFalse();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LENGTH);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.forwardDfaSearchCount()).isZero();
        });
  }

  @Test
  void anchoredOnePassUsesTerminalRejectionBeforeScanning() {
    Pattern.setDiagnostics(diagnostics);
    String input = "a".repeat(4096) + "c";
    for (String regex : List.of("^(a)*b$", "^([a-z]+)[0-9]$", "^([a-z]+)END\\z")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.canOnePassPrimary()).as("/%s/", regex).isTrue();
      assertThat(pattern.matcher(input).matches()).isFalse();
      assertThat(pattern.matcher(input).find()).isFalse();
      assertThat(pattern.matcher(input).replaceAll("$1")).isEqualTo(input);
      Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
      assertThat(pattern.matcher(utf8).matches()).isFalse();
      assertThat(pattern.matcher(utf8).find()).isFalse();
      assertThat(operationsFor(pattern))
          .hasSize(5)
          .allSatisfy(event -> {
            assertThat(event.boundaryStrategy())
                .isIn(MatchStrategy.LITERAL, MatchStrategy.CHARACTER_CLASS);
            assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
            assertThat(event.forwardDfaSearchCount()).isZero();
            assertThat(event.auxiliaryStrategies())
                .anyMatch(strategy -> strategy.role() == StrategyRole.REJECT_PREFILTER);
          });
    }
  }

  @Test
  void patternIdentityIsStableAndDistinctWithoutDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    Pattern first = Pattern.compile("abc");
    Pattern second = Pattern.compile("abc");

    long firstId = first.patternId();
    assertThat(firstId).isPositive();
    assertThat(second.patternId()).isPositive().isNotEqualTo(firstId);
    assertThat(first.matcher("abc").matches()).isTrue();
    assertThat(first.patternId()).isEqualTo(firstId);
  }

  @Test
  void deserializedPatternHasANewDiagnosticsIdentity() throws Exception {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    Pattern original = Pattern.compile("(a+)b", Pattern.CASE_INSENSITIVE);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
      output.writeObject(original);
    }

    Pattern restored;
    try (ObjectInputStream input =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      restored = (Pattern) input.readObject();
    }

    assertThat(restored.patternId()).isPositive().isNotEqualTo(original.patternId());
    assertThat(restored.pattern()).isEqualTo(original.pattern());
    assertThat(restored.flags()).isEqualTo(original.flags());
    Pattern.setDiagnostics(diagnostics);
    assertThat(restored.matcher("AAB").matches()).isTrue();
    assertThat(diagnostics.operations)
        .singleElement()
        .satisfies(
            event -> assertThat(event.pattern().patternId()).isEqualTo(restored.patternId()));
  }

  @Test
  void staticAnalysisReportsFeaturesCapabilitiesAndLimitations() {
    Pattern pattern = Pattern.compile("^(?:(a)?)*$");

    PatternAnalysis analysis = pattern.analysis();

    assertThat(analysis.features())
        .contains(
            PatternFeature.CAPTURES,
            PatternFeature.ANCHOR,
            PatternFeature.START_ANCHOR,
            PatternFeature.END_ANCHOR,
            PatternFeature.NULLABLE,
            PatternFeature.NESTED_NULLABLE_QUANTIFIER,
            PatternFeature.PROGRESS_CHECK,
            PatternFeature.CAPTURES_IN_QUANTIFIER);
    assertThat(analysis.capabilities())
        .contains(PatternCapability.DFA_REJECT_PREFILTER, PatternCapability.NFA);
    assertThat(analysis.limitations())
        .contains(
            PatternLimitation.NULLABLE_LOOP_REQUIRES_EXACT_ENGINE,
            PatternLimitation.CAPTURE_PRIORITY_REQUIRES_EXACT_ENGINE);
    assertThat(analysis.captureCount()).isEqualTo(1);
    assertThatThrownBy(() -> analysis.features().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void listenerInstalledAfterCompilationStillReceivesPatternAnalysis() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    Pattern pattern = Pattern.compile("abc");
    long patternId = pattern.patternId();
    Pattern.setDiagnostics(diagnostics);

    assertThat(pattern.matcher("abc").matches()).isTrue();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.pattern().analysis()).isSameAs(pattern.analysis());
          assertThat(event.pattern().patternId()).isEqualTo(patternId);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
          assertThat(event.forwardDfaSearchCount()).isZero();
          assertThat(event.reverseDfaSearchCount()).isZero();
        });
    assertThat(diagnostics.compilations).isEmpty();
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertThat(pattern.patternId()).isEqualTo(patternId);
  }

  @Test
  void asPredicateReportsOneFindOperation() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("[0-9]+x");

    assertThat(pattern.asPredicate().test("ab 12x cd")).isTrue();
    assertThat(pattern.asPredicate().test("ab 12 cd")).isFalse();

    assertThat(operationsFor(pattern))
        .extracting(OperationDiagnostics::operation, OperationDiagnostics::outcome)
        .containsExactly(
            tuple(MatchOperation.FIND, MatchOutcome.MATCH),
            tuple(MatchOperation.FIND, MatchOutcome.NO_MATCH));
  }

  @Test
  void literalAlternationSearchesReportADistinctStrategy() {
    Pattern.setDiagnostics(diagnostics);
    for (String regex : List.of("apple|banana|cherry", "foo|barfoo")) {
      Pattern pattern = Pattern.compile(regex);
      for (String input : List.of("barfoo apple", "xxxxx")) {
        assertThat(pattern.matcher(input).find()).isEqualTo(input.equals("barfoo apple"));
        OperationDiagnostics event = operationsFor(pattern).getLast();
        assertThat(event.boundaryStrategy()).as(regex).isEqualTo(MatchStrategy.LITERAL_ALTERNATION);
        assertThat(event.forwardDfaSearchCount()).isZero();
        assertThat(event.reverseDfaSearchCount()).isZero();
      }
    }
  }

  @Test
  void compilationAndOperationsShareDescriptor() {
    Pattern.setDiagnostics(diagnostics);

    Pattern pattern = Pattern.compile("^GET ([^ ]+)");
    assertThat(pattern.matcher("GET /index").lookingAt()).isTrue();

    PatternCompiledEvent compilation =
        diagnostics.compilations.stream()
            .filter(event -> event.pattern().patternId() == pattern.patternId())
            .findFirst()
            .orElseThrow();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.pattern()).isSameAs(compilation.pattern());
          assertThat(event.operation()).isEqualTo(MatchOperation.LOOKING_AT);
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.ONE_PASS);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });
  }

  @Test
  void capturedLiteralUsesLiteralRunnerWhenCapturesDerivable() {
    Pattern.setDiagnostics(diagnostics);

    Pattern lookingAtPattern = Pattern.compile("(foo)");
    Matcher lookingAtMatcher = lookingAtPattern.matcher("foobar");
    assertThat(lookingAtMatcher.lookingAt()).isTrue();
    OperationDiagnostics lookingAtEvent = operationsFor(lookingAtPattern).getLast();
    assertThat(lookingAtEvent.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
    assertThat(lookingAtEvent.captureMode()).isEqualTo(CaptureMode.DEFERRED);
    assertThat(lookingAtMatcher.group(1)).isEqualTo("foo");

    Pattern foldedUtf8LookingAt = Pattern.compile("(?i)foo");
    assertThat(
            foldedUtf8LookingAt.matcher(Utf8Input.validated("FOObar".getBytes(UTF_8))).lookingAt())
        .isTrue();
    assertThat(operationsFor(foldedUtf8LookingAt).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.ONE_PASS);

    Pattern foldedUtf8Matches = Pattern.compile("(?i)foo");
    assertThat(foldedUtf8Matches.matcher(Utf8Input.validated("FOO".getBytes(UTF_8))).matches())
        .isTrue();
    assertThat(operationsFor(foldedUtf8Matches).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.SHIFT_DFA);

    Pattern foldedUtf8Find = Pattern.compile("(?i)foo");
    assertThat(foldedUtf8Find.matcher(Utf8Input.validated("xxFOO".getBytes(UTF_8))).find())
        .isTrue();
    assertThat(operationsFor(foldedUtf8Find).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.LITERAL);

    // Unicode folding lets "s" match the long s (U+017F), which the ASCII-folding search misses.
    Pattern unicodeFoldedUtf8Find = Pattern.compile("(?iu)errors");
    assertThat(
            unicodeFoldedUtf8Find.matcher(Utf8Input.validated("xxERRORS".getBytes(UTF_8))).find())
        .isTrue();
    assertThat(operationsFor(unicodeFoldedUtf8Find).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.DFA);
  }

  @ParameterizedTest
  @MethodSource("lazyShiftDfaSearchCases")
  void lazyShiftDfaSearchesRetainOnePassFallback(
      String regex, String input, MatchOperation operation, boolean utf8) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.shiftDfaAnalyzed()).isFalse();

    boolean matched;
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      matched = operation == MatchOperation.FIND ? matcher.find() : matcher.lookingAt();
    } else {
      Matcher matcher = pattern.matcher(input);
      matched = operation == MatchOperation.FIND ? matcher.find() : matcher.lookingAt();
    }

    assertThat(matched).isTrue();
    assertThat(operationsFor(pattern).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.ONE_PASS);
    assertThat(pattern.shiftDfaAnalyzed()).isFalse();
  }

  private static Stream<Arguments> lazyShiftDfaSearchCases() {
    Stream.Builder<Arguments> cases = Stream.builder();
    for (boolean utf8 : List.of(false, true)) {
      for (MatchOperation operation : List.of(MatchOperation.FIND, MatchOperation.LOOKING_AT)) {
        cases.add(Arguments.of("^a[é]*", "aéé", operation, utf8));
        cases.add(Arguments.of("^a{9}b?c?", "aaaaaaaaabc", operation, utf8));
        cases.add(Arguments.of("^a[bc]*", "abcbc", operation, utf8));
      }
    }
    return cases.build();
  }

  @Test
  void aFewMatchesBeforeAnAcceleratedTailStayInTheDfa() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("a[^z]*z|a");
    String tail = "b".repeat(16_384);
    String input = "a".repeat(16) + tail;
    Matcher stringMatcher = pattern.matcher(input);
    Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    for (int i = 0; i < 16; i++) {
      assertThat(stringMatcher.find()).isTrue();
      assertThat(utf8Matcher.find()).isTrue();
    }
    assertThat(stringMatcher.find()).isFalse();
    assertThat(utf8Matcher.find()).isFalse();
    assertThat(operationsFor(pattern))
        .noneMatch(event -> event.boundaryStrategy() == MatchStrategy.NFA);

    assertThat(pattern.matcher(input).replaceAll("x")).isEqualTo("x".repeat(16) + tail);
    OperationDiagnostics replacement = operationsFor(pattern).getLast();
    assertThat(replacement.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
    // The first boundary strategy misses later handoffs. As in the find() loop, expect one
    // start-register search per match, and a final start-register search that hands the rest of
    // the input to the forward DFA, which rejects it.
    assertThat(replacement.forwardDfaSearchCount()).isEqualTo(18);
    assertThat(replacement.reverseDfaSearchCount()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"a[^z]*z|a, 4096, false", "a[^z]*z|a, 16384, false", "a.*z|a, 1024, true"})
  void cheapRepeatedScansStayOnThePreparedPath(String regex, int length, boolean utf8) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex);
    String input = "a".repeat(length);
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      for (int i = 0; i < length; i++) {
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.end()).isEqualTo(i + 1);
      }
      assertThat(matcher.find()).isFalse();
    } else {
      Matcher matcher = pattern.matcher(input);
      for (int i = 0; i < length; i++) {
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.end()).isEqualTo(i + 1);
      }
      assertThat(matcher.find()).isFalse();
    }
    assertThat(operationsFor(pattern))
        .noneMatch(event -> event.boundaryStrategy() == MatchStrategy.NFA);
  }

  @ParameterizedTest
  @CsvSource({"a.*z|a, 16384", "a[^z]*z|a, 32768"})
  void memoizedFindPreservesBoundsWithCompactNfaQueues(String regex, int length) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex);
    String input = "a".repeat(length);
    Matcher stringMatcher = pattern.matcher(input);
    Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    for (int i = 0; i < length; i++) {
      assertThat(stringMatcher.find()).isTrue();
      assertThat(stringMatcher.start()).isEqualTo(i);
      assertThat(stringMatcher.end()).isEqualTo(i + 1);
      assertThat(utf8Matcher.find()).isTrue();
      assertThat(utf8Matcher.start()).isEqualTo(i);
      assertThat(utf8Matcher.end()).isEqualTo(i + 1);
    }
    assertThat(stringMatcher.find()).isFalse();
    assertThat(utf8Matcher.find()).isFalse();
    assertThat(pattern.nfaProg(pattern.prog()).didFlatten()).isTrue();
    assertThat(operationsFor(pattern))
        .anyMatch(event -> event.boundaryStrategy() == MatchStrategy.NFA);
  }

  @Test
  void resetDiscardsMemoizedFailuresFromThePreviousInput() {
    Pattern.setDiagnostics(diagnostics);
    int length = 16_384;
    Pattern pattern = Pattern.compile("a.*z|a");
    Matcher matcher = pattern.matcher("a".repeat(length));
    for (int i = 0; i < 128; i++) {
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.end()).isEqualTo(i + 1);
    }
    assertThat(operationsFor(pattern).getLast().boundaryStrategy()).isEqualTo(MatchStrategy.NFA);

    matcher.reset("a".repeat(length - 1) + "z");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isZero();
    assertThat(matcher.end()).isEqualTo(length);
  }

  @ParameterizedTest
  @MethodSource("preparedSearchRetryCases")
  void preparedSearchResumesAfterShortMatchesInsideAFailedTail(
      String regex, String word, boolean region) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex);
    String input = " " + "x".repeat(32) + " " + (word + " ").repeat(1024);
    Matcher matcher = pattern.matcher(input);
    if (region) {
      matcher.region(1, input.length());
    }
    for (int i = 0; i < 1056; i++) {
      assertThat(matcher.find()).isTrue();
    }
    List<OperationDiagnostics> operations = operationsFor(pattern);
    assertThat(operations).anyMatch(event -> event.boundaryStrategy() == MatchStrategy.NFA);
    assertThat(operations.subList(operations.size() - 100, operations.size()))
        .noneMatch(event -> event.boundaryStrategy() == MatchStrategy.NFA);
  }

  static Stream<Arguments> preparedSearchRetryCases() {
    return Stream.of(
        Arguments.of("x[\\w ]*z|x|\\w+", "word", false),
        Arguments.of("(x[\\w ]*z)|x|\\w+", "word", false),
        Arguments.of("x[\\w ]*z|x|\\w+", "word", true),
        Arguments.of("x[\\w ]*z|x|\\w+", "w".repeat(70), false));
  }

  @ParameterizedTest
  @ValueSource(strings = {"R", "<$1$2>"})
  void replacementRecoversBoundsAndCapturesAfterMemoHandoff(String replacement) {
    Pattern.setDiagnostics(diagnostics);
    String regex = "(x[\\w ]*z)|x|(\\w+)";
    Pattern pattern = Pattern.compile(regex);
    String input = "x".repeat(32) + " " + "word ".repeat(1024) + "é word";
    String expected = java.util.regex.Pattern.compile(regex).matcher(input).replaceAll(replacement);
    assertThat(pattern.matcher(input).replaceAll(replacement)).isEqualTo(expected);
    OperationDiagnostics event = operationsFor(pattern).getLast();
    assertThat(event.reverseDfaSearchCount()).isLessThan(100);
  }

  @Test
  void forcedBitStateAndNfaReportTheExactEngine() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions bitStateOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .build();
    Pattern bitState = Pattern.compile("a+b", 0, bitStateOnly);

    assertThat(bitState.matcher("aaab").matches()).isTrue();
    assertThat(operationsFor(bitState).getLast().boundaryStrategy())
        .isEqualTo(MatchStrategy.BIT_STATE);

    EnginePathOptions nfaOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .bitState(false)
            .build();
    Pattern nfa = Pattern.compile("a+b", 0, nfaOnly);

    assertThat(nfa.matcher("aaab").matches()).isTrue();
    assertThat(operationsFor(nfa).getLast().boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
  }

  private static Stream<Arguments> reverseCandidateVerificationCases() {
    return Stream.of(false, true)
        .flatMap(bitState ->
            Stream.of(
                Arguments.of(bitState, "(?:foo|fax)$", "x".repeat(1400) + "foo", true),
                Arguments.of(bitState, "(?:foo|fax)$", "x".repeat(1400) + "foo\r\n", false),
                Arguments.of(bitState, "(?:foo|fax)\\z", "x".repeat(1400) + "fax", true),
                Arguments.of(bitState, "foo[ab]*$", "zzfoo" + "a".repeat(2048), true)));
  }

  @ParameterizedTest
  @MethodSource("reverseCandidateVerificationCases")
  void utf8ReverseCandidateReportsBoundsProofOrExactVerification(
      boolean bitState, String regex, String input, boolean provedBounds) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern =
        Pattern.compile(regex, 0, EnginePathOptions.builder().bitState(bitState).build());
    MatchStrategy verification =
        provedBounds ? MatchStrategy.DFA : bitState ? MatchStrategy.BIT_STATE : MatchStrategy.NFA;

    assertThat(pattern.find(Utf8Input.validated(input.getBytes(UTF_8)))).isTrue();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.reverseDfaSearchCount()).isPositive();
          assertThat(event.boundaryStrategy()).isEqualTo(verification);
          assertThat(event.auxiliaryStrategies())
              .contains(
                  new StrategyParticipation(verification, StrategyRole.CANDIDATE_VERIFICATION));
          if (provedBounds) {
            assertThat(event.forwardDfaSearchCount()).isZero();
          }
          if (regex.equals("foo[ab]*$")) {
            assertThat(event.reverseDfaSearchCount()).isEqualTo(2);
          }
        });
  }

  private static Stream<Arguments> endAnchoredEntryPointCases() {
    String prefix = "!".repeat(1400);
    String shortCandidate = prefix + "marker" + "a".repeat(26);
    String longCandidate = prefix + "marker" + "a".repeat(90);
    return Stream.of(
        Arguments.of("proved end", "marker[a-z]*\\z", longCandidate, false, false),
        Arguments.of("reverse rejection", "marker[a-z]*\\z", prefix + "nomatch", false, false),
        Arguments.of(
            "short contextual candidate", "\\b(marker)([a-z]*)\\z", shortCandidate, false, false),
        Arguments.of(
            "long contextual candidate", "\\b(marker)([a-z]*)\\z", longCandidate, true, true),
        Arguments.of("dollar with LF", "(?s)(marker)(.+?)$", longCandidate + "\n", true, true),
        Arguments.of("Z with CRLF", "(?s)(marker)(.+?)\\Z", longCandidate + "\r\n", true, true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("endAnchoredEntryPointCases")
  void endAnchoredEntryPointsAgreeOnResultsAndReverseDfaParticipation(
      String scenario, String regex, String input, boolean matcherForward, boolean booleanForward) {
    // Enabling diagnostics would make the String predicate delegate to Matcher.find().
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    boolean expected = java.util.regex.Pattern.compile(regex).matcher(input).find();
    Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));

    assertEndAnchoredEntryPoint(
        "Matcher.find()",
        regex,
        pattern -> pattern.matcher(input).find(),
        expected,
        matcherForward);
    assertEndAnchoredEntryPoint(
        "asPredicate()",
        regex,
        pattern -> pattern.asPredicate().test(input),
        expected,
        booleanForward);
    assertEndAnchoredEntryPoint(
        "Pattern.find(Utf8Input)", regex, pattern -> pattern.find(utf8), expected, booleanForward);
  }

  private static void assertEndAnchoredEntryPoint(
      String entryPoint,
      String regex,
      Predicate<Pattern> find,
      boolean expected,
      boolean expectedForward) {
    // Give each entry point a fresh pattern and retain its cache through the assertion.
    Pattern pattern = Pattern.compile(regex);
    Pattern.ThreadCache cache = pattern.getOrCreateThreadCache();
    assertThat(find.test(pattern)).as("%s result", entryPoint).isEqualTo(expected);
    assertThat(cache.reverseDfa).as("%s reverse DFA participation", entryPoint).isNotNull();
    assertThat(cache.forwardFirstMatchDfa != null || cache.forwardLongestMatchDfa != null)
        .as("%s forward DFA participation", entryPoint)
        .isEqualTo(expectedForward);
  }

  @Test
  void replacementFastPathEmitsOneOperationWithTotalMatchCount() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("[a-z]+");

    assertThat(pattern.matcher("a 22 bb").replaceAll("x")).isEqualTo("x 22 x");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.CHARACTER_CLASS);
          assertThat(event.matchCount()).isEqualTo(2);
          assertThat(event.auxiliaryStrategies())
              .containsExactly(
                  new StrategyParticipation(
                      MatchStrategy.CHARACTER_CLASS, StrategyRole.CANDIDATE_VERIFICATION));
        });
  }

  @Test
  void compositeRejectPrefilterReportsTheChildThatRejected() {
    Pattern.setDiagnostics(diagnostics);

    for (MatchOperation operation : List.of(MatchOperation.FIND, MatchOperation.MATCHES)) {
      // Reach the composite prefilter rather than the earlier minimum-length rejection.
      assertCompositeRejection(operation, "needle ", MatchStrategy.CHARACTER_CLASS);
      assertCompositeRejection(operation, "xxxxxxx", MatchStrategy.LITERAL);
    }
  }

  @Test
  void compositeRejectPrefilterReplacementReportsTheChildThatRejected() {
    Pattern.setDiagnostics(diagnostics);

    for (MatchOperation operation :
        List.of(MatchOperation.REPLACE_FIRST, MatchOperation.REPLACE_ALL)) {
      Pattern pattern = Pattern.compile("foo.*bar.*[0-9]$");
      Matcher matcher = pattern.matcher("foo---7");

      String result =
          operation == MatchOperation.REPLACE_FIRST
              ? matcher.replaceFirst("replacement")
              : matcher.replaceAll("replacement");

      assertThat(result).isEqualTo("foo---7");
      assertThat(operationsFor(pattern))
          .singleElement()
          .satisfies(event -> {
            assertThat(event.operation()).isEqualTo(operation);
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
            assertThat(event.auxiliaryStrategies())
                .containsExactly(
                    new StrategyParticipation(
                        MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER));
          });
    }
  }

  @Test
  void citationScrubberReplacementRejectsOnCharacterClassPrefilter() {
    Pattern.setDiagnostics(diagnostics);

    String regex = " ?[\\[\uFF3B](?:(?:\\d+\\.){2,}\\d+(?:, )?)+[\\]\uFF3D]";
    Pattern pattern = Pattern.compile(regex);

    for (String input :
        List.of("digits 1.2.3.4 and dots but no brackets", "letters and spaces only")) {
      for (MatchOperation operation :
          List.of(MatchOperation.REPLACE_FIRST, MatchOperation.REPLACE_ALL)) {
        diagnostics.operations.clear();
        Matcher matcher = pattern.matcher(input);
        String result =
            operation == MatchOperation.REPLACE_FIRST
                ? matcher.replaceFirst("replacement")
                : matcher.replaceAll("replacement");

        assertThat(result).isEqualTo(input);
        assertThat(operationsFor(pattern))
            .singleElement()
            .satisfies(event -> {
              assertThat(event.operation()).isEqualTo(operation);
              assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.CHARACTER_CLASS);
              assertThat(event.auxiliaryStrategies())
                  .contains(
                      new StrategyParticipation(
                          MatchStrategy.CHARACTER_CLASS, StrategyRole.REJECT_PREFILTER));
            });
      }
    }

    // Brackets present with no matching digits return the right result without false-positive
    // match.
    for (String input :
        List.of(
            "[brackets without digits]",
            "prefix [1.2 incomplete] suffix",
            "［full width brackets without digits］")) {
      for (MatchOperation operation :
          List.of(MatchOperation.REPLACE_FIRST, MatchOperation.REPLACE_ALL)) {
        diagnostics.operations.clear();
        Matcher matcher = pattern.matcher(input);
        String result =
            operation == MatchOperation.REPLACE_FIRST
                ? matcher.replaceFirst("replacement")
                : matcher.replaceAll("replacement");

        assertThat(result).isEqualTo(input);
        assertThat(operationsFor(pattern))
            .singleElement()
            .satisfies(event -> {
              assertThat(event.operation()).isEqualTo(operation);
              assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            });
      }
    }
  }

  @Test
  void startAnchoredReplacementRejectsOnTheAnchoredPrefix() {
    Pattern.setDiagnostics(diagnostics);

    // Start-anchored scrubbers with a literal anchored prefix of "(" and "[" respectively.
    for (String regex :
        List.of(
            "^\\([Ss]ource:\\s*\\d+(?:\\s*,\\s*(?:[Ss]ource:\\s*)?\\d+)*\\s*\\)\\s*",
            "^\\[[Ss]ource:\\s*\\d+(?:\\s*,\\s*(?:[Ss]ource:\\s*)?\\d+)*\\s*\\]\\s*")) {
      for (MatchOperation operation :
          List.of(MatchOperation.REPLACE_FIRST, MatchOperation.REPLACE_ALL)) {
        Pattern pattern = Pattern.compile(regex);
        String input = "No citation marker begins this paragraph.";
        Matcher matcher = pattern.matcher(input);

        String result =
            operation == MatchOperation.REPLACE_FIRST
                ? matcher.replaceFirst("replacement")
                : matcher.replaceAll("replacement");

        assertThat(result).isEqualTo(input);
        assertThat(operationsFor(pattern))
            .singleElement()
            .satisfies(event -> {
              assertThat(event.operation()).isEqualTo(operation);
              assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
              assertThat(event.auxiliaryStrategies())
                  .containsExactly(
                      new StrategyParticipation(
                          MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER));
            });
      }
    }
  }

  @Test
  void startAnchoredReplacementRejectsOnTheAnchoredCharacterClass() {
    Pattern.setDiagnostics(diagnostics);

    for (MatchOperation operation :
        List.of(MatchOperation.REPLACE_FIRST, MatchOperation.REPLACE_ALL)) {
      Pattern pattern = Pattern.compile("^[0-9]+ items");
      String input = "no leading digit here";
      Matcher matcher = pattern.matcher(input);

      String result =
          operation == MatchOperation.REPLACE_FIRST
              ? matcher.replaceFirst("replacement")
              : matcher.replaceAll("replacement");

      assertThat(result).isEqualTo(input);
      assertThat(operationsFor(pattern))
          .singleElement()
          .satisfies(event -> {
            assertThat(event.operation()).isEqualTo(operation);
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.CHARACTER_CLASS);
            assertThat(event.auxiliaryStrategies())
                .containsExactly(
                    new StrategyParticipation(
                        MatchStrategy.CHARACTER_CLASS, StrategyRole.REJECT_PREFILTER));
          });
    }
  }

  @Test
  void multilineStartAnchorDoesNotTakeTheStartAnchoredRejectPath() {
    Pattern.setDiagnostics(diagnostics);

    // (?m)^ lowers to a begin-line assertion, not prog().anchorStart(), so the new reject arm must
    // not fire: a match can legitimately begin at a later line.
    Pattern pattern = Pattern.compile("(?m)^\\(Source: \\d+\\)\\s*");
    Matcher matcher = pattern.matcher("first line\n(Source: 7) second line");

    assertThat(matcher.replaceAll("")).isEqualTo("first line\nsecond line");
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event ->
            assertThat(event.auxiliaryStrategies())
                .doesNotContain(
                    new StrategyParticipation(
                        MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER)));
  }

  @Test
  void ordinaryReplacementLoopSuppressesNestedFindEvents() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions exactOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .charClassReplacementFastPath(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .build();
    Pattern pattern = Pattern.compile("(a)", 0, exactOnly);

    assertThat(pattern.matcher("aba").replaceAll("$1x")).isEqualTo("axbax");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.matchCount()).isEqualTo(2);
        });
  }

  @Test
  void dfaReplacementReportsOneEventAndAllMatches() {
    Pattern.setDiagnostics(diagnostics);
    // Without the start-register search, which would find each match in one forward pass.
    Pattern pattern =
        Pattern.compile("a+b", 0, EnginePathOptions.builder().startRegister(false).build());

    assertThat(pattern.matcher("aaab xx ab").replaceAll("z")).isEqualTo("z xx z");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.matchCount()).isEqualTo(2);
          // The terminal start-accelerator scan rejects without another DFA search.
          assertThat(event.forwardDfaSearchCount()).isEqualTo(2);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(2);
          assertThat(event.auxiliaryStrategies())
              .contains(
                  new StrategyParticipation(
                      MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION));
        });
  }

  @Test
  void replacementUsesTheStartRegisterSearchLikeFind() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("a+b");

    assertThat(pattern.matcher("aaab xx ab").replaceAll("z")).isEqualTo("z xx z");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.matchCount()).isEqualTo(2);
          // One forward pass per match finds both bounds; no reverse DFA search is needed.
          assertThat(event.forwardDfaSearchCount()).isEqualTo(2);
          assertThat(event.reverseDfaSearchCount()).isZero();
        });
  }

  @Test
  void replacementVerifiesExactStartCandidatesWithoutTheReverseDfa() {
    Pattern.setDiagnostics(diagnostics);
    // The literal prefix nominates exact match starts, so an anchored forward search at each
    // candidate finds the end, as in find(). Disable the start-register search, which otherwise
    // resolves single-character closing delimiters in one forward pass.
    Pattern pattern =
        Pattern.compile(
            "\\{([^}]+)\\}", 0, EnginePathOptions.builder().startRegister(false).build());
    String input = "{ab} x ".repeat(8);

    assertThat(pattern.matcher(input).replaceAll("z")).isEqualTo("z x ".repeat(8));

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.matchCount()).isEqualTo(8);
          assertThat(event.reverseDfaSearchCount()).isZero();
          assertThat(event.forwardDfaSearchCount()).isEqualTo(16);
        });
  }

  @Test
  void captureHistoryPreservesDfaReplacementBoundaryAcrossTerminalRejection() {
    Pattern pattern = Pattern.compile("(error:\\[)[A-Z](\\] code:500)");
    Matcher priming = pattern.matcher("error:[C] code:500");
    assertThat(priming.find()).isTrue();
    assertThat(priming.group(1)).isEqualTo("error:[");

    Pattern.setDiagnostics(diagnostics);
    assertThat(
            pattern.matcher("error:[C] code:500 xxx error:[x] code:500").replaceAll(result -> "ok"))
        .isEqualTo("ok xxx error:[x] code:500");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.matchCount()).isEqualTo(1);
        });
  }

  @Test
  void nullableDfaReplacementCountsTerminalEmptyMatch() {
    Pattern.setDiagnostics(diagnostics);

    for (String input : List.of("", "b", "bbb")) {
      Pattern pattern = Pattern.compile("a?");
      long expectedMatches = input.length() + 1L;

      assertThat(pattern.matcher(input).replaceAll("x"))
          .isEqualTo(java.util.regex.Pattern.compile("a?").matcher(input).replaceAll("x"));

      assertThat(operationsFor(pattern))
          .singleElement()
          .satisfies(event -> {
            assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            assertThat(event.matchCount()).isEqualTo(expectedMatches);
          });
    }
  }

  @Test
  void dfaSandwichReportsForwardAndReverseSearchCounts() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern =
        Pattern.compile("[ab]+c", 0, EnginePathOptions.builder().startRegister(false).build());

    assertThat(pattern.matcher("xxabc").find()).isTrue();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @Test
  void anchoredDfaResolvesPriorityAtFinalLineTerminators() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions options = EnginePathOptions.builder().onePass(false).build();
    List<String> terminators = List.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029");
    for (String regex :
        List.of(
            "(?s)\\A.*c.+?$",
            "(?s)\\A.*c.+\\Z",
            "(?s)\\A.*c.{2,}\\Z",
            "(?s)\\A.*c.+?(?d:$)",
            "(?s)\\A.*\\bc.+?\\Z",
            "(?Us)\\A.*c.+?\\b\\Z",
            "(?s)\\A.*c.+?\\B\\Z",
            "(?s)\\A.*c.+?\\B(?d:\\Z)",
            "(?s)\\A.*(?m:^)\\bc.+?\\Z",
            "(?s)\\A.*(?dm:^)c.+?\\Z",
            "(?s)\\A.*c.+?(?m:$)\\Z",
            "(?s)\\A.*c.+(?m:$)\\Z",
            "(?s)\\A.*c.+?(?dm:$)\\Z",
            "(?s)\\A.*c.+?(?m:$)(?d:\\Z)",
            "(?s)\\A.*c[0-9]+$")) {
      Pattern pattern = Pattern.compile(regex, 0, options);
      var jdk = java.util.regex.Pattern.compile(regex);
      for (String terminator : terminators) {
        String input = "é😀".repeat(1000) + "\nc2" + terminator;
        var expected = jdk.matcher(input);
        assertThat(expected.find()).isTrue();
        Matcher finder = pattern.matcher(input);
        assertThat(finder.find()).isTrue();
        assertThat(finder.end()).isEqualTo(expected.end());

        var utf8 = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
        assertThat(utf8.find()).isTrue();
        assertThat(utf8.end()).isEqualTo(input.substring(0, expected.end()).getBytes(UTF_8).length);

        Matcher prefix = pattern.matcher(input);
        assertThat(prefix.lookingAt()).isTrue();
        assertThat(prefix.end()).isEqualTo(expected.end());
        assertThat(pattern.matcher(input).replaceFirst("X"))
            .isEqualTo(expected.reset().replaceFirst("X"));
        assertThat(pattern.split(input, -1)).isEqualTo(jdk.split(input, -1));
      }
      assertThat(operationsFor(pattern))
          .hasSize(4 * terminators.size())
          .allSatisfy(event -> {
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
            assertThat(event.reverseDfaSearchCount()).isZero();
          });
    }
  }

  @Test
  void dfaSelectsFinalEndpointWithInternalTextAssertions() {
    Pattern.setDiagnostics(diagnostics);
    String input = "a".repeat(16384) + "\nc2\r\n";
    for (String regex :
        List.of(
            "(?s).*(?m:^)\\bc.+?(?:\\z|(?m:$))\\Z",
            "(?s).*c.+(?:\\z|(?m:$))$",
            "(?s)(?:c2|a.*\\n)\\Z")) {
      Pattern pattern =
          Pattern.compile(regex, 0, EnginePathOptions.builder().onePass(false).build());
      var expected = java.util.regex.Pattern.compile(regex).matcher(input);
      Matcher matcher = pattern.matcher(input);
      assertThat(expected.lookingAt()).isTrue();
      assertThat(matcher.lookingAt()).isTrue();
      assertThat(matcher.end()).isEqualTo(expected.end());
      assertThat(expected.reset().find()).isTrue();
      assertThat(matcher.reset().find()).isTrue();
      assertThat(matcher.start()).isEqualTo(expected.start());
      assertThat(matcher.end()).isEqualTo(expected.end());
      var utf8 = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      assertThat(utf8.find()).isTrue();
      assertThat(utf8.start()).isEqualTo(expected.start());
      assertThat(utf8.end()).isEqualTo(expected.end());
      assertThat(operationsFor(pattern))
          .hasSize(3)
          .allSatisfy(event -> assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA));
    }
  }

  @Test
  void dfaKeepsWholeCodePointsWhenSkippingToTheFinalTerminator() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern =
        Pattern.compile("[^x]*?\\Z", 0, EnginePathOptions.builder().onePass(false).build());
    String prefix = "a".repeat(16384) + "😀";
    for (String tail : List.of("\r\n", "", "\u2029")) {
      String input = prefix + tail;
      Matcher matcher = pattern.matcher(input);
      assertThat(matcher.lookingAt()).isTrue();
      assertThat(matcher.end()).isEqualTo(prefix.length());
      var utf8 = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      assertThat(utf8.lookingAt()).isTrue();
      assertThat(utf8.end()).isEqualTo(prefix.getBytes(UTF_8).length);
    }
    assertThat(operationsFor(pattern))
        .hasSize(6)
        .allSatisfy(event -> assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA));
  }

  @Test
  void anchoredDfaResolvesAssertionsAtStartOfFinalTerminator() {
    Pattern.setDiagnostics(diagnostics);
    List<String> inputs = List.of("\n", "\r\n", "\u2028");
    for (String regex :
        List.of(
            "(?s)(?:\\B|.)$",
            "(?s)(?:.|\\B)$",
            "(?s)(?:\\b|.+)$",
            "(?s)(?:.(?m:^)|(?m:$))\\Z",
            "(?s)(?:.(?m:$).|(?m:$))\\Z",
            "(?s)(?:.(?dm:$).|(?m:$))\\Z")) {
      Pattern pattern =
          Pattern.compile(regex, 0, EnginePathOptions.builder().onePass(false).build());
      for (String input : inputs) {
        var expected = java.util.regex.Pattern.compile(regex).matcher(input);
        assertThat(expected.lookingAt()).isTrue();
        Matcher matcher = pattern.matcher(input);
        assertThat(matcher.lookingAt()).isTrue();
        assertThat(matcher.end()).isEqualTo(expected.end());
        var utf8 = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
        assertThat(utf8.lookingAt()).isTrue();
        assertThat(utf8.end()).isEqualTo(input.substring(0, expected.end()).getBytes(UTF_8).length);
      }
      assertThat(operationsFor(pattern))
          .hasSize(2 * inputs.size())
          .allSatisfy(event -> assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA));
    }
  }

  @Test
  void startRegisterReportsOneForwardSearchAndNoReverseSearch() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("[ab]+c");

    Matcher matcher = pattern.matcher("xxabc");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(2);

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.forwardDfaSearchCount()).isEqualTo(1);
          assertThat(event.reverseDfaSearchCount()).isZero();
          assertThat(event.auxiliaryStrategies())
              .contains(new StrategyParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER))
              .doesNotContain(
                  new StrategyParticipation(
                      MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION));
        });
  }

  @Test
  void startRegisterFallbackReportsBothForwardSearchesAndTheReverseSearch() {
    Pattern.setDiagnostics(diagnostics);
    // The match belongs to the third live attempt, which has no register, so the start-register
    // search falls back to the forward and reverse DFA.
    Pattern pattern = Pattern.compile("\\w{2,5}\\b");

    Matcher matcher = pattern.matcher("abcdefg");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("cdefg");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.forwardDfaSearchCount()).isEqualTo(2);
          assertThat(event.reverseDfaSearchCount()).isEqualTo(1);
        });
  }

  @Test
  void captureHistoryFromEagerResultsPreservesAcceleratedDfaRejection() {
    Pattern.setDiagnostics(diagnostics);
    // Disable fixed-offset derivation so capture access flips innerCapturesObserved for this
    // capture-history test.
    EnginePathOptions noFixedOffset =
        EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    for (boolean utf8 : new boolean[] {false, true}) {
      Pattern pattern = Pattern.compile("(error:\\[)[A-Z](\\] code:500)", 0, noFixedOffset);
      String successful = "error:[C] code:500";
      String rejected = "error:[x] code:500 ".repeat(20);
      if (utf8) {
        Utf8Matcher primer = pattern.matcher(Utf8Input.trusted(successful.getBytes(UTF_8)));
        assertThat(primer.matches()).isTrue();
        assertThat(primer.start(1)).isZero();
      } else {
        Matcher primer = pattern.matcher(successful);
        assertThat(primer.matches()).isTrue();
        assertThat(primer.start(1)).isZero();
      }
      assertThat(pattern.innerCapturesObserved()).isTrue();
      if (utf8) {
        assertThat(pattern.matcher(Utf8Input.trusted(rejected.getBytes(UTF_8))).find()).isFalse();
      } else {
        assertThat(pattern.matcher(rejected).find()).isFalse();
      }
      assertThat(operationsFor(pattern))
          .last()
          .satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            assertThat(event.forwardDfaSearchCount()).isPositive();
          });
    }
  }

  @ParameterizedTest
  @MethodSource("captureHistoryFindCases")
  void captureHistoryKeepsUnanchoredFindDfaFirst(boolean utf8, boolean accelerate) {
    Pattern pattern = captureHistoryPattern(accelerate, false);
    Pattern.setDiagnostics(diagnostics);
    String input = "prefix error:[C] code:500 suffix";
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      assertThat(matcher.find()).isTrue();
      assertDfaFindBoundary(pattern);
      assertThat(input.substring(matcher.start(1), matcher.end(1))).isEqualTo("error:[");
      assertThat(input.substring(matcher.start(2), matcher.end(2))).isEqualTo("] code:500");
    } else {
      Matcher matcher = pattern.matcher(input);
      assertThat(matcher.find()).isTrue();
      assertDfaFindBoundary(pattern);
      assertThat(matcher.group(1)).isEqualTo("error:[");
      assertThat(matcher.group(2)).isEqualTo("] code:500");
    }
  }

  @ParameterizedTest
  @MethodSource("captureHistoryFindCases")
  void captureHistoryKeepsUnanchoredRejectionOnDfa(boolean utf8, boolean accelerate) {
    Pattern pattern = captureHistoryPattern(accelerate, false);
    Pattern.setDiagnostics(diagnostics);
    // All required literals and an uppercase character occur, but not in a matching arrangement.
    String input = "prefix error:[x] code:500 suffix C";
    if (utf8) {
      assertThat(pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8))).find()).isFalse();
    } else {
      assertThat(pattern.matcher(input).find()).isFalse();
    }
    assertDfaFindBoundary(pattern);
  }

  @ParameterizedTest
  @MethodSource("captureHistoryFindCases")
  void captureHistoryPreservesAnchoredFindPreference(boolean utf8, boolean accelerate) {
    Pattern pattern = captureHistoryPattern(accelerate, true);
    Pattern.setDiagnostics(diagnostics);
    String input = "error:[D] code:500";
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      assertThat(matcher.find()).isTrue();
      assertThat(input.substring(matcher.start(1), matcher.end(1))).isEqualTo("error:[");
    } else {
      Matcher matcher = pattern.matcher(input);
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.group(1)).isEqualTo("error:[");
    }
    assertThat(operationsFor(pattern))
        .last()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.forwardDfaSearchCount()).isZero();
        });
  }

  private static Stream<Arguments> captureHistoryFindCases() {
    return Stream.of(false, true)
        .flatMap(utf8 -> Stream.of(false, true).map(accelerate -> Arguments.of(utf8, accelerate)));
  }

  private static Pattern captureHistoryPattern(boolean accelerate, boolean anchored) {
    EnginePathOptions options =
        EnginePathOptions.builder()
            .startAcceleration(accelerate)
            .onePass(false)
            .shiftDfa(false)
            .fixedOffsetCaptures(false)
            .build();
    Pattern pattern =
        Pattern.compile((anchored ? "^" : "") + "(error:\\[)[A-Z](\\] code:500)", 0, options);
    Matcher primer = pattern.matcher("error:[C] code:500");
    assertThat(primer.find()).isTrue();
    assertThat(primer.group(1)).isEqualTo("error:[");
    return pattern;
  }

  private void assertDfaFindBoundary(Pattern pattern) {
    assertThat(operationsFor(pattern))
        .last()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.forwardDfaSearchCount()).isPositive();
        });
  }

  @Test
  void replacementCaptureModeAgreesWithCaptureStrategyAcrossTerminalFindFailure() {
    Pattern.setDiagnostics(diagnostics);
    Pattern deferredPattern = Pattern.compile("(a+)b");

    assertThat(deferredPattern.matcher("aaab xx ab").replaceAll("x")).isEqualTo("x xx x");

    assertThat(operationsFor(deferredPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });

    Pattern eagerPattern = Pattern.compile("(a+)b");
    assertThat(eagerPattern.matcher("aaab xx ab").replaceAll("$1")).isEqualTo("aaa xx a");
    assertThat(operationsFor(eagerPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy()).isNotEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });
  }

  @Test
  void functionalReplacementAlsoSuppressesNestedFindEvents() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("a");

    assertThat(pattern.matcher("aba").replaceAll(result -> result.group() + "x"))
        .isEqualTo("axbax");

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.REPLACE_ALL);
          assertThat(event.matchCount()).isEqualTo(2);
        });
  }

  @Test
  void nullableLoopDfaCanAuthoritativelyReject() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions dfaOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .onePass(false)
            .bitState(false)
            .build();
    Pattern pattern = Pattern.compile("(?:(a)?)*X", 0, dfaOnly);

    assertThat(pattern.matcher("aaaa").find()).isFalse();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.auxiliaryStrategies())
              .contains(
                  new StrategyParticipation(MatchStrategy.DFA, StrategyRole.REJECT_PREFILTER));
        });

    Matcher match = pattern.matcher("aaaaX");
    assertThat(match.find()).isTrue();
    assertThat(operationsFor(pattern).getLast())
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.strategyDecisions())
              .doesNotContain(
                  new StrategyDecision(
                      MatchStrategy.DFA,
                      StrategyDisposition.BYPASSED,
                      StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED));
        });
    assertThat(match.group()).isEqualTo("aaaaX");
    assertThat(match.group(1)).isEqualTo("a");
  }

  @Test
  void usePatternRunsDisjointLiteralPrefilterForReplacementPattern() {
    Pattern.setDiagnostics(diagnostics);
    Pattern first = Pattern.compile("(?:banana\\d|apple\\d)");
    Pattern replacement = Pattern.compile("(?:cherry\\d|pear\\d)");
    Matcher matcher = first.matcher("apple0 remainder");

    assertThat(matcher.find()).isTrue();
    matcher.usePattern(replacement);
    matcher.reset("remainder");
    assertThat(matcher.find()).isFalse();

    assertThat(operationsFor(replacement))
        .singleElement()
        .satisfies(event ->
            assertThat(event.auxiliaryStrategies())
                .contains(
                    new StrategyParticipation(
                        MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER)));
  }

  @Test
  void prefixCandidateFailureContinuesThroughDfa() {
    Pattern.setDiagnostics(diagnostics);
    // The start-register search would answer this find before the candidate verification.
    Pattern pattern =
        Pattern.compile(
            "(?s)<block>\\n(\\s)*# (category|group)_defined:.*?\\n</block>",
            0,
            EnginePathOptions.builder().startRegister(false).build());
    String input =
        "<block>\n  # comment\n</block> " + "<block>\n  # category_defined: alpha\n</block>";

    assertThat(pattern.matcher(input).find()).isTrue();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.auxiliaryStrategies())
              .startsWith(
                  new StrategyParticipation(MatchStrategy.LITERAL, StrategyRole.START_ACCELERATION))
              .contains(
                  new StrategyParticipation(
                      MatchStrategy.DFA, StrategyRole.CANDIDATE_VERIFICATION));
        });
  }

  @Test
  void dfaBoundsCanLeaveCapturesDeferred() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("(a+)b");
    Matcher matcher = pattern.matcher("xxaaab");

    assertThat(matcher.find()).isTrue();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });
    assertThat(matcher.group(1)).isEqualTo("aaa");
    assertThat(operationsFor(pattern)).hasSize(1);
  }

  @Test
  void failedRegexOperationDoesNotEmitAnEvent() {
    Pattern.setDiagnostics(diagnostics);
    Matcher matcher = Pattern.compile("a").matcher("a");

    assertThatThrownBy(() -> matcher.find(2)).isInstanceOf(IndexOutOfBoundsException.class);

    assertThat(operationsFor(matcher.pattern())).isEmpty();
  }

  @Test
  void listenerCanAggregateOperationsFromMultipleThreads() {
    Pattern pattern = Pattern.compile("abc");
    ConcurrentLinkedQueue<OperationDiagnostics> events = new ConcurrentLinkedQueue<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });

    IntStream.range(0, 32)
        .parallel()
        .forEach(ignored -> assertThat(pattern.matcher("abc").matches()).isTrue());

    assertThat(events)
        .filteredOn(event -> event.pattern().patternId() == pattern.descriptor().patternId())
        .hasSize(32);
  }

  @Test
  void listenerFailurePropagatesAfterMatcherStateIsFinalized() {
    Pattern pattern = Pattern.compile("abc");
    Matcher matcher = pattern.matcher("abc");
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            throw new IllegalStateException("listener failed");
          }
        });

    assertThatThrownBy(matcher::matches)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("listener failed");
    assertThat(matcher.group()).isEqualTo("abc");
  }

  @Test
  void listenerReplacementResetAndOperationSnapshotAreStable() {
    Pattern pattern = Pattern.compile("abc");
    RecordingDiagnostics replacement = new RecordingDiagnostics();
    SafeReMatchDiagnostics replacingListener =
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            diagnostics.operations.add(event);
            Pattern.setDiagnostics(replacement);
          }
        };
    Pattern.setDiagnostics(replacingListener);

    assertThat(pattern.matcher("abc").matches()).isTrue();
    assertThat(diagnostics.operations).hasSize(1);
    assertThat(replacement.operations).isEmpty();

    assertThat(pattern.matcher("abc").matches()).isTrue();
    assertThat(replacement.operations).hasSize(1);

    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertThat(pattern.matcher("abc").matches()).isTrue();
    assertThat(replacement.operations).hasSize(1);
  }

  @Test
  void eventsContainOnlyOpaqueIdentityAnalysisAndAggregateInputFacts() {
    String regexSecret = "diagnosticPatternSecret";
    String inputSecret = "prefix-diagnosticInputSecret-suffix";
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regexSecret);

    assertThat(pattern.matcher(inputSecret).find()).isFalse();

    OperationDiagnostics event = operationsFor(pattern).getFirst();
    assertThat(event.toString()).doesNotContain(regexSecret, inputSecret);
    assertThat(OperationDiagnostics.class.getRecordComponents())
        .noneMatch(component -> component.getType() == String.class);
    assertThat(PatternDescriptor.class.getRecordComponents())
        .noneMatch(component -> component.getType() == String.class);
    assertThat(event.inputLength()).isEqualTo(inputSecret.length());
  }

  @Test
  void largeInputBypassesBitStateAndReportsNfaFallback() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions exactOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .build();
    Pattern pattern = Pattern.compile("a+b", 0, exactOnly);

    assertThat(pattern.matcher("a".repeat(100_000) + "b").matches()).isTrue();

    assertThat(operationsFor(pattern).getFirst())
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.strategyDecisions())
              .contains(
                  new StrategyDecision(
                      MatchStrategy.BIT_STATE,
                      StrategyDisposition.BYPASSED,
                      StrategyReason.INPUT_TOO_LARGE));
        });
  }

  @Test
  void graphemeSemanticsReportUnsupportedOptimizedPathsAndExactFallback() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("\\X");

    assertThat(pattern.matcher("a\u0301").matches()).isTrue();

    assertThat(pattern.analysis().features()).contains(PatternFeature.GRAPHEME);
    assertThat(pattern.analysis().limitations())
        .contains(PatternLimitation.GRAPHEME_REQUIRES_EXACT_ENGINE);
    assertThat(operationsFor(pattern).getFirst().boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
  }

  @Test
  void dfaBudgetExhaustionReportsFallbackToAnExactEngine() {
    String regex = "[ab]*a" + "[ab]".repeat(14) + "X";
    Pattern pattern = Pattern.compile(regex);
    java.util.regex.Pattern oracle = java.util.regex.Pattern.compile(regex);
    AtomicBoolean observedBudgetFallback = new AtomicBoolean();
    AtomicInteger observedForwardSearchCount = new AtomicInteger();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            if (event
                .strategyDecisions()
                .contains(
                    new StrategyDecision(
                        MatchStrategy.DFA,
                        StrategyDisposition.FALLBACK,
                        StrategyReason.DFA_BUDGET_EXCEEDED))) {
              observedBudgetFallback.set(true);
              observedForwardSearchCount.set(event.forwardDfaSearchCount());
            }
          }
        });

    for (int bits = 0; bits < 1 << 15 && !observedBudgetFallback.get(); bits++) {
      StringBuilder input = new StringBuilder(16);
      for (int index = 0; index < 15; index++) {
        input.append((bits & (1 << index)) == 0 ? 'a' : 'b');
      }
      input.append('X');
      String text = input.toString();
      assertThat(pattern.matcher(text).matches()).isEqualTo(oracle.matcher(text).matches());
    }

    assertThat(observedBudgetFallback).isTrue();
    assertThat(observedForwardSearchCount).hasPositiveValue();
  }

  @Test
  void exactEngineRespectsRegionAndAnchoringBoundsAndReportsItsStrategy() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions exactOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .onePass(false)
            .dfa(false)
            .build();
    Pattern pattern = Pattern.compile("^a", 0, exactOnly);
    Matcher matcher = pattern.matcher("za").region(1, 2).useAnchoringBounds(true);

    assertThat(matcher.matches()).isTrue();

    assertThat(operationsFor(pattern).getFirst().boundaryStrategy())
        .isEqualTo(MatchStrategy.BIT_STATE);
  }

  @Test
  void exhaustedStartAnchorDoesNotReportPrefilterParticipation() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("^a");
    Matcher matcher = pattern.matcher("za").region(1, 2).useAnchoringBounds(true);

    assertThat(matcher.find()).isTrue();
    assertThat(matcher.find()).isFalse();

    assertThat(operationsFor(pattern).get(1).auxiliaryStrategies()).isEmpty();
  }

  @Test
  void startAnchoredRejectionReportsPrefilterStrategy() {
    Pattern.setDiagnostics(diagnostics);
    Map<String, MatchStrategy> cases =
        Map.of("^target", MatchStrategy.LITERAL, "^[a-z]", MatchStrategy.CHARACTER_CLASS);

    cases.forEach((regex, expectedStrategy) -> {
      Pattern pattern = Pattern.compile(regex);

      assertThat(pattern.matcher("9target").find()).isFalse();
      assertThat(operationsFor(pattern))
          .singleElement()
          .satisfies(event -> {
            assertThat(event.boundaryStrategy()).isEqualTo(expectedStrategy);
            assertThat(event.auxiliaryStrategies())
                .containsExactly(
                    new StrategyParticipation(expectedStrategy, StrategyRole.REJECT_PREFILTER));
          });
    });
  }

  @Test
  void listenerCanAggregateStrategiesWithLongAdders() {
    Pattern pattern = Pattern.compile("abc");
    Map<MatchStrategy, LongAdder> counts = new ConcurrentHashMap<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            counts
                .computeIfAbsent(event.boundaryStrategy(), ignored -> new LongAdder())
                .increment();
          }
        });

    IntStream.range(0, 64)
        .parallel()
        .forEach(ignored -> assertThat(pattern.matcher("abc").matches()).isTrue());

    assertThat(counts.get(MatchStrategy.LITERAL).sum()).isEqualTo(64);
  }

  @Test
  void variableGapChainsFallBackToGeneralEngine() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(".*error:\\[[A-Z]+\\]\\s+code:500\\s+msg:crash");
    String input = "2026-08-27 12:00:00 [worker-1] error:[CRITICAL] code:500 msg:crash\n";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.forwardDfaSearchCount()).isPositive();
        });
  }

  @Test
  void multiAnchorNegativeShortCircuitBypassesDfa() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(".*error:\\[[A-Z]+\\]\\s+code:500\\s+msg:crash");
    String input = "2026-08-27 12:00:00 [worker-1] error:[NORMAL] code:200 msg:ok\n";
    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isFalse();

    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.forwardDfaSearchCount()).isZero();
        });
  }

  @Test
  void primaryBitStateAndNfaCaptureSearchesReportEagerCaptureAttribution() {
    Pattern.setDiagnostics(diagnostics);

    Pattern nullableLoopBitState =
        Pattern.compile(
            "(?:(a)?)*b", 0, EnginePathOptions.builder().dfa(false).onePass(false).build());
    Matcher matchesMatcher = nullableLoopBitState.matcher("aab");
    assertThat(matchesMatcher.matches()).isTrue();
    assertThat(matchesMatcher.capturesResolved()).isTrue();

    Matcher lookingAtMatcher = nullableLoopBitState.matcher("aabx");
    assertThat(lookingAtMatcher.lookingAt()).isTrue();
    assertThat(lookingAtMatcher.capturesResolved()).isTrue();

    assertThat(operationsFor(nullableLoopBitState))
        .hasSize(2)
        .allSatisfy(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });
    Pattern nfaPattern = Pattern.compile("(\\X)b");
    Matcher nfaMatches = nfaPattern.matcher("ab");
    assertThat(nfaMatches.matches()).isTrue();
    assertThat(nfaMatches.capturesResolved()).isTrue();

    Matcher nfaFind = nfaPattern.matcher("xxab");
    assertThat(nfaFind.find()).isTrue();
    assertThat(nfaFind.capturesResolved()).isTrue();

    assertThat(operationsFor(nfaPattern))
        .hasSize(2)
        .allSatisfy(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });
  }

  @Test
  void regionFindReportsIndependentTextBoundsAndDeferredCaptureAttribution() {
    Pattern.setDiagnostics(diagnostics);

    Pattern independentPattern = Pattern.compile("(a+?)b");
    Matcher independentMatcher = independentPattern.matcher("aab");
    assertThat(independentMatcher.find()).isTrue();
    assertThat(operationsFor(independentPattern)).hasSize(1);
    OperationDiagnostics independentEvent = operationsFor(independentPattern).getFirst();

    Pattern regionPattern = Pattern.compile("(a+?)b");
    Matcher regionMatcher = regionPattern.matcher("xaabx").region(1, 4);
    assertThat(regionMatcher.find()).isTrue();
    assertThat(regionMatcher.capturesResolved()).isFalse();

    assertThat(operationsFor(regionPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(independentEvent.boundaryStrategy());
          assertThat(event.captureStrategy()).isEqualTo(independentEvent.captureStrategy());
          assertThat(event.captureMode()).isEqualTo(independentEvent.captureMode());
        });
  }

  @Test
  void deferredExactBoundarySearchesKeepDeferredCaptureAttribution() {
    Pattern.setDiagnostics(diagnostics);

    EnginePathOptions noDfa = EnginePathOptions.builder().dfa(false).build();
    Pattern lazyFallbackPattern = Pattern.compile("(a+?)b", 0, noDfa);
    Matcher lazyFallbackMatcher = lazyFallbackPattern.matcher("xxaab");
    assertThat(lazyFallbackMatcher.find()).isTrue();
    assertThat(lazyFallbackMatcher.capturesResolved()).isFalse();

    assertThat(operationsFor(lazyFallbackPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });
    assertThat(lazyFallbackMatcher.group(1)).isEqualTo("aa");

    Pattern endAnchoredPattern = Pattern.compile("foo(a+?)b$");
    Matcher endAnchoredMatcher = endAnchoredPattern.matcher("zzfooaab");
    assertThat(endAnchoredMatcher.find()).isTrue();
    assertThat(endAnchoredMatcher.capturesResolved()).isFalse();

    assertThat(operationsFor(endAnchoredPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });
    assertThat(endAnchoredMatcher.group(1)).isEqualTo("aa");
  }

  @Test
  void captureHistoryKeepsAcceleratedCandidateHitsAndMissesOnDfa() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("foo(a+)b");

    Matcher warmup = pattern.matcher("fooaab");
    assertThat(warmup.find()).isTrue();
    assertThat(warmup.group(1)).isEqualTo("aa");
    diagnostics.operations.clear();

    Matcher acceleratedHit = pattern.matcher("xxfooaab");
    assertThat(acceleratedHit.find()).isTrue();
    assertThat(acceleratedHit.capturesResolved()).isFalse();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });
    assertThat(acceleratedHit.group(1)).isEqualTo("aa");
    diagnostics.operations.clear();

    Matcher missedCandidate = pattern.matcher("fooxxx xxfooaab");
    assertThat(missedCandidate.find()).isTrue();
    assertThat(missedCandidate.capturesResolved()).isFalse();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });
    assertThat(missedCandidate.group(1)).isEqualTo("aa");
  }

  @Test
  void matchesTrailingNewlineNfaFallbackOverridesCaptureAttribution() {
    Pattern.setDiagnostics(diagnostics);
    EnginePathOptions noDfa =
        EnginePathOptions.builder().dfa(false).onePass(false).shiftDfa(false).build();

    Pattern fullMatchViaNfa = Pattern.compile("^(a+)(\\n??)$", 0, noDfa);
    Matcher matched = fullMatchViaNfa.matcher("aa\n");
    assertThat(matched.matches()).isTrue();
    assertThat(matched.group(1)).isEqualTo("aa");
    assertThat(matched.group(2)).isEqualTo("\n");
    assertThat(operationsFor(fullMatchViaNfa))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });

    Pattern rejectedViaNfa = Pattern.compile("^(a+?)$", 0, noDfa);
    Matcher rejected = rejectedViaNfa.matcher("aa\n");
    assertThat(rejected.matches()).isFalse();
    assertThat(operationsFor(rejectedViaNfa))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.NFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
        });
  }

  @Test
  void failedOnePassAndKeywordOperationsReportNoCaptureStrategy() {
    Pattern.setDiagnostics(diagnostics);

    Pattern onePassPattern = Pattern.compile("^([a-z]+):(\\d+)$");
    // A valid final digit passes terminal rejection so OnePass observes the interior failure.
    String rejectedInput = "abc:nope1";
    assertThat(onePassPattern.matcher(rejectedInput).matches()).isFalse();
    assertThat(onePassPattern.matcher(rejectedInput).find()).isFalse();
    assertThat(onePassPattern.matcher(rejectedInput).replaceFirst("$1")).isEqualTo(rejectedInput);
    assertThat(onePassPattern.matcher(rejectedInput).replaceAll("$1")).isEqualTo(rejectedInput);

    Pattern onePassPrefixPattern = Pattern.compile("^([a-z]+):(\\d+)");
    assertThat(onePassPrefixPattern.matcher("abc:nope").lookingAt()).isFalse();

    assertThat(operationsFor(onePassPattern))
        .hasSize(4)
        .allSatisfy(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
        });
    assertThat(operationsFor(onePassPrefixPattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
        });

    Pattern wholeInputKeywordPattern = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    assertThat(wholeInputKeywordPattern.matcher("nothing matching here").find()).isFalse();
    Pattern unanchoredKeywordPattern = Pattern.compile("(?i)\\b(you|your)\\b");
    assertThat(unanchoredKeywordPattern.matcher("nothing matching here").find()).isFalse();

    // The whole-input form rejects on its factored inner literal accelerator; the other form runs
    // the forward DFA.
    for (Pattern pattern : List.of(wholeInputKeywordPattern, unanchoredKeywordPattern)) {
      assertThat(operationsFor(pattern))
          .singleElement()
          .satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(MatchOutcome.NO_MATCH);
            assertThat(event.boundaryStrategy())
                .isEqualTo(
                    pattern == wholeInputKeywordPattern
                        ? MatchStrategy.LITERAL
                        : MatchStrategy.DFA);
            assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
            assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
          });
    }
  }

  @Test
  void literalStartAcceleratorShortCircuitsBeforeInfixRejectPrefilter() {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile("status=3\\d\\d took=(\\d+)ms");
    String input = "id=42 status=200 took=12ms\nid=43 status=201 took=8ms\n";

    assertThat(pattern.matcher(input).find()).isFalse();
    assertThat(pattern.find(Utf8Input.trusted(input.getBytes(UTF_8)))).isFalse();

    assertThat(operationsFor(pattern))
        .hasSize(2)
        .allSatisfy(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
          assertThat(event.forwardDfaSearchCount()).isZero();
          assertThat(event.auxiliaryStrategies())
              .containsExactly(
                  new StrategyParticipation(
                      MatchStrategy.LITERAL, StrategyRole.START_ACCELERATION));
        });

    // With the start literal present but the infix literal absent, the reject prefilter still runs
    // from the first start candidate when enough input remains after it, so the forward DFA never
    // scans the rest of the input.
    diagnostics.operations.clear();
    String startOnly = "id=42 status=300 elapsed=12ms\nid=43 status=301 elapsed=8ms\n".repeat(3);
    assertThat(pattern.matcher(startOnly).find()).isFalse();
    assertThat(pattern.find(Utf8Input.trusted(startOnly.getBytes(UTF_8)))).isFalse();
    assertThat(operationsFor(pattern))
        .hasSize(2)
        .allSatisfy(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
          assertThat(event.forwardDfaSearchCount()).isZero();
          assertThat(event.auxiliaryStrategies())
              .containsExactlyInAnyOrder(
                  new StrategyParticipation(MatchStrategy.LITERAL, StrategyRole.START_ACCELERATION),
                  new StrategyParticipation(MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER));
        });

    for (String regex :
        new String[] {
          "(?i:status=3\\d\\d) took=(\\d+)ms", "\u03b1\u03b2\\d+<<!nav>>\\d+", "er\\d+<<!nav>>\\d+",
        }) {
      diagnostics.operations.clear();
      Pattern rejectFirst = Pattern.compile(regex);
      String miss = "id=42 status=200 elapsed=12ms\nid=43 status=201 elapsed=8ms\n";
      assertThat(rejectFirst.matcher(miss).find()).isFalse();
      assertThat(rejectFirst.find(Utf8Input.trusted(miss.getBytes(UTF_8)))).isFalse();
      assertThat(operationsFor(rejectFirst))
          .as("%s should run exact rare-anchor REJECT_PREFILTER first", regex)
          .hasSize(2)
          .allSatisfy(event -> {
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
            assertThat(event.forwardDfaSearchCount()).isZero();
            assertThat(event.auxiliaryStrategies())
                .containsExactly(
                    new StrategyParticipation(
                        MatchStrategy.LITERAL, StrategyRole.REJECT_PREFILTER));
          });
    }
  }

  @ParameterizedTest
  @MethodSource("captureAttributionAlignmentCases")
  void captureModeAndCaptureStrategyAgreeWithMatcherStateAcrossOperations(
      String regex, String matchingInput, String nonMatchingInput) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex);
    boolean hasCaptures = pattern.analysis().captureCount() > 0;

    for (String input : List.of(matchingInput, nonMatchingInput)) {
      diagnostics.operations.clear();
      Matcher mMatches = pattern.matcher(input);
      boolean matched = mMatches.matches();
      assertSingleOperationCaptureAgreement(
          operationsFor(pattern), matched, hasCaptures, mMatches.capturesResolved());

      diagnostics.operations.clear();
      Matcher mLookingAt = pattern.matcher(input);
      boolean lookedAt = mLookingAt.lookingAt();
      assertSingleOperationCaptureAgreement(
          operationsFor(pattern), lookedAt, hasCaptures, mLookingAt.capturesResolved());

      diagnostics.operations.clear();
      Matcher mFind = pattern.matcher(input);
      boolean found = mFind.find();
      assertSingleOperationCaptureAgreement(
          operationsFor(pattern), found, hasCaptures, mFind.capturesResolved());
      if (found && hasCaptures) {
        mFind.group(1);
        diagnostics.operations.clear();
        Matcher mPostDemandFind = pattern.matcher(input);
        boolean foundAgain = mPostDemandFind.find();
        assertSingleOperationCaptureAgreement(
            operationsFor(pattern), foundAgain, hasCaptures, mPostDemandFind.capturesResolved());
      }

      String captureReplacement = hasCaptures ? "$1" : "x";
      for (String replacement : List.of("x", captureReplacement)) {
        diagnostics.operations.clear();
        assertThat(pattern.matcher(input).replaceFirst(replacement)).isNotNull();
        assertCaptureStrategyMatchesMode(operationsFor(pattern));

        diagnostics.operations.clear();
        assertThat(pattern.matcher(input).replaceAll(replacement)).isNotNull();
        assertCaptureStrategyMatchesMode(operationsFor(pattern));
      }
    }
  }

  private static Stream<Arguments> captureAttributionAlignmentCases() {
    return Stream.of(
        Arguments.of("^([a-z]+):(\\d+)$", "abc:123", "abc:nope"),
        Arguments.of("([a-z]+):(\\d+)", "abc:123", "nope"),
        Arguments.of("(a+?)b", "aab", "zzz"),
        Arguments.of("(a+|ab)c", "abc", "zzz"),
        Arguments.of("foo(a+)b", "xxfooaab", "fooxxx"),
        Arguments.of("(?is).*\\b(you|your)\\b.*", "here is your token", "nothing"),
        Arguments.of("(\\X)b", "ab", "zz"),
        Arguments.of("\\d{4}-\\d{2}-\\d{2}", "2026-10-30", "nope"));
  }

  private static void assertSingleOperationCaptureAgreement(
      List<OperationDiagnostics> events,
      boolean matched,
      boolean hasCaptures,
      boolean matcherCapturesResolved) {
    assertCaptureStrategyMatchesMode(events);
    assertThat(events)
        .singleElement()
        .satisfies(event -> {
          if (!matched || !hasCaptures) {
            assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
            assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          } else {
            assertThat(event.captureMode() == CaptureMode.EAGER).isEqualTo(matcherCapturesResolved);
          }
        });
  }

  private static void assertCaptureStrategyMatchesMode(List<OperationDiagnostics> events) {
    assertThat(events)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy() != MatchStrategy.NONE)
              .isEqualTo(event.captureMode() == CaptureMode.EAGER);
          if (event.outcome() == MatchOutcome.NO_MATCH
              || event.pattern().analysis().captureCount() == 0) {
            assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
            assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          }
        });
  }

  @ParameterizedTest
  @MethodSource("onePassCapabilityAlignmentCases")
  void onePassCapabilitiesAgreeWithRuntimeExecution(
      String regex,
      EnginePathOptions options,
      String matchingInput,
      boolean expectPrimary,
      boolean expectCaptureExtraction) {
    Pattern.setDiagnostics(diagnostics);
    Pattern pattern = Pattern.compile(regex, 0, options);
    PatternAnalysis analysis = pattern.analysis();

    // Lazy quantifiers rule out primary matching only: OnePass can still extract captures
    // between bounds the DFA has fixed.
    if (analysis.limitations().contains(PatternLimitation.LAZY_SEMANTICS_LIMIT_ONE_PASS)) {
      assertThat(analysis.capabilities()).doesNotContain(PatternCapability.ONE_PASS_PRIMARY);
    }
    if (analysis.limitations().contains(PatternLimitation.NULLABLE_ALTERNATION_LIMITS_ONE_PASS)
        || analysis.limitations().contains(PatternLimitation.GRAPHEME_REQUIRES_EXACT_ENGINE)
        || analysis.captureCount() > OnePass.MAX_CAPTURE_GROUPS - 1
        || !options.onePass()) {
      assertThat(analysis.capabilities())
          .doesNotContain(
              PatternCapability.ONE_PASS_PRIMARY, PatternCapability.ONE_PASS_CAPTURE_EXTRACTION);
    }
    if (analysis.captureCount() == 0) {
      assertThat(analysis.capabilities())
          .doesNotContain(PatternCapability.ONE_PASS_CAPTURE_EXTRACTION);
    }
    assertThat(analysis.capabilities().contains(PatternCapability.ONE_PASS_PRIMARY))
        .isEqualTo(expectPrimary);
    assertThat(analysis.capabilities().contains(PatternCapability.ONE_PASS_CAPTURE_EXTRACTION))
        .isEqualTo(expectCaptureExtraction);

    assertThat(pattern.matcher(matchingInput).matches()).isTrue();
    String lookingAtInput =
        pattern.prog().anchorEnd() || pattern.prog().dollarAnchorEnd()
            ? matchingInput
            : matchingInput + " suffix";
    assertThat(pattern.matcher(lookingAtInput).lookingAt()).isTrue();
    Matcher findMatcher = pattern.matcher("prefix " + matchingInput + " suffix");
    if (!pattern.prog().anchorStart() && !pattern.prog().anchorEnd()) {
      assertThat(findMatcher.find()).isTrue();
      if (analysis.captureCount() > 0) {
        findMatcher.group(1);
      }
    } else {
      Matcher anchoredFind = pattern.matcher(matchingInput);
      assertThat(anchoredFind.find()).isTrue();
      if (analysis.captureCount() > 0) {
        anchoredFind.group(1);
      }
    }
    String replacement = analysis.captureCount() > 0 ? "$1" : "x";
    assertThat(pattern.matcher(matchingInput).replaceFirst(replacement)).isNotNull();
    assertThat(pattern.matcher(matchingInput).replaceAll(replacement)).isNotNull();

    List<OperationDiagnostics> events = operationsFor(pattern);
    boolean ranOnePassPrimary =
        events.stream().anyMatch(event -> event.boundaryStrategy() == MatchStrategy.ONE_PASS);
    boolean ranOnePassCapture =
        events.stream().anyMatch(event -> event.captureStrategy() == MatchStrategy.ONE_PASS);
    boolean ranOnePassAuxiliary =
        events.stream()
            .flatMap(event -> event.auxiliaryStrategies().stream())
            .anyMatch(participation -> participation.strategy() == MatchStrategy.ONE_PASS);

    assertThat(ranOnePassPrimary).isEqualTo(expectPrimary);
    assertThat(ranOnePassCapture).isEqualTo(expectCaptureExtraction);
    if (!expectPrimary && !expectCaptureExtraction) {
      assertThat(ranOnePassAuxiliary).isFalse();
    }
  }

  private static Stream<Arguments> onePassCapabilityAlignmentCases() {
    EnginePathOptions defaults = EnginePathOptions.allEnabled();
    EnginePathOptions onePassDisabled = EnginePathOptions.builder().onePass(false).build();
    // Fixed-offset derivation takes precedence over OnePass submatch when both apply, so disable it
    // on derivable lazy patterns below to verify their OnePass capture-extraction path runs.
    EnginePathOptions fixedOffsetDisabled =
        EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    return Stream.of(
        Arguments.of("^([a-z]+):(\\d+)$", defaults, "abc:123", true, true),
        Arguments.of("([a-z]+):(\\d+)", defaults, "abc:123", true, true),
        Arguments.of("^[a-z]+:\\d+$", defaults, "abc:123", true, false),
        Arguments.of("\\d{4}-\\d{2}-\\d{2}", defaults, "2026-10-30", true, false),
        Arguments.of("(a)*", defaults, "aaa", false, true),
        Arguments.of("^(a|)b$", defaults, "ab", false, false),
        Arguments.of("(a|)b", defaults, "ab", false, false),
        Arguments.of("(a*|b)c", defaults, "ac", false, false),
        Arguments.of("^([a-z]+?)b$", defaults, "aab", false, false),
        Arguments.of("([a-z]+?)b", defaults, "aab", false, false),
        Arguments.of("<([^>]*?)>", fixedOffsetDisabled, "<ab>", false, true),
        Arguments.of("^b*x(?:(a)?b)*?y", defaults, "bxaby", false, true),
        Arguments.of("k=(\\d+?);", fixedOffsetDisabled, "k=12;", false, true),
        Arguments.of("\\b{g}(a+)", defaults, "aaa", false, false),
        Arguments.of("(\\X)", defaults, "a", false, false),
        Arguments.of(
            "(a)".repeat(OnePass.MAX_CAPTURE_GROUPS),
            defaults,
            "a".repeat(OnePass.MAX_CAPTURE_GROUPS),
            false,
            false),
        Arguments.of("(a|ab)c", defaults, "abc", false, false),
        Arguments.of("^([a-z]+):(\\d+)$", onePassDisabled, "abc:123", false, false),
        Arguments.of("([a-z]+):(\\d+)", onePassDisabled, "abc:123", false, false));
  }

  @Test
  void anchoredFastPathMatchesAndLookingAtReportDiagnosticsInFullAndRegionModes() {
    Pattern.setDiagnostics(diagnostics);

    Pattern lit = Pattern.compile("hello_world");
    assertThat(lit.matcher("hello_world").matches()).isTrue();
    assertThat(lit.matcher("hello_worlX").matches()).isFalse();
    assertThat(lit.matcher("hello_world_tail").lookingAt()).isTrue();
    assertThat(lit.matcher("xxhello_worldyy").region(2, 13).matches()).isTrue();
    assertThat(lit.matcher("xxhello_world_tail").region(2, 18).lookingAt()).isTrue();
    assertThat(lit.matcher("short").matches()).isFalse();
    assertThat(lit.matcher(Utf8Input.validated("hello_world".getBytes(UTF_8))).matches()).isTrue();
    assertThat(lit.matcher(Utf8Input.validated("hello_worlX".getBytes(UTF_8))).matches()).isFalse();
    assertThat(operationsFor(lit))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::outcome,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.LOOKING_AT,
                MatchOutcome.MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.LOOKING_AT,
                MatchOutcome.MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.LENGTH,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE));

    // Delegated Unicode-fold literal length failure (>3 non-ASCII code points)
    Pattern unicodeFoldLit = Pattern.compile("(?iu)äöüéà");
    assertThat(unicodeFoldLit.matcher("ÄÖÜÉÀ_extra").matches()).isFalse();
    assertThat(unicodeFoldLit.matcher("ÄÖÜ").matches()).isFalse();
    assertThat(operationsFor(unicodeFoldLit))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::outcome,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.LITERAL,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.LENGTH,
                CaptureMode.NONE));

    // Fold-case literal on UTF-8 delegates to fallback rather than LITERAL
    Pattern foldUtf8 = Pattern.compile("(?i)Hello_World");
    assertThat(foldUtf8.matcher(Utf8Input.validated("hello_world".getBytes(UTF_8))).matches())
        .isTrue();
    assertThat(operationsFor(foldUtf8))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.MATCHES);
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.boundaryStrategy()).isNotEqualTo(MatchStrategy.LITERAL);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
        });

    Pattern quant = Pattern.compile("[a-z]+");
    assertThat(quant.matcher("abcdef").matches()).isTrue();
    assertThat(quant.matcher("abc9ef").matches()).isFalse();
    assertThat(quant.matcher(Utf8Input.validated("abcdef".getBytes(UTF_8))).matches()).isTrue();
    assertThat(operationsFor(quant))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::outcome,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE));

    Pattern single = Pattern.compile("[a-z]");
    assertThat(single.matcher("k").matches()).isTrue();
    assertThat(single.matcher("k_extra").lookingAt()).isTrue();
    assertThat(single.matcher("9_extra").lookingAt()).isFalse();
    assertThat(operationsFor(single))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::outcome,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE),
            tuple(
                MatchOperation.LOOKING_AT,
                MatchOutcome.MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE),
            tuple(
                MatchOperation.LOOKING_AT,
                MatchOutcome.NO_MATCH,
                MatchStrategy.CHARACTER_CLASS,
                CaptureMode.NONE));

    Pattern shiftDfa = Pattern.compile("\\d{3}-\\d{4}");
    assertThat(shiftDfa.matcher("123-4567").matches()).isTrue();
    assertThat(shiftDfa.matcher("123-456x").matches()).isFalse();
    assertThat(shiftDfa.matcher(Utf8Input.validated("123-4567".getBytes(UTF_8))).matches())
        .isTrue();
    assertThat(shiftDfa.matcher("xx123-4567yy").region(2, 10).matches()).isTrue();
    assertThat(shiftDfa.matcher("123-4567").useAnchoringBounds(false).matches()).isTrue();
    List<OperationDiagnostics> shiftEvents = operationsFor(shiftDfa);
    assertThat(shiftEvents).hasSize(5);
    assertThat(shiftEvents.subList(0, 3))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::outcome,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.SHIFT_DFA,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.NO_MATCH,
                MatchStrategy.SHIFT_DFA,
                CaptureMode.NONE),
            tuple(
                MatchOperation.MATCHES,
                MatchOutcome.MATCH,
                MatchStrategy.SHIFT_DFA,
                CaptureMode.NONE));
    assertThat(shiftEvents.subList(3, 5))
        .allSatisfy(event -> {
          assertThat(event.operation()).isEqualTo(MatchOperation.MATCHES);
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.boundaryStrategy()).isNotEqualTo(MatchStrategy.SHIFT_DFA);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.NONE);
        });
  }

  @Test
  void fixedOffsetCaptureDiagnosticsReportFixedOffsetAndFallbackWhenDisabled() {
    Pattern.setDiagnostics(diagnostics);

    Pattern derivable = Pattern.compile("\\b(\\w+)\\b");
    assertThat(derivable.analysis().capabilities())
        .contains(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);

    // Inline replaceAll($1) through replaceDfaOptimized derives captures without building OnePass.
    assertThat(derivable.matcher("hello world").replaceAll("[$1]")).isEqualTo("[hello] [world]");
    assertThat(operationsFor(derivable))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.FIXED_OFFSET);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });

    // Opaque region matches() resolves captures inside the operation via FIXED_OFFSET.
    diagnostics.operations.clear();
    Pattern lazyDerivable = Pattern.compile("([a-z]+?)b");
    Matcher regionMatches = lazyDerivable.matcher("xaabx").region(1, 4);
    assertThat(regionMatches.matches()).isTrue();
    assertThat(regionMatches.group(1)).isEqualTo("aa");
    assertThat(operationsFor(lazyDerivable))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.outcome()).isEqualTo(MatchOutcome.MATCH);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.FIXED_OFFSET);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });

    // Mutation guard: disabling fixed-offset derivation flips the reported strategy back to an
    // engine (OnePass for \b(\w+)\b, BitState for the non-one-pass lazy pattern ([a-z]+?)b).
    EnginePathOptions disabled = EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    Pattern wordNoDeriv = Pattern.compile("\\b(\\w+)\\b", 0, disabled);
    assertThat(wordNoDeriv.analysis().capabilities())
        .doesNotContain(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);
    assertThat(wordNoDeriv.matcher("hello world").replaceAll("[$1]")).isEqualTo("[hello] [world]");
    assertThat(operationsFor(wordNoDeriv))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.ONE_PASS);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });

    Pattern lazyNoDeriv = Pattern.compile("([a-z]+?)b", 0, disabled);
    assertThat(lazyNoDeriv.matcher("xaabx").region(1, 4).matches()).isTrue();
    assertThat(operationsFor(lazyNoDeriv))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });
  }

  @Test
  void derivableCapturesKeepGroupZeroRunnerDiagnostics() {
    Pattern.setDiagnostics(diagnostics);

    Pattern literal = Pattern.compile("(hello)");
    Matcher literalMatcher = literal.matcher("xx hello");
    assertThat(literalMatcher.find()).isTrue();
    assertThat(literalMatcher.group(1)).isEqualTo("hello");
    assertThat(literal.matcher(Utf8Input.validated("é hello".getBytes(UTF_8))).find()).isTrue();
    assertThat(literal.matcher("hello").matches()).isTrue();
    Matcher literalRegion = literal.matcher("xhellox").region(1, 6);
    assertThat(literalRegion.matches()).isTrue();
    assertThat(literalRegion.group(1)).isEqualTo("hello");
    assertThat(operationsFor(literal))
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::boundaryStrategy,
            OperationDiagnostics::captureStrategy,
            OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(
                MatchOperation.FIND,
                MatchStrategy.LITERAL,
                MatchStrategy.NONE,
                CaptureMode.DEFERRED),
            tuple(
                MatchOperation.FIND,
                MatchStrategy.LITERAL,
                MatchStrategy.NONE,
                CaptureMode.DEFERRED),
            tuple(
                MatchOperation.MATCHES,
                MatchStrategy.LITERAL,
                MatchStrategy.NONE,
                CaptureMode.DEFERRED),
            // Opaque region matches() resolves captures before restoring the full input.
            tuple(
                MatchOperation.MATCHES,
                MatchStrategy.LITERAL,
                MatchStrategy.FIXED_OFFSET,
                CaptureMode.EAGER));

    Pattern alternation = Pattern.compile("(foo|bar)");
    Matcher alternationMatcher = alternation.matcher("xx bar");
    assertThat(alternationMatcher.find()).isTrue();
    assertThat(alternationMatcher.group(1)).isEqualTo("bar");
    assertThat(operationsFor(alternation))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL_ALTERNATION);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.DEFERRED);
        });

    Pattern shift = Pattern.compile("([a-z]{3})-(\\d{2})");
    Matcher shiftMatcher = shift.matcher("abc-12");
    assertThat(shiftMatcher.matches()).isTrue();
    assertThat(shiftMatcher.group(2)).isEqualTo("12");
    assertThat(shift.matcher(Utf8Input.validated("xyz-99".getBytes(UTF_8))).matches()).isTrue();
    assertThat(operationsFor(shift))
        .extracting(OperationDiagnostics::boundaryStrategy, OperationDiagnostics::captureMode)
        .containsExactly(
            tuple(MatchStrategy.SHIFT_DFA, CaptureMode.DEFERRED),
            tuple(MatchStrategy.SHIFT_DFA, CaptureMode.DEFERRED));

    // Replacement templates read the captures inside the operation.
    diagnostics.operations.clear();
    assertThat(literal.matcher("a hello b hello").replaceAll("<$1>"))
        .isEqualTo("a <hello> b <hello>");
    assertThat(operationsFor(literal))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.FIXED_OFFSET);
          assertThat(event.captureMode()).isEqualTo(CaptureMode.EAGER);
        });

    // Mutation guard: without derivation the same patterns fall back to capture engines.
    EnginePathOptions disabled = EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    Pattern literalNoDerivation = Pattern.compile("(hello)", 0, disabled);
    assertThat(literalNoDerivation.matcher("hello").matches()).isTrue();
    Pattern shiftNoDerivation = Pattern.compile("([a-z]{3})-(\\d{2})", 0, disabled);
    assertThat(shiftNoDerivation.matcher("abc-12").matches()).isTrue();
    assertThat(operationsFor(literalNoDerivation).getLast().boundaryStrategy())
        .isNotEqualTo(MatchStrategy.LITERAL);
    assertThat(operationsFor(shiftNoDerivation).getLast().boundaryStrategy())
        .isNotEqualTo(MatchStrategy.SHIFT_DFA);
  }

  private List<OperationDiagnostics> operationsFor(Pattern pattern) {
    long patternId = pattern.patternId();
    return diagnostics.operations.stream()
        .filter(event -> event.pattern().patternId() == patternId)
        .toList();
  }

  private void assertCompositeRejection(
      MatchOperation operation, String input, MatchStrategy expectedStrategy) {
    Pattern pattern = Pattern.compile(".*x.*needle.*");
    Matcher matcher = pattern.matcher(input);

    boolean matched =
        switch (operation) {
          case FIND -> matcher.find();
          case MATCHES -> matcher.matches();
          default -> throw new AssertionError("unsupported operation: " + operation);
        };

    assertThat(matched).isFalse();
    assertThat(operationsFor(pattern))
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(expectedStrategy);
          assertThat(event.auxiliaryStrategies())
              .containsExactly(
                  new StrategyParticipation(expectedStrategy, StrategyRole.REJECT_PREFILTER));
        });
  }

  private static final class RecordingDiagnostics extends SafeReMatchDiagnostics {
    final List<PatternCompiledEvent> compilations = new ArrayList<>();
    final List<OperationDiagnostics> operations = new ArrayList<>();

    @Override
    public void onPatternCompiled(PatternCompiledEvent event) {
      compilations.add(event);
    }

    @Override
    public void onOperationCompleted(OperationDiagnostics event) {
      operations.add(event);
    }
  }
}

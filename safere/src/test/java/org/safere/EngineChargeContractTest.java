// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Verifies that every per-character matching engine charges {@link WorkCounter} proportionally to
 * the input it scans and avoids double-counting DFA steps in {@link WorkCounter.Breakdown#total()}.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class EngineChargeContractTest {
  private static final int INPUT_UNITS = 4_096;
  private static final long MIN_CHARGE = INPUT_UNITS / 2L;

  @AfterEach
  void resetDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void forwardDfaFastAndGeneralLoopsChargeWithoutDoubleCounting() {
    EnginePathOptions dfaOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .shiftDfa(false)
            .onePass(false)
            .reverseDfa(false)
            .startRegister(false)
            .bitState(false)
            .build();
    Pattern asciiPattern = Pattern.compile("[a-z]+9", 0, dfaOnly);
    String asciiInput = "a".repeat(INPUT_UNITS);
    assertThat(asciiPattern.matcher("aa").find()).isFalse();
    List<OperationDiagnostics> events = captureOperations();
    WorkCounter.Breakdown asciiWork =
        WorkCounter.countAllForTesting(
            () -> assertThat(asciiPattern.matcher(asciiInput).find()).isFalse());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.DFA));
    assertThat(asciiWork.forwardDfaSteps()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(asciiWork.total()).isGreaterThanOrEqualTo(MIN_CHARGE);

    // Non-ASCII BMP input stays in the general forward DFA loop; it must charge forwardDfaSteps
    // once per step rather than also incrementing units.
    Pattern unicodePattern = Pattern.compile("[α-ω]+9", 0, dfaOnly);
    String unicodeInput = "α".repeat(INPUT_UNITS);
    assertThat(unicodePattern.matcher("αα").find()).isFalse();
    events.clear();
    WorkCounter.Breakdown unicodeWork =
        WorkCounter.countAllForTesting(
            () -> assertThat(unicodePattern.matcher(unicodeInput).find()).isFalse());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.DFA));
    assertThat(unicodeWork.forwardDfaSteps()).isGreaterThanOrEqualTo(INPUT_UNITS);
    assertThat(unicodeWork.units()).isZero();
    assertThat(unicodeWork.total()).isEqualTo(unicodeWork.forwardDfaSteps());
  }

  @Test
  void reverseDfaChargesUnboundedCachedStepsAndPreservesBoundedUnits() {
    Dfa reverse = Pattern.compile("[a-z]+z").reverseDfa();
    assertThat(reverse).isNotNull();
    String input = "a".repeat(INPUT_UNITS) + "z";
    // Warm the cached reverse transitions on a small input first.
    assertThat(reverse.doSearchReverse("aaz", 3, 0, true, true).pos()).isZero();

    WorkCounter.Breakdown unbounded =
        WorkCounter.countAllForTesting(() ->
            assertThat(reverse.doSearchReverse(input, input.length(), 0, true, true).pos())
                .isZero());
    assertThat(unbounded.reverseDfaSteps()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(unbounded.units()).isLessThan(16);
    assertThat(unbounded.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(
            WorkCounter.countReverseDfaStepsForTesting(() ->
                assertThat(reverse.doSearchReverse(input, input.length(), 0, true, true).pos())
                    .isZero()))
        .isGreaterThanOrEqualTo(MIN_CHARGE);

    WorkCounter.DfaWork dfaWork =
        WorkCounter.countDfaWorkForTesting(() ->
            assertThat(reverse.doSearchReverse(input, input.length(), 0, true, true).pos())
                .isZero());
    assertThat(dfaWork.reverseDfaSteps()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(dfaWork.totalWork()).isGreaterThanOrEqualTo(dfaWork.reverseDfaSteps());

    // Non-ASCII BMP input stays in the general reverse DFA loop and routes unbounded steps to
    // reverseDfaSteps as well (without also incrementing units).
    Dfa unicodeReverse = Pattern.compile("[α-ω]+ω").reverseDfa();
    assertThat(unicodeReverse).isNotNull();
    String unicodeInput = "α".repeat(INPUT_UNITS) + "ω";
    assertThat(unicodeReverse.doSearchReverse("ααω", 3, 0, true, true).pos()).isZero();
    WorkCounter.Breakdown unicodeUnbounded =
        WorkCounter.countAllForTesting(() ->
            assertThat(
                    unicodeReverse
                        .doSearchReverse(unicodeInput, unicodeInput.length(), 0, true, true)
                        .pos())
                .isZero());
    assertThat(unicodeUnbounded.reverseDfaSteps()).isGreaterThanOrEqualTo(INPUT_UNITS);
    assertThat(unicodeUnbounded.units()).isZero();
    assertThat(unicodeUnbounded.total()).isEqualTo(unicodeUnbounded.reverseDfaSteps());

    StringInputScanner scanner = new StringInputScanner(input);
    WorkCounter.Breakdown bounded =
        WorkCounter.countAllForTesting(() ->
            assertThat(
                    reverse
                        .doSearchReverse(scanner, input.length(), 0, true, true, INPUT_UNITS + 8)
                        .pos())
                .isZero());
    assertThat(bounded.units()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(bounded.reverseDfaSteps()).isZero();
  }

  @Test
  void onePassChargesFullStringAndGeneralLoops() {
    EnginePathOptions onePassOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .shiftDfa(false)
            .dfa(false)
            .reverseDfa(false)
            .startRegister(false)
            .bitState(false)
            .build();
    Pattern pattern = Pattern.compile("^([a-z]+):(\\d+)$", 0, onePassOnly);
    String input = "a".repeat(INPUT_UNITS) + ":7";
    List<OperationDiagnostics> events = captureOperations();

    // Full String matches() exercises OnePass.terminalStringEndState.
    WorkCounter.Breakdown matchesWork =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(input).matches()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS));
    assertThat(matchesWork.units()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(matchesWork.total()).isGreaterThanOrEqualTo(MIN_CHARGE);

    // lookingAt() uses OnePass only without an end anchor, exercising OnePass.search.
    Pattern lookingAtPattern = Pattern.compile("^([a-z]+):(\\d+)", 0, onePassOnly);
    events.clear();
    WorkCounter.Breakdown lookingAtWork =
        WorkCounter.countAllForTesting(
            () -> assertThat(lookingAtPattern.matcher(input).lookingAt()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS));
    assertThat(lookingAtWork.units()).isGreaterThanOrEqualTo(MIN_CHARGE);

    // UTF-8 matches() exercises OnePass.terminalUtf8EndState.
    Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
    events.clear();
    WorkCounter.Breakdown utf8Work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(utf8).matches()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS));
    assertThat(utf8Work.units()).isGreaterThanOrEqualTo(MIN_CHARGE);

    // UTF-8 lookingAt() on a non-terminal pattern exercises the non-String branch of
    // OnePass.search.
    events.clear();
    WorkCounter.Breakdown utf8LookingAtWork =
        WorkCounter.countAllForTesting(
            () -> assertThat(lookingAtPattern.matcher(utf8).lookingAt()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.ONE_PASS));
    assertThat(utf8LookingAtWork.units()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  @Test
  void shiftDfaChargesMatches() {
    EnginePathOptions shiftOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .shiftDfa(true)
            .onePass(false)
            .dfa(false)
            .reverseDfa(false)
            .startRegister(false)
            .bitState(false)
            .lazyCaptureExtraction(false)
            .build();
    Pattern pattern = Pattern.compile("[ab]+c", 0, shiftOnly);
    String input = "a".repeat(INPUT_UNITS) + "c";
    List<OperationDiagnostics> events = captureOperations();

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(input).matches()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.SHIFT_DFA));
    assertThat(work.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  @Test
  void bitStateChargesWhenForced() {
    EnginePathOptions bitStateOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .reverseDfa(false)
            .startRegister(false)
            .bitState(true)
            .lazyCaptureExtraction(false)
            .build();
    Pattern pattern = Pattern.compile("(?:[a-z]+)z", 0, bitStateOnly);
    String input = "a".repeat(INPUT_UNITS) + "z";
    assertThat(BitState.maxTextSize(pattern.prog())).isGreaterThanOrEqualTo(input.length());
    List<OperationDiagnostics> events = captureOperations();

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(input).matches()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE));
    assertThat(work.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  @Test
  void startRegisterSearchChargesRepeatedFind() {
    EnginePathOptions startRegisterOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .onePass(false)
            .bitState(false)
            .reverseDfa(true)
            .dfa(true)
            .startRegister(true)
            .build();
    Pattern pattern = Pattern.compile("[a-z]+[0-9]", 0, startRegisterOnly);
    String input = "a".repeat(INPUT_UNITS) + "1";
    // Warm up the search so start-register transitions are populated.
    assertThat(pattern.matcher("aa1").find()).isTrue();
    assertThat(pattern.startRegisterSearch(pattern.getOrCreateThreadCache())).isNotNull();
    List<OperationDiagnostics> events = captureOperations();

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(input).find()).isTrue());
    assertThat(events)
        .singleElement()
        .satisfies(e -> {
          assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(e.reverseDfaSearchCount()).isZero();
        });
    assertThat(work.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  @Test
  void nfaFallbackChargesWhenAllShortcutsAreDisabled() {
    Pattern pattern = Pattern.compile("[a-z]+9", 0, EnginePathTestSupport.ALL_OFF);
    String input = "a".repeat(INPUT_UNITS);
    List<OperationDiagnostics> events = captureOperations();

    WorkCounter.Breakdown work =
        WorkCounter.countAllForTesting(() -> assertThat(pattern.matcher(input).find()).isFalse());
    assertThat(events)
        .singleElement()
        .satisfies(e -> assertThat(e.boundaryStrategy()).isEqualTo(MatchStrategy.NFA));
    assertThat(work.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  @Test
  void patternSetDfaChargesFastAndGeneralLoops() {
    PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    builder.add("[a-z]+9");
    builder.add("[α-ω]+9");
    PatternSet set = builder.compile();
    assertThat(set.match("aa")).isEmpty();

    String ascii = "a".repeat(INPUT_UNITS);
    WorkCounter.Breakdown asciiWork =
        WorkCounter.countAllForTesting(() -> assertThat(set.match(ascii)).isEmpty());
    assertThat(set.cachedDfa()).isNotNull();
    assertThat(set.cachedDfa().lastSearchBailed()).isFalse();
    assertThat(asciiWork.forwardDfaSteps()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(asciiWork.total()).isGreaterThanOrEqualTo(MIN_CHARGE);

    String unicode = "α".repeat(INPUT_UNITS);
    WorkCounter.Breakdown unicodeWork =
        WorkCounter.countAllForTesting(() -> assertThat(set.match(unicode)).isEmpty());
    assertThat(set.cachedDfa().lastSearchBailed()).isFalse();
    assertThat(unicodeWork.forwardDfaSteps()).isGreaterThanOrEqualTo(MIN_CHARGE);
    assertThat(unicodeWork.total()).isGreaterThanOrEqualTo(MIN_CHARGE);
  }

  private static List<OperationDiagnostics> captureOperations() {
    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    return events;
  }
}

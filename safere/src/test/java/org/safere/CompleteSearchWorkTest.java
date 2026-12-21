// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Checks the total work of each complete operation as the input grows. */
@DisabledForCrosscheck("uses SafeRE work counters and engine diagnostics")
@Tag("work-counter")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class CompleteSearchWorkTest {
  // Start after fixed lookahead costs dominate and stay below the checkpoint threshold.
  private static final int[] REPETITIONS = {256, 1024, 4096};
  private static final String REGION_PREFIX = "éaz";
  private static final String REGION_SUFFIX = "zéa";
  private static final Utf8Input UTF8_REPLACEMENT = utf8("x");

  private enum Operation {
    STRING_FIND,
    UTF8_FIND,
    STRING_SPLIT,
    STRING_SPLIT_AS_STREAM,
    STRING_REPLACE_ALL,
    UTF8_REPLACE_ALL
  }

  // Each repeated unit begins with one match and ends with an optional unmatched suffix.
  private record Scenario(
      String regex,
      String match,
      String unmatched,
      MatchStrategy strategy,
      MatchStrategy utf8Strategy,
      boolean boundedRegion,
      EnginePathOptions engineOptions) {
    Scenario(
        String regex,
        String match,
        String unmatched,
        MatchStrategy strategy,
        boolean boundedRegion) {
      this(
          regex,
          match,
          unmatched,
          strategy,
          strategy,
          boundedRegion,
          EnginePathOptions.allEnabled());
    }

    MatchStrategy initialStrategyFor(Operation operation) {
      return switch (operation) {
        case UTF8_FIND, UTF8_REPLACE_ALL -> utf8Strategy;
        default -> strategy;
      };
    }

    boolean usesForwardDfa(Operation operation) {
      // Bounded UTF-8 finds can use a rejection pass before an exact engine selects the match.
      return initialStrategyFor(operation) == MatchStrategy.DFA
          || (boundedRegion && operation == Operation.UTF8_FIND && engineOptions.dfa());
    }

    @Override
    public String toString() {
      return "/"
          + regex
          + "/"
          + (boundedRegion ? " in region" : "")
          + " ("
          + strategy
          + (engineOptions.startRegister() ? "" : ", reverse DFA")
          + ")";
    }
  }

  private static final List<Scenario> SCENARIOS =
      List.of(
          // The region excludes a 'z' that could satisfy the preferred branch of the last match.
          new Scenario("a[^a]*z|a", "a", "-", MatchStrategy.DFA, true),
          new Scenario("\\Xz|é", "é", "-", MatchStrategy.NFA, false),
          new Scenario("(?m)^", "", "é\n", MatchStrategy.DFA, false));

  private static final List<Scenario> REPEATED_SCAN_SCENARIOS =
      List.of(
          new Scenario("a.*z|a", "a", "", MatchStrategy.DFA, false),
          new Scenario(
              "a.*z|a",
              "a",
              "",
              MatchStrategy.DFA,
              MatchStrategy.BIT_STATE,
              true,
              EnginePathOptions.allEnabled()),
          new Scenario(
              "a.*z|a",
              "a",
              "",
              MatchStrategy.DFA,
              MatchStrategy.DFA,
              false,
              EnginePathOptions.builder().startRegister(false).build()),
          new Scenario(
              "a.*z|a",
              "a",
              "",
              MatchStrategy.BIT_STATE,
              MatchStrategy.BIT_STATE,
              false,
              EnginePathOptions.builder().dfa(false).build()),
          new Scenario(
              "a.*z|a",
              "a",
              "",
              MatchStrategy.NFA,
              MatchStrategy.NFA,
              false,
              EnginePathOptions.builder().dfa(false).bitState(false).build()),
          new Scenario("\\G(?:a.*z|a)", "a", "", MatchStrategy.BIT_STATE, false),
          new Scenario("(?:\\X)*z|a", "a", "", MatchStrategy.NFA, false));

  private static Stream<Arguments> operations() {
    return operationCases(SCENARIOS);
  }

  private static Stream<Arguments> repeatedScanOperations() {
    return operationCases(REPEATED_SCAN_SCENARIOS);
  }

  private static Stream<Arguments> operationCases(List<Scenario> scenarios) {
    return scenarios.stream()
        .flatMap(scenario -> {
          // Split takes the whole input, and replaceAll resets the region.
          Stream<Operation> operations =
              scenario.boundedRegion()
                  ? Stream.of(Operation.STRING_FIND, Operation.UTF8_FIND)
                  : Arrays.stream(Operation.values());
          return operations.map(operation -> Arguments.of(scenario, operation));
        });
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("operations")
  void completeOperationWorkScalesWithInputLength(Scenario scenario, Operation operation) {
    assertLinearWork(scenario, operation);
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("repeatedScanOperations")
  void repeatedScanWorkScalesWithInputLength(Scenario scenario, Operation operation) {
    assertLinearWork(scenario, operation);
  }

  @Test
  void cappedTailMemoPreservesLinearWorkPastSaturation() {
    Pattern pattern = Pattern.compile("a.*z|a");
    // 8 KiB cap: saturates and promotes across 4x size steps.
    assertCappedLinearWork(pattern, 8_192, new int[] {8_192, 32_768, 131_072}, 6);
    // 4 KiB tight cap (smaller than one 64-slot block): verify linear 2x scaling past saturation
    // (quadratic rescanning would grow ~4x).
    assertCappedLinearWork(pattern, 4_096, new int[] {65_536, 131_072}, 3);
  }

  @Test
  void tailMemoPreservesLinearWorkAndBoundsMemoryIncludingScratch() {
    // 1. Wide nullable-loop + grapheme pattern (default engine): compact per-state proofs keep
    //    both work linear and full memo memory (including scratch buffers) well under 1 MiB.
    Pattern wideProgress = Pattern.compile("(?:a?b?)+".repeat(520) + "z|a|\\Xz");
    assertWholeLoopLinearWorkAndMemory(
        wideProgress,
        FindTailMemo.DEFAULT_MAX_BYTES,
        new int[] {96, 192, 384},
        3,
        FindTailMemo.DEFAULT_MAX_BYTES,
        false,
        false);

    // 2. Forced NFA on the same wide nullable-loop pattern with a tiny budget smaller than a
    //    single checkpoint bitmap: preserveProofs() retains proofs past cap so work stays linear,
    //    while total memory including scratch buffers stays small and bounded.
    Pattern wideProgressForcedNfa =
        Pattern.compile(
            "(?:a?b?)+".repeat(520) + "z|a",
            0,
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build());
    assertWholeLoopLinearWorkAndMemory(
        wideProgressForcedNfa, 256, new int[] {96, 192, 384}, 3, 128 * 1024L, true, false);

    // 3. Many distinct cyclic phases combined with \X: per-state proofs collapse phases into a
    //    single bitmap per checkpoint, keeping work linear and total memory (including scratch)
    //    under 1 MiB.
    Pattern distinctPhases = Pattern.compile("(?:a{251})*z|(?:\\X)*y|a");
    assertWholeLoopLinearWorkAndMemory(
        distinctPhases,
        FindTailMemo.DEFAULT_MAX_BYTES,
        new int[] {16_384, 32_768},
        3,
        FindTailMemo.DEFAULT_MAX_BYTES,
        false,
        false);

    // 4. Many smaller checkpoints filling a tight 8 KiB budget on a wide scalar program: promotes
    //    across levels, preserves linear work, and bounds total memory including scratch buffers.
    Pattern wideProgram =
        Pattern.compile(
            "a(?:[a-y]{0,250}0|[a-y])*z|a|b{0,1000}c|d{0,1000}e|f{0,1000}g"
                + "|h{0,1000}i|j{0,1000}k|l{0,1000}m");
    assertWholeLoopLinearWorkAndMemory(
        wideProgram, 8_192, new int[] {8_192, 16_384, 32_768}, 3, 64 * 1024L, false, true);
  }

  private static void assertWholeLoopLinearWorkAndMemory(
      Pattern pattern,
      long cap,
      int[] sizes,
      int maxRatio,
      long maxTotalBytesIncludingScratch,
      boolean expectEstimatedExceedsCap,
      boolean expectPromotes) {
    // Warm lazy engines outside the measurement.
    Matcher warmup = pattern.matcher("a".repeat(64));
    while (warmup.find()) {
      // warm
    }
    long previousWork = 0;
    for (int size : sizes) {
      String input = "a".repeat(size);
      long[] peakEstimated = {0L};
      long[] peakTotal = {0L};
      long[] peakScratch = {0L};
      int[] maxLevels = {0};
      boolean[] stoppedEarly = {false};
      long work =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            Matcher matcher = pattern.matcher(input);
            matcher.setFindTailMemoMaxBytesForTesting(cap);
            int count = 0;
            while (matcher.find()) {
              count++;
              FindTailMemo memo = matcher.findTailMemoForTesting();
              if (memo != null) {
                long est = memo.peakEstimatedBytes();
                long scratch = memo.scratchBytesForTesting();
                peakEstimated[0] = Math.max(peakEstimated[0], est);
                peakScratch[0] = Math.max(peakScratch[0], scratch);
                peakTotal[0] = Math.max(peakTotal[0], est + scratch);
                maxLevels[0] = Math.max(maxLevels[0], memo.numLevelsForTesting());
                if (memo.stoppedEarly()) {
                  stoppedEarly[0] = true;
                }
              }
            }
            assertThat(count).isEqualTo(size);
          });
      assertThat(stoppedEarly[0])
          .as("tail memo stopped later searches at cap=%d size=%d", cap, size)
          .isTrue();
      assertThat(peakScratch[0])
          .as("scratch bytes measured at cap=%d size=%d", cap, size)
          .isPositive();
      assertThat(peakTotal[0])
          .as("peak total bytes (including scratch) at cap=%d size=%d", cap, size)
          .isPositive()
          .isLessThanOrEqualTo(maxTotalBytesIncludingScratch);
      if (expectEstimatedExceedsCap) {
        assertThat(peakEstimated[0])
            .as("oversized checkpoint exercises preserveProofs() past cap=%d at size=%d", cap, size)
            .isGreaterThan(cap);
      }
      if (expectPromotes) {
        assertThat(maxLevels[0])
            .as("hierarchy promoted at cap=%d size=%d", cap, size)
            .isGreaterThan(1);
      }
      if (previousWork > 0) {
        assertThat(work)
            .as("work at cap=%d size=%d after %d at previous size", cap, size, previousWork)
            .isLessThanOrEqualTo(maxRatio * previousWork + 32);
      }
      previousWork = work;
    }
  }

  private static void assertCappedLinearWork(Pattern pattern, long cap, int[] sizes, int maxRatio) {
    long previousWork = 0;
    for (int size : sizes) {
      String input = "a".repeat(size);
      // Warm lazy engines outside the measurement.
      Matcher warmup = pattern.matcher("a".repeat(64));
      while (warmup.find()) {
        // warm
      }
      long[] peak = {0L};
      int[] levels = {0};
      long work =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            Matcher matcher = pattern.matcher(input);
            matcher.setFindTailMemoMaxBytesForTesting(cap);
            int count = 0;
            while (matcher.find()) {
              count++;
              FindTailMemo memo = matcher.findTailMemoForTesting();
              if (memo != null) {
                peak[0] = Math.max(peak[0], memo.peakEstimatedBytes());
                levels[0] = Math.max(levels[0], memo.numLevelsForTesting());
              }
            }
            assertThat(count).isEqualTo(size);
          });
      assertThat(levels[0])
          .as("hierarchy promoted past saturation at cap=%d size=%d", cap, size)
          .isGreaterThan(1);
      assertThat(peak[0])
          .as("peak memo bytes at cap=%d size=%d", cap, size)
          .isPositive()
          .isLessThanOrEqualTo(cap);
      if (previousWork > 0) {
        assertThat(work)
            .as("work at cap=%d size=%d after %d at previous size", cap, size, previousWork)
            .isLessThanOrEqualTo(maxRatio * previousWork + 32);
      }
      previousWork = work;
    }
  }

  private static void assertLinearWork(Scenario scenario, Operation operation) {
    Pattern pattern = Pattern.compile(scenario.regex(), 0, scenario.engineOptions());
    long previousWork = 0;
    for (int repetitions : REPETITIONS) {
      Runnable task = task(pattern, scenario, operation, repetitions);
      task.run(); // Prepare lazy engines outside the measurement.
      long work = WorkCounter.countWithForwardDfaStepsForTesting(task);
      assertThat(work).as("counted work at %d repetitions", repetitions).isPositive();
      if (previousWork == 0) {
        long forwardSteps = WorkCounter.countForwardDfaStepsForTesting(task);
        if (scenario.usesForwardDfa(operation)) {
          assertThat(forwardSteps).as("forward DFA work").isPositive();
        } else {
          assertThat(forwardSteps).as("forward DFA work on exact fallback").isZero();
        }
      } else {
        // Each input grows by 4x. Allow 50% headroom and a small fixed cost.
        long bound = 6 * previousWork + 32;
        if (repetitions == 1024
            && (operation == Operation.UTF8_FIND || operation == Operation.UTF8_REPLACE_ALL)
            && scenario.usesForwardDfa(operation)) {
          // Cheap byte scans can stay on the DFA for a short sequence. Work counters count every
          // byte in those scans. Allow half a short input per match, then check scaling above it.
          bound += repetitions * 512L;
        }
        assertThat(work)
            .as(
                "work at %d repetitions after %d units at the previous size",
                repetitions, previousWork)
            .isLessThanOrEqualTo(bound);
      }
      previousWork = work;
    }
  }

  private static Stream<Arguments> exactFinds() {
    return Stream.concat(SCENARIOS.stream(), REPEATED_SCAN_SCENARIOS.stream())
        .flatMap(scenario ->
            Stream.of(Operation.STRING_FIND, Operation.UTF8_FIND)
                .filter(operation -> scenario.initialStrategyFor(operation) != MatchStrategy.DFA)
                .map(operation -> Arguments.of(scenario, operation)));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("exactFinds")
  void findSequencesUseTheExactFallback(Scenario scenario, Operation operation) {
    Pattern pattern = Pattern.compile(scenario.regex(), 0, scenario.engineOptions());
    List<MatchStrategy> strategies = new ArrayList<>();
    SafeReMatchDiagnostics previous = Pattern.diagnostics();
    try {
      Pattern.setDiagnostics(
          new SafeReMatchDiagnostics() {
            @Override
            public void onOperationCompleted(OperationDiagnostics event) {
              if (event.outcome() == MatchOutcome.MATCH) {
                strategies.add(event.boundaryStrategy());
              }
            }
          });
      task(pattern, scenario, operation, REPETITIONS[0]).run();
      MatchStrategy first = scenario.initialStrategyFor(operation);
      // The matcher can hand off repeated tail scans from BitState to the NFA.
      assertThat(strategies)
          .as("successful matches for %s", operation)
          .startsWith(first)
          .allMatch(strategy -> strategy == first || strategy == MatchStrategy.NFA);
    } finally {
      Pattern.setDiagnostics(previous);
    }
  }

  private static Runnable task(
      Pattern pattern, Scenario scenario, Operation operation, int repetitions) {
    String unit = scenario.match() + scenario.unmatched();
    String body = unit.repeat(repetitions);
    String prefix = scenario.boundedRegion() ? REGION_PREFIX : "";
    String input = scenario.boundedRegion() ? prefix + body + REGION_SUFFIX : body;
    return switch (operation) {
      case STRING_FIND ->
          () -> {
            Matcher matcher = pattern.matcher(input);
            if (scenario.boundedRegion()) {
              matcher.region(prefix.length(), prefix.length() + body.length());
            }
            checkFinds(
                matcher::find,
                matcher::start,
                matcher::end,
                repetitions,
                prefix.length(),
                unit.length(),
                scenario.match().length());
          };
      case UTF8_FIND -> {
        Utf8Input bytes = utf8(input);
        int start = utf8(prefix).length();
        int stride = utf8(unit).length();
        int width = utf8(scenario.match()).length();
        yield () -> {
          Utf8Matcher matcher = pattern.matcher(bytes);
          if (scenario.boundedRegion()) {
            matcher.region(start, start + stride * repetitions);
          }
          checkFinds(
              matcher::find, matcher::start, matcher::end, repetitions, start, stride, width);
        };
      }
      case STRING_SPLIT, STRING_SPLIT_AS_STREAM -> {
        // An empty match at the start does not produce a leading empty part.
        boolean consumes = !scenario.match().isEmpty();
        String[] expected = new String[repetitions + (consumes ? 1 : 0)];
        Arrays.fill(expected, scenario.unmatched());
        if (consumes) {
          expected[0] = "";
        }
        if (operation == Operation.STRING_SPLIT_AS_STREAM) {
          // The stream discards trailing empty strings. In these inputs either every token
          // is empty or the last token is nonempty.
          String[] tokens = scenario.unmatched().isEmpty() ? new String[0] : expected;
          yield () -> assertThat(pattern.splitAsStream(input).toList()).containsExactly(tokens);
        }
        yield () -> assertThat(pattern.split(input, -1)).containsExactly(expected);
      }
      case STRING_REPLACE_ALL -> {
        String expected = ("x" + scenario.unmatched()).repeat(repetitions);
        yield () -> assertThat(pattern.matcher(input).replaceAll("x")).isEqualTo(expected);
      }
      case UTF8_REPLACE_ALL -> {
        Utf8Input bytes = utf8(input);
        String expected = ("x" + scenario.unmatched()).repeat(repetitions);
        yield () -> {
          ByteArrayOutputStream output = new ByteArrayOutputStream();
          pattern.matcher(bytes).replaceAll(output::write, UTF8_REPLACEMENT);
          assertThat(output.toString(UTF_8)).isEqualTo(expected);
        };
      }
    };
  }

  private static void checkFinds(
      BooleanSupplier find,
      IntSupplier start,
      IntSupplier end,
      int repetitions,
      int first,
      int stride,
      int width) {
    for (int i = 0; i < repetitions; i++) {
      int expectedStart = first + i * stride;
      assertThat(find.getAsBoolean()).as("find at %d", expectedStart).isTrue();
      assertThat(start.getAsInt()).isEqualTo(expectedStart);
      assertThat(end.getAsInt()).isEqualTo(expectedStart + width);
    }
    assertThat(find.getAsBoolean()).as("find after the last expected match").isFalse();
  }

  private static Utf8Input utf8(String text) {
    return Utf8Input.trusted(text.getBytes(UTF_8));
  }
}

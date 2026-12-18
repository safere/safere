// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.openjdk.jmh.infra.Blackhole;
import org.safere.OperationDiagnostics;
import org.safere.Pattern;
import org.safere.PatternSet;
import org.safere.SafeReMatchDiagnostics;
import org.safere.Utf8Input;
import org.safere.Utf8Matcher;
import org.safere.Utf8Sink;

/** Prepared execution state for one SafeRE-specific declarative trial. */
final class SpecializedTrialRunner implements AutoCloseable {
  private static final SafeReMatchDiagnostics NO_OP = new SafeReMatchDiagnostics() {};

  private final Task task;
  private final boolean diagnostics;

  private SpecializedTrialRunner(Task task, boolean diagnostics) {
    this.task = task;
    this.diagnostics = diagnostics;
  }

  static SpecializedTrialRunner prepare(String trialId) {
    return prepare(SpecializedBenchmarkPlan.load().resolve(trialId));
  }

  static SpecializedTrialRunner prepare(SpecializedBenchmarkPlan.Trial trial) {
    return prepare(
        trial,
        trial.workload().expected() == null
            ? null
            : actual -> checkResult(trial.workload(), actual));
  }

  static SpecializedTrialRunner prepare(
      SpecializedBenchmarkPlan.Trial trial, Consumer<Object> check) {
    if (trial.variant() != RegexEngineVariant.SAFERE_STRING
        && trial.variant() != RegexEngineVariant.SAFERE_UTF8
        && trial.variant() != RegexEngineVariant.SAFERE_UTF8_VECTOR) {
      throw new IllegalArgumentException(
          "Specialized SafeRE trial has wrong variant: " + trial.id());
    }
    trial.variant().validateScanProvider();
    DeclarativeBenchmarkPlan.ExpandedWorkload workload = trial.workload();
    return switch (workload.operation()) {
      case PATTERN_SET_MATCHES -> patternSet(workload, inputString(workload), check);
      case UTF8_CAPTURE_BOUNDS -> new SpecializedTrialRunner(captureBounds(workload, check), false);
      case UTF8_DECODE_FIND -> new SpecializedTrialRunner(decodeFind(workload, check), false);
      case UTF8_REPLACEMENT -> new SpecializedTrialRunner(utf8Replacement(workload, check), false);
      case FIND_IN_WINDOW -> new SpecializedTrialRunner(findInWindow(workload, check), false);
      case MATCHER_CONSTRUCTION ->
          new SpecializedTrialRunner(constructUtf8(workload, check), false);
      case ANALYZE_PATTERN -> new SpecializedTrialRunner(analyze(workload, check), false);
      case CACHED_ANALYSIS -> new SpecializedTrialRunner(cachedAnalysis(workload, check), false);
      case COMPILE_AND_ANALYZE ->
          new SpecializedTrialRunner(compileAndAnalyze(workload, check), false);
      case DIAGNOSTICS_FIND -> {
        var previous = Pattern.diagnostics();
        try {
          yield new SpecializedTrialRunner(diagnostics(workload, trial.variant(), check), true);
        } catch (RuntimeException | Error failure) {
          Pattern.setDiagnostics(previous);
          throw failure;
        }
      }
      default ->
          throw new IllegalArgumentException(
              "Unsupported specialized operation: " + workload.operation());
    };
  }

  static SpecializedTrialRunner patternSet(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, String input) {
    return patternSet(
        workload,
        input,
        workload.expected() == null ? null : actual -> checkResult(workload, actual));
  }

  private static SpecializedTrialRunner patternSet(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, String input, Consumer<Object> check) {
    String anchor = stringArgument(workload, "anchor", "unanchored");
    int patternCount = integerArgument(workload, "patternCount", workload.patterns().size());
    PatternSet.Anchor patternAnchor =
        anchor.equals("anchored") ? PatternSet.Anchor.ANCHOR_START : PatternSet.Anchor.UNANCHORED;
    PatternSet.Builder builder = new PatternSet.Builder(patternAnchor);
    for (int i = 0; i < patternCount; i++) {
      builder.add(workload.patterns().get(i % workload.patterns().size()));
    }
    PatternSet patternSet = builder.compile();
    if (workload.resultConsumption() == DeclarativeBenchmarkPlan.ResultConsumption.BOOLEAN) {
      return new SpecializedTrialRunner(booleanTask(check, () -> patternSet.matches(input)), false);
    }
    if (check != null) {
      check.accept(patternSet.match(input));
    }
    return new SpecializedTrialRunner(
        blackhole -> blackhole.consume(patternSet.match(input)), false);
  }

  // Validate the same operation the timed task uses. Keep checks and boxing out of the timed path.
  private static Task booleanTask(Consumer<Object> check, BooleanSupplier operation) {
    if (check != null) {
      check.accept(operation.getAsBoolean());
    }
    return blackhole -> blackhole.consume(operation.getAsBoolean());
  }

  private static void checkResult(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Object actual) {
    var value = workload.expected().value();
    Object expected =
        switch (workload.expected().type()) {
          case MATCHING_IDS ->
              value.getAsJsonArray().asList().stream().map(item -> item.getAsInt()).toList();
          case SHA256 -> new BenchmarkExpectations.Digest(value.getAsString());
          case STRING -> value.getAsString();
          case BOOLEAN -> value.getAsBoolean();
          case INTEGER -> value.getAsInt();
          default ->
              throw new IllegalArgumentException(
                  "Unsupported expected result for " + workload.id());
        };
    if (expected instanceof BenchmarkExpectations.Digest)
      actual = BenchmarkExpectations.digest((String) actual);
    if (!expected.equals(actual)) {
      throw new IllegalStateException(
          workload.id() + " expected " + expected + " but got " + actual);
    }
  }

  private static Task captureBounds(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    Utf8Input input = utf8Input(workload);
    int[] groups =
        ((DeclarativeBenchmarkPlan.RecipeIntegerList) workload.arguments().get("groups"))
            .values().stream().mapToInt(Integer::intValue).toArray();
    boolean includeEnd = stringArgument(workload, "bounds", "startEnd").equals("startEnd");
    List<Integer> expectedBounds =
        ((DeclarativeBenchmarkPlan.RecipeIntegerList) workload.arguments().get("expectedBounds"))
            .values();
    List<Integer> observed = new ArrayList<>();
    Utf8Matcher verification = pattern.matcher(input);
    int actual = 0;
    while (verification.find()) {
      for (int group : groups) {
        int start = verification.start(group);
        int end = verification.end(group);
        observed.add(start);
        observed.add(end);
        actual += start + (includeEnd ? end : 0);
      }
    }
    if (check != null) {
      check.accept(actual);
    }
    if (!observed.equals(expectedBounds)) {
      throw new IllegalStateException(workload.id() + " capture bounds mismatch: " + observed);
    }
    return blackhole -> {
      Utf8Matcher matcher = pattern.matcher(input);
      int sum = 0;
      while (matcher.find()) {
        for (int group : groups) {
          sum += matcher.start(group);
          if (includeEnd) {
            sum += matcher.end(group);
          }
        }
      }
      blackhole.consume(sum);
    };
  }

  private static Task decodeFind(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    byte[] bytes = BenchmarkData.get().getInputBytes(workload.inputIds().getFirst());
    return booleanTask(
        check, () -> pattern.matcher(new String(bytes, StandardCharsets.UTF_8)).find());
  }

  private static Task utf8Replacement(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    Utf8Input input = utf8Input(workload);
    Utf8Input replacement =
        Utf8Input.validated(
            stringArgument(workload, "replacement", "").getBytes(StandardCharsets.UTF_8));
    CountingSink sink = new CountingSink();
    IntSupplier operation =
        () -> {
          sink.reset();
          Utf8Matcher matcher = pattern.matcher(input);
          matcher.replaceAll(sink, replacement);
          return sink.length();
        };
    if (check != null) {
      check.accept(operation.getAsInt());
    }
    return blackhole -> blackhole.consume(operation.getAsInt());
  }

  private static Task findInWindow(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    byte[] storage = BenchmarkData.get().getInputBytes(workload.inputIds().getFirst());
    DeclarativeBenchmarkPlan.LifecycleStep region =
        workload.lifecycle().steps().stream()
            .filter(step -> step.kind() == DeclarativeBenchmarkPlan.LifecycleStepKind.REGION)
            .findFirst()
            .orElseThrow();
    Utf8Input input = Utf8Input.trusted(storage, region.start(), region.end() - region.start());
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    return booleanTask(check, () -> pattern.find(input));
  }

  private static Task constructUtf8(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    byte[] bytes = BenchmarkData.get().getInputBytes(workload.inputIds().getFirst());
    boolean validated = stringArgument(workload, "mode", "trusted").equals("validated");
    if (check != null) {
      check.accept((validated ? Utf8Input.validated(bytes) : Utf8Input.trusted(bytes)).length());
    }
    return blackhole ->
        blackhole.consume(validated ? Utf8Input.validated(bytes) : Utf8Input.trusted(bytes));
  }

  private static Task analyze(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    String regex = workload.patterns().getFirst();
    if (check != null) {
      check.accept(Pattern.compile(regex).matcher("").groupCount());
    }
    return blackhole -> blackhole.consume(Pattern.compile(regex));
  }

  private static Task cachedAnalysis(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    pattern.analysis();
    if (check != null) {
      check.accept(pattern.analysis().captureCount());
    }
    return blackhole -> blackhole.consume(pattern.analysis());
  }

  private static Task compileAndAnalyze(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, Consumer<Object> check) {
    String regex = workload.patterns().getFirst();
    if (check != null) {
      check.accept(Pattern.compile(regex).analysis().captureCount());
    }
    return blackhole -> blackhole.consume(Pattern.compile(regex).analysis());
  }

  private static Task diagnostics(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload,
      RegexEngineVariant variant,
      Consumer<Object> check) {
    String listener = stringArgument(workload, "listener", "disabled");
    Pattern.setDiagnostics(
        switch (listener) {
          case "disabled" -> SafeReMatchDiagnostics.NONE;
          case "noop" -> NO_OP;
          case "longAdder" -> new AggregatingDiagnostics();
          default ->
              throw new IllegalArgumentException("Unknown diagnostics listener: " + listener);
        });
    Pattern pattern = Pattern.compile(workload.patterns().getFirst());
    String action = stringArgument(workload, "action", "find");
    if (variant != RegexEngineVariant.SAFERE_STRING) {
      Utf8Input input = utf8Input(workload);
      return switch (action) {
        case "find" -> booleanTask(check, () -> pattern.matcher(input).find());
        case "booleanFind" -> booleanTask(check, () -> pattern.find(input));
        case "matches" -> booleanTask(check, () -> pattern.matcher(input).matches());
        default ->
            throw new IllegalArgumentException("Unknown UTF-8 diagnostics action: " + action);
      };
    }
    String input = inputString(workload);
    String replacement = stringArgument(workload, "replacement", "");
    return switch (action) {
      case "find" -> booleanTask(check, () -> pattern.matcher(input).find());
      case "matches" -> booleanTask(check, () -> pattern.matcher(input).matches());
      case "replaceAll" -> {
        if (check != null) {
          check.accept(pattern.matcher(input).replaceAll(replacement));
        }
        yield blackhole -> blackhole.consume(pattern.matcher(input).replaceAll(replacement));
      }
      default -> throw new IllegalArgumentException("Unknown diagnostics action: " + action);
    };
  }

  private static String inputString(DeclarativeBenchmarkPlan.ExpandedWorkload workload) {
    return BenchmarkData.get().getInputString(workload.inputIds().getFirst());
  }

  private static Utf8Input utf8Input(DeclarativeBenchmarkPlan.ExpandedWorkload workload) {
    return Utf8Input.trusted(BenchmarkData.get().getInputBytes(workload.inputIds().getFirst()));
  }

  private static String stringArgument(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, String name, String defaultValue) {
    DeclarativeBenchmarkPlan.RecipeValue value = workload.arguments().get(name);
    return value == null ? defaultValue : ((DeclarativeBenchmarkPlan.RecipeString) value).value();
  }

  private static int integerArgument(
      DeclarativeBenchmarkPlan.ExpandedWorkload workload, String name, int defaultValue) {
    DeclarativeBenchmarkPlan.RecipeValue value = workload.arguments().get(name);
    return value == null ? defaultValue : ((DeclarativeBenchmarkPlan.RecipeInteger) value).value();
  }

  void run(Blackhole blackhole) {
    task.run(blackhole);
  }

  @Override
  public void close() {
    if (diagnostics) {
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }
  }

  private interface Task {
    void run(Blackhole blackhole);
  }

  private static final class CountingSink implements Utf8Sink {
    private int length;

    @Override
    public void append(byte[] bytes, int offset, int rangeLength) {
      length += rangeLength;
    }

    void reset() {
      length = 0;
    }

    int length() {
      return length;
    }
  }

  private static final class AggregatingDiagnostics extends SafeReMatchDiagnostics {
    private final LongAdder operations = new LongAdder();
    private final LongAdder matches = new LongAdder();

    @Override
    public void onOperationCompleted(OperationDiagnostics event) {
      operations.increment();
      matches.add(event.matchCount());
    }
  }
}

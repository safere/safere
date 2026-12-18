// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.safere.re2ffm.RE2FfmPattern;

/** Collects SafeRE results from a validation plan without timing the operations. */
public final class BenchmarkExpectations {
  private static final Gson GSON = new Gson();

  private BenchmarkExpectations() {}

  record Digest(String hex) {}

  static Digest digest(String text) {
    return new Digest(BenchmarkInputMaterializer.sha256(text.getBytes(StandardCharsets.UTF_8)));
  }

  static boolean rotating(CrossEngineWorkload workload) {
    return workload.operation() == BenchmarkOperation.FIND_ROTATING_UTF16
        || workload.operation() == BenchmarkOperation.COMPILE_AND_FIND_ROTATING_UTF16;
  }

  // Pin one bit per invocation, in order. A single call checks only the first generated input.
  static String rotation(CrossEngineBenchmarkPlan.Trial trial) {
    var workload = trial.workload();
    var bits = new StringBuilder(workload.count());
    String source = workload.patterns().getFirst();
    boolean compileEach =
        workload.operation() == BenchmarkOperation.COMPILE_AND_FIND_ROTATING_UTF16;
    try (var shared = compileEach ? null : trial.variant().compile(source)) {
      for (String text :
          BenchmarkOperation.rotatingUtf16Inputs(workload.seed(), workload.count())) {
        try (var fresh = compileEach ? trial.variant().compile(source) : null) {
          var pattern = compileEach ? fresh : shared;
          bits.append(pattern.find(new RegexEngineVariant.StringRegexInput(text)) ? '1' : '0');
        }
      }
    }
    return bits.toString();
  }

  static boolean probe(CrossEngineBenchmarkPlan.Trial trial) {
    var workload = trial.workload();
    String text = BenchmarkData.get().getInputString(workload.inputKeys().getFirst());
    Object compiled =
        trial.variant().compileForBenchmark(workload.patterns().getFirst(), workload.flagSet());
    return switch (compiled) {
      case org.safere.Pattern p -> p.matcher(text).find();
      case java.util.regex.Pattern p -> p.matcher(text).find();
      case com.google.re2j.Pattern p -> p.matcher(text).find();
      case RE2FfmPattern p -> p.matcher(text).find();
      default -> throw new IllegalArgumentException(trial.id());
    };
  }

  /** Writes one result per expanded workload lacking an inline expectation. */
  public static void main(String[] args) throws Exception {
    var entries = MaterializedExecutionPlan.load().entriesForRunner("java");
    var plan = CrossEngineBenchmarkPlan.fromMaterialized(entries);
    var results = new JsonObject();
    for (String engine : List.of("safere-string", "safere-utf8")) {
      for (var entry : entries) {
        if (!entry.runnable()
            || !engine.equals(entry.engineId())
            || results.has(entry.workloadId())
            || entry.workload().expected() != null
            || entry.operation() == DeclarativeBenchmarkPlan.Operation.UTF8_CAPTURE_BOUNDS) {
          continue;
        }
        try {
          Object actual;
          if (SpecializedBenchmarkPlan.isSpecialized(entry.operation(), entry.measurement())) {
            var observations = new ArrayList<Object>();
            var trial =
                new SpecializedBenchmarkPlan.Trial(
                    entry.workload(), RegexEngineVariant.fromId(engine));
            try (var _ = SpecializedTrialRunner.prepare(trial, observations::add)) {
              actual = observations.getFirst();
            }
          } else {
            var trial = plan.resolve(entry.id());
            actual =
                rotating(trial.workload())
                    ? digest(rotation(trial))
                    : CrossEngineTrialRunner.observe(trial);
          }
          results.add(entry.workloadId(), encode(actual));
        } catch (RuntimeException e) {
          throw new IllegalStateException(entry.id(), e);
        }
      }
    }
    Files.writeString(Path.of(args[0]), results.toString());
  }

  static JsonObject encode(Object actual) {
    var result = new JsonObject();
    if (actual == null) {
      result.addProperty("type", "absent");
      result.addProperty("value", false);
      return result;
    }
    if (actual instanceof String text && text.length() > 120) {
      actual = digest(text);
    }
    String type =
        switch (actual) {
          case Digest _ -> "sha256";
          case String _ -> "string";
          case Integer _ -> "integer";
          case Boolean _ -> "boolean";
          case List<?> _ -> "matchingIds";
          default -> throw new IllegalArgumentException("Unexpected result " + actual);
        };
    result.addProperty("type", type);
    result.add("value", GSON.toJsonTree(actual instanceof Digest hash ? hash.hex() : actual));
    return result;
  }
}

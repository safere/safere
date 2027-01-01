// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import java.util.List;
import org.openjdk.jmh.infra.Blackhole;

/** Checks Java verification trials without starting JMH or publishing scores. */
public final class BenchmarkValidation {
  private BenchmarkValidation() {}

  /** Validates the materialized plan for the current JVM's scan provider. */
  public static void main(String[] args) {
    String provider = System.getProperty("safere.benchmark.scanProvider", "default");
    var entries = MaterializedExecutionPlan.load().entriesForRunner("java");
    for (var entry : entries) {
      if (entry.runnable()
          && entry.workload().expected() == null
          && entry.operation() != DeclarativeBenchmarkPlan.Operation.UTF8_CAPTURE_BOUNDS) {
        throw new IllegalArgumentException("Missing verification for " + entry.id());
      }
    }
    validate(entries, provider);
  }

  static void validate(List<MaterializedExecutionPlan.Entry> entries, String provider) {
    var crossEngine = CrossEngineBenchmarkPlan.fromMaterialized(entries);
    // Tasks without a setup check still need their normal result sink.
    var sink =
        new Blackhole(
            "Today's password is swordfish. I understand instantiating Blackholes directly is"
                + " dangerous.");
    int checked = 0;
    int executed = 0;
    int failed = 0;
    for (var entry : entries) {
      var mode = entry.measurement().mode();
      if (!entry.runnable()
          || (mode != DeclarativeBenchmarkPlan.MeasurementMode.AVERAGE_TIME
              && mode != DeclarativeBenchmarkPlan.MeasurementMode.COMPILE_ONLY)
          || !BenchmarkCollectionPlan.matchesScanProvider(entry.id(), provider)) {
        continue;
      }
      try {
        boolean expected = entry.workload().expected() != null;
        if (SpecializedBenchmarkPlan.isSpecialized(entry.operation(), entry.measurement())) {
          var trial =
              new SpecializedBenchmarkPlan.Trial(
                  entry.workload(), RegexEngineVariant.fromId(entry.engineId()));
          try (var runner = SpecializedTrialRunner.prepare(trial)) {
            // Preparation checks declared results and any required capture bounds.
            if (entry.operation() == DeclarativeBenchmarkPlan.Operation.UTF8_CAPTURE_BOUNDS) {
              expected = true;
            } else if (!expected) {
              runner.run(sink);
            }
          }
        } else {
          CrossEngineTrialRunner.validate(crossEngine.resolve(entry.id()), sink);
        }
        if (expected) {
          checked++;
        } else {
          executed++;
        }
      } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
        System.err.println(entry.id() + " failed: " + failure);
        failed++;
      }
    }
    System.out.printf(
        "Java %s checked=%d executed=%d failed=%d%n", provider, checked, executed, failed);
    if (failed != 0 || checked + executed == 0) {
      throw new IllegalStateException("Benchmark validation failed for " + provider);
    }
  }
}

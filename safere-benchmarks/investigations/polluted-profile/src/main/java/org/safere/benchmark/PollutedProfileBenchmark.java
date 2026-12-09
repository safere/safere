// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.JsonObject;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;
import org.safere.benchmark.RegexEngineVariant.CompiledRegex;
import org.safere.benchmark.RegexEngineVariant.MatchCursor;
import org.safere.benchmark.RegexEngineVariant.RegexInput;

/**
 * Compares clean (monomorphic-fork) and polluted (multi-substrate, multi-strategy) JIT profiles on
 * SafeRE workloads.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class PollutedProfileBenchmark {

  /** Materialized workload and SafeRE input representation. */
  @Param({})
  public String pollutedTrial;

  /** Profile condition for the forked JVM ({@code clean}, {@code polluted}, or ablation modes). */
  @Param({"clean", "polluted"})
  public String profile;

  enum ConsumptionMode {
    FIND_FIRST,
    FIND_ALL_COUNT,
    MATCHES,
    REGION_FIND
  }

  private CompiledRegex pattern;
  private RegexInput input;
  private ConsumptionMode consumption;
  private int regionStart;
  private int regionEnd;

  /**
   * Pollutes the JVM when requested, validates the fixture against the JDK using a separate
   * compiled pattern, and prepares the timed pattern and input.
   */
  @Setup(Level.Trial)
  public void setup() {
    BenchmarkData data = BenchmarkData.get();
    JsonObject investigation = data.investigationConfiguration();
    applyProfile(profile, investigation.getAsJsonObject("pollution"));

    var trial = CrossEngineBenchmarkPlan.load().resolve(pollutedTrial);
    var variant = trial.variant();
    var workload = trial.workload();
    if (variant != RegexEngineVariant.SAFERE_STRING && variant != RegexEngineVariant.SAFERE_UTF8) {
      throw new IllegalArgumentException(
          "Polluted-profile investigation requires safere-string or safere-utf8: " + pollutedTrial);
    }
    variant.validateScanProvider();

    JsonObject settings =
        investigation.getAsJsonObject("consumption").getAsJsonObject(workload.id());
    if (settings == null) {
      throw new IllegalArgumentException("Missing consumption config for " + workload.id());
    }
    consumption = ConsumptionMode.valueOf(settings.get("mode").getAsString());
    if (consumption == ConsumptionMode.REGION_FIND) {
      regionStart = settings.get("start").getAsInt();
      regionEnd = settings.get("end").getAsInt();
    }

    input = variant.prepareInputs(data, workload.inputKeys()).getFirst();
    String regex = workload.patterns().getFirst();
    String text = data.getInputString(workload.inputKeys().getFirst());
    try (CompiledRegex validationPattern = variant.compile(regex)) {
      validate(
          trial,
          validationPattern.matcher(input),
          regex,
          text,
          variant == RegexEngineVariant.SAFERE_UTF8,
          consumption,
          regionStart,
          regionEnd);
    }
    pattern = variant.compile(regex);
  }

  static void applyProfile(String profile, JsonObject pollutionConfig) {
    if (profile.equals("clean")) {
      if (ProfilePolluter.isPolluted()) {
        throw new IllegalStateException(
            "Clean profile requested after ProfilePolluter already ran in this JVM "
                + "(use separate JMH forks with -f >= 1)");
      }
      return;
    }
    ProfilePolluter.Mode mode =
        switch (profile) {
          case "polluted" -> ProfilePolluter.Mode.FULL;
          case "pollutedAscii" -> ProfilePolluter.Mode.ASCII;
          case "pollutedUtf16" -> ProfilePolluter.Mode.UTF16_ONLY;
          default -> throw new IllegalArgumentException("Unknown profile: " + profile);
        };
    int rounds = pollutionConfig.get("rounds").getAsInt();
    int replaceSplitRounds = pollutionConfig.get("replaceSplitRounds").getAsInt();
    ProfilePolluter.pollute(mode, rounds, replaceSplitRounds);
  }

  static void validate(
      CrossEngineBenchmarkPlan.Trial trial,
      MatchCursor actual,
      String regex,
      String text,
      boolean utf8,
      ConsumptionMode mode,
      int regionStart,
      int regionEnd) {
    var expected = java.util.regex.Pattern.compile(regex).matcher(text);
    switch (mode) {
      case FIND_FIRST -> {
        boolean matched = expected.find();
        trial.validate(matched);
        if (actual.find() != matched) {
          throw new IllegalStateException("Find result differs from JDK for " + trial.id());
        }
        if (matched) {
          assertBoundsMatch(trial.id(), expected, actual, text, utf8);
        }
      }
      case FIND_ALL_COUNT -> {
        int expectedCount = 0;
        while (expected.find()) {
          expectedCount++;
          if (!actual.find()) {
            throw new IllegalStateException("Missing match in findAllCount for " + trial.id());
          }
          assertBoundsMatch(trial.id(), expected, actual, text, utf8);
        }
        if (actual.find()) {
          throw new IllegalStateException("Extra match in findAllCount for " + trial.id());
        }
        trial.validate(expectedCount);
      }
      case MATCHES -> {
        boolean matched = expected.matches();
        trial.validate(matched);
        if (actual.matches() != matched) {
          throw new IllegalStateException("Matches result differs from JDK for " + trial.id());
        }
      }
      case REGION_FIND -> {
        if (utf8) {
          throw new IllegalArgumentException("REGION_FIND uses String offsets: " + trial.id());
        }
        expected.region(regionStart, regionEnd);
        actual.region(regionStart, regionEnd);
        boolean matched = expected.find();
        trial.validate(matched);
        if (actual.find() != matched) {
          throw new IllegalStateException("Region find result differs from JDK for " + trial.id());
        }
        if (matched) {
          assertBoundsMatch(trial.id(), expected, actual, text, false);
        }
      }
    }
  }

  private static void assertBoundsMatch(
      String trialId,
      java.util.regex.Matcher expected,
      MatchCursor actual,
      String text,
      boolean utf8) {
    int start = expected.start();
    int end = expected.end();
    if (utf8) {
      start = text.substring(0, start).getBytes(UTF_8).length;
      end = text.substring(0, end).getBytes(UTF_8).length;
    }
    if (actual.start(0) != start || actual.end(0) != end) {
      throw new IllegalStateException("Match bounds differ from JDK for " + trialId);
    }
  }

  /** Runs one timed invocation of the configured workload. */
  @Benchmark
  public void run(Blackhole blackhole) {
    MatchCursor matcher = pattern.matcher(input);
    switch (consumption) {
      case FIND_FIRST -> blackhole.consume(matcher.find());
      case FIND_ALL_COUNT -> {
        int count = 0;
        while (matcher.find()) {
          count++;
        }
        blackhole.consume(count);
      }
      case MATCHES -> blackhole.consume(matcher.matches());
      case REGION_FIND -> {
        matcher.region(regionStart, regionEnd);
        blackhole.consume(matcher.find());
      }
    }
  }
}

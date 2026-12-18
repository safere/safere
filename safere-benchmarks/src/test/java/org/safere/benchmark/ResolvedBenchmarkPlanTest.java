// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ResolvedBenchmarkPlanTest {

  @Test
  void captureLengthSumsUseNativeTextUnits() {
    for (String operation : List.of("findAllGroupLengthSum", "matchesGroupLengthSum")) {
      JsonObject data = integerWorkload(operation, captureSum(3, 6));
      JsonObject workload = data.getAsJsonArray("workloads").get(0).getAsJsonObject();
      data.remove("patternProfiles");
      workload.add("patterns", JsonParser.parseString("[\"(é😀)\"]"));
      data.getAsJsonArray("inputs")
          .get(0)
          .getAsJsonObject()
          .getAsJsonObject("recipe")
          .addProperty("text", "é😀");

      JsonObject plan = ResolvedBenchmarkPlan.create(data);
      for (String engine :
          List.of(
              "re2_cpp",
              "pcre2_jit",
              "go_regexp",
              "rust_regex",
              "safere-string",
              "safere-utf8",
              "safere-utf8-vector",
              "jdk-string",
              "dotnet_nonbacktracking")) {
        JsonObject row = entry(plan, "Synthetic.find@" + engine);
        assertThat(row.get("status").getAsString()).as(engine).isEqualTo("runnable");
        JsonObject expected = row.getAsJsonObject("expected");
        boolean bytes = Set.of("re2_cpp", "pcre2_jit", "go_regexp", "rust_regex").contains(engine);
        assertThat(expected.get("value").getAsInt()).as(engine).isEqualTo(bytes ? 6 : 3);
        assertThat(expected.has("utf8Bytes")).isFalse();
      }
    }
  }

  @ParameterizedTest
  @CsvSource(
      textBlock =
          """
          findAllCount,          '{"type":"integer","value":1,"utf8Bytes":1}'
          findAllGroupLengthSum, '{"type":"boolean","value":true,"utf8Bytes":1}'
          findAllGroupLengthSum, '{"type":"integer","value":1,"utf8Bytes":-1}'
          findAllGroupLengthSum, '{"type":"integer","axis":"size","utf8Bytes":1}'
          """)
  void byteLengthOverrideRequiresAFixedIntegerCaptureSum(String operation, String expected) {
    JsonObject data =
        integerWorkload(operation, JsonParser.parseString(expected).getAsJsonObject());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> ResolvedBenchmarkPlan.create(data))
        .withMessageContaining("fixed integer capture length sum");
  }

  @ParameterizedTest
  @CsvSource({"6, 3", "-1, 0", "1, 4", "0, 1"})
  void rejectsInconsistentCaptureLengths(int units, int bytes) {
    JsonObject data = integerWorkload("findAllGroupLengthSum", captureSum(units, bytes));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> ResolvedBenchmarkPlan.create(data))
        .withMessageContaining("UTF-16");
  }

  @ParameterizedTest
  @CsvSource({"0, 0", "1, 1", "1, 3", "2147483647, 2147483647"})
  void acceptsCaptureLengthBounds(int units, int bytes) {
    JsonObject data = integerWorkload("matchesGroupLengthSum", captureSum(units, bytes));
    assertThat(ResolvedBenchmarkPlan.create(data).has("entries")).isTrue();
  }

  private static JsonObject captureSum(int units, int bytes) {
    JsonObject expected = new JsonObject();
    expected.addProperty("type", "integer");
    expected.addProperty("value", units);
    expected.addProperty("utf8Bytes", bytes);
    return expected;
  }

  private static JsonObject integerWorkload(String operation, JsonObject expected) {
    JsonObject data = normalizedData();
    JsonObject workload = data.getAsJsonArray("workloads").get(0).getAsJsonObject();
    workload.addProperty("operation", operation);
    workload.addProperty("resultConsumption", "integer");
    if (!operation.equals("findAllCount")) {
      workload.add("arguments", JsonParser.parseString("{\"groups\":[1]}"));
    }
    if (expected.has("axis")) {
      workload.add("axes", JsonParser.parseString("{\"size\":[1]}"));
    }
    workload.add("expected", expected);
    return data;
  }

  @Test
  void retainedMemoryRejectsOrdinarySearchOperations() {
    JsonObject data = normalizedData();
    JsonObject find = data.getAsJsonArray("workloads").get(0).getAsJsonObject();
    find.getAsJsonObject("measurement").addProperty("mode", "retainedMemory");
    find.getAsJsonObject("measurement").addProperty("timingUnit", "bytes");

    JsonObject plan = ResolvedBenchmarkPlan.create(data);
    for (var engine : ResolvedBenchmarkPlan.engines()) {
      assertThat(entry(plan, "Synthetic.find@" + engine.id()).get("status").getAsString())
          .as(engine.id())
          .isEqualTo("excluded");
    }
  }

  @Test
  void workingMemoryExcludesFfmEvenWithoutRepresentationRestrictions() {
    JsonObject data = normalizedData();
    JsonObject find = data.getAsJsonArray("workloads").get(0).getAsJsonObject();
    find.addProperty("operation", "workingMemory");
    find.addProperty("resultConsumption", "integer");
    JsonObject arguments = new JsonObject();
    arguments.addProperty("count", 1);
    find.add("arguments", arguments);
    find.getAsJsonObject("measurement").addProperty("mode", "retainedMemory");
    find.getAsJsonObject("measurement").addProperty("timingUnit", "bytes");

    JsonObject plan = ResolvedBenchmarkPlan.create(data);
    assertThat(entry(plan, "Synthetic.find@re2-ffm-string-conversion").get("status").getAsString())
        .isEqualTo("excluded");
    for (String engine :
        List.of("safere-utf8", "re2_cpp", "hyperscan", "rust_regex", "dotnet_nonbacktracking")) {
      assertThat(entry(plan, "Synthetic.find@" + engine).get("status").getAsString())
          .as(engine)
          .isEqualTo("runnable");
    }
  }

  @Test
  void pcre2EnablesUnicodeWordBoundaries() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks/benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    for (int size : List.of(256, 4096)) {
      String id = "RegionDecodingBenchmark.unicodeWordBoundary." + size + "@";
      JsonObject pcre2 = entry(plan, id + "pcre2_jit");
      assertThat(pcre2.get("status").getAsString()).isEqualTo("runnable");
      assertThat(pcre2.getAsJsonArray("patterns").get(0).getAsString()).isEqualTo("(*UCP)\\b");
      assertThat(pcre2.getAsJsonObject("expected").get("value").getAsInt()).isEqualTo(2);
      for (String engine :
          List.of("jdk-string", "safere-string", "safere-utf8", "safere-utf8-vector")) {
        JsonObject row = entry(plan, id + engine);
        assertThat(row.get("status").getAsString()).as(engine).isEqualTo("runnable");
        assertThat(row.getAsJsonArray("patterns").get(0).getAsString()).isEqualTo("(?U)\\b");
        assertThat(row.getAsJsonObject("expected").get("value").getAsInt()).isEqualTo(2);
      }
    }
  }

  @Test
  void pcre2GroupsOptionalBoundariesAndExcludesOnlyTheMatchLimitTrial() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks/benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    for (String trial :
        List.of(
            "nullableAssertions.1024",
            "nullableAssertions.32768",
            "optionalBoundaries.8",
            "optionalBoundaries.24")) {
      String id = "NfaEpsilonBenchmark." + trial;
      JsonObject row = entry(plan, id + "@pcre2_jit");
      assertThat(row.get("status").getAsString()).isEqualTo("runnable");
      String canonical =
          entry(plan, id + "@safere-string").getAsJsonArray("patterns").get(0).getAsString();
      assertThat(canonical).contains("\\b?");
      assertThat(row.getAsJsonArray("patterns").get(0).getAsString())
          .isEqualTo(canonical.replace("\\b?", "(?:\\b)?"));
    }
    String prefix = "NfaEpsilonBenchmark.optionalEmptyBranches.";
    assertThat(entry(plan, prefix + "8@pcre2_jit").get("status").getAsString())
        .isEqualTo("runnable");
    JsonObject excluded = entry(plan, prefix + "24@pcre2_jit");
    assertThat(excluded.get("status").getAsString()).isEqualTo("excluded");
    assertThat(excluded.getAsJsonObject("exclusion").get("reason").getAsString())
        .contains("match limit");
  }

  @Test
  void dotnetUsesNativeUnicodeCaseFoldingButCannotMatchSupplementaryLetters() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    var rows =
        plan.getAsJsonArray("entries").asList().stream()
            .map(row -> row.getAsJsonObject())
            .filter(row -> row.get("engineId").getAsString().equals("dotnet_nonbacktracking"))
            .filter(row ->
                row.get("workloadId").getAsString().startsWith("UnicodeCaseFoldingBenchmark."))
            .toList();
    assertThat(rows).hasSize(10);
    for (JsonObject row : rows) {
      assertThat(row.get("status").getAsString()).isEqualTo("runnable");
      assertThat(row.getAsJsonArray("patterns").get(0).getAsString()).contains("(?i)");
    }
    for (int size : List.of(65536, 262144)) {
      String prefix = "RegionDecodingBenchmark.ordinaryNfa";
      String suffix = "." + size + "@dotnet_nonbacktracking";
      JsonObject exclusion = entry(plan, prefix + "Utf16" + suffix).getAsJsonObject("exclusion");
      assertThat(exclusion.get("kind").getAsString()).isEqualTo("explicitTrialExclusion");
      assertThat(exclusion.get("reason").getAsString()).contains("UTF-16", "U+10400");
      assertThat(entry(plan, prefix + "Ascii" + suffix).get("status").getAsString())
          .isEqualTo("runnable");
    }
  }

  @Test
  void nullableRepeatedFindExcludesGoAndRustNativeIteration() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    String workload = "RepeatedClassFindBenchmark.lines.1024@";
    for (String engine : List.of("go_regexp", "rust_regex")) {
      JsonObject row = entry(plan, workload + engine);
      assertThat(row.get("status").getAsString()).isEqualTo("excluded");
      assertThat(row.getAsJsonObject("exclusion").get("reason").getAsString())
          .contains("empty match", "nonempty match");
    }
    for (String engine : List.of("safere-string", "safere-utf8", "re2_cpp")) {
      assertThat(entry(plan, workload + engine).get("status").getAsString()).isEqualTo("runnable");
    }
  }

  @Test
  void quantifiedCapturesKeepCanonicalNamesInRustAndUseRe2SyntaxInGoAndCpp() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks/benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    assertThat(
            entry(plan, "Utf8MatchingBenchmark.captureBounds.named@go_regexp")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("(?P<key>[A-Za-z]+)=(?P<value>[^&]+)");
    List<JsonObject> goRows =
        plan.getAsJsonArray("entries").asList().stream()
            .map(JsonObject.class::cast)
            .filter(row -> row.get("engineId").getAsString().equals("go_regexp"))
            .filter(row -> row.get("status").getAsString().equals("runnable"))
            .filter(row ->
                row.get("workloadId").getAsString().startsWith("QuantifiedCaptureBenchmark."))
            .toList();
    assertThat(goRows).isNotEmpty();
    for (JsonObject row : goRows) {
      String workload = row.get("workloadId").getAsString();
      String canonical =
          entry(plan, workload + "@safere-string").getAsJsonArray("patterns").get(0).getAsString();
      // Go 1.21 accepts (?P<name>...), while (?<name>...) requires a newer Go release.
      assertThat(row.getAsJsonArray("patterns").get(0).getAsString())
          .as(workload)
          .isEqualTo(canonical.replace("(?<retained>", "(?P<retained>"));
      for (String engine : List.of("re2_cpp", "rust_regex")) {
        JsonObject comparison = entry(plan, workload + "@" + engine);
        if (comparison.get("status").getAsString().equals("runnable")) {
          assertThat(comparison.getAsJsonArray("patterns").get(0).getAsString())
              .as("%s %s", workload, engine)
              .isEqualTo(
                  engine.equals("rust_regex")
                      ? canonical
                      : canonical.replace("(?<retained>", "(?P<retained>"));
        }
      }
    }
  }

  @Test
  void quantifiedCapturesHaveNativeComparisonsAndReplacementCapabilityExclusions()
      throws Exception {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks/benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    String prefix = "QuantifiedCaptureBenchmark.nestedGreedy.";
    for (String observation :
        List.of("boolean", "groupZero", "participation", "text", "numbered")) {
      for (String engine :
          List.of(
              "safere-string",
              "safere-utf8",
              "safere-utf8-vector",
              "jdk-string",
              "re2j-string",
              "re2-ffm-string-conversion",
              "re2_cpp",
              "pcre2_jit",
              "go_regexp",
              "rust_regex",
              "dotnet_nonbacktracking")) {
        if (observation.equals("numbered") && engine.equals("pcre2_jit")) {
          continue;
        }
        assertThat(
                entry(plan, prefix + observation + ".match.128@" + engine)
                    .get("status")
                    .getAsString())
            .isEqualTo("runnable");
      }
    }
    for (String engine :
        List.of(
            "safere-utf8",
            "safere-utf8-vector",
            "re2j-string",
            "go_regexp",
            "dotnet_nonbacktracking")) {
      assertThat(entry(plan, prefix + "named.match.128@" + engine).get("status").getAsString())
          .isEqualTo("runnable");
    }
    assertThat(
            entry(plan, prefix + "function.match.128@dotnet_nonbacktracking")
                .get("status")
                .getAsString())
        .isEqualTo("runnable");
    for (String engine :
        List.of("re2j-string", "re2-ffm-string-conversion", "go_regexp", "pcre2_jit")) {
      assertThat(entry(plan, prefix + "function.match.128@" + engine).get("status").getAsString())
          .isEqualTo("excluded");
    }
    assertThat(
            entry(plan, prefix + "numbered.match.128@re2_cpp")
                .getAsJsonObject("arguments")
                .get("replacement")
                .getAsString())
        .isEqualTo("\\1");
    for (String observation : List.of("named", "function")) {
      assertThat(
              entry(plan, prefix + observation + ".match.128@re2_cpp").get("status").getAsString())
          .isEqualTo("excluded");
      assertThat(
              entry(plan, prefix + observation + ".match.128@rust_regex")
                  .get("status")
                  .getAsString())
          .isEqualTo("runnable");
    }
  }

  @Test
  void ffmMatcherOperationsPreserveConversionTimingAndUnsupportedExclusions() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    for (String workload :
        List.of(
            "MatcherApiBenchmark.lookingAt",
            "MatcherApiBenchmark.newMatcherRegionFind",
            "MatcherApiBenchmark.newMatcherRegionMatches")) {
      JsonObject row = entry(plan, workload + "@re2-ffm-string-conversion");
      assertThat(row.get("status").getAsString()).as(workload).isEqualTo("runnable");
      assertThat(row.get("inputRepresentation").getAsString())
          .isEqualTo("javaStringWithTimedUtf8Conversion");
      assertThat(row.getAsJsonObject("lifecycle").get("matcher").getAsString())
          .isEqualTo("newPerInvocation");
    }
    for (String workload :
        List.of(
            "MatcherApiBenchmark.regionFind",
            "MatcherApiBenchmark.regionTokenize.16384",
            "MatcherApiBenchmark.resetAndFind")) {
      JsonObject row = entry(plan, workload + "@re2-ffm-string-conversion");
      assertThat(row.get("status").getAsString()).as(workload).isEqualTo("excluded");
      assertThat(row.getAsJsonObject("exclusion").get("kind").getAsString())
          .isEqualTo("unsupportedTimingBoundary");
      assertThat(row.getAsJsonObject("exclusion").get("reason").getAsString())
          .contains("conversion", "setup");
    }
    JsonObject append = entry(plan, "ReplaceBenchmark.manualReplaceAll@re2-ffm-string-conversion");
    assertThat(append.get("status").getAsString()).isEqualTo("excluded");
    assertThat(append.getAsJsonObject("exclusion").get("reason").getAsString())
        .contains("appendReplacement");
  }

  @Test
  void hyperscanPlansBooleanSearchCompilationAndMatchingPatternIds() throws IOException {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            PatternProfiles.normalizeInline(
                JsonParser.parseString(Files.readString(source)).getAsJsonObject()));
    for (String workload :
        List.of(
            "RegexBenchmark.literalMatch",
            "ApplicationBenchmark.uuidValidation",
            "ExistenceStartBenchmark.wide.singleLine.768",
            "MatcherApiBenchmark.lookingAt",
            "Utf8MatchingBenchmark.window",
            "CompileBenchmark.compileSimple",
            "CompileBenchmark.compileAndFindBoundedRepeatGap",
            "ShiftDfaBenchmark.compileAndMatches.trueFalse.match")) {
      assertThat(entry(plan, workload + "@hyperscan").get("status").getAsString())
          .as(workload)
          .isEqualTo("runnable");
    }
    for (int size : List.of(1024, 32768)) {
      String id = "NfaEpsilonBenchmark.nullableAssertions." + size;
      JsonObject row = entry(plan, id + "@hyperscan");
      assertThat(row.get("status").getAsString()).as(id).isEqualTo("runnable");
      assertThat(row.getAsJsonArray("patterns"))
          .isEqualTo(entry(plan, id + "@pcre2_jit").getAsJsonArray("patterns"));
    }
    for (String anchor : List.of("anchored", "unanchored")) {
      for (String outcome : List.of("Match", "NoMatch")) {
        for (int count : List.of(4, 16, 64)) {
          String id = "PatternSetBenchmark." + anchor + outcome + "." + count + "@hyperscan";
          JsonObject row = entry(plan, id);
          assertThat(row.get("status").getAsString()).as(id).isEqualTo("runnable");
          JsonObject arguments = row.getAsJsonObject("arguments");
          assertThat(arguments.get("anchor").getAsString()).isEqualTo(anchor);
          assertThat(arguments.get("patternCount").getAsInt()).isEqualTo(count);
        }
      }
    }
  }

  @Test
  void nativeColdUnicodeRowsKeepExactSyntaxAndExcludeUnsupportedOptions() throws IOException {
    Path benchmarkDirectory =
        Files.exists(Path.of("benchmark-data.json")) ? Path.of(".") : Path.of("safere-benchmarks");
    JsonObject data =
        JsonParser.parseString(Files.readString(benchmarkDirectory.resolve("benchmark-data.json")))
            .getAsJsonObject();
    JsonObject plan = ResolvedBenchmarkPlan.create(PatternProfiles.normalizeInline(data));
    for (String engine : List.of("re2_cpp", "pcre2_jit", "hyperscan", "go_regexp", "rust_regex")) {
      List<JsonObject> rows =
          plan.getAsJsonArray("entries").asList().stream()
              .map(JsonObject.class::cast)
              .filter(row -> row.get("engineId").getAsString().equals(engine))
              .filter(row ->
                  row.get("workloadId")
                      .getAsString()
                      .startsWith("UnicodeFirstCompileBenchmark.firstCompile."))
              .toList();
      JsonObject block =
          entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.blockBasicLatin.0@" + engine)
              .getAsJsonObject("exclusion");
      assertThat(block.get("kind").getAsString()).isEqualTo("unsupportedSyntax");
      assertThat(block.get("reason").getAsString()).contains("block compilation");
      assertThat(rows).hasSize(36);
      assertThat(rows.stream().filter(row -> row.get("status").getAsString().equals("runnable")))
          .hasSize(engine.equals("pcre2_jit") || engine.equals("rust_regex") ? 11 : 8)
          .allSatisfy(row -> {
            assertThat(row.getAsJsonObject("measurement").get("mode").getAsString())
                .isEqualTo("singleShotColdStart");
            assertThat(row.getAsJsonObject("measurement").get("timingUnit").getAsString())
                .isEqualTo("milliseconds");
            assertThat(row.getAsJsonArray("options")).isEmpty();
          });
      assertThat(
              entry(
                      plan,
                      "UnicodeFirstCompileBenchmark.firstCompile.letter."
                          + "CASE_INSENSITIVE_UNICODE_CASE@"
                          + engine)
                  .getAsJsonObject("exclusion")
                  .get("kind")
                  .getAsString())
          .isEqualTo("unsupportedOptions");
      assertThat(
              entry(
                      plan,
                      "UnicodeFirstCompileBenchmark.firstCompile.word.UNICODE_CHARACTER_CLASS@"
                          + engine)
                  .getAsJsonObject("exclusion")
                  .get("kind")
                  .getAsString())
          .isEqualTo("unsupportedOptions");
      assertThat(
              entry(plan, "UnicodeCompileBenchmark.compile.letter.0@" + engine)
                  .getAsJsonObject("exclusion")
                  .get("kind")
                  .getAsString())
          .isEqualTo("unsupportedFeature");
      if (Set.of("re2_cpp", "go_regexp", "hyperscan").contains(engine)) {
        assertThat(
                entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.alphabetic.0@" + engine)
                    .getAsJsonObject("exclusion")
                    .get("kind")
                    .getAsString())
            .isEqualTo("unsupportedSyntax");
      } else {
        assertThat(
                entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.alphabetic.0@" + engine)
                    .getAsJsonArray("patterns")
                    .get(0)
                    .getAsString())
            .isEqualTo("\\p{Alphabetic}+");
      }
    }
    assertThat(
            entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.scriptLatin.0@re2_cpp")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("\\p{Latin}+");
    assertThat(
            entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.scriptLatin.0@pcre2_jit")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("\\p{sc=Latin}+");
    assertThat(
            entry(plan, "UnicodeFirstCompileBenchmark.firstCompile.word.0@rust_regex")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("\\w+");
  }

  @Test
  void nativeUtf8CaptureBoundsRowsHaveExactProfilesAndExclusions() throws Exception {
    Path source =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject data =
        PatternProfiles.normalizeInline(
            JsonParser.parseString(Files.readString(source)).getAsJsonObject());
    JsonObject plan = ResolvedBenchmarkPlan.create(data);
    List<String> rows =
        List.of(
            "Utf8MatchingBenchmark.repeatedFind.ascii",
            "Utf8MatchingBenchmark.repeatedFind.multibyte",
            "Utf8MatchingBenchmark.captureBounds.numbered",
            "Utf8MatchingBenchmark.captureBounds.named",
            "Utf8MatchingBenchmark.captureBounds.nonparticipating",
            "Utf8MatchingBenchmark.emptyMatchIteration");
    for (String row : rows) {
      assertThat(entry(plan, row + "@safere-utf8").get("status").getAsString())
          .isEqualTo("runnable");
      for (String engine : List.of("re2_cpp", "pcre2_jit", "go_regexp", "rust_regex")) {
        JsonObject runnable = entry(plan, row + "@" + engine);
        assertThat(runnable.get("status").getAsString()).isEqualTo("runnable");
        assertThat(runnable.getAsJsonObject("arguments").getAsJsonArray("expectedBounds"))
            .isNotEmpty();
        assertThat(runnable.getAsJsonObject("expected").get("type").getAsString())
            .isEqualTo("integer");
      }
      JsonObject excluded = entry(plan, row + "@dotnet_nonbacktracking");
      assertThat(excluded.get("status").getAsString()).isEqualTo("excluded");
      assertThat(excluded.getAsJsonObject("exclusion").get("kind").getAsString())
          .isEqualTo("unsupportedOperation");
      for (String engine :
          List.of("safere-string", "jdk-string", "re2j-string", "re2-ffm-string-conversion")) {
        JsonObject stringEntry = entry(plan, row + "@" + engine);
        assertThat(stringEntry.get("status").getAsString()).isEqualTo("excluded");
        assertThat(stringEntry.getAsJsonObject("exclusion").get("kind").getAsString())
            .isEqualTo("unsupportedFeature");
      }
    }
    assertThat(
            entry(plan, "Utf8MatchingBenchmark.captureBounds.named@re2_cpp")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("(?P<key>[A-Za-z]+)=(?P<value>[^&]+)");
  }

  @Test
  void materializationAccountsForCompleteSyntheticWorkloadAndEngineJoin() {
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            normalizedData(),
            List.of(
                engine(
                    "find-only",
                    "java",
                    EnumSet.of(DeclarativeBenchmarkPlan.Feature.FIND),
                    EnumSet.of(DeclarativeBenchmarkPlan.Operation.FIND)),
                engine(
                    "find-and-replace",
                    "alternate",
                    EnumSet.of(
                        DeclarativeBenchmarkPlan.Feature.FIND,
                        DeclarativeBenchmarkPlan.Feature.REPLACE,
                        DeclarativeBenchmarkPlan.Feature.NUMBERED_REPLACEMENT),
                    EnumSet.of(
                        DeclarativeBenchmarkPlan.Operation.FIND,
                        DeclarativeBenchmarkPlan.Operation.REPLACE_ALL))));

    assertThat(plan.get("version").getAsInt()).isEqualTo(ResolvedBenchmarkPlan.VERSION);
    assertThat(plan.get("workloadCount").getAsInt()).isEqualTo(2);
    assertThat(plan.get("engineCount").getAsInt()).isEqualTo(2);
    JsonArray entries = plan.getAsJsonArray("entries");
    assertThat(entries).hasSize(4);
    assertThat(
            entries.asList().stream()
                .map(JsonObject.class::cast)
                .map(ResolvedBenchmarkPlanTest::id))
        .containsExactly(
            "Synthetic.find@find-only",
            "Synthetic.find@find-and-replace",
            "Synthetic.replace@find-only",
            "Synthetic.replace@find-and-replace");
    assertThat(
            entries.asList().stream()
                .map(JsonObject.class::cast)
                .filter(entry -> entry.get("status").getAsString().equals("runnable")))
        .hasSize(3);
    assertThat(
            entries.asList().stream()
                .map(JsonObject.class::cast)
                .filter(entry -> entry.get("status").getAsString().equals("excluded")))
        .singleElement()
        .satisfies(entry -> {
          assertThat(id(entry)).isEqualTo("Synthetic.replace@find-only");
          assertThat(entry.getAsJsonObject("exclusion").get("kind").getAsString())
              .isEqualTo("unsupportedOperation");
        });
  }

  @Test
  void runnableEntriesContainExactSelectedSyntaxAndUnchangedFallback() {
    JsonObject plan =
        ResolvedBenchmarkPlan.create(
            normalizedData(),
            List.of(
                engine(
                    "alternate-engine",
                    "alternate",
                    EnumSet.of(
                        DeclarativeBenchmarkPlan.Feature.FIND,
                        DeclarativeBenchmarkPlan.Feature.REPLACE,
                        DeclarativeBenchmarkPlan.Feature.NUMBERED_REPLACEMENT),
                    EnumSet.of(
                        DeclarativeBenchmarkPlan.Operation.FIND,
                        DeclarativeBenchmarkPlan.Operation.REPLACE_ALL))));

    JsonObject find = entry(plan, "Synthetic.find@alternate-engine");
    JsonObject replace = entry(plan, "Synthetic.replace@alternate-engine");
    assertThat(find.getAsJsonArray("patterns").get(0).getAsString()).isEqualTo("alternate-pattern");
    assertThat(replace.getAsJsonArray("patterns").get(0).getAsString())
        .isEqualTo("unchanged-pattern");
    assertThat(replace.getAsJsonObject("arguments").get("replacement").getAsString())
        .isEqualTo("alternate-replacement");
  }

  @Test
  void explicitTrialExclusionsSurviveResolutionAndMaterializedConsumption() {
    JsonObject data = normalizedData();
    JsonObject find = data.getAsJsonArray("workloads").get(0).getAsJsonObject();
    find.add(
        "trialExclusions",
        JsonParser.parseString(
            """
            [{
              "engineIds": ["jdk-string"],
              "reason": "OpenJDK 26.0.2 throws StackOverflowError for this trial"
            }]
            """));

    JsonObject resolved =
        ResolvedBenchmarkPlan.create(
            data,
            List.of(
                engine(
                    "safere-string",
                    "alternate",
                    EnumSet.of(DeclarativeBenchmarkPlan.Feature.FIND),
                    EnumSet.of(DeclarativeBenchmarkPlan.Operation.FIND)),
                engine(
                    "jdk-string",
                    "alternate",
                    EnumSet.of(DeclarativeBenchmarkPlan.Feature.FIND),
                    EnumSet.of(DeclarativeBenchmarkPlan.Operation.FIND))));

    JsonObject exclusion = entry(resolved, "Synthetic.find@jdk-string");
    assertThat(exclusion.get("status").getAsString()).isEqualTo("excluded");
    assertThat(exclusion.getAsJsonObject("exclusion").get("kind").getAsString())
        .isEqualTo("explicitTrialExclusion");
    assertThat(exclusion.getAsJsonObject("exclusion").get("reason").getAsString())
        .isEqualTo("OpenJDK 26.0.2 throws StackOverflowError for this trial");
    assertThat(entry(resolved, "Synthetic.find@safere-string").get("status").getAsString())
        .isEqualTo("runnable");

    MaterializedExecutionPlan materialized = MaterializedExecutionPlan.parse(resolved);
    assertThat(materialized.resolve("Synthetic.find@jdk-string").exclusion())
        .isEqualTo(
            new MaterializedExecutionPlan.Exclusion(
                "explicitTrialExclusion",
                "OpenJDK 26.0.2 throws StackOverflowError for this trial"));
    CrossEngineBenchmarkPlan collection =
        CrossEngineBenchmarkPlan.fromMaterialized(materialized.entriesForRunner("java"));
    assertThat(collection.trials(CrossEngineWorkload.TimingGroup.NANOSECONDS))
        .extracting(CrossEngineBenchmarkPlan.Trial::id)
        .contains("Synthetic.find@safere-string")
        .doesNotContain("Synthetic.find@jdk-string");
    assertThat(collection.exclusions())
        .extracting(MaterializedExecutionPlan.Entry::id)
        .contains("Synthetic.find@jdk-string");
  }

  private static ResolvedBenchmarkPlan.Engine engine(
      String id,
      String profile,
      EnumSet<DeclarativeBenchmarkPlan.Feature> features,
      EnumSet<DeclarativeBenchmarkPlan.Operation> operations) {
    return new ResolvedBenchmarkPlan.Engine(
        id,
        id,
        "java",
        profile,
        profile,
        new DeclarativeBenchmarkPlan.EngineDeclaration(
            id,
            DeclarativeBenchmarkPlan.InputRepresentation.JAVA_STRING,
            features,
            EnumSet.noneOf(DeclarativeBenchmarkPlan.Flag.class),
            true),
        operations,
        EnumSet.of(DeclarativeBenchmarkPlan.MeasurementMode.AVERAGE_TIME),
        Set.of("0"));
  }

  private static JsonObject normalizedData() {
    return JsonParser.parseString(
            """
            {
              "schemaVersion": 2,
              "inputs": [{
                "id": "input",
                "recipe": {"kind": "literal", "text": "text"},
                "shared": true
              }],
              "workloads": [
                {
                  "id": "Synthetic.find",
                  "operation": "find",
                  "patterns": ["canonical-pattern"],
                  "inputs": ["input"],
                  "resultConsumption": "boolean",
                  "measurement": {"mode": "averageTime", "timingUnit": "nanoseconds"}
                },
                {
                  "id": "Synthetic.replace",
                  "operation": "replaceAll",
                  "patterns": ["unchanged-pattern"],
                  "inputs": ["input"],
                  "arguments": {"replacement": "canonical-replacement"},
                  "requirements": ["numberedReplacement"],
                  "resultConsumption": "string",
                  "measurement": {"mode": "averageTime", "timingUnit": "nanoseconds"}
                }
              ],
              "patternProfiles": {
                "alternate": [{
                  "java": "canonical-pattern",
                  "alternate": "alternate-pattern",
                  "reason": "synthetic alternate"
                }]
              },
              "replacementProfiles": {
                "alternate": [{
                  "java": "canonical-replacement",
                  "alternate": "alternate-replacement",
                  "reason": "synthetic alternate"
                }]
              }
            }
            """)
        .getAsJsonObject();
  }

  private static JsonObject entry(JsonObject plan, String id) {
    return plan.getAsJsonArray("entries").asList().stream()
        .map(JsonObject.class::cast)
        .filter(entry -> id(entry).equals(id))
        .findFirst()
        .orElseThrow();
  }

  private static String id(JsonObject entry) {
    return entry.get("id").getAsString();
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BenchmarkInputMaterializerTest {
  // Historical floors guard against accidental corpus loss. Additions do not raise them.
  private static final int MINIMUM_MATERIALIZED_INPUTS = 419;
  private static final int MINIMUM_DECLARED_WORKLOADS = 354;
  private static final int MINIMUM_EXPANDED_WORKLOADS = 683;

  @TempDir Path tempDirectory;

  @Test
  void materializationRejectsDuplicateVerificationKeysBeforeParsingThePlan() throws IOException {
    Path source = tempDirectory.resolve("benchmark-data.json");
    for (String json :
        List.of(
            """
            {"verification":{"Trial":{},"Trial":{}}}
            """,
            """
            {"verification":{},"verification":{}}
            """,
            """
            {"verification":{"Trial":{"hit":"a","hit":"b","miss":"c"}}}
            """)) {
      Files.writeString(source, json);
      assertThatThrownBy(
              () -> BenchmarkInputMaterializer.main(new String[] {tempDirectory.toString()}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Duplicate JSON key")
          .hasMessageContaining("verification");
    }
  }

  @Test
  void declaredBenchmarkCorpusMaterializesDeterministically() throws IOException {
    JsonObject benchmarkData =
        JsonParser.parseString(Files.readString(Path.of("benchmark-data.json"))).getAsJsonObject();

    Map<String, byte[]> first = BenchmarkInputMaterializer.materialize(benchmarkData);
    Map<String, byte[]> second = BenchmarkInputMaterializer.materialize(benchmarkData);

    Set<String> declaredInputIds =
        DeclarativeBenchmarkPlan.parseInputDeclarations(benchmarkData.getAsJsonArray("inputs"))
            .keySet();
    assertThat(first).hasSizeGreaterThanOrEqualTo(MINIMUM_MATERIALIZED_INPUTS);
    assertThat(first.keySet()).containsExactlyElementsOf(declaredInputIds);
    assertThat(second.keySet()).containsExactlyElementsOf(first.keySet());
    first.forEach((id, bytes) -> assertThat(second.get(id)).as(id).containsExactly(bytes));
    assertThat(text(first, "crossEngine.RegexBenchmark.literalMatch.input")).isEqualTo("hello");
    assertThat(text(first, "pathological.pattern.10")).isEqualTo("a?".repeat(10) + "a".repeat(10));
    assertThat(text(first, "searchScaling.success.1024"))
        .hasSize(1050)
        .endsWith("ABCDEFGHIJKLMNOPQRSTUVWXYZ");
    assertThat(text(first, "fanout.unicode.1024")).hasSize(1024);
  }

  @Test
  void workloadsExerciseTheirIntendedMatchCases() throws Exception {
    BenchmarkInputMaterializer.main(new String[] {".", tempDirectory.toString()});
    BenchmarkData data = BenchmarkData.load(tempDirectory);
    JsonObject plan = data.executionPlan();
    SoftAssertions checks = new SoftAssertions();
    for (int size : List.of(1024, 10240, 102400, 1048576)) {
      for (String operation : List.of("startAnchoredLiteralHit", "startAnchoredFindAllHit")) {
        String id = "SearchScalingBenchmark." + operation + "." + size;
        checks.assertThat(matchStarts(data, plan, id)).as(id).containsExactly(0);
      }
    }
    for (String operation : List.of("findAllCount", "replaceAll")) {
      for (int size : List.of(8192, 65536)) {
        String id = "LiteralAlternationBenchmark." + operation + ".2048." + size;
        checks.assertThat(matchStarts(data, plan, id)).as(id).isNotEmpty();
      }
    }
    for (int size : List.of(1000, 10000, 100000)) {
      String id =
          "RealWorldRegexBenchmark.runBenchmark.turnTitleWhitespaceCjk.noMatchContiguous." + size;
      checks.assertThat(matchStarts(data, plan, id)).as(id).isEmpty();
    }
    checks.assertAll();
  }

  private static List<Integer> matchStarts(BenchmarkData data, JsonObject plan, String id) {
    JsonObject entry = executionEntry(plan, id + "@safere-string");
    String regex = entry.getAsJsonArray("patterns").get(0).getAsString();
    String input = data.getInputString(entry.getAsJsonArray("inputs").get(0).getAsString());
    return Pattern.compile(regex).matcher(input).results().map(MatchResult::start).toList();
  }

  @Test
  void fileRecipePreservesExactUtf8Bytes() throws IOException, NoSuchAlgorithmException {
    byte[] source = "fn main() {value}\nπ\n".getBytes(StandardCharsets.UTF_8);
    Files.createDirectories(tempDirectory.resolve("data"));
    Files.write(tempDirectory.resolve("data/source.txt"), source);
    String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));

    Map<String, byte[]> materialized =
        BenchmarkInputMaterializer.materialize(
            fileInput("data/source.txt", checksum), tempDirectory);

    assertThat(materialized.get("source.code")).containsExactly(source);
  }

  @Test
  void fileRecipeRejectsChecksumMismatchAndPathTraversal() throws IOException {
    Files.createDirectories(tempDirectory.resolve("data"));
    Files.writeString(tempDirectory.resolve("data/source.txt"), "fixture");

    assertThatThrownBy(() ->
            BenchmarkInputMaterializer.materialize(
                fileInput("data/source.txt", "0".repeat(64)), tempDirectory))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("File recipe SHA-256 mismatch: data/source.txt");

    assertThatThrownBy(() ->
            BenchmarkInputMaterializer.materialize(
                fileInput("data/../source.txt", "0".repeat(64)), tempDirectory))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("File recipe path must stay within data: data/../source.txt");
  }

  @Test
  void appendRecipeRejectsUnknownInput() {
    JsonObject benchmarkData =
        JsonParser.parseString(
                """
                {
                  "schemaVersion": 2,
                  "inputs": [{
                    "id": "derived",
                    "recipe": {"kind": "appendInput", "input": "missing", "suffix": "!"},
                    "shared": true
                  }]
                }
                """)
            .getAsJsonObject();

    assertThatThrownBy(() -> BenchmarkInputMaterializer.materialize(benchmarkData))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Input recipe references unknown materialized input: missing");
  }

  @Test
  void appendRecipeRejectsDependencyCycle() {
    JsonObject benchmarkData =
        JsonParser.parseString(
                """
                {
                  "schemaVersion": 2,
                  "inputs": [
                    {
                      "id": "first",
                      "recipe": {"kind": "appendInput", "input": "second", "suffix": "!"},
                      "shared": true
                    },
                    {
                      "id": "second",
                      "recipe": {"kind": "appendInput", "input": "first", "suffix": "?"},
                      "shared": true
                    }
                  ]
                }
                """)
            .getAsJsonObject();

    assertThatThrownBy(() -> BenchmarkInputMaterializer.materialize(benchmarkData))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Cyclic materialized input recipe dependency: first -> second -> first");
  }

  @Test
  void deeplyChainedAppendRecipesMaterializeWithoutUsingTheCallStack() {
    int dependencyCount = 5_000;
    JsonObject benchmarkData = new JsonObject();
    benchmarkData.addProperty("schemaVersion", 2);
    JsonArray inputs = new JsonArray();
    for (int index = dependencyCount; index >= 1; index--) {
      JsonObject declaration = new JsonObject();
      declaration.addProperty("id", "input" + index);
      JsonObject recipe = new JsonObject();
      recipe.addProperty("kind", "appendInput");
      recipe.addProperty("input", "input" + (index - 1));
      recipe.addProperty("suffix", "x");
      declaration.add("recipe", recipe);
      declaration.addProperty("shared", true);
      inputs.add(declaration);
    }
    JsonObject base = new JsonObject();
    base.addProperty("id", "input0");
    JsonObject baseRecipe = new JsonObject();
    baseRecipe.addProperty("kind", "literal");
    baseRecipe.addProperty("text", "");
    base.add("recipe", baseRecipe);
    base.addProperty("shared", true);
    inputs.add(base);
    benchmarkData.add("inputs", inputs);

    Map<String, byte[]> materialized = BenchmarkInputMaterializer.materialize(benchmarkData);

    assertThat(text(materialized, "input" + dependencyCount))
        .isEqualTo("x".repeat(dependencyCount));
  }

  @Test
  void manifestAttributesInputsAndRecordsExactEncodingMetadata() throws Exception {
    JsonObject declaredData =
        JsonParser.parseString(Files.readString(Path.of("benchmark-data.json"))).getAsJsonObject();
    BenchmarkInputMaterializer.main(
        new String[] {
          Path.of(".").toAbsolutePath().normalize().toString(), tempDirectory.toString()
        });

    JsonObject manifest =
        JsonParser.parseString(Files.readString(tempDirectory.resolve("manifest.json")))
            .getAsJsonObject();
    JsonObject entry =
        manifest
            .getAsJsonObject("inputs")
            .getAsJsonObject("crossEngine.RegexBenchmark.literalMatch.input");

    assertThat(entry.get("file").getAsString())
        .isEqualTo("crossEngine/RegexBenchmark/literalMatch/input.txt");
    assertThat(entry.get("shared").getAsBoolean()).isTrue();
    assertThat(entry.get("utf8Bytes").getAsInt()).isEqualTo(5);
    assertThat(entry.get("utf16CodeUnits").getAsInt()).isEqualTo(5);
    assertThat(entry.get("unicodeScalars").getAsInt()).isEqualTo(5);
    assertThat(entry.get("sha256").getAsString())
        .isEqualTo("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
    JsonObject resolvedData = manifest.getAsJsonObject("benchmarkData");
    for (String key : List.of("patternProfiles", "replacementProfiles")) {
      for (JsonElement profile : resolvedData.getAsJsonObject(key).asMap().values()) {
        for (JsonElement item : profile.getAsJsonArray()) {
          assertThat(item.getAsJsonObject().get("unsupported").getAsBoolean()).isTrue();
        }
      }
    }
    assertThat(declarationIds(resolvedData.getAsJsonArray("inputs")))
        .containsExactlyElementsOf(declarationIds(declaredData.getAsJsonArray("inputs")));
    assertThat(manifest.getAsJsonObject("inputs").keySet())
        .containsExactlyElementsOf(
            DeclarativeBenchmarkPlan.parseInputDeclarations(declaredData.getAsJsonArray("inputs"))
                .keySet());
    Set<String> declaredWorkloadIds = declarationIds(declaredData.getAsJsonArray("workloads"));
    assertThat(declaredWorkloadIds).hasSizeGreaterThanOrEqualTo(MINIMUM_DECLARED_WORKLOADS);
    assertThat(declarationIds(resolvedData.getAsJsonArray("workloads")))
        .containsExactlyElementsOf(declaredWorkloadIds);
    JsonObject executionPlan = manifest.getAsJsonObject("executionPlan");
    assertThat(executionPlan.get("version").getAsInt()).isEqualTo(1);
    Set<String> workloadIds = executionPlanIds(executionPlan, "workloadId");
    Set<String> expectedWorkloadIds = expandedWorkloadIds(resolvedData);
    assertThat(expectedWorkloadIds).hasSizeGreaterThanOrEqualTo(MINIMUM_EXPANDED_WORKLOADS);
    assertThat(workloadIds).containsExactlyInAnyOrderElementsOf(expectedWorkloadIds);
    Set<String> engineIds = declarationIds(executionPlan.getAsJsonArray("engines"));
    JsonObject search = executionEntry(executionPlan, "RegexBenchmark.emailFind@hyperscan");
    assertThat(search.get("status").getAsString()).isEqualTo("runnable");
    assertThat(search.get("inputRepresentation").getAsString()).isEqualTo("preexistingUtf8");
    assertThat(
            executionEntry(executionPlan, "RepeatedClassFindBenchmark.lines.1024@hyperscan")
                .getAsJsonObject("exclusion")
                .get("kind")
                .getAsString())
        .isEqualTo("unsupportedOperation");
    Set<String> expectedExecutionIds = new LinkedHashSet<>();
    for (String workloadId : workloadIds) {
      for (String engineId : engineIds) {
        expectedExecutionIds.add(workloadId + "@" + engineId);
      }
    }
    assertThat(executionPlan.get("workloadCount").getAsInt()).isEqualTo(expectedWorkloadIds.size());
    assertThat(executionPlan.get("engineCount").getAsInt()).isEqualTo(engineIds.size());
    assertThat(executionPlan.getAsJsonArray("entries")).hasSize(expectedExecutionIds.size());
    assertThat(executionPlanIds(executionPlan, "id"))
        .containsExactlyInAnyOrderElementsOf(expectedExecutionIds);
    assertThat(
            executionEntry(
                    executionPlan, "UnicodeCompileBenchmark.compile.word.0@dotnet_nonbacktracking")
                .getAsJsonArray("patterns")
                .get(0)
                .getAsString())
        .isEqualTo("\\w+");
    assertThat(
            executionEntry(
                    executionPlan,
                    "RealWorldRegexBenchmark.runBenchmark.fruitSearchQuery.match.1000@dotnet_nonbacktracking")
                .get("status")
                .getAsString())
        .isEqualTo("runnable");
    for (String input : new String[] {"absent", "late"}) {
      for (String engineId :
          new String[] {
            "re2_cpp", "go_regexp", "pcre2_jit", "hyperscan", "dotnet_nonbacktracking"
          }) {
        JsonObject excludedAlphabetic =
            executionEntry(
                executionPlan, "UnicodePrefixBenchmark.alphabetic." + input + ".1024@" + engineId);
        assertThat(excludedAlphabetic.get("status").getAsString()).isEqualTo("excluded");
        assertThat(excludedAlphabetic.getAsJsonObject("exclusion").get("reason").getAsString())
            .contains("Alphabetic");
      }
      assertThat(
              executionEntry(
                      executionPlan,
                      "UnicodePrefixBenchmark.alphabetic." + input + ".1024@rust_regex")
                  .getAsJsonArray("patterns")
                  .get(0)
                  .getAsString())
          .isEqualTo("[\\p{Alphabetic}]+\\d+");

      for (String engine :
          List.of("re2_cpp", "go_regexp", "pcre2_jit", "hyperscan", "rust_regex")) {
        assertThat(
                executionEntry(
                        executionPlan, "UnicodePrefixBenchmark.cjk." + input + ".1024@" + engine)
                    .getAsJsonArray("patterns")
                    .get(0)
                    .getAsString())
            .isEqualTo("[\\x{4E00}-\\x{9FFF}]+\\d+");
      }
      assertThat(
              executionEntry(
                      executionPlan,
                      "UnicodePrefixBenchmark.cjk." + input + ".1024@dotnet_nonbacktracking")
                  .getAsJsonArray("patterns")
                  .get(0)
                  .getAsString())
          .isEqualTo("[\\u4E00-\\u9FFF]+\\d+");
    }
    for (JsonElement engineElement : executionPlan.getAsJsonArray("engines")) {
      String engineId = engineElement.getAsJsonObject().get("id").getAsString();
      assertThat(
              executionPlan.getAsJsonArray("entries").asList().stream()
                  .map(JsonElement::getAsJsonObject)
                  .filter(planEntry -> planEntry.get("engineId").getAsString().equals(engineId))
                  .filter(planEntry ->
                      Set.of("runnable", "excluded")
                          .contains(planEntry.get("status").getAsString())))
          .as(engineId)
          .extracting(planEntry -> planEntry.get("workloadId").getAsString())
          .containsExactlyInAnyOrderElementsOf(workloadIds);
    }
    assertThat(
            executionPlan.getAsJsonArray("entries").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(planEntry ->
                    planEntry
                        .get("workloadId")
                        .getAsString()
                        .equals("CompileBenchmark.compileSimple"))
                .filter(planEntry ->
                    Set.of("re2_cpp", "pcre2_jit", "go_regexp", "rust_regex")
                        .contains(planEntry.get("engineId").getAsString())))
        .hasSize(4)
        .allSatisfy(
            planEntry -> assertThat(planEntry.get("status").getAsString()).isEqualTo("runnable"));
    assertThat(
            resolvedData.getAsJsonArray("workloads").asList().stream()
                .filter(workload ->
                    workload
                        .getAsJsonObject()
                        .get("id")
                        .getAsString()
                        .equals("UnicodeCompileBenchmark.compile.{regex}.{flagSet}"))
                .findFirst()
                .orElseThrow()
                .getAsJsonObject()
                .getAsJsonObject("axes")
                .getAsJsonArray("regex")
                .get(4)
                .getAsJsonObject()
                .get("value")
                .getAsString())
        .isEqualTo("\\p{IsAlphabetic}+");
  }

  @Test
  void emptyRepeatUnitIsRejectedWhenOutputIsRequired() {
    assertThatThrownBy(() -> BenchmarkInputMaterializer.repeatToSize("", 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Repeat unit must not be empty when size is positive");
  }

  @Test
  void emptyRepeatUnitCanProduceEmptyOutput() {
    assertThat(BenchmarkInputMaterializer.repeatToSize("", 0)).isEmpty();
  }

  private static JsonObject fileInput(String path, String sha256) {
    JsonObject data =
        JsonParser.parseString(
                """
                {
                  "schemaVersion": 2,
                  "inputs": [{
                    "id": "source.code",
                    "recipe": {"kind": "file"}
                  }]
                }
                """)
            .getAsJsonObject();
    JsonObject recipe =
        data.getAsJsonArray("inputs").get(0).getAsJsonObject().getAsJsonObject("recipe");
    recipe.addProperty("path", path);
    recipe.addProperty("sha256", sha256);
    return data;
  }

  private static String text(Map<String, byte[]> inputs, String id) {
    return new String(inputs.get(id), StandardCharsets.UTF_8);
  }

  private static JsonObject executionEntry(JsonObject plan, String id) {
    return plan.getAsJsonArray("entries").asList().stream()
        .map(JsonElement::getAsJsonObject)
        .filter(entry -> entry.get("id").getAsString().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private static Set<String> declarationIds(JsonArray declarations) {
    return declarations.asList().stream()
        .map(JsonElement::getAsJsonObject)
        .map(declaration -> declaration.get("id").getAsString())
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private static Set<String> executionPlanIds(JsonObject plan, String property) {
    return plan.getAsJsonArray("entries").asList().stream()
        .map(JsonElement::getAsJsonObject)
        .map(entry -> entry.get(property).getAsString())
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private static Set<String> expandedWorkloadIds(JsonObject data) {
    JsonObject planData = new JsonObject();
    planData.add("schemaVersion", data.get("schemaVersion").deepCopy());
    planData.add("inputs", data.getAsJsonArray("inputs").deepCopy());
    planData.add("workloads", data.getAsJsonArray("workloads").deepCopy());
    return DeclarativeBenchmarkPlan.parse(planData).expandedWorkloads().stream()
        .map(DeclarativeBenchmarkPlan.ExpandedWorkload::id)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }
}

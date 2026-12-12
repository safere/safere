// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.safere.MatchStrategy;
import org.safere.OperationDiagnostics;
import org.safere.Pattern;
import org.safere.SafeReMatchDiagnostics;
import org.safere.StrategyRole;
import org.safere.Utf8Input;
import org.safere.benchmark.PollutedProfileBenchmark.ConsumptionMode;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class PollutedProfileProtocolTest {

  @Test
  void allWorkloadsMatchJdkAndHaveExpectedTrialMatrix() throws Exception {
    JsonObject source = loadBenchmarkData();
    Map<String, byte[]> inputs = BenchmarkInputMaterializer.materialize(source);
    CrossEngineBenchmarkPlan plan =
        CrossEngineBenchmarkPlan.fromMaterialized(
            MaterializedExecutionPlan.parse(ResolvedBenchmarkPlan.create(source))
                .entriesForRunner("java"));
    JsonObject consumption =
        source
            .getAsJsonObject("configuration")
            .getAsJsonObject("investigation")
            .getAsJsonObject("consumption");

    List<CrossEngineBenchmarkPlan.Trial> safereTrials =
        plan.trials(CrossEngineWorkload.TimingGroup.NANOSECONDS).stream()
            .filter(trial ->
                trial.variant() == RegexEngineVariant.SAFERE_STRING
                    || trial.variant() == RegexEngineVariant.SAFERE_UTF8)
            .toList();
    assertThat(safereTrials).hasSize(20);

    for (CrossEngineBenchmarkPlan.Trial trial : safereTrials) {
      String workloadId = trial.workload().id();
      JsonObject settings = consumption.getAsJsonObject(workloadId);
      assertThat(settings).as("consumption config for %s", workloadId).isNotNull();
      ConsumptionMode mode = ConsumptionMode.valueOf(settings.get("mode").getAsString());
      int regionStart = mode == ConsumptionMode.REGION_FIND ? settings.get("start").getAsInt() : 0;
      int regionEnd = mode == ConsumptionMode.REGION_FIND ? settings.get("end").getAsInt() : 0;

      String inputKey = trial.workload().inputKeys().getFirst();
      byte[] bytes = inputs.get(inputKey);
      String text = new String(bytes, UTF_8);
      RegexEngineVariant.RegexInput prepared =
          trial.variant() == RegexEngineVariant.SAFERE_STRING
              ? new RegexEngineVariant.StringRegexInput(text)
              : RegexEngineVariant.utf8Input(bytes);

      String regex = trial.workload().patterns().getFirst();
      try (RegexEngineVariant.CompiledRegex compiled = trial.variant().compile(regex)) {
        PollutedProfileBenchmark.validate(
            trial,
            compiled.matcher(prepared),
            regex,
            text,
            trial.variant() == RegexEngineVariant.SAFERE_UTF8,
            mode,
            regionStart,
            regionEnd);
      }
    }
  }

  @Test
  void dfaWorkloadsExerciseDfaWithoutRejectPrefilterShortCircuit() throws Exception {
    JsonObject source = loadBenchmarkData();
    Map<String, byte[]> inputs = BenchmarkInputMaterializer.materialize(source);
    CrossEngineBenchmarkPlan plan =
        CrossEngineBenchmarkPlan.fromMaterialized(
            MaterializedExecutionPlan.parse(ResolvedBenchmarkPlan.create(source))
                .entriesForRunner("java"));

    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    try {
      for (String trialId :
          List.of(
              "PollutedProfile.dfa.pure@safere-string",
              "PollutedProfile.dfa.pure@safere-utf8",
              "PollutedProfile.dfa.nonAscii@safere-string",
              "PollutedProfile.dfa.nonAscii@safere-utf8")) {
        CrossEngineBenchmarkPlan.Trial trial = plan.resolve(trialId);
        byte[] bytes = inputs.get(trial.workload().inputKeys().getFirst());
        String text = new String(bytes, UTF_8);
        Pattern pattern = Pattern.compile(trial.workload().patterns().getFirst());
        events.clear();
        boolean found =
            trial.variant() == RegexEngineVariant.SAFERE_STRING
                ? pattern.matcher(text).find()
                : pattern.matcher(Utf8Input.validated(bytes)).find();
        assertThat(found).as(trialId).isFalse();
        assertThat(events)
            .as(trialId)
            .singleElement()
            .satisfies(event -> {
              assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
              assertThat(event.forwardDfaSearchCount()).isPositive();
            });
      }

      // Region DFA trial exercises StringRegionInputScanner through DFA.
      CrossEngineBenchmarkPlan.Trial regionTrial =
          plan.resolve("PollutedProfile.dfa.region@safere-string");
      JsonObject regionSettings =
          source
              .getAsJsonObject("configuration")
              .getAsJsonObject("investigation")
              .getAsJsonObject("consumption")
              .getAsJsonObject(regionTrial.workload().id());
      int regionStart = regionSettings.get("start").getAsInt();
      int regionEnd = regionSettings.get("end").getAsInt();
      String regionText =
          new String(inputs.get(regionTrial.workload().inputKeys().getFirst()), UTF_8);
      events.clear();
      assertThat(
              Pattern.compile(regionTrial.workload().patterns().getFirst())
                  .matcher(regionText)
                  .region(regionStart, regionEnd)
                  .find())
          .isFalse();
      assertThat(events)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            assertThat(event.forwardDfaSearchCount()).isPositive();
          });

      // Multiline findAll exercises both forward and reverse DFA searches.
      CrossEngineBenchmarkPlan.Trial multilineTrial =
          plan.resolve("PollutedProfile.dfa.multilineAll@safere-string");
      String multilineText =
          new String(inputs.get(multilineTrial.workload().inputKeys().getFirst()), UTF_8);
      events.clear();
      var matcher =
          Pattern.compile(multilineTrial.workload().patterns().getFirst()).matcher(multilineText);
      int count = 0;
      while (matcher.find()) {
        count++;
      }
      assertThat(count).isEqualTo(96);
      assertThat(events)
          .anySatisfy(event -> {
            assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
            assertThat(event.forwardDfaSearchCount()).isPositive();
            assertThat(event.reverseDfaSearchCount()).isPositive();
          });
    } finally {
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }
  }

  @Test
  void polluterCorpusCoversAllSubstratesOperationsAndStrategies() {
    Set<ProfilePolluter.Substrate> coveredSubstrates =
        EnumSet.noneOf(ProfilePolluter.Substrate.class);
    Set<ProfilePolluter.Operation> coveredOperations =
        EnumSet.noneOf(ProfilePolluter.Operation.class);
    for (ProfilePolluter.Entry entry : ProfilePolluter.CORPUS) {
      coveredSubstrates.addAll(entry.substrates());
      coveredOperations.addAll(entry.operations());
      assertValidRegionBounds(entry.id() + " (full)", entry.fullInput(), entry);
      assertValidRegionBounds(entry.id() + " (ascii)", entry.asciiInput(), entry);
      for (int i = 0; i < entry.asciiInput().length(); i++) {
        assertThat((int) entry.asciiInput().charAt(i))
            .as("Mode.ASCII input for %s must stay Latin-1", entry.id())
            .isLessThanOrEqualTo(0xFF);
      }
    }
    assertThat(coveredSubstrates)
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(ProfilePolluter.Substrate.class));
    assertThat(coveredOperations)
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(ProfilePolluter.Operation.class));

    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    try {
      ProfilePolluter.pollute(ProfilePolluter.Mode.FULL, 2, 1);
    } finally {
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }

    Set<MatchStrategy> boundaryStrategies = EnumSet.noneOf(MatchStrategy.class);
    Set<StrategyRole> auxiliaryRoles = EnumSet.noneOf(StrategyRole.class);
    boolean sawReverseDfa = false;
    for (OperationDiagnostics event : events) {
      boundaryStrategies.add(event.boundaryStrategy());
      event.auxiliaryStrategies().forEach(p -> auxiliaryRoles.add(p.role()));
      if (event.reverseDfaSearchCount() > 0) {
        sawReverseDfa = true;
      }
    }

    assertThat(boundaryStrategies)
        .contains(
            MatchStrategy.LITERAL,
            MatchStrategy.LITERAL_ALTERNATION,
            MatchStrategy.KEYWORD,
            MatchStrategy.CHARACTER_CLASS,
            MatchStrategy.SHIFT_DFA,
            MatchStrategy.ONE_PASS,
            MatchStrategy.DFA);
    assertThat(auxiliaryRoles)
        .contains(StrategyRole.START_ACCELERATION, StrategyRole.REJECT_PREFILTER);
    assertThat(sawReverseDfa).isTrue();
  }

  @Test
  void cleanProfileThrowsAfterPollutionInSameJvm() {
    ProfilePolluter.pollute(ProfilePolluter.Mode.ASCII, 1, 1);
    JsonObject pollutionConfig = new JsonObject();
    pollutionConfig.addProperty("rounds", 1);
    pollutionConfig.addProperty("replaceSplitRounds", 1);
    assertThatThrownBy(() -> PollutedProfileBenchmark.applyProfile("clean", pollutionConfig))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ProfilePolluter already ran");
  }

  private static void assertValidRegionBounds(
      String label, String input, ProfilePolluter.Entry entry) {
    int start = entry.regionStart();
    int end = input.length() - entry.regionEndOffset();
    assertThat(start).as("regionStart for %s", label).isBetween(0, end);
    assertThat(end).as("regionEnd for %s", label).isLessThanOrEqualTo(input.length());
    if (start > 0 && start < input.length()) {
      assertThat(
              Character.isHighSurrogate(input.charAt(start - 1))
                  && Character.isLowSurrogate(input.charAt(start)))
          .as("regionStart for %s must not split a surrogate pair", label)
          .isFalse();
    }
    if (end > 0 && end < input.length()) {
      assertThat(
              Character.isHighSurrogate(input.charAt(end - 1))
                  && Character.isLowSurrogate(input.charAt(end)))
          .as("regionEnd for %s must not split a surrogate pair", label)
          .isFalse();
    }
  }

  private static JsonObject loadBenchmarkData() throws Exception {
    Path path = Path.of("investigations/polluted-profile/benchmark-data.json");
    if (!Files.exists(path)) {
      path = Path.of("safere-benchmarks").resolve(path);
    }
    return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
  }
}

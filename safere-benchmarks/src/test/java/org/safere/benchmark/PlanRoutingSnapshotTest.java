// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.safere.OperationDiagnostics;
import org.safere.Pattern;
import org.safere.PatternAnalysis;
import org.safere.PatternCapability;
import org.safere.PatternCompiledEvent;
import org.safere.PatternLimitation;
import org.safere.SafeReMatchDiagnostics;
import org.safere.StrategyDecision;
import org.safere.StrategyParticipation;

/**
 * Snapshots SafeRE's public-diagnostics routing choices across runnable {@code safere-string} and
 * {@code safere-utf8} benchmark trials on their full materialized inputs.
 *
 * <p>By default this runs in report-only mode: it validates the snapshot and golden format and
 * writes {@code target/plan-routing.diff} (plus a bucketed DFA-search-count report in {@code
 * target/plan-routing.report.tsv}) without failing on drift while the snapshot settles. Pass {@code
 * -Dsafere.planSnapshot.strict=true} to fail on any difference, or {@code
 * -Dsafere.planSnapshot.update=true} to regenerate the checked-in golden.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class PlanRoutingSnapshotTest {
  private static final String GOLDEN_RELATIVE_PATH =
      "src/test/resources/org/safere/benchmark/plan-routing.golden.tsv";
  private static final String UPDATE_PROPERTY = "safere.planSnapshot.update";
  private static final String STRICT_PROPERTY = "safere.planSnapshot.strict";
  private static final int MAX_REPORTED_DIFFS = 50;
  private static final Set<RegexEngineVariant> SNAPSHOT_VARIANTS =
      Set.of(RegexEngineVariant.SAFERE_STRING, RegexEngineVariant.SAFERE_UTF8);

  @Test
  void benchmarkPlanRoutingMatchesGoldenSnapshot(@TempDir Path corpusDir) throws Exception {
    Path benchmarkDir = benchmarkDirectory();
    BenchmarkInputMaterializer.main(new String[] {benchmarkDir.toString(), corpusDir.toString()});
    BenchmarkData data = BenchmarkData.load(corpusDir);
    MaterializedExecutionPlan materialized = MaterializedExecutionPlan.parse(data.executionPlan());
    CrossEngineBenchmarkPlan plan =
        CrossEngineBenchmarkPlan.fromMaterialized(materialized.entriesForRunner("java"));

    List<CrossEngineBenchmarkPlan.Trial> trials = new ArrayList<>();
    for (CrossEngineWorkload.TimingGroup group : CrossEngineWorkload.TimingGroup.values()) {
      for (CrossEngineBenchmarkPlan.Trial trial : plan.trials(group)) {
        if (SNAPSHOT_VARIANTS.contains(trial.variant())) {
          trials.add(trial);
        }
      }
    }
    trials.sort(Comparator.comparing(CrossEngineBenchmarkPlan.Trial::id));
    assertThat(trials).isNotEmpty();

    Map<String, String> actual = new TreeMap<>();
    List<String> reportLines = new ArrayList<>(trials.size());
    TrialRecorder recorder = new TrialRecorder();
    SafeReMatchDiagnostics previous = Pattern.diagnostics();
    Pattern.setDiagnostics(recorder);
    try {
      for (CrossEngineBenchmarkPlan.Trial trial : trials) {
        recorder.reset();
        runOnce(data, trial);
        SnapshotRow row = recorder.toRow(trial);
        actual.put(trial.id(), row.goldenLine());
        reportLines.add(row.reportLine());
      }
    } finally {
      Pattern.setDiagnostics(previous);
    }

    Path targetDir = benchmarkDir.resolve("target");
    Files.createDirectories(targetDir);
    writeLines(targetDir.resolve("plan-routing.actual.tsv"), new ArrayList<>(actual.values()));
    writeLines(targetDir.resolve("plan-routing.report.tsv"), reportLines);

    Path goldenPath = benchmarkDir.resolve(GOLDEN_RELATIVE_PATH);
    if (Boolean.getBoolean(UPDATE_PROPERTY)) {
      Files.createDirectories(goldenPath.getParent());
      writeLines(goldenPath, new ArrayList<>(actual.values()));
    }

    assertThat(goldenPath)
        .as("missing golden file; run with -D%s=true to generate it", UPDATE_PROPERTY)
        .isRegularFile();
    Map<String, String> expected = parseTsv(Files.readAllLines(goldenPath, UTF_8));
    String diff = formatDiff(expected, actual);
    Files.writeString(targetDir.resolve("plan-routing.diff"), diff, UTF_8);

    if (Boolean.getBoolean(STRICT_PROPERTY)) {
      assertThat(diff).as("plan routing snapshot drift").isEmpty();
    }
  }

  @Test
  void diffFormatterGroupsChangesAndCountsDelta() {
    Map<String, String> expected = new TreeMap<>();
    expected.put("FamilyA.one@safere-string", "FamilyA.one@safere-string\tFIND\tboundary=DFA");
    expected.put(
        "FamilyB.removed@safere-string", "FamilyB.removed@safere-string\tFIND\tboundary=NFA");

    Map<String, String> actual = new TreeMap<>();
    actual.put("FamilyA.one@safere-string", "FamilyA.one@safere-string\tFIND\tboundary=ONE_PASS");
    actual.put(
        "FamilyC.added@safere-string", "FamilyC.added@safere-string\tFIND\tboundary=LITERAL");

    String diff = formatDiff(expected, actual);
    assertThat(diff)
        .contains("changed=1 added=1 removed=1")
        .contains("[FamilyA]")
        .contains("- FamilyA.one@safere-string\tFIND\tboundary=DFA")
        .contains("+ FamilyA.one@safere-string\tFIND\tboundary=ONE_PASS")
        .contains("-D" + UPDATE_PROPERTY + "=true");
    assertThat(formatDiff(actual, actual)).isEmpty();
  }

  private static void runOnce(BenchmarkData data, CrossEngineBenchmarkPlan.Trial trial) {
    CrossEngineWorkload workload = trial.workload();
    RegexEngineVariant variant = trial.variant();
    List<RegexEngineVariant.RegexInput> inputs = variant.prepareInputs(data, workload.inputKeys());
    RegexEngineVariant.PreparedReplacement replacement =
        variant.prepareReplacement(workload.replacement());
    List<String> patternSources = workload.patterns();
    if (workload.operation() == BenchmarkOperation.COMPILE) {
      for (String source : patternSources) {
        variant.compileForBenchmark(source, workload.flagSet());
      }
      return;
    }
    List<RegexEngineVariant.CompiledRegex> compiled = new ArrayList<>();
    try {
      if (!workload.operation().compilesDuringMeasurement()) {
        for (String source : patternSources) {
          compiled.add(variant.compile(source));
        }
      }
      workload
          .operation()
          .execute(
              variant,
              patternSources,
              compiled,
              inputs,
              workload.groups(),
              replacement,
              workload.limit(),
              workload.lifecycle(),
              workload.flagSet(),
              workload.seed(),
              workload.count(),
              workload.mode());
    } finally {
      for (RegexEngineVariant.CompiledRegex pattern : compiled.reversed()) {
        pattern.close();
      }
    }
  }

  private static Path benchmarkDirectory() {
    String basedir = System.getProperty("basedir");
    if (basedir != null && !basedir.isBlank()) {
      Path candidate = Path.of(basedir).toAbsolutePath().normalize();
      if (Files.exists(candidate.resolve("benchmark-data.json"))) {
        return candidate;
      }
      Path child = candidate.resolve("safere-benchmarks");
      if (Files.exists(child.resolve("benchmark-data.json"))) {
        return child;
      }
    }
    return Files.exists(Path.of("benchmark-data.json"))
        ? Path.of(".").toAbsolutePath().normalize()
        : Path.of("safere-benchmarks").toAbsolutePath().normalize();
  }

  private static void writeLines(Path path, List<String> lines) throws IOException {
    String content = lines.isEmpty() ? "" : String.join("\n", lines) + "\n";
    Files.writeString(path, content, UTF_8);
  }

  private static Map<String, String> parseTsv(List<String> lines) {
    Map<String, String> rows = new TreeMap<>();
    for (String line : lines) {
      if (line.isEmpty()) {
        continue;
      }
      int tab = line.indexOf('\t');
      assertThat(tab).as("malformed golden line: %s", line).isPositive();
      String id = line.substring(0, tab);
      assertThat(rows.put(id, line)).as("duplicate golden id: %s", id).isNull();
    }
    return rows;
  }

  static String formatDiff(Map<String, String> expected, Map<String, String> actual) {
    Map<String, List<String>> byFamily = new TreeMap<>();
    int changed = 0;
    int added = 0;
    int removed = 0;
    Set<String> allIds = new TreeSet<>();
    allIds.addAll(expected.keySet());
    allIds.addAll(actual.keySet());
    for (String id : allIds) {
      String before = expected.get(id);
      String after = actual.get(id);
      if (before != null && before.equals(after)) {
        continue;
      }
      String family = familyOf(id);
      List<String> entries = byFamily.computeIfAbsent(family, ignored -> new ArrayList<>());
      if (before == null) {
        added++;
        entries.add("+ " + after);
      } else if (after == null) {
        removed++;
        entries.add("- " + before);
      } else {
        changed++;
        entries.add("- " + before + "\n+ " + after);
      }
    }
    if (changed == 0 && added == 0 && removed == 0) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    sb.append(
            String.format(
                "Plan routing snapshot differs: changed=%d added=%d removed=%d%n",
                changed, added, removed))
        .append(
            String.format(
                "Regenerate with: mvn -pl safere-benchmarks test -Dtest=PlanRoutingSnapshotTest"
                    + " -D%s=true%n",
                UPDATE_PROPERTY));
    int emitted = 0;
    for (Map.Entry<String, List<String>> entry : byFamily.entrySet()) {
      if (emitted >= MAX_REPORTED_DIFFS) {
        break;
      }
      sb.append('[').append(entry.getKey()).append("]\n");
      for (String diffEntry : entry.getValue()) {
        if (emitted >= MAX_REPORTED_DIFFS) {
          break;
        }
        sb.append(diffEntry).append('\n');
        emitted++;
      }
    }
    int total = changed + added + removed;
    if (total > emitted) {
      sb.append("... ").append(total - emitted).append(" more differences omitted\n");
    }
    return sb.toString();
  }

  private static String familyOf(String trialId) {
    int dot = trialId.indexOf('.');
    int at = trialId.indexOf('@');
    if (dot > 0 && (at < 0 || dot < at)) {
      return trialId.substring(0, dot);
    }
    return at > 0 ? trialId.substring(0, at) : trialId;
  }

  private static String bucket(long count) {
    if (count == 0) {
      return "0";
    }
    if (count == 1) {
      return "1";
    }
    if (count <= 9) {
      return "2-9";
    }
    return "10+";
  }

  private record SnapshotRow(String goldenLine, String reportLine) {}

  private static final class TrialRecorder extends SafeReMatchDiagnostics {
    private final Set<String> boundary = new TreeSet<>();
    private final Set<String> capture = new TreeSet<>();
    private final Set<String> aux = new TreeSet<>();
    private final Set<String> decisions = new TreeSet<>();
    private final Set<String> caps = new TreeSet<>();
    private final Set<String> limits = new TreeSet<>();
    private long opEvents;
    private long forwardDfaSearches;
    private long reverseDfaSearches;

    void reset() {
      boundary.clear();
      capture.clear();
      aux.clear();
      decisions.clear();
      caps.clear();
      limits.clear();
      opEvents = 0;
      forwardDfaSearches = 0;
      reverseDfaSearches = 0;
    }

    @Override
    public void onPatternCompiled(PatternCompiledEvent event) {
      PatternAnalysis analysis = event.pattern().analysis();
      for (PatternCapability cap : analysis.capabilities()) {
        caps.add(cap.name());
      }
      for (PatternLimitation limit : analysis.limitations()) {
        limits.add(limit.name());
      }
    }

    @Override
    public void onOperationCompleted(OperationDiagnostics event) {
      opEvents++;
      boundary.add(event.boundaryStrategy().name());
      capture.add(event.captureStrategy().name());
      for (StrategyParticipation p : event.auxiliaryStrategies()) {
        aux.add(p.strategy().name() + ":" + p.role().name());
      }
      for (StrategyDecision d : event.strategyDecisions()) {
        decisions.add(d.strategy().name() + ":" + d.disposition().name() + ":" + d.reason().name());
      }
      forwardDfaSearches += event.forwardDfaSearchCount();
      reverseDfaSearches += event.reverseDfaSearchCount();
    }

    SnapshotRow toRow(CrossEngineBenchmarkPlan.Trial trial) {
      String id = trial.id();
      String op = trial.workload().operation().name();
      String capsJoined = String.join(",", caps);
      String limitsJoined = String.join(",", limits);
      String golden;
      if (opEvents == 0) {
        golden = id + "\t" + op + "\tops=n/a\tcaps=" + capsJoined + "\tlimits=" + limitsJoined;
      } else {
        golden =
            id
                + "\t"
                + op
                + "\tboundary="
                + String.join(",", boundary)
                + "\tcapture="
                + String.join(",", capture)
                + "\taux="
                + String.join(",", aux)
                + "\tdecisions="
                + String.join(",", decisions)
                + "\tcaps="
                + capsJoined
                + "\tlimits="
                + limitsJoined;
      }
      String report =
          golden
              + "\tfwdDfa="
              + bucket(forwardDfaSearches)
              + "\trevDfa="
              + bucket(reverseDfaSearches);
      return new SnapshotRow(golden, report);
    }
  }
}

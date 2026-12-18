// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Executable verification of {@link EnginePathContract} against live execution and diagnostics:
 *
 * <ul>
 *   <li>Every {@link EnginePath} has at least one supported conformance case where the test proves
 *       the intended path actually fired, matches the canonical all-disabled reference at the
 *       contract's authority level, and stops firing when its toggle is turned off.
 *   <li>Every {@link EnginePath} has at least one unsupported case where the engine declines or
 *       falls back before returning, and the final result still matches the canonical reference.
 *   <li>Fired strategies satisfy their declared {@link EnginePathContract} guards and {@link
 *       PatternAnalysis} capabilities across a corpus of patterns and operations.
 *   <li>{@link EnginePathOptions} stays confined to construction and dispatch classes rather than
 *       appearing inside hot inner-engine execution classes.
 * </ul>
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("verifies package-private engine-path contracts and diagnostics")
class EnginePathContractTest {
  private static final String ENGINE_PATH_OPTIONS_INTERNAL = "org/safere/EnginePathOptions";

  // EnginePathOptions switches belong in construction and top-level dispatch, never inside inner
  // per-character engine loops.
  private static final Set<String> ALLOWED_OPTION_OWNERS =
      Set.of(
          "org/safere/EnginePathContract",
          "org/safere/EnginePathOptions",
          "org/safere/Pattern",
          "org/safere/Matcher",
          "org/safere/RejectPrefilter");

  private record Observation(
      String result,
      List<OperationDiagnostics> events,
      boolean capturesResolvedAfterOp,
      Pattern pattern) {
    OperationDiagnostics singleEvent() {
      assertThat(events).as("expected exactly one operation event").hasSize(1);
      return events.getFirst();
    }
  }

  @FunctionalInterface
  private interface Probe {
    Observation run(Pattern pattern);
  }

  private record ConformanceCase(
      String description,
      String regex,
      EnginePathOptions options,
      Probe probe,
      Consumer<Observation> assertFired,
      Consumer<Observation> assertNotFired) {
    ConformanceCase(
        String description,
        String regex,
        Probe probe,
        Consumer<Observation> assertFired,
        Consumer<Observation> assertNotFired) {
      this(description, regex, EnginePathOptions.allEnabled(), probe, assertFired, assertNotFired);
    }
  }

  private record UnsupportedCase(
      String description,
      String regex,
      EnginePathOptions options,
      Probe probe,
      Consumer<Observation> assertDeclinedOrFallback) {
    UnsupportedCase(
        String description,
        String regex,
        Probe probe,
        Consumer<Observation> assertDeclinedOrFallback) {
      this(description, regex, EnginePathOptions.allEnabled(), probe, assertDeclinedOrFallback);
    }
  }

  @AfterEach
  void resetDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void registriesCoverEveryDeclaredEnginePath() {
    assertThat(supportedCases().keySet())
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(EnginePath.class));
    assertThat(unsupportedCases().keySet())
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(EnginePath.class));
    assertThat(EnginePathContract.all())
        .extracting(EnginePathContract::path)
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(EnginePath.class));
  }

  @ParameterizedTest
  @EnumSource(EnginePath.class)
  void supportedCaseFiresIntendedPathAndMatchesReference(EnginePath path) {
    List<ConformanceCase> cases = supportedCases().get(path);
    assertThat(cases).isNotEmpty();
    for (ConformanceCase testCase : cases) {
      Pattern enabled = Pattern.compile(testCase.regex, 0, testCase.options);
      Observation actual = testCase.probe.run(enabled);
      testCase.assertFired.accept(actual);

      Pattern reference = Pattern.compile(testCase.regex, 0, EnginePathTestSupport.ALL_OFF);
      Observation expected = testCase.probe.run(reference);
      assertThat(actual.result)
          .as("%s supported [%s] vs ALL_OFF", path, testCase.description)
          .isEqualTo(expected.result);

      Pattern disabled =
          Pattern.compile(testCase.regex, 0, EnginePathTestSupport.without(testCase.options, path));
      Observation withoutPath = testCase.probe.run(disabled);
      testCase.assertNotFired.accept(withoutPath);
      assertThat(withoutPath.result)
          .as("%s disabled [%s] vs ALL_OFF", path, testCase.description)
          .isEqualTo(expected.result);
    }
  }

  @ParameterizedTest
  @EnumSource(EnginePath.class)
  void unsupportedCaseDeclinesOrFallsBackAndMatchesReference(EnginePath path) {
    List<UnsupportedCase> cases = unsupportedCases().get(path);
    assertThat(cases).isNotEmpty();
    for (UnsupportedCase testCase : cases) {
      Pattern pattern = Pattern.compile(testCase.regex, 0, testCase.options);
      Observation actual = testCase.probe.run(pattern);
      testCase.assertDeclinedOrFallback.accept(actual);

      Pattern reference = Pattern.compile(testCase.regex, 0, EnginePathTestSupport.ALL_OFF);
      Observation expected = testCase.probe.run(reference);
      assertThat(actual.result)
          .as("%s unsupported [%s] vs ALL_OFF", path, testCase.description)
          .isEqualTo(expected.result);
    }
  }

  @Test
  void firedStrategiesSatisfyDeclaredContractGuardsAndCapabilities() {
    Map<EnginePath, EnginePathContract> byPath = new EnumMap<>(EnginePath.class);
    for (EnginePathContract contract : EnginePathContract.all()) {
      byPath.put(contract.path(), contract);
    }

    List<String[]> corpus =
        List.of(
            new String[] {"needle", "hay needle hay"},
            new String[] {"(needle)", "hay needle hay"},
            new String[] {"(foo|bar)", "foo"},
            new String[] {"([a-z]{3})-(\\d{2})", "abc-12"},
            new String[] {"foo|bar|baz", "xx bar yy"},
            new String[] {"\\d+", "a12b34c"},
            new String[] {"a*", "aba"},
            new String[] {"(?i)\\b(you|your)\\b", "say your name"},
            new String[] {"[ab]+c", "aabbc"},
            new String[] {"^([A-Z]+):(\\d+)$", "ABC:123"},
            new String[] {"([a-z]+)([0-9]+)", "xxabc123yydef45"},
            new String[] {"\\b[a-z]+ing\\b", "walking past a thing"},
            new String[] {"(?:a|aa)*b", "aaaab"},
            new String[] {"(?m)^abc$", "xx\r\nabc\r\nyy"},
            new String[] {"(a?\\b?)*X", "aaX zz aX"},
            new String[] {"foo[0-9]+", "xxfoo123 yyfoo45"},
            new String[] {"\\X+", "e\u0301😀"});

    for (String[] entry : corpus) {
      String regex = entry[0];
      String input = entry[1];
      Pattern pattern = Pattern.compile(regex);
      PatternAnalysis analysis = pattern.analysis();
      Pattern reference = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
      assertThat(pattern.split(input, -1))
          .as("/%s/ split vs ALL_OFF", regex)
          .isEqualTo(reference.split(input, -1));
      List<Observation> runs =
          List.of(
              runMatches(pattern, input),
              runLookingAt(pattern, input),
              runFindGroupZero(pattern, input),
              runFindAllGroups(pattern, input),
              runReplaceFirst(pattern, input, "X"),
              runReplaceAll(pattern, input, "X"),
              runReplaceAll(pattern, input, "<$0>"),
              runSplit(pattern, input));
      for (Observation obs : runs) {
        for (OperationDiagnostics event : obs.events) {
          assertEventMatchesContract(regex, analysis, event, byPath);
        }
      }
    }
  }

  @Test
  void enginePathOptionsAreNotReferencedOutsideAllowedDispatchClasses()
      throws IOException, URISyntaxException {
    List<String> violations = new ArrayList<>();
    Path location =
        Path.of(Pattern.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    int scanned;
    if (Files.isDirectory(location)) {
      scanned = scanClassTree(location.resolve("org/safere"), violations);
    } else {
      try (FileSystem jar = FileSystems.newFileSystem(location)) {
        scanned = scanClassTree(jar.getPath("org/safere"), violations);
      }
    }
    assertThat(scanned).as("compiled production classes scanned under org/safere").isPositive();
    assertThat(violations).isEmpty();
  }

  private static int scanClassTree(Path packageDir, List<String> violations) throws IOException {
    List<Path> classFiles;
    try (Stream<Path> stream = Files.walk(packageDir)) {
      classFiles = stream.filter(p -> p.toString().endsWith(".class")).toList();
    }
    for (Path classFile : classFiles) {
      checkClassConstantPool(classFile, violations);
    }
    return classFiles.size();
  }

  private static void checkClassConstantPool(Path classFile, List<String> violations)
      throws IOException {
    try (InputStream input = Files.newInputStream(classFile);
        DataInputStream data = new DataInputStream(input)) {
      assertThat(data.readInt()).isEqualTo(0xCAFEBABE);
      data.readUnsignedShort();
      data.readUnsignedShort();
      int count = data.readUnsignedShort();
      String[] utf8s = new String[count];
      int[] classNameIndexes = new int[count];
      for (int i = 1; i < count; i++) {
        int tag = data.readUnsignedByte();
        switch (tag) {
          case 1 -> utf8s[i] = data.readUTF();
          case 3, 4, 9, 10, 11, 12, 17, 18 -> data.skipBytes(4);
          case 5, 6 -> {
            data.skipBytes(8);
            i++;
          }
          case 7 -> classNameIndexes[i] = data.readUnsignedShort();
          case 8, 16, 19, 20 -> data.skipBytes(2);
          case 15 -> data.skipBytes(3);
          default -> throw new IllegalStateException("Unsupported constant-pool tag " + tag);
        }
      }
      data.readUnsignedShort(); // access_flags
      int thisClass = data.readUnsignedShort();
      String className = utf8s[classNameIndexes[thisClass]];
      int dollar = className.indexOf('$');
      String topLevel = dollar >= 0 ? className.substring(0, dollar) : className;
      if (ALLOWED_OPTION_OWNERS.contains(topLevel)) {
        return;
      }
      // Checking all UTF-8 constant-pool entries covers descriptors, method/field refs, types,
      // ldc class literals, invokedynamic bootstrap arguments, signatures, and annotations.
      for (int i = 1; i < count; i++) {
        String entry = utf8s[i];
        if (entry != null && referencesEnginePathOptions(entry)) {
          violations.add(className + " (" + entry + ")");
          return;
        }
      }
    }
  }

  private static boolean referencesEnginePathOptions(String utf8) {
    return utf8.equals(ENGINE_PATH_OPTIONS_INTERNAL)
        || utf8.startsWith(ENGINE_PATH_OPTIONS_INTERNAL + "$")
        || utf8.contains("L" + ENGINE_PATH_OPTIONS_INTERNAL + ";")
        || utf8.contains("L" + ENGINE_PATH_OPTIONS_INTERNAL + "$");
  }

  private static void assertEventMatchesContract(
      String regex,
      PatternAnalysis analysis,
      OperationDiagnostics event,
      Map<EnginePath, EnginePathContract> byPath) {
    // DFA is a partial producer: it may establish group zero, never eager capture extraction.
    assertThat(byPath.get(EnginePath.DFA).authorities()).doesNotContain(ResultAuthority.CAPTURES);
    assertThat(event.captureStrategy())
        .as("/%s/ op=%s DFA must not claim capture extraction", regex, event.operation())
        .isNotEqualTo(MatchStrategy.DFA);

    MatchStrategy boundary = event.boundaryStrategy();
    switch (boundary) {
      case LITERAL -> {
        boolean rejectedByPrefilter =
            event.outcome() == MatchOutcome.NO_MATCH
                && event.auxiliaryStrategies().stream()
                    .anyMatch(p ->
                        p.strategy() == MatchStrategy.LITERAL
                            && p.role() == StrategyRole.REJECT_PREFILTER);
        if (!rejectedByPrefilter) {
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .contains(PatternCapability.LITERAL_MATCH);
          boolean isReplace =
              event.operation() == MatchOperation.REPLACE_ALL
                  || event.operation() == MatchOperation.REPLACE_FIRST;
          if (!isReplace) {
            assertGroupZeroRunner(analysis, event, byPath.get(EnginePath.LITERAL_FAST_PATHS));
          }
        }
      }
      case LITERAL_ALTERNATION -> {
        assertThat(analysis.capabilities())
            .as("/%s/ %s", regex, event)
            .contains(PatternCapability.LITERAL_MATCH);
        assertGroupZeroRunner(analysis, event, byPath.get(EnginePath.LITERAL_FAST_PATHS));
      }
      case CHARACTER_CLASS -> {
        boolean rejectedByPrefilter =
            event.outcome() == MatchOutcome.NO_MATCH
                && event.auxiliaryStrategies().stream()
                    .anyMatch(p ->
                        p.strategy() == MatchStrategy.CHARACTER_CLASS
                            && p.role() == StrategyRole.REJECT_PREFILTER);
        if (!rejectedByPrefilter) {
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .contains(PatternCapability.CHARACTER_CLASS_MATCH);
        }
      }
      case KEYWORD ->
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .contains(PatternCapability.KEYWORD_MATCH);
      case ONE_PASS ->
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .contains(PatternCapability.ONE_PASS_PRIMARY);
      case BIT_STATE ->
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .contains(PatternCapability.BIT_STATE);
      case DFA ->
          assertThat(analysis.capabilities())
              .as("/%s/ %s", regex, event)
              .containsAnyOf(
                  PatternCapability.DFA_BOUNDARY_SEARCH, PatternCapability.DFA_REJECT_PREFILTER);
      case SHIFT_DFA -> assertGroupZeroRunner(analysis, event, byPath.get(EnginePath.SHIFT_DFA));
      case FIXED_OFFSET -> throw new AssertionError("Capture extraction cannot set match bounds");
      case NFA, LENGTH, NONE -> {}
    }

    if (event.captureStrategy() == MatchStrategy.FIXED_OFFSET) {
      assertThat(analysis.capabilities())
          .as("/%s/ %s", regex, event)
          .contains(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);
    }
    if (event.captureStrategy() == MatchStrategy.ONE_PASS) {
      assertThat(analysis.capabilities())
          .as("/%s/ %s", regex, event)
          .contains(PatternCapability.ONE_PASS_CAPTURE_EXTRACTION);
    }
    if (event.captureStrategy() == MatchStrategy.BIT_STATE) {
      assertThat(analysis.capabilities())
          .as("/%s/ %s", regex, event)
          .contains(PatternCapability.BIT_STATE);
    }
  }

  private static void assertGroupZeroRunner(
      PatternAnalysis analysis, OperationDiagnostics event, EnginePathContract contract) {
    if (analysis.captureCount() > 0) {
      assertThat(contract.guards()).contains(SemanticGuard.FIXED_OFFSET_CAPTURES);
      assertThat(contract.authorities()).contains(ResultAuthority.DEFERRED_CAPTURES);
      assertThat(analysis.capabilities())
          .as("%s", event)
          .contains(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);
    }
  }

  private static Map<EnginePath, List<ConformanceCase>> supportedCases() {
    Map<EnginePath, List<ConformanceCase>> map = new EnumMap<>(EnginePath.class);
    map.put(
        EnginePath.LITERAL_FAST_PATHS,
        List.of(
            new ConformanceCase(
                "exact literal find",
                "needle",
                p -> runFindGroupZero(p, "hay needle hay"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.LITERAL),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL)),
            new ConformanceCase(
                "literal alternation find",
                "foo|bar|baz",
                p -> runFindGroupZero(p, "xx bar yy"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.LITERAL_ALTERNATION),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL_ALTERNATION)),
            new ConformanceCase(
                "capturing literal replaceAll without capture reference",
                "(needle)",
                p -> runReplaceAll(p, "hay needle hay", "X"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.LITERAL),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL)),
            new ConformanceCase(
                "capturing literal replaceFirst resolves group without capture reference",
                "^(needle)",
                p -> runReplaceFirstWithGroups(p, "needle hay", "X"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.LITERAL),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL))));

    map.put(
        EnginePath.CHAR_CLASS_MATCH_FAST_PATHS,
        List.of(
            new ConformanceCase(
                "character class matches",
                "[0-9]+",
                p -> runMatches(p, "12345"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.CHARACTER_CLASS),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.CHARACTER_CLASS))));

    map.put(
        EnginePath.CHAR_CLASS_REPLACEMENT_FAST_PATH,
        List.of(
            new ConformanceCase(
                "non-nullable character class replaceAll",
                "\\d+",
                p -> runReplaceAll(p, "a12b34c", "X"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.CHARACTER_CLASS),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.CHARACTER_CLASS)),
            new ConformanceCase(
                "nullable character class replaceAll",
                "a*",
                p -> runReplaceAll(p, "aba", "X"),
                obs -> {
                  OperationDiagnostics event = obs.singleEvent();
                  assertThat(event.auxiliaryStrategies())
                      .contains(
                          new StrategyParticipation(
                              MatchStrategy.CHARACTER_CLASS, StrategyRole.CANDIDATE_VERIFICATION));
                  // nullableCharClassReplaceFastPath does not set a boundary strategy; a fallback
                  // to find() would record a boundary strategy or DFA search.
                  assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.NONE);
                  assertThat(event.forwardDfaSearchCount()).isZero();
                  assertThat(event.reverseDfaSearchCount()).isZero();
                },
                obs -> {
                  OperationDiagnostics event = obs.singleEvent();
                  assertThat(event.auxiliaryStrategies())
                      .doesNotContain(
                          new StrategyParticipation(
                              MatchStrategy.CHARACTER_CLASS, StrategyRole.CANDIDATE_VERIFICATION));
                  assertThat(event.boundaryStrategy()).isNotEqualTo(MatchStrategy.NONE);
                })));

    map.put(
        EnginePath.KEYWORD_ALTERNATION_FAST_PATH,
        List.of(
            new ConformanceCase(
                "word-bounded keyword alternation",
                "(?i)\\b(you|your)\\b",
                p -> runFindAllGroups(p, "say your name"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.KEYWORD),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.KEYWORD))));

    map.put(
        EnginePath.START_ACCELERATION,
        List.of(
            new ConformanceCase(
                "literal prefix start accelerator",
                "foo[0-9]+",
                p -> runFindGroupZero(p, "x".repeat(200) + "foo42"),
                obs ->
                    assertThat(obs.singleEvent().auxiliaryStrategies())
                        .extracting(StrategyParticipation::role)
                        .contains(StrategyRole.START_ACCELERATION),
                obs ->
                    assertThat(obs.singleEvent().auxiliaryStrategies())
                        .extracting(StrategyParticipation::role)
                        .doesNotContain(StrategyRole.START_ACCELERATION))));

    map.put(
        EnginePath.SHIFT_DFA,
        List.of(
            new ConformanceCase(
                "short ASCII class pattern matches",
                "[ab]+c",
                EnginePathOptions.builder().charClassMatchFastPaths(false).build(),
                p -> runMatches(p, "aabbc"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.SHIFT_DFA),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.SHIFT_DFA))));

    map.put(
        EnginePath.ONE_PASS,
        List.of(
            new ConformanceCase(
                "anchored one-pass capturing matches",
                "^([A-Z]+):(\\d+)$",
                p -> runMatches(p, "ABC:123"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.ONE_PASS),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.ONE_PASS))));

    map.put(
        EnginePath.DFA,
        List.of(
            new ConformanceCase(
                "unanchored multiline DFA find",
                "(?m)^[a-z]+9$",
                EnginePathOptions.builder().startAcceleration(false).reverseDfa(false).build(),
                p -> runFindGroupZero(p, "x".repeat(100) + "\nabc9\n"),
                obs -> assertThat(obs.singleEvent().forwardDfaSearchCount()).isPositive(),
                obs -> assertThat(obs.singleEvent().forwardDfaSearchCount()).isZero())));

    map.put(
        EnginePath.REVERSE_DFA,
        List.of(
            new ConformanceCase(
                "DFA sandwich reverse start recovery",
                "(?m)^.+$",
                EnginePathOptions.builder()
                    .startRegister(false)
                    .startAcceleration(false)
                    .onePass(false)
                    .bitState(false)
                    .build(),
                p -> runFindGroupZero(p, "hello\nworld"),
                obs -> assertThat(obs.singleEvent().reverseDfaSearchCount()).isPositive(),
                obs -> assertThat(obs.singleEvent().reverseDfaSearchCount()).isZero())));

    map.put(
        EnginePath.START_REGISTER,
        List.of(
            new ConformanceCase(
                "single-pass start-register find avoids reverse DFA",
                "[a-z]+9",
                EnginePathOptions.builder()
                    .startAcceleration(false)
                    .onePass(false)
                    .bitState(false)
                    .build(),
                p -> runFindGroupZero(p, "   abc9"),
                obs -> {
                  assertThat(obs.pattern.startRegisterSearch(obs.pattern.getOrCreateThreadCache()))
                      .isNotNull();
                  assertThat(obs.singleEvent().boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
                  assertThat(obs.singleEvent().reverseDfaSearchCount()).isZero();
                },
                obs -> {
                  assertThat(obs.pattern.startRegisterSearch(obs.pattern.getOrCreateThreadCache()))
                      .isNull();
                  assertThat(obs.singleEvent().reverseDfaSearchCount()).isPositive();
                })));

    map.put(
        EnginePath.BIT_STATE,
        List.of(
            new ConformanceCase(
                "forced BitState matches on ambiguous pattern",
                "(?:a|aa)*b",
                EnginePathOptions.builder().dfa(false).onePass(false).shiftDfa(false).build(),
                p -> runMatches(p, "aaaab"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.BIT_STATE),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.BIT_STATE))));

    map.put(
        EnginePath.LAZY_CAPTURE_EXTRACTION,
        List.of(
            new ConformanceCase(
                "deferred captures after exact-engine find without inner group read",
                "([a-z]+)([0-9]+)",
                EnginePathOptions.builder().dfa(false).onePass(false).build(),
                p -> runFindDeferred(p, "xxabc123yy"),
                obs -> {
                  assertThat(obs.singleEvent().captureMode()).isEqualTo(CaptureMode.DEFERRED);
                  assertThat(obs.capturesResolvedAfterOp).isFalse();
                },
                obs -> assertThat(obs.capturesResolvedAfterOp).isTrue())));

    map.put(
        EnginePath.FIXED_OFFSET_CAPTURES,
        List.of(
            new ConformanceCase(
                "derive word captures during replacement",
                "\\b(\\w+)\\b",
                p -> runReplaceAll(p, "hello world", "[$1]"),
                obs ->
                    assertThat(obs.singleEvent().captureStrategy())
                        .isEqualTo(MatchStrategy.FIXED_OFFSET),
                obs ->
                    assertThat(obs.singleEvent().captureStrategy())
                        .isNotEqualTo(MatchStrategy.FIXED_OFFSET))));

    return map;
  }

  private static Map<EnginePath, List<UnsupportedCase>> unsupportedCases() {
    Map<EnginePath, List<UnsupportedCase>> map = new EnumMap<>(EnginePath.class);
    map.put(
        EnginePath.LITERAL_FAST_PATHS,
        List.of(
            new UnsupportedCase(
                "literal runner declines captures without derivation",
                "(needle)",
                EnginePathOptions.builder().fixedOffsetCaptures(false).build(),
                p -> runFindAllGroups(p, "hay needle hay"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL)),
            new UnsupportedCase(
                "capturing literal replaceAll referencing group 1 declines literal fast path",
                "(needle)",
                EnginePathOptions.builder().fixedOffsetCaptures(false).build(),
                p -> runReplaceAll(p, "hay needle hay", "<$1>"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.LITERAL))));

    map.put(
        EnginePath.CHAR_CLASS_MATCH_FAST_PATHS,
        List.of(
            new UnsupportedCase(
                "multi-atom pattern declines char-class runner",
                "[0-9]+[a-z]+",
                p -> runMatches(p, "123abc"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.CHARACTER_CLASS))));

    map.put(
        EnginePath.CHAR_CLASS_REPLACEMENT_FAST_PATH,
        List.of(
            new UnsupportedCase(
                "group-reference replacement falls back from char-class replacement fast path",
                "\\d+",
                p -> runReplaceAll(p, "a12b34c", "<$0>"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.CHARACTER_CLASS)),
            new UnsupportedCase(
                "group-reference replacement falls back from nullable char-class fast path",
                "a*",
                p -> runReplaceAll(p, "aba", "<$0>"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.NONE))));

    map.put(
        EnginePath.KEYWORD_ALTERNATION_FAST_PATH,
        List.of(
            new UnsupportedCase(
                "non-literal branch declines keyword runner",
                "\\b(you|\\d+)\\b",
                p -> runFindAllGroups(p, "say 42"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.KEYWORD))));

    map.put(
        EnginePath.START_ACCELERATION,
        List.of(
            new UnsupportedCase(
                "nullable pattern declines start acceleration",
                "a*",
                p -> runFindGroupZero(p, "bbb"),
                obs ->
                    assertThat(obs.singleEvent().auxiliaryStrategies())
                        .extracting(StrategyParticipation::role)
                        .doesNotContain(StrategyRole.START_ACCELERATION))));

    map.put(
        EnginePath.SHIFT_DFA,
        List.of(
            new UnsupportedCase(
                "variable internal boundary declines ShiftDfa",
                "([ab]+)(c+)",
                p -> runMatches(p, "aabbc"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.SHIFT_DFA))));

    map.put(
        EnginePath.ONE_PASS,
        List.of(
            new UnsupportedCase(
                "ambiguous alternation declines OnePass",
                "^(a|aa)b$",
                p -> runMatches(p, "aab"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isNotEqualTo(MatchStrategy.ONE_PASS)),
            new UnsupportedCase(
                "input over no-capture limit bypasses OnePass",
                "^[ab]*z$",
                p -> runMatches(p, "a".repeat(Matcher.ONEPASS_TEXT_LIMIT_NO_CAPTURES + 8) + "z"),
                obs -> {
                  assertThat(obs.pattern.canOnePassPrimary()).isTrue();
                  assertThat(obs.singleEvent().boundaryStrategy())
                      .isNotEqualTo(MatchStrategy.ONE_PASS);
                })));

    map.put(
        EnginePath.DFA,
        List.of(
            new UnsupportedCase(
                "grapheme cluster declines DFA",
                "\\X+",
                p -> runFindGroupZero(p, "e\u0301😀"),
                obs -> assertThat(obs.singleEvent().forwardDfaSearchCount()).isZero()),
            new UnsupportedCase(
                "previous-match boundary declines DFA",
                "\\Ga",
                p -> runFindGroupZero(p, "aa"),
                obs -> assertThat(obs.singleEvent().forwardDfaSearchCount()).isZero()),
            new UnsupportedCase(
                "exhausted DFA state budget falls back cleanly",
                "[a-z]+\\d+",
                EnginePathOptions.builder()
                    .startAcceleration(false)
                    .startRegister(false)
                    .onePass(false)
                    .build(),
                p ->
                    runFindGroupZero(EnginePathTestSupport.withSmallDfaCacheBudget(p, 1), "abc123"),
                obs -> {
                  OperationDiagnostics event = obs.singleEvent();
                  assertThat(event.forwardDfaSearchCount()).isPositive();
                  assertThat(event.strategyDecisions())
                      .contains(
                          new StrategyDecision(
                              MatchStrategy.DFA,
                              StrategyDisposition.FALLBACK,
                              StrategyReason.DFA_BUDGET_EXCEEDED));
                  assertThat(event.boundaryStrategy()).isNotEqualTo(MatchStrategy.DFA);
                })));

    map.put(
        EnginePath.REVERSE_DFA,
        List.of(
            new UnsupportedCase(
                "ambiguous reverse start falls back before trusting bounds",
                "(?:\\B{1}|a).",
                EnginePathOptions.builder()
                    .startRegister(false)
                    .onePass(false)
                    .bitState(false)
                    .build(),
                p -> runFindGroupZero(p, "ab"),
                obs -> {
                  OperationDiagnostics event = obs.singleEvent();
                  assertThat(event.reverseDfaSearchCount()).isPositive();
                  assertThat(event.strategyDecisions())
                      .contains(
                          new StrategyDecision(
                              MatchStrategy.DFA,
                              StrategyDisposition.BYPASSED,
                              StrategyReason.AUTHORITATIVE_BOUNDS_REQUIRED));
                  assertThat(event.boundaryStrategy()).isNotEqualTo(MatchStrategy.DFA);
                })));

    map.put(
        EnginePath.START_REGISTER,
        List.of(
            new UnsupportedCase(
                "multiline anchor declines start-register search",
                "(?m)^.+$",
                EnginePathOptions.builder()
                    .startAcceleration(false)
                    .onePass(false)
                    .bitState(false)
                    .build(),
                p -> runFindGroupZero(p, "hello\nworld"),
                obs ->
                    assertThat(
                            obs.pattern.startRegisterSearch(obs.pattern.getOrCreateThreadCache()))
                        .isNull())));

    map.put(
        EnginePath.BIT_STATE,
        List.of(
            new UnsupportedCase(
                "input exceeding BitState bitmap limit falls back to NFA",
                "a{200}b",
                EnginePathOptions.builder()
                    .literalFastPaths(false)
                    .startAcceleration(false)
                    .dfa(false)
                    .onePass(false)
                    .shiftDfa(false)
                    .build(),
                p ->
                    runMatches(
                        p, "a".repeat(Math.max(1, BitState.maxTextSize(p.prog())) + 16) + "b"),
                obs ->
                    assertThat(obs.singleEvent().boundaryStrategy())
                        .isEqualTo(MatchStrategy.NFA))));

    map.put(
        EnginePath.LAZY_CAPTURE_EXTRACTION,
        List.of(
            new UnsupportedCase(
                "pattern with no capturing groups reports NONE capture mode",
                "\\b[a-z]+\\b",
                p -> runFindGroupZero(p, "hello world"),
                obs -> assertThat(obs.singleEvent().captureMode()).isEqualTo(CaptureMode.NONE))));

    map.put(
        EnginePath.FIXED_OFFSET_CAPTURES,
        List.of(
            new UnsupportedCase(
                "variable internal boundary requires capture extraction",
                "([a-z]+)([0-9]+)",
                p -> runReplaceAll(p, "abc123 def45", "[$1:$2]"),
                obs -> {
                  assertThat(obs.pattern.analysis().capabilities())
                      .doesNotContain(PatternCapability.FIXED_OFFSET_CAPTURE_EXTRACTION);
                  assertThat(obs.singleEvent().captureStrategy())
                      .isNotEqualTo(MatchStrategy.FIXED_OFFSET);
                })));

    return map;
  }

  private static Observation runMatches(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    boolean matched = m.matches();
    boolean resolved = m.capturesResolved();
    return new Observation(formatMatch(m, matched, true), events, resolved, pattern);
  }

  private static Observation runLookingAt(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    boolean matched = m.lookingAt();
    boolean resolved = m.capturesResolved();
    return new Observation(formatMatch(m, matched, true), events, resolved, pattern);
  }

  private static Observation runFindGroupZero(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    boolean matched = m.find();
    boolean resolved = m.capturesResolved();
    String formatted = formatMatch(m, matched, false);
    return new Observation(formatted, events, resolved, pattern);
  }

  private static Observation runFindAllGroups(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    boolean matched = m.find();
    boolean resolved = m.capturesResolved();
    return new Observation(formatMatch(m, matched, true), events, resolved, pattern);
  }

  private static Observation runFindDeferred(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    boolean matched = m.find();
    boolean resolvedBeforeRead = m.capturesResolved();
    // Format all groups so resolved capture values are also compared against the reference.
    String formatted = formatMatch(m, matched, true);
    return new Observation(formatted, events, resolvedBeforeRead, pattern);
  }

  private static Observation runReplaceFirst(Pattern pattern, String input, String replacement) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    String replaced = pattern.matcher(input).replaceFirst(replacement);
    return new Observation(replaced, events, false, pattern);
  }

  private static Observation runReplaceFirstWithGroups(
      Pattern pattern, String input, String replacement) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    Matcher m = pattern.matcher(input);
    String replaced = m.replaceFirst(replacement);
    return new Observation(replaced + "|" + formatMatch(m, true, true), events, false, pattern);
  }

  private static Observation runReplaceAll(Pattern pattern, String input, String replacement) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    String replaced = pattern.matcher(input).replaceAll(replacement);
    return new Observation(replaced, events, false, pattern);
  }

  private static Observation runSplit(Pattern pattern, String input) {
    List<OperationDiagnostics> events = captureOperations(pattern);
    String[] parts = pattern.split(input, -1);
    return new Observation(Arrays.toString(parts), events, false, pattern);
  }

  private static String formatMatch(Matcher m, boolean matched, boolean allGroups) {
    if (!matched) {
      return "NO_MATCH";
    }
    StringBuilder sb = new StringBuilder();
    int limit = allGroups ? m.groupCount() : 0;
    for (int g = 0; g <= limit; g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(m.start(g)).append(':').append(m.end(g));
    }
    return sb.toString();
  }

  private static List<OperationDiagnostics> captureOperations(Pattern target) {
    List<OperationDiagnostics> events = new ArrayList<>();
    long id = target.patternId();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            if (event.pattern().patternId() == id) {
              events.add(event);
            }
          }
        });
    return events;
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

final class EngineEquivalenceFuzzerTest {
  private static final List<String> THRESHOLD_FILLERS = List.of("a", "ab", "é", "x", "a\n");

  @Test
  void canonicalPathDisablesEveryShortcut() {
    EnginePathOptions canonical = EngineEquivalenceFuzzer.PATHS.getLast();
    assertThat(EnginePathOptions.accessors())
        .allSatisfy(
            (path, accessor) -> assertThat(accessor.enabled(canonical)).as("%s", path).isFalse());
  }

  @Test
  void thresholdInputsStraddleUtf8ByteCutoffsWithMultibyteText() {
    String literal = "é😀";
    for (int cutoff : EngineEquivalenceFuzzer.THRESHOLDS) {
      for (int delta = -2; delta <= 2; delta++) {
        int length = cutoff + delta;
        for (int placement = 0; placement < 3; placement++) {
          String input =
              EngineEquivalenceFuzzer.thresholdInput(length, "😀", literal, placement, true);
          assertThat(input.getBytes(UTF_8)).hasSize(length);
          assertThat(input).contains(literal);
          if (placement == 0) {
            assertThat(input).startsWith(literal);
          }
          if (placement == 2) {
            assertThat(input).endsWith(literal);
          }
        }
      }
    }
  }

  @Test
  void utf8ThresholdInputsCrossOnePassByteCutoff() {
    int cutoff = Matcher.ONEPASS_TEXT_LIMIT_NO_CAPTURES;
    // With 2-byte filler and a 6-byte literal, cutoff and cutoff + 2 avoid the ASCII 'x' remainder
    // so both match; cutoff + 1 pins the exact boundary. All three stay under cutoff in UTF-16.
    String atCutoff = EngineEquivalenceFuzzer.thresholdInput(cutoff, "é", "marker", 2, true);
    String justAbove = EngineEquivalenceFuzzer.thresholdInput(cutoff + 1, "é", "marker", 2, true);
    String aboveCutoff = EngineEquivalenceFuzzer.thresholdInput(cutoff + 2, "é", "marker", 2, true);
    byte[] atCutoffBytes = atCutoff.getBytes(UTF_8);
    byte[] justAboveBytes = justAbove.getBytes(UTF_8);
    byte[] aboveCutoffBytes = aboveCutoff.getBytes(UTF_8);
    assertThat(atCutoffBytes).hasSize(cutoff);
    assertThat(justAboveBytes).hasSize(cutoff + 1);
    assertThat(aboveCutoffBytes).hasSize(cutoff + 2);
    assertThat(aboveCutoff).hasSizeLessThan(cutoff);

    Pattern pattern = Pattern.compile("^[aé😀]*marker$");
    List<OperationDiagnostics> events = new ArrayList<>();
    var previous = Pattern.diagnostics();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    try {
      assertThat(pattern.matcher(Utf8Input.validated(atCutoffBytes)).matches()).isTrue();
      assertThat(pattern.matcher(Utf8Input.validated(justAboveBytes)).matches()).isFalse();
      assertThat(pattern.matcher(Utf8Input.validated(aboveCutoffBytes)).matches()).isTrue();
      assertThat(pattern.matcher(aboveCutoff).matches()).isTrue();
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(events)
        .extracting(
            OperationDiagnostics::operation,
            OperationDiagnostics::inputLength,
            OperationDiagnostics::boundaryStrategy)
        .containsExactly(
            tuple(MatchOperation.MATCHES, cutoff, MatchStrategy.ONE_PASS),
            tuple(MatchOperation.MATCHES, cutoff + 1, MatchStrategy.DFA),
            tuple(MatchOperation.MATCHES, cutoff + 2, MatchStrategy.DFA),
            tuple(MatchOperation.MATCHES, aboveCutoff.length(), MatchStrategy.ONE_PASS));
  }

  /**
   * The threshold lane's inputs straddle cutoffs where the default plan observably changes. The
   * 64-unit cutoffs (SWAR and vector windows, inner-literal resume, reject-tail) act inside a
   * strategy and aren't visible to the diagnostics SPI, so only input lengths cover them.
   */
  @Test
  void thresholdLaneCrossesPlanCutoffs() {
    Set<String> plan = new TreeSet<>();
    var previous = Pattern.diagnostics();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            plan.add(planFact(event));
          }
        });
    Map<Integer, List<String[]>> crossings = new TreeMap<>();
    try {
      for (int threshold : EngineEquivalenceFuzzer.THRESHOLDS) {
        for (String shape : EngineEquivalenceFuzzer.THRESHOLD_SHAPES) {
          for (String needle : EngineEquivalenceFuzzer.THRESHOLD_NEEDLES) {
            String regex = String.format(Locale.ROOT, shape, needle);
            for (String filler : THRESHOLD_FILLERS) {
              for (String literal : List.of("", EngineEquivalenceFuzzer.unescapedNeedle(needle))) {
                for (int placement = 0; placement < 3; placement++) {
                  String below =
                      EngineEquivalenceFuzzer.thresholdInput(
                          threshold - 1, filler, literal, placement, false);
                  String above =
                      EngineEquivalenceFuzzer.thresholdInput(
                          threshold + 1, filler, literal, placement, false);
                  assertThat(below).hasSize(threshold - 1);
                  assertThat(above).hasSize(threshold + 1);
                  if (!defaultPlan(plan, regex, below).equals(defaultPlan(plan, regex, above))) {
                    crossings
                        .computeIfAbsent(threshold, t -> new ArrayList<>())
                        .add(new String[] {regex, below, above});
                  }
                }
              }
            }
          }
        }
      }
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(crossings.keySet()).containsExactly(256, 512, 1024);
    // Spot-check equivalence on a few crossings per cutoff; the fuzzer covers the rest.
    for (List<String[]> cases : crossings.values()) {
      for (int i = 0; i < cases.size(); i += Math.max(1, cases.size() / 4)) {
        String[] crossing = cases.get(i);
        EngineEquivalenceFuzzer.check(crossing[0], crossing[1], 0);
        EngineEquivalenceFuzzer.check(crossing[0], crossing[2], 0);
      }
    }
  }

  /** Runs default-plan operations, reading a capture so later ones see observed captures. */
  private static Set<String> defaultPlan(Set<String> plan, String regex, String input) {
    plan.clear();
    Matcher matcher = Pattern.compile(regex).matcher(input);
    for (int i = 0; i < 4 && matcher.find(); i++) {}
    matcher.reset();
    if (matcher.find() && matcher.groupCount() > 0) {
      // Observed captures route later small-input operations to capture engines.
      matcher.group(1);
    }
    matcher.reset();
    matcher.matches();
    matcher.reset();
    matcher.lookingAt();
    matcher.reset();
    for (int i = 0; i < 4 && matcher.find(); i++) {}
    return new TreeSet<>(plan);
  }

  private static String planFact(OperationDiagnostics event) {
    return event.operation()
        + ":"
        + event.boundaryStrategy()
        + "/"
        + event.captureStrategy()
        + event.auxiliaryStrategies()
        + event.strategyDecisions()
        + (event.forwardDfaSearchCount() > 0 ? " fwd" : "")
        + (event.reverseDfaSearchCount() > 0 ? " rev" : "");
  }

  @Test
  void diagnosticsProveExecutionOfDistinctEngines() {
    Set<MatchStrategy> seen = EnumSet.noneOf(MatchStrategy.class);
    var previous = Pattern.diagnostics();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            seen.add(event.boundaryStrategy());
            seen.add(event.captureStrategy());
          }
        });
    try {
      for (String regex : new String[] {"a+b", "^a+b$", "(a)?b", ".|"}) {
        EngineEquivalenceFuzzer.check(regex, "aaab", 0);
        EngineEquivalenceFuzzer.check(regex, "é😀aaab", 0);
      }
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(seen)
        .contains(
            MatchStrategy.DFA, MatchStrategy.ONE_PASS, MatchStrategy.BIT_STATE, MatchStrategy.NFA);
  }

  @Test
  void modelChecksPreserveAndExerciseTheCallersDiagnostics() {
    var previous = Pattern.diagnostics();
    int[] operations = {0};
    var listener =
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            operations[0]++;
          }
        };
    Pattern.setDiagnostics(listener);
    try {
      EngineEquivalenceFuzzer.check("a+b", "aaab", 0);
      assertThat(Pattern.diagnostics()).isSameAs(listener);
      assertThat(operations[0]).isPositive();
    } finally {
      Pattern.setDiagnostics(previous);
    }
  }

  @Test
  void wideLeadingExistenceChecksRejectedAndLaterCandidates() {
    for (String leading : new String[] {".*", ".*?", "[^;]*", ".+", "^.*", "\\b.*"}) {
      for (String tail : new String[] {": -", ": disk", ": -\nerror: disk", ": -;error: disk"}) {
        EngineEquivalenceFuzzer.check(
            leading + "error: \\w+", "abcdefghijklmnopqrstuvwxyz".repeat(16) + "error" + tail, 0);
      }
    }
  }

  @Test
  void emptyFindContinuationUsesEachRepresentationsOwnProgression() {
    EngineEquivalenceFuzzer.check("a|", "😀aaa", 0);
    EngineEquivalenceFuzzer.check("", "😀", 0);
  }

  @Test
  void surrogateInteriorFindAndUnicodePathsAgree() {
    for (String input : new String[] {"\udb7d\udf02A", "\ud800A", "é😀中a", "\udc00a"}) {
      for (int start = 0; start <= input.length(); start++)
        EngineEquivalenceFuzzer.check(".|", input, start);
    }
  }

  @Test
  void leadingRepetitionsPreserveInteriorCursors() {
    for (String scalar : new String[] {"\\uDC4D", "[\\uDC00-\\uDFFF]", "\\p{Cs}", "."}) {
      for (String quantifier : new String[] {"*", "*?", "+", "+?"}) {
        String regex = "(" + scalar + quantifier + ")([ab])(\\b{g})";
        for (String input : new String[] {"\uD83D\uDC4Da\uD83D\uDC4Db", "\uDC4Da\uDC4Db"}) {
          for (int start = 0; start <= input.length(); start++) {
            EngineEquivalenceFuzzer.check(regex, input, start);
            for (int end = start; end <= input.length(); end++) {
              for (boolean transparent : new boolean[] {false, true}) {
                for (boolean anchoring : new boolean[] {false, true}) {
                  EngineEquivalenceFuzzer.checkRegion(
                      regex, input, start, end, transparent, anchoring);
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  void surrogateLiteralPlansAgreeAcrossEnginesAndRepresentations() {
    for (String regex :
        new String[] {
          "\\x{D800}",
          "\\x{DC00}",
          "\"\\x{D800}",
          "\\x{D800}\\x{DC00}",
          "\\x{D800}(?:\\x{DC00})",
          "a\\x{D800}b",
          "(?iu)k\\x{D800}",
          ".*\\x{DC00}$",
          "(?:a\\x{D800}|banana)"
        }) {
      for (String input :
          new String[] {"\"?", "a?b", "\uD800\uDC00", "a\uD800b", "K\uD800", "\uDC00", "banana"}) {
        EngineEquivalenceFuzzer.check(regex, input, 0);
      }
    }
  }

  @Test
  void pathsIsolateStartRegisterSearch() {
    assertThat(EngineEquivalenceFuzzer.PATHS)
        .contains(EnginePathOptions.builder().startRegister(false).build());
  }

  @Test
  void checkExercisesDeferredAndEagerCaptureModes() {
    Set<CaptureMode> findModes = EnumSet.noneOf(CaptureMode.class);
    var previous = Pattern.diagnostics();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            if (event.operation() == MatchOperation.FIND) {
              findModes.add(event.captureMode());
            }
          }
        });
    try {
      EngineEquivalenceFuzzer.check("([a-z]+)([0-9]+)", "xxabc123yydef45", 0);
      EngineEquivalenceFuzzer.check("(a?\\b?)*X", "aaX zz aX", 0);
    } finally {
      Pattern.setDiagnostics(previous);
    }
    assertThat(findModes).contains(CaptureMode.DEFERRED, CaptureMode.EAGER);
  }

  @Test
  void scalarPrefixesAndGraphemeBoundariesAgreeAcrossSearchPaths() {
    for (String regex :
        new String[] {"\\p{Cs}\\b{g}", "(\\uDC4D)(\\b{g})", "\\p{So}\\b{g}", "\\b{g}([^a])"}) {
      for (String input : new String[] {"\uD83D\uDC4D", "a\uD83D\uDC4D\uDC4Da"}) {
        for (int start = 0; start <= input.length(); start++) {
          EngineEquivalenceFuzzer.check(regex, input, start);
          for (int end = start; end <= input.length(); end++) {
            for (boolean transparent : new boolean[] {false, true}) {
              for (boolean anchoring : new boolean[] {false, true}) {
                EngineEquivalenceFuzzer.checkRegion(
                    regex, input, start, end, transparent, anchoring);
              }
            }
          }
        }
      }
    }
  }
}

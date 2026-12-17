// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Forced-path equivalence coverage for package-private engine-path controls. */
@DisabledForCrosscheck("uses package-private engine-path controls to compare SafeRE internals")
class EnginePathEquivalenceTest {

  private static final int SMALL_DFA_MAX_STATES = 3;
  private static final Field INNER_LITERAL_SEARCH_FIELD =
      declaredField(Pattern.class, "innerLiteralSearch");
  private static final Field DEFERRED_FIND_FIELD = declaredField(Matcher.class, "deferredFind");
  private static final Field DFA_STATES_BY_ID_FIELD = declaredField(Dfa.class, "statesById");

  @Test
  @DisplayName("every forced engine path has a machine-readable contract")
  void everyForcedEnginePathHasContract() {
    Set<EnginePath> contracted = EnumSet.noneOf(EnginePath.class);
    for (EnginePathContract contract : EnginePathContract.all()) {
      contracted.add(contract.path());
      assertThat(contract.authorities()).as("authorities for %s", contract.path()).isNotEmpty();
      if (contract.role() != EnginePathRole.FILTER) {
        assertThat(contract.guards()).as("guards for %s", contract.path()).isNotEmpty();
      }
    }

    assertThat(contracted)
        .containsExactlyInAnyOrderElementsOf(EnginePathOptions.accessors().keySet());
    assertThat(EnginePathOptions.accessors().keySet())
        .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(EnginePath.class));
  }

  @Test
  @DisplayName("engine path roles constrain declared result authority")
  void enginePathRolesConstrainDeclaredResultAuthority() {
    for (EnginePathContract contract : EnginePathContract.all()) {
      if (contract.role() == EnginePathRole.FILTER) {
        assertThat(contract.authorities())
            .as("filter authorities for %s", contract.path())
            .doesNotContain(
                ResultAuthority.GROUP_ZERO,
                ResultAuthority.CAPTURES,
                ResultAuthority.DEFERRED_CAPTURES,
                ResultAuthority.REPLACEMENT_RESULT);
      }
      if (contract.role() == EnginePathRole.PARTIAL_PRODUCER) {
        assertThat(contract.authorities())
            .as("partial producer authorities for %s", contract.path())
            .doesNotContain(ResultAuthority.CAPTURES, ResultAuthority.REPLACEMENT_RESULT);
      }
    }
  }

  @Test
  @DisplayName("start-register contract reflects deferred capture support")
  void startRegisterContractReflectsDeferredCaptures() {
    EnginePathContract contract =
        EnginePathContract.all().stream()
            .filter(entry -> entry.path() == EnginePath.START_REGISTER)
            .findFirst()
            .orElseThrow();
    assertThat(contract.authorities())
        .containsExactlyInAnyOrder(
            ResultAuthority.NO_MATCH,
            ResultAuthority.GROUP_ZERO,
            ResultAuthority.DEFERRED_CAPTURES);
    assertThat(contract.guards())
        .containsExactlyInAnyOrder(
            SemanticGuard.GROUP_ZERO_EQUIVALENT,
            SemanticGuard.BOUNDED_STATE,
            SemanticGuard.CAPTURE_DEFERABLE)
        .doesNotContain(SemanticGuard.NO_USER_CAPTURES);
  }

  @Test
  @DisplayName("engine path options disable only their declared path")
  void enginePathOptionsDisableDeclaredPath() {
    EnginePathOptions allEnabled = EnginePathOptions.allEnabled();
    for (Map.Entry<EnginePath, EnginePathOptions.OptionAccessor> entry :
        EnginePathOptions.accessors().entrySet()) {
      assertThat(entry.getValue().enabled(allEnabled))
          .as("default option for %s", entry.getKey())
          .isTrue();
    }
  }

  @Test
  @DisplayName("grapheme NFA agrees with default prefilter on surrogate pairs")
  void graphemeNfaAgreesWithDefaultPrefilterOnSurrogatePairs() {
    EnginePathOptions nfaOnly =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .charClassReplacementFastPath(false)
            .keywordAlternationFastPath(false)
            .startAcceleration(false)
            .shiftDfa(false)
            .onePass(false)
            .dfa(false)
            .reverseDfa(false)
            .startRegister(false)
            .bitState(false)
            .lazyCaptureExtraction(false)
            .fixedOffsetCaptures(false)
            .build();
    for (String regex :
        List.of(
            "\\X?[\\uDC00]",
            "\\X?[\\uDC00]|foo",
            "foo|\\X?[\\uDC00]",
            "[\\uDC00]\\X?",
            "\\X?\\p{Cs}",
            "(?:\\Xz)|(?:\\p{Cs})",
            ".z|\\X\\X",
            "\\X\\X|[\\D&&a]",
            "\\X\\X|[\\uDC00]{0}z",
            "\\X?\\uDC00z",
            "\\uDC00z\\X?",
            "\\X?(\\uDC00z|a)",
            "(\\uDC00z|a)\\X?")) {
      for (String input :
          List.of(
              "\uD800\uDC00",
              "\uD800\uDC00z",
              "\uD83C\uDDFA\uD83C\uDDF8",
              "a\uD800\uDC00",
              "\uD800\uDC00\uDC00",
              "\uD83D\uDC4D\uD83D",
              "zzzz")) {
        assertEquivalent(regex, input, nfaOnly);
      }
    }
  }

  @Test
  @DisplayName("DFA sandwich reports ambiguous reverse starts")
  void dfaSandwichReportsAmbiguousReverseStarts() {
    String regex = "(?:\\B{1}|a).";
    String input = "ab";
    Pattern canonical = Pattern.compile(regex);
    Pattern unguarded =
        Pattern.compile(
            regex, 0, EnginePathOptions.builder().onePass(false).bitState(false).build());

    assertThat(findTrace(unguarded.matcher(input)))
        .as("DFA sandwich should not publish ambiguous reverse-DFA starts")
        .isEqualTo(findTrace(canonical.matcher(input)));
  }

  @Test
  @DisplayName("unguarded DFA paths preserve repeated $ find trace")
  void unguardedDfaPathsPreserveRepeatedDollarFindTrace() {
    assertUnguardedDfaFindEquivalent("$", "x".repeat(2000) + "a\n");
    assertUnguardedDfaFindEquivalent("$", "x".repeat(2000) + "a\r\n");
    assertUnguardedDfaFindEquivalent("$", "x".repeat(2000) + "a\u2028");
  }

  @Test
  @DisplayName("unguarded DFA paths fall back for ambiguous reverse starts")
  void unguardedDfaPathsFallBackForAmbiguousReverseStarts() {
    assertUnguardedDfaFindEquivalent("(?:\\B{1}|a).a?", "ab".repeat(600) + "c");
    assertUnguardedDfaFindEquivalent("(?:\\B{1}|a).a?$", "x".repeat(1100) + "ab");
  }

  @Test
  @DisplayName("unguarded DFA paths preserve end-anchored trailing terminator trace")
  void unguardedDfaPathsPreserveEndAnchoredTrailingTerminatorTrace() {
    assertUnguardedDfaFindEquivalent("(?:a+?|(?:[^x])*)$", "x".repeat(1100) + "a\n");
  }

  @Test
  @DisplayName("unguarded DFA paths preserve boundary candidate priority")
  void unguardedDfaPathsPreserveBoundaryCandidatePriority() {
    assertUnguardedDfaFindEquivalent("(?:a{2,}|(?:.|\\B){1,2}){1,2}", "baax");
  }

  @Test
  @DisplayName("literal fast paths match the canonical engine trace")
  void literalFastPathsMatchCanonicalTrace() {
    for (String regex : List.of("abc", "", "\\Qabc\\E", "(?:abc)")) {
      for (String input : List.of("", "abc", "ab", "zzabcabc", "éabc😀")) {
        assertEquivalent(regex, input, EnginePathOptions.builder().literalFastPaths(false).build());
      }
    }
  }

  @Test
  @DisplayName("character-class replacement fast path matches canonical replacement")
  void characterClassReplacementFastPathMatchesCanonicalReplacement() {
    String regex = "\\d+";
    String input = "a12b345c";
    Pattern defaultPattern = Pattern.compile(regex);
    Pattern canonicalPattern =
        Pattern.compile(
            regex, 0, EnginePathOptions.builder().charClassReplacementFastPath(false).build());

    assertThat(defaultPattern.matcher(input).replaceAll("X"))
        .isEqualTo(canonicalPattern.matcher(input).replaceAll("X"));
    assertEquivalent(
        regex,
        input,
        EnginePathOptions.builder()
            .charClassMatchFastPaths(false)
            .charClassReplacementFastPath(false)
            .build());
  }

  @Test
  @DisplayName("start accelerators match the canonical engine trace")
  void startAcceleratorsMatchCanonicalTrace() {
    assertEquivalent(
        "foo[0-9]+",
        "xxfoo123 yyfoo45",
        EnginePathOptions.builder().startAcceleration(false).build());
  }

  @Test
  void accelerationPreservesScalarAndBoundaryTracesAcrossRegions() {
    EnginePathOptions unaccelerated = EnginePathOptions.builder().startAcceleration(false).build();
    for (String scalar :
        List.of(
            "\\p{Cs}",
            "[\\uDC00-\\uDFFF]",
            "\\uDC4D",
            "\\p{So}",
            "\\P{L}",
            "[^\\p{Cs}]",
            ".",
            "[\\s\\S]",
            "\\x{1F44D}",
            "a")) {
      for (String regex :
          List.of(
              scalar + "\\b{g}",
              "(" + scalar + ")(\\b{g})",
              "\\b{g}(" + scalar + ")",
              "(?i:(" + scalar + "))\\b{g}",
              "(" + scalar + ")\\b{g}\\z",
              "(?:(" + scalar + ")+\\b{g})",
              "(?:(" + scalar + ")\\b{g}|())",
              "(?:(" + scalar + ")\\b{g}|(a))")) {
        Pattern accelerated = Pattern.compile(regex);
        Pattern control = Pattern.compile(regex, 0, unaccelerated);
        for (String input :
            List.of(
                "\uD83D\uDC4D",
                "a\uD83D\uDC4D\uD83D\uDC4Da",
                "\uD83D\uDC4D\u0301\uD83D\uDC4D",
                "\uD83D\uDC4D\uDC4Da\uD83D")) {
          for (int start = 0; start <= input.length(); start++) {
            for (int end = start; end <= input.length(); end++) {
              for (boolean transparent : new boolean[] {false, true}) {
                for (boolean anchoring : new boolean[] {false, true}) {
                  assertThat(regionTrace(accelerated, input, start, end, transparent, anchoring))
                      .as(
                          "/%s/ region [%s,%s), transparent=%s, anchoring=%s",
                          regex, start, end, transparent, anchoring)
                      .isEqualTo(regionTrace(control, input, start, end, transparent, anchoring));
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  void leadingExpansionPreservesExplicitStartsAndRegionTraces() {
    EnginePathOptions unaccelerated = EnginePathOptions.builder().startAcceleration(false).build();
    for (String scalar : List.of("\\uDC4D", "[\\uDC00-\\uDFFF]", "\\p{Cs}", ".")) {
      for (String quantifier : List.of("*", "*?", "+", "+?", "?", "??", "{0,2}", "{1,2}?")) {
        for (String regex :
            List.of(
                scalar + quantifier + "[ab]\\b{g}",
                "(" + scalar + ")" + quantifier + "([ab])\\b{g}",
                "(" + scalar + quantifier + ")([ab])(\\b{g})")) {
          Pattern accelerated = Pattern.compile(regex);
          Pattern control = Pattern.compile(regex, 0, unaccelerated);
          for (String input :
              List.of(
                  "\uD83D\uDC4Da",
                  "\uD83D\uDC4D\uDC4D\uDC4Da",
                  "\uDC4Da\uD83D\uDC4Db\uDC4Da\uD83D",
                  "\uD83D\uDC4Da\uD83D\uDC4Db",
                  "\uD83D\uDC4Da\u0301\uDC4Db")) {
            for (int start = 0; start <= input.length(); start++) {
              Matcher fast = accelerated.matcher(input);
              Matcher slow = control.matcher(input);
              assertThat(snapshot(fast, fast.find(start)))
                  .as("/%s/ find(%s) on %s", regex, start, input.chars().boxed().toList())
                  .isEqualTo(snapshot(slow, slow.find(start)));
              assertThat(findTrace(fast)).isEqualTo(findTrace(slow));
              if (start < input.length()) {
                fast = Pattern.compile("").matcher(input);
                slow = Pattern.compile("").matcher(input);
                assertThat(fast.find(start)).isTrue();
                assertThat(slow.find(start)).isTrue();
                fast.usePattern(accelerated);
                slow.usePattern(control);
                assertThat(findTrace(fast))
                    .as("/%s/ after empty match at %s", regex, start)
                    .isEqualTo(findTrace(slow));
              }
              for (int end = start; end <= input.length(); end++) {
                for (boolean transparent : new boolean[] {false, true}) {
                  for (boolean anchoring : new boolean[] {false, true}) {
                    assertThat(regionTrace(accelerated, input, start, end, transparent, anchoring))
                        .as(
                            "/%s/ region [%s,%s), transparent=%s, anchoring=%s",
                            regex, start, end, transparent, anchoring)
                        .isEqualTo(regionTrace(control, input, start, end, transparent, anchoring));
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  @DisplayName("DFA-loop start acceleration preserves position-dependent state across inputs")
  void dfaLoopStartAccelerationPreservesPositionDependentStateAcrossInputs() {
    String regex = "(b|(?m:^a))c[0-9]";
    for (String lineTerminator : List.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029")) {
      Pattern accelerated = Pattern.compile(regex);
      Pattern control =
          Pattern.compile(regex, 0, EnginePathOptions.builder().startAcceleration(false).build());
      for (String input : List.of(lineTerminator + "acz9y", " ycby ", "y0c\n1bac19c1__19x y_")) {
        boolean expected = java.util.regex.Pattern.compile(regex).matcher(input).find();
        Utf8Input utf8 = Utf8Input.validated(input.getBytes(StandardCharsets.UTF_8));

        assertThat(control.find(utf8)).as("control for %s", printable(input)).isEqualTo(expected);
        assertThat(accelerated.find(utf8))
            .as("accelerated search for %s", printable(input))
            .isEqualTo(expected);
      }
    }

    String nonAsciiInput = "bxc\rca9\né\nac9é\r0x\r9a0";
    Pattern accelerated = Pattern.compile(regex);
    Pattern control =
        Pattern.compile(regex, 0, EnginePathOptions.builder().startAcceleration(false).build());
    boolean expected = java.util.regex.Pattern.compile(regex).matcher(nonAsciiInput).find();
    assertThat(control.matcher(nonAsciiInput).find()).isEqualTo(expected);
    assertThat(accelerated.matcher(nonAsciiInput).find()).isEqualTo(expected);
  }

  @Test
  @DisplayName("start-anchored fixed-offset plans preserve UTF-8 anchoring")
  void startAnchoredFixedOffsetPlansPreserveUtf8Anchoring() {
    String lateCandidate = "x".repeat(300) + "1c";
    for (String regex : List.of("\\A\\dc", "(?m:\\A\\d(?m:c))", "(\\A)[0-9]c")) {
      Pattern accelerated = Pattern.compile(regex);
      Pattern control =
          Pattern.compile(regex, 0, EnginePathOptions.builder().startAcceleration(false).build());

      assertThat(
              accelerated.find(Utf8Input.validated(lateCandidate.getBytes(StandardCharsets.UTF_8))))
          .as("accelerated search for %s", regex)
          .isFalse();
      assertThat(control.find(Utf8Input.validated(lateCandidate.getBytes(StandardCharsets.UTF_8))))
          .as("control search for %s", regex)
          .isFalse();
      assertThat(accelerated.find(Utf8Input.validated("1c".getBytes(StandardCharsets.UTF_8))))
          .as("anchored match for %s", regex)
          .isTrue();
    }
  }

  @Test
  @DisplayName("disabled start acceleration is not installed in forward DFAs")
  void disabledStartAccelerationIsNotInstalledInForwardDfas() {
    Pattern pattern =
        Pattern.compile(
            "foo[0-9]+", 0, EnginePathOptions.builder().startAcceleration(false).build());

    assertThat(pattern.forwardFirstMatchDfa().hasStartAcceleration()).isFalse();
    assertThat(pattern.forwardLongestMatchDfa().hasStartAcceleration()).isFalse();
  }

  @Test
  @DisplayName("OnePass paths match the canonical engine trace")
  void onePassPathsMatchCanonicalTrace() {
    assertEquivalent(
        "^([A-Z]+):(\\d+)$", "ABC:123", EnginePathOptions.builder().onePass(false).build());
  }

  @Test
  @DisplayName("DFA paths match the canonical engine trace")
  void dfaPathsMatchCanonicalTrace() {
    assertEquivalent(
        "([a-z]+)([0-9]+)",
        "xxabc123yydef45",
        EnginePathOptions.builder().dfa(false).reverseDfa(false).build());
  }

  @Test
  @DisplayName("forward-reverse DFA bounds match the capture-aware engine trace")
  void forwardReverseDfaBoundsMatchCaptureAwareEngineTrace() {
    assertEquivalent(
        "\\b[a-z]+ing\\b",
        "walking past a thing while talking and singing",
        EnginePathOptions.builder().dfa(false).reverseDfa(false).build());
  }

  @Test
  @DisplayName("BitState paths match the Pike NFA trace")
  void bitStatePathsMatchPikeNfaTrace() {
    assertEquivalent(
        "(a|aa)*b",
        "aaaaab",
        EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build());
  }

  @Test
  @DisplayName("lazy capture extraction matches eager capture extraction")
  void lazyCaptureExtractionMatchesEagerCaptureExtraction() {
    assertEquivalent(
        "([a-z]+)([0-9]+)",
        "xxabc123yydef45",
        EnginePathOptions.builder().lazyCaptureExtraction(false).build());
  }

  @Test
  @DisplayName("fixed-offset capture derivation matches engine capture extraction")
  void fixedOffsetCaptureDerivationMatchesEngineCaptureExtraction() {
    EnginePathOptions noFixedOffset =
        EnginePathOptions.builder().fixedOffsetCaptures(false).build();
    for (String regex :
        List.of(
            "\\b(\\w+)\\b", "\"([^\"]*)\"", "prefix([a-z]+)suffix", "(\\d{4})-(\\d{2})-(\\d{2})")) {
      assertEquivalent(regex, "prefixabcsuffix \"hello\" 2026-12-10 world", noFixedOffset);
    }
  }

  @Test
  @DisplayName("cold and warm harness modes exercise deferred-find, lazy-capture, and reset paths")
  void coldAndWarmHarnessModesExerciseDistinctRoutingPaths() {
    // Cold nullable-loop find enters deferredFind and keeps innerCapturesObserved false until an
    // inner capture group is read.
    Pattern coldLoop = Pattern.compile("(a?\\b?)*X");
    Matcher coldLoopMatcher = coldLoop.matcher("aaX zz aX");
    assertThat(coldLoopMatcher.find()).isTrue();
    assertThat(isDeferredFind(coldLoopMatcher)).isTrue();
    assertThat(coldLoopMatcher.capturesResolved()).isFalse();
    assertThat(coldLoop.innerCapturesObserved()).isFalse();
    assertThat(coldLoopMatcher.group()).isEqualTo("aaX");
    assertThat(isDeferredFind(coldLoopMatcher)).isFalse();
    assertThat(coldLoopMatcher.capturesResolved()).isFalse();
    assertThat(coldLoop.innerCapturesObserved()).isFalse();
    assertThat(coldLoopMatcher.group(1)).isEmpty();
    assertThat(coldLoop.innerCapturesObserved()).isTrue();

    // Warm unanchored nullable-loop find skips deferredFind, uses DFA group-zero bounds, and
    // defers inner captures.
    Pattern warmLoop = Pattern.compile("(a?\\b?)*X");
    warmUp(warmLoop, "aaX zz aX");
    assertThat(warmLoop.innerCapturesObserved()).isTrue();
    Matcher warmLoopMatcher = warmLoop.matcher("aaX zz aX");
    assertThat(warmLoopMatcher.find()).isTrue();
    assertThat(isDeferredFind(warmLoopMatcher)).isFalse();
    assertThat(warmLoopMatcher.capturesResolved()).isFalse();
    assertThat(warmLoopMatcher.group(1)).isEmpty();
    assertThat(warmLoopMatcher.capturesResolved()).isTrue();

    // Cold exact-engine fallback keeps lazyFallbackCaptures active across multi-match group-0
    // loops, whereas warm runs extract captures eagerly.
    EnginePathOptions noDfa = EnginePathOptions.builder().dfa(false).onePass(false).build();
    Pattern coldFallback = Pattern.compile("([a-z]+)([0-9]+)", 0, noDfa);
    Matcher coldFallbackMatcher = coldFallback.matcher("xxabc123yydef45");
    int matches = 0;
    while (coldFallbackMatcher.find()) {
      assertThat(coldFallbackMatcher.capturesResolved()).isFalse();
      assertThat(coldFallbackMatcher.group()).isNotEmpty();
      matches++;
    }
    assertThat(matches).isEqualTo(2);
    assertThat(coldFallback.innerCapturesObserved()).isFalse();

    Pattern warmFallback = Pattern.compile("([a-z]+)([0-9]+)", 0, noDfa);
    warmUp(warmFallback, "xxabc123yydef45");
    Matcher warmFallbackMatcher = warmFallback.matcher("xxabc123yydef45");
    assertThat(warmFallbackMatcher.find()).isTrue();
    assertThat(warmFallbackMatcher.capturesResolved()).isTrue();

    // Warm small-maxStates run actually hits DFA cache resets (recreating state id 1). Without
    // the start-register search, split runs the forward DFA.
    Pattern smallBudget =
        withSmallDfaCacheBudget(
            Pattern.compile(
                "\\b[a-z]+ing\\b", 0, EnginePathOptions.builder().startRegister(false).build()),
            SMALL_DFA_MAX_STATES);
    Dfa forwardFirst = smallBudget.getOrCreateThreadCache().forwardFirstMatchDfa;
    assertThat(forwardFirst).isNotNull();
    assertThat(smallBudget.matcher("x1ing").lookingAt()).isFalse();
    Object initialStateOne = firstCachedDfaState(forwardFirst);
    assertThat(initialStateOne).isNotNull();
    String prose = "walking past a thing while talking and singing";
    assertThat(smallBudget.split(prose)).containsExactly("", " past a ", " while ", " and ");
    Object afterResetStateOne = firstCachedDfaState(forwardFirst);
    assertThat(afterResetStateOne).isNotNull().isNotSameAs(initialStateOne);
    // With default options, the start-register search answers the same split.
    assertThat(
            withSmallDfaCacheBudget(Pattern.compile("\\b[a-z]+ing\\b"), SMALL_DFA_MAX_STATES)
                .split(prose))
        .containsExactly("", " past a ", " while ", " and ");
  }

  private static void assertEquivalent(String regex, String input, EnginePathOptions options) {
    // Cold mode: fresh Pattern per operation so innerCapturesObserved stays false and caches start
    // empty for every operation.
    assertOperationsEquivalent(
        "cold",
        regex,
        input,
        () -> Pattern.compile(regex),
        () -> Pattern.compile(regex, 0, options));

    // Warm mode: reuse one Pattern across all operations after observing inner captures (when
    // present) to exercise capture-observed routing and warm caches.
    Pattern defaultWarm = Pattern.compile(regex);
    Pattern forcedWarm = Pattern.compile(regex, 0, options);
    warmUp(defaultWarm, input);
    warmUp(forcedWarm, input);
    assertOperationsEquivalent("warm", regex, input, () -> defaultWarm, () -> forcedWarm);

    // Warm small-budget mode: reuse one Pattern whose DFAs have a tight state budget so cache
    // resets and budget-exhaustion fallbacks are exercised.
    Pattern defaultSmallDfa = withSmallDfaCacheBudget(Pattern.compile(regex), SMALL_DFA_MAX_STATES);
    Pattern forcedSmallDfa =
        withSmallDfaCacheBudget(Pattern.compile(regex, 0, options), SMALL_DFA_MAX_STATES);
    warmUp(defaultSmallDfa, input);
    warmUp(forcedSmallDfa, input);
    assertOperationsEquivalent(
        "warm-small-dfa", regex, input, () -> defaultSmallDfa, () -> forcedSmallDfa);
  }

  private static void assertOperationsEquivalent(
      String mode,
      String regex,
      String input,
      Supplier<Pattern> defaultPatterns,
      Supplier<Pattern> forcedPatterns) {
    assertThat(operationTrace(defaultPatterns.get().matcher(input), Operation.MATCHES))
        .as("[%s] matches trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(operationTrace(forcedPatterns.get().matcher(input), Operation.MATCHES));
    assertThat(operationTrace(defaultPatterns.get().matcher(input), Operation.LOOKING_AT))
        .as("[%s] lookingAt trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(operationTrace(forcedPatterns.get().matcher(input), Operation.LOOKING_AT));
    assertThat(groupZeroFindTrace(defaultPatterns.get().matcher(input)))
        .as("[%s] group-0 find trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(groupZeroFindTrace(forcedPatterns.get().matcher(input)));
    assertThat(findTrace(defaultPatterns.get().matcher(input)))
        .as("[%s] find trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(findTrace(forcedPatterns.get().matcher(input)));
    assertThat(defaultPatterns.get().matcher(input).replaceAll("<$0>"))
        .as("[%s] replaceAll trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(forcedPatterns.get().matcher(input).replaceAll("<$0>"));
    assertThat(defaultPatterns.get().matcher(input).replaceFirst("<$0>"))
        .as("[%s] replaceFirst trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(forcedPatterns.get().matcher(input).replaceFirst("<$0>"));
    assertThat(defaultPatterns.get().matcher(input).replaceAll(match -> "<" + match.group() + ">"))
        .as("[%s] functional replaceAll trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(
            forcedPatterns.get().matcher(input).replaceAll(match -> "<" + match.group() + ">"));
    assertThat(appendReplacementTrace(defaultPatterns.get().matcher(input)))
        .as("[%s] appendReplacement trace for /%s/ on %s", mode, regex, input)
        .isEqualTo(appendReplacementTrace(forcedPatterns.get().matcher(input)));
    for (int limit : new int[] {0, -1, 2}) {
      assertThat(defaultPatterns.get().split(input, limit))
          .as("[%s] split(limit=%s) for /%s/ on %s", mode, limit, regex, input)
          .containsExactly(forcedPatterns.get().split(input, limit));
      assertThat(defaultPatterns.get().splitWithDelimiters(input, limit))
          .as("[%s] splitWithDelimiters(limit=%s) for /%s/ on %s", mode, limit, regex, input)
          .containsExactly(forcedPatterns.get().splitWithDelimiters(input, limit));
    }
    assertThat(defaultPatterns.get().splitAsStream(input).toList())
        .as("[%s] splitAsStream for /%s/ on %s", mode, regex, input)
        .containsExactlyElementsOf(forcedPatterns.get().splitAsStream(input).toList());
    assertThat(defaultPatterns.get().splitAsStream(input).limit(2).toList())
        .as("[%s] splitAsStream(limit=2) for /%s/ on %s", mode, regex, input)
        .containsExactlyElementsOf(forcedPatterns.get().splitAsStream(input).limit(2).toList());
  }

  private static void warmUp(Pattern pattern, String input) {
    if (pattern.numGroups() > 0) {
      Matcher matcher = pattern.matcher(input);
      if (matcher.find()) {
        matcher.group(1);
      }
      if (!pattern.innerCapturesObserved()) {
        pattern.recordInnerCaptureAccess();
      }
    }
  }

  private static Pattern withSmallDfaCacheBudget(Pattern pattern, int maxStates) {
    EnginePathOptions options = pattern.enginePathOptions();
    if (!options.dfa() || !pattern.forwardDfaSupported()) {
      return pattern;
    }
    Pattern.ThreadCache cache = pattern.getOrCreateThreadCache();
    Prog flatDfaProg = pattern.flatDfaProg();
    Dfa.Setup forwardSetup = pattern.forwardDfaSetup();
    boolean accel = options.startAcceleration() && pattern.findPlan().dfaStartAcceleration();
    Utf8StartAccelerator utf8Accel = accel ? pattern.utf8StartAccelerator() : null;
    StringStartAccelerator stringAccel = accel ? pattern.stringStartAccelerator() : null;
    InnerLiteralSearch ils = innerLiteralSearch(pattern);
    cache.forwardExistenceDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, false, utf8Accel, stringAccel, ils, true);
    cache.forwardFirstMatchDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, false, utf8Accel, stringAccel, ils);
    cache.forwardLongestMatchDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, true, utf8Accel, stringAccel);
    if (options.reverseDfa()) {
      Prog reverseProg = pattern.flatReverseDfaProg();
      if (reverseProg != null) {
        cache.reverseDfa = new Dfa(reverseProg, maxStates, pattern.reverseDfaSetup(), true);
      }
    }
    return pattern;
  }

  private static InnerLiteralSearch innerLiteralSearch(Pattern pattern) {
    try {
      return (InnerLiteralSearch) INNER_LITERAL_SEARCH_FIELD.get(pattern);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  private static boolean isDeferredFind(Matcher matcher) {
    try {
      return DEFERRED_FIND_FIELD.getBoolean(matcher);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  private static Object firstCachedDfaState(Dfa dfa) {
    try {
      Object[] states = (Object[]) DFA_STATES_BY_ID_FIELD.get(dfa);
      return states.length > 1 ? states[1] : null;
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  private static Field declaredField(Class<?> owner, String name) {
    try {
      Field field = owner.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (NoSuchFieldException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static void assertUnguardedDfaFindEquivalent(String regex, String input) {
    Pattern canonical = Pattern.compile(regex);
    Pattern unguarded =
        Pattern.compile(
            regex, 0, EnginePathOptions.builder().onePass(false).bitState(false).build());

    assertFindPrefixEquivalent(
        unguarded.matcher(input), canonical.matcher(input), input.length() + 2, regex, input);
  }

  private static void assertFindPrefixEquivalent(
      Matcher actual, Matcher expected, int maxSteps, String regex, String input) {
    for (int step = 0; step < maxSteps; step++) {
      boolean actualFound = actual.find();
      boolean expectedFound = expected.find();
      assertThat(actualFound)
          .as("find step %s found state for /%s/ on %s", step, regex, input)
          .isEqualTo(expectedFound);
      if (!expectedFound) {
        return;
      }
      assertThat(snapshot(actual, true))
          .as("find step %s trace for /%s/ on %s", step, regex, input)
          .isEqualTo(snapshot(expected, true));
    }
    throw new AssertionError("find trace exceeded " + maxSteps + " steps for /" + regex + "/");
  }

  @Test
  @DisplayName("region traces are engine-path equivalent")
  void regionTracesAreEnginePathEquivalent() {
    EnginePathOptions forced =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .startAcceleration(false)
            .onePass(false)
            .dfa(false)
            .bitState(false)
            .lazyCaptureExtraction(false)
            .fixedOffsetCaptures(false)
            .build();
    Pattern defaultPattern = Pattern.compile("^[a-z]+$");
    Pattern forcedPattern = Pattern.compile("^[a-z]+$", 0, forced);
    Matcher defaultMatcher = defaultPattern.matcher("00abc11").region(2, 5);
    Matcher forcedMatcher = forcedPattern.matcher("00abc11").region(2, 5);

    assertThat(operationTrace(defaultMatcher, Operation.MATCHES))
        .isEqualTo(operationTrace(forcedMatcher, Operation.MATCHES));
  }

  @Test
  @DisplayName("transparent and anchoring bounds traces are engine-path equivalent")
  void boundsTracesAreEnginePathEquivalent() {
    EnginePathOptions forced = EnginePathOptions.builder().dfa(false).bitState(false).build();
    Pattern defaultPattern = Pattern.compile("^abc$");
    Pattern forcedPattern = Pattern.compile("^abc$", 0, forced);
    Matcher defaultMatcher =
        defaultPattern.matcher("00abc11").region(2, 5).useAnchoringBounds(false);
    Matcher forcedMatcher = forcedPattern.matcher("00abc11").region(2, 5).useAnchoringBounds(false);

    assertThat(operationTrace(defaultMatcher, Operation.MATCHES))
        .isEqualTo(operationTrace(forcedMatcher, Operation.MATCHES));
  }

  @Test
  @DisplayName("multiline CRLF anchor traces are engine-path equivalent")
  void multilineCrLfAnchorTracesAreEnginePathEquivalent() {
    assertEquivalent(
        "(?m)^abc$",
        "xx\r\nabc\r\nyy",
        EnginePathOptions.builder()
            .startAcceleration(false)
            .onePass(false)
            .dfa(false)
            .reverseDfa(false)
            .bitState(false)
            .build());
  }

  @Test
  @DisplayName("nested nullable loops are compiled for DFA and match correctly")
  void nestedNullableLoopsDfaEquivalence() {
    EnginePathOptions forcedDfa =
        EnginePathOptions.builder().onePass(false).bitState(false).build();
    EnginePathOptions eagerCaptures =
        EnginePathOptions.builder().lazyCaptureExtraction(false).build();

    // Case A: Alternation matching bug from dfa_nullable_loop_analysis.md
    assertEquivalent("(?:a?\\b?)*X|(?:a?b)*c", "bc", forcedDfa);

    // Case B: Greedy optional-matching bug from dfa_nullable_loop_analysis.md
    assertEquivalent("(?:a?\\b?)*X", "aaX", forcedDfa);

    // Capturing nullable loops exercise deferredFind and lazyFallbackCaptures when cold.
    assertEquivalent("(a?\\b?)*X", "aaX zz aX", forcedDfa);
    assertEquivalent("(a?\\b?)*X", "aaX zz aX", eagerCaptures);
    assertEquivalent("((?:a?)*b)", "aab xx ab", forcedDfa);
    assertEquivalent("(?:(a?)|b)*c", "abac xx bc", forcedDfa);
  }

  @Test
  @DisplayName("priority inversion boundary patterns match across all engine paths")
  void priorityInversionEquivalence() {
    // 1. Alternation priority inversion
    String regex1 = "(?:\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*')|(\\btype\\b)";
    String input1 = "x = \"type\"";
    // Assert DFA vs canonical (NFA)
    assertEquivalent(
        regex1, input1, EnginePathOptions.builder().onePass(false).bitState(false).build());
    // Assert BitState vs canonical (NFA)
    assertEquivalent(regex1, input1, EnginePathOptions.builder().dfa(false).onePass(false).build());

    // 2. Lazy quantifier priority inversion
    String regex2 = "\\[.*?\\]\\((.*?)\\)|(\\b\\w+\\.md\\b)";
    String input2 = "abc [def](xyz.md) ghi";
    // Assert DFA vs canonical (NFA)
    assertEquivalent(
        regex2, input2, EnginePathOptions.builder().onePass(false).bitState(false).build());
    // Assert BitState vs canonical (NFA)
    assertEquivalent(regex2, input2, EnginePathOptions.builder().dfa(false).onePass(false).build());
  }

  @Test
  @DisplayName("reverse DFA preserves deferred starts at consuming boundaries")
  void reverseDfaPreservesDeferredStartsAtConsumingBoundaries() {
    String regex = "(?:(?:\\ba?)|\\B|[^a])a?";
    String input = "ba";
    EnginePathOptions forcedDfa =
        EnginePathOptions.builder().onePass(false).bitState(false).build();

    assertEquivalent(regex, input, forcedDfa);
  }

  @Test
  @DisplayName("Shift DFA matches and lookingAt equivalent to canonical engine")
  void shiftDfaEquivalence() {
    EnginePathOptions forcedShift =
        EnginePathOptions.builder()
            .shiftDfa(true)
            .dfa(false)
            .onePass(false)
            .bitState(false)
            .build();

    EnginePathOptions disabledShift = EnginePathOptions.builder().shiftDfa(false).build();

    String[] patterns = {
      "true|false",
      "null",
      "[0-9]{1,4}",
      "[a-zA-Z_][a-zA-Z0-9_]*",
      "[0-9]{4}-[0-9]{2}",
      "[\\x00-\\x21\\x23-\\x7F]*\"",
      "abc|abd|xyz"
    };

    String[] inputs = {
      "true",
      "false",
      "null",
      "1234",
      "99",
      "_identifier123",
      "2026-08",
      "some_text\"",
      "abc",
      "xyz",
      "mismatch",
      "",
      "12345",
      "truee",
      "2026-8"
    };

    for (String pattern : patterns) {
      for (String input : inputs) {
        assertEquivalent(pattern, input, forcedShift);
        assertEquivalent(pattern, input, disabledShift);
      }
    }
  }

  @Test
  @DisplayName("OnePass stripped-$ patterns match JDK and non-OnePass paths on trailing CRLF")
  void onePassStrippedDollarTrailingCrlfEquivalence() {
    EnginePathOptions noOnePass = EnginePathOptions.builder().onePass(false).build();
    List<String> patterns =
        List.of(
            "^[^\\n]+$",
            "^a\\r?$",
            "^a\\s?$",
            "\\A[^\\n]+\\Z",
            "^([^\\n]+)$",
            "^([^\\r\\n]+)(\\r)?$",
            "^([a-z]+)(\\s)?$",
            "^[^\\n]+\\b$",
            "^[^\\n]+\\B$",
            "(?s)^.+$",
            "^a\\r?\\n?$",
            "(?d)^[^\\n]+$",
            "(?d)^a\\r?$");
    List<String> inputs =
        List.of(
            "",
            "\n",
            "\r",
            "\r\n",
            "a",
            "a\n",
            "a\r",
            "a\r\n",
            "a\r\n\n",
            "a\r\nx",
            "abc",
            "abc\n",
            "abc\r",
            "abc\r\n",
            "abc \r\n",
            "abc\r\n\r\n",
            "abc\r\nx",
            "abc\u0085",
            "abc\u2028",
            "abc\u2029",
            "x\r\n");

    for (String regex : patterns) {
      Pattern defaultPattern = Pattern.compile(regex);
      assertThat(defaultPattern.canOnePassFind())
          .as("/%s/ should exercise the OnePass find path", regex)
          .isTrue();
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

      for (String input : inputs) {
        assertEquivalent(regex, input, noOnePass);

        Matcher safeFind = defaultPattern.matcher(input);
        java.util.regex.Matcher jdkFind = jdk.matcher(input);
        assertThat(safeFind.find())
            .as("JDK find parity for /%s/ on %s", regex, printable(input))
            .isEqualTo(jdkFind.find());
        if (jdkFind.hasMatch()) {
          assertThat(safeFind.start()).isEqualTo(jdkFind.start());
          assertThat(safeFind.end()).isEqualTo(jdkFind.end());
          for (int g = 0; g <= jdkFind.groupCount(); g++) {
            assertThat(safeFind.group(g))
                .as("group %d for /%s/ on %s", g, regex, printable(input))
                .isEqualTo(jdkFind.group(g));
          }
        }
        assertThat(defaultPattern.matcher(input).matches())
            .as("JDK matches parity for /%s/ on %s", regex, printable(input))
            .isEqualTo(jdk.matcher(input).matches());
        assertThat(defaultPattern.matcher(input).replaceAll("X"))
            .as("JDK replaceAll parity for /%s/ on %s", regex, printable(input))
            .isEqualTo(jdk.matcher(input).replaceAll("X"));
        assertThat(defaultPattern.matcher(input).replaceFirst("X"))
            .as("JDK replaceFirst parity for /%s/ on %s", regex, printable(input))
            .isEqualTo(jdk.matcher(input).replaceFirst("X"));
      }
    }

    // Nullable anchored stripped-$ patterns hit replaceDfaOptimized's OnePass submatch path, and
    // unanchored stripped-$ patterns hit resolveCapturesOnInput. Both require the match to end at
    // the DFA's bound (endMatch=true, endPos < text.length()).
    for (String regex :
        List.of(
            "^([a\\n]*)(b?)$",
            "^([^\\r\\n]*)(\\r)?$",
            "([a\\n]+)(b?)$",
            "([^\\r\\n]+)(\\r)?$",
            "^([a\\n]*?)(b?)$",
            "^([^\\r\\n]*?)(\\r)?$",
            "([^\\r\\n]+?)(\\r)?$")) {
      Pattern canonical = Pattern.compile(regex);
      assertThat(canonical.canOnePassSubmatch()).as("/%s/ OnePass submatch", regex).isTrue();
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : List.of("a\n\r\n", "a\r\n", "abc\r\n", "a\nb\r\n", "a\n\n", "\r\n")) {
        assertEquivalent(regex, input, noOnePass);
        assertThat(canonical.matcher(input).replaceAll("[$1|$2]"))
            .as("JDK replaceAll captures for /%s/ on %s", regex, printable(input))
            .isEqualTo(jdk.matcher(input).replaceAll("[$1|$2]"));
      }
    }
  }

  private static List<MatchTrace> regionTrace(
      Pattern pattern, String input, int start, int end, boolean transparent, boolean anchoring) {
    Matcher matcher =
        pattern.matcher(input).useTransparentBounds(transparent).useAnchoringBounds(anchoring);
    List<MatchTrace> result = new ArrayList<>();
    matcher.region(start, end);
    result.add(snapshot(matcher, matcher.matches()));
    matcher.region(start, end);
    result.add(snapshot(matcher, matcher.lookingAt()));
    matcher.region(start, end);
    for (int step = 0; step <= input.length() + 1; step++) {
      boolean found = matcher.find();
      result.add(snapshot(matcher, found));
      if (!found) {
        return result;
      }
    }
    throw new AssertionError("find sequence did not terminate");
  }

  private static MatchTrace operationTrace(Matcher matcher, Operation operation) {
    boolean matched =
        switch (operation) {
          case MATCHES -> matcher.matches();
          case LOOKING_AT -> matcher.lookingAt();
        };
    return snapshot(matcher, matched);
  }

  private static List<MatchTrace> groupZeroFindTrace(Matcher matcher) {
    List<MatchTrace> traces = new ArrayList<>();
    while (matcher.find()) {
      traces.add(
          new MatchTrace(
              true, List.of(new GroupTrace(matcher.group(), matcher.start(), matcher.end()))));
    }
    traces.add(new MatchTrace(false, List.of()));
    return traces;
  }

  private static List<MatchTrace> findTrace(Matcher matcher) {
    List<MatchTrace> traces = new ArrayList<>();
    while (matcher.find()) {
      traces.add(snapshot(matcher, true));
    }
    traces.add(snapshot(matcher, false));
    return traces;
  }

  private static String printable(String input) {
    return input.replace("\r", "\\r").replace("\n", "\\n");
  }

  private static String appendReplacementTrace(Matcher matcher) {
    StringBuilder builder = new StringBuilder();
    while (matcher.find()) {
      matcher.appendReplacement(builder, "<$0>");
    }
    matcher.appendTail(builder);
    return builder.toString();
  }

  private static MatchTrace snapshot(Matcher matcher, boolean matched) {
    List<GroupTrace> groups = new ArrayList<>();
    if (matched) {
      for (int group = 0; group <= matcher.groupCount(); group++) {
        groups.add(new GroupTrace(matcher.group(group), matcher.start(group), matcher.end(group)));
      }
    }
    return new MatchTrace(matched, groups);
  }

  private enum Operation {
    MATCHES,
    LOOKING_AT
  }

  private record MatchTrace(boolean matched, List<GroupTrace> groups) {}

  private record GroupTrace(String value, int start, int end) {}
}

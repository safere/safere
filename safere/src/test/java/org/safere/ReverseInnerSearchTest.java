// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.safere.ReverseInnerSearch.Analysis;
import org.safere.ReverseInnerSearch.InitialState;
import org.safere.ReverseInnerSearch.Mode;
import org.safere.ReverseInnerSearch.Rejection;

/** Compile-time extraction of {@link ReverseInnerSearch} plans. */
@DisabledForCrosscheck("ReverseInnerSearch plans and start plans are internal SafeRE APIs")
class ReverseInnerSearchTest {
  private static final String EMOJI = "\uD83D\uDE00";

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void deeplyNestedCapturesAroundThePivotCompileAndFind(boolean beforePivot) {
    int depth = 12_000;
    String capture = "(".repeat(depth) + (beforePivot ? "\\w+" : "a") + ")".repeat(depth);
    String regex = beforePivot ? capture + "\\s*=" : "\\w+\\s*=" + capture;
    Matcher matcher = Pattern.compile(regex).matcher(" ".repeat(300) + "key=a");

    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo(beforePivot ? "key=" : "key=a");
    assertThat(matcher.group(depth)).isEqualTo(beforePivot ? "key" : "a");
  }

  /**
   * One row per pattern: the start plan on main, the pivot literal and mode ({@code WALK{min,max}},
   * {@code DFA} or {@code DFA(assert)}; null when no pivot is reported), and the expected rejection
   * (null when the pattern gets a plan).
   */
  static Stream<Arguments> modePinRows() {
    return Stream.of(
        // None/CharClass start plans get a plan.
        row("\\w+\\s*=", "CharClass", "=", "DFA", null),
        row("\\w+\\s*=\\s*\\d+", "CharClass", "=", "DFA", null),
        row("[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+", "CharClass", "@", "WALK{1,64}", null),
        row("([\\w.+-]{1,64})@[\\w-]+\\.[\\w.-]+", "CharClass", "@", "WALK{1,64}", null),
        row("\\w+(?:\\.\\w+)*@\\w+", "CharClass", "@", "DFA", null),
        row("\\w+\\s*:\\s*\\d+", "CharClass", ":", "DFA", null),
        row("[a-z]+\\d*@x\\w+", "CharClass", "@x", "DFA", null),
        row("(?:\\d{1,3}\\.){3}\\d{1,3}", "CharClass", ".", "WALK{1,3}", null),
        row("\\b\\w+\\s*=", "CharClass", "=", "DFA(assert)", null),
        row("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b", "CharClass", ".", "DFA(assert)", null),
        row("[ab]{2,}@x", "CharClass", "@x", "WALK{2,inf}", null),
        row("[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)", "None", EMOJI, "WALK{1,64}", null),
        // Same analysis, but LeadingExpansion/FixedOffset start plans aren't candidates yet.
        row(
            "[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
            "LeadingExpansion",
            "@",
            "WALK{1,inf}",
            "INNER_LITERAL_PLAN"),
        row(
            "\\w+://[^/\\s?#]+[^\\s?#]+(?:\\?[^\\s#]*)?(?:#\\S*)?",
            "LeadingExpansion",
            "://",
            "WALK{1,inf}",
            "INNER_LITERAL_PLAN"),
        row("\\w+@\\w+\\.com", "LeadingExpansion", "@", "WALK{1,inf}", "INNER_LITERAL_PLAN"),
        row("\\w+=[\\w=]*;", "LeadingExpansion", "=", "WALK{1,inf}", "INNER_LITERAL_PLAN"),
        row("a+@x", "LeadingExpansion", "@x", "WALK{1,inf}", "INNER_LITERAL_PLAN"),
        row("(?i)k+@x", "LeadingExpansion", "@", "WALK{1,inf}", "INNER_LITERAL_PLAN"),
        row(
            "\\b[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
            "LeadingExpansion",
            "@",
            "DFA(assert)",
            "INNER_LITERAL_PLAN"),
        row(
            "[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+",
            "LeadingExpansion",
            ".",
            "WALK{1,inf}",
            "INNER_LITERAL_PLAN"),
        row(
            "\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}",
            "FixedOffset",
            ".",
            "WALK{1,3}",
            "INNER_LITERAL_PLAN"),
        row(
            "\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b",
            "FixedOffset",
            ".",
            "DFA(assert)",
            "INNER_LITERAL_PLAN"),
        row("[ab]{0,3}@x", "FixedOffset", "@x", "WALK{0,3}", "INNER_LITERAL_PLAN"),
        row("[ab]{3}@x", "FixedOffset", "@x", "WALK{3,3}", "INNER_LITERAL_PLAN"),
        row("(foo|bar)?baz\\w+", "FixedOffset", "baz", "DFA", "INNER_LITERAL_PLAN"),
        row(
            "[^\\x{1F600}\\s]+\\x{1F600}(?:[^;\\n]*;|\\w)",
            "LeadingExpansion",
            EMOJI,
            "WALK{1,inf}",
            "INNER_LITERAL_PLAN"),
        // An alternation that only starts the pattern leaves a rarer literal after it available.
        row("(?:GET|POST|PUT)\\s+\\d+=MARKER", "MultiLiteral", "=MARKER", "DFA", null),
        row("(?i:info|warn|error)\\d*=MARKER", "MultiLiteral", "=MARKER", "DFA", null),
        // End assertions may follow the literal, but no pivot may follow one.
        row("(?m)\\w+\\s*=\\s*\\w*$", "CharClass", "=", "DFA", null),
        row("\\w+\\s*:(?:\\d+|$)", "CharClass", ":", "DFA", null),
        row("\\w+\\s*:(?:\\d+|\\z)", "CharClass", ":", "DFA", null),
        row("(?m)\\w+\\s*=\\w*$\\s+[a-z]+@x", "CharClass", "=", "DFA", null),
        row("(?m)\\w+\\s*$\\s+[a-z]+@x", "CharClass", null, null, "NO_PIVOT"),
        row("(?m)(\\w+$)?\\s*=>", "None", null, null, "NO_PIVOT"),
        // LineAnchor plans need a consuming prefix after the anchor and a literal that isn't one
        // dense unit.
        row("(?m)^[\\w.]+@x", "LineAnchor", "@x", "DFA(assert)", null),
        row("(?m)^\\s*name:\\s*(\\w+)$", "LineAnchor", "name:", "DFA(assert)", null),
        row("(?m)^ERROR:\\s*\\w+", "LineAnchor", null, null, "START_PLAN"),
        row("(?m)^\\w+\\s*=\\s*\\d+", "LineAnchor", "=", "DFA(assert)", "LINE_ANCHOR_PLAN"),
        // Not applicable, or no literal satisfies the leftmost-first condition.
        row("(?m)^.*ERROR", "LeadingExpansion", null, null, "C1"),
        row(".*foo", "LeadingExpansion", null, null, "C1"),
        row("[^\\n]*ERROR", "LeadingExpansion", null, null, "C1"),
        row("[a-z]+ing\\b", "LeadingExpansion", null, null, "C1"),
        row("\\w+\\s+said", "LeadingExpansion", null, null, "C1"),
        row("(?:..acbb|b)a(?:c|d)", "None", null, null, "C1"),
        row("(?:xaab|a)+ab", "CharClass", null, null, "C1"),
        row("\\w+\\s*ing\\b", "CharClass", null, null, "C1"));
  }

  @Test
  void pinsTheLiteralAndModeOfEveryRow() {
    assertThat(modePinRows().count()).isEqualTo(46);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("modePinRows")
  void modePin(String regex, String startPlan, String literal, String mode, String rejection) {
    Pattern pattern = Pattern.compile(regex);
    Analysis analysis = pattern.reverseInnerAnalysis();

    assertThat(pattern.startPlan().getClass().getSimpleName()).isEqualTo(startPlan);
    assertThat(analysis.rejection())
        .isEqualTo(rejection == null ? null : Rejection.valueOf(rejection));
    assertThat(analysis.literal()).isEqualTo(literal);
    assertThat(mode(analysis)).isEqualTo(mode);
    assertThat(pattern.reverseInnerSearch() != null).isEqualTo(rejection == null);
    if (rejection == null) {
      ReverseInnerSearch search = pattern.reverseInnerSearch();
      assertThat(search.literal()).isEqualTo(literal);
      assertThat(search.mode()).isEqualTo(analysis.mode());
    }
  }

  /**
   * Patterns whose results a reverse-inner search would get wrong without the literal condition, by
   * shape, and converted rust-lang/regex reproducers.
   */
  static Stream<Arguments> leftmostFirstCounterexamples() {
    return Stream.of(
        // The prefix can contain the literal.
        Arguments.of("(?:xaab|a)ab", "FixedOffset"),
        Arguments.of("(?:xaab|a)+ab", "CharClass"),
        // A nullable prefix and a periodic literal.
        Arguments.of("(?:ya)?aa", "FixedOffset"),
        Arguments.of("[ay]{0,2}aa", "FixedOffset"),
        Arguments.of("[ay]+aa", "LeadingExpansion"),
        // A literal set with cross-literal overlap (rust-lang/regex PR #1364).
        Arguments.of("(?:..acbb|b)a(?:c|d)", "None"),
        Arguments.of("(?:\\s+.\\w+acbb|b)a(?:c|d)", "CharClass"),
        Arguments.of("(?:(?:a|b)abb|b)ab", "FixedOffset"),
        // An alternation that hides the literal.
        Arguments.of("(?:.abab|b)ab", "FixedOffset"),
        Arguments.of("(?:b|.aba){1,3}ab", "FixedOffset"),
        // Prefixes that reach the literal and would need other proofs.
        Arguments.of("[a-z]+ing\\b", "LeadingExpansion"),
        Arguments.of("\\w+\\s*ing\\b", "CharClass"),
        Arguments.of(".*foo", "LeadingExpansion"),
        Arguments.of("(?s).+=", "None"),
        Arguments.of("\\w+\\s+said", "LeadingExpansion"),
        Arguments.of("[\\x{1F600}-\\x{1F64F}]{1,64}\\x{1F600}", "CharClass"),
        Arguments.of("[^\\s]{1,64}\\x{1F600}", "None"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("leftmostFirstCounterexamples")
  void leftmostFirstCounterexamplesGetNoPlan(String regex, String startPlan) {
    Pattern pattern = Pattern.compile(regex);

    assertThat(pattern.startPlan().getClass().getSimpleName()).isEqualTo(startPlan);
    assertThat(pattern.reverseInnerAnalysis().rejection()).isEqualTo(Rejection.C1);
    assertThat(pattern.reverseInnerSearch()).isNull();
  }

  @Test
  void counterexamplesCoverEveryApplicablePlanKind() {
    assertThat(leftmostFirstCounterexamples().map(arguments -> arguments.get()[1]))
        .contains("None", "CharClass", "LeadingExpansion", "FixedOffset");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource
  void loweredBoundedRepetitions(String regex, String mode) {
    Pattern pattern = Pattern.compile(regex);

    assertThat(containsOp(simplified(regex), RegexpOp.REPEAT)).isFalse();
    assertThat(pattern.reverseInnerSearch()).isNotNull();
    assertThat(mode(pattern.reverseInnerAnalysis())).isEqualTo(mode);
  }

  static Stream<Arguments> loweredBoundedRepetitions() {
    return Stream.of(
        // {k,k+d}: k copies, then a nested QUEST chain of depth d.
        Arguments.of("[a-z]{3,40}@", "WALK{3,40}"),
        Arguments.of("[a-z]{1,64}@", "WALK{1,64}"),
        // {k,}: k copies, then STAR (shown as k-1 copies and PLUS after simplification).
        Arguments.of("[a-z]{5,}@", "WALK{5,inf}"),
        Arguments.of("\\w{2,}\\s*=", "DFA"),
        // Mixed leaves can't walk.
        Arguments.of("[a-z]{2,40}[0-9]{1,30}@", "DFA"),
        Arguments.of("[a-z]{1,20}0[a-z]{1,20}@", "DFA"));
  }

  @Test
  void plainConcatFlatteningExposesUnrolledLiterals() {
    String regex = "(?:\\d{1,3}\\.){3}\\d{1,3}";
    Regexp simplified = simplified(regex);

    // {3} unrolls into plain CONCAT children; the literal is only visible after flattening them.
    assertThat(simplified.op).isEqualTo(RegexpOp.CONCAT);
    assertThat(simplified.subs).anyMatch(sub -> sub.op == RegexpOp.CONCAT);
    assertThat(ReverseInnerSearch.flatten(simplified)).anyMatch(e -> e.op == RegexpOp.LITERAL);

    for (String variant : List.of(regex, "(\\d{1,3}\\.){3}\\d{1,3}")) {
      Analysis analysis = Pattern.compile(variant).reverseInnerAnalysis();
      assertThat(analysis.rejection()).isNull();
      assertThat(analysis.literal()).isEqualTo(".");
      assertThat(mode(analysis)).isEqualTo("WALK{1,3}");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\b[a-z]{1,64}@", "\\B[a-z]{1,64}@", "[a-z]{1,64}\\b@", "\\B\\w+\\s*="})
  void prefixAssertionsForceDfaMode(String regex) {
    ReverseInnerSearch search = Pattern.compile(regex).reverseInnerSearch();

    assertThat(search).isNotNull();
    assertThat(search.mode()).isEqualTo(Mode.DFA);
    assertThat(search.walkClass()).isNull();
    assertThat(Pattern.compile(regex).reverseInnerAnalysis().prefixAssertion()).isTrue();
  }

  @Test
  void sameShapeWithoutAssertionWalks() {
    ReverseInnerSearch search = Pattern.compile("[a-z]{1,64}@").reverseInnerSearch();

    assertThat(search.mode()).isEqualTo(Mode.WALK);
    assertThat(search.walkMin()).isEqualTo(1);
    assertThat(search.walkMax()).isEqualTo(64);
    assertThat(search.walkClass().contains('q')).isTrue();
    assertThat(search.walkClass().contains('@')).isFalse();
    assertThat(search.reversePrefixProg()).isNull();
    assertThat(search.reversePrefixSetup()).isNull();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource
  void foldCaseAndAstralExactness(String regex, String literal) {
    Analysis analysis = Pattern.compile(regex).reverseInnerAnalysis();

    if (literal == null) {
      assertThat(analysis.rejection()).isEqualTo(Rejection.NO_PIVOT);
    } else {
      assertThat(analysis.rejection()).isNull();
      assertThat(analysis.literal()).isEqualTo(literal);
    }
  }

  static Stream<Arguments> foldCaseAndAstralExactness() {
    return Stream.of(
        // Caseless runes stay exact under (?i) and (?iu); cased ones end the run.
        Arguments.of("(?i)\\w+\\s*=", "="),
        Arguments.of("(?i)\\w+\\s*=x", "="),
        Arguments.of("(?iu)\\w+\\s*@x", "@"),
        Arguments.of("(?i)[a-z]+\\d*@x\\w+", "@"),
        // The Kelvin sign folds to k only under Unicode case folding.
        Arguments.of("(?i)[a-z]+\\d*\\x{212A}x", "\u212A"),
        Arguments.of("(?iu)[a-z]+\\d*\\x{212A}x", null),
        Arguments.of("(?iu)\\w+\\s*\\x{212A}", null),
        // Astral literals: Deseret folds under (?iu), the emoji has no case.
        Arguments.of("\\w+\\s*\\x{10400}", "\uD801\uDC00"),
        Arguments.of("(?iu)[^\\x{10400}\\s]{1,8}\\x{10400}", null),
        Arguments.of("(?iu)[^\\x{1F600}\\s]{1,8}\\x{1F600}", EMOJI),
        Arguments.of("\\w+\\s*\\x{1F600}y", EMOJI + "y"),
        // Surrogate runes are never pivots, even adjacent ones that would pair up in a string.
        Arguments.of("\\w+\\s*\\x{D800}", null),
        Arguments.of("[a\\x{D801}\\x{DC00}]{1,64}\\x{D801}\\x{DC00}", null),
        Arguments.of("\\w+\\s*\\x{D801}\\x{DC00}\\w*=", "="));
  }

  @ParameterizedTest
  @ValueSource(strings = {"[a&&b]+\\s*=", "[^\\x{0}-\\x{10FFFF}]+="})
  void prefixThatCanNeverMatchIsRejected(String regex) {
    Analysis analysis = Pattern.compile(regex).reverseInnerAnalysis();
    assertThat(analysis.rejection()).isEqualTo(Rejection.PREFIX_OPS);
    assertThat(analysis.literal()).isEqualTo("=");
  }

  @Test
  void kelvinSignInUnicodeFoldedPrefixFailsC1() {
    // Under (?iu), [a-z] contains U+212A, so the prefix can consume an exact Kelvin-sign literal.
    assertThat(Pattern.compile("(?iu)[a-z]{1,64}\\x{212A}").reverseInnerAnalysis().rejection())
        .isEqualTo(Rejection.NO_PIVOT);
    assertThat(Pattern.compile("(?u)[a-zK]{1,64}\\x{212A}").reverseInnerAnalysis().rejection())
        .isNull();
    assertThat(Pattern.compile("(?i)[a-z]{1,64}\\x{212A}").reverseInnerSearch().mode())
        .isEqualTo(Mode.WALK);
  }

  @Test
  void astralPivotUnits() {
    ReverseInnerSearch search =
        Pattern.compile("[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)").reverseInnerSearch();

    assertThat(search.literalUnits()).isEqualTo(2);
    assertThat(search.firstUnits()).isEqualTo(2);
    assertThat(search.witness()).isEqualTo(0x1F600);

    ReverseInnerSearch twoCodePoints = Pattern.compile("\\w+\\s*\\x{1F600}y").reverseInnerSearch();
    assertThat(twoCodePoints.literalUnits()).isEqualTo(3);
    assertThat(twoCodePoints.firstUnits()).isEqualTo(2);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
        "\\w+@\\w+\\.com",
        "(foo|bar)?baz\\w+",
        "[^@]+@[^@]+",
        "\\d{3}-\\d{4}",
        "[a-c]{2,4}@"
      })
  void innerLiteralStartPlansAreRejected(String regex) {
    Pattern pattern = Pattern.compile(regex);
    Analysis analysis = pattern.reverseInnerAnalysis();

    assertThat(ReverseInnerSearch.startPlanKind(pattern.startPlan()))
        .isEqualTo(ReverseInnerSearch.StartPlanKind.INNER_LITERAL);
    assertThat(analysis.rejection()).isEqualTo(Rejection.INNER_LITERAL_PLAN);
    assertThat(analysis.literal()).isNotNull();
    assertThat(pattern.reverseInnerSearch()).isNull();
  }

  @Test
  void startPlansWithoutAKind() {
    for (String regex : List.of("foo\\w+bar", "foo|bar", "(?m)^foo\\w+=", "[a-z]{3}[0-9]")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(ReverseInnerSearch.startPlanKind(pattern.startPlan())).as(regex).isNull();
      assertThat(pattern.reverseInnerAnalysis().rejection())
          .as(regex)
          .isEqualTo(Rejection.START_PLAN);
    }
  }

  @Test
  void lineAnchorStartPlansHaveAKind() {
    for (String regex : List.of("(?m)^\\w+=", "(?m)^[\\w.]+@x", "(?m)^\\s*name:")) {
      assertThat(ReverseInnerSearch.startPlanKind(Pattern.compile(regex).startPlan()))
          .as(regex)
          .isEqualTo(ReverseInnerSearch.StartPlanKind.LINE_ANCHOR);
    }
  }

  /**
   * A line anchor without a literal start plan still needs a consuming prefix: with only the anchor
   * before the literal, the line-anchor scan keeps the pattern.
   */
  @Test
  void lineAnchorPrefixMustConsume() {
    MultiAnchorDescriptor.StartPlan lineAnchor =
        new MultiAnchorDescriptor.StartPlan.LineAnchor(
            new Pattern.StartAcceleration(true, false, null), null);
    assertThat(
            ReverseInnerSearch.analyze(simplified("(?m)^ERROR:\\s*\\w+"), lineAnchor, null)
                .rejection())
        .isEqualTo(Rejection.LINE_ANCHOR_PLAN);
    assertThat(
            ReverseInnerSearch.analyze(simplified("(?m)^\\s*ERROR:\\s*\\w+"), lineAnchor, null)
                .rejection())
        .isNull();
  }

  /** Stripped end anchors are left to the end-anchored search, however the anchor is written. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "\\w+\\s*=$",
        "\\w+\\s*=\\z",
        "\\w+\\s*=\\Z",
        "(\\w+\\s*=\\w+)$",
        "(?:\\w+\\s*=\\w+$)",
        "(?m)^\\w+=>\\s*\\w+\\z",
        "(?d)\\w+\\s*=$"
      })
  void strippedEndAnchorsAreRejected(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.prog().anchorEnd()).isTrue();
    assertRejection(regex, Rejection.END_ANCHORED_PLAN);
    // Without the stripped anchor, the same shape gets a plan.
    assertThat(ReverseInnerSearch.analyze(simplified(regex), pattern.startPlan(), null).rejection())
        .isNull();
  }

  /** Multiline {@code $} and unstripped text-end anchors after the literal keep the plan. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?m)\\w+\\s*=$",
        "(?m)\\w+\\s*=\\w+$",
        "(?md)\\w+\\s*=\\w+$",
        "\\w+\\s*=(?:\\d+|$)",
        "\\w+\\s*=(?:\\d+|\\Z)",
        "\\w+\\s*=(?:$|;)\\s*\\w+",
      })
  void endAssertionsAfterTheLiteralKeepThePlan(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.prog().anchorEnd()).isFalse();
    assertThat(pattern.reverseInnerAnalysis().rejection()).isNull();
    assertThat(pattern.reverseInnerSearch()).isNotNull();
  }

  @Test
  void patternLevelGates() {
    assertRejection("\\w+\\s*=$", Rejection.END_ANCHORED_PLAN);
    assertRejection("\\w+\\s*=\\z", Rejection.END_ANCHORED_PLAN);
    assertRejection("\\A\\w+\\s*=", Rejection.DFA_TRUST);
    assertRejection("(?:\\A|,)\\w+\\s*=", Rejection.PROGRAM_ASSERTION);
    assertRejection("^\\w+\\s*=", Rejection.DFA_TRUST);
    assertRejection("\\w+\\s*\\G=", Rejection.DFA_TRUST);
    assertRejection("\\w+\\s*=\\X", Rejection.DFA_TRUST);
    assertRejection("[a-z]{1,64}(?:@|#)", Rejection.NO_PIVOT);
    assertThat(Pattern.compile("(a*)*\\s*=").reverseInnerAnalysis().rejection()).isNull();
  }

  @Test
  void engineOptionsGate() {
    List<EnginePathOptions> disabled =
        List.of(
            EnginePathOptions.builder().dfa(false).build(),
            EnginePathOptions.builder().reverseDfa(false).build(),
            EnginePathOptions.builder().startAcceleration(false).build(),
            EnginePathOptions.builder().literalFastPaths(false).build());
    for (EnginePathOptions options : disabled) {
      Pattern pattern = Pattern.compile("\\w+\\s*=", 0, options);
      assertThat(pattern.reverseInnerSearch()).isNull();
      assertThat(pattern.reverseInnerAnalysis().rejection()).isEqualTo(Rejection.ENGINE_OPTIONS);
    }
  }

  @Test
  void prefixProgramSizeLimit() {
    Pattern atLimit = Pattern.compile("\\p{L}{1,120}\\s*\\p{N}{1,120}\\s*=");
    assertThat(atLimit.reverseInnerSearch().reversePrefixProg().size())
        .isLessThanOrEqualTo(ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);

    assertRejection("(?:\\p{L}|\\p{N}){1,200}\\s*=", Rejection.PREFIX_SIZE);
  }

  @Test
  void reversePrefixCompileCapAndPostFlattenBoundary() {
    // Below both the raw compile cap and post-flatten limit: accepted with identical reverse prog.
    Pattern smallNullable = Pattern.compile("(?:(a?)*){20}y");
    ReverseInnerSearch smallSearch = smallNullable.reverseInnerSearch();
    assertThat(smallSearch).isNotNull();
    assertThat(smallSearch.mode()).isEqualTo(Mode.DFA);
    assertThat(smallSearch.reversePrefixProg().size())
        .isLessThanOrEqualTo(ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);
    assertPrefixProgMatchesUnconstrained(smallNullable, "(?:(a?)*){20}");

    // Just under the raw compile cap: accepted identically to uncapped.
    Pattern nearCap = Pattern.compile("\\p{L}{1,126}\\s*\\p{N}{1,126}\\s*=");
    assertThat(nearCap.reverseInnerSearch()).isNotNull();
    assertThat(nearCap.reverseInnerSearch().reversePrefixProg().size())
        .isLessThanOrEqualTo(ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);
    assertPrefixProgMatchesUnconstrained(nearCap, "\\p{L}{1,126}\\s*\\p{N}{1,126}\\s*");

    // The prefix fits exactly once the two unused unanchored scan instructions are accounted for.
    String atCapPrefix = "\\p{L}{1,127}\\s*\\p{N}{1,127}\\s*";
    Pattern atCap = Pattern.compile(atCapPrefix + "=");
    assertThat(atCap.reverseInnerSearch()).isNotNull();
    assertThat(atCap.reverseInnerSearch().mode()).isEqualTo(Mode.DFA);
    assertPrefixProgMatchesUnconstrained(atCap, atCapPrefix);
    Prog atCapGraph =
        Compiler.compileSimplifiedReversePrefix(
            simplified(atCapPrefix), ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);
    assertThat(atCapGraph.size()).isEqualTo(ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE + 2);
    assertThat(atCapGraph.hasTextAnchor()).isFalse();
    String text = "a".repeat(1024) + "1=";
    Matcher atCapMatcher = atCap.matcher(text);
    assertThat(atCapMatcher.find()).isTrue();
    assertThat(atCapMatcher.start()).isEqualTo(1024 - 127);
    assertThat(atCapMatcher.end()).isEqualTo(text.length());
    assertThat(atCap.matcher("a".repeat(1024) + "1a=").find()).isFalse();

    String graphOverPrefix = "\\p{L}{1,127}\\s*\\p{N}{1,128}\\s*";
    assertThat(
            Compiler.compileSimplifiedReversePrefix(
                simplified(graphOverPrefix), ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE))
        .isNull();
    assertRejection(graphOverPrefix + "=", Rejection.PREFIX_SIZE);

    // Raw compiled graph fits under the cap, but flattening expands past MAX_PREFIX_PROGRAM_SIZE:
    // proves the post-flatten size check remains enforced.
    Prog flattenOver =
        Compiler.compileSimplifiedReversePrefix(
            simplified("(?:(a?)*){70}"), ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);
    assertThat(flattenOver).isNotNull();
    assertThat(flattenOver.flattenedCopy().size())
        .isGreaterThan(ReverseInnerSearch.MAX_PREFIX_PROGRAM_SIZE);
    assertRejection("(?:(a?)*){70}y", Rejection.PREFIX_SIZE);

    // Oversized nullable prefix stops at the compile cap as PREFIX_SIZE and still matches properly.
    assertRejection("(?:(a?)*){100}y", Rejection.PREFIX_SIZE);
    Pattern largeNullable = Pattern.compile("(?:(a?)*){100}y");
    Matcher matcher = largeNullable.matcher("x".repeat(300) + "aaay");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(300);
    assertThat(matcher.end()).isEqualTo(304);
    assertThat(matcher.group(1)).isEqualTo("");
  }

  @Test
  void acceptedDfaModePinPrefixesCompileIdenticallyWithoutReSimplifying() {
    int[] checked = {0};
    modePinRows()
        .filter(args ->
            args.get()[4] == null
                && (Objects.equals(args.get()[3], "DFA")
                    || Objects.equals(args.get()[3], "DFA(assert)")))
        .map(args -> (String) args.get()[0])
        .forEach(regex -> {
          Pattern pattern = Pattern.compile(regex);
          ReverseInnerSearch search = pattern.reverseInnerSearch();
          assertThat(search).as(regex).isNotNull();
          assertThat(search.mode()).as(regex).isEqualTo(Mode.DFA);
          // Re-verify the flattened reverse program matches a freshly prepared prefix compile.
          List<Regexp> elements = ReverseInnerSearch.flatten(simplified(regex));
          int pivotIndex = findLiteralRunStart(elements, search.literal());
          assertThat(pivotIndex).as("pivot index for %s", regex).isPositive();
          List<Regexp> prefix = elements.subList(0, pivotIndex);
          Regexp prefixAst =
              prefix.size() == 1
                  ? prefix.getFirst()
                  : Regexp.concat(prefix, prefix.getFirst().flags);
          Prog expected =
              Compiler.compileForDfa(Compiler.prepare(prefixAst), true, false).flattenedCopy();
          assertThat(search.reversePrefixProg().dump()).as(regex).isEqualTo(expected.dump());
          checked[0]++;
        });
    assertThat(checked[0]).isGreaterThanOrEqualTo(7);

    // Preserved nullable finite REPEAT with a capture group compiles identically without
    // re-running Simplifier.simplify and finds exact bounds.
    String repeatRegex = "([a-z]?){1,4}\\s*=";
    assertThat(containsOp(simplified(repeatRegex), RegexpOp.REPEAT)).isTrue();
    Pattern repeatPattern = Pattern.compile(repeatRegex);
    ReverseInnerSearch repeatSearch = repeatPattern.reverseInnerSearch();
    assertThat(repeatSearch).isNotNull();
    assertThat(repeatSearch.mode()).isEqualTo(Mode.DFA);
    assertPrefixProgMatchesUnconstrained(repeatPattern, "([a-z]?){1,4}\\s*");
    Matcher repeatMatcher = repeatPattern.matcher("1234".repeat(100) + "ab =");
    assertThat(repeatMatcher.find()).isTrue();
    assertThat(repeatMatcher.start()).isEqualTo(400);
    assertThat(repeatMatcher.end()).isEqualTo(404);
    assertThat(repeatMatcher.group(1)).isEqualTo("");
  }

  private static int findLiteralRunStart(List<Regexp> elements, String literal) {
    for (int i = 1; i < elements.size(); i++) {
      StringBuilder run = new StringBuilder();
      for (int j = i; j < elements.size(); j++) {
        Regexp elem = elements.get(j);
        if (elem.op == RegexpOp.LITERAL && (elem.flags & ParseFlags.FOLD_CASE) == 0) {
          run.appendCodePoint(elem.rune);
        } else if (elem.op == RegexpOp.LITERAL_STRING && (elem.flags & ParseFlags.FOLD_CASE) == 0) {
          for (int rune : elem.runes) {
            run.appendCodePoint(rune);
          }
        } else {
          break;
        }
        if (run.length() >= literal.length()) {
          break;
        }
      }
      if (run.toString().equals(literal)) {
        return i;
      }
    }
    return -1;
  }

  private static void assertPrefixProgMatchesUnconstrained(Pattern pattern, String prefixRegex) {
    Prog expected =
        Compiler.compileForDfa(
                Compiler.prepare(Parser.parse(prefixRegex, ParseFlags.LIKE_PERL)), true, false)
            .flattenedCopy();
    assertThat(pattern.reverseInnerSearch().reversePrefixProg().dump()).isEqualTo(expected.dump());
  }

  @Test
  void dfaSetupIsBuiltOnFirstUse() {
    ReverseInnerSearch search = Pattern.compile("\\w+\\s*=").reverseInnerSearch();

    assertThat(search.mode()).isEqualTo(Mode.DFA);
    assertThat(search.reversePrefixProg()).isNotNull();
    assertThat(search.reversePrefixSetupBuilt()).isFalse();
    Dfa.Setup setup = search.reversePrefixSetup();
    assertThat(setup).isNotNull();
    assertThat(search.reversePrefixSetupBuilt()).isTrue();
    assertThat(search.reversePrefixSetup()).isSameAs(setup);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource
  void initialState(String regex, InitialState initialState) {
    assertThat(Pattern.compile(regex).reverseInnerSearch().initialState()).isEqualTo(initialState);
  }

  static Stream<Arguments> initialState() {
    return Stream.of(
        // Common one-unit pivots start neutral.
        Arguments.of("\\w+\\s*=", InitialState.NEUTRAL),
        Arguments.of("\\w+\\s*:\\s*\\d+", InitialState.NEUTRAL),
        Arguments.of("(?:\\d{1,3}\\.){3}\\d{1,3}", InitialState.NEUTRAL),
        // Rare one-unit pivots, longer literals and non-ASCII pivots prefer reverse-inner.
        Arguments.of("[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+", InitialState.PREFER_RI),
        Arguments.of("[a-z]+\\d*@x\\w+", InitialState.PREFER_RI),
        Arguments.of("\\w+\\s*\u00e9", InitialState.PREFER_RI),
        Arguments.of("(?i)[a-z]+\\d*\\x{212A}x", InitialState.PREFER_RI),
        Arguments.of("[^\\x{1F600}\\s]{1,64}\\x{1F600}(?:[^;\\n]*;|\\w)", InitialState.PREFER_RI));
  }

  @Test
  void minInputUnits() {
    ReverseInnerSearch search = Pattern.compile("\\w+\\s*=").reverseInnerSearch();

    assertThat(ReverseInnerSearch.RI_MIN_INPUT).isEqualTo(256);
    assertThat(search.minInputUnits()).isEqualTo(ReverseInnerSearch.RI_MIN_INPUT);
    ReverseInnerSearch adjusted = search.withMinInputUnits(0);
    assertThat(adjusted.minInputUnits()).isZero();
    assertThat(adjusted.literal()).isEqualTo(search.literal());
    assertThat(adjusted.reversePrefixProg()).isSameAs(search.reversePrefixProg());
    assertThat(
            Pattern.compileWithReverseInnerMinInput("\\w+\\s*=", 0, 7)
                .reverseInnerSearch()
                .minInputUnits())
        .isEqualTo(7);
  }

  @Test
  void compileAgreesWithAnalysis() {
    Set<Rejection> seen = EnumSet.noneOf(Rejection.class);
    Stream.of(modePinRows(), leftmostFirstCounterexamples())
        .flatMap(rows -> rows)
        .map(arguments -> (String) arguments.get()[0])
        .forEach(regex -> {
          Pattern pattern = Pattern.compile(regex);
          Regexp simplified = simplified(regex);
          // Every pattern-level gate passes for these rows.
          Analysis analysis = ReverseInnerSearch.analyze(simplified, pattern.startPlan(), null);
          ReverseInnerSearch compiled =
              ReverseInnerSearch.compile(
                  simplified, pattern.startPlan(), null, ReverseInnerSearch.RI_MIN_INPUT);
          assertThat(analysis.rejection())
              .as(regex)
              .isEqualTo(pattern.reverseInnerAnalysis().rejection());
          assertThat(compiled != null).as(regex).isEqualTo(analysis.rejection() == null);
          if (analysis.rejection() != null) {
            seen.add(analysis.rejection());
          }
        });
    assertThat(seen)
        .contains(
            Rejection.C1,
            Rejection.INNER_LITERAL_PLAN,
            Rejection.START_PLAN,
            Rejection.NO_PIVOT,
            Rejection.LINE_ANCHOR_PLAN);
  }

  private static Arguments row(
      String regex, String startPlan, String literal, String mode, String rejection) {
    return Arguments.of(regex, startPlan, literal, mode, rejection);
  }

  private static void assertRejection(String regex, Rejection rejection) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.reverseInnerAnalysis().rejection()).as(regex).isEqualTo(rejection);
    assertThat(pattern.reverseInnerSearch()).as(regex).isNull();
  }

  private static String mode(Analysis analysis) {
    if (analysis.mode() == null || analysis.literal() == null) {
      return null;
    }
    if (analysis.mode() == Mode.WALK) {
      int max = analysis.walkMax();
      return "WALK{"
          + analysis.walkMin()
          + ","
          + (max == Integer.MAX_VALUE ? "inf" : String.valueOf(max))
          + "}";
    }
    return analysis.prefixAssertion() ? "DFA(assert)" : "DFA";
  }

  private static Regexp simplified(String regex) {
    return Compiler.prepare(Parser.parse(regex, Pattern.toParseFlags(0))).simplifiedSource();
  }

  private static boolean containsOp(Regexp re, RegexpOp op) {
    if (re.op == op) {
      return true;
    }
    if (re.subs != null) {
      for (Regexp sub : re.subs) {
        if (containsOp(sub, op)) {
          return true;
        }
      }
    }
    return false;
  }
}

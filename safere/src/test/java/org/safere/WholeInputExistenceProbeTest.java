// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for the general {@code (?s).*R.*} whole-input existence probe, inner start-accelerator
 * factoring, reject-prefilter subsumption, and reverse capture narrowing.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck(
    "exercises package-private Pattern internals, EnginePathOptions, and diagnostics")
class WholeInputExistenceProbeTest {

  private static final EnginePathOptions NFA_ONLY =
      EnginePathOptions.builder().dfa(false).reverseDfa(false).startAcceleration(false).build();

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void wholeInputShapeDetectionMatchesOnlyExpectedForms() {
    Pattern greedy = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    assertThat(greedy.wholeInputOnMatch()).isTrue();
    assertThat(greedy.wholeInputGreedyLeading()).isTrue();
    assertThat(greedy.existenceStringAccelerator())
        .isInstanceOf(StringStartAccelerator.CaseInsensitiveLiteral.class);
    assertThat(greedy.existenceUtf8Accelerator())
        .isInstanceOf(Utf8StartAccelerator.CaseInsensitiveLiteral.class);
    assertThat(greedy.existenceReject(false)).isNull();
    assertThat(greedy.existenceReject(true)).isNull();

    Pattern lazyLeading = Pattern.compile("(?s).*?(foo|for).*");
    assertThat(lazyLeading.wholeInputOnMatch()).isTrue();
    assertThat(lazyLeading.wholeInputGreedyLeading()).isFalse();

    assertThat(Pattern.compile("(?s)(?:.*)abc(?:.*)").wholeInputGreedyLeading()).isTrue();
    assertThat(Pattern.compile("(?s).*foo.*?").wholeInputOnMatch()).isFalse();
    assertThat(Pattern.compile(".*foo.*").wholeInputOnMatch()).isFalse();
    assertThat(Pattern.compile("(?s)(.*)foo(.*)").wholeInputOnMatch()).isFalse();
    assertThat(Pattern.compile("(?s).+foo.*").wholeInputOnMatch()).isFalse();
    assertThat(Pattern.compile("(?s).*foo|bar").wholeInputOnMatch()).isFalse();

    // Wide leading expansions on inner R are not attached to forwardExistenceDfa().
    Pattern wideInner = Pattern.compile("(?s).*[^z]+foo\\b.*");
    assertThat(wideInner.wholeInputOnMatch()).isTrue();
    assertThat(wideInner.existenceStringAccelerator()).isNull();
    assertThat(wideInner.existenceUtf8Accelerator()).isNull();
  }

  @Test
  void compositeRejectKeepsUncoveredRequiredFilters() {
    Pattern pattern = Pattern.compile("(?s).*foo.*bar.*");
    assertThat(pattern.wholeInputOnMatch()).isTrue();
    assertThat(pattern.existenceStringAccelerator())
        .isInstanceOf(StringStartAccelerator.Literal.class);
    RejectPrefilter remaining = pattern.existenceReject(false);
    assertThat(remaining).isSameAs(pattern.findPlan().stringReject());
    assertThat(pattern.matcher("foo" + "x".repeat(2_000)).find()).isFalse();
    assertThat(pattern.matcher("foo" + "x".repeat(2_000) + "bar").find()).isTrue();

    RejectPrefilter synthetic =
        new RejectPrefilter.Composite(
            new RejectPrefilter[] {
              RejectPrefilter.Literal.create("foo"), RejectPrefilter.Literal.create("bar")
            });
    RejectPrefilter filtered = RejectPrefilter.withoutCoveredByLiteral(synthetic, "foo", false);
    assertThat(filtered).isInstanceOf(RejectPrefilter.Literal.class);
    assertThat(((RejectPrefilter.Literal) filtered).literal()).isEqualTo("bar");

    Pattern singleLiteral = Pattern.compile("(?s).*\\berror\\b.*");
    assertThat(singleLiteral.existenceStringAccelerator())
        .isInstanceOf(StringStartAccelerator.Literal.class);
    assertThat(singleLiteral.existenceReject(false)).isNull();
    assertThat(singleLiteral.existenceReject(true)).isNull();
  }

  @Test
  void languageFactoringDoesNotConflateUnicodeCaseModes() {
    Regexp mixed = Parser.parse("(?iu:foo)|(?i:for)", Pattern.toParseFlags(0));
    Regexp factored = MultiAnchorCompiler.factorAlternationsForLanguage(mixed);
    assertThat(factored.op).isEqualTo(RegexpOp.ALTERNATE);

    Pattern pattern = Pattern.compile("(?s).*(?:(?iu:kelvin)|(?i:kettle)).*");
    assertThat(pattern.matcher("x".repeat(1_500) + "\u212aelvin").find()).isTrue();
    assertThat(pattern.matcher("x".repeat(1_500) + "\u212aettle").find()).isFalse();
    assertThat(pattern.matcher("x".repeat(1_500) + "KETTLE").find()).isTrue();
  }

  @Test
  void matchesNfaAndJdkAcrossPatternsOffsetsAndRepresentations() {
    List<String> patterns =
        List.of(
            "(?is).*\\b(you|your)\\b.*",
            "(?s).*?(a|ab).*",
            "(?s).*(a|ab).*",
            "(?s).*(a|ba).*",
            "(?s)(.*)foo(.*)",
            "(?s)(?:.*)(a)(?:.*)",
            "(?s).*\\A(foo).*",
            "(?s).*(?m)^(foo|for).*",
            "(?s).*(foo)\\z.*",
            "(?s).*(a|).*",
            "(?s).*(a*).*",
            "(?s).*\\b(foo|bar)\\b.*",
            "(?s).*foo.*bar.*",
            "(?s).*(?:\\w+)=(?:\\d+).*");
    String pad1500 = "x ".repeat(750);
    List<String> inputs =
        List.of(
            "",
            "you",
            "young",
            "x you ",
            "ab",
            "ba",
            "foo",
            "afoo",
            "xxx\nfoo\nyyy",
            "xxx\nfor\nyyy",
            "you " + pad1500,
            pad1500 + "YOUR tail",
            pad1500 + "you" + "z".repeat(64),
            pad1500 + "you" + "z".repeat(72),
            pad1500 + "you" + "z".repeat(80),
            pad1500 + "you" + "z".repeat(128),
            pad1500 + "you" + "z".repeat(256),
            pad1500 + "you" + "z".repeat(1_024),
            pad1500 + "young" + pad1500,
            pad1500 + "ab",
            pad1500 + "ba",
            "a" + pad1500 + "b" + pad1500 + "a",
            "foo" + pad1500 + "bar",
            "foo" + pad1500 + "baz",
            "é😀 " + pad1500 + "é😀 YOUR",
            pad1500 + "key=42 tail",
            "y".repeat(2_000));
    for (String regex : patterns) {
      Pattern safere = Pattern.compile(regex);
      Pattern nfa = Pattern.compile(regex, 0, NFA_ONLY);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : inputs) {
        assertParity(regex, safere, nfa, jdk, input);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3, 63, 64, 65, 500, 1_500})
  void explicitFindStartAndRegionsMatchJdk(int offset) {
    String regex = "(?is).*\\b(you|your)\\b.*";
    Pattern safere = Pattern.compile(regex);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    String input = "ayou " + "x".repeat(1_600) + " YOUR tail";
    int bounded = Math.min(offset, input.length());

    Matcher sm = safere.matcher(input);
    java.util.regex.Matcher jm = jdk.matcher(input);
    boolean found = sm.find(bounded);
    assertThat(found).isEqualTo(jm.find(bounded));
    if (found) {
      for (int g = 0; g <= jm.groupCount(); g++) {
        assertThat(sm.start(g)).as("offset=%d group %d start", bounded, g).isEqualTo(jm.start(g));
        assertThat(sm.end(g)).as("offset=%d group %d end", bounded, g).isEqualTo(jm.end(g));
      }
    }

    int regionEnd = Math.min(input.length(), bounded + 1_200);
    for (boolean transparent : new boolean[] {false, true}) {
      for (boolean anchoring : new boolean[] {true, false}) {
        Matcher rs =
            safere
                .matcher(input)
                .region(bounded, regionEnd)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
        java.util.regex.Matcher rj =
            jdk.matcher(input)
                .region(bounded, regionEnd)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
        boolean sFound = rs.find();
        boolean jFound = rj.find();
        assertThat(sFound)
            .as("offset=%d transparent=%s anchoring=%s", bounded, transparent, anchoring)
            .isEqualTo(jFound);
        if (jFound) {
          assertThat(rs.start()).isEqualTo(rj.start());
          assertThat(rs.end()).isEqualTo(rj.end());
          assertThat(rs.group(1)).isEqualTo(rj.group(1));
        }
      }
    }
  }

  @Test
  void surrogatePairAndFindFromMidSurrogateMatchNfa() {
    Pattern safere = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    Pattern nfa = Pattern.compile("(?is).*\\b(you|your)\\b.*", 0, NFA_ONLY);
    String input = "\uD83D\uDE00" + "x".repeat(1_500) + " \uD83D\uDE00you";
    Matcher sm = safere.matcher(input);
    Matcher nm = nfa.matcher(input);
    assertThat(sm.find(1)).isEqualTo(nm.find(1));
    assertThat(sm.start()).isEqualTo(nm.start());
    assertThat(sm.end()).isEqualTo(nm.end());
    assertThat(sm.group(1)).isEqualTo(nm.group(1));
  }

  @Test
  void opaqueRegionRespectsRegionBoundariesWhenMatchLiesOutside() {
    Pattern safere = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    String input = "you " + "x".repeat(1_500) + " you";
    Matcher m = safere.matcher(input).region(10, 1_400);
    assertThat(m.find()).isFalse();
    Matcher mHit = safere.matcher(input).region(0, 1_400);
    assertThat(mHit.find()).isTrue();
    assertThat(mHit.start()).isZero();
    assertThat(mHit.end()).isEqualTo(1_400);
    assertThat(mHit.group(1)).isEqualTo("you");
  }

  @Test
  void enginePathOptionTogglesPreserveResults() {
    String regex = "(?is).*\\b(you|your)\\b.*";
    String hit = "x".repeat(2_000) + " YOUR tail";
    String miss = "x".repeat(2_000);
    List<EnginePathOptions> configs =
        List.of(
            EnginePathOptions.allEnabled(),
            EnginePathOptions.builder().dfa(false).build(),
            EnginePathOptions.builder().reverseDfa(false).build(),
            EnginePathOptions.builder().startAcceleration(false).build(),
            EnginePathOptions.builder().reverseDfa(false).startAcceleration(false).build(),
            EnginePathOptions.builder().charClassMatchFastPaths(false).build());
    for (EnginePathOptions options : configs) {
      Pattern p = Pattern.compile(regex, 0, options);
      Matcher mh = p.matcher(hit);
      assertThat(mh.find()).isTrue();
      assertThat(mh.start()).isZero();
      assertThat(mh.end()).isEqualTo(hit.length());
      assertThat(mh.group(1)).isEqualTo("YOUR");
      assertThat(p.matcher(miss).find()).isFalse();
      assertThat(p.asPredicate().test(hit)).isTrue();
      assertThat(p.asPredicate().test(miss)).isFalse();
      assertThat(p.find(Utf8Input.trusted(hit.getBytes(UTF_8)))).isTrue();
      assertThat(p.find(Utf8Input.trusted(miss.getBytes(UTF_8)))).isFalse();
    }
  }

  @Test
  void serializationRoundTripRestoresWholeInputMetadata() throws Exception {
    Pattern original = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
      oos.writeObject(original);
    }
    Pattern restored;
    try (ObjectInputStream ois =
        new ObjectInputStream(new ByteArrayInputStream(out.toByteArray()))) {
      restored = (Pattern) ois.readObject();
    }
    assertThat(restored.wholeInputOnMatch()).isTrue();
    assertThat(restored.wholeInputGreedyLeading()).isTrue();
    assertThat(restored.existenceStringAccelerator()).isNotNull();
    assertThat(restored.existenceUtf8Accelerator()).isNotNull();
    assertThat(restored.matcher("x".repeat(2_000) + " you").find()).isTrue();
  }

  @Test
  void diagnosticsMatchBetweenPatternFindAndUtf8MatcherFind() {
    Pattern pattern = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    List<String> inputs =
        List.of(
            "x".repeat(2_000) + " YOUR tail",
            "you " + "x".repeat(2_000),
            "x".repeat(2_000) + " young",
            "x".repeat(2_000));
    for (String input : inputs) {
      Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
      OperationDiagnostics patEvent = recordSingle(() -> pattern.find(utf8));
      OperationDiagnostics matcherEvent = recordSingle(() -> pattern.matcher(utf8).find());
      assertThat(patEvent.outcome()).isEqualTo(matcherEvent.outcome());
      assertThat(patEvent.boundaryStrategy()).isEqualTo(matcherEvent.boundaryStrategy());
      assertThat(patEvent.forwardDfaSearchCount()).isEqualTo(matcherEvent.forwardDfaSearchCount());
      assertThat(patEvent.reverseDfaSearchCount()).isEqualTo(matcherEvent.reverseDfaSearchCount());
    }
  }

  @Test
  void diagnosticsMatchBetweenEnabledAndDisabledPatternFind() {
    Pattern pattern = Pattern.compile("(?is).*\\b(you|your)\\b.*");
    for (String input :
        List.of("x".repeat(2_000) + " YOUR tail", "you " + "x".repeat(2_000), "x".repeat(2_000))) {
      Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
      boolean withoutDiag = pattern.find(utf8);
      OperationDiagnostics event = recordSingle(() -> pattern.find(utf8));
      assertThat(event.outcome() == MatchOutcome.MATCH).isEqualTo(withoutDiag);
    }
  }

  private static OperationDiagnostics recordSingle(Runnable action) {
    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });
    try {
      action.run();
    } finally {
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }
    assertThat(events).hasSize(1);
    return events.getFirst();
  }

  private static void assertParity(
      String regex, Pattern safere, Pattern nfa, java.util.regex.Pattern jdk, String input) {
    Matcher sm = safere.matcher(input);
    Matcher nm = nfa.matcher(input);
    java.util.regex.Matcher jm = jdk.matcher(input);
    boolean firstExpected = jm.find();
    boolean firstNfa = nm.find();
    assertThat(firstNfa).as("%s NFA vs JDK", regex).isEqualTo(firstExpected);
    assertThat(safere.asPredicate().test(input))
        .as("%s asPredicate", regex)
        .isEqualTo(firstExpected);
    Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
    assertThat(safere.find(utf8)).as("%s Pattern.find(Utf8Input)", regex).isEqualTo(firstExpected);

    boolean firstActual = sm.find();
    assertThat(firstActual).as("%s String find", regex).isEqualTo(firstExpected);
    int steps = 0;
    while (firstExpected) {
      for (int g = 0; g <= jm.groupCount(); g++) {
        assertThat(sm.start(g))
            .as("%s step %d group %d start", regex, steps, g)
            .isEqualTo(jm.start(g));
        assertThat(sm.end(g)).as("%s step %d group %d end", regex, steps, g).isEqualTo(jm.end(g));
      }
      firstExpected = jm.find();
      firstActual = sm.find();
      assertThat(firstActual)
          .as("%s String next find step %d", regex, ++steps)
          .isEqualTo(firstExpected);
    }

    Utf8Matcher um = safere.matcher(utf8);
    Utf8Matcher un = nfa.matcher(utf8);
    while (true) {
      boolean uActual = um.find();
      boolean uExpected = un.find();
      assertThat(uActual).as("%s UTF-8 find", regex).isEqualTo(uExpected);
      if (!uExpected) {
        break;
      }
      assertThat(um.start()).isEqualTo(un.start());
      assertThat(um.end()).isEqualTo(un.end());
      for (int g = 1; g <= safere.matcher("").groupCount(); g++) {
        assertThat(um.start(g)).isEqualTo(un.start(g));
        assertThat(um.end(g)).isEqualTo(un.end(g));
      }
    }
  }
}

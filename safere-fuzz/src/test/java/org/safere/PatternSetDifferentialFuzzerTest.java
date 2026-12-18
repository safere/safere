// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.safere.PatternSet.Anchor;
import org.safere.PatternSetDifferentialFuzzer.Case;
import org.safere.PatternSetDifferentialFuzzer.Stats;

/** Deterministic regression sweeps for {@link PatternSetDifferentialFuzzer}. */
final class PatternSetDifferentialFuzzerTest {

  @Test
  void grammarSweepExercisesDfaOnMostGeneratedCases() {
    PatternSetGrammar.Source source = PatternSetGrammar.from(new Random(0x5E7_1309L));
    int dfaCases = 0;
    int utf8DfaHits = 0;
    for (int i = 0; i < 250; i++) {
      Case c = PatternSetGrammar.consumeCase(source);
      Stats stats = PatternSetDifferentialFuzzer.check(c);
      if (stats.exercisedDfa()) {
        dfaCases++;
      }
      if (i % 2 == 0) {
        utf8DfaHits +=
            PatternSetDifferentialFuzzer.checkUtf8(c, PatternSetGrammar.consumeByteInputs(source));
      }
    }
    assertThat(dfaCases).as("cases exercising PatternSet DFA out of 250").isGreaterThan(150);
    assertThat(utf8DfaHits).as("byte inputs handled by UTF-8 Dfa.doSearchMany").isGreaterThan(50);
  }

  @Test
  void zeroWidthExhaustiveSliceMatchesPerMemberOracle() {
    List<String> shapes =
        List.of(
            "^", "$", "\\A", "\\z", "\\Z", "\\b", "\\B", "\\b{g}", "(?:)", "^?", "$*", "\\b+",
            "\\b{g}*", "(?m)^", "(?m)$", "(?d)$", "(?:^|$)", "a*", "(?:a|)", "\\b\\B", "(?U)\\b");
    int[] flagSets = {
      0,
      Pattern.MULTILINE,
      Pattern.UNIX_LINES,
      Pattern.MULTILINE | Pattern.UNIX_LINES,
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE,
      Pattern.UNICODE_CHARACTER_CLASS
    };
    // Populate breadth-first so lengths 0, 1, 2, and 3 are all enumerated cleanly (1 + 7 + 49 +
    // 343 = 400 inputs).
    String[] alphabet = {"a", "\r", "\n", "é", "\u0301", "_", "\uD83D"};
    List<String> inputs = new ArrayList<>(400);
    inputs.add("");
    for (String a : alphabet) {
      inputs.add(a);
    }
    for (String a : alphabet) {
      for (String b : alphabet) {
        inputs.add(a + b);
      }
    }
    for (String a : alphabet) {
      for (String b : alphabet) {
        for (String c : alphabet) {
          inputs.add(a + b + c);
        }
      }
    }
    // 21 shapes * 3 wrappers * 6 flags * 3 anchors = 1,134 patterns; grouped 9 per set across all
    // 400 inputs gives 453,600 membership checks.
    List<String> allPatterns = new ArrayList<>();
    for (String shape : shapes) {
      allPatterns.add(shape);
      allPatterns.add("a" + shape);
      allPatterns.add(shape + "a");
    }
    int checks = 0;
    for (int flags : flagSets) {
      for (Anchor anchor : Anchor.values()) {
        for (int start = 0; start < allPatterns.size(); start += 9) {
          List<String> batch = allPatterns.subList(start, Math.min(allPatterns.size(), start + 9));
          PatternSet.Builder builder = new PatternSet.Builder(anchor);
          List<Pattern> oracle = new ArrayList<>(batch.size());
          for (String p : batch) {
            builder.add(p, flags);
            oracle.add(Pattern.compile(p, flags));
          }
          PatternSet set = builder.compile();
          for (String input : inputs) {
            List<Integer> expected = new ArrayList<>();
            for (int m = 0; m < oracle.size(); m++) {
              Matcher matcher = oracle.get(m).matcher(input);
              boolean matched =
                  switch (anchor) {
                    case UNANCHORED -> matcher.find();
                    case ANCHOR_START -> matcher.lookingAt();
                    case ANCHOR_BOTH -> matcher.matches();
                  };
              if (matched) {
                expected.add(m);
              }
            }
            assertThat(set.match(input))
                .as("anchor=%s flags=0x%x batch=%s input=%s", anchor, flags, batch, input)
                .isEqualTo(expected);
            checks += batch.size();
          }
        }
      }
    }
    assertThat(checks).isEqualTo(453_600);
  }

  @Test
  void graphemeBoundaryFamiliesAgreeAcrossAnchorsAndBudgets() {
    List<String> members =
        List.of(
            "\\b{g}",
            "a\\b{g}",
            "\\b{g}a",
            "e\\b{g}",
            "\\b{g}\\u0301",
            "\\r\\b{g}\\n",
            "\\r\\n\\b{g}",
            "\\b{g}🇺",
            "🇺🇸\\b{g}",
            "\\uD83D\\b{g}",
            "\\b{g}\\uDE00",
            "\\u1100\\b{g}\\u1161",
            "\\u0915\\u094D\\b{g}\\u0937",
            "👩\\u200D\\b{g}💻",
            "\\b{g}.\\b{g}",
            "(?:\\b{g})+a");
    List<Integer> flags = members.stream().map(ignored -> 0).toList();
    List<String> inputs =
        List.of(
            "",
            "a",
            "e\u0301",
            "e\u0301a",
            "\r\n",
            "a\r\nb",
            "\r\r\n",
            "🇺🇸",
            "🇺🇸🇺",
            "🇺🇺🇺🇺",
            "\u1100\u1161",
            "\u1100\u1161\u11A8",
            "\u0915\u094D\u0937",
            "👩\u200D💻",
            "👩\u200D👩\u200D👧\u200D👦",
            "a\uFE0F",
            "\uD83D",
            "\uDE00",
            "\uD83D\uDE00",
            "\uDE00\uD83D",
            "a\uD83Db");
    for (Anchor anchor : Anchor.values()) {
      for (int budget : new int[] {PatternSet.DEFAULT_MAX_DFA_STATES, 1, 7, 23}) {
        PatternSetDifferentialFuzzer.check(new Case(anchor, members, flags, inputs, budget));
      }
    }
  }

  @Test
  void stalePostFreezeAnchorBitIsHarmless() {
    PatternSet.Builder startBuilder = new PatternSet.Builder(Anchor.ANCHOR_START);
    startBuilder.add("foo");
    PatternSet startSet = startBuilder.compile();
    assertThat(startSet.prog().anchorStart()).isTrue();
    // PatternSet sets anchorStart/anchorEnd after Prog.freeze(); flip this to isTrue() if
    // Prog.setAnchorStart/setAnchorEnd refreshes hasTextAnchor post-freeze.
    assertThat(startSet.prog().hasTextAnchor()).isFalse();
    assertThat(startSet.match("foobar")).containsExactly(0);
    assertThat(startSet.match("xfoo")).isEmpty();

    PatternSet.Builder bothBuilder = new PatternSet.Builder(Anchor.ANCHOR_BOTH);
    bothBuilder.add("foo");
    PatternSet bothSet = bothBuilder.compile();
    assertThat(bothSet.prog().anchorStart()).isTrue();
    assertThat(bothSet.prog().anchorEnd()).isTrue();
    assertThat(bothSet.prog().hasTextAnchor()).isFalse();
    assertThat(bothSet.match("foo")).containsExactly(0);
    assertThat(bothSet.match("foobar")).isEmpty();
    assertThat(bothSet.match("xfoo")).isEmpty();
  }

  @Test
  void diagnosticMessageContainsReplaySnippet() {
    Case c =
        new Case(
            Anchor.ANCHOR_BOTH, List.of("(?m)a$", "a\\b{g}"), List.of(0, 2), List.of("a\r\n"), 17);
    String message =
        PatternSetDifferentialFuzzer.formatMismatch(
            "MEDIUM_BUDGET", "DFA(bailed=false)", c, "a\r\n", List.of(0, 1), List.of(1));
    assertThat(message)
        .contains("MEDIUM_BUDGET")
        .contains("ANCHOR_BOTH")
        .contains("utf16=[0061 000d 000a]")
        .contains("missing=[0] extra=[]")
        .contains("PatternSetDifferentialFuzzer.check(PatternSet.Anchor.ANCHOR_BOTH");
  }
}

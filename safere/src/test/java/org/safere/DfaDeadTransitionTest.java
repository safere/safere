// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Cached transitions to the dead state are tagged in the flat transition table, and every reader of
 * the table (forward fast loops, cached reverse scans and the multi-pattern loop) leaves the search
 * with the same result as an uncached step to the dead state.
 */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class DfaDeadTransitionTest {

  private static final int FLAGS = Pattern.toParseFlags(0);

  @Test
  void deadTransitionsAreTaggedAndResultsMatchUncachedSearch() {
    Random random = new Random(0xDEAD_7A6L);
    List<String> texts = new ArrayList<>();
    texts.add("12 34 5 678 9x foo@bar baz@qux 1a2b3c ");
    texts.add("a@b c@d e@f " + "12 ".repeat(50) + "end");
    texts.add(("x" + " ".repeat(40) + "y 12 ").repeat(5) + "x 1");
    for (int i = 0; i < 20; i++) {
      texts.add(randomText(random, "1a@ .x_-", 60));
    }
    // x[^y]*y builds a state accelerator, which switches the forward search to the fast loop that
    // also stops on accelerated states.
    for (String regex :
        List.of("\\d+", "\\w+", "[a-z]+@[a-z]+", "(?:ab)+c|\\d{2}", "x[^y]*y|\\d+")) {
      Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
      Dfa.Setup setup = Dfa.buildSetup(prog);
      boolean sawDeadTag = false;
      // A small state budget forces resets, which must also clear every tagged entry.
      for (int maxStates : new int[] {8, 10_000}) {
        Dfa cached = new Dfa(prog, maxStates, setup, false);
        for (String text : texts) {
          for (boolean utf8 : new boolean[] {false, true}) {
            InputScanner scanner = scanner(text, utf8);
            for (int from = 0; from <= scanner.length(); from++) {
              for (boolean anchored : new boolean[] {false, true}) {
                Dfa.SearchResult actual = cached.doSearch(scanner, from, anchored, false);
                DfaInvariants.check(cached);
                if (actual == null) {
                  continue;
                }
                Dfa fresh = new Dfa(prog, 10_000, setup, false);
                Dfa.SearchResult expected = fresh.doSearch(scanner, from, anchored, false);
                String where =
                    String.format(
                        "/%s/ maxStates=%s utf8=%s anchored=%s from=%s text=%s",
                        regex, maxStates, utf8, anchored, from, text);
                assertThat(actual).as(where).isEqualTo(expected);
                assertThat(cached.lastSearchStop()).as(where).isEqualTo(fresh.lastSearchStop());
              }
              sawDeadTag |= DfaInvariants.hasDeadTag(cached);
            }
          }
        }
      }
      assertThat(sawDeadTag).as("/%s/ cached a dead transition", regex).isTrue();
    }
  }

  @Test
  void reverseCachedMatchScanStopsOnDeadTransition() {
    // The reverse longest scan reaches an accepting state after "ba" and continues in the cached
    // match loop until 'x' kills the frontier through a cached dead transition.
    String text = "zx" + "ab".repeat(40) + "c";
    for (String regex : List.of("(?:ab)+c", "x?(?:ab)+c", "[ab]+c")) {
      Pattern pattern = Pattern.compile(regex);
      Dfa reverse = pattern.reverseDfa();
      assertThat(reverse).as("reverse DFA for /%s/", regex).isNotNull();
      java.util.regex.Matcher jdk = java.util.regex.Pattern.compile(regex).matcher(text);
      assertThat(jdk.find()).isTrue();
      for (boolean utf8 : new boolean[] {false, true}) {
        InputScanner scanner = scanner(text, utf8);
        for (int run = 0; run < 3; run++) {
          Dfa.SearchResult result =
              reverse.doSearchReverse(scanner, scanner.length(), 0, true, true);
          DfaInvariants.check(reverse);
          assertThat(result).isNotNull();
          assertThat(result.matched()).isTrue();
          assertThat(result.pos())
              .as("/%s/ run=%s utf8=%s", regex, run, utf8)
              .isEqualTo(jdk.start());
        }
      }
      assertThat(DfaInvariants.hasDeadTag(reverse))
          .as("/%s/ reverse cached a dead transition", regex)
          .isTrue();
    }
  }

  @Test
  void patternSetMatchesPerPatternFindWithDeadTransitions() {
    String[] patterns = {"\\d+", "[a-z]+", "\\d+@[a-z]+", "(?m)^\\d+$", "foo|bar"};
    PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    for (String p : patterns) {
      builder.add(p);
    }
    PatternSet set = builder.compile();
    Random random = new Random(0x5E7L);
    for (int i = 0; i < 500; i++) {
      String text = randomText(random, "19az@ \r\n.", 1 + random.nextInt(30));
      List<Integer> expected = new ArrayList<>();
      for (int p = 0; p < patterns.length; p++) {
        if (java.util.regex.Pattern.compile(patterns[p]).matcher(text).find()) {
          expected.add(p);
        }
      }
      // Repeated runs reuse the multi-pattern DFA's cached (and tagged) transitions.
      for (int run = 0; run < 2; run++) {
        assertThat(set.match(text)).as("text=%s", text).isEqualTo(expected);
      }
    }
  }

  @Test
  void anchoredPatternSetMissTakesCachedDeadTransition() {
    for (PatternSet.Anchor anchor :
        List.of(PatternSet.Anchor.ANCHOR_START, PatternSet.Anchor.ANCHOR_BOTH)) {
      PatternSet.Builder builder = new PatternSet.Builder(anchor);
      builder.add("ab");
      builder.add("ac");
      PatternSet set = builder.compile();
      assertThat(set.match("axzzz")).as("anchor=%s warm", anchor).isEmpty();
      Dfa dfa = set.cachedDfa();
      assertThat(dfa).as("anchor=%s", anchor).isNotNull();
      DfaInvariants.check(dfa);
      assertThat(DfaInvariants.hasDeadTag(dfa))
          .as("anchor=%s cached a dead transition on miss", anchor)
          .isTrue();
      // The second miss hits the cached DEAD_TAG entry directly; subsequent hits still match.
      for (int run = 0; run < 2; run++) {
        assertThat(set.match("axzzz")).as("anchor=%s run=%s", anchor, run).isEmpty();
        assertThat(set.match("ab")).as("anchor=%s run=%s", anchor, run).containsExactly(0);
        assertThat(set.match("ac")).as("anchor=%s run=%s", anchor, run).containsExactly(1);
        assertThat(set.match("abz"))
            .as("anchor=%s run=%s", anchor, run)
            .isEqualTo(anchor == PatternSet.Anchor.ANCHOR_START ? List.of(0) : List.of());
      }
      DfaInvariants.check(dfa);
    }

    // A cached dead transition after an earlier anchored match preserves the recorded match ID.
    PatternSet.Builder prefixBuilder = new PatternSet.Builder(PatternSet.Anchor.ANCHOR_START);
    prefixBuilder.add("a");
    prefixBuilder.add("ab");
    PatternSet prefixSet = prefixBuilder.compile();
    assertThat(prefixSet.match("axzzz")).containsExactly(0);
    Dfa prefixDfa = prefixSet.cachedDfa();
    assertThat(prefixDfa).isNotNull();
    assertThat(DfaInvariants.hasDeadTag(prefixDfa)).isTrue();
    assertThat(prefixSet.match("axzzz")).containsExactly(0);
    assertThat(prefixSet.match("ab")).containsExactly(0, 1);
    DfaInvariants.check(prefixDfa);
  }

  private static String randomText(Random random, String alphabet, int length) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
    }
    return sb.toString();
  }

  private static InputScanner scanner(String text, boolean utf8) {
    return utf8 ? new Utf8InputScanner(text.getBytes(UTF_8)) : new StringInputScanner(text);
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** WorkCounter proofs that a cached transition to the dead state ends a search in the fast loop. */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class DfaDeadTransitionWorkTest {

  private static final int FLAGS = Pattern.toParseFlags(0);

  @Test
  void deadTerminatedSearchesSkipTheGeneralLoop() {
    String digits = "12 34 567 8 ".repeat(1_000) + "z";
    String emails = "ab@cd ef@gh ".repeat(1_000) + "z";
    for (String regex : List.of("\\d+", "[a-z]+@[a-z]+", "(?m)\\d+$|\\d+ ")) {
      String text = regex.contains("@") ? emails : digits;
      Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
      Dfa dfa = new Dfa(prog, 10_000, Dfa.buildSetup(prog), false);
      for (boolean utf8 : new boolean[] {false, true}) {
        InputScanner scanner =
            utf8 ? new Utf8InputScanner(text.getBytes(UTF_8)) : new StringInputScanner(text);
        // Warm the cache so every dead transition is already tagged.
        findAll(dfa, scanner);
        int[] searches = new int[1];
        WorkCounter.DfaWork work =
            WorkCounter.countDfaWorkForTesting(() -> searches[0] = findAll(dfa, scanner));
        DfaInvariants.check(dfa);
        assertThat(searches[0]).isGreaterThan(1_000);
        assertThat(work.dfaUncachedSteps()).as("/%s/ utf8=%s", regex, utf8).isLessThanOrEqualTo(2);
        if (!utf8) {
          // Only the final search, which reaches the end of the input, may use the general loop.
          // (UTF-8 state-accelerator scans also count units, so only String isolates the loop.)
          assertThat(work.units()).as("/%s/", regex).isLessThanOrEqualTo(4);
        }
      }
    }
  }

  /** Runs forward first-match searches across the input and returns how many matched. */
  private static int findAll(Dfa dfa, InputScanner scanner) {
    int matches = 0;
    int from = 0;
    while (from <= scanner.length()) {
      Dfa.SearchResult r = dfa.doSearch(scanner, from, false, false);
      assertThat(r).isNotNull();
      if (!r.matched()) {
        break;
      }
      matches++;
      from = Math.max(r.pos(), from + 1);
    }
    return matches;
  }
}

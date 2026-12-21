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

/** Checks the cost of populating the forward transition cache on a first search. */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class DfaForwardCacheWorkTest {

  @Test
  void firstSearchUsesCachedRunsBetweenMisses() {
    String prefix = "12345 ".repeat(4096);
    for (String regex : List.of("\\b[a-z]{3,5}\\b", "(?m)[a-z]+[0-9]{3}$")) {
      Prog prog = Compiler.compile(Parser.parse(regex, Pattern.toParseFlags(0)));
      for (String suffix : List.of("", "abc", "abc123", "😀 abc", "abc123\r\n")) {
        String text = prefix + suffix;
        var expected = java.util.regex.Pattern.compile(regex).matcher(text);
        boolean matched = expected.find();
        for (boolean utf8 : new boolean[] {false, true}) {
          Dfa dfa = new Dfa(prog, 10_000, Dfa.buildSetup(prog), false);
          InputScanner scanner =
              utf8 ? new Utf8InputScanner(text.getBytes(UTF_8)) : new StringInputScanner(text);
          long steps =
              WorkCounter.countGeneralForwardDfaStepsForTesting(() -> {
                Dfa.SearchResult result = dfa.doSearch(scanner, 0, false, false);
                assertThat(result.matched()).isEqualTo(matched);
                if (matched) {
                  int end = expected.end();
                  assertThat(result.pos())
                      .isEqualTo(utf8 ? text.substring(0, end).getBytes(UTF_8).length : end);
                }
              });
          // Only the initial transitions, the varied suffix and the sentinel need slow steps.
          assertThat(steps).as("/%s/ utf8=%s", regex, utf8).isLessThan(64);
          DfaInvariants.check(dfa);
        }
      }
    }
  }
}

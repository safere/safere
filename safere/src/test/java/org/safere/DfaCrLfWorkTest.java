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

/** WorkCounter proofs that CR/LF lookahead exits fire only when an instruction reads them. */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class DfaCrLfWorkTest {

  private static final int FLAGS = Pattern.toParseFlags(0);

  @Test
  void crStaysInFastLoopWithoutBeginLine() {
    String crlfNoMatch = ("a".repeat(78) + "\r\n").repeat(1_000) + "z";
    String lfNoMatch = ("a".repeat(78) + "\n").repeat(1_000) + "z";
    String loneCrNoMatch = ("a".repeat(78) + "\r").repeat(1_000) + "z";

    // Programs without standard BEGIN_LINE (and with >3 start escapes or an EMPTY_WIDTH in the
    // start state so they step the DFA fast loop directly rather than skipping via a state
    // accelerator) never leave the fast loop on interior CR.
    for (String regex :
        List.of(
            "[a-z]+foo\\d+$",
            "(?m)(?:ERROR|WARN|INFO|DEBUG): \\w+$",
            "(?:\\Ax|[a-z]\\d+)",
            "[a-z]+\\d+\\z",
            "(?d)(?m)^y")) {
      Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
      Dfa.Setup setup = Dfa.buildSetup(prog);

      for (boolean utf8 : new boolean[] {false, true}) {
        Dfa dfaLf = new Dfa(prog, 10_000, setup, false);
        InputScanner lfScanner = scanner(lfNoMatch, utf8);
        WorkCounter.DfaWork lfWork =
            WorkCounter.countDfaWorkForTesting(
                () -> assertThat(dfaLf.doSearch(lfScanner, 0, false, false).matched()).isFalse());

        for (String text : List.of(crlfNoMatch, loneCrNoMatch)) {
          Dfa dfa = new Dfa(prog, 10_000, setup, false);
          InputScanner s = scanner(text, utf8);
          WorkCounter.DfaWork work =
              WorkCounter.countDfaWorkForTesting(
                  () -> assertThat(dfa.doSearch(s, 0, false, false).matched()).isFalse());
          DfaInvariants.check(dfa);
          assertThat(work.forwardDfaSteps())
              .as("must exercise fast loop for /%s/ utf8=%s", regex, utf8)
              .isGreaterThan(50_000);
          assertThat(work.dfaUncachedSteps())
              .as("uncached steps for /%s/ utf8=%s", regex, utf8)
              .isLessThanOrEqualTo(4)
              .isEqualTo(lfWork.dfaUncachedSteps());
          assertThat(work.units())
              .as("general-loop units for /%s/ utf8=%s", regex, utf8)
              .isLessThanOrEqualTo(utf8 ? 32 : 8)
              .isLessThanOrEqualTo(lfWork.units() + 4);
        }
      }
    }

    // Non-multiline foo\d+$ on dense-candidate CRLF text (forces start acceleration to quarantine
    // and step the DFA fast loop across all 1,000 CRLF terminators): zero uncached steps on CR,
    // matching LF exactly.
    Prog fooProg = Compiler.compile(Parser.parse("foo\\d+$", FLAGS));
    Dfa.Setup fooSetup = Dfa.buildSetup(fooProg);
    String denseFooCrlf = "foo12\r\n".repeat(1_000) + "z";
    String denseFooLf = "foo12\n".repeat(1_000) + "z";
    for (boolean utf8 : new boolean[] {false, true}) {
      Dfa dfaLf = new Dfa(fooProg, 10_000, fooSetup, false);
      WorkCounter.DfaWork lfWork =
          WorkCounter.countDfaWorkForTesting(() ->
              assertThat(dfaLf.doSearch(scanner(denseFooLf, utf8), 0, false, false).matched())
                  .isFalse());

      Dfa dfaCrlf = new Dfa(fooProg, 10_000, fooSetup, false);
      WorkCounter.DfaWork crlfWork =
          WorkCounter.countDfaWorkForTesting(() ->
              assertThat(dfaCrlf.doSearch(scanner(denseFooCrlf, utf8), 0, false, false).matched())
                  .isFalse());
      DfaInvariants.check(dfaCrlf);
      assertThat(crlfWork.forwardDfaSteps()).as("foo\\d+$ utf8=%s", utf8).isGreaterThan(5_000);
      assertThat(crlfWork.dfaUncachedSteps())
          .as("foo\\d+$ uncached steps utf8=%s", utf8)
          .isLessThanOrEqualTo(2)
          .isEqualTo(lfWork.dfaUncachedSteps());
    }

    // Exact zero uncached steps when the search terminates before the trailing position-dependent
    // window: anchored foo\d+$ dies on CR in the fast loop, and mid-input matches cross 500 CRLF
    // terminators without a single uncached step or general-loop unit.
    Dfa anchoredFooDfa = new Dfa(fooProg, 10_000, fooSetup, false);
    String anchoredInput = "foo123\r\n" + ("a".repeat(78) + "\r\n").repeat(500) + "z";
    WorkCounter.DfaWork anchoredFoo =
        WorkCounter.countDfaWorkForTesting(() ->
            assertThat(anchoredFooDfa.doSearch(anchoredInput, 0, true, false).matched()).isFalse());
    assertThat(anchoredFoo.dfaUncachedSteps()).isZero();
    // Exiting via deadState steps the general loop once before returning.
    assertThat(anchoredFoo.units()).isLessThanOrEqualTo(1);
    DfaInvariants.check(anchoredFooDfa);

    String midInput =
        ("a".repeat(78) + "\r\n").repeat(500)
            + "ERROR: boom\r\n"
            + ("a".repeat(78) + "\r\n").repeat(500);
    for (String regex :
        List.of(
            "(?m)(?:ERROR|WARN|INFO|DEBUG): \\w+$",
            "(?:\\Ax|(?:ERROR|WARN|INFO|DEBUG): \\w+)",
            "(?d)(?m)^ERROR:")) {
      Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
      Dfa dfa = new Dfa(prog, 10_000, Dfa.buildSetup(prog), false);
      for (boolean utf8 : new boolean[] {false, true}) {
        InputScanner s = scanner(midInput, utf8);
        WorkCounter.DfaWork work =
            WorkCounter.countDfaWorkForTesting(
                () -> assertThat(dfa.doSearch(s, 0, false, false).matched()).isTrue());
        assertThat(work.forwardDfaSteps()).as("/%s/ utf8=%s", regex, utf8).isGreaterThan(35_000);
        assertThat(work.dfaUncachedSteps()).as("/%s/ utf8=%s", regex, utf8).isZero();
        // Exiting via deadState on a deferred match steps the general loop at most once on String.
        assertThat(work.units()).as("/%s/ utf8=%s", regex, utf8).isLessThanOrEqualTo(utf8 ? 16 : 1);
      }
      DfaInvariants.check(dfa);
    }

    // End-to-end Pattern check on CRLF logs without a match (no required literal or narrow start
    // class, so the full scan runs inside the forward DFA fast loop).
    for (String regex : List.of("(?m)[a-z]+\\d+$", "(?:\\Ax|[a-z]\\d+)", "(?d)(?m)(?:^x|[a-z]b)")) {
      Pattern pattern = Pattern.compile(regex);
      WorkCounter.DfaWork work =
          WorkCounter.countDfaWorkForTesting(
              () -> assertThat(pattern.matcher(crlfNoMatch).find()).isFalse());
      assertThat(work.forwardDfaSteps()).as("Pattern /%s/", regex).isGreaterThan(50_000);
      assertThat(work.dfaUncachedSteps()).as("Pattern /%s/", regex).isLessThanOrEqualTo(4);
      assertThat(work.units()).as("Pattern /%s/", regex).isLessThanOrEqualTo(8);
    }
  }

  @Test
  void beginLinePatternsStillExitOnCr() {
    String text = ("a".repeat(78) + "\r\n").repeat(200) + "z";
    Prog prog = Compiler.compile(Parser.parse("(?m)^y", FLAGS));
    Dfa dfa = new Dfa(prog, 10_000, Dfa.buildSetup(prog), false);
    WorkCounter.DfaWork work =
        WorkCounter.countDfaWorkForTesting(
            () -> assertThat(dfa.doSearch(text, 0, false, false).matched()).isFalse());
    DfaInvariants.check(dfa);
    assertThat(work.dfaUncachedSteps()).isGreaterThanOrEqualTo(200);
  }

  @Test
  void reverseCrNeverUncachedAndLfUncachedOnlyForOriginalMultilineDollar() {
    String text = ("a".repeat(40) + "\r\n").repeat(200) + "abc";
    // Reverse DFAs without reversed BEGIN_LINE never take uncached steps on interior CR or LF.
    for (String regex : List.of("(?m)^(?s:.+)abc", "(?s:.+)abc\\z", "(?s:.+)foo\\d+$")) {
      String target = regex.contains("foo") ? ("a".repeat(40) + "\r\n").repeat(200) + "foo9" : text;
      Dfa reverse = Pattern.compile(regex).reverseDfa();
      assertThat(reverse).as("reverse DFA for /%s/", regex).isNotNull();
      for (boolean utf8 : new boolean[] {false, true}) {
        InputScanner s = scanner(target, utf8);
        WorkCounter.DfaWork work =
            WorkCounter.countDfaWorkForTesting(() -> {
              Dfa.SearchResult result =
                  reverse.doSearchReverse(s, s.length(), 0, true, true, 10_000);
              assertThat(result).isNotNull();
            });
        DfaInvariants.check(reverse);
        assertThat(work.dfaUncachedSteps())
            .as("reverse /%s/ utf8=%s", regex, utf8)
            .isLessThanOrEqualTo(4);
      }
    }

    // Original (?m)$ compiles to reversed BEGIN_LINE, so LF preceded by CR remains uncached.
    String liveText = ("a".repeat(20) + "\r\n").repeat(200) + "abc";
    Dfa reverseLive = Pattern.compile("(?m)(?s:.+)abc$").reverseDfa();
    assertThat(reverseLive).isNotNull();
    WorkCounter.DfaWork liveWork =
        WorkCounter.countDfaWorkForTesting(() -> {
          Dfa.SearchResult result =
              reverseLive.doSearchReverse(
                  new StringInputScanner(liveText), liveText.length(), 0, true, true, 10_000);
          assertThat(result).isNotNull();
        });
    DfaInvariants.check(reverseLive);
    assertThat(liveWork.dfaUncachedSteps()).isGreaterThanOrEqualTo(200);
  }

  private static InputScanner scanner(String text, boolean utf8) {
    return utf8 ? new Utf8InputScanner(text.getBytes(UTF_8)) : new StringInputScanner(text);
  }
}

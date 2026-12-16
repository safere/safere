// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Deterministic WorkCounter and linearity tests for DFA cache resets and start-state recovery. */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class DfaResetWorkTest {

  private static final int FLAGS =
      ParseFlags.PERL_X | ParseFlags.PERL_CLASSES | ParseFlags.PERL_B | ParseFlags.UNICODE_GROUPS;

  @Test
  void wideClassChainConvergesWithinRelaxedAllowanceAndScalesLinearly() {
    String regex = "[ab]{1000}".repeat(4) + "[ab]{96}z|banana|cherry";
    Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
    Dfa.Setup setup = Dfa.buildSetup(prog);

    Dfa dfa = new Dfa(prog, 10_000, setup, false);
    String input32k = "a".repeat(32_768);
    WorkCounter.DfaWork first =
        WorkCounter.countDfaWorkForTesting(() -> {
          Dfa.SearchResult result = dfa.doSearch(input32k, 0, false, false);
          assertThat(result).isNotNull();
          assertThat(result.matched()).isFalse();
          assertThat(dfa.lastSearchBailed()).isFalse();
          assertThat(dfa.lastSearchStop()).isEqualTo(input32k.length());
        });
    DfaInvariants.check(dfa);
    assertThat(first.dfaRelaxedResets()).isLessThanOrEqualTo(2);
    assertThat(first.dfaForcedResets()).isZero();
    assertThat(first.dfaStateBuilds()).isGreaterThan(4_000);
    assertThat(DfaInvariants.consecutiveRelaxedResets(dfa)).isLessThanOrEqualTo(2);

    // Steady-state repeated searches earn a strictly productive reset and at most one relaxed
    // reset.
    WorkCounter.DfaWork second =
        WorkCounter.countDfaWorkForTesting(() -> {
          Dfa.SearchResult result = dfa.doSearch(input32k, 0, false, false);
          assertThat(result).isNotNull();
          assertThat(result.matched()).isFalse();
        });
    DfaInvariants.check(dfa);
    assertThat(second.dfaResets()).isEqualTo(2);
    assertThat(second.dfaRelaxedResets()).isEqualTo(1);
    assertThat(second.dfaForcedResets()).isZero();
    assertThat(DfaInvariants.consecutiveRelaxedResets(dfa)).isEqualTo(1);

    int[] sizes = {16_384, 32_768, 65_536};
    WorkCounter.DfaWork[] scaling = new WorkCounter.DfaWork[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      String text = "a".repeat(sizes[i]);
      Dfa fresh = new Dfa(prog, 10_000, setup, false);
      scaling[i] =
          WorkCounter.countDfaWorkForTesting(() -> {
            Dfa.SearchResult result = fresh.doSearch(text, 0, false, false);
            assertThat(result).isNotNull();
            assertThat(result.matched()).isFalse();
          });
      DfaInvariants.check(fresh);
    }
    assertThat(scaling[1].dfaBuildUnits()).isEqualTo(scaling[0].dfaBuildUnits());
    assertThat(scaling[2].dfaBuildUnits()).isEqualTo(scaling[0].dfaBuildUnits());
    long delta1 = scaling[1].totalWork() - scaling[0].totalWork();
    long delta2 = scaling[2].totalWork() - scaling[1].totalWork();
    assertThat(delta1).isLessThanOrEqualTo((long) (1.1 * (16_384 + 64)));
    assertThat(delta2).isLessThanOrEqualTo((long) (1.1 * (32_768 + 64)));
  }

  @Test
  void nonConvergentLargeStatesBoundRelaxedResetsAndScaleLinearly() {
    String regex = "[ab]*a[ab]{999}c";
    Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
    Dfa.Setup setup = Dfa.buildSetup(prog);

    String input64k = ninetyPercentA(65_536, 17);
    Dfa dfa = new Dfa(prog, 10_000, setup, false);
    WorkCounter.DfaWork dfaWork =
        WorkCounter.countDfaWorkForTesting(() -> {
          Dfa.SearchResult result = dfa.doSearch(input64k, 0, false, false);
          assertThat(result).isNull();
          assertThat(dfa.lastSearchBailed()).isTrue();
        });
    DfaInvariants.check(dfa);
    assertThat(dfaWork.dfaRelaxedResets()).isLessThanOrEqualTo(3);
    assertThat(dfaWork.dfaBuildUnits())
        .isLessThanOrEqualTo(
            4L * (DfaCacheBudget.CACHE_BYTE_BUDGET / Integer.BYTES + 64L * 10_000));

    int[] sizes = {32_768, 65_536, 131_072};
    long[] totals = new long[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      String text = ninetyPercentA(sizes[i], 23);
      // A required literal would let the reject prefilter bypass the DFA on this input.
      Pattern pattern = Pattern.compile("[ab]*a[ab]{999}[^ab]");
      WorkCounter.DfaWork w =
          WorkCounter.countDfaWorkForTesting(
              () -> assertThat(pattern.matcher(text).find()).isFalse());
      assertThat(w.dfaStateBuilds()).as("input size %s", sizes[i]).isPositive();
      totals[i] = w.totalWork();
    }
    assertThat(totals[0]).isPositive();
    assertThat((double) totals[1] / totals[0]).isLessThanOrEqualTo(2.2);
    assertThat((double) totals[2] / totals[1]).isLessThanOrEqualTo(2.2);
  }

  @Test
  void generationBornMidSearchTriggersOneForcedReset() {
    String regex = "[A-Za-z]{10}\\s+[\\s\\S]{0,100}Result[\\s\\S]{0,100}\\s+[A-Za-z]{10}";
    Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
    Dfa dfa = new Dfa(prog, 500, Dfa.buildSetup(prog), false);

    String input = " ".repeat(6_000) + irregularDenseWords(3_000, 1);
    Dfa.SearchResult first = dfa.doSearch(input, 0, false, false);
    assertThat(first).isNull();
    assertThat(dfa.lastSearchBailed()).isTrue();
    assertThat(dfa.lastSearchStop()).isGreaterThanOrEqualTo(6_000);
    assertThat(DfaInvariants.consecutiveRelaxedResets(dfa)).isZero();
    DfaInvariants.check(dfa);

    WorkCounter.DfaWork second =
        WorkCounter.countDfaWorkForTesting(() -> {
          Dfa.SearchResult result = dfa.doSearch(input, 0, false, false);
          assertThat(result).isNull();
          assertThat(dfa.lastSearchStop()).isGreaterThanOrEqualTo(6_000);
        });
    DfaInvariants.check(dfa);
    assertThat(second.dfaForcedResets()).isEqualTo(1);
  }

  @Test
  void forcedStartResetsScaleLinearlyUnderAlternatingContexts() {
    String regex = "(?m)(\\Aa|^b)";
    Prog prog = Compiler.compile(Parser.parse(regex, FLAGS));
    Dfa.Setup setup = Dfa.buildSetup(prog);
    String input = "x\nx";

    int[] counts = {1_000, 2_000, 4_000};
    long[] totals = new long[counts.length];
    for (int i = 0; i < counts.length; i++) {
      int searches = counts[i];
      Dfa dfa = new Dfa(prog, 2, setup, false);
      WorkCounter.DfaWork work =
          WorkCounter.countDfaWorkForTesting(() -> {
            for (int s = 0; s < searches; s++) {
              int startPos = s % 3;
              Dfa.SearchResult result = dfa.doSearch(input, startPos, true, false);
              if (result != null) {
                assertThat(result.matched()).isFalse();
              }
              assertThat(dfa.lastSearchBailed()).isEqualTo(result == null);
            }
          });
      DfaInvariants.check(dfa);
      long acceptedResets = work.dfaResets() - work.dfaForcedResets();
      assertThat(work.dfaForcedResets())
          .isPositive()
          .isLessThanOrEqualTo(acceptedResets + 1)
          .isLessThanOrEqualTo(searches);
      totals[i] = work.totalWork();
    }
    assertThat(totals[0]).isPositive();
    assertThat((double) totals[1] / totals[0]).isLessThanOrEqualTo(2.2);
    assertThat((double) totals[2] / totals[1]).isLessThanOrEqualTo(2.2);
  }

  @Test
  void forcedStartResetsBackOffUnderAlternatingContextsOnNonConvergentPattern() {
    String regex = "\\b[ab]*a[ab]{999}[^ab]";
    Prog prog = Compiler.compile(Parser.parse(regex, Pattern.toParseFlags(0)));
    Dfa.Setup setup = Dfa.buildSetup(prog);
    String wordInput = "a" + ninetyPercentA(19_999, 31);
    String nonWordInput = "!" + ninetyPercentA(19_999, 37);

    int halfSearches = 10;
    Dfa dfa = new Dfa(prog, 10_000, setup, false);
    WorkCounter.DfaWork firstHalf =
        WorkCounter.countDfaWorkForTesting(() -> {
          for (int i = 0; i < halfSearches; i++) {
            String text = (i & 1) == 0 ? wordInput : nonWordInput;
            Dfa.SearchResult result = dfa.doSearch(text, 0, false, false);
            if (result != null) {
              assertThat(result.matched()).isFalse();
            }
            assertThat(dfa.lastSearchBailed()).isEqualTo(result == null);
          }
        });
    DfaInvariants.check(dfa);

    WorkCounter.DfaWork secondHalf =
        WorkCounter.countDfaWorkForTesting(() -> {
          for (int i = halfSearches; i < halfSearches * 2; i++) {
            String text = (i & 1) == 0 ? wordInput : nonWordInput;
            Dfa.SearchResult result = dfa.doSearch(text, 0, false, false);
            if (result != null) {
              assertThat(result.matched()).isFalse();
            }
            assertThat(dfa.lastSearchBailed()).isEqualTo(result == null);
          }
        });
    DfaInvariants.check(dfa);

    long totalForced = firstHalf.dfaForcedResets() + secondHalf.dfaForcedResets();
    long totalAccepted = (firstHalf.dfaResets() + secondHalf.dfaResets()) - totalForced;
    assertThat(totalForced).isPositive().isLessThanOrEqualTo(totalAccepted + 1);
    // Once the single forced reset per accepted reset is spent, alternating start contexts must
    // back off rather than rebuilding a full 16 MiB cache generation on every search.
    long oneFillUnits = DfaCacheBudget.CACHE_BYTE_BUDGET / Integer.BYTES;
    assertThat(secondHalf.dfaForcedResets()).isZero();
    assertThat(secondHalf.dfaBuildUnits()).isLessThan(oneFillUnits);
  }

  private static String ninetyPercentA(int length, long seed) {
    Random rng = new Random(seed);
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(rng.nextInt(10) == 0 ? 'b' : 'a');
    }
    return sb.toString();
  }

  private static String irregularDenseWords(int minLength, long seed) {
    Random rng = new Random(seed);
    StringBuilder sb = new StringBuilder(minLength + 32);
    while (sb.length() < minLength) {
      sb.append("abcdefghijklmno", 0, 10 + rng.nextInt(5)).append(' ');
    }
    return sb.toString();
  }
}

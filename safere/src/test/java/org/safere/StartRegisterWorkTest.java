// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Work-bound tests for find() with the start-register search. */
@DisabledForCrosscheck("WorkCounter and the UTF-8 input API are SafeRE-specific")
@Tag("work-counter")
class StartRegisterWorkTest {
  private static final String PROSE =
      "The quick brown fox jumps over the lazy dog, and a stitch in time saves nine. ".repeat(256);

  @Test
  void countsNonAsciiForwardDfaSteps() {
    Pattern pattern = Pattern.compile("\\p{L}+");
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);
    String input = "ü".repeat(96);
    InputScanner scanner = new StringInputScanner(input);

    long steps =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(search.searchForTesting(scanner, 0)).isEqualTo(input.length()));

    assertThat(steps).isEqualTo(input.length());
  }

  @Test
  void denseStringFindAllScansTheInputOnce() {
    assertOnePass("\\b\\w+\\b", false);
    assertOnePass("\\b[a-z]+\\b", false);
  }

  @Test
  void denseNonAsciiStringFindAllScansTheInputOnce() {
    String cyrillic =
        "Утром шёл дождь, и улицы были пустыми и тихими. Χθες φτάσαμε στην Πάτρα.\n".repeat(128);
    for (String regex : new String[] {"\\p{L}+", "[а-яА-ЯёЁ]+", "(?U)\\b\\w+\\b"}) {
      Pattern pattern = Pattern.compile(regex);
      long steps = WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, cyrillic));
      assertThat(steps)
          .as("%s work on non-ASCII prose", regex)
          .isPositive()
          .isLessThanOrEqualTo(2L * cyrillic.length());
    }
  }

  @Test
  void nonAsciiDfaNoMatchStaysInLowFastLoop() {
    // A warm DFA cache keeps Cyrillic in the U+0000..U+07FF fast loop. Without that loop, Dfa
    // takes one general-loop step per char. The character-class repeat path is off to reach Dfa.
    String cyrillic = "Утром шёл дождь, и улицы были пустыми и тихими.\n".repeat(192);
    Pattern pattern =
        Pattern.compile(
            "[а-яА-ЯёЁ]{20}",
            0,
            EnginePathOptions.builder().charClassMatchFastPaths(false).build());
    assertThat(pattern.matcher(cyrillic).find()).isFalse();

    long forwardSteps =
        WorkCounter.countForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(cyrillic).find()).isFalse());
    long generalSteps =
        WorkCounter.countGeneralForwardDfaStepsForTesting(
            () -> assertThat(pattern.matcher(cyrillic).find()).isFalse());

    assertThat(forwardSteps).isGreaterThan(9_000L);
    assertThat(generalSteps).isLessThan(500L);
  }

  @Test
  void denseUtf8FindAllScansTheInputOnce() {
    assertOnePass("\\b\\w+\\b", true);
    assertOnePass("\\b[a-z]+\\b", true);
  }

  @ParameterizedTest
  @ValueSource(strings = {"a.*z|a", "(?:aa)*z|a"})
  void handsOffOverlappingFailedTails(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.startRegisterSearch(new Pattern.ThreadCache())).isNotNull();
    for (boolean utf8 : new boolean[] {false, true}) {
      // The prepared UTF-8 path can scan short ASCII tails a word at a time.
      String smallInput = "a".repeat(utf8 ? 1024 : 256);
      String largeInput = smallInput.repeat(4);
      long small =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(findAll(pattern, smallInput, utf8)).isEqualTo(smallInput.length()));
      long large =
          WorkCounter.countWithForwardDfaStepsForTesting(
              () -> assertThat(findAll(pattern, largeInput, utf8)).isEqualTo(largeInput.length()));
      assertThat(small).isPositive();
      assertThat(large).as("%s, UTF-8=%s", regex, utf8).isLessThanOrEqualTo(6 * small);
    }
  }

  @Test
  void longStretchesWithoutMatchesHandOverToTheForwardDfa() {
    // Every line has the inner literal but no match; without the handoff the search would scan
    // every line where the forward DFA skips most of them.
    String input =
        """
        2026-11-07T12:34:56.789 INFO request handled path=/api/v1/items error: -
        2026-11-07T12:34:56.789 INFO request handled path=/api/v1/items/12345
        """
            .repeat(1024);
    for (String regex : new String[] {"[^\\n]*error: \\w+", "\\b\\w+ing\\b"}) {
      Pattern pattern = Pattern.compile(regex);
      Pattern reference =
          Pattern.compile(regex, 0, EnginePathOptions.builder().startRegister(false).build());
      long with = WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, input));
      long without =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(reference, input));
      assertThat(with)
          .as("%s work with the start register", regex)
          .isLessThanOrEqualTo(without + StartRegisterSearch.HANDOFF_DISTANCE + 64);
    }
  }

  @Test
  void fallbackHeavyPatternStopsUsingTheSearch() {
    // Every match of \w{2,5}\b on long words belongs to an attempt without a register, so the
    // search falls back; after a few fallbacks it pauses and find() costs what it costs without it.
    String input = "abcdefg ".repeat(2048);
    Pattern pattern = Pattern.compile("\\w{2,5}\\b");
    Pattern reference =
        Pattern.compile("\\w{2,5}\\b", 0, EnginePathOptions.builder().startRegister(false).build());
    long with = WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, input));
    long without = WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(reference, input));
    assertThat(with).isLessThanOrEqualTo(without + without / 10);
  }

  @Test
  void repeatedHandoffPatternMatchesForwardDfaWork() {
    String input = ("bxyz cdef gijk ".repeat(100) + "Bravo ").repeat(64);
    String regex = "(?i)alpha|bravo|charlie|delta|echo";
    Pattern pattern = Pattern.compile(regex);
    Pattern reference =
        Pattern.compile(regex, 0, EnginePathOptions.builder().startRegister(false).build());
    for (boolean utf8 : new boolean[] {false, true}) {
      long with =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, input, utf8));
      long without =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(reference, input, utf8));
      assertThat(with).as("UTF-8=%s", utf8).isLessThanOrEqualTo(without + without / 10);
    }
  }

  @Test
  void eventHeavyPatternStaysLinearAcrossStringAndUtf8() {
    String unit = "ab cd ef gh ij kl mn op qr st ".repeat(8) + "abcdefghijkl ";
    String small = unit.repeat(32);
    String large = unit.repeat(128);
    for (String regex :
        new String[] {"[A-Za-z]{8,13}", "\\b[A-Za-z]{12,}\\b", "(?U)\\b\\w{12,}\\b"}) {
      Pattern pattern = Pattern.compile(regex);
      for (boolean utf8 : new boolean[] {false, true}) {
        long smallWork =
            WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, small, utf8));
        long largeWork =
            WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, large, utf8));
        assertThat(smallWork).isPositive();
        assertThat(largeWork).as("%s, UTF-8=%s", regex, utf8).isLessThanOrEqualTo(5 * smallWork);
      }
    }
  }

  @Test
  void denseCyrillicUtf8FindAllScansLinearly() {
    String cyrillic = "Утром шёл дождь, и улицы были пустыми и тихими.\n".repeat(128);
    Pattern pattern = Pattern.compile("(?U)\\b\\w+\\b");
    Pattern reference =
        Pattern.compile(
            "(?U)\\b\\w+\\b", 0, EnginePathOptions.builder().startRegister(false).build());
    long with =
        WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(pattern, cyrillic, true));
    long without =
        WorkCounter.countWithForwardDfaStepsForTesting(() -> findAll(reference, cyrillic, true));
    assertThat(with).isPositive().isLessThan(without);
  }

  @Test
  void searchThatStaysInTheStartStateStopsAtTheHandoffDistance() {
    Pattern pattern = Pattern.compile("[\\p{IsAlphabetic}]+\\d+");
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);
    InputScanner scanner = new StringInputScanner("0123456789 9876543210 1357924680 ".repeat(1024));

    long steps =
        WorkCounter.countForwardDfaStepsForTesting(() ->
            assertThat(search.searchForTesting(scanner, 0))
                .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF));

    assertThat(steps).isLessThanOrEqualTo(StartRegisterSearch.START_LOOP_HANDOFF_DISTANCE + 2L);
  }

  @Test
  void searchThatLeavesTheStartStateKeepsGoingToTheFullDistance() {
    // Every space leaves the start state, so the search doesn't hand over at the shorter distance
    // for searches that stay in it; it walks HANDOFF_DISTANCE before it does.
    Pattern pattern = Pattern.compile(" [0-9]{4,}");
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);
    InputScanner scanner = new StringInputScanner("1111x 1x_".repeat(1024));

    long steps =
        WorkCounter.countForwardDfaStepsForTesting(() ->
            assertThat(search.searchForTesting(scanner, 0))
                .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF));

    assertThat(steps).isGreaterThan(StartRegisterSearch.HANDOFF_DISTANCE);
    assertThat(steps).isLessThanOrEqualTo(StartRegisterSearch.HANDOFF_DISTANCE + 16L);
  }

  @Test
  void longNearMissWithoutRegistersStopsSoonAfterTheHandoffDistance() {
    // About a dozen overlapping attempts at aaaaaaaaaaaaz stay live over the run of a's, so the
    // oldest has no register and the search can't vouch for its match. It falls back soon after
    // HANDOFF_DISTANCE instead of scanning the whole run.
    Pattern pattern = Pattern.compile("aaaaaaaaaaaaz|banana|cherry");
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);
    InputScanner scanner = new StringInputScanner("a".repeat(1 << 16));

    long steps =
        WorkCounter.countForwardDfaStepsForTesting(() ->
            assertThat(search.searchForTesting(scanner, 0))
                .isEqualTo(StartRegisterSearch.FALLBACK));

    assertThat(steps).isLessThanOrEqualTo(2L * StartRegisterSearch.HANDOFF_DISTANCE);
  }

  @Test
  void coldRankLookupsGrowWithTheNumberOfLiveThreads() {
    long smaller = rankLookups(64);
    long larger = rankLookups(128);
    // Doubling the run doubles both the number of transitions and the widest frontier.
    assertThat(smaller).isPositive();
    assertThat(larger).isLessThanOrEqualTo(5 * smaller);
  }

  private static long rankLookups(int width) {
    String regex = "[ab]{" + width + "}c";
    return WorkCounter.countStartRegisterRankLookupsForTesting(
        coldSearch(regex, "a".repeat(width) + "c"));
  }

  @Test
  void repeatedBoundaryExpansionReusesItsStacks() {
    int width = 64;
    String regex = "(?:[ab]\\B){" + width + "}c";
    long slots =
        WorkCounter.countStartRegisterStackSlotsForTesting(
            coldSearch(regex, "a".repeat(width) + "c"));

    assertThat(slots).isLessThanOrEqualTo(8L * width);
  }

  private static Runnable coldSearch(String regex, String input) {
    Pattern pattern = Pattern.compile(regex);
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);
    InputScanner scanner = new StringInputScanner(input);
    return () -> assertThat(search.searchForTesting(scanner, 0)).isEqualTo(input.length());
  }

  private static void assertOnePass(String regex, boolean utf8) {
    Pattern pattern = Pattern.compile(regex);
    Pattern reference =
        Pattern.compile(regex, 0, EnginePathOptions.builder().startRegister(false).build());
    Runnable withRegister = () -> findAll(pattern, PROSE, utf8);
    Runnable withoutRegister = () -> findAll(reference, PROSE, utf8);
    long with = WorkCounter.countWithForwardDfaStepsForTesting(withRegister);
    long without = WorkCounter.countWithForwardDfaStepsForTesting(withoutRegister);
    assertThat(with).as("%s work with the start register", regex).isLessThan(without);
    // One pass: a forward step per character, plus the scanner's own units for UTF-8 input.
    assertThat(with)
        .as("%s work with the start register", regex)
        .isLessThanOrEqualTo((utf8 ? 4L : 2L) * PROSE.length());
  }

  private static int findAll(Pattern pattern, String input) {
    return findAll(pattern, input, false);
  }

  private static int findAll(Pattern pattern, String input, boolean utf8) {
    int count = 0;
    if (utf8) {
      Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
      while (matcher.find()) {
        count++;
      }
    } else {
      Matcher matcher = pattern.matcher(input);
      while (matcher.find()) {
        count++;
      }
    }
    return count;
  }
}

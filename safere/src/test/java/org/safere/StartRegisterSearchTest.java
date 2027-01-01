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
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests for {@link StartRegisterSearch}, the forward find that also recovers the match start. */
@DisabledForCrosscheck("tests package-private SafeRE engine internals")
class StartRegisterSearchTest {
  private static final EnginePathOptions WITHOUT_START_REGISTER =
      EnginePathOptions.builder().startRegister(false).build();

  /**
   * Minimum share of the differential tests' direct searches that answer rather than fall back
   * (measured: 66% curated, 34% random).
   */
  private static final double CURATED_ANSWERED_FLOOR = 0.6;

  private static final double RANDOM_ANSWERED_FLOOR = 0.3;

  private static final String PROSE =
      "The quick brown fox jumps over the lazy dog. A stitch in time saves nine; "
          + "naïve café owners résumé-writing at 9:30, don't they? __init__ x_1 Ünïcödé ok. ";

  private static final String[] PATTERNS = {
    "\\b\\w+\\b",
    "\\w+",
    "[a-z]+ing\\b",
    "\\b[a-z]+\\b",
    "[A-Z][a-z]+",
    "(?:the|he) ",
    "[a-z]{3}",
    "\\w{2,5}\\b",
    "(?s)<b>.*?</b>",
    "<<tag.*?>>",
    "(?:ab|a)+c",
    "a+?b",
    "\\d+[.:]\\d+",
    "[^ ]+",
    "\\p{L}+",
    "é+|ü",
    "\\B\\w\\B",
    "x*",
    "[a-c]|b+",
  };

  private static final String[] INPUTS = {
    PROSE.repeat(4),
    "abc abcd abcde abcdef ab a abcdefghijkl",
    "<b>one</b> <b>two</b>x<b></b> <<tag a>> <<tag>> <tag>>",
    "aab ab acab abababc aaaa b",
    "",
    "é",
    "\uD83D\uDE00a\uD83D\uDE00 bb\uD83D\uDE00",
  };

  @Test
  void curatedPatternsAgreeWithTheReverseDfa() {
    Tally tally = new Tally();
    for (String regex : PATTERNS) {
      for (int flags : new int[] {0, Pattern.UNICODE_CHARACTER_CLASS}) {
        for (String input : INPUTS) {
          assertAgrees(regex, flags, input, tally);
        }
      }
    }
    // Agreement alone would pass if every search fell back.
    assertThat(tally.answeredFraction()).isGreaterThan(CURATED_ANSWERED_FLOOR);
  }

  /**
   * A seeded random differential against the forward and reverse DFA. The probe used to develop the
   * search runs the same generator over 3,000 patterns; this keeps a smaller slice in the suite.
   */
  @Test
  void randomPatternsAgreeWithTheReverseDfa() {
    Random random = new Random(73);
    String[] atoms = {
      "a",
      "b",
      "\\w",
      "\\W",
      "\\b",
      "\\B",
      "[a-c]",
      ".",
      "x",
      " ",
      "\\d",
      "é",
      "(?:ab|a)",
      "[^ ]",
      "\\s",
      // Alternatives whose priority differs from their length, and nested groups.
      "(?:a|ab)",
      "(?:c|bcd)",
      "(?:x|\\b)a",
      "(?:ab|a)(?:ba|b)",
      "(?:a(?:b|bc)?)",
      "a{1,3}b",
      // Case folding, including the Kelvin sign that folds to k.
      "(?i)k",
      "\\u212A"
    };
    String[] quantifiers = {"", "", "+", "*", "?", "{1,3}", "+?", "*?", "{2}"};
    String[] alphabet = {
      "a",
      "b",
      "c",
      "d",
      "x",
      " ",
      "1",
      "é",
      "\uD83D\uDE00",
      "-",
      "ab",
      "\n",
      "k",
      "K",
      "\u212A",
      "\uD800"
    };
    Tally tally = new Tally();
    for (int i = 0; i < 400; i++) {
      StringBuilder regex = new StringBuilder();
      int atomCount = 1 + random.nextInt(4);
      for (int k = 0; k < atomCount; k++) {
        regex.append(atoms[random.nextInt(atoms.length)]);
        regex.append(quantifiers[random.nextInt(quantifiers.length)]);
        if (random.nextInt(6) == 0) {
          regex.append('|');
        }
      }
      if (regex.charAt(regex.length() - 1) == '|') {
        regex.append('x');
      }
      StringBuilder input = new StringBuilder();
      int length = random.nextInt(random.nextInt(5) == 0 ? 400 : 60);
      for (int k = 0; k < length; k++) {
        input.append(alphabet[random.nextInt(alphabet.length)]);
      }
      int flags = random.nextInt(4) == 0 ? Pattern.UNICODE_CHARACTER_CLASS : 0;
      assertAgrees(regex.toString(), flags, input.toString(), tally);
    }
    assertThat(tally.answeredFraction()).isGreaterThan(RANDOM_ANSWERED_FLOOR);
  }

  @Test
  void wordsNeedNoRegisterForTheYoungestAttempt() {
    // Inside a word the DFA keeps a younger attempt waiting on its leading \b. That attempt started
    // where the state was entered, so it needs no register, and every search succeeds.
    Pattern pattern = Pattern.compile("\\b\\w+\\b");
    StartRegisterSearch search = pattern.startRegisterSearch(new Pattern.ThreadCache());
    InputScanner text = new StringInputScanner(PROSE);
    int from = 0;
    int matches = 0;
    while (true) {
      long result = search.searchForTesting(text, from);
      if (result == StartRegisterSearch.NO_MATCH) {
        break;
      }
      assertThat(result).isNotEqualTo(StartRegisterSearch.FALLBACK);
      from = (int) result;
      matches++;
    }
    assertThat(matches).isEqualTo(count(Pattern.compile("\\b\\w+\\b", 0, WITHOUT_START_REGISTER)));
    // A handful of states: the forward DFA's, plus one or two for the attempt labels.
    assertThat(search.stateCount()).isLessThanOrEqualTo(16);
  }

  @Test
  void longStretchWithoutMatchHandsOver() {
    String input = "word ".repeat(400) + "running";
    // Without a start accelerator, so that the search walks the words instead of skipping them.
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile("\\b\\w+ing\\b").flatDfaProg(), null, null);
    long result = search.searchForTesting(new StringInputScanner(input), 0);
    assertThat(result).isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    int handoff = StartRegisterSearch.handoffPosition(result);
    assertThat(handoff).isGreaterThan(StartRegisterSearch.HANDOFF_DISTANCE);
    assertThat(handoff).isLessThanOrEqualTo(input.indexOf("running"));

    Matcher matcher = Pattern.compile("\\b\\w+ing\\b").matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(input.indexOf("running"));
    assertThat(matcher.find()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        StartRegisterSearch.START_LOOP_HANDOFF_DISTANCE,
        StartRegisterSearch.HANDOFF_DISTANCE
      })
  void handoffLimitDoesNotOverflowAtALargeInputOffset(int distance) {
    assertThat(StartRegisterSearch.handoffLimit(32, distance)).isEqualTo(32 + distance);
    assertThat(StartRegisterSearch.handoffLimit(Integer.MAX_VALUE - 128, distance))
        .isEqualTo(Integer.MAX_VALUE);
  }

  @Test
  void searchThatNeverLeavesTheStartStateHandsOver() {
    // Digits and spaces keep [\\p{IsAlphabetic}]+\\d+ in its start state, which loops on itself.
    // Without a start accelerator the search would walk the whole input in that loop.
    String digits = "0123456789 9876543210 1357924680 ".repeat(128);
    String input = digits + "\u00e9123";
    StartRegisterSearch search =
        StartRegisterSearch.create(
            Pattern.compile("[\\p{IsAlphabetic}]+\\d+").flatDfaProg(), null, null);
    long result = search.searchForTesting(new StringInputScanner(input), 0);
    assertThat(result).isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    int handoff = StartRegisterSearch.handoffPosition(result);
    assertThat(handoff).isGreaterThan(StartRegisterSearch.START_LOOP_HANDOFF_DISTANCE);
    assertThat(handoff).isLessThanOrEqualTo(StartRegisterSearch.START_LOOP_HANDOFF_DISTANCE + 2);

    Matcher matcher = Pattern.compile("[\\p{IsAlphabetic}]+\\d+").matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(digits.length());
    assertThat(matcher.end()).isEqualTo(input.length());
  }

  @Test
  void searchThatLeavesTheStartStateHandsOverAfterTheFullDistance() {
    // The search leaves the start state at every space and comes back a few characters later, so
    // it only hands over after HANDOFF_DISTANCE, at the next return to the start state.
    String input = "1111x 1x_".repeat(512);
    String regex = " [0-9]{4,}";
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile(regex).flatDfaProg(), null, null);
    long result = search.searchForTesting(new StringInputScanner(input), 0);
    assertThat(result).isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    int handoff = StartRegisterSearch.handoffPosition(result);
    assertThat(handoff).isGreaterThan(StartRegisterSearch.HANDOFF_DISTANCE);
    assertThat(handoff)
        .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF_DISTANCE + "1111x 1x_".length());

    assertThat(Pattern.compile(regex).matcher(input).find()).isFalse();
  }

  @Test
  void longNearMissWithoutRegistersFallsBackEarly() {
    // Over a run of a's about a dozen attempts at aaaaaaaaaaaaz stay live, so the oldest one has no
    // register and every step moves the registers. The search gives up soon after
    // HANDOFF_DISTANCE instead of walking the whole run in the slow branch.
    String regex = "aaaaaaaaaaaaz|banana|cherry";
    String input = "a".repeat(1 << 16) + "aaaaaaaaaaaaz";
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile(regex).flatDfaProg(), null, null);
    assertThat(search.searchForTesting(new StringInputScanner(input), 0))
        .isEqualTo(StartRegisterSearch.FALLBACK);

    Matcher matcher = Pattern.compile(regex).matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(input.length() - "aaaaaaaaaaaaz".length());
    assertThat(matcher.end()).isEqualTo(input.length());
    assertThat(matcher.find()).isFalse();
  }

  @Test
  void shortNearMissStillAnswers() {
    // Below HANDOFF_DISTANCE the search keeps going, and a later match from a registered attempt
    // is still answered.
    String regex = "aaaaaaaaaaaaz|banana|cherry";
    String input = "a".repeat(StartRegisterSearch.HANDOFF_DISTANCE / 2) + " banana";
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile(regex).flatDfaProg(), null, null);
    long result = search.searchForTesting(new StringInputScanner(input), 0);
    assertThat(result)
        .isEqualTo(((long) input.indexOf("banana") << 32) | (input.indexOf("banana") + 6));
  }

  @Test
  void matchOfAnAttemptWithoutRegisterFallsBack() {
    // The match "cdefg" belongs to the third live attempt.
    StartRegisterSearch search = search("\\w{2,5}\\b");
    assertThat(search.searchForTesting(new StringInputScanner("abcdefg"), 0))
        .isEqualTo(StartRegisterSearch.FALLBACK);
  }

  @Test
  void emptyMatchFallsBack() {
    StartRegisterSearch search = search("x*");
    assertThat(search.searchForTesting(new StringInputScanner("abc"), 0))
        .isEqualTo(StartRegisterSearch.FALLBACK);
  }

  @Test
  void startInsideSurrogatePairFallsBack() {
    StartRegisterSearch search = search("a+");
    assertThat(search.searchForTesting(new StringInputScanner("\uD83D\uDE00aa"), 1))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    assertThat(search.searchForTesting(new StringInputScanner("\uD83D\uDE00aa"), 2))
        .isEqualTo((2L << 32) | 4);
  }

  @Test
  void nonAsciiTransitionsAreCached() {
    StartRegisterSearch search = search("\\p{L}+");
    InputScanner text = new StringInputScanner("ü".repeat(1000) + " x");
    assertThat(search.searchForTesting(text, 0)).isEqualTo(1000L);
    int states = search.stateCount();
    assertThat(search.searchForTesting(text, 0)).isEqualTo(1000L);
    assertThat(search.stateCount()).isEqualTo(states);
  }

  @Test
  void escapeAcceleratedStatesSkipToTheNextEscape() {
    StartRegisterSearch search = search("(?s)<b>.*?</b>");
    String filler = "content é ".repeat(2000);
    String input = "x<b>" + filler + "</b>y";
    assertThat(search.searchForTesting(new StringInputScanner(input), 0))
        .isEqualTo((1L << 32) | (input.length() - 1));
    byte[] bytes = input.getBytes(UTF_8);
    assertThat(search.searchForTesting(new Utf8InputScanner(bytes), 0))
        .isEqualTo((1L << 32) | (bytes.length - 1));
  }

  @Test
  void frequentFallbacksPauseTheSearch() {
    StartRegisterSearch search = search("\\w{2,5}\\b");
    InputScanner text = new StringInputScanner("abcdefg");
    int fallbacks = 0;
    while (search.find(text, 0, AdaptiveBackoff.NEUTRAL) == StartRegisterSearch.FALLBACK) {
      fallbacks++;
    }
    assertThat(fallbacks)
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.FALLBACK_COST);
    // Paused: the loop above already saw the first skip; the rest of the interval skips too.
    for (int i = 1; i < StartRegisterSearch.RETRY_INTERVAL; i++) {
      assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.SKIPPED);
    }
    // Then it gets two more tries.
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
  }

  @Test
  void successfulSearchesEarnCreditBack() {
    StartRegisterSearch search = search("\\w{2,5}\\b");
    InputScanner miss = new StringInputScanner("abcdefg");
    InputScanner hit = new StringInputScanner("ab cd");
    for (int i = 0; i < 4; i++) {
      assertThat(search.find(miss, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.FALLBACK);
    }
    int credit = search.creditForTesting();
    for (int i = 0; i < 100; i++) {
      assertThat(search.find(hit, 0, AdaptiveBackoff.NEUTRAL)).isEqualTo(2L);
    }
    assertThat(search.creditForTesting()).isEqualTo(StartRegisterSearch.MAX_CREDIT);
    assertThat(credit).isLessThan(StartRegisterSearch.MAX_CREDIT);
  }

  @Test
  void repeatedHandoffsPauseTheSearch() {
    StartRegisterSearch search = search("(?i)alpha|bravo|charlie|delta|echo");
    // Starts with branch initials so the search leaves its start state and hands off at 1024.
    InputScanner filler = new StringInputScanner("bxyz cdef gijk ".repeat(200));
    int handoffs = 0;
    while (handoffs < 100
        && search.find(filler, 0, AdaptiveBackoff.NEUTRAL) <= StartRegisterSearch.HANDOFF) {
      handoffs++;
    }
    assertThat(handoffs)
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.HANDOFF_COST);
    for (int i = 1; i < StartRegisterSearch.RETRY_INTERVAL; i++) {
      assertThat(search.find(filler, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.SKIPPED);
    }
    assertThat(search.find(filler, 0, AdaptiveBackoff.NEUTRAL))
        .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    assertThat(search.find(filler, 0, AdaptiveBackoff.NEUTRAL))
        .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    assertThat(search.find(filler, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
  }

  @Test
  void startLoopHandoffsAlsoPauseTheSearch() {
    StartRegisterSearch search =
        StartRegisterSearch.create(
            Pattern.compile("[\\p{IsAlphabetic}]+\\d+").flatDfaProg(), null, null);
    InputScanner digits = new StringInputScanner("0123456789 ".repeat(64));
    int handoffs = 0;
    while (handoffs < 100
        && search.find(digits, 0, AdaptiveBackoff.NEUTRAL) <= StartRegisterSearch.HANDOFF) {
      handoffs++;
    }
    assertThat(handoffs)
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.HANDOFF_COST);
    assertThat(search.find(digits, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
  }

  @Test
  void handoffCreditRecoversOnQuickMatches() {
    StartRegisterSearch search = search("(?i)alpha|bravo|charlie|delta|echo");
    InputScanner filler = new StringInputScanner("bxyz cdef gijk ".repeat(200));
    InputScanner hit = new StringInputScanner("Alpha ");
    assertThat(search.find(filler, 0, AdaptiveBackoff.NEUTRAL))
        .isLessThanOrEqualTo(StartRegisterSearch.HANDOFF);
    assertThat(search.creditForTesting())
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT - StartRegisterSearch.HANDOFF_COST);
    assertThat(search.find(hit, 0, AdaptiveBackoff.NEUTRAL)).isEqualTo(5L);
    assertThat(search.creditForTesting())
        .isEqualTo(
            StartRegisterSearch.INITIAL_CREDIT
                - StartRegisterSearch.HANDOFF_COST
                + StartRegisterSearch.HIT_GAIN);
  }

  @Test
  void eventHeavyUnacceleratedSearchesPauseAndRecover() {
    StartRegisterSearch search = search("\\b[a-z]{12,}\\b");
    String match = "abcdefghijkl";
    // Each short word takes 1 event; the match takes 1 event on entry and 1 at end of text.
    String atBudget = "ab ".repeat(StartRegisterSearch.MAX_EVENTS_PER_SEARCH - 2) + match;
    long atBudgetMatch = ((long) atBudget.indexOf(match) << 32) | atBudget.length();
    assertThat(search.find(new StringInputScanner(atBudget), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(atBudgetMatch);
    assertThat(search.creditForTesting())
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT + StartRegisterSearch.HIT_GAIN);

    // One more short word crosses MAX_EVENTS_PER_SEARCH and charges FALLBACK_COST per match.
    StartRegisterSearch fresh = search("\\b[a-z]{12,}\\b");
    String overBudget = "ab ".repeat(StartRegisterSearch.MAX_EVENTS_PER_SEARCH - 1) + match;
    long overBudgetMatch = ((long) overBudget.indexOf(match) << 32) | overBudget.length();
    InputScanner scanner = new StringInputScanner(overBudget);
    int answered = 0;
    while (answered < 100 && fresh.find(scanner, 0, AdaptiveBackoff.NEUTRAL) == overBudgetMatch) {
      answered++;
    }
    assertThat(answered)
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.FALLBACK_COST);
    for (int i = 1; i < StartRegisterSearch.RETRY_INTERVAL; i++) {
      assertThat(fresh.find(scanner, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.SKIPPED);
    }
    // After the retry interval, a quick match succeeds and earns credit back.
    InputScanner quick = new StringInputScanner(match);
    assertThat(fresh.find(quick, 0, AdaptiveBackoff.NEUTRAL)).isEqualTo(match.length());
    assertThat(fresh.creditForTesting())
        .isEqualTo(StartRegisterSearch.RETRY_CREDIT + StartRegisterSearch.HIT_GAIN);
  }

  @Test
  void veryEventHeavySearchScalesCreditPenalty() {
    StartRegisterSearch search = search("\\b[a-z]{12,}\\b");
    String match = "abcdefghijkl";
    int shortWords = 80;
    String input = "ab ".repeat(shortWords) + match;
    int events = shortWords + 2;
    long expectedMatch = ((long) input.indexOf(match) << 32) | input.length();
    assertThat(search.find(new StringInputScanner(input), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(expectedMatch);
    assertThat(search.creditForTesting())
        .isEqualTo(
            StartRegisterSearch.INITIAL_CREDIT
                - events / StartRegisterSearch.MAX_EVENTS_PER_SEARCH);

    // Penalty is capped at MAX_EVENT_COST so a single spike does not pause a fresh search, while a
    // second consecutive one does.
    StartRegisterSearch capped = search("\\b[a-z]{12,}\\b");
    InputScanner extreme = new StringInputScanner("ab ".repeat(200) + match);
    long extremeMatch = ((long) (200 * 3) << 32) | (200 * 3 + match.length());
    assertThat(capped.find(extreme, 0, AdaptiveBackoff.NEUTRAL)).isEqualTo(extremeMatch);
    assertThat(capped.creditForTesting())
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT - StartRegisterSearch.MAX_EVENT_COST);
    assertThat(capped.find(extreme, 0, AdaptiveBackoff.NEUTRAL)).isEqualTo(extremeMatch);
    assertThat(capped.find(extreme, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
  }

  @Test
  void eventHeavyUnacceleratedNoMatchLosesCredit() {
    StartRegisterSearch search = search("\\b[a-z]{12,}\\b");
    InputScanner input = new StringInputScanner("ab ".repeat(12));
    assertThat(search.find(input, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.NO_MATCH);
    assertThat(search.creditForTesting())
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT - StartRegisterSearch.FALLBACK_COST);
  }

  @Test
  void acceleratedEventHeavySearchKeepsEarningCredit() {
    StartRegisterSearch search = search(" [0-9]{4,}");
    InputScanner input = new StringInputScanner("1111x 1x_".repeat(112).substring(0, 1000));
    assertThat(search.find(input, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.NO_MATCH);
    assertThat(search.searchEventsForTesting())
        .isGreaterThan(StartRegisterSearch.MAX_EVENTS_PER_SEARCH);
    assertThat(search.creditForTesting())
        .isEqualTo(StartRegisterSearch.INITIAL_CREDIT + StartRegisterSearch.HIT_GAIN);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void selectiveAsciiRangeEventHeavyRunsBackOff(boolean utf8) {
    StartRegisterSearch search = search("[A-Z][a-z]{4,}");
    String uninterrupted = "A".repeat(256);
    InputScanner input =
        utf8
            ? new Utf8InputScanner(uninterrupted.getBytes(UTF_8))
            : new StringInputScanner(uninterrupted);
    assertThat(search.startPolicy(input)).isEqualTo(AcceleratorPolicy.ASCII_RANGE);

    int callsBeforePause = StartRegisterSearch.INITIAL_CREDIT / StartRegisterSearch.MAX_EVENT_COST;
    for (int i = 0; i < callsBeforePause; i++) {
      assertThat(search.find(input, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.NO_MATCH);
      assertThat(search.searchEventsForTesting())
          .isGreaterThan(StartRegisterSearch.MAX_EVENTS_PER_SEARCH);
    }
    assertThat(search.find(input, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);

    // Events before a trailing restart() NO_MATCH exit also count toward backoff.
    StartRegisterSearch trailingMiss = search("[A-Z][a-z]{4,}");
    String denseThenGap = "A".repeat(200) + " " + "x".repeat(200);
    InputScanner gapInput =
        utf8
            ? new Utf8InputScanner(denseThenGap.getBytes(UTF_8))
            : new StringInputScanner(denseThenGap);
    for (int i = 0; i < callsBeforePause; i++) {
      assertThat(trailingMiss.find(gapInput, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.NO_MATCH);
      assertThat(trailingMiss.searchEventsForTesting())
          .isGreaterThan(StartRegisterSearch.MAX_EVENTS_PER_SEARCH);
    }
    assertThat(trailingMiss.find(gapInput, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
  }

  /** Near misses make the multi-literal scan back off, which leaves the search unaccelerated. */
  @ParameterizedTest
  @CsvSource({
    "(?i)bravo|aaaaaaaac, aaab_",
    "(?i)[0-9]*(?:alpha|bravo|charlie|delta|echoes), 1a _",
  })
  void eventHeavySearchWithMultiLiteralScanLosesCredit(String regex, String unit) {
    StartRegisterSearch search = search(regex);
    String text = unit.repeat(StartRegisterSearch.MAX_EVENTS_PER_SEARCH + 4);
    long quarantined = AdaptiveBackoff.pack(0, 0, text.length());
    for (InputScanner input :
        List.of(new StringInputScanner(text), new Utf8InputScanner(text.getBytes(UTF_8)))) {
      int credit = search.creditForTesting();

      assertThat(search.find(input, 0, quarantined)).isEqualTo(StartRegisterSearch.NO_MATCH);
      assertThat(search.creditForTesting()).isLessThan(credit);
    }
  }

  /** A scan for the initials {@code [A-D]} would be charged, and so is the literal scan. */
  @Test
  void eventHeavyStringSearchWithInitialsInARangeLosesCredit() {
    StartRegisterSearch search = search("(?:ALPHA|BRAVO|CHARLIE|DELTA)[0-9]+");
    String text = "ALPHA_".repeat(StartRegisterSearch.MAX_EVENTS_PER_SEARCH + 4);
    int credit = search.creditForTesting();

    assertThat(
            search.find(new StringInputScanner(text), 0, AdaptiveBackoff.pack(0, 0, text.length())))
        .isEqualTo(StartRegisterSearch.NO_MATCH);
    assertThat(search.creditForTesting()).isLessThan(credit);
  }

  /** Searches with a scan for these first characters are exempt, and so is the literal scan. */
  @ParameterizedTest
  @CsvSource({
    "(?:delta|bravo)[0-9]+, delta_",
    "(?iu)москва|казань, моск_",
    "[0-9]*(?:Москва|Казань), 1Моск_",
  })
  void eventHeavySearchWithSelectiveFirstCharactersKeepsCredit(String regex, String unit) {
    StartRegisterSearch search = search(regex);
    String text = unit.repeat(StartRegisterSearch.MAX_EVENTS_PER_SEARCH + 4);
    for (InputScanner input :
        List.of(new StringInputScanner(text), new Utf8InputScanner(text.getBytes(UTF_8)))) {
      int credit = search.creditForTesting();
      long quarantined = AdaptiveBackoff.pack(0, 0, input.length());

      assertThat(search.find(input, 0, quarantined)).isEqualTo(StartRegisterSearch.NO_MATCH);
      assertThat(search.searchEventsForTesting())
          .isGreaterThan(StartRegisterSearch.MAX_EVENTS_PER_SEARCH);
      assertThat(search.creditForTesting()).isGreaterThan(credit);
    }
  }

  @Test
  void backoffPatternsAgreeWithReverseDfaAcrossStringAndUtf8() {
    String asciiSparse = ("ab cd ef gh ij kl mn op qr st ".repeat(8) + "abcdefghijkl ").repeat(24);
    String cyrSparse = ("аб вг де жз ий кл мн оп рс ту ".repeat(8) + "абвгдежзийкл ").repeat(24);
    String altSparse = ("bxyz cdef gijk ".repeat(100) + "Bravo ").repeat(20);
    assertAgrees("[A-Za-z]{8,13}", 0, asciiSparse);
    assertAgrees("\\b[A-Za-z]{12,}\\b", 0, asciiSparse);
    assertAgrees("(?U)\\b\\w{12,}\\b", 0, asciiSparse);
    assertAgrees("(?U)\\b\\w{12,}\\b", 0, cyrSparse);
    assertAgrees("(?i)alpha|bravo|charlie|delta|echo", 0, altSparse);
  }

  @Test
  void wideRowsCanGrowWithinTheCacheBudget() {
    String input = "z" + "a".repeat(1100);
    Pattern pattern = Pattern.compile(input + "|q" + wideClass(1450));
    StartRegisterSearch search = StartRegisterSearch.create(pattern.flatDfaProg(), null, null);

    assertThat(search.searchForTesting(new StringInputScanner(input), 0)).isEqualTo(input.length());
    assertThat(search.estimatedCacheBytes()).isLessThanOrEqualTo(DfaCacheBudget.CACHE_BYTE_BUDGET);
  }

  @Test
  void wideFrontiersConsumeTheBudgetAndAreReleasedOnReset() {
    String regex = "a[ab]{1000}c|q" + wideClass(1950);
    String wide = "a".repeat(1001) + "c";
    String shortMatch = "q" + Character.toString(0x11000);
    StartRegisterSearch search = search(regex);

    assertThat(search.find(new StringInputScanner(wide), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    long full = search.estimatedCacheBytes();
    assertThat(full).isLessThanOrEqualTo(DfaCacheBudget.CACHE_BYTE_BUDGET);
    assertThat(search.find(new StringInputScanner(shortMatch), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(shortMatch.length());
    assertThat(search.resetsForTesting()).isEqualTo(1);
    assertThat(search.estimatedCacheBytes()).isLessThan(full);

    assertAgrees(regex, 0, wide + " " + shortMatch);
  }

  @Test
  void reservedRowsLeaveRoomForGrowingFrontiers() {
    String regex = "a[ab]{830}c|q" + wideClass(1950);
    String input = "a".repeat(831) + "c";
    StartRegisterSearch search = search(regex);
    assertThat(search.find(new StringInputScanner(input), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(input.length());
    assertThat(search.estimatedCacheBytes()).isLessThanOrEqualTo(DfaCacheBudget.CACHE_BYTE_BUDGET);
  }

  @Test
  void registerEventsCanExhaustTheBudgetWithoutAddingStates() {
    // Prime enough states to leave only a small event budget.
    String primer = "z" + "a".repeat(1013);
    Prog prog = Pattern.compile(primer + "|q(?s:.)|r" + wideClass(1950)).flatDfaProg();
    StartRegisterSearch search = StartRegisterSearch.create(prog, null, null);
    assertThat(search.find(new StringInputScanner(primer), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(primer.length());
    String first = "q" + Character.toString(0x11000);
    assertThat(search.find(new StringInputScanner(first), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(first.length());
    int states = search.stateCount();

    // These code points reach the same state but each transition records its own register event.
    long result = 0;
    for (int i = 1; i < 3900; i++) {
      String input = "q" + Character.toString(0x11000 + i);
      result = search.find(new StringInputScanner(input), 0, AdaptiveBackoff.NEUTRAL);
      if (result == StartRegisterSearch.FALLBACK) {
        break;
      }
      assertThat(result).isEqualTo(input.length());
    }
    assertThat(result).isEqualTo(StartRegisterSearch.FALLBACK);
    assertThat(search.stateCount()).isEqualTo(states);
    assertThat(search.estimatedCacheBytes()).isLessThanOrEqualTo(DfaCacheBudget.CACHE_BYTE_BUDGET);
    assertThat(search.find(new StringInputScanner(first), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(first.length());
    assertThat(search.resetsForTesting()).isEqualTo(1);
  }

  private static String wideClass(int count) {
    StringBuilder members = new StringBuilder("[");
    for (int i = 0; i < count; i++) {
      members.appendCodePoint(0x11000 + i * 2);
    }
    return members.append(']').toString();
  }

  @Test
  void stateBudgetResetsTheCacheAndEventuallyStops() {
    // [ab]*a[ab]{13} after the x needs a state per window of the last 14 characters. Only the
    // attempt at the x stays live, so the registers keep its start and the search runs until the
    // state budget does.
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile("x[ab]*a[ab]{13}c").flatDfaProg(), null, null);
    StringBuilder input = new StringBuilder("x");
    Random random = new Random(1);
    for (int i = 0; i < 200_000; i++) {
      input.append(random.nextBoolean() ? 'a' : 'b');
    }
    InputScanner text = new StringInputScanner(input.toString());
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    assertThat(search.stateCount()).isEqualTo(StartRegisterSearch.MAX_STATES);
    for (int reset = 1; reset <= StartRegisterSearch.MAX_RESETS; reset++) {
      assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.FALLBACK);
      assertThat(search.resetsForTesting()).isEqualTo(reset);
    }
    // This find frees the cache and skips, and so do the next RESET_PAUSE finds.
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.SKIPPED);
    assertThat(search.stateCount()).isZero();
    assertThat(search.resetsForTesting()).isZero();
    for (int i = 0; i < StartRegisterSearch.RESET_PAUSE; i++) {
      assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.SKIPPED);
    }
    assertThat(search.find(text, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
  }

  @Test
  void answeredSearchesForgiveResets() {
    StartRegisterSearch search =
        StartRegisterSearch.create(Pattern.compile("x[ab]*a[ab]{13}c").flatDfaProg(), null, null);
    StringBuilder input = new StringBuilder("x");
    Random random = new Random(1);
    for (int i = 0; i < 200_000; i++) {
      input.append(random.nextBoolean() ? 'a' : 'b');
    }
    assertThat(search.find(new StringInputScanner(input.toString()), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.FALLBACK);
    InputScanner small = new StringInputScanner("xc");
    assertThat(search.find(small, 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(StartRegisterSearch.NO_MATCH);
    assertThat(search.resetsForTesting()).isEqualTo(1);
    for (int i = 1; i < StartRegisterSearch.RESET_DECAY; i++) {
      assertThat(search.find(small, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(StartRegisterSearch.NO_MATCH);
    }
    assertThat(search.resetsForTesting()).isZero();
  }

  @Test
  void unicodeWordBoundaryUsesTheWordnessOfNonAsciiInput() {
    // The € and Ü columns differ only in Unicode word-ness: \b holds after "foo" before €, not Ü.
    String input = "foo€ fooÜ";
    Pattern pattern = Pattern.compile("(?U)\\bfoo\\b");
    StartRegisterSearch search = search("(?U)\\bfoo\\b");
    assertThat(search.searchForTesting(new StringInputScanner(input), 0)).isEqualTo(3L);
    assertThat(search.searchForTesting(new StringInputScanner(input), 1))
        .isEqualTo(StartRegisterSearch.NO_MATCH);
    assertThat(matches(pattern.matcher(input))).containsExactly(3L);
    assertAgrees("(?U)\\bfoo\\b", 0, input);
  }

  @Test
  void nonAsciiInputLeavesAnEscapeAcceleratedState() {
    // [^ ]+ loops on ASCII with ' ' as the only escape, but é also starts the match of é.
    StartRegisterSearch search = search("[^ ]+é");
    assertThat(search.searchForTesting(new StringInputScanner("abé"), 0)).isEqualTo(3L);
    byte[] bytes = "abé".getBytes(UTF_8);
    assertThat(search.searchForTesting(new Utf8InputScanner(bytes), 0)).isEqualTo(4L);
    assertAgrees("[^ ]+é", 0, "abé");
    assertAgrees("[^ ]+é", 0, "abé xé ééé é");
  }

  @Test
  void unmodeledInstructionsFailClosed() {
    // Loop bodies that can match empty get a progress check, which the automaton doesn't model.
    // The flattened DFA program the Pattern passes in has none, so it is accepted.
    Pattern pattern = Pattern.compile("(?:a|b?)+c");
    Prog prog = pattern.prog();
    boolean hasProgressCheck = false;
    for (int i = 0; i < prog.size(); i++) {
      hasProgressCheck |= prog.opCode(i) == InstOp.OP_PROGRESS_CHECK;
    }
    assertThat(hasProgressCheck).isTrue();
    assertThat(StartRegisterSearch.create(prog, null, null)).isNull();
    assertThat(StartRegisterSearch.create(pattern.flatDfaProg(), null, null)).isNotNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"^ab", "ab$", "(?m)^ab", "a\\z", "ab\\Z", "\\Aab"})
  void unsupportedPatternsUseTheReverseDfa(String regex) {
    assertThat(Pattern.compile(regex).startRegisterSearch(new Pattern.ThreadCache())).isNull();
  }

  /**
   * Inner-literal narrowing (see {@code InnerLiteralActivationWorkTest}) lives in the forward DFA,
   * so longer literals keep the forward and reverse DFA.
   */
  @ParameterizedTest
  @ValueSource(strings = {"<<tag.*?>>", "record:[^\\r\\n;]*val=200"})
  void innerLiteralPatternsKeepTheForwardDfa(String regex) {
    assertThat(Pattern.compile(regex).startRegisterSearch(new Pattern.ThreadCache())).isNull();
  }

  @Test
  void usePatternAndResetKeepFindsCorrect() {
    Matcher matcher = Pattern.compile("[a-z]+").matcher("abc 123 def 456");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("abc");
    matcher.usePattern(Pattern.compile("[0-9]+"));
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("123");
    matcher.reset("zz 789");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("789");
    matcher.reset();
    matcher.region(4, 6);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("89");
  }

  private static StartRegisterSearch search(String regex) {
    StartRegisterSearch search =
        Pattern.compile(regex).startRegisterSearch(new Pattern.ThreadCache());
    assertThat(search).as(regex).isNotNull();
    return search;
  }

  private static int count(Pattern pattern) {
    Matcher matcher = pattern.matcher(PROSE);
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }

  private static void assertAgrees(String regex, int flags, String input) {
    assertAgrees(regex, flags, input, new Tally());
  }

  /** Direct searches run and answered (not fallen back) by {@link #assertSearchAgrees}. */
  private static final class Tally {
    int searches;
    int answered;

    double answeredFraction() {
      return (double) answered / searches;
    }
  }

  /**
   * Checks the search against find() without it, both directly and through the public API, for
   * String and UTF-8 input.
   */
  private static void assertAgrees(String regex, int flags, String input, Tally tally) {
    Pattern pattern;
    try {
      // Pin the ordinary path, so String find() runs the start-register search on long inputs too
      // when the pattern has a reverse-inner plan.
      pattern = Pattern.compileWithReverseInnerMinInput(regex, flags, Integer.MAX_VALUE);
    } catch (PatternSyntaxException e) {
      return;
    }
    Pattern reference = Pattern.compile(regex, flags, WITHOUT_START_REGISTER);
    byte[] bytes = input.getBytes(UTF_8);
    Utf8Input utf8 = Utf8Input.validated(bytes);

    List<Long> expected = matches(reference.matcher(input));
    assertThat(matches(pattern.matcher(input))).as("%s on %s", regex, input).isEqualTo(expected);
    List<Long> expectedUtf8 = matches(reference.matcher(utf8));
    assertThat(matches(pattern.matcher(utf8)))
        .as("%s on UTF-8 %s", regex, input)
        .isEqualTo(expectedUtf8);

    StartRegisterSearch search = pattern.startRegisterSearch(new Pattern.ThreadCache());
    if (search != null) {
      assertSearchAgrees(regex, search, new StringInputScanner(input), expected, false, tally);
      StartRegisterSearch utf8Search = pattern.startRegisterSearch(new Pattern.ThreadCache());
      assertSearchAgrees(regex, utf8Search, new Utf8InputScanner(bytes), expectedUtf8, true, tally);
    }
  }

  /** Replays a find() loop with the search, which may fall back but must not disagree. */
  private static void assertSearchAgrees(
      String regex,
      StartRegisterSearch search,
      InputScanner text,
      List<Long> expected,
      boolean utf8,
      Tally tally) {
    int from = 0;
    for (long match : expected) {
      long result = search.searchForTesting(text, from);
      tally.searches++;
      int start = (int) (match >>> 32);
      if (result <= StartRegisterSearch.HANDOFF) {
        // No match may start before the handoff position.
        assertThat(StartRegisterSearch.handoffPosition(result))
            .as("%s from %d", regex, from)
            .isBetween(from, start);
        tally.answered++;
      } else if (result != StartRegisterSearch.FALLBACK) {
        assertThat(result).as("%s from %d", regex, from).isEqualTo(match);
        tally.answered++;
      }
      int end = (int) match;
      // Matcher advances one UTF-16 unit on String input and one code point on UTF-8 input.
      from = end > start ? end : utf8 ? InputScanner.position(text.decodeForward(end)) : end + 1;
      if (from > text.length()) {
        return;
      }
    }
    long result = search.searchForTesting(text, from);
    tally.searches++;
    if (result <= StartRegisterSearch.HANDOFF) {
      assertThat(StartRegisterSearch.handoffPosition(result))
          .as("%s from %d", regex, from)
          .isBetween(from, text.length());
      tally.answered++;
    } else if (result != StartRegisterSearch.FALLBACK) {
      assertThat(result).as("%s from %d", regex, from).isEqualTo(StartRegisterSearch.NO_MATCH);
      tally.answered++;
    }
  }

  @Test
  void maximumPrescaledRowOffsetFitsBelowFlagBits() {
    assertThat((long) StartRegisterSearch.MAX_STATES * StartRegisterSearch.MAX_ROW)
        .isLessThan(StartRegisterSearch.START_ENTRY);
  }

  @Test
  void prescaledRowOffsetsMatchAcrossRestartSelfLoopAndNonAsciiPaths() {
    Tally tally = new Tally();
    String longFiller = ".".repeat(256);
    // Restart at the next space immediately after " 1x", then skip the filler after " 2x".
    assertAgrees(" [0-9]{4,}", 0, " 1x 2x" + longFiller + " 12345", tally);
    // The lazy dot loop can skip to the opening '<' of the closing tag.
    assertAgrees("(?s)<b>.*?</b>", 0, "<b>abc</b> ".repeat(4), tally);
    // The earlier a.*z attempt keeps the start of the b+ match in register 1 (MATCH1).
    assertAgrees("a.*z|b+", 0, "abbbb", tally);
    assertAgrees("<<tag.*?>>", 0, longFiller + "<<tag one>>" + longFiller + "<<tag two>>", tally);
    assertAgrees("<<tag.*?>>", 0, "<<tag start>>" + " ".repeat(64) + "<<tag next>>", tally);
    assertAgrees("[^ ]+", 0, "   alpha beta   gamma   ", tally);
    assertAgrees("(?:ab|a)+c|a+", 0, "   aaaa ababc aaba  ", tally);
    assertAgrees("\\b(?:é+|café|ü|alpha)\\b", 0, "café " + " ".repeat(64) + "ééé alpha ü", tally);
    assertThat(tally.answered).isGreaterThan(0);
  }

  private static List<Long> matches(Matcher matcher) {
    List<Long> matches = new ArrayList<>();
    while (matcher.find()) {
      matches.add(((long) matcher.start() << 32) | matcher.end());
    }
    return matches;
  }

  private static List<Long> matches(Utf8Matcher matcher) {
    List<Long> matches = new ArrayList<>();
    while (matcher.find()) {
      matches.add(((long) matcher.start() << 32) | matcher.end());
    }
    return matches;
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks that no search entry point does much more work than {@link Matcher#find()} on the same
 * pattern and input.
 *
 * <p>Each entry point has its own sequence of strategies. A strategy added to one sequence and not
 * the others leaves the others correct but slow, which no functional test notices. This compares
 * {@link WorkCounter} units instead of strategy names, so an entry point may answer with a
 * different engine as long as it doesn't cost more.
 */
@DisabledForCrosscheck("WorkCounter is an internal SafeRE API")
@Tag("work-counter")
class EntryPointWorkParityTest {

  private static final String FILLER = "the quick brown fox jumps over the lazy dog ";
  private static final int[] SIZES = {2_000, 20_000};

  /**
   * An entry point may do this many times the reference's work, plus {@link #SLACK} units.
   *
   * <p>This is below 2 so that an entry point that scans the whole input twice, for example by
   * running a prefilter whose answer it then ignores, fails. The worst ratio measured at the time
   * of writing was about 1.1, for the UTF-8 entry points on {@code (?i)\b(?:foo|bar|baz)\b}. UTF-8
   * entry points count bytes where {@link Matcher#find()} counts chars, which only differ on the
   * non-ASCII scenarios, and those measured within 1% of the reference.
   */
  private static final double FACTOR = 1.5;

  private static final int SLACK = 100;

  /**
   * Pattern and the suffix appended to the filler; an empty suffix gives an input with no match.
   */
  private record Scenario(String regex, String tail) {
    @Override
    public String toString() {
      String leading = tail.substring(0, tail.length() - tail.stripLeading().length());
      String shown =
          leading.length() > 8 ? "<" + leading.length() + " spaces>" + tail.stripLeading() : tail;
      return "/" + regex + "/" + (tail.isEmpty() ? " no match" : " + '" + shown + "'");
    }
  }

  /**
   * Reverse-inner literal searches with a match. {@code replaceAll} and {@code split} run the
   * search as {@link Matcher#find()} does; the UTF-8 and existence entry points don't (see {@link
   * #knownGaps}).
   */
  private static final List<Scenario> REVERSE_INNER_MATCHES =
      List.of(
          new Scenario("\\w+\\s*=\\s*\\d+", "key = 42"),
          new Scenario("[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+", "a.b@example.com"),
          new Scenario(
              "(?i)(?s)\\s*\\n*(?:<block>|\\[block\\])\\s*\\n?renderElement\\(.*?\\)\\s*\\n?"
                  + "(?:</block>|\\[/block\\])",
              "\n<block>\nrenderElement(id=1)\n</block>\n"));

  private static final List<Scenario> SCENARIOS =
      List.of(
          new Scenario("hello", ""),
          new Scenario("hello", "hello"),
          new Scenario("https://", ""),
          new Scenario("https://", "https://"),
          new Scenario(";", ""),
          new Scenario(";", ";"),
          new Scenario("[0-9]", ""),
          new Scenario("[0-9]+", ""),
          new Scenario("(?i)\\b(?:foo|bar|baz)\\b", ""),
          new Scenario("(?i)\\b(?:foo|bar|baz)\\b", " bar"),
          new Scenario("apple|banana|cherry", ""),
          new Scenario("(?:foo|fax)$", ""),
          new Scenario("(?:foo|fax)$", " foo"),
          new Scenario("\\s*(?:foo|fax)\\z", ""),
          new Scenario("\\s*(?:foo|fax)\\z", " foo"),
          new Scenario("(?i)\\s*(?:foo|fax)$", ""),
          new Scenario("^GET [^ ]+", ""),
          new Scenario("\\s*# noqa", ""),
          new Scenario("\\s*# noqa", "  # noqa"),
          // The inner candidate fails verification after a long leading run.
          new Scenario("\\s*# noqa[0-9]", " ".repeat(20_000) + "# noqaX"),
          new Scenario("foo.*bar.*[0-9]$", ""),
          new Scenario("a*[bc]d", ""),
          new Scenario("é[ab]+c", ""),
          new Scenario("é[ab]+c", "éabc"),
          new Scenario("(x?)*Q", ""),
          new Scenario("[a-z]+foo$", ""),
          // FindPlan shapes: a wide leading expansion whose literal search subsumes the reject
          // prefilter, on a single long line, and a start literal that precedes the reject.
          new Scenario(".*error: \\w+", ""),
          new Scenario(".*error: \\w+", "error: disk"),
          new Scenario("[^\\n]*error: \\w+", "error: -"),
          new Scenario("status=3\\d\\d took=(\\d+)ms", ""),
          new Scenario("status=3\\d\\d took=(\\d+)ms", "status=302 took=5ms"),
          // A reverse-inner literal search, which find() runs before its ordinary path, on an
          // input without its literal; the matching ones are in REVERSE_INNER_MATCHES.
          new Scenario("\\w+\\s*=\\s*\\d+", ""),
          REVERSE_INNER_MATCHES.get(0),
          REVERSE_INNER_MATCHES.get(1),
          REVERSE_INNER_MATCHES.get(2));

  /** Entry points that stop at the first match, compared with one {@link Matcher#find()}. */
  private static final Map<String, BiConsumer<Pattern, String>> FIRST_MATCH =
      Map.of(
          "Utf8Matcher.find",
          (p, s) -> consume(p.matcher(utf8(s)).find()),
          "Pattern.find(Utf8Input)",
          (p, s) -> consume(p.find(utf8(s))),
          "asPredicate",
          (p, s) -> consume(p.asPredicate().test(s)),
          "replaceFirst",
          (p, s) -> consume(p.matcher(s).replaceFirst("X")));

  /** Entry points that visit every match, compared with a {@link Matcher#find()} loop. */
  private static final Map<String, BiConsumer<Pattern, String>> ALL_MATCHES =
      Map.of(
          "replaceAll",
          (p, s) -> consume(p.matcher(s).replaceAll("X")),
          "split",
          (p, s) -> consume(p.split(s)));

  /**
   * Known gaps, keyed by {@code scenario + " " + entry point}. Each is expected to exceed the
   * bound, so fixing one fails the test until its entry is removed.
   */
  private static final Map<String, String> KNOWN_GAPS = knownGaps();

  private static Map<String, String> knownGaps() {
    // find(), replaceAll and split on String input run the reverse-inner search; the UTF-8 and
    // existence entry points never have, so they scan these inputs with the reject prefilter and
    // the DFA, about twice find()'s work.
    String reverseInnerStringOnly =
        "the reverse-inner search runs for String find(), replaceAll and split only";
    Map<String, String> gaps = new HashMap<>();
    for (Scenario scenario : REVERSE_INNER_MATCHES) {
      for (String entryPoint :
          List.of("Utf8Matcher.find", "Pattern.find(Utf8Input)", "asPredicate")) {
        gaps.put(scenario + " " + entryPoint, reverseInnerStringOnly);
      }
    }
    return Map.copyOf(gaps);
  }

  @Test
  void noEntryPointDoesMuchMoreWorkThanFind() {
    List<String> failures = new ArrayList<>();
    for (Scenario scenario : SCENARIOS) {
      Pattern pattern = Pattern.compile(scenario.regex());
      for (int size : SIZES) {
        String input = FILLER.repeat(size / FILLER.length()) + scenario.tail();
        long find = work(() -> consume(pattern.matcher(input).find()));
        long findAll = work(() -> findAll(pattern, input));
        FIRST_MATCH.forEach(
            (name, op) -> check(failures, scenario, size, name, find, pattern, input, op));
        ALL_MATCHES.forEach(
            (name, op) -> check(failures, scenario, size, name, findAll, pattern, input, op));
      }
    }
    assertThat(failures).isEmpty();
  }

  /**
   * A pattern and the unit repeated to build an input in which a match starts every few characters.
   */
  private record DenseScenario(String regex, String unit) {
    String input(int size) {
      return unit.repeat(size / unit.length());
    }

    @Override
    public String toString() {
      return "/" + regex + "/ dense '" + unit.replace("\r", "\\r").replace("\n", "\\n") + "'";
    }
  }

  /**
   * Scenarios with a match every 4 to 9 characters. The per-match cost dominates them, so they show
   * an entry point that runs more DFA passes per match than {@link Matcher#find()}, which the
   * sparse scenarios above cannot see.
   */
  private static final List<DenseScenario> DENSE_SCENARIOS =
      List.of(
          new DenseScenario("(?m)^\\w+$", "abcdefg\n"),
          new DenseScenario("(?m)^[a-z]+", "abcdefg\n"),
          new DenseScenario("(?m)\\w+$", "abcdefg\n"),
          new DenseScenario("\\b\\w+\\b", "the quick brown fox jumps over the lazy dog "),
          new DenseScenario("[a-z]+\\b", "the quick brown fox jumps over the lazy dog "),
          new DenseScenario("\\w+=\\w+", "k1=v12, "),
          new DenseScenario("[,;]\\s*", "k1=v12, "),
          new DenseScenario("\\w+\\s*=\\s*\\d+", "k1 = 12, "));

  /** The loops over every match in a dense input, including the lazy split stream. */
  private static final Map<String, BiConsumer<Pattern, String>> DENSE_LOOPS =
      Map.of(
          "find loop",
          EntryPointWorkParityTest::findAll,
          "replaceAll",
          (p, s) -> consume(p.matcher(s).replaceAll("X")),
          "split",
          (p, s) -> consume(p.split(s)),
          "splitAsStream",
          (p, s) -> consume(p.splitAsStream(s).count()));

  /**
   * A forward DFA pass reads each character about once, as does a reverse pass over the matches.
   * Two passes per match therefore stay under this many units per input character, and a third pass
   * over the matches exceeds it.
   */
  private static final double TWO_PASS_UNITS_PER_CHAR = 2.5;

  @Test
  void denseMatchLoopsRunAtMostTwoDfaPassesPerMatch() {
    List<String> failures = new ArrayList<>();
    for (DenseScenario scenario : DENSE_SCENARIOS) {
      Pattern pattern = Pattern.compile(scenario.regex());
      for (int size : SIZES) {
        String input = scenario.input(size);
        DENSE_LOOPS.forEach((name, op) -> {
          long actual = work(() -> op.accept(pattern, input));
          if (actual > TWO_PASS_UNITS_PER_CHAR * input.length() + SLACK) {
            failures.add(
                String.format(
                    "%s %s at %d chars: %d units, more than two passes per match",
                    scenario, name, input.length(), actual));
          }
        });
      }
    }
    assertThat(failures).isEmpty();
  }

  @Test
  void denseMatchLoopsDoNoMoreWorkThanFind() {
    List<String> failures = new ArrayList<>();
    for (DenseScenario scenario : DENSE_SCENARIOS) {
      Pattern pattern = Pattern.compile(scenario.regex());
      for (int size : SIZES) {
        String input = scenario.input(size);
        long findAll = work(() -> findAll(pattern, input));
        DENSE_LOOPS.forEach((name, op) -> {
          long actual = work(() -> op.accept(pattern, input));
          if (actual > FACTOR * findAll + SLACK) {
            failures.add(
                String.format(
                    "%s %s at %d chars: %d units against %d for the find() loop",
                    scenario, name, input.length(), actual, findAll));
          }
        });
      }
    }
    assertThat(failures).isEmpty();
  }

  /**
   * {@code replaceAll} and {@code split} choose start candidates with the same String start
   * accelerator as {@link Matcher#find()}, including literal prefixes, whose dedicated scan is much
   * faster than {@link String#indexOf(String, int)} for a single character.
   */
  @Test
  void loopsUseTheFindStartAccelerator() {
    String[][] cases = {
      {"\\{([^}]+)\\}", "{ab} x "},
      {"<[^>]*>", "<p>value</p> "},
      {"(?i)fox\\w+", "the quick brown FOXES jumps "},
      {"\\s*# noqa[0-9]", "x = 1  # noqa1\n"},
    };
    for (String[] c : cases) {
      Pattern pattern = Pattern.compile(c[0]);
      String input = c[1].repeat(SIZES[0] / c[1].length());
      long find = startScans(() -> findAll(pattern, input));
      assertThat(find).as("%s: find() must use a start accelerator", c[0]).isPositive();
      assertThat(startScans(() -> consume(pattern.matcher(input).replaceAll("X"))))
          .as("%s replaceAll", c[0])
          .isEqualTo(find);
      assertThat(startScans(() -> consume(pattern.split(input))))
          .as("%s split", c[0])
          .isEqualTo(find);
    }
  }

  private static long startScans(Runnable task) {
    task.run(); // Prepare lazy engines outside the counted operation.
    return WorkCounter.countStartAccelerationForTesting(task).calls();
  }

  @Test
  void referenceWorkIncludesForwardDfaTraversal() {
    Pattern pattern =
        Pattern.compile(
            "[0-9]+",
            0,
            EnginePathOptions.builder()
                .charClassMatchFastPaths(false)
                .startAcceleration(false)
                .shiftDfa(false)
                .build());
    for (int size : SIZES) {
      String input = FILLER.repeat(size / FILLER.length());
      Runnable search = () -> assertThat(pattern.matcher(input).find()).isFalse();
      long reference = work(search);
      long dfaSteps = WorkCounter.countForwardDfaStepsForTesting(search);

      assertThat(dfaSteps)
          .as("the reference must exercise the DFA")
          .isGreaterThanOrEqualTo(input.length());
      assertThat(reference)
          .as("reference work must include DFA steps")
          .isGreaterThanOrEqualTo(dfaSteps);
    }
  }

  @Test
  void guardedGapEntryPointsAvoidScanningDensePrefixCandidates() {
    String regex = "record:[^\\r\\n;]*val=200";
    String noise = "record:x;";
    for (int size : SIZES) {
      String input = noise.repeat(size / noise.length()) + "record:target_val=200";
      Pattern pattern = Pattern.compile(regex);
      Pattern forwardOnly =
          Pattern.compile(regex, 0, EnginePathOptions.builder().literalFastPaths(false).build());
      assertThat(
              WorkCounter.countForwardDfaStepsForTesting(
                  () -> consume(forwardOnly.matcher(input).find())))
          .as("the control must scan the dense prefix candidates")
          .isGreaterThan(input.length() / 4L);

      BiConsumer<String, Runnable> check =
          (name, task) -> {
            task.run(); // Prepare lazy engines outside the counted operation.
            long steps = WorkCounter.countForwardDfaStepsForTesting(task);
            assertThat(steps)
                .as("%s must narrow the guarded gap at %d chars", name, input.length())
                .isLessThan(input.length() / 16L);
          };
      check.accept("Matcher.find", () -> consume(pattern.matcher(input).find()));
      FIRST_MATCH.forEach(
          (name, operation) -> check.accept(name, () -> operation.accept(pattern, input)));
      ALL_MATCHES.forEach(
          (name, operation) -> check.accept(name, () -> operation.accept(pattern, input)));
    }
  }

  private static void check(
      List<String> failures,
      Scenario scenario,
      int size,
      String entryPoint,
      long reference,
      Pattern pattern,
      String input,
      BiConsumer<Pattern, String> op) {
    long actual = work(() -> op.accept(pattern, input));
    boolean withinBound = actual <= FACTOR * reference + SLACK;
    String key = scenario + " " + entryPoint;
    String gap = KNOWN_GAPS.get(key);
    if (gap == null && !withinBound) {
      failures.add(
          String.format(
              "%s at %d chars: %d units against %d for find()", key, size, actual, reference));
    } else if (gap != null && withinBound && size == SIZES[SIZES.length - 1]) {
      failures.add(
          String.format(
              "%s at %d chars is now within bounds (%d units against %d); remove its known gap: %s",
              key, size, actual, reference, gap));
    }
  }

  private static long work(Runnable task) {
    task.run(); // Build lazily prepared engines outside the measurement.
    // Direct scanners record ordinary units; the DFA's ASCII loop records separate steps.
    return WorkCounter.countWithForwardDfaStepsForTesting(task);
  }

  private static void findAll(Pattern pattern, String input) {
    Matcher matcher = pattern.matcher(input);
    while (matcher.find()) {
      // Visit every match.
    }
  }

  private static Utf8Input utf8(String s) {
    return Utf8Input.trusted(s.getBytes(UTF_8));
  }

  private static void consume(Object unused) {}
}

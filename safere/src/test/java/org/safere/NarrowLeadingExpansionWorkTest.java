// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks single-search linear work scaling for narrow {@code LeadingExpansion} start accelerators.
 *
 * <p>Without a per-search watermark, re-entering an accelerated start state inside a long run of
 * the leading class repeatedly scans forward to the same inner hit and walks backward to the
 * current position, turning a single search quadratic under bounded quarantine windows.
 */
@DisabledForCrosscheck("uses SafeRE work counters and engine options")
@Tag("work-counter")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class NarrowLeadingExpansionWorkTest {
  // Reach well past AcceleratorPolicy.LEADING_EXPANSION.maxQuarantineWindow() (65,536) so
  // repeated post-quarantine scans would show super-linear growth.
  private static final int[] SIZES = {16_384, 65_536, 262_144, 1_048_576};
  private static final Utf8Input UTF8_REPLACEMENT = Utf8Input.trusted("X".getBytes(UTF_8));

  private enum Operation {
    STRING_FIND,
    UTF8_FIND,
    STRING_REGION_FIND,
    UTF8_REGION_FIND,
    STRING_REPLACE_ALL,
    UTF8_REPLACE_ALL,
    STRING_SPLIT,
    STRING_PREDICATE,
    UTF8_EXISTS
  }

  private record Scenario(
      String label,
      String regex,
      String prefix,
      String unit,
      String suffix,
      boolean expectMatch,
      EnginePathOptions options,
      List<Operation> operations) {
    @Override
    public String toString() {
      return label + " /" + regex + "/";
    }
  }

  private static Stream<Arguments> scenarios() {
    EnginePathOptions def = EnginePathOptions.allEnabled();
    EnginePathOptions noSrs = EnginePathOptions.builder().startRegister(false).build();
    List<Operation> allOps = List.of(Operation.values());
    List<Operation> findAndExists =
        List.of(
            Operation.STRING_FIND,
            Operation.UTF8_FIND,
            Operation.STRING_PREDICATE,
            Operation.UTF8_EXISTS);
    List<Operation> finds = List.of(Operation.STRING_FIND, Operation.UTF8_FIND);
    List<Operation> regionsAndReplace =
        List.of(
            Operation.STRING_REGION_FIND, Operation.UTF8_REGION_FIND, Operation.STRING_REPLACE_ALL);

    List<Scenario> scenarios =
        List.of(
            new Scenario(
                "email-match", "[a-z]*@example\\.com", "", "a", "@example.com", true, def, allOps),
            new Scenario(
                "email-match-dfa",
                "[a-z]*@example\\.com",
                "",
                "a",
                "@example.com",
                true,
                noSrs,
                finds),
            new Scenario("email-nomatch", "[a-z]*@example\\.com", "", "a", "", false, def, allOps),
            new Scenario(
                "email-nomatch-dfa", "[a-z]*@example\\.com", "", "a", "", false, noSrs, finds),
            new Scenario(
                "email-multiline-dollar",
                "(?m)[a-z]*@example\\.com$",
                "",
                "a",
                "@example.com",
                true,
                def,
                finds),
            new Scenario(
                "email-lazy",
                "[a-z]*?@example\\.com",
                "",
                "a",
                "@example.com",
                true,
                def,
                regionsAndReplace),
            new Scenario(
                "email-capture",
                "([a-z]*)@example\\.com",
                "",
                "a",
                "@example.com",
                true,
                def,
                regionsAndReplace),
            new Scenario(
                "email-nonascii",
                "[a-z\\u00e9]*@example\\.com",
                "",
                "é",
                "@example.com",
                true,
                def,
                regionsAndReplace),
            new Scenario(
                "email-nonascii-dfa",
                "[a-z\\u00e9]*@example\\.com",
                "",
                "é",
                "@example.com",
                true,
                noSrs,
                finds),
            new Scenario(
                "email-handoff-match",
                "[a-z]*@example\\.com[0-9]",
                "a".repeat(1200) + "@example.comX",
                "a",
                "@example.com1",
                true,
                def,
                findAndExists),
            new Scenario(
                "email-failed-inner-nomatch",
                "[a-z]*@example\\.com[0-9]",
                "@example.comX",
                "a",
                "@example.comX",
                false,
                def,
                findAndExists),
            new Scenario(
                "word-boundary-plus-nomatch",
                "\\b[a-z]+@example\\.com",
                "1",
                "a",
                "@example.com",
                false,
                def,
                finds));

    return scenarios.stream()
        .flatMap(scenario -> scenario.operations().stream().map(op -> Arguments.of(scenario, op)));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("scenarios")
  void narrowLeadingExpansionStaysLinear(Scenario scenario, Operation operation) {
    Pattern pattern = Pattern.compile(scenario.regex(), 0, scenario.options());
    assertThat(pattern.stringStartAccelerator())
        .as("narrow String LeadingExpansion for %s", scenario.regex())
        .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
    assertThat(pattern.utf8StartAccelerator())
        .as("narrow UTF-8 LeadingExpansion for %s", scenario.regex())
        .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);
    assertThat(pattern.findPlan().wideLeadingExpansion()).isFalse();

    long previousWork = 0;
    for (int size : SIZES) {
      String input = scenario.prefix() + scenario.unit().repeat(size) + scenario.suffix();
      Runnable task = task(pattern, input, scenario.expectMatch(), operation);
      task.run(); // Warm lazy engines outside measurement.
      long work = WorkCounter.countWithForwardDfaStepsForTesting(task);
      long inputUnits = isUtf8(operation) ? input.getBytes(UTF_8).length : input.length();

      assertThat(work).as("counted work at size=%d", size).isPositive();
      assertThat(work)
          .as("linear work bound at size=%d (inputUnits=%d)", size, inputUnits)
          .isLessThanOrEqualTo(20L * inputUnits + 128);
      if (previousWork > 0) {
        long bound = 6 * previousWork + 32;
        assertThat(work)
            .as("4x growth from %d units to %d at size=%d", previousWork, work, size)
            .isLessThanOrEqualTo(bound);
      }
      previousWork = work;
    }
  }

  @Test
  void sparseGapsAfterFailedCandidateStillAccelerateInDfa() {
    EnginePathOptions noSrs = EnginePathOptions.builder().startRegister(false).build();
    Pattern pattern = Pattern.compile("[a-z]*@example\\.com[0-9]", 0, noSrs);
    String input = "a@example.comX" + "!".repeat(65_536) + "a@example.com1";

    Matcher stringMatcher = pattern.matcher(input);
    assertThat(stringMatcher.find()).isTrue();
    stringMatcher.reset();
    long stringDfaSteps =
        WorkCounter.countForwardDfaStepsForTesting(() -> assertThat(stringMatcher.find()).isTrue());
    assertThat(stringDfaSteps).isLessThan(1_000);

    Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
    Utf8Matcher utf8Matcher = pattern.matcher(utf8);
    assertThat(utf8Matcher.find()).isTrue();
    utf8Matcher.reset();
    long utf8DfaSteps =
        WorkCounter.countForwardDfaStepsForTesting(() -> assertThat(utf8Matcher.find()).isTrue());
    assertThat(utf8DfaSteps).isLessThan(1_000);
  }

  private static boolean isUtf8(Operation operation) {
    return switch (operation) {
      case UTF8_FIND, UTF8_REGION_FIND, UTF8_REPLACE_ALL, UTF8_EXISTS -> true;
      default -> false;
    };
  }

  private static Runnable task(
      Pattern pattern, String input, boolean expectMatch, Operation operation) {
    return switch (operation) {
      case STRING_FIND ->
          () -> {
            Matcher matcher = pattern.matcher(input);
            assertThat(matcher.find()).isEqualTo(expectMatch);
          };
      case UTF8_FIND -> {
        Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
        yield () -> {
          Utf8Matcher matcher = pattern.matcher(utf8);
          assertThat(matcher.find()).isEqualTo(expectMatch);
        };
      }
      case STRING_REGION_FIND -> {
        String padded = "!" + input + "!";
        yield () -> {
          Matcher matcher = pattern.matcher(padded).region(1, 1 + input.length());
          assertThat(matcher.find()).isEqualTo(expectMatch);
        };
      }
      case UTF8_REGION_FIND -> {
        byte[] padded = ("!" + input + "!").getBytes(UTF_8);
        Utf8Input utf8 = Utf8Input.trusted(padded);
        yield () -> {
          Utf8Matcher matcher = pattern.matcher(utf8).region(1, padded.length - 1);
          assertThat(matcher.find()).isEqualTo(expectMatch);
        };
      }
      case STRING_REPLACE_ALL ->
          () -> {
            String replaced = pattern.matcher(input).replaceAll("X");
            assertThat(replaced.equals(input)).isEqualTo(!expectMatch);
          };
      case UTF8_REPLACE_ALL -> {
        Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
        yield () -> {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          pattern.matcher(utf8).replaceAll(out::write, UTF8_REPLACEMENT);
          assertThat(out.toString(UTF_8).equals(input)).isEqualTo(!expectMatch);
        };
      }
      case STRING_SPLIT ->
          () -> {
            String[] parts = pattern.split(input, -1);
            assertThat(parts.length).isEqualTo(expectMatch ? 2 : 1);
          };
      case STRING_PREDICATE ->
          () -> assertThat(pattern.asPredicate().test(input)).isEqualTo(expectMatch);
      case UTF8_EXISTS -> {
        Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
        yield () -> assertThat(pattern.find(utf8)).isEqualTo(expectMatch);
      }
    };
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Verifies DFA group-zero bounds on nullable-loop programs ({@code prog.numLoopRegs() > 0}), exact
 * empty-stop priority parity, deferred inner-capture resolution, diagnostics, and linear work
 * scaling.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("asserts SafeRE DFA routing, diagnostics, exact-engine parity, and work")
class NullableLoopDfaGroupZeroTest {

  private static final EnginePathOptions EXACT_OPTIONS =
      EnginePathOptions.builder()
          .dfa(false)
          .onePass(false)
          .shiftDfa(false)
          .literalFastPaths(false)
          .charClassMatchFastPaths(false)
          .keywordAlternationFastPath(false)
          .startAcceleration(false)
          .build();

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void siblingNullableLoopsAllocateLinearlyDuringDfaCompilation()
      throws ReflectiveOperationException {
    Object bean =
        Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean")
            .invoke(null);
    Class<?> type = Class.forName("com.sun.management.ThreadMXBean");
    Assumptions.assumeTrue(type.isInstance(bean));
    Assumptions.assumeTrue(
        (Boolean) type.getMethod("isThreadAllocatedMemorySupported").invoke(bean));
    type.getMethod("setThreadAllocatedMemoryEnabled", boolean.class).invoke(bean, true);
    Method allocated = type.getMethod("getThreadAllocatedBytes", long.class);
    long thread = Thread.currentThread().threadId();

    for (String loop : List.of("(?:(a?)*b)", "(?:(a?){1,3}b)")) {
      Compiler.Prepared small =
          Compiler.prepare(Parser.parse(loop.repeat(256), ParseFlags.LIKE_PERL));
      Compiler.Prepared large =
          Compiler.prepare(Parser.parse(loop.repeat(1024), ParseFlags.LIKE_PERL));
      Compiler.compileForDfa(small, false);
      Compiler.compileForDfa(large, false);
      long before = (Long) allocated.invoke(bean, thread);
      Prog smallProg = Compiler.compileForDfa(small, false);
      long smallBytes = (Long) allocated.invoke(bean, thread) - before;
      before = (Long) allocated.invoke(bean, thread);
      Prog largeProg = Compiler.compileForDfa(large, false);
      long largeBytes = (Long) allocated.invoke(bean, thread) - before;
      assertThat(smallProg).isNotNull();
      assertThat(largeProg).isNotNull();
      assertThat(largeBytes).as("compiler allocation for %s", loop).isLessThan(6 * smallBytes);
    }
  }

  @Test
  void findAndLookingAtUseDfaBoundaryWithoutNullableLoopBypass() {
    List<String> regexes =
        List.of(
            "(a?)*y",
            "(?:(a)?)*X",
            "(?:ab||a)*",
            "(?:b?|a)*",
            "(?:a?b??){0,2}a",
            "(a?){1,3}b",
            "^(a?)*y",
            "(a?)*y$");
    List<String> inputs = List.of("xxaaayzz", "aaaaX", "aba", "ba", "baa", "aab", "aaay", "aaay");

    for (int i = 0; i < regexes.size(); i++) {
      String regex = regexes.get(i);
      String input = inputs.get(i);
      for (boolean utf8 : List.of(false, true)) {
        Pattern pattern = Pattern.compile(regex);
        assertThat(pattern.prog().numLoopRegs()).as(regex).isPositive();
        assertThat(pattern.dfaGroupZeroReliable()).as(regex).isTrue();

        List<OperationDiagnostics> events = new ArrayList<>();
        Pattern.setDiagnostics(
            new SafeReMatchDiagnostics() {
              @Override
              public void onOperationCompleted(OperationDiagnostics event) {
                events.add(event);
              }
            });

        if (utf8) {
          Utf8Input bytes = Utf8Input.trusted(input.getBytes(UTF_8));
          Utf8Matcher findMatcher = pattern.matcher(bytes);
          assertThat(findMatcher.find()).as("utf8 find /%s/ on %s", regex, input).isTrue();
          if (!regex.startsWith("^") || input.startsWith("a")) {
            Utf8Matcher lookMatcher = pattern.matcher(bytes);
            lookMatcher.lookingAt();
          }
        } else {
          Matcher findMatcher = pattern.matcher(input);
          assertThat(findMatcher.find()).as("string find /%s/ on %s", regex, input).isTrue();
          Matcher lookMatcher = pattern.matcher(input);
          lookMatcher.lookingAt();
        }
        Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);

        assertThat(events).isNotEmpty();
        for (OperationDiagnostics event : events) {
          assertThat(event.boundaryStrategy())
              .as("boundary for /%s/ utf8=%s op=%s", regex, utf8, event.operation())
              .isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.NONE);
          assertThat(event.strategyDecisions())
              .doesNotContain(
                  new StrategyDecision(
                      MatchStrategy.DFA,
                      StrategyDisposition.BYPASSED,
                      StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED));
        }
      }
    }
  }

  @Test
  void emptyStopPriorityCasesMatchExactEngine() {
    // Cases where an unguarded DFA (without empty-stop splitting) selects the wrong group-0 end
    // because a lower-priority consuming branch executes after an empty iteration.
    List<String[]> cases =
        List.of(
            new String[] {"(?:ab||a)*", "aba", "0", "2"},
            new String[] {"(?:ab||a)*", "abaa", "0", "2"},
            new String[] {"(?:ab||a)*", "abac", "0", "2"},
            new String[] {"(?:ab||a)+", "aba", "0", "2"},
            new String[] {"(?:aa||a)*", "aaa", "0", "2"},
            new String[] {"(?:b?|a)*", "ba", "0", "1"},
            new String[] {"(?:a?|ab)*a", "aaba", "0", "2"},
            new String[] {"(?:a?|b*)*", "aaab", "0", "3"},
            new String[] {"(?:|ab|a)*(?:b|ab)", "aabb", "0", "3"},
            new String[] {"(?:a??b?)*", "ba", "0", "1"},
            new String[] {"(?:a?b??){0,2}a", "baa", "0", "3"},
            new String[] {"(?:ab||a)*a", "abaa", "0", "3"});

    for (String[] tc : cases) {
      String regex = tc[0];
      String input = tc[1];
      int expectedStart = Integer.parseInt(tc[2]);
      int expectedEnd = Integer.parseInt(tc[3]);

      Pattern opt = Pattern.compile(regex);
      Pattern exact = Pattern.compile(regex, 0, EXACT_OPTIONS);
      assertThat(opt.prog().numLoopRegs()).as(regex).isPositive();
      assertThat(opt.dfaGroupZeroReliable()).as(regex).isTrue();

      Matcher om = opt.matcher(input);
      Matcher em = exact.matcher(input);
      assertThat(om.lookingAt()).as("lookingAt /%s/ on %s", regex, input).isTrue();
      assertThat(em.lookingAt()).isTrue();
      assertThat(om.start()).isEqualTo(expectedStart).isEqualTo(em.start());
      assertThat(om.end()).isEqualTo(expectedEnd).isEqualTo(em.end());

      om.reset();
      em.reset();
      assertThat(om.find()).as("find /%s/ on %s", regex, input).isTrue();
      assertThat(em.find()).isTrue();
      assertThat(om.start()).isEqualTo(expectedStart).isEqualTo(em.start());
      assertThat(om.end()).isEqualTo(expectedEnd).isEqualTo(em.end());

      Utf8Input u = Utf8Input.trusted(input.getBytes(UTF_8));
      Utf8Matcher um = opt.matcher(u);
      assertThat(um.find()).isTrue();
      assertThat(um.start()).isEqualTo(expectedStart);
      assertThat(um.end()).isEqualTo(expectedEnd);
    }
  }

  @Test
  void allMatcherOperationsAndCapturesAgreeWithExactEngine() {
    List<String> regexes =
        List.of(
            "(a?)*y",
            "((a?)*)y",
            "(a?)*",
            "(a?)+",
            "(a?)*?",
            "(?:(ab)||((a)))*a",
            "(?:(b?)|(a))*",
            "(?:(a?)|(ab))*a",
            "(?:(a??)(b?))*",
            "(?:(a?)(b??)){0,2}a",
            "(?:(|a){1,2})*b",
            "((a?)*)*y",
            "(?:(a?){1,3})b",
            "(?:(a?){2,3})?b",
            "^(a?)*y",
            "(a?)*y$",
            "(?m)(a?)*y$",
            "(a?)*\\b",
            "(a?\\b?)*X",
            "(a?)*\\Z",
            "(a?)*\\z",
            "(é?)*y",
            "((é?)*)Y\\b",
            "(?:(a?)*)(?:\\b|$)");
    List<String> inputs =
        List.of(
            "",
            "a",
            "y",
            "aba",
            "abaa",
            "aaba",
            "aabb",
            "baa",
            "xaaayz",
            "aaX zz aX",
            "aay\naay\r\n",
            "😀ééY\r\nY\r\n");

    for (String regex : regexes) {
      Pattern opt = Pattern.compile(regex);
      Pattern exact = Pattern.compile(regex, 0, EXACT_OPTIONS);
      assertThat(opt.prog().numLoopRegs()).as(regex).isPositive();
      assertThat(opt.dfaGroupZeroReliable()).as(regex).isTrue();

      for (String input : inputs) {
        // Repeated find() with group 0 only and with full inner captures.
        for (boolean readInner : List.of(false, true)) {
          Matcher om = opt.matcher(input);
          Matcher em = exact.matcher(input);
          while (true) {
            boolean o = om.find();
            boolean e = em.find();
            assertThat(o).as("find(%s) /%s/ on %s", readInner, regex, input).isEqualTo(e);
            if (!o) {
              break;
            }
            assertThat(om.start()).isEqualTo(em.start());
            assertThat(om.end()).isEqualTo(em.end());
            if (readInner) {
              for (int g = 1; g <= em.groupCount(); g++) {
                assertThat(om.start(g)).as("g%d start", g).isEqualTo(em.start(g));
                assertThat(om.end(g)).as("g%d end", g).isEqualTo(em.end(g));
              }
            }
          }
        }

        // find(int) from middle offset.
        if (input.length() >= 2) {
          int pos = input.length() / 2;
          Matcher om = opt.matcher(input);
          Matcher em = exact.matcher(input);
          assertThat(om.find(pos)).isEqualTo(em.find(pos));
          if (em.hasMatch()) {
            assertThat(om.start()).isEqualTo(em.start());
            assertThat(om.end()).isEqualTo(em.end());
            for (int g = 1; g <= em.groupCount(); g++) {
              assertThat(om.start(g)).isEqualTo(em.start(g));
              assertThat(om.end(g)).isEqualTo(em.end(g));
            }
          }
        }

        // lookingAt() + inner captures.
        {
          Matcher om = opt.matcher(input);
          Matcher em = exact.matcher(input);
          assertThat(om.lookingAt()).isEqualTo(em.lookingAt());
          if (em.hasMatch()) {
            assertThat(om.end()).isEqualTo(em.end());
            for (int g = 1; g <= em.groupCount(); g++) {
              assertThat(om.start(g)).isEqualTo(em.start(g));
              assertThat(om.end(g)).isEqualTo(em.end(g));
            }
          }
        }

        // replaceAll (group 0 and group 1) & split.
        assertThat(opt.matcher(input).replaceAll("<$0>"))
            .isEqualTo(exact.matcher(input).replaceAll("<$0>"));
        if (opt.numGroups() >= 1) {
          assertThat(opt.matcher(input).replaceAll("<$0:$1>"))
              .isEqualTo(exact.matcher(input).replaceAll("<$0:$1>"));
        }
        assertThat(opt.split(input, -1)).containsExactly(exact.split(input, -1));

        // Opaque and transparent regions.
        if (input.length() >= 3) {
          for (boolean transparent : List.of(false, true)) {
            Matcher om =
                opt.matcher(input).region(1, input.length() - 1).useTransparentBounds(transparent);
            Matcher em =
                exact
                    .matcher(input)
                    .region(1, input.length() - 1)
                    .useTransparentBounds(transparent);
            while (true) {
              boolean o = om.find();
              boolean e = em.find();
              assertThat(o).isEqualTo(e);
              if (!o) {
                break;
              }
              assertThat(om.start()).isEqualTo(em.start());
              assertThat(om.end()).isEqualTo(em.end());
              for (int g = 1; g <= em.groupCount(); g++) {
                assertThat(om.start(g)).isEqualTo(em.start(g));
                assertThat(om.end(g)).isEqualTo(em.end(g));
              }
            }
          }
        }

        // UTF-8 find + captures.
        Utf8Input bytes = Utf8Input.trusted(input.getBytes(UTF_8));
        Utf8Matcher uo = opt.matcher(bytes);
        Utf8Matcher ue = exact.matcher(bytes);
        while (true) {
          boolean o = uo.find();
          boolean e = ue.find();
          assertThat(o).isEqualTo(e);
          if (!o) {
            break;
          }
          assertThat(uo.start()).isEqualTo(ue.start());
          assertThat(uo.end()).isEqualTo(ue.end());
          for (int g = 1; g <= ue.groupCount(); g++) {
            assertThat(uo.start(g)).isEqualTo(ue.start(g));
            assertThat(uo.end(g)).isEqualTo(ue.end(g));
          }
        }
      }
    }
  }

  @Test
  void tightInstructionBudgetFailsClosed() {
    Compiler.Prepared prepared = Compiler.prepare(Pattern.compile("(?:ab||a)*").ast());
    Prog exact = Compiler.compileForDfa(prepared, false, true);
    assertThat(exact).isNotNull();
    // Budget smaller than empty-stop compilation fails closed and returns null.
    assertThat(Compiler.compileForDfa(prepared, false, true, exact.size() - 1)).isNull();
  }

  @Test
  void patternLevelBudgetFallbackUsesExistenceDfaAndEmitsBypassDecision() {
    int depth = 25;
    String regex = "(?:".repeat(depth) + "a?" + "|b?)*".repeat(depth) + "y";
    EnginePathOptions dfaAndExact =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .keywordAlternationFastPath(false)
            .startAcceleration(false)
            .shiftDfa(false)
            .onePass(false)
            .build();
    Pattern pattern = Pattern.compile(regex, 0, dfaAndExact);
    Pattern exact = Pattern.compile(regex, 0, EXACT_OPTIONS);

    assertThat(pattern.prog().numLoopRegs()).isPositive();
    assertThat(pattern.dfaGroupZeroReliable()).isFalse();
    assertThat(pattern.flatDfaProg().size())
        .isLessThanOrEqualTo(
            Pattern.EMPTY_STOP_DFA_MAX_INST_FACTOR * pattern.prog().size()
                + Pattern.EMPTY_STOP_DFA_MAX_INST_SLACK);

    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });

    assertThat(pattern.matcher("aby").matches()).isTrue();
    assertThat(events.getLast().boundaryStrategy()).isEqualTo(MatchStrategy.DFA);

    Matcher findMatcher = pattern.matcher("xxabyzz");
    assertThat(findMatcher.find()).isTrue();
    OperationDiagnostics findEvent = events.getLast();
    Matcher exactFind = exact.matcher("xxabyzz");
    assertThat(exactFind.find()).isTrue();
    assertThat(findMatcher.start()).isEqualTo(exactFind.start());
    assertThat(findMatcher.end()).isEqualTo(exactFind.end());
    assertThat(findEvent.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
    assertThat(findEvent.strategyDecisions())
        .contains(
            new StrategyDecision(
                MatchStrategy.DFA,
                StrategyDisposition.BYPASSED,
                StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED));

    Matcher lookMatcher = pattern.matcher("abyzz");
    assertThat(lookMatcher.lookingAt()).isTrue();
    OperationDiagnostics lookEvent = events.getLast();
    Matcher exactLook = exact.matcher("abyzz");
    assertThat(exactLook.lookingAt()).isTrue();
    assertThat(lookMatcher.end()).isEqualTo(exactLook.end());
    assertThat(lookEvent.boundaryStrategy()).isEqualTo(MatchStrategy.BIT_STATE);
    assertThat(lookEvent.strategyDecisions())
        .contains(
            new StrategyDecision(
                MatchStrategy.DFA,
                StrategyDisposition.BYPASSED,
                StrategyReason.EXACT_NULLABLE_LOOP_SEMANTICS_REQUIRED));
  }

  @Test
  void deeplyNestedNullableLoopsStayBoundedInProgramSize() {
    String deepAlt = "(?:(".repeat(600) + "a?" + ")|b?)*".repeat(600) + "y";
    Pattern altPattern = Pattern.compile(deepAlt);
    assertThat(altPattern.prog().numLoopRegs()).isPositive();
    assertThat(altPattern.dfaGroupZeroReliable()).isFalse();
    assertThat(altPattern.flatDfaProg().size()).isLessThanOrEqualTo(altPattern.prog().size() * 2);

    String deepCap = "(".repeat(300) + "a?" + ")*".repeat(300) + "y";
    Pattern capPattern = Pattern.compile(deepCap);
    assertThat(capPattern.prog().numLoopRegs()).isPositive();
    assertThat(capPattern.dfaGroupZeroReliable()).isFalse();
    assertThat(capPattern.flatDfaProg().size()).isLessThanOrEqualTo(capPattern.prog().size() * 2);
  }

  @Test
  void reverseInnerNullableLoopSearchAgreesWithExactEngine() {
    String regex = "(a*)*\\s*=";
    Pattern opt = Pattern.compile(regex);
    Pattern exact = Pattern.compile(regex, 0, EXACT_OPTIONS);
    assertThat(opt.prog().numLoopRegs()).isPositive();
    assertThat(opt.dfaGroupZeroReliable()).isTrue();
    assertThat(opt.reverseInnerSearch()).isNotNull();

    String input = "x".repeat(400) + "aaa  =z " + "y".repeat(400) + "= end";
    Matcher om = opt.matcher(input);
    Matcher em = exact.matcher(input);
    // Warm up bounds demand so reverse-inner runs directly.
    while (true) {
      boolean o = om.find();
      boolean e = em.find();
      assertThat(o).isEqualTo(e);
      if (!o) {
        break;
      }
      assertThat(om.start()).isEqualTo(em.start());
      assertThat(om.end()).isEqualTo(em.end());
      assertThat(om.start(1)).isEqualTo(em.start(1));
      assertThat(om.end(1)).isEqualTo(em.end(1));
    }
  }

  @Test
  @Tag("work-counter")
  void groupZeroFindScalesLinearlyAndDefersExactCaptureWorkToMatchedSlice() {
    Pattern pattern = Pattern.compile("(a?)*y");
    String small = "x".repeat(1024) + "aaay";
    String large = "x".repeat(4096) + "aaay";

    // Group-0 find scales linearly in input length and group(0) reads do zero additional work.
    Matcher smallMatcher = pattern.matcher(small);
    long smallWork =
        WorkCounter.countForTesting(() -> {
          assertThat(smallMatcher.find()).isTrue();
          assertThat(smallMatcher.start()).isEqualTo(1024);
          assertThat(smallMatcher.end()).isEqualTo(1028);
        });
    Matcher largeMatcher = pattern.matcher(large);
    long largeWork =
        WorkCounter.countForTesting(() -> {
          assertThat(largeMatcher.find()).isTrue();
          assertThat(largeMatcher.start()).isEqualTo(4096);
          assertThat(largeMatcher.end()).isEqualTo(4100);
        });
    assertThat(largeWork).isLessThan(smallWork * 6);

    // Group-0 access after find() performs zero additional engine work.
    assertThat(
            WorkCounter.countForTesting(() -> assertThat(largeMatcher.group()).isEqualTo("aaay")))
        .isZero();

    // Deferred group(1) resolution replays only the 4-char matched slice, independent of the
    // 4096-char prefix.
    long smallCapWork =
        WorkCounter.countForTesting(() -> assertThat(smallMatcher.group(1)).isEmpty());
    long largeCapWork =
        WorkCounter.countForTesting(() -> assertThat(largeMatcher.group(1)).isEmpty());
    assertThat(smallCapWork).isPositive();
    assertThat(largeCapWork).isEqualTo(smallCapWork);
  }
}

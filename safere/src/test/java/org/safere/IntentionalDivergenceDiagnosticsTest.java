// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("intentional-divergence diagnostics are SafeRE-specific")
class IntentionalDivergenceDiagnosticsTest {
  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void exhaustedFindNotificationSeesFinalStateAndPropagatesFailure() {
    Matcher matcher = Pattern.compile("").matcher("");
    assertThat(matcher.find()).isTrue();
    RuntimeException failure = new IllegalStateException("listener failed");
    Pattern.setDiagnostics(
        listener(divergence -> {
          assertThat(divergence).isEqualTo(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
          assertThat(matcher.hasMatch()).isFalse();
          assertThatThrownBy(matcher::group).isInstanceOf(IllegalStateException.class);
          throw failure;
        }));

    assertThatThrownBy(matcher::find).isSameAs(failure);
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertThat(matcher.find()).isFalse();
  }

  @ParameterizedTest
  @MethodSource("replacementCases")
  void replacementNotificationSeesFinalStateAcrossEngineAndApiPaths(
      String regex, String input, EnginePathOptions options, boolean functional, boolean first) {
    Pattern pattern = Pattern.compile(regex, 0, options);
    Matcher expected = pattern.matcher(input);
    replace(expected, functional, first);
    Matcher actual = pattern.matcher(input);
    RuntimeException failure = new IllegalStateException("listener failed");
    Pattern.setDiagnostics(
        listener(divergence -> {
          assertThat(divergence).isEqualTo(IntentionalDivergence.EXHAUSTED_EMPTY_MATCH);
          assertSameState(actual, expected);
          throw failure;
        }));

    assertThatThrownBy(() -> replace(actual, functional, first)).isSameAs(failure);
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertSameState(actual, expected);
    assertThat(actual.find()).isEqualTo(expected.find());
  }

  private static Stream<Arguments> replacementCases() {
    EnginePathOptions defaults = EnginePathOptions.builder().build();
    EnginePathOptions dfa =
        EnginePathOptions.builder()
            .literalFastPaths(false)
            .charClassMatchFastPaths(false)
            .shiftDfa(false)
            .onePass(false)
            .build();
    return Stream.of(
        Arguments.of("^$", "", defaults, false, false),
        Arguments.of("^$", "", defaults, false, true),
        Arguments.of("[ab]*", "ab", defaults, false, false),
        Arguments.of("[ab]*", "ab", dfa, false, false),
        Arguments.of("[ab]*", "ab", defaults, true, false));
  }

  @Test
  void usePatternNotificationSeesInstalledPatternAndPreservedGroupZero() {
    Matcher matcher = Pattern.compile("a+").matcher("ab");
    assertThat(matcher.find()).isTrue();
    Pattern replacement = Pattern.compile("(b)");
    RuntimeException failure = new IllegalStateException("listener failed");
    Pattern.setDiagnostics(
        listener(divergence -> {
          assertThat(divergence).isEqualTo(IntentionalDivergence.USE_PATTERN_GROUP_ZERO);
          assertThat(matcher.pattern()).isSameAs(replacement);
          assertThat(matcher.groupCount()).isEqualTo(1);
          assertThat(matcher.group()).isEqualTo("a");
          assertThat(matcher.group(1)).isNull();
          throw failure;
        }));

    assertThatThrownBy(() -> matcher.usePattern(replacement)).isSameAs(failure);
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(1)).isEqualTo("b");
  }

  @ParameterizedTest
  @MethodSource("syntaxFailures")
  void failedParseKeepsSyntaxErrorAndSuppressesNotificationFailure(
      String regex, Throwable failure) {
    PatternSyntaxException expected =
        catchThrowableOfType(PatternSyntaxException.class, () -> Pattern.compile(regex));
    assertThat(expected).isNotNull();
    Pattern.setDiagnostics(
        listener(divergence -> {
          if (failure instanceof RuntimeException runtime) {
            throw runtime;
          }
          throw (Error) failure;
        }));

    assertThatThrownBy(() -> Pattern.compile(regex))
        .isInstanceOfSatisfying(
            PatternSyntaxException.class,
            actual -> {
              assertThat(actual.getPattern()).isEqualTo(expected.getPattern());
              assertThat(actual.getIndex()).isEqualTo(expected.getIndex());
              assertThat(actual.getDescription()).isEqualTo(expected.getDescription());
              assertThat(actual.getSuppressed()).containsExactly(failure);
            });
  }

  private static Stream<Arguments> syntaxFailures() {
    return Stream.of("[a&&&&b]", "(?x)#\\Q\n[", "(?x)#\\Q\n[a&&&&b]")
        .flatMap(regex ->
            Stream.of(
                Arguments.of(regex, new IllegalStateException("listener failed")),
                Arguments.of(regex, new AssertionError("listener failed"))));
  }

  @Test
  void successfulParsePropagatesNotificationFailure() {
    RuntimeException failure = new IllegalStateException("listener failed");
    Pattern.setDiagnostics(
        listener(divergence -> {
          assertThat(divergence).isEqualTo(IntentionalDivergence.COMMENT_QUOTING);
          throw failure;
        }));

    assertThatThrownBy(() -> Pattern.compile("(?x)#\\Q\n.")).isSameAs(failure);
  }

  @Test
  void lazyAstReparseDoesNotReemitCommentQuotingDivergence() {
    List<IntentionalDivergence> seen = new ArrayList<>();
    Pattern.setDiagnostics(listener(seen::add));

    Pattern compiledWithListener =
        Pattern.compile(
            "(?x)#\\Q\n[a-z]+b", 0, EnginePathOptions.builder().startRegister(false).build());
    assertThat(seen).containsExactly(IntentionalDivergence.COMMENT_QUOTING);
    PatternAnalysis eagerAnalysis = compiledWithListener.analysis();

    seen.clear();
    assertThat(compiledWithListener.flatReverseDfaProg()).isNotNull();
    assertThat(compiledWithListener.matcher("123 xyb 456").find()).isTrue();
    assertThat(compiledWithListener.reverseInnerAnalysis()).isNotNull();
    assertThat(compiledWithListener.multiAnchor()).isNotNull();
    assertThat(compiledWithListener.startPlan()).isNotNull();
    assertThat(compiledWithListener.rejectPlan()).isNotNull();
    assertThat(seen).isEmpty();

    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    Pattern compiledWithoutListener =
        Pattern.compile(
            "(?x)#\\Q\n[a-z]+b", 0, EnginePathOptions.builder().startRegister(false).build());
    Pattern.setDiagnostics(listener(seen::add));

    assertThat(compiledWithoutListener.analysis()).isEqualTo(eagerAnalysis);
    assertThat(compiledWithoutListener.matcher("123 xyb 456").find()).isTrue();
    assertThat(compiledWithoutListener.flatReverseDfaProg()).isNotNull();
    assertThat(compiledWithoutListener.reverseInnerAnalysis()).isNotNull();
    assertThat(compiledWithoutListener.multiAnchor()).isNotNull();
    assertThat(compiledWithoutListener.startPlan()).isNotNull();
    assertThat(compiledWithoutListener.rejectPlan()).isNotNull();
    assertThat(compiledWithoutListener.ast()).isNotNull();
    assertThat(seen).isEmpty();
  }

  @Test
  void patternSetEmitsParseDiagnosticsOnceAndDefersFallbackCompilation() {
    List<IntentionalDivergence> seen = new ArrayList<>();
    List<Long> compiledPatternIds = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          void onIntentionalDivergence(IntentionalDivergence divergence) {
            seen.add(divergence);
          }

          @Override
          public void onPatternCompiled(PatternCompiledEvent event) {
            compiledPatternIds.add(event.pattern().patternId());
          }
        });

    PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    builder.add("(?x)#\\Q\n[a-z]+b");
    builder.add("(?x)#\\Q\n\\Xz");
    assertThat(seen)
        .containsExactly(
            IntentionalDivergence.COMMENT_QUOTING, IntentionalDivergence.COMMENT_QUOTING);
    assertThat(compiledPatternIds).isEmpty();

    seen.clear();
    PatternSet set = builder.compile();
    assertThat(seen).isEmpty();
    assertThat(compiledPatternIds).isEmpty();

    // Ordinary member runs on the DFA; only the exact-only member compiles lazily on first match.
    assertThat(set.match("123 xyb 456")).containsExactly(0);
    assertThat(seen).isEmpty();
    assertThat(set.cachedFallbackPattern(0)).isNull();
    assertThat(set.cachedFallbackPattern(1)).isNotNull();
    assertThat(compiledPatternIds).containsExactly(set.cachedFallbackPattern(1).patternId());

    // Repeated matching reuses the cached fallback pattern without recompiling or re-emitting.
    assertThat(set.match("e\u0301z")).containsExactly(1);
    assertThat(seen).isEmpty();
    assertThat(compiledPatternIds).hasSize(1);

    // Eliminated \X{0} members and forced DFA bailout also emit parse diagnostics only at add().
    seen.clear();
    compiledPatternIds.clear();
    PatternSet.Builder bailoutBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    bailoutBuilder.add("(?x)#\\Q\n\\X{0}");
    bailoutBuilder.add("(?x)#\\Q\nabc");
    assertThat(seen)
        .containsExactly(
            IntentionalDivergence.COMMENT_QUOTING, IntentionalDivergence.COMMENT_QUOTING);
    seen.clear();
    PatternSet bailoutSet = bailoutBuilder.compile(1);
    assertThat(seen).isEmpty();
    assertThat(compiledPatternIds).isEmpty();
    assertThat(bailoutSet.match("abc")).containsExactly(0, 1);
    assertThat(seen).isEmpty();
    assertThat(compiledPatternIds)
        .containsExactly(
            bailoutSet.cachedFallbackPattern(0).patternId(),
            bailoutSet.cachedFallbackPattern(1).patternId());

    // If onPatternCompiled throws during lazy compilation, the cache slot remains null and a later
    // call succeeds once the listener is cleared.
    RuntimeException failure = new IllegalStateException("compile listener failed");
    PatternSet.Builder failingBuilder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
    failingBuilder.add("\\X");
    PatternSet failingSet = failingBuilder.compile();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onPatternCompiled(PatternCompiledEvent event) {
            throw failure;
          }
        });
    assertThatThrownBy(() -> failingSet.match("a")).isSameAs(failure);
    assertThat(failingSet.cachedFallbackPattern(0)).isNull();
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    assertThat(failingSet.match("a")).containsExactly(0);
    assertThat(failingSet.cachedFallbackPattern(0)).isNotNull();
  }

  @Test
  void fallbackListenerCanMatchTheSameMemberWithoutRecompiling() {
    for (String member : List.of("\\X", "a")) {
      PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
      builder.add(member);
      PatternSet set = builder.compile(1);
      AtomicInteger events = new AtomicInteger();
      Pattern.setDiagnostics(
          new SafeReMatchDiagnostics() {
            @Override
            public void onPatternCompiled(PatternCompiledEvent event) {
              if (events.incrementAndGet() == 1) {
                assertThat(set.matches("a")).isTrue();
                assertThat(
                        CompletableFuture.supplyAsync(() -> set.matches("a"))
                            .orTimeout(5, TimeUnit.SECONDS)
                            .join())
                    .isTrue();
                assertThat(set.cachedFallbackPattern(0).patternId())
                    .isEqualTo(event.pattern().patternId());
              }
            }
          });
      assertThat(set.match("a")).containsExactly(0);
      assertThat(events.get()).isOne();
      Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
    }
  }

  private static SafeReMatchDiagnostics listener(Consumer<IntentionalDivergence> callback) {
    return new SafeReMatchDiagnostics() {
      @Override
      void onIntentionalDivergence(IntentionalDivergence divergence) {
        callback.accept(divergence);
      }
    };
  }

  private static void replace(Matcher matcher, boolean functional, boolean first) {
    if (functional) {
      matcher.replaceAll(match -> "-");
    } else if (first) {
      matcher.replaceFirst("-");
    } else {
      matcher.replaceAll("-");
    }
  }

  private static void assertSameState(Matcher actual, Matcher expected) {
    assertThat(actual.hasMatch()).isEqualTo(expected.hasMatch());
    if (expected.hasMatch()) {
      for (int group = 0; group <= expected.groupCount(); group++) {
        assertThat(actual.group(group)).isEqualTo(expected.group(group));
        assertThat(actual.start(group)).isEqualTo(expected.start(group));
        assertThat(actual.end(group)).isEqualTo(expected.end(group));
      }
    } else {
      assertThatThrownBy(actual::group).isInstanceOf(IllegalStateException.class);
    }
    assertThat(actual.appendTail(new StringBuilder()).toString())
        .isEqualTo(expected.appendTail(new StringBuilder()).toString());
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies lazy creation, {@link SoftReference} clearing and rematerialization, negative-analysis
 * memoization, atomic {@link OnePass} retrieval, and concurrent matching for the reverse DFA bundle
 * and {@link OnePass}.
 */
@DisabledForCrosscheck("inspects package-private Pattern soft-reference caches")
class DerivedArtifactCacheTest {

  private static final EnginePathOptions WITHOUT_START_REGISTER =
      EnginePathOptions.builder().startRegister(false).build();

  private static SoftReference<?> softRef(Object owner, String fieldName)
      throws ReflectiveOperationException {
    Field field = owner.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return (SoftReference<?>) field.get(owner);
  }

  private static Object cached(Object owner, String fieldName) throws ReflectiveOperationException {
    SoftReference<?> ref = softRef(owner, fieldName);
    return ref != null ? ref.get() : null;
  }

  private static void clearSoftRef(Object owner, String fieldName)
      throws ReflectiveOperationException {
    SoftReference<?> ref = softRef(owner, fieldName);
    assertThat(ref).as("%s on %s", fieldName, owner.getClass().getSimpleName()).isNotNull();
    ref.clear();
  }

  private static void clearIfPresent(Object owner, String fieldName)
      throws ReflectiveOperationException {
    SoftReference<?> ref = softRef(owner, fieldName);
    if (ref != null) {
      ref.clear();
    }
  }

  @Test
  void reverseDfaDoesNotForceDeferredForwardSetupAndSharesWhenLive() throws Exception {
    // Single-class patterns defer forwardDfaSetup; preparing the reverse DFA must not force it.
    Pattern deferredForward = Pattern.compile("[a-z]");
    Field forwardSetupField = Pattern.class.getDeclaredField("forwardDfaSetup");
    forwardSetupField.setAccessible(true);
    assertThat(forwardSetupField.get(deferredForward)).isNull();
    assertThat(softRef(deferredForward, "reverseDfaRef")).isNull();

    Prog revProg = deferredForward.flatReverseDfaProg();
    Dfa.Setup revSetup = deferredForward.reverseDfaSetup();
    assertThat(revProg).isNotNull();
    assertThat(revSetup).isNotNull();
    assertThat(forwardSetupField.get(deferredForward)).isNull();
    // Building forward setup while reverse setup is live reuses it.
    assertThat(deferredForward.forwardDfaSetup()).isSameAs(revSetup);

    // When forward setup is already built eagerly, reverse DFA reuses it.
    Pattern eagerForward = Pattern.compile("[a-z]+z");
    Dfa.Setup fwdSetup = eagerForward.forwardDfaSetup();
    assertThat(fwdSetup).isNotNull();
    assertThat(softRef(eagerForward, "reverseDfaRef")).isNull();
    assertThat(eagerForward.reverseDfaSetup()).isSameAs(fwdSetup);
  }

  @Test
  void reverseDfaBundleRematerializesAfterClearAndPreservesContextFreeProof() throws Exception {
    Pattern pattern = Pattern.compile("[a-z]+z", 0, WITHOUT_START_REGISTER);
    assertThat(softRef(pattern, "reverseDfaRef")).isNull();

    AtomicInteger reads = new AtomicInteger();
    Supplier<Regexp> supplier =
        () -> {
          reads.incrementAndGet();
          return pattern.ast();
        };
    Prog initialProg = pattern.flatReverseDfaProgForTesting(supplier);
    Dfa.Setup initialSetup = pattern.reverseDfaSetup();
    assertThat(initialProg).isNotNull();
    assertThat(initialSetup).isNotNull();
    assertThat(reads.get()).isEqualTo(1);
    assertThat(pattern.endAnchoredStartHasExactEnd(new StringInputScanner("abcz"))).isTrue();

    // Clearing the single bundle drops both prog and setup while keeping the context-free flag.
    clearSoftRef(pattern, "reverseDfaRef");
    assertThat(cached(pattern, "reverseDfaRef")).isNull();
    assertThat(pattern.endAnchoredStartHasExactEnd(new StringInputScanner("abcz"))).isTrue();
    // Drop the cached per-thread reverse DFA so reverseDfa() rebuilds the bundle.
    clearIfPresent(pattern, "ownerCache");

    Dfa rebuiltDfa = pattern.reverseDfa();
    assertThat(rebuiltDfa).isNotNull();
    assertThat(pattern.flatReverseDfaProg()).isNotNull().isNotSameAs(initialProg);
    assertThat(pattern.flatReverseDfaProg().dump()).isEqualTo(initialProg.dump());
    assertThat(pattern.reverseDfaSetup()).isNotNull();
    assertThat(pattern.reverseDfaSetup().boundaries()).containsExactly(initialSetup.boundaries());

    // Failed reverse compilation never allocates a SoftReference and is not retried.
    Pattern failed = Pattern.compile("[a-z]+b");
    Regexp oversized =
        Regexp.repeat(
            Parser.parse("[ab]{1000}", ParseFlags.LIKE_PERL), ParseFlags.LIKE_PERL, 1001, 1001);
    AtomicInteger failedReads = new AtomicInteger();
    assertThat(
            failed.flatReverseDfaProgForTesting(() -> {
              failedReads.incrementAndGet();
              return oversized;
            }))
        .isNull();
    assertThat(softRef(failed, "reverseDfaRef")).isNull();
    assertThat(failed.flatReverseDfaProg()).isNull();
    assertThat(failed.reverseDfaSetup()).isNull();
    assertThat(failedReads.get()).isEqualTo(1);
  }

  @Test
  void onePassNegativeAnalysisIsMemoizedWithoutSoftReference() throws Exception {
    for (String regex : List.of("^(a|)b", "^(a|ab)c", "([a-z]+?)b")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.onePassAnalyzed()).isFalse();
      assertThat(softRef(pattern, "onePassRef")).as(regex).isNull();
      assertThat(pattern.onePass()).isNull();
      assertThat(pattern.onePassAnalyzed()).isTrue();
      assertThat(softRef(pattern, "onePassRef")).as(regex).isNull();
      assertThat(pattern.onePassForPrimary()).isNull();
      assertThat(pattern.onePassForFind()).isNull();
      assertThat(pattern.onePassForSubmatch()).isNull();
      assertThat(pattern.canOnePassPrimary()).isFalse();
      assertThat(pattern.canOnePassFind()).isFalse();
      assertThat(pattern.canOnePassSubmatch()).isFalse();
    }
  }

  @Test
  void onePassAtomicAccessorsAndClearRebuild() throws Exception {
    Pattern pattern = Pattern.compile("^([a-z]+)=([0-9]+)$");
    assertThat(pattern.onePassAnalyzed()).isFalse();
    assertThat(softRef(pattern, "onePassRef")).isNull();

    OnePass initial = pattern.onePassForFind();
    assertThat(initial).isNotNull();
    assertThat(pattern.onePassAnalyzed()).isTrue();
    assertThat(pattern.onePassForPrimary()).isSameAs(initial);
    assertThat(pattern.onePassForSubmatch()).isSameAs(initial);

    clearSoftRef(pattern, "onePassRef");
    // Boolean capability checks stay cached without rebuilding the cleared automaton.
    assertThat(pattern.onePassAnalyzed()).isTrue();
    assertThat(pattern.canOnePassPrimary()).isTrue();
    assertThat(pattern.canOnePassFind()).isTrue();
    assertThat(pattern.canOnePassSubmatch()).isTrue();
    assertThat(cached(pattern, "onePassRef")).isNull();

    // Atomic accessor rebuilds on demand and Matcher operations succeed after clear.
    OnePass rebuilt = pattern.onePassForFind();
    assertThat(rebuilt).isNotNull().isNotSameAs(initial);

    for (Runnable op :
        List.<Runnable>of(
            () -> {
              Matcher m = pattern.matcher("foo=42");
              assertThat(m.find()).isTrue();
              assertThat(m.group(1)).isEqualTo("foo");
              assertThat(m.group(2)).isEqualTo("42");
            },
            () -> assertThat(pattern.matcher("foo=42").matches()).isTrue(),
            () -> assertThat(pattern.matcher("foo=42").replaceAll("$2:$1")).isEqualTo("42:foo"))) {
      clearSoftRef(pattern, "onePassRef");
      op.run();
      assertThat(cached(pattern, "onePassRef")).isNotNull();
    }

    // lookingAt() only takes the OnePass runner when the pattern is not end-anchored.
    Pattern prefixAnchored = Pattern.compile("^([a-z]+)=([0-9]+)");
    assertThat(prefixAnchored.onePassForPrimary()).isNotNull();
    clearSoftRef(prefixAnchored, "onePassRef");
    assertThat(prefixAnchored.matcher("foo=42!").lookingAt()).isTrue();
    assertThat(cached(prefixAnchored, "onePassRef")).isNotNull();

    // Nullable capture-free pattern: onePass() rebuilds, role-specific accessors return null
    // without rebuilding the cleared automaton.
    Pattern nullable = Pattern.compile("a*");
    OnePass nullableInitial = nullable.onePass();
    assertThat(nullableInitial).isNotNull();
    clearSoftRef(nullable, "onePassRef");
    assertThat(nullable.onePassForPrimary()).isNull();
    assertThat(nullable.onePassForFind()).isNull();
    assertThat(nullable.onePassForSubmatch()).isNull();
    assertThat(cached(nullable, "onePassRef")).isNull();
    assertThat(nullable.onePass()).isNotNull().isNotSameAs(nullableInitial);

    // Nullable capturing pattern: only onePassForSubmatch() rebuilds after clear.
    Pattern nullableCap = Pattern.compile("(a)*");
    assertThat(nullableCap.onePassForSubmatch()).isNotNull();
    clearSoftRef(nullableCap, "onePassRef");
    assertThat(nullableCap.onePassForPrimary()).isNull();
    assertThat(nullableCap.onePassForFind()).isNull();
    assertThat(cached(nullableCap, "onePassRef")).isNull();
    assertThat(nullableCap.onePassForSubmatch()).isNotNull();

    // Start-only anchored pattern does not build OnePass during replaceAll.
    Pattern startOnly = Pattern.compile("^([a-z]+)");
    assertThat(startOnly.matcher("123").replaceAll("x")).isEqualTo("123");
    assertThat(startOnly.onePassAnalyzed()).isFalse();
  }

  @Test
  void concurrentMatchingSurvivesRepeatedSoftReferenceClears() throws Exception {
    Pattern anchored = Pattern.compile("^([a-z]+)=([0-9]+)$");
    Pattern unanchored = Pattern.compile("([a-z]+):([0-9]+)", 0, WITHOUT_START_REGISTER);
    // Prime both soft-referenced artifacts so the clear thread can repeatedly clear them under
    // contention.
    assertThat(anchored.onePassForFind()).isNotNull();
    assertThat(unanchored.flatReverseDfaProg()).isNotNull();
    assertThat(unanchored.onePassForSubmatch()).isNotNull();

    int workers = 8;
    int iterations = 200;
    CyclicBarrier start = new CyclicBarrier(workers + 1);
    AtomicBoolean done = new AtomicBoolean();
    try (var executor = Executors.newFixedThreadPool(workers + 1)) {
      List<Future<?>> workerFutures = new ArrayList<>();
      for (int w = 0; w < workers; w++) {
        workerFutures.add(
            executor.submit(() -> {
              start.await();
              for (int i = 0; i < iterations; i++) {
                Matcher am = anchored.matcher("key=99");
                assertThat(am.find()).isTrue();
                assertThat(am.group(1)).isEqualTo("key");
                assertThat(anchored.matcher("key=99").matches()).isTrue();
                assertThat(anchored.matcher("key=99").lookingAt()).isTrue();
                assertThat(anchored.matcher("key=99").replaceAll("$2-$1")).isEqualTo("99-key");

                Matcher um = unanchored.matcher("x ab:12 y");
                assertThat(um.find()).isTrue();
                assertThat(um.group(2)).isEqualTo("12");
                assertThat(unanchored.matcher("ab:12 cd:34").replaceAll("$2/$1"))
                    .isEqualTo("12/ab 34/cd");
              }
              return null;
            }));
      }
      Future<?> clearer =
          executor.submit(() -> {
            start.await();
            while (!done.get()) {
              clearIfPresent(anchored, "onePassRef");
              clearIfPresent(unanchored, "reverseDfaRef");
              clearIfPresent(unanchored, "ownerCache");
              clearIfPresent(unanchored, "onePassRef");
              Thread.yield();
            }
            return null;
          });
      try {
        for (Future<?> future : workerFutures) {
          future.get();
        }
      } finally {
        done.set(true);
      }
      clearer.get();
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Reflective invariant checker for {@link Dfa} cache state, byte accounting, and flat tables. */
final class DfaInvariants {

  private static final Field STATES_BY_ID = field("statesById");
  private static final Field TRANSITIONS = field("transitions");
  private static final Field DEAD_STATE = field("deadState");
  private static final Field NUM_CLASSES = field("numClasses");
  private static final Field NEXT_STATE_ID = field("nextStateId");
  private static final Field CACHE = field("cache");
  private static final Field CACHED_STATE_BYTES = field("cachedStateBytes");
  private static final Field STATE_ROW_BYTES = field("stateRowBytes");
  private static final Field START_STATE_BY_CONTEXT = field("startStateByContext");
  private static final Field FAST_START_STATES = field("fastStartStates");
  private static final Field INNER_LITERAL_SEARCH = field("innerLiteralSearch");
  private static final Field PAUSED_FAILURE_TRANSITIONS = field("pausedFailureTransitions");
  private static final Field PAUSED_FAILURE_TRANSITION_COUNT =
      field("pausedFailureTransitionCount");
  private static final Field CONSECUTIVE_RELAXED_RESETS = field("consecutiveRelaxedResets");
  private static final Field UNPRODUCTIVE_RESETS = field("unproductiveResets");
  private static final Field CURRENT_GENERATION_PENALIZED = field("currentGenerationPenalized");
  private static final int DEAD_TAG = (int) staticValue("DEAD_TAG");

  private DfaInvariants() {}

  private static Field field(String name) {
    try {
      Field f = Dfa.class.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (NoSuchFieldException e) {
      throw new AssertionError(e);
    }
  }

  private static Object staticValue(String name) {
    try {
      return field(name).get(null);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  static int consecutiveRelaxedResets(Dfa dfa) {
    return (int) get(CONSECUTIVE_RELAXED_RESETS, dfa);
  }

  static int unproductiveResets(Dfa dfa) {
    return (int) get(UNPRODUCTIVE_RESETS, dfa);
  }

  static boolean currentGenerationPenalized(Dfa dfa) {
    return (boolean) get(CURRENT_GENERATION_PENALIZED, dfa);
  }

  static int nextStateId(Dfa dfa) {
    return (int) get(NEXT_STATE_ID, dfa);
  }

  /** Returns whether the flat transition table holds a cached transition to the dead state. */
  static boolean hasDeadTag(Dfa dfa) {
    for (int cell : (int[]) get(TRANSITIONS, dfa)) {
      if (cell == DEAD_TAG) {
        return true;
      }
    }
    return false;
  }

  static void check(Dfa dfa) {
    Dfa.State[] statesById = (Dfa.State[]) get(STATES_BY_ID, dfa);
    int[] transitions = (int[]) get(TRANSITIONS, dfa);
    Dfa.State deadState = (Dfa.State) get(DEAD_STATE, dfa);
    int numClasses = (int) get(NUM_CLASSES, dfa);
    int nextStateId = (int) get(NEXT_STATE_ID, dfa);
    Map<?, ?> cache = (Map<?, ?>) get(CACHE, dfa);
    long cachedStateBytes = (long) get(CACHED_STATE_BYTES, dfa);
    long stateRowBytes = (long) get(STATE_ROW_BYTES, dfa);
    Dfa.State[] startStateByContext = (Dfa.State[]) get(START_STATE_BY_CONTEXT, dfa);
    Dfa.State[] fastStartStates = (Dfa.State[]) get(FAST_START_STATES, dfa);
    Object innerLiteralSearch = get(INNER_LITERAL_SEARCH, dfa);
    int[] paused = (int[]) get(PAUSED_FAILURE_TRANSITIONS, dfa);
    int pausedCount = (int) get(PAUSED_FAILURE_TRANSITION_COUNT, dfa);
    int consecutiveRelaxed = (int) get(CONSECUTIVE_RELAXED_RESETS, dfa);

    assertThat(consecutiveRelaxed).isBetween(0, 3);
    assertThat(cache).hasSize(nextStateId - 1);

    if (statesById.length == 0) {
      assertThat(nextStateId).isEqualTo(1);
      assertThat(cachedStateBytes).isZero();
      return;
    }

    assertThat(statesById[0]).isSameAs(deadState);
    assertThat(nextStateId).isBetween(1, statesById.length);

    long expectedBytes = stateRowBytes;
    for (int r = 1; r < nextStateId; r++) {
      Dfa.State s = statesById[r];
      assertThat(s).as("statesById[%s]", r).isNotNull();
      assertThat(s.id).isEqualTo(r);
      int matchIds = s.wordBoundaryMatchIds == null ? 0 : s.wordBoundaryMatchIds.length;
      expectedBytes += stateRowBytes + Integer.BYTES * ((long) s.insts.length + matchIds);
    }
    for (int r = nextStateId; r < statesById.length; r++) {
      assertThat(statesById[r]).as("unused statesById[%s]", r).isNull();
    }
    assertThat(cachedStateBytes)
        .as("cachedStateBytes accounting identity")
        .isEqualTo(expectedBytes);

    Set<Integer> pausedIndices = new HashSet<>();
    for (int i = 0; i < pausedCount; i++) {
      pausedIndices.add(paused[i]);
    }
    for (int r = 0; r < nextStateId; r++) {
      Dfa.State from = statesById[r];
      for (int c = 0; c < numClasses; c++) {
        int idx = r * numClasses + c;
        int cell = transitions[idx];
        Dfa.State to = from.next[c];
        if (to == null) {
          assertThat(cell).as("uncached row %s class %s", r, c).isZero();
        } else if (to == deadState) {
          assertThat(cell).as("dead row %s class %s", r, c).isEqualTo(DEAD_TAG);
        } else {
          assertThat(to.id).isBetween(1, nextStateId - 1);
          assertThat(statesById[to.id]).isSameAs(to);
          int offset = to.id * numClasses;
          if (innerLiteralSearch == null) {
            int expected = to.isMatch() ? -offset : offset;
            assertThat(cell).as("row %s class %s", r, c).isEqualTo(expected);
          } else if (pausedIndices.contains(idx)) {
            assertThat(cell).as("paused row %s class %s", r, c).isEqualTo(offset);
          } else if (to.isMatch()) {
            assertThat(cell).as("match row %s class %s", r, c).isEqualTo(-offset);
          } else {
            assertThat(Math.abs(cell)).as("row %s class %s", r, c).isEqualTo(offset);
          }
        }
      }
    }

    assertStartCacheLive(startStateByContext, statesById, deadState, nextStateId);
    if (fastStartStates != null) {
      assertStartCacheLive(fastStartStates, statesById, deadState, nextStateId);
    }
  }

  private static void assertStartCacheLive(
      Dfa.State[] startCache, Dfa.State[] statesById, Dfa.State deadState, int nextStateId) {
    for (Dfa.State s : startCache) {
      if (s != null) {
        boolean live = s == deadState || (s.id > 0 && s.id < nextStateId && statesById[s.id] == s);
        assertThat(live).as("start cache entry must belong to current generation").isTrue();
      }
    }
  }

  private static Object get(Field field, Dfa dfa) {
    try {
      return field.get(dfa);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }
}

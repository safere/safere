// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("Inspects internal Matcher cold-state sidecar")
class MatcherAuxStateTest {

  @Test
  void commonMatchAndFindPathsDoNotAllocateAuxState() {
    Pattern pattern = Pattern.compile("(a+)(b+)");
    Matcher matcher = pattern.matcher("xxaaabbbyyaabzz");
    assertThat(matcher.auxState()).isNull();

    assertThat(matcher.matches()).isFalse();
    assertThat(matcher.lookingAt()).isFalse();
    assertThat(matcher.auxState()).isNull();

    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(1)).isEqualTo("aaa");
    assertThat(matcher.group(2)).isEqualTo("bbb");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(0)).isEqualTo("aab");
    assertThat(matcher.find()).isFalse();
    assertThat(matcher.auxState()).isNull();

    matcher.reset();
    assertThat(matcher.auxState()).isNull();
    matcher.reset("aaabbb");
    assertThat(matcher.matches()).isTrue();
    assertThat(matcher.group(1)).isEqualTo("aaa");
    assertThat(matcher.auxState()).isNull();

    // Reading appendTail without any prior replacement must not allocate aux state.
    StringBuilder sb = new StringBuilder();
    matcher.appendTail(sb);
    assertThat(sb.toString()).isEqualTo("aaabbb");
    assertThat(matcher.auxState()).isNull();

    matcher.usePattern(Pattern.compile("a+"));
    assertThat(matcher.find(0)).isTrue();
    assertThat(matcher.auxState()).isNull();
  }

  @Test
  void regionSearchAllocatesAuxStateAndResetsInPlace() {
    Pattern pattern = Pattern.compile("(foo)(\\d+)");
    Matcher matcher = pattern.matcher("xxx foo12 foo34 yyy");
    matcher.region(4, 15);
    assertThat(matcher.auxState()).isNull();

    assertThat(matcher.find()).isTrue();
    MatcherAuxState aux = matcher.auxState();
    assertThat(aux).isNotNull();
    assertThat(aux.regionScanner).isNotNull();
    assertThat(aux.regionScannerStart).isEqualTo(4);
    assertThat(aux.regionScannerEnd).isEqualTo(15);
    assertThat(matcher.group(1)).isEqualTo("foo");
    assertThat(matcher.group(2)).isEqualTo("12");
    assertThat(aux.deferredRegionScanner).isNull();

    // Second find in the same region reuses both MatcherAuxState and cached regionScanner.
    InputScanner firstScanner = aux.regionScanner;
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.regionScanner).isSameAs(firstScanner);
    assertThat(matcher.group(2)).isEqualTo("34");

    // Resetting with a new input retains the aux holder in place and invalidates cached views.
    matcher.reset("zzz foo99 zzz");
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.regionScanner).isNull();
    assertThat(aux.deferredRegionScanner).isNull();
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group(2)).isEqualTo("99");
  }

  @Test
  void deferredRegionCapturesDiscardCleanlyOnResetAndRegionChange() {
    Pattern pattern = Pattern.compile("([a-z]+)=([0-9]+)");
    Matcher matcher = pattern.matcher("a=1 prefix key=42 suffix");
    matcher.region(11, 17);

    assertThat(matcher.find()).isTrue();
    MatcherAuxState aux = matcher.auxState();
    assertThat(aux).isNotNull();
    assertThat(aux.deferredRegionScanner).isNotNull();
    assertThat(aux.deferredRegionOffset).isEqualTo(11);

    // Reset before reading group(1) discards deferred region state without resolving.
    matcher.reset();
    assertThat(matcher.auxState()).isSameAs(aux);

    // Subsequent non-region find resolves captures on the full input, not the stale region.
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(0);
    assertThat(matcher.group(1)).isEqualTo("a");
    assertThat(matcher.group(2)).isEqualTo("1");

    // Re-enter a deferred region match, then switch directly to another region before resolving.
    matcher.region(11, 17);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.deferredRegionScanner).isNotNull();
    assertThat(aux.deferredRegionOffset).isEqualTo(11);

    matcher.region(0, 3);
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(0);
    assertThat(matcher.group(1)).isEqualTo("a");
    assertThat(matcher.group(2)).isEqualTo("1");
  }

  @Test
  void replacementAllocatesAuxStateAndResetsAppendPosInPlace() {
    Pattern pattern = Pattern.compile("\\d+");
    Matcher matcher = pattern.matcher("a1b2c");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.auxState()).isNull();

    StringBuilder sb = new StringBuilder();
    matcher.appendReplacement(sb, "X");
    MatcherAuxState aux = matcher.auxState();
    assertThat(aux).isNotNull();
    assertThat(aux.appendPos).isEqualTo(2);

    matcher.appendTail(sb);
    assertThat(sb.toString()).isEqualTo("aXb2c");

    // reset() clears appendPos in place and reuses the same aux holder.
    matcher.reset();
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.appendPos).isZero();

    String replaced = matcher.replaceAll("Y");
    assertThat(replaced).isEqualTo("aYbYc");
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.appendPos).isEqualTo(4);
  }

  @Test
  void tailMemoAllocatesAuxStateAndClearsInPlaceOnReset() {
    Pattern pattern = Pattern.compile("a+b|a");
    String input = "a".repeat(2000);
    Matcher matcher = pattern.matcher(input);

    MatcherAuxState aux = null;
    while (matcher.find()) {
      aux = matcher.auxState();
      if (aux != null && aux.findTailMemo != null) {
        break;
      }
    }
    assertThat(aux).isNotNull();
    assertThat(aux.findTailMemo).isNotNull();
    assertThat(aux.findTailEnd).isGreaterThan(0);

    // reset() clears active tail-memo state in place and reuses the same aux holder.
    matcher.reset();
    assertThat(matcher.auxState()).isSameAs(aux);
    assertThat(aux.findTailMemo).isNull();
    assertThat(aux.findTailEnd).isZero();

    int secondCount = 0;
    while (matcher.find()) {
      secondCount++;
    }
    assertThat(secondCount).isEqualTo(2000);
    assertThat(matcher.auxState()).isSameAs(aux);
  }

  @Test
  void matcherFieldCountAndPayloadStayBounded() {
    int instanceFields = 0;
    int payloadBytes = 0;
    for (Field field : Matcher.class.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())) {
        continue;
      }
      instanceFields++;
      Class<?> type = field.getType();
      if (type == long.class || type == double.class) {
        payloadBytes += 8;
      } else if (type == int.class || type == float.class) {
        payloadBytes += 4;
      } else if (type == short.class || type == char.class) {
        payloadBytes += 2;
      } else if (type == boolean.class || type == byte.class) {
        payloadBytes += 1;
      } else {
        // Compressed oop reference.
        payloadBytes += 4;
      }
    }
    assertThat(instanceFields).isLessThanOrEqualTo(61);
    assertThat(payloadBytes).isLessThanOrEqualTo(202);
  }
}

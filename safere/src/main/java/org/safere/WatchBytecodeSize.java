// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Keeps a method at or below one of HotSpot C2's inlining size thresholds, without pinning an exact
 * budget.
 *
 * <p>Use {@link MaxBytecodeSize} instead when a specific size was measured. {@code
 * BytecodeBudgetTest} fails if the method's {@code Code} attribute is longer than {@link
 * Cliff#bytes}. Methods of the hot classes that {@code BytecodeBudgetTest} lists must stay at or
 * below {@link Cliff#FREQ_INLINE} anyway; annotate one of them only to record which caller depends
 * on inlining it.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
@interface WatchBytecodeSize {
  /** The threshold the method has to stay at or below. */
  Cliff value();

  /** Which hot caller depends on inlining this method. */
  String reason();

  /** C2 inlining thresholds, at their default values. */
  enum Cliff {
    /** {@code -XX:MaxInlineSize}: C2 inlines methods this small at any call site it reaches. */
    MAX_INLINE(35),
    /** {@code -XX:FreqInlineSize}: C2 never inlines a larger method, even at a hot call site. */
    FREQ_INLINE(325);

    /** The largest {@code Code} attribute length, in bytes, that stays within the threshold. */
    final int bytes;

    Cliff(int bytes) {
      this.bytes = bytes;
    }
  }
}

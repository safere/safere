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
 * Marks code that does not run per character, candidate or match (setup, compilation, cache misses,
 * diagnostics), so {@code BytecodeBudgetTest} does not require it to stay small enough for C2 to
 * inline.
 *
 * <p>On a type, applies to every method declared in that class file, but not to its nested classes.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.TYPE})
@interface ColdPath {
  /** Why the code stays off the per-character, per-candidate and per-match paths. */
  String value();
}

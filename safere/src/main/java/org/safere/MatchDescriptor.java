// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import org.safere.Pattern.CharClassMatchInfo;

/**
 * Immutable descriptor capturing pre-computed match-execution fast-path metadata extracted from a
 * regular expression AST (Tier 2/3 execution acceleration).
 *
 * @param literalMatch full literal string for patterns that are entirely literal (no
 *     metacharacters, no quantifiers, no alternation), or {@code null}
 * @param singleCharClass precomputed scan data for patterns that are exactly one character class
 *     (e.g., {@code \p{javaLetter}}), allowing {@code find()} to scan directly without the full
 *     engine cascade
 * @param charClassMatch precomputed character class data for the "repeated character class" fast
 *     path in {@code matches()} (e.g., {@code [a-zA-Z]+}, {@code \d*}), allowing {@code matches()}
 *     to bypass the engine cascade with a tight scanning loop
 * @param charClassRepeat precomputed counted/run-length fast path for uniform character-class
 *     repetitions (e.g., {@code [A-Za-z]{8,13}}, {@code [0-9]{4,}}, greedy or reluctant, with
 *     optional whole-match captures)
 */
record MatchDescriptor(
    String literalMatch,
    boolean literalFoldCase,
    boolean literalUnicodeFold,
    CharClassScanInfo singleCharClass,
    CharClassMatchInfo charClassMatch,
    CharClassRepeat charClassRepeat,
    int minMatchLength,
    ClassHashChain classHashChain) {

  static final MatchDescriptor NONE =
      new MatchDescriptor(null, false, false, null, null, null, 0, null);

  MatchDescriptor(
      String literalMatch,
      boolean literalFoldCase,
      boolean literalUnicodeFold,
      CharClassScanInfo singleCharClass,
      CharClassMatchInfo charClassMatch,
      CharClassRepeat charClassRepeat,
      int minMatchLength) {
    this(
        literalMatch,
        literalFoldCase,
        literalUnicodeFold,
        singleCharClass,
        charClassMatch,
        charClassRepeat,
        minMatchLength,
        compileClassHashChain(literalMatch, literalFoldCase));
  }

  private static ClassHashChain compileClassHashChain(String literal, boolean foldCase) {
    return literal != null && foldCase ? ClassHashChain.compileCaseInsensitive(literal) : null;
  }

  boolean hasFastPath() {
    return literalMatch != null
        || singleCharClass != null
        || charClassMatch != null
        || charClassRepeat != null
        || minMatchLength > 0;
  }

  boolean hasFindFastPath() {
    return literalMatch != null || singleCharClass != null || charClassRepeat != null;
  }

  /**
   * Returns whether UTF-8 {@code find()} has a dedicated fast path. Case-folded literal matches
   * delegate UTF-8 searches to the fallback engine, which still needs the reverse DFA sandwich.
   */
  boolean hasUtf8FindFastPath() {
    return (literalMatch != null && !literalFoldCase)
        || singleCharClass != null
        || charClassRepeat != null;
  }
}

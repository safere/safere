// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Encapsulates structural analysis of a regular expression AST in a single bottom-up pass using the
 * stack-safe {@link Walker}.
 */
record AstAnalysis(
    boolean hasLazy,
    boolean hasAlt,
    boolean hasNullableAlt,
    boolean canMatchEmpty,
    boolean hasUserCaptures,
    byte featureMask,
    int minMatchLength,
    Map<String, Integer> namedGroups) {

  private static final int FEATURE_BOUNDED_REPEAT = 1 << 0;
  private static final int FEATURE_LITERAL = 1 << 1;
  private static final int FEATURE_START_ANCHOR = 1 << 2;
  private static final int FEATURE_END_ANCHOR = 1 << 3;
  private static final int FEATURE_WORD_BOUNDARY = 1 << 4;
  private static final int FEATURE_GRAPHEME = 1 << 5;
  private static final int FEATURE_CAPTURES_IN_QUANTIFIER = 1 << 6;

  static AstAnalysis analyze(Regexp re) {
    if (re == null) {
      return new AstAnalysis(false, false, false, true, false, (byte) 0, 0, Map.of());
    }
    AstAnalysisWalker walker = new AstAnalysisWalker();
    AnalysisNode root = walker.walk(re, new AnalysisNode(false, false, false, true, false, 0));
    Map<String, Integer> named = walker.named;
    return new AstAnalysis(
        root.hasLazy,
        root.hasAlt,
        root.hasNullableAlt,
        root.canMatchEmpty,
        root.hasUserCaptures,
        (byte) walker.featureMask,
        root.minMatchLength,
        named == null ? Map.of() : Collections.unmodifiableMap(named));
  }

  /** Adds the static AST pattern features recorded during {@link #analyze} to {@code features}. */
  void addFeaturesTo(EnumSet<PatternFeature> features) {
    int mask = featureMask;
    if ((mask & FEATURE_BOUNDED_REPEAT) != 0) {
      features.add(PatternFeature.BOUNDED_REPEAT);
    }
    if ((mask & FEATURE_LITERAL) != 0) {
      features.add(PatternFeature.LITERAL);
    }
    if ((mask & FEATURE_START_ANCHOR) != 0) {
      features.add(PatternFeature.ANCHOR);
      features.add(PatternFeature.START_ANCHOR);
    }
    if ((mask & FEATURE_END_ANCHOR) != 0) {
      features.add(PatternFeature.ANCHOR);
      features.add(PatternFeature.END_ANCHOR);
    }
    if ((mask & FEATURE_WORD_BOUNDARY) != 0) {
      features.add(PatternFeature.WORD_BOUNDARY);
    }
    if ((mask & FEATURE_GRAPHEME) != 0) {
      features.add(PatternFeature.GRAPHEME);
    }
    if ((mask & FEATURE_CAPTURES_IN_QUANTIFIER) != 0) {
      features.add(PatternFeature.CAPTURES_IN_QUANTIFIER);
    }
  }

  private record AnalysisNode(
      boolean hasLazy,
      boolean hasAlt,
      boolean hasNullableAlt,
      boolean canMatchEmpty,
      boolean hasUserCaptures,
      int minMatchLength) {}

  private static final class AstAnalysisWalker extends Walker<AnalysisNode> {
    private Map<String, Integer> named;
    private int featureMask;

    @Override
    protected AnalysisNode shortVisit(Regexp re, AnalysisNode parentArg) {
      return new AnalysisNode(false, false, false, true, false, 0);
    }

    @Override
    protected AnalysisNode postVisit(
        Regexp re, AnalysisNode parentArg, AnalysisNode preArg, List<AnalysisNode> childArgs) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (re.op == RegexpOp.CAPTURE && re.name != null && !re.name.isEmpty()) {
        if (named == null) {
          named = new HashMap<>();
        }
        named.put(re.name, re.cap);
      }

      boolean anyLazy = re.nonGreedy();
      boolean anyAlt = re.op == RegexpOp.ALTERNATE;
      boolean anyNullableAlt = false;
      boolean anyUserCaptures = re.op == RegexpOp.CAPTURE && re.cap > 0;

      for (AnalysisNode child : childArgs) {
        if (child.hasLazy) {
          anyLazy = true;
        }
        if (child.hasAlt) {
          anyAlt = true;
        }
        if (child.hasNullableAlt) {
          anyNullableAlt = true;
        }
        if (child.hasUserCaptures) {
          anyUserCaptures = true;
        }
      }

      boolean canMatchEmpty;
      int minMatchLength;

      switch (re.op) {
        case NO_MATCH -> {
          canMatchEmpty = false;
          minMatchLength = Integer.MAX_VALUE / 2;
        }
        case BEGIN_LINE, BEGIN_TEXT -> {
          featureMask |= FEATURE_START_ANCHOR;
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case END_LINE, END_TEXT -> {
          featureMask |= FEATURE_END_ANCHOR;
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case WORD_BOUNDARY, NO_WORD_BOUNDARY -> {
          featureMask |= FEATURE_WORD_BOUNDARY;
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case GRAPHEME_CLUSTER_BOUNDARY -> {
          featureMask |= FEATURE_GRAPHEME;
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case EMPTY_MATCH, PREVIOUS_MATCH_END, HAVE_MATCH -> {
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case LITERAL -> {
          featureMask |= FEATURE_LITERAL;
          canMatchEmpty = false;
          minMatchLength = Character.charCount(re.rune);
        }
        case LITERAL_STRING -> {
          featureMask |= FEATURE_LITERAL;
          int count = 0;
          if (re.runes != null) {
            for (int r : re.runes) {
              count += Character.charCount(r);
            }
          }
          canMatchEmpty = count == 0;
          minMatchLength = count;
        }
        case GRAPHEME_CLUSTER -> {
          featureMask |= FEATURE_GRAPHEME;
          canMatchEmpty = false;
          minMatchLength = 1;
        }
        case CHAR_CLASS, ANY_CHAR, ANY_BYTE -> {
          canMatchEmpty = false;
          minMatchLength = 1;
        }
        case STAR, QUEST -> {
          if (anyUserCaptures) {
            featureMask |= FEATURE_CAPTURES_IN_QUANTIFIER;
          }
          canMatchEmpty = true;
          minMatchLength = 0;
        }
        case PLUS -> {
          if (anyUserCaptures) {
            featureMask |= FEATURE_CAPTURES_IN_QUANTIFIER;
          }
          canMatchEmpty = !childArgs.isEmpty() && childArgs.getFirst().canMatchEmpty;
          minMatchLength = !childArgs.isEmpty() ? childArgs.getFirst().minMatchLength : 0;
        }
        case REPEAT -> {
          featureMask |= FEATURE_BOUNDED_REPEAT;
          if (anyUserCaptures) {
            featureMask |= FEATURE_CAPTURES_IN_QUANTIFIER;
          }
          int subMin = !childArgs.isEmpty() ? childArgs.getFirst().minMatchLength : 0;
          minMatchLength =
              (int) Math.min((long) subMin * Math.max(0, re.min), Integer.MAX_VALUE / 2);
          canMatchEmpty =
              re.min == 0 || (!childArgs.isEmpty() && childArgs.getFirst().canMatchEmpty);
        }
        case CAPTURE, NON_CAPTURE -> {
          canMatchEmpty = !childArgs.isEmpty() && childArgs.getFirst().canMatchEmpty;
          minMatchLength = !childArgs.isEmpty() ? childArgs.getFirst().minMatchLength : 0;
        }
        case CONCAT -> {
          boolean allEmpty = true;
          long sum = 0;
          for (AnalysisNode child : childArgs) {
            if (!child.canMatchEmpty) {
              allEmpty = false;
            }
            sum += child.minMatchLength;
          }
          canMatchEmpty = allEmpty;
          minMatchLength = (int) Math.min(sum, Integer.MAX_VALUE / 2);
        }
        case ALTERNATE -> {
          boolean anyChildEmpty = false;
          int min = Integer.MAX_VALUE / 2;
          for (AnalysisNode child : childArgs) {
            if (child.canMatchEmpty) {
              anyChildEmpty = true;
            }
            min = Math.min(min, child.minMatchLength);
          }
          canMatchEmpty = anyChildEmpty || childArgs.isEmpty();
          minMatchLength = min == Integer.MAX_VALUE / 2 ? 0 : min;
          if (anyChildEmpty) {
            anyNullableAlt = true;
          }
        }
        default -> {
          canMatchEmpty = false;
          minMatchLength = 0;
        }
      }

      return new AnalysisNode(
          anyLazy, anyAlt, anyNullableAlt, canMatchEmpty, anyUserCaptures, minMatchLength);
    }
  }
}

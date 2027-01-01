// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;
import org.safere.Pattern.FixedOffsetLiteral;
import org.safere.Pattern.StartAcceleration;

/**
 * Encapsulates pre-computed start acceleration search strategies for finding candidate match
 * positions in a {@link String}.
 */
sealed interface StringStartAccelerator {

  /**
   * Creates a {@link StringStartAccelerator} for the given pattern descriptor, or {@code null} if
   * no acceleration strategy applies.
   */
  static StringStartAccelerator create(MultiAnchorDescriptor descriptor, boolean hasWordBoundary) {
    return create(descriptor, hasWordBoundary, false, MatchDescriptor.NONE);
  }

  static StringStartAccelerator create(
      MultiAnchorDescriptor descriptor, boolean hasWordBoundary, boolean searchesEveryUtf16Unit) {
    return create(descriptor, hasWordBoundary, searchesEveryUtf16Unit, MatchDescriptor.NONE);
  }

  static StringStartAccelerator create(
      MultiAnchorDescriptor descriptor,
      boolean hasWordBoundary,
      boolean searchesEveryUtf16Unit,
      MatchDescriptor matchDescriptor) {
    if (descriptor == null) {
      return null;
    }
    MultiAnchorDescriptor.StartPlan plan = descriptor.startPlan();
    if (matchDescriptor.literalUnicodeFold()
        && plan instanceof MultiAnchorDescriptor.StartPlan.Literal lit
        && lit.unicodeFold()
        && lit.prefix().equals(matchDescriptor.literalMatch())) {
      return UnicodeCaseInsensitiveLiteral.create(lit.prefix(), matchDescriptor.classHashChain());
    }
    return create(plan, hasWordBoundary, searchesEveryUtf16Unit);
  }

  static StringStartAccelerator create(
      MultiAnchorDescriptor.StartPlan plan, boolean hasWordBoundary) {
    return create(plan, hasWordBoundary, false);
  }

  @ColdPath("Compile time.")
  static StringStartAccelerator create(
      MultiAnchorDescriptor.StartPlan plan,
      boolean hasWordBoundary,
      boolean searchesEveryUtf16Unit) {
    if (plan == null || plan instanceof MultiAnchorDescriptor.StartPlan.None) {
      return null;
    }
    return switch (plan) {
      case MultiAnchorDescriptor.StartPlan.None unusedNone -> null;
      case MultiAnchorDescriptor.StartPlan.Literal lit ->
          lit.foldCase()
              ? (lit.unicodeFold() || !Ascii.isAscii(lit.prefix())
                  ? UnicodeCaseInsensitiveLiteral.create(lit.prefix())
                  : CaseInsensitiveLiteral.create(lit.prefix()))
              : Literal.create(lit.prefix());
      case MultiAnchorDescriptor.StartPlan.CharClass cc ->
          hasWordBoundary
                  || (!cc.scanInfo().isSelective() && !cc.scanInfo().isSelectiveAsciiRange())
              ? null
              : CharClass.create(cc.scanInfo(), searchesEveryUtf16Unit);
      case MultiAnchorDescriptor.StartPlan.FixedOffset fo ->
          FixedOffset.create(fo.fol(), fo.leadingClass(), fo.leadingLiteral());
      case MultiAnchorDescriptor.StartPlan.FixedOffsetClass fc ->
          new FixedOffsetClass(
              CharClass.create(fc.scanInfo(), searchesEveryUtf16Unit),
              fc.offset(),
              fc.leadingClass());
      case MultiAnchorDescriptor.StartPlan.MultiLiteral ml -> {
        if (!ml.foldCase()
            && !ml.unicodeFold()
            && ml.literals().length >= 7
            && !hasWordBoundary
            && ml.fallbackClass() != null
            && ml.fallbackClass().isSelective()
            && MultiLiteral.allInitialsInLowTable(ml.literals())) {
          yield CharClass.create(ml.fallbackClass(), searchesEveryUtf16Unit);
        }
        MultiLiteral multi = MultiLiteral.create(ml);
        if (multi != null) {
          yield multi;
        }
        yield hasWordBoundary || ml.fallbackClass() == null || !ml.fallbackClass().isSelective()
            ? null
            : CharClass.create(ml.fallbackClass(), searchesEveryUtf16Unit);
      }
      case MultiAnchorDescriptor.StartPlan.LeadingExpansion le -> {
        InnerLiteralSet innerLiterals = LeadingExpansion.innerLiterals(le);
        StringStartAccelerator inner =
            innerLiterals != null
                ? null
                : create(le.innerPlan(), hasWordBoundary, searchesEveryUtf16Unit);
        if (le.minRepetition() > 0 && inner instanceof MultiLiteral) {
          inner =
              le.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.MultiLiteral ml
                      && !hasWordBoundary
                      && ml.fallbackClass() != null
                      && ml.fallbackClass().isSelective()
                  ? CharClass.create(ml.fallbackClass(), searchesEveryUtf16Unit)
                  : null;
        }
        yield inner != null || innerLiterals != null
            ? new LeadingExpansion(
                le.leadingClass(),
                le.minRepetition(),
                le.maxRepetition(),
                le.hasLeadingAssertions(),
                MultiAnchorCompiler.isWideLeadingClass(le.leadingClass()),
                LeadingExpansion.forwardScanChars(le),
                inner,
                innerLiterals)
            : null;
      }
      case MultiAnchorDescriptor.StartPlan.LineAnchor la -> LineAnchor.create(la, hasWordBoundary);
    };
  }

  /**
   * Finds the next candidate match start position at or after {@code fromIndex} using
   * pattern-matched devirtualization.
   *
   * <p>Direct sealed-type pattern matching avoids {@code invokeinterface} dispatch overhead on hot
   * matching loops. HotSpot C2 does not automatically devirtualize megamorphic interface calls with
   * &ge; 3 implementations across the JVM lifecycle; switching over the sealed subtypes here allows
   * C2 to inline candidate searches directly into caller loops.
   */
  static int findNextCandidate(
      StringStartAccelerator accelerator, String text, int fromIndex, boolean unixLines) {
    return switch (accelerator) {
      case Literal lit -> lit.findCandidate(text, fromIndex, unixLines);
      case CaseInsensitiveLiteral cil -> cil.findCandidate(text, fromIndex, unixLines);
      case UnicodeCaseInsensitiveLiteral ucil -> ucil.findCandidate(text, fromIndex, unixLines);
      case FixedOffset fo -> fo.findCandidate(text, fromIndex, unixLines);
      case FixedOffsetClass fc -> fc.findCandidate(text, fromIndex, unixLines);
      case CharClass cc -> cc.findCandidate(text, fromIndex, unixLines);
      case MultiLiteral ml -> ml.findCandidate(text, fromIndex);
      case LineAnchor la -> la.findCandidate(text, fromIndex, unixLines);
      case LeadingExpansion le -> le.findCandidate(text, fromIndex, unixLines);
    };
  }

  /** Uses the same plans on a bounded, region-relative String view. */
  @MaxBytecodeSize(
      value = 305,
      reason =
          "HotSpot C2 inlines hot callees up to FreqInlineSize (325) bytes. Region find() and DFA"
              + " candidate loops dispatch here; keep cold UTF-16 code-unit class branches in"
              + " helpers so this stays below 325 bytes. A/B MatcherApiBenchmark.fixedRegion.*"
              + " before raising this.")
  static int findNextCandidate(
      StringStartAccelerator accelerator,
      StringRegionInputScanner text,
      int fromIndex,
      boolean unixLines) {
    return switch (accelerator) {
      case Literal lit -> text.indexOf(lit.prefix(), fromIndex, text.length());
      case CaseInsensitiveLiteral cil ->
          text.indexOfIgnoreCase(
              cil.prefix(), cil.anchorOffset(), cil.anchorLow(), cil.anchorHigh(), fromIndex);
      case UnicodeCaseInsensitiveLiteral ucil -> ucil.findCandidate(text, fromIndex);
      case CharClass cc -> cc.findCandidate(text, fromIndex);
      case MultiLiteral ml -> ml.findCandidate(text, fromIndex);
      case FixedOffset fo -> fo.findCandidate(text, fromIndex, unixLines);
      case FixedOffsetClass fc -> fc.findCandidate(text, fromIndex, unixLines);
      case LineAnchor la -> la.findCandidate(text, fromIndex, unixLines);
      case LeadingExpansion le -> le.findCandidate(text, fromIndex, unixLines);
    };
  }

  /** Dispatches composite plans without copying their input view. */
  static int findNextCandidate(
      StringStartAccelerator accelerator, CharSequence text, int fromIndex, boolean unixLines) {
    return text instanceof String string
        ? findNextCandidate(accelerator, string, fromIndex, unixLines)
        : findNextCandidate(accelerator, (StringRegionInputScanner) text, fromIndex, unixLines);
  }

  private static int indexOfPlanned(
      CharSequence text,
      String literal,
      int anchorOffset,
      char anchor,
      int singleAsciiChar,
      int fromIndex) {
    return text instanceof String string
        ? StringLiteralSearch.indexOfPlanned(
            string, literal, anchorOffset, anchor, singleAsciiChar, fromIndex)
        : ((StringRegionInputScanner) text).indexOf(literal, fromIndex, text.length());
  }

  private static int indexOfClass(CharSequence text, CharClassScanInfo info, int fromIndex) {
    return text instanceof String string
        ? StringInputScanner.indexOfCharClass(string, info, fromIndex)
        : ((StringRegionInputScanner) text).indexOfCharClass(info, fromIndex);
  }

  /** Returns the tuning and diagnostic policy for this accelerator. */
  default AcceleratorPolicy policy() {
    return AcceleratorPolicy.DEFAULT;
  }

  /**
   * Scans for a case-sensitive literal prefix.
   *
   * @param singleAsciiChar the one ASCII character {@code prefix} consists of, or {@link
   *     StringLiteralSearch#NOT_SINGLE_ASCII}. Deciding this at plan time rather than per call is
   *     the whole point; see {@link StringLiteralSearch#singleAsciiChar}.
   */
  record Literal(String prefix, int anchorOffset, char anchor, int singleAsciiChar)
      implements StringStartAccelerator {

    static Literal create(String prefix) {
      int anchorOffset = StringLiteralSearch.anchorOffset(prefix);
      return new Literal(
          prefix,
          anchorOffset,
          StringLiteralSearch.anchorAt(prefix, anchorOffset),
          StringLiteralSearch.singleAsciiChar(prefix));
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(String text, int fromIndex, boolean unixLines) {
      return StringLiteralSearch.indexOfPlanned(
          text, prefix, anchorOffset, anchor, singleAsciiChar, fromIndex);
    }
  }

  /**
   * Scans for any of multiple literal prefixes on {@link String} and {@link
   * StringRegionInputScanner}, using windowed anchored searches for small exact sets and a
   * Wu-Manber 2-gram shift table for case-insensitive or larger sets.
   */
  record MultiLiteral(
      MultiLiteralHashChain.StringWindowed windowed, MultiLiteralHashChain.CharHashChain hashChain)
      implements StringStartAccelerator {

    @ColdPath("Compile time.")
    static boolean allInitialsInLowTable(String[] literals) {
      for (String lit : literals) {
        if (lit == null || lit.isEmpty() || lit.charAt(0) >= CharClass.LOW_TABLE_LIMIT) {
          return false;
        }
      }
      return true;
    }

    @ColdPath("Compile time.")
    static MultiLiteral create(MultiAnchorDescriptor.StartPlan.MultiLiteral plan) {
      if (!plan.foldCase() && !plan.unicodeFold()) {
        MultiLiteralHashChain.StringWindowed windowed =
            MultiLiteralHashChain.StringWindowed.compile(plan.literals());
        if (windowed != null) {
          return new MultiLiteral(windowed, null);
        }
      }
      MultiLiteralHashChain.CharHashChain hashChain =
          MultiLiteralHashChain.CharHashChain.compile(
              plan.literals(), plan.foldCase(), plan.unicodeFold());
      return hashChain != null ? new MultiLiteral(null, hashChain) : null;
    }

    @Override
    public AcceleratorPolicy policy() {
      return windowed != null
          ? AcceleratorPolicy.WINDOWED_MULTI_LITERAL
          : AcceleratorPolicy.MULTI_LITERAL;
    }

    int findCandidate(String text, int fromIndex) {
      return windowed != null
          ? windowed.search(text, fromIndex)
          : hashChain.search(text, fromIndex);
    }

    int findCandidate(StringRegionInputScanner region, int fromIndex) {
      return windowed != null
          ? windowed.search(region, fromIndex)
          : hashChain.search(region, fromIndex);
    }
  }

  record CaseInsensitiveLiteral(
      String prefix,
      int anchorOffset,
      char anchorLow,
      char anchorHigh,
      ClassHashChain classHashChain)
      implements StringStartAccelerator {

    static CaseInsensitiveLiteral create(String prefix) {
      if (prefix == null || prefix.isEmpty()) {
        return new CaseInsensitiveLiteral(prefix, 0, '\0', '\0', null);
      }
      int anchorOffset = RarityOracle.rarestAsciiOffset(prefix, prefix.length(), true);
      char anchor = prefix.charAt(anchorOffset);
      char anchorLow = Ascii.toLowerCase(anchor);
      char anchorHigh = Ascii.toUpperCase(anchor);
      ClassHashChain chain =
          prefix.length() >= 4 ? ClassHashChain.compileCaseInsensitive(prefix) : null;
      return new CaseInsensitiveLiteral(prefix, anchorOffset, anchorLow, anchorHigh, chain);
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(String text, int fromIndex, boolean unixLines) {
      return Matcher.indexOfIgnoreCase(
          text, prefix, anchorOffset, anchorLow, anchorHigh, classHashChain, fromIndex);
    }
  }

  record UnicodeCaseInsensitiveLiteral(
      String prefix,
      int anchorOffset,
      char anchorLow,
      char anchorHigh,
      ClassHashChain classHashChain)
      implements StringStartAccelerator {

    static UnicodeCaseInsensitiveLiteral create(String prefix) {
      return create(prefix, ClassHashChain.compileCaseInsensitive(prefix));
    }

    static UnicodeCaseInsensitiveLiteral create(String prefix, ClassHashChain classHashChain) {
      if (prefix == null || prefix.isEmpty()) {
        return new UnicodeCaseInsensitiveLiteral(prefix, -1, '\0', '\0', null);
      }
      int anchorOffset = RarityOracle.rarestAsciiOnlyFoldOffset(prefix, prefix.length());
      char anchorLow = 0;
      char anchorHigh = 0;
      if (anchorOffset >= 0) {
        char anchor = prefix.charAt(anchorOffset);
        anchorLow = Ascii.toLowerCase(anchor);
        anchorHigh = Ascii.toUpperCase(anchor);
      }
      return new UnicodeCaseInsensitiveLiteral(
          prefix, anchorOffset, anchorLow, anchorHigh, classHashChain);
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(String text, int fromIndex, boolean unixLines) {
      if (prefix == null || prefix.isEmpty()) {
        return Math.min(Math.max(0, fromIndex), text.length());
      }
      return Matcher.indexOfUnicodeIgnoreCase(
          text, prefix, anchorOffset, anchorLow, anchorHigh, classHashChain, fromIndex);
    }

    int findCandidate(StringRegionInputScanner text, int fromIndex) {
      if (classHashChain != null) {
        int candidate =
            classHashChain.search(
                text, fromIndex, WorkLimit.forRemaining(text.length() - fromIndex));
        if (candidate != -2) {
          return candidate;
        }
      }
      return Utf16.indexOfUnicodeIgnoreCase(text, prefix, fromIndex);
    }
  }

  /**
   * Scans for a literal that sits a bounded distance into the match, then walks back to the start.
   *
   * @param singleAsciiChar see {@link Literal#singleAsciiChar()}. This plan gains more from the
   *     choice than {@code Literal} does, because the loop below re-searches for the literal once
   *     per rejected candidate rather than once per call.
   */
  record FixedOffset(
      FixedOffsetLiteral fixedOffset,
      CharClassScanInfo firstCharClass,
      int anchorOffset,
      char anchor,
      int singleAsciiChar,
      Literal leadingLiteral,
      boolean plainMultiOffset)
      implements StringStartAccelerator {

    static FixedOffset create(
        FixedOffsetLiteral fixedOffset, CharClassScanInfo firstCharClass, String leadingLiteral) {
      String literal = fixedOffset.literal();
      int anchorOffset = StringLiteralSearch.anchorOffset(literal);
      return new FixedOffset(
          fixedOffset,
          firstCharClass,
          anchorOffset,
          StringLiteralSearch.anchorAt(literal, anchorOffset),
          StringLiteralSearch.singleAsciiChar(literal),
          leadingLiteral != null ? Literal.create(leadingLiteral) : null,
          firstCharClass != null
              && fixedOffset.discreteOffsets() != null
              && fixedOffset.discreteOffsets().length > 1
              && !firstCharClass.isSelective());
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(CharSequence text, int fromIndex, boolean unixLines) {
      if (plainMultiOffset) {
        int minOffset = fixedOffset.minOffset();
        return minOffset > text.length() - fromIndex
            ? -1
            : findUnfilteredMultiOffsetCandidate(
                text,
                fixedOffset,
                firstCharClass,
                anchorOffset,
                anchor,
                singleAsciiChar,
                fromIndex + minOffset,
                fromIndex);
      }
      return nextFixedOffsetCandidate(
          text,
          fixedOffset,
          firstCharClass,
          anchorOffset,
          anchor,
          singleAsciiChar,
          leadingLiteral,
          fromIndex);
    }

    private static int nextFixedOffsetCandidate(
        CharSequence text,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo firstCharClass,
        int anchorOffset,
        char anchor,
        int singleAsciiChar,
        Literal leadingLiteral,
        int fromIndex) {
      int minOffset = fixedOffsetLiteral.minOffset();
      if (minOffset > text.length() - fromIndex) {
        return -1;
      }
      int literalFrom = fromIndex + minOffset;
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      int cheapRejections = 0;

      while (literalFrom <= text.length()) {
        int literalStart =
            indexOfPlanned(
                text,
                fixedOffsetLiteral.literal(),
                anchorOffset,
                anchor,
                singleAsciiChar,
                literalFrom);
        if (literalStart < 0) {
          return -1;
        }
        if (firstCharClass != null) {
          if (discreteOffsets != null && discreteOffsets.length == 1) {
            int candidateStart = literalStart - discreteOffsets[0];
            if (candidateStart >= fromIndex) {
              int first =
                  candidateStart < text.length() ? Character.codePointAt(text, candidateStart) : -1;
              if (first >= 0 && firstCharClass.contains(first)) {
                return candidateStart;
              }
            }
            literalFrom = literalStart + 1;
            continue;
          } else if (discreteOffsets != null) {
            int resolved =
                resolveMultiOffsetStart(
                    text,
                    fixedOffsetLiteral,
                    discreteOffsets,
                    firstCharClass,
                    literalStart,
                    fromIndex);
            if (resolved >= 0) {
              return resolved;
            }
            literalFrom = literalStart + 1;
            if (++cheapRejections == AcceleratorPolicy.FIXED_OFFSET_LITERAL_CHEAP_REJECTIONS
                && text.length() - literalFrom
                    >= AcceleratorPolicy.FIXED_OFFSET_LITERAL_MIN_REMAINING
                && (leadingLiteral != null
                    || firstCharClass instanceof CharClassScanInfo.AsciiSmallSet)) {
              return findFilteredMultiOffsetCandidate(
                  text,
                  fixedOffsetLiteral,
                  firstCharClass,
                  anchorOffset,
                  anchor,
                  singleAsciiChar,
                  leadingLiteral,
                  literalFrom,
                  fromIndex);
            }
            continue;
          } else if (fixedOffsetLiteral.minOffset() == fixedOffsetLiteral.maxOffset()) {
            int candidateStart =
                retreatedStartInClass(
                    text, fixedOffsetLiteral, firstCharClass, literalStart, fromIndex);
            if (candidateStart >= 0) {
              return candidateStart;
            }
            literalFrom = literalStart + 1;
            continue;
          }
        }
        return Math.max(
            fromIndex,
            retreatByCodePoints(text, literalStart, fixedOffsetLiteral.maxOffset(), fromIndex));
      }
      return -1;
    }

    /** Alternates monotonic scans, abandoning the leading filter after dense probes. */
    private static int findFilteredMultiOffsetCandidate(
        CharSequence text,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo firstCharClass,
        int anchorOffset,
        char anchor,
        int singleAsciiChar,
        Literal leadingLiteral,
        int literalFrom,
        int fromIndex) {
      int minOffset = fixedOffsetLiteral.minOffset();
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      int nextLeading = -1;
      int shortProbes = 0;
      while (literalFrom <= text.length()) {
        // A later hit cannot imply a start below this floor, even across widely spaced offsets.
        int leadingFrom = Math.max(fromIndex, literalFrom - fixedOffsetLiteral.maxOffset());
        boolean freshLeading = nextLeading < leadingFrom;
        if (freshLeading) {
          nextLeading =
              leadingLiteral != null
                  ? findNextCandidate(leadingLiteral, text, leadingFrom, false)
                  : indexOfClass(text, firstCharClass, leadingFrom);
        }
        if (nextLeading < 0 || minOffset > text.length() - nextLeading) {
          return -1;
        }
        int nextLiteralFrom = Math.max(literalFrom, nextLeading + minOffset);
        // A cached candidate still owns its window. Reusing it is not a leading scan.
        if (freshLeading) {
          if (nextLiteralFrom - literalFrom
              >= AcceleratorPolicy.FIXED_OFFSET_LITERAL_MIN_LEADING_SKIP) {
            shortProbes = 0;
          } else if (++shortProbes == AcceleratorPolicy.FIXED_OFFSET_SHORT_PROBE_LIMIT) {
            return findUnfilteredMultiOffsetCandidate(
                text,
                fixedOffsetLiteral,
                firstCharClass,
                anchorOffset,
                anchor,
                singleAsciiChar,
                nextLiteralFrom,
                fromIndex);
          }
        }
        literalFrom = nextLiteralFrom;
        int hit =
            indexOfPlanned(
                text,
                fixedOffsetLiteral.literal(),
                anchorOffset,
                anchor,
                singleAsciiChar,
                literalFrom);
        if (hit < 0) {
          return -1;
        }
        int resolved =
            resolveMultiOffsetStart(
                text, fixedOffsetLiteral, discreteOffsets, firstCharClass, hit, fromIndex);
        if (resolved >= 0) {
          return resolved;
        }
        literalFrom = hit + 1;
      }
      return -1;
    }

    /** Continues from the established floor after an unprofitable leading probe. */
    private static int findUnfilteredMultiOffsetCandidate(
        CharSequence text,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo firstCharClass,
        int anchorOffset,
        char anchor,
        int singleAsciiChar,
        int literalFrom,
        int fromIndex) {
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      while (literalFrom <= text.length()) {
        int hit =
            indexOfPlanned(
                text,
                fixedOffsetLiteral.literal(),
                anchorOffset,
                anchor,
                singleAsciiChar,
                literalFrom);
        if (hit < 0) {
          return -1;
        }
        int resolved =
            resolveMultiOffsetStart(
                text, fixedOffsetLiteral, discreteOffsets, firstCharClass, hit, fromIndex);
        if (resolved >= 0) {
          return resolved;
        }
        literalFrom = hit + 1;
      }
      return -1;
    }

    /**
     * Resolves a literal occurrence at {@code literalStart} to a match start when the literal can
     * sit at more than one offset, or returns -1 when the leading class admits none of them and the
     * occurrence can be skipped.
     *
     * <p>The offsets are ascending, so the largest yields the earliest start; they are walked from
     * the back to find the leftmost start this occurrence admits. The result is then clamped to the
     * earliest start a <em>later</em> occurrence could imply, because the caller treats it as a
     * floor and will not look before it, and the next occurrence is at {@code literalStart + 1} at
     * the earliest. Without the clamp a wide offset span loses the leftmost match: on {@code
     * (aq|b[a-z]{9})z} the {@code z} at index 5 admits only the start at 3, while the {@code z} at
     * index 10 starts the match at 0.
     *
     * <p>The clamp can land between the halves of a surrogate pair before the occurrence, so it
     * moves past the pair: matches only start at code point boundaries, and callers derive the
     * word-boundary context of the candidate from the code points around it.
     */
    private static int resolveMultiOffsetStart(
        CharSequence text,
        FixedOffsetLiteral fixedOffsetLiteral,
        int[] discreteOffsets,
        CharClassScanInfo firstCharClass,
        int literalStart,
        int fromIndex) {
      for (int i = discreteOffsets.length - 1; i >= 0; i--) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int start = literalStart - discreteOffsets[i];
        if (start >= fromIndex
            && start < text.length()
            && firstCharClass.contains(Character.codePointAt(text, start))) {
          int floor = literalStart + 1 - fixedOffsetLiteral.maxOffset();
          if (floor > 0
              && floor < start
              && Character.isLowSurrogate(text.charAt(floor))
              && Character.isHighSurrogate(text.charAt(floor - 1))) {
            floor++;
          }
          return Math.max(fromIndex, Math.min(start, floor));
        }
      }
      return -1;
    }

    /**
     * Returns the start reached by retreating from {@code literalStart} over a fixed number of code
     * points when the leading class admits it, or -1 when the occurrence can be skipped.
     */
    private static int retreatedStartInClass(
        CharSequence text,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo firstCharClass,
        int literalStart,
        int fromIndex) {
      int candidateStart =
          retreatByCodePoints(text, literalStart, fixedOffsetLiteral.maxOffset(), fromIndex);
      if (candidateStart >= fromIndex) {
        int first =
            candidateStart < text.length() ? Character.codePointAt(text, candidateStart) : -1;
        if (first >= 0 && firstCharClass.contains(first)) {
          return candidateStart;
        }
      }
      return -1;
    }

    private static int retreatByCodePoints(CharSequence text, int index, int count, int minIndex) {
      int pos = index;
      while (count > 0 && pos > minIndex) {
        pos--;
        if (pos > minIndex
            && Character.isLowSurrogate(text.charAt(pos))
            && Character.isHighSurrogate(text.charAt(pos - 1))) {
          pos--;
        }
        count--;
      }
      return Math.max(minIndex, pos);
    }
  }

  /**
   * Scans a required interior class and checks its implied leading ASCII character.
   *
   * <p>The prefix's ASCII width is the same in both input representations. After a bounded number
   * of cheap leading-check failures, scans jump to the next leading-class hit before resuming the
   * interior scan. Both scans advance monotonically, including when interior hits are dense and
   * leading hits are absent. Full verification stays in the engine; ASCII leading hits exclude
   * starts inside surrogate pairs.
   */
  record FixedOffsetClass(CharClass inner, int offset, CharClassScanInfo leadingClass)
      implements StringStartAccelerator {
    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.CHAR_CLASS;
    }

    int findCandidate(CharSequence text, int fromIndex, boolean unixLines) {
      int start = Math.max(0, fromIndex);
      if (offset >= text.length() - start) {
        return -1;
      }
      int position = start + offset;
      int cheapRejections = 0;
      while (position < text.length()) {
        int hit = findNextCandidate(inner, text, position, unixLines);
        if (hit < 0) {
          return -1;
        }
        int candidate = hit - offset;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (leadingClass.contains(text.charAt(candidate))) {
          return candidate;
        }
        if (cheapRejections < AcceleratorPolicy.FIXED_OFFSET_CLASS_CHEAP_REJECTIONS) {
          cheapRejections++;
          position = hit + 1;
          continue;
        }
        int nextLeading = indexOfClass(text, leadingClass, candidate + 1);
        if (nextLeading < 0 || offset >= text.length() - nextLeading) {
          return -1;
        }
        position = nextLeading + offset;
      }
      return -1;
    }
  }

  /**
   * Scans for a character class member.
   *
   * <p>{@code lowTable} answers membership for every code unit below {@link #LOW_TABLE_LIMIT}.
   * Those code units are never surrogates, so each is a whole code point and the scan can stay in
   * one tight loop over Latin, Greek, Cyrillic, Hebrew, Arabic and other scripts in that range, not
   * just ASCII. Higher code points, including supplementary ones, take the decoding path. One- and
   * two-member small sets are searched per member and have no table.
   */
  // The lookup table is immutable pattern metadata; array identity and value semantics are unused.
  @SuppressWarnings("ArrayRecordComponent")
  record CharClass(
      CharClassScanInfo scanInfo,
      boolean[] lowTable,
      boolean utf16CodeUnitScan,
      int singleUtf16,
      int singleAsciiLo,
      int singleAsciiSpan,
      boolean selectiveAsciiRange)
      implements StringStartAccelerator {

    /** Code units below this limit are looked up in {@code lowTable}; all are non-surrogates. */
    static final int LOW_TABLE_LIMIT = 0x800;

    static CharClass create(CharClassScanInfo scanInfo) {
      return create(scanInfo, false);
    }

    static CharClass create(CharClassScanInfo scanInfo, boolean searchesEveryUtf16Unit) {
      int[] ranges = scanInfo.ranges();
      boolean utf16CodeUnitScan =
          searchesEveryUtf16Unit && RejectPrefilter.CharClass.overlapsLowSurrogate(ranges);
      int singleUtf16 = utf16CodeUnitScan ? RejectPrefilter.CharClass.singleBmpChar(ranges) : -1;
      boolean singleAsciiRange =
          !utf16CodeUnitScan
              && scanInfo.isAscii()
              && ranges.length == 2
              && !(scanInfo instanceof CharClassScanInfo.SmallSet smallSet
                  && smallSet.chars().length <= 2);
      int singleAsciiLo = singleAsciiRange ? ranges[0] : -1;
      int singleAsciiSpan = singleAsciiRange ? ranges[1] - ranges[0] : -1;
      boolean[] table = singleAsciiRange ? null : buildLowTable(scanInfo);
      return new CharClass(
          scanInfo,
          table,
          utf16CodeUnitScan,
          singleUtf16,
          singleAsciiLo,
          singleAsciiSpan,
          scanInfo.isSelectiveAsciiRange());
    }

    @Override
    public AcceleratorPolicy policy() {
      return selectiveAsciiRange ? AcceleratorPolicy.ASCII_RANGE : AcceleratorPolicy.CHAR_CLASS;
    }

    int findCandidate(String text, int fromIndex, boolean unixLines) {
      if (singleUtf16 >= 0) {
        return StringInputScanner.indexOfCodeUnit(
            text, (char) singleUtf16, fromIndex, text.length());
      }
      // Three members cost three intrinsic passes over a gap, which has not been measured against
      // the table scan below, so only one- and two-member sets take the per-member search.
      if (scanInfo instanceof CharClassScanInfo.SmallSet smallSet && smallSet.chars().length <= 2) {
        return StringInputScanner.indexOfSmallSet(text, smallSet.chars(), fromIndex);
      }
      if (singleAsciiSpan >= 0) {
        return indexOfAsciiRange(text, singleAsciiLo, singleAsciiSpan, fromIndex);
      }
      return indexOfCharClass(
          text, lowTable, scanInfo.ranges(), scanInfo.isAscii(), utf16CodeUnitScan, fromIndex);
    }

    private static int indexOfAsciiRange(String text, int lo, int span, int fromIndex) {
      int length = text.length();
      for (int i = Math.max(0, fromIndex); i < length; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(i) - lo) <= span) {
          return i;
        }
      }
      return -1;
    }

    @MaxBytecodeSize(
        value = 35,
        reason =
            "HotSpot C2's MaxInlineSize (35) bytes is the default inlining size limit for small"
                + " methods (subject to call-site limits). findNextCandidate(...,"
                + " StringRegionInputScanner, ...) delegates CharClass dispatch here; keep the cold"
                + " UTF-16 code-unit branch in findUtf16CodeUnitCandidate so this stays within the"
                + " 35-byte budget. A/B MatcherApiBenchmark.fixedRegion.* before raising this.")
    int findCandidate(StringRegionInputScanner text, int fromIndex) {
      if (utf16CodeUnitScan) {
        return findUtf16CodeUnitCandidate(text, fromIndex);
      }
      return text.indexOfCharClass(scanInfo, fromIndex);
    }

    private int findUtf16CodeUnitCandidate(StringRegionInputScanner text, int fromIndex) {
      if (singleUtf16 >= 0) {
        return text.indexOfCodeUnit((char) singleUtf16, fromIndex, text.length());
      }
      return text.indexOfCodeUnitClass(
          scanInfo.ranges(), scanInfo.bitmap0(), scanInfo.bitmap1(), fromIndex, text.length());
    }

    private static int indexOfCharClass(
        String text,
        boolean[] lowTable,
        int[] ranges,
        boolean isAscii,
        boolean utf16CodeUnitScan,
        int fromIndex) {
      int length = text.length();
      int index = fromIndex;
      while (index < length) {
        int tableResult = scanTableRun(text, lowTable, index);
        if (tableResult >= 0) {
          return tableResult;
        }
        index = ~tableResult;
        if (index >= length) {
          return -1;
        }

        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int cp = text.codePointAt(index);
        if (!isAscii && Matcher.binarySearchRanges(ranges, cp)) {
          return index;
        }
        index += utf16CodeUnitScan ? 1 : Character.charCount(cp);
      }
      return -1;
    }

    /**
     * Scans one contiguous run of code units that {@code lowTable} covers. A nonnegative result is
     * a matching position; a negative result is the complement of either the first code unit at or
     * above the table limit or the text length. Keeping decoding and range lookup outside this loop
     * allows HotSpot to optimize the table path independently.
     */
    private static int scanTableRun(String text, boolean[] lowTable, int fromIndex) {
      int length = text.length();
      for (int i = fromIndex; i < length; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char ch = text.charAt(i);
        if (ch >= lowTable.length) {
          return ~i;
        }
        if (lowTable[ch]) {
          return i;
        }
      }
      return ~length;
    }

    /**
     * Returns the membership table, or {@code null} for one- and two-member small sets, which
     * {@link #findCandidate} searches without it.
     */
    private static boolean[] buildLowTable(CharClassScanInfo scanInfo) {
      if (scanInfo instanceof CharClassScanInfo.SmallSet smallSet && smallSet.chars().length <= 2) {
        return null;
      }
      boolean[] table = new boolean[LOW_TABLE_LIMIT];
      int[] ranges = scanInfo.ranges();
      for (int i = 0; i < ranges.length && ranges[i] < LOW_TABLE_LIMIT; i += 2) {
        Arrays.fill(table, ranges[i], Math.min(ranges[i + 1], LOW_TABLE_LIMIT - 1) + 1, true);
      }
      return table;
    }
  }

  /**
   * Scans for multiline {@code ^} candidate starts, accelerating leading literals and selective
   * character classes via fast forward searches verified with {@link #isBeginLine}, and stepping
   * directly between line starts otherwise.
   *
   * <p>When a leading literal or class hits densely inside lines (not at line starts), after {@link
   * AcceleratorPolicy#LINE_ANCHOR_FALSE_HIT_LIMIT} short-stride rejections the call switches to
   * stepping between line starts with an O(1) first-unit check so worst-case work stays strictly
   * linear even for overlapping or multi-line literals.
   */
  record LineAnchor(
      StartAcceleration startAcceleration,
      StringStartAccelerator inner,
      int innerMinStride,
      AcceleratorPolicy policy)
      implements StringStartAccelerator {

    static LineAnchor create(
        MultiAnchorDescriptor.StartPlan.LineAnchor plan, boolean hasWordBoundary) {
      StartAcceleration acceleration = plan.acceleration();
      MultiAnchorDescriptor.StartPlan innerPlan = plan.innerPlan();
      if (innerPlan instanceof MultiAnchorDescriptor.StartPlan.Literal lit) {
        StringStartAccelerator inner = StringStartAccelerator.create(lit, hasWordBoundary);
        if (inner != null) {
          int minStride =
              Math.max(AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE, lit.prefix().length());
          return new LineAnchor(
              acceleration, inner, minStride, AcceleratorPolicy.LINE_ANCHOR_LITERAL);
        }
      }
      if (hasWordBoundary) {
        return null;
      }
      if (innerPlan instanceof MultiAnchorDescriptor.StartPlan.CharClass cc) {
        StringStartAccelerator inner = StringStartAccelerator.create(cc, false);
        if (inner != null) {
          return new LineAnchor(
              acceleration,
              inner,
              AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE,
              AcceleratorPolicy.LINE_ANCHOR_CHAR_CLASS);
        }
      }
      return new LineAnchor(
          acceleration,
          null,
          AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE,
          AcceleratorPolicy.LINE_ANCHOR);
    }

    @Override
    public AcceleratorPolicy policy() {
      return policy;
    }

    int findCandidate(String text, int fromIndex, boolean unixLines) {
      if (!startAcceleration.requireLineStart) {
        return nextAcceleratedStartScalar(text, startAcceleration, fromIndex, unixLines);
      }
      if (inner != null) {
        return findWithInner(text, fromIndex, unixLines);
      }
      return findByLineStarts(text, fromIndex, unixLines);
    }

    int findCandidate(StringRegionInputScanner text, int fromIndex, boolean unixLines) {
      if (!startAcceleration.requireLineStart) {
        return nextAcceleratedStartScalar(text, startAcceleration, fromIndex, unixLines);
      }
      if (inner != null) {
        return findWithInner(text, fromIndex, unixLines);
      }
      return findByLineStarts(text, fromIndex, unixLines);
    }

    private int findWithInner(String text, int fromIndex, boolean unixLines) {
      int pos = Math.max(0, fromIndex);
      int length = text.length();
      if (pos >= length) {
        return -1;
      }
      int denseFalseHits = 0;
      int lastHit = pos;
      while (pos < length) {
        int hit = findInnerCandidate(text, pos, unixLines);
        if (hit < 0) {
          return -1;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (isBeginLine(text, hit, unixLines)) {
          return hit;
        }
        if (hit - lastHit < innerMinStride) {
          if (++denseFalseHits == AcceleratorPolicy.LINE_ANCHOR_FALSE_HIT_LIMIT) {
            return findByLineStartsAfter(text, hit, unixLines);
          }
        } else {
          denseFalseHits = 0;
        }
        lastHit = hit;
        pos = hit + 1;
      }
      return -1;
    }

    private int findWithInner(StringRegionInputScanner text, int fromIndex, boolean unixLines) {
      int pos = Math.max(0, fromIndex);
      int length = text.length();
      if (pos >= length) {
        return -1;
      }
      int denseFalseHits = 0;
      int lastHit = pos;
      while (pos < length) {
        int hit = findInnerCandidate(text, pos);
        if (hit < 0) {
          return -1;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (isBeginLine(text, hit, unixLines)) {
          return hit;
        }
        if (hit - lastHit < innerMinStride) {
          if (++denseFalseHits == AcceleratorPolicy.LINE_ANCHOR_FALSE_HIT_LIMIT) {
            return findByLineStartsAfter(text, hit, unixLines);
          }
        } else {
          denseFalseHits = 0;
        }
        lastHit = hit;
        pos = hit + 1;
      }
      return -1;
    }

    private int findInnerCandidate(String text, int fromIndex, boolean unixLines) {
      return switch (inner) {
        case Literal lit -> lit.findCandidate(text, fromIndex, unixLines);
        case CaseInsensitiveLiteral cil -> cil.findCandidate(text, fromIndex, unixLines);
        case CharClass cc -> cc.findCandidate(text, fromIndex, unixLines);
        case UnicodeCaseInsensitiveLiteral ucil -> ucil.findCandidate(text, fromIndex, unixLines);
        default -> fromIndex;
      };
    }

    private int findInnerCandidate(StringRegionInputScanner text, int fromIndex) {
      return switch (inner) {
        case Literal lit ->
            lit.singleAsciiChar() != StringLiteralSearch.NOT_SINGLE_ASCII
                ? text.indexOfAscii(lit.singleAsciiChar(), fromIndex, text.length())
                : text.indexOf(lit.prefix(), fromIndex, text.length());
        case CaseInsensitiveLiteral cil ->
            text.indexOfIgnoreCase(
                cil.prefix(), cil.anchorOffset(), cil.anchorLow(), cil.anchorHigh(), fromIndex);
        case CharClass cc -> text.indexOfCharClass(cc.scanInfo(), fromIndex);
        default -> StringStartAccelerator.findNextCandidate(inner, text, fromIndex, false);
      };
    }

    private int findByLineStartsAfter(String text, int pos, boolean unixLines) {
      int length = text.length();
      int lineStart = nextLineStartAfter(text, pos, length, unixLines);
      while (lineStart >= 0) {
        if (matchesInnerFirstUnit(text, lineStart)) {
          return lineStart;
        }
        lineStart = nextLineStartAfter(text, lineStart, length, unixLines);
      }
      return -1;
    }

    private int findByLineStartsAfter(StringRegionInputScanner text, int pos, boolean unixLines) {
      int lineStart = nextLineStartAfter(text, pos, unixLines);
      while (lineStart >= 0) {
        if (matchesInnerFirstUnit(text, lineStart)) {
          return lineStart;
        }
        lineStart = nextLineStartAfter(text, lineStart, unixLines);
      }
      return -1;
    }

    private boolean matchesInnerFirstUnit(CharSequence text, int pos) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      return switch (inner) {
        case Literal lit -> lit.prefix().isEmpty() || text.charAt(pos) == lit.prefix().charAt(0);
        case CaseInsensitiveLiteral cil ->
            cil.prefix().isEmpty()
                || Ascii.equalsIgnoreCase(text.charAt(pos), cil.prefix().charAt(0));
        case CharClass cc -> cc.scanInfo().contains(Character.codePointAt(text, pos));
        default -> true;
      };
    }

    private int findByLineStarts(String text, int fromIndex, boolean unixLines) {
      int pos = Math.max(0, fromIndex);
      int length = text.length();
      if (pos >= length) {
        return -1;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (!isBeginLine(text, pos, unixLines)) {
        pos = nextLineStartAfter(text, pos, length, unixLines);
        if (pos < 0) {
          return -1;
        }
      }
      AsciiBitmap asciiStart = startAcceleration.asciiStart;
      if (asciiStart == null) {
        return pos;
      }
      while (pos >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (asciiStart.contains(text.charAt(pos))) {
          return pos;
        }
        pos = nextLineStartAfter(text, pos, length, unixLines);
      }
      return -1;
    }

    private int findByLineStarts(StringRegionInputScanner text, int fromIndex, boolean unixLines) {
      int pos = Math.max(0, fromIndex);
      int length = text.length();
      if (pos >= length) {
        return -1;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (!isBeginLine(text, pos, unixLines)) {
        pos = nextLineStartAfter(text, pos, unixLines);
        if (pos < 0) {
          return -1;
        }
      }
      AsciiBitmap asciiStart = startAcceleration.asciiStart;
      if (asciiStart == null) {
        return pos;
      }
      while (pos >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (asciiStart.contains(text.charAt(pos))) {
          return pos;
        }
        pos = nextLineStartAfter(text, pos, unixLines);
      }
      return -1;
    }

    private static int nextLineStartAfter(
        StringRegionInputScanner region, int from, boolean unixLines) {
      int base = region.offset();
      int next = nextLineStartAfter(region.text(), base + from, base + region.length(), unixLines);
      return next < 0 ? -1 : next - base;
    }

    /**
     * Returns the smallest line-start index strictly greater than {@code from} within {@code [from,
     * end)}, or {@code -1} if none exists. Assumes {@code from} is not itself a line start (or the
     * caller wants the next line after the terminator at or after {@code from}). All five Java line
     * terminators are BMP non-surrogates, so scanning UTF-16 code units is exact without surrogate
     * decoding.
     */
    private static int nextLineStartAfter(String text, int from, int end, boolean unixLines) {
      if (from >= end) {
        return -1;
      }
      if (unixLines) {
        if (text.charAt(from) == '\n') {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record();
          }
          return from + 1 < end ? from + 1 : -1;
        }
        int nl =
            end == text.length()
                ? StringLiteralSearch.indexOfChar(text, '\n', from + 1)
                : indexOfCharBounded(text, '\n', from + 1, end);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        return nl >= 0 && nl + 1 < end ? nl + 1 : -1;
      }
      for (int i = from; i < end; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char c = text.charAt(i);
        if (c > '\r' && c < '\u0085') {
          continue;
        }
        if (c == '\n' || c == '\u0085' || c == '\u2028' || c == '\u2029') {
          return i + 1 < end ? i + 1 : -1;
        }
        if (c == '\r') {
          int next = (i + 1 < end && text.charAt(i + 1) == '\n') ? i + 2 : i + 1;
          return next < end ? next : -1;
        }
      }
      return -1;
    }

    private static int indexOfCharBounded(String text, int ch, int from, int end) {
      int pos = Math.max(0, from);
      if (pos >= end) {
        return -1;
      }
      int idx = text.indexOf(ch, pos, end);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(idx >= 0 ? idx - pos + 1 : end - pos);
      }
      return idx;
    }

    private static int nextAcceleratedStartScalar(
        CharSequence text, StartAcceleration acceleration, int fromIndex, boolean unixLines) {
      int start = Math.max(0, fromIndex);
      for (int i = start; i < text.length(); i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (matchesStartAcceleration(text, i, acceleration, unixLines)) {
          return i;
        }
        int cp = Character.codePointAt(text, i);
        i += Character.charCount(cp) - 1;
      }
      return -1;
    }

    private static boolean matchesStartAcceleration(
        CharSequence text, int pos, StartAcceleration acceleration, boolean unixLines) {
      boolean lineStart = isBeginLine(text, pos, unixLines);
      boolean asciiStart = matchesAsciiStart(text, pos, acceleration.asciiStart);
      if (acceleration.requireLineStart) {
        return lineStart && (acceleration.asciiStart == null || asciiStart);
      }
      return (acceleration.allowLineStart && lineStart) || asciiStart;
    }

    private static boolean matchesAsciiStart(CharSequence text, int pos, AsciiBitmap asciiStart) {
      if (asciiStart == null || pos >= text.length()) {
        return false;
      }
      char ch = text.charAt(pos);
      return asciiStart.contains(ch);
    }

    private static boolean isBeginLine(String text, int pos, boolean unixLines) {
      if (pos <= 0) {
        return pos == 0 && !text.isEmpty();
      }
      if (pos >= text.length()) {
        return false;
      }
      char prev = text.charAt(pos - 1);
      if (unixLines) {
        return prev == '\n';
      }
      return prev == '\n'
          || prev == '\u0085'
          || prev == '\u2028'
          || prev == '\u2029'
          || (prev == '\r' && text.charAt(pos) != '\n');
    }

    private static boolean isBeginLine(CharSequence text, int pos, boolean unixLines) {
      if (pos <= 0) {
        return pos == 0 && !text.isEmpty();
      }
      if (pos >= text.length()) {
        return false;
      }
      char prev = text.charAt(pos - 1);
      if (unixLines) {
        return prev == '\n';
      }
      return prev == '\n'
          || prev == '\u0085'
          || prev == '\u2028'
          || prev == '\u2029'
          || (prev == '\r' && text.charAt(pos) != '\n');
    }
  }

  // Arrays are immutable, privately owned scanner metadata; array identity is never observed.
  @SuppressWarnings("ArrayRecordComponent")
  record LeadingExpansion(
      CharClassScanInfo leadingClass,
      int minRepetition,
      int maxRepetition,
      boolean hasLeadingAssertions,
      boolean wideLeadingClass,
      char[] excludedChars,
      StringStartAccelerator inner,
      InnerLiteralSet innerLiterals)
      implements StringStartAccelerator {

    /**
     * Returns the exact literal search for a wide expansion's multi-literal inner plan, or null
     * when the inner plan has its own accelerator in {@link #inner}. Exactly one of the two is
     * non-null.
     */
    static InnerLiteralSet innerLiterals(MultiAnchorDescriptor.StartPlan.LeadingExpansion le) {
      return MultiAnchorCompiler.isWideLeadingClass(le.leadingClass())
              && le.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.MultiLiteral ml
              && !ml.foldCase()
              && !ml.unicodeFold()
              && MultiAnchorCompiler.isWideInnerLiteralSet(ml.literals())
          ? InnerLiteralSet.create(ml.literals())
          : null;
    }

    /**
     * Returns the code units a wide leading class excludes, when a forward search for them can
     * stand in for the backward walk: the class must exclude only BMP non-surrogate code points,
     * and the repetition must be unbounded with at most one required repetition. Otherwise null.
     */
    static char[] forwardScanChars(MultiAnchorDescriptor.StartPlan.LeadingExpansion le) {
      int[] excluded = MultiAnchorCompiler.excludedCodePoints(le.leadingClass());
      if (excluded == null || le.minRepetition() > 1 || le.maxRepetition() != Integer.MAX_VALUE) {
        return null;
      }
      char[] chars = new char[excluded.length];
      for (int i = 0; i < excluded.length; i++) {
        int cp = excluded[i];
        if (cp > Character.MAX_VALUE || Character.isSurrogate((char) cp)) {
          return null;
        }
        chars[i] = (char) cp;
      }
      return chars;
    }

    /** Returns whether {@code text[from, to)} holds a code unit the leading class excludes. */
    private boolean containsExcluded(String text, int from, int to) {
      for (char c : excludedChars) {
        int hit = text.indexOf(c, from, to);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(hit < 0 ? to - from : hit - from + 1);
        }
        if (hit >= 0) {
          return true;
        }
      }
      return false;
    }

    @Override
    public AcceleratorPolicy policy() {
      AcceleratorPolicy policy =
          wideLeadingClass
              ? AcceleratorPolicy.WIDE_LEADING_EXPANSION
              : AcceleratorPolicy.LEADING_EXPANSION;
      return policy.withStrategy(inner != null ? inner.policy().strategy() : MatchStrategy.LITERAL);
    }

    /**
     * Returns whether an unanchored DFA probe from the inner candidate can reject every expanded
     * start at once. Not for a wide leading class such as non-DOTALL {@code .}: its expanded start
     * is the line start, and when the probe succeeds on a later line the search scans that gap a
     * second time from the expanded start. Searching from the expanded start directly is never
     * worse than the probe there.
     */
    boolean canVerifyAtInner() {
      return minRepetition == 0 && !hasLeadingAssertions && !wideLeadingClass;
    }

    int findInnerCandidate(CharSequence text, int searchPos, boolean unixLines) {
      if (innerLiterals != null) {
        return innerLiterals.indexOf(text, searchPos);
      }
      return StringStartAccelerator.findNextCandidate(inner, text, searchPos, unixLines);
    }

    int expandBackward(CharSequence text, int innerMatch, int fromIndex) {
      int start = innerMatch;
      int count = 0;
      while (start > fromIndex) {
        int cp = Character.codePointBefore(text, start);
        int cpStart = start - Character.charCount(cp);
        if (cpStart < fromIndex) {
          // Preserve an explicit low-surrogate cursor when its high surrogate precedes fromIndex.
          cp = text.charAt(fromIndex);
          cpStart = fromIndex;
        }
        if (!leadingClass.contains(cp)) {
          break;
        }
        if (count + 1 > maxRepetition) {
          break;
        }
        count++;
        start = cpStart;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(innerMatch - start + 1);
      }
      return start;
    }

    int findCandidate(CharSequence text, int fromIndex, boolean unixLines) {
      return findCandidate(text, fromIndex, unixLines, null);
    }

    @MaxBytecodeSize(
        value = 420,
        reason =
            "Loop root: the leading-expansion candidate scan (two nested loops), compiled on its"
                + " own.")
    int findCandidate(
        CharSequence text, int fromIndex, boolean unixLines, LeadingExpansionCursor cursor) {
      int floor = Math.max(0, fromIndex);
      int textLen = text.length();
      // A wide class's walk covers the rest of the line, so a skip shorter than
      // MIN_WIDE_LEADING_SKIP saves less than the literal scan and the walk cost. Such searches
      // start at the search start, as they would with no start plan.
      if (wideLeadingClass && textLen - floor < MultiAnchorCompiler.MIN_WIDE_LEADING_SKIP) {
        return floor;
      }
      // Skip the watermark for an explicit mid-surrogate cursor: backward decoding from a full code
      // point boundary decodes the surrogate pair rather than a lone low surrogate.
      boolean useCursor = cursor != null && isCodePointBoundary(text, floor, textLen);
      int searchPos = floor;
      if (useCursor) {
        int cached = cursor.cachedCandidate(floor);
        if (cached != LeadingExpansionCursor.CACHE_MISS) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record();
          }
          return cached;
        }
        searchPos = cursor.nextInnerSearchPos(floor);
      }
      while (searchPos < textLen) {
        int innerMatch = findInnerCandidate(text, searchPos, unixLines);
        if (innerMatch < 0) {
          if (useCursor) {
            cursor.recordExhausted(floor);
          }
          return -1;
        }
        if (wideLeadingClass && innerMatch - floor < MultiAnchorCompiler.MIN_WIDE_LEADING_SKIP) {
          return floor;
        }
        // A forward scan can show that the walk would reach the search start. Probe only the
        // first hit: an excluded code point before it will also precede every later hit.
        if (excludedChars != null
            && searchPos == floor
            && innerMatch > floor
            && text instanceof String string
            && !containsExcluded(string, floor, innerMatch)) {
          return floor;
        }
        int start = innerMatch;
        int count = 0;
        int latestStart = minRepetition == 0 ? innerMatch : -1;
        while (start > floor) {
          int cp = Character.codePointBefore(text, start);
          int cpStart = start - Character.charCount(cp);
          if (cpStart < floor) {
            // Preserve an explicit low-surrogate cursor when its high surrogate precedes fromIndex.
            cp = text.charAt(floor);
            cpStart = floor;
          }
          if (!leadingClass.contains(cp)) {
            break;
          }
          if (count + 1 > maxRepetition) {
            break;
          }
          count++;
          start = cpStart;
          if (count == minRepetition) {
            latestStart = start;
          }
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(innerMatch - start + 1);
        }
        if (count >= minRepetition) {
          if (useCursor) {
            cursor.record(floor, start, latestStart, innerMatch);
          }
          return start;
        }
        searchPos = innerMatch + 1;
      }
      if (useCursor) {
        cursor.recordExhausted(floor);
      }
      return -1;
    }

    private static boolean isCodePointBoundary(CharSequence text, int index, int textLen) {
      return index <= 0
          || index >= textLen
          || !Character.isLowSurrogate(text.charAt(index))
          || !Character.isHighSurrogate(text.charAt(index - 1));
    }
  }
}

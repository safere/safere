// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.safere.Pattern.FixedOffsetLiteral;
import org.safere.Pattern.StartAcceleration;

/**
 * Encapsulates pre-computed start acceleration search strategies for finding candidate match
 * positions in a {@link Utf8InputScanner}.
 */
sealed interface Utf8StartAccelerator {

  /**
   * Creates a {@link Utf8StartAccelerator} for the given pattern descriptor, or {@code null} if no
   * acceleration strategy applies.
   */
  static Utf8StartAccelerator create(MultiAnchorDescriptor descriptor, boolean hasWordBoundary) {
    return create(descriptor, hasWordBoundary, false);
  }

  static Utf8StartAccelerator create(
      MultiAnchorDescriptor descriptor, boolean hasWordBoundary, boolean unixLines) {
    if (descriptor == null) {
      return null;
    }
    return create(descriptor.startPlan(), hasWordBoundary, unixLines);
  }

  static Utf8StartAccelerator create(
      MultiAnchorDescriptor.StartPlan plan, boolean hasWordBoundary) {
    return create(plan, hasWordBoundary, false);
  }

  @ColdPath("Compile time.")
  static Utf8StartAccelerator create(
      MultiAnchorDescriptor.StartPlan plan, boolean hasWordBoundary, boolean unixLines) {
    if (plan == null || plan instanceof MultiAnchorDescriptor.StartPlan.None) {
      return null;
    }
    return switch (plan) {
      case MultiAnchorDescriptor.StartPlan.None unusedNone -> null;
      case MultiAnchorDescriptor.StartPlan.Literal lit -> {
        if (!lit.foldCase()) {
          yield Literal.create(lit.prefix());
        }
        if (!lit.utf8Compatible()) {
          yield create(lit.utf8Fallback(), hasWordBoundary, unixLines);
        }
        yield usesUnicodeFoldFilter(lit)
            ? UnicodeCaseInsensitiveLiteral.create(lit.prefix())
            : CaseInsensitiveLiteral.create(lit.prefix());
      }
      case MultiAnchorDescriptor.StartPlan.CharClass cc ->
          hasWordBoundary
                  || (!cc.scanInfo().isSelective() && !cc.scanInfo().isSelectiveAsciiRange())
              ? null
              : new CharClass(cc.scanInfo());
      case MultiAnchorDescriptor.StartPlan.FixedOffset fo -> FixedOffset.create(fo);
      case MultiAnchorDescriptor.StartPlan.FixedOffsetClass fc ->
          new FixedOffsetClass(fc.scanInfo(), fc.offset(), fc.leadingClass());
      case MultiAnchorDescriptor.StartPlan.MultiLiteral ml ->
          createMultiLiteral(ml, hasWordBoundary, /* exactOnDecline= */ false);
      case MultiAnchorDescriptor.StartPlan.LeadingExpansion le -> {
        InnerLiteralSet innerLiterals = StringStartAccelerator.LeadingExpansion.innerLiterals(le);
        Utf8StartAccelerator inner =
            innerLiterals != null ? null : createInner(le, hasWordBoundary, unixLines);
        boolean wideLeadingClass = MultiAnchorCompiler.isWideLeadingClass(le.leadingClass());
        // A wide leading expansion needs a selective inner literal to pay for walking backward.
        // A folded literal with mixed UTF-8 widths may have degraded to a single class.
        // The wrapper also lacks the Unicode folded filter's cursor, and the byte DFA is faster
        // than scanning a non-ASCII inner class after an optional single character.
        if (inner instanceof UnicodeCaseInsensitiveLiteral
            || (inner instanceof CharClass cc
                && (wideLeadingClass || (le.maxRepetition() == 1 && !cc.scanInfo().isAscii())))) {
          yield null;
        }
        yield inner != null || innerLiterals != null
            ? new LeadingExpansion(
                le.leadingClass(),
                le.minRepetition(),
                le.maxRepetition(),
                le.hasLeadingAssertions(),
                wideLeadingClass,
                LeadingExpansion.ExcludedSet.of(le),
                inner,
                innerLiterals)
            : null;
      }
      case MultiAnchorDescriptor.StartPlan.LineAnchor la ->
          LineAnchor.create(la, hasWordBoundary, unixLines);
    };
  }

  /**
   * Creates the scanner for a set of literals.
   *
   * @param exactOnDecline whether the caller cannot use a resume position in place of a candidate.
   *     Only the Vector scanners for exact and ASCII-folded literals can then search on, so the
   *     others and the hash chains are not built
   */
  @ColdPath("Compile time.")
  private static Utf8StartAccelerator createMultiLiteral(
      MultiAnchorDescriptor.StartPlan.MultiLiteral ml,
      boolean hasWordBoundary,
      boolean exactOnDecline) {
    if (VectorScanProviders.vectorProviderAvailable() && !(exactOnDecline && ml.unicodeFold())) {
      MultiLiteralInfo info =
          !ml.foldCase() && !ml.unicodeFold() ? MultiLiteralInfo.create(ml.literals()) : null;
      TeddyModel teddy =
          TeddyModel.compileForSelectedProvider(ml.literals(), ml.foldCase(), ml.unicodeFold());
      if (info != null) {
        return new MultiLiteral(info, teddy, vectorPolicy(ml));
      }
      if (teddy != null) {
        MultiLiteralHashChain.ByteHashChain shortFallback =
            exactOnDecline
                ? null
                : MultiLiteralHashChain.ByteHashChain.compile(
                    ml.literals(), ml.foldCase(), ml.unicodeFold(), teddy.foldCodePoints());
        return new Teddy(teddy, shortFallback, vectorPolicy(ml));
      }
    }
    if (!ml.foldCase()
        && !ml.unicodeFold()
        && ml.fallbackClassSelective(hasWordBoundary)
        && ml.fallbackClass() instanceof CharClassScanInfo.AsciiSmallSet smallSet
        && smallSet.chars().length <= 3) {
      return new CharClass(ml.fallbackClass());
    }
    MultiLiteralHashChain.ByteHashChain byteChain =
        exactOnDecline
            ? null
            : MultiLiteralHashChain.ByteHashChain.compile(
                ml.literals(), ml.foldCase(), ml.unicodeFold());
    if (byteChain != null) {
      return new ByteMultiLiteral(byteChain);
    }
    return ml.fallbackClassUsable(hasWordBoundary) ? new CharClass(ml.fallbackClass()) : null;
  }

  private static AcceleratorPolicy vectorPolicy(MultiAnchorDescriptor.StartPlan.MultiLiteral plan) {
    if (plan.prefixOnly()) {
      return AcceleratorPolicy.VECTOR_MULTI_LITERAL_PREFIX;
    }
    return !plan.foldCase() && !plan.unicodeFold() && Ascii.allAscii(plan.literals())
        ? AcceleratorPolicy.VECTOR_MULTI_LITERAL
        : AcceleratorPolicy.MULTI_LITERAL;
  }

  /**
   * Creates the scanner for a leading expansion's inner plan, or returns null if the expansion has
   * no use for one. The plan decides this, so that no scanner is built only to be discarded.
   */
  @ColdPath("Compile time.")
  private static Utf8StartAccelerator createInner(
      MultiAnchorDescriptor.StartPlan.LeadingExpansion le,
      boolean hasWordBoundary,
      boolean unixLines) {
    if (le.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.Literal lit
        && lit.foldCase()
        && lit.utf8Compatible()
        && usesUnicodeFoldFilter(lit)) {
      return null;
    }
    // A required leading class would reject resume positions one at a time.
    if (le.minRepetition() > 0
        && le.innerPlan() instanceof MultiAnchorDescriptor.StartPlan.MultiLiteral ml) {
      return createMultiLiteral(ml, hasWordBoundary, /* exactOnDecline= */ true);
    }
    return create(le.innerPlan(), hasWordBoundary, unixLines);
  }

  private static boolean usesUnicodeFoldFilter(MultiAnchorDescriptor.StartPlan.Literal literal) {
    return literal.unicodeFold() || !Ascii.isAscii(literal.prefix());
  }

  /**
   * Finds the next candidate match start position at or after {@code pos} using pattern-matched
   * devirtualization.
   *
   * <p>Direct sealed-type pattern matching avoids {@code invokeinterface} dispatch overhead on hot
   * matching loops. HotSpot C2 does not automatically devirtualize megamorphic interface calls with
   * &ge; 3 implementations across the JVM lifecycle; switching over the sealed record subtypes here
   * allows C2 to inline candidate searches directly into caller loops.
   */
  static int findNextCandidate(
      Utf8StartAccelerator accelerator, Utf8InputScanner scanner, int pos) {
    return switch (accelerator) {
      case Literal lit -> lit.findCandidate(scanner, pos);
      case CaseInsensitiveLiteral cil -> cil.findCandidate(scanner, pos);
      case UnicodeCaseInsensitiveLiteral unicode -> unicode.findCandidate(scanner, pos);
      case FixedOffset fo -> fo.findCandidate(scanner, pos);
      case FixedOffsetClass fc -> fc.findCandidate(scanner, pos);
      case CharClass cc -> cc.findCandidate(scanner, pos);
      case Teddy t -> t.findCandidate(scanner, pos);
      case MultiLiteral ml -> ml.findCandidate(scanner, pos);
      case ByteMultiLiteral bml -> bml.findCandidate(scanner, pos);
      case LeadingExpansion le -> le.findCandidate(scanner, pos);
      case LineAnchor la -> la.findCandidate(scanner, pos);
    };
  }

  /** A search-local cursor for accelerators that scan multiple folded byte variants. */
  interface SearchCursor {
    int findCandidate(Utf8InputScanner scanner, int fromIndex);
  }

  static SearchCursor searchCursor(Utf8StartAccelerator accelerator) {
    return accelerator instanceof UnicodeCaseInsensitiveLiteral unicode
        ? unicode.new SearchCursorImpl()
        : null;
  }

  /** Returns the tuning and diagnostic policy for this accelerator. */
  default AcceleratorPolicy policy() {
    return AcceleratorPolicy.DEFAULT;
  }

  // The arrays are immutable search metadata owned by this internal accelerator.
  @SuppressWarnings("ArrayRecordComponent")
  record Literal(
      byte[] prefixUtf8, int[] prefixUtf8Failure, int[] prefixUtf8Shifts, int rareByteOffset)
      implements Utf8StartAccelerator {

    static Literal create(String prefix) {
      byte[] utf8 = prefix.getBytes(StandardCharsets.UTF_8);
      return new Literal(
          utf8,
          Pattern.literalFailure(utf8),
          Pattern.literalShifts(utf8),
          RarityOracle.rarestUtf8LiteralByteOffset(utf8));
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      if (prefixUtf8 != null) {
        return scanner.indexOf(
            prefixUtf8, prefixUtf8Failure, prefixUtf8Shifts, fromIndex, rareByteOffset);
      }
      return fromIndex;
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  record CaseInsensitiveLiteral(
      String prefix,
      int[] failure,
      int anchorOffset,
      byte anchorLow,
      byte anchorHigh,
      int anchorOffset2,
      byte anchorLow2,
      byte anchorHigh2)
      implements Utf8StartAccelerator {

    static Utf8StartAccelerator create(String prefix) {
      for (int i = 0; i < prefix.length(); i++) {
        if (prefix.charAt(i) > 127) {
          return null;
        }
      }
      int len = prefix.length();
      if (len >= 2) {
        RarityOracle.AsciiPair pair = RarityOracle.rarestAsciiPairIgnoreCase(prefix, len);
        if (pair != null) {
          return new CaseInsensitiveLiteral(
              prefix,
              Ascii.ignoreCaseFailure(prefix),
              pair.offset1(),
              pair.low1(),
              pair.high1(),
              pair.offset2(),
              pair.low2(),
              pair.high2());
        }
      }
      int anchorOffset = RarityOracle.rarestAsciiOffset(prefix, len, true);
      char anchor = prefix.charAt(anchorOffset);
      byte low = (byte) Ascii.toLowerCase(anchor);
      byte high = (byte) Ascii.toUpperCase(anchor);
      return new CaseInsensitiveLiteral(
          prefix, Ascii.ignoreCaseFailure(prefix), anchorOffset, low, high, -1, (byte) 0, (byte) 0);
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      if (anchorOffset2 >= 0) {
        return scanner.indexOfPairIgnoreCase(
            prefix,
            failure,
            anchorOffset,
            anchorLow,
            anchorHigh,
            anchorOffset2,
            anchorLow2,
            anchorHigh2,
            fromIndex);
      }
      return scanner.indexOfIgnoreCase(
          prefix, failure, anchorOffset, anchorLow, anchorHigh, fromIndex);
    }
  }

  /** A bounded byte filter for Unicode-folded literal prefixes on UTF-8 input. */
  final class UnicodeCaseInsensitiveLiteral implements Utf8StartAccelerator {
    private static final int MAX_FOLD_VARIANTS = 4;
    private static final int ANCHOR_SCAN_WINDOW = 256;

    private final List<int[]> prefixFoldVariants;
    private final int anchorByteOffset;
    private final List<EncodedFold> anchorVariants;

    private UnicodeCaseInsensitiveLiteral(
        List<int[]> prefixFoldVariants, int anchorByteOffset, List<EncodedFold> anchorVariants) {
      this.prefixFoldVariants = prefixFoldVariants;
      this.anchorByteOffset = anchorByteOffset;
      this.anchorVariants = anchorVariants;
    }

    static Utf8StartAccelerator create(String prefix) {
      int[] codePoints = prefix.codePoints().toArray();
      int stablePrefixBytes = 0;
      int bestRarity = -1;
      int bestOffset = 0;
      List<EncodedFold> bestVariants = null;
      List<int[]> prefixFoldVariants = new ArrayList<>(codePoints.length);
      boolean stablePrefixWidth = true;
      for (int codePoint : codePoints) {
        if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
          return null;
        }
        int[] foldVariants = foldVariants(codePoint);
        if (foldVariants == null) {
          return null;
        }
        prefixFoldVariants.add(foldVariants);
        if (!stablePrefixWidth) {
          continue;
        }
        List<EncodedFold> variants = encodedFoldVariants(foldVariants);
        int rarity = 255;
        int width = variants.getFirst().bytes.length;
        boolean stableWidth = true;
        for (EncodedFold variant : variants) {
          int variantRarity = 0;
          for (byte value : variant.bytes) {
            variantRarity = Math.max(variantRarity, RarityOracle.exactByteRarity(value & 0xFF));
          }
          rarity = Math.min(rarity, variantRarity);
          stableWidth &= variant.bytes.length == width;
        }
        if (rarity > bestRarity) {
          bestRarity = rarity;
          bestOffset = stablePrefixBytes;
          bestVariants = variants;
        }
        // A later anchor has no fixed byte offset if an earlier fold changes UTF-8 width.
        if (!stableWidth) {
          stablePrefixWidth = false;
        } else {
          stablePrefixBytes += width;
        }
      }
      return bestVariants == null
          ? null
          : new UnicodeCaseInsensitiveLiteral(prefixFoldVariants, bestOffset, bestVariants);
    }

    private static int[] foldVariants(int codePoint) {
      CharClassBuilder builder = new CharClassBuilder();
      UnicodeCaseFolding.addUnicodeFoldedRange(builder, codePoint, codePoint);
      org.safere.CharClass closure = builder.build();
      if (closure.numRunes() > MAX_FOLD_VARIANTS) {
        return null;
      }
      int[] variants = new int[closure.numRunes()];
      int count = 0;
      for (int i = 0; i < closure.numRanges(); i++) {
        for (int cp = closure.lo(i); cp <= closure.hi(i); cp++) {
          variants[count++] = cp;
        }
      }
      return variants;
    }

    private static List<EncodedFold> encodedFoldVariants(int[] foldVariants) {
      List<EncodedFold> variants = new ArrayList<>();
      for (int folded : foldVariants) {
        byte[] bytes = new String(Character.toChars(folded)).getBytes(StandardCharsets.UTF_8);
        variants.add(new EncodedFold(bytes, Pattern.literalFailure(bytes)));
      }
      return variants;
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      return new SearchCursorImpl().findCandidate(scanner, fromIndex);
    }

    /** Keeps candidate verification work bounded across one forward search. */
    final class SearchCursorImpl implements SearchCursor {
      private boolean exhausted;
      private long verificationWork;
      private long workLimit = -1;

      @Override
      public int findCandidate(Utf8InputScanner scanner, int fromIndex) {
        int start = Math.max(0, fromIndex);
        if (exhausted) {
          return start;
        }
        if (anchorByteOffset > scanner.length() - start) {
          return -1;
        }
        if (workLimit < 0) {
          workLimit = WorkLimit.forRemaining(scanner.length() - start);
        }
        int searchFrom = start + anchorByteOffset;
        while (searchFrom < scanner.length()) {
          int windowEnd =
              searchFrom + Math.min(ANCHOR_SCAN_WINDOW, scanner.length() - searchFrom) - 1;
          int nextHit = Integer.MAX_VALUE;
          for (EncodedFold variant : anchorVariants) {
            int hit =
                scanner.indexOfWithin(
                    variant.bytes, variant.failure, searchFrom, Math.min(windowEnd, nextHit - 1));
            if (hit >= 0) {
              nextHit = hit;
              if (hit == searchFrom) {
                break;
              }
            }
          }
          if (nextHit == Integer.MAX_VALUE) {
            searchFrom = windowEnd + 1;
            continue;
          }
          int candidate = nextHit - anchorByteOffset;
          if (candidate >= start
              && scanner.isCodePointBoundary(candidate)
              && matchesPrefix(scanner, candidate)) {
            return candidate;
          }
          verificationWork += prefixFoldVariants.size();
          if (WorkLimit.isExhausted(verificationWork, workLimit)) {
            // A search can call this cursor again at every subsequent byte. Keep the fallback
            // sticky so candidate verification cannot restart from scratch.
            exhausted = true;
            return start;
          }
          searchFrom = nextHit + 1;
        }
        return -1;
      }
    }

    private boolean matchesPrefix(Utf8InputScanner scanner, int candidate) {
      int position = candidate;
      for (int[] foldVariants : prefixFoldVariants) {
        if (position >= scanner.length()) {
          return false;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        long decoded = scanner.decodeForward(position);
        int actual = InputScanner.codePoint(decoded);
        boolean equivalent = false;
        for (int variant : foldVariants) {
          if (actual == variant) {
            equivalent = true;
            break;
          }
        }
        if (!equivalent) {
          return false;
        }
        position = InputScanner.position(decoded);
      }
      return true;
    }

    private static final class EncodedFold {
      private final byte[] bytes;
      private final int[] failure;

      private EncodedFold(byte[] bytes, int[] failure) {
        this.bytes = bytes;
        this.failure = failure;
      }
    }
  }

  record FixedOffset(
      FixedOffsetLiteral fixedOffset,
      CharClassScanInfo charClassPrefix,
      Literal leadingLiteral,
      boolean plainMultiOffset)
      implements Utf8StartAccelerator {

    static FixedOffset create(MultiAnchorDescriptor.StartPlan.FixedOffset plan) {
      Literal leading = null;
      if (plan.leadingLiteral() != null) {
        String prefix = plan.leadingLiteral();
        byte[] utf8 = prefix.getBytes(StandardCharsets.UTF_8);
        // Dense interior hits have already defeated the primary filter. Search any rare prefix
        // byte, including an endpoint, with the existing budgeted scan and linear fallback.
        // Short tails use KMP; an alternate filter needs no retained Horspool shift table.
        leading =
            new Literal(
                utf8,
                Pattern.literalFailure(utf8),
                null,
                RarityOracle.rarestAsciiOffset(prefix, prefix.length()));
      }
      return new FixedOffset(
          plan.fol(),
          plan.leadingClass(),
          leading,
          plan.leadingClass() != null
              && plan.fol().discreteOffsets() != null
              && plan.fol().discreteOffsets().length > 1
              && !plan.leadingClass().isSelective());
    }

    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.LITERAL;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      if (plainMultiOffset) {
        int minOffset = fixedOffset.minOffset();
        return minOffset > scanner.length() - fromIndex
            ? -1
            : findUnfilteredMultiOffsetCandidate(
                scanner, fixedOffset, charClassPrefix, fromIndex + minOffset, fromIndex);
      }
      return nextFixedOffsetCandidate(
          scanner, fixedOffset, charClassPrefix, leadingLiteral, fromIndex);
    }

    private static int nextFixedOffsetCandidate(
        Utf8InputScanner scanner,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo charClassPrefix,
        Literal leadingLiteral,
        int searchFrom) {
      int literalFrom = searchFrom + fixedOffsetLiteral.minOffset();
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      int cheapRejections = 0;
      while (literalFrom <= scanner.length()) {
        int literalStart =
            scanner.indexOf(
                fixedOffsetLiteral.utf8(),
                fixedOffsetLiteral.failure(),
                fixedOffsetLiteral.shifts(),
                literalFrom);
        if (literalStart < 0) {
          return -1;
        }
        if (charClassPrefix != null) {
          if (discreteOffsets != null && discreteOffsets.length == 1) {
            int candidateStart = literalStart - discreteOffsets[0];
            if (candidateStart >= searchFrom) {
              int first =
                  candidateStart < scanner.length() ? scanner.codePointAt(candidateStart) : -1;
              if (first >= 0 && charClassPrefix.contains(first)) {
                return candidateStart;
              }
            }
            literalFrom = literalStart + 1;
            continue;
          } else if (discreteOffsets != null) {
            int resolved =
                resolveMultiOffsetStart(
                    scanner,
                    fixedOffsetLiteral,
                    discreteOffsets,
                    charClassPrefix,
                    literalStart,
                    searchFrom);
            if (resolved >= 0) {
              return resolved;
            }
            literalFrom = literalStart + 1;
            if (++cheapRejections == AcceleratorPolicy.FIXED_OFFSET_LITERAL_CHEAP_REJECTIONS
                && scanner.length() - literalFrom
                    >= AcceleratorPolicy.FIXED_OFFSET_LITERAL_MIN_REMAINING
                && (leadingLiteral != null
                    || charClassPrefix instanceof CharClassScanInfo.AsciiSmallSet)) {
              return findFilteredMultiOffsetCandidate(
                  scanner,
                  fixedOffsetLiteral,
                  charClassPrefix,
                  leadingLiteral,
                  literalFrom,
                  searchFrom);
            }
            continue;
          } else if (fixedOffsetLiteral.minOffset() == fixedOffsetLiteral.maxOffset()) {
            int candidateStart =
                retreatedStartInClass(
                    scanner, fixedOffsetLiteral, charClassPrefix, literalStart, searchFrom);
            if (candidateStart >= 0) {
              return candidateStart;
            }
            literalFrom = literalStart + 1;
            continue;
          }
        }
        return Math.max(
            searchFrom, scanner.retreatByCodePoints(literalStart, fixedOffsetLiteral.maxOffset()));
      }
      return -1;
    }

    /** Alternates monotonic scans, abandoning the leading filter after dense probes. */
    private static int findFilteredMultiOffsetCandidate(
        Utf8InputScanner scanner,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo charClassPrefix,
        Literal leadingLiteral,
        int literalFrom,
        int searchFrom) {
      int minOffset = fixedOffsetLiteral.minOffset();
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      int nextLeading = -1;
      int shortProbes = 0;
      while (literalFrom <= scanner.length()) {
        // A later hit cannot imply a start below this floor, even across widely spaced offsets.
        int leadingFrom = Math.max(searchFrom, literalFrom - fixedOffsetLiteral.maxOffset());
        boolean freshLeading = nextLeading < leadingFrom;
        if (freshLeading) {
          nextLeading =
              leadingLiteral != null
                  ? leadingLiteral.findCandidate(scanner, leadingFrom)
                  : scanner.indexOfCharClass(charClassPrefix, leadingFrom);
        }
        if (nextLeading < 0 || minOffset > scanner.length() - nextLeading) {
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
                scanner, fixedOffsetLiteral, charClassPrefix, nextLiteralFrom, searchFrom);
          }
        }
        literalFrom = nextLiteralFrom;
        int hit =
            scanner.indexOf(
                fixedOffsetLiteral.utf8(),
                fixedOffsetLiteral.failure(),
                fixedOffsetLiteral.shifts(),
                literalFrom);
        if (hit < 0) {
          return -1;
        }
        int resolved =
            resolveMultiOffsetStart(
                scanner, fixedOffsetLiteral, discreteOffsets, charClassPrefix, hit, searchFrom);
        if (resolved >= 0) {
          return resolved;
        }
        literalFrom = hit + 1;
      }
      return -1;
    }

    /** Continues from the established floor after an unprofitable leading probe. */
    private static int findUnfilteredMultiOffsetCandidate(
        Utf8InputScanner scanner,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo charClassPrefix,
        int literalFrom,
        int searchFrom) {
      int[] discreteOffsets = fixedOffsetLiteral.discreteOffsets();
      while (literalFrom <= scanner.length()) {
        int hit =
            scanner.indexOf(
                fixedOffsetLiteral.utf8(),
                fixedOffsetLiteral.failure(),
                fixedOffsetLiteral.shifts(),
                literalFrom);
        if (hit < 0) {
          return -1;
        }
        int resolved =
            resolveMultiOffsetStart(
                scanner, fixedOffsetLiteral, discreteOffsets, charClassPrefix, hit, searchFrom);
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
     * <p>Discrete offsets are only recorded for all-ASCII prefixes, so they are byte counts here.
     * The clamp can then land inside a multi-byte character before the occurrence, so it moves to
     * the next code point boundary: matches only start at boundaries, and callers derive the
     * word-boundary context of the candidate from the code points around it.
     */
    private static int resolveMultiOffsetStart(
        InputScanner scanner,
        FixedOffsetLiteral fixedOffsetLiteral,
        int[] discreteOffsets,
        CharClassScanInfo charClassPrefix,
        int literalStart,
        int searchFrom) {
      for (int i = discreteOffsets.length - 1; i >= 0; i--) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int start = literalStart - discreteOffsets[i];
        if (start >= searchFrom
            && start < scanner.length()
            && charClassPrefix.contains(scanner.codePointAt(start))) {
          int floor = literalStart + 1 - fixedOffsetLiteral.maxOffset();
          while (floor > 0 && floor < start && !scanner.isCodePointBoundary(floor)) {
            floor++;
          }
          return Math.max(searchFrom, Math.min(start, floor));
        }
      }
      return -1;
    }

    /**
     * Returns the start reached by retreating from {@code literalStart} over a fixed number of code
     * points when the leading class admits it, or -1 when the occurrence can be skipped.
     */
    private static int retreatedStartInClass(
        InputScanner scanner,
        FixedOffsetLiteral fixedOffsetLiteral,
        CharClassScanInfo charClassPrefix,
        int literalStart,
        int searchFrom) {
      int candidateStart =
          scanner.retreatByCodePoints(literalStart, fixedOffsetLiteral.maxOffset());
      if (candidateStart >= searchFrom) {
        int first = candidateStart < scanner.length() ? scanner.codePointAt(candidateStart) : -1;
        if (first >= 0 && charClassPrefix.contains(first)) {
          return candidateStart;
        }
      }
      return -1;
    }
  }

  // nonAsciiUtf8 is an internal precomputed UTF-8 byte sequence, never mutated or exposed.
  @SuppressWarnings("ArrayRecordComponent")
  record CharClass(CharClassScanInfo scanInfo, byte[] nonAsciiUtf8, boolean selectiveAsciiRange)
      implements Utf8StartAccelerator {

    CharClass(CharClassScanInfo scanInfo) {
      this(scanInfo, nonAsciiUtf8(scanInfo), scanInfo != null && scanInfo.isSelectiveAsciiRange());
    }

    private static byte[] nonAsciiUtf8(CharClassScanInfo scanInfo) {
      if (scanInfo instanceof CharClassScanInfo.UnicodeSmallSet smallSet) {
        char[] chars = smallSet.chars();
        if (chars.length == 1) {
          return String.valueOf(chars[0]).getBytes(StandardCharsets.UTF_8);
        }
        if (chars.length == 2 && chars[0] < 0x80 && chars[1] >= 0x80) {
          return String.valueOf(chars[1]).getBytes(StandardCharsets.UTF_8);
        }
      }
      return null;
    }

    @Override
    public AcceleratorPolicy policy() {
      return selectiveAsciiRange ? AcceleratorPolicy.ASCII_RANGE : AcceleratorPolicy.CHAR_CLASS;
    }

    @WatchBytecodeSize(
        value = WatchBytecodeSize.Cliff.FREQ_INLINE,
        reason =
            "Utf8StartAccelerator.findNextCandidate calls this for every UTF-8 CharClass start"
                + " candidate on the Dfa, StartRegisterSearch, Matcher and Pattern find paths."
                + " Keep the non-ASCII small-set searches in findNonAsciiSmallSetCandidate.")
    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      CharClassScanInfo info = scanInfo;
      if (info == null) {
        return fromIndex;
      }
      if (nonAsciiUtf8 != null && info instanceof CharClassScanInfo.UnicodeSmallSet smallSet) {
        return findNonAsciiSmallSetCandidate(scanner, smallSet.chars(), fromIndex);
      }
      if (info instanceof CharClassScanInfo.AsciiSmallSet smallSet) {
        char[] chars = smallSet.chars();
        if (chars.length == 1) {
          return scanner.indexOfAscii(chars[0], fromIndex, scanner.length());
        }
        if (chars.length == 2) {
          return scanner.indexOfAsciiPair(chars[0], chars[1], fromIndex, scanner.length());
        }
      }
      return scanner.indexOfCodePointClass(
          info.ranges(), info.bitmap0(), info.bitmap1(), fromIndex, scanner.length());
    }

    /**
     * Searches for one non-ASCII character, or for an ASCII and a non-ASCII character (see {@link
     * #nonAsciiUtf8(CharClassScanInfo)}).
     */
    private int findNonAsciiSmallSetCandidate(
        Utf8InputScanner scanner, char[] chars, int fromIndex) {
      int length = scanner.length();
      if (chars.length == 1) {
        return scanner.indexOfUtf8Sequence(nonAsciiUtf8, fromIndex, length);
      }
      int ascii = chars[0];
      int first = scanner.indexOfAsciiOrNonAscii(ascii, fromIndex, length);
      if (first < 0 || scanner.asciiAt(first) == ascii) {
        return first;
      }
      return scanner.indexOfMixedPair(ascii, nonAsciiUtf8, first, length);
    }
  }

  record Teddy(
      TeddyModel model,
      MultiLiteralHashChain.ByteHashChain shortWindowFallback,
      AcceleratorPolicy policy)
      implements Utf8StartAccelerator {
    Teddy(TeddyModel model) {
      this(model, null, AcceleratorPolicy.VECTOR_MULTI_LITERAL);
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      return findCandidate(scanner, fromIndex, false);
    }

    private int findCandidate(Utf8InputScanner scanner, int fromIndex, boolean exactOnDecline) {
      int window = scanner.length() - fromIndex;
      VectorScanProvider provider = VectorScanProviders.providerFor(ScanKind.TEDDY, window);
      if (provider == null) {
        ScanAudit.record(ScanKind.TEDDY, ScanDirection.FORWARD, window, ScanPath.DECLINED);
        if (exactOnDecline) {
          return model.findAfterDecline(scanner, fromIndex, VectorScanProvider.UNSUPPORTED, true);
        }
        return shortWindowFallback != null
            ? shortWindowFallback.search(scanner, fromIndex)
            : fromIndex;
      }
      int idx =
          provider.indexOfTeddy(
              scanner.bytes(), scanner.offset(), scanner.length(), model, fromIndex);
      if (VectorScanProvider.isResolved(idx)) {
        ScanAudit.record(ScanKind.TEDDY, ScanDirection.FORWARD, window, ScanPath.VECTOR);
        return idx;
      }
      ScanAudit.record(ScanKind.TEDDY, ScanDirection.FORWARD, window, ScanPath.DECLINED);
      return model.findAfterDecline(scanner, fromIndex, idx, exactOnDecline);
    }
  }

  /** Non-Vector UTF-8 multi-literal start accelerator backed by a Wu-Manber 2-gram shift table. */
  record ByteMultiLiteral(MultiLiteralHashChain.ByteHashChain hashChain)
      implements Utf8StartAccelerator {
    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.MULTI_LITERAL;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      return hashChain.search(scanner, fromIndex);
    }
  }

  /**
   * Scans a required interior class following an exact-width ASCII prefix.
   *
   * <p>ASCII offsets are also byte offsets. After a bounded number of cheap leading-check failures,
   * scans jump to the next leading-class hit before resuming the interior scan. Both scans advance
   * monotonically, including when interior hits are dense and leading hits are absent. ASCII
   * leading hits exclude continuation-byte starts.
   */
  record FixedOffsetClass(CharClassScanInfo scanInfo, int offset, CharClassScanInfo leadingClass)
      implements Utf8StartAccelerator {
    @Override
    public AcceleratorPolicy policy() {
      return AcceleratorPolicy.CHAR_CLASS;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      int start = Math.max(0, fromIndex);
      if (offset >= scanner.length() - start) {
        return -1;
      }
      int position = start + offset;
      int cheapRejections = 0;
      while (position < scanner.length()) {
        int hit =
            scanner.indexOfCodePointClass(
                scanInfo.ranges(),
                scanInfo.bitmap0(),
                scanInfo.bitmap1(),
                position,
                scanner.length());
        if (hit < 0) {
          return -1;
        }
        int candidate = hit - offset;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (leadingClass.contains(scanner.asciiAt(candidate))) {
          return candidate;
        }
        if (cheapRejections < AcceleratorPolicy.FIXED_OFFSET_CLASS_CHEAP_REJECTIONS) {
          cheapRejections++;
          position = hit + 1;
          continue;
        }
        int[] leadingRanges = leadingClass.ranges();
        // A singleton leading class can reuse the dedicated byte scanner.
        int nextLeading =
            leadingRanges.length == 2 && leadingRanges[0] == leadingRanges[1]
                ? scanner.indexOfAscii(leadingRanges[0], candidate + 1, scanner.length())
                : scanner.indexOfCharClass(leadingClass, candidate + 1);
        if (nextLeading < 0 || offset >= scanner.length() - nextLeading) {
          return -1;
        }
        position = nextLeading + offset;
      }
      return -1;
    }
  }

  record LeadingExpansion(
      CharClassScanInfo leadingClass,
      int minRepetition,
      int maxRepetition,
      boolean hasLeadingAssertions,
      boolean wideLeadingClass,
      ExcludedSet excludedSet,
      Utf8StartAccelerator inner,
      InnerLiteralSet innerLiterals)
      implements Utf8StartAccelerator {

    /**
     * The code points a wide leading class excludes, split into ASCII members and the UTF-8
     * encodings of the others. Surrogates never occur in valid UTF-8 and are left out.
     */
    // Arrays are immutable, privately owned scanner metadata; array identity is never observed.
    @SuppressWarnings("ArrayRecordComponent")
    record ExcludedSet(int[] ascii, byte[][] nonAscii) {
      /**
       * Returns the excluded set when a forward search for it can stand in for the backward walk:
       * the repetition must be unbounded with at most one required repetition. Otherwise null.
       */
      static ExcludedSet of(MultiAnchorDescriptor.StartPlan.LeadingExpansion le) {
        int[] excluded = MultiAnchorCompiler.excludedCodePoints(le.leadingClass());
        if (excluded == null || le.minRepetition() > 1 || le.maxRepetition() != Integer.MAX_VALUE) {
          return null;
        }
        return new ExcludedSet(
            Arrays.stream(excluded).filter(cp -> cp < 0x80).toArray(),
            Arrays.stream(excluded)
                .filter(cp ->
                    cp >= 0x80 && (cp > Character.MAX_VALUE || !Character.isSurrogate((char) cp)))
                .mapToObj(cp -> Character.toString(cp).getBytes(StandardCharsets.UTF_8))
                .toArray(byte[][]::new));
      }

      /**
       * Returns false only when {@code [from, to)} holds no excluded code point. With non-ASCII
       * members and up to three ASCII members, any non-ASCII byte also counts as a possible hit.
       */
      boolean mayContain(Utf8InputScanner scanner, int from, int to) {
        boolean anyNonAscii = nonAscii.length > 0;
        int hit =
            switch (ascii.length) {
              case 1 ->
                  anyNonAscii
                      ? scanner.indexOfAsciiOrNonAscii(ascii[0], from, to)
                      : scanner.indexOfAscii(ascii[0], from, to);
              case 2 ->
                  anyNonAscii
                      ? scanner.indexOfAsciiPairOrNonAscii(ascii[0], ascii[1], from, to)
                      : scanner.indexOfAsciiPair(ascii[0], ascii[1], from, to);
              case 3 ->
                  anyNonAscii
                      ? scanner.indexOfAsciiTripleOrNonAscii(ascii[0], ascii[1], ascii[2], from, to)
                      : scanner.indexOfAsciiTriple(ascii[0], ascii[1], ascii[2], from, to);
              default -> indexOfAny(scanner, from, to);
            };
        return hit >= 0 && hit < to;
      }

      private int indexOfAny(Utf8InputScanner scanner, int from, int to) {
        for (int c : ascii) {
          int hit = scanner.indexOfAscii(c, from, to);
          if (hit >= 0) {
            return hit;
          }
        }
        for (byte[] sequence : nonAscii) {
          int hit = scanner.indexOfUtf8Sequence(sequence, from, to);
          if (hit >= 0) {
            return hit;
          }
        }
        return -1;
      }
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

    /**
     * Returns whether a window is too short for the Teddy scan. A required leading class needs the
     * position of a literal, and without Teddy that takes a search per literal, which is slower
     * than the DFA.
     */
    private boolean leavesShortWindowToDfa(int window) {
      return minRepetition > 0
          && inner instanceof Teddy
          && VectorScanProviders.providerForPolicy(ScanKind.TEDDY, window) == null;
    }

    int findInnerCandidate(Utf8InputScanner scanner, int searchPos) {
      if (innerLiterals != null) {
        return innerLiterals.indexOf(scanner, searchPos);
      }
      if (wideLeadingClass && inner instanceof Literal lit && lit.prefixUtf8() != null) {
        // Search the way the UTF-8 reject prefilter does, since find() skips that prefilter when
        // this search subsumes it (see Pattern.startSubsumesFindReject).
        return scanner.indexOfInTail(lit.prefixUtf8(), lit.prefixUtf8Failure(), searchPos);
      }
      if (minRepetition > 0) {
        // A resume position is only a lower bound. Repeatedly rejecting it for too few leading
        // characters would restart the inner scan without giving the DFA a chance to take over.
        if (inner instanceof Teddy teddy) {
          return teddy.findCandidate(scanner, searchPos, true);
        }
        if (inner instanceof MultiLiteral multiLiteral) {
          return multiLiteral.findCandidate(scanner, searchPos, true);
        }
      }
      return Utf8StartAccelerator.findNextCandidate(inner, scanner, searchPos);
    }

    int expandBackward(Utf8InputScanner scanner, int innerMatch, int fromIndex) {
      int start = innerMatch;
      int count = 0;
      while (start > fromIndex) {
        int cp = scanner.singleUnitCodePointBefore(start);
        int prevPos;
        if (cp >= 0) {
          prevPos = start - 1;
        } else {
          long decoded = scanner.decodeBackward(start);
          cp = InputScanner.codePoint(decoded);
          prevPos = InputScanner.position(decoded);
        }
        if (!leadingClass.contains(cp)) {
          break;
        }
        if (count + 1 > maxRepetition) {
          break;
        }
        count++;
        start = prevPos;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(innerMatch - start + 1);
      }
      return start;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      return findCandidate(scanner, fromIndex, null);
    }

    @MaxBytecodeSize(
        value = 420,
        reason =
            "Loop root: the leading-expansion candidate scan (two nested loops), compiled on its"
                + " own.")
    int findCandidate(Utf8InputScanner scanner, int fromIndex, LeadingExpansionCursor cursor) {
      int floor = Math.max(0, fromIndex);
      int textLen = scanner.length();
      // A wide class's walk covers the rest of the line, so a skip shorter than
      // MIN_WIDE_LEADING_SKIP saves less than the literal scan and the walk cost. Such searches
      // start at the search start, as they would with no start plan.
      if (wideLeadingClass && textLen - floor < MultiAnchorCompiler.MIN_WIDE_LEADING_SKIP) {
        return floor;
      }
      if (leavesShortWindowToDfa(textLen - floor)) {
        return floor;
      }
      boolean useCursor =
          cursor != null
              && (floor >= textLen
                  || scanner.singleUnitCodePointAt(floor) >= 0
                  || scanner.isCodePointBoundary(floor));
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
        int innerMatch = findInnerCandidate(scanner, searchPos);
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
        if (excludedSet != null
            && searchPos == floor
            && innerMatch > floor
            && !excludedSet.mayContain(scanner, floor, innerMatch)) {
          return floor;
        }
        int start = innerMatch;
        int count = 0;
        int latestStart = minRepetition == 0 ? innerMatch : -1;
        while (start > floor) {
          int cp = scanner.singleUnitCodePointBefore(start);
          int prevPos;
          if (cp >= 0) {
            prevPos = start - 1;
          } else {
            long decoded = scanner.decodeBackward(start);
            cp = InputScanner.codePoint(decoded);
            prevPos = InputScanner.position(decoded);
          }
          if (!leadingClass.contains(cp)) {
            break;
          }
          if (count + 1 > maxRepetition) {
            break;
          }
          count++;
          start = prevPos;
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
  }

  record MultiLiteral(MultiLiteralInfo info, TeddyModel teddyModel, AcceleratorPolicy policy)
      implements Utf8StartAccelerator {
    MultiLiteral(MultiLiteralInfo info, TeddyModel teddyModel) {
      this(info, teddyModel, AcceleratorPolicy.VECTOR_MULTI_LITERAL);
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      return findCandidate(scanner, fromIndex, false);
    }

    private int findCandidate(Utf8InputScanner scanner, int fromIndex, boolean exactOnDecline) {
      int window = scanner.length() - fromIndex;
      VectorScanProvider provider = VectorScanProviders.providerFor(ScanKind.MULTI_LITERAL, window);
      if (provider != null) {
        int idx =
            provider.indexOfMultiLiteral(
                scanner.bytes(),
                scanner.offset(),
                scanner.length(),
                info.literals(),
                info.anchorChars(),
                info.anchorOffsets(),
                info.anchorRanges(),
                info.minLength(),
                teddyModel,
                fromIndex);
        if (VectorScanProvider.isResolved(idx)) {
          ScanAudit.record(ScanKind.MULTI_LITERAL, ScanDirection.FORWARD, window, ScanPath.VECTOR);
          return idx;
        }
        ScanAudit.record(ScanKind.MULTI_LITERAL, ScanDirection.FORWARD, window, ScanPath.DECLINED);
        return teddyModel != null
            ? teddyModel.findAfterDecline(scanner, fromIndex, idx, exactOnDecline)
            : fromIndex;
      }
      ScanAudit.record(ScanKind.MULTI_LITERAL, ScanDirection.FORWARD, window, ScanPath.SCALAR);
      return findScalar(scanner, fromIndex);
    }

    private int findScalar(Utf8InputScanner scanner, int fromIndex) {
      int len = scanner.length();
      int minLen = info.minLength();
      String[] literals = info.literals();
      char[] anchorChars = info.anchorChars();
      int[] anchorOffsets = info.anchorOffsets();
      byte[] bytes = scanner.bytes();
      int offset = scanner.offset();
      long verificationWork = 0;
      long workLimit = WorkLimit.forRemaining(len - fromIndex);

      for (int i = fromIndex; i <= len - minLen; i++) {
        int val = bytes[offset + i] & 0xFF;
        for (int k = 0; k < literals.length; k++) {
          if (val == (anchorChars[k] & 0xFF)) {
            String lit = literals[k];
            int start = i - anchorOffsets[k];
            if (WorkLimit.candidateInBounds(start, fromIndex, len, lit.length())) {
              if (WorkCounterConfig.ENABLED) {
                WorkCounter.record(lit.length());
              }
              if (Ascii.regionMatches(bytes, offset + start, lit, lit.length())) {
                return start;
              }
              verificationWork += lit.length();
              if (WorkLimit.isExhausted(verificationWork, workLimit)) {
                return fromIndex;
              }
            }
          }
        }
      }
      return -1;
    }
  }

  /**
   * UTF-8 counterpart of {@link StringStartAccelerator.LineAnchor}.
   *
   * <p>Scans for a leading literal or selective character class when present and verifies {@link
   * #isBeginLine}, falling back to SWAR/byte line-start stepping after {@link
   * AcceleratorPolicy#LINE_ANCHOR_FALSE_HIT_LIMIT} dense non-line-start hits to keep worst-case
   * work strictly linear. Without a selective inner plan, steps directly between line starts using
   * single-byte LF scanning in {@code UNIX_LINES} mode or SWAR LF/CR/non-ASCII scanning in default
   * mode.
   */
  record LineAnchor(
      StartAcceleration startAcceleration,
      Utf8StartAccelerator inner,
      int innerMinStride,
      boolean unixLines,
      AcceleratorPolicy policy)
      implements Utf8StartAccelerator {

    static LineAnchor create(
        MultiAnchorDescriptor.StartPlan.LineAnchor plan,
        boolean hasWordBoundary,
        boolean unixLines) {
      StartAcceleration acceleration = plan.acceleration();
      if (!acceleration.requireLineStart) {
        return null;
      }
      MultiAnchorDescriptor.StartPlan innerPlan = plan.innerPlan();
      if (innerPlan instanceof MultiAnchorDescriptor.StartPlan.Literal lit) {
        Utf8StartAccelerator inner = Utf8StartAccelerator.create(lit, hasWordBoundary, unixLines);
        if (inner != null && !(inner instanceof UnicodeCaseInsensitiveLiteral)) {
          int minLen =
              inner instanceof Literal literal
                  ? literal.prefixUtf8().length
                  : lit.prefix().length();
          int minStride = Math.max(AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE, minLen);
          return new LineAnchor(
              acceleration, inner, minStride, unixLines, AcceleratorPolicy.LINE_ANCHOR_LITERAL);
        }
      }
      if (hasWordBoundary) {
        return null;
      }
      if (innerPlan instanceof MultiAnchorDescriptor.StartPlan.CharClass cc) {
        Utf8StartAccelerator inner = Utf8StartAccelerator.create(cc, false, unixLines);
        if (inner != null) {
          return new LineAnchor(
              acceleration,
              inner,
              AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE,
              unixLines,
              AcceleratorPolicy.LINE_ANCHOR_CHAR_CLASS);
        }
      }
      // Without a selective inner plan, an ASCII first-char filter, or LF-only UNIX_LINES scanning,
      // every line start is a candidate and default-mode terminator scanning must also inspect
      // non-ASCII bytes; the UTF-8 DFA already steps across every line without accelerator churn.
      if (acceleration.asciiStart == null && !unixLines) {
        return null;
      }
      return new LineAnchor(
          acceleration,
          null,
          AcceleratorPolicy.LINE_ANCHOR_MIN_FALSE_HIT_STRIDE,
          unixLines,
          AcceleratorPolicy.LINE_ANCHOR);
    }

    @Override
    public AcceleratorPolicy policy() {
      return policy;
    }

    int findCandidate(Utf8InputScanner scanner, int fromIndex) {
      if (inner != null) {
        return findWithInner(scanner, fromIndex);
      }
      return findByLineStarts(scanner, fromIndex);
    }

    private int findWithInner(Utf8InputScanner scanner, int fromIndex) {
      int pos = Math.max(0, fromIndex);
      int length = scanner.length();
      if (pos >= length) {
        return -1;
      }
      byte[] bytes = scanner.bytes();
      int base = scanner.offset();
      int denseFalseHits = 0;
      int lastHit = pos;
      while (pos < length) {
        int hit = findInnerCandidate(scanner, pos);
        if (hit < 0) {
          return -1;
        }
        if (isBeginLine(scanner, hit, unixLines)) {
          return hit;
        }
        if (hit - lastHit < innerMinStride) {
          if (++denseFalseHits == AcceleratorPolicy.LINE_ANCHOR_FALSE_HIT_LIMIT) {
            return findByLineStartsAfter(scanner, hit);
          }
        } else {
          denseFalseHits = 0;
        }
        lastHit = hit;
        pos = hit + 1;
        // Advance past UTF-8 continuation bytes so the next scan starts on a code-point boundary.
        while (pos < length && (bytes[base + pos] & 0xC0) == 0x80) {
          pos++;
        }
      }
      return -1;
    }

    private int findInnerCandidate(Utf8InputScanner scanner, int fromIndex) {
      return switch (inner) {
        case Literal lit -> lit.findCandidate(scanner, fromIndex);
        case CaseInsensitiveLiteral cil -> cil.findCandidate(scanner, fromIndex);
        case CharClass cc -> cc.findCandidate(scanner, fromIndex);
        default -> fromIndex;
      };
    }

    private int findByLineStartsAfter(Utf8InputScanner scanner, int pos) {
      int lineStart = nextLineStartAfter(scanner, pos, unixLines);
      while (lineStart >= 0) {
        if (matchesInnerFirstUnit(scanner, lineStart)) {
          return lineStart;
        }
        lineStart = nextLineStartAfter(scanner, lineStart, unixLines);
      }
      return -1;
    }

    private boolean matchesInnerFirstUnit(Utf8InputScanner scanner, int pos) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      return switch (inner) {
        case Literal lit ->
            lit.prefixUtf8().length == 0
                || scanner.bytes()[scanner.offset() + pos] == lit.prefixUtf8()[0];
        case CaseInsensitiveLiteral cil -> {
          int b = scanner.asciiAt(pos);
          yield b >= 0 && Ascii.equalsIgnoreCase(b, cil.prefix().charAt(0));
        }
        case CharClass cc ->
            cc.scanInfo().isAscii()
                ? cc.scanInfo().contains(scanner.asciiAt(pos))
                : cc.scanInfo().contains(scanner.codePointAt(pos));
        default -> true;
      };
    }

    private int findByLineStarts(Utf8InputScanner scanner, int fromIndex) {
      int pos = Math.max(0, fromIndex);
      int length = scanner.length();
      if (pos >= length) {
        return -1;
      }
      if (!isBeginLine(scanner, pos, unixLines)) {
        pos = nextLineStartAfter(scanner, pos, unixLines);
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
        if (asciiStart.contains(scanner.asciiAt(pos))) {
          return pos;
        }
        pos = nextLineStartAfter(scanner, pos, unixLines);
      }
      return -1;
    }

    /**
     * Returns whether {@code pos} is a Java multiline line start within {@code scanner}. Recognizes
     * LF only in {@code UNIX_LINES} mode, or all five Java terminators ({@code \n}, {@code \r},
     * {@code U+0085} = {@code C2 85}, {@code U+2028} = {@code E2 80 A8}, {@code U+2029} = {@code E2
     * 80 A9}) otherwise, never matching between {@code \r} and {@code \n} or after a trailing
     * terminator at {@code scanner.length()}.
     */
    private static boolean isBeginLine(Utf8InputScanner scanner, int pos, boolean unixLines) {
      int length = scanner.length();
      if (pos <= 0) {
        return pos == 0 && length > 0;
      }
      if (pos >= length) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      byte[] bytes = scanner.bytes();
      int base = scanner.offset();
      int prev = bytes[base + pos - 1] & 0xFF;
      if (unixLines) {
        return prev == '\n';
      }
      if (prev == '\n') {
        return true;
      }
      if (prev == '\r') {
        return (bytes[base + pos] & 0xFF) != '\n';
      }
      if (prev < 0x80) {
        return false;
      }
      if (prev == 0x85) {
        return pos >= 2 && (bytes[base + pos - 2] & 0xFF) == 0xC2;
      }
      return (prev == 0xA8 || prev == 0xA9)
          && pos >= 3
          && (bytes[base + pos - 2] & 0xFF) == 0x80
          && (bytes[base + pos - 3] & 0xFF) == 0xE2;
    }

    @MaxBytecodeSize(value = 460, reason = "Loop root: the line-start scan, compiled on its own.")
    private static int nextLineStartAfter(Utf8InputScanner scanner, int from, boolean unixLines) {
      int length = scanner.length();
      if (from >= length) {
        return -1;
      }
      byte[] bytes = scanner.bytes();
      int base = scanner.offset();
      int first = bytes[base + from] & 0xFF;
      if (first == '\n') {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        return from + 1 < length ? from + 1 : -1;
      }
      if (unixLines) {
        int nl = scanner.indexOfAscii('\n', from + 1, length);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        return nl >= 0 && nl + 1 < length ? nl + 1 : -1;
      }
      int pos = from;
      while (pos < length) {
        int hit = scanner.indexOfAsciiPairOrNonAscii('\n', '\r', pos, length);
        if (hit < 0) {
          return -1;
        }
        int b = bytes[base + hit] & 0xFF;
        if (b == '\n') {
          return hit + 1 < length ? hit + 1 : -1;
        }
        if (b == '\r') {
          int next = hit + 1;
          if (next < length && (bytes[base + next] & 0xFF) == '\n') {
            next++;
          }
          return next < length ? next : -1;
        }
        // Scan consecutive non-ASCII bytes inline so prose in non-Latin scripts does not restart
        // the SWAR scanner on every character. Only U+0085 (C2 85), U+2028 (E2 80 A8), and U+2029
        // (E2 80 A9) are non-ASCII Java line terminators; 0xC2 and 0xE2 are exclusively lead bytes.
        int p = hit;
        while (p < length) {
          int v = bytes[base + p] & 0xFF;
          if (v < 0x80) {
            break;
          }
          if (WorkCounterConfig.ENABLED && p > hit) {
            WorkCounter.record();
          }
          if (v == 0xC2 && p + 1 < length && (bytes[base + p + 1] & 0xFF) == 0x85) {
            return p + 2 < length ? p + 2 : -1;
          }
          if (v == 0xE2
              && p + 2 < length
              && (bytes[base + p + 1] & 0xFF) == 0x80
              && ((bytes[base + p + 2] & 0xFF) == 0xA8 || (bytes[base + p + 2] & 0xFF) == 0xA9)) {
            return p + 3 < length ? p + 3 : -1;
          }
          p++;
        }
        pos = p;
      }
      return -1;
    }
  }
}

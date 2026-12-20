// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.safere.Pattern.EndAnchoredCharClassInfo;
import org.safere.Pattern.SuffixInfo;

/**
 * Whole-input rejection filter (Tier 0 acceleration).
 *
 * <p>Rejects match attempts in O(1) / fast linear scan before invoking automata when mandatory
 * tokens or character classes are absent anywhere in the input.
 */
sealed interface RejectPrefilter
    permits RejectPrefilter.Literal,
        RejectPrefilter.CharClass,
        RejectPrefilter.DisjointLiterals,
        RejectPrefilter.EndAnchoredSuffix,
        RejectPrefilter.EndAnchoredCharClass,
        RejectPrefilter.Composite {

  /**
   * Returns whether the input starting from {@code searchFrom} can be rejected. Callers pass either
   * a non-null {@code text} or a non-null {@code scanner}.
   */
  boolean canReject(String text, InputScanner scanner, int searchFrom, EnginePathOptions options);

  /**
   * Checks the input before the first split delimiter. Searches for alternatives use bounded
   * windows so an absent alternative cannot force a search of the entire unread tail.
   */
  default boolean canRejectBeforeSplitStream(String text, EnginePathOptions options) {
    return canReject(text, null, 0, options);
  }

  /** Returns the strategy that rejected the input, or {@code null} if it cannot be rejected. */
  default MatchStrategy rejectionStrategy(
      String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
    return canReject(text, scanner, searchFrom, options) ? strategy() : null;
  }

  /**
   * Like {@link #canReject}, for the tail of a short input after its first start candidate. On
   * success that tail is scanned again by the automaton, so filters may pick a search with a lower
   * fixed cost.
   */
  default boolean canRejectTail(
      String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.beginSubReject(RouteStage.REJECT_TAIL);
      try {
        return canReject(text, scanner, searchFrom, options);
      } finally {
        RouteTrace.endSubReject();
      }
    }
    return canReject(text, scanner, searchFrom, options);
  }

  /** Like {@link #rejectionStrategy}, using {@link #canRejectTail}. */
  default MatchStrategy tailRejectionStrategy(
      String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
    return canRejectTail(text, scanner, searchFrom, options) ? strategy() : null;
  }

  /**
   * Like {@link #canReject}, for a bounded suffix probe near the end of an input (where the caller
   * caps {@code length - tailStart} to a small window). Unlike {@link #canReject}, small
   * character-class sets still run when {@code tailStart > 0} because the scanned window is
   * bounded.
   */
  default boolean canRejectBoundedSuffix(
      String text, InputScanner scanner, int tailStart, EnginePathOptions options) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.beginSubReject(0);
      try {
        return canReject(text, scanner, tailStart, options);
      } finally {
        RouteTrace.endSubReject();
      }
    }
    return canReject(text, scanner, tailStart, options);
  }

  MatchStrategy strategy();

  /** Restores scalar rejection that can suppress low-half starts in independent String input. */
  default MatchStrategy regionCharClassRejectionStrategy(
      InputScanner scanner, int start, int end, RegionClassSearch searches) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enterRejectFirst();
    }
    if (this instanceof CharClass cc) {
      return cc.rejectsRegion(scanner, start, end, searches) ? cc.strategy() : null;
    }
    if (this instanceof Composite composite) {
      // Composite construction flattens children. Other filters cannot suppress an NFA match
      // solely because its candidate starts inside a surrogate pair.
      for (RejectPrefilter filter : composite.filters()) {
        if (filter instanceof CharClass cc && cc.rejectsRegion(scanner, start, end, searches)) {
          return cc.strategy();
        }
      }
    }
    return null;
  }

  /** Checks only terminal filters, whose work is bounded by the pattern rather than the input. */
  default MatchStrategy endAnchoredRejectionStrategy(
      InputScanner scanner, int searchFrom, EnginePathOptions options) {
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.beginSubReject(0);
      try {
        String text =
            scanner instanceof StringInputScanner stringScanner ? stringScanner.text() : null;
        if (this instanceof EndAnchoredSuffix || this instanceof EndAnchoredCharClass) {
          return rejectionStrategy(text, scanner, searchFrom, options);
        }
        if (this instanceof Composite composite) {
          for (RejectPrefilter filter : composite.filters()) {
            if (filter instanceof EndAnchoredSuffix || filter instanceof EndAnchoredCharClass) {
              MatchStrategy strategy = filter.rejectionStrategy(text, scanner, searchFrom, options);
              if (strategy != null) {
                return strategy;
              }
            }
          }
        }
        return null;
      } finally {
        RouteTrace.endSubReject();
      }
    }
    String text = scanner instanceof StringInputScanner stringScanner ? stringScanner.text() : null;
    if (this instanceof EndAnchoredSuffix || this instanceof EndAnchoredCharClass) {
      return rejectionStrategy(text, scanner, searchFrom, options);
    }
    if (this instanceof Composite composite) {
      // Composite construction flattens the filters, so this remains an iterative bounded walk.
      for (RejectPrefilter filter : composite.filters()) {
        if (filter instanceof EndAnchoredSuffix || filter instanceof EndAnchoredCharClass) {
          MatchStrategy rejection = filter.rejectionStrategy(text, scanner, searchFrom, options);
          if (rejection != null) {
            return rejection;
          }
        }
      }
    }
    return null;
  }

  /**
   * Drops {@link DisjointLiterals} when UTF-8 start acceleration is already active, so {@code
   * find()} does not add multi-literal full-input scans ahead of a single-pass start accelerator.
   */
  static RejectPrefilter withoutDisjointLiterals(RejectPrefilter filter) {
    if (filter instanceof DisjointLiterals) {
      return null;
    }
    if (filter instanceof Composite(RejectPrefilter[] filters)) {
      List<RejectPrefilter> kept = null;
      for (int i = 0; i < filters.length; i++) {
        if (filters[i] instanceof DisjointLiterals) {
          if (kept == null) {
            kept = new ArrayList<>(filters.length - 1);
            for (int j = 0; j < i; j++) {
              kept.add(filters[j]);
            }
          }
        } else if (kept != null) {
          kept.add(filters[i]);
        }
      }
      if (kept == null) {
        return filter;
      }
      if (kept.isEmpty()) {
        return null;
      }
      return kept.size() == 1
          ? kept.getFirst()
          : new Composite(kept.toArray(RejectPrefilter[]::new));
    }
    return filter;
  }

  /**
   * Drops any {@link Literal} whose required substring is contained in {@code coveredLiteral}, so
   * UTF-8 {@code find()} does not scan the whole input twice when a {@link
   * Utf8StartAccelerator.FixedOffset} accelerator already searches for {@code coveredLiteral}.
   */
  static RejectPrefilter withoutLiteral(RejectPrefilter filter, String coveredLiteral) {
    if (filter instanceof Literal lit && coveredLiteral.contains(lit.literal())) {
      return null;
    }
    if (filter instanceof Composite(RejectPrefilter[] filters)) {
      List<RejectPrefilter> kept = null;
      for (int i = 0; i < filters.length; i++) {
        if (filters[i] instanceof Literal lit && coveredLiteral.contains(lit.literal())) {
          if (kept == null) {
            kept = new ArrayList<>(filters.length - 1);
            for (int j = 0; j < i; j++) {
              kept.add(filters[j]);
            }
          }
        } else if (kept != null) {
          kept.add(filters[i]);
        }
      }
      if (kept == null) {
        return filter;
      }
      if (kept.isEmpty()) {
        return null;
      }
      return kept.size() == 1
          ? kept.getFirst()
          : new Composite(kept.toArray(RejectPrefilter[]::new));
    }
    return filter;
  }

  /**
   * Drops any {@link Literal} or {@link CharClass} satisfied by every occurrence of {@code
   * coveredLiteral} (under ASCII case folding when {@code foldCase} is true), without consulting or
   * recording runtime search work.
   */
  static RejectPrefilter withoutCoveredByLiteral(
      RejectPrefilter filter, String coveredLiteral, boolean foldCase) {
    if (filter == null || coveredLiteral == null || coveredLiteral.isEmpty()) {
      return filter;
    }
    if (isCoveredByLiteral(filter, coveredLiteral, foldCase)) {
      return null;
    }
    if (filter instanceof Composite(RejectPrefilter[] filters)) {
      List<RejectPrefilter> kept = null;
      for (int i = 0; i < filters.length; i++) {
        if (isCoveredByLiteral(filters[i], coveredLiteral, foldCase)) {
          if (kept == null) {
            kept = new ArrayList<>(filters.length - 1);
            for (int j = 0; j < i; j++) {
              kept.add(filters[j]);
            }
          }
        } else if (kept != null) {
          kept.add(filters[i]);
        }
      }
      if (kept == null) {
        return filter;
      }
      if (kept.isEmpty()) {
        return null;
      }
      return kept.size() == 1
          ? kept.getFirst()
          : new Composite(kept.toArray(RejectPrefilter[]::new));
    }
    return filter;
  }

  private static boolean isCoveredByLiteral(
      RejectPrefilter filter, String coveredLiteral, boolean foldCase) {
    if (filter instanceof Literal lit) {
      return !foldCase && coveredLiteral.contains(lit.literal());
    }
    if (filter instanceof CharClass cc) {
      return !cc.utf16CodeUnitScan() && cc.isCoveredByLiteral(coveredLiteral, foldCase);
    }
    return false;
  }

  static RejectPrefilter create(MultiAnchorDescriptor descriptor) {
    return create(descriptor, false);
  }

  static RejectPrefilter create(MultiAnchorDescriptor descriptor, boolean searchesEveryUtf16Unit) {
    if (descriptor == null) {
      return null;
    }
    return create(descriptor.rejectPlan(), searchesEveryUtf16Unit);
  }

  static RejectPrefilter create(MultiAnchorDescriptor.RejectPlan plan) {
    return create(plan, false);
  }

  @ColdPath("Compile time.")
  static RejectPrefilter create(
      MultiAnchorDescriptor.RejectPlan plan, boolean searchesEveryUtf16Unit) {
    if (plan == null || plan instanceof MultiAnchorDescriptor.RejectPlan.None) {
      return null;
    }
    return switch (plan) {
      case MultiAnchorDescriptor.RejectPlan.None ignored -> null;
      case MultiAnchorDescriptor.RejectPlan.RequiredLiteral l -> Literal.create(l.literal());
      case MultiAnchorDescriptor.RejectPlan.RequiredCharClass c ->
          CharClass.create(c.scanInfo(), searchesEveryUtf16Unit);
      case MultiAnchorDescriptor.RejectPlan.DisjointLiterals d ->
          DisjointLiterals.create(d.literals());
      case MultiAnchorDescriptor.RejectPlan.EndAnchoredSuffix s ->
          EndAnchoredSuffix.create(s.suffix());
      case MultiAnchorDescriptor.RejectPlan.EndAnchoredCharClass ecc ->
          EndAnchoredCharClass.create(ecc.charClass());
      case MultiAnchorDescriptor.RejectPlan.Composite comp -> {
        List<RejectPrefilter> list = new ArrayList<>();
        for (MultiAnchorDescriptor.RejectPlan p : comp.plans()) {
          RejectPrefilter filter = create(p, searchesEveryUtf16Unit);
          if (filter != null) {
            if (filter instanceof Composite subComp) {
              list.addAll(List.of(subComp.filters()));
            } else {
              list.add(filter);
            }
          }
        }
        if (list.isEmpty()) {
          yield null;
        }
        if (list.size() == 1) {
          yield list.get(0);
        }
        yield new Composite(list.toArray(RejectPrefilter[]::new));
      }
    };
  }

  @SuppressWarnings("ArrayRecordComponent")
  record Literal(
      String literal,
      byte[] utf8,
      int[] failure,
      int[] shifts,
      int utf8AnchorOffset,
      int anchorOffset,
      char anchor)
      implements RejectPrefilter {

    // Minimum exact-case rarity advantage over both end bytes required to switch the UTF-8
    // literal scan from its first-and-last-byte filter to the String search's interior anchor.
    private static final int MIN_UTF8_ANCHOR_RARITY_MARGIN = 4;

    static Literal create(String literal) {
      byte[] utf8 = literal.getBytes(StandardCharsets.UTF_8);
      int[] failure = Pattern.literalFailure(utf8);
      int[] shifts = Pattern.literalShifts(utf8);
      int anchorOffset = StringLiteralSearch.anchorOffset(literal);
      return new Literal(
          literal,
          utf8,
          failure,
          shifts,
          utf8AnchorOffset(literal, utf8, anchorOffset),
          anchorOffset,
          StringLiteralSearch.anchorAt(literal, anchorOffset));
    }

    /**
     * Returns the byte offset of the String search's anchor character for the UTF-8 search, or the
     * offset of a rare byte, or {@code -1} to search with the first and last bytes.
     *
     * <p>The UTF-8 search otherwise filters candidates on the literal's first and last bytes. That
     * pair is usually more selective than any single byte, but in structured text it can recur at
     * the literal's length apart: {@code " took="} matches the first and last bytes of every {@code
     * " path="} in a log line. The String search keys on the rarest character instead, {@code 'k'}
     * there. Use that character when it is an interior byte rarer than both ends by at least {@link
     * #MIN_UTF8_ANCHOR_RARITY_MARGIN}, so the two representations scan for the same character where
     * the pair has no advantage.
     */
    private static int utf8AnchorOffset(String literal, byte[] utf8, int anchorOffset) {
      if (anchorOffset != StringLiteralSearch.NO_ANCHOR) {
        // The anchor is ASCII, so it is one byte at the UTF-8 length of the text before it.
        int byteOffset =
            anchorOffset == 0
                ? 0
                : literal.substring(0, anchorOffset).getBytes(StandardCharsets.UTF_8).length;
        int last = utf8.length - 1;
        if (byteOffset > 0
            && byteOffset < last
            && RarityOracle.exactByteRarity(utf8[byteOffset] & 0xFF)
                >= Math.max(
                        RarityOracle.exactByteRarity(utf8[0] & 0xFF),
                        RarityOracle.exactByteRarity(utf8[last] & 0xFF))
                    + MIN_UTF8_ANCHOR_RARITY_MARGIN) {
          return byteOffset;
        }
      }
      return RarityOracle.rarestUtf8LiteralByteOffset(utf8);
    }

    @Override
    @MaxBytecodeSize(
        value = 35,
        reason =
            "C2 always inlines methods of at most MaxInlineSize (35) bytes. find() runs this"
                + " before searching for patterns with a required literal. Keep it a dispatcher"
                + " and put new work in the String or scanner overloads.")
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (!options.literalFastPaths()) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      return text != null ? canReject(text, searchFrom) : canReject(scanner, searchFrom);
    }

    private boolean canReject(String text, int searchFrom) {
      return StringLiteralSearch.indexOf(text, literal, anchorOffset, anchor, searchFrom) < 0;
    }

    @Override
    public boolean canRejectTail(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.beginSubReject(RouteStage.REJECT_TAIL);
        try {
          if (text == null && scanner instanceof Utf8InputScanner utf8Scanner) {
            return options.literalFastPaths()
                && utf8Scanner.indexOfInTail(this.utf8, failure, searchFrom) < 0;
          }
          return canReject(text, scanner, searchFrom, options);
        } finally {
          RouteTrace.endSubReject();
        }
      }
      if (text == null && scanner instanceof Utf8InputScanner utf8Scanner) {
        return options.literalFastPaths()
            && utf8Scanner.indexOfInTail(this.utf8, failure, searchFrom) < 0;
      }
      return canReject(text, scanner, searchFrom, options);
    }

    private boolean canReject(InputScanner scanner, int searchFrom) {
      if (scanner instanceof Utf8InputScanner utf8Scanner) {
        return utf8Scanner.indexOf(this.utf8, failure, shifts, searchFrom, utf8AnchorOffset) < 0;
      }
      if (scanner instanceof StringRegionInputScanner regionScanner) {
        return regionScanner.indexOf(literal, searchFrom, regionScanner.length()) < 0;
      }
      return false;
    }

    @Override
    public MatchStrategy strategy() {
      return MatchStrategy.LITERAL;
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  record CharClass(
      int[] ranges,
      long bitmap0,
      long bitmap1,
      int singleAscii,
      char[] smallChars,
      byte[] nonAsciiUtf8,
      boolean utf16CodeUnitScan,
      int singleUtf16)
      implements RejectPrefilter {

    static CharClass create(CharClassScanInfo scanInfo) {
      return create(scanInfo, false);
    }

    static CharClass create(CharClassScanInfo scanInfo, boolean searchesEveryUtf16Unit) {
      char[] small = smallChars(scanInfo);
      int[] ranges = scanInfo.ranges();
      boolean utf16CodeUnitScan = searchesEveryUtf16Unit && overlapsLowSurrogate(ranges);
      int singleUtf16 = utf16CodeUnitScan ? singleBmpChar(ranges) : -1;
      return new CharClass(
          ranges,
          scanInfo.bitmap0(),
          scanInfo.bitmap1(),
          singleAscii(scanInfo),
          small,
          nonAsciiUtf8OfMixedPair(small),
          utf16CodeUnitScan,
          singleUtf16);
    }

    static boolean overlapsLowSurrogate(int[] ranges) {
      for (int i = 0; i < ranges.length; i += 2) {
        if (ranges[i] > Character.MAX_LOW_SURROGATE) {
          break;
        }
        if (ranges[i + 1] >= Character.MIN_LOW_SURROGATE) {
          return true;
        }
      }
      return false;
    }

    static int singleBmpChar(int[] ranges) {
      return ranges.length == 2 && ranges[0] == ranges[1] && ranges[0] <= Character.MAX_VALUE
          ? ranges[0]
          : -1;
    }

    /**
     * Returns the UTF-8 encoding of the non-ASCII member of a small set with one ASCII and one
     * non-ASCII member, such as {@code [\]\uFF3D]}, or {@code null} for every other class. Members
     * are sorted, so the ASCII one comes first. Small-set members are never surrogates.
     */
    private static byte[] nonAsciiUtf8OfMixedPair(char[] small) {
      return small != null && small.length == 2 && small[0] < 0x80 && small[1] >= 0x80
          ? String.valueOf(small[1]).getBytes(StandardCharsets.UTF_8)
          : null;
    }

    /**
     * Returns the sole member of a one-character ASCII class, or {@code -1} for every other class.
     *
     * <p>A one-character reject class is a character search, not a class scan. {@link
     * InputScanner#indexOfAscii} reaches {@link String#indexOf(int, int)}, which is intrinsified,
     * whereas {@link InputScanner#indexOfCodePointClass} walks {@code codePointAt} and {@code
     * charCount} per character. {@link CharClassScanInfo.AsciiSmallSet} already records its
     * enumerated members; this reads that back so the distinction survives construction.
     */
    private static int singleAscii(CharClassScanInfo scanInfo) {
      return scanInfo instanceof CharClassScanInfo.AsciiSmallSet smallSet
              && smallSet.chars() != null
              && smallSet.chars().length == 1
          ? smallSet.chars()[0]
          : -1;
    }

    /**
     * Returns the members of a two-member small class, or {@code null}. On the {@code String} path
     * they are searched with {@link #rejectsSmall}. A single ASCII member is already one {@code
     * String.indexOf} through {@link #singleAscii}, and routing it through the windowed search
     * instead cost 9% on {@code bracketCitation.match}. A three-member set would cost three
     * intrinsic passes over a gap, which has not been measured against the class scan.
     */
    private static char[] smallChars(CharClassScanInfo scanInfo) {
      return scanInfo instanceof CharClassScanInfo.SmallSet smallSet && smallSet.chars().length == 2
          ? smallSet.chars()
          : null;
    }

    @Override
    @MaxBytecodeSize(
        value = 240,
        reason =
            "HotSpot C2 inlines hot callees up to FreqInlineSize (325) bytes."
                + " Matcher.rejectFindFrom and Pattern.findWithoutDiagnostics call this on every"
                + " CharClass-prefiltered find(); crossing 325 bytes prevented inlining and"
                + " regressed short and long CharClass-reject benchmarks"
                + " (CaptureDemandBenchmark.nullable.*.reject.128,"
                + " MatcherApiBenchmark.fixedRegion.requiredLiteralAbsent.32768,"
                + " UnicodePrefixBenchmark.cjk,"
                + " RealWorldRegexBenchmark.runBenchmark.mapFieldPath.noMatch). Keep cold UTF-16"
                + " code-unit scan branches in helpers.")
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (!options.charClassMatchFastPaths()) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      if (text != null) {
        if (smallChars != null) {
          return rejectsSmall(text, searchFrom);
        }
        int length = text.length();
        if (utf16CodeUnitScan) {
          return canRejectUtf16CodeUnit(text, searchFrom, length);
        }
        return (singleAscii >= 0
                ? StringInputScanner.indexOfAscii(text, singleAscii, searchFrom, length)
                : StringInputScanner.indexOfCodePointClass(
                    text, ranges, bitmap0, bitmap1, searchFrom, length))
            < 0;
      }
      if (scanner instanceof Utf8InputScanner utf8Scanner) {
        return canRejectUtf8(utf8Scanner, searchFrom);
      }
      if (scanner != null) {
        int limit = scanner.length();
        if (utf16CodeUnitScan) {
          return canRejectUtf16CodeUnit(scanner, searchFrom, limit);
        }
        return (singleAscii >= 0
                ? scanner.indexOfAscii(singleAscii, searchFrom, limit)
                : scanner.indexOfCodePointClass(ranges, bitmap0, bitmap1, searchFrom, limit))
            < 0;
      }
      return false;
    }

    private boolean canRejectUtf16CodeUnit(String text, int searchFrom, int length) {
      return (singleUtf16 >= 0
              ? StringInputScanner.indexOfCodeUnit(text, (char) singleUtf16, searchFrom, length)
              : StringInputScanner.indexOfCodeUnitClass(
                  text, ranges, bitmap0, bitmap1, searchFrom, length))
          < 0;
    }

    private boolean canRejectUtf16CodeUnit(InputScanner scanner, int searchFrom, int limit) {
      if (scanner instanceof StringRegionInputScanner regionScanner) {
        return (singleUtf16 >= 0
                ? regionScanner.indexOfCodeUnit((char) singleUtf16, searchFrom, limit)
                : regionScanner.indexOfCodeUnitClass(ranges, bitmap0, bitmap1, searchFrom, limit))
            < 0;
      }
      if (scanner instanceof StringInputScanner stringScanner) {
        return (singleUtf16 >= 0
                ? stringScanner.indexOfCodeUnit((char) singleUtf16, searchFrom, limit)
                : stringScanner.indexOfCodeUnitClass(ranges, bitmap0, bitmap1, searchFrom, limit))
            < 0;
      }
      return false;
    }

    private boolean rejectsRegion(
        InputScanner scanner, int start, int end, RegionClassSearch searches) {
      if (utf16CodeUnitScan && !(scanner instanceof StringInputScanner)) {
        return false;
      }
      // Only low-surrogate membership distinguishes scalar rejection from the grapheme NFA's
      // UTF-16 candidate policy. Leave unrelated classes on the existing engine path.
      if (overlapsLowSurrogate(ranges)) {
        return !searches.contains(this, scanner, start, end);
      }
      return false;
    }

    @Override
    public boolean canRejectBoundedSuffix(
        String text, InputScanner scanner, int tailStart, EnginePathOptions options) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.beginSubReject(0);
        try {
          if (!options.charClassMatchFastPaths()) {
            return false;
          }
          if (text != null && smallChars != null) {
            int length = text.length();
            for (char member : smallChars) {
              int index = text.indexOf(member, tailStart);
              WorkCounter.record(index >= 0 ? index - tailStart + 1 : length - tailStart);
              if (index >= 0) {
                return false;
              }
            }
            return true;
          }
          return canReject(text, scanner, tailStart, options);
        } finally {
          RouteTrace.endSubReject();
        }
      }
      if (!options.charClassMatchFastPaths()) {
        return false;
      }
      if (text != null && smallChars != null) {
        int length = text.length();
        for (char member : smallChars) {
          int index = text.indexOf(member, tailStart);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(index >= 0 ? index - tailStart + 1 : length - tailStart);
          }
          if (index >= 0) {
            return false;
          }
        }
        return true;
      }
      return canReject(text, scanner, tailStart, options);
    }

    private boolean isCoveredByLiteral(String literal, boolean foldCase) {
      int length = literal.length();
      for (int i = 0; i < length; ) {
        int cp = literal.codePointAt(i);
        i += Character.charCount(cp);
        if (foldCase) {
          if (cp < 128
              && containsCodePoint(Ascii.toLowerCase((char) cp))
              && containsCodePoint(Ascii.toUpperCase((char) cp))) {
            return true;
          }
        } else if (containsCodePoint(cp)) {
          return true;
        }
      }
      return false;
    }

    private boolean containsCodePoint(int cp) {
      if (cp < 64) {
        return cp >= 0 && (bitmap0 & (1L << cp)) != 0;
      }
      if (cp < 128) {
        return (bitmap1 & (1L << (cp - 64))) != 0;
      }
      for (int i = 0; i < ranges.length; i += 2) {
        if (cp < ranges[i]) {
          return false;
        }
        if (cp <= ranges[i + 1]) {
          return true;
        }
      }
      return false;
    }

    @Override
    public boolean canRejectBeforeSplitStream(String text, EnginePathOptions options) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      if (smallChars == null) {
        return canReject(text, null, 0, options);
      }
      return options.charClassMatchFastPaths()
          && StringInputScanner.indexOfSmallSet(text, smallChars, 0) < 0;
    }

    /**
     * Chars the first {@code find()} searches for every member before searching the rest of the
     * input one member at a time, so a member near the start is found without first scanning the
     * whole input for one that is absent.
     */
    private static final int FIRST_FIND_NEAR_WINDOW = 80;

    /**
     * Returns whether no member of {@link #smallChars} occurs in the input, checked only from the
     * start of the input.
     *
     * <p>The check covers a short window for every member, then searches each member over the rest
     * of the input. That costs at most one pass per member per search sequence, and on input with
     * no member it rejects in as few intrinsic calls as possible. Later {@code find()} calls do not
     * reject: the start accelerator and DFA already bound the work for the rest of the input, and
     * re-searching an absent member from every {@code find()} position cost 2x on input with sparse
     * matches, even through bounded windows.
     */
    private boolean rejectsSmall(String haystack, int searchFrom) {
      if (searchFrom > 0) {
        return false;
      }
      int length = haystack.length();
      int nearEnd = Math.min(length, FIRST_FIND_NEAR_WINDOW);
      for (char member : smallChars) {
        int index = haystack.indexOf(member, 0, nearEnd);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(index >= 0 ? index + 1 : nearEnd);
        }
        if (index >= 0) {
          return false;
        }
      }
      for (char member : smallChars) {
        int index = haystack.indexOf(member, nearEnd);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(index >= 0 ? index - nearEnd + 1 : length - nearEnd);
        }
        if (index >= 0) {
          return false;
        }
      }
      return true;
    }

    /**
     * Checks UTF-8 rejection.
     *
     * <p>A class with a non-ASCII member is only checked from the start of the input. The UTF-8
     * scanner has no memo, so repeating the check from every {@code find()} position would rescan
     * the rest of the input each time.
     *
     * <p>A mixed pair such as {@code [\]\uFF3D]} is first checked with one search for the ASCII
     * member or any non-ASCII byte. On ASCII text that one pass decides the check, as it did when
     * the class was searched as code points. Only from the first non-ASCII byte on is the class
     * checked as two searches: the ASCII member with {@link Utf8InputScanner#indexOfAscii}, and the
     * non-ASCII member as a byte sequence with {@link Utf8InputScanner#indexOfUtf8Sequence}. Both
     * use the byte search kernel. Decoding code points instead, as {@link
     * Utf8InputScanner#indexOfCodePointClass} does, costs several nanoseconds per character on text
     * with no ASCII to skip, such as CJK.
     */
    private boolean canRejectUtf8(Utf8InputScanner scanner, int searchFrom) {
      if (searchFrom > 0 && ranges[ranges.length - 1] >= 0x80) {
        return false;
      }
      int length = scanner.length();
      if (nonAsciiUtf8 != null) {
        int ascii = smallChars[0];
        int first = scanner.indexOfAsciiOrNonAscii(ascii, searchFrom, length);
        if (first < 0) {
          return true;
        }
        if (scanner.asciiAt(first) == ascii) {
          return false;
        }
        return scanner.indexOfMixedPair(ascii, nonAsciiUtf8, first, length) < 0;
      }
      if (singleAscii >= 0) {
        return scanner.indexOfAscii(singleAscii, searchFrom, length) < 0;
      }
      return scanner.indexOfCodePointClass(ranges, bitmap0, bitmap1, searchFrom, length) < 0;
    }

    @Override
    public MatchStrategy strategy() {
      return MatchStrategy.CHARACTER_CLASS;
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  record DisjointLiterals(
      String[] literals, byte[][] utf8Literals, int[][] failures, int[][] shifts)
      implements RejectPrefilter {

    private static final int SPLIT_INITIAL_SEARCH_WINDOW = 64;
    private static final int SPLIT_MAX_SEARCH_WINDOW = 8192;

    static DisjointLiterals create(String[] literals) {
      if (literals == null || literals.length == 0) {
        return null;
      }
      int utf8Count = 0;
      for (String literal : literals) {
        if (!hasUnpairedSurrogate(literal)) {
          utf8Count++;
        }
      }
      byte[][] utf8Literals = new byte[utf8Count][];
      int[][] failures = new int[utf8Count][];
      int[][] shifts = new int[utf8Count][];
      int idx = 0;
      for (String literal : literals) {
        if (!hasUnpairedSurrogate(literal)) {
          byte[] utf8 = literal.getBytes(StandardCharsets.UTF_8);
          utf8Literals[idx] = utf8;
          failures[idx] = Pattern.literalFailure(utf8);
          shifts[idx] = Pattern.literalShifts(utf8);
          idx++;
        }
      }
      return new DisjointLiterals(literals, utf8Literals, failures, shifts);
    }

    private static boolean hasUnpairedSurrogate(String s) {
      int len = s.length();
      for (int i = 0; i < len; i++) {
        char c = s.charAt(i);
        if (Character.isHighSurrogate(c)) {
          if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
            i++;
          } else {
            return true;
          }
        } else if (Character.isLowSurrogate(c)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public boolean canRejectBeforeSplitStream(String text, EnginePathOptions options) {
      if (!options.literalFastPaths()) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      int length = text.length();
      if (length <= SPLIT_INITIAL_SEARCH_WINDOW) {
        return canReject(text, null, 0, options);
      }
      int window = SPLIT_INITIAL_SEARCH_WINDOW;
      for (int start = 0; start < length; ) {
        int end = start + Math.min(window, length - start);
        for (String literal : literals) {
          // Include literals that start in this window and end in the next.
          int limit = end + Math.min(literal.length() - 1, length - end);
          int index = text.indexOf(literal, start, limit);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(index >= 0 ? index - start + literal.length() : limit - start);
          }
          if (index >= 0) {
            return false;
          }
        }
        start = end;
        window = Math.min(window * 2, SPLIT_MAX_SEARCH_WINDOW);
      }
      return true;
    }

    @Override
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (!options.literalFastPaths() || searchFrom > 0) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      if (text != null) {
        for (String literal : literals) {
          int idx = text.indexOf(literal);
          if (WorkCounterConfig.ENABLED) {
            int scanned = idx >= 0 ? idx + literal.length() : text.length();
            WorkCounter.record(scanned);
          }
          if (idx >= 0) {
            return false;
          }
        }
        return true;
      }
      if (scanner instanceof Utf8InputScanner utf8) {
        for (int i = 0; i < utf8Literals.length; i++) {
          if (utf8.indexOf(utf8Literals[i], failures[i], shifts[i], 0) >= 0) {
            return false;
          }
        }
        return true;
      }
      if (scanner instanceof StringRegionInputScanner regionScanner) {
        for (String literal : literals) {
          if (regionScanner.indexOf(literal, searchFrom, regionScanner.length()) >= 0) {
            return false;
          }
        }
        return true;
      }
      return false;
    }

    @Override
    public MatchStrategy strategy() {
      return MatchStrategy.LITERAL;
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  record EndAnchoredSuffix(
      String suffix, byte[] suffixUtf8, boolean wasDollar, boolean unixLines, boolean foldCase)
      implements RejectPrefilter {

    static EndAnchoredSuffix create(SuffixInfo info) {
      if (info == null || info.suffix() == null || info.suffix().isEmpty()) {
        return null;
      }
      byte[] utf8 = info.suffix().getBytes(StandardCharsets.UTF_8);
      return new EndAnchoredSuffix(
          info.suffix(), utf8, info.wasDollar(), info.unixLines(), info.foldCase());
    }

    @Override
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (!options.literalFastPaths()) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      if (text != null) {
        return !endsWith(text, suffix, wasDollar, unixLines, foldCase);
      }
      if (scanner instanceof Utf8InputScanner utf8Scanner) {
        return !utf8Scanner.endsWith(suffixUtf8, wasDollar, unixLines, foldCase);
      }
      if (scanner instanceof StringRegionInputScanner regionScanner) {
        return !regionScanner.endsWith(suffix, wasDollar, unixLines, foldCase);
      }
      return false;
    }

    @Override
    public MatchStrategy strategy() {
      return MatchStrategy.LITERAL;
    }

    private static boolean endsWith(
        String text, String suffix, boolean wasDollar, boolean unixLines, boolean foldCase) {
      int suffixLen = suffix.length();
      int textLen = text.length();
      if (textLen >= suffixLen
          && (foldCase
              ? text.regionMatches(true, textLen - suffixLen, suffix, 0, suffixLen)
              : text.endsWith(suffix))) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(suffixLen);
        }
        return true;
      }
      if (!wasDollar || text.isEmpty()) {
        return false;
      }
      int trailingStart = StringInputScanner.trailingLineTerminatorStart(text, unixLines, textLen);
      if (trailingStart >= suffixLen
          && (foldCase
              ? text.regionMatches(true, trailingStart - suffixLen, suffix, 0, suffixLen)
              : text.startsWith(suffix, trailingStart - suffixLen))) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(suffixLen);
        }
        return true;
      }
      return false;
    }
  }

  record EndAnchoredCharClass(AsciiBitmap bitmap, boolean wasDollar, boolean unixLines)
      implements RejectPrefilter {
    static EndAnchoredCharClass create(EndAnchoredCharClassInfo info) {
      if (info == null || info.bitmap() == null) {
        return null;
      }
      return new EndAnchoredCharClass(info.bitmap(), info.wasDollar(), info.unixLines());
    }

    @Override
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (!options.charClassMatchFastPaths()) {
        return false;
      }
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.enterRejectFirst();
      }
      if (text != null) {
        return canReject(text);
      }
      if (scanner instanceof Utf8InputScanner || scanner instanceof StringRegionInputScanner) {
        return canRejectTerminal(scanner);
      }
      return false;
    }

    private boolean canRejectTerminal(InputScanner scanner) {
      int len = scanner.length();
      if (len == 0) {
        return true;
      }
      int ascii = scanner.asciiAt(len - 1);
      if (bitmap.contains(ascii)) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(1);
        }
        return false;
      }
      if (!wasDollar) {
        return true;
      }
      int prevPos = scanner.trailingLineTerminatorStart(unixLines, len);
      if (prevPos > 0) {
        int prevAscii = scanner.asciiAt(prevPos - 1);
        if (bitmap.contains(prevAscii)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(1);
          }
          return false;
        }
      }
      return true;
    }

    private boolean canReject(String text) {
      int len = text.length();
      if (len == 0) {
        return true;
      }
      char last = text.charAt(len - 1);
      if (bitmap.contains(last)) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(1);
        }
        return false;
      }
      if (!wasDollar) {
        return true;
      }
      int prevPos = StringInputScanner.trailingLineTerminatorStart(text, unixLines, len);
      if (prevPos > 0) {
        char prev = text.charAt(prevPos - 1);
        if (bitmap.contains(prev)) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(1);
          }
          return false;
        }
      }
      return true;
    }

    @Override
    public MatchStrategy strategy() {
      return MatchStrategy.CHARACTER_CLASS;
    }
  }

  @SuppressWarnings("ArrayRecordComponent")
  record Composite(RejectPrefilter[] filters) implements RejectPrefilter {
    @Override
    public boolean canRejectBeforeSplitStream(String text, EnginePathOptions options) {
      for (RejectPrefilter filter : filters) {
        if (filter.canRejectBeforeSplitStream(text, options)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public boolean canReject(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      for (RejectPrefilter filter : filters) {
        if (filter.canReject(text, scanner, searchFrom, options)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public MatchStrategy rejectionStrategy(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      for (RejectPrefilter filter : filters) {
        MatchStrategy strategy = filter.rejectionStrategy(text, scanner, searchFrom, options);
        if (strategy != null) {
          return strategy;
        }
      }
      return null;
    }

    @Override
    public boolean canRejectTail(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.beginSubReject(RouteStage.REJECT_TAIL);
        try {
          for (RejectPrefilter filter : filters) {
            if (filter.canRejectTail(text, scanner, searchFrom, options)) {
              return true;
            }
          }
          return false;
        } finally {
          RouteTrace.endSubReject();
        }
      }
      for (RejectPrefilter filter : filters) {
        if (filter.canRejectTail(text, scanner, searchFrom, options)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public MatchStrategy tailRejectionStrategy(
        String text, InputScanner scanner, int searchFrom, EnginePathOptions options) {
      for (RejectPrefilter filter : filters) {
        MatchStrategy strategy = filter.tailRejectionStrategy(text, scanner, searchFrom, options);
        if (strategy != null) {
          return strategy;
        }
      }
      return null;
    }

    @Override
    public boolean canRejectBoundedSuffix(
        String text, InputScanner scanner, int tailStart, EnginePathOptions options) {
      if (WorkCounterConfig.ENABLED) {
        RouteTrace.beginSubReject(0);
        try {
          for (RejectPrefilter filter : filters) {
            if (filter.canRejectBoundedSuffix(text, scanner, tailStart, options)) {
              return true;
            }
          }
          return false;
        } finally {
          RouteTrace.endSubReject();
        }
      }
      for (RejectPrefilter filter : filters) {
        if (filter.canRejectBoundedSuffix(text, scanner, tailStart, options)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public MatchStrategy strategy() {
      return filters[0].strategy();
    }
  }
}

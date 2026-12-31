// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Arrays;

/**
 * Direct counted/run-length fast path for uniform character-class repetitions ({@code [C]{min,max}}
 * and {@code [C]{min,}}, greedy or reluctant, with optional whole-match capture groups).
 *
 * <p>For fixed-width character classes (ASCII and BMP non-surrogate classes on UTF-16 {@link
 * String}; ASCII and 2-byte UTF-8 classes on UTF-8 {@code byte[]}), {@code find()} uses
 * Boyer-Moore-style stride-{@code min} skipping: probing at {@code pos + w * (min - 1)} jumps over
 * non-matching gaps in O(N / min) best-case time while tracking the unrefuted start boundary
 * monotonically so worst-case work stays strictly O(N). Variable-width classes (surrogates,
 * supplementary code points, or mixed-width UTF-8) use a single-pass code-point run-length scan.
 */
final class CharClassRepeat {

  /** Sentinel packed result indicating no match. */
  static final long NO_MATCH = -1L;

  /** Table limit matching {@link StringStartAccelerator.CharClass#LOW_TABLE_LIMIT}. */
  private static final int LOW_TABLE_LIMIT = 0x800;

  /** Consecutive misses before switching to bulk literal/class/small-set gap scanning. */
  private static final int GAP_SCAN_MISS_THRESHOLD = 2;

  /** Minimum remaining units to invoke bulk literal/class/small-set gap scanning. */
  private static final int GAP_SCAN_MIN_REMAINING = 32;

  /** Maximum repetition count materialized into a single-character prefix literal. */
  private static final int MAX_SINGLE_CHAR_LITERAL_REPS = 16;

  private final int[] ranges;
  private final long bitmap0;
  private final long bitmap1;
  private final int min;
  private final int max;
  private final boolean greedy;
  private final boolean asciiOnly;
  private final boolean nonAsciiOnly;
  private final int minUtf8BytesPerChar;
  private final boolean singleRange;
  private final int rangeLo;
  private final int rangeSpan;
  private final boolean fixedUtf16Width1;
  private final boolean fixedUtf8Width2;
  private final boolean selectiveAsciiRange;
  private final boolean selectiveSmallAsciiSet;
  private final boolean[] lowTable;
  private final String singleCharLiteral;
  private final int singleCharLiteralChars;
  private final byte[] singleCharUtf8Literal;
  private final int[] singleCharUtf8Failure;
  private final int[] singleCharUtf8Shifts;
  private final int singleCharUtf8RareByte;
  private final int singleCharUtf8Chars;
  private final char[] smallBmpChars;
  private final int mixedPairAscii;
  private final byte[] mixedPairNonAsciiUtf8;

  private CharClassRepeat(
      int[] ranges,
      long bitmap0,
      long bitmap1,
      int min,
      int max,
      boolean greedy,
      boolean selectiveAsciiRange) {
    this.ranges = ranges;
    this.bitmap0 = bitmap0;
    this.bitmap1 = bitmap1;
    this.min = min;
    this.max = max;
    this.greedy = greedy;
    int firstLo = ranges[0];
    int lastHi = ranges[ranges.length - 1];
    this.asciiOnly = lastHi < 0x80;
    this.nonAsciiOnly = firstLo >= 0x80;
    this.minUtf8BytesPerChar = computeMinUtf8BytesPerChar(firstLo, ranges);
    this.singleRange = ranges.length == 2;
    this.rangeLo = firstLo;
    this.rangeSpan = ranges[1] - firstLo;
    boolean overlapsSurrogates = overlapsSurrogates(ranges);
    this.fixedUtf16Width1 = lastHi <= 0xFFFF && !overlapsSurrogates;
    this.fixedUtf8Width2 = firstLo >= 0x80 && lastHi <= 0x7FF;
    this.selectiveAsciiRange = selectiveAsciiRange;
    this.selectiveSmallAsciiSet =
        asciiOnly && (Long.bitCount(bitmap0) + Long.bitCount(bitmap1)) <= 3;
    this.lowTable =
        !asciiOnly && !singleRange && firstLo < LOW_TABLE_LIMIT ? buildLowTable(ranges) : null;

    boolean singleChar = singleRange && rangeSpan == 0 && !overlapsSurrogates && min >= 1;
    int litReps = singleChar ? Math.min(min, MAX_SINGLE_CHAR_LITERAL_REPS) : 0;
    this.singleCharLiteral = singleChar ? Character.toString(firstLo).repeat(litReps) : null;
    this.singleCharLiteralChars = singleChar ? litReps : 0;
    if (singleChar && firstLo != 0xFFFD) {
      byte[] utf8Lit = this.singleCharLiteral.getBytes(UTF_8);
      this.singleCharUtf8Literal = utf8Lit;
      this.singleCharUtf8Failure = utf8Lit.length > 1 ? Pattern.literalFailure(utf8Lit) : null;
      this.singleCharUtf8Shifts = utf8Lit.length > 1 ? Pattern.literalShifts(utf8Lit) : null;
      this.singleCharUtf8RareByte =
          utf8Lit.length > 1
              ? (asciiOnly ? 0 : RarityOracle.rarestUtf8LiteralByteOffset(utf8Lit))
              : -1;
      this.singleCharUtf8Chars = litReps;
    } else {
      this.singleCharUtf8Literal = null;
      this.singleCharUtf8Failure = null;
      this.singleCharUtf8Shifts = null;
      this.singleCharUtf8RareByte = -1;
      this.singleCharUtf8Chars = 0;
    }
    this.smallBmpChars =
        !singleChar && fixedUtf16Width1 && min >= 1 ? buildSmallBmpChars(ranges) : null;
    if (!singleChar
        && min >= 1
        && ranges.length == 4
        && ranges[0] == ranges[1]
        && ranges[2] == ranges[3]
        && ranges[0] < 0x80
        && ranges[2] >= 0x80
        && ranges[2] != 0xFFFD
        && !overlapsSurrogates) {
      this.mixedPairAscii = ranges[0];
      this.mixedPairNonAsciiUtf8 = Character.toString(ranges[2]).getBytes(UTF_8);
    } else {
      this.mixedPairAscii = -1;
      this.mixedPairNonAsciiUtf8 = null;
    }
  }

  /**
   * Extracts a {@link CharClassRepeat} from the unsimplified source AST if the entire pattern is a
   * single repeated character class or single-character literal with optional whole-match capture
   * wrappers and no anchors or assertions.
   */
  static CharClassRepeat extract(Regexp sourceAst, Prog compiled, CharClassScanInfo leadingClass) {
    if (sourceAst == null
        || compiled.anchorStart()
        || compiled.anchorEnd()
        || compiled.hasTextAnchor()
        || compiled.hasWordBoundary()
        || compiled.hasGraphemeSemantics()
        || compiled.hasPreviousMatchEnd()) {
      return null;
    }

    // Unwrap outer group-0, whole-match user capture groups, and non-capturing groups.
    boolean hasOuterUserCapture = false;
    Regexp node = sourceAst;
    while (node != null && (node.op == RegexpOp.CAPTURE || node.op == RegexpOp.NON_CAPTURE)) {
      if (node.op == RegexpOp.CAPTURE && node.cap > 0) {
        hasOuterUserCapture = true;
      }
      node = node.sub();
    }
    if (node == null || node.op != RegexpOp.REPEAT) {
      return null;
    }

    int min = node.min;
    int max = node.max;
    boolean greedy = !node.nonGreedy();
    if (min < 0 || (max >= 0 && max < min)) {
      return null;
    }
    // {0} simplifies to EMPTY_MATCH (handled as literal ""); {1} is handled as singleCharClass.
    if (max == 0 || (min == 1 && max == 1)) {
      return null;
    }
    // Leave greedy capture-free {0,}/{1,} on the existing CharClassMatchInfo fast path.
    if (min <= 1 && max == -1 && greedy && !hasOuterUserCapture) {
      return null;
    }

    // Unwrap only NON_CAPTURE inside the repeat; any CAPTURE inside captures only the last
    // iteration rather than the whole match.
    Regexp inner = node.sub();
    while (inner != null && inner.op == RegexpOp.NON_CAPTURE) {
      inner = inner.sub();
    }
    if (inner == null) {
      return null;
    }

    CharClass cc;
    if (inner.op == RegexpOp.CHAR_CLASS && inner.charClass != null) {
      cc = inner.charClass;
    } else if (inner.op == RegexpOp.LITERAL) {
      cc = Pattern.literalCharClass(inner.rune, inner.flags);
    } else {
      return null;
    }
    if (cc.isEmpty()) {
      return null;
    }

    int[] ranges;
    long b0;
    long b1;
    boolean selectiveRange;
    if (leadingClass != null && MultiAnchorCompiler.hasRanges(leadingClass, cc)) {
      ranges = leadingClass.ranges();
      b0 = leadingClass.bitmap0();
      b1 = leadingClass.bitmap1();
      selectiveRange = leadingClass.isSelectiveAsciiRange();
    } else {
      ranges = cc.flatRanges();
      long bits0 = 0L;
      long bits1 = 0L;
      for (int i = 0; i < ranges.length; i += 2) {
        int lo = ranges[i];
        if (lo >= 128) {
          break;
        }
        int end = Math.min(ranges[i + 1], 127);
        for (int cp = Math.max(lo, 0); cp <= end; cp++) {
          if (cp < 64) {
            bits0 |= 1L << cp;
          } else {
            bits1 |= 1L << (cp - 64);
          }
        }
      }
      b0 = bits0;
      b1 = bits1;
      selectiveRange = CharClassScanInfo.isSelectiveAsciiRange(ranges);
    }
    return new CharClassRepeat(ranges, b0, b1, min, max, greedy, selectiveRange);
  }

  int min() {
    return min;
  }

  int max() {
    return max;
  }

  boolean greedy() {
    return greedy;
  }

  int[] ranges() {
    return ranges;
  }

  static int unpackStart(long packed) {
    return (int) (packed >>> 32);
  }

  static int unpackEnd(long packed) {
    return (int) packed;
  }

  private static long pack(int start, int end) {
    return (((long) start) << 32) | (end & 0xFFFF_FFFFL);
  }

  private static int computeMinUtf8BytesPerChar(int firstLo, int[] ranges) {
    // Malformed UTF-8 bytes decode to U+FFFD in 1 byte, so classes containing U+FFFD cannot assume
    // a multi-byte lower bound.
    if (firstLo < 0x80 || Matcher.binarySearchRanges(ranges, 0xFFFD)) {
      return 1;
    }
    if (firstLo >= 0x10000) {
      return 4;
    }
    return firstLo >= 0x800 ? 3 : 2;
  }

  private static boolean overlapsSurrogates(int[] ranges) {
    for (int i = 0; i < ranges.length; i += 2) {
      if (ranges[i] <= Character.MAX_SURROGATE && ranges[i + 1] >= Character.MIN_SURROGATE) {
        return true;
      }
    }
    return false;
  }

  private static char[] buildSmallBmpChars(int[] ranges) {
    long count = 0;
    for (int i = 0; i < ranges.length; i += 2) {
      count += (long) ranges[i + 1] - ranges[i] + 1L;
      if (count > 3) {
        return null;
      }
    }
    if (count < 2) {
      return null;
    }
    char[] chars = new char[(int) count];
    int out = 0;
    for (int i = 0; i < ranges.length; i += 2) {
      for (int cp = ranges[i]; cp <= ranges[i + 1]; cp++) {
        chars[out++] = (char) cp;
      }
    }
    return chars;
  }

  /**
   * Binary-searches {@code ranges} for {@code cp}. Returns the even index {@code 2*k} of the
   * containing interval when present, or {@code ~(2*k)} where {@code 2*k} is the insertion index of
   * the next range above {@code cp}.
   */
  private static int binarySearchInterval(int[] ranges, int cp) {
    int lo = 0;
    int hi = (ranges.length >>> 1) - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int idx = mid << 1;
      if (cp < ranges[idx]) {
        hi = mid - 1;
      } else if (cp > ranges[idx + 1]) {
        lo = mid + 1;
      } else {
        return idx;
      }
    }
    return ~(lo << 1);
  }

  private static boolean[] buildLowTable(int[] ranges) {
    boolean[] table = new boolean[LOW_TABLE_LIMIT];
    for (int i = 0; i < ranges.length && ranges[i] < LOW_TABLE_LIMIT; i += 2) {
      Arrays.fill(table, ranges[i], Math.min(ranges[i + 1], LOW_TABLE_LIMIT - 1) + 1, true);
    }
    return table;
  }

  private boolean containsCodePoint(int cp) {
    if (singleRange) {
      return cp >= rangeLo && cp <= rangeLo + rangeSpan;
    }
    if (cp < 64) {
      return cp >= 0 && (bitmap0 & (1L << cp)) != 0;
    }
    if (cp < 128) {
      return (bitmap1 & (1L << cp)) != 0;
    }
    if (asciiOnly) {
      return false;
    }
    if (lowTable != null && cp < LOW_TABLE_LIMIT) {
      return lowTable[cp];
    }
    return Matcher.binarySearchRanges(ranges, cp);
  }

  private boolean containsAsciiChar(char ch) {
    if (ch < 64) {
      return (bitmap0 & (1L << ch)) != 0;
    }
    return ch < 128 && (bitmap1 & (1L << ch)) != 0;
  }

  private boolean containsAsciiByte(byte b) {
    if (b < 0) {
      return false;
    }
    return b < 64 ? (bitmap0 & (1L << b)) != 0 : (bitmap1 & (1L << b)) != 0;
  }

  private boolean containsBmpChar(char ch) {
    if (ch < LOW_TABLE_LIMIT) {
      return lowTable != null ? lowTable[ch] : containsAsciiChar(ch);
    }
    return Matcher.binarySearchRanges(ranges, ch);
  }

  private boolean containsWidth2CodePoint(int cp) {
    if (singleRange) {
      return cp >= rangeLo && cp <= rangeLo + rangeSpan;
    }
    return lowTable[cp];
  }

  // ---------------------------------------------------------------------------
  // find() — String and StringRegionInputScanner
  // ---------------------------------------------------------------------------

  long find(String text, int fromIndex) {
    int len = text.length();
    int start = Math.max(0, fromIndex);
    if (start > len) {
      return NO_MATCH;
    }
    if (min == 0) {
      return greedy ? matchGreedyFromString(text, len, start) : pack(start, start);
    }
    if (fixedUtf16Width1) {
      if (len - start < min) {
        return NO_MATCH;
      }
      if (singleCharLiteral != null) {
        return findSingleCharString(text, len, start);
      }
      if (singleRange) {
        return smallBmpChars != null
            ? findSingleRangeSmallSetString(text, len, start)
            : findSingleRangeString(text, len, start);
      }
      if (asciiOnly) {
        return findAsciiBitmapString(text, len, start);
      }
      return findBmpString(text, len, start);
    }
    return findGeneralString(text, start, len);
  }

  long find(StringRegionInputScanner region, int fromIndex) {
    int len = region.length();
    int start = Math.max(0, fromIndex);
    if (start > len) {
      return NO_MATCH;
    }
    if (fixedUtf16Width1) {
      int base = region.offset();
      int limit = base + len;
      if (min == 0) {
        long res =
            greedy
                ? matchGreedyFromString(region.text(), limit, base + start)
                : pack(base + start, base + start);
        return pack(unpackStart(res) - base, unpackEnd(res) - base);
      }
      if (len - start < min) {
        return NO_MATCH;
      }
      long res;
      if (singleCharLiteral != null) {
        res = findSingleCharString(region.text(), limit, base + start);
      } else if (singleRange) {
        res =
            smallBmpChars != null
                ? findSingleRangeSmallSetString(region.text(), limit, base + start)
                : findSingleRangeString(region.text(), limit, base + start);
      } else if (asciiOnly) {
        res = findAsciiBitmapString(region.text(), limit, base + start);
      } else {
        res = findBmpString(region.text(), limit, base + start);
      }
      return res == NO_MATCH ? NO_MATCH : pack(unpackStart(res) - base, unpackEnd(res) - base);
    }
    if (min == 0) {
      return greedy ? matchGreedyFromRegion(region, start) : pack(start, start);
    }
    return findGeneralRegion(region, start);
  }

  private long findSingleCharString(String text, int limit, int from) {
    char target = (char) rangeLo;
    int minLen = min;
    int maxLen = max;
    int lastProbe = limit - minLen;
    int litLen = singleCharLiteral.length();
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (text.charAt(probe) != target) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        int searchStart = probe + 1;
        if (++misses >= GAP_SCAN_MISS_THRESHOLD && limit - searchStart >= GAP_SCAN_MIN_REMAINING) {
          // When litLen == minLen, no full match starts in [from, searchStart), so rounding down
          // to a 16-byte boundary (clamped to from) keeps String.indexOf aligned without finding
          // an earlier match.
          int alignedStart = litLen == minLen ? Math.max(from, searchStart & ~15) : searchStart;
          return findSingleCharLiteralString(text, limit, alignedStart);
        }
        probe += minLen;
        continue;
      }
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (text.charAt(runStart - 1) != target) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > limit) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (text.charAt(end) != target) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) runStart + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (text.charAt(end) != target) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      int nextStart = end + 1;
      if (++misses >= GAP_SCAN_MISS_THRESHOLD && limit - nextStart >= GAP_SCAN_MIN_REMAINING) {
        int alignedStart = litLen == minLen ? Math.max(from, nextStart & ~15) : nextStart;
        return findSingleCharLiteralString(text, limit, alignedStart);
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findSingleRangeString(String text, int limit, int from) {
    int lo = rangeLo;
    int span = rangeSpan;
    int minLen = min;
    int maxLen = max;
    int lastProbe = limit - minLen;
    int probe = from + minLen - 1;
    while (probe < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if ((char) (text.charAt(probe) - lo) > span) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        probe += minLen;
        continue;
      }
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(runStart - 1) - lo) > span) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > limit) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(end) - lo) > span) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) runStart + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if ((char) (text.charAt(end) - lo) > span) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findSingleRangeSmallSetString(String text, int limit, int from) {
    int lo = rangeLo;
    int span = rangeSpan;
    int minLen = min;
    int maxLen = max;
    int lastProbe = limit - minLen;
    char[] smallSet = smallBmpChars;
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if ((char) (text.charAt(probe) - lo) > span) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        int searchStart = probe + 1;
        if (++misses >= GAP_SCAN_MISS_THRESHOLD && limit - searchStart >= GAP_SCAN_MIN_REMAINING) {
          int hit = StringInputScanner.indexOfSmallSet(text, smallSet, searchStart, limit);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? limit - searchStart : hit - searchStart);
          }
          if (hit < 0 || limit - hit < minLen) {
            return NO_MATCH;
          }
          int needEnd = hit + minLen;
          int end = hit + 1;
          while (end < needEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if ((char) (text.charAt(end) - lo) > span) {
              break;
            }
            end++;
          }
          if (end == needEnd) {
            if (greedy) {
              int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) hit + maxLen, limit);
              while (end < maxEnd) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record();
                }
                if ((char) (text.charAt(end) - lo) > span) {
                  break;
                }
                end++;
              }
            }
            return pack(hit, end);
          }
          if (end >= lastProbe) {
            return NO_MATCH;
          }
          probe = end + minLen;
          misses = GAP_SCAN_MISS_THRESHOLD - 1;
          continue;
        }
        probe += minLen;
        continue;
      }
      misses = 0;
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(runStart - 1) - lo) > span) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > limit) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(end) - lo) > span) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) runStart + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if ((char) (text.charAt(end) - lo) > span) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findSingleCharLiteralString(String text, int limit, int searchStart) {
    String lit = singleCharLiteral;
    int litLen = lit.length();
    int lo = rangeLo;
    int minLen = min;
    int maxLen = max;
    while (limit - searchStart >= minLen) {
      // Anchor directly on the repeated char rather than anchorOffset() (which skips non-ASCII
      // code units); indexOf() falls back to indexOfDirect() automatically when the char is dense.
      int hit =
          litLen == 1
              ? (limit == text.length()
                  ? text.indexOf(lo, searchStart)
                  : text.indexOf(lo, searchStart, limit))
              : (limit == text.length()
                  ? StringLiteralSearch.indexOf(text, lit, 0, (char) lo, searchStart)
                  : text.indexOf(lit, searchStart, limit));
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordStartScan(hit < 0 ? limit - searchStart : hit - searchStart);
      }
      if (hit < 0 || limit - hit < minLen) {
        return NO_MATCH;
      }
      int needEnd = hit + minLen;
      int end = hit + litLen;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (text.charAt(end) != lo) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) hit + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (text.charAt(end) != lo) {
              break;
            }
            end++;
          }
        }
        return pack(hit, end);
      }
      searchStart = end + 1;
    }
    return NO_MATCH;
  }

  private long findAsciiBitmapString(String text, int limit, int from) {
    long b0 = bitmap0;
    long b1 = bitmap1;
    int minLen = min;
    int maxLen = max;
    int lastProbe = limit - minLen;
    char[] smallSet = smallBmpChars;
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      char ch = text.charAt(probe);
      if (ch >= 128 || (((ch < 64 ? b0 : b1) & (1L << ch)) == 0)) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        if (smallSet != null
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && limit - (probe + 1) >= GAP_SCAN_MIN_REMAINING) {
          int searchStart = probe + 1;
          int hit = StringInputScanner.indexOfSmallSet(text, smallSet, searchStart, limit);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? limit - searchStart : hit - searchStart);
          }
          if (hit < 0 || limit - hit < minLen) {
            return NO_MATCH;
          }
          int needEnd = hit + minLen;
          int end = hit + 1;
          while (end < needEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            char next = text.charAt(end);
            if (next >= 128 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
              break;
            }
            end++;
          }
          if (end == needEnd) {
            if (greedy) {
              int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) hit + maxLen, limit);
              while (end < maxEnd) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record();
                }
                char next = text.charAt(end);
                if (next >= 128 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
                  break;
                }
                end++;
              }
            }
            return pack(hit, end);
          }
          if (end >= lastProbe) {
            return NO_MATCH;
          }
          probe = end + minLen;
          misses = GAP_SCAN_MISS_THRESHOLD - 1;
          continue;
        }
        probe += minLen;
        continue;
      }
      misses = 0;
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char prev = text.charAt(runStart - 1);
        if (prev >= 128 || (((prev < 64 ? b0 : b1) & (1L << prev)) == 0)) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > limit) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char next = text.charAt(end);
        if (next >= 128 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) runStart + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            char next = text.charAt(end);
            if (next >= 128 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findBmpString(String text, int limit, int from) {
    int minLen = min;
    int maxLen = max;
    int lastProbe = limit - minLen;
    char[] smallSet = smallBmpChars;
    int misses = 0;
    int cacheLo = 1;
    int cacheHi = 0;
    boolean cacheIn = false;
    int probe = from + minLen - 1;
    while (probe < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      char ch = text.charAt(probe);
      boolean inClass;
      if (ch < LOW_TABLE_LIMIT) {
        inClass = lowTable != null ? lowTable[ch] : containsAsciiChar(ch);
      } else if (ch >= cacheLo && ch <= cacheHi) {
        inClass = cacheIn;
      } else {
        int idx = binarySearchInterval(ranges, ch);
        if (idx >= 0) {
          cacheLo = ranges[idx];
          cacheHi = ranges[idx + 1];
          cacheIn = true;
          inClass = true;
        } else {
          int ins = ~idx;
          cacheLo = ins > 0 ? ranges[ins - 1] + 1 : 0;
          cacheHi = ins < ranges.length ? ranges[ins] - 1 : Character.MAX_CODE_POINT;
          cacheIn = false;
          inClass = false;
        }
      }
      if (!inClass) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        if (smallSet != null
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && limit - (probe + 1) >= GAP_SCAN_MIN_REMAINING) {
          int searchStart = probe + 1;
          int hit = StringInputScanner.indexOfSmallSet(text, smallSet, searchStart, limit);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? limit - searchStart : hit - searchStart);
          }
          if (hit < 0 || limit - hit < minLen) {
            return NO_MATCH;
          }
          int needEnd = hit + minLen;
          int end = hit + 1;
          while (end < needEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (!containsBmpChar(text.charAt(end))) {
              break;
            }
            end++;
          }
          if (end == needEnd) {
            if (greedy) {
              int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) hit + maxLen, limit);
              while (end < maxEnd) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record();
                }
                if (!containsBmpChar(text.charAt(end))) {
                  break;
                }
                end++;
              }
            }
            return pack(hit, end);
          }
          if (end >= lastProbe) {
            return NO_MATCH;
          }
          probe = end + minLen;
          misses = GAP_SCAN_MISS_THRESHOLD - 1;
          continue;
        }
        probe += minLen;
        continue;
      }
      misses = 0;
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsBmpChar(text.charAt(runStart - 1))) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > limit) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsBmpChar(text.charAt(end))) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? limit : (int) Math.min((long) runStart + maxLen, limit);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (!containsBmpChar(text.charAt(end))) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findGeneralString(String text, int start, int len) {
    String lit = singleCharLiteral;
    int misses = 0;
    int cacheLo = 1;
    int cacheHi = 0;
    boolean cacheIn = false;
    int pos = start;
    int runStart = -1;
    int runCount = 0;
    while (pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = text.codePointAt(pos);
      int nextPos = pos + Character.charCount(cp);
      boolean inClass;
      if (singleRange) {
        inClass = cp >= rangeLo && cp <= rangeLo + rangeSpan;
      } else if (cp < LOW_TABLE_LIMIT) {
        inClass = lowTable != null ? lowTable[cp] : containsAsciiChar((char) cp);
      } else if (cp >= cacheLo && cp <= cacheHi) {
        inClass = cacheIn;
      } else {
        int idx = binarySearchInterval(ranges, cp);
        if (idx >= 0) {
          cacheLo = ranges[idx];
          cacheHi = ranges[idx + 1];
          cacheIn = true;
          inClass = true;
        } else {
          int ins = ~idx;
          cacheLo = ins > 0 ? ranges[ins - 1] + 1 : 0;
          cacheHi = ins < ranges.length ? ranges[ins] - 1 : Character.MAX_CODE_POINT;
          cacheIn = false;
          inClass = false;
        }
      }
      if (inClass) {
        if (runCount == 0) {
          runStart = pos;
        }
        runCount++;
        if (runCount == min) {
          if (!greedy) {
            return pack(runStart, nextPos);
          }
          int end = nextPos;
          while ((max < 0 || runCount < max) && end < len) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            int cp2 = text.codePointAt(end);
            if (!containsCodePoint(cp2)) {
              break;
            }
            end += Character.charCount(cp2);
            runCount++;
          }
          return pack(runStart, end);
        }
      } else {
        runCount = 0;
        if (lit != null
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && len - nextPos >= GAP_SCAN_MIN_REMAINING) {
          return findSingleCharLiteralGeneralString(text, len, nextPos);
        }
      }
      pos = nextPos;
    }
    return NO_MATCH;
  }

  private long findSingleCharLiteralGeneralString(String text, int len, int searchStart) {
    String lit = singleCharLiteral;
    int litLen = lit.length();
    int lo = rangeLo;
    int cpUnits = Character.charCount(lo);
    long minUnits = (long) cpUnits * min;
    int minLen = min;
    int maxLen = max;
    while (len - searchStart >= minUnits) {
      // Anchor on the low surrogate (index 1), which varies more than the shared high surrogate;
      // indexOf() falls back to indexOfDirect() when the anchor is dense.
      int hit = StringLiteralSearch.indexOf(text, lit, 1, lit.charAt(1), searchStart);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordStartScan(hit < 0 ? len - searchStart : hit - searchStart);
      }
      if (hit < 0 || len - hit < minUnits) {
        return NO_MATCH;
      }
      int count = singleCharLiteralChars;
      int end = hit + litLen;
      while (count < minLen && end < len) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (text.codePointAt(end) != lo) {
          break;
        }
        end += cpUnits;
        count++;
      }
      if (count == minLen) {
        if (greedy) {
          while ((maxLen < 0 || count < maxLen) && end < len) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (text.codePointAt(end) != lo) {
              break;
            }
            end += cpUnits;
            count++;
          }
        }
        return pack(hit, end);
      }
      searchStart = end + 1;
    }
    return NO_MATCH;
  }

  private long findGeneralRegion(StringRegionInputScanner region, int start) {
    int len = region.length();
    int cacheLo = 1;
    int cacheHi = 0;
    boolean cacheIn = false;
    int pos = start;
    int runStart = -1;
    int runCount = 0;
    while (pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = region.codePointAt(pos);
      int nextPos = pos + Character.charCount(cp);
      boolean inClass;
      if (singleRange) {
        inClass = cp >= rangeLo && cp <= rangeLo + rangeSpan;
      } else if (cp < LOW_TABLE_LIMIT) {
        inClass = lowTable != null ? lowTable[cp] : containsAsciiChar((char) cp);
      } else if (cp >= cacheLo && cp <= cacheHi) {
        inClass = cacheIn;
      } else {
        int idx = binarySearchInterval(ranges, cp);
        if (idx >= 0) {
          cacheLo = ranges[idx];
          cacheHi = ranges[idx + 1];
          cacheIn = true;
          inClass = true;
        } else {
          int ins = ~idx;
          cacheLo = ins > 0 ? ranges[ins - 1] + 1 : 0;
          cacheHi = ins < ranges.length ? ranges[ins] - 1 : Character.MAX_CODE_POINT;
          cacheIn = false;
          inClass = false;
        }
      }
      if (inClass) {
        if (runCount == 0) {
          runStart = pos;
        }
        runCount++;
        if (runCount == min) {
          if (!greedy) {
            return pack(runStart, nextPos);
          }
          int end = nextPos;
          while ((max < 0 || runCount < max) && end < len) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            int cp2 = region.codePointAt(end);
            if (!containsCodePoint(cp2)) {
              break;
            }
            end += Character.charCount(cp2);
            runCount++;
          }
          return pack(runStart, end);
        }
      } else {
        runCount = 0;
      }
      pos = nextPos;
    }
    return NO_MATCH;
  }

  private long matchGreedyFromString(String text, int limit, int start) {
    int end = start;
    int count = 0;
    while ((max < 0 || count < max) && end < limit) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (fixedUtf16Width1) {
        char ch = text.charAt(end);
        if (!containsCodePoint(ch)) {
          break;
        }
        end++;
      } else {
        int cp = text.codePointAt(end);
        if (!containsCodePoint(cp)) {
          break;
        }
        end += Character.charCount(cp);
      }
      count++;
    }
    return pack(start, end);
  }

  private long matchGreedyFromRegion(StringRegionInputScanner region, int start) {
    int len = region.length();
    int end = start;
    int count = 0;
    while ((max < 0 || count < max) && end < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = region.codePointAt(end);
      if (!containsCodePoint(cp)) {
        break;
      }
      end += Character.charCount(cp);
      count++;
    }
    return pack(start, end);
  }

  // ---------------------------------------------------------------------------
  // find() — Utf8InputScanner
  // ---------------------------------------------------------------------------

  long find(Utf8InputScanner scanner, int fromIndex) {
    int len = scanner.length();
    int start = Math.max(0, fromIndex);
    if (start > len) {
      return NO_MATCH;
    }
    if (min == 0) {
      return greedy ? matchGreedyFromUtf8(scanner, start) : pack(start, start);
    }
    if (asciiOnly) {
      if (len - start < min) {
        return NO_MATCH;
      }
      if (singleCharUtf8Literal != null) {
        return findSingleAsciiCharUtf8(scanner, start);
      }
      if (singleRange) {
        return findAsciiRangeUtf8(scanner, start);
      }
      return findAsciiBitmapUtf8(scanner, start);
    }
    if (fixedUtf8Width2) {
      if (len - start < 2L * min) {
        return NO_MATCH;
      }
      return findUtf8Width2(scanner, start);
    }
    if (len - start < (long) minUtf8BytesPerChar * min) {
      return NO_MATCH;
    }
    return findGeneralUtf8(scanner, start);
  }

  private long findSingleAsciiCharUtf8(Utf8InputScanner scanner, int from) {
    byte[] bytes = scanner.bytes();
    int offset = scanner.offset();
    int len = scanner.length();
    byte target = (byte) rangeLo;
    int minLen = min;
    int maxLen = max;
    int lastProbe = len - minLen;
    int litLen = singleCharUtf8Literal.length;
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (bytes[offset + probe] != target) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        int searchStart = probe + 1;
        if (++misses >= GAP_SCAN_MISS_THRESHOLD && len - searchStart >= GAP_SCAN_MIN_REMAINING) {
          // Safe when litLen == minLen because [from, searchStart) contains no full match.
          int alignedStart = litLen == minLen ? Math.max(from, searchStart & ~15) : searchStart;
          return findSingleCharLiteralUtf8(scanner, alignedStart);
        }
        probe += minLen;
        continue;
      }
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (bytes[offset + runStart - 1] != target) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > len) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (bytes[offset + end] != target) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? len : (int) Math.min((long) runStart + maxLen, len);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            if (bytes[offset + end] != target) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      int nextStart = end + 1;
      if (++misses >= GAP_SCAN_MISS_THRESHOLD && len - nextStart >= GAP_SCAN_MIN_REMAINING) {
        int alignedStart = litLen == minLen ? Math.max(from, nextStart & ~15) : nextStart;
        return findSingleCharLiteralUtf8(scanner, alignedStart);
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findAsciiRangeUtf8(Utf8InputScanner scanner, int from) {
    byte[] bytes = scanner.bytes();
    int offset = scanner.offset();
    int len = scanner.length();
    int lo = rangeLo;
    int hi = rangeLo + rangeSpan;
    int minLen = min;
    int maxLen = max;
    int lastProbe = len - minLen;
    boolean canGapScan = selectiveAsciiRange || selectiveSmallAsciiSet;
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      byte b = bytes[offset + probe];
      if (b < lo || b > hi) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        int searchStart = probe + 1;
        if (canGapScan
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && len - searchStart >= GAP_SCAN_MIN_REMAINING) {
          int hit = scanner.indexOfCodePointClass(ranges, bitmap0, bitmap1, searchStart, len);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? len - searchStart : hit - searchStart);
          }
          if (hit < 0 || len - hit < minLen) {
            return NO_MATCH;
          }
          int needEnd = hit + minLen;
          int end = hit + 1;
          while (end < needEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            byte nb = bytes[offset + end];
            if (nb < lo || nb > hi) {
              break;
            }
            end++;
          }
          if (end == needEnd) {
            if (greedy) {
              int maxEnd = maxLen < 0 ? len : (int) Math.min((long) hit + maxLen, len);
              while (end < maxEnd) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record();
                }
                byte nb = bytes[offset + end];
                if (nb < lo || nb > hi) {
                  break;
                }
                end++;
              }
            }
            return pack(hit, end);
          }
          if (end >= lastProbe) {
            return NO_MATCH;
          }
          probe = end + minLen;
          misses = GAP_SCAN_MISS_THRESHOLD - 1;
          continue;
        }
        probe += minLen;
        continue;
      }
      misses = 0;
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        byte prev = bytes[offset + runStart - 1];
        if (prev < lo || prev > hi) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > len) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        byte next = bytes[offset + end];
        if (next < lo || next > hi) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? len : (int) Math.min((long) runStart + maxLen, len);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            byte next = bytes[offset + end];
            if (next < lo || next > hi) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findAsciiBitmapUtf8(Utf8InputScanner scanner, int from) {
    byte[] bytes = scanner.bytes();
    int offset = scanner.offset();
    int len = scanner.length();
    long b0 = bitmap0;
    long b1 = bitmap1;
    int minLen = min;
    int maxLen = max;
    int lastProbe = len - minLen;
    boolean canGapScan = selectiveSmallAsciiSet;
    int misses = 0;
    int probe = from + minLen - 1;
    while (probe < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      byte b = bytes[offset + probe];
      if (b < 0 || (((b < 64 ? b0 : b1) & (1L << b)) == 0)) {
        if (probe >= lastProbe) {
          return NO_MATCH;
        }
        int searchStart = probe + 1;
        if (canGapScan
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && len - searchStart >= GAP_SCAN_MIN_REMAINING) {
          int hit = scanner.indexOfCodePointClass(ranges, b0, b1, searchStart, len);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? len - searchStart : hit - searchStart);
          }
          if (hit < 0 || len - hit < minLen) {
            return NO_MATCH;
          }
          int needEnd = hit + minLen;
          int end = hit + 1;
          while (end < needEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            byte nb = bytes[offset + end];
            if (nb < 0 || (((nb < 64 ? b0 : b1) & (1L << nb)) == 0)) {
              break;
            }
            end++;
          }
          if (end == needEnd) {
            if (greedy) {
              int maxEnd = maxLen < 0 ? len : (int) Math.min((long) hit + maxLen, len);
              while (end < maxEnd) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record();
                }
                byte nb = bytes[offset + end];
                if (nb < 0 || (((nb < 64 ? b0 : b1) & (1L << nb)) == 0)) {
                  break;
                }
                end++;
              }
            }
            return pack(hit, end);
          }
          if (end >= lastProbe) {
            return NO_MATCH;
          }
          probe = end + minLen;
          misses = GAP_SCAN_MISS_THRESHOLD - 1;
          continue;
        }
        probe += minLen;
        continue;
      }
      misses = 0;
      int floor = probe - (minLen - 1);
      int runStart = probe;
      while (runStart > floor) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        byte prev = bytes[offset + runStart - 1];
        if (prev < 0 || (((prev < 64 ? b0 : b1) & (1L << prev)) == 0)) {
          break;
        }
        runStart--;
      }
      int needEnd = runStart + minLen;
      if (needEnd > len) {
        return NO_MATCH;
      }
      int end = probe + 1;
      while (end < needEnd) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        byte next = bytes[offset + end];
        if (next < 0 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
          break;
        }
        end++;
      }
      if (end == needEnd) {
        if (greedy) {
          int maxEnd = maxLen < 0 ? len : (int) Math.min((long) runStart + maxLen, len);
          while (end < maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            byte next = bytes[offset + end];
            if (next < 0 || (((next < 64 ? b0 : b1) & (1L << next)) == 0)) {
              break;
            }
            end++;
          }
        }
        return pack(runStart, end);
      }
      if (end >= lastProbe) {
        return NO_MATCH;
      }
      probe = end + minLen;
    }
    return NO_MATCH;
  }

  private long findUtf8Width2(Utf8InputScanner scanner, int from) {
    byte[] bytes = scanner.bytes();
    int offset = scanner.offset();
    int len = scanner.length();
    int minBytes = 2 * min;
    int stride = minBytes - 2;
    int maxPos = len - minBytes;
    byte[] lit = singleCharUtf8Literal;
    int pos = from;
    int asciiMisses = 0;
    int litMisses = 0;
    while (pos <= maxPos) {
      int probe = pos + stride;
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int b = bytes[offset + probe] & 0xFF;
      int lead;
      int cpEnd;
      if (b < 0x80) {
        pos = probe + 1;
        if (++asciiMisses >= GAP_SCAN_MISS_THRESHOLD && pos <= maxPos) {
          int nextNonAscii = scanner.firstNonAscii(pos, len);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(nextNonAscii - pos);
          }
          pos = nextNonAscii;
          asciiMisses = 0;
        }
        continue;
      }
      asciiMisses = 0;
      if (b >= 0xC2 && b <= 0xDF) {
        int b1 = bytes[offset + probe + 1] & 0xFF;
        if ((b1 & 0xC0) != 0x80) {
          pos = probe + 1;
          if (lit != null
              && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
              && len - pos >= GAP_SCAN_MIN_REMAINING) {
            return findSingleCharLiteralUtf8(scanner, pos);
          }
          continue;
        }
        int cp = ((b & 0x1F) << 6) | (b1 & 0x3F);
        if (!containsWidth2CodePoint(cp)) {
          pos = probe + 2;
          if (lit != null
              && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
              && len - pos >= GAP_SCAN_MIN_REMAINING) {
            return findSingleCharLiteralUtf8(scanner, pos);
          }
          continue;
        }
        lead = probe;
        cpEnd = probe + 2;
      } else if ((b & 0xC0) == 0x80) {
        if (probe == pos) {
          pos = probe + 1;
          if (lit != null
              && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
              && len - pos >= GAP_SCAN_MIN_REMAINING) {
            return findSingleCharLiteralUtf8(scanner, pos);
          }
          continue;
        }
        int backLimit = Math.max(pos, probe - 3);
        int candidateLead = probe - 1;
        while (candidateLead > backLimit && (bytes[offset + candidateLead] & 0xC0) == 0x80) {
          candidateLead--;
        }
        if (candidateLead == probe - 1) {
          int b0 = bytes[offset + candidateLead] & 0xFF;
          if (b0 >= 0xC2 && b0 <= 0xDF) {
            int cp = ((b0 & 0x1F) << 6) | (b & 0x3F);
            if (!containsWidth2CodePoint(cp)) {
              pos = probe + 1;
              if (lit != null
                  && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
                  && len - pos >= GAP_SCAN_MIN_REMAINING) {
                return findSingleCharLiteralUtf8(scanner, pos);
              }
              continue;
            }
            lead = candidateLead;
            cpEnd = probe + 1;
          } else {
            long decoded = scanner.decodeForward(candidateLead);
            int decEnd = InputScanner.position(decoded);
            pos = decEnd > probe ? decEnd : probe + 1;
            if (lit != null
                && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
                && len - pos >= GAP_SCAN_MIN_REMAINING) {
              return findSingleCharLiteralUtf8(scanner, pos);
            }
            continue;
          }
        } else {
          long decoded = scanner.decodeForward(candidateLead);
          int decEnd = InputScanner.position(decoded);
          pos = decEnd > probe ? decEnd : probe + 1;
          if (lit != null
              && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
              && len - pos >= GAP_SCAN_MIN_REMAINING) {
            return findSingleCharLiteralUtf8(scanner, pos);
          }
          continue;
        }
      } else {
        long decoded = scanner.decodeForward(probe);
        pos = InputScanner.position(decoded);
        if (lit != null
            && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
            && len - pos >= GAP_SCAN_MIN_REMAINING) {
          return findSingleCharLiteralUtf8(scanner, pos);
        }
        continue;
      }

      // Walk backward in 2-byte steps within [pos, lead]. Because 0xC2..0xDF cannot appear as a
      // UTF-8 continuation byte, any valid 2-byte sequence immediately before runStart is an
      // intact 2-byte scalar.
      int runStart = lead;
      while (runStart - 2 >= pos) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int b0 = bytes[offset + runStart - 2] & 0xFF;
        int b1 = bytes[offset + runStart - 1] & 0xFF;
        if (b0 >= 0xC2
            && b0 <= 0xDF
            && (b1 & 0xC0) == 0x80
            && containsWidth2CodePoint(((b0 & 0x1F) << 6) | (b1 & 0x3F))) {
          runStart -= 2;
        } else {
          break;
        }
      }
      if (runStart > maxPos) {
        return NO_MATCH;
      }
      int have = (cpEnd - runStart) >>> 1;
      int end = cpEnd;
      while (have < min) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int b0 = bytes[offset + end] & 0xFF;
        int b1 = bytes[offset + end + 1] & 0xFF;
        if (b0 >= 0xC2
            && b0 <= 0xDF
            && (b1 & 0xC0) == 0x80
            && containsWidth2CodePoint(((b0 & 0x1F) << 6) | (b1 & 0x3F))) {
          end += 2;
          have++;
        } else {
          break;
        }
      }
      if (have == min) {
        if (greedy) {
          int maxEnd = max < 0 ? len : (int) Math.min(runStart + 2L * max, len);
          while (end + 2 <= maxEnd) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            int b0 = bytes[offset + end] & 0xFF;
            int b1 = bytes[offset + end + 1] & 0xFF;
            if (b0 >= 0xC2
                && b0 <= 0xDF
                && (b1 & 0xC0) == 0x80
                && containsWidth2CodePoint(((b0 & 0x1F) << 6) | (b1 & 0x3F))) {
              end += 2;
            } else {
              break;
            }
          }
        }
        return pack(runStart, end);
      }
      int nb = bytes[offset + end] & 0xFF;
      pos = nb < 0x80 ? end + 1 : InputScanner.position(scanner.decodeForward(end));
      if (lit != null
          && ++litMisses >= GAP_SCAN_MISS_THRESHOLD
          && len - pos >= GAP_SCAN_MIN_REMAINING) {
        return findSingleCharLiteralUtf8(scanner, pos);
      }
    }
    return NO_MATCH;
  }

  private long findGeneralUtf8(Utf8InputScanner scanner, int start) {
    int len = scanner.length();
    long minBytes = (long) minUtf8BytesPerChar * min;
    byte[] lit = singleCharUtf8Literal;
    byte[] mixedPairUtf8 = mixedPairNonAsciiUtf8;
    int misses = 0;
    int cacheLo = 1;
    int cacheHi = 0;
    boolean cacheIn = false;
    int pos = start;
    int runStart = -1;
    int runCount = 0;
    while (pos < len) {
      int ascii = scanner.asciiAt(pos);
      int cp;
      int nextPos;
      if (ascii >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (nonAsciiOnly) {
          runCount = 0;
          if (pos + 1 < len && scanner.asciiAt(pos + 1) >= 0) {
            if (lit != null) {
              int nextNonAscii = scanner.firstNonAscii(pos + 1, len);
              if (WorkCounterConfig.ENABLED) {
                WorkCounter.recordStartScan(nextNonAscii - (pos + 1));
              }
              pos = nextNonAscii;
              if (len - pos < minBytes) {
                return NO_MATCH;
              }
              continue;
            }
            // Delegate long ASCII runs to indexOfNonAsciiClass so SWAR ASCII skipping stays in
            // its own compilation root (independent of caller inline depth) and runs the same
            // path in production and work-counter builds.
            int hit = scanner.indexOfNonAsciiClass(ranges, pos, len);
            if (hit < 0 || len - hit < minBytes) {
              return NO_MATCH;
            }
            pos = hit;
            continue;
          }
          pos++;
          if (len - pos < minBytes) {
            return NO_MATCH;
          }
          continue;
        }
        cp = ascii;
        nextPos = pos + 1;
      } else {
        long decoded = scanner.decodeForward(pos);
        cp = InputScanner.codePoint(decoded);
        nextPos = InputScanner.position(decoded);
      }
      boolean inClass;
      if (singleRange) {
        inClass = cp >= rangeLo && cp <= rangeLo + rangeSpan;
      } else if (cp < LOW_TABLE_LIMIT) {
        inClass = lowTable != null ? lowTable[cp] : containsAsciiChar((char) cp);
      } else if (cp >= cacheLo && cp <= cacheHi) {
        inClass = cacheIn;
      } else {
        int idx = binarySearchInterval(ranges, cp);
        if (idx >= 0) {
          cacheLo = ranges[idx];
          cacheHi = ranges[idx + 1];
          cacheIn = true;
          inClass = true;
        } else {
          int ins = ~idx;
          cacheLo = ins > 0 ? ranges[ins - 1] + 1 : 0;
          cacheHi = ins < ranges.length ? ranges[ins] - 1 : Character.MAX_CODE_POINT;
          cacheIn = false;
          inClass = false;
        }
      }
      if (inClass) {
        if (lit == null) {
          misses = 0;
        }
        if (runCount == 0) {
          runStart = pos;
        }
        runCount++;
        if (runCount == min) {
          if (!greedy) {
            return pack(runStart, nextPos);
          }
          int end = nextPos;
          while ((max < 0 || runCount < max) && end < len) {
            int nextAscii = scanner.asciiAt(end);
            int cp2;
            int endNext;
            if (nextAscii >= 0) {
              if (WorkCounterConfig.ENABLED) {
                WorkCounter.record();
              }
              cp2 = nextAscii;
              endNext = end + 1;
            } else {
              long decoded = scanner.decodeForward(end);
              cp2 = InputScanner.codePoint(decoded);
              endNext = InputScanner.position(decoded);
            }
            if (!containsCodePoint(cp2)) {
              break;
            }
            end = endNext;
            runCount++;
          }
          return pack(runStart, end);
        }
      } else {
        runCount = 0;
        if (lit != null
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && len - nextPos >= GAP_SCAN_MIN_REMAINING) {
          return findSingleCharLiteralUtf8(scanner, nextPos);
        }
        if (mixedPairUtf8 != null
            && ++misses >= GAP_SCAN_MISS_THRESHOLD
            && len - nextPos >= GAP_SCAN_MIN_REMAINING) {
          int hit = findMixedPairUtf8Candidate(scanner, nextPos, len);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.recordStartScan(hit < 0 ? len - nextPos : hit - nextPos);
          }
          if (hit < 0 || len - hit < minBytes) {
            return NO_MATCH;
          }
          pos = hit;
          continue;
        }
      }
      pos = nextPos;
    }
    return NO_MATCH;
  }

  private int findMixedPairUtf8Candidate(Utf8InputScanner scanner, int searchStart, int len) {
    int ascii = mixedPairAscii;
    int first = scanner.indexOfAsciiOrNonAscii(ascii, searchStart, len);
    if (first < 0 || scanner.asciiAt(first) == ascii) {
      return first;
    }
    return scanner.indexOfMixedPair(ascii, mixedPairNonAsciiUtf8, first, len);
  }

  private long findSingleCharLiteralUtf8(Utf8InputScanner scanner, int searchStart) {
    byte[] lit = singleCharUtf8Literal;
    int litLen = lit.length;
    int charBytes = litLen / singleCharUtf8Chars;
    long minBytes = (long) charBytes * min;
    byte[] bytes = scanner.bytes();
    int offset = scanner.offset();
    int len = scanner.length();
    int minLen = min;
    int maxLen = max;
    while (len - searchStart >= minBytes) {
      int hit =
          litLen == 1
              ? scanner.indexOfAscii(rangeLo, searchStart, len)
              : singleCharUtf8RareByte < 0
                  ? scanner.indexOf(lit, singleCharUtf8Failure, singleCharUtf8Shifts, searchStart)
                  : scanner.indexOf(
                      lit,
                      singleCharUtf8Failure,
                      singleCharUtf8Shifts,
                      searchStart,
                      singleCharUtf8RareByte);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.recordStartScan(hit < 0 ? len - searchStart : hit - searchStart);
      }
      if (hit < 0 || len - hit < minBytes) {
        return NO_MATCH;
      }
      int count = singleCharUtf8Chars;
      int end = hit + litLen;
      while (count < minLen
          && end + charBytes <= len
          && matchesSingleCharUtf8(bytes, offset + end, lit, charBytes)) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        end += charBytes;
        count++;
      }
      if (count == minLen) {
        if (greedy) {
          while ((maxLen < 0 || count < maxLen)
              && end + charBytes <= len
              && matchesSingleCharUtf8(bytes, offset + end, lit, charBytes)) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record();
            }
            end += charBytes;
            count++;
          }
        }
        return pack(hit, end);
      }
      searchStart = end + 1;
    }
    return NO_MATCH;
  }

  private static boolean matchesSingleCharUtf8(byte[] bytes, int pos, byte[] lit, int charBytes) {
    return switch (charBytes) {
      case 1 -> bytes[pos] == lit[0];
      case 2 -> bytes[pos] == lit[0] && bytes[pos + 1] == lit[1];
      case 3 -> bytes[pos] == lit[0] && bytes[pos + 1] == lit[1] && bytes[pos + 2] == lit[2];
      default ->
          bytes[pos] == lit[0]
              && bytes[pos + 1] == lit[1]
              && bytes[pos + 2] == lit[2]
              && bytes[pos + 3] == lit[3];
    };
  }

  private long matchGreedyFromUtf8(Utf8InputScanner scanner, int start) {
    int len = scanner.length();
    int end = start;
    int count = 0;
    while ((max < 0 || count < max) && end < len) {
      int ascii = scanner.asciiAt(end);
      int cp;
      int nextEnd;
      if (ascii >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        cp = ascii;
        nextEnd = end + 1;
      } else if (asciiOnly) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        break;
      } else {
        long decoded = scanner.decodeForward(end);
        cp = InputScanner.codePoint(decoded);
        nextEnd = InputScanner.position(decoded);
      }
      if (!containsCodePoint(cp)) {
        break;
      }
      end = nextEnd;
      count++;
    }
    return pack(start, end);
  }

  // ---------------------------------------------------------------------------
  // matches()
  // ---------------------------------------------------------------------------

  boolean matches(String text) {
    int len = text.length();
    if (fixedUtf16Width1) {
      if (len < min || (max >= 0 && len > max)) {
        return false;
      }
      return allMatchFixedUtf16(text, 0, len);
    }
    return matchesGeneralString(text, len);
  }

  boolean matches(StringRegionInputScanner region) {
    int len = region.length();
    if (fixedUtf16Width1) {
      if (len < min || (max >= 0 && len > max)) {
        return false;
      }
      int base = region.offset();
      return allMatchFixedUtf16(region.text(), base, base + len);
    }
    int count = 0;
    int pos = 0;
    while (pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = region.codePointAt(pos);
      if (!containsCodePoint(cp)) {
        return false;
      }
      count++;
      if (max >= 0 && count > max) {
        return false;
      }
      pos += Character.charCount(cp);
    }
    return count >= min;
  }

  boolean matches(Utf8InputScanner scanner) {
    int len = scanner.length();
    if (asciiOnly) {
      if (len < min || (max >= 0 && len > max)) {
        return false;
      }
      byte[] bytes = scanner.bytes();
      int offset = scanner.offset();
      if (singleRange) {
        int lo = rangeLo;
        int hi = rangeLo + rangeSpan;
        for (int i = 0; i < len; i++) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record();
          }
          byte b = bytes[offset + i];
          if (b < lo || b > hi) {
            return false;
          }
        }
        return true;
      }
      for (int i = 0; i < len; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsAsciiByte(bytes[offset + i])) {
          return false;
        }
      }
      return true;
    }
    if (fixedUtf8Width2) {
      if ((len & 1) != 0) {
        return false;
      }
      int cps = len >>> 1;
      if (cps < min || (max >= 0 && cps > max)) {
        return false;
      }
      byte[] bytes = scanner.bytes();
      int offset = scanner.offset();
      for (int i = 0; i < len; i += 2) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        int b0 = bytes[offset + i] & 0xFF;
        int b1 = bytes[offset + i + 1] & 0xFF;
        if (b0 < 0xC2
            || b0 > 0xDF
            || (b1 & 0xC0) != 0x80
            || !containsWidth2CodePoint(((b0 & 0x1F) << 6) | (b1 & 0x3F))) {
          return false;
        }
      }
      return true;
    }
    if (len < (long) minUtf8BytesPerChar * min) {
      return false;
    }
    int count = 0;
    int pos = 0;
    while (pos < len) {
      int ascii = scanner.asciiAt(pos);
      int cp;
      int nextPos;
      if (ascii >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        cp = ascii;
        nextPos = pos + 1;
      } else {
        long decoded = scanner.decodeForward(pos);
        cp = InputScanner.codePoint(decoded);
        nextPos = InputScanner.position(decoded);
      }
      if (!containsCodePoint(cp)) {
        return false;
      }
      count++;
      if (max >= 0 && count > max) {
        return false;
      }
      pos = nextPos;
    }
    return count >= min;
  }

  private boolean allMatchFixedUtf16(String text, int base, int limit) {
    if (singleRange) {
      int lo = rangeLo;
      int span = rangeSpan;
      for (int i = base; i < limit; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if ((char) (text.charAt(i) - lo) > span) {
          return false;
        }
      }
      return true;
    }
    if (asciiOnly) {
      for (int i = base; i < limit; i++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsAsciiChar(text.charAt(i))) {
          return false;
        }
      }
      return true;
    }
    for (int i = base; i < limit; i++) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      if (!containsBmpChar(text.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  private boolean matchesGeneralString(String text, int len) {
    int count = 0;
    int pos = 0;
    while (pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = text.codePointAt(pos);
      if (!containsCodePoint(cp)) {
        return false;
      }
      count++;
      if (max >= 0 && count > max) {
        return false;
      }
      pos += Character.charCount(cp);
    }
    return count >= min;
  }

  // ---------------------------------------------------------------------------
  // lookingAt()
  // ---------------------------------------------------------------------------

  int lookingAt(String text) {
    if (min == 0 && !greedy) {
      return 0;
    }
    int len = text.length();
    if (fixedUtf16Width1) {
      if (len < min) {
        return -1;
      }
      int targetMax = greedy ? (max < 0 ? len : Math.min(max, len)) : min;
      int end = 0;
      while (end < targetMax) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsCodePoint(text.charAt(end))) {
          break;
        }
        end++;
      }
      return end >= min ? end : -1;
    }
    int targetMax = greedy ? max : min;
    int pos = 0;
    int count = 0;
    while ((targetMax < 0 || count < targetMax) && pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = text.codePointAt(pos);
      if (!containsCodePoint(cp)) {
        break;
      }
      pos += Character.charCount(cp);
      count++;
    }
    return count >= min ? pos : -1;
  }

  int lookingAt(StringRegionInputScanner region) {
    if (min == 0 && !greedy) {
      return 0;
    }
    int len = region.length();
    if (fixedUtf16Width1) {
      if (len < min) {
        return -1;
      }
      String text = region.text();
      int base = region.offset();
      int targetMax = greedy ? (max < 0 ? len : Math.min(max, len)) : min;
      int end = 0;
      while (end < targetMax) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsCodePoint(text.charAt(base + end))) {
          break;
        }
        end++;
      }
      return end >= min ? end : -1;
    }
    int targetMax = greedy ? max : min;
    int pos = 0;
    int count = 0;
    while ((targetMax < 0 || count < targetMax) && pos < len) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      int cp = region.codePointAt(pos);
      if (!containsCodePoint(cp)) {
        break;
      }
      pos += Character.charCount(cp);
      count++;
    }
    return count >= min ? pos : -1;
  }

  int lookingAt(Utf8InputScanner scanner) {
    if (min == 0 && !greedy) {
      return 0;
    }
    int len = scanner.length();
    if (asciiOnly) {
      if (len < min) {
        return -1;
      }
      byte[] bytes = scanner.bytes();
      int offset = scanner.offset();
      int targetMax = greedy ? (max < 0 ? len : Math.min(max, len)) : min;
      int end = 0;
      while (end < targetMax) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        if (!containsAsciiByte(bytes[offset + end])) {
          break;
        }
        end++;
      }
      return end >= min ? end : -1;
    }
    if (len < (long) minUtf8BytesPerChar * min) {
      return -1;
    }
    int targetMax = greedy ? max : min;
    int pos = 0;
    int count = 0;
    while ((targetMax < 0 || count < targetMax) && pos < len) {
      int ascii = scanner.asciiAt(pos);
      int cp;
      int nextPos;
      if (ascii >= 0) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        cp = ascii;
        nextPos = pos + 1;
      } else {
        long decoded = scanner.decodeForward(pos);
        cp = InputScanner.codePoint(decoded);
        nextPos = InputScanner.position(decoded);
      }
      if (!containsCodePoint(cp)) {
        break;
      }
      pos = nextPos;
      count++;
    }
    return count >= min ? pos : -1;
  }
}

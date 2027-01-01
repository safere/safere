// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Multi-literal start-acceleration scanners for {@link String} (UTF-16) and non-Vector UTF-8
 * ({@code byte[]}) inputs.
 *
 * <p>Provides three bounded, linear-time multi-literal candidate finders:
 *
 * <ul>
 *   <li>{@link StringWindowed}: growing-window per-literal anchored search over {@link String} for
 *       small exact literal sets (2..8 literals), leveraging HotSpot's vectorized {@code
 *       String.indexOf(char)} intrinsic for both ASCII and non-ASCII literals.
 *   <li>{@link CharHashChain}: Wu-Manber 2-gram shift table over UTF-16 code units for
 *       case-insensitive ({@code (?i)} and {@code (?iu)}) and larger exact literal sets (up to 32
 *       literals, minimum length &ge; 5).
 *   <li>{@link ByteHashChain}: Wu-Manber 2-gram shift table over UTF-8 bytes for non-Vector UTF-8
 *       multi-literal searches (exact ASCII, exact non-ASCII such as Cyrillic/Greek/CJK, {@code
 *       (?i)}, and {@code (?iu)}).
 * </ul>
 *
 * <p>All verification work is bounded by {@link WorkLimit}, and the hash chains also stop when
 * their shifts skip too little input to pay for the table probes. A scanner that stops early
 * returns a proven lower-bound position (on a code-point boundary for UTF-8) so the calling DFA
 * resumes without rescanning already-refuted input.
 */
final class MultiLiteralHashChain {
  private static final int TABLE_SIZE = 2048;
  private static final int TABLE_MASK = TABLE_SIZE - 1;
  private static final int MAX_BUCKETS = 8;
  private static final int MAX_LITERALS = 32;
  private static final int MAX_WINDOWED_EXACT_LITERALS = 8;
  private static final int MAX_SHORT_DIRECT_LITERAL_LEN = 12;

  /**
   * Input units that {@link StringWindowed} first searches for each literal. One nearby match costs
   * a pass over the window for every literal before it, so the window starts small.
   */
  private static final int WINDOWED_INITIAL_WINDOW = 64;

  private static final int WINDOWED_GROWTH_FACTOR = 4;
  private static final int WINDOWED_PROLOGUE_LEN = 8;
  private static final int WINDOWED_MIN_ANCHORED_SPAN = 256;

  /**
   * Shortest literal, in input units, that a hash chain accepts. A probe skips less than this
   * length and costs more than two DFA steps, so a shorter literal does not repay it. {@link
   * ByteHashChain} also accepts a shorter non-ASCII literal, for which the UTF-8 DFA takes a step
   * per byte.
   */
  private static final int MIN_HASH_CHAIN_LEN = 5;

  private static final int WINDOWED_STRIKE_BUDGET = 16;
  private static final int WINDOWED_STRIKE_CHARGE = 4;
  private static final int WINDOWED_MIN_DENSITY_STRIDE = 64;
  private static final int BUDGET_EXHAUSTED = -2;

  /**
   * Shift-table probes after which a hash chain checks how far it has come.
   *
   * <p>Verification work does not bound the cost of a scan whose shifts are all small: {@code
   * (?i)aaaaab|cccccd} on a run of {@code a} moves one position per probe and verifies nothing. A
   * window this short keeps the skip that such a call reports below {@link
   * AcceleratorPolicy#minProfitableSkip}, so the caller's {@link AdaptiveBackoff} charges it.
   */
  private static final int PROBE_WINDOW = 8;

  /**
   * Positions that {@link #PROBE_WINDOW} probes must advance for the scan to go on. A probe costs
   * more than two DFA steps.
   */
  private static final int MIN_PROBE_WINDOW_ADVANCE = 20;

  private static final int MAX_PREFIX_LEN = 32;
  private static final int MAX_UNICODE_PREFIXES_PER_LITERAL = 64;

  private static final int MODE_EXACT = 0;
  private static final int MODE_ASCII_FOLD = 1;
  private static final int MODE_UNICODE_FOLD = 2;

  private MultiLiteralHashChain() {}

  private static int hashChars(char c0, char c1) {
    return ((c0 * 31 + c1) ^ (c0 >>> 5)) & TABLE_MASK;
  }

  private static int hashBytes(byte b0, byte b1) {
    return ((b0 & 0xFF) * 67 + (b1 & 0xFF)) & TABLE_MASK;
  }

  /**
   * Growing-window per-literal anchored search for small exact literal sets (2..8 literals) on
   * {@link String} and {@link StringRegionInputScanner}.
   */
  static final class StringWindowed {
    private final String[] literals;
    private final StringLiteralSearch.Plan[] plans;
    private final int minLength;
    private final long firstCharBloom;

    private StringWindowed(
        String[] literals, StringLiteralSearch.Plan[] plans, int minLength, long firstCharBloom) {
      this.literals = literals;
      this.plans = plans;
      this.minLength = minLength;
      this.firstCharBloom = firstCharBloom;
    }

    static StringWindowed compile(String[] literals) {
      if (literals == null
          || literals.length < 2
          || literals.length > MAX_WINDOWED_EXACT_LITERALS) {
        return null;
      }
      String[] copy = Arrays.copyOf(literals, literals.length);
      StringLiteralSearch.Plan[] plans = new StringLiteralSearch.Plan[copy.length];
      int minLen = Integer.MAX_VALUE;
      long bloom = 0L;
      for (int i = 0; i < copy.length; i++) {
        String lit = copy[i];
        if (lit == null || lit.isEmpty()) {
          return null;
        }
        StringLiteralSearch.Plan plan = StringLiteralSearch.Plan.compile(lit);
        // Long literals without an anchor cannot use unbudgeted String.indexOf(String).
        if (lit.length() > MAX_SHORT_DIRECT_LITERAL_LEN
            && plan.anchorOffset() == StringLiteralSearch.NO_ANCHOR) {
          return null;
        }
        plans[i] = plan;
        minLen = Math.min(minLen, lit.length());
        bloom |= 1L << (lit.charAt(0) & 63);
      }
      return new StringWindowed(copy, plans, minLen, bloom);
    }

    int search(String text, int fromIndex) {
      int start = Math.max(0, fromIndex);
      return searchSlice(text, start, text.length());
    }

    int search(StringRegionInputScanner region, int fromIndex) {
      int start = Math.max(0, fromIndex);
      int base = region.offset();
      int res = searchSlice(region.text(), base + start, base + region.length());
      return res < 0 ? -1 : res - base;
    }

    private int searchSlice(String text, int start, int end) {
      if (end - start < minLength) {
        return -1;
      }
      // Short scalar prologue catches dense/adjacent matches in a few cycles without window setup.
      int lastPossible = end - minLength;
      int prologueEnd = start + Math.min(lastPossible - start + 1, WINDOWED_PROLOGUE_LEN);
      for (int p = start; p < prologueEnd; p++) {
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record();
        }
        char c = text.charAt(p);
        if ((firstCharBloom & (1L << (c & 63))) != 0) {
          for (String lit : literals) {
            if (lit.charAt(0) == c && WorkLimit.candidateInBounds(p, start, end, lit.length())) {
              if (WorkCounterConfig.ENABLED) {
                WorkCounter.record(lit.length());
              }
              if (text.startsWith(lit, p)) {
                return p;
              }
            }
          }
        }
      }

      int pos = prologueEnd;
      if (pos > start
          && pos < end
          && Character.isLowSurrogate(text.charAt(pos))
          && Character.isHighSurrogate(text.charAt(pos - 1))) {
        pos++;
      }
      if (pos > lastPossible) {
        return -1;
      }

      long workLimit = WorkLimit.forRemaining(end - start);
      long verificationWork = 0;
      int window = WINDOWED_INITIAL_WINDOW;
      while (pos < end) {
        int limit = pos + Math.min(window, end - pos);
        if (limit < end
            && Character.isLowSurrogate(text.charAt(limit))
            && Character.isHighSurrogate(text.charAt(limit - 1))) {
          limit++;
        }
        int best = limit;
        for (int i = 0; i < literals.length; i++) {
          String lit = literals[i];
          int litLen = lit.length();
          int searchEnd = best + Math.min(litLen - 1, end - best);
          if (searchEnd - pos < litLen) {
            continue;
          }
          StringLiteralSearch.Plan plan = plans[i];
          int idx;
          if (plan.anchorOffset() != StringLiteralSearch.NO_ANCHOR
              && (searchEnd - pos >= WINDOWED_MIN_ANCHORED_SPAN
                  || litLen > MAX_SHORT_DIRECT_LITERAL_LEN)) {
            long result =
                indexOfAnchoredBounded(
                    text,
                    lit,
                    plan.anchorOffset(),
                    plan.anchor(),
                    pos,
                    searchEnd,
                    verificationWork,
                    workLimit);
            if (result == BUDGET_EXHAUSTED) {
              return pos;
            }
            idx = (int) result;
            verificationWork = result >>> 32;
          } else {
            idx = text.indexOf(lit, pos, searchEnd);
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record(idx >= 0 ? idx - pos + litLen : searchEnd - pos);
            }
          }
          if (idx >= 0 && idx < best) {
            best = idx;
            if (best == pos) {
              break;
            }
          }
        }
        if (best < limit) {
          return best;
        }
        pos = limit;
        window = (int) Math.min((long) window * WINDOWED_GROWTH_FACTOR, end - pos);
      }
      return -1;
    }

    /**
     * Anchored search within {@code [from, end)}. Returns {@link #BUDGET_EXHAUSTED} on work-limit
     * exhaustion, or packs {@code (updatedWork << 32) | (idx & 0xFFFF_FFFFL)} where {@code idx} is
     * either a match index or {@code -1}.
     */
    private static long indexOfAnchoredBounded(
        String text,
        String literal,
        int anchorOffset,
        char anchor,
        int from,
        int end,
        long verificationWork,
        long workLimit) {
      int litLen = literal.length();
      int lastStart = end - litLen;
      int lastCharOffset = litLen - 1;
      char lastChar = literal.charAt(lastCharOffset);
      int anchorEnd = lastStart + anchorOffset + 1;
      int pos = from;
      int strikes = 0;
      int lastCandidate = pos;
      boolean longLiteral = litLen > MAX_SHORT_DIRECT_LITERAL_LEN;

      while (pos <= lastStart) {
        int searchFrom = pos + anchorOffset;
        int hit = text.indexOf(anchor, searchFrom, anchorEnd);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(hit < 0 ? anchorEnd - searchFrom : hit - searchFrom);
        }
        if (hit < 0) {
          return (verificationWork << 32) | 0xFFFF_FFFFL;
        }
        int candidate = hit - anchorOffset;
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(litLen);
        }
        if (text.charAt(candidate + lastCharOffset) == lastChar
            && text.startsWith(literal, candidate)) {
          return (verificationWork << 32) | (candidate & 0xFFFF_FFFFL);
        }
        if (longLiteral) {
          verificationWork += litLen;
          if (WorkLimit.isExhausted(verificationWork, workLimit)) {
            return BUDGET_EXHAUSTED;
          }
        }
        int stride = candidate - lastCandidate;
        lastCandidate = candidate;
        pos = candidate + 1;
        if (stride < WINDOWED_MIN_DENSITY_STRIDE) {
          if ((strikes += WINDOWED_STRIKE_CHARGE) >= WINDOWED_STRIKE_BUDGET) {
            if (longLiteral) {
              return BUDGET_EXHAUSTED;
            }
            int direct = text.indexOf(literal, pos, end);
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record(direct >= 0 ? direct - pos + litLen : end - pos);
            }
            return (verificationWork << 32) | (direct & 0xFFFF_FFFFL);
          }
        } else if (strikes > 0) {
          strikes--;
        }
      }
      return (verificationWork << 32) | 0xFFFF_FFFFL;
    }
  }

  /**
   * Wu-Manber 2-gram shift-table multi-literal scanner over UTF-16 {@link CharSequence} inputs.
   * Handles exact, ASCII case-insensitive, and Unicode case-insensitive literal sets.
   */
  static final class CharHashChain {
    private final int mode;
    private final byte[] shifts;
    private final byte[] bucketMasks;
    private final String[] literals;
    private final char[][][] foldChars;
    private final int[][] bucketLiterals;
    private final int minLength;

    private CharHashChain(
        int mode,
        byte[] shifts,
        byte[] bucketMasks,
        String[] literals,
        char[][][] foldChars,
        int[][] bucketLiterals,
        int minLength) {
      this.mode = mode;
      this.shifts = shifts;
      this.bucketMasks = bucketMasks;
      this.literals = literals;
      this.foldChars = foldChars;
      this.bucketLiterals = bucketLiterals;
      this.minLength = minLength;
    }

    static CharHashChain compile(String[] literals, boolean foldCase, boolean unicodeFold) {
      if (literals == null || literals.length < 2 || literals.length > MAX_LITERALS) {
        return null;
      }
      int n = literals.length;
      int minLen = Integer.MAX_VALUE;
      for (String lit : literals) {
        if (lit == null || lit.length() < MIN_HASH_CHAIN_LEN) {
          return null;
        }
        minLen = Math.min(minLen, lit.length());
      }

      int mode = !foldCase ? MODE_EXACT : (unicodeFold ? MODE_UNICODE_FOLD : MODE_ASCII_FOLD);
      String[] normalized = new String[n];
      char[][][] foldChars = mode == MODE_UNICODE_FOLD ? new char[n][][] : null;

      for (int i = 0; i < n; i++) {
        String lit = literals[i];
        if (mode == MODE_ASCII_FOLD) {
          char[] lower = new char[lit.length()];
          for (int j = 0; j < lit.length(); j++) {
            char c = lit.charAt(j);
            if (c > 127) {
              return null;
            }
            lower[j] = Ascii.toLowerCase(c);
          }
          normalized[i] = new String(lower);
        } else if (mode == MODE_UNICODE_FOLD) {
          char[][] litFolds = new char[lit.length()][];
          for (int j = 0; j < lit.length(); j++) {
            char c = lit.charAt(j);
            if (Character.isSurrogate(c)) {
              return null;
            }
            int[] variants = TeddyModel.unicodeFoldVariants(c);
            if (variants == null) {
              return null;
            }
            char[] varChars = new char[variants.length];
            for (int v = 0; v < variants.length; v++) {
              if (variants[v] > Character.MAX_VALUE || Character.isSurrogate((char) variants[v])) {
                return null;
              }
              varChars[v] = (char) variants[v];
            }
            litFolds[j] = varChars;
          }
          foldChars[i] = litFolds;
          normalized[i] = lit;
        } else {
          normalized[i] = lit;
        }
      }

      int prefixLen = Math.min(minLen, MAX_PREFIX_LEN);
      byte[] shifts = new byte[TABLE_SIZE];
      byte[] bucketMasks = new byte[TABLE_SIZE];
      int defaultShift = Math.min(127, prefixLen - 1);
      Arrays.fill(shifts, (byte) defaultShift);

      int numBuckets = Math.min(n, MAX_BUCKETS);
      int[] literalBuckets = new int[n];
      for (int i = 0; i < n; i++) {
        int bucket = i % numBuckets;
        literalBuckets[i] = bucket;
        byte mask = (byte) (1 << bucket);

        for (int j = 0; j <= prefixLen - 2; j++) {
          int shiftVal = prefixLen - 2 - j;
          char[] v0 =
              charVariantsAt(mode, normalized[i], foldChars != null ? foldChars[i] : null, j);
          char[] v1 =
              charVariantsAt(mode, normalized[i], foldChars != null ? foldChars[i] : null, j + 1);
          for (char c0 : v0) {
            for (char c1 : v1) {
              int h = hashChars(c0, c1);
              if (shiftVal == 0) {
                shifts[h] = 0;
                bucketMasks[h] |= mask;
              } else if ((shifts[h] & 0xFF) > shiftVal) {
                shifts[h] = (byte) shiftVal;
              }
            }
          }
        }
      }

      int[][] bucketLiterals = buildBucketLiterals(literalBuckets);
      return new CharHashChain(
          mode, shifts, bucketMasks, normalized, foldChars, bucketLiterals, prefixLen);
    }

    private static char[] charVariantsAt(int mode, String lit, char[][] litFolds, int pos) {
      if (mode == MODE_UNICODE_FOLD) {
        return litFolds[pos];
      }
      char c = lit.charAt(pos);
      if (mode == MODE_ASCII_FOLD && c >= 'a' && c <= 'z') {
        return new char[] {c, (char) (c - 32)};
      }
      return new char[] {c};
    }

    int search(String text, int fromIndex) {
      int start = Math.max(0, fromIndex);
      return searchSlice(text, start, text.length());
    }

    int search(StringRegionInputScanner region, int fromIndex) {
      int start = Math.max(0, fromIndex);
      int base = region.offset();
      int res = searchSlice(region.text(), base + start, base + region.length());
      return res < 0 ? -1 : res - base;
    }

    private int searchSlice(String text, int start, int end) {
      if (end - start < minLength) {
        return -1;
      }
      int last = minLength - 1;
      int pos = start + last;
      long verificationWork = 0;

      while (pos < end) {
        int windowStart = pos;
        for (int probe = 0; probe < PROBE_WINDOW && pos < end; probe++) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record();
          }
          int h = hashChars(text.charAt(pos - 1), text.charAt(pos));
          int shift = shifts[h] & 0xFF;
          if (shift > 0) {
            if (shift >= end - pos) {
              return -1;
            }
            pos += shift;
            continue;
          }
          int candidate = pos - last;
          pos++;
          if (candidate > start && splitsSurrogatePair(text, candidate)) {
            continue;
          }
          int mask = bucketMasks[h] & 0xFF;
          while (mask != 0) {
            int b = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            for (int litIdx : bucketLiterals[b]) {
              String lit = literals[litIdx];
              int litLen = lit.length();
              if (WorkLimit.candidateInBounds(candidate, start, end, litLen)) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record(litLen);
                }
                if (matchesAt(text, candidate, litIdx)) {
                  return candidate;
                }
                verificationWork += litLen;
                if (WorkLimit.outgrowsProgress(verificationWork, candidate - start)) {
                  return candidate;
                }
              }
            }
          }
        }
        if (pos < end && pos - windowStart < MIN_PROBE_WINDOW_ADVANCE) {
          // Every earlier start is refuted, so the caller resumes here without rescanning.
          int resume = pos - last;
          return splitsSurrogatePair(text, resume) ? resume + 1 : resume;
        }
      }
      return -1;
    }

    private static boolean splitsSurrogatePair(String text, int position) {
      return Character.isLowSurrogate(text.charAt(position))
          && Character.isHighSurrogate(text.charAt(position - 1));
    }

    private boolean matchesAt(String text, int candidate, int litIdx) {
      if (mode == MODE_EXACT) {
        return text.startsWith(literals[litIdx], candidate);
      }
      if (mode == MODE_ASCII_FOLD) {
        String lit = literals[litIdx];
        return Ascii.regionMatchesIgnoreCase(text, candidate, lit, lit.length());
      }
      char[][] litFolds = foldChars[litIdx];
      for (int i = 0; i < litFolds.length; i++) {
        char actual = text.charAt(candidate + i);
        char[] allowed = litFolds[i];
        boolean ok = false;
        for (char c : allowed) {
          if (actual == c) {
            ok = true;
            break;
          }
        }
        if (!ok) {
          return false;
        }
      }
      return true;
    }
  }

  /**
   * Wu-Manber 2-gram shift-table multi-literal scanner over UTF-8 {@code byte[]} inputs for the
   * non-Vector provider. Handles exact ASCII, exact non-ASCII (Cyrillic, Greek, CJK), {@code (?i)},
   * and {@code (?iu)} literal sets.
   */
  static final class ByteHashChain {
    private final int mode;
    private final byte[] shifts;
    private final byte[] bucketMasks;
    private final byte[][] utf8Literals;
    private final int[][][] foldCodePoints;
    private final int[][] bucketLiterals;
    private final int minByteLength;

    private ByteHashChain(
        int mode,
        byte[] shifts,
        byte[] bucketMasks,
        byte[][] utf8Literals,
        int[][][] foldCodePoints,
        int[][] bucketLiterals,
        int minByteLength) {
      this.mode = mode;
      this.shifts = shifts;
      this.bucketMasks = bucketMasks;
      this.utf8Literals = utf8Literals;
      this.foldCodePoints = foldCodePoints;
      this.bucketLiterals = bucketLiterals;
      this.minByteLength = minByteLength;
    }

    static ByteHashChain compile(String[] literals, boolean foldCase, boolean unicodeFold) {
      return compile(literals, foldCase, unicodeFold, null);
    }

    /**
     * Compiles a hash chain for {@code literals}, or returns null if they are ineligible.
     *
     * @param foldCodePoints the case variants of each literal's code points, as in {@link
     *     TeddyModel#foldCodePoints}, or null to compute the variants that a Unicode fold needs
     */
    static ByteHashChain compile(
        String[] literals, boolean foldCase, boolean unicodeFold, int[][][] foldCodePoints) {
      if (literals == null || literals.length < 2 || literals.length > MAX_LITERALS) {
        return null;
      }
      if (!foldCase && !unicodeFold) {
        return compileExact(literals);
      }
      if (foldCase && !unicodeFold) {
        return compileAsciiFold(literals);
      }
      return compileUnicodeFold(literals, foldCodePoints);
    }

    private static ByteHashChain compileExact(String[] literals) {
      int n = literals.length;
      byte[][] utf8Literals = new byte[n][];
      int minLen = Integer.MAX_VALUE;
      boolean allAscii = true;
      for (int i = 0; i < n; i++) {
        String lit = literals[i];
        if (lit == null || lit.isEmpty() || TeddyModel.hasUnpairedSurrogate(lit)) {
          return null;
        }
        if (allAscii && !Ascii.isAscii(lit)) {
          allAscii = false;
        }
        byte[] bytes = lit.getBytes(UTF_8);
        utf8Literals[i] = bytes;
        minLen = Math.min(minLen, bytes.length);
      }
      if (allAscii) {
        if (minLen < MIN_HASH_CHAIN_LEN) {
          return null;
        }
      } else if (minLen < 4) {
        return null;
      }

      int prefixLen = Math.min(minLen, MAX_PREFIX_LEN);
      byte[] shifts = new byte[TABLE_SIZE];
      byte[] bucketMasks = new byte[TABLE_SIZE];
      int defaultShift = Math.min(127, prefixLen - 1);
      Arrays.fill(shifts, (byte) defaultShift);

      int numBuckets = Math.min(n, MAX_BUCKETS);
      int[] literalBuckets = new int[n];
      for (int i = 0; i < n; i++) {
        int bucket = i % numBuckets;
        literalBuckets[i] = bucket;
        byte mask = (byte) (1 << bucket);
        byte[] bytes = utf8Literals[i];
        for (int j = 0; j <= prefixLen - 2; j++) {
          int shiftVal = prefixLen - 2 - j;
          int h = hashBytes(bytes[j], bytes[j + 1]);
          if (shiftVal == 0) {
            shifts[h] = 0;
            bucketMasks[h] |= mask;
          } else if ((shifts[h] & 0xFF) > shiftVal) {
            shifts[h] = (byte) shiftVal;
          }
        }
      }
      return new ByteHashChain(
          MODE_EXACT,
          shifts,
          bucketMasks,
          utf8Literals,
          null,
          buildBucketLiterals(literalBuckets),
          prefixLen);
    }

    private static ByteHashChain compileAsciiFold(String[] literals) {
      int n = literals.length;
      byte[][] utf8Literals = new byte[n][];
      int minLen = Integer.MAX_VALUE;
      for (int i = 0; i < n; i++) {
        String lit = literals[i];
        if (lit == null || lit.length() < MIN_HASH_CHAIN_LEN) {
          return null;
        }
        byte[] bytes = new byte[lit.length()];
        for (int j = 0; j < lit.length(); j++) {
          char c = lit.charAt(j);
          if (c > 127) {
            return null;
          }
          bytes[j] = (byte) Ascii.toLowerCase(c);
        }
        utf8Literals[i] = bytes;
        minLen = Math.min(minLen, bytes.length);
      }

      int prefixLen = Math.min(minLen, MAX_PREFIX_LEN);
      byte[] shifts = new byte[TABLE_SIZE];
      byte[] bucketMasks = new byte[TABLE_SIZE];
      int defaultShift = Math.min(127, prefixLen - 1);
      Arrays.fill(shifts, (byte) defaultShift);

      int numBuckets = Math.min(n, MAX_BUCKETS);
      int[] literalBuckets = new int[n];
      for (int i = 0; i < n; i++) {
        int bucket = i % numBuckets;
        literalBuckets[i] = bucket;
        byte mask = (byte) (1 << bucket);
        byte[] bytes = utf8Literals[i];
        for (int j = 0; j <= prefixLen - 2; j++) {
          int shiftVal = prefixLen - 2 - j;
          byte b0 = bytes[j];
          byte b1 = bytes[j + 1];
          boolean alpha0 = b0 >= 'a' && b0 <= 'z';
          boolean alpha1 = b1 >= 'a' && b1 <= 'z';
          for (int k0 = 0; k0 < (alpha0 ? 2 : 1); k0++) {
            byte v0 = k0 == 0 ? b0 : (byte) (b0 - 32);
            for (int k1 = 0; k1 < (alpha1 ? 2 : 1); k1++) {
              byte v1 = k1 == 0 ? b1 : (byte) (b1 - 32);
              int h = hashBytes(v0, v1);
              if (shiftVal == 0) {
                shifts[h] = 0;
                bucketMasks[h] |= mask;
              } else if ((shifts[h] & 0xFF) > shiftVal) {
                shifts[h] = (byte) shiftVal;
              }
            }
          }
        }
      }
      return new ByteHashChain(
          MODE_ASCII_FOLD,
          shifts,
          bucketMasks,
          utf8Literals,
          null,
          buildBucketLiterals(literalBuckets),
          prefixLen);
    }

    private static ByteHashChain compileUnicodeFold(String[] literals, int[][][] knownFolds) {
      int n = literals.length;
      int[][][] foldCodePoints = new int[n][][];
      byte[][][][] encodedVariants = new byte[n][][][];
      int minByteLen = Integer.MAX_VALUE;
      boolean allAscii = true;

      for (int i = 0; i < n; i++) {
        String lit = literals[i];
        if (lit == null || lit.isEmpty() || TeddyModel.hasUnpairedSurrogate(lit)) {
          return null;
        }
        if (allAscii && !Ascii.isAscii(lit)) {
          allAscii = false;
        }
        int[] cps = lit.codePoints().toArray();
        int[][] litFolds = new int[cps.length][];
        byte[][][] litEncoded = new byte[cps.length][][];
        int litMinBytes = 0;
        for (int j = 0; j < cps.length; j++) {
          int[] variants =
              knownFolds != null ? knownFolds[i][j] : TeddyModel.unicodeFoldVariants(cps[j]);
          if (variants == null) {
            return null;
          }
          litFolds[j] = variants;
          byte[][] varBytes = new byte[variants.length][];
          int cpMinW = Integer.MAX_VALUE;
          for (int v = 0; v < variants.length; v++) {
            byte[] enc = Character.toString(variants[v]).getBytes(UTF_8);
            varBytes[v] = enc;
            cpMinW = Math.min(cpMinW, enc.length);
          }
          litEncoded[j] = varBytes;
          litMinBytes += cpMinW;
        }
        foldCodePoints[i] = litFolds;
        encodedVariants[i] = litEncoded;
        minByteLen = Math.min(minByteLen, litMinBytes);
      }

      if (allAscii) {
        if (minByteLen < MIN_HASH_CHAIN_LEN) {
          return null;
        }
      } else if (minByteLen < 4) {
        return null;
      }

      int prefixLen = Math.min(minByteLen, MAX_PREFIX_LEN);
      byte[] shifts = new byte[TABLE_SIZE];
      byte[] bucketMasks = new byte[TABLE_SIZE];
      int defaultShift = Math.min(127, prefixLen - 1);
      Arrays.fill(shifts, (byte) defaultShift);

      int numBuckets = Math.min(n, MAX_BUCKETS);
      int[] literalBuckets = new int[n];
      for (int i = 0; i < n; i++) {
        int bucket = i % numBuckets;
        literalBuckets[i] = bucket;
        byte mask = (byte) (1 << bucket);

        if (!insertUnicodeByteGrams(encodedVariants[i], prefixLen, shifts, bucketMasks, mask)) {
          return null;
        }
      }
      return new ByteHashChain(
          MODE_UNICODE_FOLD,
          shifts,
          bucketMasks,
          null,
          foldCodePoints,
          buildBucketLiterals(literalBuckets),
          prefixLen);
    }

    private static boolean insertUnicodeByteGrams(
        byte[][][] encodedLiteral, int minByteLen, byte[] shifts, byte[] bucketMasks, byte mask) {
      boolean uniformPrefix = true;
      int covered = 0;
      for (byte[][] variants : encodedLiteral) {
        if (covered >= minByteLen) {
          break;
        }
        int w = variants[0].length;
        for (int v = 1; v < variants.length; v++) {
          if (variants[v].length != w) {
            uniformPrefix = false;
            break;
          }
        }
        if (!uniformPrefix) {
          break;
        }
        covered += w;
      }

      if (uniformPrefix) {
        byte[][] allowedAt = new byte[minByteLen][];
        int bytePos = 0;
        for (byte[][] variants : encodedLiteral) {
          if (bytePos >= minByteLen) {
            break;
          }
          int w = variants[0].length;
          for (int b = 0; b < w && bytePos < minByteLen; b++) {
            byte[] vals = new byte[variants.length];
            int count = 0;
            for (byte[] var : variants) {
              byte val = var[b];
              boolean seen = false;
              for (int k = 0; k < count; k++) {
                if (vals[k] == val) {
                  seen = true;
                  break;
                }
              }
              if (!seen) {
                vals[count++] = val;
              }
            }
            allowedAt[bytePos++] = Arrays.copyOf(vals, count);
          }
        }
        insertByteSetGrams(allowedAt, minByteLen, shifts, bucketMasks, mask);
        return true;
      }

      List<byte[][]> templates = new ArrayList<>();
      if (!collectByteSetTemplates(
          encodedLiteral, 0, new byte[minByteLen][], 0, minByteLen, templates)) {
        return false;
      }
      for (byte[][] tmpl : templates) {
        insertByteSetGrams(tmpl, minByteLen, shifts, bucketMasks, mask);
      }
      return true;
    }

    private static void insertByteSetGrams(
        byte[][] sets, int prefixLen, byte[] shifts, byte[] bucketMasks, byte mask) {
      for (int j = 0; j <= prefixLen - 2; j++) {
        int shiftVal = prefixLen - 2 - j;
        for (byte b0 : sets[j]) {
          for (byte b1 : sets[j + 1]) {
            int h = hashBytes(b0, b1);
            if (shiftVal == 0) {
              shifts[h] = 0;
              bucketMasks[h] |= mask;
            } else if ((shifts[h] & 0xFF) > shiftVal) {
              shifts[h] = (byte) shiftVal;
            }
          }
        }
      }
    }

    /**
     * Groups fold variants of each code point by their UTF-8 byte width (1, 2, 3, or 4 bytes),
     * collapsing equal-width variants (such as 'a'/'A' or 'İ'/'ı') into per-offset byte sets. This
     * keeps template counts tiny (typically 1..4) even for long ASCII words with multiple letters.
     */
    private static boolean collectByteSetTemplates(
        byte[][][] encodedLiteral,
        int cpIdx,
        byte[][] current,
        int filled,
        int targetLen,
        List<byte[][]> out) {
      if (filled >= targetLen) {
        out.add(Arrays.copyOf(current, targetLen));
        return out.size() <= MAX_UNICODE_PREFIXES_PER_LITERAL;
      }
      if (cpIdx >= encodedLiteral.length) {
        return false;
      }
      byte[][] variants = encodedLiteral[cpIdx];
      for (int width = 1; width <= 4; width++) {
        int count = 0;
        for (byte[] v : variants) {
          if (v.length == width) {
            count++;
          }
        }
        if (count == 0) {
          continue;
        }
        int step = Math.min(width, targetLen - filled);
        for (int b = 0; b < step; b++) {
          byte[] set = new byte[count];
          int setLen = 0;
          for (byte[] v : variants) {
            if (v.length == width) {
              byte val = v[b];
              boolean seen = false;
              for (int k = 0; k < setLen; k++) {
                if (set[k] == val) {
                  seen = true;
                  break;
                }
              }
              if (!seen) {
                set[setLen++] = val;
              }
            }
          }
          current[filled + b] = Arrays.copyOf(set, setLen);
        }
        if (!collectByteSetTemplates(
            encodedLiteral, cpIdx + 1, current, filled + step, targetLen, out)) {
          return false;
        }
      }
      return true;
    }

    int search(Utf8InputScanner scanner, int fromIndex) {
      int start = Math.max(0, fromIndex);
      int length = scanner.length();
      if (length - start < minByteLength) {
        return -1;
      }
      byte[] bytes = scanner.bytes();
      int offset = scanner.offset();
      int last = minByteLength - 1;
      int pos = start + last;
      long verificationWork = 0;

      while (pos < length) {
        int windowStart = pos;
        for (int probe = 0; probe < PROBE_WINDOW && pos < length; probe++) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record();
          }
          int h = hashBytes(bytes[offset + pos - 1], bytes[offset + pos]);
          int shift = shifts[h] & 0xFF;
          if (shift > 0) {
            if (shift >= length - pos) {
              return -1;
            }
            pos += shift;
            continue;
          }
          int candidate = pos - last;
          pos++;
          if ((bytes[offset + candidate] & 0xC0) == 0x80) {
            continue;
          }
          int mask = bucketMasks[h] & 0xFF;
          while (mask != 0) {
            int b = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            for (int litIdx : bucketLiterals[b]) {
              int work = verifyUtf8Literal(bytes, offset, length, candidate, litIdx);
              if (work < 0) {
                return candidate;
              }
              if (work > 0) {
                verificationWork += work;
                if (WorkLimit.outgrowsProgress(verificationWork, candidate - start)) {
                  return candidate;
                }
              }
            }
          }
        }
        if (pos < length && pos - windowStart < MIN_PROBE_WINDOW_ADVANCE) {
          // Every earlier start is refuted, so the caller resumes here without rescanning. No
          // literal starts on a continuation byte.
          int resume = pos - last;
          while (resume < length && (bytes[offset + resume] & 0xC0) == 0x80) {
            resume++;
          }
          return resume > length - minByteLength ? -1 : resume;
        }
      }
      return -1;
    }

    private int verifyUtf8Literal(byte[] bytes, int offset, int length, int candidate, int litIdx) {
      if (mode == MODE_EXACT) {
        byte[] lit = utf8Literals[litIdx];
        if (!WorkLimit.candidateInBounds(candidate, 0, length, lit.length)) {
          return 0;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(lit.length);
        }
        if (bytes[offset + candidate] == lit[0]
            && ByteSwarScan.matchesAt(bytes, offset, lit, candidate)) {
          return -1;
        }
        return lit.length;
      }
      if (mode == MODE_ASCII_FOLD) {
        byte[] lit = utf8Literals[litIdx];
        if (!WorkLimit.candidateInBounds(candidate, 0, length, lit.length)) {
          return 0;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(lit.length);
        }
        if (TeddyModel.matchesAsciiIgnoreCaseAt(bytes, offset + candidate, lit)) {
          return -1;
        }
        return lit.length;
      }
      int[][] litFolds = foldCodePoints[litIdx];
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(litFolds.length);
      }
      if (TeddyModel.matchesUnicodeIgnoreCaseUtf8(bytes, offset, length, candidate, litFolds)) {
        return -1;
      }
      return litFolds.length;
    }
  }

  private static int[][] buildBucketLiterals(int[] literalBuckets) {
    int[] counts = new int[MAX_BUCKETS];
    for (int b : literalBuckets) {
      counts[b]++;
    }
    int[][] result = new int[MAX_BUCKETS][];
    for (int b = 0; b < MAX_BUCKETS; b++) {
      result[b] = new int[counts[b]];
      counts[b] = 0;
    }
    for (int i = 0; i < literalBuckets.length; i++) {
      int b = literalBuckets[i];
      result[b][counts[b]++] = i;
    }
    return result;
  }
}

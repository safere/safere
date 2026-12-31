// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.lang.invoke.MethodHandles.byteArrayViewVarHandle;
import static java.nio.ByteOrder.nativeOrder;
import static java.util.Objects.requireNonNull;
import static org.safere.ByteScanBounds.lastLoadStart;
import static org.safere.ByteScanBounds.lastMatchStart;
import static org.safere.ByteScanBounds.lastWideScanStart;
import static org.safere.Swar.BYTE_HIGH_BITS;
import static org.safere.Swar.BYTE_ONES;

import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** Shared 64-bit SWAR kernels for scanning bounded 1-byte sequences. */
abstract class ByteSwarScan {

  /**
   * Input sizes at which the SWAR candidate filter overtakes the skip loop. The filter always
   * advances eight positions per step, while the skip loop can advance as far as the literal
   * length. These cutoffs come from measurements of the original candidate filter and should be
   * rechecked when changing its verification costs.
   */
  static final int MIN_FILTER_LENGTH = 64;

  static final int FILTER_LENGTH_FACTOR = 40;

  static final int NON_ASCII_SKIP_MIN_LENGTH = 128;

  private static final VarHandle LONG_VIEW = byteArrayViewVarHandle(long[].class, nativeOrder());

  private static final boolean LITTLE_ENDIAN = nativeOrder() == ByteOrder.LITTLE_ENDIAN;

  final byte[] bytes;
  final int offset;
  final int length;

  ByteSwarScan(byte[] bytes, int offset, int length) {
    this.bytes = requireNonNull(bytes, "bytes");
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IndexOutOfBoundsException(
          "offset=" + offset + ", length=" + length + ", arrayLength=" + bytes.length);
    }
    this.offset = offset;
    this.length = length;
  }

  static long filterThreshold(int literalLength) {
    return Math.max(MIN_FILTER_LENGTH, (long) literalLength * FILTER_LENGTH_FACTOR);
  }

  final int indexOfByte(byte target, int start) {
    return indexOfByte(bytes, offset, length, target, start);
  }

  static int indexOfByte(byte[] bytes, int offset, int length, byte target, int start) {
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    long repeatedTarget = (target & 0xFFL) * BYTE_ONES;
    while (position <= wordEnd) {
      long difference = (long) LONG_VIEW.get(bytes, offset + position) ^ repeatedTarget;
      if (((difference - BYTE_ONES) & ~difference & BYTE_HIGH_BITS) != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          if (bytes[offset + position + index] == target) {
            return position + index;
          }
        }
      }
      position += Long.BYTES;
    }
    while (position < length) {
      if (bytes[offset + position] == target) {
        return position;
      }
      position++;
    }
    return -1;
  }

  static int indexOfByteOrNonAscii(byte[] bytes, int offset, int length, byte target, int start) {
    return indexOfBytesOrNonAscii(bytes, offset, length, target, target, target, start, 1);
  }

  static int indexOfBytePairOrNonAscii(
      byte[] bytes, int offset, int length, byte first, byte second, int start) {
    return indexOfBytesOrNonAscii(bytes, offset, length, first, second, second, start, 2);
  }

  static int indexOfByteTripleOrNonAscii(
      byte[] bytes, int offset, int length, byte first, byte second, byte third, int start) {
    return indexOfBytesOrNonAscii(bytes, offset, length, first, second, third, start, 3);
  }

  private static int indexOfBytesOrNonAscii(
      byte[] bytes,
      int offset,
      int length,
      byte first,
      byte second,
      byte third,
      int start,
      int targetCount) {
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    long repeatedFirst = (first & 0xFFL) * BYTE_ONES;
    long repeatedSecond = (second & 0xFFL) * BYTE_ONES;
    long repeatedThird = (third & 0xFFL) * BYTE_ONES;
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long firstDifference = word ^ repeatedFirst;
      long candidates = (firstDifference - BYTE_ONES) & ~firstDifference;
      if (targetCount >= 2) {
        long secondDifference = word ^ repeatedSecond;
        candidates |= (secondDifference - BYTE_ONES) & ~secondDifference;
      }
      if (targetCount == 3) {
        long thirdDifference = word ^ repeatedThird;
        candidates |= (thirdDifference - BYTE_ONES) & ~thirdDifference;
      }
      if (((candidates | word) & BYTE_HIGH_BITS) != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          byte value = bytes[offset + position + index];
          if (value < 0
              || value == first
              || (targetCount >= 2 && value == second)
              || (targetCount == 3 && value == third)) {
            return position + index;
          }
        }
      }
      position += Long.BYTES;
    }
    while (position < length) {
      byte value = bytes[offset + position];
      if (value < 0
          || value == first
          || (targetCount >= 2 && value == second)
          || (targetCount == 3 && value == third)) {
        return position;
      }
      position++;
    }
    return -1;
  }

  static int indexOfIgnoreCase(byte[] bytes, int offset, int length, String prefix, int start) {
    int prefixLen = prefix.length();
    if (prefixLen == 0) {
      return Math.min(Math.max(0, start), length);
    }
    for (int i = 0; i < prefixLen; i++) {
      if (prefix.charAt(i) > 127) {
        return -2;
      }
    }
    if (prefixLen >= 2) {
      RarityOracle.AsciiPair pair = RarityOracle.rarestAsciiPairIgnoreCase(prefix, prefixLen);
      if (pair != null) {
        return indexOfPairIgnoreCase(
            bytes,
            offset,
            length,
            prefix,
            prefixLen,
            pair.offset1(),
            pair.low1(),
            pair.high1(),
            pair.offset2(),
            pair.low2(),
            pair.high2(),
            start);
      }
    }
    int anchorOffset = RarityOracle.rarestAsciiOffset(prefix, prefixLen, true);
    char anchor = prefix.charAt(anchorOffset);
    byte low = (byte) Ascii.toLowerCase(anchor);
    byte high = (byte) Ascii.toUpperCase(anchor);
    return indexOfIgnoreCase(
        bytes, offset, length, prefix, prefixLen, anchorOffset, low, high, start);
  }

  static int indexOfPairIgnoreCase(
      byte[] bytes,
      int offset,
      int length,
      String prefix,
      int prefixLen,
      int offset1,
      byte low1,
      byte high1,
      int offset2,
      byte low2,
      byte high2,
      int start) {
    if (prefixLen == 0) {
      return Math.min(Math.max(0, start), length);
    }
    int pos = Math.max(0, start);
    if (pos <= lastMatchStart(length, prefixLen)
        && Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
      return pos;
    }
    long verificationWork = 0;
    long workLimit = WorkLimit.forRemaining(length - pos);

    int maxAnchorOffset = Math.max(offset1, offset2);
    // Both anchor word loads and the immediate full-prefix check must fit in the slice.
    int wordEnd = lastWideScanStart(length, prefixLen, maxAnchorOffset, Long.BYTES);
    long repeatedLow1 = (low1 & 0xFFL) * BYTE_ONES;
    long repeatedHigh1 = (high1 & 0xFFL) * BYTE_ONES;
    long repeatedLow2 = (low2 & 0xFFL) * BYTE_ONES;
    long repeatedHigh2 = (high2 & 0xFFL) * BYTE_ONES;
    boolean hasHigh1 = (low1 != high1);
    boolean hasHigh2 = (low2 != high2);

    while (pos <= wordEnd) {
      byte c1 = bytes[offset + pos + offset1];
      if (c1 == low1 || c1 == high1) {
        byte c2 = bytes[offset + pos + offset2];
        if (c2 == low2 || c2 == high2) {
          if (Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
            return pos;
          }
          verificationWork += prefixLen;
          if (WorkLimit.isExhausted(verificationWork, workLimit)) {
            return VectorScanProvider.UNSUPPORTED;
          }
          pos++;
          continue;
        }
      }

      long word1 = (long) LONG_VIEW.get(bytes, offset + pos + offset1);
      long lowDiff1 = word1 ^ repeatedLow1;
      long match1 = (lowDiff1 - BYTE_ONES) & ~lowDiff1;
      if (hasHigh1) {
        long highDiff1 = word1 ^ repeatedHigh1;
        match1 |= (highDiff1 - BYTE_ONES) & ~highDiff1;
      }
      long highBits1 = match1 & BYTE_HIGH_BITS;
      if (highBits1 == 0) {
        pos += Long.BYTES;
        continue;
      }

      long word2 = (long) LONG_VIEW.get(bytes, offset + pos + offset2);
      long lowDiff2 = word2 ^ repeatedLow2;
      long match2 = (lowDiff2 - BYTE_ONES) & ~lowDiff2;
      if (hasHigh2) {
        long highDiff2 = word2 ^ repeatedHigh2;
        match2 |= (highDiff2 - BYTE_ONES) & ~highDiff2;
      }

      long candidates = highBits1 & match2;
      if (candidates != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          int candidatePos = pos + index;
          if (candidatePos <= lastMatchStart(length, prefixLen)) {
            byte v1 = bytes[offset + candidatePos + offset1];
            byte v2 = bytes[offset + candidatePos + offset2];
            if ((v1 == low1 || v1 == high1) && (v2 == low2 || v2 == high2)) {
              if (Ascii.regionMatchesIgnoreCase(bytes, offset + candidatePos, prefix, prefixLen)) {
                return candidatePos;
              }
              verificationWork += prefixLen;
              if (WorkLimit.isExhausted(verificationWork, workLimit)) {
                return VectorScanProvider.UNSUPPORTED;
              }
            }
          }
        }
      }
      pos += Long.BYTES;
    }

    int limitScalar = lastMatchStart(length, prefixLen);
    for (; pos <= limitScalar; pos++) {
      byte v1 = bytes[offset + pos + offset1];
      byte v2 = bytes[offset + pos + offset2];
      if ((v1 == low1 || v1 == high1) && (v2 == low2 || v2 == high2)) {
        if (Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
          return pos;
        }
        verificationWork += prefixLen;
        if (WorkLimit.isExhausted(verificationWork, workLimit)) {
          return VectorScanProvider.UNSUPPORTED;
        }
      }
    }
    return -1;
  }

  static int indexOfIgnoreCase(
      byte[] bytes,
      int offset,
      int length,
      String prefix,
      int prefixLen,
      int anchorOffset,
      byte low,
      byte high,
      int start) {
    if (prefixLen == 0) {
      return Math.min(Math.max(0, start), length);
    }
    int pos = Math.max(0, start);
    if (pos <= lastMatchStart(length, prefixLen)
        && Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
      return pos;
    }
    long verificationWork = 0;
    long workLimit = WorkLimit.forRemaining(length - pos);

    // Preserve a full match for every lane by bounding a load at the final prefix byte.
    int wordEnd = lastLoadStart(length, prefixLen - 1, Long.BYTES);
    long repeatedLow = (low & 0xFFL) * BYTE_ONES;
    long repeatedHigh = (high & 0xFFL) * BYTE_ONES;

    while (pos <= wordEnd) {
      // Tier 0: Immediate anchor check in 1 CPU cycle
      byte currentAnchor = bytes[offset + pos + anchorOffset];
      if (currentAnchor == low || currentAnchor == high) {
        if (Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
          return pos;
        }
        verificationWork += prefixLen;
        if (WorkLimit.isExhausted(verificationWork, workLimit)) {
          return VectorScanProvider.UNSUPPORTED;
        }
        pos++;
        continue;
      }

      long word = (long) LONG_VIEW.get(bytes, offset + pos + anchorOffset);
      long lowDiff = word ^ repeatedLow;
      long highDiff = word ^ repeatedHigh;
      if (((((lowDiff - BYTE_ONES) & ~lowDiff) | ((highDiff - BYTE_ONES) & ~highDiff))
              & BYTE_HIGH_BITS)
          != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          byte value = bytes[offset + pos + anchorOffset + index];
          if (value == low || value == high) {
            int candidatePos = pos + index;
            if (WorkLimit.candidateInBounds(candidatePos, start, length, prefixLen)) {
              if (Ascii.regionMatchesIgnoreCase(bytes, offset + candidatePos, prefix, prefixLen)) {
                return candidatePos;
              }
              verificationWork += prefixLen;
              if (WorkLimit.isExhausted(verificationWork, workLimit)) {
                return VectorScanProvider.UNSUPPORTED;
              }
            }
          }
        }
      }
      pos += Long.BYTES;
    }

    int limitScalar = lastMatchStart(length, prefixLen);
    for (; pos <= limitScalar; pos++) {
      byte value = bytes[offset + pos + anchorOffset];
      if (value == low || value == high) {
        if (Ascii.regionMatchesIgnoreCase(bytes, offset + pos, prefix, prefixLen)) {
          return pos;
        }
        verificationWork += prefixLen;
        if (WorkLimit.isExhausted(verificationWork, workLimit)) {
          return VectorScanProvider.UNSUPPORTED;
        }
      }
    }
    return -1;
  }

  /** Only ASCII bytes can match either target. Skip non-ASCII blocks before the exact scan. */
  static int indexOfAsciiPairAfterNonAsciiPrefix(
      byte[] bytes, int offset, int length, byte first, byte second, int start) {
    int position = start;
    int blockSize = 4 * Long.BYTES;
    int blockEnd = lastLoadStart(length, 0, blockSize);
    while (position <= blockEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      if ((word & BYTE_HIGH_BITS) == BYTE_HIGH_BITS) {
        long secondWord = (long) LONG_VIEW.get(bytes, offset + position + Long.BYTES);
        long third = (long) LONG_VIEW.get(bytes, offset + position + 2 * Long.BYTES);
        long fourth = (long) LONG_VIEW.get(bytes, offset + position + 3 * Long.BYTES);
        if ((secondWord & third & fourth & BYTE_HIGH_BITS) == BYTE_HIGH_BITS) {
          position += blockSize;
          continue;
        }
        if ((secondWord & BYTE_HIGH_BITS) != BYTE_HIGH_BITS) {
          position += Long.BYTES;
          word = secondWord;
        } else if ((third & BYTE_HIGH_BITS) != BYTE_HIGH_BITS) {
          position += 2 * Long.BYTES;
          word = third;
        } else {
          position += 3 * Long.BYTES;
          word = fourth;
        }
      }
      long ascii = ~word & BYTE_HIGH_BITS;
      position += firstHighBitByteInWord(ascii);
      byte value = bytes[offset + position];
      if (value == first || value == second) {
        return position;
      }
      position++;
      break;
    }
    return indexOfBytePair(bytes, offset, length, first, second, position);
  }

  static int indexOfBytePair(
      byte[] bytes, int offset, int length, byte first, byte second, int start) {
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    long repeatedFirst = (first & 0xFFL) * BYTE_ONES;
    long repeatedSecond = (second & 0xFFL) * BYTE_ONES;
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long firstDifference = word ^ repeatedFirst;
      long secondDifference = word ^ repeatedSecond;
      if (((((firstDifference - BYTE_ONES) & ~firstDifference)
                  | ((secondDifference - BYTE_ONES) & ~secondDifference))
              & BYTE_HIGH_BITS)
          != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          byte value = bytes[offset + position + index];
          if (value == first || value == second) {
            return position + index;
          }
        }
      }
      position += Long.BYTES;
    }
    while (position < length) {
      byte value = bytes[offset + position];
      if (value == first || value == second) {
        return position;
      }
      position++;
    }
    return -1;
  }

  static int indexOfByteTriple(
      byte[] bytes, int offset, int length, byte first, byte second, byte third, int start) {
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    long repeatedFirst = (first & 0xFFL) * BYTE_ONES;
    long repeatedSecond = (second & 0xFFL) * BYTE_ONES;
    long repeatedThird = (third & 0xFFL) * BYTE_ONES;
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long firstDifference = word ^ repeatedFirst;
      long secondDifference = word ^ repeatedSecond;
      long thirdDifference = word ^ repeatedThird;
      if (((((firstDifference - BYTE_ONES) & ~firstDifference)
                  | ((secondDifference - BYTE_ONES) & ~secondDifference)
                  | ((thirdDifference - BYTE_ONES) & ~thirdDifference))
              & BYTE_HIGH_BITS)
          != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          byte value = bytes[offset + position + index];
          if (value == first || value == second || value == third) {
            return position + index;
          }
        }
      }
      position += Long.BYTES;
    }
    while (position < length) {
      byte value = bytes[offset + position];
      if (value == first || value == second || value == third) {
        return position;
      }
      position++;
    }
    return -1;
  }

  /**
   * Matches two values that differ in one bit with one masked comparison, then the third value.
   * Clearing exactly that differing bit admits exactly the two members, not a larger coarse set.
   */
  static int indexOfByteTripleWithPair(
      byte[] bytes,
      int offset,
      int length,
      byte first,
      byte second,
      byte third,
      int start,
      int difference) {
    long mask = (~difference & 0xFFL) * BYTE_ONES;
    long pairTarget = (first & ~difference & 0xFFL) * BYTE_ONES;
    long thirdTarget = (third & 0xFFL) * BYTE_ONES;
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long pairDifference = (word & mask) ^ pairTarget;
      long thirdDifference = word ^ thirdTarget;
      long matches =
          (((pairDifference - BYTE_ONES) & ~pairDifference)
                  | ((thirdDifference - BYTE_ONES) & ~thirdDifference))
              & BYTE_HIGH_BITS;
      if (matches != 0) {
        if (LITTLE_ENDIAN) {
          return position + (Long.numberOfTrailingZeros(matches) >>> 3);
        }
        return indexOfByteTripleScalar(
            bytes, offset, position + Long.BYTES, first, second, third, position);
      }
      position += Long.BYTES;
    }
    return indexOfByteTripleScalar(bytes, offset, length, first, second, third, position);
  }

  /** Scalar fallback for big-endian word matches and short tails. */
  private static int indexOfByteTripleScalar(
      byte[] bytes, int offset, int length, byte first, byte second, byte third, int position) {
    while (position < length) {
      byte value = bytes[offset + position];
      if (value == first || value == second || value == third) {
        return position;
      }
      position++;
    }
    return -1;
  }

  /**
   * Searches for a byte in the inclusive ASCII range {@code [low, high]}.
   *
   * <p>The word filter compares the common binary prefix of the range endpoints across eight bytes
   * at once. Every byte in the range has that prefix, so the filter cannot miss a match. It may
   * admit bytes outside the range when the endpoints do not cover their entire binary-prefix
   * bucket; the scalar candidate check provides the exact answer.
   */
  static int indexOfByteRange(byte[] bytes, int offset, int length, int low, int high, int start) {
    int differingBit = Integer.highestOneBit(low ^ high);
    int commonMask = ~((differingBit << 1) - 1) & 0xFF;
    long repeatedMask = (commonMask & 0xFFL) * BYTE_ONES;
    long repeatedPrefix = (low & commonMask) * BYTE_ONES;
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long difference = (word & repeatedMask) ^ repeatedPrefix;
      if (((difference - BYTE_ONES) & ~difference & BYTE_HIGH_BITS) != 0) {
        for (int index = 0; index < Long.BYTES; index++) {
          int value = bytes[offset + position + index] & 0xFF;
          if (value >= low && value <= high) {
            return position + index;
          }
        }
      }
      position += Long.BYTES;
    }
    while (position < length) {
      int value = bytes[offset + position] & 0xFF;
      if (value >= low && value <= high) {
        return position;
      }
      position++;
    }
    return -1;
  }

  /**
   * Searches for a multi-byte {@code literal} by locating candidate positions with a SWAR filter on
   * the literal's first and last bytes, then verifying each candidate in full.
   *
   * <p>Two words are loaded per step, one aligned with the literal's first byte and one with its
   * last byte. XOR-ing each against the corresponding broadcast byte turns matching positions into
   * zero bytes, so the standard zero-byte test identifies positions where both the first and last
   * byte agree. Requiring both bytes makes candidates far rarer than a single-byte filter would.
   *
   * <p>This examines eight positions per step with no data-dependent branching. A skip loop such as
   * Boyer-Moore-Horspool can advance further per step, but each of its steps is a serialized load,
   * table lookup, and add, which costs more than the wider branch-free step here.
   *
   * <p>The zero-byte test never misses a matching position, but it can flag a position that does
   * not match, so every candidate is verified against the whole literal rather than trusting the
   * filter for the first and last byte.
   *
   * <p>Verification is O(literal length) per candidate, so an adversarial input can drive this to
   * O(input length * literal length). A work budget bounds that: on exhaustion this returns {@code
   * -2} and the caller falls back to linear-time KMP.
   *
   * @return the index of the first match, {@code -1} if the literal is absent, or {@code -2} if the
   *     work budget was exhausted before either could be established
   */
  static int indexOfFiltered(byte[] bytes, int offset, int length, byte[] literal, int start) {
    return indexOfFiltered(
        bytes, offset, length, literal, start, WorkLimit.forRemaining(length - start));
  }

  static int indexOfFiltered(
      byte[] bytes, int offset, int length, byte[] literal, int start, long workLimit) {
    int last = literal.length - 1;
    int lastStart = lastMatchStart(length, literal.length);
    long repeatedFirst = (literal[0] & 0xFFL) * BYTE_ONES;
    long repeatedLast = (literal[last] & 0xFFL) * BYTE_ONES;
    long work = 0;
    int position = start;
    while (position <= lastStart) {
      long candidates =
          literalCandidates(bytes, offset, length, last, repeatedFirst, repeatedLast, position);
      if (candidates < 0) {
        return -1;
      }
      int wordPosition = (int) candidates;
      int mask = (int) (candidates >>> Integer.SIZE);
      int candidateCount = Integer.bitCount(mask);
      do {
        int candidate = wordPosition + Integer.numberOfTrailingZeros(mask);
        if (matchesAt(bytes, offset, literal, candidate)) {
          return candidate;
        }
        mask &= mask - 1;
      } while (mask != 0);
      // Charge verification once per candidate word. Scanned words without candidates are free
      // of budget charges because their scans are disjoint. One word can overshoot the budget.
      work = WorkLimit.addCandidateWork(work, candidateCount, literal.length);
      if (WorkLimit.isExhausted(work, workLimit)) {
        return -2;
      }
      if (lastStart - wordPosition < Long.BYTES) {
        return -1;
      }
      position = wordPosition + Long.BYTES;
    }
    return -1;
  }

  /**
   * Finds a candidate word without verification or budget bookkeeping in the scan loop. The low 32
   * bits hold its start; the high 32 bits hold an eight-bit candidate bitmap in address order.
   * Returning all candidates lets the caller resume after the word, so scans never overlap. Returns
   * {@code -1} when no candidate remains. No packed result can have its sign bit set.
   */
  private static long literalCandidates(
      byte[] bytes,
      int offset,
      int length,
      int last,
      long repeatedFirst,
      long repeatedLast,
      int start) {
    int wordEnd = lastLoadStart(length, last, Long.BYTES);
    int position = start;
    while (position <= wordEnd) {
      long firstDifference = (long) LONG_VIEW.get(bytes, offset + position) ^ repeatedFirst;
      long lastDifference = (long) LONG_VIEW.get(bytes, offset + position + last) ^ repeatedLast;
      long difference = firstDifference | lastDifference;
      long candidates = (difference - BYTE_ONES) & ~difference & BYTE_HIGH_BITS;
      if (candidates != 0) {
        // Borrow propagation can set extra bits, but never hides a real candidate. The caller
        // verifies the entire literal, including its endpoint bytes.
        if (!LITTLE_ENDIAN) {
          candidates = Long.reverseBytes(candidates);
        }
        return (Long.compress(candidates, BYTE_HIGH_BITS) << Integer.SIZE) | position;
      }
      position += Long.BYTES;
    }
    return literalCandidateTail(bytes, offset, length, last, repeatedFirst, repeatedLast, position);
  }

  private static long literalCandidateTail(
      byte[] bytes,
      int offset,
      int length,
      int last,
      long repeatedFirst,
      long repeatedLast,
      int position) {
    // All lanes of a broadcast hold the same byte, independent of native byte order.
    byte firstByte = (byte) repeatedFirst;
    byte lastByte = (byte) repeatedLast;
    int count = length - last - position;
    long mask = 0;
    for (int index = 0; index < count; index++) {
      if (bytes[offset + position + index] == firstByte
          && bytes[offset + position + index + last] == lastByte) {
        mask |= 1L << index;
      }
    }
    return mask == 0 ? -1 : (mask << Integer.SIZE) | position;
  }

  static boolean matchesAt(byte[] bytes, int offset, byte[] literal, int position) {
    for (int index = 0; index < literal.length; index++) {
      if (bytes[offset + position + index] != literal[index]) {
        return false;
      }
    }
    return true;
  }

  static long exactAsciiRangeMask(long word, int low, int high) {
    long values = word & ~BYTE_HIGH_BITS;
    long ascii = ~word & BYTE_HIGH_BITS;
    return Swar.exactAsciiRangeMask(values, ascii, low * BYTE_ONES, high * BYTE_ONES);
  }

  static int indexOfMultipleByteRanges(
      byte[] bytes, int offset, int length, int[] ranges, long bitmap0, long bitmap1, int start) {
    return switch (ranges.length) {
      case 4 -> indexOfTwoByteRanges(bytes, offset, length, ranges, bitmap0, bitmap1, start);
      case 6 -> indexOfThreeByteRanges(bytes, offset, length, ranges, bitmap0, bitmap1, start);
      case 8 -> indexOfFourByteRanges(bytes, offset, length, ranges, bitmap0, bitmap1, start);
      default -> throw new AssertionError("unexpected range count");
    };
  }

  private static int indexOfTwoByteRanges(
      byte[] bytes, int offset, int length, int[] ranges, long bitmap0, long bitmap1, int start) {
    long low0 = ranges[0] * BYTE_ONES;
    long high0 = ranges[1] * BYTE_ONES;
    long low1 = ranges[2] * BYTE_ONES;
    long high1 = ranges[3] * BYTE_ONES;
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long values = word & ~BYTE_HIGH_BITS;
      long ascii = ~word & BYTE_HIGH_BITS;
      long matches = Swar.exactAsciiRangeMask(values, ascii, low0, high0);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low1, high1);
      if (matches != 0) {
        return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, position + Long.BYTES);
      }
      position += Long.BYTES;
    }
    return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, length);
  }

  private static int indexOfThreeByteRanges(
      byte[] bytes, int offset, int length, int[] ranges, long bitmap0, long bitmap1, int start) {
    long low0 = ranges[0] * BYTE_ONES;
    long high0 = ranges[1] * BYTE_ONES;
    long low1 = ranges[2] * BYTE_ONES;
    long high1 = ranges[3] * BYTE_ONES;
    long low2 = ranges[4] * BYTE_ONES;
    long high2 = ranges[5] * BYTE_ONES;
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long values = word & ~BYTE_HIGH_BITS;
      long ascii = ~word & BYTE_HIGH_BITS;
      long matches = Swar.exactAsciiRangeMask(values, ascii, low0, high0);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low1, high1);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low2, high2);
      if (matches != 0) {
        return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, position + Long.BYTES);
      }
      position += Long.BYTES;
    }
    return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, length);
  }

  private static int indexOfFourByteRanges(
      byte[] bytes, int offset, int length, int[] ranges, long bitmap0, long bitmap1, int start) {
    long low0 = ranges[0] * BYTE_ONES;
    long high0 = ranges[1] * BYTE_ONES;
    long low1 = ranges[2] * BYTE_ONES;
    long high1 = ranges[3] * BYTE_ONES;
    long low2 = ranges[4] * BYTE_ONES;
    long high2 = ranges[5] * BYTE_ONES;
    long low3 = ranges[6] * BYTE_ONES;
    long high3 = ranges[7] * BYTE_ONES;
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long values = word & ~BYTE_HIGH_BITS;
      long ascii = ~word & BYTE_HIGH_BITS;
      long matches = Swar.exactAsciiRangeMask(values, ascii, low0, high0);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low1, high1);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low2, high2);
      matches |= Swar.exactAsciiRangeMask(values, ascii, low3, high3);
      if (matches != 0) {
        return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, position + Long.BYTES);
      }
      position += Long.BYTES;
    }
    return scalarRangeCheck(bytes, offset, bitmap0, bitmap1, position, length);
  }

  static int indexOfAsciiClass(byte[] bytes, int offset, int length, int[] ranges, int start) {
    if (!Swar.supportsAsciiRanges(ranges, 2)) {
      return VectorScanProvider.UNSUPPORTED;
    }
    int numRanges = ranges.length / 2;

    int pos = Math.max(0, start);
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);

    long low0 = (ranges[0] & 0xFFL) * BYTE_ONES;
    long high0 = (ranges[1] & 0xFFL) * BYTE_ONES;
    long low1 = numRanges > 1 ? (ranges[2] & 0xFFL) * BYTE_ONES : 0;
    long high1 = numRanges > 1 ? (ranges[3] & 0xFFL) * BYTE_ONES : 0;

    if (numRanges == 1) {
      while (pos <= wordEnd) {
        long word = (long) LONG_VIEW.get(bytes, offset + pos);
        long values = word & ~BYTE_HIGH_BITS;
        long ascii = ~word & BYTE_HIGH_BITS;
        long matches = Swar.exactAsciiRangeMask(values, ascii, low0, high0);

        if (matches != 0) {
          int limit = pos + Long.BYTES;
          for (int i = pos; i < limit; i++) {
            int b = bytes[offset + i] & 0xFF;
            if (b >= ranges[0] && b <= ranges[1]) {
              return i;
            }
          }
        }
        pos += Long.BYTES;
      }
    } else {
      while (pos <= wordEnd) {
        long word = (long) LONG_VIEW.get(bytes, offset + pos);
        long values = word & ~BYTE_HIGH_BITS;
        long ascii = ~word & BYTE_HIGH_BITS;
        long matches =
            Swar.exactAsciiRangeMask(values, ascii, low0, high0)
                | Swar.exactAsciiRangeMask(values, ascii, low1, high1);

        if (matches != 0) {
          int limit = pos + Long.BYTES;
          for (int i = pos; i < limit; i++) {
            int b = bytes[offset + i] & 0xFF;
            if ((b >= ranges[0] && b <= ranges[1]) || (b >= ranges[2] && b <= ranges[3])) {
              return i;
            }
          }
        }
        pos += Long.BYTES;
      }
    }

    for (; pos < length; pos++) {
      int b = bytes[offset + pos] & 0xFF;
      for (int r = 0; r < numRanges; r++) {
        if (b >= ranges[r * 2] && b <= ranges[r * 2 + 1]) {
          return pos;
        }
      }
    }
    return -1;
  }

  private static int scalarRangeCheck(
      byte[] bytes, int offset, long bitmap0, long bitmap1, int position, int limit) {
    for (; position < limit; position++) {
      int value = bytes[offset + position] & 0xFF;
      if ((value < Long.SIZE && (bitmap0 & (1L << value)) != 0)
          || (value >= Long.SIZE && value < 128 && (bitmap1 & (1L << (value - Long.SIZE))) != 0)) {
        return position;
      }
    }
    return -1;
  }

  /**
   * Skips leading non-ASCII blocks. The caller must leave at least 128 bytes in the range. Skipped
   * bytes cannot belong to an ASCII class; resuming exact scanning at the returned position
   * overlaps at most 32 bytes.
   */
  static int skipNonAsciiBlocks(byte[] bytes, int offset, int length, int start) {
    int position = start;
    int prologueEnd = start + 2 * Long.BYTES;
    while (position < prologueEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      if ((word & BYTE_HIGH_BITS) != BYTE_HIGH_BITS) {
        return position;
      }
      position += Long.BYTES;
    }
    int blockEnd = lastLoadStart(length, 0, 4 * Long.BYTES);
    while (position <= blockEnd) {
      long highBits = (long) LONG_VIEW.get(bytes, offset + position);
      highBits &= (long) LONG_VIEW.get(bytes, offset + position + Long.BYTES);
      highBits &= (long) LONG_VIEW.get(bytes, offset + position + 2 * Long.BYTES);
      highBits &= (long) LONG_VIEW.get(bytes, offset + position + 3 * Long.BYTES);
      if ((highBits & BYTE_HIGH_BITS) != BYTE_HIGH_BITS) {
        break;
      }
      position += 4 * Long.BYTES;
    }
    return position;
  }

  /**
   * Finds the first ASCII byte, or returns {@code length} if the range contains none. The caller
   * must leave at least {@link #NON_ASCII_SKIP_MIN_LENGTH} bytes in the range.
   */
  static int firstAsciiAfterNonAsciiPrefix(byte[] bytes, int offset, int length, int start) {
    int position = start;
    int blockSize = 4 * Long.BYTES;
    // Probe one word at a time until there is a full block of non-ASCII bytes.
    // An escape in this prefix can then be handled without loading the rest of the block.
    int prefixEnd = start + blockSize;
    while (position < prefixEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long ascii = ~word & BYTE_HIGH_BITS;
      if (ascii != 0) {
        return position + firstHighBitByteInWord(ascii);
      }
      position += Long.BYTES;
    }
    if (length - position >= NON_ASCII_SKIP_MIN_LENGTH) {
      position = skipNonAsciiBlocks(bytes, offset, length, position);
    }
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    while (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long ascii = ~word & BYTE_HIGH_BITS;
      if (ascii != 0) {
        return position + firstHighBitByteInWord(ascii);
      }
      position += Long.BYTES;
    }
    while (position < length && bytes[offset + position] < 0) {
      position++;
    }
    return position;
  }

  /**
   * Finds the first non-ASCII byte (high bit set) in {@code [start, length)}, or returns {@code
   * length} if every byte in the range is ASCII.
   */
  static int firstNonAscii(byte[] bytes, int offset, int length, int start) {
    int position = start;
    int wordEnd = lastLoadStart(length, 0, Long.BYTES);
    if (position <= wordEnd) {
      long word = (long) LONG_VIEW.get(bytes, offset + position);
      long nonAscii = word & BYTE_HIGH_BITS;
      if (nonAscii != 0) {
        return position + firstHighBitByteInWord(nonAscii);
      }
      // Advance to an 8-byte boundary within the already-checked word so subsequent loads stay
      // aligned and avoid straddling cache lines.
      position += Long.BYTES - ((offset + position) & (Long.BYTES - 1));
      while (position <= wordEnd
          && ((long) LONG_VIEW.get(bytes, offset + position) & BYTE_HIGH_BITS) == 0) {
        position += Long.BYTES;
      }
    }
    while (position < length && bytes[offset + position] >= 0) {
      position++;
    }
    return position;
  }

  private static int firstHighBitByteInWord(long highBits) {
    return (LITTLE_ENDIAN
            ? Long.numberOfTrailingZeros(highBits)
            : Long.numberOfLeadingZeros(highBits))
        >>> 3;
  }
}

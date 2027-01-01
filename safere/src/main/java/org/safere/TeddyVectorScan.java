// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static jdk.incubator.vector.VectorOperators.LSHR;
import static jdk.incubator.vector.VectorOperators.NE;

import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorSpecies;

/** Stateless SIMD Teddy multi-keyword vector-shuffle scanning kernels using the Vector API. */
final class TeddyVectorScan {
  private static final VectorSpecies<Byte> SPECIES = ByteVector.SPECIES_PREFERRED;
  private static final int NIBBLE_TABLE_SIZE = 16;

  /** Strike budget mirrored in a {@code static final} slot so C2 sees a compile-time constant. */
  private static final int STRIKE_BUDGET = AcceleratorPolicy.VECTOR_MULTI_LITERAL.strikeBudget();

  /** Minimum candidate stride (in bytes) below which a false positive charges a strike. */
  private static final int MIN_DENSITY_STRIDE =
      AcceleratorPolicy.VECTOR_MULTI_LITERAL.minDensityStride();

  /**
   * Charge per dense false positive, conceding after four dense strikes while sparse ones repay.
   */
  private static final int STRIKE_CHARGE = 4;

  /**
   * Returns whether the preferred byte vector width can evaluate Teddy's 16-entry nibble shuffle
   * and pack the resulting lane mask into a {@code long}.
   */
  static boolean isSupported() {
    int vectorLen = SPECIES.length();
    return vectorLen >= NIBBLE_TABLE_SIZE && vectorLen <= Long.SIZE;
  }

  static int indexOfTeddyUtf8(byte[] bytes, int offset, int length, TeddyModel model, int start) {
    if (!isSupported()) {
      return VectorScanProvider.UNSUPPORTED;
    }
    int minLen = model.minLength();
    int startPos = Math.max(0, start);
    if (length - startPos < minLen) {
      return -1;
    }
    int pos = startPos;
    int vectorLen = SPECIES.length();
    int off0 = model.off0();
    int off1 = model.off1();
    int off2 = model.off2();
    int limit = length - vectorLen - model.maxOff();

    ByteVector lutLo0 = ByteVector.fromArray(SPECIES, model.lutLo(), 0);
    ByteVector lutHi0 = ByteVector.fromArray(SPECIES, model.lutHi(), 0);
    // Keep guarded vector operands non-null. On affected JDK 25 and 26 releases, C2 can
    // schedule a vector payload load before its guard and dereference a null vector box.
    // See JDK-8387012 and https://github.com/safere/safere/issues/1170.
    ByteVector disabledLut = ByteVector.zero(SPECIES);
    boolean is2Byte = model.is2Byte();
    ByteVector lutLo1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutLo1(), 0) : disabledLut;
    ByteVector lutHi1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutHi1(), 0) : disabledLut;
    boolean is3Byte = model.is3Byte();
    ByteVector lutLo2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutLo2(), 0) : disabledLut;
    ByteVector lutHi2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutHi2(), 0) : disabledLut;

    for (; pos <= limit; pos += vectorLen) {
      // Stage 1: 2-byte primary SIMD filter (discards ~85-99% of non-matching blocks)
      ByteVector input0 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off0);
      ByteVector lo0 = input0.and((byte) 0x0F);
      ByteVector hi0 = input0.lanewise(LSHR, 4).and((byte) 0x0F);
      ByteVector match0 = lo0.selectFrom(lutLo0).and(hi0.selectFrom(lutHi0));

      if (is2Byte) {
        ByteVector input1 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off1);
        ByteVector lo1 = input1.and((byte) 0x0F);
        ByteVector hi1 = input1.lanewise(LSHR, 4).and((byte) 0x0F);
        ByteVector match1 = lo1.selectFrom(lutLo1).and(hi1.selectFrom(lutHi1));
        match0 = match0.and(match1);
      }

      VectorMask<Byte> matchMask = match0.compare(NE, (byte) 0);
      if (matchMask.anyTrue()) {
        // Stage 2: 3-byte confirmation filter (evaluated only on candidate blocks)
        if (is3Byte) {
          ByteVector input2 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off2);
          ByteVector lo2 = input2.and((byte) 0x0F);
          ByteVector hi2 = input2.lanewise(LSHR, 4).and((byte) 0x0F);
          ByteVector match2 = lo2.selectFrom(lutLo2).and(hi2.selectFrom(lutHi2));
          match0 = match0.and(match2);
          matchMask = match0.compare(NE, (byte) 0);
        }

        if (matchMask.anyTrue()) {
          // Stage 3: Verify the earliest active lane. On a match, return immediately; on the
          // first false positive, hand off to the strike-budgeted loop so the hot SIMD loop
          // avoids live strike-budget and work-limit state.
          long activeLanes = matchMask.toLong();
          int bit = Long.numberOfTrailingZeros(activeLanes);
          int candidatePos = pos + bit;
          byte bucketMask = match0.lane(bit);
          long work = verifyCandidate(bytes, offset, length, model, candidatePos, bucketMask);
          if (work < 0) {
            return candidatePos;
          }
          return indexOfTeddyUtf8WithBackoff(
              bytes, offset, length, model, startPos, candidatePos, work);
        }
      }
    }

    return indexOfTeddyScalarTail(
        bytes,
        offset,
        length,
        model,
        pos,
        length - minLen,
        0,
        WorkLimit.forRemaining(length - startPos));
  }

  private static int indexOfTeddyUtf8WithBackoff(
      byte[] bytes,
      int offset,
      int length,
      TeddyModel model,
      int initialStart,
      int firstFalsePos,
      long initialWork) {
    int minLen = model.minLength();
    int scalarLimit = length - minLen;
    int pos = firstFalsePos + 1;
    if (pos > scalarLimit) {
      return -1;
    }
    long workLimit = WorkLimit.forRemaining(length - initialStart);
    long verificationWork = initialWork;
    if (WorkLimit.isExhausted(verificationWork, workLimit)) {
      return encodeBoundaryFallback(bytes, offset, length, scalarLimit, pos);
    }

    int strikes = firstFalsePos - initialStart < MIN_DENSITY_STRIDE ? STRIKE_CHARGE : 0;
    int lastCandidate = firstFalsePos;
    int vectorLen = SPECIES.length();
    int off0 = model.off0();
    int off1 = model.off1();
    int off2 = model.off2();
    int limit = length - vectorLen - model.maxOff();

    ByteVector lutLo0 = ByteVector.fromArray(SPECIES, model.lutLo(), 0);
    ByteVector lutHi0 = ByteVector.fromArray(SPECIES, model.lutHi(), 0);
    ByteVector disabledLut = ByteVector.zero(SPECIES);
    boolean is2Byte = model.is2Byte();
    ByteVector lutLo1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutLo1(), 0) : disabledLut;
    ByteVector lutHi1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutHi1(), 0) : disabledLut;
    boolean is3Byte = model.is3Byte();
    ByteVector lutLo2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutLo2(), 0) : disabledLut;
    ByteVector lutHi2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutHi2(), 0) : disabledLut;

    int mode = model.mode();
    int[][] bucketLiterals = model.bucketLiterals();
    byte[][] utf8Literals = model.utf8Literals();
    int[][][] foldCodePoints = model.foldCodePoints();

    for (; pos <= limit; pos += vectorLen) {
      ByteVector input0 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off0);
      ByteVector lo0 = input0.and((byte) 0x0F);
      ByteVector hi0 = input0.lanewise(LSHR, 4).and((byte) 0x0F);
      ByteVector match0 = lo0.selectFrom(lutLo0).and(hi0.selectFrom(lutHi0));

      if (is2Byte) {
        ByteVector input1 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off1);
        ByteVector lo1 = input1.and((byte) 0x0F);
        ByteVector hi1 = input1.lanewise(LSHR, 4).and((byte) 0x0F);
        ByteVector match1 = lo1.selectFrom(lutLo1).and(hi1.selectFrom(lutHi1));
        match0 = match0.and(match1);
      }

      VectorMask<Byte> matchMask = match0.compare(NE, (byte) 0);
      if (matchMask.anyTrue()) {
        if (is3Byte) {
          ByteVector input2 = ByteVector.fromArray(SPECIES, bytes, offset + pos + off2);
          ByteVector lo2 = input2.and((byte) 0x0F);
          ByteVector hi2 = input2.lanewise(LSHR, 4).and((byte) 0x0F);
          ByteVector match2 = lo2.selectFrom(lutLo2).and(hi2.selectFrom(lutHi2));
          match0 = match0.and(match2);
          matchMask = match0.compare(NE, (byte) 0);
        }

        if (matchMask.anyTrue()) {
          long activeLanes = matchMask.toLong();
          while (activeLanes != 0) {
            int bit = Long.numberOfTrailingZeros(activeLanes);
            int candidatePos = pos + bit;
            byte bucketMask = match0.lane(bit);
            // The strike budget below already limits dense candidates.
            boolean dense = candidatePos - lastCandidate < MIN_DENSITY_STRIDE;

            // Valid UTF-8 literals never start on a continuation byte (10xxxxxx).
            if ((bytes[offset + candidatePos] & 0xC0) != 0x80) {
              int mask = bucketMask & 0xFF;
              while (mask != 0) {
                int b = Integer.numberOfTrailingZeros(mask);
                mask &= mask - 1;
                for (int litIdx : bucketLiterals[b]) {
                  int work =
                      verifySingleLiteral(
                          bytes,
                          offset,
                          length,
                          candidatePos,
                          mode,
                          utf8Literals,
                          foldCodePoints,
                          litIdx);
                  if (work < 0) {
                    return candidatePos;
                  }
                  if (work > 0) {
                    verificationWork += work;
                    if (dense
                        ? WorkLimit.isExhausted(verificationWork, workLimit)
                        : WorkLimit.outgrowsProgress(
                            verificationWork, candidatePos - initialStart)) {
                      // Other literals at candidatePos may not have been checked yet.
                      return VectorScanProvider.encodeFallback(candidatePos);
                    }
                  }
                }
              }
            }

            lastCandidate = candidatePos;
            if (dense) {
              if ((strikes += STRIKE_CHARGE) >= STRIKE_BUDGET) {
                return encodeBoundaryFallback(bytes, offset, length, scalarLimit, candidatePos + 1);
              }
            } else if (strikes > 0) {
              strikes--;
            }
            activeLanes &= activeLanes - 1;
          }
        }
      }
    }

    return indexOfTeddyScalarTail(
        bytes, offset, length, model, pos, scalarLimit, verificationWork, workLimit);
  }

  /**
   * Verifies all literals in {@code bucketMask} at {@code candidatePos}. Returns {@code -1} on a
   * match, or the non-negative verification work performed on a miss.
   */
  private static long verifyCandidate(
      byte[] bytes, int offset, int length, TeddyModel model, int candidatePos, byte bucketMask) {
    if ((bytes[offset + candidatePos] & 0xC0) == 0x80) {
      return 0;
    }
    int mode = model.mode();
    int[][] bucketLiterals = model.bucketLiterals();
    byte[][] utf8Literals = model.utf8Literals();
    int[][][] foldCodePoints = model.foldCodePoints();
    long candidateWork = 0;
    int mask = bucketMask & 0xFF;
    while (mask != 0) {
      int b = Integer.numberOfTrailingZeros(mask);
      mask &= mask - 1;
      for (int litIdx : bucketLiterals[b]) {
        int work =
            verifySingleLiteral(
                bytes, offset, length, candidatePos, mode, utf8Literals, foldCodePoints, litIdx);
        if (work < 0) {
          return -1;
        }
        candidateWork += work;
      }
    }
    return candidateWork;
  }

  /**
   * Verifies one literal at {@code candidatePos}. Returns {@code -1} on a match, {@code 0} if the
   * literal cannot fit, or the positive verification work charged on a miss.
   */
  private static int verifySingleLiteral(
      byte[] bytes,
      int offset,
      int length,
      int candidatePos,
      int mode,
      byte[][] utf8Literals,
      int[][][] foldCodePoints,
      int litIdx) {
    if (mode == TeddyModel.MODE_EXACT) {
      byte[] lit = utf8Literals[litIdx];
      if (!WorkLimit.candidateInBounds(candidatePos, 0, length, lit.length)) {
        return 0;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(lit.length);
      }
      if (bytes[offset + candidatePos] == lit[0]
          && ByteSwarScan.matchesAt(bytes, offset, lit, candidatePos)) {
        return -1;
      }
      return lit.length;
    }
    if (mode == TeddyModel.MODE_ASCII_IGNORE_CASE) {
      byte[] lit = utf8Literals[litIdx];
      if (!WorkLimit.candidateInBounds(candidatePos, 0, length, lit.length)) {
        return 0;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(lit.length);
      }
      if (TeddyModel.matchesAsciiIgnoreCaseAt(bytes, offset + candidatePos, lit)) {
        return -1;
      }
      return lit.length;
    }
    int[][] litFolds = foldCodePoints[litIdx];
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record(litFolds.length);
    }
    if (TeddyModel.matchesUnicodeIgnoreCaseUtf8(bytes, offset, length, candidatePos, litFolds)) {
      return -1;
    }
    return litFolds.length;
  }

  private static int encodeBoundaryFallback(
      byte[] bytes, int offset, int length, int scalarLimit, int resumePos) {
    // Advance past UTF-8 continuation bytes so the returned resume position always lies on a
    // code-point boundary. Valid UTF-8 literals never start on a continuation byte.
    while (resumePos < length && (bytes[offset + resumePos] & 0xC0) == 0x80) {
      resumePos++;
    }
    return resumePos > scalarLimit ? -1 : VectorScanProvider.encodeFallback(resumePos);
  }

  private static int indexOfTeddyScalarTail(
      byte[] bytes,
      int offset,
      int length,
      TeddyModel model,
      int pos,
      int scalarLimit,
      long verificationWork,
      long workLimit) {
    int mode = model.mode();
    byte[][] utf8Literals = model.utf8Literals();
    int[][][] foldCodePoints = model.foldCodePoints();
    int numLiterals = model.literals().length;

    if (mode == TeddyModel.MODE_EXACT) {
      for (; pos <= scalarLimit; pos++) {
        byte first = bytes[offset + pos];
        for (int i = 0; i < numLiterals; i++) {
          byte[] lit = utf8Literals[i];
          if (first == lit[0] && WorkLimit.candidateInBounds(pos, 0, length, lit.length)) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record(lit.length);
            }
            if (ByteSwarScan.matchesAt(bytes, offset, lit, pos)) {
              return pos;
            }
            verificationWork += lit.length;
            if (WorkLimit.isExhausted(verificationWork, workLimit)) {
              return VectorScanProvider.encodeFallback(pos);
            }
          }
        }
      }
      return -1;
    }

    if (mode == TeddyModel.MODE_ASCII_IGNORE_CASE) {
      for (; pos <= scalarLimit; pos++) {
        byte first = bytes[offset + pos];
        byte firstLower = (first >= 'A' && first <= 'Z') ? (byte) (first | 0x20) : first;
        for (int i = 0; i < numLiterals; i++) {
          byte[] lit = utf8Literals[i];
          if (firstLower == lit[0] && WorkLimit.candidateInBounds(pos, 0, length, lit.length)) {
            if (WorkCounterConfig.ENABLED) {
              WorkCounter.record(lit.length);
            }
            if (TeddyModel.matchesAsciiIgnoreCaseAt(bytes, offset + pos, lit)) {
              return pos;
            }
            verificationWork += lit.length;
            if (WorkLimit.isExhausted(verificationWork, workLimit)) {
              return VectorScanProvider.encodeFallback(pos);
            }
          }
        }
      }
      return -1;
    }

    for (; pos <= scalarLimit; pos++) {
      if ((bytes[offset + pos] & 0xC0) == 0x80) {
        continue;
      }
      for (int i = 0; i < numLiterals; i++) {
        int[][] litFolds = foldCodePoints[i];
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(litFolds.length);
        }
        if (TeddyModel.matchesUnicodeIgnoreCaseUtf8(bytes, offset, length, pos, litFolds)) {
          return pos;
        }
        verificationWork += litFolds.length;
        if (WorkLimit.isExhausted(verificationWork, workLimit)) {
          return VectorScanProvider.encodeFallback(pos);
        }
      }
    }
    return -1;
  }

  private TeddyVectorScan() {}
}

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
    int pos = startPos;
    int vectorLen = SPECIES.length();
    int limit = length - vectorLen;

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

    String[] literals = model.literals();
    int[] buckets = model.literalBuckets();

    for (; pos <= limit; pos += vectorLen) {
      // Stage 1: 2-byte primary SIMD filter (discards ~85% of non-matching blocks)
      ByteVector input0 = ByteVector.fromArray(SPECIES, bytes, offset + pos);
      ByteVector lo0 = input0.and((byte) 0x0F);
      ByteVector hi0 = input0.lanewise(LSHR, 4).and((byte) 0x0F);
      ByteVector match0 = lo0.selectFrom(lutLo0).and(hi0.selectFrom(lutHi0));

      if (is2Byte && pos + 1 <= limit) {
        ByteVector input1 = ByteVector.fromArray(SPECIES, bytes, offset + pos + 1);
        ByteVector lo1 = input1.and((byte) 0x0F);
        ByteVector hi1 = input1.lanewise(LSHR, 4).and((byte) 0x0F);
        ByteVector match1 = lo1.selectFrom(lutLo1).and(hi1.selectFrom(lutHi1));
        match0 = match0.and(match1);
      }

      VectorMask<Byte> matchMask = match0.compare(NE, (byte) 0);
      if (matchMask.anyTrue()) {
        // Stage 2: 3-byte confirmation filter (evaluated only on ~15% candidate blocks)
        if (is3Byte && pos + 2 <= limit) {
          ByteVector input2 = ByteVector.fromArray(SPECIES, bytes, offset + pos + 2);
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
          long candidateWork = 0;

          for (int litIdx = 0; litIdx < literals.length; litIdx++) {
            int b = buckets[litIdx];
            if ((bucketMask & (1 << b)) != 0) {
              String lit = literals[litIdx];
              if (WorkLimit.candidateInBounds(candidatePos, 0, length, lit.length())) {
                if (WorkCounterConfig.ENABLED) {
                  WorkCounter.record(lit.length());
                }
                if (Ascii.regionMatches(bytes, offset + candidatePos, lit, lit.length())) {
                  return candidatePos;
                }
                candidateWork += lit.length();
              }
            }
          }
          return indexOfTeddyUtf8WithBackoff(
              bytes, offset, length, model, startPos, candidatePos, candidateWork);
        }
      }
    }

    return indexOfTeddyScalarTail(
        bytes,
        offset,
        length,
        literals,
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
      return VectorScanProvider.encodeFallback(pos);
    }

    int strikes = firstFalsePos - initialStart < MIN_DENSITY_STRIDE ? STRIKE_CHARGE : 0;
    int lastCandidate = firstFalsePos;
    int vectorLen = SPECIES.length();
    int limit = length - vectorLen;

    ByteVector lutLo0 = ByteVector.fromArray(SPECIES, model.lutLo(), 0);
    ByteVector lutHi0 = ByteVector.fromArray(SPECIES, model.lutHi(), 0);
    ByteVector disabledLut = ByteVector.zero(SPECIES);
    boolean is2Byte = model.is2Byte();
    ByteVector lutLo1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutLo1(), 0) : disabledLut;
    ByteVector lutHi1 = is2Byte ? ByteVector.fromArray(SPECIES, model.lutHi1(), 0) : disabledLut;
    boolean is3Byte = model.is3Byte();
    ByteVector lutLo2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutLo2(), 0) : disabledLut;
    ByteVector lutHi2 = is3Byte ? ByteVector.fromArray(SPECIES, model.lutHi2(), 0) : disabledLut;

    String[] literals = model.literals();
    int[] buckets = model.literalBuckets();

    for (; pos <= limit; pos += vectorLen) {
      ByteVector input0 = ByteVector.fromArray(SPECIES, bytes, offset + pos);
      ByteVector lo0 = input0.and((byte) 0x0F);
      ByteVector hi0 = input0.lanewise(LSHR, 4).and((byte) 0x0F);
      ByteVector match0 = lo0.selectFrom(lutLo0).and(hi0.selectFrom(lutHi0));

      if (is2Byte && pos + 1 <= limit) {
        ByteVector input1 = ByteVector.fromArray(SPECIES, bytes, offset + pos + 1);
        ByteVector lo1 = input1.and((byte) 0x0F);
        ByteVector hi1 = input1.lanewise(LSHR, 4).and((byte) 0x0F);
        ByteVector match1 = lo1.selectFrom(lutLo1).and(hi1.selectFrom(lutHi1));
        match0 = match0.and(match1);
      }

      VectorMask<Byte> matchMask = match0.compare(NE, (byte) 0);
      if (matchMask.anyTrue()) {
        if (is3Byte && pos + 2 <= limit) {
          ByteVector input2 = ByteVector.fromArray(SPECIES, bytes, offset + pos + 2);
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

            for (int litIdx = 0; litIdx < literals.length; litIdx++) {
              int b = buckets[litIdx];
              if ((bucketMask & (1 << b)) != 0) {
                String lit = literals[litIdx];
                if (WorkLimit.candidateInBounds(candidatePos, 0, length, lit.length())) {
                  if (WorkCounterConfig.ENABLED) {
                    WorkCounter.record(lit.length());
                  }
                  if (Ascii.regionMatches(bytes, offset + candidatePos, lit, lit.length())) {
                    return candidatePos;
                  }
                  verificationWork += lit.length();
                  if (WorkLimit.isExhausted(verificationWork, workLimit)) {
                    // Other literals at candidatePos may not have been checked yet.
                    return VectorScanProvider.encodeFallback(candidatePos);
                  }
                }
              }
            }
            int stride = candidatePos - lastCandidate;
            lastCandidate = candidatePos;
            if (stride < MIN_DENSITY_STRIDE) {
              if ((strikes += STRIKE_CHARGE) >= STRIKE_BUDGET) {
                int resumePos = candidatePos + 1;
                return resumePos > scalarLimit ? -1 : VectorScanProvider.encodeFallback(resumePos);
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
        bytes, offset, length, literals, pos, scalarLimit, verificationWork, workLimit);
  }

  private static int indexOfTeddyScalarTail(
      byte[] bytes,
      int offset,
      int length,
      String[] literals,
      int pos,
      int scalarLimit,
      long verificationWork,
      long workLimit) {
    for (; pos <= scalarLimit; pos++) {
      byte first = bytes[offset + pos];
      for (String lit : literals) {
        if (first == (byte) lit.charAt(0)
            && WorkLimit.candidateInBounds(pos, 0, length, lit.length())) {
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record(lit.length());
          }
          if (Ascii.regionMatches(bytes, offset + pos, lit, lit.length())) {
            return pos;
          }
          verificationWork += lit.length();
          if (WorkLimit.isExhausted(verificationWork, workLimit)) {
            return VectorScanProvider.encodeFallback(pos);
          }
        }
      }
    }
    return -1;
  }

  private TeddyVectorScan() {}
}

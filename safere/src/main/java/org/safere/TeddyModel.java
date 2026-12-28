// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Immutable precomputed lookup tables and metadata for Teddy SIMD vector-shuffle multi-literal
 * acceleration.
 *
 * <p>Teddy compresses up to 32 literal search patterns into parallel 16-byte nibble lookup tables,
 * enabling simultaneous multi-keyword matching in 3 SIMD instructions (2 {@code rearrange} + 1
 * {@code and}) on {@code ByteVector}.
 *
 * <p>Supports three matching modes on UTF-8 byte streams:
 *
 * <ul>
 *   <li>{@link #MODE_EXACT}: exact byte matching for ASCII and non-ASCII UTF-8 literals (such as
 *       Cyrillic, Greek, and CJK), selecting distinctive byte offsets so dense UTF-8 lead bytes do
 *       not defeat Stage 1/2 filtering.
 *   <li>{@link #MODE_ASCII_IGNORE_CASE}: ASCII case-insensitive matching with zero extra SIMD
 *       operations by populating both upper- and lower-case high-nibble slots in {@code lutHi}.
 *   <li>{@link #MODE_UNICODE_IGNORE_CASE}: Unicode case-insensitive matching ({@code (?iu)}),
 *       supporting both uniform-width UTF-8 folds (such as Cyrillic) and variable-width folds (such
 *       as {@code s/S/ſ}, {@code k/K/K}, {@code I/i/İ/ı}) by isolating non-ASCII fold prefixes in a
 *       dedicated bucket that never fires on ASCII text.
 * </ul>
 */
final class TeddyModel implements Serializable {
  private static final long serialVersionUID = 2L;

  static final int MODE_EXACT = 0;
  static final int MODE_ASCII_IGNORE_CASE = 1;
  static final int MODE_UNICODE_IGNORE_CASE = 2;

  private static final int MAX_BUCKETS = 8;
  private static final int NIBBLE_TABLE_SIZE = 16;
  private static final int MAX_OFFSET_SCAN = 12;
  private static final int MAX_UNICODE_PREFIXES_PER_LITERAL = 32;

  private final int mode;
  private final byte[] lutLo;
  private final byte[] lutHi;
  private final byte[] lutLo1;
  private final byte[] lutHi1;
  private final byte[] lutLo2;
  private final byte[] lutHi2;
  private final int off0;
  private final int off1;
  private final int off2;
  private final int maxOff;
  private final String[] literals;
  private final byte[][] utf8Literals;
  private final int[][][] foldCodePoints;
  private final int[] literalBuckets;
  private final int[][] bucketLiterals;
  private final int minLength;
  private final int maxLength;
  private final boolean risksDfaCacheExhaustion;
  private final boolean is2Byte;
  private final boolean is3Byte;
  private transient volatile ExactFallback exactFallback;

  private TeddyModel(
      int mode,
      byte[] lutLo,
      byte[] lutHi,
      byte[] lutLo1,
      byte[] lutHi1,
      byte[] lutLo2,
      byte[] lutHi2,
      int off0,
      int off1,
      int off2,
      String[] literals,
      byte[][] utf8Literals,
      int[][][] foldCodePoints,
      int[] literalBuckets,
      int[][] bucketLiterals,
      int minLength,
      int maxLength,
      boolean risksDfaCacheExhaustion,
      boolean is2Byte,
      boolean is3Byte) {
    this.mode = mode;
    this.lutLo = lutLo;
    this.lutHi = lutHi;
    this.lutLo1 = lutLo1;
    this.lutHi1 = lutHi1;
    this.lutLo2 = lutLo2;
    this.lutHi2 = lutHi2;
    this.off0 = off0;
    this.off1 = off1;
    this.off2 = off2;
    this.maxOff = Math.max(off0, Math.max(is2Byte ? off1 : 0, is3Byte ? off2 : 0));
    this.literals = literals;
    this.utf8Literals = utf8Literals;
    this.foldCodePoints = foldCodePoints;
    this.literalBuckets = literalBuckets;
    this.bucketLiterals = bucketLiterals;
    this.minLength = minLength;
    this.maxLength = maxLength;
    this.risksDfaCacheExhaustion = risksDfaCacheExhaustion;
    this.is2Byte = is2Byte;
    this.is3Byte = is3Byte;
  }

  int mode() {
    return mode;
  }

  byte[] lutLo() {
    return lutLo;
  }

  byte[] lutHi() {
    return lutHi;
  }

  byte[] lutLo1() {
    return lutLo1;
  }

  byte[] lutHi1() {
    return lutHi1;
  }

  byte[] lutLo2() {
    return lutLo2;
  }

  byte[] lutHi2() {
    return lutHi2;
  }

  int off0() {
    return off0;
  }

  int off1() {
    return off1;
  }

  int off2() {
    return off2;
  }

  int maxOff() {
    return maxOff;
  }

  String[] literals() {
    return literals;
  }

  byte[][] utf8Literals() {
    return utf8Literals;
  }

  int[][][] foldCodePoints() {
    return foldCodePoints;
  }

  int[] literalBuckets() {
    return literalBuckets;
  }

  int[][] bucketLiterals() {
    return bucketLiterals;
  }

  int minLength() {
    return minLength;
  }

  boolean is2Byte() {
    return is2Byte;
  }

  boolean is3Byte() {
    return is3Byte;
  }

  /**
   * Resumes at the earliest unchecked position. Use exact literal search when the DFA may exhaust
   * its cache or when the caller needs to reject individual inner candidates without repeatedly
   * restarting a declined vector scan.
   */
  int findAfterDecline(Utf8InputScanner scanner, int start, int result, boolean exactOnDecline) {
    int resume =
        VectorScanProvider.isFallback(result) ? VectorScanProvider.fallbackPosition(result) : start;
    if (!exactOnDecline && !risksDfaCacheExhaustion) {
      return resume;
    }
    if (mode == MODE_UNICODE_IGNORE_CASE) {
      return resume;
    }
    ExactFallback fallback = exactFallback;
    if (fallback == null) {
      synchronized (this) {
        fallback = exactFallback;
        if (fallback == null) {
          fallback = new ExactFallback(mode, literals, utf8Literals);
          exactFallback = fallback;
        }
      }
    }
    if (mode == MODE_ASCII_IGNORE_CASE) {
      return indexOfUtf8IgnoreCase(scanner, resume, literals, fallback.failures, maxLength);
    }
    return InnerLiteralSet.indexOfUtf8(
        scanner, resume, fallback.literals, fallback.failures, maxLength);
  }

  private static int indexOfUtf8IgnoreCase(
      Utf8InputScanner text, int from, String[] literals, int[][] failures, int maxLiteralLength) {
    int length = text.length();
    int start = Math.max(0, from);
    long window = Math.max(256, maxLiteralLength);
    while (start < length) {
      int limit = (int) Math.min(length, start + window);
      int best = limit;
      for (int i = 0; i < literals.length; i++) {
        int idx = text.indexOfIgnoreCaseWithin(literals[i], failures[i], start, best - 1);
        if (idx >= 0) {
          best = idx;
          if (idx == start) {
            break;
          }
        }
      }
      if (best < limit) {
        return best;
      }
      start = limit;
      window *= 2;
    }
    return -1;
  }

  /** Build the immutable fallback tables only when a scan needs them. */
  private static final class ExactFallback {
    private final byte[][] literals;
    private final int[][] failures;

    ExactFallback(int mode, String[] keywords, byte[][] utf8Literals) {
      this.literals = utf8Literals;
      this.failures = new int[keywords.length][];
      if (mode == MODE_ASCII_IGNORE_CASE) {
        for (int i = 0; i < keywords.length; i++) {
          this.failures[i] = Ascii.ignoreCaseFailure(keywords[i]);
        }
      } else {
        for (int i = 0; i < utf8Literals.length; i++) {
          this.failures[i] = Pattern.literalFailure(utf8Literals[i]);
        }
      }
    }
  }

  /** Compiles an exact Teddy model only when the optional vector provider is active. */
  static TeddyModel compileForSelectedProvider(String[] literals) {
    return compileForSelectedProvider(literals, false, false);
  }

  /** Compiles a Teddy model only when the optional vector provider is active. */
  static TeddyModel compileForSelectedProvider(
      String[] literals, boolean foldCase, boolean unicodeFold) {
    return VectorScanProviders.vectorProviderAvailable()
        ? compile(literals, 64, foldCase, unicodeFold)
        : null;
  }

  /**
   * Compiles up to 32 exact literal keywords into a {@link TeddyModel}.
   *
   * @param literals the array of literal keywords
   * @param vectorLength the preferred vector lane width (16, 32, or 64 bytes)
   * @return the compiled model, or {@code null} if inputs are ineligible for Teddy
   */
  static TeddyModel compile(String[] literals, int vectorLength) {
    return compile(literals, vectorLength, false, false);
  }

  /**
   * Compiles up to 32 literal keywords (exact, ASCII case-insensitive, or Unicode case-insensitive)
   * into a {@link TeddyModel}.
   */
  static TeddyModel compile(
      String[] literals, int vectorLength, boolean foldCase, boolean unicodeFold) {
    if (literals == null || literals.length < 2 || literals.length > 32) {
      return null;
    }
    if (!foldCase && !unicodeFold) {
      return compileExact(literals, vectorLength);
    }
    if (foldCase && !unicodeFold) {
      return compileAsciiIgnoreCase(literals, vectorLength);
    }
    return compileUnicodeIgnoreCase(literals, vectorLength);
  }

  private static TeddyModel compileExact(String[] literals, int vectorLength) {
    byte[][] utf8Literals = new byte[literals.length][];
    int minLen = Integer.MAX_VALUE;
    int maxLen = 0;
    long totalLen = 0;
    boolean allAscii = true;

    for (int i = 0; i < literals.length; i++) {
      String lit = literals[i];
      if (lit == null || lit.isEmpty() || hasUnpairedSurrogate(lit)) {
        return null;
      }
      byte[] utf8 = lit.getBytes(UTF_8);
      if (utf8.length == 0) {
        return null;
      }
      if (allAscii) {
        for (int j = 0; j < lit.length(); j++) {
          if (lit.charAt(j) > 127) {
            allAscii = false;
            break;
          }
        }
      }
      utf8Literals[i] = utf8;
      minLen = Math.min(minLen, utf8.length);
      maxLen = Math.max(maxLen, utf8.length);
      totalLen += utf8.length;
    }

    int[] offsets = selectExactOffsets(utf8Literals, minLen, allAscii);
    int off0 = offsets[0];
    boolean is2Byte = minLen >= 2;
    boolean is3Byte = minLen >= 3;
    int off1 = is2Byte ? offsets[1] : 0;
    int off2 = is3Byte ? offsets[2] : 0;

    int numBuckets = Math.min(literals.length, MAX_BUCKETS);
    int[] literalBuckets = new int[literals.length];
    byte[] baseLutLo0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutHi0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutLo1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutLo2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;

    for (int i = 0; i < literals.length; i++) {
      int bucket = i % numBuckets;
      literalBuckets[i] = bucket;
      byte mask = (byte) (1 << bucket);
      byte[] utf8 = utf8Literals[i];

      addByteToLut(baseLutLo0, baseLutHi0, utf8[off0] & 0xFF, mask);
      if (is2Byte) {
        addByteToLut(baseLutLo1, baseLutHi1, utf8[off1] & 0xFF, mask);
      }
      if (is3Byte) {
        addByteToLut(baseLutLo2, baseLutHi2, utf8[off2] & 0xFF, mask);
      }
    }

    int[][] bucketLiterals = buildBucketLiterals(literalBuckets);
    return buildModel(
        MODE_EXACT,
        baseLutLo0,
        baseLutHi0,
        baseLutLo1,
        baseLutHi1,
        baseLutLo2,
        baseLutHi2,
        off0,
        off1,
        off2,
        literals,
        utf8Literals,
        null,
        literalBuckets,
        bucketLiterals,
        minLen,
        maxLen,
        totalLen,
        vectorLength,
        is2Byte,
        is3Byte);
  }

  private static TeddyModel compileAsciiIgnoreCase(String[] literals, int vectorLength) {
    String[] lowered = new String[literals.length];
    byte[][] utf8Literals = new byte[literals.length][];
    int minLen = Integer.MAX_VALUE;
    int maxLen = 0;
    long totalLen = 0;

    for (int i = 0; i < literals.length; i++) {
      String lit = literals[i];
      if (lit == null || lit.isEmpty()) {
        return null;
      }
      byte[] bytes = new byte[lit.length()];
      char[] chars = new char[lit.length()];
      for (int j = 0; j < lit.length(); j++) {
        char c = lit.charAt(j);
        if (c > 127) {
          return null;
        }
        char lc = Ascii.toLowerCase(c);
        chars[j] = lc;
        bytes[j] = (byte) lc;
      }
      lowered[i] = new String(chars);
      utf8Literals[i] = bytes;
      minLen = Math.min(minLen, bytes.length);
      maxLen = Math.max(maxLen, bytes.length);
      totalLen += bytes.length;
    }

    boolean is2Byte = minLen >= 2;
    boolean is3Byte = minLen >= 3;
    int numBuckets = Math.min(literals.length, MAX_BUCKETS);
    int[] literalBuckets = new int[literals.length];
    byte[] baseLutLo0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutHi0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutLo1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutLo2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;

    for (int i = 0; i < literals.length; i++) {
      int bucket = i % numBuckets;
      literalBuckets[i] = bucket;
      byte mask = (byte) (1 << bucket);
      byte[] bytes = utf8Literals[i];

      addAsciiFoldByteToLut(baseLutLo0, baseLutHi0, bytes[0] & 0xFF, mask);
      if (is2Byte) {
        addAsciiFoldByteToLut(baseLutLo1, baseLutHi1, bytes[1] & 0xFF, mask);
      }
      if (is3Byte) {
        addAsciiFoldByteToLut(baseLutLo2, baseLutHi2, bytes[2] & 0xFF, mask);
      }
    }

    int[][] bucketLiterals = buildBucketLiterals(literalBuckets);
    return buildModel(
        MODE_ASCII_IGNORE_CASE,
        baseLutLo0,
        baseLutHi0,
        baseLutLo1,
        baseLutHi1,
        baseLutLo2,
        baseLutHi2,
        0,
        is2Byte ? 1 : 0,
        is3Byte ? 2 : 0,
        lowered,
        utf8Literals,
        null,
        literalBuckets,
        bucketLiterals,
        minLen,
        maxLen,
        totalLen,
        vectorLength,
        is2Byte,
        is3Byte);
  }

  private static TeddyModel compileUnicodeIgnoreCase(String[] literals, int vectorLength) {
    int n = literals.length;
    int[][][] foldCodePoints = new int[n][][];
    byte[][][][] encodedVariants = new byte[n][][][];
    int[][] canonicalWidths = new int[n][];
    int minByteLen = Integer.MAX_VALUE;
    int minCanonicalByteLen = Integer.MAX_VALUE;
    int maxByteLen = 0;
    long totalByteLen = 0;
    boolean uniformWidth = true;
    boolean allCanonicalAscii = true;

    for (int i = 0; i < n; i++) {
      String lit = literals[i];
      if (lit == null || lit.isEmpty() || hasUnpairedSurrogate(lit)) {
        return null;
      }
      int[] cps = lit.codePoints().toArray();
      int[][] litFolds = new int[cps.length][];
      byte[][][] litEncoded = new byte[cps.length][][];
      int[] litCanonW = new int[cps.length];
      int litMinBytes = 0;
      int litCanonBytes = 0;
      int litMaxBytes = 0;
      for (int j = 0; j < cps.length; j++) {
        int cp = cps[j];
        int canonW = Character.toString(cp).getBytes(UTF_8).length;
        if (canonW != 1) {
          allCanonicalAscii = false;
        }
        litCanonW[j] = canonW;
        int[] variants = unicodeFoldVariants(cp);
        if (variants == null) {
          return null;
        }
        litFolds[j] = variants;
        byte[][] varBytes = new byte[variants.length][];
        int cpMinW = Integer.MAX_VALUE;
        int cpMaxW = 0;
        for (int v = 0; v < variants.length; v++) {
          byte[] enc = Character.toString(variants[v]).getBytes(UTF_8);
          varBytes[v] = enc;
          cpMinW = Math.min(cpMinW, enc.length);
          cpMaxW = Math.max(cpMaxW, enc.length);
        }
        if (cpMinW != cpMaxW) {
          uniformWidth = false;
        }
        litEncoded[j] = varBytes;
        litMinBytes += cpMinW;
        litCanonBytes += canonW;
        litMaxBytes += cpMaxW;
      }
      foldCodePoints[i] = litFolds;
      encodedVariants[i] = litEncoded;
      canonicalWidths[i] = litCanonW;
      minByteLen = Math.min(minByteLen, litMinBytes);
      minCanonicalByteLen = Math.min(minCanonicalByteLen, litCanonBytes);
      maxByteLen = Math.max(maxByteLen, litMaxBytes);
      totalByteLen += litMaxBytes;
    }

    if (minByteLen < 1) {
      return null;
    }

    boolean is2Byte = minByteLen >= 2;
    boolean is3Byte = minByteLen >= 3;
    int maxOffset =
        Math.min(Math.min(minByteLen, minCanonicalByteLen), uniformWidth ? MAX_OFFSET_SCAN : 4);

    // Collect allowed bytes per offset from canonical-width fold variants (e.g. 1-byte ASCII or
    // 2-byte Cyrillic) so offset selection avoids dense UTF-8 lead bytes (0xD0/0xD1).
    int[][][] canonicalAllowedBytes = new int[n][maxOffset][];
    for (int i = 0; i < n; i++) {
      int byteOffset = 0;
      for (int j = 0; j < encodedVariants[i].length && byteOffset < maxOffset; j++) {
        byte[][] variants = encodedVariants[i][j];
        int canonW = canonicalWidths[i][j];
        for (int b = 0; b < canonW && byteOffset < maxOffset; b++) {
          int[] vals = new int[variants.length];
          int count = 0;
          for (byte[] var : variants) {
            if (var.length != canonW) {
              continue;
            }
            int val = var[b] & 0xFF;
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
          canonicalAllowedBytes[i][byteOffset] = Arrays.copyOf(vals, count);
          byteOffset++;
        }
      }
    }

    int[] offsets =
        selectUniformFoldOffsets(canonicalAllowedBytes, maxOffset, minByteLen, allCanonicalAscii);
    int off0 = offsets[0];
    int off1 = is2Byte ? offsets[1] : 0;
    int off2 = is3Byte ? offsets[2] : 0;

    // Collect any width-shifted templates (e.g. s->ſ, k->K, i->İ/ı, Cyrillic в->ᲀ) across
    // maxOffset bytes. For non-ASCII variable-width folds, prefer a Stage 2 off2 whose shifted
    // bytes are disjoint from canonical lead bytes so normal text incurs zero false positives.
    List<List<byte[][]>> shiftedByLiteral = new ArrayList<>(n);
    boolean anyWidthShift = false;
    if (!uniformWidth) {
      int templateLen = allCanonicalAscii ? (is3Byte ? 3 : is2Byte ? 2 : 1) : maxOffset;
      for (int i = 0; i < n; i++) {
        List<byte[][]> shifted = new ArrayList<>();
        if (!collectWidthShiftedTemplates(
            encodedVariants[i],
            canonicalWidths[i],
            0,
            new byte[templateLen][],
            0,
            templateLen,
            false,
            shifted)) {
          return null;
        }
        if (!shifted.isEmpty()) {
          anyWidthShift = true;
        }
        shiftedByLiteral.add(shifted);
      }
      if (anyWidthShift && is3Byte && !allCanonicalAscii) {
        off2 =
            selectDisjointThirdOffset(
                canonicalAllowedBytes, shiftedByLiteral, maxOffset, off0, off1, off2);
      }
    } else {
      for (int i = 0; i < n; i++) {
        shiftedByLiteral.add(List.of());
      }
    }

    // Partition shifted templates into up to 3 dedicated buckets based on which slot (0=off0,
    // 1=off1, 2=off2) first differs from the canonical byte set. Isolating slots prevents
    // cross-product false positives between templates that shift at different character offsets.
    int[] slotUsed = new int[3];
    List<int[]> shiftedSlotsByLiteral = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<byte[][]> shifted = shiftedByLiteral.get(i);
      int[] slots = new int[shifted.size()];
      for (int t = 0; t < shifted.size(); t++) {
        int slot =
            classifyShiftedSlot(
                shifted.get(t), canonicalAllowedBytes, off0, off1, off2, is2Byte, is3Byte);
        slots[t] = slot;
        slotUsed[slot] = 1;
      }
      shiftedSlotsByLiteral.add(slots);
    }
    int shiftedBucketCount = slotUsed[0] + slotUsed[1] + slotUsed[2];
    int mainBuckets = Math.min(n, MAX_BUCKETS - shiftedBucketCount);
    int[] slotToBucket = new int[3];
    int nextShiftedBucket = MAX_BUCKETS - shiftedBucketCount;
    for (int s = 0; s < 3; s++) {
      slotToBucket[s] = slotUsed[s] != 0 ? nextShiftedBucket++ : -1;
    }

    int[] literalBuckets = new int[n];
    List<List<Integer>> bucketLists = new ArrayList<>(MAX_BUCKETS);
    for (int b = 0; b < MAX_BUCKETS; b++) {
      bucketLists.add(new ArrayList<>());
    }

    byte[] baseLutLo0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutHi0 = new byte[NIBBLE_TABLE_SIZE];
    byte[] baseLutLo1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi1 = is2Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutLo2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;
    byte[] baseLutHi2 = is3Byte ? new byte[NIBBLE_TABLE_SIZE] : null;

    for (int i = 0; i < n; i++) {
      int mainBucket = i % mainBuckets;
      literalBuckets[i] = mainBucket;
      bucketLists.get(mainBucket).add(i);
      byte mainMask = (byte) (1 << mainBucket);
      for (int val : canonicalAllowedBytes[i][off0]) {
        addByteToLut(baseLutLo0, baseLutHi0, val, mainMask);
      }
      if (is2Byte) {
        for (int val : canonicalAllowedBytes[i][off1]) {
          addByteToLut(baseLutLo1, baseLutHi1, val, mainMask);
        }
      }
      if (is3Byte) {
        for (int val : canonicalAllowedBytes[i][off2]) {
          addByteToLut(baseLutLo2, baseLutHi2, val, mainMask);
        }
      }

      List<byte[][]> shifted = shiftedByLiteral.get(i);
      int[] slots = shiftedSlotsByLiteral.get(i);
      int addedBucketsMask = 0;
      for (int t = 0; t < shifted.size(); t++) {
        int shiftedBucket = slotToBucket[slots[t]];
        int bucketBit = 1 << shiftedBucket;
        if ((addedBucketsMask & bucketBit) == 0) {
          bucketLists.get(shiftedBucket).add(i);
          addedBucketsMask |= bucketBit;
        }
        byte shiftedMask = (byte) bucketBit;
        byte[][] tmpl = shifted.get(t);
        for (byte val : tmpl[off0]) {
          addByteToLut(baseLutLo0, baseLutHi0, val & 0xFF, shiftedMask);
        }
        if (is2Byte) {
          for (byte val : tmpl[off1]) {
            addByteToLut(baseLutLo1, baseLutHi1, val & 0xFF, shiftedMask);
          }
        }
        if (is3Byte) {
          for (byte val : tmpl[off2]) {
            addByteToLut(baseLutLo2, baseLutHi2, val & 0xFF, shiftedMask);
          }
        }
      }
    }

    int[][] bucketLiterals = new int[MAX_BUCKETS][];
    for (int b = 0; b < MAX_BUCKETS; b++) {
      List<Integer> list = bucketLists.get(b);
      bucketLiterals[b] = new int[list.size()];
      for (int j = 0; j < list.size(); j++) {
        bucketLiterals[b][j] = list.get(j);
      }
    }

    return buildModel(
        MODE_UNICODE_IGNORE_CASE,
        baseLutLo0,
        baseLutHi0,
        baseLutLo1,
        baseLutHi1,
        baseLutLo2,
        baseLutHi2,
        off0,
        off1,
        off2,
        literals,
        null,
        foldCodePoints,
        literalBuckets,
        bucketLiterals,
        minByteLen,
        maxByteLen,
        totalByteLen,
        vectorLength,
        is2Byte,
        is3Byte);
  }

  /**
   * Picks the third (Stage 2) byte offset from {@code [0, maxOffset) \ {off0, off1}} that maximizes
   * the number of width-shifted templates whose bytes at that offset do not overlap canonical bytes
   * at the same offset. For 2-byte scripts with 3-byte archaic folds (such as Cyrillic {@code
   * U+1C80..U+1C86}), this naturally selects offset 2 alongside continuation offsets (1, 3), giving
   * zero false positives on canonical text.
   */
  private static int selectDisjointThirdOffset(
      int[][][] canonicalAllowedBytes,
      List<List<byte[][]>> shiftedByLiteral,
      int maxOffset,
      int off0,
      int off1,
      int fallbackOff2) {
    int bestOff = fallbackOff2;
    int bestDisjoint = -1;
    for (int o = 0; o < maxOffset; o++) {
      if (o == off0 || o == off1) {
        continue;
      }
      int disjoint = 0;
      for (List<byte[][]> shifted : shiftedByLiteral) {
        for (byte[][] tmpl : shifted) {
          if (!overlapsCanonicalOffset(tmpl[o], canonicalAllowedBytes, o)) {
            disjoint++;
          }
        }
      }
      if (disjoint > bestDisjoint || (disjoint == bestDisjoint && o > bestOff)) {
        bestDisjoint = disjoint;
        bestOff = o;
      }
    }
    return bestOff;
  }

  /**
   * Classifies a width-shifted template into slot 0 ({@code off0}), 1 ({@code off1}), or 2 ({@code
   * off2}) according to the earliest slot whose bytes are completely disjoint from the canonical
   * byte set at that offset (falling back to slot 0).
   */
  private static int classifyShiftedSlot(
      byte[][] tmpl,
      int[][][] canonicalAllowedBytes,
      int off0,
      int off1,
      int off2,
      boolean is2Byte,
      boolean is3Byte) {
    if (!overlapsCanonicalOffset(tmpl[off0], canonicalAllowedBytes, off0)) {
      return 0;
    }
    if (is2Byte && !overlapsCanonicalOffset(tmpl[off1], canonicalAllowedBytes, off1)) {
      return 1;
    }
    if (is3Byte && !overlapsCanonicalOffset(tmpl[off2], canonicalAllowedBytes, off2)) {
      return 2;
    }
    return 0;
  }

  private static boolean overlapsCanonicalOffset(
      byte[] tmplBytes, int[][][] canonicalAllowedBytes, int offset) {
    for (byte b : tmplBytes) {
      int v = b & 0xFF;
      for (int[][] lit : canonicalAllowedBytes) {
        for (int c : lit[offset]) {
          if (c == v) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * Collects byte-set templates of length {@code targetLen} (&le; 6) that take at least one
   * non-canonical UTF-8 byte width. Grouping variants by width keeps the recursion depth &le; 6 and
   * the template count small.
   */
  private static boolean collectWidthShiftedTemplates(
      byte[][][] encodedLiteral,
      int[] canonicalWidths,
      int cpIdx,
      byte[][] current,
      int filled,
      int targetLen,
      boolean shifted,
      List<byte[][]> out) {
    if (filled >= targetLen) {
      if (shifted) {
        out.add(Arrays.copyOf(current, targetLen));
        return out.size() <= MAX_UNICODE_PREFIXES_PER_LITERAL;
      }
      return true;
    }
    if (cpIdx >= encodedLiteral.length) {
      return false;
    }
    byte[][] variants = encodedLiteral[cpIdx];
    int canonW = canonicalWidths[cpIdx];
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
      if (!collectWidthShiftedTemplates(
          encodedLiteral,
          canonicalWidths,
          cpIdx + 1,
          current,
          filled + step,
          targetLen,
          shifted || width != canonW,
          out)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Selects up to 3 distinctive byte offsets within {@code [0, minLen)}. Exact ASCII literals keep
   * offsets (0, 1, 2) to preserve low-overhead sequential loads; non-ASCII UTF-8 literals prefer
   * non-lead continuation bytes (avoiding dense lead bytes like {@code 0xD0} in Cyrillic and {@code
   * 0xE4..0xE9} in CJK) with maximum distinctness and rarity.
   */
  private static int[] selectExactOffsets(byte[][] utf8Literals, int minLen, boolean allAscii) {
    if (allAscii || minLen <= 1) {
      return new int[] {0, minLen >= 2 ? 1 : 0, minLen >= 3 ? 2 : 0};
    }
    int limit = Math.min(minLen, MAX_OFFSET_SCAN);
    int[] scores = new int[limit];
    for (int o = 0; o < limit; o++) {
      int leadBytes = 0;
      long seen0 = 0;
      long seen1 = 0;
      long seen2 = 0;
      long seen3 = 0;
      int minRarity = 255;
      for (byte[] lit : utf8Literals) {
        int b = lit[o] & 0xFF;
        if (b >= 0xC0) {
          leadBytes++;
        }
        int word = b >>> 6;
        long bit = 1L << (b & 63);
        switch (word) {
          case 0 -> seen0 |= bit;
          case 1 -> seen1 |= bit;
          case 2 -> seen2 |= bit;
          default -> seen3 |= bit;
        }
        minRarity = Math.min(minRarity, RarityOracle.exactByteRarity(b));
      }
      int distinct =
          Long.bitCount(seen0) + Long.bitCount(seen1) + Long.bitCount(seen2) + Long.bitCount(seen3);
      // Strongly penalize UTF-8 lead bytes (0xC0..0xFF), then reward distinctness and rarity.
      scores[o] =
          ((utf8Literals.length - leadBytes) << 16)
              + (Math.min(distinct, MAX_BUCKETS) << 10)
              + (minRarity << 2)
              + (limit - o);
    }
    return pickTopThreeOffsets(scores, limit, minLen);
  }

  private static int[] selectUniformFoldOffsets(
      int[][][] allowedBytes, int limit, int minByteLen, boolean allAscii) {
    if (allAscii || minByteLen <= 1) {
      return new int[] {0, minByteLen >= 2 ? 1 : 0, minByteLen >= 3 ? 2 : 0};
    }
    int[] scores = new int[limit];
    for (int o = 0; o < limit; o++) {
      int leadCount = 0;
      long seen0 = 0;
      long seen1 = 0;
      long seen2 = 0;
      long seen3 = 0;
      int minRarity = 255;
      for (int[][] lit : allowedBytes) {
        boolean litHasLead = false;
        for (int b : lit[o]) {
          if (b >= 0xC0) {
            litHasLead = true;
          }
          int word = b >>> 6;
          long bit = 1L << (b & 63);
          switch (word) {
            case 0 -> seen0 |= bit;
            case 1 -> seen1 |= bit;
            case 2 -> seen2 |= bit;
            default -> seen3 |= bit;
          }
          minRarity = Math.min(minRarity, RarityOracle.exactByteRarity(b));
        }
        if (litHasLead) {
          leadCount++;
        }
      }
      int distinct =
          Long.bitCount(seen0) + Long.bitCount(seen1) + Long.bitCount(seen2) + Long.bitCount(seen3);
      scores[o] =
          ((allowedBytes.length - leadCount) << 16)
              + (Math.min(distinct, MAX_BUCKETS * 2) << 9)
              + (minRarity << 2)
              + (limit - o);
    }
    return pickTopThreeOffsets(scores, limit, minByteLen);
  }

  private static int[] pickTopThreeOffsets(int[] scores, int limit, int minLen) {
    int best0 = 0;
    for (int o = 1; o < limit; o++) {
      if (scores[o] > scores[best0]) {
        best0 = o;
      }
    }
    int best1 = 0;
    if (minLen >= 2) {
      best1 = best0 == 0 ? 1 : 0;
      for (int o = 0; o < limit; o++) {
        if (o != best0 && scores[o] > scores[best1]) {
          best1 = o;
        }
      }
    }
    int best2 = 0;
    if (minLen >= 3) {
      best2 = -1;
      for (int o = 0; o < limit; o++) {
        if (o != best0 && o != best1 && (best2 < 0 || scores[o] > scores[best2])) {
          best2 = o;
        }
      }
    }
    return new int[] {best0, best1, best2};
  }

  private static void addByteToLut(byte[] lutLo, byte[] lutHi, int b, byte mask) {
    lutLo[b & 0x0F] |= mask;
    lutHi[(b >>> 4) & 0x0F] |= mask;
  }

  private static void addAsciiFoldByteToLut(byte[] lutLo, byte[] lutHi, int lowerByte, byte mask) {
    lutLo[lowerByte & 0x0F] |= mask;
    lutHi[(lowerByte >>> 4) & 0x0F] |= mask;
    if (lowerByte >= 'a' && lowerByte <= 'z') {
      int upperByte = lowerByte - 32;
      lutHi[(upperByte >>> 4) & 0x0F] |= mask;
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

  private static TeddyModel buildModel(
      int mode,
      byte[] baseLutLo0,
      byte[] baseLutHi0,
      byte[] baseLutLo1,
      byte[] baseLutHi1,
      byte[] baseLutLo2,
      byte[] baseLutHi2,
      int off0,
      int off1,
      int off2,
      String[] literals,
      byte[][] utf8Literals,
      int[][][] foldCodePoints,
      int[] literalBuckets,
      int[][] bucketLiterals,
      int minLen,
      int maxLen,
      long totalLen,
      int vectorLength,
      boolean is2Byte,
      boolean is3Byte) {
    int tableSize = Math.max(64, Math.max(NIBBLE_TABLE_SIZE, vectorLength));
    byte[] repeatedLo0 = repeatTable(baseLutLo0, tableSize);
    byte[] repeatedHi0 = repeatTable(baseLutHi0, tableSize);
    byte[] repeatedLo1 = is2Byte ? repeatTable(baseLutLo1, tableSize) : null;
    byte[] repeatedHi1 = is2Byte ? repeatTable(baseLutHi1, tableSize) : null;
    byte[] repeatedLo2 = is3Byte ? repeatTable(baseLutLo2, tableSize) : null;
    byte[] repeatedHi2 = is3Byte ? repeatTable(baseLutHi2, tableSize) : null;

    // Long overlapping prefixes can produce many DFA states with large active frontiers.
    // Use the budget for cached instruction IDs to screen for that risk. Treat maxLen as a
    // state-count estimate and totalLen as the number of possible live literal prefixes.
    boolean risksDfaCacheExhaustion =
        totalLen > DfaCacheBudget.CACHE_BYTE_BUDGET / Integer.BYTES / maxLen;
    return new TeddyModel(
        mode,
        repeatedLo0,
        repeatedHi0,
        repeatedLo1,
        repeatedHi1,
        repeatedLo2,
        repeatedHi2,
        off0,
        off1,
        off2,
        Arrays.copyOf(literals, literals.length),
        utf8Literals,
        foldCodePoints,
        literalBuckets,
        bucketLiterals,
        minLen,
        maxLen,
        risksDfaCacheExhaustion,
        is2Byte,
        is3Byte);
  }

  static int[] unicodeFoldVariants(int codePoint) {
    CharClassBuilder builder = new CharClassBuilder();
    UnicodeCaseFolding.addUnicodeFoldedRange(builder, codePoint, codePoint);
    CharClass closure = builder.build();
    if (closure.numRunes() > 4) {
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

  static boolean hasUnpairedSurrogate(String s) {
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

  static boolean matchesAsciiIgnoreCaseAt(byte[] bytes, int base, byte[] lowerLit) {
    for (int i = 0; i < lowerLit.length; i++) {
      byte expected = lowerLit[i];
      byte actual = bytes[base + i];
      if (actual != expected) {
        if (expected < 'a' || expected > 'z' || (actual | 0x20) != expected) {
          return false;
        }
      }
    }
    return true;
  }

  static boolean matchesUnicodeIgnoreCaseUtf8(
      byte[] bytes, int offset, int length, int candidatePos, int[][] litFolds) {
    int pos = candidatePos;
    for (int[] allowed : litFolds) {
      if (pos >= length) {
        return false;
      }
      int b0 = bytes[offset + pos] & 0xFF;
      int cp;
      if (b0 < 0x80) {
        cp = b0;
        pos++;
      } else if ((b0 & 0xE0) == 0xC0) {
        if (pos + 1 >= length) {
          return false;
        }
        int b1 = bytes[offset + pos + 1] & 0xFF;
        if ((b1 & 0xC0) != 0x80) {
          return false;
        }
        cp = ((b0 & 0x1F) << 6) | (b1 & 0x3F);
        if (cp < 0x80) {
          return false;
        }
        pos += 2;
      } else if ((b0 & 0xF0) == 0xE0) {
        if (pos + 2 >= length) {
          return false;
        }
        int b1 = bytes[offset + pos + 1] & 0xFF;
        int b2 = bytes[offset + pos + 2] & 0xFF;
        if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) {
          return false;
        }
        cp = ((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F);
        if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)) {
          return false;
        }
        pos += 3;
      } else if ((b0 & 0xF8) == 0xF0) {
        if (pos + 3 >= length) {
          return false;
        }
        int b1 = bytes[offset + pos + 1] & 0xFF;
        int b2 = bytes[offset + pos + 2] & 0xFF;
        int b3 = bytes[offset + pos + 3] & 0xFF;
        if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) {
          return false;
        }
        cp = ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
        if (cp < 0x10000 || cp > 0x10FFFF) {
          return false;
        }
        pos += 4;
      } else {
        return false;
      }
      boolean matched = false;
      for (int variant : allowed) {
        if (cp == variant) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        return false;
      }
    }
    return true;
  }

  private static byte[] repeatTable(byte[] base16, int totalSize) {
    byte[] result = new byte[totalSize];
    for (int i = 0; i < totalSize; i += NIBBLE_TABLE_SIZE) {
      System.arraycopy(base16, 0, result, i, Math.min(NIBBLE_TABLE_SIZE, totalSize - i));
    }
    return result;
  }
}

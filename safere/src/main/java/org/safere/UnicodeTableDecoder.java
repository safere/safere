// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

/**
 * Decodes compact string-encoded Unicode tables produced by {@code UnicodeTableGenerator} and
 * derives union and complement range tables at class initialization time.
 *
 * <p>Unsigned integers are encoded big-endian in base 45 using 90 printable ASCII characters (
 * <code>'#'..'['</code> and <code>']'..'&#125;'</code>, skipping {@code '\\'}): digits {@code
 * 45..89} are continuation digits and digits {@code 0..44} terminate the integer. Every character
 * occupies one byte in class-file Modified UTF-8 and in Compact Strings.
 */
final class UnicodeTableDecoder {
  static final int VARINT_BASE = 45;
  static final char FIRST_CHAR = '#';
  static final char SKIPPED_CHAR = '\\';
  private static final int MAX_PRE_MULT = Integer.MAX_VALUE / VARINT_BASE;
  private static final int MAX_LAST_PAYLOAD = Integer.MAX_VALUE % VARINT_BASE;

  // Explicit Comparator avoids invokedynamic/lambda bootstrap during <clinit> on cold JVMs.
  private static final Comparator<int[]> RANGE_COMPARATOR =
      new Comparator<>() {
        @Override
        public int compare(int[] a, int[] b) {
          return a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]);
        }
      };

  private UnicodeTableDecoder() {}

  /**
   * Decodes a comma-delimited list of table names and their concatenated encoded range tables into
   * a mutable map.
   */
  static Map<String, int[][]> decodeTableMap(String names, String data) {
    int tableCount = countEntries(names);
    Map<String, int[][]> map = HashMap.newHashMap(tableCount);
    Cursor cursor = new Cursor(data);
    int nameStart = 0;
    while (nameStart < names.length()) {
      int comma = names.indexOf(',', nameStart);
      int nameEnd = comma < 0 ? names.length() : comma;
      String name = names.substring(nameStart, nameEnd);
      map.put(name, decodeRangeTable(cursor));
      nameStart = comma < 0 ? names.length() : comma + 1;
    }
    if (!cursor.isAtEnd()) {
      throw new IllegalArgumentException("Trailing encoded table data at index " + cursor.pos);
    }
    return map;
  }

  /**
   * Decodes a comma-delimited list of Unicode block names (ordered by ascending start code point)
   * and their delta-encoded single-range bounds into an unmodifiable map.
   */
  static Map<String, int[][]> decodeBlockMap(String names, String data) {
    int blockCount = countEntries(names);
    Map<String, int[][]> map = HashMap.newHashMap(blockCount);
    Cursor cursor = new Cursor(data);
    int prevHi = -1;
    int nameStart = 0;
    while (nameStart < names.length()) {
      int comma = names.indexOf(',', nameStart);
      int nameEnd = comma < 0 ? names.length() : comma;
      String name = names.substring(nameStart, nameEnd);
      int gap = cursor.readVarInt();
      int len = cursor.readVarInt();
      int lo = prevHi < 0 ? gap : prevHi + 1 + gap;
      int hi = lo + len;
      map.put(name, new int[][] {{lo, hi}});
      prevHi = hi;
      nameStart = comma < 0 ? names.length() : comma + 1;
    }
    if (!cursor.isAtEnd()) {
      throw new IllegalArgumentException("Trailing encoded block data at index " + cursor.pos);
    }
    return Map.copyOf(map);
  }

  /** Decodes a single delta/RLE-encoded range table. */
  static int[][] decodeRangeTable(String data) {
    Cursor cursor = new Cursor(data);
    int[][] result = decodeRangeTable(cursor);
    if (!cursor.isAtEnd()) {
      throw new IllegalArgumentException("Trailing encoded range data at index " + cursor.pos);
    }
    return result;
  }

  private static int[][] decodeRangeTable(Cursor cursor) {
    int count = cursor.readVarInt();
    if (count == 0) {
      return new int[0][];
    }
    int[][] ranges = new int[count][];
    int firstCode = cursor.readVarInt();
    int firstLo = firstCode >>> 1;
    int firstLen = (firstCode & 1) == 0 ? 0 : cursor.readVarInt() + 1;
    int prevHi = firstLo + firstLen;
    ranges[0] = new int[] {firstLo, prevHi};

    int prevGap = 0;
    int prevLen = firstLen;
    int index = 1;
    while (index < count) {
      int code = cursor.readVarInt();
      if (code == 0) {
        if (prevGap <= 0) {
          throw new IllegalArgumentException("Repeat token before any delta range");
        }
        int repeat = cursor.readVarInt();
        if (repeat <= 0 || index + repeat > count) {
          throw new IllegalArgumentException("Invalid repeat count: " + repeat);
        }
        for (int r = 0; r < repeat; r++) {
          int lo = prevHi + 1 + prevGap;
          int hi = lo + prevLen;
          ranges[index++] = new int[] {lo, hi};
          prevHi = hi;
        }
      } else {
        int adjusted = code - 1;
        int gap = (adjusted >>> 1) + 1;
        int len = (adjusted & 1) == 0 ? 0 : cursor.readVarInt() + 1;
        int lo = prevHi + 1 + gap;
        int hi = lo + len;
        ranges[index++] = new int[] {lo, hi};
        prevHi = hi;
        prevGap = gap;
        prevLen = len;
      }
    }
    return ranges;
  }

  /** Decodes a delta- and zigzag-encoded case-fold table ({@code {lo, hi, delta}}). */
  static int[][] decodeCaseFoldTable(String data) {
    Cursor cursor = new Cursor(data);
    int count = cursor.readVarInt();
    int[][] table = new int[count][];
    int prevHi = -1;
    for (int i = 0; i < count; i++) {
      int code = cursor.readVarInt();
      int gap = code >>> 1;
      int len = (code & 1) == 0 ? 0 : cursor.readVarInt() + 1;
      int zigzagDelta = cursor.readVarInt();
      int delta = (zigzagDelta >>> 1) ^ -(zigzagDelta & 1);
      int lo = prevHi < 0 ? gap : prevHi + 1 + gap;
      int hi = lo + len;
      table[i] = new int[] {lo, hi, delta};
      prevHi = hi;
    }
    if (!cursor.isAtEnd()) {
      throw new IllegalArgumentException("Trailing encoded case-fold data at index " + cursor.pos);
    }
    return table;
  }

  /**
   * Merges multiple sorted range tables into a single sorted, non-overlapping, non-adjacent range
   * table.
   */
  static int[][] mergeRanges(int[][]... tables) {
    int total = 0;
    for (int[][] table : tables) {
      total += table.length;
    }
    if (total == 0) {
      return new int[0][];
    }
    int[][] all = new int[total][];
    int offset = 0;
    for (int[][] table : tables) {
      System.arraycopy(table, 0, all, offset, table.length);
      offset += table.length;
    }
    Arrays.sort(all, RANGE_COMPARATOR);
    int[][] merged = new int[total][];
    int count = 0;
    for (int[] range : all) {
      if (count > 0 && range[0] <= merged[count - 1][1] + 1) {
        merged[count - 1][1] = Math.max(merged[count - 1][1], range[1]);
      } else {
        merged[count++] = new int[] {range[0], range[1]};
      }
    }
    return Arrays.copyOf(merged, count);
  }

  /**
   * Returns the complement of a sorted, disjoint range table over {@code
   * 0..Character.MAX_CODE_POINT}.
   */
  static int[][] complement(int[][] ranges) {
    int[][] result = new int[ranges.length + 1][];
    int count = 0;
    int current = 0;
    for (int[] range : ranges) {
      if (current < range[0]) {
        result[count++] = new int[] {current, range[0] - 1};
      }
      current = range[1] + 1;
    }
    if (current <= Character.MAX_CODE_POINT) {
      result[count++] = new int[] {current, Character.MAX_CODE_POINT};
    }
    return Arrays.copyOf(result, count);
  }

  private static int countEntries(String names) {
    if (names.isEmpty()) {
      return 0;
    }
    int count = 1;
    for (int i = 0; i < names.length(); i++) {
      if (names.charAt(i) == ',') {
        count++;
      }
    }
    return count;
  }

  private static final class Cursor {
    private final String data;
    private int pos;

    private Cursor(String data) {
      this.data = data;
    }

    private boolean isAtEnd() {
      return pos == data.length();
    }

    private int readVarInt() {
      int value = 0;
      String s = data;
      int length = s.length();
      while (true) {
        if (pos >= length) {
          throw new IllegalArgumentException("Unexpected end of encoded Unicode table data");
        }
        char c = s.charAt(pos++);
        if (c < FIRST_CHAR || c == SKIPPED_CHAR) {
          throw new IllegalArgumentException("Invalid encoded digit: " + (int) c);
        }
        int digit = c - FIRST_CHAR - (c > SKIPPED_CHAR ? 1 : 0);
        if (digit >= VARINT_BASE * 2) {
          throw new IllegalArgumentException("Invalid encoded digit: " + (int) c);
        }
        int payload = digit < VARINT_BASE ? digit : digit - VARINT_BASE;
        if (value > MAX_PRE_MULT || (value == MAX_PRE_MULT && payload > MAX_LAST_PAYLOAD)) {
          throw new IllegalArgumentException("Encoded varint overflow at index " + (pos - 1));
        }
        value = value * VARINT_BASE + payload;
        if (digit < VARINT_BASE) {
          return value;
        }
      }
    }
  }
}

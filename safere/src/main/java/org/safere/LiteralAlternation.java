// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.util.Arrays;

/**
 * Complete, ordered literal alternatives for a bounded String and UTF-8 search fast path.
 *
 * <p>For long literals, both representations verify a bounded number of candidate starts. After
 * that they search disjoint windows once per alternative, in priority order. Each literal search
 * bounds verification work. When it exhausts the budget, plans with a modest DFA footprint can try
 * the DFA from the start of the unresolved window. Other searches switch to KMP.
 *
 * <p>Short-literal String searches with up to three distinct initial characters use per-literal
 * windows. With more initials, whole-String searches hop between candidates after the first window.
 * After a false initial, short tails use growing windows. On longer tails, dense initials trigger
 * windowed searches that check each literal's final character before scanning for the whole
 * literal. String regions skip candidate-free stretches and verify matches in short per-literal
 * windows.
 *
 * <p>Short-literal UTF-8 searches use an exact first-byte accelerator when one is available. The
 * default provider can also scan a compact enclosing range on longer inputs. Dense range candidates
 * near the start fall back to the DFA. The vector provider can use Vector Teddy.
 */
final class LiteralAlternation {
  static final long NO_MATCH = -1;
  // A lower result encodes a handoff at a nonzero offset.
  static final long FALLBACK = -2;

  static int fallbackStart(long result) {
    return (int) (FALLBACK - result);
  }

  private static long fallbackAt(int from) {
    return FALLBACK - from;
  }

  private static final int PROBE_LENGTH = 1_024;
  private static final int MAX_ALTERNATIVES = 8;
  private static final int WINDOW_LENGTH = 256;
  private static final int SHORT_TAIL_LIMIT = 128;
  private static final int SHORT_TAIL_WINDOW = 64;
  // With both the literal length and the alternative count capped, String.indexOf on short
  // literals costs at most a constant times the scanned input. Charge that distance to
  // WorkCounter. Longer literals use bounded verification and KMP.
  private static final int SHORT_LITERAL_LENGTH = 12;
  private static final int REGION_PROBE_DELAY = 2 * WINDOW_LENGTH;
  // Searches verify first-byte candidates one at a time until they see this many within
  // DENSE_CANDIDATE_SPAN bytes, then switch to one bounded scan per literal.
  private static final int DENSE_CANDIDATES = 8;
  private static final int DENSE_CANDIDATE_SPAN = 256;

  // A window can read past its last candidate start to finish a literal. Make nonfinal windows
  // at least as wide as the longest literal, so their total lookahead is bounded by input size.
  private final int longLiteralWindow;
  private final String[] literals;
  private final boolean wholeInputRejection;
  private final boolean canTryDfa;
  private final char[] firstChars;
  private final int firstLow;
  private final int firstHigh;
  // The literals are ASCII, so their UTF-8 encodings are their chars as bytes.
  private final byte[][] utf8Literals;
  private final int[][] failures;
  // Reuse the ordinary first-byte scan when present. Otherwise default-provider searches use a
  // compact enclosing range or bounded per-literal scans; vector searches retain their own plan.
  private final Utf8StartAccelerator.CharClass utf8FirstByteScan;

  private LiteralAlternation(
      String[] literals,
      boolean wholeInputRejection,
      boolean dfaEnabled,
      Utf8StartAccelerator.CharClass utf8FirstByteScan) {
    this.literals = literals;
    this.wholeInputRejection = wholeInputRejection;
    char[] initials = new char[literals.length];
    int count = 0;
    int longest = 0;
    int low = 127;
    int high = 0;
    for (String literal : literals) {
      longest = Math.max(longest, literal.length());
      char first = literal.charAt(0);
      boolean seen = false;
      for (int i = 0; i < count; i++) {
        seen |= initials[i] == first;
      }
      if (!seen) {
        initials[count++] = first;
      }
      low = Math.min(low, first);
      high = Math.max(high, first);
    }
    this.longLiteralWindow = longest > SHORT_LITERAL_LENGTH ? Math.max(longest, PROBE_LENGTH) : 0;
    this.firstChars = Arrays.copyOf(initials, count);
    this.firstLow = low;
    this.firstHigh = high;
    this.utf8Literals = new byte[literals.length][];
    this.failures = new int[literals.length][];
    for (int i = 0; i < literals.length; i++) {
      utf8Literals[i] = literals[i].getBytes(US_ASCII);
      failures[i] = Pattern.literalFailure(utf8Literals[i]);
    }
    this.canTryDfa =
        dfaEnabled && longLiteralWindow != 0 && modestDfaFootprint(utf8Literals, failures);
    this.utf8FirstByteScan = utf8FirstByteScan;
  }

  /**
   * Returns the search for the literals of {@link #exactAlternatives}, or null if there are none.
   *
   * <p>Matches report only group zero. The caller must ensure every user group is a fixed offset
   * from group zero ({@link FixedOffsetCaptures}), which also rules out groups inside an
   * alternative because they don't participate in every match. {@code utf8FirstByteScan} is the
   * UTF-8 start accelerator when it scans for the literals' first bytes, or null. Vector
   * multi-literal plans retain their existing search; the default provider can select the ordered
   * literal search even when there are too many first bytes for ordinary start acceleration.
   */
  static LiteralAlternation compile(
      String[] literals,
      boolean wholeInputRejection,
      boolean dfaEnabled,
      Utf8StartAccelerator.CharClass utf8FirstByteScan) {
    return literals == null
        ? null
        : new LiteralAlternation(literals, wholeInputRejection, dfaEnabled, utf8FirstByteScan);
  }

  /**
   * Returns the literals of an alternation of exact ASCII literals, or null if {@code ast} is not
   * one that this search supports. Leading groups around the whole alternation are unwrapped;
   * groups inside an alternative are not rejected here.
   */
  static String[] exactAlternatives(Regexp ast) {
    while (ast.op == RegexpOp.NON_CAPTURE || ast.op == RegexpOp.CAPTURE) {
      ast = ast.sub();
    }
    if (ast.op != RegexpOp.ALTERNATE || ast.nsub() < 2 || ast.nsub() > MAX_ALTERNATIVES) {
      return null;
    }
    String[] literals = new String[ast.nsub()];
    for (int i = 0; i < literals.length; i++) {
      literals[i] = MultiAnchorCompiler.extractExactAsciiLiteral(ast.subs.get(i));
      if (literals[i] == null) {
        return null;
      }
    }
    return literals;
  }

  /**
   * Returns packed bounds, NO_MATCH, or a fallback result at or below FALLBACK. Try the literal
   * plan before the regular engines on the initial search. Later searches only use it when an exact
   * fallback is needed.
   */
  long find(String text, int from) {
    if (from != 0) {
      return FALLBACK;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LA);
    }
    int end = text.length();
    if (longLiteralWindow != 0) {
      return searchCandidates(text, 0, end, canTryDfa);
    }
    if (firstChars.length > 3) {
      int limit = Math.min(WINDOW_LENGTH, end);
      long match = search(text, 0, limit, end, false, false);
      return match >= 0 || limit == end ? match : searchCandidates(text, limit, end, false);
    }
    if (!wholeInputRejection) {
      return searchFixedWindows(text, 0, end);
    }
    if (end <= PROBE_LENGTH * 4) {
      return search(text, 0, end, end, false, false);
    }
    long match = search(text, 0, PROBE_LENGTH, end, false, false);
    return match >= 0
        ? match
        : searchGrowingWindows(text, PROBE_LENGTH, end, PROBE_LENGTH * 2, false, false);
  }

  /** Searches an opaque String region and returns region-relative bounds. */
  long find(StringRegionInputScanner region, int from) {
    if (from != 0) {
      return FALLBACK;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LA);
    }
    int start = region.offset();
    int end = start + region.length();
    long match;
    if (longLiteralWindow != 0) {
      match = searchCandidates(region.text(), start, end, canTryDfa);
    } else {
      match =
          firstChars.length > 3
              ? searchRegionWithSkips(region.text(), start, end)
              : searchFixedWindows(region.text(), start, end);
    }
    return regionRelative(match, start);
  }

  private static long regionRelative(long match, int offset) {
    if (match < FALLBACK) {
      return fallbackAt(fallbackStart(match) - offset);
    }
    if (match < 0) {
      return match;
    }
    int start = (int) (match >>> 32) - offset;
    int end = (int) match - offset;
    return ((long) start << 32) | end;
  }

  private long searchFixedWindows(String text, int start, int end) {
    while (start < end) {
      int limit = start + Math.min(WINDOW_LENGTH, end - start);
      long match = search(text, start, limit, end, false, false);
      if (match >= 0) {
        return match;
      }
      start = limit;
    }
    return NO_MATCH;
  }

  /**
   * Uses the character scan to skip candidate-free stretches, leaving verification to the regular
   * short windows. If two probes in a row find a nearby candidate, finish with the ordinary
   * windowed search. A distant candidate pays for another probe, so check only that start.
   */
  private long searchRegionWithSkips(String text, int start, int end) {
    // Favor nearby matches with two ordinary windows before sampling the region.
    int nextProbe = start + Math.min(REGION_PROBE_DELAY, end - start);
    boolean previousCandidateNearby = false;
    while (start < end) {
      if (start == nextProbe) {
        if (end - start < WINDOW_LENGTH) {
          return searchFixedWindows(text, start, end);
        }
        int candidate = StringInputScanner.indexOfSmallSet(text, firstChars, start, end);
        if (candidate < 0) {
          return NO_MATCH;
        }
        boolean nearby = candidate - start < WINDOW_LENGTH;
        if (nearby && previousCandidateNearby) {
          return searchFixedWindows(text, start, end);
        }
        previousCandidateNearby = nearby;
        start = candidate;
        int width = nearby ? WINDOW_LENGTH : 1;
        nextProbe = start + Math.min(width, end - start);
      }
      int limit = start + Math.min(WINDOW_LENGTH, nextProbe - start);
      long match = search(text, start, limit, end, false, false);
      if (match >= 0) {
        return match;
      }
      start = limit;
    }
    return NO_MATCH;
  }

  /** Candidate starts advance monotonically, including on a switch to windowed search. */
  private long searchCandidates(String text, int start, int end, boolean tryDfa) {
    int spanStart = start;
    int candidates = 0;
    for (int position = start; ; ) {
      int candidate = StringInputScanner.indexOfSmallSet(text, firstChars, position, end);
      if (candidate < 0) {
        return NO_MATCH;
      }
      for (String literal : literals) {
        if (literal.length() > end - candidate || literal.charAt(0) != text.charAt(candidate)) {
          continue;
        }
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(literal.length());
        }
        if (text.startsWith(literal, candidate)) {
          return ((long) candidate << 32) | (candidate + literal.length());
        }
      }
      position = candidate + 1;
      // Bound the extra scanning a sparse tail pays after one false initial. The first window
      // also limits how far we scan before checking a nearby lower-priority literal.
      if (longLiteralWindow == 0 && end - position <= SHORT_TAIL_LIMIT) {
        return searchGrowingWindows(text, position, end, SHORT_TAIL_WINDOW, false, false);
      }
      if (++candidates == DENSE_CANDIDATES) {
        // Limit full-length verifications even when false candidates are far apart.
        if (longLiteralWindow != 0) {
          return searchGrowingWindows(
              text,
              position,
              end,
              longLiteralWindow,
              false,
              tryDfa && end - position > PROBE_LENGTH);
        }
        if (candidate - spanStart < DENSE_CANDIDATE_SPAN) {
          return searchGrowingWindows(text, position, end, PROBE_LENGTH, true, false);
        }
        candidates = 0;
        spanStart = candidate;
      }
    }
  }

  /**
   * UTF-8 counterpart to {@link #find(String, int)}, returning byte offsets. ASCII literals only
   * match ASCII bytes, so a match never splits a code point, even in malformed input.
   *
   * <p>Every match starts with one of the literals' first bytes. Reuse the fallback's first-byte
   * scan when available; the default provider can also scan a compact enclosing range. Check
   * literals in priority order at every candidate. After {@link #DENSE_CANDIDATES} candidates
   * within {@link #DENSE_CANDIDATE_SPAN} bytes, a dense range near the start falls back to the DFA.
   * Other dense candidates switch to the String path's strategy of one bounded scan per literal,
   * starting with {@link #PROBE_LENGTH}-byte windows for the word-at-a-time literal filter.
   */
  long find(Utf8InputScanner text, int from) {
    if (from != 0) {
      return FALLBACK;
    }
    if (WorkCounterConfig.ENABLED) {
      if (!(utf8FirstByteScan == null
          && longLiteralWindow == 0
          && (VectorScanProviders.vectorProviderAvailable()
              || text.length() < WINDOW_LENGTH
              || firstHigh - firstLow > 31))) {
        RouteTrace.enter(RouteStage.LA);
      }
    }
    return findUtf8(text, from, canTryDfa);
  }

  private long findUtf8(Utf8InputScanner text, int from, boolean tryDfa) {
    boolean scanRange = utf8FirstByteScan == null;
    int length = text.length();
    byte[] bytes = text.bytes();
    int offset = text.offset();
    if (scanRange
        && longLiteralWindow == 0
        && (VectorScanProviders.vectorProviderAvailable()
            || length < WINDOW_LENGTH
            || firstHigh - firstLow > 31)) {
      return FALLBACK;
    }

    int candidate = findUtf8Candidate(text, from);
    if (candidate < 0) {
      return NO_MATCH;
    }
    // Count density from the first candidate when using the enclosing range.
    int spanStart = scanRange ? candidate : from;
    int candidates = 0;
    do {
      long match = matchAt(bytes, offset, length, candidate);
      if (match >= 0) {
        return match;
      }
      int position = candidate + 1;
      if (++candidates == DENSE_CANDIDATES) {
        if (longLiteralWindow != 0) {
          return searchGrowingWindows(
              text, position, longLiteralWindow, tryDfa && length - position > PROBE_LENGTH);
        }
        if (candidate - spanStart < DENSE_CANDIDATE_SPAN) {
          // For a dense range near the start, retry with the DFA. The retried prefix is
          // bounded by the admission window plus one density span.
          if (scanRange && spanStart < WINDOW_LENGTH) {
            return FALLBACK;
          }
          return searchFrom(text, position);
        }
        candidates = 0;
        spanStart = candidate;
      }
      candidate = findUtf8Candidate(text, position);
    } while (candidate >= 0);
    return NO_MATCH;
  }

  /**
   * Estimates the DFA footprint before trying it on dense input. Before a match, the longest viable
   * literal prefix determines the other live prefixes at that position. For each literal, its
   * largest border length conservatively bounds how many shorter prefixes can also be live. Leave
   * half the cache for extra states and retained transition capacity.
   */
  private static boolean modestDfaFootprint(byte[][] literals, int[][] failures) {
    long prefixCount = 1;
    long frontierWidth = 1;
    long asciiLow = 0;
    long asciiHigh = 0;
    for (int i = 0; i < failures.length; i++) {
      int[] failure = failures[i];
      prefixCount += failure.length;
      int maxBorder = 0;
      for (int j = 0; j < failure.length; j++) {
        int value = literals[i][j];
        if (value < Long.SIZE) {
          asciiLow |= 1L << value;
        } else {
          asciiHigh |= 1L << (value - Long.SIZE);
        }
        maxBorder = Math.max(maxBorder, failure[j]);
      }
      frontierWidth += 1L + maxBorder;
    }
    // Each literal byte can introduce two class boundaries. Allow room for special classes.
    int classes = 2 * (Long.bitCount(asciiLow) + Long.bitCount(asciiHigh)) + 5;
    long bytesPerState =
        DfaCacheBudget.STATE_OVERHEAD_BYTES
            + (DfaCacheBudget.REFERENCE_BYTES + Integer.BYTES) * (long) classes
            + Integer.BYTES * frontierWidth;
    return prefixCount <= Pattern.MAX_DFA_STATES
        && prefixCount <= DfaCacheBudget.CACHE_BYTE_BUDGET / 2 / bytesPerState;
  }

  /**
   * Exact fallback after the DFA cannot supply a result. Window sizes grow with the distance
   * skipped. A successful search can read ahead by at most a constant times that distance plus the
   * initial window size. That extra per-match work is bounded by the compiled plan.
   */
  long findAfterDfa(InputScanner scanner, int from) {
    if (longLiteralWindow == 0) {
      return FALLBACK;
    }
    if (WorkCounterConfig.ENABLED) {
      RouteTrace.enter(RouteStage.LA_AFTER);
    }
    if (scanner instanceof StringInputScanner string) {
      return searchCandidates(string.text(), from, string.length(), false);
    }
    if (scanner instanceof StringRegionInputScanner region) {
      int offset = region.offset();
      long match = searchCandidates(region.text(), offset + from, offset + region.length(), false);
      return regionRelative(match, offset);
    }
    if (scanner instanceof Utf8InputScanner utf8) {
      return findUtf8(utf8, from, false);
    }
    return FALLBACK;
  }

  private int findUtf8Candidate(Utf8InputScanner text, int position) {
    Utf8StartAccelerator.CharClass firstByteScan = utf8FirstByteScan;
    int candidate =
        firstByteScan != null
            ? firstByteScan.findCandidate(text, position)
            : ByteSwarScan.indexOfByteRange(
                text.bytes(), text.offset(), text.length(), firstLow, firstHigh, position);
    if (WorkCounterConfig.ENABLED) {
      WorkCounter.record((candidate < 0 ? text.length() : candidate + 1) - position);
    }
    return candidate;
  }

  /** Returns the bounds of the highest-priority literal starting at {@code position}, or -1. */
  private long matchAt(byte[] bytes, int offset, int length, int position) {
    for (byte[] literal : utf8Literals) {
      if (literal.length > length - position || literal[0] != bytes[offset + position]) {
        continue;
      }
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(literal.length);
      }
      if (ByteSwarScan.matchesAt(bytes, offset, literal, position)) {
        return ((long) position << 32) | (position + literal.length);
      }
    }
    return NO_MATCH;
  }

  /** Searches [start, length), where no literal starts before start. */
  private long searchFrom(Utf8InputScanner text, int start) {
    int length = text.length();
    if (length - start <= PROBE_LENGTH * 4) {
      return search(text, start, length, false);
    }
    long match = search(text, start, start + PROBE_LENGTH, false);
    return match >= 0
        ? match
        : searchGrowingWindows(text, start + PROBE_LENGTH, PROBE_LENGTH * 2, false);
  }

  private long searchGrowingWindows(
      Utf8InputScanner text, int start, int windowLength, boolean tryDfa) {
    int length = text.length();
    while (start < length) {
      int remaining = length - start;
      int width = Math.min(windowLength, remaining);
      int limit = remaining - width <= PROBE_LENGTH * 4 ? length : start + width;
      long match = search(text, start, limit, tryDfa);
      if (match != NO_MATCH) {
        return match;
      }
      start = limit;
      windowLength = (int) Math.min(2L * windowLength, length - start);
    }
    return NO_MATCH;
  }

  /** Search literal starts in [from, limit), including literals crossing the upper boundary. */
  private long search(Utf8InputScanner text, int from, int limit, boolean tryDfa) {
    int bestStart = limit;
    int bestEnd = -1;
    for (int i = 0; i < utf8Literals.length; i++) {
      byte[] literal = utf8Literals[i];
      // indexOfWithin charges WorkCounter for the bytes it scans.
      int idx =
          tryDfa && literal.length > SHORT_LITERAL_LENGTH
              ? text.indexOfWithin(literal, failures[i], from, bestStart - 1, literals.length)
              : text.indexOfWithin(literal, failures[i], from, bestStart - 1);
      if (idx == FALLBACK) {
        // Only the earlier windows have ruled out every alternative.
        return fallbackAt(from);
      }
      if (idx >= 0) {
        bestStart = idx;
        bestEnd = idx + literal.length;
        // Alternatives are visited in priority order; no later alternative can improve this.
        if (idx == from) {
          break;
        }
      }
    }
    return bestEnd < 0 ? NO_MATCH : ((long) bestStart << 32) | bestEnd;
  }

  private long searchGrowingWindows(
      String text, int start, int end, int windowLength, boolean denseInitials, boolean tryDfa) {
    while (start < end) {
      int remaining = end - start;
      int width = Math.min(windowLength, remaining);
      // Merge a small remainder only after the windows have grown past the short-tail probe.
      int limit =
          width >= PROBE_LENGTH && remaining - width <= PROBE_LENGTH * 4 ? end : start + width;
      long match = search(text, start, limit, end, denseInitials, tryDfa);
      if (match != NO_MATCH) {
        return match;
      }
      start = limit;
      // Candidate-start ranges do not overlap. search() includes the literal-length overlap
      // needed for crossing matches; long arithmetic keeps growth safe at String's size limit.
      windowLength = (int) Math.min(2L * windowLength, end - start);
    }
    return NO_MATCH;
  }

  /** Searches literal starts in [from, limit), allowing matches to end at or before {@code end}. */
  private long search(
      String text, int from, int limit, int end, boolean denseInitials, boolean tryDfa) {
    int bestStart = limit;
    int bestEnd = -1;
    for (int i = 0; i < literals.length; i++) {
      String literal = literals[i];
      int searchEnd = bestStart + Math.min(literal.length() - 1, end - bestStart);
      int idx;
      if (literal.length() > SHORT_LITERAL_LENGTH) {
        idx = indexOfLongLiteral(text, literal, failures[i], from, searchEnd, tryDfa);
        if (idx == FALLBACK) {
          // Only the earlier windows have ruled out every alternative.
          return fallbackAt(from);
        }
      } else {
        int literalFrom = from;
        if (denseInitials) {
          // A match must end with the literal's final character. Skip starts whose ends precede
          // its first occurrence, so a run of matching initials need not compare long prefixes.
          int offset = literal.length() - 1;
          if (searchEnd - from <= offset) {
            continue;
          }
          int last = text.indexOf(literal.charAt(offset), from + offset, searchEnd);
          if (WorkCounterConfig.ENABLED) {
            WorkCounter.record((last < 0 ? searchEnd : last + 1) - (from + offset));
          }
          if (last < 0) {
            continue;
          }
          literalFrom = last - offset;
        }
        idx =
            searchEnd == text.length()
                ? text.indexOf(literal, literalFrom)
                : text.indexOf(literal, literalFrom, searchEnd);
        if (WorkCounterConfig.ENABLED) {
          WorkCounter.record(
              idx >= 0 ? idx - literalFrom + literal.length() : searchEnd - literalFrom);
        }
      }
      if (idx >= 0 && idx < bestStart) {
        bestStart = idx;
        bestEnd = idx + literal.length();
        // Alternatives are visited in priority order; no later alternative can improve this.
        if (idx == from) {
          break;
        }
      }
    }
    return bestEnd < 0 ? NO_MATCH : ((long) bestStart << 32) | bestEnd;
  }

  /** Locate possible literal ends, then verify their starts. */
  private int indexOfLongLiteral(
      String text, String literal, int[] failure, int from, int end, boolean tryDfa) {
    int length = literal.length();
    if (length > end - from) {
      return -1;
    }
    int last = length - 1;
    char anchor = literal.charAt(last);
    long budget =
        tryDfa
            ? WorkLimit.shareOfRemaining(end - from, literals.length)
            : WorkLimit.forRemaining(end - from);
    int pos = from;
    while (pos <= end - length) {
      int hit = text.indexOf(anchor, pos + last, end);
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(hit < 0 ? end - (pos + last) : hit - (pos + last) + 1);
      }
      if (hit < 0) {
        return -1;
      }
      int candidate = hit - last;
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record(length);
      }
      if (text.startsWith(literal, candidate)) {
        return candidate;
      }
      pos = candidate + 1;
      budget -= length;
      if (budget <= 0) {
        return tryDfa ? (int) FALLBACK : indexOfKmp(text, literal, failure, pos, end);
      }
    }
    return -1;
  }

  private static int indexOfKmp(String text, String literal, int[] failure, int pos, int end) {
    // All starts before pos were ruled out. ASCII gives both encodings the same failure table.
    int matched = 0;
    for (; pos < end; pos++) {
      if (WorkCounterConfig.ENABLED) {
        WorkCounter.record();
      }
      char c = text.charAt(pos);
      while (matched > 0 && c != literal.charAt(matched)) {
        matched = failure[matched - 1];
      }
      if (c == literal.charAt(matched) && ++matched == literal.length()) {
        return pos - literal.length() + 1;
      }
    }
    return -1;
  }
}

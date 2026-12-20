// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

@DisabledForCrosscheck("tests the internal NFA failure cache")
class FindTailMemoTest {
  @Test
  void backwardCursorReclaimsRepopulatedTopPage() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("abc").prog(), 16_384);
    memo.beginSearch(0, 0);
    for (int pos = 16; pos < 5 * 1024; pos += 1024) {
      seen(memo, pos, 1);
    }
    memo.finishSearch(1);
    memo.beginSearch(0, 1024);
    memo.beginSearch(0, 0);
    seen(memo, 16, 1);
    memo.finishSearch(1);
    memo.beginSearch(0, 16_384);
    assertThat(memo.committedBytesForTesting()).isZero();
  }

  @Test
  void oversizedProgressFrontierCanStopTheNextSearch() {
    Pattern pattern =
        Pattern.compile(
            "(?:a?b?)+".repeat(520) + "z|a",
            0,
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build());
    Matcher matcher = pattern.matcher("a".repeat(160));
    for (int i = 0; i < 5; i++) {
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.end()).isEqualTo(i + 1);
    }
    assertThat(matcher.findTailMemoForTesting().stoppedEarly()).isTrue();
  }

  @Test
  void manyDistinctFrontiersAtCoarseBoundariesRemainReusable() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("\\X").prog(), 60_000);
    for (int phase = 0; phase < 251; phase++) {
      memo.beginSearch(0, phase);
      for (int pos = 1024; pos < 60_000; pos += 1024) {
        seen(memo, pos, phase, 1, 2, 3, 4, 5, 6);
      }
      memo.finishSearch(phase + 1);
    }
    memo.beginSearch(0, 502);
    assertThat(seen(memo, 1024, 250, 1, 2, 3, 4, 5, 6)).isTrue();
  }

  @Test
  void combinesFailuresFromDifferentFrontiersAtTheSamePosition() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("abc").prog(), 64);
    memo.beginSearch(0, 0);
    assertThat(seen(memo, 16, 1, 3)).isFalse();
    memo.finishSearch(1);

    memo.beginSearch(0, 1);
    assertThat(seen(memo, 16, 2, 3)).isFalse();
    memo.finishSearch(2);

    memo.beginSearch(0, 2);
    assertThat(seen(memo, 16, 2, 1)).isTrue();
    assertThat(seen(memo, 16, 3, 2)).isTrue();
    assertThat(seen(memo, 17, 3, 1)).isFalse();
  }

  @Test
  void sparseCheckpointsPreserveExactPositionsAndEndOfMatch() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("abc").prog(), 16_384);
    memo.beginSearch(5, 5);
    assertThat(seen(memo, 4_088, 1)).isFalse();
    assertThat(seen(memo, 4_101, 1)).isFalse();
    assertThat(seen(memo, 4_102, 2)).isFalse();
    memo.finishSearch(4_100);

    memo.beginSearch(5, 4_087);
    assertThat(seen(memo, 4_088, 1)).isFalse();
    assertThat(seen(memo, 4_101, 1)).isTrue();
    assertThat(seen(memo, 4_102, 2)).isTrue();
    assertThat(seen(memo, 4_102, 1)).isFalse();
    assertThat(seen(memo, 4_103, 2)).isFalse();
  }

  @Test
  void sparseAndDenseProofsCanGrowAtTheSameCheckpoint() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a{200}b").prog(), 8192);
    memo.beginSearch(0, 0);
    assertThat(seen(memo, 64, 100)).isFalse();
    memo.finishSearch(1);
    memo.beginSearch(0, 1);
    assertThat(seen(memo, 64, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)).isFalse();
    memo.finishSearch(2);
    memo.beginSearch(0, 2);
    assertThat(seen(memo, 64, 1, 9, 100)).isTrue();
    assertThat(seen(memo, 64, 100, 130)).isFalse();
    memo.finishSearch(3);
    memo.beginSearch(0, 3);
    assertThat(seen(memo, 64, 2, 100, 130)).isTrue();
    assertThat(seen(memo, 64, 131)).isFalse();
  }

  @Test
  void clusteredFailuresCanMergeAcrossDistantInstructionRanges() {
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a{900}b").prog(), 128);
    memo.beginSearch(0, 0);
    assertThat(seen(memo, 32, 68, 71, 72)).isFalse();
    assertThat(seen(memo, 64, 100, 103, 104)).isFalse();
    memo.finishSearch(1);

    memo.beginSearch(0, 1);
    assertThat(seen(memo, 32, 68, 71, 72)).isTrue();
    assertThat(seen(memo, 64, 100, 103, 104)).isTrue();
    assertThat(seen(memo, 64, 68)).isFalse();
    assertThat(seen(memo, 32, 33, 35, 36)).isFalse();
    memo.finishSearch(2);

    memo.beginSearch(0, 2);
    assertThat(seen(memo, 32, 35, 68, 71)).isTrue();
    assertThat(seen(memo, 32, 800, 801, 802)).isFalse();
    memo.finishSearch(3);

    memo.beginSearch(0, 3);
    assertThat(seen(memo, 32, 33, 71, 802)).isTrue();
    assertThat(seen(memo, 64, 35)).isFalse();
  }

  @Test
  void learningOnePositionDoesNotChangeItsNeighbor() {
    for (int[] failures : new int[][] {{1, 2}, {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}}) {
      FindTailMemo memo = new FindTailMemo(Pattern.compile("a{200}b").prog(), 128);
      memo.beginSearch(0, 0);
      assertThat(seen(memo, 32, failures)).isFalse();
      assertThat(seen(memo, 64, failures)).isFalse();
      memo.finishSearch(1);
      memo.beginSearch(0, 1);
      assertThat(seen(memo, 32, 15)).isFalse();
      memo.finishSearch(2);
      memo.beginSearch(0, 2);
      assertThat(seen(memo, 32, 15)).isTrue();
      assertThat(seen(memo, 64, 15)).isFalse();
    }
  }

  @Test
  void enforcesHardByteCeilingAndPromotesHierarchy() {
    long cap = 16_384;
    int regionLength = 65_536;
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), regionLength, cap);
    memo.beginSearch(0, 0);
    for (int pos = 16; pos < regionLength; pos += 16) {
      assertThat(seen(memo, pos, 1)).isFalse();
      assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    memo.finishSearch(1);

    assertThat(memo.numLevelsForTesting()).isGreaterThan(1);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
    assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);

    // Fine checkpoints in the current block and coarse checkpoints ahead both hit.
    memo.beginSearch(0, 1);
    assertThat(seen(memo, 16, 1)).isTrue();
    assertThat(seen(memo, 1024, 1)).isTrue();
    memo.finishSearch(2);

    // Advancing into the next coarse block frees the previous block and refills within the cap.
    memo.beginSearch(0, 1024);
    assertThat(seen(memo, 1040, 1)).isFalse();
    assertThat(seen(memo, 2048, 1)).isTrue();
    memo.finishSearch(1025);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);

    memo.beginSearch(0, 1025);
    assertThat(seen(memo, 1040, 1)).isTrue();
    memo.finishSearch(1026);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
  }

  @Test
  void enforcesHardByteCeilingOnDistinctKeysAndNonScalarFrontiers() {
    long cap = 16_384;
    FindTailMemo scalar = new FindTailMemo(Pattern.compile("a{200}b").prog(), 131_072, cap);
    scalar.beginSearch(0, 0);
    for (int pos = 16; pos < 131_072; pos += 16) {
      int base = (pos / 16) % 100;
      assertThat(seen(scalar, pos, base + 1, base + 3, base + 7, base + 11, base + 19)).isFalse();
      assertThat(scalar.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    scalar.finishSearch(1);
    assertThat(scalar.numLevelsForTesting()).isGreaterThan(1);
    assertThat(scalar.peakEstimatedBytes()).isLessThanOrEqualTo(cap);

    FindTailMemo grapheme = new FindTailMemo(Pattern.compile("(?:\\X)*z|a").prog(), 65_536, cap);
    assertThat(grapheme.usesInstructionFailures()).isFalse();
    grapheme.beginSearch(0, 0);
    for (int pos = 16; pos < 65_536; pos += 16) {
      assertThat(seen(grapheme, pos, 1, pos & 255, (pos >>> 4) & 255)).isFalse();
      assertThat(grapheme.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    grapheme.finishSearch(1);
    assertThat(grapheme.numLevelsForTesting()).isGreaterThan(1);
    assertThat(grapheme.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
  }

  @Test
  void zeroAndTinyByteCapsStayWithinBudgetAndRemainSound() {
    for (long cap : new long[] {0L, 128L, 512L}) {
      FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), 16_384, cap);
      memo.beginSearch(0, 0);
      for (int pos = 16; pos < 4_096; pos += 16) {
        assertThat(seen(memo, pos, 1)).isFalse();
        assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);
      }
      memo.finishSearch(1);
      assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
    }
  }

  @Test
  void singlePagePromotionRightAtCapNeverOvershoots() {
    // Commit checkpoints on page 0 (both a coarse-aligned position and fine positions) right up
    // to the byte cap so promoting splits the single page across topPages and boundedLevels[0].
    long cap = 1_600;
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), 65_536, cap);
    memo.beginSearch(0, 0);
    assertThat(seen(memo, 2, 1)).isFalse(); // relPos 2 (< 4) maps to newTop
    for (int pos = 16; pos <= 160; pos += 16) {
      assertThat(seen(memo, pos, 1)).isFalse();
    }
    memo.finishSearch(1);
    assertThat(memo.numLevelsForTesting()).isEqualTo(1);
    assertThat(memo.estimatedBytes()).isGreaterThan(cap - 528).isLessThanOrEqualTo(cap);

    // Next search stages at pos = 1024 (>= newBlockEnd), triggering promotion right at the cap.
    memo.beginSearch(0, 1);
    assertThat(seen(memo, 1024, 1)).isFalse();
    assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);
    memo.finishSearch(2);

    assertThat(memo.numLevelsForTesting()).isGreaterThan(1);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
    assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);
  }

  @Test
  void tightCapBeforeFirstBlockBoundaryStillPromotesAndRecordsCoarseTail() {
    // 4 KiB is smaller than one full 64-slot Level-0 block (~5.1 KiB), so pending saturates
    // before pos = 1024. Promotion + fine eviction must still record coarse tail checkpoints.
    long cap = 4_096;
    int regionLength = 65_536;
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), regionLength, cap);
    memo.beginSearch(0, 0);
    for (int pos = 16; pos < regionLength; pos += 16) {
      assertThat(seen(memo, pos, 1)).isFalse();
      assertThat(memo.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    memo.finishSearch(1);

    assertThat(memo.numLevelsForTesting()).isGreaterThan(1);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
    // Coarse tail checkpoints must have been retained (not deadlocked and dropped).
    memo.beginSearch(0, 1);
    boolean hitCoarse = false;
    for (int pos = 1024; pos < regionLength; pos += 1024) {
      if (seen(memo, pos, 1)) {
        hitCoarse = true;
        break;
      }
    }
    assertThat(hitCoarse).isTrue();
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
  }

  @Test
  void backwardCursorWithinSameBlockDoesNotLeakCommittedBytes() {
    long cap = 8_192;
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), 65_536, cap);
    memo.beginSearch(0, 0);
    for (int pos = 16; pos < 8_192; pos += 16) {
      seen(memo, pos, 1);
    }
    memo.finishSearch(1);
    assertThat(memo.numLevelsForTesting()).isGreaterThan(1);

    // Advance within block 0 to slot 16 (pos = 256), then move backward to slot 4 (pos = 64).
    memo.beginSearch(0, 256);
    memo.beginSearch(0, 64);
    assertThat(seen(memo, 128, 1)).isFalse();
    memo.finishSearch(65);

    memo.beginSearch(0, 65);
    assertThat(seen(memo, 128, 1)).isTrue();
    memo.finishSearch(66);

    // Advance past all recorded checkpoints (beyond 8_192) and verify committedBytes drops to 0.
    memo.beginSearch(0, 65_536);
    assertThat(memo.committedBytesForTesting()).isZero();
  }

  @Test
  void matcherEnforcesByteCapOnTwelveRepeatLengthsAndWideProgram() {
    long cap = 32_768;
    Pattern twelveRepeats =
        Pattern.compile(
            "(?:a{2})*z|(?:a{3})*y|(?:a{5})*x|(?:a{7})*w|(?:a{11})*v|(?:a{13})*u"
                + "|(?:a{17})*t|(?:a{19})*s|(?:a{23})*r|(?:a{29})*q|(?:a{31})*p|(?:a{37})*o|a");
    String repeatInput = "a".repeat(65_536);
    Matcher repeatMatcher = twelveRepeats.matcher(repeatInput);
    repeatMatcher.setFindTailMemoMaxBytesForTesting(cap);
    long peakRepeat = 0;
    int maxLevelsRepeat = 0;
    int repeatMatches = 0;
    while (repeatMatcher.find()) {
      repeatMatches++;
      FindTailMemo memo = repeatMatcher.findTailMemoForTesting();
      if (memo != null) {
        peakRepeat = Math.max(peakRepeat, memo.peakEstimatedBytes());
        maxLevelsRepeat = Math.max(maxLevelsRepeat, memo.numLevelsForTesting());
      }
    }
    assertThat(repeatMatches).isEqualTo(repeatInput.length());
    assertThat(maxLevelsRepeat).isGreaterThan(1);
    assertThat(peakRepeat).isPositive().isLessThanOrEqualTo(cap);

    Pattern wideProgram =
        Pattern.compile(
            "a(?:[a-y]{0,250}0|[a-y])*z|a|b{0,1000}c|d{0,1000}e|f{0,1000}g"
                + "|h{0,1000}i|j{0,1000}k|l{0,1000}m");
    String wideInput = "a".repeat(65_536);
    Matcher wideMatcher = wideProgram.matcher(wideInput);
    wideMatcher.setFindTailMemoMaxBytesForTesting(cap);
    long peakWide = 0;
    int maxLevelsWide = 0;
    int wideMatches = 0;
    while (wideMatcher.find()) {
      wideMatches++;
      FindTailMemo memo = wideMatcher.findTailMemoForTesting();
      if (memo != null) {
        peakWide = Math.max(peakWide, memo.peakEstimatedBytes());
        maxLevelsWide = Math.max(maxLevelsWide, memo.numLevelsForTesting());
      }
    }
    assertThat(wideMatches).isEqualTo(wideInput.length());
    assertThat(maxLevelsWide).isGreaterThan(1);
    assertThat(peakWide).isPositive().isLessThanOrEqualTo(cap);
  }

  private static boolean seen(FindTailMemo memo, int pos, int... instructions) {
    IntArrayList key = memo.key();
    for (int instruction : instructions) {
      key.add(instruction);
    }
    return memo.seen(pos);
  }
}

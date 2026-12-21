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
  void unusedGraphemeBranchesNeedNoIndexStorage() {
    long emptyScratch =
        new FindTailMemo(Pattern.compile("a").prog(), 1024).scratchBytesForTesting();
    for (String regex : new String[] {"a.*z|a|b\\X{1000}", "a.*z|a|b\\Xc{200}\\X"}) {
      Pattern pattern = Pattern.compile(regex);
      Prog program = pattern.nfaProg(pattern.prog());
      FindTailMemo memo = new FindTailMemo(program, 1024);
      assertThat(memo.scratchBytesForTesting()).isEqualTo(emptyScratch);
      for (int id = 0; id < program.size(); id++) {
        if (program.opCode(id) == InstOp.OP_GRAPHEME_CLUSTER) {
          assertThat(memo.graphemeStateId(id, 0)).isEqualTo(program.size());
          break;
        }
      }
      assertThat(memo.scratchBytesForTesting()).isGreaterThan(emptyScratch);
    }
  }

  @Test
  void graphemeIndexPreservesOrdinalsAcrossSparseAndDenseInstructionWords() {
    for (String regex :
        new String[] {"a{100}\\Xb{100}\\X", "(?:\\X{31}a\\X{32}b\\X{33}){4}", "\\X{1000}"}) {
      Pattern pattern = Pattern.compile(regex);
      Prog program = pattern.nfaProg(pattern.prog());
      FindTailMemo memo = new FindTailMemo(program, 1024);
      int ordinal = 0;
      int variants = 1 << GraphemeSupport.visitKeyVariantBits();
      for (int id = 0; id < program.size(); id++) {
        if (program.opCode(id) == InstOp.OP_GRAPHEME_CLUSTER) {
          for (int variant = 0; variant < variants; variant++) {
            assertThat(memo.graphemeStateId(id, variant))
                .isEqualTo(program.size() + ordinal * variants + variant);
          }
          ordinal++;
        }
      }
      assertThat(ordinal).isGreaterThan(1);
      // Two initially empty scratch lists plus at most two integers per instruction word.
      long emptyScratch =
          new FindTailMemo(Pattern.compile("a").prog(), 1024).scratchBytesForTesting();
      long words = (program.size() + 31L) / 32;
      assertThat(memo.scratchBytesForTesting()).isLessThanOrEqualTo(emptyScratch + 16 + 8 * words);
    }
  }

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
    long peakTotal = 0;
    for (int i = 0; i < 5; i++) {
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.end()).isEqualTo(i + 1);
      FindTailMemo memo = matcher.findTailMemoForTesting();
      if (memo != null) {
        peakTotal = Math.max(peakTotal, memo.totalEstimatedBytesForTesting());
      }
    }
    FindTailMemo memo = matcher.findTailMemoForTesting();
    assertThat(memo.usesInstructionFailures()).isTrue();
    assertThat(memo.stoppedEarly()).isTrue();
    assertThat(peakTotal).isPositive().isLessThanOrEqualTo(FindTailMemo.DEFAULT_MAX_BYTES);
  }

  @Test
  void graphemeAndLoopPatternsUseCompactPerStateProofsUnderCeiling() {
    Pattern loopAndGrapheme = Pattern.compile("(?:a?b?)+".repeat(520) + "z|a|\\Xz");
    Matcher m1 = loopAndGrapheme.matcher("a".repeat(192));
    int count1 = 0;
    long peak1 = 0;
    while (m1.find()) {
      count1++;
      FindTailMemo memo = m1.findTailMemoForTesting();
      if (memo != null) {
        assertThat(memo.usesInstructionFailures()).isTrue();
        peak1 = Math.max(peak1, memo.peakEstimatedBytes() + memo.scratchBytesForTesting());
      }
    }
    assertThat(count1).isEqualTo(192);
    assertThat(peak1).isPositive().isLessThanOrEqualTo(FindTailMemo.DEFAULT_MAX_BYTES);

    Pattern distinctPhasesWithGrapheme = Pattern.compile("(?:a{251})*z|(?:\\X)*y|a");
    Matcher m2 = distinctPhasesWithGrapheme.matcher("a".repeat(60_000));
    int count2 = 0;
    long peak2 = 0;
    while (m2.find()) {
      count2++;
      FindTailMemo memo = m2.findTailMemoForTesting();
      if (memo != null) {
        assertThat(memo.usesInstructionFailures()).isTrue();
        peak2 = Math.max(peak2, memo.peakEstimatedBytes() + memo.scratchBytesForTesting());
      }
    }
    assertThat(count2).isEqualTo(60_000);
    assertThat(peak2).isPositive().isLessThanOrEqualTo(FindTailMemo.DEFAULT_MAX_BYTES);
  }

  @Test
  void manyDistinctFrontiersAtCoarseBoundariesRemainReusable() {
    FindTailMemo memo = new FindTailMemo(altMatchProg(), 60_000);
    assertThat(memo.usesInstructionFailures()).isFalse();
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
  void slidingWindowAvoidsDoubleScanningAcrossBlockBoundary() {
    long cap = 16_384;
    FindTailMemo memo = new FindTailMemo(Pattern.compile("a.*z|a").prog(), 65_536, cap);
    memo.beginSearch(0, 0);
    for (int pos = 16; pos < 65_536; pos += 16) {
      seen(memo, pos, 1);
    }
    memo.finishSearch(1);
    assertThat(memo.numLevelsForTesting()).isGreaterThan(1);

    // Search starting on the last character of block 0 (1023) matches [1023, 1024) and scans
    // across block 1 to hit the coarse checkpoint at 2048. The sliding window retains the fine
    // checkpoints in [1040, 2016] so the next search at 1024 stops immediately at 1040.
    memo.beginSearch(0, 1023);
    assertThat(seen(memo, 1040, 1)).isFalse();
    assertThat(seen(memo, 2048, 1)).isTrue();
    memo.finishSearch(1024);

    memo.beginSearch(0, 1024);
    assertThat(seen(memo, 1040, 1)).isTrue();
    memo.finishSearch(1025);
    assertThat(memo.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
  }

  @Test
  void measuresFullMemoryIncludingScratchForOversizedAndManyKeyBudgets() {
    // Single oversized checkpoint exceeding the cap (full-frontier fallback): proof is retained
    // and scratchBytesForTesting captures the grown key buffer.
    long smallCap = 1_024;
    FindTailMemo oversized = new FindTailMemo(altMatchProg(), 16_384, smallCap);
    int[] bigKey = new int[512];
    for (int i = 0; i < bigKey.length; i++) {
      bigKey[i] = i + 1;
    }
    oversized.beginSearch(0, 0);
    assertThat(seen(oversized, 16, bigKey)).isFalse();
    oversized.finishSearch(1);
    assertThat(oversized.scratchBytesForTesting()).isGreaterThanOrEqualTo(512L * Integer.BYTES);
    assertThat(oversized.totalEstimatedBytesForTesting())
        .isEqualTo(oversized.estimatedBytes() + oversized.scratchBytesForTesting())
        .isGreaterThan(smallCap);
    oversized.beginSearch(0, 1);
    assertThat(seen(oversized, 16, bigKey)).isTrue();

    // Many smaller distinct keys filling the budget (full-frontier fallback): proofs are retained
    // past the cap so earlier keys remain reusable.
    FindTailMemo manyKeys = new FindTailMemo(altMatchProg(), 16_384, smallCap);
    for (int phase = 0; phase < 40; phase++) {
      manyKeys.beginSearch(0, phase);
      assertThat(seen(manyKeys, 1024, phase, 1, 2, 3, 4)).isFalse();
      manyKeys.finishSearch(phase + 1);
    }
    assertThat(manyKeys.totalEstimatedBytesForTesting()).isGreaterThan(smallCap);
    manyKeys.beginSearch(0, 41);
    assertThat(seen(manyKeys, 1024, 39, 1, 2, 3, 4)).isTrue();
  }

  @Test
  void graphemeBoundaryAtOffsetZeroAndSurrogatesRemainSound() {
    EnginePathOptions nfaOnly =
        EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build();
    // 1. Direct discriminative test for the \b{g} offset-0 guard: running at start=0 leaves the
    //    memo unpopulated (hasPositiveMatchStart == false), while start=1 populates it and start=2
    //    stops early on the cached proofs.
    Pattern bgPattern = Pattern.compile("(?:a|\\X)*\\b{g}z|a", 0, nfaOnly);
    String bgInput = "a".repeat(100);
    Prog bgProg = bgPattern.nfaProg(bgPattern.prog());
    FindTailMemo bgMemo = new FindTailMemo(bgProg, bgInput.length());
    StringInputScanner scanner = new StringInputScanner(bgInput);
    GraphemeSupport.Context gctx = GraphemeSupport.Context.create(scanner, true);
    EngineContext ctx0 =
        new EngineContext(
            scanner,
            0,
            bgInput.length(),
            bgInput.length(),
            0,
            0,
            bgInput.length(),
            bgInput.length(),
            0,
            bgInput.length(),
            gctx,
            -1);
    bgMemo.beginSearch(0, 0);
    int[] r0 =
        Nfa.getOrCreate(null, bgProg, ctx0, 2, false, false)
            .runSearch(false, Nfa.MatchKind.FIRST_MATCH, 1, bgInput.length(), null, bgMemo);
    assertThat(r0).containsExactly(0, 1);
    assertThat(bgMemo.committedBytesForTesting()).isZero();

    EngineContext ctx1 =
        new EngineContext(
            scanner,
            1,
            bgInput.length(),
            bgInput.length(),
            0,
            0,
            bgInput.length(),
            bgInput.length(),
            0,
            bgInput.length(),
            gctx,
            1);
    bgMemo.beginSearch(0, 1);
    int[] r1 =
        Nfa.getOrCreate(null, bgProg, ctx1, 2, false, false)
            .runSearch(false, Nfa.MatchKind.FIRST_MATCH, 1, bgInput.length(), null, bgMemo);
    assertThat(r1).containsExactly(1, 2);
    assertThat(bgMemo.committedBytesForTesting()).isPositive();

    EngineContext ctx2 =
        new EngineContext(
            scanner,
            2,
            bgInput.length(),
            bgInput.length(),
            0,
            0,
            bgInput.length(),
            bgInput.length(),
            0,
            bgInput.length(),
            gctx,
            2);
    bgMemo.beginSearch(0, 2);
    int[] r2 =
        Nfa.getOrCreate(null, bgProg, ctx2, 2, false, false)
            .runSearch(false, Nfa.MatchKind.FIRST_MATCH, 1, bgInput.length(), null, bgMemo);
    assertThat(r2).containsExactly(2, 3);
    assertThat(bgMemo.stoppedEarly()).isTrue();

    // 2. End-to-end Matcher.find() past FIND_LOOKAHEAD_LIMIT (64) across whole input, opaque
    //    region, and transparent region, verifying memo actually activates and matches JDK.
    String[] shortInputs = {
      "\uDC00\uD800" + "a".repeat(100) + "\uDC00\uD800", "\uD83D\uDE00a".repeat(60) + "z",
    };
    for (String regex : new String[] {"(?:a|\\X)*\\b{g}z|a", "(?:\\X)*z|a"}) {
      Pattern p = Pattern.compile(regex, 0, nfaOnly);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : shortInputs) {
        for (int mode = 0; mode < 3; mode++) {
          int rStart = mode == 0 ? 0 : 2;
          int rEnd = mode == 0 ? input.length() : input.length() - 2;
          Matcher memoMatcher = p.matcher(input).region(rStart, rEnd);
          java.util.regex.Matcher jdkMatcher = jdk.matcher(input).region(rStart, rEnd);
          if (mode == 2) {
            memoMatcher.useTransparentBounds(true);
            jdkMatcher.useTransparentBounds(true);
          }
          boolean stoppedEarly = false;
          while (memoMatcher.find()) {
            assertThat(jdkMatcher.find()).isTrue();
            assertThat(memoMatcher.start()).isEqualTo(jdkMatcher.start());
            assertThat(memoMatcher.end()).isEqualTo(jdkMatcher.end());
            FindTailMemo memo = memoMatcher.findTailMemoForTesting();
            if (memo != null && memo.stoppedEarly()) {
              stoppedEarly = true;
            }
          }
          assertThat(jdkMatcher.find()).isFalse();
          if (!input.endsWith("z")) {
            assertThat(stoppedEarly)
                .as("memo stopped early for %s mode=%d len=%d", regex, mode, input.length())
                .isTrue();
          }
        }
      }
      // 3. Sparse checkpoints (> DENSE_CHECKPOINT_LIMIT = 8,192) with surrogate pairs spanning
      //    16-unit boundaries (avoiding java.util.regex StackOverflowError on 9,000-char loops).
      String sparseSurrogates = "a\uD83D\uDE00".repeat(3_000);
      Matcher sparseMatcher = p.matcher(sparseSurrogates);
      int matchIdx = 0;
      boolean stoppedEarly = false;
      while (sparseMatcher.find()) {
        assertThat(sparseMatcher.start()).isEqualTo(matchIdx * 3);
        assertThat(sparseMatcher.end()).isEqualTo(matchIdx * 3 + 1);
        matchIdx++;
        FindTailMemo memo = sparseMatcher.findTailMemoForTesting();
        if (memo != null && memo.stoppedEarly()) {
          stoppedEarly = true;
        }
      }
      assertThat(matchIdx).isEqualTo(3_000);
      assertThat(stoppedEarly).isTrue();
    }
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
    assertThat(grapheme.usesInstructionFailures()).isTrue();
    grapheme.beginSearch(0, 0);
    for (int pos = 16; pos < 65_536; pos += 16) {
      assertThat(seen(grapheme, pos, 1, 2, 3)).isFalse();
      assertThat(grapheme.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    grapheme.finishSearch(1);
    assertThat(grapheme.numLevelsForTesting()).isGreaterThan(1);
    assertThat(grapheme.peakEstimatedBytes()).isLessThanOrEqualTo(cap);

    FindTailMemo frontier = new FindTailMemo(altMatchProg(), 65_536, cap);
    assertThat(frontier.usesInstructionFailures()).isFalse();
    frontier.beginSearch(0, 0);
    for (int pos = 16; pos < 65_536; pos += 16) {
      assertThat(seen(frontier, pos, 1, pos & 255, (pos >>> 4) & 255)).isFalse();
      assertThat(frontier.estimatedBytes()).isLessThanOrEqualTo(cap);
    }
    frontier.finishSearch(1);
    assertThat(frontier.numLevelsForTesting()).isGreaterThan(1);
    assertThat(frontier.peakEstimatedBytes()).isLessThanOrEqualTo(cap);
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

    // Advance within block 0 to slot 16 (pos = 256, window [256, 1280)), populate slot 68
    // (pos = 1088, ring index 4), then move backward to slot 4 (pos = 64, window [64, 1088)).
    // Rewinding must evict slot 68 cleanly without leaking committedBytes or colliding with slot 4.
    memo.beginSearch(0, 256);
    assertThat(seen(memo, 1088, 1)).isFalse();
    memo.finishSearch(257);
    memo.beginSearch(0, 257);
    assertThat(seen(memo, 1088, 1)).isTrue();
    memo.finishSearch(258);

    memo.beginSearch(0, 64);
    assertThat(seen(memo, 1088, 1)).isFalse();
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

  private static Prog altMatchProg() {
    Prog prog = new Prog();
    int fail = prog.allocInst();
    prog.mutableInst(fail).initFail();
    int match = prog.allocInst();
    prog.mutableInst(match).initMatch(0);
    int altMatch = prog.allocInst();
    Inst inst = prog.mutableInst(altMatch);
    inst.op = InstOp.ALT_MATCH;
    inst.opCode = InstOp.OP_ALT_MATCH;
    inst.out = match;
    inst.out1 = fail;
    prog.setStart(altMatch);
    prog.freeze();
    return prog;
  }

  private static boolean seen(FindTailMemo memo, int pos, int... instructions) {
    IntArrayList key = memo.key();
    for (int instruction : instructions) {
      key.add(instruction);
    }
    return memo.seen(pos);
  }
}

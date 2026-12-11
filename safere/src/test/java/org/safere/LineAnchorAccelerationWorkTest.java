// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Work-scaling, skip-efficiency, backoff, and honest-accounting tests for {@link
 * MultiAnchorDescriptor.StartPlan.LineAnchor} acceleration on String and UTF-8 inputs.
 */
@DisabledForCrosscheck("WorkCounter and acceleration policies are SafeRE implementation details")
@Tag("work-counter")
class LineAnchorAccelerationWorkTest {

  private static final int SPARSE_LINES = 512;
  private static final int MATCH_EVERY = 32;
  private static final int EXPECTED_SPARSE_MATCHES = SPARSE_LINES / MATCH_EVERY;

  @ParameterizedTest
  @CsvSource({
    "(?m)^\\[.*\\].*$,[tag] payload,plain log line with no match,false",
    "(?m)^\\[.*\\].*$,[tag] payload,plain log line with no match,true",
    "(?m)^ERROR:.*$,ERROR: disk full,INFO: healthy service request,false",
    "(?m)^ERROR:.*$,ERROR: disk full,INFO: healthy service request,true",
    "(?m)^From:.*,From: alice@example.com,Subject: weekly status update,false",
    "(?m)^From:.*,From: alice@example.com,Subject: weekly status update,true",
    "(?im)^ERROR:.*$,error: disk full,INFO: healthy service request,false",
    "(?im)^ERROR:.*$,error: disk full,INFO: healthy service request,true",
    "(?m)^[#;].*$,# config comment,key = value setting entry here,false",
    "(?m)^[#;].*$,# config comment,key = value setting entry here,true",
    "(?dm)^\\d{4}-.*$,2026-12-01 event,plain log line with no date,false",
    "(?dm)^\\d{4}-.*$,2026-12-01 event,plain log line with no date,true"
  })
  void sparseLineAnchoredPatternsBypassDfaOnNonMatchingLines(
      String regex, String matchLine, String missLine, boolean utf8) {
    Pattern pattern = Pattern.compile(regex);
    StringBuilder sb = new StringBuilder();
    String paddedMiss = missLine + " ".repeat(Math.max(0, 120 - missLine.length()));
    String paddedMatch = matchLine + " ".repeat(Math.max(0, 120 - matchLine.length()));
    for (int i = 0; i < SPARSE_LINES; i++) {
      sb.append(i % MATCH_EVERY == MATCH_EVERY - 1 ? paddedMatch : paddedMiss);
      sb.append(i % 2 == 0 ? "\n" : (regex.startsWith("(?dm)") ? "\n" : "\r\n"));
    }
    String input = sb.toString();
    byte[] utf8Bytes = input.getBytes(UTF_8);
    int inputLen = utf8 ? utf8Bytes.length : input.length();

    long dfaSteps =
        WorkCounter.countForwardDfaStepsForTesting(() -> {
          int matches =
              utf8
                  ? count(pattern.matcher(Utf8Input.validated(utf8Bytes)))
                  : count(pattern.matcher(input));
          assertThat(matches).isEqualTo(EXPECTED_SPARSE_MATCHES);
        });
    assertThat(dfaSteps)
        .as("Forward DFA steps for %s utf8=%s", regex, utf8)
        .isLessThan(inputLen / 5L);

    WorkCounter.StartAccelerationWork work =
        WorkCounter.countStartAccelerationForTesting(() -> {
          int matches =
              utf8
                  ? count(pattern.matcher(Utf8Input.validated(utf8Bytes)))
                  : count(pattern.matcher(input));
          assertThat(matches).isEqualTo(EXPECTED_SPARSE_MATCHES);
        });
    assertThat(work.calls()).as("%s utf8=%s %s", regex, utf8, work).isPositive();
    assertThat(work.skippedUnits())
        .as("%s utf8=%s %s", regex, utf8, work)
        .isGreaterThan(inputLen / 2L);
    assertThat(work.quarantines()).as("%s utf8=%s %s", regex, utf8, work).isZero();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void literalLineAnchorDoesNotDuplicateRejectScanOnNoMatch(boolean utf8) {
    String input = ("INFO: healthy service request " + "x".repeat(90) + "\n").repeat(512);
    Utf8Input utf8Input = Utf8Input.validated(input.getBytes(UTF_8));
    int inputLen = utf8 ? utf8Input.length() : input.length();

    for (String regex : List.of("(?m)^ERROR:.*$", "(?m)^\\[.*\\].*$")) {
      Pattern pattern = Pattern.compile(regex);
      long totalWork =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            boolean found = utf8 ? pattern.find(utf8Input) : pattern.matcher(input).find();
            assertThat(found).isFalse();
          });
      // One linear scan over the input (no redundant reject prefilter pass).
      assertThat(totalWork)
          .as("%s utf8=%s", regex, utf8)
          .isLessThanOrEqualTo(inputLen + inputLen / 5L + 64);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void denseInteriorFalseHitsStayStrictlyLinear(boolean utf8) {
    String longRepeat = "a".repeat(500);
    String multiLine = "a\nx".repeat(200);
    record AdversarialCase(String name, String regex, String input) {}
    List<AdversarialCase> cases =
        List.of(
            new AdversarialCase(
                "longRepeatDefault", "(?m)^" + longRepeat + "Z", "x" + "a".repeat(20_000)),
            new AdversarialCase(
                "longRepeatUnix", "(?dm)^" + longRepeat + "Z", "x" + "a".repeat(20_000)),
            new AdversarialCase(
                "multiLineOverlapDefault", "(?m)^" + multiLine + "Z", "xa\n".repeat(10_000)),
            new AdversarialCase(
                "multiLineOverlapUnix", "(?dm)^" + multiLine + "Z", "xa\n".repeat(10_000)),
            new AdversarialCase("singleBracketDefault", "(?m)^\\[x", "[".repeat(20_000)),
            new AdversarialCase("singleBracketUnix", "(?dm)^\\[x", "[".repeat(20_000)),
            new AdversarialCase("charClassDefault", "(?m)^[#;]x", "#".repeat(20_000)),
            new AdversarialCase("charClassUnix", "(?dm)^[#;]x", "#".repeat(20_000)),
            new AdversarialCase("poisonousDefault", "(?m)^aZ", "a".repeat(20_000)),
            new AdversarialCase("poisonousUnix", "(?dm)^aZ", "a".repeat(20_000)));

    for (AdversarialCase c : cases) {
      Pattern pattern = Pattern.compile(c.regex());
      byte[] utf8Bytes = c.input().getBytes(UTF_8);
      int inputLen = utf8 ? utf8Bytes.length : c.input().length();

      long totalWork =
          WorkCounter.countWithForwardDfaStepsForTesting(() -> {
            int matches =
                utf8
                    ? count(pattern.matcher(Utf8Input.validated(utf8Bytes)))
                    : count(pattern.matcher(c.input()));
            assertThat(matches).isZero();
          });
      assertThat(totalWork)
          .as("%s utf8=%s (len=%d)", c.name(), utf8, inputLen)
          .isLessThan(12L * inputLen);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "(?m)^a,a,false",
    "(?m)^a,a,true",
    "(?dm)^a,a,false",
    "(?dm)^a,a,true",
    "(?m)^\\[x,[x,false",
    "(?m)^\\[x,[x,true",
    "(?m)^[#;]x,#x,false",
    "(?m)^[#;]x,#x,true"
  })
  void denseMatchingLinesQuarantineAndRecoverOnSparseTail(
      String regex, String denseLine, boolean utf8) {
    Pattern pattern = Pattern.compile(regex);
    AcceleratorPolicy policy =
        utf8 ? pattern.utf8StartAccelerator().policy() : pattern.stringStartAccelerator().policy();

    int denseLines = 50_000;
    String dense = (denseLine + "\n").repeat(denseLines);
    // Outrun the 65536-unit max quarantine window and verify skipping resumes on sparse lines.
    int sparseLines = 512;
    String sparse = (denseLine + "\n" + "p".repeat(512) + "\n").repeat(sparseLines);

    // Dense matching lines trigger Matcher-level backoff quarantine across find() calls.
    Utf8Input denseUtf8 = Utf8Input.validated(dense.getBytes(UTF_8));
    WorkCounter.StartAccelerationWork denseWork =
        WorkCounter.countStartAccelerationForTesting(() -> {
          int matches = utf8 ? count(pattern.matcher(denseUtf8)) : count(pattern.matcher(dense));
          assertThat(matches).isEqualTo(denseLines);
        });
    assertThat(denseWork.calls())
        .as("%s utf8=%s dense %s", regex, utf8, denseWork)
        .isBetween(1L, denseLines / 100L);
    assertThat(denseWork.largestQuarantine())
        .as("%s utf8=%s dense %s", regex, utf8, denseWork)
        .isEqualTo(policy.maxQuarantineWindow());

    // A sparse tail after dense lines recovers skipping.
    String combined = dense + sparse;
    Utf8Input combinedUtf8 = Utf8Input.validated(combined.getBytes(UTF_8));
    int sparseLen = utf8 ? sparse.getBytes(UTF_8).length : sparse.length();
    WorkCounter.StartAccelerationWork combinedWork =
        WorkCounter.countStartAccelerationForTesting(() -> {
          int matches =
              utf8 ? count(pattern.matcher(combinedUtf8)) : count(pattern.matcher(combined));
          assertThat(matches).isEqualTo(denseLines + sparseLines);
        });
    assertThat(combinedWork.skippedUnits())
        .as("%s utf8=%s recovery %s", regex, utf8, combinedWork)
        .isGreaterThan(sparseLen / 2L);
  }

  @ParameterizedTest
  @CsvSource({
    "(?m)^a[^\\n;]*Z,a;,aZ,false",
    "(?m)^a[^\\n;]*Z,a;,aZ,true",
    "(?m)^\\[x[^\\n;]*Z,[x;,[xZ,false",
    "(?m)^\\[x[^\\n;]*Z,[x;,[xZ,true",
    "(?m)^[#;]x[^\\n;]*Z,#x;,#xZ,false",
    "(?m)^[#;]x[^\\n;]*Z,#x;,#xZ,true"
  })
  void denseNearMissLinesQuarantineInsideForwardSearchAndRecover(
      String regex, String denseMissLine, String tailMatch, boolean utf8) {
    Pattern pattern = Pattern.compile(regex);
    AcceleratorPolicy policy =
        utf8 ? pattern.utf8StartAccelerator().policy() : pattern.stringStartAccelerator().policy();

    int denseLines = 50_000;
    // Start with a non-matching line so the forward DFA enters its post-newline start state
    // (without BEGIN_TEXT), and follow each near-miss line with a blank line so the DFA hits a
    // self-loop in that start state and invokes fastForward() on dense lines.
    String dense = "x\n" + (denseMissLine + "\n\n").repeat(denseLines);
    String sparse = ("plain padding line " + "p".repeat(500) + "\n\n").repeat(512);

    Utf8Input denseUtf8 = Utf8Input.validated((dense + tailMatch).getBytes(UTF_8));
    WorkCounter.StartAccelerationWork denseWork =
        WorkCounter.countStartAccelerationForTesting(() -> {
          int matches =
              utf8 ? count(pattern.matcher(denseUtf8)) : count(pattern.matcher(dense + tailMatch));
          assertThat(matches).isEqualTo(1);
        });
    assertThat(denseWork.calls())
        .as("%s utf8=%s dense near-miss %s", regex, utf8, denseWork)
        .isBetween(1L, denseLines / 100L);
    assertThat(denseWork.quarantines())
        .as("%s utf8=%s dense near-miss %s", regex, utf8, denseWork)
        .isPositive();
    assertThat(denseWork.largestQuarantine())
        .as("%s utf8=%s dense near-miss %s", regex, utf8, denseWork)
        .isGreaterThanOrEqualTo(policy.initialQuarantineWindow());

    String combined = dense + sparse + tailMatch;
    Utf8Input combinedUtf8 = Utf8Input.validated(combined.getBytes(UTF_8));
    int sparseLen = utf8 ? sparse.getBytes(UTF_8).length : sparse.length();
    WorkCounter.StartAccelerationWork combinedWork =
        WorkCounter.countStartAccelerationForTesting(() -> {
          int matches =
              utf8 ? count(pattern.matcher(combinedUtf8)) : count(pattern.matcher(combined));
          assertThat(matches).isEqualTo(1);
        });
    assertThat(combinedWork.skippedUnits())
        .as("%s utf8=%s near-miss recovery %s", regex, utf8, combinedWork)
        .isGreaterThan(sparseLen / 2L);
  }

  @Test
  void workCounterAccountsHonestlyAcrossAllLineAnchorModes() {
    String payload = ("plain text line without hits " + "p".repeat(34) + "\n").repeat(64);
    int len = payload.length();
    String wrapped = "x" + payload + "y";
    StringRegionInputScanner region = new StringRegionInputScanner(wrapped, 1, 1 + len);
    byte[] bytes = payload.getBytes(UTF_8);
    Utf8InputScanner utf8 = new Utf8InputScanner(bytes);

    for (String regex :
        List.of(
            "(?m)^ERROR:.*$",
            "(?im)^ERROR:.*$",
            "(?m)^[#;].*$",
            "(?dm)^\\d{4}-.*$",
            "(?m)^\\d{4}-.*$")) {
      Pattern pattern = Pattern.compile(regex);
      StringStartAccelerator strAcc = pattern.stringStartAccelerator();
      Utf8StartAccelerator utf8Acc = pattern.utf8StartAccelerator();
      boolean unixLines = pattern.prog().lineStartUnixLines();

      long strWork =
          WorkCounter.countForTesting(() ->
              assertThat(StringStartAccelerator.findNextCandidate(strAcc, payload, 0, unixLines))
                  .isEqualTo(-1));
      long regionWork =
          WorkCounter.countForTesting(() ->
              assertThat(StringStartAccelerator.findNextCandidate(strAcc, region, 0, unixLines))
                  .isEqualTo(-1));
      long utf8Work =
          WorkCounter.countForTesting(() ->
              assertThat(Utf8StartAccelerator.findNextCandidate(utf8Acc, utf8, 0)).isEqualTo(-1));

      // Rare-char anchor search skips up to anchorOffset leading units that cannot hold the anchor.
      assertThat(strWork).as("String work for %s", regex).isBetween(len - 16L, 4L * len);
      assertThat(regionWork).as("Region work for %s", regex).isBetween(len - 16L, 4L * len);
      assertThat(utf8Work)
          .as("UTF-8 work for %s", regex)
          .isBetween(bytes.length - 16L, 4L * bytes.length);
    }
  }

  private static int count(Matcher matcher) {
    int n = 0;
    while (matcher.find()) {
      n++;
    }
    return n;
  }

  private static int count(Utf8Matcher matcher) {
    int n = 0;
    while (matcher.find()) {
      n++;
    }
    return n;
  }
}

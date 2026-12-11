// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.safere.MultiAnchorDescriptor.RejectPlan;
import org.safere.MultiAnchorDescriptor.StartPlan;

/**
 * Implementation tests for {@link StartPlan.LineAnchor} inner-plan extraction, String/UTF-8
 * accelerator parity, and equivalence against unaccelerated execution.
 */
@DisabledForCrosscheck("inspects internal StartPlan, StartAccelerator, and EnginePathOptions APIs")
class LineAnchorAccelerationTest {

  @Test
  void extractsExpectedInnerPlansPoliciesAndRejectDeduplication() {
    // Exact-case literals, including single non-ASCII runes and patterns with word boundaries,
    // attach a Literal inner plan and suppress duplicate reject prefilters.
    for (String regex :
        List.of("(?m)^ERROR:.*$", "(?m)^\\[.*$", "(?m)^From:.*", "(?m)^é.*", "(?m)^ERROR\\b.*")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.startPlan()).as(regex).isInstanceOf(StartPlan.LineAnchor.class);
      StartPlan.LineAnchor plan = (StartPlan.LineAnchor) pattern.startPlan();
      assertThat(plan.innerPlan()).as(regex).isInstanceOf(StartPlan.Literal.class);
      assertThat(((StartPlan.Literal) plan.innerPlan()).foldCase()).as(regex).isFalse();
      assertThat(pattern.multiAnchor().rejectPlan()).as(regex).isEqualTo(RejectPlan.None.INSTANCE);

      assertThat(pattern.stringStartAccelerator())
          .as("String accelerator for %s", regex)
          .isInstanceOf(StringStartAccelerator.LineAnchor.class);
      assertThat(pattern.stringStartAccelerator().policy())
          .as("String policy for %s", regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);

      assertThat(pattern.utf8StartAccelerator())
          .as("UTF-8 accelerator for %s", regex)
          .isInstanceOf(Utf8StartAccelerator.LineAnchor.class);
      assertThat(pattern.utf8StartAccelerator().policy())
          .as("UTF-8 policy for %s", regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);
    }

    // ASCII case-insensitive literals attach a folded Literal inner plan.
    Pattern ci = Pattern.compile("(?im)^ERROR:.*$");
    StartPlan.LineAnchor ciPlan = (StartPlan.LineAnchor) ci.startPlan();
    assertThat(ciPlan.innerPlan()).isEqualTo(new StartPlan.Literal("error", true));
    assertThat(ci.stringStartAccelerator().policy())
        .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);
    assertThat(ci.utf8StartAccelerator().policy()).isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);

    // Selective character classes attach a CharClass inner plan.
    for (String regex :
        List.of("(?m)^[#;].*$", "(?m)^(?:ERROR|WARN):.*$", "(?m)^[\\[\\uFF3B].*$", "(?m)^\\[+.*")) {
      Pattern pattern = Pattern.compile(regex);
      StartPlan.LineAnchor plan = (StartPlan.LineAnchor) pattern.startPlan();
      assertThat(plan.innerPlan()).as(regex).isInstanceOf(StartPlan.CharClass.class);
      assertThat(pattern.stringStartAccelerator())
          .as(regex)
          .isInstanceOf(StringStartAccelerator.LineAnchor.class);
      assertThat(pattern.stringStartAccelerator().policy())
          .as(regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_CHAR_CLASS);
      assertThat(pattern.utf8StartAccelerator())
          .as(regex)
          .isInstanceOf(Utf8StartAccelerator.LineAnchor.class);
      assertThat(pattern.utf8StartAccelerator().policy())
          .as(regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_CHAR_CLASS);
    }

    // Poisonous single characters, non-selective ASCII-filtered classes, and UNIX_LINES bare
    // anchors keep innerPlan == null so they step between line starts on both String and UTF-8.
    for (String regex : List.of("(?m)^a.*", "(?m)^\\d{4}-.*$", "(?m)^\\s+at\\s+\\w+", "(?dm)^")) {
      Pattern pattern = Pattern.compile(regex);
      StartPlan.LineAnchor plan = (StartPlan.LineAnchor) pattern.startPlan();
      assertThat(plan.innerPlan()).as(regex).isNull();
      assertThat(pattern.stringStartAccelerator())
          .as(regex)
          .isInstanceOf(StringStartAccelerator.LineAnchor.class);
      assertThat(pattern.stringStartAccelerator().policy())
          .as(regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR);
      assertThat(pattern.utf8StartAccelerator())
          .as(regex)
          .isInstanceOf(Utf8StartAccelerator.LineAnchor.class);
      assertThat(pattern.utf8StartAccelerator().policy())
          .as(regex)
          .isEqualTo(AcceleratorPolicy.LINE_ANCHOR);
    }

    // Default-mode bare/unfiltered line anchors without an inner plan or ASCII first-char filter
    // stay on String only, letting the UTF-8 DFA step through every line directly without churn.
    for (String regex : List.of("(?m)^.+$", "(?m)^\\p{L}+$", "(?m)^")) {
      Pattern pattern = Pattern.compile(regex);
      StartPlan.LineAnchor plan = (StartPlan.LineAnchor) pattern.startPlan();
      assertThat(plan.innerPlan()).as(regex).isNull();
      assertThat(pattern.stringStartAccelerator())
          .as(regex)
          .isInstanceOf(StringStartAccelerator.LineAnchor.class);
      assertThat(pattern.utf8StartAccelerator()).as(regex).isNull();
    }
  }

  @Test
  void retainsRequiredClassWhenWordBoundaryDisablesLineStartAcceleration() {
    for (String regex : List.of("(?m)^[#;]\\b.*", "(?dm)^[#;]\\B.*", "(?m)^[é;]\\b.*")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.stringStartAccelerator()).as(regex).isNull();
      assertThat(pattern.utf8StartAccelerator()).as(regex).isNull();
      assertThat(pattern.multiAnchor().rejectPlan())
          .as(regex)
          .isInstanceOf(RejectPlan.RequiredCharClass.class);
    }
  }

  @Test
  void retainsRequiredClassThatIsIndependentOfLeadingLiteral() {
    Pattern pattern = Pattern.compile("(?m)^\\[.*\\].*$");
    assertThat(pattern.stringStartAccelerator().policy())
        .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);
    assertThat(pattern.utf8StartAccelerator().policy())
        .isEqualTo(AcceleratorPolicy.LINE_ANCHOR_LITERAL);
    assertThat(pattern.multiAnchor().rejectPlan())
        .isInstanceOfSatisfying(
            RejectPlan.RequiredCharClass.class,
            required -> assertThat(required.scanInfo().contains(']')).isTrue());
  }

  @Test
  void utf8LineAnchorPropagatesUnixLinesAndDfaEnablesBothSubstrates() {
    Pattern unixFlag = Pattern.compile("^ERROR:.*", Pattern.MULTILINE | Pattern.UNIX_LINES);
    Pattern unixInline = Pattern.compile("(?dm)^\\d{4}-.*");
    Pattern defaultMode = Pattern.compile("(?m)^ERROR:.*");
    Pattern mixedMode = Pattern.compile("(?d)(?m)^a(?-d:^ERROR|foo)");

    assertThat(((Utf8StartAccelerator.LineAnchor) unixFlag.utf8StartAccelerator()).unixLines())
        .isTrue();
    assertThat(((Utf8StartAccelerator.LineAnchor) unixInline.utf8StartAccelerator()).unixLines())
        .isTrue();
    assertThat(((Utf8StartAccelerator.LineAnchor) defaultMode.utf8StartAccelerator()).unixLines())
        .isFalse();
    assertThat(((Utf8StartAccelerator.LineAnchor) mixedMode.utf8StartAccelerator()).unixLines())
        .isFalse();

    Dfa dfa = defaultMode.forwardFirstMatchDfa();
    assertThat(dfa.hasStartAcceleration(new StringInputScanner("ERROR: x"))).isTrue();
    assertThat(dfa.hasStartAcceleration(new Utf8InputScanner("ERROR: x".getBytes(UTF_8)))).isTrue();
  }

  @Test
  void stringRegionAndUtf8LineAnchorAcceleratorsProduceIdenticalCandidates() {
    List<String> regexes =
        List.of(
            "(?m)^ERROR:.*$",
            "(?dm)^ERROR:.*$",
            "(?im)^ERROR:.*$",
            "(?m)^\\[.*\\]$",
            "(?m)^[#;].*$",
            "(?m)^[\\[\\uFF3B].*$",
            "(?m)^é.*",
            "(?m)^\\d{4}-.*$",
            "(?dm)^\\d{4}-.*$",
            "(?m)^a.*",
            "(?dm)^");
    List<String> inputs =
        List.of(
            "",
            "\n",
            "\r\n",
            "xERROR:1\nERROR:2\r\nERROR:3\rERROR:4\u0085ERROR:5\u2028ERROR:6\u2029ERROR:7\n",
            "x" + "ERROR:".repeat(10) + "\nERROR: after dense\r\n" + "[".repeat(12) + "\n[ok]\n",
            "x" + "#".repeat(12) + "\n#h\r;s\u0085\uFF3Bf\u2028é1\u20292026-x\na1\n",
            "ééé\r\n2026-01\nplain\r2026-02\n",
            "no terminators at all with ERROR: and [ and # and é and 2026-");

    for (String regex : regexes) {
      Pattern pattern = Pattern.compile(regex);
      StringStartAccelerator strAcc = pattern.stringStartAccelerator();
      Utf8StartAccelerator utf8Acc = pattern.utf8StartAccelerator();
      boolean unixLines = pattern.prog().lineStartUnixLines();
      assertThat(strAcc).isInstanceOf(StringStartAccelerator.LineAnchor.class);
      assertThat(utf8Acc).isInstanceOf(Utf8StartAccelerator.LineAnchor.class);

      for (String input : inputs) {
        // Wrap input with hidden line terminators outside the opaque region/slice boundaries:
        // neither StringRegionInputScanner nor sliced Utf8InputScanner may peek outside.
        String wrapped = "\n\r" + input + "\n\r";
        int regionStart = 2;
        int regionEnd = regionStart + input.length();
        StringRegionInputScanner region =
            new StringRegionInputScanner(wrapped, regionStart, regionEnd);

        byte[] wrappedBytes = wrapped.getBytes(UTF_8);
        int sliceOffset = "\n\r".getBytes(UTF_8).length;
        int sliceLen = input.getBytes(UTF_8).length;
        Utf8InputScanner slicedUtf8 = new Utf8InputScanner(wrappedBytes, sliceOffset, sliceLen);

        List<Integer> strCandidates = collectStringCandidates(strAcc, input, unixLines);
        List<Integer> regionCandidates = collectRegionCandidates(strAcc, region, unixLines);
        List<Integer> utf8Candidates = collectUtf8Candidates(utf8Acc, slicedUtf8);
        List<Integer> expectedUtf8 =
            strCandidates.stream().map(c -> input.substring(0, c).getBytes(UTF_8).length).toList();

        assertThat(regionCandidates)
            .as("region vs String for %s on %s", regex, input)
            .isEqualTo(strCandidates);
        assertThat(utf8Candidates)
            .as("UTF-8 vs String for %s on %s", regex, input)
            .isEqualTo(expectedUtf8);
      }
    }
  }

  @Test
  void acceleratedMatchesUnacceleratedAcrossAllEntryPoints() {
    EnginePathOptions noAccel = EnginePathOptions.builder().startAcceleration(false).build();
    List<String> regexes =
        List.of(
            "(?m)^ERROR:.*$",
            "(?dm)^ERROR:.*$",
            "(?im)^ERROR:.*$",
            "(?m)^\\[.*\\].*$",
            "(?m)^[#;].*$",
            "(?m)^(?:ERROR|WARN):.*$",
            "(?m)^é.*",
            "(?m)^\\d{4}-.*$",
            "(?dm)^\\d{4}-.*$",
            "(?m)^a.*",
            "(?m)^ERROR\\b.*",
            "(?m)^");
    List<String> inputs =
        List.of(
            "",
            "ERROR: solo",
            "x"
                + "ERROR:".repeat(16)
                + "\nERROR: after\r\n"
                + "[".repeat(20)
                + "\n[x] y\r#z\u0085é1\u20282026-01\u2029a\n",
            "a\n".repeat(64),
            "no match\r\n".repeat(32));

    for (String regex : regexes) {
      Pattern accelerated = Pattern.compile(regex);
      Pattern control = Pattern.compile(regex, 0, noAccel);
      for (String input : inputs) {
        assertThat(findAll(accelerated.matcher(input)))
            .as("String find %s", regex)
            .isEqualTo(findAll(control.matcher(input)));
        assertThat(accelerated.asPredicate().test(input))
            .as("asPredicate %s", regex)
            .isEqualTo(control.asPredicate().test(input));
        assertThat(accelerated.matcher(input).replaceAll("R"))
            .as("replaceAll %s", regex)
            .isEqualTo(control.matcher(input).replaceAll("R"));

        Utf8Input utf8 = Utf8Input.validated(input.getBytes(UTF_8));
        assertThat(accelerated.find(utf8)).as("UTF-8 find %s", regex).isEqualTo(control.find(utf8));
        assertThat(findAllUtf8(accelerated.matcher(utf8)))
            .as("UTF-8 matcher %s", regex)
            .isEqualTo(findAllUtf8(control.matcher(utf8)));
      }
    }
  }

  @Test
  void utf8InternalMatcherRegionBoundsAndFindFromOffsetMatchUnaccelerated() {
    EnginePathOptions noAccel = EnginePathOptions.builder().startAcceleration(false).build();
    List<String> regexes =
        List.of("(?m)^ERROR:.*$", "(?dm)^ERROR:.*$", "(?m)^[#;].*$", "(?dm)^\\d{4}-.*$", "(?m)^");
    String input = "a\r\nERROR: one\r#two\u00852026-01\u2028ERROR: three\r\n";
    byte[] bytes = input.getBytes(UTF_8);
    int[][] regions = {{0, input.length()}, {2, input.length() - 2}, {3, input.length() - 1}};

    for (String regex : regexes) {
      Pattern accelerated = Pattern.compile(regex);
      Pattern control = Pattern.compile(regex, 0, noAccel);
      for (int[] r : regions) {
        int bStart = input.substring(0, r[0]).getBytes(UTF_8).length;
        int bEnd = input.substring(0, r[1]).getBytes(UTF_8).length;
        for (boolean anchoring : new boolean[] {false, true}) {
          for (boolean transparent : new boolean[] {false, true}) {
            Matcher actual =
                new Matcher(accelerated, new Utf8InputScanner(bytes))
                    .region(bStart, bEnd)
                    .useAnchoringBounds(anchoring)
                    .useTransparentBounds(transparent);
            Matcher expected =
                new Matcher(control, new Utf8InputScanner(bytes))
                    .region(bStart, bEnd)
                    .useAnchoringBounds(anchoring)
                    .useTransparentBounds(transparent);
            assertThat(findAll(actual))
                .as(
                    "UTF-8 region %s [%d,%d) anchoring=%s transparent=%s",
                    regex, r[0], r[1], anchoring, transparent)
                .usingRecursiveComparison()
                .isEqualTo(findAll(expected));
          }
        }
      }

      Matcher actualOffset = new Matcher(accelerated, new Utf8InputScanner(bytes));
      Matcher expectedOffset = new Matcher(control, new Utf8InputScanner(bytes));
      for (int charOff = 0; charOff <= input.length(); charOff++) {
        int bOff = input.substring(0, charOff).getBytes(UTF_8).length;
        boolean expFound = expectedOffset.find(bOff);
        boolean actFound = actualOffset.find(bOff);
        assertThat(actFound).as("UTF-8 find(%d) %s", bOff, regex).isEqualTo(expFound);
        if (expFound) {
          assertThat(actualOffset.start()).isEqualTo(expectedOffset.start());
          assertThat(actualOffset.end()).isEqualTo(expectedOffset.end());
        }
      }
    }
  }

  private static List<Integer> collectStringCandidates(
      StringStartAccelerator acc, String text, boolean unixLines) {
    List<Integer> out = new ArrayList<>();
    int pos = 0;
    while (pos < text.length()) {
      int candidate = StringStartAccelerator.findNextCandidate(acc, text, pos, unixLines);
      if (candidate < 0) {
        break;
      }
      out.add(candidate);
      pos = candidate + Character.charCount(text.codePointAt(candidate));
    }
    return out;
  }

  private static List<Integer> collectRegionCandidates(
      StringStartAccelerator acc, StringRegionInputScanner region, boolean unixLines) {
    List<Integer> out = new ArrayList<>();
    int pos = 0;
    while (pos < region.length()) {
      int candidate = StringStartAccelerator.findNextCandidate(acc, region, pos, unixLines);
      if (candidate < 0) {
        break;
      }
      out.add(candidate);
      pos = candidate + Character.charCount(Character.codePointAt(region, candidate));
    }
    return out;
  }

  private static List<Integer> collectUtf8Candidates(
      Utf8StartAccelerator acc, Utf8InputScanner scanner) {
    List<Integer> out = new ArrayList<>();
    int pos = 0;
    while (pos < scanner.length()) {
      int candidate = Utf8StartAccelerator.findNextCandidate(acc, scanner, pos);
      if (candidate < 0) {
        break;
      }
      out.add(candidate);
      pos = InputScanner.position(scanner.decodeForward(candidate));
    }
    return out;
  }

  private record Span(int start, int end) {}

  private static List<Span> findAll(Matcher matcher) {
    List<Span> spans = new ArrayList<>();
    while (matcher.find()) {
      spans.add(new Span(matcher.start(), matcher.end()));
    }
    return spans;
  }

  private static List<Span> findAllUtf8(Utf8Matcher matcher) {
    List<Span> spans = new ArrayList<>();
    while (matcher.find()) {
      spans.add(new Span(matcher.start(), matcher.end()));
    }
    return spans;
  }
}

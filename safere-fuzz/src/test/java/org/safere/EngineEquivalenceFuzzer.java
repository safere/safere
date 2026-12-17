// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/** Engine equivalence over a small grammar, Unicode subjects and bounded find sequences. */
public final class EngineEquivalenceFuzzer {
  private static final EnginePathOptions NFA_ONLY =
      EnginePathOptions.builder()
          .literalFastPaths(false)
          .charClassMatchFastPaths(false)
          .charClassReplacementFastPath(false)
          .keywordAlternationFastPath(false)
          .startAcceleration(false)
          .shiftDfa(false)
          .onePass(false)
          .dfa(false)
          .reverseDfa(false)
          .startRegister(false)
          .bitState(false)
          .lazyCaptureExtraction(false)
          .fixedOffsetCaptures(false)
          .build();

  static final List<EnginePathOptions> PATHS =
      List.of(
          EnginePathOptions.allEnabled(),
          EnginePathOptions.builder().fixedOffsetCaptures(false).build(),
          EnginePathOptions.builder().startRegister(false).build(),
          EnginePathOptions.builder().startAcceleration(false).build(),
          options(true, true, true),
          options(false, true, false),
          options(false, false, true),
          NFA_ONLY);

  /**
   * Input-length cutoffs in plan selection: inner-literal and SWAR/vector windows (64), OnePass and
   * BitState windows and start-register handoff (256), capture-demand routing and literal-first
   * starts (512), and reverse-first, start-register and vector class windows (1,024).
   */
  static final int[] THRESHOLDS = {64, 256, 512, 1024};

  /** One in this many inputs also runs the threshold lane, to keep exec/s close to short inputs. */
  static final int THRESHOLD_LANE_SAMPLE = 16;

  /**
   * The threshold lane compares the default plan, and the default plan without the start register
   * (which hands off at 256 and 1,024 units), against the NFA-only path. Long inputs make the
   * forced single-engine paths in {@link #PATHS} too slow for every lane input.
   */
  private static final List<EnginePathOptions> THRESHOLD_PATHS =
      List.of(
          EnginePathOptions.allEnabled(), EnginePathOptions.builder().startRegister(false).build());

  /** Regex shapes whose plans depend on input length; {@code %s} is the needle. */
  static final List<String> THRESHOLD_SHAPES =
      List.of(
          "%s",
          "[ab]*%s",
          "(\\w+)%s",
          "^([ab]*)%s",
          // Non-fixed-offset capture so group 1 still triggers the 512 capture-demand cutoff.
          "^([ab]*)x*%s",
          "^[aé😀]*%s$",
          "(a+|é)(%s)",
          "\\w+%s\\d*",
          "%s[a-z]*",
          ".*%s$",
          "(%s)\\z",
          "%s|é😀",
          "(?m)^\\w*%s");

  static final List<String> THRESHOLD_NEEDLES = List.of("marker", "zq", "é😀", "a\\nb");

  @FuzzTest(maxDuration = "30s")
  void engines(FuzzedDataProvider data) {
    fuzzerTestOneInput(data);
  }

  /** Shared local and standalone entry point. */
  public static void fuzzerTestOneInput(FuzzedDataProvider data) {
    // Keep surrogate AST runes distinct from supplementary characters in literal plans (#1043).
    String high = "\\x{" + Integer.toHexString(data.consumeInt(0xD800, 0xDBFF)) + "}";
    String low = "\\x{" + Integer.toHexString(data.consumeInt(0xDC00, 0xDFFF)) + "}";
    String atom =
        data.pickValue(
            List.of(
                "a",
                ".",
                "[ab]",
                "[^a]",
                "é",
                "😀",
                high,
                low,
                high + low,
                high + "(?:" + low + ")"));
    String boundaryAtom =
        data.pickValue(List.of(atom, "\\p{Cs}", "\\p{So}", "[\\uDC00-\\uDFFF]", "\\uDC4D"));
    String leadingRepeat =
        boundaryAtom + data.pickValue(List.of("*", "*?", "+", "+?", "?", "??", "{0,2}", "{1,2}?"));
    String suffix = data.pickValue(List.of("[ab]", "a", "(a|b)"));
    String regex =
        data.pickValue(
            List.of(
                atom,
                atom + "|",
                "(?:" + atom + ")+",
                "(" + atom + ")?b",
                "(" + atom + ")" + suffix,
                "a(" + atom + "+)b",
                "(" + atom + "|" + atom + atom + ")",
                "(" + atom + "+?)",
                "^" + atom + "+$",
                "a" + atom + "b",
                "(?iu)k" + atom,
                ".*" + atom + "$",
                "(?:" + atom + "|banana)",
                boundaryAtom + "\\b{g}",
                "(" + boundaryAtom + ")(\\b{g})",
                "\\b{g}(" + boundaryAtom + ")",
                leadingRepeat + suffix + "\\b{g}",
                leadingRepeat,
                "(" + leadingRepeat + ")(" + suffix + ")(\\b{g})",
                "(?:(" + boundaryAtom + ")\\b{g}|(a))"));
    StringBuilder input = new StringBuilder();
    int length = data.consumeInt(0, 32);
    for (int i = 0; i < length; i++) {
      input.append(
          data.pickValue(
              List.of(
                  "a", "b", "?", "é", "中", "😀", "👍", "\ud800", "\udc00", "\uDC4D", "\uDBFB",
                  "\uDDBD", "\n", "\u0301")));
    }
    check(regex, input.toString(), data.consumeInt(0, input.length()));
    int start = data.consumeInt(0, input.length());
    int end = data.consumeInt(start, input.length());
    checkRegion(regex, input.toString(), start, end, data.consumeBoolean(), data.consumeBoolean());
    if (data.consumeBoolean()) {
      checkWideLeadingGraphemeExpansion(data);
    }
    if (data.consumeBoolean()) {
      checkWideLeadingExistence(data);
    }
    // An exhausted provider returns the minimum, so only explicit bytes select the lane.
    if (data.consumeInt(1, THRESHOLD_LANE_SAMPLE) == THRESHOLD_LANE_SAMPLE) {
      checkThresholdLane(data);
    }
  }

  private static void checkThresholdLane(FuzzedDataProvider data) {
    int length = data.pickValue(THRESHOLDS) + data.consumeInt(-2, 2);
    String needle = data.pickValue(THRESHOLD_NEEDLES);
    String regex = String.format(Locale.ROOT, data.pickValue(THRESHOLD_SHAPES), needle);
    String filler = data.pickValue(List.of("a", "ab", "é", "😀", "x", "a\n", "\r\n"));
    String literal = data.consumeBoolean() ? unescapedNeedle(needle) : "";
    String input =
        thresholdInput(length, filler, literal, data.consumeInt(0, 2), data.consumeBoolean());
    check(regex, input, 0, THRESHOLD_PATHS);
  }

  /**
   * Returns an input of exactly {@code length} UTF-8 bytes or UTF-16 units, with {@code literal} at
   * the start, middle or end. ASCII padding fills any remainder left by multibyte filler.
   */
  static String thresholdInput(
      int length, String filler, String literal, int placement, boolean utf8) {
    int fillerWidth = utf8 ? filler.getBytes(StandardCharsets.UTF_8).length : filler.length();
    int literalWidth = utf8 ? literal.getBytes(StandardCharsets.UTF_8).length : literal.length();
    int padding = length - literalWidth;
    int repetitions = padding / fillerWidth;
    int prefixRepetitions =
        switch (placement) {
          case 0 -> 0;
          case 1 -> repetitions / 2;
          default -> repetitions;
        };
    String prefix = filler.repeat(prefixRepetitions);
    String suffix = filler.repeat(repetitions - prefixRepetitions);
    String remainder = "x".repeat(padding % fillerWidth);
    return placement == 2 ? prefix + remainder + literal : prefix + literal + suffix + remainder;
  }

  static String unescapedNeedle(String needle) {
    return needle.replace("\\n", "\n");
  }

  private static void checkWideLeadingExistence(FuzzedDataProvider data) {
    String leading =
        data.pickValue(List.of(".*", ".*?", "[^;]*", "[^😀]*", ".+", ".{0,3}", "^.*", "\\b.*"));
    String literal = data.pickValue(List.of("error", "stop", "marker"));
    String tail = data.pickValue(List.of(": \\w+", ": \\d+", ": [a-z]+\\b", ": \\w+$"));
    String separator = data.pickValue(List.of("\n", "\r\n", "\u0085", "\u2028", ";", "😀"));
    String padding = "abcdefghijklmnopqrstuvwxyz".repeat(data.consumeInt(0, 32));
    String rejected = literal + ": -" + separator;
    String input =
        padding
            + rejected.repeat(data.consumeInt(0, 8))
            + literal
            + ": "
            + data.pickValue(List.of("disk", "42", "é", "-"));
    check(leading + literal + tail, input, 0);
  }

  private static void checkWideLeadingGraphemeExpansion(FuzzedDataProvider data) {
    String delimiter = data.pickValue(List.of("😀", "🧪", "👍"));
    String repetition = data.pickValue(List.of("+", "+?", "{1,3}"));
    String literal = data.pickValue(List.of("error", "stop", "marker"));
    String cluster = data.pickValue(List.of("!", "e\u0301", "👩‍💻"));
    String regex = "([^" + delimiter + "]" + repetition + ")" + literal + "\\X";
    String input = "p".repeat(data.consumeInt(256, 320)) + delimiter + literal + cluster;
    // String grapheme programs can start at a low surrogate; UTF-8 cannot represent that start.
    EnginePathOptions canonical = NFA_ONLY;
    List<String> expected = trace(coldCaptureIsolatedSupplier(regex, canonical), input, 0);
    for (EnginePathOptions path : PATHS) {
      Supplier<Pattern> cold = coldCaptureIsolatedSupplier(regex, path);
      assertThat(trace(cold, input, 0)).isEqualTo(expected);
      Pattern warm = cold.get();
      if (warm.numGroups() > 0) {
        warmUp(warm, input);
        assertThat(trace(() -> warm, input, 0)).isEqualTo(expected);
      }
    }
  }

  static void check(String regex, String input, int start) {
    check(regex, input, start, PATHS);
  }

  private static void check(String regex, String input, int start, List<EnginePathOptions> paths) {
    EnginePathOptions canonical = NFA_ONLY;
    Supplier<Pattern> canonicalCold = coldCaptureIsolatedSupplier(regex, canonical);
    List<String> expected = trace(canonicalCold, input, start);
    List<String> expectedGroupZero = groupZeroFindTrace(canonicalCold.get(), input, start);
    List<List<String>> expectedSplits = splitTrace(canonicalCold, input);
    List<String> expectedUtf8 = validScalars(input) ? utf8Trace(canonicalCold, input) : null;
    List<String> expectedUtf8GroupZero =
        expectedUtf8 == null ? null : utf8GroupZeroFindTrace(canonicalCold.get(), input);
    Utf8Input utf8Input =
        expectedUtf8 == null ? null : Utf8Input.validated(input.getBytes(StandardCharsets.UTF_8));
    boolean expectedUtf8Find = utf8Input != null && canonicalCold.get().matcher(utf8Input).find();
    for (EnginePathOptions path : paths) {
      Pattern[] latest = {null};
      Supplier<Pattern> cold = coldCaptureIsolatedSupplier(regex, path, latest);
      checkWithPatterns(
          "cold",
          regex,
          input,
          start,
          path,
          cold,
          expected,
          expectedGroupZero,
          expectedSplits,
          expectedUtf8,
          expectedUtf8GroupZero,
          utf8Input,
          expectedUtf8Find);

      Pattern warm = latest[0];
      if (warm.numGroups() > 0) {
        warmUp(warm, input);
        checkWithPatterns(
            "warm",
            regex,
            input,
            start,
            path,
            () -> warm,
            expected,
            expectedGroupZero,
            expectedSplits,
            expectedUtf8,
            expectedUtf8GroupZero,
            utf8Input,
            expectedUtf8Find);
      }
    }
  }

  private static void checkWithPatterns(
      String mode,
      String regex,
      String input,
      int start,
      EnginePathOptions path,
      Supplier<Pattern> patterns,
      List<String> expected,
      List<String> expectedGroupZero,
      List<List<String>> expectedSplits,
      List<String> expectedUtf8,
      List<String> expectedUtf8GroupZero,
      Utf8Input utf8Input,
      boolean expectedUtf8Find) {
    assertThat(trace(patterns, input, start))
        .as("[%s] %s on %s at %s via %s", mode, regex, escaped(input), start, path)
        .isEqualTo(expected);
    assertThat(groupZeroFindTrace(patterns.get(), input, start))
        .as("[%s] group-0 %s on %s at %s via %s", mode, regex, escaped(input), start, path)
        .isEqualTo(expectedGroupZero);
    assertThat(splitTrace(patterns, input))
        .as("[%s] split %s on %s via %s", mode, regex, escaped(input), path)
        .isEqualTo(expectedSplits);
    if (expectedUtf8 != null) {
      assertThat(patterns.get().find(utf8Input))
          .as("[%s] UTF-8 existence /%s/ on %s via %s", mode, regex, escaped(input), path)
          .isEqualTo(expectedUtf8Find);
      assertThat(utf8GroupZeroFindTrace(patterns.get(), input))
          .as("[%s] UTF-8 group-0 %s on %s via %s", mode, regex, escaped(input), path)
          .isEqualTo(expectedUtf8GroupZero);
      List<String> utf8 = utf8Trace(patterns, input);
      assertThat(utf8)
          .as("[%s] UTF-8 %s on %s via %s", mode, regex, escaped(input), path)
          .isEqualTo(expectedUtf8);
      // Empty-match continuation advances by UTF-16 unit versus UTF-8 code point.
      // Fresh matches/lookingAt and the first find start at equivalent positions.
      assertThat(utf8.subList(0, 3)).isEqualTo(trace(patterns, input, 0).subList(0, 3));
    }
  }

  static void checkRegion(
      String regex, String input, int start, int end, boolean transparent, boolean anchoring) {
    EnginePathOptions canonical = NFA_ONLY;
    List<String> expected =
        regionTrace(
            coldCaptureIsolatedSupplier(regex, canonical),
            input,
            start,
            end,
            transparent,
            anchoring);
    for (EnginePathOptions path : PATHS) {
      Pattern[] latest = {null};
      assertThat(
              regionTrace(
                  coldCaptureIsolatedSupplier(regex, path, latest),
                  input,
                  start,
                  end,
                  transparent,
                  anchoring))
          .as(
              "[cold] %s on %s region [%s,%s), transparent=%s, anchoring=%s via %s",
              regex, escaped(input), start, end, transparent, anchoring, path)
          .isEqualTo(expected);
      Pattern warm = latest[0];
      if (warm.numGroups() > 0) {
        warm.recordInnerCaptureAccess();
        assertThat(regionTrace(() -> warm, input, start, end, transparent, anchoring))
            .as(
                "[warm] %s on %s region [%s,%s), transparent=%s, anchoring=%s via %s",
                regex, escaped(input), start, end, transparent, anchoring, path)
            .isEqualTo(expected);
      }
    }
  }

  private static Supplier<Pattern> coldCaptureIsolatedSupplier(
      String regex, EnginePathOptions path) {
    return coldCaptureIsolatedSupplier(regex, path, new Pattern[] {null});
  }

  private static Supplier<Pattern> coldCaptureIsolatedSupplier(
      String regex, EnginePathOptions path, Pattern[] current) {
    return () -> {
      if (current[0] == null || current[0].innerCapturesObserved()) {
        current[0] = Pattern.compile(regex, 0, path);
      }
      return current[0];
    };
  }

  private static void warmUp(Pattern pattern, String input) {
    if (pattern.numGroups() > 0) {
      Matcher matcher = pattern.matcher(input);
      if (matcher.find()) {
        matcher.group(1);
      }
      if (!pattern.innerCapturesObserved()) {
        pattern.recordInnerCaptureAccess();
      }
    }
  }

  private static EnginePathOptions options(boolean onePass, boolean dfa, boolean bitState) {
    return EnginePathOptions.builder()
        .literalFastPaths(false)
        .charClassMatchFastPaths(false)
        .keywordAlternationFastPath(false)
        .startAcceleration(false)
        .shiftDfa(false)
        .onePass(onePass)
        .dfa(dfa)
        .bitState(bitState)
        .build();
  }

  private static List<String> trace(Supplier<Pattern> patterns, String input, int start) {
    List<String> result = new ArrayList<>();
    Matcher matchesMatcher = patterns.get().matcher(input);
    result.add(snapshot(matchesMatcher.matches(), matchesMatcher));
    Matcher lookingAtMatcher = patterns.get().matcher(input);
    result.add(snapshot(lookingAtMatcher.lookingAt(), lookingAtMatcher));
    Matcher findMatcher = patterns.get().matcher(input);
    boolean found = findMatcher.find(start);
    for (int count = 0; count <= input.length() + 1; count++) {
      result.add(snapshot(found, findMatcher));
      if (!found) {
        return result;
      }
      found = findMatcher.find();
    }
    throw new AssertionError("unbounded find sequence");
  }

  private static List<String> groupZeroFindTrace(Pattern pattern, String input, int start) {
    Matcher matcher = pattern.matcher(input);
    List<String> result = new ArrayList<>();
    boolean found = matcher.find(start);
    for (int count = 0; count <= input.length() + 1; count++) {
      result.add(groupZeroSnapshot(found, matcher));
      if (!found) {
        return result;
      }
      found = matcher.find();
    }
    throw new AssertionError("unbounded group-0 find sequence");
  }

  private static List<List<String>> splitTrace(Supplier<Pattern> patterns, String input) {
    return List.of(
        Arrays.asList(patterns.get().split(input)),
        Arrays.asList(patterns.get().split(input, -1)),
        Arrays.asList(patterns.get().splitWithDelimiters(input, -1)),
        patterns.get().splitAsStream(input).toList());
  }

  private static String groupZeroSnapshot(boolean found, Matcher matcher) {
    if (!found) {
      return "false";
    }
    return "true|" + matcher.start() + ":" + matcher.end() + ":" + escaped(matcher.group());
  }

  private static String snapshot(boolean found, Matcher matcher) {
    StringBuilder value = new StringBuilder(Boolean.toString(found));
    if (found)
      for (int g = 0; g <= matcher.groupCount(); g++) {
        value
            .append('|')
            .append(matcher.start(g))
            .append(':')
            .append(matcher.end(g))
            .append(':')
            .append(escaped(matcher.group(g)));
      }
    return value.toString();
  }

  private static List<String> regionTrace(
      Supplier<Pattern> patterns,
      String input,
      int start,
      int end,
      boolean transparent,
      boolean anchoring) {
    List<String> result = new ArrayList<>();
    Matcher matchesMatcher =
        patterns
            .get()
            .matcher(input)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring)
            .region(start, end);
    result.add(snapshot(matchesMatcher.matches(), matchesMatcher));
    Matcher lookingAtMatcher =
        patterns
            .get()
            .matcher(input)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring)
            .region(start, end);
    result.add(snapshot(lookingAtMatcher.lookingAt(), lookingAtMatcher));
    Matcher findMatcher =
        patterns
            .get()
            .matcher(input)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring)
            .region(start, end);
    for (int count = 0; count <= input.length() + 1; count++) {
      boolean found = findMatcher.find();
      result.add(snapshot(found, findMatcher));
      if (!found) {
        return result;
      }
    }
    throw new AssertionError("unbounded region find sequence");
  }

  private static List<String> utf8Trace(Supplier<Pattern> patterns, String input) {
    byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
    Utf8Input utf8Input = Utf8Input.validated(bytes);
    List<String> result = new ArrayList<>();
    Utf8Matcher matchesMatcher = patterns.get().matcher(utf8Input);
    result.add(utf8Snapshot(matchesMatcher.matches(), matchesMatcher, bytes));
    Utf8Matcher lookingAtMatcher = patterns.get().matcher(utf8Input);
    result.add(utf8Snapshot(lookingAtMatcher.lookingAt(), lookingAtMatcher, bytes));
    Utf8Matcher findMatcher = patterns.get().matcher(utf8Input);
    for (int count = 0; count <= bytes.length + 1; count++) {
      boolean found = findMatcher.find();
      result.add(utf8Snapshot(found, findMatcher, bytes));
      if (!found) return result;
    }
    throw new AssertionError("unbounded UTF-8 find sequence");
  }

  private static List<String> utf8GroupZeroFindTrace(Pattern pattern, String input) {
    byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
    Utf8Matcher matcher = pattern.matcher(Utf8Input.validated(bytes));
    List<String> result = new ArrayList<>();
    for (int count = 0; count <= bytes.length + 1; count++) {
      boolean found = matcher.find();
      if (!found) {
        result.add("false");
        return result;
      }
      int start = matcher.start();
      int end = matcher.end();
      result.add(
          "true|"
              + utf16Offset(bytes, start)
              + ":"
              + utf16Offset(bytes, end)
              + ":"
              + escaped(new String(bytes, start, end - start, StandardCharsets.UTF_8)));
    }
    throw new AssertionError("unbounded UTF-8 group-0 find sequence");
  }

  private static String utf8Snapshot(boolean found, Utf8Matcher matcher, byte[] bytes) {
    StringBuilder value = new StringBuilder(Boolean.toString(found));
    if (found)
      for (int g = 0; g <= matcher.groupCount(); g++) {
        int start = matcher.start(g), end = matcher.end(g);
        value
            .append('|')
            .append(utf16Offset(bytes, start))
            .append(':')
            .append(utf16Offset(bytes, end))
            .append(':')
            .append(
                start < 0
                    ? "null"
                    : escaped(new String(bytes, start, end - start, StandardCharsets.UTF_8)));
      }
    return value.toString();
  }

  private static int utf16Offset(byte[] bytes, int offset) {
    return offset < 0 ? -1 : new String(bytes, 0, offset, StandardCharsets.UTF_8).length();
  }

  private static boolean validScalars(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) return false;
      } else if (Character.isLowSurrogate(c)) return false;
    }
    return true;
  }

  private static String escaped(String text) {
    if (text == null) return "null";
    StringBuilder result = new StringBuilder();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      result.append("\\u");
      for (int shift = 12; shift >= 0; shift -= 4) {
        result.append(Character.forDigit((c >> shift) & 0xf, 16));
      }
    }
    return result.toString();
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Forced-path equivalence coverage for matching directly over UTF-8 storage. */
@DisabledForCrosscheck("uses package-private engine-path controls to compare SafeRE internals")
class Utf8EnginePathEquivalenceTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a*",
        "a+",
        "[é😀]*",
        "[^a]+",
        "(?i)é*",
        "[aé😀]{0,}",
        "a*?",
        "[é😀]+?",
        "(a*)",
        "^a*",
        "a*$"
      })
  void repeatedClassSearchAndReplacementAgreeWithGenericUtf8Engines(String regex) {
    EnginePathOptions genericOptions =
        EnginePathOptions.builder().charClassMatchFastPaths(false).build();
    Pattern warmCanonical = Pattern.compile(regex);
    Pattern warmGeneric = Pattern.compile(regex, 0, genericOptions);
    warmCaptureDemand(warmCanonical);
    warmCaptureDemand(warmGeneric);
    for (String source : List.of("", "abc", "aaaa", "é😀aé", "Éé\na", "👩‍💻a")) {
      byte[] bytes = ("prefix" + source + "suffix").getBytes(UTF_8);
      Utf8Input input = Utf8Input.validated(bytes, 6, source.getBytes(UTF_8).length);
      assertRepeatedClassEquivalent(
          "cold",
          regex,
          source,
          input,
          () -> Pattern.compile(regex),
          () -> Pattern.compile(regex, 0, genericOptions));
      assertRepeatedClassEquivalent(
          "warm", regex, source, input, () -> warmCanonical, () -> warmGeneric);
    }
  }

  private static void assertRepeatedClassEquivalent(
      String mode,
      String regex,
      String source,
      Utf8Input input,
      Supplier<Pattern> canonical,
      Supplier<Pattern> generic) {
    assertThat(groupZeroTrace(canonical.get(), input))
        .as("[%s] group-0 /%s/ on %s", mode, regex, source)
        .isEqualTo(groupZeroTrace(generic.get(), input));
    assertThat(trace(canonical.get(), input))
        .as("[%s] /%s/ on %s", mode, regex, source)
        .isEqualTo(trace(generic.get(), input));
    for (String replacement : List.of("x", "<$0>", "\\$", "前😀後", "")) {
      for (boolean all : new boolean[] {false, true}) {
        assertThat(replacement(canonical.get(), input, replacement, all))
            .as("[%s] /%s/ on %s replacing with %s, all=%s", mode, regex, source, replacement, all)
            .isEqualTo(replacement(generic.get(), input, replacement, all));
      }
    }
  }

  private static String replacement(
      Pattern pattern, Utf8Input input, String replacement, boolean all) {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    Utf8Matcher matcher = pattern.matcher(input);
    Utf8Input template = Utf8Input.validated(replacement.getBytes(UTF_8));
    if (all) {
      matcher.replaceAll(output::write, template);
    } else {
      matcher.replaceFirst(output::write, template);
    }
    return output.toString(UTF_8);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("forcedPaths")
  @DisplayName("forced UTF-8 engine paths preserve byte-coordinate find traces")
  void forcedEnginePathsPreserveFindTraces(
      String description, String regex, String input, EnginePathOptions forced) {
    // Cold mode: isolate each trace on a fresh Pattern so innerCapturesObserved stays false.
    assertForcedUtf8TraceEquivalent(
        "cold",
        description,
        regex,
        input,
        () -> Pattern.compile(regex),
        () -> Pattern.compile(regex, 0, forced));

    // Warm mode: reuse one Pattern after observing inner captures (when present).
    Pattern warmCanonical = Pattern.compile(regex);
    Pattern warmForced = Pattern.compile(regex, 0, forced);
    warmCaptureDemand(warmCanonical);
    warmCaptureDemand(warmForced);
    assertForcedUtf8TraceEquivalent(
        "warm", description, regex, input, () -> warmCanonical, () -> warmForced);
  }

  private static void assertForcedUtf8TraceEquivalent(
      String mode,
      String description,
      String regex,
      String input,
      Supplier<Pattern> canonical,
      Supplier<Pattern> forced) {
    assertThat(groupZeroTrace(forced.get(), input))
        .as("[%s] group-0 %s: /%s/ on %s", mode, description, regex, input)
        .isEqualTo(groupZeroTrace(canonical.get(), input));
    assertThat(trace(forced.get(), input))
        .as("[%s] %s: /%s/ on %s", mode, description, regex, input)
        .isEqualTo(trace(canonical.get(), input));
    assertThat(trace(canonical.get(), input))
        .as("[%s] String/UTF-8 oracle: /%s/ on %s", mode, regex, input)
        .isEqualTo(stringOracleTrace(canonical.get(), input));
  }

  private static void warmCaptureDemand(Pattern pattern) {
    if (pattern.numGroups() > 0) {
      pattern.recordInnerCaptureAccess();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("forcedPaths")
  @DisplayName("forced UTF-8 engine paths preserve byte-coordinate region traces")
  void forcedEnginePathsPreserveRegionTraces(
      String description, String regex, String input, EnginePathOptions forced) {
    Pattern canonical = Pattern.compile(regex);
    Pattern forcedPattern = Pattern.compile(regex, 0, forced);
    // Frame the view so that the bytes around it are never part of the region's context.
    String before = "é\n";
    String after = "\n😀";
    byte[] framed = (before + input + after).getBytes(UTF_8);
    byte[] bytes = input.getBytes(UTF_8);
    Utf8Input view = Utf8Input.validated(framed, before.getBytes(UTF_8).length, bytes.length);
    List<Integer> boundaries = regionBoundaries(input);
    for (int start : boundaries) {
      for (int end : boundaries) {
        if (end < start) {
          continue;
        }
        RegionTrace expected = regionTrace(canonical, view, start, end);
        assertThat(regionTrace(forcedPattern, view, start, end))
            .as("%s: /%s/ on %s, region [%s, %s)", description, regex, input, start, end)
            .isEqualTo(expected);
        // Opaque UTF-8 regions behave like matching the region's bytes as an independent input.
        Utf8Input substring = Utf8Input.validated(Arrays.copyOfRange(bytes, start, end));
        assertThat(expected)
            .as("substring oracle: /%s/ on %s, region [%s, %s)", regex, input, start, end)
            .isEqualTo(regionTrace(canonical, substring, 0, end - start).shift(start));
      }
    }
  }

  /** All UTF-8 code point boundaries of short inputs, or a sample around the ends of long ones. */
  private static List<Integer> regionBoundaries(String input) {
    List<Integer> all = new ArrayList<>();
    for (int i = 0; ; i = input.offsetByCodePoints(i, 1)) {
      all.add(utf8Offset(input, i));
      if (i == input.length()) {
        break;
      }
    }
    if (all.size() <= 24) {
      return List.copyOf(all);
    }
    int n = all.size();
    return List.of(
        all.get(0),
        all.get(1),
        all.get(2),
        all.get(n / 2),
        all.get(n - 3),
        all.get(n - 2),
        all.get(n - 1));
  }

  private static RegionTrace regionTrace(Pattern pattern, Utf8Input input, int start, int end) {
    Utf8Matcher matcher = pattern.matcher(input).region(start, end);
    MatchTrace matches = matcher.matches() ? currentMatch(matcher, input) : null;
    matcher.region(start, end);
    MatchTrace lookingAt = matcher.lookingAt() ? currentMatch(matcher, input) : null;
    matcher.region(start, end);
    List<MatchTrace> finds = new ArrayList<>();
    while (matcher.find()) {
      finds.add(currentMatch(matcher, input));
    }
    return new RegionTrace(matches, lookingAt, finds);
  }

  private static Stream<Arguments> forcedPaths() {
    String longPrefix = "x".repeat(600);
    return Stream.of(
        Arguments.of(
            "OnePass versus DFA/fallback",
            "^(?<word>[\\p{L}]+):([0-9]+)$",
            "élan:42",
            EnginePathOptions.builder().onePass(false).build()),
        Arguments.of(
            "forward, reverse, and anchored DFA versus Pike NFA",
            "([\\p{L}]+?)([0-9]+)",
            "😀élan42 fin7",
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build()),
        Arguments.of(
            "reverse-first end-anchored DFA versus forward search",
            "(?<tail>élan[0-9]+)$",
            longPrefix + "élan42",
            EnginePathOptions.builder().reverseDfa(false).build()),
        Arguments.of(
            "BitState versus Pike NFA",
            "((?:é|éé)*)(😀)?",
            "ééé😀xé",
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build()),
        Arguments.of(
            "deferred versus eager capture extraction",
            "(?<letters>[\\p{L}]+)(?<digits>[0-9]+)",
            "😀élan42 fin7",
            EnginePathOptions.builder().lazyCaptureExtraction(false).build()),
        Arguments.of(
            "line anchors and CRLF", "(?m)^(?<line>[^\\r\\n]*)$", "α\r\nβ\n", canonicalFallback()),
        Arguments.of(
            "Unicode word boundaries", "\\b(?<word>élan|β)\\b", "😀 élan,β!", canonicalFallback()),
        Arguments.of(
            "grapheme boundaries", "(?<cluster>\\X)\\b{g}", "á👩‍💻β", canonicalFallback()),
        Arguments.of(
            "literal fast path is safely guarded",
            "élan",
            "😀élanélan",
            EnginePathOptions.builder().literalFastPaths(false).build()),
        Arguments.of(
            "ASCII literal supersedes ShiftDfa unless literal paths are disabled",
            "hello",
            "😀hellohello",
            EnginePathOptions.builder().literalFastPaths(false).build()),
        Arguments.of(
            "literal prefix acceleration is safely guarded",
            "élan[0-9]+",
            "😀xxélan42 yyélan7",
            EnginePathOptions.builder().startAcceleration(false).build()),
        Arguments.of(
            "character-class acceleration is safely guarded",
            "[α-ω][0-9]+",
            "😀xxβ42 yyγ7",
            EnginePathOptions.builder()
                .charClassMatchFastPaths(false)
                .startAcceleration(false)
                .build()),
        Arguments.of(
            "mixed ASCII and non-ASCII class does not use byte-offset acceleration",
            "[aé]bc",
            "xébc abc",
            EnginePathOptions.builder().startAcceleration(false).build()),
        Arguments.of(
            "non-ASCII range does not use byte-offset acceleration",
            "[a-ÿ]bc",
            "xébc abc",
            EnginePathOptions.builder().startAcceleration(false).build()),
        Arguments.of(
            "supplementary class does not use byte-offset acceleration",
            "[a😀]bc",
            "x😀bc abc",
            EnginePathOptions.builder().startAcceleration(false).build()),
        Arguments.of(
            "negated class does not use byte-offset acceleration",
            "[^x]bc",
            "xébc abc",
            EnginePathOptions.builder().startAcceleration(false).build()),
        Arguments.of(
            "multi-offset acceleration preserves earlier starts from later literals",
            "(aq|b[a-z]{9})z",
            "bxxaxzxxxxz",
            EnginePathOptions.builder().startAcceleration(false).build()));
  }

  @Test
  @DisplayName("empty UTF-8 matches advance by Unicode scalar boundaries across engines")
  void emptyMatchesAdvanceByUnicodeScalarBoundariesAcrossEngines() {
    String regex = "(?<empty>)(?:é)?";
    String input = "😀éx";
    Pattern canonical = Pattern.compile(regex);
    Pattern nfa = Pattern.compile(regex, 0, canonicalFallback());

    assertThat(trace(nfa, input)).isEqualTo(trace(canonical, input));
    assertThat(trace(canonical, input))
        .extracting(match -> match.groups().getFirst().start())
        .containsExactly(0, 4, 6, 7);
  }

  @Test
  @DisplayName("UTF-8 convenience find supports discrete and non-ASCII fixed offsets")
  void utf8ConvenienceFindSupportsGeneralizedFixedOffsets() {
    for (String regex :
        List.of("(^|a)bc", "(^|[^#])(#!customTag)", "[aé]bc", "[a😀]bc", "(aq|b[a-z]{9})z")) {
      String input =
          switch (regex) {
            case "(^|a)bc" -> "abc";
            case "(^|[^#])(#!customTag)" -> "é#!customTag";
            case "[aé]bc" -> "ébc";
            case "[a😀]bc" -> "😀bc";
            case "(aq|b[a-z]{9})z" -> "bxxaxzxxxxz";
            default -> throw new AssertionError(regex);
          };
      Pattern pattern = Pattern.compile(regex);
      Utf8Input utf8Input = Utf8Input.validated(input.getBytes(UTF_8));

      assertThat(pattern.find(utf8Input)).as("/%s/ on %s", regex, input).isTrue();
    }
  }

  @Test
  @DisplayName("UTF-8 convenience find works with the DFA disabled")
  void utf8ConvenienceFindWorksWithDfaDisabled() {
    EnginePathOptions noDfa = EnginePathOptions.builder().dfa(false).build();
    for (String regex :
        List.of("a*[bc]d", "[a-z]+[0-9]", "(?:foo|fax)$", "é[ab]+c", "^[0-9]+ items")) {
      for (String input : List.of("zzaabdzz", "xyz12", "a fax", "zzéabczz", "42 items", "none")) {
        boolean expected = Pattern.compile(regex).matcher(input).find();
        assertThat(
                Pattern.compile(regex, 0, noDfa).find(Utf8Input.validated(input.getBytes(UTF_8))))
            .as("/%s/ on %s", regex, input)
            .isEqualTo(expected);
      }
    }
  }

  @Test
  @DisplayName("malformed trusted input is equivalent across UTF-8 fallback engines")
  void malformedTrustedInputIsEquivalentAcrossFallbackEngines() {
    byte[] bytes = {'a', (byte) 0x80, (byte) 0xc2, 'b', (byte) 0xf0, (byte) 0x9f, 'c'};
    List<String> regexes = List.of(".", ".*?", "[^a]", "(?:a|.)+", "^.*$", "\\X");

    for (String regex : regexes) {
      Pattern canonical = Pattern.compile(regex);
      Pattern nfa = Pattern.compile(regex, 0, canonicalFallback());
      assertThat(trace(nfa, Utf8Input.trusted(bytes)))
          .as("malformed trusted input for /%s/", regex)
          .isEqualTo(trace(canonical, Utf8Input.trusted(bytes)));
    }
  }

  @Test
  @DisplayName("DFA caches do not mix UTF-8 input views")
  void dfaCachesDoNotMixInputViews() {
    Pattern pattern = Pattern.compile("(?<value>[\\p{L}]+)([0-9]+)");
    byte[] first = "padding-élan42-tail".getBytes(UTF_8);
    byte[] second = "padding-β7-tail".getBytes(UTF_8);

    assertThat(trace(pattern, Utf8Input.validated(first, 8, "élan42".getBytes(UTF_8).length)))
        .containsExactly(
            new MatchTrace(List.of(group("élan42", 0, 7), group("élan", 0, 5), group("42", 5, 7))));
    assertThat(trace(pattern, Utf8Input.validated(second, 8, "β7".getBytes(UTF_8).length)))
        .containsExactly(
            new MatchTrace(List.of(group("β7", 0, 3), group("β", 0, 2), group("7", 2, 3))));
  }

  @Test
  @DisplayName("pattern engine caches do not retain UTF-8 input views")
  void patternEngineCachesDoNotRetainUtf8InputViews() throws ReflectiveOperationException {
    Pattern pattern =
        Pattern.compile(
            "(?:é|éé)*x", 0, EnginePathOptions.builder().dfa(false).onePass(false).build());
    assertThat(pattern.matcher(Utf8Input.validated("ééx".getBytes(UTF_8))).find()).isTrue();

    BitState cached = pattern.borrowBitState();
    assertThat(cached).isNotNull();
    Field text = BitState.class.getDeclaredField("text");
    text.setAccessible(true);
    Field graphemeContext = BitState.class.getDeclaredField("graphemeContext");
    graphemeContext.setAccessible(true);
    assertThat(text.get(cached)).isNull();
    assertThat(graphemeContext.get(cached)).isNull();
    pattern.returnBitState(cached);
  }

  @ParameterizedTest
  @MethodSource("booleanFindStartBoundaryCases")
  void booleanFindPreservesStartBoundary(
      String regex, String repeated, String terminal, boolean reverseDfa) {
    Pattern pattern =
        Pattern.compile(regex, 0, EnginePathOptions.builder().reverseDfa(reverseDfa).build());
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (int length : List.of(0, 1, 30, 31, 59, 61, 62, 63, 64, 65, 127)) {
      String body = repeated.repeat(length);
      for (String text :
          List.of(
              body + terminal,
              body + "!" + repeated + terminal,
              "!" + body + terminal,
              body + terminal + "\r\n",
              body + "!\n" + repeated + terminal,
              body + terminal + "!")) {
        boolean expected = jdk.matcher(text).find();
        assertThat(pattern.matcher(text).find())
            .as("String /%s/ length %s", regex, length)
            .isEqualTo(expected);
        assertThat(pattern.asPredicate().test(text))
            .as("String predicate /%s/ length %s", regex, length)
            .isEqualTo(expected);
        for (String padding : List.of("", "é😀padding")) {
          byte[] bytes = (padding + text + "outside").getBytes(UTF_8);
          Utf8Input input =
              Utf8Input.validated(
                  bytes, padding.getBytes(UTF_8).length, text.getBytes(UTF_8).length);
          assertThat(pattern.matcher(input).find())
              .as("UTF-8 matcher /%s/ length %s on %s", regex, length, text)
              .isEqualTo(expected);
          assertThat(pattern.find(input))
              .as("UTF-8 boolean /%s/ length %s on %s", regex, length, text)
              .isEqualTo(expected);
        }
      }
    }
  }

  @Test
  @DisplayName("UTF-8 OnePass stripped-$ patterns match before trailing CRLF and line terminators")
  void utf8OnePassStrippedDollarTrailingLineTerminators() {
    EnginePathOptions noOnePass = EnginePathOptions.builder().onePass(false).build();
    List<String> patterns =
        List.of(
            "^[^\\n]+$",
            "^a\\r?$",
            "^a\\s?$",
            "\\A[^\\n]+\\Z",
            "^([^\\r\\n]+)(\\r)?$",
            "(?d)^[^\\n]+$");
    List<String> inputs =
        List.of(
            "abc\r\n",
            "a\r\n",
            "x\r\n",
            "é😀\r\n",
            "abc\n",
            "abc\u0085",
            "abc\u2028",
            "abc\u2029",
            "\r\n",
            "abc\r\nx",
            "abc\r\n\r\n");

    for (String regex : patterns) {
      Pattern canonical = Pattern.compile(regex);
      assertThat(canonical.canOnePassFind())
          .as("/%s/ should exercise OnePass find", regex)
          .isTrue();
      Pattern withoutOnePass = Pattern.compile(regex, 0, noOnePass);

      for (String text : inputs) {
        for (String padding : List.of("", "é😀pad")) {
          byte[] bytes = (padding + text + "tail").getBytes(UTF_8);
          Utf8Input input =
              Utf8Input.validated(
                  bytes, padding.getBytes(UTF_8).length, text.getBytes(UTF_8).length);

          assertThat(trace(canonical, input))
              .as("UTF-8 trace /%s/ on %s (pad=%s)", regex, text, padding)
              .isEqualTo(trace(withoutOnePass, input))
              .isEqualTo(stringOracleTrace(withoutOnePass, text));
          assertThat(groupZeroTrace(canonical, input))
              .as("UTF-8 group-0 trace /%s/ on %s (pad=%s)", regex, text, padding)
              .isEqualTo(groupZeroTrace(withoutOnePass, input));
          assertThat(replacement(canonical, input, "X", true))
              .as("UTF-8 replaceAll /%s/ on %s (pad=%s)", regex, text, padding)
              .isEqualTo(replacement(withoutOnePass, input, "X", true));
          assertThat(replacement(canonical, input, "X", false))
              .as("UTF-8 replaceFirst /%s/ on %s (pad=%s)", regex, text, padding)
              .isEqualTo(replacement(withoutOnePass, input, "X", false));
        }
      }
    }
  }

  private static Stream<Arguments> booleanFindStartBoundaryCases() {
    List<Arguments> cases = new ArrayList<>();
    for (String start : List.of("^", "\\A", "(?m)^", "")) {
      for (String end : List.of("$", "\\z", "\\Z", "")) {
        for (String terminal : List.of("b", "END", "[0-9]")) {
          String suffix = terminal.equals("[0-9]") ? "5" : terminal;
          for (boolean reverseDfa : List.of(true, false)) {
            cases.add(Arguments.of(start + "(a)*" + terminal + end, "a", suffix, reverseDfa));
            cases.add(Arguments.of(start + "([a-z]+)" + terminal + end, "a", suffix, reverseDfa));
            cases.add(
                Arguments.of(start + "([aé😀]+)" + terminal + end, "é😀a", suffix, reverseDfa));
          }
        }
      }
    }
    return cases.stream();
  }

  private static EnginePathOptions canonicalFallback() {
    return EnginePathOptions.builder()
        .literalFastPaths(false)
        .charClassMatchFastPaths(false)
        .keywordAlternationFastPath(false)
        .startAcceleration(false)
        .onePass(false)
        .dfa(false)
        .reverseDfa(false)
        .bitState(false)
        .lazyCaptureExtraction(false)
        .build();
  }

  private static List<MatchTrace> groupZeroTrace(Pattern pattern, String input) {
    return groupZeroTrace(pattern, Utf8Input.validated(input.getBytes(UTF_8)));
  }

  private static List<MatchTrace> groupZeroTrace(Pattern pattern, Utf8Input input) {
    ArrayUtf8Input array = (ArrayUtf8Input) input;
    Utf8Matcher matcher = pattern.matcher(input);
    List<MatchTrace> matches = new ArrayList<>();
    while (matcher.find()) {
      int start = matcher.start();
      int end = matcher.end();
      String value =
          new String(array.scanner().bytes(), array.scanner().offset() + start, end - start, UTF_8);
      matches.add(new MatchTrace(List.of(group(value, start, end))));
    }
    return matches;
  }

  private static List<MatchTrace> trace(Pattern pattern, String input) {
    return trace(pattern, Utf8Input.validated(input.getBytes(UTF_8)));
  }

  private static List<MatchTrace> trace(Pattern pattern, Utf8Input input) {
    Utf8Matcher matcher = pattern.matcher(input);
    List<MatchTrace> matches = new ArrayList<>();
    while (matcher.find()) {
      matches.add(currentMatch(matcher, input));
    }
    return matches;
  }

  private static MatchTrace currentMatch(Utf8Matcher matcher, Utf8Input input) {
    ArrayUtf8Input array = (ArrayUtf8Input) input;
    List<GroupTrace> groups = new ArrayList<>();
    for (int group = 0; group <= matcher.groupCount(); group++) {
      int start = matcher.start(group);
      int end = matcher.end(group);
      String value =
          start < 0
              ? null
              : new String(
                  array.scanner().bytes(), array.scanner().offset() + start, end - start, UTF_8);
      groups.add(group(value, start, end));
    }
    return new MatchTrace(groups);
  }

  private static List<MatchTrace> stringOracleTrace(Pattern pattern, String input) {
    Matcher matcher = pattern.matcher(input);
    List<MatchTrace> matches = new ArrayList<>();
    while (matcher.find()) {
      List<GroupTrace> groups = new ArrayList<>();
      for (int group = 0; group <= matcher.groupCount(); group++) {
        int start = matcher.start(group);
        int end = matcher.end(group);
        groups.add(
            group(
                matcher.group(group),
                utf8Offset(input, start),
                end < 0 ? -1 : utf8Offset(input, end)));
      }
      matches.add(new MatchTrace(groups));
    }
    return matches;
  }

  private static int utf8Offset(String input, int utf16Offset) {
    return utf16Offset < 0 ? -1 : input.substring(0, utf16Offset).getBytes(UTF_8).length;
  }

  private static GroupTrace group(String value, int start, int end) {
    return new GroupTrace(value, start, end);
  }

  private record RegionTrace(MatchTrace matches, MatchTrace lookingAt, List<MatchTrace> finds) {
    RegionTrace shift(int delta) {
      return new RegionTrace(
          matches == null ? null : matches.shift(delta),
          lookingAt == null ? null : lookingAt.shift(delta),
          finds.stream().map(match -> match.shift(delta)).toList());
    }
  }

  private record MatchTrace(List<GroupTrace> groups) {
    MatchTrace shift(int delta) {
      return new MatchTrace(groups.stream().map(group -> group.shift(delta)).toList());
    }
  }

  private record GroupTrace(String value, int start, int end) {
    GroupTrace shift(int delta) {
      return start < 0 ? this : new GroupTrace(value, start + delta, end + delta);
    }
  }
}

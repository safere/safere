// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.safere.EnginePathTestSupport.Arm;
import org.safere.EnginePathTestSupport.DecodedUtf8;

/**
 * Forced-path differential matrix for direct UTF-8 matching over nonzero-offset views, hostile
 * surrounding bytes, active regions, and malformed trusted bytes.
 *
 * <p>Every engine arm (cold and warm capture-demand modes) must agree exactly with the
 * all-paths-disabled arm on the same bytes for U+FFFD-insensitive patterns. The all-disabled arm
 * must in turn agree with SafeRE's String matcher on the view decoded with SafeRE's
 * one-U+FFFD-per-ill-formed-byte policy, and with {@code java.util.regex} on valid views outside
 * documented divergences.
 */
@DisabledForCrosscheck("uses package-private engine-path controls to compare SafeRE internals")
class Utf8RegionEnginePathMatrixTest {
  // Hostile wrappers place bytes immediately adjacent to the view bounds: truncated UTF-8
  // (0xE2 0x82 before / 0xAC 0x80 after), ASCII word characters ('a'), and CRLF ('\r' / '\n').
  private enum Wrapper {
    PLAIN(new byte[0], new byte[0]),
    UTF8(
        new byte[] {'a', '\r', (byte) 0xE2, (byte) 0x82},
        new byte[] {(byte) 0xAC, (byte) 0x80, 'a', '\n'}),
    WORD(new byte[] {'a'}, new byte[] {'a'}),
    CRLF(new byte[] {'\r'}, new byte[] {'\n'});

    final byte[] prefix;
    final byte[] suffix;

    Wrapper(byte[] prefix, byte[] suffix) {
      this.prefix = prefix;
      this.suffix = suffix;
    }

    byte[] wrap(byte[] bytes) {
      if (prefix.length == 0 && suffix.length == 0) {
        return bytes;
      }
      byte[] out = new byte[prefix.length + bytes.length + suffix.length];
      System.arraycopy(prefix, 0, out, 0, prefix.length);
      System.arraycopy(bytes, 0, out, prefix.length, bytes.length);
      System.arraycopy(suffix, 0, out, prefix.length + bytes.length, suffix.length);
      return out;
    }
  }

  private static final Utf8Input WRAP_TEMPLATE = Utf8Input.validated("<$0>".getBytes(UTF_8));
  private static final Utf8Input X_TEMPLATE = Utf8Input.validated("X".getBytes(UTF_8));
  private static final HexFormat HEX = HexFormat.of();

  private static final List<String> PATTERNS =
      List.of(
          // Literals
          "ab",
          "é",
          "€",
          "😀",
          "x€",
          // Alternations
          "ab|é|😀",
          "foo|bar|baz",
          "(?:ab|cd)x",
          // Anchors
          "^a",
          "a$",
          "\\Aa",
          "a\\z",
          "a\\Z",
          "^$",
          "(?m)^a",
          "(?m)a$",
          "(?d)a$",
          // Word boundaries
          "\\b\\w+\\b",
          "(?U)\\b\\w+\\b",
          "\\B.",
          // Character classes
          "[a-z]+",
          "[é€😀]",
          "[^a]",
          "[^\\x00-\\x7f]+",
          "\\p{L}+",
          ".+",
          "(?s).",
          // Captures
          "(a)(b)?",
          "(é+)(x|€)",
          "([a-z]*)(\\d+)",
          "(a|ab)(c|bcd)?",
          // Lazy
          "a+?",
          ".*?b",
          "(a*?)(b)",
          // Nullable
          "",
          "a*",
          "(a|)",
          "(?:é)*",
          // Fixed-offset, inner literal, end-anchored, leading expansion, case-insensitive
          "[ab]bc",
          "(aq|b[a-z]{3})z",
          "\\w+b\\w+",
          "[a-z]*xyz",
          "b+$",
          "\\w+\\z",
          "é+\\Z",
          "\\s*#",
          "[é😀]*x",
          "a{0,3}b\\b",
          "(?i)é",
          "(?i)AB");

  private static final List<String> FLAG_SUBSET_PATTERNS =
      List.of("ab", "é", "^a", "a$", ".", "(a)(b)?", "a*", "[a-z]+", "ab|é|😀", "\\b\\w+\\b");

  private static final int[] EXTRA_FLAGS = {
    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE,
    Pattern.MULTILINE,
    Pattern.DOTALL,
    Pattern.UNIX_LINES
  };

  // U+FFFD-sensitive patterns on malformed trusted bytes are permitted by the Utf8Input contract
  // to vary across byte-level and decoding paths, so only robustness invariants are asserted.
  private static final List<String> FFFD_PATTERNS =
      List.of("\\x{FFFD}", "[\\x{FFFD}x]", "a\\x{FFFD}", "\\x{FFFD}|x");

  private static final List<ViewSpec> VIEWS =
      List.of(
          ViewSpec.valid("empty", ""),
          ViewSpec.valid("ascii", "ab abc"),
          ViewSpec.valid("multibyte", "éa€b😀"),
          ViewSpec.valid("crlf", "x\r\nab\n"),
          ViewSpec.valid("longAscii", "a".repeat(32) + "b" + "c".repeat(35) + "abxyz"),
          ViewSpec.valid("unicodeLine", "\u0085a\u2028"),
          ViewSpec.malformed("loneCont", new byte[] {(byte) 0x80}),
          ViewSpec.malformed("overlong", new byte[] {'a', (byte) 0xC0, (byte) 0xAF, 'b'}),
          ViewSpec.malformed("surrogate", new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80, 'x'}),
          ViewSpec.malformed("truncated3", new byte[] {'a', 'b', (byte) 0xE2, (byte) 0x82}),
          ViewSpec.malformed("truncated4", new byte[] {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, 'a'}),
          ViewSpec.malformed(
              "fffdPlusCont", new byte[] {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD, (byte) 0x80}));

  private static final List<Scenario> SCENARIOS = buildScenarios(false);
  private static final List<Scenario> COMPACT_SCENARIOS = buildScenarios(true);

  private static Stream<Arm> arms() {
    return EnginePathTestSupport.nonOracleArms().stream();
  }

  private static Stream<String> patterns() {
    return PATTERNS.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("arms")
  void armAgreesWithAllDisabledOnViewsRegionsAndMalformedBytes(Arm arm) {
    for (String regex : PATTERNS) {
      Pattern cold = arm.compile(regex, 0);
      Pattern warm = arm.compile(regex, 0);
      if (warm.numGroups() > 0) {
        warm.recordInnerCaptureAccess();
      }
      Pattern oracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
      for (Scenario scenario : SCENARIOS) {
        for (Operation operation : Operation.values()) {
          Pattern actual = operation.readsInnerGroups ? warm : cold;
          assertThat(operation.run(actual, scenario))
              .as("%s /%s/ %s %s", arm, regex, scenario, operation)
              .isEqualTo(operation.run(oracle, scenario));
        }
        assertThat(cold.innerCapturesObserved())
            .as("cold pattern must keep innerCapturesObserved false for %s /%s/", arm, regex)
            .isFalse();
        if (cold.numGroups() > 0) {
          // Exercise the cold-to-warm transition by starting without recordInnerCaptureAccess and
          // resolving inner groups directly from a deferred UTF-8 match.
          Pattern transitioning = arm.compile(regex, 0);
          assertThat(Operation.FIND_ALL_GROUPS.run(transitioning, scenario))
              .as("cold-to-warm %s /%s/ %s", arm, regex, scenario)
              .isEqualTo(Operation.FIND_ALL_GROUPS.run(oracle, scenario));
        }
      }
    }

    for (String regex : FLAG_SUBSET_PATTERNS) {
      for (int flags : EXTRA_FLAGS) {
        Pattern cold = arm.compile(regex, flags);
        Pattern warm = arm.compile(regex, flags);
        if (warm.numGroups() > 0) {
          warm.recordInnerCaptureAccess();
        }
        Pattern oracle = Pattern.compile(regex, flags, EnginePathTestSupport.ALL_OFF);
        for (Scenario scenario : COMPACT_SCENARIOS) {
          for (Operation operation :
              List.of(Operation.MATCHES, Operation.LOOKING_AT, Operation.FIND_ALL_GROUPS)) {
            Pattern actual = operation.readsInnerGroups ? warm : cold;
            assertThat(operation.run(actual, scenario))
                .as("%s /%s/ flags=0x%x %s %s", arm, regex, flags, scenario, operation)
                .isEqualTo(operation.run(oracle, scenario));
          }
          assertThat(cold.innerCapturesObserved())
              .as(
                  "cold pattern must keep innerCapturesObserved false for %s /%s/ flags=0x%x",
                  arm, regex, flags)
              .isFalse();
        }
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("arms")
  void armAgreesWithAllDisabledOnWholeViewReplaceAndConvenienceFind(Arm arm) {
    for (String regex : PATTERNS) {
      Pattern cold = arm.compile(regex, 0);
      Pattern oracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
      for (ViewSpec spec : VIEWS) {
        for (Wrapper wrapper : Wrapper.values()) {
          Utf8Input view = spec.view(wrapper);
          assertThat(cold.find(view))
              .as("%s /%s/ find(%s, wrapper=%s)", arm, regex, spec.name, wrapper)
              .isEqualTo(oracle.matcher(view).find());
          assertThat(replace(cold, view, true))
              .as("%s /%s/ replaceAll(%s, wrapper=%s)", arm, regex, spec.name, wrapper)
              .isEqualTo(replace(oracle, view, true));
          assertThat(replace(cold, view, false))
              .as("%s /%s/ replaceFirst(%s, wrapper=%s)", arm, regex, spec.name, wrapper)
              .isEqualTo(replace(oracle, view, false));
          assertThat(cold.innerCapturesObserved())
              .as("cold pattern must keep innerCapturesObserved false for %s /%s/", arm, regex)
              .isFalse();
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("patterns")
  void allDisabledAgreesWithStringOnSafeReDecodedViewAndJdkOnValidViews(String regex) {
    Pattern utf8Oracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
    Pattern stringOracle = Pattern.compile(regex, 0, EnginePathTestSupport.ALL_OFF);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    for (Scenario scenario : SCENARIOS) {
      DecodedUtf8 decoded = DecodedUtf8.decode(scenario.backing, scenario.offset, scenario.length);
      int charStart = decoded.charOffset(scenario.regionStart);
      int charEnd = decoded.charOffset(scenario.regionEnd);

      assertThat(utf8RegionSummary(utf8Oracle, scenario))
          .as("SafeRE String oracle /%s/ %s", regex, scenario)
          .isEqualTo(stringRegionSummary(stringOracle, decoded, charStart, charEnd));

      if (scenario.valid
          && !(hasLineAnchor(regex) && startsInsideCrLf(decoded.text(), charStart))) {
        assertThat(utf8RegionSummary(utf8Oracle, scenario))
            .as("JDK oracle /%s/ %s", regex, scenario)
            .isEqualTo(jdkRegionSummary(jdk, decoded, charStart, charEnd));
      }
    }
  }

  @Test
  void fffdSensitivePatternsRemainBoundedAndMonotonicOnMalformedViews() {
    List<Arm> arms = new ArrayList<>(EnginePathTestSupport.nonOracleArms());
    arms.add(new Arm("ALL_OFF", EnginePathTestSupport.ALL_OFF, 0));
    for (Arm arm : arms) {
      for (String regex : FFFD_PATTERNS) {
        Pattern pattern = arm.compile(regex, 0);
        for (Scenario scenario : SCENARIOS) {
          if (scenario.valid) {
            continue;
          }
          Utf8Input view = scenario.view();
          Utf8InputScanner scanner = ((ArrayUtf8Input) view).scanner();
          Utf8Matcher matcher =
              pattern.matcher(view).region(scenario.regionStart, scenario.regionEnd);
          if (matcher.matches()) {
            assertValidMatch(matcher, scanner, scenario.regionStart, scenario.regionEnd);
          }
          matcher.region(scenario.regionStart, scenario.regionEnd);
          if (matcher.lookingAt()) {
            assertValidMatch(matcher, scanner, scenario.regionStart, scenario.regionEnd);
          }
          matcher.region(scenario.regionStart, scenario.regionEnd);
          int previousEnd = scenario.regionStart;
          int count = 0;
          int maxFinds = scenario.length + 1;
          while (matcher.find()) {
            assertThat(++count)
                .as("%s /%s/ %s", arm, regex, scenario)
                .isLessThanOrEqualTo(maxFinds);
            assertValidMatch(matcher, scanner, scenario.regionStart, scenario.regionEnd);
            assertThat(matcher.end()).isGreaterThanOrEqualTo(previousEnd);
            previousEnd = matcher.end();
          }
        }
      }
    }
  }

  private static void assertValidMatch(
      Utf8Matcher matcher, Utf8InputScanner scanner, int regionStart, int regionEnd) {
    for (int g = 0; g <= matcher.groupCount(); g++) {
      int start = matcher.start(g);
      int end = matcher.end(g);
      if (start == -1) {
        assertThat(end).isEqualTo(-1);
      } else {
        assertThat(start).isBetween(regionStart, regionEnd);
        assertThat(end).isBetween(start, regionEnd);
        assertThat(scanner.isCodePointBoundary(start)).isTrue();
        assertThat(scanner.isCodePointBoundary(end)).isTrue();
      }
    }
  }

  private static boolean hasLineAnchor(String regex) {
    boolean inClass = false;
    for (int i = 0; i < regex.length(); i++) {
      char c = regex.charAt(i);
      if (c == '\\' && i + 1 < regex.length()) {
        char next = regex.charAt(++i);
        if (!inClass && (next == 'A' || next == 'Z' || next == 'z')) {
          return true;
        }
      } else if (c == '[' && !inClass) {
        inClass = true;
      } else if (c == ']' && inClass) {
        inClass = false;
      } else if (!inClass && (c == '^' || c == '$')) {
        return true;
      }
    }
    return false;
  }

  private static boolean startsInsideCrLf(String text, int charStart) {
    return charStart > 0
        && charStart < text.length()
        && text.charAt(charStart - 1) == '\r'
        && text.charAt(charStart) == '\n';
  }

  private static String replace(Pattern pattern, Utf8Input view, boolean all) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    Utf8Matcher matcher = pattern.matcher(view);
    if (all) {
      matcher.replaceAll(out::write, X_TEMPLATE);
    } else {
      matcher.replaceFirst(out::write, X_TEMPLATE);
    }
    return HEX.formatHex(out.toByteArray());
  }

  private static String utf8RegionSummary(Pattern pattern, Scenario scenario) {
    Utf8Matcher m = pattern.matcher(scenario.view());
    StringBuilder sb = new StringBuilder();
    m.region(scenario.regionStart, scenario.regionEnd);
    appendGroups(sb.append("M:"), m.matches(), m, true);
    m.region(scenario.regionStart, scenario.regionEnd);
    appendGroups(sb.append("|L:"), m.lookingAt(), m, true);
    m.region(scenario.regionStart, scenario.regionEnd);
    sb.append("|F:");
    while (m.find()) {
      appendGroups(sb, true, m, true);
      sb.append(';');
    }
    return sb.toString();
  }

  private static String stringRegionSummary(
      Pattern pattern, DecodedUtf8 decoded, int charStart, int charEnd) {
    String text = decoded.text();
    Matcher m = pattern.matcher(text);
    StringBuilder sb = new StringBuilder();
    m.region(charStart, charEnd);
    appendMappedGroups(sb.append("M:"), m.matches(), m.groupCount(), m::start, m::end, decoded);
    m.region(charStart, charEnd);
    appendMappedGroups(sb.append("|L:"), m.lookingAt(), m.groupCount(), m::start, m::end, decoded);
    m.region(charStart, charEnd);
    sb.append("|F:");
    while (m.find()) {
      // SafeRE's String Matcher advances after an empty match by one UTF-16 code unit (matching the
      // JDK), whereas Utf8Matcher advances by Unicode scalar.
      if (m.start() == m.end() && isInsideSurrogatePair(text, m.start())) {
        continue;
      }
      appendMappedGroups(sb, true, m.groupCount(), m::start, m::end, decoded);
      sb.append(';');
    }
    return sb.toString();
  }

  private static String jdkRegionSummary(
      java.util.regex.Pattern pattern, DecodedUtf8 decoded, int charStart, int charEnd) {
    String text = decoded.text();
    java.util.regex.Matcher m = pattern.matcher(text);
    StringBuilder sb = new StringBuilder();
    m.region(charStart, charEnd);
    appendMappedGroups(sb.append("M:"), m.matches(), m.groupCount(), m::start, m::end, decoded);
    m.region(charStart, charEnd);
    appendMappedGroups(sb.append("|L:"), m.lookingAt(), m.groupCount(), m::start, m::end, decoded);
    m.region(charStart, charEnd);
    sb.append("|F:");
    while (m.find()) {
      // java.util.regex steps find() by UTF-16 code unit, so it can start matches (both empty hits
      // and trailing-surrogate matches such as \B.) at positions that do not exist in UTF-8.
      if (isInsideSurrogatePair(text, m.start())) {
        continue;
      }
      appendMappedGroups(sb, true, m.groupCount(), m::start, m::end, decoded);
      sb.append(';');
    }
    return sb.toString();
  }

  private static boolean isInsideSurrogatePair(String text, int index) {
    return index > 0
        && index < text.length()
        && Character.isHighSurrogate(text.charAt(index - 1))
        && Character.isLowSurrogate(text.charAt(index));
  }

  @FunctionalInterface
  private interface GroupIndex {
    int get(int group);
  }

  private static void appendMappedGroups(
      StringBuilder sb,
      boolean matched,
      int groupCount,
      GroupIndex starts,
      GroupIndex ends,
      DecodedUtf8 decoded) {
    if (!matched) {
      sb.append('-');
      return;
    }
    sb.append('[');
    for (int g = 0; g <= groupCount; g++) {
      if (g > 0) {
        sb.append(',');
      }
      int startChar = starts.get(g);
      int endChar = ends.get(g);
      int startByte = decoded.byteOffset(startChar);
      int endByte = decoded.byteOffset(endChar);
      assertThat(startChar < 0 || startByte >= 0)
          .as("group %d start %d split a surrogate pair", g, startChar)
          .isTrue();
      assertThat(endChar < 0 || endByte >= 0)
          .as("group %d end %d split a surrogate pair", g, endChar)
          .isTrue();
      sb.append(startByte).append(':').append(endByte);
    }
    sb.append(']');
  }

  private static void appendGroups(
      StringBuilder sb, boolean matched, Utf8Matcher m, boolean allGroups) {
    if (!matched) {
      sb.append('-');
      return;
    }
    sb.append('[');
    int limit = allGroups ? m.groupCount() : 0;
    for (int g = 0; g <= limit; g++) {
      if (g > 0) {
        sb.append(',');
      }
      sb.append(m.start(g)).append(':').append(m.end(g));
    }
    sb.append(']');
  }

  private enum Operation {
    MATCHES(false) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        StringBuilder sb = new StringBuilder();
        appendGroups(sb, m.matches(), m, false);
        return sb.toString();
      }
    },
    LOOKING_AT(false) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        StringBuilder sb = new StringBuilder();
        appendGroups(sb, m.lookingAt(), m, false);
        return sb.toString();
      }
    },
    FIND_ALL_GROUPS(true) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
          appendGroups(sb, true, m, true);
          sb.append(';');
        }
        return sb.toString();
      }
    },
    FIND_GROUP_ZERO(false) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
          appendGroups(sb, true, m, false);
          sb.append(';');
        }
        return sb.toString();
      }
    },
    APPEND_REPLACEMENT(false) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (m.find()) {
          m.appendReplacement(out::write, WRAP_TEMPLATE);
        }
        m.appendTail(out::write);
        return HEX.formatHex(out.toByteArray());
      }
    },
    MIXED_SEQUENCE(true) {
      @Override
      String run(Pattern pattern, Scenario s) {
        Utf8Matcher m = pattern.matcher(s.view()).region(s.regionStart, s.regionEnd);
        StringBuilder sb = new StringBuilder();
        appendGroups(sb.append("f1:"), m.find(), m, true);
        m.region(s.altRegionStart, s.altRegionEnd);
        appendGroups(sb.append("|l:"), m.lookingAt(), m, true);
        appendGroups(sb.append("|f2:"), m.find(), m, true);
        m.reset();
        appendGroups(sb.append("|r:"), m.find(), m, true);
        return sb.toString();
      }
    };

    final boolean readsInnerGroups;

    Operation(boolean readsInnerGroups) {
      this.readsInnerGroups = readsInnerGroups;
    }

    abstract String run(Pattern pattern, Scenario scenario);
  }

  private static final class ViewSpec {
    final String name;
    final byte[] bytes;
    final boolean valid;
    final Map<Wrapper, byte[]> wrappedBackings;

    private ViewSpec(String name, byte[] bytes, boolean valid) {
      this.name = name;
      this.bytes = bytes;
      this.valid = valid;
      EnumMap<Wrapper, byte[]> map = new EnumMap<>(Wrapper.class);
      for (Wrapper wrapper : Wrapper.values()) {
        map.put(wrapper, wrapper.wrap(bytes));
      }
      this.wrappedBackings = map;
    }

    static ViewSpec valid(String name, String text) {
      return new ViewSpec(name, text.getBytes(UTF_8), true);
    }

    static ViewSpec malformed(String name, byte[] bytes) {
      return new ViewSpec(name, bytes, false);
    }

    byte[] backing(Wrapper wrapper) {
      return wrappedBackings.get(wrapper);
    }

    Utf8Input view(Wrapper wrapper) {
      return Utf8Input.trusted(backing(wrapper), wrapper.prefix.length, bytes.length);
    }
  }

  private static final class Scenario {
    final String viewName;
    final byte[] backing;
    final int offset;
    final int length;
    final boolean valid;
    final int regionStart;
    final int regionEnd;
    final int altRegionStart;
    final int altRegionEnd;

    Scenario(
        String viewName,
        byte[] backing,
        int offset,
        int length,
        boolean valid,
        int regionStart,
        int regionEnd,
        int altRegionStart,
        int altRegionEnd) {
      this.viewName = viewName;
      this.backing = backing;
      this.offset = offset;
      this.length = length;
      this.valid = valid;
      this.regionStart = regionStart;
      this.regionEnd = regionEnd;
      this.altRegionStart = altRegionStart;
      this.altRegionEnd = altRegionEnd;
    }

    Utf8Input view() {
      return Utf8Input.trusted(backing, offset, length);
    }

    @Override
    public String toString() {
      return viewName
          + "(off="
          + offset
          + ",len="
          + length
          + ",r=["
          + regionStart
          + ","
          + regionEnd
          + "))";
    }
  }

  private static List<Scenario> buildScenarios(boolean compact) {
    List<Scenario> result = new ArrayList<>();
    for (ViewSpec spec : VIEWS) {
      Utf8InputScanner scanner = ((ArrayUtf8Input) spec.view(Wrapper.PLAIN)).scanner();
      List<Integer> boundaries = new ArrayList<>();
      for (int i = 0; i <= spec.bytes.length; i++) {
        if (scanner.isCodePointBoundary(i)) {
          boundaries.add(i);
        }
      }
      int len = spec.bytes.length;
      int first = boundaries.size() > 1 ? boundaries.get(1) : 0;
      int prevLast = boundaries.size() > 1 ? boundaries.get(boundaries.size() - 2) : len;
      int mid = boundaries.get(boundaries.size() / 2);

      Set<Long> regions = new LinkedHashSet<>();
      regions.add(pack(0, len));
      regions.add(pack(first, len));
      regions.add(pack(0, prevLast));
      if (first <= prevLast) {
        regions.add(pack(first, prevLast));
      }
      if (!compact) {
        regions.add(pack(mid, mid));
        for (int i = 0; i + 1 < len && regions.size() < 8; i++) {
          if (spec.bytes[i] == '\r' && spec.bytes[i + 1] == '\n') {
            regions.add(pack(i + 1, len));
            if (regions.size() < 8) {
              regions.add(pack(0, i + 1));
            }
          }
        }
        if (!spec.valid) {
          for (int i = 0; i < len && regions.size() < 8; i++) {
            long decoded = scanner.decodeForward(i);
            int next = InputScanner.position(decoded);
            if (InputScanner.codePoint(decoded) == 0xFFFD && next == i + 1) {
              regions.add(pack(i, len));
              if (regions.size() < 8) {
                regions.add(pack(0, next));
              }
              if (regions.size() < 8) {
                regions.add(pack(i, next));
              }
            }
            i = next - 1;
          }
        }
      }
      List<Long> regionList = new ArrayList<>(regions);
      int maxRegions = compact ? 4 : 8;
      if (regionList.size() > maxRegions) {
        regionList = regionList.subList(0, maxRegions);
      }
      for (int idx = 0; idx < regionList.size(); idx++) {
        long r = regionList.get(idx);
        long alt = regionList.get((idx + 1) % regionList.size());
        int rs = (int) (r >>> 32);
        int re = (int) r;
        int as = (int) (alt >>> 32);
        int ae = (int) alt;
        Wrapper[] wrappers =
            compact ? new Wrapper[] {Wrapper.UTF8, Wrapper.WORD} : Wrapper.values();
        for (Wrapper wrapper : wrappers) {
          result.add(
              new Scenario(
                  spec.name + "[" + wrapper + "]",
                  spec.backing(wrapper),
                  wrapper.prefix.length,
                  len,
                  spec.valid,
                  rs,
                  re,
                  as,
                  ae));
        }
      }
    }
    return List.copyOf(result);
  }

  private static long pack(int start, int end) {
    return ((long) start << 32) | (end & 0xffffffffL);
  }
}

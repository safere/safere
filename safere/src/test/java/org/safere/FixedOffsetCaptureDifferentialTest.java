// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Test;

/**
 * Differential oracle tests verifying {@link FixedOffsetCaptures} against engine replay ({@code
 * fixedOffsetCaptures(false)}) and {@link java.util.regex.Pattern} across String, regions, and
 * UTF-8 (validated and malformed trusted inputs).
 */
@DisabledForCrosscheck("uses engine-path options and compares directly against java.util.regex")
class FixedOffsetCaptureDifferentialTest {

  private static final EnginePathOptions DISABLED =
      EnginePathOptions.builder().fixedOffsetCaptures(false).build();

  private static final List<String> CATALOGUE_PATTERNS =
      List.of(
          "\\b(\\w+)\\b",
          "\"([^\"]*)\"",
          "prefix([a-z]+)suffix",
          "(\\d{4})-(\\d{2})-(\\d{2})",
          "(error:\\[)[A-Z](\\] code:500)",
          "(^|[^#])(#!customTag)",
          "foo(bar|baz)",
          "foo(bar|quux)",
          "(é)x",
          "(\uD83D\uDE00)x",
          "(?i)k(a)k",
          "(?iu)k(a)k",
          "(?iu)s(a)s",
          "(?iu)\u00DF(a)\u00DF",
          "(?iu)\u0130(a)x",
          "\\uFFFD(a)\\uFFFD",
          "[^\"]*(a)[^\"]",
          "[\\uD800-\\uDFFF](a)x",
          "(a|)b",
          "((a)(b))",
          "((a+)(b))",
          "(a+?)b",
          "()",
          "(\\b)",
          "(a*)",
          "(fo|foo)",
          "(a|ab)",
          "(a+?)",
          "(a*?)",
          "(?:a|ab)()",
          "(?:a|ab)(c?)",
          "(a)$",
          "(?m)^(a+)$",
          "((?:a?)*b)",
          "(a)+",
          "(a){3}",
          "(a)?b",
          "(a)|b",
          "(a){0}b",
          "(\\w+)@(\\w+)");

  private static final List<String> STRING_INPUTS =
      List.of(
          "",
          "a",
          "b",
          "ab",
          "abc",
          "ab c",
          "aab",
          "aaa",
          "foo",
          "hello world",
          "\"quoted\" \"\" \"é😀\"",
          "xxprefixabcsuffix yy prefixzsuffix",
          "date 2026-12-10 and 1999-01-02",
          "error:[Z] code:500",
          "#!customTag and x#!customTag and ##!customTag",
          "foobar fooquux foobaz",
          "éx \uD83D\uDE00x",
          "kak KaK \u212AaK sas \u017FaS \u00DFa\u1E9E \u0130ax",
          "\uFFFDa\uFFFD",
          "\uD800ax \uD83D\uDE00 \uD83Dax",
          "a\r\na\na\ra\u0085a\u2028a\u2029",
          "user@host foo@bar");

  @Test
  void stringOperationsAgreeWithEngineOracleAndJdk() {
    for (String regex : CATALOGUE_PATTERNS) {
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (String input : STRING_INPUTS) {
        // Use a fresh Pattern per operation sequence so sticky hints cannot mask cold behavior.
        assertMatchesAndLookingAt(regex, jdkPattern, input);
        assertFindLoopAndSnapshots(regex, jdkPattern, input);
        assertReplacements(regex, jdkPattern, input);
      }
    }
  }

  @Test
  void regionModesIncludingSplitSurrogatesAgreeWithEngineOracle() {
    List<String> regionPatterns =
        List.of(
            "\\b(\\w+)\\b",
            "\"([^\"]*)\"",
            "(a+?)b",
            "(fo|foo)",
            "(a|ab)",
            "(a+?)",
            "(a*?)",
            "(?:a|ab)()",
            "(?:a|ab)(c?)",
            "(a)$",
            "(?m)^(a+)$",
            "(\uD83D\uDE00)x",
            "[\\uD800-\\uDFFF](a)x",
            "(^|[^#])(#!customTag)",
            "((?:a?)*b)");
    List<String> regionInputs =
        List.of(
            "xx\"abc\"yy",
            "z\r\naab\r\nz",
            "x\uD83D\uDE00ax!",
            "a\uD83D\uDE00x\uD83D\uDE00b",
            "prefix#!customTag!",
            "xxfooyy",
            "xxabcyy",
            "xxaaayy");

    for (String regex : regionPatterns) {
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (String input : regionInputs) {
        int len = input.length();
        int[] starts = {0, Math.min(1, len), Math.min(2, len)};
        int[] ends = {Math.min(len, Math.max(1, len - 1)), Math.max(0, len - 2), len};
        for (int s : starts) {
          for (int e : ends) {
            if (s > e) {
              continue;
            }
            boolean splitSurrogate =
                isSplitSurrogateBoundary(input, s) || isSplitSurrogateBoundary(input, e);
            for (boolean transparent : new boolean[] {false, true}) {
              for (boolean anchoring : new boolean[] {false, true}) {
                Pattern derived = Pattern.compile(regex);
                Pattern oracle = Pattern.compile(regex, 0, DISABLED);
                assertRegionMatches(
                    derived,
                    oracle,
                    splitSurrogate ? null : jdkPattern,
                    input,
                    s,
                    e,
                    transparent,
                    anchoring);
              }
            }
          }
        }
      }
    }
  }

  @Test
  void utf8ValidatedAndMalformedTrustedInputsAgreeWithEngineOracle() {
    List<String> utf8Inputs =
        List.of(
            "",
            "hello world",
            "\"quoted\" \"é😀\"",
            "prefixabcsuffix",
            "2026-12-10",
            "error:[A] code:500",
            "#!customTag x#!customTag",
            "foobar fooquux",
            "éx \uD83D\uDE00x",
            "kak \u212AaK sas \u017FaS \u00DFa\u1E9E",
            "\uFFFDa\uFFFD",
            "a\r\na\n",
            "aab",
            "aaa",
            "foo",
            "ab",
            "abc",
            "user@host");

    for (String regex : CATALOGUE_PATTERNS) {
      for (String text : utf8Inputs) {
        byte[] bytes = text.getBytes(UTF_8);
        assertUtf8AllOps(regex, Utf8Input.validated(bytes), bytes);
        if (bytes.length >= 2) {
          int regionStart = nextUtf8Boundary(bytes, 0);
          int regionEnd = prevUtf8Boundary(bytes, bytes.length);
          if (regionStart <= regionEnd) {
            assertUtf8Region(regex, Utf8Input.validated(bytes), regionStart, regionEnd);
          }
        }
      }
    }

    // Malformed trusted UTF-8 byte sequences: invalid bytes decode to U+FFFD with width 1 while
    // valid U+FFFD (EF BF BD) has width 3. Verify derived vs engine oracle agree identically.
    List<byte[]> malformedInputs =
        List.of(
            new byte[] {(byte) 0xFF, 'a', (byte) 0xFE},
            new byte[] {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD, 'a', (byte) 0x80},
            new byte[] {(byte) 0xC0, 'a', (byte) 0xEF, (byte) 0xBF, (byte) 0xBD},
            new byte[] {'"', (byte) 0xFF, 'x', (byte) 0xE0, '"'},
            new byte[] {(byte) 0xFF, '#', '!', 'c', 'u', 's', 't', 'o', 'm', 'T', 'a', 'g'});
    List<String> malformedPatterns =
        List.of("\\uFFFD(a)\\uFFFD", "\"([^\"]*)\"", "[^x](a)[^x]", "(^|[^#])(#!customTag)");
    for (String regex : malformedPatterns) {
      for (byte[] raw : malformedInputs) {
        assertUtf8AllOps(regex, Utf8Input.trusted(raw), raw);
      }
    }
  }

  @Test
  void usePatternMidMatchDoesNotApplyNewTableToOldMatch() {
    Pattern p1 = Pattern.compile("prefix([a-z]+)suffix");
    Pattern p2 = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    Pattern p3 = Pattern.compile("(\\w+)@(\\w+)");

    Matcher actual = p1.matcher("prefixabcsuffix 2026-12-10 user@host");
    java.util.regex.Matcher expected =
        java.util.regex.Pattern.compile(p1.pattern())
            .matcher("prefixabcsuffix 2026-12-10 user@host");

    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    // Switch pattern BEFORE resolving inner captures on p1's match.
    actual.usePattern(p2);
    expected.usePattern(java.util.regex.Pattern.compile(p2.pattern()));
    assertThat(actual.start()).isEqualTo(expected.start());
    assertThat(actual.end()).isEqualTo(expected.end());
    for (int g = 1; g <= p2.numGroups(); g++) {
      assertThat(actual.start(g)).isEqualTo(expected.start(g)).isEqualTo(-1);
      assertThat(actual.end(g)).isEqualTo(expected.end(g)).isEqualTo(-1);
      assertThat(actual.group(g)).isEqualTo(expected.group(g)).isNull();
    }

    // Next find uses p2 and derives all 3 groups.
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    assertSameGroups(actual, expected, "usePattern->p2");

    // Switch to non-derivable p3 mid-stream.
    actual.usePattern(p3);
    expected.usePattern(java.util.regex.Pattern.compile(p3.pattern()));
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    assertSameGroups(actual, expected, "usePattern->p3");

    // Switch back to derivable p1 and reset.
    actual.usePattern(p1).reset();
    expected.usePattern(java.util.regex.Pattern.compile(p1.pattern())).reset();
    assertThat(actual.find()).isEqualTo(expected.find()).isTrue();
    assertSameGroups(actual, expected, "usePattern->p1");
  }

  private static void assertMatchesAndLookingAt(
      String regex, java.util.regex.Pattern jdkPattern, String input) {
    Pattern derived = Pattern.compile(regex);
    Pattern oracle = Pattern.compile(regex, 0, DISABLED);

    Matcher dm = derived.matcher(input);
    Matcher om = oracle.matcher(input);
    java.util.regex.Matcher jm = jdkPattern.matcher(input);
    boolean dMatched = dm.matches();
    assertThat(dMatched).as("matches /%s/ on %s", regex, input).isEqualTo(om.matches());
    if (!isKnownJdkCaseDivergence(regex, input)) {
      assertThat(dMatched).as("matches vs JDK /%s/ on %s", regex, input).isEqualTo(jm.matches());
    }
    if (dMatched) {
      assertSameGroups(dm, om, "matches " + regex);
      assertSameGroups(dm.toMatchResult(), om.toMatchResult(), "matches snapshot " + regex);
      if (!isKnownJdkCaseDivergence(regex, input)) {
        assertSameGroups(dm, jm, "matches vs JDK " + regex);
      }
    }

    Matcher dl = Pattern.compile(regex).matcher(input);
    Matcher ol = Pattern.compile(regex, 0, DISABLED).matcher(input);
    java.util.regex.Matcher jl = jdkPattern.matcher(input);
    boolean dLook = dl.lookingAt();
    assertThat(dLook).as("lookingAt /%s/ on %s", regex, input).isEqualTo(ol.lookingAt());
    if (!isKnownJdkCaseDivergence(regex, input)) {
      assertThat(dLook).as("lookingAt vs JDK /%s/ on %s", regex, input).isEqualTo(jl.lookingAt());
    }
    if (dLook) {
      assertSameGroups(dl, ol, "lookingAt " + regex);
      assertSameGroups(dl.toMatchResult(), ol.toMatchResult(), "lookingAt snapshot " + regex);
      if (!isKnownJdkCaseDivergence(regex, input)) {
        assertSameGroups(dl, jl, "lookingAt vs JDK " + regex);
      }
    }
  }

  private static void assertFindLoopAndSnapshots(
      String regex, java.util.regex.Pattern jdkPattern, String input) {
    Pattern derived = Pattern.compile(regex);
    Pattern oracle = Pattern.compile(regex, 0, DISABLED);
    Matcher df = derived.matcher(input);
    Matcher of = oracle.matcher(input);
    java.util.regex.Matcher jf = jdkPattern.matcher(input);
    boolean checkJdk = !isKnownJdkCaseDivergence(regex, input);

    List<MatchResult> derivedSnapshots = new ArrayList<>();
    List<MatchResult> oracleSnapshots = new ArrayList<>();
    while (true) {
      boolean found = df.find();
      assertThat(found).as("find /%s/ on %s", regex, input).isEqualTo(of.find());
      if (checkJdk) {
        assertThat(found).as("find vs JDK /%s/ on %s", regex, input).isEqualTo(jf.find());
      }
      if (!found) {
        break;
      }
      MatchResult ds = df.toMatchResult();
      MatchResult os = of.toMatchResult();
      derivedSnapshots.add(ds);
      oracleSnapshots.add(os);
      assertSameGroups(df, of, "find " + regex);
      if (checkJdk) {
        assertSameGroups(df, jf, "find vs JDK " + regex);
      }
    }
    // Verify snapshot independence after the matcher advances to exhaustion.
    for (int i = 0; i < derivedSnapshots.size(); i++) {
      assertSameGroups(
          derivedSnapshots.get(i), oracleSnapshots.get(i), "snapshot[" + i + "] " + regex);
    }

    // Verify results() stream matches oracle.
    List<MatchResult> dStream = Pattern.compile(regex).matcher(input).results().toList();
    List<MatchResult> oStream =
        Pattern.compile(regex, 0, DISABLED).matcher(input).results().toList();
    assertThat(dStream).hasSameSizeAs(oStream);
    for (int i = 0; i < dStream.size(); i++) {
      assertSameGroups(dStream.get(i), oStream.get(i), "results[" + i + "] " + regex);
    }

    // Verify find(int) from middle offset.
    if (!input.isEmpty()) {
      int mid = input.length() / 2;
      Matcher dfMid = Pattern.compile(regex).matcher(input);
      Matcher ofMid = Pattern.compile(regex, 0, DISABLED).matcher(input);
      boolean foundMid = dfMid.find(mid);
      assertThat(foundMid).isEqualTo(ofMid.find(mid));
      if (foundMid) {
        assertSameGroups(dfMid, ofMid, "find(mid) " + regex);
      }
    }
  }

  private static void assertReplacements(
      String regex, java.util.regex.Pattern jdkPattern, String input) {
    Pattern derived = Pattern.compile(regex);
    Pattern oracle = Pattern.compile(regex, 0, DISABLED);
    String template = derived.numGroups() >= 2 ? "<$1|$2>" : "<$1>";
    boolean checkJdk = !isKnownJdkCaseDivergence(regex, input);

    String dAll = derived.matcher(input).replaceAll(template);
    String oAll = oracle.matcher(input).replaceAll(template);
    assertThat(dAll).as("replaceAll /%s/ on %s", regex, input).isEqualTo(oAll);
    if (checkJdk) {
      assertThat(dAll)
          .as("replaceAll vs JDK /%s/ on %s", regex, input)
          .isEqualTo(jdkPattern.matcher(input).replaceAll(template));
    }

    String dFirst = Pattern.compile(regex).matcher(input).replaceFirst(template);
    String oFirst = Pattern.compile(regex, 0, DISABLED).matcher(input).replaceFirst(template);
    assertThat(dFirst).as("replaceFirst /%s/ on %s", regex, input).isEqualTo(oFirst);

    String dFn =
        Pattern.compile(regex)
            .matcher(input)
            .replaceAll(mr -> "[" + mr.start(1) + ":" + mr.end(1) + ":" + mr.group(1) + "]");
    String oFn =
        Pattern.compile(regex, 0, DISABLED)
            .matcher(input)
            .replaceAll(mr -> "[" + mr.start(1) + ":" + mr.end(1) + ":" + mr.group(1) + "]");
    assertThat(dFn).as("replaceAll(fn) /%s/ on %s", regex, input).isEqualTo(oFn);

    StringBuilder dBuf = new StringBuilder();
    Matcher dm = Pattern.compile(regex).matcher(input);
    while (dm.find()) {
      dm.appendReplacement(dBuf, template);
    }
    dm.appendTail(dBuf);
    assertThat(dBuf.toString()).as("appendReplacement /%s/ on %s", regex, input).isEqualTo(oAll);
  }

  private static void assertRegionMatches(
      Pattern derived,
      Pattern oracle,
      java.util.regex.Pattern jdkPattern,
      String input,
      int start,
      int end,
      boolean transparent,
      boolean anchoring) {
    Matcher df =
        derived
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    Matcher of =
        oracle
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    java.util.regex.Matcher jf =
        jdkPattern == null
            ? null
            : jdkPattern
                .matcher(input)
                .region(start, end)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);

    while (true) {
      boolean found = df.find();
      assertThat(found).isEqualTo(of.find());
      if (jf != null) {
        assertThat(found).isEqualTo(jf.find());
      }
      if (!found) {
        break;
      }
      assertSameGroups(df, of, "region find " + derived.pattern());
      if (jf != null) {
        assertSameGroups(df, jf, "region find vs JDK " + derived.pattern());
      }
    }

    Matcher dm =
        Pattern.compile(derived.pattern())
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    Matcher om =
        Pattern.compile(derived.pattern(), 0, DISABLED)
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    boolean m = dm.matches();
    assertThat(m).isEqualTo(om.matches());
    if (m) {
      assertSameGroups(dm, om, "region matches " + derived.pattern());
    }

    Matcher dl =
        Pattern.compile(derived.pattern())
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    Matcher ol =
        Pattern.compile(derived.pattern(), 0, DISABLED)
            .matcher(input)
            .region(start, end)
            .useTransparentBounds(transparent)
            .useAnchoringBounds(anchoring);
    boolean l = dl.lookingAt();
    assertThat(l).isEqualTo(ol.lookingAt());
    if (l) {
      assertSameGroups(dl, ol, "region lookingAt " + derived.pattern());
    }
  }

  private static void assertUtf8AllOps(String regex, Utf8Input input, byte[] rawBytes) {
    Pattern derived = Pattern.compile(regex);
    Pattern oracle = Pattern.compile(regex, 0, DISABLED);

    Utf8Matcher dm = derived.matcher(input);
    Utf8Matcher om = oracle.matcher(input);
    boolean m = dm.matches();
    assertThat(m).as("UTF-8 matches /%s/", regex).isEqualTo(om.matches());
    if (m) {
      assertSameUtf8Groups(dm, om, "UTF-8 matches " + regex);
    }

    Utf8Matcher dl = Pattern.compile(regex).matcher(input);
    Utf8Matcher ol = Pattern.compile(regex, 0, DISABLED).matcher(input);
    boolean l = dl.lookingAt();
    assertThat(l).as("UTF-8 lookingAt /%s/", regex).isEqualTo(ol.lookingAt());
    if (l) {
      assertSameUtf8Groups(dl, ol, "UTF-8 lookingAt " + regex);
    }

    Utf8Matcher df = Pattern.compile(regex).matcher(input);
    Utf8Matcher of = Pattern.compile(regex, 0, DISABLED).matcher(input);
    ByteArrayOutputStream dOut = new ByteArrayOutputStream();
    ByteArrayOutputStream oOut = new ByteArrayOutputStream();
    Utf8Input repl =
        Utf8Input.trusted((derived.numGroups() >= 2 ? "<$1|$2>" : "<$1>").getBytes(UTF_8));
    while (true) {
      boolean found = df.find();
      assertThat(found).as("UTF-8 find /%s/", regex).isEqualTo(of.find());
      if (!found) {
        break;
      }
      assertSameUtf8Groups(df, of, "UTF-8 find " + regex);
      df.appendReplacement(dOut::write, repl);
      of.appendReplacement(oOut::write, repl);
    }
    df.appendTail(dOut::write);
    of.appendTail(oOut::write);
    assertThat(dOut.toByteArray())
        .as("UTF-8 appendReplacement /%s/ len=%d", regex, rawBytes.length)
        .isEqualTo(oOut.toByteArray());
  }

  private static void assertUtf8Region(String regex, Utf8Input input, int start, int end) {
    Utf8Matcher df = Pattern.compile(regex).matcher(input).region(start, end);
    Utf8Matcher of = Pattern.compile(regex, 0, DISABLED).matcher(input).region(start, end);
    while (true) {
      boolean found = df.find();
      assertThat(found).as("UTF-8 region find /%s/", regex).isEqualTo(of.find());
      if (!found) {
        break;
      }
      assertSameUtf8Groups(df, of, "UTF-8 region find " + regex);
    }

    // Also exercise transparent and non-anchoring region bounds on the underlying UTF-8 Matcher.
    ArrayUtf8Input arrayInput = (ArrayUtf8Input) input;
    for (boolean transparent : new boolean[] {false, true}) {
      for (boolean anchoring : new boolean[] {false, true}) {
        if (!transparent && anchoring) {
          continue;
        }
        Matcher dm =
            new Matcher(Pattern.compile(regex), arrayInput.scanner())
                .region(start, end)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
        Matcher om =
            new Matcher(Pattern.compile(regex, 0, DISABLED), arrayInput.scanner())
                .region(start, end)
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
        while (true) {
          boolean found = dm.find();
          assertThat(found)
              .as(
                  "UTF-8 region find /%s/ transparent=%s anchoring=%s",
                  regex, transparent, anchoring)
              .isEqualTo(om.find());
          if (!found) {
            break;
          }
          assertSameUtf8MatcherGroups(
              dm,
              om,
              "UTF-8 region find "
                  + regex
                  + " transparent="
                  + transparent
                  + " anchoring="
                  + anchoring);
        }
      }
    }
  }

  private static void assertSameGroups(MatchResult actual, MatchResult expected, String context) {
    assertThat(actual.groupCount()).as(context).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g)).as("%s start(%d)", context, g).isEqualTo(expected.start(g));
      assertThat(actual.end(g)).as("%s end(%d)", context, g).isEqualTo(expected.end(g));
      assertThat(actual.group(g)).as("%s group(%d)", context, g).isEqualTo(expected.group(g));
    }
  }

  private static void assertSameUtf8Groups(
      Utf8Matcher actual, Utf8Matcher expected, String context) {
    assertThat(actual.groupCount()).as(context).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g)).as("%s start(%d)", context, g).isEqualTo(expected.start(g));
      assertThat(actual.end(g)).as("%s end(%d)", context, g).isEqualTo(expected.end(g));
    }
  }

  private static void assertSameUtf8MatcherGroups(
      Matcher actual, Matcher expected, String context) {
    assertThat(actual.groupCount()).as(context).isEqualTo(expected.groupCount());
    for (int g = 0; g <= expected.groupCount(); g++) {
      assertThat(actual.start(g)).as("%s start(%d)", context, g).isEqualTo(expected.start(g));
      assertThat(actual.end(g)).as("%s end(%d)", context, g).isEqualTo(expected.end(g));
    }
  }

  private static boolean isSplitSurrogateBoundary(String s, int index) {
    return index > 0
        && index < s.length()
        && Character.isHighSurrogate(s.charAt(index - 1))
        && Character.isLowSurrogate(s.charAt(index));
  }

  private static boolean isKnownJdkCaseDivergence(String regex, String input) {
    // JDK's UNICODE_CASE uses Character.toUpperCase/toLowerCase rather than Unicode simple fold
    // for U+0130 (İ) and U+1E9E (ẞ) on some JDK versions.
    return regex.contains("\u0130")
        || regex.contains("\u00DF")
        || (input.contains("\uD83D\uDE00") && regex.contains("\\uD800"));
  }

  private static int nextUtf8Boundary(byte[] bytes, int pos) {
    int i = pos + 1;
    while (i < bytes.length && (bytes[i] & 0xC0) == 0x80) {
      i++;
    }
    return i;
  }

  private static int prevUtf8Boundary(byte[] bytes, int pos) {
    int i = pos - 1;
    while (i > 0 && (bytes[i] & 0xC0) == 0x80) {
      i--;
    }
    return i;
  }
}

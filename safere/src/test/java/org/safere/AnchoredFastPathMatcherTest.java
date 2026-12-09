// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Regression tests for anchored {@link Matcher#matches()} and {@link Matcher#lookingAt()} fast
 * paths, region outlining, capture-array sizing, and matcher reuse across literal, character-class,
 * and ShiftDfa patterns on both String and UTF-8 inputs.
 */
class AnchoredFastPathMatcherTest {

  private static final String EMOJI = "\uD83D\uDE00";

  @ParameterizedTest
  @CsvSource({
    "hello_world_1234, hello_world_1234, true, true, 16",
    "hello_world_1234, hello_world_1234_tail, false, true, 16",
    "hello_world_1234, hello_world_9999, false, false, -1",
    "hello_world_1234, hello, false, false, -1",
    "'', '', true, true, 0",
    "'', abc, false, true, 0",
    "^hello, hello, true, true, 5",
    "^hello, hello_tail, false, true, 5",
    "^hello, xhello, false, false, -1",
    "(?i)Hello_World, hello_world, true, true, 11",
    "(?i)Hello_World, HELLO_WORLD!, false, true, 11",
    "(?i)Hello_World, hello_worlx, false, false, -1",
    "(?iu)café, CAFÉ, true, true, 4",
    "(?iu)café, CAFÉ!, false, true, 4",
    "(?iu)café, cafe, false, false, -1",
    "(?iu)äöüéà, ÄÖÜÉÀ, true, true, 5",
    "(?iu)äöüéà, ÄÖÜÉÀ_more, false, true, 5",
    "(?iu)äöüéà, ÄÖÜ, false, false, -1",
    "(?iu)äöüéà, ÄÖÜÉX, false, false, -1"
  })
  void literalMatchesAndLookingAtOnStringRegionAndUtf8(
      String regex, String input, boolean expectMatches, boolean expectLookingAt, int expectedEnd) {
    Pattern pattern = Pattern.compile(regex);

    // Non-region String
    Matcher sm = pattern.matcher(input);
    assertThat(sm.matches()).isEqualTo(expectMatches);
    if (expectMatches) {
      assertThat(sm.start()).isZero();
      assertThat(sm.end()).isEqualTo(input.length());
      assertThat(sm.group()).isEqualTo(input);
    } else {
      assertThatThrownBy(sm::start).isInstanceOf(IllegalStateException.class);
    }
    assertThat(sm.lookingAt()).isEqualTo(expectLookingAt);
    if (expectLookingAt) {
      assertThat(sm.start()).isZero();
      assertThat(sm.end()).isEqualTo(expectedEnd);
    } else {
      assertThatThrownBy(sm::start).isInstanceOf(IllegalStateException.class);
    }

    // Region String (with prefix/suffix padding so regionStart > 0 and regionEnd < text.length())
    String padded = "<<<" + input + ">>>";
    Matcher rm = pattern.matcher(padded).region(3, 3 + input.length());
    assertThat(rm.matches()).isEqualTo(expectMatches);
    if (expectMatches) {
      assertThat(rm.start()).isEqualTo(3);
      assertThat(rm.end()).isEqualTo(3 + input.length());
      assertThat(rm.group()).isEqualTo(input);
    } else {
      assertThatThrownBy(rm::start).isInstanceOf(IllegalStateException.class);
    }
    assertThat(rm.lookingAt()).isEqualTo(expectLookingAt);
    if (expectLookingAt) {
      assertThat(rm.start()).isEqualTo(3);
      assertThat(rm.end()).isEqualTo(3 + expectedEnd);
    } else {
      assertThatThrownBy(rm::start).isInstanceOf(IllegalStateException.class);
    }

    // UTF-8 non-region and region
    byte[] rawBytes = input.getBytes(UTF_8);
    Utf8Matcher um = pattern.matcher(Utf8Input.validated(rawBytes));
    assertThat(um.matches()).isEqualTo(expectMatches);
    if (expectMatches) {
      assertThat(um.start()).isZero();
      assertThat(um.end()).isEqualTo(rawBytes.length);
    }
    assertThat(um.lookingAt()).isEqualTo(expectLookingAt);
    if (expectLookingAt) {
      assertThat(um.start()).isZero();
      assertThat(um.end()).isEqualTo(input.substring(0, expectedEnd).getBytes(UTF_8).length);
    }

    byte[] paddedBytes = padded.getBytes(UTF_8);
    Utf8Matcher urm =
        pattern.matcher(Utf8Input.validated(paddedBytes)).region(3, 3 + rawBytes.length);
    assertThat(urm.matches()).isEqualTo(expectMatches);
    if (expectMatches) {
      assertThat(urm.start()).isEqualTo(3);
      assertThat(urm.end()).isEqualTo(3 + rawBytes.length);
    }
    assertThat(urm.lookingAt()).isEqualTo(expectLookingAt);
    if (expectLookingAt) {
      assertThat(urm.start()).isEqualTo(3);
      assertThat(urm.end()).isEqualTo(3 + input.substring(0, expectedEnd).getBytes(UTF_8).length);
    }
  }

  @Test
  void unicodeSimpleFoldAsciiLiteralMatchesKelvinAndLongS() {
    Pattern kPat = Pattern.compile("(?iu)k");
    assertThat(kPat.matcher("\u212A").matches()).isTrue();
    assertThat(kPat.matcher("\u212Ax").lookingAt()).isTrue();
    Matcher km = kPat.matcher("!\u212A!").region(1, 2);
    assertThat(km.matches()).isTrue();
    assertThat(km.start()).isEqualTo(1);
    assertThat(km.end()).isEqualTo(2);

    Pattern sPat = Pattern.compile("(?iu)s");
    assertThat(sPat.matcher("\u017F").matches()).isTrue();
    assertThat(sPat.matcher("\u017Fx").lookingAt()).isTrue();
    Utf8Matcher usm = sPat.matcher(Utf8Input.validated("\u017F".getBytes(UTF_8)));
    assertThat(usm.matches()).isTrue();
    assertThat(usm.end()).isEqualTo("\u017F".getBytes(UTF_8).length);
  }

  @Test
  void singleCharClassMatchesLookingAtAndStartAnchoredFindAcrossBmpAndSupplementary() {
    Pattern ascii = Pattern.compile("[a-z]");
    assertThat(ascii.matcher("k").matches()).isTrue();
    assertThat(ascii.matcher("kk").matches()).isFalse();
    assertThat(ascii.matcher("").matches()).isFalse();
    assertThat(ascii.matcher("9").matches()).isFalse();
    assertThat(ascii.matcher("k9").lookingAt()).isTrue();
    Matcher am = ascii.matcher("k9");
    assertThat(am.lookingAt()).isTrue();
    assertThat(am.start()).isZero();
    assertThat(am.end()).isEqualTo(1);
    assertThat(ascii.matcher(EMOJI).matches()).isFalse();
    assertThat(ascii.matcher(EMOJI).lookingAt()).isFalse();

    // Region single char class
    Matcher arm = ascii.matcher("99k99").region(2, 3);
    assertThat(arm.matches()).isTrue();
    assertThat(arm.start()).isEqualTo(2);
    assertThat(arm.end()).isEqualTo(3);
    assertThat(arm.region(2, 4).matches()).isFalse();
    assertThat(arm.lookingAt()).isTrue();
    assertThat(arm.start()).isEqualTo(2);
    assertThat(arm.end()).isEqualTo(3);

    // Supplementary code point in single character class (length 2 in UTF-16, 4 in UTF-8)
    Pattern supp = Pattern.compile("[a" + EMOJI + "]");
    Matcher sm = supp.matcher(EMOJI);
    assertThat(sm.matches()).isTrue();
    assertThat(sm.start()).isZero();
    assertThat(sm.end()).isEqualTo(2);
    assertThat(supp.matcher(EMOJI + "x").matches()).isFalse();
    Matcher sla = supp.matcher(EMOJI + "x");
    assertThat(sla.lookingAt()).isTrue();
    assertThat(sla.start()).isZero();
    assertThat(sla.end()).isEqualTo(2);

    // Region & UTF-8 supplementary single character class
    Matcher srm = supp.matcher("!" + EMOJI + "!").region(1, 3);
    assertThat(srm.matches()).isTrue();
    assertThat(srm.start()).isEqualTo(1);
    assertThat(srm.end()).isEqualTo(3);

    byte[] emojiBytes = EMOJI.getBytes(UTF_8);
    Utf8Matcher usm = supp.matcher(Utf8Input.validated(emojiBytes));
    assertThat(usm.matches()).isTrue();
    assertThat(usm.start()).isZero();
    assertThat(usm.end()).isEqualTo(emojiBytes.length);
    Utf8Matcher usla = supp.matcher(Utf8Input.validated((EMOJI + "x").getBytes(UTF_8)));
    assertThat(usla.lookingAt()).isTrue();
    assertThat(usla.end()).isEqualTo(emojiBytes.length);

    // Start-anchored single char class find() exercises matchSingleCharClass(matcher, false)
    Pattern anchored = Pattern.compile("^[a-z]");
    Matcher af = anchored.matcher("k9");
    assertThat(af.find()).isTrue();
    assertThat(af.start()).isZero();
    assertThat(af.end()).isEqualTo(1);
    assertThat(af.find()).isFalse();
    assertThat(anchored.matcher("9k").find()).isFalse();
  }

  @Test
  void quantifiedCharClassMatchesAcrossAsciiNonAsciiSupplementaryAndEmpty() {
    Pattern plus = Pattern.compile("[a-z0-9_]+");
    Pattern star = Pattern.compile("[a-z0-9_]*");
    Pattern unicodePlus = Pattern.compile("[a-z\u00e9" + EMOJI + "]+");

    // Empty inputs
    assertThat(plus.matcher("").matches()).isFalse();
    assertThat(plus.matcher("abc").region(1, 1).matches()).isFalse();
    assertThat(plus.matcher(Utf8Input.validated(new byte[0])).matches()).isFalse();

    Matcher starEmpty = star.matcher("");
    assertThat(starEmpty.matches()).isTrue();
    assertThat(starEmpty.start()).isZero();
    assertThat(starEmpty.end()).isZero();
    Matcher starRegionEmpty = star.matcher("xyz").region(2, 2);
    assertThat(starRegionEmpty.matches()).isTrue();
    assertThat(starRegionEmpty.start()).isEqualTo(2);
    assertThat(starRegionEmpty.end()).isEqualTo(2);
    Utf8Matcher starUtf8Empty = star.matcher(Utf8Input.validated(new byte[0]));
    assertThat(starUtf8Empty.matches()).isTrue();
    assertThat(starUtf8Empty.end()).isZero();

    // ASCII matches and failures (including ASCII < 64, 64..127, and >= 128)
    String ok = "0_az9_az";
    for (String bad : List.of("0_a!z", "0_a~z", "0_a\u00e9z", "0_a" + EMOJI + "z")) {
      assertThat(plus.matcher(bad).matches()).as(bad).isFalse();
      assertThat(plus.matcher("!!" + bad + "!!").region(2, 2 + bad.length()).matches())
          .as("region " + bad)
          .isFalse();
      assertThat(plus.matcher(Utf8Input.validated(bad.getBytes(UTF_8))).matches())
          .as("utf8 " + bad)
          .isFalse();
    }
    Matcher pm = plus.matcher(ok);
    assertThat(pm.matches()).isTrue();
    assertThat(pm.start()).isZero();
    assertThat(pm.end()).isEqualTo(ok.length());

    // Mixed ASCII + BMP non-ASCII + supplementary code points
    String mixed = "a\u00e9" + EMOJI + "z";
    Matcher um = unicodePlus.matcher(mixed);
    assertThat(um.matches()).isTrue();
    assertThat(um.start()).isZero();
    assertThat(um.end()).isEqualTo(mixed.length());
    assertThat(unicodePlus.matcher(mixed + "9").matches()).isFalse();

    Matcher urm = unicodePlus.matcher("##" + mixed + "##").region(2, 2 + mixed.length());
    assertThat(urm.matches()).isTrue();
    assertThat(urm.start()).isEqualTo(2);
    assertThat(urm.end()).isEqualTo(2 + mixed.length());

    byte[] mixedBytes = mixed.getBytes(UTF_8);
    Utf8Matcher uum = unicodePlus.matcher(Utf8Input.validated(mixedBytes));
    assertThat(uum.matches()).isTrue();
    assertThat(uum.end()).isEqualTo(mixedBytes.length);

    // Lone high surrogate must fail [a-z]+ and [a-z\u00e9😀]+
    String loneHigh = "a\uD83Dz";
    assertThat(plus.matcher(loneHigh).matches()).isFalse();
    assertThat(unicodePlus.matcher(loneHigh).matches()).isFalse();
  }

  @Test
  void shiftDfaMatchesLookingAtRegionsAndBoundsOnStringAndUtf8() {
    Pattern phone = Pattern.compile("\\d{3}-\\d{4}");
    Pattern ident = Pattern.compile("[a-z]+-\\d+");

    // Non-region String match & no-match (first call resolves LazyShiftDfa, second uses ShiftDfa)
    for (int i = 0; i < 3; i++) {
      Matcher m1 = phone.matcher("123-4567");
      assertThat(m1.matches()).isTrue();
      assertThat(m1.start()).isZero();
      assertThat(m1.end()).isEqualTo(8);
      assertThat(m1.group()).isEqualTo("123-4567");
      assertThat(phone.matcher("123-456x").matches()).isFalse();

      Matcher m2 = ident.matcher("abc-123");
      assertThat(m2.matches()).isTrue();
      assertThat(m2.end()).isEqualTo(7);
      assertThat(ident.matcher("abc_123").matches()).isFalse();
    }

    // Reused matcher on ShiftDfa (match -> no-match -> match -> lookingAt)
    Matcher reused = phone.matcher("123-4567");
    assertThat(reused.matches()).isTrue();
    assertThat(reused.reset("123-456x").matches()).isFalse();
    assertThatThrownBy(reused::start).isInstanceOf(IllegalStateException.class);
    assertThat(reused.reset("987-6543").matches()).isTrue();
    assertThat(reused.group()).isEqualTo("987-6543");
    assertThat(reused.reset("987-6543_extra").lookingAt()).isTrue();
    assertThat(reused.start()).isZero();
    assertThat(reused.end()).isEqualTo(8);

    // Region + anchoringBounds=false + transparentBounds=true fallbacks
    Matcher reg = phone.matcher("tel:123-4567!").region(4, 12);
    assertThat(reg.matches()).isTrue();
    assertThat(reg.start()).isEqualTo(4);
    assertThat(reg.end()).isEqualTo(12);
    assertThat(reg.group()).isEqualTo("123-4567");

    Matcher noAnchor = phone.matcher("123-4567").useAnchoringBounds(false);
    assertThat(noAnchor.matches()).isTrue();
    assertThat(noAnchor.end()).isEqualTo(8);

    Matcher transparent = phone.matcher("123-4567").useTransparentBounds(true);
    assertThat(transparent.matches()).isTrue();
    assertThat(transparent.end()).isEqualTo(8);

    // UTF-8 ShiftDfa match, no-match, and region
    Utf8Matcher u1 = phone.matcher(Utf8Input.validated("123-4567".getBytes(UTF_8)));
    assertThat(u1.matches()).isTrue();
    assertThat(u1.end()).isEqualTo(8);
    assertThat(phone.matcher(Utf8Input.validated("123-456x".getBytes(UTF_8))).matches()).isFalse();
    Utf8Matcher uReg =
        phone.matcher(Utf8Input.validated("xx123-4567yy".getBytes(UTF_8))).region(2, 10);
    assertThat(uReg.matches()).isTrue();
    assertThat(uReg.start()).isEqualTo(2);
    assertThat(uReg.end()).isEqualTo(10);
  }

  @Test
  void regionStateRestorationResetAndFullTextRegionContextCleanup() {
    // 1. Failed region matches()/lookingAt() must restore text and leave matcher reusable
    Pattern lit = Pattern.compile("hello");
    Matcher m = lit.matcher("xxhelloyy");
    m.region(0, 5);
    assertThat(m.matches()).isFalse();
    assertThat(m.lookingAt()).isFalse();
    assertThatThrownBy(m::start).isInstanceOf(IllegalStateException.class);
    // Re-regioning to the actual match works (proving savedText/savedTextScanner were restored)
    m.region(2, 7);
    assertThat(m.matches()).isTrue();
    assertThat(m.start()).isEqualTo(2);
    assertThat(m.end()).isEqualTo(7);
    assertThat(m.group()).isEqualTo("hello");
    // Resetting clears region back to full input
    m.reset("hello");
    assertThat(m.matches()).isTrue();
    assertThat(m.start()).isZero();
    assertThat(m.end()).isEqualTo(5);

    // 2. Anchoring bounds disabled with text anchors in sub-region
    Pattern anchored = Pattern.compile("^hello$");
    Matcher am = anchored.matcher("xxhelloyy").region(2, 7);
    assertThat(am.matches()).isTrue();
    am.useAnchoringBounds(false);
    assertThat(am.matches()).isFalse();
    assertThat(am.lookingAt()).isFalse();
    am.reset("hello");
    assertThat(am.matches()).isTrue();
    assertThat(am.lookingAt()).isTrue();

    // 3. Full-text-region context (transparent bounds) followed by reset and non-region matches()
    Pattern word = Pattern.compile("\\bhello\\b");
    Matcher tm = word.matcher("ahellob").region(1, 6).useTransparentBounds(true);
    assertThat(tm.matches()).isFalse();
    assertThat(tm.lookingAt()).isFalse();
    tm.reset("hello");
    assertThat(tm.matches()).isTrue();
    assertThat(tm.lookingAt()).isTrue();
  }

  @Test
  void captureGroupConstructorSizingAndInterleavedReuseAcrossUsePattern() {
    // ncap > 1 patterns exercise the non-specialized groups allocation branch
    Pattern multi = Pattern.compile("([a-z]+)-(?:(\\d+)|([A-Z]+))");
    Matcher m = multi.matcher("foo-123");
    assertThat(m.matches()).isTrue();
    assertThat(m.group(0)).isEqualTo("foo-123");
    assertThat(m.group(1)).isEqualTo("foo");
    assertThat(m.group(2)).isEqualTo("123");
    assertThat(m.group(3)).isNull();
    assertThat(m.start(3)).isEqualTo(-1);

    // Reused with alternate branch matched: group 2 must be reset to -1/null
    m.reset("bar-XYZ");
    assertThat(m.matches()).isTrue();
    assertThat(m.group(1)).isEqualTo("bar");
    assertThat(m.group(2)).isNull();
    assertThat(m.start(2)).isEqualTo(-1);
    assertThat(m.group(3)).isEqualTo("XYZ");

    // UTF-8 ncap > 1 constructor branch
    Utf8Matcher um = multi.matcher(Utf8Input.validated("foo-123".getBytes(UTF_8)));
    assertThat(um.matches()).isTrue();
    assertThat(um.start(1)).isZero();
    assertThat(um.end(1)).isEqualTo(3);
    assertThat(um.start(2)).isEqualTo(4);
    assertThat(um.end(2)).isEqualTo(7);
    assertThat(um.start(3)).isEqualTo(-1);

    // Reuse matcher across usePattern() from a capture pattern to a start-anchored literal
    Pattern capturePat = Pattern.compile("([a-z]+)\\d+");
    Matcher dm = capturePat.matcher("abc123");
    assertThat(dm.find()).isTrue();
    dm.usePattern(Pattern.compile("^abc"));
    assertThat(dm.matches()).isFalse();
    assertThat(dm.lookingAt()).isTrue();
    assertThat(dm.start()).isZero();
    assertThat(dm.end()).isEqualTo(3);
    dm.reset("abc123");
    assertThat(dm.find()).isTrue();
    assertThat(dm.start()).isZero();
    assertThat(dm.end()).isEqualTo(3);
    assertThat(dm.find()).isFalse();

    // Non-String CharSequence whose toString() does not match its charAt() content
    CharSequence custom =
        new CharSequence() {
          private final String backing = "hello_world";

          @Override
          public int length() {
            return backing.length();
          }

          @Override
          public char charAt(int index) {
            return backing.charAt(index);
          }

          @Override
          public CharSequence subSequence(int start, int end) {
            return backing.subSequence(start, end);
          }

          @Override
          public String toString() {
            return "NOT_THE_CONTENT";
          }
        };
    Matcher cm = Pattern.compile("hello_world").matcher(custom);
    assertThat(cm.matches()).isTrue();
    assertThat(cm.lookingAt()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    "ab, abab, 2, 2, 4, ab, Xab, XX",
    "[a-z], ab, 1, 1, 2, k, Xb, XX",
    "[a-z]+, ab99cd, 2, 4, 6, abc, X99cd, X99X",
    "\\d{3}-\\d{4}, 123-4567 987-6543, 8, 9, 17, 123-4567, X 987-6543, X X"
  })
  void postFastPathOperationSequencesAcrossStringRegionAndUtf8(
      String regex,
      String seqInput,
      int firstEnd,
      int secondStart,
      int secondEnd,
      String fullInput,
      String expectedReplaceFirst,
      String expectedReplaceAll) {
    Pattern pattern = Pattern.compile(regex);

    // 1. lookingAt() -> find() continuation (exercises rememberPreviousMatchEnd reading groups[1])
    Matcher m = pattern.matcher(seqInput);
    assertThat(m.lookingAt()).isTrue();
    assertThat(m.start()).isZero();
    assertThat(m.end()).isEqualTo(firstEnd);
    assertThat(m.find()).isTrue();
    assertThat(m.start()).isEqualTo(secondStart);
    assertThat(m.end()).isEqualTo(secondEnd);
    assertThat(m.find()).isFalse();

    // 2. Same sequence inside a non-zero region (with non-matching padding)
    String padded = "!!" + seqInput + "!!";
    Matcher rm = pattern.matcher(padded).region(2, 2 + seqInput.length());
    assertThat(rm.lookingAt()).isTrue();
    assertThat(rm.start()).isEqualTo(2);
    assertThat(rm.end()).isEqualTo(2 + firstEnd);
    assertThat(rm.find()).isTrue();
    assertThat(rm.start()).isEqualTo(2 + secondStart);
    assertThat(rm.end()).isEqualTo(2 + secondEnd);
    assertThat(rm.find()).isFalse();

    // 3. Same sequence on UTF-8 (full input and region)
    byte[] seqBytes = seqInput.getBytes(UTF_8);
    Utf8Matcher um = pattern.matcher(Utf8Input.validated(seqBytes));
    assertThat(um.lookingAt()).isTrue();
    assertThat(um.start()).isZero();
    assertThat(um.end()).isEqualTo(firstEnd);
    assertThat(um.find()).isTrue();
    assertThat(um.start()).isEqualTo(secondStart);
    assertThat(um.end()).isEqualTo(secondEnd);
    assertThat(um.find()).isFalse();

    byte[] paddedBytes = padded.getBytes(UTF_8);
    Utf8Matcher urm =
        pattern.matcher(Utf8Input.validated(paddedBytes)).region(2, 2 + seqBytes.length);
    assertThat(urm.lookingAt()).isTrue();
    assertThat(urm.start()).isEqualTo(2);
    assertThat(urm.end()).isEqualTo(2 + firstEnd);
    assertThat(urm.find()).isTrue();
    assertThat(urm.start()).isEqualTo(2 + secondStart);
    assertThat(urm.end()).isEqualTo(2 + secondEnd);
    assertThat(urm.find()).isFalse();

    // 4. matches() -> toMatchResult(), find(), appendReplacement/appendTail, replaceFirst/All
    Matcher fm = pattern.matcher(fullInput);
    assertThat(fm.matches()).isTrue();
    MatchResult snapshot = fm.toMatchResult();
    assertThat(snapshot.start()).isZero();
    assertThat(snapshot.end()).isEqualTo(fullInput.length());
    assertThat(snapshot.group()).isEqualTo(fullInput);
    assertThat(fm.find()).isFalse();
    // Snapshot remains intact after subsequent failed match/reset
    assertThat(snapshot.group()).isEqualTo(fullInput);

    // appendReplacement/appendTail after lookingAt() -> find()
    Matcher am = pattern.matcher(seqInput);
    StringBuilder out = new StringBuilder();
    assertThat(am.lookingAt()).isTrue();
    am.appendReplacement(out, "X");
    while (am.find()) {
      am.appendReplacement(out, "X");
    }
    am.appendTail(out);
    assertThat(out.toString()).isEqualTo(expectedReplaceAll);

    // replaceFirst / replaceAll after a prior matches()
    Matcher rep = pattern.matcher(seqInput);
    rep.matches();
    assertThat(rep.replaceFirst("X")).isEqualTo(expectedReplaceFirst);
    rep.matches();
    assertThat(rep.replaceAll("X")).isEqualTo(expectedReplaceAll);

    // 5. Mutated StringBuilder re-materialized on reset()
    StringBuilder mutable = new StringBuilder("!!!");
    Matcher sbm = pattern.matcher(mutable);
    assertThat(sbm.matches()).isFalse();
    assertThat(sbm.lookingAt()).isFalse();
    mutable.setLength(0);
    mutable.append(fullInput);
    sbm.reset();
    assertThat(sbm.matches()).isTrue();
    assertThat(sbm.group()).isEqualTo(fullInput);
    mutable.append("!!!");
    sbm.reset();
    assertThat(sbm.matches()).isFalse();
    assertThat(sbm.lookingAt()).isTrue();
    assertThat(sbm.end()).isEqualTo(fullInput.length());
  }
}

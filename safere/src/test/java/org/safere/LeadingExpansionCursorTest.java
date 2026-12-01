// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Correctness and parity tests for {@link LeadingExpansionCursor}. */
@DisabledForCrosscheck("tests internal LeadingExpansion cursor and start accelerators")
class LeadingExpansionCursorTest {

  private static Stream<Arguments> cursorCases() {
    return Stream.of(
        Arguments.of("[a-z]*@example\\.com", "aaaaaaaaaa@example.com"),
        Arguments.of("[a-z]*@example\\.com", "!!!aaaa@example.com!!bbbb@example.com!!"),
        Arguments.of("[a-z]*@example\\.com", "aaaaaaaaaa"),
        Arguments.of("[a-z]+@example\\.com", "1aaaaaaaaaa@example.com"),
        Arguments.of("[a-z]+@example\\.com", "@example.com!a@example.com!aaaa@example.com!"),
        Arguments.of("[a-z]*xx", "aaaaxxaaaaxxaaa"),
        Arguments.of("[a-z]+xx", "xxaaxxaaaaxx!xxxx"),
        Arguments.of("[a-z]*[0-9]{3}@example\\.com", "aaaaaa123@example.com!bb456@example.com"),
        Arguments.of("[a-z]*[0-9]{1,3}@example\\.com", "a1@example.com!aaaaaa12@example.com"),
        Arguments.of("[a-z]*[\\[#]", "aaaaa[!bb#!cccc"),
        Arguments.of("[a-z]?[\\[#]", "aaaaa[!bb#!cccc"),
        Arguments.of("[a-z\\u00e9\\uD83D\\uDE00]*@example\\.com", "é😀aé😀@example.com!é"),
        Arguments.of(
            "[a-z\\u00e9\\uD83D\\uDE00]+@example\\.com", "!é😀@example.com!😀😀@example.com"),
        Arguments.of("[\\uD83D\\uDE00]*@example\\.com", "😀😀😀@example.com"),
        Arguments.of("[\\uD83D\\uDE00]+@example\\.com", "😀😀😀@example.com"),
        // Lone low surrogate in leadingClass: explicit mid-surrogate queries must still match
        // uncached behavior rather than reading a boundary-decoded watermark.
        Arguments.of("[\\uDE00]*@example\\.com", "😀😀@example.com"),
        Arguments.of("[\\uD83D\\uDE00\\uDE00]+@example\\.com", "😀😀@example.com"));
  }

  @ParameterizedTest(name = "/{0}/ on \"{1}\"")
  @MethodSource("cursorCases")
  void stringCursorMatchesUncachedAtEveryPosition(String regex, String text) {
    Pattern pattern = Pattern.compile(regex);
    StringStartAccelerator accelerator = pattern.stringStartAccelerator();
    assertThat(accelerator)
        .as("start accelerator for %s", regex)
        .isInstanceOf(StringStartAccelerator.LeadingExpansion.class);
    verifyStringExpansion(
        (StringStartAccelerator.LeadingExpansion) accelerator,
        text,
        pattern.prog().lineStartUnixLines(),
        regex);
  }

  @ParameterizedTest(name = "/{0}/ on \"{1}\"")
  @MethodSource("cursorCases")
  void utf8CursorMatchesUncachedAtEveryCodePointBoundary(String regex, String text) {
    // Skip lone-surrogate patterns that cannot occur in valid UTF-8.
    if (regex.contains("\\uDE00") && !regex.contains("\\uD83D\\uDE00")) {
      return;
    }
    Pattern pattern = Pattern.compile(regex);
    Utf8StartAccelerator accelerator = pattern.utf8StartAccelerator();
    assertThat(accelerator)
        .as("UTF-8 start accelerator for %s", regex)
        .isInstanceOf(Utf8StartAccelerator.LeadingExpansion.class);
    verifyUtf8Expansion((Utf8StartAccelerator.LeadingExpansion) accelerator, text, regex);
  }

  @Test
  void boundedAndMultiMinRepetitionsMatchUncached() {
    // Directly exercise bounded maxRepetition and minRepetition > 1 (which the parser/compiler may
    // lower to FixedOffset or expanded concat for small bounds).
    CharClassScanInfo asciiLower =
        ((StringStartAccelerator.LeadingExpansion)
                Pattern.compile("[a-z]*@example\\.com").stringStartAccelerator())
            .leadingClass();
    CharClassScanInfo unicodeLeading =
        ((StringStartAccelerator.LeadingExpansion)
                Pattern.compile("[a-z\\u00e9\\uD83D\\uDE00]*@example\\.com")
                    .stringStartAccelerator())
            .leadingClass();

    StringStartAccelerator stringEmail = StringStartAccelerator.Literal.create("@example.com");
    StringStartAccelerator stringXx = StringStartAccelerator.Literal.create("xx");
    Utf8StartAccelerator utf8Email = Utf8StartAccelerator.Literal.create("@example.com");
    Utf8StartAccelerator utf8Xx = Utf8StartAccelerator.Literal.create("xx");

    record Spec(
        String label,
        CharClassScanInfo cls,
        int minRep,
        int maxRep,
        StringStartAccelerator sInner,
        Utf8StartAccelerator uInner,
        String text) {}

    List<Spec> specs =
        List.of(
            new Spec(
                "bounded-0-4",
                asciiLower,
                0,
                4,
                stringEmail,
                utf8Email,
                "aaaaaaaaaa@example.com!bb@example.com"),
            new Spec(
                "bounded-3-5",
                asciiLower,
                3,
                5,
                stringEmail,
                utf8Email,
                "aa@example.com!aaaaaaaaaa@example.com"),
            new Spec(
                "overlap-min-4",
                asciiLower,
                4,
                Integer.MAX_VALUE,
                stringXx,
                utf8Xx,
                "xxaaxxaaaaxx!xxxx"),
            new Spec(
                "unicode-2-3",
                unicodeLeading,
                2,
                3,
                stringEmail,
                utf8Email,
                "é@example.com!é😀aé😀@example.com"));

    for (Spec spec : specs) {
      StringStartAccelerator.LeadingExpansion sLe =
          new StringStartAccelerator.LeadingExpansion(
              spec.cls(), spec.minRep(), spec.maxRep(), false, false, null, spec.sInner(), null);
      verifyStringExpansion(sLe, spec.text(), false, spec.label());

      Utf8StartAccelerator.LeadingExpansion uLe =
          new Utf8StartAccelerator.LeadingExpansion(
              spec.cls(), spec.minRep(), spec.maxRep(), false, false, null, spec.uInner(), null);
      verifyUtf8Expansion(uLe, spec.text(), spec.label());
    }
  }

  private static void verifyStringExpansion(
      StringStartAccelerator.LeadingExpansion le, String text, boolean unixLines, String label) {
    // Monotonic sweep over every UTF-16 index (including mid-surrogate positions and
    // text.length()).
    LeadingExpansionCursor cursor = new LeadingExpansionCursor();
    for (int pos = 0; pos <= text.length(); pos++) {
      int expected = le.findCandidate(text, pos, unixLines);
      int actual = le.findCandidate(text, pos, unixLines, cursor);
      assertThat(actual).as("monotonic String %s pos=%d", label, pos).isEqualTo(expected);
    }

    // Strided monotonic sweep (simulating quarantine jumps).
    cursor.reset();
    for (int pos = 0; pos <= text.length(); pos += 3) {
      int expected = le.findCandidate(text, pos, unixLines);
      int actual = le.findCandidate(text, pos, unixLines, cursor);
      assertThat(actual).as("strided String %s pos=%d", label, pos).isEqualTo(expected);
    }

    // Random non-monotonic queries (verifies floor guard).
    cursor.reset();
    Random random = new Random(0x5AFEL ^ label.hashCode());
    for (int i = 0; i < 64; i++) {
      int pos = random.nextInt(text.length() + 1);
      int expected = le.findCandidate(text, pos, unixLines);
      int actual = le.findCandidate(text, pos, unixLines, cursor);
      assertThat(actual).as("random String %s pos=%d", label, pos).isEqualTo(expected);
    }

    // Bounded StringRegionInputScanner view.
    String padded = "!!" + text + "!!";
    StringRegionInputScanner region = new StringRegionInputScanner(padded, 2, 2 + text.length());
    cursor.reset();
    for (int pos = 0; pos <= region.length(); pos++) {
      int expected = le.findCandidate(region, pos, unixLines);
      int actual = le.findCandidate(region, pos, unixLines, cursor);
      assertThat(actual).as("region %s pos=%d", label, pos).isEqualTo(expected);
    }
  }

  private static void verifyUtf8Expansion(
      Utf8StartAccelerator.LeadingExpansion le, String text, String label) {
    Utf8InputScanner scanner = new Utf8InputScanner(text.getBytes(UTF_8));

    LeadingExpansionCursor cursor = new LeadingExpansionCursor();
    for (int pos = 0; pos <= scanner.length(); pos++) {
      if (pos < scanner.length() && !scanner.isCodePointBoundary(pos)) {
        continue;
      }
      int expected = le.findCandidate(scanner, pos);
      int actual = le.findCandidate(scanner, pos, cursor);
      assertThat(actual).as("monotonic UTF-8 %s pos=%d", label, pos).isEqualTo(expected);
    }

    cursor.reset();
    Random random = new Random(0x87F8L ^ label.hashCode());
    for (int i = 0; i < 64; i++) {
      int pos = random.nextInt(scanner.length() + 1);
      if (pos < scanner.length() && !scanner.isCodePointBoundary(pos)) {
        continue;
      }
      int expected = le.findCandidate(scanner, pos);
      int actual = le.findCandidate(scanner, pos, cursor);
      assertThat(actual).as("random UTF-8 %s pos=%d", label, pos).isEqualTo(expected);
    }
  }

  @Test
  void cursorResetClearsStateBetweenDistinctInputs() {
    Pattern pattern = Pattern.compile("[a-z]*@example\\.com");
    StringStartAccelerator.LeadingExpansion le =
        (StringStartAccelerator.LeadingExpansion) pattern.stringStartAccelerator();
    LeadingExpansionCursor cursor = new LeadingExpansionCursor();

    String first = "aaaaaaaaaa@example.com";
    assertThat(le.findCandidate(first, 0, false, cursor)).isEqualTo(0);
    assertThat(le.findCandidate(first, 5, false, cursor)).isEqualTo(5);

    cursor.reset();
    String second = "zzzzzz";
    assertThat(le.findCandidate(second, 0, false, cursor)).isEqualTo(-1);
    assertThat(le.findCandidate(second, 3, false, cursor)).isEqualTo(-1);

    cursor.reset();
    String third = "!!!bb@example.com";
    assertThat(le.findCandidate(third, 0, false, cursor)).isEqualTo(3);
    assertThat(le.findCandidate(third, 2, false, cursor)).isEqualTo(3);
    assertThat(le.findCandidate(third, 4, false, cursor)).isEqualTo(4);
  }

  @Test
  void repeatedMatchesAcrossDfaAndStartRegisterAgreeWithJdk() {
    List<String> regexes =
        List.of(
            "[a-z]*@example\\.com",
            "[a-z]*?@example\\.com",
            "([a-z]*)@example\\.com",
            "(?m)[a-z]*@example\\.com$",
            "[a-z]*@example\\.com[0-9]",
            "\\b[a-z]+@example\\.com",
            "[a-z\\u00e9]*@example\\.com",
            "[a-z]{2,4}@example\\.com");
    List<String> inputs =
        List.of(
            "a".repeat(3000) + "@example.com",
            "a".repeat(3000),
            "1" + "a".repeat(3000) + "@example.com",
            "@example.comX" + "a".repeat(3000) + "@example.comX",
            "a".repeat(1200) + "@example.comX" + "a".repeat(3000) + "@example.com1",
            "é".repeat(3000) + "@example.com",
            "a".repeat(2500) + "@example.com\n" + "b".repeat(2500) + "@example.com");
    EnginePathOptions noSrs = EnginePathOptions.builder().startRegister(false).build();
    for (String regex : regexes) {
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (EnginePathOptions options : List.of(EnginePathOptions.allEnabled(), noSrs)) {
        Pattern safeRe = Pattern.compile(regex, 0, options);
        for (String input : inputs) {
          java.util.regex.Matcher jdk = jdkPattern.matcher(input);
          Matcher m = safeRe.matcher(input);
          while (jdk.find()) {
            assertThat(m.find()).as("%s on len=%d", regex, input.length()).isTrue();
            assertThat(m.start()).isEqualTo(jdk.start());
            assertThat(m.end()).isEqualTo(jdk.end());
          }
          assertThat(m.find()).isFalse();

          String padded = "!" + input + "!";
          java.util.regex.Matcher jdkRegion =
              jdkPattern.matcher(padded).region(1, 1 + input.length());
          Matcher regionMatcher = safeRe.matcher(padded).region(1, 1 + input.length());
          while (jdkRegion.find()) {
            assertThat(regionMatcher.find()).isTrue();
            assertThat(regionMatcher.start()).isEqualTo(jdkRegion.start());
            assertThat(regionMatcher.end()).isEqualTo(jdkRegion.end());
          }
          assertThat(regionMatcher.find()).isFalse();

          assertThat(safeRe.matcher(input).replaceAll("R"))
              .isEqualTo(jdkPattern.matcher(input).replaceAll("R"));
          assertThat(safeRe.asPredicate().test(input)).isEqualTo(jdkPattern.matcher(input).find());
          assertThat(safeRe.find(Utf8Input.trusted(input.getBytes(UTF_8))))
              .isEqualTo(jdkPattern.matcher(input).find());
        }
      }
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for the bounded character-class repeat fast path ({@link CharClassRepeat}) and selective
 * ASCII-range start acceleration, including JDK differential equivalence, UTF-8 byte-offset parity,
 * regions, reluctant quantifiers, whole-match captures, surrogates, and linear-work bounds.
 */
@DisabledForCrosscheck("Uses SafeRE internal descriptors, Utf8Input, and WorkCounter")
class CharClassRepeatTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[A-Za-z]{8,13}",
        "[A-Za-z]{8,13}?",
        "[A-Za-z]{8,}",
        "[A-Za-z]{8,}?",
        "[A-Za-z]{8}",
        "[A-Za-z]{0,5}",
        "[A-Za-z]{0,5}?",
        "[A-Z]{2,5}",
        "[0-9]{4,}",
        "[а-яА-Я]{8,13}",
        "[а-яА-Я]{8,13}?",
        "[а-яА-ЯёЁ]{4,8}",
        "([A-Za-z]{8,13})",
        "((?:[A-Z]{2,5}))",
        "[^a]{3,5}",
        "[^a]{3,5}?",
        "(?i)a{3,6}"
      })
  void extractsCharClassRepeatAndRunsFastPath(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.matchDescriptor().charClassRepeat()).isNotNull();
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.CharClassRepeatPreparedRunner.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[A-Za-z]+",
        "[A-Za-z]*",
        "[A-Za-z]{1}",
        "[A-Za-z]{0}",
        "a{8}",
        "([A-Za-z]){8,13}",
        "^[A-Za-z]{8,13}",
        "[A-Za-z]{8,13}$",
        "\\b[A-Za-z]{8,13}\\b",
        "[A-Za-z]{8,13}[0-9]"
      })
  void doesNotExtractCharClassRepeatForExcludedShapes(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.matchDescriptor().charClassRepeat()).isNull();
  }

  @Test
  void differentialFindMatchesLookingAtAndReplaceAgainstJdk() {
    String[] patterns = {
      "[A-Za-z]{8,13}",
      "[A-Za-z]{8,13}?",
      "[A-Za-z]{8,}",
      "[A-Za-z]{8,}?",
      "[A-Za-z]{8}",
      "[A-Za-z]{0,5}",
      "[A-Za-z]{0,5}?",
      "[A-Z]{2,5}",
      "[A-Z]{2,5}?",
      "[0-9]{4,}",
      "[0-9]{4,}?",
      "[а-яА-Я]{8,13}",
      "[а-яА-Я]{8,13}?",
      "[а-яА-Я]{3,}",
      "[а-яА-ЯёЁ]{4,8}",
      "([A-Za-z]{8,13})",
      "(([0-9]{2,4}?))",
      "[^a]{3,5}",
      "[^a]{3,5}?",
      "[\\uD83D\\uDE00-\\uD83D\\uDE05]{2,3}",
      "[\\x{1F600}-\\x{1F605}]{2,3}",
      "[\\x{1F600}-\\x{1F605}]{2,3}?",
      "[\\uDC00]{2,3}",
      "(?i)a{3,6}"
    };

    String[] inputs = {
      "",
      "a",
      "short",
      "abcdefgh",
      "abcdefghijklm",
      "abcdefghijklmnop",
      "The quick brown fox jumps over an extraordinary traveler in 1998 and 202456. NASA HTTP.",
      "AAAAAAA BBB CCCC DDDDDD E",
      "0123456789 123 4567 89012345",
      "Быстрый лис и необыкновенный путешественник смотрели на ёжика и воспоминание.",
      "абвгдеёжзийклмнопрстуфхцчшщ",
      "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02\uD83D\uDE03a\uD83D\uDE04\uD83D\uDE05",
      "\uD83D\uDC00\uDC00\uDC00",
      "aaAAaAaA bb aAa"
    };

    for (String regex : patterns) {
      Pattern safePattern = Pattern.compile(regex);
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      Pattern noFastPattern =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());

      for (String input : inputs) {
        assertMatchesAndLookingAtEqual(regex, safePattern, jdkPattern, input);
        assertFindAllEqual(regex, safePattern, jdkPattern, input);
        assertFindAllEqual(regex, safePattern, noFastPattern, input);
        assertReplaceEqual(regex, safePattern, jdkPattern, input, "X");
        assertReplaceEqual(regex, safePattern, jdkPattern, input, "[$0]");
        if (safePattern.numGroups() > 0) {
          assertReplaceEqual(regex, safePattern, jdkPattern, input, "<$1>");
        }
        // UTF-8 parity against fast-path-disabled SafeRE (and against String when non-nullable or
        // free of supplementary code points where empty-match advancement differs by unit).
        if (!hasUnpairedSurrogate(input)) {
          assertUtf8Parity(regex, safePattern, noFastPattern, input);
        }
      }
    }
  }

  @Test
  void regionsAnchoringAndTransparentBoundsMatchJdk() {
    String[] patterns = {
      "[A-Za-z]{4,7}",
      "[A-Za-z]{4,7}?",
      "[A-Za-z]{0,3}",
      "[A-Za-z]{0,3}?",
      "[A-Z]{2,4}",
      "[а-яА-Я]{3,6}",
      "([A-Za-z]{4,7})",
      "[^ ]{2,4}"
    };
    String[] inputs = {
      "ab cdefghij klmnop qr",
      "AA BBB CCCC DDDDD",
      "дом воспоминание лес туман",
      "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02abc"
    };

    for (String regex : patterns) {
      Pattern safe = Pattern.compile(regex);
      Pattern noFast =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String input : inputs) {
        int len = input.length();
        int[][] regions = {
          {0, len},
          {0, Math.min(5, len)},
          {Math.min(2, len), len},
          {Math.min(3, len), Math.min(12, len)},
          {len / 2, len / 2}
        };
        for (int[] reg : regions) {
          int rStart = reg[0];
          int rEnd = Math.max(rStart, reg[1]);
          boolean splitsSurrogate =
              (rStart > 0
                      && rStart < len
                      && Character.isLowSurrogate(input.charAt(rStart))
                      && Character.isHighSurrogate(input.charAt(rStart - 1)))
                  || (rEnd > 0
                      && rEnd < len
                      && Character.isLowSurrogate(input.charAt(rEnd))
                      && Character.isHighSurrogate(input.charAt(rEnd - 1)));
          for (boolean transparent : new boolean[] {false, true}) {
            for (boolean anchoring : new boolean[] {true, false}) {
              Matcher sm =
                  safe.matcher(input)
                      .region(rStart, rEnd)
                      .useTransparentBounds(transparent)
                      .useAnchoringBounds(anchoring);
              Matcher nfm =
                  noFast
                      .matcher(input)
                      .region(rStart, rEnd)
                      .useTransparentBounds(transparent)
                      .useAnchoringBounds(anchoring);
              assertThat(sm.matches())
                  .as("matches fast vs noFast %s [%d,%d)", regex, rStart, rEnd)
                  .isEqualTo(nfm.matches());
              if (!splitsSurrogate) {
                java.util.regex.Matcher jm =
                    jdk.matcher(input)
                        .region(rStart, rEnd)
                        .useTransparentBounds(transparent)
                        .useAnchoringBounds(anchoring);
                assertThat(sm.matches())
                    .as("matches %s [%d,%d) t=%s a=%s", regex, rStart, rEnd, transparent, anchoring)
                    .isEqualTo(jm.matches());
                if (jm.matches()) {
                  assertGroupsEqual(sm, jm);
                }
              }

              sm.region(rStart, rEnd)
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
              nfm.region(rStart, rEnd)
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
              assertThat(sm.lookingAt())
                  .as("lookingAt fast vs noFast %s [%d,%d)", regex, rStart, rEnd)
                  .isEqualTo(nfm.lookingAt());
              if (!splitsSurrogate) {
                java.util.regex.Matcher jm =
                    jdk.matcher(input)
                        .region(rStart, rEnd)
                        .useTransparentBounds(transparent)
                        .useAnchoringBounds(anchoring);
                assertThat(sm.lookingAt())
                    .as("lookingAt %s [%d,%d)", regex, rStart, rEnd)
                    .isEqualTo(jm.lookingAt());
                if (jm.lookingAt()) {
                  assertGroupsEqual(sm, jm);
                }
              }

              sm.region(rStart, rEnd)
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
              nfm.region(rStart, rEnd)
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
              while (true) {
                boolean sf = sm.find();
                boolean nf = nfm.find();
                assertThat(sf)
                    .as("find fast vs noFast %s [%d,%d)", regex, rStart, rEnd)
                    .isEqualTo(nf);
                if (!nf) {
                  break;
                }
                assertThat(sm.start()).isEqualTo(nfm.start());
                assertThat(sm.end()).isEqualTo(nfm.end());
              }
              if (!splitsSurrogate) {
                sm.region(rStart, rEnd)
                    .useTransparentBounds(transparent)
                    .useAnchoringBounds(anchoring);
                java.util.regex.Matcher jm =
                    jdk.matcher(input)
                        .region(rStart, rEnd)
                        .useTransparentBounds(transparent)
                        .useAnchoringBounds(anchoring);
                while (true) {
                  boolean sf = sm.find();
                  boolean jf = jm.find();
                  assertThat(sf).as("find %s [%d,%d)", regex, rStart, rEnd).isEqualTo(jf);
                  if (!jf) {
                    break;
                  }
                  assertGroupsEqual(sm, jm);
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  void utf8RegionsAndMalformedUtf8AreHandledSafely() {
    Pattern ru = Pattern.compile("[а-яА-Я]{3,5}");
    String text = "ab привет мир воспоминание end";
    byte[] utf8Bytes = text.getBytes(UTF_8);
    Utf8Input input = Utf8Input.trusted(utf8Bytes);

    int startByte = "ab ".getBytes(UTF_8).length;
    int endByte = "ab привет мир восп".getBytes(UTF_8).length;
    Utf8Matcher um = ru.matcher(input).region(startByte, endByte);
    List<String> found = new ArrayList<>();
    while (um.find()) {
      found.add(new String(utf8Bytes, um.start(), um.end() - um.start(), UTF_8));
    }
    assertThat(found).containsExactly("приве", "мир", "восп");

    // Malformed UTF-8 bytes (orphaned continuation bytes, truncated 2-byte leads) must not throw
    // and must match engine-disabled fallback.
    byte[] malformed =
        new byte[] {
          (byte) 0x80,
          (byte) 0x80,
          (byte) 0xD0,
          (byte) 0x20,
          (byte) 0xD0,
          (byte) 0xB0,
          (byte) 0xD0,
          (byte) 0xB1,
          (byte) 0xD0,
          (byte) 0xB2,
          (byte) 0x80,
          (byte) 0xC2
        };
    for (String regex : new String[] {"[а-яА-Я]{2,4}", "[а-яА-Я]{1,2}", "[A-Za-z]{2,4}"}) {
      Pattern fast = Pattern.compile(regex);
      Pattern slow =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());
      Utf8Matcher fm = fast.matcher(Utf8Input.trusted(malformed));
      Utf8Matcher sm = slow.matcher(Utf8Input.trusted(malformed));
      while (true) {
        boolean fb = fm.find();
        boolean sb = sm.find();
        assertThat(fb).isEqualTo(sb);
        if (!sb) {
          break;
        }
        assertThat(fm.start()).isEqualTo(sm.start());
        assertThat(fm.end()).isEqualTo(sm.end());
      }
    }
  }

  @Test
  @Tag("work-counter")
  void workCounterStaysStrictlyLinearEvenOnAdversarialNearMatches() {
    // Near-match runs of length (min - 1) separated by a single non-matching character are the
    // classic worst case for naive stride-min loops that rescan prefixes.
    int n = 4_000;
    String asciiAdversarial = "abcdefg ".repeat(n); // 7-letter words for {8,13}
    String ruAdversarial = "абвгдеж ".repeat(n); // 7-letter Russian words for {8,13}

    Pattern enPat = Pattern.compile("[A-Za-z]{8,13}");
    long enStringWork =
        WorkCounter.countForTesting(() -> {
          Matcher m = enPat.matcher(asciiAdversarial);
          while (m.find()) {
            // drain
          }
        });
    assertThat(enStringWork).isLessThanOrEqualTo((long) asciiAdversarial.length() + 16);

    Utf8Input asciiUtf8 = Utf8Input.trusted(asciiAdversarial.getBytes(UTF_8));
    long enUtf8Work =
        WorkCounter.countForTesting(() -> {
          Utf8Matcher m = enPat.matcher(asciiUtf8);
          while (m.find()) {
            // drain
          }
        });
    assertThat(enUtf8Work).isLessThanOrEqualTo((long) asciiUtf8.length() + 16);

    Pattern ruPat = Pattern.compile("[а-яА-Я]{8,13}");
    long ruStringWork =
        WorkCounter.countForTesting(() -> {
          Matcher m = ruPat.matcher(ruAdversarial);
          while (m.find()) {
            // drain
          }
        });
    assertThat(ruStringWork).isLessThanOrEqualTo((long) ruAdversarial.length() + 16);

    Utf8Input ruUtf8 = Utf8Input.trusted(ruAdversarial.getBytes(UTF_8));
    long ruUtf8Work =
        WorkCounter.countForTesting(() -> {
          Utf8Matcher m = ruPat.matcher(ruUtf8);
          while (m.find()) {
            // drain
          }
        });
    assertThat(ruUtf8Work).isLessThanOrEqualTo((long) ruUtf8.length() * 2L);

    // Best-case skipping: short 3-letter words should inspect far fewer than N chars.
    String shortWords = "cat dog fox bat ".repeat(n);
    long bestCaseWork =
        WorkCounter.countForTesting(() -> {
          Matcher m = enPat.matcher(shortWords);
          while (m.find()) {
            // drain
          }
        });
    assertThat(bestCaseWork).isLessThan((long) shortWords.length() / 2);
  }

  @Test
  void selectiveAsciiRangeStartAccelerationAndAdaptiveBackoff() {
    // [A-Z] and [0-9] are selective contiguous ASCII ranges.
    Pattern capWord = Pattern.compile("[A-Z][a-z]{4,}");
    assertThat(capWord.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.CharClass.class);
    assertThat(capWord.stringStartAccelerator().policy()).isEqualTo(AcceleratorPolicy.ASCII_RANGE);
    assertThat(capWord.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.CharClass.class);
    assertThat(capWord.utf8StartAccelerator().policy()).isEqualTo(AcceleratorPolicy.ASCII_RANGE);

    Pattern digitsLetters = Pattern.compile("[0-9]{2,}[a-z]+");
    assertThat(digitsLetters.stringStartAccelerator())
        .isInstanceOf(StringStartAccelerator.CharClass.class);
    assertThat(digitsLetters.utf8StartAccelerator())
        .isInstanceOf(Utf8StartAccelerator.CharClass.class);

    // Lowercase [a-z], [a-f], [a-d] and multi-range [A-Za-z] are NOT selective ASCII ranges.
    assertThat(Pattern.compile("[a-z].*").stringStartAccelerator()).isNull();
    assertThat(Pattern.compile("[a-f].*").stringStartAccelerator()).isNull();
    assertThat(Pattern.compile("[a-d].*").stringStartAccelerator()).isNull();
    assertThat(Pattern.compile("[A-Za-z].*").stringStartAccelerator()).isNull();

    // Correctness on mixed prose and ALL-CAPS for both String and UTF-8.
    String mixed = "hello World and Testing in 2026abc or 99xyz and ALLCAPS end";
    assertFindAllEqual(
        "[A-Z][a-z]{4,}", capWord, java.util.regex.Pattern.compile("[A-Z][a-z]{4,}"), mixed);
    assertUtf8Parity("[A-Z][a-z]{4,}", capWord, capWord, mixed);
    assertFindAllEqual(
        "[0-9]{2,}[a-z]+",
        digitsLetters,
        java.util.regex.Pattern.compile("[0-9]{2,}[a-z]+"),
        mixed);
    assertUtf8Parity("[0-9]{2,}[a-z]+", digitsLetters, digitsLetters, mixed);
  }

  @Test
  @Tag("work-counter")
  void selectiveAsciiRangeQuarantinesOnDenseInputs() {
    Pattern capWord = Pattern.compile("[A-Z][a-z]{4,}");
    String allCaps = "THE QUICK BROWN FOX JUMPS OVER THE LAZY DOG ".repeat(200);
    WorkCounter.StartAccelerationWork stringWork =
        WorkCounter.countStartAccelerationForTesting(() -> {
          Matcher m = capWord.matcher(allCaps);
          assertThat(m.find()).isFalse();
        });
    assertThat(stringWork.quarantines()).isGreaterThan(0);

    Utf8Input allCapsUtf8 = Utf8Input.trusted(allCaps.getBytes(UTF_8));
    WorkCounter.StartAccelerationWork utf8Work =
        WorkCounter.countStartAccelerationForTesting(() -> {
          Utf8Matcher m = capWord.matcher(allCapsUtf8);
          assertThat(m.find()).isFalse();
        });
    assertThat(utf8Work.quarantines()).isGreaterThan(0);
  }

  @Test
  void nonAsciiUtf8RepeatsHandleAllAsciiMissAndLateMatchesAfterLongAsciiPrefix() {
    String prefix = "The quick brown fox jumps over the lazy dog. ".repeat(512);
    String[][] cases = {
      {"[\u4e00-\u9fa5]{3,}", "\u4e00\u4e8c", "\u4e00\u4e8c\u4e09\u56db"},
      {"[\u4e00-\u9fa5]{3,5}?", "\u4e00\u4e8c", "\u4e00\u4e8c\u4e09\u56db"},
      {"[а-яА-Я]{2,5}", "а", "привет"},
      {"[а-яА-Я]{8,13}", "дом", "воспоминание"},
      {"[\\x{1F600}-\\x{1F64F}]{2,}", "\uD83D\uDE00", "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02"}
    };
    for (String[] tc : cases) {
      String regex = tc[0];
      String decoy = tc[1];
      String hit = tc[2];
      Pattern fast = Pattern.compile(regex);
      Pattern slow =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());
      assertThat(fast.matchDescriptor().charClassRepeat()).isNotNull();

      // All-ASCII miss.
      assertUtf8Parity(regex, fast, slow, prefix);
      assertThat(fast.matcher(Utf8Input.trusted(prefix.getBytes(UTF_8))).find()).isFalse();

      // First match after a long ASCII prefix (plus a short non-matching non-ASCII decoy).
      String lateMatch = prefix + hit + " tail";
      assertUtf8Parity(regex, fast, slow, lateMatch);
      Utf8Matcher m = fast.matcher(Utf8Input.trusted(lateMatch.getBytes(UTF_8)));
      assertThat(m.find()).isTrue();
      assertThat(m.start()).isEqualTo(prefix.getBytes(UTF_8).length);

      String afterDecoy = prefix + decoy + prefix + hit;
      assertUtf8Parity(regex, fast, slow, afterDecoy);
      Utf8Matcher dm = fast.matcher(Utf8Input.trusted(afterDecoy.getBytes(UTF_8)));
      assertThat(dm.find()).isTrue();
      assertThat(dm.start()).isEqualTo((prefix + decoy + prefix).getBytes(UTF_8).length);
    }

    // Malformed UTF-8 bytes decode to U+FFFD in 1 byte; classes including U+FFFD must still match.
    Pattern includesReplacement = Pattern.compile("[\\u0800-\\uFFFF]{3,}");
    Pattern slowReplacement =
        Pattern.compile(
            "[\\u0800-\\uFFFF]{3,}",
            0,
            EnginePathOptions.builder().charClassMatchFastPaths(false).build());
    byte[] malformedThree = new byte[] {(byte) 0x80, (byte) 0x80, (byte) 0x80};
    Utf8Matcher fastMal = includesReplacement.matcher(Utf8Input.trusted(malformedThree));
    Utf8Matcher slowMal = slowReplacement.matcher(Utf8Input.trusted(malformedThree));
    assertThat(fastMal.find()).isTrue().isEqualTo(slowMal.find());
    assertThat(fastMal.start()).isZero();
    assertThat(fastMal.end()).isEqualTo(3);
    assertThat(includesReplacement.matcher(Utf8Input.trusted(malformedThree)).matches()).isTrue();
    assertThat(includesReplacement.matcher(Utf8Input.trusted(malformedThree)).lookingAt()).isTrue();
  }

  @Test
  @Tag("work-counter")
  void nonAsciiUtf8RepeatsSkipAsciiPrefixesInBulk() {
    String prefix = "The quick brown fox jumps over the lazy dog. ".repeat(512);
    byte[] asciiBytes = prefix.getBytes(UTF_8);
    int prefixLen = asciiBytes.length;

    for (String[] tc :
        new String[][] {
          {"[\u4e00-\u9fa5]{3,}", "\u4e00\u4e8c\u4e09\u56db"},
          {"[а-яА-Я]{2,5}", "приве"},
          {"[а-яА-Я]{8,13}", "воспоминание"},
          {"[\\x{1F600}-\\x{1F64F}]{2,}", "\uD83D\uDE00\uD83D\uDE01"}
        }) {
      Pattern pattern = Pattern.compile(tc[0]);
      String match = tc[1];

      // All-ASCII miss skips nearly the whole buffer via bulk scan with minimal scalar units.
      WorkCounter.Breakdown missWork =
          WorkCounter.countAllForTesting(() -> {
            Utf8Matcher m = pattern.matcher(Utf8Input.trusted(asciiBytes));
            assertThat(m.find()).isFalse();
          });
      assertThat(missWork.startScanCalls()).as("miss startScanCalls %s", tc[0]).isPositive();
      assertThat(missWork.startSkippedUnits())
          .as("miss startSkippedUnits %s", tc[0])
          .isGreaterThan(prefixLen * 9L / 10);
      assertThat(missWork.units()).as("miss scalar units %s", tc[0]).isLessThan(128L);

      // Late match after long ASCII prefix finds the exact byte offset via bulk skip.
      byte[] lateBytes = (prefix + match).getBytes(UTF_8);
      WorkCounter.Breakdown lateWork =
          WorkCounter.countAllForTesting(() -> {
            Utf8Matcher m = pattern.matcher(Utf8Input.trusted(lateBytes));
            assertThat(m.find()).isTrue();
            assertThat(m.start()).isEqualTo(prefixLen);
            assertThat(m.end()).isEqualTo(lateBytes.length);
            assertThat(m.find()).isFalse();
          });
      assertThat(lateWork.startScanCalls()).as("late startScanCalls %s", tc[0]).isPositive();
      assertThat(lateWork.startSkippedUnits())
          .as("late startSkippedUnits %s", tc[0])
          .isGreaterThan(prefixLen * 9L / 10);
      assertThat(lateWork.units()).as("late scalar units %s", tc[0]).isLessThan(128L);
    }
  }

  @Test
  void singleCharAndSmallSetRepeatsMatchJdkAndUtf8Parity() {
    String prose = "The quick brown fox jumps over the lazy dog. ".repeat(64);
    String[] patterns = {
      "\u2014{2,}",
      "[\u2014\u2013]{2,}",
      "\u4e00{2,}",
      "#{1,6}",
      "\u00e9{2,}",
      "[<>]{1,2}",
      "={3,}",
      "(={3,})",
      "={2,5}",
      "={20,}",
      " {2,}",
      "\n{2,}",
      "[,;]{2,}",
      "[ab]{2,}",
      "(?i)a{3,6}",
      "[-\u2013]{3,}",
      "[-\u2014]{2,}",
      "[\"\u201d]{2,}",
      "[a\u4e00]{2,}",
      "[.\u2026]{2,}",
      "[a\uD83D\uDE00]{2,}",
      "\uD83D\uDE00{2,}",
      "\uD83D\uDE00{20,}"
    };
    String[] inputs = {
      prose,
      prose + "\u2014\u2014" + prose + "\u2013\u2014\u2013 tail",
      "a=b;c=d,".repeat(64) + "===" + "x=y".repeat(64) + "=".repeat(19) + "z" + "=".repeat(22),
      "The quick brown fox   jumps  over   a\n\n\nlazy dog,, ;; <> <<>> aAaA abba ### #######",
      "\u8fd9\u662f\u4e00\u4e2a\u6d4b\u8bd5".repeat(40)
          + "\u4e00\u4e00\u4e00"
          + "caf\u00e9 ".repeat(40)
          + "\u00e9\u00e9\u00e9",
      prose
          + "\uD83D\uDE00x".repeat(32)
          + "\uD83D\uDE00".repeat(19)
          + "x"
          + "\uD83D\uDE00".repeat(21),
      "-\u2014-\u2014".repeat(16)
          + "-a".repeat(32)
          + "\u043f\u0440\u0438\u0432\u0435\u0442 ".repeat(32)
          + "-\u2013-"
          + "\u8fd9\u662f\u6d4b\u8bd5".repeat(32)
          + "\"\u201d\" a\u4e00a .\u2026. a\uD83D\uDE00a"
    };
    for (String regex : patterns) {
      Pattern fast = Pattern.compile(regex);
      Pattern slow =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      assertThat(fast.matchDescriptor().charClassRepeat()).as("extracted %s", regex).isNotNull();
      for (String input : inputs) {
        assertFindAllEqual(regex, fast, jdk, input);
        assertUtf8Parity(regex, fast, slow, input);
        assertThat(fast.find(Utf8Input.trusted(input.getBytes(UTF_8))))
            .as("Pattern.find(Utf8Input) %s", regex)
            .isEqualTo(jdk.matcher(input).find());
        if (input.length() > 40) {
          int rStart = 11;
          int rEnd = input.length() - 9;
          Matcher sm = fast.matcher(input).region(rStart, rEnd);
          java.util.regex.Matcher jm = jdk.matcher(input).region(rStart, rEnd);
          while (true) {
            boolean sf = sm.find();
            boolean jf = jm.find();
            assertThat(sf).as("region find %s", regex).isEqualTo(jf);
            if (!jf) {
              break;
            }
            assertGroupsEqual(sm, jm);
          }
        }
      }
    }

    // Verify replaceAll leaves appendTail state consistent with JDK (including trailing text).
    String repInput = "head === middle ==== tail";
    Pattern eqPat = Pattern.compile("={3,}");
    java.util.regex.Pattern jdkEq = java.util.regex.Pattern.compile("={3,}");
    Matcher sm = eqPat.matcher(repInput);
    java.util.regex.Matcher jm = jdkEq.matcher(repInput);
    assertThat(sm.replaceAll("X")).isEqualTo(jm.replaceAll("X"));
    assertThat(sm.appendTail(new StringBuilder()).toString())
        .isEqualTo(jm.appendTail(new StringBuilder()).toString());
  }

  @Test
  void largeUnicodeClassRepeatsWithIntervalCacheMatchJdkAndUtf8() {
    String cjk =
        "\u8fd9\u662f\u4e00\u4e2a\u4e2d\u6587\u6d4b\u8bd5\u53e5\u5b50\uff0c\u4e0d\u5305\u542b\u4efb\u4f55\u963f\u62c9\u4f2f\u6570\u5b57\u3002"
            + " ";
    String[] inputs = {
      cjk.repeat(40),
      cjk + "12345" + cjk + "---!!!" + cjk + "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02" + cjk,
      "abc 123 --- \u4e00\u4e8c\u4e09 !!! 456"
    };
    for (String regex :
        new String[] {"\\P{L}{3,}", "[^\\p{L}\\p{N}]{3,}", "\\p{L}{2,}", "\\P{L}{2,4}?"}) {
      Pattern fast = Pattern.compile(regex);
      Pattern slow =
          Pattern.compile(
              regex, 0, EnginePathOptions.builder().charClassMatchFastPaths(false).build());
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      assertThat(fast.matchDescriptor().charClassRepeat()).as("extracted %s", regex).isNotNull();
      for (String input : inputs) {
        assertFindAllEqual(regex, fast, jdk, input);
        assertUtf8Parity(regex, fast, slow, input);
        assertMatchesAndLookingAtEqual(regex, fast, jdk, input);
      }
    }
  }

  @Test
  void patternFindUtf8MatchesUtf8MatcherIncludingMalformedReplacementChar() {
    Pattern pattern = Pattern.compile("[\\ufffd]{2,}?");
    byte[] malformed = new byte[] {(byte) 0xE2, (byte) 0xE4, (byte) 0xAA};
    Utf8Input input = Utf8Input.trusted(malformed);
    Utf8Matcher matcher = pattern.matcher(input);
    boolean matcherFound = matcher.find();
    assertThat(pattern.find(input)).isEqualTo(matcherFound);
    assertThat(matcherFound).isTrue();
    assertThat(matcher.start()).isZero();
    assertThat(matcher.end()).isEqualTo(2);
  }

  @Test
  @Tag("work-counter")
  void singleCharAndSmallSetGapScansStayLinearAndActivateInBulk() {
    String prose = "The quick brown fox jumps over the lazy dog. ".repeat(256);
    byte[] proseUtf8 = prose.getBytes(UTF_8);

    // Absent single-char, small-set, and selective-range patterns activate bulk gap scans.
    for (String regex :
        new String[] {
          "\u2014{2,}",
          "[\u2014\u2013]{2,}",
          "[-\u2014]{2,}",
          "[a\u4e00]{2,}",
          "#{1,6}",
          "={3,}",
          "[<>]{1,2}",
          "[,;]{2,}",
          "[0-9]{4,}"
        }) {
      Pattern pattern = Pattern.compile(regex);
      WorkCounter.Breakdown strWork =
          WorkCounter.countAllForTesting(() -> {
            assertThat(pattern.matcher(prose).find()).isFalse();
          });
      if (!regex.equals("[0-9]{4,}")) {
        assertThat(strWork.startScanCalls()).as("String startScanCalls %s", regex).isPositive();
      }
      assertThat(strWork.units())
          .as("String linear units %s", regex)
          .isLessThanOrEqualTo(prose.length() * 3L);

      WorkCounter.Breakdown utf8Work =
          WorkCounter.countAllForTesting(() -> {
            assertThat(pattern.matcher(Utf8Input.trusted(proseUtf8)).find()).isFalse();
          });
      assertThat(utf8Work.startScanCalls()).as("UTF-8 startScanCalls %s", regex).isPositive();
      assertThat(utf8Work.units())
          .as("UTF-8 linear units %s", regex)
          .isLessThanOrEqualTo(proseUtf8.length * 3L);
    }

    // Adversarial near-matches (min > MAX_SINGLE_CHAR_LITERAL_REPS and periodic singletons) stay
    // linear.
    String nearLong = ("=".repeat(19) + "x").repeat(200);
    Pattern longEq = Pattern.compile("={20,}");
    long strNearWork =
        WorkCounter.countForTesting(() -> {
          assertThat(longEq.matcher(nearLong).find()).isFalse();
        });
    assertThat(strNearWork).isLessThanOrEqualTo(nearLong.length() * 2L);

    byte[] nearLongUtf8 = nearLong.getBytes(UTF_8);
    long utf8NearWork =
        WorkCounter.countForTesting(() -> {
          assertThat(longEq.matcher(Utf8Input.trusted(nearLongUtf8)).find()).isFalse();
        });
    assertThat(utf8NearWork).isLessThanOrEqualTo(nearLongUtf8.length * 2L);

    String periodicSingle = "x=y".repeat(2000);
    Pattern eq2 = Pattern.compile("={2,5}");
    WorkCounter.Breakdown periodicStr =
        WorkCounter.countAllForTesting(() -> {
          assertThat(eq2.matcher(periodicSingle).find()).isFalse();
        });
    assertThat(periodicStr.startScanCalls()).isPositive();
    assertThat(periodicStr.units()).isLessThanOrEqualTo(periodicSingle.length() * 2L);

    byte[] periodicUtf8 = periodicSingle.getBytes(UTF_8);
    WorkCounter.Breakdown periodicBytes =
        WorkCounter.countAllForTesting(() -> {
          assertThat(eq2.matcher(Utf8Input.trusted(periodicUtf8)).find()).isFalse();
        });
    assertThat(periodicBytes.startScanCalls()).isPositive();
    assertThat(periodicBytes.units()).isLessThanOrEqualTo(periodicUtf8.length * 2L);

    // Mixed ASCII + non-ASCII pair on non-ASCII UTF-8 text activates indexOfMixedPair bulk scan.
    byte[] cjkUtf8 =
        "\u8fd9\u662f\u4e00\u4e2a\u4e2d\u6587\u6d4b\u8bd5\u53e5\u5b50\u3002"
            .repeat(128)
            .getBytes(UTF_8);
    Pattern mixedDash = Pattern.compile("[-\u2014]{2,}");
    WorkCounter.Breakdown mixedCjkWork =
        WorkCounter.countAllForTesting(() -> {
          assertThat(mixedDash.matcher(Utf8Input.trusted(cjkUtf8)).find()).isFalse();
        });
    assertThat(mixedCjkWork.startScanCalls()).isPositive();
    assertThat(mixedCjkWork.units()).isLessThanOrEqualTo(cjkUtf8.length * 2L);
  }

  private static void assertMatchesAndLookingAtEqual(
      String regex, Pattern safe, java.util.regex.Pattern jdk, String input) {
    Matcher sm = safe.matcher(input);
    java.util.regex.Matcher jm = jdk.matcher(input);
    assertThat(sm.matches()).as("matches %s on %s", regex, input).isEqualTo(jm.matches());
    if (jm.matches()) {
      assertGroupsEqual(sm, jm);
    }
    sm.reset();
    jm.reset();
    assertThat(sm.lookingAt()).as("lookingAt %s on %s", regex, input).isEqualTo(jm.lookingAt());
    if (jm.lookingAt()) {
      assertGroupsEqual(sm, jm);
    }
  }

  private static void assertFindAllEqual(
      String regex, Pattern safe, java.util.regex.Pattern jdk, String input) {
    Matcher sm = safe.matcher(input);
    java.util.regex.Matcher jm = jdk.matcher(input);
    while (true) {
      boolean sf = sm.find();
      boolean jf = jm.find();
      assertThat(sf).as("find %s on %s", regex, input).isEqualTo(jf);
      if (!jf) {
        break;
      }
      assertGroupsEqual(sm, jm);
    }
  }

  private static void assertFindAllEqual(String regex, Pattern fast, Pattern slow, String input) {
    Matcher fm = fast.matcher(input);
    Matcher sm = slow.matcher(input);
    while (true) {
      boolean fb = fm.find();
      boolean sb = sm.find();
      assertThat(fb).as("fast vs slow find %s on %s", regex, input).isEqualTo(sb);
      if (!sb) {
        break;
      }
      assertThat(fm.start()).isEqualTo(sm.start());
      assertThat(fm.end()).isEqualTo(sm.end());
      for (int g = 1; g <= fast.numGroups(); g++) {
        assertThat(fm.start(g)).isEqualTo(sm.start(g));
        assertThat(fm.end(g)).isEqualTo(sm.end(g));
      }
    }
  }

  private static void assertReplaceEqual(
      String regex, Pattern safe, java.util.regex.Pattern jdk, String input, String replacement) {
    assertThat(safe.matcher(input).replaceAll(replacement))
        .as("replaceAll %s with %s", regex, replacement)
        .isEqualTo(jdk.matcher(input).replaceAll(replacement));
    assertThat(safe.matcher(input).replaceFirst(replacement))
        .as("replaceFirst %s with %s", regex, replacement)
        .isEqualTo(jdk.matcher(input).replaceFirst(replacement));
  }

  private static void assertUtf8Parity(
      String regex, Pattern pattern, Pattern noFastPattern, String input) {
    byte[] bytes = input.getBytes(UTF_8);
    Utf8Input utf8 = Utf8Input.trusted(bytes);

    Matcher sm = pattern.matcher(input);
    Utf8Matcher um = pattern.matcher(utf8);
    Utf8Matcher umSlow = noFastPattern.matcher(utf8);
    assertThat(um.matches()).as("utf8 matches %s", regex).isEqualTo(sm.matches());
    assertThat(um.matches()).as("utf8 fast vs slow matches %s", regex).isEqualTo(umSlow.matches());
    sm.reset();
    um.reset();
    umSlow.reset();
    assertThat(um.lookingAt()).as("utf8 lookingAt %s", regex).isEqualTo(sm.lookingAt());
    if (sm.lookingAt()) {
      assertThat(new String(bytes, um.start(), um.end() - um.start(), UTF_8)).isEqualTo(sm.group());
    }
    um.reset();
    umSlow.reset();
    while (true) {
      boolean uf = um.find();
      boolean sf = umSlow.find();
      assertThat(uf).as("utf8 fast vs slow find %s on %s", regex, input).isEqualTo(sf);
      if (!sf) {
        break;
      }
      assertThat(um.start()).isEqualTo(umSlow.start());
      assertThat(um.end()).isEqualTo(umSlow.end());
      for (int g = 1; g <= pattern.numGroups(); g++) {
        assertThat(um.start(g)).isEqualTo(umSlow.start(g));
        assertThat(um.end(g)).isEqualTo(umSlow.end(g));
      }
    }
    // For non-nullable patterns (or inputs without supplementary pairs), UTF-8 and String match
    // sequences match 1-to-1.
    boolean hasSupplementary = input.codePoints().anyMatch(Character::isSupplementaryCodePoint);
    if (!pattern.astAnalysis().canMatchEmpty() || !hasSupplementary) {
      sm.reset();
      um.reset();
      while (true) {
        boolean sf = sm.find();
        boolean uf = um.find();
        assertThat(uf).as("utf8 find %s on %s", regex, input).isEqualTo(sf);
        if (!sf) {
          break;
        }
        assertThat(new String(bytes, um.start(), um.end() - um.start(), UTF_8))
            .isEqualTo(sm.group());
        for (int g = 1; g <= pattern.numGroups(); g++) {
          assertThat(new String(bytes, um.start(g), um.end(g) - um.start(g), UTF_8))
              .isEqualTo(sm.group(g));
        }
      }
    }
  }

  private static void assertGroupsEqual(Matcher sm, java.util.regex.Matcher jm) {
    assertThat(sm.start()).isEqualTo(jm.start());
    assertThat(sm.end()).isEqualTo(jm.end());
    assertThat(sm.groupCount()).isEqualTo(jm.groupCount());
    for (int g = 1; g <= jm.groupCount(); g++) {
      assertThat(sm.start(g)).isEqualTo(jm.start(g));
      assertThat(sm.end(g)).isEqualTo(jm.end(g));
    }
  }

  private static boolean hasUnpairedSurrogate(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
          return true;
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return true;
      }
    }
    return false;
  }
}

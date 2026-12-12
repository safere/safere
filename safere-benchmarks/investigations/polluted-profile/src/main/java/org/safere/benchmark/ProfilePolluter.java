// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.safere.Matcher;
import org.safere.Pattern;
import org.safere.Utf8Input;
import org.safere.Utf8Matcher;
import org.safere.Utf8Sink;

/**
 * Deterministic JIT type-profile polluter using only SafeRE's public API.
 *
 * <p>Single-pattern JMH forks see monomorphic receiver profiles at internal dispatch sites. Real
 * applications that mix {@link String}, bounded regions, and {@link Utf8Input} inputs across
 * multiple pattern families in one JVM populate those call sites with all concrete implementations.
 * Running {@link #pollute(Mode, int, int)} before timing reproduces that steady-state profile.
 */
final class ProfilePolluter {

  /** Pollution intensity and string-coder coverage mode. */
  enum Mode {
    /** Exercises all SafeRE paths with both Latin-1 and UTF-16 strings. */
    FULL,
    /** Exercises all SafeRE paths using Latin-1 strings only. */
    ASCII,
    /** Exercises only JDK {@link String} methods with Latin-1 and UTF-16 strings (no SafeRE). */
    UTF16_ONLY
  }

  /** Input substrate exercised by a corpus entry. */
  enum Substrate {
    STRING,
    REGION,
    UTF8
  }

  /** Public operation exercised by a corpus entry. */
  enum Operation {
    FIND,
    MATCHES,
    LOOKING_AT,
    REPLACE_ALL,
    SPLIT
  }

  /** Descriptor of one deterministic pollution entry. */
  record Entry(
      String id,
      String regex,
      String fullInput,
      String asciiInput,
      int regionStart,
      int regionEndOffset,
      boolean lazyShiftDfaNoAnchoringBounds,
      Set<Substrate> substrates,
      Set<Operation> operations) {
    String inputFor(Mode mode) {
      return mode == Mode.ASCII ? asciiInput : fullInput;
    }
  }

  private static final String REVERSE_INNER_PADDING = "the quick brown fox jumps over ".repeat(16);

  static final List<Entry> CORPUS =
      List.of(
          new Entry(
              "literal",
              "needle_lit",
              "prefix needle_lit suffix",
              "prefix needle_lit suffix",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "literalAlt",
              "apple|banana|cherry",
              "orange pear cherry plum",
              "orange pear cherry plum",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "keywordAlt",
              "(?i)\\b(?:foo|bar|baz)\\b",
              "alpha BAR gamma baz",
              "alpha BAR gamma baz",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "singleCharClass",
              "[a-z0-9_]+",
              "abc_123_xyz",
              "abc_123_xyz",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "shiftDfaResolved",
              "[a-zA-Z_][a-zA-Z0-9_]*",
              "identifier_42",
              "identifier_42",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "shiftDfaLazy",
              "[a-z]+[0-9]+",
              "xxabc123yy",
              "xxabc123yy",
              2,
              2,
              true,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "onePass",
              "^([a-zA-Z0-9_.-]+):([0-9]+)$",
              "host.example-01:8080",
              "host.example-01:8080",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "dfaForwardReverse",
              "(?m)[a-z]+[0-9]{3}$",
              "alpha1 beta2 gamma12 delta\nepsilon3 zeta4 gamma123\ndelta4 omega5",
              "alpha1 beta2 gamma12 delta\nepsilon3 zeta4 gamma123\ndelta4 omega5",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "dfaNoMatch",
              "(?m)[a-z]+[0-9]{3}$",
              "alpha1 beta2 gamma12 delta epsilon\nzeta3 eta4 theta12 iota kappa\n",
              "alpha1 beta2 gamma12 delta epsilon\nzeta3 eta4 theta12 iota kappa\n",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "dfaStateAccel",
              "foo[^x]*bar",
              "zzfooxxxxfoo123barzz",
              "zzfooxxxxfoo123barzz",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "dfaGeneralNonAscii",
              "(?m)\\p{L}+[0-9]{2}$",
              "東京123\nПривет99\n😀abc42",
              "alpha123\nbeta99\ngamma42",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "dfaGeneralNonAsciiNoMatch",
              "\\p{L}+[0-9]{3}",
              "東京の天気1は晴れです2 漢字と仮名12 Съешь ещё булок 😀 x",
              "alpha1 beta2 gamma12 delta epsilon zeta3 eta4 theta12 x",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "reverseInner",
              "[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+",
              REVERSE_INNER_PADDING + "user.name@example.org tail",
              REVERSE_INNER_PADDING + "user.name@example.org tail",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND, Operation.MATCHES, Operation.LOOKING_AT)),
          new Entry(
              "fallbackRunner",
              ".*?abc$",
              "zz prefix abc",
              "zz prefix abc",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.allOf(Operation.class)),
          new Entry(
              "accelLiteral",
              "tok_[0-9]+",
              "xx tok_123 yy",
              "xx tok_123 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelCaseInsensitive",
              "(?i)token[0-9]+",
              "xx ToKeN42 yy",
              "xx ToKeN42 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelUnicodeCaseInsensitive",
              "(?iu)café[0-9]+",
              "xx CAFÉ42 yy",
              "xx CAFÉ42 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelFixedOffset",
              "\\d{4}-\\d{2}-\\d{2}",
              "xx 2026-04-15 yy",
              "xx 2026-04-15 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelFixedOffsetClass",
              "[a-z]{2}[0-9]+",
              "xx ab1234 yy",
              "xx ab1234 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelCharClass",
              "[0-9][a-z]+",
              "xx 7hello yy",
              "xx 7hello yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelLineAnchor",
              "(?m)^[a-z]+:[0-9]+",
              "123\nkey:99\nend",
              "123\nkey:99\nend",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelLeadingExpansion",
              "a+b",
              "xxxxaaabyy",
              "xxxxaaabyy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelLeadingWildcard",
              ".*needle_exp",
              "xxxxneedle_expyy",
              "xxxxneedle_expyy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "accelMultiLiteral",
              "(?:alpha|bravo|charlie)[0-9]+",
              "xx charlie77 yy",
              "xx charlie77 yy",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "rejectDisjointLiterals",
              ".*(?:apple|banana|cherry).*",
              "ordinary prose with grape and pear",
              "ordinary prose with grape and pear",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "rejectEndAnchoredClass",
              "[a-z]+.*[0-9]$",
              "ordinary prose with no trailing digit",
              "ordinary prose with no trailing digit",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)),
          new Entry(
              "rejectComposite",
              ".*foo.*[0-9]+.*bar$",
              "ordinary prose without required tokens",
              "ordinary prose without required tokens",
              1,
              1,
              false,
              EnumSet.allOf(Substrate.class),
              EnumSet.of(Operation.FIND)));

  private static volatile boolean polluted;
  private static volatile long sink;

  private ProfilePolluter() {}

  /** Returns whether {@link #pollute} has already run in this JVM. */
  static boolean isPolluted() {
    return polluted;
  }

  /** Executes the deterministic pollution pass and folds all outcomes into a volatile sink. */
  static void pollute(Mode mode, int rounds, int replaceSplitRounds) {
    polluted = true;
    long acc = sink;
    if (mode == Mode.UTF16_ONLY) {
      acc ^= polluteJdkStringsOnly(rounds);
      sink = acc;
      return;
    }

    int count = CORPUS.size();
    Pattern[] patterns = new Pattern[count];
    String[] strings = new String[count];
    Utf8Input[] utf8Inputs = new Utf8Input[count];
    int[] utf8RegionStarts = new int[count];
    int[] utf8RegionEnds = new int[count];
    CountingUtf8Sink utf8Sink = new CountingUtf8Sink();
    Utf8Input utf8Replacement = Utf8Input.validated("R".getBytes(UTF_8));

    for (int i = 0; i < count; i++) {
      Entry entry = CORPUS.get(i);
      patterns[i] = Pattern.compile(entry.regex());
      String input = entry.inputFor(mode);
      strings[i] = input;
      if (entry.substrates().contains(Substrate.UTF8)) {
        byte[] bytes = input.getBytes(UTF_8);
        utf8Inputs[i] = Utf8Input.validated(bytes);
        utf8RegionStarts[i] = input.substring(0, entry.regionStart()).getBytes(UTF_8).length;
        utf8RegionEnds[i] =
            input.substring(0, input.length() - entry.regionEndOffset()).getBytes(UTF_8).length;
      }
    }

    for (int round = 0; round < rounds; round++) {
      boolean runReplaceSplit = round < replaceSplitRounds;
      for (int i = 0; i < count; i++) {
        Entry entry = CORPUS.get(i);
        Pattern pattern = patterns[i];
        String text = strings[i];
        Utf8Input utf8 = utf8Inputs[i];
        int regStart = entry.regionStart();
        int regEnd = text.length() - entry.regionEndOffset();
        int uStart = utf8RegionStarts[i];
        int uEnd = utf8RegionEnds[i];
        boolean runString = entry.substrates().contains(Substrate.STRING);
        boolean runRegion = entry.substrates().contains(Substrate.REGION);
        boolean runUtf8 = entry.substrates().contains(Substrate.UTF8);

        if (entry.operations().contains(Operation.FIND)) {
          if (runString) {
            Matcher m = pattern.matcher(text);
            if (m.find()) {
              acc += m.start() + m.end();
            }
          }
          if (runRegion) {
            Matcher rm = pattern.matcher(text).region(regStart, regEnd);
            if (rm.find()) {
              acc += rm.start() + rm.end();
            }
          }
          if (runUtf8) {
            Utf8Matcher um = pattern.matcher(utf8);
            if (um.find()) {
              acc += um.start() + um.end();
            }
            if (runRegion) {
              Utf8Matcher urm = pattern.matcher(utf8).region(uStart, uEnd);
              if (urm.find()) {
                acc += urm.start() + urm.end();
              }
            }
            if (pattern.find(utf8)) {
              acc++;
            }
          }
        }

        if (entry.operations().contains(Operation.MATCHES)) {
          if (runString) {
            Matcher m = pattern.matcher(text);
            if (entry.lazyShiftDfaNoAnchoringBounds()) {
              m.useAnchoringBounds(false);
            }
            if (m.matches()) {
              acc += 3;
            }
          }
          if (runRegion) {
            Matcher rm = pattern.matcher(text).region(regStart, regEnd);
            if (entry.lazyShiftDfaNoAnchoringBounds()) {
              rm.useAnchoringBounds(false);
            }
            if (rm.matches()) {
              acc += 5;
            }
          }
          if (runUtf8 && !entry.lazyShiftDfaNoAnchoringBounds()) {
            if (pattern.matcher(utf8).matches()) {
              acc += 7;
            }
            if (runRegion && pattern.matcher(utf8).region(uStart, uEnd).matches()) {
              acc += 11;
            }
          }
        }

        if (entry.operations().contains(Operation.LOOKING_AT)) {
          if (runString && pattern.matcher(text).lookingAt()) {
            acc += 13;
          }
          if (runRegion && pattern.matcher(text).region(regStart, regEnd).lookingAt()) {
            acc += 17;
          }
          if (runUtf8) {
            if (pattern.matcher(utf8).lookingAt()) {
              acc += 19;
            }
            if (runRegion && pattern.matcher(utf8).region(uStart, uEnd).lookingAt()) {
              acc += 23;
            }
          }
        }

        if (runReplaceSplit) {
          if (entry.operations().contains(Operation.REPLACE_ALL)) {
            if (runString) {
              acc += pattern.matcher(text).replaceAll("R").length();
            }
            if (runRegion) {
              acc += pattern.matcher(text).region(regStart, regEnd).replaceAll("R").length();
            }
            if (runUtf8) {
              utf8Sink.reset();
              pattern.matcher(utf8).replaceAll(utf8Sink, utf8Replacement);
              acc += utf8Sink.bytesWritten;
            }
          }
          if (runString && entry.operations().contains(Operation.SPLIT)) {
            acc += pattern.split(text).length;
          }
        }
      }
    }
    sink = acc;
  }

  private static long polluteJdkStringsOnly(int rounds) {
    String latin1 = "the quick brown fox jumps over the lazy dog 0123456789";
    String utf16 = "東京の天気は晴れです Привет мир 😀 0123456789";
    long acc = 0;
    for (int round = 0; round < rounds; round++) {
      String s = (round & 1) == 0 ? latin1 : utf16;
      for (int i = 0; i < s.length(); i++) {
        acc += s.charAt(i);
        acc += s.codePointAt(i);
      }
      acc += s.codePointBefore(s.length());
      acc += s.indexOf('9');
      acc += s.indexOf("012");
    }
    return acc;
  }

  private static final class CountingUtf8Sink implements Utf8Sink {
    long bytesWritten;

    void reset() {
      bytesWritten = 0;
    }

    @Override
    public void append(byte[] bytes, int offset, int length) {
      bytesWritten += length;
    }
  }
}

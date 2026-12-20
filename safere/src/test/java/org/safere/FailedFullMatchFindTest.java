// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Specification-based coverage for find() after a failed full match. */
@DisabledForCrosscheck(
    "SafeRE follows the documented find position and continuation; JDK leaks failed full-match"
        + " state")
class FailedFullMatchFindTest {

  @Test
  void failedFullMatchesPreserveInitialFindPosition() {
    // Issue #818: Matcher.find() starts at the region beginning when no find has succeeded.
    // Preserve that documented behavior, even where JDK 26.0.1 skips the initial match.
    for (String anchor : List.of("\\A", "^")) {
      for (String atom : List.of("a", "😀")) {
        for (String quantifier : List.of("?", "*", "{0,2}", "??", "*?")) {
          for (boolean empty : List.of(false, true)) {
            for (int offset : List.of(0, 2)) {
              for (int attempts : List.of(1, 2)) {
                String regex = anchor + "(" + atom + quantifier + ")";
                String input = (empty ? "" : atom) + "!";
                String text = offset == 0 ? input : "xx" + input + "yy";
                Matcher matcher = Pattern.compile(regex).matcher(text);
                if (offset != 0) {
                  matcher.region(offset, offset + input.length());
                }
                for (int attempt = 0; attempt < attempts; attempt++) {
                  assertThat(matcher.matches()).as("full match: %s", regex).isFalse();
                  assertThat(matcher.hasMatch()).isFalse();
                  assertThatThrownBy(matcher::group).isInstanceOf(IllegalStateException.class);
                }

                boolean reluctant = quantifier.equals("??") || quantifier.equals("*?");
                String expected = empty || reluctant ? "" : atom;
                assertThat(matcher.find())
                    .as("first find: %s, input=%s, offset=%s", regex, input, offset)
                    .isTrue();
                assertThat(matcher.start()).isEqualTo(offset);
                assertThat(matcher.end()).isEqualTo(offset + expected.length());
                assertThat(matcher.group()).isEqualTo(expected);
                assertThat(matcher.group(1)).isEqualTo(expected);
                assertThat(matcher.start(1)).isEqualTo(offset);
                assertThat(matcher.end(1)).isEqualTo(offset + expected.length());
                assertThat(matcher.find()).isFalse();
              }
            }
          }
        }
      }
    }
  }

  @Test
  void failedFullMatchPreservesContinuationAfterSuccessfulFind() {
    // Issue #1165: failed matches() after a successful find() must invalidate the current match
    // without overwriting the continuation position.
    for (String atom : List.of("a", "😀")) {
      String input = atom + atom + atom + "!";
      int atomLen = atom.length();
      int atomBytes = atom.getBytes(UTF_8).length;
      for (String regex : List.of(atom + "?" + atom, "(?:" + atom + "|)" + atom)) {
        Pattern pattern = Pattern.compile(regex);
        for (int offset : List.of(0, 2)) {
          String text = offset == 0 ? input : "xx" + input + "yy";
          for (int attempts : List.of(1, 2)) {
            Matcher matcher = pattern.matcher(text);
            if (offset != 0) {
              matcher.region(offset, offset + input.length());
            }
            assertThat(matcher.find()).as("first find: %s", regex).isTrue();
            assertThat(matcher.start()).isEqualTo(offset);
            assertThat(matcher.end()).isEqualTo(offset + 2 * atomLen);
            assertThat(matcher.group()).isEqualTo(atom + atom);

            for (int attempt = 0; attempt < attempts; attempt++) {
              assertThat(matcher.matches()).as("failed matches: %s", regex).isFalse();
              assertThat(matcher.hasMatch()).isFalse();
              assertThatThrownBy(matcher::group).isInstanceOf(IllegalStateException.class);
            }

            assertThat(matcher.find())
                .as("continuation find: %s, offset=%s, attempts=%s", regex, offset, attempts)
                .isTrue();
            assertThat(matcher.start()).isEqualTo(offset + 2 * atomLen);
            assertThat(matcher.end()).isEqualTo(offset + 3 * atomLen);
            assertThat(matcher.group()).isEqualTo(atom);
            assertThat(matcher.find()).isFalse();

            byte[] utf8 = text.getBytes(UTF_8);
            int byteOffset = offset; // ASCII "xx" prefix is 1 byte per char
            int inputBytes = input.getBytes(UTF_8).length;
            Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(utf8));
            if (offset != 0) {
              utf8Matcher.region(byteOffset, byteOffset + inputBytes);
            }
            assertThat(utf8Matcher.find()).isTrue();
            assertThat(utf8Matcher.start()).isEqualTo(byteOffset);
            assertThat(utf8Matcher.end()).isEqualTo(byteOffset + 2 * atomBytes);

            for (int attempt = 0; attempt < attempts; attempt++) {
              assertThat(utf8Matcher.matches()).isFalse();
              assertThatThrownBy(utf8Matcher::start).isInstanceOf(IllegalStateException.class);
              assertThatThrownBy(utf8Matcher::end).isInstanceOf(IllegalStateException.class);
            }

            assertThat(utf8Matcher.find()).isTrue();
            assertThat(utf8Matcher.start()).isEqualTo(byteOffset + 2 * atomBytes);
            assertThat(utf8Matcher.end()).isEqualTo(byteOffset + 3 * atomBytes);
            assertThat(utf8Matcher.find()).isFalse();
          }
        }
      }
    }
  }

  @Test
  void failedFullMatchPreservesExhaustionAfterFindLoop() {
    // Issue #1165: failed matches() after an exhausted find() loop must not rediscover earlier
    // matches.
    for (String atom : List.of("a", "😀")) {
      String segment = "S" + atom + "E";
      String input = segment + "x" + segment;
      int segLen = segment.length();
      int segBytes = segment.getBytes(UTF_8).length;
      for (String regex : List.of("S(" + atom + "?)*E", "S" + atom + "*E")) {
        Pattern pattern = Pattern.compile(regex);
        for (int offset : List.of(0, 2)) {
          String text = offset == 0 ? input : "xx" + input + "yy";
          for (int attempts : List.of(1, 2)) {
            Matcher matcher = pattern.matcher(text);
            if (offset != 0) {
              matcher.region(offset, offset + input.length());
            }
            assertThat(matcher.find()).isTrue();
            assertThat(matcher.start()).isEqualTo(offset);
            assertThat(matcher.end()).isEqualTo(offset + segLen);
            assertThat(matcher.find()).isTrue();
            assertThat(matcher.start()).isEqualTo(offset + segLen + 1);
            assertThat(matcher.end()).isEqualTo(offset + 2 * segLen + 1);
            assertThat(matcher.find()).isFalse();

            for (int attempt = 0; attempt < attempts; attempt++) {
              assertThat(matcher.matches()).as("failed matches: %s", regex).isFalse();
              assertThat(matcher.hasMatch()).isFalse();
              assertThatThrownBy(matcher::group).isInstanceOf(IllegalStateException.class);
            }

            assertThat(matcher.find())
                .as("post-exhaustion find: %s, offset=%s, attempts=%s", regex, offset, attempts)
                .isFalse();

            byte[] utf8 = text.getBytes(UTF_8);
            int byteOffset = offset;
            int inputBytes = input.getBytes(UTF_8).length;
            Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.validated(utf8));
            if (offset != 0) {
              utf8Matcher.region(byteOffset, byteOffset + inputBytes);
            }
            assertThat(utf8Matcher.find()).isTrue();
            assertThat(utf8Matcher.start()).isEqualTo(byteOffset);
            assertThat(utf8Matcher.end()).isEqualTo(byteOffset + segBytes);
            assertThat(utf8Matcher.find()).isTrue();
            assertThat(utf8Matcher.start()).isEqualTo(byteOffset + segBytes + 1);
            assertThat(utf8Matcher.end()).isEqualTo(byteOffset + 2 * segBytes + 1);
            assertThat(utf8Matcher.find()).isFalse();

            for (int attempt = 0; attempt < attempts; attempt++) {
              assertThat(utf8Matcher.matches()).isFalse();
              assertThatThrownBy(utf8Matcher::start).isInstanceOf(IllegalStateException.class);
              assertThatThrownBy(utf8Matcher::end).isInstanceOf(IllegalStateException.class);
            }

            assertThat(utf8Matcher.find()).isFalse();
          }
        }
      }
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.safere.PatternSetDifferentialFuzzer.Case;

/** Bounded pattern-set and input generator shared by Jazzer and deterministic JUnit sweeps. */
final class PatternSetGrammar {
  private static final String INLINE_FLAG_LETTERS = "imdsuU";

  private static final int[] COMMON_FLAGS = {
    Pattern.CASE_INSENSITIVE,
    Pattern.MULTILINE,
    Pattern.UNIX_LINES,
    Pattern.UNICODE_CASE,
    Pattern.UNICODE_CHARACTER_CLASS,
    Pattern.DOTALL
  };

  private static final List<String> ATOMS =
      List.of(
          "a",
          "b",
          "A",
          "é",
          "\\x{1F600}",
          "\\n",
          "\\r",
          ".",
          "\\w",
          "\\W",
          "\\d",
          "\\s",
          "\\S",
          "[a-c]",
          "[^a]",
          "\\p{L}",
          "\\p{Lu}",
          "k",
          "i",
          "\\u0130",
          "\\R",
          "\\h",
          "[\\r\\n]",
          "\\x{0301}",
          "\\uD83D",
          "\\uDE00",
          "_",
          "1");

  private static final List<String> ASSERTIONS =
      List.of(
          "^",
          "$",
          "\\A",
          "\\z",
          "\\Z",
          "\\b",
          "\\B",
          "\\b{g}",
          "(?:)",
          "(?m)^",
          "(?m)$",
          "(?d)$",
          "(?md)^",
          "(?U)\\b",
          "\\b{g}\\b{g}",
          "a*",
          "(?:x|)");

  private static final List<String> CONSUMING_QUANTS =
      List.of("", "", "", "*", "+", "?", "{0,2}", "{2}", "*?", "+?");

  // Possessive quantifiers are accepted only on statically zero-width operands.
  private static final List<String> ZERO_WIDTH_QUANTS =
      List.of("", "", "", "?", "*", "+", "?+", "{0,2}");

  private static final List<String> FORCERS = List.of("\\X", "\\G");

  private static final List<String> INPUT_PIECES =
      List.of(
          "a",
          "b",
          "A",
          "B",
          "é",
          "É",
          "😀",
          "\uD83D",
          "\uDE00",
          "\n",
          "\r",
          "\r\n",
          "\u0085",
          "\u2028",
          "\u000B",
          "\u000C",
          " ",
          "_",
          "1",
          "e\u0301",
          "\u0301",
          "\u0130",
          "\u0131",
          "\u212A",
          "k",
          "K",
          "i",
          "I",
          "\u017F",
          "s",
          "S",
          "\u200D",
          "🇺🇸",
          "🇺",
          "\u1100\u1161",
          "\u0915\u094D\u0937",
          "👩\u200D💻",
          "\uFE0F",
          "\r\n\r\n",
          "\n\n",
          "ab");

  private static final List<byte[]> INVALID_UTF8_FRAGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xC3},
          new byte[] {(byte) 0xFF},
          new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
          new byte[] {(byte) 0xF0, (byte) 0x9F},
          new byte[] {(byte) 0xC0, (byte) 0xAF},
          new byte[] {(byte) 0xE2, (byte) 0x80},
          new byte[] {0x00});

  private static final List<byte[]> UTF8_VALID_PIECES = buildUtf8ValidPieces();

  private PatternSetGrammar() {}

  /** Minimal randomness source unifying Jazzer's {@link FuzzedDataProvider} and {@link Random}. */
  interface Source {
    int nextInt(int min, int max);

    default <T> T pick(List<T> values) {
      return values.get(nextInt(0, values.size() - 1));
    }

    default boolean oneIn(int n) {
      return nextInt(0, n - 1) == 0;
    }
  }

  static Source from(FuzzedDataProvider data) {
    return data::consumeInt;
  }

  static Source from(Random random) {
    return (min, max) -> min == max ? min : min + random.nextInt(max - min + 1);
  }

  static Case consumeCase(FuzzedDataProvider data) {
    return consumeCase(from(data));
  }

  static Case consumeCase(Source source) {
    PatternSet.Anchor[] anchors = PatternSet.Anchor.values();
    PatternSet.Anchor anchor = anchors[source.nextInt(0, anchors.length - 1)];
    boolean allowForcers = source.oneIn(6);

    int sizeBucket = source.nextInt(0, 5);
    int size =
        switch (sizeBucket) {
          case 0, 1 -> 1;
          case 2, 3, 4 -> source.nextInt(2, 8);
          default -> source.nextInt(9, 68);
        };

    List<String> members = new ArrayList<>(size);
    List<Integer> flags = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      int memberFlags = consumeFlags(source);
      String pattern;
      if ((memberFlags & Pattern.LITERAL) != 0) {
        pattern = source.pick(INPUT_PIECES);
      } else if (!members.isEmpty() && source.oneIn(4)) {
        // Near-duplicate of an earlier member with an extra assertion.
        String base = members.get(source.nextInt(0, members.size() - 1));
        String assertion = consumeAssertion(source, allowForcers);
        pattern = source.oneIn(2) ? assertion + base : base + assertion;
      } else {
        pattern = consumeMember(source, allowForcers);
      }
      members.add(pattern);
      flags.add(memberFlags);
    }

    int inputCount = source.nextInt(2, 5);
    List<String> inputs = new ArrayList<>(inputCount);
    for (int i = 0; i < inputCount; i++) {
      inputs.add(consumeInput(source));
    }
    int mediumBudget = source.nextInt(4, 64);
    return new Case(
        anchor, List.copyOf(members), List.copyOf(flags), List.copyOf(inputs), mediumBudget);
  }

  static List<byte[]> consumeByteInputs(FuzzedDataProvider data) {
    return consumeByteInputs(from(data));
  }

  static List<byte[]> consumeByteInputs(Source source) {
    int count = source.nextInt(1, 4);
    List<byte[]> inputs = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int pieces = source.oneIn(4) ? source.nextInt(0, 24) : source.nextInt(0, 8);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      for (int p = 0; p < pieces; p++) {
        byte[] chunk =
            source.oneIn(3) ? source.pick(INVALID_UTF8_FRAGMENTS) : source.pick(UTF8_VALID_PIECES);
        out.write(chunk, 0, chunk.length);
      }
      inputs.add(out.toByteArray());
    }
    return inputs;
  }

  private static String consumeMember(Source source, boolean allowForcers) {
    StringBuilder sb = new StringBuilder();
    if (source.oneIn(5)) {
      sb.append("(?").append(consumeInlineFlags(source)).append(')');
    }
    int count = source.nextInt(1, 3);
    for (int i = 0; i < count; i++) {
      sb.append(consumeNode(source, allowForcers, 0));
    }
    return sb.toString();
  }

  private static String consumeNode(Source source, boolean allowForcers, int depth) {
    int choice = depth >= 2 ? source.nextInt(0, 1) : source.nextInt(0, 5);
    return switch (choice) {
      case 0 -> source.pick(ATOMS) + source.pick(CONSUMING_QUANTS);
      case 1 -> consumeAssertion(source, allowForcers);
      case 2 -> {
        StringBuilder sb = new StringBuilder();
        int count = source.nextInt(1, 3);
        for (int i = 0; i < count; i++) {
          sb.append(consumeNode(source, allowForcers, depth + 1));
        }
        yield sb.toString();
      }
      case 3 ->
          "(?:"
              + consumeNode(source, allowForcers, depth + 1)
              + "|"
              + consumeNode(source, allowForcers, depth + 1)
              + ")"
              + source.pick(CONSUMING_QUANTS);
      case 4 ->
          "(?"
              + consumeInlineFlags(source)
              + ":"
              + consumeNode(source, allowForcers, depth + 1)
              + ")";
      default ->
          "(?:"
              + consumeNode(source, allowForcers, depth + 1)
              + ")"
              + source.pick(CONSUMING_QUANTS);
    };
  }

  private static String consumeAssertion(Source source, boolean allowForcers) {
    if (allowForcers && source.oneIn(10)) {
      return source.pick(FORCERS);
    }
    String assertion = source.pick(ASSERTIONS);
    // Only statically zero-width assertions may take possessive quantifiers.
    if (!assertion.equals("a*") && !assertion.equals("(?:x|)") && source.oneIn(6)) {
      return assertion + source.pick(ZERO_WIDTH_QUANTS);
    }
    return assertion;
  }

  private static String consumeInlineFlags(Source source) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < INLINE_FLAG_LETTERS.length(); i++) {
      if (source.oneIn(3)) {
        sb.append(INLINE_FLAG_LETTERS.charAt(i));
      }
    }
    if (sb.isEmpty()) {
      sb.append(INLINE_FLAG_LETTERS.charAt(source.nextInt(0, INLINE_FLAG_LETTERS.length() - 1)));
    }
    return sb.toString();
  }

  private static int consumeFlags(Source source) {
    if (source.oneIn(3)) {
      return 0;
    }
    int flags = 0;
    for (int flag : COMMON_FLAGS) {
      if (source.oneIn(3)) {
        flags |= flag;
      }
    }
    if (source.oneIn(32)) {
      flags |= Pattern.LITERAL;
    } else if (source.oneIn(32)) {
      flags |= Pattern.COMMENTS;
    }
    return flags;
  }

  private static String consumeInput(Source source) {
    int count = source.oneIn(4) ? source.nextInt(0, 30) : source.nextInt(0, 6);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < count; i++) {
      sb.append(source.pick(INPUT_PIECES));
    }
    return sb.toString();
  }

  private static List<byte[]> buildUtf8ValidPieces() {
    List<byte[]> result = new ArrayList<>();
    for (String piece : INPUT_PIECES) {
      // Skip lone surrogates when building valid UTF-8 pieces; invalid sequences come separately.
      if (containsLoneSurrogate(piece)) {
        continue;
      }
      result.add(piece.getBytes(UTF_8));
    }
    return List.copyOf(result);
  }

  private static boolean containsLoneSurrogate(String s) {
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

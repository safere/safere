// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.PatternSyntaxException;
import org.safere.PatternSet.Anchor;

/**
 * Property differential fuzzer comparing {@link PatternSet} membership against per-member {@link
 * Pattern} evaluation, tight-budget ({@code compile(1)}) and intermediate DFA state budgets, fresh
 * DFAs, inline-flag rewrites, single-member sets, fallback forcers, and direct UTF-8 multi-match
 * DFA scans.
 */
public final class PatternSetDifferentialFuzzer {
  private static final HexFormat HEX = HexFormat.of();

  /** One generated pattern set and the inputs evaluated against it to build DFA cache warmth. */
  record Case(
      Anchor anchor,
      List<String> members,
      List<Integer> flags,
      List<String> inputs,
      int mediumBudget) {}

  /** Summary returned by {@link #check(Case)} for deterministic path-coverage accounting. */
  record Stats(boolean exercisedDfa, int inputChecks) {}

  @FuzzTest(maxDuration = "30s")
  void membership(FuzzedDataProvider data) {
    check(PatternSetGrammar.consumeCase(data));
  }

  @FuzzTest(maxDuration = "30s")
  void utf8Dfa(FuzzedDataProvider data) {
    checkUtf8(PatternSetGrammar.consumeCase(data), PatternSetGrammar.consumeByteInputs(data));
  }

  /** Replay helper for reproducing a single input failure from a diagnostic snippet. */
  static void check(
      Anchor anchor, List<String> members, List<Integer> flags, String input, int mediumBudget) {
    check(new Case(anchor, members, flags, List.of(input), mediumBudget));
  }

  /** Runs every String membership check for {@code c}; throws with a replayable diagnostic. */
  static Stats check(Case c) {
    PatternSet warm =
        compileAllowingSyntaxOrTooLarge(
            c.anchor, c.members, c.flags, PatternSet.DEFAULT_MAX_DFA_STATES);
    if (warm == null) {
      return new Stats(false, 0);
    }
    PatternSet tightBudget = compileStrict(c.anchor, c.members, c.flags, 1);
    PatternSet medium = compileStrict(c.anchor, c.members, c.flags, c.mediumBudget);

    int n = c.members.size();
    List<Pattern> memberPatterns = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      memberPatterns.add(Pattern.compile(c.members.get(i), c.flags.get(i)));
    }

    PatternSet inlineSet = compileInlineEquivalent(c);
    PatternSet singleSet =
        n > 1
            ? compileStrict(
                c.anchor,
                List.of(c.members.getFirst()),
                List.of(c.flags.getFirst()),
                PatternSet.DEFAULT_MAX_DFA_STATES)
            : null;
    PatternSet graphemeForcer = compileWithForcer(c, "\\X");
    PatternSet previousMatchForcer = compileWithForcer(c, "\\G");

    boolean anchored = c.anchor != Anchor.UNANCHORED;
    boolean hasDfa = warm.prog() != null;
    boolean allDfa = hasDfa && !warm.hasExactMembers();
    boolean exercisedDfa = false;
    int checks = 0;

    for (String input : c.inputs) {
      List<Integer> expected = oracle(c.anchor, memberPatterns, input);

      List<Integer> warmActual = warm.match(input);
      assertSameIds("WARM_DEFAULT", describePath(warm), c, input, expected, warmActual);
      boolean warmMatches = warm.matches(input);
      if (warmMatches != !expected.isEmpty()) {
        throw new AssertionError(
            formatMismatch("MATCHES_BOOL", describePath(warm), c, input, expected, warmActual)
                + "\n  matches(): expected="
                + !expected.isEmpty()
                + " actual="
                + warmMatches);
      }
      Dfa cached = warm.cachedDfa();
      if (hasDfa && cached != null && !cached.lastSearchBailed()) {
        exercisedDfa = true;
      }

      List<Integer> tightActual = tightBudget.match(input);
      assertSameIds("TIGHT_BUDGET", describePath(tightBudget), c, input, expected, tightActual);

      List<Integer> mediumActual = medium.match(input);
      assertSameIds("MEDIUM_BUDGET", describePath(medium), c, input, expected, mediumActual);

      if (allDfa) {
        Dfa fresh =
            Dfa.forPatternSet(warm.prog(), PatternSet.DEFAULT_MAX_DFA_STATES, warm.dfaSetup());
        Dfa.ManyMatchResult freshResult = fresh.doSearchMany(input, anchored);
        if (freshResult != null) {
          List<Integer> freshIds = toList(freshResult.matchIds());
          assertSameIds("FRESH_DFA", "DFA(bailed=false)", c, input, expected, freshIds);
        }
      }

      if (inlineSet != null) {
        List<Integer> inlineActual = inlineSet.match(input);
        assertSameIds("INLINE_FLAGS", describePath(inlineSet), c, input, expected, inlineActual);
      }

      if (singleSet != null) {
        List<Integer> expectedSingle = expected.contains(0) ? List.of(0) : List.of();
        List<Integer> singleActual = singleSet.match(input);
        assertSameIds(
            "SINGLE_MEMBER", describePath(singleSet), c, input, expectedSingle, singleActual);
      }

      if (graphemeForcer != null) {
        List<Integer> filtered = filterBelow(graphemeForcer.match(input), n);
        assertSameIds(
            "FORCER_GRAPHEME", describePath(graphemeForcer), c, input, expected, filtered);
      }
      if (previousMatchForcer != null) {
        List<Integer> filtered = filterBelow(previousMatchForcer.match(input), n);
        assertSameIds(
            "FORCER_PREV_MATCH", describePath(previousMatchForcer), c, input, expected, filtered);
      }
      checks++;
    }
    return new Stats(exercisedDfa, checks);
  }

  /**
   * Compares internal {@link Dfa#doSearchMany(InputScanner, boolean)} on raw bytes against {@link
   * Pattern} on valid UTF-8, and checks offset invariance plus sorted in-range IDs on ill-formed
   * bytes (where {@link Utf8Input#trusted(byte[])} leaves exact match results unspecified).
   *
   * @return number of byte inputs handled by the DFA without exceeding its state budget
   */
  static int checkUtf8(Case c, List<byte[]> byteInputs) {
    PatternSet set =
        compileAllowingSyntaxOrTooLarge(
            c.anchor, c.members, c.flags, PatternSet.DEFAULT_MAX_DFA_STATES);
    if (set == null) {
      return 0;
    }
    Prog prog = set.prog();
    if (prog == null || set.hasExactMembers()) {
      return 0;
    }
    int memberCount = c.members.size();
    List<Pattern> memberPatterns = new ArrayList<>(memberCount);
    for (int i = 0; i < memberCount; i++) {
      memberPatterns.add(Pattern.compile(c.members.get(i), c.flags.get(i)));
    }
    boolean anchored = c.anchor != Anchor.UNANCHORED;
    Dfa dfa = Dfa.forPatternSet(prog, PatternSet.DEFAULT_MAX_DFA_STATES, set.dfaSetup());
    int dfaHits = 0;
    for (byte[] bytes : byteInputs) {
      Utf8Input validated = tryValidated(bytes);
      Dfa.ManyMatchResult result = dfa.doSearchMany(new Utf8InputScanner(bytes), anchored);
      byte[] padded = new byte[bytes.length + 2];
      padded[0] = (byte) 0xE2;
      System.arraycopy(bytes, 0, padded, 1, bytes.length);
      padded[bytes.length + 1] = (byte) 0x80;
      Dfa.ManyMatchResult shifted =
          dfa.doSearchMany(new Utf8InputScanner(padded, 1, bytes.length), anchored);
      if (result == null) {
        continue;
      }
      dfaHits++;
      int[] ids = result.matchIds();
      for (int i = 0; i < ids.length; i++) {
        if (ids[i] < 0 || ids[i] >= memberCount || (i > 0 && ids[i] <= ids[i - 1])) {
          throw new AssertionError(
              "Invalid UTF-8 DFA match IDs for "
                  + formatUtf8Mismatch(c, bytes, List.of(), toList(ids)));
        }
      }
      List<Integer> actual = toList(ids);
      if (shifted != null) {
        List<Integer> shiftedIds = toList(shifted.matchIds());
        if (!actual.equals(shiftedIds)) {
          throw new AssertionError(
              "Nonzero-offset UTF-8 DFA mismatch\n"
                  + formatUtf8Mismatch(c, bytes, actual, shiftedIds));
        }
      }
      if (validated != null) {
        List<Integer> expected = oracleUtf8(c.anchor, memberPatterns, validated);
        if (!expected.equals(actual)) {
          throw new AssertionError(formatUtf8Mismatch(c, bytes, expected, actual));
        }
      }
    }
    return dfaHits;
  }

  private static Utf8Input tryValidated(byte[] bytes) {
    try {
      return Utf8Input.validated(bytes);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static PatternSet compileStrict(
      Anchor anchor, List<String> members, List<Integer> flags, int maxDfaStates) {
    PatternSet.Builder builder = new PatternSet.Builder(anchor);
    for (int i = 0; i < members.size(); i++) {
      builder.add(members.get(i), flags.get(i));
    }
    return builder.compile(maxDfaStates);
  }

  private static PatternSet compileAllowingSyntaxOrTooLarge(
      Anchor anchor, List<String> members, List<Integer> flags, int maxDfaStates) {
    try {
      return compileStrict(anchor, members, flags, maxDfaStates);
    } catch (PatternSyntaxException e) {
      // Only skip if Pattern.compile also rejects at least one member (for example a near-duplicate
      // copied from a LITERAL member containing raw metacharacters or COMMENTS whitespace shifts).
      for (int i = 0; i < members.size(); i++) {
        try {
          Pattern.compile(members.get(i), flags.get(i));
        } catch (PatternSyntaxException ignored) {
          return null;
        }
      }
      throw new AssertionError(
          "PatternSet rejected pattern accepted by Pattern.compile: " + members, e);
    } catch (IllegalArgumentException e) {
      if (Objects.equals(e.getMessage(), "compiled pattern set too large")) {
        return null;
      }
      throw e;
    }
  }

  private static PatternSet compileAllowingTooLarge(
      Anchor anchor, List<String> members, List<Integer> flags, int maxDfaStates) {
    try {
      return compileStrict(anchor, members, flags, maxDfaStates);
    } catch (IllegalArgumentException e) {
      if (Objects.equals(e.getMessage(), "compiled pattern set too large")) {
        return null;
      }
      throw e;
    }
  }

  private static PatternSet compileInlineEquivalent(Case c) {
    List<String> rewritten = new ArrayList<>(c.members.size());
    List<Integer> remainingFlags = new ArrayList<>(c.flags.size());
    for (int i = 0; i < c.members.size(); i++) {
      int f = c.flags.get(i);
      if ((f & (Pattern.LITERAL | Pattern.COMMENTS)) != 0) {
        return null;
      }
      String letters = inlineFlagLetters(f);
      rewritten.add(letters.isEmpty() ? c.members.get(i) : "(?" + letters + ")" + c.members.get(i));
      remainingFlags.add(f & Pattern.UNICODE_CHARACTER_CLASS);
    }
    return compileStrict(c.anchor, rewritten, remainingFlags, PatternSet.DEFAULT_MAX_DFA_STATES);
  }

  private static String inlineFlagLetters(int flags) {
    StringBuilder sb = new StringBuilder();
    if ((flags & Pattern.CASE_INSENSITIVE) != 0) {
      sb.append('i');
    }
    if ((flags & Pattern.MULTILINE) != 0) {
      sb.append('m');
    }
    if ((flags & Pattern.DOTALL) != 0) {
      sb.append('s');
    }
    if ((flags & Pattern.UNIX_LINES) != 0) {
      sb.append('d');
    }
    if ((flags & Pattern.UNICODE_CASE) != 0) {
      sb.append('u');
    }
    return sb.toString();
  }

  private static PatternSet compileWithForcer(Case c, String forcer) {
    // Keep large sets fast during deterministic sweeps; fallback scans each member independently.
    if (c.members.size() > 16) {
      return null;
    }
    List<String> members = new ArrayList<>(c.members);
    List<Integer> flags = new ArrayList<>(c.flags);
    members.add(forcer);
    flags.add(0);
    return compileAllowingTooLarge(c.anchor, members, flags, PatternSet.DEFAULT_MAX_DFA_STATES);
  }

  private static List<Integer> oracle(Anchor anchor, List<Pattern> patterns, String input) {
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < patterns.size(); i++) {
      Matcher m = patterns.get(i).matcher(input);
      boolean matched =
          switch (anchor) {
            case UNANCHORED -> m.find();
            case ANCHOR_START -> m.lookingAt();
            case ANCHOR_BOTH -> m.matches();
          };
      if (matched) {
        matches.add(i);
      }
    }
    return matches;
  }

  private static List<Integer> oracleUtf8(Anchor anchor, List<Pattern> patterns, Utf8Input input) {
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < patterns.size(); i++) {
      Utf8Matcher m = patterns.get(i).matcher(input);
      boolean matched =
          switch (anchor) {
            case UNANCHORED -> m.find();
            case ANCHOR_START -> m.lookingAt();
            case ANCHOR_BOTH -> m.matches();
          };
      if (matched) {
        matches.add(i);
      }
    }
    return matches;
  }

  private static List<Integer> toList(int[] ids) {
    List<Integer> result = new ArrayList<>(ids.length);
    for (int id : ids) {
      result.add(id);
    }
    return result;
  }

  private static List<Integer> filterBelow(List<Integer> ids, int limit) {
    List<Integer> result = new ArrayList<>(ids.size());
    for (int id : ids) {
      if (id < limit) {
        result.add(id);
      }
    }
    return result;
  }

  private static void assertSameIds(
      String checkName,
      String path,
      Case c,
      String input,
      List<Integer> expected,
      List<Integer> actual) {
    if (!expected.equals(actual)) {
      throw new AssertionError(formatMismatch(checkName, path, c, input, expected, actual));
    }
  }

  private static String describePath(PatternSet set) {
    if (set.prog() == null) {
      return "EXACT_ONLY";
    }
    Dfa dfa = set.cachedDfa();
    String dfaState =
        dfa == null
            ? "FALLBACK(no-dfa)"
            : (dfa.lastSearchBailed() ? "FALLBACK(budget)" : "DFA(bailed=false)");
    return set.hasExactMembers() ? "PARTITIONED(" + dfaState + "+exact)" : dfaState;
  }

  static String formatMismatch(
      String checkName,
      String path,
      Case c,
      String input,
      List<Integer> expected,
      List<Integer> actual) {
    List<Integer> missing = expected.stream().filter(id -> !actual.contains(id)).toList();
    List<Integer> extra = actual.stream().filter(id -> !expected.contains(id)).toList();
    StringBuilder sb = new StringBuilder();
    sb.append("PatternSet membership mismatch [check=")
        .append(checkName)
        .append(" path=")
        .append(path)
        .append("]\n");
    sb.append("  anchor:   ")
        .append(c.anchor)
        .append("  budget: ")
        .append(c.mediumBudget)
        .append("  size: ")
        .append(c.members.size())
        .append('\n');
    appendMembers(sb, c);
    sb.append("  input:    ")
        .append(quoteJava(input))
        .append("  utf16=[")
        .append(formatUtf16(input))
        .append("]  utf8=[")
        .append(HEX.formatHex(input.getBytes(UTF_8)))
        .append("]\n");
    sb.append("  expected: ")
        .append(expected)
        .append("  actual: ")
        .append(actual)
        .append("  missing=")
        .append(missing)
        .append(" extra=")
        .append(extra)
        .append('\n');
    sb.append("  replay:   PatternSetDifferentialFuzzer.check(PatternSet.Anchor.")
        .append(c.anchor)
        .append(", List.of(");
    for (int i = 0; i < c.members.size(); i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(quoteJava(c.members.get(i)));
    }
    sb.append("), List.of(");
    for (int i = 0; i < c.flags.size(); i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(c.flags.get(i));
    }
    sb.append("), ").append(quoteJava(input)).append(", ").append(c.mediumBudget).append(')');
    return sb.toString();
  }

  private static String formatUtf8Mismatch(
      Case c, byte[] bytes, List<Integer> expected, List<Integer> actual) {
    List<Integer> missing = expected.stream().filter(id -> !actual.contains(id)).toList();
    List<Integer> extra = actual.stream().filter(id -> !expected.contains(id)).toList();
    StringBuilder sb = new StringBuilder();
    sb.append("PatternSet UTF-8 DFA mismatch\n");
    sb.append("  anchor:   ")
        .append(c.anchor)
        .append("  size: ")
        .append(c.members.size())
        .append('\n');
    appendMembers(sb, c);
    sb.append("  bytes:    [").append(HEX.formatHex(bytes)).append("]\n");
    sb.append("  expected: ")
        .append(expected)
        .append("  actual: ")
        .append(actual)
        .append("  missing=")
        .append(missing)
        .append(" extra=")
        .append(extra);
    return sb.toString();
  }

  private static void appendMembers(StringBuilder sb, Case c) {
    for (int i = 0; i < c.members.size(); i++) {
      sb.append(i == 0 ? "  members:  " : "            ")
          .append('[')
          .append(i)
          .append("] ")
          .append(quoteJava(c.members.get(i)))
          .append("  flags=0x")
          .append(Integer.toHexString(c.flags.get(i)))
          .append('\n');
    }
  }

  private static String formatUtf16(String s) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      if (i > 0) {
        sb.append(' ');
      }
      sb.append(HEX.toHexDigits(s.charAt(i)));
    }
    return sb.toString();
  }

  private static String quoteJava(String s) {
    StringBuilder sb = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '\\' -> sb.append("\\\\");
        case '"' -> sb.append("\\\"");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c >= 0x20 && c < 0x7F) {
            sb.append(c);
          } else {
            sb.append("\\u").append(HEX.toHexDigits(c));
          }
        }
      }
    }
    return sb.append('"').toString();
  }
}

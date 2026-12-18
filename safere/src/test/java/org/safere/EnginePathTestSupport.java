// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Shared forced-path controls, small-DFA hooks, and UTF-8 decoding helpers for internal tests. */
final class EnginePathTestSupport {
  private static final Field INNER_LITERAL_SEARCH_FIELD =
      declaredField(Pattern.class, "innerLiteralSearch");

  /** Engine options with every optional shortcut and accelerator disabled (canonical Pike NFA). */
  static final EnginePathOptions ALL_OFF =
      EnginePathOptions.builder()
          .literalFastPaths(false)
          .charClassMatchFastPaths(false)
          .charClassReplacementFastPath(false)
          .keywordAlternationFastPath(false)
          .startAcceleration(false)
          .shiftDfa(false)
          .onePass(false)
          .dfa(false)
          .reverseDfa(false)
          .startRegister(false)
          .bitState(false)
          .lazyCaptureExtraction(false)
          .fixedOffsetCaptures(false)
          .build();

  /** One labeled engine-path configuration used in forced-path differential matrices. */
  record Arm(String name, EnginePathOptions options, int smallDfaMaxStates) {
    /** Compiles {@code regex} with this arm's options and optional tight DFA state budget. */
    Pattern compile(String regex, int flags) {
      Pattern pattern = Pattern.compile(regex, flags, options);
      return smallDfaMaxStates > 0 ? withSmallDfaCacheBudget(pattern, smallDfaMaxStates) : pattern;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static final List<Arm> NON_ORACLE_ARMS = buildNonOracleArms();

  private EnginePathTestSupport() {}

  /** Returns the full set of non-oracle differential arms (default, single-off, forced, tight). */
  static List<Arm> nonOracleArms() {
    return NON_ORACLE_ARMS;
  }

  /** Returns options with every shortcut enabled except {@code path}. */
  static EnginePathOptions disableOnly(EnginePath path) {
    return without(EnginePathOptions.allEnabled(), path);
  }

  /** Returns a copy of {@code base} with {@code path} disabled. */
  static EnginePathOptions without(EnginePathOptions base, EnginePath path) {
    return new EnginePathOptions(
        path != EnginePath.LITERAL_FAST_PATHS && base.literalFastPaths(),
        path != EnginePath.CHAR_CLASS_MATCH_FAST_PATHS && base.charClassMatchFastPaths(),
        path != EnginePath.CHAR_CLASS_REPLACEMENT_FAST_PATH && base.charClassReplacementFastPath(),
        path != EnginePath.KEYWORD_ALTERNATION_FAST_PATH && base.keywordAlternationFastPath(),
        path != EnginePath.START_ACCELERATION && base.startAcceleration(),
        path != EnginePath.SHIFT_DFA && base.shiftDfa(),
        path != EnginePath.ONE_PASS && base.onePass(),
        path != EnginePath.DFA && base.dfa(),
        path != EnginePath.REVERSE_DFA && base.reverseDfa(),
        path != EnginePath.START_REGISTER && base.startRegister(),
        path != EnginePath.BIT_STATE && base.bitState(),
        path != EnginePath.LAZY_CAPTURE_EXTRACTION && base.lazyCaptureExtraction(),
        path != EnginePath.FIXED_OFFSET_CAPTURES && base.fixedOffsetCaptures());
  }

  /**
   * Replaces the current thread's cached DFAs on {@code pattern} with {@code maxStates} budgets.
   */
  static Pattern withSmallDfaCacheBudget(Pattern pattern, int maxStates) {
    EnginePathOptions options = pattern.enginePathOptions();
    if (!options.dfa() || !pattern.forwardDfaSupported()) {
      return pattern;
    }
    Pattern.ThreadCache cache = pattern.getOrCreateThreadCache();
    Prog flatDfaProg = pattern.flatDfaProg();
    Dfa.Setup forwardSetup = pattern.forwardDfaSetup();
    boolean accel = options.startAcceleration() && pattern.findPlan().dfaStartAcceleration();
    Utf8StartAccelerator utf8Accel = accel ? pattern.utf8StartAccelerator() : null;
    StringStartAccelerator stringAccel = accel ? pattern.stringStartAccelerator() : null;
    InnerLiteralSearch ils = innerLiteralSearch(pattern);
    cache.forwardExistenceDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, false, utf8Accel, stringAccel, ils, true);
    cache.forwardFirstMatchDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, false, utf8Accel, stringAccel, ils);
    cache.forwardLongestMatchDfa =
        new Dfa(flatDfaProg, maxStates, forwardSetup, true, utf8Accel, stringAccel);
    if (options.reverseDfa()) {
      Prog reverseProg = pattern.flatReverseDfaProg();
      if (reverseProg != null) {
        cache.reverseDfa = new Dfa(reverseProg, maxStates, pattern.reverseDfaSetup(), true);
      }
    }
    return pattern;
  }

  private static List<Arm> buildNonOracleArms() {
    List<Arm> arms = new ArrayList<>();
    arms.add(new Arm("allEnabled", EnginePathOptions.allEnabled(), 0));
    for (EnginePath path : EnginePath.values()) {
      arms.add(new Arm("no-" + path.name(), disableOnly(path), 0));
    }
    arms.add(
        new Arm(
            "dfaOnly",
            EnginePathOptions.builder()
                .literalFastPaths(false)
                .charClassMatchFastPaths(false)
                .charClassReplacementFastPath(false)
                .keywordAlternationFastPath(false)
                .shiftDfa(false)
                .onePass(false)
                .bitState(false)
                .build(),
            0));
    arms.add(
        new Arm(
            "bitStateOnly",
            EnginePathOptions.builder()
                .literalFastPaths(false)
                .charClassMatchFastPaths(false)
                .charClassReplacementFastPath(false)
                .keywordAlternationFastPath(false)
                .startAcceleration(false)
                .shiftDfa(false)
                .onePass(false)
                .dfa(false)
                .reverseDfa(false)
                .startRegister(false)
                .lazyCaptureExtraction(false)
                .fixedOffsetCaptures(false)
                .build(),
            0));
    arms.add(new Arm("smallDfa(3)", EnginePathOptions.allEnabled(), 3));
    return List.copyOf(arms);
  }

  private static InnerLiteralSearch innerLiteralSearch(Pattern pattern) {
    try {
      return (InnerLiteralSearch) INNER_LITERAL_SEARCH_FIELD.get(pattern);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  static Field declaredField(Class<?> owner, String name) {
    try {
      Field field = owner.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (NoSuchFieldException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /**
   * A UTF-8 byte slice decoded with SafeRE's own one-U+FFFD-per-ill-formed-byte policy, paired with
   * exact boundary offset maps between byte indices and UTF-16 code-unit indices.
   */
  static final class DecodedUtf8 {
    private final String text;
    private final int[] charByByte;
    private final int[] byteByChar;

    private DecodedUtf8(String text, int[] charByByte, int[] byteByChar) {
      this.text = text;
      this.charByByte = charByByte;
      this.byteByChar = byteByChar;
    }

    /** Decodes {@code backing[offset .. offset + length)} using {@link Utf8InputScanner}. */
    static DecodedUtf8 decode(byte[] backing, int offset, int length) {
      Utf8InputScanner scanner =
          ((ArrayUtf8Input) Utf8Input.trusted(backing, offset, length)).scanner();
      StringBuilder sb = new StringBuilder(length);
      int[] charByByte = new int[length + 1];
      Arrays.fill(charByByte, -1);
      int[] byteByChar = new int[length * 2 + 1];
      Arrays.fill(byteByChar, -1);

      int bytePos = 0;
      while (bytePos < length) {
        int charPos = sb.length();
        charByByte[bytePos] = charPos;
        byteByChar[charPos] = bytePos;
        long decoded = scanner.decodeForward(bytePos);
        sb.appendCodePoint(InputScanner.codePoint(decoded));
        bytePos = InputScanner.position(decoded);
      }
      int endChar = sb.length();
      charByByte[length] = endChar;
      byteByChar[endChar] = length;
      return new DecodedUtf8(sb.toString(), charByByte, Arrays.copyOf(byteByChar, endChar + 1));
    }

    String text() {
      return text;
    }

    int charOffset(int byteOffset) {
      return byteOffset < 0 ? -1 : charByByte[byteOffset];
    }

    int byteOffset(int charOffset) {
      return charOffset < 0 ? -1 : byteByChar[charOffset];
    }
  }
}

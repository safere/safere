// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Locale;

/**
 * The engine that the crosscheck facade compares SafeRE's default execution against.
 *
 * <p>The oracle is selected once per JVM with the {@value #PROPERTY} system property:
 *
 * <ul>
 *   <li>{@code jdk} (the default) compares against {@code java.util.regex}.
 *   <li>{@code safere-nfa} compares against SafeRE itself, using a separately compiled pattern with
 *       every engine shortcut disabled, so searches run on the NFA. This is a self-oracle for the
 *       DFA, one-pass, bit-state, prefilter and literal fast paths, with no {@code java.util.regex}
 *       divergence noise. Because the oracle pattern is compiled separately, its capture reads
 *       never mark captures as observed on the pattern under test.
 * </ul>
 */
enum Oracle {
  JDK("JDK"),
  SAFERE_NFA("SafeRE NFA");

  static final String PROPERTY = "org.safere.crosscheck.oracle";

  private static final Oracle SELECTED = parse(System.getProperty(PROPERTY, "jdk"));

  private final String label;

  Oracle(String label) {
    this.label = label;
  }

  /** Returns the oracle selected by {@value #PROPERTY}. */
  static Oracle selected() {
    return SELECTED;
  }

  /** Returns the label used for this oracle's results in divergence reports. */
  String label() {
    return label;
  }

  /** Compiles the oracle side of a pattern that both SafeRE and the JDK accepted. */
  OraclePattern compile(String regex, int flags, java.util.regex.Pattern jdkPattern) {
    return switch (this) {
      case JDK -> new OraclePattern.Jdk(jdkPattern);
      case SAFERE_NFA -> new OraclePattern.SafeReNfa(NfaOnlyCompiler.compile(regex, flags));
    };
  }

  /** Runs {@code Pattern.matches(regex, input)} on this oracle. */
  boolean matches(String regex, CharSequence input) {
    return switch (this) {
      case JDK -> java.util.regex.Pattern.matches(regex, input.toString());
      case SAFERE_NFA -> NfaOnlyCompiler.compile(regex, 0).matcher(input).matches();
    };
  }

  static Oracle parse(String value) {
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "jdk" -> JDK;
      case "safere-nfa" -> SAFERE_NFA;
      default ->
          throw new IllegalArgumentException(
              "unknown " + PROPERTY + " value \"" + value + "\"; expected jdk or safere-nfa");
    };
  }

  /**
   * Compiles SafeRE patterns with every engine shortcut disabled.
   *
   * <p>The engine path controls are package-private in {@code org.safere}, so the crosscheck module
   * reaches them reflectively instead of adding public API or production code to the library. This
   * needs {@code org.safere} on the class path (as in the crosscheck test runs), and is only
   * initialized when the NFA oracle is selected.
   */
  private static final class NfaOnlyCompiler {
    private static final Object NFA_ONLY;
    private static final Method COMPILE;

    static {
      try {
        Class<?> options = Class.forName("org.safere.EnginePathOptions");
        RecordComponent[] components = options.getRecordComponents();
        Class<?>[] types =
            Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
        Object[] disabled = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
          if (types[i] != boolean.class) {
            throw new IllegalStateException(
                "unexpected engine path option " + components[i] + "; update the NFA oracle");
          }
          disabled[i] = false;
        }
        Constructor<?> constructor = options.getDeclaredConstructor(types);
        constructor.setAccessible(true);
        NFA_ONLY = constructor.newInstance(disabled);
        COMPILE =
            org.safere.Pattern.class.getDeclaredMethod("compile", String.class, int.class, options);
        COMPILE.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    static org.safere.Pattern compile(String regex, int flags) {
      try {
        return (org.safere.Pattern) COMPILE.invoke(null, regex, flags, NFA_ONLY);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof RuntimeException runtimeException) {
          throw runtimeException;
        }
        throw new IllegalStateException(e.getCause());
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }

    private NfaOnlyCompiler() {}
  }
}

// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import java.util.Map;
import java.util.stream.Stream;

/** The oracle side of a crosscheck {@link Pattern}; see {@link Oracle}. */
sealed interface OraclePattern {

  OracleMatcher matcher(CharSequence input);

  Map<String, Integer> namedGroups();

  String[] split(CharSequence input, int limit);

  String[] splitWithDelimiters(CharSequence input, int limit);

  Stream<String> splitAsStream(CharSequence input);

  /** A {@code java.util.regex} oracle pattern. */
  record Jdk(java.util.regex.Pattern pattern) implements OraclePattern {
    @Override
    public OracleMatcher matcher(CharSequence input) {
      return new OracleMatcher.Jdk(pattern.matcher(input));
    }

    @Override
    public Map<String, Integer> namedGroups() {
      return pattern.namedGroups();
    }

    @Override
    public String[] split(CharSequence input, int limit) {
      return pattern.split(input, limit);
    }

    @Override
    public String[] splitWithDelimiters(CharSequence input, int limit) {
      return pattern.splitWithDelimiters(input, limit);
    }

    @Override
    public Stream<String> splitAsStream(CharSequence input) {
      return pattern.splitAsStream(input);
    }
  }

  /** A separately compiled SafeRE pattern with every engine shortcut disabled. */
  record SafeReNfa(org.safere.Pattern pattern) implements OraclePattern {
    @Override
    public OracleMatcher matcher(CharSequence input) {
      return new OracleMatcher.SafeRe(pattern.matcher(input));
    }

    @Override
    public Map<String, Integer> namedGroups() {
      return pattern.namedGroups();
    }

    @Override
    public String[] split(CharSequence input, int limit) {
      return pattern.split(input, limit);
    }

    @Override
    public String[] splitWithDelimiters(CharSequence input, int limit) {
      return pattern.splitWithDelimiters(input, limit);
    }

    @Override
    public Stream<String> splitAsStream(CharSequence input) {
      return pattern.splitAsStream(input);
    }
  }
}

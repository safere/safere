// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import org.safere.BenchmarkSyntax;

/** Maps Java inline flags to the corresponding benchmark dialect. */
final class DialectTranslation {
  private DialectTranslation() {}

  static String pattern(String profile, String source, String flagSet) {
    // PCRE2 uses (?U) for ungreedy mode.
    if (profile.equals("pcre2") && source.startsWith("(?U)")) {
      return "(*UCP)" + source.substring(4);
    }
    if (!profile.equals("dotnet") || !source.contains("(?iu)")) {
      return source;
    }
    StringBuilder result = new StringBuilder();
    int copied = 0;
    for (var span : BenchmarkSyntax.read(source, BenchmarkFlags.parse(flagSet))) {
      if (source.substring(span.start(), span.end()).equals("(?iu)")) {
        result.append(source, copied, span.start()).append("(?i)");
        copied = span.end();
      }
    }
    return result.append(source, copied, source.length()).toString();
  }
}

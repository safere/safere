// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import java.util.Set;
import java.util.regex.Pattern;
import org.safere.BenchmarkSyntax;

/** Mechanical translations for benchmark patterns and replacement templates. */
final class DialectTranslation {
  private static final Pattern NUMBER = Pattern.compile("\\$([0-9])(?![0-9])");
  private static final Pattern AMBIGUOUS_REFERENCE = Pattern.compile("\\$[0-9][a-zA-Z_]");
  private static final Pattern GO_REFERENCE = Pattern.compile("\\$[0-9][\\p{L}\\p{Nd}_]");

  private DialectTranslation() {}

  static String replacement(String profile, String source) {
    String reference;
    switch (profile) {
      case "re2-cpp" -> reference = "\\\\$1";
      case "rust-regex", "go-regexp" -> {
        // Braces are needed only when the following text extends the group name.
        Pattern ambiguous = profile.equals("go-regexp") ? GO_REFERENCE : AMBIGUOUS_REFERENCE;
        if (!ambiguous.matcher(source).find()) {
          return source;
        }
        reference = "\\${$1}";
      }
      default -> {
        return source;
      }
    }
    if (source.contains("\\") || NUMBER.matcher(source).replaceAll("").contains("$")) {
      throw new IllegalArgumentException("Expected single-digit replacement references: " + source);
    }
    return NUMBER.matcher(source).replaceAll(reference);
  }

  static String pattern(String profile, String source) {
    return pattern(profile, source, "0");
  }

  static String pattern(String profile, String source, String flagSet) {
    if (profile.equals("java")) {
      return source;
    }
    if (profile.equals("re2-cpp") || profile.equals("go-regexp")) {
      profile = "re2";
    }
    int flags = BenchmarkFlags.parse(flagSet);
    StringBuilder result = new StringBuilder();
    // PCRE2 uses U for ungreedy mode. Rust and .NET already use Unicode classes.
    if (source.startsWith("(?U)") && Set.of("pcre2", "dotnet", "rust-regex").contains(profile)) {
      if (profile.equals("pcre2")) {
        result.append("(*UCP)");
      }
      source = source.substring(4);
    }
    int copied = 0;
    for (var span : BenchmarkSyntax.read(source, flags)) {
      int start = span.start();
      int end = span.end();
      String token = source.substring(start, end);
      String value;
      if (profile.equals("dotnet")
          && span.inClass()
          && Character.isSupplementaryCodePoint(span.literalRune())) {
        throw new IllegalArgumentException(
            "Supplementary class member requires a rewrite: " + token);
      } else if (token.startsWith("\\u")
          && span.literalRune() >= 0
          && Set.of("re2", "rust-regex", "pcre2", "hyperscan").contains(profile)) {
        // The lexer combines a pair of escaped surrogates into one code point.
        value = String.format(java.util.Locale.ROOT, "\\x{%04X}", span.literalRune());
      } else if (token.startsWith("(?")) {
        value = group(profile, token);
      } else if ((profile.equals("pcre2") || profile.equals("hyperscan"))
          && !span.inClass()
          && token.equals("\\b")
          && source.startsWith("?", end)) {
        value = "(?:\\b)";
      } else {
        value = escape(profile, token);
      }
      result.append(source, copied, start).append(value);
      copied = end;
    }
    return result.append(source, copied, source.length()).toString();
  }

  private static String group(String profile, String token) {
    if (token.startsWith("(?<") && Set.of("re2", "rust-regex").contains(profile)) {
      return "(?P<" + token.substring(3);
    }
    if (token.equals("(?iu)") && Set.of("re2", "pcre2", "hyperscan", "dotnet").contains(profile)) {
      return "(?i)";
    }
    if (token.equals("(?dm)")
        && Set.of("re2", "pcre2", "hyperscan", "rust-regex", "dotnet").contains(profile)) {
      return "(?m)";
    }
    return token;
  }

  private static String escape(String profile, String token) {
    boolean rust = profile.equals("rust-regex");
    boolean dotnet = profile.equals("dotnet");
    boolean re2 = profile.equals("re2");
    boolean pcre = profile.equals("pcre2") || profile.equals("hyperscan");
    if (dotnet && token.startsWith("\\p{block=")) {
      // Block names are dialect-specific. Only map blocks with matching code point ranges.
      return switch (token) {
        case "\\p{block=BasicLatin}" -> "\\p{IsBasicLatin}";
        case "\\p{block=CJK_Unified_Ideographs}" -> "\\p{IsCJKUnifiedIdeographs}";
        default -> token;
      };
    }
    if (token.startsWith("\\p{script=")) {
      if (re2 || profile.equals("hyperscan")) {
        return token.replace("script=", "");
      }
      if (pcre) {
        return token.replace("script=", "sc=");
      }
    }
    if (token.equals("\\p{javaLetter}") && (re2 || pcre || rust || dotnet)) {
      return "\\p{L}";
    }
    if ((pcre || rust) && token.startsWith("\\p{Is")) {
      return token.replace("\\p{Is", "\\p{");
    }
    if (dotnet && token.startsWith("\\x{")) {
      String digits = token.substring(3, token.length() - 1).replaceFirst("^0+", "");
      if (digits.length() > 4) {
        throw new IllegalArgumentException("Supplementary escape requires a rewrite: " + token);
      }
      return "\\u" + "0".repeat(4 - digits.length()) + digits;
    }
    if ((rust || dotnet) && token.startsWith("\\Q")) {
      if (!token.matches("\\\\Q[a-zA-Z0-9]+\\\\E")) {
        throw new IllegalArgumentException("Expected a quoted alphanumeric literal: " + token);
      }
      return token.substring(2, token.length() - 2);
    }
    return token;
  }
}

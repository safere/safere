// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayList;
import java.util.List;

/** Source spans for benchmark translation. Kept on the benchmark classpath for lexer access. */
public final class BenchmarkSyntax {
  private BenchmarkSyntax() {}

  /** An editable range in the original Java pattern, with an exclusive end. */
  public record Span(int start, int end, boolean inClass, int literalRune) {
    private Span(int start, int end, boolean inClass) {
      this(start, end, inClass, -1);
    }
  }

  /**
   * Reads only constructs with dialect rules. Inline U and x change how the rest of the pattern is
   * interpreted, so the materializer leaves the entire pattern alone in that case.
   */
  public static List<Span> read(String source, int flags) {
    RegexLexer lexer = new RegexLexer(source, Pattern.toParseFlags(flags));
    List<Span> spans = new ArrayList<>();
    int depth = 0;
    int previousEnd = 0;
    while (true) {
      boolean inClass = depth != 0;
      RegexLexer.Token token = inClass ? lexer.takeClass() : lexer.next();
      int start = token.start;
      int end = token.end;
      // Quoting is transparent to the lexer. Empty quotes leave a gap between source spans.
      while (previousEnd < start && source.startsWith("\\Q\\E", previousEnd)) {
        spans.add(new Span(previousEnd, previousEnd + 4, inClass));
        previousEnd += 4;
      }
      if (token.kind == RegexLexer.Kind.END) {
        return List.copyOf(spans);
      }
      if (start < previousEnd) {
        continue;
      }
      previousEnd = end;
      if (source.startsWith("\\Q", start)) {
        int close = source.indexOf("\\E", start + 2);
        previousEnd = close < 0 ? source.length() : close + 2;
        spans.add(new Span(start, previousEnd, inClass));
        continue;
      }
      switch (token.kind) {
        case CLASS_OPEN -> {
          spans.add(new Span(start, end, inClass));
          depth++;
          // As in Parser.parseCharClass, a leading ] after [ or [^ is a class member.
          if (lexer.peekClass().kind == RegexLexer.Kind.CARET) {
            lexer.takeClass();
          }
          if (lexer.peekClass().kind == RegexLexer.Kind.CLASS_CLOSE) {
            lexer.takeClass();
          }
        }
        case CLASS_CLOSE -> depth--;
        case FLAGS, SCOPED_FLAGS -> {
          String header = source.substring(start, end);
          if (header.contains("U") || header.contains("x")) {
            return List.of();
          }
          spans.add(new Span(start, end, false));
        }
        case OPEN -> {
          if (token.text != null) {
            spans.add(new Span(start, end, false));
          }
        }
        case LITERAL, PREDEFINED, PROPERTY, BOUNDARY -> {
          if (source.charAt(start) == '\\'
              || (inClass
                  && token.kind == RegexLexer.Kind.LITERAL
                  && Character.isSupplementaryCodePoint(token.rune))) {
            spans.add(
                new Span(
                    start, end, inClass, token.kind == RegexLexer.Kind.LITERAL ? token.rune : -1));
          }
        }
        default -> {}
      }
    }
  }
}

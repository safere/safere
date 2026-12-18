// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class BenchmarkSyntaxTest {
  @Test
  void classEditsAgreeWithParserMembership() {
    // The last digit escape is outside the class. The first is always a member.
    for (String prefix : List.of("[", "[]", "[^]", "[\\]", "[\\c]", "[[a]", "[a&&[b]")) {
      String source = prefix + "\\d]\\d";
      StringBuilder edited = new StringBuilder();
      int from = 0;
      for (var span : BenchmarkSyntax.read(source, 0)) {
        if (source.substring(span.start(), span.end()).equals("\\d")) {
          edited.append(source, from, span.start()).append(span.inClass() ? "0-9" : "[0-9]");
          from = span.end();
        }
      }
      edited.append(source, from, source.length());
      assertThat(edited.toString()).isEqualTo(prefix + "0-9][0-9]");
      assertThat(Parser.parse(source, Pattern.toParseFlags(0)).toString())
          .isEqualTo(Parser.parse(edited.toString(), Pattern.toParseFlags(0)).toString());
    }
  }
}

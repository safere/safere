// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Public API parity tests against {@code java.util.regex} for multi-literal alternations,
 * case-insensitive and Unicode case-folded literals, non-ASCII literals, and leading expansions
 * with multi-literal tails.
 */
class MultiLiteralParityTest {

  @Test
  void multiLiteralAndLeadingExpansionParityAcrossScriptsFlagsAndRegions() {
    List<String> patterns =
        List.of(
            "alpha|bravo|charlie|delta|echo|foxtrot|golf",
            "(?i)alpha|bravo|charlie|delta|echo|foxtrot|golf",
            "(?i)silva|kelvin|irene|martin|oscar|victor|walter",
            "(?iu)silva|kelvin|irene|martin|oscar|victor|walter",
            "(?i)\\b(error|warning|timeout|failed)\\b",
            "(?iu)\\b(silva|kelvin|irene)\\b",
            "(?:alpha|bravo|charlie|delta|echo)\\d",
            "[0-9]+(?:kg|lb|oz)",
            "[0-9]+(?:%|@)",
            "[a-z]+(?:QX|ZX)",
            "Москва|Казань|Самара|Тверь",
            "(?iu)Москва|Казань|Самара|Тверь",
            "(?iu)[0-9]+(?:москва|казань)",
            "北京|上海|广州|深圳|杭州",
            "图书馆|博物馆|天文台|植物园|音乐厅",
            "Москва|Казань|Самара|Тверь|Αθήνα|Πάτρα|Λάρισα|Βόλος",
            "ab|abc|abcd",
            "abcd|abc|ab",
            "😀🎉|🎉😀|hello|мир|世界",
            "(?i)foo|(?-i)BAR");

    String corpus =
        "The quick brown fox jumps over the lazy dog. "
            + "ERROR warning_x timeout failed! alpha1 bravo2 charlieX 42kg 15lb 99% 10@ fooQX. "
            + "SILVA \u017Filva \u212Aelvin \u0130rene \u0131rene Walter. "
            + "Утром шёл дождь, 12Москва, мОсКвА, 34м\u1C82сква, Казань, т\u1C80ерь, Αθήνα, Πάτρα. "
            + "春风吹过山谷，北京上海图书馆天文台世界。 "
            + "abcd abc ab 😀🎉 hello мир foo bar BAR. ";
    String text = corpus.repeat(8);

    for (String regex : patterns) {
      Pattern safe = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

      compareFinds(safe.matcher(text), jdk.matcher(text), regex);
      assertThat(safe.matcher(text).replaceAll("[$0]"))
          .as("replaceAll %s", regex)
          .isEqualTo(jdk.matcher(text).replaceAll("[$0]"));

      int regStart = text.length() / 5;
      int regEnd = text.length() * 4 / 5;
      compareFinds(
          safe.matcher(text).region(regStart, regEnd),
          jdk.matcher(text).region(regStart, regEnd),
          regex + " region");
    }
  }

  @Test
  void unicodeFoldSingleLiteralsMatchJdkOnTruncatedAndWidthShiftedInputs() {
    List<String> patterns =
        List.of(
            "(?iu)abck",
            "(?iu)abci",
            "(?iu)errors",
            "(?iu)books",
            "(?iu)silva",
            "(?iu)kelvin",
            "(?iu)marker",
            "(?iu)irene",
            "(?iu)bismarck");
    List<String> inputs =
        List.of(
            "zzabc",
            "an error",
            "an error: x",
            "the book",
            "the book is",
            "mar",
            "error \u017F errors error\u017F abc\u212A abc\u0130 abc\u0131 \u017Filva"
                + " \u212Aelvin mar\u212Aer \u0130rene \u0131rene b\u0131smarc\u212A");
    for (String regex : patterns) {
      Pattern safe = Pattern.compile(regex);
      java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
      for (String text : inputs) {
        compareFinds(safe.matcher(text), jdk.matcher(text), regex + " / " + text);
      }
    }
  }

  private static void compareFinds(Matcher actual, java.util.regex.Matcher expected, String label) {
    while (true) {
      boolean a = actual.find();
      boolean e = expected.find();
      assertThat(a).as(label).isEqualTo(e);
      if (!a) {
        break;
      }
      assertThat(actual.start()).as(label).isEqualTo(expected.start());
      assertThat(actual.end()).as(label).isEqualTo(expected.end());
      assertThat(actual.group()).as(label).isEqualTo(expected.group());
    }
  }
}

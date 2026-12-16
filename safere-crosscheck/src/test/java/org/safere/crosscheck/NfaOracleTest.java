// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.regex.MatchResult;
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@EnabledIfSystemProperty(named = Oracle.PROPERTY, matches = "(?i)safere-nfa")
class NfaOracleTest {
  @Test
  void usesSafeReSyntaxAndNamedGroupsWithoutJdk() {
    Pattern pattern = Pattern.compile("(?x)(?<letter>[a- ])");
    Matcher matcher = Pattern.compile("x").matcher("a").usePattern(pattern);
    assertThat(matcher.matches()).isTrue();
    assertThat(matcher.group("letter")).isEqualTo("a");
    assertThat(pattern.namedGroups()).containsEntry("letter", 1);
    assertThatThrownBy(() -> Pattern.compile("(a)\\1")).isInstanceOf(PatternSyntaxException.class);
  }

  @Test
  void comparesInnerCapturesWhenTakingSnapshot() {
    Matcher matcher = Pattern.compile("(?<letter>a)(b)?").matcher("a");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.getTrace().getEntries())
        .noneMatch(entry -> entry.args().equals("1") || entry.args().equals("2"));

    MatchResult snapshot = matcher.toMatchResult();
    assertThat(snapshot.group("letter")).isEqualTo("a");
    assertThat(snapshot.group(2)).isNull();
    assertThat(matcher.getTrace().getEntries())
        .anyMatch(entry -> entry.method().equals("toMatchResult.group") && entry.args().equals("1"))
        .anyMatch(
            entry -> entry.method().equals("toMatchResult.group") && entry.args().equals("2"));

    assertThat(matcher.find()).isFalse();
    assertThat(matcher.toMatchResult().hasMatch()).isFalse();
    assertThat(snapshot.group("letter")).isEqualTo("a");
  }
}

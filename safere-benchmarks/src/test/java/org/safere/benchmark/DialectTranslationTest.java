// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.List;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class DialectTranslationTest {
  private static final List<String> PROFILES =
      List.of("java", "re2", "re2-cpp", "go-regexp", "pcre2", "hyperscan", "rust-regex", "dotnet");

  // Check every profile for each rule, including the profiles that must keep the Java spelling.
  private static Stream<Arguments> patternCases() {
    return Stream.of(
            rule(
                "\\uD83D\\uDE00",
                "\\x{1F600}",
                "re2",
                "re2-cpp",
                "go-regexp",
                "pcre2",
                "hyperscan",
                "rust-regex"),
            rule("(?<name>a)", "(?P<name>a)", "re2", "re2-cpp", "go-regexp"),
            rule(
                "^(?iu)k", "^(?i)k", "dotnet", "re2", "re2-cpp", "go-regexp", "pcre2", "hyperscan"),
            rule(
                "(?dm)^a$",
                "(?m)^a$",
                "re2",
                "re2-cpp",
                "go-regexp",
                "pcre2",
                "hyperscan",
                "rust-regex",
                "dotnet"),
            rule(
                "\\p{javaLetter}",
                "\\p{L}",
                "re2",
                "re2-cpp",
                "go-regexp",
                "pcre2",
                "hyperscan",
                "rust-regex",
                "dotnet"),
            rule(
                "[\\p{IsAlphabetic}]\\p{IsEmoji}",
                "[\\p{Alphabetic}]\\p{Emoji}",
                "pcre2",
                "hyperscan",
                "rust-regex"),
            rule(
                "[\\u00af-\\u00ff]",
                "[\\x{00AF}-\\x{00FF}]",
                "re2",
                "re2-cpp",
                "go-regexp",
                "pcre2",
                "hyperscan",
                "rust-regex"),
            rule("\\p{block=BasicLatin}+", "\\p{IsBasicLatin}+", "dotnet"),
            rule("[\\p{block=CJK_Unified_Ideographs}]", "[\\p{IsCJKUnifiedIdeographs}]", "dotnet"),
            rule("\\x{0}\\x{Af}\\x{abc}\\x{FFFF}", "\\u0000\\u00Af\\u0abc\\uFFFF", "dotnet"),
            rule("\\QApple\\E|\\QB2\\E", "Apple|B2", "rust-regex", "dotnet"),
            rule("\\D[\\D]", "\\D[\\D]"),
            rule("[]\\d]", "[]\\d]"),
            rule("[^]\\d]", "[^]\\d]"),
            rule("\\d+[a\\d]", "\\d+[a\\d]"),
            rule("\\w+[^\\w]", "\\w+[^\\w]"),
            rule("\\S[\\S]", "\\S[\\S]"),
            rule("[^\\s&]", "[^\\s&]"),
            rule("(?i:ab)(?:cd)(?s).", "(?i:ab)(?:cd)(?s)."),
            rule("\\p{Lu}\\P{L}\\x41\\n\\t", "\\p{Lu}\\P{L}\\x41\\n\\t"),
            rule("[\\s\\S]+", "[\\s\\S]+"),
            rule("\\\\d\\[\\\\w\\]\\\\b\\$1", "\\\\d\\[\\\\w\\]\\\\b\\$1"),
            rule("😀$0", "😀$0"),
            rule("", ""))
        .flatMap(stream -> stream);
  }

  private static Stream<Arguments> rule(String source, String translated, String... targets) {
    List<String> translatedProfiles = List.of(targets);
    return PROFILES.stream()
        .map(profile ->
            arguments(profile, source, translatedProfiles.contains(profile) ? translated : source));
  }

  @Test
  void leadingUnicodeModeSelectsNativeUnicodeClasses() {
    String source = "(?U)\\w+\\b";
    assertThat(DialectTranslation.pattern("pcre2", source)).isEqualTo("(*UCP)\\w+\\b");
    for (String engine : List.of("dotnet", "rust-regex")) {
      assertThat(DialectTranslation.pattern(engine, source)).isEqualTo("\\w+\\b");
    }
    assertThat(DialectTranslation.pattern("pcre2", "\\Q(?U)\\E")).isEqualTo("\\Q(?U)\\E");
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("patternCases")
  void appliesOnlyTheRulesForTheSelectedProfile(String profile, String source, String expected) {
    assertThat(DialectTranslation.pattern(profile, source)).isEqualTo(expected);
  }

  @ParameterizedTest
  @MethodSource
  void distinguishesScriptNamesWhitespaceAndBoundaries(
      String profile, String script, String space, String boundaries) {
    assertThat(DialectTranslation.pattern(profile, "\\p{script=Latin}+\\s*\\b?x\\b"))
        .isEqualTo(script + "+" + space + "*" + boundaries);
  }

  private static Stream<Arguments> distinguishesScriptNamesWhitespaceAndBoundaries() {
    return Stream.of(
        arguments("java", "\\p{script=Latin}", "\\s", "\\b?x\\b"),
        arguments("re2", "\\p{Latin}", "\\s", "\\b?x\\b"),
        arguments("re2-cpp", "\\p{Latin}", "\\s", "\\b?x\\b"),
        arguments("go-regexp", "\\p{Latin}", "\\s", "\\b?x\\b"),
        arguments("pcre2", "\\p{sc=Latin}", "\\s", "(?:\\b)?x\\b"),
        arguments("hyperscan", "\\p{Latin}", "\\s", "(?:\\b)?x\\b"),
        arguments("rust-regex", "\\p{script=Latin}", "\\s", "\\b?x\\b"),
        arguments("dotnet", "\\p{script=Latin}", "\\s", "\\b?x\\b"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"UNICODE_CHARACTER_CLASS", "CASE_INSENSITIVE_UNICODE_CHARACTER_CLASS"})
  void unicodeClassFlagsPreserveShorthand(String flags) {
    String classes = "\\B\\D[\\D]\\w\\W\\d\\s\\S\\b[\\W][\\S][\\s\\d\\w][a[\\W]]\\n";
    for (String profile : PROFILES) {
      assertThat(DialectTranslation.pattern(profile, classes, flags))
          .as(profile)
          .isEqualTo(classes);
    }
    assertThat(DialectTranslation.pattern("rust-regex", "(?<a>\\d+)", flags))
        .isEqualTo("(?<a>\\d+)");
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "CASE_INSENSITIVE", "CASE_INSENSITIVE_UNICODE_CASE"})
  void caseFoldingPreservesNativeClasses(String flags) {
    assertThat(DialectTranslation.pattern("rust-regex", "\\\\d[\\d_]+\\b\\d", flags))
        .isEqualTo("\\\\d[\\d_]+\\b\\d");
    assertThat(DialectTranslation.pattern("dotnet", "[\\s\\S]+\\d", flags))
        .isEqualTo("[\\s\\S]+\\d");
  }

  @Test
  void tracksNestedClassesAndEscapedDelimiters() {
    assertThat(DialectTranslation.pattern("rust-regex", "[a[\\d]\\]\\s]\\s"))
        .isEqualTo("[a[\\d]\\]\\s]\\s");
    assertThat(DialectTranslation.pattern("pcre2", "[\\x08?]\\b?\\\\b?"))
        .isEqualTo("[\\x08?](?:\\b)?\\\\b?");
    assertThat(DialectTranslation.pattern("rust-regex", "[(?x)]\\d")).isEqualTo("[(?x)]\\d");
    assertThat(DialectTranslation.pattern("re2", "[(?iu)](?iu)")).isEqualTo("[(?iu)](?i)");
  }

  @Test
  void quotedTextShieldsFlagsEscapesAndDelimiters() {
    String quoted = "\\Q(?iu)[\\s]\n(?x)$1\\E";
    assertThat(DialectTranslation.pattern("re2", quoted + "(?iu)")).isEqualTo(quoted + "(?i)");
    assertThat(DialectTranslation.pattern("re2", "(?iu)\\Q(?iu)\\d")).isEqualTo("(?i)\\Q(?iu)\\d");
  }

  @ParameterizedTest
  @ValueSource(strings = {"(?x)", "(?iU:", "(?-x:"})
  void inlineClassAndCommentFlagsPreserveTheWholePattern(String flags) {
    String source = "\\d" + flags + "\\w" + (flags.endsWith(":") ? ")" : "");
    for (String profile : PROFILES) {
      assertThat(DialectTranslation.pattern(profile, source)).as(profile).isEqualTo(source);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"rust-regex", "dotnet"})
  void rejectsUnsupportedQuotes(String profile) {
    for (String source : List.of("\\Q.\\E", "\\Qabc", "\\Q\\E", "\\Qtwo words\\E")) {
      assertThatThrownBy(() -> DialectTranslation.pattern(profile, source))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("quoted alphanumeric");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\x{10000}", "[\\x{80}-\\x{10FFFF}]"})
  void dotnetRejectsSupplementaryEscapes(String source) {
    assertThatThrownBy(() -> DialectTranslation.pattern("dotnet", source))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Supplementary");
    assertThat(DialectTranslation.pattern("rust-regex", source)).isEqualTo(source);
  }

  @Test
  void inlineFlagsPreventPartialTranslationEvenAfterUnsupportedTokens() {
    String source = "\\Q.\\E(?x: a b)";
    assertThat(DialectTranslation.pattern("rust-regex", source)).isEqualTo(source);
  }

  @Test
  void dotnetTranslatesOnlyKnownBlockNamesInPropertyEscapes() {
    String source = "\\\\p\\{block=BasicLatin\\}\\p{block=Unknown_Block}\\p{block=BasicLatin}\\d";
    assertThat(DialectTranslation.pattern("dotnet", source))
        .isEqualTo("\\\\p\\{block=BasicLatin\\}\\p{block=Unknown_Block}\\p{IsBasicLatin}\\d");
  }

  @Test
  void dotnetDeterminesEscapeWidthFromTheCodePoint() {
    String source = "\\x{00041}\\x{00000}";
    assertThat(java.util.regex.Pattern.matches(source, "A\0")).isTrue();
    assertThat(DialectTranslation.pattern("dotnet", source)).isEqualTo("\\u0041\\u0000");
  }

  @Test
  void cppRewritesEveryNumberedReferenceIncludingGroupZero() {
    assertThat(DialectTranslation.replacement("re2-cpp", "[$0]$1$9:$1"))
        .isEqualTo("[\\0]\\1\\9:\\1");
    for (String source : List.of("$10", "$", "$$1", "${name}", "\\$1")) {
      assertThatThrownBy(() -> DialectTranslation.replacement("re2-cpp", source))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("single-digit");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"go-regexp", "rust-regex"})
  void bracesNumberedReferencesOnlyWhenTextCouldExtendTheName(String profile) {
    for (String suffix : List.of("ay", "B", "_suffix")) {
      assertThat(DialectTranslation.replacement(profile, "$2$1" + suffix))
          .isEqualTo("${2}${1}" + suffix);
    }
    for (String template : List.of("$1", "$0-$2", "${name}", "[$1://$2]")) {
      assertThat(DialectTranslation.replacement(profile, template)).isEqualTo(template);
    }
    for (String template : List.of("$10", "$01", "$123", "$1a$12", "before$10-after")) {
      assertThatThrownBy(() -> DialectTranslation.replacement(profile, template))
          .as("%s %s", profile, template)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("single-digit");
    }
  }

  @Test
  void goReferencesEndBeforeUnicodeLettersAndDigits() {
    for (String suffix : List.of("é", "界", "١", "𐐀")) {
      assertThat(DialectTranslation.replacement("go-regexp", "$1" + suffix))
          .isEqualTo("${1}" + suffix);
      assertThat(DialectTranslation.replacement("rust-regex", "$1" + suffix))
          .isEqualTo("$1" + suffix);
    }
  }

  @Test
  void dotnetRejectsSurrogatePairsAsClassMembers() {
    for (String source :
        List.of("[\\uD83D\\uDE00]", "[a-\\uD83D\\uDE00]", "[😀]", "[^😀]", "[😀-😇]")) {
      assertThatThrownBy(() -> DialectTranslation.pattern("dotnet", source))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Supplementary");
    }
  }

  @Test
  void unrecognizedProfilesKeepCanonicalSyntax() {
    String source = "(?dm)\\p{javaLetter}\\u00AF\\d";
    assertThat(DialectTranslation.pattern("other", source)).isEqualTo(source);
    assertThat(DialectTranslation.replacement("other", "$1value")).isEqualTo("$1value");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?<name>a)(?<=a)(?<!b)",
        "[\\b?]\\b?\\\\b?",
        "\\\\p{block=BasicLatin}\\d",
        "\\u123"
      })
  void rejectsLexicalErrorsInsteadOfPartiallyTranslating(String source) {
    assertThatThrownBy(() -> DialectTranslation.pattern("re2", source))
        .isInstanceOf(PatternSyntaxException.class);
    assertThat(DialectTranslation.pattern("java", source)).isEqualTo(source);
  }

  @Test
  void controlEscapesDoNotChangeClassContext() {
    assertThat(DialectTranslation.pattern("dotnet", "\\c[\\d")).isEqualTo("\\c[\\d");
    assertThat(DialectTranslation.pattern("dotnet", "[\\c]\\d]")).isEqualTo("[\\c]\\d]");
  }

  @Test
  void translatesAQuotedLiteralOnceAndPreservesAdjacentEscapes() {
    assertThat(DialectTranslation.pattern("rust-regex", "\\Q2A\\E\\QB\\E\\d")).isEqualTo("2AB\\d");
    assertThat(DialectTranslation.pattern("re2", "\\Q[\\s\\E\\s")).isEqualTo("\\Q[\\s\\E\\s");
  }

  @Test
  void otherReplacementProfilesPreserveJavaTemplates() {
    for (String profile : List.of("java", "re2", "dotnet", "pcre2", "hyperscan")) {
      assertThat(DialectTranslation.replacement(profile, "$2$1ay")).as(profile).isEqualTo("$2$1ay");
    }
    for (String profile : PROFILES) {
      assertThat(DialectTranslation.replacement(profile, "literal"))
          .as(profile)
          .isEqualTo("literal");
    }
  }
}

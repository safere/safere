// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PatternProfilesTest {
  @Test
  void investigationDataUsesSupportedDialectSyntax() throws Exception {
    Path root =
        Files.isDirectory(Path.of("investigations"))
            ? Path.of("investigations")
            : Path.of("safere-benchmarks", "investigations");
    try (var directories = Files.list(root)) {
      for (Path directory : directories.toList()) {
        Path data = directory.resolve("benchmark-data.json");
        if (Files.isRegularFile(data)) {
          PatternProfiles.normalizeInline(
              JsonParser.parseString(Files.readString(data)).getAsJsonObject());
        }
      }
    }
  }

  @Test
  void selectsExplicitAlternateAndFallsBackToJava() {
    PatternProfiles profiles =
        PatternProfiles.parse(
            JsonParser.parseString(
                """
                {
                  "alternate-engine": [{
                    "java": "\\\\Qfoo.bar\\\\E",
                    "alternate": "foo\\\\.bar",
                    "reason": "Alternate engine does not support Java quoted literals"
                  }]
                }
                """));

    assertThat(profiles.select("alternate-engine", "\\Qfoo.bar\\E")).isEqualTo("foo\\.bar");
    assertThat(profiles.select("alternate-engine", "unchanged")).isEqualTo("unchanged");
    assertThat(profiles.select("go-regexp", "\\Qfoo.bar\\E")).isEqualTo("\\Qfoo.bar\\E");
  }

  @Test
  void profileFallbackUsesSpecificOverridesAndInheritedAlternates() {
    PatternProfiles profiles =
        PatternProfiles.parse(
                JsonParser.parseString(
                    """
                    {
                      "re2": [
                        {"java": "shared", "alternate": "shared RE2", "reason": "shared"},
                        {"java": "specific", "alternate": "generic RE2", "reason": "generic"}
                      ],
                      "re2-cpp": [{"java": "specific", "alternate": "specific C++", "reason": "specific"}]
                    }
                    """))
            .withFallback("re2-cpp", "re2");

    assertThat(profiles.select("re2-cpp", "shared")).isEqualTo("shared RE2");
    assertThat(profiles.select("re2-cpp", "specific")).isEqualTo("specific C++");
    assertThat(profiles.select("re2-cpp", "unchanged")).isEqualTo("unchanged");
  }

  @Test
  void missingFallbackProfileKeepsSpecificOverridesAndJavaValues() {
    PatternProfiles profiles =
        PatternProfiles.parse(
                JsonParser.parseString(
                    """
                    {
                      "re2-cpp": [{"java": "specific", "alternate": "specific C++", "reason": "specific"}]
                    }
                    """))
            .withFallback("re2-cpp", "re2");

    assertThat(profiles.select("re2-cpp", "specific")).isEqualTo("specific C++");
    assertThat(profiles.select("re2-cpp", "unchanged")).isEqualTo("unchanged");
  }

  @Test
  void rejectsMalformedAndDuplicateAlternates() {
    assertThatThrownBy(() ->
            PatternProfiles.parse(
                JsonParser.parseString(
                    """
                    {"Rust": []}
                    """)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid benchmark pattern profile ID: Rust");

    assertThatThrownBy(() ->
            PatternProfiles.parse(
                JsonParser.parseString(
                    """
                    {
                      "alternate-engine": [
                        {"java": "x", "alternate": "y", "reason": "first"},
                        {"java": "x", "alternate": "z", "reason": "second"}
                      ]
                    }
                    """)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Pattern profile alternate-engine repeats Java pattern: x");
  }

  @Test
  void rejectsTopLevelAndConflictingInlineAlternates() {
    assertThatThrownBy(() ->
            PatternProfiles.normalizeInline(
                JsonParser.parseString(
                        """
                        {"patternProfiles": {}}
                        """)
                    .getAsJsonObject()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("benchmark-data.json must define syntax alternates next to their Java values");

    assertThatThrownBy(() ->
            PatternProfiles.normalizeInline(
                JsonParser.parseString(
                        """
                        {
                          "first": {
                            "pattern": {
                              "java": "x",
                              "alternates": {
                                "re2": {"unsupported": true, "reason": "first"}
                              }
                            }
                          },
                          "second": {
                            "pattern": {
                              "java": "x",
                              "alternates": {
                                "re2": {"unsupported": true, "reason": "second"}
                              }
                            }
                          }
                        }
                        """)
                    .getAsJsonObject()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Conflicting re2 alternates for Java pattern: x");
  }

  @Test
  void rejectsInlineCopiesAndInvalidActions() {
    for (String action :
        List.of(
            "\"pattern\": \"other\"",
            "\"replacement\": \"other\"",
            "\"translate\": false",
            "\"translate\": true, \"unsupported\": true",
            "\"translate\": true")) {
      JsonObject data =
          JsonParser.parseString(
                  """
                  {"pattern":{"java":"unchanged","alternates":{"re2":{%s,"reason":"test"}}}}
                  """
                      .formatted(action))
              .getAsJsonObject();
      assertThatThrownBy(() -> PatternProfiles.normalizeInline(data))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void separatesPatternAndReplacementRulesForTheSameJavaValue() {
    JsonObject normalized =
        PatternProfiles.normalizeInline(
            JsonParser.parseString(
                    """
                    {
                      "pattern":{"java":"$1","alternates":{"re2-cpp":{"unsupported":true,"reason":"pattern"}}},
                      "replacement":"$1"
                    }
                    """)
                .getAsJsonObject());
    PatternProfiles patterns = PatternProfiles.parse(normalized.get("patternProfiles"));
    PatternProfiles replacements =
        PatternProfiles.parseReplacements(normalized.get("replacementProfiles"));
    assertThat(patterns.resolve("re2-cpp", "$1").unsupportedReason()).isEqualTo("pattern");
    assertThat(replacements.select("re2-cpp", "$1")).isEqualTo("\\1");
  }

  @Test
  void rejectsProfilesThatNoAuthoritativeWorkloadReferences() {
    PatternProfiles profiles =
        PatternProfiles.parse(
            JsonParser.parseString(
                """
                {
                  "re2": [{
                    "java": "legacy-only",
                    "alternate": "alternate",
                    "reason": "Only a deleted legacy section used this value"
                  }]
                }
                """));

    assertThatThrownBy(() -> profiles.validateReferences(Set.of("used"), "pattern"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Unreferenced pattern profile value for re2: legacy-only");
  }

  @Test
  void checkedInProfilesPreserveExclusionsAndTranslateCanonicalValues() throws Exception {
    Path benchmarkData =
        Files.exists(Path.of("benchmark-data.json"))
            ? Path.of("benchmark-data.json")
            : Path.of("safere-benchmarks", "benchmark-data.json");
    JsonObject root = JsonParser.parseString(Files.readString(benchmarkData)).getAsJsonObject();
    JsonObject normalized = PatternProfiles.normalizeInline(root);
    PatternProfiles patterns = PatternProfiles.parse(normalized.get("patternProfiles"));
    PatternProfiles replacements =
        PatternProfiles.parseReplacements(normalized.get("replacementProfiles"));

    assertThat(patterns.select("re2", "\\p{script=Latin}+")).isEqualTo("\\p{Latin}+");
    for (String profile : List.of("re2", "pcre2", "dotnet")) {
      assertThat(patterns.resolve(profile, "[\\p{L}&&[^\\p{Lu}]]+").unsupportedReason())
          .contains("intersection");
    }
    for (String profile : List.of("re2", "pcre2", "rust-regex")) {
      assertThat(patterns.resolve(profile, "\\p{block=BasicLatin}+").unsupportedReason())
          .contains("block");
    }
    assertThat(patterns.select("pcre2", "\\p{javaLetter}")).isEqualTo("\\p{L}");
    assertThat(patterns.select("pcre2", "\\p{script=Latin}+")).isEqualTo("\\p{sc=Latin}+");
    assertThat(patterns.resolve("re2", "\\p{IsAlphabetic}+", "0").unsupportedReason())
        .contains("IsAlphabetic");
    assertThat(patterns.resolve("re2", "\\p{IsIdeographic}+", "0").unsupportedReason())
        .contains("IsIdeographic");
    assertThat(patterns.select("re2", "\\s+", "0")).isEqualTo("\\s+");
    assertThat(patterns.select("rust-regex", "^\\s*<(\\QApple\\E|\\QBanana\\E|\\QCherry\\E)>\\s*$"))
        .isEqualTo("^\\s*<(Apple|Banana|Cherry)>\\s*$");
    assertThat(patterns.select("rust-regex", "(\\d{4})-(\\d{2})-(\\d{2})"))
        .isEqualTo("(\\d{4})-(\\d{2})-(\\d{2})");
    assertThat(patterns.select("rust-regex", "\\b\\w+ing\\b")).isEqualTo("\\b\\w+ing\\b");
    assertThat(replacements.select("re2-cpp", "$1=[$2]")).isEqualTo("\\1=[\\2]");
    assertThat(replacements.resolve("re2-cpp", "${key}=[${value}]").unsupportedReason())
        .contains("named");
    assertThat(replacements.select("re2-cpp", "$1<tag type=\"custom\""))
        .isEqualTo("\\1<tag type=\"custom\"");
    assertThat(replacements.select("re2-cpp", "$2$1ay")).isEqualTo("\\2\\1ay");
    assertThat(replacements.select("re2-cpp", "$1=REDACTED")).isEqualTo("\\1=REDACTED");
    assertThat(replacements.select("re2-cpp", "$1")).isEqualTo("\\1");
    assertThat(replacements.select("re2-cpp", "[$0]")).isEqualTo("[\\0]");
    assertThat(replacements.select("re2-cpp", "[$1://$2-modified:$3]"))
        .isEqualTo("[\\1://\\2-modified:\\3]");
    assertThat(replacements.select("go-regexp", "$2$1ay")).isEqualTo("${2}${1}ay");
    assertThat(replacements.select("pcre2", "$1")).isEqualTo("$1");
    assertThat(replacements.select("rust-regex", "$2$1ay")).isEqualTo("${2}${1}ay");
    assertThat(patterns.select("dotnet", "^\\s*<(\\QApple\\E|\\QBanana\\E|\\QCherry\\E)>\\s*$"))
        .isEqualTo("^\\s*<(Apple|Banana|Cherry)>\\s*$");
    assertThat(patterns.resolve("dotnet", "[😀-😇]").unsupportedReason()).contains("surrogate");
    assertThat(patterns.select("dotnet", "\\p{javaLetter}")).isEqualTo("\\p{L}");
    assertThat(patterns.select("dotnet", "\\w+", "0")).isEqualTo("\\w+");
    assertThat(patterns.select("dotnet", "\\w+", "UNICODE_CHARACTER_CLASS")).isEqualTo("\\w+");
    assertThat(patterns.select("dotnet", "\\w+", "CASE_INSENSITIVE_UNICODE_CHARACTER_CLASS"))
        .isEqualTo("\\w+");
    for (String profileType : List.of("patternProfiles", "replacementProfiles")) {
      for (JsonElement profile : normalized.getAsJsonObject(profileType).asMap().values()) {
        for (JsonElement entry : profile.getAsJsonArray()) {
          String javaValue = entry.getAsJsonObject().get("java").getAsString();
          assertThat(containsString(root.getAsJsonArray("workloads"), javaValue))
              .as("checked-in workload uses canonical syntax value %s", javaValue)
              .isTrue();
        }
      }
    }
  }

  @Test
  void translatesUnannotatedPatternsAndReplacementsByProfile() {
    PatternProfiles patterns = PatternProfiles.parse(null);
    PatternProfiles replacements = PatternProfiles.parseReplacements(null);
    String source = "(?<n>\\d+)\\s+";
    assertThat(patterns.select("java", source)).isEqualTo(source);
    for (String profile : List.of("go-regexp", "re2-cpp", "re2")) {
      assertThat(patterns.select(profile, source)).isEqualTo("(?P<n>\\d+)\\s+");
    }
    assertThat(patterns.select("hyperscan", "\\p{script=Latin}\\p{IsEmoji}"))
        .isEqualTo("\\p{Latin}\\p{Emoji}");
    assertThat(patterns.select("rust-regex", "\\w+", "UNICODE_CHARACTER_CLASS")).isEqualTo("\\w+");
    assertThat(replacements.select("re2-cpp", "prefix$1 suffix")).isEqualTo("prefix\\1 suffix");
    assertThat(replacements.select("go-regexp", "$1!")).isEqualTo("$1!");
  }

  private static boolean containsString(JsonElement element, String expected) {
    if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
      return element.getAsString().equals(expected);
    }
    if (element.isJsonArray()) {
      for (JsonElement child : element.getAsJsonArray()) {
        if (containsString(child, expected)) {
          return true;
        }
      }
    } else if (element.isJsonObject()) {
      for (JsonElement child : element.getAsJsonObject().asMap().values()) {
        if (containsString(child, expected)) {
          return true;
        }
      }
    }
    return false;
  }
}

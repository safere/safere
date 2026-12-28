// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies that cached {@link AcceleratorPolicy} fields on {@link Pattern}, {@link Dfa}, and {@link
 * StartRegisterSearch} match {@code policy()} across every permitted start-accelerator subtype and
 * select the substrate-appropriate cached policy at search time.
 */
@DisabledForCrosscheck("tests internal start-accelerator policy caching")
class StartAcceleratorPolicyCacheTest {

  private static final List<String> PATTERNS =
      List.of(
          "tok_[0-9]+",
          "(?i)token[0-9]+",
          "(?iu)café[0-9]+",
          "\\d{4}-\\d{2}-\\d{2}",
          "[a-z]{2}[0-9]+",
          "[0-9][a-z]+",
          "[a-z].*",
          "[#$][a-z]+",
          "(?m)^[a-z]+:[0-9]+",
          "a+b",
          ".*needle_exp",
          "(?:alpha|bravo|charlie)[0-9]+",
          "(?m)[a-z]+[0-9]{3}$");

  @Test
  void ownerCachedPoliciesMatchAcceleratorPolicyForAllPermittedSubtypes() {
    Set<Class<?>> stringTypes = new HashSet<>();
    Set<Class<?>> utf8Types = new HashSet<>();
    boolean sawNullAccelerator = false;
    boolean sawStartRegister = false;

    for (String regex : PATTERNS) {
      Pattern pattern = Pattern.compile(regex);
      StringStartAccelerator stringAccel = pattern.stringStartAccelerator();
      Utf8StartAccelerator utf8Accel = pattern.utf8StartAccelerator();

      if (stringAccel == null) {
        assertThat(pattern.stringStartPolicy()).as(regex).isNull();
        sawNullAccelerator = true;
      } else {
        stringTypes.add(stringAccel.getClass());
        assertThat(pattern.stringStartPolicy()).as(regex).isEqualTo(stringAccel.policy());
      }

      if (utf8Accel == null) {
        assertThat(pattern.utf8StartPolicy()).as(regex).isNull();
      } else {
        utf8Types.add(utf8Accel.getClass());
        assertThat(pattern.utf8StartPolicy()).as(regex).isEqualTo(utf8Accel.policy());
      }

      Prog dfaProg = pattern.flatDfaProg();
      if (dfaProg != null) {
        Dfa dfa = new Dfa(dfaProg, 128, Dfa.buildSetup(dfaProg), false, utf8Accel, stringAccel);
        assertThat(dfa.stringStartPolicy())
            .as("Dfa string %s", regex)
            .isEqualTo(stringAccel != null ? stringAccel.policy() : null);
        assertThat(dfa.utf8StartPolicy())
            .as("Dfa utf8 %s", regex)
            .isEqualTo(utf8Accel != null ? utf8Accel.policy() : null);

        StartRegisterSearch srs = StartRegisterSearch.create(dfaProg, stringAccel, utf8Accel);
        if (srs != null) {
          sawStartRegister = true;
          assertThat(srs.stringPolicy())
              .as("SRS string %s", regex)
              .isEqualTo(stringAccel != null ? stringAccel.policy() : null);
          assertThat(srs.utf8Policy())
              .as("SRS utf8 %s", regex)
              .isEqualTo(utf8Accel != null ? utf8Accel.policy() : null);
        }
      }
    }

    // Which multi-literal accelerators Pattern.compile selects depends on whether the optional
    // vector scan provider is enabled; construct them directly so every permitted
    // Utf8StartAccelerator subtype is verified against Dfa and StartRegisterSearch either way.
    Pattern multiAlt = Pattern.compile("(?:alpha|bravo|charlie)[0-9]+");
    Prog multiAltProg = multiAlt.flatDfaProg();
    assertThat(multiAltProg).isNotNull();
    String[] literals = {"alpha", "bravo", "charlie"};
    TeddyModel teddyModel = TeddyModel.compile(literals, 32);
    MultiLiteralInfo multiLiteralInfo = MultiLiteralInfo.create(literals);
    assertThat(teddyModel).isNotNull();
    assertThat(multiLiteralInfo).isNotNull();
    MultiLiteralHashChain.ByteHashChain hashChain =
        MultiLiteralHashChain.ByteHashChain.compile(literals, false, false);
    assertThat(hashChain).isNotNull();
    for (Utf8StartAccelerator multiAccel :
        List.of(
            new Utf8StartAccelerator.Teddy(teddyModel),
            new Utf8StartAccelerator.MultiLiteral(multiLiteralInfo, teddyModel),
            new Utf8StartAccelerator.ByteMultiLiteral(hashChain))) {
      utf8Types.add(multiAccel.getClass());
      Dfa dfa = new Dfa(multiAltProg, 128, Dfa.buildSetup(multiAltProg), false, multiAccel, null);
      assertThat(dfa.utf8StartPolicy()).isEqualTo(multiAccel.policy());
      assertThat(dfa.stringStartPolicy()).isNull();
      StartRegisterSearch srs = StartRegisterSearch.create(multiAltProg, null, multiAccel);
      assertThat(srs).isNotNull();
      assertThat(srs.utf8Policy()).isEqualTo(multiAccel.policy());
      assertThat(srs.stringPolicy()).isNull();
    }

    assertThat(sawNullAccelerator).isTrue();
    assertThat(sawStartRegister).isTrue();
    assertThat(stringTypes)
        .containsExactlyInAnyOrder(StringStartAccelerator.class.getPermittedSubclasses());
    assertThat(utf8Types)
        .containsExactlyInAnyOrder(Utf8StartAccelerator.class.getPermittedSubclasses());
  }

  @Test
  void dfaAndStartRegisterSearchSelectCachedPolicyBySubstrate() {
    Pattern literalPattern = Pattern.compile("tok_[0-9]+");
    Pattern leadingExpPattern = Pattern.compile("a+b");
    Prog prog = literalPattern.flatDfaProg();
    assertThat(prog).isNotNull();

    StringStartAccelerator stringAccel = literalPattern.stringStartAccelerator();
    Utf8StartAccelerator utf8Accel = leadingExpPattern.utf8StartAccelerator();
    assertThat(stringAccel).isNotNull();
    assertThat(utf8Accel).isNotNull();
    assertThat(stringAccel.policy()).isNotEqualTo(utf8Accel.policy());

    StringInputScanner stringScanner = new StringInputScanner("prefix tok_1 suffix");
    StringRegionInputScanner regionScanner =
        new StringRegionInputScanner("prefix tok_1 suffix", 1, 15);
    Utf8InputScanner utf8Scanner = new Utf8InputScanner("prefix tok_1 suffix".getBytes(UTF_8));

    Dfa stringOnlyDfa = new Dfa(prog, 128, Dfa.buildSetup(prog), false, null, stringAccel);
    assertThat(stringOnlyDfa.hasStartAcceleration(stringScanner)).isTrue();
    assertThat(stringOnlyDfa.hasStartAcceleration(regionScanner)).isTrue();
    assertThat(stringOnlyDfa.hasStartAcceleration(utf8Scanner)).isFalse();

    Dfa utf8OnlyDfa = new Dfa(prog, 128, Dfa.buildSetup(prog), false, utf8Accel, null);
    assertThat(utf8OnlyDfa.hasStartAcceleration(stringScanner)).isFalse();
    assertThat(utf8OnlyDfa.hasStartAcceleration(regionScanner)).isFalse();
    assertThat(utf8OnlyDfa.hasStartAcceleration(utf8Scanner)).isTrue();

    StartRegisterSearch stringOnlySrs = StartRegisterSearch.create(prog, stringAccel, null);
    assertThat(stringOnlySrs).isNotNull();
    assertThat(stringOnlySrs.startPolicy(stringScanner)).isEqualTo(stringAccel.policy());
    assertThat(stringOnlySrs.startPolicy(regionScanner)).isEqualTo(stringAccel.policy());
    assertThat(stringOnlySrs.startPolicy(utf8Scanner)).isNull();

    StartRegisterSearch utf8OnlySrs = StartRegisterSearch.create(prog, null, utf8Accel);
    assertThat(utf8OnlySrs).isNotNull();
    assertThat(utf8OnlySrs.startPolicy(stringScanner)).isNull();
    assertThat(utf8OnlySrs.startPolicy(regionScanner)).isNull();
    assertThat(utf8OnlySrs.startPolicy(utf8Scanner)).isEqualTo(utf8Accel.policy());

    StartRegisterSearch mixedSrs = StartRegisterSearch.create(prog, stringAccel, utf8Accel);
    assertThat(mixedSrs).isNotNull();
    assertThat(mixedSrs.startPolicy(stringScanner)).isEqualTo(stringAccel.policy());
    assertThat(mixedSrs.startPolicy(regionScanner)).isEqualTo(stringAccel.policy());
    assertThat(mixedSrs.startPolicy(utf8Scanner)).isEqualTo(utf8Accel.policy());
  }

  @Test
  void deserializedPatternRepopulatesCachedPolicies() throws Exception {
    Pattern original = Pattern.compile("a+b");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
      oos.writeObject(original);
    }
    Pattern restored;
    try (ObjectInputStream ois =
        new ObjectInputStream(new ByteArrayInputStream(out.toByteArray()))) {
      restored = (Pattern) ois.readObject();
    }
    assertThat(restored.stringStartPolicy()).isEqualTo(restored.stringStartAccelerator().policy());
    assertThat(restored.utf8StartPolicy()).isEqualTo(restored.utf8StartAccelerator().policy());
  }
}

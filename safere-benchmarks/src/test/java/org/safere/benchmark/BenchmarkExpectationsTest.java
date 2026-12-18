// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BenchmarkExpectationsTest {
  @Test
  void absentAndEmptyCapturesHaveDifferentExpectations() {
    assertThat(BenchmarkExpectations.encode(null).get("type").getAsString()).isEqualTo("absent");
    var empty = BenchmarkExpectations.encode("");
    assertThat(empty.get("type").getAsString()).isEqualTo("string");
    assertThat(empty.get("value").getAsString()).isEmpty();
  }

  @Test
  void longOutputUsesTheDigestOfTheCompleteUtf8Text() {
    String text = "α😀".repeat(100);
    var expected = BenchmarkExpectations.encode(text);
    assertThat(expected.get("type").getAsString()).isEqualTo("sha256");
    assertThat(expected.get("value").getAsString())
        .isEqualTo("da535bad46516866b618f25f0c98f1b08264b3d44c78edd9ba31c25354b24798");
    assertThat(BenchmarkExpectations.encode(text + "x")).isNotEqualTo(expected);
  }
}

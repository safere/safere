// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

@DisabledForCrosscheck("match diagnostics are a SafeRE-specific public API")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class TeddyVectorScanDiagnosticsTest {

  @AfterEach
  void disableDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void sparseMissStaysOnLiteralBoundaryWhileHostileNearMissFallsBackToDfa() {
    assumeTrue(VectorScanProviders.vectorProviderAvailable(), "Vector provider is not enabled");
    assumeTrue(TeddyVectorScan.isSupported(), "Teddy vector width is not supported");

    // Exercise the Teddy accelerator and its DFA fallback.
    Pattern pattern =
        Pattern.compile(
            "a".repeat(64) + "z|banana|cherry|durian|elderberry|fig",
            0,
            EnginePathOptions.builder().literalFastPaths(false).build());
    Utf8Input clean = Utf8Input.validated("x".repeat(4096).getBytes(US_ASCII));
    Utf8Input hostile = Utf8Input.validated("a".repeat(4096).getBytes(US_ASCII));

    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });

    assertThat(pattern.find(clean)).isFalse();
    assertThat(events).hasSize(1);
    assertThat(events.get(0).boundaryStrategy()).isEqualTo(MatchStrategy.LITERAL);
    assertThat(events.get(0).forwardDfaSearchCount()).isZero();

    events.clear();
    assertThat(pattern.find(hostile)).isFalse();
    assertThat(events).hasSize(1);
    assertThat(events.get(0).boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
    assertThat(events.get(0).forwardDfaSearchCount()).isPositive();
  }
}

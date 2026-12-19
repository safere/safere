// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Checks that only the general DFA loops test whether a transition depends on its position.
 *
 * <p>The cached fast loops stop before the position-dependent threshold, and no transition before
 * it depends on its position, so a per-character check there would be dead work in the hottest
 * loops.
 */
@DisabledForCrosscheck("Reads SafeRE's own class files")
class DfaFastLoopCallsTest {

  private static final String DFA = "org/safere/Dfa";
  private static final String CHECK = "transitionDependsOnPosition";

  @Test
  void onlyGeneralLoopsCheckForPositionDependentTransitions() throws IOException {
    Map<String, Integer> calls = new TreeMap<>();
    try (InputStream in = Dfa.class.getResourceAsStream("Dfa.class")) {
      assertThat(in).isNotNull();
      new ClassReader(in)
          .accept(
              new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    int access,
                    String name,
                    String descriptor,
                    String signature,
                    String[] exceptions) {
                  String method = name + descriptor;
                  calls.putIfAbsent(method, 0);
                  return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                        int opcode,
                        String owner,
                        String methodName,
                        String methodDescriptor,
                        boolean isInterface) {
                      // Also catches a direction-specific variant such as a reverse wrapper.
                      if (owner.equals(DFA)
                          && (methodName.equals(CHECK)
                              || methodName.endsWith("TransitionDependsOnPosition"))) {
                        calls.merge(method, 1, Integer::sum);
                      }
                    }
                  };
                }
              },
              ClassReader.SKIP_DEBUG);
    }
    Map<String, Integer> callers = new TreeMap<>();
    calls.forEach((method, count) -> {
      if (count > 0) {
        callers.merge(method.substring(0, method.indexOf('(')), count, Integer::sum);
      }
    });
    assertThat(callers)
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("doSearchInternal", 1, "doSearchReverse", 1, "doSearchMany", 1));
  }
}

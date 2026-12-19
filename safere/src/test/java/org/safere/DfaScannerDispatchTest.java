// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Verifies that {@link Dfa}'s single-pattern forward and reverse search loops route per-character
 * scanner reads through the private static unswitching helpers rather than calling {@link
 * InputScanner} directly, that only those guarded loops invoke the shared helpers (preserving their
 * bimorphic {@code invokeinterface} type profile), and that {@link StringInputScanner}'s static
 * overloads match its instance methods across ASCII, BMP non-ASCII, surrogate pairs, and lone
 * surrogates.
 */
@DisabledForCrosscheck("Reads SafeRE's own class files and tests package-private scanner helpers")
class DfaScannerDispatchTest {

  private static final String DFA = "org/safere/Dfa";
  private static final String INPUT_SCANNER = "org/safere/InputScanner";
  private static final String STRING_SCANNER = "org/safere/StringInputScanner";
  private static final String HELPER_PREFIX = "(Ljava/lang/String;Lorg/safere/InputScanner;I)";
  private static final Set<String> UNSWITCHED_READS =
      Set.of(
          "lowAt",
          "singleUnitCodePointAt",
          "singleUnitCodePointBefore",
          "decodeForward",
          "decodeBackward");
  private static final Set<String> GUARDED_DFA_METHODS =
      Set.of(
          "doSearchInternal",
          "doSearchReverse",
          "scanCachedForwardLow",
          "scanCachedReverseLow",
          "scanCachedReverseMatches");
  private static final Set<String> HOISTING_ENTRY_METHODS =
      Set.of(
          "doSearchInternal(Lorg/safere/InputScanner;IZZZJ)Lorg/safere/Dfa$SearchResult;",
          "doSearchReverse(Lorg/safere/InputScanner;IIZZI)Lorg/safere/Dfa$SearchResult;");

  @Test
  void dfaSearchLoopsInvokeScannerReadsOnlyThroughPrivateStaticHelpers() throws IOException {
    List<String> directInterfaceCalls = new ArrayList<>();
    Map<String, Set<String>> helperTargets = new HashMap<>();
    Set<String> helperCallers = new HashSet<>();
    Set<String> methodsWithInstanceof = new HashSet<>();
    Set<String> methodsWithStringTextCall = new HashSet<>();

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
                  boolean guardedLoop = GUARDED_DFA_METHODS.contains(name);
                  boolean readHelper =
                      UNSWITCHED_READS.contains(name)
                          && descriptor.startsWith(HELPER_PREFIX)
                          && (access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC))
                              == (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC);
                  String methodKey = name + descriptor;
                  return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                      if (opcode == Opcodes.INSTANCEOF && type.equals(STRING_SCANNER)) {
                        methodsWithInstanceof.add(methodKey);
                      }
                    }

                    @Override
                    public void visitMethodInsn(
                        int opcode,
                        String owner,
                        String methodName,
                        String methodDescriptor,
                        boolean isInterface) {
                      if (guardedLoop
                          && opcode == Opcodes.INVOKEINTERFACE
                          && owner.equals(INPUT_SCANNER)
                          && UNSWITCHED_READS.contains(methodName)) {
                        directInterfaceCalls.add(name + " -> " + methodName);
                      }
                      if (opcode == Opcodes.INVOKESTATIC
                          && owner.equals(DFA)
                          && UNSWITCHED_READS.contains(methodName)
                          && methodDescriptor.startsWith(HELPER_PREFIX)) {
                        helperCallers.add(name);
                      }
                      if (opcode == Opcodes.INVOKEVIRTUAL
                          && owner.equals(STRING_SCANNER)
                          && methodName.equals("text")
                          && methodDescriptor.equals("()Ljava/lang/String;")) {
                        methodsWithStringTextCall.add(methodKey);
                      }
                      if (readHelper) {
                        helperTargets
                            .computeIfAbsent(name, ignored -> new HashSet<>())
                            .add(opcode + ":" + owner + "." + methodName);
                      }
                    }
                  };
                }
              },
              ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    assertThat(directInterfaceCalls).isEmpty();
    assertThat(helperCallers).containsExactlyInAnyOrderElementsOf(GUARDED_DFA_METHODS);
    assertThat(methodsWithInstanceof).containsAll(HOISTING_ENTRY_METHODS);
    assertThat(methodsWithStringTextCall).containsAll(HOISTING_ENTRY_METHODS);
    assertThat(helperTargets.keySet()).containsExactlyInAnyOrderElementsOf(UNSWITCHED_READS);
    for (String helper : UNSWITCHED_READS) {
      assertThat(helperTargets.get(helper))
          .as("helper %s targets", helper)
          .contains(
              Opcodes.INVOKESTATIC + ":" + STRING_SCANNER + "." + helper,
              Opcodes.INVOKEINTERFACE + ":" + INPUT_SCANNER + "." + helper);
    }
  }

  @Test
  void stringInputScannerStaticHelpersMatchInstanceMethods() {
    String sample = "a\u007F\u0080é\u07FF\u0800東\uD83D\uDE00\uD83D\uDE00\uD83Dx\uDE00";
    StringInputScanner scanner = new StringInputScanner(sample);

    for (int pos = 0; pos < sample.length(); pos++) {
      assertThat(StringInputScanner.lowAt(sample, pos))
          .as("lowAt(%d)", pos)
          .isEqualTo(scanner.lowAt(pos));
      assertThat(StringInputScanner.singleUnitCodePointAt(sample, pos))
          .as("singleUnitCodePointAt(%d)", pos)
          .isEqualTo(scanner.singleUnitCodePointAt(pos));
      assertThat(StringInputScanner.decodeForward(sample, pos))
          .as("decodeForward(%d)", pos)
          .isEqualTo(scanner.decodeForward(pos));
    }
    assertThat(StringInputScanner.decodeForward(sample, sample.length()))
        .isEqualTo(scanner.decodeForward(sample.length()));

    for (int pos = 1; pos <= sample.length(); pos++) {
      assertThat(StringInputScanner.singleUnitCodePointBefore(sample, pos))
          .as("singleUnitCodePointBefore(%d)", pos)
          .isEqualTo(scanner.singleUnitCodePointBefore(pos));
      assertThat(StringInputScanner.decodeBackward(sample, pos))
          .as("decodeBackward(%d)", pos)
          .isEqualTo(scanner.decodeBackward(pos));
    }
    assertThat(StringInputScanner.decodeBackward(sample, 0)).isEqualTo(scanner.decodeBackward(0));
  }
}

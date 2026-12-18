// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Checks the bytecode shape that lets C2 scalar-replace a fresh {@link Matcher} in {@code
 * p.matcher(s).matches()} and {@code lookingAt()}.
 *
 * <p>Escape analysis needs every method that receives the matcher to be inlined, and the matcher's
 * arrays to have constant lengths. Starting from the public entry points and the prepared runners
 * that support it, this follows static, special and virtual calls within SafeRE's matcher classes,
 * stopping at {@link #BOUNDARIES}, and checks every method it reaches. A JIT can still decline to
 * inline for other reasons (profile shape, {@code InlineSmallCode}), which only a benchmark with an
 * allocation profiler can show.
 */
@DisabledForCrosscheck("Reads SafeRE's own class files")
class MatcherEscapeShapeTest {

  private static final int FREQ_INLINE_SIZE = WatchBytecodeSize.Cliff.FREQ_INLINE.bytes;

  private static final String MATCHER = "org/safere/Matcher";
  private static final String MATCHER_ARG = "(Lorg/safere/Matcher;)Z";

  private static final List<MethodRef> ROOTS =
      List.of(
          new MethodRef(
              "org/safere/Pattern", "matcher", "(Ljava/lang/CharSequence;)" + "L" + MATCHER + ";"),
          new MethodRef(
              "org/safere/Pattern", "matcher", "(Lorg/safere/Utf8Input;)Lorg/safere/Utf8Matcher;"),
          new MethodRef(MATCHER, "matches", "()Z"),
          new MethodRef(MATCHER, "lookingAt", "()Z"),
          new MethodRef("org/safere/Utf8Matcher", "matches", "()Z"),
          new MethodRef("org/safere/Utf8Matcher", "lookingAt", "()Z"),
          // Runner calls are interface calls, so the runners that reach zero allocation are roots.
          new MethodRef("org/safere/Matcher$LiteralPreparedRunner", "matches", MATCHER_ARG),
          new MethodRef("org/safere/Matcher$LiteralPreparedRunner", "lookingAt", MATCHER_ARG),
          new MethodRef("org/safere/Matcher$SingleCharClassPreparedRunner", "matches", MATCHER_ARG),
          new MethodRef(
              "org/safere/Matcher$SingleCharClassPreparedRunner", "lookingAt", MATCHER_ARG),
          new MethodRef("org/safere/Matcher$ShiftDfaPreparedRunner", "matches", MATCHER_ARG),
          new MethodRef("org/safere/Matcher$LazyShiftDfaPreparedRunner", "matches", MATCHER_ARG));

  /** Classes whose methods are followed. Calls into other classes are not checked. */
  private static final Set<String> FOLLOWED_CLASSES =
      Set.of(
          "org/safere/ArrayUtf8Input",
          MATCHER,
          "org/safere/Matcher$LazyShiftDfaPreparedRunner",
          "org/safere/Matcher$LiteralPreparedRunner",
          "org/safere/Matcher$ShiftDfaPreparedRunner",
          "org/safere/Matcher$SingleCharClassPreparedRunner",
          "org/safere/Pattern",
          "org/safere/ShiftDfa",
          "org/safere/StringInputScanner",
          "org/safere/StringLiteralSearch",
          "org/safere/StringRegionInputScanner",
          "org/safere/Utf8InputScanner",
          "org/safere/Utf8Matcher");

  /**
   * Methods off the zero-allocation paths, where the search stops, keyed by {@code
   * owner.name(descriptor)}, with the reason. Each must still be reached, so the list can't go
   * stale.
   */
  private static final Map<String, String> BOUNDARIES =
      Map.of(
          "org.safere.Matcher.matchesRegion()Z",
          "matches() within a region, kept out of matchesImpl so that stays inlinable",
          "org.safere.Matcher.lookingAtRegion()Z",
          "lookingAt() within a region, kept out of lookingAtImpl so that stays inlinable",
          "org.safere.Matcher.matchesCore()Z",
          "the engine fallback, which must stay out of line (see its @MaxBytecodeSize)",
          "org.safere.Matcher.lookingAtCore()Z",
          "the engine fallback for lookingAt()",
          "org.safere.Matcher.completeDiagnostics(Lorg/safere/Matcher$DiagnosticOperation;I)V",
          "runs only with diagnostics enabled",
          "org.safere.Matcher.abortDiagnostics(Lorg/safere/Matcher$DiagnosticOperation;)V",
          "runs only with diagnostics enabled",
          "org.safere.Matcher.resolveMatchBounds()V",
          "resolves bounds that a previous find() deferred, so never on a fresh matcher",
          "org.safere.Pattern.shiftDfa()Lorg/safere/ShiftDfa;",
          "builds the ShiftDfa once, on the lazy runner's first call");

  private static final Set<String> NO_TRY_CATCH =
      Set.of("org.safere.Matcher.matchesImpl()Z", "org.safere.Matcher.lookingAtImpl()Z");

  private static final String DIAGNOSTICS_ACCUMULATOR = "diagnosticsAccumulator";

  /** Guards against a vacuous pass, for example because a root was renamed. */
  private static final int MIN_CLOSURE = 60;

  private record MethodRef(String owner, String name, String descriptor) {
    String id() {
      return owner.replace('/', '.') + "." + name + descriptor;
    }
  }

  /** What the checks need about one method's code. */
  private record MethodShape(
      int codeLength,
      List<MethodRef> calls,
      int intArrayAllocations,
      boolean constantLengthGroups,
      int tryCatchBlocks,
      boolean callsDiagnosticsAccumulator) {}

  /** The methods reached from the roots, with the method that first reached each one. */
  private record Closure(Map<MethodRef, MethodShape> shapes, Map<MethodRef, MethodRef> parents) {
    String path(MethodRef method) {
      List<String> path = new ArrayList<>();
      for (MethodRef m = method; m != null; m = parents.get(m)) {
        path.add(0, m.owner().substring("org/safere/".length()) + "." + m.name());
      }
      return String.join(" -> ", path);
    }
  }

  private static final class Holder {
    static final Closure CLOSURE = closure();
  }

  @BeforeAll
  static void requireUninstrumentedClasses() {
    assumeFalse(
        WorkCounterConfig.ENABLED,
        "-Pwork-counters compiles WorkCounter calls into the methods, which enlarges them");
  }

  @Test
  void rootsAndBoundariesAreReached() {
    Closure closure = Holder.CLOSURE;
    assertThat(closure.shapes().keySet()).containsAll(ROOTS);
    assertThat(closure.shapes().keySet().stream().map(MethodRef::id))
        .containsAll(BOUNDARIES.keySet())
        .containsAll(NO_TRY_CATCH);
    assertThat(closure.shapes()).hasSizeGreaterThanOrEqualTo(MIN_CLOSURE);
  }

  @Test
  void reachedMethodsStayInlinable() {
    Closure closure = Holder.CLOSURE;
    List<String> tooBig = new ArrayList<>();
    closure
        .shapes()
        .forEach((method, shape) -> {
          if (!BOUNDARIES.containsKey(method.id()) && shape.codeLength() > FREQ_INLINE_SIZE) {
            tooBig.add(
                String.format(
                    "%s has %d bytes of bytecode, so C2 can't inline it and the Matcher"
                        + " escapes: %s",
                    method.id(), shape.codeLength(), closure.path(method)));
          }
        });
    assertThat(tooBig).isEmpty();
  }

  @Test
  void matcherAllocatesGroupsWithConstantLengthForOneGroup() {
    Closure closure = Holder.CLOSURE;
    List<MethodRef> constructors =
        closure.shapes().keySet().stream()
            .filter(m -> m.owner().equals(MATCHER) && m.name().equals("<init>"))
            .toList();
    // Matcher(Pattern, CharSequence) from Pattern.matcher and Matcher(Pattern, Utf8InputScanner)
    // from Utf8Matcher.
    assertThat(constructors).hasSize(2);
    for (MethodRef constructor : constructors) {
      assertThat(closure.shapes().get(constructor).constantLengthGroups())
          .as(
              "%s stores a constant-length new int[2] directly (or via a ternary jump) into"
                  + " Matcher.groups for a pattern without capture groups; a computed length keeps"
                  + " C2 from scalar-replacing the array",
              constructor.id())
          .isTrue();
    }
  }

  @Test
  void onlyMatcherConstructorsAllocateIntArrays() {
    Closure closure = Holder.CLOSURE;
    List<String> allocating = new ArrayList<>();
    closure
        .shapes()
        .forEach((method, shape) -> {
          boolean constructor = method.owner().equals(MATCHER) && method.name().equals("<init>");
          if (!constructor
              && !BOUNDARIES.containsKey(method.id())
              && shape.intArrayAllocations() > 0) {
            allocating.add(method.id() + ": " + closure.path(method));
          }
        });
    assertThat(allocating)
        .as("Reuse Matcher.groups; result arrays allocated on these paths escape")
        .isEmpty();
  }

  @Test
  void matchEntryPointsHaveNoTryCatch() {
    Closure closure = Holder.CLOSURE;
    for (Map.Entry<MethodRef, MethodShape> entry : closure.shapes().entrySet()) {
      if (NO_TRY_CATCH.contains(entry.getKey().id())) {
        assertThat(entry.getValue().tryCatchBlocks())
            .as(
                "%s: javac copies finally blocks to every exit, which pushes the method past"
                    + " FreqInlineSize; restore state in the outlined region methods instead",
                entry.getKey().id())
            .isZero();
      }
    }
  }

  @Test
  void reachedMethodsDoNotCallDiagnosticsAccumulator() {
    Closure closure = Holder.CLOSURE;
    List<String> callers = new ArrayList<>();
    closure
        .shapes()
        .forEach((method, shape) -> {
          if (!BOUNDARIES.containsKey(method.id()) && shape.callsDiagnosticsAccumulator()) {
            callers.add(method.id() + ": " + closure.path(method));
          }
        });
    assertThat(callers)
        .as(
            "Check Matcher.diagnosticOperation directly: diagnosticsAccumulator() returns a type"
                + " that is not loaded when diagnostics are off, which blocks inlining")
        .isEmpty();
  }

  private static Closure closure() {
    Map<String, Map<String, MethodShape>> classes = new HashMap<>();
    Map<MethodRef, MethodShape> shapes = new LinkedHashMap<>();
    Map<MethodRef, MethodRef> parents = new HashMap<>();
    Deque<MethodRef> work = new ArrayDeque<>(ROOTS);
    for (MethodRef root : ROOTS) {
      parents.put(root, null);
    }
    while (!work.isEmpty()) {
      MethodRef method = work.removeFirst();
      MethodShape shape =
          classes
              .computeIfAbsent(method.owner(), MatcherEscapeShapeTest::shapes)
              .get(method.name() + method.descriptor());
      if (shape == null) {
        // Inherited from a class outside SafeRE, such as Object.
        continue;
      }
      shapes.put(method, shape);
      if (BOUNDARIES.containsKey(method.id())) {
        continue;
      }
      for (MethodRef callee : shape.calls()) {
        if (!parents.containsKey(callee)) {
          parents.put(callee, method);
          work.addLast(callee);
        }
      }
    }
    return new Closure(shapes, parents);
  }

  /** Returns the shape of each method with code in one class, keyed by name and descriptor. */
  private static Map<String, MethodShape> shapes(String owner) {
    ClassReader reader = ClassFileFacts.read(owner.substring("org/safere/".length()));
    Map<String, Integer> codeLengths = ClassFileFacts.codeLengths(reader);
    Map<String, MethodShape> shapes = new HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            Integer codeLength = codeLengths.get(name + descriptor);
            if (codeLength == null) {
              return null;
            }
            return new MethodVisitor(Opcodes.ASM9) {
              final List<MethodRef> calls = new ArrayList<>();
              int intArrayAllocations;
              boolean constantLengthGroups;
              int tryCatchBlocks;
              boolean callsDiagnosticsAccumulator;
              int previousOpcode = -1;
              // True when the top of the operand stack is a fresh `new int[2]` from the
              // immediately preceding instruction (or a `goto` landing on a `putfield` merge label,
              // as javac emits for `this.groups = ncap == 1 ? new int[2] : new int[2 * ncap]`).
              boolean topIsNewInt2;
              final Set<Label> newInt2GotoTargets = new HashSet<>();

              private void record(int opcode) {
                previousOpcode = opcode;
                topIsNewInt2 = false;
              }

              @Override
              public void visitLabel(Label label) {
                previousOpcode = -1;
                topIsNewInt2 |= newInt2GotoTargets.remove(label);
              }

              @Override
              public void visitInsn(int opcode) {
                record(opcode);
              }

              @Override
              public void visitIntInsn(int opcode, int operand) {
                boolean allocatedInt2 = false;
                if (opcode == Opcodes.NEWARRAY && operand == Opcodes.T_INT) {
                  intArrayAllocations++;
                  allocatedInt2 = previousOpcode == Opcodes.ICONST_2;
                }
                previousOpcode = opcode;
                topIsNewInt2 = allocatedInt2;
              }

              @Override
              public void visitVarInsn(int opcode, int varIndex) {
                record(opcode);
              }

              @Override
              public void visitTypeInsn(int opcode, String type) {
                record(opcode);
              }

              @Override
              public void visitFieldInsn(
                  int opcode, String fieldOwner, String fieldName, String fieldDescriptor) {
                if (opcode == Opcodes.PUTFIELD
                    && topIsNewInt2
                    && fieldOwner.equals(MATCHER)
                    && fieldName.equals("groups")
                    && fieldDescriptor.equals("[I")) {
                  constantLengthGroups = true;
                }
                record(opcode);
              }

              @Override
              public void visitJumpInsn(int opcode, Label label) {
                if (opcode == Opcodes.GOTO && topIsNewInt2) {
                  newInt2GotoTargets.add(label);
                }
                record(opcode == Opcodes.GOTO ? -1 : opcode);
              }

              @Override
              public void visitLdcInsn(Object value) {
                record(Opcodes.LDC);
              }

              @Override
              public void visitIincInsn(int varIndex, int increment) {
                record(Opcodes.IINC);
              }

              @Override
              public void visitInvokeDynamicInsn(
                  String name, String descriptor, Handle bootstrap, Object... arguments) {
                record(Opcodes.INVOKEDYNAMIC);
              }

              @Override
              public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
                record(Opcodes.TABLESWITCH);
              }

              @Override
              public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
                record(Opcodes.LOOKUPSWITCH);
              }

              @Override
              public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                record(Opcodes.MULTIANEWARRAY);
              }

              @Override
              public void visitMethodInsn(
                  int opcode, String owner, String name, String descriptor, boolean isInterface) {
                record(opcode);
                if (owner.equals(MATCHER) && name.equals(DIAGNOSTICS_ACCUMULATOR)) {
                  callsDiagnosticsAccumulator = true;
                }
                if (opcode != Opcodes.INVOKEINTERFACE && FOLLOWED_CLASSES.contains(owner)) {
                  calls.add(new MethodRef(owner, name, descriptor));
                }
              }

              @Override
              public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                tryCatchBlocks++;
              }

              @Override
              public void visitEnd() {
                shapes.put(
                    name + descriptor,
                    new MethodShape(
                        codeLength,
                        List.copyOf(calls),
                        intArrayAllocations,
                        constantLengthGroups,
                        tryCatchBlocks,
                        callsDiagnosticsAccumulator));
              }
            };
          }
        },
        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return shapes;
  }
}

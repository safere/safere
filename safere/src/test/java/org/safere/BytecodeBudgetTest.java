// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Checks SafeRE's compiled methods against the HotSpot C2 inlining thresholds its hot paths depend
 * on.
 *
 * <p>Inlining depends on bytecode size, so a method can lose much of its callers' throughput to an
 * edit that looks harmless in the source. Benchmarks catch that only if they exercise the affected
 * caller; this catches the size change itself. The test checks:
 *
 * <ul>
 *   <li>every {@link MaxBytecodeSize} method against its bounds;
 *   <li>every {@link WatchBytecodeSize} method against its threshold;
 *   <li>that every method of the hot class nests in {@link #HOT_NEST_HOSTS} stays at or below C2's
 *       {@code FreqInlineSize}, unless it declares a larger {@link MaxBytecodeSize} because it is
 *       meant to be compiled on its own, or is {@link ColdPath}.
 * </ul>
 *
 * <p>The last rule needs no list of known sizes: a new method and a method that grew fail the same
 * way. Sizes are {@code Code} attribute lengths as compiled by the build's {@code javac}.
 */
@DisabledForCrosscheck("Reads SafeRE's own class files")
class BytecodeBudgetTest {

  private static final int FREQ_INLINE_SIZE = WatchBytecodeSize.Cliff.FREQ_INLINE.bytes;

  /**
   * Nest hosts whose methods run on find(), matches() and their bulk variants' hot paths. Nest
   * members, the host's nested and local classes, are included.
   */
  private static final Set<String> HOT_NEST_HOSTS =
      Set.of(
          "org/safere/Dfa",
          "org/safere/Matcher",
          "org/safere/OnePass",
          "org/safere/Pattern",
          "org/safere/RejectPrefilter",
          "org/safere/ReverseInnerSearch",
          "org/safere/ShiftDfa",
          "org/safere/StartRegisterSearch",
          "org/safere/StringStartAccelerator",
          "org/safere/Utf8StartAccelerator");

  /** Reason prefix of a {@link MaxBytecodeSize} that pins a known cliff until it is fixed. */
  private static final String KNOWN_CLIFF_PREFIX = "Known FreqInlineSize cliff";

  // Floors that keep the rules from passing vacuously, for example because an annotation's
  // retention changed, a hot class was renamed, or the classes were read from the wrong place.
  private static final int MIN_HOT_METHODS = 1000;
  private static final int MIN_BUDGETS = 40;
  private static final int MIN_WATCHES = 2;
  private static final int MIN_COLD_PATHS = 25;

  private static final String MAX = Type.getDescriptor(MaxBytecodeSize.class);
  private static final String WATCH = Type.getDescriptor(WatchBytecodeSize.class);
  private static final String COLD = Type.getDescriptor(ColdPath.class);

  private record Budget(int max, int min, String reason) {}

  private record Watch(WatchBytecodeSize.Cliff cliff, String reason) {}

  /** What the rules need to know about one method. Absent annotations are {@code null}. */
  private record MethodFacts(
      String owner,
      String nestHost,
      String name,
      String descriptor,
      int access,
      int codeLength,
      Budget budget,
      Watch watch,
      String coldReason,
      boolean classCold) {

    String id() {
      return owner.replace('/', '.') + "." + name + descriptor;
    }

    boolean hot() {
      return HOT_NEST_HOSTS.contains(nestHost);
    }

    /** Class initializers and bridges run once or only forward a call. */
    boolean exempt() {
      return name.equals("<clinit>") || (access & Opcodes.ACC_BRIDGE) != 0;
    }

    boolean cold() {
      return coldReason != null || classCold;
    }
  }

  /** Scans the class files once for all tests. */
  private static final class Scan {
    static final List<MethodFacts> METHODS = scan();
  }

  @BeforeAll
  static void requireUninstrumentedClasses() {
    assumeFalse(
        WorkCounterConfig.ENABLED,
        "-Pwork-counters compiles WorkCounter calls into the methods, which enlarges them");
  }

  @Test
  void annotatedMethodsStayWithinTheirBytecodeBudgets() {
    List<MethodFacts> budgeted = Scan.METHODS.stream().filter(m -> m.budget() != null).toList();
    assertThat(budgeted).hasSizeGreaterThanOrEqualTo(MIN_BUDGETS);
    List<String> failures = new ArrayList<>();
    for (MethodFacts method : budgeted) {
      Budget budget = method.budget();
      if (method.codeLength() > budget.max() || method.codeLength() < budget.min()) {
        failures.add(
            String.format(
                "%s has %d bytes of bytecode, outside its budget [%d, %d]: %s",
                method.id(), method.codeLength(), budget.min(), budget.max(), budget.reason()));
      }
    }
    assertThat(failures).isEmpty();
  }

  @Test
  void watchedMethodsStayWithinTheirThresholds() {
    List<MethodFacts> watched = Scan.METHODS.stream().filter(m -> m.watch() != null).toList();
    assertThat(watched).hasSizeGreaterThanOrEqualTo(MIN_WATCHES);
    List<String> failures = new ArrayList<>();
    for (MethodFacts method : watched) {
      Watch watch = method.watch();
      if (method.codeLength() > watch.cliff().bytes) {
        failures.add(
            String.format(
                "%s has %d bytes of bytecode, over C2's %s threshold (%d): %s",
                method.id(),
                method.codeLength(),
                watch.cliff(),
                watch.cliff().bytes,
                watch.reason()));
      }
    }
    assertThat(failures).isEmpty();
  }

  @Test
  void hotClassMethodsStayInlinableUnlessDeclared() {
    List<MethodFacts> hot = Scan.METHODS.stream().filter(MethodFacts::hot).toList();
    assertThat(hot.stream().map(MethodFacts::nestHost).collect(Collectors.toSet()))
        .containsExactlyInAnyOrderElementsOf(HOT_NEST_HOSTS);
    assertThat(hot).hasSizeGreaterThanOrEqualTo(MIN_HOT_METHODS);
    assertThat(hot.stream().filter(MethodFacts::cold)).hasSizeGreaterThanOrEqualTo(MIN_COLD_PATHS);

    // Methods with a budget or a threshold fail their own checks, with their own reasons.
    List<MethodFacts> offenders =
        hot.stream()
            .filter(m ->
                m.codeLength() > FREQ_INLINE_SIZE
                    && !m.exempt()
                    && !m.cold()
                    && m.budget() == null
                    && m.watch() == null)
            .sorted(Comparator.comparing(MethodFacts::id))
            .toList();
    if (!offenders.isEmpty()) {
      fail(hotMethodFailureMessage(offenders));
    }
  }

  @Test
  void sizeAnnotationsAreConsistent() {
    List<String> failures = new ArrayList<>();
    for (MethodFacts method : Scan.METHODS) {
      if (method.cold() && (method.budget() != null || method.watch() != null)) {
        failures.add(
            method.id()
                + " is @ColdPath and also has a size bound; keep the bound or the @ColdPath.");
      }
      if (method.budget() != null && method.watch() != null) {
        failures.add(
            method.id() + " has both @MaxBytecodeSize and @WatchBytecodeSize; keep one of them.");
      }
      if (method.cold() && !method.hot()) {
        failures.add(
            method.id()
                + " is @ColdPath outside the hot classes, where it has no effect; remove it.");
      }
    }
    assertThat(failures).isEmpty();
  }

  /** Lists sizes worth watching in the test report. Never fails. */
  @Test
  void reportBytecodeHeadroom(TestReporter reporter) {
    List<String> nearCliff = new ArrayList<>();
    List<String> knownCliffs = new ArrayList<>();
    List<String> staleBudgets = new ArrayList<>();
    List<String> tightBudgets = new ArrayList<>();
    for (MethodFacts method : Scan.METHODS) {
      Budget budget = method.budget();
      if (method.hot()
          && !method.exempt()
          && !method.cold()
          && budget == null
          && method.watch() == null
          && method.codeLength() > FREQ_INLINE_SIZE - 25
          && method.codeLength() <= FREQ_INLINE_SIZE) {
        nearCliff.add(method.codeLength() + " " + method.id());
      }
      if (budget == null) {
        continue;
      }
      if (budget.reason().startsWith(KNOWN_CLIFF_PREFIX)) {
        knownCliffs.add(method.codeLength() + " " + method.id());
      } else if (budget.max() > FREQ_INLINE_SIZE
          && budget.min() <= FREQ_INLINE_SIZE
          && method.codeLength() <= FREQ_INLINE_SIZE) {
        staleBudgets.add(method.codeLength() + "/" + budget.max() + " " + method.id());
      }
      if (50L * (budget.max() - method.codeLength()) < budget.max()) {
        tightBudgets.add(method.codeLength() + "/" + budget.max() + " " + method.id());
      }
    }
    reporter.publishEntry(
        Map.of(
            "Unannotated hot methods within 25 bytes of FreqInlineSize", lines(nearCliff),
            "Known FreqInlineSize cliffs", lines(knownCliffs),
            "Large-method budgets now at or below FreqInlineSize", lines(staleBudgets),
            "Budgets with less than 2% headroom", lines(tightBudgets)));
  }

  /** Formats report entries one per line; report values can't be blank. */
  private static String lines(List<String> entries) {
    return entries.isEmpty() ? "none" : entries.stream().sorted().collect(Collectors.joining("\n"));
  }

  private static String hotMethodFailureMessage(List<MethodFacts> offenders) {
    StringBuilder message =
        new StringBuilder(
            "Hot-path methods grew past C2's FreqInlineSize (325 bytes of bytecode):\n\n");
    Set<String> lambdas = new TreeSet<>();
    for (MethodFacts method : offenders) {
      int size = method.codeLength();
      message.append(
          String.format(
              "  %s%n      %d bytes (%d over); a cap would be @MaxBytecodeSize(value = %d, ...)%n",
              method.id(), size, size - FREQ_INLINE_SIZE, suggestedCap(size)));
      if (method.name().startsWith("lambda$")) {
        lambdas.add(method.id());
      }
    }
    message.append(
        """

        C2 never inlines a callee over 325 bytes at a hot call site ("hot method too big"), so
        every caller pays a full call and loses optimizations across it. For each method, do one
        of:
          1. Outline cold branches into private helpers, keeping this method a small dispatcher
             (examples: RejectPrefilter.CharClass.canReject and Matcher.matchesImpl).
          2. If it is a loop root or per-operation entry meant to be compiled on its own, declare
             a cap:
               @MaxBytecodeSize(value = <cap>, reason = "Loop root: <caller>; <evidence>")
          3. If it never runs per character, candidate or match (setup, cache miss, diagnostics):
               @ColdPath("<why>")
        """);
    if (!lambdas.isEmpty()) {
      message.append(
          "Lambda bodies can't be annotated; extract them into named methods first: "
              + lambdas
              + "\n");
    }
    message.append(
        "Re-check with: mvn -pl safere test -Dtest=BytecodeBudgetTest"
            + " -Dsurefire.failIfNoSpecifiedTests=false\n");
    return message.toString();
  }

  /** About 10% of headroom, rounded up to a multiple of 10 bytes. */
  private static int suggestedCap(int size) {
    return (size + size / 10 + 9) / 10 * 10;
  }

  private static List<MethodFacts> scan() {
    List<MethodFacts> methods = new ArrayList<>();
    for (ClassReader reader : ClassFileFacts.allClasses()) {
      methods.addAll(methodFacts(reader));
    }
    return List.copyOf(methods);
  }

  /** Returns the facts about the methods with code in one class. */
  private static List<MethodFacts> methodFacts(ClassReader reader) {
    Map<String, Integer> codeLengths = ClassFileFacts.codeLengths(reader);
    String owner = reader.getClassName();
    List<MethodFacts> methods = new ArrayList<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          String nestHost = owner;
          boolean classCold;

          @Override
          public void visitNestHost(String host) {
            nestHost = host;
          }

          @Override
          public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
            if (annotation.equals(COLD)) {
              classCold = true;
            }
            return null;
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            Integer codeLength = codeLengths.get(name + descriptor);
            if (codeLength == null) {
              return null;
            }
            return new MethodAnnotations() {
              @Override
              public void visitEnd() {
                methods.add(
                    new MethodFacts(
                        owner,
                        nestHost,
                        name,
                        descriptor,
                        access,
                        codeLength,
                        budget,
                        watch,
                        coldReason,
                        classCold));
              }
            };
          }
        },
        ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return methods;
  }

  /** Collects one method's size annotations. */
  private static class MethodAnnotations extends MethodVisitor {
    Budget budget;
    Watch watch;
    String coldReason;

    MethodAnnotations() {
      super(Opcodes.ASM9);
    }

    @Override
    public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
      if (annotation.equals(MAX)) {
        return new AnnotationVisitor(Opcodes.ASM9) {
          int max = -1;
          int min = 0;
          String reason = "";

          @Override
          public void visit(String element, Object value) {
            switch (element) {
              case "value" -> max = (Integer) value;
              case "min" -> min = (Integer) value;
              case "reason" -> reason = (String) value;
              default -> throw new AssertionError(element);
            }
          }

          @Override
          public void visitEnd() {
            budget = new Budget(max, min, reason);
          }
        };
      }
      if (annotation.equals(WATCH)) {
        return new AnnotationVisitor(Opcodes.ASM9) {
          WatchBytecodeSize.Cliff cliff;
          String reason = "";

          @Override
          public void visitEnum(String element, String descriptor, String value) {
            if (!element.equals("value")) {
              throw new AssertionError(element);
            }
            cliff = WatchBytecodeSize.Cliff.valueOf(value);
          }

          @Override
          public void visit(String element, Object value) {
            if (!element.equals("reason")) {
              throw new AssertionError(element);
            }
            reason = (String) value;
          }

          @Override
          public void visitEnd() {
            watch = new Watch(cliff, reason);
          }
        };
      }
      if (annotation.equals(COLD)) {
        return new AnnotationVisitor(Opcodes.ASM9) {
          @Override
          public void visit(String element, Object value) {
            if (!element.equals("value")) {
              throw new AssertionError(element);
            }
            coldReason = (String) value;
          }
        };
      }
      return null;
    }
  }
}

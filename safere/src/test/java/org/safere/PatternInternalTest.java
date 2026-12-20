// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests for package-private {@link Pattern} metadata. */
@DisabledForCrosscheck("implementation test uses package-private SafeRE internals")
class PatternInternalTest {

  @Test
  void testOnePassEligibility() {
    Pattern p1 =
        Pattern.compile(
            "\\s*[\\[\\x{FF3B}]\\s*((?:[0-9]+\\.?){3,4}(?:\\s*[,\\x{3001}]\\s*(?:[0-9]+\\.?){3,4})*)\\s*[\\]\\x{FF3D}]");
    assertThat(p1.onePass()).isNull();
    assertThat(p1.canOnePassPrimary()).isFalse();

    Pattern p2 = Pattern.compile("\\b[Ff]ormer [Cc][Ee][Oo] ([Aa]lice\\b|\\*\\*[Aa]lice\\*\\*)");
    assertThat(p2.onePass()).isNotNull();
    assertThat(p2.canOnePassPrimary()).isTrue();
    assertThat(p2.canOnePassFind()).isFalse();
    assertThat(p2.canOnePassSubmatch()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"[a-z]+ing, x running y, running", "(a?)+b, xxaab, aab"})
  void concurrentFirstUseSharesReverseDfaProgram(String regex, String input, String match)
      throws Exception {
    Pattern pattern = Pattern.compile(regex);

    int workers = 32;
    CyclicBarrier start = new CyclicBarrier(workers);
    var futures = new ArrayList<Future<List<Object>>>();
    try (var executor = Executors.newFixedThreadPool(workers)) {
      for (int worker = 0; worker < workers; worker++) {
        futures.add(
            executor.submit(() -> {
              start.await();
              Prog reverseDfaProg = pattern.flatReverseDfaProg();
              Matcher matcher = pattern.matcher(input);
              assertThat(matcher.find()).isTrue();
              assertThat(matcher.group()).isEqualTo(match);
              return List.of(reverseDfaProg, pattern.reverseDfaSetup());
            }));
      }
      List<Object> shared = futures.getFirst().get();
      for (Future<List<Object>> future : futures) {
        List<Object> artifacts = future.get();
        for (int i = 0; i < shared.size(); i++) {
          assertThat(artifacts.get(i)).isSameAs(shared.get(i));
        }
      }
    }
  }

  @Test
  @Timeout(10)
  void reverseDfaPreparationWaitsForInitializationLock() throws Exception {
    Pattern pattern = Pattern.compile("((a?)+){2}b");
    AtomicInteger sourceReads = new AtomicInteger();
    Supplier<Regexp> astSupplier =
        () -> {
          sourceReads.incrementAndGet();
          return pattern.ast();
        };

    FutureTask<Prog> result =
        new FutureTask<>(() -> pattern.flatReverseDfaProgForTesting(astSupplier));
    Thread worker = new Thread(result);
    try {
      synchronized (pattern) {
        worker.start();
        while (worker.isAlive() && worker.getState() != Thread.State.BLOCKED) {
          Thread.sleep(1);
        }
        assertThat(worker.getState()).isEqualTo(Thread.State.BLOCKED);
        assertThat(sourceReads.get()).isZero();
      }
      assertThat(result.get()).isNotNull();
      assertThat(sourceReads.get()).isEqualTo(1);
    } finally {
      worker.join();
    }
  }

  @Test
  void failedReverseDfaCompilationIsMemoized() throws Exception {
    Pattern pattern =
        Pattern.compile("[a-z]+b", 0, EnginePathOptions.builder().startRegister(false).build());
    Regexp oversized =
        Regexp.repeat(
            Parser.parse("[ab]{1000}", ParseFlags.LIKE_PERL), ParseFlags.LIKE_PERL, 1001, 1001);
    assertThat(Compiler.prepare(oversized)).isNotNull();
    AtomicInteger sourceReads = new AtomicInteger();
    // Supply an over-limit repeat so lazy reverse compilation fails.
    Supplier<Regexp> oversizedSupplier =
        () -> {
          sourceReads.incrementAndGet();
          return oversized;
        };

    assertThat(pattern.flatReverseDfaProgForTesting(oversizedSupplier)).isNull();
    int readsAfterFirstAttempt = sourceReads.get();
    assertThat(readsAfterFirstAttempt).isEqualTo(1);

    assertThat(pattern.flatReverseDfaProg()).isNull();
    assertThat(pattern.flatReverseDfaProgForTesting(oversizedSupplier)).isNull();
    assertThat(pattern.reverseDfaSetup()).isNull();
    assertThat(pattern.reverseDfa()).isNull();
    assertThat(sourceReads.get()).isEqualTo(readsAfterFirstAttempt);

    // Unanchored find still succeeds via exact-engine fallback without retrying reverse compile.
    Matcher matcher = pattern.matcher("123ab456");
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo("ab");
    assertThat(sourceReads.get()).isEqualTo(readsAfterFirstAttempt);

    // Concurrent calls after failure also reuse the memoized result without recompiling.
    int workers = 8;
    CyclicBarrier start = new CyclicBarrier(workers);
    var futures = new ArrayList<Future<Prog>>();
    try (var executor = Executors.newFixedThreadPool(workers)) {
      for (int worker = 0; worker < workers; worker++) {
        futures.add(
            executor.submit(() -> {
              start.await();
              return pattern.flatReverseDfaProg();
            }));
      }
      for (Future<Prog> future : futures) {
        assertThat(future.get()).isNull();
      }
    }
    assertThat(sourceReads.get()).isEqualTo(readsAfterFirstAttempt);
  }

  @Test
  void doesNotRetainAstFieldAfterConstruction() {
    for (Field declared : Pattern.class.getDeclaredFields()) {
      assertThat(declared.getType()).as(declared.getName()).isNotEqualTo(Regexp.class);
    }
    Pattern pattern = Pattern.compile("[a-z]+b", Pattern.CASE_INSENSITIVE);
    Regexp first = pattern.ast();
    Regexp second = pattern.ast();
    assertThat(first).isNotSameAs(second);
    assertThat(first.toString()).isEqualTo(second.toString());
  }

  @Test
  void doesNotRetainMultiAnchorFieldAfterConstruction() {
    for (Field declared : Pattern.class.getDeclaredFields()) {
      assertThat(declared.getType())
          .as(declared.getName())
          .isNotEqualTo(MultiAnchorDescriptor.class);
    }
    Pattern pattern =
        Pattern.compile("alpha|bravo|charlie|delta|echo|foxtrot|golf|hotel|india|juliet");
    MultiAnchorDescriptor first = pattern.multiAnchor();
    MultiAnchorDescriptor second = pattern.multiAnchor();
    assertThat(first).isNotSameAs(second);
    assertThat(first).usingRecursiveComparison().isEqualTo(second);
    assertThat(pattern.startPlan()).usingRecursiveComparison().isEqualTo(first.startPlan());
    assertThat(pattern.rejectPlan()).usingRecursiveComparison().isEqualTo(first.rejectPlan());
  }

  @Test
  void charClassScanInfoAndMatchInfoShareProgRangeArrays() {
    for (String regex : List.of("\\p{L}+", "(?U)\\b\\w+\\b", "(?U)\\b\\w{12,}\\b")) {
      Pattern pattern = Pattern.compile(regex);
      int[] progRanges = firstCharClassRanges(pattern.prog());
      int[] snapshot = progRanges.clone();
      CharClassScanInfo prefix = pattern.charClassPrefix();
      assertThat(prefix).as(regex).isNotNull();
      assertThat(prefix.ranges()).as(regex).isSameAs(progRanges);
      if (regex.equals("\\p{L}+")) {
        Pattern.CharClassMatchInfo matchInfo = pattern.matchDescriptor().charClassMatch();
        assertThat(matchInfo).isNotNull();
        assertThat(matchInfo.ranges()).isSameAs(progRanges);
      }

      String input = "  abcdefghijklm \u043f\u0440\u0438\u0432\u0435\u0442  ";
      assertThat(pattern.matcher(input).find()).isTrue();
      assertThat(pattern.matcher("\u043f\u0440\u0438\u0432\u0435\u0442").matches())
          .isEqualTo(!regex.contains("{12,}"));
      assertThat(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))).find()).isTrue();
      assertThat(pattern.flatReverseDfaProg()).isNotNull();
      assertThat(progRanges).isEqualTo(snapshot);
    }

    // Nullable single-class repetition has no charClassPrefix, so extractCharClassMatch builds
    // CharClassMatchInfo directly from CharClass and should still share Prog's flatRanges array.
    Pattern nullableUnicode = Pattern.compile("\\p{L}*");
    int[] nullableProgRanges = firstCharClassRanges(nullableUnicode.prog());
    int[] nullableSnapshot = nullableProgRanges.clone();
    assertThat(nullableUnicode.charClassPrefix()).isNull();
    Pattern.CharClassMatchInfo nullableMatch = nullableUnicode.matchDescriptor().charClassMatch();
    assertThat(nullableMatch).isNotNull();
    assertThat(nullableMatch.ranges()).isSameAs(nullableProgRanges);
    assertThat(nullableUnicode.matcher("").matches()).isTrue();
    assertThat(nullableUnicode.matcher("\u00e9t\u00e9").matches()).isTrue();
    assertThat(nullableUnicode.matcher("\u00e9t\u00e91").matches()).isFalse();
    assertThat(nullableProgRanges).isEqualTo(nullableSnapshot);
  }

  private static int[] firstCharClassRanges(Prog prog) {
    for (int i = 0; i < prog.size(); i++) {
      if (prog.op(i) == InstOp.CHAR_CLASS) {
        return prog.charClassRanges(i);
      }
    }
    throw new AssertionError("No CHAR_CLASS instruction in prog: " + prog.dump());
  }

  private static Stream<Arguments> reverseDfaFlagParityCases() {
    return Stream.of(
        Arguments.of("[a-z]+b", Pattern.CASE_INSENSITIVE, "123 XYZB 456", "XYZB"),
        Arguments.of("a+\u043f", Pattern.CASE_INSENSITIVE, "123 AA\u041f AA\u043f 456", "AA\u043f"),
        Arguments.of("(a?)+b", Pattern.CASE_INSENSITIVE, "123 AAB 456", "AAB"),
        Arguments.of(
            "(?i)\u043f\u0440\u0438+",
            Pattern.UNICODE_CASE,
            "123 \u041f\u0420\u0418\u0418!",
            "\u041f\u0420\u0418\u0418"),
        Arguments.of(
            "\u043f\u0440\u0438+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE,
            "123 \u041f\u0420\u0418\u0418!",
            "\u041f\u0420\u0418\u0418"),
        Arguments.of(
            "\\w+",
            Pattern.UNICODE_CHARACTER_CLASS,
            "!! \u043f\u0440\u0438\u0432\u0435\u0442 !!",
            "\u043f\u0440\u0438\u0432\u0435\u0442"),
        Arguments.of(
            "\\w+\\u00e9",
            Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE,
            "!! \u0430\u0431\u00c9 !!",
            "\u0430\u0431\u00c9"),
        Arguments.of("[a-z]+ # match word\n  b", Pattern.COMMENTS, "123 xyxb 456", "xyxb"),
        Arguments.of("a.+b", Pattern.DOTALL, "xa1\n2by", "a1\n2b"),
        Arguments.of("^[a-z]+b$", Pattern.MULTILINE, "123\nxyb\n456", "xyb"),
        Arguments.of("[a-z]+b", Pattern.LITERAL, "xx [a-z]+b yy", "[a-z]+b"),
        Arguments.of(
            "^[a-z]+b$", Pattern.MULTILINE | Pattern.UNIX_LINES, "foo\rbarb\nbazb\n", "bazb"),
        Arguments.of("(a*)*\\s* # ri comment\n  =", Pattern.COMMENTS, "123 aaa =456", "aaa ="),
        Arguments.of(
            "^ [a-z]+ . b $ # combined\n",
            Pattern.CASE_INSENSITIVE
                | Pattern.COMMENTS
                | Pattern.DOTALL
                | Pattern.MULTILINE
                | Pattern.UNIX_LINES,
            "123\nXY\nB\n456",
            "XY\nB"),
        Arguments.of("(?i)[a-z]+b", 0, "123 XYZB 456", "XYZB"),
        Arguments.of("(?m)^[a-z]+b$", 0, "123\nxyb\n456", "xyb"),
        Arguments.of("(?s)a.+b", 0, "xa1\n2by", "a1\n2b"),
        Arguments.of(
            "(?u)\u043f\u0440\u0438+",
            Pattern.CASE_INSENSITIVE,
            "123 \u041f\u0420\u0418\u0418!",
            "\u041f\u0420\u0418\u0418"),
        Arguments.of(
            "(?U)\\w+",
            0,
            "!! \u043f\u0440\u0438\u0432\u0435\u0442 !!",
            "\u043f\u0440\u0438\u0432\u0435\u0442"),
        Arguments.of("(?x)[a-z]+ # match word\n  b", 0, "123 xyxb 456", "xyxb"));
  }

  @ParameterizedTest
  @MethodSource("reverseDfaFlagParityCases")
  void lazyReverseDfaAndAnalysisReparsePreservesFlagsAndSerialization(
      String regex, int flags, String input, String expectedMatch) throws Exception {
    EnginePathOptions noStartRegister = EnginePathOptions.builder().startRegister(false).build();
    Pattern pattern = Pattern.compile(regex, flags, noStartRegister);

    int parseFlags = Pattern.toParseFlags(Pattern.effectiveFlags(flags));
    Compiler.Prepared prepared = Compiler.prepare(Parser.parse(regex, parseFlags));
    Prog expectedGraph = Compiler.compile(prepared, true);
    if (expectedGraph.numLoopRegs() > 0) {
      expectedGraph = Compiler.compileForDfa(prepared, true);
    }
    Prog expectedReverse = expectedGraph.flattenedCopy();

    Prog actualReverse = pattern.flatReverseDfaProg();
    assertThat(actualReverse).isNotNull();
    assertThat(actualReverse.dump()).isEqualTo(expectedReverse.dump());

    Matcher matcher = pattern.matcher(input);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.group()).isEqualTo(expectedMatch);

    Pattern publicPattern = Pattern.compile(regex, flags);
    MultiAnchorDescriptor compiledMultiAnchor =
        MultiAnchorCompiler.compile(
            prepared.simplifiedSource(),
            Pattern.effectiveFlags(flags),
            publicPattern.prog().hasWordBoundary());
    MultiAnchorDescriptor expectedMultiAnchor =
        compiledMultiAnchor != null ? compiledMultiAnchor : MultiAnchorDescriptor.NONE;
    assertThat(publicPattern.multiAnchor())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor);
    assertThat(publicPattern.startPlan())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor.startPlan());
    assertThat(publicPattern.rejectPlan())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor.rejectPlan());

    PatternAnalysis originalAnalysis = publicPattern.analysis();
    Pattern roundTripped = roundTripSerialize(publicPattern);
    assertThat(roundTripped.flags()).isEqualTo(publicPattern.flags());
    assertThat(roundTripped.flatReverseDfaProg().dump()).isEqualTo(expectedReverse.dump());
    assertThat(roundTripped.analysis()).isEqualTo(originalAnalysis);
    assertThat(roundTripped.multiAnchor())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor);
    assertThat(roundTripped.startPlan())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor.startPlan());
    assertThat(roundTripped.rejectPlan())
        .usingRecursiveComparison()
        .isEqualTo(expectedMultiAnchor.rejectPlan());
    ReverseInnerSearch.Analysis origRi = publicPattern.reverseInnerAnalysis();
    ReverseInnerSearch.Analysis rtRi = roundTripped.reverseInnerAnalysis();
    if (regex.contains("ri comment")) {
      assertThat(origRi.rejection()).isNull();
      assertThat(origRi.literal()).isEqualTo("=");
    }
    assertThat(rtRi.rejection()).isEqualTo(origRi.rejection());
    assertThat(rtRi.startPlanKind()).isEqualTo(origRi.startPlanKind());
    assertThat(rtRi.literal()).isEqualTo(origRi.literal());
    assertThat(rtRi.mode()).isEqualTo(origRi.mode());
    assertThat(rtRi.walkMin()).isEqualTo(origRi.walkMin());
    assertThat(rtRi.walkMax()).isEqualTo(origRi.walkMax());
    assertThat(rtRi.prefixAssertion()).isEqualTo(origRi.prefixAssertion());
    assertThat(rtRi.search() != null).isEqualTo(origRi.search() != null);
    Matcher rtMatcher = roundTripped.matcher(input);
    assertThat(rtMatcher.find()).isTrue();
    assertThat(rtMatcher.group()).isEqualTo(expectedMatch);
  }

  @Test
  void throwingAstSupplierLeavesReverseDfaUnpreparedForRetry() {
    Pattern pattern = Pattern.compile("[a-z]+b");
    RuntimeException boom = new IllegalStateException("boom");
    assertThatThrownBy(() ->
            pattern.flatReverseDfaProgForTesting(() -> {
              throw boom;
            }))
        .isSameAs(boom);
    assertThat(pattern.flatReverseDfaProg()).isNotNull();
  }

  private static Pattern roundTripSerialize(Pattern pattern) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(pattern);
    }
    try (ObjectInputStream in =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return (Pattern) in.readObject();
    }
  }

  @Test
  void onePassIsBuiltOnFirstUseWhenOnlyMatchesCanUseIt() {
    Pattern pattern = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    assertThat(pattern.onePassAnalyzed()).isFalse();

    assertThat(pattern.matcher("on 2026-10-06").find()).isTrue();
    assertThat(pattern.onePassAnalyzed()).isFalse();

    assertThat(pattern.matcher("2026-10-06").matches()).isTrue();
    assertThat(pattern.onePassAnalyzed()).isTrue();
    assertThat(pattern.canOnePassPrimary()).isTrue();
  }

  @Test
  void onePassIsBuiltOnFirstRelevantUseWhenFindOrCapturesCanUseIt() {
    Pattern anchored = Pattern.compile("^[a-z]+@[a-z]+\\.com");
    assertThat(anchored.onePassAnalyzed()).isFalse();
    assertThat(anchored.matcher("user@example.com").find()).isTrue();
    assertThat(anchored.onePassAnalyzed()).isTrue();

    Pattern capturing = Pattern.compile("([a-z]+)@([a-z]+)\\.com");
    assertThat(capturing.onePassAnalyzed()).isFalse();
    Matcher matcher = capturing.matcher("mail user@example.com");
    assertThat(matcher.find()).isTrue();
    assertThat(capturing.onePassAnalyzed()).isFalse();
    assertThat(matcher.group(1)).isEqualTo("user");
    assertThat(capturing.onePassAnalyzed()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "^(a|)b",
        "(a|)b",
        "^(?:a|)b",
        "^[a-z]+?b",
        "^\\d+?x",
        "^\\b{g}a+",
        "\\b{g}(a+)",
        "(\\X)"
      })
  void onePassIsNotBuiltForStaticallyIneligiblePatterns(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.onePassAnalyzed()).isFalse();
    assertThat(pattern.onePass()).isNull();
    assertThat(pattern.canOnePassPrimary()).isFalse();
    assertThat(pattern.canOnePassFind()).isFalse();
    assertThat(pattern.canOnePassSubmatch()).isFalse();
  }

  @Test
  void lazyPatternsWithoutCapturesNeverBuildOnePass() {
    Pattern pattern = Pattern.compile("^\\d+?x");
    assertThat(pattern.onePassAnalyzed()).isFalse();
    assertThat(pattern.analysis().capabilities())
        .doesNotContain(
            PatternCapability.ONE_PASS_PRIMARY, PatternCapability.ONE_PASS_CAPTURE_EXTRACTION);
    assertThat(pattern.matcher("123x").replaceAll("Y")).isEqualTo("Y");
    assertThat(pattern.onePass()).isNull();
    assertThat(pattern.canOnePassPrimary()).isFalse();
    assertThat(pattern.canOnePassFind()).isFalse();
    assertThat(pattern.canOnePassSubmatch()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<([^>]*?)>",
        "k=(\\d+?);",
        "^b*x(?:(?<retained>a)?b)*?y",
        "x(a)??b",
        "(\\w+?)\\s"
      })
  void lazyOnePassProgramsExtractCapturesButNeverMatchAsPrimary(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.onePassAnalyzed()).isFalse();
    assertThat(pattern.onePass()).isNotNull();
    assertThat(pattern.onePassAnalyzed()).isTrue();
    assertThat(pattern.canOnePassSubmatch()).isTrue();
    assertThat(pattern.canOnePassPrimary()).isFalse();
    assertThat(pattern.canOnePassFind()).isFalse();
    assertThat(pattern.preparedMatchRunner(false))
        .isNotInstanceOf(Matcher.OnePassAnchoredPreparedRunner.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"([a-z]+?)b", "(a+?)(a+)", "^(.*?)x(.*)$", "((?:a|ab)+?)c", "(a*?)*b"})
  void ambiguousLazyProgramsAreNotOnePass(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.canOnePassSubmatch()).isFalse();
    assertThat(pattern.canOnePassPrimary()).isFalse();
  }

  @Test
  void onePassIsNotBuiltWhenCaptureCountExceedsLimitOrOptionDisabled() {
    Pattern tooManyCaptures = Pattern.compile("(a)".repeat(OnePass.MAX_CAPTURE_GROUPS));
    assertThat(tooManyCaptures.onePassAnalyzed()).isFalse();
    assertThat(tooManyCaptures.onePass()).isNull();
    assertThat(tooManyCaptures.canOnePassSubmatch()).isFalse();

    Pattern disabled =
        Pattern.compile("^([a-z]+)$", 0, EnginePathOptions.builder().onePass(false).build());
    assertThat(disabled.onePassAnalyzed()).isFalse();
    assertThat(disabled.onePass()).isNull();
    assertThat(disabled.canOnePassPrimary()).isFalse();
    assertThat(disabled.canOnePassFind()).isFalse();
    assertThat(disabled.canOnePassSubmatch()).isFalse();
  }

  @Test
  void progressGuardedFiniteRepeatsUseDfaGroupZeroWithoutOnePass() {
    for (String regex : List.of("(?:a?){0,2}b", "((?:a?)?){1,3}b")) {
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.prog().numLoopRegs()).isPositive();
      assertThat(pattern.canOnePassPrimary()).isFalse();
      assertThat(pattern.canOnePassFind()).isFalse();
      assertThat(pattern.canOnePassSubmatch()).isFalse();
      assertThat(pattern.dfaGroupZeroReliable()).isTrue();
    }
  }

  @Test
  void nullableQuantifierWithoutNullableAlternationRetainsOnePassSubmatch() {
    Pattern withCapture = Pattern.compile("(a)*");
    assertThat(withCapture.onePassAnalyzed()).isFalse();
    assertThat(withCapture.canOnePassPrimary()).isFalse();
    assertThat(withCapture.canOnePassSubmatch()).isTrue();
    assertThat(withCapture.onePassAnalyzed()).isTrue();

    Pattern withoutCapture = Pattern.compile("^a*$");
    assertThat(withoutCapture.canOnePassPrimary()).isFalse();
    assertThat(withoutCapture.canOnePassSubmatch()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "\\d{4}-\\d{2}-\\d{2}, 2026-10-08",
    "\\p{L}+\\s+\\p{Lu}\\p{Ll}*, john Smith",
    "apple|banana|cherry, banana"
  })
  void concurrentFirstUseSharesOnePass(String regex, String input) throws Exception {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.onePassAnalyzed()).isFalse();

    int workers = 32;
    CyclicBarrier start = new CyclicBarrier(workers);
    var futures = new ArrayList<Future<OnePass>>();
    try (var executor = Executors.newFixedThreadPool(workers)) {
      for (int worker = 0; worker < workers; worker++) {
        futures.add(
            executor.submit(() -> {
              start.await();
              OnePass onePass = pattern.onePass();
              assertThat(pattern.matcher(input).matches()).isTrue();
              assertThat(pattern.matcher(input + " tail").lookingAt()).isTrue();
              assertThat(pattern.matcher(Utf8Input.trusted(input.getBytes(UTF_8))).matches())
                  .isTrue();
              return onePass;
            }));
      }
      OnePass shared = futures.getFirst().get();
      assertThat(shared).isNotNull();
      for (Future<OnePass> future : futures) {
        assertThat(future.get()).isSameAs(shared);
      }
      assertThat(pattern.onePass()).isSameAs(shared);
    }
  }

  @Test
  void numGroupsCounting() {
    Pattern p = Pattern.compile("(a)(b)(c)");
    assertThat(p.numGroups()).isEqualTo(3);
  }

  @Test
  void numGroupsNoCaptures() {
    Pattern p = Pattern.compile("abc");
    assertThat(p.numGroups()).isZero();
  }

  @Test
  void transparentGroupsPreserveLiteralAccelerators() {
    Pattern p = Pattern.compile("(?:abcdef)");

    assertThat(p.literalMatch()).isEqualTo("abcdef");
    assertThat(p.prefix()).isEqualTo("abcdef");
  }

  @Test
  void transparentGroupsPreserveCharacterClassAccelerators() {
    Pattern p = Pattern.compile("(?:[A-Z]+)");

    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('A')).isTrue();
    assertThat(p.matchDescriptor().charClassMatch()).isNotNull();
  }

  @Test
  void textStartAnchorsPreservePrefixAccelerators() {
    assertThat(Pattern.compile("^https://.*").anchoredPrefix()).isEqualTo("https://");
    assertThat(Pattern.compile("\\Ahttps://.*").anchoredPrefix()).isEqualTo("https://");
    assertThat(Pattern.compile("\\A\\bhttps://.*").anchoredPrefix()).isEqualTo("https://");
    assertThat(Pattern.compile("(\\A)https://.*").anchoredPrefix()).isEqualTo("https://");

    CharClassScanInfo prefix = Pattern.compile("^[0-9]+").anchoredCharClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('0')).isTrue();
    assertThat(prefix.contains('9')).isTrue();
    assertThat(prefix.contains('a')).isFalse();

    for (String regex : new String[] {"\\A\\b[0-9]+", "(\\A)[0-9]+"}) {
      CharClassScanInfo separatedPrefix = Pattern.compile(regex).anchoredCharClassPrefix();
      assertThat(separatedPrefix).as(regex).isNotNull();
      assertThat(separatedPrefix.contains('0')).as(regex).isTrue();
      assertThat(separatedPrefix.contains('9')).as(regex).isTrue();
      assertThat(separatedPrefix.contains('a')).as(regex).isFalse();
    }
  }

  @Test
  void asciiPrefixScanInfoHandlesMissingAndEmptyClasses() {
    assertThat(CharClassScanInfo.fromAsciiBitmap(null)).isNull();
    assertThat(CharClassScanInfo.fromAsciiBitmap(AsciiBitmap.EMPTY)).isNull();
  }

  @Test
  void asciiPrefixScanInfoExactlyRepresentsCommonClassShapes() {
    assertAsciiScanInfo(new int[] {'x'}, new int[] {'x', 'x'});
    assertAsciiScanInfo(new int[] {'x', 'y'}, new int[] {'x', 'y'});
    assertAsciiScanInfo(new int[] {'x', 'z'}, new int[] {'x', 'x', 'z', 'z'});
    assertAsciiScanInfo(asciiRange('0', '9'), new int[] {'0', '9'});
    assertAsciiScanInfo(new int[] {'a', 'c', 'e'}, new int[] {'a', 'a', 'c', 'c', 'e', 'e'});
  }

  @Test
  void asciiPrefixScanInfoPreservesMembersAcrossBitmapBoundary() {
    CharClassScanInfo info = assertAsciiScanInfo(new int[] {62, 63, 64, 65}, new int[] {62, 65});

    assertThat(info.bitmap0()).isEqualTo((1L << 62) | (1L << 63));
    assertThat(info.bitmap1()).isEqualTo((1L << 0) | (1L << 1));
  }

  @Test
  void replacementGroupConsumptionRecordsCaptureDemand() {
    Pattern pattern = Pattern.compile("(qu|[b-df-hj-np-tv-z]*)([a-z]+)");

    pattern.matcher("the quick brown fox").replaceAll("$2$1ay");

    assertThat(pattern.innerCapturesObserved()).isTrue();
  }

  @Test
  void caseInsensitiveAsciiLiteralPreservesLiteralAccelerators() {
    Pattern p = Pattern.compile("(?i)needle");

    assertThat(p.literalMatch()).isEqualTo("needle");
    assertThat(p.prefix()).isEqualTo("needle");
    assertThat(p.prefixFoldCase()).isTrue();
  }

  @Test
  void caseInsensitiveAsciiPrefixPreservesPrefixAccelerator() {
    Pattern p = Pattern.compile("(?i)needle\\d+");

    assertThat(p.literalMatch()).isNull();
    assertThat(p.prefix()).isEqualTo("needle");
    assertThat(p.prefixFoldCase()).isTrue();
  }

  @Test
  void leadingWordBoundaryPreservesLiteralPrefixAccelerator() {
    Pattern p = Pattern.compile("\\bSCRUB:begin_strip\\b(?s:.*?)\\bSCRUB:end_strip\\b");

    assertThat(p.literalMatch()).isNull();
    assertThat(p.prefix()).isEqualTo("SCRUB:begin_strip");
  }

  @Test
  void leadingTextAnchorsDoNotExposeMovableLiteralPrefixAccelerator() {
    assertThat(Pattern.compile("^SCRUB").prefix()).isNull();
    assertThat(Pattern.compile("\\ASCRUB").prefix()).isNull();
  }

  @Test
  void alternatePrefixAcceleration() {
    Pattern p = Pattern.compile("(?:cat|dog|bird)s?");
    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('c')).isTrue();
    assertThat(prefix.contains('d')).isTrue();
    assertThat(prefix.contains('b')).isTrue();
    assertThat(prefix.contains('a')).isFalse();
  }

  @Test
  void alternatePrefixCaseInsensitiveAcceleration() {
    Pattern p = Pattern.compile("(?i)(?:cat|dog|bird)s?");
    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('c')).isTrue();
    assertThat(prefix.contains('C')).isTrue();
    assertThat(prefix.contains('d')).isTrue();
    assertThat(prefix.contains('D')).isTrue();
    assertThat(prefix.contains('b')).isTrue();
    assertThat(prefix.contains('B')).isTrue();
    assertThat(prefix.contains('a')).isFalse();
  }

  @Test
  void unicodeCharacterClassPrefixAcceleration() {
    Pattern p = Pattern.compile("[\\p{IsAlphabetic}]+");
    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.isAscii()).isFalse();
    assertThat(prefix.contains('a')).isTrue();
    assertThat(prefix.contains('Z')).isTrue();
    assertThat(prefix.contains('\u00e9')).isTrue(); // é
    assertThat(prefix.contains('\u03b1')).isTrue(); // α
    assertThat(prefix.contains('1')).isFalse();
    assertThat(prefix.contains(' ')).isFalse();
  }

  @Test
  void deeplyNestedRequiredQuantifierPrefixExtractionIsStackSafe() {
    Pattern p = Pattern.compile(nestedRequiredPlusPattern(1_000, "[ab]"));

    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('a')).isTrue();
    assertThat(prefix.contains('b')).isTrue();
    assertThat(prefix.contains('c')).isFalse();
  }

  @Test
  void deeplyNestedAlternationPrefixExtractionIsStackSafe() {
    Pattern p = Pattern.compile(nestedAlternationPattern(1_000));

    CharClassScanInfo prefix = p.charClassPrefix();
    assertThat(prefix).isNotNull();
    assertThat(prefix.contains('a')).isTrue();
    assertThat(prefix.contains('b')).isTrue();
    assertThat(prefix.contains('c')).isFalse();
  }

  @Test
  void deeplyNestedConcatPrefixExtractionIsStackSafe() {
    Pattern p = Pattern.compile(nestedPrefixConcatPattern(1_000));

    assertThat(p.prefix()).isEqualTo("foo");
  }

  @Test
  void deeplyNestedFixedOffsetWidthExtractionIsStackSafe() {
    Pattern p = Pattern.compile(nestedFixedOffsetPattern(10_000));

    assertThat(p.startPlan()).isInstanceOf(MultiAnchorDescriptor.StartPlan.FixedOffset.class);
  }

  @Test
  void largeCapturedLiteralConcatenationRecordsMaximalSuffix() {
    StringBuilder regex = new StringBuilder("[ab]");
    for (int i = 0; i < 2_000; i++) {
      regex.append("(x)");
    }

    assertThat(Pattern.compile(regex.toString()).startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> {
              assertThat(plan.fol().literal()).hasSize(2_000);
              assertThat(plan.fol().minOffset()).isEqualTo(1);
            });
  }

  @Test
  void caseInsensitiveAsciiLiteralUsesLiteralMatchMetadata() {
    Pattern p = Pattern.compile("(?i)i");

    assertThat(p.literalMatch()).isEqualTo("i");
    assertThat(p.prefix()).isEqualTo("i");
    assertThat(p.prefixFoldCase()).isTrue();
  }

  @Test
  void dotStarAroundWhitespaceRecordsRequiredWhitespaceClass() {
    Pattern p = Pattern.compile(".*\\s+.*");

    assertThat(requiredCharClass(p)).isNotNull();
  }

  @ParameterizedTest
  @CsvSource({
    "'\\d+/\\d+/\\d+',    /, 0",
    "'[A-Z]+:[0-9]+',     :, A",
    "'\\w+#[a-f0-9]{8}',  #, a"
  })
  void requiredCharacterClassPrefersTheMostSelectiveMandatoryAtom(
      String regex, char expectedMember, char expectedNonMember) {
    Pattern p = Pattern.compile(regex);

    assertThat(requiredClassContains(p, expectedMember)).isTrue();
    assertThat(requiredClassContains(p, expectedNonMember)).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "'\\d{3}/\\d{3}/\\d{4}', /, 3",
    "'[A-Z][0-9]::[a-z]+',   ::, 2",
    "'[ab][cd]-xyz',          -xyz, 2"
  })
  void fixedOffsetAsciiLiteralsAreRecorded(String regex, String literal, int offset) {
    assertThat(Pattern.compile(regex).startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> {
              assertThat(plan.fol().literal()).isEqualTo(literal);
              assertThat(plan.fol().offset()).isEqualTo(offset);
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\d+/x", "[ab](?i:x)", "literal-prefix"})
  void variableWidthUnicodeAndOrdinaryPrefixesDoNotRecordFixedOffsetLiterals(String regex) {
    assertThat(Pattern.compile(regex).startPlan())
        .isNotInstanceOf(MultiAnchorDescriptor.StartPlan.FixedOffset.class);
  }

  @Test
  void unicodeClassOffsetsAreRecordedAsNonDiscreteCodePointRanges() {
    assertThat(Pattern.compile("[αβ]/x").startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> {
              assertThat(plan.fol().minOffset()).isEqualTo(1);
              assertThat(plan.fol().maxOffset()).isEqualTo(1);
              assertThat(plan.fol().discreteOffsets()).isNull();
            });
  }

  @Test
  void discreteMultiOffsetLiteralsAreRecorded() {
    assertThat(Pattern.compile("(^|[a-z])(#!customTag)").startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> {
              assertThat(plan.fol().literal()).isEqualTo("#!customTag");
              assertThat(plan.fol().minOffset()).isZero();
              assertThat(plan.fol().maxOffset()).isEqualTo(1);
              assertThat(plan.fol().discreteOffsets()).containsExactly(0, 1);
            });
  }

  @Test
  void boundedRangeOffsetLiteralsAreRecorded() {
    assertThat(Pattern.compile("\\s{0,8}renderElement\\(").startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> {
              assertThat(plan.fol().literal()).isEqualTo("renderElement(");
              assertThat(plan.fol().minOffset()).isEqualTo(0);
              assertThat(plan.fol().maxOffset()).isEqualTo(8);
            });
  }

  @ParameterizedTest
  @CsvSource({
    "'.*(x|y).*',             xy, az",
    "'.*(?:m|n).*',           mn, xz",
    "'.*([0-2]|[7-9]).*',     08, 56",
    "'.*((?:α|β))+.*',        αβ, γδ",
    "'.*(?:ab|cd).*',         ac, bd"
  })
  void mandatoryAlternativesRecordTheirRequiredCharacterUnion(
      String regex, String members, String nonMembers) {
    Pattern p = Pattern.compile(regex);

    assertThat(requiredCharClass(p)).isNotNull();
    members
        .codePoints()
        .forEach(codePoint -> assertThat(requiredClassContains(p, codePoint)).isTrue());
    nonMembers
        .codePoints()
        .forEach(codePoint -> assertThat(requiredClassContains(p, codePoint)).isFalse());
  }

  @ParameterizedTest
  @ValueSource(strings = {".*(x|).*", ".*(?:x|y)?.*", ".*(?:x|y){0,3}.*", ".*(?:x|y|.*).*"})
  void nullableAlternativesDoNotRecordRequiredCharacterClasses(String regex) {
    assertThat(requiredCharClass(Pattern.compile(regex))).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "'.*coolfunctionname.*',       coolfunctionname",
    "'.*(needle).*',               needle",
    "'(?:ab)+.*',                  ab",
    "'.*short.*much-longer.*',     much-longer",
    "'.*前置.*かなり長い必要語.*', かなり長い必要語"
  })
  void mandatoryCaseSensitiveLiteralsAreRecorded(String regex, String expected) {
    assertThat(requiredLiteral(Pattern.compile(regex))).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".*(?:needle)?.*",
        "(?i).*needle.*",
        ".*(?:needle|thread).*",
        ".*(?:needle){0,2}.*",
        "needle.*"
      })
  void optionalCaseInsensitiveAndAlreadyPrefixedLiteralsAreNotRecorded(String regex) {
    assertThat(requiredLiteral(Pattern.compile(regex))).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "'.*\\.json$',                         .json,                        false",
    "'(?i).*\\.json$',                     .json,                        true",
    "'.*report_2026\\.log$',               report_2026.log,              false",
    "'.*(foo)(bar)$',                      foobar,                       false",
    "'[ -~]*ABCDEFGHIJKLMNOPQRSTUVWXYZ$',  ABCDEFGHIJKLMNOPQRSTUVWXYZ,   false",
    "'.*test\\z',                          test,                         false",
    "'.*(?i:test)\\z',                     test,                         true"
  })
  void endAnchoredLiteralSuffixIsRecorded(String regex, String expected, boolean foldCase) {
    Pattern.SuffixInfo info = endAnchoredSuffix(Pattern.compile(regex));
    assertThat(info.suffix()).isEqualTo(expected);
    assertThat(info.foldCase()).isEqualTo(foldCase);
  }

  @ParameterizedTest
  @ValueSource(strings = {".*", ".*json", "(?m).*\\.json$"})
  void unanchoredOrMultilineDollarDoNotRecordEndAnchoredSuffix(String regex) {
    assertThat(endAnchoredSuffix(Pattern.compile(regex))).isNull();
  }

  @Test
  void endAnchoredSuffixRejectsUtf8Input() {
    Pattern p = Pattern.compile(".*\\.json$");
    assertThat(p.find(Utf8Input.trusted("config.json".getBytes(UTF_8)))).isTrue();
    assertThat(p.find(Utf8Input.trusted("config.yaml".getBytes(UTF_8)))).isFalse();
  }

  @Test
  void disjointRequiredLiteralsAreRecordedForAlternations() {
    Pattern p = Pattern.compile(".*(?:apple|banana|cherry).*");
    assertThat(findRejectPlan(p, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(
            plan -> assertThat(plan.literals()).containsExactly("apple", "banana", "cherry"));
    assertThat(requiredLiteral(p)).isNull();

    Pattern p2 = Pattern.compile("(foo.*|bar.*|baz.*)");
    assertThat(findRejectPlan(p2, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan -> assertThat(plan.literals()).containsExactly("foo", "bar", "baz"));

    Pattern p3 = Pattern.compile("(?:\\bfirstToken\\b|\\bsecondToken\\b)");
    assertThat(findRejectPlan(p3, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(
            plan -> assertThat(plan.literals()).containsExactly("firstToken", "secondToken"));
  }

  @Test
  void disjointRequiredLiteralsSubsumptionMinimization() {
    // pineapple contains apple, so pineapple is pruned and apple + banana are required.
    Pattern p1 = Pattern.compile(".*(?:apple|pineapple|banana).*");
    assertThat(findRejectPlan(p1, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan -> assertThat(plan.literals()).containsExactly("apple", "banana"));

    // prefix_foo contains foo, bar_baz contains baz
    Pattern p2 = Pattern.compile(".*(?:prefix_foo|foo|bar_baz|baz).*");
    assertThat(findRejectPlan(p2, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan -> assertThat(plan.literals()).containsExactly("foo", "baz"));

    // https contains http, ftp is distinct
    Pattern p3 = Pattern.compile(".*(?:http|https|ftp).*");
    assertThat(findRejectPlan(p3, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan -> assertThat(plan.literals()).containsExactly("http", "ftp"));

    // A lone surrogate is not a code-point substring of a supplementary character.
    Pattern p4 = Pattern.compile("(?:a\uD83D|za\uD83D\uDE00|banana)");
    assertThat(findRejectPlan(p4, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan ->
            assertThat(plan.literals()).containsExactly("a\uD83D", "za\uD83D\uDE00", "banana"));
  }

  @Test
  void tooManyRawDisjointLiteralsAreRejectedBeforeMinimization() {
    StringBuilder regex = new StringBuilder("(?:banana");
    for (int i = 0; i < 16; i++) {
      regex.append('|').append("x".repeat(i)).append("apple");
    }
    regex.append(')');

    assertThat(
            findRejectPlan(
                Pattern.compile(regex.toString()),
                MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNull();
  }

  @Test
  void disjointRequiredLiteralCountIsBoundedByMeasuredCrossover() {
    assertThat(
            findRejectPlan(
                Pattern.compile("(?:apple|banana|cherry|orange)\\d"),
                MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNotNull()
        .satisfies(plan ->
            assertThat(plan.literals()).containsExactly("apple", "banana", "cherry", "orange"));
    assertThat(
            findRejectPlan(
                Pattern.compile("(?:apple|banana|cherry|orange|papaya)\\d"),
                MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
        .isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".*(?:apple|banana)?.*",
        ".*(?:apple|.*).*",
        ".*(?:apple|a).*",
        "(?i).*(?:apple|banana).*"
      })
  void invalidOrNullableAlternationsDoNotRecordDisjointLiterals(String regex) {
    Pattern p = Pattern.compile(regex);
    if (p.prefix() == null && requiredLiteral(p) == null) {
      assertThat(findRejectPlan(p, MultiAnchorDescriptor.RejectPlan.DisjointLiterals.class))
          .isNull();
    }
  }

  @Test
  void boundaryPrefixedLiteralRecordsRequiredClass() {
    Pattern p = Pattern.compile("\\b{g}z");

    assertThat(requiredCharClass(p)).isNotNull();
  }

  @Test
  void pureNullablePatternsDoNotRecordRequiredCharacterClasses() {
    Pattern p = Pattern.compile(".*");

    assertThat(requiredCharClass(p)).isNull();
  }

  @SuppressWarnings("unchecked")
  private static <T extends MultiAnchorDescriptor.RejectPlan> T findRejectPlan(
      Pattern p, Class<T> clazz) {
    if (clazz.isInstance(p.rejectPlan())) {
      return (T) p.rejectPlan();
    }
    if (p.rejectPlan() instanceof MultiAnchorDescriptor.RejectPlan.Composite comp) {
      for (MultiAnchorDescriptor.RejectPlan plan : comp.plans()) {
        if (clazz.isInstance(plan)) {
          return (T) plan;
        }
      }
    }
    return null;
  }

  private static CharClassScanInfo requiredCharClass(Pattern p) {
    MultiAnchorDescriptor.RejectPlan.RequiredCharClass cc =
        findRejectPlan(p, MultiAnchorDescriptor.RejectPlan.RequiredCharClass.class);
    return cc != null ? cc.scanInfo() : null;
  }

  private static Pattern.SuffixInfo endAnchoredSuffix(Pattern p) {
    MultiAnchorDescriptor.RejectPlan.EndAnchoredSuffix s =
        findRejectPlan(p, MultiAnchorDescriptor.RejectPlan.EndAnchoredSuffix.class);
    return s != null ? s.suffix() : null;
  }

  private static String requiredLiteral(Pattern p) {
    MultiAnchorDescriptor.RejectPlan.RequiredLiteral lit =
        findRejectPlan(p, MultiAnchorDescriptor.RejectPlan.RequiredLiteral.class);
    return lit != null ? lit.literal() : null;
  }

  private static boolean requiredClassContains(Pattern pattern, int codePoint) {
    CharClassScanInfo info = requiredCharClass(pattern);
    return info != null
        && InputScanner.classContains(info.ranges(), info.bitmap0(), info.bitmap1(), codePoint);
  }

  private static CharClassScanInfo assertAsciiScanInfo(int[] members, int[] expectedRanges) {
    AsciiBitmap.Builder builder = new AsciiBitmap.Builder();
    for (int member : members) {
      builder.add(member);
    }
    AsciiBitmap asciiClass = builder.build();

    CharClassScanInfo info = CharClassScanInfo.fromAsciiBitmap(asciiClass);

    assertThat(info).isNotNull();
    assertThat(info.ranges()).containsExactly(expectedRanges);
    for (int codePoint = 0; codePoint < 128; codePoint++) {
      assertThat(
              InputScanner.classContains(info.ranges(), info.bitmap0(), info.bitmap1(), codePoint))
          .as("ASCII member %s", codePoint)
          .isEqualTo(asciiClass.containsAscii(codePoint));
    }
    return info;
  }

  private static int[] asciiRange(int low, int high) {
    int[] members = new int[high - low + 1];
    for (int index = 0; index < members.length; index++) {
      members[index] = low + index;
    }
    return members;
  }

  @ParameterizedTest(name = "compile(\"{0}\").numGroups() == {1}")
  @CsvSource({
    "'',         0",
    "'.*',        0",
    "'abba',      0",
    "'ab(b)a',    1",
    "'ab(.*)a',   1",
    "'(.*)ab(.*)a',  2",
    "'(.*)(ab)(.*)a', 3",
    "'(.*)((a)b)(.*)a', 4",
    "'(.*)(\\(ab)(.*)a', 3",
    "'(.*)(\\(a\\)b)(.*)a', 3",
  })
  void numGroups(String pattern, int expected) {
    assertThat(Pattern.compile(pattern).numGroups()).isEqualTo(expected);
  }

  private static String nestedRequiredPlusPattern(int depth, String atom) {
    StringBuilder regex = new StringBuilder(depth * 5 + atom.length());
    for (int i = 0; i < depth; i++) {
      regex.append("(?:");
    }
    regex.append(atom);
    for (int i = 0; i < depth; i++) {
      regex.append(")+");
    }
    return regex.toString();
  }

  private static String nestedAlternationPattern(int depth) {
    StringBuilder regex = new StringBuilder(depth * 5 + 1);
    for (int i = 0; i < depth; i++) {
      regex.append("(?:");
    }
    regex.append('a');
    for (int i = 0; i < depth; i++) {
      regex.append("|b)");
    }
    return regex.toString();
  }

  private static String nestedPrefixConcatPattern(int depth) {
    StringBuilder regex = new StringBuilder(depth * 3 + 3);
    for (int i = 0; i < depth; i++) {
      regex.append('(');
    }
    regex.append("foo");
    for (int i = 0; i < depth; i++) {
      regex.append(")x");
    }
    return regex.toString();
  }

  private static String nestedFixedOffsetPattern(int depth) {
    StringBuilder regex = new StringBuilder(depth * 3 + 6);
    for (int i = 0; i < depth; i++) {
      regex.append('(');
    }
    regex.append("[ab]");
    for (int i = 0; i < depth; i++) {
      regex.append(")x");
    }
    regex.append("ZZ");
    return regex.toString();
  }

  @Test
  void prefixExtractionFromNestedCaptureInConcat() {
    Pattern p1 = Pattern.compile("(foo bar)baz");
    assertThat(p1.prefix()).isEqualTo("foo bar");

    Pattern p2 = Pattern.compile("(<template name>.*)");
    assertThat(p2.prefix()).isEqualTo("<template name>");

    // reproducing the actual templateTagMatch pattern structure
    Pattern p3 = Pattern.compile("(<template name>.*)([^>])");
    assertThat(p3.prefix()).isEqualTo("<template name>");
  }

  @Test
  void fixedOffsetLiteralPrefersRareTokenOverLongCommonToken() {
    // "____" has length 4 with common underscores.
    // "zq" has length 2 with rare letters 'z' and 'q'.
    Pattern pattern = Pattern.compile("[0-9]{2}____[a-z]zq[a-z]");
    assertThat(pattern.startPlan())
        .isInstanceOfSatisfying(
            MultiAnchorDescriptor.StartPlan.FixedOffset.class,
            plan -> assertThat(plan.fol().literal()).isEqualTo("zq"));
  }

  @Test
  void requiredLiteralPrefersRareToken() {
    Pattern pattern = Pattern.compile(".*(____).*?(404_ERROR).*");
    assertThat(requiredLiteral(pattern)).isEqualTo("404_ERROR");
  }

  @Test
  void requiredLiteralRetainsSelectivityFromLengthWhenCharactersAreCommon() {
    String spaces = " ".repeat(32);
    Pattern pattern = Pattern.compile(".*(" + spaces + ").*?(ee).*");

    assertThat(requiredLiteral(pattern)).isEqualTo(spaces);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?:[a&&b]\\X)|a+",
        "(?:[a&&b]\\b{g})|a+",
        "a+|(?:[a&&b]\\X)",
        "a+|(?:[a&&b]\\b{g})"
      })
  void forwardDfaSupportsProgramsAfterUnreachableGraphemeInstructionsAreRemoved(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.prog().hasGraphemeSemantics()).isTrue();
    assertThat(pattern.flatDfaProg().hasGraphemeSemantics()).isFalse();
    assertThat(pattern.forwardDfaSupported()).isTrue();
    assertThat(pattern.matcher("a".repeat(5_000)).matches()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"hello", "abab", "\u00e9t\u00e9", "a\\.b", "\\Qx+y\\E"})
  void literalPatternsShareUtf8TablesWithTheirStartAccelerator(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralPreparedRunner.class);
    assertThat(pattern.utf8StartAccelerator()).isInstanceOf(Utf8StartAccelerator.Literal.class);
    Utf8StartAccelerator.Literal start =
        (Utf8StartAccelerator.Literal) pattern.utf8StartAccelerator();
    assertThat(pattern.literalMatchUtf8()).isSameAs(start.prefixUtf8());
    assertThat(pattern.literalMatchFailure()).isSameAs(start.prefixUtf8Failure());
    assertThat(pattern.literalMatchShifts()).isSameAs(start.prefixUtf8Shifts());

    String literal = pattern.literalMatch();
    String text = "xx" + literal.substring(0, literal.length() - 1) + "#" + literal + literal;
    Utf8Matcher matcher = pattern.matcher(Utf8Input.trusted(text.getBytes(UTF_8)));
    for (int at = text.indexOf(literal);
        at >= 0;
        at = text.indexOf(literal, at + literal.length())) {
      assertThat(matcher.find()).isTrue();
      assertThat(matcher.start()).isEqualTo(text.substring(0, at).getBytes(UTF_8).length);
    }
    assertThat(matcher.find()).isFalse();
  }

  /**
   * find() of a literal pattern takes a different search for start-anchored, case-insensitive,
   * Unicode case-insensitive, region and UTF-8 input; repeated find() must agree with the JDK on
   * every one of them.
   */
  @ParameterizedTest
  @ValueSource(strings = {"needle", "^needle", "(?i)needle", "(?iu)sherlock", "\u00e9mile"})
  void literalFindAgreesWithJdkOnEveryInputKind(String regex) {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralPreparedRunner.class);
    // s folds to U+017F, so (?iu)sherlock takes the Unicode case-folding search.
    assertThat(pattern.matchDescriptor().literalUnicodeFold()).isEqualTo(regex.startsWith("(?iu)"));
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);
    String text =
        "needle xNEEDLE \u017fherlock \u00c9MILE needl\u00e9 SHERLOCK \u00e9mile Needle needle"
            + " \u00e9mil sherlock";
    for (int[] region : new int[][] {{0, text.length()}, {1, text.length()}, {7, 41}}) {
      int start = region[0];
      int end = region[1];
      List<Integer> expected = new ArrayList<>();
      java.util.regex.Matcher jdkMatcher = jdk.matcher(text).region(start, end);
      while (jdkMatcher.find()) {
        expected.add(jdkMatcher.start());
        expected.add(jdkMatcher.end());
      }
      List<Integer> actual = new ArrayList<>();
      Matcher matcher = pattern.matcher(text);
      if (start != 0 || end != text.length()) {
        matcher.region(start, end);
      }
      while (matcher.find()) {
        actual.add(matcher.start());
        actual.add(matcher.end());
      }
      assertThat(actual).as("%s in region [%d, %d)", regex, start, end).isEqualTo(expected);

      List<Integer> expectedBytes =
          expected.stream().map(i -> text.substring(0, i).getBytes(UTF_8).length).toList();
      List<Integer> actualBytes = new ArrayList<>();
      Utf8Matcher utf8Matcher = pattern.matcher(Utf8Input.trusted(text.getBytes(UTF_8)));
      if (start != 0 || end != text.length()) {
        utf8Matcher.region(
            text.substring(0, start).getBytes(UTF_8).length,
            text.substring(0, end).getBytes(UTF_8).length);
      }
      while (utf8Matcher.find()) {
        actualBytes.add(utf8Matcher.start());
        actualBytes.add(utf8Matcher.end());
      }
      assertThat(actualBytes)
          .as("%s over UTF-8 in region [%d, %d)", regex, start, end)
          .isEqualTo(expectedBytes);
    }
  }

  @Test
  void caseInsensitiveLiteralsDoNotUseTheCaseSensitiveStartLiteral() {
    Pattern pattern = Pattern.compile("(?i)hello");
    assertThat(pattern.utf8StartAccelerator()).isNotInstanceOf(Utf8StartAccelerator.Literal.class);
    assertThat(pattern.literalMatchUtf8()).isNull();
    assertThat(pattern.literalMatchFailure()).isNull();
    assertThat(pattern.literalMatchShifts()).isNull();
    assertThat(pattern.matcher(Utf8Input.trusted("say HeLLo".getBytes(UTF_8))).find()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\X|a+", "\\b{g}a+", "a+\\X"})
  void forwardDfaRejectsLiveGraphemeInstructions(String regex) {
    assertThat(Pattern.compile(regex).forwardDfaSupported()).isFalse();
  }

  @Test
  void threadCacheRebuildsAfterSoftReferenceIsCleared() throws ReflectiveOperationException {
    Pattern dfaPattern = Pattern.compile("([a-z]+)[0-9]+");
    Dfa firstDfa = dfaPattern.forwardFirstMatchDfa();
    Dfa longestDfa = dfaPattern.forwardLongestMatchDfa();
    Dfa reverseDfa = dfaPattern.reverseDfa();
    assertThat(dfaPattern.forwardFirstMatchDfa()).isSameAs(firstDfa);
    assertThat(dfaPattern.forwardLongestMatchDfa()).isSameAs(longestDfa);
    assertThat(dfaPattern.reverseDfa()).isSameAs(reverseDfa);

    clearThreadCacheReference(dfaPattern);

    assertThat(dfaPattern.cachedForwardFirstMatchDfa()).isNull();
    assertThat(dfaPattern.forwardFirstMatchDfa()).isNotNull().isNotSameAs(firstDfa);
    assertThat(dfaPattern.forwardLongestMatchDfa()).isNotNull().isNotSameAs(longestDfa);
    assertThat(dfaPattern.reverseDfa()).isNotNull().isNotSameAs(reverseDfa);
  }

  @Test
  void bitStateAndNfaCachesRebuildAfterSoftReferenceIsCleared()
      throws ReflectiveOperationException {
    Pattern bitStatePattern =
        Pattern.compile(
            "([a-z]+)([0-9]+)", 0, EnginePathOptions.builder().dfa(false).onePass(false).build());
    Pattern nfaPattern =
        Pattern.compile(
            "([a-z]+)([0-9]+)",
            0,
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build());
    for (Pattern pattern : List.of(bitStatePattern, nfaPattern)) {
      assertThat(pattern.matcher("abc123").find()).isTrue();
      clearThreadCacheReference(pattern);
      assertThat(pattern.borrowBitState()).isNull();
      assertThat(pattern.borrowNfa()).isNull();

      Matcher m = pattern.matcher("xyz789");
      assertThat(m.find()).isTrue();
      assertThat(m.group(2)).isEqualTo("789");
    }
    assertThat(bitStatePattern.borrowBitState()).isNotNull();
    assertThat(nfaPattern.borrowNfa()).isNotNull();
  }

  private static void clearThreadCacheReference(Pattern pattern)
      throws ReflectiveOperationException {
    SoftReference<?> ref = ChildLoaderPatternHolder.threadCacheReference(pattern);
    assertThat(ref).isNotNull();
    ref.clear();
  }

  @Test
  void singleThreadUseKeepsTheCacheOutOfThreadLocals() throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile("([a-z]+)[0-9]+");
    assertThat(pattern.matcher("abc123").find()).isTrue();
    assertThat(ownerThreadId(pattern)).isEqualTo(Thread.currentThread().threadId());
    assertThat(otherThreadCaches(pattern)).isNull();
    assertThat(pattern.getOrCreateThreadCache()).isSameAs(pattern.getOrCreateThreadCache());
  }

  @Test
  void firstThreadToUseThePatternOwnsTheCache() throws Exception {
    Pattern pattern = onNewThread(() -> Pattern.compile("([a-z]+)[0-9]+"));
    assertThat(ownerThreadId(pattern)).isZero();
    assertThat(pattern.matcher("abc123").find()).isTrue();
    assertThat(ownerThreadId(pattern)).isEqualTo(Thread.currentThread().threadId());
    assertThat(otherThreadCaches(pattern)).isNull();
  }

  @Test
  void otherThreadsGetTheirOwnCaches() throws Exception {
    Pattern pattern = Pattern.compile("([a-z]+)[0-9]+");
    Pattern.ThreadCache ownerCache = pattern.getOrCreateThreadCache();
    Dfa ownerDfa = pattern.forwardFirstMatchDfa();
    Object[] other =
        onNewThread(() -> {
          Pattern.ThreadCache cache = pattern.getOrCreateThreadCache();
          assertThat(pattern.getOrCreateThreadCache()).isSameAs(cache);
          return new Object[] {cache, pattern.forwardFirstMatchDfa()};
        });
    assertThat(other[0]).isNotSameAs(ownerCache);
    assertThat(other[1]).isNotNull().isNotSameAs(ownerDfa);
    assertThat(otherThreadCaches(pattern)).isNotNull();
    assertThat(pattern.getOrCreateThreadCache()).isSameAs(ownerCache);
    assertThat(pattern.forwardFirstMatchDfa()).isSameAs(ownerDfa);
  }

  @Test
  @Timeout(10)
  void concurrentFirstUseClaimsOneOwnerAndGivesEachThreadItsOwnCache() throws Exception {
    int threads = 8;
    for (int round = 0; round < 20; round++) {
      Pattern pattern = Pattern.compile("([a-z]+)[0-9]+");
      CyclicBarrier barrier = new CyclicBarrier(threads);
      var executor = Executors.newFixedThreadPool(threads);
      try {
        List<Future<Pattern.ThreadCache>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(
              executor.submit(() -> {
                barrier.await();
                Pattern.ThreadCache cache = pattern.getOrCreateThreadCache();
                assertThat(pattern.getOrCreateThreadCache()).isSameAs(cache);
                assertThat(cache.ownerThreadId).isEqualTo(Thread.currentThread().threadId());
                // The cache is stored on the path this thread is supposed to use.
                assertThat(ChildLoaderPatternHolder.threadCacheReference(pattern).get())
                    .isSameAs(cache);
                return cache;
              }));
        }
        List<Pattern.ThreadCache> caches = new ArrayList<>();
        List<Long> threadIds = new ArrayList<>();
        for (Future<Pattern.ThreadCache> future : futures) {
          Pattern.ThreadCache cache = future.get();
          caches.add(cache);
          threadIds.add(cache.ownerThreadId);
        }
        assertThat(caches).doesNotHaveDuplicates();
        assertThat(threadIds).containsOnlyOnce(ownerThreadId(pattern));
        // Exactly one thread used the owner slot; the rest went through the ThreadLocal.
        assertThat(otherThreadCaches(pattern)).isNotNull();
      } finally {
        executor.shutdownNow();
      }
    }
  }

  @Test
  void otherThreadCacheRebuildsAfterSoftReferenceIsCleared() throws Exception {
    Pattern pattern = Pattern.compile("([a-z]+)[0-9]+");
    onNewThread(() -> pattern.forwardFirstMatchDfa());
    assertThat(ownerThreadId(pattern)).isNotEqualTo(Thread.currentThread().threadId());
    Dfa firstDfa = pattern.forwardFirstMatchDfa();
    assertThat(pattern.forwardFirstMatchDfa()).isSameAs(firstDfa);

    clearThreadCacheReference(pattern);

    assertThat(pattern.cachedForwardFirstMatchDfa()).isNull();
    assertThat(pattern.forwardFirstMatchDfa()).isNotNull().isNotSameAs(firstDfa);
  }

  private static long ownerThreadId(Pattern pattern) throws ReflectiveOperationException {
    return (long) ChildLoaderPatternHolder.field("ownerThreadId").get(pattern);
  }

  private static Object otherThreadCaches(Pattern pattern) throws ReflectiveOperationException {
    return ChildLoaderPatternHolder.field("otherThreadCaches").get(pattern);
  }

  private static <T> T onNewThread(Callable<T> task) throws Exception {
    FutureTask<T> future = new FutureTask<>(task);
    Thread thread = new Thread(future);
    thread.start();
    thread.join();
    return future.get();
  }

  @Test
  @Timeout(10)
  void isolatedClassLoaderIsNotRetainedByOwnerCache() throws Exception {
    // The owner's cache is only reachable from the Pattern, so the loader can be collected without
    // clearing any soft references.
    WeakReference<ClassLoader> loaderRef = createIsolatedLoaderAndPopulateCaches(false);
    for (int i = 0; i < 50 && loaderRef.get() != null; i++) {
      System.gc();
      Thread.sleep(10);
    }
    assertThat(loaderRef.get()).isNull();
  }

  @Test
  @Timeout(10)
  void isolatedClassLoaderIsNotStronglyRetainedByThreadLocalCache() throws Exception {
    // Another thread owns the patterns, so this thread's caches are in ThreadLocals. Clears the
    // soft references explicitly: System.gc() does not clear recently used soft references, so this
    // verifies that nothing but the soft referents retains the loader.
    WeakReference<ClassLoader> loaderRef = createIsolatedLoaderAndPopulateCaches(true);
    for (int i = 0; i < 50 && loaderRef.get() != null; i++) {
      System.gc();
      Thread.sleep(10);
    }
    assertThat(loaderRef.get()).isNull();
  }

  private static WeakReference<ClassLoader> createIsolatedLoaderAndPopulateCaches(
      boolean otherThreadOwnsPatterns) throws Exception {
    URL[] urls = {
      Pattern.class.getProtectionDomain().getCodeSource().getLocation(),
      PatternInternalTest.class.getProtectionDomain().getCodeSource().getLocation(),
    };
    try (URLClassLoader loader =
        new URLClassLoader(urls, Pattern.class.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.safere.")) {
              synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                  c = findClass(name);
                }
                if (resolve) {
                  resolveClass(c);
                }
                return c;
              }
            }
            return super.loadClass(name, resolve);
          }
        }) {
      Class<?> holderClass = loader.loadClass(ChildLoaderPatternHolder.class.getName());
      assertThat(holderClass.getClassLoader()).isSameAs(loader);
      // populateThreadCaches() returns List<SoftReference<?>>.
      List<?> refs =
          (List<?>)
              holderClass
                  .getMethod("populateThreadCaches", boolean.class)
                  .invoke(null, otherThreadOwnsPatterns);
      assertThat(refs).hasSize(3);
      for (Object value : refs) {
        assertThat(value).isInstanceOf(SoftReference.class);
        SoftReference<?> ref = (SoftReference<?>) value;
        assertThat(ref.getClass().getClassLoader()).isNull();
        Object cache = ref.get();
        assertThat(cache).isNotNull();
        assertThat(cache.getClass().getClassLoader()).isSameAs(loader);
        if (otherThreadOwnsPatterns) {
          ref.clear();
        }
      }
      return new WeakReference<>(loader);
    }
  }

  public static final class ChildLoaderPatternHolder {
    private static final Pattern DFA_PATTERN = Pattern.compile("([a-z]+)[0-9]+");
    private static final Pattern BITSTATE_PATTERN =
        Pattern.compile(
            "([a-z]+)([0-9]+)", 0, EnginePathOptions.builder().dfa(false).onePass(false).build());
    private static final Pattern NFA_PATTERN =
        Pattern.compile(
            "([a-z]+)([0-9]+)",
            0,
            EnginePathOptions.builder().dfa(false).onePass(false).bitState(false).build());

    private ChildLoaderPatternHolder() {}

    public static List<SoftReference<?>> populateThreadCaches(boolean otherThreadOwnsPatterns)
        throws Exception {
      List<Pattern> patterns = List.of(DFA_PATTERN, BITSTATE_PATTERN, NFA_PATTERN);
      if (otherThreadOwnsPatterns) {
        Thread owner = new Thread(() -> patterns.forEach(Pattern::getOrCreateThreadCache));
        owner.start();
        owner.join();
      }
      if (DFA_PATTERN.forwardFirstMatchDfa() == null
          || DFA_PATTERN.forwardLongestMatchDfa() == null
          || DFA_PATTERN.reverseDfa() == null) {
        throw new AssertionError("Expected DFAs to be initialized");
      }
      if (!BITSTATE_PATTERN.matcher("abc123").find() || !NFA_PATTERN.matcher("abc123").find()) {
        throw new AssertionError("Expected matches to succeed");
      }
      List<SoftReference<?>> refs = new ArrayList<>();
      for (Pattern pattern : patterns) {
        boolean owned =
            (long) field("ownerThreadId").get(pattern) == Thread.currentThread().threadId();
        if (owned == otherThreadOwnsPatterns) {
          throw new AssertionError("Unexpected cache owner");
        }
        refs.add(threadCacheReference(pattern));
      }
      return refs;
    }

    /** Returns the current thread's cache reference for {@code pattern}, or null. */
    static SoftReference<?> threadCacheReference(Pattern pattern)
        throws ReflectiveOperationException {
      if ((long) field("ownerThreadId").get(pattern) == Thread.currentThread().threadId()) {
        return (SoftReference<?>) field("ownerCache").get(pattern);
      }
      ThreadLocal<?> caches = (ThreadLocal<?>) field("otherThreadCaches").get(pattern);
      return caches != null ? (SoftReference<?>) caches.get() : null;
    }

    static Field field(String name) throws ReflectiveOperationException {
      Field field = Pattern.class.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    }
  }
}

// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Ownership and engine preparation invariants for shared compiler preparation. */
@DisabledForCrosscheck("uses package-private compiler and engine preparation internals")
class CompilerPreparationTest {
  private static final int FLAGS = ParseFlags.LIKE_PERL;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(a){0}(b)",
        "((a){1,2})+b",
        "((a)+){2}",
        "(a?)*",
        "(?i:é𐐀)+",
        "\\b\\p{L}+\\B",
        "\\X+"
      })
  void preparationCanBeReusedWithoutMutatingSourceOrPrograms(String regex) {
    Regexp source = Parser.parse(regex, FLAGS);
    String sourceForm = source.toString();
    Compiler.Prepared prepared = Compiler.prepare(source);
    assertThat(prepared).isNotNull();
    Prog first = Compiler.compile(prepared, false);
    String instructions = first.dump();

    // Compile the other variants before reusing the same tree for the original variant.
    assertThat(Compiler.compile(prepared, true)).isNotNull();
    assertThat(Compiler.compileForDfa(prepared, false)).isNotNull();
    assertThat(Compiler.compileForDfa(prepared, true)).isNotNull();
    Prog flattened = new Prog(first);
    flattened.flatten();
    flattened.freeze();
    Prog second = Compiler.compile(prepared, false);

    assertThat(second).isNotSameAs(first);
    assertThat(second.inst(second.start())).isNotSameAs(first.inst(first.start()));
    assertThat(first.dump()).isEqualTo(instructions);
    assertThat(second.dump()).isEqualTo(instructions);
    assertThat(source.toString()).isEqualTo(sourceForm);
  }

  private static Stream<Arguments> anchors() {
    return Stream.of(
        Arguments.of("(a){0}(b)", false, false, false),
        Arguments.of("\\A(a){0}(b)", true, false, false),
        Arguments.of("(a){0}(b)\\z", false, true, false),
        Arguments.of("\\A(a){0}(b)$", true, true, true));
  }

  @ParameterizedTest
  @MethodSource("anchors")
  void variantsPreserveSourceCaptureCountAndDirectionalAnchors(
      String regex, boolean start, boolean end, boolean dollar) {
    for (boolean unixLines : new boolean[] {false, true}) {
      Compiler.Prepared prepared =
          Compiler.prepare(Parser.parse(regex, FLAGS | (unixLines ? ParseFlags.UNIX_LINES : 0)));
      for (boolean reversed : new boolean[] {true, false}) {
        for (boolean forDfa : new boolean[] {true, false}) {
          Prog prog =
              forDfa
                  ? Compiler.compileForDfa(prepared, reversed)
                  : Compiler.compile(prepared, reversed);
          assertThat(prog.numCaptures()).isEqualTo(3);
          assertThat(prog.reversed()).isEqualTo(reversed);
          assertThat(prog.anchorStart()).isEqualTo(reversed ? end : start);
          assertThat(prog.anchorEnd()).isEqualTo(reversed ? start : end);
          assertThat(prog.dollarAnchorEnd()).isEqualTo(!reversed && dollar);
          assertThat(prog.dollarAnchorUnixLines()).isEqualTo(!reversed && dollar && unixLines);
        }
      }
    }
  }

  @Test
  void captureAndDfaVariantsKeepTheirOwnLoopRegisters() {
    Compiler.Prepared prepared = Compiler.prepare(Parser.parse("(a?)*b", FLAGS));
    for (boolean reversed : new boolean[] {false, true}) {
      Prog captures = Compiler.compile(prepared, reversed);
      Prog dfa = Compiler.compileForDfa(prepared, reversed);
      assertThat(captures.numLoopRegs()).isPositive();
      assertThat(dfa.numLoopRegs()).isZero();
      assertThat(captures.numCaptures()).isEqualTo(2);
      assertThat(dfa.numCaptures()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"([0-9]{4})-[0-9]{2}", "(foo|bar|baz|quux)", "((a)+){2}b"})
  void findAndCaptureProgramsAndSetupsAreDeferredUntilFirstUse(String regex)
      throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.onePassAnalyzed()).as("onePassAnalyzed for %s", regex).isFalse();
    for (String name : new String[] {"onePassRef", "forwardDfaSetupRef", "flatProgRef"}) {
      assertThat(field(pattern, name)).as("%s for %s", name, regex).isNull();
    }
    Dfa.Setup setup = pattern.forwardDfaSetup();
    assertThat(setup).as("forwardDfaSetup for %s", regex).isNotNull();
    assertThat(field(pattern, "forwardDfaSetupRef")).isSameAs(setup);
    if (pattern.prog().numLoopRegs() == 0) {
      assertThat(field(pattern, "flatProgRef")).as("flatProgRef for %s", regex).isNotNull();
    }
    assertThat(pattern.onePassAnalyzed()).isFalse();
    OnePass onePass = pattern.onePass();
    assertThat(pattern.onePassAnalyzed()).isTrue();
    if (onePass != null) {
      assertThat(field(pattern, "onePassRef")).isSameAs(onePass);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"\\Gfoo", "\\G\\w+,", "\\G(a?)*b", "\\X", "a\\X+b", "(a?)*\\X", "\\b{g}a+"})
  void programsTheForwardDfaCannotRunSkipItsSetup(String regex)
      throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.forwardDfaSupported()).isFalse();
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();
    assertThat(field(pattern, "flatProgRef")).isNull();
    assertThat(field(pattern, "flatDfaProgRef")).isNull();
  }

  @Test
  void unsupportedReverseProbeDoesNotPrepareTheForwardDfa() throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile("\\X\\z");
    String text = "a".repeat(2048);
    Matcher matcher = pattern.matcher(text);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(text.length() - 1);
    assertThat(matcher.end()).isEqualTo(text.length());
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();
    assertThat(field(pattern, "flatProgRef")).isNull();
    assertThat(field(pattern, "reverseDfaRef")).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"(?:[a&&b]\\X)|a+", "a+|(?:[a&&b]\\b{g})"})
  void unreachableGraphemeInstructionsKeepFlatProgAndDeferSetup(String regex)
      throws ReflectiveOperationException {
    // The source program has grapheme instructions, but flattening removes them to prove DFA
    // support; the flattened program stays cached softly while the DFA setup remains deferred.
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.prog().hasGraphemeSemantics()).isTrue();
    assertThat(pattern.forwardDfaSupported()).isTrue();
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();
    Prog flat = (Prog) field(pattern, "flatProgRef");
    assertThat(flat).isNotNull();
    assertThat(flat.hasGraphemeSemantics()).isFalse();
    assertThat(pattern.forwardDfaSetup()).isNotNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"(a?)*b", "(a?){0,2}b", "(a?){1,3}b"})
  void progressChecksPrepareDfaProgAndDeferSetupWithoutOnePassAnalysis(String regex)
      throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.prog().numLoopRegs()).isPositive();
    assertThat(pattern.forwardDfaSupported()).isTrue();
    assertThat(field(pattern, "flatDfaProgRef")).isNotNull();
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();
    // OnePass does not execute progress checks and is neither analyzed eagerly nor cached.
    assertThat(pattern.onePassAnalyzed()).isFalse();
    assertThat(field(pattern, "onePassRef")).isNull();
    assertThat(pattern.onePass()).isNull();
    assertThat(pattern.onePassAnalyzed()).isTrue();
    assertThat(field(pattern, "onePassRef")).isNull();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void longLiteralAlternationPreparesForwardDfaOnlyWhenSearchNeedsIt(boolean utf8)
      throws ReflectiveOperationException {
    String literal = "ababbbaaabbbbabb".repeat(4);
    Pattern pattern = Pattern.compile(literal + "|" + "baaaabbbabaabbaa".repeat(4));
    assertThat(pattern.preparedMatchRunner(false))
        .isInstanceOf(Matcher.LiteralAlternationPreparedRunner.class);
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();

    assertThat(pattern.matcher(literal).find()).isTrue();
    assertThat(pattern.matcher("x".repeat(4_096)).find()).isFalse();
    assertThat(field(pattern, "forwardDfaSetupRef")).isNull();

    // A late hit reaches the existence DFA instead of being rejected by an earlier filter.
    String denseHit = "aabb".repeat(8_192) + literal;
    boolean found =
        utf8
            ? pattern.find(Utf8Input.trusted(denseHit.getBytes(UTF_8)))
            : pattern.asPredicate().test(denseHit);
    assertThat(found).isTrue();
    assertThat(field(pattern, "forwardDfaSetupRef")).isNotNull();
  }

  @ParameterizedTest
  @CsvSource({
    "'\\w+z', 'hello abcz', 6, 10",
    "'[a-z]+ing\\b', 'the running dog', 4, 11",
    "'\\d+\\.\\d+', 'pi is 3.14 ok', 6, 10",
    "'((a)+){2}b', 'xxaab', 2, 5"
  })
  void reverseDfaProgramIsBuiltOnFirstUse(String regex, String text, int start, int end)
      throws ReflectiveOperationException {
    // The start-register search stands in for the reverse DFA where it applies.
    Pattern pattern = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
    assertThat(pattern.canUseReverseDfa()).isTrue();
    assertReverseDfaPrepared(pattern, regex, false);

    Matcher miss = pattern.matcher("");
    assertThat(miss.find()).isFalse();
    assertThat(pattern.matcher(text).matches()).isFalse();
    assertReverseDfaPrepared(pattern, regex, false);

    Matcher matcher = pattern.matcher(text);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(start);
    assertThat(matcher.end()).isEqualTo(end);
    assertReverseDfaPrepared(pattern, regex, true);
  }

  @ParameterizedTest
  @CsvSource({
    "'\\w+z', 'hello abcz', 6, 10",
    "'[a-z]+ing\\b', 'the running dog', 4, 11",
    "'\\d+\\.\\d+', 'pi is 3.14 ok', 6, 10",
    "'((a)+){2}b', 'xxaab', 2, 5",
    "'([a-z]+)ing\\b', 'the running dog', 4, 11"
  })
  void startRegisterFindDoesNotBuildTheReverseDfaProgram(
      String regex, String text, int start, int end) throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile(regex);
    assertThat(pattern.canUseReverseDfa()).isTrue();

    Matcher matcher = pattern.matcher(text);
    assertThat(matcher.find()).isTrue();
    assertThat(matcher.start()).isEqualTo(start);
    assertThat(matcher.end()).isEqualTo(end);
    assertThat(pattern.startRegisterSearch(new Pattern.ThreadCache())).isNotNull();
    assertReverseDfaPrepared(pattern, regex, false);
    assertThat(field(pattern, "forwardDfaSetupRef")).as("forwardDfaSetup for %s", regex).isNull();
  }

  @Test
  void reverseDfaFirstUsePreservesCaptureBoundsInBothRepresentations() throws Exception {
    String regex = "([a-z]+)ing\\b";
    // The start-register search stands in for the reverse DFA where it applies.
    Pattern stringPattern = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
    Pattern utf8Pattern = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
    String input = "élan running today";

    Matcher stringMatcher = stringPattern.matcher(input);
    assertThat(stringMatcher.find()).isTrue();
    assertThat(stringMatcher.group()).isEqualTo("running");
    assertThat(stringMatcher.group(1)).isEqualTo("runn");
    assertThat(stringMatcher.start(1)).isEqualTo(5);
    assertThat(stringMatcher.end(1)).isEqualTo(9);
    assertReverseDfaPrepared(stringPattern, regex, true);

    Utf8Matcher utf8Matcher = utf8Pattern.matcher(Utf8Input.validated(input.getBytes(UTF_8)));
    assertThat(utf8Matcher.find()).isTrue();
    assertThat(utf8Matcher.start()).isEqualTo(6);
    assertThat(utf8Matcher.end()).isEqualTo(13);
    assertThat(utf8Matcher.start(1)).isEqualTo(6);
    assertThat(utf8Matcher.end(1)).isEqualTo(10);
    assertReverseDfaPrepared(utf8Pattern, regex, true);
  }

  /**
   * The {@code CompileBenchmark.compileAndFind{WordZ,Ing,Decimal}{Match,NoMatch}} workloads in
   * {@code benchmark-data.json} measure both sides of building the reverse DFA program on first
   * use: the matching inputs need it to recover the match start, and the others never reach it.
   * With the start-register search, which recovers the start in the forward pass, neither does.
   */
  @ParameterizedTest
  @CsvSource({
    "'[a-z]+z', 'hello abcz', true",
    "'[a-z]+z', 'hello world', false",
    "'[a-z]+ing\\b', 'the running dog', true",
    "'[a-z]+ing\\b', 'the dog sat', false",
    "'[0-9]+\\.[0-9]+', 'pi is 3.14 ok', true",
    "'[0-9]+\\.[0-9]+', 'pi is three', false"
  })
  void compileAndFindBenchmarkInputsCoverBothReverseDfaOutcomes(
      String regex, String text, boolean match) throws ReflectiveOperationException {
    Pattern pattern = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
    assertThat(pattern.canUseReverseDfa()).isTrue();
    assertThat(pattern.matcher(text).find()).isEqualTo(match);
    assertReverseDfaPrepared(pattern, regex, match);

    Pattern withRegister = Pattern.compile(regex);
    assertThat(withRegister.matcher(text).find()).isEqualTo(match);
    assertReverseDfaPrepared(withRegister, regex, false);
  }

  private static final EnginePathOptions WITHOUT_START_REGISTER =
      EnginePathOptions.builder().startRegister(false).build();

  private static void assertReverseDfaPrepared(Pattern pattern, String regex, boolean prepared)
      throws ReflectiveOperationException {
    assertThat(field(pattern, "reverseDfaRef") != null)
        .as("reverseDfaRef for %s", regex)
        .isEqualTo(prepared);
  }

  private static Object field(Pattern pattern, String name) throws ReflectiveOperationException {
    // Inspect fields directly: accessors would build deferred artifacts.
    Field field = Pattern.class.getDeclaredField(name);
    field.setAccessible(true);
    Object value = field.get(pattern);
    return value instanceof SoftReference<?> ref ? ref.get() : value;
  }

  @Test
  void forwardDfaSetupBelongsToTheDfaProgram() throws ReflectiveOperationException {
    Pattern loopPattern = Pattern.compile("(a?)*b");
    Prog dfa = loopPattern.flatDfaProg();
    Prog flat = loopPattern.flatProg();
    Dfa.Setup setup = loopPattern.forwardDfaSetup();
    assertThat(dfa.numLoopRegs()).isZero();
    assertThat(flat.numLoopRegs()).isPositive();
    assertThat(dfa).isNotSameAs(flat);
    assertThat(loopPattern.forwardDfaSetup()).isSameAs(setup);
    Dfa.Setup expected = Dfa.buildSetup(dfa);
    assertThat(setup.boundaries()).containsExactly(expected.boundaries());
    assertThat(setup.lowClassMap()).containsExactly(expected.lowClassMap());
    assertThat(setup.numClasses()).isEqualTo(expected.numClasses());
    assertThat(setup.splitUnicodeWordClasses()).isEqualTo(expected.splitUnicodeWordClasses());

    Pattern literalPattern = Pattern.compile("needle");
    assertThat(field(literalPattern, "flatProgRef")).isNull();
    assertThat(field(literalPattern, "flatDfaProgRef")).isNull();
    Dfa.Setup literalSetup = literalPattern.forwardDfaSetup();
    assertThat(literalSetup).isNotNull();
    assertThat(field(literalPattern, "flatDfaProgRef")).isNull();
    assertThat(field(literalPattern, "flatProgRef"))
        .isNotNull()
        .isSameAs(literalPattern.flatDfaProg());
  }

  @Test
  void reverseDfaSetupBelongsToTheDfaProgram() {
    Pattern pattern = Pattern.compile("(a?)*b");
    Prog dfa = pattern.flatReverseDfaProg();
    Dfa.Setup setup = pattern.reverseDfaSetup();
    assertThat(dfa.numLoopRegs()).isZero();
    assertThat(Compiler.compile(pattern.ast(), true).numLoopRegs()).isPositive();
    assertThat(pattern.reverseDfaSetup()).isSameAs(setup);
    Dfa.Setup expected = Dfa.buildSetup(dfa);
    assertThat(setup.boundaries()).containsExactly(expected.boundaries());
    assertThat(setup.lowClassMap()).containsExactly(expected.lowClassMap());
    assertThat(setup.numClasses()).isEqualTo(expected.numClasses());
    assertThat(setup.splitUnicodeWordClasses()).isEqualTo(expected.splitUnicodeWordClasses());
  }

  @Test
  void loopRegisterPatternsDeferFlatProgAndBuildLazilyConcurrently() throws Exception {
    String budgetExceededRegex = "(?:".repeat(25) + "a?" + "|b?)*".repeat(25) + "y";
    List<String> regexes = List.of("(a?)*b", "(?:(a?)*){20}y", budgetExceededRegex);
    List<Boolean> expectedReliable = List.of(true, true, false);
    for (int i = 0; i < regexes.size(); i++) {
      String regex = regexes.get(i);
      Pattern pattern = Pattern.compile(regex);
      assertThat(pattern.prog().numLoopRegs()).as(regex).isPositive();
      assertThat(pattern.dfaGroupZeroReliable()).as(regex).isEqualTo(expectedReliable.get(i));
      assertThat(field(pattern, "flatProgRef")).as("deferred flatProg for %s", regex).isNull();
      assertThat(field(pattern, "flatDfaProgRef"))
          .as("eager flatDfaProg for %s", regex)
          .isNotNull();
      assertThat(pattern.flatDfaProg().numLoopRegs()).as(regex).isZero();
    }

    // Matching, captures, and direct NFA fallback work without forcing flatProg construction.
    Pattern nfaLoopPattern =
        Pattern.compile(
            "(a?)*b", 0, EnginePathOptions.builder().bitState(false).onePass(false).build());
    assertThat(field(nfaLoopPattern, "flatProgRef")).isNull();
    Matcher findMatcher = nfaLoopPattern.matcher("x".repeat(4096) + "aaab");
    assertThat(findMatcher.find()).isTrue();
    assertThat(findMatcher.start()).isEqualTo(4096);
    assertThat(findMatcher.end()).isEqualTo(4100);
    // Final zero-width iteration of (a?)* updates group 1 to "" before empty-stop exits.
    java.util.regex.Matcher jdkFind =
        java.util.regex.Pattern.compile("(a?)*b").matcher("x".repeat(4096) + "aaab");
    assertThat(jdkFind.find()).isTrue();
    assertThat(findMatcher.group(1)).isEqualTo(jdkFind.group(1)).isEmpty();
    assertThat(nfaLoopPattern.matcher("aab").matches()).isTrue();
    assertThat(field(nfaLoopPattern, "flatProgRef")).isNull();

    // Concurrent find(), matches(), NFA capture extraction, and lazy flatProg() share one instance.
    Pattern concurrentPattern = Pattern.compile("(?:(a?)*){20}y");
    assertThat(field(concurrentPattern, "flatProgRef")).isNull();
    int threads = 16;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Prog>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        int id = i;
        futures.add(
            executor.submit(() -> {
              ready.countDown();
              start.await();
              Matcher find = concurrentPattern.matcher("x".repeat(300) + "aaay");
              assertThat(find.find()).isTrue();
              assertThat(find.start()).isEqualTo(300);
              assertThat(find.end()).isEqualTo(304);
              assertThat(find.group(1)).isEqualTo("");
              assertThat(concurrentPattern.matcher("aaay").matches()).isTrue();
              assertThat(concurrentPattern.matcher("x".repeat(300)).find()).isFalse();
              Prog flat = concurrentPattern.flatProg();
              assertThat(flat).isNotNull();
              assertThat(flat.didFlatten()).isTrue();
              assertThat(flat.numLoopRegs()).isPositive();
              assertThat(flat).isNotSameAs(concurrentPattern.flatDfaProg());
              if (id % 2 == 0) {
                assertThat(concurrentPattern.nfaProg(concurrentPattern.prog()))
                    .isSameAs(concurrentPattern.prog());
              }
              return flat;
            }));
      }
      ready.await();
      start.countDown();
      Prog shared = futures.getFirst().get();
      assertThat(field(concurrentPattern, "flatProgRef")).isSameAs(shared);
      for (Future<Prog> future : futures) {
        assertThat(future.get()).isSameAs(shared);
      }
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }
}

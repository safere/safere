// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Standing routing-matrix parity contract over {@code Op x Rep x Ctx} cells using {@link
 * RouteTrace} under {@code -Pwork-counters}.
 *
 * <p>For every {@link Stage}, decisive witness patterns must enter the expected stage (in a
 * relative stage order consistent with the reference cell) across all applicable operations,
 * representations, and contexts unless the cell is explicitly allowlisted. {@link Kind#KNOWN_GAP}
 * entries ratchet: fixing a gap fails the test until its entry is removed. Every executed cell also
 * asserts result equivalence against the all-paths-disabled NFA oracle.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("uses internal RouteTrace and WorkCounter APIs")
@Tag("work-counter")
class RoutingMatrixParityTest {

  private static final java.util.regex.Pattern TRACKING_FORMAT =
      java.util.regex.Pattern.compile(
          "^(#\\d+|docs/[A-Za-z0-9_.-]+\\.md#[a-z0-9-]+|INTENTIONAL_DIVERGENCES\\.md#[a-z0-9-]+)$");
  private static final java.util.regex.Pattern DOC_TRACKING_FORMAT =
      java.util.regex.Pattern.compile(
          "^(docs/[A-Za-z0-9_.-]+\\.md#[a-z0-9-]+|INTENTIONAL_DIVERGENCES\\.md#[a-z0-9-]+)$");
  private static final java.util.regex.Pattern ISSUE_TRACKING_FORMAT =
      java.util.regex.Pattern.compile("^#\\d+$");

  private static final Utf8Input UTF8_X = Utf8Input.validated("X".getBytes(UTF_8));
  private static final String REGION_PAD_LEFT = "<<<";
  private static final String REGION_PAD_RIGHT = ">>>";
  private static final String POSITIVE_OFFSET_PAD = "~~~~~~~~~~";

  enum Op {
    FIND,
    FIND_ALL,
    FIND_FROM,
    EXISTS,
    REPLACE_ALL,
    REPLACE_FIRST,
    REPLACE_FUNCTION,
    SPLIT,
    SPLIT_STREAM,
    MATCHES,
    LOOKING_AT
  }

  enum Rep {
    STRING,
    CHAR_SEQUENCE,
    UTF8
  }

  enum Ctx {
    FROM_ZERO,
    FROM_POSITIVE,
    OPAQUE_REGION,
    TRANSPARENT_REGION,
    NON_ANCHORING_REGION,
    DIAGNOSTICS
  }

  enum Stage {
    MINLEN(RouteStage.MINLEN),
    ANCH_LITERAL(RouteStage.ANCH_LITERAL),
    ANCH_CLASS(RouteStage.ANCH_CLASS),
    RI(RouteStage.RI),
    LA(RouteStage.LA),
    LIT(RouteStage.LIT),
    SINGLE_CLASS(RouteStage.SINGLE_CLASS),
    CLASS_RUN(RouteStage.CLASS_RUN),
    ONEPASS(RouteStage.ONEPASS),
    SHIFT_DFA(RouteStage.SHIFT_DFA),
    ENDREV(RouteStage.ENDREV),
    WHOLE(RouteStage.WHOLE),
    REJECT_FIRST(RouteStage.REJECT_FIRST),
    START(RouteStage.START),
    REJECT_TAIL(RouteStage.REJECT_TAIL),
    SRS(RouteStage.SRS),
    FWD(RouteStage.FWD),
    DEFER(RouteStage.DEFER),
    SANDWICH(RouteStage.SANDWICH),
    LA_AFTER(RouteStage.LA_AFTER),
    LAZYCAP(RouteStage.LAZYCAP),
    BITSTATE(RouteStage.BITSTATE),
    NFA(RouteStage.NFA);

    final int bit;

    Stage(int bit) {
      this.bit = bit;
    }
  }

  enum Family {
    FIND_FAMILY,
    MATCHES_FAMILY,
    LOOKING_AT_FAMILY
  }

  enum CellDisposition {
    EXECUTABLE,
    API_ABSENT,
    SEMANTIC_NA
  }

  enum Kind {
    SEMANTIC,
    API_ABSENT,
    INTENTIONAL,
    KNOWN_GAP
  }

  record Cell(Op op, Rep rep, Ctx ctx) {
    @Override
    public String toString() {
      return op + "/" + rep + "/" + ctx;
    }
  }

  record CellKey(Cell cell, Stage stage) {
    @Override
    public String toString() {
      return cell + " @ " + stage;
    }
  }

  record AllowlistEntry(Cell cell, Stage stage, Kind kind, String reason, String tracking) {}

  record Witness(
      String id,
      Stage stage,
      Family family,
      Cell referenceCell,
      String regex,
      int flags,
      String input,
      String prefixMatch,
      int smallDfaBudget) {

    Witness(String id, Stage stage, Family family, String regex, String input, String prefixMatch) {
      this(id, stage, family, defaultReference(family), regex, 0, input, prefixMatch, 0);
    }

    Witness(
        String id,
        Stage stage,
        Family family,
        String regex,
        String input,
        String prefixMatch,
        int smallDfaBudget) {
      this(
          id,
          stage,
          family,
          defaultReference(family),
          regex,
          0,
          input,
          prefixMatch,
          smallDfaBudget);
    }

    private static Cell defaultReference(Family family) {
      return switch (family) {
        case FIND_FAMILY -> new Cell(Op.FIND, Rep.STRING, Ctx.FROM_ZERO);
        case MATCHES_FAMILY -> new Cell(Op.MATCHES, Rep.STRING, Ctx.FROM_ZERO);
        case LOOKING_AT_FAMILY -> new Cell(Op.LOOKING_AT, Rep.STRING, Ctx.FROM_ZERO);
      };
    }

    Pattern compileFresh(EnginePathOptions options) {
      Pattern pattern = Pattern.compile(regex, flags, options);
      if (smallDfaBudget > 0 && options.dfa()) {
        return EnginePathTestSupport.withSmallDfaCacheBudget(pattern, smallDfaBudget);
      }
      return pattern;
    }

    @Override
    public String toString() {
      return id + " (" + stage + ", /" + regex + "/)";
    }
  }

  private record RunOutcome(RouteTrace.Snapshot trace, String result) {}

  /** Exhaustive classification of all 198 nominal {@code Op x Rep x Ctx} cells. */
  private static CellDisposition disposition(Cell cell) {
    return switch (cell.rep()) {
      case UTF8 ->
          switch (cell.op()) {
            case FIND_FROM, SPLIT, SPLIT_STREAM, REPLACE_FUNCTION -> CellDisposition.API_ABSENT;
            case EXISTS ->
                switch (cell.ctx()) {
                  case FROM_ZERO, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE, OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.API_ABSENT;
                };
            case FIND, FIND_ALL ->
                switch (cell.ctx()) {
                  case FROM_ZERO, FROM_POSITIVE, OPAQUE_REGION, DIAGNOSTICS ->
                      CellDisposition.EXECUTABLE;
                  case TRANSPARENT_REGION, NON_ANCHORING_REGION -> CellDisposition.API_ABSENT;
                };
            case REPLACE_ALL, REPLACE_FIRST ->
                switch (cell.ctx()) {
                  case FROM_ZERO, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE, OPAQUE_REGION -> CellDisposition.SEMANTIC_NA;
                  case TRANSPARENT_REGION, NON_ANCHORING_REGION -> CellDisposition.API_ABSENT;
                };
            case MATCHES, LOOKING_AT ->
                switch (cell.ctx()) {
                  case FROM_ZERO, OPAQUE_REGION, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE -> CellDisposition.SEMANTIC_NA;
                  case TRANSPARENT_REGION, NON_ANCHORING_REGION -> CellDisposition.API_ABSENT;
                };
          };
      case CHAR_SEQUENCE ->
          switch (cell.op()) {
            case EXISTS -> CellDisposition.API_ABSENT;
            case FIND, FIND_ALL ->
                switch (cell.ctx()) {
                  case FROM_ZERO,
                      FROM_POSITIVE,
                      OPAQUE_REGION,
                      TRANSPARENT_REGION,
                      NON_ANCHORING_REGION,
                      DIAGNOSTICS ->
                      CellDisposition.EXECUTABLE;
                };
            case FIND_FROM ->
                switch (cell.ctx()) {
                  case FROM_ZERO, FROM_POSITIVE, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.SEMANTIC_NA;
                };
            case REPLACE_ALL, REPLACE_FIRST, REPLACE_FUNCTION, SPLIT, SPLIT_STREAM ->
                switch (cell.ctx()) {
                  case FROM_ZERO, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE, OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.SEMANTIC_NA;
                };
            case MATCHES, LOOKING_AT ->
                switch (cell.ctx()) {
                  case FROM_ZERO,
                      OPAQUE_REGION,
                      TRANSPARENT_REGION,
                      NON_ANCHORING_REGION,
                      DIAGNOSTICS ->
                      CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE -> CellDisposition.SEMANTIC_NA;
                };
          };
      case STRING ->
          switch (cell.op()) {
            case EXISTS ->
                switch (cell.ctx()) {
                  case FROM_ZERO, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE, OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.API_ABSENT;
                };
            case FIND, FIND_ALL ->
                switch (cell.ctx()) {
                  case FROM_ZERO,
                      FROM_POSITIVE,
                      OPAQUE_REGION,
                      TRANSPARENT_REGION,
                      NON_ANCHORING_REGION,
                      DIAGNOSTICS ->
                      CellDisposition.EXECUTABLE;
                };
            case FIND_FROM ->
                switch (cell.ctx()) {
                  case FROM_ZERO, FROM_POSITIVE, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.SEMANTIC_NA;
                };
            case REPLACE_ALL, REPLACE_FIRST, REPLACE_FUNCTION, SPLIT, SPLIT_STREAM ->
                switch (cell.ctx()) {
                  case FROM_ZERO, DIAGNOSTICS -> CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE, OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION ->
                      CellDisposition.SEMANTIC_NA;
                };
            case MATCHES, LOOKING_AT ->
                switch (cell.ctx()) {
                  case FROM_ZERO,
                      OPAQUE_REGION,
                      TRANSPARENT_REGION,
                      NON_ANCHORING_REGION,
                      DIAGNOSTICS ->
                      CellDisposition.EXECUTABLE;
                  case FROM_POSITIVE -> CellDisposition.SEMANTIC_NA;
                };
          };
    };
  }

  private static boolean opMatchesFamily(Op op, Family family) {
    return switch (family) {
      case FIND_FAMILY ->
          switch (op) {
            case FIND,
                FIND_ALL,
                FIND_FROM,
                EXISTS,
                REPLACE_ALL,
                REPLACE_FIRST,
                REPLACE_FUNCTION,
                SPLIT,
                SPLIT_STREAM ->
                true;
            case MATCHES, LOOKING_AT -> false;
          };
      case MATCHES_FAMILY -> op == Op.MATCHES;
      case LOOKING_AT_FAMILY -> op == Op.LOOKING_AT;
    };
  }

  private static final List<Witness> WITNESSES =
      List.of(
          // MINLEN across all three families (including literal-alternation shape for matcher-free
          // UTF-8 ordering)
          new Witness(
              "minlen-find", Stage.MINLEN, Family.FIND_FAMILY, "abc\\d{5}", "ab", "abc12345"),
          new Witness(
              "minlen-la", Stage.MINLEN, Family.FIND_FAMILY, "foo|bar|walking|baz", "ab", "foo"),
          new Witness(
              "minlen-matches", Stage.MINLEN, Family.MATCHES_FAMILY, "abc\\d{5}", "ab", null),
          new Witness(
              "minlen-lookingAt", Stage.MINLEN, Family.LOOKING_AT_FAMILY, "abc\\d{5}", "ab", null),
          // ANCH_LITERAL across all three families (ambiguous variable capture so OnePass/ShiftDfa
          // stay off)
          new Witness(
              "anch-lit-find",
              Stage.ANCH_LITERAL,
              Family.FIND_FAMILY,
              "^GET (a|aa)+b",
              "x".repeat(200),
              "GET ab "),
          new Witness(
              "anch-lit-matches",
              Stage.ANCH_LITERAL,
              Family.MATCHES_FAMILY,
              "^GET (a|aa)+b",
              "x".repeat(200),
              null),
          new Witness(
              "anch-lit-lookingAt",
              Stage.ANCH_LITERAL,
              Family.LOOKING_AT_FAMILY,
              "^GET (a|aa)+b",
              "x".repeat(200),
              null),
          // ANCH_CLASS across all three families (ambiguous variable capture so OnePass/ShiftDfa
          // stay off)
          new Witness(
              "anch-class-find",
              Stage.ANCH_CLASS,
              Family.FIND_FAMILY,
              "^[0-9]{3}(a|aa)+b",
              "x".repeat(200),
              "123ab "),
          new Witness(
              "anch-class-matches",
              Stage.ANCH_CLASS,
              Family.MATCHES_FAMILY,
              "^[0-9]{3}(a|aa)+b",
              "x".repeat(200),
              null),
          new Witness(
              "anch-class-lookingAt",
              Stage.ANCH_CLASS,
              Family.LOOKING_AT_FAMILY,
              "^[0-9]{3}(a|aa)+b",
              "x".repeat(200),
              null),
          // RI (reverse-inner)
          new Witness(
              "ri-kv",
              Stage.RI,
              Family.FIND_FAMILY,
              "\\w+\\s*=\\s*\\d+",
              "the quick brown fox jumps over the lazy dog ".repeat(30) + "key = 42",
              "k = 1 "),
          new Witness(
              "ri-email",
              Stage.RI,
              Family.FIND_FAMILY,
              "[\\w.+-]{1,64}@[\\w-]+\\.[\\w.-]+",
              "the quick brown fox jumps over the lazy dog ".repeat(30) + "a.b@example.com",
              "x@y.z "),
          // LA (LiteralAlternation up front)
          new Witness(
              "la-words",
              Stage.LA,
              Family.FIND_FAMILY,
              "foo|bar|walking|baz",
              "the quick brown fox jumps over the lazy dog ".repeat(8) + "walking",
              "foo "),
          // LIT across all three families
          new Witness(
              "lit-find",
              Stage.LIT,
              Family.FIND_FAMILY,
              "needle",
              "haystack needle tail",
              "needle "),
          new Witness("lit-matches", Stage.LIT, Family.MATCHES_FAMILY, "needle", "needle", null),
          new Witness(
              "lit-lookingAt", Stage.LIT, Family.LOOKING_AT_FAMILY, "needle", "needle tail", null),
          // SINGLE_CLASS across all three families
          new Witness(
              "single-class-find",
              Stage.SINGLE_CLASS,
              Family.FIND_FAMILY,
              "[0-9]",
              "abc5def",
              "1 "),
          new Witness(
              "single-class-matches",
              Stage.SINGLE_CLASS,
              Family.MATCHES_FAMILY,
              "[0-9]",
              "5",
              null),
          new Witness(
              "single-class-lookingAt",
              Stage.SINGLE_CLASS,
              Family.LOOKING_AT_FAMILY,
              "[0-9]",
              "5abc",
              null),
          // CLASS_RUN: matches (reference STRING) and find-family (reference UTF-8)
          new Witness(
              "class-run-matches",
              Stage.CLASS_RUN,
              Family.MATCHES_FAMILY,
              "[a-z]+",
              "abcdef",
              null),
          new Witness(
              "class-run-find",
              Stage.CLASS_RUN,
              Family.FIND_FAMILY,
              new Cell(Op.FIND, Rep.UTF8, Ctx.FROM_ZERO),
              "[a-z]+",
              0,
              "12345 abcdef 67890",
              "ab ",
              0),
          // ONEPASS across all three families
          new Witness(
              "onepass-find",
              Stage.ONEPASS,
              Family.FIND_FAMILY,
              "^(\\w+)@(\\w+)",
              "alice@example",
              "a@b "),
          new Witness(
              "onepass-matches",
              Stage.ONEPASS,
              Family.MATCHES_FAMILY,
              "^(\\w+)@(\\w+)$",
              "alice@example",
              null),
          new Witness(
              "onepass-lookingAt",
              Stage.ONEPASS,
              Family.LOOKING_AT_FAMILY,
              "^(\\w+)@(\\w+)",
              "alice@example tail",
              null),
          // SHIFT_DFA (matches-only)
          new Witness(
              "shift-dfa-matches",
              Stage.SHIFT_DFA,
              Family.MATCHES_FAMILY,
              "[a-c]{2}d",
              "abd",
              null),
          // ENDREV (end-anchored reverse-first; length >= MIN_REVERSE_FIRST_LEN = 1024)
          new Witness(
              "endrev-hit",
              Stage.ENDREV,
              Family.FIND_FAMILY,
              "[a-z]+\\.json$",
              " ".repeat(1200) + "a.json",
              null),
          // WHOLE ((?s).*R.* whole-input probe)
          new Witness(
              "whole-input",
              Stage.WHOLE,
              Family.FIND_FAMILY,
              "(?s).*walking.*",
              "the quick brown fox ".repeat(30) + "walking" + " jumps over".repeat(30),
              null),
          // REJECT_FIRST (find >= 512 chars and matches)
          new Witness(
              "reject-first-find",
              Stage.REJECT_FIRST,
              Family.FIND_FAMILY,
              "status=3\\d\\d took=(\\d+)ms",
              "x".repeat(600),
              "status=302 took=5ms "),
          new Witness(
              "reject-first-matches",
              Stage.REJECT_FIRST,
              Family.MATCHES_FAMILY,
              "(?:a|aa)+needle([0-9]+)",
              "a".repeat(200),
              null),
          // START (start accelerator)
          new Witness(
              "start-accel",
              Stage.START,
              Family.FIND_FAMILY,
              "foo[0-9]+",
              "x".repeat(200) + "foo42",
              "foo1 "),
          // REJECT_TAIL (short input < 512 with start candidate and remaining tail >= 64)
          new Witness(
              "reject-tail",
              Stage.REJECT_TAIL,
              Family.FIND_FAMILY,
              "status=3\\d\\d took=(\\d+)ms",
              "x".repeat(100) + "status=302 " + "y".repeat(150),
              "status=302 took=5ms "),
          // SRS (StartRegisterSearch)
          new Witness(
              "srs-word-ing",
              Stage.SRS,
              Family.FIND_FAMILY,
              "\\b[a-z]+ing\\b",
              "the quick brown fox jumps over walking past a thing",
              "running "),
          // FWD (forward DFA across all three families)
          new Witness(
              "fwd-find",
              Stage.FWD,
              Family.FIND_FAMILY,
              "(?m)^[a-z]+9$",
              "abc\ndef9\nghi",
              "aa9\n"),
          new Witness(
              "fwd-matches",
              Stage.FWD,
              Family.MATCHES_FAMILY,
              "(?:a|aa)*([0-9]+)b",
              "aaa123b",
              null),
          new Witness(
              "fwd-lookingAt",
              Stage.FWD,
              Family.LOOKING_AT_FAMILY,
              "(?:a|aa)*([0-9]+)b",
              "aaa123b tail",
              null),
          // DEFER (deferred nullable-loop find)
          new Witness(
              "defer-nullable",
              Stage.DEFER,
              Family.FIND_FAMILY,
              "(a?)*b",
              "x".repeat(20) + "aab",
              "b "),
          // SANDWICH (DFA sandwich groupZeroFromEnd)
          new Witness(
              "sandwich-multiline",
              Stage.SANDWICH,
              Family.FIND_FAMILY,
              "(?m)^[a-z]+ing$",
              "xxxx\nwalking\nyyyy",
              "sing\n"),
          // LA_AFTER (long-literal alternation after DFA budget bail-out)
          new Witness(
              "la-after-dfa-bail",
              Stage.LA_AFTER,
              Family.FIND_FAMILY,
              "aaaaaaaaaaaaaab|bbbbbbbbbbbbbbc",
              "a".repeat(8) + "b".repeat(1500) + "c",
              "aaaaaaaaaaaaaab ",
              1),
          // LAZYCAP (lazy fallback captures after DFA budget bail-out)
          new Witness(
              "lazycap-exact",
              Stage.LAZYCAP,
              Family.FIND_FAMILY,
              "(?m)^([a-z]+)([0-9]+)$",
              "xxx\nabc123\nyyy",
              "a1\n",
              1),
          // BITSTATE (ambiguous variable capture with 1-state DFA budget bail-out across all three
          // families)
          new Witness(
              "bitstate-find",
              Stage.BITSTATE,
              Family.FIND_FAMILY,
              "(?m)^(a|aa)+b",
              "xxx\naaaab\nyyy",
              "ab\n",
              1),
          new Witness(
              "bitstate-matches",
              Stage.BITSTATE,
              Family.MATCHES_FAMILY,
              "(a|aa)+b",
              "aaaab",
              null,
              1),
          new Witness(
              "bitstate-lookingAt",
              Stage.BITSTATE,
              Family.LOOKING_AT_FAMILY,
              "(a|aa)+b",
              "aaaab tail",
              null,
              1),
          // NFA (grapheme cluster across all three families)
          new Witness("nfa-find", Stage.NFA, Family.FIND_FAMILY, "\\X", "e\u0301a", "e\u0301"),
          new Witness("nfa-matches", Stage.NFA, Family.MATCHES_FAMILY, "\\X", "e\u0301", null),
          new Witness(
              "nfa-lookingAt", Stage.NFA, Family.LOOKING_AT_FAMILY, "\\X", "e\u0301abc", null));

  private static final Map<CellKey, AllowlistEntry> ALLOWLIST = buildAllowlist();

  @AfterEach
  void resetDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void stageEnumMatchesRouteStageBits() {
    assertThat(Stage.values()).hasSize(RouteStage.COUNT);
    int union = 0;
    for (Stage stage : Stage.values()) {
      assertThat(Integer.bitCount(stage.bit))
          .as("stage %s must be a single bit", stage)
          .isEqualTo(1);
      assertThat(union & stage.bit).as("duplicate bit for stage %s", stage).isZero();
      union |= stage.bit;
      assertThat(RouteStage.name(stage.bit)).isEqualTo(stage.name());
    }
    assertThat(union).isEqualTo(RouteStage.ALL_MASK);
    assertThat(WITNESSES).extracting(Witness::id).doesNotHaveDuplicates();
    Set<Stage> covered = WITNESSES.stream().map(Witness::stage).collect(Collectors.toSet());
    assertThat(covered).containsExactlyInAnyOrderElementsOf(EnumSet.allOf(Stage.class));
  }

  @Test
  void allNominalCellsAreClassified() {
    int total = 0;
    int executable = 0;
    int apiAbsent = 0;
    int semanticNa = 0;
    for (Op op : Op.values()) {
      for (Rep rep : Rep.values()) {
        for (Ctx ctx : Ctx.values()) {
          total++;
          switch (disposition(new Cell(op, rep, ctx))) {
            case EXECUTABLE -> executable++;
            case API_ABSENT -> apiAbsent++;
            case SEMANTIC_NA -> semanticNa++;
          }
        }
      }
    }
    assertThat(total).isEqualTo(Op.values().length * Rep.values().length * Ctx.values().length);
    assertThat(executable).isPositive();
    assertThat(apiAbsent).isPositive();
    assertThat(semanticNa).isPositive();
  }

  @Test
  void apiAbsentCellsMatchPublicApi() {
    // Fail closed if Utf8Matcher gains a new public method (e.g. find(int), useTransparentBounds,
    // useAnchoringBounds, or functional replaceAll) without updating this matrix.
    Set<String> utf8MatcherPublicMethods =
        Arrays.stream(Utf8Matcher.class.getDeclaredMethods())
            .filter(m -> Modifier.isPublic(m.getModifiers()) && !m.isSynthetic())
            .map(RoutingMatrixParityTest::methodSignature)
            .collect(Collectors.toSet());
    assertThat(utf8MatcherPublicMethods)
        .as("Utf8Matcher public API changed; update disposition() and routing matrix cells")
        .containsExactlyInAnyOrder(
            "matches()",
            "lookingAt()",
            "find()",
            "reset()",
            "region(int,int)",
            "regionStart()",
            "regionEnd()",
            "start()",
            "start(int)",
            "end()",
            "end(int)",
            "groupCount()",
            "replaceAll(Utf8Sink,Utf8Input)",
            "replaceFirst(Utf8Sink,Utf8Input)",
            "appendReplacement(Utf8Sink,Utf8Input)",
            "appendTail(Utf8Sink)");

    // Fail closed if Pattern gains Utf8Input split/stream/region APIs or CharSequence existence
    // API.
    Set<String> patternUtf8Methods =
        Arrays.stream(Pattern.class.getDeclaredMethods())
            .filter(m -> Modifier.isPublic(m.getModifiers()) && !m.isSynthetic())
            .filter(
                m -> Arrays.stream(m.getParameterTypes()).anyMatch(t -> t.equals(Utf8Input.class)))
            .map(RoutingMatrixParityTest::methodSignature)
            .collect(Collectors.toSet());
    assertThat(patternUtf8Methods)
        .as("Pattern UTF-8 public API changed; update disposition() and routing matrix cells")
        .containsExactlyInAnyOrder("matcher(Utf8Input)", "find(Utf8Input)");

    Set<String> patternPredicateMethods =
        Arrays.stream(Pattern.class.getDeclaredMethods())
            .filter(m -> Modifier.isPublic(m.getModifiers()) && !m.isSynthetic())
            .filter(m -> Predicate.class.isAssignableFrom(m.getReturnType()))
            .map(Method::getName)
            .collect(Collectors.toSet());
    assertThat(patternPredicateMethods)
        .as("Pattern predicate API changed; update EXISTS cells")
        .containsExactlyInAnyOrder("asPredicate", "asMatchPredicate");
  }

  @Test
  void allowlistEntriesAreWellFormedAndLive() {
    List<String> failures = new ArrayList<>();
    Path repoRoot = findRepoRoot();
    Map<String, String> docContents = new HashMap<>();

    Set<CellKey> validKeys = new HashSet<>();
    for (Witness witness : WITNESSES) {
      for (Cell cell : applicableCells(witness)) {
        validKeys.add(new CellKey(cell, witness.stage()));
      }
    }

    for (AllowlistEntry entry : ALLOWLIST.values()) {
      CellKey key = new CellKey(entry.cell(), entry.stage());
      if (entry.reason() == null || entry.reason().isBlank()) {
        failures.add(key + ": blank reason");
      }
      if (entry.tracking() == null || !TRACKING_FORMAT.matcher(entry.tracking()).matches()) {
        failures.add(key + ": malformed tracking '" + entry.tracking() + "'");
      }
      if (entry.kind() == Kind.INTENTIONAL
          && !DOC_TRACKING_FORMAT.matcher(entry.tracking()).matches()) {
        failures.add(
            key
                + ": INTENTIONAL entry must cite a docs/ or INTENTIONAL_DIVERGENCES.md anchor, got"
                + " '"
                + entry.tracking()
                + "'");
      }
      if (entry.kind() == Kind.KNOWN_GAP
          && !ISSUE_TRACKING_FORMAT.matcher(entry.tracking()).matches()) {
        failures.add(
            key + ": KNOWN_GAP entry must cite an issue (#NNN), got '" + entry.tracking() + "'");
      }
      if (entry.kind() == Kind.API_ABSENT) {
        if (disposition(entry.cell()) != CellDisposition.API_ABSENT) {
          failures.add(key + ": API_ABSENT entry on non-API_ABSENT cell");
        }
      } else if (!validKeys.contains(key)) {
        failures.add(
            key + ": stale allowlist entry (no executable witness covers this cell/stage)");
      }
      if (repoRoot != null && DOC_TRACKING_FORMAT.matcher(entry.tracking()).matches()) {
        int hash = entry.tracking().indexOf('#');
        String docPath = entry.tracking().substring(0, hash);
        String anchor = entry.tracking().substring(hash + 1);
        Path fullPath = repoRoot.resolve(docPath);
        if (!Files.isRegularFile(fullPath)) {
          failures.add(key + ": referenced doc does not exist: " + docPath);
        } else {
          String content =
              docContents.computeIfAbsent(
                  docPath,
                  ignored -> {
                    try {
                      return Files.readString(fullPath);
                    } catch (IOException e) {
                      throw new AssertionError(e);
                    }
                  });
          if (!markdownHasAnchor(content, anchor)) {
            failures.add(key + ": doc " + docPath + " has no heading anchor #" + anchor);
          }
        }
      }
    }
    assertThat(failures).isEmpty();
  }

  private enum Deviation {
    MISSING,
    REORDERED
  }

  private record ExceptionKey(CellKey key, String witnessId, Deviation deviation) {}

  private static Set<ExceptionKey> expectedExceptions() {
    Set<ExceptionKey> expected = new HashSet<>();
    for (CellKey key : ALLOWLIST.keySet()) {
      Cell cell = key.cell();
      if (disposition(cell) == CellDisposition.API_ABSENT) {
        continue;
      }
      // Explicitly name the affected witnesses when a family has multiple probes for a stage.
      if (key.stage() == Stage.MINLEN) {
        expected.add(new ExceptionKey(key, "minlen-la", Deviation.MISSING));
      } else if (key.stage() == Stage.RI) {
        expected.add(new ExceptionKey(key, "ri-kv", Deviation.MISSING));
        expected.add(new ExceptionKey(key, "ri-email", Deviation.MISSING));
      } else {
        List<Witness> witnesses =
            WITNESSES.stream()
                .filter(w -> w.stage() == key.stage() && opMatchesFamily(cell.op(), w.family()))
                .toList();
        assertThat(witnesses).as("name the affected witnesses for %s", key).hasSize(1);
        Deviation deviation =
            key.stage() == Stage.LA_AFTER
                    && cell.rep() != Rep.UTF8
                    && (cell.op() == Op.REPLACE_ALL || cell.op() == Op.REPLACE_FIRST)
                ? Deviation.REORDERED
                : Deviation.MISSING;
        expected.add(new ExceptionKey(key, witnesses.getFirst().id(), deviation));
      }
    }
    return expected;
  }

  @Test
  void everyStageFiresWhereTheReferenceFiresUnlessAllowlisted() {
    List<String> failures = new ArrayList<>();
    Set<ExceptionKey> remaining = expectedExceptions();

    for (Witness witness : WITNESSES) {
      RunOutcome reference = execute(witness, witness.referenceCell());
      if (!reference.trace().fired(witness.stage().bit)) {
        failures.add(
            "REFERENCE "
                + witness
                + " did not fire "
                + witness.stage()
                + " in "
                + witness.referenceCell()
                + " (actual trace: "
                + reference.trace()
                + ")");
        continue;
      }

      for (Cell cell : applicableCells(witness)) {
        RunOutcome actual = execute(witness, cell);
        boolean stageFired = actual.trace().fired(witness.stage().bit);
        boolean orderOk = actual.trace().orderConsistentWith(reference.trace());
        CellKey key = new CellKey(cell, witness.stage());
        if (!stageFired
            && !remaining.remove(new ExceptionKey(key, witness.id(), Deviation.MISSING))) {
          failures.add(cell + " dropped " + witness + " [trace=" + actual.trace() + "]");
        }
        if (!orderOk
            && !remaining.remove(new ExceptionKey(key, witness.id(), Deviation.REORDERED))) {
          failures.add(
              cell
                  + " stage order mismatch for "
                  + witness
                  + " (ref="
                  + reference.trace()
                  + ", actual="
                  + actual.trace()
                  + ")");
        }
      }
    }
    for (ExceptionKey stale : remaining) {
      AllowlistEntry entry = ALLOWLIST.get(stale.key());
      failures.add(stale + ": remove stale " + entry.kind() + " entry (" + entry.tracking() + ")");
    }
    assertThat(failures).isEmpty();
  }

  private static List<Cell> applicableCells(Witness witness) {
    List<Cell> cells = new ArrayList<>();
    for (Op op : Op.values()) {
      if (!opMatchesFamily(op, witness.family())) {
        continue;
      }
      for (Rep rep : Rep.values()) {
        for (Ctx ctx : Ctx.values()) {
          // Utf8Matcher has no find(int) API, so UTF8/FROM_POSITIVE is reachable only via a
          // continuation find() after a prefix match; skip end-consuming witnesses with no prefix.
          if (rep == Rep.UTF8 && ctx == Ctx.FROM_POSITIVE && witness.prefixMatch() == null) {
            continue;
          }
          Cell cell = new Cell(op, rep, ctx);
          if (disposition(cell) == CellDisposition.EXECUTABLE) {
            cells.add(cell);
          }
        }
      }
    }
    return cells;
  }

  private static RunOutcome execute(Witness witness, Cell cell) {
    Pattern candidate = witness.compileFresh(EnginePathOptions.allEnabled());
    Pattern oracle = witness.compileFresh(EnginePathTestSupport.ALL_OFF);

    if (cell.ctx() == Ctx.DIAGNOSTICS) {
      Pattern.setDiagnostics(new SafeReMatchDiagnostics() {});
    }
    try {
      PreparedRun candidateRun = prepareCell(candidate, witness, cell);
      PreparedRun oracleRun = prepareCell(oracle, witness, cell);
      String[] candidateResult = new String[1];
      RouteTrace.Snapshot trace =
          RouteTrace.captureForTesting(() -> candidateResult[0] = candidateRun.run());
      String oracleResult = oracleRun.run();
      assertThat(candidateResult[0])
          .as("tier C-lite result parity for %s in cell %s", witness, cell)
          .isEqualTo(oracleResult);
      return new RunOutcome(trace, candidateResult[0]);
    } finally {
      if (cell.ctx() == Ctx.DIAGNOSTICS) {
        Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
      }
    }
  }

  @FunctionalInterface
  private interface PreparedRun {
    String run();
  }

  private static PreparedRun prepareCell(Pattern pattern, Witness witness, Cell cell) {
    return switch (cell.rep()) {
      case UTF8 -> prepareUtf8Cell(pattern, witness, cell);
      case STRING -> prepareCharSeqCell(pattern, witness, cell, false);
      case CHAR_SEQUENCE -> prepareCharSeqCell(pattern, witness, cell, true);
    };
  }

  private static PreparedRun prepareCharSeqCell(
      Pattern pattern, Witness witness, Cell cell, boolean nonStringCharSeq) {
    String baseInput = witness.input();
    return switch (cell.ctx()) {
      case FROM_ZERO, DIAGNOSTICS -> {
        CharSequence seq = wrapCharSeq(baseInput, nonStringCharSeq);
        yield () -> runDirectCharSeqOp(pattern, cell.op(), seq, 0);
      }
      case FROM_POSITIVE -> {
        if (cell.op() == Op.FIND_FROM) {
          String padded = POSITIVE_OFFSET_PAD + baseInput;
          CharSequence seq = wrapCharSeq(padded, nonStringCharSeq);
          int start = POSITIVE_OFFSET_PAD.length();
          yield () -> {
            Matcher m = pattern.matcher(seq);
            return formatMatcher(m, m.find(start));
          };
        }
        if (witness.prefixMatch() == null) {
          // Start-anchored or end-anchored patterns without a prefixMatch cannot advance to a
          // positive offset via an earlier match into baseInput; advance via find(int) outside
          // the traced call only when needed, or test from a positive offset.
          String padded = POSITIVE_OFFSET_PAD + baseInput;
          Matcher m = pattern.matcher(wrapCharSeq(padded, nonStringCharSeq));
          int start = POSITIVE_OFFSET_PAD.length();
          yield () -> runFindFromOffset(m, start, cell.op());
        }
        // Advance past the prefix match OUTSIDE RouteTrace.captureForTesting so only the
        // continuation search from searchFrom > 0 is traced.
        String combined = witness.prefixMatch() + baseInput;
        Matcher m = pattern.matcher(wrapCharSeq(combined, nonStringCharSeq));
        boolean first = m.find();
        assertThat(first)
            .as("prefixMatch '%s' must match for /%s/", witness.prefixMatch(), pattern.pattern())
            .isTrue();
        yield () -> cell.op() == Op.FIND ? formatMatcher(m, m.find()) : formatFindAll(m);
      }
      case OPAQUE_REGION, TRANSPARENT_REGION, NON_ANCHORING_REGION -> {
        String wrapped = REGION_PAD_LEFT + baseInput + REGION_PAD_RIGHT;
        int start = REGION_PAD_LEFT.length();
        int end = start + baseInput.length();
        CharSequence seq = wrapCharSeq(wrapped, nonStringCharSeq);
        yield () -> {
          Matcher m = pattern.matcher(seq).region(start, end);
          if (cell.ctx() == Ctx.TRANSPARENT_REGION) {
            m.useTransparentBounds(true);
          } else if (cell.ctx() == Ctx.NON_ANCHORING_REGION) {
            m.useAnchoringBounds(false);
          }
          return switch (cell.op()) {
            case FIND -> formatMatcher(m, m.find());
            case FIND_ALL -> formatFindAll(m);
            case MATCHES -> formatMatcher(m, m.matches());
            case LOOKING_AT -> formatMatcher(m, m.lookingAt());
            case FIND_FROM,
                EXISTS,
                REPLACE_ALL,
                REPLACE_FIRST,
                REPLACE_FUNCTION,
                SPLIT,
                SPLIT_STREAM ->
                throw new AssertionError("non-executable region op: " + cell);
          };
        };
      }
    };
  }

  private static String runFindFromOffset(Matcher m, int start, Op op) {
    if (op == Op.FIND) {
      return formatMatcher(m, m.find(start));
    }
    StringBuilder sb = new StringBuilder();
    if (m.find(start)) {
      sb.append(formatMatcher(m, true)).append(';');
      while (m.find()) {
        sb.append(formatMatcher(m, true)).append(';');
      }
    }
    return sb.toString();
  }

  private static String runDirectCharSeqOp(Pattern pattern, Op op, CharSequence seq, int start) {
    return switch (op) {
      case FIND -> {
        Matcher m = pattern.matcher(seq);
        yield formatMatcher(m, m.find());
      }
      case FIND_ALL -> formatFindAll(pattern.matcher(seq));
      case FIND_FROM -> {
        Matcher m = pattern.matcher(seq);
        yield formatMatcher(m, m.find(start));
      }
      case EXISTS -> String.valueOf(pattern.asPredicate().test(seq.toString()));
      case REPLACE_ALL -> pattern.matcher(seq).replaceAll("X");
      case REPLACE_FIRST -> pattern.matcher(seq).replaceFirst("X");
      case REPLACE_FUNCTION ->
          pattern.matcher(seq).replaceAll((MatchResult r) -> "<" + r.group() + ">");
      case SPLIT -> Arrays.toString(pattern.split(seq, -1));
      case SPLIT_STREAM -> pattern.splitAsStream(seq).toList().toString();
      case MATCHES -> {
        Matcher m = pattern.matcher(seq);
        yield formatMatcher(m, m.matches());
      }
      case LOOKING_AT -> {
        Matcher m = pattern.matcher(seq);
        yield formatMatcher(m, m.lookingAt());
      }
    };
  }

  private static PreparedRun prepareUtf8Cell(Pattern pattern, Witness witness, Cell cell) {
    String baseInput = witness.input();
    return switch (cell.ctx()) {
      case FROM_ZERO, DIAGNOSTICS -> {
        Utf8Input input = Utf8Input.validated(baseInput.getBytes(UTF_8));
        yield () ->
            switch (cell.op()) {
              case FIND -> {
                Utf8Matcher m = pattern.matcher(input);
                yield formatUtf8Matcher(m, m.find());
              }
              case FIND_ALL -> formatUtf8FindAll(pattern.matcher(input));
              case EXISTS -> String.valueOf(pattern.find(input));
              case REPLACE_ALL -> utf8Replace(pattern, input, true);
              case REPLACE_FIRST -> utf8Replace(pattern, input, false);
              case MATCHES -> {
                Utf8Matcher m = pattern.matcher(input);
                yield formatUtf8Matcher(m, m.matches());
              }
              case LOOKING_AT -> {
                Utf8Matcher m = pattern.matcher(input);
                yield formatUtf8Matcher(m, m.lookingAt());
              }
              case FIND_FROM, REPLACE_FUNCTION, SPLIT, SPLIT_STREAM ->
                  throw new AssertionError("non-executable UTF-8 op: " + cell);
            };
      }
      case FROM_POSITIVE -> {
        if (witness.prefixMatch() == null) {
          // For anchored/whole-input witnesses without a prefix match, advance past a synthetic
          // initial match only if possible; otherwise test a second search after an initial
          // attempt.
          Utf8Input input = Utf8Input.validated((POSITIVE_OFFSET_PAD + baseInput).getBytes(UTF_8));
          Utf8Matcher m = pattern.matcher(input);
          yield () -> cell.op() == Op.FIND ? formatUtf8Matcher(m, m.find()) : formatUtf8FindAll(m);
        }
        // Advance past the prefix match OUTSIDE RouteTrace.captureForTesting so only the
        // continuation search from searchFrom > 0 is traced.
        Utf8Input input = Utf8Input.validated((witness.prefixMatch() + baseInput).getBytes(UTF_8));
        Utf8Matcher m = pattern.matcher(input);
        assertThat(m.find())
            .as("UTF-8 prefixMatch must match for /%s/", pattern.pattern())
            .isTrue();
        yield () -> cell.op() == Op.FIND ? formatUtf8Matcher(m, m.find()) : formatUtf8FindAll(m);
      }
      case OPAQUE_REGION -> {
        byte[] left = REGION_PAD_LEFT.getBytes(UTF_8);
        byte[] mid = baseInput.getBytes(UTF_8);
        byte[] right = REGION_PAD_RIGHT.getBytes(UTF_8);
        byte[] combined = new byte[left.length + mid.length + right.length];
        System.arraycopy(left, 0, combined, 0, left.length);
        System.arraycopy(mid, 0, combined, left.length, mid.length);
        System.arraycopy(right, 0, combined, left.length + mid.length, right.length);
        Utf8Input input = Utf8Input.validated(combined);
        yield () -> {
          Utf8Matcher m = pattern.matcher(input).region(left.length, left.length + mid.length);
          return switch (cell.op()) {
            case FIND -> formatUtf8Matcher(m, m.find());
            case FIND_ALL -> formatUtf8FindAll(m);
            case MATCHES -> formatUtf8Matcher(m, m.matches());
            case LOOKING_AT -> formatUtf8Matcher(m, m.lookingAt());
            case FIND_FROM,
                EXISTS,
                REPLACE_ALL,
                REPLACE_FIRST,
                REPLACE_FUNCTION,
                SPLIT,
                SPLIT_STREAM ->
                throw new AssertionError("non-executable UTF-8 region op: " + cell);
          };
        };
      }
      case TRANSPARENT_REGION, NON_ANCHORING_REGION ->
          throw new AssertionError("API_ABSENT UTF-8 context: " + cell);
    };
  }

  private static CharSequence wrapCharSeq(String text, boolean nonString) {
    return nonString ? CharBuffer.wrap(text) : text;
  }

  private static String formatMatcher(Matcher m, boolean matched) {
    return matched ? "[" + m.start() + ":" + m.end() + "]" : "-";
  }

  private static String formatFindAll(Matcher m) {
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      sb.append('[').append(m.start()).append(':').append(m.end()).append("];");
    }
    return sb.toString();
  }

  private static String formatUtf8Matcher(Utf8Matcher m, boolean matched) {
    return matched ? "[" + m.start() + ":" + m.end() + "]" : "-";
  }

  private static String formatUtf8FindAll(Utf8Matcher m) {
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      sb.append('[').append(m.start()).append(':').append(m.end()).append("];");
    }
    return sb.toString();
  }

  private static String utf8Replace(Pattern pattern, Utf8Input input, boolean all) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    Utf8Matcher matcher = pattern.matcher(input);
    if (all) {
      matcher.replaceAll(out::write, UTF8_X);
    } else {
      matcher.replaceFirst(out::write, UTF8_X);
    }
    return out.toString(UTF_8);
  }

  private static String methodSignature(Method method) {
    String params =
        Arrays.stream(method.getParameterTypes())
            .map(Class::getSimpleName)
            .collect(Collectors.joining(","));
    return method.getName() + "(" + params + ")";
  }

  private static Path findRepoRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null) {
      if (Files.isRegularFile(current.resolve("INTENTIONAL_DIVERGENCES.md"))
          && Files.isDirectory(current.resolve("docs"))) {
        return current;
      }
      current = current.getParent();
    }
    return null;
  }

  private static boolean markdownHasAnchor(String markdown, String anchor) {
    for (String line : markdown.split("\\R")) {
      String trimmed = line.stripLeading();
      if (!trimmed.startsWith("#")) {
        continue;
      }
      int i = 0;
      while (i < trimmed.length() && trimmed.charAt(i) == '#') {
        i++;
      }
      if (i < trimmed.length() && trimmed.charAt(i) == ' ') {
        String heading = trimmed.substring(i + 1).trim();
        if (githubHeadingSlug(heading).equals(anchor)) {
          return true;
        }
      }
    }
    return false;
  }

  private static String githubHeadingSlug(String heading) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < heading.length(); i++) {
      char c = Character.toLowerCase(heading.charAt(i));
      if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
        sb.append(c);
      } else if (c == ' ') {
        sb.append('-');
      }
    }
    return sb.toString();
  }

  private static Map<CellKey, AllowlistEntry> buildAllowlist() {
    Map<CellKey, AllowlistEntry> map = new LinkedHashMap<>();

    // Shared cell sets
    Set<Op> findOps = EnumSet.of(Op.FIND, Op.FIND_ALL);
    Set<Op> replaceOps = EnumSet.of(Op.REPLACE_ALL, Op.REPLACE_FIRST);
    Set<Op> splitOps = EnumSet.of(Op.SPLIT, Op.SPLIT_STREAM);
    Set<Op> replaceAndSplitOps =
        EnumSet.of(Op.REPLACE_ALL, Op.REPLACE_FIRST, Op.SPLIT, Op.SPLIT_STREAM);
    Set<Rep> charSeqReps = EnumSet.of(Rep.STRING, Rep.CHAR_SEQUENCE);
    Set<Rep> allReps = EnumSet.allOf(Rep.class);
    Set<Ctx> zeroAndDiag = EnumSet.of(Ctx.FROM_ZERO, Ctx.DIAGNOSTICS);
    Set<Ctx> opaqueAndNonAnchoring = EnumSet.of(Ctx.OPAQUE_REGION, Ctx.NON_ANCHORING_REGION);

    // 1. Transparent bounds require full-text boundary context and route through the exact NFA.
    String transparentReason =
        "Transparent bounds require full-text boundary context and route through the exact NFA";
    String transparentDoc = "docs/OPAQUE_REGION_BOUNDS.md#rules-shared-by-both-anchoring-modes";
    for (Stage stage :
        EnumSet.of(
            Stage.ANCH_LITERAL,
            Stage.ANCH_CLASS,
            Stage.RI,
            Stage.LA,
            Stage.LIT,
            Stage.SINGLE_CLASS,
            Stage.CLASS_RUN,
            Stage.ONEPASS,
            Stage.ENDREV,
            Stage.WHOLE,
            Stage.REJECT_FIRST,
            Stage.START,
            Stage.REJECT_TAIL,
            Stage.SRS,
            Stage.FWD,
            Stage.DEFER,
            Stage.SANDWICH,
            Stage.LA_AFTER,
            Stage.LAZYCAP,
            Stage.BITSTATE)) {
      allow(
          map,
          findOps,
          charSeqReps,
          EnumSet.of(Ctx.TRANSPARENT_REGION),
          stage,
          Kind.SEMANTIC,
          transparentReason,
          transparentDoc);
    }
    for (Stage stage :
        EnumSet.of(
            Stage.ANCH_LITERAL,
            Stage.ANCH_CLASS,
            Stage.LIT,
            Stage.SINGLE_CLASS,
            Stage.CLASS_RUN,
            Stage.ONEPASS,
            Stage.SHIFT_DFA,
            Stage.REJECT_FIRST,
            Stage.FWD,
            Stage.BITSTATE)) {
      allow(
          map,
          EnumSet.of(Op.MATCHES),
          charSeqReps,
          EnumSet.of(Ctx.TRANSPARENT_REGION),
          stage,
          Kind.SEMANTIC,
          transparentReason,
          transparentDoc);
    }
    for (Stage stage :
        EnumSet.of(
            Stage.ANCH_LITERAL,
            Stage.ANCH_CLASS,
            Stage.LIT,
            Stage.SINGLE_CLASS,
            Stage.ONEPASS,
            Stage.FWD,
            Stage.BITSTATE)) {
      allow(
          map,
          EnumSet.of(Op.LOOKING_AT),
          charSeqReps,
          EnumSet.of(Ctx.TRANSPARENT_REGION),
          stage,
          Kind.SEMANTIC,
          transparentReason,
          transparentDoc);
    }

    // 2. Non-anchoring strict sub-regions make text anchors (^/$) impossible and force multiline
    //    line anchors ((?m)^/$) onto full-text NFA context.
    String nonAnchoringDoc =
        "docs/OPAQUE_REGION_BOUNDS.md#anchoring-disabled-original-input-anchors";
    for (Stage stage : EnumSet.of(Stage.ANCH_LITERAL, Stage.ANCH_CLASS, Stage.ONEPASS)) {
      allow(
          map,
          EnumSet.of(Op.FIND, Op.FIND_ALL, Op.MATCHES, Op.LOOKING_AT),
          charSeqReps,
          EnumSet.of(Ctx.NON_ANCHORING_REGION),
          stage,
          Kind.SEMANTIC,
          "Non-anchoring strict sub-region cannot satisfy start text anchor ^",
          nonAnchoringDoc);
    }
    allow(
        map,
        findOps,
        charSeqReps,
        EnumSet.of(Ctx.NON_ANCHORING_REGION),
        Stage.ENDREV,
        Kind.SEMANTIC,
        "Non-anchoring strict sub-region cannot satisfy end text anchor $",
        nonAnchoringDoc);
    for (Stage stage : EnumSet.of(Stage.FWD, Stage.SANDWICH, Stage.LAZYCAP, Stage.BITSTATE)) {
      allow(
          map,
          findOps,
          charSeqReps,
          EnumSet.of(Ctx.NON_ANCHORING_REGION),
          stage,
          Kind.SEMANTIC,
          "Non-anchoring sub-region with multiline ^/$ requires full-text NFA boundary context",
          nonAnchoringDoc);
    }

    // 3. Start-anchored patterns cannot match at positive search offsets.
    String stateTransitionsDoc = "docs/INVARIANTS.md#matcher-operations-are-state-transitions";
    for (Stage stage : EnumSet.of(Stage.ANCH_LITERAL, Stage.ANCH_CLASS, Stage.ONEPASS)) {
      allow(
          map,
          findOps,
          allReps,
          EnumSet.of(Ctx.FROM_POSITIVE),
          stage,
          Kind.SEMANTIC,
          "Start-anchored patterns cannot match at positive search offsets",
          stateTransitionsDoc);
      allow(
          map,
          EnumSet.of(Op.FIND_FROM),
          charSeqReps,
          EnumSet.of(Ctx.FROM_POSITIVE),
          stage,
          Kind.SEMANTIC,
          "Start-anchored patterns cannot match at positive find(int) offsets",
          stateTransitionsDoc);
    }

    // 4. MINLEN
    allow(
        map,
        new Cell(Op.EXISTS, Rep.UTF8, Ctx.FROM_ZERO),
        Stage.MINLEN,
        Kind.KNOWN_GAP,
        "Pattern.find(Utf8Input) runs LiteralAlternation before minMatchLength when diagnostics are"
            + " off",
        "#1374");

    // 5. ANCH_LITERAL and ANCH_CLASS
    allow(
        map,
        splitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.ANCH_LITERAL,
        Kind.KNOWN_GAP,
        "Split preamble omits start-anchored literal prefix rejection",
        "#1374");
    allow(
        map,
        EnumSet.of(Op.FIND, Op.FIND_ALL, Op.MATCHES, Op.LOOKING_AT),
        charSeqReps,
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.ANCH_CLASS,
        Kind.KNOWN_GAP,
        "Anchored character-class prefix rejection omits the StringRegionInputScanner branch",
        "#1374");
    allow(
        map,
        splitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.ANCH_CLASS,
        Kind.KNOWN_GAP,
        "Split preamble omits start-anchored character-class prefix rejection",
        "#1374");

    // 6. RI (ReverseInnerSearch)
    String strategiesDoc = "docs/ARCHITECTURE.md#execution-strategies";
    allow(
        map,
        findOps,
        charSeqReps,
        opaqueAndNonAnchoring,
        Stage.RI,
        Kind.INTENTIONAL,
        "Reverse-inner search applies only to non-region String searches",
        strategiesDoc);
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.FROM_ZERO, Ctx.FROM_POSITIVE, Ctx.OPAQUE_REGION, Ctx.DIAGNOSTICS),
        Stage.RI,
        Kind.INTENTIONAL,
        "Reverse-inner search is scoped to String Matcher searches without UTF-8 support",
        strategiesDoc);
    allow(
        map,
        EnumSet.of(Op.EXISTS, Op.REPLACE_ALL, Op.REPLACE_FIRST),
        EnumSet.of(Rep.UTF8),
        zeroAndDiag,
        Stage.RI,
        Kind.INTENTIONAL,
        "Reverse-inner search is scoped to String Matcher searches without UTF-8 or matcher-free"
            + " support",
        strategiesDoc);
    allow(
        map,
        new Cell(Op.EXISTS, Rep.STRING, Ctx.FROM_ZERO),
        Stage.RI,
        Kind.INTENTIONAL,
        "Matcher-free String asPredicate does not use ReverseInnerSearch",
        strategiesDoc);
    allow(
        map,
        EnumSet.of(
            Op.FIND,
            Op.FIND_ALL,
            Op.FIND_FROM,
            Op.REPLACE_ALL,
            Op.REPLACE_FIRST,
            Op.REPLACE_FUNCTION),
        charSeqReps,
        EnumSet.of(Ctx.DIAGNOSTICS),
        Stage.RI,
        Kind.KNOWN_GAP,
        "Reverse-inner search is bypassed when runtime diagnostics are enabled",
        "#1374");
    allow(
        map,
        new Cell(Op.EXISTS, Rep.STRING, Ctx.DIAGNOSTICS),
        Stage.RI,
        Kind.KNOWN_GAP,
        "asPredicate delegates to Matcher.find() with diagnostics on, which bypasses reverse-inner",
        "#1374");

    // 7. LA (up-front LiteralAlternation)
    allow(
        map,
        findOps,
        allReps,
        EnumSet.of(Ctx.FROM_POSITIVE),
        Stage.LA,
        Kind.INTENTIONAL,
        "Up-front LiteralAlternation runs only for searches starting at offset 0",
        strategiesDoc);
    allow(
        map,
        EnumSet.of(Op.FIND_FROM),
        charSeqReps,
        EnumSet.of(Ctx.FROM_POSITIVE),
        Stage.LA,
        Kind.INTENTIONAL,
        "Up-front LiteralAlternation runs only for searches starting at offset 0",
        strategiesDoc);
    allow(
        map,
        new Cell(Op.EXISTS, Rep.STRING, Ctx.FROM_ZERO),
        Stage.LA,
        Kind.KNOWN_GAP,
        "Matcher-free String asPredicate skips up-front LiteralAlternation and runs it only after"
            + " DFA",
        "#1374");
    allow(
        map,
        replaceAndSplitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.LA,
        Kind.KNOWN_GAP,
        "String replace and split omit up-front LiteralAlternation and route through DFA engines",
        "#1374");

    // 8. SINGLE_CLASS
    allowMatcherFreeExists(
        map,
        Stage.SINGLE_CLASS,
        Kind.KNOWN_GAP,
        "Matcher-free existence paths do not dispatch to the single-character-class fast path",
        "#1374");

    // 9. CLASS_RUN
    String classRunGapReason =
        "Quantified character-class find fast path runs only on non-region UTF-8 searches; String"
            + " find, split, functional replace, existence, and UTF-8 regions use DFA engines";
    allow(
        map,
        findOps,
        charSeqReps,
        EnumSet.of(
            Ctx.FROM_ZERO,
            Ctx.FROM_POSITIVE,
            Ctx.OPAQUE_REGION,
            Ctx.NON_ANCHORING_REGION,
            Ctx.DIAGNOSTICS),
        Stage.CLASS_RUN,
        Kind.KNOWN_GAP,
        classRunGapReason,
        "#1374");
    allow(
        map,
        EnumSet.of(Op.FIND_FROM),
        charSeqReps,
        EnumSet.of(Ctx.FROM_ZERO, Ctx.FROM_POSITIVE, Ctx.DIAGNOSTICS),
        Stage.CLASS_RUN,
        Kind.KNOWN_GAP,
        classRunGapReason,
        "#1374");
    allow(
        map,
        EnumSet.of(Op.REPLACE_FUNCTION, Op.SPLIT, Op.SPLIT_STREAM),
        charSeqReps,
        zeroAndDiag,
        Stage.CLASS_RUN,
        Kind.KNOWN_GAP,
        classRunGapReason,
        "#1374");
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.CLASS_RUN,
        Kind.KNOWN_GAP,
        "UTF-8 quantified character-class find fast path is skipped when a region is active",
        "#1374");
    allow(
        map,
        new Cell(Op.EXISTS, Rep.STRING, Ctx.DIAGNOSTICS),
        Stage.CLASS_RUN,
        Kind.KNOWN_GAP,
        classRunGapReason,
        "#1374");
    allowMatcherFreeExists(map, Stage.CLASS_RUN, Kind.KNOWN_GAP, classRunGapReason, "#1374");

    // 10. ONEPASS
    allow(
        map,
        EnumSet.of(Op.FIND, Op.FIND_ALL, Op.MATCHES, Op.LOOKING_AT),
        allReps,
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.ONEPASS,
        Kind.KNOWN_GAP,
        "Region runner omits OnePassAnchoredPreparedRunner and falls back to ordinary DFA dispatch",
        "#1374");
    allow(
        map,
        replaceOps,
        charSeqReps,
        zeroAndDiag,
        Stage.ONEPASS,
        Kind.KNOWN_GAP,
        "String replace uses the OnePass fast path only for fully anchored (^...$) patterns",
        "#1374");
    allow(
        map,
        splitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.ONEPASS,
        Kind.KNOWN_GAP,
        "Split delimiter search does not dispatch to OnePassAnchoredPreparedRunner",
        "#1374");
    allowMatcherFreeExists(
        map,
        Stage.ONEPASS,
        Kind.KNOWN_GAP,
        "Matcher-free existence paths do not dispatch to OnePass",
        "#1374");

    // 11. SHIFT_DFA
    allow(
        map,
        EnumSet.of(Op.MATCHES),
        charSeqReps,
        opaqueAndNonAnchoring,
        Stage.SHIFT_DFA,
        Kind.KNOWN_GAP,
        "Region runner omits ShiftDfa for matches() and falls back to matchesCore()",
        "#1374");
    allow(
        map,
        new Cell(Op.MATCHES, Rep.UTF8, Ctx.OPAQUE_REGION),
        Stage.SHIFT_DFA,
        Kind.KNOWN_GAP,
        "UTF-8 region runner omits ShiftDfa for matches() and falls back to matchesCore()",
        "#1374");

    // 12. ENDREV
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.ENDREV,
        Kind.KNOWN_GAP,
        "UTF-8 opaque regions are not treated as independent regions in doFindCore and skip"
            + " end-anchored reverse-first search",
        "#1374");

    // 13. WHOLE
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.WHOLE,
        Kind.KNOWN_GAP,
        "UTF-8 opaque regions are not treated as independent regions in doFindCore and skip the"
            + " whole-input probe",
        "#1374");
    allow(
        map,
        replaceAndSplitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.WHOLE,
        Kind.KNOWN_GAP,
        "String replace and split omit the whole-input (?s).*R.* probe",
        "#1374");

    // 14. REJECT_TAIL
    allow(
        map,
        replaceAndSplitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.REJECT_TAIL,
        Kind.KNOWN_GAP,
        "String replace and split run whole-input reject unconditionally instead of consulting"
            + " FindPlan.rejectMode tail rejection",
        "#1374");

    // 15. SRS (StartRegisterSearch)
    allow(
        map,
        findOps,
        charSeqReps,
        opaqueAndNonAnchoring,
        Stage.SRS,
        Kind.KNOWN_GAP,
        "StartRegisterSearch is skipped when a region is active",
        "#1374");
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.SRS,
        Kind.KNOWN_GAP,
        "StartRegisterSearch is skipped when a UTF-8 region is active",
        "#1374");
    allowMatcherFreeExists(
        map,
        Stage.SRS,
        Kind.INTENTIONAL,
        "Existence searches do not need match start bounds and use the forward existence DFA"
            + " directly",
        strategiesDoc);

    // 16. DEFER (deferred nullable-loop find)
    allow(
        map,
        findOps,
        allReps,
        EnumSet.of(Ctx.FROM_POSITIVE),
        Stage.DEFER,
        Kind.SEMANTIC,
        "Continuation find() resolves the prior match end bound, marking findBoundsObserved and"
            + " disabling nullable-find deferral",
        stateTransitionsDoc);
    allow(
        map,
        findOps,
        charSeqReps,
        opaqueAndNonAnchoring,
        Stage.DEFER,
        Kind.INTENTIONAL,
        "Nullable-loop find deferral is disabled on region searches",
        strategiesDoc);
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.DEFER,
        Kind.INTENTIONAL,
        "Nullable-loop find deferral is disabled on UTF-8 region searches",
        strategiesDoc);
    allow(
        map,
        findOps,
        allReps,
        EnumSet.of(Ctx.DIAGNOSTICS),
        Stage.DEFER,
        Kind.KNOWN_GAP,
        "Nullable-loop find deferral is disabled when runtime diagnostics are enabled",
        "#1374");
    allow(
        map,
        EnumSet.of(Op.FIND_FROM, Op.REPLACE_FUNCTION),
        charSeqReps,
        EnumSet.of(Ctx.DIAGNOSTICS),
        Stage.DEFER,
        Kind.KNOWN_GAP,
        "Nullable-loop find deferral is disabled when runtime diagnostics are enabled",
        "#1374");
    allow(
        map,
        replaceOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.DIAGNOSTICS),
        Stage.DEFER,
        Kind.KNOWN_GAP,
        "Nullable-loop find deferral is disabled when runtime diagnostics are enabled",
        "#1374");
    allow(
        map,
        new Cell(Op.EXISTS, Rep.STRING, Ctx.DIAGNOSTICS),
        Stage.DEFER,
        Kind.KNOWN_GAP,
        "asPredicate delegates to Matcher.find() with diagnostics on, which disables nullable-loop"
            + " deferral",
        "#1374");
    allowMatcherFreeExists(
        map,
        Stage.DEFER,
        Kind.INTENTIONAL,
        "Existence searches do not publish Matcher bounds state and skip nullable-find deferral",
        strategiesDoc);
    allow(
        map,
        replaceAndSplitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.DEFER,
        Kind.INTENTIONAL,
        "Optimized String replace and split consume group-zero bounds directly and skip Matcher"
            + " deferral",
        strategiesDoc);

    // 17. SANDWICH
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.SANDWICH,
        Kind.KNOWN_GAP,
        "UTF-8 opaque regions are not treated as independent regions in doFindCore and fall back"
            + " from DFA sandwich to BitState",
        "#1374");
    allowMatcherFreeExists(
        map,
        Stage.SANDWICH,
        Kind.INTENTIONAL,
        "Existence searches do not need match start bounds and skip DFA sandwich recovery",
        strategiesDoc);

    // 18. LA_AFTER
    allow(
        map,
        replaceOps,
        charSeqReps,
        zeroAndDiag,
        Stage.LA_AFTER,
        Kind.KNOWN_GAP,
        "String replace omits up-front LiteralAlternation and enters LA/LA_AFTER only after"
            + " replaceDfaOptimized bails out and restarts from 0",
        "#1374");
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.LA_AFTER,
        Kind.KNOWN_GAP,
        "UTF-8 opaque regions are not treated as independent regions in doFindCore and cannot reach"
            + " LA_AFTER",
        "#1374");
    allow(
        map,
        EnumSet.of(Op.EXISTS),
        EnumSet.of(Rep.UTF8),
        zeroAndDiag,
        Stage.LA_AFTER,
        Kind.KNOWN_GAP,
        "Matcher-free UTF-8 existence search lacks a post-DFA LiteralAlternation fallback",
        "#1374");
    allow(
        map,
        EnumSet.of(Op.FIND, Op.FIND_ALL, Op.REPLACE_ALL, Op.REPLACE_FIRST),
        EnumSet.of(Rep.UTF8),
        zeroAndDiag,
        Stage.LA_AFTER,
        Kind.INTENTIONAL,
        "Under -Pwork-counters, Utf8InputScanner.indexOfWithin runs linear KMP directly instead of"
            + " the budgeted filtered scan, so up-front LiteralAlternation completes at offset 0"
            + " without yielding to the DFA",
        "docs/INVARIANTS.md#linear-work-and-bounded-state");

    // 19. LAZYCAP
    allow(
        map,
        findOps,
        EnumSet.of(Rep.UTF8),
        EnumSet.of(Ctx.OPAQUE_REGION),
        Stage.LAZYCAP,
        Kind.KNOWN_GAP,
        "UTF-8 opaque regions are not treated as independent regions in doFindCore and skip lazy"
            + " fallback capture deferral",
        "#1374");
    allow(
        map,
        splitOps,
        charSeqReps,
        zeroAndDiag,
        Stage.LAZYCAP,
        Kind.INTENTIONAL,
        "Split paths do not expose Matcher inner capture groups and skip lazy capture deferral",
        strategiesDoc);
    allowMatcherFreeExists(
        map,
        Stage.LAZYCAP,
        Kind.INTENTIONAL,
        "Existence searches do not expose Matcher inner capture groups and skip lazy capture"
            + " deferral",
        strategiesDoc);

    // 20. BITSTATE
    allowMatcherFreeExists(
        map,
        Stage.BITSTATE,
        Kind.INTENTIONAL,
        "Matcher-free existence fallback delegates directly to Nfa after DFA exhaustion instead of"
            + " BitState",
        strategiesDoc);

    return Map.copyOf(map);
  }

  private static void allowMatcherFreeExists(
      Map<CellKey, AllowlistEntry> map, Stage stage, Kind kind, String reason, String tracking) {
    allow(map, new Cell(Op.EXISTS, Rep.STRING, Ctx.FROM_ZERO), stage, kind, reason, tracking);
    allow(map, new Cell(Op.EXISTS, Rep.UTF8, Ctx.FROM_ZERO), stage, kind, reason, tracking);
    allow(map, new Cell(Op.EXISTS, Rep.UTF8, Ctx.DIAGNOSTICS), stage, kind, reason, tracking);
  }

  private static void allow(
      Map<CellKey, AllowlistEntry> map,
      Set<Op> ops,
      Set<Rep> reps,
      Set<Ctx> ctxs,
      Stage stage,
      Kind kind,
      String reason,
      String tracking) {
    for (Op op : ops) {
      for (Rep rep : reps) {
        for (Ctx ctx : ctxs) {
          allow(map, new Cell(op, rep, ctx), stage, kind, reason, tracking);
        }
      }
    }
  }

  private static void allow(
      Map<CellKey, AllowlistEntry> map,
      Cell cell,
      Stage stage,
      Kind kind,
      String reason,
      String tracking) {
    CellKey key = new CellKey(cell, stage);
    if (map.put(key, new AllowlistEntry(cell, stage, kind, reason, tracking)) != null) {
      throw new IllegalStateException("Duplicate allowlist entry for " + key);
    }
  }
}

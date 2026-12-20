# Semantic invariants

These contracts guide changes to SafeRE's parser, compiler, engines, and public
matchers. Read them with the [architecture guide](ARCHITECTURE.md) and
[intentional divergences](../INTENTIONAL_DIVERGENCES.md). The compatibility
policy in [AGENTS.md](../AGENTS.md#correctness-constraints) takes precedence over
an observed JDK implementation detail.

## Linear work and bounded state

For a fixed compiled program, matching work must be linear in input length.
An operation may use a bounded number of linear passes, such as rejection,
range narrowing, and capture extraction. It must not repeatedly run a matcher
from candidate starts, replay unbounded prefixes, or enumerate partitions to
repair a result. Repeated search and replacement need their own progress and
work bounds; a linear inner search alone does not establish those bounds.

Repeated searches charge scans up to the selected match and bounded lookahead to cursor
advancement. When scans overlap beyond that allowance, the matcher uses the exact NFA and records
failures at bounded intervals. Scalar scan units and accelerated scan units carry different
positive charges. Activation compares the excess over the advancing matches' allowance with
the cost of covering the outstanding tail. After short searches that use no cached failure, the
matcher can discard the memo and resume ordinary search once per sequence. If expensive overlap
returns, the matcher can build a new memo. The single retry bounds the additional overlap by a
constant multiple of the remaining region.

A continuation after the final match cannot accept on the same input and bounds. For all
compiler-emitted programs (without `ALT_MATCH`), acceptability past the final match and
previous-match boundary is union-closed over per-thread states: instruction IDs for scalar and
progress-guarded loop programs (queued threads always have enclosing loop registers already set
and non-enclosing registers reset on entry), plus the 16 visit variants of each `\X` instruction
at code-point boundaries (skipping memoization at region offset 0 when `\b{g}` is present so all
memoized searches share positive match start). Dense failure sets use bitmaps, and state-space
width can increase checkpoint spacing by a factor fixed for that program. A later search stops
when all its live states have failed at the checkpoint. Programs with `ALT_MATCH` fall back to
full ordered frontiers. The matcher discards old checkpoints as the cursor advances and resumes
ordinary search when it passes the scanned range. The fixed program bounds the number and size of
keys per checkpoint. The memo uses a 1 MiB promotion threshold for staged observations, committed
checkpoints, and their index. When the estimate exceeds the threshold, it thins the remaining tail
into coarser hierarchical levels while keeping a sliding fine window ahead of the cursor at each
level. For genuinely wide programs whose irreducible per-state proofs (or `ALT_MATCH` frontiers)
exceed the threshold even across those windows, keep those proofs to avoid repeated suffix scans.
With at most five levels, the last stride covers the largest input in at most eight slots for
sparse inputs, and dense inputs have at most 8192 positions. The worst-case storage bound therefore
depends on the program, and the reusable key, unproved-state, and `\X` index scratch buffers are
additional program-dependent workspace.

Use explicit stacks and worklists for user-controlled nesting. Engine state,
capture bookkeeping, caches, Unicode context, and fallback work must each have
a stated bound. A cache key must include every context bit affecting its result;
cache collisions or exhausted budgets must never change semantics.

An accelerator or prefilter that searches a small character set with one
`String.indexOf` per member must use `StringInputScanner.indexOfSmallSet`, which
bounds each member's search to a window that grows geometrically from a short
first window. Unbounded per-member searches rescan an absent or late member to
the end of the input at every match or candidate of another member, making
search quadratic. The one exception is a check that runs only from the start of
the input, such as the small-set reject prefilter, because it makes at most one
pass per member per search sequence.

A multi-offset literal filter may alternate an interior-literal scan with an exact
common-prefix or small ASCII leading-class scan. After rejecting an interior hit
at `h`, a later hit cannot imply a start before `h + 1 - maxOffset`. Search the
leading filter from that floor, and resume interior scanning no earlier than the
next leading candidate plus `minOffset`. Both scan floors advance monotonically;
a cached leading candidate avoids rescanning it while it remains above the floor.
Statically unselective leading classes use the plain multi-offset loop. Short
tails retain the original filter. Several consecutive fresh leading scans with
short skips disable the filter for the rest of the call. Reusing the cached
candidate does not count as a scan. The filter supplies only a lower bound.

A reverse-inner literal search (`ReverseInnerSearch`) keeps both single-call and
repeated `find()` work linear through four guards:

- **Forward watermark:** after a failed forward confirmation scan stops at `stop`,
  any later literal hit strictly before `stop` hands over to the ordinary path
  instead of rescanning `[start, stop)`.
- **Reverse watermark:** after a refuted hit at `lastHit`, a later hit's backward
  prefix scan hands over if it would step left of `lastHit`. In DFA mode, the
  reverse prefix scan allows one extra unit of slack so a prefix boundary assertion
  can observe the unit at `lastHit` and terminate on the literal's witness.
- **Pause bound (`Matcher.reverseInnerResume`):** after any hand-over — including
  one triggered by a start-of-input confirmation bailout or an ambiguous prefix
  start — the search records the furthest position it read (`maxTouched`, folding
  in any start-of-input confirmation stop) and does not run again until a later
  `find()` starts at or past that position. After a successful match whose forward
  confirmation scan read more than `OVERSHOOT_SLACK` units past the match end, the
  search pauses until that scan's stop position.
- **Adaptive backoff hand-over:** `AdaptiveBackoff` (`AcceleratorPolicy.REVERSE_INNER`)
  quarantines dense or mostly refuted literal hits back to the ordinary path.
  Selection only decides whether reverse-inner runs; it cannot change match results.
  Dense single-unit pivots start with a reduced initial strike budget (`InitialState.NEUTRAL`)
  so three consecutive refuted hits hand over on a fresh matcher.

## Captures survive compilation

Two patterns recognizing the same language can have different captures.
Parsing, simplification, and compilation must preserve group numbering,
participation, bounds, alternation priority, greediness, and retained values
under repetition. A group in a zero-count repetition keeps its number but does
not participate. Unmatched captures use `-1` bounds; empty captures have equal
nonnegative bounds.

Finite and unbounded nullable repetitions accept an empty iteration and stop the
current invocation once its minimum is satisfied. Required empty iterations
still count toward that minimum. General nullable finite lowering retains
invocation-local progress state; unguarded copy expansion requires a proof of
contextual equivalence for the authority being claimed. Forward DFA compilation
enforces empty-stop without loop registers by splitting epsilon-reachable nodes
of each nullable loop body so zero-width exits leave the loop while consuming
exits continue; when within the instruction budget, this makes the DFA
authoritative for prioritized group-zero bounds across `matches()`,
`lookingAt()`, `find()`, replacement, and `split()`, with inner captures
resolved on demand by the guarded program on the selected match slice. If
empty-stop expansion exceeds the instruction budget, compilation falls back to
an unguarded existence DFA that may only establish whole-region `matches()`
success and reject non-matches.

Empty-stop preserves full-match existence in the supported dialect. In any
finite successful execution, an empty iteration with later iterations can be
removed when the total remaining count still meets the minimum. Repeating this
removal leaves no empty iteration followed by another iteration once the minimum
is met. Each removal preserves input positions and assertion context; captures
cannot influence recognition because backreferences and capture conditions are
unsupported. Apply the argument inside nested invocations as well. Guarded paths
are already unguarded paths, so the languages coincide. This proof permits
`matches()` to publish the fixed whole-region bounds, but says nothing about
which prioritized prefix, search result, or capture vector wins.

A successful flattened DFA search can defer exact selection for a full-input
`find()`. The exact engine resumes from the original search lower bound with
the same input and assertion context. The DFA endpoint is only a sizing hint.
Resolving bounds or continuing the search performs the exact selection once
without replaying the DFA search.

Capture results belong to the selected prioritized path. Losing paths must not
leak their writes into that result. Compiler transformations involving nested,
nullable, lazy, or bounded repetitions need capture-aware tests, including a
suffix that forces the engine to abandon a path.

Matcher-free Boolean searches can use a flattened DFA to prove existence for
nullable-loop programs. The existence DFA can stop at any accepting state.
Existence and prioritized DFAs keep separate state caches so acceptance metadata
cannot change prioritized results. A Boolean search exposes no witness bounds or
captures.

Deferred extraction may fill unresolved captures for an already selected match.
It must preserve match identity and use the same input, pattern, region, bounds,
and priority as the original search. Public `group`, replacement, and snapshot
operations must not reconstruct capture history with additional searches over
candidate partitions. If an optimization cannot preserve these contracts, use
an eligible capture-capable engine.

When every accepting execution of the compiled program must execute a unique,
acyclic `CAPTURE` instruction for every user register at a fixed width from
match start or match end in the active representation (UTF-16 code units or
UTF-8 bytes, accounting for surrogates, case folding, and UTF-8 `U+FFFD`
replacement widths), deferred and replacement capture resolution may derive all
registers arithmetically from exact group-zero bounds without re-running a
capture engine or reading the input. Derivation checks a minimum-span guard and
falls back to an exact capture engine whenever the analysis rejects the
representation or the span guard fails. Because derivation makes capture reads
O(numCaptures) with no search pass, inner-capture access on a derivable
representation suppresses the sticky capture-demand hint so later searches stay
on boundary-first engines. Suppression is per representation: if a pattern is
derivable in only one representation (for example UTF-16 but not UTF-8),
accessing inner captures through the non-derivable representation still records
the shared `Pattern` hint.

Group-zero producers (the literal, literal-alternation, and ShiftDfa runners)
may run for a pattern with user groups only when the analysis derives every
group in both representations, since one prepared runner serves String and
UTF-8 matchers. They publish exact group-zero bounds and leave inner captures
unresolved, so the first inner-capture read derives them. Opaque-region
`matches()` and `lookingAt()` resolve captures before restoring the full input,
so they derive within the operation.

Capture consumption history is an adaptive Pattern hint, independent of whether
captures were already resolved. Group-zero access and internal bookkeeping do
not imply inner-capture demand. Known operation requirements have operation
scope. Hints must not change result semantics or bypass engine eligibility.

## Engines agree on public observations

Every execution path must distinguish what it can establish:

| Role | Authority |
|---|---|
| Filter | Reject an impossible match or skip impossible starts |
| Partial result | Supply only the bounds or other fields it has proved |
| Complete result | Supply the selected match and all promised captures |

A successful filter is not proof of an exact match. DFA rejection, start
detection, group-zero bounds, and capture extraction have separate capability
requirements. Fast paths need semantic eligibility checks as well as size or
performance checks.

An assertion-free reverse DFA without progress registers recognizes the exact
reversed language. An unambiguous leftmost start and a single legal terminal
endpoint therefore establish group-zero bounds; inner captures still require
the exact engine. Matcher and matcher-free searches share this proof, independent
of candidate length. Unproved candidates share a forward-verification eligibility
gate before BitState/NFA fallback. A reverse accepting state may skip unread
prefix input only when every code-point equivalence class returns to the identical
frontier and no assertion or progress state depends on the skipped context.
Derived language-proof flags must be excluded from semantic state-cache keys and
regenerated with states after a cache reset. Skipped input must not count as
scanned progress toward a DFA cache-reset budget.

A reverse-inner literal search (`ReverseInnerSearch`) is sound for leftmost-first
semantics only when its top-level decomposition `P · L · S` satisfies the
leftmost-first witness condition (`ReverseInnerSearch.Rejection.C1`): `L` is an
exact literal made of Unicode scalar values (no case-fold expansion beyond each
rune itself), and some code point `w` of `L` cannot be matched
by any consuming leaf of `P`. This is the condition `rust-lang/regex` uses in
`has_no_earlier_match` (PR #1364), checked exactly on code points.

*Proof sketch.* Let `k` be the smallest offset in `L` where `w` occurs. For any
two occurrences of `L` at `h < p`, we must have `p > h + k`: otherwise
`0 <= (h + k) - p < k` would force `L[(h + k) - p] = text[h + k] = w`,
contradicting minimality of `k`. Now let `h` be the first occurrence of `L` at or
after `from`, and consider any match `[s, e)` of `P · L · S` with `s >= from`
whose `P` part spans `[s, p)` and whose `L` part starts at `p >= h`. If `p > h`,
then `p > h + k`; since `P` cannot consume `text[h + k] = w`, the match must start
at `s > h + k >= h`. Every match using `p = h` starts at `s <= h`, strictly left
of every match using a later occurrence. Because `P` and `L · S` are concatenated
without backreferences and prefix assertions depend only on input text, the
leftmost start `s_min >= from` of `P` ending at `h` matches the whole pattern if
and only if `L · S` matches from `h`. Thus a confirmed match from `s_min` is the
exact leftmost-first match, and a refuted hit (no prefix start, or failed forward
confirmation from `s_min`) proves no match starts in `[from, h]`. When handing
over after a refuted hit at `h`, the ordinary path resumes at `h + firstUnits`
(the UTF-16 width of `L`'s first code point), so an astral literal never resumes
at an interior low surrogate.

The proof only needs every assertion in `P · L · S` to depend on the text and
the position alone, so line, text-end and word-boundary assertions may appear in
the suffix `S`, which the anchored forward confirmation evaluates in context.
`\G` and grapheme assertions don't qualify and stay excluded, and end assertions
stay out of `P`, which the reverse prefix search would have to evaluate at the
hit.

Without this condition, reverse-inner can return a non-leftmost match. For
example, `(?:xaab|a)ab` on `"xaabab"` finds the first occurrence of `"ab"` at
index 2, walks backward to index 1 via `a`, and returns `"aab"` (`[1, 4)`),
missing the true leftmost match `"xaabab"` (`[0, 6)`), whose prefix `xaab`
contains the earlier `"ab"` hit.

Disabling an optimization must preserve the observable API trace: booleans,
bounds, captures, snapshots, replacement output, and later searches.
`EnginePathContract` and `EnginePathOptions` describe and exercise these roles;
the String and UTF-8 engine equivalence tests compare forced paths. Comparisons
between engines belong in tests, not in production result selection.

String programs containing scalar consumers and `\b{g}` assertions search new
candidate starts by code point. A boundary assertion does not make the low
surrogate of an intact pair a new scalar candidate. The initial Java-index cursor
can still explicitly designate a low surrogate, including at a region start or
after empty-match progress. Start acceleration must preserve this distinction.
Consuming `\X` programs choose their UTF-16 candidate-start stepping from the
source pattern, matching `java.util.regex`: patterns without supplementary
stepping constructs try every UTF-16 offset so they can find suffix-local
grapheme clusters, while patterns with supplementary stepping constructs step
unanchored candidates (including at a region end) by code point, keeping only
the initial search cursor eligible inside a surrogate pair. String reject
prefilters and start accelerators follow the same candidate-start policy.

## Matcher operations are state transitions

Treat pattern, input, region, bounds, current result, deferred captures, search
cursor, append position, and mutation tracking as separate state components.
Clearing a result does not necessarily reset the next-search cursor.

- Success publishes a coherent result; failure invalidates match observations
  according to the public contract and documented divergences.
- Reset and region changes clear stale deferred state and reset the applicable
  search and replacement positions.
- Pattern changes invalidate pattern-dependent caches. Preserve the overall
  match and clear inner captures as specified in the
  [usePattern policy](../INTENTIONAL_DIVERGENCES.md#match-state-after-matcherusepattern).
- Bounds changes must preserve an existing match. Resolve pending captures
  under the old bounds, or prove that deferred resolution is independent of
  the changed bounds.
- Reading a group must not advance the search or replacement cursor.
- Match snapshots must remain independent of subsequent matcher mutation.
- Result streams and functional replacements must detect prohibited callback
  mutation under their API contract.

The `\G` assertion compares against a position fixed for the entire operation. Successful
operations establish the next boundary; empty-match cursor advancement does not move it.
Initial/reset searches use the region beginning, while `find(int)` uses its explicit start.
Engine input views translate the boundary into their own coordinates. Patterns containing
`\G` use exact NFA/BitState execution and eager captures; DFA, OnePass, and deferred
capture paths remain ineligible until they carry the same assertion context.

Empty-match progress depends on the representation: String matching uses Java
indices, while UTF-8 matching advances at scalar boundaries. Test terminal empty
matches, failed full matches, and bounds changes as sequences, not only as
isolated return values. `MatcherStateMachineTraceTest` and
`Utf8MatcherStateMachineTest` exercise those transitions.

## Replacement uses the same match sequence

Replacement must use the canonical search sequence, including empty-match
progress. A fast path must produce equivalent output and final matcher state.
`appendReplacement` consumes a valid current match and advances the append
position without changing the next-search cursor. Capture substitution must
observe the same values as group access. UTF-8 sinks receive borrowed ranges
whose lifetimes and ownership follow the [UTF-8 contract](UTF8.md).

## Parsing preserves source meaning

The supported dialect is Java-oriented, with explicitly documented extensions
and exclusions in [syntax and compatibility](SYNTAX.md). An inherited RE2 parser
feature is not sufficient reason to accept RE2-specific syntax.

For character classes, distinguish source tokens from their set membership.
Normalize comments-mode trivia and zero-width quoted syntax before classifying
the next token. Only a character-class item consumes first-item state. A range
requires scalar endpoints; nested classes and property sets are expressions,
not scalar endpoints. Escaped ampersands are literals; raw intersection syntax
must retain its source role. Do not reconstruct that role from the resulting
character set.

Preserve the specified precedence of escapes, grouping, ranges, union, and
intersection. Negation and case closure must compose with those operations.
Use both compile/error tests and membership tests: acceptance alone does not
show that a class means the right thing. Differential matrices should vary
nesting, quoting, comments, ranges, intersections, flags, and malformed forms.
Use public JDK APIs as the oracle and keep SafeRE's parser model independent of
private JDK implementation structure.

## Unicode and boundary context

Character consumption, boundary visibility, and anchoring bounds are distinct.
All String consumers, including `\X`, decode within the matcher region: a complete
surrogate pair is one code point, while a half exposed at either edge is unpaired.
No consuming construct can extend the region end. Opaque execution uses an
independent region input; with anchoring enabled, its matching results, captures,
and find sequences equal substring matching with translated offsets. Disabling
anchoring exposes the original input only to line and text anchors. Transparent
bounds extend assertion context, not consumption. An unreachable `\X` alternative
must not change an ordinary branch's anchored result or captures. See the
[opaque region specification](OPAQUE_REGION_BOUNDS.md).

Unicode matching uses code points while public coordinates follow the input
representation. Grapheme assertions may classify a complete code point in their
visible context even when ordinary consumption stops inside it. Cache grapheme
context with bounded work instead of scanning backward through arbitrary
prefixes for each query. The detailed String contract is in [graphemes and regions](GRAPHEME_REGIONS.md).

## Verification

Use JDK differential tests for comparable behavior, SafeRE expected results for
approved divergences, forced-path tests for engine equivalence, and work
counters or scaling tests for complexity. Fuzzing and exhaustive sweeps discover
cases; systematic regression tests protect the behavioral class. See the
[testing guide](TESTING.md) for selecting and running checks.

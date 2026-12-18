# Multi-pattern matching

SafeRE includes `PatternSet`, a SafeRE-only feature that matches multiple
patterns using a shared automaton. Use it to classify text against a set of rules:

```java
import java.util.List;
import org.safere.PatternSet;

PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
int id0 = builder.add("error.*timeout");
int id1 = builder.add("warning.*disk");
int id2 = builder.add("info.*startup");
PatternSet set = builder.compile();

List<Integer> matches = set.match("error: connection timeout");
// matches contains id0
```

`add` returns the pattern ID used in the result list. `match` returns matching
IDs; `matches` answers whether any pattern matches. `size`, `pattern(id)`, and
`flags(id)` let callers inspect the compiled set. The set reports pattern membership,
not capture groups or individual match positions.

Each pattern can carry its own `Pattern` flags. They have the same meaning as in
`Pattern.compile(regex, flags)` and apply only to that pattern, so a set can mix
case-sensitive and case-insensitive rules:

```java
PatternSet.Builder builder = new PatternSet.Builder(PatternSet.Anchor.UNANCHORED);
int id0 = builder.add("error.*timeout", Pattern.CASE_INSENSITIVE);
int id1 = builder.add("^WARN", Pattern.MULTILINE);
PatternSet set = builder.compile();

set.match("ERROR: connection Timeout"); // contains id0, not id1
```

`add(pattern)` is equivalent to `add(pattern, 0)`. Inline flags such as `(?-i)`
still override the flags passed to `add`. As with `Pattern.compile`, `CANON_EQ`
and unknown flag bits are rejected with `IllegalArgumentException`.

Choose an anchor mode when creating the builder:

| Mode | Meaning |
|---|---|
| `UNANCHORED` | A pattern may match anywhere in the input. |
| `ANCHOR_START` | A pattern must match from the beginning. |
| `ANCHOR_BOTH` | A pattern must match the entire input. |

The shared DFA normally checks DFA-compatible patterns in one pass. Patterns
that require exact matching after simplification (such as consuming grapheme
clusters `\X` or the previous-match boundary `\G`) run individually alongside
the shared DFA, and matching indices are merged in ascending order. If the DFA
state budget is exhausted, SafeRE falls back to checking individual patterns.
Fallback `Pattern` instances are compiled lazily on first use with
`PatternSet`'s non-capturing parse flags and cached across calls. Matching
remains linear in input length for a fixed set of patterns.

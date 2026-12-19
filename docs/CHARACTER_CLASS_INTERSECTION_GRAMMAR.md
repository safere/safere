# Character-Class Intersection Grammar

This document specifies the character-class
tokenization and set-expression behavior for [issue #868](https://github.com/safere/safere/issues/868).
Its token definitions, ordered parsing rules, set operations,
and [compatibility restriction](#compatibility-restriction-for-v)
determine the result for every class expression once existing escape decoding
has identified each scalar or set-valued escape. Where the current parser
differs, the parser should be repaired to follow this specification. The
comparison sections illustrate the rules. Escape validity and
decoding, Unicode character properties, case folding, and character
membership outside class set expressions retain their existing definitions.

The [JDK 26 `Pattern` character-class
section](https://docs.oracle.com/en/java/javase/26/docs/api/java.base/java/util/regex/Pattern.html#cc)
explicitly ranks literal escape, nested-class grouping, range, implicit union,
and intersection from highest to lowest precedence. Thus ranges bind before
union, which binds before intersection. That table does **not** define how to
tokenize an ampersand run or whether a missing intersection operand is legal.
The lexical and operand rules below are SafeRE choices.

Scan the source from left to right using the rules below to produce these
tokens. Escape decoding and quote recognition occur during this scan, not in
a separate pass over the source.

| Token | Source spelling |
| --- | --- |
| `SCALAR(cp)` | An ordinary code point, a scalar escape such as `\x{61}` or `\-`, or one code point emitted by `\Q...\E`. The token carries the code point and whether it was protected by an escape or quote. |
| `SET(class)` | A predefined or property escape such as `\d` or `\p{Lu}`. |
| `OPEN`, `CLOSE` | Unescaped `[` and `]`. |
| `NEGATE` | An unescaped, unquoted `^` promoted from the first emitted token after `OPEN`. |
| `DASH` | Unescaped `-`. |
| `AMP` | One unescaped `&`, retained until range parsing decides whether to consume it as an endpoint. |
| `AND` | Two adjacent `AMP` tokens recognized at an item boundary after range parsing. |

At each source position, apply the first applicable scanning rule:

1. Inside a quote, consume `\E` and leave quoting mode if it is next.
   Otherwise, emit the next code point as a protected `SCALAR`. No comments,
   escapes, or punctuation are interpreted inside a quote except its closing
   `\E`. A quote without a closing `\E` consumes the rest of the source.
2. Outside a quote, skip COMMENTS-mode whitespace when that mode is active.
3. Outside a quote, an unescaped `#` starts a comment when COMMENTS mode is
   active. Consume it and all following text up to, but excluding, the next
   comment terminator or end of input. Use the existing COMMENTS and UNIX_LINES
   definitions of whitespace and comment terminators. Resume ordinary scanning
   at the terminator. Comment contents emit no tokens. Neither `\Q` nor any
   other escape inside a comment is interpreted or validated.
4. Outside a quote or comment, consume `\Q` and enter quoting mode if it is
   next. Otherwise, a backslash invokes the existing escape decoder, which
   consumes the complete escape and emits a protected `SCALAR` or a `SET`.
   An unsupported or malformed escape encountered here is a lexical error.
5. Otherwise, emit the next raw code point using the token definitions above.

Emitted tokens are never rescanned as source syntax. In particular, escaped
or quoted `#`, whitespace, brackets, hyphens, and ampersands are protected
scalars. A `\Q\E` emits zero tokens, as do ignored whitespace and comments.
For the `\v` compatibility check, retain the identity of the escape and
whether the scanner skipped COMMENTS-mode whitespace or a comment between
it and the next token. An empty quote alone does not set this flag.
Apply the positional rules below to the emitted tokens, so all such zero-token
syntax has been removed **before** deciding whether punctuation is in a special
position.

This gives one rule for all zero-token constructs. They do not change which
token is first in a class, first in an intersection operand, or next to an
operator. In particular, a raw `^` becomes `NEGATE` when it is the first
emitted token after `OPEN`, even if ignored whitespace, a comment, or `\Q\E`
appeared between them. Elsewhere raw `^` is a scalar. A raw `]` is reclassified
from `CLOSE` to `SCALAR(']')` when it is the first emitted token after `OPEN`
or `NEGATE`, following the existing Java-compatible rule.

Retain every raw ampersand as an `AMP` until parsing consumes it. There is no
restriction on ampersand-run length. At an item boundary, two adjacent `AMP`
tokens form `AND`. Otherwise a single `AMP` is a scalar. Range parsing may
consume an `AMP` as an endpoint before the next item boundary is reached.
Escaped or quoted ampersands are protected scalars and never form `AND`.
Thus `[&-&&A]` parses `&-&` as a range followed by literal `&` and `A`, while
`[&-&&&A]` parses the same range followed by `AND` and `A`. In `[a&&&b]`,
the first pair forms `AND` and the third ampersand is a scalar in the right
operand. In `[a&&&&b]`, two consecutive `AND` operators leave an operand
without an item, which is a syntax error.

For example, the following pattern contains an actual newline:

```regex
(?x)[a#\Q
&&a]
```

The comment consumes `#\Q`. Its `\Q` does not enter quoting mode. The emitted
class tokens are those of `[a&&a]`, so the class matches `a`. This follows
SafeRE's existing [rule for quoting constructs inside comments](../INTENTIONAL_DIVERGENCES.md#quoting-constructs-inside-comments).

The class-negation positional rule follows the same lexical normalization used
for `AND`.
It also matches how [Rust regex-syntax skips verbose-mode whitespace before
checking class negation](https://github.com/rust-lang/regex/blob/1.13.1/regex-syntax/src/ast/parse.rs#L2022).
Rust regex does not supply the `\Q\E` case. Applying the same rule to an
empty quote is our choice. Observed JDK 26 treats `(?x)[ ^a]` as a class
containing `^` and `a`, but treats `[\Q\E^a]` as a negated class. The
rule deliberately treats both as negated. It does not make the meaning of
`^` depend on which zero-token spelling preceded it.

The tokens have this structural grammar:

```text
class        ::= OPEN NEGATE? expression CLOSE
expression   ::= union (AND union)*
union        ::= item+
item         ::= nested-class | SET | scalar | range
nested-class ::= class
range        ::= scalar DASH scalar
scalar       ::= SCALAR | DASH | AMP
AND          ::= AMP AMP
```

Apply these parsing rules in order after normalization.
`scalar` is one code point, including a literal `DASH` or `AMP` in
scalar position. `AND` is recognized only at an item boundary. An `AMP` that
is already consumed as a range endpoint is no longer available to form it.
These rules resolve every overlap in the structural grammar:

1. At a class opening, consume `NEGATE` if present. Only here may the first
   `CLOSE` be reclassified as a literal `SCALAR(']')`. A later `CLOSE` ends the
   class. Reaching the end of input first is an error.
2. At each item boundary, check for `CLOSE`, then `AMP AMP`, then `OPEN` and
   `SET`, then a scalar. On `CLOSE`, reject an empty current union, finish the
   class, and return its set. On `AMP AMP`, reject an empty current union,
   finish that operand, consume both ampersands, and start a new union. A lone
   `AMP` is a literal scalar. A nested class or `SET` contributes one item,
   even if its resulting set is empty.
3. For a scalar item, consume one `SCALAR`, `DASH`, or `AMP`. If the next token
   is `DASH` and the token after that is scalar, consume both and form a range.
   The endpoint may be the first `AMP` in an ampersand run of any length. Reject a
   range whose first code point exceeds its last. Do not retry it as literals.
   If the token after `DASH` is `SET`, reject the malformed range. Otherwise
   add the first scalar as one item, leaving `DASH` for the next item boundary.
4. Validate a range against its decoded endpoint code points before expanding
   it under the active flags. Expand each scalar, range, and `SET` using the
   existing character-class rules for those flags, including case folding,
   before any union or intersection. A nested class contributes its fully
   evaluated set, including its own negation. Union the resulting item sets
   within each operand, intersect every operand from left to right, then apply
   this class's `NEGATE`, if present, to the result. Every operand must contain
   at least one syntactic item. An item whose set is empty still counts.

For example, `[&-&&A]` parses as the range `&-&`, then literal `&` and `A`.
`[a-&&a]` forms the reversed range `a-&` and is rejected. `--b` forms the
range `-` through `b`. `a-\d` rejects because `\d` is set-valued, while
`-\d`, `a-[b]`, and `a-b-\d` remain valid. An escaped or quoted `&` is a
scalar, so `[a&&\&b]` has a two-ampersand operator followed by a literal
ampersand. Ignored COMMENTS-mode trivia and empty `\Q\E` do not split a raw
ampersand run.

## Compatibility restriction for `\v`

The grammar treats `\v` like `\w`. On its own, it would accept `[\v-z]`
as vertical whitespace, a literal hyphen, or `z`. For backward compatibility,
the JDK interprets that pattern as the range from U+000B through `z`.
For example, the JDK range includes `a`. SafeRE rejects the ambiguous spelling
to avoid silently changing which inputs match. This restriction is a deliberate
exception to uniform normalization. See the [compatibility rationale](../INTENTIONAL_DIVERGENCES.md#v-next-to-a-range-hyphen-in-character-classes).

When a `SET` item comes from `\v` and the next token is `DASH`, reject the
class unless the scanner skipped COMMENTS-mode whitespace or a comment
between them. This applies even to a trailing hyphen. The ordinary range
rule already rejects `\v` as an upper endpoint because it denotes a set.

| Pattern | SafeRE result |
| --- | --- |
| `[\v-z]`, `[\v-]`, `[\v\Q\E-z]` | Reject under the compatibility restriction |
| `(?x)[\v -z]` | Accept vertical whitespace, `-`, or `z` |
| `[\t-\v]` | Reject a set-valued range endpoint |
| `[\x0B-z]` | Accept the range from vertical tab through `z` |
| `[\v\-z]` | Accept vertical whitespace, `-`, or `z` |

## Grammar examples

These rules give the following decisions without inspecting the resulting
character set for emptiness:

| Pattern | Result |
| --- | --- |
| `[a-\d]` | Reject. A set-valued escape cannot end a range |
| `[z-a]` | Reject. Reversed range |
| `(?x)[ ^a]` | Valid negated class. Matches `b` and `^`, not `a` |
| `[\Q\E^a]` | Valid negated class. Matches `b` and `^`, not `a` |
| `[b&&[a]&]` | Valid. The right operand is the union of `[a]` and literal `&`. The intersection is empty. |
| `[a&&-b]` | Valid. `{a} ∩ {'-', 'b'}` is empty |
| `(?i)[A&&a]` | Valid. Each operand is case-folded before intersection, so matches `A` and `a` |
| `[a&&[b&&c]]` | Valid. The nested class counts as an item, and the intersection is empty |
| `[&&a]` | Reject. Missing left operand |
| `[a&&]` | Reject. Missing right operand |
| `[a&&&b]` | Valid. `{a} ∩ {'&', 'b'}` is empty |
| `[a&&&&b]` | Reject. Consecutive `AND` operators leave a missing operand |
| `[ab&&&b]` | Valid. `{'a', 'b'} ∩ {'&', 'b'}` matches `b` |
| `[a&&&]` | Valid. `{a} ∩ {'&'}` is empty |
| `[a&&\&b]` | Valid. `{a} ∩ {'&', 'b'}` is empty |
| `[a&&\Q&\Eb]` | Valid. `{a} ∩ {'&', 'b'}` is empty |
| `[a&&\Q\E&b]` | Valid. Removing the empty quote gives `[a&&&b]`, an empty intersection |
| `[a-&&a]` | Reject. Reversed range from `a` to `&` |
| `[&-&&b]` | Valid. Matches `&` and `b` |
| `[&-&&A]` | Valid. Matches `&` and `A` |
| `[&-&&&A]` | Valid. Range `&-&` followed by `AND A` gives `{'&'} ∩ {'A'}`, which is empty |
| `(?x)[&- & & &A]` | Valid. Removing whitespace gives `[&-&&&A]`, an empty intersection |
| `[&-&&&&A]` | Valid. Range `&-&` followed by `AND`, literal `&`, and `A` matches `&` |
| `(?x)[a- ]` | Valid. Matches `a` and `-` after whitespace is removed |
| `(?x)[a- [b]]` | Valid. Matches `a`, `-`, and `b` after whitespace is removed |

The grammar describes intersection composition and the scalar/range boundary.
The existing rules for escapes, properties, flags, case folding, and Unicode
membership remain separate.

## Comparison with SafeRE before issue #868

The following table compares the grammar with SafeRE at `773f029b` and
Rust `regex` 1.13.1. An empty set matches no character.

| Pattern | SafeRE at `773f029b` | Rust | Grammar |
| --- | --- | --- | --- |
| `[a&&-b]` | Reject | Empty set | Empty set |
| `[a&&&b]` | Reject | Empty set | Empty set |
| `[ab&&&b]` | Reject | `b` | `b` |
| `[&-&&&A]` | Empty set | Empty set | Empty set |
| `(?x)[&- & & &A]` | Empty set | `&`, `A` | Empty set |
| `(?x)[ ^a]` | `^`, `a` | All except `a` | All except `a` |
| `[\Q\E^a]` | All except `a` | Reject | All except `a` |
| `(?x)[a- ]` | `a`, `-` | `a`, `-` | `a`, `-` |
| `(?x)[a- [b]]` | `a`, `-`, `b` | Reject | `a`, `-`, `b` |

[PR #1434](https://github.com/safere/safere/pull/1434) handles the caret
rule separately. The two range examples preserve the existing
[bracket rules after ignored text](../INTENTIONAL_DIVERGENCES.md#bracket-roles-after-ignored-range-trivia).

## Rust regex comparison

Observed with Rust `regex` 1.13.1 using full-string matches. Rust's
[documented class syntax](https://docs.rs/regex/1.13.1/regex/#character-classes)
supports ranges, union, and intersection, but not Java's `\Q...\E` quoting.

For the intersection edge cases examined here, the grammar largely
matches Rust's behavior, with these intended differences:

- Ignored COMMENTS-mode whitespace and comments disappear before operator
  recognition. Rust requires the two ampersands of `&&` to be adjacent in the
  source. Our grammar can recognize them across ignored text. Empty quotes
  likewise have no effect on our token stream.
- Every intersection operand must contain at least one syntactic item. We
  reject `[&&a]`, `[a&&]`, and `[a&&&&b]`, which Rust accepts. An operand that
  contains an item but evaluates to an empty set remains valid.
- Java's `\Q...\E` quoting is supported. Rust rejects that escape syntax.
- A hyphen before a nested class can be literal. `[a-[b]]` matches `a`, `-`,
  and `b`. This agrees with observed JDK 26.0.2 behavior. Rust rejects it.
- Rust recognizes `--` as set difference and `~~` as symmetric difference.
  In `[a&&--b]`, Rust intersects `{a}` with the empty set before subtracting
  `{b}`, so the class matches nothing. Our grammar treats `--b` as the range
  from `-` through `b`, so the intersection matches `a`.

This describes the compared intersection cases, not equivalence between the
two engines' complete character-class dialects. The rules above define the
behavior independently of Rust.

| Pattern | Rust result | Grammar result |
| --- | --- | --- |
| `[a-&&a]` | Rejects a reversed range | Rejects the reversed range `a-&` |
| `[&-&&b]` | Accepts. Matches `&` and `b` | Accepts. Matches `&` and `b` |
| `[&-&&A]` | Accepts. Matches `&` and `A` | Accepts. Matches `&` and `A` |
| `[&-&&&A]` | Accepts as an empty class | Accepts as an empty class `{'&'} ∩ {'A'}` |
| `(?x)[&- & & &A]` | Accepts. Matches `&` and `A` | Accepts as an empty class, just like `[&-&&&A]` after whitespace is removed |
| `(?x)[a- &&a]` | Rejects a reversed range | Rejects the reversed range `a-&` |
| `[a-\Q\E&&a]` | Rejects unsupported `\Q` escape | Removes the empty quote, then rejects the reversed range `a-&` |
| `(?x)[ ^a]` | Accepts as a negated class. Matches `b` and `^`, not `a` | Accepts as a negated class. Matches `b` and `^`, not `a` |
| `[\Q\E^a]` | Rejects unsupported `\Q` escape | Removes the empty quote, then accepts a negated class matching every character except `a` |
| `(?x)[a- ]` | Accepts. Matches `a` and `-` | Accepts. Matches `a` and `-` |
| `(?x)[a- [b]]` | Rejects an invalid range | Accepts. Matches `a`, `-`, and `b` |
| `[a&&&b]` | Accepts as an empty class | Accepts as an empty class `{a} ∩ {'&', 'b'}` |
| `[a&&&]` | Accepts as an empty class | Accepts as an empty class `{a} ∩ {'&'}` |
| `[ab&&&b]` | Accepts. Matches `b` | Accepts. Matches `b` |
| `(?x)[a&& &b]` | Accepts as an empty class | Accepts as an empty class, just like `[a&&&b]` after whitespace is removed |
| `[a&&&&b]` | Accepts as an empty class | Rejects. Consecutive `AND` operators leave a missing operand |

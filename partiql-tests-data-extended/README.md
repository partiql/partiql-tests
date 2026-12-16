This directory contains additional tests that are not formally defined within the PartiQL specification. This suite may assume additional features which are not included in the conformance test suite.

## Extensions assumed by the character string type cases

The `character-string-types.ion` and `character-string-type-names.ion` files here assume three extensions. None of them is a PartiQL or SQL-2023 form:

- `CAN_CAST(x AS <type>)`, `CAN_LOSSLESS_CAST(x AS <type>)` and `TRY_CAST(x AS <type>)`, which take the same type targets as `CAST`.
- A type as the value of a named argument: `f(t: VARCHAR(3))`. In these cases `f` stands for a function that takes a named type argument `t`, so that a bad length is the only error.
- `CHAR`, `CHARACTER` and `VARCHAR` read as names where a value is expected, although SQL reserves them.

The last two fit together by position:
- In the value of a named argument, a character string type spelling (one or two words, with or without a length) is read as the type. So `f(t: VARCHAR())` fails to parse there, though it would parse as a call.
- Everywhere else a value is expected, such as a positional argument or an operand of `COUNT(DISTINCT ..)`, `TRIM` or `SUBSTRING`, `CHAR`, `CHARACTER` and `VARCHAR` on their own are names. So `UPPER(varchar)` reads the variable `varchar`.

Features this suite relies on include:

- the `IS [NOT] DATE`, `IS [NOT] TIME` and `IS [NOT] TIMESTAMP` type predicates (`eval/primitives/operators/is-datetime-type.ion`).
- the three extensions the character string type cases assume, listed under "Extensions assumed by the character string type cases" above.


# PartiQL typing tests

Each test case types a statement and asserts the type of its result, or that type checking
fails. The cases are language-neutral: every implementation can run them with a runner of
its own. The schema is `typing-schema.isl`; the validator in `partiql-tests-validator`
checks every file here against it.

- `catalogs/**.ion`: catalog documents. Each `catalog::{name, tables}` declares tables by
  their path in the catalog (namespace parts, then the table's name) and the type of their
  value.
- `cases/**.ion`: test documents. A case gives `name` (unique across all cases),
  `statement`, `session` (the current `catalog`, and the current namespace `path` in it), and
  `assert`, one assertion.
- A table's `path` parts and a catalog's `name` are exact names. How a name in a statement
  matches them (for example, an unquoted name matching regardless of case) is the language's
  name resolution, which the cases test. So that no case depends on how an ambiguity is
  resolved, two catalogs, or two tables of a catalog, may not have names that differ only in
  case, and a table's path may not also be the namespace of another table.
- A table's type is a collection (`bag` or `array`) of rows or structs, or a single value
  (a table may name one row, for example). `dynamic` and `unknown` are not allowed as a table's
  type or as its element type, and a row in a table's type may not have an empty or repeated
  column name.
- A namespace is a list with exactly one annotation, its name: `'ns'::[ ... ]`.

## Types

A type is written with every parameter explicit, so a runner needs no defaults to read it:
- `dynamic` (statically unknown; compared exactly like any other type, so a runner must
  infer `dynamic` itself, it is not a wildcard), `unknown` (a NULL or MISSING literal), `bool`, `tinyint`,
  `smallint`, `integer`, `bigint`, `real`, `double`, `string`, `date`, and `struct` (an open
  struct, fields unknown);
- `{type: float, precision}` (an approximate numeric of binary precision `precision`, as in
  SQL's `FLOAT(p)`), `{type: variant, encoding}` (a value embedded in another data format such
  as `"ion"`, opaque to typing),
- `{type: decimal | numeric, precision, scale}`, `{type: char | varchar | blob | clob,
  length}`, `{type: time | time_tz | timestamp | timestamp_tz, precision}` and
  `{type: interval, qualifier, precision}`, with `fractional_precision` too when the
  qualifier ends in seconds;
- `{type: array | bag, element}`, `{type: map, key, value}`, and `{type: row, fields: [{name,
  type}, ..]}` (a closed, ordered row, its fields in order);
- `unspecified: [..]` lists the parameters a statement left out (`CAST(x AS DECIMAL)`). The
  values written beside it are the defaults of the run that recorded the case. SQL leaves
  such defaults to the implementation, so they are not part of the expected result: a runner
  compares the type without the values of the listed parameters. An implementation may
  compare them too, as a stricter check of its own.

## Absent values and unions

- NULL and MISSING are absent values, not types: every type admits them. A type therefore
  says nothing about nullability, and types are compared without it. `unknown` is the type of
  an expression that can only be absent, such as a NULL or MISSING literal.
- The grammar has no union type. Where an expression may have values of several different
  types (for example a CASE whose branches are an integer and a string), its type is written
  `dynamic`.

Nullability is still part of a type's domain in the language (a column can be declared
`foo INT NOT NULL`). Leaving it out of these types follows the behavior of the existing
partiql-lang-kotlin 1.x typer, from which the recorded cases come. It may change: a future
revision of this format may add nullability to types, and that change would be backward
incompatible (it would increment `typing_format_version`).

## Assertions

- `{result: TypeCheckSuccess, type}`: type checking succeeds and the result has exactly
  `type`. For a query, its output columns are the fields of the row type in it.
- `{result: TypeCheckFail, location?, codes?}`: type checking fails. That is all a runner
  checks. `location` and `codes` are informational: implementations report positions and
  error codes differently, so a case carries them only as data from the run that recorded it,
  and no runner is required to check them. `location` is where the first error was reported:
  a 1-based `line` and `column`, and a `length`, with columns and lengths counted in Unicode
  code points.

The cases under `cases/examples/` illustrate the format.

## Version

The format's version is `typing_format_version` in the header of `typing-schema.isl`; this is
version 1. The data files carry no version of their own: the schema and the data change
together in one commit, and the validator checks the data against the schema beside it.
A change that would reject files written for the previous version increments the version.

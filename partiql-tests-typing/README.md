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
- A table's `path` parts and a catalog's `name` are exact, case-sensitive names. How a name in a
  statement matches them (for example, an unquoted name matching regardless of case) is the
  language's name resolution, which the cases test.

## Types

A type is written with every parameter explicit, so a runner needs no defaults to read it:
- `dynamic` (statically unknown), `unknown` (a NULL or MISSING literal), `bool`, `tinyint`,
  `smallint`, `integer`, `bigint`, `real`, `double`, `string`, `date`, and `struct` (an open
  struct, fields unknown);
- `{type: decimal | numeric, precision, scale}`, `{type: char | varchar | blob | clob,
  length}`, `{type: time | time_tz | timestamp | timestamp_tz, precision}` and
  `{type: interval, qualifier, precision, fractional_precision?}`;
- `{type: array | bag, element}`, `{type: map, key, value}`, and `{type: row, fields: [{name,
  type}, ..]}` (a closed, ordered row, its fields in order);
- `unspecified: [..]` lists the parameters a statement left out (`CAST(x AS DECIMAL)`). The
  values written beside it are the defaults the case was recorded with; SQL leaves such
  defaults to the implementation, so a runner may compare them or skip them, and says which.

## Assertions

- `{result: TypeCheckSuccess, type}`: type checking succeeds and the result has exactly
  `type`. For a query, its output columns are the fields of the row type in it.
- `{result: TypeCheckFail, location?, codes?}`: type checking fails. `location` (1-based
  `line` and `column`, `length` in characters) is where the first error is reported.
  `codes` is informational: error codes differ between implementations, so a case carries
  them only as data from the run that recorded it, and no runner is required to check them.

The cases under `cases/examples/` illustrate the format.

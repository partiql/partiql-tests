# PartiQL typing tests

Each test case types a statement and asserts the type of its result, or that type checking
fails. The cases are language-neutral: every implementation can run them with a runner of
its own. The schema is `typing-schema.isl`; the validator in `partiql-tests-validator`
checks every file here against it.

- `catalogs/**.ion`: catalog documents. Each `catalog::{name, tables}` declares tables by
  their path in the catalog (namespace parts, then the table's name) and the type of their
  value.
- `cases/**.ion`: test documents. A case gives `name` (unique across all cases),
  `statement`, `session` (the current `catalog`, and the current namespace `path` in it; an
  omitted `path` is the catalog's root namespace), and
  `assert`, one assertion.
- A table's `path` parts and a catalog's `name` are exact names. How a name in a statement
  matches them (for example, an unquoted name matching regardless of case) is the language's
  name resolution, which the cases test. So that no case depends on how an ambiguity is
  resolved, two catalogs, or two tables of a catalog, may not have names that differ only in
  case, and a table's path may not also be the namespace of another table.
- Every declared catalog is reachable by name, not only the session's: a name in a statement
  may start with a catalog's name (`aws.ddb.pets` while the session's catalog is `pql`). A name
  is resolved in the session's catalog and namespace first, and only then as a catalog name,
  so a table in the current namespace named like a catalog (`b`) is that table.
- A table's type is a collection (`bag` or `array`) of any type other than `dynamic` or
  `unknown`, or a single value (a table may name one row, for example). `dynamic` and `unknown`
  are not allowed as a table's type, nor as the element type at any level of nested
  collections (`bag` of `array` of `dynamic` is rejected too), and a row in a table's type may
  not have an empty column name or two column names that differ only in case.
- A table may be marked `ambiguous: true` (the marker is otherwise omitted). It is for test
  tables that are ambiguous on purpose: a row anywhere in the table's type has repeated column
  names, or names that differ only in case, or the table's own type is `dynamic` (for example a
  union of several row types). A marked table is exempt from exactly those two rules, for every
  row in its type. It is not exempt from the others: a collection of `dynamic`, an `unknown`
  type and an empty column name are still rejected. The validator also rejects the marker on a
  table that does not need it. A query over such a table is typed by the ambiguity rule in
  "Typing mode".
- A namespace is a list with exactly one annotation, its name: `'ns'::[ ... ]`.
- A map's key type is a scalar type or `dynamic`. It may not be a collection, a row, a struct,
  a map, or `unknown` (a map key is never absent).
- A type nests at most 32 levels deep, counted from the type itself (`bag` of `row` of
  `integer` is 3 levels), and a document at most 256 levels.

## Which suite a failing statement belongs to

`partiql-tests-data/fail/static-analysis` holds statements that fail static analysis with no
catalog or session (`StaticAnalysisFail`). A failing typing case (`TypeCheckFail`) is for a
statement whose failure depends on its catalog or session, such as the types of the tables it
reads. A statement belongs to one suite, not both, and a runner treats both kinds of failure as
a static-analysis failure.

## What the expected types are

The expected types are recorded results of an existing reference typer, reviewed against the
rules of this format. Where the specification would allow a more
precise type (a union for a CASE of an integer and a string, or a non-nullable type), the
format's rules decide: such a type is written `dynamic`, and nullability is left out. A typer
that infers the more precise type fails such a case. Marking those cases, like `unspecified`
marks implementation-defined parameters, is not part of this version; a future version may add
it.

## Types

A type is written with every parameter explicit, so a runner needs no defaults to read it:
- `dynamic` (statically unknown; compared exactly like any other type, so a runner must
  infer `dynamic` itself, it is not a wildcard), `unknown` (an expression absent by its form;
  see "Absent values and unions"), `bool`, `tinyint`, `smallint`, `integer`, `bigint`, `real`,
  `double`, `string`, `date`, and `struct` (an open struct, fields unknown);
- `{type: float, precision}` (an approximate numeric of binary precision `precision`, as in
  SQL's `FLOAT(p)`; the standard spelling of binary precision 24 is `real` and of 53 is
  `double`, so `float` with precision 24 or 53 is not allowed), and `{type: variant,
  encoding}` (a value embedded in another data format such as `"ion"`, opaque to typing);
- `{type: decimal | numeric, precision, scale}`, `{type: char | varchar | blob | clob,
  length}`, `{type: time | time_tz | timestamp | timestamp_tz, precision}` and
  `{type: interval, qualifier, precision}`, with `fractional_precision` too when the
  qualifier ends in seconds;
- `{type: array | bag, element}`, `{type: map, key, value}`, and `{type: row, fields: [{name,
  type}, ..]}` (a closed row, its fields listed in order; name resolution over a `row`
  follows the ambiguity rule in "Typing mode");
- `unspecified: [..]` lists the parameters a statement left out (`CAST(x AS DECIMAL)`), and the
  values written beside them are the defaults. Where SQL fixes the default, the value is
  compared like any other: scale 0 (`DECIMAL(p)`), `char` length 1, `time` and `time_tz`
  precision 0, `timestamp` and `timestamp_tz` precision 6, interval leading precision 2 and
  fractional seconds precision 6. Where SQL leaves the default to the implementation, the
  value is not part of the expected result, and a runner compares the type without it:
  `decimal`/`numeric` precision, `varchar` length, `blob`/`clob` length, and `float`
  precision. An implementation may compare these too, as a stricter check of its own.

## Typing mode

The cases assume strict typing, the type-checking counterpart of `EvalModeError`. A function or
operator applied to arguments of the wrong type is a type error. For example, with a string
column `note`, a case for `SELECT o.note > 5 FROM orders AS o` asserts `TypeCheckFail`; the
comparison is not typed as MISSING (`unknown`), as the permissive mode of the specification
(section 7.1) would type it. Permissive typing is out of scope for this
version of the format: in permissive mode such errors are deferred to evaluation, which leaves
little for static typing to assert. A case carries no mode field. If permissive cases are added
later, that is a new format version.

An ambiguous column reference types as `dynamic`. A column reference that matches more than
one column of a row, under the language's name resolution (for example an unquoted
`t.definition` over columns `definition`, `definition` and `DEFINITION`), has type `dynamic`.
A reference that matches exactly one column (over the same columns, the quoted, case-sensitive
`t."DEFINITION"`) has that column's type. Any path into a table whose own type is `dynamic` is
`dynamic`. The rule applies to every `row`. This version does not settle a reference that
matches no column of a row with repeated column names (`t."Definition"` over the same
columns), and no case asserts one.

Equality and ordering differ. `=` and `<>` are defined across all types, so comparing values of
different types (`CURRENT_USER = 5`) is not a type error. The ordering comparisons (`<`, `<=`,
`>`, `>=`) are defined only between comparable types, so `o.note > 5` (a string and a number)
is a type error.

## Absent values and unions

- NULL and MISSING are absent values, not types: every type admits them. A type therefore
  says nothing about nullability, and types are compared without it. `unknown` is the type of
  an expression that is absent by its form, and only of such an expression. An expression is
  absent by its form when it is:
  - a NULL or MISSING literal;
  - a CASE whose every THEN result, and its ELSE (an omitted ELSE is ELSE NULL), is absent by
    its form;
  - a COALESCE whose every argument is, a NULLIF whose first argument is, or a CAST of one;
  - any other operator or function applied to an argument that is absent by its form, except
    those defined on absent values: the IS predicates, AND and OR.

  The bullets for CASE, COALESCE, NULLIF and CAST are the only rules for those forms: an
  absent operand or condition does not make a CASE absent by its form (`CASE WHEN NULL THEN
  1 ELSE 2 END` and `CASE NULL WHEN 1 THEN 'a' ELSE 'b' END` are `integer` and `string`).

  Nothing else is evaluated: not a condition, and not the value of an operand that is not
  absent by its form. So `1 + NULL`, `CASE x WHEN 'a' THEN NULL END` and
  `CASE WHEN TRUE THEN NULL ELSE NULL END` are `unknown`, while `NULLIF(1, 1)` is not (its
  first argument is not absent by its form). No recorded case asserts `unknown` for such an
  expression: the reference results record another type for each, so they are left out (see
  "Recorded cases").
- A type is the declared type of an expression, as SQL defines it (ISO/IEC 9075-2, the rules
  of `<case expression>` and of the result of data type combinations). Constant conditions are
  not evaluated, so `CASE WHEN FALSE THEN 'a' END` is `string`, `NULLIF(1, 1)` is `integer`,
  and `CASE WHEN FALSE THEN 0 WHEN TRUE THEN 'a' END` is `dynamic`. A typer that folds them
  infers a narrower type and fails such a case; see also "What the expected types are", which
  states the same for every more precise type.
- A `row` lists every field that can be present, including a field whose value may be MISSING
  at runtime. Such a field is dropped from the tuple when it is built (specification section
  6.1.4), but the type keeps it: every type admits MISSING, so the field's type already says it
  may be missing. For example, `SELECT MISSING AS a` has a row with the field `a` of type
  `unknown`.
- The grammar has no union type. Where an expression may have values of several different
  types (for example a CASE whose branches are an integer and a string), its type is written
  `dynamic`.

Nullability is still part of a type's domain in the language (a column can be declared
`foo INT NOT NULL`). Leaving it out of these types follows the behavior of the existing
reference typer, from which the recorded cases come. It may change: a future
revision of this format may add nullability to types, and that change would be backward
incompatible (it would increment `typing_format_version`).

## Assertions

- `{result: TypeCheckSuccess, type}`: type checking succeeds and the result has exactly
  `type`. For a query whose element type is a row, its output columns are that row's fields.
- `{result: TypeCheckFail, location?, codes?}`: type checking fails. That is all a runner
  checks. `location` and `codes` are informational: implementations report positions and
  error codes differently, so a case carries them only as data from the run that recorded it,
  and no runner is required to check them. `location` is where the first error was reported:
  a 1-based `line` and `column`, and a `length`, with columns and lengths counted in Unicode
  code points.

The cases under `cases/examples/` are hand-written: `basics.ion` illustrates the format, and
`ambiguity.ion` applies the ambiguity rule (see "Typing mode") to the tables marked
`ambiguous: true`.

## Recorded cases

The cases under `cases/typer/` and `cases/inputs/`, and the catalogs other than
`catalogs/examples.ion`, are generated, not hand-written. An exporter derives them from the
recorded reference typing results:
- `typer/` holds the cases of the reference's typer test suite, one document per group;
- `inputs/` holds the cases of that suite's input files, one document per input group;
- the catalogs hold the tables of the recorded typing environment, typed by the catalog
  rules: 54 of its 55, as the ordered variant of `closed_duplicates_struct` is not written
  (see below). Some are read by no recorded case (for example the tables of
  `catalogs/b.ion`). Three are marked `ambiguous: true`; the hand-written cases in
  `cases/examples/ambiguity.ion` read them.

The catalog rules resolve the source declarations, which this format records only after
resolution. Some source distinctions therefore collapse:
- a declared `float32` becomes `double`;
- a string declared with a length (`VARCHAR(10)`, `CHAR(10)`) becomes `string`, without the
  length;
- an unconstrained integer becomes `numeric(38, 0)`, an unconstrained decimal `decimal(38, 0)`;
- a union of several types becomes `dynamic`;
- a closed struct becomes a `row` whether or not it was declared ordered;
- an open struct becomes `struct`, without its declared fields. For example every table of
  `catalogs/tpc_ds.ion` is a `bag<struct>`, though its source declares the columns.

The source also declares `pql` `main.closed_ordered_duplicates_struct`, an ordered variant of
`main.closed_duplicates_struct`. This version of the format does not model the difference: it
has no unordered closed row, so both resolve to the same `row`. That is a known gap, not an
equivalence: name resolution over ordered structs is not modeled, and under it a reference
to a repeated column could resolve to the first matching column rather than be ambiguous. The
reference results have no enabled result over the ordered variant, so it is not written.

The exporter renames the columns below, in `pql` `t_item` and `numbers`, after their resolved
type. No other column is renamed, so some names still give a source type rather than the
resolved one (for example `ints`, an `array<numeric(38, 0)>`). `t_decimal_5_3` was declared
`decimal(10, 5)` despite its name; the `_b` keeps it apart from `t_decimal_10_5`.

| source name | recorded name |
|---|---|
| `t_int` | `t_numeric_38_0` |
| `t_decimal` | `t_decimal_38_0` |
| `t_decimal_5_3` | `t_decimal_10_5_b` |
| `t_float32` | `t_double_from_float32` |
| `t_float64` | `t_double` |
| `t_varchar_10`, `t_varchar_5` | `t_string_from_varchar_10`, `t_string_from_varchar_5` |
| `t_char_10`, `t_char_5` | `t_string_from_char_10`, `t_string_from_char_5` |
| `t_num_exact`, `t_str` | `t_dynamic_num_exact`, `t_dynamic_str` |
| `float32s`, `nullable_float32s` | `doubles_from_float32`, `nullable_doubles_from_float32` |

A statement that reads a renamed column uses the recorded name, so its text differs from the
source statement's.

Only results the format can state are included: typing successes whose result type the
record gives, and the typing failures of "Failures to confirm" below. These kinds of result
are left out for now:
- results that carry typing warnings (other than those failures, most of which carry some);
- results whose plan the format cannot check (other than those failures);
- results that conflict with the format's rules: a FROM over a single row, which strict
  typing rejects; an expression absent by its form (see "Absent values and unions") recorded
  as other than `unknown`; a set operation over DATE and TIMESTAMP; TUPLEUNION (or the spread
  of `SELECT *`) recorded as `dynamic`; arithmetic dispatched at run time over an operand of no
  static numeric type;
- results whose type is implementation-defined, such as aggregate result types and decimal
  precision caps;
- results with a column name the implementation derived, such as `_1`;
- results that read a table path two catalogs both declare, where the record does not say
  which catalog it read; without the catalog, the expected type cannot be checked. This
  removes most of the reference's name-resolution cases over catalog `b`, whose `b.b` is
  also declared by `aws`, and the cases over `T`, which `aggregations` and `subqueries` both
  declare (tracked in https://github.com/partiql/partiql-tests/issues/184);
- statements that do not parse (including those the reference reports as an internal
  error), or that are not exactly one statement;
- failures that only report a feature or an internal limitation of the reference (other
  than the failures below);
- set-operation failures over literal bags that combine an integer column with a column of
  `dynamic` type (see "Failures to confirm");
- duplicates of another case (the same statement, session and expected type).

The reference results were recorded in the reference typer's default mode, not a strict one.
Strict typing (see "Typing mode") is approximated by leaving out every result that carries
a typing warning (other than the failures under "Failures to confirm") and every result that
breaks one of the format's rules. A strict typer may
therefore still reject a statement the reference typed without a warning; such a case is a
candidate for correction. Regenerate these files rather
than editing them by hand; the first line of each says so. The exporter is maintained
outside this repository.

### Failures to confirm

`cases/inputs/tpc_ds.ion` holds 21 `TypeCheckFail` cases. Each is a TPC-DS query that the
reference rejects. It reports functions it does not provide (`SUBSTR`, `STDDEV_SAMP`, `ROUND`
with a scale, `ROLLUP`, `GROUPING`), or it rejects set operations over open structs as
incompatible; every such rejection is followed by an internal error of the reference, which
`codes` does not list: it lists typing error codes only. `codes` holds the errors the reference reported, and
it can stop at the first set-operation error, so it is not the full list of what a query
needs: `tpc_ds/query02` lists only `SET_OP_SCHEMA_INCOMPATIBLE` though it also calls `ROUND`
with a scale. Most also carry typing warnings for columns the reference
cannot resolve over the open-struct tables. The queries read tables of `catalogs/tpc_ds.ion`, so they
are typing cases even where the error is a missing function. They are valid TPC-DS, and a conforming
typer is expected to type them, so a typer that accepts one of these queries fails that case.
Two of the functions they call, `SUBSTR` and `ROUND` with a scale, are common extensions, not
PartiQL or SQL-2023 functions (the standard form of the first is `SUBSTRING`), and
`STDDEV_SAMP`, `ROLLUP` and `GROUPING` are standard SQL the PartiQL specification does not yet
cover. So this version does not settle whether a typer must accept those calls; #183 decides
whether such a case becomes a success or is rewritten with the standard function.
The cases record the reference result as it is, so that a change in it shows. A TODO comment
before each case links the follow-ups: https://github.com/partiql/partiql-tests/issues/183 and
an issue of the reference, with its release. Once the reference types the queries, the
regenerated cases become `TypeCheckSuccess` cases, or are left out if the result still carries
a typing warning. Their names change with them: as for every generated case, a name ends in the
result (`tpc_ds/query02 fails` becomes `tpc_ds/query02 is <type>`), so a runner that keys a
skip or pending list by name sees the old case go and a new one come.

These are the only recorded failures among the typing cases. A recorded failure whose statement
reads no table needs no catalog, so it belongs in `partiql-tests-data/fail/static-analysis`
(see "Which suite a failing statement belongs to"). Eight recorded set-operation failures over
literal bags are there, in `query/set-op/schema-mismatch.ion`. The three that combine an
integer column with a column whose values differ in type (so `dynamic`) are still left out:
the `dynamic` column may hold integers at run time, so whether a typer may reject them
statically is not settled.

### Revisions and corrections

These files were generated by exporter revision `1bc5fb5` from reference typing
results recorded at reference commit `6c6e2225b1f2dbe0592c9844337bf65bedd052ee`, the commit
of its 1.6.1 release named in the TODO comments. The exporter
is not public, so its revision cannot be looked up from this repository. Elsewhere the reference is
described by its behavior; only the TODO comments of the cases under "Failures to confirm"
link its issue. The two revisions identify the generating inputs for the
maintainers who regenerate the files. A later
regeneration that changes an expected type records its new revisions here, so the change can
be traced to the exporter or to the reference results.

To report a wrong expected type, or to propose a correction, open an issue in this
repository naming the case. A correction reaches the files on the next regeneration: the
exporter is changed, or the case is held out, and the files are regenerated. Hand edits are
not merged, because the next regeneration would undo them.

## Version

The format's version is `typing_format_version` in the header of `typing-schema.isl`; this is
version 1. The data files carry no version of their own: the schema and the data change
together in one commit, and the validator checks the data against the schema beside it.
A change that would reject files written for the previous version increments the version.

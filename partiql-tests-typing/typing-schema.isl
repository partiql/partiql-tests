schema_header::{
    // The typing test format's version. It changes when a change to this schema would reject
    // files written for an earlier version; see README.md.
    typing_format_version: 1
}

// Typing tests: a statement, the session it is typed in, and the result type it must get,
// or the fact that type checking must fail. The tables a statement can name are declared
// in the catalog documents under `catalogs/`. See README.md in this directory.

//
// Types. Every parameter is explicit: a runner needs no defaults to read a type.
//

type::{
    name: Type,
    one_of: [
        AtomicType,
        ExactNumericType,
        LengthType,
        DatetimeType,
        CollectionType,
        RowType,
        MapType,
        IntervalType,
        IntervalSecondType,
        FloatType,
        VariantType
    ]
}

// Types without parameters. `dynamic` is any value (its type is not known statically);
// `unknown` is the type of a NULL or MISSING literal; `struct` is an open struct whose
// fields are not known.
type::{
    name: AtomicType,
    type: symbol,
    annotations: closed::[],
    valid_values: [
        dynamic, unknown, bool, tinyint, smallint, integer, bigint, real, double, string,
        date, struct
    ]
}

// `unspecified` lists the parameters a statement left out (e.g. `CAST(x AS DECIMAL)`); the values
// written beside it are then the defaults. A default SQL fixes is compared (and the validator
// checks the value is that default); an implementation-defined one is not (see README.md).
// Each type allows only its own parameters; the validator also rejects a repeated entry.

type::{
    name: ExactNumericType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [decimal, numeric], occurs: required },
        // No upper bound: exact numerics past 38 digits stay exact. The validator checks
        // scale <= precision.
        precision: { type: int, valid_values: range::[1, max], occurs: required },
        scale: { type: int, valid_values: range::[0, max], occurs: required },
        unspecified: {
            type: list,
            container_length: range::[1, 2],
            element: { type: symbol, valid_values: [precision, scale] }
        }
    }
}

// An approximate numeric with a binary precision, as in SQL's FLOAT(p). `real` and `double` are
// the standard spelling of binary precision 24 and 53, so the validator rejects `float` with
// precision 24 or 53.
type::{
    name: FloatType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [float], occurs: required },
        precision: { type: int, valid_values: range::[1, max], occurs: required },
        unspecified: {
            type: list,
            container_length: 1,
            element: { type: symbol, valid_values: [precision] }
        }
    }
}

// A value embedded in another data format, opaque to typing; `encoding` names the format (for
// example "ion").
type::{
    name: VariantType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [variant], occurs: required },
        encoding: { type: string, codepoint_length: range::[1, max], occurs: required }
    }
}

type::{
    name: LengthType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [char, varchar, blob, clob], occurs: required },
        length: { type: int, valid_values: range::[1, max], occurs: required },
        unspecified: {
            type: list,
            container_length: 1,
            element: { type: symbol, valid_values: [length] }
        }
    }
}

type::{
    name: DatetimeType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [time, time_tz, timestamp, timestamp_tz], occurs: required },
        precision: { type: int, valid_values: range::[0, 9], occurs: required },
        unspecified: {
            type: list,
            container_length: 1,
            element: { type: symbol, valid_values: [precision] }
        }
    }
}

type::{
    name: CollectionType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [array, bag], occurs: required },
        element: { type: Type, occurs: required }
    }
}

// A closed, ordered row: its fields in order, duplicates kept.
type::{
    name: RowType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [row], occurs: required },
        fields: { type: list, element: Field, occurs: required }
    }
}

type::{
    name: Field,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        name: { type: string, occurs: required },
        type: { type: Type, occurs: required }
    }
}

// The validator also requires the key type to be a scalar type or `dynamic` (not a collection,
// row, struct, map or `unknown`), and bounds every type at 32 levels of nesting.
type::{
    name: MapType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [map], occurs: required },
        key: { type: Type, occurs: required },
        value: { type: Type, occurs: required }
    }
}

// An interval without a seconds field: no fractional seconds precision.
type::{
    name: IntervalType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [interval], occurs: required },
        qualifier: {
            type: symbol,
            valid_values: [
                year, month, day, hour, minute, year_to_month, day_to_hour, day_to_minute,
                hour_to_minute
            ],
            occurs: required
        },
        precision: { type: int, valid_values: range::[1, 9], occurs: required },
        unspecified: {
            type: list,
            container_length: 1,
            element: { type: symbol, valid_values: [precision] }
        }
    }
}

// An interval ending in seconds: its fractional seconds precision is required.
type::{
    name: IntervalSecondType,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [interval], occurs: required },
        qualifier: {
            type: symbol,
            valid_values: [second, day_to_second, hour_to_second, minute_to_second],
            occurs: required
        },
        precision: { type: int, valid_values: range::[1, 9], occurs: required },
        fractional_precision: { type: int, valid_values: range::[0, 9], occurs: required },
        unspecified: {
            type: list,
            container_length: range::[1, 2],
            element: { type: symbol, valid_values: [precision, fractional_precision] }
        }
    }
}

//
// Catalog documents (`catalogs/**.ion`).
//

type::{
    name: TypingCatalogDocument,
    type: document,
    element: TypingCatalog,
    content: closed
}

type::{
    name: TypingCatalog,
    type: struct,
    annotations: closed::required::[catalog],
    content: closed,
    fields: {
        name: { type: string, codepoint_length: range::[1, max], occurs: required },
        tables: { type: list, element: Table, occurs: required }
    }
}

// A table: its name within the catalog (namespace parts, then the table's own name) and the
// type of the table's value.
type::{
    name: Table,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        path: {
            type: list,
            container_length: range::[1, max],
            element: { type: string, codepoint_length: range::[1, max] },
            occurs: required
        },
        type: { type: Type, occurs: required },
        // `true` marks a test table that is deliberately ambiguous: a row in its type repeats column
        // names, or names that differ only in case, or its own type is `dynamic`. Such a table is
        // exempt from the validator's rules against those two things only; see README.md. Omitted
        // otherwise (`false` is not allowed).
        ambiguous: { type: bool, valid_values: [true], annotations: closed::[] }
    }
}

//
// Test documents (`cases/**.ion`).
//

type::{
    name: TypingTestDocument,
    type: document,
    element: { one_of: [TypingTestCase, TypingNamespace] },
    content: closed
}

type::{
    name: TypingNamespace,
    type: list,
    container_length: range::[1, max],
    element: { one_of: [TypingTestCase, TypingNamespace] },
    content: closed
}

type::{
    name: TypingTestCase,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        name: { type: string, occurs: required, codepoint_length: range::[1, 350] },
        // Not empty; the validator also rejects a statement that is blank after trimming.
        statement: { type: string, codepoint_length: range::[1, max], occurs: required },
        session: { type: Session, occurs: required },
        // One assertion. The cases assume strict typing (a wrongly typed argument is a type
        // error, see README.md), so there is no mode field and a list would only allow
        // contradictions.
        assert: { type: TypingAssertion, occurs: required }
    }
}

// The session a statement is typed in: the current catalog and the current namespace in it. An
// omitted `path` is the catalog's root namespace.
type::{
    name: Session,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        catalog: { type: string, codepoint_length: range::[1, max], occurs: required },
        // Not empty: the root namespace is written by omitting `path`, so it has one form.
        path: {
            type: list,
            container_length: range::[1, max],
            element: { type: string, codepoint_length: range::[1, max] }
        }
    }
}

type::{
    name: TypingAssertion,
    one_of: [TypeCheckSuccessAssertion, TypeCheckFailAssertion]
}

// Type checking succeeds and the statement's result has exactly `type` (for a query, its
// output columns are the fields of the row type in it).
type::{
    name: TypeCheckSuccessAssertion,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        result: { type: symbol, valid_values: [TypeCheckSuccess], occurs: required },
        type: { type: Type, occurs: required }
    }
}

// Type checking fails; that is all a runner checks. `location` and `codes` are informational:
// no runner is required to check them. `location` is where the first error was reported: a
// 1-based line and column, and a length, with columns and lengths in Unicode code points.
type::{
    name: TypeCheckFailAssertion,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        result: { type: symbol, valid_values: [TypeCheckFail], occurs: required },
        location: { type: Location },
        codes: {
            type: list,
            container_length: range::[1, max],
            element: { type: string, codepoint_length: range::[1, max] }
        }
    }
}

type::{
    name: Location,
    type: struct,
    annotations: closed::[],
    content: closed,
    fields: {
        line: { type: int, valid_values: range::[1, max], occurs: required },
        column: { type: int, valid_values: range::[1, max], occurs: required },
        length: { type: int, valid_values: range::[0, max], occurs: required }
    }
}

schema_footer::{
}

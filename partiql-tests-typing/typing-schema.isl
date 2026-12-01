schema_header::{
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
        IntervalType
    ]
}

// Types without parameters. `dynamic` is any value (its type is not known statically);
// `unknown` is the type of a NULL or MISSING literal; `struct` is an open struct whose
// fields are not known.
type::{
    name: AtomicType,
    type: symbol,
    valid_values: [
        dynamic, unknown, bool, tinyint, smallint, integer, bigint, real, double, string,
        date, struct
    ]
}

// The parameters a statement left unspecified (e.g. `CAST(x AS DECIMAL)`), whose explicit
// values above are then the defaults.
type::{
    name: Unspecified,
    type: list,
    element: { type: symbol, valid_values: [precision, scale, length, fractional_precision] }
}

type::{
    name: ExactNumericType,
    type: struct,
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [decimal, numeric], occurs: required },
        precision: { type: int, valid_values: range::[1, 38], occurs: required },
        scale: { type: int, valid_values: range::[0, 38], occurs: required },
        unspecified: Unspecified
    }
}

type::{
    name: LengthType,
    type: struct,
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [char, varchar, blob, clob], occurs: required },
        length: { type: int, valid_values: range::[1, max], occurs: required },
        unspecified: Unspecified
    }
}

type::{
    name: DatetimeType,
    type: struct,
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [time, time_tz, timestamp, timestamp_tz], occurs: required },
        precision: { type: int, valid_values: range::[0, 9], occurs: required },
        unspecified: Unspecified
    }
}

type::{
    name: CollectionType,
    type: struct,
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
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [row], occurs: required },
        fields: { type: list, element: Field, occurs: required }
    }
}

type::{
    name: Field,
    type: struct,
    content: closed,
    fields: {
        name: { type: string, occurs: required },
        type: { type: Type, occurs: required }
    }
}

type::{
    name: MapType,
    type: struct,
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [map], occurs: required },
        key: { type: Type, occurs: required },
        value: { type: Type, occurs: required }
    }
}

type::{
    name: IntervalType,
    type: struct,
    content: closed,
    fields: {
        type: { type: symbol, valid_values: [interval], occurs: required },
        qualifier: {
            type: symbol,
            valid_values: [
                year, month, day, hour, minute, second, year_to_month, day_to_hour,
                day_to_minute, day_to_second, hour_to_minute, hour_to_second, minute_to_second
            ],
            occurs: required
        },
        precision: { type: int, valid_values: range::[1, 9], occurs: required },
        fractional_precision: { type: int, valid_values: range::[0, 9] },
        unspecified: Unspecified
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
    annotations: required::[catalog],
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
    content: closed,
    fields: {
        path: {
            type: list,
            container_length: range::[1, max],
            element: { type: string, codepoint_length: range::[1, max] },
            occurs: required
        },
        type: { type: Type, occurs: required }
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
    element: { one_of: [TypingTestCase, TypingNamespace] },
    content: closed
}

type::{
    name: TypingTestCase,
    type: struct,
    content: closed,
    fields: {
        name: { type: string, occurs: required, codepoint_length: range::[1, 350] },
        statement: { type: string, occurs: required },
        session: { type: Session, occurs: required },
        assert: {
            type: {
                one_of: [
                    TypingAssertion,
                    { type: list, element: TypingAssertion, container_length: range::[1, max] }
                ]
            },
            occurs: required
        }
    }
}

// The session a statement is typed in: the current catalog and the current namespace in it.
type::{
    name: Session,
    type: struct,
    content: closed,
    fields: {
        catalog: { type: string, codepoint_length: range::[1, max], occurs: required },
        path: { type: list, element: { type: string, codepoint_length: range::[1, max] } }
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
    content: closed,
    fields: {
        result: { type: symbol, valid_values: [TypeCheckSuccess], occurs: required },
        type: { type: Type, occurs: required }
    }
}

// Type checking fails. `location`, when given, is where the first error is reported (1-based
// line and column, length in characters). `codes` is informational: error codes differ
// between implementations, and no runner is required to check them.
type::{
    name: TypeCheckFailAssertion,
    type: struct,
    content: closed,
    fields: {
        result: { type: symbol, valid_values: [TypeCheckFail], occurs: required },
        location: { type: Location },
        codes: { type: list, element: { type: string, codepoint_length: range::[1, max] } }
    }
}

type::{
    name: Location,
    type: struct,
    content: closed,
    fields: {
        line: { type: int, valid_values: range::[1, max], occurs: required },
        column: { type: int, valid_values: range::[1, max], occurs: required },
        length: { type: int, valid_values: range::[0, max], occurs: required }
    }
}

schema_footer::{
}

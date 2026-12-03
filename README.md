## PartiQL Test Data

The `partiql-tests-data` folder contains language-neutral test data used to check conformance to the [PartiQL 
specification](https://partiql.org/assets/PartiQL-Specification.pdf).

Consumers of this repository must assume additional nested subfolders may be added, and should therefore recurse down 
from the desired folder, if appropriate.

The test data is partitioned into the following directories:

- `success` - all tests in this directory should have a valid PartiQL statement that does not result in an error
- `fail` - all tests in this directory should have a PartiQL statement that results in an error when run
- `eval` - statements that can be evaluated and return the same result as the expected result
- `eval-equiv` - define equivalent statements that evaluate to the same expected result

Subdirectories:
- `success/syntax` - statements that have no syntactical problems
- `fail/syntax` - statements that have at least one syntax problem
- `fail/static-analysis` - statements that give an error at some stage between parsing and evaluation

## PartiQL Typing Tests

The `partiql-tests-typing` folder contains language-neutral typing tests: each case types a
statement against declared catalogs and asserts the type of its result, or that type checking
fails. Its format is described in [partiql-tests-typing/README.md](partiql-tests-typing/README.md)
and its schema is `partiql-tests-typing/typing-schema.isl`. A failing statement whose failure
does not depend on a catalog or session belongs in `fail/static-analysis`; one that does belongs
in the typing tests.

## Security

See [CONTRIBUTING](CONTRIBUTING.md#security-issue-notifications) for more information.

## License

This project is licensed under the Apache-2.0 License.

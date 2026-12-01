/*
 * Copyright Amazon.com, Inc. or its affiliates.  All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at:
 *
 *       http://aws.amazon.com/apache2.0/
 *
 *  or in the "license" file accompanying this file. This file is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific
 *  language governing permissions and limitations under the License.
 */

package org.partiql.tests.validator

import com.amazon.ion.IonList
import com.amazon.ion.IonString
import com.amazon.ion.IonStruct
import com.amazon.ion.IonValue
import com.amazon.ion.system.IonSystemBuilder
import com.amazon.ionschema.IonSchemaSystemBuilder
import com.amazon.ionschema.Type
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ArgumentsSource
import java.io.File
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val PARTIQL_TESTS_TYPING = System.getenv("PARTIQL_TESTS_TYPING")

/**
 * Checks the typing tests in [PARTIQL_TESTS_TYPING]: every catalog and test document conforms to
 * `typing-schema.isl`, test names are unique, catalog names and table paths are unique, and every
 * case's session names a declared catalog.
 */
class TypingTestDataValidator {

    private val ion = IonSystemBuilder.standard().build()
    private val iss = IonSchemaSystemBuilder.standard().build()
    private val schema =
        iss.newSchema(Paths.get(PARTIQL_TESTS_TYPING, "typing-schema.isl").toFile().readText())
    private val testDocument: Type? = schema.getType("TypingTestDocument")
    private val catalogDocument: Type? = schema.getType("TypingCatalogDocument")

    private fun assertValid(type: Type?, data: IonValue) {
        assertNotNull(type)
        val v = type.validate(data)
        assertTrue(v.isValid(), "Violations occurred when validating against typing-schema.isl:\n$v")
    }

    private fun assertInvalid(type: Type?, data: IonValue) {
        assertNotNull(type)
        assertTrue(!type.validate(data).isValid(), "Violations were expected but no violations occurred")
    }

    private fun files(dir: String): List<File> =
        File(PARTIQL_TESTS_TYPING, dir).walk()
            .filter { it.isFile && it.path.endsWith(".ion") }
            .sortedBy { it.path }
            .toList()

    /** Every test case in a test document, with its file. */
    private fun cases(file: File): List<IonStruct> {
        val out = mutableListOf<IonStruct>()
        fun walk(v: IonValue) {
            when (v) {
                is IonStruct -> out.add(v)
                is IonList -> v.forEach { walk(it) }
                else -> {}
            }
        }
        ion.loader.load(file).forEach { walk(it) }
        return out
    }

    private fun text(v: IonValue?): String? = (v as? IonString)?.stringValue()

    class CaseFiles : ArgumentsProviderBase() {
        override fun getParameters(): List<Any> = File(PARTIQL_TESTS_TYPING, "cases").walk()
            .filter { it.isFile && it.path.endsWith(".ion") }.toList()
    }

    class CatalogFiles : ArgumentsProviderBase() {
        override fun getParameters(): List<Any> = File(PARTIQL_TESTS_TYPING, "catalogs").walk()
            .filter { it.isFile && it.path.endsWith(".ion") }.toList()
    }

    @ParameterizedTest
    @ArgumentsSource(CaseFiles::class)
    fun validateTypingTestDocument(file: File) {
        assertValid(testDocument, ion.loader.load(file))
    }

    @ParameterizedTest
    @ArgumentsSource(CatalogFiles::class)
    fun validateTypingCatalogDocument(file: File) {
        assertValid(catalogDocument, ion.loader.load(file))
    }

    @Test
    fun everyDirectoryHasData() {
        assertTrue(files("cases").isNotEmpty(), "no test documents under cases/")
        assertTrue(files("catalogs").isNotEmpty(), "no catalog documents under catalogs/")
    }

    @Test
    fun testNamesAreUnique() {
        val names = files("cases").flatMap { f -> cases(f).map { text(it.get("name")) to f.path } }
        val dups = names.groupBy { it.first }.filter { it.value.size > 1 }
        assertTrue(dups.isEmpty(), "Duplicate typing test names:\n${dups.map { "${it.key}: ${it.value.map { v -> v.second }}" }}")
    }

    @Test
    fun catalogsAreUniqueAndSessionsNameThem() {
        val catalogs = files("catalogs").flatMap { f -> ion.loader.load(f).filterIsInstance<IonStruct>().map { it to f.path } }
        val names = catalogs.map { text(it.first.get("name")) }
        assertTrue(names.size == names.toSet().size, "Duplicate catalog names: $names")
        for ((c, path) in catalogs) {
            val paths = (c.get("tables") as IonList).map { t ->
                ((t as IonStruct).get("path") as IonList).map { text(it) }
            }
            assertTrue(paths.size == paths.toSet().size, "Duplicate table path in catalog ${text(c.get("name"))} ($path)")
        }
        val declared = names.toSet()
        for (f in files("cases")) {
            for (tc in cases(f)) {
                val catalog = text((tc.get("session") as? IonStruct)?.get("catalog"))
                assertTrue(
                    catalog in declared,
                    "Case ${text(tc.get("name"))} (${f.path}) names catalog $catalog, which no catalog document declares"
                )
            }
        }
    }

    // Positive tests of the schema

    @Test
    fun testSuccessWithEveryKindOfType() {
        val data = ion.loader.load(
            """
            {
                name: "some name",
                statement: "some statement",
                session: { catalog: "c", path: ["ns"] },
                assert: {
                    result: TypeCheckSuccess,
                    type: {
                        type: bag,
                        element: {
                            type: row,
                            fields: [
                                { name: "a", type: dynamic },
                                { name: "b", type: { type: numeric, precision: 38, scale: 0, unspecified: [precision, scale] } },
                                { name: "c", type: { type: varchar, length: 10 } },
                                { name: "d", type: { type: timestamp_tz, precision: 6 } },
                                { name: "e", type: { type: array, element: unknown } },
                                { name: "f", type: { type: map, key: string, value: struct } },
                                { name: "g", type: { type: interval, qualifier: day_to_second, precision: 2, fractional_precision: 6 } },
                                { name: "g", type: bool }
                            ]
                        }
                    }
                }
            }
            """
        )
        assertValid(testDocument, data)
    }

    @Test
    fun testFailWithOptionalFieldsAndAssertList() {
        val data = ion.loader.load(
            """
            'ns'::[
                {
                    name: "some name",
                    statement: "some statement",
                    session: { catalog: "c" },
                    assert: [
                        { result: TypeCheckFail },
                        { result: TypeCheckFail, location: { line: 1, column: 1, length: 0 }, codes: ["SOME_CODE"] }
                    ]
                }
            ]
            """
        )
        assertValid(testDocument, data)
    }

    @Test
    fun testCatalog() {
        val data = ion.loader.load(
            """
            catalog::{ name: "c", tables: [ { path: ["ns", "t"], type: { type: bag, element: struct } } ] }
            catalog::{ name: "d", tables: [] }
            """
        )
        assertValid(catalogDocument, data)
    }

    // Negative tests of the schema

    private fun case(assert: String, session: String = "session: { catalog: \"c\" },"): IonValue =
        ion.loader.load(
            """
            {
                name: "some name",
                statement: "some statement",
                $session
                assert: $assert
            }
            """
        )

    @Test
    fun testMissingSession() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = ""))
    }

    @Test
    fun testSessionWithoutCatalog() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = "session: { path: [\"ns\"] },"))
    }

    @Test
    fun testSuccessWithoutType() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess }"))
    }

    @Test
    fun testUnknownResult() {
        assertInvalid(testDocument, case("{ result: TypeCheckMaybe }"))
    }

    @Test
    fun testFailWithAType() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail, type: integer }"))
    }

    @Test
    fun testEmptyAssertList() {
        assertInvalid(testDocument, case("[]"))
    }

    @Test
    fun testOtherAssertionKindsAreNotTypingAssertions() {
        assertInvalid(testDocument, case("{ result: SyntaxSuccess }"))
    }

    @Test
    fun testUnknownAtomicType() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: int4 }"))
    }

    @Test
    fun testDecimalWithoutScale() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: { type: decimal, precision: 10 } }"))
    }

    @Test
    fun testDecimalPrecisionOutOfRange() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: { type: decimal, precision: 0, scale: 0 } }"))
    }

    @Test
    fun testRowFieldWithoutType() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: { type: row, fields: [ { name: \"a\" } ] } }"))
    }

    @Test
    fun testBadNestedType() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: { type: bag, element: { type: row, fields: [ { name: \"a\", type: int4 } ] } } }"))
    }

    @Test
    fun testUnknownUnspecifiedParameter() {
        assertInvalid(testDocument, case("{ result: TypeCheckSuccess, type: { type: decimal, precision: 38, scale: 0, unspecified: [size] } }"))
    }

    @Test
    fun testLocationColumnZero() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail, location: { line: 1, column: 0, length: 1 } }"))
    }

    @Test
    fun testExtraCaseField() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = "session: { catalog: \"c\" }, env: {},"))
    }

    @Test
    fun testCatalogWithoutAnnotation() {
        assertInvalid(catalogDocument, ion.loader.load("{ name: \"c\", tables: [] }"))
    }

    @Test
    fun testTableWithEmptyPath() {
        assertInvalid(catalogDocument, ion.loader.load("catalog::{ name: \"c\", tables: [ { path: [], type: struct } ] }"))
    }

    @Test
    fun testTableWithoutType() {
        assertInvalid(catalogDocument, ion.loader.load("catalog::{ name: \"c\", tables: [ { path: [\"t\"] } ] }"))
    }
}

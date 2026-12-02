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

import com.amazon.ion.IonDatagram
import com.amazon.ion.IonInt
import com.amazon.ion.IonList
import com.amazon.ion.IonString
import com.amazon.ion.IonStruct
import com.amazon.ion.IonSymbol
import com.amazon.ion.IonValue
import com.amazon.ion.system.IonSystemBuilder
import com.amazon.ionschema.IonSchemaSystemBuilder
import com.amazon.ionschema.Type
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ArgumentsSource
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val PARTIQL_TESTS_TYPING = System.getenv("PARTIQL_TESTS_TYPING")

/** How deep a type may nest; deeper data is rejected before schema validation recurses into it. */
private const val MAX_TYPE_DEPTH = 64

/**
 * The `.ion` files under `dir` (relative to [PARTIQL_TESTS_TYPING]), sorted by path. A symbolic link is
 * an error, so every file read is inside the directory.
 */
private fun typingFiles(dir: String): List<File> {
    val root = File(PARTIQL_TESTS_TYPING, dir)
    return root.walk()
        .onEnter { d ->
            check(!Files.isSymbolicLink(d.toPath())) { "symbolic link in typing data: $d" }
            true
        }
        .filter { f ->
            check(!Files.isSymbolicLink(f.toPath())) { "symbolic link in typing data: $f" }
            f.isFile && f.path.endsWith(".ion")
        }
        .sortedBy { it.path }
        .toList()
}

/**
 * The checks on typing data that the schema cannot express. Each returns the problems it finds, so it can
 * be tested on inline data as well as run on the files.
 */
object TypingChecks {

    private fun text(v: IonValue?): String? = (v as? IonString)?.stringValue()

    /** The test cases in a test document, in order. */
    fun cases(doc: IonDatagram): List<IonStruct> {
        val out = mutableListOf<IonStruct>()
        fun walk(v: IonValue) {
            when (v) {
                is IonStruct -> out.add(v)
                is IonList -> v.forEach { walk(it) }
                else -> {}
            }
        }
        doc.forEach { walk(it) }
        return out
    }

    /** Nesting deeper than [MAX_TYPE_DEPTH], anywhere in a document. */
    fun tooDeep(doc: IonDatagram): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: IonValue, depth: Int) {
            if (depth > MAX_TYPE_DEPTH) {
                out.add("nesting deeper than $MAX_TYPE_DEPTH")
                return
            }
            when (v) {
                is IonStruct -> v.forEach { walk(it, depth + 1) }
                is IonList -> v.forEach { walk(it, depth + 1) }
                else -> {}
            }
        }
        doc.forEach { walk(it, 0) }
        return out.distinct()
    }

    /** A document with nothing in it: a truncated file. */
    fun empty(doc: IonDatagram, what: String): List<String> =
        if (doc.isEmpty()) listOf("empty $what document") else emptyList()

    /** Within every type in a document: a decimal or numeric whose scale exceeds its precision, and a
     * repeated `unspecified` entry. */
    fun typeRules(doc: IonDatagram): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: IonValue) {
            if (v is IonStruct) {
                val kind = (v.get("type") as? IonSymbol)?.stringValue()
                if (kind == "decimal" || kind == "numeric") {
                    val p = (v.get("precision") as? IonInt)?.bigIntegerValue()
                    val s = (v.get("scale") as? IonInt)?.bigIntegerValue()
                    if (p != null && s != null && s > p) {
                        out.add("$kind with scale $s greater than precision $p")
                    }
                }
                val unspecified = (v.get("unspecified") as? IonList)?.map { (it as? IonSymbol)?.stringValue() }
                if (unspecified != null && unspecified.size != unspecified.toSet().size) {
                    out.add("repeated entry in unspecified $unspecified")
                }
            }
            when (v) {
                is IonStruct -> v.forEach { walk(it) }
                is IonList -> v.forEach { walk(it) }
                else -> {}
            }
        }
        doc.forEach { walk(it) }
        return out
    }

    /** Test names repeated across all test documents (name, then the files it is in). */
    fun duplicateNames(docs: Map<String, IonDatagram>): List<String> =
        docs.flatMap { (file, doc) -> cases(doc).map { text(it.get("name")) to file } }
            .groupBy({ it.first }, { it.second })
            .filter { it.value.size > 1 }
            .map { "test name '${it.key}' repeated in ${it.value}" }

    /** Catalog names repeated across catalog documents, and table paths repeated within a catalog. */
    fun duplicateCatalogs(docs: Map<String, IonDatagram>): List<String> {
        val out = mutableListOf<String>()
        val catalogs = docs.flatMap { (file, doc) -> doc.filterIsInstance<IonStruct>().map { it to file } }
        catalogs.groupBy({ text(it.first.get("name")) }, { it.second })
            .filter { it.value.size > 1 }
            .forEach { out.add("catalog '${it.key}' declared more than once, in ${it.value}") }
        for ((c, file) in catalogs) {
            val paths = (c.get("tables") as? IonList)?.map { t ->
                ((t as? IonStruct)?.get("path") as? IonList)?.map { text(it) }
            } ?: emptyList()
            paths.groupBy { it }.filter { it.value.size > 1 }.forEach {
                out.add("table path ${it.key} repeated in catalog '${text(c.get("name"))}' ($file)")
            }
        }
        return out
    }

    /** Sessions naming a catalog no catalog document declares, or a namespace path that no table of
     * the catalog is in. */
    fun unresolvedSessions(cases: Map<String, IonDatagram>, catalogs: Map<String, IonDatagram>): List<String> {
        val tablePaths: Map<String?, List<List<String?>>> = catalogs.values
            .flatMap { it.filterIsInstance<IonStruct>() }
            .groupBy({ text(it.get("name")) }, { c ->
                (c.get("tables") as? IonList)?.mapNotNull { t ->
                    ((t as? IonStruct)?.get("path") as? IonList)?.map { text(it) }
                } ?: emptyList()
            })
            .mapValues { it.value.flatten() }
        val out = mutableListOf<String>()
        for ((file, doc) in cases) {
            for (tc in cases(doc)) {
                val session = tc.get("session") as? IonStruct
                val catalog = text(session?.get("catalog"))
                val path = (session?.get("path") as? IonList)?.map { text(it) } ?: emptyList()
                val name = text(tc.get("name"))
                val tables = tablePaths[catalog]
                if (tables == null) {
                    out.add("case '$name' ($file): catalog '$catalog' is not declared")
                } else if (path.isNotEmpty() && tables.none { it.size > path.size && it.subList(0, path.size) == path }) {
                    out.add("case '$name' ($file): no table of catalog '$catalog' is in namespace $path")
                }
            }
        }
        return out
    }
}

/**
 * Checks the typing tests in [PARTIQL_TESTS_TYPING]: every catalog and test document conforms to
 * `typing-schema.isl`, and the data passes [TypingChecks].
 */
class TypingTestDataValidator {

    private val ion = IonSystemBuilder.standard().build()
    private val iss = IonSchemaSystemBuilder.standard().build()
    private val schema =
        iss.newSchema(Paths.get(PARTIQL_TESTS_TYPING, "typing-schema.isl").toFile().readText())
    private val testDocument: Type? = schema.getType("TypingTestDocument")
    private val catalogDocument: Type? = schema.getType("TypingCatalogDocument")

    private fun load(f: File): IonDatagram = ion.loader.load(f)
    private fun load(text: String): IonDatagram = ion.loader.load(text)

    private fun assertValid(type: Type?, data: IonDatagram) {
        assertNotNull(type, "type missing from typing-schema.isl")
        val deep = TypingChecks.tooDeep(data)
        assertTrue(deep.isEmpty(), deep.joinToString("\n"))
        val v = type.validate(data)
        assertTrue(v.isValid(), "Violations occurred when validating against typing-schema.isl:\n$v")
    }

    private fun assertInvalid(type: Type?, data: IonValue) {
        assertNotNull(type, "type missing from typing-schema.isl")
        assertTrue(!type.validate(data).isValid(), "Violations were expected but no violations occurred")
    }

    private fun assertNone(problems: List<String>) =
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))

    private fun caseDocs() = typingFiles("cases").associate { it.path to load(it) }
    private fun catalogDocs() = typingFiles("catalogs").associate { it.path to load(it) }

    class CaseFiles : ArgumentsProviderBase() {
        override fun getParameters(): List<Any> = typingFiles("cases")
    }

    class CatalogFiles : ArgumentsProviderBase() {
        override fun getParameters(): List<Any> = typingFiles("catalogs")
    }

    @ParameterizedTest
    @ArgumentsSource(CaseFiles::class)
    fun validateTypingTestDocument(file: File) {
        val doc = load(file)
        assertNone(TypingChecks.empty(doc, "test"))
        assertValid(testDocument, doc)
        assertNone(TypingChecks.typeRules(doc))
    }

    @ParameterizedTest
    @ArgumentsSource(CatalogFiles::class)
    fun validateTypingCatalogDocument(file: File) {
        val doc = load(file)
        assertNone(TypingChecks.empty(doc, "catalog"))
        assertValid(catalogDocument, doc)
        assertNone(TypingChecks.typeRules(doc))
    }

    @Test
    fun everyDirectoryHasData() {
        assertTrue(typingFiles("cases").isNotEmpty(), "no test documents under cases/")
        assertTrue(typingFiles("catalogs").isNotEmpty(), "no catalog documents under catalogs/")
    }

    @Test
    fun testNamesAreUnique() = assertNone(TypingChecks.duplicateNames(caseDocs()))

    @Test
    fun catalogsAndTablePathsAreUnique() = assertNone(TypingChecks.duplicateCatalogs(catalogDocs()))

    @Test
    fun sessionsResolve() = assertNone(TypingChecks.unresolvedSessions(caseDocs(), catalogDocs()))

    // The checks themselves, on inline data

    private val catalogs = mapOf(
        "c.ion" to load(
            """catalog::{ name: "c", tables: [ { path: ["ns", "t"], type: struct }, { path: ["u"], type: struct } ] }"""
        )
    )

    private fun caseIn(name: String, session: String) =
        """{ name: "$name", statement: "s", session: $session, assert: { result: TypeCheckFail } }"""

    @Test
    fun checkDuplicateNames() {
        val a = load(caseIn("same", """{ catalog: "c" }"""))
        val b = load("""'ns'::[ ${caseIn("same", """{ catalog: "c" }""")} ]""")
        assertEquals(1, TypingChecks.duplicateNames(mapOf("a.ion" to a, "b.ion" to b)).size)
        assertNone(TypingChecks.duplicateNames(mapOf("a.ion" to a)))
    }

    @Test
    fun checkDuplicateCatalogsAndPaths() {
        val again = load("""catalog::{ name: "c", tables: [] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(catalogs + ("d.ion" to again)).size)
        val dupPath = load("""catalog::{ name: "e", tables: [ { path: ["t"], type: struct }, { path: ["t"], type: bool } ] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(mapOf("e.ion" to dupPath)).size)
        assertNone(TypingChecks.duplicateCatalogs(catalogs))
    }

    @Test
    fun checkSessions() {
        val ok = load(caseIn("a", """{ catalog: "c", path: ["ns"] }""") + caseIn("b", """{ catalog: "c" }"""))
        assertNone(TypingChecks.unresolvedSessions(mapOf("ok.ion" to ok), catalogs))
        val noCatalog = load(caseIn("x", """{ catalog: "placeholder" }"""))
        assertEquals(1, TypingChecks.unresolvedSessions(mapOf("x.ion" to noCatalog), catalogs).size)
        val badPath = load(caseIn("y", """{ catalog: "c", path: ["typo"] }"""))
        assertEquals(1, TypingChecks.unresolvedSessions(mapOf("y.ion" to badPath), catalogs).size)
        // A path naming the table itself is not a namespace.
        val tablePath = load(caseIn("z", """{ catalog: "c", path: ["u"] }"""))
        assertEquals(1, TypingChecks.unresolvedSessions(mapOf("z.ion" to tablePath), catalogs).size)
    }

    @Test
    fun checkTypeRules() {
        assertEquals(1, TypingChecks.typeRules(load("""{ type: decimal, precision: 2, scale: 5 }""")).size)
        assertNone(TypingChecks.typeRules(load("""{ type: numeric, precision: 41, scale: 1 }""")))
        assertEquals(1, TypingChecks.typeRules(load("""{ type: interval, qualifier: second, precision: 2, fractional_precision: 6, unspecified: [precision, precision] }""")).size)
    }

    @Test
    fun checkEmptyAndDeepDocuments() {
        assertEquals(1, TypingChecks.empty(load(""), "test").size)
        val deep = "{ type: array, element: ".repeat(MAX_TYPE_DEPTH + 1) + "bool" + " }".repeat(MAX_TYPE_DEPTH + 1)
        assertEquals(1, TypingChecks.tooDeep(load(deep)).size)
        assertNone(TypingChecks.tooDeep(load("{ type: array, element: bool }")))
    }

    // Positive tests of the schema

    @Test
    fun testSuccessWithEveryKindOfType() {
        val data = load(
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
                                { name: "b2", type: { type: decimal, precision: 41, scale: 1 } },
                                { name: "c", type: { type: varchar, length: 10, unspecified: [length] } },
                                { name: "d", type: { type: timestamp_tz, precision: 6 } },
                                { name: "e", type: { type: array, element: unknown } },
                                { name: "f", type: { type: map, key: string, value: struct } },
                                { name: "g", type: { type: interval, qualifier: day_to_second, precision: 2, fractional_precision: 6 } },
                                { name: "h", type: { type: interval, qualifier: year_to_month, precision: 2 } },
                                { name: "h", type: bool }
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
    fun testFailWithOptionalFieldsInANamespace() {
        val data = load(
            """
            'ns'::[
                {
                    name: "some name",
                    statement: "some statement",
                    session: { catalog: "c" },
                    assert: { result: TypeCheckFail, location: { line: 1, column: 1, length: 0 }, codes: ["SOME_CODE"] }
                }
            ]
            """
        )
        assertValid(testDocument, data)
    }

    @Test
    fun testCatalog() {
        val data = load(
            """
            catalog::{ name: "c", tables: [ { path: ["ns", "t"], type: { type: bag, element: struct } } ] }
            catalog::{ name: "d", tables: [] }
            """
        )
        assertValid(catalogDocument, data)
    }

    // Negative tests of the schema

    private fun case(assert: String, session: String = "session: { catalog: \"c\" },"): IonValue =
        load(
            """
            {
                name: "some name",
                statement: "some statement",
                $session
                assert: $assert
            }
            """
        )

    private fun success(type: String) = case("{ result: TypeCheckSuccess, type: $type }")

    @Test
    fun testMissingSession() = assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = ""))

    @Test
    fun testSessionWithoutCatalog() =
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = "session: { path: [\"ns\"] },"))

    @Test
    fun testSuccessWithoutType() = assertInvalid(testDocument, case("{ result: TypeCheckSuccess }"))

    @Test
    fun testUnknownResult() = assertInvalid(testDocument, case("{ result: TypeCheckMaybe }"))

    @Test
    fun testFailWithAType() = assertInvalid(testDocument, case("{ result: TypeCheckFail, type: integer }"))

    @Test
    fun testAssertListIsRejected() =
        assertInvalid(testDocument, case("[ { result: TypeCheckFail }, { result: TypeCheckSuccess, type: integer } ]"))

    @Test
    fun testOtherAssertionKindsAreNotTypingAssertions() = assertInvalid(testDocument, case("{ result: SyntaxSuccess }"))

    @Test
    fun testEmptyNamespace() = assertInvalid(testDocument, load("'ns'::[]"))

    @Test
    fun testUnknownAtomicType() = assertInvalid(testDocument, success("int4"))

    @Test
    fun testAnnotatedTypes() {
        assertInvalid(testDocument, success("nullable::integer"))
        assertInvalid(testDocument, success("optional::{ type: decimal, precision: 10, scale: 2 }"))
        assertInvalid(testDocument, success("{ type: row, fields: [ x::{ name: \"a\", type: integer } ] }"))
    }

    @Test
    fun testAnnotatedCase() = assertInvalid(
        testDocument,
        load("foo::{ name: \"n\", statement: \"s\", session: { catalog: \"c\" }, assert: { result: TypeCheckFail } }")
    )

    @Test
    fun testDecimalWithoutScale() = assertInvalid(testDocument, success("{ type: decimal, precision: 10 }"))

    @Test
    fun testDecimalPrecisionZero() = assertInvalid(testDocument, success("{ type: decimal, precision: 0, scale: 0 }"))

    @Test
    fun testRowFieldWithoutType() = assertInvalid(testDocument, success("{ type: row, fields: [ { name: \"a\" } ] }"))

    @Test
    fun testBadNestedType() =
        assertInvalid(testDocument, success("{ type: bag, element: { type: row, fields: [ { name: \"a\", type: int4 } ] } }"))

    @Test
    fun testUnspecifiedMustBeTheTypesOwnParameters() {
        assertInvalid(testDocument, success("{ type: decimal, precision: 38, scale: 0, unspecified: [length] }"))
        assertInvalid(testDocument, success("{ type: varchar, length: 10, unspecified: [precision, scale] }"))
        assertInvalid(testDocument, success("{ type: varchar, length: 10, unspecified: [] }"))
    }

    @Test
    fun testIntervalFractionalPrecision() {
        assertInvalid(testDocument, success("{ type: interval, qualifier: day_to_second, precision: 2 }"))
        assertInvalid(testDocument, success("{ type: interval, qualifier: year_to_month, precision: 2, fractional_precision: 6 }"))
    }

    @Test
    fun testLocationColumnZero() =
        assertInvalid(testDocument, case("{ result: TypeCheckFail, location: { line: 1, column: 0, length: 1 } }"))

    @Test
    fun testExtraCaseField() =
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = "session: { catalog: \"c\" }, env: {},"))

    @Test
    fun testCatalogWithoutAnnotation() = assertInvalid(catalogDocument, load("{ name: \"c\", tables: [] }"))

    @Test
    fun testCatalogWithAnExtraAnnotation() = assertInvalid(catalogDocument, load("catalog::extra::{ name: \"c\", tables: [] }"))

    @Test
    fun testTableWithEmptyPath() =
        assertInvalid(catalogDocument, load("catalog::{ name: \"c\", tables: [ { path: [], type: struct } ] }"))

    @Test
    fun testTableWithoutType() = assertInvalid(catalogDocument, load("catalog::{ name: \"c\", tables: [ { path: [\"t\"] } ] }"))
}

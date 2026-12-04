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

import com.amazon.ion.IonBool
import com.amazon.ion.IonDatagram
import com.amazon.ion.IonInt
import com.amazon.ion.IonList
import com.amazon.ion.IonSequence
import com.amazon.ion.IonString
import com.amazon.ion.IonStruct
import com.amazon.ion.IonSymbol
import com.amazon.ion.IonValue
import com.amazon.ion.system.IonSystemBuilder
import com.amazon.ionschema.IonSchemaSystemBuilder
import com.amazon.ionschema.Type
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ArgumentsSource
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val PARTIQL_TESTS_TYPING: String = checkNotNull(System.getenv("PARTIQL_TESTS_TYPING")) {
    "PARTIQL_TESTS_TYPING is not set (the Gradle test task sets it to the partiql-tests-typing directory)"
}

/** How deep any value in a document may nest. Deeper data is rejected before schema validation recurses into it. */
private const val MAX_DOCUMENT_DEPTH = 256

/** How deep a type may nest, counted from the type itself (`bag` of `row` of `integer` is depth 3). */
private const val MAX_TYPE_DEPTH = 32

/**
 * The `.ion` files under `dir` (relative to [PARTIQL_TESTS_TYPING]), sorted by path. A symbolic link is
 * an error, so every file read is inside the directory.
 */
private fun typingFiles(dir: String): List<File> = typingFilesUnder(File(PARTIQL_TESTS_TYPING, dir))

/** [typingFiles] under any root directory. */
internal fun typingFilesUnder(root: File): List<File> {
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

    /** Any value nested deeper than [MAX_DOCUMENT_DEPTH]; checked first, so it never recurses deeply. */
    fun tooDeep(doc: IonDatagram): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: IonValue, depth: Int) {
            if (depth > MAX_DOCUMENT_DEPTH) {
                out.add("document nested deeper than $MAX_DOCUMENT_DEPTH")
                return
            }
            when (v) {
                is IonStruct -> v.forEach { walk(it, depth + 1) }
                is IonSequence -> v.forEach { walk(it, depth + 1) }
                else -> {}
            }
        }
        doc.forEach { walk(it, 0) }
        return out.distinct()
    }

    /** The documents among `docs` nested deeper than [MAX_DOCUMENT_DEPTH], one message each. */
    fun tooDeepDocuments(vararg docs: Map<String, IonDatagram>): List<String> =
        docs.flatMap { it.entries }.filter { tooDeep(it.value).isNotEmpty() }
            .map { "${it.key}: document nested deeper than $MAX_DOCUMENT_DEPTH; fix it before cross-file checks can run" }

    /** A document with nothing in it: a truncated file. */
    fun empty(doc: IonDatagram, what: String): List<String> =
        if (doc.isEmpty()) listOf("empty $what document") else emptyList()

    /** The default SQL fixes for `param` of a `kind` type, or `null` when SQL leaves it to the
     * implementation (decimal and numeric precision, varchar and lob length, float precision). */
    fun sqlFixedDefault(kind: String?, param: String?): Int? = when (kind to param) {
        "decimal" to "scale", "numeric" to "scale" -> 0
        "char" to "length" -> 1
        "time" to "precision", "time_tz" to "precision" -> 0
        "timestamp" to "precision", "timestamp_tz" to "precision" -> 6
        "interval" to "precision" -> 2
        "interval" to "fractional_precision" -> 6
        else -> null
    }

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
                if (kind == "float") {
                    // `real` and `double` are the standard spelling of these two precisions.
                    when ((v.get("precision") as? IonInt)?.intValue()) {
                        24 -> out.add("float with precision 24 is written `real`")
                        53 -> out.add("float with precision 53 is written `double`")
                    }
                }
                val unspecified = (v.get("unspecified") as? IonList)?.map { (it as? IonSymbol)?.stringValue() }
                if (unspecified != null && unspecified.size != unspecified.toSet().size) {
                    out.add("repeated entry in unspecified $unspecified")
                }
                // A parameter whose default SQL fixes, listed as unspecified, must hold that default.
                for (param in unspecified ?: emptyList()) {
                    val want = sqlFixedDefault(kind, param) ?: continue
                    val got = (v.get(param) as? IonInt)?.intValue()
                    if (got != want) {
                        out.add("$kind with $param unspecified must hold the SQL default $want, not $got")
                    }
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

    /** How deep a type nests, counted from the type itself. */
    fun typeDepth(t: IonValue?): Int = typeDepth(t, Int.MAX_VALUE - 1)

    /** [typeDepth], but it stops descending once the depth passes `limit` (and then returns `limit + 1`),
     * so an over-deep type costs no more than `limit` levels of recursion. */
    private fun typeDepth(t: IonValue?, limit: Int): Int {
        if (limit <= 0) return 1
        val s = t as? IonStruct ?: return 1
        val below = childTypes(s).maxOfOrNull { typeDepth(it, limit - 1) } ?: 0
        return minOf(1 + below, limit + 1)
    }

    /** The types a composite type is built from: its element, key and value types, and its fields' types. */
    private fun childTypes(s: IonStruct): List<IonValue> =
        listOfNotNull(s.get("element"), s.get("key"), s.get("value")) +
            ((s.get("fields") as? IonList)?.mapNotNull { (it as? IonStruct)?.get("type") } ?: emptyList())

    /** How a table is named in a message. */
    private fun tableLabel(c: IonStruct, t: IonStruct): String =
        "table ${(t.get("path") as? IonList)?.map { text(it) }} of catalog '${text(c.get("name"))}'"

    private fun kind(t: IonValue?): String? = when (t) {
        is IonSymbol -> t.stringValue()
        is IonStruct -> (t.get("type") as? IonSymbol)?.stringValue()
        else -> null
    }

    /** Every type in `t`, itself included, depth first. */
    private fun allTypes(t: IonValue?): List<IonValue> {
        if (t == null) return emptyList()
        val s = t as? IonStruct ?: return listOf(t)
        return listOf(t) + childTypes(s).flatMap { allTypes(it) }
    }

    /** Rules on the types a document holds that the schema cannot express: a type nested deeper than
     * [MAX_TYPE_DEPTH] (naming the case or table), and a map whose key is not a scalar type. */
    fun typeShape(doc: IonDatagram): List<String> {
        val roots = mutableListOf<Pair<String, IonValue?>>()
        for (tc in cases(doc)) {
            roots.add("case '${text(tc.get("name"))}'" to (tc.get("assert") as? IonStruct)?.get("type"))
        }
        for (c in doc.filterIsInstance<IonStruct>().filter { it.typeAnnotations.contains("catalog") }) {
            for (t in (c.get("tables") as? IonList)?.filterIsInstance<IonStruct>() ?: emptyList()) {
                roots.add(tableLabel(c, t) to t.get("type"))
            }
        }
        val out = mutableListOf<String>()
        for ((what, t) in roots) {
            if (t == null) continue
            if (typeDepth(t, MAX_TYPE_DEPTH) > MAX_TYPE_DEPTH) {
                out.add("$what: type nested deeper than $MAX_TYPE_DEPTH")
                continue
            }
            // A map key is a scalar type, or `dynamic`; never `unknown`, which can only be NULL or
            // MISSING, and keys may not be absent. A bare `map` symbol is not a map type; the schema
            // rejects it.
            for (m in allTypes(t).filterIsInstance<IonStruct>().filter { kind(it) == "map" }) {
                val k = kind(m.get("key"))
                if (k in setOf("array", "bag", "row", "map", "struct", "unknown")) {
                    out.add("$what: map key of type $k is not allowed (keys are scalar types or dynamic)")
                }
            }
        }
        return out
    }

    /** The checks a document must pass before schema validation, which recurses: not empty, not nested
     * deeper than [MAX_DOCUMENT_DEPTH] (checked first; nothing else runs on a document that fails it),
     * and the type rules of [typeShape]. */
    fun beforeSchema(doc: IonDatagram, what: String): List<String> {
        val empty = empty(doc, what)
        if (empty.isNotEmpty()) return empty
        val deep = tooDeep(doc)
        if (deep.isNotEmpty()) return deep
        return typeShape(doc)
    }

    /** Statements that are empty after trimming. */
    fun blankStatements(doc: IonDatagram): List<String> =
        cases(doc).filter { text(it.get("statement"))?.isBlank() ?: false }
            .map { "case '${text(it.get("name"))}': blank statement" }

    /** Namespaces (lists) that do not carry exactly one annotation, their name. */
    fun badNamespaces(doc: IonDatagram): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: IonValue) {
            if (v is IonList) {
                if (v.typeAnnotations.size != 1) {
                    out.add("namespace with ${v.typeAnnotations.size} annotations ${v.typeAnnotations.toList()}; it needs exactly one, its name")
                }
                v.forEach { walk(it) }
            }
        }
        doc.forEach { walk(it) }
        return out
    }

    /** Table types that test no typing: `dynamic` or `unknown` as the table's type or as the element of a
     * collection table, and rows (anywhere in a table's type) with an empty column name, or two column names
     * that differ only in case. */
    fun tableTypes(doc: IonDatagram): List<String> {
        val out = mutableListOf<String>()
        for (c in doc.filterIsInstance<IonStruct>()) {
            for (t in (c.get("tables") as? IonList)?.filterIsInstance<IonStruct>() ?: emptyList()) {
                val what = tableLabel(c, t)
                val ty = t.get("type")
                val top = kind(ty)
                // A deliberately ambiguous test table is exempt from the rules against a dynamic type and
                // repeated column names; the marker must be needed.
                val marker = t.get("ambiguous") as? IonBool
                val ambiguous = marker != null && !marker.isNullValue && marker.booleanValue()
                var needsMarker = false
                // Follow nested collections down to the first non-collection element.
                var level: IonValue? = ty
                var leaf = top
                while ((leaf == "bag" || leaf == "array") && level is IonStruct) {
                    level = level.get("element")
                    leaf = kind(level)
                }
                // Only a table whose own type is `dynamic` is exempt; a collection of `dynamic` is not.
                if (top == "dynamic" && ambiguous) {
                    needsMarker = true
                } else if (leaf in setOf("dynamic", "unknown")) {
                    out.add("$what: type $leaf (${if (leaf == top) "as the table's type" else "as a collection's element"}) does not declare the table's type")
                }
                for (row in allTypes(ty).filterIsInstance<IonStruct>().filter { kind(it) == "row" }) {
                    val names = (row.get("fields") as? IonList)
                        ?.map { text((it as? IonStruct)?.get("name")) } ?: emptyList()
                    if (names.any { it.isNullOrEmpty() }) out.add("$what: column with an empty name")
                    // Compared ignoring case, as catalog and table names are: an unquoted name in a statement
                    // matches either.
                    val repeated = names.filter { !it.isNullOrEmpty() }.groupBy { it?.lowercase() }.filter { it.value.size > 1 }
                    if (repeated.isNotEmpty() && ambiguous) {
                        needsMarker = true
                    } else {
                        repeated.forEach { out.add("$what: column names ${it.value} repeated (compared ignoring case)") }
                    }
                }
                if (ambiguous && !needsMarker) {
                    out.add("$what: marked ambiguous, but its type is neither dynamic nor has repeated column names")
                }
            }
        }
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
        // Names that differ only in case collide: an unquoted name in a statement matches either.
        catalogs.groupBy({ text(it.first.get("name"))?.lowercase() }, { text(it.first.get("name")) to it.second })
            .filter { it.value.size > 1 }
            .forEach { out.add("catalog '${it.key}' declared more than once (names compared ignoring case): ${it.value}") }
        for ((c, file) in catalogs) {
            val paths = (c.get("tables") as? IonList)?.map { t ->
                ((t as? IonStruct)?.get("path") as? IonList)?.map { text(it) }
            } ?: emptyList()
            paths.groupBy { p -> p?.map { it?.lowercase() } }.filter { it.value.size > 1 }.forEach {
                out.add("table path ${it.value} repeated in catalog '${text(c.get("name"))}' ($file; names compared ignoring case)")
            }
            // A table path that is a prefix of another names both a table and a namespace.
            val lower = paths.filterNotNull().map { p -> p.map { it?.lowercase() } }.distinct()
            for (a in lower) {
                val under = lower.filter { b -> a.size < b.size && b.subList(0, a.size) == a }
                if (under.isNotEmpty()) {
                    out.add("table path $a of catalog '${text(c.get("name"))}' is also a namespace, of ${under.size} other table(s) such as ${under.first()} ($file)")
                }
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
                    // The same comparison the duplicate check uses.
                    val similar = tablePaths.keys.filter { it != null && it.lowercase() == catalog?.lowercase() }
                    val hint = if (similar.isEmpty()) "" else "; names are exact, did you mean '${similar.first()}'?"
                    out.add("case '$name' ($file): catalog '$catalog' is not declared$hint")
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
        assertFalse(type.validate(data).isValid(), "Violations were expected but no violations occurred")
    }

    private fun assertNone(problems: List<String>) =
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))

    private fun caseDocs() = typingFiles("cases").associate { it.path to load(it) }
    private fun catalogDocs() = typingFiles("catalogs").associate { it.path to load(it) }

    /** Runs a cross-file check only when every document can be walked safely. A document nested too deep
     * fails the check with that cause, rather than being skipped, so no misleading problem follows. */
    private fun crossFile(vararg docs: Map<String, IonDatagram>, check: () -> List<String>) {
        val deep = TypingChecks.tooDeepDocuments(*docs)
        assertNone(if (deep.isNotEmpty()) deep else check())
    }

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
        assertNone(TypingChecks.beforeSchema(doc, "test"))
        assertValid(testDocument, doc)
        assertNone(TypingChecks.typeRules(doc))
        assertNone(TypingChecks.blankStatements(doc))
        assertNone(TypingChecks.badNamespaces(doc))
    }

    @ParameterizedTest
    @ArgumentsSource(CatalogFiles::class)
    fun validateTypingCatalogDocument(file: File) {
        val doc = load(file)
        assertNone(TypingChecks.beforeSchema(doc, "catalog"))
        assertValid(catalogDocument, doc)
        assertNone(TypingChecks.typeRules(doc))
        assertNone(TypingChecks.tableTypes(doc))
    }

    @Test
    fun schemaDeclaresItsFormatVersion() {
        val header = ion.loader.load(Paths.get(PARTIQL_TESTS_TYPING, "typing-schema.isl").toFile())
            .filterIsInstance<IonStruct>()
            .firstOrNull { it.typeAnnotations.contains("schema_header") }
        val version = (header?.get("typing_format_version") as? IonInt)?.intValue()
        assertEquals(1, version, "typing-schema.isl must declare typing_format_version")
    }

    @Test
    fun everyDirectoryHasData() {
        assertTrue(typingFiles("cases").isNotEmpty(), "no test documents under cases/")
        assertTrue(typingFiles("catalogs").isNotEmpty(), "no catalog documents under catalogs/")
    }

    @Test
    fun testNamesAreUnique() {
        val cases = caseDocs()
        crossFile(cases) { TypingChecks.duplicateNames(cases) }
    }

    @Test
    fun catalogsAndTablePathsAreUnique() {
        val catalogs = catalogDocs()
        crossFile(catalogs) { TypingChecks.duplicateCatalogs(catalogs) }
    }

    @Test
    fun sessionsResolve() {
        val cases = caseDocs()
        val catalogs = catalogDocs()
        crossFile(cases, catalogs) { TypingChecks.unresolvedSessions(cases, catalogs) }
    }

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
        val deep = "{ type: array, element: ".repeat(MAX_DOCUMENT_DEPTH + 1) + "bool" + " }".repeat(MAX_DOCUMENT_DEPTH + 1)
        assertEquals(1, TypingChecks.tooDeep(load(deep)).size)
        assertNone(TypingChecks.tooDeep(load("{ type: array, element: bool }")))
        // A type deeper than MAX_TYPE_DEPTH names its case.
        val deepType = "{ type: array, element: ".repeat(MAX_TYPE_DEPTH) + "bool" + " }".repeat(MAX_TYPE_DEPTH)
        val problems = TypingChecks.typeShape(load(caseIn("deep", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: $deepType }")))
        assertEquals(1, problems.size)
        assertTrue(problems[0].contains("case 'deep'"), problems[0])
        assertEquals(3, TypingChecks.typeDepth(load("{ type: bag, element: { type: row, fields: [ { name: \"a\", type: integer } ] } }")[0]))
    }

    @Test
    fun symbolicLinksAreRejected(@TempDir dir: File) {
        val real = File(dir, "real").apply { mkdirs() }
        File(real, "a.ion").writeText("catalog::{ name: \"c\", tables: [] }")
        assertEquals(1, typingFilesUnder(real).size)
        val linkedFileRoot = File(dir, "linked-file").apply { mkdirs() }
        val linkedDirRoot = File(dir, "linked-dir").apply { mkdirs() }
        val made = try {
            Files.createSymbolicLink(File(linkedFileRoot, "b.ion").toPath(), File(real, "a.ion").toPath())
            Files.createSymbolicLink(File(linkedDirRoot, "sub").toPath(), real.toPath())
            true
        } catch (e: UnsupportedOperationException) {
            false
        } catch (e: FileSystemException) {
            false
        } catch (e: SecurityException) {
            false
        }
        assumeTrue(made, "symbolic links cannot be created here")
        assertThrows<IllegalStateException> { typingFilesUnder(linkedFileRoot) }
        assertThrows<IllegalStateException> { typingFilesUnder(linkedDirRoot) }
    }

    @Test
    fun checkCaseVariantsAndDeepDocumentsInCrossFileChecks() {
        // Case variants of one prefix path are reported once.
        val variants = load("""catalog::{ name: "e", tables: [ { path: ["Archive"], type: struct }, { path: ["archive"], type: struct }, { path: ["archive", "x"], type: struct } ] }""")
        val p = TypingChecks.duplicateCatalogs(mapOf("v.ion" to variants))
        assertEquals(1, p.count { it.contains("is also a namespace") }, p.toString())
        // A too-deep document is named, so the cross-file check fails with its real cause.
        val n = MAX_DOCUMENT_DEPTH + 5
        val deep = load("[".repeat(n) + "]".repeat(n))
        val ok = load("""catalog::{ name: "c", tables: [] }""")
        assertEquals(listOf("deep.ion"), TypingChecks.tooDeepDocuments(mapOf("ok.ion" to ok, "deep.ion" to deep)).map { it.substringBefore(":") })
        // S-expressions count toward the document depth too.
        assertEquals(1, TypingChecks.tooDeep(load("(".repeat(n) + ")".repeat(n))).size)
    }

    @Test
    fun checkSqlFixedDefaults() {
        // SQL-fixed defaults listed as unspecified must hold the default.
        assertNone(TypingChecks.typeRules(load("{ type: decimal, precision: 5, scale: 0, unspecified: [scale] }")))
        assertEquals(1, TypingChecks.typeRules(load("{ type: decimal, precision: 5, scale: 2, unspecified: [scale] }")).size)
        assertEquals(1, TypingChecks.typeRules(load("{ type: char, length: 5, unspecified: [length] }")).size)
        assertEquals(1, TypingChecks.typeRules(load("{ type: timestamp, precision: 0, unspecified: [precision] }")).size)
        assertNone(TypingChecks.typeRules(load("{ type: time, precision: 0, unspecified: [precision] }")))
        assertEquals(1, TypingChecks.typeRules(load("{ type: interval, qualifier: day, precision: 9, unspecified: [precision] }")).size)
        assertEquals(1, TypingChecks.typeRules(load("{ type: interval, qualifier: second, precision: 2, fractional_precision: 0, unspecified: [fractional_precision] }")).size)
        // Implementation-defined defaults may hold any value.
        assertNone(TypingChecks.typeRules(load("{ type: decimal, precision: 10, scale: 0, unspecified: [precision, scale] }")))
        assertNone(TypingChecks.typeRules(load("{ type: varchar, length: 100, unspecified: [length] }")))
        assertNone(TypingChecks.typeRules(load("{ type: clob, length: 2147483647, unspecified: [length] }")))
    }

    @Test
    fun checkFloatStandardSpelling() {
        assertEquals(1, TypingChecks.typeRules(load("{ type: float, precision: 24 }")).size)
        assertEquals(1, TypingChecks.typeRules(load("{ type: float, precision: 53 }")).size)
        assertNone(TypingChecks.typeRules(load("{ type: float, precision: 10 }")))
        assertNone(TypingChecks.typeRules(load("real")))
    }

    @Test
    fun checkOmittedSessionPathIsTheCatalogRoot() {
        // A table at the catalog's root resolves without a path; one in a namespace needs it.
        val root = load(caseIn("r", """{ catalog: "c" }"""))
        assertNone(TypingChecks.unresolvedSessions(mapOf("r.ion" to root), catalogs))
    }

    @Test
    fun checkEmptyColumnNamesAreReportedOnce() {
        val t = load("""catalog::{ name: "c", tables: [ { path: ["t"], type: { type: bag, element: { type: row, fields: [ { name: "", type: integer }, { name: "", type: string } ] } } } ] }""")
        assertEquals(1, TypingChecks.tableTypes(t).size, TypingChecks.tableTypes(t).toString())
    }

    @Test
    fun checkPrefixMessagesAndSessionHint() {
        val prefix = load("""catalog::{ name: "e", tables: [ { path: ["archive"], type: struct }, { path: ["archive", "a"], type: struct }, { path: ["archive", "b"], type: struct } ] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(mapOf("p.ion" to prefix)).size)
        val wrongCase = load(caseIn("w", """{ catalog: "C" }"""))
        val p = TypingChecks.unresolvedSessions(mapOf("w.ion" to wrongCase), catalogs)
        assertEquals(1, p.size)
        assertTrue(p[0].contains("did you mean 'c'"), p[0])
    }

    @Test
    fun checkDepthBoundaries() {
        // Exactly at each limit: no problem.
        val atTypeLimit = "{ type: array, element: ".repeat(MAX_TYPE_DEPTH - 1) + "bool" + " }".repeat(MAX_TYPE_DEPTH - 1)
        assertEquals(MAX_TYPE_DEPTH, TypingChecks.typeDepth(load(atTypeLimit)[0]))
        val okCase = caseIn("at", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: $atTypeLimit }")
        assertNone(TypingChecks.typeShape(load(okCase)))
        // Top-level value at depth 0, so MAX_DOCUMENT_DEPTH + 1 nested lists reach depth MAX_DOCUMENT_DEPTH.
        val atDocLimit = "[".repeat(MAX_DOCUMENT_DEPTH + 1) + "]".repeat(MAX_DOCUMENT_DEPTH + 1)
        assertNone(TypingChecks.tooDeep(load(atDocLimit)))
        val overDocLimit = "[".repeat(MAX_DOCUMENT_DEPTH + 2) + "]".repeat(MAX_DOCUMENT_DEPTH + 2)
        assertEquals(1, TypingChecks.tooDeep(load(overDocLimit)).size)
    }

    @Test
    fun checkOverDeepDocumentsFailCleanlyBeforeTheSchema() {
        // The sequence the file validators run, on documents far deeper than both limits: a clean
        // problem, not a stack overflow.
        val n = 5000
        val deepType = "{ type: array, element: ".repeat(n) + "bool" + " }".repeat(n)
        val deepCase = caseIn("deep", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: $deepType }")
        val p1 = TypingChecks.beforeSchema(load(deepCase), "test")
        assertEquals(1, p1.size, p1.toString())
        val deepNamespaces = "a::[".repeat(n) + caseIn("x", """{ catalog: "c" }""") + "]".repeat(n)
        assertEquals(1, TypingChecks.beforeSchema(load(deepNamespaces), "test").size)
        assertEquals(1, TypingChecks.beforeSchema(load(""), "test").size)
    }

    @Test
    fun checkMapKeysAreNotUnknownAndBareMapIsLeftToTheSchema() {
        val unknownKey = caseIn("m", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: { type: map, key: unknown, value: integer } }")
        assertEquals(1, TypingChecks.typeShape(load(unknownKey)).size)
        val dynamicKey = caseIn("m", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: { type: map, key: dynamic, value: integer } }")
        assertNone(TypingChecks.typeShape(load(dynamicKey)))
        val bareMap = load(caseIn("m", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: map }"))
        assertNone(TypingChecks.typeShape(bareMap))
        assertInvalid(testDocument, bareMap)
    }

    @Test
    fun checkMapKeys() {
        val bad = caseIn("m", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: { type: map, key: { type: bag, element: integer }, value: integer } }")
        assertEquals(1, TypingChecks.typeShape(load(bad)).size)
        val ok = caseIn("m", """{ catalog: "c" }""").replace("{ result: TypeCheckFail }", "{ result: TypeCheckSuccess, type: { type: map, key: string, value: { type: bag, element: integer } } }")
        assertNone(TypingChecks.typeShape(load(ok)))
    }

    @Test
    fun checkBlankStatementsAndNamespaces() {
        val blank = load("""{ name: "b", statement: "   ", session: { catalog: "c" }, assert: { result: TypeCheckFail } }""")
        assertEquals(1, TypingChecks.blankStatements(blank).size)
        assertEquals(1, TypingChecks.badNamespaces(load("[ ${caseIn("x", """{ catalog: "c" }""")} ]")).size)
        assertEquals(1, TypingChecks.badNamespaces(load("a::b::[ ${caseIn("x", """{ catalog: "c" }""")} ]")).size)
        assertNone(TypingChecks.badNamespaces(load("'ns'::[ ${caseIn("x", """{ catalog: "c" }""")} ]")))
    }

    @Test
    fun checkTableTypes() {
        fun tables(t: String) = load("""catalog::{ name: "c", tables: [ { path: ["t"], type: $t } ] }""")
        assertEquals(1, TypingChecks.tableTypes(tables("dynamic")).size)
        assertEquals(1, TypingChecks.tableTypes(tables("unknown")).size)
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: bag, element: dynamic }")).size)
        // Nested collections are followed to their element.
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: bag, element: { type: array, element: dynamic } }")).size)
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: array, element: { type: bag, element: unknown } }")).size)
        // A collection of scalars is a valid table type.
        assertNone(TypingChecks.tableTypes(tables("{ type: bag, element: integer }")))
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: bag, element: { type: row, fields: [ { name: \"a\", type: integer }, { name: \"a\", type: string } ] } }")).size)
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: bag, element: { type: row, fields: [ { name: \"\", type: integer } ] } }")).size)
        assertNone(TypingChecks.tableTypes(tables("{ type: bag, element: { type: row, fields: [ { name: \"a\", type: integer } ] } }")))
        // Column names differing only in case collide too.
        assertEquals(1, TypingChecks.tableTypes(tables("{ type: bag, element: { type: row, fields: [ { name: \"a\", type: integer }, { name: \"A\", type: string } ] } }")).size)
        assertNone(TypingChecks.tableTypes(tables("{ type: bag, element: struct }")))
        // A table may also be a single value, such as a row.
        assertNone(TypingChecks.tableTypes(tables("{ type: row, fields: [ { name: \"a\", type: { type: array, element: integer } } ] }")))
    }

    @Test
    fun checkAmbiguousTestTables() {
        fun table(t: String, marker: String = "") =
            load("""catalog::{ name: "c", tables: [ { path: ["t"], type: $t$marker } ] }""")
        val dupRow = "{ type: row, fields: [ { name: \"definition\", type: string }, { name: \"definition\", type: double }, { name: \"DEFINITION\", type: integer } ] }"
        // Without the marker, repeated columns and a dynamic table type are rejected.
        assertEquals(1, TypingChecks.tableTypes(table(dupRow)).size)
        assertEquals(1, TypingChecks.tableTypes(table("dynamic")).size)
        // With it, they are allowed.
        assertNone(TypingChecks.tableTypes(table(dupRow, ", ambiguous: true")))
        assertNone(TypingChecks.tableTypes(table("dynamic", ", ambiguous: true")))
        // The marker must be needed.
        val unneeded = TypingChecks.tableTypes(table("{ type: bag, element: struct }", ", ambiguous: true"))
        assertEquals(1, unneeded.size)
        assertTrue(unneeded[0].contains("marked ambiguous, but"), unneeded[0])
        // Only a table whose own type is dynamic is exempt, not a collection of dynamic.
        val bagOfDynamic = TypingChecks.tableTypes(table("{ type: bag, element: dynamic }", ", ambiguous: true"))
        assertTrue(bagOfDynamic.any { it.contains("does not declare the table's type") }, bagOfDynamic.toString())
        // Empty column names stay rejected on a marked table.
        val emptyName = TypingChecks.tableTypes(table("{ type: row, fields: [ { name: \"\", type: integer }, { name: \"a\", type: integer }, { name: \"A\", type: string } ] }", ", ambiguous: true"))
        assertEquals(listOf(true), emptyName.map { it.contains("column with an empty name") })
        // A nested row's repeated names need the marker too, and are covered by it.
        val nested = "{ type: bag, element: { type: row, fields: [ { name: \"x\", type: { type: row, fields: [ { name: \"e\", type: integer }, { name: \"E\", type: integer } ] } } ] } }"
        assertEquals(1, TypingChecks.tableTypes(table(nested)).size)
        assertNone(TypingChecks.tableTypes(table(nested, ", ambiguous: true")))
        // `unknown` is rejected even when marked, and then the marker is not needed either.
        val unknownMarked = TypingChecks.tableTypes(table("unknown", ", ambiguous: true"))
        assertEquals(listOf(true, true), listOf(unknownMarked.any { it.contains("does not declare") }, unknownMarked.any { it.contains("marked ambiguous, but") }))
        // The schema accepts the field only as a bool.
        assertValid(catalogDocument, table(dupRow, ", ambiguous: true"))
        assertInvalid(catalogDocument, table(dupRow, ", ambiguous: yes"))
        // Only `true` is allowed (the marker is omitted otherwise), with no annotation.
        assertInvalid(catalogDocument, table("{ type: bag, element: integer }", ", ambiguous: false"))
        assertInvalid(catalogDocument, table(dupRow, ", ambiguous: x::true"))
        // A null marker is not a marker.
        assertEquals(1, TypingChecks.tableTypes(table(dupRow, ", ambiguous: null.bool")).size)
    }

    @Test
    fun checkCaseInsensitiveAndPrefixTablePaths() {
        val caseOnly = load("""catalog::{ name: "e", tables: [ { path: ["orders"], type: struct }, { path: ["ORDERS"], type: struct } ] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(mapOf("e.ion" to caseOnly)).size)
        val catalogCase = load("""catalog::{ name: "examples", tables: [] } catalog::{ name: "Examples", tables: [] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(mapOf("x.ion" to catalogCase)).size)
        val prefix = load("""catalog::{ name: "e", tables: [ { path: ["archive"], type: struct }, { path: ["archive", "events"], type: struct } ] }""")
        assertEquals(1, TypingChecks.duplicateCatalogs(mapOf("p.ion" to prefix)).size)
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
                                { name: "i", type: { type: float, precision: 10, unspecified: [precision] } },
                                { name: "j", type: { type: variant, encoding: "ion" } },
                                // Repeated on purpose: a row keeps duplicate field names, in order.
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
    fun testFloatAndVariantRules() {
        assertInvalid(testDocument, success("{ type: float }"))
        assertInvalid(testDocument, success("{ type: float, precision: 0 }"))
        assertInvalid(testDocument, success("{ type: float, precision: 24, scale: 0 }"))
        assertInvalid(testDocument, success("{ type: variant }"))
        assertInvalid(testDocument, success("{ type: variant, encoding: \"\" }"))
        assertInvalid(testDocument, success("float"))
    }

    @Test
    fun testEmptySessionPathAndEmptyCodesAreRejected() {
        assertInvalid(testDocument, case("{ result: TypeCheckFail }", session = "session: { catalog: \"c\", path: [] },"))
        assertInvalid(testDocument, case("{ result: TypeCheckFail, codes: [] }"))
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

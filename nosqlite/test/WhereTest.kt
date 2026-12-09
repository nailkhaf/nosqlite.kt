package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/** Covers conditions: the SQL they render, how values are encoded, and what they match in stored documents. */
internal class WhereTest {

    object Users : Collection("users")

    @Test
    fun `comparisons render with bound values`() {
        val condition = where { ("age" gte 18) and ("name.last" eq "Smith") }

        val fragment = condition.render()

        assertEquals("(data ->> '$.age' >= ? AND data ->> '$.name.last' = ?)", fragment.sql)
        assertEquals(listOf(SqlValue.Integer(18), SqlValue.Text("Smith")), fragment.params)
    }

    @Test
    fun `every condition written in a block applies`() {
        val fragment = where {
            "age" gte 18
            "name.last" eq "Smith"
        }.render()

        assertEquals("(data ->> '$.age' >= ? AND data ->> '$.name.last' = ?)", fragment.sql)
        assertEquals(listOf(SqlValue.Integer(18), SqlValue.Text("Smith")), fragment.params)
    }

    @Test
    fun `statements render as the infix and they replace`() {
        assertEquals(
            where { ("age" gte 18) and ("name.last" eq "Smith") }.toString(),
            where { "age" gte 18; "name.last" eq "Smith" }.toString(),
        )
        assertEquals(
            where { (("age" gte 18) and ("name.last" eq "Smith")) and ("active" eq true) }.toString(),
            where { "age" gte 18; "name.last" eq "Smith"; "active" eq true }.toString(),
        )
    }

    @Test
    fun `a condition under an if applies only when it runs`() {
        fun adults(onlyActive: Boolean) = where {
            "age" gte 18
            if (onlyActive) "active" eq true
        }.toString()

        assertEquals("(data ->> '$.age' >= 18 AND data ->> '$.active' = 1)", adults(onlyActive = true))
        assertEquals("data ->> '$.age' >= 18", adults(onlyActive = false))
    }

    @Test
    fun `or and and blocks group the conditions written in them`() {
        val condition = where {
            "age" gte 18
            or {
                "role" eq "admin"
                "role" eq "owner"
                and { "active" eq true; "score" gt 1.5 }
            }
        }

        assertEquals(
            "(data ->> '$.age' >= 18 AND ((data ->> '$.role' = 'admin' OR data ->> '$.role' = 'owner') OR " +
                "(data ->> '$.active' = 1 AND data ->> '$.score' > 1.5)))",
            condition.toString(),
        )
    }

    @Test
    fun `a block with one condition is that condition`() {
        assertEquals("data ->> '$.age' >= 18", where { or { "age" gte 18 } }.toString())
        assertEquals("data ->> '$.age' >= 18", where { and { "age" gte 18 } }.toString())
    }

    @Test
    fun `infix operators take their operands out of the statements`() {
        val condition = where {
            "active" eq true
            ("age" lt 18) or ("age" gt 65)
            not("role" eq "admin")
        }

        assertEquals(
            "((data ->> '$.active' = 1 AND (data ->> '$.age' < 18 OR data ->> '$.age' > 65)) AND " +
                "NOT (data ->> '$.role' = 'admin'))",
            condition.toString(),
        )
    }

    @Test
    fun `a condition from the enclosing block is used once`() {
        val condition = where {
            val minor = "age" lt 18
            or { minor or ("age" gt 65) }
        }

        assertEquals("(data ->> '$.age' < 18 OR data ->> '$.age' > 65)", condition.toString())
    }

    @Test
    fun `a condition kept in a val and used nowhere still applies`() {
        val condition = where {
            @Suppress("UNUSED_VARIABLE", "unused")
            val adult = "age" gte 18
            "active" eq true
        }

        assertEquals("(data ->> '$.age' >= 18 AND data ->> '$.active' = 1)", condition.toString())
    }

    @Test
    fun `a block that writes no condition has none`() {
        assertEquals(null, whereOrNull { })
        assertEquals(null, whereOrNull { if (false) "age" gte 18 })
        assertEquals(
            "This block needs at least one condition",
            assertFailsWith<IllegalArgumentException> { where { } }.message,
        )
        assertEquals(
            "or { } needs at least one condition",
            assertFailsWith<IllegalArgumentException> { where { or { } } }.message,
        )
        assertEquals(
            "and { } needs at least one condition",
            assertFailsWith<IllegalArgumentException> { where { "age" gte 18; and { } } }.message,
        )
    }

    @Test
    fun `values bind as plain SQL values`() {
        fun param(block: Condition) = where(block).render().params.single()

        assertEquals(SqlValue.Text("member"), param { "role" eq "member" })
        assertEquals(SqlValue.Integer(18), param { "age" eq 18 })
        assertEquals(SqlValue.Integer(Long.MAX_VALUE), param { "id" eq Long.MAX_VALUE })
        assertEquals(SqlValue.Real(1.5), param { "score" eq 1.5 })
        assertEquals(SqlValue.Integer(1), param { "active" eq true }) // ->> gives booleans back as 1 and 0
        assertEquals(SqlValue.Integer(0), param { "active" neq false })
        assertEquals(SqlValue.Integer(1), param { "flags" contains true })
        assertEquals(SqlValue.Text(uuid("ada").toString()), param { "id" eq uuid("ada") })
    }

    @Test
    fun `integer literals and Int values bind as integers`() {
        fun bound(block: Condition): SqlValue = where(block).render().params.single()
        val age = 18

        assertEquals(SqlValue.Integer(18), bound { "age" eq 18 })
        assertEquals(SqlValue.Integer(-2), bound { "age" neq -2 })
        assertEquals(SqlValue.Integer(1), bound { "age" gt 1 })
        assertEquals(SqlValue.Integer(2), bound { "age" gte 2 })
        assertEquals(SqlValue.Integer(0), bound { "age" lt 0 })
        assertEquals(SqlValue.Integer(7), bound { "age" lte 7 })
        assertEquals(SqlValue.Integer(4), bound { "counts" contains 4 })
        assertEquals(SqlValue.Integer(18), bound { "age" eq age })
        assertEquals(SqlValue.Integer(18), bound { "counts" contains age })
        assertEquals(SqlValue.Integer(18), bound { "age" eq age.toLong() })
        assertEquals(
            listOf(SqlValue.Text("[1,2]")),
            where { "age" isIn listOf(1, 2) }.render().params,
        )
        assertEquals(
            listOf(SqlValue.Text("[1,2]")),
            where { "age" isIn listOf(1L, 2L) }.render().params,
        )
    }

    @Test
    fun `long double boolean and uuid overloads bind as SQL scalars`() {
        fun bound(block: Condition): SqlValue = where(block).render().params.single()
        val ada = uuid("ada")
        val alan = uuid("alan")

        assertEquals(SqlValue.Integer(Int.MIN_VALUE.toLong()), bound { "age" gt Int.MIN_VALUE.toLong() })
        assertEquals(SqlValue.Integer(Int.MAX_VALUE.toLong()), bound { "age" gte Int.MAX_VALUE.toLong() })
        assertEquals(SqlValue.Integer(18L), bound { "id" eq 18L })
        assertEquals(SqlValue.Integer(-2L), bound { "id" neq -2L })
        assertEquals(SqlValue.Integer(Long.MIN_VALUE), bound { "id" gt Long.MIN_VALUE })
        assertEquals(SqlValue.Integer(Long.MAX_VALUE), bound { "id" gte Long.MAX_VALUE })
        assertEquals(SqlValue.Integer(0L), bound { "id" lt 0L })
        assertEquals(SqlValue.Integer(7L), bound { "id" lte 7L })
        assertEquals(SqlValue.Integer(4L), bound { "ids" contains 4L })

        assertEquals(SqlValue.Real(1.5), bound { "score" eq 1.5 })
        assertEquals(SqlValue.Real(-0.5), bound { "score" neq -0.5 })
        assertEquals(SqlValue.Real(0.1), bound { "score" gt 0.1 })
        assertEquals(SqlValue.Real(0.0), bound { "score" gte 0.0 })
        assertEquals(SqlValue.Real(-1.0), bound { "score" lt -1.0 })
        assertEquals(SqlValue.Real(2.5), bound { "score" lte 2.5 })
        assertEquals(SqlValue.Real(0.1), bound { "scores" contains 0.1 })

        assertEquals(SqlValue.Integer(1), bound { "active" eq true })
        assertEquals(SqlValue.Integer(0), bound { "active" eq false })
        assertEquals(SqlValue.Integer(1), bound { "active" neq true })
        assertEquals(SqlValue.Text("[1,0]"), bound { "active" isIn listOf(true, false) })
        assertEquals(SqlValue.Integer(0), bound { "flags" contains false })

        assertEquals(SqlValue.Text(ada.toString()), bound { "id" eq ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "id" neq ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "id" gt ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "id" gte ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "id" lt ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "id" lte ada })
        assertEquals(SqlValue.Text(ada.toString()), bound { "refs" contains ada })
        assertEquals(
            SqlValue.Text("""["$ada","$alan"]"""),
            bound { "id" isIn listOf(ada, alan) },
        )
    }

    @Test
    fun `NaN and infinite numbers are rejected`() {
        val nan = assertFailsWith<IllegalArgumentException> { where { "score" eq Double.NaN } }
        assertFailsWith<IllegalArgumentException> { where { "score" gt Double.POSITIVE_INFINITY } }
        val infinite = assertFailsWith<IllegalArgumentException> { where { "score" lt Double.NEGATIVE_INFINITY } }
        assertFailsWith<IllegalArgumentException> { where { "score" isIn listOf(1.0, Double.NaN) } }
        assertFailsWith<IllegalArgumentException> { where { "scores" contains Double.POSITIVE_INFINITY } }

        assertEquals("Unsupported number: NaN, SQLite has no NaN or infinity", nan.message)
        assertEquals("Unsupported number: -Infinity, SQLite has no NaN or infinity", infinite.message)
    }

    @Test
    fun `null checks render as IS NULL`() {
        assertEquals("data ->> '$.nickname' IS NULL", where { "nickname" eq null }.render().sql)
        assertEquals("data ->> '$.nickname' IS NOT NULL", where { "nickname" neq null }.render().sql)
    }

    @Test
    fun `a nullable value compares as itself or as null`() {
        fun sql(block: Condition) = where(block).toString()
        val noText: String? = null
        val noInt: Int? = null
        val noLong: Long? = null
        val noDouble: Double? = null
        val noBoolean: Boolean? = null
        val noUuid: Uuid? = null
        val text: String? = "bobby"
        val int: Int? = 18
        val long: Long? = 18L
        val double: Double? = 1.5
        val boolean: Boolean? = true
        val id: Uuid? = uuid("ada")

        for (isNull in listOf(
            sql { "x" eq noText }, sql { "x" eq noInt }, sql { "x" eq noLong },
            sql { "x" eq noDouble }, sql { "x" eq noBoolean }, sql { "x" eq noUuid },
        )) assertEquals("data ->> '$.x' IS NULL", isNull)
        for (isNotNull in listOf(
            sql { "x" neq noText }, sql { "x" neq noInt }, sql { "x" neq noLong },
            sql { "x" neq noDouble }, sql { "x" neq noBoolean }, sql { "x" neq noUuid },
        )) assertEquals("data ->> '$.x' IS NOT NULL", isNotNull)
        assertEquals("data ->> '$.x' = 'bobby'", sql { "x" eq text })
        assertEquals("data ->> '$.x' != 'bobby'", sql { "x" neq text })
        assertEquals("data ->> '$.x' = 18", sql { "x" eq int })
        assertEquals("data ->> '$.x' != 18", sql { "x" neq long })
        assertEquals("data ->> '$.x' = 1.5", sql { "x" eq double })
        assertEquals("data ->> '$.x' != 1", sql { "x" neq boolean })
        assertEquals("data ->> '$.x' = '${uuid("ada")}'", sql { "x" eq id })
    }

    @Test
    fun `like binds its pattern`() {
        val fragment = where { "name.last" like "Lo%" }.render()

        assertEquals("data ->> '$.name.last' LIKE ?", fragment.sql)
        assertEquals(listOf(SqlValue.Text("Lo%")), fragment.params)
    }

    @Test
    fun `isIn binds its values as one JSON array`() {
        val literals = where { "age" isIn listOf(1, 2) }.render()
        val longs = where { "id" isIn listOf(Long.MIN_VALUE, Long.MAX_VALUE) }.render()
        val doubles = where { "score" isIn listOf(30.0, 40.5) }.render()

        assertEquals("data ->> '$.age' IN (SELECT value FROM json_each(?))", literals.sql)
        assertEquals("data ->> '$.id' IN (SELECT value FROM json_each(?))", longs.sql)
        assertEquals("data ->> '$.score' IN (SELECT value FROM json_each(?))", doubles.sql)
        assertEquals(listOf(SqlValue.Text("[1,2]")), literals.params)
        assertEquals(listOf(SqlValue.Text("[${Long.MIN_VALUE},${Long.MAX_VALUE}]")), longs.params)
        assertEquals(listOf(SqlValue.Text("[30.0,40.5]")), doubles.params)
        assertEquals("data ->> '$.age' IN (1, 2)", where { "age" isIn listOf(1, 2) }.toString())
    }

    @Test
    fun `isIn spells out its values inline`() {
        assertEquals("data ->> '$.id' IN ('ann', 'o''brien')", where { "id" isIn listOf("ann", "o'brien") }.toString())
    }

    @Test
    fun `isIn of nothing matches nothing`() {
        assertEquals("0 = 1", where { "age" isIn emptyList<String>() }.render().sql)
        assertEquals("0 = 1", where { "id" isIn emptyList<Long>() }.render().sql)
        assertEquals("0 = 1", where { "score" isIn emptyList<Double>() }.render().sql)
        assertEquals("0 = 1", where { "active" isIn emptyList<Boolean>() }.render().sql)
        assertEquals("0 = 1", where { "id" isIn emptyList<Uuid>() }.render().sql)
    }

    @Test
    fun `contains looks for an array element`() {
        val fragment = where { "tags" contains "kotlin" }.render()

        assertEquals("EXISTS (SELECT 1 FROM json_each(data, '$.tags') WHERE value = ?)", fragment.sql)
        assertEquals(listOf(SqlValue.Text("kotlin")), fragment.params)
    }

    @Test
    fun `containsAll looks for every one of its values`() {
        val fragment = where { "tags" containsAll listOf("kotlin", "sql") }.render()

        assertEquals(
            "(EXISTS (SELECT 1 FROM json_each(data, '$.tags') WHERE value = ?) AND " +
                "EXISTS (SELECT 1 FROM json_each(data, '$.tags') WHERE value = ?))",
            fragment.sql,
        )
        assertEquals(listOf(SqlValue.Text("kotlin"), SqlValue.Text("sql")), fragment.params)
    }

    @Test
    fun `containsAll with one value is the single-element contains`() {
        assertEquals(
            where { "tags" contains "kotlin" }.toString(),
            where { "tags" containsAll listOf("kotlin") }.toString(),
        )
    }

    @Test
    fun `containsAll of nothing matches everything`() {
        assertEquals("1 = 1", where { "tags" containsAll emptyList<String>() }.render().sql)
        assertEquals("1 = 1", where { "counts" containsAll emptyList<Long>() }.render().sql)
        assertEquals("1 = 1", where { "scores" containsAll emptyList<Double>() }.render().sql)
        assertEquals("1 = 1", where { "flags" containsAll emptyList<Boolean>() }.render().sql)
        assertEquals("1 = 1", where { "refs" containsAll emptyList<Uuid>() }.render().sql)
    }

    @Test
    fun `containsAny looks for any of its values with one parameter`() {
        val fragment = where { "tags" containsAny listOf("kotlin", "sql") }.render()

        assertEquals(
            "EXISTS (SELECT 1 FROM json_each(data, '$.tags') WHERE value IN (SELECT value FROM json_each(?)))",
            fragment.sql,
        )
        assertEquals(listOf(SqlValue.Text("""["kotlin","sql"]""")), fragment.params)
    }

    @Test
    fun `containsAny spells out its values inline`() {
        assertEquals(
            "EXISTS (SELECT 1 FROM json_each(data, '$.tags') WHERE value IN ('kotlin', 'o''brien'))",
            where { "tags" containsAny listOf("kotlin", "o'brien") }.toString(),
        )
    }

    @Test
    fun `containsAny of nothing matches nothing`() {
        assertEquals("0 = 1", where { "tags" containsAny emptyList<String>() }.render().sql)
        assertEquals("0 = 1", where { "counts" containsAny emptyList<Long>() }.render().sql)
        assertEquals("0 = 1", where { "scores" containsAny emptyList<Double>() }.render().sql)
        assertEquals("0 = 1", where { "flags" containsAny emptyList<Boolean>() }.render().sql)
        assertEquals("0 = 1", where { "refs" containsAny emptyList<Uuid>() }.render().sql)
    }

    @Test
    fun `array conditions encode their values like the single-element contains`() {
        fun params(block: Condition) = where(block).render().params
        val ada = uuid("ada")

        assertEquals(listOf(SqlValue.Integer(1), SqlValue.Integer(2)), params { "counts" containsAll listOf(1, 2) })
        assertEquals(listOf(SqlValue.Real(0.1), SqlValue.Real(2.5)), params { "scores" containsAll listOf(0.1, 2.5) })
        assertEquals(
            listOf(SqlValue.Integer(1), SqlValue.Integer(0)),
            params { "flags" containsAll listOf(true, false) },
        )
        assertEquals(
            listOf(SqlValue.Text(ada.toString()), SqlValue.Text(uuid("bob").toString())),
            params { "refs" containsAll listOf(ada, uuid("bob")) },
        )
        assertEquals(listOf(SqlValue.Text("[1,2]")), params { "counts" containsAny listOf(1, 2) })
        assertEquals(listOf(SqlValue.Text("[0.1,2.5]")), params { "scores" containsAny listOf(0.1, 2.5) })
        assertEquals(listOf(SqlValue.Text("[1,0]")), params { "flags" containsAny listOf(true, false) })
        assertEquals(listOf(SqlValue.Text("""["$ada"]""")), params { "refs" containsAny listOf(ada) })
        assertFailsWith<IllegalArgumentException> { where { "scores" containsAll listOf(Double.NaN) } }
        assertFailsWith<IllegalArgumentException> { where { "scores" containsAny listOf(Double.NaN) } }
    }

    @Test
    fun `inline rendering spells values out as literals`() {
        val condition = where { not(("active" eq true) or ("nickname" eq "o'neil")) }

        val fragment = condition.render(inline = true)

        assertEquals("NOT ((data ->> '$.active' = 1 OR data ->> '$.nickname' = 'o''neil'))", fragment.sql)
        assertEquals(emptyList(), fragment.params)
        assertEquals(fragment.sql, condition.toString())
    }

    @Test
    fun `conditions match stored documents`() = runTest {
        val db = NoSqlite { +Users }
        db.write {
            Users.insert(user("ann", 17, tags = listOf("kotlin", "sql"), role = Role.Admin))
            Users.insert(user("bob", 30, active = false, score = 2.5, nickname = "bobby"))
            Users.insert(user("cid", 45, last = "Jones", tags = listOf("kotlin")))
        }
        val expected = listOf(
            matching("bob", "cid") { "age" gte 18 },
            matching("ann") { "role" eq "Admin" },
            matching("bob", "cid") { "role" eq "member" },
            matching("bob") { "active" eq false },
            matching("ann", "cid") { "active" eq true },
            matching("bob") { "active" neq true },
            matching("ann", "cid") { "active" isIn listOf(true) },
            matching("bob") { "active" isIn listOf(false) },
            matching { "missing" eq false },
            matching("bob") { "score" gt 1.0 },
            matching("ann", "cid") { "nickname" eq null },
            matching("bob") { "nickname" neq null },
            matching("ann", "bob", "cid") { "missing" eq null },
            matching { "missing" neq null },
            matching("bob") { "nickname" eq ("bobby" as String?) },
            matching("ann", "cid") { "nickname" eq (null as String?) },
            matching("ann", "cid") { "tags" contains "kotlin" },
            matching("cid") { ("tags" contains "kotlin") and ("age" gt 18) },
            matching("ann", "cid") { ("age" lt 18) or ("name.last" eq "Jones") },
            matching("bob") { not("tags" contains "kotlin") },
            matching("cid") { "tags" contains "kotlin"; "age" gt 18 },
            matching("ann", "cid") { or { "age" lt 18; "name.last" eq "Jones" } },
            matching("ann") { "active" eq true; or { "role" eq "Admin"; and { "age" gt 40; "score" gt 1.0 } } },
            matching("bob") { "active" eq false; ("age" lt 18) or ("age" gt 20) },
            matching("ann") { "tags" containsAll listOf("kotlin", "sql") },
            matching("ann", "cid") { "tags" containsAll listOf("kotlin") },
            matching { "tags" containsAll listOf("kotlin", "rust") },
            matching("ann", "bob", "cid") { "tags" containsAll emptyList<String>() },
            matching("ann", "cid") { "tags" containsAny listOf("sql", "kotlin") },
            matching("ann") { "tags" containsAny listOf("sql", "rust") },
            matching { "tags" containsAny listOf("rust") },
            matching { "tags" containsAny emptyList<String>() },
            matching("bob") { not("tags" containsAny listOf("kotlin", "sql")) },
            matching { "missing" containsAny listOf("kotlin") },
            matching("cid") { ("tags" containsAll listOf("kotlin")) and not("tags" containsAny listOf("sql")) },
            matching("ann", "bob") { "email" isIn listOf("ann@example.com", "bob@example.com") },
            matching("cid") { "name.last" eq "Jones" },
            matching("ann", "bob", "cid") { "email" like "%@EXAMPLE.com" },
            matching("cid") { "name.last" like "jo%" },
            matching("bob") { "email" like "b_b@example.com" },
            matching { "email" like "b_" },
            matching { "age" isIn emptyList<String>() },
            matching("ann", "cid") { "age" isIn listOf(17, 45) },
            matching("bob") { "score" isIn listOf(2.5, 3.0) },
            matching("ann") { "id" eq uuid("ann") },
            matching("ann", "bob") { "id" gt uuid("cid") },
            matching("bob", "cid") { "id" isIn listOf(uuid("bob"), uuid("cid")) },
        )

        for ((condition, ids) in expected) {
            assertEquals(ids, db.idsWhere(condition), condition.toString())
        }
    }

    @Test
    fun `isIn takes more values than SQLite takes parameters`() = runTest {
        val db = NoSqlite { +Users }
        db.write {
            Users.insert(user("ann", 17))
            Users.insert(user("bob", 40_000))
        }

        val ids = db.idsWhere(where { "age" isIn (17L..50_000L).filter { it != 40_000L } })

        assertEquals(listOf("ann"), ids)
    }

    @Test
    fun `each SQL scalar matches the value it is stored as`() = runTest {
        val db = NoSqlite { +Measures }
        val tenth = measure(label = "a", score = 0.1, on = true, note = "kept", counts = listOf(2, 3))
        val other = measure(label = "b", count = 9, serial = 1, score = 2.5, on = false)
        db.write {
            Measures.insert(tenth)
            Measures.insert(other)
        }

        val found = db.read {
            Measures.list<Measure> {
                where {
                    ("id" eq tenth.id) and
                        ("id" neq other.id) and
                        ("id" lt other.id) and
                        ("id" isIn listOf(tenth.id, other.id)) and
                        ("refs" contains tenth.id) and
                        ("label" eq "a") and
                        ("label" neq "b") and
                        ("count" gte 2) and
                        ("count" gt 1) and
                        ("count" lte 2) and
                        ("count" lt 3) and
                        ("serial" eq Long.MAX_VALUE) and
                        ("score" eq 0.1) and
                        ("score" gt 0.0) and
                        ("on" eq true) and
                        ("note" eq "kept") and
                        ("counts" contains 2) and
                        ("serials" contains Long.MAX_VALUE) and
                        ("scores" contains 0.1) and
                        ("flags" contains true) and
                        ("labels" contains "a") and
                        ("count" isIn listOf(2, 4)) and
                        ("serial" isIn listOf(Long.MAX_VALUE)) and
                        ("score" isIn listOf(0.1, 0.2)) and
                        ("on" isIn listOf(true)) and
                        ("label" isIn listOf("a", "z")) and
                        ("label" like "a%")
                }
            }
        }
        val missing = db.read { Measures.list<Measure> { where { "note" eq null; "on" eq false } } }
        val nan = assertFailsWith<IllegalArgumentException> { where { "score" eq Double.NaN } }

        assertEquals(listOf(tenth), found)
        assertEquals(listOf(other), missing)
        assertEquals("Unsupported number: NaN, SQLite has no NaN or infinity", nan.message)
    }

    private fun matching(vararg ids: String, block: Condition) = where(block) to ids.toList()

    private suspend fun NoSqlite.idsWhere(condition: Where): List<String> {
        val fragment = condition.render()
        return pool().readSql {
            statement(
                "SELECT substr(data ->> '$.email', 1, instr(data ->> '$.email', '@') - 1) " +
                    "FROM nsq_users WHERE ${fragment.sql} ORDER BY rowid",
            ) { statement ->
                statement.bind(fragment.params)
                buildList { while (statement.step()) add(statement.getText(0)) }
            }
        }
    }
}

@Serializable
internal data class Measure(
    val id: Uuid,
    val label: String,
    val count: Int,
    val serial: Long,
    val score: Double,
    val on: Boolean,
    val note: String? = null,
    val counts: List<Int> = emptyList(),
    val serials: List<Long> = emptyList(),
    val scores: List<Double> = emptyList(),
    val flags: List<Boolean> = emptyList(),
    val labels: List<String> = emptyList(),
    val refs: List<Uuid> = emptyList(),
)

internal object Measures : Collection("measures")

private fun measure(
    label: String,
    count: Int = 2,
    serial: Long = Long.MAX_VALUE,
    score: Double = 0.1,
    on: Boolean = true,
    note: String? = null,
    counts: List<Int> = listOf(2),
    serials: List<Long> = listOf(serial),
    scores: List<Double> = listOf(score),
    flags: List<Boolean> = listOf(on),
    labels: List<String> = listOf(label),
    refs: List<Uuid> = listOf(uuid(label)),
): Measure = Measure(uuid(label), label, count, serial, score, on, note, counts, serials, scores, flags, labels, refs)

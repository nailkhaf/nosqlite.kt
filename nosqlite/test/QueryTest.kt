package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers sorting and counting documents. */
internal class QueryTest {

    @Serializable
    data class Name(val first: String, val last: String)

    @Serializable
    data class User(val id: Uuid, val name: Name, val age: Int? = null)

    object Users : Collection("users") {
        val byAge = index("age")
        val byAgeNewest = index {
            "age".asc
            "id".desc
        }
    }

    private val ada = User(uuid("ada"), Name("Ada", "Lovelace"), 36)
    private val alan = User(uuid("alan"), Name("Alan", "Turing"), 41)
    private val grace = User(uuid("grace"), Name("Grace", "Hopper"), 36)
    private val linus = User(uuid("linus"), Name("Linus", "Torvalds"))

    private suspend fun database(): NoSqlite = NoSqlite { +Users }.also { db ->
        db.write { for (user in listOf(ada, alan, grace, linus)) Users.insert(user) }
    }

    @Test
    fun `asc puts the smallest first and nulls first`() = runTest {
        val db = database()

        val users = db.read { Users.list<User> { orderBy { "age".asc } } }

        assertEquals(listOf(null, 36, 36, 41), users.map { it.age })
        assertEquals(setOf(linus, ada, grace, alan), users.toSet())
    }

    @Test
    fun `desc puts the largest first and nulls last`() = runTest {
        val db = database()

        val users = db.read { Users.list<User> { orderBy { "age".desc } } }

        assertEquals(listOf(41, 36, 36, null), users.map { it.age })
        assertEquals(setOf(alan, ada, grace, linus), users.toSet())
    }

    @Test
    fun `nullsFirst moves null and missing values to either end`() = runTest {
        val db = database()

        db.read {
            assertEquals(
                listOf(36, 36, 41, null),
                Users.list<User> { orderBy { "age".asc(nullsFirst = false) } }.map { it.age },
            )
            assertEquals(
                listOf(null, 41, 36, 36),
                Users.list<User> { orderBy { "age".desc(nullsFirst = true) } }.map { it.age },
            )
            assertEquals(
                listOf(null, 36, 36, 41),
                Users.list<User> { orderBy { "age".asc(nullsFirst = true) } }.map { it.age },
            )
            assertEquals(
                listOf(41, 36, 36, null),
                Users.list<User> { orderBy { "age".desc(nullsFirst = false) } }.map { it.age },
            )
        }
    }

    @Test
    fun `only a placement that is not the default renders`() {
        fun sorted(keys: OrderScope.() -> Unit): String = Queries.selectSql(Users.name, query { orderBy(keys) }).sql
            .substringAfter("ORDER BY ").substringBefore(" LIMIT")

        assertEquals("data ->> '$.age' ASC", sorted { "age".asc })
        assertEquals("data ->> '$.age' ASC", sorted { "age".asc(nullsFirst = true) })
        assertEquals("data ->> '$.age' ASC NULLS LAST", sorted { "age".asc(nullsFirst = false) })
        assertEquals("data ->> '$.age' DESC", sorted { "age".desc })
        assertEquals("data ->> '$.age' DESC", sorted { "age".desc(nullsFirst = false) })
        assertEquals("data ->> '$.age' DESC NULLS FIRST", sorted { "age".desc(nullsFirst = true) })
        assertEquals(
            "[age asc nulls last, id desc nulls first]",
            query { orderBy { "age".asc(nullsFirst = false); "id".desc(nullsFirst = true) } }.orderBy.toString(),
        )
    }

    @Test
    fun `a unique last key orders equal sort keys`() = runTest {
        val db = database()

        val users = db.read { Users.list<User> { where { "age" eq 36 }; orderBy { "age".asc; "id".asc } } }

        assertEquals(listOf(ada, grace), users)
    }

    @Test
    fun `later keys break ties of earlier ones`() = runTest {
        val db = database()

        val users = db.read {
            Users.list<User> { orderBy { "age".desc; "name.last".asc } }
        }

        assertEquals(listOf(alan, grace, ada, linus), users)
    }

    @Test
    fun `nested fields sort`() = runTest {
        val db = database()

        val users = db.read { Users.list<User> { orderBy { "name.last".asc } } }

        assertEquals(listOf(grace, ada, linus, alan), users)
    }

    @Test
    fun `pages follow the order`() = runTest {
        val db = database()
        db.read {
            assertEquals(listOf(alan, ada), Users.list<User> { orderBy { "age".desc; "id".asc }; limit(2) })
            assertEquals(
                listOf(grace, linus),
                Users.list<User> { orderBy { "age".desc; "id".asc }; limit(2); offset(2) },
            )
            assertEquals(
                listOf(ada),
                Users.list<User> {
                    where { "age" neq null }
                    orderBy { "age".desc; "id".asc }
                    limit(1)
                    offset(1)
                },
            )
        }
    }

    @Test
    fun `sorting by an indexed field reads the index in order`() = runTest {
        val db = database()
        val sql = Queries.selectSql(Users.name, query { orderBy { "age".asc } }).sql

        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "1")).joinToString { it.last()!! }

        assertTrue(Users.byAge.name in plan, plan)
        assertFalse("TEMP B-TREE" in plan, plan)
    }

    @Test
    fun `a descending sort on an indexed field uses the index without a temp b-tree`() = runTest {
        val db = database()
        val sql = Queries.selectSql(Users.name, query { orderBy { "age".desc } }).sql

        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "1")).joinToString { it.last()!! }

        assertTrue(Users.byAge.name in plan, plan)
        assertFalse("TEMP B-TREE" in plan, plan)
    }

    @Test
    fun `a sort that moves nulls still reads the index in order`() = runTest {
        val db = database()

        val sorts = listOf<OrderScope.() -> Unit>({ "age".asc(nullsFirst = false) }, { "age".desc(nullsFirst = true) })
        for (keys in sorts) {
            val sql = Queries.selectSql(Users.name, query { orderBy(keys) }).sql
            val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "1")).joinToString { it.last()!! }

            assertTrue(Users.byAge.name in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }
    }

    @Test
    fun `a mixed direction index serves forward and reverse sorts without a temp b-tree`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(linus, grace, ada, alan), Users.list<User> { orderBy { "age".asc; "id".desc } })
            assertEquals(listOf(alan, ada, grace, linus), Users.list<User> { orderBy { "age".desc; "id".asc } })
            assertEquals(listOf(ada, alan, grace, linus), Users.list<User> { orderBy { "id".asc } })
            assertEquals(listOf(linus, grace, alan, ada), Users.list<User> { orderBy { "id".desc } })
        }

        for (order in listOf<OrderScope.() -> Unit>(
            { "age".asc; "id".desc },
            { "age".desc; "id".asc },
            { "id".asc },
            { "id".desc },
        )) {
            val sql = Queries.selectSql(Users.name, query { orderBy(order) }).sql
            val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "1")).joinToString { it.last()!! }
            assertTrue("USING INDEX" in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }
    }

    @Test
    fun `keyset pagination on id seeks the id index without a temp b-tree`() = runTest {
        val db = database()

        db.read {
            val firstPage = Users.list<User> {
                orderBy { "id".asc }
                limit(2)
            }
            val secondPage = Users.list<User> {
                where { "id" gt firstPage.last().id }
                orderBy { "id".asc }
                limit(2)
            }
            assertEquals(listOf(ada, alan), firstPage)
            assertEquals(listOf(grace, linus), secondPage)
        }

        val select = Queries.selectSql(
            Users.name,
            query {
                where { "id" gt ada.id }
                orderBy { "id".asc }
                limit(2)
            },
        )
        val params = select.params.iterator()
        val sql = Regex("\\?").replace(select.sql) { params.next().literal }
        val plan = db.querySql("EXPLAIN QUERY PLAN $sql").joinToString { it.last()!! }
        assertTrue("SEARCH nsq_users USING INDEX" in plan, plan)
        assertFalse("TEMP B-TREE" in plan, plan)
    }

    @Test
    fun `invalid order fields are rejected`() {
        val error = assertFailsWith<IllegalArgumentException> { query { orderBy { "first name".desc } } }

        assertEquals("Invalid field 'first name': keys must be identifiers", error.message)
    }

    @Test
    fun `orders read as their field and direction`() {
        val query = query { orderBy { "name.last".asc; "age".desc } }

        assertEquals("[name.last asc, age desc]", query.orderBy.toString())
    }

    @Test
    fun `each part of a query is set once`() {
        val messages = listOf<QueryScope.() -> Unit>(
            { orderBy { "age".asc }; orderBy { "age".desc } },
            { limit(1); limit(2) },
            { offset(1); offset(2) },
        ).map { assertFailsWith<IllegalStateException> { query(it) }.message }

        assertEquals(
            listOf("orderBy is already set", "limit is already set", "offset is already set"),
            messages,
        )
    }

    @Test
    fun `each where adds its conditions with and`() {
        val oneBlock = query { where { "age" gt 1; "age" lt 9 } }
        val twoBlocks = query { where { "age" gt 1 }; where { }; where { "age" lt 9 } }

        assertEquals(oneBlock.condition.toString(), twoBlocks.condition.toString())
        assertEquals(null, query { where { }; where { } }.condition)
    }

    @Test
    fun `a query without parts selects everything`() {
        val query = query { }

        assertEquals(null, query.condition)
        assertEquals(emptyList(), query.orderBy)
        assertEquals(Int.MAX_VALUE, query.limit)
        assertEquals(0, query.offset)
        assertFalse("ORDER BY" in Queries.selectSql(Users.name, query).sql)
    }

    @Test
    fun `a where block that writes no condition selects everything`() = runTest {
        val db = database()
        val minAge: Int? = null

        db.read {
            assertEquals(4, Users.list<User> { where { if (minAge != null) "age" gte minAge } }.size)
            assertEquals(4, Users.count { })
            assertTrue(Users.exists { })
            assertEquals(2, Users.byAge(36).count { })
        }
        assertEquals(null, query { where { } }.condition)
    }

    @Test
    fun `firstOrNull reads the first document the query selects`() = runTest {
        val empty = NoSqlite { +Users }
        assertEquals(null, empty.read { Users.firstOrNull<User>() })

        val db = database()
        db.read {
            assertEquals(alan, Users.firstOrNull<User> { where { "age" gt 40 } })
            assertEquals(null, Users.firstOrNull<User> { where { "age" gt 50 } })
            assertEquals(alan, Users.firstOrNull<User> { orderBy { "age".desc } })
            assertEquals(grace, Users.firstOrNull<User> { orderBy { "age".asc; "id".asc }; offset(2) })
            assertEquals(ada, Users.firstOrNull(User.serializer()) { orderBy { "id".asc } })
        }
        val limit = assertFailsWith<IllegalStateException> { db.read { Users.firstOrNull<User> { limit(2) } } }
        assertEquals("limit is already set", limit.message)
    }

    @Test
    fun `count counts matching documents`() = runTest {
        val db = database()

        db.read {
            assertEquals(4, Users.count())
            assertEquals(2, Users.count { "age" eq 36 })
            assertEquals(0, Users.count { "age" gt 50 })
        }
    }

    @Test
    fun `count of an empty collection is zero`() = runTest {
        val db = NoSqlite { +Users }

        assertEquals(0, db.read { Users.count() })
    }

    @Test
    fun `exists reports whether any document matches`() = runTest {
        val empty = NoSqlite { +Users }
        assertFalse(empty.read { Users.exists() })
        assertFalse(empty.read { Users.exists { "age" eq 36 } })

        val db = database()
        db.read {
            assertTrue(Users.exists())
            assertTrue(Users.exists { "age" eq 36 })
            assertFalse(Users.exists { "age" gt 50 })
        }

        val sql = Queries.exists(Users.name, where { "age" eq 36 }).sql
        assertTrue(sql.startsWith("SELECT EXISTS(SELECT 1 FROM"), sql)
        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "36")).joinToString { it.last()!! }
        assertTrue(Users.byAge.name in plan, plan)
    }
}

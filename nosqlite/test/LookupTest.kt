package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Covers reading and writing documents through their indexes and their id. */
internal class LookupTest {

    @Serializable
    data class Name(val last: String, val first: String)

    @Serializable
    data class User(
        val id: Uuid,
        val email: String,
        val name: Name,
        val age: Int,
        val active: Boolean = true,
        val nickname: String? = null,
    )

    object Users : Collection("users") {
        val byNickname = index("nickname", where = { "active" eq true })
        val byAge = index("age")
        val byActive = index("active")
        val byName = index("name.last", "name.first")
        val byNick = index("nickname")
        val byAgeNewest = index {
            "age".asc
            "id".desc
        }
    }

    @Serializable
    data class Note(val id: Uuid, val ownerId: Uuid, val text: String)

    object Notes : Collection("notes") {
        val byOwner = index("ownerId")
    }

    /** Partial nickname index alone, so EXPLAIN is not pulled to a competing `active` index. */
    object Nicknames : Collection("nicknames") {
        val byNickname = index("nickname", where = { "active" eq true })
    }

    private val ada = User(uuid("ada"), "ada@x.com", Name("Lovelace", "Ada"), 36, nickname = "countess")
    private val alan = User(uuid("alan"), "alan@x.com", Name("Turing", "Alan"), 41)
    private val grace = User(
        uuid("grace"),
        "grace@x.com",
        Name("Hopper", "Grace"),
        36,
        active = false,
        nickname = "amazing",
    )
    private val byron = User(uuid("byron"), "byron@x.com", Name("Lovelace", "Byron"), 36)

    private suspend fun database(): NoSqlite = NoSqlite { +Users }.also { db ->
        db.write { for (user in listOf(ada, alan, grace, byron)) Users.insert(user) }
    }

    @Test
    fun `get and exists find the document with an id`() = runTest {
        val db = database()

        db.read {
            assertEquals(ada, Users.byId(ada.id).get<User>())
            assertNull(Users.byId(uuid("nobody")).get<User>())
            assertTrue(Users.byId(ada.id).exists())
            assertFalse(Users.byId(uuid("nobody")).exists())
        }

        val sql = Queries.exists(Users.name, Users.byId(ada.id).condition).sql
        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "'${ada.id}'")).joinToString { it.last()!! }
        assertTrue(Queries.idIndexName(Users.name) in plan, plan)
    }

    @Test
    fun `a partial index finds only the documents it indexes`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada), Users.byNickname("countess").list<User>())
            assertEquals(emptyList(), Users.byNickname("amazing").list<User>())
            assertTrue(Users.byNickname("countess").exists())
            assertFalse(Users.byNickname("amazing").exists())
        }
    }

    @Test
    fun `writes by id tell whether there was a document`() = runTest {
        val db = database()

        db.write {
            assertTrue(Users.byId(ada.id).update(ada.copy(age = 37)))
            assertFalse(Users.byId(uuid("nobody")).update(ada))
            assertTrue(Users.byId(alan.id).update(alan.copy(age = 42), merge = false))
            assertFalse(Users.byId(uuid("nobody")).update(ada, merge = false))
            assertTrue(Users.byId(grace.id).delete())
            assertFalse(Users.byId(grace.id).delete())
        }

        assertEquals(listOf(ada.copy(age = 37), alan.copy(age = 42), byron), db.read { Users.list<User>() })
    }

    @Test
    fun `list count and exists read every document found`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada, grace, byron), Users.byAge(36).list<User>())
            assertEquals(3, Users.byAge(36).count())
            assertTrue(Users.byAge(36).exists())
            assertEquals(listOf(grace), Users.byActive(false).list<User>())
            assertEquals(emptyList(), Users.byAge(99).list<User>())
            assertEquals(0, Users.byAge(99).count())
            assertFalse(Users.byAge(99).exists())
        }
    }

    @Test
    fun `count and exists of a lookup take a condition`() = runTest {
        val db = database()

        db.read {
            assertEquals(2, Users.byAge(36).count { "active" eq true })
            assertEquals(1, Users.byAge(36).count { "name.last" eq "Hopper" })
            assertEquals(0, Users.byNickname("amazing").count { "age" eq 36 })
            assertTrue(Users.byAge(36).exists { "active" eq true })
            assertFalse(Users.byAge(36).exists { "name.last" eq "Turing" })
            assertFalse(Users.byNickname("amazing").exists { "age" eq 36 })
        }
    }

    @Test
    fun `useSequence of a lookup streams the documents found`() = runTest {
        val db = database()
        val seen = mutableListOf<User>()

        db.read {
            Users.byAge(36).useSequence<User>({ orderBy { "name.first".asc } }) { seen += it }
        }

        assertEquals(listOf(ada, byron, grace), seen)
    }

    @Test
    fun `list of a lookup takes the query builder`() = runTest {
        val db = database()

        db.read {
            assertEquals(
                listOf(grace, ada),
                Users.byAge(36).list<User> { orderBy { "name.last".asc; "id".asc }; limit(2) },
            )
            assertEquals(listOf(byron), Users.byAge(36).list<User> { where { "name.first" eq "Byron" } })
            assertEquals(listOf(byron, grace), Users.byAge(36).list<User> { orderBy { "id".asc }; offset(1) })
        }
    }

    @Test
    fun `firstOrNull of a lookup reads the first document found`() = runTest {
        val db = database()

        db.read {
            assertEquals(ada, Users.byId().firstOrNull<User>())
            assertEquals(grace, Users.byId(reversed = true).firstOrNull<User>())
            assertEquals(byron, Users.byAge(36).firstOrNull<User> { where { "name.first" eq "Byron" } })
            assertEquals(null, Users.byAge(99).firstOrNull<User>())
            assertEquals(grace, Users.byAge(36).firstOrNull(User.serializer()) { orderBy { "id".desc } })
        }
    }

    @Test
    fun `leading values of a composite index find its prefix in index order`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada, byron), Users.byName("Lovelace").list<User>())
            assertEquals(listOf(byron, ada), Users.byName("Lovelace", reversed = true).list<User>())
            assertEquals(listOf(ada), Users.byName("Lovelace", "Ada").list<User>())
            assertEquals(listOf(grace, byron, ada), Users.byAgeNewest(36).list<User>())
            assertEquals(listOf(ada, byron, grace), Users.byAgeNewest(36, reversed = true).list<User>())
        }

        for (lookup in listOf(
            Users.byName("Lovelace"),
            Users.byName("Lovelace", reversed = true),
            Users.byAgeNewest(36),
            Users.byAgeNewest(36, reversed = true),
        )) {
            val select = Queries.selectSql(Users.name, lookup.withCondition(query { }))
            val params = select.params.iterator()
            val sql = Regex("\\?").replace(select.sql) { params.next().literal }
            val plan = db.querySql("EXPLAIN QUERY PLAN $sql").joinToString { it.last()!! }
            assertTrue("USING INDEX" in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }
    }

    @Test
    fun `calling an index with no values reads every indexed document in index order`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(grace, ada, byron, alan), Users.byName().list<User>())
            assertEquals(listOf(alan, byron, ada, grace), Users.byName(reversed = true).list<User>())
            assertEquals(listOf(grace, byron, ada, alan), Users.byAgeNewest().list<User>())
            assertEquals(listOf(alan, ada, byron, grace), Users.byAgeNewest(reversed = true).list<User>())
            assertEquals(listOf(ada, alan, byron, grace), Users.byId().list<User>())
            assertEquals(listOf(grace, byron, alan, ada), Users.byId(reversed = true).list<User>())
            // Partial index: active only. Null nicknames sort before "countess". Equal nulls keep rowid order
            // here because a competing byActive index forces a temp B-tree for ORDER BY (see Nicknames test).
            assertEquals(listOf(alan, byron, ada), Users.byNickname().list<User>())
            assertEquals(listOf(ada, alan, byron), Users.byNickname(reversed = true).list<User>())
            assertEquals(3, Users.byNickname().count())
            assertTrue(Users.byNickname().exists())
            assertEquals(4, Users.byId().count())
            assertTrue(Users.byId().exists())
            assertEquals(
                listOf(byron, grace),
                Users.byId().list<User> { where { "id" gt alan.id } },
            )
        }

        for (lookup in listOf(
            Users.byName(),
            Users.byName(reversed = true),
            Users.byAgeNewest(),
            Users.byAgeNewest(reversed = true),
            Users.byId(),
            Users.byId(reversed = true),
        )) {
            val select = Queries.selectSql(Users.name, lookup.withCondition(query { }))
            val params = select.params.iterator()
            val sql = Regex("\\?").replace(select.sql) { params.next().literal }
            val plan = db.querySql("EXPLAIN QUERY PLAN $sql").joinToString { it.last()!! }
            assertTrue("USING INDEX" in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }

        db.write {
            assertEquals(3, Users.byNickname().delete())
            assertEquals(1, Users.byId().delete())
        }
        assertEquals(0, db.read { Users.count() })
    }

    @Test
    fun `an empty partial-index lookup uses the index without a temp b-tree`() = runTest {
        val db = NoSqlite { +Nicknames }
        db.write {
            for (user in listOf(ada, alan, grace, byron)) Nicknames.insert(user)
        }

        db.read {
            assertEquals(listOf(alan, byron, ada), Nicknames.byNickname().list<User>())
            // Index-backed reverse walk flips equal-key (null nickname) ties; see Users.byNickname when a
            // competing index forces a temp B-tree and keeps rowid order instead.
            assertEquals(listOf(ada, byron, alan), Nicknames.byNickname(reversed = true).list<User>())
        }

        for (lookup in listOf(Nicknames.byNickname(), Nicknames.byNickname(reversed = true))) {
            val select = Queries.selectSql(Nicknames.name, lookup.withCondition(query { }))
            val params = select.params.iterator()
            val sql = Regex("\\?").replace(select.sql) { params.next().literal }
            val plan = db.querySql("EXPLAIN QUERY PLAN $sql").joinToString { it.last()!! }
            assertTrue(Nicknames.byNickname.name in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }
    }

    @Test
    fun `an index lookup accepts Uuid values`() = runTest {
        val db = NoSqlite { +Notes }
        val first = Note(uuid("note"), ada.id, "hi")
        val second = Note(uuid("note-2"), alan.id, "bye")
        db.write {
            Notes.insert(first)
            Notes.insert(second)
        }

        db.read {
            assertEquals(listOf(first), Notes.byOwner(ada.id).list<Note>())
            assertTrue(Notes.byOwner(ada.id).exists())
            assertFalse(Notes.byOwner(uuid("nobody")).exists())
        }
    }

    @Test
    fun `a null value finds null and missing fields`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(alan, byron), Users.byNick(null).list<User>())
            assertEquals(2, Users.byNick(null).count())
        }
    }

    @Test
    fun `writes of a lookup count what they touched`() = runTest {
        val db = database()

        db.write {
            assertEquals(1, Users.byActive(false).update(grace.copy(age = 50)))
            assertEquals(1, Users.byActive(false).update(grace.copy(age = 51), merge = false))
            assertEquals(0, Users.byAge(99).delete())
            assertEquals(1, Users.byAge(41).delete())
        }

        assertEquals(listOf(ada, grace.copy(age = 51), byron), db.read { Users.list<User>() })
    }

    @Test
    fun `a lookup reads through its index`() = runTest {
        val db = database()
        val lookup = Users.byName("Lovelace")
        val sql = Queries.selectSql(Users.name, Query(lookup.condition, emptyList(), limit = 1, offset = 0)).sql

        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "'x'")).joinToString { it.last()!! }

        assertTrue(Users.byName.name in plan, plan)
    }

    @Test
    fun `upsert inserts a new document and updates an existing one in place`() = runTest {
        val db = database()
        val carol = User(uuid("carol"), "carol@x.com", Name("Shaw", "Carol"), 28)

        db.write {
            Users.upsert(carol)
            Users.upsert(ada.copy(age = 37))
        }

        assertEquals(listOf(ada.copy(age = 37), alan, grace, byron, carol), db.read { Users.list<User>() })
        assertEquals(listOf(listOf("1")), db.querySql("SELECT rowid FROM nsq_users WHERE data ->> '$.id' = '${ada.id}'"))

        // androidx.sqlite binds by ordinal; named ?1 would leave the jsonb(?) slot unbound.
        val merge = Queries.upsert(Users.name, merge = true).sql
        val replace = Queries.upsert(Users.name, merge = false).sql
        assertTrue("jsonb(?)" in merge, merge)
        assertTrue("jsonb(?)" in replace, replace)
        assertFalse("?1" in merge, merge)
        assertFalse("?1" in replace, replace)
    }

    @Test
    fun `a lookup takes at most one value per field and plain values only`() {
        val many = assertFailsWith<IllegalArgumentException> { Users.byName("Lovelace", "Ada", "King") }
        val type = assertFailsWith<IllegalArgumentException> { Users.byAge('a') }
        val float = assertFailsWith<IllegalArgumentException> { Users.byAge(0.1f) }

        assertEquals("index users(name.last, name.first) takes at most 2 values, not 3", many.message)
        assertEquals("Unsupported value: Char", type.message)
        assertEquals(FLOAT_IS_NOT_AN_SQL_REAL, float.message)
    }

    @Test
    fun `a lookup rejects NaN and infinite numbers`() {
        assertFailsWith<IllegalArgumentException> { Users.byAge(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Users.byAge(Double.NEGATIVE_INFINITY) }
    }

    @Test
    fun `a lookup reads as its index and values`() {
        assertEquals(
            "index users(name.last, name.first) = ['Lovelace', NULL]",
            Users.byName("Lovelace", null).toString(),
        )
        assertEquals("index users(name.last, name.first)", Users.byName().toString())
        assertEquals("index users(name.last, name.first) reversed", Users.byName(reversed = true).toString())
        assertEquals("users id ${ada.id}", Users.byId(ada.id).toString())
    }
}

package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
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

        fun byAge(age: Int) = byAge { "age" eq age }

        fun olderThan(age: Int) = byAge { "age" gt age }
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

        val sql = Queries.exists(Users.name, emptySet(), Users.byId(ada.id).condition).sql
        val plan = db.querySql("EXPLAIN QUERY PLAN $sql".replace("?", "'${ada.id}'")).joinToString { it.last()!! }
        assertTrue(Queries.idIndexName(Users.name) in plan, plan)
    }

    @Test
    fun `a partial index finds only the documents it indexes`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada), Users.byNickname { "nickname" eq "countess" }.list<User>())
            assertEquals(emptyList(), Users.byNickname { "nickname" eq "amazing" }.list<User>())
            assertTrue(Users.byNickname { "nickname" eq "countess" }.exists())
            assertFalse(Users.byNickname { "nickname" eq "amazing" }.exists())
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
            assertEquals(listOf(ada, grace, byron), Users.byAge { "age" eq 36 }.list<User>())
            assertEquals(3, Users.byAge { "age" eq 36 }.count())
            assertTrue(Users.byAge { "age" eq 36 }.exists())
            assertEquals(listOf(grace), Users.byActive { "active" eq false }.list<User>())
            assertEquals(emptyList(), Users.byAge { "age" eq 99 }.list<User>())
            assertEquals(0, Users.byAge { "age" eq 99 }.count())
            assertFalse(Users.byAge { "age" eq 99 }.exists())
        }
    }

    @Test
    fun `count and exists of a lookup take a condition`() = runTest {
        val db = database()

        db.read {
            assertEquals(2, Users.byAge { "age" eq 36 }.count { "active" eq true })
            assertEquals(1, Users.byAge { "age" eq 36 }.count { "name.last" eq "Hopper" })
            assertEquals(0, Users.byNickname { "nickname" eq "amazing" }.count { "age" eq 36 })
            assertTrue(Users.byAge { "age" eq 36 }.exists { "active" eq true })
            assertFalse(Users.byAge { "age" eq 36 }.exists { "name.last" eq "Turing" })
            assertFalse(Users.byNickname { "nickname" eq "amazing" }.exists { "age" eq 36 })
        }
    }

    @Test
    fun `useSequence of a lookup streams the documents found`() = runTest {
        val db = database()
        val seen = mutableListOf<User>()

        db.read {
            Users.byAge { "age" eq 36 }.useSequence<User>({ orderBy { "name.first".asc } }) { seen += it }
        }

        assertEquals(listOf(ada, byron, grace), seen)
    }

    @Test
    fun `list of a lookup takes the query builder`() = runTest {
        val db = database()

        db.read {
            assertEquals(
                listOf(grace, ada),
                Users.byAge { "age" eq 36 }.list<User> { orderBy { "name.last".asc; "id".asc }; limit(2) },
            )
            assertEquals(listOf(byron), Users.byAge { "age" eq 36 }.list<User> { where { "name.first" eq "Byron" } })
            assertEquals(
                listOf(byron, grace),
                Users.byAge { "age" eq 36 }.list<User> { orderBy { "id".asc }; offset(1) },
            )
        }
    }

    @Test
    fun `firstOrNull of a lookup reads the first document found`() = runTest {
        val db = database()

        db.read {
            assertEquals(ada, Users.byId().firstOrNull<User>())
            assertEquals(grace, Users.byId(reversed = true).firstOrNull<User>())
            assertEquals(byron, Users.byAge { "age" eq 36 }.firstOrNull<User> { where { "name.first" eq "Byron" } })
            assertEquals(null, Users.byAge { "age" eq 99 }.firstOrNull<User>())
            assertEquals(grace, Users.byAge { "age" eq 36 }.firstOrNull(User.serializer()) { orderBy { "id".desc } })
        }
    }

    @Test
    fun `eq on the leading keys of a composite index finds its prefix in index order`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada, byron), Users.byName { "name.last" eq "Lovelace" }.list<User>())
            assertEquals(listOf(byron, ada), Users.byName(reversed = true) { "name.last" eq "Lovelace" }.list<User>())
            assertEquals(listOf(ada), Users.byName { "name.last" eq "Lovelace"; "name.first" eq "Ada" }.list<User>())
            assertEquals(listOf(grace, byron, ada), Users.byAgeNewest { "age" eq 36 }.list<User>())
            assertEquals(listOf(ada, byron, grace), Users.byAgeNewest(reversed = true) { "age" eq 36 }.list<User>())
        }

        for (lookup in listOf(
            Users.byName { "name.last" eq "Lovelace" },
            Users.byName(reversed = true) { "name.last" eq "Lovelace" },
            Users.byAgeNewest { "age" eq 36 },
            Users.byAgeNewest(reversed = true) { "age" eq 36 },
        )) {
            val plan = db.read { lookup.explain() }
            assertTrue("USING INDEX" in plan.toString(), "$plan")
            assertFalse(plan.sorts, "$plan")
        }
    }

    @Test
    fun `an empty block reads and writes every indexed document in index order`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(grace, ada, byron, alan), Users.byName { }.list<User>())
            assertEquals(listOf(alan, byron, ada, grace), Users.byName(reversed = true) { }.list<User>())
            assertEquals(listOf(grace, byron, ada, alan), Users.byAgeNewest { }.list<User>())
            assertEquals(listOf(alan, ada, byron, grace), Users.byAgeNewest(reversed = true) { }.list<User>())
            assertEquals(listOf(ada, alan, byron, grace), Users.byId().list<User>())
            assertEquals(listOf(grace, byron, alan, ada), Users.byId(reversed = true).list<User>())
            // Partial index: active only. Null nicknames sort before "countess". Equal nulls keep rowid order
            // here because a competing byActive index forces a temp B-tree for ORDER BY (see Nicknames test).
            assertEquals(listOf(alan, byron, ada), Users.byNickname { }.list<User>())
            assertEquals(listOf(ada, alan, byron), Users.byNickname(reversed = true) { }.list<User>())
            assertEquals(3, Users.byNickname { }.count())
            assertTrue(Users.byNickname { }.exists())
            assertEquals(4, Users.byId().count())
            assertTrue(Users.byId().exists())
            assertEquals(
                listOf(byron, grace),
                Users.byId().list<User> { where { "id" gt alan.id } },
            )
        }

        for (lookup in listOf(
            Users.byName { },
            Users.byName(reversed = true) { },
            Users.byAgeNewest { },
            Users.byAgeNewest(reversed = true) { },
            Users.byId(),
            Users.byId(reversed = true),
        )) {
            val plan = db.read { lookup.explain() }
            assertTrue("USING INDEX" in plan.toString(), "$plan")
            assertFalse(plan.sorts, "$plan")
        }

        db.write {
            assertEquals(3, Users.byNickname { }.delete())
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
            assertEquals(listOf(alan, byron, ada), Nicknames.byNickname { }.list<User>())
            // Index-backed reverse walk flips equal-key (null nickname) ties; see Users.byNickname when a
            // competing index forces a temp B-tree and keeps rowid order instead.
            assertEquals(listOf(ada, byron, alan), Nicknames.byNickname(reversed = true) { }.list<User>())
        }

        for (lookup in listOf(Nicknames.byNickname { }, Nicknames.byNickname(reversed = true) { })) {
            val plan = db.read { lookup.explain() }
            assertTrue(Nicknames.byNickname.name in plan.toString(), "$plan")
            assertFalse(plan.sorts, "$plan")
        }
    }

    @Test
    fun `an index lookup compares Uuid values`() = runTest {
        val db = NoSqlite { +Notes }
        val first = Note(uuid("note"), ada.id, "hi")
        val second = Note(uuid("note-2"), alan.id, "bye")
        db.write {
            Notes.insert(first)
            Notes.insert(second)
        }

        db.read {
            assertEquals(listOf(first), Notes.byOwner { "ownerId" eq ada.id }.list<Note>())
            assertTrue(Notes.byOwner { "ownerId" eq ada.id }.exists())
            assertFalse(Notes.byOwner { "ownerId" eq uuid("nobody") }.exists())
        }
    }

    @Test
    fun `eq null in a lookup finds null and missing fields`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(alan, byron), Users.byNick { "nickname" eq null }.list<User>())
            assertEquals(2, Users.byNick { "nickname" eq null }.count())
        }
    }

    @Test
    fun `writes of a lookup count what they touched`() = runTest {
        val db = database()

        db.write {
            assertEquals(1, Users.byActive { "active" eq false }.update(grace.copy(age = 50)))
            assertEquals(1, Users.byActive { "active" eq false }.update(grace.copy(age = 51), merge = false))
            assertEquals(0, Users.byAge { "age" eq 99 }.delete())
            assertEquals(1, Users.byAge { "age" eq 41 }.delete())
        }

        assertEquals(listOf(ada, grace.copy(age = 51), byron), db.read { Users.list<User>() })
    }

    @Test
    fun `a lookup reads through its index`() = runTest {
        val db = database()
        val plan = db.read { Users.byName { "name.last" eq "Lovelace" }.explain { limit(1) } }

        assertTrue(Users.byName.name in plan.toString(), "$plan")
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
    fun `a function next to an index names how the index is used`() = runTest {
        val db = database()

        db.read {
            assertEquals(listOf(ada, grace, byron), Users.byAge(36).list<User>())
            assertEquals(listOf(alan), Users.olderThan(36).list<User>())
            assertEquals(1, Users.olderThan(36).count())
            assertEquals(listOf(grace), Users.byAge(36).list<User> { where { "active" eq false } })
        }

        for (lookup in listOf(Users.byAge(36), Users.olderThan(36))) {
            val plan = db.read { lookup.explain() }
            assertFalse(plan.scansTable, "$plan")
            assertFalse(plan.sorts, "$plan")
        }
    }

    @Test
    fun `a range in a lookup reads its slice of the index in index order`() = runTest {
        val db = database()

        db.read {
            assertEquals(
                listOf(ada, byron, alan),
                Users.byName { "name.last" gte "I"; "name.last" lt "U" }.list<User>(),
            )
            assertEquals(listOf(alan, byron, ada), Users.byName(reversed = true) { "name.last" gt "I" }.list<User>())
            assertEquals(listOf(byron), Users.byName { "name.last" eq "Lovelace"; "name.first" gt "Ada" }.list<User>())
            assertEquals(listOf(ada), Users.byName { "name.first" eq "Ada" }.list<User>())
        }
    }

    @Test
    fun `a lookup in index order never sorts`() = runTest {
        val db = database()
        val plans = db.read {
            listOf(
                Users.byName { "name.last" gt "I" }.explain(),
                Users.byName(reversed = true) { "name.last" gt "I" }.explain(),
                Users.byName { "name.last" gte "I"; "name.last" lt "U" }.explain(),
                Users.byName { "name.last" eq "Lovelace"; "name.first" gt "Ada" }.explain(),
                Users.byName { "name.last" eq "Lovelace"; "name.first" eq "Ada" }.explain(),
                Users.byName { ("name.last" eq "Lovelace") or ("name.last" eq "Turing") }.explain(),
                Users.byNick { "nickname" eq null }.explain(),
                // A condition of the read fixes a key as one of the lookup does.
                Users.byName { }.explain { where { "name.last" eq "Lovelace" } },
                Users.byName { }.explain { where { "name.last" eq "Lovelace" }; limit(1) },
            )
        }

        for (plan in plans) {
            assertFalse(plan.scansTable, "$plan")
            assertFalse(plan.sorts, "$plan")
        }
    }

    @Test
    fun `a lookup reads as its index and condition`() {
        assertEquals(
            "index users(name.last, name.first): data ->> '$.name.last' = 'Lovelace'",
            Users.byName { "name.last" eq "Lovelace" }.toString(),
        )
        assertEquals("index users(name.last, name.first)", Users.byName { }.toString())
        assertEquals("index users(name.last, name.first) reversed", Users.byName(reversed = true) { }.toString())
        assertEquals("users id ${ada.id}", Users.byId(ada.id).toString())
    }
}

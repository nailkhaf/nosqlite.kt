package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Covers reading documents one at a time with sequence and stream. */
internal class StreamingTest {

    @Serializable
    data class User(val id: Uuid, val age: Int? = null, val score: Double? = null)

    object Users : Collection("users") {
        val byAge = index("age")
    }

    object Log : Collection("log")

    private val users = listOf(
        User(uuid("ann"), 30, 1.5),
        User(uuid("bob"), null, 2.5),
        User(uuid("cid"), 30, null),
        User(uuid("dan"), 20, 1.5),
        User(uuid("eve"), null, null),
        User(uuid("fay"), 40, 0.5),
        User(uuid("gus"), 20, 2.5),
    )

    private suspend fun database(): NoSqlite = NoSqlite {
        +Users
        +Log
    }.also { db -> db.write { for (user in users) Users.insert(user) } }

    private val orders = listOf<QueryScope.() -> Unit>(
        { },
        { orderBy { "age".asc } },
        { orderBy { "age".desc } },
        { orderBy { "score".asc; "age".desc } },
        { orderBy { "score".desc; "age".asc } },
        { orderBy { "id".desc } },
    )

    private val byId: QueryBlock = { orderBy { "id".asc } }

    @Test
    fun `sequence and stream read every document and return the result`() = runTest {
        val db = database()

        val sequenced = db.read { Users.sequence<User>().toSet() }
        val streamed = db.read { Users.stream<User>().toList() }

        assertEquals(users.toSet(), sequenced)
        assertEquals(users.size, streamed.size)
        assertEquals(users.toSet(), streamed.toSet())
    }

    @Test
    fun `sequence and stream follow the order and the condition and the page`() = runTest {
        val db = database()

        for ((i, order) in orders.withIndex()) {
            val query: QueryScope.() -> Unit = { order(); where { "age" neq null }; limit(4); offset(1) }
            val listed = db.read { Users.list<User>(query) }

            assertEquals(listed, db.read { Users.sequence<User>(query).toList() }, "sequence, order $i")
            assertEquals(listed, db.read { Users.stream<User>(query).toList() }, "stream, order $i")
        }
    }

    @Test
    fun `sequence and stream of a lookup read the documents found`() = runTest {
        val db = database()
        val thirty = users.filter { it.age == 30 }.sortedBy { it.id }

        db.read {
            assertEquals(thirty, Users.byAge(30).sequence<User>(byId).toList())
            assertEquals(thirty, Users.byAge(30).stream<User>(byId).toList())
        }
    }

    @Test
    fun `sequence takes sequence operators and stops early`() = runTest {
        val db = database()

        db.read {
            assertEquals(
                users.map { it.id }.sorted().chunked(3),
                Users.sequence<User>(byId).map { it.id }.chunked(3).toList(),
            )
            assertEquals(users.sortedBy { it.id }.take(2), Users.sequence<User>(byId).take(2).toList())
            assertEquals(100, Users.sequence<User> { where { "age" gte 30 } }.sumOf { it.age!! })
        }
    }

    @Test
    fun `stream takes flow operators that suspend and stops early`() = runTest {
        val db = database()

        val firstTwo = db.read {
            Users.stream<User>(byId).map { delay(1); it.id }.take(2).toList()
        }

        assertEquals(users.map { it.id }.sorted().take(2), firstTwo)
        // The statement of the stream that stopped early was closed, and the same query runs again.
        assertEquals(users.size, db.read { Users.stream<User>(byId).toList() }.size)
    }

    @Test
    fun `a for loop over a sequence can suspend and query and write between documents`() = runTest {
        val db = database()
        val counts = mutableListOf<Int>()

        db.write {
            for (user in Users.sequence<User>()) {
                delay(1)
                counts += Users.sequence<User>().count() + Users.list<User>().size
                if (user.age == 20) Log.insert(user)
            }
        }

        assertEquals(users.map { users.size * 2 }, counts)
        assertEquals(users.filter { it.age == 20 }, db.read { Log.list<User>() })
    }

    @Test
    fun `a stream's collector can query and write between documents`() = runTest {
        val db = database()
        val counts = mutableListOf<Int>()

        db.write {
            Users.stream<User>().collect { user ->
                counts += Users.stream<User>().toList().size + Users.list<User>().size
                if (user.age == 20) Log.insert(user)
            }
        }

        assertEquals(users.map { users.size * 2 }, counts)
        assertEquals(users.filter { it.age == 20 }, db.read { Log.list<User>() })
    }

    @Test
    fun `a sequence is walked once and a stream runs again on every collection`() = runTest {
        val db = database()

        assertFailsWith<IllegalStateException> {
            db.read { Users.sequence<User>().let { all -> all.count() + all.count() } }
        }
        assertEquals(users.size * 2, db.read { Users.stream<User>().let { all -> all.toList() + all.toList() } }.size)
    }

    @Test
    fun `sequences left half read don't hold up later queries or the commit or the next transaction`() = runTest {
        val db = database()

        val first = db.write {
            val halves = List(3) { Users.sequence<User>(byId).iterator().also { it.next() } }
            Log.insert(users.first())
            halves.map { it.next() }
        }

        assertEquals(List(3) { users.sortedBy { it.id }[1] }, first)
        assertEquals(listOf(users.first()), db.read { Log.list<User>() })
        assertEquals(users.sortedBy { it.id }, db.read { Users.sequence<User>(byId).toList() })
    }

    @Test
    fun `a sequence left half read doesn't keep its reader on an old snapshot`() = runTest {
        withTempFile(maxReaders = 1) { location ->
            val db = NoSqlite(location) { +Users }
            db.write { for (user in users) Users.insert(user) }

            db.read { Users.sequence<User>().first() }
            db.write { Users.delete { "age" eq 30 } }

            assertEquals(users.filter { it.age != 30 }.toSet(), db.read { Users.list<User>() }.toSet())
            db.close()
        }
    }

    @Test
    fun `a write that fails with a sequence half read rolls back`() = runTest {
        val db = database()

        assertFailsWith<IllegalStateException> {
            db.write {
                Users.sequence<User>().first()
                Log.insert(users.first())
                error("stop")
            }
        }

        assertEquals(emptyList(), db.read { Log.list<User>() })
        assertEquals(users.size, db.read { Users.sequence<User>().count() })
    }

    @Test
    fun `a sequence can't be read after its read ended`() = runTest {
        val db = database()

        val leaked = db.read { Users.sequence<User>().iterator().also { it.next() } }
        val unread = db.read { Users.sequence<User>() }

        for (read in listOf<() -> Any?>({ leaked.next() }, { unread.first() })) {
            val error = assertFailsWith<IllegalStateException> { read() }
            assertEquals("A sequence can only be read inside the read or write that made it", error.message)
        }
    }

    @Test
    fun `a sequence made in a nested write ends with it`() = runTest {
        val db = database()

        db.write {
            val outer = Users.sequence<User>(byId).iterator()
            val inner = db.write { outer.next(); Users.sequence<User>().iterator() }

            assertFailsWith<IllegalStateException> { inner.next() }
            assertEquals(users.sortedBy { it.id }[1], outer.next())
        }
    }

    @Test
    fun `a stream can't be collected outside the read that made it`() = runTest {
        val db = database()
        val message = "A stream can only be collected inside the read or write that made it"

        val leaked: Flow<User> = db.read { Users.stream<User>() }

        assertEquals(message, assertFailsWith<IllegalStateException> { leaked.toList() }.message)
        assertEquals(message, assertFailsWith<IllegalStateException> { db.read { leaked.toList() } }.message)
    }

    @Test
    fun `a stream made in a write is collected in a write nested in it`() = runTest {
        val db = database()

        val collected = db.write {
            val all = Users.stream<User>(byId)
            db.write { all.toList() }
        }

        assertEquals(users.sortedBy { it.id }, collected)
    }

    @Test
    fun `sequence and stream stop when the reader throws and the database keeps working`() = runTest {
        val db = database()
        var visited = 0

        assertFailsWith<IllegalStateException> {
            db.read { for (user in Users.sequence<User>()) if (++visited == 3) error("stop") }
        }
        assertFailsWith<IllegalStateException> {
            db.read { Users.stream<User>().collect { if (++visited == 6) error("stop") } }
        }

        assertEquals(6, visited)
        assertEquals(users, db.read { Users.list<User>() })
    }

    @Test
    fun `sequence and stream stop when cancelled`() = runTest {
        val db = database()
        var sequenced = 0
        var streamed = 0

        launch { db.read { for (user in Users.sequence<User>()) if (++sequenced == 2) cancel() } }.join()
        launch { db.read { Users.stream<User>().collect { if (++streamed == 2) cancel() } } }.join()

        assertEquals(2, sequenced)
        assertEquals(2, streamed)
        assertEquals(users, db.read { Users.list<User>() })
    }
}

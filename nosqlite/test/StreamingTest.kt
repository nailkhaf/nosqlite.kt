package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.chunked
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

/** Covers reading documents one at a time with stream. */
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
    fun `stream reads every document and returns the result`() = runTest {
        val db = database()

        val streamed = db.read { Users.stream<User>().toList() }

        assertEquals(users.size, streamed.size)
        assertEquals(users.toSet(), streamed.toSet())
    }

    @Test
    fun `stream follows the order and the condition and the page`() = runTest {
        val db = database()

        for ((i, order) in orders.withIndex()) {
            val query: QueryScope.() -> Unit = { order(); where { "age" neq null }; limit(4); offset(1) }

            val listed = db.read { Users.list<User>(query) }

            assertEquals(listed, db.read { Users.stream<User>(query).toList() }, "order $i")
        }
    }

    @Test
    fun `stream of a lookup reads the documents found`() = runTest {
        val db = database()

        val thirty = db.read { Users.byAge { "age" eq 30 }.stream<User>(byId).toList() }

        assertEquals(users.filter { it.age == 30 }.sortedBy { it.id }, thirty)
    }

    @Test
    fun `stream takes flow operators that suspend and stops early`() = runTest {
        val db = database()

        val batches = db.read { Users.stream<User>(byId).map { delay(1); it.id }.chunked(3).toList() }
        val firstTwo = db.read { Users.stream<User>(byId).map { it.id }.take(2).toList() }

        assertEquals(users.map { it.id }.sorted().chunked(3), batches)
        assertEquals(users.map { it.id }.sorted().take(2), firstTwo)
        // The statement of the stream that stopped early was closed, and the same query runs again.
        assertEquals(users.size, db.read { Users.stream<User>(byId).toList() }.size)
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
    fun `a stream runs its query again on every collection`() = runTest {
        val db = database()

        val twice = db.write {
            val all = Users.stream<User>()
            val before = all.toList()
            Users.delete { "age" eq 30 }
            before to all.toList()
        }

        assertEquals(users.toSet(), twice.first.toSet())
        assertEquals(users.filter { it.age != 30 }.toSet(), twice.second.toSet())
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
    fun `stream stops when its collector throws and the database keeps working`() = runTest {
        val db = database()
        var visited = 0

        assertFailsWith<IllegalStateException> {
            db.read { Users.stream<User>().collect { if (++visited == 3) error("stop") } }
        }

        assertEquals(3, visited)
        assertEquals(users, db.read { Users.list<User>() })
    }

    @Test
    fun `stream stops when cancelled`() = runTest {
        val db = database()
        var visited = 0

        launch { db.read { Users.stream<User>().collect { if (++visited == 2) cancel() } } }.join()

        assertEquals(2, visited)
        assertEquals(users, db.read { Users.list<User>() })
    }
}

package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Covers reading documents one at a time with useSequence. */
internal class StreamingTest {

    @Serializable
    data class User(val id: Uuid, val age: Int? = null, val score: Double? = null)

    object Users : Collection("users")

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

    @Test
    fun `useSequence visits every document`() = runTest {
        val db = database()
        val visited = mutableListOf<User>()

        db.read { Users.useSequence<User> { users -> users.forEach { visited += it } } }

        assertEquals(users.size, visited.size)
        assertEquals(users.toSet(), visited.toSet())
    }

    @Test
    fun `useSequence follows the order and the condition`() = runTest {
        val db = database()

        for ((i, order) in orders.withIndex()) {
            val query: QueryScope.() -> Unit = { order(); where { "age" neq null } }
            val visited = mutableListOf<User>()
            db.read { Users.useSequence<User>(query) { visited += it } }

            assertEquals(db.read { Users.list<User>(query) }, visited, "order $i")
        }
    }

    @Test
    fun `useSequence takes sequence operators like chunked and stops early with take`() = runTest {
        val db = database()
        var batches = listOf<List<Uuid>>()
        var firstTwo = listOf<User>()

        db.read {
            Users.useSequence<User>({ orderBy { "id".asc } }) { all -> batches = all.map { it.id }.chunked(3).toList() }
            Users.useSequence<User>({ orderBy { "id".asc } }) { all -> firstTwo = all.take(2).toList() }
        }

        assertEquals(users.map { it.id }.sorted().chunked(3), batches)
        assertEquals(users.sortedBy { it.id }.take(2), firstTwo)
    }

    @Test
    fun `useSequence's sequence can be walked once`() = runTest {
        val db = database()

        assertFailsWith<IllegalStateException> {
            db.read { Users.useSequence<User> { all -> all.count(); all.count() } }
        }
    }

    @Test
    fun `useSequence's sequence can't be read after the block`() = runTest {
        val db = database()
        var leaked: Iterator<User>? = null
        db.read { Users.useSequence<User> { all -> leaked = all.iterator() } }

        val error = assertFailsWith<IllegalStateException> { leaked!!.next() }
        assertEquals("The sequence can only be read inside useSequence's block", error.message)
    }

    @Test
    fun `useSequence's block can run other queries and the same one too`() = runTest {
        val db = database()
        val pairs = mutableListOf<Pair<Uuid, Int>>()

        db.read {
            Users.useSequence<User> { outers ->
                for (outer in outers) {
                    var inner = 0
                    Users.useSequence<User> { inner = it.count() }
                    pairs += outer.id to inner + Users.list<User>().size
                }
            }
        }

        assertEquals(users.map { it.id to users.size * 2 }, pairs)
    }

    @Test
    fun `useSequence inside a write can write to other collections`() = runTest {
        val db = database()

        db.write { Users.useSequence<User> { all -> for (user in all) if (user.age == 20) Log.insert(user) } }

        assertEquals(users.filter { it.age == 20 }, db.read { Log.list<User>() })
    }

    @Test
    fun `useSequence stops when its block throws and the database keeps working`() = runTest {
        val db = database()
        var visited = 0

        assertFailsWith<IllegalStateException> {
            db.read {
                Users.useSequence<User> { all ->
                    for (user in all) {
                        visited++
                        if (visited == 3) error("stop")
                    }
                }
            }
        }

        assertEquals(3, visited)
        assertEquals(users, db.read { Users.list<User>() })
    }

    @Test
    fun `useSequence stops when cancelled`() = runTest {
        val db = database()
        var visited = 0

        launch {
            db.read {
                Users.useSequence<User> { all ->
                    for (user in all) {
                        visited++
                        if (visited == 2) cancel()
                    }
                }
            }
        }.join()

        assertEquals(2, visited)
    }

    @Test
    fun `useSequence keeps to the limit and offset`() = runTest {
        val db = database()
        val visited = mutableListOf<User>()

        db.read { Users.useSequence<User>({ orderBy { "age".asc }; limit(2); offset(1) }) { visited += it } }

        assertEquals(db.read { Users.list<User> { orderBy { "age".asc }; limit(2); offset(1) } }, visited)
    }
}

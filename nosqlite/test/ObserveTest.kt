package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Covers observing queries and lookups, and the changes that drive them. */
internal class ObserveTest {

    @Serializable
    data class User(val id: Uuid, val age: Int)

    object Users : Collection("users") {
        val byAge = index("age")
    }

    object Notes : Collection("notes")

    private val ada = User(uuid("ada"), 36)
    private val alan = User(uuid("alan"), 41)
    private val cid = User(uuid("cid"), 36)
    private val note = buildJsonObject { put("id", uuid("note").toString()); put("text", "hi") }

    private fun TestScope.database() = NoSqlite(dispatcher = UnconfinedTestDispatcher(testScheduler)) {
        +Users
        +Notes
    }

    /** Collects [flow] in the background from now on. */
    private fun <T> TestScope.collect(flow: Flow<T>): List<T> {
        val values = mutableListOf<T>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.toList(values) }
        return values
    }

    @Test
    fun `observe emits the current result first`() = runTest {
        val db = database()
        db.write { Users.insert(ada) }

        assertEquals(listOf(ada), with(db) { Users.observe<User>().first() })
    }

    @Test
    fun `observe emits again after each committed write`() = runTest {
        val db = database()
        val users = collect(with(db) { Users.observe<User> { orderBy { "id".asc } } })

        db.write { Users.insert(ada) }
        db.write { Users.upsert(alan) }
        db.write { Users.update(alan.copy(age = 42)) { "id" eq alan.id.toString() } }
        db.write { Users.byId(ada.id).delete() }

        assertEquals(
            listOf(
                emptyList(),
                listOf(ada),
                listOf(ada, alan),
                listOf(ada, alan.copy(age = 42)),
                listOf(alan.copy(age = 42)),
            ),
            users,
        )
    }

    @Test
    fun `writes landing during a read are folded into one more read`() = runTest {
        val db = NoSqlite(dispatcher = UnconfinedTestDispatcher(testScheduler)) { +Users }
        val users = mutableListOf<List<User>>()
        backgroundScope.launch { with(db) { Users.observe<User>() }.toList(users) }
        runCurrent()

        db.write { Users.insert(ada) }
        db.write { Users.insert(alan) }
        db.write { Users.insert(User(uuid("bob"), 7)) }
        runCurrent()

        assertEquals(listOf(emptyList(), listOf(ada, alan, User(uuid("bob"), 7))), users)
    }

    @Test
    fun `observe skips results equal to the last one`() = runTest {
        val db = database()
        val adults = collect(with(db) { Users.observe<User> { where { "age" gte 18 } } })

        db.write { Users.insert(User(uuid("kid"), 10)) }
        db.write { Notes.insert(note) }
        db.write { Users.insert(ada) }

        assertEquals(listOf(emptyList(), listOf(ada)), adults)
    }

    @Test
    fun `observe one document by id`() = runTest {
        val db = database()
        val found = collect(with(db) { Users.byId(alan.id).observe<User>() })

        db.write { Users.insert(alan) }
        db.write { Users.byId(alan.id).update(alan.copy(age = 42)) }
        db.write { Users.byId(alan.id).delete() }

        assertEquals(listOf(null, alan, alan.copy(age = 42), null), found)
    }

    @Test
    fun `observe a lookup with its query`() = runTest {
        val db = database()
        val found = collect(with(db) { Users.byAge { "age" eq 36 }.observe<User> { orderBy { "id".desc } } })

        db.write {
            Users.insert(ada)
            Users.insert(cid)
            Users.insert(alan)
        }

        assertEquals(listOf(emptyList(), listOf(cid, ada)), found)
    }

    @Test
    fun `observe an empty lookup emits documents in index order`() = runTest {
        val db = database()
        val found = collect(with(db) { Users.byAge { }.observe<User>() })

        db.write {
            Users.insert(alan)
            Users.insert(ada)
            Users.insert(cid)
        }

        // byAge is age ASC; same-age ties keep index (rowid) order: ada then cid.
        assertEquals(listOf(emptyList(), listOf(ada, cid, alan)), found)
    }

    @Test
    fun `a block over two collections runs once per write that changes either`() = runTest {
        val db = database()
        var runs = 0
        val counts = collect(db.observe { runs++; Users.count() to Notes.count() })

        db.write {
            Users.insert(ada)
            Notes.insert(note)
        }
        db.write { Notes.byId(uuid("note")).delete() }

        assertEquals(listOf(0L to 0L, 1L to 1L, 1L to 0L), counts)
        assertEquals(3, runs)
    }

    @Test
    fun `a write to a collection the block did not read does not run it`() = runTest {
        val db = database()
        var runs = 0
        val users = collect(db.observe { runs++; Users.list<User>() })

        db.write { Notes.insert(note) }

        assertEquals(listOf(emptyList<User>()), users)
        assertEquals(1, runs)
    }

    @Test
    fun `writes landing during a block are folded into one more run`() = runTest {
        val db = database()
        var runs = 0
        val counts = mutableListOf<Pair<Long, Long>>()
        backgroundScope.launch { db.observe { runs++; Users.count() to Notes.count() }.toList(counts) }
        runCurrent()

        db.write { Users.insert(ada) }
        db.write { Notes.insert(note) }
        db.write { Users.insert(alan) }
        runCurrent()

        assertEquals(listOf(0L to 0L, 2L to 1L), counts)
        assertEquals(2, runs)
    }

    @Test
    fun `each run watches the collections it read`() = runTest {
        val db = database()
        var runs = 0
        // Notes are read only while there are no users.
        val found = collect(db.observe { runs++; if (Users.exists()) -1L else Notes.count() })

        db.write { Users.insert(ada) }
        db.write { Notes.insert(note) }
        assertEquals(2, runs)

        db.write { Users.byId(ada.id).delete() }

        assertEquals(listOf(0L, -1L, 1L), found)
        assertEquals(3, runs)
    }

    @Test
    fun `a stream in the block is watched`() = runTest {
        val db = database()
        val users = collect(db.observe { Users.stream<User>().toList() })

        db.write { Users.insert(ada) }

        assertEquals(listOf(emptyList(), listOf(ada)), users)
    }

    @Test
    fun `a savepoint hands the collections it read to the enclosing write`() = runTest {
        val db = database()

        val read = db.write {
            db.write { Notes.count() }
            collectionsRead()
        }

        assertEquals(setOf("notes"), read)
    }

    @Test
    fun `a committed write bumps each collection it changed once`() = runTest {
        val db = database()

        db.write {
            Users.insert(ada)
            db.write { Users.insert(alan) }
            Notes.insert(note)
        }

        assertEquals(mapOf("users" to 1L, "notes" to 1L), db.versions.value)
    }

    @Test
    fun `every kind of write bumps a version`() = runTest {
        val db = database()

        db.write { Notes.insert(note) }
        db.write { Notes.update(buildJsonObject { put("text", "bye") }) { "text" eq "hi" } }
        db.write { Notes.update(note, merge = false) { "text" eq "bye" } }
        db.write { Users.upsert(ada) }
        db.write { Notes.delete { "text" eq "hi" } }

        assertEquals(mapOf("notes" to 4L, "users" to 1L), db.versions.value)
    }

    @Test
    fun `a write cancelled right after its commit still bumps its version`() = runTest {
        var writing: Job? = null
        val db = NoSqlite(
            driver = SteppingDriver("COMMIT;") { writing?.cancel() },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ) { +Users }
        val users = collect(with(db) { Users.observe<User>() })

        writing = launch { db.write { Users.insert(ada) } }
        writing.join()

        assertTrue(writing.isCancelled)
        assertEquals(listOf(emptyList(), listOf(ada)), users)
    }

    @Test
    fun `a slow observer still sees a write followed by many to other collections`() = runTest {
        val db = database()
        val users = mutableListOf<List<User>>()
        backgroundScope.launch { with(db) { Users.observe<User>() }.toList(users) }
        runCurrent()

        db.write { Users.insert(ada) }
        repeat(100) { i ->
            db.write { Notes.insert(buildJsonObject { put("id", uuid("note-$i").toString()); put("text", "hi") }) }
        }
        runCurrent()

        assertEquals(listOf(emptyList(), listOf(ada)), users)
    }

    @Test
    fun `writes that change nothing or roll back bump nothing`() = runTest {
        val db = database()
        db.write { Users.insert(ada) }

        assertFails {
            db.write {
                Users.insert(alan)
                error("rollback")
            }
        }
        db.write { Users.delete { "age" gt 100 } }
        db.write { Users.update(User(uuid("x"), 1)) { "id" eq uuid("nobody").toString() } }
        db.write { Users.byId(uuid("nobody")).delete() }

        assertEquals(mapOf("users" to 1L), db.versions.value)
    }

    @Test
    fun `a rolled back savepoint takes its changes with it`() = runTest {
        val db = database()

        db.write {
            Notes.insert(note)
            assertFails {
                db.write {
                    Users.insert(ada)
                    error("rollback")
                }
            }
        }

        assertEquals(mapOf("notes" to 1L), db.versions.value)
    }

    @Test
    fun `observe of a closed database fails`() = runTest {
        val db = database()
        db.write { Users.insert(ada) }
        db.close()

        val error = assertFailsWith<IllegalStateException> { with(db) { Users.observe<User>().first() } }

        assertEquals("Database is closed", error.message)
    }

    @Test
    fun `observe of an undeclared collection is rejected`() = runTest {
        val db = NoSqlite(dispatcher = UnconfinedTestDispatcher(testScheduler)) { +Notes }

        val error =
            assertFailsWith<NoSqliteException.CollectionNotDeclared> { with(db) { Users.observe<User>().first() } }

        assertEquals("users", error.collection)
    }

    @Test
    fun `observeChanges emits nothing when collection starts`() = runTest {
        val db = database()
        db.write { Users.insert(ada) }

        val changes = collect(with(db) { Users.observeChanges() })

        assertEquals(emptyList(), changes)
    }

    @Test
    fun `observeChanges emits on insert, in-place update, upsert and delete`() = runTest {
        val db = database()
        val changes = collect(with(db) { Users.observeChanges() })

        db.write { Users.insert(ada) }
        db.write { Users.update(ada.copy(age = 37)) { "id" eq ada.id.toString() } }
        db.write { Users.upsert(alan) }
        db.write { Users.byId(ada.id).delete() }

        assertEquals(4, changes.size)
    }

    @Test
    fun `observeChanges over several collections emits once per write and ignores others`() = runTest {
        val db = database()
        val both = collect(db.observeChanges(Users, Notes))
        val usersOnly = collect(with(db) { Users.observeChanges() })

        db.write {
            Users.insert(ada)
            Notes.insert(note)
        }
        db.write { Notes.byId(uuid("note")).delete() }

        assertEquals(2, both.size)
        assertEquals(1, usersOnly.size)
    }

    @Test
    fun `observeChanges folds writes landing while the collector is busy`() = runTest {
        val db = database()
        val changes = mutableListOf<Unit>()
        backgroundScope.launch { with(db) { Users.observeChanges() }.toList(changes) }
        runCurrent()

        db.write { Users.insert(ada) }
        db.write { Users.insert(alan) }
        db.write { Users.insert(cid) }
        runCurrent()

        assertEquals(1, changes.size)
    }

    @Test
    fun `observeChanges with a slow collector still sees a write followed by many to other collections`() = runTest {
        val db = database()
        val changes = mutableListOf<Unit>()
        backgroundScope.launch { with(db) { Users.observeChanges() }.toList(changes) }
        runCurrent()

        db.write { Users.insert(ada) }
        repeat(100) { i ->
            db.write { Notes.insert(buildJsonObject { put("id", uuid("note-$i").toString()); put("text", "hi") }) }
        }
        runCurrent()

        assertEquals(1, changes.size)
    }

    @Test
    fun `observeChanges ignores writes that change nothing or roll back`() = runTest {
        val db = database()
        val changes = collect(with(db) { Users.observeChanges() })

        assertFails {
            db.write {
                Users.insert(alan)
                error("rollback")
            }
        }
        db.write {
            Notes.insert(note)
            assertFails {
                db.write {
                    Users.insert(ada)
                    error("rollback")
                }
            }
        }
        db.write { Users.delete { "age" gt 100 } }
        db.write { Users.update(User(uuid("x"), 1)) { "id" eq uuid("nobody").toString() } }
        db.write { Users.byId(uuid("nobody")).delete() }

        assertEquals(emptyList(), changes)
    }
}

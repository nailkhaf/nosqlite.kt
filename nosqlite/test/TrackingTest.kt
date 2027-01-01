package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Covers change tracking: triggers, the pending queue, and untracked writes. */
internal class TrackingTest {

    @Serializable
    data class Contact(val id: Uuid, val email: String, val name: String, val age: Int)

    object Contacts : Collection("contacts", tracked = true) {
        val byAge = index("age")
    }

    object Notes : Collection("notes")

    object Docs : Collection("docs", tracked = true)

    private val ada = contact("ada", 36)
    private val alan = contact("alan", 41)
    private val grace = contact("grace", 36)
    private val note = buildJsonObject { put("id", uuid("note").toString()); put("text", "hi") }
    private val anotherNote = buildJsonObject { put("id", uuid("note-2").toString()); put("text", "hi") }

    private fun contact(id: String, age: Int, name: String = id.replaceFirstChar { it.uppercase() }) =
        Contact(uuid(id), "$id@x.com", name, age)

    private fun database() = NoSqlite {
        +Contacts
        +Notes
    }

    private fun docsDatabase() = NoSqlite { +Docs }

    private fun Contact.json(): JsonObject =
        DecodeJson.parseToJsonElement(EncodeJson.encodeToString(this)) as JsonObject

    private fun recorded(
        documentId: Uuid,
        patch: JsonObject?,
        collection: String = Contacts.name,
    ) = PendingChange(Uuid.NIL, collection, documentId, patch, Instant.fromEpochMilliseconds(0))

    private fun inserted(contact: Contact) = recorded(contact.id, contact.json())

    private fun updated(documentId: Uuid, patch: JsonObject) = recorded(documentId, patch)

    private fun updated(documentId: Uuid, builder: JsonObjectBuilder.() -> Unit) =
        recorded(documentId, buildJsonObject(builder))

    private fun deleted(contact: Contact) = recorded(contact.id, null)

    private suspend fun changes(db: NoSqlite): List<PendingChange> = db.read { pendingChanges() }.withoutTime()

    /** Drops the clock and the random id so an assertion can name the change itself. */
    private fun List<PendingChange>.withoutTime() =
        map { it.copy(id = Uuid.NIL, timestamp = Instant.fromEpochMilliseconds(0)) }

    private data class Recorded(
        val documentId: Uuid,
        val patch: JsonObject?,
    )

    /** Each change, with distinct ids and no duplicate record. */
    private fun List<PendingChange>.bodies(): Set<Recorded> {
        assertEquals(size, map { it.id }.toSet().size)
        assertTrue(all { it.collection == Contacts.name })
        return map { Recorded(it.documentId, it.patch) }.toSet().also { assertEquals(size, it.size) }
    }

    private suspend fun NoSqlite.contacts(): List<Contact> = read { Contacts.list { orderBy { "id".asc } } }

    private suspend fun NoSqlite.tempTriggers(): List<String> = pool().writeSql {
        statement("SELECT name FROM sqlite_temp_schema WHERE type = 'trigger' ORDER BY name;") { statement ->
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }

    private suspend fun NoSqlite.tempTriggerSql(): List<String> = pool().writeSql {
        statement("SELECT sql FROM sqlite_temp_schema WHERE type = 'trigger' ORDER BY name;") { statement ->
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }

    @Test
    fun `insert records the new document`() = runTest {
        val db = database()

        db.write { Contacts.insert(ada) }

        assertEquals(listOf(inserted(ada)), changes(db))
    }

    @Test
    fun `insert of a list records each new document`() = runTest {
        val db = database()

        db.write { Contacts.insert(listOf(ada, alan)) }

        assertEquals(listOf(inserted(ada), inserted(alan)), changes(db))
    }

    @Test
    fun `upsert records an insert and a merge`() = runTest {
        val db = database()
        val older = ada.copy(age = 37)
        val renamed = older.copy(name = "Ada Lovelace")

        db.write { Contacts.upsert(ada) }
        db.write { Contacts.upsert(older) }
        db.write { Contacts.upsert(renamed) }

        assertEquals(
            listOf(
                inserted(ada),
                updated(ada.id) { put("age", 37) },
                updated(ada.id) { put("name", "Ada Lovelace") },
            ),
            changes(db),
        )
    }

    @Test
    fun `an id update replace and delete record a patch and null`() = runTest {
        val db = database()
        val renamed = ada.copy(name = "Ada Lovelace")
        val replaced = renamed.copy(age = 37)

        db.write { Contacts.insert(ada) }
        db.write { Contacts.byId(ada.id).update(renamed) }
        db.write { Contacts.byId(ada.id).update(replaced, merge = false) }
        assertEquals(true, db.write { Contacts.byId(ada.id).delete() })

        assertEquals(
            listOf(
                inserted(ada),
                updated(ada.id) { put("name", "Ada Lovelace") },
                updated(ada.id) { put("age", 37) },
                deleted(replaced),
            ),
            changes(db),
        )
        assertEquals(emptyList(), db.contacts())
    }

    @Test
    fun `a where update replace and delete record every match`() = runTest {
        val db = database()
        val replaced = ada.copy(age = 99, name = "Augusta")

        db.write {
            Contacts.insert(ada)
            Contacts.insert(grace)
        }
        assertEquals(2, db.write { Contacts.update(buildJsonObject { put("age", 99) }) { "age" eq 36 } })
        assertEquals(1, db.write { Contacts.update(replaced, merge = false) { "id" eq ada.id.toString() } })
        assertEquals(2, db.write { Contacts.delete { "age" gte 36 } })

        val age99 = buildJsonObject { put("age", 99) }
        val namedAugusta = buildJsonObject { put("name", "Augusta") }
        assertEquals(
            setOf(
                Recorded(ada.id, ada.json()),
                Recorded(grace.id, grace.json()),
                Recorded(ada.id, age99),
                Recorded(grace.id, age99),
                Recorded(ada.id, namedAugusta),
                Recorded(ada.id, null),
                Recorded(grace.id, null),
            ),
            db.read { pendingChanges() }.bodies(),
        )
    }

    @Test
    fun `a many lookup update replace and delete record every match`() = runTest {
        val db = database()
        val renamed = alan.copy(name = "Alan Turing")

        db.write {
            Contacts.insert(ada)
            Contacts.insert(alan)
            Contacts.insert(grace)
        }
        assertEquals(2, db.write { Contacts.byAge { "age" eq 36 }.update(buildJsonObject { put("age", 99) }) })
        assertEquals(1, db.write { Contacts.byAge { "age" eq 41 }.update(renamed, merge = false) })
        assertEquals(2, db.write { Contacts.byAge { "age" eq 99 }.delete() })

        val age99 = buildJsonObject { put("age", 99) }
        val namedTuring = buildJsonObject { put("name", "Alan Turing") }
        assertEquals(
            setOf(
                Recorded(ada.id, ada.json()),
                Recorded(alan.id, alan.json()),
                Recorded(grace.id, grace.json()),
                Recorded(ada.id, age99),
                Recorded(grace.id, age99),
                Recorded(alan.id, namedTuring),
                Recorded(ada.id, null),
                Recorded(grace.id, null),
            ),
            db.read { pendingChanges() }.bodies(),
        )
    }

    @Test
    fun `a write that matches nothing records nothing`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }

        db.write {
            assertEquals(0, Contacts.update(ada.copy(age = 1)) { "id" eq uuid("nobody").toString() })
            assertEquals(0, Contacts.update(ada, merge = false) { "id" eq uuid("nobody").toString() })
            assertEquals(0, Contacts.delete { "id" eq uuid("nobody").toString() })
            assertEquals(false, Contacts.byId(uuid("nobody")).delete())
            assertEquals(0, Contacts.byAge { "age" eq 1 }.delete())
        }

        assertEquals(listOf(inserted(ada)), changes(db))
    }

    @Test
    fun `a by-name change in a tracked write is recorded`() = runTest {
        val db = database()
        val older = ada.copy(age = 37)

        db.write { Contacts.insert(ada) }
        db.write {
            upsert("contacts", older.json())
            assertTrue(delete("contacts", ada.id))
        }

        assertEquals(
            listOf(
                inserted(ada),
                updated(ada.id) { put("age", 37) },
                deleted(older),
            ),
            changes(db),
        )
    }

    @Test
    fun `a by-name change in an untracked write records nothing`() = runTest {
        val db = database()

        db.write { Contacts.insert(ada) }
        db.write(untracked = true) {
            upsert("contacts", alan.json())
            delete("contacts", ada.id)
            upsert("fresh", note)
        }

        assertEquals(listOf(inserted(ada)), changes(db))
        assertEquals(listOf(alan), db.contacts())
        assertEquals(listOf(note), db.read { Fresh.list<JsonObject>() })
    }

    @Test
    fun `untracked writes record nothing`() = runTest {
        val db = database()
        val older = ada.copy(age = 37)

        db.write { Contacts.insert(ada) }
        db.write(untracked = true) { Contacts.insert(alan) }
        db.write { Contacts.byId(ada.id).update(older) }

        assertEquals(
            listOf(inserted(ada), updated(ada.id) { put("age", 37) }),
            changes(db),
        )
        assertEquals(listOf(older, alan), db.contacts())
    }

    @Test
    fun `an untracked write cannot nest`() = runTest {
        val db = database()

        val error = db.write {
            Contacts.insert(ada)
            assertFailsWith<IllegalStateException> { db.write(untracked = true) { Contacts.insert(alan) } }
        }

        assertEquals("Untracked write cannot nest inside another write", error.message)
        assertEquals(listOf(inserted(ada)), changes(db))
        assertEquals(listOf(ada), db.contacts())
    }

    @Test
    fun `a thrown untracked write leaves the flag unset`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }

        assertFails {
            db.write(untracked = true) {
                Contacts.insert(alan)
                error("rollback")
            }
        }

        assertEquals(listOf(listOf("0")), db.querySql("SELECT untracked FROM nsq__tracking_state"))
        db.write { Contacts.insert(grace) }
        assertEquals(
            listOf(inserted(ada), inserted(grace)),
            changes(db),
        )
        assertEquals(listOf(ada, grace), db.contacts())
    }

    @Test
    fun `timestamps fall in the write window and rows stay in recorded order`() = runTest {
        val db = database()
        // Changes record whole milliseconds, so the window starts at the current one.
        val before = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())

        db.write { Contacts.insert(ada) }
        db.write { Contacts.insert(alan) }
        db.write { Contacts.byId(ada.id).delete() }

        val after = Clock.System.now()
        val rows = db.read { pendingChanges() }
        assertEquals(3, rows.map { it.id }.toSet().size)
        assertEquals(
            listOf(inserted(ada), inserted(alan), deleted(ada)),
            rows.withoutTime(),
        )
        assertTrue(rows.all { it.timestamp in before..after })
    }

    @Test
    fun `removing pending changes leaves one written later`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }
        val early = db.read { pendingChanges() }
        db.write { Contacts.insert(alan) }

        db.write {
            removePendingChanges(emptyList())
            removePendingChanges(early)
        }

        assertEquals(listOf(inserted(alan)), changes(db))
        assertEquals(listOf(ada, alan), db.contacts())
    }

    @Test
    fun `a plain collection keeps its id trigger and records nothing`() = runTest {
        val db = NoSqlite { +Notes }

        db.write { Notes.insert(note) }

        assertEquals(emptyList(), db.read { pendingChanges() })
        assertEquals(
            listOf(listOf("nsq_notes_id_immutable")),
            db.querySql("SELECT name FROM sqlite_schema WHERE type = 'trigger'"),
        )
        assertEquals(emptyList(), db.querySql("SELECT name FROM sqlite_temp_schema WHERE type = 'trigger'"))
    }

    @Test
    fun `only tracked collections get triggers`() = runTest {
        val db = database()

        db.write {
            Notes.insert(note)
            Contacts.insert(ada)
        }

        assertEquals(
            listOf(
                "nsq_contacts_delete",
                "nsq_contacts_insert",
                "nsq_contacts_update",
            ),
            db.tempTriggers(),
        )
        assertEquals(
            listOf(listOf("nsq_contacts_id_immutable"), listOf("nsq_notes_id_immutable")),
            db.querySql("SELECT name FROM sqlite_schema WHERE type = 'trigger' ORDER BY name"),
        )
        val sql = db.tempTriggerSql().joinToString("\n")
        assertTrue("OLD.data" in sql && "NEW.data" in sql)
        val table = db.querySql("SELECT sql FROM sqlite_schema WHERE name = 'nsq__pending_changes'").single().single()
        assertTrue("id BLOB NOT NULL PRIMARY KEY DEFAULT (randomblob(16))" in table!!)
        assertTrue("document_id TEXT NOT NULL" in table)
        assertTrue("patch BLOB" in table)
        assertEquals(listOf(inserted(ada)), changes(db))
    }

    @Test
    fun `stored trigger names use an underscore suffix and no colon`() = runTest {
        val db = database()
        db.read { }

        val main = db.querySql("SELECT name FROM sqlite_master WHERE type = 'trigger' ORDER BY name")
            .map { it.single()!! }
        val temp = db.tempTriggers()

        assertEquals(listOf("nsq_contacts_id_immutable", "nsq_notes_id_immutable"), main)
        assertEquals(listOf("nsq_contacts_delete", "nsq_contacts_insert", "nsq_contacts_update"), temp)
        assertTrue((main + temp).all { ':' !in it })
    }

    @Test
    fun `a plain write in a tracked database adds no statements`() = runTest {
        val log = mutableListOf<String>()
        val db = NoSqlite(driver = SqlLog(log)) {
            +Contacts
            +Notes
        }
        db.write { Contacts.insert(ada) }
        log.clear()

        db.write { Notes.insert(note) }

        assertEquals(1, log.size, log.joinToString("\n"))
        assertTrue("nsq_notes" in log.single())
        assertTrue(log.none { "nsq__tracking_state" in it || "nsq__pending_changes" in it })

        log.clear()
        db.write(untracked = true) { Notes.insert(anotherNote) }
        assertEquals(listOf("""UPDATE "nsq__tracking_state" SET untracked = ?;"""), log)
    }

    @Test
    fun `a writer replaced after a failed rollback still records changes`() = runTest {
        withTempFile { location ->
            val driver = FailingDriver("ROLLBACK;", times = 2)
            val db = NoSqlite(location, driver) { +Contacts }
            db.write { Contacts.insert(ada) }

            assertFails {
                db.write {
                    Contacts.insert(alan)
                    error("rollback")
                }
            }
            db.write { Contacts.insert(grace) }

            assertTrue(driver.connections.first().closed)
            assertEquals(listOf(inserted(ada), inserted(grace)), changes(db))
            db.close()
        }
    }

    @Test
    fun `reopening recreates the temp triggers and keeps recorded changes`() = runTest {
        withTempFile { location ->
            val first = NoSqlite(location) { +Contacts }
            first.write { Contacts.insert(ada) }
            first.close()

            val second = NoSqlite(location) { +Contacts }
            second.write { Contacts.byId(ada.id).update(ada.copy(age = 37)) }

            assertEquals(
                listOf(
                    inserted(ada),
                    updated(ada.id) { put("age", 37) },
                ),
                changes(second),
            )
            assertEquals(
                listOf("nsq_contacts_delete", "nsq_contacts_insert", "nsq_contacts_update"),
                second.tempTriggers(),
            )
            second.close()
        }
    }

    @Test
    fun `removing tens of thousands of ids in one call deletes only those ids`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }
        val first = db.read { pendingChanges() }.single()
        db.write { Contacts.insert(alan) }
        val extra = (3..32_768).map {
            PendingChange(
                Uuid.random(),
                Contacts.name,
                Uuid.random(),
                null,
                Instant.fromEpochMilliseconds(0),
            )
        }

        db.write { removePendingChanges(listOf(first) + extra) }

        assertEquals(listOf(inserted(alan)), changes(db))
        assertEquals(listOf(ada, alan), db.contacts())
    }

    @Test
    fun `insert and delete record the document and a null patch`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }
        db.write { Contacts.byId(ada.id).delete() }

        val rows = changes(db)
        assertEquals(listOf(inserted(ada), deleted(ada)), rows)
        assertEquals(ada.id, rows[0].documentId)
        assertEquals(ada.json(), rows[0].patch)
        assertEquals(ada.id, rows[1].documentId)
        assertEquals(null, rows[1].patch)
    }

    @Test
    fun `a no-op update queues nothing`() = runTest {
        val db = database()
        db.write { Contacts.insert(ada) }

        db.write { Contacts.update(buildJsonObject { put("age", ada.age) }) { "id" eq ada.id.toString() } }
        db.write { Contacts.upsert(ada) }

        assertEquals(listOf(inserted(ada)), changes(db))
        assertEquals(listOf(ada), db.contacts())
    }

    @Test
    fun `every queued change has a unique uuid id`() = runTest {
        val db = database()
        val first = contact("p0", 1)
        db.write {
            repeat(32) { n -> Contacts.insert(contact("p$n", n)) }
            Contacts.byId(first.id).update(first.copy(age = 2))
            Contacts.byId(first.id).update(first.copy(age = 3))
            Contacts.byId(first.id).delete()
        }

        val rows = db.read { pendingChanges() }
        val sameDocument = rows.filter { it.documentId == first.id }
        assertEquals(4, sameDocument.size)
        assertTrue(rows.size > sameDocument.size)
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertEquals(
            listOf(listOf("blob", "16")),
            db.querySql("SELECT DISTINCT typeof(id), length(id) FROM nsq__pending_changes"),
        )
    }

    @Test
    fun `a pending change id stays the same until the row is removed`() = runTest {
        withTempFile { location ->
            val db = NoSqlite(location) { +Contacts }
            db.write { Contacts.insert(ada) }
            val written = db.read { pendingChanges() }.single()
            assertEquals(written.id, db.read { pendingChanges() }.single().id)
            db.write { Contacts.byId(ada.id).update(ada.copy(age = 37)) }
            val both = db.read { pendingChanges() }
            assertEquals(written.id, both.first().id)
            db.close()

            val reopened = NoSqlite(location) { +Contacts }
            val kept = reopened.read { pendingChanges() }
            assertEquals(written.id, kept.first().id)
            assertEquals(both.map { it.id }, kept.map { it.id })
            reopened.write { removePendingChanges(listOf(kept.first())) }
            assertEquals(listOf(kept.last().id), reopened.read { pendingChanges() }.map { it.id })
            reopened.write { removePendingChanges(reopened.read { pendingChanges() }) }
            assertEquals(emptyList(), reopened.read { pendingChanges() })
            reopened.close()
        }
    }

    private fun TestScope.observedDatabase() = NoSqlite(dispatcher = UnconfinedTestDispatcher(testScheduler)) {
        +Contacts
        +Notes
    }

    /** Collects [flow] in the background from now on, without the clock and the random ids. */
    private fun TestScope.collect(flow: Flow<List<PendingChange>>): List<List<PendingChange>> {
        val values = mutableListOf<List<PendingChange>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.toList(values) }
        return object : AbstractList<List<PendingChange>>() {
            override val size get() = values.size
            override fun get(index: Int) = values[index].withoutTime()
        }
    }

    @Test
    fun `pendingChanges takes a limit and an offset`() = runTest {
        val db = database()
        db.write {
            Contacts.insert(ada)
            Contacts.insert(alan)
            Contacts.insert(grace)
        }

        val page = db.read { pendingChanges(limit = 1, offset = 1) }.withoutTime()

        assertEquals(listOf(inserted(alan)), page)
        assertEquals(listOf(inserted(grace)), db.read { pendingChanges(offset = 2) }.withoutTime())
        assertFailsWith<IllegalArgumentException> { db.read { pendingChanges(limit = 0) } }
        assertFailsWith<IllegalArgumentException> { db.read { pendingChanges(offset = -1) } }
    }

    @Test
    fun `observePendingChanges emits after each tracked write and each removal`() = runTest {
        val db = observedDatabase()
        val queues = collect(with(db) { observePendingChanges() })

        db.write { Contacts.insert(ada) }
        db.write { Contacts.byId(ada.id).update(ada.copy(age = 37)) }
        db.write { Contacts.byId(ada.id).delete() }
        db.write { removePendingChanges(pendingChanges(limit = 2)) }

        val age37 = buildJsonObject { put("age", 37) }
        assertEquals(
            listOf(
                emptyList(),
                listOf(inserted(ada)),
                listOf(inserted(ada), updated(ada.id, age37)),
                listOf(inserted(ada), updated(ada.id, age37), deleted(ada.copy(age = 37))),
                listOf(deleted(ada.copy(age = 37))),
            ),
            queues,
        )
    }

    @Test
    fun `observePendingChanges skips writes that record nothing`() = runTest {
        val db = observedDatabase()
        val queues = collect(with(db) { observePendingChanges() })

        db.write { Notes.insert(note) }
        db.write(untracked = true) { Contacts.insert(ada) }
        runCatching { db.write { Contacts.insert(alan); error("rolled back") } }
        db.write { Contacts.insert(grace) }

        assertEquals(listOf(emptyList(), listOf(inserted(grace))), queues)
    }

    @Test
    fun `observePendingChanges pages the queue`() = runTest {
        val db = observedDatabase()
        val queues = collect(with(db) { observePendingChanges(limit = 1, offset = 1) })

        db.write { Contacts.insert(ada) }
        db.write { Contacts.insert(alan) }
        db.write { Contacts.insert(grace) }

        assertEquals(listOf(emptyList(), listOf(inserted(alan))), queues)
        assertFailsWith<IllegalArgumentException> { with(db) { observePendingChanges(limit = 0).first() } }
    }

    @Test
    fun `an update records only the changed nested fields`() = runTest {
        val db = docsDatabase()
        val id = uuid("nested")
        val initial = buildJsonObject {
            put("id", id.toString())
            put("keep", 1)
            putJsonObject("name") { put("first", "Ada"); put("last", "Byron"); put("middle", "King") }
            putJsonObject("meta") { put("x", 1) }
            putJsonObject("drop") { put("nested", true) }
            putJsonObject("emptyObj") {}
            putJsonObject("unchangedEmptyObj") {}
            put("emptyArr", buildJsonArray { add(JsonPrimitive(1)) })
            put("unchangedEmptyArr", buildJsonArray {})
            putJsonObject("a") {
                putJsonObject("b") {
                    put("c", 1)
                    put("d", 2)
                    put("keep", 3)
                }
            }
        }
        val changed = buildJsonObject {
            put("id", id.toString())
            put("keep", 1)
            putJsonObject("name") { put("first", "Ada"); put("last", "Lovelace"); put("title", "Countess") }
            putJsonObject("meta") {}
            putJsonObject("added") {}
            putJsonObject("emptyObj") { put("x", 1) }
            putJsonObject("unchangedEmptyObj") {}
            put("emptyArr", buildJsonArray {})
            put("unchangedEmptyArr", buildJsonArray {})
            putJsonObject("a") {
                putJsonObject("b") {
                    put("c", 9)
                    put("e", 4)
                    put("keep", 3)
                }
            }
        }

        db.write { Docs.insert(initial) }
        db.write { Docs.byId(id).update(changed, merge = false) }

        assertEquals(
            listOf(
                recorded(id, initial, Docs.name),
                recorded(
                    id,
                    buildJsonObject {
                        putJsonObject("name") {
                            put("last", "Lovelace")
                            put("title", "Countess")
                            put("middle", JsonNull)
                        }
                        putJsonObject("meta") { put("x", JsonNull) }
                        putJsonObject("added") {}
                        put("drop", JsonNull)
                        putJsonObject("emptyObj") { put("x", 1) }
                        put("emptyArr", buildJsonArray {})
                        putJsonObject("a") {
                            putJsonObject("b") {
                                put("c", 9)
                                put("e", 4)
                                put("d", JsonNull)
                            }
                        }
                    },
                    Docs.name,
                ),
            ),
            changes(db),
        )
    }

    @Test
    fun `merge and replace record null for removed fields`() = runTest {
        val db = docsDatabase()
        val id = uuid("remove")
        val initial = buildJsonObject {
            put("id", id.toString())
            put("a", 1)
            put("b", 2)
            put("c", 3)
        }
        val merged = buildJsonObject { put("b", JsonNull) }
        val replaced = buildJsonObject { put("id", id.toString()); put("a", 1) }

        db.write { Docs.insert(initial) }
        db.write { Docs.byId(id).update(merged, merge = true) }
        db.write { Docs.byId(id).update(replaced, merge = false) }

        assertEquals(
            listOf(
                recorded(id, initial, Docs.name),
                recorded(id, buildJsonObject { put("b", JsonNull) }, Docs.name),
                recorded(id, buildJsonObject { put("c", JsonNull) }, Docs.name),
            ),
            changes(db),
        )
    }

    @Test
    fun `arrays are replaced whole when changed and omitted when unchanged`() = runTest {
        val db = docsDatabase()
        val id = uuid("arrays")
        val same = buildJsonArray { add(JsonPrimitive("x")) }
        val initial = buildJsonObject {
            put("id", id.toString())
            put("same", same)
            put("tags", buildJsonArray {
                add(JsonPrimitive("a"))
                add(JsonPrimitive("b"))
            })
        }
        val updatedTags = buildJsonArray {
            add(JsonPrimitive("a"))
            add(JsonPrimitive("c"))
        }

        db.write { Docs.insert(initial) }
        db.write {
            Docs.byId(id).update(
                buildJsonObject {
                    put("id", id.toString())
                    put("same", same)
                    put("tags", updatedTags)
                },
                merge = false,
            )
        }

        assertEquals(
            listOf(
                recorded(id, initial, Docs.name),
                recorded(id, buildJsonObject { put("tags", updatedTags) }, Docs.name),
            ),
            changes(db),
        )
    }

    @Test
    fun `type changes JSON-like strings and large integers keep their JSON types`() = runTest {
        val db = docsDatabase()
        val id = uuid("types")
        val initial = buildJsonObject {
            put("id", id.toString())
            put("boolToInt", true)
            put("falseToZero", false)
            put("falseToTrue", false)
            put("oneToTrue", 1)
            put("zeroToFalse", 0)
            put("intToReal", 1)
            put("realToInt", 1.0)
            put("intToStr", 42)
            put("objToPrim", buildJsonObject { put("x", 1) })
            put("primToObj", 5)
            put("primToArr", 7)
            put("objToArr", buildJsonObject { put("k", 1) })
            put("arrToObj", buildJsonArray { add(JsonPrimitive(1)) })
            put("arrToPrim", buildJsonArray { add(JsonPrimitive(2)) })
            put("jsonStr", "[1,2]")
            put("boolStr", "true")
            put("nullStr", "null")
            put("bigLong", Long.MAX_VALUE)
        }
        val after = buildJsonObject {
            put("id", id.toString())
            put("boolToInt", 1)
            put("falseToZero", 0)
            put("falseToTrue", true)
            put("oneToTrue", true)
            put("zeroToFalse", false)
            put("intToReal", 1.0)
            put("realToInt", 1)
            put("intToStr", "42")
            put("objToPrim", 9)
            put("primToObj", buildJsonObject { put("y", true) })
            put("primToArr", buildJsonArray { add(JsonPrimitive(false)) })
            put("objToArr", buildJsonArray { add(JsonPrimitive(3)) })
            put("arrToObj", buildJsonObject { put("m", 4) })
            put("arrToPrim", "flat")
            put("jsonStr", "[1,3]")
            put("boolStr", "false")
            put("nullStr", "stillText")
            put("bigLong", Long.MAX_VALUE - 1)
        }

        db.write { Docs.insert(initial) }
        db.write { Docs.byId(id).update(after, merge = false) }

        assertEquals(
            listOf(
                recorded(id, initial, Docs.name),
                recorded(
                    id,
                    buildJsonObject {
                        put("boolToInt", 1)
                        put("falseToZero", 0)
                        put("falseToTrue", true)
                        put("oneToTrue", true)
                        put("zeroToFalse", false)
                        put("intToReal", 1.0)
                        put("realToInt", 1)
                        put("intToStr", "42")
                        put("objToPrim", 9)
                        putJsonObject("primToObj") { put("y", true) }
                        put("primToArr", buildJsonArray { add(JsonPrimitive(false)) })
                        put("objToArr", buildJsonArray { add(JsonPrimitive(3)) })
                        putJsonObject("arrToObj") { put("m", 4) }
                        put("arrToPrim", "flat")
                        put("jsonStr", "[1,3]")
                        put("boolStr", "false")
                        put("nullStr", "stillText")
                        put("bigLong", Long.MAX_VALUE - 1)
                    },
                    Docs.name,
                ),
            ),
            changes(db),
        )
    }

    @Test
    fun `writes strip null fields so updates record no spurious null changes`() = runTest {
        @Serializable
        data class Profile(val id: Uuid, val name: String, val age: Int, val nickname: String? = null)

        val db = docsDatabase()
        val rawId = uuid("strip-null")
        val raw = buildJsonObject {
            put("id", rawId.toString())
            put("keep", "yes")
            put("drop", JsonNull)
            putJsonObject("nested") {
                put("keep", 1)
                put("drop", JsonNull)
            }
        }
        val stripped = buildJsonObject {
            put("id", rawId.toString())
            put("keep", "yes")
            putJsonObject("nested") { put("keep", 1) }
        }

        db.write { Docs.insert(raw) }
        db.write {
            Docs.byId(rawId).update(
                buildJsonObject {
                    put("id", rawId.toString())
                    put("keep", "yes")
                    put("alsoNull", JsonNull)
                    putJsonObject("nested") { put("keep", 1); put("stillNull", JsonNull) }
                },
                merge = false,
            )
        }

        val profileId = uuid("profile-null")
        val profile = Profile(profileId, "Ada", age = 36, nickname = null)
        val withNickname = profile.copy(nickname = "countess")
        val freshId = uuid("upsert-null")
        val fresh = Profile(freshId, "Grace", age = 40, nickname = null)

        db.write { Docs.insert(profile) }
        db.write { Docs.byId(profileId).update(profile) }
        db.write { Docs.byId(profileId).update(profile.copy(age = 37)) }
        db.write { Docs.upsert(fresh) }
        db.write { Docs.upsert(withNickname.copy(age = 37)) }
        db.write { Docs.upsert(withNickname.copy(age = 37, nickname = null)) }

        assertEquals(
            listOf(
                recorded(rawId, stripped, Docs.name),
                recorded(
                    profileId,
                    buildJsonObject {
                        put("id", profileId.toString())
                        put("name", "Ada")
                        put("age", 36)
                    },
                    Docs.name,
                ),
                recorded(profileId, buildJsonObject { put("age", 37) }, Docs.name),
                recorded(
                    freshId,
                    buildJsonObject {
                        put("id", freshId.toString())
                        put("name", "Grace")
                        put("age", 40)
                    },
                    Docs.name,
                ),
                recorded(profileId, buildJsonObject { put("nickname", "countess") }, Docs.name),
                recorded(profileId, buildJsonObject { put("nickname", JsonNull) }, Docs.name),
            ),
            changes(db),
        )
    }

    @Test
    fun `keys with special characters work at top level and nested`() = runTest {
        val db = docsDatabase()
        val id = uuid("keys")
        val initial = buildJsonObject {
            put("id", id.toString())
            put("a.b", "old")
            put("a\"b", "old")
            put("a\\b", "old")
            put("a[0]", "old")
            put("a b", "old")
            put("line\nbreak", "old")
            put("tab\tkey", "old")
            put("café🎉", "old")
            put("keep\"k", "same")
            putJsonObject("n.1") {
                put("k\"2", 1)
                put("drop\\k", true)
            }
            putJsonObject("p\"q") { put("v", 1) }
            putJsonObject("r\\s") { put("v", 1) }
            putJsonObject("") { put("v", 1) }
            putJsonObject("0") { put("v", 1) }
        }
        val after = buildJsonObject {
            put("id", id.toString())
            put("a.b", "new")
            put("a\"b", "new")
            put("a\\b", "new")
            put("a[0]", "new")
            put("a b", "new")
            put("line\nbreak", "new")
            put("tab\tkey", "new")
            put("café🎉", "new")
            put("keep\"k", "same")
            putJsonObject("n.1") {
                put("k\"2", 2)
                put("add[3]", "yes")
            }
            putJsonObject("p\"q") { put("v", 2) }
            putJsonObject("r\\s") { put("v", 2) }
            putJsonObject("") { put("v", 2) }
            putJsonObject("0") { put("v", 2) }
        }

        db.write { Docs.insert(initial) }
        db.write { Docs.byId(id).update(after, merge = false) }

        assertEquals(
            listOf(
                recorded(id, initial, Docs.name),
                recorded(
                    id,
                    buildJsonObject {
                        put("a.b", "new")
                        put("a\"b", "new")
                        put("a\\b", "new")
                        put("a[0]", "new")
                        put("a b", "new")
                        put("line\nbreak", "new")
                        put("tab\tkey", "new")
                        put("café🎉", "new")
                        putJsonObject("n.1") {
                            put("k\"2", 2)
                            put("add[3]", "yes")
                            put("drop\\k", JsonNull)
                        }
                        putJsonObject("p\"q") { put("v", 2) }
                        putJsonObject("r\\s") { put("v", 2) }
                        putJsonObject("") { put("v", 2) }
                        putJsonObject("0") { put("v", 2) }
                    },
                    Docs.name,
                ),
            ),
            changes(db),
        )
    }

    @Test
    fun `a key-order-only rewrite records nothing`() = runTest {
        val db = docsDatabase()
        val id = uuid("order")
        val first = buildJsonObject {
            put("id", id.toString())
            put("a", 1)
            put("b", 2)
            putJsonObject("nested") { put("x", 10); put("y", 20) }
        }
        val reordered = buildJsonObject {
            putJsonObject("nested") { put("y", 20); put("x", 10) }
            put("b", 2)
            put("a", 1)
            put("id", id.toString())
        }

        db.write { Docs.insert(first) }
        db.write { Docs.byId(id).update(reordered, merge = false) }

        assertEquals(listOf(recorded(id, first, Docs.name)), changes(db))
    }

    @Test
    fun `a reordered nested object alongside a changed sibling emits no empty object`() = runTest {
        val db = docsDatabase()
        val id = uuid("order-sibling")
        val first = buildJsonObject {
            put("id", id.toString())
            putJsonObject("a") { put("x", 1); put("y", 2) }
            put("b", 1)
        }
        val changed = buildJsonObject {
            put("id", id.toString())
            putJsonObject("a") { put("y", 2); put("x", 1) }
            put("b", 2)
        }

        db.write { Docs.insert(first) }
        db.write { Docs.byId(id).update(changed, merge = false) }

        assertEquals(
            listOf(
                recorded(id, first, Docs.name),
                recorded(id, buildJsonObject { put("b", 2) }, Docs.name),
            ),
            changes(db),
        )
    }

    @Test
    fun `a bulk update skips rows that do not change`() = runTest {
        val db = database()
        db.write {
            Contacts.insert(ada)
            Contacts.insert(alan)
        }

        assertEquals(2, db.write { Contacts.update(buildJsonObject { put("age", 36) }) { "age" gte 36 } })

        assertEquals(
            listOf(
                inserted(ada),
                inserted(alan),
                updated(alan.id) { put("age", 36) },
            ),
            changes(db),
        )
    }

    @Test
    fun `replaying pending changes reproduces the source database`() = runTest {
        val source = docsDatabase()
        val target = docsDatabase()
        val id1 = uuid("doc-1")
        val id2 = uuid("doc-2")
        val doc1 = buildJsonObject {
            put("id", id1.toString())
            put("title", "First")
            putJsonObject("meta") { put("author", "Ada"); put("draft", true); put("note", "x") }
            put("tags", buildJsonArray { add(JsonPrimitive("a")) })
        }
        val doc2 = buildJsonObject {
            put("id", id2.toString())
            put("title", "Second")
            put("count", 1)
        }
        val doc2Reborn = buildJsonObject {
            put("id", id2.toString())
            put("title", "Second reborn")
            put("count", 2)
        }

        source.write {
            Docs.insert(doc1)
            Docs.insert(doc2)
        }
        source.write {
            Docs.byId(id1).update(
                buildJsonObject {
                    putJsonObject("meta") { put("draft", false); put("note", JsonNull) }
                    put("tags", buildJsonArray {
                        add(JsonPrimitive("a"))
                        add(JsonPrimitive("b"))
                    })
                },
            )
            Docs.byId(id1).update(
                buildJsonObject {
                    put("id", id1.toString())
                    put("title", "Renamed")
                    putJsonObject("meta") { put("author", "Ada"); put("draft", false) }
                    put("a.b", "dot")
                },
                merge = false,
            )
            Docs.byId(id2).delete()
            Docs.insert(doc2Reborn)
        }

        val log = source.read { pendingChanges() }
        target.write(untracked = true) {
            for (change in log) {
                val patch = change.patch
                if (patch == null) {
                    delete(change.collection, change.documentId)
                } else {
                    val isUpdate = "id" !in patch
                    val document = if (isUpdate) {
                        buildJsonObject {
                            put("id", change.documentId.toString())
                            for ([key, value] in patch) put(key, value)
                        }
                    } else {
                        patch
                    }
                    upsert(change.collection, document, merge = isUpdate)
                }
            }
        }

        assertEquals(
            source.read { Docs.list<JsonObject> { orderBy { "id".asc } } },
            target.read { Docs.list<JsonObject> { orderBy { "id".asc } } },
        )
    }
}

private class SqlLog(private val log: MutableList<String>) : SQLiteDriver {
    private val bundled = BundledSQLiteDriver()

    override fun open(fileName: String): SQLiteConnection {
        val sqlite = bundled.open(fileName)
        return object : SQLiteConnection by sqlite {
            override fun prepare(sql: String): SQLiteStatement {
                log += sql
                return sqlite.prepare(sql)
            }
        }
    }
}

private object Fresh : Collection("fresh")

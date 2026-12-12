package io.github.nailkhaf.nosqlite

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Covers declaring full-text indexes and keeping them in sync with documents and with the file. */
internal class FtsTest {

    @Serializable
    data class Note(
        val id: Uuid,
        val title: String,
        val body: String? = null,
        val tags: List<String> = emptyList(),
        val archived: Boolean = false,
    )

    object Notes : Collection("notes") {
        val search = fts("title", "body")
        val byTags = fts("tags")
        val titles = fts("title", tokenizer = Tokenizer.Trigram)
    }

    private val cafe = Note(uuid("cafe"), "Café in Oviedo", "Sidra and cachopo")
    private val sqlite = Note(uuid("sqlite"), "SQLite JSON", "jsonb functions", tags = listOf("kotlin", "sqlite"))
    private val kotlin = Note(uuid("kotlin"), "Kotlin", "Multiplatform sqlite driver")

    /** The labels of the notes [index] matches for the FTS5 query [match], sorted. */
    private suspend fun NoSqlite.matches(index: Index.Fts, match: String): List<String> = querySql(
        """
        SELECT n.data ->> '$.title' FROM "${index.name}" f JOIN nsq_notes n ON n.rowid = f.rowid
        WHERE "${index.name}" MATCH '$match' ORDER BY 1
        """.trimIndent(),
    ).map { it.single()!! }

    private suspend fun NoSqlite.ftsTables(): Set<String> = querySql(
        "SELECT name FROM sqlite_schema WHERE type = 'table' AND sql LIKE 'CREATE VIRTUAL TABLE%'",
    ).map { it.single()!! }.toSet()

    private suspend fun NoSqlite.triggers(): Set<String> =
        querySql("SELECT name FROM sqlite_schema WHERE type = 'trigger'").map { it.single()!! }.toSet()

    @Test
    fun `an fts index is a contentless FTS5 table with three triggers`() = runTest {
        val db = NoSqlite { +Notes }
        db.read { }
        val search: Index.Fts = Notes.search

        val sql = db.querySql("SELECT sql FROM sqlite_schema WHERE name = '${search.name}'").single().single()

        assertEquals(
            """CREATE VIRTUAL TABLE "${search.name}" USING fts5(c0, c1, content = '', contentless_delete = 1, """ +
                "tokenize = 'unicode61 remove_diacritics 2')",
            sql,
        )
        val ftsIndexes: List<Index.Fts> = listOf(Notes.search, Notes.byTags, Notes.titles)
        assertEquals(ftsIndexes.map { it.name }.toSet(), db.ftsTables())
        assertTrue(
            db.triggers().containsAll(listOf("insert", "update", "delete").map { "${search.name}_$it" }),
            "${db.triggers()}",
        )
    }

    // A name hashes the fields and the FTS5 definition: change these names only on purpose, since every file drops
    // and builds the index again when it opens.
    @Test
    fun `fts names are stable`() {
        val search: Index.Fts = Notes.search
        val titles: Index.Fts = Notes.titles
        assertEquals("nsq_idx_notes_39e69371e03b7303", search.name)
        assertEquals("nsq_idx_notes_62abf3d03225198d", titles.name)
        assertEquals("fts notes(title, body) Unicode61", search.toString())
    }

    @Test
    fun `inserted documents are indexed`() = runTest {
        val db = NoSqlite { +Notes }

        db.write { Notes.insert(listOf(cafe, sqlite, kotlin)) }

        assertEquals(listOf("Kotlin", "SQLite JSON"), db.matches(Notes.search, "sqlite"))
        assertEquals(listOf("SQLite JSON"), db.matches(Notes.search, "sqlite json"))
        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.search, "cachopo"))
    }

    @Test
    fun `case and accents are ignored`() = runTest {
        val db = NoSqlite { +Notes }

        db.write { Notes.insert(cafe) }

        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.search, "CAFE oviedo"))
    }

    @Test
    fun `an array field is indexed by its elements`() = runTest {
        val db = NoSqlite { +Notes }

        db.write { Notes.insert(listOf(sqlite, kotlin)) }

        assertEquals(listOf("SQLite JSON"), db.matches(Notes.byTags, "kotlin"))
    }

    @Test
    fun `a trigram index matches part of a word`() = runTest {
        val db = NoSqlite { +Notes }

        db.write { Notes.insert(listOf(cafe, sqlite)) }

        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.titles, "vied"))
        assertEquals(emptyList(), db.matches(Notes.titles, "vi"))
    }

    @Test
    fun `updating an indexed field re-indexes the document`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.insert(cafe) }

        db.write { Notes.byId(cafe.id).update(buildJsonObject { put("title", "Café in Gijón") }) }

        assertEquals(emptyList(), db.matches(Notes.search, "oviedo"))
        assertEquals(listOf("Café in Gijón"), db.matches(Notes.search, "gijon"))
        assertEquals(listOf("Café in Gijón"), db.matches(Notes.search, "cachopo"))
    }

    @Test
    fun `updating another field keeps the document indexed`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.insert(cafe) }

        db.write { Notes.byId(cafe.id).update(buildJsonObject { put("archived", true) }) }

        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.search, "oviedo"))
    }

    @Test
    fun `removing an indexed field leaves it out of the index`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.insert(cafe) }

        db.write { Notes.byId(cafe.id).update(buildJsonObject { put("body", JsonNull) }) }

        assertEquals(emptyList(), db.matches(Notes.search, "cachopo"))
        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.search, "oviedo"))
    }

    @Test
    fun `upserts are indexed, by name too`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.upsert(cafe) }

        db.write {
            Notes.upsert(cafe.copy(title = "Café in Avilés"))
            upsert("notes", NoSqlite.Json.encodeToJsonElement(Note.serializer(), kotlin).jsonObject)
        }

        assertEquals(listOf("Café in Avilés"), db.matches(Notes.search, "aviles"))
        assertEquals(emptyList(), db.matches(Notes.search, "oviedo"))
        assertEquals(listOf("Kotlin"), db.matches(Notes.search, "multiplatform"))
    }

    @Test
    fun `deleted documents leave the index`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.insert(listOf(sqlite, kotlin)) }

        db.write { Notes.byId(kotlin.id).delete() }

        assertEquals(listOf("SQLite JSON"), db.matches(Notes.search, "sqlite"))
        assertEquals(listOf(listOf("1")), db.querySql("SELECT count(*) FROM \"${Notes.search.name}\""))
    }

    @Test
    fun `a rolled back write leaves the index as it was`() = runTest {
        val db = NoSqlite { +Notes }
        db.write { Notes.insert(cafe) }

        assertFailsWith<IllegalStateException> {
            db.write {
                Notes.insert(kotlin)
                Notes.byId(cafe.id).delete()
                error("roll back")
            }
        }

        assertEquals(listOf("Café in Oviedo"), db.matches(Notes.search, "oviedo"))
        assertEquals(emptyList(), db.matches(Notes.search, "kotlin"))
    }

    @Test
    fun `a new fts index is filled from the documents already stored`() = runTest {
        withTempFile { location ->
            val plain = object : Collection("notes") {}
            NoSqlite(location) { +plain }.apply { write { plain.insert(listOf(cafe, sqlite, kotlin)) } }.close()

            val db = NoSqlite(location) { +Notes }

            assertEquals(listOf("Kotlin", "SQLite JSON"), db.matches(Notes.search, "sqlite"))
            db.close()
        }
    }

    @Test
    fun `reopening drops a removed fts index with its triggers`() = runTest {
        withTempFile { location ->
            val search: Index.Fts = Notes.search
            NoSqlite(location) { +Notes }.apply { read { } }.close()
            val fewer = object : Collection("notes") {
                val titles = fts("title", tokenizer = Tokenizer.Trigram)
            }

            val db = NoSqlite(location) { +fewer }
            db.write { fewer.insert(cafe) }

            assertEquals(setOf(fewer.titles.name), db.ftsTables())
            assertTrue(db.triggers().none { it.startsWith(search.name) }, "${db.triggers()}")
            assertEquals(
                emptyList(),
                db.querySql("SELECT name FROM sqlite_schema WHERE name GLOB '${search.name}*'"),
            )
            db.close()
        }
    }

    @Test
    fun `changing an fts index definition builds it again`() = runTest {
        withTempFile { location ->
            val words = object : Collection("notes") {
                val search = fts("title")
            }
            val trigrams = object : Collection("notes") {
                val search = fts("title", tokenizer = Tokenizer.Trigram)
            }
            NoSqlite(location) { +words }.apply { write { words.insert(cafe) } }.close()

            val db = NoSqlite(location) { +trigrams }

            assertTrue(words.search.name != trigrams.search.name)
            assertEquals(setOf(trigrams.search.name), db.ftsTables())
            assertEquals(listOf("Café in Oviedo"), db.matches(trigrams.search, "vied"))
            db.close()
        }
    }

    @Test
    fun `reopening keeps an fts index and its rows`() = runTest {
        withTempFile { location ->
            NoSqlite(location) { +Notes }.apply { write { Notes.insert(cafe) } }.close()

            val db = NoSqlite(location) { +Notes }
            db.write { Notes.insert(kotlin) }

            assertEquals(listOf(listOf("2")), db.querySql("SELECT count(*) FROM \"${Notes.search.name}\""))
            db.close()
        }
    }

    @Test
    fun `another collection's fts index is left alone`() = runTest {
        val notes = object : Collection("notes") {
            val search = fts("title")
        }
        val archive = object : Collection("notes_archive") {
            val search = fts("title")
        }
        val db = NoSqlite {
            +notes
            +archive
        }
        db.read { }

        assertEquals(setOf(notes.search.name, archive.search.name), db.ftsTables())
    }

    // The index keys rows by rowid; VACUUM keeps the rowids of a table that has an index, as every collection's has.
    @Test
    fun `vacuum keeps documents and their index rows together`() = runTest {
        withTempFile { location ->
            val db = NoSqlite(location) { +Notes }
            val many = (1..200).map { Note(uuid("note$it"), "note $it", if (it % 2 == 0) "even" else "odd") }
            db.write { Notes.insert(many + cafe) }
            db.write { Notes.delete { "body" eq "odd" } }
            db.close()
            BundledSQLiteDriver().open(location.path()).apply { execSQL("VACUUM") }.close()

            val reopened = NoSqlite(location) { +Notes }

            assertEquals(listOf("Café in Oviedo"), reopened.matches(Notes.search, "oviedo"))
            assertEquals(listOf("note 200"), reopened.matches(Notes.search, "200"))
            assertEquals(listOf(listOf("101")), reopened.querySql("SELECT count(*) FROM \"${Notes.search.name}\""))
            reopened.close()
        }
    }

    @Test
    fun `the same fts index declared twice is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            object : Collection("twice") {
                val first = fts("title")
                val second = fts("title")
            }
        }

        assertEquals("Collection 'twice' declares fts twice(title) Unicode61 more than once", error.message)
    }
}

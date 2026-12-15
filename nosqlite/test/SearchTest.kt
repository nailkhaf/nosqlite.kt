package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Covers searching through a full-text index: what matches, in what order, and how it composes with a query. */
internal class SearchTest {

    @Serializable
    data class Note(
        val id: Uuid,
        val title: String,
        val body: String = "",
        val archived: Boolean = false,
        val day: Int = 0,
    )

    @Serializable
    data class Title(val title: String)

    object Notes : Collection("notes") {
        val search = fts("title", "body")
        val titles = fts("title", tokenizer = Tokenizer.Trigram)

        fun active(text: String) = search(text) { "archived" eq false }
    }

    private val cafe = Note(uuid("cafe"), "Café in Oviedo", "Sidra and cachopo", day = 3)
    private val sqlite = Note(uuid("sqlite"), "SQLite", "sqlite sqlite, the jsonb functions", day = 1)
    private val kotlin = Note(uuid("kotlin"), "Kotlin", "A multiplatform driver that also runs on sqlite", day = 2)
    private val draft = Note(uuid("draft"), "Draft about sqlite", "unfinished", archived = true, day = 4)

    private suspend fun database(): NoSqlite = NoSqlite { +Notes }.apply {
        write { Notes.insert(listOf(cafe, sqlite, kotlin, draft)) }
    }

    private suspend fun NoSqlite.titles(lookup: Lookup.Many, query: QueryBlock = {}): List<String> =
        read { lookup.list<Note>(query).map { it.title } }

    @Test
    fun `every word must appear in any field and any order`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb sqlite")))
        assertEquals(listOf("Kotlin"), db.titles(Notes.search("sqlite multiplatform")))
        assertEquals(emptyList(), db.titles(Notes.search("sqlite cachopo")))
    }

    @Test
    fun `case and accents are ignored and words match whole`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.search("CAFE oviedo")))
        assertEquals(emptyList(), db.titles(Notes.search("sql")))
    }

    @Test
    fun `any text is safe to search`() = runTest {
        val db = database()

        for (text in listOf("sqlite AND", "NOT sqlite", "\"sqlite", "sqlite*", "(sqlite", "title: sqlite", "a OR")) {
            db.read { Notes.search(text).list<Note>() }
        }
        assertEquals(listOf("SQLite"), db.titles(Notes.search("\"jsonb\"")))
    }

    @Test
    fun `a word with no letters is ignored`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb - sqlite")))
    }

    @Test
    fun `blank text matches nothing`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.search("")))
        assertEquals(emptyList(), db.titles(Notes.search(" \t\n")))
    }

    @Test
    fun `best match comes first without orderBy`() = runTest {
        val db = database()

        assertEquals("SQLite", db.titles(Notes.search("sqlite")).first())
    }

    @Test
    fun `orderBy replaces the best match order`() = runTest {
        val db = database()

        assertEquals(
            listOf("Draft about sqlite", "Kotlin", "SQLite"),
            db.titles(Notes.search("sqlite")) { orderBy { "day".desc } },
        )
    }

    @Test
    fun `a condition narrows the matches`() = runTest {
        val db = database()

        assertEquals(setOf("SQLite", "Kotlin"), db.titles(Notes.active("sqlite")).toSet())
        assertEquals(
            listOf("Kotlin"),
            db.titles(Notes.search("sqlite")) { where { ("day" gte 2) and ("archived" eq false) } },
        )
    }

    @Test
    fun `limit and offset and select apply to the matches`() = runTest {
        val db = database()

        db.read {
            val all = Notes.search("sqlite").list<Note> { orderBy { "day".asc } }.map { it.title }
            val page = Notes.search("sqlite").list<Note> {
                orderBy { "day".asc }
                limit(1)
                offset(1)
            }
            assertEquals(all.drop(1).take(1), page.map { it.title })
            assertEquals(listOf(Title("SQLite")), Notes.search("jsonb").list<Title> { select<Title>() })
        }
    }

    @Test
    fun `count and exists and firstOrNull and stream read the matches`() = runTest {
        val db = database()

        db.read {
            assertEquals(3, Notes.search("sqlite").count())
            assertEquals(2, Notes.search("sqlite").count { "archived" eq false })
            assertTrue(Notes.search("cachopo").exists())
            assertFalse(Notes.search("cachopo").exists { "archived" eq true })
            assertEquals(sqlite, Notes.search("sqlite").firstOrNull<Note>())
            assertNull(Notes.search("nothing").firstOrNull<Note>())
            assertEquals(listOf(cafe), Notes.search("oviedo").stream<Note>().toList())
        }
    }

    @Test
    fun `update and delete act on the matches`() = runTest {
        val db = database()

        val updated = db.write { Notes.active("sqlite").update(buildJsonObject { put("title", "Renamed") }) }
        val deleted = db.write { Notes.search("unfinished").delete() }

        assertEquals(2, updated)
        assertEquals(1, deleted)
        assertEquals(setOf("Renamed"), db.titles(Notes.search("renamed")).toSet())
        assertEquals(2, db.read { Notes.search("renamed").count() })
        assertEquals(emptyList(), db.titles(Notes.search("draft")))
    }

    @Test
    fun `a trigram index matches part of a word`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.titles("vied")))
        assertEquals(listOf("Kotlin"), db.titles(Notes.titles("otl")))
    }

    @Test
    fun `observe reads the matches again after a write`() = runTest {
        val db = database()
        val noodles = Note(uuid("noodles"), "Noodles", "with sqlite")

        val seen = with(db) { Notes.search("noodles").observe<Note>() }
        assertEquals(emptyList(), seen.first())
        db.write { Notes.insert(noodles) }

        assertEquals(listOf(noodles), seen.take(1).toList().single())
    }

    @Test
    fun `a search never scans the collection`() = runTest {
        val db = database()

        db.read {
            val ranked = Notes.active("sqlite").explain()
            val ordered = Notes.search("sqlite").explain { orderBy { "day".desc } }
            val counted = Notes.search("sqlite").explain { where { "day" gt 1 } }

            for (plan in listOf(ranked, ordered, counted)) {
                assertFalse(plan.scansTable, "$plan")
                assertTrue(plan.steps.any { it.startsWith("SCAN ") && "VIRTUAL TABLE" in it }, "$plan")
            }
            assertEquals(emptyList(), ranked.sortedKeys)
            assertEquals(listOf("day"), ordered.sortedKeys)
        }
    }

    @Test
    fun `a search reads as its index and words`() {
        assertEquals(
            "fts notes(title, body) Unicode61: \"sqlite\" and data ->> '$.archived' = 0",
            Notes.active("sqlite").toString(),
        )
    }
}

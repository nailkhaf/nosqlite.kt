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
import kotlin.test.assertFails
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

        fun active(vararg words: String) = search(*words) { "archived" eq false }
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

        assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb", "sqlite")))
        assertEquals(listOf("Kotlin"), db.titles(Notes.search("sqlite", "multiplatform")))
        assertEquals(emptyList(), db.titles(Notes.search("sqlite", "cachopo")))
    }

    @Test
    fun `case and accents are ignored and words match whole`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.search("CAFE", "oviedo")))
        assertEquals(emptyList(), db.titles(Notes.search("sql")))
    }

    @Test
    fun `any text is safe to search`() = runTest {
        val db = database()

        for (word in listOf("sqlite AND", "NOT", "\"sqlite", "sqlite*", "(sqlite", "title:", "OR", "NEAR(a b)")) {
            db.read { Notes.search("sqlite", word).list<Note>() }
        }
        assertEquals(listOf("SQLite"), db.titles(Notes.search("\"jsonb\"")))
        assertEquals(emptyList(), db.titles(Notes.search("cachopo", "OR", "kotlin")))
    }

    @Test
    fun `broken characters cannot turn a word into an operator`() = runTest {
        val db = database()

        // A lone high surrogate would take the closing quote with it, and OR would join the words.
        assertEquals(emptyList(), db.titles(Notes.search("cachopo\uD83D", "OR", "kotlin\uD83D")))
        assertEquals(emptyList(), db.titles(Notes.search("sqlite\uD83D", "NOT", "cachopo")))
        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.search("cachopo\u0000")))
        assertEquals(listOf("SQLite"), db.titles(Notes.search("\uDC00jsonb\u0000")))
        assertEquals(0, db.write { Notes.search("cachopo\uD83D", "OR", "kotlin\uD83D").delete() })
        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.search("cachopo", "\uD83D\uDE00")))
    }

    @Test
    fun `an entry of several words is a phrase`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.search("cafe in")))
        assertEquals(emptyList(), db.titles(Notes.search("in cafe")))
        assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb functions", "sqlite")))
    }

    @Test
    fun `a word with no letters is ignored`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb", "-", " ", "sqlite")))
    }

    @Test
    fun `no words match nothing`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.search()))
        assertEquals(emptyList(), db.titles(Notes.search("")))
        assertEquals(emptyList(), db.titles(Notes.search(" \t\n")))
    }

    @Test
    fun `best match comes first without orderBy`() = runTest {
        val db = database()

        assertEquals("SQLite", db.titles(Notes.search("sqlite")).first())
    }

    @Test
    fun `a document field named rank keeps the best match order`() = runTest {
        val db = NoSqlite { +Notes }
        val once = Note(uuid("once"), "Once", "a long body that names sqlite one time among many other words")
        val often = Note(uuid("often"), "SQLite sqlite", "sqlite")

        db.write {
            Notes.insert(listOf(once, often))
            Notes.search("sqlite").update(buildJsonObject { put("rank", 2) })
        }

        assertEquals(listOf("SQLite sqlite", "Once"), db.titles(Notes.search("sqlite")) { where { "rank" eq 2 } })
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
    fun `a trigram index ignores short words next to longer ones`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.titles("ko")))
        assertEquals(listOf("Kotlin"), db.titles(Notes.titles("zz", "kotlin")))
    }

    @Test
    fun `a reader of a file searches`() = runTest {
        withTempFile { location ->
            val db = NoSqlite(location) { +Notes }
            db.write { Notes.insert(listOf(cafe, sqlite)) }

            assertEquals(listOf("SQLite"), db.titles(Notes.search("jsonb")))
            db.close()
        }
    }

    @Test
    fun `a rolled back savepoint takes its words with it`() = runTest {
        val db = database()
        val noodles = Note(uuid("noodles"), "Noodles")

        db.write {
            assertFails {
                db.write {
                    Notes.insert(noodles)
                    Notes.search("cachopo").delete()
                    error("rollback")
                }
            }
            assertEquals(0, Notes.search("noodles").count())
            assertEquals(1, Notes.search("cachopo").count())
        }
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
    fun `count and update and delete never scan the collection`() = runTest {
        val db = database()

        db.read {
            // They keep to the matches with rowid IN, without the join a read uses for its rank.
            val lookup = Notes.active("sqlite")
            for (statement in listOf(
                Queries.count(Notes.name, lookup.condition, lookup.match),
                Queries.update(Notes.name, "{}", merge = true, lookup.condition, lookup.match),
                Queries.delete(Notes.name, lookup.condition, lookup.match),
            )) {
                val explain = Statement("EXPLAIN QUERY PLAN ${statement.sql}", statement.encode, rows { getText(3) })
                val plan = QueryPlan(Notes.withConnection { explain.execute() }, tableName(Notes.name), emptyList())

                assertFalse(plan.scansTable, "$plan")
                assertTrue(plan.steps.any { it.startsWith("SCAN ") && "VIRTUAL TABLE" in it }, "$plan")
            }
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

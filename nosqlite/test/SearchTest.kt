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
import kotlin.test.assertFailsWith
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

    @Serializable
    data class Found(val document: Note, val title: String, val body: String)

    @Serializable
    data class TitleFound(val document: Title, val title: String)

    object Notes : Collection("notes") {
        val byText = search("title", "body")
        val titles = search("title", tokenizer = Tokenizer.Trigram())

        fun active(word: String) = byText(word) { "archived" eq false }
    }

    private val cafe = Note(uuid("cafe"), "Café in Oviedo", "Sidra and cachopo", day = 3)
    private val sqlite = Note(uuid("sqlite"), "SQLite", "sqlite sqlite, the jsonb functions", day = 1)
    private val kotlin = Note(uuid("kotlin"), "Kotlin", "A multiplatform driver that also runs on sqlite", day = 2)
    private val draft = Note(uuid("draft"), "Draft about sqlite", "unfinished", archived = true, day = 4)

    private suspend fun database(): NoSqlite = NoSqlite { +Notes }.apply {
        write { Notes.insert(listOf(cafe, sqlite, kotlin, draft)) }
    }

    private suspend fun NoSqlite.titles(lookup: Lookup.Search, query: QueryBlock = {}): List<String> =
        read { lookup.list<Note>(query).map { it.title } }

    @Test
    fun `every word must appear in any field and any order`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.byText("jsonb", "sqlite")))
        assertEquals(listOf("Kotlin"), db.titles(Notes.byText("sqlite", "multiplatform")))
        assertEquals(emptyList(), db.titles(Notes.byText("sqlite", "cachopo")))
    }

    @Test
    fun `case and accents are ignored and words match whole`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.byText("CAFE", "oviedo")))
        assertEquals(emptyList(), db.titles(Notes.byText("sql")))
    }

    @Test
    fun `any text is safe to search`() = runTest {
        val db = database()

        for (word in listOf("sqlite AND", "NOT", "\"sqlite", "sqlite*", "(sqlite", "title:", "OR", "NEAR(a b)")) {
            db.read { Notes.byText("sqlite", word).list<Note>() }
        }
        assertEquals(listOf("SQLite"), db.titles(Notes.byText("\"jsonb\"")))
        assertEquals(emptyList(), db.titles(Notes.byText("cachopo", "OR", "kotlin")))
    }

    @Test
    fun `broken characters cannot turn a word into an operator`() = runTest {
        val db = database()

        // A lone high surrogate would take the closing quote with it, and OR would join the words.
        assertEquals(emptyList(), db.titles(Notes.byText("cachopo\uD83D", "OR", "kotlin\uD83D")))
        assertEquals(emptyList(), db.titles(Notes.byText("sqlite\uD83D", "NOT", "cachopo")))
        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.byText("cachopo\u0000")))
        assertEquals(listOf("SQLite"), db.titles(Notes.byText("\uDC00jsonb\u0000")))
        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.byText("cachopo", "\uD83D\uDE00")))
    }

    @Test
    fun `an entry of several words is a phrase`() = runTest {
        val db = database()

        assertEquals(listOf("Café in Oviedo"), db.titles(Notes.byText("cafe in")))
        assertEquals(emptyList(), db.titles(Notes.byText("in cafe")))
        assertEquals(listOf("SQLite"), db.titles(Notes.byText("jsonb functions", "sqlite")))
    }

    @Test
    fun `a word with no letters is ignored`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.byText("jsonb", "-", " ", "sqlite")))
    }

    @Test
    fun `no words match nothing`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.byText("")))
        assertEquals(emptyList(), db.titles(Notes.byText(" \t\n")))
    }

    @Test
    fun `best match comes first without orderBy`() = runTest {
        val db = database()

        assertEquals("SQLite", db.titles(Notes.byText("sqlite")).first())
    }

    @Test
    fun `a document field named rank keeps the best match order`() = runTest {
        val db = NoSqlite { +Notes }
        val once = Note(uuid("once"), "Once", "a long body that names sqlite one time among many other words")
        val often = Note(uuid("often"), "SQLite sqlite", "sqlite")

        db.write {
            Notes.insert(listOf(once, often))
            Notes.byId().update(buildJsonObject { put("rank", 2) })
        }

        assertEquals(listOf("SQLite sqlite", "Once"), db.titles(Notes.byText("sqlite")) { where { "rank" eq 2 } })
    }

    @Test
    fun `orderBy orders the matches of equal rank`() = runTest {
        val db = NoSqlite { +Notes }
        val notes = (1..3).map { Note(uuid("tie $it"), "Tie", "sqlite", day = it) }
        val best = Note(uuid("best"), "SQLite", "sqlite", day = 0)
        db.write { Notes.insert(notes + best) }

        assertEquals(
            listOf(0, 3, 2, 1),
            db.read<List<Int>> { Notes.byText("sqlite").list<Note> { orderBy { "day".desc } }.map { it.day } },
        )
        assertEquals(
            listOf(0, 1, 2, 3),
            db.read<List<Int>> { Notes.byText("sqlite").list<Note> { orderBy { "day".asc } }.map { it.day } },
        )
    }

    @Test
    fun `a field weight ranks its matches higher`() = runTest {
        val db = NoSqlite { +Notes }
        val inTitle = Note(uuid("title"), "Oviedo", "a city")
        val inBody = Note(uuid("body"), "Asturias", "oviedo")
        db.write { Notes.insert(listOf(inTitle, inBody)) }

        assertEquals(listOf("Asturias", "Oviedo"), db.titles(Notes.byText { "oviedo".word; weight("body", 3) }))
        assertEquals(listOf("Oviedo", "Asturias"), db.titles(Notes.byText { "oviedo".word; weight("title", 3) }))
        assertEquals(
            listOf("Oviedo", "Asturias"),
            db.titles(Notes.byText { "oviedo".word; weight("title", 10_000_000) }),
        )
    }

    @Test
    fun `a condition narrows the matches`() = runTest {
        val db = database()

        assertEquals(setOf("SQLite", "Kotlin"), db.titles(Notes.active("sqlite")).toSet())
        assertEquals(
            listOf("Kotlin"),
            db.titles(Notes.byText("sqlite")) { where { ("day" gte 2) and ("archived" eq false) } },
        )
    }

    @Test
    fun `limit and offset and select apply to the matches`() = runTest {
        val db = database()

        db.read {
            val all = Notes.byText("sqlite").list<Note> { orderBy { "day".asc } }.map { it.title }
            val page = Notes.byText("sqlite").list<Note> {
                orderBy { "day".asc }
                limit(1)
                offset(1)
            }
            assertEquals(all.drop(1).take(1), page.map { it.title })
            assertEquals(listOf(Title("SQLite")), Notes.byText("jsonb").list<Title> { select<Title>() })
        }
    }

    @Test
    fun `firstOrNull and stream read the matches`() = runTest {
        val db = database()

        db.read {
            assertEquals(sqlite, Notes.byText("sqlite").firstOrNull<Note>())
            assertNull(Notes.byText("nothing").firstOrNull<Note>())
            assertEquals(listOf(cafe), Notes.byText("oviedo").stream<Note>().toList())
        }
    }

    @Test
    fun `count and exists count the matches and take a condition`() = runTest {
        val db = database()

        db.read {
            assertEquals(3L, Notes.byText("sqlite").count())
            assertTrue(Notes.byText("sqlite").exists())
            assertEquals(0L, Notes.byText("nothing").count())
            assertFalse(Notes.byText("nothing").exists())
            assertEquals(0L, Notes.byText("").count())
            assertFalse(Notes.byText("").exists())
            assertEquals(0L, Notes.byText {}.count())
            assertFalse(Notes.byText {}.exists())
            assertEquals(2L, Notes.active("sqlite").count())
            assertTrue(Notes.active("sqlite").exists())
            assertEquals(2L, Notes.byText("sqlite").count { "day" gte 2 })
            assertTrue(Notes.byText("sqlite").exists { "day" gte 2 })
            assertEquals(1L, Notes.active("sqlite").count { "day" gte 2 })
            assertTrue(Notes.active("sqlite").exists { "day" gte 2 })
            assertFalse(Notes.active("sqlite").exists { "day" gt 10 })
        }
    }

    @Test
    fun `count and exists work with weights marks and term blocks`() = runTest {
        val db = database()
        val search = Notes.byText {
            anyOf { "sqlite".word; "drive".prefix }
            weight("title", 2)
            highlight("title", "[", "]")
            snippet("body", "<", ">")
        }

        assertEquals(3L, db.read { search.count() })
        assertTrue(db.read { search.exists() })
        assertEquals(2L, db.read { search.count { "archived" eq false } })
        assertTrue(db.read { search.exists { "archived" eq false } })
        assertFalse(db.read { search.exists { "day" gt 10 } })
    }

    @Test
    fun `count and exists inside observe update after a write`() = runTest {
        val db = database()
        val noodles = Note(uuid("noodles"), "Noodles", "with sqlite")

        val counts = db.observe { Notes.byText("noodles").count() }
        val exists = db.observe { Notes.byText("noodles").exists() }
        assertEquals(0L, counts.first())
        assertFalse(exists.first())
        db.write { Notes.insert(noodles) }

        assertEquals(1L, counts.take(1).toList().single())
        assertTrue(exists.take(1).toList().single())
    }

    @Test
    fun `searchCount and searchExists use the full-text index without scanning the collection`() = runTest {
        val db = database()
        val condition = whereOrNull { "day" gt 1 }
        val countPlan = db.explain(Queries.searchCount(Notes.byText, listOf(Term.Word("sqlite")), condition))
        val existsPlan = db.explain(Queries.searchExists(Notes.byText, listOf(Term.Word("sqlite")), condition))

        for (plan in listOf(countPlan, existsPlan)) {
            assertFalse("SCAN nsq_notes" in plan, plan)
            assertTrue("VIRTUAL TABLE" in plan, plan)
        }
    }

    @Test
    fun `count and exists of an undeclared collection are rejected`() = runTest {
        val db = NoSqlite {}

        val countError = assertFailsWith<NoSqliteException.CollectionNotDeclared> {
            db.read { Notes.byText("sqlite").count() }
        }
        val existsError = assertFailsWith<NoSqliteException.CollectionNotDeclared> {
            db.read { Notes.byText("sqlite").exists() }
        }

        assertEquals("notes", countError.collection)
        assertEquals("notes", existsError.collection)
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

            assertEquals(listOf("SQLite"), db.titles(Notes.byText("jsonb")))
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
                    Notes.byId(cafe.id).delete()
                    error("rollback")
                }
            }
            assertNull(Notes.byText("noodles").firstOrNull<Note>())
            assertEquals(cafe, Notes.byText("cachopo").firstOrNull<Note>())
        }
    }

    @Test
    fun `observe reads the matches again after a write`() = runTest {
        val db = database()
        val noodles = Note(uuid("noodles"), "Noodles", "with sqlite")

        val seen = with(db) { Notes.byText("noodles").observe<Note>() }
        assertEquals(emptyList(), seen.first())
        db.write { Notes.insert(noodles) }

        assertEquals(listOf(noodles), seen.take(1).toList().single())
    }

    @Test
    fun `a search never scans the collection`() = runTest {
        val db = database()

        db.read {
            val ranked = Notes.active("sqlite").explain()
            val ordered = Notes.byText("sqlite").explain { orderBy { "day".desc } }
            val counted = Notes.byText("sqlite").explain { where { "day" gt 1 } }
            val weighted = Notes.byText { "sqlite".word; weight("title", 2) }.explain()

            for (plan in listOf(ranked, ordered, counted, weighted)) {
                assertFalse(plan.scansTable, "$plan")
                assertTrue(plan.steps.any { it.startsWith("SCAN ") && "VIRTUAL TABLE" in it }, "$plan")
            }
            assertEquals(emptyList(), ranked.sortedKeys)
            assertEquals(emptyList(), weighted.sortedKeys)
            assertEquals(listOf("rank", "day"), ordered.sortedKeys)
        }
    }

    @Test
    fun `a word term matches whole words and a prefix term their start`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.byText { "multiplat".word }))
        assertEquals(listOf("Kotlin"), db.titles(Notes.byText { "multiplat".prefix }))
        assertEquals(listOf("SQLite"), db.titles(Notes.byText { "the json".prefix }))
        assertEquals(listOf("SQLite"), db.titles(Notes.byText { "jsonb".word; "sql".prefix }))
    }

    @Test
    fun `anyOf matches either term and the exact word ranks first`() = runTest {
        val db = NoSqlite { +Notes }
        val category = Note(uuid("category"), "Category")
        val cat = Note(uuid("cat"), "Cat")
        db.write { Notes.insert(listOf(category, cat, Note(uuid("dog"), "Dog"))) }

        assertEquals(listOf("Cat", "Category"), db.titles(Notes.byText { anyOf { "cat".word; "cat".prefix } }))
        assertEquals(listOf("Cat"), db.titles(Notes.byText { "c".prefix; anyOf { "dog".word; "cat".word } }))
    }

    @Test
    fun `a block takes a condition`() = runTest {
        val db = database()

        assertEquals(
            setOf("SQLite", "Kotlin"),
            db.titles(Notes.byText(where = { "archived" eq false }) { "sqlite".word }).toSet(),
        )
    }

    @Test
    fun `an empty block or anyOf matches nothing`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.byText {}))
        assertEquals(emptyList(), db.titles(Notes.byText { "sqlite".word; anyOf {} }))
        assertEquals(emptyList(), db.titles(Notes.byText { "".prefix }))
    }

    @Test
    fun `a term with no letters is ignored next to words and inside anyOf`() = runTest {
        val db = database()

        assertEquals(listOf("SQLite"), db.titles(Notes.byText { "-".word; "jsonb".word; "?".prefix }))
        assertEquals(listOf("SQLite"), db.titles(Notes.byText { "jsonb".word; anyOf { "-".word; "sqlite".word } }))
        assertEquals(emptyList(), db.titles(Notes.byText { "jsonb".word; anyOf { "-".word } }))
    }

    @Test
    fun `noneOf leaves out every document holding one of its terms`() = runTest {
        val db = database()

        assertEquals(
            listOf("Kotlin"),
            db.titles(Notes.byText { "sqlite".word; noneOf { "jsonb".word; "draft".prefix } }),
        )
        assertEquals(
            listOf("Draft about sqlite"),
            db.titles(Notes.byText { "sqlite".word; noneOf { "jsonb".word }; noneOf { "multi".prefix } }),
        )
    }

    @Test
    fun `noneOf alone matches nothing and noneOf without terms leaves nothing out`() = runTest {
        val db = database()
        val sqlite = setOf("SQLite", "Kotlin", "Draft about sqlite")

        assertEquals(emptyList(), db.titles(Notes.byText { noneOf { "jsonb".word } }))
        assertEquals(emptyList(), db.titles(Notes.byText { "-".word; noneOf { "jsonb".word } }))
        assertEquals(sqlite, db.titles(Notes.byText { "sqlite".word; noneOf {} }).toSet())
        assertEquals(sqlite, db.titles(Notes.byText { "sqlite".word; noneOf { "-".word } }).toSet())
    }

    @Test
    fun `field matches its terms only in the fields it names`() = runTest {
        val db = database()

        assertEquals(
            setOf("SQLite", "Draft about sqlite"),
            db.titles(Notes.byText { field("title") { "sqlite".word } }).toSet(),
        )
        assertEquals(setOf("SQLite", "Kotlin"), db.titles(Notes.byText { field("body") { "sqlite".word } }).toSet())
        assertEquals(
            listOf("Café in Oviedo"),
            db.titles(Notes.byText { field("title") { "oviedo".word }; field("body") { "cach".prefix } }),
        )
        assertEquals(emptyList(), db.titles(Notes.byText { field("title") { "oviedo".word; "cach".prefix } }))
        assertEquals(
            listOf("Kotlin"),
            db.titles(Notes.byText { "sqlite".word; noneOf { field("title") { "sqlite".word } } }),
        )
        assertEquals(
            setOf("Kotlin", "Draft about sqlite"),
            db.titles(
                Notes.byText { anyOf { field("title") { "kotlin".word }; field("body") { "unfinished".word } } },
            ).toSet(),
        )
    }

    @Test
    fun `a field the index does not have holds nothing`() = runTest {
        val db = database()

        assertEquals(emptyList(), db.titles(Notes.byText { field("day") { "3".word } }))
        assertEquals(emptyList(), db.titles(Notes.byText { field("title") {} }))
        assertEquals(listOf("Kotlin"), db.titles(Notes.byText { anyOf { field("day") { "3".word }; "kotlin".word } }))
    }

    @Test
    fun `highlight marks the matched words of a field and snippet the words around them`() = runTest {
        val db = database()
        val search = Notes.byText {
            anyOf { "sqlite".word; "drive".prefix }
            highlight("title", "[", "]")
            snippet("body", "<", ">", cut = "...", words = 4)
        }

        assertEquals(
            listOf(
                Found(kotlin, "Kotlin", "A multiplatform <driver> that..."),
                Found(draft, "Draft about [sqlite]", "unfinished"),
            ),
            db.read<List<Found>> { search.list<Found> { where { "day" gt 1 } } }.sortedBy { it.document.day },
        )
        val best = Notes.byText { "sqlite".word; highlight("title", "[", "]"); snippet("body", "<", ">", "...", 4) }
        assertEquals(
            Found(sqlite, "[SQLite]", "<sqlite> <sqlite>, the jsonb..."),
            db.read<Found?> { best.firstOrNull<Found>() },
        )
    }

    @Test
    fun `marks follow writes and go with select`() = runTest {
        val db = database()
        db.write { Notes.byId(cafe.id).update(buildJsonObject { put("title", "Sidrería in Gijón") }) }
        val search = Notes.byText { "gijon".word; highlight("title", "*", "*") }

        assertEquals(
            listOf(TitleFound(Title("Sidrería in Gijón"), "Sidrería in *Gijón*")),
            db.read<List<TitleFound>> { search.list<TitleFound> { select<Title>() } },
        )
        val old = Notes.byText { "oviedo".word; highlight("title", "*", "*") }
        assertEquals(emptyList(), db.read<List<TitleFound>> { old.list<TitleFound>() })
        db.write { Notes.byId(cafe.id).delete() }
        assertEquals(emptyList(), db.read<List<TitleFound>> { search.list<TitleFound>() })
    }

    @Serializable
    data class DayFound(val document: Note, val day: String?)

    @Test
    fun `a mark of a field the index does not have comes back empty`() = runTest {
        val db = database()
        val search = Notes.byText { "oviedo".word; highlight("day", "[", "]") }

        assertEquals(listOf(DayFound(cafe, "")), db.read<List<DayFound>> { search.list<DayFound>() })
    }

    @Test
    fun `invalid weight and mark fields are rejected`() {
        val error = assertFailsWith<IllegalArgumentException> { Notes.byText { "a".word; highlight("it's", "[", "]") } }

        assertEquals("Invalid field 'it's': keys must be identifiers", error.message)
        assertFailsWith<IllegalArgumentException> { Notes.byText { "a".word; weight("first name", 2) } }
    }

    @Test
    fun `a search reads as its index and words`() {
        assertEquals(
            "search notes(title, body) unicode61 remove_diacritics 2: \"sqlite\" and data ->> '$.archived' = 0",
            Notes.active("sqlite").toString(),
        )
        assertEquals(
            "search notes(title, body) unicode61 remove_diacritics 2: \"a\" \"b\"* AND (\"c\" OR (\"d\"))",
            Notes.byText { anyOf { "c".word; anyOf { "d".word } }; "a".word; "b".prefix }.toString(),
        )
        assertEquals(
            "search notes(title, body) unicode61 remove_diacritics 2: \"a\" AND c1 : (\"c\"*) NOT (\"b\")",
            Notes.byText { "a".word; noneOf { "b".word }; field("body") { "c".prefix } }.toString(),
        )
        assertEquals(
            "search notes(title, body) unicode61 remove_diacritics 2: \"a\", weights title=2, marks body",
            Notes.byText { "a".word; weight("title", 2); snippet("body", "[", "]") }.toString(),
        )
    }
}

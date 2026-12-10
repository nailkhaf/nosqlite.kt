package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers reading a query's plan with explain. */
internal class ExplainTest {

    @Serializable
    data class Card(val id: Uuid, val deck: String, val due: Long, val draft: Boolean = false, val note: String = "")

    object Cards : Collection("cards") {
        val byDue = index("due")
        val byDeckDue = index("deck", "due")
        val byDraftDue = index("due", where = { "draft" eq true })
    }

    /** The collection of the README's plan checks. */
    object Reviews : Collection("reviews") {
        val byDeckDue = index("deck", time("due"))

        fun dueIn(deck: String, before: Instant) = byDeckDue { ("deck" eq deck) and ("due" lt before) }
    }

    private val dayEnd = Instant.parse("2026-12-10T00:00:00Z")

    private suspend fun database(): NoSqlite = NoSqlite { +Cards }.also { db ->
        db.write {
            for (i in 1..20) Cards.insert(Card(uuid("card-$i"), "deck-${i % 3}", i.toLong(), draft = i % 4 == 0))
        }
    }

    @Test
    fun `a condition on a field without an index scans the table`() = runTest {
        val db = database()

        val plan = db.read { Cards.explain { where { "note" eq "x" } } }

        assertTrue(plan.scansTable, "$plan")
        assertEquals(listOf("SCAN nsq_cards"), plan.steps)
    }

    @Test
    fun `a range on an indexed field searches the index`() = runTest {
        val db = database()

        val plan = db.read { Cards.explain { where { "due" lt 10 } } }

        assertFalse(plan.scansTable, "$plan")
        assertTrue(plan.seeks(Cards.byDue, "due"), "$plan")
    }

    @Test
    fun `a misspelled field scans the table`() = runTest {
        val db = database()

        assertTrue(db.read { Cards.explain { where { "dueAt" lt 10 } } }.scansTable)
    }

    @Test
    fun `equality on a composite index's first key and a range on the next seek both`() = runTest {
        val db = database()

        val plan = db.read { Cards.explain { where { ("deck" eq "deck-1") and ("due" lt 10) } } }

        assertFalse(plan.scansTable, "$plan")
        assertTrue(plan.seeks(Cards.byDeckDue, "deck", "due"), "$plan")
        assertFalse(plan.seeks(Cards.byDeckDue, "deck"), "$plan")
        assertFalse(plan.seeks(Cards.byDue, "due"), "$plan")
    }

    @Test
    fun `seeks is false for a misspelled second key that still seeks the first`() = runTest {
        val db = database()

        val plan = db.read { Cards.explain { where { ("deck" eq "deck-1") and ("dueAt" lt 10) } } }

        assertFalse(plan.scansTable, "$plan")
        assertTrue(plan.seeks(Cards.byDeckDue, "deck"), "$plan")
        assertFalse(plan.seeks(Cards.byDeckDue, "deck", "due"), "$plan")
    }

    @Test
    fun `a range with two bounds seeks one key`() = runTest {
        val db = database()

        val plan = db.read { Cards.explain { where { ("deck" eq "deck-1") and ("due" gt 3) and ("due" lte 9) } } }

        assertTrue(plan.seeks(Cards.byDeckDue, "deck", "due"), "$plan")
    }

    @Test
    fun `seeks is false for a scan`() = runTest {
        val db = database()

        db.read {
            assertFalse(Cards.explain { where { "note" eq "x" } }.seeks(Cards.byDue, "due"))
            assertFalse(Cards.explain { orderBy { "due".asc } }.seeks(Cards.byDue, "due"))
        }
    }

    @Test
    fun `sortedKeys is empty when an index gives the order and every key when none does`() = runTest {
        val db = database()

        db.read {
            assertEquals(emptyList(), Cards.explain { orderBy { "due".asc } }.sortedKeys)
            assertEquals(emptyList(), Cards.explain().sortedKeys)
            assertEquals(listOf("note"), Cards.explain { orderBy { "note".asc } }.sortedKeys)
            assertEquals(listOf("note", "due"), Cards.explain { orderBy { "note".desc; "due".asc } }.sortedKeys)
        }
    }

    @Test
    fun `sortedKeys is the last keys when an index gives the order of the first`() = runTest {
        val db = database()

        db.read {
            val one = Cards.explain { where { "deck" eq "deck-1" }; orderBy { "due".asc; "note".asc } }
            assertEquals(listOf("note"), one.sortedKeys, "$one")
            assertTrue(one.seeks(Cards.byDeckDue, "deck"), "$one")

            val two = Cards.explain { where { "deck" eq "deck-1" }; orderBy { "due".desc; "note".asc; "id".asc } }
            assertEquals(listOf("note", "id"), two.sortedKeys, "$two")
        }
    }

    @Test
    fun `sortedKeys of a lookup names the keys of its own orderBy`() = runTest {
        val db = database()

        db.read {
            val lookup = Cards.byDeckDue { "deck" eq "deck-1" }
            assertEquals(listOf("note"), lookup.explain { orderBy { "note".asc } }.sortedKeys)
            val plan = lookup.explain { orderBy { "due".asc; "note".asc; "id".asc } }
            assertEquals(listOf("note", "id"), plan.sortedKeys, "$plan")
        }
    }

    @Test
    fun `a lookup explains its own read`() = runTest {
        val db = database()

        db.read {
            for (plan in listOf(
                Cards.byDeckDue { "deck" eq "deck-1" }.explain(),
                Cards.byDeckDue { "deck" eq "deck-1" }.explain { where { "due" gt 5 }; limit(3) },
            )) {
                assertFalse(plan.scansTable, "$plan")
                assertEquals(emptyList(), plan.sortedKeys, "$plan")
            }
            assertTrue(Cards.byDeckDue { "deck" eq "deck-1" }.explain().seeks(Cards.byDeckDue, "deck"))
        }
    }

    @Test
    fun `reading everything in an index's order scans through the index without sorting`() = runTest {
        val db = database()

        db.read {
            for (plan in listOf(Cards.byDue(reversed = true) { }.explain(), Cards.explain { orderBy { "due".asc } })) {
                assertEquals(listOf("SCAN nsq_cards USING INDEX ${Cards.byDue.name}"), plan.steps)
                assertTrue(plan.scansTable, "$plan")
                assertEquals(emptyList(), plan.sortedKeys, "$plan")
            }
        }
    }

    @Test
    fun `a lookup whose condition misses its index scans through the index`() = runTest {
        val db = database()

        val plan = db.read { Cards.byDue { "dueAt" lt 10 }.explain() }

        assertTrue(plan.scansTable, "$plan")
        assertEquals(emptyList(), plan.sortedKeys, "$plan")
    }

    @Test
    fun `a partial index lookup reads through that index`() = runTest {
        val db = database()

        val plan = db.read { Cards.byDraftDue { }.explain { where { "due" lt 10 } } }

        assertTrue(plan.seeks(Cards.byDraftDue, "due"), "$plan")
    }

    @Test
    fun `one test checks that a lookup function fits its index`() = runTest {
        val db = NoSqlite { +Reviews }

        val plan = db.read { Reviews.dueIn("kotlin", before = dayEnd).explain() }

        assertEquals(
            listOf("SEARCH nsq_reviews USING INDEX ${Reviews.byDeckDue.name} (<expr>=? AND <expr><?)"),
            plan.steps,
        )
        assertTrue(plan.seeks(Reviews.byDeckDue, "deck", "due"), "$plan")
        assertEquals(emptyList(), plan.sortedKeys, "$plan")
    }

    @Test
    fun `the plan catches a misspelled field a missing index and an order no index serves`() = runTest {
        val db = NoSqlite { +Reviews }

        db.read {
            assertTrue(Reviews.byDeckDue { "dek" eq "kotlin" }.explain().scansTable)
            val misspelled = Reviews.byDeckDue { ("deck" eq "kotlin") and ("dueAt" lt dayEnd) }.explain()
            assertFalse(misspelled.seeks(Reviews.byDeckDue, "deck", "due"), "$misspelled")
            assertTrue(Reviews.explain { where { "due" lt dayEnd } }.scansTable)
            val sorted = Reviews.explain { where { "deck" eq "kotlin" }; orderBy { "note".asc } }
            assertEquals(listOf("note"), sorted.sortedKeys, "$sorted")
            // Reading everything in the index's order scans by design, and still doesn't sort.
            assertTrue(Reviews.byDeckDue { }.explain().scansTable)
            assertEquals(emptyList(), Reviews.byDeckDue { }.explain().sortedKeys)
        }
    }

    @Test
    fun `explain reads no documents and leaves the result unchanged`() = runTest {
        val db = database()
        val query: QueryScope.() -> Unit = { where { "due" lt 4 }; orderBy { "due".desc } }

        db.read { Cards.explain(query) }

        assertEquals(listOf(3L, 2L, 1L), db.read { Cards.list<Card>(query).map { it.due } })
    }
}

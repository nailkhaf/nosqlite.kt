package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Covers time fields: `time()` in an index, a condition and a sort, over `Instant`s stored as ISO 8601 text. */
internal class TimeTest {

    @Serializable
    data class Schedule(val due: Instant? = null)

    @Serializable
    data class Card(
        val id: Uuid,
        val answer: String = "yes",
        val deck: String = "kotlin",
        val schedule: Schedule = Schedule(),
        val createdAt: Instant? = null,
    )

    /** A document with no schedule and no createdAt: both fields are missing. */
    @Serializable
    data class Bare(val id: Uuid, val answer: String = "yes")

    object Cards : Collection("cards") {
        // cards that have an answer, in the order they come due
        val activeByDue = index(time("schedule.due")) { "answer" neq "" }

        fun dueBefore(dayEnd: Instant) = activeByDue { "schedule.due" lt dayEnd }
    }

    /** No index marks a field, so only `time()` in a query compares by time. */
    object Plain : Collection("plain")

    object Decks : Collection("decks") {
        val byDeckDue = index("deck", time("schedule.due"))
    }

    object Latest : Collection("latest") {
        val byDeck = index { "deck".asc; time("schedule.due").desc }
    }

    /** The epoch-millisecond way the README showed before time fields. */
    @Serializable
    data class EpochSchedule(val due: Long? = null)

    @Serializable
    data class EpochCard(val id: Uuid, val answer: String, val schedule: EpochSchedule)

    object EpochCards : Collection("epoch_cards") {
        val activeByDue = index("schedule.due") { "answer" neq "" }
    }

    private fun at(time: String): Instant = Instant.parse("2026-12-09T$time")

    // 0, 3, 9 and 3 fraction digits as stored: "09:00:00Z", ".481Z", ".481457430Z", ".500Z".
    private val zero = at("09:00:00Z")
    private val milli = at("09:00:00.481Z")
    private val nano = at("09:00:00.481457430Z")
    private val half = at("09:00:00.5Z")
    private val second = at("09:00:01Z")

    private val times = mapOf("zero" to zero, "milli" to milli, "nano" to nano, "half" to half, "second" to second)

    private val labels = times.keys + listOf("none", "bare")

    private fun label(id: Uuid): String = labels.first { uuid(it) == id }

    /** Cards and Plain, each with a document per time, one with null times and one with neither field. */
    private suspend fun database(): NoSqlite = NoSqlite { +Cards; +Plain }.also { db ->
        db.write {
            for (collection in listOf(Cards, Plain)) {
                for ((label, time) in times) {
                    collection.insert(Card(uuid(label), schedule = Schedule(time), createdAt = time))
                }
                collection.insert(Card(uuid("none")))
                collection.insert(Bare(uuid("bare")))
            }
        }
    }

    private suspend fun NoSqlite.labels(collection: Collection, condition: Condition): Set<String> =
        read { collection.list<Card> { where(condition) } }.map { label(it.id) }.toSet()

    private suspend fun NoSqlite.millis(collection: Collection, keys: OrderScope.() -> Unit): List<Long?> =
        read { collection.list<Card> { orderBy(keys) } }.map { it.schedule.due?.toEpochMilliseconds() }

    @Test
    fun `an Instant is stored as its default ISO text`() = runTest {
        val db = NoSqlite { +Cards }
        val card = Card(uuid("nano"), schedule = Schedule(nano))

        db.write { Cards.insert(card) }

        val stored = db.read { Cards.byId(card.id).get<JsonObject>() }!!
        val due = stored.getValue("schedule").jsonObject.getValue("due").jsonPrimitive.content
        assertEquals("2026-12-09T09:00:00.481457430Z", due)
        assertEquals(card, db.read { Cards.byId(card.id).get<Card>() })
    }

    @Test
    fun `conditions on a field an index marks compare by time`() = runTest {
        val db = database()

        assertEquals(setOf("zero", "milli", "nano"), db.labels(Cards) { "schedule.due" lt half })
        assertEquals(setOf("zero", "milli", "nano"), db.labels(Cards) { "schedule.due" lte milli })
        assertEquals(setOf("half", "second"), db.labels(Cards) { "schedule.due" gt nano })
        assertEquals(setOf("milli", "nano", "half", "second"), db.labels(Cards) { "schedule.due" gte nano })
        assertEquals(setOf("milli", "nano"), db.labels(Cards) { "schedule.due" eq milli })
        assertEquals(setOf("zero", "half", "second"), db.labels(Cards) { "schedule.due" neq nano })
        assertEquals(setOf("zero", "half"), db.labels(Cards) { "schedule.due" isIn listOf(zero, half) })
        assertEquals(emptySet(), db.labels(Cards) { "schedule.due" isIn emptyList<Instant>() })
        assertEquals(setOf("none", "bare"), db.labels(Cards) { "schedule.due" eq null })
        assertEquals(times.keys, db.labels(Cards) { "schedule.due" neq null })
    }

    @Test
    fun `times within a millisecond are equal and both sides round alike`() = runTest {
        val db = NoSqlite { +Cards }
        val rounded = at("09:00:00.4815Z")
        db.write {
            Cards.insert(Card(uuid("milli"), schedule = Schedule(milli)))
            Cards.insert(Card(uuid("nano"), schedule = Schedule(nano)))
            Cards.insert(Card(uuid("round"), schedule = Schedule(rounded)))
        }

        // SQLite rounds .4815 to .482, where toEpochMilliseconds() would floor it to .481.
        assertEquals(milli.toEpochMilliseconds(), rounded.toEpochMilliseconds())
        val matches = db.read { Cards.list<Card> { where { "schedule.due" eq rounded } } }
        assertEquals(listOf(uuid("round")), matches.map { it.id })
        val sameMilli = db.read { Cards.list<Card> { where { "schedule.due" eq nano } } }
        assertEquals(setOf(uuid("milli"), uuid("nano")), sameMilli.map { it.id }.toSet())
    }

    @Test
    fun `orderBy on a field an index marks sorts by time`() = runTest {
        val db = database()
        val ascending = listOf(null, null, zero, milli, nano, half, second).map { it?.toEpochMilliseconds() }

        assertEquals(ascending, db.millis(Cards) { "schedule.due".asc })
        assertEquals(ascending.reversed(), db.millis(Cards) { "schedule.due".desc })
        val nullsLast = db.millis(Cards) { "schedule.due".asc(nullsFirst = false) }
        assertEquals(ascending.drop(2) + listOf(null, null), nullsLast)
    }

    @Test
    fun `an Instant on an unmarked field compares as its text`() = runTest {
        val db = database()

        // As text "09:00:00Z" sorts after "09:00:00.500Z", though it is half a second earlier.
        assertEquals(setOf("milli", "nano"), db.labels(Plain) { "createdAt" lt half })
    }

    @Test
    fun `time() in where and orderBy compares and sorts a field no index marks`() = runTest {
        val db = database()

        val latest = db.read {
            Plain.list<Card> {
                where { time("createdAt") gte milli }
                orderBy { time("createdAt").desc }
            }
        }
        assertEquals(
            listOf(second, half, milli, milli).map { it.toEpochMilliseconds() },
            latest.map { it.createdAt!!.toEpochMilliseconds() },
        )
        assertEquals(setOf("zero", "milli", "nano"), db.labels(Plain) { time("createdAt") lt half })
        assertEquals(setOf("milli", "nano"), db.labels(Plain) { time("createdAt") isIn listOf(nano) })
        assertEquals(setOf("none", "bare"), db.labels(Plain) { time("createdAt") eq null })
        assertEquals(
            listOf(zero, milli, milli, half, second).map { it.toEpochMilliseconds() } + listOf(null, null),
            db.read { Plain.list<Card> { orderBy { time("createdAt").asc(nullsFirst = false) } } }
                .map { it.createdAt?.toEpochMilliseconds() },
        )

        assertEquals(3, db.read { Plain.count { time("createdAt") lt half } })
        assertTrue(db.read { Plain.exists { time("createdAt") gt half } })
        val noAnswer = buildJsonObject { put("answer", "no") }
        assertEquals(1, db.write { Plain.update(noAnswer) { time("createdAt") lt milli } })
        assertEquals(2, db.write { Plain.delete { time("createdAt") eq nano } })
    }

    @Test
    fun `your two queries return the same cards in the same order as epoch milliseconds, through the index`() =
        runTest {
            val db = NoSqlite { +Cards; +EpochCards }
            val dayEnd = Instant.parse("2026-12-10T00:00:00Z")
            val dues = mapOf(
                "a" to at("08:00:00Z"),
                "b" to at("08:30:00.25Z"),
                "c" to at("09:15:00.123456Z"),
                "d" to at("10:00:00.000000001Z"),
                "e" to at("23:59:59.999Z"),
                "f" to Instant.parse("2026-12-10T00:00:01Z"),
            )
            db.write {
                for ((label, due) in dues) {
                    Cards.insert(Card(uuid(label), schedule = Schedule(due)))
                    EpochCards.insert(EpochCard(uuid(label), "yes", EpochSchedule(due.toEpochMilliseconds())))
                }
                // Not indexed: no answer. Indexed but never due: no time.
                Cards.insert(Card(uuid("x"), answer = "", schedule = Schedule(at("07:00:00Z"))))
                EpochCards.insert(EpochCard(uuid("x"), "", EpochSchedule(at("07:00:00Z").toEpochMilliseconds())))
                Cards.insert(Card(uuid("ann")))
                EpochCards.insert(EpochCard(uuid("ann"), "yes", EpochSchedule()))
            }
            val expected = listOf("a", "b", "c", "d", "e").map(::uuid)

            db.read {
                val epoch = EpochCards.activeByDue { "schedule.due" lt dayEnd.toEpochMilliseconds() }
                assertEquals(expected, epoch.list<EpochCard>().map { it.id })

                assertEquals(expected, Cards.dueBefore(dayEnd).list<Card>().map { it.id })
                assertEquals(5, Cards.dueBefore(dayEnd).count())
                val reversed = Cards.activeByDue(reversed = true) { "schedule.due" lt dayEnd }
                assertEquals(expected.reversed(), reversed.list<Card>().map { it.id })

                val plan = Cards.dueBefore(dayEnd).explain()
                assertFalse(plan.scansTable, "$plan")
                assertFalse(plan.sorts, "$plan")
                assertTrue(Cards.activeByDue.name in plan.toString(), "$plan")
            }
        }

    @Test
    fun `composite and mixed-direction indexes seek a time key without sorting`() = runTest {
        val db = NoSqlite { +Decks; +Latest }
        db.write {
            for ((label, time) in times) {
                for (collection in listOf(Decks, Latest)) {
                    collection.insert(Card(uuid(label), deck = "kotlin", schedule = Schedule(time)))
                    collection.insert(Card(uuid("$label-swift"), deck = "swift", schedule = Schedule(time)))
                }
            }
        }

        db.read {
            val dueSoon = Decks.byDeckDue { "deck" eq "kotlin"; "schedule.due" gte milli }
            assertEquals(
                listOf(milli, milli, half, second).map { it.toEpochMilliseconds() },
                dueSoon.list<Card>().map { it.schedule.due!!.toEpochMilliseconds() },
            )
            val plan = dueSoon.explain()
            assertFalse(plan.scansTable, "$plan")
            assertFalse(plan.sorts, "$plan")
            assertTrue("(<expr>=? AND <expr>>?)" in plan.toString(), "$plan")

            val newest = Latest.byDeck { "deck" eq "swift" }
            assertEquals(
                listOf(second, half, milli, milli, zero).map { it.toEpochMilliseconds() },
                newest.list<Card>().map { it.schedule.due!!.toEpochMilliseconds() },
            )
            assertFalse(newest.explain().sorts)
            // The key block marks the field for the whole collection.
            assertEquals(6, Latest.count { "schedule.due" lt half })
        }
    }

    @Test
    fun `marking a field in an index rebuilds the index on its time`() = runTest {
        withTempFile { location ->
            val text = object : Collection("cards") {
                val byDue = index("schedule.due")
            }
            val time = object : Collection("cards") {
                // Declared before the mark, and still on the time.
                val byDeckDue = index("deck", "schedule.due")
                val byDue = index(time("schedule.due"))
            }
            NoSqlite(location) { +text }.apply { read { } }.close()

            val db = NoSqlite(location) { +time }

            val sql = db.querySql("SELECT name, sql FROM sqlite_schema WHERE name GLOB 'nsq_idx_cards_*'")
                .associate { it[0] to it[1] }
            assertEquals(setOf(time.byDue.name, time.byDeckDue.name, Queries.idIndexName(time.name)), sql.keys)
            assertNotEquals(text.byDue.name, time.byDue.name)
            val due = "unixepoch(data ->> '$.schedule.due', 'subsec')"
            assertEquals("""CREATE INDEX "${time.byDue.name}" ON "nsq_cards" ($due)""", sql[time.byDue.name])
            assertEquals(
                """CREATE INDEX "${time.byDeckDue.name}" ON "nsq_cards" (data ->> '$.deck', $due)""",
                sql[time.byDeckDue.name],
            )
            db.close()
        }
    }
}

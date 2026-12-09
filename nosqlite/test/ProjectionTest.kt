package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.uuid.Uuid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Covers reading documents as different types, and typed updates keeping the fields their type doesn't declare. */
internal class ProjectionTest {

    @Serializable
    data class Address(val city: String)

    @Serializable
    data class Profile(
        val id: Uuid,
        val address: Address,
        val settings: Map<String, String> = emptyMap(),
        val nickname: String? = null,
    )

    @Serializable
    data class Summary(val id: Uuid)

    object Profiles : Collection("profiles")

    private val ada = uuid("ada")
    private val alan = uuid("alan")

    // What a newer backend sends: fields this app's Profile doesn't know yet, at the top and nested.
    private val downloaded = json(
        """
        {"id":"$ada","address":{"city":"London","zip":"N1"},"settings":{"theme":"dark","lang":"en"},
         "nickname":"countess","plan":"pro"}
        """,
    )

    private suspend fun seeded(): NoSqlite {
        val db = NoSqlite { +Profiles }
        db.write { Profiles.insert(downloaded) }
        return db
    }

    private suspend fun NoSqlite.stored(): JsonObject = read { Profiles.byId(ada).get<JsonObject>()!! }

    @Test
    fun `one collection reads as any type its documents decode to`() = runTest {
        val db = seeded()

        db.read {
            assertEquals(listOf(Summary(ada)), Profiles.list<Summary>())
            assertEquals(downloaded, Profiles.list<JsonObject>().single())
            assertEquals(
                Profile(ada, Address("London"), mapOf("theme" to "dark", "lang" to "en"), "countess"),
                Profiles.byId(ada).get<Profile>(),
            )
        }
        assertEquals(Summary(ada), with(db) { Profiles.byId(ada).observe<Summary>().first() })
    }

    @Serializable
    data class City(val id: Uuid, val address: Address)

    @Serializable
    data class Nick(val id: Uuid, val nickname: String? = null, val plan: String = "free")

    @Test
    fun `select reads only the fields it names in the document's shape`() = runTest {
        val db = seeded()

        db.read {
            assertEquals(
                json("""{"id":"$ada","address":{"city":"London"},"plan":"pro"}"""),
                Profiles.list<JsonObject> { select("id", "address.city", "plan") }.single(),
            )
            assertEquals(
                json("""{"address":{"city":"London","zip":"N1"}}"""),
                Profiles.firstOrNull<JsonObject> { select("address", "address.zip") },
            )
            assertEquals(
                City(ada, Address("London")),
                Profiles.byId().firstOrNull<City> { select("id", "address.city") },
            )
        }
    }

    @Test
    fun `a selected field that is missing or null is left out`() = runTest {
        val db = seeded()
        db.write { Profiles.insert(json("""{"id":"$alan","address":{"city":"Paris"},"nickname":null}""")) }

        val read = db.read { Profiles.list<JsonObject> { select("id", "nickname", "plan", "address.zip") } }
        val nicks = db.read { Profiles.list<Nick> { select("id", "nickname", "plan"); orderBy { "id".asc } } }

        assertEquals(
            setOf(
                json("""{"id":"$ada","nickname":"countess","plan":"pro","address":{"zip":"N1"}}"""),
                json("""{"id":"$alan","address":{}}"""),
            ),
            read.toSet(),
        )
        assertEquals(listOf(Nick(ada, "countess", "pro"), Nick(alan, null, "free")), nicks)
    }

    @Test
    fun `a nested field is left out with its parent when the parent is missing or not an object`() = runTest {
        val db = NoSqlite { +Profiles }
        db.write {
            Profiles.insert(json("""{"id":"$ada","address":"London","settings":null}"""))
            Profiles.insert(json("""{"id":"$alan","address":{"city":"Paris","geo":{"lat":48.9,"lon":2.4}}}"""))
        }

        val read = db.read {
            Profiles.list<JsonObject> {
                select("id", "address.city", "address.geo.lat", "settings.theme", "tags.first")
                orderBy { "id".asc }
            }
        }

        assertEquals(
            listOf(
                json("""{"id":"$ada"}"""),
                json("""{"id":"$alan","address":{"city":"Paris","geo":{"lat":48.9}}}"""),
            ),
            read,
        )
    }

    @Test
    fun `select applies to every read that takes a query`() = runTest {
        val db = seeded()
        val streamed = mutableListOf<JsonObject>()

        db.read { streamed += Profiles.sequence<JsonObject> { select("plan") } }
        db.read { streamed += Profiles.stream<JsonObject> { select("plan") }.toList() }
        val observed = with(db) { Profiles.observe<JsonObject> { select("plan") }.first() }

        assertEquals(List(2) { json("""{"plan":"pro"}""") }, streamed)
        assertEquals(listOf(json("""{"plan":"pro"}""")), observed)
    }

    @Test
    fun `every select in a query adds its fields`() = runTest {
        val db = seeded()

        assertEquals(
            listOf("id", "address.city", "id", "plan"),
            query { select("id", "address.city"); select<Summary>(); select("plan") }.fields.paths(),
        )
        assertEquals(
            json("""{"id":"$ada","address":{"city":"London"},"plan":"pro"}"""),
            db.read { Profiles.list<JsonObject> { select("id", "address.city"); select<Summary>(); select("plan") } }
                .single(),
        )
        assertFailsWith<IllegalArgumentException> { query { select("not a key") } }
    }

    @Serializable
    data class Card(
        val id: Uuid,
        val address: Address,
        val settings: Map<String, String> = emptyMap(),
        @SerialName("nickname") val nick: String? = null,
        @JsonNames("plan", "level") val tier: String = "free",
        val tags: List<String> = emptyList(),
    )

    @Test
    fun `select of a type names the fields it decodes at every depth`() {
        assertEquals(
            listOf("id", "address.city", "settings", "nickname", "tier|plan|level", "tags"),
            query { select<Card>() }.fields.paths(),
        )
        assertEquals(listOf("id"), query { select(Summary.serializer().descriptor) }.fields.paths())
    }

    @Serializable
    data class Geo(val lat: Double, val lon: Double)

    @Serializable
    data class Place(val city: String, val geo: Geo? = null, val labels: Map<String, String> = emptyMap())

    @Serializable
    @JvmInline
    value class Boxed(val place: Place)

    @Serializable
    data class Node(val name: String, val next: Node? = null)

    @Serializable
    data class Deep(
        val id: Uuid,
        val place: Place? = null,
        val boxed: Boxed? = null,
        val name: Name? = null,
        val shape: Shape? = null,
        val extra: JsonObject? = null,
        val node: Node? = null,
        val places: List<Place> = emptyList(),
        val empty: Empty? = null,
        val settings: Settings? = null,
    )

    @Test
    fun `select of a type narrows a nested class and reads anything else whole`() {
        assertEquals(
            listOf(
                "id",
                "place.city", "place.geo.lat", "place.geo.lon", "place.labels",
                "boxed.city", "boxed.geo.lat", "boxed.geo.lon", "boxed.labels",
                "name", "shape", "extra",
                "node.name", "node.next",
                "places", "empty", "settings",
            ),
            query { select<Deep>() }.fields.paths(),
        )
        assertEquals(listOf("name", "next"), query { select<Node>() }.fields.paths())
    }

    @Test
    fun `select of a type reads only what the type decodes and leaves the rest`() = runTest {
        val db = seeded()

        db.read {
            assertEquals(
                json("""{"id":"$ada","address":{"city":"London"}}"""),
                Profiles.list<JsonObject> { select<City>() }.single(),
            )
            assertEquals(
                json(
                    """
                    {"id":"$ada","address":{"city":"London"},"settings":{"theme":"dark","lang":"en"},
                     "nickname":"countess","tier":"pro"}
                    """,
                ),
                Profiles.firstOrNull<JsonObject> { select<Card>() },
            )
            assertEquals(
                Card(ada, Address("London"), mapOf("theme" to "dark", "lang" to "en"), "countess", "pro"),
                Profiles.byId().firstOrNull<Card> { select<Card>() },
            )
        }
        assertEquals(listOf(Summary(ada)), with(db) { Profiles.observe<Summary> { select<Summary>() }.first() })
    }

    @Serializable
    data class Renamed(
        val id: Uuid,
        @JsonNames("address") val home: Place? = null,
        @JsonNames("plan", "level") val tier: String = "free",
    )

    @Test
    fun `select of a type reads a property from the first of its names the document has`() = runTest {
        val db = seeded()
        db.write {
            Profiles.insert(json("""{"id":"$alan","level":"max","plan":"pro","home":{"city":"Paris"},"address":1}"""))
            Profiles.insert(json("""{"id":"${uuid("grace")}","address":null}"""))
        }

        val read = db.read { Profiles.list<JsonObject> { select<Renamed>(); orderBy { "id".asc } } }
        val typed = db.read { Profiles.list<Renamed> { select<Renamed>(); orderBy { "id".asc } } }

        assertEquals(
            listOf(
                json("""{"id":"$ada","home":{"city":"London"},"tier":"pro"}"""),
                json("""{"id":"$alan","home":{"city":"Paris"},"tier":"pro"}"""),
                json("""{"id":"${uuid("grace")}"}"""),
            ),
            read,
        )
        assertEquals(
            listOf(
                Renamed(ada, Place("London"), "pro"),
                Renamed(alan, Place("Paris"), "pro"),
                Renamed(uuid("grace")),
            ),
            typed,
        )
    }

    @Test
    fun `select of JsonObject reads the whole document`() = runTest {
        val db = seeded()

        assertEquals(emptyList(), query { select<JsonObject>() }.fields)
        assertEquals(downloaded, db.read { Profiles.list<JsonObject> { select<JsonObject>() } }.single())
    }

    enum class Plan { Free, Pro }

    @Serializable
    sealed interface Shape {
        @Serializable
        data class Circle(val radius: Int) : Shape
    }

    @Serializable
    class Empty

    @Serializable
    object Settings

    @Serializable
    @JvmInline
    value class Name(val value: String)

    @Serializable
    data class Dotted(@SerialName("name.last") val last: String)

    @Test
    fun `select of a type without properties fails`() {
        val failures = listOf<() -> Unit>(
            { query { select<String>() } },
            { query { select<Int>() } },
            { query { select<Plan>() } },
            { query { select<List<Card>>() } },
            { query { select<Map<String, String>>() } },
            { query { select<JsonElement>() } },
            { query { select<Shape>() } },
            { query { select<Empty>() } },
            { query { select<Settings>() } },
            { query { select<Name>() } },
        )

        for (failure in failures) assertFailsWith<IllegalArgumentException> { failure() }
        assertEquals(
            "select<T>() needs a class with properties, which kotlin.String is not: " +
                "name the fields, as in select(\"id\")",
            assertFailsWith<IllegalArgumentException> { query { select<String>() } }.message,
        )
        assertEquals(
            "Invalid field 'name.last': keys must be identifiers",
            assertFailsWith<IllegalArgumentException> { query { select<Dotted>() } }.message,
        )
    }

    @Test
    fun `a typed update keeps the fields its type does not declare`() = runTest {
        val db = seeded()
        val profile = db.read { Profiles.byId(ada).get<Profile>()!! }

        db.write { Profiles.byId(ada).update(profile.copy(address = Address("Paris"))) }

        val expected = json(
            """
            {"id":"$ada","address":{"city":"Paris","zip":"N1"},"settings":{"theme":"dark","lang":"en"},
             "nickname":"countess","plan":"pro"}
            """,
        )
        assertEquals(expected, db.stored())
    }

    @Test
    fun `a typed update removes a declared field set to null`() = runTest {
        val db = seeded()

        db.write { Profiles.update(Profile(ada, Address("London"), nickname = null)) { "id" eq ada.toString() } }

        val expected = json(
            """
            {"id":"$ada","address":{"city":"London","zip":"N1"},"settings":{"theme":"dark","lang":"en"},"plan":"pro"}
            """,
        )
        assertEquals(expected, db.stored())
    }

    @Test
    fun `a typed update merges a map field`() = runTest {
        val db = seeded()

        db.write { Profiles.byId(ada).update(Profile(ada, Address("London"), mapOf("theme" to "light"))) }

        assertEquals(json("""{"theme":"light","lang":"en"}"""), db.stored()["settings"])
    }

    @Test
    fun `an update without merge drops the fields its type does not declare`() = runTest {
        val db = seeded()

        val replacement = Profile(ada, Address("Rome"), mapOf("theme" to "light"))
        db.write { Profiles.byId(ada).update(replacement, merge = false) }

        val expected = json("""{"id":"$ada","address":{"city":"Rome"},"settings":{"theme":"light"},"nickname":null}""")
        assertEquals(expected, db.stored())
    }

    @Test
    fun `an upsert into an existing document keeps the fields its type does not declare`() = runTest {
        val db = seeded()

        db.write {
            Profiles.upsert(Profile(ada, Address("Paris"), mapOf("theme" to "dark", "lang" to "en"), "countess"))
            Profiles.upsert(Profile(alan, Address("Wilmslow")))
        }

        val kept = json(
            """
            {"id":"$ada","address":{"city":"Paris","zip":"N1"},"settings":{"theme":"dark","lang":"en"},
             "nickname":"countess","plan":"pro"}
            """,
        )
        val inserted = json("""{"id":"$alan","address":{"city":"Wilmslow"},"settings":{},"nickname":null}""")
        assertEquals(listOf(kept, inserted), db.read { Profiles.list<JsonObject>() })
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** Each selected field as its keys joined with dots, a key with alternatives as `key|other`. */
    private fun List<Field>.paths(prefix: String = ""): List<String> = flatMap { field ->
        val path = prefix + (listOf(field.name) + field.alternatives).joinToString("|")
        if (field.fields.isEmpty()) listOf(path) else field.fields.paths("$path.")
    }
}

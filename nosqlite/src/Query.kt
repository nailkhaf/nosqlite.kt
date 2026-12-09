package io.github.nailkhaf.nosqlite

import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/** A sort key. [nullsFirst] defaults to SQLite's own placement: first ascending, last descending. */
internal class Order(val path: Path, val descending: Boolean, val nullsFirst: Boolean = !descending) {
    /** Whether [nullsFirst] differs from SQLite's own placement, so the SQL must spell it out. */
    val placesNulls: Boolean get() = nullsFirst == descending

    val sql: String
        get() = "${path.sql} ${if (descending) "DESC" else "ASC"}" +
            if (placesNulls) " NULLS ${if (nullsFirst) "FIRST" else "LAST"}" else ""

    override fun toString(): String = "$path ${if (descending) "desc" else "asc"}" +
        if (placesNulls) " nulls ${if (nullsFirst) "first" else "last"}" else ""
}

/** The parts of a query, set in [QueryScope]: `{ where { "age" gte 18 } }`. */
public typealias QueryBlock = QueryScope.() -> Unit

internal data class Query(
    val condition: Where?,
    val orderBy: List<Order>,
    val limit: Int,
    val offset: Int,
    val fields: List<Path>? = null,
)

/**
 * Builds a query: which documents, in what order, and which page. Each `where` adds its conditions with `and`; the
 * other parts are set at most once:
 * ```
 * Users.list<User> {
 *     where { "age" gte 18 }
 *     orderBy {
 *         "age".desc
 *         "name.last".asc
 *     }
 *     limit(20)
 *     offset(40)
 * }
 * ```
 * Documents with equal sort keys come in an unspecified order; sort by `id` last for stable pages.
 */
@QueryDsl
public class QueryScope internal constructor() {
    private var condition: Where? = null
    private var orderBy: List<Order>? = null
    private var limit: Int? = null
    private var offset: Int? = null
    private var fields: List<Path>? = null
    private var selected = false

    /**
     * Reads only [fields] of each document, in the document's shape: `select("id", "name.last")` reads
     * `{"id": …, "name": {"last": …}}`. A field a document doesn't have is left out, so the type's default applies.
     */
    public fun select(vararg fields: String) {
        require(fields.isNotEmpty()) { "select needs at least one field" }
        select(fields.map(::Path))
    }

    /**
     * Reads only the fields [T] declares: each property as one whole field, under its serial name and its
     * `@JsonNames` alternatives. A property that is a class, a map or a list reads all of that field.
     * `select<JsonObject>()` reads the whole document; any other type without properties, such as `String` or a
     * `Map`, fails.
     */
    public inline fun <reified T> select(): Unit = select(serializer<T>().descriptor)

    /** As the reified overload, with the [descriptor] of the type's serializer. */
    public fun select(descriptor: SerialDescriptor): Unit = select(descriptor.fields())

    private fun select(fields: List<Path>?) {
        check(!selected) { "select is already set" }
        selected = true
        this.fields = fields
    }

    /**
     * Which documents match every condition written in [condition], and those of any other `where` in this query; a
     * block that writes none adds nothing.
     */
    public fun where(condition: Condition) {
        this.condition = combine(this.condition, whereOrNull(condition))
    }

    /** Sort keys in order, each a field followed by `.asc` or `.desc`. */
    public fun orderBy(keys: OrderScope.() -> Unit) {
        check(orderBy == null) { "orderBy is already set" }
        orderBy = OrderScope().apply(keys).keys.toList()
    }

    /** At most [limit] documents; must be positive. */
    public fun limit(limit: Int) {
        check(this.limit == null) { "limit is already set" }
        require(limit > 0) { "Limit must be positive: $limit" }
        this.limit = limit
    }

    /** Skips the first [offset] documents; must not be negative. */
    public fun offset(offset: Int) {
        check(this.offset == null) { "offset is already set" }
        require(offset >= 0) { "Offset must not be negative: $offset" }
        this.offset = offset
    }

    internal fun build(): Query = Query(condition, orderBy.orEmpty(), limit ?: Int.MAX_VALUE, offset ?: 0, fields)
}

/** Collects sort keys: `"age".desc` sorts by age, largest first; `"age".asc(nullsFirst = false)` puts nulls last. */
@QueryDsl
public class OrderScope internal constructor() {
    internal val keys: List<Order>
        field = mutableListOf()

    /** Smallest first; null and missing values come first. */
    public val String.asc: Unit get() = add(Order(Path(this), descending = false))

    /** Smallest first; null and missing values come first with [nullsFirst], otherwise last. */
    public fun String.asc(nullsFirst: Boolean): Unit = add(Order(Path(this), descending = false, nullsFirst))

    /** Largest first; null and missing values come last. */
    public val String.desc: Unit get() = add(Order(Path(this), descending = true))

    /** Largest first; null and missing values come first with [nullsFirst], otherwise last. */
    public fun String.desc(nullsFirst: Boolean): Unit = add(Order(Path(this), descending = true, nullsFirst))

    private fun add(order: Order) {
        keys += order
    }
}

/**
 * The fields a type with this descriptor reads, one per property and per `@JsonNames` alternative, or null for the
 * whole document, which only [JsonObject] reads.
 */
private fun SerialDescriptor.fields(): List<Path>? {
    if (this == JsonObject.serializer().descriptor) return null
    require(kind == StructureKind.CLASS && !isInline && elementsCount > 0) {
        "select<T>() needs a class with properties, which $serialName is not: name the fields, as in select(\"id\")"
    }
    val names = (0 until elementsCount).flatMap { index ->
        val alternatives = getElementAnnotations(index).filterIsInstance<JsonNames>().flatMap { it.names.asList() }
        listOf(getElementName(index)) + alternatives
    }
    return names.map { name ->
        require('.' !in name) { "Invalid field '$name': keys must be identifiers" }
        Path(name)
    }
}

internal fun query(block: QueryBlock): Query = QueryScope().apply(block).build()

/** [block] limited to its first document; a `limit` in it fails as set twice. */
internal fun firstQuery(block: QueryBlock): Query = query {
    limit(1)
    block()
}

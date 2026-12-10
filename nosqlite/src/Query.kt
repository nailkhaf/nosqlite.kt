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

    /** This key, on a time when [times] names its field. */
    fun marked(times: Set<String>): Order = Order(path.marked(times), descending, nullsFirst)

    override fun toString(): String = "$path ${if (descending) "desc" else "asc"}" +
        if (placesNulls) " nulls ${if (nullsFirst) "first" else "last"}" else ""
}

/** The parts of a query, set in [QueryScope]: `{ where { "age" gte 18 } }`. */
public typealias QueryBlock = QueryScope.() -> Unit

/**
 * A field a query selects. It is read into the key [name], from the first of [name] and [alternatives] the document
 * has: only [fields] of it, or all of it when there are none.
 */
internal class Field(
    val name: String,
    val alternatives: List<String> = emptyList(),
    val fields: List<Field> = emptyList(),
)

internal data class Query(
    val condition: Where?,
    val orderBy: List<Order>,
    val limit: Int,
    val offset: Int,
    val fields: List<Field> = emptyList(),
)

/**
 * Builds a query: which documents, in what order, and which page. Each `where` adds its conditions with `and` and
 * each `select` adds its fields; the other parts are set at most once:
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
    private var fields: List<Field>? = null

    /**
     * Reads only [fields] of each document, in the document's shape: `select("id", "name.last")` reads
     * `{"id": …, "name": {"last": …}}`. A field a document doesn't have or holds as null is left out, so the type's
     * default applies. Every `select` in a query adds its fields; a query that selects none reads the whole document.
     */
    public fun select(vararg fields: String) {
        this.fields = this.fields.orEmpty() + fields.map { Path(it).names.field() }
    }

    /**
     * Reads only the fields [T] decodes, at every depth: a property that is a class is narrowed to that class's
     * properties, while a list, a map, a sealed class or a `JsonObject` property is read whole. A property with
     * `@JsonNames` is read from the first of its names the document has. `select<JsonObject>()` adds no field, so
     * alone it reads the whole document; any other type without properties, such as `String` or a `Map`, fails.
     * A class that contains itself can't be selected this way.
     */
    public inline fun <reified T> select(): Unit = select(serializer<T>().descriptor)

    /** As the reified overload, with the [descriptor] of the type's serializer. */
    public fun select(descriptor: SerialDescriptor) {
        fields = fields.orEmpty() + descriptor.fields()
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

    internal fun build(): Query =
        Query(condition, orderBy.orEmpty(), limit ?: Int.MAX_VALUE, offset ?: 0, fields.orEmpty())
}

/**
 * Collects sort keys: `"age".desc` sorts by age, largest first; `"age".asc(nullsFirst = false)` puts nulls last.
 * `time("createdAt").desc` sorts by time a field no index marks.
 */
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

    /** [field] marked as holding a time, for this sort: `time("createdAt").desc`. */
    public fun time(field: String): TimeField = TimeField(Path(field, time = true))

    /** Earliest first; null and missing values come first. */
    public val TimeField.asc: Unit get() = add(Order(path, descending = false))

    /** Earliest first; null and missing values come first with [nullsFirst], otherwise last. */
    public fun TimeField.asc(nullsFirst: Boolean): Unit = add(Order(path, descending = false, nullsFirst))

    /** Latest first; null and missing values come last. */
    public val TimeField.desc: Unit get() = add(Order(path, descending = true))

    /** Latest first; null and missing values come first with [nullsFirst], otherwise last. */
    public fun TimeField.desc(nullsFirst: Boolean): Unit = add(Order(path, descending = true, nullsFirst))

    private fun add(order: Order) {
        keys += order
    }
}

/** The field these keys lead to, each one inside the one before it. */
private fun List<String>.field(): Field =
    Field(first(), fields = if (size == 1) emptyList() else listOf(drop(1).field()))

/** The fields a type with this descriptor reads; none for [JsonObject], which reads the whole document. */
private fun SerialDescriptor.fields(): List<Field> {
    if (this == JsonObject.serializer().descriptor) return emptyList()
    require(kind == StructureKind.CLASS && !isInline && elementsCount > 0) {
        "select<T>() needs a class with properties, which $serialName is not: name the fields, as in select(\"id\")"
    }
    return properties()
}

/** One field per property of this class: a property that is a class is narrowed to its own, anything else is whole. */
private fun SerialDescriptor.properties(): List<Field> = List(elementsCount) { index ->
    var type = getElementDescriptor(index)
    while (type.isInline) type = type.getElementDescriptor(0)
    Field(
        name = key(getElementName(index)),
        alternatives = getElementAnnotations(index).filterIsInstance<JsonNames>().flatMap { it.names.map(::key) },
        fields = if (type.kind == StructureKind.CLASS) type.properties() else emptyList(),
    )
}

private fun key(name: String): String {
    require(name.matches(Identifier)) { "Invalid field '$name': keys must be identifiers" }
    return name
}

internal fun query(block: QueryBlock): Query = QueryScope().apply(block).build()

/** [block] limited to its first document; a `limit` in it fails as set twice. */
internal fun firstQuery(block: QueryBlock): Query = query {
    limit(1)
    block()
}

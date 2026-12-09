package io.github.nailkhaf.nosqlite

/** A sort key: a field and its direction. */
/** A sort key. [nullsFirst] defaults to SQLite's own placement: first ascending, last descending. */
internal class Order(val path: Path, val descending: Boolean, val nullsFirst: Boolean = !descending) {
    /** Whether [nullsFirst] differs from SQLite's own placement, so the SQL must spell it out. */
    val placesNulls: Boolean get() = nullsFirst == descending

    /** The key as SQL, by time when its field is marked or named in [times]. */
    fun sql(times: Set<String>): String = "${path.sql(times)} ${if (descending) "DESC" else "ASC"}" +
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
 * Builds a query: which documents, in what order, and which page. Each part is set at most once:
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
    private var hasWhere = false
    private var condition: Where? = null
    private var orderBy: List<Order>? = null
    private var limit: Int? = null
    private var offset: Int? = null
    private var fields: List<Path>? = null

    /**
     * Reads only [fields] of each document, in the document's shape: `select("id", "name.last")` reads
     * `{"id": …, "name": {"last": …}}`. A field a document doesn't have is left out, so the type's default applies.
     */
    public fun select(vararg fields: String) {
        check(this.fields == null) { "select is already set" }
        require(fields.isNotEmpty()) { "select needs at least one field" }
        this.fields = fields.map(::Path)
    }

    /** Which documents match every condition written in [condition]; a block that writes none matches all. */
    public fun where(condition: Condition) {
        check(!hasWhere) { "where is already set" }
        hasWhere = true
        this.condition = whereOrNull(condition)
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

internal fun query(block: QueryBlock): Query = QueryScope().apply(block).build()

/** [block] limited to its first document; a `limit` in it fails as set twice. */
internal fun firstQuery(block: QueryBlock): Query = query {
    limit(1)
    block()
}

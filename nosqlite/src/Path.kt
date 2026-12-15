package io.github.nailkhaf.nosqlite

/**
 * A field inside documents, as the JSON keys leading to it: `"age"`, or `"name.last"` for a nested object.
 * The keys are the ones stored, so a property renamed with `@SerialName` goes by its serial name.
 */
public open class Path internal constructor(internal val field: String) {
    // Paths are spelled out in the SQL text, since expression indexes only match a literal path.
    init {
        require(field.split('.').all { it.matches(Identifier) }) { "Invalid field '$field': keys must be identifiers" }
    }

    /** The SQL value at this path, `->>` so it compares, orders and indexes as an SQL value. */
    internal open val sql: String
        get() = "data ->> '$jsonPath'"

    override fun toString(): String = field
}

/**
 * A field holding a time, an ISO 8601 text such as an [kotlin.time.Instant] stores: `time("due")` in an index's
 * keys, in `where` and in `orderBy`. It indexes, compares and sorts by time there, to the millisecond, however many
 * fraction digits each value has. Without `time()` the field is text.
 */
public class TimePath internal constructor(field: String) : Path(field) {
    override val sql: String
        get() = timeOf(super.sql)
}

/** How well a document matches a search, FTS5's `rank`: lower is better. Only a search's reads have it. */
internal object Rank : Path("rank") {
    override val sql: String = "rank"
}

/** The SQLite JSON path: `$.a.b`. */
internal val Path.jsonPath: String
    get() = "$.$field"

/** The time an ISO 8601 text [sql] expression holds, in seconds to the millisecond; null when it holds none. */
internal fun timeOf(sql: String): String = "unixepoch($sql, 'subsec')"

internal val Identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

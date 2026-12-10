package io.github.nailkhaf.nosqlite

/**
 * A field inside documents, as the JSON keys leading to it: `"age"`, or `"name.last"` for a nested object.
 * The keys are the ones stored, so a property renamed with `@SerialName` goes by its serial name.
 */
public open class Path internal constructor(internal val field: String) {
    internal val names: List<String> = field.split('.')

    // Paths are spelled out in the SQL text, since expression indexes only match a literal path.
    init {
        require(names.all { it.matches(Identifier) }) { "Invalid field '$field': keys must be identifiers" }
    }

    /** The SQL value at this path, `->>` so it compares, orders and indexes as an SQL value. */
    internal open val sql: String
        get() = "data ->> '$jsonPath'"

    /** The SQL of a [value] this path is compared with: the value as it is. */
    internal open fun compared(value: String): String = value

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

    /** [timeOf] the value, so SQLite reads both sides of a comparison the same way. */
    override fun compared(value: String): String = timeOf(value)
}

/** The SQLite JSON path: `$.a.b`. */
internal val Path.jsonPath: String
    get() = "$.$field"

/** The time an ISO 8601 text [sql] expression holds, in seconds to the millisecond; null when it holds none. */
private fun timeOf(sql: String): String = "unixepoch($sql, 'subsec')"

internal val Identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

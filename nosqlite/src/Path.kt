package io.github.nailkhaf.nosqlite

/**
 * A field inside documents, as the JSON keys leading to it: `"age"`, or `"name.last"` for a nested object.
 * The keys are the ones stored, so a property renamed with `@SerialName` goes by its serial name. A [time] path was
 * marked with `time("due")` where it was written.
 */
internal class Path(val field: String, val time: Boolean = false) {
    val names: List<String> = field.split('.')

    // Paths are spelled out in the SQL text, since expression indexes only match a literal path.
    init {
        require(names.all { it.matches(Identifier) }) { "Invalid field '$field': keys must be identifiers" }
    }

    override fun toString(): String = field
}

/**
 * A field marked as holding a time, `time("createdAt")` in `where` or `orderBy`: it compares and sorts by time there,
 * as a field marked in an index does everywhere.
 */
public class TimeField internal constructor(internal val path: Path) {
    override fun toString(): String = "time($path)"
}

/** The SQLite JSON path: `$.a.b`. */
internal val Path.jsonPath: String
    get() = "$.$field"

/** The SQL value at this path, `->>` so it compares, orders and indexes as an SQL value. */
internal val Path.sql: String
    get() = "data ->> '$jsonPath'"

/** Whether this path holds a time: marked where it was written, or by the collection's [times]. */
internal fun Path.isTime(times: Set<String>): Boolean = time || field in times

/** [sql], or for a time the seconds SQLite reads from the text, to the millisecond: [timeOf] the value. */
internal fun Path.sql(times: Set<String>): String = if (isTime(times)) timeOf(sql) else sql

/** The time an ISO 8601 text [sql] expression holds, in seconds to the millisecond; null when it holds none. */
internal fun timeOf(sql: String): String = "unixepoch($sql, 'subsec')"

internal val Identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

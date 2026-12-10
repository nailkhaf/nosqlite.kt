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

/**
 * The SQL value at this path, `->>` so it compares, orders and indexes as an SQL value; for a [Path.time] the seconds
 * SQLite reads from its text: [timeOf] the value.
 */
internal val Path.sql: String
    get() = "data ->> '$jsonPath'".let { if (time) timeOf(it) else it }

/** This path, as a time when [times] names it. */
internal fun Path.marked(times: Set<String>): Path = if (!time && field in times) Path(field, time = true) else this

/** The time an ISO 8601 text [sql] expression holds, in seconds to the millisecond; null when it holds none. */
internal fun timeOf(sql: String): String = "unixepoch($sql, 'subsec')"

internal val Identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

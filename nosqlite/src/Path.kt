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
 * A field marked as holding a time, an ISO 8601 text such as an [kotlin.time.Instant] stores: `time("due")` in an
 * index, in `where` and in `orderBy`. It indexes, compares and sorts by time there, to the millisecond, however many
 * fraction digits each value has. Without the mark the field is text.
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

/** The time an ISO 8601 text [sql] expression holds, in seconds to the millisecond; null when it holds none. */
internal fun timeOf(sql: String): String = "unixepoch($sql, 'subsec')"

internal val Identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

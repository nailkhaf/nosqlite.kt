package io.github.nailkhaf.nosqlite

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.jvm.JvmName
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A filter on documents, built in [WhereScope]. */
public sealed class Where {
    internal class Compare(val path: Path, val comparison: Comparison, val value: SqlValue) : Where()
    internal class In(val path: Path, val values: List<SqlValue>) : Where()
    internal class IsNull(val path: Path) : Where()
    internal class IsNotNull(val path: Path) : Where()
    internal class Contains(val path: Path, val values: List<SqlValue>) : Where()
    internal class ContainsAny(val path: Path, val values: List<SqlValue>) : Where()
    internal class And(val left: Where, val right: Where) : Where()
    internal class Or(val left: Where, val right: Where) : Where()
    internal class Not(val condition: Where) : Where()

    override fun toString(): String = render(inline = true).sql
}

/** A filter built in [WhereScope]: `{ "age" gte 18 }`. Every condition written in the block applies. */
public typealias Condition = WhereScope.() -> Unit

/** Marks the query builders, so an outer builder's functions don't leak into an inner block. */
@DslMarker
public annotation class QueryDsl

/**
 * Builds a [Where] on fields named by their JSON keys, compared with [String], [Int], [Long], finite [Double],
 * [Boolean], [Uuid] and [Instant] values. [Float] has no overload, since `toDouble()` isn't exact. Other types are
 * compared as they are stored, so an enum as its serial name. `eq null` finds a null or missing field, `neq null` a
 * present one:
 * ```
 * "age" gte 18
 * "name.last" eq "Lovelace"
 * or { "role" eq "member"; "tags" contains "kotlin" }
 * ```
 * Every condition written in the block applies: they are joined by `and`, in the order written. `or { }` and
 * `and { }` group the conditions written in them, and infix `and`, `or` and [not] combine two conditions in place:
 * `("age" lt 18) or ("age" gt 65)`. A condition kept in a `val` and used nowhere still applies.
 *
 * An array field is tested with `contains` (one element), `containsAll` (every one of a list) and `containsAny`
 * (any of a list).
 *
 * A field holding a time compares by time when an index of the collection marks it with `time("due")`, or when the
 * condition does: `time("createdAt") gte weekAgo`. Otherwise an [Instant] compares as its text, as a [Uuid] does.
 */
@QueryDsl
public class WhereScope internal constructor(private val parent: WhereScope? = null) {
    private val conditions = mutableListOf<Where>()

    /** The field equals [value]; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: String?): Where = equal(this, value?.let(SqlValue::Text))

    /** The field equals [value]; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: Long?): Where = equal(this, value?.sqlInteger)

    /** The field equals [value]; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: Int?): Where = equal(this, value?.toLong()?.sqlInteger)

    /** The field equals [value]; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: Double?): Where = equal(this, value?.sqlReal)

    /** The field equals [value], comparing booleans as 1 and 0; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: Boolean?): Where = equal(this, value?.sqlInteger)

    /** The field equals [value], compared as [Uuid.toString]; a null [value] means the field is null or missing. */
    public infix fun String.eq(value: Uuid?): Where = equal(this, value?.sqlText)

    /** The field equals [value], as [Instant.toString] unless marked a time; a null [value] means null or missing. */
    public infix fun String.eq(value: Instant?): Where = equal(this, value?.sqlText)

    /** The field is null or missing: `"deletedAt" eq null`. */
    public infix fun String.eq(@Suppress("unused") value: Nothing?): Where = equal(this, null)

    /** The field is present and not [value]; a null [value] means present and not null. */
    public infix fun String.neq(value: String?): Where = notEqual(this, value?.let(SqlValue::Text))

    /** The field is present and not [value]; a null [value] means present and not null. */
    public infix fun String.neq(value: Long?): Where = notEqual(this, value?.sqlInteger)

    /** The field is present and not [value]; a null [value] means present and not null. */
    public infix fun String.neq(value: Int?): Where = notEqual(this, value?.toLong()?.sqlInteger)

    /** The field is present and not [value]; a null [value] means present and not null. */
    public infix fun String.neq(value: Double?): Where = notEqual(this, value?.sqlReal)

    /** The field is present and not [value] (booleans as 1 and 0); a null [value] means present and not null. */
    public infix fun String.neq(value: Boolean?): Where = notEqual(this, value?.sqlInteger)

    /** The field is present and not [value], compared as [Uuid.toString]; a null [value] means present and not null. */
    public infix fun String.neq(value: Uuid?): Where = notEqual(this, value?.sqlText)

    /** The field is present and not [value], compared as [Instant.toString] unless marked a time; null as for `eq`. */
    public infix fun String.neq(value: Instant?): Where = notEqual(this, value?.sqlText)

    /** The field is present and not null: `"deletedAt" neq null`. */
    public infix fun String.neq(@Suppress("unused") value: Nothing?): Where = notEqual(this, null)

    /** The field is greater than [value]. */
    public infix fun String.gt(value: String): Where = compare(this, Comparison.Gt, SqlValue.Text(value))

    /** The field is greater than [value]. */
    public infix fun String.gt(value: Long): Where = compare(this, Comparison.Gt, value.sqlInteger)

    /** The field is greater than [value]. */
    public infix fun String.gt(value: Int): Where = compare(this, Comparison.Gt, value.toLong().sqlInteger)

    /** The field is greater than [value]. */
    public infix fun String.gt(value: Double): Where = compare(this, Comparison.Gt, value.sqlReal)

    /** The field is greater than [value], compared as [Uuid.toString]. */
    public infix fun String.gt(value: Uuid): Where = compare(this, Comparison.Gt, value.sqlText)

    /** The field is greater than [value], compared as [Instant.toString] unless marked a time. */
    public infix fun String.gt(value: Instant): Where = compare(this, Comparison.Gt, value.sqlText)

    /** The field is at least [value]. */
    public infix fun String.gte(value: String): Where = compare(this, Comparison.Gte, SqlValue.Text(value))

    /** The field is at least [value]. */
    public infix fun String.gte(value: Long): Where = compare(this, Comparison.Gte, value.sqlInteger)

    /** The field is at least [value]. */
    public infix fun String.gte(value: Int): Where = compare(this, Comparison.Gte, value.toLong().sqlInteger)

    /** The field is at least [value]. */
    public infix fun String.gte(value: Double): Where = compare(this, Comparison.Gte, value.sqlReal)

    /** The field is at least [value], compared as [Uuid.toString]. */
    public infix fun String.gte(value: Uuid): Where = compare(this, Comparison.Gte, value.sqlText)

    /** The field is at least [value], compared as [Instant.toString] unless marked a time. */
    public infix fun String.gte(value: Instant): Where = compare(this, Comparison.Gte, value.sqlText)

    /** The field is less than [value]. */
    public infix fun String.lt(value: String): Where = compare(this, Comparison.Lt, SqlValue.Text(value))

    /** The field is less than [value]. */
    public infix fun String.lt(value: Long): Where = compare(this, Comparison.Lt, value.sqlInteger)

    /** The field is less than [value]. */
    public infix fun String.lt(value: Int): Where = compare(this, Comparison.Lt, value.toLong().sqlInteger)

    /** The field is less than [value]. */
    public infix fun String.lt(value: Double): Where = compare(this, Comparison.Lt, value.sqlReal)

    /** The field is less than [value], compared as [Uuid.toString]. */
    public infix fun String.lt(value: Uuid): Where = compare(this, Comparison.Lt, value.sqlText)

    /** The field is less than [value], compared as [Instant.toString] unless marked a time. */
    public infix fun String.lt(value: Instant): Where = compare(this, Comparison.Lt, value.sqlText)

    /** The field is at most [value]. */
    public infix fun String.lte(value: String): Where = compare(this, Comparison.Lte, SqlValue.Text(value))

    /** The field is at most [value]. */
    public infix fun String.lte(value: Long): Where = compare(this, Comparison.Lte, value.sqlInteger)

    /** The field is at most [value]. */
    public infix fun String.lte(value: Int): Where = compare(this, Comparison.Lte, value.toLong().sqlInteger)

    /** The field is at most [value]. */
    public infix fun String.lte(value: Double): Where = compare(this, Comparison.Lte, value.sqlReal)

    /** The field is at most [value], compared as [Uuid.toString]. */
    public infix fun String.lte(value: Uuid): Where = compare(this, Comparison.Lte, value.sqlText)

    /** The field is at most [value], compared as [Instant.toString] unless marked a time. */
    public infix fun String.lte(value: Instant): Where = compare(this, Comparison.Lte, value.sqlText)

    /** The field equals one of [values]; none matches nothing. */
    @JvmName("isInText")
    public infix fun String.isIn(values: Iterable<String>): Where =
        oneOf(this, values.map(SqlValue::Text))

    /** The field equals one of [values]; none matches nothing. A `List<Int>` needs `map(Int::toLong)`. */
    @JvmName("isInLong")
    public infix fun String.isIn(values: Iterable<Long>): Where =
        oneOf(this, values.map { it.sqlInteger })

    /** The field equals one of [values]; none matches nothing. */
    @JvmName("isInDouble")
    public infix fun String.isIn(values: Iterable<Double>): Where =
        oneOf(this, values.map { it.sqlReal })

    /** The field equals one of [values], comparing booleans as 1 and 0; none matches nothing. */
    @JvmName("isInBoolean")
    public infix fun String.isIn(values: Iterable<Boolean>): Where =
        oneOf(this, values.map { it.sqlInteger })

    /** The field equals one of [values], compared as [Uuid.toString]; none matches nothing. */
    @JvmName("isInUuid")
    public infix fun String.isIn(values: Iterable<Uuid>): Where =
        oneOf(this, values.map { it.sqlText })

    /** The field equals one of [values], compared as [Instant.toString] unless marked a time; none matches nothing. */
    @JvmName("isInInstant")
    public infix fun String.isIn(values: Iterable<Instant>): Where =
        oneOf(this, values.map { it.sqlText })

    /** The array field has an element equal to [value]. */
    public infix fun String.contains(value: String): Where = allOf(this, listOf(SqlValue.Text(value)))

    /** The array field has an element equal to [value]. */
    public infix fun String.contains(value: Long): Where = allOf(this, listOf(value.sqlInteger))

    /** The array field has an element equal to [value]. */
    public infix fun String.contains(value: Int): Where = allOf(this, listOf(value.toLong().sqlInteger))

    /** The array field has an element equal to [value]. */
    public infix fun String.contains(value: Double): Where = allOf(this, listOf(value.sqlReal))

    /** The array field has an element equal to [value], comparing booleans as 1 and 0. */
    public infix fun String.contains(value: Boolean): Where = allOf(this, listOf(value.sqlInteger))

    /** The array field has an element equal to [value], compared as [Uuid.toString]. */
    public infix fun String.contains(value: Uuid): Where = allOf(this, listOf(value.sqlText))

    /** The array field has every one of [values]; none matches everything. */
    @JvmName("containsAllText")
    public infix fun String.containsAll(values: Iterable<String>): Where =
        allOf(this, values.map(SqlValue::Text))

    /** The array field has every one of [values]; none matches everything. A `List<Int>` needs `map(Int::toLong)`. */
    @JvmName("containsAllLong")
    public infix fun String.containsAll(values: Iterable<Long>): Where =
        allOf(this, values.map { it.sqlInteger })

    /** The array field has every one of [values]; none matches everything. */
    @JvmName("containsAllDouble")
    public infix fun String.containsAll(values: Iterable<Double>): Where =
        allOf(this, values.map { it.sqlReal })

    /** The array field has every one of [values], comparing booleans as 1 and 0; none matches everything. */
    @JvmName("containsAllBoolean")
    public infix fun String.containsAll(values: Iterable<Boolean>): Where =
        allOf(this, values.map { it.sqlInteger })

    /** The array field has every one of [values], compared as [Uuid.toString]; none matches everything. */
    @JvmName("containsAllUuid")
    public infix fun String.containsAll(values: Iterable<Uuid>): Where =
        allOf(this, values.map { it.sqlText })

    /** The array field has at least one of [values]; none matches nothing. */
    @JvmName("containsAnyText")
    public infix fun String.containsAny(values: Iterable<String>): Where =
        anyOf(this, values.map(SqlValue::Text))

    /** The array field has at least one of [values]; none matches nothing. A `List<Int>` needs `map(Int::toLong)`. */
    @JvmName("containsAnyLong")
    public infix fun String.containsAny(values: Iterable<Long>): Where =
        anyOf(this, values.map { it.sqlInteger })

    /** The array field has at least one of [values]; none matches nothing. */
    @JvmName("containsAnyDouble")
    public infix fun String.containsAny(values: Iterable<Double>): Where =
        anyOf(this, values.map { it.sqlReal })

    /** The array field has at least one of [values], comparing booleans as 1 and 0; none matches nothing. */
    @JvmName("containsAnyBoolean")
    public infix fun String.containsAny(values: Iterable<Boolean>): Where =
        anyOf(this, values.map { it.sqlInteger })

    /** The array field has at least one of [values], compared as [Uuid.toString]; none matches nothing. */
    @JvmName("containsAnyUuid")
    public infix fun String.containsAny(values: Iterable<Uuid>): Where =
        anyOf(this, values.map { it.sqlText })

    /** The text field matches [pattern]: `%` is any run of characters, `_` any one; ASCII letters ignore case. */
    public infix fun String.like(pattern: String): Where = compare(this, Comparison.Like, SqlValue.Text(pattern))

    /** [field] marked as holding a time, for this condition: `time("createdAt") gte weekAgo`. */
    public fun time(field: String): TimeField = TimeField(Path(field, time = true))

    /** The time equals [value], to the millisecond; a null [value] means the field is null or missing. */
    public infix fun TimeField.eq(value: Instant?): Where = equal(path, value?.sqlText)

    /** The time is present and not [value], to the millisecond; a null [value] means present and not null. */
    public infix fun TimeField.neq(value: Instant?): Where = notEqual(path, value?.sqlText)

    /** The time is after [value]. */
    public infix fun TimeField.gt(value: Instant): Where = compare(path, Comparison.Gt, value.sqlText)

    /** The time is [value] or after. */
    public infix fun TimeField.gte(value: Instant): Where = compare(path, Comparison.Gte, value.sqlText)

    /** The time is before [value]. */
    public infix fun TimeField.lt(value: Instant): Where = compare(path, Comparison.Lt, value.sqlText)

    /** The time is [value] or before. */
    public infix fun TimeField.lte(value: Instant): Where = compare(path, Comparison.Lte, value.sqlText)

    /** The time equals one of [values], to the millisecond; none matches nothing. */
    public infix fun TimeField.isIn(values: Iterable<Instant>): Where = oneOf(path, values.map { it.sqlText })

    /** Both conditions hold. */
    public infix fun Where.and(other: Where): Where = combine(this, other, Where::And)

    /** Either condition holds. */
    public infix fun Where.or(other: Where): Where = combine(this, other, Where::Or)

    /** [condition] does not hold. */
    public fun not(condition: Where): Where {
        use(condition)
        return add(Where.Not(condition))
    }

    /** Every condition written in [conditions] holds; as one condition here. */
    public fun and(conditions: Condition): Where = add(group("and", conditions, Where::And))

    /** At least one condition written in [conditions] holds; as one condition here. */
    public fun or(conditions: Condition): Where = add(group("or", conditions, Where::Or))

    /** The conditions written in this scope and not yet part of another, joined by [join]; null when there are none. */
    internal fun build(join: (Where, Where) -> Where = Where::And): Where? = conditions.reduceOrNull(join)

    private fun group(name: String, block: Condition, join: (Where, Where) -> Where): Where =
        requireNotNull(WhereScope(parent = this).apply(block).build(join)) { "$name { } needs at least one condition" }

    private fun combine(left: Where, right: Where, join: (Where, Where) -> Where): Where {
        use(left)
        use(right)
        return add(join(left, right))
    }

    private fun <W : Where> add(condition: W): W {
        conditions += condition
        return condition
    }

    // An operand may have been written in an enclosing block.
    private fun use(condition: Where) {
        if (!conditions.remove(condition)) parent?.use(condition)
    }

    private fun compare(field: String, comparison: Comparison, value: SqlValue): Where =
        compare(Path(field), comparison, value)

    private fun compare(path: Path, comparison: Comparison, value: SqlValue): Where =
        add(Where.Compare(path, comparison, value))

    private fun equal(field: String, value: SqlValue?): Where = equal(Path(field), value)

    private fun equal(path: Path, value: SqlValue?): Where =
        if (value == null) add(Where.IsNull(path)) else compare(path, Comparison.Eq, value)

    private fun notEqual(field: String, value: SqlValue?): Where = notEqual(Path(field), value)

    private fun notEqual(path: Path, value: SqlValue?): Where =
        if (value == null) add(Where.IsNotNull(path)) else compare(path, Comparison.Neq, value)

    private fun oneOf(field: String, values: List<SqlValue>): Where = oneOf(Path(field), values)

    private fun oneOf(path: Path, values: List<SqlValue>): Where = add(Where.In(path, values))

    private fun allOf(field: String, values: List<SqlValue>): Where = add(Where.Contains(Path(field), values))

    private fun anyOf(field: String, values: List<SqlValue>): Where = add(Where.ContainsAny(Path(field), values))
}

internal enum class Comparison(val sql: String) {
    Eq("="), Neq("!="), Gt(">"), Gte(">="), Lt("<"), Lte("<="), Like("LIKE"),
}

/** The conditions [block] writes, joined by `and`; null when it writes none. */
internal fun whereOrNull(block: Condition): Where? = WhereScope().apply(block).build()

/** Both conditions joined with `and`; a missing one leaves the other. */
internal fun combine(first: Where?, second: Where?): Where? = when {
    first == null -> second
    second == null -> first
    else -> Where.And(first, second)
}

/** As [whereOrNull], for a block that must write a condition. */
internal fun where(block: Condition): Where =
    requireNotNull(whereOrNull(block)) { "This block needs at least one condition" }

/** As [where], with [instead] saying in the error what to write when the block has no condition. */
internal fun where(block: Condition, instead: String): Where =
    requireNotNull(whereOrNull(block)) { "This block needs at least one condition; $instead" }

/** A finite [Double] as a SQL real; `NaN` and infinities are rejected. */
internal val Double.sqlReal: SqlValue
    get() {
        require(isFinite()) { "Unsupported number: $this, SQLite has no NaN or infinity" }
        return SqlValue.Real(this)
    }

private val Long.sqlInteger: SqlValue get() = SqlValue.Integer(this)

private val Boolean.sqlInteger: SqlValue get() = SqlValue.Integer(if (this) 1 else 0)

private val Uuid.sqlText: SqlValue get() = SqlValue.Text(toString())

private val Instant.sqlText: SqlValue get() = SqlValue.Text(toString())

private val List<SqlValue>.jsonArray: SqlValue
    get() = SqlValue.Text(
        JsonArray(
            map {
                when (it) {
                    is SqlValue.Text -> JsonPrimitive(it.value)
                    is SqlValue.Integer -> JsonPrimitive(it.value)
                    is SqlValue.Real -> JsonPrimitive(it.value)
                    SqlValue.Null -> JsonNull
                }
            },
        ).toString(),
    )

/** This condition with the fields [times] names marked as times. */
internal fun Where.marked(times: Set<String>): Where = when (this) {
    is Where.Compare -> Where.Compare(path.marked(times), comparison, value)
    is Where.In -> Where.In(path.marked(times), values)
    is Where.IsNull -> Where.IsNull(path.marked(times))
    is Where.IsNotNull -> Where.IsNotNull(path.marked(times))
    is Where.Contains, is Where.ContainsAny -> this
    is Where.And -> Where.And(left.marked(times), right.marked(times))
    is Where.Or -> Where.Or(left.marked(times), right.marked(times))
    is Where.Not -> Where.Not(condition.marked(times))
}

/**
 * The condition as SQL; with [inline] its values are literals instead of parameters. A [Path.time] compares with
 * [timeOf] each value, so SQLite reads both sides the same way.
 */
internal fun Where.render(inline: Boolean = false): Fragment {
    fun value(value: SqlValue): Fragment = if (inline) Fragment(value.literal) else Fragment("?", listOf(value))

    fun value(path: Path, value: SqlValue): Fragment =
        value(value).let { if (path.time) it.copy(sql = timeOf(it.sql)) else it }

    return when (this) {
        is Where.Compare -> Fragment("${path.sql} ${comparison.sql} ") + value(path, value)

        is Where.In -> {
            val element = if (path.time) timeOf("value") else "value"
            when {
                values.isEmpty() -> Fragment("0 = 1")
                inline -> values.map { value(path, it) }
                    .joinToFragment(", ", prefix = "${path.sql} IN (", postfix = ")")
                // One parameter however many values, so SQLite's limit on parameters never applies.
                else -> Fragment("${path.sql} IN (SELECT $element FROM json_each(?))", listOf(values.jsonArray))
            }
        }

        is Where.IsNull -> Fragment("${path.sql} IS NULL")

        is Where.IsNotNull -> Fragment("${path.sql} IS NOT NULL")

        is Where.Contains -> {
            val elements = values.map {
                Fragment("EXISTS (SELECT 1 FROM json_each(data, '${path.jsonPath}') WHERE value = ") + value(it) + ")"
            }
            when (elements.size) {
                0 -> Fragment("1 = 1")
                1 -> elements.single()
                else -> elements.joinToFragment(" AND ", prefix = "(", postfix = ")")
            }
        }

        is Where.ContainsAny -> {
            val element = "EXISTS (SELECT 1 FROM json_each(data, '${path.jsonPath}') WHERE value IN ("
            when {
                values.isEmpty() -> Fragment("0 = 1")
                inline -> values.map(::value).joinToFragment(", ", prefix = element, postfix = "))")
                // One parameter however many values, as for isIn.
                else -> Fragment("${element}SELECT value FROM json_each(?)))", listOf(values.jsonArray))
            }
        }

        is Where.And -> Fragment("(") + left.render(inline) + " AND " + right.render(inline) + ")"

        is Where.Or -> Fragment("(") + left.render(inline) + " OR " + right.render(inline) + ")"

        is Where.Not -> Fragment("NOT (") + condition.render(inline) + ")"
    }
}

package io.github.nailkhaf.nosqlite

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.uuid.Uuid

/**
 * Documents addressed in one collection: through an index and a condition, [Many], or by id, [Id].
 * ```
 * Users.byId(ada).get<User>()
 * Users.byAge { "age" eq 36 }.list<User> { orderBy { "name.last".asc } }
 * Users.byName { "name.last" eq "Lovelace" }.count()
 * Users.byName { }.list<User>()
 * ```
 */
public sealed class Lookup(internal val collection: Collection) {
    internal abstract val condition: Where?

    /**
     * The documents of an index that a condition matches, made by calling the index: any number of documents, with
     * an empty block every indexed document. Reads without `orderBy` follow the index's keys.
     */
    public class Many internal constructor(
        internal val index: Index,
        internal val where: Where?,
        internal val reversed: Boolean = false,
    ) : Lookup(index.collection) {
        // A partial index's own condition is part of every lookup, so only the documents it indexes match.
        override val condition: Where? = combine(where, index.where)

        override fun toString(): String {
            val base = if (where == null) "$index" else "$index: $where"
            return if (reversed) "$base reversed" else base
        }
    }

    /** The document whose id is [value]; there is at most one. Its `id` field stores [Uuid.toString]. */
    public class Id internal constructor(collection: Collection, public val value: Uuid) : Lookup(collection) {
        override val condition: Where = idCondition(value)

        override fun toString(): String = "${collection.name} id $value"
    }
}

/** The documents found that [query] selects, as [T]; its condition, if any, must hold as well. */
context(_: ReadScope)
public suspend inline fun <reified T> Lookup.Many.list(noinline query: QueryBlock = {}): List<T> =
    list(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Lookup.Many.list(serializer: KSerializer<T>, query: QueryBlock = {}): List<T> =
    collection.list(serializer, withCondition(query(query)))

/** The first document found that [query] selects, as [T], or null when there is none. [query] cannot set a `limit`. */
context(_: ReadScope)
public suspend inline fun <reified T> Lookup.Many.firstOrNull(noinline query: QueryBlock = {}): T? =
    firstOrNull(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Lookup.Many.firstOrNull(serializer: KSerializer<T>, query: QueryBlock = {}): T? =
    collection.list(serializer, withCondition(firstQuery(query))).firstOrNull()

/**
 * [query] restricted to the documents found, defaulting `orderBy` to the index's keys (or their reverse) when none is
 * set. The leading keys a condition fixes with `eq` are left out: SQLite walks the index in order for the remaining
 * keys, but sorts in a temp B-tree when a fixed key is named in `ORDER BY`.
 */
internal fun Lookup.Many.withCondition(query: Query): Query {
    val condition = combine(condition, query.condition)
    return query.copy(
        condition = condition,
        orderBy = query.orderBy.ifEmpty {
            val fixed = condition?.fixedFields().orEmpty()
            val keys = index.keys.dropWhile { it.path.field in fixed }
            if (reversed) keys.map { Order(it.path, descending = !it.descending) } else keys
        },
    )
}

/** The fields this condition holds to one value: those compared with `eq` at its top level or under `and`. */
private fun Where.fixedFields(): Set<String> = when (this) {
    is Where.Compare -> if (comparison == Comparison.Eq) setOf(path.field) else emptySet()
    is Where.IsNull -> setOf(path.field)
    is Where.And -> left.fixedFields() + right.fixedFields()
    else -> emptySet()
}

/** How many documents are found; with [condition], how many of them match it as well. */
context(_: ReadScope)
public suspend fun Lookup.Many.count(condition: Condition? = null): Long =
    collection.count(combine(this.condition, condition?.let(::whereOrNull)))

/** Whether any document is found; with [condition], whether any of them matches it as well. */
context(_: ReadScope)
public suspend fun Lookup.Many.exists(condition: Condition? = null): Boolean =
    collection.exists(combine(this.condition, condition?.let(::whereOrNull)))

/**
 * Runs [block] with a [Sequence] of the documents found that [query] selects, as [Collection.useSequence] does: one
 * row at a time from an open cursor, walked once, inside [block] only.
 */
context(_: ReadScope)
public suspend inline fun <reified T> Lookup.Many.useSequence(
    noinline query: QueryBlock = {},
    noinline block: suspend (Sequence<T>) -> Unit,
): Unit = useSequence(serializer(), query, block)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Lookup.Many.useSequence(
    serializer: KSerializer<T>,
    query: QueryBlock = {},
    block: suspend (Sequence<T>) -> Unit,
): Unit = collection.useSequence(serializer, withCondition(query(query)), block)

/**
 * Updates the documents found with [value], as `update` does, every indexed document for an empty block; the result
 * is how many were updated.
 */
context(_: WriteScope)
public suspend inline fun <reified T> Lookup.Many.update(value: T, merge: Boolean = true): Int =
    update(serializer(), value, merge)

/** As the reified overload, with an explicit [serializer]. */
context(_: WriteScope)
public suspend fun <T> Lookup.Many.update(serializer: KSerializer<T>, value: T, merge: Boolean = true): Int =
    collection.update(serializer, value, merge, condition)

/** Deletes the documents found, every indexed document for an empty block; the result is how many were deleted. */
context(_: WriteScope)
public suspend fun Lookup.Many.delete(): Int = collection.delete(condition)

internal fun idCondition(value: Uuid): Where =
    Where.Compare(Path(ID), Comparison.Eq, SqlValue.Text(value.toString()))

/** The document as [T], `null` when there is none. */
context(_: ReadScope)
public suspend inline fun <reified T> Lookup.Id.get(): T? = get(serializer<T>())

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Lookup.Id.get(serializer: KSerializer<T>): T? =
    collection.list(serializer, Query(condition, emptyList(), limit = 1, offset = 0)).firstOrNull()

/** Whether a document with this id exists. */
context(_: ReadScope)
public suspend fun Lookup.Id.exists(): Boolean = collection.exists(condition)

/**
 * Updates the document with [value], as `update` does: a merge patch with [merge], the whole document without it, and
 * then [value] must carry the same id. The result is whether there was one.
 */
context(_: WriteScope)
public suspend inline fun <reified T> Lookup.Id.update(value: T, merge: Boolean = true): Boolean =
    update(serializer(), value, merge)

/** As the reified overload, with an explicit [serializer]. */
context(_: WriteScope)
public suspend fun <T> Lookup.Id.update(serializer: KSerializer<T>, value: T, merge: Boolean = true): Boolean =
    collection.update(serializer, value, merge, condition) > 0

/** Deletes the document; the result is whether there was one. */
context(_: WriteScope)
public suspend fun Lookup.Id.delete(): Boolean = collection.delete(condition) > 0

private fun combine(first: Where?, second: Where?): Where? = when {
    first == null -> second
    second == null -> first
    else -> Where.And(first, second)
}

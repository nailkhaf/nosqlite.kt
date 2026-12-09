package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * The documents [query] selects as a [Sequence] that reads one row at a time from an open cursor, so a large result
 * never sits in memory at once. It is walked once, inside the `read { }` or `write { }` that made it, and other
 * queries can run between its documents. Its cursor stays open until it is read to the end or the transaction ends.
 */
context(_: ReadScope)
public suspend inline fun <reified T> Collection.sequence(noinline query: QueryBlock = {}): Sequence<T> =
    sequence(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Collection.sequence(serializer: KSerializer<T>, query: QueryBlock = {}): Sequence<T> =
    sequence(serializer, query(query))

context(scope: ReadScope)
internal suspend fun <T> Collection.sequence(serializer: KSerializer<T>, query: Query): Sequence<T> {
    val select = Queries.selectSql(name, query)
    val job = currentCoroutineContext()[Job]
    val cursors = scope.cursors ?: mutableListOf<SQLiteStatement>().also { scope.cursors = it }
    // A statement of its own, not a cached one: it stays open between rows, until the last row or the transaction's
    // end, whichever comes first.
    val statement = mapErrors(name) { scope.connection.prepare(select.sql) }
    cursors += statement
    statement.bind(select.params)
    // Spelled out, since inside a Collection a bare `sequence { }` is the function above.
    return kotlin.sequences.sequence {
        while (true) {
            check(!scope.ended) { "A sequence can only be read inside the read or write that made it" }
            job?.ensureActive()
            if (!mapErrors(name) { statement.step() }) break
            yield(decode(name, serializer, statement))
        }
        statement.close()
        cursors -= statement
    }.constrainOnce()
}

/**
 * The documents [query] selects as a cold [Flow] that reads one row at a time from an open cursor, like [sequence],
 * for when the operators between the rows have to suspend. Each collection runs the query again; it has to run
 * inside the `read { }` or `write { }` that made the flow, in its coroutine, so `flowOn` and `buffer` don't fit.
 * The cursor closes when the collection ends, early or not.
 */
context(_: ReadScope)
public inline fun <reified T> Collection.stream(noinline query: QueryBlock = {}): Flow<T> = stream(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public fun <T> Collection.stream(serializer: KSerializer<T>, query: QueryBlock = {}): Flow<T> =
    stream(serializer, query(query))

context(scope: ReadScope)
internal fun <T> Collection.stream(serializer: KSerializer<T>, query: Query): Flow<T> {
    val select = Queries.selectSql(name, query)
    return flow {
        check(scope.isCurrent()) { "A stream can only be collected inside the read or write that made it" }
        // Connection.statement keeps the statement out of the cache while it is collected, so the collector can run
        // queries, this one too, and closes it when the collection stops early.
        mapErrors(name) {
            scope.connection.statement(select.sql) { statement ->
                statement.bind(select.params)
                while (statement.step()) emit(decode(name, serializer, statement))
            }
        }
    }
}

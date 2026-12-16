package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * The documents [query] selects as a cold [Flow] that reads one row at a time from an open cursor, so a large result
 * never sits in memory at once. Each collection runs the query again, and its collector can run other queries
 * between documents. It has to be collected inside the `read { }` or `write { }` that made it, in its coroutine, so
 * `flowOn` and `buffer` don't fit. The cursor closes when the collection ends, early or not.
 */
context(_: ReadScope)
public inline fun <reified T> Collection.stream(noinline query: QueryBlock = {}): Flow<T> = stream(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public fun <T> Collection.stream(serializer: KSerializer<T>, query: QueryBlock = {}): Flow<T> =
    stream(serializer, query(query))

context(_: ReadScope)
internal fun <T> Collection.stream(serializer: KSerializer<T>, query: Query): Flow<T> =
    stream(serializer, Queries.selectSql(name, query))

/** The documents [select] reads, as [T], one row at a time: a `SELECT` of this collection's documents. */
context(scope: ReadScope)
internal fun <T> Collection.stream(serializer: KSerializer<T>, select: Fragment): Flow<T> = flow {
    check(scope.isCurrent()) { "A stream can only be collected inside the read or write that made it" }
    scope.read += name
    // Connection.statement keeps the statement out of the cache while it is collected, so the collector can run
    // queries, this one too, and closes it when the collection stops early.
    mapErrors(name) {
        scope.connection.statement(select.sql) { statement ->
            statement.bind(select.params)
            while (statement.step()) emit(decode(name, serializer, statement))
        }
    }
}

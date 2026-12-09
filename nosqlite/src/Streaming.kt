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
    val cursor = mapErrors(name) { select.open() }
    // Spelled out, since inside a Collection a bare `sequence { }` is the function above.
    return kotlin.sequences.sequence {
        while (true) {
            check(!scope.ended) { "A sequence can only be read inside the read or write that made it" }
            job?.ensureActive()
            if (!mapErrors(name) { cursor.step() }) break
            yield(decode(name, serializer, cursor.row))
        }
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

/**
 * The statement one [sequence] steps through. It stays out of the statement cache, so other queries can run between
 * rows, until its transaction hands it back: at the next [open] once it is [finished], or when the transaction ends.
 */
internal class Cursor(private val sql: String, private val statement: SQLiteStatement) {
    /** Whether the last row was read or a step failed, so nothing more is read from the statement. */
    var finished: Boolean = false
        private set
    private var failed = false

    /** The current row, after a [step] that returned true. */
    val row: SQLiteStatement get() = statement

    /** Moves to the next row; false after the last one. A statement whose step throws is closed, not reused. */
    fun step(): Boolean {
        val stepped = try {
            statement.step()
        } catch (e: Throwable) {
            finished = true
            failed = true
            statement.close()
            throw e
        }
        if (!stepped) finished = true
        return stepped
    }

    suspend fun release(connection: Connection) {
        if (!failed) connection.release(sql, statement)
    }
}

/** Opens a cursor on this select, which the transaction releases, after releasing the finished ones it holds. */
context(scope: ReadScope)
private suspend fun Fragment.open(): Cursor {
    val cursors = scope.cursors ?: mutableListOf<Cursor>().also { scope.cursors = it }
    for (cursor in cursors) if (cursor.finished) cursor.release(scope.connection)
    cursors.removeAll { it.finished }
    val statement = scope.connection.acquire(sql)
    try {
        statement.bind(params)
    } catch (e: Throwable) {
        statement.close()
        throw e
    }
    return Cursor(sql, statement).also { cursors += it }
}

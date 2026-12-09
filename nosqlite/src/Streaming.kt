package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * Runs [block] with a [Sequence] of the documents [query] selects, read one row at a time from an open cursor, so a
 * large result never sits in memory at once. The sequence can be walked once, and only while [block] runs; [block]
 * runs in the current transaction and can run other queries between documents.
 */
context(_: ReadScope)
public suspend inline fun <reified T> Collection.useSequence(
    noinline query: QueryBlock = {},
    noinline block: suspend (Sequence<T>) -> Unit,
): Unit = useSequence(serializer(), query, block)

/** As the reified overload, with an explicit [serializer]. */
context(_: ReadScope)
public suspend fun <T> Collection.useSequence(
    serializer: KSerializer<T>,
    query: QueryBlock = {},
    block: suspend (Sequence<T>) -> Unit,
): Unit = useSequence(serializer, query(query), block)

context(_: ReadScope)
internal suspend fun <T> Collection.useSequence(
    serializer: KSerializer<T>,
    query: Query,
    block: suspend (Sequence<T>) -> Unit,
) {
    val select = Queries.selectSql(name, times, query)
    val job = currentCoroutineContext()[Job]
    withConnection {
        select.useRows(job) { rows -> block(rows.map { decode(name, serializer, it) }) }
    }
}

// Connection.statement keeps the statement out of the cache while the cursor is open, so the block can run queries.
// The rows can be walked once, and not after the block returns: the statement goes back to the cache then.
context(conn: Connection)
private suspend fun Fragment.useRows(job: Job?, block: suspend (Sequence<SQLiteStatement>) -> Unit) {
    conn.statement(sql) { statement ->
        statement.bind(params)
        var open = true
        val rows = sequence {
            while (true) {
                check(open) { "The sequence can only be read inside useSequence's block" }
                job?.ensureActive()
                if (!statement.step()) break
                yield(statement)
            }
        }.constrainOnce()
        try {
            block(rows)
        } finally {
            open = false
        }
    }
}

package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One SQLite connection and the prepared statements it keeps for reuse. */
internal class Connection(private val sqlite: SQLiteConnection) {
    private val statements = StatementCache()

    /**
     * Runs [block] with a prepared statement for [sql], reused across calls. While [block] runs the statement is out
     * of the cache, so a nested call with the same SQL gets its own; one whose block throws is closed, not reused.
     */
    suspend fun <R> statement(sql: String, block: suspend (SQLiteStatement) -> R): R {
        currentCoroutineContext().ensureActive()
        val statement = statements.take(sql) ?: sqlite.prepare(sql)
        val result = try {
            block(statement)
        } catch (e: Throwable) {
            statement.close()
            throw e
        }
        statements.put(sql, statement)
        return result
    }

    fun inTransaction(): Boolean = sqlite.inTransaction()

    /**
     * Rolls back a transaction left open on this connection so it can be handed out again.
     * Returns whether it is outside a transaction afterwards. A `ROLLBACK` here is the whole
     * transaction, not a savepoint's `ROLLBACK TO`, because the checkout is over and keeping the
     * changes would commit them. [statement] checks the coroutine is active, so this has to run
     * where cancellation is ignored.
     */
    suspend fun rollbackIfOpen(): Boolean =
        try {
            if (inTransaction()) {
                try {
                    statement("ROLLBACK;") { it.step() }
                } catch (_: Exception) {
                    // The checkout is over. A failure here must not replace the caller's exception;
                    // a transaction that is still open is closed with the connection.
                }
            }
            !inTransaction()
        } catch (_: Exception) {
            // inTransaction() itself failed; the connection is not safe to hand out.
            false
        }

    suspend fun close() {
        statements.close()
        sqlite.close()
    }

    companion object {
        private val PRAGMAS = listOf(
            "PRAGMA journal_mode = WAL;",
            "PRAGMA foreign_keys = ON;",
            "PRAGMA synchronous = NORMAL;",
            "PRAGMA temp_store = MEMORY;",
            "PRAGMA busy_timeout = 5000;",
            "PRAGMA cache_size = -4000;",
        )

        /** Opens [location]; a [queryOnly] connection refuses to write. Opening a file blocks the thread. */
        fun open(driver: SQLiteDriver, location: Location, queryOnly: Boolean = false): Connection {
            val sqlite = driver.open(
                when (location) {
                    Location.InMemory -> ":memory:"
                    is Location.File -> location.path()
                },
            )
            try {
                requireSupported(sqlite.version())
                for (pragma in PRAGMAS) sqlite.execSQL(pragma)
                if (location is Location.File) {
                    val pages = (location.walAutoCheckpointBytes / sqlite.pageSize())
                        .coerceIn(1L, Int.MAX_VALUE.toLong())
                        .toInt()
                    sqlite.execSQL("PRAGMA wal_autocheckpoint = $pages;")
                    sqlite.execSQL("PRAGMA journal_size_limit = ${location.walSizeLimitBytes};")
                }
                if (queryOnly) sqlite.execSQL("PRAGMA query_only = ON;")
            } catch (e: Throwable) {
                sqlite.close()
                throw e
            }
            return Connection(sqlite)
        }
    }
}

private fun SQLiteConnection.pageSize(): Long =
    prepare("PRAGMA page_size;").use { statement ->
        statement.step()
        statement.getLong(0)
    }

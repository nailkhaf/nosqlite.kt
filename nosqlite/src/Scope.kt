package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Inside `read { }` or `write { }`: documents can be read.
 * A read transaction sees one snapshot. It never nests: a read inside any transaction runs in that transaction.
 */
public open class ReadScope internal constructor(
    internal val connection: Connection,
    internal val pool: ConnectionPool,
) {
    /** Whether this transaction is over, so its sequences and streams can't be read any more. */
    internal var ended: Boolean = false
        private set

    /** The open cursors of the sequences made in this transaction; null until the first one. */
    internal var cursors: MutableList<Cursor>? = null

    /** Marks the transaction over and hands back the statements of its cursors, read to the end or not. */
    internal suspend fun end() {
        ended = true
        val cursors = cursors ?: return
        withContext(NonCancellable) { for (cursor in cursors) cursor.release(connection) }
    }
}

/**
 * Inside `write { }`: documents can also be inserted, updated and deleted.
 * A nested write is a savepoint that rolls back alone.
 */
public class WriteScope internal constructor(
    connection: Connection,
    pool: ConnectionPool,
) : ReadScope(connection, pool) {
    // The collections this transaction changed: a savepoint hands its own to the enclosing write when it releases.
    internal val changed: MutableSet<String> = mutableSetOf()

    /** Collection names this write created by name. Registered on the schema when the outermost write commits. */
    internal val created: MutableSet<String> = mutableSetOf()
}

/** Records that the current write changed the collection [name]. */
context(scope: WriteScope)
internal fun changed(name: String) {
    scope.changed += name
}

/** Records that the current write changed this collection. */
context(_: WriteScope)
internal fun Collection.changed() {
    changed(name)
}

context(scope: ReadScope)
internal fun connection(): Connection = scope.connection

// Inside an active transaction of this pool, block runs in it, so a read inside a write sees its changes.
internal suspend fun <R> ConnectionPool.read(block: suspend context(ReadScope) () -> R): R {
    activeScope(this)?.let { active -> return context(active) { block() } }
    return withReader { connection ->
        val scope = ReadScope(connection, this)
        connection.transaction(Boundary.Read) { withScope(scope, block) }
    }
}

/**
 * Runs [block] in a write; [onCommit] gets the collections it changed once the outermost write commits, even when the
 * caller is cancelled right after the commit. [untracked] sets the temp flag for this transaction only and cannot nest.
 */
internal suspend fun <R> ConnectionPool.write(
    onCommit: (Set<String>) -> Unit = {},
    untracked: Boolean = false,
    block: suspend context(WriteScope) () -> R,
): R {
    activeScope(this)?.let { active ->
        check(active is WriteScope) { "Write inside a read transaction, start write { } outside of read { }" }
        check(!untracked) { "Untracked write cannot nest inside another write" }
        val scope = WriteScope(active.connection, this)
        return active.connection.transaction(Boundary.Savepoint) { withScope(scope, block) }
            .also {
                active.changed += scope.changed
                active.created += scope.created
            }
    }
    return withWriter { connection ->
        val scope = WriteScope(connection, this)
        connection.transaction(Boundary.Write) {
            // Set only for an untracked write. A throw skips the reset: rolling back restores the temp row to 0.
            if (untracked) connection.setUntracked(true)
            withScope(scope, block).also {
                if (untracked) connection.setUntracked(false)
            }
        }.also {
            onCommit(scope.changed.toSet())
            for (name in scope.created) schema.register(name)
        }
    }
}

private suspend fun Connection.setUntracked(untracked: Boolean) {
    context(this) { Queries.setUntracked.execute(untracked) }
}

/** The SQL that opens, commits and rolls back one kind of transaction. */
internal enum class Boundary(val begin: String, val commit: String, val rollback: List<String>, val nested: Boolean) {
    Read("BEGIN DEFERRED TRANSACTION;", "COMMIT;", listOf("ROLLBACK;"), nested = false),
    Write("BEGIN IMMEDIATE TRANSACTION;", "COMMIT;", listOf("ROLLBACK;"), nested = false),

    // Savepoints nest strictly, so one name is enough: `RELEASE` and `ROLLBACK TO` act on the most recent one.
    // `ROLLBACK TO` keeps the savepoint open, so it is released as well.
    Savepoint("SAVEPOINT sp;", "RELEASE sp;", listOf("ROLLBACK TO sp;", "RELEASE sp;"), nested = true),
}

/** Runs [block] between [boundary]'s begin and commit, rolling back when it throws or is cancelled. */
internal suspend fun <R> Connection.transaction(boundary: Boundary, block: suspend () -> R): R {
    if (boundary.nested) {
        check(inTransaction()) { "Connection is not in a transaction, SAVEPOINT would start a new one" }
    } else {
        check(!inTransaction()) { "Connection is already in a transaction, BEGIN would fail" }
    }
    execute(boundary.begin)
    try {
        return block().also { execute(boundary.commit) }
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            try {
                for (sql in boundary.rollback) execute(sql)
            } catch (suppressed: Throwable) {
                e.addSuppressed(suppressed)
            }
        }
        throw e
    }
}

private suspend fun Connection.execute(sql: String) {
    mapErrors { statement(sql) { it.step() } }
}

/** The transaction the current coroutine runs in, when it belongs to [pool]. */
private suspend fun activeScope(pool: ConnectionPool): ReadScope? {
    val active = currentCoroutineContext()[ActiveScope]?.scope ?: return null
    check(active.pool === pool) { "Active transaction belongs to another database" }
    return active
}

/** Whether the current coroutine runs in this transaction, or in a write nested in it, and it is not over. */
internal suspend fun ReadScope.isCurrent(): Boolean =
    !ended && currentCoroutineContext()[ActiveScope]?.scope?.connection === connection

// The scope ends before the commit or rollback, so no cursor is left open on the connection.
private suspend fun <S : ReadScope, R> withScope(scope: S, block: suspend context(S) () -> R): R =
    try {
        withContext(ActiveScope(scope)) { context(scope) { block() } }
    } finally {
        scope.end()
    }

private class ActiveScope(val scope: ReadScope) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key

    companion object Key : CoroutineContext.Key<ActiveScope>
}

package io.github.nailkhaf.nosqlite

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * The documents [query] selects, now and after every committed write that changed this collection:
 * `with(db) { Users.observe<User> { where { "age" gte 18 } } }`. Writes that land while a read runs are folded into
 * the next one, and a read that finds what the previous one found emits nothing.
 */
context(db: NoSqlite)
public inline fun <reified T> Collection.observe(noinline query: QueryBlock = {}): Flow<List<T>> =
    observe(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(db: NoSqlite)
public fun <T> Collection.observe(serializer: KSerializer<T>, query: QueryBlock = {}): Flow<List<T>> {
    val query = query(query)
    return db.observe { list(serializer, query) }
}

/** The documents found, now and after every committed write that changed the collection. */
context(db: NoSqlite)
public inline fun <reified T> Lookup.Many.observe(noinline query: QueryBlock = {}): Flow<List<T>> =
    observe(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(db: NoSqlite)
public fun <T> Lookup.Many.observe(serializer: KSerializer<T>, query: QueryBlock = {}): Flow<List<T>> =
    db.observe { list(serializer, query) }

/** The documents found, now and after every committed write that changed the collection. */
context(db: NoSqlite)
public inline fun <reified T> Lookup.Search.observe(noinline query: QueryBlock = {}): Flow<List<T>> =
    observe(serializer(), query)

/** As the reified overload, with an explicit [serializer]. */
context(db: NoSqlite)
public fun <T> Lookup.Search.observe(serializer: KSerializer<T>, query: QueryBlock = {}): Flow<List<T>> =
    db.observe { list(serializer, query) }

/** The document with this id, `null` while there is none, now and after every committed write to the collection. */
context(db: NoSqlite)
public inline fun <reified T> Lookup.Id.observe(): Flow<T?> = observe(serializer<T>())

/** As the reified overload, with an explicit [serializer]. */
context(db: NoSqlite)
public fun <T> Lookup.Id.observe(serializer: KSerializer<T>): Flow<T?> =
    db.observe { get(serializer) }

/**
 * What [block] returns, now and again after every committed write that changed a collection its last run read:
 * ```
 * db.observe {
 *     val done = Reviews.ofSession(sessionId).list<Review> { where { "grade" neq "forgot" } }
 *     Cards.activeByDue { "id" isIn cardIds - done.map { it.cardId } }.list<Card>()
 * }
 * ```
 * Each run is one [read], so it sees one snapshot, and a write that changes several of those collections runs it once,
 * after it commits. Writes that land while a run is in progress are folded into the next one, and a run that returns
 * what the previous one returned emits nothing. The collections are learned again on every run: a write to one that
 * the last run didn't read doesn't run [block].
 */
public fun <R> NoSqlite.observe(block: suspend context(ReadScope) () -> R): Flow<R> = flow {
    while (true) {
        // Taken before the read starts, so a write that commits during the read is never missed.
        val before = versions.value
        val [result, read] = read { block() to collectionsRead() }
        emit(result)
        versions.first { now -> read.any { now[it] != before[it] } }
    }
}.distinctUntilChanged()

/**
 * Emits after every committed write that changed this collection, without reading it. Writes that land while the
 * collector is busy are folded into one emission. Nothing is emitted when collection starts.
 */
context(db: NoSqlite)
public fun Collection.observeChanges(): Flow<Unit> = db.observeChanges(this)

/**
 * Emits after every committed write that changed any of these collections, without reading them:
 * `db.observeChanges(Users, Notes).collect { invalidate() }`. A write that changes several of them emits once, after
 * it commits, and writes that land while the collector is busy are folded into one emission. Nothing is emitted when
 * collection starts.
 */
public fun NoSqlite.observeChanges(first: Collection, vararg rest: Collection): Flow<Unit> {
    val names = setOf(first.name) + rest.map { it.name }
    return versions
        .map { now -> names.map { now[it] } }
        .distinctUntilChanged()
        .drop(1)
        .map {}
}

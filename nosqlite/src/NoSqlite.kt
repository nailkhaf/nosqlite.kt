package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json

/**
 * A document database. Every collection it serves is declared up front:
 * ```
 * val db = NoSqlite({ "app.db" }) {
 *     +Users
 *     +Notes
 * }
 * ```
 * The file is opened, and the declared collections created, on the first [read] or [write]. A table whose
 * collection isn't declared is left in place.
 */
public class NoSqlite(
    private val location: Location = Location.InMemory,
    driver: SQLiteDriver = BundledSQLiteDriver(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    schema: SchemaBuilder.() -> Unit,
) {
    internal val tables = Schema(SchemaBuilder().apply(schema).collections)

    private val connections = ConnectionPool(location, driver, dispatcher, tables) { connection ->
        connection.transaction(Boundary.Write) { context(connection) { createSchema(tables) } }
    }

    // Opening the writer creates the schema, so a first read on a new file finds its tables.
    private val ready = suspendLazy {
        connections.withWriter {}
        connections
    }

    /** How many committed writes changed each collection; one no write changed yet is missing. */
    internal val versions = MutableStateFlow(emptyMap<String, Long>())

    internal suspend fun pool(): ConnectionPool = ready.get()

    internal fun committed(changed: Set<String>) {
        if (changed.isEmpty()) return
        versions.update { current -> current + changed.associateWith { (current[it] ?: 0) + 1 } }
    }

    /** Closes every connection that was opened; the database can't be used afterwards. */
    public suspend fun close(): Unit = connections.close()

    /**
     * Closes the database and deletes its files, WAL sidecars included; it can't be used afterwards.
     * Run it when no [read] or [write] is in progress, as a connection still in use keeps writing to the deleted file.
     */
    public suspend fun delete() {
        close()
        location.delete()
    }

    /** Settings shared by every database. */
    public companion object {
        /**
         * How documents are encoded and decoded: unknown keys are ignored, so a smaller class reads a projection, and
         * nulls are written, so an update's merge patch removes the fields set to null.
         */
        public val Json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/** A database file at [path], with the default driver and dispatcher. */
public fun NoSqlite(path: () -> String, schema: SchemaBuilder.() -> Unit): NoSqlite =
    NoSqlite(Location.File(path = path), schema = schema)

/** Marks [SchemaBuilder], so its functions stay out of nested blocks. */
@DslMarker
public annotation class SchemaDsl

/** Lists the collections a [NoSqlite] serves: `NoSqlite { +Users }`. */
@SchemaDsl
public class SchemaBuilder internal constructor() {
    internal val collections: List<Collection>
        field = mutableListOf()

    /** Declares this collection; each name can be declared once. */
    public operator fun Collection.unaryPlus() {
        require(collections.none { it.name == name }) { "Collection '$name' is declared more than once" }
        collections += this
    }
}

/** Collection names this database knows: those declared up front, plus any a committed write created by name. */
internal class Schema(internal val declared: List<Collection> = emptyList()) {
    /** The declared collections that record their changes. */
    internal val tracked: List<String> = declared.filter { it.tracked }.map { it.name }

    private val names = atomic(declared.map { it.name }.toSet())

    /** True when [name] was declared, or a committed write already created its table by name. */
    internal operator fun contains(name: String): Boolean = name in names.value

    /** Records [name] after a committed write created its table by name. */
    internal fun register(name: String) {
        names.update { if (name in it) it else it + name }
    }
}

/**
 * Runs [block] in a read transaction: every read in it sees one snapshot. Inside [write] it runs in that write.
 * The block runs on one connection: keep it sequential, and don't use the database from coroutines launched in it.
 */
public suspend fun <R> NoSqlite.read(block: suspend context(ReadScope) () -> R): R = pool().read(block)

/**
 * Runs [block] in a write transaction that commits when it returns and rolls back when it throws.
 * Inside another write it is a savepoint that rolls back alone. With [untracked], tracked collections record nothing.
 * The block runs on one connection: keep it sequential, and don't use the database from coroutines launched in it.
 */
public suspend fun <R> NoSqlite.write(
    untracked: Boolean = false,
    block: suspend context(WriteScope) () -> R,
): R = pool().write(onCommit = ::committed, untracked = untracked, block = block)

// Creates the queue and the declared collections; safe to run again. Existing tables are never dropped.
// One read of every managed index and full-text index, then each collection is checked against those.
context(_: Connection)
internal suspend fun createSchema(tables: Schema) {
    Queries.createPendingChanges.execute()
    Queries.createTrackingState.execute()
    Queries.seedTrackingState.execute()
    val indexes = Queries.managedIndexes.execute()
    val searchIndexes = Queries.managedSearchIndexes.execute()
    for (collection in tables.declared) createSchema(collection, indexes, searchIndexes)
}

// Indexes are matched by name, which hashes their definition: undeclared ones are dropped, new ones created.
// Full-text indexes are matched the same way.
// A tracked collection also gets its temp triggers on this connection. The id index is not one of these:
// [Queries.createTable] makes it, and this step only leaves its fixed name in place.
context(_: Connection)
internal suspend fun createSchema(
    collection: Collection,
    indexes: Map<String, Set<String>>,
    searchIndexes: Map<String, Set<String>>,
) {
    for (command in Queries.createTable(collection.name)) command.execute()
    val table = tableName(collection.name)
    val currentIndexes = indexes[table].orEmpty() - Queries.idIndexName(collection.name)
    val wantedIndexes = collection.indexes.associateBy { it.name }
    for (name in currentIndexes - wantedIndexes.keys) Queries.dropIndex(name).execute()
    for (index in (wantedIndexes - currentIndexes).values) Queries.createIndex(index).execute()
    val currentSearchIndexes = searchIndexes[table].orEmpty()
    val wantedSearchIndexes = collection.searchIndexes.associateBy { it.name }
    for (name in currentSearchIndexes - wantedSearchIndexes.keys) {
        for (command in Queries.dropSearchIndex(name)) command.execute()
    }
    for (index in (wantedSearchIndexes - currentSearchIndexes).values) {
        for (command in Queries.createSearchIndex(index)) command.execute()
    }
    if (collection.tracked) {
        for (trigger in Queries.trackingTriggers(collection.name)) trigger.execute()
    }
}

package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteStatement
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The JSON key of the id every document carries. */
internal const val ID: String = "id"

/** The SQL expression of [ID]. The id index covers it, and an id lookup compares [Path.sql] for the same key. */
internal val ID_VALUE: String = Path(ID).sql

/** Lowercase canonical UUID text, the form [kotlin.uuid.Uuid.toString] returns, as a SQLite `GLOB`. */
internal val CANONICAL_UUID_GLOB: String = listOf(8, 4, 4, 4, 12).joinToString("-") { "[0-9a-f]".repeat(it) }

internal const val PENDING_CHANGES: String = "${PREFIX}_pending_changes"

internal const val TRACKING_STATE: String = "${PREFIX}_tracking_state"

internal object Queries {

    /**
     * The collection table, then its id index `nsq_idx_<collection>_id`, then the trigger
     * `nsq_<collection>_id_immutable`, in that order. The caller runs them in its write transaction.
     */
    fun createTable(collection: String): List<Command<Unit>> =
        listOf(createTableCommand(collection), idIndex(collection), idTrigger(collection))

    private fun createTableCommand(collection: String): Command<Unit> = command(
        """
        CREATE TABLE IF NOT EXISTS ${table(collection)} (
            data BLOB NOT NULL,
            CONSTRAINT document_id CHECK (json_type(data, '$.$ID') IS 'text' AND ($ID_VALUE) GLOB '$CANONICAL_UUID_GLOB')
        ) STRICT;
        """.trimIndent(),
    )

    /** Every managed index name, by table. Indexes nosqlite does not name are left out. */
    val managedIndexes: Statement<Unit, Map<String, Set<String>>> = Statement(
        sql = """
            SELECT tbl_name, name
            FROM sqlite_schema
            WHERE type = 'index' AND name GLOB '$INDEX_PREFIX*'
        """.trimIndent(),
        encode = {},
        decode = byTable,
    )

    fun idIndexName(collection: String): String = indexName(collection, "id")

    private fun idIndex(collection: String): Command<Unit> = command(
        "CREATE UNIQUE INDEX IF NOT EXISTS ${identifier(idIndexName(collection))} " +
            "ON ${table(collection)} ($ID_VALUE);",
    )

    fun createIndex(index: Index.Many): Command<Unit> = command(
        "CREATE INDEX IF NOT EXISTS ${identifier(index.name)} ON ${table(index.collection.name)} ${index.definition};",
    )

    fun dropIndex(name: String): Command<Unit> = command("DROP INDEX IF EXISTS ${identifier(name)};")

    /**
     * Every full-text index's table, by the collection table its insert trigger is on. FTS5's own shadow tables are
     * plain tables, so they are left out.
     */
    val managedSearchIndexes: Statement<Unit, Map<String, Set<String>>> = Statement(
        sql = """
            SELECT inserts.tbl_name, search.name
            FROM sqlite_schema AS search
            JOIN sqlite_schema AS inserts ON inserts.type = 'trigger' AND inserts.name = search.name || '_insert'
            WHERE search.type = 'table' AND search.name GLOB '$INDEX_PREFIX*'
                AND search.sql LIKE 'CREATE VIRTUAL TABLE%'
        """.trimIndent(),
        encode = {},
        decode = byTable,
    )

    /**
     * The full-text index's view and FTS5 table, its triggers, then the rows of the documents already stored. The
     * triggers are `<table>_insert`, `_update` and `_delete`, stored in `main` like the id trigger, as they read only
     * `OLD` and `NEW`. FTS5 keys a row by its document's rowid: `VACUUM` keeps the rowids of a table with an index, and
     * every collection has its id index. An external content table forgets a row only by FTS5's `delete` command with
     * the values it indexed, which `OLD` holds. An update re-indexes the document only when one of its fields changed,
     * by a delete and an insert: an upsert's `ON CONFLICT` overrides the conflict clause of a statement in a trigger it
     * fires, so an `INSERT OR REPLACE` there would add the new terms beside the old ones.
     */
    fun createSearchIndex(index: Index.Search): List<Command<Unit>> {
        val search = identifier(index.name)
        val table = table(index.collection.name)
        val columns = index.columns.joinToString(", ")
        fun values(row: String) = index.fields.joinToString(", ") { "$row.${it.sql}" }
        val changed = index.fields.joinToString(" OR ") { "OLD.${it.sql} IS NOT NEW.${it.sql}" }
        val text = index.fields.zip(index.columns).joinToString(", ") { [field, column] -> "${field.sql} AS $column" }
        return listOf(
            command("CREATE VIEW IF NOT EXISTS ${identifier(index.view)} AS SELECT rowid AS doc, $text FROM $table;"),
            command("CREATE VIRTUAL TABLE IF NOT EXISTS $search USING ${index.definition};"),
            command("""
            CREATE TRIGGER IF NOT EXISTS main.${identifier("${index.name}_insert")}
            AFTER INSERT ON $table
            BEGIN
                INSERT INTO $search (rowid, $columns) VALUES (NEW.rowid, ${values("NEW")});
            END;
            """.trimIndent()),
            command("""
            CREATE TRIGGER IF NOT EXISTS main.${identifier("${index.name}_update")}
            AFTER UPDATE ON $table
            WHEN $changed
            BEGIN
                INSERT INTO $search ($search, rowid, $columns) VALUES ('delete', OLD.rowid, ${values("OLD")});
                INSERT INTO $search (rowid, $columns) VALUES (NEW.rowid, ${values("NEW")});
            END;
            """.trimIndent()),
            command("""
            CREATE TRIGGER IF NOT EXISTS main.${identifier("${index.name}_delete")}
            AFTER DELETE ON $table
            BEGIN
                INSERT INTO $search ($search, rowid, $columns) VALUES ('delete', OLD.rowid, ${values("OLD")});
            END;
            """.trimIndent()),
            command("INSERT INTO $search ($search) VALUES ('rebuild');"),
        )
    }

    /** Drops the full-text index table [name], its shadow tables with it, its triggers and its view. */
    fun dropSearchIndex(name: String): List<Command<Unit>> =
        listOf("insert", "update", "delete").map { command("DROP TRIGGER IF EXISTS ${identifier("${name}_$it")};") } +
            command("DROP TABLE IF EXISTS ${identifier(name)};") +
            command("DROP VIEW IF EXISTS ${identifier(searchView(name))};")

    fun <T> select(collection: String, serializer: KSerializer<T>, select: Fragment): Statement<Unit, List<T>> =
        select.statement(rows { decode(collection, serializer, this) })

    fun selectSql(collection: String, query: Query): Fragment =
        Fragment("SELECT ${document(query.fields)} FROM ${table(collection)}") + where(query.condition) + page(query)

    /**
     * The documents of [search]'s index that match its terms and that its query selects, joined with their [Rank],
     * FTS5's `bm25` with its field weights, so the read can order by it: SQLite walks the matches and seeks each
     * document by rowid. With marks, each row is a JSON object of the document and the marked fields, which FTS5 makes
     * from the index's view.
     */
    fun searchSql(search: SearchQuery): Fragment {
        val index = search.index
        val query = search.query
        val fts = identifier(index.name)
        val table = table(index.collection.name)
        // Set through `rank MATCH`, FTS5 still hands the matches over in rank order, so SQLite doesn't sort them.
        val weights = search.weights.mapKeys { it.key.field }
        val rank = index.fields.joinToString(", ", "bm25(", ")") { "${weights[it.field] ?: 1}" }
        val marks = search.marks.mapIndexed { i, mark ->
            mark.sql(fts, index.fields.indexOfFirst { it.field == mark.field.field }) + " AS m$i"
        }
        val marked = search.marks.withIndex().joinToString("") { [i, mark] -> ", '${mark.field}', m$i" }
        val document = if (marks.isEmpty()) {
            document(query.fields)
        } else {
            "json_object('document', ${document(query.fields)}$marked)"
        }
        val hits = Fragment("SELECT $document FROM $table JOIN (") +
            (listOf(Fragment("SELECT rowid AS hit"), Fragment("rank")) + marks).joinToFragment(", ") +
            Fragment(
                " FROM $fts WHERE $fts MATCH ? AND rank MATCH ?) ON $table.rowid = hit",
                listOf(search.terms.searchQuery(index), SqlValue.Text(rank)),
            )
        return hits + where(query.condition) + page(query)
    }

    /** [query]'s `ORDER BY`, `LIMIT` and `OFFSET`, ending the statement. */
    private fun page(query: Query): Fragment {
        // No implicit rowid: a descending key must be able to walk its index backwards.
        val order = query.orderBy
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = " ORDER BY ") { it.sql }
            .orEmpty()
        return Fragment(
            "$order LIMIT ? OFFSET ?;",
            listOf(SqlValue.Integer(query.limit.toLong()), SqlValue.Integer(query.offset.toLong())),
        )
    }

    /**
     * The whole document when [fields] is empty, or only [fields] of it in its shape: an object of the fields, merged
     * into `{}` as a patch. A merge patch leaves out null members, which is what a field the document doesn't have
     * reads as.
     */
    private fun document(fields: List<Field>): String =
        if (fields.isEmpty()) "json(data)" else "json_patch('{}', ${fields.selection(parent = "$")})"

    /**
     * A JSON object of these fields, read from under the JSON path [parent]. Fields of one name are one member: all
     * of the field when any of them is, otherwise an object of what they select inside it, built only where the
     * document has an object, so a missing parent is left out too. Alternative keys are tried in order.
     */
    private fun List<Field>.selection(parent: String): String {
        val members = groupBy { it.name }.map { [name, same] ->
            val whole = same.any { it.fields.isEmpty() }
            val inside = same.flatMap { it.fields }
            val values = (listOf(name) + same.flatMap { it.alternatives }).distinct().map { key ->
                val path = "$parent.$key"
                if (whole) {
                    "data -> '$path'"
                } else {
                    "CASE WHEN json_type(data, '$path') = 'object' THEN ${inside.selection(path)} END"
                }
            }
            "'$name', ${values.singleOrNull() ?: "coalesce(${values.joinToString(", ")})"}"
        }
        return "json_object(${members.joinToString(", ")})"
    }

    fun count(collection: String, condition: Where?): Statement<Unit, Long> =
        count(Fragment("SELECT count(*) FROM ${table(collection)}") + where(condition) + ";")

    /**
     * How many documents of [index] hold [terms] and match [condition]. Drops rank, ordering and marks from
     * [searchSql] while keeping the collection table in `FROM` so undeclared collections still map to
     * [NoSqliteException.CollectionNotDeclared].
     */
    fun searchCount(index: Index.Search, terms: List<Term>, condition: Where?): Statement<Unit, Long> {
        val fts = identifier(index.name)
        val table = table(index.collection.name)
        val hits = Fragment(
            "SELECT count(*) FROM $table JOIN (SELECT rowid AS hit FROM $fts WHERE $fts MATCH ?) ON $table.rowid = hit",
            listOf(terms.searchQuery(index)),
        )
        return count(hits + where(condition) + ";")
    }

    private fun count(select: Fragment): Statement<Unit, Long> = select.statement {
        check(step()) { "count(*) returned no row" }
        getLong(0)
    }

    fun exists(collection: String, condition: Where?): Statement<Unit, Boolean> =
        exists(Fragment("SELECT EXISTS(SELECT 1 FROM ${table(collection)}") + where(condition) + ");")

    /**
     * Whether any document of [index] holds [terms] and matches [condition]. Drops rank, ordering and marks from
     * [searchSql] while keeping the collection table in `FROM` so undeclared collections still map to
     * [NoSqliteException.CollectionNotDeclared].
     */
    fun searchExists(index: Index.Search, terms: List<Term>, condition: Where?): Statement<Unit, Boolean> {
        val fts = identifier(index.name)
        val table = table(index.collection.name)
        val hits = Fragment(
            "SELECT EXISTS(SELECT 1 FROM $table " +
                "JOIN (SELECT rowid AS hit FROM $fts WHERE $fts MATCH ?) ON $table.rowid = hit",
            listOf(terms.searchQuery(index)),
        )
        return exists(hits + where(condition) + ");")
    }

    private fun exists(select: Fragment): Statement<Unit, Boolean> = select.statement {
        check(step()) { "EXISTS returned no row" }
        getLong(0) != 0L
    }

    /** Applies the JSON as a merge patch to every match when [merge], or replaces it with nulls stripped. */
    fun update(collection: String, json: String, merge: Boolean, condition: Where?): Statement<Unit, Int> {
        val value = if (merge) "jsonb_patch(data, ?)" else "jsonb_patch('{}', ?)"
        return (Fragment("UPDATE ${table(collection)} SET data = $value", listOf(SqlValue.Text(json))) +
            where(condition) + RETURNING).statement(countRows)
    }

    fun delete(collection: String, condition: Where?): Statement<Unit, Int> =
        (Fragment("DELETE FROM ${table(collection)}") + where(condition) + RETURNING).statement(countRows)

    /**
     * Inserts the input JSON with nulls stripped, or changes the document with the same id: applies the raw input as
     * a merge patch when [merge] (so nulls still remove existing fields), and stores the stripped document otherwise.
     * An update rather than `REPLACE`, which would delete the row and fire the delete trigger.
     */
    fun upsert(collection: String, merge: Boolean): Statement<String, Unit> = Statement(
        sql = "INSERT INTO ${table(collection)} (data) VALUES (jsonb_patch('{}', ?)) " +
            "ON CONFLICT ($ID_VALUE) DO UPDATE SET data = " +
            "${if (merge) "jsonb_patch(data, ?)" else "excluded.data"};",
        encode = { json ->
            bindText(1, json)
            if (merge) bindText(2, json)
        },
        decode = { step() },
    )

    /**
     * Rejects an update that changes `id`. Named `nsq_<collection>_id_immutable` and stored in `main` with the table:
     * it reads only `OLD` and `NEW`, so it can be persistent. The tracking triggers stay temp, because a trigger in
     * `main` cannot read the temp tracking-state table. `RAISE(ABORT)` undoes the statement and leaves the rest of
     * the transaction in place.
     */
    private fun idTrigger(collection: String): Command<Unit> = command("""
        CREATE TRIGGER IF NOT EXISTS main.${identifier(triggerName(collection, "id_immutable"))}
        BEFORE UPDATE ON ${table(collection)}
        WHEN OLD.data ->> '$.$ID' IS NOT NEW.data ->> '$.$ID'
        BEGIN
            SELECT RAISE(ABORT, 'id is immutable');
        END;
    """.trimIndent())

    fun insert(collection: String): Statement<String, Unit> = Statement(
        sql = "INSERT INTO ${table(collection)} (data) VALUES (jsonb_patch('{}', ?));",
        encode = { json -> bindText(1, json) },
        decode = { step() },
    )

    val createPendingChanges: Command<Unit> = command(
        """
        CREATE TABLE IF NOT EXISTS ${identifier(PENDING_CHANGES)} (
            id BLOB NOT NULL PRIMARY KEY DEFAULT (randomblob(16)),
            collection TEXT NOT NULL,
            document_id TEXT NOT NULL,
            patch BLOB,
            timestamp INTEGER NOT NULL
        ) STRICT;
        """.trimIndent(),
    )

    /** Binds the limit and the offset. */
    val pendingChanges: Statement<Pair<Int, Int>, List<PendingChange>> = Statement(
        sql = """
            SELECT id, collection, document_id, json(patch), timestamp
            FROM ${identifier(PENDING_CHANGES)} ORDER BY rowid LIMIT ? OFFSET ?;
        """.trimIndent(),
        encode = { [limit, offset] ->
            bindLong(1, limit.toLong())
            bindLong(2, offset.toLong())
        },
        decode = rows {
            PendingChange(
                id = Uuid.fromByteArray(getBlob(0)),
                collection = getText(1),
                documentId = Uuid.parse(getText(2)),
                patch = jsonObjectOrNull(3),
                timestamp = Instant.fromEpochMilliseconds(getLong(4)),
            )
        },
    )

    /** Deletes the ids bound as one JSON array of their hex strings, such as `["…","…"]`. */
    val deletePendingChanges: Statement<List<Uuid>, Unit> = Statement(
        sql = "DELETE FROM ${identifier(PENDING_CHANGES)} WHERE id IN (SELECT unhex(value) FROM json_each(?));",
        encode = { ids -> bindText(1, ids.joinToString(",", "[", "]") { "\"${it.toHexString()}\"" }) },
        decode = { step() },
    )

    val createTrackingState: Command<Unit> = command(
        """
        CREATE TEMP TABLE IF NOT EXISTS ${identifier(TRACKING_STATE)} (
            untracked INTEGER NOT NULL
        );
        """.trimIndent(),
    )

    val seedTrackingState: Command<Unit> = command("INSERT INTO ${identifier(TRACKING_STATE)} (untracked) VALUES (0);")

    val setUntracked: Statement<Boolean, Unit> = Statement(
        sql = "UPDATE ${identifier(TRACKING_STATE)} SET untracked = ?;",
        encode = { untracked -> bindLong(1, if (untracked) 1 else 0) },
        decode = { step() },
    )

    /**
     * Temp triggers `nsq_<collection>_insert`, `_update` and `_delete` that append the change unless the untracked
     * flag is set. A trigger stored in main cannot read a temp table, and INSERT/UPDATE/DELETE inside a trigger
     * reject database-qualified names, so the body stays unqualified. An insert stores the whole document, a delete
     * stores a `NULL` patch and an update builds a recursive JSON merge patch of the changed fields (recording
     * nothing when no field differs, including object key-order-only rewrites outside arrays).
     */
    fun trackingTriggers(collection: String): List<Command<Unit>> {
        val table = "main.${table(collection)}"
        val name = SqlValue.Text(collection).literal
        val guard = "WHEN NOT (SELECT untracked FROM ${identifier(TRACKING_STATE)})"
        val record = "INSERT INTO ${identifier(PENDING_CHANGES)} (collection, document_id, patch, timestamp)"
        val now = "CAST(unixepoch('subsec') * 1000 AS INTEGER)"
        return listOf(
            command("""
            CREATE TEMP TRIGGER IF NOT EXISTS ${identifier(triggerName(collection, "insert"))}
            AFTER INSERT ON $table
            $guard
            BEGIN
                $record VALUES ($name, NEW.data ->> '$.$ID', NEW.data, $now);
            END;
            """.trimIndent()),
            command("""
            CREATE TEMP TRIGGER IF NOT EXISTS ${identifier(triggerName(collection, "update"))}
            AFTER UPDATE ON $table
            $guard AND OLD.data IS NOT NEW.data
            BEGIN
                $record
                WITH RECURSIVE
                objects(path, old_obj, new_obj) AS (
                    SELECT '$', OLD.data, NEW.data
                    UNION ALL
                    SELECT
                        o.path || '.' || json_quote(ne.key),
                        jsonb_extract(o.old_obj, '$.' || json_quote(ne.key)),
                        ne.value
                    FROM objects AS o, jsonb_each(o.new_obj) AS ne
                    WHERE ne.type = 'object'
                      AND json_type(o.old_obj, '$.' || json_quote(ne.key)) = 'object'
                      AND jsonb_extract(o.old_obj, '$.' || json_quote(ne.key)) IS NOT ne.value
                ),
                diffs(n, path, val) AS (
                    SELECT row_number() OVER (), path, val
                    FROM (
                        SELECT
                            o.path || '.' || json_quote(ne.key) AS path,
                            CASE ne.type
                                WHEN 'true' THEN jsonb('true')
                                WHEN 'false' THEN jsonb('false')
                                ELSE ne.value
                            END AS val
                        FROM objects AS o, jsonb_each(o.new_obj) AS ne
                        WHERE json_type(o.old_obj, '$.' || json_quote(ne.key)) IS NOT ne.type
                           OR (ne.type != 'object'
                               AND jsonb_extract(o.old_obj, '$.' || json_quote(ne.key)) IS NOT ne.value)
                        UNION ALL
                        SELECT
                            o.path || '.' || json_quote(oe.key) AS path,
                            NULL AS val
                        FROM objects AS o, jsonb_each(o.old_obj) AS oe
                        WHERE json_type(o.new_obj, '$.' || json_quote(oe.key)) IS NULL
                    )
                ),
                folded(n, patch) AS (
                    SELECT 0, jsonb('{}')
                    UNION ALL
                    SELECT d.n, jsonb_set(f.patch, d.path, d.val)
                    FROM folded AS f
                    JOIN diffs AS d ON d.n = f.n + 1
                )
                SELECT $name, NEW.data ->> '$.$ID', patch, $now
                FROM folded
                WHERE n > 0
                ORDER BY n DESC
                LIMIT 1;
            END;
            """.trimIndent()),
            command("""
            CREATE TEMP TRIGGER IF NOT EXISTS ${identifier(triggerName(collection, "delete"))}
            AFTER DELETE ON $table
            $guard
            BEGIN
                $record VALUES ($name, OLD.data ->> '$.$ID', NULL, $now);
            END;
            """.trimIndent()),
        )
    }
}

// Identifiers can't be bound, so they are quoted into the SQL text with their own quotes doubled.
internal fun identifier(name: String): String = "\"${name.replace("\"", "\"\"")}\""

private fun where(condition: Where?): Fragment =
    condition?.let { Fragment(" WHERE ") + it.render() } ?: Fragment.EMPTY

/** FTS5's `highlight` or `snippet` of [column] of the index [search]. */
private fun Mark.sql(search: String, column: Int): Fragment = when (this) {
    is Mark.Highlight -> Fragment("highlight($search, $column, ?, ?)", listOf(SqlValue.Text(start), SqlValue.Text(end)))
    is Mark.Snippet -> Fragment(
        "snippet($search, $column, ?, ?, ?, ?)",
        listOf(SqlValue.Text(start), SqlValue.Text(end), SqlValue.Text(cut), SqlValue.Integer(words.toLong())),
    )
}

/**
 * These terms of a search of [index] as an FTS5 query: each word quoted, so none is an operator. Every term must match,
 * and a `noneOf` follows them as a `NOT`, which matches nothing when nothing comes before it.
 */
internal fun List<Term>.searchQuery(index: Index.Search): SqlValue.Text {
    val [excluded, included] = partition { it is Term.NoneOf }
    return SqlValue.Text(included.all(index) + excluded.joinToString("") { " NOT " + it.match(index) })
}

/**
 * Every one of these terms. Words and prefixes stand side by side, where FTS5 drops one that the tokenizer reads as
 * nothing, such as `!!`; a group needs an explicit `AND`, which matches nothing when one side is empty.
 */
private fun List<Term>.all(index: Index.Search): String {
    val [words, groups] = partition { it is Term.Word || it is Term.Prefix }
    val parts = listOf(words.joinToString(" ") { it.match(index) }).filter(String::isNotEmpty) +
        groups.map { it.match(index) }
    return parts.joinToString(" AND ").ifEmpty { EMPTY_PHRASE }
}

private fun Term.match(index: Index.Search): String = when (this) {
    is Term.Word -> phrase(text)
    is Term.Prefix -> phrase(text) + "*"
    is Term.AnyOf -> terms.any(index)
    is Term.NoneOf -> terms.any(index)
    // Naming a column the index doesn't have is an FTS5 error, so such a field is an empty phrase.
    is Term.InField -> index.columns.getOrNull(index.fields.indexOfFirst { it.field == field.field })
        ?.let { "$it : (${terms.all(index)})" }
        ?: EMPTY_PHRASE
}

/** Any one of these terms, a group FTS5 drops the empty ones from. */
private fun List<Term>.any(index: Index.Search): String =
    "(" + joinToString(" OR ") { it.match(index) }.ifEmpty { EMPTY_PHRASE } + ")"

// An empty phrase matches nothing, where an empty query or `()` would be a syntax error.
private const val EMPTY_PHRASE = "\"\""

/**
 * [word] as an FTS5 string, its quotes doubled. U+0000 becomes a space and the UTF-8 round trip replaces a surrogate
 * without a pair (`?` on the JVM, U+FFFD on Native): SQLite would read either together with the closing quote, and
 * what follows as syntax.
 */
private fun phrase(word: String): String =
    "\"" + word.encodeToByteArray().decodeToString().replace('\u0000', ' ').replace("\"", "\"\"") + "\""

/** Rows of a table name and an object name, grouped by table. */
private val byTable: SQLiteStatement.() -> Map<String, Set<String>> = {
    val grouped = mutableMapOf<String, MutableSet<String>>()
    while (step()) grouped.getOrPut(getText(0)) { mutableSetOf() } += getText(1)
    grouped
}

// A row per document a write touched, counted as they come: androidx.sqlite has no changes().
private const val RETURNING = " RETURNING 1;"

private val countRows: SQLiteStatement.() -> Int = {
    var count = 0
    while (step()) count++
    count
}

private fun SQLiteStatement.jsonObjectOrNull(index: Int): JsonObject? {
    if (isNull(index)) return null
    return DecodeJson.parseToJsonElement(getText(index)) as JsonObject
}

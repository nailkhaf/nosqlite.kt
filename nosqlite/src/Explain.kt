package io.github.nailkhaf.nosqlite

/**
 * How SQLite plans to run a read: the `EXPLAIN QUERY PLAN` lines of the query that `list` would run, in order. Meant
 * for tests and debugging, such as checking that a query reads through an index:
 * ```
 * assertTrue(db.read { Cards.explain { where { "due" lt dayEnd } } }.seeks(Cards.byDue, "due"))
 * ```
 * Its answers read SQLite's plan text, which can change when an update of the driver bundles a newer SQLite.
 */
public class QueryPlan internal constructor(
    public val steps: List<String>,
    private val table: String,
    orderBy: List<Order>,
) {
    /**
     * Whether a step walks every document instead of seeking the ones that match: with no index (`SCAN nsq_cards`),
     * or through the whole of one (`SCAN nsq_cards USING INDEX ...`), as a read of everything in an index's order
     * does by design.
     */
    public val scansTable: Boolean = steps.any { step ->
        listOf("SCAN $table", "SCAN TABLE $table").any { step == it || step.startsWith("$it ") }
    }

    /**
     * Whether a step seeks [index] by exactly these leading [keys], in order: `seeks(Cards.byDeckDue, "deck", "due")`
     * for `where { ("deck" eq d) and ("due" lt t) }`. Keys a condition doesn't narrow, a scan, or another index give
     * false.
     */
    public fun seeks(index: Index.Many, vararg keys: String): Boolean = steps.any { step ->
        val prefix = "SEARCH $table USING INDEX ${index.name} ("
        if (!step.startsWith(prefix)) return@any false
        // One term per constraint, such as `<expr>=?`; a range on one key may print two terms, `<expr>>? AND <expr><?`.
        val terms = step.removePrefix(prefix).removeSuffix(")").split(" AND ")
        val seeked = terms.count { it == "<expr>=?" } + if (terms.any { it != "<expr>=?" }) 1 else 0
        keys.toList() == index.keys.take(seeked).map { it.path.field }
    }

    /**
     * The `orderBy` keys SQLite sorts the rows by itself, in a temp b-tree, instead of reading an index in their
     * order: every key, or the last ones when an index gives the order of the first. Empty when it sorts nothing.
     */
    public val sortedKeys: List<String> = steps
        .firstOrNull { it.startsWith(TempBTree) && it.endsWith("ORDER BY") }
        ?.removeSurrounding(TempBTree, "ORDER BY") // nothing, `LAST TERM OF ` or `LAST 2 TERMS OF `
        ?.let { last -> if (last.isEmpty()) orderBy.size else last.filter(Char::isDigit).toIntOrNull() ?: 1 }
        ?.let { count -> orderBy.takeLast(count).map { it.path.field } }
        .orEmpty()

    override fun toString(): String = steps.joinToString("\n")
}

private const val TempBTree = "USE TEMP B-TREE FOR "

/** The plan of the read `list` would run for [query]; no document is read. */
context(_: ReadScope)
public suspend fun Collection.explain(query: QueryBlock = {}): QueryPlan = explain(query(query))

/** The plan of the read `list` would run on the documents found for [query]; no document is read. */
context(_: ReadScope)
public suspend fun Lookup.Many.explain(query: QueryBlock = {}): QueryPlan =
    collection.explain(withCondition(query(query)))

/** The plan of the read `list` would run on the documents found for [query]; no document is read. */
context(_: ReadScope)
public suspend fun Lookup.Search.explain(query: QueryBlock = {}): QueryPlan {
    val found = withMatches(query(query))
    return collection.explain(Queries.searchSql(index, words, found), found.orderBy)
}

context(_: ReadScope)
internal suspend fun Collection.explain(query: Query): QueryPlan =
    explain(Queries.selectSql(name, query), query.orderBy)

/** The plan of [select], a `SELECT` of this collection's documents ordered by [orderBy]. */
context(_: ReadScope)
internal suspend fun Collection.explain(select: Fragment, orderBy: List<Order>): QueryPlan {
    // EXPLAIN QUERY PLAN rows are (id, parent, notused, detail).
    val explain = (Fragment("EXPLAIN QUERY PLAN ") + select).statement(rows { getText(3) })
    return QueryPlan(withConnection { explain.execute() }, tableName(name), orderBy)
}

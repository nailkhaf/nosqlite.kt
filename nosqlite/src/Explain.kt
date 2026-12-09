package io.github.nailkhaf.nosqlite

/**
 * How SQLite plans to run a read: the `EXPLAIN QUERY PLAN` lines of the query that `list` would run, in order. Meant
 * for tests and debugging, such as checking that a query reads through an index:
 * ```
 * assertFalse(db.read { Cards.explain { where { "due" lt dayEnd } } }.scansTable)
 * ```
 */
public class QueryPlan internal constructor(public val steps: List<String>, table: String) {
    /**
     * Whether a step walks every document instead of seeking the ones that match: with no index (`SCAN nsq_cards`),
     * or through the whole of one (`SCAN nsq_cards USING INDEX ...`), as a read of everything in an index's order
     * does by design.
     */
    public val scansTable: Boolean = steps.any { step ->
        listOf("SCAN $table", "SCAN TABLE $table").any { step == it || step.startsWith("$it ") }
    }

    /** Whether SQLite sorts the rows itself for `orderBy` instead of reading an index in order. */
    public val sorts: Boolean = steps.any { "TEMP B-TREE" in it && "ORDER BY" in it }

    override fun toString(): String = steps.joinToString("\n")
}

/** The plan of the read `list` would run for [query]; no document is read. */
context(_: ReadScope)
public suspend fun Collection.explain(query: QueryBlock = {}): QueryPlan = explain(query(query))

/** The plan of the read `list` would run on the documents found for [query]; no document is read. */
context(_: ReadScope)
public suspend fun Lookup.Many.explain(query: QueryBlock = {}): QueryPlan =
    collection.explain(withCondition(query(query)))

context(_: ReadScope)
internal suspend fun Collection.explain(query: Query): QueryPlan {
    // EXPLAIN QUERY PLAN rows are (id, parent, notused, detail).
    val select = Queries.selectSql(name, times, query)
    val explain = (Fragment("EXPLAIN QUERY PLAN ") + select).statement(rows { getText(3) })
    return QueryPlan(withConnection { explain.execute() }, tableName(name))
}

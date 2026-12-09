package io.github.nailkhaf.nosqlite

/**
 * How SQLite plans to run a read: the `EXPLAIN QUERY PLAN` lines of the query that `list` would run, in order. Meant
 * for tests and debugging, such as checking that a query reads through an index:
 * ```
 * assertFalse(db.read { Cards.explain { where { "due" lt dayEnd } } }.scansTable)
 * ```
 */
public class QueryPlan internal constructor(public val steps: List<String>, table: String) {
    /** Whether a step reads every row of the collection's table without an index, such as `SCAN nsq_cards`. */
    public val scansTable: Boolean = steps.any { it == "SCAN $table" || it == "SCAN TABLE $table" }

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
    val explain = (Fragment("EXPLAIN QUERY PLAN ") + Queries.selectSql(name, query)).statement(rows { getText(3) })
    return QueryPlan(withConnection { explain.execute() }, tableName(name))
}

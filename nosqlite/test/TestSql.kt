package io.github.nailkhaf.nosqlite

/** Runs raw SQL in [block] inside a read transaction. */
internal suspend fun <R> ConnectionPool.readSql(block: suspend Connection.() -> R): R = read { connection().block() }

/** Runs raw SQL in [block] inside a write transaction. */
internal suspend fun <R> ConnectionPool.writeSql(block: suspend Connection.() -> R): R = write { connection().block() }

/** SQLite's plan for [statement], its lines joined, with the statement's parameters bound as a run binds them. */
internal suspend fun NoSqlite.explain(statement: Statement<Unit, *>): String = pool().readSql {
    Statement("EXPLAIN QUERY PLAN ${statement.sql}", statement.encode, rows { getText(3) }).execute().joinToString("\n")
}

/** The rows [sql] returns, every column as text. */
internal suspend fun NoSqlite.querySql(sql: String): List<List<String?>> = pool().readSql {
    statement(sql) { statement ->
        buildList {
            while (statement.step()) {
                add(List(statement.getColumnCount()) { if (statement.isNull(it)) null else statement.getText(it) })
            }
        }
    }
}

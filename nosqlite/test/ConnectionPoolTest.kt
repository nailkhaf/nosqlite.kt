package io.github.nailkhaf.nosqlite

import androidx.sqlite.SQLiteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers how [ConnectionPool] opens, hands out and closes its writer and readers. */
internal class ConnectionPoolTest {

    @Test
    fun `in-memory reader uses the writer's connection`() = runTest {
        val pool = testPool()
        pool.withWriter {
            it.createTable()
            it.insert("hello")
        }

        val values = pool.withReader { it.values() }

        assertEquals(listOf("hello"), values)
    }

    @Test
    fun `file readers see what the writer committed`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)
            pool.withWriter {
                it.createTable()
                it.insert("hello")
            }

            val values = pool.withReader { it.values() }

            assertEquals(listOf("hello"), values)
            pool.close()
        }
    }

    @Test
    fun `file connections use WAL journal mode`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)

            val mode = pool.withWriter { it.single("PRAGMA journal_mode;") }

            assertEquals("wal", mode)
            pool.close()
        }
    }

    @Test
    fun `readers refuse to write`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)
            pool.withWriter { it.createTable() }

            assertFailsWith<SQLiteException> { pool.withReader { it.insert("nope") } }

            pool.close()
        }
    }

    @Test
    fun `readers serve coroutines at the same time`() = runTest {
        withTempFile(maxReaders = 2) { location ->
            val pool = testPool(location)
            pool.withWriter {
                it.createTable()
                it.insert("hello")
            }
            val arrived = List(2) { CompletableDeferred<Unit>() }

            // Each reader waits inside until the other one is in too, which only works with two connections.
            val values = List(2) { reader ->
                async {
                    pool.withReader { connection ->
                        arrived[reader].complete(Unit)
                        arrived.awaitAll()
                        connection.values()
                    }
                }
            }.awaitAll()

            assertEquals(listOf(listOf("hello"), listOf("hello")), values)
            pool.close()
        }
    }

    @Test
    fun `connections open on first use only`() = runTest {
        withTempFile(maxReaders = 3) { location ->
            val driver = CountingDriver()
            val pool = testPool(location, driver)
            assertEquals(0, driver.opened)

            pool.withWriter { it.createTable() }
            repeat(3) { pool.withReader { it.values() } }

            // One writer, and one reader reused by the three sequential reads.
            assertEquals(2, driver.opened)
            pool.close()
        }
    }

    @Test
    fun `closing an unused pool opens nothing`() = runTest {
        withTempFile { location ->
            val driver = CountingDriver()

            testPool(location, driver).close()

            assertEquals(0, driver.opened)
            assertFalse(location.exists())
        }
    }

    @Test
    fun `a closed pool lends no connection`() = runTest {
        val pool = testPool()
        pool.withWriter { it.createTable() }
        pool.close()

        val write = assertFailsWith<IllegalStateException> { pool.withWriter { } }
        val read = assertFailsWith<IllegalStateException> { pool.withReader { } }

        assertEquals("Database is closed", write.message)
        assertEquals("Database is closed", read.message)
    }

    @Test
    fun `closing twice is allowed`() = runTest {
        val pool = testPool()
        pool.withWriter { it.createTable() }

        pool.close()
        pool.close()
    }

    @Test
    fun `a connection in use closes when it comes back`() = runTest {
        val pool = testPool()

        pool.withWriter {
            it.createTable()
            pool.close()
            // Closing doesn't take the connection away from the coroutine using it.
            it.execute("INSERT INTO t (value) VALUES ('still open');")
        }

        assertFailsWith<IllegalStateException> { pool.withWriter { } }
    }

    @Test
    fun `delete removes the file and its sidecars`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)
            pool.withWriter { it.createTable() }
            pool.close()
            assertTrue(location.exists())

            location.delete()

            assertFalse(location.exists())
        }
    }

    @Test
    fun `negative reader count is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            Location.File(maxReaders = -1) { "test.db" }
        }

        assertEquals("Negative maxReaders: -1", error.message)
    }

    @Test
    fun `invalid WAL settings are rejected`() {
        val zeroCheckpoint = assertFailsWith<IllegalArgumentException> {
            Location.File(walAutoCheckpointBytes = 0) { "test.db" }
        }
        val negativeCheckpoint = assertFailsWith<IllegalArgumentException> {
            Location.File(walAutoCheckpointBytes = -1) { "test.db" }
        }
        val negativeSizeLimit = assertFailsWith<IllegalArgumentException> {
            Location.File(walSizeLimitBytes = -1) { "test.db" }
        }

        assertEquals("walAutoCheckpointBytes must be positive: 0", zeroCheckpoint.message)
        assertEquals("walAutoCheckpointBytes must be positive: -1", negativeCheckpoint.message)
        assertEquals("Negative walSizeLimitBytes: -1", negativeSizeLimit.message)
    }

    @Test
    fun `default WAL pragmas match Location File defaults`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)

            val [autoCheckpoint, sizeLimit] = pool.withWriter {
                val pageSize = it.single("PRAGMA page_size;").toLong()
                val expectedPages = (1024L * 1024 / pageSize).toString()
                assertEquals(expectedPages, it.single("PRAGMA wal_autocheckpoint;"))
                listOf(it.single("PRAGMA wal_autocheckpoint;"), it.single("PRAGMA journal_size_limit;"))
            }

            assertEquals("256", autoCheckpoint)
            assertEquals("0", sizeLimit)
            pool.close()
        }
    }

    @Test
    fun `custom WAL pragmas are applied and sub-page autocheckpoint clamps to one page`() = runTest {
        withTempFile(walAutoCheckpointBytes = 256L * 1024, walSizeLimitBytes = 262_144L) { location ->
            val pool = testPool(location)

            val [writerCheckpoint, writerLimit] = pool.withWriter {
                listOf(it.single("PRAGMA wal_autocheckpoint;"), it.single("PRAGMA journal_size_limit;"))
            }
            val [readerCheckpoint, readerLimit] = pool.withReader {
                listOf(it.single("PRAGMA wal_autocheckpoint;"), it.single("PRAGMA journal_size_limit;"))
            }

            assertEquals("64", writerCheckpoint)
            assertEquals("262144", writerLimit)
            assertEquals("64", readerCheckpoint)
            assertEquals("262144", readerLimit)
            pool.close()
        }

        withTempFile(walAutoCheckpointBytes = 100L) { location ->
            val pool = testPool(location)

            val autoCheckpoint = pool.withWriter { it.single("PRAGMA wal_autocheckpoint;") }

            assertEquals("1", autoCheckpoint)
            pool.close()
        }
    }

    @Test
    fun `walSizeLimitBytes of 0 truncates the WAL file after autocheckpoint and next write`() = runTest {
        withTempFile(walAutoCheckpointBytes = 16L * 1024, walSizeLimitBytes = 0) { location ->
            val pool = testPool(location)
            val walPath = Path("${location.path()}-wal")
            val payload = "a".repeat(4000)

            pool.withWriter { connection ->
                connection.createTable()
                connection.execute("BEGIN IMMEDIATE;")
                repeat(50) { connection.insert(payload) }
                connection.execute("COMMIT;")
            }

            val peakSize = SystemFileSystem.metadataOrNull(walPath)?.size ?: 0L
            assertTrue(peakSize > 64L * 1024, "Expected WAL to grow past 64 KiB, was $peakSize")

            pool.withWriter { connection ->
                connection.insert("small")
            }

            val afterSize = SystemFileSystem.metadataOrNull(walPath)?.size ?: 0L
            assertTrue(
                afterSize < peakSize,
                "Expected WAL to shrink after reset (peak=$peakSize, after=$afterSize)",
            )
            pool.close()
        }
    }

    @Test
    fun `File path producer is used to open and delete`() = runTest {
        withTempFile { temp ->
            var produced = 0
            val location = Location.File(maxReaders = 2) {
                produced += 1
                temp.path()
            }
            assertEquals(0, produced)

            val pool = testPool(location)
            pool.withWriter { it.createTable() }
            assertTrue(produced >= 1)
            pool.close()

            val beforeDelete = produced
            location.delete()
            assertTrue(produced > beforeDelete)
            assertFalse(temp.exists())
        }
    }

    @Test
    fun `NoSqlite path convenience opens and deletes the file`() = runTest {
        withTempFile { temp ->
            val db = NoSqlite(temp.path) { }
            db.write { }
            db.delete()
            assertFalse(temp.exists())
        }
    }

    @Test
    fun `write fails with Busy while another pool on the file holds the write lock`() = runTest {
        withTempFile { location ->
            val pool = testPool(location)
            pool.writeSql { createTable() }
            pool.withWriter { it.execute("PRAGMA busy_timeout = 0;") }
            val other = testPool(location)

            other.withWriter {
                it.execute("BEGIN IMMEDIATE;")
                assertFailsWith<NoSqliteException.Busy> { pool.writeSql { insert("blocked") } }
                it.execute("ROLLBACK;")
            }
            pool.writeSql { insert("retried") }

            assertEquals(listOf("retried"), pool.readSql { values() })
            other.close()
            pool.close()
        }
    }
}

internal suspend fun Connection.execute(sql: String) {
    statement(sql) { it.step() }
}

internal suspend fun Connection.createTable() = execute("CREATE TABLE t (id INTEGER PRIMARY KEY, value TEXT);")

internal suspend fun Connection.insert(value: String) = execute("INSERT INTO t (value) VALUES ('$value');")

internal suspend fun Connection.values(): List<String> = statement("SELECT value FROM t ORDER BY id;") { statement ->
    buildList { while (statement.step()) add(statement.getText(0)) }
}

internal suspend fun Connection.single(sql: String): String = statement(sql) { statement ->
    check(statement.step()) { "No row for $sql" }
    statement.getText(0)
}

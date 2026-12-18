package io.github.nailkhaf.todo.data

import io.github.nailkhaf.nosqlite.Location
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TaskRepositoryTest {
    private val repository = TaskRepository(Location.InMemory)

    private suspend fun titles(): List<Pair<String, Boolean>> = repository.tasks.first().map { it.title to it.done }

    /** The marked titles [text] finds, in order, with the marks written as `[` and `]`. */
    private suspend fun found(text: String): List<String> =
        repository.search(text).first().map { it.title.replace(MATCH_START, "[").replace(MATCH_END, "]") }

    @Test
    fun `added tasks are listed newest first`() = runTest {
        repository.add("milk")
        repository.add("bread")

        // byDone is (done ASC, id DESC); v7 ids rise with time, so bread is newer than milk.
        assertEquals(listOf("bread" to false, "milk" to false), titles())
    }

    @Test
    fun `done tasks move after open ones newest first within each group`() = runTest {
        repository.add("milk")
        repository.add("bread")
        repository.add("eggs")

        repository.toggle(repository.tasks.first().single { it.title == "milk" })
        repository.toggle(repository.tasks.first().single { it.title == "eggs" })

        assertEquals(
            listOf("bread" to false, "eggs" to true, "milk" to true),
            titles(),
        )
    }

    @Test
    fun `toggling twice reopens a task`() = runTest {
        repository.add("milk")
        repository.toggle(repository.tasks.first().single())

        repository.toggle(repository.tasks.first().single())

        assertEquals(listOf("milk" to false), titles())
    }

    @Test
    fun `delete removes one task and clearDone every done one`() = runTest {
        for (title in listOf("milk", "bread", "eggs", "tea")) repository.add(title)
        val tasks = repository.tasks.first()
        val milk = tasks.single { it.title == "milk" }
        val bread = tasks.single { it.title == "bread" }
        val eggs = tasks.single { it.title == "eggs" }
        repository.toggle(milk)
        repository.toggle(bread)

        repository.delete(eggs)
        repository.clearDone()

        assertEquals(listOf("tea" to false), titles())
    }

    @Test
    fun `search finds titles with a word starting with each typed word and marks the words`() = runTest {
        for (title in listOf("Buy milk", "Pick up Milka chocolate", "Call the plumber")) repository.add(title)

        // Buy milk is shorter, so its match ranks higher.
        assertEquals(listOf("Buy [milk]", "Pick up [Milka] chocolate"), found("mil"))
        assertEquals(listOf("[Pick] up Milka [chocolate]"), found("choc, pi"))
        assertEquals(emptyList(), found("milk plumber"))
    }

    @Test
    fun `search ignores case and accents`() = runTest {
        repository.add("Book flight to Málaga")

        assertEquals(listOf("Book flight to [Málaga]"), found("MALAGA"))
    }

    @Test
    fun `search orders equal matches open first newest first`() = runTest {
        for (title in listOf("mild salsa", "mild curry", "mild cheese")) repository.add(title)
        repository.toggle(repository.tasks.first().single { it.title == "mild salsa" })

        assertEquals(listOf("[mild] cheese", "[mild] curry", "[mild] salsa"), found("mil"))
    }

    @Test
    fun `search for text without letters or digits finds nothing`() = runTest {
        repository.add("milk")

        assertEquals(emptyList(), found(" - "))
    }
}

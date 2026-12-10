package io.github.nailkhaf.todo.data

import io.github.nailkhaf.nosqlite.Collection
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Task(val id: Uuid, val title: String, val done: Boolean = false)

internal object Tasks : Collection("tasks") {
    val byDone = index {
        "done".asc
        "id".desc
    }

    /** Every task: open ones first, newest first within each group. */
    fun openFirst() = byDone { }

    /** The tasks that are done. */
    fun done() = byDone { "done" eq true }
}

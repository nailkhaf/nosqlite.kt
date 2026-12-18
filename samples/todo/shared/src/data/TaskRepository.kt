package io.github.nailkhaf.todo.data

import io.github.nailkhaf.nosqlite.NoSqlite
import io.github.nailkhaf.nosqlite.Location
import io.github.nailkhaf.nosqlite.delete
import io.github.nailkhaf.nosqlite.insert
import io.github.nailkhaf.nosqlite.observe
import io.github.nailkhaf.nosqlite.update
import io.github.nailkhaf.nosqlite.write
import kotlinx.coroutines.flow.Flow
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** The tasks, stored in a nosqlite database at [location]. */
class TaskRepository(location: Location) {
    private val db = NoSqlite(location) { +Tasks }

    /** Open tasks first, newest first within each group. */
    val tasks: Flow<List<Task>> = with(db) { Tasks.openFirst().observe<Task>() }

    /**
     * The tasks with a title word starting with each word of [text], best match first, then open ones first and
     * newest first; each matched word in the title is marked. Text without letters or digits finds nothing.
     */
    fun search(text: String): Flow<List<TaskFound>> = with(db) {
        Tasks.matching(Tasks.words(text)).observe<TaskFound> {
            orderBy {
                "done".asc
                "id".desc
            }
        }
    }

    // Uuid.generateV7() is still experimental.
    @OptIn(ExperimentalUuidApi::class)
    suspend fun add(title: String) {
        db.write { Tasks.insert(Task(Uuid.generateV7(), title)) }
    }

    suspend fun toggle(task: Task) {
        db.write { Tasks.byId(task.id).update(task.copy(done = !task.done)) }
    }

    suspend fun delete(task: Task) {
        db.write { Tasks.byId(task.id).delete() }
    }

    suspend fun clearDone() {
        db.write { Tasks.done().delete() }
    }
}

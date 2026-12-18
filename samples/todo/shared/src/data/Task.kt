package io.github.nailkhaf.todo.data

import io.github.nailkhaf.nosqlite.Collection
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Task(val id: Uuid, val title: String, val done: Boolean = false)

/** A task a search found, with each matched word of its [title] between [MATCH_START] and [MATCH_END]. */
@Serializable
data class TaskFound(val document: Task, val title: String)

/** The marks around a matched word in [TaskFound.title]: control characters, which a typed title doesn't hold. */
const val MATCH_START = "\u0002"
const val MATCH_END = "\u0003"

internal object Tasks : Collection("tasks") {
    val byDone = index {
        "done".asc
        "id".desc
    }

    /** A full-text index on the title: whole words, case and accents ignored. */
    val byTitle = search("title")

    /** Every task: open ones first, newest first within each group. */
    fun openFirst() = byDone { }

    /** The tasks that are done. */
    fun done() = byDone { "done" eq true }

    /** What the default tokenizer, Unicode61, splits words on. */
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")

    /** The words of [text] a search looks for, each the start of a word in a title. */
    fun words(text: String): List<String> = text.split(nonWord).filter { it.isNotEmpty() }

    /** The tasks with a title word starting with each of [words], best match first, the matched words marked. */
    fun matching(words: List<String>) = byTitle {
        for (word in words) word.prefix
        highlight("title", MATCH_START, MATCH_END)
    }
}

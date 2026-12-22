package io.github.nailkhaf.nosqlite

import kotlin.uuid.Uuid

/**
 * An SQLite index on a [Collection]: a declared index over document fields ([Many]), a declared full-text index
 * ([Search]), or the built-in unique index on every document's `id` ([Id]). Declared indexes are synced when the
 * database opens; each one's name is `nsq_idx_<collection>_<hash>`, so a changed index is dropped and created again
 * and a removed one dropped.
 */
public sealed class Index(
    internal val collection: Collection,
    internal val keys: List<Order>,
    internal val where: Where?,
) {
    internal abstract val name: String

    override fun toString(): String {
        val fields = keys.joinToString(", ") { if (it.descending) "${it.path} desc" else "${it.path}" }
        return "index ${collection.name}($fields)" + (where?.let { " where $it" } ?: "")
    }

    /** A non-unique index over declared document fields; calling it with a condition returns a [Lookup.Many]. */
    public class Many internal constructor(
        collection: Collection,
        keys: List<Order>,
        where: Where?,
    ) : Index(collection, keys, where) {
        init {
            require(keys.isNotEmpty()) { "Index without fields" }
        }

        /** What the index is made of, as SQL: the part of `CREATE INDEX` after its table. */
        internal val definition: String =
            keys.joinToString(", ", prefix = "(", postfix = ")") {
                if (it.descending) "${it.path.sql} DESC" else it.path.sql
            } + (where?.let { " WHERE ${it.render(inline = true).sql}" } ?: "")

        override val name: String = indexName(collection.name, fnv1a64(definition))

        /**
         * The indexed documents [where] matches, as a [Lookup.Many]; an empty block matches every indexed document.
         * Reads without `orderBy` follow this index's keys, or their reverse when [reversed], leaving out the leading
         * keys that a condition fixes with `eq`. Declare a function next to the index for each way it is meant to be
         * used, and check its plan once with `explain`:
         * ```
         * val byDue = index { time("due").asc }
         * fun dueBefore(dayEnd: Instant) = byDue { time("due") lt dayEnd }
         * ```
         */
        public operator fun invoke(reversed: Boolean = false, where: Condition): Lookup.Many =
            Lookup.Many(this, whereOrNull(where), reversed)
    }

    /**
     * The built-in unique index on every document's `id`, exposed as [Collection.byId]; calling it with a [Uuid]
     * returns a [Lookup.Id], and calling it with no id returns a [Lookup.Many] ordered by `id`.
     */
    public class Id internal constructor(collection: Collection) :
        Index(collection, listOf(Order(Path(ID), descending = false)), where = null) {
        override val name: String = indexName(collection.name, ID)

        /** The document of this collection with [value] as its id. */
        public operator fun invoke(value: Uuid): Lookup.Id = Lookup.Id(collection, value)

        /**
         * Every document of this collection, ordered by `id` (or `id` descending when [reversed]) when no `orderBy` is
         * set.
         */
        public operator fun invoke(reversed: Boolean = false): Lookup.Many = Lookup.Many(this, where = null, reversed)
    }

    /**
     * A full-text index over [fields], declared with `search(...)`; calling it with words returns a [Lookup.Search]. It
     * is an FTS5 table that holds only the index, keyed by each document's rowid, and reads the text from a view of the
     * fields when a search marks it, so the text is not stored twice. Triggers stored in the file keep it in sync with
     * every write, and it is named like a declared index, so a changed one is dropped and built again when the
     * database opens.
     */
    public class Search internal constructor(
        collection: Collection,
        internal val fields: List<Path>,
        internal val tokenizer: Tokenizer,
    ) : Index(collection, keys = listOf(Order(Rank, descending = false)), where = null) {
        /** The FTS5 table's columns, `c0`, `c1`, …, one per field in order: field names can be FTS5 keywords. */
        internal val columns: List<String> = fields.indices.map { "c$it" }

        // The name hashes the definition with a stand-in for the view, whose name comes from it.
        override val name: String =
            indexName(collection.name, fnv1a64(fields.joinToString(", ") { it.sql } + " " + definition("view")))

        /** The view of each document's rowid, `doc`, and its fields as [columns], that FTS5 reads the text from. */
        internal val view: String = searchView(name)

        /** What the index is made of, as SQL: the part of `CREATE VIRTUAL TABLE` after `USING`. */
        internal val definition: String = definition(view)

        private fun definition(content: String): String =
            "fts5(${columns.joinToString(", ")}, content = '$content', content_rowid = 'doc', " +
                "tokenize = '${tokenizer.sql.replace("'", "''")}')"

        override fun toString(): String = "search ${collection.name}(${fields.joinToString(", ")}) $tokenizer"

        /**
         * The documents whose indexed fields hold [word] and every one of [words], in any field and any order, that
         * also match [where], as a [Lookup.Search]; reads come best match first, every field weighted the same. Each
         * entry is quoted, so any text is safe to pass, and one with several words is a phrase:
         * `byText("new york", "pizza")` finds the two words side by side, and `pizza` anywhere. Each entry matches as
         * the [tokenizer] reads it, whole words for [Tokenizer.Unicode61], any part for [Tokenizer.Trigram]. For words
         * that come from the user's text, prefixes, alternatives, words to leave out, a single field or field
         * weights, write them in the block of the other overload. Declare a function next to the index for each way
         * it is meant to be used:
         * ```
         * val byText = search("title", "body")
         * fun active(word: String) = byText(word) { "archived" eq false }
         * ```
         */
        public operator fun invoke(word: String, vararg words: String, where: Condition = {}): Lookup.Search =
            Lookup.Search(index = this, where = whereOrNull(where), terms = (listOf(word) + words).map(Term::Word))

        /**
         * The documents that match every one of the [terms] written in its block, and also [where], as a
         * [Lookup.Search]; reads come best match first, by the block's field weights. A word may be the start of a
         * longer one, `anyOf` matches any of several forms, a document matching more of them ranking higher, `noneOf`
         * leaves out the documents holding its terms, and `field` looks for its terms in one field; see [SearchScope]:
         * ```
         * fun active(words: List<String>) = byText(where = { "archived" eq false }) {
         *     for (word in words) anyOf { word.word; word.prefix }
         *     weight("title", 2)
         * }
         * ```
         */
        public operator fun invoke(where: Condition = {}, terms: SearchScope.() -> Unit): Lookup.Search {
            val scope = SearchScope().apply(terms)
            return Lookup.Search(
                index = this,
                where = whereOrNull(where),
                terms = scope.terms,
                weights = scope.weights,
                marks = scope.marks,
            )
        }
    }
}

/**
 * How an [Index.Search] splits text into the terms it indexes and searches, one of SQLite's FTS5 tokenizers. Each
 * ignores case. A changed tokenizer or option is a changed index, built again when the database opens.
 */
public sealed class Tokenizer {
    /** The tokenizer as FTS5's `tokenize` option reads it. */
    internal abstract val sql: String

    override fun toString(): String = sql

    /**
     * Whole words, split at anything that isn't a letter or a digit, or one of [tokenChars]: with `"+#"`, `C++` and
     * `C#` are words of their own. Fits any language that separates words with spaces. [removeDiacritics] decides
     * whether accents count; by default they don't, so `cafe` finds `Café`.
     */
    public class Unicode61(
        public val removeDiacritics: RemoveDiacritics = RemoveDiacritics.All,
        public val tokenChars: String = "",
    ) : Tokenizer() {
        override val sql: String = unicode61(removeDiacritics, tokenChars)
    }

    /** [Unicode61] with the same options, with English words reduced to their stem, so `running` finds `run`. */
    public class Porter(
        public val removeDiacritics: RemoveDiacritics = RemoveDiacritics.All,
        public val tokenChars: String = "",
    ) : Tokenizer() {
        override val sql: String = "porter " + unicode61(removeDiacritics, tokenChars)
    }

    /**
     * Any run of three characters or more inside a word: `vied` finds `Oviedo`. Fits search as you type and text
     * without spaces; its index is several times larger. A word of one or two characters finds nothing on its own and
     * is ignored next to longer words. Accents are ignored unless [removeDiacritics] is false.
     */
    public class Trigram(public val removeDiacritics: Boolean = true) : Tokenizer() {
        override val sql: String = "trigram remove_diacritics ${if (removeDiacritics) 1 else 0}"
    }

    /** Which accents [Unicode61] and [Porter] ignore, FTS5's `remove_diacritics` modes 0, 1 and 2. */
    public enum class RemoveDiacritics(internal val mode: Int) {
        /** Accents count: `cafe` doesn't find `Café`. */
        None(0),

        /** Accents are ignored on letters with one, and count on letters with more than one, such as `ǘ`. */
        Single(1),

        /** Every accent is ignored. */
        All(2),
    }
}

/** FTS5's unicode61 tokenizer with these options; `tokenchars` is quoted, its quotes doubled. */
private fun unicode61(removeDiacritics: Tokenizer.RemoveDiacritics, tokenChars: String): String =
    "unicode61 remove_diacritics ${removeDiacritics.mode}" +
        if (tokenChars.isEmpty()) "" else " tokenchars '${tokenChars.replace("'", "''")}'"

/** Prefix of every SQLite object nosqlite creates. */
internal const val PREFIX: String = "nsq_"

/** Prefix of every index. A collection name cannot start with `idx`, so no table is `nsq_idx...`. */
internal const val INDEX_PREFIX: String = "${PREFIX}idx_"

/** The view a full-text index named [name] reads its text from. */
internal fun searchView(name: String): String = "${name}_text"

/** [INDEX_PREFIX], the collection name, `_`, then [suffix]. Quote the result with [identifier] in SQL. */
internal fun indexName(collection: String, suffix: String): String = "$INDEX_PREFIX${collection}_$suffix"

/** [PREFIX], the collection name, `_`, then [suffix]. Triggers have their own namespace. */
internal fun triggerName(collection: String, suffix: String): String = "$PREFIX${collection}_$suffix"

/** [PREFIX] plus the collection name: the table, unquoted. */
internal fun tableName(collection: String): String = "$PREFIX$collection"

/** The 64-bit FNV-1a hash of [text] as 16 hex digits: short, and the same on every platform. */
internal fun fnv1a64(text: String): String {
    var hash = 0xcbf29ce484222325uL
    for (byte in text.encodeToByteArray()) {
        hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
    }
    return hash.toString(16).padStart(16, '0')
}

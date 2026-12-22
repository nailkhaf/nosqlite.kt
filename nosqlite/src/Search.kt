package io.github.nailkhaf.nosqlite

/** What a search looks for, built in [SearchScope]. */
internal sealed class Term {
    /** [text] as whole words; text of several words is a phrase. */
    class Word(val text: String) : Term()

    /** Words starting with [text]; with several words, a phrase whose last word is a start. */
    class Prefix(val text: String) : Term()

    /** Any one of [terms]. */
    class AnyOf(val terms: List<Term>) : Term()

    /** None of [terms]. */
    class NoneOf(val terms: List<Term>) : Term()

    /** Every one of [terms], in [field]. */
    class InField(val field: Path, val terms: List<Term>) : Term()
}

/** A field a search returns with its matched words marked, built in [SearchScope]. */
internal sealed class Mark(val field: Path) {
    /** The whole field, each matched word between [start] and [end]. */
    class Highlight(field: Path, val start: String, val end: String) : Mark(field)

    /** About [words] words of the field around its matches, marked as in [Highlight], [cut] where text is left out. */
    class Snippet(field: Path, val start: String, val end: String, val cut: String, val words: Int) : Mark(field)
}

/**
 * A read of a [Lookup.Search], for [Queries.searchSql]: the [index] to search, the [terms] every document found
 * matches, the field [weights] of its rank, the fields it [marks], and the read's [query] with the lookup's condition
 * and order.
 */
internal class SearchQuery(
    val index: Index.Search,
    val terms: List<Term>,
    val weights: Map<Path, Int>,
    val marks: List<Mark>,
    val query: Query,
)

/**
 * Builds what a search looks for, each term written as a statement, as in `orderBy`'s block:
 * ```
 * "what".word                                  // the whole word
 * "categ".prefix                               // any word starting with it: category, categories
 * anyOf { "кошка".word; "кошк".prefix }        // either; a document matching more of them ranks higher
 * noneOf { "java".word; "scala".word }         // neither: a document holding one of them is left out
 * field("title") { "sqlite".word }             // only in title
 * weight("question", 2)                        // a match in question counts twice as much as one elsewhere
 * highlight("question", "<b>", "</b>")         // the question, matched words marked
 * snippet("answer", "<b>", "</b>")             // about ten words of the answer around its matches
 * ```
 * Every term written in the block must match, in any order and, outside a `field`, in any field. Each one is quoted,
 * so any text is safe to pass. A term the tokenizer reads as nothing, such as `-`, is ignored next to words and inside
 * an `anyOf` or a `noneOf`; a block without terms, or an `anyOf` or a `field` without any or with only such terms,
 * matches nothing. A search with only `noneOf` terms matches nothing, and a `noneOf` without terms leaves nothing out.
 */
@QueryDsl
public class SearchScope internal constructor() : TermScope() {
    internal val weights: Map<Path, Int>
        field = mutableMapOf()

    /**
     * None of the terms written in [block]: `noneOf { "java".word; "scala".word }` leaves out every document that holds
     * either. Its terms neither rank nor mark the documents found. It narrows what the block's other terms find, so on
     * its own it finds nothing.
     */
    public fun noneOf(block: TermScope.() -> Unit) {
        add(Term.NoneOf(TermScope().apply(block).terms))
    }

    /**
     * How much a match in [field], one of the index's fields, counts toward a document's rank, against 1 for every
     * field not given a weight: `weight("question", 2)` ranks a match in `question` above the same match elsewhere.
     * Only the weights' ratio counts: `3` for one field and `2` for another ranks a match in the first 1.5 times as
     * high. A weight for a field the index doesn't have changes nothing.
     */
    public fun weight(field: String, weight: Int) {
        weights[Path(field)] = weight
    }

    internal val marks: List<Mark>
        field = mutableListOf()

    /**
     * Returns [field], one of the index's fields, with every word the search matched between [start] and [end]:
     * `highlight("question", "<b>", "</b>")`. A search with marks reads each document found as a JSON object of the
     * document, under `document`, and each marked field under its name, so it decodes into a class such as
     * `CardFound(val document: Card, val question: String)`. Mark a field once; a field the index doesn't have comes
     * back empty.
     */
    public fun highlight(field: String, start: String, end: String) {
        marks += Mark.Highlight(field = Path(field), start = start, end = end)
    }

    /**
     * Returns about [words] words of [field], at most 64, around the words the search matched, marked as with
     * [highlight], with [cut] where the field's text goes on: `snippet("answer", "<b>", "</b>")` gives
     * `…two <b>cats</b> and a dog…`. A field without a match gives its start.
     */
    public fun snippet(field: String, start: String, end: String, cut: String = "…", words: Int = 10) {
        marks += Mark.Snippet(field = Path(field), start = start, end = end, cut = cut, words = words)
    }
}

/** The terms of a search, or of an `anyOf`, a `noneOf` or a `field` in it; see [SearchScope]. */
@QueryDsl
public open class TermScope internal constructor() {
    internal val terms: List<Term>
        field = mutableListOf()

    /** This text as whole words, matched as the index's tokenizer reads it; text of several words is a phrase. */
    public val String.word: Unit get() = add(Term.Word(this))

    /**
     * Words starting with this text, so `"categ".prefix` finds `category`; text of several words is a phrase whose last
     * word is a start. Text with no letters or digits, such as `""`, matches nothing.
     */
    public val String.prefix: Unit get() = add(Term.Prefix(this))

    /**
     * Any one of the terms written in [block]: `anyOf { "request".word; "requests".word }`. Their scores add up, so a
     * document matching several of them ranks above one matching only one.
     */
    public fun anyOf(block: TermScope.() -> Unit) {
        add(Term.AnyOf(TermScope().apply(block).terms))
    }

    /**
     * Every one of the terms written in [block], in [field], one of the index's fields:
     * `field("title") { "sql".prefix }` finds the documents with a word starting with `sql` in `title`. A field the
     * index doesn't have holds nothing.
     */
    public fun field(field: String, block: TermScope.() -> Unit) {
        add(Term.InField(field = Path(field), terms = TermScope().apply(block).terms))
    }

    internal fun add(term: Term) {
        terms += term
    }
}

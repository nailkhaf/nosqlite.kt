# nosqlite

A Kotlin Multiplatform document store on SQLite JSONB with kotlinx.serialization.

> [!WARNING]
> nosqlite is experimental, an early 0.0.x library, and not ready for production. The public API and the on-disk
> storage format may change between releases, with no migration path. Don't store data in it that you can't afford
> to lose.

Documents are JSON objects stored as JSONB, one STRICT table per collection. Each read decodes them into the
`@Serializable` class it asks for, and an update is a JSON merge patch, so fields the app doesn't know yet, such as
ones a newer backend sent, survive it. Fields are named by their JSON keys (`"age"`, `"name.last"`), and a document
is addressed by its `id`.

- JVM, Android and iOS (arm64, simulator arm64)
- One writer and several `query_only` readers in WAL mode; read and write transactions with nested savepoints
- Composite and partial indexes on JSON fields, synced when the database opens, plus an index on every document's id
- Full-text search (SQLite FTS5) on chosen fields, best match first, through indexes synced when the database opens
  and kept current by triggers
- Queries with filters, array conditions, field selection, ordering, `limit` and `offset`; lookups by index and by id;
  query plans with `explain`
- Reading one row at a time from an open cursor (`stream`)
- `observe` flows that read again after each committed write to the collections they read
- Optional change tracking: a tracked collection appends each insert, update and delete to a queue, which can be observed

## Installation

[![Maven Central](https://img.shields.io/maven-central/v/io.github.nailkhaf/nosqlite)](https://central.sonatype.com/artifact/io.github.nailkhaf/nosqlite)

nosqlite is available on [Maven Central](https://central.sonatype.com/artifact/io.github.nailkhaf/nosqlite) as one
Kotlin Multiplatform library. Change tracking is part of that artifact. With the Kotlin toolchain, in `module.yaml`:

```yaml
dependencies:
  - io.github.nailkhaf:nosqlite:<version>
```

With Gradle:

```kotlin
// build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.nailkhaf:nosqlite:<version>")
        }
    }
}
```

Documents are encoded with kotlinx.serialization. The library exports `kotlinx-serialization-json`, and the compiler
plugin still has to be enabled (`settings.kotlin.serialization: json` with the Kotlin toolchain, `plugin.serialization`
with Gradle).

## Example

```kotlin
import io.github.nailkhaf.nosqlite.*
import io.github.nailkhaf.nosqlite.Collection // kotlin.collections.Collection wins over a star import
import kotlin.uuid.Uuid

@Serializable
data class Name(val first: String, val last: String)

@Serializable
data class User(val id: Uuid, val email: String, val name: Name, val age: Int, val tags: List<String> = emptyList())

object Users : Collection("users") {
    val byAge = index("age")
    val byName = index("name.last", "name.first")

    fun byLastName(last: String) = byName { "name.last" eq last }
}

val db = NoSqlite({ "app.db" }) { +Users }

val adaId = Uuid.generateV7()
val alanId = Uuid.generateV7()

db.write {
    Users.insert(User(adaId, "ada@example.com", Name("Ada", "Lovelace"), 36, listOf("kotlin")))
    Users.upsert(User(alanId, "alan@example.com", Name("Alan", "Turing"), 41))
    Users.byId(alanId).update(User(alanId, "alan@example.com", Name("Alan", "Turing"), 42))
    Users.delete { "age" lt 18 }
}

db.read {
    val ada: User? = Users.byId(adaId).get<User>()
    val raw: JsonObject? = Users.byId(adaId).get<JsonObject>()
    val lovelaces: List<User> = Users.byLastName("Lovelace").list<User>()
    val adults: List<User> = Users.list<User> {
        where {
            "age" gte 18
            "tags" contains "kotlin"
        }
        orderBy {
            "age".desc
            "name.last".asc
        }
        limit(20)
    }
    val count: Long = Users.count { "age" gte 18 }
    val hasAdults: Boolean = Users.exists { "age" gte 18 }
    Users.stream<User>().collect { println(it) }
}

with(db) {
    Users.observe<User> { where { "age" gte 18 } }.collect { adults -> render(adults) }
    Users.byId(adaId).observe<User>().collect { ada -> render(ada) }
}
```

## Guide

### Collections

A collection is a name and its indexes. Declare each one as an object extending `Collection`, `object Notes :
Collection("notes")`, and declare its indexes there with `index(...)`. A database lists the collections it serves,
`NoSqlite({ "app.db" }) { +Users }`, and creates their tables and indexes on the first `read` or `write`.
A collection's table is `nsq_<collection>`, its indexes are `nsq_idx_<collection>_` plus a suffix, and its triggers
are `nsq_<collection>_` plus a suffix. A full-text index is a table named like an index, with FTS5's own tables and
its triggers named after it. Collection names can't start with `idx`.
Using a collection it doesn't list fails with `NoSqliteException.CollectionNotDeclared`.
A collection's name is permanent. Opening a database without listing a collection leaves that collection's table
and documents in place.

`NoSqlite()` without a path is in memory. `NoSqlite(location, driver, dispatcher) { }` takes a `Location.File` with
its number of readers, WAL settings (`walAutoCheckpointBytes`, 1 MiB by default, and `walSizeLimitBytes`, 0 by default
to truncate `-wal` when the WAL resets after a checkpoint), an `SQLiteDriver` and the dispatcher connections run on,
`Dispatchers.IO` by default.
`Location.File` and `NoSqlite(path)` take a path as `() -> String`, so Android can defer `filesDir` until a
connection opens: `Location.File { filesDir.resolve("app.db").path }`, or
`NoSqlite({ filesDir.resolve("app.db").path }) { }`.
The driver's SQLite must be 3.51 or newer, for JSONB and `jsonb_each()`; the default `BundledSQLiteDriver` ships 3.53,
and an older one fails to open with `NoSqliteException.UnsupportedSqlite`.
`db.close()` closes its connections; `db.delete()` closes them and deletes the file with its WAL sidecars.

### Fields

A field is its JSON key, as stored: `"age"`, `"name.last"` for a nested object, and the serial name of a property
renamed with `@SerialName`. Keys are identifiers. The document id is the JSON key `id`, so a property that serializes
under another name is not the id.

### Time fields

A `kotlin.time.Instant` is stored as ISO 8601 text with as many fraction digits as it needs: `09:00:00Z`,
`09:00:00.500Z`, `09:00:00.481457430Z`. As text these sort wrong, since `"…00Z"` comes after `"…00.500Z"`. Write
`time("field")` where the field is used, in an index, in `where` and in `orderBy`, and it is indexed, compared and
sorted by time there:

```kotlin
@Serializable
data class Schedule(val due: Instant)

@Serializable
data class Card(val id: Uuid, val answer: String, val schedule: Schedule)

object Cards : Collection("cards") {
    // cards that have an answer, in the order they come due
    val activeByDue = index(where = { "answer" neq "" }) { time("schedule.due").asc }

    fun dueBefore(dayEnd: Instant) = activeByDue { time("schedule.due") lt dayEnd }
}

db.read {
    Cards.dueBefore(dayEnd).list<Card>()                        // in time order, through the index
    Cards.dueBefore(dayEnd).count()
    Cards.list<Card> { orderBy { time("schedule.due").desc } }  // latest first
}
```

A time compares with `eq`, `neq`, `gt`, `gte`, `lt`, `lte` and `isIn` and an `Instant`, and with `eq null` and
`neq null` as any field. It sorts with `.asc` and `.desc`, and a lookup with no `orderBy` reads in its index's time
order. An index takes a time in its key block, at any position: `index { "deck".asc; time("schedule.due").desc }`.

Each use needs its own `time()`. Without it the field is text there: `"schedule.due".asc` sorts the stored text, and
a condition takes no `Instant`, so `"schedule.due" lt dayEnd` doesn't compile.

A time is read as SQLite's `unixepoch(field, 'subsec')`: seconds, to the millisecond. Two times in the same
millisecond are equal, so `09:00:00.481457430Z` equals `09:00:00.481Z`. SQLite rounds to the nearest millisecond, and
reads the `Instant` a condition takes the same way, so a stored time always equals the `Instant` it was stored from.
A null or missing time is null, as for any field, and so is a value SQLite can't read as a time: a number, other
text, or a year after 9999.

### Indexes

`index("age")` takes one field or several, in order, and an optional `where` that makes the index partial:
`index("nickname", where = { "active" eq true })`. For mixed sort directions, pass a key block:
`index { "done".asc; "id".desc }` (also with an optional `where`). Each index is named
`nsq_idx_<collection>_` plus a hash of its definition, so a changed index is dropped and created again when the
database opens, and a removed one dropped.

Every collection also has a built-in index on `id`, exposed as `byId` (named `nsq_idx_<collection>_id`), which is not
declared.

Calling an index with a condition block makes a lookup: the indexed documents the condition matches, read in the
index's order. Write a function next to the index for each way it is meant to be used, so the condition that fits
the index is written once:

```kotlin
object Cards : Collection("cards") {
    val activeByDue = index(where = { "answer" neq "" }) { time("schedule.due").asc }

    fun activeByDue(due: Instant) = activeByDue { time("schedule.due") lt due }
}

db.read { Cards.activeByDue(now).list<Card> { limit(20) } }
```

The block is required. An empty one, `Cards.activeByDue { }`, matches every indexed document, as `Users.byId()`
matches every document, and a partial index's own `where` is part of every lookup. Reads without `orderBy` follow
the index's keys (or their reverse with `reversed = true`), leaving out the leading keys a condition fixes with `eq`,
so SQLite walks the index and never sorts. A lookup finds any number: `list<T> { }`, `count { condition }`,
`exists { condition }`, `update(value)` and `delete()` return the documents, how many there were, or whether any
matched, and `stream<T> { }` and `observe<T> { }` stream or observe them, as on a collection. Nothing ties the
block to the index when the code compiles, so [check each function's plan](#checking-a-query-plan) once.

With `Uuid.generateV7()` ids, `Users.byId().list<User>()` reads in creation order, and `Users.byId(reversed = true)`
newest first, through the built-in `id` index without sorting. A composite index ending in `id`, such as
`val byDone = index { "done".asc; "id".desc }`, does the same for its lookups: `Tasks.byDone { }.observe<Task>()` and
`Tasks.byDone { "done" eq false }.list<Task>()` never sort, and need no `orderBy`. For large lists, prefer keyset
pagination over `offset`: `Users.byId().list<User> { where { "id" gt lastId }; limit(20) }` seeks directly into the
`id` index, and `Users.byName { "name.last" eq "Lovelace"; "name.first" gt "Ada" }.list<User>()` seeks both columns
of a composite index.

### Full-text indexes

`search("title", "body")` declares a full-text index on those fields, next to the collection's other indexes, and
calling it with words, or with a block of terms, searches it:

```kotlin
object Notes : Collection("notes") {
    val byText = search("title", "body")                          // whole words, case and accents ignored
    val titles = search("title", tokenizer = Tokenizer.Trigram()) // any part of a word, 3 characters or more

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")               // what Unicode61 splits words on
    fun active(text: String) = byText(where = { "archived" eq false }) {
        val [excluded, included] = text.split(' ').partition { it.startsWith("-") } // -word leaves out a word
        for (word in included.flatMap { it.split(nonWord) }) if (word.isNotEmpty()) anyOf { word.word; word.prefix }
        noneOf { for (word in excluded.flatMap { it.split(nonWord) }) if (word.isNotEmpty()) word.word }
        weight("title", 2)                                        // a match in the title counts twice
    }
}

db.read {
    Notes.byText("sqlite", "json").list<Note>()                // both words, best match first
    Notes.byText("new york", "pizza").list<Note>()             // a phrase and a word
    Notes.byText { "json".word; "categ".prefix }.list<Note>()  // json, and a word starting with categ
    Notes.byText { "kotlin".word; noneOf { "java".word } }.list<Note>() // kotlin, but not java
    Notes.byText { field("title") { "json".word } }.list<Note>()        // json in the title only
    Notes.active(text).list<Note> { limit(20) }
    Notes.byText("invoice").list<Note> { orderBy { time("updatedAt").desc } } // the newest of equal rank first
    Notes.titles("vied").list<Note>()                          // finds "Oviedo"
}
```

A search finds the documents whose indexed fields hold every one of its words, in any field and any order, that also
match its optional condition: the block after the words, or `where = { }` before a block of terms. The library splits
nothing: the caller decides what the words are. Each entry is quoted, so any text a user typed is safe to pass and
operators such as `AND` or `*` are plain words; an entry of several words is a phrase, found only with those words side
by side and in that order.

In a block of terms, `"json".word` is a whole word, as words passed directly are, `"categ".prefix` any word starting
with it, and `anyOf { }` any one of the terms in its block. Every term the block writes must match. A document matching
more of an `anyOf`'s terms ranks higher, so `anyOf { "cat".word; "cat".prefix }` finds `Cat` and `Category`, `Cat`
first. `noneOf { }` leaves out every document holding any of the terms in its block, terms that neither rank nor mark
the documents found: `noneOf { "java".word; "scala".word }` finds neither. FTS5 can only leave terms out of others, so
a search with only `noneOf` terms finds nothing, and a `noneOf` without terms leaves nothing out. `field("title") { }`
matches the terms of its block only in `title`; it goes anywhere a term does, inside `anyOf` and `noneOf` too, and a
field the index doesn't have holds nothing.

A term with no letters or digits, such as `-` (or, in a trigram index, one shorter than three characters), is ignored
next to other words and inside an `anyOf` or a `noneOf`, but an `anyOf` or a `field` left with no terms, an empty
block, or only such terms find nothing. FTS5 can't leave out a group the tokenizer reads as nothing, so the app splits
typed text into words of letters and digits first, as `active` does above, which also turns a typed `-word` into a
`noneOf`.

A search is only read: `list`, `firstOrNull`, `count`, `exists`, `stream`, `observe` and `explain` work as for an
index, and its query block adds `where`, `select`, `orderBy`, `limit` and `offset`; to change documents, use an index or
`byId`. Documents
always come best match first, by FTS5's `bm25` rank, and an `orderBy` orders those of equal rank, such as
`orderBy { "id".desc }` for the newest first; SQLite then sorts the matches, where without one FTS5 hands them over in
rank order. Every field weighs the same, unless the block of terms gives one a weight: with `weight("title", 2)` a
match in `title` counts twice as much as one in a field without a weight. Weights are whole numbers and only their
ratio counts, so `3` for one field and `2` for another ranks the first 1.5 times as high. A search never reads the
whole collection: SQLite finds the matches in the full-text index and reads each of them by rowid, and its condition
is checked on those.

The block of terms can also mark the words a search matched. `highlight("title", "<b>", "</b>")` returns the whole
field with each matched word between the two marks, and `snippet("body", "<b>", "</b>")` about ten words of the field
around its matches, marked the same way, with `…` where text is cut (`cut` and `words`, at most 64, change these); a
field without a match gives its start. A search with marks reads each document as a JSON object of the document, under
`document`, and each marked field under its name, so it decodes into a class of your own:

```kotlin
@Serializable
data class NoteFound(val document: Note, val title: String, val body: String)

Notes.byText {
    for (word in words) anyOf { word.word; word.prefix }                // words split as in `active`
    highlight("title", "<b>", "</b>")
    snippet("body", "<b>", "</b>")
}.list<NoteFound> { limit(20) }
```

Only the named fields are indexed. A field that holds an array or an object is indexed as its JSON text, so each
string in `"tags"` is a word, and a number or a boolean as its text. The tokenizer decides what a word is:

- `Tokenizer.Unicode61()`, the default: whole words in any language that separates them with spaces, case and accents
  ignored, so `cafe` finds `Café`.
- `Tokenizer.Porter()`: as `Unicode61`, with English words reduced to their stem, so `running` finds `run`.
- `Tokenizer.Trigram()`: any part of a word three characters long or more, so `vied` finds `Oviedo`; its index is
  several times larger. A word of one or two characters finds nothing on its own and is ignored next to longer
  words, so `titles("zz", "kotlin")` finds `Kotlin`.

Each tokenizer takes FTS5's options. `Unicode61` and `Porter` take `tokenChars`, characters that count as part of a
word, so `Tokenizer.Unicode61(tokenChars = "+#")` keeps `C++` and `C#` whole, and `removeDiacritics`:
`RemoveDiacritics.All`, the default, ignores accents, `Single` does too except on letters with more than one, and
`None` keeps them, so `cafe` no longer finds `Café`. `Trigram(removeDiacritics = false)` keeps accents as well.

Triggers stored in the file keep a full-text index current on every insert, update and delete, by any write path,
`upsert(collection, document)` by name included; the indexed text is not stored twice. Like an index, it is named
`nsq_idx_<collection>_` plus a hash of its fields and tokenizer with its options: a new one is built from the documents
already stored when the database opens, a changed one built again, and a removed one dropped. The default
`BundledSQLiteDriver` has FTS5; with a driver whose SQLite lacks it, a database that declares a full-text index fails
to open with SQLite's `no such module: fts5`.

Known issue: when an indexed field holding a number changes only between its integer and real form, such as `5.0` to
`5`, the full-text index is not updated. It keeps a word the document no longer has, and later searches, updates or
deletes of that document can fail with `database disk image is malformed` or find another document. Text, booleans,
arrays and objects are not affected.

### Ids

Every document needs an `id`: a `kotlin.uuid.Uuid`, stored as the string `Uuid.toString()` that a `Uuid` property
serializes to. SQLite checks it on every write. A missing or non-UUID id throws `NoSqliteException.InvalidId`, a second
document with the same id `NoSqliteException.DuplicateId`, and a write that would change an id
`NoSqliteException.ImmutableId`. Prefer `Uuid.generateV7()`: v7 ids start with their creation time, so sorting or
paginating by `id` orders documents by creation time. Any UUID works, but `Uuid.random()` (v4) ids sort in no
meaningful order. `generateV7()` currently needs `@OptIn(ExperimentalUuidApi::class)`.

`byId(value)` addresses one document: `get<T>()` returns it or `null`, `exists()` checks whether it is there without
decoding it, and `update(value)` and `delete()` write it as [Writes](#writes) describes and report whether there was
one. `observe` on it emits that document, or `null` while there is none.

### Writes

Inside `db.write { }`:

- `insert(value)` adds a document. It must encode to a JSON object whose `id` is `Uuid.toString()`.
  `insert(listOf(a, b))` adds each in order and stops at the first that throws; uncaught, that rolls the write back.
- `update(value) { condition }` applies the value to every match as a JSON merge patch: its fields replace theirs,
  a `null` removes one, and fields it doesn't have are kept, in nested objects too.
- `delete { condition }` deletes every match.
- `upsert(value)` inserts the document, or updates the one with its id as `update` does.

`update` and `upsert` take `merge = false` to store the value as the whole document instead; with `update` the value
must carry each match's id, since an id never changes. `null` object fields are never stored: `insert`, `upsert` and
`update` (with or without `merge`) omit `null` fields at every object depth outside arrays, so missing and `null` are
always the same. A merge patch replaces lists and merges maps like any object, so it never removes a field the value
leaves out: to drop a field removed from the class, a map key or a sealed subtype's old fields, write the document with
`merge = false`.

To change a few fields without the whole class, pass a `JsonObject` as the patch:
`Users.byId(adaId).update(buildJsonObject { put("age", 37) })`.

`insert` and `upsert` return nothing. The others return how many documents they touched, and the by-id forms of
`update` and `delete` return whether there was one. A write commits when its block returns and rolls back when it
throws; a nested `write` is a savepoint that rolls back alone. An [id error](#ids) caught inside the write lets the
transaction go on. When another `NoSqlite` or process keeps the same file locked for over 5 seconds, the operation
throws `NoSqliteException.Busy` and can be retried; one `NoSqlite` per file never hits it.

### Transactions

A `read` or `write` block runs on one connection and must stay sequential. Don't use the database from coroutines
launched inside it (`launch`, `async`, parallel flow operators, etc.) concurrently: that is unsupported and can
crash. Sequential suspension inside the block is fine.

Do parallel work outside the transaction, so each coroutine opens its own `read` or `write`, or gather results in
parallel first and write them in one sequential block.

### Types and forward compatibility

A collection holds JSON, not a type: every read, lookup and `observe` names the type it decodes to, `list<User>()`,
`get<UserSummary>()` or `list<JsonObject>()` for the raw documents, and each takes a `KSerializer` instead, as in
`list(User.serializer())`. Unknown keys are ignored, so a smaller class reads a projection. Missing fields decode as
`null` for nullable properties without a default; a nullable property with a non-null default takes its default, and a
document missing a required non-nullable field fails with `NoSqliteException.DecodingFailed`.

Because `update` and `upsert` [merge](#writes), an app can store what a newer backend sent, update it through its own
class, and send it back with the fields it doesn't know yet:

```kotlin
db.write { Users.insert(downloaded) } // a JsonObject with a "plan" field User doesn't have
db.write { Users.byId(ada.id).update(ada.copy(age = 37)) } // "plan" is still there
val upload: JsonObject? = db.read { Users.byId(ada.id).get<JsonObject>() }
```

### Reads and queries

Inside `db.read { }` or a write: `list<T> { }`, `firstOrNull<T> { }`, `count { condition }`, `exists { condition }`
and `stream<T> { }`. A read sees one snapshot. `firstOrNull` is `list` limited to one document, so its
block takes `where`, `orderBy` and `offset` but not `limit`. Each `where { }` in a query adds its conditions with
`and` and each `select` adds its fields; `orderBy`, `limit` and `offset` are set at most once:

```kotlin
Users.list<User> {
    where {
        "age" gte 18
        not("name.last" eq "Smith")
    }
    orderBy {
        "age".desc
        "name.last".asc
    }
    limit(20)
    offset(40)
}
```

#### Conditions

Every condition written in a block applies: they are joined by `and`, in the order written, so a condition can sit
under an `if`. `or { }` and `and { }` group the conditions written in them, and infix `and`, `or` and `not(...)`
combine two conditions in place:

```kotlin
where {
    "age" gte 18
    if (onlyActive) "active" eq true
    or { "role" eq "admin"; "role" eq "owner" }
    ("score" lt 1.0) or ("score" gt 9.0)
}
// age >= 18 AND [active = 1] AND (role = 'admin' OR role = 'owner') AND (score < 1.0 OR score > 9.0)
```

A `where`, `count` or `exists` block that writes no condition matches every document. In `update`, `delete` and a
partial index it is an error, so a block whose `if`s are all false never updates or deletes everything. To update or
delete every document on purpose, go through the built-in `id` index: `Users.byId().update(value)` and
`Users.byId().delete()`. A condition kept in a `val` and used nowhere still applies.

Conditions compare text, `Int`, `Long`, `Double`, `Boolean` and `Uuid`: `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `isIn`,
`contains`, `containsAll` and `containsAny` for an array field, `like` for a pattern (`"title" like "%milk%"`,
case-insensitive for ASCII). String `isIn` takes `Long` values, so `"age" isIn listOf(1, 2)` compiles and a `List<Int>`
needs `map(Int::toLong)`. A `Boolean` compares as 1 and 0 and a `Uuid` as `Uuid.toString()`. An `Instant` compares
with a field written as [`time("field")`](#time-fields).

`"deletedAt" eq null` finds a field that is null or missing and `"deletedAt" neq null` one that is present. `eq` and
`neq` take a nullable variable the same way, so `"nickname" eq nickname` needs no `if`. The other operators take a
non-null value.

`Float` has no overload, because `toDouble()` is not exact and `0.1f` would not match the stored real `0.1`; write a
fraction as a `Double` (`"ratio" eq 0.1`). `Short`, `Byte` and other number types are the same. Other values compare
as they are stored, so an enum as its serial name (`"role" eq "member"`). A `Double` that is `NaN` or infinite is
rejected when the condition is built.

An array field is tested for one element, for every value of a list, or for any of them. A list takes the value
types `isIn` takes:

```kotlin
"tags" contains "kotlin"                       // has the element
"tags" containsAll listOf("kotlin", "sqlite")  // has all of them; an empty list matches every document
"tags" containsAny listOf("kotlin", "sqlite")  // has any of them; an empty list matches none
```

#### Selecting fields

`select("id", "name.last")` reads only those fields of each document, in its shape
(`{"id": …, "name": {"last": …}}`), so a smaller class decodes them and the rest is never parsed in Kotlin. SQLite
still reads the stored document. A selected field that a document doesn't have is left out, so a nullable property
without a default decodes as `null` and a property with a default takes its default.
`select` works in every read that takes a query: `list`, `firstOrNull`, `stream` and `observe`.

`select<T>()` takes the fields from a class instead: exactly what the class decodes, at every depth. A property that
is another class is narrowed to that class's properties. A list, a map, a sealed class or a `JsonObject` property is
read whole. A property with `@JsonNames` is read from the first of its names the document has:

```kotlin
@Serializable
data class Contact(val id: Uuid, val name: Name)

Users.list<Contact> { select<Contact>() }  // the same as select("id", "name.first", "name.last")
```

It pays off for a small class over large documents; a class that declares most of the document reads faster without
`select`. `select<JsonObject>()` adds no field, so alone it reads the whole document. Any other type without
properties, such as `String`, a `Map` or a sealed class, fails: name the fields with `select("…")` instead.

#### Ordering and pages

`"age".asc` puts null and missing values first and `"age".desc` puts them last. `"age".asc(nullsFirst = false)` and
`"age".desc(nullsFirst = true)` move them to the other end, and an index on the field still serves the sort. An
`index { }` key block keeps the default placement and rejects `nullsFirst`.

Without `orderBy`, a collection read has an unspecified order, and equal sort keys have an unspecified order. Add `id`
as the last sort key when a stable order matters. Reading in an index's order without sorting, and paging by key
instead of `offset`, are described under [Indexes](#indexes).

#### Streaming

`stream` returns a cold `Flow` that reads one row at a time from an open cursor, so a large result never sits in
memory, and its collector can run other queries in the same transaction between rows. Flow operators work as usual:
`chunked(100)` batches, and `take(10)` or `first()` stops reading the rest:

```kotlin
db.read {
    Users.stream<User> { where { "age" gte 18 } }
        .chunked(100)
        .collect { batch -> upload(batch) } // your own suspend function, called with 100 users at a time
}
```

A stream works only inside the `read { }` or `write { }` that made it, and fails when collected outside it. It runs
its query again on every collection, in the coroutine of its transaction, so `flowOn` and `buffer` don't fit it.

### Checking a query plan

`explain` takes the same query block as `list` and returns SQLite's plan for that read, without reading documents.
`seeks(index, keys)` says whether it seeks that index by exactly those leading keys, and `scansTable` whether it
walks every document instead of seeking the ones that match, with no index or through the whole of one.
`sortedKeys` lists the `orderBy` keys SQLite sorts the rows by itself instead of reading an index in their order:
none, every key, or the last ones when an index gives the order of the first. It works on a collection and on a
lookup.

Give each lookup function one test, so a condition that doesn't fit its index fails the build:

```kotlin
object Cards : Collection("cards") {
    val byDeckDue = index("deck", "due")

    fun dueIn(deck: String, before: Long) = byDeckDue { ("deck" eq deck) and ("due" lt before) }
}

@Test
fun `dueIn reads through its index`() = runTest {
    val plan = db.read { Cards.dueIn("kotlin", dayEnd).explain() }

    println(plan)                                           // SEARCH nsq_cards USING INDEX ... (<expr>=? AND <expr><?)
    assertTrue(plan.seeks(Cards.byDeckDue, "deck", "due"))  // it seeks the matching cards by both keys
    assertEquals(emptyList(), plan.sortedKeys)              // and reads them in the index's order
}
```

The same checks catch the usual mistakes, on a lookup or on a plain query:

```kotlin
db.read {
    // A misspelled first key: the lookup still reads in index order, but walks the whole index to filter.
    assertTrue(Cards.byDeckDue { "dek" eq "kotlin" }.explain().scansTable)

    // A misspelled second key: the index is sought by "deck" only, and the rest is filtered row by row.
    val misspelled = Cards.byDeckDue { ("deck" eq "kotlin") and ("dueAt" lt dayEnd) }.explain()
    assertFalse(misspelled.seeks(Cards.byDeckDue, "deck", "due"))

    // No index starts with "due": SQLite reads every card. An `index("due")` fixes it.
    assertTrue(Cards.explain { where { "due" lt dayEnd } }.scansTable)

    // The index can't serve this order: SQLite sorts the deck's cards. `index("deck", "note")` fixes it.
    val sorted = Cards.explain { where { "deck" eq "kotlin" }; orderBy { "note".asc } }
    assertEquals(listOf("note"), sorted.sortedKeys)
}
```

A read of everything in an index's order, such as `Cards.byDeckDue { }.list<Card>()`, scans by design: check only
`sortedKeys` there. A query reads through an index when its condition or sort uses the indexed field, written the
same way, whether or not it goes through a lookup.

### Observing

`observe` runs in a `NoSqlite` context and returns a `Flow` that reads now and again after every committed write
that changed the collection. Writes that land while it reads are folded into one more read, and a result equal to
the last one isn't emitted. Changes are tracked per collection. Only writes through this `NoSqlite` count: a write
from another `NoSqlite` on the same file, or from another process, is seen at the next write through this one.

`db.observe { }` observes a whole read block, across any number of collections. It runs the block in one read, so the
block sees one snapshot, and runs it again after every committed write that changed a collection the block read: a
write that changes two of them runs it once, after the commit. Folding and skipping work as above. Each run records
the collections it read, through `list`, `firstOrNull`, `get`, `count`, `exists`, `stream`, `explain` and
`pendingChanges`, and the next write to any of them runs the block again. A collection the last run didn't read, say
one behind an `if`, doesn't run it.

```kotlin
object Reviews : Collection("reviews") {
    val bySession = index("sessionId")
    fun ofSession(sessionId: String) = bySession { "sessionId" eq sessionId }
}

// The session's cards that have no passing review yet: one run per write to cards or reviews.
db.observe {
    val done = Reviews.ofSession(sessionId).list<Review> { where { "grade" neq "forgot" } }
    Cards.activeByDue { "id" isIn cardIds - done.map { it.cardId } }.list<Card>()
}.collect { cards -> render(cards) }
```

`observeChanges` emits `Unit` after every committed write that changed a collection, without running a query or
emitting anything when collection starts. It works on one collection (`with(db) { Users.observeChanges() }`) or on
several (`db.observeChanges(Users, Notes)`), emits once per commit that changes several watched collections, and folds
writes that land while the collector is busy into one emission. Use it to invalidate an external cache or a paged source
(such as AndroidX Paging's `PagingSource`) where in-place updates must be noticed without reading documents:

```kotlin
db.observeChanges(Users, Notes).collect { pagingSource.invalidate() }
```

### Change tracking

`Collection("contacts", tracked = true)` records every insert, update and delete in `nsq__pending_changes`.
Each `PendingChange` has an `id`, the `collection` name, the `documentId` as a `Uuid`, a `patch` and a
`timestamp`. `id` is the row's primary key: 16 random bytes, read as a `Uuid`, assigned when the change is recorded
and never changed, so a retried upload writes the same remote document.

`patch` is the whole document for an insert, `null` for a delete, and a JSON merge patch of the changed fields for
an update. Update patches recurse into nested objects, replace arrays whole, use `null` for removed fields and omit
`id`. An update that changes nothing, including a rewrite that only reorders object keys outside arrays, records
nothing.

```kotlin
object Contacts : Collection("contacts", tracked = true)

val db = NoSqlite({ "app.db" }) { +Contacts }

val changes = db.read { pendingChanges() }
sync(changes)
db.write { removePendingChanges(changes) }

db.write(untracked = true) {
    upsert("contacts", incoming, merge = false) // full document from elsewhere
    upsert("contacts", incomingPatch)           // merge patch carrying the document's id
    delete("contacts", removedId)
}
```

`pendingChanges(limit, offset)` returns the queue in the order the changes were recorded, all of it by default.
`observePendingChanges(limit, offset)` runs in a `NoSqlite` context and returns a `Flow` that reads it now and again
after every committed write that changed a tracked collection or removed pending changes, folding and skipping reads
as `observe` does. `removePendingChanges` deletes exactly the given rows, so a change written after they were read
stays.

```kotlin
with(db) {
    observePendingChanges(limit = 100).filter { it.isNotEmpty() }.collect { changes ->
        sync(changes)
        db.write { removePendingChanges(changes) }
    }
}
```

Collect it with `collect`, not `collectLatest`, so a new change doesn't cancel an upload halfway; changes recorded
during the upload are read once it returns.

The queue is append-only, and each row is timestamped with SQLite's clock, in milliseconds. A collection that is not
tracked records nothing. Rows queued before a collection stopped being tracked stay readable until they are removed.

To apply changes from elsewhere without recording them, write in `write(untracked = true)`, which records nothing and
does not nest inside another write. `upsert(name, document, merge)` and `delete(name, id)` are `upsert` and `delete`
addressed by the collection's name, for code that has only the name, such as a replicator. With `merge = false` the
document replaces the stored one whole, so fields it leaves out or sets to `null` are removed. A name the
schema does not have gets its table, id index and id trigger, so its ids stay immutable, and the schema keeps that
name once the write commits. `delete` of a collection that has no table does nothing. A typed write or a read whose
table does not exist still fails with `CollectionNotDeclared`.

## Sample

[`samples/todo`](samples/todo) is a Compose Multiplatform todo app for Android, iOS and the desktop JVM. The
`shared` module holds the UI, in plain Compose state, and `data.TaskRepository`, the only code that touches the
database; `androidApp`, `iosApp` and `jvmApp` each open the database file in their platform's place and show the UI.
Its search field shows a full-text index at work: `Tasks.byTitle` is `search("title")`, each typed word is a `prefix`
term, `highlight` marks the matched words, and each keystroke observes a new search, which runs again after each write.

```sh
./kotlin run -m jvmApp
./kotlin run -m androidApp   # a connected device or running emulator
./kotlin run -m iosApp       # macOS with Xcode, on a simulator
```

Building, testing and releasing are described in [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License 2.0](LICENSE)

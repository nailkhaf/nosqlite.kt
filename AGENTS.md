# AGENTS.md

nosqlite is a Kotlin Multiplatform document store on SQLite JSONB with kotlinx.serialization, published as
`io.github.nailkhaf:nosqlite`. It is an early 0.0.x library: the API and on-disk format may change. Every SQLite
object it creates is named with the prefix `nsq_`. This file is the entry point for coding agents. README.md is the
user guide, CONTRIBUTING.md covers build, CI and releasing.

## Mental model

- One STRICT table per collection; documents are JSONB blobs addressed by `id`.
- Updates default to JSON merge patches for forward compatibility (unknown fields survive); `merge = false`
  stores the value as the whole document.
- Fields are named by their JSON keys (`"age"`, `"name.last"`), never by property references.
- WAL: one writer and several `query_only` readers; nested savepoints for transactions.
- Indexes (composite, partial, and every `id`) sync when the database opens. Optional change tracking appends to a queue.
- `time("field")` marks a field holding an ISO 8601 `Instant` text, so it is indexed, compared and sorted by time.
- `search("title", "body")` declares a full-text index (an FTS5 table kept current by triggers); a search only reads.
- `db.observe { }` runs a read block again after each committed write to a collection its last run read.

## Layout

- `nosqlite/`: the library, the only published module. `src/` is common code (package `io.github.nailkhaf.nosqlite`),
  `test/` its common tests, which run on the JVM and the iOS simulator. `module.yaml` sets the platforms (jvm, android,
  iosArm64, iosSimulatorArm64), dependencies and `-Xexplicit-api=strict`.
  `resources/META-INF/LICENSE` is a copy of the root `LICENSE` that ships inside the published artifacts; keep the
  two identical.
- `samples/todo/`: a Compose Multiplatform sample app (`shared`, `androidApp`, `iosApp`, `jvmApp`). `shared` has
  `TaskRepositoryTest`.
- `project.yaml` lists the modules, `libs.versions.toml` the dependency versions, `kotlin.module-template.yaml` the
  Kotlin version every module applies, `publishing.module-template.yaml` the Maven Central coordinates and version.
- `.github/workflows/ci.yml` (PR and main checks), `.github/workflows/release.yml` (publishing on a `v*` tag),
  `.github/actions/setup` (the toolchain and cache setup the CI jobs share).

## Build and test

The build tool is the Kotlin toolchain through the `./kotlin` wrapper (pinned 0.15.0). It downloads itself on first
use; there is no Gradle build file. Run from the repo root.

| You changed | Run | Where |
| --- | --- | --- |
| Anything in `nosqlite/` or `samples/` | `./kotlin test -p jvm` and `./kotlin build -p android` | Linux or macOS |
| While iterating on one area | `./kotlin test -p jvm -m nosqlite --include-classes '<fully.qualified.TestClass>'` | Linux or macOS |
| iOS-specific code | `./kotlin test -p iosSimulatorArm64` on macOS, otherwise rely on the CI "iOS tests" job | macOS with Xcode |
| Only docs (`*.md`) | nothing | |

`./kotlin test -p jvm` runs the library tests and the sample's `TaskRepositoryTest` (about 25 s once the toolchain is
cached). `./kotlin build -p android` compiles main and test sources for Android; Android is build-only (no instrumented
or host-JVM Android test run). Why is in CONTRIBUTING.md.

## Style

There is no lint or formatter step. Kotlin follows the official
[coding conventions](https://kotlinlang.org/docs/coding-conventions.html) and
[idioms](https://kotlinlang.org/docs/idioms.html), plus `.editorconfig` (4 spaces, 120 columns, trailing commas
allowed). Explicit API mode rejects public declarations without a visibility modifier. On top of those:

- Destructure by position with square brackets: `val [first, second] = pair`, `{ [key, value] -> }`.
- Name the arguments of a call that takes several.
- DDL in `Queries.kt` uses `IF NOT EXISTS` and `IF EXISTS` everywhere.
- New code follows the patterns of the code around it, with no special-case branches or errors for one feature.
- No runtime guards against caller mistakes: document the behavior instead.
- Test names run on Kotlin/Native (iOS): stick to plain words, spaces and hyphens (no commas, dots, parentheses or other punctuation that Native rejects).

## CI and protections

- CI runs three jobs on every non-draft PR and on pushes to `main`: "JVM tests", "Android build", "iOS tests"
  (macOS). Draft PRs skip every job; marking the PR ready for review runs them. Job details are in CONTRIBUTING.md.
- `main` requires a pull request, all three checks green, and signed commits; force-push and deletion are blocked.
- `v*` tags require the three checks and signed commits, and can't be moved or deleted.

## Working rules

1. Before anything bigger than a small fix, post a short plan and wait for the maintainer's OK: files touched, approach, how
   the work splits into PRs. Stay inside the approved plan; if it has to change, say so before going further. If you
   cannot wait mid-turn (cloud / async agents), post the plan and stop: do not start the work in the same turn.
2. You may open PRs. Nothing merges without the maintainer's review. Never merge, approve or post reviews yourself,
   unless the maintainer asks you to merge that PR.
3. Keep PRs small. Prepare the next PR of a stack only once the one below it has merged. Update a branch from its
   base only when GitHub reports a conflict, the base changed under a stack, or the PR is about to merge. Rebasing is
   allowed: rebase onto the base (or press **Rebase stack** on a GitHub stack, which rebases on the server and signs
   its commits) and push with `--force-with-lease`, only to your own branches. Merging the base in also works for a
   single PR, but not for a stack, which needs a linear history.
4. Every commit is signed, merge commits included. Unsigned commits are rejected by branch protection. Prefer the
   environment's configured signing (`commit.gpgsign` / SSH or GPG). If signing is unavailable or fails, stop and ask
   the maintainer — do not push unsigned commits, and do not ask the maintainer to sign your commits for you.
5. Every PR shows passing tests: the commands above that you ran and their result, and green CI on all three jobs.
6. Every PR description ends with a self-review note: what changed against the approved plan, deviations,
   anything risky, and anything skipped or left for later.
7. Keep the library lean:
   - no test-only code in `nosqlite/src/`; test helpers live in `nosqlite/test/` (see `TestFixtures.kt`);
   - no extra work on every write (per-write queries, allocations or checks) unless the plan says so;
   - no leftovers: dead code, unused parameters, commented-out code, debug output, stale docs;
   - keep new declarations `internal` unless they are meant to be public API.
8. When behavior changes, update README.md (and CONTRIBUTING.md for build or CI changes) in the same PR.
9. Don't touch releasing or publishing (`release.yml`, `publishing.module-template.yaml`, versions, tags, Maven
   Central) unless the maintainer asks.

## Definition of done

- The approved behavior is implemented, with tests in `nosqlite/test/` that fail without the change.
- The commands for what you changed pass locally, and all three CI jobs are green on the PR.
- README.md and CONTRIBUTING.md match the new behavior.
- The PR has the test evidence and the self-review note, and contains nothing unrelated.

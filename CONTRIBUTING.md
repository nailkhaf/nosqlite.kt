# Contributing

## Build

The project uses the [Kotlin toolchain](https://kotlin-toolchain.org/). The `kotlin` (macOS, Linux) and `kotlin.bat`
(Windows) scripts in the root are self-bootstrapping wrappers: they download the pinned toolchain on first use, so there
is nothing to install.

```sh
./kotlin test -p jvm
./kotlin test -p iosSimulatorArm64
```

## Platforms and CI

nosqlite targets the JVM, Android and iOS (arm64 and simulator arm64). Every pull request and push to `main` runs
three jobs:

| Job | Runner | What it checks |
| --- | --- | --- |
| JVM tests | Linux | `./kotlin test -p jvm`: the common tests on the JVM |
| Android build | Linux | `./kotlin build -p android`: main and test sources compile for Android |
| iOS tests | macOS | `./kotlin test -p iosSimulatorArm64`: the common tests on the iOS simulator; `./kotlin build -p iosArm64 -m nosqlite`: the library compiles for iOS devices |

Android is build-only for now. Kotlin toolchain 0.15.0 runs Android tests on the host JVM, and the Android artifact
of `androidx.sqlite:sqlite-bundled` ships `libsqliteJni` only for Android ABIs, so it can't load there; the
toolchain has no device or instrumented test runner yet. The same common tests run on the JVM and the iOS simulator.

Each job sets up through [`.github/actions/setup`](.github/actions/setup/action.yml): it caches the toolchain and its
dependencies under a key of its own (the Android job also caches `~/.gradle/caches/modules-2`, where the sample's
Gradle build keeps what it downloads from Maven Central), and restores the build output of the latest `main` run so pull
requests compile incrementally; only `main` saves it.

## Updating dependencies

Versions are in `libs.versions.toml`, the Kotlin version in `kotlin.module-template.yaml` (applied by every module),
and the toolchain in the `kotlin` and `kotlin.bat` wrappers (`./kotlin update`). An update of `androidx.sqlite`
bundles another SQLite, and two parts of the library read text that SQLite doesn't promise to keep:

- `mapErrors` (`Collection.kt`) turns SQLite's error messages into typed `NoSqliteException`s. `IdTest`, `WriteTest`,
  `StorageTest`, `ObserveTest` and `ConnectionPoolTest` pin each message it reads.
- `QueryPlan` (`Explain.kt`) reads the `EXPLAIN QUERY PLAN` lines. `ExplainTest` pins them.

When one of those tests fails after an update, fix the code that reads the text.

## Releasing

Pushing a tag `v*` runs [`release.yml`](.github/workflows/release.yml). The tag must be `v` plus
`settings.publishing.version` in [`publishing.module-template.yaml`](publishing.module-template.yaml), which is the
only place the version is set. The job tests the library on the JVM and the iOS simulator, then runs
`./kotlin publish -m nosqlite mavenCentral`. It runs in the `release` environment, whose secrets hold the Central
Portal token and the signing key, and it uploads the signed bundle without releasing it: check it in the
[Central Portal](https://central.sonatype.com/publishing/deployments), then publish it there.

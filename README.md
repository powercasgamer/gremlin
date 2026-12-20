# gremlin

Although runtime dependency resolution is generally looked at as an anti-pattern, there are cases where it can be a necessary evil.
gremlin is a Gradle plugin and Java library for resolving Gradle `Configuration`s at runtime.

## Usage

### Gradle configuration
Releases go to `https://repo.mizule.dev/releases` and snapshots to `https://repo.mizule.dev/snapshots`.
Add the repository to `settings.gradle.kts` so Gradle can find the plugin:
```kotlin
pluginManagement {
  repositories {
    gradlePluginPortal()
    maven("https://repo.mizule.dev/releases")
  }
}
```

Then apply the `gremlin-gradle` plugin:
```kotlin
plugins {
  id("dev.mizule.gremlin.gremlin-gradle") version "VERSION"
}
```

Applying the plugin will set up the following:
##### Extensions
- `gremlin`: The gremlin extension allows configuring plugin-wide options
  - `addGremlinRuntimeToCompileClasspath`: Whether the `gremlinRuntime` `Configuration` should be added to the main compile classpath
  - `addGremlinRuntimeToRuntimeClasspath`: Whether the `gremlinRuntime` `Configuration` should be added to the main runtime classpath
  - `defaultJarRelocatorDependencies`: Whether the default jar relocator dependencies should be added to the `jarRelocatorRuntime` `Configuration`
##### Configurations
- `runtimeDownload`: The `Configuration` that is exported by the default `writeDependencies` task
- `jarRelocatorRuntime`: The `Configuration` containing the `jar-relocator` runtime, used when there are relocations
- `gremlinRuntime`: The `Configuration` containing `gremlin-runtime` (defaults to the same version as the Gradle plugin)
- `nestedJars`: The `Configuration` containing jars to nest in the `bootstrapJar`
##### Tasks
- `writeDependencies`: The default `WriteDependencyTask` registered to export the `runtimeDownload` configuration. The output (`dependencies.txt`) is added as a resource to the main source set.
- `prepareNestedJars`: Collects the `nestedJars` `Configuration` for nesting
- `bootstrapJar`: Builds an executable jar (`-gremlin` classifier) for standalone applications, see [Standalone applications](#standalone-applications)

#### Relocation and extensions
gremlin supports extending the runtime and Gradle plugin with custom `JarProcessor`s, and includes the `RelocationProcessor`.
Relocations set using gremlin will also need to be applied to the project output. The `ShadowGremlin` utility is provided to simplify
adding the same relocations to gremlin and `shadowJar`.
```kotlin
fun reloc(fromPkg: String, toPkg: String) {
    listOf(tasks.shadowJar, tasks.writeDependencies).forEach { task ->
        task.configure {
            ShadowGremlin.relocate(this, fromPkg, toPkg)
        }
    }
}

reloc("some.package", "relocated.some.package")
```

#### Adding runtime-downloaded dependencies
To add a runtime-downloaded dependency, simply add it to the `runtimeDownload` configuration in the same way you would for `implementation` or `compileOnly`.
Snapshot dependencies will be pinned to the currently resolved version in the output, and exclusions or other resolution rules will also apply. This is because
`gremlin-gradle` stores a flattened and resolved view of the dependencies, rather than forcing the runtime to deal with transitive dependencies and other complicated logic.

A common configuration is to also add `runtimeDownload` dependencies to `compileOnly` and `testImplementation`:
```kotlin
configurations.compileOnly {
    extendsFrom(configurations.runtimeDownload.get())
}
configurations.testImplementation {
    extendsFrom(configurations.runtimeDownload.get())
}
```

#### Advanced configurations
It is possible to register more dependency sets than the default one by manually configuring new `WriteDependencySet` tasks.

### Runtime setup

The runtime is `dev.mizule.gremlin:gremlin-runtime` on `https://repo.mizule.dev/releases`.
You only need to manually add a dependency on it when you have disabled the automatic runtime dependency mentioned above.

The entrypoint to the runtime component is the `DependencyResolver`. The following is an example that resolves the default `dependencies.txt` set:
```java
final DependencySet deps = DependencySet.readDefault(this.getClass().getClassLoader());
final DependencyCache cache = new DependencyCache(/* cache directory */);
try (final DependencyResolver downloader = new DependencyResolver(/* logger */)) {
    final Set<Path> jars = downloader.resolve(deps, cache).jarFiles();
    // ...
}
cache.cleanup();
```

#### Download settings

`DependencyResolver` reads these system properties when it is created, for example `-Dgremlin.retries=5`:

| Property                   | Default | Meaning                                                                                              |
|----------------------------|---------|------------------------------------------------------------------------------------------------------|
| `gremlin.connectTimeout`   | `10s`   | Time to establish a connection.                                                                      |
| `gremlin.requestTimeout`   | `30s`   | Time until response headers arrive.                                                                  |
| `gremlin.downloadTimeout`  | `5m`    | Time limit for one download from one repository, body included.                                     |
| `gremlin.maxDownloadSize`  | `256m`  | Largest file to download. Bytes, or with a `k`, `m` or `g` suffix.                                   |
| `gremlin.retries`          | `2`     | Extra attempts per repository after a connection failure, a header timeout, or a 5xx or 429 response. |
| `gremlin.repositories`     | none    | Comma-separated repository URLs that replace those in the dependency set, such as an internal mirror. |

Durations take seconds (`30`), a suffix (`500ms`, `30s`, `5m`, `1h`) or ISO-8601 (`PT30S`).

gremlin checks every download against the SHA-256 the Gradle plugin recorded at build time. A repository that
serves the wrong file gets a warning in the log, and gremlin moves on to the next one. Downloads that take more
than 10 seconds log their progress.

`gremlin-runtime` also provides utilities for appending to the classpath in common environments:
- `PaperClasspathAppender`: utility to append jars to a Paper plugin's classpath using the Paper `PluginLoader` API
- `DefaultsPaperPluginLoader`: prebuilt Paper `PluginLoader` that resolves the default `dependencies.txt` set and appends it to the plugin classpath using `PaperClasspathAppender`.
- `FabricClasspathAppender`: utility to append jars to the Fabric classpath
- `VelocityClasspathAppender`: utility to append jars to a Velocity plugin's classpath

## Standalone applications

The `bootstrapJar` task builds a single jar you can start with `java -jar`. It has `gremlin-runtime` plus your
application jars packed inside it. On startup it:

1. Extracts the jars packed into its `nested-jars/` folder to `.gremlin/nested-jars/`.
2. Reads `dependencies.txt` from the first nested jar that has one, and downloads those dependencies into
   `.gremlin/dependency-cache/`. Skipped in [nested jars only mode](#nested-jars-only-mode).
3. Puts the nested and downloaded jars on a new class loader, then calls `main(String[])` on your main class
   from a thread named `bootstrapped-main`. That thread's context class loader is the new class loader.

The `.gremlin` folder is created in the working directory, not next to the jar. Run the jar from the folder you
want it in.

### Basic setup

```kotlin
plugins {
    application
    id("dev.mizule.gremlin.gremlin-gradle") version "VERSION"
}

application {
    mainClass = "com.example.Main"
}

dependencies {
    // Downloaded on first start, then reused from .gremlin/dependency-cache
    runtimeDownload("com.google.code.gson:gson:2.11.0")
    compileOnly("com.google.code.gson:gson:2.11.0")

    // Your own code. Its jar carries the dependencies.txt written by writeDependencies.
    nestedJars(files(tasks.jar))
}
```

Build and run it:

```sh
./gradlew bootstrapJar
java -jar build/libs/my-app-1.0.0-gremlin.jar arg1 arg2
```

The output has the `gremlin` classifier and goes in `build/libs`. Arguments go straight to your `main` method.

Without the `application` plugin, set the main class on the task:

```kotlin
tasks.bootstrapJar {
    mainClass = "com.example.Main"
}
```

### Nested jars only mode

With `nestedJarsOnly` set, the jar makes no network requests. It never reads `dependencies.txt` and never creates
`.gremlin/dependency-cache`. Every dependency has to be nested, which makes the jar bigger.

```kotlin
dependencies {
    implementation("com.google.code.gson:gson:2.11.0")

    nestedJars(files(tasks.jar))
    // gremlin-runtime is already inside the bootstrap jar, so leave it out
    nestedJars(configurations.runtimeClasspath.map { it.minus(configurations.gremlinRuntime.get()) })
}

tasks.bootstrapJar {
    nestedJarsOnly = true
}
```

Relocations from `writeDependencies` happen at download time, so they don't run in this mode. Relocate at build
time instead, for example with `shadowJar`, and nest the shaded jar.

### Reference

`bootstrapJar` (`BootstrapJar`, a `Jar` task):

| Property | Default | Description |
|---|---|---|
| `mainClass` | `application.mainClass` if the `application` plugin is applied, otherwise required | Class whose `main(String[])` is called |
| `nestedJarsOnly` | `false` | Skip runtime dependency resolution |
| `gremlinRuntime` | the `gremlinRuntime` configuration | Jars whose classes are unpacked into the bootstrap jar |
| `archiveClassifier` | `gremlin` | |

The task writes these manifest attributes. `GremlinBootstrap` reads them at startup.

| Attribute | Value |
|---|---|
| `Main-Class` | `xyz.jpenilla.gremlin.runtime.GremlinBootstrap` |
| `Gremlin-Main-Class` | `mainClass` |
| `Gremlin-Nested-Jars-Only` | `nestedJarsOnly` |

`prepareNestedJars` (`PrepareNestedJars`) copies the `nestedJars` configuration into
`build/nested-jars/prepareNestedJars` and writes an `index.txt` listing them in order. The jars go on the class
path in that order, ahead of downloaded dependencies. If two jars have the same file name, the second becomes
`1-<name>.jar`, the third `2-<name>.jar`, and so on.

To pack the nested jars into a different task, use `gremlin.nestJars(tasks.prepareNestedJars, tasks.someJarTask)`.
That only adds the files. The jar still needs `GremlinBootstrap` and the manifest attributes above to start.

### Notes

- Your classes load in a child of the class loader that holds `gremlin-runtime`. If you nest a different
  `gremlin-runtime` version, the bootstrap's copy still wins for `xyz.jpenilla.gremlin` classes.
- On each start, files in `.gremlin/nested-jars` that aren't in the current index get deleted. Cached downloads
  unused for an hour get deleted too, by the same cleanup as `DependencyCache.cleanup()`.
- `.gremlin` is safe to delete. The next start extracts and downloads everything again.
- In the default mode, a build where no nested jar has a `dependencies.txt` fails at startup with
  `No dependencies.txt found in nested jars`. Nest the jar built from the source set that `writeDependencies` writes
  into, or turn on `nestedJarsOnly`.

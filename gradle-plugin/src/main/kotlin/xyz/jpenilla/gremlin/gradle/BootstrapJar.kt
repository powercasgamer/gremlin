/*
 * gremlin
 *
 * Copyright (c) 2025 Jason Penilla
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package xyz.jpenilla.gremlin.gradle

import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.attributes
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

@DisableCachingByDefault(because = "Not worth caching")
abstract class BootstrapJar : Jar() {
    @get:Classpath
    abstract val gremlinRuntime: ConfigurableFileCollection

    @get:Inject
    abstract val archiveOps: ArchiveOperations

    @get:Input
    abstract val mainClass: Property<String>

    /**
     * When enabled, the bootstrap only loads the nested jars and never resolves
     * a `dependencies.txt` at runtime. All dependencies must then be nested.
     */
    @get:Input
    abstract val nestedJarsOnly: Property<Boolean>

    init {
        nestedJarsOnly.convention(false)
        manifest.attributes(
            "Main-Class" to "xyz.jpenilla.gremlin.runtime.GremlinBootstrap",
        )
        val runtime = gremlinRuntime.elements.map {
            it.map { e ->
                archiveOps.zipTree(e)
            }
        }
        from(runtime) {
            exclude("META-INF/*")
        }
    }

    override fun copy() {
        manifest.attributes(
            "Gremlin-Main-Class" to mainClass.get(),
            "Gremlin-Nested-Jars-Only" to nestedJarsOnly.get().toString(),
        )
        super.copy()
    }

    fun nestJars(task: TaskProvider<out PrepareNestedJars>) {
        from(task.flatMap { it.outputDir }) {
            into("nested-jars")
        }
    }
}

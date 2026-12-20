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

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.nio.file.Files
import javax.inject.Inject
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

@OptIn(ExperimentalPathApi::class)
@DisableCachingByDefault(because = "Only copies files")
abstract class PrepareNestedJars : DefaultTask() {
    @get:Inject
    abstract val layout: ProjectLayout

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val nestedJars: ConfigurableFileCollection

    init {
        init()
    }

    private fun init() {
        outputDir.convention(layout.buildDirectory.dir("nested-jars/$name"))
    }

    @TaskAction
    fun run() {
        val outputPath = outputDir.path
        outputPath.deleteRecursively()
        Files.createDirectories(outputPath)

        val index = linkedSetOf<String>()
        nestedJars.files.forEach { jar ->
            // Different modules can produce jars with the same file name
            var name = jar.name
            var i = 1
            while (!index.add(name)) {
                name = "${i++}-${jar.name}"
            }
            Files.copy(jar.toPath(), outputPath.resolve(name))
        }
        outputPath.resolve("index.txt").writeText(index.joinToString("\n"))
    }
}

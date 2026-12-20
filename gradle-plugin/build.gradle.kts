import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("base-conventions")
    `java-gradle-plugin`
    `maven-publish`
    `kotlin-dsl`
    alias(libs.plugins.blossom)
}

val jarRelocatorDefaultRuntime: Configuration = configurations.create("jarRelocatorDefaultRuntime") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

repositories {
    mavenCentral {
        content {
            onlyForConfigurations(jarRelocatorDefaultRuntime.name)
        }
    }
    gradlePluginPortal()
}

dependencies {
    compileOnly(libs.shadow)

    jarRelocatorDefaultRuntime(libs.bundles.jarRelocatorDefaultRuntime)
}

gradlePlugin {
    website = "https://github.com/powercasgamer/gremlin"
    vcsUrl = "https://github.com/powercasgamer/gremlin"
    plugins.register("gremlin-gradle") {
        id = "${project.group}.gremlin-gradle"
        implementationClass = "xyz.jpenilla.gremlin.gradle.GremlinPlugin"
        displayName = "Gremlin"
        description = "Export dependency sets to be resolved by gremlin-runtime"
        tags = listOf("dependency", "gremlin")
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

indra {
    javaVersions {
        target(17)
        strictVersions(true)
    }
}

sourceSets.main {
    blossom.kotlinSources {
        properties.put(
            "jarRelocatorDefaultRuntime",
            jarRelocatorDefaultRuntime.incoming.resolutionResult.rootComponent.map {
                it.dependencies.map { dep -> (dep as ResolvedDependencyResult).resolvedVariant.owner.displayName }
            }
        )
        properties.put("gremlinVer", project.version)
        properties.put("gremlinGroup", project.group)
    }
}

publishing.publications.withType<MavenPublication>().configureEach {
    pom {
        url = "https://github.com/powercasgamer/gremlin"
        licenses {
            license {
                name = "Apache-2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0"
            }
        }
    }
}

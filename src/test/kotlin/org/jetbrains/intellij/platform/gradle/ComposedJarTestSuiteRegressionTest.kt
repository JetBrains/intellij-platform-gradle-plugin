// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ComposedJarTestSuiteRegressionTest : IntelliJPluginTestBase() {

    @Test
    fun `test suite requests a composed jar without mutating its finalized project dependency`() {
        settingsFile overwrite //language=kotlin
                """
                rootProject.name = "projectName"
                include("lib", "first", "pinned", "late", "control", "replacement", "fixtures")
                """.trimIndent()

        for (module in listOf("lib", "first", "pinned", "late", "control", "replacement")) {
            dir.resolve("$module/build.gradle.kts") write //language=kotlin
                    """
                    import org.gradle.api.attributes.java.TargetJvmVersion

                    plugins { `java-library` }

                    val composedJar = tasks.register<Jar>("composedJar") {
                        archiveClassifier = "composed"
                    }

                    val targetJvm = java.targetCompatibility.majorVersion.toInt()
                    configurations.create("composedElements") {
                        isCanBeResolved = false
                        isCanBeConsumed = true
                        attributes {
                            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
                            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
                            // Match runtimeElements on JVM version so the compatible plain JAR
                            // cannot win by matching more of the consumer's attributes.
                            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, targetJvm)
                            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named("composed-jar"))
                        }
                        outgoing.artifact(composedJar)
                    }
                    """.trimIndent()
        }

        dir.resolve("fixtures/build.gradle.kts") write //language=kotlin
                """
                plugins { `java-test-fixtures` }

                configurations.named("testFixturesRuntimeElements") {
                    attributes {
                        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named("fixture-jar"))
                    }
                }
                """.trimIndent()

        buildFile overwrite //language=kotlin
                """
                plugins {
                    java
                    id("org.jetbrains.intellij.platform.module")
                }

                dependencies {
                    // The main dependency gets its attributes directly, outside the test configurations.
                    implementation(project(":control"))
                    testImplementation(project(":first"))
                    // A capability-specific variant can require its own library elements.
                    testImplementation(testFixtures(project(":fixtures")) as ModuleDependency) {
                        attributes {
                            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named("fixture-jar"))
                        }
                    }
                    testImplementation(project(":pinned", "runtimeElements"))
                    // Same project as the suite dependency, but with an explicit target.
                    testCompileOnly(project(":lib", "runtimeElements"))
                }

                testing.suites.named<JvmTestSuite>("test") {
                    dependencies {
                        implementation(project(":lib"))
                    }
                }

                val late = dependencies.project(mapOf("path" to ":late"))
                configurations.testImplementation {
                    withDependencies { add(late) }
                }

                val pinnedOnly = configurations.create("pinnedOnly") {
                    extendsFrom(configurations.testCompileOnly.get())
                }
                tasks.register("printPinned") {
                    inputs.files(pinnedOnly)
                    doLast {
                        inputs.files.forEach { println("Pinned: " + it.name) }
                    }
                }
                val substituted = configurations.create("substitutedTest") {
                    extendsFrom(configurations.testImplementation.get())
                    resolutionStrategy.dependencySubstitution {
                        substitute(project(":lib")).using(project(":replacement"))
                    }
                }
                tasks.register("printSubstituted") {
                    inputs.files(substituted)
                    doLast {
                        inputs.files.forEach { println("Substituted: " + it.name) }
                    }
                }
                val inherited = configurations.create("inheritedTest") {
                    extendsFrom(configurations.testImplementation.get())
                    attributes {
                        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                    }
                }
                tasks.register("printInherited") {
                    inputs.files(inherited)
                    doLast {
                        inputs.files.forEach { println("Inherited: " + it.name) }
                    }
                }

                val classpath = configurations.testRuntimeClasspath.get().incoming.files
                tasks.register("printTestJars") {
                    inputs.files(classpath)
                    doLast {
                        inputs.files.forEach { println("Test artifact: " + it.name) }
                    }
                }
                """.trimIndent()

        buildWithConfigurationCache("dependencies", "--configuration", "testImplementation", "--warning-mode=all") {
            assertFalse(output.contains("Mutating dependency project ':lib' after it has been finalized"))
        }

        buildWithConfigurationCache("printPinned") {
            assertTrue(output.contains("Pinned: lib.jar"), output)
        }

        buildWithConfigurationCache("printSubstituted") {
            assertTrue(output.contains("Substituted: replacement.jar"), output)
            assertFalse(output.contains("Substituted: lib"), output)
        }

        buildWithConfigurationCache("printInherited") {
            assertTrue(output.contains("Inherited: lib-composed.jar"), output)
            assertTrue(output.contains("Inherited: pinned.jar"), output)
        }

        buildWithConfigurationCache("printTestJars", "--warning-mode=all") {
            assertFalse(output.contains("Mutating dependency project ':lib' after it has been finalized"))
            val artifacts = output.lineSequence().filter { it.startsWith("Test artifact: ") }
                .map { it.substringAfter("Test artifact: ") }.toList()
            assertTrue("fixtures-test-fixtures.jar" in artifacts, artifacts.toString())
            assertTrue("control-composed.jar" in artifacts, artifacts.toString())
            assertTrue("lib-composed.jar" in artifacts, artifacts.toString())
            assertTrue("late-composed.jar" in artifacts, artifacts.toString())
            assertEquals(
                listOf("first-composed.jar", "pinned.jar"),
                artifacts.filter { it.startsWith("first-") || it.startsWith("pinned") },
            )
        }
    }
}

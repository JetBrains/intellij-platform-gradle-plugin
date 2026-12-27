// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.tasks

import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import java.nio.file.attribute.FileTime
import kotlin.io.path.*
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val ASSEMBLE = "assemble"
private const val CLASSES = "classes"

class IntelliJInstrumentCodeTaskTest : IntelliJPluginTestBase() {

    private val defaultArgs = listOf("--info")
    private val buildCacheArgs = listOf("--build-cache")

    @BeforeTest
    override fun setup() {
        disableDebug()

        super.setup()
    }

    @Test
    fun `instrument code with nullability annotations`() {
        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = true
                }
                """.trimIndent()

        writeJavaFile()

        build(ASSEMBLE, args = defaultArgs) {
            assertContains("Added @NotNull assertions to 1 files", output)
        }
    }

    @Test
    fun `instrument tests with nullability annotations`() {
        writeTestFile()

        buildFile write //language=kotlin
                """
                dependencies {
                    testImplementation("junit:junit:4.13.2")
                }
                
                intellijPlatform {
                    instrumentCode = true
                }
                """.trimIndent()

        build(Tasks.External.TEST, args = defaultArgs) {
            assertContains("Added @NotNull assertions to 1 files", output)
        }
    }

    @Test
    fun `do not instrument code if option is set to false`() {
        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = false
                }
                """.trimIndent()

        writeJavaFile()

        build(ASSEMBLE, args = defaultArgs) {
            assertNotContains("Added @NotNull", output)
        }
    }

    @Test
    fun `do not instrument code on empty source sets`() {
        build(ASSEMBLE, args = defaultArgs) {
            assertNotContains("Compiling forms and instrumenting code", output)
        }
    }

    @Test
    fun `instrument kotlin forms`() {
        writeKotlinUIFile()

        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = true
                }
                """.trimIndent()

        dir.resolve("src/main/kotlin/pack/AppKt.form") write //language=xml
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <form xmlns="https://www.intellij.com/uidesigner/form/" version="1" bind-to-class="pack.AppKt">
                    <grid id="27dc6" binding="panel" layout-manager="GridLayoutManager" row-count="1" column-count="1" same-size-horizontally="false" same-size-vertically="false" hgap="-1" vgap="-1">
                        <margin top="0" left="0" bottom="0" right="0"/>
                        <constraints>
                            <xy x="20" y="20" width="500" height="400"/>
                        </constraints>
                        <properties/>
                        <border type="none"/>
                        <children/>
                    </grid>
                </form>
                """.trimIndent()

        build(ASSEMBLE, args = defaultArgs) {
            assertContains("Compiling forms and instrumenting code", output)
        }
    }

    @Test
    fun `instrumentation does not invalidate compile tasks`() {
        writeJavaFile()

        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = true
                }
                """.trimIndent()

        build(ASSEMBLE)
        build(ASSEMBLE) {
            assertTaskOutcome(CLASSES, TaskOutcome.UP_TO_DATE)
        }
    }

    @Test
    fun `incremental instrumentation preserves unchanged form and nullability helpers`() {
        enableLocalBuildCache()
        buildFile write "intellijPlatform { instrumentCode = true }"
        dir.resolve("src/main/java/Form.java") write //language=java
                """
                import javax.swing.JPanel;
                import org.jetbrains.annotations.NotNull;

                class Form {
                    private JPanel panel;

                    public Form(@NotNull String input) {}
                }
                """.trimIndent()
        val designerForm = dir.resolve("src/main/java/Settings.form")
        designerForm write //language=xml
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <form xmlns="http://www.intellij.com/uidesigner/form/" version="1" bind-to-class="Form">
                    <grid id="27dc6" binding="panel" layout-manager="GridLayoutManager" row-count="1" column-count="1">
                        <margin top="0" left="0" bottom="0" right="0"/>
                        <constraints><xy x="20" y="20" width="500" height="400"/></constraints>
                        <properties><font name="Dialog" size="14" style="1"/></properties>
                        <border type="none"/>
                        <children/>
                    </grid>
                </form>
                """.trimIndent()
        val other = dir.resolve("src/main/java/Other.java")
        other write "class Other { int value() { return 1; } }"

        build(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.SUCCESS)
        }
        val output = dir.resolve("build/instrumented/instrumentCode")
        val form = output.resolve("Form.class")
        val otherClass = output.resolve("Other.class")
        val originalOther = otherClass.readBytes()
        val original = form.readBytes()
        val bytecode = original.decodeToString()
        assertNotContains("Monospaced", bytecode)
        assertContains("\$\$\$getFont\$\$\$", bytecode)
        assertContains("\$\$\$reportNull\$\$\$0", bytecode)

        val timestamp = FileTime.fromMillis(1_600_000_000_000L)
        form.setLastModifiedTime(timestamp)
        other overwrite "class Other { int value() { return 2; } }"
        build(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.SUCCESS)
        }
        assertEquals(timestamp, form.getLastModifiedTime())
        assertContentEquals(original, form.readBytes())
        assertFalse(originalOther.contentEquals(otherClass.readBytes()))

        deleteBuildOutputs()
        build(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.FROM_CACHE)
        }
        assertContentEquals(original, form.readBytes())

        designerForm overwrite designerForm.readText().replace("Dialog", "Monospaced")
        build(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertTaskOutcome("compileJava", TaskOutcome.UP_TO_DATE)
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.SUCCESS)
        }
        assertContains("Monospaced", form.readBytes().decodeToString())
    }

    @Test
    fun `non-incremental instrumentation removes stale output files`() {
        writeJavaFile()

        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = true
                }

                tasks.named("instrumentCode") {
                    doFirst {
                        layout.buildDirectory.file("instrumented/instrumentCode/Stale.class").get().asFile.apply {
                            parentFile.mkdirs()
                            writeText("stale")
                        }
                    }
                }
                """.trimIndent()

        build(ASSEMBLE)

        assertFalse(dir.resolve("build/instrumented/instrumentCode/Stale.class").exists())
    }

    @Test
    fun `instrumented test code does not keep classes of removed Kotlin tests when using build cache`() {
        enableLocalBuildCache()

        buildFile write //language=kotlin
                """
                dependencies {
                    testImplementation("junit:junit:4.13.2")
                }

                intellijPlatform {
                    instrumentCode = true
                }

                tasks.test {
                    javaLauncher = javaToolchains.launcherFor(java.toolchain)
                }
                """.trimIndent()

        writeTestFile()
        val firstKotlinTest = writeKotlinTestFile("FirstKotlinTest")
        writeKotlinTestFile("SecondKotlinTest")

        buildWithConfigurationCache(Tasks.External.TEST, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_TEST_CODE, TaskOutcome.SUCCESS)
        }
        assertInstrumentedClasses(
            Tasks.INSTRUMENT_TEST_CODE,
            "AppTest.class",
            "pack/FirstKotlinTest.class",
            "pack/SecondKotlinTest.class",
        )
        assertExecutedTests("AppTest", "pack.FirstKotlinTest", "pack.SecondKotlinTest")

        // Store configuration after the first build creates the local platform artifacts.
        buildWithConfigurationCache(Tasks.External.TEST, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_TEST_CODE, TaskOutcome.UP_TO_DATE)
        }

        // Remove a single Kotlin test while the Kotlin classes directory still exists.
        firstKotlinTest.deleteExisting()

        buildWithConfigurationCache(Tasks.External.TEST, args = buildCacheArgs) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.INSTRUMENT_TEST_CODE, TaskOutcome.SUCCESS)
        }
        assertInstrumentedClasses(Tasks.INSTRUMENT_TEST_CODE, "AppTest.class", "pack/SecondKotlinTest.class")
        assertExecutedTests("AppTest", "pack.SecondKotlinTest")

        // Remove all Kotlin tests, so compileTestKotlin deletes its whole classes directory.
        delete("src/test/kotlin")

        buildWithConfigurationCache(Tasks.External.TEST, args = buildCacheArgs) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.INSTRUMENT_TEST_CODE, TaskOutcome.SUCCESS)
        }
        assertFalse(dir.resolve("build/classes/kotlin/test").exists())
        assertInstrumentedClasses(Tasks.INSTRUMENT_TEST_CODE, "AppTest.class")
        assertExecutedTests("AppTest")

        deleteBuildOutputs()

        buildWithConfigurationCache(Tasks.External.TEST, args = buildCacheArgs) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.INSTRUMENT_TEST_CODE, TaskOutcome.FROM_CACHE)
        }
        assertInstrumentedClasses(Tasks.INSTRUMENT_TEST_CODE, "AppTest.class")
        assertExecutedTests("AppTest")
    }

    @Test
    fun `instrumented code does not keep classes of removed Kotlin sources when using build cache`() {
        enableLocalBuildCache()

        buildFile write //language=kotlin
                """
                intellijPlatform {
                    instrumentCode = true
                }
                """.trimIndent()

        writeJavaFile()
        dir.resolve("src/main/kotlin/pack/Removed.kt") write //language=kotlin
                """
                package pack

                class Removed
                """.trimIndent()

        buildWithConfigurationCache(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.SUCCESS)
        }
        assertInstrumentedClasses(Tasks.INSTRUMENT_CODE, "App.class", "pack/Removed.class")

        delete("src/main/kotlin")

        buildWithConfigurationCache(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.SUCCESS)
        }
        assertFalse(dir.resolve("build/classes/kotlin/main").exists())
        assertInstrumentedClasses(Tasks.INSTRUMENT_CODE, "App.class")

        deleteBuildOutputs()

        buildWithConfigurationCache(Tasks.INSTRUMENT_CODE, args = buildCacheArgs) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.INSTRUMENT_CODE, TaskOutcome.FROM_CACHE)
        }
        assertInstrumentedClasses(Tasks.INSTRUMENT_CODE, "App.class")
    }

    @Test
    fun `serializes instrumentation tasks within a project`() {
        dir.resolve("src/alpha/java/Alpha.java") write "class Alpha {}"
        dir.resolve("src/beta/java/Beta.java") write "class Beta {}"

        gradleProperties write //language=properties
                """
                org.gradle.configuration-cache.parallel=true
                org.gradle.parallel=true
                """.trimIndent()

        buildFile overwrite //language=kotlin
                """
                import org.jetbrains.intellij.platform.gradle.extensions.*
                import org.jetbrains.intellij.platform.gradle.tasks.*

                plugins {
                    id("java")
                    id("org.jetbrains.intellij.platform") apply false
                }

                sourceSets.create("alpha")
                sourceSets.create("beta")

                apply(plugin = "org.jetbrains.intellij.platform")

                repositories {
                    mavenCentral()
                    intellijPlatform {
                        defaultRepositories()
                    }
                }

                dependencies {
                    extensions.configure<IntelliJPlatformDependenciesExtension> {
                        create("$intellijPlatformType", "$intellijPlatformVersion")
                    }
                }

                extensions.configure<IntelliJPlatformExtension> {
                    buildSearchableOptions = false
                    instrumentCode = true
                }

                val instrumentAlphaCodeMarker = layout.buildDirectory.file("instrumentAlphaCode.running")
                val instrumentBetaCodeMarker = layout.buildDirectory.file("instrumentBetaCode.running")

                fun InstrumentCodeTask.failOnOverlap(marker: Provider<RegularFile>, otherMarker: Provider<RegularFile>) {
                    this.doFirst {
                        marker.get().asFile.apply {
                            parentFile.mkdirs()
                            createNewFile()
                        }
                        repeat(20) {
                            check(!otherMarker.get().asFile.exists()) {
                                "Instrumentation tasks from the same project overlapped"
                            }
                            Thread.sleep(100)
                        }
                    }
                    this.doLast {
                        marker.get().asFile.delete()
                    }
                }

                tasks.named<InstrumentCodeTask>("instrumentAlphaCode") {
                    failOnOverlap(instrumentAlphaCodeMarker, instrumentBetaCodeMarker)
                }
                tasks.named<InstrumentCodeTask>("instrumentBetaCode") {
                    failOnOverlap(instrumentBetaCodeMarker, instrumentAlphaCodeMarker)
                }
                """.trimIndent()

        val args = listOf("--parallel", "--max-workers=2")
        buildWithConfigurationCache("clean", "instrumentAlphaCode", "instrumentBetaCode", args = args)
        buildWithConfigurationCache("clean", "instrumentAlphaCode", "instrumentBetaCode", args = args) {
            assertConfigurationCacheReused()
        }
    }

    @Test
    fun `reuses configuration cache`() {
        buildWithConfigurationCache(ASSEMBLE, args = defaultArgs)

        buildWithConfigurationCache(ASSEMBLE, args = defaultArgs) {
            assertConfigurationCacheReused()
        }
    }

    private fun enableLocalBuildCache() {
        settingsFile write //language=kotlin
                """
                buildCache {
                    local {
                        directory = file("build-cache")
                    }
                }
                """.trimIndent()
    }

    private fun writeKotlinTestFile(name: String) = dir.resolve("src/test/kotlin/pack/$name.kt") write //language=kotlin
            """
            package pack

            import org.junit.Test

            class $name {
                @Test
                fun testSomething() {}
            }
            """.trimIndent()

    @OptIn(ExperimentalPathApi::class)
    private fun delete(vararg paths: String) = paths.forEach {
        dir.resolve(it).deleteRecursively()
    }

    private fun deleteBuildOutputs() = delete("build/classes", "build/instrumented", "build/test-results")

    private fun assertInstrumentedClasses(taskName: String, vararg expected: String) = assertEquals(
        expected.toSet(),
        collectPaths(dir.resolve("build/instrumented/$taskName")).filter { it.endsWith(".class") }.toSet(),
    )

    private fun assertExecutedTests(vararg expected: String) = assertEquals(
        expected.toSet(),
        dir.resolve("build/test-results/test").listDirectoryEntries("TEST-*.xml")
            .map { it.name.removePrefix("TEST-").removeSuffix(".xml") }.toSet(),
    )
}

// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.tasks

import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.intellij.platform.gradle.Constants.Configurations
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import org.jetbrains.intellij.platform.gradle.IntelliJPluginTestBase
import org.jetbrains.intellij.platform.gradle.buildFile
import org.jetbrains.intellij.platform.gradle.write
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

class DumpTasksCachingTest : IntelliJPluginTestBase() {
    override val enableIntelliJPlatformCache = true

    @Test
    fun `bundled dumps do not resolve unused plugin configurations`() {
        buildFile write //language=kotlin
            """
                configurations.configureEach {
                    incoming.beforeResolve {
                        if (name == "${Configurations.INTELLIJ_PLATFORM_PLUGIN_DEPENDENCY}" ||
                            name == "${Configurations.INTELLIJ_PLATFORM_TEST_RUNTIME_FIX_CLASSPATH}") {
                            error("Bundled dump must not resolve unused configuration: " + name)
                        }
                    }
                }
                """.trimIndent()

        val result = buildWithConfigurationCache(Tasks.DUMP_BUNDLED_PLUGINS, Tasks.DUMP_BUNDLED_MODULES)

        assertEquals(TaskOutcome.SUCCESS, result.task(":${Tasks.DUMP_BUNDLED_PLUGINS}")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":${Tasks.DUMP_BUNDLED_MODULES}")?.outcome)
    }

    @Test
    fun `unchanged bundled dumps are up to date`() {
        val tasks = arrayOf(Tasks.DUMP_BUNDLED_PLUGINS, Tasks.DUMP_BUNDLED_MODULES)
        val outputFiles = listOf(
            dir.resolve("build/tmp/${Tasks.DUMP_BUNDLED_PLUGINS}/bundled-plugins.txt"),
            dir.resolve("build/tmp/${Tasks.DUMP_BUNDLED_MODULES}/bundled-modules.txt"),
        )
        val first = measureTimedValue { buildWithConfigurationCache(*tasks) }
        val second = measureTimedValue { buildWithConfigurationCache(*tasks) }
        println("Bundled dump builds: first=${first.duration}, repeated=${second.duration}")

        with(second.value) {
            assertConfigurationCacheReused()
            tasks.forEach { name ->
                assertEquals(TaskOutcome.UP_TO_DATE, task(":$name")?.outcome, name)
            }
        }

        outputFiles.forEach { it.writeText("modified") }
        val modified = buildWithConfigurationCache(*tasks)
        with(modified) {
            assertConfigurationCacheReused()
            tasks.forEach { name ->
                assertEquals(TaskOutcome.SUCCESS, task(":$name")?.outcome, name)
            }
        }

        outputFiles.first().deleteExisting()
        val missing = buildWithConfigurationCache(*tasks)
        with(missing) {
            assertConfigurationCacheReused()
            assertEquals(TaskOutcome.SUCCESS, task(":${Tasks.DUMP_BUNDLED_PLUGINS}")?.outcome)
            assertEquals(TaskOutcome.UP_TO_DATE, task(":${Tasks.DUMP_BUNDLED_MODULES}")?.outcome)
        }
    }
}

// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.extensions

import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.Constants.Constraints
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals

class IntelliJPlatformDependenciesExtensionTest : IntelliJPluginTestBase() {

    @Test
    @Ignore("When using cache, this warning is not emitted.")
    fun `warn when using Rider with useInstaller true`() {
        gradleProperties write //language=properties
                """
                intellijPlatform.type=RD
                """.trimIndent()

        build(Tasks.INITIALIZE_INTELLIJ_PLATFORM_PLUGIN) {
            assertContains("Using Rider as a target IntelliJ Platform with `useInstaller = true` is currently not supported, please set `useInstaller = false` instead.", output)
        }
    }

    @Test
    fun `do not warn when using Rider with useInstaller false`() {
        gradleProperties write //language=properties
                """
                intellijPlatform.type=RD
                intellijPlatform.useInstaller=false
                """.trimIndent()

        build(Tasks.INITIALIZE_INTELLIJ_PLATFORM_PLUGIN) {
            assertNotContains("Using Rider as a target IntelliJ Platform with `useInstaller = true` is currently not supported, please set `useInstaller = false` instead.", output)
        }
    }

    @Test
    fun `frontend resolves JetBrains Client build from the requested IDE release`() {
        Files.writeString(
            dir.resolve("releases-IU.json"),
            """[{"code":"IIU","releases":[{"type":"release","version":"2026.3.2","build":"263.9005.84"}]}]""",
        )
        assertFrontendDependency("IU", "2026.3.2", "263.9005.84")
    }

    @Test
    fun `frontend accepts a build number without release metadata`() {
        assertFrontendDependency("IU", "263.9005.84", "263.9005.84")
    }

    @Test
    fun `frontend resolves the platform build from an explicit Android Studio build`() {
        assertFrontendDependency("AI", "AI-233.14475.28.2331.11543046", "233.14475.28")
    }

    private fun assertFrontendDependency(type: String, version: String, buildNumber: String) {
        val variant = currentVariant(System.getProperty("os.name"), System.getProperty("os.arch"))
        val fileName = clientFileNames(buildNumber).getValue(variant)
        val repository = dir.resolve("jetbrains-client-repository")
        val artifactPath = repository.resolve("idea/code-with-me/$fileName")
        writeJetBrainsClientArchive(artifactPath, buildNumber)

        buildFile overwrite //language=kotlin
                """
                plugins {
                    id("org.jetbrains.intellij.platform")
                }

                repositories {
                    ivy {
                        url = uri("${repository.invariantSeparatorsPathString}")
                        patternLayout {
                            artifact("[organization]/[module]-[revision](-[classifier]).[ext]")
                            artifact("[organization]/[module]-[revision](.[classifier]).[ext]")
                        }
                        metadataSources {
                            artifact()
                        }
                        content {
                            includeModule("idea/code-with-me", "JetBrainsClient")
                        }
                    }

                    intellijPlatform {
                        localPlatformArtifacts()
                    }
                }

                dependencies {
                    intellijPlatform {
                        create("$type", "$version") {
                            productMode.set(org.jetbrains.intellij.platform.gradle.ProductMode.FRONTEND)
                        }
                    }
                }
                """.trimIndent()

        build(
            "dependencies",
            "--configuration",
            "intellijPlatformLocal",
            projectProperties = mapOf(
                GradleProperties.ProductsReleasesCdnBuildsUrl.toString() to
                    "${dir.toUri()}releases-{type}.json",
                GradleProperties.ProductsReleasesAndroidStudioUrl.toString() to
                    requireNotNull(resourceUrl("products-releases/android-studio-releases-list.json")).toString(),
            ),
        ) {
            assertContains("localIde:JBC:JBC-$buildNumber", output)
        }
    }

    @Test
    fun `testFramework excludes bundled IntelliJ Platform modules from transitive dependencies`() {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        testFramework(TestFrameworkType.Platform)
                    }
                }
                """.trimIndent()

        build("dependencies", "--configuration=intellijPlatformTestDependencies") {
            assertContains("com.jetbrains.intellij.platform:test-framework", output)
            assertNotContains("com.jetbrains.intellij.platform:boot", output)
            assertNotContains("com.jetbrains.intellij.platform:util", output)
            assertNotContains("com.jetbrains.intellij.platform:lang-impl", output)
            assertNotContains("com.jetbrains.intellij.platform:ide-impl", output)
            assertNotContains("com.jetbrains.intellij.platform:core-ui", output)
        }
    }

    @Test
    fun `testFrameworks adds all requested test framework dependencies`() {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        testFrameworks(TestFrameworkType.Platform, TestFrameworkType.JUnit5)
                        testFrameworks(listOf(TestFrameworkType.Plugin.Java, TestFrameworkType.Plugin.Maven))
                    }
                }
                """.trimIndent()

        build("dependencies", "--configuration=intellijPlatformTestDependencies") {
            assertContains("com.jetbrains.intellij.platform:test-framework", output)
            assertContains("com.jetbrains.intellij.platform:test-framework-junit5", output)
            assertContains("com.jetbrains.intellij.java:java-test-framework", output)
            assertContains("com.jetbrains.intellij.maven:maven-test-framework", output)
        }
    }

    @Test
    fun `latest resolves the newest installer for the exact requested type`() {
        val properties = productReleasesProperties + mapOf(
            "intellijPlatform.type" to "IC",
            "intellijPlatform.version" to Constraints.LATEST_VERSION,
        )

        buildWithConfigurationCache(
            "dependencies",
            "--configuration=intellijPlatformDependencyArchive",
            projectProperties = properties,
        ) {
            assertContains("idea:ideaIC:2025.2.6.2", output)
            assertNotContains("idea:idea:262.8665.81", output)
        }

        buildWithConfigurationCache(
            "dependencies",
            "--configuration=intellijPlatformDependencyArchive",
            projectProperties = properties,
        ) {
            assertContains("Reusing configuration cache.", output)
            assertContains("idea:ideaIC:2025.2.6.2", output)
        }
    }

    @Test
    fun `latest accepts the IU string code and selects the newest release across all channels`() {
        build(
            "dependencies",
            "--configuration=intellijPlatformDependencyArchive",
            projectProperties = productReleasesProperties + mapOf(
                "intellijPlatform.type" to "IU",
                "intellijPlatform.version" to Constraints.LATEST_VERSION,
            ),
        ) {
            assertContains("idea:idea:262.8665.81", output)
            assertNotContains("idea:ideaIU:", output)
        }
    }

    @Test
    fun `latest rejects non-installer platform dependencies`() {
        buildAndFail(
            "dependencies",
            "--configuration=intellijPlatformDependencyArchive",
            projectProperties = productReleasesProperties + mapOf(
                "intellijPlatform.type" to "IC",
                "intellijPlatform.version" to Constraints.LATEST_VERSION,
                "intellijPlatform.useInstaller" to "false",
            ),
        ) {
            assertContains("The 'latest' IntelliJ Platform version can only be used with installer distributions. Set `useInstaller = true`.", output)
        }
    }

    @Test
    fun `latest is normalized before naming the IDE cache directory`() {
        val cachedIde = idesCacheDir.resolve("IC-2025.2.6.2")
        cachedIde.resolve("product-info.json") overwrite //language=json
                """
                {
                    "name": "IntelliJ IDEA Community Edition",
                    "version": "2025.2.6.2",
                    "buildNumber": "252.28539.54",
                    "productCode": "IC"
                }
                """.trimIndent()
        cachedIde.resolve("cache-marker") overwrite "cached"

        buildFile write //language=kotlin
                """
                intellijPlatform {
                    caching {
                        ides {
                            enabled = true
                            path = File("${idesCacheDir.invariantSeparatorsPathString}")
                        }
                    }
                }
                """.trimIndent()

        build(
            "dependencies",
            "--configuration=intellijPlatformLocal",
            projectProperties = productReleasesProperties + mapOf(
                "intellijPlatform.type" to "IC",
                "intellijPlatform.version" to Constraints.LATEST_VERSION,
            ),
        ) {
            assertContains("localIde:IC:IC-252.28539.54", output)
        }

        kotlin.test.assertFalse(idesCacheDir.resolve("IC-latest").toFile().exists())
    }

    private val productReleasesProperties
        get() = mapOf(
            GradleProperties.ProductsReleasesCdnBuildsUrl.toString() to
                    resourceUrl("products-releases/jetbrains-product-releases-IC.json").toString().replace("IC.json", "{type}.json"),
        )

    private fun clientFileNames(buildNumber: String) = mapOf(
        Variant("linux", "x86_64") to "JetBrainsClient-$buildNumber.tar.gz",
        Variant("linux", "arm64") to "JetBrainsClient-$buildNumber-aarch64.tar.gz",
        Variant("mac", "x86_64") to "JetBrainsClient-$buildNumber.sit",
        Variant("mac", "arm64") to "JetBrainsClient-$buildNumber-aarch64.sit",
        Variant("windows", "x86_64") to "JetBrainsClient-$buildNumber.jbr.win.zip",
        Variant("windows", "arm64") to "JetBrainsClient-$buildNumber.jbr.win.zip",
    )

    @Test
    fun `frontend artifact names match JetBrains Client downloads on every platform`() {
        val clientFileNames = clientFileNames("263.9005.84")
        for (variant in variants) {
            val (build, classifier, extension) = variant.jetBrainsClientArtifact("263.9005.84")
            val separator = if (variant.os == "windows") "." else "-"
            val suffix = classifier?.let { "$separator$it" }.orEmpty()
            assertEquals(clientFileNames.getValue(variant), "JetBrainsClient-$build$suffix.$extension", variant.toString())
        }
    }

    private fun writeJetBrainsClientArchive(path: Path, buildNumber: String) {
        val productInfo = """
            {
                "name": "JetBrains Client",
                "version": "2026.3.2",
                "buildNumber": "$buildNumber",
                "productCode": "JBC"
            }
        """.trimIndent().toByteArray()

        path.parent.createDirectories()
        when {
            path.fileName.toString().endsWith(".tar.gz") -> writeTarGz(path, "product-info.json", productInfo)
            else -> writeZip(path, "product-info.json", productInfo)
        }
    }

    private fun writeZip(path: Path, name: String, content: ByteArray) {
        ZipOutputStream(Files.newOutputStream(path)).use {
            it.putNextEntry(ZipEntry(name))
            it.write(content)
            it.closeEntry()
        }
    }

    private fun writeTarGz(path: Path, name: String, content: ByteArray) {
        GZIPOutputStream(Files.newOutputStream(path)).use { gzip ->
            val header = ByteArray(512)
            fun write(offset: Int, length: Int, value: String) {
                value.toByteArray().copyInto(header, offset, endIndex = minOf(value.length, length))
            }

            write(0, 100, name)
            write(100, 8, "0000644")
            write(108, 8, "0000000")
            write(116, 8, "0000000")
            write(124, 12, content.size.toString(8).padStart(11, '0'))
            write(136, 12, "00000000000")
            repeat(8) { header[148 + it] = ' '.code.toByte() }
            header[156] = '0'.code.toByte()
            write(257, 6, "ustar")
            write(263, 2, "00")

            val checksum = header.sumOf { it.toUByte().toInt() }
            write(148, 6, checksum.toString(8).padStart(6, '0'))
            header[154] = 0
            header[155] = ' '.code.toByte()

            gzip.write(header)
            gzip.write(content)
            gzip.write(ByteArray((512 - content.size % 512) % 512))
            gzip.write(ByteArray(1024))
        }
    }
}

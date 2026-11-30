// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.tasks

import com.sun.net.httpserver.HttpServer
import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.*
import kotlin.test.*

class DumpProductsReleasesTaskTest : IntelliJPluginTestBase() {

    private val servers = mutableListOf<HttpServer>()

    @AfterTest
    fun stopServers() {
        servers.forEach { it.stop(0) }
        servers.clear()
    }

    @Test
    fun `dump product releases`() {
        assertDumpProductsReleases()
    }

    @Test
    fun `dump product releases with IDE caching does not resolve dependencies`() {
        buildFile write //language=kotlin
            """
                configurations.configureEach {
                    incoming.beforeResolve {
                        error("Product release listing must not resolve dependencies: " + name)
                    }
                }
                intellijPlatform.pluginVerification.ides.select {
                    types = listOf(IntelliJPlatformType.IntellijIdeaCommunity)
                    sinceBuild = "233"
                    untilBuild = "233.*"
                }
                configurations["intellijPluginVerifierIdes"].allDependencies.forEach { }
                """.trimIndent()

        assertDumpProductsReleases(
            mapOf(
                GradleProperties.IntellijPlatformIdesCacheEnabled.toString() to true,
                GradleProperties.IntellijPlatformIdesCache.toString() to
                    dir.resolve("ides-cache").invariantSeparatorsPathString,
            ),
        )
    }

    @Test
    fun `dump product releases reuses recently fetched remote listings`() {
        val requestCount = AtomicInteger()
        val responseBody = resourceUrl("products-releases/jetbrains-product-releases-IC.json").readText()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                requestCount.incrementAndGet()
                val bytes = responseBody.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
            servers += this
        }
        val listingsUrl = "http://127.0.0.1:${server.address.port}/{type}.json"
        val projectProperties = mapOf(
            GradleProperties.ProductsReleasesCdnBuildsUrl.toString() to listingsUrl,
            GradleProperties.ProductsReleasesAndroidStudioUrl.toString() to
                resourceUrl("products-releases/android-studio-releases-list.json").toString(),
        )

        build(Tasks.DUMP_PRODUCTS_RELEASES, projectProperties = projectProperties)
        build(Tasks.DUMP_PRODUCTS_RELEASES, projectProperties = projectProperties)

        val remoteListingCount = IntelliJPlatformType.entries
            .filterNot { it == IntelliJPlatformType.AndroidStudio }
            .map { it.code }
            .distinct()
            .size
        assertEquals(remoteListingCount, requestCount.get())

        build(
            Tasks.DUMP_PRODUCTS_RELEASES,
            projectProperties = projectProperties,
            args = listOf("--refresh-dependencies"),
        )

        assertEquals(remoteListingCount * 2, requestCount.get())
    }

    private fun assertDumpProductsReleases(projectProperties: Map<String, Any> = emptyMap()) {
        val listingsDirectory = dir.resolve("product-releases").createDirectories()
        val fallbackListing = resourceUrl("products-releases/jetbrains-product-releases-IC.json").readText()

        IntelliJPlatformType.entries
            .map { it.code }
            .distinct()
            .forEach { code ->
                val listing = javaClass.classLoader
                    .getResource("products-releases/jetbrains-product-releases-$code.json")
                    ?.readText()
                    ?: fallbackListing
                listingsDirectory.resolve("$code.json").writeText(listing)
            }

        build(
            Tasks.DUMP_PRODUCTS_RELEASES,
            projectProperties = mapOf(
                GradleProperties.ProductsReleasesCdnBuildsUrl.toString() to
                    listingsDirectory.resolve("IC.json").toUri().toString().replace("IC.json", "{type}.json"),
                GradleProperties.ProductsReleasesAndroidStudioUrl.toString() to
                    resourceUrl("products-releases/android-studio-releases-list.json").toString(),
            ) + projectProperties,
        )

        val outputFile = dir.resolve("build/tmp/${Tasks.DUMP_PRODUCTS_RELEASES}/product-releases.txt")
        assertTrue(outputFile.exists())

        val releases = outputFile.readLines()
        assertContains(releases, "IC\t2023.3\tRELEASE")
        assertContains(releases, "IU\t2023.3\tRELEASE")
        assertTrue(releases.any { it.startsWith("IC\t") && it.endsWith("\tEAP") })
        assertEquals(releases.distinct().sorted(), releases)
    }
}

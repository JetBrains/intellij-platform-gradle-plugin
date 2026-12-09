// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.tasks

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PublishPluginTaskTest : IntelliJPluginTestBase() {

    @BeforeTest
    override fun setup() {
        super.setup()

        pluginXml write //language=xml
                """
                <idea-plugin>
                    <name>PluginName</name>
                    <version>0.0.1</version>
                    <description>Lorem ipsum dolor sit amet, consectetur adipisicing elit.</description>
                    <vendor>JetBrains</vendor>
                    <depends>com.intellij.modules.platform</depends>
                </idea-plugin>
                """.trimIndent()
    }

    @Test
    fun `fail publishing if token is missing`() {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        zipSigner()
                    }
                }
                
                intellijPlatform {
                    publishing {}
                }
                """.trimIndent()

        buildAndFail(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertContains("'token' property must be specified for plugin publishing", output)
        }
    }

    @Test
    fun `use publishing token from PUBLISH_TOKEN environment variable by default`() {
        buildFile write //language=kotlin
                """
                intellijPlatform {
                    publishing {}
                }
                
                tasks.register("printPublishingToken") {
                    val publishingToken = intellijPlatform.publishing.token
                    inputs.property("publishingToken", publishingToken)
                    
                    doLast {
                        println("publishingToken=${'$'}{publishingToken.orNull}")
                    }
                }
                """.trimIndent()

        build(
            "printPublishingToken",
            environment = pluginTemplateEnvironment(Constants.EnvironmentVariables.PUBLISH_TOKEN to "env-token"),
        ) {
            assertContains("publishingToken=env-token", output)
        }
    }

    @Test
    fun `prefer explicit publishing token over PUBLISH_TOKEN environment variable`() {
        buildFile write //language=kotlin
                """
                intellijPlatform {
                    publishing {
                        token = "dsl-token"
                    }
                }
                
                tasks.register("printPublishingToken") {
                    val publishingToken = intellijPlatform.publishing.token
                    inputs.property("publishingToken", publishingToken)
                    
                    doLast {
                        println("publishingToken=${'$'}{publishingToken.orNull}")
                    }
                }
                """.trimIndent()

        build(
            "printPublishingToken",
            environment = pluginTemplateEnvironment(Constants.EnvironmentVariables.PUBLISH_TOKEN to "env-token"),
        ) {
            assertContains("publishingToken=dsl-token", output)
        }
    }

    @Test
    fun `Marketplace lookup uses the packaged version and does not match a near version or channel`() = withMarketplace {
        visibleUpdates += "0.30.0.1" to "eap"
        visibleUpdates += "0.30.0" to "EAP"
        buildFile write //language=kotlin
                """
                intellijPlatform.publishing {
                    channels = listOf("eap")
                    existingVersionStrategy = PublishPluginTask.ExistingVersionStrategy.SKIP
                }
                """.trimIndent()

        build(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment())

        assertEquals(listOf(expectedLookup()), lookups)
        assertEquals(listOf("eap"), uploads.map { it.channel })
    }

    @Test
    fun `forbidden or missing Marketplace lookup cannot confirm a version`() = withMarketplace {
        for (status in listOf(403, 404)) {
            lookupStatus = status
            build(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment())
        }

        assertEquals(listOf(expectedLookup(), expectedLookup()), lookups)
        assertEquals(listOf(null, null), uploads.map { it.channel })
    }

    @Test
    fun `Marketplace lookup error fails before uploading`() = withMarketplace {
        lookupStatus = 500
        buildAndFail(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment()) {
            assertContains("Failed to look up plugin 'org.example.plugin' version '0.30.0'", output)
            assertContains("lookup failed", output)
        }

        assertEquals(listOf(expectedLookup()), lookups)
        assertEquals(emptyList(), uploads)
    }

    @Test
    fun `retry uploads only missing channels and reads Marketplace again with the configuration cache`() = withMarketplace {
        visibleUpdates += "0.30.0" to ""
        buildFile write //language=kotlin
                """
                intellijPlatform.publishing {
                    existingVersionStrategy = PublishPluginTask.ExistingVersionStrategy.SKIP
                    channels = listOf("default", "eap")
                }
                """.trimIndent()

        buildWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SUCCESS)
        }
        assertEquals(listOf(expectedLookup()), lookups)
        assertEquals(listOf("eap"), uploads.map { it.channel })

        visibleUpdates += "0.30.0" to "eap"
        buildWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertConfigurationCacheReused()
            assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SUCCESS)
        }
        assertEquals(listOf(expectedLookup(), expectedLookup()), lookups)
        assertEquals(listOf("eap"), uploads.map { it.channel })
    }

    @Test
    fun `default and explicit fail propagate duplicate upload rejection without a lookup`() = withMarketplace {
        visibleUpdates += "0.30.0" to ""
        uploadResponse = 409 to """{"message":"Version already exists"}"""

        for (options in listOf(emptyList(), listOf("--existing-version-strategy=fail"))) {
            buildAndFail(Tasks.PUBLISH_PLUGIN, *options.toTypedArray(), environment = pluginTemplateEnvironment()) {
                assertContains("Failed to upload plugin: Upload failed: Version already exists", output)
            }
        }
        assertEquals(emptyList(), lookups)
        assertEquals(listOf(null, null), uploads.map { it.channel })
    }

    @Test
    fun `skip does not swallow a conflicting or unauthorized upload`() = withMarketplace {
        for ((status, message) in listOf(409 to "Version already exists", 401 to "Authentication Failed: token is invalid")) {
            uploadResponse = status to """{"message":"$message"}"""
            buildAndFail(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment()) {
                assertContains("Failed to upload plugin: Upload failed: $message", output)
            }
        }
        assertEquals(listOf(expectedLookup(), expectedLookup()), lookups)
        assertEquals(listOf(null, null), uploads.map { it.channel })
    }

    @Test
    fun `skip looks up overridden archives with identical packaged coordinates only once`() = withMarketplace {
        build(Tasks.BUILD_PLUGIN, environment = pluginTemplateEnvironment())
        val archive = dir.resolve("build/distributions/projectName-1.0.0.zip").toFile()
        archive.copyTo(dir.resolve("first.zip").toFile())
        archive.copyTo(dir.resolve("second.zip").toFile())
        buildFile write //language=kotlin
                """
                intellijPlatform.pluginConfiguration {
                    id = "org.example.different"
                    version = "2.0"
                }
                tasks.publishPlugin {
                    archiveFiles.setFrom(file("first.zip"), file("second.zip"))
                }
                """.trimIndent()

        build(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment())

        assertEquals(listOf(expectedLookup()), lookups)
        assertEquals(listOf(Upload("first.zip", null)), uploads)
    }

    @Test
    fun `offline skip makes no Marketplace requests`() = withMarketplace {
        build(Tasks.BUILD_PLUGIN, environment = pluginTemplateEnvironment())
        build(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", "--offline", environment = pluginTemplateEnvironment()) {
            assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SKIPPED)
        }
        assertEquals(emptyList(), lookups)
        assertEquals(emptyList(), uploads)
    }

    @Test
    fun `ignore IDE Services upload response parsing failure`() {
        pluginXml overwrite //language=xml
                """
                <idea-plugin>
                    <id>org.example.plugin</id>
                    <name>PluginName</name>
                    <version>0.0.1</version>
                    <description>Lorem ipsum dolor sit amet, consectetur adipisicing elit.</description>
                    <vendor>JetBrains</vendor>
                    <depends>com.intellij.modules.platform</depends>
                </idea-plugin>
                """.trimIndent()

        withIdeServicesUploadResponse(
            """
            {
              "id" : "org.example.plugin",
              "name" : "PluginName",
              "vendor" : "JetBrains",
              "minVersion" : "1.0",
              "maxVersion" : "1.4.0",
              "isPrivate" : true
            }
            """.trimIndent()
        ) { serverUrl, requests ->
            buildFile write //language=kotlin
                    """
                    intellijPlatform {
                        publishing {
                            token = "ide-services-token"
                            host = "$serverUrl"
                            ideServices = true
                            channels = listOf("Stable")
                        }
                    }
                    """.trimIndent()

            build(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
                assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SUCCESS)
                assertContains("Uploaded successfully; ignoring IDE Services upload response parsing failure.", output)
            }

            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `reject CLI skip override for IDE Services before making a request`() {
        withIdeServicesUploadResponse("{}") { serverUrl, requests ->
            buildFile write //language=kotlin
                    """
                    intellijPlatform {
                        publishing {
                            token = "ide-services-token"
                            host = "$serverUrl"
                            ideServices = true
                            existingVersionStrategy = PublishPluginTask.ExistingVersionStrategy.FAIL
                        }
                    }
                    """.trimIndent()

            buildAndFail(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment()) {
                assertContains("existingVersionStrategy=SKIP is not supported for IDE Services", output)
            }
            assertEquals(0, requests.size)
        }
    }

    @Test
    fun `publish all native variant archives`() {
        pluginXml overwrite //language=xml
                """
                <idea-plugin>
                    <id>org.example.plugin</id>
                    <name>PluginName</name>
                    <version>0.0.1</version>
                    <description>Lorem ipsum dolor sit amet, consectetur adipisicing elit.</description>
                    <vendor>JetBrains</vendor>
                    <depends>com.intellij.modules.platform</depends>
                </idea-plugin>
                """.trimIndent()

        withIdeServicesUploadResponse(
            """
            {
              "id" : "org.example.plugin",
              "name" : "PluginName",
              "vendor" : "JetBrains",
              "minVersion" : "1.0",
              "maxVersion" : "1.4.0",
              "isPrivate" : true
            }
            """.trimIndent()
        ) { serverUrl, requests ->
            buildFile write //language=kotlin
                    """
                    intellijPlatform {
                        pluginConfiguration.ideaVersion.sinceBuild = "$nativeVariantsSinceBuild"
                        nativeVariants {
                            enabled = true
                        }
                        publishing {
                            token = "ide-services-token"
                            host = "$serverUrl"
                            ideServices = true
                            channels = listOf("Stable")
                        }
                    }
                    """.trimIndent()

            buildWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
                assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SUCCESS)
                assertNotNull(task(":${Tasks.BUILD_PLUGIN_VARIANTS}"))
                assertNull(task(":${Tasks.BUILD_PLUGIN}"))
                assertNull(task(":${Tasks.SIGN_PLUGIN}"))

                variants.forEach { variant ->
                    assertTaskOutcome("${Tasks.BUILD_PLUGIN_VARIANTS}_${variant.os}_${variant.arch}", TaskOutcome.SUCCESS)
                }
            }
            buildWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
                assertConfigurationCacheReused()
                assertTaskOutcome(Tasks.PUBLISH_PLUGIN, TaskOutcome.SUCCESS)
            }

            val expectedArchiveNames = variants
                .map { "projectName-1.0.0-${it.os}-${it.arch}.zip" }
                .flatMap { listOf(it, it) }
                .sorted()
            val uploadedArchiveNames = requests.map(::archiveName).sorted()

            assertEquals(expectedArchiveNames, uploadedArchiveNames)
        }
    }

    @Test
    fun `skip only previously published native versions`() = withMarketplace {
        val suffixes = variants.map { "${it.os}-${it.arch}" }
        val missing = "linux-arm64"
        visibleUpdates += suffixes.filterNot { it == missing }.map { "0.30.0-$it" to "" }
        buildFile write //language=kotlin
                """
                intellijPlatform {
                    pluginConfiguration.ideaVersion.sinceBuild = "$nativeVariantsSinceBuild"
                    nativeVariants.enabled = true
                }
                """.trimIndent()

        build(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment())

        assertEquals(suffixes.map { expectedLookup("0.30.0-$it") }.toSet(), lookups.toSet())
        assertEquals(suffixes.size, lookups.size)
        assertEquals(listOf(Upload("projectName-1.0.0-$missing.zip", null)), uploads)
    }

    @Test
    fun `use signed artifact for publication`() = withMarketplace {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        zipSigner()
                    }
                }
                
                intellijPlatform {
                    signing {
                        certificateChainFile = file("${resource("certificates/cert.crt")}")
                        privateKeyFile = file("${resource("certificates/cert.key")}")
                    }
                }
                """.trimIndent()

        build(Tasks.PUBLISH_PLUGIN, "--existing-version-strategy=skip", environment = pluginTemplateEnvironment()) {
            assertTaskOutcome(Tasks.BUILD_PLUGIN, TaskOutcome.SUCCESS)
            assertTaskOutcome(Tasks.SIGN_PLUGIN, TaskOutcome.SUCCESS)
        }
        assertEquals(listOf(expectedLookup()), lookups)
        assertEquals(listOf(Upload("projectName-1.0.0-signed.zip", null)), uploads)
    }

    @Test
    fun `use unsigned artifact for publication if no signing is configured`() = withMarketplace {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        zipSigner()
                    }
                }
                """.trimIndent()

        build(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertTaskOutcome(Tasks.BUILD_PLUGIN, TaskOutcome.SUCCESS)
            assertTaskOutcome(Tasks.SIGN_PLUGIN, TaskOutcome.SKIPPED)
        }
        assertEquals(emptyList(), lookups)
        assertEquals(listOf(Upload("projectName-1.0.0.zip", null)), uploads)
    }

    @Test
    fun `reuses configuration cache`() {
        buildFile write //language=kotlin
                """
                dependencies {
                    intellijPlatform {
                        zipSigner()
                    }
                }
                
                intellijPlatform {
                    publishing {}
                }
                """.trimIndent()

        buildAndFailWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertContains("'token' property must be specified for plugin publishing", output)
        }

        buildAndFailWithConfigurationCache(Tasks.PUBLISH_PLUGIN, environment = pluginTemplateEnvironment()) {
            assertConfigurationCacheReused()
            assertContains("'token' property must be specified for plugin publishing", output)
        }
    }

    private fun withIdeServicesUploadResponse(responseBody: String, block: (String, List<String>) -> Unit) {
        val requests = CopyOnWriteArrayList<String>()
        withRepositoryServer({ exchange ->
            requests += exchange.requestBody.use { it.readBytes().toString(Charsets.ISO_8859_1) }
            exchange.respond(if (exchange.requestURI.path == "/api/plugins") 200 else 400, responseBody)
        }) { block(it, requests) }
    }

    private fun expectedLookup(version: String = "0.30.0") = setOf("xmlId=org.example.plugin", "version=$version", "family=intellij")

    private fun withMarketplace(block: Marketplace.() -> Unit) {
        val marketplace = Marketplace()
        withRepositoryServer(marketplace::handle) { url ->
            buildFile write //language=kotlin
                    """
                    intellijPlatform {
                        pluginConfiguration {
                            id = "org.example.plugin"
                            version = "0.30.0"
                        }
                        publishing {
                            token = "marketplace-token"
                            host = "$url"
                        }
                    }
                    """.trimIndent()

            marketplace.block()
        }
    }

    private fun withRepositoryServer(handler: HttpHandler, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", handler)
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private data class Upload(val archiveName: String, val channel: String?)

    private class Marketplace {
        val visibleUpdates = CopyOnWriteArrayList<Pair<String, String>>()
        val lookups = CopyOnWriteArrayList<Set<String>>()
        val uploads = CopyOnWriteArrayList<Upload>()

        @Volatile var lookupStatus = 200
        @Volatile var uploadResponse = 200 to """{"id":1,"pluginId":42,"hidden":false}"""

        fun handle(exchange: HttpExchange) {
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer marketplace-token") {
                exchange.respond(401, """{"message":"Authentication Failed: token is invalid"}""")
                return
            }

            when (exchange.requestMethod to exchange.requestURI.path) {
                "GET" to "/api/plugins/updates" -> {
                    lookups += exchange.requestURI.query.orEmpty().split('&').toSet()
                    val updates = visibleUpdates.joinToString(prefix = "[", postfix = "]") { (version, channel) ->
                        """{"id":1,"pluginId":42,"version":"$version","channel":"$channel","hidden":false}"""
                    }
                    exchange.respond(lookupStatus, if (lookupStatus == 200) updates else """{"message":"lookup failed"}""")
                }

                "POST" to "/api/updates/upload" -> {
                    val body = exchange.requestBody.use { it.readBytes().toString(Charsets.ISO_8859_1) }
                    val channel = Regex("""name="channel"\r\n(?:[^\r\n]+\r\n)*\r\n([^\r\n]*)""").find(body)?.groupValues?.get(1)
                    uploads += Upload(archiveName(body), channel)
                    val (status, response) = uploadResponse
                    exchange.respond(status, response)
                }

                else -> exchange.respond(400, """{"message":"Unexpected request"}""")
            }
        }
    }
}

private fun archiveName(body: String) = requireNotNull(Regex("""filename="?([^";\r\n]+\.zip)"?""").find(body)) {
    "No ZIP archive filename found in upload request"
}.groupValues[1]

private fun HttpExchange.respond(status: Int, body: String) {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
